<script setup lang="ts">
/**
 * 根组件入口
 * 全局挂载了 v-watermark 防止截图泄露，并通过 ElConfigProvider 动态同步 17 种语言包；
 * 在华为鸿蒙 PC 运行时同步监听文件管理器双击 .sql 触发的实时打开事件。
 */
import { computed, onBeforeUnmount, onMounted } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import type { Language } from 'element-plus/es/locale'
import enLocale from 'element-plus/es/locale/lang/en'
import zhCnLocale from 'element-plus/es/locale/lang/zh-cn'
import zhTwLocale from 'element-plus/es/locale/lang/zh-tw'
import deLocale from 'element-plus/es/locale/lang/de'
import jaLocale from 'element-plus/es/locale/lang/ja'
import hiLocale from 'element-plus/es/locale/lang/hi'
import frLocale from 'element-plus/es/locale/lang/fr'
import ruLocale from 'element-plus/es/locale/lang/ru'
import itLocale from 'element-plus/es/locale/lang/it'
import ptLocale from 'element-plus/es/locale/lang/pt'
import koLocale from 'element-plus/es/locale/lang/ko'
import esLocale from 'element-plus/es/locale/lang/es'
import trLocale from 'element-plus/es/locale/lang/tr'
import idLocale from 'element-plus/es/locale/lang/id'
import nlLocale from 'element-plus/es/locale/lang/nl'
import arLocale from 'element-plus/es/locale/lang/ar'
import viLocale from 'element-plus/es/locale/lang/vi'
import { initAppLocale, normalizeAppLocale, type AppLocale } from './i18n'
import { consumePendingOpenFileViaHarmony, isHarmonyRuntime } from './utils/harmony'

const ELEMENT_LOCALES: Record<AppLocale, Language> = {
  en: enLocale,
  'zh-CN': zhCnLocale,
  'zh-TW': zhTwLocale,
  de: deLocale,
  ja: jaLocale,
  hi: hiLocale,
  fr: frLocale,
  ru: ruLocale,
  it: itLocale,
  pt: ptLocale,
  ko: koLocale,
  es: esLocale,
  tr: trLocale,
  id: idLocale,
  nl: nlLocale,
  ar: arLocale,
  vi: viLocale
}

const router = useRouter()
const route = useRoute()
const { locale } = useI18n()
const elementLocale = computed<Language>(() => {
  const norm = normalizeAppLocale(String(locale.value))
  return ELEMENT_LOCALES[norm] ?? enLocale
})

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
  initAppLocale()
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
