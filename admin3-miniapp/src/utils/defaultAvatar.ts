/**
 * 默认头像库（小程序端）
 *
 * 与 Web 端 `admin3-ui/src/utils/avatar.ts` 使用相同的散列与取模规则：
 * 没有头像的用户按用户 ID 固定落到 8 张内置默认头像之一，
 * 多次渲染、换页面、重启小程序都不会变，两端看到的也是同一张。
 */
import default1 from '@/assets/avatars/default-1.png';
import default2 from '@/assets/avatars/default-2.png';
import default3 from '@/assets/avatars/default-3.png';
import default4 from '@/assets/avatars/default-4.png';
import default5 from '@/assets/avatars/default-5.png';
import default6 from '@/assets/avatars/default-6.png';
import default7 from '@/assets/avatars/default-7.png';
import default8 from '@/assets/avatars/default-8.png';

export const DEFAULT_AVATAR_COUNT = 8;

const DEFAULT_AVATAR_PATHS: string[] = [
  default1,
  default2,
  default3,
  default4,
  default5,
  default6,
  default7,
  default8
];

/** 稳定散列：同一描述串始终得到同一序号（与 Web 端一致） */
const hashSeed = (seed: string): number => {
  let hash = 0;
  for (let index = 0; index < seed.length; index += 1) {
    hash = (hash * 31 + seed.charCodeAt(index)) >>> 0;
  }
  return hash;
};

/** 用户对应的默认头像 */
export function defaultAvatarPath(
  userId?: number | string | null,
  fallbackSeed?: string | null
): string {
  const hasId = userId !== undefined && userId !== null && `${userId}` !== '';
  const seed = hasId ? `user:${userId}` : `name:${fallbackSeed || ''}`;
  return DEFAULT_AVATAR_PATHS[hashSeed(seed) % DEFAULT_AVATAR_COUNT];
}
