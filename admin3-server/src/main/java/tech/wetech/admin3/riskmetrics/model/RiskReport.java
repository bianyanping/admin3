package tech.wetech.admin3.riskmetrics.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.sys.model.BaseEntity;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 风控报告生成记录：记录数据版本、区间与生成人，便于复算追溯。
 */
@Entity
@Getter
@Setter
@Table(name = "risk_report",
  indexes = {
    @Index(name = "idx_risk_report_holder", columnList = "holder_norm,created_at"),
    @Index(name = "idx_risk_report_org", columnList = "org_id")
  })
@Comment("风控报告生成记录：数据版本可追溯")
public class RiskReport extends BaseEntity {

  @Comment("数据归属组织")
  @Column(name = "org_id")
  private Long orgId;

  @Comment("户名归一化")
  @Column(name = "holder_norm", length = 128)
  private String holderNorm;

  @Comment("户名展示值")
  @Column(name = "holder_name", length = 128)
  private String holderName;

  @Comment("统计起始日")
  @Column(name = "period_start")
  private LocalDate periodStart;

  @Comment("统计结束日")
  @Column(name = "period_end")
  private LocalDate periodEnd;

  @Comment("数据版本")
  @Column(name = "data_version")
  private Long dataVersion;

  @Comment("报告格式：XLSX")
  @Column(length = 16)
  private String format;

  @Comment("生成文件名")
  @Column(name = "file_name", length = 255)
  private String fileName;

  @Comment("生成人")
  @Column(name = "created_by", length = 64)
  private String createdBy;

  @Comment("生成时间")
  @Column(name = "created_at")
  private LocalDateTime createdAt;
}
