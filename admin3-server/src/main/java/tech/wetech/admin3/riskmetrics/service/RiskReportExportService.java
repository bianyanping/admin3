package tech.wetech.admin3.riskmetrics.service;

import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.riskmetrics.model.RiskReport;
import tech.wetech.admin3.riskmetrics.repository.RiskReportRepository;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.MetricGroup;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.MetricItem;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.RiskMetricView;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.RiskMetricsResponse;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 风控报告导出：POI XLSX，8 个 sheet，金额写原始数值（保留 2 位小数）。
 */
@Service
public class RiskReportExportService {

  private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
  private static final DateTimeFormatter DISPLAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  /** 常见平台中文字体候选：Windows 优先，其次 Linux 发行版常见 Noto/文泉驿，最后 macOS */
  private static final List<String> CJK_FONT_CANDIDATES = List.of(
    "C:/Windows/Fonts/simhei.ttf",
    "C:/Windows/Fonts/simkai.ttf",
    "C:/Windows/Fonts/msyh.ttc",
    "C:/Windows/Fonts/simsun.ttc",
    "/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf",
    "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
    "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
    "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
    "/System/Library/Fonts/PingFang.ttc"
  );
  /** jar 内兜底中文字体（零配置部署，服务器无需安装中文字体即可生成中文 PDF） */
  private static final String BUNDLED_FONT_RESOURCE = "/fonts/simhei.ttf";

  private final RiskReportRepository reportRepository;
  private final String pdfFontPath;

  public RiskReportExportService(RiskReportRepository reportRepository,
                                 @Value("${admin3.risk-report.pdf-font-path:}") String pdfFontPath) {
    this.reportRepository = reportRepository;
    this.pdfFontPath = pdfFontPath;
  }

  @Transactional
  public ExportResult export(Long orgId, Long userId, String username, RiskMetricsResponse response)
    throws IOException {
    byte[] content;
    try (XSSFWorkbook workbook = new XSSFWorkbook();
         ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      CellStyle header = headerStyle(workbook);
      CellStyle moneyStyle = moneyStyle(workbook);
      writeOverview(workbook, header, response);
      writeMetrics(workbook, header, moneyStyle, "指标明细", response.groups());
      writeMetrics(workbook, header, moneyStyle, "收入与经营", pick(response.groups(), "R", "B"));
      writeMetrics(workbook, header, moneyStyle, "负债与还款", pick(response.groups(), "D"));
      writeMetrics(workbook, header, moneyStyle, "异常与关联", pick(response.groups(), "A", "L"));
      writeMetrics(workbook, header, moneyStyle, "现金流与额度", pick(response.groups(), "C"));
      writeMetrics(workbook, header, moneyStyle, "数据质量", pick(response.groups(), "Q"));
      writeMetrics(workbook, header, moneyStyle, "综合信息摘要", pick(response.groups(), "X"));
      for (Sheet sheet : workbook) {
        for (int i = 0; i < 6; i++) {
          sheet.setColumnWidth(i, 22 * 256);
        }
      }
      workbook.write(out);
      content = out.toByteArray();
    }

    String fileName = "指标统计_" + safeName(response.accountHolder()) + "_"
      + response.periodStart() + "_" + response.periodEnd() + "_"
      + LocalDateTime.now().format(FILE_TIME) + ".xlsx";
    RiskReport report = new RiskReport();
    report.setOrgId(orgId);
    report.setHolderNorm(response.holderNorm());
    report.setHolderName(response.accountHolder());
    report.setPeriodStart(response.periodStart());
    report.setPeriodEnd(response.periodEnd());
    report.setDataVersion(response.dataVersion());
    report.setFormat("XLSX");
    report.setFileName(fileName);
    report.setCreatedBy(username);
    report.setCreatedAt(LocalDateTime.now());
    RiskReport saved = reportRepository.save(report);
    return new ExportResult(content, fileName);
  }

  /**
   * 导出 PDF：内容与风险指标面板一致（户主、统计区间、分组指标数值与口径说明）。
   */
  @Transactional
  public ExportResult exportPdf(Long orgId, Long userId, String username, RiskMetricsResponse response)
    throws IOException {
    byte[] content;
    try (PDDocument doc = new PDDocument();
         ByteArrayOutputStream out = new ByteArrayOutputStream();
         FontResource fontResource = loadCjkFont(doc)) {
      doc.getDocumentInformation().setTitle("指标统计报告");
      doc.getDocumentInformation().setAuthor(username == null ? "admin3" : username);
      new PdfReportWriter(doc, fontResource.font(), response.accountHolder()).write(response);
      doc.save(out);
      content = out.toByteArray();
    }

    String fileName = "指标统计_" + safeName(response.accountHolder()) + ".pdf";
    RiskReport report = new RiskReport();
    report.setOrgId(orgId);
    report.setHolderNorm(response.holderNorm());
    report.setHolderName(response.accountHolder());
    report.setPeriodStart(response.periodStart());
    report.setPeriodEnd(response.periodEnd());
    report.setDataVersion(response.dataVersion());
    report.setFormat("PDF");
    report.setFileName(fileName);
    report.setCreatedBy(username);
    report.setCreatedAt(LocalDateTime.now());
    reportRepository.save(report);
    return new ExportResult(content, fileName);
  }

  /** 中文字体资源：TTC 需要保持打开直到文档保存完成（子集嵌入时仍会读取字形）；tempFile 为 jar 释放的临时字体，用完删除 */
  private record FontResource(PDType0Font font, TrueTypeCollection collection, File tempFile) implements AutoCloseable {
    @Override
    public void close() throws IOException {
      if (collection != null) {
        collection.close();
      }
      if (tempFile != null) {
        try {
          Files.deleteIfExists(tempFile.toPath());
        } catch (IOException ignored) {
          // 临时字体文件删除失败忽略，交由操作系统清理
        }
      }
    }
  }

  private FontResource loadCjkFont(PDDocument doc) throws IOException {
    if (pdfFontPath != null && !pdfFontPath.isBlank()) {
      FontResource resource = tryLoadFont(doc, new File(pdfFontPath.trim()));
      if (resource != null) {
        return resource;
      }
    }
    for (String candidate : CJK_FONT_CANDIDATES) {
      FontResource resource = tryLoadFont(doc, new File(candidate));
      if (resource != null) {
        return resource;
      }
    }
    // 兜底：jar 内打包的中文字体，确保服务器未安装中文字体时也能生成 PDF（零配置部署）
    FontResource bundled = loadBundledFont(doc);
    if (bundled != null) {
      return bundled;
    }
    throw new BusinessException(CommonResultStatus.FAIL,
      "服务器缺少中文字体，无法生成 PDF。请安装中文字体（如 Noto Sans CJK / 文泉驿），"
        + "或通过 admin3.risk-report.pdf-font-path 指定 .ttf/.ttc 字体文件");
  }

  /**
   * 从 jar 内 classpath 加载打包的中文字体：先释放到临时文件，再走与系统字体相同的加载逻辑。
   * 临时文件在文档保存完成后随 FontResource.close 一并删除。
   */
  private FontResource loadBundledFont(PDDocument doc) {
    try (InputStream in = getClass().getResourceAsStream(BUNDLED_FONT_RESOURCE)) {
      if (in == null) {
        return null;
      }
      File temp = File.createTempFile("admin3-cjk-font-", ".ttf");
      Files.copy(in, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
      FontResource resource = tryLoadFont(doc, temp);
      if (resource == null) {
        Files.deleteIfExists(temp.toPath());
        return null;
      }
      return new FontResource(resource.font(), null, temp);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private FontResource tryLoadFont(PDDocument doc, File file) throws IOException {
    if (!file.isFile()) {
      return null;
    }
    String name = file.getName().toLowerCase(Locale.ROOT);
    if (name.endsWith(".ttc")) {
      TrueTypeCollection collection = new TrueTypeCollection(file);
      try {
        TrueTypeFont ttf = firstFont(collection);
        if (ttf == null) {
          collection.close();
          return null;
        }
        return new FontResource(PDType0Font.load(doc, ttf, true), collection, null);
      } catch (IOException | RuntimeException e) {
        try {
          collection.close();
        } catch (IOException ignored) {
          // 忽略关闭失败，继续尝试下一个候选字体
        }
        return null;
      }
    }
    try {
      return new FontResource(PDType0Font.load(doc, file), null, null);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private static TrueTypeFont firstFont(TrueTypeCollection collection) throws IOException {
    final TrueTypeFont[] holder = new TrueTypeFont[1];
    collection.processAllFonts(ttf -> {
      if (holder[0] == null) {
        holder[0] = ttf;
      }
    });
    return holder[0];
  }

  /**
   * 极简 PDF 排版器：A4 纵向，按分组绘制「编码 / 指标 / 数值 / 口径说明」表格，自动换行与分页。
   */
  private static final class PdfReportWriter {
    private static final float MARGIN = 40f;
    private static final float CONTENT_WIDTH = PDRectangle.A4.getWidth() - MARGIN * 2;
    private static final float CONTENT_HEIGHT = PDRectangle.A4.getHeight() - MARGIN * 2;
    private static final float FOOTER_SPACE = 24f;
    private static final float LINE_GAP = 1.35f;
    private static final float CELL_PAD = 4f;
    private static final float[] COL_WIDTHS = {38f, 100f, 150f, 227f};
    private static final float TABLE_SIZE = 8.2f;
    private static final Color DARK = new Color(0x30, 0x31, 0x33);
    private static final Color GRAY = new Color(0x90, 0x93, 0x99);
    private static final Color DANGER = new Color(0xF5, 0x6C, 0x6C);
    private static final Color WARN = new Color(0xE6, 0xA2, 0x3C);
    private static final Color UNKNOWN = new Color(0x90, 0x93, 0x99);
    private static final Color BORDER = new Color(0xE4, 0xE7, 0xED);
    private static final Color HEAD_BG = new Color(0xF2, 0xF4, 0xF7);

    private final PDDocument doc;
    private final PDType0Font font;
    private final String holder;
    private PDPageContentStream cs;
    private int pageNo;
    private float y;

    private PdfReportWriter(PDDocument doc, PDType0Font font, String holder) {
      this.doc = doc;
      this.font = font;
      this.holder = holder == null ? "" : holder;
    }

    private void write(RiskMetricsResponse response) throws IOException {
      startPage();
      writeText(MARGIN, y - 18, 20, "指标统计报告", DARK);
      y -= 28;
      writeText(MARGIN, y - 8, 8.5f, "收支分析 · 与指标统计面板同源", GRAY);
      y -= 22;

      int total = 0;
      int normal = 0;
      int warn = 0;
      int danger = 0;
      int unknown = 0;
      for (MetricGroup group : response.groups()) {
        for (RiskMetricView metric : group.metrics()) {
          total++;
          switch (metric.level() == null ? "" : metric.level()) {
            case RiskMetricModels.LEVEL_WARN -> warn++;
            case RiskMetricModels.LEVEL_DANGER -> danger++;
            case RiskMetricModels.LEVEL_UNKNOWN -> unknown++;
            default -> normal++;
          }
        }
      }

      keyValue("客户户名", response.accountHolder());
      keyValue("统计区间", response.periodStart() + " ~ " + response.periodEnd());
      keyValue("完整自然月", response.completeMonths() + " 个");
      keyValue("生成时间", response.generatedAt() == null
        ? "" : response.generatedAt().format(DISPLAY_TIME));
      keyValue("数据版本", String.valueOf(response.dataVersion()));
      keyValue("指标统计", "共 " + total + " 项 · 正常 " + normal + " · 关注 " + warn
        + " · 高风险 " + danger + " · 数据不足 " + unknown);
      paragraph("口径说明：" + nullToEmpty(response.periodNote()), 8.5f, GRAY, 4f);
      for (String warning : response.warnings()) {
        paragraph("提示：" + warning, 8.5f, WARN, 2f);
      }
      y -= 4;

      for (MetricGroup group : response.groups()) {
        drawGroup(group);
      }
      finish();
    }

    private void drawGroup(MetricGroup group) throws IOException {
      ensure(52);
      y -= 6;
      writeText(MARGIN, y - 11, 11.5f, group.code() + " " + group.name(), DARK);
      long danger = group.metrics().stream()
        .filter(m -> RiskMetricModels.LEVEL_DANGER.equals(m.level())).count();
      long warn = group.metrics().stream()
        .filter(m -> RiskMetricModels.LEVEL_WARN.equals(m.level())).count();
      StringBuilder summary = new StringBuilder(group.metrics().size() + " 项");
      if (danger > 0) {
        summary.append(" · 高风险 ").append(danger);
      }
      if (warn > 0) {
        summary.append(" · 关注 ").append(warn);
      }
      String summaryText = summary.toString();
      float summaryWidth = stringWidth(summaryText, 8.5f);
      writeText(MARGIN + CONTENT_WIDTH - summaryWidth, y - 10, 8.5f, summaryText, GRAY);
      y -= 17;
      drawLine(MARGIN, y, MARGIN + CONTENT_WIDTH);
      y -= 7;
      drawTableHeader();
      for (RiskMetricView metric : group.metrics()) {
        drawMetricRow(metric);
      }
    }

    private void drawTableHeader() throws IOException {
      if (y - 18 < MARGIN + FOOTER_SPACE) {
        startPage();
      }
      List<List<String>> cells = List.of(
        List.of("编码"), List.of("指标"), List.of("数值"), List.of("口径说明"));
      drawRow(cells, 18f, true, -1, DARK);
    }

    private void drawMetricRow(RiskMetricView metric) throws IOException {
      String level = levelLabel(metric.level());
      String value = nullToEmpty(metric.valueText());
      // 部分指标的 valueText 已自带「数据不足」等说明，避免重复追加级别
      if (!level.isEmpty() && !value.contains(level)) {
        value = value + "（" + level + "）";
      }
      String[] raw = {nullToEmpty(metric.code()), nullToEmpty(metric.name()), value,
        nullToEmpty(metric.note())};
      List<List<String>> cells = new ArrayList<>(raw.length);
      int maxLines = 1;
      for (int i = 0; i < raw.length; i++) {
        List<String> lines = wrap(raw[i], TABLE_SIZE, COL_WIDTHS[i] - CELL_PAD * 2);
        cells.add(lines);
        maxLines = Math.max(maxLines, lines.size());
      }
      // 异常长的说明截断，避免单行超过整页高度
      int lineLimit = (int) ((CONTENT_HEIGHT - 40) / (TABLE_SIZE * LINE_GAP));
      if (maxLines > lineLimit) {
        maxLines = lineLimit;
        List<List<String>> clipped = new ArrayList<>(cells.size());
        for (List<String> lines : cells) {
          if (lines.size() > lineLimit) {
            List<String> part = new ArrayList<>(lines.subList(0, lineLimit));
            part.set(lineLimit - 1, part.get(lineLimit - 1) + "…");
            clipped.add(part);
          } else {
            clipped.add(lines);
          }
        }
        cells = clipped;
      }
      float rowHeight = maxLines * TABLE_SIZE * LINE_GAP + CELL_PAD * 2;
      if (y - rowHeight < MARGIN + FOOTER_SPACE) {
        startPage();
        drawTableHeader();
      }
      Color valueColor = switch (metric.level() == null ? "" : metric.level()) {
        case RiskMetricModels.LEVEL_DANGER -> DANGER;
        case RiskMetricModels.LEVEL_WARN -> WARN;
        case RiskMetricModels.LEVEL_UNKNOWN -> UNKNOWN;
        default -> DARK;
      };
      drawRow(cells, rowHeight, false, 2, valueColor);
    }

    private void drawRow(List<List<String>> cells, float rowHeight, boolean header,
                         int colorColumn, Color color) throws IOException {
      float top = y;
      float bottom = top - rowHeight;
      if (header) {
        cs.setNonStrokingColor(HEAD_BG);
        cs.addRect(MARGIN, bottom, CONTENT_WIDTH, rowHeight);
        cs.fill();
      }
      float x = MARGIN;
      for (int i = 0; i < cells.size(); i++) {
        float width = COL_WIDTHS[i];
        writeText(x + CELL_PAD, top - CELL_PAD - TABLE_SIZE, TABLE_SIZE,
          cells.get(i).isEmpty() ? "" : cells.get(i).get(0), i == colorColumn ? color : DARK);
        for (int line = 1; line < cells.get(i).size(); line++) {
          writeText(x + CELL_PAD, top - CELL_PAD - TABLE_SIZE - line * TABLE_SIZE * LINE_GAP,
            TABLE_SIZE, cells.get(i).get(line), i == colorColumn ? color : DARK);
        }
        x += width;
      }
      cs.setStrokingColor(BORDER);
      cs.setLineWidth(0.5f);
      cs.moveTo(MARGIN, top);
      cs.lineTo(MARGIN + CONTENT_WIDTH, top);
      cs.moveTo(MARGIN, bottom);
      cs.lineTo(MARGIN + CONTENT_WIDTH, bottom);
      x = MARGIN;
      for (float width : COL_WIDTHS) {
        cs.moveTo(x, top);
        cs.lineTo(x, bottom);
        x += width;
      }
      cs.moveTo(MARGIN + CONTENT_WIDTH, top);
      cs.lineTo(MARGIN + CONTENT_WIDTH, bottom);
      cs.stroke();
      y = bottom;
    }

    private void keyValue(String key, String value) throws IOException {
      ensure(16);
      writeText(MARGIN, y - 9, 9, key, GRAY);
      List<String> lines = wrap(nullToEmpty(value), 9, CONTENT_WIDTH - 64);
      for (String line : lines) {
        ensure(14);
        writeText(MARGIN + 64, y - 9, 9, line, DARK);
        y -= 14;
      }
    }

    private void paragraph(String text, float size, Color color, float after) throws IOException {
      for (String line : wrap(text, size, CONTENT_WIDTH - 4)) {
        ensure(size * LINE_GAP + 2);
        writeText(MARGIN + 4, y - size, size, line, color);
        y -= size * LINE_GAP;
      }
      y -= after;
    }

    private void ensure(float height) throws IOException {
      if (y - height < MARGIN + FOOTER_SPACE) {
        startPage();
      }
    }

    private void startPage() throws IOException {
      if (cs != null) {
        cs.close();
      }
      PDPage page = new PDPage(PDRectangle.A4);
      doc.addPage(page);
      pageNo++;
      cs = new PDPageContentStream(doc, page);
      y = PDRectangle.A4.getHeight() - MARGIN;
      if (pageNo > 1) {
        writeText(MARGIN, y - 9, 8, "指标统计报告 · " + holder, GRAY);
        y -= 22;
      }
    }

    private void finish() throws IOException {
      if (cs != null) {
        cs.close();
        cs = null;
      }
      int pages = doc.getNumberOfPages();
      for (int i = 1; i <= pages; i++) {
        try (PDPageContentStream footer = new PDPageContentStream(doc, doc.getPage(i - 1),
          PDPageContentStream.AppendMode.APPEND, true, true)) {
          String text = "指标统计报告 · 第 " + i + " 页 / 共 " + pages + " 页";
          float size = 8f;
          footer.beginText();
          footer.setFont(font, size);
          footer.setNonStrokingColor(GRAY);
          footer.newLineAtOffset(MARGIN + (CONTENT_WIDTH - stringWidth(text, size)) / 2, 24);
          footer.showText(text);
          footer.endText();
        }
      }
    }

    private void drawLine(float x1, float y1, float x2) throws IOException {
      cs.setStrokingColor(BORDER);
      cs.setLineWidth(0.5f);
      cs.moveTo(x1, y1);
      cs.lineTo(x2, y1);
      cs.stroke();
    }

    private void writeText(float x, float y, float size, String text, Color color)
      throws IOException {
      cs.beginText();
      cs.setFont(font, size);
      cs.setNonStrokingColor(color);
      cs.newLineAtOffset(x, y);
      cs.showText(sanitize(text));
      cs.endText();
    }

    private float stringWidth(String text, float size) throws IOException {
      return font.getStringWidth(sanitize(text)) / 1000f * size;
    }

    private List<String> wrap(String text, float size, float maxWidth) throws IOException {
      List<String> result = new ArrayList<>();
      String safe = sanitize(text);
      if (safe.isEmpty()) {
        result.add("");
        return result;
      }
      for (String paragraph : safe.split("\r?\n", -1)) {
        if (paragraph.isEmpty()) {
          result.add("");
          continue;
        }
        StringBuilder line = new StringBuilder();
        float width = 0;
        for (int i = 0; i < paragraph.length(); ) {
          int codePoint = paragraph.codePointAt(i);
          int charCount = Character.charCount(codePoint);
          String ch = paragraph.substring(i, i + charCount);
          float charWidth = font.getStringWidth(ch) / 1000f * size;
          if (width + charWidth > maxWidth && line.length() > 0) {
            result.add(line.toString());
            line.setLength(0);
            width = 0;
          }
          line.append(ch);
          width += charWidth;
          i += charCount;
        }
        result.add(line.toString());
      }
      return result;
    }

    /** 过滤字体不支持的字符，避免 showText 抛异常导致整份报告导出失败 */
    private String sanitize(String text) {
      if (text == null || text.isEmpty()) {
        return "";
      }
      StringBuilder builder = new StringBuilder(text.length());
      for (int i = 0; i < text.length(); ) {
        int codePoint = text.codePointAt(i);
        int charCount = Character.charCount(codePoint);
        if (codePoint == '\n' || codePoint == '\r') {
          builder.appendCodePoint(codePoint);
          i += charCount;
          continue;
        }
        String ch = text.substring(i, i + charCount);
        try {
          // 以实际编码结果为准：部分字体 hasGlyph 为 true 但 encode 仍会失败
          font.getStringWidth(ch);
          builder.append(ch);
        } catch (IOException | RuntimeException e) {
          builder.append('?');
        }
        i += charCount;
      }
      return builder.toString();
    }

    private static String nullToEmpty(String value) {
      return value == null ? "" : value;
    }
  }

  private void writeOverview(Workbook workbook, CellStyle header, RiskMetricsResponse response) {
    Sheet sheet = workbook.createSheet("报告概览");
    int rowIndex = 0;
    rowIndex = kv(sheet, header, rowIndex, "客户户名", response.accountHolder());
    rowIndex = kv(sheet, header, rowIndex, "统计区间",
      response.periodStart() + " ~ " + response.periodEnd());
    rowIndex = kv(sheet, header, rowIndex, "完整自然月", String.valueOf(response.completeMonths()));
    rowIndex = kv(sheet, header, rowIndex, "数据版本", String.valueOf(response.dataVersion()));
    rowIndex = kv(sheet, header, rowIndex, "生成时间", String.valueOf(response.generatedAt()));
    rowIndex = kv(sheet, header, rowIndex, "口径说明", response.periodNote());
    long normal = 0;
    long warn = 0;
    long danger = 0;
    long unknown = 0;
    int total = 0;
    for (MetricGroup group : response.groups()) {
      for (RiskMetricView metric : group.metrics()) {
        total++;
        switch (metric.level() == null ? "" : metric.level()) {
          case RiskMetricModels.LEVEL_WARN -> warn++;
          case RiskMetricModels.LEVEL_DANGER -> danger++;
          case RiskMetricModels.LEVEL_UNKNOWN -> unknown++;
          default -> normal++;
        }
      }
    }
    rowIndex = kv(sheet, header, rowIndex, "指标总数", String.valueOf(total));
    rowIndex = kv(sheet, header, rowIndex, "正常/关注/高风险/数据不足",
      normal + " / " + warn + " / " + danger + " / " + unknown);
    for (String warning : response.warnings()) {
      rowIndex = kv(sheet, header, rowIndex, "提示", warning);
    }
  }

  private static int kv(Sheet sheet, CellStyle header, int rowIndex, String key, String value) {
    Row row = sheet.createRow(rowIndex);
    Cell keyCell = row.createCell(0);
    keyCell.setCellValue(key);
    keyCell.setCellStyle(header);
    row.createCell(1).setCellValue(value == null ? "" : value);
    return rowIndex + 1;
  }

  private void writeMetrics(Workbook workbook, CellStyle header, CellStyle moneyStyle,
                            String sheetName, List<MetricGroup> groups) {
    Sheet sheet = workbook.createSheet(sheetName);
    Row head = sheet.createRow(0);
    String[] columns = {"维度", "编码", "指标", "数值展示", "级别", "口径说明"};
    for (int i = 0; i < columns.length; i++) {
      Cell cell = head.createCell(i);
      cell.setCellValue(columns[i]);
      cell.setCellStyle(header);
    }
    int rowIndex = 1;
    for (MetricGroup group : groups) {
      for (RiskMetricView metric : group.metrics()) {
        Row row = sheet.createRow(rowIndex++);
        row.createCell(0).setCellValue(group.name());
        row.createCell(1).setCellValue(metric.code());
        row.createCell(2).setCellValue(metric.name());
        row.createCell(3).setCellValue(metric.valueText() == null ? "" : metric.valueText());
        row.createCell(4).setCellValue(levelLabel(metric.level()));
        row.createCell(5).setCellValue(metric.note() == null ? "" : metric.note());
        if (!metric.items().isEmpty()) {
          rowIndex = writeItems(sheet, header, moneyStyle, rowIndex, metric);
        }
      }
    }
  }

  private int writeItems(Sheet sheet, CellStyle header, CellStyle moneyStyle, int rowIndex,
                         RiskMetricView metric) {
    Row head = sheet.createRow(rowIndex++);
    String[] columns = {"明细名称", "收入", "支出", "笔数/个数", "金额/指数", "说明"};
    for (int i = 0; i < columns.length; i++) {
      Cell cell = head.createCell(i);
      cell.setCellValue(columns[i]);
      cell.setCellStyle(header);
    }
    int limit = Math.min(metric.items().size(), 30);
    for (int i = 0; i < limit; i++) {
      MetricItem item = metric.items().get(i);
      Row row = sheet.createRow(rowIndex++);
      row.createCell(0).setCellValue(item.name() == null ? "" : item.name());
      writeNumber(row, 1, item.income(), moneyStyle);
      writeNumber(row, 2, item.expense(), moneyStyle);
      if (item.count() != null) {
        row.createCell(3).setCellValue(item.count());
      }
      writeNumber(row, 4, item.amount(), moneyStyle);
      row.createCell(5).setCellValue(item.extra() == null ? "" : item.extra());
    }
    return rowIndex;
  }

  private static void writeNumber(Row row, int column, BigDecimal value, CellStyle style) {
    if (value != null) {
      Cell cell = row.createCell(column);
      cell.setCellValue(value.doubleValue());
      cell.setCellStyle(style);
    }
  }

  private static List<MetricGroup> pick(List<MetricGroup> groups, String... codes) {
    List<String> wanted = List.of(codes);
    List<MetricGroup> result = new ArrayList<>();
    for (MetricGroup group : groups) {
      if (wanted.contains(group.code())) {
        result.add(group);
      }
    }
    return result;
  }

  private static String levelLabel(String level) {
    if (level == null) {
      return "";
    }
    return switch (level) {
      case RiskMetricModels.LEVEL_WARN -> "关注";
      case RiskMetricModels.LEVEL_DANGER -> "高风险";
      case RiskMetricModels.LEVEL_UNKNOWN -> "数据不足";
      default -> "正常";
    };
  }

  private static String safeName(String name) {
    if (name == null || name.isBlank()) {
      return "客户";
    }
    return name.replaceAll("[\\\\/:*?\"<>|]", "_");
  }

  private static CellStyle headerStyle(Workbook workbook) {
    CellStyle style = workbook.createCellStyle();
    Font font = workbook.createFont();
    font.setBold(true);
    style.setFont(font);
    style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
    style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    return style;
  }

  private static CellStyle moneyStyle(Workbook workbook) {
    CellStyle style = workbook.createCellStyle();
    DataFormat format = workbook.createDataFormat();
    style.setDataFormat(format.getFormat("#,##0.00"));
    return style;
  }

  public record ExportResult(byte[] content, String fileName) {
  }
}
