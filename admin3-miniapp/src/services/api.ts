import Taro from '@tarojs/taro';
import { callFunction } from './cloud';
import { clearToken, getToken, redirectToLogin, request, setToken } from '@/utils/request';
import { canUseAnyService, resolveApiBase, USE_ANY_SERVICE } from '@/config';
import {
  callContainer,
  callContainerBinary,
  describeChannelError
} from '@/utils/cloudContainer';
import type {
  AccountHolderOption,
  CashWithdrawalAnalysis,
  CounterpartyAnalysis,
  CounterpartyDetail,
  CreditReportDetail,
  CreditReportRow,
  DashboardStats,
  FrequentExpenseAnalysis,
  HolderAnalysis,
  KeywordAnalysisResult,
  PageResult,
  RiskAlertSummary,
  RiskMetricsResponse,
  RiskTagItem,
  RiskTagStat,
  RiskTagSubject,
  Statement,
  StatementImportResult,
  StatementQuery,
  Transaction,
  TransactionQuery,
  UserProfile
} from '@/types';

/**
 * 业务接口层
 *
 * 微信端直接调用后台 `/admin3` 接口，登录后使用后台会话 token，
 * 可见范围与 Web 端共用「组织架构 + 分享」权限；
 * 非微信端（H5 预览）回落到 src/data 下的 mock。
 */

const isWeapp = process.env.TARO_ENV === 'weapp';

/** 微信尚未绑定后台账号 */
export type NeedBindError = Error & {
  readonly code: 'NEED_BIND';
  readonly openid: string;
};

/**
 * 创建“未绑定”错误。
 *
 * 小程序运行时存在多 realm / 编译产物差异，`class extends Error` 的实例在
 * 某些环境下构造器引用会丢失，导致 `instanceof` 右侧不是对象。这里改用普通
 * Error + 标记字段，避免依赖原型链。
 */
export function createNeedBindError(openid: string): NeedBindError {
  const error = new Error('该微信尚未绑定后台账号') as NeedBindError;
  error.name = 'NeedBindError';
  (error as { code: 'NEED_BIND' }).code = 'NEED_BIND';
  (error as { openid: string }).openid = openid;
  return error;
}

/** 判断是否为未绑定错误，不依赖 instanceof */
export function isNeedBindError(error: unknown): error is NeedBindError {
  return (
    typeof error === 'object' &&
    error !== null &&
    (error as { code?: string }).code === 'NEED_BIND'
  );
}

interface RawStatement {
  id: number;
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
  isMine?: boolean;
  uploaderName?: string;
  createUser?: string;
  orgName?: string;
}

interface RawTransaction {
  id: number;
  seqNo: number;
  transDate: string;
  transTime?: string;
  amount: number;
  balance?: number;
  direction?: string;
  counterpartyName?: string;
  counterpartyAccount?: string;
  summary?: string;
  remark?: string;
}

interface RawLargeItem {
  id: number;
  statementId: number;
  transDate: string;
  amount: number;
  counterpartyName?: string;
  summary?: string;
}

interface RawDashboard {
  totalCount: number;
  totalIncome: number;
  totalExpense: number;
  todayCount: number;
  anomalyCount: number;
  daily: { date: string; income: number; expense: number }[];
  categories: { name: string; amount: number; percent: number }[];
  topCounterparties: { name: string; amount: number }[];
  recentLarge: RawLargeItem[];
}

interface PageResponse<T> {
  content: T[];
  totalElements: number;
}

interface RawMiniUser {
  userId: number;
  username: string;
  nickname: string;
  avatar: string;
  orgName: string | null;
  permissions: string[];
  lastLoginTime: string;
}

interface RawLoginResult {
  bound: boolean;
  openid: string;
  token: string | null;
  user: RawMiniUser | null;
}

interface RawHolderOption {
  accountHolder: string;
  statementCount: number;
  accountCount: number;
}

interface RawAnalysisAccount {
  id: number;
  bankName: string;
  bankCode: string;
  accountNo: string;
  startDate: string | null;
  endDate: string | null;
  transactionCount: number;
  totalIncome: number;
  totalExpense: number;
  overview: RawBalanceOverview | null;
}

interface RawMaxBalanceTxn {
  transactionId: number | null;
  transDate: string | null;
  amount: number;
  direction: string | null;
  counterpartyName: string | null;
  summary: string | null;
  remark: string | null;
}

interface RawInterestItem {
  transactionId: number;
  transDate: string | null;
  amount: number;
  direction: string | null;
  counterpartyName: string | null;
  summary: string | null;
}

interface RawBalanceOverview {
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
  maxBalanceTxn: RawMaxBalanceTxn | null;
  note: string | null;
  interestCount: number;
  interestTotal: number;
  interests: RawInterestItem[];
  interestExpenseCount: number;
  interestExpenseTotal: number;
  interestExpenses: RawInterestItem[];
}

interface RawCounterpartyRow {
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

interface RawCounterpartyAccountOption {
  accountNo: string;
  bankName: string;
  accountHolder: string;
}

interface RawCounterpartyAnalysis {
  counterpartyCount: number;
  dualCount: number;
  transactionCount: number;
  excludedBlankCount: number;
  totalIncome: number;
  totalExpense: number;
  selfTransferCount: number;
  selfTransferAmount: number;
  holders: string[];
  accounts: RawCounterpartyAccountOption[];
  items: RawCounterpartyRow[];
  /** 双向对手总数（items 为当前页） */
  total?: number;
}

interface RawCashWithdrawalItem {
  id: number;
  statementId: number;
  transDate: string | null;
  amount: number | null;
  summary: string | null;
  matchedKeywords?: string[];
  bankName: string | null;
  accountNo: string | null;
  accountHolder: string | null;
}

interface RawCashWithdrawalAnalysis {
  accountHolder: string;
  count: number;
  totalAmount: number | null;
  largestAmount: number | null;
  startDate: string | null;
  endDate: string | null;
  excludedWalletCount?: number;
  keywords?: string[];
  items?: RawCashWithdrawalItem[];
  /** 取现总笔数（items 为当前页） */
  total?: number;
}

interface RawFrequentExpenseRow {
  name: string;
  displayName: string;
  expenseCount: number;
  expenseTotal: number | null;
  avgAmount: number | null;
  lastDate: string | null;
  accountCount: number;
  holderCount: number;
}

interface RawFrequentExpenseAnalysis {
  accountHolder: string;
  minCount: number;
  minAmount: number | null;
  counterpartyCount: number;
  scannedCounterpartyCount: number;
  scannedExpenseCount: number;
  excludedBlankCount: number;
  excludedSelfTransferCount: number;
  excludedSelfTransferAmount: number | null;
  matchedExpenseTotal: number | null;
  items?: RawFrequentExpenseRow[];
  /** 命中阈值的对手总数（items 为当前页） */
  total?: number;
}

interface RawMonthlyFlow {
  month: string;
  income: number;
  expense: number;
  net: number;
  count: number;
}

interface RawHolderAnalysis {
  accountHolder: string;
  statementCount: number;
  accountCount: number;
  transactionCount: number;
  incomeCount: number;
  expenseCount: number;
  totalIncome: number;
  totalExpense: number;
  netAmount: number;
  startDate: string | null;
  endDate: string | null;
  accounts: RawAnalysisAccount[];
  monthly: RawMonthlyFlow[];
}

interface RawKeywordStat {
  keyword: string;
  count: number;
  amount: number;
}

interface RawKeywordTxnRow {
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

interface RawKeywordMonthRow {
  month: string;
  incomeAmount: number;
  incomeCount: number;
  keywordStats: RawKeywordStat[];
}

interface RawKeywordGroup {
  groupId: number;
  name: string;
  keywords: string;
  fields: string;
  keywordList: string[];
  direction: string;
  hitCount: number;
  hitRate: number;
  hitAmount: number;
  keywordStats: RawKeywordStat[];
  details: RawKeywordTxnRow[];
  months: RawKeywordMonthRow[];
  detailsTruncated?: boolean;
  /** 命中总笔数（details 为当前页） */
  total?: number;
}

interface RawKeywordAnalysis {
  scopeHolder: string;
  totalScanned: number;
  groups: RawKeywordGroup[];
}

interface RawRiskAlertRow {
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

interface RawRiskAlertGroup {
  targetName: string;
  library: string;
  libraryLabel: string;
  matchType: 'NAME_ACCOUNT' | 'NAME';
  count: number;
  totalAmount: number;
  rowsTruncated: boolean;
  rows: RawRiskAlertRow[];
}

interface RawRiskAlertSummary {
  totalCount: number;
  targetCount: number;
  totalAmount: number;
  groups: RawRiskAlertGroup[];
}

interface RawRiskAlertResult {
  marks: Record<string, unknown>;
  summary: RawRiskAlertSummary | null;
}

interface RawCounterpartyTxn {
  id: number;
  statementId: number;
  transDate: string;
  direction: string;
  amount: number;
  summary: string;
  bankName: string;
  accountNo: string;
  accountHolder: string;
  selfTransfer: boolean;
}

interface RawCounterpartyDetail {
  name: string;
  displayName: string;
  incomeCount: number;
  incomeTotal: number;
  expenseCount: number;
  expenseTotal: number;
  netAmount: number;
  selfTransferCount: number;
  selfTransferAmount: number;
  items: RawCounterpartyTxn[];
  /** 命中总笔数（items 为当前页） */
  total?: number;
}

const toStatement = (raw: RawStatement): Statement => ({
  _id: String(raw.id),
  bankCode: raw.bankCode,
  bankName: raw.bankName,
  accountHolder: raw.accountHolder,
  accountNo: raw.accountNo,
  startDate: raw.startDate,
  endDate: raw.endDate,
  currency: raw.currency,
  transactionCount: raw.transactionCount,
  totalIncome: Number(raw.totalIncome),
  totalExpense: Number(raw.totalExpense),
  createTime: raw.createTime,
  isMine: Boolean(raw.isMine),
  uploaderName: raw.uploaderName || raw.createUser,
  orgName: raw.orgName
});

const toTransaction = (raw: RawTransaction, statementId: string): Transaction => ({
  _id: String(raw.id),
  statementId,
  seqNo: raw.seqNo,
  transDate: raw.transDate,
  transTime: raw.transTime,
  amount: Number(raw.amount),
  balance: raw.balance === undefined ? undefined : Number(raw.balance),
  direction: raw.direction || (Number(raw.amount) >= 0 ? '入' : '出'),
  counterpartyName: raw.counterpartyName,
  counterpartyAccount: raw.counterpartyAccount,
  summary: raw.summary,
  remark: raw.remark
});

const toProfile = (raw: RawMiniUser): UserProfile => ({
  userId: raw.userId,
  username: raw.username,
  nickname: raw.nickname || raw.username,
  avatar: raw.avatar || '',
  orgName: raw.orgName || '',
  permissions: raw.permissions || [],
  lastLoginTime: raw.lastLoginTime
});

/** 微信登录：已绑定返回用户信息，未绑定抛 NeedBindError */
export async function login(): Promise<{ user: UserProfile }> {
  if (!isWeapp) {
    return callFunction<{ user: UserProfile }>('login');
  }
  const { code } = await Taro.login();
  const result = await request<RawLoginResult>('/api/miniapp/login', {
    method: 'POST',
    data: { code }
  });
  if (!result.bound || !result.token || !result.user) {
    throw createNeedBindError(result.openid);
  }
  setToken(result.token);
  return { user: toProfile(result.user) };
}

/** 首次使用：用后台账号密码绑定当前微信 */
export async function bindAccount(
  username: string,
  password: string
): Promise<{ user: UserProfile }> {
  if (!isWeapp) {
    return callFunction<{ user: UserProfile }>('login');
  }
  const { code } = await Taro.login();
  const result = await request<RawLoginResult>('/api/miniapp/bind', {
    method: 'POST',
    data: { code, username, password }
  });
  if (!result.token || !result.user) {
    throw new Error('绑定失败，请重试');
  }
  setToken(result.token);
  return { user: toProfile(result.user) };
}

/**
 * 头像地址解析。
 *
 * <p>后端本地存储返回的是站点相对地址（如 `storage/fetch/avatars/2026/12/01/x.png`），
 * 小程序 `<Image>` 会把它按页面路径解析成 `pages/mine/storage/fetch/...` 而加载失败，
 * 这里统一补成后端绝对地址；历史默认值（如 `avatar.jpg`）在小程序包内不存在，返回空串走占位。
 */
export function resolveAvatarUrl(value?: string | null): string {
  const raw = value?.trim();
  if (!raw) return '';
  if (/^(https?:|wxfile:|cloud:)/i.test(raw)) return raw;
  const base = resolveApiBase();
  if (raw.startsWith('/')) return `${base}${raw}`;
  if (raw.startsWith('storage/')) return `${base}/${raw}`;
  return '';
}

/**
 * 读取本地文件为 ArrayBuffer（云通道二进制上传用）。
 *
 * <p>显式指定 base64 编码读取：不传 encoding 时不同运行环境的返回类型不一致
 * （ArrayBuffer 或字符串），直接判断 instanceof ArrayBuffer 会把正常返回误判成失败。
 */
const readFileAsArrayBuffer = (filePath: string): Promise<ArrayBuffer> =>
  new Promise((resolve, reject) => {
    Taro.getFileSystemManager().readFile({
      filePath,
      encoding: 'base64',
      success: (res) => {
        const data = res.data as string | ArrayBuffer;
        if (data instanceof ArrayBuffer) {
          resolve(data);
          return;
        }
        if (typeof data === 'string') {
          try {
            resolve(Taro.base64ToArrayBuffer(data));
          } catch (err) {
            reject(new Error(`读取头像文件失败：base64 解码失败（${(err as Error)?.message || err}）`));
          }
          return;
        }
        reject(new Error(`读取头像文件失败：返回类型异常（${Object.prototype.toString.call(data)}）`));
      },
      fail: (err) => {
        const detail = err?.errMsg || JSON.stringify(err) || '未知错误';
        reject(new Error(`读取头像文件失败：${detail}（filePath=${filePath}）`));
      }
    });
  });

/** 从上传接口返回值里取文件地址，相对 key 转成可展示的 fetch 路径 */
const pickUploadedUrl = (payload: any): string => {
  const first = Array.isArray(payload) ? payload[0] : payload;
  const url = first?.url || (first?.key ? `storage/fetch/${first.key}` : '');
  if (!url) {
    throw new Error('头像上传未返回地址，请重试');
  }
  return url;
};

/** 头像分片大小：64KB 原文 base64 后约 87KB，低于云通道 JSON 请求体 100KiB 上限 */
const AVATAR_CHUNK_BYTES = 64 * 1024;

/** 根据文件名推断图片 MIME，便于后端按图片类型落库 */
const guessImageContentType = (fileName: string): string => {
  const ext = fileName.toLowerCase().split('.').pop() || '';
  switch (ext) {
    case 'png':
      return 'image/png';
    case 'gif':
      return 'image/gif';
    case 'webp':
      return 'image/webp';
    case 'bmp':
      return 'image/bmp';
    default:
      return 'image/jpeg';
  }
};

/**
 * 头像分片上传（JSON + base64）。
 *
 * <p>云通道对 ArrayBuffer 请求体不稳定（-606001 等系统错误），统一改成 64KB 原文一片、
 * base64 后放进 JSON，逐片调用后端；初始化/分片/合并都走 {@link request}，
 * 云通道不可用时由 request 自动回退到 https 直连，无需再单独实现 multipart 兜底。
 */
const uploadAvatarByChunks = async (filePath: string, fileName: string): Promise<string> => {
  const buffer = await readFileAsArrayBuffer(filePath);
  if (buffer.byteLength === 0) {
    throw new Error('图片内容为空，请重新选择');
  }
  const contentType = guessImageContentType(fileName);
  const safeName = /\.[a-z0-9]+$/i.test(fileName) ? fileName : `${fileName || 'avatar'}.jpg`;
  const totalChunks = Math.max(1, Math.ceil(buffer.byteLength / AVATAR_CHUNK_BYTES));
  console.info(`[Upload] 头像分片 init size=${buffer.byteLength} chunks=${totalChunks}`);
  const created = await request<{ uploadId?: string }>('/storage/upload-chunk/init', {
    method: 'POST',
    data: { fileName: safeName, totalChunks, totalSize: buffer.byteLength }
  });
  const uploadId = created?.uploadId;
  if (!uploadId) {
    throw new Error('服务端未返回上传任务编号');
  }
  for (let index = 0; index < totalChunks; index += 1) {
    const start = index * AVATAR_CHUNK_BYTES;
    const end = Math.min(start + AVATAR_CHUNK_BYTES, buffer.byteLength);
    const data = toBase64(new Uint8Array(buffer, start, end - start));
    try {
      await request<{ received?: number }>(`/storage/upload-chunk/${uploadId}/${index}`, {
        method: 'POST',
        data: { data }
      });
    } catch (err) {
      throw new Error(
        `头像上传失败（第 ${index + 1}/${totalChunks} 片）：${(err as Error)?.message || err}`
      );
    }
    console.info(`[Upload] 头像分片 ${index + 1}/${totalChunks} 完成（base64 ${data.length}B）`);
  }
  const files = await request<{ url?: string; key?: string }[]>(
    `/storage/upload-chunk/${uploadId}/complete`,
    {
      method: 'POST',
      data: { fileName: safeName, contentType, category: 'avatar' }
    }
  );
  return pickUploadedUrl(files);
};

/** 上传头像文件到后端存储，返回可落库的头像地址 */
export async function uploadAvatarFile(filePath: string, fileName: string): Promise<string> {
  if (!isWeapp) {
    throw new Error('请在微信中更换头像');
  }
  if (!getToken()) {
    clearToken();
    redirectToLogin();
    throw new Error('登录已过期，请重新登录');
  }
  const rawName = (fileName || '').trim() || 'avatar.jpg';
  return uploadAvatarByChunks(filePath, rawName);
}

/** 保存当前登录用户的头像 */
export async function updateAvatar(avatar: string): Promise<void> {
  await request('/users/me/avatar', {
    method: 'PUT',
    data: { avatar }
  });
}

/** 修改当前登录用户的密码（校验旧密码） */
export async function changePassword(oldPassword: string, newPassword: string): Promise<void> {
  await request('/users/password', {
    method: 'POST',
    data: { oldPassword, newPassword }
  });
}

export async function getDashboard(days: number): Promise<DashboardStats> {
  if (!isWeapp) {
    return callFunction<DashboardStats>('getDashboard', { days });
  }
  const raw = await request<RawDashboard>('/bank-statements/dashboard', {
    data: { days }
  });
  return {
    totalCount: raw.totalCount,
    totalIncome: Number(raw.totalIncome),
    totalExpense: Number(raw.totalExpense),
    todayCount: raw.todayCount,
    largeCount: raw.anomalyCount,
    daily: (raw.daily || []).map((item) => ({
      date: item.date,
      income: Number(item.income),
      expense: Number(item.expense)
    })),
    categories: (raw.categories || []).map((item) => ({
      name: item.name,
      amount: Number(item.amount),
      percent: Number(item.percent)
    })),
    topCounterparties: (raw.topCounterparties || []).map((item) => ({
      name: item.name,
      amount: Number(item.amount)
    })),
    recentLarge: (raw.recentLarge || []).map((item) => ({
      _id: String(item.id),
      statementId: String(item.statementId),
      seqNo: 0,
      transDate: item.transDate,
      amount: Number(item.amount),
      direction: Number(item.amount) >= 0 ? '入' : '出',
      counterpartyName: item.counterpartyName,
      summary: item.summary
    }))
  };
}

export async function getStatements(
  query: StatementQuery = {}
): Promise<PageResult<Statement>> {
  if (!isWeapp) {
    return callFunction<PageResult<Statement>>('getStatements', query);
  }
  const raw = await request<PageResponse<RawStatement>>('/bank-statements', {
    data: {
      page: query.page || 1,
      size: query.size || 10,
      keyword: query.keyword,
      bankCode: query.bankCode
    }
  });
  return {
    list: (raw.content || []).map(toStatement),
    total: raw.totalElements
  };
}

export async function getStatementDetail(id: string): Promise<Statement> {
  if (!isWeapp) {
    return callFunction<Statement>('getStatementDetail', { id });
  }
  const raw = await request<RawStatement>(`/bank-statements/${id}`);
  return toStatement(raw);
}

/** 删除流水单：后端会级联清理交易明细、分享记录与网贷命中记录 */
export async function deleteStatement(id: string): Promise<void> {
  if (!isWeapp) {
    // H5 预览走本地 mock，没有删除能力，明确提示而不是静默失败
    throw new Error('预览环境不支持删除，请在微信小程序中操作');
  }
  await request<void>(`/bank-statements/${id}`, { method: 'DELETE' });
}

export async function getTransactions(
  query: TransactionQuery
): Promise<PageResult<Transaction>> {
  if (!isWeapp) {
    return callFunction<PageResult<Transaction>>('getTransactions', query);
  }
  const raw = await request<PageResponse<RawTransaction>>(
    `/bank-statements/${query.statementId}/transactions`,
    {
      data: {
        page: query.page || 1,
        size: query.size || 20,
        direction: query.direction,
        keyword: query.keyword,
        transDateFrom: query.transDateFrom,
        transDateTo: query.transDateTo,
        minAmount: query.minAmount,
        maxAmount: query.maxAmount
      }
    }
  );
  return {
    list: (raw.content || []).map((item) => toTransaction(item, query.statementId)),
    total: raw.totalElements
  };
}

/**
 * 标签定义列表：系统内置标签 + 自定义标签，打标弹层据此渲染全部可选项。
 *
 * <p>返回项含 code / name / color / builtin / description，与 Web 端个人标记库同源。
 */
export async function getTagDefinitions(
  subjectType: 'CUSTOMER' | 'COUNTERPARTY'
): Promise<RiskTagItem[]> {
  const list = await request<RiskTagItem[]>(
    `/risk/tags?subjectType=${encodeURIComponent(subjectType)}`
  );
  return Array.isArray(list) ? list : [];
}

/**
 * 新建自定义标签：重名时后端返回业务错误「标签名称已存在」。
 * 权限：对手 risk:counterparty:manage；客户 risk:blacklist:manage。
 * color / description 不传时由后端自动分配颜色、描述留空。
 */
export async function createRiskTag(
  subjectType: 'CUSTOMER' | 'COUNTERPARTY',
  name: string,
  color?: string,
  description?: string
): Promise<RiskTagItem> {
  return request<RiskTagItem>('/risk/tags', {
    method: 'POST',
    data: { subjectType, name, color, description }
  });
}

/**
 * 标签统计：当前用户可见标签及其被打标主体数，与 Web 端标签统计同源。
 *
 * <p>subjectType 可选，缺省统计全部主体类型；返回非数组时按空列表处理。
 * 权限：任一 risk:funder:view / risk:blacklist:view / risk:counterparty:view。
 */
export async function getRiskTagStats(
  subjectType?: 'CUSTOMER' | 'COUNTERPARTY'
): Promise<RiskTagStat[]> {
  const query = subjectType ? `?subjectType=${encodeURIComponent(subjectType)}` : '';
  const list = await request<RiskTagStat[]>(`/risk/tags/stats${query}`);
  return Array.isArray(list) ? list : [];
}

/**
 * 标签下的打标主体：按标记时间倒序，返回非数组时按空列表处理。
 * 标签不可见时后端返回「无权查看其他组织的标签」。
 */
export async function getRiskTagSubjects(tagId: number): Promise<RiskTagSubject[]> {
  const list = await request<RiskTagSubject[]>(`/risk/tags/${tagId}/subjects`);
  return Array.isArray(list) ? list : [];
}

/**
 * 标签使用情况：被多少个主体打过该标签，删除前据此提示影响范围。
 * 仅自定义标签（builtin=false）有维护入口。
 */
export async function getRiskTagUsage(id: number): Promise<{ linkCount: number }> {
  const result = await request<{ linkCount?: number }>(`/risk/tags/${id}/usage`);
  return { linkCount: Number(result?.linkCount) || 0 };
}

/**
 * 修改自定义标签名称：仅 builtin=false 可改。
 * 权限：对手 risk:counterparty:manage；客户 risk:blacklist:manage。
 */
export async function updateRiskTag(
  id: number,
  name: string,
  color?: string,
  description?: string
): Promise<RiskTagItem> {
  return request<RiskTagItem>(`/risk/tags/${id}`, {
    method: 'PUT',
    data: { name, color, description }
  });
}

/**
 * 删除自定义标签定义：后端级联移除该标签的全部打标关联，返回移除的关联条数。
 * 权限：对手 risk:counterparty:manage；客户 risk:blacklist:manage。
 */
export async function deleteRiskTag(id: number): Promise<{ removedLinks: number }> {
  const result = await request<{ removedLinks?: number }>(`/risk/tags/${id}`, {
    method: 'DELETE'
  });
  return { removedLinks: Number(result?.removedLinks) || 0 };
}

/**
 * 按名称批量取风险标签：一次传当前页出现的名称，返回归一化名称 -> 标签数组。
 * 后端已做名称归一化（去空白+小写），与 Web 端共用同一份标签数据。
 */
export async function getRiskTags(
  subjectType: 'CUSTOMER' | 'COUNTERPARTY',
  names: string[]
): Promise<Record<string, RiskTagItem[]>> {
  if (!isWeapp) {
    return {};
  }
  return request<Record<string, RiskTagItem[]>>('/risk/tags/batch', {
    method: 'POST',
    data: { subjectType, names }
  });
}

/**
 * 手工打标（与 Web 端同一接口）：subjectKey 传名称，后端会去掉空白并转小写。
 *
 * <p>对手：FUNDER（民间资方）/ BLACKLIST_CP（黑名单对手）；客户：BLACKLIST_CUSTOMER。
 * 权限：risk:funder:manage / risk:counterparty:manage / risk:blacklist:manage。
 */
export async function linkRiskTag(
  subjectType: 'CUSTOMER' | 'COUNTERPARTY',
  subjectKey: string,
  tagCode: string
): Promise<RiskTagItem[]> {
  return request<RiskTagItem[]>('/risk/tags/link', {
    method: 'POST',
    data: { subjectType, subjectKey, tagCode }
  });
}

/** 取消手工打标（系统标签不可取消） */
export async function unlinkRiskTag(
  subjectType: 'CUSTOMER' | 'COUNTERPARTY',
  subjectKey: string,
  tagCode: string
): Promise<void> {
  const query =
    `?subjectType=${encodeURIComponent(subjectType)}` +
    `&subjectKey=${encodeURIComponent(subjectKey)}` +
    `&tagCode=${encodeURIComponent(tagCode)}`;
  await request<void>(`/risk/tags/link${query}`, { method: 'DELETE' });
}

const toNumber = (value: number | null | undefined): number | null =>
  value === null || value === undefined ? null : Number(value);

const toInterestItem = (raw: RawInterestItem) => ({
  transactionId: raw.transactionId,
  transDate: raw.transDate || null,
  amount: Number(raw.amount) || 0,
  direction: raw.direction || null,
  counterpartyName: raw.counterpartyName || null,
  summary: raw.summary || null
});

const toOverview = (raw: RawBalanceOverview | null) => {
  if (!raw) {
    return null;
  }
  return {
    balanceAvailable: Boolean(raw.balanceAvailable),
    rangeBasis: raw.rangeBasis || null,
    statStart: raw.statStart || null,
    statEnd: raw.statEnd || null,
    statDays: Number(raw.statDays) || 0,
    openingBalance: toNumber(raw.openingBalance),
    closingBalance: toNumber(raw.closingBalance),
    avgDailyBalance: toNumber(raw.avgDailyBalance),
    maxBalance: toNumber(raw.maxBalance),
    maxBalanceDate: raw.maxBalanceDate || null,
    maxBalanceSource: raw.maxBalanceSource || null,
    maxBalanceTxn: raw.maxBalanceTxn
      ? {
          transactionId: raw.maxBalanceTxn.transactionId,
          transDate: raw.maxBalanceTxn.transDate || null,
          amount: Number(raw.maxBalanceTxn.amount) || 0,
          direction: raw.maxBalanceTxn.direction || null,
          counterpartyName: raw.maxBalanceTxn.counterpartyName || null,
          summary: raw.maxBalanceTxn.summary || null,
          remark: raw.maxBalanceTxn.remark || null
        }
      : null,
    note: raw.note || null,
    interestCount: Number(raw.interestCount) || 0,
    interestTotal: Number(raw.interestTotal) || 0,
    interests: (raw.interests || []).map(toInterestItem),
    interestExpenseCount: Number(raw.interestExpenseCount) || 0,
    interestExpenseTotal: Number(raw.interestExpenseTotal) || 0,
    interestExpenses: (raw.interestExpenses || []).map(toInterestItem)
  };
};

/** 流水单分析：可选户名列表（含账户数、流水单数） */
export async function getAccountHolders(): Promise<AccountHolderOption[]> {
  if (!isWeapp) {
    return callFunction<AccountHolderOption[]>('getAccountHolders');
  }
  const raw = await request<RawHolderOption[]>('/bank-statements/account-holders');
  return (raw || []).map((item) => ({
    accountHolder: item.accountHolder,
    statementCount: Number(item.statementCount) || 0,
    accountCount: Number(item.accountCount) || 0
  }));
}

/** 流水单分析：按户名汇总所有账户总入账/总出款，以及逐月收支 */
export async function getHolderAnalysis(accountHolder: string): Promise<HolderAnalysis> {
  if (!isWeapp) {
    return callFunction<HolderAnalysis>('getHolderAnalysis', { accountHolder });
  }
  const raw = await request<RawHolderAnalysis>('/bank-statements/analysis', {
    data: { accountHolder }
  });
  return {
    accountHolder: raw.accountHolder,
    statementCount: Number(raw.statementCount) || 0,
    accountCount: Number(raw.accountCount) || 0,
    transactionCount: Number(raw.transactionCount) || 0,
    incomeCount: Number(raw.incomeCount) || 0,
    expenseCount: Number(raw.expenseCount) || 0,
    totalIncome: Number(raw.totalIncome) || 0,
    totalExpense: Number(raw.totalExpense) || 0,
    netAmount: Number(raw.netAmount) || 0,
    startDate: raw.startDate || null,
    endDate: raw.endDate || null,
    accounts: (raw.accounts || []).map((item) => ({
      id: item.id,
      bankName: item.bankName,
      bankCode: item.bankCode,
      accountNo: item.accountNo,
      startDate: item.startDate || null,
      endDate: item.endDate || null,
      transactionCount: Number(item.transactionCount) || 0,
      totalIncome: Number(item.totalIncome) || 0,
      totalExpense: Number(item.totalExpense) || 0,
      overview: toOverview(item.overview)
    })),
    monthly: (raw.monthly || []).map((item) => ({
      month: item.month,
      income: Number(item.income) || 0,
      expense: Number(item.expense) || 0,
      net: Number(item.net) || 0,
      count: Number(item.count) || 0
    }))
  };
}

/** 风控指标（与 Web 同源）：按户名返回 R/B/D/A/L/C/Q/X 维度指标 */
export async function getRiskMetrics(accountHolder: string): Promise<RiskMetricsResponse | null> {
  if (!isWeapp) {
    return callFunction<RiskMetricsResponse | null>('getRiskMetrics', { accountHolder });
  }
  return request<RiskMetricsResponse>('/bank-statements/metrics', {
    data: { accountHolder }
  });
}

/**
 * 征信报告列表（与 Web 端同源接口）：按报告时间倒序分页。
 * 权限：risk:counterparty:view；证件号在无维护权限时由后端掩码返回。
 */
export async function getCreditReports(params: {
  name?: string;
  page?: number;
  size?: number;
} = {}): Promise<{ list: CreditReportRow[]; total: number }> {
  if (!isWeapp) {
    return { list: [], total: 0 };
  }
  const raw = await request<{ content?: CreditReportRow[]; totalElements?: number }>(
    '/credit-reports',
    {
      data: {
        name: params.name || undefined,
        page: params.page || 1,
        size: params.size || 20
      }
    }
  );
  return {
    list: raw?.content || [],
    total: Number(raw?.totalElements) || 0
  };
}

/** 征信报告详情：概要 + 账户/查询明细（类型、机构、金额、余额、状态等） */
export async function getCreditReportDetail(id: number): Promise<CreditReportDetail> {
  if (!isWeapp) {
    throw new Error('请在微信中查看征信报告');
  }
  return request<CreditReportDetail>(`/credit-reports/${id}`);
}

/** 从下载响应的临时文件中解析后端返回的 JSON message，失败时返回空串 */
async function readDownloadErrorMessage(tempFilePath: string): Promise<string> {
  try {
    const data = await new Promise<string | ArrayBuffer>((resolve, reject) => {
      Taro.getFileSystemManager().readFile({
        filePath: tempFilePath,
        encoding: 'utf8',
        success: (res) => resolve(res.data),
        fail: reject
      });
    });
    return parseErrorMessage(typeof data === 'string' ? data : '');
  } catch {
    return '';
  }
}

/** H5 端从响应文本中解析后端返回的 JSON message，失败时返回空串 */
async function readErrorMessageText(read: () => Promise<string>): Promise<string> {
  try {
    return parseErrorMessage(await read());
  } catch {
    return '';
  }
}

function parseErrorMessage(text: string): string {
  if (!text) return '';
  try {
    const json = JSON.parse(text);
    if (json && typeof json.message === 'string' && json.message.trim()) {
      return json.message;
    }
  } catch {
    // 非 JSON 响应体，忽略
  }
  return '';
}

/**
 * 导出风险指标 PDF（与 Web 同源后端接口）。
 *
 * <p>小程序端下载到本地临时文件后由调用方 openDocument 打开；H5 端直接触发浏览器下载。
 * 返回值在小程序端为临时文件路径，H5 端为空字符串。
 */
export async function exportRiskMetricsPdf(accountHolder: string): Promise<string> {
  const token = getToken();
  const url = `${resolveApiBase()}/bank-statements/metrics/report.pdf`
    + `?accountHolder=${encodeURIComponent(accountHolder)}`;
  const header = token ? { Authorization: `Bearer ${token}` } : {};
  if (process.env.TARO_ENV === 'h5') {
    const response = await fetch(url, { headers: header });
    if (!response.ok) {
      const msg = await readErrorMessageText(async () => {
        try { return await response.clone().text(); } catch { return ''; }
      });
      throw new Error(msg || (response.status === 403 ? '没有 PDF 导出权限' : `导出失败（${response.status}）`));
    }
    const blob = await response.blob();
    const objectUrl = window.URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = objectUrl;
    link.download = `${accountHolder}.pdf`;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    window.URL.revokeObjectURL(objectUrl);
    return '';
  }
  const result = await Taro.downloadFile({ url, header });
  if (result.statusCode !== 200) {
    // 非 200 时响应体是 JSON（含 message），读出来给用户一个可读提示，而不是只显示状态码
    const msg = await readDownloadErrorMessage(result.tempFilePath);
    throw new Error(msg || (result.statusCode === 403 ? '没有 PDF 导出权限' : `导出失败（${result.statusCode}）`));
  }
  // 以户主名保存到用户目录，预览/转发时文件名为户主名
  try {
    const target = `${Taro.env.USER_DATA_PATH}/${accountHolder.replace(/[\\/:*?"<>|]/g, '_')}.pdf`;
    await new Promise<void>((resolve, reject) => {
      Taro.getFileSystemManager().copyFile({
        srcPath: result.tempFilePath,
        destPath: target,
        success: () => resolve(),
        fail: (err) => reject(err)
      });
    });
    return target;
  } catch {
    return result.tempFilePath;
  }
}

/** 往来对手分析：按对方户名归并，仅返回同时存在转入与转出的对手（服务端分页） */export async function getCounterpartyAnalysis(
  accountHolder?: string,
  page?: number,
  size?: number
): Promise<CounterpartyAnalysis> {
  if (!isWeapp) {
    return callFunction<CounterpartyAnalysis>('getCounterpartyAnalysis', { accountHolder });
  }
  const raw = await request<RawCounterpartyAnalysis>('/bank-statements/counterparties', {
    data: { accountHolder, page, size }
  });
  return {
    counterpartyCount: Number(raw.counterpartyCount) || 0,
    dualCount: Number(raw.dualCount) || 0,
    transactionCount: Number(raw.transactionCount) || 0,
    excludedBlankCount: Number(raw.excludedBlankCount) || 0,
    totalIncome: Number(raw.totalIncome) || 0,
    totalExpense: Number(raw.totalExpense) || 0,
    selfTransferCount: Number(raw.selfTransferCount) || 0,
    selfTransferAmount: Number(raw.selfTransferAmount) || 0,
    holders: raw.holders || [],
    accounts: (raw.accounts || []).map((item) => ({
      accountNo: item.accountNo,
      bankName: item.bankName,
      accountHolder: item.accountHolder
    })),
    items: (raw.items || []).map((item) => ({
      name: item.name,
      displayName: item.displayName,
      incomeCount: Number(item.incomeCount) || 0,
      incomeTotal: Number(item.incomeTotal) || 0,
      expenseCount: Number(item.expenseCount) || 0,
      expenseTotal: Number(item.expenseTotal) || 0,
      netAmount: Number(item.netAmount) || 0,
      totalFlow: Number(item.totalFlow) || 0,
      lastDate: item.lastDate || null,
      accountCount: Number(item.accountCount) || 0,
      holderCount: Number(item.holderCount) || 0,
      transactionCount: Number(item.transactionCount) || 0,
      selfTransferCount: Number(item.selfTransferCount) || 0,
      selfTransferAmount: Number(item.selfTransferAmount) || 0
    })),
    total: Number(raw.total) || (raw.items || []).length
  };
}

const toKeywordStats = (rows?: RawKeywordStat[]) =>
  (rows || []).map((stat) => ({
    keyword: stat.keyword,
    count: Number(stat.count) || 0,
    amount: Number(stat.amount) || 0
  }));

/** 关键词命中分析：按当前可见范围统计，可按户名收窄，口径与 Web 端一致 */
export async function getKeywordAnalysis(
  accountHolder?: string,
  page?: number,
  size?: number
): Promise<KeywordAnalysisResult> {
  if (!isWeapp) {
    return { scopeHolder: accountHolder || '', totalScanned: 0, groups: [] };
  }
  const raw = await request<RawKeywordAnalysis>('/keyword-groups/analysis', {
    data: { accountHolder: accountHolder || undefined, page, size }
  });
  return {
    scopeHolder: raw.scopeHolder || '',
    totalScanned: Number(raw.totalScanned) || 0,
    groups: (raw.groups || []).map((group) => ({
      groupId: group.groupId,
      name: group.name,
      keywords: group.keywords,
      fields: group.fields,
      keywordList: group.keywordList || [],
      direction: group.direction,
      hitCount: Number(group.hitCount) || 0,
      hitRate: Number(group.hitRate) || 0,
      hitAmount: Number(group.hitAmount) || 0,
      keywordStats: toKeywordStats(group.keywordStats),
      details: (group.details || []).map((row) => ({
        id: row.id,
        statementId: row.statementId,
        transDate: row.transDate,
        direction: row.direction,
        amount: Number(row.amount) || 0,
        counterpartyName: row.counterpartyName || '',
        summary: row.summary || '',
        remark: row.remark || '',
        bankName: row.bankName || '',
        accountNo: row.accountNo || '',
        accountHolder: row.accountHolder || '',
        matchedKeywords: row.matchedKeywords || []
      })),
      months: (group.months || []).map((month) => ({
        month: month.month,
        incomeAmount: Number(month.incomeAmount) || 0,
        incomeCount: Number(month.incomeCount) || 0,
        keywordStats: toKeywordStats(month.keywordStats)
      })),
      detailsTruncated: Boolean(group.detailsTruncated),
      total: Number(group.total) || (group.details || []).length
    }))
  };
}

/** 风险警示：按户名范围比对资方库与黑名单，返回命中汇总（逐笔靠 groups[].rows） */
export async function getRiskAlertSummary(
  accountHolder?: string
): Promise<RiskAlertSummary | null> {
  if (!isWeapp) {
    return null;
  }
  const raw = await request<RawRiskAlertResult>('/bank-statements/risk-alerts', {
    method: 'POST',
    data: { scope: 'HOLDER', accountHolder: accountHolder || undefined }
  });
  if (!raw.summary) {
    return null;
  }
  return {
    totalCount: Number(raw.summary.totalCount) || 0,
    targetCount: Number(raw.summary.targetCount) || 0,
    totalAmount: Number(raw.summary.totalAmount) || 0,
    groups: (raw.summary.groups || []).map((group) => ({
      targetName: group.targetName,
      library: group.library,
      libraryLabel: group.libraryLabel,
      matchType: group.matchType,
      count: Number(group.count) || 0,
      totalAmount: Number(group.totalAmount) || 0,
      rowsTruncated: Boolean(group.rowsTruncated),
      rows: (group.rows || []).map((row) => ({
        transactionId: row.transactionId,
        statementId: row.statementId,
        transDate: row.transDate || null,
        direction: row.direction || null,
        amount: toNumber(row.amount),
        counterpartyName: row.counterpartyName || null,
        counterpartyAccount: row.counterpartyAccount || null,
        matchType: row.matchType,
        library: row.library,
        libraryLabel: row.libraryLabel,
        targetName: row.targetName,
        hint: row.hint || ''
      }))
    }))
  };
}

/** 单个对手的逐笔明细（可按户名收窄，服务端分页） */
export async function getCounterpartyDetail(
  name: string,
  accountHolder?: string,
  page?: number,
  size?: number
): Promise<CounterpartyDetail> {
  if (!isWeapp) {
    return {
      name,
      displayName: name,
      incomeCount: 0,
      incomeTotal: 0,
      expenseCount: 0,
      expenseTotal: 0,
      netAmount: 0,
      selfTransferCount: 0,
      selfTransferAmount: 0,
      items: []
    };
  }
  const raw = await request<RawCounterpartyDetail>('/bank-statements/counterparties/detail', {
    data: { name, accountHolder: accountHolder || undefined, page, size }
  });
  return {
    name: raw.name,
    displayName: raw.displayName || raw.name,
    incomeCount: Number(raw.incomeCount) || 0,
    incomeTotal: Number(raw.incomeTotal) || 0,
    expenseCount: Number(raw.expenseCount) || 0,
    expenseTotal: Number(raw.expenseTotal) || 0,
    netAmount: Number(raw.netAmount) || 0,
    selfTransferCount: Number(raw.selfTransferCount) || 0,
    selfTransferAmount: Number(raw.selfTransferAmount) || 0,
    items: (raw.items || []).map((item) => ({
      id: item.id,
      statementId: item.statementId,
      transDate: item.transDate,
      direction: item.direction,
      amount: Number(item.amount) || 0,
      summary: item.summary || '',
      bankName: item.bankName || '',
      accountNo: item.accountNo || '',
      accountHolder: item.accountHolder || '',
      selfTransfer: Boolean(item.selfTransfer)
    })),
    total: Number(raw.total) || (raw.items || []).length
  };
}

/** 取现记录：识别取现类支出，返回笔数、金额与逐笔明细 */
export async function getCashWithdrawals(
  accountHolder?: string,
  page?: number,
  size?: number
): Promise<CashWithdrawalAnalysis> {
  if (!isWeapp) {
    return {
      accountHolder: accountHolder || '',
      count: 0,
      totalAmount: 0,
      largestAmount: 0,
      startDate: null,
      endDate: null,
      excludedWalletCount: 0,
      keywords: [],
      items: []
    };
  }
  const raw = await request<RawCashWithdrawalAnalysis>('/bank-statements/cash-withdrawals', {
    data: { accountHolder: accountHolder || undefined, page, size }
  });
  return {
    accountHolder: raw.accountHolder || '',
    count: Number(raw.count) || 0,
    totalAmount: Number(raw.totalAmount) || 0,
    largestAmount: Number(raw.largestAmount) || 0,
    startDate: raw.startDate || null,
    endDate: raw.endDate || null,
    excludedWalletCount: Number(raw.excludedWalletCount) || 0,
    keywords: raw.keywords || [],
    items: (raw.items || []).map((item) => ({
      id: item.id,
      statementId: item.statementId,
      transDate: item.transDate || '',
      amount: Number(item.amount) || 0,
      summary: item.summary || '',
      matchedKeywords: item.matchedKeywords || [],
      bankName: item.bankName || '',
      accountNo: item.accountNo || '',
      accountHolder: item.accountHolder || ''
    })),
    total: Number(raw.total) || Number(raw.count) || 0
  };
}

/** 交易对手高频支出：按对方户名聚合支出，阈值默认 笔数>3 且 金额>1000，可调（服务端分页） */
export async function getFrequentExpenses(params: {
  accountHolder?: string;
  minCount?: number;
  minAmount?: number;
  page?: number;
  size?: number;
}): Promise<FrequentExpenseAnalysis> {
  const { accountHolder, minCount, minAmount, page, size } = params;
  if (!isWeapp) {
    return {
      accountHolder: accountHolder || '',
      minCount: minCount ?? 3,
      minAmount: minAmount ?? 1000,
      counterpartyCount: 0,
      scannedCounterpartyCount: 0,
      scannedExpenseCount: 0,
      excludedBlankCount: 0,
      excludedSelfTransferCount: 0,
      excludedSelfTransferAmount: 0,
      matchedExpenseTotal: 0,
      items: []
    };
  }
  const raw = await request<RawFrequentExpenseAnalysis>('/bank-statements/frequent-expenses', {
    data: {
      accountHolder: accountHolder || undefined,
      minCount,
      minAmount,
      page,
      size
    }
  });
  return {
    accountHolder: raw.accountHolder || '',
    minCount: Number(raw.minCount) || 0,
    minAmount: Number(raw.minAmount) || 0,
    counterpartyCount: Number(raw.counterpartyCount) || 0,
    scannedCounterpartyCount: Number(raw.scannedCounterpartyCount) || 0,
    scannedExpenseCount: Number(raw.scannedExpenseCount) || 0,
    excludedBlankCount: Number(raw.excludedBlankCount) || 0,
    excludedSelfTransferCount: Number(raw.excludedSelfTransferCount) || 0,
    excludedSelfTransferAmount: Number(raw.excludedSelfTransferAmount) || 0,
    matchedExpenseTotal: Number(raw.matchedExpenseTotal) || 0,
    items: (raw.items || []).map((item) => ({
      name: item.name,
      displayName: item.displayName,
      expenseCount: Number(item.expenseCount) || 0,
      expenseTotal: Number(item.expenseTotal) || 0,
      avgAmount: Number(item.avgAmount) || 0,
      lastDate: item.lastDate || null,
      accountCount: Number(item.accountCount) || 0,
      holderCount: Number(item.holderCount) || 0
    })),
    total: Number(raw.total) || (raw.items || []).length
  };
}

/** 云通道二进制直传的大小上限（仅小文件尝试，失败立即切分片 JSON） */
const MAX_CLOUD_UPLOAD_BYTES = 20 * 1024 * 1024;
/** 分片原始字节数：64KB base64 后约 87KB，低于 callContainer JSON 100KiB 文本上限 */
const CHUNK_RAW_BYTES = 64 * 1024;
/** 只有不超过该大小的文件才先试一次二进制直传（体验版 SDK 可能在发请求前拒绝 ArrayBuffer） */
const SINGLE_BINARY_MAX_BYTES = 512 * 1024;
/** 异步导入最长轮询时长 */
const IMPORT_POLL_TIMEOUT_MS = 10 * 60 * 1000;
/** 轮询间隔退避上限：1s → 2s → 3s … 最多 8s，减少无谓请求 */
const IMPORT_POLL_MAX_INTERVAL_MS = 8000;
/** 分片上传整体超时（单片另有 20 秒 callContainer 超时兜底） */
const UPLOAD_TOTAL_TIMEOUT_MS = 10 * 60 * 1000;

/** 上传阶段，用于界面进度与 Console 定位 */
export type UploadStage = 'prepare' | 'init' | 'chunk' | 'complete' | 'poll';

export interface UploadProgress {
  stage: UploadStage;
  /** 直接展示给用户的一句话，例如「正在上传第 3/21 片」 */
  text: string;
  index?: number;
  total?: number;
  attempt?: number;
  /** 轮询已等待秒数（poll 阶段） */
  elapsedSeconds?: number;
}

export type UploadProgressHandler = (progress: UploadProgress) => void;

/** 从错误上取 HTTP 状态码（request 统一附加），用于区分 404 任务丢失等情况 */
const statusOf = (err: unknown): number | undefined =>
  (err as { statusCode?: number })?.statusCode;

const delay = (ms: number): Promise<void> =>
  new Promise((resolve) => {
    setTimeout(resolve, ms);
  });

/** 读取本地文件为 ArrayBuffer（callContainer 二进制上传用） */
const readFileBuffer = (filePath: string): Promise<ArrayBuffer> =>
  new Promise((resolve, reject) => {
    Taro.getFileSystemManager().readFile({
      filePath,
      success: (res) => resolve(res.data as ArrayBuffer),
      fail: (err) => reject(new Error(err?.errMsg || '读取文件失败'))
    });
  });

/**
 * 上传流水文件（PDF / 图片 / Excel）并解析入库。
 *
 * <p>上传链路（按顺序尝试，任一成功即返回）：
 * <ol>
 *   <li><b>云通道二进制</b>：callContainer 的 ArrayBuffer 请求（上限 20MiB；JSON 文本仅 100KiB，
 *       不能走 base64）。单次调用超时上限 15 秒，所以后端收文件后立即返回 taskId，再轮询结果；</li>
 *   <li><b>云存储中转</b>：先把文件上传到微信云存储，把临时 https 直链交给后端下载并解析，
 *       绕开真机对二进制请求体/15 秒超时的限制（体验版可用）；</li>
 *   <li><b>直连兜底</b>：Taro.uploadFile multipart，仅公网 HTTPS 域名可用（体验版不可用）。</li>
 * </ol>
 *
 * <p>失败提示会带上阶段与各链路原因，便于区分是读取、上传还是解析失败。
 */
export async function uploadStatementPdf(
  filePath: string,
  fileName: string,
  bankCode?: string,
  password?: string,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  const token = getToken();
  const reasons: string[] = [];
  onProgress?.({ stage: 'prepare', text: '正在读取文件' });
  if (USE_ANY_SERVICE && canUseAnyService()) {
    try {
      return await uploadViaCloud(filePath, fileName, bankCode, password, token, onProgress);
    } catch (err) {
      if (isFinalUploadError(err)) throw err;
      reasons.push(`云通道上传：${errorText(err)}`);
      console.warn(`[Upload] 云通道上传失败：${errorText(err)}；尝试云存储中转`);
    }
    try {
      return await uploadViaCloudStorage(filePath, fileName, bankCode, password, onProgress);
    } catch (err) {
      if (isFinalUploadError(err)) throw err;
      reasons.push(`云存储中转：${errorText(err)}`);
      console.warn(`[Upload] 云存储中转失败：${errorText(err)}；尝试直连上传`);
    }
  }
  try {
    return await uploadDirect(filePath, fileName, bankCode, password, token);
  } catch (err) {
    if (isFinalUploadError(err)) throw err;
    reasons.push(`直连上传：${errorText(err)}`);
    throw new Error(
      `上传失败（${reasons.join('；')}）。体验版只能依赖云通道，请把此提示发给管理员，`
        + '并检查服务端 /bank-statements/import-binary、/import-url 的访问日志。'
    );
  }
}

/** 业务失败（服务端已明确响应），不再换链路重试，避免重复导入 */
interface UploadError extends Error {
  uploadFinal?: boolean;
}

const finalError = (message: string): UploadError => {
  const error = new Error(message) as UploadError;
  error.uploadFinal = true;
  return error;
};

const isFinalUploadError = (err: unknown): boolean => Boolean((err as UploadError)?.uploadFinal);

/**
 * 是否属于「需要 PDF 打开密码」的提示。
 *
 * <p>除后端稳定错误码外还做关键字兜底：旧后端（无 code）、同步 4xx 文案、
 * 不同措辞（加密 / 打开密码 / 密码错误 / password）都必须命中，避免落到普通失败弹窗。
 */
export const isPasswordRequiredMessage = (message?: string | null): boolean =>
  /加密|打开密码|密码错误|密码不正确|请输入密码|需要密码|password/i.test(message || '');

/**
 * 需要 PDF 打开密码（异步任务返回 FAILED + PASSWORD_REQUIRED / PASSWORD_INVALID）。
 *
 * <p>标记为 final：不再切换到云存储/直连链路重复上传，由上层弹密码层后带密码重传。
 */
export class PdfPasswordError extends Error {
  /** true 表示密码不对，可原地重新输入 */
  readonly invalid: boolean;
  readonly uploadFinal = true;

  constructor(message: string, invalid: boolean) {
    super(message);
    this.name = 'PdfPasswordError';
    this.invalid = invalid;
  }
}

const errorText = (err: unknown): string =>
  err instanceof Error && err.message ? err.message : describeChannelError(err);

/** 云通道：小文件先试二进制直传，不支持时立即切分片 JSON */
async function uploadViaCloud(
  filePath: string,
  fileName: string,
  bankCode: string | undefined,
  password: string | undefined,
  token: string,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  let buffer: ArrayBuffer;
  try {
    buffer = await readFileBuffer(filePath);
  } catch (err) {
    throw finalError(`[读取文件] ${errorText(err)}`);
  }
  if (buffer.byteLength > MAX_CLOUD_UPLOAD_BYTES) {
    throw finalError('[云通道上传] 文件超过 20MB，请压缩后再试');
  }
  // 小文件优先尝试一次二进制直传；大文件直接走分片，避免白白等待 SDK 拒绝
  if (buffer.byteLength <= SINGLE_BINARY_MAX_BYTES) {
    try {
      return await uploadViaBinary(fileName, bankCode, password, token, buffer, onProgress);
    } catch (err) {
      if (isFinalUploadError(err)) throw err;
      console.warn(`[Upload] 二进制直传不可用：${errorText(err)}；切换分片 JSON 上传`);
    }
  }
  return uploadViaChunkedJson(fileName, bankCode, password, token, buffer, onProgress);
}

/** 二进制直传（callContainer 的 ArrayBuffer 请求），仅小文件快速路径 */
async function uploadViaBinary(
  fileName: string,
  bankCode: string | undefined,
  password: string | undefined,
  token: string,
  buffer: ArrayBuffer,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  console.info(`[Upload] 阶段=二进制直传 size=${buffer.byteLength} name=${fileName}`);
  onProgress?.({ stage: 'init', text: '正在上传文件' });
  const params = [`fileName=${encodeURIComponent(fileName)}`];
  if (bankCode) {
    params.push(`bankCode=${encodeURIComponent(bankCode)}`);
  }
  if (password) {
    params.push(`password=${encodeURIComponent(password)}`);
  }
  const res = await callContainerBinary(
    `/bank-statements/import-binary?${params.join('&')}`,
    buffer,
    token
  );
  if (res.statusCode === 401) {
    clearToken();
    redirectToLogin();
    throw finalError('[云通道上传] 登录已过期，请重新登录');
  }
  if (res.statusCode >= 400) {
    throw finalError(`[云通道上传] ${res.data?.message || `服务端返回 ${res.statusCode}`}`);
  }
  const taskId = res.data?.taskId as string | undefined;
  if (!taskId) {
    throw new Error('服务端未返回任务编号');
  }
  console.info(`[Upload] 二进制直传完成 taskId=${taskId}`);
  return pollImportTask(taskId, onProgress);
}

/**
 * 分片 JSON 上传（体验版主通道）。
 *
 * <p>体验版里 callContainer 对 ArrayBuffer 请求体会在发请求前被 SDK 拒绝（错误对象为空），
 * 但 JSON 文本请求体（≤100KiB）稳定可用。因此把文件切成 64KB 原始字节的片，
 * base64 后放进 JSON body 逐片上传；每片独立 15 秒超时，大文件也不会整体超时。
 */
async function uploadViaChunkedJson(
  fileName: string,
  bankCode: string | undefined,
  password: string | undefined,
  token: string,
  buffer: ArrayBuffer,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  const totalChunks = Math.ceil(buffer.byteLength / CHUNK_RAW_BYTES);
  const deadline = Date.now() + UPLOAD_TOTAL_TIMEOUT_MS;
  console.info(`[Upload] 阶段=分片上传 size=${buffer.byteLength} chunks=${totalChunks}`);
  onProgress?.({ stage: 'init', text: '正在创建上传任务' });
  console.info(`[Upload] init 请求 chunks=${totalChunks}`);
  const created = await request<{ uploadId?: string }>('/bank-statements/import-chunk/init', {
    method: 'POST',
    data: {
      fileName,
      totalChunks,
      totalSize: buffer.byteLength,
      bankCode: bankCode || undefined,
      password: password || undefined
    }
  });
  const uploadId = created?.uploadId;
  if (!uploadId) {
    throw new Error('服务端未返回 uploadId');
  }
  console.info(`[Upload] init 响应 uploadId=${uploadId} chunks=${totalChunks}`);
  for (let index = 0; index < totalChunks; index++) {
    if (Date.now() > deadline) {
      throw finalError(
        `[上传超时] 分片上传超过 ${UPLOAD_TOTAL_TIMEOUT_MS / 60000} 分钟（已传 ${index}/${totalChunks} 片），请检查网络后重新上传`
      );
    }
    const start = index * CHUNK_RAW_BYTES;
    const end = Math.min(start + CHUNK_RAW_BYTES, buffer.byteLength);
    const data = toBase64(new Uint8Array(buffer, start, end - start));
    onProgress?.({
      stage: 'chunk',
      index: index + 1,
      total: totalChunks,
      text: `正在上传第 ${index + 1}/${totalChunks} 片`
    });
    let lastError: unknown = null;
    // 每片最多重试 1 次：同一片重复上传服务端会覆盖，不会产生重复数据
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const res = await callContainer(
          `/bank-statements/import-chunk/${uploadId}/${index}`,
          'POST',
          { data },
          token
        );
        console.info(
          `[Upload] 第 ${index + 1}/${totalChunks} 片 → HTTP ${res.statusCode}（base64 ${data.length}B）`
        );
        if (res.statusCode === 401) {
          clearToken();
          redirectToLogin();
          throw finalError('[分片上传] 登录已过期，请重新登录');
        }
        if (res.statusCode >= 400) {
          throw finalError(
            `[分片上传] 第 ${index + 1}/${totalChunks} 片被拒绝：${
              res.data?.message || res.statusCode
            }`
          );
        }
        lastError = null;
        break;
      } catch (err) {
        if (isFinalUploadError(err)) throw err;
        lastError = err;
        console.warn(
          `[Upload] 第 ${index + 1}/${totalChunks} 片失败（第 ${attempt + 1} 次）：${errorText(err)}`
        );
      }
    }
    if (lastError) {
      throw new Error(
        `第 ${index + 1}/${totalChunks} 片上传中断：${errorText(lastError)}`
      );
    }
  }
  onProgress?.({ stage: 'complete', text: '文件已上传，正在合并' });
  console.info(`[Upload] complete 请求 uploadId=${uploadId}`);
  const completed = await request<{ taskId?: string }>(
    `/bank-statements/import-chunk/${uploadId}/complete`,
    { method: 'POST' }
  );
  if (!completed?.taskId) {
    throw new Error('服务端未返回任务编号');
  }
  console.info(`[Upload] complete 响应 taskId=${completed.taskId}，开始轮询`);
  return pollImportTask(completed.taskId, onProgress);
}

/** 纯 JS base64 编码（避免依赖 wx.arrayBufferToBase64 的平台差异） */
const BASE64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

const toBase64 = (bytes: Uint8Array): string => {
  let out = '';
  for (let i = 0; i < bytes.length; i += 3) {
    const b0 = bytes[i];
    const b1 = i + 1 < bytes.length ? bytes[i + 1] : 0;
    const b2 = i + 2 < bytes.length ? bytes[i + 2] : 0;
    out += BASE64_CHARS[b0 >> 2];
    out += BASE64_CHARS[((b0 & 3) << 4) | (b1 >> 4)];
    out += i + 1 < bytes.length ? BASE64_CHARS[((b1 & 15) << 2) | (b2 >> 6)] : '=';
    out += i + 2 < bytes.length ? BASE64_CHARS[b2 & 63] : '=';
  }
  return out;
};

/**
 * 云存储中转：uploadFile 到微信云存储 → 取临时直链 → 后端下载解析。
 *
 * 用于真机/体验版上二进制上传受限或超时的兜底；文件仍在云内流转，体验版可用。
 */
async function uploadViaCloudStorage(
  filePath: string,
  fileName: string,
  bankCode: string | undefined,
  password: string | undefined,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  const dot = fileName.lastIndexOf('.');
  const ext = dot >= 0 ? fileName.slice(dot) : '';
  const cloudPath = `statement-temp/${Date.now()}-${Math.random().toString(36).slice(2, 8)}${ext}`;
  console.info(`[Upload] 阶段=云存储中继 cloudPath=${cloudPath}`);
  onProgress?.({ stage: 'init', text: '正在上传到云存储' });
  const cloud = (Taro as any).cloud;
  const uploaded = await cloud.uploadFile({ cloudPath, filePath });
  if (!uploaded?.fileID) {
    throw new Error('云存储未返回 fileID');
  }
  const urlResult = await cloud.getTempFileURL({ fileList: [uploaded.fileID] });
  const tempUrl = urlResult?.fileList?.[0]?.tempFileURL as string | undefined;
  if (!tempUrl) {
    throw new Error('云存储未返回临时下载地址');
  }
  const created = await request<{ taskId?: string }>('/bank-statements/import-url', {
    method: 'POST',
    data: {
      url: tempUrl,
      fileName,
      bankCode: bankCode || undefined,
      password: password || undefined
    }
  });
  if (!created?.taskId) {
    throw new Error('服务端未返回任务编号');
  }
  console.info(`[Upload] 云存储中继完成 taskId=${created.taskId}，开始轮询`);
  return pollImportTask(created.taskId, onProgress);
}

/**
 * 轮询异步导入任务，直到 DONE / FAILED / 超时。
 *
 * <p>兜底规则：
 * <ul>
 *   <li>每次请求受 callContainer 20 秒超时保护，不会永久 pending；</li>
 *   <li>404 视为任务已丢失（实例重启或内存任务被清理），立即失败并提示重新上传；</li>
 *   <li>连续 3 次请求失败才判定失败，避免一次网络抖动就中断；</li>
 *   <li>总时长超过 10 分钟后按「解析超时」失败。</li>
 * </ul>
 */
async function pollImportTask(
  taskId: string,
  onProgress?: UploadProgressHandler
): Promise<StatementImportResult> {
  const startedAt = Date.now();
  const deadline = startedAt + IMPORT_POLL_TIMEOUT_MS;
  let failures = 0;
  let attempt = 0;
  while (Date.now() < deadline) {
    attempt += 1;
    const elapsedSeconds = Math.floor((Date.now() - startedAt) / 1000);
    onProgress?.({
      stage: 'poll',
      attempt,
      elapsedSeconds,
      text: `解析中，已等待 ${elapsedSeconds} 秒`
    });
    if (attempt === 1 || attempt % 5 === 0) {
      console.info(`[Upload] 轮询第 ${attempt} 次 taskId=${taskId}`);
    }
    try {
      const view = await request<{
        status: string;
        code?: string;
        result?: StatementImportResult;
        message?: string;
      }>(`/bank-statements/import-tasks/${taskId}`);
      failures = 0;
      if (view.status === 'DONE' && view.result) {
        console.info(`[Upload] 解析完成 taskId=${taskId} 第 ${attempt} 次轮询`);
        return view.result;
      }
      if (view.status === 'FAILED') {
        // 诊断日志：完整打印失败响应体，用于区分「后端旧包没有 code」与「前端分支没命中」
        console.warn(
          `[Upload] 轮询收到 FAILED taskId=${taskId} 原始响应=${JSON.stringify(view)}`
        );
        const message = view.message || '导入失败，请重试';
        // 加密 PDF：后端稳定错误码优先，关键字兜底（旧后端无 code 时也要弹密码层）
        if (
          view.code === 'PASSWORD_REQUIRED' ||
          view.code === 'PASSWORD_INVALID' ||
          isPasswordRequiredMessage(message)
        ) {
          throw new PdfPasswordError(
            message,
            view.code === 'PASSWORD_INVALID' || /错误|不正确/.test(message)
          );
        }
        throw finalError(`[轮询解析] ${message}`);
      }
    } catch (err) {
      if (isFinalUploadError(err)) throw err;
      if (statusOf(err) === 404) {
        // 内存任务不落库，实例重启/30 分钟清理后会 404，继续轮询毫无意义
        throw finalError(
          '[解析失败] 解析任务已丢失（服务可能重启或任务已清理），请重新上传'
        );
      }
      failures += 1;
      console.warn(
        `[Upload] 轮询失败（连续 ${failures} 次）：${errorText(err)}`
      );
      if (failures >= 3) {
        throw finalError(
          `[轮询解析] 连续 3 次查询失败：${errorText(err)}（任务 ${taskId} 可能仍在处理，请稍后刷新列表确认，或重新上传）`
        );
      }
    }
    // 退避：1s、2s、3s… 上限 8s；总时长仍受 10 分钟上限约束
    await delay(Math.min(1000 * attempt, IMPORT_POLL_MAX_INTERVAL_MS));
  }
  throw finalError(
    `[解析超时] 解析超过 ${IMPORT_POLL_TIMEOUT_MS / 60000} 分钟仍未完成，请稍后在账单列表确认结果，或重新上传`
  );
}

/** 直连兜底：multipart 上传（需公网 HTTPS 域名，体验版不可用） */
async function uploadDirect(
  filePath: string,
  fileName: string,
  bankCode: string | undefined,
  password: string | undefined,
  token: string
): Promise<StatementImportResult> {
  const formData: Record<string, string> = {};
  if (bankCode) formData.bankCode = bankCode;
  if (password) formData.password = password;
  console.info(`[API] 上传直连 base=${resolveApiBase()}`);
  const result = await Taro.uploadFile({
    url: `${resolveApiBase()}/bank-statements/import`,
    filePath,
    name: 'file',
    fileName,
    timeout: 600000,
    formData,
    header: token ? { Authorization: `Bearer ${token}` } : {}
  });
  if (result.statusCode === 401) {
    clearToken();
    redirectToLogin();
    throw new Error('登录已过期，请重新登录');
  }
  if (result.statusCode >= 400) {
    let message = `上传失败（${result.statusCode}）`;
    try {
      const body = JSON.parse(result.data) as { message?: string };
      if (body?.message) {
        message = body.message;
      }
    } catch (err) {
      // 错误体不是 JSON 时保留默认提示
    }
    throw new Error(message);
  }
  try {
    return JSON.parse(result.data) as StatementImportResult;
  } catch (err) {
    throw new Error('解析返回结果失败，请重试');
  }
}
