<template>
  <span class="money-text" :title="formatMoneyTitle(value)">{{ text }}</span>
</template>

<script setup lang="ts">
import {computed} from 'vue';
import {formatMoney, formatMoneyTitle, formatSignedMoney} from '@/utils/money';

// 金额展示：界面压缩为「万 / 亿」，悬浮可见完整金额；颜色等样式由父级 class 控制
const props = defineProps<{
  value: number | string | null | undefined;
  prefix?: string;
  signed?: boolean;
}>();

const text = computed(() => {
  const base = props.signed ? formatSignedMoney(props.value) : formatMoney(props.value);
  return (props.prefix || '') + base;
});
</script>

<style scoped>
.money-text {
  white-space: nowrap;
}
</style>
