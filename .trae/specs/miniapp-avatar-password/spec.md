# 小程序「我的」页：头像展示修复 + 更换头像 / 修改密码

## 1. 背景与问题

小程序「我的」页头像加载失败，开发者工具报：

```
[渲染层网络层错误] Failed to load image
http://127.0.0.1:62780/__pageframe__/pages/mine/storage/fetch/0yumw_avatar.png net::OK
```

### 根因（已定位）

- 后端本地存储的 URL 前缀取自 `StorageConfig.address`（`LocalStorage.getUrl` = `config.getAddressWithEnv() + key`），
  当前配置是站点相对前缀 `storage/fetch/`，因此 `User.avatar` 落库值是相对地址
  `storage/fetch/avatars/2026/12/01/0yumw_avatar.png`（或历史 `storage/fetch/0yumw_avatar.png`）。
- Web 端从同源站点加载该相对地址正常；小程序 `<Image src>` 把相对地址按**页面路径**解析，
  于是变成 `.../pages/mine/storage/fetch/...`，必然 404。
- 历史数据里还可能有 `avatar.jpg`（Web 站点静态默认图），小程序包内不存在该资源。
- `/storage/fetch/**` 已在 `WebMvcConfiguration` 的 `AuthInterceptor` 排除列表中，
  因此补全成绝对地址后，小程序 `<Image>` 无需携带 token 即可加载。

### 缺少的能力

- 后端没有「当前登录用户自助换头像」的接口；`PUT /users/{userId}` 需要 `user:update` 权限，小程序用户通常没有。
- 小程序「我的」页没有换头像、改密码入口；密码接口 `POST /users/password`（旧密码校验，无权限要求）已存在但未接入。

## 2. 目标

1. 头像在任何来源值下都能正确解析为可访问的绝对地址；无头像 / 加载失败时展示占位（昵称首字），不再报渲染层网络错误。
2. 「我的」页支持更换头像：选图 → 上传到后端存储（`category=avatar`）→ 同步到用户资料 → 本地登录态刷新。
3. 「我的」页支持修改密码：旧密码 + 新密码 + 确认密码 → 校验 → 调后端 → 成功后清除本地登录态并回到登录页。

## 3. 方案

### 3.1 后端（admin3-server）

| 文件 | 改动 |
| --- | --- |
| `sys/service/UserService.java` | 新增 `@Transactional public User updateAvatar(Long userId, String avatar)`：`findUserById` → `setAvatar(trim/空置 null)` → `save`。与已有 `updateIntro` 同风格。 |
| `controller/UserController.java` | 新增 `@PutMapping("/me/avatar")` → 取 `SessionItemHolder` 里的 `UserinfoDTO.userId()` → `userService.updateAvatar(...)` → `200`。请求体 `record UpdateAvatarRequest(String avatar)`。 |

说明：
- 路径使用 `/users/me/avatar`（两段），与既有 `PUT /users/{userId}`（一段）不冲突，无需依赖路径优先级。
- 不加 `@RequiresPermissions`，与 `POST /users/password`、`PUT /users/intro` 保持一致（自助接口）。
- 落库值与 Web 端保持同一契约：存上传接口返回的相对 `url`（`storage/fetch/...`），由各端负责展示时补全。
- 不需要改 `StorageController` / `StorageServiceImpl`：`/storage/upload?category=avatar` 与 `storage/fetch` 已可用。

### 3.2 小程序（admin3-miniapp）

#### `src/services/api.ts`

1. `export function resolveAvatarUrl(value?: string | null): string`
   - 空 → `''`
   - `http://` / `https://` / `wxfile://` / `cloud://` 开头 → 原样返回
   - 以 `/` 开头 → `resolveApiBase() + value`
   - 以 `storage/` 开头 → `resolveApiBase() + '/' + value`
   - 其它（如历史 `avatar.jpg`）→ `''`（走占位）
2. `export async function uploadAvatarFile(filePath: string, fileName: string): Promise<string>`
   - `Taro.uploadFile({ url: ${resolveApiBase()}/storage/upload?category=avatar, filePath, name: 'files', fileName, header: Authorization })`
   - `401` → `clearToken()` + `redirectToLogin()` + 抛错；`>=400` → 解析 `message` 抛错
   - 解析返回数组，取第一条的 `url`；缺 `url` 时用 `key` 兜底拼 `storage/fetch/<key>`；都缺失抛错
3. `export async function updateAvatar(avatar: string): Promise<void>` → `request('/users/me/avatar', { method: 'PUT', data: { avatar } })`
4. `export async function changePassword(oldPassword: string, newPassword: string): Promise<void>` → `request('/users/password', { method: 'POST', data: { oldPassword, newPassword } })`
5. 非微信端（H5 mock）统一抛「请在微信中操作」，与现有上传逻辑一致。

#### `src/pages/mine/index.tsx`

- 头像：`const avatarUrl = resolveAvatarUrl(profile?.avatar)`；`avatarBroken` state（`profile?.avatar` 变化时重置）。
  - 有地址且未失败 → `<Image src={avatarUrl} mode="aspectFill" onError={() => setAvatarBroken(true)} />`
  - 否则 → 占位 `View` + 昵称首字（`nickname.slice(0,1)`）。
  - 头像可点击，触发 `handleChangeAvatar`。
- `handleChangeAvatar`：
  1. `Taro.chooseImage({ count: 1, sizeType: ['compressed'], sourceType: ['album','camera'] })`，用户取消 → 静默返回
  2. `Taro.showLoading({ title: '上传中' })` → `uploadAvatarFile(tempFilePath, 文件名)`（文件名从路径取 basename，缺省 `avatar.png`）
  3. `updateAvatar(url)` → `setProfile({ ...profile, avatar: url })` → `showToast('头像已更新')`
  4. `catch` → `showToast(message || '头像更新失败', icon: 'none')`；`finally` → `hideLoading`
- 密码弹层（页内浮层，不新增页面，避免改 `app.config.ts`）：
  - 状态：`pwdVisible`、`oldPwd`、`newPwd`、`confirmPwd`、`pwdSubmitting`
  - 校验：三项非空、新密码 ≥ 6 位、两次一致、新旧不同；不通过 `showToast` 提示
  - 提交：`changePassword(old, new)` → `showModal({ title:'密码已修改', content:'请使用新密码重新登录', showCancel:false })` → `clear()` + `Taro.reLaunch('/pages/login/index')`
  - 失败：展示后端 `message`（如「旧密码不正确」）
  - 关闭/遮罩点击：清空输入（提交中禁止关闭）
- 功能列表新增两项（放在「标签统计」之后、「重新登录」之前）：
  - 「更换头像 ›」→ `handleChangeAvatar`
  - 「修改密码 ›」→ 打开密码弹层

#### `src/pages/mine/index.module.scss`

新增：`.avatarFallback`（同尺寸圆形、主色浅底、居中首字）、`.avatarWrap`、`.pwdMask`、`.pwdDialog`、`.pwdTitle`、`.pwdInput`、`.pwdActions`、`.pwdCancel`、`.pwdConfirm`（复用现有 `$color-*` / `$spacing-*` / `$radius-*` 变量）。

## 4. 不做的事

- 不改 `StorageConfig.address` 配置，不改 `LocalStorage.getUrl`（Web 端同源相对地址仍按原样工作）。
- 不做头像裁剪、不做多文件上传、不新增页面。
- 不重新打包后端 jar、不重启服务（仅编译校验）；小程序只重新 `build:weapp` 产出 `dist`。

## 5. 验收与验证

1. `admin3-miniapp`：`npx tsc --noEmit`（仅 `src/` 需无错）；`npm run build:weapp` 成功。
2. `admin3-server`：`mvn -o -pl admin3-server -am compile -DskipTests` 编译通过。
3. 开发者工具（本地直连模式）：
   - 进入「我的」，历史相对地址头像正常显示，控制台无 `Failed to load image`。
   - 无头像用户显示昵称首字占位。
   - 更换头像后立即刷新显示，杀掉小程序重进（重新登录）后仍是新头像。
   - 修改密码：旧密码错误 → 提示「旧密码不正确」；成功后回到登录页，用新密码可重新绑定/登录，Web 端同密码可登录。
