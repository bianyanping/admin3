-- 关键词分析按户名过滤：为 bank_statement.account_holder 增加索引。
-- 可重复执行；生产库执行一次即可。
DROP PROCEDURE IF EXISTS add_bs_account_holder_index;
DELIMITER $$
CREATE PROCEDURE add_bs_account_holder_index()
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'bank_statement'
      AND index_name = 'idx_bs_account_holder'
  ) THEN
    ALTER TABLE bank_statement ADD INDEX idx_bs_account_holder (account_holder);
  END IF;
END$$
DELIMITER ;
CALL add_bs_account_holder_index();
DROP PROCEDURE add_bs_account_holder_index;
