import { useCallback, useEffect, useRef } from 'react';
import Taro, { useDidShow, useDidHide } from '@tarojs/taro';
import './app.scss';
import { isNeedBindError, login } from './services/api';
import { clearToken } from './utils/request';
import { initAnyService } from './utils/cloudContainer';
import { API_BASE, USE_ANY_SERVICE, CLOUD_ENV_ID, ANY_SERVICE_NAME } from './config';
import { useAuthStore } from './store/auth';

function App(props) {
  /** 首次 onShow 与启动时的登录刷新重复，跳过 */
  const firstShow = useRef(true);

  /** 静默刷新绑定信息与权限；未绑定则清理缓存并跳绑定页 */
  const refreshProfile = useCallback(async () => {
    try {
      const result = await login();
      useAuthStore.getState().setProfile(result.user);
    } catch (err) {
      if (isNeedBindError(err)) {
        useAuthStore.getState().clear();
        clearToken();
        Taro.reLaunch({
          url: `/pages/login/index?openid=${encodeURIComponent(err.openid)}`
        });
        return;
      }
      throw err;
    }
  }, []);

  useEffect(() => {
    // 启动打印一次通道信息，便于从 Console 首行判断走云还是直连
    console.info(`[API] 当前后端地址=${API_BASE || '(未配置)'}，云通道=${USE_ANY_SERVICE ? '开启' : '关闭'}`);
    if (USE_ANY_SERVICE) {
      console.info(`[API] 云通道优先 env=${CLOUD_ENV_ID} service=${ANY_SERVICE_NAME}`);
      initAnyService();
    }
    const { restore } = useAuthStore.getState();
    restore();
    // 每次启动都刷新一次绑定信息与权限：本地缓存可能来自旧版本或角色已调整，
    // 权限过期会导致「上传流水」「流水单分析」入口被隐藏。
    // 网络抖动（如连接被重置）时重试一次，避免把旧 permissions 一直留在缓存里。
    refreshProfile().catch(() => {
      setTimeout(() => {
        refreshProfile().catch((err) => {
          if (useAuthStore.getState().profile) {
            console.warn('[App] 登录信息刷新失败，暂用本地缓存', err);
            return;
          }
          console.warn('[App] 自动登录未完成，跳转登录页', err);
          Taro.reLaunch({ url: '/pages/login/index' });
        });
      }, 800);
    });
  }, [refreshProfile]);

  // 从后台切回前台时静默刷新一次：管理员调整角色权限后无需杀进程重进
  useDidShow(() => {
    if (firstShow.current) {
      firstShow.current = false;
      return;
    }
    refreshProfile().catch((err) => {
      console.warn('[App] 前台刷新登录信息失败，沿用现有权限', err);
    });
  });

  useDidHide(() => {});

  // 密码弹层不放 App 层：小程序端 App 的兄弟节点不在页面节点内，真机可能不渲染；
  // 改为在会触发上传的页面（首页 / 流水列表页）内各自挂载同一个 PasswordPrompt 组件。
  return props.children;
}

export default App;
