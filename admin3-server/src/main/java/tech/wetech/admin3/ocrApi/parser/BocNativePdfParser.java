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
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国银行个人交易流水明细清单（借记卡）原生 PDF 解析器。
 *
 * <p>版式（表头列）：
 * <pre>
 *   记账日期 记账时间 币别 金额 余额 交易名称 渠道 网点名称 附言 对方账户名 对方卡号/账号 对方开户行
 * </pre>
 *
 * <p>金额列自带符号（支出为负），因此方向直接由符号判定；余额列用于勾稽。
 * 明细按「新→旧」输出，{@code StatementImportService} 的校验会自动识别倒序并反推。
 *
 * <p>页眉每页重复，页眉中的「借方发生数 / 贷方发生数」是<b>本页</b>合计，
 * 汇总时逐页累加，再用明细累计做对账。
 */
public final class BocNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile("客户姓名[：:]\\s*([^\\s]+)");
  private static final Pattern CARD_NO = Pattern.compile("借记卡号[：:]\\s*(\\d{10,25})");
  private static final Pattern ACCOUNT_NO = Pattern.compile("账号[：:]\\s*(\\d{10,25})");
  private static final Pattern DATE_RANGE = Pattern.compile(
    "交易区间[：:]\\s*(\\d{4}-\\d{2}-\\d{2})\\s*至\\s*(\\d{4}-\\d{2}-\\d{2})");
  private static final Pattern DEBIT_TOTAL = Pattern.compile("借方发生数[：:]\\s*([\\d,]+\\.\\d{2})");
  private static final Pattern CREDIT_TOTAL = Pattern.compile("贷方发生数[：:]\\s*([\\d,]+\\.\\d{2})");
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern TIME = Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}");

  /** 表头文字 → 字段名（必须与 PDF 中的表头文字完全一致） */
  private static final Map<String, String> LABELS = new LinkedHashMap<>();
  /** 行锚点字段与正则：记账日期列 */
  private static final Set<String> REQUIRED = Set.of("date", "time", "amount", "balance");

  static {
    LABELS.put("记账日期", "date");
    LABELS.put("记账时间", "time");
    LABELS.put("币别", "currency");
    LABELS.put("金额", "amount");
    LABELS.put("余额", "balance");
    LABELS.put("交易名称", "summary");
    LABELS.put("渠道", "channel");
    LABELS.put("网点名称", "branch");
    LABELS.put("附言", "postscript");
    LABELS.put("对方账户名", "counterpartyName");
    LABELS.put("对方卡号/账号", "counterpartyAccount");
    LABELS.put("对方开户行", "counterpartyBank");
  }

  private BocNativePdfParser() {
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();

    header.setBankName("中国银行");
    header.setCurrency("人民币");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      String text = extractText(doc);
      fillHeader(text, header);
      BigDecimal[] pageTotals = sumPageTotals(text);

      List<PdfColumnTableReader.Row> rows =
        PdfColumnTableReader.read(doc, LABELS, REQUIRED, "date", DATE);
      buildTransactions(rows, transactions);

      fillSummary(summary, transactions, pageTotals);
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
    dto.setSummary(summary);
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
      BigDecimal amount = parseAmount(row.get("amount"));
      BigDecimal balance = parseAmount(row.get("balance"));
      if (amount == null || balance == null) {
        continue;
      }

      String summaryText = clean(row.get("summary"));
      // 「冲正」行打印的是原交易金额与符号，实际资金方向相反（余额回流）。
      // 不翻转会导致收支合计与表头「借方/贷方发生数」相差该笔金额。
      if (summaryText != null && summaryText.contains("冲正")) {
        amount = amount.negate();
      }

      TransactionDTO tx = new TransactionDTO();
      tx.setSeqNo(++seq);
      tx.setTransDate(transDate);
      tx.setTransTime(parseTime(row.get("time")));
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
      tx.setSummary(summaryText);
      tx.setChannel(clean(row.get("channel")));
      tx.setPostscript(clean(row.get("postscript")));
      tx.setCounterpartyName(clean(row.get("counterpartyName")));
      tx.setCounterpartyAccount(cleanCounterpartyAccount(row.get("counterpartyAccount")));
      if (tx.getTransTime() != null) {
        try {
          tx.setTransDateTime(LocalDateTime.of(transDate, LocalTime.parse(tx.getTransTime())));
        } catch (Exception ignored) {
          // 时间格式异常时只保留日期
        }
      }
      out.add(tx);
    }
  }

  private static void fillSummary(StatementSummary summary, List<TransactionDTO> txs,
                                  BigDecimal[] pageTotals) {
    BigDecimal income = pageTotals[1];
    BigDecimal expense = pageTotals[0];
    int incomeCount = 0;
    int expenseCount = 0;
    BigDecimal detailIncome = BigDecimal.ZERO;
    BigDecimal detailExpense = BigDecimal.ZERO;
    for (TransactionDTO tx : txs) {
      BigDecimal a = tx.getAmount();
      if (a == null || a.signum() == 0) {
        continue;
      }
      if (a.signum() > 0) {
        incomeCount++;
        detailIncome = detailIncome.add(a);
      } else {
        expenseCount++;
        detailExpense = detailExpense.add(a.negate());
      }
    }
    // 表头合计优先；页眉缺失时用明细反算
    summary.setTotalIncome(income != null ? income : detailIncome);
    summary.setTotalExpense(expense != null ? expense : detailExpense);
    summary.setIncomeCount(incomeCount);
    summary.setExpenseCount(expenseCount);
  }

  /** 逐页累加「借方发生数（支出）/ 贷方发生数（收入）」，返回 [支出, 收入] */
  private static BigDecimal[] sumPageTotals(String text) {
    BigDecimal expense = null;
    BigDecimal income = null;
    if (text != null) {
      Matcher dm = DEBIT_TOTAL.matcher(text);
      while (dm.find()) {
        BigDecimal v = safeAmount(dm.group(1));
        if (v != null) {
          expense = expense == null ? v : expense.add(v);
        }
      }
      Matcher cm = CREDIT_TOTAL.matcher(text);
      while (cm.find()) {
        BigDecimal v = safeAmount(cm.group(1));
        if (v != null) {
          income = income == null ? v : income.add(v);
        }
      }
    }
    return new BigDecimal[]{expense, income};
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
    // 借记卡号更贴近用户认知，优先作为流水单账号；没有时退回「账号」
    m = CARD_NO.matcher(text);
    if (m.find()) {
      header.setAccountNo(m.group(1));
    } else {
      m = ACCOUNT_NO.matcher(text);
      if (m.find()) {
        header.setAccountNo(m.group(1));
      }
    }
    m = DATE_RANGE.matcher(text);
    if (m.find()) {
      header.setStartDate(parseDate(m.group(1)));
      header.setEndDate(parseDate(m.group(2)));
    }
  }

  // ==================== 字段解析 ====================

  private static LocalDate parseDate(String s) {
    if (s == null) {
      return null;
    }
    Matcher m = DATE.matcher(s);
    if (m.find()) {
      try {
        return LocalDate.parse(m.group());
      } catch (Exception ignored) {
        return null;
      }
    }
    return null;
  }

  private static String parseTime(String s) {
    if (s == null) {
      return null;
    }
    Matcher m = TIME.matcher(s);
    if (!m.find()) {
      return null;
    }
    String t = m.group();
    return t.length() == 7 ? "0" + t : t;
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

  private static BigDecimal safeAmount(String s) {
    return parseAmount(s);
  }

  /** 去掉占位符（如 ----------------），压缩空白 */
  private static String clean(String s) {
    if (s == null) {
      return null;
    }
    String v = s
      .replaceAll("-{2,}", " ")
      .replaceAll("(?i)END", " ")
      .replaceAll("[\\s\\u00A0\\u3000]+", " ")
      .trim();
    return v.isEmpty() ? null : v;
  }

  /** 对方账号列里有形如 "48429202      N" 的值，去掉内部空白 */
  private static String cleanCounterpartyAccount(String s) {
    String v = clean(s);
    if (v == null) {
      return null;
    }
    v = v.replaceAll("\\s+", "");
    return v.isEmpty() ? null : v;
  }
}
