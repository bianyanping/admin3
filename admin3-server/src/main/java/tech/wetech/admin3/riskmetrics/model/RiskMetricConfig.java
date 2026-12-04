package tech.wetech.admin3.riskmetrics.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.common.scope.OrgOwnedEntity;

import java.time.LocalDateTime;

/**
 * 风控指标阈值配置：组织级默认值 + 产品级覆盖。
 *
 * <p>同一参数在同一组织内按 product_code 区分：空串表示组织默认，非空表示产品覆盖。
 */
@Entity
@Getter
@Setter
@Table(name = "risk_metric_config",
  uniqueConstraints = @UniqueConstraint(name = "uk_risk_metric_config",
    columnNames = {"org_id", "product_code", "param_key"}),
  indexes = @Index(name = "idx_risk_metric_config_org", columnList = "org_id"))
@Comment("风控指标阈值与参数：组织默认 + 产品级覆盖")
public class RiskMetricConfig extends OrgOwnedEntity {

  @Comment("产品编码：空=组织默认，非空=产品级覆盖")
  @Column(name = "product_code", nullable = false, length = 64)
  private String productCode = "";

  @Comment("参数键")
  @Column(name = "param_key", nullable = false, length = 64)
  private String paramKey;

  @Comment("参数值（数值/布尔/逗号分隔词表）")
  @Column(name = "param_value", nullable = false, length = 512)
  private String paramValue;

  @Comment("说明")
  @Column(length = 255)
  private String remark;

  @Comment("最后修改人")
  @Column(name = "updated_by", length = 64)
  private String updatedBy;

  @Comment("最后修改时间")
  @Column(name = "updated_at")
  private LocalDateTime updatedAt;

  @Comment("创建时间")
  @Column(name = "created_at")
  private LocalDateTime createdAt;
}
