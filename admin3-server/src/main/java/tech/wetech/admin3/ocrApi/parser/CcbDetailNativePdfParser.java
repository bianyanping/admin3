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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国建设银行企业网银「账户明细信息」宽表版原生 PDF 解析器。
 *
 * <p>与 {@link CcbLegacyNativePdfParser} 支持的稀疏版式不同，这份版式每行有 17 列：
 * 账号 / 交易时间 / 借方发生额 / 贷方发生额 / 余额 / 币种 / 对方户名 / 对方账号 /
 * 对方开户机构 / 记账日期 / 摘要 / 备注 / 明细编号-交易流水号 / 企业流水号 / 凭证种类 /
 * 凭证号 / 交易介质。表头有「对方开户机构」「交易流水号」等列，列起点整体右移。
 *
 * <p>解析思路仍以「余额」列为行锚点：余额列每笔只出现一次，按锚点纵向分带，再把各列折行
 * 碎片按坐标拼回单元格；借方发生额记为负数、贷方发生额记为正数。
 */
public final class CcbDetailNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile(
    "本方户名[：:]\\s*([^\\s\\u00A0\\u3000]+)");
  private static final Pattern RANGE = Pattern.compile(
    "查询时[段间][^0-9]*\\s*(\\d{8})\\s*[-~至 ]\\s*(\\d{8})");
  private static final Pattern MONEY = Pattern.compile("-?\\d[\\d,]*\\.\\d{1,2}");
  private static final Pattern MONEY_FRAGMENT = Pattern.compile(
    "-?(\\d[\\d,]*(\\.\\d*)?|\\.\\d+)");
  private static final Pattern INTEGER_DOT = Pattern.compile("-?\\d[\\d,]*\\.");
  private static final Pattern INTEGER_PREFIX = Pattern.compile("-?\\d[\\d,]*");
  private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+");
  private static final Pattern FRACTION_ONLY = Pattern.compile("\\.\\d+");
  private static final Pattern DATE8 = Pattern.compile("\\d{8}");
  private static final Pattern TIME = Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}");

  /** 列范围（按字符中心 x 判断），取自该版式表头/数据行的坐标 */
  private static final float[] ACCOUNT = {18f, 56f};
  private static final float[] DATETIME = {56f, 87f};
  private static final float[] DEBIT = {87f, 119f};
  private static final float[] CREDIT = {119f, 150f};
  private static final float[] BALANCE = {150f, 183f};
  private static final float[] CURRENCY = {183f, 212f};
  private static final float[] CP_NAME = {212f, 247f};
  private static final float[] CP_ACCOUNT = {247f, 281f};
  private static final float[] CP_BANK = {281f, 313f};
  private static final float[] BOOK_DATE = {313f, 344f};
  private static final float[] SUMMARY = {344f, 375f};
  private static final float[] REMARK = {375f, 410f};

  /** 同一单元格折行间距约 8pt；相邻两笔的单元格间距明显更大，用 10pt 分簇 */
  private static final float CLUSTER_GAP = 10f;

  /** 页脚/页眉/合计说明行（会横跨表格列）：整行丢弃 */
  private static final String[] NOTE_MARKERS = {
    "温馨提示", "本次查询时间", "明细文件下载时间", "仅为查询时间段内", "打印日期"
  };

  private CcbDetailNativePdfParser() {
  }

  /** 仅从首页文本判断是否属于本版式，避免把老版稀疏明细或新版对账单路由过来 */
  public static boolean supports(File pdfFile) {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc).replaceAll("\\s+", "");
      return text.contains("户机构") && text.contains("借方发生额")
        && text.contains("交易流水号");
    } catch (Exception e) {
      return false;
    }
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    header.setBankName("中国建设银行");
    List<TransactionDTO> transactions = new ArrayList<>();

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      String fullText = stripper.getText(doc);
      fillHeader(fullText, header);

      List<Chunk> chunks = readChunks(doc);
      buildTransactions(chunks, transactions, header);
      dto.setRawOcrText(fullText);
    }

    if (header.getStartDate() == null && !transactions.isEmpty()) {
      header.setStartDate(transactions.get(0).getTransDate());
    }
    if (header.getEndDate() == null && !transactions.isEmpty()) {
      header.setEndDate(transactions.get(transactions.size() - 1).getTransDate());
    }

    dto.setHeader(header);
    dto.setSummary(fillSummary(transactions));
    dto.setTransactions(transactions);
    return dto;
  }

  // ==================== 文本碎片 ====================

  private static final class Chunk {
    int page;
    float x0;
    float x1;
    float cx;
    float y;
    String text;
  }

  private static List<Chunk> readChunks(PDDocument doc) throws IOException {
    List<Chunk> chunks = new ArrayList<>();
    for (int page = 1; page <= doc.getNumberOfPages(); page++) {
      List<TextPosition> glyphs = new ArrayList<>();
      PDFTextStripper collector = new PDFTextStripper() {
        @Override
        protected void processTextPosition(TextPosition text) {
          glyphs.add(text);
        }
      };
      collector.setSortByPosition(true);
      collector.setStartPage(page);
      collector.setEndPage(page);
      collector.getText(doc);

      // 先按 y 分行：同一行不同列的基线可能相差 1pt 左右，若直接按 y 排序再顺序扫描，
      // 右侧列会先出现、左侧列后出现，x 回退时会把两列粘成一个碎片。
      glyphs.sort(Comparator.comparingDouble(TextPosition::getYDirAdj)
        .thenComparingDouble(TextPosition::getXDirAdj));
      List<List<TextPosition>> lines = new ArrayList<>();
      List<TextPosition> line = new ArrayList<>();
      float lineY = Float.NaN;
      for (TextPosition glyph : glyphs) {
        if (line.isEmpty() || glyph.getYDirAdj() - lineY > 2.5f) {
          if (!line.isEmpty()) {
            lines.add(line);
          }
          line = new ArrayList<>();
          lineY = glyph.getYDirAdj();
        }
        line.add(glyph);
      }
      if (!line.isEmpty()) {
        lines.add(line);
      }

      for (List<TextPosition> row : lines) {
        row.sort(Comparator.comparingDouble(TextPosition::getXDirAdj));
        float rowY = row.get(0).getYDirAdj();
        Chunk current = null;
        float lastEnd = -1f;
        for (TextPosition glyph : row) {
          float x0 = glyph.getXDirAdj();
          float x1 = x0 + glyph.getWidthDirAdj();
          boolean newChunk = current == null || x0 < lastEnd || x0 - lastEnd > 3.5f;
          if (newChunk) {
            current = new Chunk();
            current.page = page;
            current.x0 = x0;
            current.x1 = x1;
            current.y = rowY;
            current.text = glyph.getUnicode();
            chunks.add(current);
          } else {
            current.x1 = Math.max(current.x1, x1);
            current.text += glyph.getUnicode();
          }
          lastEnd = x1;
        }
      }
    }
    chunks.sort(Comparator.comparingInt((Chunk c) -> c.page)
      .thenComparingDouble(c -> c.y)
      .thenComparingDouble(c -> c.x0));
    for (Chunk c : chunks) {
      c.cx = (c.x0 + c.x1) / 2f;
    }
    return chunks;
  }

  /** 丢弃横跨表格列的说明行（页眉、页脚、合计行） */
  private static void dropNoteLines(List<Chunk> chunks) {
    if (chunks.isEmpty()) {
      return;
    }
    List<Chunk> line = new ArrayList<>();
    List<Chunk> remove = new ArrayList<>();
    float lineY = Float.NaN;
    int linePage = -1;
    for (Chunk c : chunks) {
      boolean sameLine = c.page == linePage && Math.abs(c.y - lineY) <= 1.5f;
      if (!sameLine) {
        if (isNoteLine(line)) {
          remove.addAll(line);
        }
        line = new ArrayList<>();
        lineY = c.y;
        linePage = c.page;
      }
      line.add(c);
    }
    if (isNoteLine(line)) {
      remove.addAll(line);
    }
    if (!remove.isEmpty()) {
      chunks.removeAll(remove);
    }
  }

  private static boolean isNoteLine(List<Chunk> line) {
    if (line.isEmpty()) {
      return false;
    }
    StringBuilder sb = new StringBuilder();
    for (Chunk c : line) {
      sb.append(c.text);
    }
    String text = sb.toString().replaceAll("\\s+", "");
    for (String marker : NOTE_MARKERS) {
      if (text.contains(marker)) {
        return true;
      }
    }
    return false;
  }

  // ==================== 行还原 ====================

  private static void buildTransactions(List<Chunk> all, List<TransactionDTO> out,
                                        StatementHeader header) {
    dropNoteLines(all);
    Map<Integer, List<Chunk>> byPage = new LinkedHashMap<>();
    for (Chunk c : all) {
      byPage.computeIfAbsent(c.page, k -> new ArrayList<>()).add(c);
    }

    int seq = 0;
    for (List<Chunk> pageChunks : byPage.values()) {
      List<Chunk> anchors = balanceAnchors(pageChunks);
      if (anchors.isEmpty()) {
        continue;
      }
      // 页脚（页码、打印编号、网点名）在最后一条明细下方，整段丢弃，避免拼到最后一笔
      float footerTop = anchors.get(anchors.size() - 1).y + 30f;
      pageChunks.removeIf(c -> c.y > footerTop);

      Map<Float, List<Chunk>> bands = new LinkedHashMap<>();
      for (Chunk anchor : anchors) {
        bands.computeIfAbsent(Math.round(anchor.y * 2) / 2f, k -> new ArrayList<>());
      }
      List<Float> anchorYs = new ArrayList<>(bands.keySet());
      anchorYs.sort(Float::compare);

      // 表头在每页顶部重复出现，若参与聚类会被并到第一笔交易上
      float bodyTop = anchorYs.get(0) - 22f;
      for (float[] range : new float[][]{ACCOUNT, DATETIME, DEBIT, CREDIT, BALANCE,
        CURRENCY, CP_NAME, CP_ACCOUNT, CP_BANK, BOOK_DATE, SUMMARY, REMARK}) {
        assignClustersToAnchors(columnFrom(pageChunks, range, bodyTop), anchorYs, bands);
      }

      for (Float y : anchorYs) {
        List<Chunk> band = bands.get(y);
        band.sort(Comparator.comparingDouble((Chunk c) -> c.y).thenComparingDouble(c -> c.x0));

        BigDecimal balance = parseAmount(join(moneyFragments(band, BALANCE), "", true));
        String dateTime = join(column(band, DATETIME), "", true);
        Matcher dm = DATE8.matcher(dateTime);
        if (balance == null || !dm.find()) {
          continue;
        }
        LocalDate date = toDate(dm.group());
        Matcher tm = TIME.matcher(dateTime);
        String time = tm.find() ? normalizeTime(tm.group()) : null;

        BigDecimal debit = parseAmount(join(moneyFragments(band, DEBIT), "", true));
        BigDecimal credit = parseAmount(join(moneyFragments(band, CREDIT), "", true));
        if (debit == null) {
          debit = BigDecimal.ZERO;
        }
        if (credit == null) {
          credit = BigDecimal.ZERO;
        }
        if (debit.signum() == 0 && credit.signum() == 0) {
          continue;
        }
        BigDecimal amount = credit.signum() > 0 ? credit : debit.negate();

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
        tx.setDirection(amount.signum() > 0 ? "入" : "出");
        tx.setCounterpartyName(clean(join(column(band, CP_NAME), "", true)));
        tx.setCounterpartyAccount(clean(join(column(band, CP_ACCOUNT), "", true)));
        tx.setSummary(clean(join(column(band, SUMMARY), "", true)));
        tx.setRemark(clean(join(column(band, REMARK), "", true)));
        out.add(tx);

        if (header.getAccountNo() == null) {
          String account = clean(join(column(band, ACCOUNT), "", true));
          if (account != null) {
            account = account.replaceAll("[^0-9]", "");
            if (account.length() >= 8) {
              header.setAccountNo(account);
            }
          }
        }
      }
    }
  }

  private static boolean inColumn(Chunk c, float[] range) {
    return c.cx >= range[0] && c.cx < range[1];
  }

  /**
   * 识别余额列里的行锚点碎片。余额通常一行完整；大额余额可能折成
   * 「整数.」+「纯数字续行」或「纯整数」+「.小数」两行，两种形态都要识别。
   */
  private static List<Chunk> balanceAnchors(List<Chunk> pageChunks) {
    List<Chunk> column = new ArrayList<>();
    for (Chunk c : pageChunks) {
      if (inColumn(c, BALANCE)) {
        column.add(c);
      }
    }
    column.sort(Comparator.comparingDouble((Chunk c) -> c.y).thenComparingDouble(c -> c.x0));
    List<Chunk> anchors = new ArrayList<>();
    for (int i = 0; i < column.size(); i++) {
      Chunk c = column.get(i);
      String text = c.text.trim();
      if (MONEY.matcher(text).matches()) {
        anchors.add(c);
        continue;
      }
      if (i + 1 >= column.size()) {
        continue;
      }
      Chunk next = column.get(i + 1);
      if (next.y - c.y > CLUSTER_GAP) {
        continue;
      }
      String nextText = next.text.trim();
      if (INTEGER_DOT.matcher(text).matches() && DIGITS_ONLY.matcher(nextText).matches()) {
        anchors.add(c);
        continue;
      }
      if (INTEGER_PREFIX.matcher(text).matches() && FRACTION_ONLY.matcher(nextText).matches()) {
        anchors.add(c);
      }
    }
    return anchors;
  }

  private static void assignClustersToAnchors(List<Chunk> columnChunks, List<Float> anchors,
                                              Map<Float, List<Chunk>> bands) {
    if (columnChunks.isEmpty() || anchors.isEmpty()) {
      return;
    }
    columnChunks.sort(Comparator.comparingDouble((Chunk c) -> c.y).thenComparingDouble(c -> c.x0));
    List<Chunk> cluster = new ArrayList<>();
    float lastY = Float.NaN;
    for (Chunk c : columnChunks) {
      if (!cluster.isEmpty() && c.y - lastY > CLUSTER_GAP) {
        assignCluster(cluster, anchors, bands);
        cluster = new ArrayList<>();
      }
      cluster.add(c);
      lastY = c.y;
    }
    if (!cluster.isEmpty()) {
      assignCluster(cluster, anchors, bands);
    }
  }

  private static void assignCluster(List<Chunk> cluster, List<Float> anchors,
                                    Map<Float, List<Chunk>> bands) {
    float sum = 0f;
    for (Chunk c : cluster) {
      sum += c.y;
    }
    float centroid = sum / cluster.size();
    float best = anchors.get(0);
    float bestDistance = Float.MAX_VALUE;
    for (Float anchor : anchors) {
      float distance = Math.abs(anchor - centroid);
      if (distance < bestDistance) {
        bestDistance = distance;
        best = anchor;
      }
    }
    bands.get(best).addAll(cluster);
  }

  private static List<Chunk> column(List<Chunk> band, float[] range) {
    List<Chunk> result = new ArrayList<>();
    for (Chunk c : band) {
      if (inColumn(c, range)) {
        result.add(c);
      }
    }
    return result;
  }

  private static List<Chunk> columnFrom(List<Chunk> chunks, float[] range, float minY) {
    List<Chunk> result = new ArrayList<>();
    for (Chunk c : chunks) {
      if (c.y >= minY && inColumn(c, range)) {
        result.add(c);
      }
    }
    return result;
  }

  private static List<Chunk> moneyFragments(List<Chunk> band, float[] range) {
    List<Chunk> result = new ArrayList<>();
    for (Chunk c : band) {
      if (inColumn(c, range) && MONEY_FRAGMENT.matcher(c.text.trim()).matches()) {
        result.add(c);
      }
    }
    return result;
  }

  private static String join(List<Chunk> chunks, String separator, boolean ordered) {
    if (chunks == null || chunks.isEmpty()) {
      return "";
    }
    List<Chunk> list = new ArrayList<>(chunks);
    if (ordered) {
      list.sort(Comparator.comparingDouble((Chunk c) -> c.y).thenComparingDouble(c -> c.x0));
    }
    StringBuilder sb = new StringBuilder();
    for (Chunk c : list) {
      String t = c.text;
      if (t == null || t.isBlank()) {
        continue;
      }
      sb.append(separator).append(t.trim());
    }
    return sb.toString();
  }

  // ==================== 页眉 / 工具 ====================

  private static void fillHeader(String text, StatementHeader header) {
    if (text == null) {
      return;
    }
    Matcher m = HOLDER.matcher(text);
    if (m.find()) {
      header.setAccountHolder(m.group(1).trim());
    }
    m = RANGE.matcher(text);
    if (m.find()) {
      header.setStartDate(toDate(m.group(1)));
      header.setEndDate(toDate(m.group(2)));
    }
    header.setCurrency("人民币");
  }

  private static LocalDate toDate(String yyyymmdd) {
    try {
      return LocalDate.of(
        Integer.parseInt(yyyymmdd.substring(0, 4)),
        Integer.parseInt(yyyymmdd.substring(4, 6)),
        Integer.parseInt(yyyymmdd.substring(6, 8)));
    } catch (Exception e) {
      return null;
    }
  }

  private static String normalizeTime(String time) {
    String[] parts = time.split(":");
    if (parts.length != 3) {
      return time;
    }
    return String.format("%02d:%02d:%02d",
      Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
      Integer.parseInt(parts[2]));
  }

  private static BigDecimal parseAmount(String raw) {
    if (raw == null) {
      return null;
    }
    String t = raw.replaceAll("[\\s,\\u00A0\\u3000]", "");
    if (t.isEmpty() || !t.matches("-?\\d+(\\.\\d+)?")) {
      return null;
    }
    try {
      return new BigDecimal(t);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String clean(String s) {
    if (s == null) {
      return null;
    }
    String v = s.replaceAll("[\\s\\u00A0\\u3000]+", "").trim();
    return v.isEmpty() ? null : v;
  }

  private static StatementSummary fillSummary(List<TransactionDTO> txs) {
    StatementSummary summary = new StatementSummary();
    int incomeCount = 0;
    int expenseCount = 0;
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    for (TransactionDTO tx : txs) {
      BigDecimal a = tx.getAmount();
      if (a == null || a.signum() == 0) {
        continue;
      }
      if (a.signum() > 0) {
        incomeCount++;
        income = income.add(a);
      } else {
        expenseCount++;
        expense = expense.add(a.negate());
      }
    }
    summary.setTotalIncome(income);
    summary.setTotalExpense(expense);
    summary.setIncomeCount(incomeCount);
    summary.setExpenseCount(expenseCount);
    return summary;
  }
}
