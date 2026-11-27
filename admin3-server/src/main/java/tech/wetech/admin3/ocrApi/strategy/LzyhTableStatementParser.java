package tech.wetech.admin3.ocrApi.strategy;

import org.json.JSONArray;
import org.json.JSONObject;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.ocrApi.layout.AmountNormalizer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 柳州银行「活期账户交易明细单」表格型 OCR（tables_result）解析器。
 *
 * <p>扫描件/图片走 OCR 时使用；文本层 PDF 由 {@code LzyhNativePdfParser} 按坐标解析。
 * 表格列为：交易日期 / 交易描述 / 摘要 / 交易金额 / 账户余额 / 对手账号 / 对手户名 / 对手行名。
 */
public class LzyhTableStatementParser implements BankStatementParserStrategy {

  private static final Pattern DATE_PATTERN =
    Pattern.compile("(\\d{4})[-/年]?(\\d{1,2})[-/月]?(\\d{1,2})日?");
  private static final Pattern ACCOUNT_PATTERN = Pattern.compile(
    "账\\s*[/／]?\\s*卡号[：:]\\s*([0-9*Xx]{6,})");
  private static final Pattern HOLDER_PATTERN = Pattern.compile("户名[：:]\\s*([^\\s，,]+)");
  private static final Pattern DATE_RANGE_PATTERN = Pattern.compile(
    "起止日期[：:]\\s*(\\d{8})\\s*-{1,2}\\s*(\\d{8})");

  private static final Map<String, Integer> DEFAULT_COLUMNS = Map.ofEntries(
    Map.entry("transDate", 0),
    Map.entry("purpose", 1),
    Map.entry("summary", 2),
    Map.entry("amount", 3),
    Map.entry("balance", 4),
    Map.entry("counterpartyAccount", 5),
    Map.entry("counterpartyName", 6),
    Map.entry("counterpartyBank", 7)
  );

  @Override
  public String bankCode() {
    return "LZYH";
  }

  @Override
  public int priority() {
    return 10;
  }

  @Override
  public boolean supports(ParseContext context) {
    if ("LZYH".equalsIgnoreCase(context.getExplicitBankCode())) {
      return true;
    }
    List<String> words = context.getAllWords();
    boolean hasDate = words.stream().anyMatch(w -> w.contains("交易日期"));
    boolean hasDesc = words.stream().anyMatch(w -> w.contains("交易描述"));
    boolean hasBalance = words.stream().anyMatch(w -> w.contains("账户余额"));
    return hasDate && hasDesc && hasBalance;
  }

  @Override
  public BankStatementDTO parse(JSONArray pages) {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    header.setBankName("柳州银行");
    header.setCurrency("人民币");
    dto.setHeader(header);

    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();
    int seq = 0;

    for (int p = 0; p < pages.length(); p++) {
      JSONObject page = pages.getJSONObject(p);
      fillHeaderFromLines(header, page);
      JSONArray tables = page.optJSONArray("tables_result");
      if (tables == null) {
        continue;
      }
      for (int t = 0; t < tables.length(); t++) {
        JSONObject table = tables.getJSONObject(t);
        fillHeaderFromWords(header, table.optJSONArray("header"));
        List<Cell> cells = collectBodyCells(table);
        appendRaw(raw, table, cells);
        if (isTransactionTable(cells)) {
          seq = parseTransactions(transactions, cells, seq);
        }
      }
    }

    if (header.getStartDate() == null || header.getEndDate() == null) {
      fillDateRangeFromTransactions(header, transactions);
    }
    fillSummary(summary, transactions);
    if (header.getCurrency() == null) {
      header.setCurrency("人民币");
    }

    dto.setTransactions(transactions);
    dto.setSummary(summary);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  // ---------- 表头 ----------

  /** 页级通用 OCR 文本（户名/账号/起止日期通常在表格外） */
  private void fillHeaderFromLines(StatementHeader header, JSONObject page) {
    JSONArray lines = page.optJSONArray("general_words_result");
    if (lines != null) {
      for (int i = 0; i < lines.length(); i++) {
        fillHeaderLine(header, lines.optString(i, ""));
      }
    }
    JSONArray words = page.optJSONArray("words_result");
    if (words != null) {
      for (int i = 0; i < words.length(); i++) {
        JSONObject obj = words.optJSONObject(i);
        if (obj != null) {
          fillHeaderLine(header, obj.optString("words", ""));
        }
      }
    }
  }

  private void fillHeaderFromWords(StatementHeader header, JSONArray words) {
    if (words == null) {
      return;
    }
    for (int i = 0; i < words.length(); i++) {
      fillHeaderLine(header, words.getJSONObject(i).optString("words", ""));
    }
  }

  private void fillHeaderLine(StatementHeader header, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    if (header.getAccountNo() == null) {
      Matcher m = ACCOUNT_PATTERN.matcher(text);
      if (m.find()) {
        header.setAccountNo(m.group(1));
      }
    }
    if (header.getAccountHolder() == null) {
      Matcher m = HOLDER_PATTERN.matcher(text);
      if (m.find()) {
        header.setAccountHolder(m.group(1));
      }
    }
    Matcher range = DATE_RANGE_PATTERN.matcher(text);
    if (range.find()) {
      header.setStartDate(parseCompactDate(range.group(1)));
      header.setEndDate(parseCompactDate(range.group(2)));
    }
  }

  // ---------- 明细 ----------

  private List<Cell> collectBodyCells(JSONObject table) {
    List<Cell> cells = new ArrayList<>();
    JSONArray body = table.optJSONArray("body");
    if (body == null) {
      return cells;
    }
    for (int i = 0; i < body.length(); i++) {
      JSONObject obj = body.getJSONObject(i);
      String words = obj.optString("words", "").trim();
      if (words.isEmpty()) {
        continue;
      }
      cells.add(new Cell(obj.optInt("row_start", 0), obj.optInt("col_start", 0), words));
    }
    return cells;
  }

  private boolean isTransactionTable(List<Cell> cells) {
    return cells.stream().anyMatch(c -> c.words.contains("交易日期"))
      && cells.stream().anyMatch(c -> c.words.contains("交易金额"));
  }

  private int parseTransactions(List<TransactionDTO> out, List<Cell> cells, int seq) {
    TreeMap<Integer, TreeMap<Integer, String>> rows = toRows(cells);
    if (rows.isEmpty()) {
      return seq;
    }

    Map<String, Integer> columns = new LinkedHashMap<>(DEFAULT_COLUMNS);
    int firstDataRow = rows.firstKey();
    for (Map.Entry<Integer, TreeMap<Integer, String>> rowEntry : rows.entrySet()) {
      Map<Integer, String> detected = new LinkedHashMap<>();
      for (Map.Entry<Integer, String> e : rowEntry.getValue().entrySet()) {
        String field = resolveHeaderField(e.getValue());
        if (field != null) {
          detected.put(e.getKey(), field);
        }
      }
      if (detected.containsValue("transDate") && detected.containsValue("amount")) {
        columns.clear();
        detected.forEach((col, field) -> columns.put(field, col));
        firstDataRow = rowEntry.getKey() + 1;
        break;
      }
    }

    for (Map.Entry<Integer, TreeMap<Integer, String>> rowEntry : rows.entrySet()) {
      if (rowEntry.getKey() < firstDataRow) {
        continue;
      }
      TreeMap<Integer, String> row = rowEntry.getValue();
      String dateText = value(row, "transDate", columns);
      LocalDate date = parseDate(dateText);
      if (date == null) {
        continue;
      }

      String rawAmount = value(row, "amount", columns);
      String sign = rawAmount == null ? "" : rawAmount.replaceAll("[^+\\-]", "");
      BigDecimal value = parseAmount(rawAmount);
      if (value == null) {
        continue;
      }
      value = value.abs();
      boolean reversal = sign.length() >= 2;
      String direction;
      BigDecimal amount;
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
      tx.setSeqNo(++seq);
      tx.setTransDate(date);
      tx.setAmount(amount);
      tx.setBalance(parseAmount(value(row, "balance", columns)));
      tx.setDirection(direction);
      tx.setAmountSignExplicit(!sign.isEmpty());
      tx.setCounterpartyAccount(normalizeAccount(value(row, "counterpartyAccount", columns)));
      tx.setCounterpartyName(joinText(value(row, "counterpartyName", columns)));
      tx.setPurpose(joinText(value(row, "purpose", columns)));
      tx.setSummary(joinText(value(row, "summary", columns)));
      out.add(tx);
    }
    return seq;
  }

  private String resolveHeaderField(String text) {
    if (text == null) {
      return null;
    }
    String clean = text.replaceAll("\\s+", "");
    if (clean.equals("交易日期") || clean.equals("日期")) {
      return "transDate";
    }
    if (clean.equals("交易描述") || clean.equals("用途")) {
      return "purpose";
    }
    if (clean.equals("摘要")) {
      return "summary";
    }
    if (clean.equals("交易金额") || clean.equals("金额")) {
      return "amount";
    }
    if (clean.equals("账户余额") || clean.equals("余额")) {
      return "balance";
    }
    if (clean.equals("对手账号") || clean.equals("对方账号")) {
      return "counterpartyAccount";
    }
    if (clean.equals("对手户名") || clean.equals("对方户名")) {
      return "counterpartyName";
    }
    if (clean.equals("对手行名") || clean.equals("对方行名")) {
      return "counterpartyBank";
    }
    return null;
  }

  private TreeMap<Integer, TreeMap<Integer, String>> toRows(List<Cell> cells) {
    TreeMap<Integer, TreeMap<Integer, String>> rows = new TreeMap<>();
    for (Cell c : cells) {
      TreeMap<Integer, String> row = rows.computeIfAbsent(c.row, k -> new TreeMap<>());
      row.merge(c.col, c.words, (old, add) -> old + add);
    }
    return rows;
  }

  private String value(TreeMap<Integer, String> row, String field,
                       Map<String, Integer> columns) {
    Integer col = columns.get(field);
    return col == null ? null : row.get(col);
  }

  // ---------- 清洗 ----------

  private LocalDate parseDate(String s) {
    if (s == null) {
      return null;
    }
    Matcher m = DATE_PATTERN.matcher(s);
    if (!m.find()) {
      return null;
    }
    try {
      return LocalDate.of(Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
    } catch (Exception e) {
      return null;
    }
  }

  private LocalDate parseCompactDate(String s) {
    try {
      return LocalDate.of(Integer.parseInt(s.substring(0, 4)),
        Integer.parseInt(s.substring(4, 6)), Integer.parseInt(s.substring(6, 8)));
    } catch (Exception e) {
      return null;
    }
  }

  private BigDecimal parseAmount(String s) {
    if (s == null) {
      return null;
    }
    String cleaned = s.replaceAll("[^0-9.,+-]", "");
    if (cleaned.isEmpty() || !cleaned.matches("[+-]?[\\d.,]+")) {
      return null;
    }
    try {
      return AmountNormalizer.normalize(cleaned);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private String normalizeAccount(String s) {
    String cleaned = joinText(s);
    if (cleaned == null || !cleaned.matches("[0-9A-Za-z_*]{4,}")) {
      return null;
    }
    return cleaned;
  }

  private String joinText(String s) {
    if (s == null) {
      return null;
    }
    String cleaned = s.replaceAll("\\s+", "").trim();
    return cleaned.isEmpty() ? null : cleaned;
  }

  private void fillDateRangeFromTransactions(StatementHeader header,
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

  private void fillSummary(StatementSummary summary, List<TransactionDTO> transactions) {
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

  private void appendRaw(StringBuilder raw, JSONObject table, List<Cell> cells) {
    JSONArray header = table.optJSONArray("header");
    if (header != null) {
      for (int i = 0; i < header.length(); i++) {
        raw.append(header.getJSONObject(i).optString("words", "")).append('|');
      }
    }
    for (Cell c : cells) {
      raw.append(c.words.replace('\n', ' ')).append('|');
    }
    raw.append('\n');
  }

  private static final class Cell {
    private final int row;
    private final int col;
    private final String words;

    private Cell(int row, int col, String words) {
      this.row = row;
      this.col = col;
      this.words = words;
    }
  }
}
