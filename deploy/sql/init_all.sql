-- =============================================================================
-- admin3 统一初始化脚本（合并版）
-- -----------------------------------------------------------------------------
-- 目标数据库：MySQL 8.0.16+（脚本使用了 CHECK 约束、utf8mb4_0900_ai_ci 排序规则）
-- 字符集/引擎：utf8mb4 / InnoDB
--
-- 本文件由以下历史脚本 + 应用内初始化逻辑合并而成，执行一次即可完成部署：
--   deploy/sql/menu_sync_20261119.sql             菜单/按钮/授权补齐
--   deploy/sql/risk_module_permissions_20261120.sql 风险三库菜单与权限
--   deploy/sql/org_scope_isolation_20261120.sql   组织隔离字段、唯一键、存量归属
--   deploy/sql/keyword_analysis_index_20261122.sql 关键词分析索引
--   deploy/sql/personal_bookkeeping_copy_20261129.sql 菜单/标签文案同步
--   deploy/sql/p0_analysis_flags_20261201.sql      分析聚合派生列/索引/归一化回填
--   deploy/sql/p1_risk_metrics_20261202.sql        风控指标快照/阈值/关联方/审计/报告
--   admin3-server/src/main/resources/schema.sql   征信、网贷平台/命中表补建
--   admin3-server/src/main/resources/data.sql     组织、账号、角色、菜单、存储配置
--
-- 能力说明：
--   1. 空库从零初始化：建全部业务表 + 基础数据 + 菜单权限，结果与
--      「Hibernate ddl-auto=update 自动建表 + data.sql 基线数据」一致。
--   2. 旧库安全补齐：所有 DDL 先查 information_schema 再决定是否执行，
--      缺列补列、缺索引补索引、旧唯一键按列组合识别后替换。
--   3. 幂等：建表用 CREATE TABLE IF NOT EXISTS，数据用 INSERT IGNORE，
--      结构变更通过临时存储过程判重，文案用 UPDATE 幂等覆盖，可反复执行。
--
-- 执行前请务必：
--   * 备份数据库：mysqldump -u<user> -p --default-character-set=utf8mb4 <db> > backup_<db>_$(date +%F).sql
--   * 停止应用（避免 ddl-auto 与本脚本并发改表；应用下次启动会自动补齐
--     预置标签/剔除规则/关键词分组/流水序号，无需本脚本重复处理）。
--
-- 执行命令：
--   Linux/macOS:
--     mysql -h<host> -P3306 -u<user> -p --default-character-set=utf8mb4 \
--           <db> < init_all.sql
--   中文 Windows cmd（PowerShell 不支持 < 重定向）:
--     cmd /c "mysql -h<host> -P3306 -u<user> -p --default-character-set=utf8mb4 <db> < deploy\sql\init_all.sql"
--
-- 注意事项：
--   * 脚本会重建两类「派生数据」，重建前会先清空：
--       risk_counterparty          交易对手主数据（各组织首次访问时按流水重建）
--       lending_transaction_match  网贷命中记录（应用启动/统计时重建）
--       risk_metric_snapshot       风控指标快照（下次指标查询时重算写回）
--     手工标签保存在 risk_tag_link，按名称键挂载，不受清空影响。
--   * lending_platform 若存在 org_id 为空的历史全局平台，会按组织复制各一份后
--     删除全局行；应用启动后各组织还会补齐预置平台。
--   * 108 个「水浒」演示用户默认不插入（见第 7 节 init_optional_demo_data(0)）。
--   * employee / guest 为基线演示账号，生产环境首次登录后请改密或删除。
--
-- 目录：
--   0. 会话与环境准备
--   1. 幂等辅助存储过程
--   2. 建表（空库从零初始化）
--   3. 字段补齐（旧库升级）
--   4. 索引 / 唯一键统一
--   5. 基础数据（组织/账号/角色/菜单/授权/存储）
--   6. 菜单与权限同步（网贷、风险三库）
--   7. 可选演示数据
--   8. 业务存量修复（组织归属与派生数据）
--   9. 展示文案同步（个人记账口径）
--  10. 执行结果核对（含预期结果）
--  11. 清理临时对象
-- =============================================================================

SET NAMES utf8mb4;
SET @db := DATABASE();

-- =============================================================================
-- 0. 会话与环境准备
-- =============================================================================

-- 记录原始设置，结束时恢复
SET @old_fk_checks := @@FOREIGN_KEY_CHECKS;
SET @old_sql_mode := @@SQL_MODE;

-- 基础数据插入顺序已按依赖排列，这里关闭外键检查仅用于兼容旧库中
-- 可能存在的历史脏数据（例如组织缺失的用户行），执行完立即恢复。
SET FOREIGN_KEY_CHECKS = 0;

-- =============================================================================
-- 1. 幂等辅助存储过程
-- -----------------------------------------------------------------------------
-- 说明：MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，这里统一用
--       information_schema 判重 + 动态 SQL 实现，脚本结束前删除这些过程。
-- =============================================================================

DROP PROCEDURE IF EXISTS init_add_column;
DROP PROCEDURE IF EXISTS init_add_index;
DROP PROCEDURE IF EXISTS init_drop_unique_by_cols;
DROP PROCEDURE IF EXISTS init_align_table;
DROP PROCEDURE IF EXISTS init_align_column;

DELIMITER $$

-- 1.1 表存在且列缺失时补列
CREATE PROCEDURE init_add_column(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_definition TEXT)
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = DATABASE() AND table_name = p_table)
     AND NOT EXISTS (SELECT 1 FROM information_schema.columns
                     WHERE table_schema = DATABASE() AND table_name = p_table
                       AND column_name = p_column) THEN
    SET @ddl := CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', p_column, '` ', p_definition);
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$

-- 1.2 表存在且索引缺失时补索引（p_unique=1 建唯一索引），列名清单需自带反引号
CREATE PROCEDURE init_add_index(IN p_table VARCHAR(64), IN p_index VARCHAR(64),
                                IN p_columns TEXT, IN p_unique TINYINT)
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = DATABASE() AND table_name = p_table)
     AND NOT EXISTS (SELECT 1 FROM information_schema.statistics
                     WHERE table_schema = DATABASE() AND table_name = p_table
                       AND index_name = p_index) THEN
    SET @ddl := CONCAT('ALTER TABLE `', p_table, '` ADD ',
                       IF(p_unique = 1, 'UNIQUE INDEX', 'INDEX'),
                       ' `', p_index, '` (', p_columns, ')');
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$

-- 1.3 按「列组合」删除旧的唯一索引（索引名可能因环境不同），
--     p_cols_sorted 为小写、升序、英文逗号分隔的列清单，例如 'name_key,owner_user_id'
CREATE PROCEDURE init_drop_unique_by_cols(IN p_table VARCHAR(64), IN p_cols_sorted VARCHAR(512))
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = DATABASE() AND table_name = p_table) THEN
    SET @drop_ddl := (
      SELECT CONCAT('ALTER TABLE `', p_table, '` ',
                    GROUP_CONCAT(CONCAT('DROP INDEX `', index_name, '`') SEPARATOR ', '))
      FROM (
        SELECT index_name
        FROM information_schema.statistics
        WHERE table_schema = DATABASE() AND table_name = p_table AND non_unique = 0
        GROUP BY index_name
        HAVING GROUP_CONCAT(LOWER(column_name) ORDER BY LOWER(column_name)) = p_cols_sorted
      ) x);
    IF @drop_ddl IS NOT NULL THEN
      PREPARE stmt FROM @drop_ddl;
      EXECUTE stmt;
      DEALLOCATE PREPARE stmt;
    END IF;
  END IF;
END$$

-- 1.4 表排序规则与目标不一致时整表转换（目标取自实际库 bank_statement）
CREATE PROCEDURE init_align_table(IN p_table VARCHAR(64), IN p_collation VARCHAR(64))
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = DATABASE() AND table_name = p_table
               AND table_collation <> p_collation) THEN
    SET @ddl := CONCAT('ALTER TABLE `', p_table,
                       '` CONVERT TO CHARACTER SET utf8mb4 COLLATE ', p_collation);
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$

-- 1.5 列排序规则与目标不一致时修改（用于 JOIN 公共列）
CREATE PROCEDURE init_align_column(IN p_table VARCHAR(64), IN p_column VARCHAR(64),
                                   IN p_definition TEXT, IN p_collation VARCHAR(64))
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = p_table
               AND column_name = p_column AND collation_name IS NOT NULL
               AND collation_name <> p_collation) THEN
    SET @ddl := CONCAT('ALTER TABLE `', p_table, '` MODIFY COLUMN `', p_column, '` ',
                       p_definition, ' COLLATE ', p_collation);
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$

DELIMITER ;

-- 目标排序规则：以实际库既有流水表为准，避免 JOIN 时 Illegal mix of collations
SET @target_collation := COALESCE(
  (SELECT table_collation FROM information_schema.tables
   WHERE table_schema = DATABASE() AND table_name = 'bank_statement'),
  'utf8mb4_0900_ai_ci');

-- =============================================================================
-- 2. 建表（空库从零初始化）
-- -----------------------------------------------------------------------------
-- 与 Hibernate ddl-auto=update 生成的物理结构保持一致（表名/列名/索引名/
-- 外键名均沿用现网结构），已存在时整表跳过，不修改现有表。
-- 建表顺序按外键依赖排列：organization -> user -> user_credential -> session。
-- =============================================================================

-- 2.1 组织架构
CREATE TABLE IF NOT EXISTS `organization` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(255) NOT NULL,
  `parent_ids` varchar(255) DEFAULT NULL,
  `type` tinyint NOT NULL,
  `parent_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `FKc30yedjwp9qw1f3nn2ytda7tj` (`parent_id`),
  CONSTRAINT `FKc30yedjwp9qw1f3nn2ytda7tj` FOREIGN KEY (`parent_id`) REFERENCES `organization` (`id`),
  CONSTRAINT `organization_chk_1` CHECK ((`type` between 0 and 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.2 用户
CREATE TABLE IF NOT EXISTS `user` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `avatar` varchar(255) DEFAULT NULL,
  `created_time` datetime(6) DEFAULT NULL,
  `gender` tinyint NOT NULL,
  `state` tinyint NOT NULL,
  `username` varchar(255) NOT NULL,
  `wx_openid` varchar(64) DEFAULT NULL,
  `organization_id` bigint DEFAULT NULL,
  `intro` varchar(255) DEFAULT NULL,
  `expire_time` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `UK_sb8bbouer5wak8vyiiy4pf2bx` (`username`),
  UNIQUE KEY `UK_l6i3hgblplb1carseoby2ok72` (`wx_openid`),
  KEY `FK9o02c5db97siwu48bqivpo4c0` (`organization_id`),
  CONSTRAINT `FK9o02c5db97siwu48bqivpo4c0` FOREIGN KEY (`organization_id`) REFERENCES `organization` (`id`),
  CONSTRAINT `user_chk_1` CHECK ((`gender` between 0 and 1)),
  CONSTRAINT `user_chk_2` CHECK ((`state` between 0 and 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.3 登录凭证
CREATE TABLE IF NOT EXISTS `user_credential` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `credential` varchar(255) NOT NULL,
  `identifier` varchar(255) NOT NULL,
  `identity_type` tinyint DEFAULT NULL,
  `user_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `FK6y499rs9ocqqa3kdpu2f32m86` (`user_id`),
  CONSTRAINT `FK6y499rs9ocqqa3kdpu2f32m86` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
  CONSTRAINT `user_credential_chk_1` CHECK ((`identity_type` between 0 and 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.4 登录会话
CREATE TABLE IF NOT EXISTS `session` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `data` longtext,
  `expire_time` datetime(6) NOT NULL,
  `last_login_time` datetime(6) NOT NULL,
  `last_modified_time` datetime(6) DEFAULT NULL,
  `token` varchar(255) NOT NULL,
  `credential_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `FKg65wpogd8ymr8lpth9m583sja` (`credential_id`),
  CONSTRAINT `FKg65wpogd8ymr8lpth9m583sja` FOREIGN KEY (`credential_id`) REFERENCES `user_credential` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.5 角色
CREATE TABLE IF NOT EXISTS `role` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `available` bit(1) DEFAULT NULL,
  `description` varchar(255) DEFAULT NULL,
  `name` varchar(255) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `UK_8sewwnpamngi6b1dwaa88askk` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.6 权限资源（菜单 type=0 / 按钮 type=1）
CREATE TABLE IF NOT EXISTS `resource` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `icon` varchar(255) DEFAULT NULL,
  `name` varchar(255) DEFAULT NULL,
  `parent_ids` varchar(255) DEFAULT NULL,
  `permission` varchar(255) DEFAULT NULL,
  `type` tinyint DEFAULT NULL,
  `url` varchar(255) DEFAULT NULL,
  `parent_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `FKs2byvqo0b2enh3rltln5mmvyl` (`parent_id`),
  CONSTRAINT `FKs2byvqo0b2enh3rltln5mmvyl` FOREIGN KEY (`parent_id`) REFERENCES `resource` (`id`),
  CONSTRAINT `resource_chk_1` CHECK ((`type` between 0 and 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.7 角色-权限
CREATE TABLE IF NOT EXISTS `role_resource` (
  `role_id` bigint NOT NULL,
  `resource_id` bigint NOT NULL,
  PRIMARY KEY (`role_id`, `resource_id`),
  KEY `FKr2orp5em3dob6f299ra9oyexr` (`resource_id`),
  CONSTRAINT `FKh8lunkrwoyio367ec8y12bis1` FOREIGN KEY (`role_id`) REFERENCES `role` (`id`),
  CONSTRAINT `FKr2orp5em3dob6f299ra9oyexr` FOREIGN KEY (`resource_id`) REFERENCES `resource` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.8 用户-角色
CREATE TABLE IF NOT EXISTS `user_role` (
  `user_id` bigint NOT NULL,
  `role_id` bigint NOT NULL,
  PRIMARY KEY (`user_id`, `role_id`),
  KEY `FKa68196081fvovjhkek5m97n3y` (`role_id`),
  CONSTRAINT `FKa68196081fvovjhkek5m97n3y` FOREIGN KEY (`role_id`) REFERENCES `role` (`id`),
  CONSTRAINT `FKfgsgxvihks805qcq8sq26ab7c` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.9 对象存储配置
CREATE TABLE IF NOT EXISTS `storage_config` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `access_key` varchar(255) DEFAULT NULL,
  `address` varchar(255) DEFAULT NULL,
  `bucket_name` varchar(255) DEFAULT NULL,
  `create_time` datetime(6) DEFAULT NULL,
  `create_user` varchar(255) DEFAULT NULL,
  `endpoint` varchar(255) DEFAULT NULL,
  `is_default` bit(1) DEFAULT NULL,
  `name` varchar(255) DEFAULT NULL,
  `secret_key` varchar(255) DEFAULT NULL,
  `storage_id` varchar(255) DEFAULT NULL,
  `storage_path` varchar(255) DEFAULT NULL,
  `type` tinyint DEFAULT NULL,
  PRIMARY KEY (`id`),
  CONSTRAINT `storage_config_chk_1` CHECK ((`type` between 0 and 3))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.10 对象存储文件
CREATE TABLE IF NOT EXISTS `storage_file` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `create_time` datetime(6) DEFAULT NULL,
  `create_user` varchar(255) DEFAULT NULL,
  `key` varchar(255) DEFAULT NULL,
  `name` varchar(255) DEFAULT NULL,
  `size` bigint DEFAULT NULL,
  `storage_id` varchar(255) DEFAULT NULL,
  `type` varchar(255) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `UK575ag81fcckiyb7jxbu657s10` (`key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.11 领域事件
CREATE TABLE IF NOT EXISTS `stored_event` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `event_body` longtext,
  `occurred_on` datetime(6) DEFAULT NULL,
  `type_name` varchar(255) DEFAULT NULL,
  `user_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `FK4y0r4thyym073n8jo5a5pci88` (`user_id`),
  CONSTRAINT `FK4y0r4thyym073n8jo5a5pci88` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 2.12 银行流水单
CREATE TABLE IF NOT EXISTS `bank_statement` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `account_holder` varchar(128) DEFAULT NULL COMMENT '账户户名',
  `account_holder_norm` varchar(128) DEFAULT NULL COMMENT '户名归一化（去空白 + 小写），用于户名筛选与分析口径判定',
  `account_no_digits` varchar(64) DEFAULT NULL COMMENT '账号仅数字，用于可见账户字典与自转判定',
  `account_no` varchar(64) DEFAULT NULL COMMENT '账号/卡号',
  `apply_time` varchar(64) DEFAULT NULL COMMENT '流水申请/导出时间（PDF 显示的查询时间）',
  `bank_code` varchar(32) DEFAULT NULL COMMENT '银行编码：PSBC=邮储银行 GXRCB=广西农商联合银行 ABCHX=农行 GLYH=桂林银行 GLGMCZYH=桂林国民村镇银行',
  `bank_name` varchar(128) DEFAULT NULL COMMENT '银行名称（PDF 中读取到的全称）',
  `create_time` datetime(6) DEFAULT NULL COMMENT '创建时间（入库时间）',
  `create_user` varchar(64) DEFAULT NULL COMMENT '创建人（导入操作人用户名）',
  `currency` varchar(16) DEFAULT NULL COMMENT '币种，如人民币/美元',
  `end_date` date DEFAULT NULL COMMENT '流水结束日期（账期结束）',
  `expense_count` int DEFAULT NULL COMMENT '支出笔数',
  `income_count` int DEFAULT NULL COMMENT '收入笔数',
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id（导入人所属组织），数据隔离依据；NULL 视为根节点数据',
  `org_name` varchar(128) DEFAULT NULL COMMENT '数据归属组织名称快照',
  `raw_ocr_text` longtext COMMENT '原始解析文本（PDFBox 抽取的全文本，用于追溯和排查）',
  `source_file_key` varchar(256) DEFAULT NULL COMMENT '原始文件在对象存储中的 key，用于下载原文件',
  `source_file_name` varchar(256) DEFAULT NULL COMMENT '上传的原始文件名（含扩展名）',
  `start_date` date DEFAULT NULL COMMENT '流水起始日期（账期开始）',
  `total_expense` decimal(18,2) DEFAULT NULL COMMENT '支出合计金额',
  `total_income` decimal(18,2) DEFAULT NULL COMMENT '收入合计金额',
  `transaction_count` int DEFAULT NULL COMMENT '实际入库的交易明细笔数',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_bank_statement_identity` (`bank_code`,`account_no`,`start_date`,`end_date`),
  KEY `idx_bank_statement_bank_code` (`bank_code`),
  KEY `idx_bank_statement_account_no` (`account_no`),
  KEY `idx_bank_statement_org_id` (`org_id`),
  KEY `idx_bs_holder_norm` (`account_holder_norm`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='银行流水单：一条记录=某银行某账号某账期的一份对账单解析结果，判重键=银行编码+账号+起止日期';

-- 2.13 流水单分享
CREATE TABLE IF NOT EXISTS `bank_statement_share` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `create_time` datetime(6) DEFAULT NULL COMMENT '分享时间',
  `granted_by_name` varchar(64) DEFAULT NULL COMMENT '分享操作人用户名快照',
  `granted_by_user_id` bigint DEFAULT NULL COMMENT '分享操作人 id',
  `grantee_name` varchar(64) DEFAULT NULL COMMENT '被分享用户名快照',
  `grantee_user_id` bigint NOT NULL COMMENT '被分享用户 id',
  `statement_id` bigint NOT NULL COMMENT '被分享的流水单 id',
  PRIMARY KEY (`id`),
  KEY `idx_bs_share_statement` (`statement_id`),
  KEY `idx_bs_share_grantee` (`grantee_user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='银行流水单共享记录：被分享用户可在数据隔离范围之外查看该流水单';

-- 2.14 流水明细
CREATE TABLE IF NOT EXISTS `bank_statement_transaction` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `amount` decimal(18,2) DEFAULT NULL COMMENT '交易金额（带符号：正数=收入，负数=支出）',
  `amount_sign_explicit` bit(1) DEFAULT NULL COMMENT '金额正负号是否由 PDF 显式给出（false=靠借贷标志推导）',
  `balance` decimal(18,2) DEFAULT NULL COMMENT '交易后账户余额',
  `channel` varchar(64) DEFAULT NULL COMMENT '交易渠道（如网银/手机银行/柜面/ATM）',
  `counterparty_account` varchar(64) DEFAULT NULL COMMENT '对方账号',
  `counterparty_account_digits` varchar(64) DEFAULT NULL COMMENT '对方账号仅数字（自转账号比对用）',
  `counterparty_name` varchar(128) DEFAULT NULL COMMENT '对方户名',
  `counterparty_name_norm` varchar(128) DEFAULT NULL COMMENT '对手户名归一化（去空白 + 小写），等价分析接口的 normalizeCounterpartyName',
  `cash_flag` tinyint NOT NULL DEFAULT '0' COMMENT '取现标志：0=非取现 1=取现 2=钱包提现排除',
  `cash_keywords` varchar(64) DEFAULT NULL COMMENT '命中的取现关键词，逗号分隔',
  `summary_category` varchar(32) DEFAULT NULL COMMENT '摘要分类：工资/利息/手续费/转账/消费/其他',
  `direction` varchar(8) DEFAULT NULL COMMENT '借贷标志：出=支出，入=收入',
  `raw_direction` varchar(8) DEFAULT NULL COMMENT '数据源原始方向（如微信证明的「其他」）',
  `ocr_direction` varchar(8) DEFAULT NULL COMMENT 'OCR 原始识别出的借贷标志（用于和 direction 比对校验）',
  `postscript` varchar(500) DEFAULT NULL COMMENT '附言',
  `purpose` varchar(500) DEFAULT NULL COMMENT '用途',
  `remark` varchar(500) DEFAULT NULL COMMENT '备注',
  `seq_no` int DEFAULT NULL COMMENT '交易序号（PDF 明细中的行号）',
  `summary` varchar(500) DEFAULT NULL COMMENT '摘要',
  `trans_date` date DEFAULT NULL COMMENT '交易日期',
  `trans_date_time` datetime(6) DEFAULT NULL COMMENT '完整交易时间（交易日期+交易时间合并）',
  `trans_time` varchar(16) DEFAULT NULL COMMENT '交易时间（HH:mm:ss，部分银行无此列）',
  `statement_id` bigint NOT NULL COMMENT '所属银行流水单（bank_statement.id）',
  PRIMARY KEY (`id`),
  KEY `idx_bank_statement_tx_statement` (`statement_id`),
  KEY `idx_bank_statement_tx_date` (`trans_date`),
  KEY `idx_bank_statement_tx_statement_date` (`statement_id`,`trans_date`),
  KEY `idx_bank_statement_tx_statement_seq` (`statement_id`,`seq_no`),
  KEY `idx_tx_norm_name` (`counterparty_name_norm`),
  KEY `idx_tx_cash` (`cash_flag`,`statement_id`),
  KEY `idx_tx_stmt_dir_date` (`statement_id`,`direction`,`trans_date`),
  KEY `idx_tx_stmt_norm` (`statement_id`,`counterparty_name_norm`),
  CONSTRAINT `FKj5swi14pomd2jpwyevkl5q7l1` FOREIGN KEY (`statement_id`) REFERENCES `bank_statement` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='银行流水交易明细：一份对账单下的逐笔交易记录';

-- 2.15 征信报告
CREATE TABLE IF NOT EXISTS `credit_report` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `active_credit_card_count` int DEFAULT NULL COMMENT '未结清/未销户的信用卡账户数',
  `active_loan_count` int DEFAULT NULL COMMENT '未结清/未销户的贷款账户数',
  `create_time` datetime(6) DEFAULT NULL COMMENT '创建时间（入库时间）',
  `create_user` varchar(64) DEFAULT NULL COMMENT '创建人（导入操作人用户名）',
  `credit_card_count` int DEFAULT NULL COMMENT '信用卡账户数（含已销户，来自信息概要）',
  `guarantee_for_company_count` int DEFAULT NULL COMMENT '相关还款责任账户数（为他人/企业担保）',
  `id_no` varchar(64) DEFAULT NULL COMMENT '证件号码',
  `id_type` varchar(32) DEFAULT NULL COMMENT '证件类型：身份证/护照等',
  `loan_count` int DEFAULT NULL COMMENT '贷款账户数（购房贷款+其他贷款，含已结清）',
  `marital_status` varchar(16) DEFAULT NULL COMMENT '婚姻状况：已婚/未婚/未知',
  `name` varchar(64) DEFAULT NULL COMMENT '被查询人姓名',
  `raw_pdf_path` varchar(256) DEFAULT NULL COMMENT '原始 PDF 文件路径',
  `raw_text` longtext COMMENT '原始 PDF 抽取文本（PDFBox 全文，用于追溯和排查）',
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id（上传人所属组织），数据隔离依据；NULL 视为根节点数据',
  `report_no` varchar(64) NOT NULL COMMENT '报告编号（征信报告右上角，全局唯一，判重依据）',
  `report_time` datetime(6) DEFAULT NULL COMMENT '报告生成时间',
  `report_type` varchar(16) DEFAULT NULL COMMENT '报告类型：PERSONAL=个人信用报告 CORP=企业信用报告',
  `zhongzheng_code` varchar(64) DEFAULT NULL COMMENT '中征码（企业信用报告）',
  `org_code` varchar(64) DEFAULT NULL COMMENT '组织机构代码（企业信用报告）',
  `query_org` varchar(256) DEFAULT NULL COMMENT '查询机构',
  `guarantee_for_person_count` int DEFAULT NULL COMMENT '相关还款责任账户数（为个人担保）',
  `overdue_account_count` int DEFAULT NULL COMMENT '发生过逾期的账户数（个人报告信息概要）',
  `overdue_90_count` int DEFAULT NULL COMMENT '发生过 90 天以上逾期的账户数（个人报告信息概要）',
  `economic_type` varchar(64) DEFAULT NULL COMMENT '经济类型（企业）',
  `organization_type` varchar(64) DEFAULT NULL COMMENT '组织机构类型（企业）',
  `enterprise_scale` varchar(64) DEFAULT NULL COMMENT '企业规模（企业）',
  `industry` varchar(128) DEFAULT NULL COMMENT '所属行业（企业）',
  `establish_year` int DEFAULT NULL COMMENT '成立年份（企业）',
  `reg_address` varchar(512) DEFAULT NULL COMMENT '登记地址（企业）',
  `office_address` varchar(512) DEFAULT NULL COMMENT '办公/经营地址（企业）',
  `business_status` varchar(64) DEFAULT NULL COMMENT '存续状态（企业）',
  `registered_capital` decimal(18,2) DEFAULT NULL COMMENT '注册资本折人民币合计（元）',
  `legal_representative` varchar(64) DEFAULT NULL COMMENT '法定代表人（企业）',
  `actual_controller` varchar(128) DEFAULT NULL COMMENT '实际控制人（企业）',
  `main_shareholder` varchar(256) DEFAULT NULL COMMENT '主要出资方（企业，名称+比例）',
  `shareholder_count` int DEFAULT NULL COMMENT '出资方数量（企业）',
  `credit_org_count` int DEFAULT NULL COMMENT '发生信贷交易的机构数（企业）',
  `first_credit_year` int DEFAULT NULL COMMENT '首次有信贷交易的年份（企业）',
  `unclosed_org_count` int DEFAULT NULL COMMENT '当前有未结清信贷交易的机构数（企业）',
  `loan_balance` decimal(18,2) DEFAULT NULL COMMENT '借贷交易余额（元）',
  `guarantee_balance` decimal(18,2) DEFAULT NULL COMMENT '担保交易余额（元）',
  `recovered_balance` decimal(18,2) DEFAULT NULL COMMENT '被追偿余额（元）',
  `attention_balance` decimal(18,2) DEFAULT NULL COMMENT '借贷关注类余额（元）',
  `bad_balance` decimal(18,2) DEFAULT NULL COMMENT '借贷不良类余额（元）',
  `unclosed_account_count` int DEFAULT NULL COMMENT '未结清账户数（企业）',
  `unclosed_balance` decimal(18,2) DEFAULT NULL COMMENT '未结清余额（元）',
  `non_credit_account_count` int DEFAULT NULL COMMENT '非信贷交易账户数',
  `tax_arrears_count` int DEFAULT NULL COMMENT '欠税记录条数',
  `civil_judgment_count` int DEFAULT NULL COMMENT '民事判决记录条数',
  `enforcement_count` int DEFAULT NULL COMMENT '强制执行记录条数',
  `penalty_count` int DEFAULT NULL COMMENT '行政处罚记录条数',
  `non_revolving_total` decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度总额（元）',
  `non_revolving_used` decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度已用（元）',
  `non_revolving_available` decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度剩余可用（元）',
  `revolving_total` decimal(18,2) DEFAULT NULL COMMENT '循环信用额度总额（元）',
  `revolving_used` decimal(18,2) DEFAULT NULL COMMENT '循环信用额度已用（元）',
  `revolving_available` decimal(18,2) DEFAULT NULL COMMENT '循环信用额度剩余可用（元）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_credit_report_no` (`report_no`),
  KEY `idx_credit_report_id_no` (`id_no`),
  KEY `idx_credit_report_name` (`name`),
  KEY `idx_credit_report_org_id` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='信用报告：一行=一份征信报告的表头与概要统计（个人/企业共用），判重键=报告编号 report_no';

-- 2.16 征信报告明细
CREATE TABLE IF NOT EXISTS `credit_report_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `account_no` varchar(64) DEFAULT NULL COMMENT '账号（信用卡/贷款，如有）',
  `amount` decimal(18,2) DEFAULT NULL COMMENT '金额：信用卡=信用额度 贷款=发放金额 担保=相关还款责任金额',
  `balance` decimal(18,2) DEFAULT NULL COMMENT '当前余额（贷款/担保使用）',
  `contract_no` varchar(512) DEFAULT NULL COMMENT '保证合同编号（仅 GUARANTEE 使用）',
  `currency` varchar(16) DEFAULT NULL COMMENT '币种：人民币/美元',
  `expiry_date` date DEFAULT NULL COMMENT '到期日期（贷款：到期日；信用卡销户：销户月份；担保：额度有效期）',
  `guarantee_company_id_no` varchar(512) DEFAULT NULL COMMENT '被担保企业的证件号码/中征码（仅 GUARANTEE 使用）',
  `guarantee_company_id_type` varchar(64) DEFAULT NULL COMMENT '被担保企业的证件类型：中征码/统一社会信用代码（仅 GUARANTEE 使用）',
  `guarantee_company_name` varchar(512) DEFAULT NULL COMMENT '被担保企业名称（仅 GUARANTEE 使用）',
  `item_no` int DEFAULT NULL COMMENT '报告内序号（1 起，对应 PDF 中的序号 1、2…）',
  `item_type` varchar(32) DEFAULT NULL COMMENT '条目类型：CREDIT_CARD=信用卡 LOAN=贷款 GUARANTEE=担保 CREDIT_LINE=授信 BILL=票据 ORG_QUERY=机构查询 PERSON_QUERY=个人查询',
  `open_date` date DEFAULT NULL COMMENT '发放/授信/担保日期（信用卡、贷款、担保使用）',
  `org_name` varchar(256) DEFAULT NULL COMMENT '机构/银行名称（放款机构、发卡行、担保权人、查询机构）',
  `product_type` varchar(128) DEFAULT NULL COMMENT '产品类型：贷记卡/个人经营性贷款/个人住房商业贷款/流动资金贷款等',
  `query_date` date DEFAULT NULL COMMENT '查询日期（仅 ORG_QUERY / PERSON_QUERY 使用）',
  `query_reason` varchar(128) DEFAULT NULL COMMENT '查询原因：贷后管理/贷款审批/担保资格审查/信用卡审批/本人查询等（仅 QUERY 使用）',
  `query_subject` varchar(64) DEFAULT NULL COMMENT '查询主体：本人/机构（仅 QUERY 使用）',
  `raw_sentence` varchar(2000) DEFAULT NULL COMMENT 'PDF 中该条目的原始完整句子，用于追溯核对',
  `responsibility_type` varchar(16) DEFAULT NULL COMMENT '责任人类型：保证人/抵押人等（仅 GUARANTEE 使用）',
  `status` varchar(64) DEFAULT NULL COMMENT '账户状态：未结清/已结清/已销户/可循环使用/当前无逾期等',
  `risk_class` varchar(32) DEFAULT NULL COMMENT '五级分类：正常/关注/次级/可疑/损失/违约/未分类（企业报告）',
  `overdue_amount` decimal(18,2) DEFAULT NULL COMMENT '逾期总额（企业报告，元）',
  `overdue_principal` decimal(18,2) DEFAULT NULL COMMENT '逾期本金（企业报告，元）',
  `overdue_months` int DEFAULT NULL COMMENT '逾期月数（企业报告）',
  `close_date` date DEFAULT NULL COMMENT '关闭/结清日期（企业已结清信贷）',
  `last_repay_date` date DEFAULT NULL COMMENT '最近一次还款日期',
  `last_repay_amount` decimal(18,2) DEFAULT NULL COMMENT '最近一次还款金额（元）',
  `last_repay_form` varchar(64) DEFAULT NULL COMMENT '最近一次还款形式：正常还款/提前还款等',
  `report_date` date DEFAULT NULL COMMENT '信息报告日期',
  `tail_no` varchar(32) DEFAULT NULL COMMENT '卡片尾号（仅 CREDIT_CARD 使用）',
  `used_amount` decimal(18,2) DEFAULT NULL COMMENT '已使用额度（仅 CREDIT_CARD 使用）',
  `credit_report_id` bigint NOT NULL COMMENT '所属征信报告（credit_report.id）',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_credit_report_item` (`credit_report_id`,`item_type`,`item_no`,`org_name`),
  KEY `idx_cri_report_id` (`credit_report_id`),
  KEY `idx_cri_type` (`item_type`),
  KEY `idx_cri_org` (`org_name`),
  CONSTRAINT `FKcbqkxdn0i01n4uqd2x0yu6wkr` FOREIGN KEY (`credit_report_id`) REFERENCES `credit_report` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='征信报告明细：混合存放信用卡/贷款/担保/授信/票据/查询记录，用 item_type 区分，各类型只填自己的字段';

-- 2.17 关键词分组
CREATE TABLE IF NOT EXISTS `keyword_group` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `builtin` bit(1) NOT NULL COMMENT '是否系统预置分组：不可删除，可修改关键词与启停',
  `create_time` datetime(6) DEFAULT NULL COMMENT '创建时间',
  `direction` varchar(16) NOT NULL COMMENT '方向范围：ALL=全部，IN=仅入账，OUT=仅出账',
  `enabled` bit(1) NOT NULL COMMENT '是否启用：停用后不参与统计',
  `fields` varchar(128) NOT NULL COMMENT '匹配字段：remark=备注，summary=摘要，多个用逗号分隔',
  `keywords` varchar(512) NOT NULL COMMENT '关键词，多个用逗号分隔',
  `name` varchar(128) NOT NULL COMMENT '分组名称，如 借款/还款、工资/货款',
  `remark` varchar(255) DEFAULT NULL COMMENT '备注',
  `update_time` datetime(6) DEFAULT NULL COMMENT '更新时间',
  `owner_user_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_keyword_group_owner_name` (`owner_user_id`,`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='流水关键词分组：组名、关键词、匹配字段与方向范围，可手工维护';

-- 2.18 网贷平台关键词库
CREATE TABLE IF NOT EXISTS `lending_platform` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `create_time` datetime(6) DEFAULT NULL COMMENT '创建时间',
  `enabled` bit(1) NOT NULL COMMENT '是否启用：停用后不参与匹配',
  `keywords` varchar(512) NOT NULL COMMENT '匹配关键词，多个用英文逗号分隔；命中对手户名或摘要即判为网贷相关',
  `name` varchar(128) NOT NULL COMMENT '平台/产品名称，如 借呗、微粒贷',
  `remark` varchar(255) DEFAULT NULL COMMENT '备注',
  `update_time` datetime(6) DEFAULT NULL COMMENT '更新时间',
  `builtin` bit(1) NOT NULL COMMENT '是否系统内置兜底平台：不可删除，仅在正式平台都未命中时参与匹配',
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_lending_platform_org_name` (`org_id`,`name`),
  KEY `idx_lending_platform_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='网贷平台关键词库：平台名称加匹配关键词，可手工维护';

-- 2.19 网贷命中记录（派生数据）
CREATE TABLE IF NOT EXISTS `lending_transaction_match` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `account_no` varchar(64) DEFAULT NULL COMMENT '账号快照',
  `amount` decimal(18,2) DEFAULT NULL COMMENT '交易金额快照（带符号：正数=收入，负数=支出）',
  `bank_name` varchar(128) DEFAULT NULL COMMENT '银行名称快照',
  `counterparty_name` varchar(128) DEFAULT NULL COMMENT '对方户名快照',
  `create_time` datetime(6) DEFAULT NULL COMMENT '匹配时间',
  `direction` varchar(8) DEFAULT NULL COMMENT '借贷标志快照：入=收入，出=支出，其他=不计收支',
  `keyword` varchar(64) NOT NULL COMMENT '命中的关键词',
  `matched_field` varchar(32) NOT NULL COMMENT '命中字段：COUNTERPARTY_NAME=对方户名，SUMMARY=摘要',
  `platform_id` bigint NOT NULL COMMENT '命中的平台 id',
  `platform_name` varchar(128) NOT NULL COMMENT '命中的平台名称快照',
  `statement_id` bigint NOT NULL COMMENT '所属流水单 id（bank_statement.id）',
  `summary` varchar(500) DEFAULT NULL COMMENT '摘要快照',
  `trans_date` date DEFAULT NULL COMMENT '交易日期快照',
  `trans_month` varchar(7) DEFAULT NULL COMMENT '交易月份（yyyy-MM），按交易日期生成',
  `transaction_id` bigint NOT NULL COMMENT '银行流水明细 id（bank_statement_transaction.id）',
  `account_holder` varchar(128) DEFAULT NULL COMMENT '账户户名快照，作为客户归属维度（bank_statement.account_holder）',
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_lending_match_org_tx` (`org_id`,`transaction_id`),
  KEY `idx_lending_match_month` (`trans_month`),
  KEY `idx_lending_match_platform` (`platform_id`),
  KEY `idx_lending_match_direction` (`direction`),
  KEY `idx_lending_match_statement` (`statement_id`),
  KEY `idx_lending_match_holder` (`account_holder`),
  KEY `idx_lending_match_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='网贷命中记录：一笔流水最多一条，保存命中的平台、关键词与流水快照，可整表重建';

-- 2.20 交易对手主数据（派生数据）
--      注意：name_key 必须与既有表排序规则一致，应用层已做去空白+小写归一化，
--      用默认 ai_ci 会把全角/半角、大小写变体判为相等而撞唯一键。
CREATE TABLE IF NOT EXISTS `risk_counterparty` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `account_count` int DEFAULT NULL COMMENT '对手账号个数',
  `account_nos` varchar(1024) DEFAULT NULL COMMENT '对手卡号/账号，多个用逗号分隔',
  `consumer` bit(1) NOT NULL COMMENT '是否消费型大众对手：true=已剔除，不进入默认对手列表',
  `consumer_rules` varchar(512) DEFAULT NULL COMMENT '命中的剔除规则关键词，多个用逗号分隔',
  `display_name` varchar(255) DEFAULT NULL COMMENT '展示用对手名称（出现频次最高的原始名称）',
  `expense_count` int DEFAULT NULL COMMENT '出账笔数',
  `expense_total` decimal(18,2) DEFAULT NULL COMMENT '出账合计',
  `first_date` date DEFAULT NULL COMMENT '最早交易日期',
  `holder_count` int DEFAULT NULL COMMENT '涉及客户（户主）数',
  `income_count` int DEFAULT NULL COMMENT '入账笔数',
  `income_total` decimal(18,2) DEFAULT NULL COMMENT '入账合计',
  `last_date` date DEFAULT NULL COMMENT '最近交易日期',
  `name_key` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `sync_time` datetime(6) DEFAULT NULL COMMENT '本次沉淀时间',
  `txn_count` int DEFAULT NULL COMMENT '交易笔数',
  `owner_user_id` bigint DEFAULT NULL,
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_counterparty_org_name` (`org_id`,`name_key`),
  KEY `idx_risk_counterparty_consumer` (`consumer`),
  KEY `idx_risk_counterparty_txn_count` (`txn_count`),
  KEY `idx_risk_counterparty_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='交易对手主数据：由流水沉淀，一行=一个清洗后的对手名称（含多个账号）';

-- 2.21 消费型对手剔除规则（预置规则由应用启动时补齐）
CREATE TABLE IF NOT EXISTS `risk_exclusion_rule` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `builtin` bit(1) NOT NULL COMMENT '是否系统预置：预置规则不可删除，可停用',
  `category` varchar(64) DEFAULT NULL COMMENT '分类，如 电商/外卖/支付/出行',
  `create_time` datetime(6) DEFAULT NULL COMMENT '创建时间',
  `enabled` bit(1) NOT NULL COMMENT '是否启用',
  `keyword` varchar(128) NOT NULL COMMENT '关键词或名单名称',
  `match_type` varchar(16) NOT NULL COMMENT '匹配方式：CONTAINS=包含，EXACT=完全一致',
  `remark` varchar(255) DEFAULT NULL COMMENT '说明',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_exclusion_keyword` (`keyword`,`match_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费型对手剔除规则：关键词 + 匹配方式，可增删启停';

-- 2.22 风险标签定义（预置标签由应用启动时补齐）
CREATE TABLE IF NOT EXISTS `risk_tag` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `builtin` bit(1) NOT NULL COMMENT '是否系统预置标签',
  `code` varchar(64) NOT NULL COMMENT '标签编码，如 FUNDER / BLACKLIST_CUSTOMER / CONSUMER',
  `color` varchar(32) DEFAULT NULL COMMENT '标签颜色（Element Plus 语义色：danger/warning/success/info/primary）',
  `description` varchar(255) DEFAULT NULL COMMENT '说明',
  `name` varchar(64) NOT NULL COMMENT '标签名称，如 民间资方 / 黑名单客户',
  `sort_order` int DEFAULT NULL COMMENT '排序号',
  `subject_type` varchar(16) NOT NULL COMMENT '适用主体类型：COUNTERPARTY=交易对手，CUSTOMER=客户',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_tag_code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='风险标签定义：标签编码、名称、适用主体类型与颜色';

-- 2.23 标签挂载关系
CREATE TABLE IF NOT EXISTS `risk_tag_link` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `create_time` datetime(6) DEFAULT NULL COMMENT '标记时间',
  `create_user` varchar(64) DEFAULT NULL COMMENT '标记人',
  `source` varchar(16) NOT NULL COMMENT '标签来源：MANUAL=手工标记，SYSTEM=系统规则',
  `subject_key` varchar(255) NOT NULL COMMENT '主体键：清洗后的名称（去空白+小写）',
  `subject_type` varchar(16) NOT NULL COMMENT '主体类型：COUNTERPARTY=交易对手，CUSTOMER=客户',
  `tag_id` bigint NOT NULL COMMENT '标签 id（risk_tag.id）',
  `owner_user_id` bigint DEFAULT NULL,
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_tag_link_org` (`subject_type`,`subject_key`,`tag_id`,`org_id`),
  KEY `idx_risk_tag_link_subject` (`subject_type`,`subject_key`),
  KEY `idx_risk_tag_link_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='标签挂载关系：主体（对手/客户）+ 标签，一个主体可有多个标签，区分手工与系统来源';

-- 2.24 风控指标阈值配置（组织默认 + 产品级覆盖）
CREATE TABLE IF NOT EXISTS `risk_metric_config` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `org_id` bigint NOT NULL DEFAULT 1 COMMENT '组织 id：组织级默认值',
  `product_code` varchar(64) NOT NULL DEFAULT '' COMMENT '产品编码：空=组织默认，非空=产品级覆盖',
  `param_key` varchar(64) NOT NULL COMMENT '参数键',
  `param_value` varchar(512) NOT NULL COMMENT '参数值（数值/布尔/逗号分隔词表）',
  `remark` varchar(255) DEFAULT NULL COMMENT '说明',
  `updated_by` varchar(64) DEFAULT NULL COMMENT '最后修改人',
  `updated_at` datetime(6) DEFAULT NULL COMMENT '最后修改时间',
  `created_at` datetime(6) DEFAULT NULL COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_metric_config` (`org_id`,`product_code`,`param_key`),
  KEY `idx_risk_metric_config_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='风控指标阈值与参数：组织默认 + 产品级覆盖';

-- 2.25 风控指标快照（同一户名+区间+指标一行，Web/小程序/报告同源）
CREATE TABLE IF NOT EXISTS `risk_metric_snapshot` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `org_id` bigint NOT NULL COMMENT '数据归属组织',
  `holder_norm` varchar(128) NOT NULL COMMENT '户名归一化',
  `holder_name` varchar(128) DEFAULT NULL COMMENT '户名展示值',
  `period_start` date NOT NULL COMMENT '统计起始日',
  `period_end` date NOT NULL COMMENT '统计结束日',
  `metric_code` varchar(32) NOT NULL COMMENT '指标编码：R01/B06/D14…',
  `metric_value` decimal(18,4) DEFAULT NULL COMMENT '指标数值（比率按小数存）',
  `metric_json` longtext COMMENT '指标明细 JSON（对手、月份、平台、命中明细）',
  `data_version` bigint DEFAULT NULL COMMENT '数据版本，用于复算追溯',
  `created_at` datetime(6) DEFAULT NULL COMMENT '生成时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_risk_metric_snapshot` (`org_id`,`holder_norm`,`period_start`,`period_end`,`metric_code`),
  KEY `idx_rms_holder_period` (`holder_norm`,`period_start`,`period_end`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='风控指标快照：同一户名+区间+指标一行，Web/小程序/报告同源';

-- 2.26 关联方名单（法人/股东/实控人/亲属/关联公司，按主体户名维护）
CREATE TABLE IF NOT EXISTS `related_party` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `org_id` bigint NOT NULL DEFAULT 1 COMMENT '数据归属组织',
  `subject_holder_norm` varchar(128) NOT NULL COMMENT '主体户名归一化',
  `subject_holder` varchar(128) DEFAULT NULL COMMENT '主体户名展示值',
  `party_name` varchar(255) DEFAULT NULL COMMENT '关联方名称',
  `party_name_key` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '关联方名称归一化（去空白+小写）',
  `relation_type` varchar(32) DEFAULT NULL COMMENT '关系类型：LEGAL_PERSON/SHAREHOLDER/CONTROLLER/RELATIVE/RELATED_COMPANY/OTHER',
  `id_no` varchar(64) DEFAULT NULL COMMENT '证件号',
  `account_no` varchar(64) DEFAULT NULL COMMENT '关联账号',
  `source` varchar(16) DEFAULT NULL COMMENT '来源：MANUAL/IMPORT',
  `active` bit(1) NOT NULL DEFAULT b'1' COMMENT '是否生效',
  `remark` varchar(255) DEFAULT NULL COMMENT '备注',
  `created_by` varchar(64) DEFAULT NULL COMMENT '创建人',
  `created_at` datetime(6) DEFAULT NULL COMMENT '创建时间',
  `updated_at` datetime(6) DEFAULT NULL COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_related_party_org_subject_party` (`org_id`,`subject_holder_norm`,`party_name_key`),
  KEY `idx_related_party_subject` (`subject_holder_norm`),
  KEY `idx_related_party_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='关联方名单：法人/股东/实控人/亲属/关联公司，按主体户名维护';

-- 2.27 风控指标/报告访问与配置变更审计
CREATE TABLE IF NOT EXISTS `risk_metric_audit` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织',
  `user_id` bigint DEFAULT NULL COMMENT '操作人 id',
  `username` varchar(64) DEFAULT NULL COMMENT '操作人用户名',
  `action` varchar(32) NOT NULL COMMENT '动作：METRIC_VIEW/REPORT_VIEW/REPORT_EXPORT/CONFIG_UPDATE/RELATED_PARTY_SAVE/RELATED_PARTY_DELETE/COUNTERPARTY_CATEGORY',
  `target_type` varchar(32) DEFAULT NULL COMMENT '对象类型',
  `target_key` varchar(128) DEFAULT NULL COMMENT '对象键（报告 id/参数键/关联方 id 等）',
  `account_holder` varchar(128) DEFAULT NULL COMMENT '客户户名',
  `detail` text COMMENT '明细',
  `created_at` datetime(6) DEFAULT NULL COMMENT '操作时间',
  PRIMARY KEY (`id`),
  KEY `idx_risk_metric_audit_time` (`created_at`),
  KEY `idx_rma_user_time` (`user_id`,`created_at`),
  KEY `idx_rma_holder` (`account_holder`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='风控指标/报告访问与配置变更审计';

-- 2.28 风控报告生成记录（数据版本可追溯）
CREATE TABLE IF NOT EXISTS `risk_report` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `org_id` bigint DEFAULT NULL COMMENT '数据归属组织',
  `holder_norm` varchar(128) DEFAULT NULL COMMENT '户名归一化',
  `holder_name` varchar(128) DEFAULT NULL COMMENT '户名展示值',
  `period_start` date DEFAULT NULL COMMENT '统计起始日',
  `period_end` date DEFAULT NULL COMMENT '统计结束日',
  `data_version` bigint DEFAULT NULL COMMENT '数据版本',
  `format` varchar(16) DEFAULT NULL COMMENT '报告格式：XLSX',
  `file_name` varchar(255) DEFAULT NULL COMMENT '生成文件名',
  `created_by` varchar(64) DEFAULT NULL COMMENT '生成人',
  `created_at` datetime(6) DEFAULT NULL COMMENT '生成时间',
  PRIMARY KEY (`id`),
  KEY `idx_risk_report_holder` (`holder_norm`,`created_at`),
  KEY `idx_risk_report_org` (`org_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='风控报告生成记录：数据版本可追溯';

-- 说明：以下本地开发备份表不纳入部署脚本（_bak_20261118 等仅为历史数据备份）：
--   bank_statement_transaction_dir_bak_20261118 / keyword_group_bak_20261118
--   risk_counterparty_bak_20261118 / risk_tag_link_bak_20261118

-- =============================================================================
-- 3. 字段补齐（旧库升级）
-- -----------------------------------------------------------------------------
-- 只列出历史版本中后加的列；新库建表后这些列已存在，调用不会产生任何变更。
-- =============================================================================

-- 3.1 用户：微信 openid、个人简介、过期时间
CALL init_add_column('user', 'wx_openid', 'varchar(64) DEFAULT NULL');
CALL init_add_column('user', 'intro', 'varchar(255) DEFAULT NULL');
CALL init_add_column('user', 'expire_time', 'datetime(6) DEFAULT NULL');

-- 3.2 流水单：组织归属
CALL init_add_column('bank_statement', 'org_id', 'bigint DEFAULT NULL COMMENT ''数据归属组织 id（导入人所属组织），数据隔离依据；NULL 视为根节点数据''');
CALL init_add_column('bank_statement', 'org_name', 'varchar(128) DEFAULT NULL COMMENT ''数据归属组织名称快照''');

-- 3.3 流水明细：方向原始值、金额符号、完整交易时间、序号
CALL init_add_column('bank_statement_transaction', 'raw_direction', 'varchar(8) DEFAULT NULL COMMENT ''数据源原始方向（如微信证明的「其他」）''');
CALL init_add_column('bank_statement_transaction', 'amount_sign_explicit', 'bit(1) DEFAULT NULL COMMENT ''金额正负号是否由 PDF 显式给出（false=靠借贷标志推导）''');
CALL init_add_column('bank_statement_transaction', 'ocr_direction', 'varchar(8) DEFAULT NULL COMMENT ''OCR 原始识别出的借贷标志（用于和 direction 比对校验）''');
CALL init_add_column('bank_statement_transaction', 'trans_date_time', 'datetime(6) DEFAULT NULL COMMENT ''完整交易时间（交易日期+交易时间合并）''');
CALL init_add_column('bank_statement_transaction', 'seq_no', 'int DEFAULT NULL COMMENT ''交易序号（PDF 明细中的行号）''');

-- 3.3.1 分析聚合派生列（P0：分析接口改为库内聚合）
CALL init_add_column('bank_statement', 'account_holder_norm', 'varchar(128) DEFAULT NULL COMMENT ''户名归一化（去空白 + 小写），用于户名筛选与分析口径判定''');
CALL init_add_column('bank_statement', 'account_no_digits', 'varchar(64) DEFAULT NULL COMMENT ''账号仅数字，用于可见账户字典与自转判定''');
CALL init_add_column('bank_statement_transaction', 'counterparty_name_norm', 'varchar(128) DEFAULT NULL COMMENT ''对手户名归一化（去空白 + 小写），等价分析接口的 normalizeCounterpartyName''');
CALL init_add_column('bank_statement_transaction', 'counterparty_account_digits', 'varchar(64) DEFAULT NULL COMMENT ''对方账号仅数字（自转账号比对用）''');
CALL init_add_column('bank_statement_transaction', 'summary_category', 'varchar(32) DEFAULT NULL COMMENT ''摘要分类：工资/利息/手续费/转账/消费/其他''');
CALL init_add_column('bank_statement_transaction', 'cash_flag', 'tinyint NOT NULL DEFAULT 0 COMMENT ''取现标志：0=非取现 1=取现 2=钱包提现排除''');
CALL init_add_column('bank_statement_transaction', 'cash_keywords', 'varchar(64) DEFAULT NULL COMMENT ''命中的取现关键词，逗号分隔''');

-- 3.4 关键词分组：归属创建人
CALL init_add_column('keyword_group', 'owner_user_id', 'bigint DEFAULT NULL');

-- 3.5 网贷平台：内置兜底标记、组织归属
CALL init_add_column('lending_platform', 'builtin', 'bit(1) NOT NULL COMMENT ''是否系统内置兜底平台：不可删除，仅在正式平台都未命中时参与匹配''');
CALL init_add_column('lending_platform', 'org_id', 'bigint DEFAULT NULL COMMENT ''数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据''');

-- 3.6 网贷命中：客户归属维度、组织归属
CALL init_add_column('lending_transaction_match', 'account_holder', 'varchar(128) DEFAULT NULL COMMENT ''账户户名快照，作为客户归属维度（bank_statement.account_holder）''');
CALL init_add_column('lending_transaction_match', 'org_id', 'bigint DEFAULT NULL COMMENT ''数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据''');

-- 3.7 交易对手：消费型剔除字段、归属人、组织归属、经营属性分类
CALL init_add_column('risk_counterparty', 'consumer', 'bit(1) NOT NULL COMMENT ''是否消费型大众对手：true=已剔除，不进入默认对手列表''');
CALL init_add_column('risk_counterparty', 'consumer_rules', 'varchar(512) DEFAULT NULL COMMENT ''命中的剔除规则关键词，多个用逗号分隔''');
CALL init_add_column('risk_counterparty', 'owner_user_id', 'bigint DEFAULT NULL');
CALL init_add_column('risk_counterparty', 'org_id', 'bigint DEFAULT NULL COMMENT ''数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据''');
CALL init_add_column('risk_counterparty', 'category', 'varchar(32) DEFAULT NULL COMMENT ''经营属性分类：SUPPLIER/CUSTOMER/BUSINESS/PERSONAL/FINANCIAL/LENDING/CONSUMER_MERCHANT/RELATED_PARTY/OTHER''');
CALL init_add_column('risk_counterparty', 'category_source', 'varchar(16) DEFAULT NULL COMMENT ''分类来源：AUTO=自动推断，MANUAL=人工校正''');
CALL init_add_column('risk_counterparty', 'category_updated_at', 'datetime(6) DEFAULT NULL COMMENT ''分类更新时间''');

-- 3.8 标签挂载：归属人、组织归属
CALL init_add_column('risk_tag_link', 'owner_user_id', 'bigint DEFAULT NULL');
CALL init_add_column('risk_tag_link', 'org_id', 'bigint DEFAULT NULL COMMENT ''数据归属组织 id；写入时自动取当前用户组织，NULL 视为根组织/全局数据''');

-- 3.9 排序规则对齐（以实际库 bank_statement 的排序规则为准）
-- -----------------------------------------------------------------------------
-- 新建的 5 张表按 MySQL 8 默认 utf8mb4_0900_ai_ci 建表；若实际库既有表使用其他
-- 排序规则（例如旧库为 utf8mb4_general_ci），此处自动转换，避免 JOIN 公共列时
-- 报 Illegal mix of collations。
-- -----------------------------------------------------------------------------
CALL init_align_table('risk_metric_config', @target_collation);
CALL init_align_table('risk_metric_snapshot', @target_collation);
CALL init_align_table('related_party', @target_collation);
CALL init_align_table('risk_metric_audit', @target_collation);
CALL init_align_table('risk_report', @target_collation);

CALL init_align_column('risk_counterparty', 'name_key', 'varchar(255) NOT NULL', @target_collation);
CALL init_align_column('risk_counterparty', 'category',
  'varchar(32) DEFAULT NULL COMMENT ''经营属性分类：SUPPLIER/CUSTOMER/BUSINESS/PERSONAL/FINANCIAL/LENDING/CONSUMER_MERCHANT/RELATED_PARTY/OTHER''',
  @target_collation);
CALL init_align_column('risk_counterparty', 'category_source',
  'varchar(16) DEFAULT NULL COMMENT ''分类来源：AUTO=自动推断，MANUAL=人工校正''',
  @target_collation);
CALL init_align_column('related_party', 'party_name_key',
  'varchar(255) NOT NULL COMMENT ''关联方名称归一化（去空白+小写）''', @target_collation);
CALL init_align_column('risk_tag_link', 'subject_key',
  'varchar(255) NOT NULL COMMENT ''主体键：清洗后的名称（去空白+小写）''', @target_collation);

-- =============================================================================
-- 4. 索引 / 唯一键统一
-- -----------------------------------------------------------------------------
-- 处理原则：
--   1. 旧唯一键按「列组合」识别后删除（不依赖索引名），再建新的组织维度唯一键；
--   2. 缺失的普通索引补齐，已存在的跳过；
--   3. 新旧唯一键切换前先补列、后建索引，保证旧库可直接升级。
-- =============================================================================

-- 4.1 流水单：户名筛选索引、组织归属索引
CALL init_add_index('bank_statement', 'idx_bs_account_holder', '`account_holder`', 0);
CALL init_add_index('bank_statement', 'idx_bank_statement_org_id', '`org_id`', 0);

-- 4.1.1 分析聚合：归一化列与取现/对手/方向索引
CALL init_add_index('bank_statement', 'idx_bs_holder_norm', '`account_holder_norm`', 0);
CALL init_add_index('bank_statement_transaction', 'idx_tx_norm_name', '`counterparty_name_norm`', 0);
CALL init_add_index('bank_statement_transaction', 'idx_tx_cash', '`cash_flag`,`statement_id`', 0);
CALL init_add_index('bank_statement_transaction', 'idx_tx_stmt_dir_date', '`statement_id`,`direction`,`trans_date`', 0);
CALL init_add_index('bank_statement_transaction', 'idx_tx_stmt_norm', '`statement_id`,`counterparty_name_norm`', 0);

-- 4.2 交易对手：旧 (owner_user_id, name_key) -> 新 (org_id, name_key)
CALL init_drop_unique_by_cols('risk_counterparty', 'name_key,owner_user_id');
CALL init_add_index('risk_counterparty', 'uk_risk_counterparty_org_name', '`org_id`,`name_key`', 1);
CALL init_add_index('risk_counterparty', 'idx_risk_counterparty_org', '`org_id`', 0);
CALL init_add_index('risk_counterparty', 'idx_risk_counterparty_consumer', '`consumer`', 0);
CALL init_add_index('risk_counterparty', 'idx_risk_counterparty_txn_count', '`txn_count`', 0);
CALL init_add_index('risk_counterparty', 'idx_risk_counterparty_category', '`category`', 0);

-- 4.3 标签挂载：旧 (subject_type, subject_key, tag_id, owner_user_id) -> 新 (subject_type, subject_key, tag_id, org_id)
--     注意：新唯一键必须等 8.1/8.2 完成组织回填与去重后再建（见 8.3），
--     否则旧库中同组织内重复的手工标签会让建唯一键直接失败。
CALL init_drop_unique_by_cols('risk_tag_link', 'owner_user_id,subject_key,subject_type,tag_id');
CALL init_add_index('risk_tag_link', 'idx_risk_tag_link_org', '`org_id`', 0);

-- 4.4 网贷平台：旧 (name) -> 新 (org_id, name)
CALL init_drop_unique_by_cols('lending_platform', 'name');
CALL init_add_index('lending_platform', 'uk_lending_platform_org_name', '`org_id`,`name`', 1);
CALL init_add_index('lending_platform', 'idx_lending_platform_org', '`org_id`', 0);

-- 4.5 网贷命中：旧 (transaction_id) -> 新 (org_id, transaction_id)
CALL init_drop_unique_by_cols('lending_transaction_match', 'transaction_id');
CALL init_add_index('lending_transaction_match', 'uk_lending_match_org_tx', '`org_id`,`transaction_id`', 1);
CALL init_add_index('lending_transaction_match', 'idx_lending_match_org', '`org_id`', 0);
CALL init_add_index('lending_transaction_match', 'idx_lending_match_holder', '`account_holder`', 0);

-- 4.6 关键词分组：创建人维度唯一
CALL init_add_index('keyword_group', 'uk_keyword_group_owner_name', '`owner_user_id`,`name`', 1);

-- 4.7 用户：微信 openid 唯一
CALL init_add_index('user', 'UK_l6i3hgblplb1carseoby2ok72', '`wx_openid`', 1);

-- =============================================================================
-- 5. 基础数据（组织 / 账号 / 角色 / 菜单 / 授权 / 存储）
-- -----------------------------------------------------------------------------
-- 与 data.sql 基线一致；全部 INSERT IGNORE：
--   * 新库：完整写入；
--   * 旧库：已存在的行按主键/唯一键自动跳过，不覆盖现有配置。
-- 顺序：organization -> user -> user_credential -> role -> user_role
--       -> resource -> role_resource -> storage_config
-- =============================================================================

-- 5.1 组织架构
INSERT IGNORE INTO `organization` (`id`, `name`, `parent_ids`, `type`, `parent_id`) VALUES
  (1, '根节点', '/', 0, NULL),
  (2, '水浒传', '/1/', 0, 1),
  (3, '测试账号', '/1/', 0, 1);

-- 5.2 内置账号（admin 必需；employee/guest 为基线演示账号）
INSERT IGNORE INTO `user` (`id`, `username`, `avatar`, `created_time`, `gender`, `state`, `organization_id`) VALUES
  (1, 'admin', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 1),
  (2, 'employee', 'avatar.jpg', '2023-01-05 17:16:11.000000', 1, 0, 3),
  (3, 'guest', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 3);

-- 5.3 登录凭证（口令哈希与 data.sql 一致）
INSERT IGNORE INTO `user_credential` (`id`, `credential`, `identifier`, `identity_type`, `user_id`) VALUES
  (1, 'a66abb5684c45962d887564f08346e8d', 'admin', 0, 1),
  (2, '9c0967753a201ecde21ef29efa514761', 'employee', 0, 2),
  (3, 'fe4ceeb01d43a6c29d8f4fe93313c6c1', 'guest', 0, 3);

-- 5.4 角色
INSERT IGNORE INTO `role` (`id`, `available`, `description`, `name`) VALUES
  (1, true, '超级管理员可以对企业内的所有用户进行管理，请谨慎修改超管权限', '超级管理员'),
  (2, true, '项目开发人员', '开发者'),
  (3, true, '普通的用户', '普通用户'),
  (4, false, '只能查看的角色', '游客');

-- 5.5 内置账号的角色
INSERT IGNORE INTO `user_role` (`user_id`, `role_id`) VALUES
  (1, 1),
  (2, 2),
  (3, 4);

-- 5.6 基础菜单与按钮（id 1-42，与 data.sql 基线一致，文案为个人记账口径）
INSERT IGNORE INTO `resource` (`id`, `icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`) VALUES
  (1,  NULL,             '根节点',       NULL, '*',                               NULL, NULL, NULL),
  (2,  'Odometer',       '仪表盘',       NULL, 'dashboard',                       0, '/dashboard', 1),
  (3,  'SetUp',          '系统管理',     NULL, 'sys',                             0, '/sys', 1),
  (4,  'User',           '用户管理',     NULL, 'user:view',                       0, '/users', 3),
  (5,  'Tickets',        '角色管理',     NULL, 'role:view',                       0, '/roles', 3),
  (6,  'Collection',     '权限资源',     NULL, 'resource:view',                   0, '/resources', 3),
  (7,  NULL,             '查看用户',     NULL, 'user:view',                       1, NULL, 4),
  (8,  NULL,             '新增用户',     NULL, 'user:create',                     1, NULL, 4),
  (9,  NULL,             '修改用户',     NULL, 'user:update',                     1, NULL, 4),
  (10, NULL,             '删除用户',     NULL, 'user:delete',                     1, NULL, 4),
  (11, NULL,             '查看角色',     NULL, 'role:view',                       1, NULL, 5),
  (12, NULL,             '新增角色',     NULL, 'role:create',                     1, NULL, 5),
  (13, NULL,             '修改角色',     NULL, 'role:update',                     1, NULL, 5),
  (14, NULL,             '删除角色',     NULL, 'role:delete',                     1, NULL, 5),
  (15, NULL,             '查看资源',     NULL, 'resource:view',                   1, NULL, 6),
  (16, NULL,             '新增资源',     NULL, 'resource:create',                 1, NULL, 6),
  (17, NULL,             '修改资源',     NULL, 'resource:update',                 1, NULL, 6),
  (18, NULL,             '删除资源',     NULL, 'resource:delete',                 1, NULL, 6),
  (19, NULL,             '新增组织架构', NULL, 'organization:create',             1, NULL, 4),
  (20, NULL,             '修改组织架构', NULL, 'organization:update',             1, NULL, 4),
  (21, NULL,             '删除组织架构', NULL, 'organization:delete',             1, NULL, 4),
  (22, 'Timer',          '操作日志',     NULL, 'log:view',                        0, '/logs', 3),
  (23, NULL,             '清空日志',     NULL, 'log:clean',                       1, NULL, 22),
  (24, NULL,             '查看日志',     NULL, 'log:view',                        1, NULL, 22),
  (25, 'Files',          '对象存储',     NULL, 'storage:view',                    0, '/storage', 3),
  (26, NULL,             '查看对象存储', NULL, 'storage:view',                    1, NULL, 25),
  (27, NULL,             '新增对象存储', NULL, 'storage:create',                  1, NULL, 25),
  (28, NULL,             '更新对象存储', NULL, 'storage:update',                  1, NULL, 25),
  (29, NULL,             '删除对象存储', NULL, 'storage:delete',                  1, NULL, 25),
  (30, NULL,             '设置默认存储', NULL, 'storage:markAsDefault',           1, NULL, 25),
  (31, 'Money',          '收支账单',     NULL, 'bankStatement',                   0, '/bank-statements', 1),
  (32, NULL,             '账单列表',     NULL, 'bankStatement:view',              0, '/bank-statements', 31),
  (33, NULL,             '上传账单',     NULL, 'bankStatement:upload',            1, NULL, 31),
  (34, NULL,             '查看明细',     NULL, 'bankStatement:transaction:view',  1, NULL, 31),
  (35, NULL,             '下载原文件',   NULL, 'bankStatement:download',          1, NULL, 31),
  (36, NULL,             '导出明细',     NULL, 'bankStatement:transaction:export',1, NULL, 31),
  (37, NULL,             '分享账单',     NULL, 'bankStatement:share',             1, NULL, 31),
  (38, NULL,             '收支分析',     NULL, 'bankStatement:analysis',          0, '/bank-statement-analysis', 31),
  (39, 'Coin',           '负债台账',     NULL, 'lending:view',                    0, '/lending-analysis', 1),
  (40, 'Collection',     '关键词维护',   NULL, 'lending:manage',                  0, '/lending-platforms', 1),
  (41, NULL,             '查看负债统计', NULL, 'lending:view',                    1, NULL, 39),
  (42, NULL,             '维护关键词',   NULL, 'lending:manage',                  1, NULL, 40);

-- 5.7 默认本地存储
INSERT IGNORE INTO `storage_config`
  (`type`, `id`, `is_default`, `name`, `address`, `storage_path`, `access_key`, `bucket_name`,
   `endpoint`, `secret_key`, `create_time`, `create_user`, `storage_id`) VALUES
  (0, 1, true, '本地', 'storage/fetch/', 'files', NULL, NULL, NULL, NULL,
   '2023-07-10 17:00:48.000000', 'admin', 'SsIPzgpd9rFgxJhe3yUxk');

-- =============================================================================
-- 6. 菜单与权限同步
-- -----------------------------------------------------------------------------
-- 合并 menu_sync_20261119.sql 与 risk_module_permissions_20261120.sql：
--   * 不写死 id，父级先插、子级后插，再按 permission/url 反查实际 id；
--   * 已存在（旧库 / 已执行过历史脚本）时自动跳过；
--   * 父菜单「个人标记库」权限统一为 risk（risk:* 均可显示父菜单）。
-- =============================================================================

-- 6.1 根节点
SET @root_id := (SELECT `id` FROM `resource` WHERE `permission` = '*' ORDER BY `id` LIMIT 1);

-- 6.2 负债台账 / 关键词维护（id 39-42 缺失时补建）
INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'Coin', '负债台账', NULL, 'lending:view', 0, '/lending-analysis', @root_id
FROM DUAL
WHERE @root_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `permission` = 'lending:view' AND `type` = 0);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'Collection', '关键词维护', NULL, 'lending:manage', 0, '/lending-platforms', @root_id
FROM DUAL
WHERE @root_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `permission` = 'lending:manage' AND `type` = 0);

SET @menu_lending     := (SELECT `id` FROM `resource` WHERE `permission` = 'lending:view'   AND `type` = 0 ORDER BY `id` LIMIT 1);
SET @menu_lending_mgr := (SELECT `id` FROM `resource` WHERE `permission` = 'lending:manage' AND `type` = 0 ORDER BY `id` LIMIT 1);

-- 说明：按钮判重只用「父级 + permission + type」，不用名称——
-- 旧库中同名按钮可能还是旧文案（如「查看网贷统计」），
-- 按名称判重会误判为缺失并重复插入，导致菜单下出现两个同名按钮。
INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '查看负债统计', NULL, 'lending:view', 1, NULL, @menu_lending
FROM DUAL
WHERE @menu_lending IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_lending AND `permission` = 'lending:view'
                    AND `type` = 1);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '维护关键词', NULL, 'lending:manage', 1, NULL, @menu_lending_mgr
FROM DUAL
WHERE @menu_lending_mgr IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_lending_mgr AND `permission` = 'lending:manage'
                    AND `type` = 1);

-- 6.3 个人标记库父菜单：权限由 risk:view 统一为 risk
UPDATE `resource`
SET `permission` = 'risk'
WHERE `type` = 0
  AND `url` = '/risk-database'
  AND (`permission` = 'risk:view' OR `permission` IS NULL);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'DataAnalysis', '个人标记库', NULL, 'risk', 0, '/risk-database', @root_id
FROM DUAL
WHERE @root_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `type` = 0 AND `url` = '/risk-database');

SET @menu_risk := (SELECT `id` FROM `resource`
                   WHERE `type` = 0 AND `url` = '/risk-database' ORDER BY `id` LIMIT 1);

-- 6.4 个人标记库三个子菜单
INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'Wallet', '出资方名录', NULL, 'risk:funder:view', 0, '/risk-database?tab=funder', @menu_risk
FROM DUAL
WHERE @menu_risk IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `permission` = 'risk:funder:view' AND `type` = 0);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'Warning', '重点关注名单', NULL, 'risk:blacklist:view', 0, '/risk-database?tab=blacklist', @menu_risk
FROM DUAL
WHERE @menu_risk IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `permission` = 'risk:blacklist:view' AND `type` = 0);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT 'User', '往来对象名录', NULL, 'risk:counterparty:view', 0, '/risk-database?tab=counterparty', @menu_risk
FROM DUAL
WHERE @menu_risk IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource` WHERE `permission` = 'risk:counterparty:view' AND `type` = 0);

SET @menu_funder       := (SELECT `id` FROM `resource` WHERE `permission` = 'risk:funder:view'       AND `type` = 0 ORDER BY `id` LIMIT 1);
SET @menu_blacklist    := (SELECT `id` FROM `resource` WHERE `permission` = 'risk:blacklist:view'    AND `type` = 0 ORDER BY `id` LIMIT 1);
SET @menu_counterparty := (SELECT `id` FROM `resource` WHERE `permission` = 'risk:counterparty:view' AND `type` = 0 ORDER BY `id` LIMIT 1);

-- 6.5 三个维护按钮
INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '维护出资方', NULL, 'risk:funder:manage', 1, NULL, @menu_funder
FROM DUAL
WHERE @menu_funder IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_funder AND `permission` = 'risk:funder:manage'
                    AND `type` = 1);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '维护重点关注', NULL, 'risk:blacklist:manage', 1, NULL, @menu_blacklist
FROM DUAL
WHERE @menu_blacklist IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_blacklist AND `permission` = 'risk:blacklist:manage'
                    AND `type` = 1);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '维护往来对象', NULL, 'risk:counterparty:manage', 1, NULL, @menu_counterparty
FROM DUAL
WHERE @menu_counterparty IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_counterparty AND `permission` = 'risk:counterparty:manage'
                    AND `type` = 1);

-- 6.6 风控报告查看/导出按钮（挂在「收支分析」菜单下）
SET @menu_analysis := (SELECT `id` FROM `resource`
                       WHERE `permission` = 'bankStatement:analysis' AND `type` = 0
                       ORDER BY `id` LIMIT 1);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '查看风控报告', NULL, 'bankStatement:riskReport:view', 1, NULL, @menu_analysis
FROM DUAL
WHERE @menu_analysis IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_analysis
                    AND `permission` = 'bankStatement:riskReport:view'
                    AND `type` = 1);

INSERT INTO `resource` (`icon`, `name`, `parent_ids`, `permission`, `type`, `url`, `parent_id`)
SELECT NULL, '导出风控报告', NULL, 'bankStatement:riskReport:export', 1, NULL, @menu_analysis
FROM DUAL
WHERE @menu_analysis IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM `resource`
                  WHERE `parent_id` = @menu_analysis
                    AND `permission` = 'bankStatement:riskReport:export'
                    AND `type` = 1);

-- 6.7 角色授权
--   超级管理员：全部资源（含后续新增菜单，符合超管语义）
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res ON res.`id` <> 1
WHERE r.`name` = '超级管理员';

--   开发者 / 普通用户：基础菜单（data.sql 基线）+ 负债台账 + 关键词维护 + 个人标记库全套
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res
  ON (res.`type` = 0 AND res.`permission` IN (
        'dashboard', 'sys', 'resource:view', 'log:view', 'storage:view',
        'lending:view', 'lending:manage',
        'risk', 'risk:funder:view', 'risk:blacklist:view', 'risk:counterparty:view'))
  OR (res.`type` = 1 AND res.`permission` IN (
        'resource:view', 'resource:create', 'resource:update', 'resource:delete',
        'log:clean', 'log:view',
        'storage:view', 'storage:create', 'storage:update', 'storage:delete', 'storage:markAsDefault',
        'risk:funder:manage', 'risk:blacklist:manage', 'risk:counterparty:manage'))
WHERE r.`name` = '开发者';

INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res
  ON (res.`type` = 0 AND res.`permission` IN (
        'dashboard',
        'lending:view', 'lending:manage',
        'risk', 'risk:funder:view', 'risk:blacklist:view', 'risk:counterparty:view'))
  OR (res.`type` = 1 AND res.`permission` IN (
        'risk:funder:manage', 'risk:blacklist:manage', 'risk:counterparty:manage'))
WHERE r.`name` = '普通用户';

--   风控报告按钮：开发者=查看+导出，普通用户=仅查看（与增量脚本一致）
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res
  ON res.`permission` IN ('bankStatement:riskReport:view', 'bankStatement:riskReport:export')
WHERE r.`name` = '开发者';

INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res ON res.`permission` = 'bankStatement:riskReport:view'
WHERE r.`name` = '普通用户';

--   游客：只读仪表盘、系统管理下的查看类菜单（与 data.sql 基线一致）
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res
  ON (res.`type` = 0 AND res.`permission` IN ('dashboard', 'sys', 'user:view', 'role:view', 'resource:view'))
  OR (res.`type` = 1 AND res.`permission` IN ('user:view', 'role:view', 'resource:view'))
WHERE r.`name` = '游客';

-- =============================================================================
-- 7. 可选演示数据（默认关闭）
-- -----------------------------------------------------------------------------
-- data.sql 中的 108 个「水浒」演示用户仅用于开发联调，部署到生产默认不插入。
-- 需要在测试环境导入时，把下面的 CALL 参数改为 1。
-- =============================================================================

DROP PROCEDURE IF EXISTS init_optional_demo_data;

DELIMITER $$

CREATE PROCEDURE init_optional_demo_data(IN p_enabled TINYINT)
BEGIN
  IF p_enabled = 1 THEN
    INSERT IGNORE INTO `user` (`id`, `username`, `avatar`, `created_time`, `gender`, `state`, `organization_id`) VALUES
      (202, '呼保义宋江 ', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (203, '玉麒麟卢俊义', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (204, '智多星吴用', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (205, '入云龙公孙胜', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (206, '大刀关胜', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (207, '豹子头林冲', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (208, '霹雳火秦明', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (209, '双鞭呼延灼', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 1, 2),
      (210, '小李广花荣', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 1, 2),
      (211, '小旋风柴进', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 1, 2),
      (212, '扑天雕李应', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 1, 2),
      (213, '美髯公朱仝', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (214, '花和尚鲁智深', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (215, '行者武松', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (216, '双抢将董平', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (217, '没羽箭张清', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (218, '青面兽杨志', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (219, '金抢手徐宁', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (220, '急先锋索超', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (221, '神行太保戴宗', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (222, '赤发鬼刘唐', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (223, '黑旋风李逵', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (224, '九纹龙史进', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (225, '没遮拦穆弘', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (226, '插翅虎雷横', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (227, '混江龙李俊', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (228, '立地太岁阮小二', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (229, '船火儿张横', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (230, '短命二郎阮小五', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (231, '浪里白条张顺', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (232, '活阎罗阮小七', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (233, '病关索扬雄', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (234, '拼命三郎石秀', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (235, '两头蛇解珍', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (236, '双尾蝎解宝', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (237, '浪子燕青', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (238, '神机军师朱武', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (239, '镇三山黄信', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (240, '病尉迟孙立', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (241, '丑郡马宣赞', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (242, '井木犴郝思文', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (243, '百胜将韩滔', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (244, '天目将彭玘', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (245, '圣水将单廷圭', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (246, '神火将魏定国', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (247, '圣手书生萧让', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (248, '铁面孔目裴宣', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (249, '摩云金翅欧鹏', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (250, '火眼狻猊邓飞', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (251, '锦毛虎燕顺', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (252, '锦豹子杨林', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (253, '轰天雷凌振', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (254, '神算子蒋敬', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (255, '小温侯吕方', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (256, '赛仁贵郭盛', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (257, '神医安道全', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (258, '紫髯伯皇甫端', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (259, '矮脚虎王英', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (260, '一丈青扈三娘', 'avatar.jpg', '2023-01-05 17:16:11.000000', 1, 0, 2),
      (261, '丧门神鲍旭', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (262, '混世魔王樊瑞', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (263, '毛头星孔明', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (264, '独火星孔亮', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (265, '八臂哪吒项充', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (266, '飞天大圣李衮', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (267, '玉臂匠金大坚', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (268, '铁笛仙马麟', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (269, '出洞蛟童威', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (270, '翻江蜃童猛', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (271, '玉幡竿孟康', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (272, '通臂猿侯健', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (273, '跳涧虎陈达', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (274, '白花蛇杨春', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (275, '白面郎君郑天寿', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (276, '九尾龟陶宗旺', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (277, '铁扇子宋清', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (278, '铁叫子乐和', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (279, '花项虎龚旺', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (280, '中箭虎丁得孙', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (281, '小遮拦穆春', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (282, '操刀鬼曹正', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (283, '云里金刚宋万', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (284, '摸着天杜迁', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (285, '病大虫薛永', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (286, '金眼彪施恩', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (287, '打虎将李忠', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (288, '小霸王周通', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (289, '金钱豹子汤隆', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (290, '鬼脸儿杜兴', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (291, '出林龙邹渊', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (292, '独角龙邹润', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (293, '旱地忽律朱贵', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (294, '笑面虎朱富', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (295, '铁臂膊蔡福', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (296, '一枝花蔡庆', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (297, '催命判官李立', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (298, '青眼虎李云', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (299, '没面目焦挺', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (300, '石将军石勇', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (301, '小尉迟孙新', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (302, '母大虫顾大嫂', 'avatar.jpg', '2023-01-05 17:16:11.000000', 1, 0, 2),
      (303, '菜园子张青', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (304, '母夜叉孙二娘', 'avatar.jpg', '2023-01-05 17:16:11.000000', 1, 0, 2),
      (305, '活闪婆王定六', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (306, '险道神郁保四', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (307, '白日鼠白 胜', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (308, '鼓上蚤时迁', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2),
      (309, '金毛犬段景住', 'avatar.jpg', '2023-01-05 17:16:11.000000', 0, 0, 2);

    INSERT IGNORE INTO `user_role` (`user_id`, `role_id`) VALUES
      (202, 2), (203, 1), (203, 3), (204, 3), (205, 3), (206, 3), (207, 3), (208, 3),
      (209, 3), (210, 3), (211, 3), (212, 3), (302, 2);
  END IF;
END$$

DELIMITER ;

CALL init_optional_demo_data(0);

-- =============================================================================
-- 8. 业务存量修复（组织归属 / 派生数据）
-- -----------------------------------------------------------------------------
-- 合并 org_scope_isolation_20261120.sql 的存量处理逻辑。
-- 新库执行时全部为 0 行影响。
-- =============================================================================

-- 8.1 手工标签按创建人组织回填，创建人无组织时归到根组织 1
UPDATE `risk_tag_link` l
LEFT JOIN `user` u ON u.`id` = l.`owner_user_id`
SET l.`org_id` = COALESCE(u.`organization_id`, 1)
WHERE l.`source` = 'MANUAL' AND l.`org_id` IS NULL;

-- 8.2 同组织内重复手工标签去重，保留 id 最小的一条
DELETE l1 FROM `risk_tag_link` l1
JOIN `risk_tag_link` l2
  ON l1.`subject_type` = l2.`subject_type`
 AND l1.`subject_key` = l2.`subject_key`
 AND l1.`tag_id` = l2.`tag_id`
 AND l1.`source` = 'MANUAL' AND l2.`source` = 'MANUAL'
 AND COALESCE(l1.`org_id`, 1) = COALESCE(l2.`org_id`, 1)
 AND l1.`id` > l2.`id`;

-- 8.3 组织回填与去重完成后，补建标签的组织维度唯一键
CALL init_add_index('risk_tag_link', 'uk_risk_tag_link_org', '`subject_type`,`subject_key`,`tag_id`,`org_id`', 1);

-- 8.4 历史全局网贷平台（org_id 为空）按组织各复制一份
INSERT INTO `lending_platform`
  (`name`, `keywords`, `enabled`, `builtin`, `remark`, `create_time`, `update_time`, `org_id`)
SELECT p.`name`, p.`keywords`, p.`enabled`, p.`builtin`, p.`remark`, NOW(), NOW(), o.`id`
FROM `lending_platform` p
CROSS JOIN `organization` o
LEFT JOIN `lending_platform` x ON x.`org_id` = o.`id` AND x.`name` = p.`name`
WHERE p.`org_id` IS NULL AND x.`name` IS NULL;

-- 8.5 清理全局平台行
DELETE FROM `lending_platform` WHERE `org_id` IS NULL;

-- 8.6 派生数据清空，等待各组织首次访问/应用启动时按组织子树重建
--     手工标签保存在 risk_tag_link（按名称键挂载），不受影响
DELETE FROM `risk_counterparty`;
DELETE FROM `lending_transaction_match`;
DELETE FROM `risk_metric_snapshot`;

-- 8.7 分析聚合派生列：归一化回填（纯 SQL 可算的部分，可重复执行）
--     口径：去掉 ASCII 空格与全角空格后转小写，与 Java normalizeCounterpartyName 一致。
--     summary_category / cash_flag / cash_keywords 依赖摘要分类词表与表头银行编码，
--     由应用启动时的 AnalysisFieldBackfillRunner 用同一套 Java 规则补齐。
UPDATE `bank_statement_transaction`
SET `counterparty_name_norm` = LOWER(REPLACE(REPLACE(`counterparty_name`, ' ', ''), '　', '')),
    `counterparty_account_digits` = REGEXP_REPLACE(`counterparty_account`, '[^0-9]', '')
WHERE `counterparty_name_norm` IS NULL OR `counterparty_account_digits` IS NULL;

UPDATE `bank_statement`
SET `account_holder_norm` = LOWER(REPLACE(REPLACE(`account_holder`, ' ', ''), '　', '')),
    `account_no_digits`   = REGEXP_REPLACE(`account_no`, '[^0-9]', '')
WHERE `account_holder_norm` IS NULL OR `account_no_digits` IS NULL;

-- =============================================================================
-- 9. 展示文案同步（金融口径 -> 个人记账口径）
-- -----------------------------------------------------------------------------
-- 合并 personal_bookkeeping_copy_20261129.sql：
--   仅改 resource.name / risk_tag.name / keyword_group.remark，不改
--   permission、url、parent_id、type、icon，角色授权与前端路由不受影响。
-- =============================================================================

-- 9.1 一级/二级菜单
UPDATE `resource` SET `name` = '收支账单'
WHERE `type` = 0 AND `url` = '/bank-statements' AND (`permission` = 'bankStatement' OR `permission` IS NULL);

UPDATE `resource` SET `name` = '账单列表'
WHERE `type` = 0 AND `url` = '/bank-statements' AND `permission` = 'bankStatement:view';

UPDATE `resource` SET `name` = '收支分析'
WHERE `type` = 0 AND `url` = '/bank-statement-analysis';

UPDATE `resource` SET `name` = '负债台账'
WHERE `type` = 0 AND `url` = '/lending-analysis';

UPDATE `resource` SET `name` = '关键词维护'
WHERE `type` = 0 AND `url` = '/lending-platforms';

-- 父菜单历史上可能被改为 risk 权限，统一按 url 命中
UPDATE `resource` SET `name` = '个人标记库'
WHERE `type` = 0 AND `url` = '/risk-database';

UPDATE `resource` SET `name` = '出资方名录'
WHERE `type` = 0 AND `url` = '/risk-database?tab=funder';

UPDATE `resource` SET `name` = '重点关注名单'
WHERE `type` = 0 AND `url` = '/risk-database?tab=blacklist';

UPDATE `resource` SET `name` = '往来对象名录'
WHERE `type` = 0 AND `url` = '/risk-database?tab=counterparty';

-- 9.2 按钮权限文案（按 permission 定位）
UPDATE `resource` SET `name` = '上传账单'
WHERE `permission` = 'bankStatement:upload' AND `type` = 1;

UPDATE `resource` SET `name` = '分享账单'
WHERE `permission` = 'bankStatement:share' AND `type` = 1;

UPDATE `resource` SET `name` = '查看负债统计'
WHERE `permission` = 'lending:view' AND `type` = 1;

UPDATE `resource` SET `name` = '维护关键词'
WHERE `permission` = 'lending:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护出资方'
WHERE `permission` = 'risk:funder:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护重点关注'
WHERE `permission` = 'risk:blacklist:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护往来对象'
WHERE `permission` = 'risk:counterparty:manage' AND `type` = 1;

-- 9.3 内置标签名称（预置标签由应用启动时创建，这里修正旧库中的历史文案）
UPDATE `risk_tag` SET `name` = '外部出资方'
WHERE `code` = 'FUNDER' AND `name` <> '外部出资方';

UPDATE `risk_tag` SET `name` = '重点关注对象'
WHERE `code` = 'BLACKLIST_CP' AND `name` <> '重点关注对象';

UPDATE `risk_tag` SET `name` = '重点关注户名'
WHERE `code` = 'BLACKLIST_CUSTOMER' AND `name` <> '重点关注户名';

UPDATE `risk_tag` SET `name` = '日常消费类'
WHERE `code` = 'CONSUMER' AND `name` <> '日常消费类';

-- 9.4 预置关键词分组说明（仅更新仍是旧文案的行）
UPDATE `keyword_group` SET `remark` = '收入中的工资、货款类进账'
WHERE `remark` = '入账中的工资、货款类收入';

-- =============================================================================
-- 10. 执行结果核对
-- -----------------------------------------------------------------------------
-- 下列查询的预期结果写在每条语句上方注释里；有差异时按提示排查。
-- =============================================================================

-- 10.1 业务表数量：预期 28（不含 *_bak 历史备份表）
SELECT '10.1 业务表数量' AS item,
       COUNT(*) AS actual,
       '28' AS expected
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN (
    'organization','user','user_credential','session','role','resource','role_resource','user_role',
    'storage_config','storage_file','stored_event',
    'bank_statement','bank_statement_share','bank_statement_transaction',
    'credit_report','credit_report_item','keyword_group',
    'lending_platform','lending_transaction_match',
    'risk_counterparty','risk_exclusion_rule','risk_tag','risk_tag_link',
    'risk_metric_config','risk_metric_snapshot','related_party','risk_metric_audit','risk_report');

-- 10.2 组织归属列：预期 4 行（risk_counterparty / risk_tag_link / lending_platform / lending_transaction_match）
SELECT '10.2 组织隔离列' AS item, table_name, column_name, collation_name
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND table_name IN ('risk_counterparty','risk_tag_link','lending_platform','lending_transaction_match')
  AND column_name = 'org_id'
ORDER BY table_name;

-- 10.3 组织维度唯一键：预期 4 行，列组合分别如下
--      risk_counterparty         (org_id, name_key)
--      risk_tag_link             (subject_type, subject_key, tag_id, org_id)
--      lending_platform          (org_id, name)
--      lending_transaction_match (org_id, transaction_id)
SELECT '10.3 组织唯一键' AS item, table_name, index_name,
       GROUP_CONCAT(column_name ORDER BY seq_in_index) AS columns
FROM information_schema.statistics
WHERE table_schema = DATABASE()
  AND non_unique = 0
  AND table_name IN ('risk_counterparty','risk_tag_link','lending_platform','lending_transaction_match')
  AND index_name IN ('uk_risk_counterparty_org_name','uk_risk_tag_link_org',
                     'uk_lending_platform_org_name','uk_lending_match_org_tx')
GROUP BY table_name, index_name
ORDER BY table_name;

-- 10.4 关键词分析索引：预期 1 行 idx_bs_account_holder
SELECT '10.4 户名索引' AS item, table_name, index_name
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'bank_statement'
  AND index_name = 'idx_bs_account_holder';

-- 10.5 基础数据：预期 organization=3、user=3、role=4、storage_config=1、resource>=51
SELECT '10.5 基础数据' AS item,
       (SELECT COUNT(*) FROM `organization`) AS org_count,
       (SELECT COUNT(*) FROM `user`)         AS user_count,
       (SELECT COUNT(*) FROM `role`)         AS role_count,
       (SELECT COUNT(*) FROM `resource`)     AS resource_count,
       (SELECT COUNT(*) FROM `storage_config`) AS storage_count;

-- 10.6 菜单/按钮：预期 11 行（39 负债台账、40 关键词维护、41/42 按钮、43 个人标记库、44-46 子菜单、47-49 维护按钮）
SELECT '10.6 菜单权限' AS item, `id`, `name`, `permission`, `type`, `url`, `parent_id`
FROM `resource`
WHERE (`permission` IN ('lending:view','lending:manage') AND `type` = 1)
   OR (`type` = 0 AND `url` LIKE '/lending-%')
   OR (`type` = 0 AND `url` LIKE '/risk-database%')
   OR `permission` IN ('risk:funder:manage','risk:blacklist:manage','risk:counterparty:manage')
ORDER BY `type`, `id`;

-- 10.7 角色授权数量：预期 超级管理员=50、开发者=27、普通用户=11、游客=8
SELECT '10.7 角色授权' AS item, r.`name` AS role_name, COUNT(*) AS granted_count
FROM `role_resource` rr
JOIN `role` r ON r.`id` = rr.`role_id`
GROUP BY r.`id`, r.`name`
ORDER BY r.`id`;

-- 10.8 文案核对：预期无「银行流水」「网贷分析」「风险数据库」「资方数据库」等旧文案
SELECT '10.8 旧文案残留' AS item, COUNT(*) AS old_name_rows
FROM `resource`
WHERE `name` IN ('银行流水','流水单列表','流水单分析','网贷分析','网贷关键词库','风险数据库',
                 '资方数据库','黑名单数据库','交易对手数据库','查看网贷统计','维护网贷关键词',
                 '维护资方','维护黑名单','维护交易对手');

-- 10.9 派生数据与归属空值核查：预期 risk_counterparty=0、lending_transaction_match=0、
--      lending_platform 空组织=0、手工标签空组织=0
SELECT '10.9 归属空值' AS item,
       (SELECT COUNT(*) FROM `risk_counterparty`)                     AS counterparty_rows,
       (SELECT COUNT(*) FROM `lending_transaction_match`)             AS lending_match_rows,
       (SELECT COUNT(*) FROM `lending_platform` WHERE `org_id` IS NULL) AS platform_null_org,
       (SELECT COUNT(*) FROM `risk_tag_link` WHERE `source` = 'MANUAL' AND `org_id` IS NULL) AS manual_tag_null_org;

-- 10.10 分析聚合派生列：归一化列预期 0；摘要分类/取现标志需应用启动回填后为 0
SELECT '10.10 分析派生列' AS item,
       (SELECT COUNT(*) FROM `bank_statement_transaction`
         WHERE `counterparty_name_norm` IS NULL OR `counterparty_account_digits` IS NULL) AS tx_norm_pending,
       (SELECT COUNT(*) FROM `bank_statement`
         WHERE `account_holder_norm` IS NULL OR `account_no_digits` IS NULL) AS statement_norm_pending,
       (SELECT COUNT(*) FROM `bank_statement_transaction` WHERE `summary_category` IS NULL) AS summary_pending;

-- 10.11 风控指标相关结构：预期新表 5 张、对手分类列 3 列、报告权限按钮 2 个
SELECT '10.11 风控指标表' AS item, COUNT(*) AS actual, '5' AS expected
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('risk_metric_config','risk_metric_snapshot','related_party',
                     'risk_metric_audit','risk_report');

SELECT '10.11 对手分类列' AS item, column_name, column_type
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'risk_counterparty'
  AND column_name IN ('category','category_source','category_updated_at')
ORDER BY column_name;

SELECT '10.11 报告权限' AS item, `id`, `name`, `permission`, `type`, `parent_id`
FROM `resource`
WHERE `permission` IN ('bankStatement:riskReport:view','bankStatement:riskReport:export')
ORDER BY `id`;

-- 10.12 排序规则一致性：期望全部与 @target_collation（bank_statement）一致
SELECT '10.12 新表排序规则' AS item, table_name, table_collation,
       IF(table_collation = @target_collation, 'OK', 'MISMATCH') AS status
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('risk_metric_config','risk_metric_snapshot','related_party',
                     'risk_metric_audit','risk_report')
ORDER BY table_name;

SELECT '10.12 JOIN 列排序规则' AS item, table_name, column_name, collation_name,
       IF(collation_name = @target_collation, 'OK', 'MISMATCH') AS status
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND ((table_name = 'risk_counterparty' AND column_name IN ('name_key','category','category_source'))
    OR (table_name = 'related_party' AND column_name IN ('subject_holder_norm','party_name_key'))
    OR (table_name = 'risk_tag_link' AND column_name = 'subject_key'))
ORDER BY table_name, column_name;

-- =============================================================================
-- 11. 清理临时对象并恢复会话设置
-- =============================================================================

DROP PROCEDURE IF EXISTS init_add_column;
DROP PROCEDURE IF EXISTS init_add_index;
DROP PROCEDURE IF EXISTS init_drop_unique_by_cols;
DROP PROCEDURE IF EXISTS init_align_table;
DROP PROCEDURE IF EXISTS init_align_column;
DROP PROCEDURE IF EXISTS init_optional_demo_data;

SET FOREIGN_KEY_CHECKS = @old_fk_checks;
SET SQL_MODE = @old_sql_mode;

-- 结束
