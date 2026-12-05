import React, { useCallback, useRef, useState } from 'react';
import { Input, Text, View } from '@tarojs/components';
import Taro, { useDidShow, usePullDownRefresh, useReachBottom } from '@tarojs/taro';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import { getCreditReports } from '@/services/api';
import type { CreditReportRow } from '@/types';

const PAGE_SIZE = 10;

/** 报告类型：企业 / 个人，与 Web 端展示一致 */
const reportTypeLabel = (type?: string | null): string =>
  (type || '').toUpperCase() === 'CORP' ? '企业综合信息' : '个人综合信息';

/** 报告时间/AI 返回可能是 ISO 或「yyyy-MM-dd HH:mm:ss」，统一展示到分钟 */
const formatTime = (value?: string | null): string => {
  if (!value) {
    return '--';
  }
  return value.replace('T', ' ').slice(0, 16);
};

/**
 * 信用报告列表：展示上传主体的报告概要（主体、报告时间、贷款余额等），
 * 点击进入明细页查看账户/查询记录。
 */
const CreditReportsPage: React.FC = () => {
  const [keyword, setKeyword] = useState('');
  const [list, setList] = useState<CreditReportRow[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [permissionDenied, setPermissionDenied] = useState(false);
  const pageRef = useRef(1);
  const finishedRef = useRef(false);
  const loadingRef = useRef(false);

  const fetchList = useCallback(
    async (page: number, reset = false, name = keyword) => {
      if (loadingRef.current) return;
      loadingRef.current = true;
      setLoading(true);
      try {
        const result = await getCreditReports({
          name: name.trim() || undefined,
          page,
          size: PAGE_SIZE
        });
        setPermissionDenied(false);
        setList((prev) => (reset ? result.list : [...prev, ...result.list]));
        setTotal(result.total);
        pageRef.current = page;
        finishedRef.current = result.list.length < PAGE_SIZE;
      } catch (err) {
        console.error('[CreditReports] 列表加载失败', err);
        const message = (err as Error)?.message || '';
        const status = (err as { statusCode?: number })?.statusCode;
        // 组织隔离/权限不足时给中性提示，不回显后端细节
        if (status === 403 || /无权|禁止访问|权限/.test(message)) {
          setPermissionDenied(true);
          setList([]);
          setTotal(0);
          Taro.showToast({ title: '暂无查看权限', icon: 'none' });
        } else {
          Taro.showToast({ title: message || '加载失败，请重试', icon: 'none' });
        }
      } finally {
        loadingRef.current = false;
        setLoading(false);
      }
    },
    [keyword]
  );

  // 首次进入与上传完成返回时都刷新，确保新报告立即可见
  useDidShow(() => {
    fetchList(1, true);
  });

  usePullDownRefresh(async () => {
    await fetchList(1, true);
    Taro.stopPullDownRefresh();
  });

  useReachBottom(() => {
    if (finishedRef.current || loadingRef.current) return;
    fetchList(pageRef.current + 1);
  });

  const handleSearch = () => {
    fetchList(1, true, keyword);
  };

  const openDetail = (row: CreditReportRow) => {
    Taro.navigateTo({ url: `/pages/credit-report-detail/index?id=${row.id}` });
  };

  return (
    <View className={styles.page}>
      <View className={styles.toolbar}>
        <View className={styles.searchBox}>
          <Text className={styles.searchIcon}>⌕</Text>
          <Input
            className={styles.searchInput}
            value={keyword}
            placeholder="搜索姓名或企业名称"
            placeholderClass={styles.placeholder}
            confirmType="search"
            onInput={(event) => setKeyword(event.detail.value)}
            onConfirm={handleSearch}
          />
        </View>
        <View className={styles.searchBtn} onClick={handleSearch}>
          <Text className={styles.searchBtnText}>搜索</Text>
        </View>
      </View>

      <View className={styles.summary}>
        <Text className={styles.summaryText}>共 {total} 份综合信息</Text>
      </View>

      <View className={styles.list}>
        {list.map((row) => (
          <View key={row.id} className={styles.card} onClick={() => openDetail(row)}>
            <View className={styles.cardHead}>
              <View className={styles.titleWrap}>
                <Text className={styles.name}>{row.name || '--'}</Text>
                <Text
                  className={styles.typeTag}
                >
                  {reportTypeLabel(row.reportType)}
                </Text>
              </View>
              <Text className={styles.arrow}>›</Text>
            </View>

            <View className={styles.balanceRow}>
              <Text className={styles.balanceLabel}>贷款余额</Text>
              {row.loanBalance === null || row.loanBalance === undefined ? (
                <Text className={styles.balanceValue}>--</Text>
              ) : (
                <MoneyText value={row.loanBalance} className={styles.balanceValue} />
              )}
            </View>

            <View className={styles.metaRow}>
              <Text className={styles.metaText}>报告时间 {formatTime(row.reportTime)}</Text>
              <Text className={styles.metaText}>
                贷款/账户 {row.loanCount ?? '--'} · 信用卡 {row.creditCardCount ?? '--'}
              </Text>
            </View>

            {(row.attentionBalance !== null && row.attentionBalance !== undefined) ||
            (row.badBalance !== null && row.badBalance !== undefined) ? (
              <View className={styles.metaRow}>
                <Text className={styles.warnText}>
                  关注类 {row.attentionBalance ?? '--'} / 不良类 {row.badBalance ?? '--'}
                </Text>
              </View>
            ) : null}
          </View>
        ))}
      </View>

      {!loading && list.length === 0 ? (
        <EmptyState
          text={permissionDenied ? '暂无查看权限' : '暂无综合信息，上传报告后这里会自动展示'}
        />
      ) : null}
      {loading ? <Text className={styles.loadingText}>加载中...</Text> : null}
      {!loading && list.length > 0 && finishedRef.current ? (
        <Text className={styles.loadingText}>没有更多了</Text>
      ) : null}
    </View>
  );
};

export default CreditReportsPage;
