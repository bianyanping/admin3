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
 * 中国建设银行「账户明细信息」老版活期明细原生 PDF 解析器。
 *
 * <p>与新版对账单不同，这份版式：
 * <ul>
 *   <li>页眉用「本方户名：」而不是「户名：」，且页眉里没有账号；</li>
 *   <li>表头被拆成竖排多行（交易时/间、借方发/生额…），无法按表头标签定位；</li>
 *   <li>每笔交易按「账号 / 交易时间 / 借/贷/余额 / 对方 / 摘要」多列折行打印。</li>
 * </ul>
 *
 * <p>因此这里以「余额」列的数字为行锚点，按锚点纵向分带，再把各列碎片按坐标拼回单元格：
 * 借款发生额 → 负数，贷方发生额 → 正数，金额与余额同一行。
 */
public final class CcbLegacyNativePdfParser {

  private static final Pattern HOLDER = Pattern.compile("本方户名[：:]\\s*([^\\s]+)");
  /**
   * 查询时段匹配。建行老版 PDF 页眉/页脚里常见的写法有：
   *   查询时间段：20251201-20261130
   *   查询时段  20251201 - 20261130
   *   查询起止日期：20251201至20261130
   * 关键词用字不完全一致，统一用「查询时[段间]」兜住。
   */
  private static final Pattern RANGE = Pattern.compile(
    "查询时[段间][^0-9]*\\s*(\\d{8})\\s*[-~至 ]\\s*(\\d{8})");
  private static final Pattern MONEY = Pattern.compile("-?\\d[\\d,]*\\.\\d{1,2}");
  /** 金额单元格会被折成多个碎片（如「321721.3」+「4」），逐个碎片都要能识别 */
  private static final Pattern MONEY_FRAGMENT = Pattern.compile(
    "-?(\\d[\\d,]*(\\.\\d*)?|\\.\\d+)");
  /** 整数部分带结尾小数点（如 1007860.）：无千分位的大额余额折成「整数.」+「小数」两行 */
  private static final Pattern INTEGER_DOT = Pattern.compile("-?\\d[\\d,]*\\.");
  /** 整数部分（含无千分位形式，如 1033477）：其后可能跟「.19」形式的小数碎片 */
  private static final Pattern INTEGER_PREFIX = Pattern.compile("-?\\d[\\d,]*");
  /** 续行纯数字碎片（如 98）：接在「1007860.」之后组成完整余额 */
  private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+");
  /** 纯小数碎片（如 .80）：大额余额折成两行时的小数部分 */
  private static final Pattern FRACTION_ONLY = Pattern.compile("\\.\\d+");
  private static final Pattern DATE8 = Pattern.compile("\\d{8}");
  private static final Pattern TIME = Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}");

  /** 列范围（按字符中心 x 判断），取自该版式表头的像素位置 */
  private static final float[] ACCOUNT = {8f, 44f};
  private static final float[] DATETIME = {44f, 78f};
  private static final float[] DEBIT = {78f, 111f};
  private static final float[] CREDIT = {111f, 145f};
  // 余额列右边界留宽：七位数以上余额的末位会越过 179，落在 180 附近
  private static final float[] BALANCE = {145f, 184f};
  private static final float[] CP_NAME = {212f, 246f};
  private static final float[] CP_ACCOUNT = {246f, 281f};
  // 摘要与备注是相邻两列，分开取再分别落库，避免按行交错拼成一串
  private static final float[] SUMMARY = {350f, 384f};
  private static final float[] REMARK = {384f, 416f};

  /** 同一单元格折行间距约 8pt；相邻两笔的单元格间距明显更大，用 10pt 分簇 */
  private static final float CLUSTER_GAP = 10f;

  /** 页脚/页眉说明行（会横跨表格列、污染对方账号）：整行丢弃 */
  private static final String[] NOTE_MARKERS = {
    "温馨提示", "明细文件下载时间", "仅为查询时间段内", "打印日期"
  };

  /** 对方账号合法形态：字母/数字/掩码星号，6~32 位；不符合的内容归入备注 */
  private static final Pattern ACCOUNT_SHAPE = Pattern.compile("[0-9A-Za-z*]{4,32}");
  private static final Pattern ACCOUNT_TOKEN = Pattern.compile("[0-9A-Za-z*]{6,32}");

  private CcbLegacyNativePdfParser() {
  }

  /** 仅从首页文本判断是否属于本版式，避免把新版对账单也路由过来 */
  public static boolean supports(File pdfFile) {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String text = stripper.getText(doc);
      return text.contains("本方户名") || text.contains("账户明细信息");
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

    // 账期兜底：若 PDF 页眉里没有可解析的查询时间段，用交易列表的首末日期推出
    if (header.getStartDate() == null && !transactions.isEmpty()) {
      LocalDate min = null;
      for (TransactionDTO t : transactions) {
        if (t.getTransDate() == null) continue;
        if (min == null || t.getTransDate().isBefore(min)) min = t.getTransDate();
      }
      if (min != null) header.setStartDate(min);
    }
    if (header.getEndDate() == null && !transactions.isEmpty()) {
      LocalDate max = null;
      for (TransactionDTO t : transactions) {
        if (t.getTransDate() == null) continue;
        if (max == null || t.getTransDate().isAfter(max)) max = t.getTransDate();
      }
      if (max != null) header.setEndDate(max);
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

      glyphs.sort(Comparator.comparingDouble((TextPosition t) -> t.getYDirAdj())
        .thenComparingDouble(TextPosition::getXDirAdj));

      Chunk current = null;
      float lastEnd = -1f;
      float lastY = -999f;
      for (TextPosition glyph : glyphs) {
        float y = glyph.getYDirAdj();
        float x0 = glyph.getXDirAdj();
        float x1 = x0 + glyph.getWidthDirAdj();
        boolean newLine = Math.abs(y - lastY) > 1.5f;
        boolean newChunk = current == null || newLine || x0 - lastEnd > 3.5f;
        if (newChunk) {
          current = new Chunk();
          current.page = page;
          current.x0 = x0;
          current.x1 = x1;
          current.y = y;
          current.text = glyph.getUnicode();
          chunks.add(current);
        } else {
          current.x1 = Math.max(current.x1, x1);
          current.text += glyph.getUnicode();
        }
        lastEnd = x1;
        lastY = y;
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

  /**
   * 丢弃页脚/页眉的说明行。
   *
   * <p>这类行横跨表格的多个列，按列分带时会被聚到相邻交易上——本版式里曾把
   * 「温馨提示：明细文件下载时间为…」拼到最后一笔的对方账号，导致整份流水入库失败。
   */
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
    String text = sb.toString();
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
      // 以「余额」列的金额碎片为行锚点，同一基线的碎片合并
      Map<Float, List<Chunk>> balances = new LinkedHashMap<>();
      for (Chunk c : balanceAnchors(pageChunks)) {
        balances.computeIfAbsent(Math.round(c.y * 2) / 2f, k -> new ArrayList<>()).add(c);
      }
      if (balances.isEmpty()) {
        continue;
      }
      List<Float> anchors = new ArrayList<>(balances.keySet());
      anchors.sort(Float::compare);

      // 每列单独按纵向间距聚类，再把整簇归到最近的余额锚点。
      // 不能简单用相邻锚点中点硬切：户名/摘要会折成多行，其中一行可能正好落在两行中点上，
      // 硬切会把最后一行切到下一笔（或把下一笔首行切到本笔）。
      Map<Float, List<Chunk>> bands = new LinkedHashMap<>();
      for (Float anchor : anchors) {
        bands.put(anchor, new ArrayList<>());
      }
      // 表头（账号/交易时间/借方发生额…）在每页顶部重复出现，若参与聚类会被并到第一笔交易上
      float bodyTop = anchors.get(0) - 22f;
      for (float[] range : new float[][]{ACCOUNT, DATETIME, DEBIT, CREDIT, BALANCE,
        CP_NAME, CP_ACCOUNT, SUMMARY, REMARK}) {
        assignClustersToAnchors(columnFrom(pageChunks, range, bodyTop), anchors, bands);
      }

      for (Float y : anchors) {
        List<Chunk> band = bands.get(y);
        band.sort(Comparator.comparingDouble((Chunk c) -> c.y).thenComparingDouble(c -> c.x0));

        // 余额单元格可能被拆成多行碎片（末位数字单独成块且比首行低 8pt），要按整簇拼接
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
        // 对方账号列可能混入页脚说明（如「温馨提示：明细文件下载时间…」），
        // 只保留账号形态的片段，其余内容归入备注
        String rawAccount = clean(join(column(band, CP_ACCOUNT), "", true));
        String counterpartyAccount = null;
        String accountOverflow = null;
        if (rawAccount != null) {
          if (ACCOUNT_SHAPE.matcher(rawAccount).matches()) {
            counterpartyAccount = rawAccount;
          } else {
            Matcher accountMatcher = ACCOUNT_TOKEN.matcher(rawAccount);
            if (accountMatcher.find()) {
              counterpartyAccount = accountMatcher.group();
              accountOverflow = rawAccount.substring(0, accountMatcher.start())
                + rawAccount.substring(accountMatcher.end());
            } else {
              accountOverflow = rawAccount;
            }
          }
        }
        tx.setCounterpartyAccount(counterpartyAccount);
        tx.setSummary(clean(join(column(band, SUMMARY), "", true)));
        String remark = clean(join(column(band, REMARK), "", true));
        if (accountOverflow != null && !accountOverflow.isBlank()) {
          remark = clean((remark == null ? "" : remark) + accountOverflow);
        }
        tx.setRemark(remark);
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
   * 识别余额列里的行锚点碎片。
   *
   * <p>多数余额一行完整（含小数点，MONEY 直接匹配）；但百万级以上的大额余额会被折成两行——
   * 整数部分（如 2,135,478 / 1007860.）一行、小数部分（如 .80 / 98）下一行，整数碎片不含
   * 完整小数、无法被 MONEY 识别。若漏掉这些锚点，该笔交易的各列会被并入相邻锚点，导致
   * 余额/日期/金额拼接错乱、整笔被丢弃（表现为余额勾稽断裂）。这里补充识别：
   * 「整数.」+「纯数字续行」、「纯整数」+「.小数」两种折行形态。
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
      // 「1007860.」+「98」：本行整数部分以小数点结尾，续行是纯小数数字（无小数点）
      if (INTEGER_DOT.matcher(text).matches() && DIGITS_ONLY.matcher(nextText).matches()) {
        anchors.add(c);
        continue;
      }
      // 「1033477」+「.19」或「2,135,478」+「.80」：整数部分 + 带小数点的小数碎片
      if (INTEGER_PREFIX.matcher(text).matches() && FRACTION_ONLY.matcher(nextText).matches()) {
        anchors.add(c);
      }
    }
    return anchors;
  }

  /**
   * 把同一列中纵向连续的碎片聚成一簇（行内折行间距约 8pt，相邻两笔的单元格间距更大），
   * 再按簇的重心把整簇归到最近的余额锚点。
   */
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

  /** 取某一列里形态像金额的碎片（带内可能混有「余额」「元」等文字） */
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
