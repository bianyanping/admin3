package tech.wetech.admin3.ocrApi.service;

import org.springframework.stereotype.Service;
import tech.wetech.admin3.ocrApi.model.BankStatement;
import tech.wetech.admin3.ocrApi.model.BankStatementTransaction;

import java.math.BigDecimal;
import java.util.List;

/**
 * 分析派生列计算：归一化对手名/账号、摘要分类、取现标志。
 *
 * <p>写入与历史回填共用本服务，保证两条路径口径完全一致；规则词表见
 * {@link TransactionRuleConstants}。
 */
@Service
public class TransactionDerivedFieldService {

  /**
   * 流水单层面的派生列：户名归一化、账号仅数字。
   */
  public void applyHeader(BankStatement statement) {
    statement.setAccountHolderNorm(normalizeHolder(statement.getAccountHolder()));
    statement.setAccountNoDigits(TransactionRuleConstants.digitsOnly(statement.getAccountNo()));
  }

  /**
   * 整份流水单的派生列（表头 + 全部明细）；导入、合并、表头修改后调用。
   */
  public void applyAll(BankStatement statement) {
    applyHeader(statement);
    for (BankStatementTransaction tx : statement.getTransactions()) {
      apply(tx, statement.getBankCode(), statement.getBankName());
    }
  }

  /**
   * 单笔明细的派生列。
   */
  public void apply(BankStatementTransaction tx, String bankCode, String bankName) {
    String counterpartyName = tx.getCounterpartyName();
    tx.setCounterpartyNameNorm(normalizeHolder(counterpartyName));
    tx.setCounterpartyAccountDigits(TransactionRuleConstants.digitsOnly(tx.getCounterpartyAccount()));
    tx.setSummaryCategory(TransactionRuleConstants.classifySummary(tx.getSummary()));

    List<String> matched = List.of();
    int cashFlag = 0;
    if (isOutgoing(tx)) {
      String text = TransactionRuleConstants.cashText(tx.getSummary(), tx.getPurpose(),
        tx.getPostscript(), tx.getRemark());
      boolean depositOrFee = TransactionRuleConstants.containsAny(text,
        TransactionRuleConstants.CASH_DEPOSIT_KEYWORDS)
        || TransactionRuleConstants.containsAny(text, TransactionRuleConstants.CASH_FEE_KEYWORDS);
      if (!depositOrFee) {
        matched = TransactionRuleConstants.matchedKeywords(text,
          TransactionRuleConstants.CASH_WITHDRAW_KEYWORDS);
        if (!matched.isEmpty()) {
          // 钱包类「提现」属于银行卡与钱包之间的划转，单独标记以便接口统计排除笔数
          boolean wallet = TransactionRuleConstants.containsAny(text,
            TransactionRuleConstants.CASH_WALLET_KEYWORDS)
            || TransactionRuleConstants.isThirdPartyWallet(bankCode, bankName);
          cashFlag = wallet ? 2 : 1;
        }
      }
    }
    tx.setCashFlag(cashFlag);
    tx.setCashKeywords(matched.isEmpty() ? null : String.join(",", matched));
  }

  /**
   * 支出且不是「其他」方向（口径与原取现判定一致）。
   */
  private static boolean isOutgoing(BankStatementTransaction tx) {
    String direction = tx.getDirection();
    if (TransactionRuleConstants.DIRECTION_OTHER.equals(direction)) {
      return false;
    }
    if ("出".equals(direction)) {
      return true;
    }
    BigDecimal amount = tx.getAmount();
    return direction == null && amount != null && amount.signum() < 0;
  }

  /**
   * 归一化列统一存空串而非 NULL：NULL 用于标记「尚未回填」。
   */
  private static String normalizeHolder(String raw) {
    return TransactionRuleConstants.normalizeCounterpartyName(raw);
  }
}
