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
import tech.wetech.admin3.common.scope.OrgScopeService;
import tech.wetech.admin3.lending.repository.LendingTransactionMatchRepository;
import tech.wetech.admin3.ocrApi.model.BankStatement;
import tech.wetech.admin3.ocrApi.model.BankStatementShare;
import tech.wetech.admin3.ocrApi.model.BankStatementTransaction;
import tech.wetech.admin3.ocrApi.repository.BankStatementRepository;
import tech.wetech.admin3.ocrApi.repository.BankStatementShareRepository;
import tech.wetech.admin3.ocrApi.repository.BankStatementTransactionRepository;
import tech.wetech.admin3.ocrApi.service.BankStatementScopeService;
import tech.wetech.admin3.ocrApi.service.TransactionLiteQueryService;
import tech.wetech.admin3.ocrApi.service.TransactionLiteQueryService.TxnLite;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
  private final OrgScopeService orgScope;
  private final TransactionLiteQueryService transactionLiteQueryService;
  private final LendingTransactionMatchRepository lendingMatchRepository;

  public BankStatementController(BankStatementRepository bankStatementRepository,
                                 BankStatementTransactionRepository transactionRepository,
                                 StorageService storageService,
                                 BankStatementScopeService scopeService,
                                 BankStatementShareRepository shareRepository,
                                 UserRepository userRepository,
                                 RiskDatabaseService riskDatabaseService,
                                 RiskAlertService riskAlertService,
                                 OrgScopeService orgScope,
                                 TransactionLiteQueryService transactionLiteQueryService,
                                 LendingTransactionMatchRepository lendingMatchRepository) {
    this.bankStatementRepository = bankStatementRepository;
    this.transactionRepository = transactionRepository;
    this.storageService = storageService;
    this.scopeService = scopeService;
    this.shareRepository = shareRepository;
    this.userRepository = userRepository;
    this.riskDatabaseService = riskDatabaseService;
    this.riskAlertService = riskAlertService;
    this.orgScope = orgScope;
    this.transactionLiteQueryService = transactionLiteQueryService;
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
  @PutMapping("/{id}")
  @RequiresPermissions("bankStatement:upload")
  public ResponseEntity<BankStatement> update(@PathVariable Long id, @RequestBody @Valid StatementRequest request) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    applyRequest(statement, request);
    return ResponseEntity.ok(bankStatementRepository.save(statement));
  }

  /**
   * 删除流水单：关联的交易明细（JPA 级联）、分享记录、网贷命中记录一并清理。
   */
  @DeleteMapping("/{id}")
  @RequiresPermissions("bankStatement:upload")
  @Transactional
  public ResponseEntity<Void> delete(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);
    shareRepository.deleteByStatementId(id);
    lendingMatchRepository.deleteByStatementId(id);
    bankStatementRepository.delete(statement);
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

    // 首页统计复用统一组织范围：本组织及下级，管理员全局可见；不叠加跨组织分享
    List<BankStatement> scopedStatements = bankStatementRepository.findAll(orgScope.scoped("orgId"));
    List<Long> statementIds = scopedStatements.stream().map(BankStatement::getId).toList();
    List<String> holders = scopedStatements.stream()
      .map(BankStatement::getAccountHolder)
      .filter(holder -> holder != null && !holder.isBlank())
      .map(String::trim)
      .distinct()
      .sorted()
      .toList();
    List<TxnLite> txns = new ArrayList<>();
    if (!statementIds.isEmpty()) {
      List<Long> filteredIds = statementIds;
      if (accountHolder != null && !accountHolder.isBlank()) {
        filteredIds = scopedStatements.stream()
          .filter(s -> accountHolder.equals(s.getAccountHolder()))
          .map(BankStatement::getId)
          .toList();
      }
      txns = transactionLiteQueryService.findByStatementIdsAndDateRange(filteredIds, from, to);
    }

    BigDecimal totalIncome = BigDecimal.ZERO;
    BigDecimal totalExpense = BigDecimal.ZERO;
    long todayCount = 0;
    long anomalyCount = 0;
    Map<LocalDate, BigDecimal[]> daily = new TreeMap<>();
    Map<String, BigDecimal> byCategory = new HashMap<>();
    Map<String, BigDecimal> byCounterparty = new HashMap<>();
    List<TxnLite> large = new ArrayList<>();

    for (TxnLite t : txns) {
      BigDecimal amount = t.amount() == null ? BigDecimal.ZERO : t.amount();
      // 微信「其他」类（零钱充值/提现等）不计收支
      boolean internal = "其他".equals(t.direction());
      if (!internal) {
        if (amount.signum() >= 0) {
          totalIncome = totalIncome.add(amount);
        } else {
          totalExpense = totalExpense.add(amount.abs());
        }
      }
      if (to.equals(t.transDate())) {
        todayCount++;
      }
      if (amount.abs().compareTo(ANOMALY_THRESHOLD) >= 0) {
        anomalyCount++;
        large.add(t);
      }
      if (t.transDate() != null && !internal) {
        BigDecimal[] bucket = daily.computeIfAbsent(t.transDate(),
          k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
        if (amount.signum() >= 0) {
          bucket[0] = bucket[0].add(amount);
        } else {
          bucket[1] = bucket[1].add(amount.abs());
        }
      }
      byCategory.merge(classifySummary(t.summary()), amount.abs(), BigDecimal::add);
      if (t.counterpartyName() != null && !t.counterpartyName().isBlank()) {
        byCounterparty.merge(t.counterpartyName().trim(), amount.abs(), BigDecimal::add);
      }
    }

    // 每日趋势补齐区间内没有交易的日期，折线不断档
    List<DailyPoint> dailyPoints = new ArrayList<>();
    for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
      BigDecimal[] v = daily.get(d);
      dailyPoints.add(new DailyPoint(d.toString(),
        v == null ? BigDecimal.ZERO : v[0],
        v == null ? BigDecimal.ZERO : v[1]));
    }

    // 构成占比
    BigDecimal sumAll = byCategory.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    List<CategoryStat> categories = byCategory.entrySet().stream()
      .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
      .limit(6)
      .map(e -> new CategoryStat(e.getKey(), e.getValue(),
        sumAll.signum() == 0 ? 0d : e.getValue().doubleValue() * 100d / sumAll.doubleValue()))
      .toList();

    // 对手方 TOP10
    List<CounterpartyStat> top = byCounterparty.entrySet().stream()
      .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
      .limit(10)
      .map(e -> new CounterpartyStat(e.getKey(), e.getValue()))
      .toList();

    // 最近大额流水（按日期倒序取 10 条）
    List<LargeItem> recentLarge = large.stream()
      .sorted(Comparator.comparing(TxnLite::transDate,
        Comparator.nullsLast(Comparator.reverseOrder())))
      .limit(10)
      .map(t -> new LargeItem(t.id(), t.statementId(),
        t.transDate(), t.amount(), t.counterpartyName(), t.summary()))
      .toList();

    return ResponseEntity.ok(new DashboardStats(
      txns.size(), totalIncome, totalExpense, todayCount, anomalyCount, ANOMALY_THRESHOLD,
      holders, dailyPoints, categories, top, recentLarge));
  }

  /**
   * 可选户名列表：按户名聚合可见流水单数量与账户数。
   */
  @GetMapping("/account-holders")
  @RequiresPermissions("bankStatement:analysis")
  public ResponseEntity<List<AccountHolderOption>> accountHolders() {
    List<Long> statementIds = visibleStatementIds(currentUserId());
    if (statementIds.isEmpty()) {
      return ResponseEntity.ok(List.of());
    }
    Specification<BankStatement> spec = (root, query, cb) -> root.get("id").in(statementIds);
    Map<String, Set<String>> accounts = new HashMap<>();
    Map<String, Integer> statementCounts = new HashMap<>();
    for (BankStatement statement : bankStatementRepository.findAll(spec)) {
      String holder = statement.getAccountHolder() == null ? "" : statement.getAccountHolder().trim();
      if (holder.isEmpty()) {
        continue;
      }
      statementCounts.merge(holder, 1, Integer::sum);
      accounts.computeIfAbsent(holder, k -> new HashSet<>()).add(statement.getAccountNo());
    }
    List<AccountHolderOption> result = statementCounts.entrySet().stream()
      .sorted(Map.Entry.comparingByKey())
      .map(e -> new AccountHolderOption(e.getKey(), e.getValue(), accounts.get(e.getKey()).size()))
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
    List<Long> visibleIds = visibleStatementIds(currentUserId());
    if (visibleIds.isEmpty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "暂无可见的收支数据");
    }

    Specification<BankStatement> statementSpec = (root, query, cb) -> root.get("id").in(visibleIds);
    List<BankStatement> statements = bankStatementRepository.findAll(statementSpec).stream()
      .filter(s -> s.getAccountHolder() != null && s.getAccountHolder().trim().equals(holder))
      .toList();
    if (statements.isEmpty()) {
      throw new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "未找到该户名的账单");
    }

    List<Long> ids = statements.stream().map(BankStatement::getId).toList();
    List<TxnLite> txns = transactionLiteQueryService.findByStatementIds(ids);

    Map<Long, List<TxnLite>> txnsByStatement = new HashMap<>();
    for (TxnLite t : txns) {
      txnsByStatement.computeIfAbsent(t.statementId(), k -> new ArrayList<>()).add(t);
    }
    // 同账号上一份流水单期末余额：账期首尾相接时用于承接期初，避免账期起始到首笔交易的空档被丢弃
    Map<Long, CarryIn> carryIns = buildCarryIns(statements, txnsByStatement);

    BigDecimal totalIncome = BigDecimal.ZERO;
    BigDecimal totalExpense = BigDecimal.ZERO;
    long incomeCount = 0;
    long expenseCount = 0;
    // 同名内部划转：对方户名与本流水户名一致（去空白、忽略大小写）的记录不参与收支统计
    long excludedSelfTransferCount = 0;
    BigDecimal excludedSelfTransferAmount = BigDecimal.ZERO;
    String ownHolderKey = normalizeCounterpartyName(holder);
    TreeMap<YearMonth, BigDecimal[]> monthly = new TreeMap<>();
    Map<YearMonth, Long> monthlyCount = new HashMap<>();
    for (TxnLite t : txns) {
      BigDecimal amount = nz(t.amount());
      if (!ownHolderKey.isEmpty()
        && ownHolderKey.equals(normalizeCounterpartyName(t.counterpartyName()))) {
        excludedSelfTransferCount++;
        excludedSelfTransferAmount = excludedSelfTransferAmount.add(amount.abs());
        continue;
      }
      boolean internal = "其他".equals(t.direction());
      BigDecimal income = internal || amount.signum() < 0 ? BigDecimal.ZERO : amount;
      BigDecimal expense = internal || amount.signum() >= 0 ? BigDecimal.ZERO : amount.abs();
      if (!internal) {
        if (amount.signum() < 0) {
          expenseCount++;
        } else {
          incomeCount++;
        }
      }
      totalIncome = totalIncome.add(income);
      totalExpense = totalExpense.add(expense);
      if (t.transDate() != null) {
        YearMonth month = YearMonth.from(t.transDate());
        BigDecimal[] bucket = monthly.computeIfAbsent(month,
          k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
        bucket[0] = bucket[0].add(income);
        bucket[1] = bucket[1].add(expense);
        monthlyCount.merge(month, 1L, Long::sum);
      }
    }

    // 月份补齐，避免中间断档
    List<MonthlyFlow> monthlyFlows = new ArrayList<>();
    if (!monthly.isEmpty()) {
      YearMonth cursor = monthly.firstKey();
      YearMonth last = monthly.lastKey();
      while (!cursor.isAfter(last)) {
        BigDecimal[] bucket = monthly.getOrDefault(cursor,
          new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
        monthlyFlows.add(new MonthlyFlow(cursor.toString(), bucket[0], bucket[1],
          bucket[0].subtract(bucket[1]), monthlyCount.getOrDefault(cursor, 0L)));
        cursor = cursor.plusMonths(1);
      }
    }

    List<AccountSummary> accounts = statements.stream()
      .sorted(Comparator.comparing((BankStatement s) -> s.getStartDate(),
        Comparator.nullsLast(Comparator.naturalOrder())))
      .map(s -> new AccountSummary(s.getId(), s.getBankName(), s.getBankCode(), s.getAccountNo(),
        s.getStartDate(), s.getEndDate(),
        s.getTransactionCount() == null ? 0 : s.getTransactionCount(),
        nz(s.getTotalIncome()), nz(s.getTotalExpense()),
        buildOverview(s, txnsByStatement.getOrDefault(s.getId(), List.of()),
          carryIns.get(s.getId()))))
      .toList();

    LocalDate startDate = statements.stream().map(BankStatement::getStartDate)
      .filter(java.util.Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
    LocalDate endDate = statements.stream().map(BankStatement::getEndDate)
      .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);

    return ResponseEntity.ok(new HolderAnalysis(holder, statements.size(), accounts.size(),
      (int) (txns.size() - excludedSelfTransferCount), incomeCount, expenseCount,
      totalIncome, totalExpense, totalIncome.subtract(totalExpense),
      excludedSelfTransferCount, excludedSelfTransferAmount,
      startDate, endDate, accounts, monthlyFlows));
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
    @RequestParam(value = "accountHolder", required = false) String accountHolder) {
    List<Long> visibleIds = visibleStatementIds(currentUserId());
    if (visibleIds.isEmpty()) {
      return ResponseEntity.ok(new CounterpartyAnalysis(0, 0, 0, 0,
        BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, List.of(), List.of(), List.of()));
    }
    Specification<BankStatement> statementSpec = (root, query, cb) -> root.get("id").in(visibleIds);
    List<BankStatement> statements = bankStatementRepository.findAll(statementSpec);
    // 跟随页面顶部的户名筛选；未选择时统计全部可见流水
    String holderFilter = accountHolder == null ? "" : normalizeCounterpartyName(accountHolder);
    if (!holderFilter.isEmpty()) {
      statements = statements.stream()
        .filter(s -> holderFilter.equals(normalizeCounterpartyName(s.getAccountHolder())))
        .toList();
      if (statements.isEmpty()) {
        return ResponseEntity.ok(new CounterpartyAnalysis(0, 0, 0, 0,
          BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, List.of(), List.of(), List.of()));
      }
    }
    Map<Long, BankStatement> statementById = new HashMap<>();
    // 账号 -> 客户，用于识别自有账户互转
    Map<String, String> accountOwner = new HashMap<>();
    for (BankStatement s : statements) {
      statementById.put(s.getId(), s);
      String accountNo = digitsOnly(s.getAccountNo());
      if (!accountNo.isEmpty()) {
        accountOwner.put(accountNo, normalizeCounterpartyName(s.getAccountHolder()));
      }
    }

    List<Long> scopedIds = statements.stream().map(BankStatement::getId).toList();
    List<TxnLite> txns = transactionLiteQueryService.findByStatementIds(scopedIds);

    Map<String, CpAgg> groups = new HashMap<>();
    // 消费型大众对手（抖音/美团/微信转账等）不作为可打标的正常对手展示
    Set<String> consumerKeys = riskDatabaseService.consumerNameKeys(currentUserId());
    long excludedBlank = 0;
    long totalTxn = 0;
    BigDecimal totalIncome = BigDecimal.ZERO;
    BigDecimal totalExpense = BigDecimal.ZERO;
    long selfTransferCount = 0;
    BigDecimal selfTransferAmount = BigDecimal.ZERO;

    for (TxnLite t : txns) {
      String key = normalizeCounterpartyName(t.counterpartyName());
      if (key.isEmpty()) {
        excludedBlank++;
        continue;
      }
      if (consumerKeys.contains(key)) {
        continue;
      }
      String direction = t.direction();
      if (!"入".equals(direction) && !"出".equals(direction)) {
        continue;
      }
      BankStatement statement = statementById.get(t.statementId());
      String ownHolder = statement == null ? "" : normalizeCounterpartyName(statement.getAccountHolder());
      boolean self = isSelfTransfer(t, key, ownHolder, accountOwner);
      BigDecimal amount = nz(t.amount()).abs();

      CpAgg agg = groups.computeIfAbsent(key, k -> new CpAgg());
      if (agg.displayName == null) {
        agg.displayName = displayCounterpartyName(t.counterpartyName());
      }
      totalTxn++;
      if ("入".equals(direction)) {
        agg.incomeCount++;
        agg.incomeTotal = agg.incomeTotal.add(amount);
        totalIncome = totalIncome.add(amount);
      } else {
        agg.expenseCount++;
        agg.expenseTotal = agg.expenseTotal.add(amount);
        totalExpense = totalExpense.add(amount);
      }
      agg.txnCount++;
      if (statement != null) {
        agg.statementIds.add(statement.getId());
        if (statement.getAccountHolder() != null) {
          agg.holders.add(statement.getAccountHolder().trim());
        }
      }
      if (t.transDate() != null && (agg.lastDate == null || t.transDate().isAfter(agg.lastDate))) {
        agg.lastDate = t.transDate();
      }
      if (self) {
        agg.selfCount++;
        agg.selfAmount = agg.selfAmount.add(amount);
        selfTransferCount++;
        selfTransferAmount = selfTransferAmount.add(amount);
      }
    }

    List<CounterpartyRow> rows = new ArrayList<>();
    int dualCount = 0;
    for (Map.Entry<String, CpAgg> entry : groups.entrySet()) {
      CpAgg agg = entry.getValue();
      if (agg.incomeCount == 0 || agg.expenseCount == 0) {
        continue;
      }
      dualCount++;
      BigDecimal totalFlow = agg.incomeTotal.add(agg.expenseTotal);
      rows.add(new CounterpartyRow(entry.getKey(), agg.displayName,
        agg.incomeCount, agg.incomeTotal, agg.expenseCount, agg.expenseTotal,
        agg.incomeTotal.subtract(agg.expenseTotal), totalFlow,
        agg.lastDate, agg.statementIds.size(), agg.holders.size(),
        agg.txnCount, agg.selfCount, agg.selfAmount));
    }
    rows.sort(Comparator.comparing(CounterpartyRow::totalFlow).reversed()
      .thenComparing(CounterpartyRow::name));

    // 明细筛选用：客户与账户选项
    List<String> holderOptions = statements.stream()
      .map(BankStatement::getAccountHolder)
      .filter(h -> h != null && !h.isBlank())
      .distinct()
      .sorted()
      .toList();
    Map<String, CounterpartyAccountOption> accountOptions = new HashMap<>();
    for (BankStatement s : statements) {
      if (s.getAccountNo() == null || s.getAccountNo().isBlank()) {
        continue;
      }
      accountOptions.putIfAbsent(digitsOnly(s.getAccountNo()),
        new CounterpartyAccountOption(s.getAccountNo(), s.getBankName(), s.getAccountHolder()));
    }
    List<CounterpartyAccountOption> accountList = accountOptions.values().stream()
      .sorted(Comparator.comparing(CounterpartyAccountOption::accountHolder,
          Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(CounterpartyAccountOption::bankName,
          Comparator.nullsLast(Comparator.naturalOrder())))
      .toList();

    return ResponseEntity.ok(new CounterpartyAnalysis(groups.size(), dualCount, totalTxn, excludedBlank,
      totalIncome, totalExpense, selfTransferCount, selfTransferAmount,
      holderOptions, accountList, rows));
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
    @RequestParam(value = "to", required = false) LocalDate to) {

    String key = normalizeCounterpartyName(name);
    if (key.isEmpty()) {
      throw new BusinessException(CommonResultStatus.PARAM_ERROR, "请指定往来对象名称");
    }
    List<Long> visibleIds = visibleStatementIds(currentUserId());
    if (visibleIds.isEmpty()) {
      return ResponseEntity.ok(new CounterpartyDetail(key, name, 0, BigDecimal.ZERO,
        0, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO, List.of()));
    }
    Specification<BankStatement> statementSpec = (root, query, cb) -> root.get("id").in(visibleIds);
    List<BankStatement> statements = bankStatementRepository.findAll(statementSpec);
    Map<Long, BankStatement> statementById = new HashMap<>();
    Map<String, String> accountOwner = new HashMap<>();
    for (BankStatement s : statements) {
      statementById.put(s.getId(), s);
      String no = digitsOnly(s.getAccountNo());
      if (!no.isEmpty()) {
        accountOwner.put(no, normalizeCounterpartyName(s.getAccountHolder()));
      }
    }

    List<TxnLite> txns = transactionLiteQueryService.findByStatementIds(visibleIds);

    String holderFilter = accountHolder == null ? "" : normalizeCounterpartyName(accountHolder);
    String accountFilter = digitsOnly(accountNo);
    List<CounterpartyTxn> items = new ArrayList<>();
    int incomeCount = 0;
    int expenseCount = 0;
    BigDecimal incomeTotal = BigDecimal.ZERO;
    BigDecimal expenseTotal = BigDecimal.ZERO;
    long selfCount = 0;
    BigDecimal selfAmount = BigDecimal.ZERO;
    String displayName = null;

    for (TxnLite t : txns) {
      if (!key.equals(normalizeCounterpartyName(t.counterpartyName()))) {
        continue;
      }
      String direction = t.direction();
      if (!"入".equals(direction) && !"出".equals(direction)) {
        continue;
      }
      BankStatement statement = statementById.get(t.statementId());
      if (statement == null) {
        continue;
      }
      String ownHolder = normalizeCounterpartyName(statement.getAccountHolder());
      if (!holderFilter.isEmpty() && !holderFilter.equals(ownHolder)) {
        continue;
      }
      if (!accountFilter.isEmpty() && !accountFilter.equals(digitsOnly(statement.getAccountNo()))) {
        continue;
      }
      if (from != null && (t.transDate() == null || t.transDate().isBefore(from))) {
        continue;
      }
      if (to != null && (t.transDate() == null || t.transDate().isAfter(to))) {
        continue;
      }
      boolean self = isSelfTransfer(t, key, ownHolder, accountOwner);
      BigDecimal amount = nz(t.amount()).abs();
      BigDecimal signed = "入".equals(direction) ? amount : amount.negate();
      if ("入".equals(direction)) {
        incomeCount++;
        incomeTotal = incomeTotal.add(amount);
      } else {
        expenseCount++;
        expenseTotal = expenseTotal.add(amount);
      }
      if (self) {
        selfCount++;
        selfAmount = selfAmount.add(amount);
      }
      if (displayName == null) {
        displayName = displayCounterpartyName(t.counterpartyName());
      }
      items.add(new CounterpartyTxn(t.id(), statement.getId(), t.transDate(), direction,
        signed, t.summary(), statement.getBankName(), statement.getAccountNo(),
        statement.getAccountHolder(), self));
    }
    items.sort(Comparator.comparing(CounterpartyTxn::transDate,
        Comparator.nullsLast(Comparator.naturalOrder()))
      .thenComparing(CounterpartyTxn::id));

    int incomeFinal = incomeCount;
    int expenseFinal = expenseCount;
    BigDecimal incomeSum = incomeTotal;
    BigDecimal expenseSum = expenseTotal;
    long selfFinal = selfCount;
    BigDecimal selfSum = selfAmount;
    return ResponseEntity.ok(new CounterpartyDetail(key,
      displayName == null ? name.trim() : displayName,
      incomeFinal, incomeSum, expenseFinal, expenseSum,
      incomeSum.subtract(expenseSum), selfFinal, selfSum, items));
  }

  /**
   * 取现关键词（小写匹配）：命中摘要/用途/附言/备注任一字段即视为取现类交易。
   */
  private static final List<String> CASH_WITHDRAW_KEYWORDS = List.of(
    "现金支取", "支取现金", "柜面取款", "atm取款", "atm取现", "atm取钱", "现金取款",
    "取现", "取款", "提现", "现支", "卡取");

  /**
   * 现金存入类关键词：不视为取现。
   */
  private static final List<String> CASH_DEPOSIT_KEYWORDS = List.of("存入", "存款", "存现", "存钞");

  /**
   * 费用类关键词：取现手续费等单独扣费记录不计入取现笔数与金额。
   */
  private static final List<String> CASH_FEE_KEYWORDS = List.of("手续费", "服务费", "工本费", "扣费");

  /**
   * 第三方钱包关键词：银行流水摘要里的「微信零钱提现」等是银行卡与钱包之间的划转，不是取现。
   */
  private static final List<String> CASH_WALLET_KEYWORDS = List.of("零钱提现", "微信", "支付宝", "财付通", "余额宝");

  /**
   * 取现记录：从流水中识别取现类支出，统计笔数、金额并列出逐笔明细。
   *
   * <p>判定口径：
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
    @RequestParam(value = "accountHolder", required = false) String accountHolder) {
    String holder = accountHolder == null ? "" : accountHolder.trim();
    List<Long> visibleIds = visibleStatementIds(currentUserId());
    if (visibleIds.isEmpty()) {
      return ResponseEntity.ok(emptyCashWithdrawal(holder));
    }
    Specification<BankStatement> statementSpec = (root, query, cb) -> root.get("id").in(visibleIds);
    List<BankStatement> statements = bankStatementRepository.findAll(statementSpec);
    if (!holder.isEmpty()) {
      String holderKey = normalizeCounterpartyName(holder);
      statements = statements.stream()
        .filter(s -> holderKey.equals(normalizeCounterpartyName(s.getAccountHolder())))
        .toList();
    }
    if (statements.isEmpty()) {
      return ResponseEntity.ok(emptyCashWithdrawal(holder));
    }

    Map<Long, BankStatement> statementById = new HashMap<>();
    for (BankStatement s : statements) {
      statementById.put(s.getId(), s);
    }
    List<TxnLite> txns = transactionLiteQueryService.findByStatementIds(
      statements.stream().map(BankStatement::getId).toList());

    List<CashWithdrawalItem> items = new ArrayList<>();
    BigDecimal totalAmount = BigDecimal.ZERO;
    BigDecimal largestAmount = BigDecimal.ZERO;
    LocalDate startDate = null;
    LocalDate endDate = null;
    long excludedWalletCount = 0;
    for (TxnLite t : txns) {
      String direction = t.direction();
      boolean outgoing = "出".equals(direction)
        || (direction == null && nz(t.amount()).signum() < 0);
      if (!outgoing || "其他".equals(direction)) {
        continue;
      }
      String text = cashText(t);
      if (containsAny(text, CASH_DEPOSIT_KEYWORDS) || containsAny(text, CASH_FEE_KEYWORDS)) {
        continue;
      }
      List<String> matched = matchedKeywords(text, CASH_WITHDRAW_KEYWORDS);
      if (matched.isEmpty()) {
        continue;
      }
      // 钱包类「提现」：微信零钱提现/支付宝提现等属于钱包与银行卡之间的划转，不是取现
      if (containsAny(text, CASH_WALLET_KEYWORDS)) {
        excludedWalletCount++;
        continue;
      }
      BankStatement statement = statementById.get(t.statementId());
      if (statement == null) {
        continue;
      }
      if (isThirdPartyWallet(statement)) {
        excludedWalletCount++;
        continue;
      }
      BigDecimal amount = nz(t.amount()).abs();
      totalAmount = totalAmount.add(amount);
      if (amount.compareTo(largestAmount) > 0) {
        largestAmount = amount;
      }
      if (t.transDate() != null) {
        if (startDate == null || t.transDate().isBefore(startDate)) {
          startDate = t.transDate();
        }
        if (endDate == null || t.transDate().isAfter(endDate)) {
          endDate = t.transDate();
        }
      }
      items.add(new CashWithdrawalItem(t.id(), statement.getId(), t.transDate(), amount,
        firstNonBlank(t.summary(), t.purpose(), t.postscript(), t.remark()),
        matched, statement.getBankName(), statement.getAccountNo(), statement.getAccountHolder()));
    }
    items.sort(Comparator.comparing(CashWithdrawalItem::transDate,
        Comparator.nullsLast(Comparator.reverseOrder()))
      .thenComparing(CashWithdrawalItem::id, Comparator.reverseOrder()));

    return ResponseEntity.ok(new CashWithdrawalAnalysis(holder, items.size(), totalAmount,
      largestAmount, startDate, endDate, excludedWalletCount, CASH_WITHDRAW_KEYWORDS, items));
  }

  /**
   * 是否为微信支付/支付宝等第三方钱包账单（其「提现」为钱包转出到银行卡，不是银行取现）。
   */
  private static boolean isThirdPartyWallet(BankStatement statement) {
    String code = statement.getBankCode() == null ? "" : statement.getBankCode().toUpperCase(Locale.ROOT);
    if ("WECHAT".equals(code) || "ALIPAY".equals(code)) {
      return true;
    }
    String name = statement.getBankName() == null ? "" : statement.getBankName();
    return name.contains("微信") || name.contains("支付宝");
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
    @RequestParam(value = "minAmount", defaultValue = "1000") BigDecimal minAmount) {
    int effectiveMinCount = Math.max(minCount, 0);
    BigDecimal effectiveMinAmount = minAmount == null || minAmount.signum() < 0
      ? BigDecimal.ZERO : minAmount;
    String holder = accountHolder == null ? "" : accountHolder.trim();
    List<Long> visibleIds = visibleStatementIds(currentUserId());
    if (visibleIds.isEmpty()) {
      return ResponseEntity.ok(emptyFrequentExpense(holder, effectiveMinCount, effectiveMinAmount));
    }

    Specification<BankStatement> statementSpec = (root, query, cb) -> root.get("id").in(visibleIds);
    List<BankStatement> allStatements = bankStatementRepository.findAll(statementSpec);
    // 账号 -> 客户：识别自有账户互转需要全量可见账户，避免跨户名时漏剔
    Map<String, String> accountOwner = new HashMap<>();
    for (BankStatement s : allStatements) {
      String accountNo = digitsOnly(s.getAccountNo());
      if (!accountNo.isEmpty()) {
        accountOwner.put(accountNo, normalizeCounterpartyName(s.getAccountHolder()));
      }
    }
    List<BankStatement> statements = allStatements;
    if (!holder.isEmpty()) {
      String holderKey = normalizeCounterpartyName(holder);
      statements = allStatements.stream()
        .filter(s -> holderKey.equals(normalizeCounterpartyName(s.getAccountHolder())))
        .toList();
    }
    if (statements.isEmpty()) {
      return ResponseEntity.ok(emptyFrequentExpense(holder, effectiveMinCount, effectiveMinAmount));
    }
    Map<Long, BankStatement> statementById = new HashMap<>();
    for (BankStatement s : statements) {
      statementById.put(s.getId(), s);
    }
    List<TxnLite> txns = transactionLiteQueryService.findByStatementIds(
      statements.stream().map(BankStatement::getId).toList());

    Map<String, FreqAgg> groups = new HashMap<>();
    long scannedExpenseCount = 0;
    long excludedBlankCount = 0;
    long excludedSelfTransferCount = 0;
    BigDecimal excludedSelfTransferAmount = BigDecimal.ZERO;
    for (TxnLite t : txns) {
      if (!"出".equals(t.direction())) {
        continue;
      }
      scannedExpenseCount++;
      String key = normalizeCounterpartyName(t.counterpartyName());
      if (key.isEmpty()) {
        excludedBlankCount++;
        continue;
      }
      BankStatement statement = statementById.get(t.statementId());
      if (statement == null) {
        continue;
      }
      BigDecimal amount = nz(t.amount()).abs();
      String ownHolder = normalizeCounterpartyName(statement.getAccountHolder());
      if (isSelfTransfer(t, key, ownHolder, accountOwner)) {
        excludedSelfTransferCount++;
        excludedSelfTransferAmount = excludedSelfTransferAmount.add(amount);
        continue;
      }
      FreqAgg agg = groups.computeIfAbsent(key, k -> new FreqAgg());
      if (agg.displayName == null) {
        agg.displayName = displayCounterpartyName(t.counterpartyName());
      }
      agg.expenseCount++;
      agg.expenseTotal = agg.expenseTotal.add(amount);
      agg.statementIds.add(statement.getId());
      if (statement.getAccountHolder() != null && !statement.getAccountHolder().isBlank()) {
        agg.holders.add(statement.getAccountHolder().trim());
      }
      if (t.transDate() != null && (agg.lastDate == null || t.transDate().isAfter(agg.lastDate))) {
        agg.lastDate = t.transDate();
      }
    }

    List<FrequentExpenseRow> rows = new ArrayList<>();
    BigDecimal matchedExpenseTotal = BigDecimal.ZERO;
    for (Map.Entry<String, FreqAgg> entry : groups.entrySet()) {
      FreqAgg agg = entry.getValue();
      if (agg.expenseCount <= effectiveMinCount
        || agg.expenseTotal.compareTo(effectiveMinAmount) <= 0) {
        continue;
      }
      BigDecimal avgAmount = agg.expenseTotal.divide(BigDecimal.valueOf(agg.expenseCount),
        2, RoundingMode.HALF_UP);
      rows.add(new FrequentExpenseRow(entry.getKey(), agg.displayName, agg.expenseCount,
        agg.expenseTotal, avgAmount, agg.lastDate, agg.statementIds.size(), agg.holders.size()));
      matchedExpenseTotal = matchedExpenseTotal.add(agg.expenseTotal);
    }
    rows.sort(Comparator.comparing(FrequentExpenseRow::expenseTotal).reversed()
      .thenComparing(FrequentExpenseRow::name));

    return ResponseEntity.ok(new FrequentExpenseAnalysis(holder, effectiveMinCount,
      effectiveMinAmount, rows.size(), groups.size(), scannedExpenseCount,
      excludedBlankCount, excludedSelfTransferCount, excludedSelfTransferAmount,
      matchedExpenseTotal, rows));
  }

  private static CashWithdrawalAnalysis emptyCashWithdrawal(String holder) {
    return new CashWithdrawalAnalysis(holder, 0, BigDecimal.ZERO, BigDecimal.ZERO,
      null, null, 0, CASH_WITHDRAW_KEYWORDS, List.of());
  }

  private static FrequentExpenseAnalysis emptyFrequentExpense(String holder, int minCount,
                                                              BigDecimal minAmount) {
    return new FrequentExpenseAnalysis(holder, minCount, minAmount, 0, 0, 0, 0, 0,
      BigDecimal.ZERO, BigDecimal.ZERO, List.of());
  }

  /**
   * 取现判定文本：摘要、用途、附言、备注合并后转小写。
   */
  private static String cashText(TxnLite t) {
    StringBuilder sb = new StringBuilder();
    for (String value : new String[]{t.summary(), t.purpose(), t.postscript(), t.remark()}) {
      if (value != null && !value.isBlank()) {
        sb.append(value).append(' ');
      }
    }
    return sb.toString().toLowerCase(Locale.ROOT);
  }

  private static boolean containsAny(String text, List<String> keywords) {
    for (String keyword : keywords) {
      if (text.contains(keyword)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 命中的关键词：去掉被更长命中词包含的短词（如「ATM取款」命中时不再重复返回「取款」），
   * 并把 atm 显示为大写。
   */
  private static List<String> matchedKeywords(String text, List<String> keywords) {
    List<String> matched = new ArrayList<>();
    for (String keyword : keywords) {
      if (!text.contains(keyword)) {
        continue;
      }
      boolean covered = false;
      for (String other : keywords) {
        if (other.length() > keyword.length() && other.contains(keyword) && text.contains(other)) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        matched.add(keyword.replace("atm", "ATM"));
      }
    }
    return matched;
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return "";
  }

  /**
   * 对手户名清洗：去掉所有空白（含全角空格），英文转小写；不做近似合并。
   */
  private static String normalizeCounterpartyName(String raw) {
    if (raw == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
        continue;
      }
      sb.append(c);
    }
    return sb.toString().toLowerCase(Locale.ROOT);
  }

  /**
   * 展示用对手名：去首尾空白并把连续空白压成一个空格。
   */
  private static String displayCounterpartyName(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.replaceAll("[\\s\\u3000]+", " ").trim();
  }

  private static String digitsOnly(String value) {
    if (value == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isDigit(c)) {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /**
   * 自有账户互转：对方户名等于己方户名，或对方账号属于同一客户的其他可见账户。
   */
  private static boolean isSelfTransfer(TxnLite t, String normalizedName,
                                        String ownHolder, Map<String, String> accountOwner) {
    if (!ownHolder.isEmpty() && ownHolder.equals(normalizedName)) {
      return true;
    }
    String cpAccount = digitsOnly(t.counterpartyAccount());
    if (cpAccount.isEmpty()) {
      return false;
    }
    String owner = accountOwner.get(cpAccount);
    return owner != null && owner.equals(ownHolder);
  }

  /**
   * 高频支出手累积加器。
   */
  private static final class FreqAgg {
    private String displayName;
    private int expenseCount;
    private BigDecimal expenseTotal = BigDecimal.ZERO;
    private LocalDate lastDate;
    private final Set<Long> statementIds = new HashSet<>();
    private final Set<String> holders = new HashSet<>();
  }

  /**
   * 对手归并累加器。
   */
  private static final class CpAgg {
    private String displayName;
    private int incomeCount;
    private BigDecimal incomeTotal = BigDecimal.ZERO;
    private int expenseCount;
    private BigDecimal expenseTotal = BigDecimal.ZERO;
    private LocalDate lastDate;
    private final Set<Long> statementIds = new HashSet<>();
    private final Set<String> holders = new HashSet<>();
    private long txnCount;
    private long selfCount;
    private BigDecimal selfAmount = BigDecimal.ZERO;
  }

  private static BigDecimal nz(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  /**
   * 交易排序：日期、时间、序号、id。
   */
  private static Comparator<TxnLite> txnOrder() {
    return Comparator
      .comparing(TxnLite::transDate, Comparator.nullsLast(Comparator.naturalOrder()))
      .thenComparing(t -> t.transTime() == null ? "" : t.transTime())
      .thenComparing(t -> t.seqNo() == null ? Integer.MAX_VALUE : t.seqNo())
      .thenComparing(TxnLite::id);
  }

  /**
   * 计算同账号、账期首尾相接的流水单可承接的期初余额。
   *
   * <p>仅当上一份流水单的账期结束日 + 1 天 = 本份账期起始日，且有余额数据时才承接；
   * 上一份流水单末笔交易之后到账期结束的余额按最后余额延续处理。
   */
  private static Map<Long, CarryIn> buildCarryIns(List<BankStatement> statements,
                                                  Map<Long, List<TxnLite>> txnsByStatement) {
    Map<String, List<BankStatement>> byAccount = new HashMap<>();
    for (BankStatement s : statements) {
      String accountNo = s.getAccountNo() == null ? "" : s.getAccountNo().trim();
      if (accountNo.isEmpty() || s.getStartDate() == null || s.getEndDate() == null) {
        continue;
      }
      byAccount.computeIfAbsent(accountNo, k -> new ArrayList<>()).add(s);
    }
    Map<Long, CarryIn> result = new HashMap<>();
    for (List<BankStatement> group : byAccount.values()) {
      group.sort(Comparator.comparing(BankStatement::getStartDate));
      for (int i = 1; i < group.size(); i++) {
        BankStatement prev = group.get(i - 1);
        BankStatement cur = group.get(i);
        if (!prev.getEndDate().plusDays(1).equals(cur.getStartDate())) {
          continue;
        }
        BigDecimal closing = closingBalanceOf(txnsByStatement.getOrDefault(prev.getId(), List.of()));
        if (closing == null) {
          continue;
        }
        result.put(cur.getId(), new CarryIn(closing, cur.getStartDate(), prev.getEndDate()));
      }
    }
    return result;
  }

  /**
   * 末笔有余额交易的余额；无余额数据时返回 null。
   */
  private static BigDecimal closingBalanceOf(List<TxnLite> source) {
    return source.stream()
      .filter(t -> t.balance() != null && t.transDate() != null)
      .max(txnOrder())
      .map(TxnLite::balance)
      .orElse(null);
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
  private static AccountBalanceOverview buildOverview(BankStatement statement,
                                                      List<TxnLite> source,
                                                      CarryIn carryIn) {
    List<TxnLite> sorted = new ArrayList<>(source);
    sorted.sort(txnOrder());


    // 结息：摘要/对方含结息或利息；入账计入结息收入，出账记为利息支出/扣息
    List<InterestItem> interests = new ArrayList<>();
    List<InterestItem> interestExpenses = new ArrayList<>();
    BigDecimal interestTotal = BigDecimal.ZERO;
    BigDecimal interestExpenseTotal = BigDecimal.ZERO;
    for (TxnLite t : sorted) {
      if (!isInterestText(t)) {
        continue;
      }
      BigDecimal amount = nz(t.amount());
      String direction = t.direction() == null
        ? (amount.signum() >= 0 ? "入" : "出") : t.direction();
      if ("其他".equals(direction)) {
        continue;
      }
      if ("入".equals(direction)) {
        if (!isInterestIncome(t)) {
          continue;
        }
        BigDecimal income = amount.abs();
        interestTotal = interestTotal.add(income);
        interests.add(new InterestItem(t.id(), t.transDate(), income, direction,
          t.counterpartyName(), t.summary()));
      } else {
        if (!isInterestExpense(t)) {
          continue;
        }
        BigDecimal expense = amount.abs();
        interestExpenseTotal = interestExpenseTotal.add(expense);
        interestExpenses.add(new InterestItem(t.id(), t.transDate(), expense.negate(), direction,
          t.counterpartyName(), t.summary()));
      }
    }

    List<TxnLite> withBalance = sorted.stream()
      .filter(t -> t.balance() != null && t.transDate() != null)
      .toList();
    if (withBalance.isEmpty()) {
      return new AccountBalanceOverview(false,
        null, null, null, 0, null, null, null, null, null, null,
        null,
        "该账单无余额列，无法计算日均余额和最高余额；利息仍按摘要/对方识别",
        interests.size(), interestTotal, interests,
        interestExpenses.size(), interestExpenseTotal, interestExpenses);
    }

    TxnLite first = withBalance.get(0);
    TxnLite last = withBalance.get(withBalance.size() - 1);
    LocalDate firstTxnDate = first.transDate();
    LocalDate statStart = firstTxnDate;
    // 无上期可承接时期初余额 = 首笔交易后余额 - 首笔金额；可承接时为上一份流水单期末余额
    BigDecimal openingBalance = first.balance().subtract(nz(first.amount()));
    if (carryIn != null) {
      statStart = carryIn.fromDate().isBefore(statStart) ? carryIn.fromDate() : statStart;
      openingBalance = carryIn.openingBalance();
    }
    LocalDate statEnd = statement.getEndDate() != null && statement.getEndDate().isAfter(last.transDate())
      ? statement.getEndDate() : last.transDate();
    long statDays = ChronoUnit.DAYS.between(statStart, statEnd) + 1;
    BigDecimal closingBalance = last.balance();

    // 每个交易日的日末余额（当天最后一笔有余额交易）
    TreeMap<LocalDate, BigDecimal> dayEndBalances = new TreeMap<>();
    for (TxnLite t : withBalance) {
      dayEndBalances.put(t.transDate(), t.balance());
    }

    BigDecimal sum = BigDecimal.ZERO;
    BigDecimal current = openingBalance;
    for (LocalDate date = statStart; !date.isAfter(statEnd); date = date.plusDays(1)) {
      BigDecimal dayEnd = dayEndBalances.get(date);
      if (dayEnd != null) {
        current = dayEnd;
      }
      sum = sum.add(current);
    }
    BigDecimal avgDailyBalance = sum.divide(BigDecimal.valueOf(statDays), 2, RoundingMode.HALF_UP);

    // 最高余额：期初余额也是候选；与交易余额相等时优先展示交易
    BigDecimal maxBalance = openingBalance;
    LocalDate maxDate = statStart;
    String maxSource = "OPENING";
    TxnLite maxTxn = null;
    for (TxnLite t : withBalance) {
      if (t.balance().compareTo(maxBalance) >= 0) {
        maxBalance = t.balance();
        maxDate = t.transDate();
        maxSource = "TRANSACTION";
        maxTxn = t;
      }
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
    } else if (statement.getStartDate() != null && statement.getStartDate().isBefore(statStart)) {
      long gap = ChronoUnit.DAYS.between(statement.getStartDate(), statStart);
      note.append("账期起始早于首笔有余额交易日，前置 ").append(gap).append(" 天因期初余额未知未计入；");
    }
    if (statement.getEndDate() != null && statement.getEndDate().isAfter(last.transDate())) {
      note.append("末笔交易后至账期结束按最后余额延续；");
    }
    if (withBalance.size() < sorted.size()) {
      note.append("有 ").append(sorted.size() - withBalance.size())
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
   * 摘要或对方是否含结息/利息字样。
   */
  private static boolean isInterestText(TxnLite t) {
    String summary = t.summary() == null ? "" : t.summary();
    String counterparty = t.counterpartyName() == null ? "" : t.counterpartyName();
    return summary.contains("结息") || summary.contains("利息")
      || counterparty.contains("结息") || counterparty.contains("利息");
  }

  /**
   * 是否为利息入账：方向为入，排除保证金扣款等非利息入账。
   */
  private static boolean isInterestIncome(TxnLite t) {
    if (!isInterestText(t)) {
      return false;
    }
    String summary = t.summary() == null ? "" : t.summary();
    boolean incoming = "入".equals(t.direction())
      || (t.direction() == null && nz(t.amount()).signum() > 0);
    if (!incoming) {
      return false;
    }
    // 保证金扣款入账等虽含“利息”字样，但不是利息收入
    return !summary.contains("保证金") && !summary.contains("扣款");
  }

  /**
   * 是否为利息支出/扣息：方向为出，排除保证金类扣款。
   */
  private static boolean isInterestExpense(TxnLite t) {
    if (!isInterestText(t)) {
      return false;
    }
    String summary = t.summary() == null ? "" : t.summary();
    boolean outgoing = "出".equals(t.direction())
      || (t.direction() == null && nz(t.amount()).signum() < 0);
    return outgoing && !summary.contains("保证金");
  }

  /**
   * 当前用户可见的流水单 id（组织子树内 + 被分享）。
   */
  private List<Long> visibleStatementIds(Long userId) {
    if (userId == null) {
      return List.of();
    }
    BankStatementScopeService.Visibility visibility = scopeService.visibilityOf(userId);
    if (visibility.nothing()) {
      return List.of();
    }
    Specification<BankStatement> spec = (root, query, cb) -> {
      List<Predicate> visible = new ArrayList<>();
      if (!visibility.orgIds().isEmpty()) {
        visible.add(cb.coalesce(root.get("orgId"), BankStatementScopeService.ROOT_ORG_ID)
          .in(visibility.orgIds()));
      }
      if (!visibility.sharedIds().isEmpty()) {
        visible.add(root.get("id").in(visibility.sharedIds()));
      }
      return cb.or(visible.toArray(new Predicate[0]));
    };
    return bankStatementRepository.findAll(spec).stream().map(BankStatement::getId).toList();
  }

  /**
   * 按摘要关键字归类，用于首页「流水构成占比」。
   */
  private static String classifySummary(String summary) {
    if (summary == null || summary.isBlank()) {
      return "其他";
    }
    String s = summary;
    if (s.contains("工资") || s.contains("薪")) {
      return "工资";
    }
    if (s.contains("利息")) {
      return "利息";
    }
    if (s.contains("手续费") || s.contains("费用") || s.contains("服务费")) {
      return "手续费";
    }
    if (s.contains("转账") || s.contains("汇款") || s.contains("转出")
      || s.contains("转入") || s.contains("跨行") || s.contains("汇入") || s.contains("汇出")) {
      return "转账";
    }
    if (s.contains("消费") || s.contains("购物") || s.contains("支付")
      || s.contains("刷卡") || s.contains("快捷")) {
      return "消费";
    }
    return "其他";
  }

  /**
   * 大额/异常交易阈值
   */
  private static final BigDecimal ANOMALY_THRESHOLD = new BigDecimal("50000");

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
   */
  public record CounterpartyAnalysis(int counterpartyCount, int dualCount, long transactionCount,
                                     long excludedBlankCount, BigDecimal totalIncome,
                                     BigDecimal totalExpense, long selfTransferCount,
                                     BigDecimal selfTransferAmount, List<String> holders,
                                     List<CounterpartyAccountOption> accounts,
                                     List<CounterpartyRow> items) {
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
                                   BigDecimal selfTransferAmount, List<CounterpartyTxn> items) {
  }

  public record CounterpartyTxn(Long id, Long statementId, LocalDate transDate, String direction,
                                BigDecimal amount, String summary, String bankName,
                                String accountNo, String accountHolder, boolean selfTransfer) {
  }

  /**
   * 取现记录统计结果。
   *
   * @param count        取现笔数
   * @param totalAmount  取现总额
   * @param largestAmount 单笔最大取现额
   * @param excludedWalletCount 第三方钱包账单中「提现」被排除的笔数（非银行取现）
   * @param keywords     取现判定关键词（便于前端展示口径）
   * @param items        取现明细（按日期倒序）
   */
  public record CashWithdrawalAnalysis(String accountHolder, long count, BigDecimal totalAmount,
                                       BigDecimal largestAmount, LocalDate startDate,
                                       LocalDate endDate, long excludedWalletCount,
                                       List<String> keywords,
                                       List<CashWithdrawalItem> items) {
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
   * @param items                       对手明细，按支出金额降序
   */
  public record FrequentExpenseAnalysis(String accountHolder, int minCount,
                                        BigDecimal minAmount, int counterpartyCount,
                                        long scannedCounterpartyCount, long scannedExpenseCount,
                                        long excludedBlankCount,
                                        long excludedSelfTransferCount,
                                        BigDecimal excludedSelfTransferAmount,
                                        BigDecimal matchedExpenseTotal,
                                        List<FrequentExpenseRow> items) {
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
  @GetMapping("/{id}")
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
  @GetMapping("/{id}/transactions")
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
    Pageable pageable = PageRequest.of(Math.max(page - 1, 0), size,
      Sort.by(Sort.Direction.ASC, "transDate", "transTime", "seqNo", "id"));
    return ResponseEntity.ok(transactionRepository.findAll(spec, pageable));
  }

  /**
   * 导出某流水单的全部交易明细为 CSV。
   */
  @GetMapping(value = "/{id}/transactions/export", produces = "text/csv;charset=UTF-8")
  @RequiresPermissions("bankStatement:transaction:export")
  public ResponseEntity<byte[]> exportTransactions(@PathVariable Long id) {
    BankStatement statement = bankStatementRepository.findById(id)
      .orElseThrow(() -> new BusinessException(CommonResultStatus.RECORD_NOT_EXIST, "账单不存在"));
    scopeService.requireVisible(currentUserId(), statement);

    Specification<BankStatementTransaction> spec = (root, query, cb) ->
      cb.equal(root.get("statement").get("id"), id);
    List<BankStatementTransaction> list = transactionRepository.findAll(spec,
      Sort.by(Sort.Direction.ASC, "transDate", "transTime", "seqNo", "id"));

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
  @GetMapping("/{id}/source-file")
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
  @GetMapping("/{id}/shares")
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

  @PostMapping("/{id}/share")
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
    return ResponseEntity.ok().build();
  }

  /**
   * 取消分享：删除某用户对该流水单的共享。
   */
  @DeleteMapping("/{id}/share/{granteeUserId}")
  @RequiresPermissions("bankStatement:share")
  public ResponseEntity<?> revokeShare(@PathVariable Long id, @PathVariable Long granteeUserId) {
    shareRepository.deleteByStatementIdAndGranteeUserId(id, granteeUserId);
    return ResponseEntity.ok().build();
  }
}

