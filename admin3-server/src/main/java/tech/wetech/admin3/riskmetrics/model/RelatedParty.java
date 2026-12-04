package tech.wetech.admin3.riskmetrics.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Comment;
import tech.wetech.admin3.common.scope.OrgOwnedEntity;

import java.time.LocalDateTime;

/**
 * 关联方名单：法人、股东、实控人、亲属、关联公司等。
 *
 * <p>按「主体户名 + 关联方名称归一化」唯一，用于关联方往来统计与资金闭环识别。
 */
@Entity
@Getter
@Setter
@Table(name = "related_party",
  uniqueConstraints = @UniqueConstraint(name = "uk_related_party_org_subject_party",
    columnNames = {"org_id", "subject_holder_norm", "party_name_key"}),
  indexes = {
    @Index(name = "idx_related_party_subject", columnList = "subject_holder_norm"),
    @Index(name = "idx_related_party_org", columnList = "org_id")
  })
@Comment("关联方名单：法人/股东/实控人/亲属/关联公司，按主体户名维护")
public class RelatedParty extends OrgOwnedEntity {

  @Comment("主体户名归一化")
  @Column(name = "subject_holder_norm", nullable = false, length = 128)
  private String subjectHolderNorm;

  @Comment("主体户名展示值")
  @Column(name = "subject_holder", length = 128)
  private String subjectHolder;

  @Comment("关联方名称")
  @Column(name = "party_name", length = 255)
  private String partyName;

  @Comment("关联方名称归一化（去空白+小写）")
  @Column(name = "party_name_key", nullable = false, length = 255)
  private String partyNameKey;

  @Comment("关系类型：LEGAL_PERSON/SHAREHOLDER/CONTROLLER/RELATIVE/RELATED_COMPANY/OTHER")
  @Column(name = "relation_type", length = 32)
  private String relationType;

  @Comment("证件号")
  @Column(name = "id_no", length = 64)
  private String idNo;

  @Comment("关联账号")
  @Column(name = "account_no", length = 64)
  private String accountNo;

  @Comment("来源：MANUAL/IMPORT")
  @Column(length = 16)
  private String source;

  @Comment("是否生效")
  @Column(nullable = false)
  private Boolean active = Boolean.TRUE;

  @Comment("备注")
  @Column(length = 255)
  private String remark;

  @Comment("创建人")
  @Column(name = "created_by", length = 64)
  private String createdBy;

  @Comment("创建时间")
  @Column(name = "created_at")
  private LocalDateTime createdAt;

  @Comment("更新时间")
  @Column(name = "updated_at")
  private LocalDateTime updatedAt;
}
