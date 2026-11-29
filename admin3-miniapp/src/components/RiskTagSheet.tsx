import React, { useState } from 'react';
import { Text, View } from '@tarojs/components';
import Taro from '@tarojs/taro';
import classnames from 'classnames';
import styles from './RiskTagSheet.module.scss';
import type { RiskTagItem } from '@/types';
import { linkRiskTag, unlinkRiskTag } from '@/services/api';

export type RiskSubjectType = 'CUSTOMER' | 'COUNTERPARTY';

interface TagOption {
  code: string;
  name: string;
  desc: string;
  tone: 'danger' | 'warning';
  permission: string;
}

/** 与后端内置标签一致（RiskDatabaseService.ensurePresets） */
const OPTIONS: Record<RiskSubjectType, TagOption[]> = {
  COUNTERPARTY: [
    {
      code: 'BLACKLIST_CP',
      name: '重点关注对象',
      desc: '需要重点留意的往来对象，分析页会按关注往来提示',
      tone: 'danger',
      permission: 'risk:counterparty:manage'
    },
    {
      code: 'FUNDER',
      name: '外部出资方',
      desc: '出资人 / 资金来源方，分析页会按资金来源提示',
      tone: 'warning',
      permission: 'risk:funder:manage'
    }
  ],
  CUSTOMER: [
    {
      code: 'BLACKLIST_CUSTOMER',
      name: '重点关注户名',
      desc: '户名自身被列为重点关注',
      tone: 'danger',
      permission: 'risk:blacklist:manage'
    }
  ]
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
 * 风险标签底部弹层：选择「黑名单/资方」并确认，支持取消标记。
 *
 * <p>复用 Web 端 /risk/tags/link 接口与同一套内置标签，不新建数据模型。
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
  if (!visible || !subjectKey) {
    return null;
  }
  const can = (permission: string) =>
    permissions.includes('*') || permissions.includes(permission);
  const options = OPTIONS[subjectType].filter((option) => can(option.permission));
  const tagged = (code: string) => tags.some((tag) => tag.code === code);

  const toggle = async (option: TagOption) => {
    const isTagged = tagged(option.code);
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
                  color: option.tone,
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
          ? `没有标记权限，请联系管理员配置 ${option.permission}`
          : message,
        showCancel: false
      });
    } finally {
      setBusy('');
    }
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
          </View>
          <Text className={styles.cancel} onClick={onClose}>
            关闭
          </Text>
        </View>

        {options.length === 0 ? (
          <View className={styles.empty}>
            <Text>没有可用的标记权限，请联系管理员配置个人标记库维护权限</Text>
          </View>
        ) : (
          <View className={styles.list}>
            {options.map((option) => {
              const isTagged = tagged(option.code);
              return (
                <View key={option.code} className={styles.item}>
                  <View className={styles.itemText}>
                    <View className={styles.itemTitleRow}>
                      <Text
                        className={classnames(
                          styles.itemName,
                          option.tone === 'danger' ? styles.nameDanger : styles.nameWarning
                        )}
                      >
                        {option.name}
                      </Text>
                      {isTagged ? <Text className={styles.tagged}>已标记</Text> : null}
                    </View>
                    <Text className={styles.itemDesc}>{option.desc}</Text>
                  </View>
                  <View
                    className={classnames(
                      styles.action,
                      isTagged && styles.actionCancel,
                      busy === option.code && styles.actionBusy
                    )}
                    onClick={() => (busy ? undefined : toggle(option))}
                  >
                    <Text className={styles.actionText}>
                      {busy === option.code ? '处理中' : isTagged ? '取消' : '标记'}
                    </Text>
                  </View>
                </View>
              );
            })}
          </View>
        )}
        <Text className={styles.tip}>标记后立即生效，Web 端个人标记库与分析页同步展示</Text>
      </View>
    </View>
  );
};

export default RiskTagSheet;
