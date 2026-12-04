-- =============================================================================
-- 征信报告支持企业版增量脚本
-- -----------------------------------------------------------------------------
-- 目标数据库：MySQL 8.0.16+
--
-- 能力：
--   1. credit_report 增加报告类型、企业主体信息、信息概要（负债/逾期/五级分类/公共记录）
--   2. credit_report_item 增加五级分类、逾期明细、结清日期、最近还款、信息报告日期
--
-- 幂等：补列走 information_schema 判重，可重复执行。
--
-- 执行：mysql -h<host> -P3306 -u<user> -p --default-character-set=utf8mb4 <db> \
--         < deploy/sql/p1_credit_report_corp_20261202.sql
-- =============================================================================

SET NAMES utf8mb4;
SET @db := DATABASE();

DROP PROCEDURE IF EXISTS init_add_column;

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

DELIMITER ;

-- 1. credit_report：报告类型与主体/概要字段
CALL init_add_column('credit_report', 'report_type',
  "varchar(16) DEFAULT NULL COMMENT '报告类型：PERSONAL=个人信用报告 CORP=企业信用报告'");
CALL init_add_column('credit_report', 'zhongzheng_code',
  "varchar(64) DEFAULT NULL COMMENT '中征码（企业信用报告）'");
CALL init_add_column('credit_report', 'org_code',
  "varchar(64) DEFAULT NULL COMMENT '组织机构代码（企业信用报告）'");
CALL init_add_column('credit_report', 'query_org',
  "varchar(256) DEFAULT NULL COMMENT '查询机构'");
CALL init_add_column('credit_report', 'guarantee_for_person_count',
  "int DEFAULT NULL COMMENT '相关还款责任账户数（为个人担保）'");
CALL init_add_column('credit_report', 'overdue_account_count',
  "int DEFAULT NULL COMMENT '发生过逾期的账户数（个人报告信息概要）'");
CALL init_add_column('credit_report', 'overdue_90_count',
  "int DEFAULT NULL COMMENT '发生过 90 天以上逾期的账户数（个人报告信息概要）'");
CALL init_add_column('credit_report', 'economic_type',
  "varchar(64) DEFAULT NULL COMMENT '经济类型（企业）'");
CALL init_add_column('credit_report', 'organization_type',
  "varchar(64) DEFAULT NULL COMMENT '组织机构类型（企业）'");
CALL init_add_column('credit_report', 'enterprise_scale',
  "varchar(64) DEFAULT NULL COMMENT '企业规模（企业）'");
CALL init_add_column('credit_report', 'industry',
  "varchar(128) DEFAULT NULL COMMENT '所属行业（企业）'");
CALL init_add_column('credit_report', 'establish_year',
  "int DEFAULT NULL COMMENT '成立年份（企业）'");
CALL init_add_column('credit_report', 'reg_address',
  "varchar(512) DEFAULT NULL COMMENT '登记地址（企业）'");
CALL init_add_column('credit_report', 'office_address',
  "varchar(512) DEFAULT NULL COMMENT '办公/经营地址（企业）'");
CALL init_add_column('credit_report', 'business_status',
  "varchar(64) DEFAULT NULL COMMENT '存续状态（企业）'");
CALL init_add_column('credit_report', 'registered_capital',
  "decimal(18,2) DEFAULT NULL COMMENT '注册资本折人民币合计（元）'");
CALL init_add_column('credit_report', 'legal_representative',
  "varchar(64) DEFAULT NULL COMMENT '法定代表人（企业）'");
CALL init_add_column('credit_report', 'actual_controller',
  "varchar(128) DEFAULT NULL COMMENT '实际控制人（企业）'");
CALL init_add_column('credit_report', 'main_shareholder',
  "varchar(256) DEFAULT NULL COMMENT '主要出资方（企业，名称+比例）'");
CALL init_add_column('credit_report', 'shareholder_count',
  "int DEFAULT NULL COMMENT '出资方数量（企业）'");
CALL init_add_column('credit_report', 'credit_org_count',
  "int DEFAULT NULL COMMENT '发生信贷交易的机构数（企业）'");
CALL init_add_column('credit_report', 'first_credit_year',
  "int DEFAULT NULL COMMENT '首次有信贷交易的年份（企业）'");
CALL init_add_column('credit_report', 'unclosed_org_count',
  "int DEFAULT NULL COMMENT '当前有未结清信贷交易的机构数（企业）'");
CALL init_add_column('credit_report', 'loan_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '借贷交易余额（元）'");
CALL init_add_column('credit_report', 'guarantee_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '担保交易余额（元）'");
CALL init_add_column('credit_report', 'recovered_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '被追偿余额（元）'");
CALL init_add_column('credit_report', 'attention_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '借贷关注类余额（元）'");
CALL init_add_column('credit_report', 'bad_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '借贷不良类余额（元）'");
CALL init_add_column('credit_report', 'unclosed_account_count',
  "int DEFAULT NULL COMMENT '未结清账户数（企业）'");
CALL init_add_column('credit_report', 'unclosed_balance',
  "decimal(18,2) DEFAULT NULL COMMENT '未结清余额（元）'");
CALL init_add_column('credit_report', 'non_credit_account_count',
  "int DEFAULT NULL COMMENT '非信贷交易账户数'");
CALL init_add_column('credit_report', 'tax_arrears_count',
  "int DEFAULT NULL COMMENT '欠税记录条数'");
CALL init_add_column('credit_report', 'civil_judgment_count',
  "int DEFAULT NULL COMMENT '民事判决记录条数'");
CALL init_add_column('credit_report', 'enforcement_count',
  "int DEFAULT NULL COMMENT '强制执行记录条数'");
CALL init_add_column('credit_report', 'penalty_count',
  "int DEFAULT NULL COMMENT '行政处罚记录条数'");
CALL init_add_column('credit_report', 'non_revolving_total',
  "decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度总额（元）'");
CALL init_add_column('credit_report', 'non_revolving_used',
  "decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度已用（元）'");
CALL init_add_column('credit_report', 'non_revolving_available',
  "decimal(18,2) DEFAULT NULL COMMENT '非循环信用额度剩余可用（元）'");
CALL init_add_column('credit_report', 'revolving_total',
  "decimal(18,2) DEFAULT NULL COMMENT '循环信用额度总额（元）'");
CALL init_add_column('credit_report', 'revolving_used',
  "decimal(18,2) DEFAULT NULL COMMENT '循环信用额度已用（元）'");
CALL init_add_column('credit_report', 'revolving_available',
  "decimal(18,2) DEFAULT NULL COMMENT '循环信用额度剩余可用（元）'");

-- 2. credit_report_item：企业信贷明细字段
CALL init_add_column('credit_report_item', 'risk_class',
  "varchar(32) DEFAULT NULL COMMENT '五级分类：正常/关注/次级/可疑/损失/违约/未分类（企业报告）'");
CALL init_add_column('credit_report_item', 'overdue_amount',
  "decimal(18,2) DEFAULT NULL COMMENT '逾期总额（企业报告，元）'");
CALL init_add_column('credit_report_item', 'overdue_principal',
  "decimal(18,2) DEFAULT NULL COMMENT '逾期本金（企业报告，元）'");
CALL init_add_column('credit_report_item', 'overdue_months',
  "int DEFAULT NULL COMMENT '逾期月数（企业报告）'");
CALL init_add_column('credit_report_item', 'close_date',
  "date DEFAULT NULL COMMENT '关闭/结清日期（企业已结清信贷）'");
CALL init_add_column('credit_report_item', 'last_repay_date',
  "date DEFAULT NULL COMMENT '最近一次还款日期'");
CALL init_add_column('credit_report_item', 'last_repay_amount',
  "decimal(18,2) DEFAULT NULL COMMENT '最近一次还款金额（元）'");
CALL init_add_column('credit_report_item', 'last_repay_form',
  "varchar(64) DEFAULT NULL COMMENT '最近一次还款形式：正常还款/提前还款等'");
CALL init_add_column('credit_report_item', 'report_date',
  "date DEFAULT NULL COMMENT '信息报告日期'");

-- 3. 表注释同步
ALTER TABLE `credit_report`
  COMMENT = '信用报告：一行=一份征信报告的表头与概要统计（个人/企业共用），判重键=报告编号 report_no';
ALTER TABLE `credit_report_item`
  COMMENT = '征信报告明细：混合存放信用卡/贷款/担保/授信/票据/查询记录，用 item_type 区分，各类型只填自己的字段';

DROP PROCEDURE IF EXISTS init_add_column;
