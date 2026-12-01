package tech.wetech.admin3.ocrApi.service;

import org.springframework.stereotype.Service;
import tech.wetech.admin3.common.scope.OrgScopeService;

import java.util.List;
import java.util.Set;

/**
 * 分析类接口的数据可见范围。
 *
 * <p>只算参数（组织子树、分享单、派生数据组织），不加载流水单实体；
 * 范围以 SQL 片段下推到聚合查询，避免生成可能上千个 id 的 IN 列表。
 * 组织树遍历成本不低且一次请求要用多次，按「用户 + 数据版本」缓存 60 秒。
 */
@Service
public class AnalysisScopeService {

  private static final long SCOPE_TTL_MILLIS = 60_000L;

  private final BankStatementScopeService scopeService;
  private final OrgScopeService orgScope;
  private final AnalysisCacheService cacheService;

  public AnalysisScopeService(BankStatementScopeService scopeService, OrgScopeService orgScope,
                              AnalysisCacheService cacheService) {
    this.scopeService = scopeService;
    this.orgScope = orgScope;
    this.cacheService = cacheService;
  }

  /**
   * 组织子树内 + 被分享给该用户的流水单。
   */
  public Scope scope(Long userId) {
    if (userId == null) {
      return Scope.EMPTY;
    }
    String key = "scope|" + userId + "|" + cacheService.dataVersion();
    return cacheService.get(key, SCOPE_TTL_MILLIS, () -> loadScope(userId));
  }

  private Scope loadScope(Long userId) {
    BankStatementScopeService.Visibility visibility = scopeService.visibilityOf(userId);
    if (visibility.nothing()) {
      return Scope.EMPTY;
    }
    return new Scope(Set.copyOf(visibility.orgIds()), sorted(visibility.sharedIds()),
      orgScope.dataOrgId(userId));
  }

  /**
   * 首页看板口径：只按组织子树，不叠加跨组织分享。
   */
  public Scope dashboardScope(Long userId) {
    if (userId == null) {
      return Scope.EMPTY;
    }
    return new Scope(Set.copyOf(orgScope.scopeOrgIds(userId)), List.of(), orgScope.dataOrgId(userId));
  }

  private static List<Long> sorted(List<Long> ids) {
    return ids.stream().sorted().toList();
  }

  public record Scope(Set<Long> orgIds, List<Long> sharedIds, Long dataOrgId) {

    static final Scope EMPTY = new Scope(Set.of(), List.of(), null);

    public boolean empty() {
      return orgIds.isEmpty() && sharedIds.isEmpty();
    }

    /**
     * 可见范围指纹，用于缓存 key；集合的 hashCode 与顺序无关，分享单已排序。
     */
    public long hash() {
      return 31L * orgIds.hashCode() + sharedIds.hashCode();
    }
  }
}
