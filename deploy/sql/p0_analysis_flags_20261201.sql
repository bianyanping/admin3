-- P0 分析聚合改造：派生列 + 索引 + 归一化回填。
--
-- 背景：分析接口原来把整户明细取回 JVM 统计，改造后由库内聚合完成，
--       因此需要把「行内可判定」的口径物化成列（归一化对手名、摘要分类、取现标志）。
--
-- 执行说明：
--   * 可重复执行；只新增列/索引，不改动已有列，可随时回滚（DROP COLUMN / DROP INDEX）。
--   * 本脚本只回填纯 SQL 可算出的归一化列；summary_category / cash_flag / cash_keywords
--     依赖摘要分类词表与表头银行编码，由应用启动时的回填任务（Java 同一套规则）补齐。
--   * 大表执行 ALTER 前请确认磁盘余量，并避免与应用 ddl-auto=update 并发改表。
--
-- 与 deploy/sql/init_all.sql 保持一致：新环境由 init_all.sql 一次建出同样的结构。

DROP PROCEDURE IF EXISTS p0_add_column;
DROP PROCEDURE IF EXISTS p0_add_index;

DELIMITER $$

CREATE PROCEDURE p0_add_column(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_definition TEXT)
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

CREATE PROCEDURE p0_add_index(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_columns TEXT)
BEGIN
  IF EXISTS (SELECT 1 FROM information_schema.tables
             WHERE table_schema = DATABASE() AND table_name = p_table)
     AND NOT EXISTS (SELECT 1 FROM information_schema.statistics
                     WHERE table_schema = DATABASE() AND table_name = p_table
                       AND index_name = p_index) THEN
    SET @ddl := CONCAT('ALTER TABLE `', p_table, '` ADD INDEX `', p_index, '` (', p_columns, ')');
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$

DELIMITER ;

-- 1. 流水明细派生列
CALL p0_add_column('bank_statement_transaction', 'counterparty_name_norm',
  'varchar(128) DEFAULT NULL COMMENT ''对手户名归一化（去空白 + 小写），等价分析接口的 normalizeCounterpartyName''');
CALL p0_add_column('bank_statement_transaction', 'counterparty_account_digits',
  'varchar(64) DEFAULT NULL COMMENT ''对方账号仅数字（自转账号比对用）''');
CALL p0_add_column('bank_statement_transaction', 'summary_category',
  'varchar(32) DEFAULT NULL COMMENT ''摘要分类：工资/利息/手续费/转账/消费/其他''');
CALL p0_add_column('bank_statement_transaction', 'cash_flag',
  'tinyint NOT NULL DEFAULT 0 COMMENT ''取现标志：0=非取现 1=取现 2=钱包提现排除''');
CALL p0_add_column('bank_statement_transaction', 'cash_keywords',
  'varchar(64) DEFAULT NULL COMMENT ''命中的取现关键词，逗号分隔''');

-- 2. 流水单归一化列
CALL p0_add_column('bank_statement', 'account_holder_norm',
  'varchar(128) DEFAULT NULL COMMENT ''户名归一化（去空白 + 小写），用于户名筛选与分析口径判定''');
CALL p0_add_column('bank_statement', 'account_no_digits',
  'varchar(64) DEFAULT NULL COMMENT ''账号仅数字，用于可见账户字典与自转判定''');

-- 3. 索引（P0 只建 5 个，避免导入写入放大）
CALL p0_add_index('bank_statement_transaction', 'idx_tx_norm_name', '`counterparty_name_norm`');
CALL p0_add_index('bank_statement_transaction', 'idx_tx_cash', '`cash_flag`,`statement_id`');
CALL p0_add_index('bank_statement_transaction', 'idx_tx_stmt_dir_date', '`statement_id`,`direction`,`trans_date`');
CALL p0_add_index('bank_statement_transaction', 'idx_tx_stmt_norm', '`statement_id`,`counterparty_name_norm`');
CALL p0_add_index('bank_statement', 'idx_bs_holder_norm', '`account_holder_norm`');

-- 4. 归一化回填（只覆盖纯 SQL 可算的列，可重复执行）
--    口径：去掉 ASCII 空格与全角空格后转小写，与 Java normalizeCounterpartyName 一致。
UPDATE bank_statement_transaction
SET counterparty_name_norm = LOWER(REPLACE(REPLACE(counterparty_name, ' ', ''), '　', '')),
    counterparty_account_digits = REGEXP_REPLACE(counterparty_account, '[^0-9]', '')
WHERE counterparty_name_norm IS NULL OR counterparty_account_digits IS NULL;

UPDATE bank_statement
SET account_holder_norm = LOWER(REPLACE(REPLACE(account_holder, ' ', ''), '　', '')),
    account_no_digits   = REGEXP_REPLACE(account_no, '[^0-9]', '')
WHERE account_holder_norm IS NULL OR account_no_digits IS NULL;

DROP PROCEDURE IF EXISTS p0_add_column;
DROP PROCEDURE IF EXISTS p0_add_index;

-- 5. 回填结果核对：两列均应为 0
SELECT 'p0 归一化回填' AS item,
       (SELECT COUNT(*) FROM bank_statement_transaction
         WHERE counterparty_name_norm IS NULL OR counterparty_account_digits IS NULL) AS tx_pending,
       (SELECT COUNT(*) FROM bank_statement
         WHERE account_holder_norm IS NULL OR account_no_digits IS NULL) AS statement_pending;

-- 6. 摘要分类/取现标志：由应用启动时的 AnalysisFieldBackfillRunner 用同一套规则回填，
--    完成后下列查询应为 0；回填期间不要开启分析缓存。
SELECT 'p0 规则回填' AS item,
       (SELECT COUNT(*) FROM bank_statement_transaction WHERE summary_category IS NULL) AS summary_pending,
       (SELECT COUNT(*) FROM bank_statement_transaction WHERE cash_flag = 1 AND cash_keywords IS NULL) AS cash_pending;
