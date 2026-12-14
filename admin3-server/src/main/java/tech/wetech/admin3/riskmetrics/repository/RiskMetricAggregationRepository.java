package tech.wetech.admin3.riskmetrics.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.ocrApi.service.AnalysisScopeService.Scope;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 风控指标的库内聚合查询。
 *
 * <p>所有方法只返回聚合行或分页明细，明细永不整体进入 JVM；
 * 可见范围以 SQL 片段下推（JOIN 流水表头），与现有分析接口口径一致。
 */
@Repository
public class RiskMetricAggregationRepository {

  private static final String FROM =
    " from bank_statement_transaction t join bank_statement s on s.id = t.statement_id ";

  private static final String SELF =
    "(coalesce(s.account_holder_norm, '') <> '' "
      + "and t.counterparty_name_norm = s.account_holder_norm)";

  private final NamedParameterJdbcTemplate jdbc;

  public RiskMetricAggregationRepository(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  // ==================== 公共条件 ====================

  private static String scopeCondition(String alias, Scope scope, MapSqlParameterSource params) {
    List<String> parts = new ArrayList<>();
    if (!scope.orgIds().isEmpty()) {
      parts.add("coalesce(" + alias + ".org_id, 1) in (:orgIds)");
      params.addValue("orgIds", scope.orgIds());
    }
    if (!scope.sharedIds().isEmpty()) {
      parts.add(alias + ".id in (:sharedIds)");
      params.addValue("sharedIds", scope.sharedIds());
    }
    return "(" + String.join(" or ", parts) + ")";
  }

  /**
   * 可见范围 + 户名 + 区间（+ 可选额外条件）的 where 片段。
   */
  private static String where(Scope scope, String holderNorm, MapSqlParameterSource params,
                              String... extra) {
    List<String> conditions = new ArrayList<>();
    conditions.add(scopeCondition("s", scope, params));
    if (holderNorm != null) {
      conditions.add("s.account_holder_norm = :holderNorm");
      params.addValue("holderNorm", holderNorm);
    }
    for (String item : extra) {
      if (item != null && !item.isBlank()) {
        conditions.add(item);
      }
    }
    return " where " + String.join(" and ", conditions);
  }

  private static String range(MapSqlParameterSource params, LocalDate from, LocalDate to) {
    params.addValue("from", from).addValue("to", to);
    return "t.trans_date between :from and :to";
  }

  // ==================== 总量 ====================

  public Totals totals(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                       BigDecimal largeThreshold, BigDecimal integralBase,
                       BigDecimal integralMinAmount, int nightStart, int nightEnd) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("large", largeThreshold).addValue("integralBase", integralBase)
      .addValue("integralMinAmount", integralMinAmount)
      .addValue("nightStart", nightStart).addValue("nightEnd", nightEnd);
    String sql = "select count(*) as total_count, "
      + "coalesce(sum(case when t.direction = '入' then 1 else 0 end), 0) as income_count, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_amount, "
      + "coalesce(sum(case when t.direction = '出' then 1 else 0 end), 0) as expense_count, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_amount, "
      + "coalesce(sum(case when t.direction = '入' and abs(coalesce(t.amount, 0)) >= :large "
      + "then 1 else 0 end), 0) as large_income_count, "
      + "coalesce(sum(case when t.direction = '入' and abs(coalesce(t.amount, 0)) >= :large "
      + "then abs(coalesce(t.amount, 0)) else 0 end), 0) as large_income_amount, "
      + "coalesce(sum(case when t.direction = '出' and abs(coalesce(t.amount, 0)) >= :large "
      + "then 1 else 0 end), 0) as large_expense_count, "
      + "coalesce(sum(case when t.direction = '出' and abs(coalesce(t.amount, 0)) >= :large "
      + "then abs(coalesce(t.amount, 0)) else 0 end), 0) as large_expense_amount, "
      + "coalesce(sum(case when abs(coalesce(t.amount, 0)) >= :integralMinAmount "
      + "and mod(abs(coalesce(t.amount, 0)), :integralBase) = 0 then 1 else 0 end), 0) "
      + "as integral_count, "
      + "coalesce(sum(case when abs(coalesce(t.amount, 0)) >= :integralMinAmount "
      + "and mod(abs(coalesce(t.amount, 0)), :integralBase) = 0 then abs(coalesce(t.amount, 0)) "
      + "else 0 end), 0) as integral_amount, "
      + "coalesce(sum(case when hour(t.trans_time) >= :nightStart "
      + "or hour(t.trans_time) < :nightEnd then 1 else 0 end), 0) as night_count, "
      + "coalesce(sum(case when hour(t.trans_time) >= :nightStart "
      + "or hour(t.trans_time) < :nightEnd then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as night_amount, "
      + "coalesce(sum(case when t.summary_category = '手续费' "
      + "or lower(coalesce(t.summary, '')) like '%手续费%' "
      + "or lower(coalesce(t.summary, '')) like '%服务费%' then 1 else 0 end), 0) as fee_count, "
      + "coalesce(sum(case when t.summary_category = '手续费' "
      + "or lower(coalesce(t.summary, '')) like '%手续费%' "
      + "or lower(coalesce(t.summary, '')) like '%服务费%' "
      + "then abs(coalesce(t.amount, 0)) else 0 end), 0) as fee_amount, "
      + "coalesce(sum(case when t.summary_category = '工资' "
      + "and t.direction = '入' then 1 else 0 end), 0) as wage_count, "
      + "coalesce(sum(case when t.summary_category = '工资' "
      + "and t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) as wage_amount, "
      + "coalesce(sum(case when t.summary like '%结息%' or t.summary like '%利息%' "
      + "then 1 else 0 end), 0) as interest_count, "
      + "coalesce(sum(case when t.summary like '%结息%' or t.summary like '%利息%' "
      + "then abs(coalesce(t.amount, 0)) else 0 end), 0) as interest_amount, "
      + "coalesce(sum(case when coalesce(trim(t.counterparty_name), '') = '' "
      + "then 1 else 0 end), 0) as blank_cp_count, "
      + "coalesce(sum(case when coalesce(trim(t.summary), '') = '' "
      + "and coalesce(trim(t.purpose), '') = '' and coalesce(trim(t.postscript), '') = '' "
      + "and coalesce(trim(t.remark), '') = '' then 1 else 0 end), 0) as blank_desc_count, "
      + "coalesce(sum(case when " + SELF + " then 1 else 0 end), 0) as self_count, "
      + "coalesce(sum(case when " + SELF + " then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as self_amount, "
      // 字段缺失计数与总量同一次扫描得出，避免数据质量指标再扫一遍全区间
      + "coalesce(sum(case when t.trans_date is null then 1 else 0 end), 0) as null_date_count, "
      + "coalesce(sum(case when t.balance is null then 1 else 0 end), 0) as null_balance_count, "
      + "coalesce(sum(case when coalesce(trim(t.trans_time), '') = '' then 1 else 0 end), 0) "
      + "as null_time_count, "
      + "min(t.trans_date) as first_date, max(t.trans_date) as last_date"
      + FROM + where(scope, holderNorm, params, range(params, from, to));
    return jdbc.queryForObject(sql, params, (rs, i) -> new Totals(
      rs.getLong("total_count"), rs.getLong("income_count"), rs.getBigDecimal("income_amount"),
      rs.getLong("expense_count"), rs.getBigDecimal("expense_amount"),
      rs.getLong("large_income_count"), rs.getBigDecimal("large_income_amount"),
      rs.getLong("large_expense_count"), rs.getBigDecimal("large_expense_amount"),
      rs.getLong("integral_count"), rs.getBigDecimal("integral_amount"),
      rs.getLong("night_count"), rs.getBigDecimal("night_amount"),
      rs.getLong("fee_count"), rs.getBigDecimal("fee_amount"),
      rs.getLong("wage_count"), rs.getBigDecimal("wage_amount"),
      rs.getLong("interest_count"), rs.getBigDecimal("interest_amount"),
      rs.getLong("blank_cp_count"), rs.getLong("blank_desc_count"),
      rs.getLong("self_count"), rs.getBigDecimal("self_amount"),
      rs.getLong("null_date_count"), rs.getLong("null_balance_count"),
      rs.getLong("null_time_count"),
      rs.getObject("first_date", LocalDate.class), rs.getObject("last_date", LocalDate.class)));
  }

  // ==================== 月度 ====================

  public List<MonthlyRow> monthly(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                  int nightStart, int nightEnd) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("nightStart", nightStart).addValue("nightEnd", nightEnd);
    String sql = "select date_format(t.trans_date, '%Y-%m') as ym, count(*) as txn_count, "
      + "coalesce(sum(case when t.direction = '入' then 1 else 0 end), 0) as income_count, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_amount, "
      + "coalesce(sum(case when t.direction = '出' then 1 else 0 end), 0) as expense_count, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_amount, "
      + "coalesce(sum(case when t.summary_category = '工资' and t.direction = '入' "
      + "then abs(coalesce(t.amount, 0)) else 0 end), 0) as wage_amount, "
      + "coalesce(sum(case when hour(t.trans_time) >= :nightStart "
      + "or hour(t.trans_time) < :nightEnd then 1 else 0 end), 0) as night_count"
      + FROM + where(scope, holderNorm, params, range(params, from, to), "t.trans_date is not null")
      + " group by ym order by ym";
    return jdbc.query(sql, params, (rs, i) -> new MonthlyRow(
      rs.getString("ym"), rs.getLong("txn_count"), rs.getLong("income_count"),
      rs.getBigDecimal("income_amount"), rs.getLong("expense_count"),
      rs.getBigDecimal("expense_amount"), rs.getBigDecimal("wage_amount"),
      rs.getLong("night_count")));
  }

  // ==================== 对手 ====================

  /**
   * 对手聚合：一次分组扫描同时返回对手行与去重对手总数。
   *
   * <p>资方标记与关联关系原来是对每个对手各跑一次相关子查询，现改为轻量独立查询后在
   * Java 侧合并，分组主查询只保留聚合，避免按对手数放大的重复扫描。
   */
  public CounterpartyPage counterparties(Scope scope, Long dataOrgId, String holderNorm,
                                         LocalDate from, LocalDate to, int limit) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("dataOrgId", dataOrgId).addValue("limit", limit);
    String sql = "select g.*, count(*) over () as total_count from ("
      + "select t.counterparty_name_norm as name_key, "
      + "min(trim(t.counterparty_name)) as display_name, "
      + "max(rc.category) as category, "
      + "coalesce(sum(case when t.direction = '入' then 1 else 0 end), 0) as income_count, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_amount, "
      + "coalesce(sum(case when t.direction = '出' then 1 else 0 end), 0) as expense_count, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_amount, min(t.trans_date) as first_date, max(t.trans_date) as last_date, "
      + "count(distinct t.statement_id) as statement_count"
      + FROM + " left join risk_counterparty rc on rc.org_id = :dataOrgId "
      + "and rc.name_key = t.counterparty_name_norm"
      + where(scope, holderNorm, params, range(params, from, to),
      "t.direction in ('入', '出')", "coalesce(trim(t.counterparty_name), '') <> ''",
      "not " + SELF)
      + " group by t.counterparty_name_norm) g"
      + " order by (g.income_amount + g.expense_amount) desc, g.name_key asc limit :limit";
    List<CounterpartyRow> rows = new ArrayList<>();
    long[] total = {0};
    jdbc.query(sql, params, rs -> {
      if (rows.isEmpty()) {
        total[0] = rs.getLong("total_count");
      }
      rows.add(new CounterpartyRow(rs.getString("name_key"), rs.getString("display_name"),
        rs.getString("category"), rs.getLong("income_count"), rs.getBigDecimal("income_amount"),
        rs.getLong("expense_count"), rs.getBigDecimal("expense_amount"),
        rs.getObject("first_date", LocalDate.class), rs.getObject("last_date", LocalDate.class),
        rs.getLong("statement_count")));
    });
    return new CounterpartyPage(rows, total[0]);
  }

  /**
   * 指定户名下发生过收支往来的对手分类清单。
   *
   * <p>交易笔数与收付金额均按该户名口径从流水实时聚合，分类仍取组织级对手主数据；
   * 分类筛选与名称搜索下推 SQL，服务端分页。
   */
  public HolderCategoryPage holderCategories(Scope scope, Long dataOrgId, String holderNorm,
                                             String category, String keyword, int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("dataOrgId", dataOrgId).addValue("size", size).addValue("offset", offset);
    List<String> extra = new ArrayList<>();
    extra.add("t.direction in ('入', '出')");
    extra.add("coalesce(trim(t.counterparty_name), '') <> ''");
    extra.add("not " + SELF);
    if (category != null && !category.isBlank()) {
      if ("OTHER".equals(category)) {
        extra.add("(rc.category = 'OTHER' or rc.category is null or rc.category = '')");
      } else {
        extra.add("rc.category = :category");
        params.addValue("category", category);
      }
    }
    if (keyword != null && !keyword.isBlank()) {
      extra.add("t.counterparty_name_norm like :keyword");
      params.addValue("keyword", "%" + escapeLike(keyword) + "%");
    }
    String sql = "select g.*, count(*) over () as total_count from ("
      + "select t.counterparty_name_norm as name_key, "
      + "min(trim(t.counterparty_name)) as display_name, "
      + "max(rc.category) as category, "
      + "max(rc.category_source) as category_source, "
      + "count(*) as txn_count, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_total, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_total"
      + FROM + " left join risk_counterparty rc on rc.org_id = :dataOrgId "
      + "and rc.name_key = t.counterparty_name_norm"
      + where(scope, holderNorm, params, extra.toArray(new String[0]))
      + " group by t.counterparty_name_norm) g"
      + " order by g.txn_count desc, g.name_key asc limit :size offset :offset";
    List<HolderCategoryRow> rows = new ArrayList<>();
    long[] total = {0};
    jdbc.query(sql, params, rs -> {
      if (rows.isEmpty()) {
        total[0] = rs.getLong("total_count");
      }
      rows.add(new HolderCategoryRow(rs.getString("name_key"), rs.getString("display_name"),
        rs.getString("category"), rs.getString("category_source"), rs.getInt("txn_count"),
        rs.getBigDecimal("income_total"), rs.getBigDecimal("expense_total")));
    });
    return new HolderCategoryPage(rows, total[0]);
  }

  /**
   * 命中外部出资方（FUNDER 标签）的对手名集合，用于在对手聚合结果上打标。
   */
  public Set<String> funderCounterpartyKeys() {
    return new LinkedHashSet<>(jdbc.queryForList(
      "select distinct l.subject_key from risk_tag_link l "
        + "join risk_tag rt on rt.id = l.tag_id "
        + "where rt.code = 'FUNDER' and l.subject_type = 'COUNTERPARTY'",
      new MapSqlParameterSource(), String.class));
  }

  // ==================== 网贷 ====================

  public List<LendingRow> lending(Scope scope, String holderNorm, LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select date_format(m.trans_date, '%Y-%m') as ym, m.platform_name, m.direction, "
      + "coalesce(sum(abs(coalesce(m.amount, 0))), 0) as amount, count(*) as txn_count, "
      + "min(m.trans_date) as first_date "
      + "from lending_transaction_match m join bank_statement s on s.id = m.statement_id"
      + where(scope, holderNorm, params, "m.trans_date between :from and :to")
      + " group by ym, m.platform_name, m.direction order by ym, m.platform_name";
    params.addValue("from", from).addValue("to", to);
    return jdbc.query(sql, params, (rs, i) -> new LendingRow(
      rs.getString("ym"), rs.getString("platform_name"), rs.getString("direction"),
      rs.getBigDecimal("amount"), rs.getLong("txn_count"),
      rs.getObject("first_date", LocalDate.class)));
  }

  /**
   * 以贷养贷：借款到账后 7 日内出现 ≥ 2 个不同平台的还款。
   */
  public long lendingRefinanceCount(Scope scope, String holderNorm, LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) from lending_transaction_match m "
      + "join bank_statement s on s.id = m.statement_id "
      + where(scope, holderNorm, params, "m.trans_date between :from and :to",
      "m.direction = '入'")
      + " and (select count(distinct r.platform_id) from lending_transaction_match r "
      + "where r.statement_id = m.statement_id and r.direction = '出' "
      + "and r.trans_date between m.trans_date and date_add(m.trans_date, interval 7 day)) >= 2";
    params.addValue("from", from).addValue("to", to);
    Long count = jdbc.queryForObject(sql, params, Long.class);
    return count == null ? 0 : count;
  }

  // ==================== 快进快出 / 归集分拆 ====================

  public FastSummary fastSummary(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                 BigDecimal largeThreshold, BigDecimal ratio, int days) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("large", largeThreshold).addValue("ratio", ratio).addValue("days", days);
    String sql = "select count(*) as hit_count, coalesce(sum(x.amount), 0) as hit_amount, "
      + "coalesce(avg(datediff(x.first_out, x.trans_date)), 0) as avg_days from ("
      + "select t.id, t.trans_date, abs(coalesce(t.amount, 0)) as amount, "
      + "(select min(o.trans_date) from bank_statement_transaction o "
      + "where o.statement_id = t.statement_id and o.direction = '出' "
      + "and o.trans_date between t.trans_date and date_add(t.trans_date, interval :days day)) "
      + "as first_out, "
      + "(select coalesce(sum(abs(o.amount)), 0) from bank_statement_transaction o "
      + "where o.statement_id = t.statement_id and o.direction = '出' "
      + "and o.trans_date between t.trans_date and date_add(t.trans_date, interval :days day)) "
      + "as out_amount"
      + FROM + where(scope, holderNorm, params, range(params, from, to),
      "t.direction = '入'", "t.amount >= :large")
      + ") x where x.out_amount >= x.amount * :ratio";
    return jdbc.queryForObject(sql, params, (rs, i) -> new FastSummary(
      rs.getLong("hit_count"), rs.getBigDecimal("hit_amount"),
      rs.getBigDecimal("avg_days")));
  }

  public List<FastHit> fastHits(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                               BigDecimal largeThreshold, BigDecimal ratio, int days,
                               int size, int offset) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("large", largeThreshold).addValue("ratio", ratio).addValue("days", days)
      .addValue("size", size).addValue("offset", offset);
    String sql = "select x.id, x.statement_id, x.trans_date, x.amount, x.out_amount, x.first_out "
      + "from (select t.id, t.statement_id, t.trans_date, abs(coalesce(t.amount, 0)) as amount, "
      + "(select min(o.trans_date) from bank_statement_transaction o "
      + "where o.statement_id = t.statement_id and o.direction = '出' "
      + "and o.trans_date between t.trans_date and date_add(t.trans_date, interval :days day)) "
      + "as first_out, "
      + "(select coalesce(sum(abs(o.amount)), 0) from bank_statement_transaction o "
      + "where o.statement_id = t.statement_id and o.direction = '出' "
      + "and o.trans_date between t.trans_date and date_add(t.trans_date, interval :days day)) "
      + "as out_amount"
      + FROM + where(scope, holderNorm, params, range(params, from, to),
      "t.direction = '入'", "t.amount >= :large")
      + ") x where x.out_amount >= x.amount * :ratio "
      + "order by x.trans_date desc, x.id desc limit :size offset :offset";
    return jdbc.query(sql, params, (rs, i) -> new FastHit(
      rs.getLong("id"), rs.getLong("statement_id"),
      rs.getObject("trans_date", LocalDate.class), rs.getBigDecimal("amount"),
      rs.getBigDecimal("out_amount"), rs.getObject("first_out", LocalDate.class)));
  }

  /**
   * 分散转入集中转出、集中转入分散转出命中数：同一遍扫描分别按方向计算。
   *
   * <p>窗口内子查询用 case 按方向短路，保证与两次单方向查询的工作量相当，但只扫一遍主表。
   */
  public PoolingCounts poolingCounts(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                     BigDecimal largeThreshold, BigDecimal ratio, int windowDays) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("large", largeThreshold).addValue("ratio", ratio)
      .addValue("window", windowDays);
    String sql = "select "
      + "coalesce(sum(case when x.direction = '出' and x.in_count >= 3 "
      + "and x.in_amount >= x.amount * :ratio then 1 else 0 end), 0) as outflow_count, "
      + "coalesce(sum(case when x.direction = '入' and x.out_count >= 3 "
      + "and x.out_amount >= x.amount * :ratio then 1 else 0 end), 0) as inflow_count from ("
      + "select t.direction, abs(coalesce(t.amount, 0)) as amount, "
      + "(case when t.direction = '出' then (select count(distinct w.counterparty_name_norm) "
      + "from bank_statement_transaction w where w.statement_id = t.statement_id "
      + "and w.direction = '入' and w.trans_date between date_sub(t.trans_date, "
      + "interval :window day) and t.trans_date "
      + "and coalesce(trim(w.counterparty_name), '') <> '') else 0 end) as in_count, "
      + "(case when t.direction = '出' then (select coalesce(sum(abs(w.amount)), 0) "
      + "from bank_statement_transaction w where w.statement_id = t.statement_id "
      + "and w.direction = '入' and w.trans_date between date_sub(t.trans_date, "
      + "interval :window day) and t.trans_date "
      + "and coalesce(trim(w.counterparty_name), '') <> '') else 0 end) as in_amount, "
      + "(case when t.direction = '入' then (select count(distinct w.counterparty_name_norm) "
      + "from bank_statement_transaction w where w.statement_id = t.statement_id "
      + "and w.direction = '出' and w.trans_date between t.trans_date and date_add(t.trans_date, "
      + "interval :window day) and coalesce(trim(w.counterparty_name), '') <> '') else 0 end) "
      + "as out_count, "
      + "(case when t.direction = '入' then (select coalesce(sum(abs(w.amount)), 0) "
      + "from bank_statement_transaction w where w.statement_id = t.statement_id "
      + "and w.direction = '出' and w.trans_date between t.trans_date and date_add(t.trans_date, "
      + "interval :window day) and coalesce(trim(w.counterparty_name), '') <> '') else 0 end) "
      + "as out_amount"
      + FROM + where(scope, holderNorm, params, range(params, from, to),
      "t.direction in ('入', '出')", "abs(coalesce(t.amount, 0)) >= :large")
      + ") x";
    return jdbc.queryForObject(sql, params, (rs, i) -> new PoolingCounts(
      rs.getLong("outflow_count"), rs.getLong("inflow_count")));
  }

  /**
   * 取现汇总：仅统计 cash_flag=1 的支出。
   */
  public DebtRow cashTotals(Scope scope, String holderNorm, LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) as cnt, coalesce(sum(abs(coalesce(t.amount, 0))), 0) as amount"
      + FROM + where(scope, holderNorm, params, range(params, from, to), "t.cash_flag = 1");
    return jdbc.queryForObject(sql, params, (rs, i) -> new DebtRow(
      rs.getLong("cnt"), rs.getBigDecimal("amount")));
  }

  /**
   * 大额取现后 7 日内出现入账（取现去向）。
   */
  public long cashFollowUpCount(Scope scope, String holderNorm, LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select count(*) from bank_statement_transaction t join bank_statement s "
      + "on s.id = t.statement_id" + where(scope, holderNorm, params,
      "t.trans_date between :from and :to", "t.cash_flag = 1")
      + " and exists (select 1 from bank_statement_transaction i "
      + "where i.statement_id = t.statement_id and i.direction = '入' "
      + "and i.trans_date between t.trans_date and date_add(t.trans_date, interval 7 day))";
    params.addValue("from", from).addValue("to", to);
    Long count = jdbc.queryForObject(sql, params, Long.class);
    return count == null ? 0 : count;
  }

  /**
   * 资金回流：支出后 7 日内同一对手近额入账。
   */
  public long returnFlowCount(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                              BigDecimal largeThreshold) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("large", largeThreshold);
    String sql = "select count(*) from bank_statement_transaction t join bank_statement s "
      + "on s.id = t.statement_id" + where(scope, holderNorm, params,
      "t.trans_date between :from and :to", "t.direction = '出'", "t.amount <= -:large")
      + " and exists (select 1 from bank_statement_transaction i "
      + "where i.statement_id = t.statement_id and i.direction = '入' "
      + "and i.counterparty_name_norm = t.counterparty_name_norm "
      + "and i.trans_date between t.trans_date and date_add(t.trans_date, interval 7 day) "
      + "and abs(i.amount) >= abs(t.amount) * 0.9)";
    params.addValue("from", from).addValue("to", to);
    Long count = jdbc.queryForObject(sql, params, Long.class);
    return count == null ? 0 : count;
  }

  // ==================== 关联方 ====================

  public List<RelatedFlowRow> relatedFlows(Scope scope, Long dataOrgId, String holderNorm,
                                           LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("dataOrgId", dataOrgId);
    String sql = "select rp.relation_type, rp.party_name, "
      + "coalesce(sum(case when t.direction = '入' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as income_amount, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as expense_amount, count(*) as txn_count"
      + FROM + " join related_party rp on rp.org_id = :dataOrgId "
      + "and rp.subject_holder_norm = s.account_holder_norm "
      + "and rp.party_name_key = t.counterparty_name_norm and rp.active = 1"
      + where(scope, holderNorm, params, range(params, from, to), "t.direction in ('入', '出')")
      + " group by rp.relation_type, rp.party_name order by (income_amount + expense_amount) desc";
    return jdbc.query(sql, params, (rs, i) -> new RelatedFlowRow(
      rs.getString("relation_type"), rs.getString("party_name"),
      rs.getBigDecimal("income_amount"), rs.getBigDecimal("expense_amount"),
      rs.getLong("txn_count")));
  }

  public long relatedPartyCount(Long dataOrgId, String holderNorm) {
    if (dataOrgId == null || holderNorm == null) {
      return 0;
    }
    Long count = jdbc.queryForObject("select count(*) from related_party where org_id = :orgId "
        + "and subject_holder_norm = :holderNorm and active = 1",
      new MapSqlParameterSource("orgId", dataOrgId).addValue("holderNorm", holderNorm), Long.class);
    return count == null ? 0 : count;
  }

  // ==================== 风险关键词 ====================

  public List<KeywordRow> riskKeywords(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                       List<String> keywords) {
    if (keywords == null || keywords.isEmpty()) {
      return List.of();
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String haystack = "lower(concat(coalesce(t.summary, ''), ' ', "
      + "coalesce(t.remark, ''), ' ', coalesce(t.counterparty_name, '')))";
    StringBuilder columns = new StringBuilder();
    for (int i = 0; i < keywords.size(); i++) {
      String param = "kw" + i;
      params.addValue(param, "%" + escapeLike(keywords.get(i).toLowerCase()) + "%");
      columns.append(", coalesce(sum(case when x.haystack like :").append(param)
        .append(" then 1 else 0 end), 0) as kw").append(i).append("_count")
        .append(", coalesce(sum(case when x.haystack like :").append(param)
        .append(" then abs(coalesce(x.amount, 0)) else 0 end), 0) as kw")
        .append(i).append("_amount");
    }
    String sql = "select 1 as anchor" + columns
      + " from (select t.amount, " + haystack + " as haystack"
      + FROM + where(scope, holderNorm, params, range(params, from, to)) + ") x";
    return jdbc.query(sql, params, (rs, i) -> {
      List<KeywordRow> rows = new ArrayList<>();
      for (int k = 0; k < keywords.size(); k++) {
        rows.add(new KeywordRow(keywords.get(k), rs.getLong("kw" + k + "_count"),
          rs.getBigDecimal("kw" + k + "_amount")));
      }
      return rows;
    }).stream().flatMap(List::stream).filter(row -> row.count() > 0).toList();
  }

  // ==================== 负债辅助 ====================

  /**
   * 按摘要关键词聚合还款类支出；拼接文本在派生表里只算一次，避免每行重复 concat/lower。
   */
  public DebtRow debtByKeywords(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                List<String> keywords) {
    if (keywords == null || keywords.isEmpty()) {
      return new DebtRow(0, BigDecimal.ZERO);
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String haystack = "lower(concat(coalesce(t.summary, ''), ' ', coalesce(t.remark, ''), ' ', "
      + "coalesce(t.counterparty_name, '')))";
    List<String> expressions = new ArrayList<>();
    for (int i = 0; i < keywords.size(); i++) {
      String param = "kw" + i;
      params.addValue(param, "%" + escapeLike(keywords.get(i).toLowerCase()) + "%");
      expressions.add("x.haystack like :" + param);
    }
    String sql = "select coalesce(sum(case when " + String.join(" or ", expressions)
      + " then abs(coalesce(x.amount, 0)) else 0 end), 0) as amount, "
      + "coalesce(sum(case when " + String.join(" or ", expressions) + " then 1 else 0 end), 0) "
      + "as cnt from (select t.amount, " + haystack + " as haystack"
      + FROM + where(scope, holderNorm, params, range(params, from, to), "t.direction = '出'")
      + ") x";
    return jdbc.queryForObject(sql, params, (rs, i) -> new DebtRow(
      rs.getLong("cnt"), rs.getBigDecimal("amount")));
  }

  /**
   * 外部出资方（FUNDER 标签）往来：支出为负债方向。
   */
  public DebtRow funderFlows(Scope scope, Long dataOrgId, String holderNorm,
                             LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("dataOrgId", dataOrgId);
    String sql = "select count(*) as cnt, "
      + "coalesce(sum(case when t.direction = '出' then abs(coalesce(t.amount, 0)) else 0 end), 0) "
      + "as amount"
      + FROM + " join risk_tag_link l on l.subject_key = t.counterparty_name_norm "
      + "and l.subject_type = 'COUNTERPARTY' "
      + "join risk_tag rt on rt.id = l.tag_id and rt.code = 'FUNDER'"
      + where(scope, holderNorm, params, range(params, from, to), "t.direction in ('入', '出')");
    return jdbc.queryForObject(sql, params, (rs, i) -> new DebtRow(
      rs.getLong("cnt"), rs.getBigDecimal("amount")));
  }

  // ==================== 余额 ====================

  public List<DayBalanceRow> dayEndBalances(Scope scope, String holderNorm, LocalDate from,
                                            LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select x.statement_id, x.trans_date, x.balance from ("
      + "select t.statement_id, t.trans_date, t.balance, "
      + "row_number() over (partition by t.statement_id, t.trans_date order by "
      + "coalesce(t.trans_time, '') desc, (t.seq_no is null), t.seq_no desc, t.id desc) as rn"
      + FROM + where(scope, holderNorm, params, range(params, from, to),
      "t.balance is not null", "t.trans_date is not null")
      + ") x where x.rn = 1 order by x.statement_id, x.trans_date";
    return jdbc.query(sql, params, (rs, i) -> new DayBalanceRow(
      rs.getLong("statement_id"), rs.getObject("trans_date", LocalDate.class),
      rs.getBigDecimal("balance")));
  }

  public List<PeriodStatementRow> statements(Scope scope, String holderNorm) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String sql = "select s.id, s.account_holder, s.account_no, s.start_date, s.end_date, s.bank_name"
      + " from bank_statement s" + where(scope, holderNorm, params) + " order by s.id";
    return jdbc.query(sql, params, (rs, i) -> new PeriodStatementRow(
      rs.getLong("id"), rs.getString("account_holder"), rs.getString("account_no"),
      rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class),
      rs.getString("bank_name")));
  }

  // ==================== 数据质量 ====================

  /**
   * 余额连续性：逐笔余额不满足「上一笔余额 + 本笔金额 = 本笔余额」的笔数。
   *
   * <p>银行流水 PDF 有两种时间方向：
   * <ul>
   *   <li>正序（大多数模板）：首页最早、末页最新 → 入库 id 递增 = 时间递增；</li>
   *   <li>倒序（工行 / 农行 / 部分城商行模板）：首页就是最新一笔 → 入库 id 递增 = 时间递减。</li>
   * </ul>
   * 因此对每张流水单分别算 id ASC / DESC 两个方向的断点数，取小的那一个，
   * 再汇总到户名，避免硬套同一个 ORDER BY 把倒序流水单每一笔都算成断点。
   *
   * <p><b>为什么只用 id 排序？</b>流水单行的 trans_date 只是 PDF 里打出来的"交易日期"，
   * 无法反映同一日期内多笔交易的真实先后（trans_time / seq_no 多数为空或不可靠）；
   * 而行 id 按 PDF 从上到下写入，天然等价于 "OCR 读取顺序"，恰好就是用户看到的真实时间顺序。
   */
  public long balanceBreaks(Scope scope, String holderNorm, LocalDate from, LocalDate to) {
    MapSqlParameterSource params = new MapSqlParameterSource();
    String baseWhere = where(scope, holderNorm, params, range(params, from, to), "t.balance is not null");
    // 每张流水单分别算 id ASC / DESC 两种方向的断点数
    String ascByStmt = "select x.statement_id as sid, count(*) as breaks from ("
      + "select t.statement_id, t.balance, t.amount, "
      + "lag(t.balance) over (partition by t.statement_id order by t.id asc) as prev_balance"
      + FROM + baseWhere
      + ") x where x.prev_balance is not null and x.amount is not null "
      + "and abs(x.balance - (x.prev_balance + x.amount)) > 0.01 "
      + "group by x.statement_id";
    String descByStmt = "select x.statement_id as sid, count(*) as breaks from ("
      + "select t.statement_id, t.balance, t.amount, "
      + "lag(t.balance) over (partition by t.statement_id order by t.id desc) as prev_balance"
      + FROM + baseWhere
      + ") x where x.prev_balance is not null and x.amount is not null "
      + "and abs(x.balance - (x.prev_balance + x.amount)) > 0.01 "
      + "group by x.statement_id";
    // MySQL 8.0 不支持 FULL OUTER JOIN：用 UNION ALL 把两侧结果拼起来，按 sid 再聚合
    String sql = "select coalesce(sum(least(coalesce(s.asc_breaks, 0), "
      + "coalesce(s.desc_breaks, 0))), 0) from ("
      + "select x.sid as sid, sum(x.asc_breaks) as asc_breaks, sum(x.desc_breaks) as desc_breaks from ("
      + "select asc_sq.sid as sid, asc_sq.breaks as asc_breaks, 0 as desc_breaks from ("
      + ascByStmt + ") asc_sq "
      + "union all "
      + "select desc_sq.sid as sid, 0 as asc_breaks, desc_sq.breaks as desc_breaks from ("
      + descByStmt + ") desc_sq"
      + ") x group by x.sid) s";
    Long count = jdbc.queryForObject(sql, params, Long.class);
    return count == null ? 0 : count;
  }

  // ==================== 明细下钻 ====================

  public long detailCount(Scope scope, String holderNorm, LocalDate from, LocalDate to, String type,
                          BigDecimal largeThreshold, BigDecimal integralBase,
                          BigDecimal integralMinAmount, int nightStart, int nightEnd,
                          BigDecimal fastOutRatio, int fastOutDays) {
    if (isBalanceDetail(type)) {
      MapSqlParameterSource params = new MapSqlParameterSource();
      String sql = "select count(*) from ("
        + dayEndBalanceBase(scope, holderNorm, params, from, to) + ") x where x.rn = 1";
      Long count = jdbc.queryForObject(sql, params, Long.class);
      return count == null ? 0 : count;
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String condition = detailCondition(type, params, largeThreshold, integralBase,
      integralMinAmount, nightStart, nightEnd, fastOutRatio, fastOutDays);
    if (condition == null) {
      return 0;
    }
    String sql = "select count(*)" + FROM + where(scope, holderNorm, params,
      range(params, from, to), condition);
    Long count = jdbc.queryForObject(sql, params, Long.class);
    return count == null ? 0 : count;
  }

  public List<TxnDetailRow> detailPage(Scope scope, String holderNorm, LocalDate from, LocalDate to,
                                       String type, BigDecimal largeThreshold,
                                       BigDecimal integralBase, BigDecimal integralMinAmount,
                                       int nightStart, int nightEnd, BigDecimal fastOutRatio,
                                       int fastOutDays, int size, int offset) {
    if (isBalanceDetail(type)) {
      MapSqlParameterSource params = new MapSqlParameterSource();
      params.addValue("size", size).addValue("offset", offset);
      String sql = "select x.statement_id, x.trans_date, x.balance, x.bank_name, x.account_no, "
        + "x.account_holder from ("
        + dayEndBalanceBase(scope, holderNorm, params, from, to) + ") x where x.rn = 1"
        + " order by x.trans_date desc, x.statement_id limit :size offset :offset";
      return jdbc.query(sql, params, (rs, i) -> new TxnDetailRow(
        0L, rs.getLong("statement_id"), rs.getObject("trans_date", LocalDate.class), null, "",
        rs.getBigDecimal("balance"), "", "日终余额", rs.getString("bank_name"),
        rs.getString("account_no"), rs.getString("account_holder")));
    }
    MapSqlParameterSource params = new MapSqlParameterSource();
    String condition = detailCondition(type, params, largeThreshold, integralBase,
      integralMinAmount, nightStart, nightEnd, fastOutRatio, fastOutDays);
    if (condition == null) {
      return List.of();
    }
    params.addValue("size", size).addValue("offset", offset);
    String sql = "select t.id, t.statement_id, t.trans_date, t.trans_time, t.direction, "
      + "abs(coalesce(t.amount, 0)) as amount, t.counterparty_name, t.summary, s.bank_name, "
      + "s.account_no, s.account_holder"
      + FROM + where(scope, holderNorm, params, range(params, from, to), condition)
      + " order by (t.trans_date is null), t.trans_date desc, coalesce(t.trans_time, '') desc, "
      + "t.id desc limit :size offset :offset";
    return jdbc.query(sql, params, (rs, i) -> new TxnDetailRow(
      rs.getLong("id"), rs.getLong("statement_id"),
      rs.getObject("trans_date", LocalDate.class), rs.getString("trans_time"),
      rs.getString("direction"), rs.getBigDecimal("amount"), rs.getString("counterparty_name"),
      rs.getString("summary"), rs.getString("bank_name"), rs.getString("account_no"),
      rs.getString("account_holder")));
  }

  /** 每日余额明细：与 dayEndBalances 同一去重口径，附银行与账号用于展示 */
  private static String dayEndBalanceBase(Scope scope, String holderNorm,
                                          MapSqlParameterSource params, LocalDate from,
                                          LocalDate to) {
    return "select t.statement_id, t.trans_date, t.balance, s.bank_name, s.account_no, "
      + "s.account_holder, row_number() over (partition by t.statement_id, t.trans_date "
      + "order by coalesce(t.trans_time, '') desc, (t.seq_no is null), t.seq_no desc, "
      + "t.id desc) as rn"
      + FROM + where(scope, holderNorm, params, range(params, from, to),
      "t.balance is not null", "t.trans_date is not null");
  }

  private static boolean isBalanceDetail(String type) {
    return "BALANCE".equals(type == null ? "" : type.trim().toUpperCase());
  }

  private static String detailCondition(String type, MapSqlParameterSource params,
                                        BigDecimal largeThreshold, BigDecimal integralBase,
                                        BigDecimal integralMinAmount, int nightStart, int nightEnd,
                                        BigDecimal fastOutRatio, int fastOutDays) {
    String normalized = type == null ? "" : type.trim().toUpperCase();
    switch (normalized) {
      case "INCOME" -> {
        return "t.direction = '入'";
      }
      case "EXPENSE" -> {
        return "t.direction = '出'";
      }
      case "LARGE" -> {
        params.addValue("large", largeThreshold);
        return "abs(coalesce(t.amount, 0)) >= :large";
      }
      case "INTEGRAL" -> {
        params.addValue("integralBase", integralBase).addValue("integralMinAmount", integralMinAmount);
        return "abs(coalesce(t.amount, 0)) >= :integralMinAmount "
          + "and mod(abs(coalesce(t.amount, 0)), :integralBase) = 0";
      }
      case "NIGHT" -> {
        params.addValue("nightStart", nightStart).addValue("nightEnd", nightEnd);
        return "(hour(t.trans_time) >= :nightStart or hour(t.trans_time) < :nightEnd)";
      }
      case "CASH" -> {
        return "t.cash_flag = 1";
      }
      case "FAST" -> {
        // 与快进快出汇总同一口径：大额入账后 N 日内转出金额 ≥ 入账 × 比例
        params.addValue("fastLarge", largeThreshold).addValue("fastRatio", fastOutRatio)
          .addValue("fastDays", fastOutDays);
        return "t.direction = '入' and t.amount >= :fastLarge and coalesce((select "
          + "sum(abs(o.amount)) from bank_statement_transaction o "
          + "where o.statement_id = t.statement_id and o.direction = '出' "
          + "and o.trans_date between t.trans_date and date_add(t.trans_date, "
          + "interval :fastDays day)), 0) >= abs(coalesce(t.amount, 0)) * :fastRatio";
      }
      case "SELF" -> {
        return SELF;
      }
      case "INTEREST" -> {
        return "(t.summary like '%结息%' or t.summary like '%利息%')";
      }
      default -> {
        return null;
      }
    }
  }

  // ==================== 征信 ====================

  public long creditReportCount(String name) {
    Long count = jdbc.queryForObject("select count(*) from credit_report where name = :name",
      new MapSqlParameterSource("name", name), Long.class);
    return count == null ? 0 : count;
  }

  /**
   * 最新一份征信报告的负债与逾期汇总；无报告时返回 null。
   */
  public CreditSummary creditSummary(String name) {
    List<Map<String, Object>> reports = jdbc.queryForList(
      "select id, report_no, report_time, name, report_type, loan_balance, guarantee_balance, "
        + "attention_balance, bad_balance, overdue_account_count from credit_report "
        + "where name = :name order by report_time desc, id desc limit 1",
      new MapSqlParameterSource("name", name));
    if (reports.isEmpty()) {
      return null;
    }
    Map<String, Object> report = reports.get(0);
    Long reportId = ((Number) report.get("id")).longValue();
    MapSqlParameterSource params = new MapSqlParameterSource("reportId", reportId);
    Map<String, Object> sums = jdbc.queryForMap(
      "select coalesce(sum(case when item_type = 'CREDIT_CARD' then coalesce(used_amount, 0) "
        + "else 0 end), 0) as card_used, "
        + "coalesce(sum(case when item_type = 'LOAN' then coalesce(balance, 0) else 0 end), 0) "
        + "as loan_balance, "
        + "coalesce(sum(case when item_type = 'GUARANTEE' "
        + "then coalesce(balance, amount, 0) else 0 end), 0) as guarantee_balance, "
        + "coalesce(sum(case when item_type = 'GUARANTEE' then 1 else 0 end), 0) as guarantee_count, "
        + "coalesce(sum(case when item_type in ('LOAN', 'CREDIT_CARD') "
        + "and (status like '%逾期%' or status like '%呆账%' "
        + "or risk_class in ('关注', '次级', '可疑', '损失', '违约') "
        + "or coalesce(overdue_amount, 0) > 0) then 1 else 0 end), 0) as overdue_count, "
        + "coalesce(sum(case when risk_class = '关注' then coalesce(balance, 0) else 0 end), 0) "
        + "as attention_balance, "
        + "coalesce(sum(case when risk_class in ('次级', '可疑', '损失', '违约') "
        + "then coalesce(balance, 0) else 0 end), 0) as bad_balance "
        + "from credit_report_item where credit_report_id = :reportId", params);
    long query1 = queryCount(reportId, 1);
    long query3 = queryCount(reportId, 3);
    long query6 = queryCount(reportId, 6);
    long overdueCount = ((Number) sums.get("overdue_count")).longValue();
    if (report.get("overdue_account_count") instanceof Number reported) {
      overdueCount = Math.max(overdueCount, reported.longValue());
    }
    BigDecimal loanBalance = toDecimal(sums.get("loan_balance"))
      .max(toDecimal(report.get("loan_balance")));
    BigDecimal guaranteeBalance = toDecimal(sums.get("guarantee_balance"))
      .max(toDecimal(report.get("guarantee_balance")));
    BigDecimal attention = toDecimal(report.get("attention_balance"))
      .max(toDecimal(sums.get("attention_balance")));
    BigDecimal bad = toDecimal(report.get("bad_balance")).max(toDecimal(sums.get("bad_balance")));
    return new CreditSummary(reportId,
      report.get("report_no") == null ? null : String.valueOf(report.get("report_no")),
      toLocalDateTime(report.get("report_time")),
      toDecimal(sums.get("card_used")), loanBalance, guaranteeBalance,
      ((Number) sums.get("guarantee_count")).longValue(),
      overdueCount, query1, query3, query6,
      report.get("report_type") == null ? null : String.valueOf(report.get("report_type")),
      report.get("name") == null ? null : String.valueOf(report.get("name")),
      attention, bad);
  }

  private static LocalDateTime toLocalDateTime(Object value) {
    if (value instanceof LocalDateTime dateTime) {
      return dateTime;
    }
    if (value instanceof java.sql.Timestamp timestamp) {
      return timestamp.toLocalDateTime();
    }
    if (value instanceof java.sql.Date date) {
      return date.toLocalDate().atStartOfDay();
    }
    if (value instanceof LocalDate date) {
      return date.atStartOfDay();
    }
    return null;
  }

  private long queryCount(Long reportId, int months) {
    Long count = jdbc.queryForObject("select count(*) from credit_report_item "
        + "where credit_report_id = :reportId and item_type = 'ORG_QUERY' "
        + "and query_date >= date_sub(curdate(), interval :months month)",
      new MapSqlParameterSource("reportId", reportId).addValue("months", months), Long.class);
    return count == null ? 0 : count;
  }

  private static BigDecimal toDecimal(Object value) {
    if (value == null) {
      return BigDecimal.ZERO;
    }
    if (value instanceof BigDecimal decimal) {
      return decimal;
    }
    return new BigDecimal(value.toString());
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  // ==================== 结果记录 ====================

  public record Totals(long totalCount, long incomeCount, BigDecimal incomeAmount,
                       long expenseCount, BigDecimal expenseAmount,
                       long largeIncomeCount, BigDecimal largeIncomeAmount,
                       long largeExpenseCount, BigDecimal largeExpenseAmount,
                       long integralCount, BigDecimal integralAmount,
                       long nightCount, BigDecimal nightAmount,
                       long feeCount, BigDecimal feeAmount,
                       long wageCount, BigDecimal wageAmount,
                       long interestCount, BigDecimal interestAmount,
                       long blankCpCount, long blankDescCount,
                       long selfCount, BigDecimal selfAmount,
                       long nullDateCount, long nullBalanceCount, long nullTimeCount,
                       LocalDate firstDate, LocalDate lastDate) {
  }

  public record MonthlyRow(String month, long txnCount, long incomeCount, BigDecimal incomeAmount,
                           long expenseCount, BigDecimal expenseAmount, BigDecimal wageAmount,
                           long nightCount) {
  }

  public record CounterpartyRow(String nameKey, String displayName, String category,
                                long incomeCount, BigDecimal incomeAmount, long expenseCount,
                                BigDecimal expenseAmount, LocalDate firstDate, LocalDate lastDate,
                                long statementCount) {
  }

  public record CounterpartyPage(List<CounterpartyRow> rows, long total) {
  }

  public record HolderCategoryRow(String nameKey, String displayName, String category,
                                  String categorySource, int txnCount, BigDecimal incomeTotal,
                                  BigDecimal expenseTotal) {
  }

  public record HolderCategoryPage(List<HolderCategoryRow> rows, long total) {
  }

  public record PoolingCounts(long outflow, long inflow) {
  }

  public record LendingRow(String month, String platformName, String direction,
                           BigDecimal amount, long txnCount, LocalDate firstDate) {
  }

  public record FastSummary(long count, BigDecimal amount, BigDecimal avgDays) {
  }

  public record FastHit(Long id, Long statementId, LocalDate transDate, BigDecimal amount,
                        BigDecimal outAmount, LocalDate firstOutDate) {
  }

  public record RelatedFlowRow(String relationType, String partyName, BigDecimal incomeAmount,
                               BigDecimal expenseAmount, long txnCount) {
  }

  public record KeywordRow(String keyword, long count, BigDecimal amount) {
  }

  public record DebtRow(long count, BigDecimal amount) {
  }

  public record DayBalanceRow(Long statementId, LocalDate date, BigDecimal balance) {
  }

  public record PeriodStatementRow(Long id, String accountHolder, String accountNo,
                                   LocalDate startDate, LocalDate endDate, String bankName) {
  }

  public record TxnDetailRow(Long id, Long statementId, LocalDate transDate, String transTime,
                             String direction, BigDecimal amount, String counterpartyName,
                             String summary, String bankName, String accountNo,
                             String accountHolder) {
  }

  public record CreditSummary(Long reportId, String reportNo, LocalDateTime reportTime,
                              BigDecimal cardUsed, BigDecimal loanBalance,
                              BigDecimal guaranteeBalance, long guaranteeCount, long overdueCount,
                              long query1m, long query3m, long query6m,
                              String reportType, String name,
                              BigDecimal attentionBalance, BigDecimal badBalance) {
  }
}
