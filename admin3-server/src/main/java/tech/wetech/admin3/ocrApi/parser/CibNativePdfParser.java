package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.ocrApi.layout.PdfColumnTableReader;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 兴业银行对公「月度对账单」原生 PDF 解析器。
 *
 * <p>版式（pdfbox 文本层实际抽到的样子）：
 * <pre>
 *   兴业银行
 *   月度对账单
 *   打印日期:2026-08-22  账单月份:2025.10.1-2025.10.31
 *   活期账号:552010100100963950  币种:人民币
 *   户名:南宁市新源汽车销售服务有限公司  开户行:兴业银行南宁分行营业部
 *   期末账户余额:3,731.16
 *   交易日期 摘要 凭证代号 支出 收入 收支方向 余额 对方账号 对方户名
 *   2025-10-10 跨行代付 0.00 0.03 收入 2,126.10 991290000023 银联商务支付股份有限公司
 *   精灵信使服
 *   2025-10-17 10.00 0.00 支出 2,116.14 552010191696000141 精灵信使服务收入
 *   务费
 *   本月总笔数:9 / 本月总收入金额:… / 本月总支出金额:… / 重要提示:…
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>支出、收入分两列且都印正数（另一列为 0.00），方向以「收支方向」列为准；</li>
 *   <li>余额、对方账号是右对齐，收支方向是居中，不能按左边界分列，需按表头中心划分列区间；</li>
 *   <li>摘要、对方户名会折行（折行行可能排在本行之前），按行锚点 Y 区间归行后拼接；</li>
 *   <li>明细区混有 0pt 的隐藏串 {@code elect_sign}，需剔除，否则会粘进余额单元格；</li>
 *   <li>页脚「本月总笔数/总收入/总支出」「重要提示」及每页页眉不进明细。</li>
 * </ul>
 */
public final class CibNativePdfParser {

  private static final Pattern ACCOUNT = Pattern.compile(
    "(?:活期)?账[号户][：:]\\s*([0-9*Xx\\-]{6,})");
  private static final Pattern HOLDER = Pattern.compile("户\\s*名[：:]\\s*([^\\s，,]+)");
  private static final Pattern CURRENCY = Pattern.compile(
    "币\\s*种[：:]\\s*(人民币|美元|欧元|港币|港元|日元|英镑|[A-Z]{3})");
  /** 账单月份：2025.10.1-2025.10.31 */
  private static final Pattern MONTH_RANGE = Pattern.compile(
    "账单月份[：:]\\s*(\\d{4})[.\\-/年](\\d{1,2})[.\\-/月](\\d{1,2})\\s*[-~至]\\s*"
      + "(\\d{4})[.\\-/年](\\d{1,2})[.\\-/月](\\d{1,2})");

  /** 表头文字 → 字段名 */
  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("交易日期", "transDate");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("凭证代号", "voucher");
    COLUMNS.put("支出", "expense");
    COLUMNS.put("收入", "income");
    COLUMNS.put("收支方向", "direction");
    COLUMNS.put("余额", "balance");
    COLUMNS.put("对方账号", "counterpartyAccount");
    COLUMNS.put("对方户名", "counterpartyName");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of(
    "transDate", "expense", "income", "balance");
  private static final Pattern ROW_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  /** 银行在明细区叠加的隐形校验串，字号为 0，坐标归属会落进余额列 */
  private static final Pattern HIDDEN_MARK = Pattern.compile("(?i)elect[_\\s]?sign");

  private CibNativePdfParser() {}

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("兴业银行");
    header.setCurrency("人民币");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      for (int p = 1; p <= doc.getNumberOfPages(); p++) {
        stripper.setStartPage(p);
        stripper.setEndPage(p);
        String pageText = stripper.getText(doc);
        raw.append(pageText).append('\n');
        if (p == 1) {
          fillHeader(pageText, header);
        }
      }

      int seq = 0;
      for (PdfColumnTableReader.Row row : PdfColumnTableReader.read(
        doc, COLUMNS, REQUIRED_COLUMNS, "transDate", ROW_DATE, false, 9f)) {
        TransactionDTO tx = buildTransaction(row, ++seq);
        if (tx != null) {
          transactions.add(tx);
        }
      }
    }

    fillSummary(transactions, summary);
    if (header.getStartDate() == null || header.getEndDate() == null) {
      fillDateRange(header, transactions);
    }

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  private static void fillHeader(String pageText, StatementHeader header) {
    if (pageText == null) {
      return;
    }
    for (String line : pageText.split("\\r?\\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (header.getAccountNo() == null) {
        Matcher m = ACCOUNT.matcher(trimmed);
        if (m.find()) {
          header.setAccountNo(m.group(1).replaceAll("[^0-9*Xx]", ""));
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
      Matcher dm = MONTH_RANGE.matcher(trimmed);
      if (dm.find()) {
        header.setStartDate(LocalDate.of(Integer.parseInt(dm.group(1)),
          Integer.parseInt(dm.group(2)), Integer.parseInt(dm.group(3))));
        header.setEndDate(LocalDate.of(Integer.parseInt(dm.group(4)),
          Integer.parseInt(dm.group(5)), Integer.parseInt(dm.group(6))));
      }
    }
  }

  private static void fillDateRange(StatementHeader header, List<TransactionDTO> transactions) {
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

  private static void fillSummary(List<TransactionDTO> transactions, StatementSummary summary) {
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
  }

  private static TransactionDTO buildTransaction(PdfColumnTableReader.Row row, int seq) {
    Matcher dm = ROW_DATE.matcher(text(row, "transDate"));
    if (!dm.find()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.parse(dm.group());
    } catch (Exception e) {
      return null;
    }

    BigDecimal income = money(text(row, "income"));
    BigDecimal expense = money(text(row, "expense"));
    BigDecimal amount;
    if (income != null && income.signum() > 0) {
      amount = income;
    } else if (expense != null && expense.signum() > 0) {
      amount = expense.negate();
    } else if (income != null || expense != null) {
      amount = BigDecimal.ZERO;
    } else {
      return null;
    }

    String rawDirection = compact(text(row, "direction"));
    String direction;
    if (rawDirection != null && rawDirection.contains("收")) {
      direction = "入";
    } else if (rawDirection != null && rawDirection.contains("支")) {
      direction = "出";
    } else {
      direction = amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setSeqNo(seq);
    tx.setTransDate(date);
    tx.setTransDateTime(date.atStartOfDay());
    tx.setAmount(amount);
    tx.setBalance(money(text(row, "balance")));
    tx.setDirection(direction);
    tx.setRawDirection(rawDirection);
    tx.setAmountSignExplicit(true);
    tx.setSummary(compact(text(row, "summary")));
    tx.setCounterpartyAccount(account(text(row, "counterpartyAccount")));
    tx.setCounterpartyName(compact(text(row, "counterpartyName")));
    String voucher = compact(text(row, "voucher"));
    if (voucher != null && !"0.00".equals(voucher)) {
      tx.setRemark("凭证代号:" + voucher);
    }
    return tx;
  }

  private static String text(PdfColumnTableReader.Row row, String field) {
    String value = row.get(field);
    if (value == null) {
      return "";
    }
    return HIDDEN_MARK.matcher(value).replaceAll("");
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
      return new BigDecimal(m.group().replace(",", ""));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String account(String text) {
    if (text == null) {
      return null;
    }
    String value = HIDDEN_MARK.matcher(text).replaceAll("")
      .replaceAll("[\\s\\u00A0\\u3000]+", "");
    return value.matches("[0-9A-Za-z*_]{4,}") ? value : null;
  }

  private static String compact(String text) {
    if (text == null) {
      return null;
    }
    String value = HIDDEN_MARK.matcher(text).replaceAll("")
      .replaceAll("[\\s\\u00A0\\u3000]+", "");
    if (value.isEmpty() || "--".equals(value) || "-".equals(value)) {
      return null;
    }
    return value;
  }
}
