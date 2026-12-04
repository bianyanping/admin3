package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import tech.wetech.admin3.ocrApi.model.CreditReport;
import tech.wetech.admin3.ocrApi.model.CreditReportItem;
import tech.wetech.admin3.ocrApi.parser.PdfLayoutReader.Cell;
import tech.wetech.admin3.ocrApi.parser.PdfLayoutReader.Line;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业信用报告（自主查询版）解析器。
 *
 * <p>企业版与个人版版式完全不同：主体信息、信息概要与信贷明细都是表格，
 * 且 PDFBox 按行输出会把折行单元格打散。这里按坐标区间还原表格列，
 * 金额统一从「万元」折算成「元」后入库，便于与流水金额同口径统计。
 */
final class CorporateCreditReportParser {

  private static final BigDecimal WAN = new BigDecimal("10000");
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

  private static final Set<String> RISK_CLASSES =
    Set.of("正常", "关注", "次级", "可疑", "损失", "违约", "未分类");
  private static final Set<String> REPAY_FORMS =
    Set.of("正常还款", "提前还款", "逾期还款", "结清", "担保代偿", "以资抵债");
  private static final Set<String> CREDIT_HEADERS = Set.of(
    "授信机构", "业务种类", "开立日期", "到期日", "币种", "借款金额", "发放形式",
    "账户编号", "账户编", "号", "担保方式", "余额", "五级分类", "逾期总额", "逾期本金",
    "逾期月数", "最近一次还款总额", "最近一次还款", "最近一次还款形式", "形式",
    "特定交易提示", "授信协议编", "授信协议编号", "历史表现", "信息报告日期", "关闭日期",
    "最后一次还款日期", "最后一次还款形式", "授信额度类型", "额度循环标志",
    "生效日期", "授信额度", "已用额度", "授信限额", "授信限额编号", "账户数", "垫款标志");

  private CorporateCreditReportParser() {}

  static CreditReport parse(PDDocument doc, String rawText) throws IOException {
    CreditReport report = new CreditReport();
    report.setReportType("CORP");
    report.setRawText(rawText);
    parseHeader(rawText, report);

    List<Line> lines = PdfLayoutReader.read(doc);
    parseBasicInfo(rawText, report);
    applyBasicInfoLayout(lines, report);
    parseOverview(lines, report);
    parseDetailSections(lines, report);
    applyItemCounts(report);
    return report;
  }

  /**
   * 扫描件 OCR 文本解析：没有文本层时，PDFBox 抽不到坐标，只能按 OCR 结果里的
   * 标签与 HTML 表格取值。这里覆盖表头、主体信息与信息概要，明细条目仍以原生解析为准。
   */
  static CreditReport parseOcrText(String rawText) {
    CreditReport report = new CreditReport();
    report.setReportType("CORP");
    report.setRawText(rawText);
    parseHeader(rawText, report);
    parseOcrBasicInfo(rawText, report);
    parseOcrOverview(rawText, report);
    applyItemCounts(report);
    return report;
  }

  // ==================== 表头与主体信息 ====================

  private static void parseHeader(String text, CreditReport report) {
    Matcher m = Pattern.compile("NO\\.\\s*(\\d+)").matcher(text);
    if (m.find()) {
      report.setReportNo(m.group(1));
    } else {
      m = Pattern.compile("报告编号[：:]\\s*(\\d+)").matcher(text);
      if (m.find()) report.setReportNo(m.group(1));
    }

    m = Pattern.compile("报告时间[：:]\\s*(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})").matcher(text);
    if (m.find()) {
      report.setReportTime(LocalDateTime.parse(m.group(1), TIME));
    } else {
      m = Pattern.compile("报告时间[：:]\\s*(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2})").matcher(text);
      if (m.find()) {
        report.setReportTime(LocalDateTime.parse(m.group(1),
          DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
      }
    }

    // 文本层可能没有换行（扫描件 OCR 尤其常见），用下一个标签做边界，避免把后续字段吞进名称
    m = Pattern.compile("企业名称[：:]\\s*(.+?)(?=中征码|统一社会信用代码|组织机构代码|工商注册号|报告时间|\\s|$)",
      Pattern.DOTALL).matcher(text);
    if (m.find()) report.setName(m.group(1).trim());

    m = Pattern.compile("中征码[：:]\\s*([0-9A-Za-z]+)").matcher(text);
    if (m.find()) report.setZhongzhengCode(m.group(1));

    m = Pattern.compile("统一社会信用代码[：:]\\s*([0-9A-Za-z]+)").matcher(text);
    if (m.find()) {
      report.setIdNo(m.group(1));
      report.setIdType("统一社会信用代码");
    }

    m = Pattern.compile("组织机构代码[：:]?\\s*([0-9A-Za-z]+)").matcher(text);
    if (m.find()) {
      report.setOrgCode(m.group(1));
    } else {
      m = Pattern.compile("<td[^>]*>\\s*组织机构代码\\s*</td>\\s*<td[^>]*>\\s*([0-9A-Za-z]+)")
        .matcher(text);
      if (m.find()) report.setOrgCode(m.group(1));
    }

    m = Pattern.compile("查询机构[：:]\\s*(.+?)\\s*报告时间", Pattern.DOTALL).matcher(text);
    if (m.find()) {
      String queryOrg = m.group(1).replaceAll("\\s+", "");
      // 扫描件 OCR 会把报告抬头里的银行英文名也带进来，截断到英文名之前
      int china = queryOrg.indexOf("CHINA");
      if (china > 0) queryOrg = queryOrg.substring(0, china);
      report.setQueryOrg(queryOrg);
    }

    if (report.getReportNo() == null || report.getReportNo().isBlank()) {
      String seed = report.getIdNo() == null ? "" : report.getIdNo();
      report.setReportNo("CORP-" + seed + "-"
        + (report.getReportTime() == null ? System.currentTimeMillis()
        : report.getReportTime().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))));
    }
  }

  private static void parseBasicInfo(String text, CreditReport report) {
    String basic = section(text, "基本概况信息", "注册资本及主要出资人信息");
    String flat = basic.replaceAll("\\s+", "");
    report.setEconomicType(between(flat, "经济类型", "信息来源机构"));
    report.setOrganizationType(between(flat, "组织机构类型", "信息来源机构"));
    report.setEnterpriseScale(between(flat, "企业规模", "信息来源机构"));
    report.setIndustry(between(flat, "所属行业", "信息来源机构"));
    report.setRegAddress(between(flat, "登记地址", "信息来源机构"));
    report.setOfficeAddress(between(flat, "办公/经营地址", "信息来源机构"));
    report.setBusinessStatus(between(flat, "存续状态", "信息来源机构"));
    Integer year = firstInt(between(flat, "成立年份", "信息来源机构"));
    report.setEstablishYear(year);

    String capital = section(text, "注册资本及主要出资人信息", "主要组成人员信息");
    String capitalFlat = capital.replaceAll("\\s+", "");
    Matcher m = Pattern.compile("注册资本折人民币合计([\\d,.]+)万元").matcher(capitalFlat);
    if (m.find()) {
      report.setRegisteredCapital(decimal(m.group(1)).multiply(WAN));
    }
    Matcher sh = Pattern.compile(
      "股东(.+?)(?:身份证([0-9Xx]{18})|中征码([0-9A-Za-z]{16})|统一社会信用代码([0-9A-Za-z]{18}))([\\d.]+%)")
      .matcher(capitalFlat);
    int count = 0;
    while (sh.find()) {
      count++;
      if (count == 1) {
        report.setMainShareholder(sh.group(1) + "（" + sh.group(5) + "）");
      }
    }
    report.setShareholderCount(count);

    String staff = section(text, "主要组成人员信息", "实际控制人");
    String staffFlat = staff.replaceAll("\\s+", "");
    Matcher legal = Pattern.compile("法定代表人/非法人组织负责人(.+?)(身份证|护照)([0-9A-Za-z]+)")
      .matcher(staffFlat);
    if (legal.find()) report.setLegalRepresentative(legal.group(1));

    String controller = section(text, "实际控制人", "信贷记录明细");
    String controllerFlat = controller.replaceAll("\\s+", "");
    Matcher cm = Pattern.compile("(身份证|中征码|统一社会信用代码)([0-9A-Za-z]+)")
      .matcher(controllerFlat);
    if (cm.find()) {
      String name = controllerFlat.substring(0, cm.start())
        .replace("名称身份标识类型身份标识号码", "")
        .replace("实际控制人", "");
      report.setActualController(name);
    }
  }

  /**
   * 扫描件基本信息：OCR 把表格还原成 HTML，按「标签单元格 → 值单元格」取值。
   */
  private static void parseOcrBasicInfo(String text, CreditReport report) {
    override(report::setEconomicType, tableValue(text, "经济类型"));
    override(report::setOrganizationType, tableValue(text, "组织机构类型"));
    override(report::setEnterpriseScale, tableValue(text, "企业规模"));
    override(report::setIndustry, tableValue(text, "所属行业"));
    override(report::setRegAddress, tableValue(text, "登记地址"));
    override(report::setOfficeAddress, tableValue(text, "办公/经营地址"));
    override(report::setBusinessStatus, tableValue(text, "存续状态"));
    Integer establishYear = firstInt(tableValue(text, "成立年份"));
    if (establishYear != null) report.setEstablishYear(establishYear);

    Matcher m = Pattern.compile("注册资本折人民币合计\\s*([\\d,.]+)\\s*万元").matcher(text);
    if (m.find()) {
      report.setRegisteredCapital(decimal(m.group(1)).multiply(WAN));
    }

    String capital = between(text, "注册资本及主要出资人信息", "主要组成人员信息");
    int shareholderCount = 0;
    String mainShareholder = null;
    for (List<String> row : htmlRows(capital)) {
      if (row.size() < 5 || "类型".equals(row.get(0)) || "--".equals(row.get(1))) {
        continue;
      }
      shareholderCount++;
      if (mainShareholder == null) {
        mainShareholder = row.get(1) + "（" + row.get(4) + "）";
      }
    }
    report.setShareholderCount(shareholderCount);
    report.setMainShareholder(mainShareholder);

    override(report::setLegalRepresentative, tableValue(text, "法定代表人/非法人组织负责人"));

    String controller = between(text, "实际控制人", "信贷记录明细");
    for (List<String> row : htmlRows(controller)) {
      if (row.size() >= 3 && ("身份证".equals(row.get(1)) || "护照".equals(row.get(1)))) {
        report.setActualController(row.get(0));
        break;
      }
    }
  }

  /**
   * 扫描件信息概要：OCR 文本里的 HTML 表格。
   */
  private static void parseOcrOverview(String text, CreditReport report) {
    Matcher m = Pattern.compile("首次有信贷交易的年份.*?<tr[^>]*>\\s*<td[^>]*>\\s*(\\d{4})\\s*</td>"
      + "\\s*<td[^>]*>\\s*(\\d+)\\s*</td>\\s*<td[^>]*>\\s*(\\d+)\\s*</td>",
      Pattern.DOTALL).matcher(text);
    if (m.find()) {
      report.setFirstCreditYear(Integer.parseInt(m.group(1)));
      report.setCreditOrgCount(Integer.parseInt(m.group(2)));
      report.setUnclosedOrgCount(Integer.parseInt(m.group(3)));
    }

    String balance = between(text, "借贷交易", "非信贷交易账户数");
    m = Pattern.compile("<tr[^>]*>\\s*<td[^>]*>余额</td>\\s*<td[^>]*>([\\d,.]+)</td>"
      + "\\s*<td[^>]*>余额</td>\\s*<td[^>]*>([\\d,.]+)</td>", Pattern.DOTALL).matcher(balance);
    if (m.find()) {
      report.setLoanBalance(decimal(m.group(1)).multiply(WAN));
      report.setGuaranteeBalance(decimal(m.group(2)).multiply(WAN));
    }
    m = Pattern.compile("<tr[^>]*>\\s*<td[^>]*>其中:被追偿余额</td>\\s*<td[^>]*>([\\d,.]+)</td>",
      Pattern.DOTALL).matcher(balance);
    if (m.find()) report.setRecoveredBalance(decimal(m.group(1)).multiply(WAN));
    m = Pattern.compile("<tr[^>]*>\\s*<td[^>]*>关注类余额</td>\\s*<td[^>]*>([\\d,.]+)</td>",
      Pattern.DOTALL).matcher(balance);
    if (m.find()) report.setAttentionBalance(decimal(m.group(1)).multiply(WAN));
    m = Pattern.compile("<tr[^>]*>\\s*<td[^>]*>不良类余额</td>\\s*<td[^>]*>([\\d,.]+)</td>\\s*<td[^>]*>\\s*</td>",
      Pattern.DOTALL).matcher(balance);
    if (m.find()) report.setBadBalance(decimal(m.group(1)).multiply(WAN));

    m = Pattern.compile("非信贷交易账户数.*?</tr>\\s*<tr[^>]*>(.*?)</tr>", Pattern.DOTALL).matcher(text);
    if (m.find()) {
      List<String> values = htmlCells(m.group(1));
      if (values.size() >= 5) {
        report.setNonCreditAccountCount(intValue(values.get(0)));
        report.setTaxArrearsCount(intValue(values.get(1)));
        report.setCivilJudgmentCount(intValue(values.get(2)));
        report.setEnforcementCount(intValue(values.get(3)));
        report.setPenaltyCount(intValue(values.get(4)));
      }
    }
  }

  /** 读取 HTML 表格里「标签单元格」右侧的值 */
  private static String tableValue(String text, String label) {
    Matcher m = Pattern.compile("(?s)<tr[^>]*>\\s*<td[^>]*>\\s*" + Pattern.quote(label)
      + "\\s*</td>\\s*<td[^>]*>(.*?)</td>").matcher(text);
    return m.find() ? stripHtml(m.group(1)).trim() : null;
  }

  private static List<List<String>> htmlRows(String html) {
    List<List<String>> rows = new ArrayList<>();
    Matcher tr = Pattern.compile("(?s)<tr[^>]*>(.*?)</tr>").matcher(html);
    while (tr.find()) {
      rows.add(htmlCells(tr.group(1)));
    }
    return rows;
  }

  private static List<String> htmlCells(String rowHtml) {
    List<String> cells = new ArrayList<>();
    Matcher td = Pattern.compile("(?s)<td[^>]*>(.*?)</td>").matcher(rowHtml);
    while (td.find()) {
      cells.add(stripHtml(td.group(1)).trim());
    }
    return cells;
  }

  private static String stripHtml(String value) {
    return value == null ? "" : value.replaceAll("<[^>]+>", "")
      .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
      .replace("&quot;", "\"").replace("&amp;", "&");
  }

  private static Integer intValue(String value) {
    try {
      return new BigDecimal(value.replace(",", "")).intValue();
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * 基本信息表按坐标取值：值列在标签右侧，值折行时 y 会偏离标签行，按 ±15 磅窗口聚合。
   */
  private static void applyBasicInfoLayout(List<Line> lines, CreditReport report) {
    int start = indexOfContaining(lines, "基本概况信息", 0);
    if (start < 0) return;
    int end = indexOfContaining(lines, "注册资本及主要出资人信息", start);
    if (end < 0) end = lines.size();
    override(report::setEconomicType, valueNearLabel(lines, start, end, "经济类型"));
    override(report::setOrganizationType, valueNearLabel(lines, start, end, "组织机构类型"));
    override(report::setEnterpriseScale, valueNearLabel(lines, start, end, "企业规模"));
    override(report::setIndustry, valueNearLabel(lines, start, end, "所属行业"));
    override(report::setRegAddress, valueNearLabel(lines, start, end, "登记地址"));
    override(report::setOfficeAddress, valueNearLabel(lines, start, end, "办公/经营地址"));
    override(report::setBusinessStatus, valueNearLabel(lines, start, end, "存续状态"));
  }

  private static void override(java.util.function.Consumer<String> setter, String value) {
    if (value != null && !value.isBlank()) {
      setter.accept(value);
    }
  }

  private static String valueNearLabel(List<Line> lines, int start, int end, String label) {
    Float labelY = null;
    int labelPage = -1;
    for (int i = start; i < end; i++) {
      Line line = lines.get(i);
      for (Cell cell : line.cells()) {
        if (label.equals(cell.text().trim())) {
          labelY = cell.y();
          labelPage = cell.page();
          break;
        }
      }
      if (labelY != null) break;
    }
    if (labelY == null) return null;
    StringBuilder sb = new StringBuilder();
    for (int i = start; i < end; i++) {
      Line line = lines.get(i);
      if (line.page() != labelPage) continue;
      if (Math.abs(line.y() - labelY) > 15) continue;
      for (Cell cell : line.cells()) {
        if (cell.x1() >= 160 && cell.x1() < 330 && !label.equals(cell.text())) {
          sb.append(cell.text());
        }
      }
    }
    return sb.isEmpty() ? null : sb.toString();
  }

  private static void applyItemCounts(CreditReport report) {
    int unclosedLoans = 0;
    int guarantees = 0;
    for (CreditReportItem item : report.getItems()) {
      if ("LOAN".equals(item.getItemType()) && "未结清".equals(item.getStatus())) {
        unclosedLoans++;
      }
      if ("GUARANTEE".equals(item.getItemType())) {
        guarantees++;
      }
    }
    report.setLoanCount(unclosedLoans);
    report.setActiveLoanCount(unclosedLoans);
    report.setGuaranteeForCompanyCount(guarantees);
  }

  // ==================== 信息概要 ====================
  private static void parseOverview(List<Line> lines, CreditReport report) {
    int start = indexOfContaining(lines, "信息概要", 0);
    if (start < 0) return;
    int unclosedTitle = indexOfContaining(lines, "未结清信贷及授信信息概要", start);
    int end = unclosedTitle > 0 ? unclosedTitle : lines.size();

    parseSummaryHeadline(lines, start, end, report);
    parseCreditBalance(lines, start, end, report);
    parsePublicCounts(lines, start, end, report);
    if (unclosedTitle > 0) {
      parseUnclosedOverview(lines, unclosedTitle, report);
    }
  }

  /** 首次有信贷交易年份 / 发生信贷交易的机构数 / 当前有未结清信贷的机构数 */
  private static void parseSummaryHeadline(List<Line> lines, int start, int end, CreditReport report) {
    int header = indexOfContaining(lines, "首次有信贷交易的年份", start);
    if (header < 0 || header >= end) return;
    for (int i = header + 1; i < end; i++) {
      List<Cell> numbers = numericCells(lines.get(i));
      if (numbers.size() >= 3) {
        report.setFirstCreditYear(intOf(numbers.get(0)));
        report.setCreditOrgCount(intOf(numbers.get(1)));
        report.setUnclosedOrgCount(intOf(numbers.get(2)));
        return;
      }
    }
  }

  /** 借贷交易/担保交易余额、被追偿余额、关注类余额、不良类余额 */
  private static void parseCreditBalance(List<Line> lines, int start, int end, CreditReport report) {
    int splitX = 300;
    for (int i = start; i < end; i++) {
      Line line = lines.get(i);
      if (line.contains("非信贷交易账户数")) break;
      if (line.contains("借贷交易") && line.contains("担保交易")) continue;
      Cell labelLeft = rawTextCellInRange(line, 0, splitX);
      Cell valueLeft = numericCellInRange(line, 0, splitX);
      Cell labelRight = rawTextCellInRange(line, splitX, 1000);
      Cell valueRight = numericCellInRange(line, splitX, 1000);
      if (labelLeft != null && valueLeft != null) {
        applyBalance(report, labelLeft.text(), decimal(valueLeft.text()), false);
      }
      if (labelRight != null && valueRight != null) {
        applyBalance(report, labelRight.text(), decimal(valueRight.text()), true);
      }
    }
  }

  private static void applyBalance(CreditReport report, String label, BigDecimal wan, boolean guarantee) {
    if (label == null || wan == null) return;
    BigDecimal value = wan.multiply(WAN);
    if (label.contains("被追偿")) {
      report.setRecoveredBalance(value);
    } else if (label.contains("关注类")) {
      if (!guarantee && !label.startsWith("其中")) {
        report.setAttentionBalance(value);
      }
    } else if (label.contains("不良类")) {
      if (!guarantee) {
        report.setBadBalance(value);
      }
    } else if (label.equals("余额")) {
      if (guarantee) report.setGuaranteeBalance(value);
      else report.setLoanBalance(value);
    }
  }

  /** 非信贷交易账户数、欠税/民事判决/强制执行/行政处罚记录条数 */
  private static void parsePublicCounts(List<Line> lines, int start, int end, CreditReport report) {
    int header = indexOfContaining(lines, "非信贷交易账户数", start);
    if (header < 0 || header >= end) return;
    for (int i = header + 1; i < end; i++) {
      List<Cell> numbers = numericCells(lines.get(i));
      if (numbers.size() >= 5) {
        report.setNonCreditAccountCount(intOf(numbers.get(0)));
        report.setTaxArrearsCount(intOf(numbers.get(1)));
        report.setCivilJudgmentCount(intOf(numbers.get(2)));
        report.setEnforcementCount(intOf(numbers.get(3)));
        report.setPenaltyCount(intOf(numbers.get(4)));
        return;
      }
    }
  }

  /** 未结清信贷及授信信息概要：合计行 + 信用额度 */
  private static void parseUnclosedOverview(List<Line> lines, int start, CreditReport report) {
    int end = lines.size();
    for (int i = start; i < end; i++) {
      Line line = lines.get(i);
      if (line.contains("已结清信贷信息概要")) {
        end = i;
        break;
      }
    }
    int totalRow = -1;
    for (int i = start; i < end; i++) {
      Line line = lines.get(i);
      Cell first = line.first();
      if (first != null && "合计".equals(first.text()) && numericCells(line).size() >= 8) {
        totalRow = i;
        break;
      }
    }
    if (totalRow >= 0) {
      List<Cell> cells = numericCells(lines.get(totalRow));
      BigDecimal attention = decimal(cells.get(3).text()).multiply(WAN);
      BigDecimal bad = decimal(cells.get(5).text()).multiply(WAN);
      if (attention.compareTo(BigDecimal.ZERO) > 0) report.setAttentionBalance(attention);
      if (bad.compareTo(BigDecimal.ZERO) > 0) report.setBadBalance(bad);
      report.setUnclosedAccountCount(intOf(cells.get(6)));
      report.setUnclosedBalance(decimal(cells.get(7).text()).multiply(WAN));
    }

    int limitHeader = indexOfContaining(lines, "非循环信用额度", start);
    if (limitHeader < 0 || limitHeader >= end) return;
    for (int i = limitHeader + 1; i < end; i++) {
      List<Cell> numbers = numericCells(lines.get(i));
      if (numbers.size() >= 6) {
        report.setNonRevolvingTotal(decimal(numbers.get(0).text()).multiply(WAN));
        report.setNonRevolvingUsed(decimal(numbers.get(1).text()).multiply(WAN));
        report.setNonRevolvingAvailable(decimal(numbers.get(2).text()).multiply(WAN));
        report.setRevolvingTotal(decimal(numbers.get(3).text()).multiply(WAN));
        report.setRevolvingUsed(decimal(numbers.get(4).text()).multiply(WAN));
        report.setRevolvingAvailable(decimal(numbers.get(5).text()).multiply(WAN));
        return;
      }
    }
  }

  // ==================== 信贷记录明细 ====================

  private static void parseDetailSections(List<Line> lines, CreditReport report) {
    int start = indexOfContaining(lines, "信贷记录明细", 0);
    if (start < 0) return;
    int end = indexOfContaining(lines, "附件1", start);
    if (end < 0) end = lines.size();

    String mode = null;
    String loanType = null;
    Block block = null;
    int loanNo = 1;
    int creditNo = 1;
    int billNo = 1;
    for (int i = start + 1; i < end; i++) {
      Line line = lines.get(i);
      String text = line.text().trim();
      if (text.isEmpty() || text.matches("第\\s*\\d+\\s*页\\s*/\\s*共\\s*\\d+\\s*页")) {
        continue;
      }
      if (report.getName() != null && report.getName().equals(text)) {
        continue;
      }
      if (line.contains("未结清信贷")) {
        if (block != null && mode != null && !"CREDIT".equals(mode) && !"BILL".equals(mode)) {
          addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
        }
        mode = "UNCLOSED";
        loanType = null;
        block = null;
        continue;
      }
      if (line.contains("已结清信贷")) {
        if (block != null && ("UNCLOSED".equals(mode) || "SETTLED".equals(mode))) {
          addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
        } else if (block != null && "CREDIT".equals(mode)) {
          addCreditLineItem(report, block, creditNo++);
        }
        mode = "SETTLED";
        loanType = null;
        block = null;
        continue;
      }
      if (line.contains("授信信息")) {
        if (block != null && ("UNCLOSED".equals(mode) || "SETTLED".equals(mode))) {
          addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
        }
        mode = "CREDIT";
        block = null;
        continue;
      }
      if (line.contains("银行承兑汇票和信用证")) {
        if (block != null && ("UNCLOSED".equals(mode) || "SETTLED".equals(mode))) {
          addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
        }
        mode = "BILL";
        block = null;
        continue;
      }
      if (line.contains("公共记录明细")) {
        if (block != null && ("UNCLOSED".equals(mode) || "SETTLED".equals(mode))) {
          addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
        }
        mode = null;
        block = null;
        continue;
      }

      if ("UNCLOSED".equals(mode) || "SETTLED".equals(mode)) {
        String type = subsectionType(text);
        if (type != null) {
          if (block != null) {
            addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
          }
          loanType = type;
          block = null;
          continue;
        }
        if (isHeaderLine(line)) continue;
        if (isRecordStart(line)) {
          if (block != null) {
            addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo++);
          }
          block = new Block();
        }
        if (block != null) {
          block.lines.add(line);
        }
      } else if ("CREDIT".equals(mode)) {
        if (isHeaderLine(line)) continue;
        if (dateCells(line).size() >= 2) {
          if (block != null) {
            addCreditLineItem(report, block, creditNo++);
          }
          block = new Block();
          for (int k = i - 1; k > start && i - k <= 2; k--) {
            Line previous = lines.get(k);
            if (previous.contains("授信信息") || isHeaderLine(previous)) break;
            if (hasOrgText(previous)) {
              block.lines.add(0, previous);
            } else {
              break;
            }
          }
        }
        if (block != null) {
          block.lines.add(line);
        }
      } else if ("BILL".equals(mode)) {
        if (isHeaderLine(line)) continue;
        CreditReportItem bill = parseBill(line, billNo);
        if (bill != null) {
          report.addItem(bill);
          billNo++;
        }
      }
    }
    if (block != null) {
      if ("UNCLOSED".equals(mode) || "SETTLED".equals(mode)) {
        addLoanItem(report, block, loanType, "SETTLED".equals(mode), loanNo);
      } else if ("CREDIT".equals(mode)) {
        addCreditLineItem(report, block, creditNo);
      }
    }
  }

  private static final class Block {
    final List<Line> lines = new ArrayList<>();

    String text() {
      StringBuilder sb = new StringBuilder();
      for (Line line : lines) {
        if (!sb.isEmpty()) sb.append(' ');
        sb.append(line.text());
      }
      return sb.toString();
    }
  }

  private static String subsectionType(String text) {
    String t = text.replaceAll("[\\s\\u00A0\\u3000]+", "");
    if (!t.matches(".*共\\d+笔.*")) return null;
    for (String type : List.of("中长期借款", "短期借款", "循环透支", "贴现",
      "被追偿业务", "银行承兑汇票", "信用证")) {
      if (t.contains(type)) return type;
    }
    return null;
  }

  private static boolean isHeaderLine(Line line) {
    int known = 0;
    for (Cell cell : line.cells()) {
      String text = cell.text();
      if (CREDIT_HEADERS.contains(text) || CREDIT_HEADERS.contains(text.replaceAll("\\s+", ""))) {
        known++;
      }
    }
    return known >= 2;
  }

  private static boolean isRecordStart(Line line) {
    for (Cell cell : line.cells()) {
      if (cell.x1() < 90 && cell.text().matches("^[A-Z]\\d{4,}[0-9A-Z-]*$")) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasOrgText(Line line) {
    for (Cell cell : line.cells()) {
      if (cell.x1() >= 115 && cell.x1() < 190 && !isNumeric(cell.text()) && !isDate(cell.text())
        && !isCurrency(cell.text()) && !CREDIT_HEADERS.contains(cell.text())) {
        return true;
      }
    }
    return false;
  }

  private static void addLoanItem(CreditReport report, Block block, String loanType,
                                  boolean settled, int itemNo) {
    Line bandA = null;
    for (Line line : block.lines) {
      if (dateCells(line).size() >= 2) {
        bandA = line;
        break;
      }
    }
    if (bandA == null) {
      return;
    }

    Line bandB = null;
    int bandAIndex = block.lines.indexOf(bandA);
    for (int i = bandAIndex + 1; i < block.lines.size(); i++) {
      Line line = block.lines.get(i);
      if (settled) {
        if (dateCells(line).size() >= 2) {
          bandB = line;
          break;
        }
      } else if (hasRiskClass(line) && numericCells(line).size() >= 3) {
        bandB = line;
        break;
      }
    }

    CreditReportItem item = new CreditReportItem();
    item.setItemType("LOAN");
    item.setItemNo(itemNo);
    item.setRawSentence(trim(block.text(), 2000));

    item.setAccountNo(joinCells(block, 0, 90, Set.of("账户编", "号", "账户编号")));
    item.setOrgName(joinTextCellsUntil(block, 90, 170,
      bandB == null ? block.lines.size() : block.lines.indexOf(bandB)));
    Cell product = textCellInRange(bandA, 170, 300);
    item.setProductType(firstNonEmpty(product == null ? null : product.text(), loanType));
    item.setCurrency(currencyOf(bandA));

    List<Cell> dates = dateCells(bandA);
    if (dates.size() >= 2) {
      item.setOpenDate(parseDate(dates.get(0).text()));
      item.setExpiryDate(parseDate(dates.get(1).text()));
    }
    Cell amount = numericCellInRange(bandA, 430, 1000);
    if (amount != null) item.setAmount(decimal(amount.text()).multiply(WAN));

    if (settled) {
      item.setStatus("已结清");
      item.setBalance(BigDecimal.ZERO);
      if (bandB != null) {
        List<Cell> closeDates = dateCells(bandB);
        if (!closeDates.isEmpty()) item.setCloseDate(parseDate(closeDates.get(0).text()));
        if (closeDates.size() >= 2) item.setLastRepayDate(parseDate(closeDates.get(1).text()));
        item.setRiskClass(riskClassOf(bandB));
        Cell form = textCellInRange(bandB, 390, 470);
        if (form != null && form.text().contains("还款")) {
          item.setLastRepayForm(form.text());
        }
      }
    } else {
      item.setStatus("未结清");
      if (bandB != null) {
        Cell guarantee = textCellInRange(bandB, 90, 170);
        Cell balance = numericCellInRange(bandB, 170, 235);
        item.setRiskClass(riskClassOf(bandB));
        if (balance != null) item.setBalance(decimal(balance.text()).multiply(WAN));
        if (guarantee != null && !"五级分类".equals(guarantee.text())) {
          item.setResponsibilityType(guarantee.text());
        }
        Cell overdue = numericCellInRange(bandB, 300, 370);
        Cell principal = numericCellInRange(bandB, 370, 430);
        Cell months = numericCellInRange(bandB, 430, 495);
        if (overdue != null) item.setOverdueAmount(decimal(overdue.text()).multiply(WAN));
        if (principal != null) item.setOverduePrincipal(decimal(principal.text()).multiply(WAN));
        if (months != null) item.setOverdueMonths(intOf(months));
        Cell repayDate = dateCellInRange(bandB, 495, 1000);
        if (repayDate != null) item.setLastRepayDate(parseDate(repayDate.text()));
      }
    }

    // 第三行：最近一次还款金额/形式、授信协议编号、历史表现、信息报告日期
    int start = bandB == null ? bandAIndex + 1 : block.lines.indexOf(bandB) + 1;
    for (int i = start; i < block.lines.size(); i++) {
      Line line = block.lines.get(i);
      Cell repayAmount = numericCellInRange(line, 90, 175);
      if (repayAmount != null && item.getLastRepayAmount() == null) {
        item.setLastRepayAmount(decimal(repayAmount.text()).multiply(WAN));
      }
      if (item.getLastRepayForm() == null) {
        Cell form = textCellInRange(line, 175, 240);
        if (form != null && (REPAY_FORMS.contains(form.text()) || form.text().contains("还款"))) {
          item.setLastRepayForm(form.text());
        }
      }
      Cell reportDate = dateCellInRange(line, 430, 1000);
      if (reportDate != null) item.setReportDate(parseDate(reportDate.text()));
      Cell history = textCellInRange(line, 370, 430);
      if (history != null && history.text().contains("附件")) {
        // 历史表现「见附件」不单独存储，原文已在 rawSentence
      }
    }
    report.addItem(item);
  }

  private static void addCreditLineItem(CreditReport report, Block block, int itemNo) {
    Line bandA = null;
    for (Line line : block.lines) {
      if (dateCells(line).size() >= 2) {
        bandA = line;
        break;
      }
    }
    CreditReportItem item = new CreditReportItem();
    item.setItemType("CREDIT_LINE");
    item.setItemNo(itemNo);
    item.setRawSentence(trim(block.text(), 2000));
    item.setAccountNo(joinCells(block, 0, 115, Set.of("授信协议编号")));
    item.setOrgName(joinTextCellsUntil(block, 115, 190, block.lines.size()));
    if (bandA != null) {
      List<Cell> dates = dateCells(bandA);
      if (!dates.isEmpty()) item.setOpenDate(parseDate(dates.get(0).text()));
      if (dates.size() >= 2) item.setExpiryDate(parseDate(dates.get(1).text()));
      Cell cycle = textCellInRange(bandA, 270, 330);
      if (cycle != null && ("是".equals(cycle.text()) || "否".equals(cycle.text()))) {
        item.setStatus("是".equals(cycle.text()) ? "可循环" : "不可循环");
      }
      Cell currency = textCellInRange(bandA, 115, 190);
      if (currency != null && currency.text().contains("元")) {
        item.setCurrency(currency.text());
      }
    }
    for (Line line : block.lines) {
      Cell type = textCellInRange(line, 190, 260);
      if (type != null && ("贷款".equals(type.text()) || "贸易融资".equals(type.text())
        || "银行承兑汇票".equals(type.text()) || "信用证".equals(type.text()))) {
        item.setProductType(type.text());
      }
      Cell currency = textCellInRange(line, 115, 190);
      if (currency != null && currency.text().contains("元")) {
        item.setCurrency(currency.text());
      }
      Cell limit = numericCellInRange(line, 190, 260);
      if (limit != null && item.getAmount() == null) {
        item.setAmount(decimal(limit.text()).multiply(WAN));
      }
      Cell used = numericCellInRange(line, 270, 320);
      if (used != null && item.getUsedAmount() == null) {
        item.setUsedAmount(decimal(used.text()).multiply(WAN));
      }
      Cell reportDate = dateCellInRange(line, 480, 1000);
      if (reportDate != null) item.setReportDate(parseDate(reportDate.text()));
    }
    report.addItem(item);
  }

  private static CreditReportItem parseBill(Line line, int itemNo) {
    List<Cell> cells = line.cells();
    if (cells.size() < 4) return null;
    CreditReportItem item = new CreditReportItem();
    item.setItemType("BILL");
    item.setItemNo(itemNo);
    item.setRawSentence(trim(line.text(), 2000));
    item.setOrgName(cells.get(0).text());
    Cell count = numericCellInRange(line, 0, 1000);
    item.setProductType(cells.get(1).text() + (count == null ? "" : "（" + count.text() + " 笔）"));
    item.setRiskClass(riskClassOf(line));
    Cell flag = null;
    for (Cell cell : cells) {
      if ("是".equals(cell.text()) || "否".equals(cell.text())) flag = cell;
    }
    if (flag != null) item.setStatus("是".equals(flag.text()) ? "有垫款" : "无垫款");
    return item;
  }

  // ==================== 坐标工具 ====================

  private static Cell numericCellInRange(Line line, float min, float max) {
    for (Cell cell : line.cells()) {
      if (cell.x1() >= min && cell.x1() < max && isNumeric(cell.text())) return cell;
    }
    return null;
  }

  private static Cell textCellInRange(Line line, float min, float max) {
    for (Cell cell : line.cells()) {
      if (cell.x1() >= min && cell.x1() < max && !isNumeric(cell.text()) && !isDate(cell.text())
        && !isCurrency(cell.text()) && !CREDIT_HEADERS.contains(cell.text())) {
        return cell;
      }
    }
    return null;
  }

  private static Cell rawTextCellInRange(Line line, float min, float max) {
    for (Cell cell : line.cells()) {
      if (cell.x1() >= min && cell.x1() < max && !isNumeric(cell.text()) && !isDate(cell.text())) {
        return cell;
      }
    }
    return null;
  }

  private static Cell dateCellInRange(Line line, float min, float max) {
    for (Cell cell : line.cells()) {
      if (cell.x1() >= min && cell.x1() < max && isDate(cell.text())) return cell;
    }
    return null;
  }

  private static List<Cell> numericCells(Line line) {
    List<Cell> result = new ArrayList<>();
    for (Cell cell : line.cells()) {
      if (isNumeric(cell.text())) result.add(cell);
    }
    return result;
  }

  private static List<Cell> dateCells(Line line) {
    List<Cell> result = new ArrayList<>();
    for (Cell cell : line.cells()) {
      if (isDate(cell.text())) result.add(cell);
    }
    return result;
  }

  private static boolean hasRiskClass(Line line) {
    return riskClassOf(line) != null;
  }

  private static String riskClassOf(Line line) {
    for (Cell cell : line.cells()) {
      if (RISK_CLASSES.contains(cell.text())) return cell.text();
    }
    return null;
  }

  private static String currencyOf(Line line) {
    for (Cell cell : line.cells()) {
      if (isCurrency(cell.text())) return cell.text();
    }
    return null;
  }

  private static String joinCells(Block block, float min, float max, Set<String> excludes) {
    StringBuilder sb = new StringBuilder();
    for (Line line : block.lines) {
      for (Cell cell : line.cells()) {
        if (cell.x1() >= min && cell.x1() < max && !excludes.contains(cell.text())
          && !cell.text().isBlank()) {
          sb.append(cell.text());
        }
      }
    }
    return sb.isEmpty() ? null : sb.toString();
  }

  private static String joinTextCellsUntil(Block block, float min, float max, int endIndex) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < Math.min(endIndex, block.lines.size()); i++) {
      Line line = block.lines.get(i);
      for (Cell cell : line.cells()) {
        if (cell.x1() >= min && cell.x1() < max && !isNumeric(cell.text()) && !isDate(cell.text())
          && !isCurrency(cell.text()) && !CREDIT_HEADERS.contains(cell.text())) {
          sb.append(cell.text());
        }
      }
    }
    return sb.isEmpty() ? null : sb.toString();
  }

  private static boolean isNumeric(String text) {
    return text.matches("^[\\d,]+(\\.\\d+)?$");
  }

  private static boolean isDate(String text) {
    return text.matches("^\\d{4}-\\d{2}-\\d{2}$");
  }

  private static boolean isCurrency(String text) {
    return text.contains("人民币") || text.contains("美元");
  }

  private static LocalDate parseDate(String text) {
    try {
      return LocalDate.parse(text);
    } catch (Exception e) {
      return null;
    }
  }

  private static BigDecimal decimal(String raw) {
    if (raw == null) return BigDecimal.ZERO;
    String cleaned = raw.replace(",", "").trim();
    if (cleaned.isEmpty() || cleaned.contains("--")) return BigDecimal.ZERO;
    try {
      return new BigDecimal(cleaned);
    } catch (NumberFormatException e) {
      return BigDecimal.ZERO;
    }
  }

  private static Integer intOf(Cell cell) {
    if (cell == null) return null;
    try {
      return new BigDecimal(cell.text().replace(",", "")).intValue();
    } catch (Exception e) {
      return null;
    }
  }

  private static Integer firstInt(String text) {
    if (text == null) return null;
    Matcher m = Pattern.compile("(\\d{4})").matcher(text);
    return m.find() ? Integer.parseInt(m.group(1)) : null;
  }

  private static String firstNonEmpty(String first, String fallback) {
    return first == null || first.isBlank() ? fallback : first;
  }

  private static String trim(String text, int max) {
    return text == null ? null : text.length() <= max ? text : text.substring(0, max);
  }

  private static String between(String text, String from, String to) {
    int start = text.indexOf(from);
    if (start < 0) return null;
    start += from.length();
    int end = text.indexOf(to, start);
    if (end < 0) end = text.length();
    String value = text.substring(start, end);
    return value.isBlank() ? null : value;
  }

  private static String section(String text, String from, String to) {
    int start = text.indexOf(from);
    if (start < 0) return "";
    start += from.length();
    int end = text.indexOf(to, start);
    if (end < 0) end = text.length();
    return text.substring(start, end);
  }

  private static int indexOfContaining(List<Line> lines, String keyword, int from) {
    for (int i = Math.max(0, from); i < lines.size(); i++) {
      if (lines.get(i).contains(keyword)) return i;
    }
    return -1;
  }
}
