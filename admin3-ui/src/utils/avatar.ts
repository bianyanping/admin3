/**
 * 默认头像库
 *
 * 没有上传头像的用户按用户 ID 固定落到 8 张内置默认头像之一：
 * 同一用户在 Web 与小程序、以及多次渲染之间都拿到同一张，不会每次随机变化。
 * 小程序端 `src/utils/defaultAvatar.ts` 使用完全相同的散列与取模规则，
 * 两端必须同步修改。
 */
export const DEFAULT_AVATAR_COUNT = 8;

const DEFAULT_AVATAR_URLS = Array.from(
  { length: DEFAULT_AVATAR_COUNT },
  (_, index) => `/avatars/default-${index + 1}.png`
);

/** 稳定散列：同一描述串始终得到同一序号 */
const hashSeed = (seed: string): number => {
  let hash = 0;
  for (let index = 0; index < seed.length; index += 1) {
    hash = (hash * 31 + seed.charCodeAt(index)) >>> 0;
  }
  return hash;
};

/** 用户对应的默认头像地址 */
export function defaultAvatarUrl(userId?: number | string | null, fallbackSeed?: string | null): string {
  const hasId = userId !== undefined && userId !== null && `${userId}` !== '';
  const seed = hasId ? `user:${userId}` : `name:${fallbackSeed || ''}`;
  return DEFAULT_AVATAR_URLS[hashSeed(seed) % DEFAULT_AVATAR_COUNT];
}

/** 展示用头像：用户已设置则用其头像，否则落到默认头像库 */
export function resolveUserAvatar(
  avatar?: string | null,
  userId?: number | string | null,
  fallbackSeed?: string | null
): string {
  const value = (avatar || '').trim();
  return value || defaultAvatarUrl(userId, fallbackSeed);
}
