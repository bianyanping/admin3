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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 招商银行企业银行「交易流水」原生 PDF 解析器（对公版式）。
 *
 * <p>与 {@link CmbNativePdfParser} 的个人版式不同，本版式为借贷分列、无货币列、无账号页眉：
 * <pre>
 *   用户所属公司: 航九云居（广西）健康科技有限公司 打印时间: 2026/12/03 09:19
 *   记录数: 1079
 *   交易日期 借方(出账) 贷方(入账) 余额摘要 收(付)方名称 收(付)方账号 交易类型
 *   2026-01-03 网上企业银行- 对公中间业务收
 *   08:02:10 25.00 1,801.31网上企业银行服 入-网上其他收 97715105007001 企业银行各
 *   务费 入 9810 项费用
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>只有「借方(出账)/贷方(入账)」两列无符号金额，借=支出、贷=收入；余额为交易后余额；</li>
 *   <li>表头「余额摘要」是「余额」与「摘要」两列被 PDFBox 并成一段，必须按数据列坐标拆分；</li>
 *   <li>摘要、对方名称、对方账号、交易类型都会折行，且金额与摘要可能并成一段
 *       （如「1,801.31网上企业银行服」），因此按字符 X 坐标归列，再按 Y 归行拼接；</li>
 *   <li>每页重复表头，页脚为「页码 n/m」，数据区取表头下方到页脚上方。</li>
 * </ul>
 */
public final class CmbCorporateNativePdfParser {

  /** 列分界：由表头/数据列左边界实测得到（单位 pt） */
  private static final float[] BOUNDARIES = {
    82.0f,   // 交易日期 | 借方
    172.0f,  // 借方 | 贷方
    258.0f,  // 贷方 | 余额
    324.93f, // 余额 | 摘要（表头「余额摘要」需要拆开）
    391.5f,  // 摘要 | 收(付)方名称
    460.3f,  // 收(付)方名称 | 收(付)方账号
    529.5f   // 收(付)方账号 | 交易类型
  };
  private static final String[] FIELDS = {
    "date", "debit", "credit", "balance", "summary", "partyName", "partyAccount", "type"
  };

  private static final Pattern HOLDER = Pattern.compile(
    "用\\s*户\\s*所\\s*属\\s*公\\s*司\\s*[：:]\\s*(\\S+)");
  private static final Pattern ACCOUNT = Pattern.compile(
    "(?:账\\s*号|卡\\s*号)\\s*[：:]\\s*([0-9*Xx]{6,})");
  private static final Pattern ROW_DATE = Pattern.compile("(?:19|20)\\d{2}-\\d{2}-\\d{2}");
  private static final Pattern ROW_TIME = Pattern.compile("\\d{2}:\\d{2}:\\d{2}");
  private static final Pattern MONEY = Pattern.compile("[-+]?\\d[\\d,]*\\.\\d{2}");
  private static final Pattern PAGE_FOOTER = Pattern.compile("^页码\\s*\\d+\\s*/\\s*\\d+$");

  private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");

  private CmbCorporateNativePdfParser() {}

  public static boolean supports(File pdfFile) throws IOException {
    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setStartPage(1);
      stripper.setEndPage(1);
      String compact = stripper.getText(doc).replaceAll("[\\s\\u00A0\\u3000]", "");
      return compact.contains("交易日期")
        && compact.contains("借方(出账)")
        && compact.contains("贷方(入账)")
        && compact.contains("收(付)方名称")
        && compact.contains("交易类型");
    }
  }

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
      for (int i = 0; i < pages.size(); i++) {
        PageData page = pages.get(i);
        raw.append(page.text).append('\n');
        if (i == 0) {
          fillHeader(page.text, header, summary);
        }
        transactions.addAll(extractPage(page));
      }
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

    if (header.getStartDate() == null || header.getEndDate() == null) {
      fillDateRange(header, transactions);
    }

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  // ==================== 文本与坐标采集 ====================

  private static final class Glyph {
    final String text;
    final float x;
    final float y;

    Glyph(String text, float x, float y) {
      this.text = text;
      this.x = x;
      this.y = y;
    }
  }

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
  }

  private static final class PageData {
    String text = "";
    final List<Run> runs = new ArrayList<>();
    final List<Glyph> glyphs = new ArrayList<>();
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
        PageData page = pages.get(index);
        StringBuilder sb = new StringBuilder();
        List<Glyph> glyphs = new ArrayList<>();
        float x0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        float y = positions.get(0).getYDirAdj();
        for (TextPosition tp : positions) {
          String unicode = tp.getUnicode();
          if (unicode == null || unicode.isEmpty()) {
            continue;
          }
          if (glyphs.isEmpty()) {
            y = tp.getYDirAdj();
          }
          glyphs.add(new Glyph(unicode, tp.getXDirAdj() + tp.getWidthDirAdj() / 2f, tp.getYDirAdj()));
          sb.append(unicode);
          x0 = Math.min(x0, tp.getXDirAdj());
          x1 = Math.max(x1, tp.getXDirAdj() + tp.getWidthDirAdj());
        }
        String value = sb.toString().trim();
        if (value.isEmpty()) {
          return;
        }
        page.text += value + "\n";
        page.runs.add(new Run(value, x0, x1, y));
        page.glyphs.addAll(glyphs);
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

  private static void fillHeader(String pageText, StatementHeader header, StatementSummary summary) {
    if (pageText == null) {
      return;
    }
    Matcher m = HOLDER.matcher(pageText.replaceAll("[\\u00A0\\u3000]", " "));
    if (m.find()) {
      header.setAccountHolder(m.group(1).trim());
    }
    m = ACCOUNT.matcher(pageText);
    if (m.find()) {
      header.setAccountNo(m.group(1));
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

  // ==================== 明细 ====================

  private static List<TransactionDTO> extractPage(PageData page) {
    float headerY = Float.MAX_VALUE;
    float footerY = Float.MAX_VALUE;
    List<Run> anchors = new ArrayList<>();
    for (Run run : page.runs) {
      if (isHeaderLabel(run.text)) {
        headerY = Math.min(headerY, run.y);
      }
      if (PAGE_FOOTER.matcher(run.text).matches()) {
        footerY = Math.min(footerY, run.y);
      }
      if (Math.abs(run.x0 - 17.33f) <= 3f && ROW_DATE.matcher(run.text).matches()) {
        anchors.add(run);
      }
    }
    if (anchors.isEmpty()) {
      return List.of();
    }
    anchors.sort(Comparator.comparingDouble(r -> r.y));

    float dataTop = headerY != Float.MAX_VALUE ? headerY + 6f : anchors.get(0).y - 12f;
    float dataBottom = footerY != Float.MAX_VALUE
      ? footerY - 4f
      : anchors.get(anchors.size() - 1).y + 16f;

    List<Run> valid = new ArrayList<>();
    for (Run anchor : anchors) {
      if (anchor.y > dataTop && anchor.y < dataBottom) {
        valid.add(anchor);
      }
    }
    if (valid.isEmpty()) {
      return List.of();
    }
    float[] bounds = new float[valid.size() - 1];
    for (int i = 0; i < bounds.length; i++) {
      bounds[i] = (valid.get(i).y + valid.get(i + 1).y) / 2f;
    }

    List<List<Glyph>[]> cells = new ArrayList<>(valid.size());
    for (int i = 0; i < valid.size(); i++) {
      @SuppressWarnings("unchecked")
      List<Glyph>[] row = new List[FIELDS.length];
      for (int j = 0; j < row.length; j++) {
        row[j] = new ArrayList<>();
      }
      cells.add(row);
    }
    for (Glyph glyph : page.glyphs) {
      if (glyph.y <= dataTop || glyph.y >= dataBottom) {
        continue;
      }
      int row = rowIndex(bounds, glyph.y);
      cells.get(row)[fieldIndex(glyph.x)].add(glyph);
    }

    List<TransactionDTO> transactions = new ArrayList<>(valid.size());
    for (List<Glyph>[] row : cells) {
      TransactionDTO tx = buildTransaction(row);
      if (tx != null) {
        transactions.add(tx);
      }
    }
    return transactions;
  }

  private static boolean isHeaderLabel(String text) {
    return "交易日期".equals(text) || "借方(出账)".equals(text) || "贷方(入账)".equals(text)
      || "余额摘要".equals(text) || "收(付)方名称".equals(text)
      || "收(付)方账号".equals(text) || "交易类型".equals(text);
  }

  private static int rowIndex(float[] bounds, float y) {
    for (int i = 0; i < bounds.length; i++) {
      if (y < bounds[i]) {
        return i;
      }
    }
    return bounds.length;
  }

  private static int fieldIndex(float x) {
    for (int i = 0; i < BOUNDARIES.length; i++) {
      if (x < BOUNDARIES[i]) {
        return i;
      }
    }
    return FIELDS.length - 1;
  }

  private static TransactionDTO buildTransaction(List<Glyph>[] cells) {
    String dateText = cellText(cells, "date");
    Matcher dm = ROW_DATE.matcher(dateText);
    if (!dm.find()) {
      return null;
    }
    LocalDate date;
    try {
      date = LocalDate.parse(dm.group());
    } catch (Exception e) {
      return null;
    }

    BigDecimal debit = money(cellText(cells, "debit"));
    BigDecimal credit = money(cellText(cells, "credit"));
    BigDecimal balance = money(cellText(cells, "balance"));
    if (debit == null && credit == null && balance == null) {
      return null;
    }

    BigDecimal amount;
    if (credit != null && debit != null) {
      amount = credit.subtract(debit);
    } else if (credit != null) {
      amount = credit;
    } else if (debit != null) {
      amount = debit.negate();
    } else {
      amount = null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    Matcher tm = ROW_TIME.matcher(dateText);
    if (tm.find()) {
      try {
        LocalTime time = LocalTime.parse(tm.group(), TIME_FORMAT);
        tx.setTransTime(time.format(TIME_FORMAT));
        tx.setTransDateTime(LocalDateTime.of(date, time));
      } catch (Exception ignored) {
        tx.setTransDateTime(date.atStartOfDay());
      }
    } else {
      tx.setTransDateTime(date.atStartOfDay());
    }

    tx.setAmount(amount);
    tx.setBalance(balance);
    if (amount != null) {
      tx.setDirection(amount.signum() > 0 ? "入" : amount.signum() < 0 ? "出" : null);
      tx.setRawDirection(credit != null ? "贷" : debit != null ? "借" : null);
      tx.setAmountSignExplicit(true);
    }
    tx.setSummary(compact(cellText(cells, "summary")));
    tx.setCounterpartyName(compact(cellText(cells, "partyName")));
    tx.setCounterpartyAccount(compact(cellText(cells, "partyAccount")));
    tx.setChannel(compact(cellText(cells, "type")));
    return tx;
  }

  private static String cellText(List<Glyph>[] cells, String field) {
    int index = -1;
    for (int i = 0; i < FIELDS.length; i++) {
      if (FIELDS[i].equals(field)) {
        index = i;
        break;
      }
    }
    if (index < 0) {
      return "";
    }
    List<Glyph> glyphs = new ArrayList<>(cells[index]);
    // 同一单元格可能折行，按先上后下、同行从左到右拼接
    glyphs.sort(Comparator.comparingDouble((Glyph g) -> g.y).thenComparingDouble(g -> g.x));
    StringBuilder sb = new StringBuilder();
    for (Glyph glyph : glyphs) {
      sb.append(glyph.text);
    }
    return sb.toString();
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
    if (value.isEmpty() || "-".equals(value) || "--".equals(value)) {
      return null;
    }
    return value;
  }
}
