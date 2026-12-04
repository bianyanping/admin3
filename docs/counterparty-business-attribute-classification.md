# 交易对手经营属性分类说明

> 对应页面入口：风险指标面板 →「对手分类」抽屉（`admin3-ui/src/components/RiskMetricsPanel.vue`）
> 对应后端：`tech.wetech.admin3.riskmetrics.service.RiskCounterpartyCategoryService`
> 存储表：`risk_counterparty`（`tech.wetech.admin3.risk.model.RiskCounterparty`）
> 本文按当前代码实现编写，规则与口径以代码为准。

---

## 1. 功能定位

交易对手经营属性分类用于回答“这个对手在经营活动中扮演什么角色”，把流水里的对手名称归入固定的 9 类，从而区分经营性与非经营性往来。

分类结果主要服务于：

- 经营收入 / 经营支出的识别；
- 经营回款占比、上下游集中度、经营收支比等经营真实性指标；
- 可支配现金流、DSCR、授信额度测算等现金流与授信指标；
- 对手明细下钻时的分类标签展示。

分类按**组织**维护，不区分户名（详见第 6 节）。系统先按名称特征自动推断，允许人工校正；人工校正优先，且不会被自动规则覆盖。

---

## 2. 分类取值（9 类）

| 编码 | 中文名 | 含义 | 是否可由自动规则产生 |
| --- | --- | --- | --- |
| `SUPPLIER` | 供应商 | 上游供货/采购类对手，计入经营支出 | 否，仅人工 |
| `CUSTOMER` | 客户 | 下游销售/回款类对手，计入经营收入 | 否，仅人工 |
| `BUSINESS` | 经营往来 | 名称特征显示为企业/经营主体，方向不定，收入与支出均按经营口径统计 | 是 |
| `PERSONAL` | 个人 | 2–4 个纯中文字符、且未命中机构/企业关键词的对手 | 是 |
| `FINANCIAL` | 金融机构 | 银行、证券、保险、信托、支付等金融机构 | 是 |
| `LENDING` | 网贷/资方平台 | 借呗、花呗、消费金融、小贷、融资租赁等网贷或资方平台 | 是 |
| `CONSUMER_MERCHANT` | 消费商户 | 被消费型剔除规则命中的大众消费对手（如电商、外卖等，规则可配置） | 是（依据 `consumer` 标记） |
| `RELATED_PARTY` | 关联方 | 人工标记的关联方；不会自动从关联方名单生成 | 否，仅人工 |
| `OTHER` | 其他 | 未命中任何规则，或尚未分类 | 是（兜底） |

说明：

- `SUPPLIER`、`CUSTOMER`、`RELATED_PARTY` 不会由自动规则产生，只能在对手分类中人工选择。
- `CONSUMER_MERCHANT` 依赖 `risk_counterparty.consumer` 标记；该标记由风险库重建时的剔除规则计算，命中规则且不属于公司/集团/银行等公司主体的对手才记为消费型。
- 分类代码非法时人工校正接口会直接报错（“分类不合法”）。

---

## 3. 自动分类规则与优先级

### 3.1 触发时机

- 每次计算风险指标前，`RiskMetricService.build(...)` 会调用 `categoryService.autoFill(dataOrgId)`。
- `autoFill` 只查询并处理当前组织下 `category` 为 `NULL` 或空串的对手（`findUnclassifiedByOrgId`），已有分类（无论 `AUTO` 还是 `MANUAL`）都不会被改写。
- 补齐成功后写入 `category`、`category_source = 'AUTO'`、`category_updated_at`，并失效分析缓存。

### 3.2 匹配文本

将 `nameKey`（清洗后的对手名称）与 `displayName`（展示名称）拼接，转小写，并去掉半角/全角空白后作为匹配文本：

```text
text = (nameKey + displayName).toLowerCase()
compact = text.replaceAll("[\\s\\u3000]", "")
```

关键词判断为**子串包含**，不是全词匹配；同一层级内命中任意一个关键词即命中该层。

### 3.3 优先级（从上到下，先命中先返回）

1. **消费型标记**：`consumer = true` → `CONSUMER_MERCHANT`
2. **网贷/资方平台关键词** → `LENDING`
3. **金融机构关键词** → `FINANCIAL`
4. **经营主体关键词** → `BUSINESS`
5. **纯中文 2–4 字**：去掉空白后长度在 2–4 之间，且每个字符都是中文字符（`0x4e00`–`0x9fff`）→ `PERSONAL`
6. **兜底** → `OTHER`

关键词词表（与代码一致）：

| 层级 | 关键词 |
| --- | --- |
| 网贷/资方平台 | 借呗、花呗、网商贷、微粒贷、金条、白条、度小满、有钱花、360借条、美团借钱、招联、马上消费、中原消费、中邮消费、还呗、分期乐、安逸花、拍拍贷、宜人贷、你我贷、玖富、小赢、维信、平安普惠、省呗、众安、消费金融、小额贷款、小贷、助贷、融资租赁、保理、融资担保 |
| 金融机构 | 银行、农商、农信、信用社、村镇银行、邮储、证券、保险、信托、基金、期货、金融、支付、银联、理财 |
| 经营主体 | 公司、厂、贸易、商行、商店、超市、酒店、餐饮、建材、物流、科技、实业、集团、合作社、经营部、批发、门市、商贸、供应链、工程、材料 |

### 3.4 自动规则不会做的事

- 不会把对手自动识别为 `SUPPLIER`、`CUSTOMER` 或 `RELATED_PARTY`；
- 不会覆盖人工校正结果；
- 不会重新计算已有 `AUTO` 分类（规则词表调整后，只有“尚未分类”的对手会按新规则补齐）。

---

## 4. 人工校正

### 4.1 接口与权限

| 方法 | 路径 | 权限 |
| --- | --- | --- |
| GET | `/bank-statements/metrics/counterparty-categories` | `bankStatement:analysis` |
| PUT | `/bank-statements/metrics/counterparty-categories/{nameKey}` | `risk:counterparty:manage` |

- 查询接口支持 `category`、`keyword`、`page`、`size`，服务端分页，`size` 上限 200；按交易笔数降序、名称升序排序。
- `keyword` 仅匹配 `nameKey`（不区分大小写）。
- 分类筛选选择 `OTHER` 时，会同时包含 `category = 'OTHER'`、`NULL` 和空串的行。
- 人工校正的 `nameKey` 必须是清洗后的对手名称，且该对手存在于当前组织。

### 4.2 存储字段

`risk_counterparty` 表：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `category` | `varchar(32)` | 分类编码，取值见第 2 节 |
| `category_source` | `varchar(16)` | `AUTO` = 自动推断，`MANUAL` = 人工校正 |
| `category_updated_at` | `datetime(6)` | 分类更新时间 |

唯一键为 `(org_id, name_key)`，并建有 `idx_risk_counterparty_category(category)` 索引。

### 4.3 生效方式

人工校正时：

1. 校验分类编码合法；
2. 按 `org_id + name_key` 定位对手，不存在则报“对手不存在”；
3. 写入 `category`，并置 `category_source = 'MANUAL'`、更新 `category_updated_at`；
4. 调用 `AnalysisCacheService.invalidate()` 使分析缓存失效。

之后再次计算指标时，`autoFill` 只会处理空分类，因此 `MANUAL` 分类会一直保留；新的分类在下一次指标计算/页面刷新后生效。当前实现中人工校正只更新上述字段并失效缓存，未单独写审计记录。

---

## 5. 分类结果参与的指标

### 5.1 经营口径

- 经营收入 = `CUSTOMER`（客户）+ `BUSINESS`（经营往来）
- 经营支出 = `SUPPLIER`（供应商）+ `BUSINESS`（经营往来）

未分类或未知分类按 `OTHER` 处理，不计入经营收入/支出。

### 5.2 具体指标

| 指标 | 名称 | 与分类的关系 |
| --- | --- | --- |
| R07 | 经营回款占比 | 经营收入 ÷ 总收入；分子只取 `CUSTOMER` + `BUSINESS` 的入账 |
| B02 | 上下游集中度 | 销售 TOP5 客户收入 ÷ 经营收入、采购 TOP5 供应商支出 ÷ 经营支出，取两者较大值；分子只统计 `CUSTOMER`/`BUSINESS`（收入）与 `SUPPLIER`/`BUSINESS`（支出） |
| B04 | 经营收支比 | 经营支出 ÷ 经营收入；无经营收入时不可用 |
| C06 | 可支配现金流 | （经营收入 − 经营支出）÷ 完整月数 − 刚性月供 |
| C07 | 现金流覆盖倍数 | 可支配现金流 ÷ 刚性月供 |
| C08 | DSCR | 月均经营净现金流 ÷ 刚性月供 |
| C09 | 授信额度测算 | 以可支配现金流 × 授信倍数下限，扣减可见负债与征信信用卡已用 |
| C10 | 压力测试（收入 −20%） | 月均经营净现金流 × 0.8 ÷ 刚性月供 |

此外，对手明细下钻（如 R05、B02 的对手列表）会展示对手分类中文名；分类为空时按“其他”展示。

B01 经营对手数量只统计去重对手数，不按分类过滤。

---

## 6. 已知边界与注意事项

### 6.1 分类按组织共用，不区分户名

- 唯一键是 `(org_id, name_key)`，同一对手在一个组织内只有一条分类记录。
- 指标计算时按 `risk_counterparty.org_id = 当前数据组织` 且 `name_key = counterparty_name_norm` 关联分类。
- 因此同一对手在不同户名下共用同一分类；修改分类会影响该组织内所有户名的指标结果。

### 6.2 指标中的对手聚合最多取前 5000 个

- 指标计算调用 `aggregation.counterparties(..., 5000)`，按“收入 + 支出”金额降序取前 5000 个对手。
- R07、B02、B04、C06–C10 等基于对手行的计算只使用这 5000 行；超出的长尾对手不参与这些比例/金额。
- 查询同时用窗口函数返回去重对手总数，B01 的“经营对手数量”取的是总数，不受 5000 行截断影响。

### 6.3 风险库重建会回填分类

- 对手主数据在组织首次访问时重建，10 分钟内复用；也可通过 `POST /risk/sync`（权限 `risk:counterparty:manage`）强制重建。
- 重建流程为：先快照当前组织所有非空分类（`category`、`category_source`、`category_updated_at`），按 `nameKey` 保存；再删除本组织对手并按当前可见流水重新沉淀；最后按 `nameKey` 回填快照。
- 回填同时覆盖 `AUTO` 和 `MANUAL`，因此重建不会清空已有分类。
- 如果某个对手在新数据中不再出现，其分类随旧记录一起消失；新出现的对手没有分类，会在下一次指标计算时由 `autoFill` 自动补齐。
- 重建只处理当前组织，不会覆盖其他组织的数据。

### 6.4 自动分类的局限

- 关键词是子串匹配，仅凭名称判断，存在误判可能（例如名称中碰巧包含“公司”“科技”“银行”等字样）。
- “2–4 个纯中文字符 → 个人”只是启发式规则，可能把短名称企业归为个人。
- 消费型判断依赖剔除规则及公司主体保护逻辑；规则调整后需要重建风险库才会更新 `consumer` 标记。
- 自动规则不会产生 `SUPPLIER`、`CUSTOMER`、`RELATED_PARTY`，需要人工设置。
- 已有 `AUTO` 分类不会因为词表变化自动重算，只有空分类会被补齐。

### 6.5 其他

- 分类为空的行在分类清单和筛选中按 `OTHER` 处理。
- 人工校正不会修改对手的流水汇总金额，只改变分类口径，从而影响后续指标计算。
- 关联方名单与对手分类是两套独立数据：维护关联方不会自动把对手改为 `RELATED_PARTY`，需要在对手分类中人工设置。

---

## 7. 代码位置

- 自动分类/人工校正/分页：`admin3-server/src/main/java/tech/wetech/admin3/riskmetrics/service/RiskCounterpartyCategoryService.java`
- 分类字段定义：`admin3-server/src/main/java/tech/wetech/admin3/risk/model/RiskCounterparty.java`
- 指标中使用分类：`admin3-server/src/main/java/tech/wetech/admin3/riskmetrics/service/RiskMetricService.java`
- 对手聚合与分类关联：`admin3-server/src/main/java/tech/wetech/admin3/riskmetrics/repository/RiskMetricAggregationRepository.java`
- 对手重建与分类回填：`admin3-server/src/main/java/tech/wetech/admin3/risk/service/RiskDatabaseService.java`
- 接口：`admin3-server/src/main/java/tech/wetech/admin3/riskmetrics/controller/RiskMetricController.java`
- 前端抽屉：`admin3-ui/src/components/RiskMetricsPanel.vue`
- 建表/补列脚本：`deploy/sql/p1_risk_metrics_20261202.sql`、`deploy/sql/init_all.sql`
