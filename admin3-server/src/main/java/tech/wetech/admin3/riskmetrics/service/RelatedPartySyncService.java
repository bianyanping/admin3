package tech.wetech.admin3.riskmetrics.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.risk.model.RiskCounterparty;
import tech.wetech.admin3.risk.repository.RiskCounterpartyRepository;
import tech.wetech.admin3.riskmetrics.model.RelatedParty;
import tech.wetech.admin3.riskmetrics.repository.RelatedPartyRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 交易对手分类与关联方名单的双向同步。
 *
 * <ul>
 *   <li>分类置为 RELATED_PARTY：在关联方名单补建来源为 SYNC 的记录，关系类型固定 OTHER；</li>
 *   <li>分类改回其他值：只清理由同步产生的记录，人工维护的记录不动；</li>
 *   <li>关联方名单新增/删除：反向标记或回退对手分类，人工校正过的分类不覆盖。</li>
 * </ul>
 *
 * <p>同步记录以「组织 + 主体户名归一化 + 关联方名称归一化」唯一，重复设置不会产生重复行。
 */
@Service
public class RelatedPartySyncService {

  public static final String SOURCE_SYNC = "SYNC";

  private static final String RELATION_OTHER = "OTHER";
  private static final String SYNC_CREATED_BY = "system";

  private final RelatedPartyRepository relatedPartyRepository;
  private final RiskCounterpartyRepository counterpartyRepository;

  public RelatedPartySyncService(RelatedPartyRepository relatedPartyRepository,
                                 RiskCounterpartyRepository counterpartyRepository) {
    this.relatedPartyRepository = relatedPartyRepository;
    this.counterpartyRepository = counterpartyRepository;
  }

  /**
   * 组织内已生效的关联方名称键，供自动分类第一条规则匹配。
   */
  @Transactional(readOnly = true)
  public Set<String> activePartyKeys(Long orgId) {
    if (orgId == null) {
      return Set.of();
    }
    return new HashSet<>(relatedPartyRepository.findActivePartyKeysByOrgId(orgId));
  }

  /**
   * 分类变为 RELATED_PARTY 时补建同步关联方记录；已存在则复用，不重复插入。
   */
  @Transactional
  public void ensureSynced(Long orgId, String holderNorm, String holderDisplay, String nameKey,
                           String displayName) {
    if (orgId == null || isBlank(holderNorm) || isBlank(nameKey)) {
      return;
    }
    List<RelatedParty> existing = relatedPartyRepository
      .findByOrgIdAndSubjectHolderNormOrderByIdAsc(orgId, holderNorm);
    for (RelatedParty row : existing) {
      if (nameKey.equals(row.getPartyNameKey())) {
        reactivateIfSynced(row);
        return;
      }
    }
    relatedPartyRepository.save(buildSynced(orgId, holderNorm, holderDisplay, nameKey, displayName));
  }

  /**
   * 批量补建：自动分类一次处理多条命中特征词的对手，避免逐条回查关联方名单。
   */
  @Transactional
  public void ensureSyncedBatch(Long orgId, String holderNorm, String holderDisplay,
                                List<RiskCounterparty> rows) {
    if (orgId == null || isBlank(holderNorm) || rows == null || rows.isEmpty()) {
      return;
    }
    String holder = isBlank(holderDisplay) ? holderNorm : holderDisplay.trim();
    List<RelatedParty> existing = relatedPartyRepository
      .findByOrgIdAndSubjectHolderNormOrderByIdAsc(orgId, holderNorm);
    java.util.Map<String, RelatedParty> byKey = new java.util.HashMap<>();
    for (RelatedParty row : existing) {
      byKey.put(row.getPartyNameKey(), row);
    }
    List<RelatedParty> changed = new ArrayList<>();
    for (RiskCounterparty counterparty : rows) {
      String key = counterparty.getNameKey();
      if (key == null || key.isBlank()) {
        continue;
      }
      RelatedParty row = byKey.get(key);
      if (row != null) {
        if (!Boolean.TRUE.equals(row.getActive()) && SOURCE_SYNC.equals(row.getSource())) {
          reactivateIfSynced(row);
          changed.add(row);
        }
        continue;
      }
      RelatedParty created = buildSynced(orgId, holderNorm, holder, key,
        counterparty.getDisplayName());
      byKey.put(key, created);
      changed.add(created);
    }
    if (!changed.isEmpty()) {
      relatedPartyRepository.saveAll(changed);
    }
  }

  /**
   * 分类从 RELATED_PARTY 改为其他值：删除该户名下由同步产生的关联方记录。
   */
  @Transactional
  public int deleteSyncedForCategory(Long orgId, String holderNorm, String nameKey) {
    if (orgId == null || isBlank(nameKey)) {
      return 0;
    }
    List<RelatedParty> candidates = isBlank(holderNorm)
      ? relatedPartyRepository.findByOrgIdAndPartyNameKeyAndSource(orgId, nameKey, SOURCE_SYNC)
      : relatedPartyRepository.findByOrgIdAndSubjectHolderNormAndPartyNameKeyAndSource(
        orgId, holderNorm, nameKey, SOURCE_SYNC);
    if (candidates.isEmpty()) {
      return 0;
    }
    relatedPartyRepository.deleteAll(candidates);
    return candidates.size();
  }

  /**
   * 关联方名单新增或重新生效：对应对手分类置为 RELATED_PARTY（来源 SYNC）。
   * 已人工校正为 RELATED_PARTY 的保持 MANUAL，便于删除名单时保留。
   */
  @Transactional
  public void markCounterpartyRelated(Long orgId, String nameKey, String displayName) {
    if (orgId == null || isBlank(nameKey)) {
      return;
    }
    for (RiskCounterparty row : counterpartyRepository.findByOrgIdAndNameKey(orgId, nameKey)) {
      if (RiskCounterpartyCategoryService.RELATED_PARTY.equals(row.getCategory())) {
        return;
      }
      row.setCategory(RiskCounterpartyCategoryService.RELATED_PARTY);
      row.setCategorySource(SOURCE_SYNC);
      row.setCategoryUpdatedAt(LocalDateTime.now());
      if (isBlank(row.getDisplayName()) && !isBlank(displayName)) {
        row.setDisplayName(displayName.trim());
      }
      counterpartyRepository.save(row);
      return;
    }
  }

  /**
   * 关联方名单删除或失效：若组织内已无同名生效记录，且分类是同步置上的，则回退为自动分类结果。
   */
  @Transactional
  public void rollbackCounterparty(Long orgId, String nameKey) {
    if (orgId == null || isBlank(nameKey)) {
      return;
    }
    if (relatedPartyRepository.existsByOrgIdAndPartyNameKeyAndActiveTrue(orgId, nameKey)) {
      return;
    }
    for (RiskCounterparty row : counterpartyRepository.findByOrgIdAndNameKey(orgId, nameKey)) {
      if (!RiskCounterpartyCategoryService.RELATED_PARTY.equals(row.getCategory())
        || !SOURCE_SYNC.equals(row.getCategorySource())) {
        continue;
      }
      row.setCategory(RiskCounterpartyCategoryService.classify(row.getNameKey(),
        row.getDisplayName(), Boolean.TRUE.equals(row.getConsumer())));
      row.setCategorySource(RiskCounterpartyCategoryService.SOURCE_AUTO);
      row.setCategoryUpdatedAt(LocalDateTime.now());
      counterpartyRepository.save(row);
    }
  }

  /**
   * 对手主数据重建后清理：同步产生的关联方记录若已找不到对应对手，一并删除。
   */
  @Transactional
  public int removeSyncedWithoutCounterparty(Long orgId) {
    if (orgId == null) {
      return 0;
    }
    Set<String> counterpartyKeys = new HashSet<>();
    for (RiskCounterparty row : counterpartyRepository.findByOrgId(orgId)) {
      counterpartyKeys.add(row.getNameKey());
    }
    List<RelatedParty> stale = new ArrayList<>();
    for (RelatedParty row : relatedPartyRepository.findByOrgIdAndSource(orgId, SOURCE_SYNC)) {
      if (!counterpartyKeys.contains(row.getPartyNameKey())) {
        stale.add(row);
      }
    }
    if (stale.isEmpty()) {
      return 0;
    }
    relatedPartyRepository.deleteAll(stale);
    return stale.size();
  }

  private RelatedParty buildSynced(Long orgId, String holderNorm, String holderDisplay,
                                   String nameKey, String displayName) {
    LocalDateTime now = LocalDateTime.now();
    RelatedParty entity = new RelatedParty();
    entity.setOrgId(orgId);
    entity.setSubjectHolderNorm(holderNorm);
    entity.setSubjectHolder(isBlank(holderDisplay) ? holderNorm : holderDisplay.trim());
    entity.setPartyName(isBlank(displayName) ? nameKey : displayName.trim());
    entity.setPartyNameKey(nameKey);
    entity.setRelationType(RELATION_OTHER);
    entity.setSource(SOURCE_SYNC);
    entity.setActive(Boolean.TRUE);
    entity.setCreatedBy(SYNC_CREATED_BY);
    entity.setCreatedAt(now);
    entity.setUpdatedAt(now);
    return entity;
  }

  private static void reactivateIfSynced(RelatedParty row) {
    if (!Boolean.TRUE.equals(row.getActive()) && SOURCE_SYNC.equals(row.getSource())) {
      row.setActive(Boolean.TRUE);
      row.setUpdatedAt(LocalDateTime.now());
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
