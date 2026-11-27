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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 邮储银行「借记账户历史明细（电子版）」版式解析。
 *
 * <p>该版式没有序号列，首列是「交易时间」，日期与时间分两行打印；金额只有一个「交易金额」列，
 * 用正负号区分收支；表头文字居中而数据左对齐。旧版 {@link PsbcNativePdfParser} 按「序号 + 支出
 * 金额/收入金额」的版式取值，会把日期碎片当序号锚点，导致余额与发生额全部错位。
 */
public final class PsbcHistoryNativePdfParser {

  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern ANCHOR = Pattern.compile("\\d{4}-\\d{2}-\\d{2}.*");
  private static final Pattern TIME = Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}");
  private static final Pattern ACCOUNT = Pattern.compile("卡号/账号[：:]\\s*([0-9]{8,})");
  private static final Pattern HOLDER = Pattern.compile("户名[：:]\\s*([^\\s]+)");
  private static final Pattern PERIOD = Pattern.compile(
    "起止日期[：:]\\s*(\\d{4})年(\\d{1,2})月(\\d{1,2})日\\s*[-~至]\\s*(\\d{4})年(\\d{1,2})月(\\d{1,2})日");

  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  private static final java.util.Set<String> REQUIRED = java.util.Set.of("date", "amount", "balance");

  static {
    COLUMNS.put("交易时间", "date");
    COLUMNS.put("子账号", "subAccount");
    COLUMNS.put("储种", "depositType");
    COLUMNS.put("币种", "currency");
    COLUMNS.put("钞汇", "cashFlag");
    COLUMNS.put("交易金额", "amount");
    COLUMNS.put("交易余额", "balance");
    COLUMNS.put("对方户名", "cpName");
    COLUMNS.put("对方账号", "cpAccount");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("交易渠道", "channel");
    COLUMNS.put("外部系统流水", "extRef");
  }

  private PsbcHistoryNativePdfParser() {
  }

  public static boolean supports(File pdfFile) {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc);
      return text.contains("借记账户历史明细")
        && text.contains("子账号")
        && text.contains("交易金额")
        && text.contains("交易余额");
    } catch (Exception e) {
      return false;
    }
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    header.setBankName("中国邮政储蓄银行");
    header.setCurrency("人民币");
    List<TransactionDTO> transactions = new ArrayList<>();

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      String fullText = stripper.getText(doc);
      fillHeader(fullText, header);

      int seq = 0;
      for (PdfColumnTableReader.Row row : PdfColumnTableReader.read(
        doc, COLUMNS, REQUIRED, "date", ANCHOR, true)) {
        String dateText = row.get("date");
        String amountText = row.get("amount");
        String balanceText = row.get("balance");
        if (dateText == null || amountText == null) {
          continue;
        }
        Matcher dm = DATE.matcher(dateText);
        if (!dm.find()) {
          continue;
        }
        LocalDate date = LocalDate.parse(dm.group());
        String time = null;
        Matcher tm = TIME.matcher(dateText);
        if (tm.find()) {
          time = normalizeTime(tm.group());
        }

        BigDecimal amount = AmountNormalizer.normalize(amountText);
        if (amount == null) {
          continue;
        }
        BigDecimal balance = AmountNormalizer.normalize(balanceText);

        TransactionDTO tx = new TransactionDTO();
        tx.setSeqNo(++seq);
        tx.setTransDate(date);
        tx.setTransTime(time);
        if (time != null) {
          tx.setTransDateTime(LocalDateTime.of(date, LocalTime.parse(time)));
        }
        tx.setAmount(amount);
        tx.setBalance(balance);
        tx.setAmountSignExplicit(true);
        // 该版式只有一个金额列，正为收入、负为支出；0 元行（如现金开卡）保留但不计入收支
        tx.setDirection(amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : "—");
        tx.setCounterpartyAccount(clean(row.get("cpAccount")));
        tx.setCounterpartyName(clean(row.get("cpName")));
        tx.setSummary(clean(row.get("summary")));
        tx.setChannel(clean(row.get("channel")));
        tx.setRemark(clean(row.get("extRef")));
        transactions.add(tx);
      }
      dto.setRawOcrText(fullText);
    }

    dto.setHeader(header);
    dto.setSummary(fillSummary(transactions));
    dto.setTransactions(transactions);
    return dto;
  }

  private static void fillHeader(String text, StatementHeader header) {
    Matcher am = ACCOUNT.matcher(text);
    if (am.find()) {
      header.setAccountNo(am.group(1));
    }
    Matcher hm = HOLDER.matcher(text);
    if (hm.find()) {
      header.setAccountHolder(hm.group(1));
    }
    Matcher pm = PERIOD.matcher(text);
    if (pm.find()) {
      header.setStartDate(LocalDate.of(
        Integer.parseInt(pm.group(1)), Integer.parseInt(pm.group(2)), Integer.parseInt(pm.group(3))));
      header.setEndDate(LocalDate.of(
        Integer.parseInt(pm.group(4)), Integer.parseInt(pm.group(5)), Integer.parseInt(pm.group(6))));
    }
  }

  private static StatementSummary fillSummary(List<TransactionDTO> transactions) {
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int ic = 0;
    int ec = 0;
    for (TransactionDTO tx : transactions) {
      BigDecimal amount = tx.getAmount();
      if (amount == null || amount.signum() == 0) {
        continue;
      }
      if (amount.signum() > 0) {
        income = income.add(amount);
        ic++;
      } else {
        expense = expense.add(amount.negate());
        ec++;
      }
    }
    StatementSummary summary = new StatementSummary();
    summary.setTotalIncome(income);
    summary.setIncomeCount(ic);
    summary.setTotalExpense(expense);
    summary.setExpenseCount(ec);
    return summary;
  }

  private static String normalizeTime(String raw) {
    String[] parts = raw.split(":");
    return String.format("%02d:%s:%s",
      Integer.parseInt(parts[0]), parts.length > 1 ? parts[1] : "00", parts.length > 2 ? parts[2] : "00");
  }

  private static String clean(String value) {
    if (value == null) {
      return null;
    }
    String cleaned = value.replaceAll("[\\s\\u00A0\\u3000]+", "").trim();
    return cleaned.isEmpty() ? null : cleaned;
  }
}
