<template>
  <el-drawer
    v-model="visible"
    title="标签统计"
    size="min(880px, 92vw)"
    append-to-body
  >
    <div class="stats-body">
      <!-- 左侧：标签列表，按主体类型分组 -->
      <aside class="stats-side">
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索标签名称"
          :prefix-icon="Search"
          class="side-search"
        ></el-input>

        <div class="tag-groups" v-loading="statsLoading">
          <div v-for="group in groupedTags" :key="group.type" class="tag-group">
            <div class="group-title">
              <span>{{ group.label }}</span>
              <span class="group-count">{{ group.tags.length }}</span>
            </div>
            <div
              v-for="tag in group.tags"
              :key="tag.id"
              class="tag-row"
              :class="{'tag-row--active': selectedTag && selectedTag.id === tag.id}"
              @click="selectTag(tag)"
            >
              <span class="tag-dot" :style="{background: normalizeTagColor(tag.color)}"></span>
              <span class="tag-name-wrap">
                <span class="tag-name" :title="tag.name">{{ tag.name }}</span>
                <span v-if="tag.description" class="tag-desc" :title="tag.description">{{ tag.description }}</span>
              </span>
              <span v-if="tag.builtin" class="tag-builtin">预置</span>
              <span class="tag-count">{{ tag.subjectCount }}</span>
            </div>
          </div>
          <el-empty
            v-if="!statsLoading && groupedTags.length === 0"
            :image-size="60"
            :description="keyword ? '无匹配标签' : '暂无标签'"
          ></el-empty>
        </div>
      </aside>

      <!-- 右侧：选中标签的打标主体明细 -->
      <section class="stats-main">
        <div class="main-head">
          <span class="main-title">{{ selectedTag ? selectedTag.name : '标签明细' }}</span>
          <span class="main-sub" v-if="selectedTag">
            {{ groupLabel(selectedTag.subjectType) }} · {{ selectedTag.subjectCount }} 个主体
          </span>
          <span class="main-sub" v-else>请在左侧选择标签查看打标主体</span>
          <span class="main-desc" v-if="selectedTag?.description">{{ selectedTag.description }}</span>
        </div>

        <el-table
          :data="subjects"
          border
          size="small"
          class="detail-table"
          v-loading="subjectLoading"
          max-height="calc(100vh - 260px)"
          empty-text="暂无打标主体"
        >
          <el-table-column label="主体名称" min-width="200">
            <template #default="{ row }">
              <span class="subject-name">{{ row.subjectKey || '--' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="来源" width="80" align="center">
            <template #default="{ row }">
              <el-tag
                size="small"
                :type="isSystem(row) ? 'info' : 'primary'"
                disable-transitions
              >{{ sourceLabel(row.source) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="标记组织" min-width="150">
            <template #default="{ row }">
              <span :class="{'muted': !row.orgName}">{{ orgLabel(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="标记人" min-width="110">
            <template #default="{ row }">
              <span :class="{'muted': !row.createUser}">{{ userLabel(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="标记时间" width="145">
            <template #default="{ row }">{{ formatTime(row.createTime) }}</template>
          </el-table-column>
        </el-table>
      </section>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import {computed, ref, watch} from 'vue';
import {Search} from '@element-plus/icons-vue';
import {getRiskTagStats, getRiskTagSubjects} from '../api/risk';
import {normalizeTagColor} from '../utils/tagColor';

interface RiskTagStatsItem {
  id: number;
  code: string;
  name: string;
  color: string;
  subjectType: string;
  builtin: boolean;
  description?: string;
  subjectCount: number;
}

interface RiskTagSubject {
  subjectKey: string;
  source: string;
  orgId: number | null;
  orgName: string;
  createUser: string;
  createTime: string;
}

interface TagGroup {
  type: string;
  label: string;
  tags: RiskTagStatsItem[];
}

const props = withDefaults(defineProps<{modelValue: boolean}>(), {modelValue: false});

const emit = defineEmits<{(e: 'update:modelValue', value: boolean): void}>();

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value)
});

const GROUP_ORDER = ['COUNTERPARTY', 'CUSTOMER'];
const GROUP_LABEL: Record<string, string> = {COUNTERPARTY: '交易对手', CUSTOMER: '客户'};

const stats = ref<RiskTagStatsItem[]>([]);
const statsLoading = ref(false);
const keyword = ref('');
const selectedTag = ref<RiskTagStatsItem | null>(null);
const subjects = ref<RiskTagSubject[]>([]);
const subjectLoading = ref(false);
// 请求序号：切换标签时丢弃过期响应，避免慢请求覆盖后选中的标签明细
let subjectSeq = 0;

const groupLabel = (type?: string) => GROUP_LABEL[type || ''] || '其他';

/** 按主体类型分组展示，统计为 0 的标签同样保留；搜索只按标签名过滤 */
const groupedTags = computed<TagGroup[]>(() => {
  const kw = keyword.value.trim().toLowerCase();
  const filtered = stats.value.filter((tag) => !kw || (tag.name || '').toLowerCase().includes(kw));
  const groups: TagGroup[] = GROUP_ORDER.map((type) => ({
    type,
    label: GROUP_LABEL[type],
    tags: filtered.filter((tag) => tag.subjectType === type)
  }));
  const others = filtered.filter((tag) => !GROUP_ORDER.includes(tag.subjectType));
  if (others.length > 0) {
    groups.push({type: 'OTHER', label: '其他', tags: others});
  }
  return groups.filter((group) => group.tags.length > 0);
});

const pad = (value: number) => String(value).padStart(2, '0');

/** 兼容后端返回「yyyy-MM-dd HH:mm:ss」与 ISO 时间串，统一显示到分钟 */
const formatTime = (value?: string | null) => {
  if (!value) {
    return '--';
  }
  if (/^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}/.test(value)) {
    return value.replace('T', ' ').slice(0, 16);
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return value;
  }
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
};

const isSystem = (row: RiskTagSubject) => (row.source || '').toUpperCase() === 'SYSTEM';

const sourceLabel = (source?: string) => {
  const value = (source || '').toUpperCase();
  if (value === 'SYSTEM') {
    return '系统';
  }
  if (value === 'MANUAL') {
    return '手工';
  }
  return source || '-';
};

const orgLabel = (row: RiskTagSubject) => row.orgName || (isSystem(row) ? '系统' : '-');

const userLabel = (row: RiskTagSubject) => row.createUser || (isSystem(row) ? '系统' : '-');

const loadSubjects = (tag: RiskTagStatsItem) => {
  subjectLoading.value = true;
  subjects.value = [];
  const seq = ++subjectSeq;
  getRiskTagSubjects(tag.id)
    .then((res: any) => {
      if (seq !== subjectSeq) {
        return;
      }
      subjects.value = res.data || [];
    })
    .catch(() => {
      // 错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      if (seq === subjectSeq) {
        subjectLoading.value = false;
      }
    });
};

const selectTag = (tag: RiskTagStatsItem) => {
  selectedTag.value = tag;
  loadSubjects(tag);
};

const loadStats = () => {
  statsLoading.value = true;
  getRiskTagStats()
    .then((res: any) => {
      stats.value = res.data || [];
      const first = groupedTags.value[0]?.tags[0];
      if (first) {
        selectTag(first);
      } else {
        selectedTag.value = null;
        subjects.value = [];
      }
    })
    .catch(() => {
      // 错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      statsLoading.value = false;
    });
};

/** 每次打开重新取数并回到默认状态，保证可见标签与计数是最新的 */
watch(() => props.modelValue, (value: boolean) => {
  if (value) {
    keyword.value = '';
    selectedTag.value = null;
    subjects.value = [];
    subjectSeq += 1;
    loadStats();
  }
});
</script>

<style scoped>
.stats-body {
  display: flex;
  gap: 12px;
  height: 100%;
  min-height: 0;
}

.stats-side {
  display: flex;
  flex-direction: column;
  width: 240px;
  flex-shrink: 0;
  min-height: 0;
}

.side-search {
  margin-bottom: 8px;
}

.tag-groups {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  border: 1px solid #ebeef5;
  border-radius: 4px;
}

.tag-group + .tag-group {
  border-top: 1px solid #f2f3f5;
}

.group-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 10px;
  font-size: 12px;
  font-weight: 600;
  color: #909399;
  background: #fafafa;
}

.group-count {
  font-weight: 400;
  color: #c0c4cc;
}

.tag-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 7px 10px;
  cursor: pointer;
  border-left: 2px solid transparent;
  transition: background-color .15s;
}

.tag-row:hover {
  background: #f5f7fa;
}

.tag-row--active {
  background: #ecf5ff;
  border-left-color: #409eff;
}

.tag-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}

.tag-name-wrap {
  display: flex;
  flex-direction: column;
  gap: 1px;
  flex: 1;
  min-width: 0;
}

.tag-name {
  min-width: 0;
  font-size: 13px;
  color: #303133;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tag-desc {
  font-size: 11px;
  color: #909399;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tag-builtin {
  font-size: 11px;
  color: #c0c4cc;
  flex-shrink: 0;
}

.tag-count {
  min-width: 22px;
  text-align: right;
  font-size: 12px;
  font-weight: 600;
  color: #606266;
  flex-shrink: 0;
}

.stats-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.main-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.main-title {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
  word-break: break-all;
}

.main-sub {
  font-size: 12px;
  color: #909399;
}

.main-desc {
  flex-basis: 100%;
  font-size: 12px;
  color: #909399;
  word-break: break-all;
}

.subject-name {
  font-weight: 500;
  color: #303133;
}

.muted {
  color: #c0c4cc;
}

@media (max-width: 640px) {
  .stats-body {
    flex-direction: column;
  }

  .stats-side {
    width: 100%;
    max-height: 38vh;
  }
}
</style>
