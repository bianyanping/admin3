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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 招商银行个人交易流水（「招商银行交易流水 / Transaction Statement of China Merchants Bank」）原生 PDF 解析器。
 *
 * <p>版式（pdfbox 文本层实际抽到的样子）：
 * <pre>
 *   招商银行交易流水
 *   Transaction Statement of China Merchants Bank
 *   2025-11-09 -- 2026-11-09
 *   户  名：吴强龙 账号：6214********8361
 *   账户类型：ALL/全币种 开 户 行：南宁民族大道支行
 *   申请时间：2026-11-11 16:02:11 验 证 码：9A6RTHTP
 *   记账日期 货币 交易金额 联机余额 交易摘要 对手信息
 *   Transaction
 *   Date Currency Balance Transaction Type Counter Party
 *   Amount
 *   2025-11-09 CNY -8.00 84,239.45 快捷支付
 *   厦门唐人物业管理有限公司贵港
 *   分公司
 *   1/137
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>只有一列带符号的「交易金额」：正数收入、负数支出；无交易时间，只有记账日期；</li>
 *   <li>表头中文行下面是英文行和「Amount」，首页还有流水抬头/户名/账号/申请时间；</li>
 *   <li>「对手信息」会折行，折行行可能排在本行<b>之前</b>（行距 -6pt）或之后（+6pt）；</li>
 *   <li>每页页脚是「n/137」，末页有分隔线、温馨提示与验真说明，均需剔除。</li>
 * </ul>
 *
 * <p>按表头各列中心划分列区间（数据单元格与表头左边界对齐），
 * 以「记账日期」为行锚点、按 Y 区间归行后拼接折行内容；
 * 数据区上下边界取「首个锚点 −8pt」「末个锚点 +8pt」，页眉信息区与页脚自然被排除。
 */
public final class CmbNativePdfParser {

  private static final Map<String, String> COLUMNS = new LinkedHashMap<>();
  static {
    COLUMNS.put("记账日期", "date");
    COLUMNS.put("货币", "currency");
    COLUMNS.put("交易金额", "amount");
    COLUMNS.put("联机余额", "balance");
    COLUMNS.put("交易摘要", "summary");
    COLUMNS.put("对手信息", "counterparty");
  }
  private static final Set<String> REQUIRED_COLUMNS = Set.of("date", "amount", "balance");

  /** 招行表头用不换行空格（U+00A0）排版「户  名：xxx」，Java 的 \s 匹配不到 */
  private static final Pattern HOLDER = Pattern.compile(
    "户[\\s\\u00A0\\u3000]*名[\\s\\u00A0\\u3000]*[：:][\\s\\u00A0\\u3000]*([^\\s\\u00A0\\u3000]+)");
  private static final Pattern ACCOUNT = Pattern.compile(
    "账[\\s\\u00A0\\u3000]*号[：:]?[\\s\\u00A0\\u3000]*([0-9*Xx]{6,})");
  /** 账期：2025-11-09 -- 2026-11-09 */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "((?:19|20)\\d{2}-\\d{2}-\\d{2})\\s*--\\s*((?:19|20)\\d{2}-\\d{2}-\\d{2})");

  private static final Pattern ROW_DATE = Pattern.compile("(?:19|20)\\d{2}-\\d{2}-\\d{2}");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  private static final Pattern PAGE_FOOTER = Pattern.compile("^\\d+\\s*/\\s*\\d+$");
  private static final Pattern PARTY_ACCOUNT = Pattern.compile("[0-9A-Za-z*_\\-]{6,}");

  private CmbNativePdfParser() {}

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("招商银行");
    header.setCurrency("人民币");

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
    final float x1;
    final float y;

    Run(String text, float x0, float x1, float y) {
      this.text = text;
      this.x0 = x0;
      this.x1 = x1;
      this.y = y;
    }

    float center() {
      return (x0 + x1) / 2f;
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
        float x1 = -Float.MAX_VALUE;
        float y = positions.get(0).getYDirAdj();
        for (TextPosition tp : positions) {
          x0 = Math.min(x0, tp.getXDirAdj());
          x1 = Math.max(x1, tp.getXDirAdj() + tp.getWidthDirAdj());
        }
        page.runs.add(new Run(value, x0, x1, y));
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
      String trimmed = line.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (header.getAccountHolder() == null) {
        Matcher m = HOLDER.matcher(trimmed);
        if (m.find()) {
          header.setAccountHolder(m.group(1));
        }
      }
      if (header.getAccountNo() == null) {
        Matcher m = ACCOUNT.matcher(trimmed);
        if (m.find()) {
          header.setAccountNo(m.group(1));
        }
      }
      Matcher range = DATE_RANGE.matcher(trimmed);
      if (range.find()) {
        header.setStartDate(LocalDate.parse(range.group(1)));
        header.setEndDate(LocalDate.parse(range.group(2)));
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

  // ==================== 列布局 ====================

  private static final class Layout {
    final List<String> fields;
    final float[] boundaries;
    final float dateLeft;

    Layout(List<String> fields, float[] boundaries, float dateLeft) {
      this.fields = fields;
      this.boundaries = boundaries;
      this.dateLeft = dateLeft;
    }

    String fieldAt(float x) {
      for (int i = 0; i < boundaries.length; i++) {
        if (x < boundaries[i]) {
          return fields.get(i);
        }
      }
      return fields.get(fields.size() - 1);
    }
  }

  private static Layout detectLayout(List<Run> runs) {
    Map<String, Run> header = new LinkedHashMap<>();
    float top = Float.MAX_VALUE;
    for (Run run : runs) {
      if (COLUMNS.containsKey(run.text)) {
        top = Math.min(top, run.y);
      }
    }
    if (top == Float.MAX_VALUE) {
      return null;
    }
    for (Run run : runs) {
      String field = COLUMNS.get(run.text);
      if (field != null && run.y <= top + 2f) {
        header.putIfAbsent(field, run);
      }
    }
    if (!header.keySet().containsAll(REQUIRED_COLUMNS)) {
      return null;
    }
    List<Map.Entry<String, Run>> sorted = new ArrayList<>(header.entrySet());
    sorted.sort(Comparator.comparingDouble(e -> e.getValue().center()));
    List<String> fields = new ArrayList<>(sorted.size());
    float[] centers = new float[sorted.size()];
    for (int i = 0; i < sorted.size(); i++) {
      fields.add(sorted.get(i).getKey());
      centers[i] = sorted.get(i).getValue().center();
    }
    float[] boundaries = new float[centers.length - 1];
    for (int i = 0; i < boundaries.length; i++) {
      boundaries[i] = (centers[i] + centers[i + 1]) / 2f;
    }
    return new Layout(fields, boundaries, header.get("date").x0);
  }

  // ==================== 明细 ====================

  private static List<TransactionDTO> extractPage(PageData page, Layout layout) {
    List<Run> anchors = new ArrayList<>();
    for (Run run : page.runs) {
      if (Math.abs(run.x0 - layout.dateLeft) <= 3f && ROW_DATE.matcher(run.text).matches()) {
        anchors.add(run);
      }
    }
    if (anchors.isEmpty()) {
      return List.of();
    }
    anchors.sort(Comparator.comparingDouble(r -> r.y));
    float top = anchors.get(0).y - 8f;
    float bottom = anchors.get(anchors.size() - 1).y + 8f;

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
      if (run.y <= top || run.y >= bottom || PAGE_FOOTER.matcher(run.text).matches()) {
        continue;
      }
      int row = rowIndex(bounds, run.y);
      int column = layout.fields.indexOf(layout.fieldAt(run.center()));
      StringBuilder cell = cells.get(row)[column];
      if (cell == null) {
        cell = new StringBuilder();
        cells.get(row)[column] = cell;
      }
      // 折行的对手信息被银行按列宽截断后换行，直接拼接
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
    Matcher dm = ROW_DATE.matcher(cell(layout, rawCells, "date"));
    if (!dm.find()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.parse(dm.group());
    } catch (Exception e) {
      return null;
    }
    String amountText = cell(layout, rawCells, "amount");
    BigDecimal amount = money(amountText);
    BigDecimal balance = money(cell(layout, rawCells, "balance"));
    if (amount == null && balance == null) {
      return null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    tx.setTransDateTime(date.atStartOfDay());
    tx.setAmount(amount);
    tx.setBalance(balance);
    if (amount != null) {
      tx.setDirection(amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : null);
      tx.setAmountSignExplicit(true);
    }
    tx.setSummary(compact(cell(layout, rawCells, "summary")));

    String party = compact(cell(layout, rawCells, "counterparty"));
    if (party != null) {
      if (PARTY_ACCOUNT.matcher(party).matches() && !hasHan(party)) {
        tx.setCounterpartyAccount(party);
      } else {
        tx.setCounterpartyName(party);
      }
    }
    return tx;
  }

  private static String cell(Layout layout, StringBuilder[] cells, String field) {
    int index = layout.fields.indexOf(field);
    if (index < 0 || index >= cells.length || cells[index] == null) {
      return "";
    }
    return cells[index].toString();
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

  private static String compact(String text) {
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
}
