import Taro from '@tarojs/taro';

/**
 * 直连兜底地址（云通道 callContainer 失败时才会用到）。
 *
 * 规则：TARO_APP_API_BASE 显式覆盖 > 开发者工具 http://43.139.77.63 > 真机/线上 https://yhzdls.site。
 *
 * ⚠️ 限制：微信「体验版 / 正式版」强制 HTTPS + 已备案合法域名，且不能使用 IP；
 * IP + http 只在关闭「校验合法域名」时可用（开发者工具、预览、真机调试）。
 * 文件上传：云通道开启时走 callContainer 二进制上传（≤20MiB，体验版可用）；
 * 云通道关闭/失败时才回退 Taro.uploadFile，该方式需 https 域名，体验版不可用。
 */
const DEFAULT_API_BASE = 'https://yhzdls.site';

/** 开发者工具直连的源站 IP（HTTP 80，与 AnyService 源站一致） */
const DEVTOOLS_API_BASE = 'http://43.139.77.63';

/** 显式覆盖（构建时 TARO_APP_API_BASE），优先级最高 */
const API_BASE_OVERRIDE = process.env.TARO_APP_API_BASE || '';

export const API_BASE = API_BASE_OVERRIDE || DEFAULT_API_BASE;

let devtoolsFlag: boolean | null = null;

/** 是否运行在微信开发者工具中（真机为 ios/android/windows 等） */
const runningInDevtools = (): boolean => {
  if (process.env.TARO_ENV !== 'weapp') {
    return false;
  }
  if (devtoolsFlag === null) {
    try {
      devtoolsFlag = Taro.getSystemInfoSync().platform === 'devtools';
    } catch (err) {
      devtoolsFlag = false;
    }
  }
  return devtoolsFlag;
};

/** 实际直连基地址：显式覆盖 > 开发者工具 IP > 真机/线上 HTTPS */
export const resolveApiBase = (): string => {
  if (API_BASE_OVERRIDE) {
    return API_BASE_OVERRIDE;
  }
  return runningInDevtools() ? DEVTOOLS_API_BASE : API_BASE;
};

/** 会话 token 的本地缓存键 */
export const TOKEN_KEY = 'BANK_ANALYSIS_TOKEN';

/** 首页点击「上传流水」后，流水页自动唤起文件选择的一次性标记 */
export const AUTO_UPLOAD_KEY = 'BANK_ANALYSIS_AUTO_UPLOAD';

/**
 * 微信云开发 AnyService 配置（与「腾讯云开发平台 - AnyService」保持一致）。
 *
 * 当前默认<b>启用</b>云通道：请求优先走 callContainer，只有“未到达后端”的错误才回退直连。
 * 若控制台/环境暂不可用，可用 TARO_APP_USE_ANY_SERVICE=false 关闭后重编。
 */
export const CLOUD_ENV_ID = process.env.TARO_APP_CLOUD_ENV_ID || 'cloud1-d0gwmmq5hb4ea6044';
export const ANY_SERVICE_NAME = process.env.TARO_APP_ANY_SERVICE_NAME || 'admin3';
/** 云开发 AnyService 固定路由标识（腾讯云约定，无需修改） */
export const ANY_SERVICE_ROUTE = 'tcbanyservice';
/** AnyService 开关，默认开启；TARO_APP_USE_ANY_SERVICE=false 可关闭 */
export const USE_ANY_SERVICE = (process.env.TARO_APP_USE_ANY_SERVICE || 'true') !== 'false';

/** 是否真正通过 callContainer 访问：小程序端 + 开关打开 + 两项配置齐全 */
export const canUseAnyService = (): boolean =>
  process.env.TARO_ENV === 'weapp' &&
  USE_ANY_SERVICE &&
  !!CLOUD_ENV_ID &&
  !!ANY_SERVICE_NAME;
