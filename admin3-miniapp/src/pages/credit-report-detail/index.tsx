import React, { useCallback } from 'react';
import { Text, View } from '@tarojs/components';
import Taro, { useDidShow, usePullDownRefresh, useRouter } from '@tarojs/taro';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import { getCreditReportDetail } from '@/services/api';
import type { CreditReportDetail, CreditReportItem } from '@/types';

/** 报告类型：企业 / 个人 */
const reportTypeLabel = (type?: string | null): string =>
  (type || '').toUpperCase() === 'CORP' ? '企业信用报告' : '个人信用报告';

/** 明细类型：与 Web 征信明细表的中文标签保持一致 */
const itemTypeLabel = (type?: string | null): string => {
  switch ((type || '').toUpperCase()) {
    case 'CREDIT_CARD':
      return '信用卡';
    case 'LOAN':
      return '贷款';
    case 'GUARANTEE':
      return '担保';
    case 'CREDIT_LINE':
      return '授信';
    case 'BILL':
      return '票据';
    case 'ORG_QUERY':
      return '机构查询';
    case 'PERSON_QUERY':
      return '个人查询';
    default:
      return type || '--';
  }
};

const formatTime = (value?: string | null): string => {
  if (!value) {
    return '--';
  }
  return value.replace('T', ' ').slice(0, 16);
};

const formatDate = (value?: string | null): string => {
  if (!value) {
    return '--';
  }
  return value.replace('T', ' ').slice(0, 10);
};

/** 金额缺失时统一显示 -- */
const moneyOrDash = (value?: number | null, className?: string) =>
  value === null || value === undefined ? (
    <Text className={className || styles.itemAmount}>--</Text>
  ) : (
    <MoneyText value={value} className={className || styles.itemAmount} />
  );

/**
 * 信用报告明细：概要 + 账户/查询记录。
 * 列表项按 Web 端字段展示 类型、机构、金额、余额、状态，并补充业务种类与逾期信息。
 */
const CreditReportDetailPage: React.FC = () => {
  const router = useRouter();
  const id = Number(router.params?.id || 0);
  const [detail, setDetail] = React.useState<CreditReportDetail | null>(null);
  const [loading, setLoading] = React.useState(true);
  const [error, setError] = React.useState('');

  const loadDetail = useCallback(async () => {
    if (!id) {
      setLoading(false);
      setError('缺少报告编号');
      return;
    }
    setLoading(true);
    setError('');
    try {
      setDetail(await getCreditReportDetail(id));
    } catch (err) {
      console.error('[CreditReportDetail] 加载失败', err);
      setDetail(null);
      const message = (err as Error)?.message || '';
      const status = (err as { statusCode?: number })?.statusCode;
      // 越权/无权限时给中性提示，不暴露报告是否存在
      setError(
        status === 403 || /无权|禁止访问|权限/.test(message)
          ? '暂无查看权限'
          : message || '加载失败，请稍后重试'
      );
    } finally {
      setLoading(false);
    }
  }, [id]);

  useDidShow(() => {
    loadDetail();
  });

  usePullDownRefresh(async () => {
    await loadDetail();
    Taro.stopPullDownRefresh();
  });

  const renderItem = (item: CreditReportItem) => (
    <View key={item.id} className={styles.itemCard}>
      <View className={styles.itemHead}>
        <Text className={styles.itemType}>{itemTypeLabel(item.itemType)}</Text>
        {item.status ? <Text className={styles.itemStatus}>{item.status}</Text> : null}
      </View>

      <Text className={styles.itemOrg}>{item.orgName || '--'}</Text>

      <View className={styles.itemMoneyRow}>
        <View className={styles.itemMoneyCol}>
          <Text className={styles.itemLabel}>金额</Text>
          {moneyOrDash(item.amount)}
        </View>
        <View className={styles.itemMoneyCol}>
          <Text className={styles.itemLabel}>余额/已用</Text>
          {moneyOrDash(item.balance ?? item.usedAmount)}
        </View>
      </View>

      <View className={styles.itemMetaRow}>
        {item.productType ? (
          <Text className={styles.itemMeta}>业务种类 {item.productType}</Text>
        ) : null}
        {item.riskClass ? <Text className={styles.itemMeta}>五级分类 {item.riskClass}</Text> : null}
        {item.openDate || item.queryDate ? (
          <Text className={styles.itemMeta}>
            开立/查询 {formatDate(item.openDate || item.queryDate)}
          </Text>
        ) : null}
        {item.expiryDate || item.closeDate ? (
          <Text className={styles.itemMeta}>
            到期/结清 {formatDate(item.closeDate || item.expiryDate)}
          </Text>
        ) : null}
      </View>

      {item.overdueAmount !== null && item.overdueAmount !== undefined ? (
        <Text className={styles.itemWarn}>
          逾期金额 {item.overdueAmount}
          {item.overdueMonths !== null && item.overdueMonths !== undefined
            ? ` · 逾期 ${item.overdueMonths} 个月`
            : ''}
        </Text>
      ) : null}

      {item.itemType === 'ORG_QUERY' || item.itemType === 'PERSON_QUERY' ? (
        <Text className={styles.itemMeta}>
          {item.queryReason ? `查询原因 ${item.queryReason}` : ''}
          {item.querySubject ? ` · 查询主体 ${item.querySubject}` : ''}
        </Text>
      ) : null}
    </View>
  );

  return (
    <View className={styles.page}>
      {loading ? (
        <Text className={styles.status}>加载中...</Text>
      ) : error ? (
        <View className={styles.status} onClick={loadDetail}>
          <Text className={styles.retry}>{error}，点击重试</Text>
        </View>
      ) : !detail ? (
        <EmptyState text="报告不存在或无权查看" />
      ) : (
        <>
          <View className={styles.summaryCard}>
            <View className={styles.summaryHead}>
              <Text className={styles.name}>{detail.name || '--'}</Text>
              <Text className={styles.typeTag}>{reportTypeLabel(detail.reportType)}</Text>
            </View>
            <Text className={styles.subText}>报告编号 {detail.reportNo || '--'}</Text>
            <Text className={styles.subText}>报告时间 {formatTime(detail.reportTime)}</Text>

            <View className={styles.metricGrid}>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>贷款余额</Text>
                {moneyOrDash(detail.loanBalance, styles.metricValue)}
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>关注类</Text>
                {moneyOrDash(detail.attentionBalance, styles.metricValue)}
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>不良类</Text>
                {moneyOrDash(detail.badBalance, styles.metricValue)}
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>贷款/账户</Text>
                <Text className={styles.metricValue}>{detail.loanCount ?? '--'}</Text>
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>信用卡</Text>
                <Text className={styles.metricValue}>{detail.creditCardCount ?? '--'}</Text>
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricLabel}>对外担保</Text>
                <Text className={styles.metricValue}>{detail.guaranteeForCompanyCount ?? '--'}</Text>
              </View>
            </View>

            {detail.idNo ? (
              <Text className={styles.subText}>证件号 {detail.idNo}</Text>
            ) : null}
            {detail.queryOrg ? (
              <Text className={styles.subText}>查询机构 {detail.queryOrg}</Text>
            ) : null}
          </View>

          <View className={styles.sectionHead}>
            <Text className={styles.sectionTitle}>账户与查询明细</Text>
            <Text className={styles.sectionCount}>{detail.items?.length || 0} 条</Text>
          </View>

          {(detail.items || []).map(renderItem)}

          {!detail.items || detail.items.length === 0 ? (
            <EmptyState text="该报告没有可展示的明细记录" />
          ) : null}
        </>
      )}
    </View>
  );
};

export default CreditReportDetailPage;
