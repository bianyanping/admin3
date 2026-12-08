import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Input, Picker, ScrollView, Text, View } from '@tarojs/components';
import Taro, { usePullDownRefresh, useRouter } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import RiskTags from '@/components/RiskTags';
import RiskTagSheet, { type RiskSubjectType } from '@/components/RiskTagSheet';
import KeywordConfigSheet from '@/components/KeywordConfigSheet';
import {
  exportRiskMetricsPdf,
  getAccountHolders,
  getCashWithdrawals,
  getCounterpartyDetail,
  getCounterpartyAnalysis,
  getFrequentExpenses,
  getHolderAnalysis,
  getRiskMetrics,
  getKeywordAnalysis,
  getRiskAlertSummary
} from '@/services/api';
import { useRiskTags } from '@/hooks/useRiskTags';
import { useAuthStore } from '@/store/auth';
import type {
  AccountHolderOption,
  CashWithdrawalAnalysis,
  CounterpartyAnalysis,
  CounterpartyDetail,
  FrequentExpenseAnalysis,
  FrequentExpenseRow,
  HolderAnalysis,
  KeywordAnalysisResult,
  KeywordGroupResult,
  KeywordMonthRow,
  RiskAlertSummary,
  RiskMetricGroup,
  RiskMetricView,
  RiskMetricsResponse,
  RiskTagItem
} from '@/types';
import { maskAccount } from '@/utils/format';

/** 往来对手默认展示条数，超出后折叠 */
const CP_PREVIEW_SIZE = 8;
/** 取现明细首屏条数，超出后「查看全部」展开 */
const CASH_PREVIEW_SIZE = 8;
/** 高频支出对手明细最多展示条数 */
const FE_DETAIL_LIMIT = 30;
/** 高频支出阈值默认值：笔数 > 3 且 支出金额 > 1000（与后端默认一致） */
const FE_MIN_COUNT_DEFAULT = 3;
const FE_MIN_AMOUNT_DEFAULT = 1000;
/** 关键词明细首屏条数，点「加载更多」每次追加同等数量 */
const KW_DETAIL_PAGE_SIZE = 20;
/** 单个对手逐笔明细最多展示条数 */
const CP_DETAIL_LIMIT = 30;
/** 服务端分页窗口：小程序只展示前若干条，避免一次把全部明细取回 */
const COUNTERPARTY_PAGE_SIZE = 200;
const CASH_PAGE_SIZE_LIMIT = 200;
const FE_PAGE_SIZE_LIMIT = 200;
const KW_DETAIL_SIZE_LIMIT = 500;
const CP_DETAIL_SIZE_LIMIT = 500;

/** 余额类字段缺失时显示 --，有值时按统一金额规则展示 */
const moneyOrDash = (value?: number | null): React.ReactNode =>
  value === null || value === undefined ? (
    <Text className={styles.balanceValue}>--</Text>
  ) : (
    <MoneyText value={value} className={styles.balanceValue} />
  );

const directionLabel = (direction: string): string =>
  direction === 'IN' ? '仅收入' : direction === 'OUT' ? '仅支出' : '全部';

/**
 * periodNote 前缀（统计区间 X ~ Y，其中完整自然月 N 个；）已在卡片副标题展示，
 * 这里只保留后半段口径说明，避免同一区间在页面上重复出现。
 */
const extractScopeNote = (note?: string): string =>
  (note || '').replace(/^统计区间\s*[^；]*；\s*/, '');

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

/** 卡片/小节折叠状态：key 与 Web 端一致，存本地，重进页面保留 */
const COLLAPSE_STORAGE_KEY = 'BANK_ANALYSIS_COLLAPSED_CARDS';
const DEFAULT_COLLAPSED_CARDS: Record<string, boolean> = {
  overview: false,
  cp: false,
  cash: false,
  fe: false,
  kw: false,
  monthly: false,
  metrics: false
};

/** 读取本地折叠状态，缺失或非法时按全部展开 */
const readCollapsedCards = (): Record<string, boolean> => {
  try {
    const raw = Taro.getStorageSync(COLLAPSE_STORAGE_KEY);
    if (raw && typeof raw === 'object') {
      return { ...DEFAULT_COLLAPSED_CARDS, ...raw };
    }
  } catch (err) {
    // 读取失败按默认全展开
  }
  return { ...DEFAULT_COLLAPSED_CARDS };
};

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
  /** 风控指标：与 Web 同源，只读展示 */
  const [metrics, setMetrics] = useState<RiskMetricsResponse | null>(null);
  const [metricsLoading, setMetricsLoading] = useState(false);
  const [metricsError, setMetricsError] = useState(false);
  const [exportingMetricsPdf, setExportingMetricsPdf] = useState(false);
  const [expandedMetricCode, setExpandedMetricCode] = useState('');
  const [expandedAccount, setExpandedAccount] = useState('');
  const [expandedCp, setExpandedCp] = useState('');
  const [cpDetailMap, setCpDetailMap] = useState<Record<string, CounterpartyDetail>>({});
  const [cpDetailLoading, setCpDetailLoading] = useState('');
  const [showAllCp, setShowAllCp] = useState(false);
  const [collapsedCards, setCollapsedCards] =
    useState<Record<string, boolean>>(readCollapsedCards);
  /** 切换单卡/小节折叠并写入本地，重进页面保留 */
  const toggleCard = (key: string) => {
    setCollapsedCards((prev) => {
      const next = { ...prev, [key]: !prev[key] };
      try {
        Taro.setStorageSync(COLLAPSE_STORAGE_KEY, next);
      } catch (err) {
        // 写入失败时仅本次会话生效
      }
      return next;
    });
  };
  const [cash, setCash] = useState<CashWithdrawalAnalysis | null>(null);
  const [cashLoading, setCashLoading] = useState(false);
  const [showAllCash, setShowAllCash] = useState(false);
  const [fe, setFe] = useState<FrequentExpenseAnalysis | null>(null);
  const [feLoading, setFeLoading] = useState(false);
  const [feMinCount, setFeMinCount] = useState(String(FE_MIN_COUNT_DEFAULT));
  const [feMinAmount, setFeMinAmount] = useState(String(FE_MIN_AMOUNT_DEFAULT));
  const [feDetailName, setFeDetailName] = useState('');
  const [feDetail, setFeDetail] = useState<CounterpartyDetail | null>(null);
  const [feDetailLoading, setFeDetailLoading] = useState(false);
  const feMinCountRef = useRef(String(FE_MIN_COUNT_DEFAULT));
  const feMinAmountRef = useRef(String(FE_MIN_AMOUNT_DEFAULT));
  const feTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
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
  /** 关键词配置与流水分析共用权限，与 Web 端一致 */
  const canManageKeyword =
    permissions.includes('*') || permissions.includes('bankStatement:analysis');
  /** 关键词配置弹层：保存/删除/启停后刷新当前户名的匹配结果 */
  const [kwConfigVisible, setKwConfigVisible] = useState(false);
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
  /** 从流水明细页带入的账期：进入后定位到对应账户，便于核对同一份账单 */
  const requestedPeriodRef = useRef(
    (() => {
      const start = router.params?.startDate || '';
      const end = router.params?.endDate || '';
      return start && end ? { start, end } : null;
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

  /** 风控指标：同一接口与 Web 一致，只读展示；无权限/失败不阻塞主分析 */
  const loadMetrics = useCallback(async (holder: string) => {
    if (!holder) {
      setMetrics(null);
      setMetricsError(false);
      setMetricsLoading(false);
      return;
    }
    setMetricsLoading(true);
    setMetricsError(false);
    try {
      const data = await getRiskMetrics(holder);
      setMetrics(data);
    } catch (err) {
      console.error('[Analysis] 风控指标加载失败', err);
      setMetrics(null);
      setMetricsError(true);
    } finally {
      setMetricsLoading(false);
    }
  }, []);

  /** 导出风险指标 PDF：与 Web 共用后端生成，小程序内下载后用系统组件打开 */
  const exportMetricsPdf = async () => {
    if (!currentHolder || exportingMetricsPdf) {
      return;
    }
    setExportingMetricsPdf(true);
    Taro.showLoading({ title: '正在生成 PDF', mask: true });
    try {
      const filePath = await exportRiskMetricsPdf(currentHolder);
      Taro.hideLoading();
      if (filePath) {
        await Taro.openDocument({ filePath, fileType: 'pdf', showMenu: true });
      } else {
        Taro.showToast({ title: 'PDF 已开始下载', icon: 'none' });
      }
    } catch (err) {
      Taro.hideLoading();
      Taro.showToast({
        title: err instanceof Error ? err.message : '导出失败',
        icon: 'none'
      });
    } finally {
      setExportingMetricsPdf(false);
    }
  };

  const loadCounterparties = useCallback(async (holder: string) => {    if (!holder) {
      setCounterparties(null);
      return;
    }
    setCpLoading(true);
    try {
      const data = await getCounterpartyAnalysis(holder, 1, COUNTERPARTY_PAGE_SIZE);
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

  /** 取现记录：识别取现类支出，展示笔数、金额与逐笔明细 */
  const loadCash = useCallback(async (holder: string) => {
    if (!holder) {
      setCash(null);
      return;
    }
    setCashLoading(true);
    try {
      setCash(await getCashWithdrawals(holder, 1, CASH_PAGE_SIZE_LIMIT));
    } catch (err) {
      console.error('[Analysis] 取现记录加载失败', err);
      setCash(null);
    } finally {
      setCashLoading(false);
    }
  }, []);

  /** 阈值输入兜底：非法或负数回落到默认值 */
  const parseFeMinCount = (raw: string): number => {
    const value = Number.parseInt(raw, 10);
    return Number.isFinite(value) && value >= 0 ? value : FE_MIN_COUNT_DEFAULT;
  };
  const parseFeMinAmount = (raw: string): number => {
    const value = Number(raw);
    return Number.isFinite(value) && value >= 0 ? value : FE_MIN_AMOUNT_DEFAULT;
  };

  /** 交易对手高频支出：按对方户名聚合支出，阈值由页面输入决定 */
  const loadFrequentExpenses = useCallback(
    async (holder: string, minCount: number, minAmount: number) => {
      if (!holder) {
        setFe(null);
        return;
      }
      setFeLoading(true);
      try {
        const data = await getFrequentExpenses({
          accountHolder: holder,
          minCount,
          minAmount,
          page: 1,
          size: FE_PAGE_SIZE_LIMIT
        });
        setFe(data);
        counterpartyTags.load(data.items.map((item) => item.displayName));
      } catch (err) {
        console.error('[Analysis] 高频支出加载失败', err);
        setFe(null);
      } finally {
        setFeLoading(false);
      }
    },
    [counterpartyTags.load]
  );

  /** 阈值改动后防抖 400ms 刷新，避免连续输入重复请求 */
  const handleFeThresholdChange = (countText: string, amountText: string) => {
    setFeMinCount(countText);
    setFeMinAmount(amountText);
    feMinCountRef.current = countText;
    feMinAmountRef.current = amountText;
    if (feTimerRef.current) {
      clearTimeout(feTimerRef.current);
    }
    feTimerRef.current = setTimeout(() => {
      feTimerRef.current = null;
      loadFrequentExpenses(
        currentHolder,
        parseFeMinCount(countText),
        parseFeMinAmount(amountText)
      );
    }, 400);
  };

  /** 展开/收起高频支出对手的支出明细 */
  const toggleFrequentDetail = async (row: FrequentExpenseRow) => {
    if (feDetailName === row.displayName) {
      setFeDetailName('');
      return;
    }
    setFeDetailName(row.displayName);
    setFeDetail(null);
    setFeDetailLoading(true);
    try {
      setFeDetail(await getCounterpartyDetail(row.name, currentHolder || undefined, 1, CP_DETAIL_SIZE_LIMIT));
    } catch (err) {
      console.error('[Analysis] 高频支出对手明细加载失败', err);
      Taro.showToast({ title: '明细加载失败', icon: 'none' });
    } finally {
      setFeDetailLoading(false);
    }
  };

  /** 关键词命中分析：命中笔数/命中率/金额均按全量命中，明细按分页展示 */
  const loadKeywordAnalysis = useCallback(async (holder: string) => {
    if (!holder) {
      setKeyword(null);
      return;
    }
    setKwLoading(true);
    try {
      const data = await getKeywordAnalysis(holder, 1, KW_DETAIL_SIZE_LIMIT);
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
        setCash(null);
        setFe(null);
        setRisk(null);
        setMetrics(null);
        return;
      }
      setLoading(true);
      setExpandedAccount('');
      setExpandedCp('');
      setCpDetailMap({});
      setShowAllCp(false);
      setShowAllCash(false);
      setFeDetailName('');
      setFeDetail(null);
      setRiskExpanded(false);
      setKwLimits({});
      try {
        const data = await getHolderAnalysis(holder);
        setAnalysis(data);
        // 来自账单详情页时，直接展开该账期对应的账户，用户无需再自行查找
        const period = requestedPeriodRef.current;
        if (period && data) {
          const matched = data.accounts.find(
            (account) => account.startDate === period.start && account.endDate === period.end
          );
          if (matched) {
            setExpandedAccount(`${matched.bankCode}-${matched.accountNo}`);
          }
        }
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
      loadCash(holder);
      loadFrequentExpenses(
        holder,
        parseFeMinCount(feMinCountRef.current),
        parseFeMinAmount(feMinAmountRef.current)
      );
      loadRiskAlerts(holder);
      loadMetrics(holder);
    },
    [
      loadCounterparties,
      loadKeywordAnalysis,
      loadCash,
      loadFrequentExpenses,
      loadRiskAlerts,
      loadMetrics
    ]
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
          setCash(null);
          setFe(null);
          setRisk(null);
          setMetrics(null);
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

  useEffect(
    () => () => {
      if (feTimerRef.current) {
        clearTimeout(feTimerRef.current);
        feTimerRef.current = null;
      }
    },
    []
  );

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
      const detail = await getCounterpartyDetail(name, currentHolder || undefined, 1, CP_DETAIL_SIZE_LIMIT);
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
              <MoneyText value={overview.maxBalanceTxn.amount} />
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
              {`收入 ${overview.interestCount} 笔 / `}
              <MoneyText value={overview.interestTotal} />
              {overview.interestExpenseCount > 0 ? (
                <>
                  {` · 支出 ${overview.interestExpenseCount} 笔 / `}
                  <MoneyText value={overview.interestExpenseTotal} />
                </>
              ) : null}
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
                  <MoneyText
                    value={item.amount}
                    prefix="+"
                    className={styles.interestAmountIncome}
                  />
                </View>
              ))}
              {(overview?.interestExpenses || []).map((item) => (
                <View key={`out-${item.transactionId}`} className={styles.interestItem}>
                  <Text className={styles.interestDate}>{item.transDate || '--'}</Text>
                  <Text className={styles.interestName}>
                    {item.counterpartyName || '--'} · {item.summary || '--'}
                  </Text>
                  <MoneyText
                    value={item.amount}
                    prefix="-"
                    className={styles.interestAmountExpense}
                  />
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
            <MoneyText value={risk.totalAmount} /> 元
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
                  {group.count} 笔 · 合计 <MoneyText value={group.totalAmount} /> 元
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
                        <MoneyText value={row.amount} />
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
            <MoneyText value={counterparties.totalIncome} className={styles.cellIncome} />
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>支出</Text>
            <MoneyText value={counterparties.totalExpense} className={styles.cellExpense} />
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>本人账户互转</Text>
            <Text className={styles.cpValue}>
              {counterparties.selfTransferCount} 笔 /{' '}
              <MoneyText value={counterparties.selfTransferAmount} />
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
                      <MoneyText value={row.incomeTotal} className={styles.cellIncome} />
                      <Text className={styles.cpCount}>{row.incomeCount} 笔</Text>
                    </View>
                    <View className={styles.cpCell}>
                      <Text className={styles.cellLabel}>支出</Text>
                      <MoneyText value={row.expenseTotal} className={styles.cellExpense} />
                      <Text className={styles.cpCount}>{row.expenseCount} 笔</Text>
                    </View>
                  </View>
                  <View className={styles.cpFoot}>
                    <Text className={styles.cpFootText}>
                      净额{' '}
                      <MoneyText
                        signed
                        value={row.netAmount}
                        className={row.netAmount >= 0 ? styles.cellIncome : styles.cellExpense}
                      />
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
                                  <MoneyText signed value={item.amount} />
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

  const renderCashWithdrawals = () => {
    if (!cash) {
      return (
        <Text className={styles.cpEmpty}>
          {cashLoading ? '识别中...' : '暂无取现数据'}
        </Text>
      );
    }
    if (cash.items.length === 0) {
      return (
        <>
          <View className={styles.cpStats}>
            <View className={styles.cpStat}>
              <Text className={styles.cellLabel}>取现笔数</Text>
              <Text className={styles.cpValue}>0 笔</Text>
            </View>
            <View className={styles.cpStat}>
              <Text className={styles.cellLabel}>取现总额</Text>
              <MoneyText value={0} className={styles.cpValue} />
            </View>
          </View>
          <EmptyState text="未识别到取现类交易" />
        </>
      );
    }
    const items = showAllCash ? cash.items : cash.items.slice(0, CASH_PREVIEW_SIZE);
    return (
      <>
        <View className={styles.cpStats}>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>取现笔数</Text>
            <Text className={styles.cpValue}>{cash.count} 笔</Text>
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>取现总额</Text>
            <MoneyText value={cash.totalAmount} className={styles.cellExpense} />
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>单笔最大</Text>
            <MoneyText value={cash.largestAmount} className={styles.cpValue} />
          </View>
        </View>
        <Text className={styles.cpMeta}>
          共 {cash.count} 笔 · 按日期倒序
          {cash.startDate ? ` · 区间 ${cash.startDate} ~ ${cash.endDate || '--'}` : ''}
          {cash.excludedWalletCount > 0
            ? ` · 微信/支付宝「提现」${cash.excludedWalletCount} 笔不计入（钱包转回银行卡）`
            : ''}
        </Text>

        {items.map((item) => (
          <View
            key={item.id}
            className={styles.cpItem}
            onClick={() =>
              Taro.navigateTo({ url: `/pages/statement-detail/index?id=${item.statementId}` })
            }
          >
            <View className={styles.cpHead}>
              <Text className={styles.cashSummary}>{item.summary || '--'}</Text>
              <MoneyText value={item.amount} className={styles.cellExpense} />
            </View>
            <Text className={styles.cpFootText}>
              {item.transDate || '--'} · {item.bankName || '未知银行'}{' '}
              {maskAccount(item.accountNo)}
            </Text>
            {item.matchedKeywords.length > 0 ? (
              <Text className={styles.cashKeywords}>匹配：{item.matchedKeywords.join('、')}</Text>
            ) : null}
          </View>
        ))}

        {cash.items.length > CASH_PREVIEW_SIZE ? (
          <View className={styles.cpToggle} onClick={() => setShowAllCash(!showAllCash)}>
            <Text className={styles.cpToggleText}>
              {showAllCash ? '收起' : `查看全部 ${cash.items.length} 笔`}
            </Text>
          </View>
        ) : null}
      </>
    );
  };

  const renderFrequentExpenses = () => (
    <>
      <View className={styles.feFilter}>
        <Text className={styles.feFilterLabel}>笔数 &gt;</Text>
        <Input
          className={styles.feInput}
          type="number"
          value={feMinCount}
          onInput={(event) => handleFeThresholdChange(event.detail.value, feMinAmount)}
        />
        <Text className={styles.feFilterLabel}>且 金额 &gt;</Text>
        <Input
          className={styles.feInput}
          type="digit"
          value={feMinAmount}
          onInput={(event) => handleFeThresholdChange(feMinCount, event.detail.value)}
        />
      </View>
      <Text className={styles.cpMeta}>
        默认 笔数 &gt; {FE_MIN_COUNT_DEFAULT} 且 金额 &gt; {FE_MIN_AMOUNT_DEFAULT}，修改后即时生效
      </Text>

      {!fe ? (
        <Text className={styles.cpEmpty}>{feLoading ? '统计中...' : '暂无高频支出数据'}</Text>
      ) : (
        <>
          <View className={styles.cpStats}>
            <View className={styles.cpStat}>
              <Text className={styles.cellLabel}>命中对手</Text>
              <Text className={styles.cpValue}>{fe.counterpartyCount} 个</Text>
            </View>
            <View className={styles.cpStat}>
              <Text className={styles.cellLabel}>支出合计</Text>
              <MoneyText value={fe.matchedExpenseTotal} className={styles.cellExpense} />
            </View>
          </View>
          <Text className={styles.cpMeta}>
            支出 {fe.scannedExpenseCount} 笔 · 空户名排除 {fe.excludedBlankCount} 笔 · 同名内部划转剔除{' '}
            {fe.excludedSelfTransferCount} 笔 /{' '}
            <MoneyText value={fe.excludedSelfTransferAmount} />
          </Text>

          {fe.items.length === 0 ? (
            <EmptyState text="没有满足阈值的高频支出对手，可调低笔数或金额阈值" />
          ) : (
            fe.items.map((row) => {
              const open = feDetailName === row.displayName;
              const rows = (feDetail?.items || [])
                .filter((item) => item.direction === '出')
                .sort((a, b) => String(b.transDate || '').localeCompare(String(a.transDate || '')));
              return (
                <View key={row.name} className={styles.cpItem}>
                  <View className={styles.cpHead} onClick={() => toggleFrequentDetail(row)}>
                    <Text className={styles.cpName}>{row.displayName}</Text>
                    <Text className={styles.cpCount}>{row.expenseCount} 笔</Text>
                    <MoneyText value={row.expenseTotal} className={styles.cellExpense} />
                  </View>
                  <View className={styles.cpFoot}>
                    <Text className={styles.cpFootText}>最近 {row.lastDate || '--'}</Text>
                    <Text className={styles.cpFootText}>
                      笔均 <MoneyText value={row.avgAmount} />
                    </Text>
                    <Text className={styles.cpToggleText} onClick={() => toggleFrequentDetail(row)}>
                      {open ? '收起明细' : '查看明细'}
                    </Text>
                  </View>

                  {open ? (
                    <View className={styles.cpDetailBox}>
                      {feDetailLoading ? (
                        <Text className={styles.loading}>加载中...</Text>
                      ) : rows.length === 0 ? (
                        <Text className={styles.cpEmpty}>无支出明细</Text>
                      ) : (
                        <>
                          {rows.slice(0, FE_DETAIL_LIMIT).map((item) => (
                            <View
                              key={item.id}
                              className={styles.cpDetailRow}
                              onClick={() =>
                                Taro.navigateTo({
                                  url: `/pages/statement-detail/index?id=${item.statementId}`
                                })
                              }
                            >
                              <View className={styles.cpDetailTop}>
                                <Text className={styles.cpDetailDate}>{item.transDate || '--'}</Text>
                                <Text className={styles.cellExpense}>
                                  支出 <MoneyText value={item.amount} />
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
                          {rows.length > FE_DETAIL_LIMIT ? (
                            <Text className={styles.cpDetailMore}>
                              共 {rows.length} 笔，仅展示最近 {FE_DETAIL_LIMIT} 笔
                            </Text>
                          ) : null}
                        </>
                      )}
                    </View>
                  ) : null}
                </View>
              );
            })
          )}
        </>
      )}
    </>
  );

  const renderKeywordGroup = (group: KeywordGroupResult) => (
    <View key={group.groupId} className={styles.kwGroup}>
      <View className={styles.kwHead}>
        <Text className={styles.kwTitle}>{group.name}</Text>
        <Text className={styles.kwTag}>{directionLabel(group.direction)}</Text>
        <Text className={styles.kwTag}>字段：{fieldsLabel(group.fields)}</Text>
      </View>
      <Text className={styles.kwSummary}>
        匹配 {group.hitCount} 笔 · 匹配率 {group.hitRate}% · 合计{' '}
        <MoneyText value={group.hitAmount} />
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
                  <MoneyText
                    value={month.incomeAmount}
                    className={classnames(styles.kwNumCell, styles.cellIncome)}
                  />
                  <Text className={styles.kwSmallCell}>{month.incomeCount}</Text>
                  {group.keywordList.map((word) => (
                    <View key={word} className={styles.kwKeywordCell}>
                      <MoneyText
                        value={keywordMonthAmount(month, word)}
                        className={styles.kwKeywordAmount}
                      />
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
                    <MoneyText
                      signed
                      value={row.amount}
                      className={row.direction === '入' ? styles.cellIncome : styles.cellExpense}
                    />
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
          {(group.total || group.hitCount) > group.details.length ? (
            <Text className={styles.kwTruncated}>
              匹配 {group.total || group.hitCount} 笔，仅展示前 {group.details.length} 笔；汇总、匹配率与月度统计仍按全部匹配计算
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
        <Text className={styles.headerSub}>
          {requestedPeriodRef.current
            ? `来自账单账期 ${requestedPeriodRef.current.start} ~ ${requestedPeriodRef.current.end}，已按当前户名直接分析`
            : '选择户名，查看其名下所有账户的总收入、总支出与每月收支'}
        </Text>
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
                <MoneyText value={analysis.totalIncome} className={styles.statIncome} />
                <Text className={styles.statSub}>共 {analysis.incomeCount} 笔</Text>
              </View>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>总支出</Text>
                <MoneyText value={analysis.totalExpense} className={styles.statExpense} />
                <Text className={styles.statSub}>共 {analysis.expenseCount} 笔</Text>
              </View>
              <View className={styles.statCard}>
                <Text className={styles.statLabel}>净额</Text>
                <MoneyText
                  signed
                  value={analysis.netAmount}
                  className={analysis.netAmount >= 0 ? styles.statIncome : styles.statExpense}
                />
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
              {analysis.excludedSelfTransferCount ? (
                <>
                  {`，共剔除 ${analysis.excludedSelfTransferCount} 笔 / `}
                  <MoneyText value={analysis.excludedSelfTransferAmount || 0} />
                </>
              ) : null}
            </Text>

            {/* 风控指标：与 Web 同一接口，只读展示维度摘要与明细 */}
            <View className={styles.card}>
              <View className={classnames(styles.cardHead, styles.metricCardHead)}>
                <View className={styles.metricTitleRow}>
                  <Text className={styles.cardTitle} onClick={() => toggleCard('metrics')}>
                    指标统计
                  </Text>
                  {metrics ? (
                    <Text className={styles.metricExport} onClick={exportMetricsPdf}>
                      {exportingMetricsPdf ? '导出中…' : '导出 PDF'}
                    </Text>
                  ) : null}
                </View>
                <Text className={styles.cardSub}>
                  {metrics
                    ? `${metrics.periodStart} ~ ${metrics.periodEnd} · 完整月 ${metrics.completeMonths} 个`
                    : '近 12 个自然月'}
                </Text>
              </View>
              {!collapsedCards.metrics && (metricsLoading ? (
                <Text className={styles.metricNote}>指标统计加载中…</Text>
              ) : metricsError ? (
                <Text className={styles.metricWarn}>指标统计加载失败（可能无分析权限），不影响上方统计</Text>
              ) : !metrics ? (
                <Text className={styles.metricNote}>暂无指标统计</Text>
              ) : (
                <>
                  {extractScopeNote(metrics.periodNote) ? (
                    <Text className={styles.metricNote}>
                      口径：{extractScopeNote(metrics.periodNote)}
                    </Text>
                  ) : null}
                  {metrics.warnings.map((warning) => (
                    <Text key={warning} className={styles.metricWarn}>
                      {warning}
                    </Text>
                  ))}
                  {metrics.groups.map((group: RiskMetricGroup) => {
                    const groupKey = `rmGroup_${group.code}`;
                    const collapsed = !!collapsedCards[groupKey];
                    return (
                      <View key={group.code} className={styles.metricGroup}>
                        <View
                          className={styles.metricGroupHead}
                          onClick={() => toggleCard(groupKey)}
                        >
                          <Text className={styles.metricGroupTitle}>{group.name}</Text>
                        </View>
                        {!collapsed &&
                          group.metrics.map((metric: RiskMetricView) => {
                            const showItems =
                              expandedMetricCode === metric.code && (metric.items?.length || 0) > 0;
                            return (
                              <View
                                key={metric.code}
                                className={styles.metricRow}
                                onClick={() =>
                                  setExpandedMetricCode(showItems ? '' : metric.code)
                                }
                              >
                                <View className={styles.metricLine}>
                                  <Text className={styles.metricName}>
                                    {metric.code} {metric.name}
                                  </Text>
                                  <Text
                                    className={`${styles.metricValue} ${
                                      metric.level === 'DANGER'
                                        ? styles.metricDanger
                                        : metric.level === 'WARN'
                                          ? styles.metricWarn
                                          : metric.level === 'UNKNOWN'
                                            ? styles.metricUnknown
                                            : styles.metricNormal
                                    }`}
                                  >
                                    {metric.valueText || '--'}
                                  </Text>
                                </View>
                                {metric.note ? (
                                  <Text className={styles.metricNote}>{metric.note}</Text>
                                ) : null}
                                {showItems ? (
                                  <View className={styles.metricItems}>
                                    {(metric.items || []).slice(0, 5).map((item, index) => (
                                      <View key={`${metric.code}-${index}`} className={styles.metricItem}>
                                        <Text className={styles.metricItemName}>{item.name}</Text>
                                        <Text className={styles.metricItemValue}>
                                          {item.amount != null
                                            ? Number(item.amount).toFixed(2)
                                            : item.count != null
                                              ? `${item.count}`
                                              : ''}
                                        </Text>
                                      </View>
                                    ))}
                                  </View>
                                ) : null}
                              </View>
                            );
                          })}
                      </View>
                    );
                  })}
                </>
              ))}
            </View>

            {/* 账户概览 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('overview')}>
                  账户概览
                </Text>
                <Text className={styles.cardSub}>
                  {analysis.accounts.length} 个账户 · 日均余额 = Σ(日末余额 × 持续天数) / 统计天数
                </Text>
              </View>
              {!collapsedCards.overview &&
                (analysis.accounts.length === 0 ? (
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
                          收入 <MoneyText value={account.totalIncome} />
                        </Text>
                        <Text className={styles.cellExpense}>
                          支出 <MoneyText value={account.totalExpense} />
                        </Text>
                      </View>

                      <View className={styles.balanceGrid}>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>期初余额</Text>
                          {moneyOrDash(overview?.openingBalance)}
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>期末余额</Text>
                          {moneyOrDash(overview?.closingBalance)}
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>日均余额</Text>
                          {moneyOrDash(
                            overview?.balanceAvailable ? overview.avgDailyBalance : null
                          )}
                        </View>
                        <View className={styles.balanceCell}>
                          <Text className={styles.cellLabel}>最高余额</Text>
                          {moneyOrDash(overview?.balanceAvailable ? overview.maxBalance : null)}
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
              ))}
            </View>

            {/* 往来对象 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('cp')}>
                  往来对象
                </Text>
                <Text className={styles.cardSub}>
                  {counterparties
                    ? `往来对象 ${counterparties.counterpartyCount} 个 · 双向 ${counterparties.dualCount} 个`
                    : cpLoading
                      ? '统计中...'
                      : '--'}
                </Text>
              </View>
              {!collapsedCards.cp && renderCounterparties()}
            </View>

            {/* 取现记录 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('cash')}>
                  取现记录
                </Text>
                <Text className={styles.cardSub}>
                  {cash ? (
                    <>
                      {`取现 ${cash.count} 笔 / `}
                      <MoneyText value={cash.totalAmount} />
                    </>
                  ) : cashLoading ? (
                    '识别中...'
                  ) : (
                    '--'
                  )}
                </Text>
              </View>
              {!collapsedCards.cash && renderCashWithdrawals()}
            </View>

            {/* 交易对手高频支出 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('fe')}>
                  高频支出
                </Text>
                <Text className={styles.cardSub}>
                  {fe
                    ? `命中 ${fe.counterpartyCount} 个对手`
                    : feLoading
                      ? '统计中...'
                      : '--'}
                </Text>
              </View>
              {!collapsedCards.fe && renderFrequentExpenses()}
            </View>

            {/* 关键词分析 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('kw')}>
                  关键词分析
                </Text>
                <View className={styles.cardHeadRight}>
                  <Text className={styles.cardSub}>
                    {currentHolder ? `当前户名：${currentHolder}` : '全部户名'}
                    {keyword ? ` · 匹配范围 ${keyword.totalScanned} 笔` : ''}
                  </Text>
                  {canManageKeyword ? (
                    <Text
                      className={styles.kwConfigEntry}
                      onClick={() => setKwConfigVisible(true)}
                    >
                      关键词配置
                    </Text>
                  ) : null}
                </View>
              </View>
              {!collapsedCards.kw && (
                <>
                  {kwLoading && !keyword ? <Text className={styles.loading}>加载中...</Text> : null}
                  {keyword && keyword.groups.length === 0 ? (
                    <EmptyState text="暂无启用的关键词分组" />
                  ) : null}
                  {(keyword?.groups || []).map(renderKeywordGroup)}
                </>
              )}
            </View>

            {/* 月度收支：图表 + 明细 */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('monthly')}>
                  月度收支
                </Text>
                <Text className={styles.cardSub}>共 {analysis.monthly.length} 个月</Text>
              </View>

              {!collapsedCards.monthly &&
                (analysis.monthly.length === 0 ? (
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
                          <MoneyText value={item.income} className={styles.cellIncome} />
                        </View>
                        <View className={styles.monthCell}>
                          <Text className={styles.cellLabel}>支出</Text>
                          <MoneyText value={item.expense} className={styles.cellExpense} />
                        </View>
                      </View>
                      <View className={styles.monthNet}>
                        <Text className={styles.cellLabel}>净额</Text>
                        <MoneyText
                          signed
                          value={item.net}
                          className={item.net >= 0 ? styles.cellIncome : styles.cellExpense}
                        />
                      </View>
                    </View>
                  ))}
                </>
              ))}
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

      {/* 关键词配置弹层：复用 Web 端配置接口，变更后刷新当前户名的匹配结果 */}
      <KeywordConfigSheet
        visible={kwConfigVisible}
        permissions={permissions}
        onClose={() => setKwConfigVisible(false)}
        onChanged={() => loadKeywordAnalysis(currentHolder)}
      />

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
