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
 * 中国光大银行「对公账户对账单」原生 PDF（文本层）解析器。
 *
 * <p>版式（每页重复表头，共 11 列）：
 * <pre>
 *   中国光大银行对公账户对账单
 *   查询日期：2026-10-08 10:55:35  交易日期：20260901-20260930  借贷方向：全部
 *   账号：788901 8 8 00 0 6 8 6 7 1 6   账户名称：横州市长海茶厂   银行盖章
 *   借方发生额：15,380,987.98  贷方发生额：16,887,637.03
 *   借方笔数：57  贷方笔数：50
 *   序号 交易日期 时间 借/贷 交易金额 账户余额 对方账号 对方名称 凭证号 摘要 流水号
 *   1 20260930 170905 贷方 11,000.00 1,513,641.59 571925939 茗创中饮 网银跨行汇款 901a670
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>账号在 PDF 里是按位拆开、字间夹空格打印的，去空白后再入库；</li>
 *   <li>单金额列 + 「借/贷」方向列：贷方=收入（正），借方=支出（负）；
 *       失败冲正行仍标「借方」但金额为负数，按资金回流计为收入；</li>
 *   <li>对方账号/名称、摘要、流水号都会折行，且折行可能排在本行之前，
 *       统一按表头坐标归行、按列拼接；</li>
 *   <li>明细为倒序（最新在前），余额勾稽公式为「上一笔余额 − 上一笔金额 = 本笔余额」；</li>
 *   <li>表头的借方/贷方发生额与笔数是整个账期的合计，跨 8 页只出现一次，
 *       不能当作明细行；解析时用它做汇总口径，并跳过每页页码与末页「银行提示」页脚。</li>
 * </ul>
 */
public final class CebNativePdfParser {

  private static final Pattern ACCOUNT = Pattern.compile("账号[：:]\\s*([0-9*Xx\\-]{6,})");
  private static final Pattern HOLDER = Pattern.compile("账\\s*户\\s*名\\s*称\\s*[：:]\\s*(.*?)\\s*银行盖章");
  private static final Pattern DATE_RANGE = Pattern.compile(
    "交易日期[：:]\\s*(\\d{4})(\\d{2})(\\d{2})\\s*[-–—~至]\\s*(\\d{4})(\\d{2})(\\d{2})");
  private static final Pattern QUERY_TIME = Pattern.compile(
    "查询日期[：:]\\s*(\\d{4}-\\d{2}-\\d{2})\\s*(\\d{2}:\\d{2}:\\d{2})");
  /** 表头合计按净额口径：借方发生额已扣减失败冲正的负数借方 */
  private static final Pattern TOTAL_DEBIT = Pattern.compile(
    "借方发生额[：:]\\s*([\\d,]+\\.\\d{2})");
  private static final Pattern TOTAL_CREDIT = Pattern.compile(
    "贷方发生额[：:]\\s*([\\d,]+\\.\\d{2})");
  private static final Pattern DEBIT_COUNT = Pattern.compile("借方笔数[：:]\\s*(\\d+)");
  private static final Pattern CREDIT_COUNT = Pattern.compile("贷方笔数[：:]\\s*(\\d+)");

  /** 表头文字 → 字段名 */
  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("序号", "seq");
    COLUMNS.put("交易日期", "transDate");
    COLUMNS.put("时间", "transTime");
    COLUMNS.put("借/贷", "direction");
    COLUMNS.put("交易金额", "amount");
    COLUMNS.put("账户余额", "balance");
    COLUMNS.put("对方账号", "counterpartyAccount");
    COLUMNS.put("对方名称", "counterpartyName");
    COLUMNS.put("凭证号", "voucherNo");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("流水号", "serialNo");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of(
    "transDate", "direction", "amount", "balance");

  private static final Pattern ROW_DATE = Pattern.compile("\\d{8}");
  private static final Pattern ROW_TIME = Pattern.compile("\\d{6}");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
  private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HHmmss");

  /** 末页「银行提示」页脚会被归到最后一行，按标记截断 */
  private static final Pattern FOOTER_MARK = Pattern.compile(
    "银行提示.*|本明细清单.*|以网点对账单为准.*|客服电话.*");

  private CebNativePdfParser() {}

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("中国光大银行");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      String firstPage = null;
      for (int p = 1; p <= doc.getNumberOfPages(); p++) {
        stripper.setStartPage(p);
        stripper.setEndPage(p);
        String pageText = stripper.getText(doc);
        raw.append(pageText).append('\n');
        if (p == 1) {
          firstPage = pageText;
        }
      }
      if (firstPage != null) {
        fillHeader(firstPage, header, summary);
      }
      if (header.getCurrency() == null) {
        header.setCurrency("人民币");
      }

      int seq = 0;
      for (PdfColumnTableReader.Row row : PdfColumnTableReader.readByRowGap(
        doc, COLUMNS, REQUIRED_COLUMNS, "transDate", ROW_DATE)) {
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

  private static void fillHeader(String pageText, StatementHeader header, StatementSummary summary) {
    if (pageText == null) {
      return;
    }
    // PDF 里账号按位拆开、户名逐字加空格，先去空白再匹配，避免账号只截到第一段
    String compact = pageText.replaceAll("[\\s\\u00A0\\u3000]+", "");
    Matcher m = ACCOUNT.matcher(compact);
    if (m.find()) {
      header.setAccountNo(m.group(1).replaceAll("[^0-9*Xx]", ""));
    }
    m = HOLDER.matcher(compact);
    if (m.find()) {
      header.setAccountHolder(m.group(1).trim());
    }
    m = DATE_RANGE.matcher(compact);
    if (m.find()) {
      header.setStartDate(LocalDate.of(Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))));
      header.setEndDate(LocalDate.of(Integer.parseInt(m.group(4)),
        Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6))));
    }
    m = QUERY_TIME.matcher(compact);
    if (m.find()) {
      summary.setApplyTime(m.group(1) + " " + m.group(2));
    }
    // 表头借贷合计是整期净额（失败冲正以负数借方计入），优先采用，避免明细逐笔累计
    // 把冲正行按资金回流重分类后与银行口径产生差额
    m = TOTAL_DEBIT.matcher(compact);
    if (m.find()) {
      summary.setTotalExpense(AmountNormalizer.normalize(m.group(1)));
    }
    m = TOTAL_CREDIT.matcher(compact);
    if (m.find()) {
      summary.setTotalIncome(AmountNormalizer.normalize(m.group(1)));
    }
    m = DEBIT_COUNT.matcher(compact);
    if (m.find()) {
      summary.setExpenseCount(Integer.parseInt(m.group(1)));
    }
    m = CREDIT_COUNT.matcher(compact);
    if (m.find()) {
      summary.setIncomeCount(Integer.parseInt(m.group(1)));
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

  /**
   * 表头未提供借贷合计时，按明细累计兜底。
   *
   * <p>表头合计与明细累计在存在失败冲正时会有一个相等且方向相反的差额：银行按净额统计，
   * 明细按资金回流重分类，导入校验已把这种差额识别为正常冲正，不告警。
   */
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
    if (summary.getTotalIncome() == null) {
      summary.setTotalIncome(income);
    }
    if (summary.getIncomeCount() == null) {
      summary.setIncomeCount(incomeCount);
    }
    if (summary.getTotalExpense() == null) {
      summary.setTotalExpense(expense);
    }
    if (summary.getExpenseCount() == null) {
      summary.setExpenseCount(expenseCount);
    }
  }

  private static TransactionDTO buildTransaction(PdfColumnTableReader.Row row, int seq) {
    String dateText = compact(text(row, "transDate"));
    Matcher dm = ROW_DATE.matcher(dateText);
    if (!dm.matches()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.parse(dateText, DATE_FORMAT);
    } catch (Exception e) {
      return null;
    }

    BigDecimal amount = money(text(row, "amount"));
    BigDecimal balance = money(text(row, "balance"));
    if (amount == null && balance == null) {
      return null;
    }
    if (amount == null) {
      amount = BigDecimal.ZERO;
    }

    String rawDirection = compact(text(row, "direction"));
    boolean credit = rawDirection != null && rawDirection.contains("贷");
    boolean debit = rawDirection != null && rawDirection.contains("借");
    // 交易金额带符号：借方正常为正数，交易失败冲正时银行仍标「借方」但金额为负数
    // （如 -22,000.00 表示退回），此时应保留金额自身的符号，不能取绝对值后再按借贷方向定号。
    BigDecimal signedAmount = credit
      ? amount
      : debit ? amount.negate() : amount;
    String direction = signedAmount.signum() > 0 ? "入"
      : signedAmount.signum() < 0 ? "出" : null;

    TransactionDTO tx = new TransactionDTO();
    tx.setSeqNo(seq);
    tx.setTransDate(date);
    String timeText = compact(text(row, "transTime"));
    if (timeText != null && ROW_TIME.matcher(timeText).matches()) {
      try {
        LocalTime time = LocalTime.parse(timeText, TIME_FORMAT);
        tx.setTransTime(time.format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        tx.setTransDateTime(LocalDateTime.of(date, time));
      } catch (Exception ignored) {
        tx.setTransDateTime(date.atStartOfDay());
      }
    } else {
      tx.setTransDateTime(date.atStartOfDay());
    }
    tx.setAmount(signedAmount);
    tx.setBalance(balance);
    tx.setDirection(direction);
    tx.setRawDirection(credit ? "贷" : debit ? "借" : null);
    tx.setAmountSignExplicit(true);
    tx.setSummary(compact(text(row, "summary")));
    tx.setCounterpartyAccount(compact(text(row, "counterpartyAccount")));
    tx.setCounterpartyName(compact(text(row, "counterpartyName")));

    StringBuilder remark = new StringBuilder();
    appendRemark(remark, "凭证号", compact(text(row, "voucherNo")));
    appendRemark(remark, "流水号", compact(text(row, "serialNo")));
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
    Matcher footer = FOOTER_MARK.matcher(value);
    if (footer.find()) {
      value = value.substring(0, footer.start());
    }
    return value.replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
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
}
