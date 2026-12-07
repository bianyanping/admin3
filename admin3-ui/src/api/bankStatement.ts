import request from '../utils/request';
import {BASE_URI} from './base';

/**
 * 银行流水相关接口
 */

// 流水单分页列表
export function listStatements(params: Record<string, any>) {
  return request({
    url: `${BASE_URI}/bank-statements`,
    method: 'get',
    params
  });
}

// 流水单详情
export function getStatement(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}`,
    method: 'get'
  });
}

// 明细分页
export function listTransactions(id: number, params: Record<string, any>) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/transactions`,
    method: 'get',
    params
  });
}

// 首页看板统计
export function getDashboard(params: Record<string, any>) {
  return request({
    url: `${BASE_URI}/bank-statements/dashboard`,
    method: 'get',
    params
  });
}

export interface RequestOptions {
  signal?: AbortSignal;
  silent?: boolean;
}

// 可选户名列表（含账户数、流水单数）
export function listAccountHolders(options: RequestOptions = {}) {
  return request({
    url: `${BASE_URI}/bank-statements/account-holders`,
    method: 'get',
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 按户名汇总：总入账/总出款 + 逐月收支
export function getHolderAnalysis(accountHolder: string, options: RequestOptions = {}) {
  return request({
    url: `${BASE_URI}/bank-statements/analysis`,
    method: 'get',
    params: {accountHolder},
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 往来对手分析：双向对手汇总（入账 + 出账），可按户名筛选，服务端分页
export function getCounterparties(
  accountHolder?: string,
  page?: number,
  size?: number,
  options: RequestOptions = {}
) {
  return request({
    url: `${BASE_URI}/bank-statements/counterparties`,
    method: 'get',
    params: {accountHolder: accountHolder || undefined, page, size},
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 单个对手的逐笔明细，支持客户 / 账户 / 时间范围筛选
export function getCounterpartyDetail(params: Record<string, any>, options: RequestOptions = {}) {
  return request({
    url: `${BASE_URI}/bank-statements/counterparties/detail`,
    method: 'get',
    params,
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 取现记录：识别摘要/用途/附言/备注中的取现类支出，返回笔数、金额与明细（服务端分页）
export function getCashWithdrawals(
  accountHolder?: string,
  page?: number,
  size?: number,
  options: RequestOptions = {}
) {
  return request({
    url: `${BASE_URI}/bank-statements/cash-withdrawals`,
    method: 'get',
    params: {accountHolder: accountHolder || undefined, page, size},
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 交易对手高频支出：按对方户名聚合支出，阈值笔数/金额可调（默认 3 / 1000），服务端分页
export function getFrequentExpenses(
  params: {
    accountHolder?: string;
    minCount?: number;
    minAmount?: number;
    page?: number;
    size?: number;
  },
  options: RequestOptions = {}
) {
  return request({
    url: `${BASE_URI}/bank-statements/frequent-expenses`,
    method: 'get',
    params,
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// ==================== 关键词分组 ====================

// 关键词分组列表
export function listKeywordGroups() {
  return request({
    url: `${BASE_URI}/keyword-groups`,
    method: 'get'
  });
}

// 新增关键词分组
export function createKeywordGroup(data: Record<string, any>) {
  return request({
    url: `${BASE_URI}/keyword-groups`,
    method: 'post',
    data
  });
}

// 修改关键词分组
export function updateKeywordGroup(id: number, data: Record<string, any>) {
  return request({
    url: `${BASE_URI}/keyword-groups/${id}`,
    method: 'put',
    data
  });
}

// 启用/停用关键词分组
export function setKeywordGroupEnabled(id: number, enabled: boolean) {
  return request({
    url: `${BASE_URI}/keyword-groups/${id}/enabled`,
    method: 'put',
    params: {enabled}
  });
}

// 删除关键词分组
export function deleteKeywordGroup(id: number) {
  return request({
    url: `${BASE_URI}/keyword-groups/${id}`,
    method: 'delete'
  });
}

// 关键词命中分析（可按户名筛选，命中明细分页返回）
export function getKeywordAnalysis(
  accountHolder?: string,
  page?: number,
  size?: number,
  options: RequestOptions = {}
) {
  return request({
    url: `${BASE_URI}/keyword-groups/analysis`,
    method: 'get',
    params: {accountHolder: accountHolder || undefined, page, size},
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

// 手动新增流水单
export function createStatement(data: Record<string, any>) {
  return request({
    url: `${BASE_URI}/bank-statements`,
    method: 'post',
    data
  });
}

// 修改流水单基本信息
export function updateStatement(id: number, data: Record<string, any>) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}`,
    method: 'put',
    data
  });
}

// 删除流水单（含其明细）
export function deleteStatement(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}`,
    method: 'delete'
  });
}

// 上传 PDF 并解析入库（OCR 可能耗时较长，不设超时）
// silent=true 时不弹全局错误提示，由调用方统一汇总（批量上传用）
export function importStatement(formData: FormData, options?: { silent?: boolean }) {
  return request({
    url: `${BASE_URI}/bank-statements/import`,
    method: 'post',
    headers: {'Content-Type': 'multipart/form-data'},
    data: formData,
    timeout: 600000,
    silent: options?.silent
  } as any);
}

/* ==========================================================================
 * 分片上传 + 异步解析（与大程序端一致）：
 * ≤2MB 仍走上面的 multipart 同步接口；>2MB 走 import-chunk/*，
 * 合并后提交后台解析任务，再轮询 import-tasks/{taskId} 取结果。
 * ========================================================================== */

/** 小文件同步上传阈值：超过后改走分片 + 异步任务 */
export const DIRECT_UPLOAD_MAX_BYTES = 2 * 1024 * 1024;
/** 分片原始字节数：1MB，base64 后单请求约 1.4MB（小程序使用同一值） */
export const STATEMENT_CHUNK_BYTES = 1024 * 1024;
/** 单个文件分片上传整体超时 */
const CHUNK_UPLOAD_TIMEOUT_MS = 10 * 60 * 1000;
/** 异步解析任务最长轮询时长 */
const IMPORT_POLL_TIMEOUT_MS = 10 * 60 * 1000;
/** 单文件大小上限，与后端 multipart / 分片服务保持一致 */
const MAX_UPLOAD_BYTES = 50 * 1024 * 1024;

export interface StatementImportTaskView {
  taskId: string;
  status: 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED' | string;
  code?: string;
  result?: any;
  message?: string;
}

interface StatementImportFailure extends Error {
  /** 业务最终失败：直接上抛，不再重试 */
  importFinal?: boolean;
  /** 保持与 axios 错误一致的形状，调用方可沿用 e.response.data.message 取文案 */
  response?: { data?: { message?: string; code?: string } };
}

const importFailure = (message: string, code?: string): StatementImportFailure => {
  const error = new Error(message) as StatementImportFailure;
  error.importFinal = true;
  error.response = { data: { message, code } };
  return error;
};

const delay = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));

/** 读取本地 File 为 ArrayBuffer（分片上传用） */
const readFileAsArrayBuffer = (file: File): Promise<ArrayBuffer> =>
  new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as ArrayBuffer);
    reader.onerror = () => reject(reader.error || new Error('读取文件失败'));
    reader.readAsArrayBuffer(file);
  });

/** Uint8Array 转 base64；按 32KB 分批拼接，避免参数过多导致栈溢出 */
const bytesToBase64 = (bytes: Uint8Array): string => {
  let binary = '';
  const step = 0x8000;
  for (let i = 0; i < bytes.length; i += step) {
    binary += String.fromCharCode(...bytes.subarray(i, i + step));
  }
  return btoa(binary);
};

// 分片上传初始化：登记文件名、分片数、总大小与解析参数
function initStatementChunk(payload: {
  fileName: string;
  totalChunks: number;
  totalSize: number;
  bankCode?: string;
  password?: string;
}) {
  return request({
    url: `${BASE_URI}/bank-statements/import-chunk/init`,
    method: 'post',
    data: payload,
    timeout: 60000,
    silent: true
  } as any);
}

// 上传第 index 片（0 开始），同一片重复上传会覆盖
function putStatementChunk(uploadId: string, index: number, data: string) {
  return request({
    url: `${BASE_URI}/bank-statements/import-chunk/${uploadId}/${index}`,
    method: 'post',
    data: {data},
    timeout: 120000,
    silent: true
  } as any);
}

// 合并分片并提交异步解析任务，返回 taskId
function completeStatementChunk(uploadId: string) {
  return request({
    url: `${BASE_URI}/bank-statements/import-chunk/${uploadId}/complete`,
    method: 'post',
    timeout: 120000,
    silent: true
  } as any);
}

// 查询异步解析任务状态
function getStatementImportTask(taskId: string) {
  return request({
    url: `${BASE_URI}/bank-statements/import-tasks/${taskId}`,
    method: 'get',
    timeout: 30000,
    silent: true
  } as any);
}

/**
 * 轮询异步解析任务：DONE 返回结果，FAILED 抛业务错误，404 视为任务丢失。
 * 连续 3 次请求失败才判定失败，避免一次网络抖动就中断。
 */
async function pollStatementImportTask(taskId: string): Promise<any> {
  const deadline = Date.now() + IMPORT_POLL_TIMEOUT_MS;
  let failures = 0;
  let attempt = 0;
  while (Date.now() < deadline) {
    attempt += 1;
    try {
      const res: any = await getStatementImportTask(taskId);
      const view: StatementImportTaskView = res?.data;
      failures = 0;
      if (view?.status === 'DONE' && view.result) {
        return view.result;
      }
      if (view?.status === 'FAILED') {
        throw importFailure(view.message || '导入失败，请重试', view.code);
      }
    } catch (err: any) {
      if (err?.importFinal) {
        throw err;
      }
      if (err?.response?.status === 404) {
        throw importFailure('解析任务已丢失（服务可能重启或任务已清理），请重新上传');
      }
      failures += 1;
      if (failures >= 3) {
        throw importFailure(`连续 3 次查询解析任务失败：${err?.message || err}`);
      }
    }
    // 退避：1s、2s、3s… 最多 8s，整体仍受 10 分钟上限约束
    await delay(Math.min(1000 * attempt, 8000));
  }
  throw importFailure(
    `解析超过 ${IMPORT_POLL_TIMEOUT_MS / 60000} 分钟仍未完成，请稍后在账单列表确认结果，或重新上传`
  );
}

/**
 * 大文件分片上传 + 异步解析（与小程序一致的链路）。
 *
 * <p>返回值保持 `{data: ImportResult}` 的形状，调用方与同步上传共用同一套结果处理。
 * 失败时抛出带 `response.data.message` 的错误（任务失败 / 分片失败都适用），
 * 便于上层沿用「银行识别失败重选、加密 PDF 补密码」的重试逻辑。
 */
export async function importStatementByChunks(
  file: File,
  options: { bankCode?: string; password?: string } = {}
): Promise<{ data: any }> {
  let buffer: ArrayBuffer;
  try {
    buffer = await readFileAsArrayBuffer(file);
  } catch (err: any) {
    throw importFailure(`[读取文件] ${err?.message || err}`);
  }
  if (!buffer || buffer.byteLength === 0) {
    throw importFailure('[读取文件] 文件内容为空，请重新选择');
  }
  if (buffer.byteLength > MAX_UPLOAD_BYTES) {
    throw importFailure('[读取文件] 单个文件不能超过 50MB，请压缩或拆分后再上传');
  }
  const totalChunks = Math.max(1, Math.ceil(buffer.byteLength / STATEMENT_CHUNK_BYTES));
  const created: any = await initStatementChunk({
    fileName: file.name,
    totalChunks,
    totalSize: buffer.byteLength,
    bankCode: options.bankCode || undefined,
    password: options.password || undefined
  });
  const uploadId = created?.data?.uploadId;
  if (!uploadId) {
    throw importFailure('服务端未返回上传任务编号');
  }

  const deadline = Date.now() + CHUNK_UPLOAD_TIMEOUT_MS;
  for (let index = 0; index < totalChunks; index++) {
    if (Date.now() > deadline) {
      throw importFailure(
        `[上传超时] 分片上传超过 ${CHUNK_UPLOAD_TIMEOUT_MS / 60000} 分钟（已传 ${index}/${totalChunks} 片），请检查网络后重新上传`
      );
    }
    const start = index * STATEMENT_CHUNK_BYTES;
    const end = Math.min(start + STATEMENT_CHUNK_BYTES, buffer.byteLength);
    const data = bytesToBase64(new Uint8Array(buffer, start, end - start));
    let lastError: any = null;
    // 每片最多重试 1 次：服务端覆盖同一片，不会产生重复数据
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        await putStatementChunk(uploadId, index, data);
        lastError = null;
        break;
      } catch (err: any) {
        const status = err?.response?.status;
        // 4xx 是服务端明确拒绝（登录失效、参数问题），重试没有意义
        if (status && status >= 400 && status < 500) {
          throw err;
        }
        lastError = err;
      }
    }
    if (lastError) {
      throw lastError;
    }
  }

  const completed: any = await completeStatementChunk(uploadId);
  const taskId = completed?.data?.taskId;
  if (!taskId) {
    throw importFailure('服务端未返回解析任务编号');
  }
  const result = await pollStatementImportTask(taskId);
  return {data: result};
}


// 下载流水导入 Excel 模板（需要鉴权，用 blob）
export function downloadImportTemplate() {
  return request({
    url: `${BASE_URI}/bank-statements/import-template`,
    method: 'get',
    responseType: 'blob',
    timeout: 60000
  });
}

// 下载原始 PDF 文件（需要鉴权，用 blob）
export function downloadSourceFile(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/source-file`,
    method: 'get',
    responseType: 'blob',
    timeout: 120000
  });
}

// 导出交易明细 CSV
export function exportTransactions(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/transactions/export`,
    method: 'get',
    responseType: 'blob',
    timeout: 120000
  });
}

/**
 * 交易对手风险警示：批量比对资方库与黑名单。
 * scope=PAGE 只比对 items 当前页行；STATEMENT/HOLDER/ALL 额外返回整段汇总。
 */
export function getRiskAlerts(data: {
  scope?: 'PAGE' | 'STATEMENT' | 'HOLDER' | 'ALL';
  statementId?: number;
  accountHolder?: string;
  items?: Array<{
    key: string;
    name?: string;
    account?: string;
    date?: string;
    direction?: string;
    amount?: number;
  }>;
}, options: RequestOptions = {}) {
  return request({
    url: `${BASE_URI}/bank-statements/risk-alerts`,
    method: 'post',
    data,
    timeout: 60000,
    signal: options.signal,
    silent: options.silent
  } as any);
}

export interface RiskAlertMark {
  matchType: 'NAME_ACCOUNT' | 'NAME';
  library: 'FUNDER' | 'BLACKLIST_CP' | 'BLACKLIST_CUSTOMER';
  libraryLabel: string;
  targetName: string;
  nameMatched: boolean;
  accountMatched: boolean;
  hint: string;
}

export interface RiskAlertRow {
  transactionId: number | null;
  statementId: number | null;
  transDate: string | null;
  direction: string | null;
  amount: number | null;
  counterpartyName: string | null;
  counterpartyAccount: string | null;
  matchType: 'NAME_ACCOUNT' | 'NAME';
  library: RiskAlertMark['library'];
  libraryLabel: string;
  targetName: string;
  hint: string;
}

export interface RiskAlertGroup {
  targetName: string;
  library: RiskAlertMark['library'];
  libraryLabel: string;
  matchType: 'NAME_ACCOUNT' | 'NAME';
  count: number;
  totalAmount: number;
  rowsTruncated: boolean;
  rows: RiskAlertRow[];
}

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

export interface RiskAlertResult {
  marks: Record<string, RiskAlertMark>;
  summary: RiskAlertSummary | null;
}

/**
 * 把 blob 响应保存为本地文件
 */
export function saveBlob(response: any, defaultName: string) {
  const blob = response.data instanceof Blob ? response.data : new Blob([response.data]);
  // 优先取响应头里的文件名
  let fileName = defaultName;
  const disposition = response.headers?.['content-disposition'] || '';
  const match = /filename\*?=(?:UTF-8'')?["']?([^"';]+)/i.exec(disposition);
  if (match) {
    fileName = decodeURIComponent(match[1]);
  }
  const url = window.URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  window.URL.revokeObjectURL(url);
}

// ==================== 数据共享 ====================

// 可选的分享目标用户列表
export function listShareUsers() {
  return request({
    url: `${BASE_URI}/bank-statements/share-users`,
    method: 'get'
  });
}

// 某流水单当前已分享给哪些用户
export function listShares(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/shares`,
    method: 'get'
  });
}

// 把流水单分享给指定用户
export function shareStatement(id: number, userId: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/share`,
    method: 'post',
    data: {userId}
  });
}

// 取消分享
export function revokeShare(id: number, granteeUserId: number) {
  return request({
    url: `${BASE_URI}/bank-statements/${id}/share/${granteeUserId}`,
    method: 'delete'
  });
}

/* ==========================================================================
 * 风控指标（P0/P1）：指标快照、下钻、阈值、对手分类、关联方、报告、征信
 * ========================================================================== */

export interface RiskMetricItem {
  name: string;
  income?: number | null;
  expense?: number | null;
  count?: number | null;
  amount?: number | null;
  extra?: string | null;
}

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

export interface RiskMetricGroup {
  code: string;
  name: string;
  metrics: RiskMetricView[];
}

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

export interface RiskMetricQuery {
  accountHolder: string;
  startDate?: string;
  endDate?: string;
  productCode?: string;
}

// 风控指标快照（Web 与小程序同源）
export function getRiskMetrics(params: RiskMetricQuery) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics`,
    method: 'get',
    params
  });
}

// 指标下钻明细
export function getRiskMetricDetails(params: RiskMetricQuery & {
  type: 'INCOME' | 'EXPENSE' | 'LARGE' | 'INTEGRAL' | 'NIGHT' | 'CASH';
  page?: number;
  size?: number;
}) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics/details`,
    method: 'get',
    params
  });
}

// 对手分类清单（按户名 + 服务端分页）
export function listCounterpartyCategories(params: {
  accountHolder: string;
  category?: string;
  keyword?: string;
  page?: number;
  size?: number;
}) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics/counterparty-categories`,
    method: 'get',
    params
  });
}

// 人工校正对手分类（accountHolder 用于同步关联方名单）
export function updateCounterpartyCategory(nameKey: string, category: string, displayName?: string, accountHolder?: string) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics/counterparty-categories/${encodeURIComponent(nameKey)}`,
    method: 'put',
    data: {category, displayName, accountHolder}
  });
}

export interface RelatedPartyRow {
  id: number;
  orgId?: number;
  subjectHolderNorm: string;
  subjectHolder?: string;
  partyName?: string;
  partyNameKey: string;
  relationType?: string;
  idNo?: string;
  accountNo?: string;
  source?: string;
  active?: boolean;
  remark?: string;
  createdBy?: string;
  createdAt?: string;
  updatedAt?: string;
}

// 关联方列表
export function listRelatedParties(params?: {subjectHolder?: string}) {
  return request({
    url: `${BASE_URI}/bank-statements/related-parties`,
    method: 'get',
    params
  });
}

// 新增关联方
export function createRelatedParty(data: Partial<RelatedPartyRow>) {
  return request({
    url: `${BASE_URI}/bank-statements/related-parties`,
    method: 'post',
    data
  });
}

// 修改关联方
export function updateRelatedParty(id: number, data: Partial<RelatedPartyRow>) {
  return request({
    url: `${BASE_URI}/bank-statements/related-parties/${id}`,
    method: 'put',
    data
  });
}

// 删除关联方
export function deleteRelatedParty(id: number) {
  return request({
    url: `${BASE_URI}/bank-statements/related-parties/${id}`,
    method: 'delete'
  });
}

// 导出风控报告 XLSX（需要鉴权，用 blob）。silent：由调用方读取 blob 错误体并提示，避免与全局拦截器重复弹窗
export function exportRiskReport(params: RiskMetricQuery) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics/report.xlsx`,
    method: 'get',
    params,
    responseType: 'blob',
    timeout: 180000,
    silent: true
  } as any);
}

// 导出风险指标 PDF（与风险指标面板同源，需要鉴权，用 blob）
export function exportRiskReportPdf(params: RiskMetricQuery) {
  return request({
    url: `${BASE_URI}/bank-statements/metrics/report.pdf`,
    method: 'get',
    params,
    responseType: 'blob',
    timeout: 180000,
    silent: true
  } as any);
}

/**
 * 下载/导出类 blob 请求出错时，从响应体里读出后端的 message（与小程序端行为一致）。
 * 配合 silent:true 使用：全局拦截器不弹提示，调用方取一条干净文案再提示，避免重复弹窗。
 */
export async function readBlobErrorMessage(error: any): Promise<string> {
  const resp = error?.response;
  const data = resp?.data;
  if (data instanceof Blob) {
    try {
      const text = await data.text();
      try {
        return JSON.parse(text)?.message || text;
      } catch {
        return text;
      }
    } catch {
      // 读取失败时走通用文案
    }
  }
  if (data?.message) {
    return data.message;
  }
  return `请求失败（${resp?.status || '网络异常'}）`;
}

export interface CreditReportRow {
  id: number;
  reportNo?: string;
  reportTime?: string;
  reportType?: 'PERSONAL' | 'CORP';
  name?: string;
  idType?: string;
  idNo?: string;
  zhongzhengCode?: string;
  registeredCapital?: number;
  businessStatus?: string;
  creditCardCount?: number;
  activeCreditCardCount?: number;
  loanCount?: number;
  activeLoanCount?: number;
  guaranteeForCompanyCount?: number;
  loanBalance?: number;
  attentionBalance?: number;
  badBalance?: number;
  overdueAccountCount?: number;
  createUser?: string;
  createTime?: string;
  items?: Array<Record<string, any>>;
}

export interface CreditReportSummary {
  available: boolean;
  reportId?: number;
  reportNo?: string;
  reportTime?: string;
  reportType?: 'PERSONAL' | 'CORP';
  name?: string;
  cardUsed?: number;
  loanBalance?: number;
  guaranteeBalance?: number;
  guaranteeCount?: number;
  overdueCount?: number;
  attentionBalance?: number;
  badBalance?: number;
  query1m?: number;
  query3m?: number;
  query6m?: number;
}

// 上传征信报告（PDF）
export function uploadCreditReport(file: File, password?: string) {
  const formData = new FormData();
  formData.append('file', file);
  if (password) {
    formData.append('password', password);
  }
  return request({
    url: `${BASE_URI}/credit-reports`,
    method: 'post',
    headers: {'Content-Type': 'multipart/form-data'},
    data: formData,
    timeout: 600000
  } as any);
}

// 征信报告列表（分页）
export function listCreditReports(params?: {name?: string; page?: number; size?: number}) {
  return request({
    url: `${BASE_URI}/credit-reports`,
    method: 'get',
    params
  });
}

// 删除征信报告（同时删除明细）
export function deleteCreditReport(id: number) {
  return request({
    url: `${BASE_URI}/credit-reports/${id}`,
    method: 'delete'
  });
}

// 征信报告详情
export function getCreditReport(id: number) {
  return request({
    url: `${BASE_URI}/credit-reports/${id}`,
    method: 'get'
  });
}

// 征信摘要（X02–X05）
export function getCreditSummary(name: string) {
  return request({
    url: `${BASE_URI}/credit-reports/summary`,
    method: 'get',
    params: {name}
  });
}
