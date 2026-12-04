package tech.wetech.admin3.riskmetrics.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.scope.OrgScopeService;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.TransactionRuleConstants;
import tech.wetech.admin3.riskmetrics.model.RelatedParty;
import tech.wetech.admin3.riskmetrics.repository.RelatedPartyRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 关联方名单维护：按主体户名维护法人、股东、实控人、亲属与关联公司。
 */
@Service
public class RelatedPartyService {

  public static final String SOURCE_MANUAL = "MANUAL";

  private static final List<String> RELATION_TYPES = List.of(
    "LEGAL_PERSON", "SHAREHOLDER", "CONTROLLER", "RELATIVE", "RELATED_COMPANY", "OTHER");

  private final RelatedPartyRepository repository;
  private final OrgScopeService orgScope;
  private final AnalysisCacheService cacheService;
  private final RelatedPartySyncService syncService;

  public RelatedPartyService(RelatedPartyRepository repository, OrgScopeService orgScope,
                             AnalysisCacheService cacheService,
                             RelatedPartySyncService syncService) {
    this.repository = repository;
    this.orgScope = orgScope;
    this.cacheService = cacheService;
    this.syncService = syncService;
  }

  @Transactional(readOnly = true)
  public List<RelatedParty> list(Long userId, String subjectHolder) {
    Long orgId = orgScope.dataOrgId(userId);
    if (orgId == null) {
      return List.of();
    }
    if (subjectHolder == null || subjectHolder.isBlank()) {
      return repository.findByOrgIdOrderByIdAsc(orgId);
    }
    return repository.findByOrgIdAndSubjectHolderNormOrderByIdAsc(orgId, normalize(subjectHolder));
  }

  @Transactional
  public RelatedParty create(Long userId, String username, String subjectHolder, String partyName,
                             String relationType, String idNo, String accountNo, String remark) {
    Long orgId = orgScope.dataOrgId(userId);
    if (orgId == null) {
      throw new BusinessException(CommonResultStatus.FORBIDDEN, "当前用户未分配组织");
    }
    String holderNorm = requireText(subjectHolder, "请选择主体户名");
    String party = requireText(partyName, "请填写关联方名称");
    String partyKey = normalize(party);
    repository.findByOrgIdAndSubjectHolderNormOrderByIdAsc(orgId, holderNorm).stream()
      .filter(row -> partyKey.equals(row.getPartyNameKey()))
      .findFirst()
      .ifPresent(row -> {
        throw new BusinessException(CommonResultStatus.PARAM_ERROR, "该关联方已存在");
      });
    RelatedParty entity = new RelatedParty();
    entity.setOrgId(orgId);
    entity.setSubjectHolderNorm(holderNorm);
    entity.setSubjectHolder(subjectHolder.trim());
    entity.setPartyName(party);
    entity.setPartyNameKey(partyKey);
    entity.setRelationType(requireRelationType(relationType));
    entity.setIdNo(trimToNull(idNo));
    entity.setAccountNo(trimToNull(accountNo));
    entity.setSource(SOURCE_MANUAL);
    entity.setActive(Boolean.TRUE);
    entity.setRemark(trimToNull(remark));
    entity.setCreatedBy(username);
    entity.setCreatedAt(LocalDateTime.now());
    entity.setUpdatedAt(LocalDateTime.now());
    RelatedParty saved = repository.save(entity);
    syncService.markCounterpartyRelated(orgId, saved.getPartyNameKey(), saved.getPartyName());
    cacheService.invalidate();
    return saved;
  }

  @Transactional
  public RelatedParty update(Long userId, String username, Long id, String partyName,
                             String relationType, String idNo, String accountNo, Boolean active,
                             String remark) {
    Long orgId = orgScope.dataOrgId(userId);
    RelatedParty entity = orgId == null ? null : repository.findByIdAndOrgId(id, orgId)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "关联方不存在"));
    String oldPartyKey = entity.getPartyNameKey();
    if (partyName != null && !partyName.isBlank()) {
      entity.setPartyName(partyName.trim());
      entity.setPartyNameKey(normalize(partyName));
    }
    if (relationType != null) {
      entity.setRelationType(requireRelationType(relationType));
    }
    entity.setIdNo(trimToNull(idNo));
    entity.setAccountNo(trimToNull(accountNo));
    if (active != null) {
      entity.setActive(active);
    }
    entity.setRemark(trimToNull(remark));
    entity.setUpdatedAt(LocalDateTime.now());
    RelatedParty saved = repository.save(entity);
    if (!Objects.equals(oldPartyKey, saved.getPartyNameKey())) {
      syncService.rollbackCounterparty(orgId, oldPartyKey);
    }
    if (Boolean.TRUE.equals(saved.getActive())) {
      syncService.markCounterpartyRelated(orgId, saved.getPartyNameKey(), saved.getPartyName());
    } else {
      syncService.rollbackCounterparty(orgId, saved.getPartyNameKey());
    }
    cacheService.invalidate();
    return saved;
  }

  @Transactional
  public void delete(Long userId, String username, Long id) {
    Long orgId = orgScope.dataOrgId(userId);
    RelatedParty entity = orgId == null ? null : repository.findByIdAndOrgId(id, orgId)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "关联方不存在"));
    String partyKey = entity.getPartyNameKey();
    repository.delete(entity);
    syncService.rollbackCounterparty(orgId, partyKey);
    cacheService.invalidate();
  }

  private static String requireText(String value, String message) {
    if (value == null || value.isBlank()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, message);
    }
    return value.trim();
  }

  private static String requireRelationType(String relationType) {
    String type = relationType == null ? "" : relationType.trim().toUpperCase();
    if (!RELATION_TYPES.contains(type)) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "关系类型不合法");
    }
    return type;
  }

  private static String trimToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  public static String normalize(String value) {
    return TransactionRuleConstants.normalizeCounterpartyName(value);
  }
}
