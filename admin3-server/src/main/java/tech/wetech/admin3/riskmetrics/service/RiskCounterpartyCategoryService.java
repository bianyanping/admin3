package tech.wetech.admin3.riskmetrics.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService;
import tech.wetech.admin3.ocrApi.service.TransactionRuleConstants;
import tech.wetech.admin3.risk.model.RiskCounterparty;
import tech.wetech.admin3.risk.repository.RiskCounterpartyRepository;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.HolderCategoryRow;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 交易对手经营属性分类：AUTO 自动推断 + MANUAL 人工校正。
 *
 * <p>分类用于经营收入/支出占比、上下游集中度等指标；人工校正后不再被自动规则覆盖。
 */
@Service
public class RiskCounterpartyCategoryService {

  public static final String SOURCE_AUTO = "AUTO";
  public static final String SOURCE_MANUAL = "MANUAL";
  public static final String SOURCE_SYNC = "SYNC";

  public static final String SUPPLIER = "SUPPLIER";
  public static final String CUSTOMER = "CUSTOMER";
  public static final String BUSINESS = "BUSINESS";
  public static final String PERSONAL = "PERSONAL";
  public static final String FINANCIAL = "FINANCIAL";
  public static final String LENDING = "LENDING";
  public static final String CONSUMER_MERCHANT = "CONSUMER_MERCHANT";
  public static final String RELATED_PARTY = "RELATED_PARTY";
  public static final String OTHER = "OTHER";

  private static final int MAX_PAGE_SIZE = 200;

  public static final Map<String, String> CATEGORY_LABELS = new LinkedHashMap<>();

  static {
    CATEGORY_LABELS.put(SUPPLIER, "供应商");
    CATEGORY_LABELS.put(CUSTOMER, "客户");
    CATEGORY_LABELS.put(BUSINESS, "经营往来");
    CATEGORY_LABELS.put(PERSONAL, "个人");
    CATEGORY_LABELS.put(FINANCIAL, "金融机构");
    CATEGORY_LABELS.put(LENDING, "网贷/资方平台");
    CATEGORY_LABELS.put(CONSUMER_MERCHANT, "消费商户");
    CATEGORY_LABELS.put(RELATED_PARTY, "关联方");
    CATEGORY_LABELS.put(OTHER, "其他");
  }

  private static final List<String> FINANCIAL_KEYWORDS = List.of(
    "银行", "农商", "农信", "信用社", "村镇银行", "邮储", "证券", "保险", "信托", "基金",
    "期货", "金融", "支付", "银联", "理财");

  private static final List<String> LENDING_KEYWORDS = List.of(
    "借呗", "花呗", "网商贷", "微粒贷", "金条", "白条", "度小满", "有钱花", "360借条",
    "美团借钱", "招联", "马上消费", "中原消费", "中邮消费", "还呗", "分期乐", "安逸花",
    "拍拍贷", "宜人贷", "你我贷", "玖富", "小赢", "维信", "平安普惠", "省呗", "众安",
    "消费金融", "小额贷款", "小贷", "助贷", "融资租赁", "保理", "融资担保");

  private static final List<String> BUSINESS_KEYWORDS = List.of(
    "公司", "厂", "贸易", "商行", "商店", "超市", "酒店", "餐饮", "建材", "物流", "科技",
    "实业", "集团", "合作社", "经营部", "批发", "门市", "商贸", "供应链", "工程", "材料");

  private final RiskCounterpartyRepository counterpartyRepository;
  private final AnalysisCacheService cacheService;
  private final AnalysisScopeService analysisScopeService;
  private final RiskMetricAggregationRepository aggregation;
  private final RiskMetricConfigService configService;
  private final RelatedPartySyncService relatedPartySyncService;

  public RiskCounterpartyCategoryService(RiskCounterpartyRepository counterpartyRepository,
                                         AnalysisCacheService cacheService,
                                         AnalysisScopeService analysisScopeService,
                                         RiskMetricAggregationRepository aggregation,
                                         RiskMetricConfigService configService,
                                         RelatedPartySyncService relatedPartySyncService) {
    this.counterpartyRepository = counterpartyRepository;
    this.cacheService = cacheService;
    this.analysisScopeService = analysisScopeService;
    this.aggregation = aggregation;
    this.configService = configService;
    this.relatedPartySyncService = relatedPartySyncService;
  }

  /**
   * 自动补齐当前组织内未分类的对手；人工校正的分类保持不变。
   *
   * <p>关联方识别优先于经营属性规则：对手名命中已维护的关联方名单，或命中可配置的关联方特征词，
   * 均标记为 RELATED_PARTY；后者同时沉淀一条关联方记录（来源 SYNC），保证 L03/L04/L09 立即可算。
   */
  @Transactional
  public int autoFill(Long orgId, String holderNorm, String holderDisplay) {
    if (orgId == null) {
      return 0;
    }
    List<RiskCounterparty> rows = counterpartyRepository.findUnclassifiedByOrgId(orgId);
    if (rows.isEmpty()) {
      return 0;
    }
    java.util.Set<String> relatedKeys = relatedPartySyncService.activePartyKeys(orgId);
    List<String> featureWords = configService.resolve(orgId, null).keywords("relatedPartyKeywords");
    List<RiskCounterparty> changed = new ArrayList<>();
    List<RiskCounterparty> featureHits = new ArrayList<>();
    LocalDateTime now = LocalDateTime.now();
    for (RiskCounterparty row : rows) {
      String category;
      if (relatedKeys.contains(row.getNameKey())) {
        category = RELATED_PARTY;
      } else if (containsFeatureWord(row.getNameKey(), row.getDisplayName(), featureWords)) {
        category = RELATED_PARTY;
        featureHits.add(row);
      } else {
        category = classify(row.getNameKey(), row.getDisplayName(),
          Boolean.TRUE.equals(row.getConsumer()));
      }
      row.setCategory(category);
      row.setCategorySource(SOURCE_AUTO);
      row.setCategoryUpdatedAt(now);
      changed.add(row);
    }
    counterpartyRepository.saveAll(changed);
    if (!featureHits.isEmpty()) {
      relatedPartySyncService.ensureSyncedBatch(orgId, holderNorm, holderDisplay, featureHits);
    }
    cacheService.invalidate();
    return changed.size();
  }

  /**
   * 人工校正分类。对手尚未沉淀到组织主数据时补建一条最小记录，保证分类保存可用。
   *
   * <p>RELATED_PARTY 会同步补建关联方记录，改为其他分类时清理由同步产生的记录。
   */
  @Transactional
  public RiskCounterparty manualUpdate(Long orgId, String nameKey, String displayName,
                                       String category, String username, String accountHolder) {
    if (orgId == null) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "缺少组织信息");
    }
    String normalizedNameKey = nameKey == null ? "" : nameKey.trim();
    if (normalizedNameKey.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "缺少对手名称");
    }
    String normalizedCategory = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if (!CATEGORY_LABELS.containsKey(normalizedCategory)) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "分类不合法");
    }
    RiskCounterparty row = counterpartyRepository.findByOrgIdAndNameKey(orgId, normalizedNameKey)
      .stream().findFirst()
      .orElseGet(() -> {
        RiskCounterparty created = new RiskCounterparty();
        created.setOrgId(orgId);
        created.setNameKey(normalizedNameKey);
        created.setDisplayName(displayName == null || displayName.isBlank()
          ? normalizedNameKey : displayName.trim());
        created.setTxnCount(0);
        created.setIncomeCount(0);
        created.setIncomeTotal(java.math.BigDecimal.ZERO);
        created.setExpenseCount(0);
        created.setExpenseTotal(java.math.BigDecimal.ZERO);
        created.setAccountCount(0);
        created.setHolderCount(0);
        created.setConsumer(Boolean.FALSE);
        return created;
      });
    String oldCategory = row.getCategory();
    row.setCategory(normalizedCategory);
    row.setCategorySource(SOURCE_MANUAL);
    row.setCategoryUpdatedAt(LocalDateTime.now());
    RiskCounterparty saved = counterpartyRepository.save(row);
    if (RELATED_PARTY.equals(normalizedCategory)) {
      String holderNorm = accountHolder == null ? "" : TransactionRuleConstants
        .normalizeCounterpartyName(accountHolder);
      relatedPartySyncService.ensureSynced(orgId, holderNorm, accountHolder,
        saved.getNameKey(), saved.getDisplayName());
    } else if (RELATED_PARTY.equals(oldCategory)) {
      // 分类是组织级口径，改回其他值时应清理所有户名下由同步产生的记录
      relatedPartySyncService.deleteSyncedForCategory(orgId, null, saved.getNameKey());
    }
    cacheService.invalidate();
    return saved;
  }

  /**
   * 指定户名的对手分类清单：只列出与该户名发生过收支往来的对手，
   * 交易笔数按该户名口径实时统计；分类筛选、名称搜索与服务端分页继续可用。
   */
  @Transactional(readOnly = true)
  public CategoryPage page(Long userId, String accountHolder, String category, String keyword,
                           int page, int size) {
    int safePage = Math.max(page, 1);
    int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    String holder = accountHolder == null ? "" : accountHolder.trim();
    if (holder.isEmpty()) {
      return new CategoryPage(List.of(), 0, safePage, safeSize);
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(userId);
    if (scope.empty() || scope.dataOrgId() == null) {
      return new CategoryPage(List.of(), 0, safePage, safeSize);
    }
    String holderNorm = TransactionRuleConstants.normalizeCounterpartyName(holder);
    if (holderNorm.isEmpty()) {
      return new CategoryPage(List.of(), 0, safePage, safeSize);
    }
    String categoryFilter = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
    int offset = (safePage - 1) * safeSize;
    RiskMetricAggregationRepository.HolderCategoryPage result = aggregation.holderCategories(
      scope, scope.dataOrgId(), holderNorm, categoryFilter, kw, safeSize, offset);
    List<CategoryRow> rows = result.rows().stream()
      .map(RiskCounterpartyCategoryService::toCategoryRow)
      .toList();
    return new CategoryPage(rows, result.total(), safePage, safeSize);
  }

  private static CategoryRow toCategoryRow(HolderCategoryRow row) {
    String current = row.category() == null || row.category().isEmpty()
      ? OTHER : row.category();
    return new CategoryRow(row.nameKey(), row.displayName(), current,
      CATEGORY_LABELS.getOrDefault(current, current), row.categorySource(),
      row.txnCount(), row.incomeTotal(), row.expenseTotal());
  }

  /**
   * 自动分类规则：消费型 → 网贷/资方 → 金融机构 → 经营主体 → 个人 → 其他。
   */
  public static String classify(String nameKey, String displayName, boolean consumer) {
    String text = ((nameKey == null ? "" : nameKey) + (displayName == null ? "" : displayName))
      .toLowerCase(Locale.ROOT);
    String compact = text.replaceAll("[\\s\\u3000]", "");
    if (consumer) {
      return CONSUMER_MERCHANT;
    }
    if (containsAny(compact, LENDING_KEYWORDS)) {
      return LENDING;
    }
    if (containsAny(compact, FINANCIAL_KEYWORDS)) {
      return FINANCIAL;
    }
    if (containsAny(compact, BUSINESS_KEYWORDS)) {
      return BUSINESS;
    }
    long chineseChars = compact.chars().filter(c -> c >= 0x4e00 && c <= 0x9fff).count();
    if (compact.length() >= 2 && compact.length() <= 4 && chineseChars == compact.length()) {
      return PERSONAL;
    }
    return OTHER;
  }

  private static boolean containsAny(String text, List<String> keywords) {
    for (String keyword : keywords) {
      if (text.contains(keyword.toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  /**
   * 关联方特征词匹配：对手名（归一化名称 + 展示名）包含任一特征词即视为关联方。
   * 特征词为空时不做判定，只保留「命中已维护关联方名单」这一条规则。
   */
  public static boolean containsFeatureWord(String nameKey, String displayName,
                                            List<String> featureWords) {
    if (featureWords == null || featureWords.isEmpty()) {
      return false;
    }
    String text = ((nameKey == null ? "" : nameKey) + (displayName == null ? "" : displayName))
      .toLowerCase(Locale.ROOT).replaceAll("[\\s\\u3000]", "");
    return containsAny(text, featureWords);
  }

  public static boolean isBusinessIncome(String category) {
    return CUSTOMER.equals(category) || BUSINESS.equals(category);
  }

  public static boolean isBusinessExpense(String category) {
    return SUPPLIER.equals(category) || BUSINESS.equals(category);
  }

  public record CategoryRow(String nameKey, String displayName, String category,
                            String categoryLabel, String categorySource, Integer txnCount,
                            java.math.BigDecimal incomeTotal, java.math.BigDecimal expenseTotal) {
  }

  public record CategoryPage(List<CategoryRow> rows, long total, int page, int size) {
  }
}
