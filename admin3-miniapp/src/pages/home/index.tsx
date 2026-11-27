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
import { useRiskTags } from '@/hooks/useRiskTags';
import { useAuthStore } from '@/store/auth';
import type { Statement } from '@/types';
import {
  isUploadCanceled,
  pickStatementFile,
  showImportResult,
  uploadStatementWithPrompt
} from '@/utils/statementUpload';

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
  const [uploading, setUploading] = useState(false);
  /** 上传阶段文案：读取文件 / 第 N/M 片 / 解析中第 K 次 */
  const [uploadHint, setUploadHint] = useState('');
  const [selectedBank, setSelectedBank] = useState<BankOption | null>(null);
  const [bankPickerMode, setBankPickerMode] = useState<'pre' | 'fallback' | null>(null);
  const bankResolver = useRef<((code: string | null) => void) | null>(null);
  const customerTags = useRiskTags('CUSTOMER');
  const loadTags = customerTags.load;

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

  useDidShow(() => {
    loadRecords();
  });

  /** 删除上传记录：二次确认后调用后端，成功再刷新列表与统计 */
  const handleDelete = useCallback(
    async (statement: Statement) => {
      const res = await Taro.showModal({
        title: '删除流水单',
        content: `确定删除「${statement.accountHolder}」${statement.bankName} ${statement.startDate} ~ ${statement.endDate} 的流水单吗？关联交易明细会一并删除，且不可恢复。`,
        confirmText: '删除',
        confirmColor: '#f53f3f'
      });
      if (!res.confirm) return;
      try {
        await deleteStatement(statement._id);
        Taro.showToast({ title: '已删除', icon: 'success' });
        await loadRecords();
      } catch (err) {
        console.error('[Home] 删除流水单失败', err);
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
    if (uploading) return;
    const file = await pickStatementFile();
    if (!file) return;

    setUploading(true);
    setUploadHint('正在读取文件');
    Taro.showLoading({ title: '正在读取文件', mask: true });
    try {
      const result = await uploadStatementWithPrompt(file, {
        bankCode: selectedBank?.value,
        askBank,
        onProgress: (progress) => {
          setUploadHint(progress.text);
          // 原生 loading 文案同步更新，避免用户只看到静止的「正在上传解析」
          Taro.showLoading({ title: progress.text, mask: true });
        }
      });
      Taro.hideLoading();
      setUploadHint('');
      showImportResult(result);
      await loadRecords();
    } catch (err) {
      Taro.hideLoading();
      setUploadHint('');
      // 用户在选择银行 / 密码弹层里点了「取消」：静默结束，不弹上传失败
      if (isUploadCanceled(err)) return;
      const message = (err as Error).message || '请稍后重试';
      Taro.showModal({
        title: /解析/.test(message) ? '解析未完成' : '上传失败',
        content: `${message}\n\n请点击上传重新尝试。`,
        showCancel: false,
        confirmText: '知道了'
      });
    } finally {
      setUploading(false);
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
        <Text className={styles.headerTitle}>上传流水</Text>
        <Text className={styles.headerSub}>
          从微信聊天记录选择对账单，自动识别银行与账期并入库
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
            {uploading ? uploadHint || '正在上传解析' : '选择文件上传'}
          </Text>
          <Text className={styles.uploadDesc}>
            {uploading
              ? '请保持小程序在前台，上传完成后会自动解析入库'
              : '支持 PDF、Excel（xls/xlsx）、JPG、PNG、BMP、TIFF，单个文件不超过 20MB'}
          </Text>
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
              <Text className={styles.analysisTitle}>流水单分析</Text>
              <Text className={styles.analysisDesc}>
                按客户汇总收支、账户概览、往来对手与关键词命中
              </Text>
            </View>
            <Text className={styles.analysisArrow}>›</Text>
          </View>
        ) : null}

        {/* 上传记录：最近 5 份，点击进入流水详情 */}
        <View className={styles.recordSection}>
          <View className={styles.cardHead}>
            <Text className={styles.cardTitle}>上传记录</Text>
            <View className={styles.cardHeadRight}>
              <Text className={styles.cardSub}>共 {total} 份</Text>
              <Text className={styles.cardAction} onClick={openAllStatements}>
                全部流水 ›
              </Text>
            </View>
          </View>

          {records.length === 0 ? (
            loading ? (
              <Text className={styles.loading}>加载中...</Text>
            ) : (
              <EmptyState text="还没有上传记录，先上传一份对账单" />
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
