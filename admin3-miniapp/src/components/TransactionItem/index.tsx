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

/** 交易类型尚未识别的取值：解析不到的账单常落成空值或「其他 / 未知」 */
const UNKNOWN_TRADE_TYPES = ['', '其他', '未知', '未知交易', '其他交易'];

/** 备注命中取现关键词即按「取现」展示（与后端取现口径的「取现」一致） */
const CASH_WITHDRAW_WORDS = ['取现', '取款', '现金支取', '支取现金', 'atm取款', 'atm取现'];

/**
 * 明细标题：优先对方户名，其次交易类型（摘要）。
 * 交易类型未识别且备注含取现时按「取现」展示，避免这类记录一律显示「未知交易」。
 */
const resolveTitle = (transaction: Transaction): string => {
  if (transaction.counterpartyName) {
    return transaction.counterpartyName;
  }
  const tradeType = (transaction.summary || '').trim();
  const typeUnknown = UNKNOWN_TRADE_TYPES.includes(tradeType);
  if (typeUnknown) {
    const remark = (transaction.remark || transaction.postscript || transaction.purpose || '')
      .toLowerCase();
    if (CASH_WITHDRAW_WORDS.some((word) => remark.includes(word))) {
      return '取现';
    }
  }
  return tradeType || '未知交易';
};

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
          <Text className={styles.title}>{resolveTitle(transaction)}</Text>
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
