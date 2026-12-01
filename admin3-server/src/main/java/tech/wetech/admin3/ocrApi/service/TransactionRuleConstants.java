package tech.wetech.admin3.ocrApi.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 流水分析口径常量与文本规则。
 *
 * <p>同一份规则被三处复用：写入时计算派生列、历史数据回填、分析接口返回的命中关键词，
 * 避免规则在多处漂移。修改词表或分类规则后需升 {@link #RULE_VERSION} 并重跑回填任务。
 */
public final class TransactionRuleConstants {

  /**
   * 规则版本：词表/分类规则变更时自增，回填任务据此判断是否需要重算。
   */
  public static final int RULE_VERSION = 1;

  /**
   * 取现关键词（小写匹配）：命中摘要/用途/附言/备注任一字段即视为取现类交易。
   */
  public static final List<String> CASH_WITHDRAW_KEYWORDS = List.of(
    "现金支取", "支取现金", "柜面取款", "atm取款", "atm取现", "atm取钱", "现金取款",
    "取现", "取款", "提现", "现支", "卡取");

  /**
   * 现金存入类关键词：不视为取现。
   */
  public static final List<String> CASH_DEPOSIT_KEYWORDS = List.of("存入", "存款", "存现", "存钞");

  /**
   * 费用类关键词：取现手续费等单独扣费记录不计入取现笔数与金额。
   */
  public static final List<String> CASH_FEE_KEYWORDS = List.of("手续费", "服务费", "工本费", "扣费");

  /**
   * 第三方钱包关键词：银行流水摘要里的「微信零钱提现」等是银行卡与钱包之间的划转，不是取现。
   */
  public static final List<String> CASH_WALLET_KEYWORDS = List.of("零钱提现", "微信", "支付宝", "财付通", "余额宝");

  /**
   * 不计收支的数据源方向（微信证明的「其他」）。
   */
  public static final String DIRECTION_OTHER = "其他";

  private TransactionRuleConstants() {
  }

  /**
   * 对手户名清洗：去掉所有空白（含全角空格），英文转小写；不做近似合并。
   */
  public static String normalizeCounterpartyName(String raw) {
    if (raw == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
        continue;
      }
      sb.append(c);
    }
    return sb.toString().toLowerCase(Locale.ROOT);
  }

  /**
   * 展示用对手名：去首尾空白并把连续空白压成一个空格。
   */
  public static String displayCounterpartyName(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.replaceAll("[\\s\\u3000]+", " ").trim();
  }

  /**
   * 账号仅数字。
   */
  public static String digitsOnly(String value) {
    if (value == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isDigit(c)) {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /**
   * 取现判定文本：摘要、用途、附言、备注合并后转小写。
   */
  public static String cashText(String summary, String purpose, String postscript, String remark) {
    StringBuilder sb = new StringBuilder();
    for (String value : new String[]{summary, purpose, postscript, remark}) {
      if (value != null && !value.isBlank()) {
        sb.append(value).append(' ');
      }
    }
    return sb.toString().toLowerCase(Locale.ROOT);
  }

  public static boolean containsAny(String text, List<String> keywords) {
    for (String keyword : keywords) {
      if (text.contains(keyword)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 命中的关键词：去掉被更长命中词包含的短词（如「ATM取款」命中时不再重复返回「取款」），
   * 并把 atm 显示为大写。
   */
  public static List<String> matchedKeywords(String text, List<String> keywords) {
    List<String> matched = new ArrayList<>();
    for (String keyword : keywords) {
      if (!text.contains(keyword)) {
        continue;
      }
      boolean covered = false;
      for (String other : keywords) {
        if (other.length() > keyword.length() && other.contains(keyword) && text.contains(other)) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        matched.add(keyword.replace("atm", "ATM"));
      }
    }
    return matched;
  }

  /**
   * 是否为微信支付/支付宝等第三方钱包账单（其「提现」为钱包转出到银行卡，不是银行取现）。
   */
  public static boolean isThirdPartyWallet(String bankCode, String bankName) {
    String code = bankCode == null ? "" : bankCode.toUpperCase(Locale.ROOT);
    if ("WECHAT".equals(code) || "ALIPAY".equals(code)) {
      return true;
    }
    String name = bankName == null ? "" : bankName;
    return name.contains("微信") || name.contains("支付宝");
  }

  /**
   * 按摘要关键字归类，用于首页「流水构成占比」。
   */
  public static String classifySummary(String summary) {
    if (summary == null || summary.isBlank()) {
      return "其他";
    }
    String s = summary;
    if (s.contains("工资") || s.contains("薪")) {
      return "工资";
    }
    if (s.contains("利息")) {
      return "利息";
    }
    if (s.contains("手续费") || s.contains("费用") || s.contains("服务费")) {
      return "手续费";
    }
    if (s.contains("转账") || s.contains("汇款") || s.contains("转出")
      || s.contains("转入") || s.contains("跨行") || s.contains("汇入") || s.contains("汇出")) {
      return "转账";
    }
    if (s.contains("消费") || s.contains("购物") || s.contains("支付")
      || s.contains("刷卡") || s.contains("快捷")) {
      return "消费";
    }
    return "其他";
  }
}
