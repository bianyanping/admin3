package tech.wetech.admin3.ocrApi.parser;

import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 支付宝「交易记录明细查询」CSV 解析器。
 *
 * <p>文件结构：前 4 行说明头（标题、账号、起止日期、分隔线），第 5 行表头，之后是明细，
 * 末尾还有分隔线与汇总。字段以逗号分隔、值前后带大量空格与制表符，因此解析前统一 trim。
 * 编码常见为 GBK，也兼容 UTF-8（含 BOM）。
 *
 * <p>「收/支」列可能为「不计收支」（余额宝攒入、借呗还款、基金买入等），这类记录保留明细，
 * 但方向置为「其他」且不计入收支合计，与系统对「其他」的既有口径一致。
 */
public final class AlipayCsvStatementParser {

  private static final DateTimeFormatter DATE_TIME =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final Pattern ACCOUNT = Pattern.compile("账号\\s*[：:]\\s*\\[?([^\\]\\s]+)]?");
  private static final Pattern HOLDER = Pattern.compile("(?:用户|姓名|户名)\\s*[：:]\\s*([^\\s,，]+)");
  private static final Pattern START_DATE =
    Pattern.compile("起始日期\\s*[：:]\\s*\\[?\\s*(\\d{4}-\\d{2}-\\d{2})");
  private static final Pattern END_DATE =
    Pattern.compile("终止日期\\s*[：:]\\s*\\[?\\s*(\\d{4}-\\d{2}-\\d{2})");

  private static final String DIRECTION_EXPENSE = "支出";
  private static final String DIRECTION_INCOME = "收入";
  private static final String DIRECTION_NEUTRAL = "不计收支";

  private AlipayCsvStatementParser() {
  }

  /**
   * 解析支付宝 CSV。
   *
   * @throws IllegalArgumentException 不是支付宝交易明细（找不到表头）
   */
  public static BankStatementDTO parse(byte[] bytes, String fileName) {
    String text = decode(bytes);
    String[] lines = text.split("\r?\n", -1);

    int headerIndex = -1;
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      if (line.contains("交易号") && line.contains("金额") && line.contains("收/支")) {
        headerIndex = i;
        break;
      }
    }
    if (headerIndex < 0) {
      throw new IllegalArgumentException(
        "未能识别支付宝账单表头（需包含「交易号 / 金额 / 收/支」列），文件：" + fileName);
    }

    StatementHeader header = parseHeader(lines, headerIndex);
    List<TransactionDTO> transactions = new ArrayList<>();
    StatementSummary summary = new StatementSummary();
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    int seq = 0;

    for (int i = headerIndex + 1; i < lines.length; i++) {
      String line = lines[i];
      String trimmed = trim(line);
      if (trimmed.isEmpty()) {
        continue;
      }
      // 明细结束：分隔线或尾部汇总（共 N 笔记录 / 已收入 / 已支出 / 导出时间）
      if (trimmed.startsWith("---") || trimmed.startsWith("共") && trimmed.contains("笔记录")
        || trimmed.startsWith("已收入") || trimmed.startsWith("已支出")
        || trimmed.startsWith("导出时间") || trimmed.contains("交易记录明细列表")) {
        break;
      }
      TransactionDTO tx = parseRow(line, ++seq);
      if (tx == null) {
        continue;
      }
      transactions.add(tx);
      if ("入".equals(tx.getDirection())) {
        income = income.add(tx.getAmount().abs());
        incomeCount++;
      } else if ("出".equals(tx.getDirection())) {
        expense = expense.add(tx.getAmount().abs());
        expenseCount++;
      }
    }

    if (transactions.isEmpty()) {
      throw new IllegalArgumentException("支付宝账单中没有解析到交易明细，文件：" + fileName);
    }
    summary.setTotalIncome(income);
    summary.setIncomeCount(incomeCount);
    summary.setTotalExpense(expense);
    summary.setExpenseCount(expenseCount);

    BankStatementDTO dto = new BankStatementDTO();
    dto.setHeader(header);
    dto.setTransactions(transactions);
    dto.setSummary(summary);
    return dto;
  }

  private static StatementHeader parseHeader(String[] lines, int headerIndex) {
    StatementHeader header = new StatementHeader();
    header.setBankName("支付宝");
    // 账号在第 2 行：账号:[605249166@qq.com]；户名在文件尾部「用户:xxx」
    for (int i = 0; i < Math.min(headerIndex, 8); i++) {
      Matcher account = ACCOUNT.matcher(lines[i]);
      if (account.find()) {
        header.setAccountNo(account.group(1));
      }
      Matcher start = START_DATE.matcher(lines[i]);
      if (start.find()) {
        header.setStartDate(LocalDate.parse(start.group(1)));
      }
      Matcher end = END_DATE.matcher(lines[i]);
      if (end.find()) {
        header.setEndDate(LocalDate.parse(end.group(1)));
      }
    }
    for (int i = lines.length - 1; i >= Math.max(0, lines.length - 12); i--) {
      Matcher holder = HOLDER.matcher(lines[i]);
      if (holder.find()) {
        header.setAccountHolder(holder.group(1));
        break;
      }
    }
    if (header.getAccountHolder() == null || header.getAccountHolder().isBlank()) {
      // 兜底：支付宝账单没有户名时至少保证可入库，账号本身可唯一标识账单
      header.setAccountHolder(header.getAccountNo());
    }
    return header;
  }

  /**
   * 解析一行明细；不是明细行（表头/汇总/空列）返回 null。
   *
   * <p>从右往左定位「收/支」列：商品名称偶尔包含逗号，用方向列位置反推金额列更稳。
   */
  private static TransactionDTO parseRow(String line, int seq) {
    String[] raw = line.split(",", -1);
    String[] fields = new String[raw.length];
    for (int i = 0; i < raw.length; i++) {
      fields[i] = trim(raw[i]);
    }
    int directionIndex = -1;
    for (int i = fields.length - 1; i >= 0; i--) {
      if (DIRECTION_EXPENSE.equals(fields[i]) || DIRECTION_INCOME.equals(fields[i])
        || DIRECTION_NEUTRAL.equals(fields[i])) {
        directionIndex = i;
        break;
      }
    }
    if (directionIndex < 1) {
      return null;
    }
    BigDecimal amount = parseAmount(fields[directionIndex - 1]);
    if (amount == null) {
      return null;
    }
    // 支付宝的「已收入/已支出」合计按「金额 - 成功退款」净额统计，明细需同口径
    BigDecimal refund = parseAmount(field(fields, directionIndex + 3));
    BigDecimal net = refund == null ? amount : amount.subtract(refund);
    if (net.signum() < 0) {
      net = BigDecimal.ZERO;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setSeqNo(seq);
    tx.setCounterpartyName(field(fields, 7));
    tx.setSummary(field(fields, 8));
    tx.setPurpose(field(fields, 5));
    tx.setChannel(field(fields, 6));
    String direction = fields[directionIndex];
    if (DIRECTION_EXPENSE.equals(direction)) {
      tx.setDirection("出");
      tx.setAmount(net.abs().negate());
    } else if (DIRECTION_INCOME.equals(direction)) {
      tx.setDirection("入");
      tx.setAmount(net.abs());
    } else {
      // 不计收支：保留明细但不参与收支合计
      tx.setDirection("其他");
      tx.setAmount(net.abs());
    }
    tx.setRawDirection(direction);
    tx.setAmountSignExplicit(true);
    tx.setPostscript(field(fields, fields.length - 2));
    tx.setRemark(field(fields, directionIndex + 4));

    LocalDateTime dateTime = parseDateTime(field(fields, 2));
    if (dateTime == null) {
      dateTime = parseDateTime(field(fields, 3));
    }
    if (dateTime != null) {
      tx.setTransDate(dateTime.toLocalDate());
      tx.setTransTime(dateTime.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
      tx.setTransDateTime(dateTime);
    }
    return tx;
  }

  private static String field(String[] fields, int index) {
    if (index < 0 || index >= fields.length) {
      return null;
    }
    String value = fields[index];
    return value == null || value.isEmpty() ? null : value;
  }

  private static BigDecimal parseAmount(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.replace(",", "").replace("¥", "").replace("￥", "").trim();
    if (normalized.isEmpty()) {
      return null;
    }
    try {
      return new BigDecimal(normalized);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static LocalDateTime parseDateTime(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.trim().replace('/', '-');
    if (normalized.isEmpty()) {
      return null;
    }
    try {
      if (normalized.length() == 10) {
        return LocalDate.parse(normalized).atTime(LocalTime.MIN);
      }
      return LocalDateTime.parse(normalized, DATE_TIME);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** 去掉值前后的空格、制表符、全角空格与 BOM */
  private static String trim(String value) {
    if (value == null) {
      return "";
    }
    return value.replace("\uFEFF", "")
      .replaceAll("^[\\s\\u00A0\\u3000]+|[\\s\\u00A0\\u3000]+$", "");
  }

  /** 支付宝导出常见 GBK；优先按 UTF-8 严格解码，失败再回退 GB18030 */
  private static String decode(byte[] bytes) {
    int offset = bytes.length >= 3
      && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
    CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      CharBuffer decoded = utf8.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset));
      return decoded.toString();
    } catch (CharacterCodingException e) {
      return new String(bytes, offset, bytes.length - offset, Charset.forName("GB18030"));
    }
  }
}
