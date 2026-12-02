import Taro from '@tarojs/taro';
import {
  ANY_SERVICE_NAME,
  ANY_SERVICE_ROUTE,
  CLOUD_ENV_ID,
  canUseAnyService,
  resolveApiBase
} from '@/config';

/** 'pending' 未初始化 / 'ok' 可用 / 'failed' 初始化失败（回退 https 直连） */
let initState: 'pending' | 'ok' | 'failed' = 'pending';
/** 是否已成功走过一次云通道（只打一次日志，便于判断当前走的是云还是直连） */
let channelConfirmed = false;

/**
 * 初始化云开发环境，幂等。
 *
 * 没有配置 envId/服务标识、或不是小程序端时直接返回 false，调用方回退到 https 直连；
 * 初始化抛错时同样返回 false，避免后续每个请求都失败。
 */
export function initAnyService(): boolean {
  if (initState !== 'pending') {
    return initState === 'ok';
  }
  if (!canUseAnyService()) {
    initState = 'failed';
    return false;
  }
  try {
    (Taro as any).cloud.init({ env: CLOUD_ENV_ID, traceUser: true });
    initState = 'ok';
    console.info('[AnyService] 云开发环境初始化成功', CLOUD_ENV_ID, ANY_SERVICE_NAME);
  } catch (err) {
    initState = 'failed';
    console.error('[AnyService] 云开发环境初始化失败，回退 https 直连', err);
  }
  return initState === 'ok';
}

export interface ContainerResult {
  statusCode: number;
  data: any;
}

/** 单次 callContainer 超时：SDK 自身没有可靠超时，promise 永久 pending 会把上传/轮询整个卡住 */
export const CALL_CONTAINER_TIMEOUT_MS = 20 * 1000;

/** 云通道调用超时错误（可通过 isChannelTimeout 判断，与普通失败区分） */
const channelTimeoutError = (path: string, method: string): Error => {
  const error = new Error(
    `云通道调用超时（${CALL_CONTAINER_TIMEOUT_MS / 1000} 秒）：${method} ${path}`
  ) as Error & { timeout?: boolean };
  error.timeout = true;
  return error;
};

export const isChannelTimeout = (err: any): boolean => Boolean(err?.timeout);

/** GET 参数拼到 path 上（callContainer 不会像 Taro.request 那样自动拼 query） */
const buildQuery = (params?: Record<string, any>): string => {
  if (!params) {
    return '';
  }
  return Object.keys(params)
    .filter((key) => params[key] !== undefined && params[key] !== null)
    .map((key) => `${encodeURIComponent(key)}=${encodeURIComponent(String(params[key]))}`)
    .join('&');
};

/**
 * 通过 wx.cloud.callContainer 调用后端（JSON 请求）。
 *
 * 返回结构与 wx.request 对齐为 { statusCode, data }，业务错误交给 request 统一处理。
 *
 * 注意：callContainer 的 JSON 文本请求体上限 100KiB；二进制（ArrayBuffer）上限 20MiB。
 * 文件上传走 {@link callContainerBinary}，而不是 JSON。
 */
export async function callContainer(
  path: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  data: Record<string, any> | undefined,
  token: string
): Promise<ContainerResult> {
  const isGet = method === 'GET';
  const query = isGet ? buildQuery(data) : '';
  const fullPath = query ? `${path}${path.includes('?') ? '&' : '?'}${query}` : path;
  return invokeContainer(fullPath, method, isGet ? undefined : data, token, 'application/json');
}

/**
 * 通过云通道上传二进制文件（callContainer 的 ArrayBuffer 请求）。
 *
 * 官方限制：二进制请求体 ≤ 20MiB，单次调用超时上限 15 秒，因此后端采用
 * “收文件 → 返回 taskId → 客户端轮询”的异步方式，避免 OCR 超过 15 秒。
 */
export async function callContainerBinary(
  path: string,
  body: ArrayBuffer,
  token: string
): Promise<ContainerResult> {
  return invokeContainer(path, 'POST', body, token, 'application/octet-stream');
}

const invokeContainer = async (
  path: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  data: any,
  token: string,
  contentType: string
): Promise<ContainerResult> => {
  const header: Record<string, string> = {
    // 固定值：腾讯云开发 AnyService 网关
    'X-WX-SERVICE': ANY_SERVICE_ROUTE,
    // AnyService 服务标识（云开发控制台里配置）
    'X-AnyService-Name': ANY_SERVICE_NAME,
    'content-type': contentType
  };
  if (token) {
    header.Authorization = `Bearer ${token}`;
  }
  const started = Date.now();
  const request = (Taro as any).cloud
    .callContainer({
      // callContainer 每次都必须显式带环境 ID（官方文档标注 config.env 必填、不能为空）。
      // 只依赖 wx.cloud.init({env}) 时，部分基础库/工具版本会解析出无效 host，
      // 报 "Invalid host"(INVALID_HOST)。
      config: { env: CLOUD_ENV_ID },
      path,
      method,
      header,
      data
    })
    .catch((err: any) => {
      // 微信小程序的错误对象往往只有不可枚举属性，直接 console.error(err) 在开发者工具里
      // 可能显示为空对象 {}。这里把 errMsg/errCode/String/自有属性都摊平，便于区分
      // “超时”“请求体大小被拒”“二进制不被接受”等情况。
      let json = '';
      try {
        json = JSON.stringify(err);
      } catch (e) {
        json = '<无法序列化>';
      }
      let props = '';
      try {
        props = Object.getOwnPropertyNames(err || {})
          .map((key) => `${key}=${String((err as any)[key])}`)
          .join(' ');
      } catch (e) {
        props = '<无法读取属性>';
      }
      console.error('[AnyService] callContainer 调用失败', {
        env: CLOUD_ENV_ID,
        service: ANY_SERVICE_NAME,
        method,
        path,
        contentType,
        errMsg: err?.errMsg,
        errCode: err?.errCode ?? err?.errno,
        string: String(err),
        json,
        props
      });
      throw err;
    });
  // 超时兜底：callContainer 自身没有可靠超时，真机上出现网络半开时 promise 会一直 pending，
  // 表现为「界面一直转圈、后端也没有请求日志」。这里统一 20 秒超时并抛可识别的超时错误。
  let res: any;
  let timer: any;
  try {
    res = await Promise.race([
      request,
      new Promise((_resolve, reject) => {
        timer = setTimeout(() => {
          console.error('[AnyService] callContainer 超时', {
            env: CLOUD_ENV_ID,
            service: ANY_SERVICE_NAME,
            method,
            path,
            contentType,
            elapsedMs: Date.now() - started,
            timeoutMs: CALL_CONTAINER_TIMEOUT_MS
          });
          reject(channelTimeoutError(path, method));
        }, CALL_CONTAINER_TIMEOUT_MS);
      })
    ]);
  } finally {
    clearTimeout(timer);
  }
  let payload = res?.data;
  // callContainer 明确 content-type 时仍可能返回字符串，这里统一解析成对象
  if (typeof payload === 'string') {
    try {
      payload = JSON.parse(payload);
    } catch (err) {
      // 非 JSON 响应原样返回，由调用方按文本处理
    }
  }
  if (!channelConfirmed) {
    channelConfirmed = true;
    console.info(`[AnyService] 云通道调用成功 env=${CLOUD_ENV_ID} service=${ANY_SERVICE_NAME}`);
  }
  return { statusCode: Number(res?.statusCode ?? 0), data: payload };
};

/** AnyService 通道是否已被判定为不可用（本次运行内不再尝试） */
let channelBroken = false;

export const isAnyServiceBroken = (): boolean => channelBroken;

export const markAnyServiceBroken = (): void => {
  if (channelBroken) {
    return;
  }
  channelBroken = true;
  console.warn(
    `[AnyService] 云通道本次运行内已停用，后续请求全部直连：${resolveApiBase()}（重启小程序可重试云通道）`
  );
};

/** 明确表示“请求没有发出去/环境不可达”的错误码（云开发、云托管、AnyService） */
const UNAVAILABLE_CODES = new Set([
  -606001, // system error：AnyService 网关侧系统错误（常见于请求体/二进制被拒），请求未到达后端
  -601027, // Environment not found
  -601023, // 服务不存在
  -601024, // 服务未部署/无可用实例
  -501000  // Authorization mismatch（环境不属于当前小程序）
]);

/**
 * 判断错误是否发生在请求到达后端之前。
 *
 * 只覆盖：INVALID_HOST、环境/服务不存在、鉴权不匹配、初始化失败、DNS/连接被拒等网络类错误。
 * **超时不回退**——超时可能后端已处理，重试会造成重复写入。
 */
export function isChannelUnavailable(err: any): boolean {
  const message = describeChannelError(err);
  if (/timeout|timed out|超时/i.test(message)) {
    return false;
  }
  const code = Number(err?.errCode ?? err?.code ?? NaN);
  if (!Number.isNaN(code) && UNAVAILABLE_CODES.has(code)) {
    return true;
  }
  return [
    /invalid\s*host/i,
    /invalid_host/i,
    /environment\s*not\s*found/i,
    /env(ironment)?\s*(id)?\s*(not\s*exist|不存在)/i,
    /service\s*not\s*found/i,
    /authorization\s*mismatch/i,
    /not\s*init/i,
    /未初始化/,
    /fail\s*to\s*fetch/i,
    /network\s*(error|fail)/i,
    /econnrefused/i,
    /dns/i,
    /request:fail\s*(?!timeout)/i
  ].some((pattern) => pattern.test(message));
}

/** 提取错误摘要，便于在 console / UI 里直接看到原因（兼容只有不可枚举属性的错误对象） */
export function describeChannelError(err: any): string {
  if (!err) {
    return '未知错误';
  }
  const parts: string[] = [];
  if (err.errMsg) {
    parts.push(String(err.errMsg));
  }
  if (err.message) {
    parts.push(String(err.message));
  }
  if (err.errCode != null) {
    parts.push(`errCode=${err.errCode}`);
  }
  if (err.errno != null) {
    parts.push(`errno=${err.errno}`);
  }
  if (!parts.length) {
    try {
      const json = JSON.stringify(err);
      if (json && json !== '{}') {
        parts.push(json);
      }
    } catch (e) {
      // 忽略序列化失败，继续尝试读属性
    }
  }
  if (!parts.length) {
    try {
      const props = Object.getOwnPropertyNames(err)
        .map((key) => `${key}=${String(err[key])}`)
        .join(' ');
      if (props) {
        parts.push(props);
      }
    } catch (e) {
      // 忽略
    }
  }
  if (!parts.length) {
    parts.push(String(err));
  }
  return parts.join(' | ').slice(0, 240);
}

