package tech.wetech.admin3.ocrApi.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.sys.model.BaseEntity;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 个人信用报告（整份报告头部 + 概要统计）。
 *
 * <p>一份征信报告对应一条记录，报告编号（reportNo）全局唯一。
 * 明细条目保存在 {@link CreditReportItem}。
 */
@Entity
@Getter
@Setter
@Table(name = "credit_report",
  uniqueConstraints = @UniqueConstraint(name = "uk_credit_report_no", columnNames = "reportNo"),
  indexes = {
    @Index(name = "idx_credit_report_id_no", columnList = "idNo"),
    @Index(name = "idx_credit_report_name", columnList = "name"),
    @Index(name = "idx_credit_report_org_id", columnList = "org_id")
  })
@Comment("信用报告：一行=一份征信报告的表头与概要统计，个人版与企业版共用，判重键=报告编号 report_no")
public class CreditReport extends BaseEntity {

  /**
   * 报告唯一编号，如 "2026102711000513489612"（征信报告右上角的编号）
   */
  @Comment("报告编号（征信报告右上角，全局唯一，判重依据）")
  @Column(length = 64, nullable = false)
  private String reportNo;

  /**
   * 数据归属组织：上传人所属组织节点，数据隔离依据。
   * NULL 视为根节点数据（仅根节点及下级可见）。
   */
  @Comment("数据归属组织 id（上传人所属组织），数据隔离依据；NULL 视为根节点数据")
  @Column(name = "org_id")
  private Long orgId;

  @Comment("报告类型：PERSONAL=个人信用报告 CORP=企业信用报告")
  @Column(length = 16)
  private String reportType;

  @Comment("中征码（企业信用报告）")
  @Column(name = "zhongzheng_code", length = 64)
  private String zhongzhengCode;

  @Comment("组织机构代码（企业信用报告）")
  @Column(name = "org_code", length = 64)
  private String orgCode;

  @Comment("查询机构")
  @Column(name = "query_org", length = 256)
  private String queryOrg;

  /**
   * 报告生成时间
   */
  @Comment("报告生成时间")
  private LocalDateTime reportTime;

  /**
   * 姓名
   */
  @Comment("被查询人姓名")
  @Column(length = 64)
  private String name;

  /**
   * 证件类型：身份证、护照等
   */
  @Comment("证件类型：身份证/护照等")
  @Column(length = 32)
  private String idType;

  /**
   * 证件号码
   */
  @Comment("证件号码")
  @Column(length = 64)
  private String idNo;

  /**
   * 婚姻状况
   */
  @Comment("婚姻状况：已婚/未婚/未知")
  @Column(length = 16)
  private String maritalStatus;

  // ====== 信息概要统计 ======

  /**
   * 信用卡账户数（含已销户）
   */
  @Comment("信用卡账户数（含已销户，来自信息概要）")
  private Integer creditCardCount;

  /**
   * 未结清/未销户信用卡账户数
   */
  @Comment("未结清/未销户的信用卡账户数")
  private Integer activeCreditCardCount;

  /**
   * 贷款账户数
   */
  @Comment("贷款账户数（购房贷款+其他贷款，含已结清）")
  private Integer loanCount;

  /**
   * 未结清/未销户贷款账户数
   */
  @Comment("未结清/未销户的贷款账户数")
  private Integer activeLoanCount;

  /**
   * 相关还款责任（为企业担保）账户数
   */
  @Comment("相关还款责任账户数（为他人/企业担保）")
  private Integer guaranteeForCompanyCount;

  @Comment("相关还款责任（为个人担保）账户数")
  @Column(name = "guarantee_for_person_count")
  private Integer guaranteeForPersonCount;

  @Comment("发生过逾期的账户数（个人报告信息概要）")
  @Column(name = "overdue_account_count")
  private Integer overdueAccountCount;

  @Comment("发生过 90 天以上逾期的账户数（个人报告信息概要）")
  @Column(name = "overdue_90_count")
  private Integer overdue90Count;

  // ====== 企业报告：主体信息 ======

  @Comment("经济类型（企业）")
  @Column(name = "economic_type", length = 64)
  private String economicType;

  @Comment("组织机构类型（企业）")
  @Column(name = "organization_type", length = 64)
  private String organizationType;

  @Comment("企业规模（企业）")
  @Column(name = "enterprise_scale", length = 64)
  private String enterpriseScale;

  @Comment("所属行业（企业）")
  @Column(name = "industry", length = 128)
  private String industry;

  @Comment("成立年份（企业）")
  @Column(name = "establish_year")
  private Integer establishYear;

  @Comment("登记地址（企业）")
  @Column(name = "reg_address", length = 512)
  private String regAddress;

  @Comment("办公/经营地址（企业）")
  @Column(name = "office_address", length = 512)
  private String officeAddress;

  @Comment("存续状态（企业）")
  @Column(name = "business_status", length = 64)
  private String businessStatus;

  @Comment("注册资本折人民币合计（元）")
  @Column(name = "registered_capital", precision = 18, scale = 2)
  private BigDecimal registeredCapital;

  @Comment("法定代表人（企业）")
  @Column(name = "legal_representative", length = 64)
  private String legalRepresentative;

  @Comment("实际控制人（企业）")
  @Column(name = "actual_controller", length = 128)
  private String actualController;

  @Comment("主要出资方（企业，名称+比例）")
  @Column(name = "main_shareholder", length = 256)
  private String mainShareholder;

  @Comment("出资方数量（企业）")
  @Column(name = "shareholder_count")
  private Integer shareholderCount;

  // ====== 企业报告：信息概要（金额已折算为元）======

  @Comment("发生信贷交易的机构数（企业）")
  @Column(name = "credit_org_count")
  private Integer creditOrgCount;

  @Comment("首次有信贷交易的年份（企业）")
  @Column(name = "first_credit_year")
  private Integer firstCreditYear;

  @Comment("当前有未结清信贷交易的机构数（企业）")
  @Column(name = "unclosed_org_count")
  private Integer unclosedOrgCount;

  @Comment("借贷交易余额（元）")
  @Column(name = "loan_balance", precision = 18, scale = 2)
  private BigDecimal loanBalance;

  @Comment("担保交易余额（元）")
  @Column(name = "guarantee_balance", precision = 18, scale = 2)
  private BigDecimal guaranteeBalance;

  @Comment("被追偿余额（元）")
  @Column(name = "recovered_balance", precision = 18, scale = 2)
  private BigDecimal recoveredBalance;

  @Comment("借贷关注类余额（元）")
  @Column(name = "attention_balance", precision = 18, scale = 2)
  private BigDecimal attentionBalance;

  @Comment("借贷不良类余额（元）")
  @Column(name = "bad_balance", precision = 18, scale = 2)
  private BigDecimal badBalance;

  @Comment("未结清账户数（企业）")
  @Column(name = "unclosed_account_count")
  private Integer unclosedAccountCount;

  @Comment("未结清余额（元）")
  @Column(name = "unclosed_balance", precision = 18, scale = 2)
  private BigDecimal unclosedBalance;

  @Comment("非信贷交易账户数")
  @Column(name = "non_credit_account_count")
  private Integer nonCreditAccountCount;

  @Comment("欠税记录条数")
  @Column(name = "tax_arrears_count")
  private Integer taxArrearsCount;

  @Comment("民事判决记录条数")
  @Column(name = "civil_judgment_count")
  private Integer civilJudgmentCount;

  @Comment("强制执行记录条数")
  @Column(name = "enforcement_count")
  private Integer enforcementCount;

  @Comment("行政处罚记录条数")
  @Column(name = "penalty_count")
  private Integer penaltyCount;

  @Comment("非循环信用额度总额（元）")
  @Column(name = "non_revolving_total", precision = 18, scale = 2)
  private BigDecimal nonRevolvingTotal;

  @Comment("非循环信用额度已用（元）")
  @Column(name = "non_revolving_used", precision = 18, scale = 2)
  private BigDecimal nonRevolvingUsed;

  @Comment("非循环信用额度剩余可用（元）")
  @Column(name = "non_revolving_available", precision = 18, scale = 2)
  private BigDecimal nonRevolvingAvailable;

  @Comment("循环信用额度总额（元）")
  @Column(name = "revolving_total", precision = 18, scale = 2)
  private BigDecimal revolvingTotal;

  @Comment("循环信用额度已用（元）")
  @Column(name = "revolving_used", precision = 18, scale = 2)
  private BigDecimal revolvingUsed;

  @Comment("循环信用额度剩余可用（元）")
  @Column(name = "revolving_available", precision = 18, scale = 2)
  private BigDecimal revolvingAvailable;

  // ====== 原始追溯 ======

  /**
   * 原始 PDF 路径（类路径相对路径）
   */
  @Comment("原始 PDF 文件路径")
  @Column(length = 256)
  private String rawPdfPath;

  /**
   * 原始 PDFBox 抽取文本，便于追溯和调试
   */
  @Comment("原始 PDF 抽取文本（PDFBox 全文，用于追溯和排查）")
  @Lob
  @Column(columnDefinition = "LONGTEXT")
  private String rawText;

  @Comment("创建人（导入操作人用户名）")
  @Column(length = 64)
  private String createUser;

  @Comment("创建时间（入库时间）")
  private LocalDateTime createTime;

  @Comment("明细条目列表（一对多，指向 credit_report_item.credit_report_id）")
  @OrderBy("itemType, itemNo")
  @OneToMany(mappedBy = "creditReport", cascade = CascadeType.ALL, orphanRemoval = true)
  private List<CreditReportItem> items = new ArrayList<>();

  public void addItem(CreditReportItem item) {
    this.items.add(item);
    item.setCreditReport(this);
  }

  /**
   * 按明细条目汇总金额与账户数。
   *
   * <p>个人信用报告的信息概要表只有账户数，没有贷款余额、关注类/不良类金额；
   * 这些指标需要由贷款/信用卡/担保明细汇总得到。企业报告可直接取概要表，
   * 但同样可用本方法做兜底。
   */
  public ItemSummary summarizeItems() {
    BigDecimal loanBalance = null;
    BigDecimal guaranteeBalance = null;
    BigDecimal attentionBalance = null;
    BigDecimal badBalance = null;
    int loanCount = 0;
    int activeLoanCount = 0;
    int creditCardCount = 0;
    int activeCreditCardCount = 0;
    int guaranteeCount = 0;
    int overdueCount = 0;

    for (CreditReportItem item : items) {
      String type = item.getItemType();
      if ("LOAN".equals(type)) {
        loanCount++;
        if ("未结清".equals(item.getStatus())) {
          activeLoanCount++;
        }
        loanBalance = add(loanBalance, item.getBalance());
        attentionBalance = addIfRisk(attentionBalance, item, "关注");
        badBalance = addIfRisk(badBalance, item, "次级");
        badBalance = addIfRisk(badBalance, item, "可疑");
        badBalance = addIfRisk(badBalance, item, "损失");
        badBalance = addIfRisk(badBalance, item, "违约");
        if (isOverdue(item)) {
          overdueCount++;
        }
      } else if ("CREDIT_CARD".equals(type)) {
        creditCardCount++;
        if (!"已销户".equals(item.getStatus())) {
          activeCreditCardCount++;
        }
        attentionBalance = addIfRisk(attentionBalance, item, "关注");
        badBalance = addIfRisk(badBalance, item, "次级");
        badBalance = addIfRisk(badBalance, item, "可疑");
        badBalance = addIfRisk(badBalance, item, "损失");
        badBalance = addIfRisk(badBalance, item, "违约");
        if (isOverdue(item)) {
          overdueCount++;
        }
      } else if ("GUARANTEE".equals(type)) {
        guaranteeCount++;
        guaranteeBalance = add(guaranteeBalance,
          item.getBalance() == null ? item.getAmount() : item.getBalance());
      }
    }

    // 有信用卡/贷款明细但没有任何风险分类时，关注类/不良类金额按 0 处理，避免列表展示为 "--"
    if (creditCardCount + loanCount > 0) {
      if (attentionBalance == null) {
        attentionBalance = BigDecimal.ZERO;
      }
      if (badBalance == null) {
        badBalance = BigDecimal.ZERO;
      }
    }
    return new ItemSummary(loanBalance, guaranteeBalance, attentionBalance, badBalance,
      loanCount, activeLoanCount, creditCardCount, activeCreditCardCount, guaranteeCount, overdueCount);
  }

  private static BigDecimal add(BigDecimal total, BigDecimal value) {
    if (value == null) {
      return total;
    }
    return total == null ? value : total.add(value);
  }

  private static BigDecimal addIfRisk(BigDecimal total, CreditReportItem item, String riskClass) {
    return riskClass.equals(item.getRiskClass()) ? add(total, item.getBalance()) : total;
  }

  private static boolean isOverdue(CreditReportItem item) {
    String status = item.getStatus();
    String riskClass = item.getRiskClass();
    return (status != null && (status.contains("逾期") || status.contains("呆账")))
      || "关注".equals(riskClass) || "次级".equals(riskClass)
      || "可疑".equals(riskClass) || "损失".equals(riskClass) || "违约".equals(riskClass)
      || (item.getOverdueAmount() != null && item.getOverdueAmount().signum() > 0);
  }

  /**
   * 明细汇总结果。
   */
  public record ItemSummary(BigDecimal loanBalance, BigDecimal guaranteeBalance,
                            BigDecimal attentionBalance, BigDecimal badBalance,
                            int loanCount, int activeLoanCount,
                            int creditCardCount, int activeCreditCardCount,
                            int guaranteeCount, int overdueCount) {
  }

  @PrePersist
  protected void onCreate() {
    createTime = LocalDateTime.now();
    UserinfoDTO userInfo = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    if (userInfo != null) {
      createUser = userInfo.username();
    }
  }
}
