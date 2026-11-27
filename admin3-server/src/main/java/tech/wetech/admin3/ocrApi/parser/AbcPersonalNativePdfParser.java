package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国农业银行「账户活期交易明细清单」（个人流水）原生 PDF 解析器。
 *
 * <p>版式（pdfbox 文本层实际抽到的样子）：
 * <pre>
 *   中国农业银行账户活期交易明细清单
 *   户名：黄德武 账户：6228480838314792576
 *   币种：人民币 汇钞标识：本币
 *   起止日期：20250712-20260711 电子流水号：26071115305457806675
 *   交易日期 交易时间 交易摘要 交易金额 本次余额 对手信息 日 志 号 交易渠道 交易附言
 *   20250712 080456 现存 +300.00 347.50 -- Z024287109 自动柜员机
 *   20250808 165800 付巷道拱 +26910.00 27165.84 广西锡山矿业有限 1876047788 网上银行 付巷道拱架货款
 *   公司大新分公司
 * </pre>
 *
 * <p>与对公版式（{@link AbcHxNativePdfParser}）的差异：
 * <ul>
 *   <li>日期是紧凑的 {@code yyyyMMdd}，时间是 {@code HHMMSS}，且「约定还款/结息/利息税/短信费」等行没有时间；</li>
 *   <li>只有一列带符号的「交易金额」：+ 收入 / − 支出，不需要按余额差反推方向；</li>
 *   <li>对手信息、交易附言会折行到下一视觉行（行距 +5.5pt），且折行文本与所在列左边界严格对齐。</li>
 * </ul>
 *
 * <p>因此按表头各列左边界分列：用「交易日期」列做行锚点，折行内容按 x 坐标归属到对应单元格后拼接，
 * 页脚「该交易明细…仅供参考」「第 X 页，共 Y 页」以及页眉信息区都不进入明细。
 */
public final class AbcPersonalNativePdfParser {

  /** 表头文字 → 字段。注意「日 志 号」在文本层里字间带空格 */
  private static final Map<String, String> COLUMN_LABELS = new LinkedHashMap<>();
  static {
    COLUMN_LABELS.put("交易日期", "date");
    COLUMN_LABELS.put("交易时间", "time");
    COLUMN_LABELS.put("交易摘要", "summary");
    COLUMN_LABELS.put("交易金额", "amount");
    COLUMN_LABELS.put("本次余额", "balance");
    COLUMN_LABELS.put("对手信息", "counterparty");
    COLUMN_LABELS.put("日 志 号", "logNo");
    COLUMN_LABELS.put("日志号", "logNo");
    COLUMN_LABELS.put("交易渠道", "channel");
    COLUMN_LABELS.put("交易附言", "postscript");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of("date", "amount", "balance");

  private static final Pattern HOLDER = Pattern.compile("户\\s*名[：:]\\s*([^\\s]+)");
  private static final Pattern ACCOUNT = Pattern.compile("(?:账\\s*户|账\\s*号)[：:]?\\s*([0-9]{6,})");
  private static final Pattern CURRENCY = Pattern.compile("币\\s*种[：:]\\s*(\\S+)");
  /** 起止日期：20250712-20260711 */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "起止日期[：:]\\s*((?:19|20)\\d{2})[-/年.]?(\\d{1,2})[-/月.]?(\\d{1,2})\\s*[-~至]\\s*"
      + "((?:19|20)\\d{2})[-/年.]?(\\d{1,2})[-/月.]?(\\d{1,2})");

  private static final Pattern DATE8 = Pattern.compile("((?:19|20)\\d{2})(\\d{2})(\\d{2})");
  private static final Pattern TIME6 = Pattern.compile("(\\d{2})(\\d{2})(\\d{2})");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  /** 页脚：免责声明 + 页码 */
  private static final Pattern FOOTER = Pattern.compile(
    "该交易明细|明\\s*细\\s*内\\s*容\\s*仅\\s*供\\s*参\\s*考|第\\s*\\d+\\s*页|共\\s*\\d+\\s*页|打印时间|查询时间");
  /** 对手信息列里只有账号/科目（税费扣缴、约定还款、短信费等），没有户名 */
  private static final Pattern PARTY_ACCOUNT = Pattern.compile("[0-9A-Za-z*][0-9A-Za-z*\\-]{5,}");

  /** 明细行字号 5pt，页脚提示 10pt，页眉信息 9pt；坐标重建时只保留明细字号 */
  private static final float DATA_FONT_MAX = 8f;

  private AbcPersonalNativePdfParser() {
  }

  /** 是否为本版式：标题含「账户活期交易明细清单」且表头有「本次余额」列 */
  public static boolean supports(File pdfFile) throws IOException {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc).replaceAll("\\s+", "");
      return (text.contains("账户活期交易明细清单") || text.contains("活期交易明细清单"))
        && text.contains("本次余额");
    }
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("中国农业银行");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      List<PageData> pages = collect(doc);
      Layout fallback = null;
      for (int i = 0; i < pages.size(); i++) {
        PageData page = pages.get(i);
        raw.append(page.text).append('\n');
        if (i == 0) {
          fillHeader(page.text, header);
        }
        Layout layout = detectLayout(page.runs);
        if (layout == null) {
          layout = fallback;
        } else {
          fallback = layout;
        }
        if (layout == null) {
          continue;
        }
        transactions.addAll(extractPage(page, layout));
      }
    }

    if (header.getCurrency() == null) {
      header.setCurrency("人民币");
    }
    if (header.getStartDate() == null || header.getEndDate() == null) {
      fillDateRange(header, transactions);
    }

    int seq = 0;
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    for (TransactionDTO tx : transactions) {
      tx.setSeqNo(++seq);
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

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  // ==================== 文本与坐标采集 ====================

  private static final class Run {
    final String text;
    final float x0;
    final float y;
    final float fontSize;

    Run(String text, float x0, float y, float fontSize) {
      this.text = text;
      this.x0 = x0;
      this.y = y;
      this.fontSize = fontSize;
    }
  }

  private static final class PageData {
    String text = "";
    final List<Run> runs = new ArrayList<>();
  }

  private static List<PageData> collect(PDDocument doc) throws IOException {
    int pageCount = doc.getNumberOfPages();
    List<PageData> pages = new ArrayList<>(pageCount);
    for (int i = 0; i < pageCount; i++) {
      pages.add(new PageData());
    }
    final int[] current = {0};
    PDFTextStripper stripper = new PDFTextStripper() {
      @Override
      protected void writeString(String text, List<TextPosition> positions) {
        int index = current[0] - 1;
        if (positions == null || positions.isEmpty() || index < 0 || index >= pages.size()) {
          return;
        }
        String value = text.trim();
        if (value.isEmpty()) {
          return;
        }
        PageData page = pages.get(index);
        page.text += value + "\n";
        float x0 = Float.MAX_VALUE;
        float y = positions.get(0).getYDirAdj();
        float fontSize = positions.get(0).getFontSizeInPt();
        for (TextPosition tp : positions) {
          x0 = Math.min(x0, tp.getXDirAdj());
        }
        page.runs.add(new Run(value, x0, y, fontSize));
      }

      @Override
      protected void writePage() throws IOException {
        current[0]++;
        super.writePage();
      }
    };
    stripper.setSortByPosition(true);
    stripper.setStartPage(1);
    stripper.setEndPage(pageCount);
    stripper.getText(doc);
    for (PageData page : pages) {
      page.runs.sort(Comparator.comparingDouble((Run r) -> r.y).thenComparingDouble(r -> r.x0));
    }
    return pages;
  }

  // ==================== 表头 ====================

  private static void fillHeader(String pageText, StatementHeader header) {
    if (pageText == null) {
      return;
    }
    for (String line : pageText.split("\\r?\\n")) {
      String t = line.trim();
      if (t.isEmpty()) {
        continue;
      }
      if (header.getAccountHolder() == null) {
        Matcher m = HOLDER.matcher(t);
        if (m.find()) {
          header.setAccountHolder(m.group(1));
        }
      }
      if (header.getAccountNo() == null) {
        Matcher m = ACCOUNT.matcher(t);
        if (m.find()) {
          header.setAccountNo(m.group(1));
        }
      }
      if (header.getCurrency() == null) {
        Matcher m = CURRENCY.matcher(t);
        if (m.find()) {
          header.setCurrency(m.group(1));
        }
      }
      Matcher dm = DATE_RANGE.matcher(t);
      if (dm.find()) {
        header.setStartDate(toDate(dm.group(1), dm.group(2), dm.group(3)));
        header.setEndDate(toDate(dm.group(4), dm.group(5), dm.group(6)));
      }
    }
  }

  private static void fillDateRange(StatementHeader header, List<TransactionDTO> transactions) {
    LocalDate min = null;
    LocalDate max = null;
    for (TransactionDTO tx : transactions) {
      LocalDate d = tx.getTransDate();
      if (d == null) {
        continue;
      }
      if (min == null || d.isBefore(min)) min = d;
      if (max == null || d.isAfter(max)) max = d;
    }
    if (header.getStartDate() == null) header.setStartDate(min);
    if (header.getEndDate() == null) header.setEndDate(max);
  }

  // ==================== 列布局 ====================

  private static final class Layout {
    final List<String> fields;
    final float[] lefts;
    final float headerY;

    Layout(List<String> fields, float[] lefts, float headerY) {
      this.fields = fields;
      this.lefts = lefts;
      this.headerY = headerY;
    }

    /** 数据单元格左对齐在列左边界上，取「左边界不超过 x 的最后一列」 */
    int columnAt(float x) {
      int index = 0;
      for (int i = 0; i < lefts.length; i++) {
        if (x >= lefts[i] - 2f) {
          index = i;
        }
      }
      return index;
    }
  }

  private static Layout detectLayout(List<Run> runs) {
    float top = Float.MAX_VALUE;
    for (Run run : runs) {
      if (COLUMN_LABELS.containsKey(run.text)) {
        top = Math.min(top, run.y);
      }
    }
    if (top == Float.MAX_VALUE) {
      return null;
    }
    Map<String, Float> lefts = new LinkedHashMap<>();
    for (Run run : runs) {
      String field = COLUMN_LABELS.get(run.text);
      if (field != null && run.y <= top + 2f) {
        lefts.putIfAbsent(field, run.x0);
      }
    }
    if (!lefts.keySet().containsAll(REQUIRED_COLUMNS)) {
      return null;
    }
    List<Map.Entry<String, Float>> sorted = new ArrayList<>(lefts.entrySet());
    sorted.sort(Comparator.comparingDouble(Map.Entry::getValue));
    List<String> fields = new ArrayList<>(sorted.size());
    float[] x = new float[sorted.size()];
    for (int i = 0; i < sorted.size(); i++) {
      fields.add(sorted.get(i).getKey());
      x[i] = sorted.get(i).getValue();
    }
    return new Layout(fields, x, top);
  }

  // ==================== 明细 ====================

  private static List<TransactionDTO> extractPage(PageData page, Layout layout) {
    int dateColumn = layout.fields.indexOf("date");
    if (dateColumn < 0) {
      return List.of();
    }
    float columnLeft = layout.lefts[dateColumn];
    float pageHeaderY = Float.MAX_VALUE;
    for (Run run : page.runs) {
      if (COLUMN_LABELS.containsKey(run.text)) {
        pageHeaderY = Math.min(pageHeaderY, run.y);
      }
    }

    List<Run> anchors = new ArrayList<>();
    for (Run run : page.runs) {
      if (run.fontSize > DATA_FONT_MAX) {
        continue;
      }
      if (Math.abs(run.x0 - columnLeft) <= 2f && DATE8.matcher(run.text).matches()) {
        anchors.add(run);
      }
    }
    if (anchors.isEmpty()) {
      return List.of();
    }
    anchors.sort(Comparator.comparingDouble(r -> r.y));

    float top = pageHeaderY != Float.MAX_VALUE
      ? pageHeaderY + 2f
      : anchors.get(0).y - 20f;
    float bottom = Float.MAX_VALUE;
    for (Run run : page.runs) {
      if (run.y > top && FOOTER.matcher(run.text).find()) {
        bottom = Math.min(bottom, run.y - 2f);
      }
    }

    List<Run> valid = new ArrayList<>();
    for (Run run : anchors) {
      if (run.y > top && run.y < bottom) {
        valid.add(run);
      }
    }
    if (valid.isEmpty()) {
      return List.of();
    }
    float[] bounds = new float[valid.size() - 1];
    for (int i = 0; i < bounds.length; i++) {
      bounds[i] = (valid.get(i).y + valid.get(i + 1).y) / 2f;
    }

    int fieldCount = layout.fields.size();
    List<StringBuilder[]> cells = new ArrayList<>(valid.size());
    for (int i = 0; i < valid.size(); i++) {
      cells.add(new StringBuilder[fieldCount]);
    }
    for (Run run : page.runs) {
      if (run.fontSize > DATA_FONT_MAX || run.y <= top || run.y >= bottom) {
        continue;
      }
      if (FOOTER.matcher(run.text).find()) {
        continue;
      }
      int row = rowIndex(bounds, run.y);
      int column = layout.columnAt(run.x0);
      StringBuilder cell = cells.get(row)[column];
      if (cell == null) {
        cell = new StringBuilder();
        cells.get(row)[column] = cell;
      }
      // 折行单元格与上一行是同一条内容的一部分（户名/附言被银行按列宽截断），直接拼接
      cell.append(run.text);
    }

    List<TransactionDTO> transactions = new ArrayList<>(valid.size());
    for (int i = 0; i < valid.size(); i++) {
      TransactionDTO tx = buildTransaction(layout, cells.get(i));
      if (tx != null) {
        transactions.add(tx);
      }
    }
    return transactions;
  }

  private static int rowIndex(float[] bounds, float y) {
    for (int i = 0; i < bounds.length; i++) {
      if (y < bounds[i]) {
        return i;
      }
    }
    return bounds.length;
  }

  private static TransactionDTO buildTransaction(Layout layout, StringBuilder[] rawCells) {
    String dateText = cell(layout, rawCells, "date");
    Matcher dm = DATE8.matcher(dateText);
    if (!dm.find()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.of(Integer.parseInt(dm.group(1)),
        Integer.parseInt(dm.group(2)), Integer.parseInt(dm.group(3)));
    } catch (Exception e) {
      return null;
    }

    BigDecimal balance = money(cell(layout, rawCells, "balance"));
    String amountText = cell(layout, rawCells, "amount");
    BigDecimal amount = money(amountText);
    if (amount == null && balance == null) {
      return null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    tx.setBalance(balance);
    tx.setAmount(amount);
    if (amount != null) {
      boolean incoming = amountText.startsWith("+")
        || (!amountText.startsWith("-") && amount.signum() > 0);
      tx.setDirection(amount.signum() == 0 ? null : (incoming ? "入" : "出"));
      tx.setRawDirection(amount.signum() == 0 ? null : (incoming ? "贷" : "借"));
      tx.setAmountSignExplicit(true);
    }

    String time = cell(layout, rawCells, "time");
    Matcher tm = TIME6.matcher(time);
    if (tm.matches()) {
      int hour = Integer.parseInt(tm.group(1));
      int minute = Integer.parseInt(tm.group(2));
      int second = Integer.parseInt(tm.group(3));
      if (hour < 24 && minute < 60 && second < 60) {
        tx.setTransTime(String.format("%02d:%02d:%02d", hour, minute, second));
        tx.setTransDateTime(LocalDateTime.of(date, LocalTime.of(hour, minute, second)));
      }
    }
    if (tx.getTransDateTime() == null) {
      tx.setTransDateTime(date.atStartOfDay());
    }

    tx.setSummary(clean(cell(layout, rawCells, "summary")));
    tx.setChannel(clean(cell(layout, rawCells, "channel")));
    tx.setPostscript(clean(cell(layout, rawCells, "postscript")));

    String party = clean(cell(layout, rawCells, "counterparty"));
    if (party != null) {
      if (PARTY_ACCOUNT.matcher(party).matches() && !hasHan(party)) {
        tx.setCounterpartyAccount(party);
      } else {
        tx.setCounterpartyName(party);
      }
    }

    String logNo = clean(cell(layout, rawCells, "logNo"));
    if (logNo != null) {
      tx.setRemark("日志号:" + logNo);
    }
    return tx;
  }

  private static String cell(Layout layout, StringBuilder[] cells, String field) {
    int index = layout.fields.indexOf(field);
    if (index < 0 || index >= cells.length || cells[index] == null) {
      return "";
    }
    return cells[index].toString().replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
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

  private static String clean(String text) {
    if (text == null) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    if (value.isEmpty() || "--".equals(value) || "-".equals(value)) {
      return null;
    }
    return value;
  }

  private static boolean hasHan(String value) {
    for (int i = 0; i < value.length(); i++) {
      if (Character.UnicodeScript.of(value.charAt(i)) == Character.UnicodeScript.HAN) {
        return true;
      }
    }
    return false;
  }

  private static LocalDate toDate(String year, String month, String day) {
    return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
  }
}
