package tech.wetech.admin3.riskmetrics.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.common.scope.OrgOwnedEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 风控指标快照：同一户名 + 区间 + 指标一行，Web/小程序/报告同源。
 *
 * <p>每次计算后批量 upsert，metric_json 保存该指标的明细项与口径说明，
 * 报告导出与审计追溯都读取同一份快照。
 */
@Entity
@Getter
@Setter
@Table(name = "risk_metric_snapshot",
  uniqueConstraints = @UniqueConstraint(name = "uk_risk_metric_snapshot",
    columnNames = {"org_id", "holder_norm", "period_start", "period_end", "metric_code"}),
  indexes = @Index(name = "idx_rms_holder_period",
    columnList = "holder_norm,period_start,period_end"))
@Comment("风控指标快照：同一户名+区间+指标一行，Web/小程序/报告同源")
public class RiskMetricSnapshot extends OrgOwnedEntity {

  @Comment("户名归一化")
  @Column(name = "holder_norm", nullable = false, length = 128)
  private String holderNorm;

  @Comment("户名展示值")
  @Column(name = "holder_name", length = 128)
  private String holderName;

  @Comment("统计起始日")
  @Column(name = "period_start", nullable = false)
  private LocalDate periodStart;

  @Comment("统计结束日")
  @Column(name = "period_end", nullable = false)
  private LocalDate periodEnd;

  @Comment("指标编码：R01/B06/D14…")
  @Column(name = "metric_code", nullable = false, length = 32)
  private String metricCode;

  @Comment("指标数值（比率按小数存）")
  @Column(name = "metric_value", precision = 18, scale = 4)
  private BigDecimal metricValue;

  @Comment("指标明细 JSON")
  @Lob
  @Column(name = "metric_json", columnDefinition = "LONGTEXT")
  private String metricJson;

  @Comment("数据版本")
  @Column(name = "data_version")
  private Long dataVersion;

  @Comment("生成时间")
  @Column(name = "created_at")
  private LocalDateTime createdAt;
}
