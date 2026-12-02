<template>
  <div class="user-page">
    <!-- 头像 + 账户信息：同一块白色面板内左右排布 -->
    <section class="hero">
      <div class="avatar-box" @click="showDialog">
        <el-avatar :size="88" :src="avatarImg"/>
        <span class="avatar-mask">更换头像</span>
      </div>
      <div class="hero-info">
        <div class="hero-name">{{ username }}</div>
        <div class="hero-desc">{{ form.desc || defaultIntro }}</div>
        <el-form class="intro-form" label-width="76px" @submit.prevent>
          <el-form-item label="个人简介">
            <el-input
              v-model="form.desc"
              maxlength="60"
              show-word-limit
              placeholder="一句话介绍自己"
            ></el-input>
            <el-button
              type="primary"
              class="intro-save"
              :disabled="form.desc === (userinfo.intro || '')"
              @click="onSubmit"
            >保存</el-button>
          </el-form-item>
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
        label-position="top"
        class="pwd-form"
      >
        <div class="pwd-grid">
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
              placeholder="至少 6 位"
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
        </div>
        <div class="pwd-actions">
          <el-button type="primary" :loading="pwdSubmitting" @click="onChangePassword">
            确认修改
          </el-button>
        </div>
      </el-form>
    </section>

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

// 未设置简介时的兜底文案（语池以服务端 InspirationalQuotes 为准，新用户由后端随机分配）
const defaultIntro = '保持热爱，奔赴山海。';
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
/* 整页一块白色面板：不再灰底白卡交错，内容按一屏排布，不产生右侧滚动条 */
.user-page {
  height: 100%;
  min-height: 0;
  box-sizing: border-box;
  padding: 24px 28px;
  background: #fff;
  border-radius: 4px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

/* ===== 头像 + 账户信息 ===== */
.hero {
  flex: none;
  display: flex;
  align-items: flex-start;
  gap: 28px;
}

.avatar-box {
  position: relative;
  width: 88px;
  height: 88px;
  flex: none;
  border-radius: 50%;
  overflow: hidden;
  cursor: pointer;
  background: #f5f7fa;
  border: 1px solid #ebeef5;
}

.avatar-mask {
  position: absolute;
  left: 0;
  top: 0;
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  color: #fff;
  background: rgba(0, 0, 0, 0.45);
  opacity: 0;
  transition: opacity 0.2s ease;
}

.avatar-box:hover .avatar-mask {
  opacity: 1;
}

.hero-info {
  flex: 1 1 0;
  min-width: 0;
}

.hero-name {
  font-size: 20px;
  font-weight: 600;
  line-height: 28px;
  color: #262626;
}

.hero-desc {
  margin-top: 4px;
  font-size: 13px;
  line-height: 20px;
  color: #909399;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.intro-form {
  margin-top: 12px;
  max-width: 560px;
}

.intro-form :deep(.el-form-item) {
  margin-bottom: 0;
}

.intro-save {
  margin-left: 12px;
  flex: none;
}

.divider {
  margin: 20px 0;
}

/* ===== 修改密码 ===== */
.pwd-section {
  flex: none;
}

.section-head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 14px;
}

.section-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}

.section-tip {
  font-size: 12px;
  color: #909399;
}

.pwd-form {
  max-width: 760px;
}

.pwd-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0 20px;
}

.pwd-grid :deep(.el-form-item) {
  margin-bottom: 16px;
}

.pwd-grid :deep(.el-form-item__label) {
  padding-bottom: 4px;
  line-height: 20px;
}

.pwd-actions {
  margin-top: 2px;
}

/* 窄屏：允许内容纵向排布并自然滚动，避免表单被压扁 */
@media (max-width: 900px) {
  .user-page {
    height: auto;
    min-height: 100%;
    overflow: visible;
    padding: 18px 16px;
  }

  .hero {
    gap: 16px;
  }

  .pwd-grid {
    grid-template-columns: 1fr;
  }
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
