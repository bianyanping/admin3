package tech.wetech.admin3.ocrApi.repository;

import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService.Scope;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分析类接口的库内聚合查询。
 *
 * <p>所有方法的结果集大小只与「分类数/月数/对手数/页大小」相关，不与明细行数相关；
 * 明细永远不进 JVM。可见范围以 SQL 片段表达（JOIN 表头），不再生成超大 ID 列表。
 */
@Repository
public class TxnAggregationRepository {

  private static final String FROM =
    " from bank_statement_transaction t join bank_statement s on s.id = t.statement_id ";

  private final NamedParameterJdbcTemplate jdbc;

  public TxnAggregationRepository(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  // ==================== 可见范围 ====================

  /**
   * 可见范围条件：组织子树内 或 被分享。prefix 用于同一语句中多处引用同一范围。
   */
  private static String scopeCondition(String alias, Scope scope, MapSqlParameterSource params,
                                       String prefix) {
    List<String> parts = new ArrayList<>();
    if (!scope.orgIds().isEmpty()) {
      parts.add("coalesce(" + alias + ".org_id, 1) in (:" + prefix + "OrgIds)");
      params.addValue(prefix + "OrgIds", scope.orgIds());
    }
    if (!scope.sharedIds().isEmpty()) {
      parts.add(alias + ".id in (:" + prefix + "SharedIds)");
      params.addValue(prefix + "SharedIds", scope.sharedIds());
    }
    return "(" + String.join(" or ", parts) + ")";
  }

  /**
   * 可见账户字典（语句级派生表）：用于「对方账号命中同一客户其他可见账户」的自转判定。
   * holderNorm 非空时只取该户名下的账户（对应按户名筛选后的口径）。
   */
  private static String visibleAccountsJoin(Scope scope, String holderNorm,
                                            MapSqlParameterSource params) {
    StringBuilder sb = new StringBuilder();
    sb.append(" left join (select distinct s2.account_holder_norm as holder_norm, ")
      .append("s2.account_no_digits as digits from bank_statement s2 where ")
      .append(scopeCondition("s2", scope, params, "vo"))
      .append(" and coalesce(s2.account_no_digits, '') <> ''");
    if (holderNorm != null) {
      sb.append(" and s2.account_holder_norm = :holderNorm");
    }
    sb.append(") vo on vo.holder_norm = s.account_holder_norm")
      .append(" and vo.digits = t.counterparty_account_digits");
    return sb.toString();
  }

  /**
   * 自转口径 B：对手名等于本单户名，或对方账号命中同一客户的可见账户。
   */
  private static String selfTransferB() {
    return "((coalesce(s.account_holder_norm, '') <> '' "
      + "and t.counterparty_name_norm = s.account_holder_norm) or vo.digits is not null)";
  }

  /**
   * 自转口径 A：只按「对手名 = 本单户名」（户名分析接口的口径）。
   */
  private static String selfTransferA() {
    return "(coalesce(s.account_holder_norm, '') <> '' "
      + "and t.counterparty_name_norm = s.account_holder_norm)";
  }

  // ==================== 流水单投影 ====================

  private static final String STATEMENT_COLUMNS =
    "select s.id, s.bank_name, s.bank_code, s.account_no, s.account_holder, s.start_date, s.end_date, "
      + "s.transaction_count, s.total_income, s.total_expense from bank_statement s where ";

  private static final org.springframework.jdbc.core.RowMapper<StatementRow> STATEMENT_MAPPER =
    (rs, rowNum) -> new StatementRow(
      rs.getLong("id"),
      rs.getString("bank_name"),
      rs.getString("bank_code"),
      rs.getString("account_no"),
      rs.getString("account_holder"),
      rs.getObject("start_date", LocalDate.class),
      rs.getObject("end_date", LocalDate.class),
      rs.getObject("transaction_count", Integer.class),
      rs.getBigDecimal("total_income"),
      rs.getBigDecimal("total_expense"));

  public List<StatementRow> statements(Scope scope) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = STATEMENT_COLUMNS + scopeCondition("s", scope, params, "s") + " order by s.id";
    return jdbc.query(sql, params, STATEMENT_MAPPER);
  }

  public List<StatementRow> statementsByHolderNorm(Scope scope, String holderNorm) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = STATEMENT_COLUMNS + scopeCondition("s", scope, params, "s")
      + " and s.account_holder_norm = :holderNorm order by s.id";
    params.addValue("holderNorm", holderNorm);
    return jdbc.query(sql, params, STATEMENT_MAPPER);
  }

  public List<StatementRow> statementsByHolder(Scope scope, String holder) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = STATEMENT_COLUMNS + scopeCondition("s", scope, params, "s")
      + " and trim(s.account_holder) = :holder order by s.id";
    params.addValue("holder", holder);
    return jdbc.query(sql, params, STATEMENT_MAPPER);
  }

  // ==================== 首页看板 ====================

  public DashboardData dashboard(Scope scope, LocalDate from, LocalDate to,
                                 String holderExact, BigDecimal threshold) {
    if (scope.empty()) {
      return new DashboardData(new DashboardTotals(0, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0,
        BigDecimal.ZERO), List.of(), List.of(), List.of(), List.of());
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String range = " and t.trans_date between :from and :to";
    params.addValue("from", from).addValue("to", to).addValue("threshold", threshold);
    String where = " where " + scopeCondition("s", scope, params, "s") + range
      + (holderExact == null ? "" : " and s.account_holder = :holderExact");
    if (holderExact != null) {
      params.addValue("holderExact", holderExact);
    }

    DashboardTotals totals = jdbc.queryForObject(
      "select count(*) as total_count, "
        + "coalesce(sum(case when coalesce(t.direction, '') <> '其他' and t.amount >= 0 "
        + "then t.amount else 0 end), 0) as total_income, "
        + "coalesce(sum(case when coalesce(t.direction, '') <> '其他' and t.amount < 0 "
        + "then -t.amount else 0 end), 0) as total_expense, "
        + "coalesce(sum(case when t.trans_date = curdate() then 1 else 0 end), 0) as today_count, "
        + "coalesce(sum(case when abs(coalesce(t.amount, 0)) >= :threshold then 1 else 0 end), 0) "
        + "as anomaly_count, "
        + "coalesce(sum(abs(coalesce(t.amount, 0))), 0) as total_abs"
        + FROM + where, params, (rs, i) -> new DashboardTotals(
        rs.getLong("total_count"),
        rs.getBigDecimal("total_income"),
        rs.getBigDecimal("total_expense"),
        rs.getLong("today_count"),
        rs.getLong("anomaly_count"),
        rs.getBigDecimal("total_abs")));

    List<DailyPointRow> daily = jdbc.query(
      "select t.trans_date as d, "
        + "coalesce(sum(case when t.amount >= 0 then t.amount else 0 end), 0) as income, "
        + "coalesce(sum(case when t.amount < 0 then -t.amount else 0 end), 0) as expense"
        + FROM + where + " and coalesce(t.direction, '') <> '其他' group by t.trans_date",
      params, (rs, i) -> new DailyPointRow(rs.getObject("d", LocalDate.class),
        rs.getBigDecimal("income"), rs.getBigDecimal("expense")));

    List<CategoryRow> categories = jdbc.query(
      "select t.summary_category as name, sum(abs(coalesce(t.amount, 0))) as amount"
        + FROM + where + " group by t.summary_category order by amount desc limit 6",
      params, (rs, i) -> new CategoryRow(rs.getString("name"), rs.getBigDecimal("amount")));

    List<CategoryRow> counterparties = jdbc.query(
      "select trim(t.counterparty_name) as name, sum(abs(coalesce(t.amount, 0))) as amount"
        + FROM + where + " and coalesce(trim(t.counterparty_name), '') <> '' "
        + "group by trim(t.counterparty_name) order by amount desc, name asc limit 10",
      params, (rs, i) -> new CategoryRow(rs.getString("name"), rs.getBigDecimal("amount")));

    List<LargeTxnRow> large = jdbc.query(
      "select t.id, t.statement_id, t.trans_date, t.amount, t.counterparty_name, t.summary"
        + FROM + where + " and abs(coalesce(t.amount, 0)) >= :threshold "
        + "order by (t.trans_date is null), t.trans_date desc, t.id desc limit 10",
      params, (rs, i) -> new LargeTxnRow(
        rs.getLong("id"),
        rs.getLong("statement_id"),
        rs.getObject("trans_date", LocalDate.class),
        rs.getBigDecimal("amount"),
        rs.getString("counterparty_name"),
        rs.getString("summary")));

    return new DashboardData(totals, daily, categories, counterparties, large);
  }

  /**
   * 看板户名下拉：取自可见流水单（含无明细的单）。
   */
  public List<String> holders(Scope scope) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select distinct trim(s.account_holder) as holder from bank_statement s where "
      + scopeCondition("s", scope, params, "s")
      + " and coalesce(trim(s.account_holder), '') <> '' order by holder";
    return jdbc.query(sql, params, (rs, i) -> rs.getString("holder"));
  }

  // ==================== 户名分析 ====================

  public HolderTotals holderTotals(Scope scope, String holder) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String where = " where " + scopeCondition("s", scope, params, "s")
      + " and trim(s.account_holder) = :holder";
    params.addValue("holder", holder);
    String self = selfTransferA();
    String sql = "select count(*) as total_count, "
      + "coalesce(sum(case when " + self + " then 1 else 0 end), 0) as self_count, "
      + "coalesce(sum(case when " + self + " then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as self_amount, "
      + "coalesce(sum(case when not " + self + " and coalesce(t.direction, '') <> '其他' "
      + "and t.amount >= 0 then 1 else 0 end), 0) as income_count, "
      + "coalesce(sum(case when not " + self + " and coalesce(t.direction, '') <> '其他' "
      + "and t.amount < 0 then 1 else 0 end), 0) as expense_count, "
      + "coalesce(sum(case when not " + self + " and coalesce(t.direction, '') <> '其他' "
      + "and t.amount >= 0 then t.amount else 0 end), 0) as total_income, "
      + "coalesce(sum(case when not " + self + " and coalesce(t.direction, '') <> '其他' "
      + "and t.amount < 0 then -t.amount else 0 end), 0) as total_expense"
      + FROM + where;
    return jdbc.queryForObject(sql, params, (rs, i) -> new HolderTotals(
      rs.getLong("total_count"), rs.getLong("self_count"), rs.getBigDecimal("self_amount"),
      rs.getLong("income_count"), rs.getLong("expense_count"),
      rs.getBigDecimal("total_income"), rs.getBigDecimal("total_expense")));
  }

  public List<MonthlyRow> monthlyFlows(Scope scope, String holder) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String where = " where " + scopeCondition("s", scope, params, "s")
      + " and trim(s.account_holder) = :holder and not " + selfTransferA()
      + " and t.trans_date is not null";
    params.addValue("holder", holder);
    String sql = "select date_format(t.trans_date, '%Y-%m') as ym, count(*) as txn_count, "
      + "coalesce(sum(case when coalesce(t.direction, '') <> '其他' and t.amount >= 0 "
      + "then t.amount else 0 end), 0) as income, "
      + "coalesce(sum(case when coalesce(t.direction, '') <> '其他' and t.amount < 0 "
      + "then -t.amount else 0 end), 0) as expense"
      + FROM + where + " group by ym order by ym";
    return jdbc.query(sql, params, (rs, i) -> new MonthlyRow(rs.getString("ym"),
      rs.getLong("txn_count"), rs.getBigDecimal("income"), rs.getBigDecimal("expense")));
  }

  /**
   * 每单的首笔/末笔有余额交易 + 有余额笔数（日均余额与期初期末用）。
   */
  public Map<Long, BalanceStats> balanceStats(List<Long> statementIds) {
    if (statementIds == null || statementIds.isEmpty()) {
      return Map.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource("ids", statementIds);
    Map<Long, BalanceStats> result = new HashMap<>();
    jdbc.query("select statement_id, count(*) as with_balance_count from bank_statement_transaction "
      + "where statement_id in (:ids) and balance is not null and trans_date is not null "
      + "group by statement_id", params, rs -> {
      result.put(rs.getLong("statement_id"),
        new BalanceStats(null, null, null, rs.getLong("with_balance_count"), Map.of()));
    });
    if (result.isEmpty()) {
      return Map.of();
    }

    Map<Long, BalanceTxn> first = new HashMap<>();
    Map<Long, BalanceTxn> last = new HashMap<>();
    jdbc.query("select statement_id, id, trans_date, balance, amount, direction, counterparty_name, "
      + "summary, remark, rn_asc, rn_desc from ("
      + "select t.statement_id, t.id, t.trans_date, t.balance, t.amount, t.direction, "
      + "t.counterparty_name, t.summary, t.remark, "
      + "row_number() over (partition by t.statement_id order by t.trans_date, "
      + "coalesce(t.trans_time, ''), (t.seq_no is null), t.seq_no, t.id) as rn_asc, "
      + "row_number() over (partition by t.statement_id order by t.trans_date desc, "
      + "coalesce(t.trans_time, '') desc, (t.seq_no is null), t.seq_no desc, t.id desc) as rn_desc "
      + "from bank_statement_transaction t where t.statement_id in (:ids) "
      + "and t.balance is not null and t.trans_date is not null) x where rn_asc = 1 or rn_desc = 1",
      params, rs -> {
        BalanceTxn row = new BalanceTxn(rs.getLong("id"),
          rs.getObject("trans_date", LocalDate.class), rs.getBigDecimal("balance"),
          rs.getBigDecimal("amount"), rs.getString("direction"),
          rs.getString("counterparty_name"), rs.getString("summary"), rs.getString("remark"));
        if (rs.getInt("rn_asc") == 1) {
          first.put(rs.getLong("statement_id"), row);
        }
        if (rs.getInt("rn_desc") == 1) {
          last.put(rs.getLong("statement_id"), row);
        }
      });

    Map<Long, BalanceTxn> max = new HashMap<>();
    jdbc.query("select statement_id, id, trans_date, balance, amount, direction, counterparty_name, "
        + "summary, remark from ("
        + "select t.statement_id, t.id, t.trans_date, t.balance, t.amount, t.direction, "
        + "t.counterparty_name, t.summary, t.remark, "
        + "row_number() over (partition by t.statement_id order by t.balance desc, "
        + "t.trans_date desc, coalesce(t.trans_time, '') desc, (t.seq_no is null), t.seq_no desc, "
        + "t.id desc) as rn "
        + "from bank_statement_transaction t where t.statement_id in (:ids) "
        + "and t.balance is not null and t.trans_date is not null) x where rn = 1",
      params, (RowCallbackHandler) rs -> max.put(rs.getLong("statement_id"),
        new BalanceTxn(rs.getLong("id"), rs.getObject("trans_date", LocalDate.class),
          rs.getBigDecimal("balance"), rs.getBigDecimal("amount"), rs.getString("direction"),
          rs.getString("counterparty_name"), rs.getString("summary"), rs.getString("remark"))));

    Map<Long, Map<LocalDate, BigDecimal>> dayEnd = new HashMap<>();
    jdbc.query("select statement_id, trans_date, balance from ("
        + "select t.statement_id, t.trans_date, t.balance, "
        + "row_number() over (partition by t.statement_id, t.trans_date order by "
        + "coalesce(t.trans_time, '') desc, (t.seq_no is null), t.seq_no desc, t.id desc) as rn "
        + "from bank_statement_transaction t where t.statement_id in (:ids) "
        + "and t.balance is not null and t.trans_date is not null) x where rn = 1",
      params, (RowCallbackHandler) rs -> dayEnd
        .computeIfAbsent(rs.getLong("statement_id"), k -> new LinkedHashMap<>())
        .put(rs.getObject("trans_date", LocalDate.class), rs.getBigDecimal("balance")));

    Map<Long, BalanceStats> merged = new LinkedHashMap<>();
    for (Map.Entry<Long, BalanceStats> entry : result.entrySet()) {
      Long id = entry.getKey();
      merged.put(id, new BalanceStats(first.get(id), last.get(id), max.get(id),
        entry.getValue().withBalanceCount(), dayEnd.getOrDefault(id, Map.of())));
    }
    return merged;
  }

  /**
   * 结息明细：摘要或对方含「结息/利息」，命中行数极少。
   */
  public List<InterestRow> interestRows(List<Long> statementIds) {
    if (statementIds == null || statementIds.isEmpty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource("ids", statementIds);
    return jdbc.query("select t.statement_id, t.id, t.trans_date, t.amount, t.direction, "
      + "t.counterparty_name, t.summary from bank_statement_transaction t "
      + "where t.statement_id in (:ids) and (t.summary like '%结息%' or t.summary like '%利息%' "
      + "or t.counterparty_name like '%结息%' or t.counterparty_name like '%利息%') "
      + "order by (t.trans_date is null), t.trans_date desc, coalesce(t.trans_time, '') desc, "
      + "(t.seq_no is null), t.seq_no desc, t.id desc",
      params, (rs, i) -> new InterestRow(rs.getLong("id"), rs.getLong("statement_id"),
        rs.getObject("trans_date", LocalDate.class), rs.getBigDecimal("amount"),
        rs.getString("direction"), rs.getString("counterparty_name"), rs.getString("summary")));
  }

  // ==================== 往来对手 ====================

  public CounterpartyTotals counterpartyTotals(Scope scope, Long dataOrgId, String holderNorm) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    List<String> conditions = new ArrayList<>();
    conditions.add(scopeCondition("s", scope, params, "s"));
    if (holderNorm != null) {
      conditions.add("s.account_holder_norm = :holderNorm");
      params.addValue("holderNorm", holderNorm);
    }
    String consumer = consumerCondition(dataOrgId, params);
    String hasKey = "coalesce(trim(t.counterparty_name), '') <> ''";
    String flow = "t.direction in ('入', '出')";
    String self = selfTransferB();
    String sql = "select "
      + "count(distinct case when " + flow + " and " + hasKey
      + " then t.counterparty_name_norm end) as cp_groups, "
      + "coalesce(sum(case when coalesce(trim(t.counterparty_name), '') = '' "
      + "then 1 else 0 end), 0) as excluded_blank, "
      + "coalesce(sum(case when " + flow + " then 1 else 0 end), 0) as total_txn, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as total_income, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as total_expense, "
      + "coalesce(sum(case when " + flow + " and " + hasKey + " and " + self
      + " then 1 else 0 end), 0) as self_count, "
      + "coalesce(sum(case when " + flow + " and " + hasKey + " and " + self
      + " then abs(coalesce(t.amount, 0)) else 0 end), 0) as self_amount"
      + FROM + visibleAccountsJoin(scope, holderNorm, params)
      + " where " + String.join(" and ", conditions) + consumer;
    return jdbc.queryForObject(sql, params, (rs, i) -> new CounterpartyTotals(
      rs.getLong("cp_groups"), rs.getLong("excluded_blank"), rs.getLong("total_txn"),
      rs.getBigDecimal("total_income"), rs.getBigDecimal("total_expense"),
      rs.getLong("self_count"), rs.getBigDecimal("self_amount")));
  }

  /**
   * 双向对手分页（入账、出账都有的对手）。
   */
  public List<CounterpartyAggRow> counterpartyRows(Scope scope, Long dataOrgId, String holderNorm,
                                                   int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = counterpartyBase(scope, dataOrgId, holderNorm, params)
      + " group by t.counterparty_name_norm"
      + " having sum(case when t.direction = '入' then 1 else 0 end) > 0"
      + " and sum(case when t.direction = '出' then 1 else 0 end) > 0"
      + " order by (sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end)"
      + " + sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end)) desc,"
      + " t.counterparty_name_norm asc limit :size offset :offset";
    params.addValue("size", size).addValue("offset", offset);
    return jdbc.query(sql, params, (rs, i) -> new CounterpartyAggRow(
      rs.getString("name_key"),
      rs.getString("display_name"),
      rs.getLong("txn_count"),
      rs.getLong("income_count"), rs.getBigDecimal("income_total"),
      rs.getLong("expense_count"), rs.getBigDecimal("expense_total"),
      rs.getObject("last_date", LocalDate.class),
      rs.getLong("statement_count"), rs.getLong("holder_count"),
      rs.getLong("self_count"), rs.getBigDecimal("self_amount")));
  }

  public long counterpartyRowCount(Scope scope, Long dataOrgId, String holderNorm) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) from (" + counterpartyBase(scope, dataOrgId, holderNorm, params)
      + " group by t.counterparty_name_norm"
      + " having sum(case when t.direction = '入' then 1 else 0 end) > 0"
      + " and sum(case when t.direction = '出' then 1 else 0 end) > 0) x";
    return jdbc.queryForObject(sql, params, Long.class);
  }

  private String counterpartyBase(Scope scope, Long dataOrgId, String holderNorm,
                                  MapSqlParameterSource params) {
    List<String> conditions = new ArrayList<>();
    conditions.add(scopeCondition("s", scope, params, "s"));
    conditions.add("t.direction in ('入', '出')");
    conditions.add("coalesce(trim(t.counterparty_name), '') <> ''");
    if (holderNorm != null) {
      conditions.add("s.account_holder_norm = :holderNorm");
      params.addValue("holderNorm", holderNorm);
    }
    return "select t.counterparty_name_norm as name_key, "
      + "min(trim(t.counterparty_name)) as display_name, "
      + "count(*) as txn_count, "
      + "sum(case when t.direction = '入' then 1 else 0 end) as income_count, "
      + "sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end) as income_total, "
      + "sum(case when t.direction = '出' then 1 else 0 end) as expense_count, "
      + "sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end) as expense_total, "
      + "max(t.trans_date) as last_date, count(distinct t.statement_id) as statement_count, "
      + "count(distinct nullif(trim(s.account_holder), '')) as holder_count, "
      + "sum(case when " + selfTransferB() + " then 1 else 0 end) as self_count, "
      + "sum(case when " + selfTransferB() + " then abs(coalesce(t.amount, 0)) else 0 end) as self_amount"
      + FROM + visibleAccountsJoin(scope, holderNorm, params)
      + " where " + String.join(" and ", conditions) + consumerCondition(dataOrgId, params);
  }

  /**
   * 消费型对手排除（集合随风险库重建变化，不能物化进流水）。
   */
  private static String consumerCondition(Long dataOrgId, MapSqlParameterSource params) {
    if (dataOrgId == null) {
      return "";
    }
    params.addValue("dataOrgId", dataOrgId);
    return " and not exists (select 1 from risk_counterparty rc where rc.org_id = :dataOrgId "
      + "and rc.consumer = 1 and rc.name_key = t.counterparty_name_norm)";
  }

  // ==================== 对手明细 ====================

  public CounterpartyDetailTotals counterpartyDetailTotals(Scope scope, String nameKey,
                                                          String holderNorm, String accountDigits,
                                                          LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) as total_count, "
      + "coalesce(sum(case when t.direction = '入' then 1 else 0 end), 0) as income_count, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_total, "
      + "coalesce(sum(case when t.direction = '出' then 1 else 0 end), 0) as expense_count, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_total, "
      + "coalesce(sum(case when " + selfTransferB() + " then 1 else 0 end), 0) as self_count, "
      + "coalesce(sum(case when " + selfTransferB() + " then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as self_amount, min(trim(t.counterparty_name)) as display_name"
      + FROM + visibleAccountsJoin(scope, null, params)
      + " where " + counterpartyDetailWhere(scope, nameKey, holderNorm, accountDigits, from, to, params);
    return jdbc.queryForObject(sql, params, (rs, i) -> new CounterpartyDetailTotals(
      rs.getLong("total_count"), rs.getLong("income_count"), rs.getBigDecimal("income_total"),
      rs.getLong("expense_count"), rs.getBigDecimal("expense_total"),
      rs.getLong("self_count"), rs.getBigDecimal("self_amount"), rs.getString("display_name")));
  }

  public List<CounterpartyTxnRow> counterpartyDetailPage(Scope scope, String nameKey,
                                                         String holderNorm, String accountDigits,
                                                         LocalDate from, LocalDate to,
                                                         int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select t.id, t.statement_id, t.trans_date, t.direction, "
      + "abs(coalesce(t.amount, 0)) as amount, t.summary, s.bank_name, s.account_no, "
      + "s.account_holder, t.counterparty_account, "
      + "(case when " + selfTransferB() + " then 1 else 0 end) as self_transfer"
      + FROM + visibleAccountsJoin(scope, null, params)
      + " where " + counterpartyDetailWhere(scope, nameKey, holderNorm, accountDigits, from, to, params)
      + " order by (t.trans_date is null), t.trans_date desc, t.id desc limit :size offset :offset";
    params.addValue("size", size).addValue("offset", offset);
    return jdbc.query(sql, params, (rs, i) -> new CounterpartyTxnRow(
      rs.getLong("id"), rs.getLong("statement_id"),
      rs.getObject("trans_date", LocalDate.class), rs.getString("direction"),
      rs.getBigDecimal("amount"), rs.getString("summary"), rs.getString("bank_name"),
      rs.getString("account_no"), rs.getString("account_holder"),
      rs.getString("counterparty_account"), rs.getInt("self_transfer") == 1));
  }

  private String counterpartyDetailWhere(Scope scope, String nameKey, String holderNorm,
                                         String accountDigits, LocalDate from, LocalDate to,
                                         MapSqlParameterSource params) {
    List<String> conditions = new ArrayList<>();
    conditions.add(scopeCondition("s", scope, params, "s"));
    conditions.add("t.counterparty_name_norm = :nameKey");
    conditions.add("t.direction in ('入', '出')");
    params.addValue("nameKey", nameKey)
      .addValue("holderNorm", holderNorm)
      .addValue("accountDigits", accountDigits)
      .addValue("from", from)
      .addValue("to", to);
    conditions.add("(:holderNorm is null or s.account_holder_norm = :holderNorm)");
    conditions.add("(:accountDigits is null or s.account_no_digits = :accountDigits)");
    conditions.add("(:from is null or t.trans_date >= :from)");
    conditions.add("(:to is null or t.trans_date <= :to)");
    return String.join(" and ", conditions);
  }

  // ==================== 取现 ====================

  public CashTotals cashTotals(Scope scope, String holderNorm) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String where = " where " + scopeCondition("s", scope, params, "s")
      + holderCondition(holderNorm, params);
    String sql = "select "
      + "coalesce(sum(case when t.cash_flag = 1 then 1 else 0 end), 0) as cnt, "
      + "coalesce(sum(case when t.cash_flag = 1 then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as total_amount, "
      + "coalesce(max(case when t.cash_flag = 1 then abs(coalesce(t.amount, 0)) end), 0) "
      + "as largest_amount, "
      + "min(case when t.cash_flag = 1 then t.trans_date end) as start_date, "
      + "max(case when t.cash_flag = 1 then t.trans_date end) as end_date, "
      + "coalesce(sum(case when t.cash_flag = 2 then 1 else 0 end), 0) as excluded_wallet"
      + FROM + where;
    return jdbc.queryForObject(sql, params, (rs, i) -> new CashTotals(
      rs.getLong("cnt"), rs.getBigDecimal("total_amount"), rs.getBigDecimal("largest_amount"),
      rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class),
      rs.getLong("excluded_wallet")));
  }

  public List<CashItemRow> cashItems(Scope scope, String holderNorm, int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String where = " where " + scopeCondition("s", scope, params, "s")
      + holderCondition(holderNorm, params) + " and t.cash_flag = 1";
    String sql = "select t.id, t.statement_id, t.trans_date, abs(coalesce(t.amount, 0)) as amount, "
      + "coalesce(nullif(trim(t.summary), ''), nullif(trim(t.purpose), ''), "
      + "nullif(trim(t.postscript), ''), trim(t.remark), '') as text, "
      + "t.cash_keywords, s.bank_name, s.account_no, s.account_holder"
      + FROM + where + " order by (t.trans_date is null), t.trans_date desc, t.id desc "
      + "limit :size offset :offset";
    params.addValue("size", size).addValue("offset", offset);
    return jdbc.query(sql, params, (rs, i) -> new CashItemRow(
      rs.getLong("id"), rs.getLong("statement_id"),
      rs.getObject("trans_date", LocalDate.class), rs.getBigDecimal("amount"),
      rs.getString("text"), rs.getString("cash_keywords"), rs.getString("bank_name"),
      rs.getString("account_no"), rs.getString("account_holder")));
  }

  private static String holderCondition(String holderNorm, MapSqlParameterSource params) {
    if (holderNorm == null) {
      return "";
    }
    params.addValue("holderNorm", holderNorm);
    return " and s.account_holder_norm = :holderNorm";
  }

  // ==================== 高频支出 ====================

  public List<FrequentExpenseRow> frequentExpenseRows(Scope scope, String holderNorm,
                                                      int minCount, BigDecimal minAmount,
                                                      int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = frequentExpenseBase(scope, holderNorm, params)
      + " group by t.counterparty_name_norm"
      + " having count(*) > :minCount "
      + "and sum(abs(coalesce(t.amount, 0))) > :minAmount"
      + " order by sum(abs(coalesce(t.amount, 0))) desc, t.counterparty_name_norm asc "
      + "limit :size offset :offset";
    params.addValue("minCount", minCount).addValue("minAmount", minAmount)
      .addValue("size", size).addValue("offset", offset);
    return jdbc.query(sql, params, (rs, i) -> new FrequentExpenseRow(
      rs.getString("name_key"), rs.getString("display_name"),
      rs.getLong("expense_count"), rs.getBigDecimal("expense_total"),
      rs.getObject("last_date", LocalDate.class),
      rs.getLong("statement_count"), rs.getLong("holder_count")));
  }

  /**
   * 命中阈值的对手数与支出金额合计（不受分页影响）。
   */
  public MatchedTotal frequentExpenseMatched(Scope scope, String holderNorm, int minCount,
                                             BigDecimal minAmount) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) as matched_count, coalesce(sum(x.expense_total), 0) as matched_total "
      + "from (" + frequentExpenseBase(scope, holderNorm, params)
      + " group by t.counterparty_name_norm"
      + " having count(*) > :minCount and sum(abs(coalesce(t.amount, 0))) > :minAmount) x";
    params.addValue("minCount", minCount).addValue("minAmount", minAmount);
    return jdbc.queryForObject(sql, params, (rs, i) ->
      new MatchedTotal(rs.getLong("matched_count"), rs.getBigDecimal("matched_total")));
  }

  /**
   * 高频支出的分母与排除数（未套阈值）。
   */
  public FrequentExpenseCounters frequentExpenseCounters(Scope scope, String holderNorm) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String where = " where " + scopeCondition("s", scope, params, "s")
      + holderCondition(holderNorm, params);
    String self = selfTransferB();
    String sql = "select "
      + "coalesce(sum(case when t.direction = '出' then 1 else 0 end), 0) as scanned_expense, "
      + "coalesce(sum(case when t.direction = '出' and coalesce(trim(t.counterparty_name), '') = '' "
      + "then 1 else 0 end), 0) as excluded_blank, "
      + "coalesce(sum(case when t.direction = '出' "
      + "and coalesce(trim(t.counterparty_name), '') <> '' and " + self + " then 1 else 0 end), 0) "
      + "as excluded_self, "
      + "coalesce(sum(case when t.direction = '出' "
      + "and coalesce(trim(t.counterparty_name), '') <> '' and " + self
      + " then abs(coalesce(t.amount, 0)) else 0 end), 0) as excluded_self_amount, "
      + "count(distinct case when t.direction = '出' "
      + "and coalesce(trim(t.counterparty_name), '') <> '' and not " + self
      + " then t.counterparty_name_norm end) as cp_groups"
      + FROM + visibleAccountsJoin(scope, null, params) + where;
    return jdbc.queryForObject(sql, params, (rs, i) -> new FrequentExpenseCounters(
      rs.getLong("scanned_expense"), rs.getLong("excluded_blank"), rs.getLong("excluded_self"),
      rs.getBigDecimal("excluded_self_amount"), rs.getLong("cp_groups")));
  }

  private String frequentExpenseBase(Scope scope, String holderNorm, MapSqlParameterSource params) {
    List<String> conditions = new ArrayList<>();
    conditions.add(scopeCondition("s", scope, params, "s"));
    conditions.add("t.direction = '出'");
    conditions.add("coalesce(trim(t.counterparty_name), '') <> ''");
    conditions.add("not " + selfTransferB());
    if (holderNorm != null) {
      conditions.add("s.account_holder_norm = :holderNorm");
      params.addValue("holderNorm", holderNorm);
    }
    return "select t.counterparty_name_norm as name_key, "
      + "min(trim(t.counterparty_name)) as display_name, "
      + "count(*) as expense_count, sum(abs(coalesce(t.amount, 0))) as expense_total, "
      + "max(t.trans_date) as last_date, count(distinct t.statement_id) as statement_count, "
      + "count(distinct nullif(trim(s.account_holder), '')) as holder_count"
      + FROM + visibleAccountsJoin(scope, null, params) + " where " + String.join(" and ", conditions);
  }

  // ==================== 户名与账户选项 ====================

  public List<HolderOptionRow> accountHolders(Scope scope) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select trim(s.account_holder) as holder, count(*) as statement_count, "
      + "count(distinct coalesce(s.account_no, '')) as account_count from bank_statement s where "
      + scopeCondition("s", scope, params, "s")
      + " and coalesce(trim(s.account_holder), '') <> '' group by trim(s.account_holder) "
      + "order by holder";
    return jdbc.query(sql, params, (rs, i) -> new HolderOptionRow(rs.getString("holder"),
      rs.getLong("statement_count"), rs.getLong("account_count")));
  }

  /**
   * 对手明细筛选用账户选项（按账号数字去重，取 id 最小的一条作展示）。
   */
  public List<AccountOptionRow> accountOptions(Scope scope) {
    if (scope.empty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select s.account_no, s.bank_name, s.account_holder from bank_statement s where "
      + scopeCondition("s", scope, params, "s") + " and coalesce(s.account_no, '') <> '' "
      + "order by s.id";
    return jdbc.query(sql, params, (rs, i) -> new AccountOptionRow(rs.getString("account_no"),
      rs.getString("bank_name"), rs.getString("account_holder")));
  }

  // ==================== 关键词分组 ====================

  /**
   * 参与统计的流水笔数（方向为入/出）。
   */
  public long keywordScanned(Scope scope, String holderExact) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) from bank_statement_transaction t "
      + "join bank_statement s on s.id = t.statement_id where "
      + scopeCondition("s", scope, params, "s") + keywordHolder(holderExact, params)
      + " and t.direction in ('入', '出')";
    return jdbc.queryForObject(sql, params, Long.class);
  }

  /**
   * 单分组的命中笔数、命中金额与各关键词命中数/金额（一次扫描）。
   */
  public KeywordAgg keywordAggregate(Scope scope, String holderExact, List<String> keywords,
                                     boolean allowIncome, boolean allowExpense, boolean useRemark,
                                     boolean useSummary) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    List<String> expressions = keywordExpressions(keywords, useRemark, useSummary, params);
    if (expressions.isEmpty()) {
      return new KeywordAgg(0, BigDecimal.ZERO, keywords.stream()
        .map(k -> new KeywordCount(k, 0, BigDecimal.ZERO)).toList());
    }
    StringBuilder perKeyword = new StringBuilder();
    for (int i = 0; i < expressions.size(); i++) {
      perKeyword.append(", coalesce(sum(case when ").append(expressions.get(i))
        .append(" then 1 else 0 end), 0) as kw").append(i).append("_count")
        .append(", coalesce(sum(case when ").append(expressions.get(i))
        .append(" then abs(coalesce(t.amount, 0)) else 0 end), 0) as kw").append(i).append("_amount");
    }
    String sql = "select count(*) as matched_count, "
      + "coalesce(sum(abs(coalesce(t.amount, 0))), 0) as hit_amount"
      + perKeyword
      + FROM + " where " + scopeCondition("s", scope, params, "s")
      + keywordHolder(holderExact, params)
      + " and t.direction in ('入', '出')"
      + keywordDirection(allowIncome, allowExpense)
      + " and " + anyMatch(expressions);
    return jdbc.queryForObject(sql, params, (rs, i) -> {
      List<KeywordCount> counts = new ArrayList<>();
      for (int k = 0; k < expressions.size(); k++) {
        counts.add(new KeywordCount(keywords.get(k), rs.getLong("kw" + k + "_count"),
          rs.getBigDecimal("kw" + k + "_amount")));
      }
      return new KeywordAgg(rs.getLong("matched_count"), rs.getBigDecimal("hit_amount"), counts);
    });
  }

  /**
   * 单分组的按月统计（仅入账，与原逻辑一致），含各关键词的月度命中。
   */
  public List<KeywordMonthRow> keywordMonthly(Scope scope, String holderExact, List<String> keywords,
                                              boolean useRemark, boolean useSummary) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    List<String> expressions = keywordExpressions(keywords, useRemark, useSummary, params);
    if (expressions.isEmpty()) {
      return List.of();
    }
    StringBuilder perKeyword = new StringBuilder();
    for (int i = 0; i < expressions.size(); i++) {
      perKeyword.append(", coalesce(sum(case when ").append(expressions.get(i))
        .append(" then 1 else 0 end), 0) as kw").append(i).append("_count")
        .append(", coalesce(sum(case when ").append(expressions.get(i))
        .append(" then abs(coalesce(t.amount, 0)) else 0 end), 0) as kw").append(i).append("_amount");
    }
    String sql = "select date_format(t.trans_date, '%Y-%m') as ym, count(*) as txn_count, "
      + "coalesce(sum(abs(coalesce(t.amount, 0))), 0) as income_amount"
      + perKeyword
      + FROM + " where " + scopeCondition("s", scope, params, "s")
      + keywordHolder(holderExact, params)
      + " and t.direction = '入' and t.trans_date is not null and " + anyMatch(expressions)
      + " group by ym order by ym";
    return jdbc.query(sql, params, (rs, i) -> {
      List<KeywordCount> counts = new ArrayList<>();
      for (int k = 0; k < expressions.size(); k++) {
        counts.add(new KeywordCount(keywords.get(k), rs.getLong("kw" + k + "_count"),
          rs.getBigDecimal("kw" + k + "_amount")));
      }
      return new KeywordMonthRow(rs.getString("ym"), rs.getLong("txn_count"),
        rs.getBigDecimal("income_amount"), counts);
    });
  }

  /**
   * 单分组的命中明细分页（排序：交易日期倒序，同日按时间、id 倒序）。
   */
  public List<KeywordTxnRow> keywordDetails(Scope scope, String holderExact, List<String> keywords,
                                            boolean allowIncome, boolean allowExpense,
                                            boolean useRemark, boolean useSummary,
                                            int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    List<String> expressions = keywordExpressions(keywords, useRemark, useSummary, params);
    if (expressions.isEmpty()) {
      return List.of();
    }
    String sql = "select t.id, t.statement_id, t.trans_date, t.direction, "
      + "abs(coalesce(t.amount, 0)) as amount, t.counterparty_name, t.summary, t.remark, "
      + "s.bank_name, s.account_no, s.account_holder"
      + FROM + " where " + scopeCondition("s", scope, params, "s")
      + keywordHolder(holderExact, params)
      + " and t.direction in ('入', '出')"
      + keywordDirection(allowIncome, allowExpense)
      + " and " + anyMatch(expressions)
      + " order by (t.trans_date is null), t.trans_date desc, coalesce(t.trans_time, '') desc, "
      + "t.id desc limit :size offset :offset";
    params.addValue("size", size).addValue("offset", offset);
    return jdbc.query(sql, params, (rs, i) -> new KeywordTxnRow(
      rs.getLong("id"), rs.getLong("statement_id"),
      rs.getObject("trans_date", LocalDate.class), rs.getString("direction"),
      rs.getBigDecimal("amount"), rs.getString("counterparty_name"), rs.getString("summary"),
      rs.getString("remark"), rs.getString("bank_name"), rs.getString("account_no"),
      rs.getString("account_holder")));
  }

  private static String keywordHolder(String holderExact, MapSqlParameterSource params) {
    if (holderExact == null || holderExact.isEmpty()) {
      return "";
    }
    params.addValue("holder", holderExact);
    return " and s.account_holder = :holder";
  }

  private static String keywordDirection(boolean allowIncome, boolean allowExpense) {
    if (allowIncome && allowExpense) {
      return "";
    }
    return allowIncome ? " and t.direction = '入'" : " and t.direction = '出'";
  }

  /**
   * 关键词命中条件（每个关键词一条表达式，字段可配：备注/摘要）。
   * 与 Java 的 contains 语义一致（LIKE 通配符已转义）；没有可用字段时返回空列表，即永不命中。
   */
  private static List<String> keywordExpressions(List<String> keywords, boolean useRemark,
                                                 boolean useSummary,
                                                 MapSqlParameterSource params) {
    List<String> expressions = new ArrayList<>();
    if (!useRemark && !useSummary) {
      return expressions;
    }
    for (int i = 0; i < keywords.size(); i++) {
      String param = "kw" + i;
      params.addValue(param, escapeLike(keywords.get(i).toLowerCase()));
      List<String> columns = new ArrayList<>();
      if (useRemark) {
        columns.add("lower(coalesce(t.remark, '')) like concat('%', :" + param + ", '%')");
      }
      if (useSummary) {
        columns.add("lower(coalesce(t.summary, '')) like concat('%', :" + param + ", '%')");
      }
      expressions.add("(" + String.join(" or ", columns) + ")");
    }
    return expressions;
  }

  private static String anyMatch(List<String> expressions) {
    return "(" + String.join(" or ", expressions) + ")";
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  // ==================== 结果记录 ====================

  public record DashboardData(DashboardTotals totals, List<DailyPointRow> daily,
                              List<CategoryRow> categories, List<CategoryRow> counterparties,
                              List<LargeTxnRow> large) {
  }

  public record DashboardTotals(long totalCount, BigDecimal totalIncome, BigDecimal totalExpense,
                                long todayCount, long anomalyCount, BigDecimal totalAbs) {
  }

  public record DailyPointRow(LocalDate date, BigDecimal income, BigDecimal expense) {
  }

  public record CategoryRow(String name, BigDecimal amount) {
  }

  public record LargeTxnRow(Long id, Long statementId, LocalDate transDate, BigDecimal amount,
                            String counterpartyName, String summary) {
  }

  public record StatementRow(Long id, String bankName, String bankCode, String accountNo,
                             String accountHolder, LocalDate startDate, LocalDate endDate,
                             Integer transactionCount, BigDecimal totalIncome,
                             BigDecimal totalExpense) {
  }

  public record HolderTotals(long totalCount, long selfCount, BigDecimal selfAmount,
                             long incomeCount, long expenseCount,
                             BigDecimal totalIncome, BigDecimal totalExpense) {
  }

  public record MonthlyRow(String month, long count, BigDecimal income, BigDecimal expense) {
  }

  public record BalanceTxn(Long id, LocalDate transDate, BigDecimal balance, BigDecimal amount,
                           String direction, String counterpartyName, String summary,
                           String remark) {
  }

  public record BalanceStats(BalanceTxn first, BalanceTxn last, BalanceTxn max,
                             long withBalanceCount, Map<LocalDate, BigDecimal> dayEndBalances) {
  }

  public record InterestRow(Long id, Long statementId, LocalDate transDate, BigDecimal amount,
                            String direction, String counterpartyName, String summary) {
  }

  public record CounterpartyAggRow(String nameKey, String displayName, long txnCount,
                                   long incomeCount, BigDecimal incomeTotal,
                                   long expenseCount, BigDecimal expenseTotal,
                                   LocalDate lastDate, long statementCount, long holderCount,
                                   long selfCount, BigDecimal selfAmount) {
  }

  public record CounterpartyTotals(long groups, long excludedBlank, long totalTxn,
                                   BigDecimal totalIncome, BigDecimal totalExpense,
                                   long selfCount, BigDecimal selfAmount) {
  }

  public record CounterpartyDetailTotals(long totalCount, long incomeCount, BigDecimal incomeTotal,
                                         long expenseCount, BigDecimal expenseTotal,
                                         long selfCount, BigDecimal selfAmount,
                                         String displayName) {
  }

  public record CounterpartyTxnRow(Long id, Long statementId, LocalDate transDate, String direction,
                                   BigDecimal amount, String summary, String bankName,
                                   String accountNo, String accountHolder,
                                   String counterpartyAccount, boolean selfTransfer) {
  }

  public record CashTotals(long count, BigDecimal totalAmount, BigDecimal largestAmount,
                           LocalDate startDate, LocalDate endDate, long excludedWalletCount) {
  }

  public record CashItemRow(Long id, Long statementId, LocalDate transDate, BigDecimal amount,
                            String text, String cashKeywords, String bankName, String accountNo,
                            String accountHolder) {
  }

  public record FrequentExpenseRow(String nameKey, String displayName, long expenseCount,
                                   BigDecimal expenseTotal, LocalDate lastDate,
                                   long statementCount, long holderCount) {
  }

  public record FrequentExpenseCounters(long scannedExpense, long excludedBlank, long excludedSelf,
                                        BigDecimal excludedSelfAmount, long groups) {
  }

  public record MatchedTotal(long count, BigDecimal total) {
  }

  public record HolderOptionRow(String holder, long statementCount, long accountCount) {
  }

  public record AccountOptionRow(String accountNo, String bankName, String accountHolder) {
  }

  public record KeywordAgg(long matchedCount, BigDecimal hitAmount, List<KeywordCount> perKeyword) {
  }

  public record KeywordCount(String keyword, long count, BigDecimal amount) {
  }

  public record KeywordMonthRow(String month, long count, BigDecimal amount,
                                List<KeywordCount> perKeyword) {
  }

  public record KeywordTxnRow(Long id, Long statementId, LocalDate transDate, String direction,
                              BigDecimal amount, String counterpartyName, String summary,
                              String remark, String bankName, String accountNo,
                              String accountHolder) {
  }
}
