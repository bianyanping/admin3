/**
 * 小程序网络通道配置
 *
 * 默认直连已备案的 https 域名 {@link API_BASE}；微信云开发 AnyService 云通道默认关闭。
 *
 * 需要临时启用云通道时用构建变量打开：
 *   TARO_APP_USE_ANY_SERVICE=true npm run build:weapp
 *
 * 本地调试（微信开发者工具）时指向本机后端：
 *   TARO_APP_API_BASE=http://127.0.0.1:80 npm run build:weapp
 * 换端口同理：TARO_APP_API_BASE=http://127.0.0.1:8090
 * 真机预览：   TARO_APP_API_BASE=http://192.168.x.x:80（手机与电脑同一局域网，且勾选“不校验合法域名”）
 *
 * ⚠️ 直连 http/IP 仅开发者工具与开了“不校验合法域名”的真机预览可用；
 * 体验版 / 正式版使用 https 已备案域名直连即可。
 */
const CLOUD_API_BASE = 'https://yhzdls.site';

/** 显式覆盖（构建时 TARO_APP_API_BASE），优先级最高 */
const API_BASE_OVERRIDE = process.env.TARO_APP_API_BASE || '';

/** 实际使用的基础地址：显式覆盖 > 线上直连域名 */
export const API_BASE = API_BASE_OVERRIDE || CLOUD_API_BASE;

/** 直连基地址（云通道关闭或初始化失败时，所有请求 / 上传统一走这里） */
export const resolveApiBase = (): string => API_BASE;

/** 会话 token 的本地缓存键 */
export const TOKEN_KEY = 'BANK_ANALYSIS_TOKEN';

/** 首页点击「上传流水」后，流水页自动唤起文件选择的一次性标记 */
export const AUTO_UPLOAD_KEY = 'BANK_ANALYSIS_AUTO_UPLOAD';

/**
 * 微信云开发 AnyService 配置（仅保留用于临时联调，默认不启用）。
 *
 * 默认<b>关闭</b>云通道，所有请求直接走 {@link API_BASE}（https 已备案域名）。
 * 需要临时启用时用构建变量打开：TARO_APP_USE_ANY_SERVICE=true。
 */
export const CLOUD_ENV_ID = process.env.TARO_APP_CLOUD_ENV_ID || 'cloud1-d0gwmmq5hb4ea6044';
export const ANY_SERVICE_NAME = process.env.TARO_APP_ANY_SERVICE_NAME || 'admin3';
/** 云开发 AnyService 固定路由标识（腾讯云约定，无需修改，对应请求头 X-WX-SERVICE） */
export const ANY_SERVICE_ROUTE = 'tcbanyservice';
/** AnyService 开关，默认关闭；TARO_APP_USE_ANY_SERVICE=true 可临时启用 */
export const USE_ANY_SERVICE = process.env.TARO_APP_USE_ANY_SERVICE === 'true';

/** 是否真正通过 callContainer 访问：小程序端 + 开关打开 + 两项配置齐全 */
export const canUseAnyService = (): boolean =>
  process.env.TARO_ENV === 'weapp' &&
  USE_ANY_SERVICE &&
  !!CLOUD_ENV_ID &&
  !!ANY_SERVICE_NAME;
