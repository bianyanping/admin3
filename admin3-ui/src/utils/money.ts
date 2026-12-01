/**
 * 金额展示工具：只影响界面文本，接口数值与导出内容保持原始数字。
 * 规则：|v| >= 1 亿 → 保留两位 + 亿；|v| >= 1 万 → 保留两位 + 万；否则千分位两位小数。
 */

const toNumber = (value: number | string | null | undefined): number => {
  const num = Number(value ?? 0);
  return Number.isFinite(num) ? num : 0;
};

/** 完整金额：千分位 + 两位小数（如 1,234,567.89） */
export const formatMoneyFull = (value: number | string | null | undefined): string =>
  toNumber(value).toLocaleString('zh-CN', {minimumFractionDigits: 2, maximumFractionDigits: 2});

/** 压缩展示：3.45亿 / 1.23万 / 9,999.99 */
export const formatMoney = (value: number | string | null | undefined): string => {
  const num = toNumber(value);
  const abs = Math.abs(num);
  if (abs >= 100000000) return (num / 100000000).toFixed(2) + '亿';
  if (abs >= 10000) return (num / 10000).toFixed(2) + '万';
  return formatMoneyFull(num);
};

/** 带正负号的压缩展示：+1.23万 / -1.23万 / 0.00 */
export const formatSignedMoney = (value: number | string | null | undefined): string => {
  const num = toNumber(value);
  return num > 0 ? '+' + formatMoney(num) : formatMoney(num);
};

/** 悬浮提示文案：完整金额：1,234,567.89 */
export const formatMoneyTitle = (value: number | string | null | undefined): string =>
  `完整金额：${formatMoneyFull(value)}`;
