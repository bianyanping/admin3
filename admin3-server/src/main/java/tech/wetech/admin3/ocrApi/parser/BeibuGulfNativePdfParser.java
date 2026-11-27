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
 * 广西北部湾银行对账明细原生 PDF 解析器。
 *
 * <p>版式（表头列）：
 * <pre>
 *   交易时间 交易流水 支出金额 收入金额 账户余额 对方账户 对方户名 对方开户行 用途/摘要
 * </pre>
 *
 * <p>支出/收入分列打印，金额本身不带符号：支出列转成负值，收入列保持正值。
 * 明细按日期正序输出，余额列为「交易后余额」，由导入校验做勾稽。
 */
public final class BeibuGulfNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile("户名[：:]\\s*([^\\s]+)");
  private static final Pattern ACCOUNT_NO = Pattern.compile("账号[：:]\\s*(\\d{8,32})");
  private static final Pattern CURRENCY = Pattern.compile("币种[：:]\\s*([^\\s]+)");
  private static final Pattern DATE_RANGE = Pattern.compile(
    "查询时间段[：:]\\s*(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*至\\s*(\\d{4})年(\\d{1,2})月(\\d{1,2})日");
  private static final Pattern DATE = Pattern.compile("\\d{8}");

  private static final Map<String, String> LABELS = new LinkedHashMap<>();
  private static final Set<String> REQUIRED = Set.of("date", "expense", "income", "balance");

  static {
    LABELS.put("交易时间", "date");
    LABELS.put("交易流水", "serial");
    LABELS.put("支出金额", "expense");
    LABELS.put("收入金额", "income");
    LABELS.put("账户余额", "balance");
    LABELS.put("对方账户", "counterpartyAccount");
    LABELS.put("对方户名", "counterpartyName");
    LABELS.put("对方开户行", "counterpartyBank");
    LABELS.put("用途/摘要", "summary");
  }

  private BeibuGulfNativePdfParser() {
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    List<TransactionDTO> transactions = new ArrayList<>();

    header.setBankName("广西北部湾银行");
    header.setCurrency("人民币");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      String text = extractText(doc);
      fillHeader(text, header);

      List<PdfColumnTableReader.Row> rows =
        PdfColumnTableReader.read(doc, LABELS, REQUIRED, "date", DATE);
      buildTransactions(rows, transactions);

      if (header.getStartDate() == null && !transactions.isEmpty()) {
        LocalDate min = null;
        LocalDate max = null;
        for (TransactionDTO tx : transactions) {
          if (tx.getTransDate() == null) {
            continue;
          }
          min = min == null || tx.getTransDate().isBefore(min) ? tx.getTransDate() : min;
          max = max == null || tx.getTransDate().isAfter(max) ? tx.getTransDate() : max;
        }
        header.setStartDate(min);
        header.setEndDate(max);
      }
      dto.setRawOcrText(text);
    }

    dto.setHeader(header);
    dto.setSummary(fillSummary(transactions));
    dto.setTransactions(transactions);
    return dto;
  }

  private static String extractText(PDDocument doc) throws IOException {
    PDFTextStripper stripper = new PDFTextStripper();
    stripper.setSortByPosition(true);
    return stripper.getText(doc);
  }

  // ==================== 交易行 ====================

  private static void buildTransactions(List<PdfColumnTableReader.Row> rows,
                                        List<TransactionDTO> out) {
    int seq = 0;
    for (PdfColumnTableReader.Row row : rows) {
      LocalDate transDate = parseDate(row.get("date"));
      if (transDate == null) {
        continue;
      }
      BigDecimal expense = parseAmount(row.get("expense"));
      BigDecimal income = parseAmount(row.get("income"));
      BigDecimal balance = parseAmount(row.get("balance"));
      if (balance == null || (expense == null && income == null)) {
        continue;
      }
      // 支出/收入分列：支出转负值，收入保持正值
      BigDecimal amount = income != null ? income : expense.negate();

      TransactionDTO tx = new TransactionDTO();
      tx.setSeqNo(++seq);
      tx.setTransDate(transDate);
      tx.setAmount(amount);
      tx.setBalance(balance);
      tx.setAmountSignExplicit(true);
      if (amount.signum() > 0) {
        tx.setDirection("入");
      } else if (amount.signum() < 0) {
        tx.setDirection("出");
      } else {
        tx.setDirection("—");
      }
      tx.setSummary(clean(row.get("summary")));
      tx.setCounterpartyName(clean(row.get("counterpartyName")));
      tx.setCounterpartyAccount(cleanCounterpartyAccount(row.get("counterpartyAccount")));
      out.add(tx);
    }
  }

  private static StatementSummary fillSummary(List<TransactionDTO> txs) {
    StatementSummary summary = new StatementSummary();
    int incomeCount = 0;
    int expenseCount = 0;
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    for (TransactionDTO tx : txs) {
      BigDecimal a = tx.getAmount();
      if (a == null || a.signum() == 0) {
        continue;
      }
      if (a.signum() > 0) {
        incomeCount++;
        income = income.add(a);
      } else {
        expenseCount++;
        expense = expense.add(a.negate());
      }
    }
    summary.setTotalIncome(income);
    summary.setTotalExpense(expense);
    summary.setIncomeCount(incomeCount);
    summary.setExpenseCount(expenseCount);
    return summary;
  }

  // ==================== 页眉 ====================

  private static void fillHeader(String text, StatementHeader header) {
    if (text == null) {
      return;
    }
    Matcher m = HOLDER.matcher(text);
    if (m.find()) {
      header.setAccountHolder(m.group(1).trim());
    }
    m = ACCOUNT_NO.matcher(text);
    if (m.find()) {
      header.setAccountNo(m.group(1));
    }
    m = CURRENCY.matcher(text);
    if (m.find()) {
      header.setCurrency(m.group(1).trim());
    }
    m = DATE_RANGE.matcher(text);
    if (m.find()) {
      header.setStartDate(toDate(m.group(1), m.group(2), m.group(3)));
      header.setEndDate(toDate(m.group(4), m.group(5), m.group(6)));
    }
  }

  private static LocalDate toDate(String year, String month, String day) {
    try {
      return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
    } catch (Exception ignored) {
      return null;
    }
  }

  // ==================== 字段解析 ====================

  private static LocalDate parseDate(String s) {
    if (s == null) {
      return null;
    }
    Matcher m = DATE.matcher(s);
    if (!m.find()) {
      return null;
    }
    String v = m.group();
    return toDate(v.substring(0, 4), v.substring(4, 6), v.substring(6, 8));
  }

  private static BigDecimal parseAmount(String s) {
    if (s == null) {
      return null;
    }
    String t = s.replaceAll("[\\s,\\u00A0\\u3000]", "").replaceAll("[^0-9.\\-]", "");
    if (t.isEmpty() || t.equals("-") || t.equals(".")) {
      return null;
    }
    try {
      return new BigDecimal(t);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String clean(String s) {
    if (s == null) {
      return null;
    }
    String v = s
      .replaceAll("-{2,}", " ")
      .replaceAll("[\\s\\u00A0\\u3000]+", " ")
      .trim();
    return v.isEmpty() ? null : v;
  }

  private static String cleanCounterpartyAccount(String s) {
    String v = clean(s);
    if (v == null) {
      return null;
    }
    v = v.replaceAll("\\s+", "");
    return v.isEmpty() ? null : v;
  }
}
