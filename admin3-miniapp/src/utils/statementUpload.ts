import Taro from '@tarojs/taro';
import { PdfPasswordError, isPasswordRequiredMessage, uploadStatementPdf } from '@/services/api';
import type { UploadProgressHandler } from '@/services/api';
import { BANK_OPTIONS } from '@/constants/banks';
import { askPassword } from '@/store/passwordPrompt';
import type { StatementImportResult } from '@/types';

/** 单个上传文件大小上限，与后端 max-file-size 一致 */
export const MAX_STATEMENT_FILE_BYTES = 20 * 1024 * 1024;

/** 用户在选择银行 / 输入密码弹层中主动取消：页面应静默结束，不弹「上传失败」 */
export class UploadCanceledError extends Error {
  constructor() {
    super('已取消上传');
    this.name = 'UploadCanceledError';
  }
}

/** 判断是否为用户主动取消 */
export function isUploadCanceled(err: unknown): boolean {
  return err instanceof UploadCanceledError;
}

export interface PickedStatementFile {
  name: string;
  path: string;
  size: number;
}

/** 从微信聊天记录选择一个流水文件，做类型与大小校验；用户取消返回 null */
export async function pickStatementFile(): Promise<PickedStatementFile | null> {
  if (process.env.TARO_ENV !== 'weapp') {
    Taro.showToast({ title: '请在微信中使用上传功能', icon: 'none' });
    return null;
  }

  let file: { name: string; path: string; size: number } | undefined;
  try {
    const picked = await Taro.chooseMessageFile({
      count: 1,
      type: 'file',
      extension: ['pdf', 'xls', 'xlsx', 'csv', 'jpg', 'jpeg', 'png', 'bmp', 'tif', 'tiff']
    });
    file = picked.tempFiles?.[0];
  } catch (err) {
    // 用户取消选择
    return null;
  }
  if (!file) return null;
  if (!/\.(pdf|xlsx?|csv|jpe?g|png|bmp|tiff?)$/i.test(file.name)) {
    Taro.showToast({ title: '仅支持 PDF、Excel、支付宝 CSV 或图片文件', icon: 'none' });
    return null;
  }
  if (file.size > MAX_STATEMENT_FILE_BYTES) {
    Taro.showToast({ title: '单个文件不能超过 20MB', icon: 'none' });
    return null;
  }
  return { name: file.name, path: file.path, size: file.size };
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
        if (!picked) throw new UploadCanceledError();
        bankCode = picked;
        continue;
      }
      if (err instanceof PdfPasswordError || isPasswordRequiredMessage(message)) {
        const invalid = err instanceof PdfPasswordError ? err.invalid : /错误|不正确/.test(message);
        console.info(`[Upload] 命中密码分支，弹出密码层 invalid=${invalid}`);
        const pwd = await askPdfPassword(message, invalid);
        if (pwd === null) throw new UploadCanceledError();
        if (pwd) password = pwd;
        continue;
      }
      throw err;
    }
  }
  throw new Error('多次重试仍未成功，请检查文件后重试');
}

/** 统一展示导入结果：重复账期、校验提示、入库摘要 */
export function showImportResult(result: StatementImportResult) {
  if (result.documentType === 'CREDIT_REPORT') {
    if (result.duplicated) {
      Taro.showModal({
        title: '无需重复上传',
        content: '该文件已存在，未重复入库。',
        confirmText: '查看列表'
      }).then((res) => {
        if (res.confirm) {
          Taro.navigateTo({ url: '/pages/credit-reports/index' });
        }
      });
      return;
    }
    const lines = [
      `主体：${result.reportName || '--'}`,
      `文件编号：${result.reportNo || '--'}`,
      `明细：${result.reportItemCount ?? 0} 条`
    ];
    // 上传结果直接串联到报告明细；拿不到主键时退回报告列表
    Taro.showModal({
      title: '上传成功',
      content: lines.join('\n'),
      confirmText: '查看报告',
      cancelText: '知道了'
    }).then((res) => {
      if (!res.confirm) return;
      const url = result.reportId
        ? `/pages/credit-report-detail/index?id=${result.reportId}`
        : '/pages/credit-reports/index';
      Taro.navigateTo({ url });
    });
    return;
  }
  if (result.duplicated) {
    Taro.showModal({
      title: '无需重复上传',
      content: '该账期的账单已存在，未重复入库。',
      showCancel: false
    });
    return;
  }
  const bank = `${result.bankName || ''} ${result.accountHolder || ''}`.trim();
  const lines = [
    `银行/户名：${bank || '--'}`,
    `账期：${result.startDate || '--'} ~ ${result.endDate || '--'}`,
    `明细：${result.transactionCount} 笔`,
    result.merged ? '账期重叠，已与同账号账单合并去重' : ''
  ].filter(Boolean);

  if (result.warnings && result.warnings.length > 0) {
    const shown = result.warnings.slice(0, 5).join('\n');
    const more = result.warnings.length > 5 ? `\n…共 ${result.warnings.length} 条提示` : '';
    Taro.showModal({
      title: '已入库，请核对校验提示',
      content: `${lines.join('\n')}\n\n${shown}${more}`,
      showCancel: false,
      confirmText: '知道了'
    });
    return;
  }
  Taro.showModal({ title: '上传成功', content: lines.join('\n'), showCancel: false });
}
