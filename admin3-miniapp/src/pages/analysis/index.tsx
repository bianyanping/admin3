import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Picker, ScrollView, Text, View } from '@tarojs/components';
import Taro, { usePullDownRefresh, useRouter } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import RiskTags from '@/components/RiskTags';
import RiskTagSheet, { type RiskSubjectType } from '@/components/RiskTagSheet';
import KeywordConfigSheet from '@/components/KeywordConfigSheet';
import TransactionDetailSheet from '@/components/TransactionDetailSheet';
import {
  exportRiskMetricsPdf,
  getAccountHolders,
  getCashWithdrawals,
  getHolderAnalysis,
  getRiskMetricDetails,
  getRiskMetrics,
  getKeywordAnalysis,
  getRiskAlertSummary,
  getTransactions
} from '@/services/api';
import { useRiskTags } from '@/hooks/useRiskTags';
import { useAuthStore } from '@/store/auth';
import type {
  AccountBalanceOverview,
  AccountHolderOption,
  AnalysisAccount,
  CashWithdrawalAnalysis,
  HolderAnalysis,
  KeywordAnalysisResult,
  KeywordGroupResult,
  KeywordMonthRow,
  KeywordTxnRow,
  RiskAlertSummary,
  RiskMetricDetailRow,
  RiskMetricDetailType,
  RiskMetricGroup,
  RiskMetricView,
  RiskMetricsResponse,
  RiskTagItem,
  Transaction
} from '@/types';
import { displayAccountNo } from '@/utils/format';

/** 取现明细首屏条数，超出后「查看全部」展开 */
const CASH_PREVIEW_SIZE = 8;
/** 关键词明细首屏条数，点「加载更多」每次追加同等数量 */
const KW_DETAIL_PAGE_SIZE = 20;
const CASH_PAGE_SIZE_LIMIT = 200;
const KW_DETAIL_SIZE_LIMIT = 500;
/** 关键词命中行查详情时按「账单 + 日期 + 方向」扫描当日流水的页大小与最大页数 */
const KW_TXN_SCAN_PAGE_SIZE = 200;
const KW_TXN_SCAN_MAX_PAGE = 5;
/** 指标明细每次加载条数与单指标上限，与后端分页上限一致 */
const METRIC_DETAIL_PAGE_SIZE = 20;
const METRIC_DETAIL_SIZE_LIMIT = 200;

/** 指标统计只展示的分组与指标编码：R01/R02、A01/A02/A06、L02、C02–C04 */
const METRIC_SCOPE: Record<string, string[]> = {
  R: ['R01', 'R02'],
  A: ['A01', 'A02', 'A06'],
  L: ['L02'],
  C: ['C02', 'C03', 'C04']
};

/** 保留下来的指标对应的下钻类型，与后端 /bank-statements/metrics/details 一致 */
const METRIC_DETAIL_TYPE: Record<string, RiskMetricDetailType> = {
  A01: 'LARGE',
  A02: 'CASH',
  A06: 'FAST',
  L02: 'SELF',
  C02: 'BALANCE',
  C03: 'BALANCE',
  C04: 'INTEREST'
};

/** 余额类字段缺失时显示 --，有值时按统一金额规则展示 */
const moneyOrDash = (value?: number | null): React.ReactNode =>
  value === null || value === undefined ? (
    <Text className={styles.balanceValue}>--</Text>
  ) : (
    <MoneyText value={value} className={styles.balanceValue} />
  );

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

/** 卡片/小节折叠状态：key 与 Web 端一致，存本地，重进页面保留 */
const COLLAPSE_STORAGE_KEY = 'BANK_ANALYSIS_COLLAPSED_CARDS';
const DEFAULT_COLLAPSED_CARDS: Record<string, boolean> = {
  overview: false,
  cash: false,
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
 * 流水单分析：按户名汇总所有账户的总入账/总出款、逐月收支、账户概览与关键词命中。
 * 统计口径、模块层次与 Web 端「流水单分析」一致，共用 /bank-statements 与 /keyword-groups 分析接口。
 */
const AnalysisPage: React.FC = () => {
  const [holders, setHolders] = useState<AccountHolderOption[]>([]);
  const [holderIndex, setHolderIndex] = useState(0);
  const [analysis, setAnalysis] = useState<HolderAnalysis | null>(null);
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
  /** 当前展开的指标编码与其明细（按指标懒加载，切换展开时清空） */
  const [expandedMetricCode, setExpandedMetricCode] = useState('');
  const [metricDetailRows, setMetricDetailRows] = useState<RiskMetricDetailRow[]>([]);
  const [metricDetailTotal, setMetricDetailTotal] = useState(0);
  const [metricDetailLimit, setMetricDetailLimit] = useState(METRIC_DETAIL_PAGE_SIZE);
  const [metricDetailLoading, setMetricDetailLoading] = useState(false);
  const [metricDetailError, setMetricDetailError] = useState(false);
  /** 明细请求序号：快速切换指标时丢弃过期响应 */
  const metricDetailSeqRef = useRef(0);
  const [expandedAccount, setExpandedAccount] = useState('');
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
  const [kwLimits, setKwLimits] = useState<Record<number, number>>({});
  /** 关键词命中行点击后原地展示的流水详情 */
  const [kwTxnDetail, setKwTxnDetail] = useState<Transaction | null>(null);
  /** 详情请求进行中：避免连续点击重复拉取 */
  const kwTxnDetailLoadingRef = useRef(false);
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

  /** 指标明细：按下钻类型取当前指标的前 N 条，超出后「加载更多」追加 */
  const loadMetricDetail = useCallback(
    async (holder: string, code: string, limit: number) => {
      const type = METRIC_DETAIL_TYPE[code];
      if (!holder || !type) {
        return;
      }
      const seq = metricDetailSeqRef.current + 1;
      metricDetailSeqRef.current = seq;
      setMetricDetailLoading(true);
      setMetricDetailError(false);
      try {
        const data = await getRiskMetricDetails({
          accountHolder: holder,
          type,
          page: 1,
          size: Math.min(limit, METRIC_DETAIL_SIZE_LIMIT)
        });
        if (metricDetailSeqRef.current !== seq) {
          return;
        }
        setMetricDetailRows(data.items || []);
        setMetricDetailTotal(Number(data.total) || 0);
      } catch (err) {
        if (metricDetailSeqRef.current !== seq) {
          return;
        }
        console.error('[Analysis] 指标明细加载失败', err);
        setMetricDetailRows([]);
        setMetricDetailTotal(0);
        setMetricDetailError(true);
      } finally {
        if (metricDetailSeqRef.current === seq) {
          setMetricDetailLoading(false);
        }
      }
    },
    []
  );

  /** 点开/收起单个指标明细；收起时作废在途请求，避免串指标 */
  const toggleMetricDetail = (code: string) => {
    if (expandedMetricCode === code) {
      metricDetailSeqRef.current += 1;
      setExpandedMetricCode('');
      setMetricDetailRows([]);
      setMetricDetailTotal(0);
      setMetricDetailLoading(false);
      setMetricDetailError(false);
      return;
    }
    setExpandedMetricCode(code);
    setMetricDetailRows([]);
    setMetricDetailTotal(0);
    setMetricDetailError(false);
    setMetricDetailLimit(METRIC_DETAIL_PAGE_SIZE);
    loadMetricDetail(currentHolder, code, METRIC_DETAIL_PAGE_SIZE);
  };

  /** 明细加载更多：按 20 条追加，最多取后端单页上限 200 条 */
  const loadMoreMetricDetail = () => {
    if (!expandedMetricCode) {
      return;
    }
    const next = Math.min(metricDetailLimit + METRIC_DETAIL_PAGE_SIZE, METRIC_DETAIL_SIZE_LIMIT);
    if (next <= metricDetailLimit) {
      return;
    }
    setMetricDetailLimit(next);
    loadMetricDetail(currentHolder, expandedMetricCode, next);
  };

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
        setKeyword(null);
        setCash(null);
        setRisk(null);
        setMetrics(null);
        setExpandedMetricCode('');
        setMetricDetailRows([]);
        setMetricDetailTotal(0);
        setKwTxnDetail(null);
        return;
      }
      setLoading(true);
      setExpandedAccount('');
      setShowAllCash(false);
      setRiskExpanded(false);
      setKwLimits({});
      // 切换户名后旧的流水详情弹层不再适用
      setKwTxnDetail(null);
      // 切换户名后旧的指标明细不再适用
      metricDetailSeqRef.current += 1;
      setExpandedMetricCode('');
      setMetricDetailRows([]);
      setMetricDetailTotal(0);
      setMetricDetailLoading(false);
      setMetricDetailError(false);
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
      loadKeywordAnalysis(holder);
      loadCash(holder);
      loadRiskAlerts(holder);
      loadMetrics(holder);
    },
    [loadKeywordAnalysis, loadCash, loadRiskAlerts, loadMetrics]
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
          setKeyword(null);
          setCash(null);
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

  /**
   * 户名维度余额：按账号归并多份月结单，期初取最早账单、期末取最新账单，
   * 日均按各账户账期天数加权后相加，避免逐账户展示分散的余额统计。
   */
  const holderBalance = useMemo(() => {
    const groups = new Map<string, AnalysisAccount[]>();
    (analysis?.accounts || []).forEach((account) => {
      const key = `${account.bankCode}|${account.accountNo}`;
      const list = groups.get(key) || [];
      list.push(account);
      groups.set(key, list);
    });
    let accountCount = 0;
    let opening = 0;
    let closing = 0;
    let avgDaily = 0;
    groups.forEach((list) => {
      const overviews = list
        .map((item) => item.overview)
        .filter((item): item is AccountBalanceOverview => Boolean(item?.balanceAvailable))
        .sort((a, b) => String(a.statStart || '').localeCompare(String(b.statStart || '')));
      if (overviews.length === 0) {
        return;
      }
      accountCount += 1;
      opening += Number(overviews[0].openingBalance) || 0;
      closing += Number(overviews[overviews.length - 1].closingBalance) || 0;
      const days = overviews.reduce((sum, item) => sum + (Number(item.statDays) || 0), 0);
      const weighted = overviews.reduce(
        (sum, item) =>
          sum + (Number(item.avgDailyBalance) || 0) * (Number(item.statDays) || 0),
        0
      );
      avgDaily += days > 0 ? weighted / days : 0;
    });
    return accountCount > 0 ? { accountCount, opening, closing, avgDaily } : null;
  }, [analysis]);

  /** 账户清单：同一账号的多份月结单合并为一个账户，余额取最新账单 */
  const holderAccounts = useMemo(() => {
    const groups = new Map<string, AnalysisAccount[]>();
    (analysis?.accounts || []).forEach((account) => {
      const key = `${account.bankCode}|${account.accountNo}`;
      const list = groups.get(key) || [];
      list.push(account);
      groups.set(key, list);
    });
    return Array.from(groups.values())
      .map((list) => {
        const sorted = [...list].sort((a, b) =>
          String(a.endDate || '').localeCompare(String(b.endDate || ''))
        );
        const latest = sorted[sorted.length - 1];
        const overview =
          [...sorted].reverse().map((item) => item.overview).find(Boolean) || null;
        return {
          key: `${latest.bankCode}-${latest.accountNo}`,
          bankName: latest.bankName,
          accountNo: latest.accountNo,
          statementCount: list.length,
          transactionCount: list.reduce((sum, item) => sum + (item.transactionCount || 0), 0),
          startDate:
            list
              .map((item) => item.startDate)
              .filter(Boolean)
              .sort()[0] || '',
          endDate:
            list
              .map((item) => item.endDate)
              .filter(Boolean)
              .sort()
              .pop() || '',
          overview
        };
      })
      .sort(
        (a, b) =>
          a.bankName.localeCompare(b.bankName) || a.accountNo.localeCompare(b.accountNo)
      );
  }, [analysis]);

  /** 指标统计只渲染业务保留的维度与指标，其余分组/指标直接不展示 */
  const metricGroups = useMemo(() => {
    if (!metrics) {
      return [] as RiskMetricGroup[];
    }
    return metrics.groups
      .map((group) => ({
        ...group,
        metrics: group.metrics.filter((metric) =>
          (METRIC_SCOPE[group.code] || []).includes(metric.code)
        )
      }))
      .filter((group) => group.metrics.length > 0);
  }, [metrics]);

  const kwPageRows = (group: KeywordGroupResult) =>
    group.details.slice(0, kwLimits[group.groupId] || KW_DETAIL_PAGE_SIZE);

  /**
   * 关键词命中行：原地弹层查看该笔流水详情，不再跳转账单明细页。
   * 命中行只带汇总字段，按「账单 + 日期 + 方向」取回当日流水后按 id 精确匹配完整记录。
   */
  const openKeywordTxnDetail = async (row: KeywordTxnRow) => {
    if (kwTxnDetailLoadingRef.current) return;
    kwTxnDetailLoadingRef.current = true;
    Taro.showLoading({ title: '加载详情', mask: true });
    const hasDate = /^\d{4}-\d{2}-\d{2}$/.test(row.transDate || '');
    try {
      for (let page = 1; page <= KW_TXN_SCAN_MAX_PAGE; page += 1) {
        const result = await getTransactions({
          statementId: String(row.statementId),
          page,
          size: KW_TXN_SCAN_PAGE_SIZE,
          direction: row.direction === '入' || row.direction === '出' ? row.direction : undefined,
          transDateFrom: hasDate ? row.transDate : undefined,
          transDateTo: hasDate ? row.transDate : undefined
        });
        const hit = result.list.find((item) => item._id === String(row.id));
        if (hit) {
          setKwTxnDetail(hit);
          return;
        }
        if (result.list.length < KW_TXN_SCAN_PAGE_SIZE) break;
      }
      Taro.showToast({ title: '未找到该笔流水详情', icon: 'none' });
    } catch (err) {
      console.error('[Analysis] 关键词流水详情加载失败', err);
      Taro.showToast({ title: (err as Error).message || '详情加载失败', icon: 'none' });
    } finally {
      Taro.hideLoading();
      kwTxnDetailLoadingRef.current = false;
    }
  };

  const renderAccountExpand = (key: string) => {
    const account = holderAccounts.find((item) => item.key === key);
    const overview = account?.overview;
    const interestTotal =
      (overview?.interests.length || 0) + (overview?.interestExpenses.length || 0);

    return (
      <View className={styles.accountExpand}>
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
              {displayAccountNo(item.accountNo)}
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
                  onClick={() => openKeywordTxnDetail(row)}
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
                    {row.transDate} · {row.bankName || '未知银行'} {displayAccountNo(row.accountNo)}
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

  /** 指标明细：逐笔流水；C02/C03 的 BALANCE 类型为每日日终余额 */
  const renderMetricDetail = () => {
    if (metricDetailError) {
      return <Text className={styles.metricDetailHint}>明细加载失败，收起后重试</Text>;
    }
    if (metricDetailLoading && metricDetailRows.length === 0) {
      return <Text className={styles.metricDetailHint}>明细加载中…</Text>;
    }
    if (metricDetailRows.length === 0) {
      return <Text className={styles.metricDetailHint}>暂无明细</Text>;
    }
    const canLoadMore =
      metricDetailTotal > metricDetailRows.length &&
      metricDetailRows.length < METRIC_DETAIL_SIZE_LIMIT;
    return (
      <>
        {metricDetailRows.map((row, index) => (
          <View key={`${row.id}-${index}`} className={styles.metricDetailRow}>
            <View className={styles.metricDetailTop}>
              <Text className={styles.metricDetailDate}>
                {row.transDate || '--'}
                {row.direction === '入' ? ' · 收入' : row.direction === '出' ? ' · 支出' : ''}
              </Text>
              <MoneyText value={row.amount} className={styles.metricDetailAmount} />
            </View>
            <Text className={styles.metricDetailSub}>
              {[row.counterpartyName, row.summary].filter(Boolean).join(' · ') || '--'}
            </Text>
            <Text className={styles.metricDetailSub}>
              {row.bankName || '未知银行'} {displayAccountNo(row.accountNo || '')}
            </Text>
          </View>
        ))}
        {canLoadMore ? (
          <View className={styles.metricDetailMore} onClick={loadMoreMetricDetail}>
            <Text className={styles.metricDetailMoreText}>
              加载更多（已展示 {metricDetailRows.length} / {metricDetailTotal}）
            </Text>
          </View>
        ) : metricDetailTotal > metricDetailRows.length ? (
          <Text className={styles.metricDetailHint}>
            仅展示前 {metricDetailRows.length} 条，指标数值按全量统计
          </Text>
        ) : null}
      </>
    );
  };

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
              </View>
              {!collapsedCards.metrics && (metricsLoading ? (
                <Text className={styles.metricNote}>指标统计加载中…</Text>
              ) : metricsError ? (
                <Text className={styles.metricWarn}>指标统计加载失败（可能无分析权限），不影响上方统计</Text>
              ) : !metrics ? (
                <Text className={styles.metricNote}>暂无指标统计</Text>
              ) : (
                <>
                  {metricGroups.length === 0 ? (
                    <Text className={styles.metricNote}>暂无指标统计</Text>
                  ) : (
                    metricGroups.map((group: RiskMetricGroup) => {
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
                              const expanded = expandedMetricCode === metric.code;
                              const hasDetail = !!METRIC_DETAIL_TYPE[metric.code];
                              return (
                                <View key={metric.code} className={styles.metricRow}>
                                  <View
                                    className={styles.metricLine}
                                    onClick={() => hasDetail && toggleMetricDetail(metric.code)}
                                  >
                                    <Text className={styles.metricName}>
                                      {metric.code} {metric.name}
                                    </Text>
                                    <View className={styles.metricValueWrap}>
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
                                      {hasDetail ? (
                                        <Text
                                          className={classnames(
                                            styles.metricChevron,
                                            expanded && styles.metricChevronOpen
                                          )}
                                        >
                                          ›
                                        </Text>
                                      ) : null}
                                    </View>
                                  </View>
                                  {expanded ? (
                                    <View className={styles.metricDetail}>
                                      {renderMetricDetail()}
                                    </View>
                                  ) : null}
                                </View>
                              );
                            })}
                        </View>
                      );
                    })
                  )}
                </>
              ))}
            </View>

            {/* 账户概览：户名维度余额汇总 + 账户清单（账号保留） */}
            <View className={styles.card}>
              <View className={styles.cardHead}>
                <Text className={styles.cardTitle} onClick={() => toggleCard('overview')}>
                  账户概览
                </Text>
                <Text className={styles.cardSub}>
                  {holderAccounts.length} 个账户 · {analysis.statementCount} 份流水
                </Text>
              </View>
              {!collapsedCards.overview && (
                <>
                  <View className={styles.holderBalance}>
                    <Text className={styles.holderBalanceTitle}>
                      按户名汇总
                      {holderBalance
                        ? ` · ${holderBalance.accountCount} 个账户有余额数据`
                        : ' · 暂无余额数据'}
                    </Text>
                    <View className={styles.balanceGrid}>
                      <View className={styles.balanceCell}>
                        <Text className={styles.cellLabel}>期初余额</Text>
                        {moneyOrDash(holderBalance?.opening ?? null)}
                      </View>
                      <View className={styles.balanceCell}>
                        <Text className={styles.cellLabel}>期末余额</Text>
                        {moneyOrDash(holderBalance?.closing ?? null)}
                      </View>
                      <View className={styles.balanceCell}>
                        <Text className={styles.cellLabel}>日均余额</Text>
                        {moneyOrDash(holderBalance?.avgDaily ?? null)}
                      </View>
                    </View>
                    <Text className={styles.holderBalanceNote}>
                      同名账户合并统计：期初取最早账单、期末取最新账单，日均按各账户账期天数加权后相加
                    </Text>
                  </View>

                  {holderAccounts.length === 0 ? (
                    <EmptyState text="暂无账户数据" />
                  ) : (
                    holderAccounts.map((account) => {
                      const key = account.key;
                      const overview = account.overview;
                      const expanded = expandedAccount === key;
                      return (
                        <View key={key} className={styles.accountItem}>
                          <View className={styles.accountHead}>
                            <Text className={styles.accountBank}>{account.bankName}</Text>
                            <Text className={styles.accountNo}>{displayAccountNo(account.accountNo)}</Text>
                          </View>
                          <Text className={styles.accountMeta}>
                            {account.startDate || '--'} ~ {account.endDate || '--'} ·{' '}
                            {account.statementCount} 份流水 · {account.transactionCount} 笔
                          </Text>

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
                  )}
                </>
              )}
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

      {/* 关键词命中流水详情：原地弹层查看，与账单明细页同一套详情展示 */}
      <TransactionDetailSheet
        visible={kwTxnDetail !== null}
        transaction={kwTxnDetail}
        onClose={() => setKwTxnDetail(null)}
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
