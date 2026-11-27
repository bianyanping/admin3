import React, { useEffect, useMemo, useState } from 'react';
import { Input, ScrollView, Text, View } from '@tarojs/components';
import { searchBanks, type BankOption } from '@/constants/banks';
import styles from './BankPicker.module.scss';

interface Props {
  visible: boolean;
  /** 传值时在列表顶部额外提供「自动识别」项（value 为空串） */
  autoLabel?: string;
  onSelect: (bank: BankOption) => void;
  onCancel: () => void;
}

/** 可搜索的银行选择面板（上传前指定银行 / 识别失败后选择） */
const BankPicker: React.FC<Props> = ({ visible, autoLabel, onSelect, onCancel }) => {
  const [keyword, setKeyword] = useState('');

  // 每次打开都从完整列表开始
  useEffect(() => {
    if (visible) setKeyword('');
  }, [visible]);

  const banks = useMemo(() => searchBanks(keyword), [keyword]);

  if (!visible) return null;

  return (
    <View className={styles.mask} onClick={onCancel}>
      <View className={styles.panel} onClick={(e) => e.stopPropagation()}>
        <View className={styles.head}>
          <Text className={styles.title}>选择银行</Text>
          <Text className={styles.cancel} onClick={onCancel}>
            取消
          </Text>
        </View>
        <View className={styles.searchBox}>
          <Input
            className={styles.search}
            value={keyword}
            placeholder="搜索银行名称或简称，如 北部湾、农行"
            confirmType="search"
            onInput={(e) => setKeyword(e.detail.value)}
          />
        </View>
        <ScrollView scrollY className={styles.list}>
          {autoLabel ? (
            <View
              className={styles.item}
              onClick={() => onSelect({ label: autoLabel, value: '' })}
            >
              <Text className={styles.itemLabel}>{autoLabel}</Text>
              <Text className={styles.itemCode}>默认</Text>
            </View>
          ) : null}
          {banks.length === 0 ? (
            <View className={styles.empty}>
              <Text>没有匹配的银行，请换个关键词</Text>
            </View>
          ) : (
            banks.map((bank) => (
              <View key={bank.value} className={styles.item} onClick={() => onSelect(bank)}>
                <Text className={styles.itemLabel}>{bank.label}</Text>
                <Text className={styles.itemCode}>{bank.value}</Text>
              </View>
            ))
          )}
        </ScrollView>
      </View>
    </View>
  );
};

export default BankPicker;
