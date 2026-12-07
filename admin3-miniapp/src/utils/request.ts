import Taro from '@tarojs/taro';
import { TOKEN_KEY, resolveApiBase } from '@/config';

export const getToken = (): string => {
  try {
    return Taro.getStorageSync(TOKEN_KEY) || '';
  } catch (err) {
    console.error('[Request] 读取 token 失败', err);
    return '';
  }
};

export const setToken = (token: string) => {
  try {
    Taro.setStorageSync(TOKEN_KEY, token);
  } catch (err) {
    console.error('[Request] 写入 token 失败', err);
  }
};

export const clearToken = () => {
  try {
    Taro.removeStorageSync(TOKEN_KEY);
  } catch (err) {
    console.error('[Request] 清除 token 失败', err);
  }
};

interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE';
  data?: Record<string, any>;
  /** 超时毫秒数；不传沿用微信默认 60s，大分片上传时可显式放宽 */
  timeout?: number;
}

let redirectingToLogin = false;

/** 会话失效时统一回到登录页（已在登录页则不重复跳转） */
export const redirectToLogin = () => {
  const pages = Taro.getCurrentPages() as Array<{ route?: string }>;
  const current = pages[pages.length - 1];
  const route = current?.route || '';
  if (redirectingToLogin || route.includes('pages/login/index')) {
    return;
  }
  redirectingToLogin = true;
  const reset = () => {
    redirectingToLogin = false;
  };
  Taro.reLaunch({ url: '/pages/login/index' }).then(reset, reset);
};

/** 统一处理响应：401 清理会话并回登录页，其余错误抛出可读 message */
function handleResponse<T>(statusCode: number, payload: any, token: string): T {
  if (statusCode === 401) {
    const message = payload?.message;
    // 携带 token 仍 401 视为会话失效；登录/绑定阶段无 token，直接展示后端提示
    if (token) {
      clearToken();
      redirectToLogin();
    }
    throw new Error(message || '登录已过期，请重新登录');
  }
  if (statusCode >= 400) {
    const message = payload?.message;
    // 带上状态码：调用方据此区分 403/404 等业务语义与普通网络抖动
    const error = new Error(message || `请求失败（${statusCode}）`) as Error & { statusCode?: number };
    error.statusCode = statusCode;
    throw error;
  }
  return payload as T;
}

/**
 * 带会话 token 的后端请求封装，错误统一抛出 message。
 *
 * 小程序端走 wx.request、H5 走 fetch（均由 Taro.request 适配），
 * 目标地址统一取自 {@link resolveApiBase}（远程域名或本地调试地址）。
 */
export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const token = getToken();
  const method = options.method || 'GET';
  const base = resolveApiBase();
  const data = options.data
    ? Object.keys(options.data).reduce<Record<string, any>>((acc, key) => {
        const value = options.data![key];
        if (value !== undefined && value !== null) {
          acc[key] = value;
        }
        return acc;
      }, {})
    : undefined;

  const response = await Taro.request({
    url: `${base}${path}`,
    method,
    data,
    timeout: options.timeout,
    header: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {})
    }
  });

  return handleResponse<T>(response.statusCode, response.data, token);
}
