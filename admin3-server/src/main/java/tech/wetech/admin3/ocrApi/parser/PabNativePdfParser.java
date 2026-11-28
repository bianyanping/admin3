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
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 平安银行个人账户交易明细清单（原生 PDF）解析器。
 *
 * <p>版式：8 列「序号 / 交易日期 / 交易金额 / 余额 / 交易地点 / 摘要 / 备注 / 交易对手信息」，
 * 交易金额带正负号单列；交易对手信息为「开户行-户名-账号」，会折行并与相邻行共用同一视觉行。
 *
 * <p>核心处理：
 * <ol>
 *   <li>PDF 每页叠加了 PAB 水印（同字体多字号），会插入日期、金额、账号中间。
 *       按字号过滤掉 21pt 大字，并剔除穿插在正文里的 P/A/B 字母，恢复数字；</li>
 *   <li>按表头文字坐标计算列边界；同一纵坐标上被水印拆开的日期片段先按 x 拼接再作行锚点；</li>
 *   <li>最后一列按「账号结尾」切分单元格，解决折行与相邻行共用一行的合并文本；</li>
 *   <li>交易金额与余额被挤成同一个 run 时，按列中心的中点拆分字符；</li>
 *   <li>金额用余额差校正，修复被水印覆盖的末位小数。</li>
 * </ol>
 */
public final class PabNativePdfParser {

  private static final List<String> HEADER_LABELS = List.of(
    "序号", "交易日期", "交易金额", "余额", "交易地点", "摘要", "备注", "交易对手信息");

  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern AMOUNT = Pattern.compile("[+-]?\\d+(?:\\.\\d+)?");
  /** 交易金额与余额被水印挤成一段时的形状：带符号的金额 + 无符号余额。 */
  private static final Pattern MERGED_NUMERIC = Pattern.compile("[+-]\\d+(?:\\.\\d+)?\\d+(?:\\.\\d+)?");
  private static final Pattern ACCOUNT_END = Pattern.compile("(\\d{6,})$");
  private static final Pattern ACCOUNT_START = Pattern.compile("^(\\d{6,})(.*)$");
  private static final Pattern HOLDER = Pattern.compile("户名[：:]([^：:]+?)卡号/账号[：:](\\d{6,})");
  private static final Pattern ACCOUNT = Pattern.compile("(?:卡号/账号|账号)[：:](\\d{6,})");
  private static final Pattern PERIOD = Pattern.compile("交易起止日期[：:](\\d{8})\\s*-\\s*(\\d{8})");
  private static final Pattern CURRENCY = Pattern.compile("币种[：:]([A-Za-z]{2,6})");

  private PabNativePdfParser() {
  }

  public static BankStatementDTO parse(File pdfFile, String bankCode) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<TransactionDTO> transactions = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("平安银行");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      List<Run> runs = collectRuns(doc);
      parseHeader(runs, header);

      BigDecimal prevBalance = null;
      int seqNo = 0;
      Map<String, Float> centers = null;

      for (int page = 1; page <= doc.getNumberOfPages(); page++) {
        int currentPage = page;
        List<Run> pageRuns = runs.stream().filter(r -> r.page == currentPage).toList();
        PageLayout layout = detectLayout(pageRuns);
        if (layout != null) {
          centers = layout.centers;
        }
        if (centers != null) {
          Map<String, Float> pageCenters = centers;
          List<Anchor> anchors = buildAnchors(pageRuns, pageCenters);
          if (anchors.isEmpty()) {
            continue;
          }
          float top = anchors.get(0).y - 16f;
          float bottom = anchors.get(anchors.size() - 1).y + 24f;
          List<Run> data = pageRuns.stream().filter(r -> r.y >= top && r.y <= bottom).toList();

          Map<Integer, String> cpByRow = assignCounterparty(data, pageCenters, anchors);

          for (int i = 0; i < anchors.size(); i++) {
            Anchor anchor = anchors.get(i);
            float bandTop = i == 0 ? top : (anchors.get(i - 1).y + anchor.y) / 2f;
            float bandBottom = i == anchors.size() - 1
              ? bottom : (anchor.y + anchors.get(i + 1).y) / 2f;
            Map<String, StringBuilder> cells = new LinkedHashMap<>();
            for (Run run : data) {
              String column = columnOf(run, pageCenters);
              if ("交易对手信息".equals(column)) {
                continue;
              }
              if (run.y < bandTop || run.y >= bandBottom) {
                continue;
              }
              if (isMergedNumeric(run, column)) {
                // 水印导致交易金额与余额被合并成一个 run，按列中心的中点拆分字符
                float boundary = (pageCenters.get("交易金额") + pageCenters.get("余额")) / 2f;
                String[] parts = splitByX(run, boundary);
                if (parts[0] != null) {
                  cells.computeIfAbsent("交易金额", k -> new StringBuilder()).append(parts[0]);
                }
                if (parts[1] != null) {
                  cells.computeIfAbsent("余额", k -> new StringBuilder()).append(parts[1]);
                }
                continue;
              }
              cells.computeIfAbsent(column, k -> new StringBuilder()).append(run.text);
            }

            BigDecimal balance = parseAmount(text(cells.get("余额")));
            if (balance == null) {
              continue;
            }
            balance = balance.setScale(2, RoundingMode.HALF_UP);
            BigDecimal amount = parseAmount(text(cells.get("交易金额")));
            if (prevBalance != null) {
              BigDecimal delta = balance.subtract(prevBalance);
              if (amount == null
                || delta.subtract(amount).abs().compareTo(new BigDecimal("0.005")) >= 0) {
                amount = delta;
              }
            } else if (amount != null) {
              amount = amount.setScale(2, RoundingMode.HALF_UP);
            }
            if (amount == null) {
              amount = BigDecimal.ZERO;
            }
            amount = amount.setScale(2, RoundingMode.HALF_UP);
            prevBalance = balance;

            TransactionDTO tx = new TransactionDTO();
            tx.setSeqNo(++seqNo);
            tx.setTransDate(LocalDate.parse(anchor.date));
            tx.setAmount(amount);
            tx.setBalance(balance);
            tx.setDirection(amount.signum() >= 0 ? "入" : "出");
            tx.setAmountSignExplicit(true);
            tx.setSummary(clean(text(cells.get("摘要"))));
            tx.setRemark(normalizeRemark(text(cells.get("备注"))));

            String cpText = cpByRow.get(i);
            if (cpText != null) {
              String[] cp = parseCounterparty(cpText);
              tx.setCounterpartyName(cp[0]);
              tx.setCounterpartyAccount(cp[1]);
            }
            transactions.add(tx);
          }
        }

        final int pageNo = page;
        raw.append(pageRuns.stream()
            .sorted(Comparator.comparingDouble((Run r) -> r.y).thenComparingDouble(r -> r.x))
            .map(r -> r.text)
            .reduce("", (a, b) -> a + b + ' '))
          .append("\n[page ").append(pageNo).append("]\n");
      }
    }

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

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  // ---------------- 页眉 ----------------

  private static void parseHeader(List<Run> runs, StatementHeader header) {
    StringBuilder flat = new StringBuilder();
    for (Run run : runs) {
      if (run.page == 1) {
        flat.append(run.text);
      }
    }
    String text = flat.toString();

    Matcher m = HOLDER.matcher(text);
    if (m.find()) {
      header.setAccountHolder(m.group(1));
      header.setAccountNo(m.group(2));
    } else {
      m = ACCOUNT.matcher(text);
      if (m.find()) {
        header.setAccountNo(m.group(1));
      }
    }
    m = PERIOD.matcher(text);
    if (m.find()) {
      header.setStartDate(toDate(m.group(1)));
      header.setEndDate(toDate(m.group(2)));
    }
    m = CURRENCY.matcher(text);
    if (m.find()) {
      String currency = m.group(1).toUpperCase();
      // 水印字母 B 已被清洗，RMB 会剩 RM
      header.setCurrency("RM".equals(currency) ? "RMB" : currency);
    }
  }

  // ---------------- 坐标提取 ----------------

  private record Run(int page, String text, float[] xs, float x, float y) {
  }

  private record Anchor(float y, String date) {
  }

  private record PageLayout(Map<String, Float> centers) {
  }

  private static List<Run> collectRuns(PDDocument doc) throws IOException {
    List<Run> runs = new ArrayList<>();
    PDFTextStripper stripper = new PDFTextStripper() {
      @Override
      protected void writeString(String text, List<TextPosition> positions) throws IOException {
        float minX = Float.MAX_VALUE;
        float maxX = -1;
        float sumY = 0;
        int count = 0;
        StringBuilder chars = new StringBuilder();
        List<Float> xs = new ArrayList<>();
        for (TextPosition p : positions) {
          if (p.getFontSizeInPt() >= 15f) {
            continue;
          }
          minX = Math.min(minX, p.getXDirAdj());
          maxX = Math.max(maxX, p.getXDirAdj() + p.getWidthDirAdj());
          sumY += p.getYDirAdj();
          count++;
          String unicode = p.getUnicode();
          if (unicode == null) {
            continue;
          }
          float centerX = p.getXDirAdj() + p.getWidthDirAdj() / 2f;
          for (int i = 0; i < unicode.length(); i++) {
            char c = unicode.charAt(i);
            if (c == 'P' || c == 'A' || c == 'B') {
              continue;
            }
            chars.append(c);
            xs.add(centerX);
          }
        }
        if (count == 0) {
          return;
        }
        int start = 0;
        int end = chars.length();
        while (start < end && Character.isWhitespace(chars.charAt(start))) {
          start++;
        }
        while (end > start && Character.isWhitespace(chars.charAt(end - 1))) {
          end--;
        }
        if (start >= end) {
          return;
        }
        float[] centers = new float[end - start];
        for (int i = start; i < end; i++) {
          centers[i - start] = xs.get(i);
        }
        runs.add(new Run(getCurrentPageNo(), chars.substring(start, end), centers,
          (minX + maxX) / 2f, sumY / count));
      }
    };
    stripper.setSortByPosition(true);
    stripper.getText(doc);
    return runs;
  }

  /**
   * 以「交易日期」列构建行锚点。
   *
   * <p>水印会插入日期中间，使一行的日期被拆成多个 run（如 {@code 2025-05-} 与 {@code 01}），
   * 需要把同一纵坐标上的日期片段按 x 顺序拼接后再识别。
   */
  private static List<Anchor> buildAnchors(List<Run> pageRuns, Map<String, Float> centers) {
    List<Run> dateRuns = pageRuns.stream()
      .filter(r -> "交易日期".equals(columnOf(r, centers)))
      .sorted(Comparator.comparingDouble((Run r) -> r.y).thenComparingDouble(r -> r.x))
      .toList();
    List<Anchor> anchors = new ArrayList<>();
    int i = 0;
    while (i < dateRuns.size()) {
      float firstY = dateRuns.get(i).y;
      StringBuilder joined = new StringBuilder();
      float sumY = 0;
      int count = 0;
      int j = i;
      while (j < dateRuns.size() && Math.abs(dateRuns.get(j).y - firstY) <= 1.5f) {
        joined.append(dateRuns.get(j).text);
        sumY += dateRuns.get(j).y;
        count++;
        j++;
      }
      if (DATE.matcher(joined).matches()) {
        anchors.add(new Anchor(sumY / count, joined.toString()));
      }
      i = j;
    }
    anchors.sort(Comparator.comparingDouble(a -> a.y));
    return anchors;
  }

  /**
   * 是否是被水印挤到同一 run 的两个金额（交易金额 + 余额）。
   */
  private static boolean isMergedNumeric(Run run, String column) {
    if (!"交易金额".equals(column) && !"余额".equals(column)) {
      return false;
    }
    return MERGED_NUMERIC.matcher(run.text.replace(",", "")).matches();
  }

  private static String[] splitByX(Run run, float boundary) {
    StringBuilder left = new StringBuilder();
    StringBuilder right = new StringBuilder();
    for (int i = 0; i < run.text.length(); i++) {
      if (run.xs[i] < boundary) {
        left.append(run.text.charAt(i));
      } else {
        right.append(run.text.charAt(i));
      }
    }
    String l = left.toString().trim();
    String r = right.toString().trim();
    return new String[]{l.isEmpty() ? null : l, r.isEmpty() ? null : r};
  }

  /**
   * 找每页的中文表头，按表头文字中心点确定列归属。
   */
  private static PageLayout detectLayout(List<Run> pageRuns) {
    Map<String, Float> centers = new LinkedHashMap<>();
    for (String label : HEADER_LABELS) {
      pageRuns.stream()
        .filter(r -> label.equals(r.text))
        .min(Comparator.comparingDouble(r -> r.y))
        .ifPresent(r -> centers.put(label, r.x));
    }
    return centers.size() == HEADER_LABELS.size() ? new PageLayout(centers) : null;
  }

  private static String columnOf(Run run, Map<String, Float> centers) {
    String best = null;
    float distance = Float.MAX_VALUE;
    for (Map.Entry<String, Float> entry : centers.entrySet()) {
      float d = Math.abs(entry.getValue() - run.x);
      if (d < distance) {
        distance = d;
        best = entry.getKey();
      }
    }
    return best;
  }

  /**
   * 交易对手信息列按行归属。
   *
   * <p>单元格内容会出现在行锚点上下 3~8pt，同一视觉行上的片段还可能被水印拆成多个 run
   * （如账号被拆成 {@code 珍-621785260002} 与 {@code 4557183}），先按 x 拼回整段再归属。
   * 另外「上一行的账号」与「下一行的户名首行」可能被 PDFBox 合并成同一个 run，规则为：
   * <ul>
   *   <li>普通片段（不以下一行的账号开头）归到纵向最近的日期锚点；</li>
   *   <li>数字开头的合并片段，账号部分归到上方最近的锚点，剩余户名归到下方最近的锚点。</li>
   * </ul>
   */
  private static Map<Integer, String> assignCounterparty(List<Run> data, Map<String, Float> centers,
                                                         List<Anchor> anchors) {
    Map<Integer, StringBuilder> parts = new LinkedHashMap<>();
    List<Run> cpRuns = data.stream()
      .filter(r -> "交易对手信息".equals(columnOf(r, centers)))
      .sorted(Comparator.comparingDouble(r -> r.y))
      .toList();
    for (Segment segment : mergeLines(cpRuns)) {
      Matcher start = ACCOUNT_START.matcher(segment.text);
      if (start.matches() && !start.group(2).isEmpty()) {
        int above = -1;
        int below = -1;
        for (int i = 0; i < anchors.size(); i++) {
          if (anchors.get(i).y <= segment.y) {
            above = i;
          }
          if (below < 0 && anchors.get(i).y > segment.y) {
            below = i;
          }
        }
        if (above < 0) {
          above = Math.max(0, below);
        }
        if (below < 0) {
          below = above;
        }
        appendPart(parts, above, start.group(1));
        appendPart(parts, below, start.group(2));
      } else {
        appendPart(parts, nearestAnchor(anchors, segment.y), segment.text);
      }
    }
    Map<Integer, String> result = new LinkedHashMap<>();
    parts.forEach((index, value) -> result.put(index, value.toString()));
    return result;
  }

  private record Segment(float y, String text) {
  }

  /**
   * 把同一视觉行上被拆开的片段（如 {@code 珍-621785260002} 与 {@code 4557183}）按 x 顺序拼回一段。
   */
  private static List<Segment> mergeLines(List<Run> runs) {
    List<Segment> segments = new ArrayList<>();
    int i = 0;
    while (i < runs.size()) {
      Run first = runs.get(i);
      List<Run> group = new ArrayList<>();
      group.add(first);
      int j = i + 1;
      while (j < runs.size() && Math.abs(runs.get(j).y - first.y) <= 1.5f) {
        group.add(runs.get(j));
        j++;
      }
      group.sort(Comparator.comparingDouble(r -> r.x));
      StringBuilder text = new StringBuilder();
      for (Run run : group) {
        text.append(run.text);
      }
      String merged = text.toString().replaceAll("\\s+", "");
      if (!merged.isEmpty()) {
        segments.add(new Segment(first.y, merged));
      }
      i = j;
    }
    return segments;
  }

  private static void appendPart(Map<Integer, StringBuilder> parts, int index, String text) {
    parts.computeIfAbsent(index, k -> new StringBuilder()).append(text);
  }

  private static int nearestAnchor(List<Anchor> anchors, float y) {
    int best = 0;
    float distance = Float.MAX_VALUE;
    for (int i = 0; i < anchors.size(); i++) {
      float d = Math.abs(anchors.get(i).y - y);
      if (d < distance) {
        distance = d;
        best = i;
      }
    }
    return best;
  }

  private static String[] parseCounterparty(String block) {
    String account = null;
    String head = block;
    Matcher m = ACCOUNT_END.matcher(block);
    if (m.find()) {
      account = m.group(1);
      head = block.substring(0, m.start());
    }
    head = head.replaceAll("[-—－]+$", "");
    String name = head;
    int idx = head.lastIndexOf('-');
    if (idx >= 0 && idx < head.length() - 1) {
      name = head.substring(idx + 1);
    }
    String cleaned = clean(name);
    if ("/".equals(cleaned) || "-".equals(cleaned)) {
      cleaned = null;
    }
    return new String[]{cleaned, account};
  }

  // ---------------- 工具 ----------------

  private static String text(StringBuilder value) {
    return value == null ? null : value.toString();
  }

  private static String clean(String value) {
    if (value == null) {
      return null;
    }
    String cleaned = value.replaceAll("\\s+", "").trim();
    return cleaned.isEmpty() ? null : cleaned;
  }

  private static String normalizeRemark(String value) {
    String cleaned = clean(value);
    return cleaned == null || "/".equals(cleaned) ? null : cleaned;
  }

  private static BigDecimal parseAmount(String value) {
    if (value == null) {
      return null;
    }
    Matcher m = AMOUNT.matcher(value.replace(",", ""));
    if (!m.find()) {
      return null;
    }
    try {
      return new BigDecimal(m.group());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static LocalDate toDate(String value) {
    try {
      return LocalDate.parse(value.substring(0, 4) + '-' + value.substring(4, 6)
        + '-' + value.substring(6, 8));
    } catch (Exception e) {
      return null;
    }
  }
}
