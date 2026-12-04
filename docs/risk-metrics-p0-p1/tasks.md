# 流水风控指标 P0/P1 任务清单（tasks.md）

> 执行顺序按依赖排列；每完成一项勾选。规格见 [spec.md](./spec.md)。

## 阶段 A：数据库（先结构后代码）

- [x] A1 `deploy/sql/p1_risk_metrics_20261202.sql`
  - 复制 `init_add_column/init_add_index` 幂等过程
  - `risk_counterparty` 补 `category/category_source/category_updated_at` + `idx_risk_counterparty_category`
  - 建表：`risk_metric_config`、`risk_metric_snapshot`、`related_party`、`risk_metric_audit`、`risk_report`
  - 在“收支分析”菜单下补按钮 `bankStatement:riskReport:view/export`，按角色授权（超管/开发者/普通用户）
  - 末尾核对查询 + 删除临时过程
- [x] A2 同步 `deploy/sql/init_all.sql`
  - 头部脚本清单加入 A1
  - 第 2 节新增 5 张表（2.24~2.28）
  - 3.7 补 3 列；4.2 补分类索引
  - 6.7 补两个报告权限按钮；6.6 三个角色授权
  - 8.6 清空 `risk_metric_snapshot`
  - 第 10 节：业务表 23→28、resource≥49→≥51、授权数 48/25/10→50/27/11，新增 10.11 新表核对

## 阶段 B：后端实体与配置

- [x] B1 `riskmetrics/model/`：`RiskMetricConfig`、`RiskMetricSnapshot`、`RelatedParty`、`RiskMetricAudit`、`RiskReport`
- [x] B2 `riskmetrics/repository/`：5 个 JPA 仓储 + `RiskMetricAggregationRepository`
- [x] B3 `risk/model/RiskCounterparty.java`：新增 `category/categorySource/categoryUpdatedAt` 字段
- [x] B4 `service/RiskMetricConfigService.java`：默认参数、组织/产品合并、批量保存、审计、缓存失效
- [x] B5 `service/RiskCounterpartyCategoryService.java`：AUTO 分类 + MANUAL 校正 + 批量补齐
- [x] B6 `service/RelatedPartyService.java`：CRUD + 审计

## 阶段 C：指标计算与接口

- [x] C1 `RiskMetricAggregationRepository` 实现 11 类聚合 SQL（totals/monthly/counterparties/fastInOut/poolingSplit/relatedFlows/lending/debtAux/balances/quality/details）
- [x] C2 `service/RiskMetricService.java`：区间解析、R/B/D/A/L/C/Q/X 指标组装、级别判定、快照 upsert、审计
- [x] C3 `controller/RiskMetricController.java`：`/bank-statements/metrics`、`details`、`config`、`counterparty-categories`、`related-parties`、`audits`、`report.xlsx`
- [x] C4 `service/RiskReportExportService.java`：POI XLSX 8 个 sheet + `risk_report` 记录 + 导出审计
- [x] C5 `controller/CreditReportController.java` + 征信解析复用：上传/列表/详情/summary；`StatementImportService` 拦截文案调整
- [x] C6 `RiskDatabaseService` 对手列表支持 `category` 筛选并返回分类字段；`RiskDatabaseController` 透传参数

## 阶段 D：Web 前端

- [x] D1 `admin3-ui/src/api/bankStatement.ts`：新增指标/配置/关联方/分类/征信/报告导出类型与函数
- [x] D2 `admin3-ui/src/utils/money.ts`：`formatCny` / `formatRawAmount`
- [x] D3 `admin3-ui/src/views/components/RiskMetricsPanel.vue`：区间、维度卡、指标明细、下钻、配置/关联方/分类/征信抽屉、导出
- [x] D4 `admin3-ui/src/views/bank-statement-analysis.vue`：挂载面板，与现有户名筛选联动
- [x] D5 风险库页增加“征信报告”入口（上传/列表/摘要）

## 阶段 E：小程序

- [x] E1 `admin3-miniapp/src/pages/analysis/index.tsx`：新增“风控指标”只读区块，调用同一接口，维度摘要 + 展开明细 + 中文金额格式

## 阶段 F：验证

- [x] F1 SQL 结构一致性人工核对（增量 vs init_all：表、列、索引、唯一键、权限）
- [x] F2 仓库根目录执行 `mvn -o clean package -DskipTests`，修复编译错误直至通过
- [x] F3 检查权限注解与前端按钮权限一致；报告导出/审计/脱敏路径
- [x] F4 汇总改动文件与验证结果（不启动服务、不上传服务器）

## 关键文件索引

- 后端新增：`admin3-server/src/main/java/tech/wetech/admin3/riskmetrics/**`
- 后端改动：`risk/model/RiskCounterparty.java`、`risk/service/RiskDatabaseService.java`、`risk/controller/RiskDatabaseController.java`、`ocrApi/service/StatementImportService.java`
- 前端改动：`admin3-ui/src/api/bankStatement.ts`、`admin3-ui/src/views/bank-statement-analysis.vue`、`admin3-ui/src/views/components/RiskMetricsPanel.vue`、`admin3-ui/src/utils/money.ts`
- 小程序改动：`admin3-miniapp/src/pages/analysis/index.tsx`
- SQL：`deploy/sql/p1_risk_metrics_20261202.sql`、`deploy/sql/init_all.sql`
