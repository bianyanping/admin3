import React from 'react';
import { ScrollView, Text, View } from '@tarojs/components';
import Taro from '@tarojs/taro';
import styles from './index.module.scss';
import type { Transaction } from '@/types';
import { formatMoney, formatSignedMoney } from '@/utils/format';

export interface TransactionDetailSheetProps {
  visible: boolean;
  transaction: Transaction | null;
  onClose: () => void;
}

interface DetailRow {
  label: string;
  value?: string;
  /** 复制用原始值：金额类字段不能复制带「万/亿」的展示文本 */
  copyValue?: string;
}

/** 明细详情弹层：展示全部字段，长文本可单独复制 */
const TransactionDetailSheet: React.FC<TransactionDetailSheetProps> = ({
  visible,
  transaction,
  onClose
}) => {
  if (!visible || !transaction) {
    return null;
  }
  const time =
    transaction.transDateTime ||
    [transaction.transDate, transaction.transTime].filter(Boolean).join(' ');
  const rows: DetailRow[] = [
    { label: '交易时间', value: time },
    { label: '方向', value: transaction.direction === '入' ? '收入（入）' : '支出（出）' },
    {
      label: '金额',
      value: `${formatSignedMoney(transaction.amount)} 元`,
      copyValue: String(transaction.amount)
    },
    {
      label: '余额',
      value: transaction.balance != null ? `${formatMoney(transaction.balance)} 元` : undefined,
      copyValue: transaction.balance != null ? String(transaction.balance) : undefined
    },
    { label: '对方户名', value: transaction.counterpartyName },
    { label: '对方账号', value: transaction.counterpartyAccount },
    { label: '摘要', value: transaction.summary },
    { label: '用途', value: transaction.purpose },
    { label: '附言', value: transaction.postscript },
    { label: '渠道', value: transaction.channel },
    { label: '备注', value: transaction.remark },
    { label: '序号', value: transaction.seqNo != null ? String(transaction.seqNo) : undefined }
  ];

  const handleCopy = (label: string, value: string) => {
    Taro.setClipboardData({ data: value })
      .then(() => Taro.showToast({ title: `${label}已复制`, icon: 'none' }))
      .catch(() => Taro.showToast({ title: '复制失败', icon: 'none' }));
  };

  return (
    <View className={styles.mask} onClick={onClose}>
      <View className={styles.sheet} onClick={(event) => event.stopPropagation()}>
        <View className={styles.head}>
          <Text className={styles.title}>明细详情</Text>
          <Text className={styles.close} onClick={onClose}>
            关闭
          </Text>
        </View>
        <ScrollView className={styles.body} scrollY>
          {rows.map((row) =>
            row.value ? (
              <View className={styles.row} key={row.label}>
                <Text className={styles.label}>{row.label}</Text>
                <View className={styles.valueBox}>
                  <Text className={styles.value} userSelect>
                    {row.value}
                  </Text>
                  <Text
                    className={styles.copy}
                    onClick={() => handleCopy(row.label, row.copyValue ?? (row.value as string))}
                  >
                    复制
                  </Text>
                </View>
              </View>
            ) : null
          )}
          {transaction.amountSignExplicit === false ? (
            <Text className={styles.note}>金额由余额勾稽推算，仅供参考</Text>
          ) : null}
        </ScrollView>
      </View>
    </View>
  );
};

export default TransactionDetailSheet;
