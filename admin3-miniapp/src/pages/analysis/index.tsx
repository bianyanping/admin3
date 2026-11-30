import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Picker, ScrollView, Text, View } from '@tarojs/components';
import Taro, { usePullDownRefresh, useRouter } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import RiskTags from '@/components/RiskTags';
import RiskTagSheet, { type RiskSubjectType } from '@/components/RiskTagSheet';
import {
  getAccountHolders,
  getCounterpartyDetail,
  getCounterpartyAnalysis,
  getHolderAnalysis,
  getKeywordAnalysis,
  getRiskAlertSummary
} from '@/services/api';
import { useRiskTags } from '@/hooks/useRiskTags';
import { useAuthStore } from '@/store/auth';
import type {
  AccountHolderOption,
  CounterpartyAnalysis,
  CounterpartyDetail,
  HolderAnalysis,
  KeywordAnalysisResult,
  KeywordGroupResult,
  KeywordMonthRow,
  RiskAlertSummary,
  RiskTagItem
} from '@/types';
import {
  formatCompactMoney,
  formatCompactSignedMoney,
  formatMoney,
  formatShortMoney,
  formatSignedMoney,
  maskAccount
} from '@/utils/format';

/** 往来对手默认展示条数，超出后折叠 */
const CP_PREVIEW_SIZE = 8;
/** 关键词明细首屏条数，点「加载更多」每次追加同等数量 */
const KW_DETAIL_PAGE_SIZE = 20;
/** 单个对手逐笔明细最多展示条数 */
const CP_DETAIL_LIMIT = 30;

const moneyOrDash = (value?: number | null): string =>
  value === null || value === undefined ? '--' : formatMoney(value);

const directionLabel = (direction: string): string =>
  direction === 'IN' ? '仅收入' : direction === 'OUT' ? '仅支出' : '全部';

const fieldsLabel = (fields: string): string =>
  (fields || '')
    .split(',')
    .map((field) => field.trim())
    .filter(Boolean)
    .map((field) => {
      const key = field.toLowerCase();
      return key === 'remark' ? '备注' : key === 'summary' ? '摘要' : field;
    })
    .join('+') || '--';

const keywordMonthAmount = (row: KeywordMonthRow, keyword: string): number =>
  row.keywordStats.find((stat) => stat.keyword === keyword)?.amount || 0;

const keywordMonthCount = (row: KeywordMonthRow, keyword: string): number =>
  row.keywordStats.find((stat) => stat.keyword === keyword)?.count || 0;

/**
 * 流水单分析：按户名汇总所有账户的总入账/总出款、逐月收支、账户概览、往来对手与关键词命中。
 * 统计口径、模块层次与 Web 端「流水单分析」一致，共用 /bank-statements 与 /keyword-groups 分析接口。
 */
const AnalysisPage: React.FC = () => {
  const [holders, setHolders] = useState<AccountHolderOption[]>([]);
  const [holderIndex, setHolderIndex] = useState(0);
  const [analysis, setAnalysis] = useState<HolderAnalysis | null>(null);
  const [counterparties, setCounterparties] = useState<CounterpartyAnalysis | null>(null);
  const [cpLoading, setCpLoading] = useState(false);
  const [keyword, setKeyword] = useState<KeywordAnalysisResult | null>(null);
  const [kwLoading, setKwLoading] = useState(false);
  const [risk, setRisk] = useState<RiskAlertSummary | null>(null);
  const [riskLoading, setRiskLoading] = useState(false);
  const [riskError, setRiskError] = useState(false);
  const [riskExpanded, setRiskExpanded] = useState(false);
  const [expandedAccount, setExpandedAccount] = useState('');
  const [expandedCp, setExpandedCp] = useState('');
  const [cpDetailMap, setCpDetailMap] = useState<Record<string, CounterpartyDetail>>({});
  const [cpDetailLoading, setCpDetailLoading] = useState('');
  const [showAllCp, setShowAllCp] = useState(false);
  const [kwLimits, setKwLimits] = useState<Record<number, number>>({});
  const [loading, setLoading] = useState(false);
  /** 风险标记弹层目标：客户（户名）或往来对手 */
  const [tagTarget, setTagTarget] = useState<{
    subjectType: RiskSubjectType;
    subjectKey: string;
    tags: RiskTagItem[];
  } | null>(null);
  const counterpartyTags = useRiskTags('COUNTERPARTY');
  const customerTags = useRiskTags('CUSTOMER');
  const profile = useAuthStore((state) => state.profile);
  const permissions = profile?.permissions || [];
  const canTagCounterparty =
    permissions.includes('*') ||
    permissions.includes('risk:counterparty:manage') ||
    permissions.includes('risk:funder:manage');
  const canTagCustomer =
    permissions.includes('*') || permissions.includes('risk:blacklist:manage');
  const router = useRouter();
  /** 从流水明细页带入的户名：进入后直接分析该客户，无需再次选择 */
  const requestedHolderRef = useRef(
    (() => {
      const raw = router.params?.holder || '';
      if (!raw) return '';
      try {
        return decodeURIComponent(raw);
      } catch {
        return raw;
      }
    })()
  );

  const currentHolder = holders[holderIndex]?.accountHolder || '';

  // 当前客户的风险标签（黑名单客户）：切换客户时批量取回
  useEffect(() => {
    if (currentHolder) {
      customerTags.load([currentHolder]);
    }
  }, [currentHolder, customerTags.load]);

  /** 风险警示：当前客户范围内命中资方库 / 黑名单的汇总 */
  const loadRiskAlerts = useCallback(async (holder: string) => {
    if (!holder) {
      setRisk(null);
      setRiskError(false);
      setRiskLoading(false);
      return;
    }
    setRiskLoading(true);
    setRiskError(false);
    try {
      const summary = await getRiskAlertSummary(holder);
      setRisk(summary);
    } catch (err) {
      // 风险警示依赖查看权限，失败时不阻塞主分析内容，但要和「0 命中」区分开
      console.error('[Analysis] 风险警示加载失败', err);
      setRisk(null);
      setRiskError(true);
    } finally {
      setRiskLoading(false);
    }
  }, []);

  const loadCounterparties = useCallback(async (holder: string) => {
    if (!holder) {
      setCounterparties(null);
      return;
    }
    setCpLoading(true);
    try {
      const data = await getCounterpartyAnalysis(holder);
      setCounterparties(data);
      counterpartyTags.load(data.items.map((item) => item.displayName));
    } catch (err) {
      // 往来对手依赖分析权限，失败时不阻塞主分析内容
      console.error('[Analysis] 往来对手加载失败', err);
      setCounterparties(null);
    } finally {
      setCpLoading(false);
    }
  }, [counterpartyTags.load]);

  /** 关键词命中分析：命中笔数/命中率/金额均按全量命中，明细按分页展示 */
  const loadKeywordAnalysis = useCallback(async (holder: string) => {
    if (!holder) {
      setKeyword(null);
      return;
    }
    setKwLoading(true);
    try {
      const data = await getKeywordAnalysis(holder);
      setKeyword(data);
      const names = data.groups.flatMap((group) =>
        group.details.map((row) => row.counterpartyName)
      );
      counterpartyTags.load(names);
    } catch (err) {
      console.error('[Analysis] 关键词分析加载失败', err);
      setKeyword(null);
    } finally {
      setKwLoading(false);
    }
  }, [counterpartyTags.load]);

  const loadAnalysis = useCallback(
    async (holder: string) => {
      if (!holder) {
        setAnalysis(null);
        setCounterparties(null);
        setKeyword(null);
        setRisk(null);
        return;
      }
      setLoading(true);
      setExpandedAccount('');
      setExpandedCp('');
      setCpDetailMap({});
      setShowAllCp(false);
      setRiskExpanded(false);
      setKwLimits({});
      try {
        const data = await getHolderAnalysis(holder);
        setAnalysis(data);
        console.info('[Analysis] 户名分析加载完成', {
          holder,
          accounts: data?.accounts.length || 0,
          months: data?.monthly.length || 0
        });
      } catch (err) {
        console.error('[Analysis] 户名分析加载失败', err);
        setAnalysis(null);
        Taro.showToast({ title: (err as Error).message || '加载失败', icon: 'none' });
      } finally {
        setLoading(false);
      }
      loadCounterparties(holder);
      loadKeywordAnalysis(holder);
      loadRiskAlerts(holder);
    },
    [loadCounterparties, loadKeywordAnalysis, loadRiskAlerts]
  );

  const loadHolders = useCallback(
    async (preferred?: string) => {
      setLoading(true);
      try {
        let list = await getAccountHolders();
        // 指定户名不在可选列表中（如权限或数据范围差异）时，仍按该户名直接分析
        if (preferred && !list.some((item) => item.accountHolder === preferred)) {
          list = [{ accountHolder: preferred, accountCount: 0, statementCount: 0 }, ...list];
        }
        setHolders(list);
        if (list.length === 0) {
          setAnalysis(null);
          setCounterparties(null);
          setKeyword(null);
          setRisk(null);
          return;
        }
        const index = preferred
          ? Math.max(list.findIndex((item) => item.accountHolder === preferred), 0)
          : 0;
        setHolderIndex(index);
        await loadAnalysis(list[index].accountHolder);
      } catch (err) {
        console.error('[Analysis] 户名列表加载失败', err);
        Taro.showToast({ title: (err as Error).message || '加载失败', icon: 'none' });
      } finally {
        setLoading(false);
      }
    },
    [loadAnalysis]
  );

  useEffect(() => {
    loadHolders(requestedHolderRef.current || undefined);
  }, [loadHolders]);

  usePullDownRefresh(async () => {
    await loadHolders(currentHolder);
    Taro.stopPullDownRefresh();
  });

  const handleHolderChange = (index: number) => {
    setHolderIndex(index);
    loadAnalysis(holders[index]?.accountHolder || '');
  };

  const toggleAccount = (key: string) => {
    setExpandedAccount((prev) => (prev === key ? '' : key));
  };

  /** 展开对手逐笔明细：首次展开时按当前客户范围拉取 */
  const toggleCounterparty = async (name: string) => {
    if (expandedCp === name) {
      setExpandedCp('');
      return;
    }
    setExpandedCp(name);
    if (cpDetailMap[name]) return;
    setCpDetailLoading(name);
    try {
      const detail = await getCounterpartyDetail(name, currentHolder || undefined);
      setCpDetailMap((prev) => ({ ...prev, [name]: detail }));
    } catch (err) {
      console.error('[Analysis] 对手逐笔明细加载失败', err);
      Taro.showToast({ title: '逐笔明细加载失败', icon: 'none' });
    } finally {
      setCpDetailLoading('');
    }
  };

  /** 月度收支柱状图：取最近 12 个月，按最大值归一化柱高 */
  const monthlyChart = useMemo(() => {
    const rows = (analysis?.monthly || []).slice(-12);
    const max = rows.reduce((acc, item) => Math.max(acc, item.income, item.expense), 1);
    return rows.map((item) => ({
      month: item.month,
      label: item.month.length >= 7 ? item.month.slice(2) : item.month,
      incomeHeight: Math.max(Math.round((item.income / max) * 120), item.income > 0 ? 6 : 2),
      expenseHeight: Math.max(Math.round((item.expense / max) * 120), item.expense > 0 ? 6 : 2)
    }));
  }, [analysis]);

  const kwPageRows = (group: KeywordGroupResult) =>
    group.details.slice(0, kwLimits[group.groupId] || KW_DETAIL_PAGE_SIZE);

  const renderAccountExpand = (key: string) => {
    const account = analysis?.accounts.find(
      (item) => `${item.bankCode}-${item.accountNo}` === key
    );
    const overview = account?.overview;
    const interestTotal =
      (overview?.interests.length || 0) + (overview?.interestExpenses.length || 0);

    return (
      <View className={styles.accountExpand}>
        <View className={styles.expandBlock}>
          <Text className={styles.expandTitle}>计算口径</Text>
          <Text className={styles.expandText}>{overview?.rangeBasis || '无余额数据'}</Text>
          {overview?.balanceAvailable ? (
            <Text className={styles.expandText}>
              统计区间 {overview.statStart || '--'} ~ {overview.statEnd || '--'}，共{' '}
              {overview.statDays} 天
            </Text>
          ) : null}
          {overview?.note ? <Text className={styles.expandText}>{overview.note}</Text> : null}
        </View>

        {overview?.balanceAvailable && overview.maxBalanceTxn ? (
          <View className={styles.expandBlock}>
            <Text className={styles.expandTitle}>最高余额对应交易</Text>
            <Text className={styles.expandText}>
              {overview.maxBalanceTxn.transDate || '--'} ·{' '}
              {overview.maxBalanceTxn.counterpartyName || '--'}
            </Text>
            <Text className={styles.expandText}>
              {overview.maxBalanceTxn.direction === '入' ? '收入 ' : '支出 '}
              {formatMoney(overview.maxBalanceTxn.amount)}
            </Text>
            <Text className={styles.expandText}>{overview.maxBalanceTxn.summary || '--'}</Text>
            {overview.maxBalanceTxn.remark ? (
              <Text className={styles.expandText}>备注：{overview.maxBalanceTxn.remark}</Text>
            ) : null}
          </View>
        ) : null}

        <View className={styles.expandBlock}>
          <Text className={styles.expandTitle}>利息明细</Text>
          {overview ? (
            <Text className={styles.expandText}>
              收入 {overview.interestCount} 笔 / {formatMoney(overview.interestTotal)}
              {overview.interestExpenseCount > 0
                ? ` · 支出 ${overview.interestExpenseCount} 笔 / ${formatMoney(
                    overview.interestExpenseTotal
                  )}`
                : ''}
            </Text>
          ) : null}
          {interestTotal === 0 ? (
            <Text className={styles.expandText}>无利息记录</Text>
          ) : (
            <>
              {(overview?.interests || []).map((item) => (
                <View key={`in-${item.transactionId}`} className={styles.interestItem}>
                  <Text className={styles.interestDate}>{item.transDate || '--'}</Text>
                  <Text className={styles.interestName}>
                    {item.counterpartyName || '--'} · {item.summary || '--'}
                  </Text>
                  <Text className={styles.interestAmountIncome}>+{formatMoney(item.amount)}</Text>
                </View>
              ))}
              {(overview?.interestExpenses || []).map((item) => (
                <View key={`out-${item.transactionId}`} className={styles.interestItem}>
                  <Text className={styles.interestDate}>{item.transDate || '--'}</Text>
                  <Text className={styles.interestName}>
                    {item.counterpartyName || '--'} · {item.summary || '--'}
                  </Text>
                  <Text className={styles.interestAmountExpense}>
                    -{formatMoney(item.amount)}
                  </Text>
                </View>
              ))}
            </>
          )}
        </View>
      </View>
    );
  };

  const renderRiskAlerts = () => {
    if (!currentHolder) return null;

    const holderTagNames = (risk?.holderTags || []).map((tag) => tag.name).join(' / ');
    // 户名自身被标记：独立提示，不计入往来对象匹配
    const holderBar = holderTagNames ? (
      <View className={classnames(styles.riskBar, styles.riskBarHolder)}>
        <Text className={classnames(styles.riskIcon, styles.riskIconDanger)}>!</Text>
        <Text className={styles.riskText}>
          当前户名已被标记为重点关注对象：{holderTagNames}（户名自身标记，不计入往来对象匹配）
        </Text>
      </View>
    ) : null;

    // 请求失败：明确提示，不能当作 0 匹配
    if (riskError) {
      return (
        <View className={styles.riskCard}>
          {holderBar}
          <View className={classnames(styles.riskBar, styles.riskBarError)}>
            <Text className={classnames(styles.riskIcon, styles.riskIconWarn)}>!</Text>
            <Text className={styles.riskText}>关注提醒加载失败，请检查网络或查看权限</Text>
            <Text className={styles.riskToggle} onClick={() => loadRiskAlerts(currentHolder)}>
              重试
            </Text>
          </View>
        </View>
      );
    }

    // 加载中
    if (riskLoading) {
      return (
        <View className={styles.riskCard}>
          {holderBar}
          <View className={classnames(styles.riskBar, styles.riskBarLoading)}>
            <Text className={styles.riskText}>关注提醒加载中…</Text>
          </View>
        </View>
      );
    }

    // 真实 0 匹配：区块保留并明确提示
    if (!risk || risk.totalCount === 0) {
      return (
        <View className={styles.riskCard}>
          {holderBar}
          <View className={classnames(styles.riskBar, styles.riskBarEmpty)}>
            <Text className={classnames(styles.riskIcon, styles.riskIconOk)}>✓</Text>
            <Text className={styles.riskText}>
              未匹配标记名单 · 匹配 0 笔 / 0 个往来对象 / 0 元
            </Text>
          </View>
        </View>
      );
    }

    return (
      <View className={styles.riskCard}>
        {holderBar}
        <View className={styles.riskBar} onClick={() => setRiskExpanded((prev) => !prev)}>
          <Text className={styles.riskIcon}>!</Text>
          <Text className={styles.riskText}>
            关注往来 {risk.totalCount} 笔，涉及 {risk.targetCount} 个往来对象，合计{' '}
            {formatMoney(risk.totalAmount)} 元
          </Text>
          <Text className={styles.riskToggle}>{riskExpanded ? '收起' : '展开'}</Text>
        </View>

        {riskExpanded ? (
          <View className={styles.riskList}>
            {risk.groups.map((group) => (
              <View
                key={`${group.library}-${group.targetName}`}
                className={styles.riskGroup}
              >
                <View className={styles.riskGroupHead}>
                  <Text className={styles.riskGroupName}>{group.targetName}</Text>
                  <Text
                    className={classnames(
                      styles.riskGroupTag,
                      group.library !== 'FUNDER' && styles.riskGroupTagDanger
                    )}
                  >
                    {group.libraryLabel}
                  </Text>
                  {group.matchType === 'NAME_ACCOUNT' ? (
                    <Text className={styles.riskGroupTag}>名称+卡号</Text>
                  ) : null}
                </View>
                <Text className={styles.riskGroupSub}>
                  {group.count} 笔 · 合计 {formatMoney(group.totalAmount)} 元
                </Text>
                {group.rows.map((row) => (
                  <View
                    key={`${row.transactionId ?? row.transDate ?? ''}-${row.amount ?? ''}`}
                    className={styles.riskRow}
                  >
                    <View className={styles.riskRowTop}>
                      <Text className={styles.riskRowDate}>{row.transDate || '--'}</Text>
                      <Text
                        className={row.direction === '入' ? styles.cellIncome : styles.cellExpense}
                      >
                        {row.direction === '入' ? '收入' : row.direction === '出' ? '支出' : '--'}{' '}
                        {formatMoney(row.amount)}
                      </Text>
                    </View>
                    <Text className={styles.riskRowSub}>{row.hint || '匹配标记名单'}</Text>
                  </View>
                ))}
                {group.rowsTruncated ? (
                  <Text className={styles.riskMore}>
                    仅展示最近 {group.rows.length} 笔，笔数与金额按全量统计
                  </Text>
                ) : null}
              </View>
            ))}
          </View>
        ) : null}
      </View>
    );
  };

  const renderCounterparties = () => {
    if (!counterparties) {
      return (
        <Text className={styles.cpEmpty}>{cpLoading ? '加载中...' : '暂无往来对象数据'}</Text>
      );
    }
    const items = showAllCp
      ? counterparties.items
      : counterparties.items.slice(0, CP_PREVIEW_SIZE);
    return (
      <>
        <View className={styles.cpStats}>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>收入</Text>
            <Text className={styles.cellIncome}>{formatMoney(counterparties.totalIncome)}</Text>
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>支出</Text>
            <Text className={styles.cellExpense}>{formatMoney(counterparties.totalExpense)}</Text>
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>本人账户互转</Text>
            <Text className={styles.cpValue}>
              {counterparties.selfTransferCount} 笔 /{' '}
              {formatShortMoney(counterparties.selfTransferAmount)}
            </Text>
          </View>
        </View>
        <Text className={styles.cpMeta}>
          空户名排除 {counterparties.excludedBlankCount} 笔 · 仅列出同时有收入和支出的往来对象
        </Text>

        {counterparties.items.length === 0 ? (
          <EmptyState text="暂无同时存在收入与支出的往来对象" />
        ) : (
          <>
            {items.map((row) => {
              const detail = cpDetailMap[row.displayName];
              const expanded = expandedCp === row.displayName;
              return (
                <View key={row.name} className={styles.cpItem}>
                  <View className={styles.cpHead}>
                    <Text className={styles.cpName}>{row.displayName}</Text>
                    <RiskTags tags={counterpartyTags.tagsFor(row.displayName)} />
                    {canTagCounterparty ? (
                      <Text
                        className={styles.cpTagAction}
                        onClick={() =>
                          setTagTarget({
                            subjectType: 'COUNTERPARTY',
                            subjectKey: row.displayName,
                            tags: counterpartyTags.tagsFor(row.displayName)
                          })
                        }
                      >
                        {counterpartyTags.tagsFor(row.displayName).length > 0 ? '改标' : '标记'}
                      </Text>
                    ) : null}
                    {row.selfTransferCount > 0 ? (
                      <Text className={styles.cpTag}>本人互转</Text>
                    ) : null}
                  </View>
                  <View className={styles.cpFlow}>
                    <View className={styles.cpCell}>
                      <Text className={styles.cellLabel}>收入</Text>
                      <Text className={styles.cellIncome}>{formatMoney(row.incomeTotal)}</Text>
                      <Text className={styles.cpCount}>{row.incomeCount} 笔</Text>
                    </View>
                    <View className={styles.cpCell}>
                      <Text className={styles.cellLabel}>支出</Text>
                      <Text className={styles.cellExpense}>{formatMoney(row.expenseTotal)}</Text>
                      <Text className={styles.cpCount}>{row.expenseCount} 笔</Text>
                    </View>
                  </View>
                  <View className={styles.cpFoot}>
                    <Text className={styles.cpFootText}>
                      净额{' '}
                      <Text
                        className={row.netAmount >= 0 ? styles.cellIncome : styles.cellExpense}
                      >
                        {formatSignedMoney(row.netAmount)}
                      </Text>
                    </Text>
                    <Text className={styles.cpFootText}>最近 {row.lastDate || '--'}</Text>
                    <Text className={styles.cpFootText}>{row.accountCount} 个账户</Text>
                  </View>

                  <View
                    className={styles.cpDetailToggle}
                    onClick={() => toggleCounterparty(row.displayName)}
                  >
                    <Text className={styles.cpDetailToggleText}>
                      {expanded ? '收起逐笔明细' : '查看逐笔明细'}
                    </Text>
                  </View>

                  {expanded ? (
                    <View className={styles.cpDetailBox}>
                      {cpDetailLoading === row.displayName ? (
                        <Text className={styles.loading}>加载中...</Text>
                      ) : !detail || detail.items.length === 0 ? (
                        <Text className={styles.cpEmpty}>无符合条件的往来明细</Text>
                      ) : (
                        <>
                          {detail.items.slice(0, CP_DETAIL_LIMIT).map((item) => (
                            <View key={item.id} className={styles.cpDetailRow}>
                              <View className={styles.cpDetailTop}>
                                <Text className={styles.cpDetailDate}>{item.transDate || '--'}</Text>
                                <Text
                                  className={
                                    item.direction === '入' ? styles.cellIncome : styles.cellExpense
                                  }
                                >
                                  {item.direction === '入' ? '收入' : '支出'}{' '}
                                  {formatSignedMoney(item.amount)}
                                </Text>
                              </View>
                              <Text className={styles.cpDetailSub}>
                                {item.summary || '--'}
                                {item.selfTransfer ? ' · 本人互转' : ''}
                              </Text>
                              <Text className={styles.cpDetailSub}>
                                {item.bankName || '未知银行'} {maskAccount(item.accountNo)} ·{' '}
                                {item.accountHolder}
                              </Text>
                            </View>
                          ))}
                          {detail.items.length > CP_DETAIL_LIMIT ? (
                            <Text className={styles.cpDetailMore}>
                              共 {detail.items.length} 笔，仅展示最近 {CP_DETAIL_LIMIT} 笔
                            </Text>
                          ) : null}
                        </>
                      )}
                    </View>
                  ) : null}
                </View>
              );
            })}
            {counterparties.items.length > CP_PREVIEW_SIZE ? (
              <View className={styles.cpToggle} onClick={() => setShowAllCp(!showAllCp)}>
                <Text className={styles.cpToggleText}>
                  {showAllCp ? '收起' : `查看全部 ${counterparties.items.length} 个`}
                </Text>
              </View>
            ) : null}
          </>
        )}
      </>
    );
  };

  const renderKeywordGroup = (group: KeywordGroupResult) => (
    <View key={group.groupId} className={styles.kwGroup}>
      <View className={styles.kwHead}>
        <Text className={styles.kwTitle}>{group.name}</Text>
        <Text className={styles.kwTag}>{directionLabel(group.direction)}</Text>
        <Text className={styles.kwTag}>字段：{fieldsLabel(group.fields)}</Text>
      </View>
      <Text className={styles.kwSummary}>
        匹配 {group.hitCount} 笔 · 匹配率 {group.hitRate}% · 合计{' '}
        {formatMoney(group.hitAmount)}
      </Text>

      {group.direction === 'IN' ? (
        group.months.length === 0 ? (
          <Text className={styles.kwEmpty}>该范围内无收入匹配</Text>
        ) : (
          <ScrollView scrollX className={styles.kwScroll}>
            <View className={styles.kwTable}>
              <View className={classnames(styles.kwTr, styles.kwTrHead)}>
                <Text className={styles.kwMonthCell}>月份</Text>
                <Text className={styles.kwNumCell}>收入合计</Text>
                <Text className={styles.kwSmallCell}>笔数</Text>
                {group.keywordList.map((word) => (
                  <Text key={word} className={styles.kwKeywordCell}>
                    {word}
                  </Text>
                ))}
              </View>
              {group.months.map((month) => (
                <View key={month.month} className={styles.kwTr}>
                  <Text className={styles.kwMonthCell}>{month.month}</Text>
                  <Text className={classnames(styles.kwNumCell, styles.cellIncome)}>
                    {formatMoney(month.incomeAmount)}
                  </Text>
                  <Text className={styles.kwSmallCell}>{month.incomeCount}</Text>
                  {group.keywordList.map((word) => (
                    <View key={word} className={styles.kwKeywordCell}>
                      <Text className={styles.kwKeywordAmount}>
                        {formatMoney(keywordMonthAmount(month, word))}
                      </Text>
                      <Text className={styles.kwKeywordCount}>
                        {keywordMonthCount(month, word)} 笔
                      </Text>
                    </View>
                  ))}
                </View>
              ))}
            </View>
          </ScrollView>
        )
      ) : (
        <>
          {group.details.length === 0 ? (
            <Text className={styles.kwEmpty}>该范围内无匹配</Text>
          ) : (
            <>
              {kwPageRows(group).map((row) => (
                <View
                  key={row.id}
                  className={styles.kwRow}
                  onClick={() =>
                    Taro.navigateTo({ url: `/pages/statement-detail/index?id=${row.statementId}` })
                  }
                >
                  <View className={styles.kwRowTop}>
                    <Text className={styles.kwRowName}>{row.counterpartyName || '--'}</Text>
                    <Text
                      className={row.direction === '入' ? styles.cellIncome : styles.cellExpense}
                    >
                      {formatSignedMoney(row.amount)}
                    </Text>
                  </View>
                  <Text className={styles.kwRowSub}>
                    {row.transDate} · {row.bankName || '未知银行'} {maskAccount(row.accountNo)}
                  </Text>
                  <Text className={styles.kwRowSub}>
                    {row.summary || '--'}
                    {row.remark ? ` · 备注：${row.remark}` : ''}
                  </Text>
                  {row.matchedKeywords.length > 0 ? (
                    <Text className={styles.kwRowTags}>
                      匹配：{row.matchedKeywords.join('、')}
                    </Text>
                  ) : null}
                </View>
              ))}
              {group.details.length > (kwLimits[group.groupId] || KW_DETAIL_PAGE_SIZE) ? (
                <View
                  className={styles.kwMore}
                  onClick={() =>
                    setKwLimits((prev) => ({
                      ...prev,
                      [group.groupId]: (prev[group.groupId] || KW_DETAIL_PAGE_SIZE) + KW_DETAIL_PAGE_SIZE
                    }))
                  }
                >
                  <Text className={styles.kwMoreText}>
                    加载更多（已展示 {kwPageRows(group).length} / {group.details.length}）
                  </Text>
                </View>
              ) : null}
            </>
          )}
          {group.detailsTruncated ? (
            <Text className={styles.kwTruncated}>
              匹配 {group.hitCount} 笔，仅展示前 {group.details.length} 笔；汇总、匹配率与月度统计仍按全部匹配计算
            </Text>
          ) : null}
        </>
      )}
    </View>
  );

  return (
    <View className={styles.page}>
      <View className={styles.header}>
        <Text className={styles.headerTitle}>收支分析</Text>
        <Text className={styles.headerSub}>选择户名，查看其名下所有账户的总收入、总支出与每月收支</Text>
        <Picker
          mode="selector"
          range={holders.map((item) => item.accountHolder)}
          value={holderIndex}
          onChange={(event) => handleHolderChange(Number(event.detail.value))}
        >
          <View className={styles.holderPicker}>
            <Text className={styles.holderName}>
              {currentHolder ? `当前户名：${currentHolder}` : '暂无可选户名'}
            </Text>
            <Text className={styles.holderArrow}>选择户名 ›</Text>
          </View>
        </Picker>
        {currentHolder && (canTagCustomer || customerTags.tagsFor(currentHolder).length > 0) ? (
          <View className={styles.holderTagRow}>
            <RiskTags tags={customerTags.tagsFor(currentHolder)} />
            {canTagCustomer ? (
              <Text
                className={styles.holderTagEntry}
                onClick={() =>
                  setTagTarget({
                    subjectType: 'CUSTOMER',
                    subjectKey: currentHolder,
                    tags: customerTags.tagsFor(currentHolder)
                  })
                }
              >
                {customerTags.tagsFor(currentHolder).length > 0 ? '改标' : '标记户名'}
              </Text>
            ) : null}
          </View>
        ) : null}
      </View>

      <View className={styles.body}>
        {analysis ? (
          <>
            <View className={styles.meta}>
              <Text className={styles.metaText}>
                {analysis.accountCount} 个账户 · {analysis.statementCount} 份账单 ·{' '}
                {analysis.transactionCount} 笔
              </Text>
              <Text className={styles.metaText}>
                账期 {analysis.startDate || '--'} ~ {analysis.endDate || '--'}
              </Text>
            </View>

            {renderRiskAlerts()}

            {/* 核心指标：与 Web 端一致的 4 项 */}
            <View className={styles.statGrid}>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>总收入</Text>
                <Text className={styles.statIncome}>{formatCompactMoney(analysis.totalIncome)}</Text>
                <Text className={styles.statSub}>共 {analysis.incomeCount} 笔</Text>
              </View>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>总支出</Text>
                <Text className={styles.statExpense}>{formatCompactMoney(analysis.totalExpense)}</Text>
                <Text className={styles.statSub}>共 {analysis.expenseCount} 笔</Text>
              </View>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>净额</Text>
                <Text
                  className={analysis.netAmount >= 0 ? styles.statIncome : styles.statExpense}
                >
                  {formatCompactSignedMoney(analysis.netAmount)}
                </Text>
                <Text className={styles.statSub}>收入 - 支出</Text>
              </View>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>交易笔数</Text>
                <Text className={styles.statValue}>{analysis.transactionCount}</Text>
                <Text className={styles.statSub}>
                  {analysis.accountCount} 个账户 · {analysis.statementCount} 份账单
                </Text>
              </View>
            </View>

            {/* 口径说明：同名内部划转不计入收支与笔数 */}
            <Text className={styles.scopeNote}>
              口径：已剔除同名内部划转（对方户名 = 本流水户名）
              {analysis.excludedSelfTransferCount
                ? `，共剔除 ${analysis.excludedSelfTransferCount} 笔 / ${formatMoney(
                    analysis.excludedSelfTransferAmount || 0
                  )}`
                : ''}
            </Text>

            {/* 账户概览 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle}>账户概览</Text>
                <Text className={styles.cardSub}>
                  {analysis.accounts.length} 个账户 · 日均余额 = Σ(日末余额 × 持续天数) / 统计天数
                </Text>
              </View>
              {analysis.accounts.length === 0 ? (
                <EmptyState text="暂无账户数据" />
              ) : (
                analysis.accounts.map((account) => {
                  const key = `${account.bankCode}-${account.accountNo}`;
                  const overview = account.overview;
                  const expanded = expandedAccount === key;
                  return (
                    <View key={key} className={styles.accountItem}>
                      <View className={styles.accountHead}>
                        <Text className={styles.accountBank}>{account.bankName}</Text>
                        <Text className={styles.accountNo}>{maskAccount(account.accountNo)}</Text>
                      </View>
                      <Text className={styles.accountMeta}>
                        {account.startDate || '--'} ~ {account.endDate || '--'} ·{' '}
                        {account.transactionCount} 笔
                      </Text>
                      <View className={styles.accountFlow}>
                        <Text className={styles.cellIncome}>
                          收入 {formatShortMoney(account.totalIncome)}
                        </Text>
                        <Text className={styles.cellExpense}>
                          支出 {formatShortMoney(account.totalExpense)}
                        </Text>
                      </View>

                      <View className={styles.balanceGrid}>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>期初余额</Text>
                          <Text className={styles.balanceValue}>
                            {moneyOrDash(overview?.openingBalance)}
                          </Text>
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>期末余额</Text>
                          <Text className={styles.balanceValue}>
                            {moneyOrDash(overview?.closingBalance)}
                          </Text>
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>日均余额</Text>
                          <Text className={styles.balanceValue}>
                            {overview?.balanceAvailable
                              ? formatMoney(overview.avgDailyBalance)
                              : '--'}
                          </Text>
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>最高余额</Text>
                          <Text className={styles.balanceValue}>
                            {overview?.balanceAvailable ? formatMoney(overview.maxBalance) : '--'}
                          </Text>
                          {overview?.balanceAvailable ? (
                            <Text className={styles.cpCount}>{overview.maxBalanceDate || '--'}</Text>
                          ) : null}
                        </View>
                      </View>

                      <View className={styles.expandToggle} onClick={() => toggleAccount(key)}>
                        <Text className={styles.expandToggleText}>
                          {expanded ? '收起余额明细' : '余额明细'}
                        </Text>
                      </View>

                      {expanded ? renderAccountExpand(key) : null}
                    </View>
                  );
                })
              )}
            </View>

            {/* 往来对象 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle}>往来对象</Text>
                <Text className={styles.cardSub}>
                  {counterparties
                    ? `往来对象 ${counterparties.counterpartyCount} 个 · 双向 ${counterparties.dualCount} 个`
                    : cpLoading
                      ? '统计中...'
                      : '--'}
                </Text>
              </View>
              {renderCounterparties()}
            </View>

            {/* 关键词分析 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle}>关键词分析</Text>
                <Text className={styles.cardSub}>
                  {currentHolder ? `当前户名：${currentHolder}` : '全部户名'}
                  {keyword ? ` · 匹配范围 ${keyword.totalScanned} 笔` : ''}
                </Text>
              </View>
              {kwLoading && !keyword ? <Text className={styles.loading}>加载中...</Text> : null}
              {keyword && keyword.groups.length === 0 ? (
                <EmptyState text="暂无启用的关键词分组" />
              ) : null}
              {(keyword?.groups || []).map(renderKeywordGroup)}
            </View>

            {/* 月度收支：图表 + 明细 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle}>月度收支</Text>
                <Text className={styles.cardSub}>共 {analysis.monthly.length} 个月</Text>
              </View>

              {analysis.monthly.length === 0 ? (
                <EmptyState text="暂无月度收支数据" />
              ) : (
                <>
                  <ScrollView scrollX className={styles.chartScroll}>
                    <View className={styles.chartRow}>
                      {monthlyChart.map((item) => (
                        <View key={item.month} className={styles.chartColumn}>
                          <View className={styles.chartBars}>
                            <View
                              className={styles.barIncome}
                              style={{ height: `${item.incomeHeight}rpx` }}
                            />
                            <View
                              className={styles.barExpense}
                              style={{ height: `${item.expenseHeight}rpx` }}
                            />
                          </View>
                          <Text className={styles.chartLabel}>{item.label}</Text>
                        </View>
                      ))}
                    </View>
                  </ScrollView>
                  <View className={styles.legend}>
                    <View className={styles.legendItem}>
                      <View className={classnames(styles.dot, styles.dotIncome)} />
                      <Text className={styles.legendText}>收入</Text>
                    </View>
                    <View className={styles.legendItem}>
                      <View className={classnames(styles.dot, styles.dotExpense)} />
                      <Text className={styles.legendText}>支出</Text>
                    </View>
                  </View>

                  {analysis.monthly.map((item) => (
                    <View key={item.month} className={styles.monthItem}>
                      <View className={styles.monthHead}>
                        <Text className={styles.monthName}>{item.month}</Text>
                        <Text className={styles.monthCount}>{item.count} 笔</Text>
                      </View>
                      <View className={styles.monthGrid}>
                        <View className={styles.monthCell}>
                          <Text className={styles.cellLabel}>收入</Text>
                          <Text className={styles.cellIncome}>{formatMoney(item.income)}</Text>
                        </View>
                        <View className={styles.monthCell}>
                          <Text className={styles.cellLabel}>支出</Text>
                          <Text className={styles.cellExpense}>{formatMoney(item.expense)}</Text>
                        </View>
                      </View>
                      <View className={styles.monthNet}>
                        <Text className={styles.cellLabel}>净额</Text>
                        <Text className={item.net >= 0 ? styles.cellIncome : styles.cellExpense}>
                          {formatSignedMoney(item.net)}
                        </Text>
                      </View>
                    </View>
                  ))}
                </>
              )}
            </View>

            {loading ? <Text className={styles.loading}>加载中...</Text> : null}
          </>
        ) : (
          <View className={styles.placeholder}>
            {loading ? (
              <Text className={styles.loading}>加载中...</Text>
            ) : (
              <EmptyState
                text={holders.length > 0 ? '该户名暂无分析数据' : '暂无可分析的账单'}
              />
            )}
          </View>
        )}
      </View>

      {/* 风险标记弹层：客户黑名单 / 对手黑名单与资方，打标后立即刷新风险警示 */}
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
          // 已标记的对手/客户立即联动分析页风险警示
          loadRiskAlerts(currentHolder);
        }}
      />
    </View>
  );
};

export default AnalysisPage;
