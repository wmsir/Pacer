<template>
  <section
    v-if="detectedParams.length > 0 || forceVisible"
    class="sql-param-profile-bar"
    aria-label="命名 SQL 参数配置方案与快捷执行栏"
  >
    <div class="param-bar-top">
      <div class="param-title-group">
        <span class="param-badge">命名参数 ({{ detectedParams.length }})</span>
        <span v-if="detectedParams.length === 0" class="muted-hint">
          在 SQL 中写入 <code>:user_id</code>、<code>${start_date}</code> 或 <code>@region</code> 即可在此绑定多套参数方案
        </span>
      </div>

      <div class="param-profile-actions">
        <el-select
          v-model="selectedProfileId"
          size="small"
          clearable
          placeholder="切换已存参数方案..."
          style="width: 170px;"
          @change="handleSelectProfile"
        >
          <el-option v-for="p in profiles" :key="p.id" :label="p.name" :value="p.id" />
        </el-select>
        <el-button size="small" plain @click="handleSaveProfile">保存参数方案</el-button>
        <el-button
          v-if="selectedProfileId"
          size="small"
          link
          type="danger"
          @click="handleDeleteSelectedProfile"
        >
          删除方案
        </el-button>
        <el-button
          v-if="detectedParams.length > 0"
          size="small"
          @click="showPreview = !showPreview"
        >
          {{ showPreview ? '收起预览' : '预览实参 SQL' }}
        </el-button>
        <el-button
          v-if="detectedParams.length > 0"
          size="small"
          plain
          @click="emit('apply-resolved-sql', resolvedSql)"
        >
          替换为实参
        </el-button>
        <el-button
          v-if="detectedParams.length > 0"
          size="small"
          type="primary"
          @click="emit('run-resolved-sql', resolvedSql)"
        >
          带参立即查询
        </el-button>
      </div>
    </div>

    <div v-if="detectedParams.length > 0" class="param-inputs-strip">
      <div v-for="p in detectedParams" :key="p.name" class="param-input-cell">
        <label class="param-token-lbl" :for="`sql-p-${p.name}`">{{ p.token }}</label>
        <el-input
          :id="`sql-p-${p.name}`"
          v-model="paramValues[p.name]"
          size="small"
          :placeholder="p.type === 'number' ? '数值，如 1001' : p.type === 'date' ? '2027-01-01' : '输入参数值'"
          class="param-mini-input"
          @keyup.enter="emit('run-resolved-sql', resolvedSql)"
        />
      </div>
    </div>

    <pre v-if="showPreview && detectedParams.length > 0" class="param-resolved-preview">{{ resolvedSql }}</pre>
  </section>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  applySqlParamProfile,
  extractSqlNamedParams,
  parseParamProfiles,
  removeParamProfile,
  upsertParamProfile,
  type SqlParamProfile
} from '../../utils/omniFlagshipTools'

const props = withDefaults(
  defineProps<{
    sql: string
    storageScopeKey?: string
    forceVisible?: boolean
  }>(),
  {
    storageScopeKey: 'pacer.sqlParamProfiles.v1',
    forceVisible: false
  }
)

const emit = defineEmits<{
  (e: 'run-resolved-sql', resolvedSql: string): void
  (e: 'apply-resolved-sql', resolvedSql: string): void
}>()

const profiles = ref<SqlParamProfile[]>([])
const selectedProfileId = ref('')
const showPreview = ref(false)
const paramValues = reactive<Record<string, string>>({})

const detectedParams = computed(() => extractSqlNamedParams(props.sql || ''))

const resolvedSql = computed(() => applySqlParamProfile(props.sql || '', paramValues))

const loadProfilesFromStorage = () => {
  try {
    profiles.value = parseParamProfiles(localStorage.getItem(props.storageScopeKey))
  } catch {
    profiles.value = []
  }
}

const persistProfilesToStorage = () => {
  try {
    localStorage.setItem(props.storageScopeKey, JSON.stringify(profiles.value))
  } catch {
    // ignore storage quota errors
  }
}

watch(
  () => props.storageScopeKey,
  () => {
    loadProfilesFromStorage()
  }
)

watch(
  detectedParams,
  (list) => {
    for (const item of list) {
      if (paramValues[item.name] === undefined) {
        paramValues[item.name] = ''
      }
    }
  },
  { immediate: true }
)

const handleSelectProfile = (id: string) => {
  if (!id) return
  const hit = profiles.value.find((p) => p.id === id)
  if (!hit) return
  for (const [k, v] of Object.entries(hit.values)) {
    paramValues[k] = v
  }
}

const handleSaveProfile = async () => {
  try {
    const currentHit = profiles.value.find((p) => p.id === selectedProfileId.value)
    const { value } = await ElMessageBox.prompt('请输入参数方案名称（同名方案将更新覆盖）：', '保存 SQL 参数方案', {
      inputValue: currentHit?.name || '常用排查参数集',
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputPattern: /\S+/,
      inputErrorMessage: '方案名称不能为空'
    })
    const snapshot: Record<string, string> = {}
    for (const p of detectedParams.value) {
      snapshot[p.name] = paramValues[p.name] ?? ''
    }
    for (const [k, v] of Object.entries(paramValues)) {
      if (v !== '' && snapshot[k] === undefined) snapshot[k] = v
    }
    profiles.value = upsertParamProfile(profiles.value, {
      name: value.trim(),
      values: snapshot
    })
    selectedProfileId.value = profiles.value[0]?.id || ''
    persistProfilesToStorage()
    ElMessage.success(`已保存参数方案【${value.trim()}】`)
  } catch {}
}

const handleDeleteSelectedProfile = () => {
  if (!selectedProfileId.value) return
  profiles.value = removeParamProfile(profiles.value, selectedProfileId.value)
  selectedProfileId.value = ''
  persistProfilesToStorage()
  ElMessage.success('已删除参数方案')
}

defineExpose({
  hasActiveParams: () => detectedParams.value.length > 0,
  getResolvedSql: () => resolvedSql.value
})

onMounted(() => {
  loadProfilesFromStorage()
})
</script>

<style scoped>
.sql-param-profile-bar {
  padding: 8px 14px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.param-bar-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.param-title-group,
.param-profile-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.param-badge {
  font-size: 12px;
  font-weight: 700;
  padding: 2px 8px;
  border-radius: 4px;
  background: rgba(37, 99, 235, 0.12);
  color: var(--c-accent);
}

.muted-hint {
  font-size: 12px;
  color: var(--c-text-3);
}

.param-inputs-strip {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.param-input-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.param-token-lbl {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
}

.param-mini-input {
  width: 150px;
}

.param-mini-input :deep(input) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.param-resolved-preview {
  margin: 0;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  max-block-size: 110px;
  overflow-y: auto;
}
</style>
