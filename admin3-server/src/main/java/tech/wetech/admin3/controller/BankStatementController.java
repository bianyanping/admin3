package tech.wetech.admin3.controller;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.persistence.criteria.Predicate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tech.wetech.admin3.common.BusinessException;
import tech.wetech.admin3.common.CommonResultStatus;
import tech.wetech.admin3.common.Constants;
import tech.wetech.admin3.common.SessionItemHolder;
import tech.wetech.admin3.common.authz.RequiresPermissions;
import tech.wetech.admin3.lending.repository.LendingTransactionMatchRepository;
import tech.wetech.admin3.ocrApi.model.BankStatement;
import tech.wetech.admin3.ocrApi.model.BankStatementShare;
import tech.wetech.admin3.ocrApi.model.BankStatementTransaction;
import tech.wetech.admin3.ocrApi.repository.BankStatementRepository;
import tech.wetech.admin3.ocrApi.repository.BankStatementShareRepository;
import tech.wetech.admin3.ocrApi.repository.BankStatementTransactionRepository;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.BalanceStats;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.BalanceTxn;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.CashItemRow;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.CounterpartyAggRow;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.InterestRow;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.MonthlyRow;
import tech.wetech.admin3.ocrApi.repository.TxnAggregationRepository.StatementRow;
import tech.wetech.admin3.ocrApi.service.AnalysisCacheService;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService;
import tech.wetech.admin3.ocrApi.service.BankStatementScopeService;
import tech.wetech.admin3.ocrApi.service.TransactionDerivedFieldService;
import tech.wetech.admin3.ocrApi.service.TransactionRuleConstants;
import tech.wetech.admin3.risk.model.RiskTag;
import tech.wetech.admin3.risk.service.RiskAlertService;
import tech.wetech.admin3.risk.service.RiskDatabaseService;
import tech.wetech.admin3.sys.model.StorageFile;
import tech.wetech.admin3.sys.model.User;
import tech.wetech.admin3.sys.repository.UserRepository;
import tech.wetech.admin3.sys.service.StorageService;
import tech.wetech.admin3.sys.service.dto.UserinfoDTO;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 银行流水查询与下载接口。
 *
 * <p>数据隔离：用户只能看到自己组织子树范围内的流水单，或被分享给自己的流水单。
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/bank-statements")
public class BankStatementController {

  private final BankStatementRepository bankStatementRepository;
  private final BankStatementTransactionRepository transactionRepository;
  private final StorageService storageService;
  private final BankStatementScopeService scopeService;
  private final BankStatementShareRepository shareRepository;
  private final UserRepository userRepository;
  private final RiskDatabaseService riskDatabaseService;
  private final RiskAlertService riskAlertService;
  private final AnalysisScopeService analysisScopeService;
  private final TxnAggregationRepository aggregationRepository;
  private final TransactionDerivedFieldService derivedFieldService;
  private final AnalysisCacheService analysisCacheService;
  private final LendingTransactionMatchRepository lendingMatchRepository;

  public BankStatementController(BankStatementRepository bankStatementRepository,
                                 BankStatementTransactionRepository transactionRepository,
                                 StorageService storageService,
                                 BankStatementScopeService scopeService,
                                 BankStatementShareRepository shareRepository,
                                 UserRepository userRepository,
                                 RiskDatabaseService riskDatabaseService,
                                 RiskAlertService riskAlertService,
                                 AnalysisScopeService analysisScopeService,
                                 TxnAggregationRepository aggregationRepository,
                                 TransactionDerivedFieldService derivedFieldService,
                                 AnalysisCacheService analysisCacheService,
                                 LendingTransactionMatchRepository lendingMatchRepository) {
    this.bankStatementRepository = bankStatementRepository;
    this.transactionRepository = transactionRepository;
    this.storageService = storageService;
    this.scopeService = scopeService;
    this.shareRepository = shareRepository;
    this.userRepository = userRepository;
    this.riskDatabaseService = riskDatabaseService;
    this.riskAlertService = riskAlertService;
    this.analysisScopeService = analysisScopeService;
    this.aggregationRepository = aggregationRepository;
    this.derivedFieldService = derivedFieldService;
    this.analysisCacheService = analysisCacheService;
    this.lendingMatchRepository = lendingMatchRepository;
  }

  private Long currentUserId() {
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    return currentUser == null ? null : currentUser.userId();
  }

  private String currentUsername() {
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    return currentUser == null ? null : currentUser.username();
  }

  /**
   * 流水单分页列表。
   */
  @GetMapping
  @RequiresPermissions("bankStatement:view")
  public ResponseEntity<Page<BankStatement>> list(
    @RequestParam(value = "bankCode", required = false) String bankCode,
    @RequestParam(value = "accountHolder", required = false) String accountHolder,
    @RequestParam(value = "accountNo", required = false) String accountNo,
    @RequestParam(value = "keyword", required = false) String keyword,
    @RequestParam(value = "startDateFrom", required = false) LocalDate startDateFrom,
    @RequestParam(value = "startDateTo", required = false) LocalDate startDateTo,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "20") int size) {

    Specification<BankStatement> spec = (root, query, cb) -> {
      List<Predicate> predicates = new ArrayList<>();
      if (bankCode != null && !bankCode.isBlank()) {
        predicates.add(cb.equal(root.get("bankCode"), bankCode));
      }
      if (accountHolder != null && !accountHolder.isBlank()) {
        predicates.add(cb.like(root.get("accountHolder"), "%" + accountHolder + "%"));
      }
      if (accountNo != null && !accountNo.isBlank()) {
        predicates.add(cb.like(root.get("accountNo"), "%" + accountNo + "%"));
      }
      if (keyword != null && !keyword.isBlank()) {
        String like = "%" + keyword.trim() + "%";
        predicates.add(cb.or(
          cb.like(root.get("accountHolder"), like),
          cb.like(root.get("accountNo"), like)
        ));
      }
      if (startDateFrom != null) {
        predicates.add(cb.greaterThanOrEqualTo(root.get("startDate"), startDateFrom));
      }
      if (startDateTo != null) {
        predicates.add(cb.lessThanOrEqualTo(root.get("startDate"), startDateTo));
      }
      // ========== 数据隔离：orgId 在本人组织子树内 OR 被分享给本人 ==========
      Long userId = currentUserId();
      if (userId != null) {
        BankStatementScopeService.Visibility visibility = scopeService.visibilityOf(userId);
        if (visibility.nothing()) {
          predicates.add(cb.disjunction()); // 无任何可见范围
        } else {
          List<Predicate> visible = new ArrayList<>();
          if (!visibility.orgIds().isEmpty()) {
            // orgId 为 NULL 的历史数据视为根节点数据（ScopeService.ROOT_ORG_ID）
            visible.add(cb.coalesce(root.get("orgId"), BankStatementScopeService.ROOT_ORG_ID)
              .in(visibility.orgIds()));
          }
          if (!visibility.sharedIds().isEmpty()) {
            visible.add(root.get("id").in(visibility.sharedIds()));
          }
          predicates.add(cb.or(visible.toArray(new Predicate[0])));
        }
      }
      return cb.and(predicates.toArray(new Predicate[0]));
    };
    Pageable pageable = PageRequest.of(Math.max(page - 1, 0), size, Sort.by(Sort.Direction.DESC, "id"));
    Page<BankStatement> result = bankStatementRepository.findAll(spec, pageable);
    // 标注上传人：可见范围仍是「本人组织子树 + 被分享」，这里只做展示区分，不参与过滤
    String currentUsername = currentUsername();
    result.forEach(statement -> {
      statement.setUploaderName(statement.getCreateUser());
      statement.setIsMine(currentUsername != null && currentUsername.equals(statement.getCreateUser()));
    });
    return ResponseEntity.ok(result);
  }

  /**
   * 手动新增流水单。用于 OCR 未能识别户名/账号时，先建单再补录明细。
   */
  @PostMapping
  @RequiresPermissions("bankStatement:upload")
  public ResponseEntity<BankStatement> create(@RequestBody @Valid StatementRequest request) {
    BankStatement statement = new BankStatement();
    applyRequest(statement, request);
    statement.setTransactionCount(0);
    statement.setIncomeCount(0);
    statement.setExpenseCount(0);
    statement.setTotalIncome(BigDecimal.ZERO);
    statement.setTotalExpense(BigDecimal.ZERO);
    Long userId = currentUserId();
    if (userId != null) {
      userRepository.findOrgIdByUserId(userId).ifPresent(orgId -> {
        statement.setOrgId(orgId);
        userRepository.findOrgNameByUserId(userId).ifPresent(statement::setOrgName);
      });
    }
    return new ResponseEntity<>(bankStatementRepository.save(statement), HttpStatus.CREATED);
  }

  /**
   * 手动修改流水单基本信息（户名、账号、账期等）。
   */
  @PutMapping("/{id:[0-9]+}")
  @RequiresPermissions("bankStatement:upload")
  public ResponseEntity<BankStatement> update(@PathVariable Long id, @RequestBody @Valid StatementRequest request) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    applyRequest(statement, request);
    BankStatement saved = bankStatementRepository.save(statement);
    // 户名/账号变化会影响分析口径（户名筛选、自转判定），清分析缓存
    analysisCacheService.invalidate();
    return ResponseEntity.ok(saved);
  }

  /**
   * 删除流水单：关联的交易明细（JPA 级联）、分享记录、网贷命中记录一并清理。
   */
  @DeleteMapping("/{id:[0-9]+}")
  @RequiresPermissions("bankStatement:upload")
  @Transactional
  public ResponseEntity<Void> delete(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    shareRepository.deleteByStatementId(id);
    lendingMatchRepository.deleteByStatementId(id);
    bankStatementRepository.delete(statement);
    analysisCacheService.invalidate();
    return ResponseEntity.noContent().build();
  }

  private void applyRequest(BankStatement statement, StatementRequest request) {
    statement.setBankCode(request.bankCode());
    statement.setBankName(request.bankName());
    statement.setAccountHolder(request.accountHolder().trim());
    statement.setAccountNo(request.accountNo().trim());
    statement.setStartDate(request.startDate());
    statement.setEndDate(request.endDate());
    statement.setCurrency(request.currency());
    // 户名/账号变更后同步归一化列，分析接口的筛选与自转判定依赖这两列
    derivedFieldService.applyHeader(statement);
  }

  record StatementRequest(@NotBlank String bankCode, String bankName,
                          @NotBlank String accountHolder, @NotBlank String accountNo,
                          @NotNull LocalDate startDate, @NotNull LocalDate endDate,
                          String currency) {
  }

  /**
   * 首页看板统计：核心指标、每日收支趋势、流水构成、对手方 TOP10、大额流水。
   */
  @GetMapping("/dashboard")
  @RequiresPermissions("bankStatement:view")
  public ResponseEntity<DashboardStats> dashboard(
    @RequestParam(value = "days", defaultValue = "30") int days,
    @RequestParam(value = "accountHolder", required = false) String accountHolder) {

    int window = Math.min(Math.max(days, 1), 365);
    LocalDate to = LocalDate.now();
    LocalDate from = to.minusDays(window - 1L);
    String holderExact = accountHolder == null || accountHolder.isBlank() ? null : accountHolder;

    // 首页统计复用统一组织范围：本组织及下级，管理员全局可见；不叠加跨组织分享
    AnalysisScopeService.Scope scope = analysisScopeService.dashboardScope(currentUserId());
    String key = analysisCacheService.key("dashboard", currentUserId(), scope.hash(), window, holderExact);
    DashboardStats stats = analysisCacheService.get(key, DASHBOARD_CACHE_MILLIS,
      () -> buildDashboard(scope, from, to, holderExact));
    return ResponseEntity.ok(stats);
  }

  private DashboardStats buildDashboard(AnalysisScopeService.Scope scope, LocalDate from,
                                        LocalDate to, String holderExact) {
    List<String> holders = aggregationRepository.holders(scope);
    var data = aggregationRepository.dashboard(scope, from, to, holderExact, ANOMALY_THRESHOLD);

    // 每日趋势补齐区间内没有交易的日期，折线不断档
    Map<LocalDate, BigDecimal[]> daily = new HashMap<>();
    for (var row : data.daily()) {
      daily.put(row.date(), new BigDecimal[]{row.income(), row.expense()});
    }
    List<DailyPoint> dailyPoints = new ArrayList<>();
    for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
      BigDecimal[] v = daily.get(d);
      dailyPoints.add(new DailyPoint(d.toString(),
        v == null ? BigDecimal.ZERO : v[0],
        v == null ? BigDecimal.ZERO : v[1]));
    }

    // 构成占比：分母是区间内全部流水金额绝对值合计（含未进入 TOP6 的分类）
    BigDecimal sumAll = data.totals().totalAbs();
    List<CategoryStat> categories = data.categories().stream()
      .map(row -> new CategoryStat(row.name() == null ? "其他" : row.name(), row.amount(),
        sumAll.signum() == 0 ? 0d : row.amount().doubleValue() * 100d / sumAll.doubleValue()))
      .toList();

    // 对手方 TOP10
    List<CounterpartyStat> top = data.counterparties().stream()
      .map(row -> new CounterpartyStat(row.name(), row.amount()))
      .toList();

    // 最近大额流水（按日期倒序取 10 条）
    List<LargeItem> recentLarge = data.large().stream()
      .map(row -> new LargeItem(row.id(), row.statementId(), row.transDate(), row.amount(),
        row.counterpartyName(), row.summary()))
      .toList();

    return new DashboardStats(data.totals().totalCount(),
      data.totals().totalIncome(), data.totals().totalExpense(), data.totals().todayCount(),
      data.totals().anomalyCount(), ANOMALY_THRESHOLD,
      holders, dailyPoints, categories, top, recentLarge);
  }

  /**
   * 可选户名列表：按户名聚合可见流水单数量与账户数。
   */
  @GetMapping("/account-holders")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<List<AccountHolderOption>> accountHolders() {
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    List<AccountHolderOption> result = aggregationRepository.accountHolders(scope).stream()
      .map(row -> new AccountHolderOption(row.holder(), (int) row.statementCount(),
        (int) row.accountCount()))
      .toList();
    return ResponseEntity.ok(result);
  }

  /**
   * 按户名汇总：所有账户的总入账/总出款，以及逐月入账/出账。
   */
  @GetMapping("/analysis")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<HolderAnalysis> analysis(@RequestParam("accountHolder") String accountHolder) {
    String holder = accountHolder == null ? "" : accountHolder.trim();
    if (holder.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请选择户名");
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    if (scope.empty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "暂无可见的收支数据");
    }

    String key = analysisCacheService.key("analysis", currentUserId(), scope.hash(), holder);
    return ResponseEntity.ok(analysisCacheService.get(key, ANALYSIS_CACHE_MILLIS,
      () -> buildHolderAnalysis(scope, holder)));
  }

  private HolderAnalysis buildHolderAnalysis(AnalysisScopeService.Scope scope, String holder) {
    List<StatementRow> statements = aggregationRepository.statementsByHolder(scope, holder);
    if (statements.isEmpty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "未找到该户名的账单");
    }
    List<Long> ids = statements.stream().map(StatementRow::id).toList();

    var totals = aggregationRepository.holderTotals(scope, holder);
    List<MonthlyRow> monthlyRows = aggregationRepository.monthlyFlows(scope, holder);
    Map<Long, BalanceStats> balanceStats = aggregationRepository.balanceStats(ids);
    Map<Long, List<InterestRow>> interests = new HashMap<>();
    for (InterestRow row : aggregationRepository.interestRows(ids)) {
      interests.computeIfAbsent(row.statementId(), k -> new ArrayList<>()).add(row);
    }
    // 同账号上一份流水单期末余额：账期首尾相接时用于承接期初，避免账期起始到首笔交易的空档被丢弃
    Map<Long, CarryIn> carryIns = buildCarryIns(statements, balanceStats);

    // 月份补齐，避免中间断档
    List<MonthlyFlow> monthlyFlows = new ArrayList<>();
    if (!monthlyRows.isEmpty()) {
      TreeMap<YearMonth, MonthlyRow> byMonth = new TreeMap<>();
      for (MonthlyRow row : monthlyRows) {
        byMonth.put(YearMonth.parse(row.month()), row);
      }
      YearMonth cursor = byMonth.firstKey();
      YearMonth last = byMonth.lastKey();
      while (!cursor.isAfter(last)) {
        MonthlyRow row = byMonth.get(cursor);
        BigDecimal income = row == null ? BigDecimal.ZERO : row.income();
        BigDecimal expense = row == null ? BigDecimal.ZERO : row.expense();
        monthlyFlows.add(new MonthlyFlow(cursor.toString(), income, expense,
          income.subtract(expense), row == null ? 0L : row.count()));
        cursor = cursor.plusMonths(1);
      }
    }

    List<AccountSummary> accounts = statements.stream()
      .sorted(Comparator.comparing(StatementRow::startDate,
        Comparator.nullsLast(Comparator.naturalOrder())))
      .map(s -> new AccountSummary(s.id(), s.bankName(), s.bankCode(), s.accountNo(),
        s.startDate(), s.endDate(),
        s.transactionCount() == null ? 0 : s.transactionCount(),
        nz(s.totalIncome()), nz(s.totalExpense()),
        buildOverview(s, interests.getOrDefault(s.id(), List.of()),
          balanceStats.get(s.id()), carryIns.get(s.id()))))
      .toList();

    LocalDate startDate = statements.stream().map(StatementRow::startDate)
      .filter(java.util.Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
    LocalDate endDate = statements.stream().map(StatementRow::endDate)
      .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);

    return new HolderAnalysis(holder, statements.size(), accounts.size(),
      totals.totalCount() - totals.selfCount(), totals.incomeCount(), totals.expenseCount(),
      totals.totalIncome(), totals.totalExpense(),
      totals.totalIncome().subtract(totals.totalExpense()),
      totals.selfCount(), totals.selfAmount(),
      startDate, endDate, accounts, monthlyFlows);
  }

  /**
   * 往来对手分析：按对方户名归并（仅做基础清洗，不做近似合并），
   * 找出同时存在入账与出账的对手，并按往来总额降序返回。
   *
   * <p>对方户名为空的交易不参与统计，单独返回排除笔数。
   * 自有账户互转：对方户名与己方户名一致，或对方账号命中同一客户的其他可见账户。
   */
  @GetMapping("/counterparties")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<CounterpartyAnalysis> counterparties(
    @RequestParam(value = "accountHolder", required = false) String accountHolder,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "50") int size) {
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    if (scope.empty()) {
      return ResponseEntity.ok(emptyCounterparties());
    }
    String key = analysisCacheService.key("counterparties", currentUserId(), scope.hash(),
      accountHolder, page, size);
    return ResponseEntity.ok(analysisCacheService.get(key, ANALYSIS_CACHE_MILLIS,
      () -> buildCounterparties(scope, accountHolder, page, size)));
  }

  private CounterpartyAnalysis buildCounterparties(AnalysisScopeService.Scope scope,
                                                   String accountHolder, int page, int size) {
    // 跟随页面顶部的户名筛选；未选择时统计全部可见流水
    String holderFilter = accountHolder == null ? ""
      : TransactionRuleConstants.normalizeCounterpartyName(accountHolder);
    String holderNorm = holderFilter.isEmpty() ? null : holderFilter;
    List<StatementRow> statements = holderNorm == null
      ? aggregationRepository.statements(scope)
      : aggregationRepository.statementsByHolderNorm(scope, holderNorm);
    if (statements.isEmpty()) {
      return emptyCounterparties();
    }

    int effectiveSize = Math.min(Math.max(size, 1), 500);
    int offset = (Math.max(page, 1) - 1) * effectiveSize;
    var totals = aggregationRepository.counterpartyTotals(scope, scope.dataOrgId(), holderNorm);
    long dualCount = aggregationRepository.counterpartyRowCount(scope, scope.dataOrgId(), holderNorm);
    List<CounterpartyRow> rows = aggregationRepository.counterpartyRows(scope, scope.dataOrgId(),
        holderNorm, effectiveSize, offset).stream()
      .map(row -> new CounterpartyRow(row.nameKey(),
        TransactionRuleConstants.displayCounterpartyName(row.displayName()),
        (int) row.incomeCount(), row.incomeTotal(), (int) row.expenseCount(), row.expenseTotal(),
        row.incomeTotal().subtract(row.expenseTotal()),
        row.incomeTotal().add(row.expenseTotal()), row.lastDate(),
        (int) row.statementCount(), (int) row.holderCount(), row.txnCount(),
        row.selfCount(), row.selfAmount()))
      .toList();

    // 明细筛选用：客户与账户选项
    List<String> holderOptions = statements.stream()
      .map(StatementRow::accountHolder)
      .filter(h -> h != null && !h.isBlank())
      .distinct()
      .sorted()
      .toList();
    Map<String, CounterpartyAccountOption> accountOptions = new HashMap<>();
    for (StatementRow s : statements) {
      if (s.accountNo() == null || s.accountNo().isBlank()) {
        continue;
      }
      accountOptions.putIfAbsent(TransactionRuleConstants.digitsOnly(s.accountNo()),
        new CounterpartyAccountOption(s.accountNo(), s.bankName(), s.accountHolder()));
    }
    List<CounterpartyAccountOption> accountList = accountOptions.values().stream()
      .sorted(Comparator.comparing(CounterpartyAccountOption::accountHolder,
          Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(CounterpartyAccountOption::bankName,
          Comparator.nullsLast(Comparator.naturalOrder())))
      .toList();

    return new CounterpartyAnalysis((int) totals.groups(), (int) dualCount,
      totals.totalTxn(), totals.excludedBlank(),
      totals.totalIncome(), totals.totalExpense(), totals.selfCount(), totals.selfAmount(),
      holderOptions, accountList, rows, dualCount);
  }

  private static CounterpartyAnalysis emptyCounterparties() {
    return new CounterpartyAnalysis(0, 0, 0, 0,
      BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, List.of(), List.of(), List.of(), 0);
  }

  /**
   * 单个对手的逐笔明细，可按客户（户名）、账户、时间范围筛选。
   */
  @GetMapping("/counterparties/detail")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<CounterpartyDetail> counterpartyDetail(
    @RequestParam("name") String name,
    @RequestParam(value = "accountHolder", required = false) String accountHolder,
    @RequestParam(value = "accountNo", required = false) String accountNo,
    @RequestParam(value = "from", required = false) LocalDate from,
    @RequestParam(value = "to", required = false) LocalDate to,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "100") int size) {

    String key = TransactionRuleConstants.normalizeCounterpartyName(name);
    if (key.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请指定往来对象名称");
    }
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    if (scope.empty()) {
      return ResponseEntity.ok(new CounterpartyDetail(key, name, 0, BigDecimal.ZERO,
        0, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, List.of(), 0));
    }
    String cacheKey = analysisCacheService.key("counterparty-detail", currentUserId(), scope.hash(),
      name, accountHolder, accountNo, from, to, page, size);
    return ResponseEntity.ok(analysisCacheService.get(cacheKey, ANALYSIS_CACHE_MILLIS,
      () -> buildCounterpartyDetail(scope, name, accountHolder, accountNo, from, to, page, size)));
  }

  private CounterpartyDetail buildCounterpartyDetail(AnalysisScopeService.Scope scope, String name,
                                                     String accountHolder, String accountNo,
                                                     LocalDate from, LocalDate to, int page,
                                                     int size) {
    String key = TransactionRuleConstants.normalizeCounterpartyName(name);
    String holderFilter = accountHolder == null ? ""
      : TransactionRuleConstants.normalizeCounterpartyName(accountHolder);
    String holderNorm = holderFilter.isEmpty() ? null : holderFilter;
    String accountFilter = TransactionRuleConstants.digitsOnly(accountNo);
    String accountDigits = accountFilter.isEmpty() ? null : accountFilter;

    var totals = aggregationRepository.counterpartyDetailTotals(scope, key, holderNorm,
      accountDigits, from, to);
    int effectiveSize = Math.min(Math.max(size, 1), 1000);
    int offset = (Math.max(page, 1) - 1) * effectiveSize;
    List<CounterpartyTxn> items = aggregationRepository.counterpartyDetailPage(scope, key,
        holderNorm, accountDigits, from, to, effectiveSize, offset).stream()
      .map(row -> {
        BigDecimal amount = nz(row.amount());
        BigDecimal signed = "入".equals(row.direction()) ? amount : amount.negate();
        return new CounterpartyTxn(row.id(), row.statementId(), row.transDate(), row.direction(),
          signed, row.summary(), row.bankName(), row.accountNo(), row.accountHolder(),
          row.counterpartyAccount(), row.selfTransfer());
      })
      .toList();

    String displayName = TransactionRuleConstants.displayCounterpartyName(totals.displayName());
    return new CounterpartyDetail(key,
      displayName.isEmpty() ? name.trim() : displayName,
      (int) totals.incomeCount(), totals.incomeTotal(),
      (int) totals.expenseCount(), totals.expenseTotal(),
      totals.incomeTotal().subtract(totals.expenseTotal()), totals.selfCount(),
      totals.selfAmount(), items, totals.totalCount());
  }

  /**
   * 取现记录：从流水中识别取现类支出，统计笔数、金额并列出逐笔明细。
   *
   * <p>判定口径固化在 {@link TransactionRuleConstants}，写入时算好 cash_flag：
   * <ul>
   *   <li>方向必须为支出；入账的「提现」（如零钱提现到卡）不计入</li>
   *   <li>摘要 / 用途 / 附言 / 备注命中取现关键词（取现、现金支取、ATM取款、提现、取款等）</li>
   *   <li>含现金存入字样（存入/存款/存现/存钞）的记录不计入</li>
   *   <li>含手续费/服务费等费用字样的记录不计入，避免把取现手续费算成取现</li>
   *   <li>微信支付/支付宝等第三方钱包账单不计入：其「提现」是钱包余额转回银行卡，不是银行取现</li>
   * </ul>
   *
   * @param accountHolder 可选，按户名收窄；不传则统计全部可见流水
   */
  @GetMapping("/cash-withdrawals")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<CashWithdrawalAnalysis> cashWithdrawals(
    @RequestParam(value = "accountHolder", required = false) String accountHolder,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "20") int size) {
    String holder = accountHolder == null ? "" : accountHolder.trim();
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    if (scope.empty()) {
      return ResponseEntity.ok(emptyCashWithdrawal(holder));
    }
    String cacheKey = analysisCacheService.key("cash-withdrawals", currentUserId(), scope.hash(),
      holder, page, size);
    return ResponseEntity.ok(analysisCacheService.get(cacheKey, HEAVY_ANALYSIS_CACHE_MILLIS,
      () -> buildCashWithdrawals(scope, holder, page, size)));
  }

  private CashWithdrawalAnalysis buildCashWithdrawals(AnalysisScopeService.Scope scope,
                                                      String holder, int page, int size) {
    String holderKey = holder.isEmpty()
      ? null : TransactionRuleConstants.normalizeCounterpartyName(holder);

    var totals = aggregationRepository.cashTotals(scope, holderKey);
    int effectiveSize = Math.min(Math.max(size, 1), 500);
    int offset = (Math.max(page, 1) - 1) * effectiveSize;
    List<CashWithdrawalItem> items = aggregationRepository.cashItems(scope, holderKey,
        effectiveSize, offset).stream()
      .map(row -> new CashWithdrawalItem(row.id(), row.statementId(), row.transDate(), row.amount(),
        row.text(), splitKeywords(row.cashKeywords()), row.bankName(), row.accountNo(),
        row.accountHolder()))
      .toList();

    return new CashWithdrawalAnalysis(holder, totals.count(), totals.totalAmount(),
      totals.largestAmount(), totals.startDate(), totals.endDate(), totals.excludedWalletCount(),
      TransactionRuleConstants.CASH_WITHDRAW_KEYWORDS, items, totals.count());
  }

  private static List<String> splitKeywords(String cashKeywords) {
    if (cashKeywords == null || cashKeywords.isBlank()) {
      return List.of();
    }
    return List.of(cashKeywords.split(","));
  }

  /**
   * 交易对手高频支出：按对方户名聚合支出笔数与金额，筛选「笔数 &gt; minCount 且 金额 &gt; minAmount」的对手。
   *
   * <p>剔除口径与户名分析一致：对方户名为本流水户名，或对方账号属于同一客户的可见账户（同名内部划转）
   * 不计入支出统计；对方户名为空的记录单独计数。
   *
   * @param accountHolder 可选，按户名收窄；不传则统计全部可见流水
   * @param minCount      笔数阈值（不含），默认 3，即笔数 &gt; 3
   * @param minAmount     金额阈值（不含，元），默认 1000，即支出金额 &gt; 1000
   */
  @GetMapping("/frequent-expenses")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<FrequentExpenseAnalysis> frequentExpenses(
    @RequestParam(value = "accountHolder", required = false) String accountHolder,
    @RequestParam(value = "minCount", defaultValue = "3") int minCount,
    @RequestParam(value = "minAmount", defaultValue = "1000") BigDecimal minAmount,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "50") int size) {
    int effectiveMinCount = Math.max(minCount, 0);
    BigDecimal effectiveMinAmount = minAmount == null || minAmount.signum() < 0
      ? BigDecimal.ZERO : minAmount;
    String holder = accountHolder == null ? "" : accountHolder.trim();
    AnalysisScopeService.Scope scope = analysisScopeService.scope(currentUserId());
    if (scope.empty()) {
      return ResponseEntity.ok(emptyFrequentExpense(holder, effectiveMinCount, effectiveMinAmount));
    }
    String cacheKey = analysisCacheService.key("frequent-expenses", currentUserId(), scope.hash(),
      holder, effectiveMinCount, effectiveMinAmount, page, size);
    return ResponseEntity.ok(analysisCacheService.get(cacheKey, HEAVY_ANALYSIS_CACHE_MILLIS,
      () -> buildFrequentExpenses(scope, holder, effectiveMinCount, effectiveMinAmount, page, size)));
  }

  private FrequentExpenseAnalysis buildFrequentExpenses(AnalysisScopeService.Scope scope,
                                                        String holder, int minCount,
                                                        BigDecimal minAmount, int page, int size) {
    String holderKey = holder.isEmpty()
      ? null : TransactionRuleConstants.normalizeCounterpartyName(holder);

    var counters = aggregationRepository.frequentExpenseCounters(scope, holderKey);
    var matched = aggregationRepository.frequentExpenseMatched(scope, holderKey,
      minCount, minAmount);
    int effectiveSize = Math.min(Math.max(size, 1), 500);
    int offset = (Math.max(page, 1) - 1) * effectiveSize;
    List<FrequentExpenseRow> rows = aggregationRepository.frequentExpenseRows(scope, holderKey,
        minCount, minAmount, effectiveSize, offset).stream()
      .map(row -> new FrequentExpenseRow(row.nameKey(),
        TransactionRuleConstants.displayCounterpartyName(row.displayName()),
        (int) row.expenseCount(), row.expenseTotal(),
        row.expenseTotal().divide(BigDecimal.valueOf(row.expenseCount()), 2, RoundingMode.HALF_UP),
        row.lastDate(), (int) row.statementCount(), (int) row.holderCount()))
      .toList();

    return new FrequentExpenseAnalysis(holder, minCount, minAmount, (int) matched.count(),
      counters.groups(), counters.scannedExpense(), counters.excludedBlank(),
      counters.excludedSelf(), counters.excludedSelfAmount(), matched.total(), rows,
      matched.count());
  }

  private static CashWithdrawalAnalysis emptyCashWithdrawal(String holder) {
    return new CashWithdrawalAnalysis(holder, 0, BigDecimal.ZERO, BigDecimal.ZERO,
      null, null, 0, TransactionRuleConstants.CASH_WITHDRAW_KEYWORDS, List.of(), 0);
  }

  private static FrequentExpenseAnalysis emptyFrequentExpense(String holder, int minCount,
                                                              BigDecimal minAmount) {
    return new FrequentExpenseAnalysis(holder, minCount, minAmount, 0, 0, 0, 0, 0,
      BigDecimal.ZERO, BigDecimal.ZERO, List.of(), 0);
  }

  private static BigDecimal nz(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  /**
   * 计算同账号、账期首尾相接的流水单可承接的期初余额。
   *
   * <p>仅当上一份流水单的账期结束日 + 1 天 = 本份账期起始日，且有余额数据时才承接；
   * 上一份流水单末笔交易之后到账期结束的余额按最后余额延续处理。
   */
  private static Map<Long, CarryIn> buildCarryIns(List<StatementRow> statements,
                                                  Map<Long, BalanceStats> balanceStats) {
    Map<String, List<StatementRow>> byAccount = new HashMap<>();
    for (StatementRow s : statements) {
      String accountNo = s.accountNo() == null ? "" : s.accountNo().trim();
      if (accountNo.isEmpty() || s.startDate() == null || s.endDate() == null) {
        continue;
      }
      byAccount.computeIfAbsent(accountNo, k -> new ArrayList<>()).add(s);
    }
    Map<Long, CarryIn> result = new HashMap<>();
    for (List<StatementRow> group : byAccount.values()) {
      group.sort(Comparator.comparing(StatementRow::startDate));
      for (int i = 1; i < group.size(); i++) {
        StatementRow prev = group.get(i - 1);
        StatementRow cur = group.get(i);
        if (!prev.endDate().plusDays(1).equals(cur.startDate())) {
          continue;
        }
        BalanceStats stats = balanceStats.get(prev.id());
        if (stats == null || stats.last() == null || stats.last().balance() == null) {
          continue;
        }
        result.put(cur.id(), new CarryIn(stats.last().balance(), cur.startDate(), prev.endDate()));
      }
    }
    return result;
  }

  /**
   * 账户余额概览。
   *
   * <p>日均余额口径：
   * <ul>
   *   <li>统计区间优先从账期起始开始；同账号上一份流水单账期首尾相接时，期初余额承接其期末余额，
   *       空档天数按该余额计入</li>
   *   <li>无法承接时从「首笔有余额交易日期」开始；账期起始若更早，因期初余额未知，前置天数不计入分母</li>
   *   <li>结束日取账期结束日与末笔交易日的较晚者；末日之后无交易时，按最后日末余额延续</li>
   *   <li>日末余额 = 当天最后一笔有余额交易的余额；当天无交易则沿用前一日的日末余额</li>
   *   <li>日均余额 = Σ(每日日末余额) / 统计天数，保留 2 位小数</li>
   * </ul>
   */
  private static AccountBalanceOverview buildOverview(StatementRow statement,
                                                      List<InterestRow> source,
                                                      BalanceStats stats,
                                                      CarryIn carryIn) {
    // 结息：摘要/对方含结息或利息；入账计入结息收入，出账记为利息支出/扣息
    List<InterestItem> interests = new ArrayList<>();
    List<InterestItem> interestExpenses = new ArrayList<>();
    BigDecimal interestTotal = BigDecimal.ZERO;
    BigDecimal interestExpenseTotal = BigDecimal.ZERO;
    for (InterestRow row : source) {
      BigDecimal amount = nz(row.amount());
      String direction = row.direction() == null
        ? (amount.signum() >= 0 ? "入" : "出") : row.direction();
      if ("其他".equals(direction)) {
        continue;
      }
      String summary = row.summary() == null ? "" : row.summary();
      if ("入".equals(direction)) {
        // 保证金扣款入账等虽含“利息”字样，但不是利息收入
        if (summary.contains("保证金") || summary.contains("扣款")) {
          continue;
        }
        BigDecimal income = amount.abs();
        interestTotal = interestTotal.add(income);
        interests.add(new InterestItem(row.id(), row.transDate(), income, direction,
          row.counterpartyName(), row.summary()));
      } else {
        if (summary.contains("保证金")) {
          continue;
        }
        BigDecimal expense = amount.abs();
        interestExpenseTotal = interestExpenseTotal.add(expense);
        interestExpenses.add(new InterestItem(row.id(), row.transDate(), expense.negate(), direction,
          row.counterpartyName(), row.summary()));
      }
    }

    BalanceTxn first = stats == null ? null : stats.first();
    BalanceTxn last = stats == null ? null : stats.last();
    long withBalanceCount = stats == null ? 0 : stats.withBalanceCount();
    long totalCount = statement.transactionCount() == null ? 0 : statement.transactionCount();
    if (first == null || last == null) {
      return new AccountBalanceOverview(false,
        null, null, null, 0, null, null, null, null, null, null,
        null,
        "该账单无余额列，无法计算日均余额和最高余额；利息仍按摘要/对方识别",
        interests.size(), interestTotal, interests,
        interestExpenses.size(), interestExpenseTotal, interestExpenses);
    }

    LocalDate firstTxnDate = first.transDate();
    LocalDate statStart = firstTxnDate;
    // 无上期可承接时期初余额 = 首笔交易后余额 - 首笔金额；可承接时为上一份流水单期末余额
    BigDecimal openingBalance = first.balance().subtract(nz(first.amount()));
    if (carryIn != null) {
      statStart = carryIn.fromDate().isBefore(statStart) ? carryIn.fromDate() : statStart;
      openingBalance = carryIn.openingBalance();
    }
    LocalDate statEnd = statement.endDate() != null && statement.endDate().isAfter(last.transDate())
      ? statement.endDate() : last.transDate();
    long statDays = ChronoUnit.DAYS.between(statStart, statEnd) + 1;
    BigDecimal closingBalance = last.balance();

    BigDecimal sum = BigDecimal.ZERO;
    BigDecimal current = openingBalance;
    Map<LocalDate, BigDecimal> dayEndBalances = stats.dayEndBalances();
    for (LocalDate date = statStart; !date.isAfter(statEnd); date = date.plusDays(1)) {
      BigDecimal dayEnd = dayEndBalances.get(date);
      if (dayEnd != null) {
        current = dayEnd;
      }
      sum = sum.add(current);
    }
    BigDecimal avgDailyBalance = sum.divide(BigDecimal.valueOf(statDays), 2, RoundingMode.HALF_UP);

    // 最高余额：期初余额也是候选；与交易余额相等时优先展示交易（并列取较晚一笔）
    BigDecimal maxBalance = openingBalance;
    LocalDate maxDate = statStart;
    String maxSource = "OPENING";
    BalanceTxn maxTxn = null;
    BalanceTxn candidate = stats.max();
    if (candidate != null && candidate.balance() != null
      && candidate.balance().compareTo(maxBalance) >= 0) {
      maxBalance = candidate.balance();
      maxDate = candidate.transDate();
      maxSource = "TRANSACTION";
      maxTxn = candidate;
    }
    MaxBalanceTxn maxBalanceTxn = maxTxn == null ? null : new MaxBalanceTxn(maxTxn.id(),
      maxTxn.transDate(), maxTxn.amount(), maxTxn.direction(),
      maxTxn.counterpartyName(), maxTxn.summary(), maxTxn.remark());

    StringBuilder note = new StringBuilder();
    if (carryIn != null) {
      long gap = ChronoUnit.DAYS.between(statStart, firstTxnDate);
      note.append("期初余额承接上一份账单（").append(carryIn.prevEndDate()).append(" 期末 ")
        .append(carryIn.openingBalance().toPlainString()).append("）");
      if (gap > 0) {
        note.append("，账期起始至首笔交易日 ").append(gap).append(" 天按该余额计入");
      }
      note.append("；");
    } else if (statement.startDate() != null && statement.startDate().isBefore(statStart)) {
      long gap = ChronoUnit.DAYS.between(statement.startDate(), statStart);
      note.append("账期起始早于首笔有余额交易日，前置 ").append(gap).append(" 天因期初余额未知未计入；");
    }
    if (statement.endDate() != null && statement.endDate().isAfter(last.transDate())) {
      note.append("末笔交易后至账期结束按最后余额延续；");
    }
    if (withBalanceCount < totalCount) {
      note.append("有 ").append(totalCount - withBalanceCount)
        .append(" 笔交易缺少余额或日期，未参与日末余额计算；");
    }
    note.append(carryIn == null ? "期初余额 = 首笔交易后余额 - 首笔金额" : "期初余额取上一份账单期末余额");

    String rangeBasis = carryIn == null
      ? "首笔有余额交易日至账期结束（末日无交易按最后余额延续）"
      : "账期起始至账期结束（期初余额承接上一份账单，末日无交易按最后余额延续）";
    return new AccountBalanceOverview(true, rangeBasis,
      statStart, statEnd, statDays, openingBalance, closingBalance, avgDailyBalance,
      maxBalance, maxDate, maxSource, maxBalanceTxn, note.toString(),
      interests.size(), interestTotal, interests,
      interestExpenses.size(), interestExpenseTotal, interestExpenses);
  }

  /**
   * 大额/异常交易阈值
   */
  private static final BigDecimal ANOMALY_THRESHOLD = new BigDecimal("50000");

  /**
   * 分析结果缓存时间：看板更新最频繁取 30s，其余 60s；取现/关键词类查询更重，取 120s。
   */
  private static final long DASHBOARD_CACHE_MILLIS = 30_000L;
  private static final long ANALYSIS_CACHE_MILLIS = 60_000L;
  private static final long HEAVY_ANALYSIS_CACHE_MILLIS = 120_000L;

  public record DashboardStats(
    long totalCount,
    BigDecimal totalIncome,
    BigDecimal totalExpense,
    long todayCount,
    long anomalyCount,
    BigDecimal anomalyThreshold,
    List<String> holders,
    List<DailyPoint> daily,
    List<CategoryStat> categories,
    List<CounterpartyStat> topCounterparties,
    List<LargeItem> recentLarge) {
  }

  public record DailyPoint(String date, BigDecimal income, BigDecimal expense) {
  }

  public record CategoryStat(String name, BigDecimal amount, double percent) {
  }

  public record CounterpartyStat(String name, BigDecimal amount) {
  }

  public record LargeItem(Long id, Long statementId, LocalDate transDate, BigDecimal amount,
                          String counterpartyName, String summary) {
  }

  public record AccountHolderOption(String accountHolder, int statementCount, int accountCount) {
  }

  public record AccountSummary(Long id, String bankName, String bankCode, String accountNo,
                               LocalDate startDate, LocalDate endDate, int transactionCount,
                               BigDecimal totalIncome, BigDecimal totalExpense,
                               AccountBalanceOverview overview) {
  }

  /**
   * 账户余额概览：日均、最高、期初期末与结息。
   */
  public record AccountBalanceOverview(boolean balanceAvailable, String rangeBasis,
                                       LocalDate statStart, LocalDate statEnd, long statDays,
                                       BigDecimal openingBalance, BigDecimal closingBalance,
                                       BigDecimal avgDailyBalance,
                                       BigDecimal maxBalance, LocalDate maxBalanceDate,
                                       String maxBalanceSource, MaxBalanceTxn maxBalanceTxn,
                                       String note,
                                       long interestCount, BigDecimal interestTotal,
                                       List<InterestItem> interests,
                                       long interestExpenseCount, BigDecimal interestExpenseTotal,
                                       List<InterestItem> interestExpenses) {
  }

  /**
   * 跨期承接信息：上一份流水单期末余额与本期账期起始日。
   */
  private record CarryIn(BigDecimal openingBalance, LocalDate fromDate, LocalDate prevEndDate) {
  }

  public record MaxBalanceTxn(Long transactionId, LocalDate transDate, BigDecimal amount,
                              String direction, String counterpartyName, String summary,
                              String remark) {
  }

  public record InterestItem(Long transactionId, LocalDate transDate, BigDecimal amount,
                             String direction, String counterpartyName, String summary) {
  }

  public record MonthlyFlow(String month, BigDecimal income, BigDecimal expense,
                            BigDecimal net, long count) {
  }

  /**
   * 按户名汇总结果。
   *
   * @param transactionCount                剔除同名内部划转后的交易笔数
   * @param excludedSelfTransferCount       被剔除的同名内部划转笔数（对方户名=本流水户名）
   * @param excludedSelfTransferAmount      被剔除的同名内部划转金额（绝对值合计）
   */
  public record HolderAnalysis(String accountHolder, int statementCount, int accountCount,
                               long transactionCount, long incomeCount, long expenseCount,
                               BigDecimal totalIncome, BigDecimal totalExpense, BigDecimal netAmount,
                               long excludedSelfTransferCount,
                               BigDecimal excludedSelfTransferAmount,
                               LocalDate startDate, LocalDate endDate,
                               List<AccountSummary> accounts, List<MonthlyFlow> monthly) {
  }

  /**
   * 往来对手分析结果：总对手数、双向对手数、空户名排除笔数与明细行。
   *
   * @param items 当前页的双向对手（按分页参数取）
   * @param total 双向对手总数（用于分页）
   */
  public record CounterpartyAnalysis(int counterpartyCount, int dualCount, long transactionCount,
                                     long excludedBlankCount, BigDecimal totalIncome,
                                     BigDecimal totalExpense, long selfTransferCount,
                                     BigDecimal selfTransferAmount, List<String> holders,
                                     List<CounterpartyAccountOption> accounts,
                                     List<CounterpartyRow> items, long total) {
  }

  public record CounterpartyAccountOption(String accountNo, String bankName, String accountHolder) {
  }

  public record CounterpartyRow(String name, String displayName,
                                int incomeCount, BigDecimal incomeTotal,
                                int expenseCount, BigDecimal expenseTotal,
                                BigDecimal netAmount, BigDecimal totalFlow,
                                LocalDate lastDate, int accountCount, int holderCount,
                                long transactionCount, long selfTransferCount,
                                BigDecimal selfTransferAmount) {
  }

  /**
   * 单个对手的逐笔明细（可按客户、账户、时间范围筛选）。
   */
  public record CounterpartyDetail(String name, String displayName,
                                   int incomeCount, BigDecimal incomeTotal,
                                   int expenseCount, BigDecimal expenseTotal,
                                   BigDecimal netAmount, long selfTransferCount,
                                   BigDecimal selfTransferAmount, List<CounterpartyTxn> items,
                                   long total) {
  }

  public record CounterpartyTxn(Long id, Long statementId, LocalDate transDate, String direction,
                                BigDecimal amount, String summary, String bankName,
                                String accountNo, String accountHolder, String counterpartyAccount,
                                boolean selfTransfer) {
  }

  /**
   * 取现记录统计结果。
   *
   * @param count        取现笔数
   * @param totalAmount  取现总额
   * @param largestAmount 单笔最大取现额
   * @param excludedWalletCount 第三方钱包账单中「提现」被排除的笔数（非银行取现）
   * @param keywords     取现判定关键词（便于前端展示口径）
   * @param items        取现明细（按日期倒序，当前页）
   * @param total        取现总笔数（用于分页，等于 count）
   */
  public record CashWithdrawalAnalysis(String accountHolder, long count, BigDecimal totalAmount,
                                       BigDecimal largestAmount, LocalDate startDate,
                                       LocalDate endDate, long excludedWalletCount,
                                       List<String> keywords,
                                       List<CashWithdrawalItem> items, long total) {
  }

  public record CashWithdrawalItem(Long id, Long statementId, LocalDate transDate,
                                   BigDecimal amount, String summary,
                                   List<String> matchedKeywords, String bankName,
                                   String accountNo, String accountHolder) {
  }

  /**
   * 交易对手高频支出统计结果。
   *
   * @param minCount                    生效的笔数阈值（不含）
   * @param minAmount                   生效的金额阈值（不含）
   * @param counterpartyCount           命中阈值的对手数
   * @param scannedCounterpartyCount    参与聚合的对手数（未套阈值）
   * @param scannedExpenseCount         范围内的支出笔数（含被剔除的空户名/同名内部划转）
   * @param excludedBlankCount          对方户名为空、未参与聚合的笔数
   * @param excludedSelfTransferCount   同名内部划转剔除笔数
   * @param excludedSelfTransferAmount  同名内部划转剔除金额
   * @param matchedExpenseTotal         命中对手的支出金额合计
   * @param items                       对手明细，按支出金额降序（当前页）
   * @param total                       命中阈值的对手总数（用于分页）
   */
  public record FrequentExpenseAnalysis(String accountHolder, int minCount,
                                        BigDecimal minAmount, int counterpartyCount,
                                        long scannedCounterpartyCount, long scannedExpenseCount,
                                        long excludedBlankCount,
                                        long excludedSelfTransferCount,
                                        BigDecimal excludedSelfTransferAmount,
                                        BigDecimal matchedExpenseTotal,
                                        List<FrequentExpenseRow> items, long total) {
  }

  public record FrequentExpenseRow(String name, String displayName, int expenseCount,
                                   BigDecimal expenseTotal, BigDecimal avgAmount,
                                   LocalDate lastDate, int accountCount, int holderCount) {
  }

  /**
   * 交易对手风险警示：按当前页行或整份流水单/户名范围，比对资方库与黑名单。
   *
   * <p>scope=PAGE 时只比对 items 里的当前页行；STATEMENT/HOLDER/ALL 额外返回整段范围的汇总。
   * 一次请求完成批量比对，避免前端逐行查询。
   */
  @PostMapping("/risk-alerts")
  @RequiresPermissions("bankStatement:view")
  public ResponseEntity<RiskAlertService.AlertResult> riskAlerts(
    @RequestBody RiskAlertService.AlertRequest request) {
    return ResponseEntity.ok(riskAlertService.analyze(currentUserId(), request));
  }

  /**
   * 流水单详情。
   */
  @GetMapping("/{id:[0-9]+}")
  @RequiresPermissions("bankStatement:view")
  public ResponseEntity<BankStatement> detail(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    return ResponseEntity.ok(statement);
  }

  /**
   * 某流水单的交易明细分页。
   */
  @GetMapping("/{id:[0-9]+}/transactions")
  @RequiresPermissions("bankStatement:transaction:view")
  public ResponseEntity<Page<BankStatementTransaction>> transactions(
    @PathVariable Long id,
    @RequestParam(value = "direction", required = false) String direction,
    @RequestParam(value = "transDateFrom", required = false) LocalDate transDateFrom,
    @RequestParam(value = "transDateTo", required = false) LocalDate transDateTo,
    @RequestParam(value = "minAmount", required = false) BigDecimal minAmount,
    @RequestParam(value = "maxAmount", required = false) BigDecimal maxAmount,
    @RequestParam(value = "keyword", required = false) String keyword,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "size", defaultValue = "50") int size) {

    if (!bankStatementRepository.existsById(id)) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在");
    }
    scopeService.requireVisible(currentUserId(),
      bankStatementRepository.getReferenceById(id));

    Specification<BankStatementTransaction> spec = (root, query, cb) -> {
      List<Predicate> predicates = new ArrayList<>();
      predicates.add(cb.equal(root.get("statement").get("id"), id));
      if (direction != null && !direction.isBlank()) {
        predicates.add(cb.equal(root.get("direction"), direction));
      }
      if (transDateFrom != null) {
        predicates.add(cb.greaterThanOrEqualTo(root.get("transDate"), transDateFrom));
      }
      if (transDateTo != null) {
        predicates.add(cb.lessThanOrEqualTo(root.get("transDate"), transDateTo));
      }
      if (minAmount != null) {
        predicates.add(cb.greaterThanOrEqualTo(root.get("amount"), minAmount));
      }
      if (maxAmount != null) {
        predicates.add(cb.lessThanOrEqualTo(root.get("amount"), maxAmount));
      }
      if (keyword != null && !keyword.isBlank()) {
        String like = "%" + keyword + "%";
        predicates.add(cb.or(
          cb.like(root.get("counterpartyName"), like),
          cb.like(root.get("counterpartyAccount"), like),
          cb.like(root.get("summary"), like),
          cb.like(root.get("purpose"), like),
          cb.like(root.get("postscript"), like),
          cb.like(root.get("remark"), like)
        ));
      }
      return cb.and(predicates.toArray(new Predicate[0]));
    };
    // 收支明细按时间倒序：最新的交易排在最前，序号随之倒序
    Pageable pageable = PageRequest.of(Math.max(page - 1, 0), size,
      Sort.by(Sort.Direction.DESC, "transDate", "transTime", "seqNo", "id"));
    return ResponseEntity.ok(transactionRepository.findAll(spec, pageable));
  }

  /**
   * 导出某流水单的全部交易明细为 CSV。
   */
  @GetMapping(value = "/{id:[0-9]+}/transactions/export", produces = "text/csv;charset=UTF-8")
  @RequiresPermissions("bankStatement:transaction:export")
  public ResponseEntity<byte[]> exportTransactions(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);

    Specification<BankStatementTransaction> spec = (root, query, cb) ->
      cb.equal(root.get("statement").get("id"), id);
    // 与明细列表口径一致：按交易时间倒序导出
    List<BankStatementTransaction> list = transactionRepository.findAll(spec,
      Sort.by(Sort.Direction.DESC, "transDate", "transTime", "seqNo", "id"));

    StringBuilder sb = new StringBuilder();
    // UTF-8 BOM，避免 Excel 打开乱码
    sb.append('\uFEFF');
    sb.append("序号,交易日期,交易时间,金额,余额,收支方向,原始方向,对方账号,对方户名,对方户名标记,关注标记,渠道,摘要,用途,附言,备注\n");
    // 对手标签按名称批量取一次，导出不逐行查库
    java.util.Set<String> counterpartyNames = new java.util.LinkedHashSet<>();
    for (BankStatementTransaction t : list) {
      if (t.getCounterpartyName() != null && !t.getCounterpartyName().isBlank()) {
        counterpartyNames.add(t.getCounterpartyName());
      }
    }
    Map<String, List<RiskDatabaseService.TagView>> tagMap = counterpartyNames.isEmpty()
      ? Map.of()
      : riskDatabaseService.tagsByNames(RiskTag.SUBJECT_COUNTERPARTY, counterpartyNames, currentUserId());
    // 风险标记：资方/黑名单，一次构建索引后逐行比对
    Map<Long, String> riskLabels = riskAlertService.riskLabels(currentUserId(), list);
    for (BankStatementTransaction t : list) {
      String tagText = tagMap.getOrDefault(
          RiskDatabaseService.normalize(t.getCounterpartyName()), List.of())
        .stream().map(RiskDatabaseService.TagView::name)
        .collect(java.util.stream.Collectors.joining(";"));
      sb.append(csv(t.getSeqNo())).append(',')
        .append(csv(t.getTransDate())).append(',')
        .append(csv(t.getTransTime())).append(',')
        .append(csv(t.getAmount())).append(',')
        .append(csv(t.getBalance())).append(',')
        .append(csv(t.getDirection())).append(',')
        .append(csv(t.getRawDirection())).append(',')
        .append(csv(t.getCounterpartyAccount())).append(',')
        .append(csv(t.getCounterpartyName())).append(',')
        .append(csv(tagText)).append(',')
        .append(csv(riskLabels.get(t.getId()))).append(',')
        .append(csv(t.getChannel())).append(',')
        .append(csv(t.getSummary())).append(',')
        .append(csv(t.getPurpose())).append(',')
        .append(csv(t.getPostscript())).append(',')
        .append(csv(t.getRemark())).append('\n');
    }

    String fileName = URLEncoder.encode(
      statement.getBankName() + "_" + statement.getAccountNo() + "_收支明细.csv",
      StandardCharsets.UTF_8).replace("+", "%20");
    return ResponseEntity.ok()
      .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
      .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
      .body(sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  /**
   * 下载流水导入 Excel 模板（与 Excel 导入解析规则保持一致）。
   */
  @GetMapping("/import-template")
  public ResponseEntity<Resource> downloadImportTemplate() {
    ClassPathResource resource = new ClassPathResource("template/bank-statement-import-template.xlsx");
    if (!resource.exists()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "导入模板不存在");
    }
    String fileName = URLEncoder.encode("收支账单导入模板.xlsx", StandardCharsets.UTF_8)
      .replace("+", "%20");
    return ResponseEntity.ok()
      .contentType(MediaType.parseMediaType(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
      .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
      .body(resource);
  }

  /**
   * 下载流水单对应的原始 PDF 文件。
   */
  @GetMapping("/{id:[0-9]+}/source-file")
  @RequiresPermissions("bankStatement:download")
  public ResponseEntity<Resource> downloadSourceFile(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    String key = statement.getSourceFileKey();
    if (key == null || key.isBlank()) {
      throw new BusinessException(CommonResultStatus.FAIL, "该账单未保存原始文件");
    }
    StorageFile storageFile = storageService.getByKey(key);
    if (storageFile == null) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "原始文件不存在");
    }
    Resource resource = storageService.loadAsResource(key);
    if (resource == null) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "原始文件不存在");
    }
    MediaType mediaType = MediaType.parseMediaType(
      storageFile.getType() == null ? "application/pdf" : storageFile.getType());
    String fileName = URLEncoder.encode(
      statement.getSourceFileName() != null ? statement.getSourceFileName() : "statement.pdf",
      StandardCharsets.UTF_8).replace("+", "%20");
    return ResponseEntity.ok()
      .contentType(mediaType)
      .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
      .body(resource);
  }

  private String csv(Object value) {
    if (value == null) return "";
    String s = value.toString();
    if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
      s = "\"" + s.replace("\"", "\"\"") + "\"";
    }
    return s;
  }

  // ==================== 数据共享 ====================

  /**
   * 可选的分享目标用户列表（供分享弹窗下拉）。
   */
  @GetMapping("/share-users")
  @RequiresPermissions("bankStatement:share")
  public ResponseEntity<List<BankStatementScopeService.ShareUser>> shareUsers() {
    return ResponseEntity.ok(scopeService.listShareUsers());
  }

  /**
   * 某流水单当前已分享给哪些用户。
   */
  @GetMapping("/{id:[0-9]+}/shares")
  @RequiresPermissions("bankStatement:share")
  public ResponseEntity<List<BankStatementShare>> shares(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    return ResponseEntity.ok(shareRepository.findByStatementId(id));
  }

  /**
   * 把流水单分享给指定用户（幂等）。
   */
  public record ShareRequest(Long userId) {
  }

  @PostMapping("/{id:[0-9]+}/share")
  @RequiresPermissions("bankStatement:share")
  public ResponseEntity<?> shareToUser(@PathVariable Long id, @RequestBody ShareRequest request) {
    if (request.userId() == null) {
      throw new BusinessException(CommonResultStatus.FAIL, "请选择要分享给的用户");
    }
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);

    User grantee = userRepository.findById(request.userId())
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "用户不存在"));
    if (shareRepository.existsByStatementIdAndGranteeUserId(id, grantee.getId())) {
      return ResponseEntity.ok().build();
    }
    UserinfoDTO currentUser = (UserinfoDTO) SessionItemHolder.getItem(Constants.SESSION_CURRENT_USER);
    BankStatementShare share = new BankStatementShare();
    share.setStatementId(id);
    share.setGranteeUserId(grantee.getId());
    share.setGranteeName(grantee.getUsername());
    share.setGrantedByUserId(currentUser == null ? null : currentUser.userId());
    share.setGrantedByName(currentUser == null ? null : currentUser.username());
    share.setCreateTime(LocalDateTime.now());
    shareRepository.save(share);
    // 分享会改变被分享用户的可见范围，清分析缓存
    analysisCacheService.invalidate();
    return ResponseEntity.ok().build();
  }

  /**
   * 取消分享：删除某用户对该流水单的共享。
   */
  @DeleteMapping("/{id:[0-9]+}/share/{granteeUserId:[0-9]+}")
  @RequiresPermissions("bankStatement:share")
  public ResponseEntity<?> revokeShare(@PathVariable Long id, @PathVariable Long granteeUserId) {
    shareRepository.deleteByStatementIdAndGranteeUserId(id, granteeUserId);
    analysisCacheService.invalidate();
    return ResponseEntity.ok().build();
  }
}

