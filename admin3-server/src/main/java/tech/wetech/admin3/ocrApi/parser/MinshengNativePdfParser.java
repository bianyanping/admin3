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
 * 中国民生银行「对公账户交易明细」原生 PDF（文本层）解析器。
 *
 * <p>版式（每页重复表头，共 10 列）：
 * <pre>
 *   客户名称: 南宁市新源汽车销售服务有限公司 客户账号:171932033 币种:人民币
 *   开户机构: 中国民生银行股份有限公司南宁丽原天际支行 起止日期:2025/09/01-2026/08/22
 *   交易时间 摘要 凭证类型 凭证号码 借方发生额 贷方发生额 账户余额 流水号 对方户名/账号 对方行名
 *   2025/09/01 往来款 网银凭证 00000222 0.00 257,000.00 359,162.75 ...
 *   10:28:43
 * </pre>
 *
 * <p>借贷分列：借方发生额=支出，贷方发生额=收入；交易时间列的日期与时间分两行，
 * 对方户名/账号在同一单元格用 {@code /} 分隔，长户名、长账号、对方行名都会折行，
 * 因此统一按表头坐标还原单元格。末页有一行带下划线的「借方发生总额/贷方发生总额/
 * 合计笔数/期末余额」汇总，需与页脚一起跳过，不进入明细。
 */
public final class MinshengNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile("客户名称[：:]\\s*([^\\s，,]+)");
  private static final Pattern ACCOUNT = Pattern.compile("客户账号[：:]\\s*([0-9*Xx-]{6,})");
  private static final Pattern CURRENCY = Pattern.compile(
    "币种[：:]\\s*(人民币|美元|欧元|港币|港元|日元|英镑|[A-Z]{3})");
  /** 起止日期：2025/09/01-2026/08/22 */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "起止日期[：:]\\s*(\\d{4})/(\\d{2})/(\\d{2})\\s*[-–—~至]\\s*(\\d{4})/(\\d{2})/(\\d{2})");

  /** 表头文字 → 字段名 */
  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("交易时间", "transTime");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("凭证类型", "voucherType");
    COLUMNS.put("凭证号码", "voucherNo");
    COLUMNS.put("借方发生额", "debit");
    COLUMNS.put("贷方发生额", "credit");
    COLUMNS.put("账户余额", "balance");
    COLUMNS.put("流水号", "serialNo");
    COLUMNS.put("对方户名/账号", "counterparty");
    COLUMNS.put("对方行名", "counterpartyBank");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of(
    "transTime", "debit", "credit", "balance");

  /** 日期与时间被拼成同一单元格：2025/09/0110:28:43 */
  private static final Pattern ROW_DATETIME = Pattern.compile(
    "(\\d{4}/\\d{2}/\\d{2})\\s*(\\d{2}:\\d{2}:\\d{2})?");
  private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

  /** 末页汇总/页脚：从出现位置整段丢弃，避免混入最后一个单元格 */
  private static final Pattern FOOTER_MARK = Pattern.compile(
    "_{2,}.*|借\\s*方\\s*发\\s*生\\s*总\\s*额.*|贷\\s*方\\s*发\\s*生\\s*总\\s*额.*"
      + "|合\\s*计\\s*笔\\s*数.*|期\\s*末\\s*余\\s*额.*|打\\s*印\\s*渠\\s*道.*|打\\s*印\\s*时\\s*间.*");

  private MinshengNativePdfParser() {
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
      int totalPages = doc.getNumberOfPages();
      for (int p = 1; p <= totalPages; p++) {
        stripper.setStartPage(p);
        stripper.setEndPage(p);
        String pageText = stripper.getText(doc);
        raw.append(pageText).append('\n');
        if (p == 1) {
          firstPage = pageText;
        }
      }
      if (firstPage != null) {
        fillHeader(firstPage, header);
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

      // 借贷合计按明细汇总（末页汇总行只用于校验，不参与解析）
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
      summary.setTotalIncome(income);
      summary.setIncomeCount(incomeCount);
      summary.setTotalExpense(expense);
      summary.setExpenseCount(expenseCount);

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

  private static void fillHeader(String pageText, StatementHeader header) {
    for (String line : pageText.split("\\r?\\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (header.getAccountNo() == null) {
        Matcher m = ACCOUNT.matcher(trimmed);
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

    BigDecimal debit = amount(text(row, "debit"));
    BigDecimal credit = amount(text(row, "credit"));
    BigDecimal balance = amount(text(row, "balance"));
    if (debit == null && credit == null && balance == null) {
      return null;
    }
    if (debit == null) debit = BigDecimal.ZERO;
    if (credit == null) credit = BigDecimal.ZERO;

    String direction;
    if (credit.signum() > 0) {
      direction = "入";
    } else if (debit.signum() > 0) {
      direction = "出";
    } else {
      direction = null;
    }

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
    tx.setAmount(credit.subtract(debit));
    tx.setBalance(balance);
    tx.setDirection(direction);
    tx.setRawDirection(debit.signum() > 0 ? "借" : (credit.signum() > 0 ? "贷" : null));
    tx.setAmountSignExplicit(true);

    String summaryText = compact(text(row, "summary"));
    tx.setSummary("-".equals(summaryText) || "--".equals(summaryText) ? null : summaryText);

    // 对方户名/账号在同一格，用最后一个 / 分隔；户名中不会出现 /
    // 少数长户名会被 PDFBox 合并成一段并整体落到「对方行名」列，需要拆回
    String counterparty = compact(text(row, "counterparty"));
    String counterpartyBank = compact(text(row, "counterpartyBank"));
    if (counterparty == null && counterpartyBank != null && counterpartyBank.contains("/")) {
      int slash = counterpartyBank.lastIndexOf('/');
      tx.setCounterpartyName(emptyToNull(counterpartyBank.substring(0, slash)));
      String rest = counterpartyBank.substring(slash + 1);
      Matcher am = Pattern.compile("^([0-9A-Za-z_*]+)(.*)$").matcher(rest);
      if (am.matches()) {
        tx.setCounterpartyAccount(emptyToNull(am.group(1)));
        counterpartyBank = emptyToNull(am.group(2));
      } else {
        tx.setCounterpartyAccount(emptyToNull(rest));
        counterpartyBank = null;
      }
    } else if (counterparty != null) {
      int slash = counterparty.lastIndexOf('/');
      if (slash > 0) {
        tx.setCounterpartyName(emptyToNull(counterparty.substring(0, slash)));
        tx.setCounterpartyAccount(emptyToNull(counterparty.substring(slash + 1)));
      } else if (counterparty.matches("[0-9A-Za-z_*\\-]{4,}")) {
        // 手续费等内部业务只印了对方科目/账号（如 5506-C070470），没有户名
        tx.setCounterpartyAccount(counterparty);
      } else {
        tx.setCounterpartyName(counterparty);
      }
    }
    // 凭证类型/号码、流水号、对方行名没有独立字段，合并到备注便于回溯
    StringBuilder remark = new StringBuilder();
    appendRemark(remark, "凭证类型", compact(text(row, "voucherType")));
    appendRemark(remark, "凭证号", compact(text(row, "voucherNo")));
    appendRemark(remark, "流水号", compact(text(row, "serialNo")));
    appendRemark(remark, "对方行", counterpartyBank);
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
    // 末页汇总行可能被并入最后一个单元格，先按标记截断
    String cleaned = FOOTER_MARK.matcher(value).replaceAll(" ");
    return cleaned.replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
  }

  private static BigDecimal amount(String text) {
    String s = text == null ? "" : text.replaceAll("[^0-9.,\\-+]", "");
    if (s.isEmpty() || s.equals("-") || s.equals("+") || s.equals(".")) {
      return null;
    }
    try {
      return AmountNormalizer.normalize(s);
    } catch (Exception e) {
      return null;
    }
  }

  private static String compact(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    return value.isEmpty() ? null : value;
  }

  private static String emptyToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }
}
