import Taro from '@tarojs/taro';
import { TOKEN_KEY, USE_ANY_SERVICE, canUseAnyService, resolveApiBase } from '@/config';
import {
  callContainer,
  describeChannelError,
  initAnyService,
  isAnyServiceBroken,
  isChannelUnavailable,
  markAnyServiceBroken
} from './cloudContainer';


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

/** 统一处理响应：两种通道（callContainer / Taro.request）返回结构一致，错误语义也保持一致 */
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
    // 带上状态码：轮询接口据此把 404（任务丢失/已清理）与普通网络抖动区分开
    const error = new Error(message || `请求失败（${statusCode}）`) as Error & { statusCode?: number };
    error.statusCode = statusCode;
    throw error;
  }
  return payload as T;
}

/** 带会话 token 的后端请求封装，错误统一抛出 message */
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

  // 云通道优先：仅当 callContainer 出现“未到达后端”的错误才回退直连
  if (USE_ANY_SERVICE && canUseAnyService() && !isAnyServiceBroken() && initAnyService()) {
    try {
      const result = await callContainer(path, method, data, token);
      return handleResponse<T>(result.statusCode, result.data, token);
    } catch (err) {
      // 只有“请求根本没到达后端”的错误才回退，避免后端已处理时重复写入
      if (!isChannelUnavailable(err)) {
        throw err;
      }
      // 标记通道不可用：本次运行后续请求直接走 https，不再每次都先失败一遍
      markAnyServiceBroken();
      console.warn(
        `[AnyService] 云通道失败原因：${describeChannelError(err)}；本请求已回退到 ${base}${path}`
      );
    }
  }

  const response = await Taro.request({
    url: `${base}${path}`,
    method,
    data,
    header: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {})
    }
  });

  return handleResponse<T>(response.statusCode, response.data, token);
}
