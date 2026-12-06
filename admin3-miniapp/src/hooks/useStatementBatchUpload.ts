import { useRef, useState } from 'react';
import {
  describeImportResult,
  uploadErrorMessage,
  uploadStatementWithPrompt
} from '@/utils/statementUpload';
import type { PickedStatementFile, StatementUploadItem } from '@/utils/statementUpload';
import { beginUploadTask, endUploadTask, updateUploadTask } from '@/utils/uploadTaskStore';

export interface StatementUploadBatchOptions {
  /** 上传前预先指定的银行；为空表示自动识别 */
  bankCode?: string;
  /** 页面内可搜索的银行选择面板；不传时 UploadStatementWithPrompt 退回 action sheet */
  askBank?: () => Promise<string | null>;
}

let sequence = 0;
const nextId = (): string => `stmt-${Date.now()}-${sequence++}`;

/**
 * 小程序多文件上传：按顺序逐个上传，记录每个文件的结果。
 *
 * <p>单个文件的银行选择、加密 PDF 密码输入仍复用 {@link uploadStatementWithPrompt}；
 * 某个文件失败不会中断其余文件，结果由页面用 StatementUploadResultSheet 展示，
 * 失败项可调用 retry 单独重试。
 */
export function useStatementBatchUpload() {
  const [items, setItems] = useState<StatementUploadItem[]>([]);
  const [visible, setVisible] = useState(false);
  const [uploading, setUploading] = useState(false);
  const runningRef = useRef(false);
  const optionsRef = useRef<StatementUploadBatchOptions>({});

  const patchItem = (id: string, patch: Partial<StatementUploadItem>) => {
    setItems((prev) => prev.map((item) => (item.id === id ? { ...item, ...patch } : item)));
  };

  const runItem = async (
    item: StatementUploadItem,
    options: StatementUploadBatchOptions,
    label: string
  ): Promise<Partial<StatementUploadItem>> => {
    try {
      const result = await uploadStatementWithPrompt(item.file, {
        bankCode: options.bankCode,
        askBank: options.askBank,
        onProgress: (progress) =>
          updateUploadTask({
            ...progress,
            text: label ? `${label} ${progress.text}` : progress.text
          })
      });
      const described = describeImportResult(result);
      return {
        status: described.status,
        summary: described.summary,
        result,
        error: undefined
      };
    } catch (err) {
      const message = uploadErrorMessage(err);
      console.warn('[Upload] 文件上传失败', { name: item.file.name, message });
      return { status: 'failed', error: message, summary: undefined, result: undefined };
    }
  };

  const runItems = async (list: StatementUploadItem[], options: StatementUploadBatchOptions) => {
    if (runningRef.current) return;
    const uploadable = list.filter((item) => item.retryable);
    if (uploadable.length === 0) return;

    runningRef.current = true;
    setUploading(true);
    const total = list.length;
    let started = false;
    try {
      for (let index = 0; index < list.length; index += 1) {
        const item = list[index];
        if (!item.retryable) continue;
        const label = total > 1 ? `第 ${index + 1}/${total} 个文件` : '';
        beginUploadTask(item.file.name, label ? `正在上传${label}` : '正在读取文件');
        started = true;
        patchItem(item.id, { status: 'uploading', error: undefined, summary: undefined });
        const patch = await runItem(item, options, label ? `[${index + 1}/${total}]` : '');
        patchItem(item.id, patch);
      }
    } finally {
      if (started) endUploadTask();
      runningRef.current = false;
      setUploading(false);
    }
  };

  /** 开始一轮多文件上传；选择阶段无效的文件直接作为失败项展示 */
  const start = async (files: PickedStatementFile[], options: StatementUploadBatchOptions = {}) => {
    if (runningRef.current || files.length === 0) return;
    optionsRef.current = options;
    const list: StatementUploadItem[] = files.map((file) => ({
      id: nextId(),
      file,
      status: file.invalidReason ? 'failed' : 'pending',
      retryable: !file.invalidReason,
      error: file.invalidReason
    }));
    setItems(list);
    setVisible(true);
    await runItems(list, options);
  };

  /** 单独重试某个失败文件（重新走银行选择 / 密码输入流程） */
  const retry = async (id: string) => {
    if (runningRef.current) return;
    const target = items.find((item) => item.id === id);
    if (!target || !target.retryable || target.status !== 'failed') return;
    patchItem(id, { status: 'pending', error: undefined, summary: undefined, result: undefined });
    await runItems([{ ...target, status: 'pending', error: undefined, summary: undefined, result: undefined }], optionsRef.current);
  };

  /** 关闭结果面板（上传中不可关闭，避免任务与结果脱节） */
  const close = () => {
    if (runningRef.current) return;
    setVisible(false);
    setItems([]);
  };

  return { items, visible, uploading, start, retry, close };
}
