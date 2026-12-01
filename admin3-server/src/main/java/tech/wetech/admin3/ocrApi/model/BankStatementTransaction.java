package tech.wetech.admin3.ocrApi.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.sys.model.BaseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 银行流水交易明细。
 */
@Entity
@Getter
@Setter
@Table(name = "bank_statement_transaction", indexes = {
  @Index(name = "idx_bank_statement_tx_statement", columnList = "statement_id"),
  @Index(name = "idx_bank_statement_tx_date", columnList = "transDate"),
  // 分析/看板：按流水单 + 日期区间过滤
  @Index(name = "idx_bank_statement_tx_statement_date", columnList = "statement_id,transDate"),
  // 明细列表：按流水单排序分页、导出
  @Index(name = "idx_bank_statement_tx_statement_seq", columnList = "statement_id,seqNo"),
  // 分析聚合：对手名分组、取现筛选、按方向/日期收窄
  @Index(name = "idx_tx_norm_name", columnList = "counterparty_name_norm"),
  @Index(name = "idx_tx_cash", columnList = "cashFlag,statement_id"),
  @Index(name = "idx_tx_stmt_dir_date", columnList = "statement_id,direction,transDate"),
  @Index(name = "idx_tx_stmt_norm", columnList = "statement_id,counterparty_name_norm")
})
@Comment("银行流水交易明细：一份对账单下的逐笔交易记录")
public class BankStatementTransaction extends BaseEntity {

  @Comment("所属银行流水单（bank_statement.id）")
  @JsonIgnore
  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "statement_id")
  private BankStatement statement;

  /**
   * 序号
   */
  @Comment("交易序号（PDF 明细中的行号）")
  private Integer seqNo;

  @Comment("交易日期")
  private LocalDate transDate;

  /**
   * 交易时间（HH:mm:ss）
   */
  @Comment("交易时间（HH:mm:ss，部分银行无此列）")
  @Column(length = 16)
  private String transTime;

  /**
   * 合并后的完整交易时间
   */
  @Comment("完整交易时间（交易日期+交易时间合并）")
  private LocalDateTime transDateTime;

  /**
   * 金额（带符号：正=收入，负=支出）
   */
  @Comment("交易金额（带符号：正数=收入，负数=支出）")
  @Column(precision = 18, scale = 2)
  private BigDecimal amount;

  /**
   * 账户余额
   */
  @Comment("交易后账户余额")
  @Column(precision = 18, scale = 2)
  private BigDecimal balance;

  /**
   * 借贷标志：出/入
   */
  @Comment("借贷标志：出=支出，入=收入")
  @Column(length = 8)
  private String direction;

  /**
   * 数据源原始方向（如微信证明的「其他」），direction 为按业务口径映射后的入/出
   */
  @Comment("数据源原始方向（如微信证明的「其他」）")
  @Column(length = 8)
  private String rawDirection;

  /**
   * OCR 识别的借贷标志
   */
  @Comment("OCR 原始识别出的借贷标志（用于和 direction 比对校验）")
  @Column(length = 8)
  private String ocrDirection;

  @Comment("对方账号")
  @Column(length = 64)
  private String counterpartyAccount;

  @Comment("对方户名")
  @Column(length = 128)
  private String counterpartyName;

  @Comment("交易渠道（如网银/手机银行/柜面/ATM）")
  @Column(length = 64)
  private String channel;

  @Comment("用途")
  @Column(length = 500)
  private String purpose;

  @Comment("摘要")
  @Column(length = 500)
  private String summary;

  @Comment("附言")
  @Column(length = 500)
  private String postscript;

  @Comment("备注")
  @Column(length = 500)
  private String remark;

  /**
   * 金额符号是否显式
   */
  @Comment("金额正负号是否由 PDF 显式给出（false=靠借贷标志推导）")
  private Boolean amountSignExplicit;

  // ==================== 分析派生列（写入时计算，供库内聚合直接分组/过滤） ====================

  @Comment("对手户名归一化（去空白 + 小写），等价分析接口的 normalizeCounterpartyName")
  @Column(name = "counterparty_name_norm", length = 128)
  private String counterpartyNameNorm;

  @Comment("对方账号仅数字（自转账号比对用）")
  @Column(name = "counterparty_account_digits", length = 64)
  private String counterpartyAccountDigits;

  @Comment("摘要分类：工资/利息/手续费/转账/消费/其他")
  @Column(name = "summary_category", length = 32)
  private String summaryCategory;

  /**
   * 取现标志：0=非取现 1=取现 2=命中取现词但属于第三方钱包提现（排除）
   */
  @Comment("取现标志：0=非取现 1=取现 2=钱包提现排除")
  @Column(name = "cash_flag", nullable = false)
  private Integer cashFlag = 0;

  @Comment("命中的取现关键词，逗号分隔")
  @Column(name = "cash_keywords", length = 64)
  private String cashKeywords;
}
