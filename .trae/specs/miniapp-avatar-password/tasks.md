# Tasks：小程序头像修复 + 更换头像 / 修改密码

> 依据 `spec.md` 执行，顺序即依赖顺序。

## T1 后端：补「当前用户自助更换头像」接口
- [ ] `admin3-server/.../sys/service/UserService.java`：新增 `updateAvatar(Long userId, String avatar)`（`@Transactional`，空值置 `null`，`save`）
- [ ] `admin3-server/.../controller/UserController.java`：新增 `@PutMapping("/me/avatar")`，从 `SessionItemHolder` 取当前 `userId`，调用 `updateAvatar`，返回 `200`；新增 `record UpdateAvatarRequest(String avatar)`

验收：`mvn -o -pl admin3-server -am compile -DskipTests` 通过；`PUT /users/me/avatar` 与 `PUT /users/{userId}` 不冲突。

## T2 小程序 API 层
- [ ] `admin3-miniapp/src/services/api.ts`
  - [ ] `resolveAvatarUrl(value)`：绝对地址原样；`/` 或 `storage/` 前缀补 `resolveApiBase()`；其它返回 `''`
  - [ ] `uploadAvatarFile(filePath, fileName)`：`Taro.uploadFile` → `/storage/upload?category=avatar`，字段 `files`，带 token；401 走统一登出；返回首条 `url`（缺省用 `key` 拼 `storage/fetch/<key>`）
  - [ ] `updateAvatar(avatar)`：`PUT /users/me/avatar`
  - [ ] `changePassword(oldPassword, newPassword)`：`POST /users/password`

验收：`npx tsc --noEmit` 无新增错误。

## T3 「我的」页头像展示修复
- [ ] `pages/mine/index.tsx`：`avatarUrl = resolveAvatarUrl(profile?.avatar)`；`avatarBroken` state 在 `profile?.avatar` 变化时重置
- [ ] 无可用地址或加载失败 → 昵称首字圆形占位
- [ ] `index.module.scss`：新增 `.avatarWrap` / `.avatarFallback`

验收：开发者工具无 `Failed to load image ... __pageframe__/pages/mine/storage/fetch/...`。

## T4 「我的」页更换头像
- [ ] `handleChangeAvatar`：`chooseImage`（压缩）→ `uploadAvatarFile` → `updateAvatar` → `setProfile`
- [ ] 取消选图静默返回；上传/保存失败 toast 提示后端 message
- [ ] 头像本身可点击；功能列表新增「更换头像」

验收：换头像即时生效，重新登录后仍为新头像。

## T5 「我的」页修改密码
- [ ] 页内密码弹层：旧密码 / 新密码 / 确认密码 / 取消 / 确认
- [ ] 校验：非空、新密码 ≥ 6 位、两次一致、新旧不同
- [ ] 成功 → 提示「请使用新密码重新登录」→ `clear()` + `reLaunch('/pages/login/index')`
- [ ] 失败 → 展示后端 message；提交中禁用关闭
- [ ] 功能列表新增「修改密码」；`index.module.scss` 新增弹层样式

验收：旧密码错误提示「旧密码不正确」；改密后新密码可登录（小程序与 Web 一致）。

## T6 构建与自检
- [ ] `admin3-miniapp`：`npx tsc --noEmit` + `npm run build:weapp`，核对 `dist` 产物包含新逻辑
- [ ] `admin3-server`：`mvn -o -pl admin3-server -am compile -DskipTests`
- [ ] 不重启后端、不重新打 jar（除非用户另行要求）
