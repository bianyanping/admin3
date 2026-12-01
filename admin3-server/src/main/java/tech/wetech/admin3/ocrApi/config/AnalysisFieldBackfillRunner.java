package tech.wetech.admin3.ocrApi.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tech.wetech.admin3.ocrApi.model.BankStatement;
import tech.wetech.admin3.ocrApi.model.BankStatementTransaction;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.TransactionDerivedFieldService;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史流水补齐分析派生列（归一化对手名、摘要分类、取现标志）。
 *
 * <p>P0 分析接口改为库内聚合后，直接依赖这些物化列；旧数据需要一次性回填。
 * 按主键分页批处理，已回填的行（归一化列非 NULL）不再参与，可重复执行。
 * 回填期间接口读取的仍是旧口径，结果最多滞后一个回填窗口。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class AnalysisFieldBackfillRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(AnalysisFieldBackfillRunner.class);

  private static final int STATEMENT_BATCH = 500;
  private static final int TRANSACTION_BATCH = 1000;

  private final JdbcTemplate jdbcTemplate;
  private final TransactionDerivedFieldService derivedFieldService;
  private final AnalysisCacheService analysisCacheService;

  public AnalysisFieldBackfillRunner(JdbcTemplate jdbcTemplate,
                                     TransactionDerivedFieldService derivedFieldService,
                                     AnalysisCacheService analysisCacheService) {
    this.jdbcTemplate = jdbcTemplate;
    this.derivedFieldService = derivedFieldService;
    this.analysisCacheService = analysisCacheService;
  }

  @Override
  public void run(ApplicationArguments args) {
    try {
      int statements = backfillStatements();
      int transactions = backfillTransactions();
      if (statements > 0 || transactions > 0) {
        log.info("已回填分析派生列：流水单 {} 份，明细 {} 笔", statements, transactions);
        // 回填前后口径不同，清掉可能已按旧派生列生成的缓存
        analysisCacheService.invalidate();
      }
    } catch (Exception e) {
      log.warn("回填分析派生列失败：{}", e.getMessage());
    }
  }

  private int backfillStatements() {
    int total = 0;
    long[] cursor = {0};
    while (true) {
      List<Object[]> batch = new ArrayList<>();
      jdbcTemplate.query(
        "select id, account_holder, account_no from bank_statement "
          + "where (account_holder_norm is null or account_no_digits is null) and id > ? "
          + "order by id limit " + STATEMENT_BATCH,
        rs -> {
          BankStatement statement = new BankStatement();
          statement.setAccountHolder(rs.getString("account_holder"));
          statement.setAccountNo(rs.getString("account_no"));
          derivedFieldService.applyHeader(statement);
          batch.add(new Object[]{statement.getAccountHolderNorm(), statement.getAccountNoDigits(),
            rs.getLong("id")});
          cursor[0] = rs.getLong("id");
        },
        cursor[0]);
      if (batch.isEmpty()) {
        return total;
      }
      jdbcTemplate.batchUpdate(
        "update bank_statement set account_holder_norm = ?, account_no_digits = ? where id = ?", batch);
      total += batch.size();
    }
  }

  private int backfillTransactions() {
    int total = 0;
    long lastId = 0;
    while (true) {
      List<Object[]> batch = new ArrayList<>();
      long[] cursor = {lastId};
      jdbcTemplate.query(
        "select t.id, t.counterparty_name, t.counterparty_account, t.summary, t.purpose, "
          + "t.postscript, t.remark, t.direction, t.amount, s.bank_code, s.bank_name "
          + "from bank_statement_transaction t join bank_statement s on s.id = t.statement_id "
          + "where (t.counterparty_name_norm is null or t.summary_category is null) and t.id > ? "
          + "order by t.id limit " + TRANSACTION_BATCH,
        rs -> {
          BankStatementTransaction tx = new BankStatementTransaction();
          tx.setCounterpartyName(rs.getString("counterparty_name"));
          tx.setCounterpartyAccount(rs.getString("counterparty_account"));
          tx.setSummary(rs.getString("summary"));
          tx.setPurpose(rs.getString("purpose"));
          tx.setPostscript(rs.getString("postscript"));
          tx.setRemark(rs.getString("remark"));
          tx.setDirection(rs.getString("direction"));
          tx.setAmount(rs.getBigDecimal("amount"));
          derivedFieldService.apply(tx, rs.getString("bank_code"), rs.getString("bank_name"));
          batch.add(new Object[]{tx.getCounterpartyNameNorm(), tx.getCounterpartyAccountDigits(),
            tx.getSummaryCategory(), tx.getCashFlag(), tx.getCashKeywords(), rs.getLong("id")});
          cursor[0] = rs.getLong("id");
        },
        cursor[0]);
      if (batch.isEmpty()) {
        return total;
      }
      lastId = cursor[0];
      jdbcTemplate.batchUpdate(
        "update bank_statement_transaction set counterparty_name_norm = ?, "
          + "counterparty_account_digits = ?, summary_category = ?, cash_flag = ?, cash_keywords = ? "
          + "where id = ?", batch);
      total += batch.size();
    }
  }
}
