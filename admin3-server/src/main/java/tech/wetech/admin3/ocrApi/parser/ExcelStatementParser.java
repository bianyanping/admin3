package tech.wetech.admin3.ocrApi.parser;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 银行流水 Excel 解析器（.xls / .xlsx 通用，按文件内容自动识别格式）。
 *
 * <p>自动识别表头：逐行（含相邻两行合并的表头）用别名词典匹配列名，
 * 命中「日期 + 金额（或收入/支出分列）」且命中数最多的行判定为表头行，
 * 表头以上的行作为表头信息区，按「户名/账号/账期」等标签提取。
 *
 * <p>识别不到表头、缺少金额或日期列时直接报错，不做猜测。
 * 解析结果复用 PDF 链路的 {@link BankStatementDTO}，后续校验与入库逻辑完全一致。
 */
public final class ExcelStatementParser {

  private static final Logger LOG = LoggerFactory.getLogger(ExcelStatementParser.class);

  /** 表头字段名 */
  private static final String F_DATE = "date";
  private static final String F_DATETIME = "datetime";
  private static final String F_TIME = "time";
  private static final String F_AMOUNT = "amount";
  private static final String F_INCOME = "income";
  private static final String F_EXPENSE = "expense";
  private static final String F_BALANCE = "balance";
  private static final String F_DIRECTION = "direction";
  private static final String F_CP_NAME = "cpName";
  private static final String F_CP_ACCOUNT = "cpAccount";
  private static final String F_SUMMARY = "summary";
  private static final String F_PURPOSE = "purpose";
  private static final String F_POSTSCRIPT = "postscript";
  private static final String F_REMARK = "remark";
  private static final String F_CHANNEL = "channel";
  /** 支付方式（微信账单）：与「交易类型」分列，交易类型才是摘要口径 */
  private static final String F_PAY_METHOD = "payMethod";
  private static final String F_SEQ = "seq";
  private static final String F_OWN_ACCOUNT = "ownAccount";
  /** 年/月/日分列（建行老版对账单） */
  private static final String F_YEAR = "year";
  private static final String F_MONTH = "month";
  private static final String F_DAY = "day";
  /** 业务类型（中国银行对公导出：交易类型=来账/往账，业务类型=网上支付/收费…） */
  private static final String F_BIZ_TYPE = "bizType";
  private static final String F_PAYER_NAME = "payerName";
  private static final String F_PAYER_ACCOUNT = "payerAccount";
  private static final String F_PAYER_BANK = "payerBank";
  private static final String F_PAYEE_NAME = "payeeName";
  private static final String F_PAYEE_ACCOUNT = "payeeAccount";
  private static final String F_PAYEE_BANK = "payeeBank";

  /** 归一化后的表头文字 → 字段名 */
  private static final Map<String, String> ALIASES = new LinkedHashMap<>();

  static {
    put(F_DATE, "交易日期", "记账日期", "入账日期", "发生日期", "交易日", "日期", "交易发生日期", "记账日", "入账日", "会计日期",
      "起息日期", "起息日");
    put(F_DATETIME, "交易日期时间", "交易日期及时间", "记账时间", "入账时间", "发生时间", "交易发生时间", "日期时间", "交易日期和时间");
    put(F_TIME, "交易时间", "交易时刻", "时间", "交易时分", "时分秒");
    put(F_AMOUNT, "交易金额", "发生额", "金额", "交易发生额", "交易额", "本次交易金额", "本次发生额", "收支金额");
    put(F_INCOME, "收入金额", "贷方金额", "收入", "存入金额", "进账金额", "贷方发生额", "收款金额", "入账金额", "收入额", "转入金额", "收");
    put(F_EXPENSE, "支出金额", "借方金额", "支出", "支取金额", "出账金额", "借方发生额", "付款金额", "出账额", "支出额", "转出金额", "支");
    put(F_YEAR, "年");
    put(F_MONTH, "月");
    put(F_DAY, "日");
    put(F_BALANCE, "账户余额", "余额", "交易后余额", "本次余额", "当前余额", "结余", "交易后账户余额", "可用余额");
    put(F_DIRECTION, "借贷标志", "收付标志", "交易方向", "借贷", "收/支", "收支标志", "收付方向", "借贷方向", "收付类型", "收支类型");
    put(F_CP_NAME, "对方户名", "交易对方", "对方账户名称", "对方名称", "对手户名", "交易对手", "对方单位名称",
      "对手方名称", "对方客户名称", "收付款人", "对方姓名", "对方", "对方单位");
    put(F_CP_ACCOUNT, "对方账号", "对方账户", "对方卡号", "对方账户账号", "对手账号", "对方账号/卡号", "对方账户号");
    put(F_SUMMARY, "摘要", "交易摘要", "摘要说明");
    put(F_PURPOSE, "用途", "交易用途", "资金用途", "商品", "商品名称");
    put(F_POSTSCRIPT, "附言", "交易附言", "当前状态", "交易状态");
    put(F_REMARK, "备注", "说明", "其他说明");
    put(F_CHANNEL, "交易渠道", "渠道", "交易方式", "业务渠道", "交易类型");
    put(F_PAY_METHOD, "支付方式", "付款方式");
    put(F_SEQ, "序号", "交易序号", "流水号", "明细序号", "编号", "交易流水号");
    put(F_OWN_ACCOUNT, "本方账号", "本方账户", "本方卡号", "本方账户账号", "本账户账号");
    // 中国银行对公明细：付款人/收款人分列，本方是哪一侧取决于账号
    put(F_BIZ_TYPE, "业务类型", "业务种类");
    put(F_PAYER_NAME, "付款人名称", "付款人户名", "付款方名称", "付款方户名");
    put(F_PAYER_ACCOUNT, "付款人账号", "付款方账号", "付款人账户", "付款方账户");
    put(F_PAYER_BANK, "付款人开户行名", "付款人开户行", "付款方开户行名", "付款方开户行");
    put(F_PAYEE_NAME, "收款人名称", "收款人户名", "收款方名称", "收款方户名");
    put(F_PAYEE_ACCOUNT, "收款人账号", "收款方账号", "收款人账户", "收款方账户");
    put(F_PAYEE_BANK, "收款人开户行名", "收款人开户行", "收款方开户行名", "收款方开户行");
  }

  private static void put(String field, String... aliases) {
    for (String alias : aliases) {
      ALIASES.put(alias, field);
    }
  }

  /** 表头区信息标签 */
  private static final String[] LABEL_HOLDER = {"账户名称", "账户户名", "户名", "客户名称", "开户名称", "持卡人姓名", "持卡人", "姓名", "微信昵称"};
  private static final String[] LABEL_ACCOUNT = {"账号/户名", "账号", "帐号", "卡号", "账户", "账户号码", "账户号", "银行账号",
    "查询账号", "本方账号", "本方账户"};
  private static final String[] LABEL_BANK = {"开户行", "开户银行", "银行名称"};
  private static final String[] LABEL_CURRENCY = {"币种"};

  private static final Pattern DATE_RANGE = Pattern.compile(
    "(\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?)\\s*(?:至|到|~|～|——|—)\\s*(\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?)");
  /** 紧凑账期：20260701-20261031（中国银行对公「查询时间范围」） */
  private static final Pattern COMPACT_DATE_RANGE = Pattern.compile(
    "(\\d{8})\\s*[-~至到—－]\\s*(\\d{8})");
  /** 一行内可能连续出现多个「标签：值」，如「户名：王五  账号：6222…」 */
  private static final Pattern INLINE_META = Pattern.compile(
    "(账户名称|账户户名|户名|客户名称|开户名称|持卡人姓名|持卡人|姓名|微信昵称|账号/户名|账号|帐号|卡号|账户号码|账户号|银行账号|开户行|开户银行|银行名称|币种)"
      + "\\s*[：:]\\s*([^：:]*)"
      + "(?=\\s*(?:账户名称|账户户名|户名|客户名称|开户名称|持卡人姓名|持卡人|姓名|微信昵称|账号/户名|账号|帐号|卡号|账户号码|账户号|银行账号|开户行|开户银行|银行名称|币种)\\s*[：:]|\\s*$)");
  private static final Pattern DATE_TEXT = Pattern.compile(
    "(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?(?:[\\sT]*(\\d{1,2})[:：时](\\d{1,2})(?:[:：分](\\d{1,2}))?)?");
  private static final Pattern COMPACT_DATE = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})$");
  private static final Pattern TIME_TEXT = Pattern.compile("(\\d{1,2})[:：时](\\d{2})(?:[:：分](\\d{2}))?");
  private static final Pattern NUMBER_TEXT = Pattern.compile("[-+]?\\d+(?:\\.\\d+)?");

  /** 表头行最多向上扫描的行数 */
  private static final int MAX_HEADER_SCAN_ROWS = 40;
  /** 判定表头需要命中的最少列数 */
  private static final int MIN_HEADER_FIELDS = 3;
  /** 微信支付账单明细标题：表头前有多行说明，需按微信口径补户名/账号并重映射列 */
  private static final String WECHAT_TITLE = "微信支付账单明细";

  private final DataFormatter formatter = new DataFormatter(Locale.CHINA);
  private final Sheet sheet;
  private final Map<Integer, List<CellRangeAddress>> mergedByRow = new HashMap<>();

  private ExcelStatementParser(Sheet sheet) {
    this.sheet = sheet;
    for (CellRangeAddress region : sheet.getMergedRegions()) {
      for (int r = region.getFirstRow(); r <= region.getLastRow(); r++) {
        mergedByRow.computeIfAbsent(r, k -> new ArrayList<>()).add(region);
      }
    }
  }

  /**
   * 解析 Excel 流水的第一个有效工作表。
   *
   * @param excel    上传的 .xls / .xlsx 文件
   * @param fileName 原始文件名，用于日志与银行识别
   */
  public static BankStatementDTO parse(File excel, String fileName) throws IOException {
    try (Workbook workbook = WorkbookFactory.create(excel)) {
      List<Sheet> candidates = new ArrayList<>();
      List<HeaderMatch> matches = new ArrayList<>();
      for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
        Sheet sheet = workbook.getSheetAt(i);
        HeaderMatch match = detectHeader(sheet);
        if (match == null || !hasDataRow(sheet, match)) {
          continue;
        }
        candidates.add(sheet);
        matches.add(match);
      }
      if (candidates.isEmpty()) {
        throw new BusinessException(CommonResultStatus.FAIL,
          "未识别到账单表头，请确认文件包含「交易日期 + 交易金额」等列，或另存为规范的明细表后重试");
      }
      int chosen = 0;
      if (candidates.size() > 1) {
        // 一个工作簿里可能既有银行流水，也有自建的借支/台账（版式相同）。
        // 优先选表头区能解析出账号或户名的那张；仍不唯一时再要求拆分。
        List<Integer> withMeta = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
          Meta probe = new Meta();
          new ExcelStatementParser(candidates.get(i)).readHeaderArea(matches.get(i).startRow, probe);
          if (probe.accountNo != null || probe.holder != null) {
            withMeta.add(i);
          }
        }
        if (withMeta.size() != 1) {
          throw new BusinessException(CommonResultStatus.FAIL,
            "该 Excel 包含多个账单工作表，请拆分后分别导入");
        }
        chosen = withMeta.get(0);
      }
      Sheet target = candidates.get(chosen);
      HeaderMatch header = matches.get(chosen);
      LOG.info("Excel {} 表头位于第 {} 行，识别列 {}", fileName, header.startRow + 1, header.fields);
      return new ExcelStatementParser(target).read(header, fileName);
    } catch (BusinessException e) {
      throw e;
    } catch (Exception e) {
      throw new BusinessException(CommonResultStatus.FAIL, "Excel 读取失败（文件可能已损坏）：" + e.getMessage());
    }
  }

  // ==================== 表头识别 ====================

  private static final class HeaderMatch {
    int startRow;
    int rowCount;
    int score;
    final Map<String, Integer> fields = new LinkedHashMap<>();
  }

  private static HeaderMatch detectHeader(Sheet sheet) {
    int last = Math.min(sheet.getLastRowNum(), MAX_HEADER_SCAN_ROWS);
    HeaderMatch best = null;
    for (int r = 0; r <= last; r++) {
      HeaderMatch single = matchHeader(sheet, r, 1);
      best = better(best, single);
      if (r < last) {
        best = better(best, matchHeader(sheet, r, 2));
      }
    }
    return best;
  }

  /** 分数更高优先；同分时优先单行表头（更靠前） */
  private static HeaderMatch better(HeaderMatch current, HeaderMatch candidate) {
    if (candidate == null) {
      return current;
    }
    if (current == null) {
      return candidate;
    }
    if (candidate.score != current.score) {
      return candidate.score > current.score ? candidate : current;
    }
    // 同分时优先单行表头，避免把表头上方的户名/账号行并进表头
    if (candidate.rowCount != current.rowCount) {
      return candidate.rowCount < current.rowCount ? candidate : current;
    }
    return current;
  }

  private static HeaderMatch matchHeader(Sheet sheet, int startRow, int rowCount) {
    Row first = sheet.getRow(startRow);
    Row second = rowCount > 1 ? sheet.getRow(startRow + 1) : null;
    if (first == null && second == null) {
      return null;
    }
    int lastCol = Math.max(first == null ? 0 : first.getLastCellNum(), second == null ? 0 : second.getLastCellNum());
    Map<String, Integer> fields = new LinkedHashMap<>();
    for (int c = 0; c < lastCol; c++) {
      String field = fieldOf(joinCellText(sheet, startRow, c, second == null ? null : sheet.getRow(startRow + 1)));
      if (field != null && !fields.containsKey(field)) {
        fields.put(field, c);
      }
    }
    // 只有「交易时间」一列且没有日期列时，该列通常是完整日期时间
    boolean hasYmd = fields.containsKey(F_YEAR) && fields.containsKey(F_MONTH) && fields.containsKey(F_DAY);
    if (!fields.containsKey(F_DATE) && !fields.containsKey(F_DATETIME)
      && !hasYmd && fields.containsKey(F_TIME)) {
      Integer col = fields.remove(F_TIME);
      fields.put(F_DATETIME, col);
    }
    boolean hasDate = fields.containsKey(F_DATE) || fields.containsKey(F_DATETIME) || hasYmd;
    boolean hasAmount = fields.containsKey(F_AMOUNT)
      || fields.containsKey(F_INCOME) || fields.containsKey(F_EXPENSE);
    if (!hasDate || !hasAmount || fields.size() < MIN_HEADER_FIELDS) {
      return null;
    }
    HeaderMatch match = new HeaderMatch();
    match.startRow = startRow;
    match.rowCount = rowCount;
    match.score = fields.size();
    match.fields.putAll(fields);
    return match;
  }

  /**
   * 两行表头按列合并：优先取第二行（如「金额」跨列 + 「收入金额/支出金额」），其次第一行，
   * 最后才拼接，避免单行纵向合并的表头丢列。
   */
  private static String joinCellText(Sheet sheet, int rowIndex, int col, Row second) {
    Row first = sheet.getRow(rowIndex);
    String a = rawCellText(cellAt(first, col));
    String b = rawCellText(cellAt(second, col));
    if (second == null) {
      return a;
    }
    if (!b.isEmpty() && aliasOf(b) != null) {
      return b;
    }
    if (!a.isEmpty() && aliasOf(a) != null) {
      return a;
    }
    return a.isEmpty() ? b : (b.isEmpty() ? a : a + b);
  }

  /** 归一化表头文字并匹配字段 */
  private static String fieldOf(String raw) {
    String normalized = normalizeHeader(raw);
    String field = ALIASES.get(normalized);
    if (field != null) {
      return field;
    }
    // 带括号说明的列名：「交易金额(收入)」「金额（支出）」
    Matcher m = Pattern.compile("^(.+?)\\(([^)]*)\\)$").matcher(normalized);
    if (m.matches()) {
      String base = ALIASES.get(m.group(1));
      // 「余额(借方)」是余额列，不能按括号里的借贷方向当成收入/支出列
      if (F_BALANCE.equals(base)) {
        return F_BALANCE;
      }
      String inner = m.group(2);
      if (inner.contains("收入") || inner.contains("贷") || inner.contains("存入")) {
        return F_INCOME;
      }
      if (inner.contains("支出") || inner.contains("借") || inner.contains("支取")) {
        return F_EXPENSE;
      }
      return base;
    }
    return null;
  }

  private static String aliasOf(String raw) {
    return ALIASES.get(normalizeHeader(raw));
  }

  private static String normalizeHeader(String raw) {
    if (raw == null) {
      return "";
    }
    String s = stripBilingual(raw)
      .replaceAll("[\\s\\u00A0\\u3000\\uFEFF]", "")
      .replace('（', '(').replace('）', ')')
      .replace('：', ':').replace('／', '/')
      .replace("＊", "").replace("*", "");
    if (s.endsWith(":") || s.endsWith("(")) {
      s = s.substring(0, s.length() - 1);
    }
    // 去掉单位说明：(元)(人民币)(万元)
    String noUnit = s.replaceAll("\\((元|人民币|元整|万元|分|角)\\)$", "");
    return noUnit;
  }

  /**
   * 去掉双语表头里的英文括注，如「交易类型[ Transaction Type ]」「交易日期（Transaction Date）」，
   * 只删除含英文字母的括号段，避免误删「交易金额(收入)」这类中文说明。
   */
  private static String stripBilingual(String raw) {
    return raw.replaceAll("\\[[^\\]]*\\]", "")
      .replaceAll("\\([^)]*[A-Za-z][^)]*\\)", "")
      .replaceAll("（[^）]*[A-Za-z][^）]*）", "");
  }

  // ==================== 解析主体 ====================

  private BankStatementDTO read(HeaderMatch header, String fileName) {
    Meta meta = new Meta();
    meta.rawHeaderText = readHeaderArea(header.startRow, meta);
    if (meta.rawHeaderText.contains(WECHAT_TITLE)) {
      applyWechatHeader(header, meta);
    }

    int dataStart = header.startRow + header.rowCount;
    List<TransactionDTO> transactions = new ArrayList<>();
    int lastRow = sheet.getLastRowNum();
    Integer ownAccountCol = header.fields.get(F_OWN_ACCOUNT);
    for (int r = dataStart; r <= lastRow; r++) {
      Row row = sheet.getRow(r);
      if (row == null) {
        continue;
      }
      if (isFooterRow(row)) {
        break;
      }
      // 工行等导出表头区没有账号，账号在每行「本方账号」列
      if (meta.accountNo == null && ownAccountCol != null) {
        String ownAccount = textOf(mergedCell(row, ownAccountCol));
        if (!ownAccount.isEmpty()) {
          meta.accountNo = ownAccount;
        }
      }
      // 中行对公等「付款人/收款人」分列版式：用本方账号判定哪一侧是本方
      fillOwnSide(row, header.fields, meta);
      TransactionDTO tx = readTransaction(row, header.fields, meta);
      if (tx != null) {
        transactions.add(tx);
      }
    }
    if (transactions.isEmpty()) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "未从 Excel 中解析到任何交易明细，请确认表头下存在有效数据行");
    }
    for (int i = 0; i < transactions.size(); i++) {
      if (transactions.get(i).getSeqNo() == null) {
        transactions.get(i).setSeqNo(i + 1);
      }
    }

    StatementHeader statementHeader = new StatementHeader();
    statementHeader.setAccountHolder(meta.holder);
    statementHeader.setAccountNo(meta.accountNo);
    statementHeader.setBankName(meta.bankName);
    statementHeader.setCurrency(meta.currency == null ? "人民币" : meta.currency);
    statementHeader.setStartDate(meta.startDate != null ? meta.startDate : minDate(transactions));
    statementHeader.setEndDate(meta.endDate != null ? meta.endDate : maxDate(transactions));
    if (statementHeader.getStartDate() == null || statementHeader.getEndDate() == null) {
      throw new BusinessException(CommonResultStatus.FAIL,
        "未能从 Excel 中识别账期（交易日期或账期说明），请补充后重新上传");
    }

    BankStatementDTO dto = new BankStatementDTO();
    dto.setHeader(statementHeader);
    dto.setTransactions(transactions);
    dto.setSummary(buildSummary(transactions));
    dto.setRawOcrText(meta.rawHeaderText);
    return dto;
  }

  private TransactionDTO readTransaction(Row row, Map<String, Integer> fields, Meta meta) {
    LocalDateTime dateTime = dateTimeOf(mergedCell(row, fields.get(F_DATETIME)));
    if (dateTime == null) {
      // 工行等导出：「入账时间」只有时分秒，完整日期时间在「交易时间」列
      dateTime = dateTimeOf(mergedCell(row, fields.get(F_TIME)));
    }
    LocalDate date = dateTime != null ? dateTime.toLocalDate() : dateOf(mergedCell(row, fields.get(F_DATE)));
    if (date == null) {
      // 建行老版对账单：年 / 月 / 日 三列
      date = dateFromYmd(row, fields);
    }
    String time = timeOf(mergedCell(row, fields.get(F_TIME)));
    if (time == null && dateTime != null && !dateTime.toLocalTime().equals(LocalTime.MIDNIGHT)) {
      time = String.format("%02d:%02d:%02d", dateTime.getHour(), dateTime.getMinute(), dateTime.getSecond());
    }
    if (date == null) {
      return null;
    }

    // 中行对公：交易类型列是「来账/往账」，真正的渠道在「业务类型」
    String channelText = textOf(mergedCell(row, fields.get(F_CHANNEL)));
    String bizType = textOf(mergedCell(row, fields.get(F_BIZ_TYPE)));
    String rawDirection = textOf(mergedCell(row, fields.get(F_DIRECTION)));
    String direction = normalizeDirection(rawDirection);
    if (direction == null) {
      if (channelText.contains("来账")) {
        direction = "入";
      } else if (channelText.contains("往账")) {
        direction = "出";
      }
    }
    BigDecimal amount = null;
    boolean explicit = false;

    if (fields.containsKey(F_AMOUNT)) {
      amount = amountOf(mergedCell(row, fields.get(F_AMOUNT)));
      if (amount != null) {
        if (direction != null) {
          if ("出".equals(direction) && amount.signum() > 0) {
            amount = amount.negate();
          } else if ("入".equals(direction) && amount.signum() < 0) {
            amount = amount.abs();
          } else if ("其他".equals(direction)) {
            // 不计收支（微信账单里的「/」）：金额保持正数，但不参与收支合计
            amount = amount.abs();
            explicit = true;
          }
        } else {
          direction = amount.signum() < 0 ? "出" : (amount.signum() > 0 ? "入" : null);
          explicit = true;
        }
      }
    }
    if (amount == null && (fields.containsKey(F_INCOME) || fields.containsKey(F_EXPENSE))) {
      BigDecimal income = amountOf(mergedCell(row, fields.get(F_INCOME)));
      BigDecimal expense = amountOf(mergedCell(row, fields.get(F_EXPENSE)));
      // 保留单元格原始符号：支出列为负数表示退款/冲正，方向应反过来
      if (income != null && income.signum() != 0) {
        amount = income;
        direction = income.signum() > 0 ? "入" : "出";
      } else if (expense != null && expense.signum() != 0) {
        amount = expense.negate();
        direction = expense.signum() > 0 ? "出" : "入";
      }
      explicit = false;
    }
    if (amount == null) {
      return null;
    }

    TransactionDTO tx = new TransactionDTO();
    tx.setTransDate(date);
    tx.setTransTime(time);
    if (dateTime != null) {
      tx.setTransDateTime(dateTime);
    } else if (time != null) {
      tx.setTransDateTime(LocalDateTime.of(date, LocalTime.parse(normalizeTime(time))));
    }
    tx.setAmount(amount.setScale(2, RoundingMode.HALF_UP));
    tx.setBalance(scale(amountOf(mergedCell(row, fields.get(F_BALANCE)))));
    tx.setDirection(direction);
    if ("其他".equals(direction)) {
      // 数据源明确标注不计收支（微信账单的「/」或「不计收支」）
      tx.setRawDirection("其他");
    }
    tx.setAmountSignExplicit(explicit);
    String cpName = textOf(mergedCell(row, fields.get(F_CP_NAME)));
    String cpAcc = textOf(mergedCell(row, fields.get(F_CP_ACCOUNT)));
    if (cpName.isEmpty() && cpAcc.isEmpty()
      && (fields.containsKey(F_PAYER_ACCOUNT) || fields.containsKey(F_PAYEE_ACCOUNT))) {
      String payerAcc = textOf(mergedCell(row, fields.get(F_PAYER_ACCOUNT)));
      String payeeAcc = textOf(mergedCell(row, fields.get(F_PAYEE_ACCOUNT)));
      Boolean payerIsCounterparty = null;
      if (meta.accountNo != null && meta.accountNo.equals(payerAcc)) {
        payerIsCounterparty = false;
      } else if (meta.accountNo != null && meta.accountNo.equals(payeeAcc)) {
        payerIsCounterparty = true;
      } else if ("入".equals(direction)) {
        payerIsCounterparty = true;
      } else if ("出".equals(direction)) {
        payerIsCounterparty = false;
      }
      if (payerIsCounterparty != null) {
        cpName = textOf(mergedCell(row,
          payerIsCounterparty ? fields.get(F_PAYER_NAME) : fields.get(F_PAYEE_NAME)));
        cpAcc = textOf(mergedCell(row,
          payerIsCounterparty ? fields.get(F_PAYER_ACCOUNT) : fields.get(F_PAYEE_ACCOUNT)));
      }
    }
    tx.setCounterpartyName(blankToNull(cpName));
    tx.setCounterpartyAccount(blankToNull(cpAcc));
    tx.setSummary(blankToNull(textOf(mergedCell(row, fields.get(F_SUMMARY)))));
    tx.setPurpose(blankToNull(textOf(mergedCell(row, fields.get(F_PURPOSE)))));
    tx.setPostscript(blankToNull(textOf(mergedCell(row, fields.get(F_POSTSCRIPT)))));
    tx.setRemark(blankToNull(textOf(mergedCell(row, fields.get(F_REMARK)))));
    tx.setChannel(blankToNull(bizType.isEmpty() ? channelText : bizType));
    Integer seq = intOf(mergedCell(row, fields.get(F_SEQ)));
    // 「交易流水号」等超长编号不适合当展示序号（int 会溢出成负数），交给外层按行号生成
    if (seq != null && (seq <= 0 || seq > 10_000_000)) {
      seq = null;
    }
    tx.setSeqNo(seq);
    return tx;
  }

  /**
   * 微信支付账单：表头只有「微信昵称」没有账号，用昵称兜底账号；
   * 「交易类型」是摘要口径（转账/商户消费…），「支付方式」才是渠道，二者需要重新映射。
   */
  private void applyWechatHeader(HeaderMatch header, Meta meta) {
    if (meta.bankName == null || meta.bankName.isBlank()) {
      meta.bankName = "微信支付";
    }
    if ((meta.accountNo == null || meta.accountNo.isBlank()) && meta.holder != null) {
      meta.accountNo = meta.holder;
    }
    Integer txnTypeCol = header.fields.get(F_CHANNEL);
    Integer payMethodCol = header.fields.get(F_PAY_METHOD);
    if (txnTypeCol != null) {
      header.fields.putIfAbsent(F_SUMMARY, txnTypeCol);
    }
    if (payMethodCol != null) {
      header.fields.put(F_CHANNEL, payMethodCol);
    } else {
      header.fields.remove(F_CHANNEL);
    }
  }

  /** 表头区（表头行以上）提取户名/账号/账期/银行 */
  private String readHeaderArea(int headerRow, Meta meta) {
    StringBuilder raw = new StringBuilder();
    for (int r = 0; r < headerRow; r++) {
      Row row = sheet.getRow(r);
      if (row == null) {
        continue;
      }
      short first = row.getFirstCellNum();
      short last = row.getLastCellNum();
      for (int c = Math.max(first, 0); c < last; c++) {
        String text = textOf(mergedCell(row, c));
        if (text.isEmpty()) {
          continue;
        }
        raw.append(text).append(' ');
        readMetaText(row, text, c, meta);
      }
      raw.append('\n');
    }
    return raw.toString().trim();
  }

  private void readMetaText(Row row, String text, int col, Meta meta) {
    Matcher range = DATE_RANGE.matcher(text);
    if (range.find()) {
      meta.startDate = dateOf(range.group(1));
      meta.endDate = dateOf(range.group(2));
    }
    // 中国银行对公「查询时间范围」：20260701-20261031
    Matcher compactRange = COMPACT_DATE_RANGE.matcher(text);
    if (compactRange.find()) {
      LocalDate start = dateOf(compactRange.group(1));
      LocalDate end = dateOf(compactRange.group(2));
      if (start != null && end != null) {
        meta.startDate = start;
        meta.endDate = end;
      }
    }

    Matcher labeled = INLINE_META.matcher(text);
    boolean matched = false;
    while (labeled.find()) {
      if (labeled.group(2).isBlank()) {
        continue;
      }
      applyMeta(labeled.group(1), labeled.group(2), meta);
      matched = true;
    }
    if (matched) {
      return;
    }
    String key = matchLabel(text);
    if (key == null) {
      return;
    }
    String value = nextNonEmptyText(row, col + 1);
    if (value == null || matchLabel(value) != null) {
      return;
    }
    applyMetaValue(key, value, false, meta);
  }

  private String matchLabel(String text) {
    String value = stripBilingual(text)
      .replaceAll("[\\s\\u00A0\\u3000]", "").replace('：', ':');
    if (value.endsWith(":")) {
      value = value.substring(0, value.length() - 1);
    }
    for (String label : LABEL_HOLDER) {
      if (value.equals(label)) {
        return "holder";
      }
    }
    for (String label : LABEL_ACCOUNT) {
      if (value.equals(label)) {
        return "account";
      }
    }
    for (String label : LABEL_BANK) {
      if (value.equals(label)) {
        return "bank";
      }
    }
    for (String label : LABEL_CURRENCY) {
      if (value.equals(label)) {
        return "currency";
      }
    }
    return null;
  }

  private void applyMeta(String label, String value, Meta meta) {
    String cleanLabel = label.replaceAll("[\\s\\u00A0\\u3000]", "");
    // 兼容「账号/户名」合并标签：值形如「6228xxx 张三」
    boolean combined = cleanLabel.contains("账号") && cleanLabel.contains("户名");
    String key = matchLabel(label);
    if (key == null && !combined) {
      return;
    }
    applyMetaValue(key == null ? "account" : key, value, combined, meta);
  }

  private void applyMetaValue(String key, String value, boolean combined, Meta meta) {
    String text = value.trim().replaceAll("^[：:\\s]+", "")
      .replaceAll("[\\s\\u00A0\\u3000]+$", "");
    if (text.isEmpty()) {
      return;
    }
    switch (key) {
      case "holder" -> meta.holder = stripBrackets(text);
      case "account" -> {
        if (combined) {
          String[] parts = text.split("[\\s\\u00A0\\u3000]+", 2);
          meta.accountNo = parts[0];
          if (parts.length > 1 && meta.holder == null) {
            meta.holder = parts[1].trim();
          }
        } else {
          meta.accountNo = text.replaceAll("[\\s\\u00A0\\u3000]", "");
        }
      }
      case "bank" -> meta.bankName = text;
      case "currency" -> meta.currency = text;
      default -> {
      }
    }
  }

  /**
   * 「付款人/收款人」分列版式（中国银行对公）：用本方账号判断本方在哪一侧，
   * 从该侧取出户名与开户行，补上表头区缺失的户名/银行。
   */
  private void fillOwnSide(Row row, Map<String, Integer> fields, Meta meta) {
    if (meta.accountNo == null
      || (!fields.containsKey(F_PAYER_ACCOUNT) && !fields.containsKey(F_PAYEE_ACCOUNT))) {
      return;
    }
    if (meta.holder != null && meta.bankName != null) {
      return;
    }
    String payerAcc = textOf(mergedCell(row, fields.get(F_PAYER_ACCOUNT)));
    String payeeAcc = textOf(mergedCell(row, fields.get(F_PAYEE_ACCOUNT)));
    boolean ownByPayer = meta.accountNo.equals(payerAcc);
    boolean ownByPayee = meta.accountNo.equals(payeeAcc);
    if (ownByPayer || ownByPayee) {
      if (meta.holder == null) {
        String name = textOf(mergedCell(row,
          ownByPayer ? fields.get(F_PAYER_NAME) : fields.get(F_PAYEE_NAME)));
        if (!name.isEmpty()) {
          meta.holder = name;
        }
      }
      if (meta.bankName == null) {
        String bank = textOf(mergedCell(row,
          ownByPayer ? fields.get(F_PAYER_BANK) : fields.get(F_PAYEE_BANK)));
        if (!bank.isEmpty()) {
          meta.bankName = bank;
        }
      }
    }
  }

  private String nextNonEmptyText(Row row, int fromCol) {
    short last = row.getLastCellNum();
    for (int c = fromCol; c < last; c++) {
      String text = textOf(mergedCell(row, c));
      if (!text.isEmpty()) {
        return text;
      }
    }
    return null;
  }

  private boolean isFooterRow(Row row) {
    short first = row.getFirstCellNum();
    short last = row.getLastCellNum();
    for (int c = Math.max(first, 0); c < last; c++) {
      String text = textOf(mergedCell(row, c));
      if (text.isEmpty()) {
        continue;
      }
      String normalized = text.replaceAll("[\\s\\u00A0\\u3000]", "");
      return normalized.startsWith("合计") || normalized.startsWith("总计")
        || normalized.startsWith("小计") || normalized.startsWith("本页合计")
        || normalized.startsWith("本页小计") || normalized.startsWith("累计")
        || normalized.startsWith("总笔数") || normalized.startsWith("制表")
        || normalized.startsWith("打印时间") || normalized.startsWith("说明");
    }
    return false;
  }

  private static boolean hasDataRow(Sheet sheet, HeaderMatch header) {
    int dataStart = header.startRow + header.rowCount;
    int last = Math.min(sheet.getLastRowNum(), dataStart + 10);
    for (int r = dataStart; r <= last; r++) {
      Row row = sheet.getRow(r);
      if (row == null) {
        continue;
      }
      int nonEmpty = 0;
      for (int c = 0; c < row.getLastCellNum(); c++) {
        if (!rawCellText(cellAt(row, c)).isEmpty()) {
          nonEmpty++;
        }
      }
      if (nonEmpty >= 3) {
        return true;
      }
    }
    return false;
  }

  private static StatementSummary buildSummary(List<TransactionDTO> transactions) {
    BigDecimal income = BigDecimal.ZERO;
    BigDecimal expense = BigDecimal.ZERO;
    int incomeCount = 0;
    int expenseCount = 0;
    for (TransactionDTO tx : transactions) {
      if (tx.getAmount() == null || "其他".equals(tx.getDirection())) {
        continue;
      }
      if (tx.getAmount().signum() >= 0) {
        income = income.add(tx.getAmount());
        incomeCount++;
      } else {
        expense = expense.add(tx.getAmount().abs());
        expenseCount++;
      }
    }
    StatementSummary summary = new StatementSummary();
    summary.setTotalIncome(income);
    summary.setIncomeCount(incomeCount);
    summary.setTotalExpense(expense);
    summary.setExpenseCount(expenseCount);
    return summary;
  }

  private static LocalDate minDate(List<TransactionDTO> transactions) {
    return transactions.stream().map(TransactionDTO::getTransDate).filter(d -> d != null)
      .min(LocalDate::compareTo).orElse(null);
  }

  private static LocalDate maxDate(List<TransactionDTO> transactions) {
    return transactions.stream().map(TransactionDTO::getTransDate).filter(d -> d != null)
      .max(LocalDate::compareTo).orElse(null);
  }

  // ==================== 单元格取值 ====================

  /** 取单元格，空白时回溯合并区域左上角 */
  private Cell mergedCell(Row row, Integer col) {
    if (row == null || col == null) {
      return null;
    }
    Cell cell = row.getCell(col);
    if (cell != null && !rawCellText(cell).isEmpty()) {
      return cell;
    }
    List<CellRangeAddress> regions = mergedByRow.get(row.getRowNum());
    if (regions == null) {
      return cell;
    }
    for (CellRangeAddress region : regions) {
      if (region.isInRange(row.getRowNum(), col)) {
        Row top = sheet.getRow(region.getFirstRow());
        return top == null ? cell : top.getCell(region.getFirstColumn());
      }
    }
    return cell;
  }

  private static Cell cellAt(Row row, int col) {
    return row == null ? null : row.getCell(col);
  }

  private String textOf(Cell cell) {
    return normalizeCellText(cell).trim();
  }

  /** 单元格占位符「/」视为空，避免把微信账单的占位值写进明细 */
  private static String blankToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() || "/".equals(trimmed) || "／".equals(trimmed) ? null : trimmed;
  }

  /** 微信账单的「微信昵称：[xxx]」去掉方括号 */
  private static String stripBrackets(String value) {
    if (value == null) {
      return null;
    }
    return value.replaceAll("^[\\[【]|[\\]】]$", "").trim();
  }

  private String normalizeCellText(Cell cell) {
    if (cell == null) {
      return "";
    }
    CellType type = cell.getCellType();
    if (type == CellType.FORMULA) {
      type = cell.getCachedFormulaResultType();
    }
    if (type == CellType.NUMERIC) {
      if (DateUtil.isCellDateFormatted(cell)) {
        LocalDateTime dt = cell.getLocalDateTimeCellValue();
        if (dt.toLocalTime().equals(LocalTime.MIDNIGHT)) {
          return dt.toLocalDate().toString();
        }
        return dt.toString().replace('T', ' ');
      }
      return BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
    }
    try {
      return formatter.formatCellValue(cell);
    } catch (Exception e) {
      return "";
    }
  }

  private static String rawCellText(Cell cell) {
    if (cell == null) {
      return "";
    }
    CellType type = cell.getCellType();
    if (type == CellType.FORMULA) {
      type = cell.getCachedFormulaResultType();
    }
    try {
      return switch (type) {
        case STRING -> cell.getStringCellValue();
        case NUMERIC -> String.valueOf(cell.getNumericCellValue());
        case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
        default -> "";
      };
    } catch (Exception e) {
      return "";
    }
  }

  private static BigDecimal amountOf(Cell cell) {
    if (cell == null) {
      return null;
    }
    CellType type = cell.getCellType();
    if (type == CellType.FORMULA) {
      type = cell.getCachedFormulaResultType();
    }
    if (type == CellType.NUMERIC) {
      return BigDecimal.valueOf(cell.getNumericCellValue());
    }
    if (type != CellType.STRING) {
      return null;
    }
    String text = cell.getStringCellValue().trim();
    if (text.isEmpty()) {
      return null;
    }
    boolean negative = text.startsWith("(") && text.endsWith(")")
      || text.startsWith("（") && text.endsWith("）");
    String cleaned = text.replace(",", "").replace("，", "")
      .replaceAll("[¥￥$元人民币\\s]", "");
    Matcher m = NUMBER_TEXT.matcher(cleaned);
    if (!m.find()) {
      return null;
    }
    BigDecimal value = new BigDecimal(m.group());
    return negative ? value.abs().negate() : value;
  }

  private static BigDecimal scale(BigDecimal value) {
    return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
  }

  private static Integer intOf(Cell cell) {
    BigDecimal value = amountOf(cell);
    return value == null ? null : value.intValue();
  }

  private static LocalDateTime dateTimeOf(Cell cell) {
    if (cell == null) {
      return null;
    }
    CellType type = cell.getCellType();
    if (type == CellType.FORMULA) {
      type = cell.getCachedFormulaResultType();
    }
    if (type == CellType.NUMERIC) {
      if (DateUtil.isCellDateFormatted(cell)) {
        return cell.getLocalDateTimeCellValue();
      }
      double value = cell.getNumericCellValue();
      if (value >= 19000101 && value <= 21001231) {
        LocalDate date = parseCompactDate(String.valueOf((long) value));
        return date == null ? null : date.atStartOfDay();
      }
      if (DateUtil.isValidExcelDate(value) && value > 20000 && value < 80000) {
        return DateUtil.getLocalDateTime(value);
      }
      return null;
    }
    if (type != CellType.STRING) {
      return null;
    }
    String text = cell.getStringCellValue().trim();
    LocalDate date = dateOf(text);
    if (date == null) {
      return null;
    }
    Matcher time = TIME_TEXT.matcher(text);
    LocalTime localTime = time.find() ? toTime(time.group(1), time.group(2), time.group(3)) : null;
    return (localTime == null ? date.atStartOfDay() : LocalDateTime.of(date, localTime));
  }

  private static LocalDate dateOf(Cell cell) {
    LocalDateTime dateTime = dateTimeOf(cell);
    return dateTime == null ? null : dateTime.toLocalDate();
  }

  /** 年 / 月 / 日 分列拼日期（建行老版对账单），任一列缺失或非法返回 null */
  private LocalDate dateFromYmd(Row row, Map<String, Integer> fields) {
    if (!fields.containsKey(F_YEAR) || !fields.containsKey(F_MONTH) || !fields.containsKey(F_DAY)) {
      return null;
    }
    Integer year = intOf(mergedCell(row, fields.get(F_YEAR)));
    Integer month = intOf(mergedCell(row, fields.get(F_MONTH)));
    Integer day = intOf(mergedCell(row, fields.get(F_DAY)));
    if (year == null || month == null || day == null) {
      return null;
    }
    try {
      return LocalDate.of(year, month, day);
    } catch (Exception e) {
      return null;
    }
  }

  private static LocalDate dateOf(String text) {
    if (text == null) {
      return null;
    }
    String value = text.trim();
    LocalDate compact = parseCompactDate(value);
    if (compact != null) {
      return compact;
    }
    Matcher m = DATE_TEXT.matcher(value);
    if (!m.find()) {
      return null;
    }
    try {
      return LocalDate.of(Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
    } catch (Exception e) {
      return null;
    }
  }

  private static LocalDate parseCompactDate(String value) {
    Matcher m = COMPACT_DATE.matcher(value.replaceAll("[\\s\\u00A0\\u3000]", ""));
    if (!m.matches()) {
      return null;
    }
    try {
      return LocalDate.of(Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
    } catch (Exception e) {
      return null;
    }
  }

  private static String timeOf(Cell cell) {
    if (cell == null) {
      return null;
    }
    CellType type = cell.getCellType();
    if (type == CellType.FORMULA) {
      type = cell.getCachedFormulaResultType();
    }
    if (type == CellType.NUMERIC) {
      if (DateUtil.isCellDateFormatted(cell)) {
        LocalDateTime dt = cell.getLocalDateTimeCellValue();
        if (!dt.toLocalTime().equals(LocalTime.MIDNIGHT)) {
          return dt.toLocalTime().toString();
        }
      }
      return null;
    }
    if (type != CellType.STRING) {
      return null;
    }
    Matcher m = TIME_TEXT.matcher(cell.getStringCellValue());
    return m.find() ? m.group(1) + ":" + m.group(2) + ":" + (m.group(3) == null ? "00" : m.group(3)) : null;
  }

  private static LocalTime toTime(String hour, String minute, String second) {
    try {
      return LocalTime.of(Integer.parseInt(hour), Integer.parseInt(minute),
        second == null ? 0 : Integer.parseInt(second));
    } catch (Exception e) {
      return null;
    }
  }

  private static String normalizeTime(String time) {
    Matcher m = TIME_TEXT.matcher(time);
    if (!m.find()) {
      return "00:00:00";
    }
    return String.format("%02d:%02d:%02d", Integer.parseInt(m.group(1)),
      Integer.parseInt(m.group(2)), m.group(3) == null ? 0 : Integer.parseInt(m.group(3)));
  }

  private static String normalizeDirection(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String value = text.trim();
    // 微信账单：「收/支」列用「/」表示不计收支，另一些导出写「不计收支」或「中性交易」
    if (value.contains("不计收支") || value.contains("中性") || value.contains("其他")
      || "/".equals(value) || "／".equals(value) || "-".equals(value) || "—".equals(value)) {
      return "其他";
    }
    boolean in = value.contains("收") || value.contains("入") || value.contains("贷") || value.contains("存");
    boolean out = value.contains("支") || value.contains("出") || value.contains("借") || value.contains("付") || value.contains("取");
    if (in && !out) {
      return "入";
    }
    if (out && !in) {
      return "出";
    }
    return null;
  }

  /** 表头区提取结果 */
  private static final class Meta {
    String holder;
    String accountNo;
    String bankName;
    String currency;
    LocalDate startDate;
    LocalDate endDate;
    String rawHeaderText;
  }
}
