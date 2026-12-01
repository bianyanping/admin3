import {ref} from 'vue';

/**
 * 区块卡片折叠：点击标题收缩/展开卡片内容，默认全部展开。
 * 折叠状态按页面存 localStorage（storageKey 由调用方指定），重进页面保留；
 * localStorage 不可用（隐私模式等）时降级为仅本次会话生效。
 */
export function useCardCollapse(storageKey: string) {
	const load = (): Record<string, boolean> => {
		try {
			const raw = localStorage.getItem(storageKey);
			if (!raw) return {};
			const parsed = JSON.parse(raw);
			return parsed && typeof parsed === 'object' ? parsed : {};
		} catch (err) {
			return {};
		}
	};

	const collapsedCards = ref<Record<string, boolean>>(load());
	const isCardCollapsed = (key: string) => !!collapsedCards.value[key];
	const toggleCard = (key: string) => {
		collapsedCards.value = {...collapsedCards.value, [key]: !collapsedCards.value[key]};
		try {
			localStorage.setItem(storageKey, JSON.stringify(collapsedCards.value));
		} catch (err) {
			// 隐私模式等无法写入时忽略，仅本次会话生效
		}
	};

	return {collapsedCards, isCardCollapsed, toggleCard};
}
