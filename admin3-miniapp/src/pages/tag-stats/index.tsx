import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Input, ScrollView, Text, View } from '@tarojs/components';
import Taro from '@tarojs/taro';
import classnames from 'classnames';
import styles from './index.module.scss';
import EmptyState from '@/components/EmptyState';
import { getRiskTagStats, getRiskTagSubjects } from '@/services/api';
import { normalizeTagColor } from '@/utils/tagColor';
import type { RiskTagStat, RiskTagSubject } from '@/types';

type SubjectTab = 'COUNTERPARTY' | 'CUSTOMER';

/** 分段 Tab：交易对手 / 客户，顺序与 Web 端标签统计一致 */
const TAB_OPTIONS: { key: SubjectTab; label: string }[] = [
  { key: 'COUNTERPARTY', label: '交易对手' },
  { key: 'CUSTOMER', label: '客户' }
];

const TAB_LABEL: Record<string, string> = {
  COUNTERPARTY: '交易对手',
  CUSTOMER: '客户'
};

const pad2 = (value: number): string => String(value).padStart(2, '0');

/** 兼容「yyyy-MM-dd HH:mm:ss」与 ISO 时间串，统一展示到分钟 */
const formatTime = (value?: string | null): string => {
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
  return (
    `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ` +
    `${pad2(date.getHours())}:${pad2(date.getMinutes())}`
  );
};

const isSystem = (row: RiskTagSubject): boolean => (row.source || '').toUpperCase() === 'SYSTEM';

const sourceLabel = (source?: string): string => {
  const value = (source || '').toUpperCase();
  if (value === 'SYSTEM') {
    return '系统';
  }
  if (value === 'MANUAL') {
    return '手工';
  }
  return source || '-';
};

const orgLabel = (row: RiskTagSubject): string =>
  row.orgName || (isSystem(row) ? '系统' : '-');

const userLabel = (row: RiskTagSubject): string =>
  row.createUser || (isSystem(row) ? '系统' : '-');

/**
 * 标签统计：按主体类型（交易对手 / 客户）查看可见标签及其打标主体。
 *
 * <p>Web 端是抽屉双栏，小程序无抽屉，改为「标签列表 → 标签明细」页面内二级视图：
 * 列表展示标签与主体数，点击标签后展示该标签下的打标主体（来源 / 组织 / 标记人 / 时间）。
 */
const TagStatsPage: React.FC = () => {
  const [tab, setTab] = useState<SubjectTab>('COUNTERPARTY');
  const [stats, setStats] = useState<RiskTagStat[]>([]);
  const [statsLoading, setStatsLoading] = useState(false);
  const [statsError, setStatsError] = useState('');
  const [keyword, setKeyword] = useState('');
  const [selectedTag, setSelectedTag] = useState<RiskTagStat | null>(null);
  const [subjects, setSubjects] = useState<RiskTagSubject[]>([]);
  const [subjectLoading, setSubjectLoading] = useState(false);
  const [subjectError, setSubjectError] = useState('');
  /** 明细请求序号：切换标签/返回时丢弃过期响应，避免慢请求覆盖当前标签明细 */
  const subjectSeq = useRef(0);

  /**
   * 统一错误提示：400/403 用弹窗展示后端 message（权限/可见性提示较长），
   * 其余用轻提示；同时把 message 返回给调用方做行内兜底，避免白屏。
   */
  const showRequestError = (err: unknown, title: string, fallback: string): string => {
    const message = (err as Error)?.message || fallback;
    const status = (err as { statusCode?: number })?.statusCode;
    if (status === 400 || status === 403 || /禁止访问|无权查看/.test(message)) {
      Taro.showModal({
        title,
        content: message,
        showCancel: false,
        confirmColor: '#165dff'
      });
    } else {
      Taro.showToast({ title: message, icon: 'none' });
    }
    return message;
  };

  const loadStats = useCallback(async (subjectType: SubjectTab) => {
    setStatsLoading(true);
    setStatsError('');
    try {
      setStats(await getRiskTagStats(subjectType));
    } catch (err) {
      console.error('[TagStats] 标签统计加载失败', err);
      setStats([]);
      setStatsError(showRequestError(err, '标签统计加载失败', '加载失败，请稍后重试'));
    } finally {
      setStatsLoading(false);
    }
  }, []);

  const loadSubjects = useCallback(async (tag: RiskTagStat) => {
    const seq = ++subjectSeq.current;
    setSubjectLoading(true);
    setSubjectError('');
    setSubjects([]);
    try {
      const list = await getRiskTagSubjects(tag.id);
      if (seq !== subjectSeq.current) {
        return;
      }
      setSubjects(list);
    } catch (err) {
      if (seq !== subjectSeq.current) {
        return;
      }
      console.error('[TagStats] 标签主体加载失败', err);
      setSubjectError(showRequestError(err, '标签明细加载失败', '加载失败，请稍后重试'));
    } finally {
      if (seq === subjectSeq.current) {
        setSubjectLoading(false);
      }
    }
  }, []);

  // 按当前 Tab 的 subjectType 拉取统计：切换 Tab 即重新取数，保证计数是最新的
  useEffect(() => {
    loadStats(tab);
  }, [tab, loadStats]);

  const filteredStats = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    if (!kw) {
      return stats;
    }
    return stats.filter((item) => (item.name || '').toLowerCase().includes(kw));
  }, [stats, keyword]);

  const handleTabChange = (next: SubjectTab) => {
    if (next === tab) {
      return;
    }
    subjectSeq.current += 1;
    setSelectedTag(null);
    setSubjects([]);
    setSubjectError('');
    setTab(next);
  };

  const openTag = (tag: RiskTagStat) => {
    setSelectedTag(tag);
    loadSubjects(tag);
  };

  const backToList = () => {
    subjectSeq.current += 1;
    setSelectedTag(null);
    setSubjects([]);
    setSubjectError('');
    setSubjectLoading(false);
  };

  if (selectedTag) {
    return (
      <View className={styles.page}>
        <View className={styles.detailHead}>
          <View className={styles.backRow} onClick={backToList}>
            <Text className={styles.backText}>← 返回标签列表</Text>
          </View>
          <View className={styles.detailTitleRow}>
            <View className={styles.dot} style={{ background: normalizeTagColor(selectedTag.color) }} />
            <Text className={styles.detailTitle}>{selectedTag.name}</Text>
            {selectedTag.builtin ? <Text className={styles.badge}>预置</Text> : null}
          </View>
          {selectedTag.description ? (
            <Text className={styles.detailDesc}>{selectedTag.description}</Text>
          ) : null}
          <Text className={styles.detailMeta}>
            {TAB_LABEL[selectedTag.subjectType] || '标签'} ·{' '}
            {Number(selectedTag.subjectCount) || 0} 个主体
          </Text>
        </View>

        <ScrollView scrollY className={styles.detailScroll}>
          {subjectLoading ? (
            <Text className={styles.state}>加载中...</Text>
          ) : subjectError ? (
            <View className={styles.stateBox} onClick={() => loadSubjects(selectedTag)}>
              <Text className={styles.stateError}>{subjectError}</Text>
              <Text className={styles.stateRetry}>点击重试</Text>
            </View>
          ) : subjects.length === 0 ? (
            <EmptyState text="暂无打标主体" />
          ) : (
            subjects.map((row, index) => (
              <View key={`${row.subjectKey}-${index}`} className={styles.subjectItem}>
                <View className={styles.subjectHead}>
                  <Text className={styles.subjectName}>{row.subjectKey || '--'}</Text>
                  <Text
                    className={classnames(
                      styles.sourceTag,
                      isSystem(row) ? styles.sourceSystem : styles.sourceManual
                    )}
                  >
                    {sourceLabel(row.source)}
                  </Text>
                </View>
                <View className={styles.metaRow}>
                  <Text className={styles.metaLabel}>标记组织</Text>
                  <Text className={styles.metaValue}>{orgLabel(row)}</Text>
                </View>
                <View className={styles.metaRow}>
                  <Text className={styles.metaLabel}>标记人</Text>
                  <Text className={styles.metaValue}>{userLabel(row)}</Text>
                </View>
                <View className={styles.metaRow}>
                  <Text className={styles.metaLabel}>标记时间</Text>
                  <Text className={styles.metaValue}>{formatTime(row.createTime)}</Text>
                </View>
              </View>
            ))
          )}
        </ScrollView>
      </View>
    );
  }

  return (
    <View className={styles.page}>
      <View className={styles.header}>
        <Text className={styles.headerTitle}>标签统计</Text>
        <Text className={styles.headerSub}>查看当前可见标签及被打标主体</Text>

        <View className={styles.tabs}>
          {TAB_OPTIONS.map((option) => {
            const active = tab === option.key;
            return (
              <View
                key={option.key}
                className={classnames(styles.tab, active && styles.tabActive)}
                onClick={() => handleTabChange(option.key)}
              >
                <Text className={classnames(styles.tabText, active && styles.tabTextActive)}>
                  {option.label}
                </Text>
              </View>
            );
          })}
        </View>

        <View className={styles.searchBox}>
          <Input
            className={styles.searchInput}
            placeholder="搜索标签名称"
            placeholderClass={styles.searchPlaceholder}
            value={keyword}
            confirmType="search"
            onInput={(event) => setKeyword(event.detail.value)}
          />
          {keyword ? (
            <Text className={styles.searchClear} onClick={() => setKeyword('')}>
              清除
            </Text>
          ) : null}
        </View>
      </View>

      <ScrollView scrollY className={styles.listScroll}>
        {statsLoading ? (
          <Text className={styles.state}>加载中...</Text>
        ) : statsError ? (
          <View className={styles.stateBox} onClick={() => loadStats(tab)}>
            <Text className={styles.stateError}>{statsError}</Text>
            <Text className={styles.stateRetry}>点击重试</Text>
          </View>
        ) : filteredStats.length === 0 ? (
          <EmptyState text={keyword ? '无匹配标签' : '暂无标签'} />
        ) : (
          filteredStats.map((tag) => (
            <View key={tag.id} className={styles.tagItem} onClick={() => openTag(tag)}>
              <View className={styles.dot} style={{ background: normalizeTagColor(tag.color) }} />
              <View className={styles.tagText}>
                <Text className={styles.tagName}>{tag.name}</Text>
                {tag.description ? <Text className={styles.tagDesc}>{tag.description}</Text> : null}
              </View>
              {tag.builtin ? <Text className={styles.badge}>预置</Text> : null}
              <Text className={styles.tagCount}>{Number(tag.subjectCount) || 0} 个主体</Text>
              <Text className={styles.arrow}>›</Text>
            </View>
          ))
        )}
      </ScrollView>
    </View>
  );
};

export default TagStatsPage;
