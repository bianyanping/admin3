package tech.wetech.admin3.riskmetrics.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.JsonUtils;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService;
import tech.wetech.admin3.ocrApi.service.TransactionRuleConstants;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.CounterpartyPage;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.CounterpartyRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.CreditSummary;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.DayBalanceRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.DebtRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.FastSummary;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.KeywordRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.LendingRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.MonthlyRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.PeriodStatementRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.PoolingCounts;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.RelatedFlowRow;
import tech.wetech.admin3.riskmetrics.repository.RiskMetricAggregationRepository.Totals;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.MetricGroup;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.MetricItem;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.RiskMetricView;
import tech.wetech.admin3.riskmetrics.service.RiskMetricModels.RiskMetricsResponse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static tech.wetech.admin3.riskmetrics.service.RiskMetricModels.LEVEL_DANGER;
import static tech.wetech.admin3.riskmetrics.service.RiskMetricModels.LEVEL_NORMAL;
import static tech.wetech.admin3.riskmetrics.service.RiskMetricModels.LEVEL_UNKNOWN;
import static tech.wetech.admin3.riskmetrics.service.RiskMetricModels.LEVEL_WARN;

/**
 * 风控指标统一计算服务：一次聚合，产出 R/B/D/A/L/C/Q/X 全部指标并写入快照。
 */
@Service
public class RiskMetricService {

  private static final long CACHE_MILLIS = 300_000L;
  private static final BigDecimal HUNDRED = new BigDecimal("100");

  /**
   * 指标聚合线程池：只执行只读聚合 SQL，一次最多 4 个并发连接。
   */
  private static final ExecutorService AGGREGATION_POOL = Executors.newFixedThreadPool(6,
    runnable -> {
      Thread thread = new Thread(runnable, "risk-metric-aggregation");
      thread.setDaemon(true);
      return thread;
    });

  private final AnalysisScopeService analysisScopeService;
  private final AnalysisCacheService cacheService;
  private final RiskMetricAggregationRepository aggregation;
  private final RiskMetricConfigService configService;
  private final RiskCounterpartyCategoryService categoryService;
  private final tech.wetech.admin3.riskmetrics.repository.RiskReportRepository reportRepository;
  private final JdbcTemplate jdbcTemplate;

  public RiskMetricService(AnalysisScopeService analysisScopeService,
                           AnalysisCacheService cacheService,
                           RiskMetricAggregationRepository aggregation,
                           RiskMetricConfigService configService,
                           RiskCounterpartyCategoryService categoryService,
                           tech.wetech.admin3.riskmetrics.repository.RiskReportRepository reportRepository,
                           JdbcTemplate jdbcTemplate) {
    this.analysisScopeService = analysisScopeService;
    this.cacheService = cacheService;
    this.aggregation = aggregation;
    this.configService = configService;
    this.categoryService = categoryService;
    this.reportRepository = reportRepository;
    this.jdbcTemplate = jdbcTemplate;
  }

  public RiskMetricsResponse metrics(Long userId, String username, String accountHolder,
                                     LocalDate startDate, LocalDate endDate, String productCode) {
    String holder = accountHolder == null ? "" : accountHolder.trim();
    if (holder.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请选择户名");
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(userId);
    if (scope.empty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "暂无可见的收支数据");
    }
    String holderNorm = TransactionRuleConstants.normalizeCounterpartyName(holder);
    Period period = resolvePeriod(startDate, endDate);
    RiskMetricConfigService.EffectiveConfig config = configService.resolve(scope.dataOrgId(), productCode);
    String cacheKey = cacheService.key("risk-metrics", userId, scope.hash(), holderNorm,
      period.start(), period.end(), productCode == null ? "" : productCode);
    RiskMetricsResponse response = cacheService.get(cacheKey, CACHE_MILLIS,
      () -> build(holder, holderNorm, period, config, scope));
    return response;
  }

  /**
   * 指标下钻明细。
   */
  @Transactional(readOnly = true)
  public Map<String, Object> details(Long userId, String accountHolder, LocalDate startDate,
                                     LocalDate endDate, String productCode, String type,
                                     int page, int size) {
    String holder = accountHolder == null ? "" : accountHolder.trim();
    if (holder.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请选择户名");
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(userId);
    if (scope.empty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "暂无可见的收支数据");
    }
    String holderNorm = TransactionRuleConstants.normalizeCounterpartyName(holder);
    Period period = resolvePeriod(startDate, endDate);
    RiskMetricConfigService.EffectiveConfig config = configService.resolve(scope.dataOrgId(), productCode);
    int safeSize = Math.min(Math.max(size, 1), 200);
    int offset = Math.max(page - 1, 0) * safeSize;
    long total = aggregation.detailCount(scope, holderNorm, period.start(), period.end(), type,
      config.decimal("largeAmountThreshold"), config.decimal("integralBase"),
      config.decimal("integralMinAmount"), config.integer("nightStart"), config.integer("nightEnd"),
      config.decimal("fastOutRatio"), config.integer("fastOutDays"));
    List<Map<String, Object>> rows = new ArrayList<>();
    for (var row : aggregation.detailPage(scope, holderNorm, period.start(), period.end(), type,
      config.decimal("largeAmountThreshold"), config.decimal("integralBase"),
      config.decimal("integralMinAmount"), config.integer("nightStart"), config.integer("nightEnd"),
      config.decimal("fastOutRatio"), config.integer("fastOutDays"), safeSize, offset)) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("id", row.id());
      item.put("statementId", row.statementId());
      item.put("transDate", row.transDate() == null ? "" : row.transDate().toString());
      item.put("transTime", row.transTime() == null ? "" : row.transTime());
      item.put("direction", row.direction() == null ? "" : row.direction());
      item.put("amount", row.amount());
      item.put("counterpartyName", row.counterpartyName() == null ? "" : row.counterpartyName());
      item.put("summary", row.summary() == null ? "" : row.summary());
      item.put("bankName", row.bankName() == null ? "" : row.bankName());
      item.put("accountNo", row.accountNo() == null ? "" : row.accountNo());
      item.put("accountHolder", row.accountHolder() == null ? "" : row.accountHolder());
      rows.add(item);
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("total", total);
    result.put("page", page);
    result.put("size", safeSize);
    result.put("items", rows);
    return result;
  }

  // ==================== 计算主体 ====================

  private RiskMetricsResponse build(String holder, String holderNorm, Period period,
                                    RiskMetricConfigService.EffectiveConfig config,
                                    AnalysisScopeService.Scope scope) {
    Long dataOrgId = scope.dataOrgId();
    categoryService.autoFill(dataOrgId, holderNorm, holder);

    List<String> warnings = new ArrayList<>();
    LocalDate start = period.start();
    LocalDate end = period.end();
    int completeMonths = period.completeMonths();
    BigDecimal large = config.decimal("largeAmountThreshold");
    List<String> completeKeys = completeMonthKeys(start, end);

    // 聚合查询彼此独立，按数据组并行执行，缩短首屏等待；快照仍由主线程串行完成
    var coreFuture = CompletableFuture.supplyAsync(() -> new CoreSlice(
      aggregation.totals(scope, holderNorm, start, end, large,
        config.decimal("integralBase"), config.decimal("integralMinAmount"),
        config.integer("nightStart"), config.integer("nightEnd")),
      aggregation.monthly(scope, holderNorm, start, end,
        config.integer("nightStart"), config.integer("nightEnd")),
      aggregation.statements(scope, holderNorm),
      aggregation.dayEndBalances(scope, holderNorm, start, end),
      aggregation.balanceBreaks(scope, holderNorm, start, end)), AGGREGATION_POOL);
    var partyFuture = CompletableFuture.supplyAsync(() -> new PartySlice(
      aggregation.counterparties(scope, dataOrgId, holderNorm, start, end, 5000),
      aggregation.funderCounterpartyKeys(),
      aggregation.relatedFlows(scope, dataOrgId, holderNorm, start, end),
      aggregation.relatedPartyCount(dataOrgId, holderNorm),
      aggregation.funderFlows(scope, dataOrgId, holderNorm, start, end),
      aggregation.lending(scope, holderNorm, start, end),
      aggregation.lendingRefinanceCount(scope, holderNorm, start, end),
      aggregation.cashTotals(scope, holderNorm, start, end),
      aggregation.cashFollowUpCount(scope, holderNorm, start, end),
      aggregation.returnFlowCount(scope, holderNorm, start, end, large)), AGGREGATION_POOL);
    var patternFuture = CompletableFuture.supplyAsync(() -> new PatternSlice(
      List.of(aggregation.debtByKeywords(scope, holderNorm, start, end,
          List.of("信用卡还款", "信用卡", "还款")),
        aggregation.debtByKeywords(scope, holderNorm, start, end,
          List.of("分期", "消费金融", "消金")),
        aggregation.debtByKeywords(scope, holderNorm, start, end,
          List.of("房贷", "住房贷款", "车贷", "汽车贷款", "按揭"))),
      aggregation.fastSummary(scope, holderNorm, start, end, large,
        config.decimal("fastOutRatio"), config.integer("fastOutDays")),
      aggregation.poolingCounts(scope, holderNorm, start, end, large,
        config.decimal("poolingRatio"), config.integer("poolingWindowDays"))), AGGREGATION_POOL);
    // 风险关键词是逐词 LIKE 全表匹配，最耗时：拆成两半并行，结果按关键词顺序合并
    List<String> riskKeywords = config.keywords("riskKeywords");
    int keywordSplit = (riskKeywords.size() + 1) / 2;
    var keywordFutureA = CompletableFuture.supplyAsync(() -> aggregation.riskKeywords(scope,
      holderNorm, start, end, riskKeywords.subList(0, keywordSplit)), AGGREGATION_POOL);
    var keywordFutureB = CompletableFuture.supplyAsync(() -> aggregation.riskKeywords(scope,
      holderNorm, start, end,
      riskKeywords.subList(keywordSplit, riskKeywords.size())), AGGREGATION_POOL);
    var creditFuture = CompletableFuture.supplyAsync(
      () -> new CreditSlice(aggregation.creditSummary(holder),
        aggregation.creditReportCount(holder)), AGGREGATION_POOL);

    CoreSlice coreSlice;
    PartySlice partySlice;
    PatternSlice patternSlice;
    CreditSlice creditSlice;
    List<KeywordRow> keywords;
    try {
      coreSlice = coreFuture.join();
      partySlice = partyFuture.join();
      patternSlice = patternFuture.join();
      creditSlice = creditFuture.join();
      keywords = new ArrayList<>(keywordFutureA.join());
      keywords.addAll(keywordFutureB.join());
    } catch (CompletionException ex) {
      throw ex.getCause() instanceof RuntimeException runtime ? runtime : ex;
    }

    Totals totals = coreSlice.totals();
    Map<String, MonthlyRow> monthly = fillMonths(start, end, coreSlice.monthlyRows());
    List<PeriodStatementRow> statements = coreSlice.statements();
    long balanceBreaks = coreSlice.balanceBreaks();
    List<CounterpartyRow> cps = partySlice.counterparties().rows();
    long cpCount = partySlice.counterparties().total();
    Set<String> funderKeys = partySlice.funderKeys();
    List<LendingRow> lending = partySlice.lending();
    long refinance = partySlice.refinance();
    long cashFollow = partySlice.cashFollow();
    long returnFlow = partySlice.returnFlow();
    DebtRow cash = partySlice.cash();
    List<RelatedFlowRow> relatedFlows = partySlice.relatedFlows();
    long relatedCount = partySlice.relatedCount();
    DebtRow funder = partySlice.funder();
    FastSummary fast = patternSlice.fast();
    long poolingOut = patternSlice.pooling().outflow();
    long poolingIn = patternSlice.pooling().inflow();
    DebtRow cardRepay = patternSlice.debts().get(0);
    DebtRow installment = patternSlice.debts().get(1);
    DebtRow mortgage = patternSlice.debts().get(2);
    CreditSummary credit = creditSlice.credit();
    long creditReports = creditSlice.reportCount();

    BalanceSummary balance = buildBalances(coreSlice.dayBalances(), start, end);
    if (!balance.available()) {
      warnings.add("当前区间没有可用余额，留存率、日均余额与资金沉淀率按不可用展示");
    }
    if (credit == null) {
      warnings.add("该户名未上传综合信息，X02–X05 指标不可用");
    }
    if (relatedCount == 0) {
      warnings.add("未维护关联方名单，关联方往来与资金回流仅按同名内部划转统计");
    }
    if (completeMonths < 3) {
      warnings.add("完整自然月不足 3 个，收入波动率与趋势不计算");
    }
    if (!periodComplete(start, end)) {
      warnings.add("区间首尾不是完整自然月，月度指标仅按完整自然月计");
    }

    // ---------- 收入口径 ----------
    List<BigDecimal> completeIncome = new ArrayList<>();
    List<BigDecimal> completeIncomeCounts = new ArrayList<>();
    for (String key : completeKeys) {
      MonthlyRow row = monthly.get(key);
      completeIncome.add(row == null ? BigDecimal.ZERO : nz(row.incomeAmount()));
      completeIncomeCounts.add(row == null ? BigDecimal.ZERO : BigDecimal.valueOf(row.incomeCount()));
    }
    BigDecimal avgIncome = completeMonths > 0
      ? sum(completeIncome).divide(BigDecimal.valueOf(completeMonths), 2, RoundingMode.HALF_UP)
      : BigDecimal.ZERO;
    BigDecimal avgIncomeCount = completeMonths > 0
      ? sum(completeIncomeCounts).divide(BigDecimal.valueOf(completeMonths), 2, RoundingMode.HALF_UP)
      : BigDecimal.ZERO;
    Double cv = completeIncome.size() >= 3 ? coefficientOfVariation(completeIncome) : null;
    Double trend = completeIncome.size() >= 3 ? trendRatio(completeIncome, Math.min(6, completeIncome.size()), avgIncome) : null;
    BigDecimal totalIncome = nz(totals.incomeAmount());

    List<CounterpartyRow> incomeCps = cps.stream()
      .filter(row -> nz(row.incomeAmount()).compareTo(BigDecimal.ZERO) > 0)
      .sorted(Comparator.comparing((CounterpartyRow row) -> nz(row.incomeAmount())).reversed())
      .toList();
    BigDecimal top1 = incomeCps.isEmpty() ? BigDecimal.ZERO : nz(incomeCps.get(0).incomeAmount());
    BigDecimal top3 = incomeCps.stream().limit(3).map(row -> nz(row.incomeAmount()))
      .reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal hhi = BigDecimal.ZERO;
    if (totalIncome.compareTo(BigDecimal.ZERO) > 0) {
      for (CounterpartyRow row : incomeCps) {
        BigDecimal share = nz(row.incomeAmount()).divide(totalIncome, 6, RoundingMode.HALF_UP);
        hhi = hhi.add(share.multiply(share));
      }
    }
    BigDecimal businessIncome = BigDecimal.ZERO;
    BigDecimal businessExpense = BigDecimal.ZERO;
    for (CounterpartyRow row : cps) {
      String category = row.category() == null ? RiskCounterpartyCategoryService.OTHER : row.category();
      if (RiskCounterpartyCategoryService.isBusinessIncome(category)) {
        businessIncome = businessIncome.add(nz(row.incomeAmount()));
      }
      if (RiskCounterpartyCategoryService.isBusinessExpense(category)) {
        businessExpense = businessExpense.add(nz(row.expenseAmount()));
      }
    }
    long wageMonths = completeKeys.stream().filter(key -> {
      MonthlyRow row = monthly.get(key);
      return row != null && nz(row.wageAmount()).compareTo(BigDecimal.ZERO) > 0;
    }).count();
    long gapMonths = completeIncome.stream()
      .filter(value -> avgIncome.compareTo(BigDecimal.ZERO) > 0
        && value.compareTo(avgIncome.multiply(config.decimal("incomeGapRatio"))) < 0)
      .count();
    BigDecimal retention = (balance.available() && totalIncome.compareTo(BigDecimal.ZERO) > 0)
      ? nz(balance.end()).subtract(nz(balance.start())).add(nz(totals.expenseAmount()))
      .divide(totalIncome, 4, RoundingMode.HALF_UP)
      : null;
    BigDecimal inflowRetention = (balance.available() && totalIncome.compareTo(BigDecimal.ZERO) > 0)
      ? nz(balance.end()).subtract(nz(balance.start())).divide(totalIncome, 4, RoundingMode.HALF_UP)
      : null;
    BigDecimal largeIncomeRatio = ratio(totals.largeIncomeAmount(), totalIncome);
    Seasonal seasonal = completeMonths >= config.integer("seasonalMinMonths")
      ? seasonalIndex(monthly, completeKeys) : null;

    // ---------- 经营真实性 ----------
    List<CounterpartyRow> expenseCps = cps.stream()
      .filter(row -> nz(row.expenseAmount()).compareTo(BigDecimal.ZERO) > 0)
      .sorted(Comparator.comparing((CounterpartyRow row) -> nz(row.expenseAmount())).reversed())
      .toList();
    BigDecimal top5Supplier = expenseCps.stream()
      .filter(row -> RiskCounterpartyCategoryService.isBusinessExpense(row.category()))
      .limit(5).map(row -> nz(row.expenseAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal businessExpenseTotal = expenseCps.stream()
      .filter(row -> RiskCounterpartyCategoryService.isBusinessExpense(row.category()))
      .map(row -> nz(row.expenseAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal top5Customer = incomeCps.stream()
      .filter(row -> RiskCounterpartyCategoryService.isBusinessIncome(row.category()))
      .limit(5).map(row -> nz(row.incomeAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal top5SupplierRatio = ratio(top5Supplier, businessExpenseTotal);
    BigDecimal top5CustomerRatio = ratio(top5Customer, businessIncome);
    BigDecimal businessExpenseRatio = ratio(businessExpense, businessIncome);
    BigDecimal integralRatio = ratio(BigDecimal.valueOf(totals.integralCount()),
      BigDecimal.valueOf(totals.totalCount()));
    BigDecimal nightRatio = ratio(BigDecimal.valueOf(totals.nightCount()),
      BigDecimal.valueOf(totals.totalCount()));
    BigDecimal descCompleteness = ratio(BigDecimal.valueOf(totals.totalCount() - totals.blankDescCount()),
      BigDecimal.valueOf(totals.totalCount()));
    Double maxFrequencyJump = maxFrequencyJump(monthly, completeKeys);
    LocalDate lastCompleteMonthStart = YearMonth.from(end).minusMonths(1).atDay(1);
    LocalDate lastCompleteMonthEnd = YearMonth.from(end).minusMonths(1).atEndOfMonth();
    long newCounterparties = cps.stream().filter(row -> row.firstDate() != null
      && !row.firstDate().isBefore(lastCompleteMonthStart)
      && !row.firstDate().isAfter(lastCompleteMonthEnd)).count();
    long churnCounterparties = cps.stream().filter(row -> row.lastDate() != null
      && row.lastDate().isBefore(YearMonth.from(end).minusMonths(3).atDay(1))).count();
    long highFrequencySmall = cps.stream().filter(row -> row.expenseCount() >= 10
      && nz(row.expenseAmount()).compareTo(
        BigDecimal.valueOf(Math.max(row.expenseCount(), 1)).multiply(BigDecimal.valueOf(1000))) < 0).count();

    // ---------- 负债 ----------
    Set<String> platforms = new LinkedHashSet<>();
    Map<String, BigDecimal> borrowByMonth = new TreeMap<>();
    Map<String, BigDecimal> repayByMonth = new TreeMap<>();
    Map<String, LocalDate> platformFirst = new LinkedHashMap<>();
    Map<String, Set<String>> platformsByMonth = new TreeMap<>();
    for (LendingRow row : lending) {
      if (row.platformName() != null && !row.platformName().isBlank()) {
        platforms.add(row.platformName());
        platformFirst.merge(row.platformName(), row.firstDate(), (a, b) ->
          a == null ? b : (b == null ? a : (a.isBefore(b) ? a : b)));
        if (row.month() != null) {
          platformsByMonth.computeIfAbsent(row.month(), k -> new LinkedHashSet<>()).add(row.platformName());
        }
      }
      String month = row.month() == null ? "" : row.month();
      if ("入".equals(row.direction())) {
        borrowByMonth.merge(month, nz(row.amount()), BigDecimal::add);
      } else if ("出".equals(row.direction())) {
        repayByMonth.merge(month, nz(row.amount()), BigDecimal::add);
      }
    }
    BigDecimal borrowTotal = sum(borrowByMonth.values());
    BigDecimal repayTotal = sum(repayByMonth.values());
    String endMonth = YearMonth.from(end).toString();
    long platforms3 = distinctPlatforms(platformsByMonth, YearMonth.from(end).minusMonths(2), YearMonth.from(end));
    long platforms6 = distinctPlatforms(platformsByMonth, YearMonth.from(end).minusMonths(5), YearMonth.from(end));
    long platforms12 = distinctPlatforms(platformsByMonth, YearMonth.from(end).minusMonths(11), YearMonth.from(end));
    long newPlatforms = platformFirst.values().stream()
      .filter(date -> date != null && !date.isBefore(start) && !date.isAfter(end)).count();
    BigDecimal visibleDebt = borrowTotal.subtract(repayTotal).max(BigDecimal.ZERO);
    BigDecimal monthlyRepay = div(repayTotal, completeMonths);
    BigDecimal cardMonthly = div(nz(cardRepay.amount()), completeMonths);
    BigDecimal installmentMonthly = div(nz(installment.amount()), completeMonths);
    BigDecimal mortgageMonthly = div(nz(mortgage.amount()), completeMonths);
    BigDecimal rigidMonthly = monthlyRepay.add(cardMonthly).add(installmentMonthly).add(mortgageMonthly);
    BigDecimal dti = ratio(rigidMonthly, avgIncome);
    BigDecimal repayIncomeRatio = ratio(monthlyRepay, avgIncome);

    // ---------- 关联 ----------
    BigDecimal relatedIncome = relatedFlows.stream().map(row -> nz(row.incomeAmount()))
      .reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal relatedExpense = relatedFlows.stream().map(row -> nz(row.expenseAmount()))
      .reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal relatedAmount = relatedIncome.add(relatedExpense);
    BigDecimal relatedRatio = ratio(relatedAmount, totalIncome.add(nz(totals.expenseAmount())));
    long relatedCorporateCount = relatedFlows.stream()
      .filter(row -> row.relationType() != null
        && List.of("LEGAL_PERSON", "SHAREHOLDER", "CONTROLLER", "RELATED_COMPANY")
        .contains(row.relationType()))
      .count();

    // ---------- 现金流 ----------
    BigDecimal operatingNetMonthly = div(businessIncome.subtract(businessExpense), completeMonths);
    BigDecimal controllable = operatingNetMonthly.subtract(rigidMonthly);
    BigDecimal coverage = rigidMonthly.compareTo(BigDecimal.ZERO) > 0
      ? div(controllable, rigidMonthly) : null;
    BigDecimal dscr = rigidMonthly.compareTo(BigDecimal.ZERO) > 0
      ? div(operatingNetMonthly, rigidMonthly) : null;
    BigDecimal creditSuggestion = controllable.max(BigDecimal.ZERO)
      .multiply(config.decimal("creditMultiplierMin"))
      .subtract(visibleDebt.add(credit == null ? BigDecimal.ZERO : nz(credit.cardUsed())));
    BigDecimal stressCoverage = rigidMonthly.compareTo(BigDecimal.ZERO) > 0
      ? div(operatingNetMonthly.multiply(new BigDecimal("0.8")), rigidMonthly) : null;
    BigDecimal avgExpense = div(nz(totals.expenseAmount()), completeMonths);
    BigDecimal depositRate = (balance.available() && avgExpense.compareTo(BigDecimal.ZERO) > 0)
      ? div(balance.average(), avgExpense) : null;
    long negativeMonths = completeKeys.stream().filter(key -> {
      MonthlyRow row = monthly.get(key);
      return row != null && nz(row.incomeAmount()).subtract(nz(row.expenseAmount()))
        .compareTo(BigDecimal.ZERO) < 0;
    }).count();
    long zeroBalanceMonths = balance.monthlyAverages().entrySet().stream()
      .filter(entry -> entry.getValue().compareTo(config.decimal("zeroBalanceThreshold")) < 0)
      .filter(entry -> completeKeys.contains(entry.getKey()))
      .count();
    long dormantJumps = dormantJumps(monthly, completeKeys, config.integer("dormantMonths"));
    long coverageGapDays = coverageGapDays(statements);

    // ---------- 数据质量 ----------
    long qualityTotal = totals.totalCount();
    BigDecimal missingRate = qualityTotal == 0 ? BigDecimal.ZERO
      : BigDecimal.valueOf(totals.blankCpCount() + totals.nullDateCount()
        + totals.nullBalanceCount() + totals.nullTimeCount())
      .divide(BigDecimal.valueOf(qualityTotal * 4L), 4, RoundingMode.HALF_UP);

    // ==================== 组装维度 ====================

    List<MetricGroup> groups = new ArrayList<>();

    // R 收入稳定性
    List<RiskMetricView> r = new ArrayList<>();
    r.add(metric("R01", "月均收入金额", "元", avgIncome, money(avgIncome), LEVEL_NORMAL,
      "完整自然月收入合计 ÷ 完整月数（" + completeMonths + " 个月）", (long) completeMonths, avgIncome, null));
    r.add(metric("R02", "月均收入笔数", "笔", avgIncomeCount, countText(avgIncomeCount), LEVEL_NORMAL,
      "完整自然月收入笔数合计 ÷ 完整月数", (long) completeMonths, null, null));
    r.add(metric("R03", "收入波动率", "比例", cv == null ? null : BigDecimal.valueOf(cv),
      cv == null ? "数据不足" : percent(cv), cv == null ? LEVEL_UNKNOWN
        : (cv < 0.3 ? LEVEL_NORMAL : cv < 0.6 ? LEVEL_WARN : LEVEL_DANGER),
      "月收入样本标准差 ÷ 月均收入；完整月数 < 3 不计算", null, null, null));
    r.add(metric("R04", "收入趋势", "比例", trend == null ? null : BigDecimal.valueOf(trend),
      trend == null ? "数据不足" : (trend > 0.05 ? "上升" : trend < -0.05 ? "下降" : "平稳")
        + "（" + percent(trend) + "）",
      trend == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "近 6 个月月收入线性回归斜率 ÷ 月均收入", null, null, null));
    r.add(metric("R05", "收入集中度", "比例", ratio(top1, totalIncome),
      percent(ratio(top1, totalIncome)) + "（TOP3 " + percent(ratio(top3, totalIncome))
        + "，HHI " + hhi.setScale(4, RoundingMode.HALF_UP) + "）",
      levelHigh(ratio(top1, totalIncome), config.decimal("top1Warn"), null),
      "TOP1 对手收入 ÷ 总收入；前三大对手合计 " + percent(ratio(top3, totalIncome)),
      null, top1, counterpartyItems(incomeCps, 5, null)));
    r.add(metric("R06", "工资代发占比", "比例", ratio(totals.wageAmount(), totalIncome),
      percent(ratio(totals.wageAmount(), totalIncome)) + "（" + wageMonths + " 个月）",
      LEVEL_NORMAL, "摘要分类为「工资」的入账 ÷ 总收入", wageMonths, totals.wageAmount(), null));
    r.add(metric("R07", "经营回款占比", "比例", ratio(businessIncome, totalIncome),
      percent(ratio(businessIncome, totalIncome)),
      LEVEL_NORMAL, "对手分类为客户/经营往来的收入 ÷ 总收入", null, businessIncome, null));
    r.add(metric("R08", "收入断档月数", "月", BigDecimal.valueOf(gapMonths),
      gapMonths + " 个月", gapMonths >= 2 ? LEVEL_WARN : LEVEL_NORMAL,
      "月度收入低于区间月均 × " + config.decimal("incomeGapRatio") + " 的完整月数", gapMonths, null, null));
    r.add(metric("R09", "收入留存率", "比例", retention,
      retention == null ? "数据不足" : percent(retention.doubleValue()),
      retention == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "(期末余额 − 期初余额 + 区间支出) ÷ 区间收入", null, null, null));
    r.add(metric("R10", "多账户收入覆盖", "比例", BigDecimal.ONE,
      "已纳入 " + statements.size() + " 个账户", LEVEL_NORMAL,
      "按已上传账户统计；主体名下账户清单需外部数据补齐", (long) statements.size(), null, null));
    r.add(metric("R11", "收入季节性", "比例", seasonal == null ? null : seasonal.maxIndex(),
      seasonal == null ? "数据不足（需 ≥ " + config.integer("seasonalMinMonths") + " 个月）"
        : percent(seasonal.maxIndex().doubleValue()) + "（旺月 " + seasonal.peakMonth() + "）",
      seasonal == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "各月历史均值 ÷ 全年月均，至少 24 个月样本", null, null, seasonal == null ? null : seasonal.items()));
    r.add(metric("R12", "大额入账占比", "比例", largeIncomeRatio, percent(largeIncomeRatio),
      levelHigh(largeIncomeRatio, new BigDecimal("0.5"), new BigDecimal("0.8")),
      "单笔 ≥ " + money(large) + " 的收入合计 ÷ 总收入", totals.largeIncomeCount(),
      totals.largeIncomeAmount(), null));
    groups.add(new MetricGroup("R", "收入稳定性", r));

    // B 经营真实性
    List<RiskMetricView> b = new ArrayList<>();
    b.add(metric("B01", "经营对手数量", "个", BigDecimal.valueOf(cpCount), cpCount + " 个",
      LEVEL_NORMAL, "剔除同名内部划转与空对手后的收支对手数", cpCount, null, null));
    b.add(metric("B02", "上下游集中度", "比例",
      top5CustomerRatio.max(top5SupplierRatio),
      "销售TOP5 " + percent(top5CustomerRatio) + " / 采购TOP5 " + percent(top5SupplierRatio),
      levelHigh(top5CustomerRatio.max(top5SupplierRatio), new BigDecimal("0.7"), null),
      "经营类收入/支出的前五大对手占比", null, null,
      concat(counterpartyItems(incomeCps, 5, "收入"), counterpartyItems(expenseCps, 5, "支出"))));
    b.add(metric("B04", "经营收支比", "比例", businessExpenseRatio, percent(businessExpenseRatio),
      businessIncome.compareTo(BigDecimal.ZERO) == 0 ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "经营类支出 ÷ 经营类收入；无经营收入时不可用", null, businessExpense, null));
    b.add(metric("B06", "整额交易占比", "比例", integralRatio, percent(integralRatio),
      levelHigh(integralRatio, new BigDecimal("0.3"), new BigDecimal("0.6")),
      "金额为 " + money(config.decimal("integralBase")) + " 整数倍且 ≥ "
        + money(config.decimal("integralMinAmount")) + " 的笔数 ÷ 总笔数",
      totals.integralCount(), totals.integralAmount(), null));
    b.add(metric("B07", "非营业时间交易占比", "比例", nightRatio, percent(nightRatio),
      levelHigh(nightRatio, new BigDecimal("0.2"), new BigDecimal("0.4")),
      config.integer("nightStart") + ":00—次日 " + config.integer("nightEnd") + ":00 交易笔数 ÷ 总笔数",
      totals.nightCount(), totals.nightAmount(), null));
    b.add(metric("B08", "快进快出", "笔", BigDecimal.valueOf(fast.count()),
      fast.count() + " 笔 / " + money(fast.amount())
        + (fast.count() > 0 ? "，平均停留 " + fast.avgDays().setScale(1, RoundingMode.HALF_UP) + " 天" : ""),
      fast.count() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "大额入账后 T+" + config.integer("fastOutDays") + " 内转出 ≥ 入账 × "
        + config.decimal("fastOutRatio"), fast.count(), fast.amount(), null));
    b.add(metric("B09", "资金留存率", "比例", inflowRetention,
      inflowRetention == null ? "数据不足" : percent(inflowRetention.doubleValue()),
      inflowRetention == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "区间日终余额增量 ÷ 区间入账金额", null, null, null));
    b.add(metric("B10", "交易频率突变", "倍",
      maxFrequencyJump == null ? null : BigDecimal.valueOf(maxFrequencyJump),
      maxFrequencyJump == null ? "数据不足" : maxFrequencyJump + " 倍",
      maxFrequencyJump == null ? LEVEL_UNKNOWN
        : (maxFrequencyJump > 3 ? LEVEL_DANGER : maxFrequencyJump > 2 ? LEVEL_WARN : LEVEL_NORMAL),
      "当月交易笔数 ÷ 前 3 个月平均笔数", null, null, null));
    b.add(metric("B11", "对手新增/流失", "个",
      BigDecimal.valueOf(newCounterparties), "新增 " + newCounterparties + " 个 / 近 3 月流失 "
        + churnCounterparties + " 个", LEVEL_NORMAL,
      "相对统计期末的最后一个完整月与近 3 个月口径", newCounterparties, null,
      counterpartyItems(cps.stream().filter(row -> row.firstDate() != null
        && !row.firstDate().isBefore(lastCompleteMonthStart)
        && !row.firstDate().isAfter(lastCompleteMonthEnd)).limit(5).toList(), 5, "新增")));
    b.add(metric("B12", "摘要完整率", "比例", descCompleteness, percent(descCompleteness),
      descCompleteness.compareTo(new BigDecimal("0.8")) < 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "摘要/用途/附言/备注至少一项非空的笔数 ÷ 总笔数", null, null, null));
    groups.add(new MetricGroup("B", "经营流水真实性", b));

    // D 负债与还款
    List<RiskMetricView> d = new ArrayList<>();
    d.add(metric("D01", "网贷平台数", "个", BigDecimal.valueOf(platforms.size()),
      platforms.size() + " 个", platforms.isEmpty() ? LEVEL_NORMAL : LEVEL_WARN,
      "统计区间内命中的不同网贷/资方平台数", (long) platforms.size(), null,
      platforms.stream().limit(10).map(name -> new MetricItem(name, null, null,
        (long) (platformFirst.get(name) == null ? 0 : 1), null,
        platformFirst.get(name) == null ? "" : "首次 " + platformFirst.get(name))).toList()));
    d.add(metric("D02", "月度借款/还款", "元", monthlyRepay,
      "月均还款 " + money(monthlyRepay) + "，借款合计 " + money(borrowTotal),
      monthlyRepay.compareTo(BigDecimal.ZERO) > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "按自然月统计网贷平台借款到账与还款扣款", null, repayTotal, lendingMonthlyItems(lending)));
    d.add(metric("D03", "还款收入比", "比例", repayIncomeRatio, percent(repayIncomeRatio),
      levelHigh(repayIncomeRatio, new BigDecimal("0.3"), new BigDecimal("0.5")),
      "月均网贷还款 ÷ 月均收入", null, monthlyRepay, null));
    d.add(metric("D04", "多头借贷平台数", "个", BigDecimal.valueOf(platforms12),
      "近 3 月 " + platforms3 + " / 6 月 " + platforms6 + " / 12 月 " + platforms12,
      platforms12 >= 5 ? LEVEL_DANGER : platforms12 >= 3 ? LEVEL_WARN : LEVEL_NORMAL,
      "近 3/6/12 个月出现过的去重平台数", platforms12, null, null));
    d.add(metric("D05", "新增借贷平台", "个", BigDecimal.valueOf(newPlatforms),
      newPlatforms + " 个", newPlatforms > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "首次出现时间落在统计区间内的平台数", newPlatforms, null, null));
    d.add(metric("D06", "存量负债估算", "元", visibleDebt, money(visibleDebt),
      LEVEL_NORMAL, "Σ借款到账 − Σ还款扣款；仅为流水可见负债下限", null, visibleDebt, null));
    d.add(metric("D07", "信用卡还款", "元", cardMonthly, "月均 " + money(cardMonthly),
      cardMonthly.compareTo(BigDecimal.ZERO) > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "摘要/对手命中信用卡还款关键词的支出", cardRepay.count(), cardRepay.amount(), null));
    d.add(metric("D08", "分期/消费金融扣款", "元", installmentMonthly,
      "月均 " + money(installmentMonthly),
      installmentMonthly.compareTo(BigDecimal.ZERO) > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "平台词库 + 分期、消费金融等关键词识别的扣款", installment.count(),
      installment.amount(), null));
    d.add(metric("D09", "民间资方往来", "元", nz(funder.amount()), money(nz(funder.amount())),
      funder.count() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "外部出资方标签对手的支出合计（负债方向）", funder.count(), funder.amount(),
      cps.stream().filter(row -> funderKeys.contains(row.nameKey())).limit(10)
        .map(row -> new MetricItem(row.displayName(), nz(row.incomeAmount()),
          nz(row.expenseAmount()), row.incomeCount() + row.expenseCount(), null, "外部出资方"))
        .toList()));
    d.add(metric("D13", "刚性月供合计", "元", rigidMonthly, money(rigidMonthly),
      rigidMonthly.compareTo(BigDecimal.ZERO) > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "网贷还款 + 信用卡还款 + 分期消金 + 房贷车贷 的月均合计", null, rigidMonthly, null));
    d.add(metric("D14", "DTI（债务收入比）", "比例", dti, percent(dti),
      dti == null ? LEVEL_UNKNOWN : levelHigh(dti, config.decimal("dtiWarn"), config.decimal("dtiDanger")),
      "月债务支出 ÷ 月收入", null, rigidMonthly, null));
    d.add(metric("D15", "以贷养贷次数", "次", BigDecimal.valueOf(refinance),
      refinance + " 次", refinance > 0 ? LEVEL_DANGER : LEVEL_NORMAL,
      "借款到账后 7 日内出现 ≥ 2 个平台还款的次数", refinance, null, null));
    groups.add(new MetricGroup("D", "负债与还款压力", d));

    // A 异常行为
    List<RiskMetricView> a = new ArrayList<>();
    a.add(metric("A01", "大额交易", "笔", BigDecimal.valueOf(totals.largeIncomeCount() + totals.largeExpenseCount()),
      (totals.largeIncomeCount() + totals.largeExpenseCount()) + " 笔 / 入 "
        + money(totals.largeIncomeAmount()) + " 出 " + money(totals.largeExpenseAmount()),
      LEVEL_NORMAL, "单笔 ≥ " + money(large) + " 的收支", null,
      nz(totals.largeIncomeAmount()).add(nz(totals.largeExpenseAmount())), null));
    a.add(metric("A02", "取现记录", "笔", BigDecimal.valueOf(cash.count()),
      cash.count() + " 笔 / " + money(cash.amount()),
      cash.count() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "支出方向命中取现关键词，排除现金存入、费用与钱包提现", cash.count(), cash.amount(), null));
    a.add(metric("A04", "整数金额交易", "笔", BigDecimal.valueOf(totals.integralCount()),
      totals.integralCount() + " 笔 / " + money(totals.integralAmount()),
      totals.integralCount() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "金额为 " + money(config.decimal("integralBase")) + " 整数倍且 ≥ "
        + money(config.decimal("integralMinAmount")), totals.integralCount(), totals.integralAmount(),
      null));
    a.add(metric("A05", "夜间交易", "笔", BigDecimal.valueOf(totals.nightCount()),
      totals.nightCount() + " 笔 / " + money(totals.nightAmount()),
      totals.nightCount() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "22:00—次日 06:00 的交易", totals.nightCount(), totals.nightAmount(), null));
    a.add(metric("A06", "快进快出", "笔", BigDecimal.valueOf(fast.count()),
      fast.count() + " 笔", fast.count() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "与 B08 共用算法，明细可在指标下钻查看", fast.count(), fast.amount(), null));
    a.add(metric("A07", "分散转入集中转出", "笔", BigDecimal.valueOf(poolingOut),
      poolingOut + " 笔", poolingOut > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      config.integer("poolingWindowDays") + " 日内 ≥ 3 个对手转入，随后向单一对手转出 ≥ "
        + config.decimal("poolingRatio"), poolingOut, null, null));
    a.add(metric("A08", "集中转入分散转出", "笔", BigDecimal.valueOf(poolingIn),
      poolingIn + " 笔", poolingIn > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "单一对手大额转入后 " + config.integer("poolingWindowDays") + " 日内向 ≥ 3 个对手分散转出",
      poolingIn, null, null));
    a.add(metric("A09", "高频小额", "个", BigDecimal.valueOf(highFrequencySmall),
      highFrequencySmall + " 个对手", highFrequencySmall > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "支出笔数 ≥ 10 且笔均 < 1000 元的对手数", highFrequencySmall, null,
      counterpartyItems(expenseCps.stream().filter(row -> row.expenseCount() >= 10).limit(5).toList(),
        5, "高频")));
    a.add(metric("A10", "赌诈/虚拟币关键词", "笔",
      BigDecimal.valueOf(keywords.stream().mapToLong(KeywordRow::count).sum()),
      keywords.stream().mapToLong(KeywordRow::count).sum() + " 笔 / "
        + money(sum(keywords.stream().map(row -> nz(row.amount())).toList())),
      keywords.isEmpty() ? LEVEL_NORMAL : LEVEL_DANGER,
      "命中风险词库（摘要/备注/对手名）", (long) keywords.size(), null,
      keywords.stream().limit(10).map(row -> new MetricItem(row.keyword(), null, null,
        row.count(), row.amount(), "风险关键词")).toList()));
    a.add(metric("A11", "休眠账户突增", "次", BigDecimal.valueOf(dormantJumps),
      dormantJumps + " 次", dormantJumps > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "连续 ≥ " + config.integer("dormantMonths") + " 个月无交易后单月笔数突增", dormantJumps, null, null));
    a.add(metric("A12", "异常手续费占比", "比例", ratio(totals.feeAmount(), totals.expenseAmount()),
      percent(ratio(totals.feeAmount(), totals.expenseAmount())),
      levelHigh(ratio(totals.feeAmount(), totals.expenseAmount()),
        config.decimal("feeRatioWarn"), new BigDecimal("0.15")),
      "手续费/服务费支出 ÷ 总支出", totals.feeCount(), totals.feeAmount(), null));
    a.add(metric("A14", "大额取现去向", "笔", BigDecimal.valueOf(cashFollow),
      cashFollow + " 笔", cashFollow > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "取现后 7 日内出现入账的笔数", cashFollow, null, null));
    a.add(metric("A15", "账户长期零余额", "月", BigDecimal.valueOf(zeroBalanceMonths),
      zeroBalanceMonths + " 个月", zeroBalanceMonths >= 3 ? LEVEL_WARN : LEVEL_NORMAL,
      "日终余额低于 " + money(config.decimal("zeroBalanceThreshold")) + " 的完整月数",
      zeroBalanceMonths, null, null));
    groups.add(new MetricGroup("A", "异常行为", a));

    // L 关联交易
    List<RiskMetricView> l = new ArrayList<>();
    l.add(metric("L01", "同名内部划转", "笔", BigDecimal.valueOf(totals.selfCount()),
      totals.selfCount() + " 笔", LEVEL_NORMAL,
      "对手名归一化 = 本户名的交易，已从收入/支出与对手指标中剔除", totals.selfCount(), null, null));
    l.add(metric("L02", "内部划转金额", "元", nz(totals.selfAmount()), money(nz(totals.selfAmount())),
      LEVEL_NORMAL, "同名内部划转金额合计", totals.selfCount(), totals.selfAmount(), null));
    l.add(metric("L03", "关联方数量", "个", BigDecimal.valueOf(relatedCount),
      relatedCount + " 个", relatedCount == 0 ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "按主体户名维护的法人/股东/实控人/亲属/关联公司", relatedCount, null, null));
    l.add(metric("L04", "关联方往来", "元", relatedAmount,
      money(relatedAmount) + "（占比 " + percent(relatedRatio) + "）",
      levelHigh(relatedRatio, config.decimal("relatedFlowRatioWarn"), null),
      "关联方收入 " + money(relatedIncome) + " / 支出 " + money(relatedExpense),
      (long) relatedFlows.size(), relatedAmount,
      relatedFlows.stream().limit(10).map(row -> new MetricItem(row.partyName(),
        row.incomeAmount(), row.expenseAmount(), row.txnCount(), null,
        relationLabel(row.relationType()))).toList()));
    l.add(metric("L09", "法人/股东账户往来", "个", BigDecimal.valueOf(relatedCorporateCount),
      relatedCorporateCount + " 个", relatedCorporateCount > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "与法人、股东、实控人、关联公司的往来汇总", relatedCorporateCount, null, null));
    l.add(metric("L11", "资金回流", "笔", BigDecimal.valueOf(returnFlow),
      returnFlow + " 笔", returnFlow > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "大额支出后 7 日内同一对手近额回流", returnFlow, null, null));
    groups.add(new MetricGroup("L", "关联交易与内部划转", l));

    // C 现金流与额度
    List<RiskMetricView> c = new ArrayList<>();
    c.add(metric("C01", "期初/期末余额", "元", balance.end(),
      balance.available() ? money(balance.start()) + " → " + money(balance.end()) : "数据不足",
      balance.available() ? LEVEL_NORMAL : LEVEL_UNKNOWN,
      "区间首日与末日的日终余额合计", null, balance.end(), null));
    c.add(metric("C02", "日均余额", "元", balance.average(),
      balance.available() ? money(balance.average()) : "数据不足",
      balance.available() ? LEVEL_NORMAL : LEVEL_UNKNOWN,
      "Σ(日末余额 × 持续天数) ÷ 统计天数", null, balance.average(), null));
    c.add(metric("C03", "最高余额", "元", balance.max(), balance.available()
      ? money(balance.max()) + (balance.maxDate() == null ? "" : "（" + balance.maxDate() + "）")
      : "数据不足", balance.available() ? LEVEL_NORMAL : LEVEL_UNKNOWN,
      "区间内单日最高余额", null, balance.max(), null));
    c.add(metric("C04", "结息识别", "笔", BigDecimal.valueOf(totals.interestCount()),
      totals.interestCount() + " 笔 / " + money(totals.interestAmount()), LEVEL_NORMAL,
      "摘要命中利息/结息的入账", totals.interestCount(), totals.interestAmount(), null));
    c.add(metric("C05", "月均净现金流", "元",
      div(nz(totals.incomeAmount()).subtract(nz(totals.expenseAmount())), completeMonths),
      money(div(nz(totals.incomeAmount()).subtract(nz(totals.expenseAmount())), completeMonths)),
      LEVEL_NORMAL, "月收入 − 月支出 的完整月均值", (long) completeMonths, null,
      monthlyNetItems(monthly, completeKeys)));
    c.add(metric("C06", "可支配现金流", "元", controllable, money(controllable),
      controllable.compareTo(BigDecimal.ZERO) < 0 ? LEVEL_DANGER : LEVEL_NORMAL,
      "经营收入 − 经营支出 − 刚性还款 的月均值", null, controllable, null));
    c.add(metric("C07", "现金流覆盖倍数", "倍", coverage,
      coverage == null ? "数据不足" : coverage.setScale(2, RoundingMode.HALF_UP) + " 倍",
      coverage == null ? LEVEL_UNKNOWN
        : (coverage.compareTo(BigDecimal.ONE) < 0 ? LEVEL_DANGER
        : coverage.compareTo(new BigDecimal("1.5")) < 0 ? LEVEL_WARN : LEVEL_NORMAL),
      "月均可支配现金流 ÷ 月均刚性还款", null, coverage, null));
    c.add(metric("C08", "DSCR", "倍", dscr,
      dscr == null ? "数据不足" : dscr.setScale(2, RoundingMode.HALF_UP) + " 倍",
      dscr == null ? LEVEL_UNKNOWN : (dscr.compareTo(BigDecimal.ONE) < 0 ? LEVEL_DANGER
        : dscr.compareTo(new BigDecimal("1.2")) < 0 ? LEVEL_WARN : LEVEL_NORMAL),
      "经营净现金流 ÷ 刚性月供", null, dscr, null));
    c.add(metric("C09", "授信额度测算", "元", creditSuggestion, money(creditSuggestion),
      LEVEL_NORMAL, "月均可支配现金流 × " + config.decimal("creditMultiplierMin") + " − 存量负债",
      null, creditSuggestion, null));
    c.add(metric("C10", "压力测试（收入-20%）", "倍", stressCoverage,
      stressCoverage == null ? "数据不足" : stressCoverage.setScale(2, RoundingMode.HALF_UP) + " 倍",
      stressCoverage == null ? LEVEL_UNKNOWN
        : (stressCoverage.compareTo(BigDecimal.ONE) < 0 ? LEVEL_DANGER : LEVEL_NORMAL),
      "经营现金流下降 20% 后的覆盖倍数", null, stressCoverage, null));
    c.add(metric("C12", "余额勾稽校验", "笔", BigDecimal.valueOf(balanceBreaks),
      balanceBreaks + " 笔差异", balanceBreaks > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "逐笔余额不满足「上一笔余额 + 本笔金额 = 本笔余额」的笔数", balanceBreaks, null, null));
    c.add(metric("C13", "资金沉淀率", "比例", depositRate,
      depositRate == null ? "数据不足" : percent(depositRate.doubleValue()),
      depositRate == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      "日均余额 ÷ 月均支出", null, null, null));
    c.add(metric("C14", "现金流缺口月数", "月", BigDecimal.valueOf(negativeMonths),
      negativeMonths + " 个月", negativeMonths >= 3 ? LEVEL_WARN : LEVEL_NORMAL,
      "月度净现金流为负的完整月数", negativeMonths, null, null));
    groups.add(new MetricGroup("C", "现金流覆盖与偿债能力", c));

    // Q 数据质量
    List<RiskMetricView> q = new ArrayList<>();
    q.add(metric("Q02", "账期缺口", "天", BigDecimal.valueOf(coverageGapDays),
      coverageGapDays + " 天", coverageGapDays > 30 ? LEVEL_DANGER
        : coverageGapDays > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "同一户名相邻流水单账期之间的空档天数合计", coverageGapDays, null, null));
    q.add(metric("Q03", "余额连续性", "笔", BigDecimal.valueOf(balanceBreaks),
      balanceBreaks + " 笔异常", balanceBreaks > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "逐笔余额勾稽的异常笔数", balanceBreaks, null, null));
    q.add(metric("Q04", "字段缺失率", "比例", missingRate, percent(missingRate),
      missingRate.compareTo(new BigDecimal("0.3")) > 0 ? LEVEL_DANGER
        : missingRate.compareTo(new BigDecimal("0.1")) > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "对手名/日期/余额/时间缺失笔数 ÷ (总笔数 × 4)", null, null,
      List.of(new MetricItem("对手名为空", null, null, totals.blankCpCount(), null, ""),
        new MetricItem("交易日期为空", null, null, totals.nullDateCount(), null, ""),
        new MetricItem("余额为空", null, null, totals.nullBalanceCount(), null, ""),
        new MetricItem("交易时间为空", null, null, totals.nullTimeCount(), null, ""))));
    q.add(metric("Q10", "报告导出", "次", BigDecimal.valueOf(reportRepository.count()),
      reportRepository.count() + " 次", LEVEL_NORMAL,
      "报告导出记录保存在 risk_report，数据版本可追溯", reportRepository.count(), null, null));
    q.add(metric("Q11", "两端一致", "比例", BigDecimal.ONE, "Web 与小程序同源", LEVEL_NORMAL,
      "两端调用同一 /bank-statements/metrics 接口", null, null, null));
    groups.add(new MetricGroup("Q", "数据质量与工程能力", q));

    // X 征信
    List<RiskMetricView> x = new ArrayList<>();
    x.add(metric("X01", "综合信息", "份", BigDecimal.valueOf(creditReports),
      creditReports + " 份", creditReports > 0 ? LEVEL_NORMAL : LEVEL_UNKNOWN,
      "按姓名关联的综合信息数", creditReports, null, null));
    boolean corpCredit = credit != null && "CORP".equals(credit.reportType());
    x.add(metric("X02", "负债汇总", "元",
      credit == null ? null : nz(credit.cardUsed()).add(nz(credit.loanBalance())).add(nz(credit.guaranteeBalance())),
      credit == null ? "数据不足"
        : corpCredit
        ? "贷款 " + money(nz(credit.loanBalance())) + " / 担保 " + money(nz(credit.guaranteeBalance()))
        + " / 关注类 " + money(nz(credit.attentionBalance())) + " / 不良类 " + money(nz(credit.badBalance()))
        : "信用卡已用 " + money(nz(credit.cardUsed())) + " / 贷款 "
        + money(nz(credit.loanBalance())) + " / 担保 " + money(nz(credit.guaranteeBalance())),
      credit == null ? LEVEL_UNKNOWN : LEVEL_NORMAL,
      corpCredit ? "取最新一份企业综合信息概要" : "取最新一份综合信息概要",
      null, credit == null ? null : nz(credit.loanBalance()), null));
    x.add(metric("X03", "逾期/五级分类", "个",
      credit == null ? null : BigDecimal.valueOf(credit.overdueCount()),
      credit == null ? "数据不足" : credit.overdueCount() + " 个账户逾期或关注/不良",
      credit == null ? LEVEL_UNKNOWN : credit.overdueCount() > 0 ? LEVEL_DANGER : LEVEL_NORMAL,
      "贷款与信用卡状态含逾期/呆账/关注/次级/可疑/损失的账户数",
      credit == null ? null : credit.overdueCount(), null, null));
    x.add(metric("X04", "查询记录次数", "次",
      credit == null ? null : BigDecimal.valueOf(credit.query6m()),
      credit == null ? "数据不足" : "近 1 月 " + credit.query1m() + " / 3 月 "
        + credit.query3m() + " / 6 月 " + credit.query6m(),
      credit == null ? LEVEL_UNKNOWN : credit.query3m() >= 6 ? LEVEL_WARN : LEVEL_NORMAL,
      "机构查询记录按查询日期统计", credit == null ? null : credit.query6m(), null, null));
    x.add(metric("X05", "对外担保", "笔",
      credit == null ? null : BigDecimal.valueOf(credit.guaranteeCount()),
      credit == null ? "数据不足" : credit.guaranteeCount() + " 笔 / " + money(nz(credit.guaranteeBalance())),
      credit == null ? LEVEL_UNKNOWN : credit.guaranteeCount() > 0 ? LEVEL_WARN : LEVEL_NORMAL,
      "担保条目汇总", credit == null ? null : credit.guaranteeCount(),
      credit == null ? null : credit.guaranteeBalance(), null));
    groups.add(new MetricGroup("X", "综合信息与外部数据", x));

    List<MetricGroup> dimensioned = groups.stream()
      .map(group -> new MetricGroup(group.code(), group.name(), group.metrics().stream()
        .map(metric -> new RiskMetricView(metric.code(), metric.name(), group.code(), group.name(),
          metric.unit(), metric.value(), metric.valueText(), metric.level(), metric.note(),
          metric.count(), metric.amount(), metric.items()))
        .toList()))
      .toList();

    RiskMetricsResponse response = new RiskMetricsResponse(holder, holderNorm, start, end,
      completeMonths, periodNote(start, end, completeMonths), cacheService.dataVersion(),
      LocalDateTime.now(), dimensioned, warnings);

    upsertSnapshots(dataOrgId, holder, holderNorm, start, end, dimensioned);
    return response;
  }

  // ==================== 快照 ====================

  private void upsertSnapshots(Long orgId, String holder, String holderNorm, LocalDate start,
                               LocalDate end, List<MetricGroup> groups) {
    if (orgId == null) {
      return;
    }
    long version = cacheService.dataVersion();
    LocalDateTime now = LocalDateTime.now();
    List<Object[]> batch = new ArrayList<>();
    for (MetricGroup group : groups) {
      for (RiskMetricView metric : group.metrics()) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", metric.name());
        json.put("unit", metric.unit());
        json.put("valueText", metric.valueText());
        json.put("level", metric.level());
        json.put("note", metric.note());
        json.put("items", metric.items());
        batch.add(new Object[]{orgId, holderNorm, holder, start, end, metric.code(),
          metric.value(), JsonUtils.stringify(json), version, now});
      }
    }
    // 同一数据版本下指标集合未变化时跳过批量 upsert，减少缓存失效后重复写的开销
    Integer existing = jdbcTemplate.queryForObject(
      "select count(*) from risk_metric_snapshot where org_id = ? and holder_norm = ? "
        + "and period_start = ? and period_end = ? and data_version = ?",
      Integer.class, orgId, holderNorm, start, end, version);
    if (existing != null && existing == batch.size()) {
      return;
    }
    jdbcTemplate.batchUpdate(
      "insert into risk_metric_snapshot (org_id, holder_norm, holder_name, period_start, period_end, "
        + "metric_code, metric_value, metric_json, data_version, created_at) "
        + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
        + "on duplicate key update metric_value = values(metric_value), "
        + "metric_json = values(metric_json), data_version = values(data_version), "
        + "created_at = values(created_at)", batch);
  }

  // ==================== 并行聚合结果 ====================

  private record CoreSlice(Totals totals, List<MonthlyRow> monthlyRows,
                           List<PeriodStatementRow> statements, List<DayBalanceRow> dayBalances,
                           long balanceBreaks) {
  }

  private record PartySlice(CounterpartyPage counterparties, Set<String> funderKeys,
                            List<RelatedFlowRow> relatedFlows, long relatedCount, DebtRow funder,
                            List<LendingRow> lending, long refinance, DebtRow cash, long cashFollow,
                            long returnFlow) {
  }

  private record PatternSlice(List<DebtRow> debts, FastSummary fast, PoolingCounts pooling) {
  }

  private record CreditSlice(CreditSummary credit, long reportCount) {
  }

  // ==================== 辅助计算 ====================

  private static RiskMetricView metric(String code, String name, String unit, BigDecimal value,
                                       String valueText, String level, String note, Long count,
                                       BigDecimal amount, List<MetricItem> items) {
    return new RiskMetricView(code, name, null, null, unit, value, valueText, level, note, count,
      amount, items == null ? List.of() : items);
  }

  private static List<MetricItem> counterpartyItems(List<CounterpartyRow> rows, int limit,
                                                    String extra) {
    List<MetricItem> items = new ArrayList<>();
    for (CounterpartyRow row : rows.stream().limit(limit).toList()) {
      items.add(new MetricItem(row.displayName(), row.incomeAmount(), row.expenseAmount(),
        row.incomeCount() + row.expenseCount(), null,
        extra == null ? RiskCounterpartyCategoryService.CATEGORY_LABELS
          .getOrDefault(row.category() == null ? RiskCounterpartyCategoryService.OTHER : row.category(),
            "未分类")
          : extra + " / " + RiskCounterpartyCategoryService.CATEGORY_LABELS
          .getOrDefault(row.category() == null ? RiskCounterpartyCategoryService.OTHER : row.category(),
            "未分类")));
    }
    return items;
  }

  private static List<MetricItem> concat(List<MetricItem> first, List<MetricItem> second) {
    List<MetricItem> result = new ArrayList<>(first);
    result.addAll(second);
    return result;
  }

  private static List<MetricItem> lendingMonthlyItems(List<LendingRow> rows) {
    Map<String, BigDecimal> borrow = new TreeMap<>();
    Map<String, BigDecimal> repay = new TreeMap<>();
    Map<String, Set<String>> platforms = new TreeMap<>();
    for (LendingRow row : rows) {
      if (row.month() == null) {
        continue;
      }
      if ("入".equals(row.direction())) {
        borrow.merge(row.month(), nz(row.amount()), BigDecimal::add);
      } else if ("出".equals(row.direction())) {
        repay.merge(row.month(), nz(row.amount()), BigDecimal::add);
      }
      platforms.computeIfAbsent(row.month(), k -> new LinkedHashSet<>()).add(row.platformName());
    }
    List<MetricItem> items = new ArrayList<>();
    for (String month : platforms.keySet()) {
      items.add(new MetricItem(month, nz(borrow.get(month)), nz(repay.get(month)),
        (long) platforms.get(month).size(), null, "平台 " + platforms.get(month).size() + " 个"));
    }
    return items;
  }

  private static List<MetricItem> monthlyNetItems(Map<String, MonthlyRow> monthly,
                                                  List<String> keys) {
    List<MetricItem> items = new ArrayList<>();
    for (String key : keys) {
      MonthlyRow row = monthly.get(key);
      BigDecimal income = row == null ? BigDecimal.ZERO : nz(row.incomeAmount());
      BigDecimal expense = row == null ? BigDecimal.ZERO : nz(row.expenseAmount());
      items.add(new MetricItem(key, income, expense, row == null ? 0L : row.txnCount(),
        income.subtract(expense), "净 " + money(income.subtract(expense))));
    }
    return items;
  }

  private static String relationLabel(String relationType) {
    if (relationType == null) {
      return "关联方";
    }
    return switch (relationType) {
      case "LEGAL_PERSON" -> "法人";
      case "SHAREHOLDER" -> "股东";
      case "CONTROLLER" -> "实控人";
      case "RELATIVE" -> "亲属";
      case "RELATED_COMPANY" -> "关联公司";
      default -> "其他关联方";
    };
  }

  private static Period resolvePeriod(LocalDate startDate, LocalDate endDate) {
    LocalDate end = endDate != null ? endDate : LocalDate.now().withDayOfMonth(1).minusDays(1);
    LocalDate start = startDate != null ? startDate : end.minusMonths(11).withDayOfMonth(1);
    if (start.isAfter(end)) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "开始日期不能晚于结束日期");
    }
    int complete = 0;
    YearMonth cursor = YearMonth.from(start);
    YearMonth last = YearMonth.from(end);
    while (!cursor.isAfter(last)) {
      if (!cursor.atDay(1).isBefore(start) && !cursor.atEndOfMonth().isAfter(end)) {
        complete++;
      }
      cursor = cursor.plusMonths(1);
    }
    return new Period(start, end, complete);
  }

  private static List<String> completeMonthKeys(LocalDate start, LocalDate end) {
    List<String> keys = new ArrayList<>();
    YearMonth cursor = YearMonth.from(start);
    YearMonth last = YearMonth.from(end);
    while (!cursor.isAfter(last)) {
      if (!cursor.atDay(1).isBefore(start) && !cursor.atEndOfMonth().isAfter(end)) {
        keys.add(cursor.toString());
      }
      cursor = cursor.plusMonths(1);
    }
    return keys;
  }

  private static Map<String, MonthlyRow> fillMonths(LocalDate start, LocalDate end,
                                                    List<MonthlyRow> rows) {
    Map<String, MonthlyRow> result = new LinkedHashMap<>();
    YearMonth cursor = YearMonth.from(start);
    YearMonth last = YearMonth.from(end);
    while (!cursor.isAfter(last)) {
      result.put(cursor.toString(), new MonthlyRow(cursor.toString(), 0, 0, BigDecimal.ZERO,
        0, BigDecimal.ZERO, BigDecimal.ZERO, 0));
      cursor = cursor.plusMonths(1);
    }
    for (MonthlyRow row : rows) {
      if (row.month() != null) {
        result.put(row.month(), row);
      }
    }
    return result;
  }

  private static boolean periodComplete(LocalDate start, LocalDate end) {
    return start.getDayOfMonth() == 1 && end.equals(YearMonth.from(end).atEndOfMonth());
  }

  private static String periodNote(LocalDate start, LocalDate end, int completeMonths) {
    return "统计区间 " + start + " ~ " + end + "，其中完整自然月 " + completeMonths
      + " 个；收入/支出按方向统计，剔除方向为「其他」与同名内部划转。";
  }

  private BalanceSummary buildBalances(List<DayBalanceRow> rows, LocalDate start, LocalDate end) {
    Map<Long, TreeMap<LocalDate, BigDecimal>> perStatement = new LinkedHashMap<>();
    for (DayBalanceRow row : rows) {
      if (row.date() == null || row.balance() == null) {
        continue;
      }
      perStatement.computeIfAbsent(row.statementId(), k -> new TreeMap<>()).put(row.date(), row.balance());
    }
    if (perStatement.isEmpty()) {
      return BalanceSummary.EMPTY;
    }
    List<List<Map.Entry<LocalDate, BigDecimal>>> series = new ArrayList<>();
    for (TreeMap<LocalDate, BigDecimal> map : perStatement.values()) {
      series.add(new ArrayList<>(map.entrySet()));
    }
    int[] cursor = new int[series.size()];
    BigDecimal[] latest = new BigDecimal[series.size()];
    TreeMap<LocalDate, BigDecimal> daily = new TreeMap<>();
    for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
      BigDecimal total = BigDecimal.ZERO;
      boolean any = false;
      for (int i = 0; i < series.size(); i++) {
        List<Map.Entry<LocalDate, BigDecimal>> list = series.get(i);
        while (cursor[i] < list.size() && !list.get(cursor[i]).getKey().isAfter(date)) {
          latest[i] = list.get(cursor[i]).getValue();
          cursor[i]++;
        }
        if (latest[i] != null) {
          total = total.add(latest[i]);
          any = true;
        }
      }
      if (any) {
        daily.put(date, total);
      }
    }
    if (daily.isEmpty()) {
      return BalanceSummary.EMPTY;
    }
    BigDecimal startBalance = daily.firstEntry().getValue();
    BigDecimal endBalance = daily.lastEntry().getValue();
    Map.Entry<LocalDate, BigDecimal> maxEntry = daily.entrySet().stream()
      .max(Map.Entry.comparingByValue()).orElse(null);
    BigDecimal sum = daily.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal average = sum.divide(BigDecimal.valueOf(daily.size()), 2, RoundingMode.HALF_UP);
    Map<String, BigDecimal> monthlyAverage = new TreeMap<>();
    Map<String, List<BigDecimal>> byMonth = new TreeMap<>();
    daily.forEach((date, value) -> byMonth.computeIfAbsent(YearMonth.from(date).toString(),
      k -> new ArrayList<>()).add(value));
    byMonth.forEach((month, values) -> monthlyAverage.put(month,
      values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
        .divide(BigDecimal.valueOf(values.size()), 2, RoundingMode.HALF_UP)));
    return new BalanceSummary(true, startBalance, endBalance,
      maxEntry == null ? BigDecimal.ZERO : maxEntry.getValue(),
      maxEntry == null ? null : maxEntry.getKey(), average, monthlyAverage);
  }

  private static Double coefficientOfVariation(List<BigDecimal> values) {
    BigDecimal mean = sum(values).divide(BigDecimal.valueOf(values.size()), 6, RoundingMode.HALF_UP);
    if (mean.compareTo(BigDecimal.ZERO) <= 0) {
      return null;
    }
    double sumSquares = 0;
    for (BigDecimal value : values) {
      double diff = value.subtract(mean).doubleValue();
      sumSquares += diff * diff;
    }
    double stddev = Math.sqrt(sumSquares / Math.max(values.size() - 1, 1));
    return stddev / mean.doubleValue();
  }

  private static Double trendRatio(List<BigDecimal> values, int window, BigDecimal avgIncome) {
    if (avgIncome.compareTo(BigDecimal.ZERO) <= 0) {
      return null;
    }
    List<BigDecimal> sample = values.subList(Math.max(values.size() - window, 0), values.size());
    int n = sample.size();
    if (n < 3) {
      return null;
    }
    double sumX = 0;
    double sumY = 0;
    double sumXY = 0;
    double sumXX = 0;
    for (int i = 0; i < n; i++) {
      double x = i;
      double y = sample.get(i).doubleValue();
      sumX += x;
      sumY += y;
      sumXY += x * y;
      sumXX += x * x;
    }
    double denominator = n * sumXX - sumX * sumX;
    if (Math.abs(denominator) < 1e-9) {
      return null;
    }
    double slope = (n * sumXY - sumX * sumY) / denominator;
    return slope / avgIncome.doubleValue();
  }

  private static Double maxFrequencyJump(Map<String, MonthlyRow> monthly, List<String> keys) {
    Double max = null;
    for (int i = 3; i < keys.size(); i++) {
      MonthlyRow current = monthly.get(keys.get(i));
      if (current == null) {
        continue;
      }
      double previous = 0;
      for (int j = i - 3; j < i; j++) {
        MonthlyRow row = monthly.get(keys.get(j));
        previous += row == null ? 0 : row.txnCount();
      }
      previous = previous / 3.0;
      if (previous <= 0) {
        continue;
      }
      double jump = current.txnCount() / previous;
      if (max == null || jump > max) {
        max = jump;
      }
    }
    return max == null ? null : Math.round(max * 100) / 100.0;
  }

  private static long dormantJumps(Map<String, MonthlyRow> monthly, List<String> keys, int dormantMonths) {
    long jumps = 0;
    int zeroRun = 0;
    for (String key : keys) {
      MonthlyRow row = monthly.get(key);
      long txn = row == null ? 0 : row.txnCount();
      if (txn == 0) {
        zeroRun++;
        continue;
      }
      if (zeroRun >= dormantMonths && txn >= 3) {
        jumps++;
      }
      zeroRun = 0;
    }
    return jumps;
  }

  private static long coverageGapDays(List<PeriodStatementRow> statements) {
    List<PeriodStatementRow> sorted = statements.stream()
      .filter(row -> row.startDate() != null && row.endDate() != null)
      .sorted(Comparator.comparing(PeriodStatementRow::startDate))
      .toList();
    long gaps = 0;
    for (int i = 1; i < sorted.size(); i++) {
      LocalDate previousEnd = sorted.get(i - 1).endDate();
      LocalDate currentStart = sorted.get(i).startDate();
      if (currentStart.isAfter(previousEnd.plusDays(1))) {
        gaps += ChronoUnit.DAYS.between(previousEnd, currentStart) - 1;
      }
    }
    return gaps;
  }

  private static long distinctPlatforms(Map<String, Set<String>> platformsByMonth, YearMonth from,
                                        YearMonth to) {
    Set<String> result = new LinkedHashSet<>();
    for (Map.Entry<String, Set<String>> entry : platformsByMonth.entrySet()) {
      YearMonth month = YearMonth.parse(entry.getKey());
      if (!month.isBefore(from) && !month.isAfter(to)) {
        result.addAll(entry.getValue());
      }
    }
    return result.size();
  }

  private static Seasonal seasonalIndex(Map<String, MonthlyRow> monthly, List<String> keys) {
    Map<Integer, List<BigDecimal>> byMonthOfYear = new TreeMap<>();
    for (String key : keys) {
      MonthlyRow row = monthly.get(key);
      byMonthOfYear.computeIfAbsent(YearMonth.parse(key).getMonthValue(), k -> new ArrayList<>())
        .add(row == null ? BigDecimal.ZERO : nz(row.incomeAmount()));
    }
    BigDecimal allSum = BigDecimal.ZERO;
    int allCount = 0;
    Map<Integer, BigDecimal> averages = new TreeMap<>();
    for (Map.Entry<Integer, List<BigDecimal>> entry : byMonthOfYear.entrySet()) {
      BigDecimal monthSum = sum(entry.getValue());
      averages.put(entry.getKey(), monthSum.divide(BigDecimal.valueOf(entry.getValue().size()), 2,
        RoundingMode.HALF_UP));
      allSum = allSum.add(monthSum);
      allCount += entry.getValue().size();
    }
    if (allCount == 0) {
      return null;
    }
    BigDecimal overall = allSum.divide(BigDecimal.valueOf(allCount), 2, RoundingMode.HALF_UP);
    if (overall.compareTo(BigDecimal.ZERO) <= 0) {
      return null;
    }
    BigDecimal maxIndex = BigDecimal.ZERO;
    Integer peak = null;
    List<MetricItem> items = new ArrayList<>();
    for (Map.Entry<Integer, BigDecimal> entry : averages.entrySet()) {
      BigDecimal index = entry.getValue().divide(overall, 4, RoundingMode.HALF_UP);
      if (index.compareTo(maxIndex) > 0) {
        maxIndex = index;
        peak = entry.getKey();
      }
      items.add(new MetricItem(entry.getKey() + " 月", entry.getValue(), null, null, index,
        "指数 " + index.setScale(2, RoundingMode.HALF_UP)));
    }
    return new Seasonal(maxIndex, peak == null ? "" : peak + " 月", items);
  }

  private static BigDecimal ratio(BigDecimal numerator, BigDecimal denominator) {
    if (numerator == null || denominator == null) {
      return null;
    }
    if (denominator.compareTo(BigDecimal.ZERO) == 0) {
      return BigDecimal.ZERO;
    }
    return numerator.divide(denominator, 4, RoundingMode.HALF_UP);
  }

  private static BigDecimal div(BigDecimal value, int divisor) {
    if (value == null || divisor <= 0) {
      return BigDecimal.ZERO;
    }
    return value.divide(BigDecimal.valueOf(divisor), 2, RoundingMode.HALF_UP);
  }

  private static BigDecimal div(BigDecimal value, BigDecimal divisor) {
    if (value == null || divisor == null || divisor.compareTo(BigDecimal.ZERO) == 0) {
      return BigDecimal.ZERO;
    }
    return value.divide(divisor, 4, RoundingMode.HALF_UP);
  }

  private static BigDecimal sum(java.util.Collection<BigDecimal> values) {
    BigDecimal result = BigDecimal.ZERO;
    for (BigDecimal value : values) {
      result = result.add(value == null ? BigDecimal.ZERO : value);
    }
    return result;
  }

  private static BigDecimal nz(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  private static String levelHigh(BigDecimal value, BigDecimal warn, BigDecimal danger) {
    if (value == null) {
      return LEVEL_UNKNOWN;
    }
    if (danger != null && value.compareTo(danger) >= 0) {
      return LEVEL_DANGER;
    }
    if (value.compareTo(warn) >= 0) {
      return LEVEL_WARN;
    }
    return LEVEL_NORMAL;
  }

  private static String percent(BigDecimal value) {
    if (value == null) {
      return "--";
    }
    return value.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
  }

  private static String percent(double value) {
    return BigDecimal.valueOf(value * 100).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
  }

  private static String countText(BigDecimal value) {
    if (value == null) {
      return "--";
    }
    return value.setScale(1, RoundingMode.HALF_UP).toPlainString() + " 笔";
  }

  /**
   * 金额展示：≥ 1 亿用「亿」，≥ 1 万用「万」（两位小数），否则千分位原值。
   */
  public static String money(BigDecimal value) {
    if (value == null) {
      return "--";
    }
    BigDecimal abs = value.abs();
    if (abs.compareTo(new BigDecimal("100000000")) >= 0) {
      return value.divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP)
        .toPlainString() + "亿";
    }
    if (abs.compareTo(new BigDecimal("10000")) >= 0) {
      return value.divide(new BigDecimal("10000"), 2, RoundingMode.HALF_UP)
        .toPlainString() + "万";
    }
    return String.format(Locale.ROOT, "%,.2f", value);
  }

  private record Period(LocalDate start, LocalDate end, int completeMonths) {
  }

  private record Seasonal(BigDecimal maxIndex, String peakMonth, List<MetricItem> items) {
  }

  private record BalanceSummary(boolean available, BigDecimal start, BigDecimal end, BigDecimal max,
                                LocalDate maxDate, BigDecimal average,
                                Map<String, BigDecimal> monthlyAverages) {
    static final BalanceSummary EMPTY = new BalanceSummary(false, null, null, null, null, null,
      Map.of());
  }
}
