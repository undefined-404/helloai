<template>
  <div class="change-password-required">
    <el-card class="card">
      <template #header>
        <div class="header">
          <span class="title">首次登录安全验证</span>
          <el-button
            link
            type="primary"
            @click="logout"
          >
            退出登录
          </el-button>
        </div>
      </template>
      <el-alert
        class="tip"
        type="warning"
        :closable="false"
        title="当前账号正在使用初始密码或管理员重置的临时密码"
        description="为了保护账号安全，必须修改密码后才能继续使用平台。新密码不能与当前密码相同，至少 6 位。"
      />
      <ChangePasswordDialog
        v-model="dialogVisible"
        forced
        :on-changed="handleChanged"
      />
      <div class="actions">
        <el-button
          type="primary"
          @click="dialogVisible = true"
        >
          修改密码
        </el-button>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { authApi } from '@/api/auth'
import { useAuthStore } from '@/stores/auth'
import ChangePasswordDialog from '@/components/ChangePasswordDialog.vue'

const router = useRouter()
const auth = useAuthStore()
const dialogVisible = ref(true)

onMounted(() => {
  if (!auth.isAdmin) router.replace('/login')
})

async function logout() {
  try {
    await authApi.logout()
  } catch {
    // 会话不存在时忽略服务端登出失败
  } finally {
    auth.logout()
    router.replace('/login')
  }
}

function handleChanged() {
  // 后端已注销会话；清前端登录态后用新密码重新登录
  dialogVisible.value = false
  auth.logout()
  router.replace('/login')
}
</script>

<style scoped>
.change-password-required {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--ha-bg);
}
.card {
  width: 440px;
}
.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.title {
  font-weight: 600;
}
.tip {
  margin-bottom: 16px;
}
.actions {
  display: flex;
  justify-content: flex-end;
}
</style>
