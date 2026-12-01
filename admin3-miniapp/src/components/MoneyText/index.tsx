import React from 'react';
import { Text } from '@tarojs/components';
import Taro from '@tarojs/taro';
import { formatCompactMoney, formatCompactSignedMoney, formatMoney } from '@/utils/format';

export interface MoneyTextProps {
  /** 原始金额：只影响展示，数值本身不做任何换算 */
  value?: number | null;
  /** 是否带正负号（净额、明细金额等） */
  signed?: boolean;
  /** 沿用调用处的颜色/字号样式 */
  className?: string;
  /** 展示前缀，如「+」「-」或说明文字 */
  prefix?: string;
}

/**
 * 金额展示：≥1 亿用「亿」、≥1 万用「万」，其余仍为千分位两位小数。
 * 点击弹出完整金额（含原始数字），复制与明细完整值请直接使用原始数值。
 */
const MoneyText: React.FC<MoneyTextProps> = ({ value, signed, className, prefix }) => {
  const text = signed ? formatCompactSignedMoney(value) : formatCompactMoney(value);

  return (
    <Text
      className={className}
      onClick={(event) => {
        // 金额常嵌在可点击卡片/行内，先阻止冒泡，避免同时触发跳转
        event.stopPropagation();
        Taro.showModal({
          title: '完整金额',
          content: `${formatMoney(value)} 元`,
          showCancel: false
        });
      }}
    >
      {prefix ? `${prefix}${text}` : text}
    </Text>
  );
};

export default MoneyText;
