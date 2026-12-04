-- =============================================================================
-- 流水风控指标 P0/P1 增量脚本
-- -----------------------------------------------------------------------------
-- 对应需求：docs/loan-risk-indicators-requirements.md（FR-01 ~ FR-27）
-- 目标数据库：MySQL 8.0.16+
--
-- 能力：
--   1. risk_counterparty 增加经营属性分类三列与索引
--   2. 新建指标快照 / 阈值配置 / 关联方 / 审计 / 报告 5 张表
--   3. 在「收支分析」菜单下新增风控报告查看/导出按钮并授权
--
-- 幂等：补列/补索引走 information_schema 判重；建表 IF NOT EXISTS；
--       权限按 permission + parent_id 判重；可重复执行。
--
-- 执行：mysql -h<host> -P3306 -u<user> -p --default-character-set=utf8mb4 <db> \
--         < deploy/sql/p1_risk_metrics_20261202.sql
-- =============================================================================

SET NAMES utf8mb4;
SET @db := DATABASE();

DROP PROCEDURE IF EXISTS init_add_column;
DROP PROCEDURE IF EXISTS init_add_index;

DELIMITER $$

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

-- 表/列排序规则对齐：仅当与目标排序规则不一致时执行（目标排序规则取自实际库 bank_statement）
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
-- 1. 交易对手经营属性分类
-- =============================================================================
CALL init_add_column('risk_counterparty', 'category',
  'varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT ''经营属性分类：SUPPLIER/CUSTOMER/BUSINESS/PERSONAL/FINANCIAL/LENDING/CONSUMER_MERCHANT/RELATED_PARTY/OTHER''');
CALL init_add_column('risk_counterparty', 'category_source',
  'varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT ''分类来源：AUTO=自动推断，MANUAL=人工校正''');
CALL init_add_column('risk_counterparty', 'category_updated_at',
  'datetime(6) DEFAULT NULL COMMENT ''分类更新时间''');
CALL init_add_index('risk_counterparty', 'idx_risk_counterparty_category', '`category`', 0);

-- =============================================================================
-- 2. 指标阈值配置
-- =============================================================================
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

-- =============================================================================
-- 3. 指标快照
-- =============================================================================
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

-- =============================================================================
-- 4. 关联方名单
-- =============================================================================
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

-- =============================================================================
-- 5. 审计日志
-- =============================================================================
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

-- =============================================================================
-- 6. 风控报告记录
-- =============================================================================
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

-- =============================================================================
-- 6.5 排序规则对齐（以实际库为准）
-- -----------------------------------------------------------------------------
-- JOIN 的公共列（户名归一化、对手名称键）必须同排序规则；目标排序规则由
-- bank_statement 的实际排序规则决定：新建表/新增列随之对齐，已建表自动转换。
-- =============================================================================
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
-- 7. 权限：风控报告查看/导出
-- =============================================================================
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

-- 超级管理员：全部资源
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res ON res.`id` <> 1
WHERE r.`name` = '超级管理员';

-- 开发者：查看 + 导出
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res
  ON res.`permission` IN ('bankStatement:riskReport:view', 'bankStatement:riskReport:export')
WHERE r.`name` = '开发者';

-- 普通用户：仅查看
INSERT IGNORE INTO `role_resource` (`role_id`, `resource_id`)
SELECT r.`id`, res.`id`
FROM `role` r
JOIN `resource` res ON res.`permission` = 'bankStatement:riskReport:view'
WHERE r.`name` = '普通用户';

-- =============================================================================
-- 8. 执行结果核对
-- =============================================================================
SELECT '8.1 新增表' AS item, COUNT(*) AS actual, '5' AS expected
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('risk_metric_config','risk_metric_snapshot','related_party',
                     'risk_metric_audit','risk_report');

SELECT '8.2 对手分类列' AS item, column_name, column_type, collation_name
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'risk_counterparty'
  AND column_name IN ('category','category_source','category_updated_at')
ORDER BY column_name;

SELECT '8.3 报告权限' AS item, `id`, `name`, `permission`, `type`, `parent_id`
FROM `resource`
WHERE `permission` IN ('bankStatement:riskReport:view','bankStatement:riskReport:export')
ORDER BY `id`;

-- 8.4 排序规则一致性：期望全部为 @target_collation（与 bank_statement 一致）
SELECT '8.4 新表排序规则' AS item, table_name, table_collation,
       IF(table_collation = @target_collation, 'OK', 'MISMATCH') AS status
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('risk_metric_config','risk_metric_snapshot','related_party',
                     'risk_metric_audit','risk_report')
ORDER BY table_name;

SELECT '8.4 JOIN 列排序规则' AS item, table_name, column_name, collation_name,
       IF(collation_name = @target_collation, 'OK', 'MISMATCH') AS status
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND ((table_name = 'risk_counterparty' AND column_name IN ('name_key','category','category_source'))
    OR (table_name = 'related_party' AND column_name IN ('subject_holder_norm','party_name_key'))
    OR (table_name = 'risk_tag_link' AND column_name = 'subject_key'))
ORDER BY table_name, column_name;

-- =============================================================================
-- 9. 清理临时对象
-- =============================================================================
DROP PROCEDURE IF EXISTS init_add_column;
DROP PROCEDURE IF EXISTS init_add_index;
DROP PROCEDURE IF EXISTS init_align_table;
DROP PROCEDURE IF EXISTS init_align_column;
