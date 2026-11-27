package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国银行对公「账户交易明细/对账单」原生 PDF 解析器（等宽字符 + 竖线分隔的表格）。
 *
 * <p>版式（pdfbox 文本层实际抽到的样子）：
 * <pre>
 *   账号 617189494041 账户名称 南宁市新源汽车销售服务有限公司 开户行 中国银行广西壮族自治区分行营业部 起始日期20250901 第 1 页/共 2 页
 *   币种 人民币(CNY) 账户类型 单位人民币活期一般账户存款 承前页余额 29,763.98 截止日期 20250930 出账周期 月
 *   |序号|记账日|起息日|交易类型|凭证|凭证号码/业务编号/用途/摘要|借方发生额|贷方发生额|余额|机构/柜员/流水|备注|
 *   | 1  |250908|250908|小额普通|    |BEPS905290000008 2025090996365663/来源悦野圈|  | 3,000.00| 32,763.98|14550/9880809/188122925|银联商务支付股份有限公司/ |
 *   |    |      |      |        |    |APP+250906025753                             |  |          |          |                       |中国银联股份有限公司      |
 *      借方合计 74,992.33  贷方合计 48,668.46  本页余额 3,440.11  本对账期末余额 12,440.11
 * </pre>
 *
 * <p>与个人版式（{@link BocNativePdfParser}）差异很大：这里是 11 列等宽表、日期为 yydMMdd、
 * 借贷分两列、对手信息在「备注」列且会折行到下一物理行（该行其余列为空），因此按行文本切分、
 * 续行并入上一笔，而不是按列坐标还原。
 *
 * <p>页脚「借方合计/贷方合计/本页余额/本对账期末余额」与免责声明、每页重复表头均不进明细；
 * 汇总优先取各页「借方合计/贷方合计」累加，缺失时用明细反算。
 */
public final class BocCorporateNativePdfParser {

  private static final Pattern ACCOUNT = Pattern.compile("账\\s*号\\s*([0-9]{6,})");
  private static final Pattern HOLDER = Pattern.compile("账户名称\\s*([^\\s]+)");
  private static final Pattern CURRENCY = Pattern.compile("币种\\s*([^\\s(]+)");
  private static final Pattern START_DATE = Pattern.compile("起始日期\\s*(\\d{8})");
  private static final Pattern END_DATE = Pattern.compile("截止日期\\s*(\\d{8})");
  private static final Pattern PAGE_TOTAL = Pattern.compile(
    "借方合计\\s*([\\d,]+\\.\\d{2})\\s*贷方合计\\s*([\\d,]+\\.\\d{2})");
  private static final Pattern SHORT_DATE = Pattern.compile("^(\\d{2})(\\d{2})(\\d{2})$");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  private static final Pattern APP_REF = Pattern.compile("(?i)APP\\+?\\d*");
  private static final Pattern CODE_TOKEN = Pattern.compile("[0-9A-Za-z_\\-]{6,}");

  private BocCorporateNativePdfParser() {}

  /** 是否为本版式：等宽表头含「账户名称」且借贷分列 */
  public static boolean supports(File pdfFile) throws IOException {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc).replaceAll("\\s+", "");
      return text.contains("账户名称") && text.contains("借方发生额") && text.contains("贷方发生额");
    }
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("中国银行");
    header.setCurrency("人民币");

    BigDecimal[] totals = {null, null};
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
        accumulateTotals(pageText, totals);
        parsePageRows(pageText, header.getStartDate(), transactions);
      }
    }

    int seq = 0;
    BigDecimal detailIncome = BigDecimal.ZERO;
    BigDecimal detailExpense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    for (TransactionDTO tx : transactions) {
      tx.setSeqNo(++seq);
      BigDecimal amount = tx.getAmount();
      if (amount == null || amount.signum() == 0) {
        continue;
      }
      if (amount.signum() > 0) {
        detailIncome = detailIncome.add(amount);
        incomeCount++;
      } else {
        detailExpense = detailExpense.add(amount.negate());
        expenseCount++;
      }
    }
    summary.setTotalIncome(totals[0] != null ? totals[0] : detailIncome);
    summary.setTotalExpense(totals[1] != null ? totals[1] : detailExpense);
    summary.setIncomeCount(incomeCount);
    summary.setExpenseCount(expenseCount);

    fillDateRange(header, transactions);
    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  // ==================== 表头与页脚合计 ====================

  private static void fillHeader(String pageText, StatementHeader header) {
    if (pageText == null) {
      return;
    }
    Matcher m = HOLDER.matcher(pageText);
    if (m.find()) {
      header.setAccountHolder(m.group(1));
    }
    m = ACCOUNT.matcher(pageText);
    if (m.find()) {
      header.setAccountNo(m.group(1));
    }
    m = CURRENCY.matcher(pageText);
    if (m.find()) {
      header.setCurrency(m.group(1));
    }
    m = START_DATE.matcher(pageText);
    if (m.find()) {
      header.setStartDate(parseCompactDate(m.group(1), null));
    }
    m = END_DATE.matcher(pageText);
    if (m.find()) {
      header.setEndDate(parseCompactDate(m.group(1), null));
    }
  }

  /** totals[0]=贷方（收入）累加，totals[1]=借方（支出）累加 */
  private static void accumulateTotals(String pageText, BigDecimal[] totals) {
    if (pageText == null) {
      return;
    }
    Matcher m = PAGE_TOTAL.matcher(pageText);
    while (m.find()) {
      BigDecimal debit = parseAmount(m.group(1));
      BigDecimal credit = parseAmount(m.group(2));
      if (credit != null) {
        totals[0] = totals[0] == null ? credit : totals[0].add(credit);
      }
      if (debit != null) {
        totals[1] = totals[1] == null ? debit : totals[1].add(debit);
      }
    }
  }

  // ==================== 明细行 ====================

  private static void parsePageRows(String pageText, LocalDate rangeStart,
                                    List<TransactionDTO> out) {
    if (pageText == null) {
      return;
    }
    Pending pending = null;
    for (String line : pageText.split("\\r?\\n")) {
      String trimmed = line.trim();
      if (!trimmed.startsWith("|")) {
        continue;
      }
      if (trimmed.contains("序号") || trimmed.contains("No.")) {
        continue;
      }
      String[] parts = trimmed.split("\\|", -1);
      if (parts.length < 12) {
        continue;
      }
      String seq = parts[1].trim();
      String details = parts[6].trim();
      String notes = parts[11].trim();
      if (seq.isEmpty()) {
        // 续行：只补「凭证号码/业务编号/用途/摘要」与「备注」
        if (pending != null) {
          pending.details += details;
          pending.notes += notes;
        }
        continue;
      }
      if (pending != null) {
        TransactionDTO tx = pending.toTransaction(rangeStart);
        if (tx != null) {
          out.add(tx);
        }
      }
      pending = new Pending(parts[2].trim(), parts[4].trim(), details, parts[7].trim(),
        parts[8].trim(), parts[9].trim(), notes);
    }
    if (pending != null) {
      TransactionDTO tx = pending.toTransaction(rangeStart);
      if (tx != null) {
        out.add(tx);
      }
    }
  }

  private static final class Pending {
    final String date;
    final String type;
    final String debit;
    final String credit;
    final String balance;
    String details;
    String notes;

    Pending(String date, String type, String details, String debit, String credit,
            String balance, String notes) {
      this.date = date;
      this.type = type;
      this.details = details;
      this.debit = debit;
      this.credit = credit;
      this.balance = balance;
      this.notes = notes;
    }

    TransactionDTO toTransaction(LocalDate rangeStart) {
      LocalDate transDate = parseCompactDate(date, rangeStart);
      if (transDate == null) {
        return null;
      }
      BigDecimal debitAmount = parseAmount(debit);
      BigDecimal creditAmount = parseAmount(credit);
      BigDecimal balanceAmount = parseAmount(balance);
      BigDecimal amount;
      if (creditAmount != null && creditAmount.signum() > 0) {
        amount = creditAmount;
      } else if (debitAmount != null && debitAmount.signum() > 0) {
        amount = debitAmount.negate();
      } else if (debitAmount != null || creditAmount != null) {
        amount = BigDecimal.ZERO;
      } else {
        return null;
      }

      TransactionDTO tx = new TransactionDTO();
      tx.setTransDate(transDate);
      tx.setTransDateTime(transDate.atStartOfDay());
      tx.setAmount(amount);
      tx.setBalance(balanceAmount);
      tx.setAmountSignExplicit(true);
      tx.setDirection(amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : null);
      tx.setSummary(emptyToNull(type));
      tx.setPostscript(purposeOf(details));
      tx.setCounterpartyName(counterpartyOf(notes));
      String remark = compact(details);
      if (remark != null) {
        tx.setRemark(remark);
      }
      return tx;
    }
  }

  /** 备注列可能用「/」分隔多个对手（如 银联商务/中国银联），保留原样仅去空白 */
  private static String counterpartyOf(String notes) {
    String value = compact(notes);
    if (value == null) {
      return null;
    }
    value = value.replaceAll("/+$", "");
    return value.isEmpty() ? null : value;
  }

  /** 从「凭证号码/业务编号/用途/摘要」里挑出中文用途，如 来源悦野圈、往来款 */
  private static String purposeOf(String details) {
    String value = compact(details);
    if (value == null) {
      return null;
    }
    List<String> kept = new ArrayList<>();
    for (String segment : value.split("/")) {
      String s = APP_REF.matcher(segment).replaceAll("").trim();
      if (s.isEmpty()) {
        continue;
      }
      if (CODE_TOKEN.matcher(s).matches() || s.contains("BEPS")) {
        continue;
      }
      if (!kept.contains(s)) {
        kept.add(s);
      }
    }
    return kept.isEmpty() ? null : String.join("/", kept);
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

  // ==================== 字段解析 ====================

  /** 支持 yyyyMMdd 与 yydMMdd；后者用账期起始年补全年份，跨年时 +1 */
  private static LocalDate parseCompactDate(String text, LocalDate rangeStart) {
    if (text == null) {
      return null;
    }
    String value = text.trim();
    try {
      if (value.matches("\\d{8}")) {
        return LocalDate.of(Integer.parseInt(value.substring(0, 4)),
          Integer.parseInt(value.substring(4, 6)), Integer.parseInt(value.substring(6, 8)));
      }
      Matcher m = SHORT_DATE.matcher(value);
      if (m.matches() && rangeStart != null) {
        LocalDate date = LocalDate.of(rangeStart.getYear(),
          Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
        if (date.isBefore(rangeStart.minusMonths(6))) {
          date = date.plusYears(1);
        }
        return date;
      }
    } catch (Exception ignored) {
      // 非法日期视为无日期
    }
    return null;
  }

  private static BigDecimal parseAmount(String text) {
    if (text == null) {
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

  private static String compact(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    return value.isEmpty() ? null : value;
  }

  private static String emptyToNull(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    return value.isEmpty() || "-".equals(value) ? null : value;
  }
}
