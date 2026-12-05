import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Text, View } from '@tarojs/components';
import Taro, { useDidShow, usePullDownRefresh } from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import StatementCard from '@/components/StatementCard';
import BankPicker from '@/components/BankPicker';
import PasswordPrompt from '@/components/PasswordPrompt';
import type { BankOption } from '@/constants/banks';
import { deleteStatement, getStatements } from '@/services/api';
import { useCardCollapse } from '@/hooks/useCardCollapse';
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

/** 首页只做两件事：上传对账单 + 查看最近上传记录，并保留流水单分析快捷入口 */
const PREVIEW_SIZE = 5;

const HomePage: React.FC = () => {
  const profile = useAuthStore((state) => state.profile);
  const permissions = profile?.permissions || [];
  // 与 Web、流水列表页一致：拥有 bankStatement:analysis（或超管 *）才显示分析入口
  const canAnalysis =
    permissions.includes('*') || permissions.includes('bankStatement:analysis');
  const [records, setRecords] = useState<Statement[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  /** 全局上传任务状态：不弹全屏 loading，只在上传区展示非阻塞状态行 */
  const [task, setTask] = useState<UploadTaskState>(() => getUploadTask());
  /** 已等待秒数：本地计时刷新，不额外请求接口 */
  const [elapsed, setElapsed] = useState(0);
  const uploading = task.active;
  /** 上一次任务是否在进行中：用于任务结束时自动刷新上传记录 */
  const prevTaskActiveRef = useRef(task.active);
  const [selectedBank, setSelectedBank] = useState<BankOption | null>(null);
  const [bankPickerMode, setBankPickerMode] = useState<'pre' | 'fallback' | null>(null);
  const bankResolver = useRef<((code: string | null) => void) | null>(null);
  const customerTags = useRiskTags('CUSTOMER');
  const loadTags = customerTags.load;
  /** 上传记录区块折叠状态，按页面记忆 */
  const { isCardCollapsed, toggleCard } = useCardCollapse('home');

  const loadRecords = useCallback(async () => {
    // 未登录时等待应用层完成微信登录，避免无 token 请求触发 401 跳转
    if (!profile) return;
    setLoading(true);
    try {
      const result = await getStatements({ page: 1, size: PREVIEW_SIZE });
      setRecords(result.list);
      setTotal(result.total);
      loadTags(result.list.map((item) => item.accountHolder));
    } catch (err) {
      console.error('[Home] 上传记录加载失败', err);
      Taro.showToast({ title: '上传记录加载失败', icon: 'none' });
    } finally {
      setLoading(false);
    }
  }, [profile, loadTags]);

  useEffect(() => {
    loadRecords();
  }, [loadRecords]);

  /** 订阅全局上传任务：任务在页面之外继续，这里实时同步到上传区状态行 */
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

  /** 任务结束（成功或失败）后自动刷新上传记录，用户无需手动下拉 */
  useEffect(() => {
    const wasActive = prevTaskActiveRef.current;
    prevTaskActiveRef.current = task.active;
    if (wasActive && !task.active) {
      loadRecords();
    }
  }, [task.active, loadRecords]);

  useDidShow(() => {
    // 从全局 store 恢复仍在进行中的任务，切页回来不丢进度
    setTask(getUploadTask());
    setElapsed(uploadElapsedSeconds());
    loadRecords();
  });

  /** 删除上传记录：二次确认后调用后端，成功再刷新列表与统计 */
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
        await loadRecords();
      } catch (err) {
        console.error('[Home] 删除账单失败', err);
        Taro.showToast({ title: (err as Error).message || '删除失败', icon: 'none' });
      }
    },
    [loadRecords]
  );

  usePullDownRefresh(async () => {
    await loadRecords();
    Taro.stopPullDownRefresh();
  });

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

  const handleUpload = async () => {
    // 已有任务在跑（含切页返回的场景）：不重复提交
    if (getUploadTask().active) return;
    const file = await pickStatementFile();
    if (!file) return;

    beginUploadTask(file.name);
    try {
      const result = await uploadStatementWithPrompt(file, {
        bankCode: selectedBank?.value,
        askBank,
        // 进度只更新全局状态，由上传区状态行渲染，不再弹全屏 loading
        onProgress: updateUploadTask
      });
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

  const openDetail = (statement: Statement) => {
    Taro.navigateTo({ url: `/pages/statement-detail/index?id=${statement._id}` });
  };

  const openAllStatements = () => {
    Taro.switchTab({ url: '/pages/statements/index' });
  };

  return (
    <View className={styles.page}>
      <View className={styles.header}>
        <Text className={styles.headerTitle}>上传账单</Text>
        <Text className={styles.headerSub}>
          本工具仅提供账单解析、收支统计、标签管理辅助功能，重视个人信息保护，落实用户数据隔离，数据仅限本人查看使用。
        </Text>
      </View>

      <View className={styles.body}>
        {/* 上传控件：点击直接唤起微信聊天文件选择 */}
        <View
          className={classnames(styles.uploadCard, uploading && styles.uploadCardDisabled)}
          onClick={handleUpload}
        >
          <View className={styles.uploadIcon}>
            <Text className={styles.uploadIconText}>{uploading ? '···' : '+'}</Text>
          </View>
          <Text className={styles.uploadTitle}>
            {uploading ? uploadStageText(task) : '选择文件上传'}
          </Text>
          <Text className={styles.uploadDesc}>
            {uploading
              ? `已等待 ${elapsed} 秒${
                  task.stage === 'poll' ? '，扫描件 OCR 约需 1~3 分钟，可切换页面继续等待' : ''
                }`
              : '支持 PDF、Excel（xls/xlsx）、JPG、PNG、BMP、TIFF，单个文件不超过 20MB'}
          </Text>
          {uploading ? (
            <View className={styles.taskTrack}>
              <View className={styles.taskIndicator} />
            </View>
          ) : null}
          <View
            className={styles.bankRow}
            onClick={(event) => {
              event.stopPropagation();
              setBankPickerMode('pre');
            }}
          >
            <Text className={styles.bankRowLabel}>银行</Text>
            <Text className={styles.bankRowValue}>
              {selectedBank ? selectedBank.label : '自动识别'}
            </Text>
            <Text className={styles.bankRowArrow}>›</Text>
          </View>
        </View>

        {/* 流水单分析快捷入口：按 bankStatement:analysis 权限显隐，与 Web 一致 */}
        {canAnalysis ? (
          <View
            className={styles.analysisEntry}
            onClick={() => Taro.navigateTo({ url: '/pages/analysis/index' })}
          >
            <View className={styles.analysisLeft}>
              <Text className={styles.analysisTitle}>收支分析</Text>
              <Text className={styles.analysisDesc}>
                按户名汇总收支、账户概览、往来对象与关键词匹配
              </Text>
            </View>
            <Text className={styles.analysisArrow}>›</Text>
          </View>
        ) : null}

        {/* 上传记录：最近 5 份，点击进入流水详情 */}
        <View className={styles.recordSection}>
          <View className={styles.cardHead}>
            <Text className={styles.cardTitle} onClick={() => toggleCard('records')}>
              上传记录
            </Text>
            <View className={styles.cardHeadRight}>
              <Text className={styles.cardSub}>共 {total} 份</Text>
              <Text className={styles.cardAction} onClick={openAllStatements}>
                全部账单 ›
              </Text>
            </View>
          </View>

          {!isCardCollapsed('records') && (
            <>
              {records.length === 0 ? (
                loading ? (
                  <Text className={styles.loading}>加载中...</Text>
                ) : (
                  <EmptyState text="还没有上传记录，先上传一份账单" />
                )
              ) : (
                records.map((item) => (
                  <StatementCard
                    key={item._id}
                    statement={item}
                    tags={customerTags.tagsFor(item.accountHolder)}
                    onClick={openDetail}
                    onDelete={handleDelete}
                  />
                ))
              )}

              {loading && records.length > 0 ? (
                <Text className={styles.loading}>加载中...</Text>
              ) : null}
            </>
          )}
        </View>
      </View>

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

export default HomePage;
