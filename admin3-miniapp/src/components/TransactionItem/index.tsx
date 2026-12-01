import React from 'react';
import { Text, View } from '@tarojs/components';
import styles from './index.module.scss';
import type { Transaction, RiskTagItem } from '@/types';
import RiskTags from '@/components/RiskTags';
import MoneyText from '@/components/MoneyText';

export interface TransactionItemProps {
  transaction: Transaction;
  /** 对方户名对应的风险标签，由明细页批量取回后传入 */
  tags?: RiskTagItem[];
  /** 传入时显示「标记/改标」入口（有对手库维护权限才传） */
  onTag?: () => void;
  /** 点击整行查看完整明细 */
  onOpen?: (transaction: Transaction) => void;
}

const TransactionItem: React.FC<TransactionItemProps> = ({
  transaction,
  tags,
  onTag,
  onOpen
}) => {
  const isIncome = transaction.amount >= 0;

  return (
    <View
      className={styles.item}
      hoverClass={onOpen ? styles.itemHover : 'none'}
      onClick={onOpen ? () => onOpen(transaction) : undefined}
    >
      <View className={styles.left}>
        <View className={styles.titleRow}>
          <Text className={styles.title}>
            {transaction.counterpartyName || transaction.summary || '未知交易'}
          </Text>
          <RiskTags tags={tags} />
          {onTag ? (
            <Text
              className={styles.tagAction}
              onClick={(event) => {
                // 标记入口不触发行点击
                event.stopPropagation();
                onTag();
              }}
            >
              {tags && tags.length > 0 ? '改标' : '标记'}
            </Text>
          ) : null}
        </View>
        <Text className={styles.meta}>
          {transaction.transDate}
          {transaction.transTime ? ` ${transaction.transTime}` : ''}
          {transaction.summary ? ` · ${transaction.summary}` : ''}
        </Text>
      </View>
      <View className={styles.right}>
        <MoneyText
          signed
          value={transaction.amount}
          className={isIncome ? styles.income : styles.expense}
        />
        <Text className={styles.balance}>
          余额{' '}
          {transaction.balance != null ? (
            <MoneyText value={transaction.balance} />
          ) : (
            '--'
          )}
        </Text>
      </View>
    </View>
  );
};

export default TransactionItem;
