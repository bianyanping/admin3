import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Input, Text, View } from '@tarojs/components';
import Taro, { usePullDownRefresh, useReachBottom, useRouter } from '@tarojs/taro';
import styles from './index.module.scss';
import TransactionItem from '@/components/TransactionItem';
import TransactionDetailSheet from '@/components/TransactionDetailSheet';
import EmptyState from '@/components/EmptyState';
import MoneyText from '@/components/MoneyText';
import RiskTags from '@/components/RiskTags';
import RiskTagSheet, { type RiskSubjectType } from '@/components/RiskTagSheet';
import {
  getCounterpartyAnalysis,
  getCounterpartyDetail,
  getFrequentExpenses,
  getHolderAnalysis,
  getStatementDetail,
  getStatements,
  getTransactions
} from '@/services/api';
import { useAuthStore } from '@/store/auth';
import { useCardCollapse } from '@/hooks/useCardCollapse';
import { useRiskTags } from '@/hooks/useRiskTags';
import type {
  CounterpartyAnalysis,
  CounterpartyDetail,
  FrequentExpenseAnalysis,
  FrequentExpenseRow,
  HolderAnalysis,
  RiskTagItem,
  Statement,
  Transaction
} from '@/types';
import { maskAccount } from '@/utils/format';

/** 首屏与每次加载条数 */
const PAGE_SIZE = 10;
/** 结息/标记扫描分页：逐页取回本账单全部明细，用于识别结息与已标记对象 */
const SCAN_PAGE_SIZE = 200;
const SCAN_MAX_PAGE = 5;
/** 已标记对象首屏展示条数，超出后折叠 */
const MARK_TAG_PREVIEW_SIZE = 8;
/** 往来对象首屏展示条数，超出后折叠 */
const CP_PREVIEW_SIZE = 8;
/** 单个对手逐笔明细最多展示条数 */
const CP_DETAIL_LIMIT = 30;
/** 服务端分页窗口：小程序只展示前若干条，避免一次把全部明细取回 */
const COUNTERPARTY_PAGE_SIZE = 200;
const CP_DETAIL_SIZE_LIMIT = 500;
/** 高频支出对手明细最多展示条数 */
const FE_DETAIL_LIMIT = 30;
/** 高频支出阈值默认值：笔数 > 3 且 支出金额 > 1000（与后端默认一致） */
const FE_MIN_COUNT_DEFAULT = 3;
const FE_MIN_AMOUNT_DEFAULT = 1000;
const FE_PAGE_SIZE_LIMIT = 200;
/** 同名账户识别：按户名分页取回账单，归并出该户名下的全部账户 */
const HOLDER_STATEMENT_SIZE = 100;
const HOLDER_STATEMENT_MAX_PAGE = 3;
/** 户名维度扫描：按关键词取回结息/信用卡还款，无需全量拉取明细 */
const HOLDER_KEYWORD_SCAN_SIZE = 200;
/** 单个户名最多扫描的账单数（同一账户取最新/最早各一份），控制请求量 */
const HOLDER_SCAN_MAX_STATEMENT = 12;

/** 结息逐笔展示项 */
interface InterestRowView {
  key: string;
  transDate: string;
  amount: number;
  counterpartyName: string;
  summary: string;
}

/** 同名账户：按户名从实际流水的账单明细中归并出的账户 */
interface HolderAccount {
  key: string;
  bankName: string;
  accountNo: string;
  transactionCount: number;
  statementCount: number;
  startDate: string;
  endDate: string;
  /** 是否为当前正在查看的账户 */
  current: boolean;
  /** 账户来源：SELF=同名账单账户，CREDIT_CARD=流水中的信用卡还款账户 */
  kind: 'SELF' | 'CREDIT_CARD';
}

/** 卡号/账号归一化：只保留数字与掩码字符 */
const normalizeAccountNo = (raw?: string): string => (raw || '').replace(/[^0-9xX*]/g, '');

/**
 * 从流水中识别信用卡还款账户：摘要/附言/对方名称含「信用卡」的支出即视为还款。
 * 户名为空也计入——只有本人的信用卡才会被本账户还款，不能因缺户名而丢弃；
 * 账号优先取对手账号，其次取文本中的卡号；同一卡号的多笔还款合并为一个账户。
 */
const extractCreditCardAccounts = (rows: Transaction[]): HolderAccount[] => {
  const map = new Map<string, HolderAccount>();
  rows.forEach((row) => {
    const amount = Number(row.amount) || 0;
    const direction = row.direction === '入' || row.direction === '出'
      ? row.direction
      : (amount < 0 ? '出' : '入');
    if (direction !== '出') {
      return;
    }
    const summary = row.summary || '';
    const remark = row.remark || '';
    const name = (row.counterpartyName || '').trim();
    const text = `${summary}${remark}${name}`;
    if (!text.includes('信用卡')) {
      return;
    }
    // 账号：优先对手账号，其次从摘要/附言里取连续卡号
    let accountNo = normalizeAccountNo(row.counterpartyAccount);
    if (!accountNo) {
      const matched = `${summary}${remark}`.match(/[0-9][0-9*\s]{5,}[0-9]/);
      accountNo = matched ? normalizeAccountNo(matched[0]) : '';
    }
    // 超过 24 位的「账号」是解析串段的脏数据，不当作可用账号展示
    if (accountNo.length > 24) {
      accountNo = '';
    }
    const bankName = name.includes('银行') || name.includes('信用卡') ? name : '信用卡还款';
    const key = `CARD|${accountNo || bankName}`;
    const exist = map.get(key);
    if (exist) {
      exist.transactionCount += 1;
      if (row.transDate && (!exist.startDate || row.transDate < exist.startDate)) {
        exist.startDate = row.transDate;
      }
      if (row.transDate && row.transDate > exist.endDate) {
        exist.endDate = row.transDate;
      }
      return;
    }
    map.set(key, {
      key,
      bankName,
      accountNo,
      transactionCount: 1,
      statementCount: 0,
      startDate: row.transDate || '',
      endDate: row.transDate || '',
      current: false,
      kind: 'CREDIT_CARD'
    });
  });
  return Array.from(map.values());
};

/** 本账户结息汇总 */
interface InterestSummary {
  incomeCount: number;
  incomeTotal: number;
  expenseCount: number;
  expenseTotal: number;
  items: InterestRowView[];
}

/**
 * 结息识别口径与后端一致：摘要/对方含「结息」「利息」即命中，
 * 入账计结息收入（含「利息存入」），出账计利息支出；保证金扣款不计入。
 */
const summarizeInterests = (rows: Transaction[]): InterestSummary => {
  const items: InterestRowView[] = [];
  let incomeCount = 0;
  let incomeTotal = 0;
  let expenseCount = 0;
  let expenseTotal = 0;
  rows.forEach((row) => {
    const summary = row.summary || '';
    const text = `${summary}${row.counterpartyName || ''}`;
    if (!text.includes('结息') && !text.includes('利息')) {
      return;
    }
    const amount = Number(row.amount) || 0;
    // 方向缺失或为「其他」时按金额符号兜底，避免漏掉「利息存入」这类入账
    const direction = row.direction === '入' || row.direction === '出'
      ? row.direction
      : (amount < 0 ? '出' : '入');
    const base = {
      key: `${row._id}`,
      transDate: row.transDate || '',
      counterpartyName: row.counterpartyName || '',
      summary
    };
    if (direction === '入') {
      // 保证金扣款入账等虽含「利息」字样，但不是利息收入
      if (summary.includes('保证金') || summary.includes('扣款')) {
        return;
      }
      const income = Math.abs(amount);
      incomeCount += 1;
      incomeTotal += income;
      items.push({ ...base, amount: income });
    } else {
      if (summary.includes('保证金')) {
        return;
      }
      const expense = Math.abs(amount);
      expenseCount += 1;
      expenseTotal += expense;
      items.push({ ...base, amount: -expense });
    }
  });
  // 流水类明细统一按时间倒序
  items.sort((a, b) => b.transDate.localeCompare(a.transDate));
  return { incomeCount, incomeTotal, expenseCount, expenseTotal, items };
};

/** 户名维度结息：汇总后端户名分析里各账户的结息收入与利息支出 */
const summarizeHolderInterests = (analysis: HolderAnalysis): InterestSummary => {
  const items: InterestRowView[] = [];
  analysis.accounts.forEach((account) => {
    const overview = account.overview;
    if (!overview) {
      return;
    }
    overview.interests.forEach((item) => {
      items.push({
        key: `IN-${item.transactionId}`,
        transDate: item.transDate || '',
        amount: Math.abs(Number(item.amount) || 0),
        counterpartyName: item.counterpartyName || '',
        summary: item.summary || ''
      });
    });
    overview.interestExpenses.forEach((item) => {
      items.push({
        key: `OUT-${item.transactionId}`,
        transDate: item.transDate || '',
        amount: -Math.abs(Number(item.amount) || 0),
        counterpartyName: item.counterpartyName || '',
        summary: item.summary || ''
      });
    });
  });
  // 流水类明细统一按时间倒序
  items.sort((a, b) => b.transDate.localeCompare(a.transDate));
  const incomeItems = items.filter((item) => item.amount >= 0);
  const expenseItems = items.filter((item) => item.amount < 0);
  return {
    incomeCount: incomeItems.length,
    incomeTotal: incomeItems.reduce((sum, item) => sum + item.amount, 0),
    expenseCount: expenseItems.length,
    expenseTotal: expenseItems.reduce((sum, item) => sum + Math.abs(item.amount), 0),
    items
  };
};

/**
 * 关键词扫描的账单挑选：同一账户有多份月结单时取最新与最早各一份，
 * 并限制总扫描账单数，避免按户名扫描时请求过多。
 */
const pickScanStatements = (rows: Statement[]): Statement[] => {
  const byAccount = new Map<string, Statement[]>();
  rows.forEach((row) => {
    const key = `${row.bankName || ''}|${row.accountNo || ''}`;
    const list = byAccount.get(key) || [];
    list.push(row);
    byAccount.set(key, list);
  });
  const picked: Statement[] = [];
  byAccount.forEach((list) => {
    const sorted = [...list].sort((a, b) =>
      String(b.endDate || '').localeCompare(String(a.endDate || ''))
    );
    picked.push(sorted[0]);
    if (sorted.length > 1) {
      picked.push(sorted[sorted.length - 1]);
    }
  });
  return picked.slice(0, HOLDER_SCAN_MAX_STATEMENT);
};

/** 同名账户归并：同一账户的多份月结单合并为一个账户，当前查看的账户排最前 */
const groupStatementAccounts = (rows: Statement[], detail: Statement): HolderAccount[] => {
  const map = new Map<string, HolderAccount>();
  rows.forEach((row) => {
    const accountNo = (row.accountNo || '').trim();
    if (!accountNo) {
      return;
    }
    const key = `${row.bankName || ''}|${accountNo}`;
    const exist = map.get(key);
    if (exist) {
      exist.transactionCount += row.transactionCount || 0;
      exist.statementCount += 1;
      if (row.startDate && (!exist.startDate || row.startDate < exist.startDate)) {
        exist.startDate = row.startDate;
      }
      if (row.endDate && row.endDate > exist.endDate) {
        exist.endDate = row.endDate;
      }
      return;
    }
    map.set(key, {
      key,
      bankName: row.bankName || '',
      accountNo,
      transactionCount: row.transactionCount || 0,
      statementCount: 1,
      startDate: row.startDate || '',
      endDate: row.endDate || '',
      current: accountNo === (detail.accountNo || '').trim(),
      kind: 'SELF'
    });
  });
  return Array.from(map.values()).sort((a, b) => Number(b.current) - Number(a.current));
};

/**
 * 账单明细：概要 → 标签 → 往来对象 → 高频支出 → 结息 → 逐笔收支明细。
 *
 * <p>筛选框已移除，改为标签展示；往来对象与高频支出由收支分析页迁入，
 * 收支合计、结息与账户清单均按户名汇总名下所有账户，均排在收支明细之前。
 */
const StatementDetailPage: React.FC = () => {
  const router = useRouter();
  const statementId = router.params?.id || '';

  const [statement, setStatement] = useState<Statement | null>(null);
  const [list, setList] = useState<Transaction[]>([]);
  const [total, setTotal] = useState(0);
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
  const counterpartyTags = useRiskTags('COUNTERPARTY');
  /** 汇总卡片折叠状态，按页面记忆 */
  const { isCardCollapsed, toggleCard } = useCardCollapse('statement-detail');
  const profile = useAuthStore((state) => state.profile);
  const permissions = profile?.permissions || [];
  // 往来对象 / 高频支出依赖收支分析权限，无权限时不展示这两个模块
  const canAnalysis =
    permissions.includes('*') || permissions.includes('bankStatement:analysis');
  // 对手标记：对手库 / 资方库维护权限任一即可
  const canTagCounterparty =
    permissions.includes('*') ||
    permissions.includes('risk:counterparty:manage') ||
    permissions.includes('risk:funder:manage');

  /** 往来对象：按对方户名归并，仅展示同时有收入和支出的对手 */
  const [counterparties, setCounterparties] = useState<CounterpartyAnalysis | null>(null);
  const [cpLoading, setCpLoading] = useState(false);
  const [expandedCp, setExpandedCp] = useState('');
  const [cpDetailMap, setCpDetailMap] = useState<Record<string, CounterpartyDetail>>({});
  const [cpDetailLoading, setCpDetailLoading] = useState('');
  const [showAllCp, setShowAllCp] = useState(false);

  /** 交易对手高频支出：阈值可调，默认笔数 > 3 且 金额 > 1000 */
  const [fe, setFe] = useState<FrequentExpenseAnalysis | null>(null);
  const [feLoading, setFeLoading] = useState(false);
  const [feMinCount, setFeMinCount] = useState(String(FE_MIN_COUNT_DEFAULT));
  const [feMinAmount, setFeMinAmount] = useState(String(FE_MIN_AMOUNT_DEFAULT));
  const [feDetailName, setFeDetailName] = useState('');
  const [feDetail, setFeDetail] = useState<CounterpartyDetail | null>(null);
  const [feDetailLoading, setFeDetailLoading] = useState(false);
  const feTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  /** 本账户结息：结息收入与利息支出（含利息存入） */
  const [interest, setInterest] = useState<InterestSummary | null>(null);
  /** 本账单出现过的对手名称：用于筛出已打过标签的对象 */
  const [scanNames, setScanNames] = useState<string[]>([]);
  const [scanLoading, setScanLoading] = useState(false);
  const [showAllMarked, setShowAllMarked] = useState(false);

  /** 当前账单户名：往来对象、高频支出、户名汇总均按它取数 */
  const holder = statement?.accountHolder || '';
  /** 户名维度分析：收支合计、结息以它为准（无分析权限时回落为账单累加） */
  const [holderAnalysis, setHolderAnalysis] = useState<HolderAnalysis | null>(null);
  /** 户名下的全部账单：用于归并账户、扫描信用卡账户与结息 */
  const [holderStatements, setHolderStatements] = useState<Statement[]>([]);
  /** 同名账单账户：按户名从账单列表中归并 */
  const [statementAccounts, setStatementAccounts] = useState<HolderAccount[]>([]);
  /** 流水中识别出的信用卡还款账户：按户名下全部账单归并 */
  const [flowAccounts, setFlowAccounts] = useState<HolderAccount[]>([]);
  const [accountsLoading, setAccountsLoading] = useState(false);
  const [showAccounts, setShowAccounts] = useState(false);
  /** 已展开完整账号的账户 key */
  const [revealedAccount, setRevealedAccount] = useState('');
  /** 账户清单：同名账单账户 + 流水中的信用卡还款账户（同账号去重） */
  const accounts = [
    ...statementAccounts,
    ...flowAccounts.filter(
      (card) =>
        !statementAccounts.some((account) => {
          if (!card.accountNo || !account.accountNo) {
            return false;
          }
          if (card.accountNo === account.accountNo) {
            return true;
          }
          // 一方为掩码账号时，按同银行 + 后四位判断是否为同一账户
          if (!card.accountNo.includes('*') && !account.accountNo.includes('*')) {
            return false;
          }
          return (
            card.bankName === account.bankName &&
            normalizeAccountNo(card.accountNo).slice(-4) ===
              normalizeAccountNo(account.accountNo).slice(-4)
          );
        })
    )
  ];
  /** 已标记对象：只保留确实带标签的对手，不展示未标记项 */
  const markedSubjects = scanNames.filter((name) => counterpartyTags.tagsFor(name).length > 0);

  /**
   * 户名维度收支合计：优先取后端户名分析（与收支分析页同口径，剔除同名内部划转），
   * 未取到时按同名账户账单累加兜底，最后回落当前账单，避免首屏空白。
   */
  const holderSummary = useMemo(() => {
    if (holderAnalysis) {
      return {
        statementCount: holderAnalysis.statementCount,
        transactionCount: holderAnalysis.transactionCount,
        totalIncome: holderAnalysis.totalIncome,
        totalExpense: holderAnalysis.totalExpense,
        startDate: holderAnalysis.startDate || '',
        endDate: holderAnalysis.endDate || ''
      };
    }
    if (holderStatements.length > 0) {
      return {
        statementCount: holderStatements.length,
        transactionCount: holderStatements.reduce(
          (sum, row) => sum + (row.transactionCount || 0),
          0
        ),
        totalIncome: holderStatements.reduce(
          (sum, row) => sum + (Number(row.totalIncome) || 0),
          0
        ),
        totalExpense: holderStatements.reduce(
          (sum, row) => sum + (Number(row.totalExpense) || 0),
          0
        ),
        startDate:
          holderStatements
            .map((row) => row.startDate)
            .filter(Boolean)
            .sort()[0] || '',
        endDate:
          holderStatements
            .map((row) => row.endDate)
            .filter(Boolean)
            .sort()
            .pop() || ''
      };
    }
    return {
      statementCount: statement ? 1 : 0,
      transactionCount: statement?.transactionCount ?? 0,
      totalIncome: statement?.totalIncome ?? 0,
      totalExpense: statement?.totalExpense ?? 0,
      startDate: statement?.startDate || '',
      endDate: statement?.endDate || ''
    };
  }, [holderAnalysis, holderStatements, statement]);

  /** 携带当前流水单户名与账期进入分析页，直接展示该客户的分析结果 */
  const handleAnalysis = () => {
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
    async (nextPage: number, reset = false) => {
      if (!statementId || loadingRef.current) return;
      loadingRef.current = true;
      setLoading(true);

      try {
        const result = await getTransactions({
          statementId,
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
    [counterpartyTags.load, statementId]
  );

  /** 往来对象加载：按当前户名统计，失败不阻塞明细 */
  const loadCounterparties = async (holderName: string) => {
    if (!holderName) {
      setCounterparties(null);
      return;
    }
    setCpLoading(true);
    try {
      const data = await getCounterpartyAnalysis(holderName, 1, COUNTERPARTY_PAGE_SIZE);
      setCounterparties(data);
      counterpartyTags.load(data.items.map((item) => item.displayName));
    } catch (err) {
      console.error('[StatementDetail] 往来对象加载失败', err);
      setCounterparties(null);
    } finally {
      setCpLoading(false);
    }
  };

  /** 高频支出加载：阈值由页面输入决定 */
  const loadFrequentExpenses = async (
    holderName: string,
    minCount: number,
    minAmount: number
  ) => {
    if (!holderName) {
      setFe(null);
      return;
    }
    setFeLoading(true);
    try {
      const data = await getFrequentExpenses({
        accountHolder: holderName,
        minCount,
        minAmount,
        page: 1,
        size: FE_PAGE_SIZE_LIMIT
      });
      setFe(data);
      counterpartyTags.load(data.items.map((item) => item.displayName));
    } catch (err) {
      console.error('[StatementDetail] 高频支出加载失败', err);
      setFe(null);
    } finally {
      setFeLoading(false);
    }
  };

  /** 阈值输入兜底：非法或负数回落到默认值 */
  const parseFeMinCount = (raw: string): number => {
    const value = Number.parseInt(raw, 10);
    return Number.isFinite(value) && value >= 0 ? value : FE_MIN_COUNT_DEFAULT;
  };
  const parseFeMinAmount = (raw: string): number => {
    const value = Number(raw);
    return Number.isFinite(value) && value >= 0 ? value : FE_MIN_AMOUNT_DEFAULT;
  };

  /** 阈值改动后防抖 400ms 刷新，避免连续输入重复请求 */
  const handleFeThresholdChange = (countText: string, amountText: string) => {
    setFeMinCount(countText);
    setFeMinAmount(amountText);
    if (feTimerRef.current) {
      clearTimeout(feTimerRef.current);
    }
    feTimerRef.current = setTimeout(() => {
      feTimerRef.current = null;
      loadFrequentExpenses(holder, parseFeMinCount(countText), parseFeMinAmount(amountText));
    }, 400);
  };

  /**
   * 扫描本账单全部明细：汇总结息（含利息存入），
   * 并取回出现过的对手名称，用于只展示确实打过标签的对象。
   */
  /**
   * 扫描当前账单全部明细：取回出现过的对手名称，
   * 用于只展示确实打过标签的对象（标签按当前账户维度）。
   */
  const loadScan = async () => {
    if (!statementId) {
      return;
    }
    setScanLoading(true);
    try {
      const rows: Transaction[] = [];
      let page = 1;
      while (page <= SCAN_MAX_PAGE) {
        const result = await getTransactions({ statementId, page, size: SCAN_PAGE_SIZE });
        rows.push(...result.list);
        if (result.list.length < SCAN_PAGE_SIZE || rows.length >= result.total) {
          break;
        }
        page += 1;
      }
      const names = Array.from(
        new Set(rows.map((row) => (row.counterpartyName || '').trim()).filter(Boolean))
      );
      setScanNames(names);
      counterpartyTags.load(names);
    } catch (err) {
      console.error('[StatementDetail] 标记扫描失败', err);
      setScanNames([]);
    } finally {
      setScanLoading(false);
    }
  };

  /** 户名下的全部账单：接口按「包含」匹配，这里只保留户名完全一致的账单 */
  const fetchHolderStatements = async (holderName: string): Promise<Statement[]> => {
    const rows: Statement[] = [];
    for (let page = 1; page <= HOLDER_STATEMENT_MAX_PAGE; page += 1) {
      const result = await getStatements({
        accountHolder: holderName,
        page,
        size: HOLDER_STATEMENT_SIZE
      });
      rows.push(...result.list);
      if (result.list.length < HOLDER_STATEMENT_SIZE || rows.length >= result.total) {
        break;
      }
    }
    return rows.filter((row) => (row.accountHolder || '').trim() === holderName);
  };

  /** 信用卡还款账户：按户名扫描各账单的还款流水，同卡号合并，保证账号清单口径一致 */
  const loadHolderCreditCards = async (rows: Statement[]): Promise<HolderAccount[]> => {
    const collected: Transaction[] = [];
    await Promise.all(
      pickScanStatements(rows).map(async (row) => {
        try {
          const result = await getTransactions({
            statementId: row._id,
            direction: '出',
            keyword: '信用卡',
            page: 1,
            size: HOLDER_KEYWORD_SCAN_SIZE
          });
          collected.push(...result.list);
        } catch (err) {
          console.error('[StatementDetail] 信用卡还款账户扫描失败', row._id, err);
        }
      })
    );
    return extractCreditCardAccounts(collected);
  };

  /** 结息兜底：无分析权限时按户名逐账单取回结息/利息流水再汇总 */
  const loadHolderInterests = async (rows: Statement[]): Promise<InterestSummary> => {
    const merged = new Map<string, Transaction>();
    await Promise.all(
      pickScanStatements(rows).map(async (row) => {
        for (const keyword of ['结息', '利息']) {
          try {
            const result = await getTransactions({
              statementId: row._id,
              keyword,
              page: 1,
              size: HOLDER_KEYWORD_SCAN_SIZE
            });
            result.list.forEach((item) => merged.set(item._id, item));
          } catch (err) {
            console.error('[StatementDetail] 结息扫描失败', row._id, keyword, err);
          }
        }
      })
    );
    return summarizeInterests(Array.from(merged.values()));
  };

  /**
   * 户名维度数据：账户归并、收支合计、结息与信用卡还款账户。
   * 统计口径与收支分析页一致，账号仍保留在账户清单中。
   */
  const loadHolderScope = async (detail: Statement) => {
    const holderName = (detail.accountHolder || '').trim();
    if (!holderName) {
      setHolderAnalysis(null);
      setHolderStatements([]);
      setStatementAccounts([]);
      setFlowAccounts([]);
      setInterest(null);
      return;
    }
    setAccountsLoading(true);
    try {
      const rows = await fetchHolderStatements(holderName);
      setHolderStatements(rows);
      setStatementAccounts(groupStatementAccounts(rows, detail));
      const [analysis, cards] = await Promise.all([
        canAnalysis
          ? getHolderAnalysis(holderName).catch((err) => {
              console.error('[StatementDetail] 户名分析加载失败', err);
              return null;
            })
          : Promise.resolve(null),
        loadHolderCreditCards(rows)
      ]);
      setHolderAnalysis(analysis);
      setFlowAccounts(cards);
      setInterest(analysis ? summarizeHolderInterests(analysis) : await loadHolderInterests(rows));
    } catch (err) {
      console.error('[StatementDetail] 户名账户加载失败', err);
      setHolderAnalysis(null);
      setHolderStatements([]);
      setStatementAccounts([]);
      setFlowAccounts([]);
      setInterest(null);
    } finally {
      setAccountsLoading(false);
    }
  };

  /** 展开/收起往来对象逐笔明细：首次展开时按当前户名拉取 */  const toggleCounterparty = async (name: string) => {
    if (expandedCp === name) {
      setExpandedCp('');
      return;
    }
    setExpandedCp(name);
    if (cpDetailMap[name]) return;
    setCpDetailLoading(name);
    try {
      const detail = await getCounterpartyDetail(
        name,
        holder || undefined,
        1,
        CP_DETAIL_SIZE_LIMIT
      );
      setCpDetailMap((prev) => ({ ...prev, [name]: detail }));
    } catch (err) {
      console.error('[StatementDetail] 对手逐笔明细加载失败', err);
      Taro.showToast({ title: '逐笔明细加载失败', icon: 'none' });
    } finally {
      setCpDetailLoading('');
    }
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
      setFeDetail(
        await getCounterpartyDetail(row.name, holder || undefined, 1, CP_DETAIL_SIZE_LIMIT)
      );
    } catch (err) {
      console.error('[StatementDetail] 高频支出对手明细加载失败', err);
      Taro.showToast({ title: '明细加载失败', icon: 'none' });
    } finally {
      setFeDetailLoading(false);
    }
  };

  useEffect(() => {
    if (!statementId) {
      Taro.showToast({ title: '缺少账单参数', icon: 'none' });
      return;
    }
    getStatementDetail(statementId)
      .then((data) => {
        setStatement(data);
        loadHolderScope(data);
        if (canAnalysis && data.accountHolder) {
          loadCounterparties(data.accountHolder);
          loadFrequentExpenses(
            data.accountHolder,
            FE_MIN_COUNT_DEFAULT,
            FE_MIN_AMOUNT_DEFAULT
          );
        }
      })
      .catch((err) => console.error('[StatementDetail] 汇总信息加载失败', err));
    loadScan();
    fetchList(1, true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [statementId]);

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
    await fetchList(1, true);
    Taro.stopPullDownRefresh();
  });

  useReachBottom(() => {
    if (finishedRef.current || loadingRef.current) return;
    fetchList(pageRef.current + 1);
  });

  /** 已标记对象：只展示打标过的对手，支持就地改标 */
  const renderMarkedTags = () => {
    if (scanLoading) {
      return <Text className={styles.cpEmpty}>识别中...</Text>;
    }
    if (markedSubjects.length === 0) {
      return <Text className={styles.cpEmpty}>当前账户暂无已标记对象</Text>;
    }
    const items = showAllMarked
      ? markedSubjects
      : markedSubjects.slice(0, MARK_TAG_PREVIEW_SIZE);
    return (
      <>
        {items.map((name) => (
          <View key={name} className={styles.markRow}>
            <Text className={styles.markName}>{name}</Text>
            <RiskTags tags={counterpartyTags.tagsFor(name)} />
            {canTagCounterparty ? (
              <Text
                className={styles.cpTagAction}
                onClick={() =>
                  setTagTarget({
                    subjectType: 'COUNTERPARTY',
                    subjectKey: name,
                    tags: counterpartyTags.tagsFor(name)
                  })
                }
              >
                改标
              </Text>
            ) : null}
          </View>
        ))}
        {markedSubjects.length > MARK_TAG_PREVIEW_SIZE ? (
          <View className={styles.cpToggle} onClick={() => setShowAllMarked(!showAllMarked)}>
            <Text className={styles.cpToggleText}>
              {showAllMarked ? '收起' : `查看全部 ${markedSubjects.length} 个`}
            </Text>
          </View>
        ) : null}
      </>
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
                      ) : (
                        <>
                          {(detail?.items || []).slice(0, CP_DETAIL_LIMIT).map((item) => (
                            <View key={item.id} className={styles.cpDetailRow}>
                              <View className={styles.cpDetailTop}>
                                <Text className={styles.cpDetailDate}>
                                  {item.transDate || '--'}
                                </Text>
                                <Text
                                  className={
                                    item.direction === '入' ? styles.cellIncome : styles.cellExpense
                                  }
                                >
                                  {item.direction === '入' ? '收入' : '支出'}{' '}
                                  <MoneyText value={item.amount} />
                                </Text>
                              </View>
                              <Text className={styles.cpDetailSub}>
                                对方账号 {maskAccount(item.counterpartyAccount)}
                              </Text>
                              <Text className={styles.cpDetailSub}>
                                {item.summary || '--'}
                              </Text>
                            </View>
                          ))}
                          {(detail?.items || []).length > CP_DETAIL_LIMIT ? (
                            <Text className={styles.cpDetailMore}>
                              共 {detail?.items.length} 笔，仅展示最近 {CP_DETAIL_LIMIT} 笔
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
            支出 {fe.scannedExpenseCount} 笔 · 空户名排除 {fe.excludedBlankCount} 笔 ·
            同名内部划转剔除 {fe.excludedSelfTransferCount} 笔 /{' '}
            <MoneyText value={fe.excludedSelfTransferAmount} />
          </Text>

          {fe.items.length === 0 ? (
            <EmptyState text="没有满足阈值的高频支出对手，可调低笔数或金额阈值" />
          ) : (
            fe.items.map((row) => {
              const open = feDetailName === row.displayName;
              const rows = (feDetail?.items || [])
                .filter((item) => item.direction === '出')
                .sort((a, b) =>
                  String(b.transDate || '').localeCompare(String(a.transDate || ''))
                );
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
                    <Text
                      className={styles.cpToggleText}
                      onClick={() => toggleFrequentDetail(row)}
                    >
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
                            <View key={item.id} className={styles.cpDetailRow}>
                              <View className={styles.cpDetailTop}>
                                <Text className={styles.cpDetailDate}>
                                  {item.transDate || '--'}
                                </Text>
                                <Text className={styles.cellExpense}>
                                  支出 <MoneyText value={item.amount} />
                                </Text>
                              </View>
                              <Text className={styles.cpDetailSub}>
                                对方账号 {maskAccount(item.counterpartyAccount)}
                              </Text>
                              <Text className={styles.cpDetailSub}>
                                {item.summary || '--'}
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

  const renderInterests = () => {
    if (!interest) {
      return (
        <Text className={styles.cpEmpty}>
          {accountsLoading ? '统计中...' : '该户名暂无结息数据'}
        </Text>
      );
    }
    return (
      <>
        <View className={styles.cpStats}>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>结息收入</Text>
            <MoneyText value={interest.incomeTotal} className={styles.cellIncome} />
            <Text className={styles.cpCount}>{interest.incomeCount} 笔</Text>
          </View>
          <View className={styles.cpStat}>
            <Text className={styles.cellLabel}>利息支出</Text>
            <MoneyText value={interest.expenseTotal} className={styles.cellExpense} />
            <Text className={styles.cpCount}>{interest.expenseCount} 笔</Text>
          </View>
        </View>
        <Text className={styles.cpMeta}>
          按户名汇总名下账户；按摘要/对方含「结息」「利息」识别（含利息存入），保证金扣款不计入
        </Text>

        {interest.items.length === 0 ? (
          <EmptyState text="该户名暂无结息记录" />
        ) : (
          interest.items.map((item) => {
            const isIncome = item.amount >= 0;
            return (
              <View key={item.key} className={styles.interestItem}>
                <Text className={styles.interestDate}>{item.transDate || '--'}</Text>
                <Text className={styles.interestName}>
                  {item.counterpartyName || '--'} · {item.summary || '--'}
                </Text>
                <MoneyText
                  signed
                  value={item.amount}
                  className={isIncome ? styles.interestAmountIncome : styles.interestAmountExpense}
                />
              </View>
            );
          })
        )}
      </>
    );
  };

  return (
    <View className={styles.page}>
      <View className={styles.summaryCard}>
        <View className={styles.cardHead}>
          <Text className={styles.bank} onClick={() => toggleCard('summary')}>
            {statement?.accountHolder || '--'}
          </Text>
          {canAnalysis ? (
            <View className={styles.analysisLink} onClick={handleAnalysis}>
              <Text className={styles.analysisLinkText}>收支分析</Text>
            </View>
          ) : null}
        </View>
        {!isCardCollapsed('summary') && (
          <>
            <Text className={styles.holder}>
              按户名汇总 · {accounts.length} 个账户 · {holderSummary.statementCount} 份流水
            </Text>
            <View className={styles.accountRow}>
              <Text className={styles.account}>
                当前账户 {statement?.bankName || '--'} {maskAccount(statement?.accountNo)}
              </Text>
              {!accountsLoading && accounts.length > 0 ? (
                <View className={styles.accountChip} onClick={() => setShowAccounts(!showAccounts)}>
                  <Text className={styles.accountChipText}>共 {accounts.length} 个账户</Text>
                  <Text className={styles.accountChipAction}>
                    {showAccounts ? '收起' : '查看'}
                  </Text>
                </View>
              ) : null}
            </View>
            {showAccounts && accounts.length > 0 ? (
              <View className={styles.accountPanel}>
                {accounts.map((acc) => (
                  <View
                    key={acc.key}
                    className={styles.accountItem}
                    onClick={() =>
                      setRevealedAccount(revealedAccount === acc.key ? '' : acc.key)
                    }
                  >
                    <View className={styles.accountItemHead}>
                      <View className={styles.accountItemBankRow}>
                        <Text className={styles.accountItemBank}>{acc.bankName || '未知银行'}</Text>
                        {acc.kind === 'CREDIT_CARD' ? (
                          <Text className={styles.accountKindTag}>信用卡</Text>
                        ) : null}
                      </View>
                      <Text className={styles.accountItemNo}>
                        {!acc.accountNo
                          ? '未提供账号'
                          : revealedAccount === acc.key
                            ? acc.accountNo
                            : maskAccount(acc.accountNo)}
                      </Text>
                    </View>
                    <Text className={styles.accountItemMeta}>
                      {acc.kind === 'CREDIT_CARD'
                        ? `信用卡还款 ${acc.transactionCount} 笔`
                        : `${acc.statementCount} 份流水 · ${acc.transactionCount} 笔`}
                      {acc.current ? ' · 当前账户' : ''}
                    </Text>
                  </View>
                ))}
                <Text className={styles.accountHint}>点击账户可查看完整账号</Text>
              </View>
            ) : null}
            <View className={styles.periodRow}>
              <Text className={styles.period}>
                {holderSummary.startDate || '--'} ~ {holderSummary.endDate || '--'}
              </Text>
              <Text className={styles.count}>{holderSummary.transactionCount} 笔</Text>
            </View>
            <Text className={styles.holderHint}>
              按户名汇总名下 {accounts.length} 个账户
              {holderAnalysis ? '，同名账户内部划转不计入收支' : ''}
              {holderAnalysis?.excludedSelfTransferCount
                ? `（已剔除 ${holderAnalysis.excludedSelfTransferCount} 笔）`
                : ''}
            </Text>
            <View className={styles.amountRow}>
              <View className={styles.amountItem}>
                <Text className={styles.amountLabel}>总收入</Text>
                <MoneyText value={holderSummary.totalIncome} className={styles.income} />
              </View>
              <View className={styles.amountLine} />
              <View className={styles.amountItem}>
                <Text className={styles.amountLabel}>总支出</Text>
                <MoneyText value={holderSummary.totalExpense} className={styles.expense} />
              </View>
            </View>
            <Text className={styles.amountHint}>金额已缩写，点击金额查看完整数字</Text>
          </>
        )}
      </View>

      {/* 标签：只展示当前账户中已经打过标签的对象，不展示未标记项 */}
      <View className={styles.sectionCard}>
        <View className={styles.sectionHead}>
          <Text className={styles.sectionTitle} onClick={() => toggleCard('tags')}>
            标签
          </Text>
          <Text className={styles.sectionSub}>
            {scanLoading
              ? '识别中...'
              : markedSubjects.length > 0
                ? `当前账户已标记 ${markedSubjects.length} 个对象`
                : '当前账户暂无标记'}
          </Text>
        </View>
        {!isCardCollapsed('tags') && renderMarkedTags()}
      </View>

      {/* 结息：按户名汇总名下所有账户，紧跟标签之后 */}
      <View className={styles.sectionCard}>
        <View className={styles.sectionHead}>
          <Text className={styles.sectionTitle} onClick={() => toggleCard('interest')}>
            结息
          </Text>
          <Text className={styles.sectionSub}>
            {interest
              ? `收入 ${interest.incomeCount} 笔 · 支出 ${interest.expenseCount} 笔`
              : accountsLoading
                ? '统计中...'
                : '--'}
          </Text>
        </View>
        {!isCardCollapsed('interest') && renderInterests()}
      </View>

      {/* 往来对象：自收支分析迁入，排在收支明细之前 */}
      {canAnalysis ? (
        <View className={styles.sectionCard}>
          <View className={styles.sectionHead}>
            <Text className={styles.sectionTitle} onClick={() => toggleCard('cp')}>
              往来对象
            </Text>
            <Text className={styles.sectionSub}>
              {counterparties
                ? `往来对象 ${counterparties.counterpartyCount} 个 · 双向 ${counterparties.dualCount} 个`
                : cpLoading
                  ? '统计中...'
                  : '--'}
            </Text>
          </View>
          {!isCardCollapsed('cp') && renderCounterparties()}
        </View>
      ) : null}

      {/* 高频支出：自收支分析迁入，排在收支明细之前 */}
      {canAnalysis ? (
        <View className={styles.sectionCard}>
          <View className={styles.sectionHead}>
            <Text className={styles.sectionTitle} onClick={() => toggleCard('fe')}>
              高频支出
            </Text>
            <Text className={styles.sectionSub}>
              {fe ? `命中 ${fe.counterpartyCount} 个对手` : feLoading ? '统计中...' : '--'}
            </Text>
          </View>
          {!isCardCollapsed('fe') && renderFrequentExpenses()}
        </View>
      ) : null}

      <View className={styles.sectionCard}>
        <View className={styles.sectionHead}>
          <Text className={styles.sectionTitle} onClick={() => toggleCard('list')}>
            收支明细
          </Text>
          <Text className={styles.sectionSub}>
            当前账户 · 已加载 {list.length} / 共 {total} 笔
          </Text>
        </View>
        {!isCardCollapsed('list') && (
          <>
            <View>
              {list.length === 0 && !loading ? (
                <EmptyState text="暂无收支记录" />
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
      </View>

      {/* 明细详情：完整字段 + 单字段复制 */}
      <TransactionDetailSheet
        visible={detailTx !== null}
        transaction={detailTx}
        onClose={() => setDetailTx(null)}
      />

      {/* 风险标记弹层：按对手名称打标/改标 */}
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
          counterpartyTags.update(tagTarget.subjectKey, next);
          setTagTarget({ ...tagTarget, tags: next });
        }}
      />
    </View>
  );
};

export default StatementDetailPage;
