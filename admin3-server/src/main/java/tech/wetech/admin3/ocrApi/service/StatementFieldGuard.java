package tech.wetech.admin3.ocrApi.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.wetech.admin3.DTO.BankStatementDTO;
import tech.wetech.admin3.DTO.StatementHeader;
import tech.wetech.admin3.DTO.StatementSummary;
import tech.wetech.admin3.DTO.TransactionDTO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 入库前的字符串长度保护。
 *
 * <p>解析/OCR 偶尔会把说明性文字拼进账号等字段（如建行对公页脚「温馨提示…」），
 * 一旦超过数据库列长度，单笔数据就会让整份流水导入失败（Data too long）。
 * 这里在保存前按实体 {@code @Column(length)} 统一截断，并把截断情况汇总进导入结果的 warnings，
 * 前端会展示「某列超长已截断」，而不是抛出 SQL 异常。
 */
public final class StatementFieldGuard {

  private static final Logger log = LoggerFactory.getLogger(StatementFieldGuard.class);

  /** 与实体列长度保持一致 */
  public static final int ACCOUNT = 64;
  public static final int NAME = 128;
  public static final int TEXT = 500;
  public static final int SHORT = 16;
  public static final int FLAG = 8;
  public static final int FILE_NAME = 256;

  private StatementFieldGuard() {
  }

  /** 截断结果：warning 汇总（每个字段一条）+ 明细日志 */
  private static final class Collector {
    private final Map<String, int[]> stats = new LinkedHashMap<>();

    String apply(String value, int max, String field, Integer seqNo) {
      if (value == null || value.length() <= max) {
        return value;
      }
      int[] stat = stats.computeIfAbsent(field, k -> new int[]{0, 0});
      stat[0]++;
      stat[1] = Math.max(stat[1], value.length());
      String kept = value.substring(0, max);
      log.warn("字段超长已截断 field={} seqNo={} originalLength={} maxLength={} sample={}",
        field, seqNo, value.length(), max, abbreviate(value));
      return kept;
    }

    List<String> warnings() {
      List<String> warnings = new ArrayList<>();
      for (Map.Entry<String, int[]> entry : stats.entrySet()) {
        warnings.add(String.format("「%s」%d 笔超长（最长 %d 字符），已按 %d 字符截断",
          entry.getKey(), entry.getValue()[0], entry.getValue()[1], limits.get(entry.getKey())));
      }
      return warnings;
    }

    private final Map<String, Integer> limits = new LinkedHashMap<>();

    Collector register(String field, int max) {
      limits.put(field, max);
      return this;
    }
  }

  private static String abbreviate(String value) {
    return value.length() <= 200 ? value : value.substring(0, 200) + "…";
  }

  /**
   * 统一按实体列长度截断 DTO 中的字符串字段。
   *
   * @return 可直接并入导入结果 warnings 的提示（每个字段最多一条）
   */
  public static List<String> sanitize(BankStatementDTO dto) {
    Collector collector = new Collector()
      .register("账号", ACCOUNT)
      .register("户名", NAME)
      .register("银行名称", NAME)
      .register("币种", SHORT)
      .register("申请时间", ACCOUNT)
      .register("对方账号", ACCOUNT)
      .register("对方户名", NAME)
      .register("交易渠道", ACCOUNT)
      .register("用途", TEXT)
      .register("摘要", TEXT)
      .register("附言", TEXT)
      .register("备注", TEXT)
      .register("交易时间", SHORT)
      .register("借贷标志", FLAG);

    StatementHeader header = dto.getHeader();
    if (header != null) {
      header.setAccountNo(collector.apply(header.getAccountNo(), ACCOUNT, "账号", null));
      header.setAccountHolder(collector.apply(header.getAccountHolder(), NAME, "户名", null));
      header.setBankName(collector.apply(header.getBankName(), NAME, "银行名称", null));
      header.setCurrency(collector.apply(header.getCurrency(), SHORT, "币种", null));
    }
    StatementSummary summary = dto.getSummary();
    if (summary != null) {
      summary.setApplyTime(collector.apply(summary.getApplyTime(), ACCOUNT, "申请时间", null));
    }
    if (dto.getTransactions() != null) {
      for (TransactionDTO tx : dto.getTransactions()) {
        Integer seq = tx.getSeqNo();
        tx.setCounterpartyAccount(collector.apply(tx.getCounterpartyAccount(), ACCOUNT, "对方账号", seq));
        tx.setCounterpartyName(collector.apply(tx.getCounterpartyName(), NAME, "对方户名", seq));
        tx.setChannel(collector.apply(tx.getChannel(), ACCOUNT, "交易渠道", seq));
        tx.setPurpose(collector.apply(tx.getPurpose(), TEXT, "用途", seq));
        tx.setSummary(collector.apply(tx.getSummary(), TEXT, "摘要", seq));
        tx.setPostscript(collector.apply(tx.getPostscript(), TEXT, "附言", seq));
        tx.setRemark(collector.apply(tx.getRemark(), TEXT, "备注", seq));
        tx.setTransTime(collector.apply(tx.getTransTime(), SHORT, "交易时间", seq));
        tx.setDirection(collector.apply(tx.getDirection(), FLAG, "借贷标志", seq));
        tx.setRawDirection(collector.apply(tx.getRawDirection(), FLAG, "借贷标志", seq));
        tx.setOcrDirection(collector.apply(tx.getOcrDirection(), FLAG, "借贷标志", seq));
      }
    }
    return collector.warnings();
  }

  /** 文件名入库/存储前同样限长（bank_statement.source_file_name 为 256） */
  public static String limitFileName(String fileName) {
    if (fileName == null || fileName.length() <= FILE_NAME) {
      return fileName;
    }
    log.warn("文件名超长已截断 originalLength={} sample={}", fileName.length(), abbreviate(fileName));
    return fileName.substring(0, FILE_NAME);
  }
}
