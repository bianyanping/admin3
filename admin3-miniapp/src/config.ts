/**
 * 小程序网络配置
 *
 * 只有两种运行模式，由构建时注入的 base URL 决定（见 config/index.ts）：
 *   - 远程域名直连：正式构建（npm run build:weapp）→ https://yhzdls.site
 *   - 本地调试：开发构建（npm run dev:weapp）→ http://127.0.0.1:80
 *
 * 本地调试需在微信开发者工具「详情 → 本地设置」勾选「不校验合法域名、web-view（业务域名）、TLS 版本以及 HTTPS 证书」。
 *
 * 任意构建都可用构建变量临时切换地址（优先级最高）：
 *   TARO_APP_API_BASE=http://192.168.1.10:80 npm run dev:weapp
 *
 * 所有 HTTP 请求（wx.request / H5 fetch）与文件上传（wx.uploadFile）都基于该地址。
 */
/** 按构建模式注入的默认地址：开发构建为本机后端，正式构建为线上域名 */
const DEFAULT_API_BASE = process.env.TARO_APP_DEFAULT_API_BASE || '';

/** 显式覆盖（构建时 TARO_APP_API_BASE），优先级最高 */
const API_BASE_OVERRIDE = process.env.TARO_APP_API_BASE || '';

/** 实际使用的基础地址：显式覆盖 > 构建模式默认地址 */
export const API_BASE = API_BASE_OVERRIDE || DEFAULT_API_BASE;

/** 统一出口：请求与上传都通过它取 base URL */
export const resolveApiBase = (): string => API_BASE;

/** 会话 token 的本地缓存键 */
export const TOKEN_KEY = 'BANK_ANALYSIS_TOKEN';

/** 首页点击「上传流水」后，流水页自动唤起文件选择的一次性标记 */
export const AUTO_UPLOAD_KEY = 'BANK_ANALYSIS_AUTO_UPLOAD';
