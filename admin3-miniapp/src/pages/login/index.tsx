import React, { useEffect, useState } from 'react';
import { Input, Text, View } from '@tarojs/components';
import Taro, { useRouter } from '@tarojs/taro';
import styles from './index.module.scss';
import { bindAccount, isNeedBindError, login } from '@/services/api';
import { getToken } from '@/utils/request';
import { useAuthStore } from '@/store/auth';

/** 备案号：登录页底部展示，点击复制（小程序不支持外跳工信部站点） */
const ICP_NUMBER = '粤ICP备2026195810号';

const LoginPage: React.FC = () => {
  const router = useRouter();
  const setProfile = useAuthStore((state) => state.setProfile);
  const [loading, setLoading] = useState(false);
  const [needBind, setNeedBind] = useState(false);
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');

  const handleCopyIcp = () => {
    Taro.setClipboardData({ data: ICP_NUMBER }).catch((err) => {
      console.error('[Login] 复制备案号失败', err);
      Taro.showToast({ title: '复制失败，请长按选择', icon: 'none' });
    });
  };

  const goHome = (withToast = true) => {
    if (withToast) {
      Taro.showToast({ title: '登录成功', icon: 'success' });
    }
    setTimeout(() => {
      Taro.switchTab({ url: '/pages/home/index' });
    }, withToast ? 500 : 0);
  };

  const handleLogin = async (withToast = true) => {
    if (loading) return;
    setLoading(true);
    try {
      const result = await login();
      setProfile(result.user);
      goHome(withToast);
    } catch (err) {
      if (isNeedBindError(err)) {
        setNeedBind(true);
        return;
      }
      console.error('[Login] 登录失败', err);
      Taro.showToast({ title: (err as Error).message || '登录失败，请重试', icon: 'none' });
    } finally {
      setLoading(false);
    }
  };

  // 进入登录页即自动走微信登录；由未绑定跳转过来时携带 openid，直接展示绑定表单
  useEffect(() => {
    const openidParam = router.params?.openid;
    if (openidParam) {
      setNeedBind(true);
      return;
    }
    if (useAuthStore.getState().profile && getToken()) {
      goHome(false);
      return;
    }
    void handleLogin(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const handleBind = async () => {
    if (loading) return;
    if (!username.trim() || !password) {
      Taro.showToast({ title: '请输入后台账号和密码', icon: 'none' });
      return;
    }
    setLoading(true);
    try {
      const result = await bindAccount(username.trim(), password);
      setProfile(result.user);
      goHome();
    } catch (err) {
      console.error('[Login] 绑定失败', err);
      Taro.showToast({ title: (err as Error).message || '绑定失败，请重试', icon: 'none' });
    } finally {
      setLoading(false);
    }
  };

  return (
    <View className={styles.page}>
      <View className={styles.logoBox}>
        <View className={styles.logo}>
          <Text className={styles.logoText}>账</Text>
        </View>
        <Text className={styles.title}>个人收支记账工具</Text>
        <Text className={styles.subtitle}>账单汇总 · 收支分析 · 大额提醒</Text>
      </View>

      {needBind ? (
        <View className={styles.bindCard}>
          <Text className={styles.bindTitle}>首次使用，请绑定后台账号</Text>
          <Text className={styles.bindTip}>
            绑定后即可按你在后台的组织架构查看权限范围内的账单数据，无需重复配置。
          </Text>
          <View className={`${styles.field} ${styles.fieldFirst}`}>
            <Text className={styles.fieldLabel}>后台账号</Text>
            <Input
              className={styles.input}
              value={username}
              placeholder="请输入后台登录账号"
              placeholderClass={styles.placeholder}
              placeholderStyle="color:#c9cdd4"
              maxlength={64}
              confirmType="next"
              onInput={(event) => setUsername(event.detail.value)}
            />
          </View>
          <View className={styles.field}>
            <Text className={styles.fieldLabel}>密码</Text>
            <Input
              className={styles.input}
              password
              value={password}
              placeholder="请输入后台登录密码"
              placeholderClass={styles.placeholder}
              placeholderStyle="color:#c9cdd4"
              maxlength={64}
              confirmType="done"
              onInput={(event) => setPassword(event.detail.value)}
              onConfirm={handleBind}
            />
          </View>
          <View
            className={`${styles.loginBtn} ${styles.bindBtn} ${loading ? styles.btnDisabled : ''}`}
            onClick={handleBind}
          >
            <Text className={styles.loginBtnText}>{loading ? '绑定中...' : '绑定并登录'}</Text>
          </View>
          <Text className={styles.bindBack} onClick={() => setNeedBind(false)}>
            返回微信登录
          </Text>
        </View>
      ) : (
        <>
          <View className={styles.featureList}>
            <View className={styles.featureItem}>
              <Text className={styles.featureDot} />
              <Text className={styles.featureText}>多银行账单统一汇总</Text>
            </View>
            <View className={styles.featureItem}>
              <Text className={styles.featureDot} />
              <Text className={styles.featureText}>每日收支趋势与构成分析</Text>
            </View>
            <View className={styles.featureItem}>
              <Text className={styles.featureDot} />
              <Text className={styles.featureText}>大额收支及时提醒</Text>
            </View>
          </View>

          <View className={styles.buttonWrap}>
            <View className={styles.loginBtn} onClick={() => handleLogin()}>
              <Text className={styles.loginBtnText}>{loading ? '登录中...' : '微信一键登录'}</Text>
            </View>
            <Text className={styles.tip}>登录后按所属组织的权限范围查看账单数据</Text>
          </View>
        </>
      )}

      <View className={styles.loginFooter} onClick={handleCopyIcp}>
        <Text className={styles.loginFooterText}>{ICP_NUMBER}</Text>
      </View>
    </View>
  );
};

export default LoginPage;
