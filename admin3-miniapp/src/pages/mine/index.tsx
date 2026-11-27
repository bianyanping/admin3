import React, { useState } from 'react';
import { Image, Text, View } from '@tarojs/components';
import Taro, { useDidShow } from '@tarojs/taro';
import styles from './index.module.scss';
import { getStatements, isNeedBindError, login } from '@/services/api';
import { useAuthStore } from '@/store/auth';
import type { Statement } from '@/types';

/** 组织名可能是「根节点-广东-深圳」这样的路径，只取最后一级 */
const ORG_PATH_SEPARATOR = /[\\/›>·\-－—]/;
/** 这些是层级占位，不能当作末级名称展示 */
const ORG_PLACEHOLDERS = ['根节点', '根组织', '顶级节点', '全部', 'root'];

function lastOrgLevel(orgName?: string): string {
  if (!orgName) return '';
  const levels = orgName
    .split(ORG_PATH_SEPARATOR)
    .map((level) => level.trim())
    .filter(Boolean)
    .filter((level) => !ORG_PLACEHOLDERS.includes(level.toLowerCase()));
  return levels.length > 0 ? levels[levels.length - 1] : '';
}

/** 汇总时每页拉取条数；数据量异常大时最多取 20 页（2000 份）并标注不完整 */
const OVERVIEW_PAGE_SIZE = 100;
const OVERVIEW_MAX_PAGES = 20;

interface MyOverview {
  statementCount: number;
  accountCount: number;
  transactionCount: number;
  lastUploadTime: string | null;
  fetchedCount: number;
  partial: boolean;
}

/** 拉取组织范围内的流水单列表，用于「我的」页汇总 */
async function fetchAllStatements(): Promise<{
  list: Statement[];
  total: number;
  partial: boolean;
}> {
  const first = await getStatements({ page: 1, size: OVERVIEW_PAGE_SIZE });
  const totalPages = Math.ceil(first.total / OVERVIEW_PAGE_SIZE);
  const pages = Math.min(totalPages, OVERVIEW_MAX_PAGES);
  let list = first.list;
  if (pages > 1) {
    const rest = await Promise.all(
      Array.from({ length: pages - 1 }, (_, index) =>
        getStatements({ page: index + 2, size: OVERVIEW_PAGE_SIZE })
      )
    );
    list = rest.reduce((acc, page) => acc.concat(page.list), list);
  }
  return { list, total: first.total, partial: list.length < first.total };
}

/** 由流水单导入时落库的汇总字段统计，避免再逐笔查明细 */
function summarize(list: Statement[], total: number, partial: boolean): MyOverview {
  const accounts = new Set<string>();
  let transactionCount = 0;
  let lastUploadTime: string | null = null;

  list.forEach((item) => {
    if (item.accountNo) {
      accounts.add(item.accountNo.trim());
    }
    transactionCount += Number(item.transactionCount) || 0;
    if (item.createTime && (!lastUploadTime || item.createTime > lastUploadTime)) {
      lastUploadTime = item.createTime;
    }
  });

  return {
    statementCount: total,
    accountCount: accounts.size,
    transactionCount,
    lastUploadTime,
    fetchedCount: list.length,
    partial
  };
}

/** 后端创建时间可能是 ISO 或「yyyy-MM-dd HH:mm:ss」，统一展示到分钟 */
function formatDateTime(value?: string | null): string {
  if (!value) return '';
  return value.replace('T', ' ').slice(0, 16);
}

const MinePage: React.FC = () => {
  const profile = useAuthStore((state) => state.profile);
  const setProfile = useAuthStore((state) => state.setProfile);
  const clear = useAuthStore((state) => state.clear);

  const [overview, setOverview] = useState<MyOverview | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);
  const orgLevel = lastOrgLevel(profile?.orgName);

  const loadOverview = async () => {
    // 未登录时等待应用层完成微信登录，避免无 token 请求触发 401
    if (!profile) {
      setLoading(false);
      return;
    }
    setLoading(true);
    setLoadError(false);
    try {
      const { list, total, partial } = await fetchAllStatements();
      setOverview(summarize(list, total, partial));
    } catch (err) {
      console.error('[Mine] 概览数据加载失败', err);
      setOverview(null);
      setLoadError(true);
    } finally {
      setLoading(false);
    }
  };

  useDidShow(() => {
    loadOverview();
  });

  const handleRelogin = async () => {
    try {
      const result = await login();
      setProfile(result.user);
      Taro.showToast({ title: '已重新登录', icon: 'success' });
    } catch (err) {
      if (isNeedBindError(err)) {
        Taro.reLaunch({
          url: `/pages/login/index?openid=${encodeURIComponent(err.openid)}`
        });
        return;
      }
      console.error('[Mine] 重新登录失败', err);
      Taro.showToast({ title: (err as Error).message || '登录失败', icon: 'none' });
    }
  };

  const handleClearCache = async () => {
    const res = await Taro.showModal({
      title: '清除缓存',
      content: '将清除本地缓存的登录信息，确定继续？',
      confirmColor: '#f53f3f'
    });
    if (!res.confirm) return;
    clear();
    Taro.showToast({ title: '已清除缓存', icon: 'success' });
    setTimeout(() => {
      Taro.reLaunch({ url: '/pages/login/index' });
    }, 600);
  };

  const handleAbout = () => {
    Taro.showModal({
      title: '关于',
      content: '账单流水分析系统小程序\n版本 1.0.0\n支持流水单查询、收支分析与大额流水监控。',
      showCancel: false,
      confirmColor: '#165dff'
    });
  };

  const hasData = overview !== null && overview.statementCount > 0;
  const lastUploadText = overview && hasData
    ? formatDateTime(overview.lastUploadTime) || '--'
    : '--';

  return (
    <View className={styles.page}>
      {/* 用户卡片 */}
      <View className={styles.profileCard}>
        <Image className={styles.avatar} src={profile?.avatar || ''} mode="aspectFill" />
        <View className={styles.profileInfo}>
          <Text className={styles.nickname}>{profile?.nickname || '未登录'}</Text>
          <Text className={styles.identity}>
            {orgLevel || '未绑定组织'}
          </Text>
        </View>
      </View>

      {/* 数据概览：只展示真实可统计的流水汇总，加载失败或为空时不显示 0 */}
      <View className={styles.overviewCard}>
        <View className={styles.overviewHead}>
          <Text className={styles.overviewTitle}>数据概览</Text>
          {overview && overview.statementCount > 0 ? (
            <Text className={styles.overviewHint}>共 {overview.statementCount} 份流水单</Text>
          ) : null}
        </View>

        {loading ? (
          <Text className={styles.overviewStatus}>正在汇总...</Text>
        ) : loadError ? (
          <View className={styles.overviewStatus} onClick={loadOverview}>
            <Text className={styles.retryText}>汇总加载失败，点击重试</Text>
          </View>
        ) : !hasData ? (
          <Text className={styles.overviewStatus}>暂无流水数据，上传对账单后这里会自动汇总</Text>
        ) : overview ? (
          <>
            <View className={styles.metricRow}>
              <View className={styles.metricItem}>
                <Text className={styles.metricValue}>{overview.statementCount}</Text>
                <Text className={styles.metricLabel}>流水单</Text>
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricValue}>
                  {overview.accountCount > 0 ? overview.accountCount : '--'}
                </Text>
                <Text className={styles.metricLabel}>涉及账户</Text>
              </View>
              <View className={styles.metricItem}>
                <Text className={styles.metricValue}>
                  {overview.transactionCount > 0
                    ? overview.transactionCount.toLocaleString('zh-CN')
                    : '--'}
                </Text>
                <Text className={styles.metricLabel}>交易明细</Text>
              </View>
            </View>
          </>
        ) : null}
      </View>

      {/* 功能列表 */}
      <View className={styles.menuCard}>
        <View className={styles.menuItem} onClick={handleRelogin}>
          <Text className={styles.menuText}>重新登录</Text>
          <Text className={styles.menuArrow}>›</Text>
        </View>
        <View className={styles.menuItem} onClick={handleClearCache}>
          <Text className={styles.menuText}>清除本地缓存</Text>
          <Text className={styles.menuArrow}>›</Text>
        </View>
        <View className={styles.menuItem} onClick={handleAbout}>
          <Text className={styles.menuText}>关于系统</Text>
          <Text className={styles.menuArrow}>›</Text>
        </View>
      </View>

      <View className={styles.tipCard}>
        <Text className={styles.tipTitle}>数据说明</Text>
        <View className={styles.infoRow}>
          <Text className={styles.infoLabel}>最近上传</Text>
          <Text className={styles.infoValue}>{lastUploadText}</Text>
        </View>
        <View className={styles.infoRow}>
          <Text className={styles.infoLabel}>最近登录</Text>
          <Text className={styles.infoValue}>{profile?.lastLoginTime || '--'}</Text>
        </View>
        <Text className={styles.tipText}>
          仅统计你当前可查看的流水单。
        </Text>
        {overview && overview.statementCount > 0 && overview.partial ? (
          <Text className={styles.tipText}>
            当前已汇总前 {overview.fetchedCount} 份（共 {overview.statementCount} 份），
            除流水单数外的指标仅代表已汇总部分。
          </Text>
        ) : null}
      </View>
    </View>
  );
};

export default MinePage;
