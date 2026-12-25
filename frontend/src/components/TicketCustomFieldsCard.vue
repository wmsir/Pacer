<template>
  <div v-if="hasVisibleFields" class="section-card-wrapper">
    <el-card shadow="hover" class="custom-fields-card">
      <template #header>
        <div class="section-title-wrap">
          <el-icon style="color: var(--c-accent);"><Tickets /></el-icon>
          <span>业务上线与执行约束属性</span>
          <el-tag size="small" type="info" effect="plain" style="margin-left: 8px;">
            基于所属实例与资源组定制规范
          </el-tag>
        </div>
      </template>

      <div class="custom-fields-grid">
        <div v-if="customFields?.releaseVersion" class="cf-item">
          <span class="cf-label">上线发布版本号：</span>
          <el-tag size="default" type="primary" effect="dark" class="mono-bold">
            {{ customFields.releaseVersion }}
          </el-tag>
        </div>

        <div v-if="customFields?.releaseDate" class="cf-item">
          <span class="cf-label">计划上线日期 (年月日)：</span>
          <span class="cf-val font-mono">{{ customFields.releaseDate }}</span>
        </div>

        <div
          v-if="customFields?.executionTimeRange && customFields.executionTimeRange.length > 0"
          class="cf-item"
        >
          <span class="cf-label">允许执行时间窗口：</span>
          <el-tag size="default" type="warning" effect="light" class="font-mono">
            {{
              Array.isArray(customFields.executionTimeRange)
                ? customFields.executionTimeRange.join(' ~ ')
                : customFields.executionTimeRange
            }}
          </el-tag>
        </div>

        <div v-if="customFields?.demandNo" class="cf-item">
          <span class="cf-label">关联需求/任务单号：</span>
          <span class="cf-val font-mono">{{ customFields.demandNo }}</span>
        </div>

        <div v-for="entry in extraEntries" :key="entry.key" class="cf-item">
          <span class="cf-label">{{ entry.label }}：</span>
          <span class="cf-val">{{ entry.value }}</span>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Tickets } from '@element-plus/icons-vue'

const props = defineProps<{
  customFields: Record<string, any> | null
}>()

const KNOWN_KEYS = new Set(['releaseVersion', 'releaseDate', 'executionTimeRange', 'demandNo'])

const extraEntries = computed(() => {
  if (!props.customFields || typeof props.customFields !== 'object') return []
  return Object.entries(props.customFields)
    .filter(([key, val]) => {
      if (KNOWN_KEYS.has(key)) return false
      if (val === null || val === undefined || val === '') return false
      if (Array.isArray(val) && val.length === 0) return false
      return true
    })
    .map(([key, val]) => ({
      key,
      label: key,
      value: Array.isArray(val) ? val.join(' ~ ') : String(val)
    }))
})

const hasVisibleFields = computed(() => {
  const cf = props.customFields
  if (!cf || typeof cf !== 'object') return false
  return Boolean(
    cf.releaseVersion ||
      cf.releaseDate ||
      (cf.executionTimeRange && cf.executionTimeRange.length > 0) ||
      cf.demandNo ||
      extraEntries.value.length > 0
  )
})
</script>

<style scoped>
.section-card-wrapper {
  width: 100%;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
}

.custom-fields-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 16px;
  background: var(--c-muted-bg);
  padding: 16px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
}

.cf-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.cf-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text-2);
  white-space: nowrap;
}

.cf-val {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.font-mono {
  font-family: var(--fwpt-font-mono, monospace);
}

.mono-bold {
  font-family: var(--fwpt-font-mono, monospace);
  font-weight: 700;
}
</style>
