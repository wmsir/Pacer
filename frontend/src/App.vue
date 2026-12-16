<script setup lang="ts">
/**
 * 根组件入口
 * 全局挂载了 v-watermark 防止截图泄露，并通过 ElConfigProvider 动态同步中/英文语言包；
 * 在华为鸿蒙 PC 运行时同步监听文件管理器双击 .sql 触发的实时打开事件。
 */
import { computed, onBeforeUnmount, onMounted } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import enUs from 'element-plus/es/locale/lang/en'
import { consumePendingOpenFileViaHarmony, isHarmonyRuntime } from './utils/harmony'

const router = useRouter()
const route = useRoute()
const { locale } = useI18n()
const elementLocale = computed(() => (locale.value === 'en' ? enUs : zhCn))

const handleHarmonyOpenFileEvent = () => {
  if (!isHarmonyRuntime()) return
  if (route.path === '/local-workbench') return
  const pending = consumePendingOpenFileViaHarmony()
  if (pending && (pending.ok === false || pending.error)) {
    ElMessage.error(pending.error || '打开本地 SQL 文件失败')
    return
  }
  if (pending && typeof pending.content === 'string') {
    try {
      sessionStorage.setItem('pacer_pending_open_file', JSON.stringify(pending))
    } catch {
      // ignore
    }
    router.push('/local-workbench')
  }
}

onMounted(() => {
  window.addEventListener('pacer-harmony-open-file', handleHarmonyOpenFileEvent)
})

onBeforeUnmount(() => {
  window.removeEventListener('pacer-harmony-open-file', handleHarmonyOpenFileEvent)
})
</script>

<template>
  <el-config-provider :locale="elementLocale">
    <div v-watermark class="app-root">
      <router-view></router-view>
    </div>
  </el-config-provider>
</template>

<style scoped>
.app-root {
  height: 100%;
  width: 100%;
  overflow: hidden;
  position: relative;
}
</style>
