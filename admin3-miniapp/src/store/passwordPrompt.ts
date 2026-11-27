import { create } from 'zustand';

export interface PasswordPromptOptions {
  /** 标题，默认「需要打开密码」 */
  title?: string;
  /** 说明文案，默认「该文件已加密，请输入打开密码」 */
  message?: string;
  /** 错误提示：密码错误重试时传入，直接展示在输入框下方 */
  error?: string;
}

interface PasswordPromptRequest extends PasswordPromptOptions {
  resolve: (value: string | null) => void;
}

interface PasswordPromptState {
  request: PasswordPromptRequest | null;
  /** 确认：返回去掉首尾空白的密码 */
  confirm: (value: string) => void;
  /** 取消：返回 null，输入框内容随弹层关闭清空 */
  cancel: () => void;
}

export const usePasswordPromptStore = create<PasswordPromptState>((set, get) => ({
  request: null,

  confirm: (value) => {
    const request = get().request;
    console.info(`[PasswordPrompt] 确认输入（长度 ${value.length}）`);
    set({ request: null });
    request?.resolve(value);
  },

  cancel: () => {
    const request = get().request;
    console.info('[PasswordPrompt] 取消，输入已清空');
    set({ request: null });
    request?.resolve(null);
  }
}));

/**
 * 以 Promise 方式弹出自定义密码输入层（替代 wx.showModal 的 editable 输入框）。
 *
 * <p>弹层由 app.tsx 全局挂载一次，首页、流水单列表页等任意页面调用都生效。
 * 确认时返回输入内容（已 trim）；取消返回 null。
 */
export function askPassword(options: PasswordPromptOptions = {}): Promise<string | null> {
  return new Promise((resolve) => {
    console.info('[PasswordPrompt] 弹出', {
      title: options.title || '需要打开密码',
      error: options.error
    });
    const previous = usePasswordPromptStore.getState().request;
    usePasswordPromptStore.setState({ request: { ...options, resolve } });
    // 同一时间只保留一个弹层：旧请求按取消处理，避免 Promise 永久悬挂
    previous?.resolve(null);
  });
}
