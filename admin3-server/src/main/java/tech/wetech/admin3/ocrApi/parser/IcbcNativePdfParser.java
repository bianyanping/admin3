package tech.wetech.admin3.ocrApi.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.ocrApi.layout.AmountNormalizer;
import tech.wetech.admin3.ocrApi.layout.PdfColumnTableReader;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中国工商银行个人账户交易明细（原生 PDF）解析器。
 *
 * <p>工行各分行的明细表列顺序略有差异，但交易行有共同特征：
 * 以交易日期开头，后面跟交易时间（可选）、摘要、交易金额、账户余额、对方账号、对方户名。
 *
 * <p>解析策略：
 * <ol>
 *   <li>用「日期开头 + 至少两个金额」识别交易行，其余行（表头、分页、合计、声明）跳过；</li>
 *   <li>先只取金额绝对值与余额，收齐全部行之后再定方向：
 *       明细可能是正序（旧→新）也可能跨页倒序（新→旧），
 *       但每行余额一定连续，所以「本行余额 − 相邻行余额」就是本行带符号金额；
 *       仅当这个差值与金额绝对值一致时才采信，避免漏行时掩盖问题；</li>
 *   <li>余额差对不上时，回退到金额自带的正负号、「借/贷」文字列判断方向。</li>
 * </ol>
 */
public final class IcbcNativePdfParser {

  private static final Pattern ACCOUNT = Pattern.compile("(?:卡号|账号|账户)[：:\\s]*([0-9*Xx]{6,})");
  private static final Pattern HOLDER = Pattern.compile("(?:户名|姓名|账户名称)[：:\\s]*([^\\s，,]+)");
  private static final Pattern DATE_RANGE = Pattern.compile(
    "(?:起止日期|统计期间|查询期间|交易期间|时间范围|查询时间)[：:\\s]*"
      + "(\\d{4}[-/年]?\\d{1,2}[-/月]?\\d{1,2})\\s*(?:至|到|-|~|—|－)\\s*"
      + "(\\d{4}[-/年]?\\d{1,2}[-/月]?\\d{1,2})");
  private static final Pattern CURRENCY = Pattern.compile(
    "(?:币种|货币)[：:\\s]*(人民币|CNY|RMB|美元|USD|欧元|EUR|港币|HKD|港元|日元|JPY|英镑|GBP)");

  /** 交易行：日期开头 + 其余内容 */
  private static final Pattern ROW = Pattern.compile("^(\\d{4}[-/]?\\d{1,2}[-/]?\\d{1,2})\\s+(.+)$");
  /** 交易时间 */
  private static final Pattern TIME = Pattern.compile("^(\\d{2}:\\d{2}(?::\\d{2})?)\\s+(.+)$");
  /** 金额 / 余额 */
  private static final Pattern MONEY = Pattern.compile("^([-+])?[¥￥]?([\\d,]*\\d\\.\\d{2})元?$");
  /** 对方账号（可能带掩码） */
  private static final Pattern COUNTERPARTY_ACCOUNT = Pattern.compile("^[0-9*Xx]{6,}$");
  /** 分页行：---- 第1页/共3页 ---- */
  private static final Pattern PAGE_SEP = Pattern.compile("^[-—\\s]*第\\d+页[/／]共\\d+页[-—\\s]*$");

  /**
   * 单位账户版式标记：表头为「交易时间 借贷标志 发生额 余额 对方单位 对方账号 摘要 用途 附言」，
   * 对方单位在摘要之前，与个人版「摘要 … 对方账号 对方户名」的顺序相反，必须按表头列坐标取值。
   */
  private static final String CORPORATE_MARKER = "对方单位";
  /**
   * 个人借记卡版式标记：表头为「交易日期 账号 储种 序号 币种 钞汇 摘要 地区 收入/支出金额 余额 渠道」。
   * 该版式交易日期与交易时间分两行打印（时间在日期下方），逐行 token 解析取不到日期；
   * 且页面叠加 20pt 斜向二维码水印，必须按坐标分列并过滤大字号装饰文字。
   */
  private static final String PERSONAL_MARKER = "收入/支出金额";
  private static final Pattern DATE_ONLY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern TIME_ONLY = Pattern.compile("\\d{2}:\\d{2}(?::\\d{2})?");
  private static final Set<String> PERSONAL_REQUIRED = Set.of(
    "transDate", "amount", "balance", "summary");
  /** 个人版式数据行 7pt，二维码水印 20pt */
  private static final float PERSONAL_MAX_FONT = 12f;
  private static final Pattern PERSONAL_CURRENCY = Pattern.compile(
    "人民币|美元|欧元|港币|港元|日元|英镑");
  private static final Pattern ROW_DATETIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}(\\s+\\d{2}:\\d{2}:\\d{2})?");
  private static final Pattern ROW_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Set<String> COLUMN_REQUIRED = Set.of(
    "amount", "balance", "summary", "counterpartyName");
  /** 「转出金额 / 转入金额」两列版式：没有单一发生额列，部分分行也不打印「摘要」列 */
  private static final Set<String> DEBIT_CREDIT_REQUIRED = Set.of(
    "balance", "counterpartyName");

  /** 金额比较容差 */
  private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

  private static final String[] SKIP_PREFIXES = {
    "交易日期", "序号", "卡号", "账号", "户名", "合计", "小计", "总计",
    "当前时间段", "温馨提示", "打印时间", "生成时间", "第", "中国工商银行", "个人账户"
  };

  private IcbcNativePdfParser() {
  }

  public static BankStatementDTO parse(File pdfFile) throws IOException {
    BankStatementDTO dto = new BankStatementDTO();
    StatementHeader header = new StatementHeader();
    StatementSummary summary = new StatementSummary();
    List<RawRow> rows = new ArrayList<>();
    StringBuilder raw = new StringBuilder();

    header.setBankName("中国工商银行");

    try (PDDocument doc = PDDocument.load(pdfFile)) {
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);

      boolean corporate = false;
      boolean personal = false;
      for (int p = 1; p <= doc.getNumberOfPages(); p++) {
        stripper.setStartPage(p);
        stripper.setEndPage(p);
        String pageText = stripper.getText(doc);
        raw.append(pageText).append('\n');

        if (p == 1) {
          fillHeader(pageText, header);
          corporate = pageText.contains(CORPORATE_MARKER);
          personal = !corporate && pageText.contains(PERSONAL_MARKER);
        }

        if (corporate || personal) {
          continue;
        }
        for (String line : pageText.split("\\r?\\n")) {
          RawRow row = parseRow(line.trim());
          if (row != null) {
            rows.add(row);
          }
        }
      }

      // 单位账户：对方单位/摘要等列顺序与个人版相反，按表头坐标取列，避免按 token 先后错配
      if (corporate) {
        rows = parseByColumns(doc);
      } else if (personal) {
        // 个人借记卡：日期/时间分两行且叠加水印，按表头坐标分列
        rows = parsePersonalByColumns(doc);
      }
    }

    // 个人版式表头只有「币种」列名没有取值，从数据行的币种单元格补全
    if (header.getCurrency() == null) {
      Matcher cm = PERSONAL_CURRENCY.matcher(raw);
      if (cm.find()) {
        header.setCurrency(cm.group());
      }
    }

    List<TransactionDTO> transactions = buildTransactions(rows);

    // 账期兜底：表头缺失时取明细的最早/最晚日期（倒序流水首末笔日期是反的，不能直接用）
    LocalDate minDate = null;
    LocalDate maxDate = null;
    for (TransactionDTO tx : transactions) {
      LocalDate d = tx.getTransDate();
      if (d == null) {
        continue;
      }
      if (minDate == null || d.isBefore(minDate)) {
        minDate = d;
      }
      if (maxDate == null || d.isAfter(maxDate)) {
        maxDate = d;
      }
    }
    if (header.getStartDate() == null) {
      header.setStartDate(minDate);
    }
    if (header.getEndDate() == null) {
      header.setEndDate(maxDate);
    }

    recalcTotals(transactions, summary);

    dto.setHeader(header);
    dto.setSummary(summary);
    dto.setTransactions(transactions);
    dto.setRawOcrText(raw.toString());
    return dto;
  }

  /** 解析出的一行原始数据：先不定方向，等全部行收齐后用余额差统一判定 */
  private record RawRow(LocalDate date, String time, BigDecimal magnitude, BigDecimal balance,
                        boolean negativeSign, boolean positiveSign, String directionFlag,
                        String counterpartyAccount, List<String> texts,
                        String summary, String counterpartyName, String purpose, String postscript,
                        String remark, String channel) {
  }

  private record Amt(BigDecimal value, boolean negative, boolean positive) {
  }

  private static RawRow parseRow(String t) {
    if (t.isEmpty() || PAGE_SEP.matcher(t).find() || isSkippable(t)) {
      return null;
    }
    Matcher rm = ROW.matcher(t);
    if (!rm.find()) {
      return null;
    }
    LocalDate date = parseDate(rm.group(1));
    String rest = rm.group(2).trim();

    String transTime = null;
    Matcher tm = TIME.matcher(rest);
    if (tm.find()) {
      transTime = tm.group(1);
      rest = tm.group(2).trim();
    }

    // ===== 拆分金额与文字 =====
    List<Amt> amounts = new ArrayList<>();
    List<String> texts = new ArrayList<>();
    String counterpartyAccount = null;
    String directionFlag = null;

    for (String token : rest.split("\\s+")) {
      Matcher mm = MONEY.matcher(token);
      if (mm.matches()) {
        amounts.add(new Amt(AmountNormalizer.normalize(mm.group(2)),
          "-".equals(mm.group(1)), "+".equals(mm.group(1))));
        continue;
      }
      if (COUNTERPARTY_ACCOUNT.matcher(token).matches()) {
        if (counterpartyAccount == null) {
          counterpartyAccount = token;
        }
        continue;
      }
      String flag = directionFlagOf(token);
      if (flag != null) {
        directionFlag = flag;
        continue;
      }
      texts.add(token);
    }

    // 交易行至少要「金额 + 余额」两个数字
    if (amounts.size() < 2) {
      return null;
    }

    BigDecimal balance = amounts.get(amounts.size() - 1).value();
    Amt amountToken = null;
    for (int i = 0; i < amounts.size() - 1; i++) {
      if (amounts.get(i).value().signum() != 0) {
        amountToken = amounts.get(i);
        break;
      }
    }
    if (amountToken == null) {
      amountToken = amounts.get(0);
    }

    return new RawRow(date, transTime, amountToken.value().abs(), balance,
      amountToken.negative(), amountToken.positive(), directionFlag,
      counterpartyAccount, texts, null, null, null, null, null, null);
  }

  /**
   * 按表头坐标读取单位账户版式。
   *
   * <p>表头：交易时间 | 借贷标志 | 发生额 | 余额 | 对方单位 | 对方账号 | 摘要 | 用途 | 附言。
   * 逐行 token 解析会把「对方单位」当成第一个文本（摘要）、把「摘要」当成最后一个文本（户名），
   * 因此改为按列中心取单元格。
   */
  private static List<RawRow> parseByColumns(PDDocument doc) throws IOException {
    Map<String, String> labels = columnLabels();
    List<PdfColumnTableReader.Row> columnRows = PdfColumnTableReader.read(
      doc, labels, COLUMN_REQUIRED, "transTime", ROW_DATETIME);
    if (columnRows.isEmpty()) {
      columnRows = PdfColumnTableReader.read(doc, labels, COLUMN_REQUIRED, "transDate", ROW_DATE);
    }
    // 部分分行版式用「转出金额 / 转入金额」两列代替单一「发生额」，没有 amount 列
    if (columnRows.isEmpty()) {
      columnRows = PdfColumnTableReader.read(doc, labels, DEBIT_CREDIT_REQUIRED,
        "transTime", ROW_DATETIME);
      if (columnRows.isEmpty()) {
        columnRows = PdfColumnTableReader.read(doc, labels, DEBIT_CREDIT_REQUIRED,
          "transDate", ROW_DATE);
      }
    }

    List<RawRow> result = new ArrayList<>(columnRows.size());
    for (PdfColumnTableReader.Row row : columnRows) {
      String dateTime = row.get("transTime");
      if (dateTime == null) {
        dateTime = row.get("transDate");
      }
      if (dateTime == null) {
        continue;
      }
      Matcher dm = ROW_DATETIME.matcher(dateTime);
      if (!dm.find()) {
        continue;
      }
      String stamp = dm.group();
      LocalDate date = parseDate(stamp.substring(0, 10));
      String time = null;
      int space = stamp.indexOf(' ');
      if (space > 0) {
        time = stamp.substring(space + 1).trim();
      }

      BigDecimal amount = money(row.get("amount"));
      boolean negative = false;
      boolean positive = false;
      if (amount == null) {
        // 「转出金额 / 转入金额」两列：取非零一侧，并据此确定收支方向
        BigDecimal out = money(row.get("expenseAmount"));
        BigDecimal in = money(row.get("incomeAmount"));
        if (out == null && in == null) {
          continue;
        }
        if (out != null && out.signum() != 0) {
          amount = out.abs();
          negative = true;
        } else if (in != null && in.signum() != 0) {
          amount = in.abs();
          positive = true;
        } else {
          amount = BigDecimal.ZERO;
        }
      }
      BigDecimal balance = money(row.get("balance"));
      if (amount == null || balance == null) {
        continue;
      }
      String flag = directionFlagOf(blankToNull(row.get("directionFlag")) == null
        ? "" : row.get("directionFlag").trim());

      result.add(new RawRow(date, time, amount.abs(), balance, negative, positive, flag,
        blankToNull(row.get("counterpartyAccount")), List.of(),
        blankToNull(row.get("summary")), blankToNull(row.get("counterpartyName")),
        blankToNull(row.get("purpose")), blankToNull(row.get("postscript")),
        blankToNull(row.get("remark")), blankToNull(row.get("channel"))));
    }
    return result;
  }

  /**
   * 按表头坐标读取个人借记卡版式。
   *
   * <p>表头：交易日期 | 账号 | 储种 | 序号 | 币种 | 钞汇 | 摘要 | 地区 | 收入/支出金额 | 余额 | 渠道。
   * 交易日期与交易时间分两行打印，按坐标归行后落在同一单元格，再分别用正则取出日期与时间；
   * 金额列自带 +/− 号，按符号判定收支方向，余额留作勾稽校验。
   */
  private static List<RawRow> parsePersonalByColumns(PDDocument doc) throws IOException {
    Map<String, String> labels = personalColumnLabels();
    List<PdfColumnTableReader.Row> columnRows = PdfColumnTableReader.read(
      doc, labels, PERSONAL_REQUIRED, "transDate", DATE_ONLY, false, PERSONAL_MAX_FONT);

    List<RawRow> result = new ArrayList<>(columnRows.size());
    for (PdfColumnTableReader.Row row : columnRows) {
      String dateCell = row.get("transDate");
      if (dateCell == null) {
        continue;
      }
      Matcher dm = DATE_ONLY.matcher(dateCell);
      if (!dm.find()) {
        continue;
      }
      LocalDate date = parseDate(dm.group());
      String time = null;
      Matcher tm = TIME_ONLY.matcher(dateCell);
      if (tm.find()) {
        time = tm.group();
      }

      Amt amount = signedMoney(row.get("amount"));
      BigDecimal balance = money(row.get("balance"));
      if (amount == null || balance == null) {
        continue;
      }

      result.add(new RawRow(date, time, amount.value(), balance,
        amount.negative(), amount.positive(), null,
        blankToNull(row.get("counterpartyAccount")), List.of(),
        blankToNull(row.get("summary")), blankToNull(row.get("counterpartyName")),
        null, null, null, blankToNull(row.get("channel"))));
    }
    return result;
  }

  /** 个人版式列名 → 字段名 */
  private static Map<String, String> personalColumnLabels() {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put("交易日期", "transDate");
    labels.put("账号", "accountNo");
    labels.put("储种", "depositType");
    labels.put("序号", "seq");
    labels.put("币种", "currency");
    labels.put("钞汇", "cashFlag");
    labels.put("摘要", "summary");
    labels.put("地区", "region");
    labels.put("收入/支出金额", "amount");
    labels.put("余额", "balance");
    // 部分分行版式在余额右侧还有「对方户名/对方账号」，不登记这两列时，户名里的数字会被
    // 并进余额单元格（例如对方户名「A*6」+ 余额「1,010.59」→ 61010.59），导致余额断裂。
    labels.put("对方户名", "counterpartyName");
    labels.put("对方账号", "counterpartyAccount");
    labels.put("渠道", "channel");
    return labels;
  }

  /** 带符号金额：+ 入账、- 出账、(123.45) 视为负数 */
  private static Amt signedMoney(String s) {
    if (s == null) {
      return null;
    }
    String t = s.replaceAll("[\\s\\u00A0\\u3000]", "");
    if (t.isEmpty()) {
      return null;
    }
    boolean negative = t.startsWith("-")
      || (t.startsWith("(") && t.endsWith(")"))
      || (t.startsWith("（") && t.endsWith("）"));
    boolean positive = t.startsWith("+");
    BigDecimal value = money(t);
    if (value == null) {
      return null;
    }
    return new Amt(value.abs(), negative, positive);
  }

  /** 表头文字 → 字段名；同时兼容「对方单位/对方户名」「发生额/交易金额」等叫法 */
  private static Map<String, String> columnLabels() {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put("交易时间", "transTime");
    labels.put("交易日期", "transDate");
    labels.put("借贷标志", "directionFlag");
    labels.put("发生额", "amount");
    labels.put("交易金额", "amount");
    labels.put("转出金额", "expenseAmount");
    labels.put("转入金额", "incomeAmount");
    labels.put("余额", "balance");
    labels.put("账户余额", "balance");
    labels.put("对方单位", "counterpartyName");
    labels.put("对方户名", "counterpartyName");
    labels.put("对方账号", "counterpartyAccount");
    labels.put("摘要", "summary");
    labels.put("用途", "purpose");
    labels.put("附言", "postscript");
    labels.put("回单个性化信息", "remark");
    labels.put("交易渠道", "channel");
    labels.put("渠道", "channel");
    return labels;
  }

  private static BigDecimal money(String s) {
    if (s == null) {
      return null;
    }
    String digits = s.replaceAll("[^0-9.,\\-]", "");
    if (digits.isEmpty()) {
      return null;
    }
    try {
      return AmountNormalizer.normalize(digits);
    } catch (Exception e) {
      return null;
    }
  }

  private static String blankToNull(String s) {
    if (s == null) {
      return null;
    }
    String v = s.replaceAll("[\\s\\u00A0\\u3000]+", " ").trim();
    return v.isEmpty() ? null : v;
  }

  /**
   * 收齐所有行后统一生成交易列表。
   *
   * <p>方向判定优先级：
   * <ol>
   *   <li>余额差：明细倒序（新→旧）时本行金额 = 本行余额 − 下一行余额，正序时 = 本行余额 − 上一行余额；
   *       与金额绝对值一致才采信（红字冲正行金额显示负数但实际是入账，靠这一步纠正）；</li>
   *   <li>金额自带的正负号；</li>
   *   <li>「借/贷」列。</li>
   * </ol>
   */
  private static List<TransactionDTO> buildTransactions(List<RawRow> rows) {
    List<TransactionDTO> list = new ArrayList<>(rows.size());
    if (rows.isEmpty()) {
      return list;
    }
    boolean descending = isDescending(rows);

    int seqNo = 0;
    for (int i = 0; i < rows.size(); i++) {
      RawRow r = rows.get(i);
      BigDecimal amount = null;

      BigDecimal neighborBalance = null;
      if (descending && i + 1 < rows.size()) {
        neighborBalance = rows.get(i + 1).balance();
      } else if (!descending && i > 0) {
        neighborBalance = rows.get(i - 1).balance();
      }
      if (neighborBalance != null) {
        BigDecimal derived = r.balance().subtract(neighborBalance);
        if (derived.abs().subtract(r.magnitude()).abs().compareTo(TOLERANCE) <= 0) {
          amount = derived;
        }
      }

      if (amount == null) {
        amount = r.magnitude();
        if (r.negativeSign()) {
          amount = amount.negate();
        } else if (!r.positiveSign() && "出".equals(r.directionFlag())) {
          amount = amount.negate();
        }
      }

      TransactionDTO tx = new TransactionDTO();
      tx.setSeqNo(++seqNo);
      tx.setTransDate(r.date());
      tx.setTransTime(r.time());
      tx.setAmount(amount);
      tx.setBalance(r.balance());
      tx.setDirection(amount.signum() >= 0 ? "入" : "出");
      tx.setAmountSignExplicit(r.negativeSign() || r.positiveSign());
      tx.setCounterpartyAccount(r.counterpartyAccount());
      if (r.summary() != null) {
        tx.setSummary(truncate(r.summary(), 200));
      } else if (!r.texts().isEmpty()) {
        tx.setSummary(truncate(r.texts().get(0), 200));
      }
      if (r.counterpartyName() != null) {
        tx.setCounterpartyName(truncate(r.counterpartyName(), 100));
      } else if (r.texts().size() >= 2) {
        tx.setCounterpartyName(truncate(r.texts().get(r.texts().size() - 1), 100));
      }
      tx.setPurpose(truncate(r.purpose(), 200));
      tx.setPostscript(truncate(r.postscript(), 200));
      tx.setRemark(truncate(r.remark(), 500));
      if (r.channel() != null) {
        tx.setChannel(truncate(r.channel(), 50));
      }
      list.add(tx);
    }
    return list;
  }

  /** 明细是否为倒序（最新在前）：比首末交易日期，日期相同则比交易时间 */
  private static boolean isDescending(List<RawRow> rows) {
    RawRow first = rows.get(0);
    RawRow last = rows.get(rows.size() - 1);
    if (first.date() != null && last.date() != null && !first.date().equals(last.date())) {
      return first.date().isAfter(last.date());
    }
    String ft = first.time() == null ? "" : first.time();
    String lt = last.time() == null ? "" : last.time();
    return ft.compareTo(lt) > 0;
  }

  private static boolean isSkippable(String line) {
    for (String prefix : SKIP_PREFIXES) {
      if (line.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static String directionFlagOf(String token) {
    return switch (token) {
      case "收入", "入", "贷", "贷方", "进账", "转入" -> "入";
      case "支出", "出", "借", "借方", "出账", "转出" -> "出";
      default -> null;
    };
  }

  private static void fillHeader(String firstPage, StatementHeader h) {
    Matcher m;
    if (h.getAccountNo() == null) {
      m = ACCOUNT.matcher(firstPage);
      if (m.find()) {
        h.setAccountNo(m.group(1));
      }
    }
    if (h.getAccountHolder() == null) {
      m = HOLDER.matcher(firstPage);
      if (m.find()) {
        h.setAccountHolder(m.group(1).trim());
      }
    }
    if (h.getStartDate() == null) {
      m = DATE_RANGE.matcher(firstPage);
      if (m.find()) {
        h.setStartDate(parseDate(m.group(1)));
        h.setEndDate(parseDate(m.group(2)));
      }
    }
    if (h.getCurrency() == null) {
      m = CURRENCY.matcher(firstPage);
      if (m.find()) {
        h.setCurrency(m.group(1).replaceAll("元$", ""));
      }
    }
  }

  /**
   * 兼容 2025-01-01 / 2025/1/1 / 20250101 / 2025年1月1日 四种写法。
   */
  private static LocalDate parseDate(String s) {
    if (s == null) {
      return null;
    }
    String digits = s.replaceAll("[^0-9]", "");
    try {
      if (digits.length() == 8) {
        return LocalDate.of(
          Integer.parseInt(digits.substring(0, 4)),
          Integer.parseInt(digits.substring(4, 6)),
          Integer.parseInt(digits.substring(6, 8)));
      }
    } catch (Exception ignored) {
      // 落到下面返回 null
    }
    return null;
  }

  private static String truncate(String s, int max) {
    if (s == null) {
      return null;
    }
    return s.length() > max ? s.substring(0, max) : s;
  }

  private static void recalcTotals(List<TransactionDTO> transactions, StatementSummary summary) {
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
  }
}
