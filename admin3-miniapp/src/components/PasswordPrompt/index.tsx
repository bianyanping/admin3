import React, { useEffect, useState } from 'react';
import { Input, Text, View } from '@tarojs/components';
import { usePasswordPromptStore } from '@/store/passwordPrompt';
import styles from './index.module.scss';

/**
 * 全局密码弹层：加密 PDF 需要打开密码时使用。
 *
 * <p>在 app.tsx 挂载一次，所有页面共用同一套样式与交互。
 * 输入框初始为空（只有 placeholder），支持明文/密文切换，错误时原地提示。
 */
const PasswordPrompt: React.FC = () => {
  const request = usePasswordPromptStore((state) => state.request);
  const confirm = usePasswordPromptStore((state) => state.confirm);
  const cancel = usePasswordPromptStore((state) => state.cancel);
  const [value, setValue] = useState('');
  const [plain, setPlain] = useState(false);
  const [localError, setLocalError] = useState('');

  // 每次重新弹出都从空值、密文状态开始，避免残留上一次输入
  useEffect(() => {
    setValue('');
    setPlain(false);
    setLocalError('');
  }, [request]);

  if (!request) return null;

  const error = localError || request.error || '';

  const submit = () => {
    const pwd = value.trim();
    if (!pwd) {
      setLocalError('请输入打开密码');
      return;
    }
    confirm(pwd);
  };

  return (
    <View className={styles.mask} catchMove onClick={cancel}>
      <View className={styles.card} onClick={(event) => event.stopPropagation()}>
        <Text className={styles.title}>{request.title || '需要打开密码'}</Text>
        <Text className={styles.desc}>{request.message || '该文件已加密，请输入打开密码'}</Text>

        <View className={`${styles.inputBox} ${error ? styles.inputBoxError : ''}`}>
          <Input
            className={styles.input}
            password={!plain}
            value={value}
            placeholder="请输入 PDF 打开密码"
            placeholderClass={styles.placeholder}
            placeholderStyle="color:#c9cdd4"
            focus
            confirmType="done"
            maxlength={64}
            onInput={(event) => {
              setValue(event.detail.value);
              if (localError) setLocalError('');
            }}
            onConfirm={submit}
          />
          <Text className={styles.eye} onClick={() => setPlain((prev) => !prev)}>
            {plain ? '隐藏' : '显示'}
          </Text>
        </View>

        {error ? <Text className={styles.error}>{error}</Text> : null}

        <View className={styles.actions}>
          <View className={styles.cancelBtn} onClick={cancel}>
            <Text className={styles.cancelText}>取消</Text>
          </View>
          <View className={styles.confirmBtn} onClick={submit}>
            <Text className={styles.confirmText}>继续解析</Text>
          </View>
        </View>
      </View>
    </View>
  );
};

export default PasswordPrompt;
