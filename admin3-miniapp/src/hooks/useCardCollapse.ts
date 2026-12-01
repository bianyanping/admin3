import { useCallback, useState } from 'react';
import Taro from '@tarojs/taro';

/** 各页面卡片折叠状态统一前缀，按页面 key 分开记忆 */
const STORAGE_KEY_PREFIX = 'PAGE_CARDS_COLLAPSED_';

/** 卡片折叠状态：key 为卡片标识，值为是否折叠 */
export type CollapsedCards = Record<string, boolean>;

/** 读取本地折叠状态，缺失或读取失败时按全部展开 */
const readCollapsedCards = (storageKey: string): CollapsedCards => {
  try {
    const raw = Taro.getStorageSync(storageKey);
    if (raw && typeof raw === 'object') {
      return { ...(raw as CollapsedCards) };
    }
  } catch (err) {
    // 读取失败按默认全展开
  }
  return {};
};

/**
 * 点击卡片标题折叠内容：状态按页面分开存本地，重进页面保留。
 * storage key = PAGE_CARDS_COLLAPSED_${pageKey}。
 */
export function useCardCollapse(pageKey: string) {
  const storageKey = `${STORAGE_KEY_PREFIX}${pageKey}`;
  const [collapsedCards, setCollapsedCards] = useState<CollapsedCards>(() =>
    readCollapsedCards(storageKey)
  );

  /** 切换单卡折叠并写入本地，重进页面保留 */
  const toggleCard = useCallback(
    (key: string) => {
      setCollapsedCards((prev) => {
        const next = { ...prev, [key]: !prev[key] };
        try {
          Taro.setStorageSync(storageKey, next);
        } catch (err) {
          // 写入失败时仅本次会话生效
        }
        return next;
      });
    },
    [storageKey]
  );

  const isCardCollapsed = useCallback((key: string) => !!collapsedCards[key], [collapsedCards]);

  return { collapsedCards, toggleCard, isCardCollapsed };
}
