import React from 'react';
import { Text, View } from '@tarojs/components';
import classnames from 'classnames';
import styles from './index.module.scss';
import { tagBadgeStyle } from '@/utils/tagColor';
import type { RiskTagItem } from '@/types';

export interface RiskTagsProps {
  tags?: RiskTagItem[];
}

/**
 * 风险标签：徽章配色取标签自身的颜色，与 Web 端 RiskTags 组件一致，
 * 系统规则标签用虚线边框区分。
 */
const RiskTags: React.FC<RiskTagsProps> = ({ tags }) => {
  if (!tags || tags.length === 0) {
    return null;
  }
  return (
    <View className={styles.tags}>
      {tags.map((tag) => (
        <Text
          key={`${tag.id}-${tag.source}`}
          className={classnames(styles.tag, tag.source === 'SYSTEM' && styles.tagSystem)}
          style={tagBadgeStyle(tag.color)}
        >
          {tag.name}
          {tag.source === 'SYSTEM' ? <Text className={styles.source}>系统</Text> : null}
        </Text>
      ))}
    </View>
  );
};

export default RiskTags;
