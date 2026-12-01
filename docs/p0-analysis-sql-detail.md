# P0 详细方案：把"整户流水拉进内存统计"改成"库里聚合"

> 目标：分析接口不再把某个客户（或可见范围）的全部明细行取回 JVM，而是让 MySQL 直接返回聚合结果（几十行），Java 只做装配。
> 适用范围：`BankStatementController` 的 7 个分析接口、`KeywordAnalysisService`、若干明细列表。
> 数据与耗时均为本地库实测（52k 明细 / 33 份流水单，MySQL 9.7，buffer pool 128MB）。

---

## 1. 总原则

| 原则 | 说明 |
|---|---|
| 行数据不出库 | 任何接口的结果集大小必须是"聚合行数"（分类数/月数/对手数/页大小），不能是"明细行数" |
| 口径分三类落位 | **行内可判定** → 物化列；**依赖可见账户字典** → 每次请求的几十行派生表 JOIN；**依赖外部小表** → `NOT EXISTS` |
| 保留现有 DTO | Web 与小程序共用响应结构，字段名、含义不变；只新增分页字段 |
| 小结果集可以回 Java | 月度补齐、排序 tie-breaker、金额格式化继续在 Java 做，因为只有几十行 |
| 一致性用 SQL 精确表达 | 金额用 `DECIMAL` 求和（MySQL 精确），不做 double 转换 |

---

## 2. 为什么现在必须把整户拉出来

三个原因，缺一不可解释：

1. **过滤条件在 Java 里**：同名划转剔除（`isSelfTransfer`，[BankStatementController.java](file:///d:/code/admin3/admin3-server/src/main/java/tech/wetech/admin3/controller/BankStatementController.java#L1131-L1142)）、取现判定（12 个取现词 × 4 个字段 + 3 组排除词，:772-789）、消费型对手排除（`consumerNameKeys`）、摘要分类（`classifySummary` :1449-1472）——SQL 的 `WHERE` 里根本没有这些条件，只能先全取回来再筛。
2. **聚合也在 Java 里**：月度、对手分组、Top-N 都是 `HashMap` 累积（:446-474、:956-1012）。
3. **取数入口只有一个**：所有接口都走 `TransactionLiteQueryService.findByStatementIds()`（[TransactionLiteQueryService.java](file:///d:/code/admin3/admin3-server/src/main/java/tech/wetech/admin3/ocrApi/service/TransactionLiteQueryService.java#L51-L74)），一次性把范围内全部列全量取出。

所以 P0 的本质不是"加索引"，而是**把 WHERE 和 GROUP BY 搬回 SQL**，索引才有意义。

---

## 3. 改造后的数据流

```
改造前：visibleStatementIds() → findAll(实体, 含 65KB LOB) → SELECT * 明细 N 行 → Java 循环 N 次 → DTO
改造后：scope 查询(≤ 语句数行) + 账户字典(≤ 语句数行) → 聚合 SQL(返回 k 行) → Java 装配 DTO
```

单次请求的行数对比（以实测最大的客户"李秋龙"为例：2 份流水单、24,187 笔）：

| 环节 | 改造前 | 改造后 |
|---|---|---|
| 表头实体 | 2 个实体（含 `raw_ocr_text`，约 130KB） | 0（只查需要的列） |
| 明细行传输 | **24,187 行 × 13 列**（≈ 4.5MB） | **0 行** |
| 聚合结果 | 在 JVM 累积 24,187 次 | 13 行（月度） |
| 单次扫描 SQL 耗时 | 35.5ms（实测） | 79ms（实测，多了一次聚合） |
| 客户端/堆成本 | 2.4 万个对象 | 13 个对象 |

注意：**库里聚合并不会让单条 SQL 更快**（实测反而从 35.5ms 涨到 79ms），它的价值在于把"随明细数线性增长的传输与堆占用"变成常数。真正让 SQL 变快要靠后面的索引与范围收窄；两者解决的是不同问题，不要混为一谈。

---

## 4. 口径怎么落库

### 4.1 三类口径与落位方式

| 口径 | 现在 | 改造后 | 为什么 |
|---|---|---|---|
| 对手名归一化（去空白 + 小写） | `normalizeCounterpartyName()` 每行调用 | **物化列** `counterparty_name_norm` | 实测：分组时用 `LOWER(REPLACE(...))` 表达式从 47ms 涨到 83ms，且无法建索引 |
| 户名归一化 | 同上 | **物化列** `bank_statement.account_holder_norm` | 用于户名筛选与同名判定 |
| 对方账号数字 | `digitsOnly()` | **物化列** `counterparty_account_digits` | 自转账号比对要用，且要能建索引 |
| 同名内部划转 | `isSelfTransfer()` | **查询期 SQL 表达**（不物化） | 依赖"当前用户可见账户字典"，随可见范围变化，物化必然错 |
| 取现判定 | `cashText()` + 关键词 | **物化列** `is_cash_withdrawal` + `cash_flag` + `cash_keywords` | 依赖表头的银行编码（第三方钱包排除），且每行要跑 4 字段 × 20 词的 `contains` |
| 摘要分类 | `classifySummary()` | **物化列** `summary_category` | 5 个分支 20 个 `contains`，且是看板唯一分组维度 |
| 是否计收支（`其他`） | `"其他".equals(direction)` | 查询期 `COALESCE(direction,'')<>'其他'` | 判断简单，不值得多一列 |
| 消费型对手 | `consumerNameKeys()`（风险库集合） | 查询期 `NOT EXISTS (SELECT 1 FROM risk_counterparty ...)` | 集合会随风险库重建变化，不能物化进流水 |

**核心结论：只物化"读者无关"的列；"跟谁在看有关"的口径一律查询期算。**

### 4.2 新增列（DDL）

```sql
-- bank_statement_transaction：派生列
ALTER TABLE bank_statement_transaction
  ADD COLUMN counterparty_name_norm       VARCHAR(128) NULL COMMENT '对手户名归一化（去空白+小写），等价 normalizeCounterpartyName' ,
  ADD COLUMN counterparty_account_digits  VARCHAR(64)  NULL COMMENT '对方账号仅数字' ,
  ADD COLUMN summary_category             VARCHAR(32)  NULL COMMENT '摘要分类：工资/利息/手续费/转账/消费/其他' ,
  ADD COLUMN cash_flag                    TINYINT      NOT NULL DEFAULT 0 COMMENT '0=非取现 1=取现 2=钱包提现排除' ,
  ADD COLUMN cash_keywords                VARCHAR(64)  NULL COMMENT '命中的取现关键词，逗号分隔' ,
  ALGORITHM=INSTANT, LOCK=NONE;

CREATE INDEX idx_tx_norm_name    ON bank_statement_transaction (counterparty_name_norm);
CREATE INDEX idx_tx_cash         ON bank_statement_transaction (cash_flag, statement_id);
CREATE INDEX idx_tx_stmt_dir_date ON bank_statement_transaction (statement_id, direction, trans_date);
CREATE INDEX idx_tx_stmt_norm    ON bank_statement_transaction (statement_id, counterparty_name_norm);

-- bank_statement：归一化与字典列
ALTER TABLE bank_statement
  ADD COLUMN account_holder_norm VARCHAR(128) NULL COMMENT '户名归一化' ,
  ADD COLUMN account_no_digits   VARCHAR(64)  NULL COMMENT '账号仅数字' ,
  ALGORITHM=INSTANT, LOCK=NONE;

CREATE INDEX idx_bs_holder_norm ON bank_statement (account_holder_norm);
```

`is_cash_withdrawal` 合并成 `cash_flag` 三态，是因为"命中取现词但属于钱包提现"要单独计数（接口里的 `excludedWalletCount`），一个布尔装不下。

### 4.3 回填

已有数据用一次性脚本回填，可重复执行（沿用 `deploy/sql/` 里用存储过程判断索引是否存在的风格）：

```sql
-- 归一化：当前库里对手名只含 ASCII 空白与全角空格（实测 2645 行含 ASCII 空白、1 行含全角空格、0 行 NBSP）
UPDATE bank_statement_transaction
SET counterparty_name_norm = LOWER(REPLACE(REPLACE(counterparty_name, ' ', ''), '　', '')),
    counterparty_account_digits = REGEXP_REPLACE(counterparty_account, '[^0-9]', '')
WHERE counterparty_name_norm IS NULL OR counterparty_account_digits IS NULL;

UPDATE bank_statement
SET account_holder_norm = LOWER(REPLACE(REPLACE(account_holder, ' ', ''), '　', '')),
    account_no_digits   = REGEXP_REPLACE(account_no, '[^0-9]', '')
WHERE account_holder_norm IS NULL OR account_no_digits IS NULL;
```

`summary_category`、`cash_flag`、`cash_keywords` 必须用**同一套 Java 方法**回填（它们依赖表头的 `bank_code/bank_name` 与关键词表），做法：写一个一次性 Runner（参考现有 [BankStatementSeqRepairRunner.java](file:///d:/code/admin3/admin3-server/src/main/java/tech/wetech/admin3/ocrApi/config/BankStatementSeqRepairRunner.java)），按 `id > lastId LIMIT 5000` 分页读、算、批量 `UPDATE`，不加载实体关联。

### 4.4 为什么不用 MySQL 生成列

实测（MySQL 9.7，临时表验证）：

| 表达式 | 结果 | 问题 |
|---|---|---|
| `LOWER(REPLACE(REPLACE(name,' ',''),'　',''))` | `A B　c` → `abc` ✅ | 与 Java 一致 |
| `REGEXP_REPLACE(name,'[[:space:]]','')` | `A B　c` → `ABc` ❌ | MySQL 的 `[[:space:]]` **不包含 U+3000 全角空格**；且未转小写 |

更关键的是：`cash_flag`、`summary_category` 依赖表头字段与业务词表，生成列无法跨表，词表一改就得 `ALTER TABLE`。所以统一由写入方（Java）填值，词表版本变化时跑一次回填任务。

### 4.5 关键词/分类规则变更怎么办

- 规则常量集中在 `BankStatementController`（:772-789、:1449-1472）。改造时把这组常量抽到 `TransactionRuleConstants`，**写入、回填、接口返回的 `keywords` 字段共用同一份**，避免三处漂移。
- 变更流程：改常量 → 升 `RULE_VERSION` → 触发回填 Runner（只更新 `cash_flag`/`summary_category`）→ 清分析缓存。
- 回填期间接口只读旧标志位，结果暂时是旧口径，可接受（与今天改代码重启发版的效果一致）。

### 4.6 同名内部划转：用 SQL 精确复现"可见范围"语义

现有实现里有一个容易被忽略的细节：`/counterparties`、`/counterparties/detail`、`/frequent-expenses` 的自转判定用的是**当前用户可见的**账户字典（`accountOwner` 由 `findAll(spec)` 的可见流水单构建，:545-551、:686-692），而 `/analysis` 只按"对手名 = 本单户名"判定。两者语义不同，迁移时必须分别保留：

```sql
-- A. /analysis 的口径：只按名称
AND NOT (
  COALESCE(s.account_holder_norm,'') <> ''
  AND t.counterparty_name_norm = s.account_holder_norm
)

-- B. /counterparties、/detail、/frequent-expenses 的口径：名称 或 可见账户
LEFT JOIN (
  SELECT DISTINCT s2.account_holder_norm AS holder_norm, s2.account_no_digits AS digits
  FROM bank_statement s2
  WHERE (COALESCE(s2.org_id, 1) IN (:orgIds) OR s2.id IN (:sharedIds))
    AND COALESCE(s2.account_no_digits,'') <> ''
) vo
  ON vo.holder_norm = s.account_holder_norm
 AND vo.digits      = t.counterparty_account_digits
-- 自转 = (t.counterparty_name_norm = s.account_holder_norm) OR vo.digits IS NOT NULL
```

`vo` 是语句级派生表（行数 = 流水单数，几十到几千），不是明细级，所以这个 JOIN 很轻。

---

## 5. 可见范围（scope）改造

现在 `visibleStatementIds()`（:1424-1444）的副作用有三个：加载全部实体、把 `raw_ocr_text` 一起读、生成可能上千个 ID 的 `IN (...)`。

改成两件事：

1. **不再取 ID 列表**，把范围写成可复用的 SQL 片段（JOIN 表头），从根本上消掉超大 `IN`：

```sql
FROM bank_statement_transaction t
JOIN bank_statement s ON s.id = t.statement_id
WHERE ( COALESCE(s.org_id, 1) IN (:orgIds) OR s.id IN (:sharedIds) )
```

2. 只有明细页/导出确实需要 ID 时，才用**投影查询**取 `id/account_no_digits/account_holder_norm/...`，不再查 `SELECT *`。

同时把 `raw_ocr_text` 改懒加载（[BankStatement.java](file:///d:/code/admin3/admin3-server/src/main/java/tech/wetech/admin3/ocrApi/model/BankStatement.java#L124-L128)）：

```java
@Lob
@Basic(fetch = FetchType.LAZY)
@Column(columnDefinition = "LONGTEXT")
private String rawOcrText;
```

> 需要确认项目已开启 Hibernate 字节码增强（pom 中 `hibernate-enhance-maven-plugin` 已配置 `enableLazyInitialization=true`），否则 `@Basic(fetch=LAZY)` 对基本类型不生效。若担心生效性，更稳的做法是**把 OCR 原文拆到独立表** `bank_statement_raw(statement_id, raw_text)`，主表彻底不带大字段。

---

## 6. 逐接口 SQL

以下 `:orgIds`/`:sharedIds` 为第 5 节的范围参数，`s` 为表头别名。

### 6.1 首页看板 `GET /bank-statements/dashboard`

现在：一次取区间内全部明细 → 6 个内存 Map（:282-368）。改造后 5 条小 SQL：

```sql
-- ① 核心指标（区间内全部行，含「其他」；与 Java 逐行累加等价）
SELECT COUNT(*) AS total_count,
       SUM(CASE WHEN COALESCE(t.direction,'') <> '其他' AND t.amount >= 0 THEN t.amount ELSE 0 END) AS total_income,
       SUM(CASE WHEN COALESCE(t.direction,'') <> '其他' AND t.amount <  0 THEN -t.amount ELSE 0 END) AS total_expense,
       SUM(CASE WHEN t.trans_date = CURDATE() THEN 1 ELSE 0 END) AS today_count,
       SUM(CASE WHEN ABS(COALESCE(t.amount,0)) >= :anomalyThreshold THEN 1 ELSE 0 END) AS anomaly_count
FROM bank_statement_transaction t JOIN bank_statement s ON s.id = t.statement_id
WHERE (COALESCE(s.org_id,1) IN (:orgIds) OR s.id IN (:sharedIds))
  AND t.trans_date BETWEEN :from AND :to;

-- ② 每日收支（排除「其他」；缺失日期由 Java 补齐，行数 = 天数）
SELECT t.trans_date AS d,
       SUM(CASE WHEN t.amount >= 0 THEN t.amount ELSE 0 END) AS income,
       SUM(CASE WHEN t.amount <  0 THEN -t.amount ELSE 0 END) AS expense
FROM ... WHERE 同① AND COALESCE(t.direction,'') <> '其他'
GROUP BY t.trans_date;

-- ③ 流水构成（物化列直接分组）
SELECT summary_category AS name, SUM(ABS(t.amount)) AS amount
FROM ... WHERE 同①
GROUP BY summary_category;

-- ④ 对手 TOP10（注意：看板原逻辑按 TRIM 后的原名分组，大小写敏感，不含「其他」过滤）
SELECT TRIM(t.counterparty_name) AS name, SUM(ABS(t.amount)) AS amount
FROM ... WHERE 同① AND COALESCE(TRIM(t.counterparty_name),'') <> ''
GROUP BY TRIM(t.counterparty_name)
ORDER BY amount DESC LIMIT 10;

-- ⑤ 最近大额（排序注意：NULL 日期排最后）
SELECT t.id, t.statement_id, t.trans_date, t.amount, t.counterparty_name, t.summary
FROM ... WHERE 同① AND ABS(COALESCE(t.amount,0)) >= :anomalyThreshold
ORDER BY (t.trans_date IS NULL), t.trans_date DESC, t.id DESC
LIMIT 10;
```

`holders` 仍取自可见流水单的户名（表头查询，`SELECT DISTINCT account_holder`），不要从明细里 `DISTINCT` 出来——前者包含没有明细的单，语义更贴近现状。

**兼容要点**：`totalCount` 是区间内全部行（含 `其他`），`totalIncome/Expense` 排除 `其他`——SQL 里用 `CASE` 而不是 `WHERE`，否则会算错总数。

### 6.2 户名分析 `GET /bank-statements/analysis`

现在：取该户名全部明细（实测最大 24,187 行）→ 逐月累积 + 自转剔除 + 每单概览（:427-499）。改造后：

```sql
-- ① 汇总 + 自转（一次扫）
SELECT COUNT(*) AS total_count,
       SUM(CASE WHEN COALESCE(t.direction,'')='其他' THEN 0 WHEN t.amount >= 0 THEN t.amount ELSE 0 END) AS income,
       SUM(CASE WHEN COALESCE(t.direction,'')='其他' THEN 0 WHEN t.amount <  0 THEN -t.amount ELSE 0 END) AS expense,
       SUM(CASE WHEN COALESCE(t.direction,'')='其他' THEN 0 WHEN t.amount >= 0 THEN 1 ELSE 0 END) AS income_count,
       SUM(CASE WHEN COALESCE(t.direction,'')='其他' THEN 0 WHEN t.amount <  0 THEN 1 ELSE 0 END) AS expense_count,
       SUM(CASE WHEN <自转A> THEN 1 ELSE 0 END) AS self_count,
       SUM(CASE WHEN <自转A> THEN ABS(COALESCE(t.amount,0)) ELSE 0 END) AS self_amount
FROM ... WHERE scope AND s.account_holder_norm = :holderNorm;

-- ② 月度（自转剔除后；仅 trans_date 非空）
SELECT DATE_FORMAT(t.trans_date,'%Y-%m') AS ym, COUNT(*) AS txn_count, ... 
FROM ... WHERE scope AND holder AND NOT <自转A> AND t.trans_date IS NOT NULL
GROUP BY ym ORDER BY ym;
```

**账户概览**（日均余额、最高余额、结息）不要取消，但改成"按天一行"：

```sql
-- 每日日末余额：行数 = 账期天数（≈365），不再 = 明细笔数（≈1575）
SELECT statement_id, trans_date, balance FROM (
  SELECT t.statement_id, t.trans_date, t.balance,
         ROW_NUMBER() OVER (
           PARTITION BY t.statement_id, t.trans_date
           ORDER BY (t.trans_time IS NULL), t.trans_time DESC,
                    (t.seq_no   IS NULL), t.seq_no   DESC, t.id DESC) AS rn
  FROM bank_statement_transaction t
  WHERE t.statement_id IN (:statementIds)
    AND t.balance IS NOT NULL AND t.trans_date IS NOT NULL
) x WHERE rn = 1 ORDER BY statement_id, trans_date;
```

配合两条小查询：

```sql
-- 首笔/末笔（期初、期末余额）
SELECT statement_id, trans_date, balance, amount FROM (... ROW_NUMBER 升序 rn=1 ...) x;
SELECT statement_id, trans_date, balance FROM (... ROW_NUMBER 降序 rn=1 ...) x;

-- 结息明细（命中极少，行数很少）
SELECT t.statement_id, t.id, t.trans_date, t.amount, t.direction, t.counterparty_name, t.summary
FROM ... WHERE t.statement_id IN (:ids)
  AND (t.summary LIKE '%结息%' OR t.summary LIKE '%利息%'
    OR t.counterparty_name LIKE '%结息%' OR t.counterparty_name LIKE '%利息%');
```

`buildCarryIns`（:1194-1232）、日均余额的逐日累加、`note` 文案仍在 Java 完成——输入只有"每单 ≤ 天数行"，成本与明细量无关。

**兼容要点**：`overview` 里的 `maxBalanceTxn` 今取"余额最大且并列时取较晚一笔"（`>=` 判定，:1337-1344），SQL 用 `ORDER BY balance DESC, 排序键 DESC LIMIT 1` 复现；若不同时处理好并列，会偶发显示另一笔同日大额。

### 6.3 往来对手 `GET /bank-statements/counterparties`

现在：全量明细 → 内存分组（:566-632），还要把消费型对手（风险库集合）在内存里 `contains` 剔除。

```sql
SELECT t.counterparty_name_norm AS name_key,
       MIN(TRIM(t.counterparty_name))    AS display_name,      -- 展示名（见下方差异说明）
       COUNT(*)                                                  AS txn_count,
       SUM(CASE WHEN t.direction='入' THEN 1 ELSE 0 END)         AS income_count,
       SUM(CASE WHEN t.direction='入' THEN ABS(t.amount) ELSE 0 END) AS income_total,
       SUM(CASE WHEN t.direction='出' THEN 1 ELSE 0 END)         AS expense_count,
       SUM(CASE WHEN t.direction='出' THEN ABS(t.amount) ELSE 0 END) AS expense_total,
       MAX(t.trans_date)                                          AS last_date,
       COUNT(DISTINCT t.statement_id)                             AS statement_count,
       COUNT(DISTINCT NULLIF(TRIM(s.account_holder),''))          AS holder_count,
       SUM(CASE WHEN <自转B> THEN 1 ELSE 0 END)                   AS self_count,
       SUM(CASE WHEN <自转B> THEN ABS(t.amount) ELSE 0 END)       AS self_amount
FROM bank_statement_transaction t
JOIN bank_statement s ON s.id = t.statement_id
LEFT JOIN <可见账户派生表 vo> ON ...
WHERE scope
  AND COALESCE(TRIM(t.counterparty_name),'') <> ''
  AND NOT EXISTS (SELECT 1 FROM risk_counterparty rc
                  WHERE rc.org_id = :dataOrgId AND rc.consumer = 1
                    AND rc.name_key = t.counterparty_name_norm)
GROUP BY t.counterparty_name_norm
HAVING income_count > 0 AND expense_count > 0
ORDER BY (income_total + expense_total) DESC, name_key ASC;
```

顶部的 `groups`/`dualCount`/`totalTxn`/`excludedBlank` 用一条汇总 SQL 取：

```sql
SELECT COUNT(DISTINCT t.counterparty_name_norm) AS groups,
       SUM(CASE WHEN COALESCE(TRIM(t.counterparty_name),'') = '' THEN 1 ELSE 0 END) AS excluded_blank,
       SUM(CASE WHEN t.direction IN ('入','出') THEN 1 ELSE 0 END) AS total_txn,
       SUM(CASE WHEN t.direction='入' THEN ABS(t.amount) ELSE 0 END) AS total_income,
       SUM(CASE WHEN t.direction='出' THEN ABS(t.amount) ELSE 0 END) AS total_expense
FROM ... WHERE scope AND NOT EXISTS(消费型对手);
```

**兼容要点**：`groups` 的口径是"非空、非消费型的对手名数量"，**不要求双向**（只有"其他"方向的对手也会计入 `groups` 但不进 `items`），所以必须用 `COUNT(DISTINCT)` 而不是 `HAVING` 之后的行数。

### 6.4 对手明细 `GET /counterparties/detail`

现在：全量明细 → 逐行过滤（:707-752），**返回不分页**。

```sql
-- ① 汇总（不分页）
SELECT COUNT(*) AS total_count,
       SUM(CASE WHEN t.direction='入' THEN 1 ELSE 0 END) AS income_count,
       SUM(CASE WHEN t.direction='入' THEN ABS(t.amount) ELSE 0 END) AS income_total,
       SUM(CASE WHEN t.direction='出' THEN 1 ELSE 0 END) AS expense_count,
       SUM(CASE WHEN t.direction='出' THEN ABS(t.amount) ELSE 0 END) AS expense_total,
       SUM(CASE WHEN <自转B> THEN 1 ELSE 0 END) AS self_count,
       SUM(CASE WHEN <自转B> THEN ABS(t.amount) ELSE 0 END) AS self_amount,
       MIN(TRIM(t.counterparty_name)) AS display_name
FROM ... WHERE scope AND t.counterparty_name_norm = :nameKey
  AND t.direction IN ('入','出')
  AND (:holderNorm IS NULL OR s.account_holder_norm = :holderNorm)
  AND (:accountDigits IS NULL OR s.account_no_digits = :accountDigits)
  AND (:from IS NULL OR t.trans_date >= :from)
  AND (:to   IS NULL OR t.trans_date <= :to);

-- ② 明细分页（新增 LIMIT）
SELECT ... FROM ... WHERE 同① ORDER BY t.trans_date ASC, t.id ASC LIMIT :size OFFSET :offset;
```

索引：`idx_tx_norm_name(counterparty_name_norm)` + `idx_tx_stmt_norm`。

### 6.5 取现记录 `GET /cash-withdrawals`

现在：全量明细 → 逐行跑 4 字段 × 12 词 + 3 组排除（:839-883）。

```sql
SELECT COUNT(*) AS cnt,
       SUM(ABS(t.amount)) AS total_amount,
       MAX(ABS(t.amount)) AS largest_amount,
       MIN(t.trans_date)  AS start_date,
       MAX(t.trans_date)  AS end_date
FROM bank_statement_transaction t JOIN bank_statement s ON s.id = t.statement_id
WHERE scope AND (s.account_holder_norm = :holderNorm OR :holderNorm IS NULL)
  AND t.cash_flag = 1;   -- 取现（存款/费用/钱包排除已在写入时判定）

-- 钱包提现排除笔数
SELECT COUNT(*) FROM ... WHERE scope AND holder AND t.cash_flag = 2;

-- 明细（默认前 8 条；「查看全部」走分页）
SELECT t.id, t.statement_id, t.trans_date, ABS(t.amount) AS amount,
       COALESCE(NULLIF(t.summary,''), NULLIF(t.purpose,''), NULLIF(t.postscript,''), t.remark, '') AS text,
       t.cash_keywords, s.bank_name, s.account_no, s.account_holder
FROM ... WHERE ... AND t.cash_flag = 1
ORDER BY (t.trans_date IS NULL), t.trans_date DESC, t.id DESC
LIMIT :offset, :size;
```

**兼容要点**：原判定的"支出"口径是 `"出".equals(direction) || (direction == null && amount < 0)`，且随后又排除 `其他`；`cash_flag` 必须由**同一段逻辑**在写入时算好，否则口径会漂移。`cash_keywords` 保留"去掉被长词覆盖后的命中词"逻辑（:1057-1075），存成逗号串，接口里 split 即可。

### 6.6 高频支出 `GET /frequent-expenses`

现在：全量明细 → 分组 → 阈值后置（:956-1012），改阈值要重扫。

```sql
SELECT t.counterparty_name_norm AS name_key,
       MIN(TRIM(t.counterparty_name)) AS display_name,
       COUNT(*) AS expense_count,
       SUM(ABS(t.amount)) AS expense_total,
       MAX(t.trans_date) AS last_date,
       COUNT(DISTINCT t.statement_id) AS statement_count,
       COUNT(DISTINCT NULLIF(TRIM(s.account_holder),'')) AS holder_count
FROM bank_statement_transaction t JOIN bank_statement s ON s.id = t.statement_id
LEFT JOIN <可见账户派生表 vo> ON ...
WHERE scope AND t.direction = '出'
  AND COALESCE(TRIM(t.counterparty_name),'') <> ''
  AND NOT <自转B>
GROUP BY t.counterparty_name_norm
HAVING expense_count > :minCount AND expense_total > :minAmount
ORDER BY expense_total DESC, name_key ASC
LIMIT :size OFFSET :offset;
```

配套"分母"与"排除数"：

```sql
SELECT SUM(CASE WHEN t.direction='出' THEN 1 ELSE 0 END) AS scanned_expense,
       SUM(CASE WHEN t.direction='出' AND COALESCE(TRIM(t.counterparty_name),'')='' THEN 1 ELSE 0 END) AS excluded_blank,
       SUM(CASE WHEN t.direction='出' AND COALESCE(TRIM(t.counterparty_name),'')<>'' AND <自转B> THEN 1 ELSE 0 END) AS excluded_self,
       SUM(CASE WHEN t.direction='出' AND COALESCE(TRIM(t.counterparty_name),'')<>'' AND <自转B> THEN ABS(t.amount) ELSE 0 END) AS excluded_self_amount,
       COUNT(DISTINCT CASE WHEN t.direction='出' AND COALESCE(TRIM(t.counterparty_name),'')<>'' AND NOT <自转B>
                           THEN t.counterparty_name_norm END) AS groups
FROM ... WHERE scope;
```

**收益**：阈值进入 `HAVING`，前端调阈值只改参数、不再重扫明细；`groups`（未过滤阈值的对手数）和 `matchedExpenseTotal` 分别由汇总 SQL 和分页结果计算。

### 6.7 关键词分组 `GET /keyword-groups/analysis`

现在：全量明细 × 每个启用分组各扫一遍（[KeywordAnalysisService.java](file:///d:/code/admin3/admin3-server/src/main/java/tech/wetech/admin3/keyword/KeywordAnalysisService.java#L170-L197)）。

改造要点：**分组只影响 `WHERE`，不增加扫描次数**——用一条 SQL 带多个条件列一次性完成，或按分组拼 `UNION ALL`（分组数量少，通常 2~5 个）。

```sql
-- 单分组：命中数、命中金额、命中率分母
SELECT COUNT(*) AS scanned,
       SUM(t.direction IN ('入','出')) AS flow_count,
       SUM(CASE WHEN <命中条件> THEN 1 ELSE 0 END) AS hit_count,
       SUM(CASE WHEN <命中条件> THEN ABS(t.amount) ELSE 0 END) AS hit_amount
FROM ... WHERE scope AND (:holderNorm IS NULL OR s.account_holder_norm = :holderNorm);

-- 命中条件（字段可配，方向可配，与 Java 完全一致）
--   remark 参与：LOWER(t.remark) LIKE CONCAT('%', :kw, '%')
--   summary 参与：LOWER(t.summary) LIKE CONCAT('%', :kw, '%')
--   一律先用 direction/amount 约束在 ('入','出') 内

-- 月度（仅入账，与现逻辑一致）
SELECT DATE_FORMAT(t.trans_date,'%Y-%m') AS ym, COUNT(*) c, SUM(ABS(t.amount)) amt
FROM ... WHERE ... AND t.direction='入' AND <命中条件> GROUP BY ym;

-- 明细（服务端分页，替代现在的 500 条硬截断）
SELECT ... ORDER BY ... LIMIT :size OFFSET :offset;
```

**注意**：`LOWER()` + `LIKE '%kw%'` 仍然无法走索引，是 O(行数) 扫描，但**结果集从全量明细降到命中行**，且可以用 `trans_date` 区间先收窄（建议接口新增可选 `from/to`，默认近 12 个月）。

### 6.8 可选户名 `GET /account-holders`

现在加载全部表头实体（:385-400），改造后一条 SQL：

```sql
SELECT s.account_holder AS holder,
       COUNT(*) AS statement_count,
       COUNT(DISTINCT s.account_no_digits) AS account_count
FROM bank_statement s
WHERE (COALESCE(s.org_id,1) IN (:orgIds) OR s.id IN (:sharedIds))
  AND COALESCE(TRIM(s.account_holder),'') <> ''
GROUP BY s.account_holder ORDER BY s.account_holder;
```

---

## 7. 索引

P0 只加 5 个，避免过度索引（写入放大在导入时最明显）：

| 索引 | 服务对象 |
|---|---|
| `idx_tx_stmt_dir_date (statement_id, direction, trans_date)` | 单户名/单流水单的支出、区间筛选 |
| `idx_tx_stmt_norm (statement_id, counterparty_name_norm)` | 对手明细 |
| `idx_tx_norm_name (counterparty_name_norm)` | 跨单对手明细 |
| `idx_tx_cash (cash_flag, statement_id)` | 取现（低基数，但命中行少，收益明显） |
| `idx_bs_holder_norm (account_holder_norm)` | 户名筛选下推、可见账户字典 |

`GROUP BY` 聚合本身基本用不到二级索引（会走临时表），索引的价值在"先把范围收窄"和"分页/明细查询"。因此**不要指望加索引就能让全量聚合变快**，那是第 9 节的缓存和后续预聚合要解决的。

---

## 8. 缓存加在哪一层

加在 **Service 层（DTO 级）**，不加在 DAO 层（DAO 层缓存会掩盖一致性问题，且复用率低）。

```java
// AnalysisCacheService
Cache<CacheKey, Object> cache = Caffeine.newBuilder()
    .maximumSize(300)
    .expireAfterWrite(Duration.ofSeconds(60))
    .build();

record CacheKey(String endpoint, Long userId, long scopeHash, String holder,
                Map<String,Object> params, long dataVersion) {}
```

| 决策 | 取值 | 理由 |
|---|---|---|
| key 组成 | 接口名 + userId + `scopeHash`（orgIds 升序 + sharedIds 的哈希）+ holder + 阈值/分页参数 + `dataVersion` | 权限范围必须进 key，否则会串数据 |
| TTL | 60s（看板可 30s，关键词/取现 120s） | 分析场景可容忍分钟级陈旧 |
| 失效 | `dataVersion` 全局 `AtomicLong`，在导入/改单/删单/回填/风险库重建后 `incrementAndGet()` | 比按 key 精确失效简单且不会漏 |
| 上限 | 300 条，单条 DTO 通常 < 100KB | 防止内存被大对象占满 |
| 多实例 | 单机部署用内存版本即可；多实例时改为"版本号存库 + 本机缓存"，或直接上 Redis | 当前是单 JVM，不要提前引入 Redis |

**同时缓存"范围结果"**：`Scope(orgIds, sharedIds, dataOrgId)` 每页请求要用 5~6 次，按 userId + dataVersion 缓存 60s，省掉重复的组织树遍历（`scopeOrgIds` 现在每次都要 `organizationRepository.findAll()` 再前缀匹配）。

**不要做的事**：不要为每个接口各建一个缓存 key 前缀后忘记把 `holding` 的阈值/分页参数带上；`minCount/minAmount` 变化必须命中不同 key，否则调阈值不生效。

---

## 9. 分页加在哪一层

统一在 **SQL 层**（`LIMIT/OFFSET`，深翻页改 `keyset`），**不要**在 Java 里 `subList`。响应里保留原有的汇总字段（它们来自单独的聚合 SQL），新增 `total`。

| 接口 | 现状 | 改造后参数 | 响应变化 |
|---|---|---|---|
| `/cash-withdrawals` | 返回全部 `items`，前端自己分页（`CASH_PAGE_SIZE`） | `page`、`size`（默认 20） | `items` 变为当前页；新增 `total`；`count/totalAmount/largestAmount` 不变 |
| `/counterparties` | 返回全部 `items` | `page`、`size`（默认 50） | `items` 当前页；新增 `total`；`groups/dualCount/totalTxn` 不变 |
| `/counterparties/detail` | 不分页 | `page`、`size`（默认 100） | 新增 `total`，`items` 当前页 |
| `/frequent-expenses` | 返回全部 `rows` | `page`、`size`（默认 50） | `rows` 当前页；新增 `total` |
| `/keyword-groups/analysis` | 每组硬截断 500 条 | `page`、`size`（默认 50，按组） | `details` 当前页；`detailsTruncated` 改为 `total` |

**兼容策略（必须做，否则双端同时炸）**：
1. 新参数全部可选；`size` 缺省取上表默认值（**不是"返回全部"**，防止老客户端把大结果一次拉回）；
2. 老前端继续按 `items` 渲染即可工作，只是拿不到"全部"；因此需要同步改两端：
   - Web：[bank-statement-analysis.vue](file:///d:/code/admin3/admin3-ui/src/views/bank-statement-analysis.vue#L1669-L1682)（取现分页当前是 `slice`）、[bankStatement.ts](file:///d:/code/admin3/admin3-ui/src/api/bankStatement.ts)
   - 小程序：[pages/analysis/index.tsx](file:///d:/code/admin3/admin3-miniapp/src/pages/analysis/index.tsx)、[services/api.ts](file:///d:/code/admin3/admin3-miniapp/src/services/api.ts)
3. 深翻页：`OFFSET` 超过 1 万页时改 `keyset`（`WHERE (trans_date, id) > (:lastDate, :lastId)`），本业务明细页用到的概率低，先不做。

---

## 10. 改造前后对比

### 10.1 行为差异清单（逐条确认）

| # | 场景 | 改造前 | 改造后 | 是否需处理 |
|---|---|---|---|---|
| 1 | 响应字段 | 见各 record | 完全一致，仅新增 `total` | 双端加字段即可 |
| 2 | 明细条数 | 全量或 500 截断 | 按 `page/size` 返回 | **必须改双端** |
| 3 | 对手展示名 | 首次出现的 `displayCounterpartyName` | `MIN(TRIM(...))`，同义不同空白时可能取到另一写法 | 可接受；要严格一致就用窗口函数取 `id` 最小的一条 |
| 4 | 并列排序 | 金额相同按名称 | 显式 `ORDER BY amount DESC, name_key ASC` | 已对齐 |
| 5 | 空户名 | `"".equals(key)` 判空 | `COALESCE(TRIM(...),'')=''` | 已对齐 |
| 6 | `其他` 方向 | 不计收支但计入总数/分类/对手 | `CASE` 而非 `WHERE` | 已对齐，易写错 |
| 7 | 自转口径 | `/analysis` 仅按名；其余按可见账户 | 两种 SQL 片段分别保留 | **易写错** |
| 8 | 月度补齐 | Java 逐月补零 | 仍由 Java 对 ≤ 几十行补齐 | 不变 |
| 9 | 数据新鲜度 | 实时 | 最多 TTL（60s）延迟 | 导入/删除后主动 bump 版本 |
| 10 | 金额精度 | BigDecimal 累加 | MySQL `DECIMAL` 求和 | 更精确，无差异 |
| 11 | 日均余额 | 逐笔遍历 | 逐日行 + Java 累加 | 需复现"并列取较晚"规则 |

### 10.2 成本对比（52k 行库）

| 接口 | 改造前返回行数 | 改造后返回行数 | 改造前 SQL | 改造后 SQL（实测） |
|---|---|---|---|---|
| `/analysis`（李秋龙，24,187 笔） | 24,187 | 13（月度）+ 1（汇总） | 35.5ms | 79ms |
| `/frequent-expenses`（全库） | 51,978 | ≤ 分页大小 | 47ms（原生名分组） | 同量级 + `HAVING` |
| `/dashboard`（全库 30 天） | 区间内全部 | ≤ 31 + 6 + 10 + 10 | 约 20~40ms | 5 条小 SQL，合计同量级 |
| `/counterparties`（全库） | 51,978 | 4,092 分组 | 47~83ms | 47ms（物化列）+ 1 次汇总 |

**结论要讲清楚**：P0 不会让数据库更闲，它让**应用不再被行数和并发拖垮**。在 500 万行量级，这些聚合 SQL 仍会是秒级全表扫描，那时才需要"预聚合表"或 ES。P0 是把 OOM/超时的临界点从几十万行推到百万行，并让接口可以安全分页。

---

## 11. 可落地改造清单

### 11.1 后端

| # | 文件 | 改动 |
|---|---|---|
| 1 | `ocrApi/model/BankStatementTransaction.java` | 新增 5 个派生列（`counterparty_name_norm`、`counterparty_account_digits`、`summary_category`、`cash_flag`、`cash_keywords`）；补 `@Index` |
| 2 | `ocrApi/model/BankStatement.java` | 新增 `account_holder_norm`、`account_no_digits`；`rawOcrText` 改懒加载或拆表 |
| 3 | 新建 `ocrApi/service/TransactionRuleConstants.java` | 取现词/排除词/分类规则集中管理 + `RULE_VERSION` |
| 4 | 新建 `ocrApi/service/TransactionDerivedFieldService.java` | 计算归一化、账号数字、分类、`cash_flag`（写入与回填共用） |
| 5 | `ocrApi/service/BankStatementService.java` | `toEntity()`/`mergeInto()` 时填充派生列；表头更新时同步 `account_holder_norm` |
| 6 | 新建 `ocrApi/service/AnalysisScopeService.java` | 返回 `Scope(orgIds, sharedIds, dataOrgId, holder)`；提供 SQL 片段与可见账户派生表参数，**不再加载实体** |
| 7 | 新建 `ocrApi/repository/TxnAggregationRepository.java` | 第 6 节全部聚合 SQL（JdbcTemplate + 命名参数） |
| 8 | 新建 `ocrApi/service/AnalysisCacheService.java` | Caffeine + `dataVersion` |
| 9 | `controller/BankStatementController.java` | 7 个分析接口改为调用 7 + 8；DTO 保留；`visibleStatementIds` 移除或降级为投影查询 |
| 10 | `keyword/service/KeywordAnalysisService.java` | 改为聚合 SQL + `_` 分页；保留 DTO |
| 11 | `controller/BankStatementController.java` 导出 | 改用 `JdbcTemplate` + `fetchSize` 流式写 CSV（避免加载实体全集） |
| 12 | `deploy/sql/p0_analysis_flags_20261201.sql` | ALTER + 索引 + 归一化回填（幂等，参考现有存储过程风格） |
| 13 | 一次性 Runner（可放 `ocrApi/config/`） | 回填 `summary_category`/`cash_flag`/`cash_keywords`，分页批处理 |

### 11.2 前端（分页契约）

| 端 | 文件 | 改动 |
|---|---|---|
| Web | `admin3-ui/src/api/bankStatement.ts` | 5 个方法加 `page/size` 参数 |
| Web | `admin3-ui/src/views/bank-statement-analysis.vue` | 取现/关键词/对手明细改为服务端分页（去掉 `slice` 与本地 total） |
| 小程序 | `admin3-miniapp/src/services/api.ts` | 同步参数 |
| 小程序 | `admin3-miniapp/src/pages/analysis/index.tsx` | 同步分页交互 |

### 11.3 上线顺序

1. 加列 + 建索引（可回滚，纯新增）；
2. 上线写入侧（新导入的单自带派生列），旧数据暂为空；
3. 跑回填 Runner，直到 `SELECT COUNT(*) FROM bank_statement_transaction WHERE counterparty_name_norm IS NULL` 为 0；
4. 后端切读新 SQL（DTO 不变，先用 `size` 默认值，前端行为基本不变）；
5. 前端接分页；
6. 开缓存；
7. 下线 `TransactionLiteQueryService` 在分析链路上的调用（保留给网贷等其它场景）。

每一步都可独立回滚：1~3 只加数据不读；4 之后回滚只需把接口切回旧实现（保留旧代码路径一个版本）。

---

## 12. 验收

| 项 | 方法 | 标准 |
|---|---|---|
| 数值一致 | 改造前后各跑一次，对比 7 个接口的 JSON（排除 `items` 顺序无关字段） | 金额/笔数完全相等；Top-N 名称与金额一致 |
| 自转口径 | 构造"同户名不同账户"的数据，分别在两个不同可见范围用户下对比 | 与改造前逐条一致 |
| 行数上限 | 打印每次请求的 `ResultSet` 行数 | 除分页接口外，任何接口 ≤ 5000 行 |
| 堆占用 | 改造前后同批次压测 | 500 并发下老年化增长明显下降 |
| 响应时间 | 52k / 500k 两档数据 | 分析页首个卡片 < 1s，5 接口并发合计 < 2s |
| 缓存正确性 | 导入一份新流水后立即刷新页面 | 手动刷新（bump 版本）后可见新数据；不刷新最多 TTL 内可见 |

---

## 13. 风险与注意事项

1. **`COALESCE(direction,'')` 别漏**：MySQL 里 `direction <> '其他'` 遇到 NULL 返回 NULL，`CASE` 会走 else 分支，导致 NULL 方向的行被算进收入——这是最容易出的口径错。
2. **`其他` 的三处不同处理**：看板计入总数/分类/对手但不计收支；`/analysis` 计入总数与月度笔数但不计收支；取现/高频直接排除。SQL 要按接口分别写，不要抽成"一个通用过滤器"。
3. **自转的两种口径**必须分开写（第 4.6 节 A/B），抽出公共方法时要带 `boolean includeVisibleAccounts` 参数。
4. **`HAVING` 里的别名**：MySQL 允许 `HAVING expense_count`，但换成别的库/严格模式会炸；建议直接重复聚合表达式或用子查询包一层。
5. **`GROUP_CONCAT` 默认 1024 字节**：不要用它拼明细/关键词列表（`cash_keywords` 存列，不靠聚合拼）。
6. **回填期间不要开缓存**，否则会把空派生列的结果缓存下来。
7. **索引与写入**：导入是批量插入，新增 5 个索引会让导入变慢；建议先只建 2 个（`idx_tx_norm_name`、`idx_bs_holder_norm`），其余等数据量上来再补，并用实际导入耗时验证。
8. **JSON 契约**：`items` 从"全量"变"一页"是**行为变更**，必须与双端同版本发布；建议后端先支持 `size` 但默认值设大（如 200），观察一版后再降到 20/50。
