import React from 'react';
import { Text, View } from '@tarojs/components';
import styles from './index.module.scss';
import type { Statement, RiskTagItem } from '@/types';
import { displayAccountNo, formatUploadTime } from '@/utils/format';
import RiskTags from '@/components/RiskTags';
import MoneyText from '@/components/MoneyText';

export interface StatementCardProps {
  statement: Statement;
  /** 户名对应的风险标签，由列表页批量取回后传入 */
  tags?: RiskTagItem[];
  onClick?: (statement: Statement) => void;
  /** 删除入口：传入后在卡片右上角显示「删除」 */
  onDelete?: (statement: Statement) => void;
}

const StatementCard: React.FC<StatementCardProps> = ({ statement, tags, onClick, onDelete }) => (
  <View className={styles.card} onClick={() => onClick?.(statement)}>
    <View className={styles.head}>
      <Text className={styles.bank}>{statement.bankName}</Text>
      <View className={styles.headRight}>
        <Text className={styles.count}>{statement.transactionCount} 笔</Text>
        {onDelete ? (
          <Text
            className={styles.delete}
            onClick={(event) => {
              // 阻止冒泡，避免点删除时同时进入流水详情
              event.stopPropagation();
              onDelete(statement);
            }}
          >
            删除
          </Text>
        ) : null}
      </View>
    </View>

    {/* 上传人标签 + 上传时间：区分本人上传与他人（本组织及下级组织）上传 */}
    <View className={styles.uploaderRow}>
      {statement.isMine ? (
        <Text className={styles.mineTag}>我上传</Text>
      ) : (
        <Text className={styles.otherTag}>
          {statement.uploaderName ? `${statement.uploaderName} 上传` : '其他人上传'}
        </Text>
      )}
      {statement.createTime ? (
        <Text className={styles.uploadTime}>· {formatUploadTime(statement.createTime)}</Text>
      ) : null}
    </View>

    <View className={styles.holderRow}>
      <Text className={styles.holder}>{statement.accountHolder}</Text>
      <RiskTags tags={tags} />
    </View>
    <Text className={styles.account}>{displayAccountNo(statement.accountNo)}</Text>

    <View className={styles.period}>
      <Text className={styles.periodText}>
        {statement.startDate} ~ {statement.endDate}
      </Text>
      <Text className={styles.currency}>{statement.currency}</Text>
    </View>

    <View className={styles.amountRow}>
      <View className={styles.amountItem}>
        <Text className={styles.amountLabel}>收入</Text>
        <MoneyText value={statement.totalIncome} className={styles.income} />
      </View>
      <View className={styles.divider} />
      <View className={styles.amountItem}>
        <Text className={styles.amountLabel}>支出</Text>
        <MoneyText value={statement.totalExpense} className={styles.expense} />
      </View>
    </View>
  </View>
);

export default StatementCard;
