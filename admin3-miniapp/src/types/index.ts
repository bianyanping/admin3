/**
 * 全局业务类型定义
 */

/** 登录用户 */
export interface UserProfile {
  userId?: number;
  username?: string;
  openid?: string;
  nickname: string;
  avatar: string;
  /** 所属组织全路径，如「总部-财务部-会计组」，决定可见数据范围 */
  orgName?: string;
  permissions?: string[];
  lastLoginTime?: string;
}

/** 流水单（一份对账单） */
export interface Statement {
  _id: string;
  bankCode: string;
  bankName: string;
  accountHolder: string;
  accountNo: string;
  startDate: string;
  endDate: string;
  currency: string;
  transactionCount: number;
  totalIncome: number;
  totalExpense: number;
  createTime: string;
  /** 是否本人上传（后端按当前登录人计算） */
  isMine?: boolean;
  /** 上传人用户名 */
  uploaderName?: string;
  /** 数据归属组织名称快照 */
  orgName?: string;
}

/** 交易明细 */
export interface Transaction {
  _id: string;
  statementId: string;
  seqNo: number;
  transDate: string;
  transTime?: string;
  amount: number;
  balance?: number;
  direction: string;
  /** 数据源原始方向（如「其他」） */
  rawDirection?: string;
  counterpartyName?: string;
  counterpartyAccount?: string;
  summary?: string;
  /** 用途 */
  purpose?: string;
  /** 附言 */
  postscript?: string;
  /** 交易渠道 */
  channel?: string;
  remark?: string;
  /** 合并后的完整交易时间 */
  transDateTime?: string;
  /** 金额符号是否由数据源显式给出（false 表示按余额勾稽推算） */
  amountSignExplicit?: boolean;
}

/** 每日收支 */
export interface DailyPoint {
  date: string;
  income: number;
  expense: number;
}

/** 流水构成 */
export interface CategoryStat {
  name: string;
  amount: number;
  percent: number;
}

/** 交易对手 */
export interface CounterpartyStat {
  name: string;
  amount: number;
}

/** 风险标签（手工/系统规则） */
export interface RiskTagItem {
  id: number;
  code: string;
  name: string;
  color?: string;
  subjectType: string;
  source: 'MANUAL' | 'SYSTEM';
  /** 是否为系统内置标签（标签定义接口返回） */
  builtin?: boolean;
  /** 标签说明（标签定义接口返回） */
  description?: string;
}

/** 标签统计一项：标签定义 + 当前用户可见的打标主体数 */
export interface RiskTagStat {
  id: number;
  code: string;
  name: string;
  color?: string;
  subjectType: string;
  builtin?: boolean;
  /** 标签说明 */
  description?: string;
  subjectCount: number;
}

/** 标签下的打标主体明细 */
export interface RiskTagSubject {
  subjectKey: string;
  /** MANUAL 手工标记 / SYSTEM 系统规则标记 */
  source: 'MANUAL' | 'SYSTEM' | string;
  orgId?: number | null;
  /** 标记组织；系统关联为「系统」 */
  orgName?: string | null;
  /** 标记人；系统关联为 system */
  createUser?: string | null;
  /** 标记时间，yyyy-MM-dd HH:mm:ss 或 ISO */
  createTime?: string | null;
}

/** 首页看板数据 */
export interface DashboardStats {
  totalCount: number;
  totalIncome: number;
  totalExpense: number;
  todayCount: number;
  largeCount: number;
  daily: DailyPoint[];
  categories: CategoryStat[];
  topCounterparties: CounterpartyStat[];
  recentLarge: Transaction[];
}

/** 通用分页结果 */
export interface PageResult<T> {
  list: T[];
  total: number;
}

/** 户名选项（流水单分析页筛选） */
export interface AccountHolderOption {
  accountHolder: string;
  statementCount: number;
  accountCount: number;
}

/** 最高余额对应的交易 */
export interface MaxBalanceTxn {
  transactionId: number | null;
  transDate: string | null;
  amount: number;
  direction: string | null;
  counterpartyName: string | null;
  summary: string | null;
  remark: string | null;
}

/** 结息交易 */
export interface InterestItem {
  transactionId: number;
  transDate: string | null;
  amount: number;
  direction: string | null;
  counterpartyName: string | null;
  summary: string | null;
}

/** 账户余额概览：日均、最高、期初期末与结息 */
export interface AccountBalanceOverview {
  balanceAvailable: boolean;
  rangeBasis: string | null;
  statStart: string | null;
  statEnd: string | null;
  statDays: number;
  openingBalance: number | null;
  closingBalance: number | null;
  avgDailyBalance: number | null;
  maxBalance: number | null;
  maxBalanceDate: string | null;
  maxBalanceSource: string | null;
  maxBalanceTxn: MaxBalanceTxn | null;
  note: string | null;
  interestCount: number;
  interestTotal: number;
  interests: InterestItem[];
  interestExpenseCount: number;
  interestExpenseTotal: number;
  interestExpenses: InterestItem[];
}

/** 账户汇总（流水单分析页） */
export interface AnalysisAccount {
  id: number;
  bankName: string;
  bankCode: string;
  accountNo: string;
  startDate: string | null;
  endDate: string | null;
  transactionCount: number;
  totalIncome: number;
  totalExpense: number;
  overview: AccountBalanceOverview | null;
}

/** 月度收支 */
export interface MonthlyFlow {
  month: string;
  income: number;
  expense: number;
  net: number;
  count: number;
}

/** 按户名汇总：总入账/总出款 + 逐月收支 + 账户明细 */
export interface HolderAnalysis {
  accountHolder: string;
  statementCount: number;
  accountCount: number;
  transactionCount: number;
  incomeCount: number;
  expenseCount: number;
  totalIncome: number;
  totalExpense: number;
  netAmount: number;
  /** 已剔除的同名内部划转笔数/金额（对方户名=本流水户名） */
  excludedSelfTransferCount?: number;
  excludedSelfTransferAmount?: number;
  startDate: string | null;
  endDate: string | null;
  accounts: AnalysisAccount[];
  monthly: MonthlyFlow[];
}

/** 往来对手一行 */
export interface CounterpartyRow {
  name: string;
  displayName: string;
  incomeCount: number;
  incomeTotal: number;
  expenseCount: number;
  expenseTotal: number;
  netAmount: number;
  totalFlow: number;
  lastDate: string | null;
  accountCount: number;
  holderCount: number;
  transactionCount: number;
  selfTransferCount: number;
  selfTransferAmount: number;
}

/** 往来对手可筛选账户 */
export interface CounterpartyAccountOption {
  accountNo: string;
  bankName: string;
  accountHolder: string;
}

/** 往来对手分析结果 */
export interface CounterpartyAnalysis {
  counterpartyCount: number;
  dualCount: number;
  transactionCount: number;
  excludedBlankCount: number;
  totalIncome: number;
  totalExpense: number;
  selfTransferCount: number;
  selfTransferAmount: number;
  holders: string[];
  accounts: CounterpartyAccountOption[];
  items: CounterpartyRow[];
  /** 双向对手总数（items 为当前页） */
  total?: number;
}

/** 取现记录一条 */
export interface CashWithdrawalItem {
  id: number;
  statementId: number;
  transDate: string;
  amount: number;
  summary: string;
  matchedKeywords: string[];
  bankName: string;
  accountNo: string;
  accountHolder: string;
}

/** 取现记录统计 */
export interface CashWithdrawalAnalysis {
  accountHolder: string;
  count: number;
  totalAmount: number;
  largestAmount: number;
  startDate: string | null;
  endDate: string | null;
  /** 第三方钱包账单中「提现」（钱包转回银行卡）被排除的笔数 */
  excludedWalletCount: number;
  keywords: string[];
  items: CashWithdrawalItem[];
  /** 取现总笔数（items 为当前页） */
  total?: number;
}

/** 高频支出对手一行 */
export interface FrequentExpenseRow {
  name: string;
  displayName: string;
  expenseCount: number;
  expenseTotal: number;
  avgAmount: number;
  lastDate: string | null;
  accountCount: number;
  holderCount: number;
}

/** 交易对手高频支出统计 */
export interface FrequentExpenseAnalysis {
  accountHolder: string;
  minCount: number;
  minAmount: number;
  counterpartyCount: number;
  scannedCounterpartyCount: number;
  scannedExpenseCount: number;
  excludedBlankCount: number;
  excludedSelfTransferCount: number;
  excludedSelfTransferAmount: number;
  matchedExpenseTotal: number;
  items: FrequentExpenseRow[];
  /** 命中阈值的对手总数（items 为当前页） */
  total?: number;
}

/** 流水 PDF 上传导入结果 */
export interface StatementImportResult {
  mode: string;
  bankCode: string | null;
  bankName: string | null;
  accountNo: string | null;
  accountHolder: string | null;
  startDate: string | null;
  endDate: string | null;
  statementId: number | null;
  transactionCount: number;
  totalIncome: number | null;
  incomeCount: number | null;
  totalExpense: number | null;
  expenseCount: number | null;
  duplicated: boolean;
  merged: boolean;
  warnings: string[];
  /** STATEMENT=账单流水，CREDIT_REPORT=信用报告 */
  documentType?: string;
  /** 报告编号（documentType=CREDIT_REPORT 时返回） */
  reportNo?: string | null;
  /** 报告主体名称（documentType=CREDIT_REPORT 时返回） */
  reportName?: string | null;
  /** 报告明细条数（documentType=CREDIT_REPORT 时返回） */
  reportItemCount?: number | null;
  /** 报告主键（documentType=CREDIT_REPORT 时返回，用于上传后跳转明细） */
  reportId?: number | null;
}

/** 征信报告列表行 */
export interface CreditReportRow {
  id: number;
  reportNo: string | null;
  reportTime: string | null;
  reportType: string | null;
  name: string;
  idType: string | null;
  idNo: string | null;
  zhongzhengCode: string | null;
  registeredCapital: number | null;
  businessStatus: string | null;
  creditCardCount: number | null;
  activeCreditCardCount: number | null;
  loanCount: number | null;
  activeLoanCount: number | null;
  guaranteeForCompanyCount: number | null;
  loanBalance: number | null;
  attentionBalance: number | null;
  badBalance: number | null;
  overdueAccountCount: number | null;
  createUser: string | null;
  createTime: string | null;
}

/** 征信报告明细条目 */
export interface CreditReportItem {
  id: number;
  itemType: string | null;
  itemNo: string | null;
  orgName: string | null;
  openDate: string | null;
  queryDate: string | null;
  expiryDate: string | null;
  closeDate: string | null;
  productType: string | null;
  currency: string | null;
  amount: number | null;
  usedAmount: number | null;
  balance: number | null;
  status: string | null;
  riskClass: string | null;
  overdueAmount: number | null;
  overduePrincipal: number | null;
  overdueMonths: number | null;
  lastRepayDate: string | null;
  lastRepayAmount: number | null;
  lastRepayForm: string | null;
  reportDate: string | null;
  tailNo: string | null;
  accountNo: string | null;
  guaranteeCompanyName: string | null;
  guaranteeCompanyIdNo: string | null;
  responsibilityType: string | null;
  queryReason: string | null;
  querySubject: string | null;
  rawSentence: string | null;
}

/** 征信报告详情 */
export interface CreditReportDetail extends CreditReportRow {
  orgCode: string | null;
  queryOrg: string | null;
  maritalStatus: string | null;
  economicType: string | null;
  organizationType: string | null;
  enterpriseScale: string | null;
  industry: string | null;
  establishYear: string | null;
  regAddress: string | null;
  officeAddress: string | null;
  legalRepresentative: string | null;
  actualController: string | null;
  mainShareholder: string | null;
  shareholderCount: number | null;
  creditOrgCount: number | null;
  firstCreditYear: string | null;
  unclosedOrgCount: number | null;
  guaranteeBalance: number | null;
  recoveredBalance: number | null;
  unclosedAccountCount: number | null;
  unclosedBalance: number | null;
  nonCreditAccountCount: number | null;
  taxArrearsCount: number | null;
  civilJudgmentCount: number | null;
  enforcementCount: number | null;
  penaltyCount: number | null;
  nonRevolvingTotal: number | null;
  nonRevolvingUsed: number | null;
  nonRevolvingAvailable: number | null;
  revolvingTotal: number | null;
  revolvingUsed: number | null;
  revolvingAvailable: number | null;
  guaranteeForPersonCount: number | null;
  overdue90Count: number | null;
  items: CreditReportItem[];
}

/** 关键词命中统计 */
export interface KeywordStat {
  keyword: string;
  count: number;
  amount: number;
}

/** 关键词命中逐笔 */
export interface KeywordTxnRow {
  id: number;
  statementId: number;
  transDate: string;
  direction: string;
  amount: number;
  counterpartyName: string;
  summary: string;
  remark: string;
  bankName: string;
  accountNo: string;
  accountHolder: string;
  matchedKeywords: string[];
}

/** 关键词月度命中 */
export interface KeywordMonthRow {
  month: string;
  incomeAmount: number;
  incomeCount: number;
  keywordStats: KeywordStat[];
}

/** 单个关键词分组的命中结果 */
export interface KeywordGroupResult {
  groupId: number;
  name: string;
  keywords: string;
  fields: string;
  keywordList: string[];
  direction: string;
  hitCount: number;
  hitRate: number;
  hitAmount: number;
  keywordStats: KeywordStat[];
  details: KeywordTxnRow[];
  months: KeywordMonthRow[];
  detailsTruncated?: boolean;
  /** 命中总笔数（details 为当前页） */
  total?: number;
}

/** 关键词命中分析结果 */
export interface KeywordAnalysisResult {
  scopeHolder: string;
  totalScanned: number;
  groups: KeywordGroupResult[];
}

/** 关键词分组配置：与 Web 端同一套字段 */
export interface KeywordGroupConfig {
  id: number;
  name: string;
  keywords: string;
  fields: string;
  direction: string;
  enabled: boolean;
  builtin: boolean;
  remark: string;
}

/** 风险警示命中原因 */
export interface RiskAlertMark {
  matchType: 'NAME_ACCOUNT' | 'NAME';
  library: string;
  libraryLabel: string;
  targetName: string;
  nameMatched: boolean;
  accountMatched: boolean;
  hint: string;
}

/** 风险警示逐笔 */
export interface RiskAlertRow {
  transactionId: number | null;
  statementId: number | null;
  transDate: string | null;
  direction: string | null;
  amount: number | null;
  counterpartyName: string | null;
  counterpartyAccount: string | null;
  matchType: 'NAME_ACCOUNT' | 'NAME';
  library: string;
  libraryLabel: string;
  targetName: string;
  hint: string;
}

/** 风险警示分组 */
export interface RiskAlertGroup {
  targetName: string;
  library: string;
  libraryLabel: string;
  matchType: 'NAME_ACCOUNT' | 'NAME';
  count: number;
  totalAmount: number;
  rowsTruncated: boolean;
  rows: RiskAlertRow[];
}

/** 风险警示汇总 */
export interface RiskAlertHolderTag {
  tagId?: number;
  code?: string;
  name: string;
  color?: string;
}

export interface RiskAlertSummary {
  totalCount: number;
  targetCount: number;
  totalAmount: number;
  groups: RiskAlertGroup[];
  /** 当前客户自身命中的客户标签（如黑名单客户），不计入 totalCount/totalAmount */
  holderTags?: RiskAlertHolderTag[];
}

/** 往来对手逐笔 */
export interface CounterpartyTxn {
  id: number;
  statementId: number;
  transDate: string;
  direction: string;
  amount: number;
  summary: string;
  bankName: string;
  /** 本人账户（交易流水所属账户） */
  accountNo: string;
  accountHolder: string;
  /** 对手（交易对方）账号 */
  counterpartyAccount?: string;
  selfTransfer: boolean;
}

/** 单个对手的逐笔明细 */
export interface CounterpartyDetail {
  name: string;
  displayName: string;
  incomeCount: number;
  incomeTotal: number;
  expenseCount: number;
  expenseTotal: number;
  netAmount: number;
  selfTransferCount: number;
  selfTransferAmount: number;
  items: CounterpartyTxn[];
  /** 命中总笔数（items 为当前页） */
  total?: number;
}

/** 流水单查询参数 */
export interface StatementQuery {
  keyword?: string;
  bankCode?: string;
  /** 户名（后端按包含匹配） */
  accountHolder?: string;
  page?: number;
  size?: number;
}

/** 明细查询参数 */
export interface TransactionQuery {
  statementId: string;
  direction?: string;
  keyword?: string;
  /** 交易日期区间，格式 YYYY-MM-DD */
  transDateFrom?: string;
  transDateTo?: string;
  /** 金额区间，支持负数 */
  minAmount?: string;
  maxAmount?: string;
  page?: number;
  size?: number;
}

/** 风控指标明细行 */
export interface RiskMetricItem {
  name: string;
  income?: number | null;
  expense?: number | null;
  count?: number | null;
  amount?: number | null;
  extra?: string | null;
}

/** 风控指标一项 */
export interface RiskMetricView {
  code: string;
  name: string;
  dimension?: string | null;
  dimensionName?: string | null;
  unit: string;
  value?: number | null;
  valueText: string;
  level: 'NORMAL' | 'WARN' | 'DANGER' | 'UNKNOWN' | string;
  note?: string | null;
  count?: number | null;
  amount?: number | null;
  items: RiskMetricItem[];
}

/** 风控指标维度分组 */
export interface RiskMetricGroup {
  code: string;
  name: string;
  metrics: RiskMetricView[];
}

/** 风控指标响应（与 Web 同源） */
export interface RiskMetricsResponse {
  accountHolder: string;
  holderNorm: string;
  periodStart: string;
  periodEnd: string;
  completeMonths: number;
  periodNote: string;
  dataVersion: number;
  generatedAt: string;
  groups: RiskMetricGroup[];
  warnings: string[];
}

/** 指标下钻类型：与后端 /bank-statements/metrics/details 的 type 对应 */
export type RiskMetricDetailType =
  | 'LARGE'
  | 'CASH'
  | 'FAST'
  | 'SELF'
  | 'BALANCE'
  | 'INTEREST';

/** 指标下钻逐笔明细行；BALANCE 类型为每日日终余额 */
export interface RiskMetricDetailRow {
  id: number;
  statementId: number;
  transDate: string;
  transTime?: string | null;
  direction?: string;
  amount?: number | null;
  counterpartyName?: string;
  summary?: string;
  bankName?: string;
  accountNo?: string;
  accountHolder?: string;
}

/** 指标下钻分页结果 */
export interface RiskMetricDetailPage {
  total: number;
  page: number;
  size: number;
  items: RiskMetricDetailRow[];
}
