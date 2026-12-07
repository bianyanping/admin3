package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.ocrApi.layout.AmountNormalizer;
import tech.wetech.admin3.ocrApi.layout.PdfColumnTableReader;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国民生银行「个人账户对账单」原生 PDF（文本层）解析器。
 *
 * <p>版式（横向 A4，每页重复表头，共 11 列）：
 * <pre>
 *   个人账户对账单
 *   客户姓名:黄明玉  客户账号:6226225501369449  产品名称:活期  币种:人民币  钞汇标志:钞
 *   开户机构:中国民生银行股份有限公司南宁分行营业部  账户账号:50000000000202812993
 *   起止日期:2025/12/02-2026/12/02  筛选条件:全部  证件号码:452131198212043347
 *   凭证类型 凭证号码 交易时间 摘要 交易金额 账户余额 现转标志 交易渠道 交易机构 对方户名/账号 对方行名
 *   卡 6226225501 2025/12/02 14:26:25 银联入账- 2,663.47 5,419.57 转账 银联 9003 易生支付有限公司/215700161 中国银联股份有限公司
 *      369449
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>单金额列且带正负号：正=收入，负=支出；余额为同笔交易后的账户余额；</li>
 *   <li>PDFBox 把日期与时间并成一段（2025/12/02 14:26:25），摘要、对方户名/账号、
 *       对方行名、凭证号码都会折行，统一按表头坐标归行、按列拼接；</li>
 *   <li>末页最后一行是「支出交易总额/收入交易总额/合计笔数」汇总，只用于校验，
 *       不能当作明细；页脚的打印信息与下划线需要截断；</li>
 *   <li>明细为倒序？本版式为正序（最早在前），余额勾稽为「上一笔余额 + 本笔金额 = 本笔余额」。</li>
 * </ul>
 */
public final class MinshengPersonalNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile("客\\s*户\\s*姓\\s*名\\s*[：:]\\s*([^\\s，,]+)");
  /** 客户账号是卡片号，账户账号是结算账户；优先使用客户账号，缺失时回退账户账号 */
  private static final Pattern CUSTOMER_ACCOUNT = Pattern.compile("客\\s*户\\s*账\\s*号\\s*[：:]\\s*([0-9*Xx-]{6,})");
  private static final Pattern MAIN_ACCOUNT = Pattern.compile("账\\s*户\\s*账\\s*号\\s*[：:]\\s*([0-9*Xx-]{6,})");
  private static final Pattern CURRENCY = Pattern.compile("币\\s*种\\s*[：:]\\s*([^\\s，,]+)");
  /** 起止日期：2025/12/02-2026/12/02 */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "起\\s*止\\s*日\\s*期\\s*[：:]\\s*(\\d{4})/(\\d{2})/(\\d{2})\\s*[-–—~至]\\s*(\\d{4})/(\\d{2})/(\\d{2})");
  private static final Pattern PRINT_TIME = Pattern.compile(
    "打\\s*印\\s*时\\s*间\\s*[：:]\\s*(\\d{4}-\\d{2}-\\d{2})\\s*(\\d{2}:\\d{2}:\\d{2})");

  /** 表头文字 → 字段名 */
  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("凭证类型", "voucherType");
    COLUMNS.put("凭证号码", "voucherNo");
    COLUMNS.put("交易时间", "transTime");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("交易金额", "amount");
    COLUMNS.put("账户余额", "balance");
    COLUMNS.put("现转标志", "transferFlag");
    COLUMNS.put("交易渠道", "channel");
    COLUMNS.put("交易机构", "branch");
    COLUMNS.put("对方户名/账号", "counterparty");
    COLUMNS.put("对方行名", "counterpartyBank");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of(
    "transTime", "amount", "balance");

  /** PDFBox 把日期与时间并成一段；少数版本可能分成两段 */
  private static final Pattern ROW_DATETIME = Pattern.compile(
    "(\\d{4}/\\d{2}/\\d{2})(?:\\s+(\\d{2}:\\d{2}:\\d{2}))?");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

  /** 末页汇总行：支出交易总额 / 收入交易总额 / 合计笔数 */
  private static final Pattern FOOTER_TOTAL = Pattern.compile(
    "支\\s*出\\s*交\\s*易\\s*总\\s*额\\s*[：:]?\\s*(-?[\\d,]+(?:\\.\\d{1,2})?).*?"
      + "收\\s*入\\s*交\\s*易\\s*总\\s*额\\s*[：:]?\\s*(-?[\\d,]+(?:\\.\\d{1,2})?)"
      + "(?:.*?合\\s*计\\s*笔\\s*数\\s*[：:]?\\s*(\\d+))?");

  /** 末页汇总/页脚：从出现位置整段丢弃，避免混入最后一个单元格 */
  private static final Pattern FOOTER_MARK = Pattern.compile(
    "_{2,}.*|支\\s*出\\s*交\\s*易\\s*总\\s*额.*|收\\s*入\\s*交\\s*易\\s*总\\s*额.*"
      + "|合\\s*计\\s*笔\\s*数.*|打\\s*印\\s*渠\\s*道.*|打\\s*印\\s*柜\\s*员.*|打\\s*印\\s*时\\s*间.*"
      + "|第\\s*\\d+\\s*页.*");

  private MinshengPersonalNativePdfParser() {
  }

  /** 是否为民生银行「个人账户对账单」版式（区别于对公「对公账户交易明细」）。 */
  public static boolean supports(File pdfFile) throws IOException {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(1);
      stripper.setEndPage(Math.min(2, doc.getNumberOfPages()));
      String text = stripper.getText(doc).replaceAll("[\\s\\u00A0\\u3000]", "");
      return text.contains("个人账户对账单")
        && text.contains("现转标志")
        && text.contains("交易金额");
    }
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("中国民生银行");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);

      String firstPage = null;
      String lastPage = null;
      int totalPages = doc.getNumberOfPages();
      for (int p = 1; p <= totalPages; p++) {
        stripper.setStartPage(p);
        stripper.setEndPage(p);
        String pageText = stripper.getText(doc);
        raw.append(pageText).append('\n');
        if (p == 1) {
          firstPage = pageText;
        }
        lastPage = pageText;
      }
      if (firstPage != null) {
        fillHeader(firstPage, header, summary);
      }
      if (header.getCurrency() == null) {
        header.setCurrency("人民币");
      }

      int seq = 0;
      for (PdfColumnTableReader.Row row : PdfColumnTableReader.read(
        doc, COLUMNS, REQUIRED_COLUMNS, "transTime", ROW_DATETIME)) {
        TransactionDTO tx = buildTransaction(row, ++seq);
        if (tx != null) {
          transactions.add(tx);
        }
      }

      fillSummary(transactions, summary, lastPage);
      if (header.getStartDate() == null || header.getEndDate() == null) {
        fillDateRangeFromTransactions(header, transactions);
      }
    }

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  private static void fillHeader(String pageText, StatementHeader header, StatementSummary summary) {
    if (pageText == null) {
      return;
    }
    for (String line : pageText.split("\\r?\\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (header.getAccountNo() == null) {
        Matcher m = CUSTOMER_ACCOUNT.matcher(trimmed);
        if (m.find()) {
          header.setAccountNo(m.group(1));
        }
      }
      if (header.getAccountHolder() == null) {
        Matcher m = HOLDER.matcher(trimmed);
        if (m.find()) {
          header.setAccountHolder(m.group(1));
        }
      }
      if (header.getCurrency() == null) {
        Matcher m = CURRENCY.matcher(trimmed);
        if (m.find()) {
          header.setCurrency(m.group(1));
        }
      }
      Matcher dm = DATE_RANGE.matcher(trimmed);
      if (dm.find()) {
        header.setStartDate(LocalDate.of(
          Integer.parseInt(dm.group(1)), Integer.parseInt(dm.group(2)),
          Integer.parseInt(dm.group(3))));
        header.setEndDate(LocalDate.of(
          Integer.parseInt(dm.group(4)), Integer.parseInt(dm.group(5)),
          Integer.parseInt(dm.group(6))));
      }
      if (summary.getApplyTime() == null) {
        Matcher pm = PRINT_TIME.matcher(trimmed);
        if (pm.find()) {
          summary.setApplyTime(pm.group(1) + " " + pm.group(2));
        }
      }
    }
    if (header.getAccountNo() == null) {
      Matcher m = MAIN_ACCOUNT.matcher(pageText);
      if (m.find()) {
        header.setAccountNo(m.group(1));
      }
    }
  }

  private static void fillDateRangeFromTransactions(StatementHeader header,
                                                    List<TransactionDTO> transactions) {
    LocalDate min = null;
    LocalDate max = null;
    for (TransactionDTO tx : transactions) {
      LocalDate date = tx.getTransDate();
      if (date == null) {
        continue;
      }
      if (min == null || date.isBefore(min)) min = date;
      if (max == null || date.isAfter(max)) max = date;
    }
    if (header.getStartDate() == null) header.setStartDate(min);
    if (header.getEndDate() == null) header.setEndDate(max);
  }

  /**
   * 汇总优先采用末页「支出/收入交易总额」（独立口径，供导入服务做对账校验），
   * 解析不到时按明细累计；笔数始终按明细统计。
   */
  private static void fillSummary(List<TransactionDTO> transactions, StatementSummary summary,
                                  String lastPage) {
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    for (TransactionDTO tx : transactions) {
      BigDecimal amount = tx.getAmount();
      if (amount == null || amount.signum() == 0) {
        continue;
      }
      if (amount.signum() > 0) {
        income = income.add(amount);
        incomeCount++;
      } else {
        expense = expense.add(amount.negate());
        expenseCount++;
      }
    }

    BigDecimal footerIncome = null;
    BigDecimal footerExpense = null;
    if (lastPage != null) {
      Matcher m = FOOTER_TOTAL.matcher(lastPage);
      if (m.find()) {
        footerExpense = amount(m.group(1));
        footerIncome = amount(m.group(2));
      }
    }
    summary.setTotalIncome(footerIncome != null ? footerIncome : income);
    summary.setIncomeCount(incomeCount);
    summary.setTotalExpense(footerExpense != null ? footerExpense : expense);
    summary.setExpenseCount(expenseCount);
  }

  private static TransactionDTO buildTransaction(PdfColumnTableReader.Row row, int seq) {
    Matcher tm = ROW_DATETIME.matcher(text(row, "transTime"));
    if (!tm.matches()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.parse(tm.group(1), DATE_FORMAT);
    } catch (Exception e) {
      return null;
    }

    BigDecimal amount = money(text(row, "amount"));
    BigDecimal balance = money(text(row, "balance"));
    if (amount == null) {
      return null;
    }

    String direction = amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : null;

    TransactionDTO tx = new TransactionDTO();
    tx.setSeqNo(seq);
    tx.setTransDate(date);
    if (tm.group(2) != null) {
      tx.setTransTime(tm.group(2));
      try {
        tx.setTransDateTime(LocalDateTime.of(date, LocalTime.parse(tm.group(2))));
      } catch (Exception ignored) {
        tx.setTransDateTime(date.atStartOfDay());
      }
    } else {
      tx.setTransDateTime(date.atStartOfDay());
    }
    tx.setAmount(amount);
    tx.setBalance(balance);
    tx.setDirection(direction);
    tx.setAmountSignExplicit(true);

    String summaryText = compact(text(row, "summary"));
    tx.setSummary(summaryText);
    tx.setChannel(compact(text(row, "channel")));

    // 对方户名/账号在同一格，用最后一个 / 分隔；户名中不会出现 /
    String counterparty = compact(text(row, "counterparty"));
    if (counterparty != null) {
      int slash = counterparty.lastIndexOf('/');
      if (slash > 0) {
        tx.setCounterpartyName(emptyToNull(counterparty.substring(0, slash)));
        tx.setCounterpartyAccount(emptyToNull(counterparty.substring(slash + 1)));
      } else if (counterparty.matches("[0-9A-Za-z_*\\-]{4,}")) {
        tx.setCounterpartyAccount(counterparty);
      } else {
        tx.setCounterpartyName(counterparty);
      }
    }

    // 凭证类型/号码、交易机构、现转标志没有独立字段，合并到备注便于回溯
    StringBuilder remark = new StringBuilder();
    appendRemark(remark, "凭证类型", compact(text(row, "voucherType")));
    appendRemark(remark, "凭证号", compact(text(row, "voucherNo")));
    appendRemark(remark, "交易机构", compact(text(row, "branch")));
    appendRemark(remark, "现转标志", compact(text(row, "transferFlag")));
    appendRemark(remark, "对方行", compact(text(row, "counterpartyBank")));
    tx.setRemark(remark.length() == 0 ? null : remark.toString());
    return tx;
  }

  private static void appendRemark(StringBuilder remark, String label, String value) {
    if (value == null) {
      return;
    }
    if (remark.length() > 0) {
      remark.append(';');
    }
    remark.append(label).append(':').append(value);
  }

  private static String text(PdfColumnTableReader.Row row, String field) {
    String value = row.get(field);
    if (value == null) {
      return "";
    }
    // 末页汇总行/页脚可能被并入最后一个单元格，先按标记截断
    String cleaned = FOOTER_MARK.matcher(value).replaceAll(" ");
    return cleaned.replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
  }

  private static BigDecimal money(String text) {
    if (text == null || text.isEmpty()) {
      return null;
    }
    Matcher m = MONEY.matcher(text);
    if (!m.find()) {
      return null;
    }
    try {
      return AmountNormalizer.normalize(m.group());
    } catch (Exception e) {
      return null;
    }
  }

  /** 汇总金额没有正负号，统一按绝对值处理 */
  private static BigDecimal amount(String value) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    BigDecimal parsed = money(value);
    return parsed == null ? null : parsed.abs();
  }

  private static String compact(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    if (value.isEmpty() || "-".equals(value) || "--".equals(value)) {
      return null;
    }
    return value;
  }

  private static String emptyToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }
}
