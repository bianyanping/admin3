import React, { useState } from 'react';
import { ScrollView, Text, View } from '@tarojs/components';
import classnames from 'classnames';
import styles from './StatementUploadResultSheet.module.scss';
import type { StatementUploadItem, StatementUploadItemStatus } from '@/utils/statementUpload';

const STATUS_LABEL: Record<StatementUploadItemStatus, string> = {
  pending: '等待上传',
  uploading: '上传中',
  success: '成功',
  duplicated: '已存在',
  merged: '已合并',
  failed: '失败'
};

const DONE_STATUSES: StatementUploadItemStatus[] = ['success', 'duplicated', 'merged'];

interface Props {
  visible: boolean;
  items: StatementUploadItem[];
  /** 是否仍有文件在上传/解析（期间不可关闭面板） */
  uploading: boolean;
  onRetry: (id: string) => void;
  onClose: () => void;
}

/** 多文件上传结果面板：逐条展示成功/重复/失败原因，失败项可单独重试 */
const StatementUploadResultSheet: React.FC<Props> = ({
  visible,
  items,
  uploading,
  onRetry,
  onClose
}) => {
  const [expandedWarnings, setExpandedWarnings] = useState<Record<string, boolean>>({});

  if (!visible) return null;

  const doneCount = items.filter((item) => DONE_STATUSES.includes(item.status)).length;
  const failedCount = items.filter((item) => item.status === 'failed').length;
  const current = items.find((item) => item.status === 'uploading');

  const toggleWarnings = (id: string) => {
    setExpandedWarnings((prev) => ({ ...prev, [id]: !prev[id] }));
  };

  return (
    <View
      className={styles.mask}
      onClick={() => {
        if (!uploading) onClose();
      }}
    >
      <View className={styles.panel} onClick={(event) => event.stopPropagation()}>
        <View className={styles.head}>
          <View className={styles.headText}>
            <Text className={styles.title}>上传结果</Text>
            <Text className={styles.subtitle}>
              {uploading && current
                ? `正在上传：${current.file.name}`
                : `共 ${items.length} 个，成功 ${doneCount} 个${
                    failedCount ? `，失败 ${failedCount} 个` : ''
                  }`}
            </Text>
          </View>
          {uploading ? (
            <Text className={styles.headHint}>上传中…</Text>
          ) : (
            <Text className={styles.close} onClick={onClose}>
              关闭
            </Text>
          )}
        </View>

        <ScrollView scrollY className={styles.list}>
          {items.map((item) => (
            <View key={item.id} className={styles.item}>
              <View className={styles.itemHead}>
                <Text className={styles.name}>{item.file.name}</Text>
                <Text className={classnames(styles.badge, styles[`badge_${item.status}`])}>
                  {STATUS_LABEL[item.status]}
                </Text>
              </View>
              {item.status === 'uploading' ? (
                <Text className={styles.detail}>正在上传并解析，请稍候…</Text>
              ) : null}
              {item.error ? (
                <Text className={classnames(styles.detail, styles.error)}>{item.error}</Text>
              ) : null}
              {item.summary ? (
                <Text className={classnames(styles.detail, styles.summary)}>{item.summary}</Text>
              ) : null}
              {item.result?.warnings?.length ? (
                <View className={styles.warningBox}>
                  <View className={styles.warningHead} onClick={() => toggleWarnings(item.id)}>
                    <Text className={styles.warningTitle}>
                      校验提示 {item.result.warnings.length} 条
                    </Text>
                    <Text className={styles.warningToggle}>
                      {expandedWarnings[item.id] ? '收起' : '查看详情'}
                    </Text>
                  </View>
                  {expandedWarnings[item.id] ? (
                    <View className={styles.warningList}>
                      {item.result.warnings.map((warning, index) => (
                        <View
                          key={`${item.id}-warning-${index}`}
                          className={styles.warningItem}
                        >
                          <Text className={styles.warningIndex}>{index + 1}.</Text>
                          <Text className={styles.warningText}>{warning}</Text>
                        </View>
                      ))}
                    </View>
                  ) : null}
                </View>
              ) : null}
              {!uploading && item.status === 'failed' && item.retryable ? (
                <View className={styles.retry} onClick={() => onRetry(item.id)}>
                  <Text className={styles.retryText}>重试</Text>
                </View>
              ) : null}
            </View>
          ))}
        </ScrollView>

        <View className={styles.footer}>
          <View
            className={classnames(styles.footerBtn, uploading && styles.footerBtnDisabled)}
            onClick={() => {
              if (!uploading) onClose();
            }}
          >
            <Text className={styles.footerBtnText}>{uploading ? '上传中…' : '完成'}</Text>
          </View>
        </View>
      </View>
    </View>
  );
};

export default StatementUploadResultSheet;
