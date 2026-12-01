import React, { useCallback, useEffect, useState } from 'react';
import { Input, ScrollView, Text, View } from '@tarojs/components';
import Taro from '@tarojs/taro';
import classnames from 'classnames';
import styles from './RiskTagSheet.module.scss';
import { normalizeTagColor, TAG_COLOR_PALETTE } from '@/utils/tagColor';
import type { RiskTagItem } from '@/types';
import {
  createRiskTag,
  deleteRiskTag,
  getRiskTagUsage,
  getTagDefinitions,
  linkRiskTag,
  unlinkRiskTag,
  updateRiskTag
} from '@/services/api';

export type RiskSubjectType = 'CUSTOMER' | 'COUNTERPARTY';

/** 标签名称长度上限（与后端一致） */
const NAME_MAX_LENGTH = 32;

/** 标签说明长度上限（与 Web 端一致） */
const DESC_MAX_LENGTH = 100;

/** 单个对象最多可挂的标签数（与后端一致） */
const MAX_TAGS_PER_SUBJECT = 5;

/** 未标记标签默认展示数量，超出后折叠为「展开更多」 */
const INITIAL_UNTAGGED_COUNT = 6;

/** 各主体类型维护标签库所需的权限 */
const MANAGE_PERMISSION: Record<RiskSubjectType, string> = {
  COUNTERPARTY: 'risk:counterparty:manage',
  CUSTOMER: 'risk:blacklist:manage'
};

export interface RiskTagSheetProps {
  visible: boolean;
  subjectType: RiskSubjectType;
  /** 名称：对手户名 / 账户持有人（后端按名称归一化后打标） */
  subjectKey: string;
  tags: RiskTagItem[];
  /** 当前用户权限，用于按标签显示可操作项 */
  permissions: string[];
  onClose: () => void;
  /** 打标/取消成功后回传最新标签，页面据此即时回显 */
  onChanged: (tags: RiskTagItem[]) => void;
}

/**
 * 风险标签底部弹层：展示全部系统标签与自定义标签，支持打标/取消与新建标签。
 *
 * <p>复用 Web 端标签定义与 /risk/tags/link 接口，数据与个人标记库同源。
 */
const RiskTagSheet: React.FC<RiskTagSheetProps> = ({
  visible,
  subjectType,
  subjectKey,
  tags,
  permissions,
  onClose,
  onChanged
}) => {
  const [busy, setBusy] = useState<string>('');
  const [definitions, setDefinitions] = useState<RiskTagItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');
  // 空串表示交给后端按最不常用颜色自动分配
  const [newColor, setNewColor] = useState('');
  const [creating, setCreating] = useState(false);
  /** 正在内联编辑的标签定义，null 表示未进入编辑 */
  const [editing, setEditing] = useState<RiskTagItem | null>(null);
  const [editName, setEditName] = useState('');
  const [editDesc, setEditDesc] = useState('');
  const [editColor, setEditColor] = useState('');
  const [saving, setSaving] = useState(false);
  /** 标签定义的删除进行中标记（`delete-<id>`），用于防重复点击 */
  const [managing, setManaging] = useState('');
  /** 标签搜索关键字：名称或说明包含即命中 */
  const [search, setSearch] = useState('');
  /** 未标记标签是否已展开（默认只展示前几个） */
  const [showAll, setShowAll] = useState(false);

  const loadDefinitions = useCallback(() => {
    setLoading(true);
    setLoadError('');
    getTagDefinitions(subjectType)
      .then((list) => setDefinitions(list))
      .catch((err) => {
        setDefinitions([]);
        setLoadError((err as Error)?.message || '标签加载失败，请稍后重试');
      })
      .finally(() => setLoading(false));
  }, [subjectType]);

  // 每次打开都重新拉取标签定义，避免新建/删除后列表过期
  useEffect(() => {
    setNewName('');
    setNewDesc('');
    setNewColor('');
    setEditing(null);
    setSearch('');
    setShowAll(false);
    if (visible) {
      loadDefinitions();
    }
  }, [visible, loadDefinitions]);

  if (!visible || !subjectKey) {
    return null;
  }

  const can = (permission: string) =>
    permissions.includes('*') || permissions.includes(permission);
  /** 系统资方标签仍需资方权限；其它对手标签（含自定义）走对手维护权限 */
  const permissionOf = (tag: RiskTagItem) =>
    subjectType === 'COUNTERPARTY' && tag.code === 'FUNDER'
      ? 'risk:funder:manage'
      : MANAGE_PERMISSION[subjectType];
  const canManage = can(MANAGE_PERMISSION[subjectType]);
  const options = definitions.filter((tag) => can(permissionOf(tag)));
  const tagged = (code: string) => tags.some((tag) => tag.code === code);

  // 搜索 + 已标记优先：搜索时展示全部命中项，否则未标记标签默认只露前几个
  const keyword = search.trim().toLowerCase();
  const matchedOptions = keyword
    ? options.filter(
        (tag) =>
          tag.name.toLowerCase().includes(keyword) ||
          (tag.description || '').toLowerCase().includes(keyword)
      )
    : options;
  const taggedOptions = matchedOptions.filter((tag) => tagged(tag.code));
  const untaggedOptions = matchedOptions.filter((tag) => !tagged(tag.code));
  const shownUntagged =
    showAll || keyword ? untaggedOptions : untaggedOptions.slice(0, INITIAL_UNTAGGED_COUNT);
  const shownOptions = [...taggedOptions, ...shownUntagged];
  const hiddenUntaggedCount = untaggedOptions.length - shownUntagged.length;

  const toggle = async (option: RiskTagItem) => {
    const isTagged = tagged(option.code);
    if (!isTagged && tags.length >= MAX_TAGS_PER_SUBJECT) {
      Taro.showToast({
        title: `每个对象最多 ${MAX_TAGS_PER_SUBJECT} 个标记，请先取消一个`,
        icon: 'none'
      });
      return;
    }
    const modal = await Taro.showModal({
      title: isTagged ? '取消标记' : '确认标记',
      content: isTagged
        ? `取消「${subjectKey}」的「${option.name}」标记？`
        : `将「${subjectKey}」标记为「${option.name}」？`,
      confirmText: isTagged ? '取消标记' : '标记',
      confirmColor: isTagged ? '#86909c' : '#f53f3f'
    });
    if (!modal.confirm) {
      return;
    }
    setBusy(option.code);
    try {
      if (isTagged) {
        await unlinkRiskTag(subjectType, subjectKey, option.code);
        onChanged(tags.filter((tag) => tag.code !== option.code));
        Taro.showToast({ title: '已取消标记', icon: 'none' });
      } else {
        const result = await linkRiskTag(subjectType, subjectKey, option.code);
        const next =
          result && result.length > 0
            ? result
            : [
                ...tags,
                {
                  id: 0,
                  code: option.code,
                  name: option.name,
                  color: normalizeTagColor(option.color),
                  subjectType,
                  source: 'MANUAL' as const
                }
              ];
        onChanged(next);
        Taro.showToast({ title: '已标记', icon: 'success' });
      }
    } catch (err) {
      const message = (err as Error)?.message || '操作失败，请稍后重试';
      Taro.showModal({
        title: '标记失败',
        content: /403|无权限|forbidden/i.test(message)
          ? `没有标记权限，请联系管理员配置 ${permissionOf(option)}`
          : message,
        showCancel: false
      });
    } finally {
      setBusy('');
    }
  };

  const submitNew = async () => {
    const name = newName.trim();
    if (!name) {
      Taro.showToast({ title: '请输入标签名称', icon: 'none' });
      return;
    }
    if (name.length > NAME_MAX_LENGTH) {
      Taro.showToast({ title: `标签名称最多 ${NAME_MAX_LENGTH} 字`, icon: 'none' });
      return;
    }
    setCreating(true);
    try {
      await createRiskTag(subjectType, name, newColor || undefined, newDesc.trim() || undefined);
      Taro.showToast({ title: '已创建', icon: 'success' });
      setNewName('');
      setNewDesc('');
      setNewColor('');
      loadDefinitions();
    } catch (err) {
      const message = (err as Error)?.message || '创建失败，请稍后重试';
      Taro.showModal({
        title: '创建失败',
        content: /403|无权限|forbidden/i.test(message)
          ? `没有新建标签权限，请联系管理员配置 ${MANAGE_PERMISSION[subjectType]}`
          : message,
        showCancel: false
      });
    } finally {
      setCreating(false);
    }
  };

  /** 只有自定义标签（builtin=false）且具备维护权限时才能改名/删除 */
  const canEdit = (tag: RiskTagItem) => canManage && tag.builtin === false;

  /** 进入内联编辑：名称、说明、颜色回填当前标签 */
  const startEdit = (option: RiskTagItem) => {
    setEditing(option);
    setEditName(option.name);
    setEditDesc(option.description || '');
    setEditColor(normalizeTagColor(option.color));
  };

  /** 保存编辑：名称/说明/颜色一并提交，成功后同步列表与当前主体已打的标签 */
  const saveEdit = async () => {
    if (!editing || saving) {
      return;
    }
    const name = editName.trim();
    if (!name) {
      Taro.showToast({ title: '请输入标签名称', icon: 'none' });
      return;
    }
    if (name.length > NAME_MAX_LENGTH) {
      Taro.showToast({ title: `标签名称最多 ${NAME_MAX_LENGTH} 字`, icon: 'none' });
      return;
    }
    setSaving(true);
    try {
      const updated = await updateRiskTag(editing.id, name, editColor, editDesc.trim());
      const patch = {
        name: updated?.name || name,
        color: updated?.color || editColor,
        description: updated?.description ?? editDesc.trim()
      };
      setDefinitions((prev) =>
        prev.map((item) => (item.code === editing.code ? { ...item, ...patch } : item))
      );
      // 当前主体已打该标签时同步，未使用则无需回传页面
      if (tagged(editing.code)) {
        onChanged(tags.map((item) => (item.code === editing.code ? { ...item, ...patch } : item)));
      }
      setEditing(null);
      Taro.showToast({ title: '已修改', icon: 'success' });
    } catch (err) {
      const message = (err as Error)?.message || '修改失败，请稍后重试';
      Taro.showModal({
        title: '修改失败',
        content: /403|无权限|forbidden/i.test(message)
          ? `没有修改标签权限，请联系管理员配置 ${MANAGE_PERMISSION[subjectType]}`
          : message,
        showCancel: false
      });
    } finally {
      setSaving(false);
    }
  };

  /** 删除定义：先查使用量提示影响范围，确认后级联移除该标签的全部标记 */
  const removeTag = async (option: RiskTagItem) => {
    setManaging(`delete-${option.id}`);
    try {
      const usage = await getRiskTagUsage(option.id);
      const modal = await Taro.showModal({
        title: '删除标签',
        content:
          usage.linkCount > 0
            ? `该标签已被 ${usage.linkCount} 个主体标记，删除后将同时移除这些标记，且不可恢复。确认删除？`
            : '该标签尚未被使用，确认删除？',
        confirmText: '删除',
        confirmColor: '#f53f3f'
      });
      if (!modal.confirm) {
        return;
      }
      const result = await deleteRiskTag(option.id);
      setDefinitions((prev) => prev.filter((item) => item.code !== option.code));
      if (tagged(option.code)) {
        onChanged(tags.filter((item) => item.code !== option.code));
      }
      Taro.showToast({ title: `已删除，移除 ${result.removedLinks} 条标记`, icon: 'none' });
    } catch (err) {
      const message = (err as Error)?.message || '删除失败，请稍后重试';
      Taro.showModal({
        title: '删除失败',
        content: /403|无权限|forbidden/i.test(message)
          ? `没有删除标签权限，请联系管理员配置 ${MANAGE_PERMISSION[subjectType]}`
          : message,
        showCancel: false
      });
    } finally {
      setManaging('');
    }
  };

  const renderList = () => {
    if (loading) {
      return (
        <View className={styles.empty}>
          <Text>标签加载中…</Text>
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
    if (options.length === 0) {
      return (
        <View className={styles.empty}>
          <Text>
            {definitions.length === 0
              ? '暂无可用的标签'
              : '没有可用的标记权限，请联系管理员配置个人标记库维护权限'}
          </Text>
        </View>
      );
    }
    if (shownOptions.length === 0) {
      return (
        <View className={styles.empty}>
          <Text>没有匹配的标签</Text>
        </View>
      );
    }
    return (
      <ScrollView scrollY className={styles.list}>
        {shownOptions.map((option) => {
          const isTagged = tagged(option.code);
          return (
            <View key={option.code} className={styles.item}>
              <View className={styles.itemText}>
                <View className={styles.itemTitleRow}>
                  <Text
                    className={styles.itemName}
                    style={{ color: normalizeTagColor(option.color) }}
                  >
                    {option.name}
                  </Text>
                  {isTagged ? <Text className={styles.tagged}>已标记</Text> : null}
                </View>
                {option.description ? (
                  <Text className={styles.itemDesc}>{option.description}</Text>
                ) : null}
              </View>
              <View className={styles.rowActions}>
                <View
                  className={classnames(
                    styles.action,
                    isTagged && styles.actionCancel,
                    busy === option.code && styles.actionBusy
                  )}
                  onClick={() => (busy || managing || saving ? undefined : toggle(option))}
                >
                  <Text className={styles.actionText}>
                    {busy === option.code ? '处理中' : isTagged ? '取消' : '标记'}
                  </Text>
                </View>
                {canEdit(option) ? (
                  <View className={styles.miniActions}>
                    <Text
                      className={classnames(
                        styles.mini,
                        saving && editing?.id === option.id && styles.miniBusy
                      )}
                      onClick={() => (busy || managing || saving ? undefined : startEdit(option))}
                    >
                      {saving && editing?.id === option.id ? '保存中' : '编辑'}
                    </Text>
                    <Text
                      className={classnames(
                        styles.mini,
                        styles.miniDanger,
                        managing === `delete-${option.id}` && styles.miniBusy
                      )}
                      onClick={() => (busy || managing || saving ? undefined : removeTag(option))}
                    >
                      {managing === `delete-${option.id}` ? '删除中' : '删除'}
                    </Text>
                  </View>
                ) : null}
              </View>
            </View>
          );
        })}
        {hiddenUntaggedCount > 0 ? (
          <View className={styles.more} onClick={() => setShowAll(true)}>
            <Text className={styles.moreText}>展开更多未标记标签（{hiddenUntaggedCount}）</Text>
          </View>
        ) : null}
        {!keyword && showAll && untaggedOptions.length > INITIAL_UNTAGGED_COUNT ? (
          <View className={styles.more} onClick={() => setShowAll(false)}>
            <Text className={styles.moreText}>收起未标记标签</Text>
          </View>
        ) : null}
      </ScrollView>
    );
  };

  return (
    <View className={styles.mask} onClick={onClose}>
      <View className={styles.panel} onClick={(e) => e.stopPropagation()}>
        <View className={styles.head}>
          <View className={styles.headText}>
            <Text className={styles.title}>个人标记</Text>
            <Text className={styles.subject}>
              {subjectType === 'CUSTOMER' ? '户名' : '往来对象'}：{subjectKey}
            </Text>
            <Text
              className={classnames(
                styles.limit,
                tags.length >= MAX_TAGS_PER_SUBJECT && styles.limitFull
              )}
            >
              {tags.length >= MAX_TAGS_PER_SUBJECT
                ? `已满 ${MAX_TAGS_PER_SUBJECT} 个标记`
                : `已标记 ${tags.length}/${MAX_TAGS_PER_SUBJECT}`}
            </Text>
          </View>
          <Text className={styles.cancel} onClick={onClose}>
            关闭
          </Text>
        </View>

        <View className={styles.searchBar}>
          <Input
            className={styles.searchInput}
            value={search}
            placeholder="搜索标签名称或说明"
            confirmType="search"
            onInput={(e) => setSearch(e.detail.value)}
          />
          {search ? (
            <Text className={styles.searchClear} onClick={() => setSearch('')}>
              清空
            </Text>
          ) : null}
        </View>

        {editing ? (
          <View className={styles.formBox}>
            <Text className={styles.formTitle}>编辑「{editing.name}」</Text>
            <Input
              className={styles.formInput}
              value={editName}
              maxlength={NAME_MAX_LENGTH}
              placeholder={`标签名称，最多 ${NAME_MAX_LENGTH} 字`}
              onInput={(e) => setEditName(e.detail.value)}
            />
            <Input
              className={styles.formInput}
              value={editDesc}
              maxlength={DESC_MAX_LENGTH}
              placeholder={`标签说明，可选，最多 ${DESC_MAX_LENGTH} 字`}
              onInput={(e) => setEditDesc(e.detail.value)}
            />
            <View className={styles.colors}>
              {TAG_COLOR_PALETTE.map((color) => (
                <View
                  key={color}
                  className={classnames(
                    styles.colorDot,
                    editColor === color && styles.colorDotActive
                  )}
                  style={{ background: color }}
                  onClick={() => setEditColor(color)}
                />
              ))}
            </View>
            <View className={styles.formActions}>
              <Text
                className={styles.formCancel}
                onClick={() => (saving ? undefined : setEditing(null))}
              >
                取消
              </Text>
              <View
                className={classnames(styles.createBtn, saving && styles.createBtnBusy)}
                onClick={() => (saving ? undefined : saveEdit())}
              >
                <Text className={styles.createBtnText}>{saving ? '保存中' : '保存'}</Text>
              </View>
            </View>
          </View>
        ) : canManage ? (
          <View className={styles.formBox}>
            <View className={styles.create}>
              <Input
                className={styles.createInput}
                value={newName}
                maxlength={NAME_MAX_LENGTH}
                placeholder={`新标签名称，最多 ${NAME_MAX_LENGTH} 字`}
                onInput={(e) => setNewName(e.detail.value)}
              />
              <View
                className={classnames(styles.createBtn, creating && styles.createBtnBusy)}
                onClick={() => (creating ? undefined : submitNew())}
              >
                <Text className={styles.createBtnText}>{creating ? '创建中' : '创建'}</Text>
              </View>
            </View>
            <Input
              className={styles.formInput}
              value={newDesc}
              maxlength={DESC_MAX_LENGTH}
              placeholder={`标签说明，可选，最多 ${DESC_MAX_LENGTH} 字`}
              onInput={(e) => setNewDesc(e.detail.value)}
            />
            <View className={styles.colors}>
              <Text
                className={classnames(styles.colorChip, !newColor && styles.colorChipActive)}
                onClick={() => setNewColor('')}
              >
                自动
              </Text>
              {TAG_COLOR_PALETTE.map((color) => (
                <View
                  key={color}
                  className={classnames(
                    styles.colorDot,
                    newColor === color && styles.colorDotActive
                  )}
                  style={{ background: color }}
                  onClick={() => setNewColor(color)}
                />
              ))}
            </View>
          </View>
        ) : null}

        {renderList()}
        <Text className={styles.tip}>标记后立即生效，Web 端个人标记库与分析页同步展示</Text>
      </View>
    </View>
  );
};

export default RiskTagSheet;
