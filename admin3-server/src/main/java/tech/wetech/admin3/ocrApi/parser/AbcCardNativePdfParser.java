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
 * 中国农业银行「银行卡/活期存折交易明细清单」（超级柜台 NISP 打印）原生 PDF 解析器。
 *
 * <p>版式（pdfbox 文本层实际抽到的样子，每页都重复页眉与表头）：
 * <pre>
 *   银行卡/活期存折交易明细清单
 *   南宁金洲支行
 *   账号：6228480848860790270 户名：林奎林 序号：000 币种：人民币 钞汇标志：现钞
 *   起止日期：20251103-20261103 打印机构：200231 打印时间：…
 *   本页支出算数合计：-15010.50 本页支出笔数：5 本页收入笔数：10 本页收入算数合计：57399.99
 *   日期时间 日志号 短摘要 交易金额 本次余额 交易网点 渠道
 *   对方账号户名/附言
 *   20251103 060855 G895343654 银联入账 1719.37 22690.19 209999 INET
 *   210401292 北京海科融通支付科技有限公司 收钱吧特约商户        ← 对方信息折行
 *   20251221 0000000001 结息 25.35 45227.39 200231 BTCH          ← 结息/利息税只有日期没有时间
 *   打印渠道：NISP超级柜台 第1页/共31页
 * </pre>
 *
 * <p>与另外两套农行版式的差异：
 * <ul>
 *   <li>标题为「银行卡/活期存折交易明细清单」，不是对公的「交易明细清单」也不是个人柜面的「账户活期交易明细清单」；</li>
 *   <li>「交易金额」单列且带符号：无符号=收入，{@code -}=支出，方向不必按余额差反推；</li>
 *   <li>没有序号列，也没有全局合计，只有每页的收/支笔数与算数合计；</li>
 *   <li>「对方账号户名/附言」整体折行到明细行的下一视觉行，起始 x 在日志号列下方，
 *       因此不能用 x 坐标分列，只能按「与明细行同一 y 才是主行」来切分。</li>
 * </ul>
 */
public final class AbcCardNativePdfParser {

  /** 表头列名 → 字段 */
  private static final Map<String, String> COLUMN_LABELS = new LinkedHashMap<>();

  static {
    COLUMN_LABELS.put("日期时间", "datetime");
    COLUMN_LABELS.put("日志号", "logNo");
    COLUMN_LABELS.put("短摘要", "summary");
    COLUMN_LABELS.put("交易金额", "amount");
    COLUMN_LABELS.put("本次余额", "balance");
    COLUMN_LABELS.put("交易网点", "branch");
    COLUMN_LABELS.put("渠道", "channel");
  }

  private static final Set<String> REQUIRED_COLUMNS = Set.of("datetime", "amount", "balance");

  private static final Pattern HOLDER = Pattern.compile("户\\s*名[：:]\\s*(\\S+)");
  private static final Pattern ACCOUNT = Pattern.compile("(?:账\\s*号|账\\s*户|卡\\s*号)[：:]\\s*([0-9]{6,})");
  private static final Pattern CURRENCY = Pattern.compile("币\\s*种[：:]\\s*(\\S+)");
  /** 起止日期：20251103-20261103 */
  private static final Pattern DATE_RANGE = Pattern.compile(
    "起止日期[：:]\\s*((?:19|20)\\d{2})[-/年.]?(\\d{1,2})[-/月.]?(\\d{1,2})\\s*[-~至]\\s*"
      + "((?:19|20)\\d{2})[-/年.]?(\\d{1,2})[-/月.]?(\\d{1,2})");

  /** 明细行锚点：日期 + 可选时间（结息/利息税行只有日期 20251221） */
  private static final Pattern DATE_TIME = Pattern.compile(
    "^((?:19|20)\\d{2})(\\d{2})(\\d{2})(?:\\s+(\\d{2})(\\d{2})(\\d{2}))?$");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  /** 页脚 */
  private static final Pattern FOOTER = Pattern.compile("打印渠道|第\\s*\\d+\\s*页|共\\s*\\d+\\s*页");
  /** 对方信息：首段纯数字为对方账号，其余为户名/附言 */
  private static final Pattern PARTY = Pattern.compile("^([0-9]{6,})\\s*(.*)$");
  /** 日期时间列的数据起点很小（约 51pt），用于排除其他列的纯数字 */
  private static final float DATE_COLUMN_RIGHT = 120f;

  private AbcCardNativePdfParser() {
  }

  /** 是否为本版式：标题含「银行卡/活期存折交易明细清单」且表头有「本次余额」 */
  public static boolean supports(File pdfFile) throws IOException {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc).replaceAll("\\s+", "");
      return text.contains("银行卡/活期存折交易明细清单") && text.contains("本次余额");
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
          // 表头只在每页页眉重复一次；万一缺页眉就沿用上一页的列布局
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

  /**
   * 列布局。表头文字是居中对齐的，而「交易金额/本次余额/交易网点/渠道」的数据是右对齐，
   * 所以按表头文字的<b>中心</b>取相邻中点为列边界，而不是按左边界。
   */
  private static final class Layout {
    final List<String> fields;
    final float[] boundaries;
    final float headerY;

    Layout(List<String> fields, float[] boundaries, float headerY) {
      this.fields = fields;
      this.boundaries = boundaries;
      this.headerY = headerY;
    }

    int columnAt(float center) {
      for (int i = 0; i < boundaries.length; i++) {
        if (center < boundaries[i]) {
          return i;
        }
      }
      return fields.size() - 1;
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
    Map<String, Float> centers = new LinkedHashMap<>();
    for (Run run : runs) {
      String field = COLUMN_LABELS.get(run.text);
      if (field != null && run.y <= top + 2f) {
        centers.putIfAbsent(field, run.center());
      }
    }
    if (!centers.keySet().containsAll(REQUIRED_COLUMNS)) {
      return null;
    }
    List<Map.Entry<String, Float>> sorted = new ArrayList<>(centers.entrySet());
    sorted.sort(Comparator.comparingDouble(Map.Entry::getValue));
    List<String> fields = new ArrayList<>(sorted.size());
    for (Map.Entry<String, Float> e : sorted) {
      fields.add(e.getKey());
    }
    float[] boundaries = new float[sorted.size() - 1];
    for (int i = 0; i < boundaries.length; i++) {
      boundaries[i] = (sorted.get(i).getValue() + sorted.get(i + 1).getValue()) / 2f;
    }
    return new Layout(fields, boundaries, top);
  }

  // ==================== 明细 ====================

  private static List<TransactionDTO> extractPage(PageData page, Layout layout) {
    List<Run> anchors = new ArrayList<>();
    for (Run run : page.runs) {
      if (run.y <= layout.headerY + 2f || run.x0 > DATE_COLUMN_RIGHT) {
        continue;
      }
      if (DATE_TIME.matcher(run.text).matches()) {
        anchors.add(run);
      }
    }
    if (anchors.isEmpty()) {
      return List.of();
    }
    anchors.sort(Comparator.comparingDouble(r -> r.y));

    // 页脚（打印渠道/页码）以下不是明细；末行折行的对方信息也不能越过页脚
    float footerY = Float.MAX_VALUE;
    float lastAnchorY = anchors.get(anchors.size() - 1).y;
    for (Run run : page.runs) {
      if (run.y > lastAnchorY && FOOTER.matcher(run.text).find()) {
        footerY = Math.min(footerY, run.y);
      }
    }
    List<Run> valid = new ArrayList<>(anchors.size());
    for (Run anchor : anchors) {
      if (anchor.y < footerY - 2f) {
        valid.add(anchor);
      }
    }
    if (valid.isEmpty()) {
      return List.of();
    }

    List<TransactionDTO> transactions = new ArrayList<>(valid.size());
    int fieldCount = layout.fields.size();
    for (int i = 0; i < valid.size(); i++) {
      Run anchor = valid.get(i);
      float nextY = i + 1 < valid.size() ? valid.get(i + 1).y : footerY;
      String[] cells = new String[fieldCount];
      StringBuilder party = new StringBuilder();
      for (Run run : page.runs) {
        if (run.y <= layout.headerY + 2f) {
          continue;
        }
        if (Math.abs(run.y - anchor.y) < 3f) {
          int column = layout.columnAt(run.center());
          cells[column] = cells[column] == null ? run.text : cells[column] + " " + run.text;
        } else if (run.y > anchor.y + 3f && run.y < nextY - 3f) {
          // 折行的「对方账号户名/附言」：同一行的多段按 y、x 顺序拼接
          if (party.length() > 0) {
            party.append(' ');
          }
          party.append(run.text);
        }
      }
      TransactionDTO tx = buildTransaction(layout, cells, anchor, party.toString());
      if (tx != null) {
        transactions.add(tx);
      }
    }
    return transactions;
  }

  private static TransactionDTO buildTransaction(Layout layout, String[] cells, Run anchor, String party) {
    Matcher dm = DATE_TIME.matcher(anchor.text);
    if (!dm.matches()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.of(Integer.parseInt(dm.group(1)),
        Integer.parseInt(dm.group(2)), Integer.parseInt(dm.group(3)));
    } catch (Exception e) {
      return null;
    }

    String amountText = cell(layout, cells, "amount");
    BigDecimal amount = money(amountText);
    BigDecimal balance = money(cell(layout, cells, "balance"));
    if (amount == null && balance == null) {
      return null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    tx.setAmount(amount);
    tx.setBalance(balance);
    if (amount != null) {
      tx.setDirection(amount.signum() == 0 ? null : (amount.signum() > 0 ? "入" : "出"));
      tx.setRawDirection(amount.signum() == 0 ? null : (amount.signum() > 0 ? "贷" : "借"));
      tx.setAmountSignExplicit(true);
    }

    if (dm.group(4) != null) {
      int hour = Integer.parseInt(dm.group(4));
      int minute = Integer.parseInt(dm.group(5));
      int second = Integer.parseInt(dm.group(6));
      if (hour < 24 && minute < 60 && second < 60) {
        tx.setTransTime(String.format("%02d:%02d:%02d", hour, minute, second));
        tx.setTransDateTime(LocalDateTime.of(date, LocalTime.of(hour, minute, second)));
      }
    }
    if (tx.getTransDateTime() == null) {
      // 结息/利息税等行只有日期
      tx.setTransDateTime(date.atStartOfDay());
    }

    tx.setSummary(clean(cell(layout, cells, "summary")));
    tx.setChannel(clean(cell(layout, cells, "channel")));

    String logNo = clean(cell(layout, cells, "logNo"));
    if (logNo != null) {
      tx.setRemark("日志号:" + logNo);
    }

    String partyText = party.replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
    if (!partyText.isEmpty()) {
      Matcher pm = PARTY.matcher(partyText);
      if (pm.matches()) {
        tx.setCounterpartyAccount(pm.group(1));
        String name = pm.group(2).trim();
        tx.setCounterpartyName(name.isEmpty() ? null : name);
      } else {
        tx.setCounterpartyName(partyText);
      }
    }
    return tx;
  }

  private static String cell(Layout layout, String[] cells, String field) {
    int index = layout.fields.indexOf(field);
    if (index < 0 || index >= cells.length || cells[index] == null) {
      return "";
    }
    return cells[index].replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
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

  private static LocalDate toDate(String year, String month, String day) {
    return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
  }
}
