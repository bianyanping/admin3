import Taro from '@tarojs/taro';
import { PdfPasswordError, isPasswordRequiredMessage, uploadStatementPdf } from '@/services/api';
import type { UploadProgressHandler } from '@/services/api';
import { BANK_OPTIONS } from '@/constants/banks';
import { askPassword } from '@/store/passwordPrompt';
import type { StatementImportResult } from '@/types';

/** 单个上传文件大小上限（MB），与后端 max-file-size 一致 */
export const MAX_STATEMENT_FILE_MB = 50;
export const MAX_STATEMENT_FILE_BYTES = MAX_STATEMENT_FILE_MB * 1024 * 1024;
/** 单次最多可选文件数，与 Web 端一致 */
export const MAX_STATEMENT_FILES = 20;
/** 支持的文件扩展名 */
const SUPPORTED_EXTENSION = /\.(pdf|xlsx?|csv|jpe?g|png|bmp|tiff?)$/i;

/** 用户在选择银行 / 输入密码弹层中主动取消：记录具体原因，便于多文件结果逐条展示 */
export class UploadCanceledError extends Error {
  constructor(message = '已取消上传') {
    super(message);
    this.name = 'UploadCanceledError';
  }
}

export interface PickedStatementFile {
  name: string;
  path: string;
  size: number;
  /** 选择时即判定无效（格式/大小），不作为上传任务提交 */
  invalidReason?: string;
}

const formatMB = (bytes: number): string => `${(bytes / 1024 / 1024).toFixed(1)}MB`;

/**
 * 从微信聊天记录选择一个或多个流水文件，逐个做类型与大小校验。
 * 用户取消返回 null；无效文件保留在结果中，由页面展示具体原因。
 */
export async function pickStatementFiles(): Promise<PickedStatementFile[] | null> {
  if (process.env.TARO_ENV !== 'weapp') {
    Taro.showToast({ title: '请在微信中使用上传功能', icon: 'none' });
    return null;
  }

  let files: { name: string; path: string; size: number }[] = [];
  try {
    const picked = await Taro.chooseMessageFile({
      count: MAX_STATEMENT_FILES,
      type: 'file',
      extension: ['pdf', 'xls', 'xlsx', 'csv', 'jpg', 'jpeg', 'png', 'bmp', 'tif', 'tiff']
    });
    files = picked.tempFiles || [];
  } catch (err) {
    // 用户取消选择
    return null;
  }
  if (files.length === 0) return null;

  return files.map((file) => {
    if (!SUPPORTED_EXTENSION.test(file.name)) {
      return {
        name: file.name,
        path: file.path,
        size: file.size,
        invalidReason: '格式不支持，仅支持 PDF、Excel（xls/xlsx）、支付宝 CSV 或图片（jpg/png/bmp/tif）'
      };
    }
    if (file.size > MAX_STATEMENT_FILE_BYTES) {
      return {
        name: file.name,
        path: file.path,
        size: file.size,
        invalidReason: `文件大小 ${formatMB(file.size)}，超过 ${MAX_STATEMENT_FILE_MB}MB 上限`
      };
    }
    return { name: file.name, path: file.path, size: file.size };
  });
}

/**
 * 兜底：页面没有提供可搜索面板时，用 action sheet 两级选择。
 * 微信 showActionSheet 最多 6 项，这里拆成「常用 5 家 + 更多银行」。
 */
async function pickBankCode(): Promise<string | null> {
  const PRIMARY_SIZE = 5;
  const primary = BANK_OPTIONS.slice(0, PRIMARY_SIZE);
  try {
    const first = await Taro.showActionSheet({
      itemList: [...primary.map((item) => item.label), '更多银行…']
    });
    if (first.tapIndex < primary.length) {
      return primary[first.tapIndex].value;
    }
    const rest = BANK_OPTIONS.slice(PRIMARY_SIZE);
    const second = await Taro.showActionSheet({
      itemList: rest.map((item) => item.label)
    });
    return rest[second.tapIndex]?.value ?? null;
  } catch (err) {
    return null;
  }
}

/**
 * 加密 PDF：弹出自定义密码层询问打开密码；取消返回 null。
 *
 * <p>不用 wx.showModal 的 editable：它把说明文字塞进输入框当占位，用户得先删掉才能输入，
 * 且无法切换明文/密文。这里统一走全局 PasswordPrompt 组件（app.tsx 挂载）。
 */
async function askPdfPassword(message: string, invalid?: boolean): Promise<string | null> {
  // 优先用后端的稳定错误码（PASSWORD_INVALID）判断，文案匹配只作兼容兜底
  const retry = invalid ?? /错误|不正确/.test(message);
  return askPassword({
    title: retry ? '密码不正确' : '需要打开密码',
    message: retry ? '打开密码不正确，请重新输入' : '该文件已加密，请输入打开密码',
    error: retry ? '请重新输入正确的打开密码' : undefined
  });
}

export interface UploadPromptOptions {
  /** 上传前预先指定的银行；为空表示自动识别 */
  bankCode?: string;
  /** 页面内可搜索的银行选择面板；不传时退回 action sheet */
  askBank?: () => Promise<string | null>;
  /** 上传进度：界面据此显示「第 N/M 片」「解析中第 K 次」 */
  onProgress?: UploadProgressHandler;
}

/**
 * 上传流水文件：识别不到银行时弹出银行选择，加密 PDF 时提示输入密码，
 * 选定后带参数自动重试。进度通过 onProgress 回调给页面渲染成非阻塞状态行。
 */
export async function uploadStatementWithPrompt(
  file: PickedStatementFile,
  options: UploadPromptOptions = {}
): Promise<StatementImportResult> {
  let bankCode: string | undefined = options.bankCode || undefined;
  let password: string | undefined;
  for (let attempt = 0; attempt < 8; attempt++) {
    try {
      return await uploadStatementPdf(
        file.path,
        file.name,
        bankCode,
        password,
        options.onProgress,
        file.size
      );
    } catch (err) {
      const message = (err as Error)?.message || '';
      // 诊断日志：真机上用来确认异常类型与分支走向（是否为 PdfPasswordError、消息是否含密码关键字）
      console.warn('[Upload] 捕获上传异常', {
        name: (err as Error)?.name,
        uploadFinal: (err as { uploadFinal?: boolean })?.uploadFinal,
        passwordError: err instanceof PdfPasswordError,
        message
      });
      if (/未包含银行名称|无法自动识别|未能从.*识别银行/.test(message)) {
        // 页面用顶部状态行展示进度，这里不再弹全屏 loading
        const picked = options.askBank ? await options.askBank() : await pickBankCode();
        if (!picked) throw new UploadCanceledError('未选择账单所属银行');
        bankCode = picked;
        continue;
      }
      if (err instanceof PdfPasswordError || isPasswordRequiredMessage(message)) {
        const invalid = err instanceof PdfPasswordError ? err.invalid : /错误|不正确/.test(message);
        console.info(`[Upload] 命中密码分支，弹出密码层 invalid=${invalid}`);
        const pwd = await askPdfPassword(message, invalid);
        if (pwd === null) {
          throw new UploadCanceledError(invalid ? '密码错误，已取消输入打开密码' : '未输入打开密码');
        }
        if (pwd) password = pwd;
        continue;
      }
      throw err;
    }
  }
  throw new Error('多次重试仍未成功，请检查文件后重试');
}

/** 多文件上传中单个文件的状态 */
export type StatementUploadItemStatus =
  | 'pending'
  | 'uploading'
  | 'success'
  | 'duplicated'
  | 'merged'
  | 'failed';

/** 多文件上传的逐文件结果 */
export interface StatementUploadItem {
  id: string;
  file: PickedStatementFile;
  status: StatementUploadItemStatus;
  /** 选择阶段就失败（格式/大小）时为 false，不提供重试 */
  retryable: boolean;
  /** 成功 / 重复 / 合并的摘要 */
  summary?: string;
  /** 失败原因 */
  error?: string;
  /** 成功结果（信用报告可用于跳转明细） */
  result?: StatementImportResult;
}

export interface StatementResultSummary {
  status: 'success' | 'duplicated' | 'merged';
  summary: string;
}

/** 把导入结果转成可直接展示的状态与摘要（报告与流水自动分流、重复判定） */
export function describeImportResult(result: StatementImportResult): StatementResultSummary {
  if (result.documentType === 'CREDIT_REPORT') {
    if (result.duplicated) {
      return { status: 'duplicated', summary: '该信用报告已存在，未重复入库' };
    }
    const summary = [
      result.reportName ? `主体：${result.reportName}` : '',
      result.reportNo ? `报告编号：${result.reportNo}` : '',
      `明细 ${result.reportItemCount ?? 0} 条`
    ].filter(Boolean).join('；');
    return { status: 'success', summary };
  }

  if (result.duplicated) {
    return { status: 'duplicated', summary: '该账期账单已存在，未重复入库' };
  }

  const bank = `${result.bankName || ''} ${result.accountHolder || ''}`.trim();
  const summary = [
    bank ? `银行/户名：${bank}` : '',
    `账期：${result.startDate || '--'} ~ ${result.endDate || '--'}`,
    `明细 ${result.transactionCount} 笔`,
    result.merged ? '账期重叠，已合并去重' : ''
  ].filter(Boolean).join('；');
  return { status: result.merged ? 'merged' : 'success', summary };
}

/** 把上传异常转成用户可读原因（去掉内部阶段前缀） */
export function uploadErrorMessage(err: unknown): string {
  if (err instanceof UploadCanceledError) {
    return err.message || '已取消上传';
  }
  const raw =
    (err as Error)?.message || (err as { errMsg?: string })?.errMsg || '上传失败，请稍后重试';
  const cleaned = raw.replace(/^(\[[^\]]+\]\s*)+/, '').trim();
  return cleaned || '上传失败，请稍后重试';
}
