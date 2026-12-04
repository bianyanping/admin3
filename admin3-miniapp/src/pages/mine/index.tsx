import React, { useState } from 'react';
import { Image, Input, Text, View } from '@tarojs/components';
import Taro, { useDidShow } from '@tarojs/taro';
import styles from './index.module.scss';
import {
  changePassword,
  getStatements,
  isNeedBindError,
  login,
  resolveAvatarUrl,
  updateAvatar,
  uploadAvatarFile
} from '@/services/api';
import { useCardCollapse } from '@/hooks/useCardCollapse';
import { useAuthStore } from '@/store/auth';
import { defaultAvatarPath } from '@/utils/defaultAvatar';
import type { Statement } from '@/types';

/** 备案号：展示在「我的」页底部，点击复制 */
const ICP_NUMBER = '粤ICP备2026195810号';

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
  /** 加载失败的头像地址：地址变化后自动重试加载 */
  const [brokenAvatar, setBrokenAvatar] = useState('');
  const [avatarUploading, setAvatarUploading] = useState(false);
  /** 修改密码弹层 */
  const [pwdVisible, setPwdVisible] = useState(false);
  const [oldPwd, setOldPwd] = useState('');
  const [newPwd, setNewPwd] = useState('');
  const [confirmPwd, setConfirmPwd] = useState('');
  const [pwdSubmitting, setPwdSubmitting] = useState(false);
  const avatarUrl = resolveAvatarUrl(profile?.avatar);
  /** 没有头像或头像加载失败时，固定使用默认头像库中的一张（按用户 ID 分配，不会每次变） */
  const defaultAvatar = defaultAvatarPath(profile?.userId, profile?.username);
  const showAvatarImage = Boolean(avatarUrl) && avatarUrl !== brokenAvatar;
  const avatarSrc = showAvatarImage ? avatarUrl : defaultAvatar;
  const orgLevel = lastOrgLevel(profile?.orgName);
  /** 标签统计入口：任一风险库查看权限或超管可见 */
  const permissions = profile?.permissions || [];
  const canViewTagStats =
    permissions.includes('*') ||
    permissions.includes('risk:funder:view') ||
    permissions.includes('risk:blacklist:view') ||
    permissions.includes('risk:counterparty:view');
  /** 信用报告列表入口：与后端的查看权限一致 */
  const canViewCreditReports =
    permissions.includes('*') || permissions.includes('risk:counterparty:view');
  /** 概览、说明卡片折叠状态，按页面记忆 */
  const { isCardCollapsed, toggleCard } = useCardCollapse('mine');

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
      content: '个人收支记账工具小程序\n版本 1.0.0\n支持账单查询、收支分析与大额收支提醒。',
      showCancel: false,
      confirmColor: '#165dff'
    });
  };

  /** 备案号：小程序不支持外跳工信部站点，点击复制，便于用户在浏览器中查询 */
  const handleCopyIcp = () => {
    Taro.setClipboardData({ data: ICP_NUMBER }).catch((err) => {
      console.error('[Mine] 复制备案号失败', err);
      Taro.showToast({ title: '复制失败，请长按选择', icon: 'none' });
    });
  };

  /** 标签统计：小程序无抽屉，直接用页面跳转承载标签列表与明细 */
  const handleTagStats = () => {
    Taro.navigateTo({ url: '/pages/tag-stats/index' });
  };

  /** 信用报告：列表展示上传主体、报告时间与贷款余额等概要 */
  const handleCreditReports = () => {
    Taro.navigateTo({ url: '/pages/credit-reports/index' });
  };

  /** 更换头像：选图 → 上传后端存储 → 保存到用户资料 → 刷新本地登录态 */
  const handleChangeAvatar = async () => {
    if (avatarUploading) return;
    if (!profile) {
      Taro.showToast({ title: '请先登录', icon: 'none' });
      return;
    }
    let filePath = '';
    try {
      const picked = await Taro.chooseImage({
        count: 1,
        sizeType: ['compressed'],
        sourceType: ['album', 'camera']
      });
      filePath = picked.tempFilePaths?.[0] || '';
    } catch (err) {
      const errMsg = (err as { errMsg?: string })?.errMsg || (err as Error)?.message || '';
      // 用户主动取消选图，不算失败
      if (/cancel/i.test(errMsg)) {
        return;
      }
      console.error('[Mine] 选择头像失败', errMsg, err);
      Taro.showToast({ title: `选择图片失败：${errMsg || '未知错误'}`, icon: 'none' });
      return;
    }
    if (!filePath) {
      Taro.showToast({ title: '未获取到图片，请重试', icon: 'none' });
      return;
    }

    setAvatarUploading(true);
    Taro.showLoading({ title: '上传中', mask: true });
    try {
      const fileName = filePath.split('/').pop() || 'avatar.png';
      const url = await uploadAvatarFile(filePath, fileName);
      await updateAvatar(url);
      setProfile({ ...profile, avatar: url });
      // 先关 loading 再弹 toast：showToast 会顶掉 loading，顺序颠倒会触发 hideLoading 未配对警告
      Taro.hideLoading();
      Taro.showToast({ title: '头像已更新', icon: 'success' });
    } catch (err) {
      Taro.hideLoading();
      const raw = err as { errMsg?: string; errCode?: number; errno?: number; message?: string };
      const detail = raw?.errMsg || raw?.message || String(err);
      const code = raw?.errCode ?? raw?.errno;
      // 云侧错误对象常常只有不可枚举属性，这里把 errMsg/errCode 摊平后完整输出
      console.error(
        '[Mine] 头像更新失败',
        code != null ? `errCode=${code}` : '',
        detail,
        err
      );
      Taro.showToast({ title: detail || '头像更新失败', icon: 'none' });
    } finally {
      setAvatarUploading(false);
    }
  };

  const closePwdDialog = () => {
    if (pwdSubmitting) return;
    setPwdVisible(false);
    setOldPwd('');
    setNewPwd('');
    setConfirmPwd('');
  };

  /**
   * 修改密码。
   *
   * <p>改密成功后清除本地登录态并回到登录页，与 Web 端保持一致，
   * 避免旧会话继续带着旧密码的授权状态使用。
   */
  const handleSubmitPassword = async () => {
    if (pwdSubmitting) return;
    const oldPassword = oldPwd.trim();
    const newPassword = newPwd.trim();
    const confirmPassword = confirmPwd.trim();
    if (!oldPassword || !newPassword || !confirmPassword) {
      Taro.showToast({ title: '请填写完整', icon: 'none' });
      return;
    }
    if (newPassword.length < 6) {
      Taro.showToast({ title: '新密码至少 6 位', icon: 'none' });
      return;
    }
    if (newPassword !== confirmPassword) {
      Taro.showToast({ title: '两次输入的新密码不一致', icon: 'none' });
      return;
    }
    if (newPassword === oldPassword) {
      Taro.showToast({ title: '新密码不能与旧密码相同', icon: 'none' });
      return;
    }
    setPwdSubmitting(true);
    try {
      await changePassword(oldPassword, newPassword);
      setPwdVisible(false);
      setOldPwd('');
      setNewPwd('');
      setConfirmPwd('');
      Taro.showToast({ title: '密码已修改，请重新登录', icon: 'none' });
      // 清掉本地登录态再回登录页，避免继续使用改密前的会话
      clear();
      setTimeout(() => {
        Taro.reLaunch({ url: '/pages/login/index' });
      }, 800);
    } catch (err) {
      console.error('[Mine] 密码修改失败', err);
      Taro.showToast({ title: (err as Error)?.message || '密码修改失败', icon: 'none' });
    } finally {
      setPwdSubmitting(false);
    }
  };

  const hasData = overview !== null && overview.statementCount > 0;
  const lastUploadText = overview && hasData
    ? formatDateTime(overview.lastUploadTime) || '--'
    : '--';

  return (
    <View className={styles.page}>
      {/* 用户卡片 */}
      <View className={styles.profileCard}>
        <View className={styles.avatarWrap} onClick={handleChangeAvatar}>
          <Image
            className={styles.avatar}
            src={avatarSrc}
            mode="aspectFill"
            onError={() => {
              // 已上传的头像加载失败时退回默认头像，默认头像自身不再回退
              if (showAvatarImage) {
                setBrokenAvatar(avatarUrl);
              }
            }}
          />
          <Text className={styles.avatarEdit}>换头像</Text>
        </View>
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
          <Text className={styles.overviewTitle} onClick={() => toggleCard('overview')}>
            数据概览
          </Text>
          {overview && overview.statementCount > 0 ? (
            <Text className={styles.overviewHint}>共 {overview.statementCount} 份账单</Text>
          ) : null}
        </View>

        {!isCardCollapsed('overview') &&
          (loading ? (
            <Text className={styles.overviewStatus}>正在汇总...</Text>
          ) : loadError ? (
            <View className={styles.overviewStatus} onClick={loadOverview}>
              <Text className={styles.retryText}>汇总加载失败，点击重试</Text>
            </View>
          ) : !hasData ? (
            <Text className={styles.overviewStatus}>暂无收支数据，上传账单后这里会自动汇总</Text>
          ) : overview ? (
            <>
              <View className={styles.metricRow}>
                <View className={styles.metricItem}>
                  <Text className={styles.metricValue}>{overview.statementCount}</Text>
                  <Text className={styles.metricLabel}>账单</Text>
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
                  <Text className={styles.metricLabel}>收支明细</Text>
                </View>
              </View>
            </>
          ) : null)}
      </View>

      {/* 功能列表 */}
      <View className={styles.menuCard}>
        {canViewCreditReports ? (
          <View className={styles.menuItem} onClick={handleCreditReports}>
            <Text className={styles.menuText}>信用报告</Text>
            <Text className={styles.menuArrow}>›</Text>
          </View>
        ) : null}
        {canViewTagStats ? (
          <View className={styles.menuItem} onClick={handleTagStats}>
            <Text className={styles.menuText}>标签统计</Text>
            <Text className={styles.menuArrow}>›</Text>
          </View>
        ) : null}
        <View className={styles.menuItem} onClick={() => setPwdVisible(true)}>
          <Text className={styles.menuText}>修改密码</Text>
          <Text className={styles.menuArrow}>›</Text>
        </View>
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
        <Text className={styles.tipTitle} onClick={() => toggleCard('tip')}>
          数据说明
        </Text>
        {!isCardCollapsed('tip') && (
          <>
            <View className={styles.infoRow}>
              <Text className={styles.infoLabel}>最近上传</Text>
              <Text className={styles.infoValue}>{lastUploadText}</Text>
            </View>
            <View className={styles.infoRow}>
              <Text className={styles.infoLabel}>最近登录</Text>
              <Text className={styles.infoValue}>{profile?.lastLoginTime || '--'}</Text>
            </View>
            <Text className={styles.tipText}>
              仅统计你当前可查看的账单。
            </Text>
            {overview && overview.statementCount > 0 && overview.partial ? (
              <Text className={styles.tipText}>
                当前已汇总前 {overview.fetchedCount} 份（共 {overview.statementCount} 份），
                除账单数外的指标仅代表已汇总部分。
              </Text>
            ) : null}
          </>
        )}
      </View>

      {/* 备案信息：小程序不适合外跳，点击复制备案号 */}
      <View className={styles.icpFooter} onClick={handleCopyIcp}>
        <Text className={styles.icpText}>{ICP_NUMBER}</Text>
      </View>

      {/* 修改密码弹层 */}
      {pwdVisible ? (
        <View className={styles.pwdMask}>
          <View className={styles.pwdDialog}>
            <Text className={styles.pwdTitle}>修改密码</Text>
            <Input
              className={styles.pwdInput}
              password
              value={oldPwd}
              placeholder="当前密码"
              onInput={(e) => setOldPwd(e.detail.value)}
            />
            <Input
              className={styles.pwdInput}
              password
              value={newPwd}
              placeholder="新密码（至少 6 位）"
              onInput={(e) => setNewPwd(e.detail.value)}
            />
            <Input
              className={styles.pwdInput}
              password
              value={confirmPwd}
              placeholder="再次输入新密码"
              onInput={(e) => setConfirmPwd(e.detail.value)}
            />
            <View className={styles.pwdActions}>
              <Text className={styles.pwdCancel} onClick={closePwdDialog}>
                取消
              </Text>
              <Text
                className={`${styles.pwdConfirm} ${pwdSubmitting ? styles.pwdConfirmDisabled : ''}`}
                onClick={handleSubmitPassword}
              >
                {pwdSubmitting ? '提交中...' : '确认修改'}
              </Text>
            </View>
          </View>
        </View>
      ) : null}
    </View>
  );
};

export default MinePage;
