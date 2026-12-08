package tech.wetech.admin3.keyword.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.keyword.model.KeywordGroup;
import tech.wetech.admin3.keyword.repository.KeywordGroupRepository;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService;
import tech.wetech.admin3.ocrApi.service.BankStatementScopeService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 关键词分组维护与命中分析。
 *
 * <p>匹配口径：在分组的匹配字段（备注/摘要）中命中任一关键词，且交易方向在分组的方向范围内。
 */
@Service
public class KeywordAnalysisService {

  /**
   * 关键词命中结果缓存时间：命中统计要按分组各扫一遍，取 120s。
   */
  private static final long CACHE_MILLIS = 120_000L;

  /** 支持的匹配字段：remark=备注，summary=摘要 */
  private static final Set<String> MATCH_FIELDS = Set.of("remark", "summary");

  /** 支持的方向范围 */
  private static final Set<String> DIRECTIONS = Set.of("ALL", "IN", "OUT");

  private final KeywordGroupRepository groupRepository;
  private final TxnAggregationRepository aggregationRepository;
  private final AnalysisScopeService analysisScopeService;
  private final BankStatementScopeService scopeService;
  private final AnalysisCacheService cacheService;

  public KeywordAnalysisService(KeywordGroupRepository groupRepository,
                                TxnAggregationRepository aggregationRepository,
                                AnalysisScopeService analysisScopeService,
                                BankStatementScopeService scopeService,
                                AnalysisCacheService cacheService) {
    this.groupRepository = groupRepository;
    this.aggregationRepository = aggregationRepository;
    this.analysisScopeService = analysisScopeService;
    this.scopeService = scopeService;
    this.cacheService = cacheService;
  }

  /**
   * 为指定用户初始化两个预置分组；该用户已有分组时跳过。预置分组按用户各自一份，互不影响。
   */
  @Transactional
  public void ensurePresets(Long userId) {
    if (userId == null || groupRepository.countByOwnerUserId(userId) > 0) {
      return;
    }
    ensurePreset(userId, "借款/还款", "借款,还款", "remark,summary", "ALL",
      "借款、还款类往来，含银行贷款还款");
    ensurePreset(userId, "工资/货款", "工资,货款", "remark,summary", "IN",
      "收入中的工资、货款类进账");
  }

  private void ensurePreset(Long userId, String name, String keywords, String fields, String direction,
                            String remark) {
    if (groupRepository.findByNameAndOwnerUserId(name, userId).isPresent()) {
      return;
    }
    KeywordGroup group = new KeywordGroup();
    group.setOwnerUserId(userId);
    group.setName(name);
    group.setKeywords(keywords);
    group.setFields(fields);
    group.setDirection(direction);
    group.setEnabled(Boolean.TRUE);
    group.setBuiltin(Boolean.TRUE);
    group.setRemark(remark);
    groupRepository.save(group);
  }

  /**
   * 分组列表：只返回当前用户自己的分组（管理员同样只看自己的）。
   * 预置分组按用户各存一份，若管理员聚合全部用户的分组，配置弹窗会出现多份同名分组且启停状态不一致。
   */
  public List<KeywordGroup> listGroups(Long userId) {
    ensurePresets(userId);
    return groupRepository.findAllByOwnerUserIdOrderByIdAsc(userId);
  }

  /**
   * 参与分析的分组：始终使用当前用户自己的启用分组，管理员也不会混入其他用户的分组。
   */
  public List<KeywordGroup> listEnabledGroups(Long userId) {
    ensurePresets(userId);
    return groupRepository.findAllByOwnerUserIdOrderByIdAsc(userId).stream()
      .filter(g -> Boolean.TRUE.equals(g.getEnabled()))
      .toList();
  }

  public KeywordGroup getGroup(Long id, Long userId) {
    KeywordGroup group = groupRepository.findById(id)
      .orElseThrow(() -> new IllegalArgumentException("关键词分组不存在"));
    if (!scopeService.isAdmin(userId)
      && (userId == null || !userId.equals(group.getOwnerUserId()))) {
      throw new IllegalArgumentException("无权操作他人创建的关键词分组");
    }
    return group;
  }

  @Transactional
  public KeywordGroup createGroup(KeywordGroup source, Long userId) {
    groupRepository.findByNameAndOwnerUserId(source.getName(), userId).ifPresent(g -> {
      throw new IllegalArgumentException("分组名称已存在");
    });
    KeywordGroup group = new KeywordGroup();
    applyGroup(group, source);
    group.setOwnerUserId(userId);
    group.setBuiltin(Boolean.FALSE);
    KeywordGroup saved = groupRepository.save(group);
    // 分组变更会改变命中结果，清分析缓存
    cacheService.invalidate();
    return saved;
  }

  @Transactional
  public KeywordGroup updateGroup(Long id, KeywordGroup source, Long userId) {
    KeywordGroup group = getGroup(id, userId);
    groupRepository.findByNameAndOwnerUserId(source.getName(), group.getOwnerUserId()).ifPresent(existing -> {
      if (!existing.getId().equals(id)) {
        throw new IllegalArgumentException("分组名称已存在");
      }
    });
    applyGroup(group, source);
    KeywordGroup saved = groupRepository.save(group);
    cacheService.invalidate();
    return saved;
  }

  private void applyGroup(KeywordGroup target, KeywordGroup source) {
    String name = source.getName() == null ? "" : source.getName().trim();
    if (name.isEmpty()) {
      throw new IllegalArgumentException("分组名称不能为空");
    }
    String keywords = source.getKeywords() == null ? "" : source.getKeywords().trim();
    if (keywords.isEmpty()) {
      throw new IllegalArgumentException("关键词不能为空");
    }
    String remark = source.getRemark() == null ? "" : source.getRemark().trim();
    target.setName(name);
    target.setKeywords(keywords);
    target.setFields(normalizeFields(source.getFields()));
    target.setDirection(normalizeDirection(source.getDirection()));
    target.setEnabled(source.getEnabled() == null ? Boolean.TRUE : source.getEnabled());
    target.setRemark(remark.isEmpty() ? null : remark);
  }

  /** 匹配字段规范化：仅允许备注/摘要，未配置时按两者都匹配 */
  private static String normalizeFields(String value) {
    List<String> fields = split(value);
    if (fields.isEmpty()) {
      return "remark,summary";
    }
    for (String field : fields) {
      if (!MATCH_FIELDS.contains(field)) {
        throw new IllegalArgumentException("匹配字段仅支持 remark（备注）或 summary（摘要）");
      }
    }
    return String.join(",", fields);
  }

  /** 方向范围规范化：仅允许 ALL/IN/OUT，未配置时按全部方向 */
  private static String normalizeDirection(String value) {
    String direction = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    if (direction.isEmpty()) {
      return "ALL";
    }
    if (!DIRECTIONS.contains(direction)) {
      throw new IllegalArgumentException("方向范围仅支持 ALL、IN、OUT");
    }
    return direction;
  }

  @Transactional
  public KeywordGroup setEnabled(Long id, boolean enabled, Long userId) {
    KeywordGroup group = getGroup(id, userId);
    group.setEnabled(enabled);
    KeywordGroup saved = groupRepository.save(group);
    cacheService.invalidate();
    return saved;
  }

  @Transactional
  public void deleteGroup(Long id, Long userId) {
    KeywordGroup group = getGroup(id, userId);
    if (Boolean.TRUE.equals(group.getBuiltin())) {
      throw new IllegalArgumentException("预置分组不可删除，可停用");
    }
    groupRepository.delete(group);
    cacheService.invalidate();
  }

  /**
   * 按当前可见范围（可再按户名收窄）计算各启用分组的命中情况。
   *
   * <p>命中统计、逐月统计、命中明细都由库内聚合完成，明细按分页返回。
   */
  public AnalysisResult analyze(Long userId, String accountHolder, int page, int size) {
    String holderFilter = accountHolder == null ? "" : accountHolder.trim();
    if (userId == null) {
      return new AnalysisResult(holderFilter, 0, List.of());
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(userId);
    if (scope.empty()) {
      return new AnalysisResult(holderFilter, 0, List.of());
    }
    String key = cacheService.key("keyword-analysis", userId, scope.hash(), holderFilter, page, size);
    return cacheService.get(key, CACHE_MILLIS,
      () -> computeAnalysis(userId, scope, holderFilter, page, size));
  }

  private AnalysisResult computeAnalysis(Long userId, AnalysisScopeService.Scope scope,
                                         String holderFilter, int page, int size) {
    List<KeywordGroup> groups = listEnabledGroups(userId);
    if (groups.isEmpty()) {
      return new AnalysisResult(holderFilter, 0, List.of());
    }
    String holderExact = holderFilter.isEmpty() ? null : holderFilter;
    int effectiveSize = Math.min(Math.max(size, 1), 500);
    int offset = (Math.max(page, 1) - 1) * effectiveSize;
    long totalScanned = aggregationRepository.keywordScanned(scope, holderExact);

    List<GroupResult> results = new ArrayList<>();
    for (KeywordGroup group : groups) {
      results.add(analyzeGroup(group, scope, holderExact, totalScanned, effectiveSize, offset));
    }
    return new AnalysisResult(holderFilter, (int) totalScanned, results);
  }

  private GroupResult analyzeGroup(KeywordGroup group, AnalysisScopeService.Scope scope,
                                   String holderExact, long totalScanned, int size, int offset) {
    List<String> keywordList = split(group.getKeywords());
    Set<String> fields = Set.copyOf(split(group.getFields()));
    boolean allowIncome = !"OUT".equals(group.getDirection());
    boolean allowExpense = !"IN".equals(group.getDirection());
    boolean useRemark = fields.contains("remark");
    boolean useSummary = fields.contains("summary");

    var agg = aggregationRepository.keywordAggregate(scope, holderExact, keywordList,
      allowIncome, allowExpense, useRemark, useSummary);
    List<KeywordStat> stats = agg.perKeyword().stream()
      .map(k -> new KeywordStat(k.keyword(), k.count(), k.amount()))
      .toList();

    // 明细按页取，命中关键词在 Java 侧按同一份字段/词表还原，避免 SQL 回传拼接字符串
    List<TxnRow> details = aggregationRepository.keywordDetails(scope, holderExact, keywordList,
        allowIncome, allowExpense, useRemark, useSummary, size, offset).stream()
      .map(row -> {
        BigDecimal amount = row.amount() == null ? BigDecimal.ZERO : row.amount();
        BigDecimal signed = "入".equals(row.direction()) ? amount : amount.negate();
        return new TxnRow(row.id(), row.statementId(), row.transDate(), row.direction(), signed,
          row.counterpartyName(), row.summary(), row.remark(), row.bankName(), row.accountNo(),
          row.accountHolder(), matchedKeywords(row.remark(), row.summary(), keywordList, fields));
      })
      .toList();

    double hitRate = totalScanned == 0 ? 0
      : BigDecimal.valueOf(agg.matchedCount() * 100.0 / totalScanned)
      .setScale(2, RoundingMode.HALF_UP).doubleValue();

    List<MonthRow> monthRows = aggregationRepository.keywordMonthly(scope, holderExact, keywordList,
        useRemark, useSummary).stream()
      .map(row -> new MonthRow(row.month(), row.amount(), row.count(),
        row.perKeyword().stream()
          .map(k -> new KeywordStat(k.keyword(), k.count(), k.amount()))
          .toList()))
      .toList();

    return new GroupResult(group.getId(), group.getName(), group.getKeywords(), group.getFields(),
      keywordList, group.getDirection(), agg.matchedCount(), hitRate, agg.hitAmount(), stats,
      details, monthRows, agg.matchedCount());
  }

  private static List<String> matchedKeywords(String remark, String summary,
                                              List<String> keywords, Set<String> fields) {
    StringBuilder haystack = new StringBuilder();
    if (fields.contains("remark") && remark != null) {
      haystack.append(remark.toLowerCase(Locale.ROOT)).append('\u0001');
    }
    if (fields.contains("summary") && summary != null) {
      haystack.append(summary.toLowerCase(Locale.ROOT)).append('\u0001');
    }
    if (haystack.isEmpty()) {
      return List.of();
    }
    String text = haystack.toString();
    List<String> matched = new ArrayList<>();
    for (String keyword : keywords) {
      if (!keyword.isEmpty() && text.contains(keyword)) {
        matched.add(keyword);
      }
    }
    return matched;
  }

  private static List<String> split(String value) {
    List<String> items = new ArrayList<>();
    if (value == null) {
      return items;
    }
    for (String part : value.split("[,，;；\\s]+")) {
      String item = part.trim().toLowerCase(Locale.ROOT);
      if (!item.isEmpty() && !items.contains(item)) {
        items.add(item);
      }
    }
    return items;
  }

  public record AnalysisResult(String scopeHolder, int totalScanned, List<GroupResult> groups) {
  }

  public record GroupResult(Long groupId, String name, String keywords, String fields,
                            List<String> keywordList, String direction,
                            long hitCount, double hitRate, BigDecimal hitAmount,
                            List<KeywordStat> keywordStats, List<TxnRow> details, List<MonthRow> months,
                            long total) {
  }

  public record KeywordStat(String keyword, long count, BigDecimal amount) {
  }

  public record TxnRow(Long id, Long statementId, java.time.LocalDate transDate, String direction,
                       BigDecimal amount, String counterpartyName, String summary, String remark,
                       String bankName, String accountNo, String accountHolder,
                       List<String> matchedKeywords) {
  }

  public record MonthRow(String month, BigDecimal incomeAmount, long incomeCount,
                         List<KeywordStat> keywordStats) {
  }
}
