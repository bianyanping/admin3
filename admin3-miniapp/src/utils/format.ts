/**
 * 金额 / 日期格式化工具
 */

/** 千分位金额，保留两位小数 */
export const formatMoney = (value?: number | null): string => {
  const num = Number(value ?? 0);
  return num.toLocaleString('zh-CN', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2
  });
};

/** 带正负号的金额，用于明细 */
export const formatSignedMoney = (value?: number | null): string => {
  const num = Number(value ?? 0);
  const sign = num > 0 ? '+' : num < 0 ? '-' : '';
  return `${sign}${formatMoney(Math.abs(num))}`;
};

/** 大额数字压缩为「万 / 亿」，用于指标卡 */
export const formatShortMoney = (value?: number | null): string => {
  const num = Math.abs(Number(value ?? 0));
  if (num >= 100000000) return `${(num / 100000000).toFixed(2)}亿`;
  if (num >= 10000) return `${(num / 10000).toFixed(1)}万`;
  return num.toLocaleString('zh-CN', { maximumFractionDigits: 0 });
};

/**
 * 金额紧凑展示（保留原值，只改展示）：
 * ≥1 亿用「亿」、≥1 万用「万」，其余仍显示千分位两位小数；带正负号由调用方决定。
 * 用于明细列表、账单卡片等容易被超长数字撑破布局的位置。
 */
export const formatCompactMoney = (value?: number | null): string => {
  const num = Number(value ?? 0);
  const abs = Math.abs(num);
  if (abs >= 100000000) return `${(num / 100000000).toFixed(2)}亿`;
  if (abs >= 10000) return `${(num / 10000).toFixed(2)}万`;
  return formatMoney(num);
};

/** 带正负号的紧凑金额 */
export const formatCompactSignedMoney = (value?: number | null): string => {
  const num = Number(value ?? 0);
  const sign = num > 0 ? '+' : num < 0 ? '-' : '';
  return `${sign}${formatCompactMoney(Math.abs(num))}`;
};

/** YYYY-MM-DD → MM-DD */
export const formatDayLabel = (date?: string | null): string => {
  if (!date) return '';
  return date.length >= 10 ? date.slice(5, 10) : date;
};

/**
 * 上传时间紧凑展示：同年显示「MM-DD HH:mm」，跨年显示「YYYY-MM-DD HH:mm」。
 * 入参兼容后端 `yyyy-MM-dd HH:mm:ss` 与 ISO 格式，无法解析时原样返回。
 */
export const formatUploadTime = (value?: string | null): string => {
  if (!value) return '';
  const match = value.match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})/);
  if (!match) return value;
  const [, year, month, day, hour, minute] = match;
  const currentYear = String(new Date().getFullYear());
  return year === currentYear
    ? `${month}-${day} ${hour}:${minute}`
    : `${year}-${month}-${day} ${hour}:${minute}`;
};

/**
 * 账号展示：完整展示账号本身，不再截断成固定位数，也不再做二次掩码。
 *
 * <p>账单本身已脱敏的账号（如 6228****8954、****8956）原样保留星号，保证星号掩码正常显示；
 * 全角星号统一成半角，空白字符一律去掉，避免数字与星号被空白拆开。
 */
export const displayAccountNo = (accountNo?: string | null): string => {
  if (!accountNo) return '--';
  const value = accountNo.replace(/＊/g, '*').replace(/[\s\u00A0\u3000]+/g, '');
  return value || '--';
};
