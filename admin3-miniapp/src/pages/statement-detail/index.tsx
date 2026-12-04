import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Input, Picker, Text, View } from '@tarojs/components';
import Taro, { usePullDownRefresh, useReachBottom, useRouter } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import TransactionItem from '@/components/TransactionItem';
import TransactionDetailSheet from '@/components/TransactionDetailSheet';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import { getStatementDetail, getTransactions } from '@/services/api';
import { useAuthStore } from '@/store/auth';
import { useCardCollapse } from '@/hooks/useCardCollapse';
import { useRiskTags } from '@/hooks/useRiskTags';
import RiskTags from '@/components/RiskTags';
import RiskTagSheet, { type RiskSubjectType } from '@/components/RiskTagSheet';
import type { RiskTagItem, Statement, Transaction } from '@/types';
import { maskAccount } from '@/utils/format';

/** 首屏与每次加载条数 */
const PAGE_SIZE = 10;

const DIRECTION_FILTERS = [
  { label: '全部', value: '' },
  { label: '收入', value: '入' },
  { label: '支出', value: '出' }
];

interface FilterOverride {
  direction?: string;
  keyword?: string;
  transDateFrom?: string;
  transDateTo?: string;
  minAmount?: string;
  maxAmount?: string;
}

const StatementDetailPage: React.FC = () => {
  const router = useRouter();
  const statementId = router.params?.id || '';

  const [statement, setStatement] = useState<Statement | null>(null);
  const [list, setList] = useState<Transaction[]>([]);
  const [total, setTotal] = useState(0);
  const [direction, setDirection] = useState('');
  const [keyword, setKeyword] = useState('');
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const [transDateFrom, setTransDateFrom] = useState('');
  const [transDateTo, setTransDateTo] = useState('');
  const [minAmount, setMinAmount] = useState('');
  const [maxAmount, setMaxAmount] = useState('');
  const [loading, setLoading] = useState(false);
  /** 点击明细行打开的完整详情 */
  const [detailTx, setDetailTx] = useState<Transaction | null>(null);
  /** 风险标记弹层目标：交易对手或客户（户名） */
  const [tagTarget, setTagTarget] = useState<{
    subjectType: RiskSubjectType;
    subjectKey: string;
    tags: RiskTagItem[];
  } | null>(null);
  const pageRef = useRef(1);
  const finishedRef = useRef(false);
  const loadingRef = useRef(false);
  const customerTags = useRiskTags('CUSTOMER');
  const counterpartyTags = useRiskTags('COUNTERPARTY');
  /** 汇总卡片折叠状态，按页面记忆 */
  const { isCardCollapsed, toggleCard } = useCardCollapse('statement-detail');
  const profile = useAuthStore((state) => state.profile);
  const permissions = profile?.permissions || [];
  // 与流水页顶部入口保持一致的权限判断
  const canAnalysis =
    permissions.includes('*') || permissions.includes('bankStatement:analysis');
  // 对手标记：对手库 / 资方库维护权限任一即可；客户标记：黑名单库维护权限
  const canTagCounterparty =
    permissions.includes('*') ||
    permissions.includes('risk:counterparty:manage') ||
    permissions.includes('risk:funder:manage');
  const canTagCustomer =
    permissions.includes('*') || permissions.includes('risk:blacklist:manage');

  /** 携带当前流水单户名与账期进入分析页，直接展示该客户的分析结果 */
  const handleAnalysis = () => {
    const holder = statement?.accountHolder;
    if (!holder) {
      Taro.showToast({ title: '缺少户名信息', icon: 'none' });
      return;
    }
    const params = [`holder=${encodeURIComponent(holder)}`];
    if (statement?.startDate) params.push(`startDate=${statement.startDate}`);
    if (statement?.endDate) params.push(`endDate=${statement.endDate}`);
    Taro.navigateTo({ url: `/pages/analysis/index?${params.join('&')}` });
  };

  const fetchList = useCallback(
    async (nextPage: number, reset = false, override: FilterOverride = {}) => {
      if (!statementId || loadingRef.current) return;
      loadingRef.current = true;
      setLoading(true);

      const activeDirection = override.direction !== undefined ? override.direction : direction;
      const activeKeyword = override.keyword !== undefined ? override.keyword : keyword;
      const activeDateFrom =
        override.transDateFrom !== undefined ? override.transDateFrom : transDateFrom;
      const activeDateTo = override.transDateTo !== undefined ? override.transDateTo : transDateTo;
      const activeMinAmount =
        override.minAmount !== undefined ? override.minAmount : minAmount;
      const activeMaxAmount =
        override.maxAmount !== undefined ? override.maxAmount : maxAmount;

      try {
        const result = await getTransactions({
          statementId,
          direction: activeDirection || undefined,
          keyword: activeKeyword.trim() || undefined,
          transDateFrom: activeDateFrom || undefined,
          transDateTo: activeDateTo || undefined,
          minAmount: activeMinAmount || undefined,
          maxAmount: activeMaxAmount || undefined,
          page: nextPage,
          size: PAGE_SIZE
        });
        console.info('[StatementDetail] 明细加载完成', {
          page: nextPage,
          size: result.list.length,
          total: result.total
        });
        setList((prev) => (reset ? result.list : [...prev, ...result.list]));
        setTotal(result.total);
        counterpartyTags.load(result.list.map((item) => item.counterpartyName));
        pageRef.current = nextPage;
        finishedRef.current = result.list.length < PAGE_SIZE;
      } catch (err) {
        console.error('[StatementDetail] 明细加载失败', err);
        Taro.showToast({ title: '加载失败，请重试', icon: 'none' });
      } finally {
        loadingRef.current = false;
        setLoading(false);
      }
    },
    [direction, keyword, transDateFrom, transDateTo, minAmount, maxAmount, statementId]
  );

  useEffect(() => {
    if (!statementId) {
      Taro.showToast({ title: '缺少账单参数', icon: 'none' });
      return;
    }
    getStatementDetail(statementId)
      .then((data) => {
        setStatement(data);
        customerTags.load([data.accountHolder]);
      })
      .catch((err) => console.error('[StatementDetail] 汇总信息加载失败', err));
    fetchList(1, true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [statementId]);

  usePullDownRefresh(async () => {
    await fetchList(1, true);
    Taro.stopPullDownRefresh();
  });

  useReachBottom(() => {
    if (finishedRef.current || loadingRef.current) return;
    fetchList(pageRef.current + 1);
  });

  const handleDirection = (value: string) => {
    setDirection(value);
    fetchList(1, true, { direction: value });
  };

  const handleSearch = () => {
    fetchList(1, true, { keyword });
  };

  /** 已生效的日期/金额条件数量，用于折叠栏提示 */
  const advancedCount = [transDateFrom, transDateTo, minAmount, maxAmount].filter(Boolean).length;

  /** 应用日期与金额区间：任一条件变化都回到第一页 */
  const handleApplyAdvanced = () => {
    if (transDateFrom && transDateTo && transDateFrom > transDateTo) {
      Taro.showToast({ title: '开始日期不能晚于结束日期', icon: 'none' });
      return;
    }
    if (minAmount && maxAmount && Number(minAmount) > Number(maxAmount)) {
      Taro.showToast({ title: '最低金额不能大于最高金额', icon: 'none' });
      return;
    }
    fetchList(1, true, { transDateFrom, transDateTo, minAmount, maxAmount });
  };

  const handleResetAdvanced = () => {
    setTransDateFrom('');
    setTransDateTo('');
    setMinAmount('');
    setMaxAmount('');
    fetchList(1, true, { transDateFrom: '', transDateTo: '', minAmount: '', maxAmount: '' });
  };

  return (
    <View className={styles.page}>
      <View className={styles.summaryCard}>
        <View className={styles.cardHead}>
          <Text className={styles.bank} onClick={() => toggleCard('summary')}>
            {statement?.bankName || '--'}
          </Text>
          {canAnalysis ? (
            <View className={styles.analysisLink} onClick={handleAnalysis}>
              <Text className={styles.analysisLinkText}>收支分析</Text>
            </View>
          ) : null}
        </View>
        {!isCardCollapsed('summary') && (
          <>
            <View className={styles.holderRow}>
              <Text className={styles.holder}>{statement?.accountHolder || '--'}</Text>
              <RiskTags tags={customerTags.tagsFor(statement?.accountHolder)} />
              {canTagCustomer && statement?.accountHolder ? (
                <Text
                  className={styles.tagEntry}
                  onClick={() =>
                    setTagTarget({
                      subjectType: 'CUSTOMER',
                      subjectKey: statement.accountHolder,
                      tags: customerTags.tagsFor(statement.accountHolder)
                    })
                  }
                >
                  {customerTags.tagsFor(statement.accountHolder).length > 0 ? '改标' : '标记'}
                </Text>
              ) : null}
            </View>
            <Text className={styles.account}>{maskAccount(statement?.accountNo)}</Text>
            <View className={styles.periodRow}>
              <Text className={styles.period}>
                {statement?.startDate || '--'} ~ {statement?.endDate || '--'}
              </Text>
              <Text className={styles.count}>{statement?.transactionCount ?? 0} 笔</Text>
            </View>
            <View className={styles.amountRow}>
              <View className={styles.amountItem}>
                <Text className={styles.amountLabel}>总收入</Text>
                <MoneyText value={statement?.totalIncome} className={styles.income} />
              </View>
              <View className={styles.amountLine} />
              <View className={styles.amountItem}>
                <Text className={styles.amountLabel}>总支出</Text>
                <MoneyText value={statement?.totalExpense} className={styles.expense} />
              </View>
            </View>
            <Text className={styles.amountHint}>金额已缩写，点击金额查看完整数字</Text>
          </>
        )}
      </View>

      <View className={styles.filterRow}>
        {DIRECTION_FILTERS.map((item) => (
          <View
            key={item.value || 'all'}
            className={classnames(
              styles.filterItem,
              direction === item.value && styles.filterItemActive
            )}
            onClick={() => handleDirection(item.value)}
          >
            <Text
              className={classnames(
                styles.filterText,
                direction === item.value && styles.filterTextActive
              )}
            >
              {item.label}
            </Text>
          </View>
        ))}
      </View>

      <View className={styles.searchBox}>
        <Input
          className={styles.searchInput}
          value={keyword}
          placeholder="搜索对方户名 / 摘要"
          placeholderClass={styles.placeholder}
          confirmType="search"
          onInput={(event) => setKeyword(event.detail.value)}
          onConfirm={handleSearch}
        />
      </View>

      <View className={styles.advancedBox}>
        <View className={styles.advancedToggle} onClick={() => setAdvancedOpen((prev) => !prev)}>
          <Text className={styles.advancedToggleText}>
            日期 / 金额筛选{advancedCount > 0 ? `（已用 ${advancedCount} 项）` : ''}
          </Text>
          <Text className={styles.advancedToggleAction}>{advancedOpen ? '收起' : '展开'}</Text>
        </View>
        {advancedOpen ? (
          <View className={styles.advancedBody}>
            <View className={styles.rangeRow}>
              <Picker
                mode="date"
                value={transDateFrom || statement?.startDate || ''}
                onChange={(event) => setTransDateFrom(event.detail.value)}
              >
                <View className={styles.rangeField}>
                  <Text className={transDateFrom ? styles.rangeValue : styles.rangePlaceholder}>
                    {transDateFrom || '开始日期'}
                  </Text>
                </View>
              </Picker>
              <Text className={styles.rangeSep}>至</Text>
              <Picker
                mode="date"
                value={transDateTo || statement?.endDate || ''}
                onChange={(event) => setTransDateTo(event.detail.value)}
              >
                <View className={styles.rangeField}>
                  <Text className={transDateTo ? styles.rangeValue : styles.rangePlaceholder}>
                    {transDateTo || '结束日期'}
                  </Text>
                </View>
              </Picker>
            </View>
            <View className={styles.rangeRow}>
              <Input
                className={styles.rangeInput}
                value={minAmount}
                placeholder="最低金额"
                placeholderClass={styles.placeholder}
                onInput={(event) => setMinAmount(event.detail.value)}
              />
              <Text className={styles.rangeSep}>至</Text>
              <Input
                className={styles.rangeInput}
                value={maxAmount}
                placeholder="最高金额"
                placeholderClass={styles.placeholder}
                onInput={(event) => setMaxAmount(event.detail.value)}
              />
            </View>
            <View className={styles.rangeActions}>
              <View className={styles.rangeReset} onClick={handleResetAdvanced}>
                <Text className={styles.rangeResetText}>重置</Text>
              </View>
              <View className={styles.rangeApply} onClick={handleApplyAdvanced}>
                <Text className={styles.rangeApplyText}>应用筛选</Text>
              </View>
            </View>
          </View>
        ) : null}
      </View>

      <View className={styles.listHead}>
        <Text className={styles.listTitle} onClick={() => toggleCard('list')}>
          收支明细
        </Text>
        <Text className={styles.listCount}>
          已加载 {list.length} / 共 {total} 笔
        </Text>
      </View>

      {!isCardCollapsed('list') && (
        <>
      <View className={styles.listCard}>
        {list.length === 0 && !loading ? (
          <EmptyState text="没有符合条件的收支记录" />
        ) : (
          list.map((item) => (
            <TransactionItem
              key={item._id}
              transaction={item}
              tags={counterpartyTags.tagsFor(item.counterpartyName)}
              onOpen={setDetailTx}
              onTag={
                canTagCounterparty && item.counterpartyName
                  ? () =>
                      setTagTarget({
                        subjectType: 'COUNTERPARTY',
                        subjectKey: item.counterpartyName as string,
                        tags: counterpartyTags.tagsFor(item.counterpartyName)
                      })
                  : undefined
              }
            />
          ))
        )}
      </View>

      {loading ? <Text className={styles.loadingText}>加载中...</Text> : null}
      {!loading && list.length > 0 && finishedRef.current ? (
        <Text className={styles.loadingText}>没有更多了</Text>
      ) : null}
        </>
      )}

      {/* 明细详情：完整字段 + 单字段复制 */}
      <TransactionDetailSheet
        visible={detailTx !== null}
        transaction={detailTx}
        onClose={() => setDetailTx(null)}
      />

      {/* 风险标记弹层：对手（黑名单/资方）与客户（黑名单）共用 */}
      <RiskTagSheet
        visible={tagTarget !== null}
        subjectType={tagTarget?.subjectType || 'COUNTERPARTY'}
        subjectKey={tagTarget?.subjectKey || ''}
        tags={tagTarget?.tags || []}
        permissions={permissions}
        onClose={() => setTagTarget(null)}
        onChanged={(next) => {
          if (!tagTarget) {
            return;
          }
          if (tagTarget.subjectType === 'CUSTOMER') {
            customerTags.update(tagTarget.subjectKey, next);
          } else {
            counterpartyTags.update(tagTarget.subjectKey, next);
          }
          setTagTarget({ ...tagTarget, tags: next });
        }}
      />
    </View>
  );
};

export default StatementDetailPage;
