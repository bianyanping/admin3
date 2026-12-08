import React, { useCallback, useEffect, useState } from 'react';
import { Input, Picker, ScrollView, Text, View } from '@tarojs/components';
import Taro from '@tarojs/taro';
import classnames from 'classnames';
import styles from './KeywordConfigSheet.module.scss';
import type { KeywordGroupConfig } from '@/types';
import {
  createKeywordGroup,
  deleteKeywordGroup,
  listKeywordGroups,
  setKeywordGroupEnabled,
  updateKeywordGroup
} from '@/services/api';

/** 关键词配置与网页端共用同一权限 */
const MANAGE_PERMISSION = 'bankStatement:analysis';

const NAME_MAX_LENGTH = 128;
const KEYWORDS_MAX_LENGTH = 512;
const REMARK_MAX_LENGTH = 255;

const FIELD_OPTIONS = [
  { value: 'remark', label: '备注' },
  { value: 'summary', label: '摘要' }
];

const DIRECTION_OPTIONS = [
  { value: 'ALL', label: '全部' },
  { value: 'IN', label: '仅收入' },
  { value: 'OUT', label: '仅支出' }
];

interface KeywordFormState {
  id: number | null;
  name: string;
  keywords: string;
  fields: string[];
  direction: string;
  enabled: boolean;
  remark: string;
}

const createEmptyForm = (): KeywordFormState => ({
  id: null,
  name: '',
  keywords: '',
  fields: ['remark', 'summary'],
  direction: 'ALL',
  enabled: true,
  remark: ''
});

const splitValues = (value: string): string[] =>
  Array.from(new Set((value || '').split(/[,，;；\s]+/).filter(Boolean)));

const directionLabel = (direction: string): string => {
  const matched = DIRECTION_OPTIONS.find((item) => item.value === direction);
  return matched ? matched.label : '全部';
};

const fieldsLabel = (fields: string): string =>
  splitValues(fields)
    .map((field) => (field === 'remark' ? '备注' : field === 'summary' ? '摘要' : field))
    .join('+') || '--';

export interface KeywordConfigSheetProps {
  visible: boolean;
  /** 当前用户权限，用于控制新增/编辑/删除/启停入口 */
  permissions: string[];
  onClose: () => void;
  /** 配置发生变更后回调，页面据此刷新关键词命中结果 */
  onChanged: () => void;
}

/**
 * 关键词配置底部弹层：查看/新增/编辑/删除关键词分组，可配置匹配字段与方向范围。
 *
 * <p>复用 Web 端 /keyword-groups 接口，权限与「流水分析」一致。
 */
const KeywordConfigSheet: React.FC<KeywordConfigSheetProps> = ({
  visible,
  permissions,
  onClose,
  onChanged
}) => {
  const [groups, setGroups] = useState<KeywordGroupConfig[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState('');
  /** 非空表示正在新增/编辑，空表示列表模式 */
  const [form, setForm] = useState<KeywordFormState | null>(null);
  const [saving, setSaving] = useState(false);
  /** 正在启停/删除的分组 id，用于防重复点击 */
  const [busyId, setBusyId] = useState<number | null>(null);

  const canManage = permissions.includes('*') || permissions.includes(MANAGE_PERMISSION);

  const loadGroups = useCallback(() => {
    setLoading(true);
    setLoadError('');
    listKeywordGroups()
      .then((list) => setGroups(list))
      .catch((err) => {
        setGroups([]);
        setLoadError((err as Error)?.message || '关键词配置加载失败，请稍后重试');
      })
      .finally(() => setLoading(false));
  }, []);

  // 每次打开都重新拉取，并回到列表模式
  useEffect(() => {
    setForm(null);
    if (visible) {
      loadGroups();
    }
  }, [visible, loadGroups]);

  if (!visible) {
    return null;
  }

  const showError = (title: string, err: unknown) => {
    const message = (err as Error)?.message || '操作失败，请稍后重试';
    Taro.showModal({
      title,
      content: /403|无权限|forbidden/i.test(message)
        ? `没有关键词配置权限，请联系管理员配置 ${MANAGE_PERMISSION}`
        : message,
      showCancel: false
    });
  };

  const startCreate = () => {
    if (!canManage || saving) {
      return;
    }
    setForm(createEmptyForm());
  };

  const startEdit = (group: KeywordGroupConfig) => {
    if (!canManage || saving) {
      return;
    }
    const fields = splitValues(group.fields || 'remark,summary');
    setForm({
      id: group.id,
      name: group.name,
      keywords: group.keywords,
      fields: fields.length > 0 ? fields : ['remark', 'summary'],
      direction: group.direction || 'ALL',
      enabled: group.enabled,
      remark: group.remark || ''
    });
  };

  const toggleField = (field: string) => {
    setForm((prev) => {
      if (!prev) {
        return prev;
      }
      const fields = prev.fields.includes(field)
        ? prev.fields.filter((item) => item !== field)
        : [...prev.fields, field];
      return { ...prev, fields };
    });
  };

  const submitForm = async () => {
    if (!form || saving) {
      return;
    }
    const name = form.name.trim();
    const keywords = form.keywords.trim();
    if (!name) {
      Taro.showToast({ title: '请输入分组名称', icon: 'none' });
      return;
    }
    if (!keywords) {
      Taro.showToast({ title: '请输入关键词', icon: 'none' });
      return;
    }
    if (form.fields.length === 0) {
      Taro.showToast({ title: '请至少选择一个匹配字段', icon: 'none' });
      return;
    }
    const payload = {
      name,
      keywords,
      fields: form.fields.join(','),
      direction: form.direction,
      enabled: form.enabled,
      remark: form.remark.trim() || undefined
    };
    setSaving(true);
    try {
      if (form.id) {
        await updateKeywordGroup(form.id, payload);
      } else {
        await createKeywordGroup(payload);
      }
      Taro.showToast({ title: '保存成功', icon: 'success' });
      // 保存后回到分析页并刷新命中结果
      onChanged();
      onClose();
    } catch (err) {
      showError('保存失败', err);
    } finally {
      setSaving(false);
    }
  };

  /** 启停：停用会影响命中统计，二次确认后生效 */
  const toggleGroup = async (group: KeywordGroupConfig) => {
    if (!canManage || busyId !== null || saving) {
      return;
    }
    const next = !group.enabled;
    const modal = await Taro.showModal({
      title: next ? '启用分组' : '停用分组',
      content: next
        ? `启用「${group.name}」后将参与关键词命中统计。`
        : `停用「${group.name}」后将不参与关键词命中统计，可随时重新启用。`,
      confirmText: next ? '启用' : '停用',
      confirmColor: next ? '#165dff' : '#f53f3f'
    });
    if (!modal.confirm) {
      return;
    }
    setBusyId(group.id);
    try {
      const updated = await setKeywordGroupEnabled(group.id, next);
      setGroups((prev) =>
        prev.map((item) =>
          item.id === group.id ? { ...item, enabled: updated?.enabled ?? next } : item
        )
      );
      onChanged();
      Taro.showToast({ title: next ? '已启用' : '已停用', icon: 'none' });
    } catch (err) {
      showError('操作失败', err);
    } finally {
      setBusyId(null);
    }
  };

  /** 删除：预置分组不可删除；二次确认后调用后端 */
  const removeGroup = async (group: KeywordGroupConfig) => {
    if (!canManage || busyId !== null || saving) {
      return;
    }
    if (group.builtin) {
      Taro.showToast({ title: '预置分组不可删除，可停用', icon: 'none' });
      return;
    }
    const modal = await Taro.showModal({
      title: '删除关键词分组',
      content: `确认删除「${group.name}」？删除后该分组不再参与命中统计，且不可恢复。`,
      confirmText: '删除',
      confirmColor: '#f53f3f'
    });
    if (!modal.confirm) {
      return;
    }
    setBusyId(group.id);
    try {
      await deleteKeywordGroup(group.id);
      setGroups((prev) => prev.filter((item) => item.id !== group.id));
      onChanged();
      Taro.showToast({ title: '已删除', icon: 'none' });
    } catch (err) {
      showError('删除失败', err);
    } finally {
      setBusyId(null);
    }
  };

  const renderList = () => {
    if (loading) {
      return (
        <View className={styles.empty}>
          <Text>配置加载中…</Text>
        </View>
      );
    }
    if (loadError) {
      return (
        <View className={styles.empty}>
          <Text>{loadError}</Text>
        </View>
      );
    }
    if (groups.length === 0) {
      return (
        <View className={styles.empty}>
          <Text>{canManage ? '暂无关键词分组，可点击上方「新增分组」' : '暂无关键词分组'}</Text>
        </View>
      );
    }
    return (
      <ScrollView scrollY className={styles.list}>
        {groups.map((group) => (
          <View key={group.id} className={styles.item}>
            <View className={styles.itemText}>
              <View className={styles.itemTitleRow}>
                <Text className={styles.itemName}>{group.name}</Text>
                {group.builtin ? <Text className={styles.badge}>预置</Text> : null}
                <Text className={group.enabled ? styles.badgeOn : styles.badgeOff}>
                  {group.enabled ? '启用中' : '已停用'}
                </Text>
              </View>
              <View className={styles.keywordRow}>
                {splitValues(group.keywords).map((keyword) => (
                  <Text key={keyword} className={styles.keywordTag}>
                    {keyword}
                  </Text>
                ))}
              </View>
              <Text className={styles.itemMeta}>
                {fieldsLabel(group.fields)} · {directionLabel(group.direction)}
              </Text>
              {group.remark ? <Text className={styles.itemDesc}>{group.remark}</Text> : null}
            </View>
            {canManage ? (
              <View className={styles.rowActions}>
                <Text
                  className={classnames(
                    styles.toggle,
                    !group.enabled && styles.toggleOn,
                    busyId === group.id && styles.busy
                  )}
                  onClick={() => toggleGroup(group)}
                >
                  {group.enabled ? '停用' : '启用'}
                </Text>
                <View className={styles.miniActions}>
                  <Text className={styles.mini} onClick={() => startEdit(group)}>
                    编辑
                  </Text>
                  {!group.builtin ? (
                    <Text
                      className={classnames(
                        styles.mini,
                        styles.miniDanger,
                        busyId === group.id && styles.busy
                      )}
                      onClick={() => removeGroup(group)}
                    >
                      删除
                    </Text>
                  ) : null}
                </View>
              </View>
            ) : null}
          </View>
        ))}
      </ScrollView>
    );
  };

  const renderForm = () => {
    if (!form) {
      return null;
    }
    const directionIndex = Math.max(
      0,
      DIRECTION_OPTIONS.findIndex((item) => item.value === form.direction)
    );
    return (
      <ScrollView scrollY className={styles.formScroll}>
        <View className={styles.formBox}>
          <Text className={styles.formTitle}>{form.id ? '编辑关键词分组' : '新增关键词分组'}</Text>

          <Text className={styles.formLabel}>分组名称</Text>
          <Input
            className={styles.formInput}
            value={form.name}
            maxlength={NAME_MAX_LENGTH}
            placeholder="如：借款/还款"
            onInput={(event) => setForm({ ...form, name: event.detail.value })}
          />

          <Text className={styles.formLabel}>关键词</Text>
          <Input
            className={styles.formInput}
            value={form.keywords}
            maxlength={KEYWORDS_MAX_LENGTH}
            placeholder="多个关键词用逗号分隔，如：借款,还款"
            onInput={(event) => setForm({ ...form, keywords: event.detail.value })}
          />

          <Text className={styles.formLabel}>匹配字段</Text>
          <View className={styles.chipRow}>
            {FIELD_OPTIONS.map((option) => (
              <View
                key={option.value}
                className={classnames(
                  styles.chip,
                  form.fields.includes(option.value) && styles.chipActive
                )}
                onClick={() => toggleField(option.value)}
              >
                <Text
                  className={classnames(
                    styles.chipText,
                    form.fields.includes(option.value) && styles.chipTextActive
                  )}
                >
                  {option.label}
                </Text>
              </View>
            ))}
          </View>

          <Text className={styles.formLabel}>方向范围</Text>
          <Picker
            mode="selector"
            range={DIRECTION_OPTIONS.map((item) => item.label)}
            value={directionIndex}
            onChange={(event) =>
              setForm({
                ...form,
                direction: DIRECTION_OPTIONS[Number(event.detail.value)]?.value || 'ALL'
              })
            }
          >
            <View className={styles.selectField}>
              <Text className={styles.selectText}>{directionLabel(form.direction)}</Text>
              <Text className={styles.selectArrow}>›</Text>
            </View>
          </Picker>

          <Text className={styles.formLabel}>状态</Text>
          <View className={styles.chipRow}>
            <View
              className={classnames(styles.chip, form.enabled && styles.chipActive)}
              onClick={() => setForm({ ...form, enabled: !form.enabled })}
            >
              <Text
                className={classnames(styles.chipText, form.enabled && styles.chipTextActive)}
              >
                {form.enabled ? '启用' : '停用'}
              </Text>
            </View>
            <Text className={styles.chipHint}>停用后不参与命中统计</Text>
          </View>

          <Text className={styles.formLabel}>备注</Text>
          <Input
            className={styles.formInput}
            value={form.remark}
            maxlength={REMARK_MAX_LENGTH}
            placeholder="选填"
            onInput={(event) => setForm({ ...form, remark: event.detail.value })}
          />

          <View className={styles.formActions}>
            <Text
              className={styles.formCancel}
              onClick={() => (saving ? undefined : setForm(null))}
            >
              取消
            </Text>
            <View
              className={classnames(styles.saveBtn, saving && styles.busy)}
              onClick={() => (saving ? undefined : submitForm())}
            >
              <Text className={styles.saveBtnText}>{saving ? '保存中' : '保存'}</Text>
            </View>
          </View>
        </View>
      </ScrollView>
    );
  };

  return (
    <View className={styles.mask} onClick={onClose}>
      <View className={styles.panel} onClick={(event) => event.stopPropagation()}>
        <View className={styles.head}>
          <View className={styles.headText}>
            <Text className={styles.title}>关键词配置</Text>
            <Text className={styles.subject}>与网页端同一套规则，配置变更后立即刷新匹配结果</Text>
          </View>
          <Text className={styles.close} onClick={onClose}>
            关闭
          </Text>
        </View>

        {form ? (
          renderForm()
        ) : (
          <>
            <View className={styles.toolbar}>
              <Text className={styles.tip}>关键词用逗号分隔，匹配字段可选备注/摘要</Text>
              {canManage ? (
                <View className={styles.addBtn} onClick={startCreate}>
                  <Text className={styles.addBtnText}>新增分组</Text>
                </View>
              ) : null}
            </View>
            {renderList()}
          </>
        )}
      </View>
    </View>
  );
};

export default KeywordConfigSheet;
