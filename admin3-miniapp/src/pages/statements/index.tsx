import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Input, Text, View } from '@tarojs/components';
import Taro, { useDidShow, usePullDownRefresh, useReachBottom } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import StatementCard from '@/components/StatementCard';
import EmptyState from '@/components/EmptyState';
import BankPicker from '@/components/BankPicker';
import PasswordPrompt from '@/components/PasswordPrompt';
import type { BankOption } from '@/constants/banks';
import { deleteStatement, getStatements } from '@/services/api';
import { AUTO_UPLOAD_KEY } from '@/config';
import { useRiskTags } from '@/hooks/useRiskTags';
import { useAuthStore } from '@/store/auth';
import type { Statement } from '@/types';
import {
  isUploadCanceled,
  pickStatementFile,
  showImportResult,
  uploadStatementWithPrompt
} from '@/utils/statementUpload';
import {
  beginUploadTask,
  endUploadTask,
  getUploadTask,
  subscribeUploadTask,
  updateUploadTask,
  uploadElapsedSeconds,
  uploadStageText
} from '@/utils/uploadTaskStore';
import type { UploadTaskState } from '@/utils/uploadTaskStore';

const PAGE_SIZE = 10;

const BANK_FILTERS = [
  { label: '全部', value: '' },
  { label: '建设银行', value: 'CCB' },
  { label: '农业银行', value: 'ABCHX' },
  { label: '中国银行', value: 'BOC' },
  { label: '邮储银行', value: 'PSBC' },
  { label: '广西农商联合银行', value: 'GXRCB' },
  { label: '桂林银行', value: 'GLYH' },
  { label: '柳州银行', value: 'LZYH' },
  { label: '民生银行', value: 'CMBC' },
  { label: '兴业银行', value: 'CIB' },
  { label: '招商银行', value: 'CMB' },
  { label: '平安银行', value: 'PAB' },
  { label: '微信支付', value: 'WECHAT' },
  { label: '其他银行', value: 'GENERIC' }
];

interface FilterOverride {
  keyword?: string;
  bankCode?: string;
}

const StatementsPage: React.FC = () => {
  const [keyword, setKeyword] = useState('');
  const [bankCode, setBankCode] = useState('');
  const [list, setList] = useState<Statement[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  /** 全局上传任务状态：上传/解析期间不弹全屏 loading，只在顶部展示非阻塞状态行 */
  const [task, setTask] = useState<UploadTaskState>(() => getUploadTask());
  /** 已等待秒数：本地计时刷新，不额外请求接口 */
  const [elapsed, setElapsed] = useState(0);
  const uploading = task.active;
  /** 上一次任务是否在进行中：用于任务结束时自动刷新列表（无论在哪一页发起） */
  const prevTaskActiveRef = useRef(task.active);
  const [selectedBank, setSelectedBank] = useState<BankOption | null>(null);
  const [bankPickerMode, setBankPickerMode] = useState<'pre' | 'fallback' | null>(null);
  const bankResolver = useRef<((code: string | null) => void) | null>(null);
  const pageRef = useRef(1);
  const finishedRef = useRef(false);
  const loadingRef = useRef(false);
  const customerTags = useRiskTags('CUSTOMER');
  const profile = useAuthStore((state) => state.profile);
  const permissions = profile?.permissions || [];
  const canAnalysis =
    permissions.includes('*') || permissions.includes('bankStatement:analysis');

  const fetchList = useCallback(
    async (nextPage: number, reset = false, override: FilterOverride = {}) => {
      if (loadingRef.current) return;
      loadingRef.current = true;
      setLoading(true);

      const activeKeyword = override.keyword !== undefined ? override.keyword : keyword;
      const activeBank = override.bankCode !== undefined ? override.bankCode : bankCode;

      try {
        const result = await getStatements({
          keyword: activeKeyword.trim() || undefined,
          bankCode: activeBank || undefined,
          page: nextPage,
          size: PAGE_SIZE
        });
        console.info('[Statements] 列表加载完成', {
          page: nextPage,
          size: result.list.length,
          total: result.total
        });
        setList((prev) => (reset ? result.list : [...prev, ...result.list]));
        setTotal(result.total);
        customerTags.load(result.list.map((item) => item.accountHolder));
        pageRef.current = nextPage;
        finishedRef.current = result.list.length < PAGE_SIZE;
      } catch (err) {
        console.error('[Statements] 列表加载失败', err);
        Taro.showToast({ title: '加载失败，请重试', icon: 'none' });
      } finally {
        loadingRef.current = false;
        setLoading(false);
      }
    },
    [bankCode, keyword]
  );

  useEffect(() => {
    fetchList(1, true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  /** 订阅全局上传任务：任务在页面之外继续，这里实时同步到顶部状态行 */
  useEffect(() => subscribeUploadTask(setTask), []);

  /** 任务进行中每秒刷新「已等待 X 秒」，不请求接口 */
  useEffect(() => {
    if (!task.active) {
      setElapsed(0);
      return;
    }
    setElapsed(uploadElapsedSeconds());
    const timer = setInterval(() => setElapsed(uploadElapsedSeconds()), 1000);
    return () => clearInterval(timer);
  }, [task.active, task.startedAt]);

  /** 任务结束（成功或失败）后自动刷新列表，用户无需手动下拉 */
  useEffect(() => {
    const wasActive = prevTaskActiveRef.current;
    prevTaskActiveRef.current = task.active;
    if (wasActive && !task.active) {
      fetchList(1, true);
    }
  }, [task.active, fetchList]);

  const handleSearch = () => {
    fetchList(1, true, { keyword });
  };

  /** 删除流水单：二次确认后调用后端，成功回到第一页刷新 */
  const handleDelete = useCallback(
    async (statement: Statement) => {
      const res = await Taro.showModal({
        title: '删除账单',
        content: `确定删除「${statement.accountHolder}」${statement.bankName} ${statement.startDate} ~ ${statement.endDate} 的账单吗？关联收支明细会一并删除，且不可恢复。`,
        confirmText: '删除',
        confirmColor: '#f53f3f'
      });
      if (!res.confirm) return;
      try {
        await deleteStatement(statement._id);
        Taro.showToast({ title: '已删除', icon: 'success' });
        await fetchList(1, true);
      } catch (err) {
        console.error('[Statements] 删除账单失败', err);
        Taro.showToast({ title: (err as Error).message || '删除失败', icon: 'none' });
      }
    },
    [fetchList]
  );

  const handleBankChange = (value: string) => {
    setBankCode(value);
    fetchList(1, true, { bankCode: value });
  };

  /** 识别不到银行时，用可搜索的面板让用户选择 */
  const askBank = useCallback(
    () =>
      new Promise<string | null>((resolve) => {
        bankResolver.current = resolve;
        setBankPickerMode('fallback');
      }),
    []
  );

  const handleBankSelect = useCallback(
    (bank: BankOption) => {
      const mode = bankPickerMode;
      setBankPickerMode(null);
      if (mode === 'pre') {
        // 选「自动识别」时清空预设
        setSelectedBank(bank.value ? bank : null);
        return;
      }
      const resolve = bankResolver.current;
      bankResolver.current = null;
      resolve?.(bank.value || null);
    },
    [bankPickerMode]
  );

  const handleBankCancel = useCallback(() => {
    setBankPickerMode(null);
    const resolve = bankResolver.current;
    bankResolver.current = null;
    resolve?.(null);
  }, []);

  /** 上传流水文件（PDF / 图片）：从微信聊天记录选择文件 → 后端解析入库 → 刷新列表 */
  const handleUpload = async () => {
    // 已有任务在跑（含切页返回、首页入口重复触发）：不重复提交
    if (getUploadTask().active) return;
    const file = await pickStatementFile();
    if (!file) return;

    beginUploadTask(file.name);
    try {
      const result = await uploadStatementWithPrompt(file, {
        bankCode: selectedBank?.value,
        askBank,
        // 进度只更新全局状态，由页面顶部状态行渲染，不再弹全屏 loading
        onProgress: updateUploadTask
      });
      // 结束后由「任务结束」effect 自动刷新列表，这里直接给入库摘要
      endUploadTask();
      showImportResult(result);
    } catch (err) {
      endUploadTask();
      // 用户在选择银行 / 密码弹层里点了「取消」：静默结束，不弹上传失败
      if (isUploadCanceled(err)) return;
      const message = (err as Error).message || '请稍后重试';
      Taro.showModal({
        title: /解析/.test(message) ? '解析未完成' : '上传失败',
        content: `${message}\n\n请点击上传重新尝试。`,
        showCancel: false,
        confirmText: '知道了'
      });
    }
  };

  /** 首页「上传流水」入口跳转过来后，自动唤起一次文件选择 */
  useDidShow(() => {
    // 恢复仍在进行中的任务：状态行从全局 store 同步，切页回来不会丢失进度
    const current = getUploadTask();
    setTask(current);
    setElapsed(uploadElapsedSeconds());

    try {
      if (!Taro.getStorageSync(AUTO_UPLOAD_KEY)) return;
      Taro.removeStorageSync(AUTO_UPLOAD_KEY);
      // 已有任务在解析时忽略本次自动上传，避免重复提交
      if (current.active) return;
      handleUpload();
    } catch (err) {
      console.error('[Statements] 自动上传入口处理失败', err);
    }
  });

  usePullDownRefresh(async () => {
    await fetchList(1, true);
    Taro.stopPullDownRefresh();
  });

  useReachBottom(() => {
    if (finishedRef.current || loadingRef.current) return;
    fetchList(pageRef.current + 1);
  });

  const openDetail = (statement: Statement) => {
    Taro.navigateTo({ url: `/pages/statement-detail/index?id=${statement._id}` });
  };

  return (
    <View className={styles.page}>
      {/* 顶部非阻塞任务状态：上传/解析期间不遮挡页面，可继续浏览列表、切换筛选 */}
      {task.active ? (
        <View className={styles.taskBar}>
          <View className={styles.taskHead}>
            <View className={styles.taskDot} />
            <Text className={styles.taskText}>{uploadStageText(task)}</Text>
            <Text className={styles.taskElapsed}>已等待 {elapsed} 秒</Text>
          </View>
          <Text className={styles.taskTip}>
            {task.stage === 'poll'
              ? '扫描件 OCR 约需 1~3 分钟，可继续浏览列表或切换筛选'
              : '上传完成后自动解析入库，结束后自动刷新列表'}
          </Text>
          <View className={styles.taskTrack}>
            <View className={styles.taskIndicator} />
          </View>
        </View>
      ) : null}

      {/* 流水单分析入口：与 Web 一致，按 bankStatement:analysis 权限显隐 */}
      {canAnalysis ? (
        <View
          className={styles.analysisEntry}
          onClick={() => Taro.navigateTo({ url: '/pages/analysis/index' })}
        >
          <View className={styles.analysisEntryLeft}>
            <Text className={styles.analysisEntryTitle}>收支分析</Text>
            <Text className={styles.analysisEntryDesc}>
              按户名汇总总收入/支出、账户概览、往来对象与关键词匹配
            </Text>
          </View>
          <Text className={styles.analysisEntryArrow}>›</Text>
        </View>
      ) : null}

      {/* 上传前可选指定银行，默认自动识别 */}
      <View className={styles.uploadBankBar} onClick={() => setBankPickerMode('pre')}>
        <Text className={styles.uploadBankLabel}>账单所属银行</Text>
        <Text className={styles.uploadBankValue}>
          {selectedBank ? selectedBank.label : '自动识别'}
        </Text>
        <Text className={styles.uploadBankHint}>点击修改</Text>
      </View>

      <View className={styles.toolbar}>
        <View className={styles.searchBox}>
          <Text className={styles.searchIcon}>⌕</Text>
          <Input
            className={styles.searchInput}
            value={keyword}
            placeholder="搜索户名或账号"
            placeholderClass={styles.placeholder}
            confirmType="search"
            onInput={(event) => setKeyword(event.detail.value)}
            onConfirm={handleSearch}
          />
        </View>
        <View className={styles.searchBtn} onClick={handleSearch}>
          <Text className={styles.searchBtnText}>搜索</Text>
        </View>
        <View
          className={classnames(styles.uploadBtn, uploading && styles.uploadBtnDisabled)}
          onClick={handleUpload}
        >
          <Text className={styles.uploadBtnText}>{uploading ? '解析中' : '上传'}</Text>
        </View>
      </View>

      <View className={styles.filterRow}>
        {BANK_FILTERS.map((item) => (
          <View
            key={item.value || 'all'}
            className={classnames(
              styles.filterItem,
              bankCode === item.value && styles.filterItemActive
            )}
            onClick={() => handleBankChange(item.value)}
          >
            <Text
              className={classnames(
                styles.filterText,
                bankCode === item.value && styles.filterTextActive
              )}
            >
              {item.label}
            </Text>
          </View>
        ))}
      </View>

      <View className={styles.summary}>
        <Text className={styles.summaryText}>共 {total} 份账单</Text>
      </View>

      <View className={styles.list}>
        {list.map((item) => (
          <StatementCard
            key={item._id}
            statement={item}
            tags={customerTags.tagsFor(item.accountHolder)}
            onClick={openDetail}
            onDelete={handleDelete}
          />
        ))}
      </View>

      {!loading && list.length === 0 ? <EmptyState text="没有找到匹配的账单" /> : null}
      {loading ? <Text className={styles.loadingText}>加载中...</Text> : null}
      {!loading && list.length > 0 && finishedRef.current ? (
        <Text className={styles.loadingText}>没有更多了</Text>
      ) : null}

      <BankPicker
        visible={bankPickerMode !== null}
        autoLabel={bankPickerMode === 'pre' ? '自动识别（不指定银行）' : undefined}
        onSelect={handleBankSelect}
        onCancel={handleBankCancel}
      />

      {/* 加密 PDF 密码弹层：挂在本页内，真机才会跟随页面渲染 */}
      <PasswordPrompt />
    </View>
  );
};

export default StatementsPage;
