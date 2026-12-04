<template>
  <div class="user-page">
    <div class="user-inner">
      <!-- 头像 + 账户信息 -->
      <section class="profile">
        <div class="avatar-box" @click="showDialog">
          <el-avatar :size="80" :src="avatarImg"/>
          <span class="avatar-mask">更换头像</span>
        </div>
        <div class="profile-main">
          <div class="profile-name">{{ username }}</div>

          <el-form class="intro-form" label-width="112px" @submit.prevent>
            <el-form-item label="个人简介">
              <el-input
                v-model="form.desc"
                maxlength="60"
                show-word-limit
                placeholder="一句话介绍自己"
              ></el-input>
            </el-form-item>
            <div class="form-actions">
              <el-button
                type="primary"
                :disabled="form.desc === (userinfo.intro || '')"
                @click="onSubmit"
              >保存简介</el-button>
            </div>
          </el-form>
        </div>
      </section>

      <el-divider class="divider"/>

      <!-- 修改密码 -->
      <section class="pwd-section">
        <div class="section-head">
          <span class="section-title">修改密码</span>
          <span class="section-tip">修改成功后需要重新登录</span>
        </div>
        <el-form
          ref="pwdFormRef"
          :model="pwdForm"
          :rules="pwdRules"
          label-width="112px"
          class="pwd-form"
        >
          <el-form-item label="旧密码" prop="old">
            <el-input
              type="password"
              v-model="pwdForm.old"
              show-password
              autocomplete="current-password"
              placeholder="请输入旧密码"
            ></el-input>
          </el-form-item>
          <el-form-item label="新密码" prop="new">
            <el-input
              type="password"
              v-model="pwdForm.new"
              show-password
              autocomplete="new-password"
              placeholder="至少 6 位字符"
            ></el-input>
          </el-form-item>
          <el-form-item label="确认新密码" prop="confirm">
            <el-input
              type="password"
              v-model="pwdForm.confirm"
              show-password
              autocomplete="new-password"
              placeholder="再次输入新密码"
              @keyup.enter="onChangePassword"
            ></el-input>
          </el-form-item>
          <div class="form-actions">
            <el-button type="primary" :loading="pwdSubmitting" @click="onChangePassword">
              确认修改
            </el-button>
          </div>
        </el-form>
      </section>
    </div>

    <el-dialog title="裁剪图片" v-model="dialogVisible" width="600px">
      <vue-cropper
          ref="cropper"
          :src="imgSrc"
          :ready="cropImage"
          :zoom="cropImage"
          :cropmove="cropImage"
          style="width: 100%; height: 400px"
      ></vue-cropper>

      <template #footer>
				<span class="dialog-footer">
					<el-button class="crop-demo-btn" type="primary"
          >选择图片
						<input class="crop-input" type="file" name="image" accept="image/*" @change="setImage"/>
					</el-button>
					<el-button type="primary" @click="saveAvatar">上传并保存</el-button>
				</span>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts" name="user">
import {reactive, ref} from 'vue';
import {useRouter} from 'vue-router';
import VueCropper from 'vue-cropperjs';
import 'cropperjs/dist/cropper.css';
import {ElMessage} from "element-plus";
import {changePassword, updateIntro} from "../api/user";
import {useBasicStore} from "../store/basic";
import {resolveUserAvatar} from "../utils/avatar";

const form = reactive({
  desc: ''
});
const basicStore = useBasicStore();
const userinfo = basicStore.userinfo;
form.desc = userinfo.intro || '';

const onSubmit = async () => {
  try {
    if (form.desc !== (userinfo.intro || '')) {
      await updateIntro(form.desc);
      userinfo.intro = form.desc;
      ElMessage.success('个人简介已保存');
    }
  } catch (e) {
    // 请求异常已由拦截器提示
  }
};

// ===== 修改密码：旧密码 + 新密码 + 确认新密码，成功后清登录态回登录页 =====
const router = useRouter();
const pwdFormRef = ref();
const pwdSubmitting = ref(false);
const pwdForm = reactive({
  old: '',
  new: '',
  confirm: ''
});
const pwdRules = {
  old: [{required: true, message: '请输入旧密码', trigger: 'blur'}],
  new: [
    {required: true, message: '请输入新密码', trigger: 'blur'},
    {min: 6, message: '新密码至少 6 位', trigger: 'blur'}
  ],
  confirm: [
    {required: true, message: '请再次输入新密码', trigger: 'blur'},
    {
      validator: (_rule: any, value: string, callback: (error?: Error) => void) => {
        if (value !== pwdForm.new) {
          callback(new Error('两次输入的新密码不一致'));
          return;
        }
        callback();
      },
      trigger: 'blur'
    }
  ]
};

const onChangePassword = async () => {
  if (pwdSubmitting.value || !pwdFormRef.value) {
    return;
  }
  const valid = await pwdFormRef.value.validate().catch(() => false);
  if (!valid) {
    return;
  }
  if (pwdForm.new !== pwdForm.confirm) {
    ElMessage.warning('两次输入的新密码不一致');
    return;
  }
  pwdSubmitting.value = true;
  try {
    await changePassword(pwdForm.old, pwdForm.new);
    ElMessage.success('密码修改成功，请重新登录');
    pwdForm.old = '';
    pwdForm.new = '';
    pwdForm.confirm = '';
    // 与服务端会话无关：本地登录态一并清空，回到登录页重新认证
    localStorage.removeItem('token');
    basicStore.setUserinfo({
      token: '',
      userId: null,
      username: '',
      avatar: '',
      intro: '',
      credential: {},
      permissions: []
    });
    router.replace('/login');
  } catch (e) {
    // 请求异常已由拦截器提示
  } finally {
    pwdSubmitting.value = false;
  }
};

const username = ref(userinfo.username);
const avatarImg = ref(resolveUserAvatar(userinfo.avatar, userinfo.userId));
const imgSrc = ref('');
const cropImg = ref('');
const dialogVisible = ref(false);
const cropper: any = ref();

const showDialog = () => {
  dialogVisible.value = true;
  imgSrc.value = avatarImg.value;
};

const setImage = (e: any) => {
  const file = e.target.files[0];
  if (!file.type.includes('image/')) {
    return;
  }
  const reader = new FileReader();
  reader.onload = (event: any) => {
    dialogVisible.value = true;
    imgSrc.value = event.target.result;
    cropper.value && cropper.value.replace(event.target.result);
  };
  reader.readAsDataURL(file);
};

const cropImage = () => {
  cropImg.value = cropper.value.getCroppedCanvas().toDataURL();
};

const saveAvatar = () => {
  avatarImg.value = cropImg.value;
  dialogVisible.value = false;
};
</script>

<style scoped>
/* 设计规范：8px 栅格；间距只用 8/16/24/32；字号 18/14/12 对应行高 28/22/20 */
.user-page {
  height: 100%;
  min-height: 0;
  box-sizing: border-box;
  padding: 32px;
  background: #fff;
  border-radius: 4px;
  overflow: hidden;
}

/* 内容列固定上限并居中：宽屏下左右留白一致，不出现右侧空旷 */
.user-inner {
  width: 100%;
  max-width: 720px;
  margin: 0 auto;
}

/* ===== 头像 + 账户信息 ===== */
.profile {
  display: flex;
  align-items: flex-start;
  gap: 24px;
}

.avatar-box {
  position: relative;
  width: 80px;
  height: 80px;
  flex: none;
  box-sizing: border-box;
  border: 1px solid #e5e6eb;
  border-radius: 50%;
  overflow: hidden;
  cursor: pointer;
  background: #f7f8fa;
}

.avatar-mask {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  line-height: 20px;
  color: #fff;
  background: rgba(0, 0, 0, 0.45);
  opacity: 0;
  transition: opacity 0.2s ease;
}

.avatar-box:hover .avatar-mask {
  opacity: 1;
}

.profile-main {
  flex: 1 1 0;
  min-width: 0;
}

.profile-name {
  font-size: 18px;
  line-height: 28px;
  font-weight: 600;
  color: #1f2329;
}

.intro-form {
  margin-top: 16px;
}

/* 表单统一规格：标签 88px 右对齐、与输入框同一基线（行高=输入框高 40px） */
.intro-form :deep(.el-form-item),
.pwd-form :deep(.el-form-item) {
  margin-bottom: 0;
}

.intro-form :deep(.el-form-item__label),
.pwd-form :deep(.el-form-item__label) {
  height: 40px;
  line-height: 40px;
  padding-right: 16px;
  font-size: 14px;
  color: #646a73;
}

.intro-form :deep(.el-input__wrapper),
.pwd-form :deep(.el-input__wrapper) {
  min-height: 40px;
}

/* 操作按钮统一右对齐到表单右边缘 */
.form-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}

/* ===== 分区 ===== */
.divider {
  margin: 32px 0;
  border-color: #e5e6eb;
}

.section-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-bottom: 24px;
}

.section-title {
  font-size: 18px;
  line-height: 28px;
  font-weight: 600;
  color: #1f2329;
}

.section-tip {
  font-size: 12px;
  line-height: 20px;
  color: #8f959e;
}

/* 密码三项间距 24px，与分区间距一致 */
.pwd-form :deep(.el-form-item) {
  margin-bottom: 24px;
}

.pwd-form :deep(.el-form-item:last-of-type) {
  margin-bottom: 0;
}

.crop-demo-btn {
  position: relative;
}

.crop-input {
  position: absolute;
  width: 100px;
  height: 40px;
  left: 0;
  top: 0;
  opacity: 0;
  cursor: pointer;
}
</style>
