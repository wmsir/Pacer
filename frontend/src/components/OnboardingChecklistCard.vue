<template>
  <el-card v-if="visible" shadow="never" class="onboarding-card">
    <div class="onboarding-header">
      <div>
        <div class="onboarding-title">
          <span>{{ $t('onboarding.title') }}</span>
          <el-tag size="small" type="primary" effect="plain">{{ completedCount }} / {{ steps.length }}</el-tag>
        </div>
        <div class="onboarding-sub">{{ $t('onboarding.subtitle') }}</div>
      </div>
      <el-button link size="small" @click="dismiss">{{ $t('onboarding.dismiss') }}</el-button>
    </div>

    <el-progress :percentage="Math.round((completedCount / steps.length) * 100)" :stroke-width="6" style="margin: 10px 0 14px" />

    <div class="onboarding-grid">
      <div
        v-for="(step, idx) in steps"
        :key="step.key"
        class="onboarding-step"
        :class="{ done: step.done }"
        @click="router.push(step.route)"
      >
        <div class="step-badge">{{ step.done ? '✓' : idx + 1 }}</div>
        <div class="step-body">
          <div class="step-title">{{ step.title }}</div>
          <div class="step-desc">{{ step.desc }}</div>
        </div>
        <el-button size="small" :type="step.done ? 'success' : 'primary'" :plain="step.done">
          {{ step.done ? $t('onboarding.done') : $t('onboarding.go') }}
        </el-button>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import request from '../utils/request'

const props = defineProps<{
  totalInstances?: number
  totalTickets?: number
}>()

const STORAGE_KEY = 'pacer_onboarding_dismissed_v1'
const router = useRouter()
const { t } = useI18n()

const dismissed = ref(localStorage.getItem(STORAGE_KEY) === '1')
const resourceGroupCount = ref(0)
const userCount = ref(1)

const steps = computed(() => [
  {
    key: 'instance',
    title: t('onboarding.step1Title'),
    desc: t('onboarding.step1Desc'),
    route: '/instance/create',
    done: (props.totalInstances ?? 0) > 0
  },
  {
    key: 'rg',
    title: t('onboarding.step2Title'),
    desc: t('onboarding.step2Desc'),
    route: '/resource-group-list',
    done: resourceGroupCount.value > 0
  },
  {
    key: 'users',
    title: t('onboarding.step3Title'),
    desc: t('onboarding.step3Desc'),
    route: '/user-list',
    done: userCount.value > 1
  },
  {
    key: 'ticket',
    title: t('onboarding.step4Title'),
    desc: t('onboarding.step4Desc'),
    route: '/ticket-create',
    done: (props.totalTickets ?? 0) > 0
  }
])

const completedCount = computed(() => steps.value.filter(s => s.done).length)
const visible = computed(() => !dismissed.value && completedCount.value < steps.value.length)

const dismiss = () => {
  dismissed.value = true
  try {
    localStorage.setItem(STORAGE_KEY, '1')
  } catch {
    // ignore
  }
}

onMounted(async () => {
  if (dismissed.value) return
  try {
    const [rgRes, uRes]: any = await Promise.allSettled([
      request.get('/v1/instance/resource-groups', { silentError: true } as any),
      request.get('/v1/user/list', { params: { page: 1, size: 5 }, silentError: true } as any)
    ])
    if (rgRes.status === 'fulfilled' && Array.isArray(rgRes.value?.data)) {
      resourceGroupCount.value = rgRes.value.data.length
    }
    if (uRes.status === 'fulfilled') {
      const d = uRes.value?.data
      userCount.value = Array.isArray(d) ? d.length : (d?.total ?? d?.records?.length ?? 1)
    }
  } catch {
    // best-effort
  }
})
</script>

<style scoped>
.onboarding-card { margin-bottom: 18px; border: 1px solid #bfdbfe; background: linear-gradient(135deg, #f8fbff 0%, #ffffff 100%); }
.onboarding-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; }
.onboarding-title { display: flex; align-items: center; gap: 8px; font-weight: 700; font-size: 15px; color: #0f172a; }
.onboarding-sub { font-size: 12px; color: #64748b; margin-top: 3px; }
.onboarding-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px; }
.onboarding-step { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border-radius: 8px; border: 1px solid #e2e8f0; background: #fff; cursor: pointer; transition: all .15s ease; }
.onboarding-step:hover { border-color: #3b82f6; transform: translateY(-1px); }
.onboarding-step.done { background: #f0fdf4; border-color: #bbf7d0; }
.step-badge { width: 24px; height: 24px; border-radius: 50%; background: #eff6ff; color: #2563eb; display: flex; align-items: center; justify-content: center; font-weight: 700; font-size: 12px; flex-shrink: 0; }
.onboarding-step.done .step-badge { background: #16a34a; color: #fff; }
.step-body { flex: 1; min-width: 0; }
.step-title { font-size: 13px; font-weight: 600; color: #0f172a; }
.step-desc { font-size: 11px; color: #64748b; margin-top: 2px; }
</style>
