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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 柳州银行对公账户「活期账户交易明细单」原生 PDF 解析器。
 *
 * <p>版式特征：
 * <pre>
 *   活期账户交易明细单
 *   账/卡号：60102500000000014816 户名：南宁市新源汽车销售服务有限公司 币种：人民币 明细类型：全部
 *   开户机构：柳州银行股份有限公司南宁高新科技支行 起止日期：20250701--20250921
 *   交易日期 交易描述 摘要 交易金额 账户余额 对手账号 对手户名 对手行名
 *   2025/09/21 单位人民币活期存款 ... 4.40 1,922.21 ...
 * </pre>
 *
 * <p>交易描述/摘要/对手户名/对手行名都会折行，必须按表头坐标还原单元格；
 * 金额单列且自带正负号（负=支出，正=收入），余额用于勾稽。
 */
public final class LzyhNativePdfParser {

  private static final Pattern ACCOUNT = Pattern.compile(
    "账\\s*[/／]\\s*卡号[：:]\\s*([0-9*Xx]{6,})");
  private static final Pattern HOLDER = Pattern.compile("户名[：:]\\s*([^\\s，,]+)");
  private static final Pattern CURRENCY = Pattern.compile(
    "币种[：:]\\s*(人民币|美元|欧元|港币|港元|日元|英镑|[A-Z]{3})");
  /** 起止日期：20250701--20250921（两段 8 位日期，中间 1~2 个横线） */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "起止日期[：:]\\s*(\\d{4})[-/]?(\\d{2})[-/]?(\\d{2})\\s*-{1,2}\\s*(\\d{4})[-/]?(\\d{2})[-/]?(\\d{2})");

  /** 表头文字 → 字段名 */
  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("交易日期", "transDate");
    COLUMNS.put("交易描述", "purpose");
    COLUMNS.put("摘要", "summary");
    COLUMNS.put("交易金额", "amount");
    COLUMNS.put("账户余额", "balance");
    COLUMNS.put("对手账号", "counterpartyAccount");
    COLUMNS.put("对手户名", "counterpartyName");
    COLUMNS.put("对手行名", "counterpartyBank");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of(
    "transDate", "amount", "balance", "summary");
  private static final Pattern ROW_DATE = Pattern.compile("\\d{4}[/-]\\d{2}[/-]\\d{2}");
  private static final DateTimeFormatter DATE_SLASH = DateTimeFormatter.ofPattern("yyyy/M/d");
  private static final DateTimeFormatter DATE_DASH = DateTimeFormatter.ofPattern("yyyy-M-d");

  private LzyhNativePdfParser() {}

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("柳州银行");
    header.setCurrency("人民币");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);

      int totalPages = doc.getNumberOfPages();
      String firstPage = null;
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

      int seq = 0;
      for (PdfColumnTableReader.Row row : PdfColumnTableReader.read(
        doc, COLUMNS, REQUIRED_COLUMNS, "transDate", ROW_DATE)) {
        TransactionDTO tx = buildTransaction(row, ++seq);
        if (tx != null) {
          transactions.add(tx);
        }
      }

      // 页脚没有收支合计，直接按明细汇总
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
    Matcher dm = ROW_DATE.matcher(text(row, "transDate"));
    if (!dm.find()) {
      return null;
    }
    LocalDate date = parseDate(dm.group());
    if (date == null) {
      return null;
    }

    String amountText = text(row, "amount");
    String sign = amountText.replaceAll("[^+\\-]", "");
    BigDecimal value = amount(amountText.replaceAll("[^\\d.,]", ""));
    if (value == null) {
      return null;
    }
    value = value.abs();
    // 两个负号表示冲正：资金回补、余额增加，业务方向仍为支出
    boolean reversal = sign.length() >= 2;
    BigDecimal amount;
    String direction;
    if (reversal) {
      amount = value;
      direction = "出";
    } else if (sign.contains("-")) {
      amount = value.negate();
      direction = "出";
    } else {
      amount = value;
      direction = "入";
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setSeqNo(seq);
    tx.setTransDate(date);
    tx.setAmount(amount);
    tx.setBalance(amount(text(row, "balance")));
    tx.setDirection(direction);
    tx.setAmountSignExplicit(true);
    tx.setCounterpartyAccount(account(text(row, "counterpartyAccount")));
    tx.setCounterpartyName(compact(text(row, "counterpartyName")));
    tx.setPurpose(compact(text(row, "purpose")));
    tx.setSummary(compact(text(row, "summary")));
    return tx;
  }

  private static LocalDate parseDate(String text) {
    String value = text.replace('/', '-');
    try {
      return LocalDate.parse(value, DATE_DASH);
    } catch (Exception ignored) {
      try {
        return LocalDate.parse(text, DATE_SLASH);
      } catch (Exception e) {
        return null;
      }
    }
  }

  private static String text(PdfColumnTableReader.Row row, String field) {
    String value = row.get(field);
    return value == null ? "" : value;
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

  /** 对方账号可能是普通账号，也可能是 CBS5_0005 这类系统账号 */
  private static String account(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("\\s+", "");
    return value.matches("[0-9A-Za-z_*]{4,}") ? value : null;
  }

  private static String compact(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("\\s+", "");
    return value.isEmpty() ? null : value;
  }
}
