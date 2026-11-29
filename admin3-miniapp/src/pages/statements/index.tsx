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
  const [uploading, setUploading] = useState(false);
  /** 上传阶段文案：读取文件 / 第 N/M 片 / 解析中第 K 次 */
  const [uploadHint, setUploadHint] = useState('');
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

  const handleSearch = () => {
    fetchList(1, true, { keyword });
  };

  /** 删除流水单：二次确认后调用后端，成功回到第一页刷新 */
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
        await fetchList(1, true);
      } catch (err) {
        console.error('[Statements] 删除流水单失败', err);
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
          Taro.showLoading({ title: progress.text, mask: true });
        }
      });
      Taro.hideLoading();
      setUploadHint('');
      showImportResult(result);
      await fetchList(1, true);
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

  /** 首页「上传流水」入口跳转过来后，自动唤起一次文件选择 */
  useDidShow(() => {
    try {
      if (!Taro.getStorageSync(AUTO_UPLOAD_KEY)) return;
      Taro.removeStorageSync(AUTO_UPLOAD_KEY);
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
      {/* 流水单分析入口：与 Web 一致，按 bankStatement:analysis 权限显隐 */}
      {canAnalysis ? (
        <View
          className={styles.analysisEntry}
          onClick={() => Taro.navigateTo({ url: '/pages/analysis/index' })}
        >
          <View className={styles.analysisEntryLeft}>
            <Text className={styles.analysisEntryTitle}>流水单分析</Text>
            <Text className={styles.analysisEntryDesc}>
              按客户汇总总入账/出款、账户概览、往来对手与关键词命中
            </Text>
          </View>
          <Text className={styles.analysisEntryArrow}>›</Text>
        </View>
      ) : null}

      {/* 上传前可选指定银行，默认自动识别 */}
      <View className={styles.uploadBankBar} onClick={() => setBankPickerMode('pre')}>
        <Text className={styles.uploadBankLabel}>上传银行</Text>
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
          <Text className={styles.uploadBtnText}>{uploading ? '上传中' : '上传'}</Text>
        </View>
      </View>

      {uploading ? (
        <View className={styles.uploadProgress}>
          <Text className={styles.uploadProgressText}>{uploadHint || '正在上传解析'}</Text>
        </View>
      ) : null}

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
        <Text className={styles.summaryText}>共 {total} 份流水单</Text>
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

      {!loading && list.length === 0 ? <EmptyState text="没有找到匹配的流水单" /> : null}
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
