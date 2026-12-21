package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.json.JSONArray;
import org.json.JSONObject;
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
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用兜底解析器：不认识（或专用解析器不匹配）的银行版式走这里，不要求预先提供样本文本。
 *
 * <p>思路：
 * <ol>
 *   <li>原生 PDF：按坐标把文本段还原成「行 × 列」。先在页面上找“命中最多的表头行”
 *       （表头标签取自 {@link #LABELS} 的同义词表），用表头文字中心确定列边界；</li>
 *   <li>以日期列做行锚点，同一视觉行为主行，其后的折行内容只并入文本列（对方/摘要/附言），
 *       不会污染金额、余额等数字列；</li>
 *   <li>按列语义取值：收入/支出两列、单金额列（带符号）、借贷标志列、余额列、对方账号户名、摘要备注等；</li>
 *   <li>用余额连续性反推缺失的金额符号、补缺失金额，并统计断裂点作为可靠性依据；</li>
 *   <li>扫描件（OCR）走同一套字段映射：优先用表格 OCR 的 row/col 矩阵，没有表格时退化为逐行文本解析。</li>
 * </ol>
 *
 * <p>与专用解析器不同，本类不会“猜到底”：无法识别的列、缺失的字段、余额勾稽失败都会写进
 * {@link Result#getWarnings()}，由导入服务在返回结果里明确告知用户。
 */
public final class GenericStatementParser {

  /** 通用解析写入 bank_code 的值；专用解析器命中时不会用到 */
  public static final String BANK_CODE = "GENERIC";

  private static final String F_DATE = "date";
  private static final String F_DATETIME = "datetime";
  private static final String F_TIME = "time";
  private static final String F_SEQ = "seq";
  private static final String F_INCOME = "income";
  private static final String F_EXPENSE = "expense";
  private static final String F_AMOUNT = "amount";
  private static final String F_BALANCE = "balance";
  private static final String F_DIRECTION = "direction";
  private static final String F_CP_ACCOUNT = "cpAccount";
  private static final String F_CP_NAME = "cpName";
  private static final String F_SUMMARY = "summary";
  private static final String F_REMARK = "remark";
  private static final String F_PURPOSE = "purpose";
  private static final String F_CHANNEL = "channel";
  private static final String F_REF = "ref";

  private static final Set<String> NUMERIC_FIELDS =
    Set.of(F_INCOME, F_EXPENSE, F_AMOUNT, F_BALANCE);
  /** 折行内容允许并入的文本列（其余列一律不接收续行，避免金额/余额被污染） */
  private static final Set<String> CONTINUATION_FIELDS =
    Set.of(F_CP_ACCOUNT, F_CP_NAME, F_SUMMARY, F_REMARK, F_PURPOSE);
  /** 锚点行上方多少 pt 内的碎片行仍属于该笔（长账号被排版拆到行上下时约为 4~5pt） */
  private static final float PRE_ANCHOR_FRAGMENT_GAP = 6f;

  /** 表头同义词 → 字段。匹配时忽略空白、括号与单位 */
  private static final Map<String, String> LABELS = new LinkedHashMap<>();

  private static void label(String field, String... names) {
    for (String name : names) {
      LABELS.put(name, field);
    }
  }

  static {
    label(F_DATE, "交易日期", "记账日期", "发生日期", "交易发生日期", "入账日期", "记账日", "日期");
    // 「交易时间」在部分银行是“日期+时间”，在另一些银行是纯时间列，按列内容判定
    label(F_DATETIME, "交易时间", "日期时间", "交易日期时间");
    label(F_TIME, "时间", "交易时刻");
    label(F_SEQ, "序号", "交易序号", "编号");
    label(F_INCOME, "收入", "收入金额", "贷方发生额", "贷方金额", "存入金额", "存入", "进账金额",
      "收方金额", "收入额", "收入金额元", "贷方", "转入金额");
    label(F_EXPENSE, "支出", "支出金额", "借方发生额", "借方金额", "支取金额", "支取", "出账金额",
      "付方金额", "支出额", "支出金额元", "借方", "转出金额");
    label(F_AMOUNT, "交易金额", "发生额", "金额", "交易发生额", "收支金额", "交易额", "存取金额",
      "本笔金额", "交易金额元", "支出收入金额", "收入支出金额", "交易金额收入支出");
    label(F_BALANCE, "余额", "本次余额", "账户余额", "交易后余额", "当前余额", "可用余额", "结余",
      "余额元");
    label(F_DIRECTION, "借贷标志", "借贷方向", "借贷", "借贷标识", "收支标志", "收付标志",
      "交易方向", "方向", "收付方向");
    label(F_CP_ACCOUNT, "对方账号", "对方帐号", "对方账户", "对方卡号", "对手账号", "对方账卡号",
      "收款人账号", "付款人账号");
    label(F_CP_NAME, "对方户名", "对方名称", "对方账户名称", "对方单位名称", "对方客户名称",
      "对方姓名", "对手户名", "收款人名称", "付款人名称", "对方账号户名", "对方账号户名附言");
    label(F_SUMMARY, "交易摘要", "摘要", "短摘要", "摘要说明", "交易类型", "业务类型", "交易种类", "交易名称");
    // 建行个人明细的「业务地点」列实际是附言性质（货款/电子汇入/财付通-微信支付-微信转账）
    label(F_REMARK, "备注", "附言", "交易附言", "说明", "交易说明", "交易备注", "业务地点", "交易地点");
    label(F_PURPOSE, "用途", "转账用途", "交易用途", "资金用途");
    label(F_CHANNEL, "交易渠道", "渠道", "交易方式", "交易途径");
    label(F_REF, "日志号", "流水号", "交易流水号", "凭证号", "交易参考号", "业务编号");
  }

  private static final Pattern DATE_FULL = Pattern.compile(
    "(?<!\\d)((?:19|20)\\d{2})\\s*[-/年.]?\\s*(\\d{1,2})\\s*[-/月.]?\\s*(\\d{1,2})(?!\\d)");
  private static final Pattern DATE_MONTH_DAY = Pattern.compile(
    "(?<!\\d)(\\d{1,2})\\s*[-/月]\\s*(\\d{1,2})(?!\\d)");
  private static final Pattern TIME_PATTERN = Pattern.compile(
    "(?<!\\d)(\\d{1,2}):(\\d{2}):(\\d{2})(?!\\d)");
  private static final Pattern TIME_COMPACT = Pattern.compile("(?<!\\d)(\\d{2})(\\d{2})(\\d{2})(?!\\d)");
  private static final Pattern MONEY_TOKEN = Pattern.compile("[-+]?[¥￥]?\\d[\\d,]*(?:\\.\\d{1,2})?");
  private static final Pattern PARTY = Pattern.compile("^([0-9]{6,})\\s*(.*)$");
  private static final Pattern BANK_NAME = Pattern.compile("([\\u4e00-\\u9fa5]{2,12}银行(?:股份有限公司)?)");
  private static final Pattern SUMMARY_LINE = Pattern.compile(
    "合计|总计|小计|本页|打印|生成时间|查询时间|第\\s*\\d+\\s*页|共\\s*\\d+\\s*页|温馨提示|重要提示|仅供参考");
  private static final Pattern ACCOUNT = Pattern.compile(
    "(?:账\\s*号|账\\s*户|帐\\s*号|卡\\s*号)[：:]?\\s*([0-9][0-9\\-\\s]{5,30})");
  private static final Pattern HOLDER = Pattern.compile(
    "(?:户\\s*名|账户名称|客户名称)[：:]?\\s*([^\\s：:，,]{2,40})");
  private static final Pattern CURRENCY = Pattern.compile("币\\s*种[：:]?\\s*([\\u4e00-\\u9fa5]{2,6})");
  private static final Pattern DATE_RANGE = Pattern.compile(
    "((?:19|20)\\d{2})\\s*[-/年.]?\\s*(\\d{1,2})\\s*[-/月.]?\\s*(\\d{1,2})\\s*[-~至—－]\\s*"
      + "((?:19|20)\\d{2})\\s*[-/年.]?\\s*(\\d{1,2})\\s*[-/月.]?\\s*(\\d{1,2})");
  /** 账期标签：只在其后取值，避免把账号/金额里的数字误当日期区间 */
  private static final Pattern DATE_RANGE_LABEL = Pattern.compile(
    "(?:起\\s*止\\s*日\\s*期|交\\s*易\\s*期\\s*间|查\\s*询\\s*期\\s*间|账\\s*期|所\\s*属\\s*期\\s*间)[：:]?([^\\n]{2,60})");

  private GenericStatementParser() {
  }

  // ==================== 对外结果 ====================

  public static final class Result {
    private final BankStatementDTO dto;
    private final List<String> warnings;
    private final boolean acceptable;
    private final String reason;

    Result(BankStatementDTO dto, List<String> warnings, boolean acceptable, String reason) {
      this.dto = dto;
      this.warnings = warnings;
      this.acceptable = acceptable;
      this.reason = reason;
    }

    public BankStatementDTO getDto() {
      return dto;
    }

    public List<String> getWarnings() {
      return warnings;
    }

    /** 结果是否足够可靠，可以入库；false 时 {@link #getReason()} 说明原因 */
    public boolean isAcceptable() {
      return acceptable;
    }

    public String getReason() {
      return reason;
    }
  }

  // ==================== 数据结构 ====================

  private static final class Run {
    final String text;
    final float x0;
    final float x1;
    final float y;
    final float size;

    Run(String text, float x0, float x1, float y, float size) {
      this.text = text;
      this.x0 = x0;
      this.x1 = x1;
      this.y = y;
      this.size = size;
    }

    float center() {
      return (x0 + x1) / 2f;
    }

    Run merge(Run other) {
      return new Run(text + other.text, Math.min(x0, other.x0), Math.max(x1, other.x1),
        y, Math.max(size, other.size));
    }
  }

  private static final class PageData {
    String text = "";
    final List<Run> runs = new ArrayList<>();
    final List<List<Run>> lines = new ArrayList<>();
    int headerLine = -1;
    Layout layout;
  }

  /** 原生 PDF 的列布局：fields 与 centers 一一对应，按 x 升序；field 为 null 表示未标注的噪声列 */
  private static final class Layout {
    final List<String> fields = new ArrayList<>();
    final List<Float> centers = new ArrayList<>();
    float headerY;

    Layout() {
    }

    String fieldAt(float x) {
      if (centers.isEmpty()) {
        return null;
      }
      int index = 0;
      while (index + 1 < centers.size()
        && x >= (centers.get(index) + centers.get(index + 1)) / 2f) {
        index++;
      }
      return fields.get(index);
    }

    void add(String field, float center) {
      fields.add(field);
      centers.add(center);
    }

    /** 按列中心重新排序（新增未标注列后调用） */
    void sortColumns() {
      List<Integer> order = new ArrayList<>();
      for (int i = 0; i < centers.size(); i++) {
        order.add(i);
      }
      order.sort(Comparator.comparingDouble(centers::get));
      List<String> sortedFields = new ArrayList<>(fields.size());
      List<Float> sortedCenters = new ArrayList<>(centers.size());
      for (int index : order) {
        sortedFields.add(fields.get(index));
        sortedCenters.add(centers.get(index));
      }
      fields.clear();
      fields.addAll(sortedFields);
      centers.clear();
      centers.addAll(sortedCenters);
    }

    int indexOf(String field) {
      return fields.indexOf(field);
    }
  }

  private static final class Counters {
    int dateMissing;
    int amountMissing;
    int amountDerived;
    int balanceMissing;
    int dateOnly;
  }

  // ==================== 原生 PDF ====================

  public static Result parseNative(File pdfFile) throws IOException {
    List<String> warnings = new ArrayList<>();
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      List<PageData> pages = collect(doc);
      Layout fallback = null;
      String headerText = "";
      for (int p = 0; p < pages.size(); p++) {
        PageData page = pages.get(p);
        raw.append(page.text).append('\n');
        Layout layout = detectLayout(page);
        if (layout == null) {
          layout = fallback;
        } else {
          fallback = layout;
        }
        if (layout == null) {
          continue;
        }
        page.layout = layout;
        if (p == 0) {
          headerText = headerRegionText(page);
          fillHeader(headerText, page.text, header);
          if (header.getAccountNo() == null || header.getAccountHolder() == null
            || header.getBankName() == null) {
            // 账号/户名常以较大字号打印在表格之上，坐标重建时会被当作装饰文字剔除，
            // 表头区域取不到时，退回到表格区之前的抬头原文再补一次
            String prelude = preludeText(page.text);
            fillHeader(prelude, prelude, header);
          }
        }
        transactions.addAll(extractPage(page, warnings));
      }
    }

    Counters counters = new Counters();
    finalizeTransactions(transactions, counters, warnings);
    fillHeaderDates(header, transactions);
    if (header.getCurrency() == null) {
      header.setCurrency("人民币");
    }
    if (header.getBankName() == null) {
      // 无法确认就不编造银行名，交给上层按用户选择/编码展示
      header.setBankName(null);
    }

    StatementSummary summary = buildSummary(transactions);
    dto.setHeader(header);
    dto.setTransactions(transactions);
    dto.setSummary(summary);
    dto.setRawOcrText(raw.toString());

    String declaredMismatch = declaredTotalsMismatch(raw.toString(), summary, warnings);
    return assess(dto, warnings, counters, transactions.size() > 0, declaredMismatch);
  }

  /**
   * 部分流水会在表头/表尾声明「收入总金额/支出总金额」。金额勾稽对不上时，说明列识别或行切割
   * 有问题，这种结果必须拒绝入库，不能把错行静默写进数据库。
   */
  private static String declaredTotalsMismatch(String text, StatementSummary summary,
                                               List<String> warnings) {
    if (text == null || text.isEmpty()) {
      return null;
    }
    BigDecimal declaredIncome = declaredTotal(text, "收入");
    BigDecimal declaredExpense = declaredTotal(text, "支出");
    if (declaredIncome == null && declaredExpense == null) {
      return null;
    }
    BigDecimal tolerance = new BigDecimal("0.02");
    boolean incomeOk = declaredIncome == null
      || declaredIncome.subtract(summary.getTotalIncome()).abs().compareTo(tolerance) <= 0;
    boolean expenseOk = declaredExpense == null
      || declaredExpense.subtract(summary.getTotalExpense()).abs().compareTo(tolerance) <= 0;
    if (incomeOk && expenseOk) {
      return null;
    }
    String message = "文件声明合计（收入 " + (declaredIncome == null ? "未声明" : declaredIncome)
      + "，支出 " + (declaredExpense == null ? "未声明" : declaredExpense)
      + "）与明细合计（收入 " + summary.getTotalIncome() + "，支出 " + summary.getTotalExpense()
      + "）不一致";
    warnings.add("通用解析：" + message);
    return message;
  }

  /** 取声明里的收入/支出总额；本页小计、笔数行不参与 */
  private static BigDecimal declaredTotal(String text, String keyword) {
    Pattern pattern = Pattern.compile(keyword
      + "[^\\n]{0,10}?(?:总金额|总计|合计|总额)[^0-9\\-]{0,10}(-?[\\d,]+\\.\\d{2})");
    // 表头常被抽成多个文本段（"收入总金额" 与数字分行），先去换行再匹配
    String compact = text.replaceAll("[\\r\\n]", "");
    BigDecimal found = null;
    Matcher matcher = pattern.matcher(compact);
    while (matcher.find()) {
      int from = Math.max(0, matcher.start() - 24);
      String context = compact.substring(from, matcher.end());
      if (context.contains("本页") || context.contains("笔数")) {
        continue;
      }
      try {
        found = new BigDecimal(matcher.group(1).replace(",", ""));
      } catch (NumberFormatException ignored) {
        // 忽略异常数字
      }
    }
    return found;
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
        float size = positions.get(0).getFontSizeInPt();
        for (TextPosition tp : positions) {
          x0 = Math.min(x0, tp.getXDirAdj());
          x1 = Math.max(x1, tp.getXDirAdj() + tp.getWidthDirAdj());
        }
        page.runs.add(new Run(value, x0, x1, y, size));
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
      page.lines.addAll(clusterLines(page.runs));
      // 去掉字号明显偏大的水印/标题装饰，避免混进单元格
      dropDecorativeRuns(page);
    }
    return pages;
  }

  /** 按 y 把文本段聚成视觉行，并把被字体切换拆开的相邻段合并（间隙 ≤1pt） */
  private static List<List<Run>> clusterLines(List<Run> runs) {
    List<List<Run>> lines = new ArrayList<>();
    for (Run run : runs) {
      List<Run> last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
      if (last != null && Math.abs(last.get(0).y - run.y) <= 1.6f) {
        last.add(run);
      } else {
        List<Run> line = new ArrayList<>();
        line.add(run);
        lines.add(line);
      }
    }
    List<List<Run>> merged = new ArrayList<>(lines.size());
    for (List<Run> line : lines) {
      line.sort(Comparator.comparingDouble(r -> r.x0));
      List<Run> out = new ArrayList<>();
      for (Run run : line) {
        if (!out.isEmpty() && run.x0 - out.get(out.size() - 1).x1 <= 1.0f) {
          out.set(out.size() - 1, out.get(out.size() - 1).merge(run));
        } else {
          out.add(run);
        }
      }
      merged.add(out);
    }
    return merged;
  }

  private static void dropDecorativeRuns(PageData page) {
    if (page.lines.isEmpty()) {
      return;
    }
    List<Float> sizes = new ArrayList<>();
    for (List<Run> line : page.lines) {
      for (Run run : line) {
        sizes.add(run.size);
      }
    }
    sizes.sort(Float::compare);
    float median = sizes.get(sizes.size() / 2);
    float limit = Math.max(median * 1.6f, median + 3f);
    for (List<Run> line : page.lines) {
      line.removeIf(r -> r.size > limit && !isLabelText(r.text));
    }
    // 整行都是大字号水印/标题时，移除后会留下空行，后续按 y 取首段需要跳过
    page.lines.removeIf(List::isEmpty);
  }

  private static boolean isLabelText(String text) {
    return labelField(text) != null;
  }

  // ==================== 表头与布局 ====================

  private static Layout detectLayout(PageData page) {
    int bestIndex = -1;
    int bestHits = 0;
    for (int i = 0; i < page.lines.size(); i++) {
      int hits = 0;
      for (Run run : page.lines.get(i)) {
        if (labelField(run.text) != null) {
          hits++;
        }
      }
      if (hits > bestHits) {
        bestHits = hits;
        bestIndex = i;
      }
    }
    if (bestHits < 2) {
      return null;
    }
    List<Run> headerLine = page.lines.get(bestIndex);
    List<Map.Entry<String, Float>> columns = new ArrayList<>();
    for (Run run : headerLine) {
      String field = labelField(run.text);
      if (field == null) {
        continue;
      }
      boolean exists = columns.stream().anyMatch(e -> e.getKey().equals(field));
      if (!exists) {
        columns.add(Map.entry(field, run.center()));
      }
    }
    columns.sort(Comparator.comparingDouble(Map.Entry::getValue));
    Layout layout = new Layout();
    layout.headerY = headerLine.get(0).y;
    for (Map.Entry<String, Float> column : columns) {
      layout.add(column.getKey(), column.getValue());
    }
    page.headerLine = bestIndex;
    resolveColumns(page, layout);
    addUnlabeledColumns(page, layout);
    layout.sortColumns();
    return layout;
  }

  /**
   * 表头通常不会给每一列都起名字（例如「交易网点」「日志号」），若只按已命名的列划分边界，
   * 这些没名字的列会被并到相邻列里污染金额/余额。这里按数据行的 x 分布补充“无字段名”的列，
   * 让它们自成边界并在取值时被忽略。
   */
  private static void addUnlabeledColumns(PageData page, Layout layout) {
    Map<Integer, Integer> buckets = new TreeMap<>();
    Map<Integer, Boolean> monetary = new TreeMap<>();
    for (int lineIndex = page.headerLine + 1; lineIndex < page.lines.size(); lineIndex++) {
      List<Run> line = page.lines.get(lineIndex);
      String lineText = joinText(line);
      if (SUMMARY_LINE.matcher(lineText).find() && findDate(lineText) == null) {
        continue;
      }
      for (Run run : line) {
        int bucket = Math.round(run.center() / 3f) * 3;
        buckets.merge(bucket, 1, Integer::sum);
        boolean money = moneyToken(run.text) != null;
        monetary.merge(bucket, money, (a, b) -> a || b);
      }
    }
    for (Map.Entry<Integer, Integer> entry : buckets.entrySet()) {
      if (entry.getValue() < 5) {
        continue;
      }
      float center = entry.getKey();
      boolean nearLabeled = false;
      for (float labeled : layout.centers) {
        if (Math.abs(labeled - center) <= 30f) {
          nearLabeled = true;
          break;
        }
      }
      if (nearLabeled) {
        continue;
      }
      // 疑似金额/余额的独立列不当作噪声（可能只是表头没写标签）
      if (Boolean.TRUE.equals(monetary.get(entry.getKey()))) {
        continue;
      }
      layout.add(null, center);
    }
  }

  /**
   * 表头文字可能只是近义词（如「交易时间」实际是日期列），也可能缺标签。
   * 这里按列内容把 datetime 列归为日期/时间，并在缺金额/余额列时按内容补一列。
   */
  private static void resolveColumns(PageData page, Layout layout) {
    for (int i = 0; i < layout.fields.size(); i++) {
      if (!F_DATETIME.equals(layout.fields.get(i))) {
        continue;
      }
      int withDate = 0;
      int withTime = 0;
      for (int lineIndex = page.headerLine + 1; lineIndex < page.lines.size(); lineIndex++) {
        for (Run run : page.lines.get(lineIndex)) {
          if (!layout.fields.get(i).equals(layout.fieldAt(run.center()))) {
            continue;
          }
          if (findDate(run.text) != null) {
            withDate++;
          } else if (findTime(run.text) != null) {
            withTime++;
          }
        }
      }
      layout.fields.set(i, withDate >= withTime ? F_DATE : F_TIME);
    }

    boolean hasDate = layout.fields.contains(F_DATE);
    if (!hasDate) {
      int best = -1;
      int bestHits = 0;
      for (int i = 0; i < layout.fields.size(); i++) {
        int hits = 0;
        for (int lineIndex = page.headerLine + 1; lineIndex < page.lines.size(); lineIndex++) {
          for (Run run : page.lines.get(lineIndex)) {
            if (layout.fields.get(i).equals(layout.fieldAt(run.center())) && findDate(run.text) != null) {
              hits++;
            }
          }
        }
        if (hits > bestHits) {
          bestHits = hits;
          best = i;
        }
      }
      if (best >= 0 && bestHits > 0) {
        layout.fields.set(best, F_DATE);
      }
    }

    boolean hasAmount = layout.fields.contains(F_AMOUNT)
      || layout.fields.contains(F_INCOME) || layout.fields.contains(F_EXPENSE);
    if (hasAmount && layout.fields.contains(F_BALANCE)) {
      return;
    }
    // 按内容找数字列：占比超过 60% 视为金额/余额候选
    List<Integer> numeric = new ArrayList<>();
    for (int i = 0; i < layout.fields.size(); i++) {
      String field = layout.fields.get(i);
      if (NUMERIC_FIELDS.contains(field) || F_DATE.equals(field) || F_TIME.equals(field)
        || F_DATETIME.equals(field) || F_SEQ.equals(field)) {
        continue;
      }
      int total = 0;
      int hits = 0;
      for (int lineIndex = page.headerLine + 1; lineIndex < page.lines.size(); lineIndex++) {
        for (Run run : page.lines.get(lineIndex)) {
          if (!field.equals(layout.fieldAt(run.center()))) {
            continue;
          }
          total++;
          if (moneyToken(run.text) != null) {
            hits++;
          }
        }
      }
      if (total >= 3 && hits * 10 >= total * 6) {
        numeric.add(i);
      }
    }
    if (numeric.isEmpty()) {
      return;
    }
    if (!hasAmount) {
      layout.fields.set(numeric.get(0), F_AMOUNT);
      if (!layout.fields.contains(F_BALANCE) && numeric.size() > 1) {
        layout.fields.set(numeric.get(numeric.size() - 1), F_BALANCE);
      }
    } else if (!layout.fields.contains(F_BALANCE)) {
      layout.fields.set(numeric.get(numeric.size() - 1), F_BALANCE);
    }
  }

  private static String headerRegionText(PageData page) {
    int end = page.headerLine >= 0 ? page.headerLine : Math.min(8, page.lines.size());
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < end; i++) {
      for (Run run : page.lines.get(i)) {
        sb.append(run.text).append(' ');
      }
      sb.append('\n');
    }
    return sb.toString();
  }

  /** 表格区之前的抬头原文（到第一行列名为止）：账号/户名/账期一般打印在这里 */
  private static String preludeText(String pageText) {
    if (pageText == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (String line : pageText.split("\\R")) {
      String value = line.trim();
      if (value.isEmpty()) {
        continue;
      }
      if (labelField(value) != null) {
        break;
      }
      sb.append(value).append('\n');
    }
    return sb.toString();
  }

  // ==================== 明细行 ====================

  private static List<TransactionDTO> extractPage(PageData page, List<String> warnings) {
    Layout layout = page.layout;
    int dateColumn = layout.indexOf(F_DATE);
    if (dateColumn < 0) {
      return List.of();
    }
    List<TransactionDTO> result = new ArrayList<>();
    LocalDate[] lastDate = {null};
    Integer defaultYear = null;
    // 后续页可能不重复页眉：此时沿用上一页的列布局，并按页眉 y 坐标跳过页头区域
    int startIndex = page.headerLine + 1;
    if (page.headerLine < 0) {
      startIndex = 0;
      while (startIndex < page.lines.size()
        && page.lines.get(startIndex).get(0).y <= layout.headerY + 2f) {
        startIndex++;
      }
    }
    // 先标出所有行锚点：只有日期列出现日期的行才是一笔的开头
    List<Integer> anchors = new ArrayList<>();
    int tableEnd = page.lines.size();
    for (int i = startIndex; i < page.lines.size(); i++) {
      List<Run> line = page.lines.get(i);
      if (line.isEmpty()) {
        continue;
      }
      String lineText = joinText(line);
      if (SUMMARY_LINE.matcher(lineText).find() && findDate(lineText) == null) {
        tableEnd = i;
        break;
      }
      if (isAnchorLine(line, layout, dateColumn)) {
        anchors.add(i);
      }
    }
    // 长账号等单元格被排版拆到锚点行上下几 pt 时，碎片行应归入紧随其后的这笔；
    // 否则会被当成上一笔的续行，把两段账号拼成一串（如 6251680800347009 + 621799610012909035）
    int[] starts = new int[anchors.size()];
    for (int a = 0; a < anchors.size(); a++) {
      int anchorIndex = anchors.get(a);
      float anchorY = page.lines.get(anchorIndex).get(0).y;
      int limit = a == 0 ? startIndex : anchors.get(a - 1) + 1;
      int start = anchorIndex;
      for (int k = anchorIndex - 1; k >= limit; k--) {
        List<Run> prev = page.lines.get(k);
        if (prev.isEmpty() || isAnchorLine(prev, layout, dateColumn)) {
          break;
        }
        if (anchorY - prev.get(0).y > PRE_ANCHOR_FRAGMENT_GAP) {
          break;
        }
        start = k;
      }
      starts[a] = start;
    }
    for (int a = 0; a < anchors.size(); a++) {
      int anchorIndex = anchors.get(a);
      int start = starts[a];
      int end = a + 1 < anchors.size() ? starts[a + 1] : tableEnd;
      if (end <= anchorIndex) {
        end = anchorIndex + 1;
      }
      Map<String, String> cells = new LinkedHashMap<>();
      StringBuilder extra = new StringBuilder();
      collectCells(page.lines.get(anchorIndex), layout, cells, extra, false);
      for (int i = start; i < end; i++) {
        if (i != anchorIndex) {
          collectCells(page.lines.get(i), layout, cells, extra, true);
        }
      }
      if (defaultYear == null) {
        LocalDate d = findDate(cell(cells, F_DATE));
        if (d == null) {
          d = findDate(cell(cells, F_DATETIME));
        }
        if (d != null) {
          defaultYear = d.getYear();
        }
        if (defaultYear == null) {
          defaultYear = pageYear(page);
        }
      }
      TransactionDTO tx = buildTransaction(cells, extra.toString(), defaultYear, lastDate);
      if (tx != null) {
        result.add(tx);
      }
    }
    return result;
  }

  private static Integer pageYear(PageData page) {
    for (List<Run> line : page.lines) {
      for (Run run : line) {
        LocalDate date = findDate(run.text);
        if (date != null) {
          return date.getYear();
        }
      }
    }
    return null;
  }

  private static boolean isAnchorLine(List<Run> line, Layout layout, int dateColumn) {
    for (Run run : line) {
      if (!layout.fields.get(dateColumn).equals(layout.fieldAt(run.center()))
        && !layout.fields.get(dateColumn).equals(layout.fieldAt(run.x0 + 0.5f))) {
        continue;
      }
      if (findDate(run.text) != null) {
        return true;
      }
    }
    return false;
  }

  private static void collectCells(List<Run> line, Layout layout, Map<String, String> cells,
                                   StringBuilder extra, boolean continuation) {
    for (Run run : line) {
      String field = continuation
        ? layout.fieldAt(run.x0 + 0.5f)
        : layout.fieldAt(run.center());
      if (field == null) {
        continue;
      }
      if (continuation) {
        // 续行只接收「当前行还没取到的值」：日期列里出现的时刻、以及空的金额/余额列，
        // 避免把折行的文字或下一笔的数字串进已有单元格
        if (F_DATE.equals(field) || F_DATETIME.equals(field)) {
          if (findDate(run.text) == null && findTime(run.text) != null
            && cell(cells, F_TIME).isEmpty()) {
            cells.put(F_TIME, run.text);
          }
          continue;
        }
        if (NUMERIC_FIELDS.contains(field)) {
          List<String> tokens = moneyTokens(run.text);
          if (tokens.size() >= 2) {
            distributeNumeric(layout, cells, run, tokens);
          } else if (tokens.size() == 1 && cell(cells, field).isEmpty()) {
            cells.put(field, tokens.get(0));
          }
          continue;
        }
        if (!CONTINUATION_FIELDS.contains(field)) {
          appendExtra(extra, run.text);
          continue;
        }
      }
      if (!continuation && NUMERIC_FIELDS.contains(field)) {
        // PDF 里金额和余额常被抽成一段文本（"-600,000.00 2,191,066.18"），按列位置拆开
        List<String> tokens = moneyTokens(run.text);
        if (tokens.size() >= 2) {
          distributeNumeric(layout, cells, run, tokens);
          continue;
        }
      }
      String old = cells.get(field);
      boolean numeric = NUMERIC_FIELDS.contains(field);
      if (old == null || old.isEmpty()) {
        cells.put(field, run.text);
      } else if (numeric) {
        // 已带小数的数字后面又跟纯整数，通常是相邻的无名数字列，不能拼接
        if (old.contains(".") && run.text.matches("\\d+")) {
          continue;
        }
        cells.put(field, old + run.text);
      } else {
        cells.put(field, old + " " + run.text);
      }
    }
  }

  /** 把一段同时包含金额与余额的文本按列中心分配到对应的数字列 */
  private static void distributeNumeric(Layout layout, Map<String, String> cells, Run run,
                                        List<String> tokens) {
    int tokenIndex = 0;
    for (int i = 0; i < layout.fields.size() && tokenIndex < tokens.size(); i++) {
      String field = layout.fields.get(i);
      if (field == null || !NUMERIC_FIELDS.contains(field)) {
        continue;
      }
      float center = layout.centers.get(i);
      if (center < run.x0 - 6f || center > run.x1 + 6f) {
        continue;
      }
      if (!cell(cells, field).isEmpty()) {
        continue;
      }
      cells.put(field, tokens.get(tokenIndex++));
    }
  }

  private static void appendExtra(StringBuilder extra, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    if (extra.length() > 0) {
      extra.append(' ');
    }
    extra.append(text.trim());
  }

  private static String joinText(List<Run> line) {
    StringBuilder sb = new StringBuilder();
    for (Run run : line) {
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(run.text);
    }
    return sb.toString();
  }

  // ==================== 单笔交易 ====================

  private static TransactionDTO buildTransaction(Map<String, String> cells, String extra,
                                                 Integer defaultYear, LocalDate[] lastDate) {
    String dateText = firstNonBlank(cells.get(F_DATE), cells.get(F_DATETIME), cells.get(F_TIME));
    LocalDate date = findDate(dateText);
    if (date == null) {
      date = findDate(joinValues(cells));
    }
    if (date == null && defaultYear != null) {
      date = findMonthDay(joinValues(cells), defaultYear);
    }

    BigDecimal income = moneyCell(cells.get(F_INCOME));
    BigDecimal expense = moneyCell(cells.get(F_EXPENSE));
    BigDecimal amount = moneyCell(cells.get(F_AMOUNT));
    BigDecimal balance = moneyCell(cells.get(F_BALANCE));
    if (amount == null && income == null && expense == null && balance == null) {
      return null;
    }
    if (date == null && amount == null && balance == null) {
      return null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    if (date != null) {
      lastDate[0] = date;
    }

    if (income != null || expense != null) {
      // 收/支两列都存在时，0.00 只是占位，取非零的一列定方向
      BigDecimal inc = income == null ? BigDecimal.ZERO : income;
      BigDecimal exp = expense == null ? BigDecimal.ZERO : expense;
      amount = inc.signum() != 0 ? inc.abs() : exp.abs().negate();
      tx.setAmountSignExplicit(true);
    } else if (amount != null) {
      tx.setAmountSignExplicit(hasExplicitSign(cells.get(F_AMOUNT)));
    }
    tx.setAmount(amount);
    tx.setBalance(balance);

    String timeText = firstNonBlank(cells.get(F_TIME), cells.get(F_DATETIME), cells.get(F_DATE));
    String time = findTime(timeText);
    if (time != null) {
      tx.setTransTime(time);
      if (date != null) {
        try {
          tx.setTransDateTime(LocalDateTime.of(date, LocalTime.parse(time)));
        } catch (Exception ignored) {
          // 时间格式异常时只保留日期
        }
      }
    }
    if (tx.getTransDateTime() == null && date != null) {
      tx.setTransDateTime(date.atStartOfDay());
    }

    String direction = normalizeDirection(cells.get(F_DIRECTION));
    if (direction != null) {
      if (amount != null && !Boolean.TRUE.equals(tx.getAmountSignExplicit())) {
        boolean negative = "出".equals(direction);
        tx.setAmount(negative ? amount.abs().negate() : amount.abs());
        tx.setAmountSignExplicit(true);
      }
      tx.setDirection(direction);
      tx.setRawDirection(direction);
    }

    String rawParty = cell(cells, F_CP_ACCOUNT);
    String account = cleanAccount(rawParty);
    String name = blankToNull(cell(cells, F_CP_NAME));
    // 建行个人明细把「账号/户名」放在同一列（如 450501...9688/广西南宁市...），拆成账号与户名
    if (name == null && rawParty != null && !rawParty.isBlank()) {
      name = partyNameOf(rawParty);
    }
    String leftover = extra == null ? "" : extra.trim();
    if ((name == null || account == null) && !leftover.isEmpty()) {
      Matcher party = PARTY.matcher(leftover);
      if (party.matches()) {
        if (account == null) {
          account = party.group(1);
        }
        if (name == null && !party.group(2).isBlank()) {
          name = party.group(2).trim();
        }
      } else if (name == null) {
        name = leftover;
      }
    }
    if (name != null && account != null && !account.isEmpty() && name.startsWith(account)) {
      name = name.substring(account.length()).trim();
    }
    tx.setCounterpartyAccount(account);
    tx.setCounterpartyName(name);

    tx.setSummary(blankToNull(cell(cells, F_SUMMARY)));
    tx.setRemark(blankToNull(cell(cells, F_REMARK)));
    tx.setPurpose(blankToNull(cell(cells, F_PURPOSE)));
    tx.setChannel(blankToNull(cell(cells, F_CHANNEL)));

    String seq = cell(cells, F_SEQ);
    if (seq != null && seq.matches("\\d{1,7}")) {
      try {
        tx.setSeqNo(Integer.parseInt(seq));
      } catch (NumberFormatException ignored) {
        // 序号过长时忽略
      }
    }
    if (tx.getSummary() == null && tx.getRemark() == null) {
      String ref = blankToNull(cell(cells, F_REF));
      if (ref != null) {
        tx.setRemark("流水号:" + ref);
      }
    }
    return tx;
  }

  // ==================== 收尾：补符号、补金额、余额勾稽 ====================

  private static void finalizeTransactions(List<TransactionDTO> txs, Counters counters,
                                           List<String> warnings) {
    if (txs.isEmpty()) {
      return;
    }
    LocalDate lastDate = null;
    int seq = 0;
    for (TransactionDTO tx : txs) {
      seq++;
      if (tx.getSeqNo() == null) {
        tx.setSeqNo(seq);
      }
      if (tx.getTransDate() == null) {
        if (lastDate != null) {
          tx.setTransDate(lastDate);
          counters.dateMissing++;
          if (tx.getTransTime() != null) {
            try {
              tx.setTransDateTime(LocalDateTime.of(lastDate, LocalTime.parse(tx.getTransTime())));
            } catch (Exception ignored) {
              // 时间非法时保留原值
            }
          }
        }
      } else {
        lastDate = tx.getTransDate();
      }
      if (tx.getTransTime() == null) {
        counters.dateOnly++;
      }
    }

    boolean descending = isDescending(txs);
    BigDecimal tolerance = new BigDecimal("0.01");
    int broken = 0;
    for (int i = 0; i < txs.size(); i++) {
      TransactionDTO tx = txs.get(i);
      BigDecimal balance = tx.getBalance();
      BigDecimal neighbor = null;
      if (descending) {
        if (i + 1 < txs.size()) {
          neighbor = txs.get(i + 1).getBalance();
        }
      } else if (i > 0) {
        neighbor = txs.get(i - 1).getBalance();
      }

      // 金额缺失（或识别成 0 但余额发生了变化）时按相邻余额差额反推
      boolean amountMissing = tx.getAmount() == null
        || (tx.getAmount().signum() == 0 && balance != null && neighbor != null
        && balance.subtract(neighbor).abs().compareTo(tolerance) > 0);
      if (amountMissing) {
        counters.amountMissing++;
        if (balance != null && neighbor != null) {
          tx.setAmount(balance.subtract(neighbor));
          tx.setAmountSignExplicit(false);
          counters.amountDerived++;
        }
      }
      BigDecimal amount = tx.getAmount();
      if (amount == null) {
        continue;
      }
      // 金额没有显式符号时，用与相邻余额的差值判定方向
      if (!Boolean.TRUE.equals(tx.getAmountSignExplicit()) && balance != null && neighbor != null) {
        BigDecimal abs = amount.abs();
        if (neighbor.add(abs).subtract(balance).abs().compareTo(tolerance) <= 0) {
          tx.setAmount(abs);
        } else if (neighbor.subtract(abs).subtract(balance).abs().compareTo(tolerance) <= 0) {
          tx.setAmount(abs.negate());
        }
      }
      tx.setDirection(tx.getAmount().signum() > 0 ? "入" : tx.getAmount().signum() < 0 ? "出" : null);
    }

    // OCR 漏识别金额/余额的行：按前后余额关系补齐，避免整行丢失或串位
    repairGaps(txs);

    for (int i = 1; i < txs.size(); i++) {
      TransactionDTO prev = txs.get(i - 1);
      TransactionDTO current = txs.get(i);
      if (prev.getBalance() == null || current.getBalance() == null
        || prev.getAmount() == null || current.getAmount() == null) {
        continue;
      }
      BigDecimal forward = prev.getBalance().add(current.getAmount());
      BigDecimal backward = prev.getBalance().subtract(prev.getAmount());
      boolean ok = forward.subtract(current.getBalance()).abs().compareTo(tolerance) <= 0
        || backward.subtract(current.getBalance()).abs().compareTo(tolerance) <= 0;
      if (!ok) {
        broken++;
      }
    }

    if (counters.dateMissing > 0) {
      warnings.add("通用解析：有 " + counters.dateMissing + " 笔未直接识别到日期，已按上一笔日期填充，请核对");
    }
    if (counters.amountMissing > 0) {
      warnings.add("通用解析：有 " + counters.amountMissing + " 笔未直接识别到金额，其中 "
        + counters.amountDerived + " 笔按相邻余额差额反推");
    }
    if (broken > 0) {
      warnings.add("通用解析：余额勾稽有 " + broken + " 处不连续（共 " + txs.size()
        + " 笔），可能存在漏行、错行或金额识别错误，请重点核对");
    }
  }

  /**
   * 修补 OCR 缺失的金额/余额（仅按时间升序的流水）：
   * <ol>
   *   <li>金额与余额都缺失：用「下一笔余额 - 下一笔金额 - 上一笔余额」反推本笔金额；</li>
   *   <li>仅余额缺失：按「上一笔余额 + 本笔金额」补齐，保持逐笔勾稽不断点。</li>
   * </ol>
   */
  private static void repairGaps(List<TransactionDTO> txs) {
    if (txs.size() < 3 || isDescending(txs)) {
      return;
    }
    for (int i = 1; i + 1 < txs.size(); i++) {
      TransactionDTO tx = txs.get(i);
      boolean amountUnknown = tx.getAmount() == null || tx.getAmount().signum() == 0;
      if (tx.getBalance() != null || !amountUnknown) {
        continue;
      }
      TransactionDTO prev = txs.get(i - 1);
      TransactionDTO next = txs.get(i + 1);
      if (prev.getBalance() == null || next.getBalance() == null || next.getAmount() == null) {
        continue;
      }
      BigDecimal amount = next.getBalance().subtract(next.getAmount()).subtract(prev.getBalance());
      tx.setAmount(amount);
      tx.setAmountSignExplicit(true);
      if (amount.signum() != 0) {
        tx.setDirection(amount.signum() > 0 ? "入" : "出");
        if (tx.getRawDirection() == null) {
          tx.setRawDirection(tx.getDirection());
        }
      }
      if (tx.getTransDateTime() == null && tx.getTransDate() != null) {
        tx.setTransDateTime(tx.getTransDate().atStartOfDay());
      }
    }
    for (int i = 1; i < txs.size(); i++) {
      TransactionDTO tx = txs.get(i);
      TransactionDTO prev = txs.get(i - 1);
      if (tx.getBalance() == null && tx.getAmount() != null && prev.getBalance() != null) {
        tx.setBalance(prev.getBalance().add(tx.getAmount()));
      }
    }
  }

  private static boolean isDescending(List<TransactionDTO> txs) {
    LocalDate first = null;
    LocalDate last = null;
    for (TransactionDTO tx : txs) {
      if (tx.getTransDate() == null) {
        continue;
      }
      if (first == null) {
        first = tx.getTransDate();
      }
      last = tx.getTransDate();
    }
    return first != null && last != null && first.isAfter(last);
  }

  private static StatementSummary buildSummary(List<TransactionDTO> txs) {
    StatementSummary summary = new StatementSummary();
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    for (TransactionDTO tx : txs) {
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
    return summary;
  }

  private static void fillHeaderDates(StatementHeader header, List<TransactionDTO> txs) {
    LocalDate min = null;
    LocalDate max = null;
    for (TransactionDTO tx : txs) {
      LocalDate date = tx.getTransDate();
      if (date == null) {
        continue;
      }
      if (min == null || date.isBefore(min)) {
        min = date;
      }
      if (max == null || date.isAfter(max)) {
        max = date;
      }
    }
    if (header.getStartDate() == null) {
      header.setStartDate(min);
    }
    if (header.getEndDate() == null) {
      header.setEndDate(max);
    }
  }

  // ==================== 表头 ====================

  private static void fillHeader(String headerText, String pageText, StatementHeader header) {
    String source = headerText == null || headerText.isBlank() ? pageText : headerText;
    if (source == null) {
      return;
    }
    Matcher bank = BANK_NAME.matcher(source);
    if (bank.find()) {
      header.setBankName(bank.group(1));
    }
    Matcher account = ACCOUNT.matcher(source);
    if (account.find()) {
      String value = account.group(1).replaceAll("[\\s\\u00A0\\u3000]", "").trim();
      // 农行对公账号带「20-」地区前缀
      value = value.replaceFirst("^\\d{2}-(?=\\d{13,}$)", "");
      header.setAccountNo(value);
    }
    if (header.getAccountNo() == null || header.getAccountNo().length() < 8) {
      // 账号在版面上被折行拆开时，退化为找一段连续长数字
      Matcher digits = Pattern.compile("(?<!\\d)(\\d{13,25})(?!\\d)").matcher(source);
      if (digits.find()) {
        header.setAccountNo(digits.group(1));
      }
    }
    Matcher holder = HOLDER.matcher(source);
    if (holder.find()) {
      String name = sanitizeHolder(holder.group(1));
      if (name != null) {
        // 单位名称折行时补上「有限公司/股份有限公司」等后缀
        Matcher suffix = Pattern.compile(Pattern.quote(name)
          + "\\s*(股份有限公司|有限责任公司|有限公司)").matcher(source);
        if (suffix.find()) {
          name = name + suffix.group(1);
        }
      }
      header.setAccountHolder(name);
    }
    Matcher currency = CURRENCY.matcher(source);
    if (currency.find()) {
      header.setCurrency(currency.group(1));
    }
    Matcher label = DATE_RANGE_LABEL.matcher(source);
    if (!label.find()) {
      return;
    }
    Matcher range = DATE_RANGE.matcher(label.group(1));
    if (range.find()) {
      LocalDate start = toDate(range.group(1), range.group(2), range.group(3));
      LocalDate end = toDate(range.group(4), range.group(5), range.group(6));
      if (start != null && end != null && !start.isAfter(end)) {
        header.setStartDate(start);
        header.setEndDate(end);
      }
    }
  }

  private static String sanitizeHolder(String value) {
    if (value == null) {
      return null;
    }
    String holder = value.trim();
    int cut = holder.indexOf('：');
    if (cut < 0) {
      cut = holder.indexOf(':');
    }
    if (cut > 0) {
      holder = holder.substring(0, cut);
    }
    holder = holder.replaceAll(
      "(序号|币种|币别|账号|卡号|账户|日期|账期|起止|起始|截止|开户行|开户网点|开户日期|网点|客户号).*$", "").trim();
    // OCR 把「账号」折行成「账/号」时，户名尾部会多出一个「账」字
    if (holder.length() > 4) {
      holder = holder.replaceAll("[账帐]$", "").trim();
    }
    return holder.isEmpty() ? null : holder;
  }

  // ==================== OCR（扫描件/图片） ====================

  public static Result parseOcr(JSONArray pages) {
    List<String> warnings = new ArrayList<>();
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    String firstPageText = null;
    for (int p = 0; p < pages.length(); p++) {
      JSONObject page = pages.optJSONObject(p);
      if (page == null) {
        continue;
      }
      String pageText = ocrPageText(page);
      if (pageText == null) {
        pageText = "";
      }
      raw.append(pageText).append('\n');
      if (p == 0) {
        firstPageText = pageText;
      }
      transactions.addAll(parseOcrTables(page, raw));
    }
    if (firstPageText != null) {
      fillHeader(firstPageText, firstPageText, header);
    }

    Counters counters = new Counters();
    finalizeTransactions(transactions, counters, warnings);
    fillHeaderDates(header, transactions);
    if (header.getCurrency() == null) {
      header.setCurrency("人民币");
    }
    dto.setHeader(header);
    dto.setTransactions(transactions);
    dto.setSummary(buildSummary(transactions));
    dto.setRawOcrText(raw.toString());
    String declaredMismatch = declaredTotalsMismatch(raw.toString(), dto.getSummary(), warnings);
    return assess(dto, warnings, counters, transactions.size() > 0, declaredMismatch);
  }

  private static String ocrPageText(JSONObject page) {
    StringBuilder sb = new StringBuilder();
    JSONArray words = page.optJSONArray("words_result");
    if (words != null) {
      for (int i = 0; i < words.length(); i++) {
        String w = words.optJSONObject(i) == null ? "" : words.getJSONObject(i).optString("words", "");
        if (!w.isBlank()) {
          sb.append(w.trim()).append('\n');
        }
      }
    }
    JSONArray general = page.optJSONArray("general_words_result");
    if (general != null) {
      for (int i = 0; i < general.length(); i++) {
        String w = general.optString(i, "");
        if (!w.isBlank()) {
          sb.append(w.trim()).append('\n');
        }
      }
    }
    return sb.toString();
  }

  private static List<TransactionDTO> parseOcrTables(JSONObject page, StringBuilder raw) {
    List<TransactionDTO> result = new ArrayList<>();
    JSONArray tables = page.optJSONArray("tables_result");
    if (tables == null) {
      return result;
    }
    for (int t = 0; t < tables.length(); t++) {
      JSONObject table = tables.optJSONObject(t);
      if (table == null) {
        continue;
      }
      TreeMap<Integer, TreeMap<Integer, String>> rows = ocrRows(table.optJSONArray("body"));
      if (rows.isEmpty()) {
        continue;
      }
      int headerRow = -1;
      Map<Integer, String> columns = new LinkedHashMap<>();
      for (Integer rowIndex : rows.keySet()) {
        Map<Integer, String> line = rows.get(rowIndex);
        Map<Integer, String> found = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> cell : line.entrySet()) {
          String field = labelField(cell.getValue());
          if (field != null && !found.containsValue(field)) {
            found.put(cell.getKey(), field);
          }
        }
        if (found.size() >= 2) {
          headerRow = rowIndex;
          columns = found;
          break;
        }
      }
      if (headerRow < 0) {
        continue;
      }
      int dateColumn = columns.entrySet().stream()
        .filter(e -> F_DATE.equals(e.getValue()) || F_DATETIME.equals(e.getValue())
          || F_TIME.equals(e.getValue()))
        .mapToInt(Map.Entry::getKey)
        .findFirst()
        .orElse(-1);
      LocalDate[] lastDate = {null};
      Integer defaultYear = null;
      for (Map.Entry<Integer, TreeMap<Integer, String>> row : rows.tailMap(headerRow, false).entrySet()) {
        Map<Integer, String> line = row.getValue();
        String joined = String.join(" ", line.values());
        if (SUMMARY_LINE.matcher(joined).find() && findDate(joined) == null) {
          break;
        }
        Map<String, String> cells = new LinkedHashMap<>();
        StringBuilder extra = new StringBuilder();
        for (Map.Entry<Integer, String> cell : line.entrySet()) {
          String field = columns.get(cell.getKey());
          if (field == null) {
            appendExtra(extra, cell.getValue());
            continue;
          }
          String old = cells.get(field);
          boolean numeric = NUMERIC_FIELDS.contains(field);
          if (old == null || old.isEmpty()) {
            cells.put(field, cell.getValue());
          } else if (numeric) {
            cells.put(field, old + cell.getValue());
          } else {
            cells.put(field, old + " " + cell.getValue());
          }
        }
        String dateText = dateColumn >= 0 ? line.getOrDefault(dateColumn, "") : "";
        if (findDate(dateText) == null) {
          findDateInCells(line, cells);
        }
        if (defaultYear == null) {
          LocalDate d = findDate(cell(cells, F_DATE));
          if (d != null) {
            defaultYear = d.getYear();
          }
        }
        TransactionDTO tx = buildTransaction(cells, extra.toString(), defaultYear, lastDate);
        if (tx != null) {
          result.add(tx);
        }
      }
      raw.append("[OCR表格 ").append(t + 1).append(" 行数=").append(rows.size()).append("]\n");
    }
    return result;
  }

  /** 表格 OCR 的日期列可能没被表头标注：把任一带日期的单元格补成日期列 */
  private static void findDateInCells(Map<Integer, String> line, Map<String, String> cells) {
    if (cells.containsKey(F_DATE)) {
      return;
    }
    for (Map.Entry<Integer, String> cell : line.entrySet()) {
      if (findDate(cell.getValue()) != null) {
        cells.put(F_DATE, cell.getValue());
        return;
      }
    }
  }

  private static TreeMap<Integer, TreeMap<Integer, String>> ocrRows(JSONArray body) {
    TreeMap<Integer, TreeMap<Integer, String>> rows = new TreeMap<>();
    if (body == null) {
      return rows;
    }
    int fallbackRow = 0;
    for (int i = 0; i < body.length(); i++) {
      JSONObject cell = body.optJSONObject(i);
      if (cell == null) {
        continue;
      }
      String text = cell.optString("words", "").trim();
      if (text.isEmpty()) {
        continue;
      }
      int row = cell.optInt("row_start", fallbackRow);
      int col = cell.optInt("col_start", 0);
      fallbackRow = row;
      rows.computeIfAbsent(row, k -> new TreeMap<>()).put(col, text);
    }
    return rows;
  }

  // ==================== 结果可靠性 ====================

  private static Result assess(BankStatementDTO dto, List<String> warnings, Counters counters,
                               boolean parsedAny, String declaredMismatch) {
    List<TransactionDTO> txs = dto.getTransactions();
    if (txs.isEmpty()) {
      return new Result(dto, warnings, false, "未识别到明细行（表头/日期列定位失败）");
    }
    StatementHeader header = dto.getHeader();
    if (header.getAccountNo() == null) {
      warnings.add("通用解析：未能识别账号，请核对或手动补充");
    }
    if (header.getAccountHolder() == null) {
      warnings.add("通用解析：未能识别户名，请核对或手动补充");
    }
    long withAmount = txs.stream().filter(t -> t.getAmount() != null).count();
    long withDate = txs.stream().filter(t -> t.getTransDate() != null).count();
    long withBalance = txs.stream().filter(t -> t.getBalance() != null).count();
    int total = txs.size();
    if (withBalance == 0) {
      warnings.add("通用解析：未识别到余额列，无法做余额勾稽校验，金额与方向请人工核对");
    }
    if (txs.stream().noneMatch(
      t -> t.getCounterpartyName() != null || t.getCounterpartyAccount() != null)) {
      warnings.add("通用解析：未识别到对方账号/对方户名列，对方信息可能缺失");
    }
    boolean dateOk = withDate * 10 >= total * 9;
    boolean amountOk = withAmount * 10 >= total * 9;
    if (!dateOk) {
      warnings.add("通用解析：仅 " + withDate + "/" + total + " 笔识别到日期，结果可能不可靠");
    }
    if (!amountOk) {
      warnings.add("通用解析：仅 " + withAmount + "/" + total + " 笔识别到金额，结果可能不可靠");
    }
    // 余额勾稽失败比例过大视为不可信：宁可报错，也不静默入库错误数据
    boolean balanceSane = true;
    if (withBalance > 0 && total > 2) {
      long breaks = 0;
      for (int i = 1; i < total; i++) {
        TransactionDTO prev = txs.get(i - 1);
        TransactionDTO current = txs.get(i);
        if (prev.getBalance() == null || current.getBalance() == null
          || prev.getAmount() == null || current.getAmount() == null) {
          continue;
        }
        BigDecimal forward = prev.getBalance().add(current.getAmount());
        BigDecimal backward = prev.getBalance().subtract(prev.getAmount());
        boolean ok = forward.subtract(current.getBalance()).abs()
          .compareTo(new BigDecimal("0.01")) <= 0
          || backward.subtract(current.getBalance()).abs()
          .compareTo(new BigDecimal("0.01")) <= 0;
        if (!ok) {
          breaks++;
        }
      }
      // 余额勾稽失败比例过大视为不可信：宁可报错，也不静默入库错误数据
      balanceSane = breaks <= Math.max(1, total / 50);
      if (!balanceSane) {
        return new Result(dto, warnings, false,
          "余额勾稽连续率过低（" + breaks + "/" + (total - 1) + " 处断裂），列识别可能错位");
      }
    }
    if (declaredMismatch != null) {
      // 文件自己声明的合计都对不上，说明列识别/行切割有问题，不能入库
      return new Result(dto, warnings, false, declaredMismatch);
    }
    boolean acceptable = parsedAny && dateOk && amountOk && balanceSane;
    return new Result(dto, warnings, acceptable, acceptable ? null : "字段识别完整度不足");
  }

  // ==================== 文本工具 ====================

  private static String labelField(String text) {
    String key = normalizeLabel(text);
    if (key.isEmpty()) {
      return null;
    }
    String direct = LABELS.get(key);
    if (direct != null) {
      return direct;
    }
    String best = null;
    int bestLength = 0;
    for (Map.Entry<String, String> entry : LABELS.entrySet()) {
      if (key.startsWith(entry.getKey()) && entry.getKey().length() > bestLength) {
        best = entry.getValue();
        bestLength = entry.getKey().length();
      }
    }
    return bestLength >= 2 ? best : null;
  }

  private static String normalizeLabel(String text) {
    if (text == null) {
      return "";
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]", "")
      .replaceAll("[（(][^）)]*[）)]", "")
      .replaceAll("[/／:：*]", "")
      .replaceAll("(人民币)?元$", "");
    return value.trim();
  }

  static LocalDate findDate(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    Matcher m = DATE_FULL.matcher(text);
    while (m.find()) {
      try {
        return LocalDate.of(Integer.parseInt(m.group(1)),
          Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
      } catch (Exception ignored) {
        // 继续找下一个候选
      }
    }
    return null;
  }

  private static LocalDate findMonthDay(String text, int defaultYear) {
    if (text == null || text.isBlank()) {
      return null;
    }
    Matcher m = DATE_MONTH_DAY.matcher(text);
    while (m.find()) {
      try {
        return LocalDate.of(defaultYear, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
      } catch (Exception ignored) {
        // 继续找下一个候选
      }
    }
    return null;
  }

  static String findTime(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    Matcher full = TIME_PATTERN.matcher(text);
    if (full.find()) {
      return String.format("%02d:%02d:%02d", Integer.parseInt(full.group(1)),
        Integer.parseInt(full.group(2)), Integer.parseInt(full.group(3)));
    }
    String withoutDate = DATE_FULL.matcher(text).replaceAll(" ");
    Matcher compact = TIME_COMPACT.matcher(withoutDate);
    while (compact.find()) {
      int hour = Integer.parseInt(compact.group(1));
      int minute = Integer.parseInt(compact.group(2));
      int second = Integer.parseInt(compact.group(3));
      if (hour < 24 && minute < 60 && second < 60) {
        return String.format("%02d:%02d:%02d", hour, minute, second);
      }
    }
    return null;
  }

  private static BigDecimal moneyCell(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]", "")
      .replace("¥", "").replace("￥", "").replace("元", "");
    boolean negative = false;
    if (value.startsWith("(") && value.endsWith(")")) {
      negative = true;
      value = value.substring(1, value.length() - 1);
    }
    value = value.replaceAll("[^0-9,.+\\-]", "");
    // OCR 常在金额尾部粘上小数点/减号/逗号（如 13,000.00- 、64,692.88, ），去掉尾部杂符再解析
    value = value.replaceAll("[.,\\-+]+$", "");
    if (value.isEmpty()) {
      return null;
    }
    if (value.startsWith("-")) {
      negative = true;
      value = value.substring(1);
    }
    if (value.startsWith("+")) {
      value = value.substring(1);
    }
    // 同一单元格粘了两段金额（如「100,000.00 0.00」，多出来的通常是相邻列的 0.00）：
    // 只有一段非零时直接取该段，避免拼成 100,000,000.00 这类放大 1000 倍的金额
    List<BigDecimal> glued = new ArrayList<>();
    for (String token : moneyTokens(text)) {
      BigDecimal parsed = parseAmount(token.replaceAll("[.,\\-+]+$", ""), false);
      if (parsed != null) {
        glued.add(parsed);
      }
    }
    if (glued.size() > 1) {
      List<BigDecimal> nonZero = glued.stream().filter(v -> v.signum() != 0).toList();
      if (nonZero.size() == 1) {
        BigDecimal only = nonZero.get(0);
        return negative ? only.abs().negate() : only;
      }
    }
    BigDecimal amount = parseAmount(value, negative);
    return amount;
  }

  /** 解析单段金额（不含「多段粘连」逻辑，避免金额单元格里再套金额单元格） */
  private static BigDecimal parseAmount(String value, boolean negative) {
    // OCR 把小数点识别成逗号（如 52,548,00）：末尾两位前面的逗号按小数点处理
    int lastComma = value.lastIndexOf(',');
    if (lastComma > 0 && value.length() - lastComma == 3
      && value.substring(lastComma + 1).matches("\\d{2}")
      && (value.substring(0, lastComma).matches("\\d{1,3}(?:,\\d{3})+")
      || value.substring(0, lastComma).matches("\\d{4,}"))) {
      value = value.substring(0, lastComma).replace(",", "") + "." + value.substring(lastComma + 1);
    }
    if (value.matches("\\d[\\d,]*\\.\\d{3,}")) {
      // 小数位被多识别一位（如 500,000.000），按两位小数截取
      value = value.substring(0, value.indexOf('.') + 3);
    }
    if (!value.matches("\\d[\\d,]*(?:\\.\\d{1,2})?")) {
      // 小数点被拆成两段（如 "14.080.72"）时按最后两位小数还原
      String digits = value.replace(",", "");
      if (!digits.matches("\\d[\\d.]*\\.\\d{2}")) {
        return null;
      }
      int lastDot = digits.lastIndexOf('.');
      digits = digits.substring(0, lastDot).replace(".", "") + digits.substring(lastDot);
      try {
        BigDecimal amount = new BigDecimal(digits);
        return negative ? amount.negate() : amount;
      } catch (NumberFormatException e) {
        return null;
      }
    }
    try {
      BigDecimal amount = new BigDecimal(value.replace(",", ""));
      return negative ? amount.negate() : amount;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static BigDecimal moneyToken(String text) {
    if (text == null) {
      return null;
    }
    List<String> tokens = moneyTokens(text);
    return tokens.isEmpty() ? null : moneyCell(tokens.get(0));
  }

  /** 抽出一段文本里所有像金额的片段（要求带小数或千分位，避免把账号/日期当金额） */
  private static List<String> moneyTokens(String text) {
    List<String> tokens = new ArrayList<>();
    if (text == null) {
      return tokens;
    }
    Matcher m = MONEY_TOKEN.matcher(text);
    while (m.find()) {
      String token = m.group();
      if (token.contains(".") || token.contains(",")) {
        tokens.add(token);
      }
    }
    return tokens;
  }

  private static boolean hasExplicitSign(String text) {
    if (text == null) {
      return false;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]", "");
    return value.startsWith("-") || value.startsWith("+") || value.startsWith("−")
      || (value.startsWith("(") && value.endsWith(")"))
      || value.endsWith("借") || value.endsWith("贷");
  }

  private static String normalizeDirection(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String value = text.replaceAll("[\\s\\u00A0\\u3000]", "");
    if (value.contains("支出") || value.contains("借") || value.startsWith("出")
      || value.contains("支取") || value.contains("付款")) {
      return "出";
    }
    if (value.contains("收入") || value.contains("贷") || value.startsWith("入")
      || value.contains("存入") || value.contains("收款")) {
      return "入";
    }
    return null;
  }

  /**
   * 对方账号清洗：去掉分隔符，但保留账号自身的掩码星号（含全角＊），
   * 否则银行账单里脱敏过的账号会被拼成一段纯数字，脱敏信息（星号）随之丢失。
   */
  private static String cleanAccount(String value) {
    if (value == null) {
      return null;
    }
    String account = value.replace('＊', '*').replaceAll("[^0-9A-Za-z*]", "");
    if (account.length() < 6) {
      return null;
    }
    return account;
  }

  /**
   * 「对方账号与户名」共用一个单元格时，取其中的户名：优先取斜杠后的内容，
   * 否则从第一个中文字符起截取；没有中文则认为该列只有账号。
   */
  private static String partyNameOf(String raw) {
    String value = raw == null ? "" : raw.trim();
    if (value.isEmpty()) {
      return null;
    }
    int slash = value.indexOf('/');
    int fullWidth = value.indexOf('／');
    if (fullWidth >= 0 && (slash < 0 || fullWidth < slash)) {
      slash = fullWidth;
    }
    if (slash >= 0 && slash + 1 < value.length()) {
      String right = value.substring(slash + 1).trim();
      if (!right.isEmpty()) {
        return right;
      }
    }
    Matcher chinese = Pattern.compile("[\\u4e00-\\u9fa5]").matcher(value);
    if (chinese.find() && chinese.start() > 0) {
      return value.substring(chinese.start()).trim();
    }
    return null;
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return null;
  }

  private static String joinValues(Map<String, String> cells) {
    return String.join(" ", cells.values());
  }

  private static String cell(Map<String, String> cells, String field) {
    String value = cells.get(field);
    return value == null ? "" : value.trim();
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static LocalDate toDate(String year, String month, String day) {
    try {
      return LocalDate.of(Integer.parseInt(year), Integer.parseInt(month), Integer.parseInt(day));
    } catch (Exception e) {
      return null;
    }
  }
}
