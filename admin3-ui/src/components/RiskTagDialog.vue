<template>
  <el-dialog
    v-model="visible"
    :title="subjectType === 'CUSTOMER' ? '户名标签' : '往来对象标签'"
    width="min(560px, 92vw)"
    append-to-body
  >
    <div class="rt-subject">
      <span class="rt-subject-name">{{ subjectKey || '--' }}</span>
      <span class="rt-subject-type">{{ subjectType === 'CUSTOMER' ? '户名' : '往来对象' }}</span>
      <span class="rt-limit" :class="{'rt-limit--full': tagLimitReached}">
        {{ tagLimitReached ? `已满 ${MAX_TAGS_PER_SUBJECT} 个标记` : `已标记 ${localTags.length}/${MAX_TAGS_PER_SUBJECT}` }}
      </span>
    </div>

    <el-input
      v-model="search"
      class="rt-search"
      size="small"
      clearable
      placeholder="搜索标签名称或说明"
    />

    <div ref="listRef" class="rt-list" v-loading="loading">
      <div v-for="tag in orderedTags" :key="tag.code" class="rt-row">
        <span class="rt-name">
          <span class="rt-title">
            <span class="risk-tag" :style="tagBadgeStyle(tag.color)">{{ tag.name }}</span>
            <span v-if="tag.builtin" class="rt-builtin">预置</span>
          </span>
          <span v-if="tag.description" class="rt-desc">{{ tag.description }}</span>
        </span>
        <span class="rt-state" :class="{'rt-state--on': isMarked(tag.code)}">
          {{ isMarked(tag.code) ? '已标记' : '未标记' }}
        </span>
        <span v-if="canManage" class="rt-ops">
          <el-popconfirm
            :title="isMarked(tag.code) ? `取消「${tag.name}」标记？` : `标记为「${tag.name}」？`"
            confirm-button-text="确定"
            cancel-button-text="取消"
            width="210"
            @confirm="toggle(tag)"
          >
            <template #reference>
              <el-button
                text
                size="small"
                :type="isMarked(tag.code) ? 'info' : 'primary'"
                :loading="busyCode === tag.code"
              >{{ isMarked(tag.code) ? '取消' : '标记' }}</el-button>
            </template>
          </el-popconfirm>
          <template v-if="!tag.builtin">
            <el-button
              text
              size="small"
              type="primary"
              :loading="savingEdit && editing?.id === tag.id"
              @click="startEdit(tag)"
            >编辑</el-button>
            <el-button
              text
              size="small"
              type="danger"
              :loading="deletingId === tag.id"
              @click="removeTag(tag)"
            >删除</el-button>
          </template>
        </span>
      </div>
      <el-empty v-if="!loading && allTags.length === 0" :image-size="60" description="暂无可用标签"></el-empty>
      <el-empty
        v-else-if="!loading && orderedTags.length === 0"
        :image-size="60"
        description="没有匹配的标签"
      ></el-empty>
      <div v-if="hiddenUnmarkedCount > 0" class="rt-more" @click="showAll = true">
        展开更多未标记标签（{{ hiddenUnmarkedCount }}）
      </div>
      <div
        v-else-if="showAll && !searchKeyword && unmarkedTags.length > INITIAL_UNTAGGED_COUNT"
        class="rt-more"
        @click="showAll = false"
      >收起未标记标签</div>
    </div>

    <div class="rt-form" v-if="canManage">
      <template v-if="editing">
        <div class="rt-form-title">编辑「{{ editing.name }}」</div>
        <el-input
          v-model="editName"
          maxlength="32"
          show-word-limit
          clearable
          placeholder="标签名称（不超过 32 字）"
        ></el-input>
        <el-input
          v-model="editDesc"
          maxlength="100"
          show-word-limit
          clearable
          placeholder="标签说明（可选，不超过 100 字）"
        ></el-input>
        <div class="rt-colors">
          <span class="rt-colors-label">颜色</span>
          <span
            v-for="color in TAG_COLOR_PALETTE"
            :key="color"
            class="rt-color"
            :class="{'rt-color--active': editColor === color}"
            :style="{background: color}"
            @click="editColor = color"
          ></span>
        </div>
        <div class="rt-form-actions">
          <el-button size="small" :disabled="savingEdit" @click="editing = null">取消</el-button>
          <el-button
            size="small"
            type="primary"
            :loading="savingEdit"
            :disabled="!editName.trim()"
            @click="saveEdit"
          >保存</el-button>
        </div>
      </template>
      <template v-else>
        <div class="rt-form-title">新建标签</div>
        <el-input
          v-model="newName"
          maxlength="32"
          show-word-limit
          clearable
          placeholder="新标签名称（不超过 32 字）"
          @keyup.enter="createTag"
        ></el-input>
        <el-input
          v-model="newDesc"
          maxlength="100"
          show-word-limit
          clearable
          placeholder="标签说明（可选，不超过 100 字）"
          @keyup.enter="createTag"
        ></el-input>
        <div class="rt-colors">
          <span class="rt-colors-label">颜色</span>
          <span
            class="rt-color rt-color--auto"
            :class="{'rt-color--active': !newColor}"
            @click="newColor = ''"
          >自动</span>
          <span
            v-for="color in TAG_COLOR_PALETTE"
            :key="color"
            class="rt-color"
            :class="{'rt-color--active': newColor === color}"
            :style="{background: color}"
            @click="newColor = color"
          ></span>
        </div>
        <div class="rt-form-actions">
          <el-button type="primary" :loading="creating" :disabled="!newName.trim()" @click="createTag">
            新建标签
          </el-button>
        </div>
      </template>
    </div>

    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import {computed, nextTick, ref, watch} from 'vue';
import {ElMessage, ElMessageBox} from 'element-plus';
import {
  createRiskTag,
  deleteRiskTag,
  getRiskTagUsage,
  linkRiskTag,
  listRiskTags,
  unlinkRiskTag,
  updateRiskTag
} from '../api/risk';
import type {RiskTagItem} from '../composables/useRiskTags';
import {normalizeTagColor, TAG_COLOR_PALETTE, tagBadgeStyle} from '../utils/tagColor';

const props = withDefaults(defineProps<{
  modelValue: boolean;
  subjectType: 'COUNTERPARTY' | 'CUSTOMER';
  subjectKey: string;
  currentTags?: RiskTagItem[];
  canManage?: boolean;
}>(), {currentTags: () => [], canManage: false});

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void;
  (e: 'changed', tags: RiskTagItem[]): void;
}>();

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value)
});

const allTags = ref<RiskTagItem[]>([]);
// 当前主体的标签，来源为调用方传入并随打标结果更新
const localTags = ref<RiskTagItem[]>([]);
const listRef = ref<HTMLElement | null>(null);

/** 单个对象最多可挂的标签数（与后端一致） */
const MAX_TAGS_PER_SUBJECT = 5;
const tagLimitReached = computed(() => localTags.value.length >= MAX_TAGS_PER_SUBJECT);

const loading = ref(false);
const creating = ref(false);
const busyCode = ref('');
const editing = ref<RiskTagItem | null>(null);
const editName = ref('');
const editDesc = ref('');
const editColor = ref('');
const savingEdit = ref(false);
const deletingId = ref<number | null>(null);
const newName = ref('');
const newDesc = ref('');
// 新建标签颜色：空串表示交给后端按最不常用颜色自动分配
const newColor = ref('');

// 同一时刻只允许一个写操作，避免重复提交
const operating = computed(() => savingEdit.value || deletingId.value !== null);

const isMarked = (code: string) => localTags.value.some((tag) => tag.code === code);

/** 未标记标签默认展示数量，超出后折叠为「展开更多」 */
const INITIAL_UNTAGGED_COUNT = 6;
const search = ref('');
// 未标记标签是否已展开（搜索时自动展示全部命中项）
const showAll = ref(false);

const searchKeyword = computed(() => search.value.trim().toLowerCase());
const matchedTags = computed(() => allTags.value.filter((tag) => {
  const keyword = searchKeyword.value;
  return !keyword
    || tag.name.toLowerCase().includes(keyword)
    || (tag.description || '').toLowerCase().includes(keyword);
}));
const markedTags = computed(() => matchedTags.value.filter((tag) => isMarked(tag.code)));
const unmarkedTags = computed(() => matchedTags.value.filter((tag) => !isMarked(tag.code)));
const shownUnmarkedTags = computed(() => (
  showAll.value || searchKeyword.value
    ? unmarkedTags.value
    : unmarkedTags.value.slice(0, INITIAL_UNTAGGED_COUNT)
));
// 已标记的排前面，未标记的默认只露前几个
const orderedTags = computed(() => [...markedTags.value, ...shownUnmarkedTags.value]);
const hiddenUnmarkedCount = computed(
  () => unmarkedTags.value.length - shownUnmarkedTags.value.length
);

const loadTags = () => {
  loading.value = true;
  listRiskTags(props.subjectType)
    .then((res: any) => {
      allTags.value = res.data || [];
    })
    .catch(() => {
      // 错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      loading.value = false;
    });
};

/** 每次打开或切换主体时重置：避免看到上一个主体的标记状态 */
const reset = () => {
  localTags.value = [...(props.currentTags || [])];
  newName.value = '';
  newDesc.value = '';
  newColor.value = '';
  search.value = '';
  showAll.value = false;
  busyCode.value = '';
  editing.value = null;
  savingEdit.value = false;
  deletingId.value = null;
  loadTags();
};

watch(() => props.modelValue, (value: boolean) => {
  if (value) {
    reset();
  }
});

watch(() => props.subjectKey, () => {
  if (props.modelValue) {
    reset();
  }
});

const toggle = (tag: RiskTagItem) => {
  if (busyCode.value) {
    return;
  }
  const marked = isMarked(tag.code);
  if (!marked && tagLimitReached.value) {
    ElMessage.warning(`每个对象最多标记 ${MAX_TAGS_PER_SUBJECT} 个标签，请先取消一个标记`);
    return;
  }
  busyCode.value = tag.code;
  const request = marked
    ? unlinkRiskTag(props.subjectType, props.subjectKey, tag.code)
    : linkRiskTag(props.subjectType, props.subjectKey, tag.code);
  request
    .then((res: any) => {
      localTags.value = marked
        ? localTags.value.filter((item) => item.code !== tag.code)
        : (Array.isArray(res?.data) ? res.data : [...localTags.value, tag]);
      ElMessage.success(marked ? '已取消标记' : '已标记');
      emit('changed', [...localTags.value]);
    })
    .catch(() => {
      // 错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      busyCode.value = '';
    });
};

/** 打开内联编辑表单：名称、说明、颜色回填当前标签 */
const startEdit = (tag: RiskTagItem) => {
  if (operating.value) {
    return;
  }
  editing.value = tag;
  editName.value = tag.name;
  editDesc.value = tag.description || '';
  editColor.value = normalizeTagColor(tag.color);
};

/** 保存标签修改：同步本地标签定义与当前主体已标记项 */
const saveEdit = () => {
  const tag = editing.value;
  if (!tag || savingEdit.value) {
    return;
  }
  const name = editName.value.trim();
  if (!name) {
    ElMessage.warning('标签名称不能为空');
    return;
  }
  if (name.length > 32) {
    ElMessage.warning('标签名称不能超过 32 个字');
    return;
  }
  savingEdit.value = true;
  updateRiskTag(tag.id, {name, color: editColor.value, description: editDesc.value.trim()})
    .then((res: any) => {
      const updated = res?.data as RiskTagItem | undefined;
      const patch = {
        name: updated?.name || name,
        color: updated?.color || editColor.value,
        description: updated?.description ?? (editDesc.value.trim() || '')
      };
      allTags.value = allTags.value.map((item) => (
        item.id === tag.id ? {...item, ...patch} : item
      ));
      if (isMarked(tag.code)) {
        localTags.value = localTags.value.map((item) => (
          item.code === tag.code ? {...item, ...patch} : item
        ));
        emit('changed', [...localTags.value]);
      }
      editing.value = null;
      ElMessage.success('标签已修改');
    })
    .catch(() => {
      // 重名等业务错误：错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      savingEdit.value = false;
    });
};

/** 删除自定义标签：先查使用量，级联删除后同步当前主体的标记 */
const removeTag = (tag: RiskTagItem) => {
  if (operating.value) {
    return;
  }
  deletingId.value = tag.id;
  getRiskTagUsage(tag.id)
    .then((res: any) => {
      const linkCount = Number(res?.data?.linkCount || 0);
      const message = linkCount > 0
        ? `该标签已被 ${linkCount} 个主体标记，删除后将同时移除这些标记，且不可恢复。确认删除？`
        : '该标签尚未被使用，确认删除？';
      return ElMessageBox.confirm(message, '删除标签', {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消'
      }).then(() => deleteRiskTag(tag.id));
    })
    .then((res: any) => {
      const removedLinks = Number(res?.data?.removedLinks || 0);
      allTags.value = allTags.value.filter((item) => item.id !== tag.id);
      if (isMarked(tag.code)) {
        localTags.value = localTags.value.filter((item) => item.code !== tag.code);
        emit('changed', [...localTags.value]);
      }
      ElMessage.success(removedLinks > 0 ? `标签已删除，同时移除 ${removedLinks} 条标记` : '标签已删除');
    })
    .catch(() => {
      // 取消确认或预置标签等业务错误：错误提示已由请求拦截器统一弹出
    })
    .finally(() => {
      deletingId.value = null;
    });
};

const createTag = () => {
  const name = newName.value.trim();
  if (!name) {
    ElMessage.warning('请输入标签名称');
    return;
  }
  if (name.length > 32) {
    ElMessage.warning('标签名称不能超过 32 个字');
    return;
  }
  if (creating.value) {
    return;
  }
  creating.value = true;
  createRiskTag({
    subjectType: props.subjectType,
    name,
    color: newColor.value || undefined,
    description: newDesc.value.trim() || undefined
  })
    .then((res: any) => {
      const tag = res?.data as RiskTagItem | undefined;
      if (tag && tag.code) {
        if (!allTags.value.some((item) => item.code === tag.code)) {
          allTags.value = [...allTags.value, tag];
        }
      } else {
        loadTags();
      }
      newName.value = '';
      newDesc.value = '';
      newColor.value = '';
      // 新建标签的排序号最大，未展开时可能落在「展开更多」里；这里清空搜索并展开，
      // 再滚动到列表底部，保证刚创建的标签立即可见、可直接打标
      search.value = '';
      showAll.value = true;
      nextTick(() => {
        const list = listRef.value;
        if (list) {
          list.scrollTop = list.scrollHeight;
        }
      });
      ElMessage.success('标签已创建');
    })
    .catch(() => {
      // 重名等业务错误由请求拦截器提示后端 message（如「标签名称已存在」）
    })
    .finally(() => {
      creating.value = false;
    });
};
</script>

<style scoped>
.rt-subject {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
  font-size: 13px;
}

.rt-subject-name {
  font-weight: 600;
  color: #303133;
  word-break: break-all;
}

.rt-subject-type {
  padding: 0 6px;
  height: 18px;
  line-height: 18px;
  border-radius: 3px;
  font-size: 11px;
  color: #909399;
  background: #f4f4f5;
}

.rt-limit {
  font-size: 11px;
  color: #909399;
}

.rt-limit--full {
  color: #e6a23c;
}

.rt-search {
  margin-bottom: 8px;
}

.rt-list {
  max-height: 46vh;
  overflow-y: auto;
  border: 1px solid #ebeef5;
  border-radius: 4px;
}

.rt-more {
  padding: 8px;
  text-align: center;
  font-size: 12px;
  color: #409eff;
  cursor: pointer;
}

.rt-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-bottom: 1px solid #f5f7fa;
}

.rt-row:last-child {
  border-bottom: none;
}

.rt-name {
  display: flex;
  flex-direction: column;
  gap: 3px;
  flex: 1;
  min-width: 0;
}

.rt-title {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.rt-desc {
  font-size: 11px;
  line-height: 1.4;
  color: #909399;
  word-break: break-all;
}

.rt-builtin {
  font-size: 11px;
  color: #c0c4cc;
}

.rt-state {
  font-size: 12px;
  color: #909399;
  white-space: nowrap;
}

.rt-state--on {
  color: #409eff;
}

.rt-ops {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}

.rt-ops :deep(.el-button) {
  padding: 0 4px;
}

.rt-ops :deep(.el-button + .el-button) {
  margin-left: 0;
}

.rt-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 10px;
}

.rt-form-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}

.rt-form-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.rt-colors {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.rt-colors-label {
  font-size: 12px;
  color: #909399;
}

.rt-color {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  border: 1px solid #dcdfe6;
  cursor: pointer;
}

.rt-color--active {
  box-shadow: 0 0 0 2px #303133;
}

.rt-color--auto {
  width: auto;
  height: 20px;
  padding: 0 8px;
  display: inline-flex;
  align-items: center;
  border-radius: 10px;
  border-style: dashed;
  font-size: 12px;
  color: #606266;
  background: #fff;
}

.rt-color--auto.rt-color--active {
  box-shadow: none;
  border-color: #303133;
  color: #303133;
}

.risk-tag {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 5px;
  border: 1px solid transparent;
  border-radius: 3px;
  font-size: 11px;
  line-height: 16px;
  white-space: nowrap;
}

@media (max-width: 480px) {
  .rt-row {
    gap: 4px;
    padding: 6px;
  }

  .rt-state {
    font-size: 11px;
  }

  .rt-form-actions {
    justify-content: stretch;
  }
}
</style>
