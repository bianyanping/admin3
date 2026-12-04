# 流水风控指标 P0/P1 实施规格（Spec）

> 依据：`docs/loan-risk-indicators-requirements.md`（FR-01 ~ FR-27）
> 范围：P0 全部 + P1 全部；P2 仅保留占位与“数据不足”说明
> 目标：后端统一计算并落快照，Web 与小程序共用同一接口；增量脚本与 `deploy/sql/init_all.sql` 结构一致

## 1. 现状结论（已核对）

- 分析聚合已库内下推：`TxnAggregationRepository`（`bank_statement s join bank_statement_transaction t`），已具备户名汇总、月度、对手、取现、高频、关键词聚合。
- 派生列：`TransactionDerivedFieldService` + `TransactionRuleConstants`，含 `counterparty_name_norm`、`summary_category`、`cash_flag`；`bank_statement` 含 `account_holder_norm`。
- 网贷：`LendingService` + `lending_transaction_match`（`direction`、`platform_id/name`、`trans_month`、`statement_id`、`account_holder`）。
- 风险库：`risk_counterparty`（`org_id+name_key` 唯一）、`risk_tag`/`risk_tag_link`（`FUNDER` 等标签）；`RiskDatabaseService` 负责沉淀与标签。
- 征信：`credit_report` / `credit_report_item` 模型与 `CreditReportNativePdfParser` 已有；`StatementImportService` 第 310 行拦截征信上传。
- 前端：`admin3-ui/src/views/bank-statement-analysis.vue`、`admin3-miniapp/src/pages/analysis/index.tsx`；API 约定见 `admin3-ui/src/api/bankStatement.ts`。
- SQL：`init_all.sql` 使用 `CREATE TABLE IF NOT EXISTS` + `init_add_column/init_add_index`，分区 0~11；增量脚本参考 `deploy/sql/p0_analysis_flags_20261201.sql`。
- 依赖：POI `poi-ooxml 4.1.2` 已存在，可直接导出 XLSX；MySQL 8.0.16+ 可用窗口函数。

## 2. 数据模型（增量 + 全量同步）

新增 5 张表，新增 `risk_counterparty` 3 列：

### 2.1 `risk_metric_config`（FR-26 阈值配置）
| 列 | 类型 | 说明 |
| --- | --- | --- |
| id | bigint PK | |
| org_id | bigint | 组织级默认值 |
| product_code | varchar(64) NOT NULL DEFAULT '' | 产品级覆盖，空=组织默认 |
| param_key | varchar(64) NOT NULL | 参数键 |
| param_value | varchar(512) NOT NULL | 参数值（数值/布尔/逗号词表） |
| remark | varchar(255) | |
| updated_by | varchar(64) | |
| updated_at | datetime(6) | |
| created_at | datetime(6) | |

唯一键：`uk_risk_metric_config (org_id, product_code, param_key)`；索引 `idx_risk_metric_config_org(org_id)`。

### 2.2 `risk_metric_snapshot`（FR-01 指标快照）
`org_id`、`holder_norm`、`holder_name`、`period_start`、`period_end`、`metric_code`、`metric_value decimal(18,4)`、`metric_json LONGTEXT`、`data_version`、`created_at`。
唯一键：`uk_risk_metric_snapshot (org_id, holder_norm, period_start, period_end, metric_code)`；索引 `idx_rms_holder_period (holder_norm, period_start, period_end)`。

### 2.3 `related_party`（FR-19 关联方名单）
`org_id`、`subject_holder_norm`、`subject_holder`、`party_name`、`party_name_key`、`relation_type`（LEGAL_PERSON/SHAREHOLDER/CONTROLLER/RELATIVE/RELATED_COMPANY/OTHER）、`id_no`、`account_no`、`source`（MANUAL/IMPORT）、`active`、`remark`、`created_by`、`created_at`、`updated_at`。
唯一键：`uk_related_party_org_subject_party (org_id, subject_holder_norm, party_name_key)`；索引 `idx_related_party_subject(subject_holder_norm)`。

### 2.4 `risk_metric_audit`（FR-27 审计）
`org_id`、`user_id`、`username`、`action`（METRIC_VIEW/REPORT_VIEW/REPORT_EXPORT/CONFIG_UPDATE/RELATED_PARTY_SAVE/RELATED_PARTY_DELETE/COUNTERPARTY_CATEGORY/CONFIG_USAGE）、`target_type`、`target_key`、`account_holder`、`detail`、`created_at`。
索引：`idx_risk_metric_audit_time(created_at)`、`idx_rma_user_time(user_id, created_at)`、`idx_rma_holder(account_holder)`。

### 2.5 `risk_report`（FR-25 报告记录）
`org_id`、`holder_norm`、`holder_name`、`period_start`、`period_end`、`data_version`、`format`（XLSX）、`file_name`、`created_by`、`created_at`。
索引：`idx_risk_report_holder(holder_norm, created_at)`。

### 2.6 `risk_counterparty` 新增列
`category varchar(32) NULL`、`category_source varchar(16) NULL`（AUTO/MANUAL）、`category_updated_at datetime(6) NULL`；索引 `idx_risk_counterparty_category(category)`。

### 2.7 SQL 文件
- 新增加量：`deploy/sql/p1_risk_metrics_20261202.sql`（幂等过程 + 建表 + 补列 + 权限 + 校验）。
- 同步 `deploy/sql/init_all.sql`：第 2 节建表、第 3.7 节补列、第 4.2 节索引、第 6 节权限与授权、8.6 清空快照、第 10 节核对数字（业务表 23→28、资源 ≥51、授权数更新）。
- 权限：在“收支分析”菜单下新增按钮 `bankStatement:riskReport:view`（查看风控报告）与 `bankStatement:riskReport:export`（导出风控报告）；超管自动全量，开发者两项，普通用户仅查看。

## 3. 后端设计

新增包 `tech.wetech.admin3.riskmetrics`：

### 3.1 实体/仓储
`model/`：`RiskMetricConfig`、`RiskMetricSnapshot`、`RelatedParty`、`RiskMetricAudit`、`RiskReport`（前两者/关联方继承 `OrgOwnedEntity`，审计与报告用普通 `orgId` 列）。
`repository/`：对应 5 个 Spring Data JPA 仓储 + `RiskMetricAggregationRepository`（`NamedParameterJdbcTemplate`，所有指标聚合下推 SQL）。

### 3.2 统一计算服务 `service/RiskMetricService`
- 入参：`userId, accountHolder, startDate, endDate, productCode`。
- 区间：缺省 `endDate=上月最后一天`，`startDate=endDate 往前 11 个自然月首日`；`completeMonths` 只计完整自然月；不足整月标注。
- 口径：户名归一 + 组织/分享范围；收入=`direction='入'`，支出=`direction='出'`，剔除“其他”、同名内部划转、空对手（对手类指标）；金额取绝对值。
- 聚合查询（新仓储）：
  1. `totals`：收支笔数/金额、大额、整额、夜间、手续费、工资、利息、缺失字段、内部划转剔除。
  2. `monthly`：月收入/笔数/支出/净额/交易笔数/工资。
  3. `counterparties`：按 `counterparty_name_norm` 汇总 + `left join risk_counterparty` 取分类；上限 5000，仅返回聚合行。
  4. `fastInOut`：大额入账候选 + 关联子查询计算 T+N 内转出合计/首笔转出日；返回命中数、金额、平均停留天数、样例 20。
  5. `poolingSplit`：大额支出前 7 日多对手转入 / 大额收入后 7 日多对手转出；返回命中数与样例。
  6. `relatedFlows`：`related_party` 关联流水，按关系类型与关联方汇总收支净额。
  7. `lending`：`lending_transaction_match` 月度/平台/首次出现/3-6-12 月平台数/以贷养贷。
  8. `debtAux`：信用卡还款、分期消金、房贷车贷、民间资方（`risk_tag_link` + `risk_tag.code='FUNDER'`）关键词聚合。
  9. `balances`：按日末余额（窗口去重）+ 每单首末余额，Java 汇总日均/期初期末/最高/月度余额。
  10. `quality`：账期缺口（表头 Java 计算）、余额连续性（`lag` 窗口）、字段缺失率。
  11. `cashFollowUp`、`returnFlow`、`riskKeywords`、`detailPage`（大额/整额/夜间/收支明细下钻，分页）。
- 指标输出统一结构：
  ```java
  record RiskMetricView(String code, String name, String dimension, String dimensionName,
                        String unit, BigDecimal value, String valueText, String level,
                        String note, Long count, BigDecimal amount, List<MetricItem> items)
  record MetricGroup(String code, String name, List<RiskMetricView> metrics)
  record RiskMetricsResponse(String accountHolder, LocalDate periodStart, LocalDate periodEnd,
                             int completeMonths, String periodNote, long dataVersion,
                             LocalDateTime generatedAt, List<MetricGroup> groups, List<String> warnings)
  record MetricItem(String name, BigDecimal income, BigDecimal expense, Long count,
                    BigDecimal amount, String extra)
  ```
- 指标清单（P0/P1 全覆盖）：R01-R12、B01/B02/B04/B06/B07/B08/B09/B10/B11/B12、D01-D09/D13/D14/D15、A01/A02/A04-A12/A14/A15、L01-L07/L09/L11、C01-C10/C12-C14、Q02-Q04/Q09-Q11、X01-X05（征信按姓名汇总）。外部数据类（B05 之外 B13/B14、X06/X07/X08、A13）返回 `UNKNOWN` + “数据不足/需外部数据”。
- 快照：计算完成后按 `(org_id, holder_norm, period, metric_code)` 批量 upsert（`ON DUPLICATE KEY UPDATE`），写入 `data_version`。
- 审计：查询写 `METRIC_VIEW`；报告导出写 `REPORT_EXPORT` 并写 `risk_report`。
- 缓存：`AnalysisCacheService.key("risk-metrics", ...)`，TTL 60s；配置变更、关联方变更、分类变更、导入/删单均 `invalidate()`。

### 3.3 配置服务 `service/RiskMetricConfigService`
默认参数：`largeAmountThreshold=50000`、`integralBase=1000`、`integralMinAmount=10000`、`nightStart=22`、`nightEnd=6`、`fastOutRatio=0.8`、`fastOutDays=1`、`poolingWindowDays=7`、`poolingRatio=0.7`、`dtiWarn=0.5`、`dtiDanger=0.7`、`top1Warn=0.5`、`top3Warn=0.8`、`incomeGapRatio=0.5`、`creditMultiplierMin=6`、`creditMultiplierMax=12`、`feeRatioWarn=0.05`、`dormantMonths=6`、`zeroBalanceThreshold=1000`、`seasonalMinMonths=24`、`relatedFlowRatioWarn=0.3`、风险词库开关与词表（GAMBLING/FRAUD/CRYPTO/INVESTMENT/CASH_OUT）。
- 读取：组织默认 + 产品覆盖合并；数值解析失败回落默认。
- 写入：`PUT` 批量 upsert，逐项写 `CONFIG_UPDATE` 审计；返回合并结果；立即 `invalidate()`。

### 3.4 关联方/对手分类
- `RelatedPartyService`：按当前组织 + 主体户名 CRUD；名称归一复用 `TransactionRuleConstants.normalizeCounterpartyName`；写审计。
- `RiskCounterpartyCategoryService`：`AUTO` 规则优先级 = 现有标签（FUNDER/黑名单）→ 网贷平台名 → 消费型对手 → 名称特征（银行/消金/贷款/保险/证券=金融机构；公司/厂/贸易/商行=经营；2-4 字中文=个人）→ 其他；`MANUAL` 不覆盖。指标查询前对空分类批量补齐。
- 分类枚举：`SUPPLIER/CUSTOMER/BUSINESS/PERSONAL/FINANCIAL/LENDING/CONSUMER_MERCHANT/RELATED_PARTY/OTHER`；经营收入=CUSTOMER+BUSINESS，经营支出=SUPPLIER+BUSINESS。

### 3.5 接口（统一前缀 `/bank-statements`，复用 `bankStatement:analysis`）
| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/metrics` | analysis | 指标快照（户名/区间/产品） |
| GET | `/metrics/details` | analysis | 指标下钻明细分页（type=INCOME/EXPENSE/LARGE/INTEGRAL/NIGHT/CASH/FAST） |
| GET | `/metrics/config` | analysis | 默认值 + 组织/产品覆盖 + 参数定义 |
| PUT | `/metrics/config` | risk:counterparty:manage | 批量保存阈值，写审计 |
| GET | `/metrics/counterparty-categories` | analysis | 对手分类清单 |
| PUT | `/metrics/counterparty-categories/{nameKey}` | risk:counterparty:manage | 人工校正分类（MANUAL） |
| GET | `/related-parties` | analysis | 关联方列表 |
| POST/PUT/DELETE | `/related-parties[/{id}]` | risk:counterparty:manage | 关联方维护 |
| GET | `/metrics/audits` | bankStatement:riskReport:view | 审计检索（用户/客户/时间） |
| GET | `/metrics/report.xlsx` | bankStatement:riskReport:export | 导出 XLSX（同一快照） |

### 3.6 征信接口（新 `controller/CreditReportController`）
- `POST /credit-reports`（`risk:counterparty:manage`，multipart）：复用 `CreditReportNativePdfParser`，`CreditReportService.importReport` 判重；返回报告 id/编号/汇总。
- `GET /credit-reports?name=`、`GET /credit-reports/{id}`（`risk:counterparty:view`）：报告列表、四类明细。
- `GET /credit-reports/summary?name=`：X02（信用卡已用、贷款余额、担保余额）、X03（逾期/五级分类）、X04（1/3/6 月查询次数）、X05（担保明细），供指标服务复用。
- 敏感字段（证件号）按权限脱敏：无 `risk:counterparty:manage` 时掩码。
- 移除 `StatementImportService` 对征信的拦截改为明确提示“请使用征信上传入口”，避免用户误走流水导入。

### 3.7 报告导出 `service/RiskReportExportService`
POI XSSFWorkbook，sheet：`报告概览`、`指标明细`、`收入与经营`、`负债与还款`、`异常与关联`、`现金流与额度`、`数据质量`、`征信摘要`。数字写原始值（金额 2 位小数），附口径说明、数据版本、生成时间；生成后写 `risk_report` + 审计。

## 4. 前端设计

### 4.1 Web（`admin3-ui`）
- 新增 `src/views/components/RiskMetricsPanel.vue`，在 `bank-statement-analysis.vue` 顶部户名筛选后挂载：
  - 区间选择（默认近 12 个月）、刷新、导出报告、阈值配置、关联方、对手分类入口。
  - 维度分组折叠卡（8 个维度）；指标行展示名称、值、级别徽标、口径 note；`items` 通用表格（名称/收入/支出/笔数/金额/说明）。
  - 指标点击打开下钻对话框（调用 `/metrics/details`，分页）。
  - 配置抽屉：按参数定义渲染输入，保存后刷新指标。
  - 关联方抽屉：列表 + 新增/编辑/删除。
  - 对手分类抽屉：按分类筛选 + 下拉校正。
  - 征信抽屉：上传 PDF、报告列表、摘要与明细。
- `src/api/bankStatement.ts`：新增上述接口的 TS 类型与函数；导出使用 `responseType:'blob'`。
- `src/utils/money.ts`：新增 `formatCny`（≥1 万用“1.23万/3.45亿”两位小数；<1 万千分位原值）与 `formatRawAmount`；复制/导出使用原始值。
- 权限：报告按钮用现有用户权限判定（`bankStatement:riskReport:view/export`）；无权限隐藏。
- 风险库页增加“征信报告”入口（上传/列表/摘要），复用同一 API。

### 4.2 小程序（`admin3-miniapp`）
- `src/pages/analysis/index.tsx` 增加“风控指标”区块：同一 `/bank-statements/metrics` 接口；按维度展示摘要指标（code/name/valueText/level），点击展开 `items` 前 5 行；显示区间、数据版本、口径提示；金额用同一中文单位格式。
- 只读展示，不做配置/关联方维护，保证两端数值一致。

## 5. 验收与验证

1. `deploy/sql/p1_risk_metrics_20261202.sql` 可在旧库重复执行；`init_all.sql` 新库结构与增量后结构一致（表/列/索引/权限一致）。
2. `mvn -o clean package -DskipTests` 通过（仓库根目录执行），不启动服务、不上传服务器。
3. 同一户名/区间：`GET /bank-statements/metrics` 的指标值在 Web 与小程序完全一致（同一接口）。
4. 指标明细可下钻到分页明细；大数据量不加载全量明细（仅聚合 + 分页）。
5. 配置修改后立即生效并留审计；关联方/分类变更后指标刷新。
6. 报告 XLSX 与页面指标同源，含数据版本、生成时间、口径说明。
7. 无 `bankStatement:riskReport:export` 用户导出返回 403；无 `risk:counterparty:manage` 用户看不到征信上传入口且证件号脱敏。
8. 金额展示：页面 >1 万显示中文单位两位小数，<1 万千分位；复制/导出为原始数字。

## 6. 非目标（本期不做）

- B13/B14 发票/收单对账、X06 工商司法税务、X07 外部名单、X08 设备多头、A13 异地交易：接口返回“数据不足/需外部数据”，不接第三方。
- P2 的 L08 担保圈、L10 关联交易异常组合、C11 预测（C14 用现有月度数据近似）。
- 多实例缓存改造（沿用现有单 JVM 版本化缓存）。
