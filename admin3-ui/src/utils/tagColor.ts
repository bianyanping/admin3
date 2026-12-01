/**
 * 风险标签配色：与小程序端 utils/tagColor.ts 保持同一套色值与换算方式，
 * 保证同一标签在 Web 与小程序的徽章颜色一致。
 */

/** 标签色盘：新建标签未指定颜色时，由后端按最不常用优先分配 */
export const TAG_COLOR_PALETTE = [
  '#409eff',
  '#f56c6c',
  '#e6a23c',
  '#67c23a',
  '#8e5cf7',
  '#00b8a9',
  '#eb2f96',
  '#fa8c16',
  '#2f9e44',
  '#4956c7'
] as const;

/** 历史语义色到十六进制色的映射（兼容已落库的旧数据） */
const LEGACY_COLORS: Record<string, string> = {
  danger: '#f56c6c',
  warning: '#e6a23c',
  success: '#67c23a',
  primary: '#409eff',
  info: '#909399'
};

const FALLBACK_COLOR = '#909399';

/** 颜色归一化：合法十六进制原样返回，历史语义色映射，其余回退默认灰 */
export function normalizeTagColor(color?: string | null): string {
  const value = (color || '').trim().toLowerCase();
  if (/^#[0-9a-f]{6}$/.test(value)) {
    return value;
  }
  return LEGACY_COLORS[value] || FALLBACK_COLOR;
}

/** 十六进制色转 rgba，用于生成同色系的浅底与描边 */
export function hexToRgba(hex: string, alpha: number): string {
  const value = normalizeTagColor(hex).slice(1);
  const r = parseInt(value.slice(0, 2), 16);
  const g = parseInt(value.slice(2, 4), 16);
  const b = parseInt(value.slice(4, 6), 16);
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
}

/** 标签徽章内联样式：文字用标签色，底色与描边用同色低透明度 */
export function tagBadgeStyle(color?: string | null) {
  const hex = normalizeTagColor(color);
  return {
    color: hex,
    backgroundColor: hexToRgba(hex, 0.1),
    borderColor: hexToRgba(hex, 0.28)
  };
}
