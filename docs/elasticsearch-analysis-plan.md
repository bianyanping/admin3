# 银行流水分析引入 Elasticsearch 技术方案

> 范围：Web 端 + 小程序端共用的流水分析接口（首页看板、户名分析、往来对手、取现记录、高频支出、关键词分析、风险库/网贷的流水扫描）
> 结论基于当前代码与本地库实测数据（2026-12-01），涉及文件均按仓库内路径标注。

---

## 1. 结论摘要

1. **当前 5.2 万笔流水并不慢**：单次全表聚合实测 47ms，问题不在 MySQL 的索引，而在应用层。
2. **真实瓶颈是"同一批明细被反复整表拉进 JVM 再算"**：分析页切换一次客户会并发打 5 个接口，每个接口都把该范围内全部明细行拉出来，在 Java 里做同名划转剔除、取现关键词、分组聚合。数据量线性上涨时，这个模式会在**每用户可见流水达到几十万行**时先撞上堆内存和 GC，而不是先撞上 SQL 超时。
3. **ES 能解，但必须先把业务口径搬到索引期**。若照搬现在的"ES 只存原始行、取回后还是 Java 里算"，只是把全表扫描从 MySQL 挪到 ES，收益很小。
4. **建议两步走**：
   - **P0（不引入 ES）**：合并重复扫描 + 结果缓存 + 表头 LOB 懒加载 + 若干索引。改动集中在 2~3 个类，能把可用区间从十万级推到百万级。
   - **P1（引入 ES）**：单节点 ES 8.x，一条流水明细一个文档，口径字段（同名划转、取现、分类、归一化对手名）在索引期算好；用事务性 outbox 按"流水单"粒度重建；alias + 灰度开关 + MySQL 兜底。按下面第 8 节的顺序切流量。
5. **不要做的事**：不要把风险标签统计、流水单表头这类小表搬进 ES；不要让 ES 成为写入主库；不要在口径未固化前做双写。

---

## 2. 现状：数据模型与查库方式

### 2.1 技术栈与部署形态

| 项 | 现状 | 来源 |
|---|---|---|
| 后端 | Spring Boot 3.2.3 / Java 21 / Spring Data JPA(Hibernate) / JdbcTemplate | admin3-server/pom.xml |
| 数据库 | MySQL，生产与 MySQL 同机（127.0.0.1:3306），`ddl-auto=update` | deploy/application-prod.yml:1-10 |
| 部署 | 单机 systemd 单 JVM，端口 443 | deploy/admin3.service、application-prod.yml:22-45 |
| 客户端 | Web(admin3-ui) 与小程序(admin3-miniapp) 共用同一组 `/bank-statements/*` 接口 | admin3-ui/src/api/bankStatement.ts |
| 缓存 | 仅有登录会话缓存（Caffeine），分析结果无任何缓存 | infra/service/LocalSessionManager.java:36 |

### 2.2 数据模型（实测）

`bank_statement`（流水单，表头 + OCR 原文），33 行，data 3.3MB：

- 判重键 `uk_bank_statement_identity(bank_code, account_no, start_date, end_date)`
- `raw_ocr_text` 为 `LONGTEXT`，平均 65KB/行，最大 265KB（BankStatement.java:124-128）
- 索引：`bank_code`、`account_no`、`org_id`（本地库实测）；`account_holder` 索引由 deploy/sql/keyword_analysis_index_20261122.sql 提供，需确认生产库是否已执行

`bank_statement_transaction`（明细），**51,978 行**，data 9.2MB、index 9.7MB，平均 **1,575 笔/单**，19 个字段：

| 字段 | 类型 | 分析用途 |
|---|---|---|
| id / statement_id / seq_no | bigint / bigint / int | 定位、排序、分页 |
| trans_date / trans_time / trans_date_time | date / varchar(16) / datetime(6) | 时间区间、月度聚合 |
| amount | decimal(18,2) | 带符号金额（正=入，负=出） |
| balance | decimal(18,2) | 账户概览（最高余额笔） |
| direction / raw_direction / ocr_direction | varchar(8) | 收支方向，`其他`=微信零钱充值/提现等不计收支 |
| counterparty_account | varchar(64) | 自有账户互转判定（取数字部分比对） |
| counterparty_name | varchar(128) | 对手归并分组（去空白+小写后比较） |
| summary / purpose / postscript / remark | varchar(500) ×4 | 取现关键词、关键词分组命中 |
| channel | varchar(64) | 渠道展示 |
| amount_sign_explicit | bit(1) | 解析质量标记，分析不用 |

现有索引：`idx_..._tx_statement(statement_id)`、`idx_..._tx_date(trans_date)`、`idx_..._tx_statement_date(statement_id, trans_date)`、`idx_..._tx_statement_seq(statement_id, seq_no)`（BankStatementTransaction.java:20-27）。
**没有任何以 `direction`、`counterparty_name`、`amount` 开头的索引** —— 因为现在的查询全部是"先按 statement_id 取全量，再在 JVM 里过滤"。

### 2.3 分析类接口的取数方式

所有接口都走同一个模式：`visibleStatementIds()` 先算可见范围 → 加载这些流水单 → `TransactionLiteQueryService.findByStatementIds()` 一次性把范围内**全部明细行**查出来 → Java 内存里过滤/聚合。

| 接口 | 位置 | 取数 | 过滤与聚合位置 | 单次扫描量 |
|---|---|---|---|---|
| `GET /bank-statements/dashboard` | BankStatementController.java:262-373 | `findByStatementIdsAndDateRange` | JVM：日汇总、摘要分类占比、对手 TOP10、大额明细 | 近 N 天全部可见明细 |
| `GET /bank-statements/account-holders` | :378-401 | `findAll(spec)` 加载表头实体 | JVM 分组 | 仅表头 |
| `GET /bank-statements/analysis` | :406-511 | `findByStatementIds`（该户名全部单） | JVM：同名划转剔除、月度汇总、账户概览 | 该户名全部明细 |
| `GET /bank-statements/counterparties` | :520-... | `findByStatementIds`（全部可见） | JVM 归一化分组 + 双向对手筛选 | 全部可见明细 |
| `GET /bank-statements/counterparties/detail` | :664-767 | `findByStatementIds`（全部可见） | JVM 逐行过滤，**返回不分页** | 全部可见明细 |
| `GET /bank-statements/cash-withdrawals` | :805-890 | `findByStatementIds` | JVM：4 字段 × 12 取现词 + 3 组排除词 + 钱包账单识别 | 全部可见明细 |
| `GET /bank-statements/frequent-expenses` | :914-1018 | `findByStatementIds` | JVM 分组后按 `count>3 && sum>1000` 过滤 | 全部可见明细 |
| `GET /keyword-groups/analysis` | KeywordAnalysisService.java:170-294 | `findByStatementIds` | JVM：每个启用分组各扫一遍 | 全部可见明细 × 分组数 |
| `POST /bank-statements/risk-alerts` | :1662 起 | 按请求/范围取数 | JVM 比对资方库、黑名单 | 范围明细 |
| 风险库"往来对象"重建 | RiskDatabaseService.java:395-477 | JPA 实体加载组织子树全部明细 | JVM 归并成 `risk_counterparty` | 全组织明细 |
| 网贷命中刷新 | LendingService.java:332-399 | JPQL 投影全组织明细 | JVM 逐行匹配平台关键词 | 全组织明细 |

前端行为（bank-statement-analysis.vue:2137-2149）：切换户名后 300ms 防抖，然后**并发发起 5 个重型请求**（户名分析、往来对手、关键词分析、取现、高频支出），每个请求各自把同一批明细重新拉一遍。接口超时统一设 60s（api/bankStatement.ts:64、76、100、117）。

### 2.4 实测耗时（本地库，52k 行）

`EXPLAIN ANALYZE` 结果：

```
-- 全表按方向过滤 + 对手分组 + 金额求和
-> Table scan on bank_statement_transaction (rows=51978, actual time=0.339..18.5)
-> Filter direction='出' (rows=27722, actual time=0.554..24.3)
-> Aggregate using temporary table (rows=4092, actual time=47.5)
```

- 全表扫描 51,978 行：**18.5ms**
- 方向过滤 + 哈希聚合出 4,092 个对手：**47.5ms**（≈ 0.9μs/行）
- 对手名去重基数：6,192

结论：**52k 行时 SQL 完全不是瓶颈**，一次接口百毫秒级。真正的成本在"把行搬到 JVM"以及"一个页面搬 5 次"。

### 2.5 瓶颈清单（按严重度排序）

**B1 同一批数据被重复扫描 5 次**
一个页面切换 = 5 次独立全量查询，扫描量是数据量的 5 倍。这是最早暴露的问题，与数据量线性相关。

**B2 行数据全量对象化，堆压力与并发相乘**
`TransactionLiteQueryService` 每行构造一个 14 字段的 `TxnLite` record（TransactionLiteQueryService.java:84-98，RowMapper 在 :26-40），字符串字段含 500 长度的摘要/用途/附言/备注。按 1M 行估算，单请求瞬时堆占用数百 MB；5 个接口并发即数倍。当前无任何限制与熔断（只有前端 AbortController 取消，服务端仍会跑完）。

**B3 表头实体把 LOB 一起加载**
`visibleStatementIds()` 用 `bankStatementRepository.findAll(spec)` 加载实体（:1443），而 `rawOcrText` 是未标 `fetch=LAZY` 的 `@Lob` 基本字段，随实体一起读。当前 33 份单 ≈ 2MB/请求；1000 份单就是 65MB/请求，且 5 个接口各来一次。

**B4 业务口径全部在 JVM，SQL 无法下推**
同名内部划转剔除（`isSelfTransfer` :1131-1142）、取现判定（:772-789 关键词 + 排除词 + 钱包账单）、摘要归类（`classifySummary` :1449）、对手名归一化（`normalizeCounterpartyName` :1089）都在 Java 循环里。这意味着**加索引没用**，因为 WHERE 里根本没有这些条件。

**B5 明细接口不分页、导出加载全集**
`/counterparties/detail` 返回命中的全部逐笔（:698-766），导出 CSV 用 `findAll` 加载实体全集（:1751-1752）。

**B6 阈值改动触发再次全量拉数**
`/frequent-expenses` 的 `minCount/minAmount` 只影响最后一步过滤，改阈值仍要重新拉全部明细（前端防抖后即重查，:1755）。

**B7 次要：标签统计与命中比对是 N+1**
`tagStats()` 对每个标签各查一次关联再内存过滤（RiskDatabaseService.java:863-878）。表小，暂不构成瓶颈，但不适合作为第一批迁移对象。

---

## 3. 容量模型与决策阈值

按当前 1,575 笔/单、单客户 2~4 个账户、账期 2 年估算：

| 可见明细量 | MySQL 单接口聚合（线性外推 0.9μs/行） | 页面 5 接口并发 | 堆峰值（5 并发） | 结论 |
|---|---|---|---|---|
| 5 万（现状） | 47ms | < 1s | ~150MB | 良好 |
| 50 万 | ~0.5s | ~2.5s | ~1.5GB | 开始 GC 抖动，需 P0 |
| 500 万 | ~5s | 25s+，逼近 60s 超时 | OOM 风险高 | 必须改架构 |
| 5000 万 | 不可用 | — | — | — |

**建议的触发线（P1 启动条件，满足任一即可）**：

1. 单次请求需要扫描的明细行数 P95 > 100 万；
2. 分析接口 P95 > 2s，或页面切客户后首个卡片渲染 > 3s；
3. JVM 老年代常驻占用 > 堆上限 60%，或出现 `GC overhead` / OOM；
4. 出现"按摘要/备注自由检索、组合条件即席查询"这类索引无法覆盖的需求。

在此之前，P0 的性价比远高于引入 ES。

---

## 4. 方案对比

| 维度 | A. 预聚合表（MySQL） | B. 优化现有查询（P0） | C. Elasticsearch |
|---|---|---|---|
| 解决"重复全量扫描" | 是（读小表） | 部分（合并 + 缓存） | 是 |
| 解决"口径在 JVM" | 是（入库时算好） | 否 | 是（索引期算好） |
| 支持自由检索/多条件即席查询 | 否（每种口径一张表） | 否 | 是 |
| 数据量上限 | 千万级仍可用（聚合表行数小） | 百万级 | 亿级 |
| 一致性风险 | 低（同库事务） | 无 | 中（需同步 + 对账） |
| 新增组件 | 0 | 0 | ES 节点 + 客户端 + 同步任务 |
| 运维成本 | 低 | 低 | 中（快照、监控、mapping 变更、升级） |
| 回滚难度 | 低 | 低 | 低（开关切回 MySQL） |
| 是否满足本期诉求 | 部分 | 部分 | 是 |

**推荐路径**：先做 B（P0），同时把 A 中的"按流水单/按户名/按月的汇总表"作为可选加速落库；当第 3 节触发线命中，再按第 5~9 节落地 C。若业务明确要"按关键词自由搜流水、任意组合条件筛选"，可以直接进 C，但仍建议先做 B 里的 LOB 懒加载与去重查询，否则 ES 灰度期间两套实现都受同一个堆问题影响。

> P0 的逐接口 SQL、口径落库方式、缓存/分页位置与改造清单见 [p0-analysis-sql-detail.md](p0-analysis-sql-detail.md)。

---

## 5. ES 索引与字段设计

### 5.1 索引与别名

| 项 | 选择 | 理由 |
|---|---|---|
| 索引名 | `bs_txn_v1`，别名 `bs_txn` | 重建/换 mapping 时用别名原子切换，不改代码 |
| 文档粒度 | 一条 `bank_statement_transaction` = 一个文档 | 与现有口径一一对应；单文档约 600~900B |
| 主分片 | 1（初期），单分片 ≤ 30GB 时再扩到 2~3 | 单节点过度分片会放大聚合开销 |
| 副本 | 单节点 0；上集群后 1 | 单节点副本无法分配，会一直 yellow |
| 刷新 | 常态 `1s`；批量灌数据期间 `-1`，灌完 `_forcemerge` + 恢复 | 导入期减少段合并 |
| `dynamic` | `strict` | 防止脏字段污染 mapping |
| 文档 ID | `txn_id` | 幂等重建（同 id 覆盖） |
| routing | `statement_id` | 明细/导出类查询只命中单分片；聚合查询仍会广播到全部分片（单分片时无影响） |
| `_source` | 开启，但**不含** `raw_ocr_text` | OCR 原文留在 MySQL，不进 ES |

### 5.2 字段映射

| 字段 | 类型 | 说明 |
|---|---|---|
| `txn_id`, `statement_id` | long | 定位、`terms` 过滤 |
| `org_id` | long | 组织子树可见性过滤（NULL 归一为根节点 1） |
| `account_holder`, `account_holder_norm` | keyword | 户名筛选；norm = 现有 `normalizeCounterpartyName` 结果 |
| `account_no`, `account_no_digits` | keyword | 账户筛选 |
| `bank_name`, `bank_code` | keyword | 展示、钱包账单识别 |
| `trans_date` | date `yyyy-MM-dd` | 区间、日历直方图 |
| `trans_month` | keyword `yyyy-MM` | 月度聚合（避免时区/日期格式化开销，与现有 `YearMonth` 口径一致） |
| `trans_time`, `trans_datetime` | keyword / date | 排序、明细展示 |
| `seq_no` | integer | 明细排序兜底 |
| `amount_cents` | long | **金额主字段**：分单位整数，聚合求和精确 |
| `amount_abs_cents` | long | 大额阈值、绝对值求和 |
| `amount` | scaled_float(scaling_factor=100) | 可选，便于脚本/排序；不参与金额汇总 |
| `direction` | keyword | `入`/`出`/`其他` |
| `is_flow` | boolean | `direction in (入,出)`，对应 `isFlow()` |
| `counterparty_name` | text（`standard`） + `counterparty_name_raw` keyword | 展示用原名；不做全文检索时只需 keyword |
| `counterparty_name_norm` | keyword | **分组主键**，去空白+小写，等价 `normalizeCounterpartyName` |
| `counterparty_account`, `counterparty_account_digits` | keyword | 自有账户互转判定 |
| `summary`, `purpose`, `postscript`, `remark` | text + keyword 子字段（P2 加 IK 分词） | 关键词分析、自由检索 |
| `summary_category` | keyword | 索引期用 `classifySummary()` 预算好的分类 |
| `is_self_transfer` | boolean | 同名/同客户账户互转，索引期算好 |
| `is_cash_withdrawal` | boolean | 取现判定结果（含存款/费用/钱包排除） |
| `cash_keywords` | keyword[] | 命中的取现关键词（去被长词覆盖后的集合） |
| `is_third_party_wallet` | boolean | 微信/支付宝账单 |
| `create_time` | date | 增量对账、按新数据重建 |

**不放进流水索引的**：标签（`risk_tag_link` 会独立变化，见 5.5）、OCR 原文、流水单汇总值（走 MySQL）。

### 5.3 关键设计决策

**D1 金额用 long 分**
ES 没有 decimal，`sum` 返回 double。用 `amount_cents` 聚合，返回后 `BigDecimal.valueOf(sum).movePointLeft(2)`，在 2^53 分（≈ 900 亿）以内精确，满足本业务量级。不要用 `scaled_float` 做汇总字段。

**D2 把口径做成字段，而不是查询时的脚本**
现有 5 个接口的核心逻辑是"先判口径再聚合"。这些判断全部可在索引期完成：

| 现有 Java 逻辑 | 索引期字段 |
|---|---|
| `normalizeCounterpartyName()` :1089 | `counterparty_name_norm`、`account_holder_norm` |
| `isSelfTransfer()` :1131 | `is_self_transfer` |
| `cashText()` + `CASH_*_KEYWORDS` :772-789、:1034 | `is_cash_withdrawal`、`cash_keywords`、`is_third_party_wallet` |
| `classifySummary()` :1449 | `summary_category` |
| `isFlow()` KeywordAnalysisService:331 | `is_flow` |
| `digitsOnly()` :1114 | `counterparty_account_digits`、`account_no_digits` |

**D3 `is_self_transfer` 的依赖是"账户字典"，不是单条记录**
`isSelfTransfer` 为真有两种情况：对手户名 = 本单户名；或对手账号属于**同一户名**下的其他可见账户。后者的判定依赖全局账户归属字典，字典会随新流水导入而变化。

因此同步策略必须写成：**某户名下新增了账户 → 重算该户名下所有流水单的 `is_self_transfer`**。这不增加额外机制：导入本来就要重建该流水单，只需把重建范围从"本单"扩大到"本户名的全部流水单"。若字典规模很大，也可退化为查询期过滤：`must_not terms(counterparty_account_digits, 该户名全部账户数字)` + `must_not term(counterparty_name_norm, 该户名 norm)`，代价是每个请求多一次小字典查询（项目已有 `digitsOnly` 与 `normalizeCounterpartyName` 可直接复用）。

**D4 表头字段去规范化写入文档**
`bank_name/bank_code/account_no/account_holder/org_id` 冗余进每个明细文档，避免 ES 与 MySQL join。代价是 `PUT /bank-statements/{id}` 修改表头或迁组织时必须按 `statement_id` 重建该单全部文档（`update_by_query` 或删除重建），这一点必须写进同步路径清单（第 6.3 节）。

**D5 可见性过滤**
沿用现有语义：`org_id in 组织子树` OR `statement_id in 分享给我的单`。前者是 `terms`，后者通常很短，也用 `terms`。这要求查询时把可见范围算出来传进 ES —— 与现在 `visibleStatementIds()` 一致，但只传 ID 不加载实体（顺手修掉 B3）。

### 5.4 示例文档

```json
{
  "txn_id": 100231,
  "statement_id": 18,
  "org_id": 7,
  "account_holder": "广西某某商贸有限公司",
  "account_holder_norm": "广西某某商贸有限公司",
  "account_no": "6222021234567890",
  "account_no_digits": "6222021234567890",
  "bank_name": "中国邮政储蓄银行",
  "bank_code": "PSBC",
  "trans_date": "2025-11-18",
  "trans_month": "2025-11",
  "trans_time": "14:32:05",
  "seq_no": 1024,
  "amount_cents": -1250000,
  "amount_abs_cents": 1250000,
  "direction": "出",
  "is_flow": true,
  "counterparty_name": "某某贸易有限公司",
  "counterparty_name_norm": "某某贸易有限公司",
  "counterparty_account": "4505 0100 1234 5678",
  "counterparty_account_digits": "4505010012345678",
  "summary": "转账",
  "purpose": "货款",
  "postscript": null,
  "remark": null,
  "summary_category": "转账",
  "is_self_transfer": false,
  "is_cash_withdrawal": false,
  "cash_keywords": [],
  "is_third_party_wallet": false,
  "create_time": "2026-11-18T10:02:31"
}
```

### 5.5 标签（不放进流水索引）

`risk_tag_link` 会独立增删改（打标/取消/删标签级联），放进流水文档会导致大面积重建。两种做法：

- **推荐**：标签统计继续走 MySQL（数据量小，见 B7），只在"对手明细页展示标签"时按 `name_norm` 批量查标签（现状已如此，:1765-1767）。
- 若要 ES 内联过滤"按标签筛流水"，用 `terms` 参数从 `bs_tag_link_v1`（一个 link 一个文档，`subject_key`/`tag_id`/`org_id`）取出该标签的主体 key 列表，再 `terms(counterparty_name_norm)` 过滤。上限受 `max_terms_count`（默认 65536）约束。

---

## 6. 数据同步方式

### 6.1 三种方式对比

| | A. 应用双写（建议：事务性 outbox） | B. binlog CDC（Canal / Debezium） | C. 日志/事件驱动 |
|---|---|---|---|
| 实现 | 业务事务内写任务表，后台 worker 消费后重建 ES | 独立进程订阅 binlog，投递到 ES | 应用发消息到 MQ，消费者写 ES |
| 覆盖所有写入路径 | 需逐一挂接（本项目写入口少，可控） | 天然全覆盖（含手工 SQL） | 需逐一挂接 |
| 口径字段计算 | 直接复用 Java 业务方法，口径零偏差 | 消费端还要重新实现/调用同一套口径，且拿不到表头 join 的便利 | 同 A |
| 删除/级联删除 | 按 `statement_id` 删即可 | 需自行处理级联产生的孤儿文档 | 同 A |
| 一致性保障 | outbox 与业务同事务，至少一次 + 幂等 | 位点管理 + 重放 | 依赖 MQ |
| 本项目可行性 | 高 | **中偏低**：当前库为 MySQL 9.7，Canal 官方支持到 8.0，Debezium MySQL 连接器也未覆盖 9.x；且需新增长驻进程与 binlog 保留策略 | 低：项目只有库内 `StoredEvent`（sys/model/StoredEvent.java），没有 MQ |
| 运维成本 | 低（多一张表 + 一个定时任务） | 高（新组件、位点、延迟监控） | 中 |

**结论：一期选 A。** 只有当出现"绕过应用的批量数据修补/外部系统直写库"时，再评估 B；届时先确认生产 MySQL 版本与 CDC 工具的兼容性，不要把开发库版本当作生产版本。

### 6.2 同步粒度：按流水单重建

流水明细是"成批写入、整单合并、整单删除"的（BankStatementService.java:34-179，跨期/同账期合并会重排 `seq_no`、重算汇总）。因此不做逐行同步，而是：

- **单位**：`statement_id`
- **动作**：`REINDEX`（删该单全部文档 + bulk 写入当前全部明细） / `DELETE`（删该单全部文档）
- **触发源**：见 6.3
- **幂等**：文档 ID 用 `txn_id`，重复执行结果一致；`REINDEX` 前先 `delete_by_query(statement_id)`，避免合并后消失的行残留

### 6.3 必须覆盖的写入路径

| 路径 | 代码位置 | 同步动作 |
|---|---|---|
| OCR/Excel 导入（含同账期合并、跨期合并、序号重排） | StatementImportService.java:720 → BankStatementService.importStatement | `REINDEX statement_id` + 同户名其它单（D3 字典变化） |
| 手动新增流水单 | BankStatementController.java:194-212 | 无明细，仅登记别名/字典 |
| 手动修改表头（户名/账号/账期/组织） | :217-225 | `REINDEX statement_id`（去规范化字段） |
| 删除流水单（级联删明细） | :230-241 | `DELETE statement_id` |
| 历史序号修复 `renumberDuplicateSeqNo` | BankStatementService.java:215-242 | `REINDEX` 涉及的 `statement_id` |
| 分享/取消分享 | :1890、:1920 | 不改文档（可见性由查询期 `statement_id terms` 处理） |
| 组织迁移/组织树变更 | OrgScopeService | 可见性按 `org_id` 过滤，`org_id` 变更随表头更新走 `REINDEX` |
| 口径变更（取现词表、排除词、分类规则） | 常量与 `classifySummary` | 版本化重建：新索引 → 全量灌 → 别名切换 |

### 6.4 outbox 表

```sql
CREATE TABLE es_sync_task (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  statement_id BIGINT       NOT NULL,
  action       VARCHAR(16)  NOT NULL,           -- REINDEX / DELETE
  status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING', -- PENDING / RUNNING / DONE / FAILED
  retry_count  INT          NOT NULL DEFAULT 0,
  last_error   VARCHAR(500),
  create_time  DATETIME(6)  NOT NULL,
  update_time  DATETIME(6)  NOT NULL,
  UNIQUE KEY uk_es_task_stmt_action (statement_id, action),
  KEY idx_es_task_status (status, id)
);
```

要点：

- 业务事务内 `INSERT ... ON DUPLICATE KEY UPDATE status='PENDING'`，保证"业务提交 → 任务一定存在"；
- worker 用 `SELECT ... WHERE status='PENDING' ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED` 抢占（MySQL 8+ 支持），失败退避重试，超过阈值转 `FAILED` 并告警；
- 处理时先读最新 MySQL 数据再写 ES，因此**乱序/重复执行都安全**（最终一致）；
- 单实例部署时也可先用 `@Scheduled` 轮询；未来多实例时依赖 `SKIP LOCKED` 天然互斥，不需要 Redis 锁。项目已有 `GET_LOCK` 串行化先例（RiskDatabaseService.java:381-393），可复用同样的思路。

### 6.5 全量初始化与重建

1. 建 `bs_txn_v1`（`refresh_interval=-1`，`number_of_replicas=0`）；
2. 按 `bank_statement_transaction.id` 做 keyset 分页（`WHERE id > ? ORDER BY id LIMIT 5000`），join 表头取 `bank_name/org_id/account_holder`，在 Java 里用**与现网同一套方法**算口径字段；
3. bulk 1000~2000 条/批，失败重试；
4. 完成后 `_forcemerge?max_num_segments=1`、`refresh_interval=1s`；
5. 校验：总文档数 = 明细总行数；抽样 200 个流水单比对 count / sum；
6. 别名 `bs_txn` 指向新索引，旧索引保留一个版本用于回滚。

### 6.6 对账

- 每日离线：按 `statement_id` 比对 `count(*)`、`sum(amount_cents)`、`sum(amount_abs_cents where direction='出')`，差异 > 0 告警；
- 增量：近 7 天内导入的单必须一致；
- 漂移修复：直接对差异单投递 `REINDEX` 任务。

---

## 7. 查询迁移

### 7.1 代码结构

保持 Controller 与响应 DTO 完全不变（Web 与小程序共用，契约冻结），只在下面加一层可切换的实现：

```java
public interface TxnAnalysisRepository {
  DashboardStats dashboard(Scope scope, LocalDate from, LocalDate to, String holder);
  HolderAnalysis holderAnalysis(Scope scope, String holder);
  CounterpartyAnalysis counterparties(Scope scope, String holder);
  CashWithdrawalAnalysis cashWithdrawals(Scope scope, String holder);
  FrequentExpenseAnalysis frequentExpenses(Scope scope, String holder, int minCount, BigDecimal minAmount);
  ...
}
```

- `MysqlTxnAnalysisRepository`：把现有 Controller 里的循环原样搬过来（先做纯重构，行为不变）；
- `EsTxnAnalysisRepository`：把同样的入参翻译成 DSL；
- `scope` 只携带 `orgIds`、`sharedStatementIds`、`holder`，不再携带实体列表（顺手修 B3）；
- 开关：`admin3.analysis.provider=mysql|es|shadow`，再加 `admin3.analysis.es.endpoints=dashboard,analysis,frequent-expenses` 做接口级灰度；
- `shadow` 模式：MySQL 出结果直接返回，ES 异步跑同一查询并比对，只打日志不改响应。

### 7.2 各接口的 DSL 映射

**户名分析 `/analysis`（一次 `_search`，`size:0`）**

```json
{
  "query": {"bool": {"filter": [
    {"terms": {"org_id": [7,8,9]}},
    {"term": {"account_holder_norm": "广西某某商贸有限公司"}}
  ]}},
  "size": 0,
  "aggs": {
    "self": {"filter": {"term": {"is_self_transfer": true}},
      "aggs": {"amt": {"sum": {"field": "amount_abs_cents"}}}},
    "flow": {"filter": {"term": {"is_flow": true}},
      "aggs": {
        "income": {"filter": {"term": {"direction": "入"}},
          "aggs": {"amt": {"sum": {"field": "amount_cents"}}, "cnt": {"value_count": {"field": "txn_id"}}}},
        "expense": {"filter": {"term": {"direction": "出"}},
          "aggs": {"amt": {"sum": {"field": "amount_cents"}}, "cnt": {"value_count": {"field": "txn_id"}}}},
        "monthly": {"date_histogram": {"field": "trans_date", "calendar_interval": "1M",
          "min_doc_count": 0, "format": "yyyy-MM"}}
      }}
  }
}
```

注意：`value_count` 统计的是字段值个数，明细里 `txn_id` 唯一，等价于 `doc_count`；金额用 `amount_cents` 后除以 100 转 `BigDecimal`。

**高频支出 `/frequent-expenses`（阈值下推）**

```json
{
  "query": {"bool": {"filter": [
    {"terms": {"org_id": [7,8,9]}},
    {"term": {"direction": "出"}},
    {"term": {"is_self_transfer": false}}
  ], "must_not": [{"term": {"counterparty_name_norm": ""}}]}},
  "size": 0,
  "aggs": {
    "cp": {
      "terms": {"field": "counterparty_name_norm", "size": 200, "shard_size": 2000,
                "order": {"amt": "desc"}},
      "aggs": {
        "amt": {"sum": {"field": "amount_abs_cents"}},
        "keep": {"bucket_selector": {"buckets_path": {"c": "_count", "a": "amt"},
                 "script": "params.c > params.minCount && params.a > params.minAmountCents"}},
        "last": {"max": {"field": "trans_date"}},
        "holders": {"cardinality": {"field": "account_holder_norm"}},
        "stmts": {"cardinality": {"field": "statement_id"}}
      }
    },
    "excluded_blank": {"filter": {"term": {"counterparty_name_norm": ""}}},
    "excluded_self":  {"filter": {"term": {"is_self_transfer": true}}}
  }
}
```

这里的关键收益：**阈值进入 `bucket_selector`**，改阈值不再全量重扫；被排除的空户名/同名划转用 `filter` 聚合直接出数，不用回表。

**取现 `/cash-withdrawals`**

```json
{
  "query": {"bool": {"filter": [
    {"terms": {"statement_id": [18,19,20]}},
    {"term": {"is_cash_withdrawal": true}}
  ]}},
  "size": 0,
  "aggs": {
    "cnt": {"value_count": {"field": "txn_id"}},
    "total": {"sum": {"field": "amount_abs_cents"}},
    "max": {"max": {"field": "amount_abs_cents"}},
    "range": {"min": {"field": "trans_date"}},
    "items": {"top_hits": {"size": 8, "sort": [{"trans_date": "desc"}, {"txn_id": "desc"}]}}
  }
}
```

明细默认前 8 条用 `top_hits`；"查看全部"走单独的 `search` + `search_after` 分页。

**看板 `/dashboard`**：`date_histogram(day)` + `terms(summary_category)` + `terms(counterparty_name_norm, size:10, order by sum)` + `filter(amount_abs_cents >= 阈值)` 取 count + `top_hits(size:10)` 取大额明细。

**往来对手 `/counterparties`**：`terms(counterparty_name_norm)` 多子聚合（income/expense 的 count 与 sum），用 `bucket_selector` 只保留双向都有的对手，`order by` 总额降序。对手基数 6,192（实测），`size` 需按"全部双向对手"上调并设 `shard_size ≈ size * 3`；若结果被截断，改用 `composite` 分页拉全量后在客户端合并。

**对手明细 `/counterparties/detail`**：`term(counterparty_name_norm)` + 可选 `holder/account/date` 过滤 → `search_after` 分页；汇总用同一查询的 `size:0` 聚合。**同时在契约里补分页参数**（当前不分页，数据量大时必炸）。

**关键词分组 `/keyword-groups/analysis`**：每个启用分组生成一个查询（`bool.should` 的 `term(remark)`/`term(summary)`，方向过滤用 `direction`），用 `_msearch` 一次提交，返回命中数、命中金额、按关键词的 `filter` 聚合、月度直方图、`top_hits(500)`。

**`/account-holders`**：ES `terms(account_holder_norm)` + `cardinality(account_no_digits)` + `cardinality(statement_id)`，替代"加载全部表头实体"。

### 7.3 迁移顺序

1. 纯重构：把 Controller 中的内存聚合逻辑抽到 `MysqlTxnAnalysisRepository`，接口不变（行为零变化，可单独上线验证）；
2. 全量索引 + 对账通过；
3. `shadow` 双跑，比对差异；
4. 逐个接口切 `es`（先 `/frequent-expenses`、`/cash-withdrawals` 这类"口径已固化成布尔字段"的，再切 `/analysis`、`/dashboard`，最后切 `/keyword-groups/analysis`）；
5. 全量稳定后，MySQL 实现保留为降级通道，不删除。

### 7.4 不迁移的部分

| 模块 | 原因 |
|---|---|
| 风险标签统计/标签明细 | 数据在 `risk_tag`/`risk_tag_link`，量小，跨表 join，迁移收益为负 |
| 流水单列表/详情/上传/导出下载 | 走主键或小结果集，MySQL 足够；导出需要原文件与 `raw_ocr_text` |
| 网贷/风险库的批量重建 | P2 再评估：可用 `search_after` 投影替代全表加载，但属于离线任务，优先级低于在线接口 |
| 信用报告 | 与流水分析无关 |

---

## 8. 灰度与回滚

### 8.1 灰度四步

| 步骤 | 模式 | 通过标准 |
|---|---|---|
| S0 双跑比对 | `provider=shadow`，MySQL 出结果，ES 异步比对 | 抽样 ≥ 1,000 次请求，金额/笔数差异 = 0；Top-N 顺序差异为 0（金额相同按名称排序的并列项可容忍） |
| S1 单接口灰度 | `es.endpoints=frequent-expenses` | 该接口 P95 ≤ 200ms，错误率 < 0.1%，业务方抽查 3 个客户数值一致 |
| S2 按用户灰度 | 追加 `es.users` 白名单或 `es.ratio=10`（按 userId 取模） | 无用户反馈数值不一致；ES 侧慢查询为 0 |
| S3 全量 | 全部接口 `es` | 连续 7 天对账零漂移，MySQL 兜底演练通过 |

**比对口径**：每个接口定义可比较的"指纹"——笔数、总金额、按金额降序的 Top-20 名称与金额、取现笔数/总额/最大单笔、被排除笔数。只有指纹一致才视为通过（只比总量会漏掉分组错误）。

### 8.2 回滚

1. **配置级回滚**：`admin3.analysis.provider=mysql`（或从 `es.endpoints` 移除该接口），重启生效；建议把该开关放进环境变量（deploy/admin3.env）以便不改包回滚；
2. **熔断降级**：ES 客户端设 3s 超时 + 连续失败计数，超阈值自动走 MySQL 实现并打 WARN（避免 ES 抖动直接打挂分析页）；
3. **索引回滚**：别名 `bs_txn` 指回上一版本索引（`bs_txn_v0`），只需一次 `POST _aliases`，不重建数据；
4. **数据回滚**：ES 全量派生数据，删索引不影响业务；MySQL 是唯一事实源，禁止任何"从 ES 回写 MySQL"的逻辑。

### 8.3 回滚演练清单

- 停掉 ES 进程，验证 5 个分析接口仍可用（走降级）且页面不报错；
- 把别名指回旧版本，验证查询正常；
- 在 outbox 里塞入一批失败任务，验证重试与告警；
- 人为改一条 ES 文档金额，验证次日对账能发现并自动修复。

---

## 9. 运维、成本与风险

### 9.1 部署形态与规格

| 方案 | 说明 | 适用 |
|---|---|---|
| 同机部署 | 与应用、MySQL 共用一台机器 | 仅用于联调/灰度验证，不建议长期 |
| 独立单节点（推荐起步） | 4C8G 起，SSD 100GB；ES 堆 2~4GB（≤ 物理内存 50%，且 ≤ 30GB 开指针压缩） | 1000 万文档以内 |
| 3 节点集群 | 每节点 4C8G，1 主 1 副 | 分析不可接受降级、或文档数 > 5000 万 |

**资源冲突提醒**：生产环境现状是应用 + MySQL 同机（application-prod.yml:3），MySQL `innodb_buffer_pool_size` 仅 128MB（实测）。再叠加 ES 的堆与 page cache 会互相挤压，优先给 ES 独立节点；若必须同机，先把 MySQL buffer pool 上调并留出 ES 的 page cache。

### 9.2 监控

| 类别 | 指标 | 告警阈值 |
|---|---|---|
| 集群 | `cluster_status`（单节点允许 yellow）、节点数 | red / 节点掉线 |
| JVM | 堆使用率、GC 时间、`breaker` 触发 | 堆 > 85%、写拒绝 > 0 |
| 查询 | 各接口 P95/P99、`search` 被拒绝数、慢查询日志（> 1s） | P95 > 500ms 持续 5 分钟 |
| 同步 | outbox `PENDING` 积压、`FAILED` 数、同步延迟 | 积压 > 100 或最新任务延迟 > 5 分钟 |
| 对账 | 按 statement 的 count/sum 差异数 | 差异 > 0 |

日志与现有 access log 一并采集（deploy/application-prod.yml:40-45）。

### 9.3 安全

- ES 8 默认开启安全：启用 TLS + 内置用户/API Key，应用用专用 `admin3_writer`/`admin3_reader` 角色（最小权限：`read`、`write`、`manage` 仅限 `bs_txn*`）；
- 9200 不对外暴露，只监听内网/本机；
- 索引不含 OCR 原文，敏感字段（账号）不做全文检索，避免误检索泄露；
- 应用侧保留现有权限注解（`@RequiresPermissions`），ES 只是数据源，不承担鉴权。

### 9.4 成本

| 项 | 自建（云主机） | 托管（Elastic Cloud / 云厂商 ES） |
|---|---|---|
| 计算 | 4C8G 一台 | 同规格托管实例 |
| 存储 | 100GB SSD，按 10 美元/100GB 量级 | 按量计费，通常高于自建 |
| 许可 | 基础功能免费（Basic） | 含在托管费用中 |
| 人力 | 需自行负责升级、快照、容量规划 | 平台负责，但仍需自身 mapping/查询调优 |

粗算：1000 万明细文档约 8~15GB（含索引与副本），单节点 100GB 盘可支撑数年增长；成本主要不是存储，而是**运维注意力**（mapping 变更、重建、监控）与一台额外机器的固定支出。若只是为本项目单租户使用，这笔成本需要业务确认是否值得。

### 9.5 风险登记

| 风险 | 影响 | 概率 | 缓解 |
|---|---|---|---|
| 口径字段与 Java 不一致 | 金额/笔数偏差，最严重 | 中 | 索引期直接调用现网方法；shadow 双跑 + 每日对账 |
| 账户字典变化未触发重算 | `is_self_transfer` 漏判，同名划转被计入 | 中 | 导入时按户名扩大重建范围；对账覆盖该指标 |
| 高基数 `terms` 聚合截断 | 对手 TOP 结果不准（默认 `shard_size`） | 中 | 显式 `shard_size`、`doc_count_error_upper_bound` 监控；超过阈值改 `composite` |
| 金额精度 | 大额合计出现小数误差 | 低 | 用 `amount_cents`（long），Java 侧 `BigDecimal` |
| 单节点故障 | 分析接口不可用 | 中 | 熔断降级到 MySQL；后续上 3 节点 |
| 资源争抢（同机 MySQL/应用） | 全站变慢 | 中 | 独立节点；先调大 MySQL buffer pool |
| mapping 变更需重建 | 灰度期数据要重灌 | 中 | 别名切换、版本化索引名、重建脚本幂等 |
| 同步积压 | 新导入数据在分析页看不到 | 中 | 积压告警；导入后前端可提示"分析数据同步中" |
| CDC 工具与 MySQL 9.7 不兼容 | 方案 B 不可用 | 高（若选 B） | 一期不选 CDC |
| 小程序/Web 契约变化 | 双端同时改 | 低 | 响应 DTO 冻结，只换取数实现 |

---

## 10. 落地阶段与验收

> 仅列顺序与产出物，不排工期。

**P0 不引入 ES 的止血改造**
- `BankStatement.rawOcrText` 改 `@Basic(fetch = LAZY)`（或拆出摘要表），修 B3；
- `visibleStatementIds()` 改为只查 ID 的投影查询；
- 分析页 5 个接口的服务端结果缓存（Caffeine，key = userId + 可见范围版本 + holder + 参数，TTL 分钟级），修 B1；
- `/counterparties/detail` 增加分页参数并发版；
- 给 `(statement_id, direction)`、`(statement_id, counterparty_name)` 评估组合索引。
- 验收：50 万行数据下各分析接口 P95 < 1s，页面切换客户后首屏 < 2s，堆峰值 < 1GB。

**P1 ES 底座**
- 部署 ES 8.x（单节点，安全开启），建 `bs_txn_v1` 与别名；
- 写全量灌数脚本（keyset + bulk + 校验）；
- 抽出 `TxnAnalysisRepository` 并完成 MySQL 实现的行为等价重构。
- 验收：文档数 = 明细数；抽样 200 单 count/sum 零差异。

**P2 同步与灰度**
- `es_sync_task` outbox + worker，覆盖第 6.3 节全部写入路径；
- `shadow` 双跑与比对报表；
- 先切 `/frequent-expenses`、`/cash-withdrawals`，再切 `/analysis`、`/dashboard`。
- 验收：S0~S2 通过标准全部满足；熔断降级演练通过。

**P3 收尾**
- 切 `/counterparties`、`/keyword-groups/analysis`；
- 对账任务与告警接入；
- 评估网贷/风险库离线重建改走 `search_after` 投影。
- 验收：连续 7 天对账零漂移；MySQL 实现保留为降级通道。

---

## 附录 A：本文使用的实测数据

```text
bank_statement                    33 行   data 3.3MB  index 0.1MB
bank_statement_transaction    51,978 行   data 9.2MB  index 9.7MB
平均明细/单                        1,575
不同对手名基数                     6,192
raw_ocr_text 长度              avg 65.1KB  max 264.8KB  total 1.9MB
cash 方向明细行                   27,722
EXPLAIN ANALYZE 全表聚合            47.5ms
EXPLAIN ANALYZE 全表扫描            18.5ms
MySQL 版本 9.7.0 / binlog ROW / innodb_buffer_pool_size 128MB
```

## 附录 B：需要业务确认的口径问题

1. 取现关键词表调整后，历史统计是否必须同步变化（决定"重建索引"还是"查询期脚本"）；
2. "同名内部划转"是否只按单客户（同一户名）判定——现状是"对手名=本单户名"或"对手账号属于同户名的其它账户"，不支持跨户名；
3. 分析结果的实时性要求：导入后是否允许数秒级延迟（决定是否需要导入后同步等待重建完成）；
4. 是否真要"按摘要/备注自由检索流水"——这是 ES 相对预聚合表最不可替代的能力，若不需要，方案 A（预聚合表）的成本更低。
