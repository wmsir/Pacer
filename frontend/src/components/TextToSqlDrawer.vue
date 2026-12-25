<template>
  <el-drawer
    :model-value="modelValue"
    title="智能自然语言生成只读 SQL (Text-to-SQL)"
    size="540px"
    append-to-body
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="t2s-container">
      <!-- 显著数据隐私与安全边界声明 -->
      <div class="t2s-privacy-badge" role="note">
        <el-icon class="privacy-icon"><Lock /></el-icon>
        <div class="privacy-text">
          <strong>隐私与安全保障：</strong>
          仅向模型传入目标表 DDL 结构，绝不上传任何业务数据；生成后自动执行只读语法与脱敏侧信道预检
        </div>
      </div>

      <!-- 目标库上下文 -->
      <div class="t2s-context-bar">
        <span class="ctx-label">当前目标数据库：</span>
        <el-tag size="small" type="success" effect="plain" class="mono-text">
          {{ dbName || '未选择数据库' }}
        </el-tag>
        <span class="ctx-count">可选 {{ tables.length }} 张表（单次最多选择 12 张）</span>
      </div>

      <el-form label-position="top" class="t2s-form" @submit.prevent="handleGenerate">
        <!-- 目标表多选 -->
        <el-form-item :label="`选择参与生成的目标数据表（已选 ${selectedTables.length} / 12）`" required>
          <el-select
            v-model="selectedTables"
            multiple
            filterable
            collapse-tags
            collapse-tags-tooltip
            :multiple-limit="12"
            placeholder="请选择 1~12 张目标表以提取表结构 DDL"
            style="width: 100%;"
            no-data-text="当前数据库暂无可选表"
          >
            <el-option
              v-for="tbl in tables"
              :key="tbl.tableName"
              :label="tbl.tableComment ? `${tbl.tableName} (${tbl.tableComment})` : tbl.tableName"
              :value="tbl.tableName"
            >
              <div class="tbl-option-row">
                <span class="tbl-opt-name mono-text">{{ tbl.tableName }}</span>
                <span v-if="tbl.tableComment" class="tbl-opt-comment">{{ tbl.tableComment }}</span>
              </div>
            </el-option>
          </el-select>
        </el-form-item>

        <!-- 快捷提问芯片 -->
        <div class="t2s-chips-wrap">
          <span class="chips-label">快捷提问模板：</span>
          <el-tag
            v-for="chip in quickPromptChips"
            :key="chip"
            size="small"
            type="info"
            effect="plain"
            class="prompt-chip"
            @click="applyQuickPrompt(chip)"
          >
            {{ chip }}
          </el-tag>
        </div>

        <!-- 自然语言查询需求 -->
        <el-form-item label="描述您的只读查询需求" required>
          <el-input
            v-model="promptText"
            type="textarea"
            :rows="4"
            maxlength="1000"
            show-word-limit
            placeholder="例如：统计近 7 天每天的新增订单数和总金额，按日期倒序展示前 30 条..."
            @keydown.ctrl.enter.prevent="handleGenerate"
            @keydown.meta.enter.prevent="handleGenerate"
          />
        </el-form-item>

        <div class="t2s-actions-row">
          <span class="shortcut-tip">快捷键：Ctrl / ⌘ + Enter 立即生成</span>
          <div class="action-btns">
            <el-button :disabled="generating" @click="handleReset">清空</el-button>
            <el-button
              type="primary"
              :icon="MagicStick"
              :loading="generating"
              :disabled="!canGenerate"
              @click="handleGenerate"
            >
              生成只读 SQL
            </el-button>
          </div>
        </div>
      </el-form>

      <!-- 生成错误提示 -->
      <el-alert
        v-if="errorMessage"
        :title="errorMessage"
        type="error"
        show-icon
        :closable="false"
      />

      <!-- 生成结果展示区 -->
      <section v-if="result" class="t2s-result-card" aria-label="生成结果">
        <div class="result-badges-row">
          <el-tag size="small" type="primary" effect="dark">DDL-Only</el-tag>
          <el-tag
            size="small"
            :type="result.readOnlyVerified ? 'success' : 'danger'"
            effect="dark"
          >
            {{ result.readOnlyVerified ? '只读校验通过' : '只读校验未通过' }}
          </el-tag>
          <el-tag
            size="small"
            :type="result.maskingSideChannelPassed ? 'success' : 'danger'"
            effect="dark"
          >
            {{ result.maskingSideChannelPassed ? '脱敏侧信道通过' : '脱敏侧信道拦截' }}
          </el-tag>
          <el-tag
            v-if="result.mode"
            size="small"
            :type="result.mode === 'AI_MODEL' ? 'success' : 'warning'"
            effect="plain"
          >
            {{ result.mode === 'AI_MODEL' ? '智能模型生成' : '离线规则回退' }}
          </el-tag>
        </div>

        <div class="sql-preview-box">
          <div class="sql-preview-head">
            <span>生成的只读查询 SQL</span>
            <el-button size="small" link type="primary" :icon="CopyDocument" @click="copyGeneratedSql">
              复制 SQL
            </el-button>
          </div>
          <pre class="sql-preview-code"><code>{{ result.sql }}</code></pre>
        </div>

        <div v-if="result.tablesUsed && result.tablesUsed.length > 0" class="used-tables-row">
          <span class="used-label">涉及表：</span>
          <el-tag
            v-for="t in result.tablesUsed"
            :key="t"
            size="small"
            type="info"
            effect="plain"
            class="mono-text"
          >
            {{ t }}
          </el-tag>
        </div>

        <div v-if="result.explanation" class="explanation-box">
          <div class="exp-title">生成逻辑与查询说明</div>
          <div class="exp-body">{{ result.explanation }}</div>
        </div>

        <el-alert
          v-if="result.warnings && result.warnings.length > 0"
          type="warning"
          :closable="false"
          show-icon
          title="安全与优化提示"
        >
          <ul class="warning-list">
            <li v-for="(w, idx) in result.warnings" :key="idx">{{ w }}</li>
          </ul>
        </el-alert>

        <div class="apply-footer">
          <el-button
            type="success"
            size="default"
            :icon="Check"
            :disabled="!result.sql"
            @click="handleApplySql"
          >
            填入查询编辑器
          </el-button>
        </div>
      </section>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Check, CopyDocument, Lock, MagicStick } from '@element-plus/icons-vue'
import request from '../utils/request'

interface TableOption {
  tableName: string
  tableComment?: string
}

interface TextToSqlResult {
  sql: string
  explanation?: string
  tablesUsed?: string[]
  ddlOnlyEnforced?: boolean
  readOnlyVerified?: boolean
  maskingSideChannelPassed?: boolean
  mode?: string
  warnings?: string[]
}

const props = defineProps<{
  modelValue: boolean
  instanceId: number | string | null
  dbName: string
  tables: TableOption[]
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'apply-sql', sql: string): void
}>()

const selectedTables = ref<string[]>([])
const promptText = ref('')
const generating = ref(false)
const errorMessage = ref('')
const result = ref<TextToSqlResult | null>(null)

const quickPromptChips = [
  '查询最新 20 条记录并按主键或时间倒序',
  '按天统计近 7 天记录数量变化趋势',
  '按状态字段分组汇总记录数及占比',
  '排查关键字段为空或异常值的记录（前 50 条）'
]

const canGenerate = computed(() => {
  return (
    Boolean(props.instanceId) &&
    Boolean(props.dbName) &&
    selectedTables.value.length > 0 &&
    promptText.value.trim().length > 0
  )
})

const syncDefaultTables = () => {
  const validNames = new Set(props.tables.map(t => t.tableName))
  selectedTables.value = selectedTables.value.filter(t => validNames.has(t))
  if (selectedTables.value.length === 0 && props.tables.length > 0) {
    selectedTables.value = props.tables.slice(0, 3).map(t => t.tableName)
  }
}

watch(
  () => props.modelValue,
  visible => {
    if (visible) {
      errorMessage.value = ''
      syncDefaultTables()
    }
  }
)

watch(
  () => [props.instanceId, props.dbName],
  () => {
    selectedTables.value = []
    result.value = null
    errorMessage.value = ''
  }
)

const applyQuickPrompt = (chip: string) => {
  promptText.value = chip
}

const handleReset = () => {
  promptText.value = ''
  result.value = null
  errorMessage.value = ''
}

const handleGenerate = async () => {
  if (!canGenerate.value || generating.value) return
  generating.value = true
  errorMessage.value = ''
  result.value = null
  try {
    const cleanPrompt = promptText.value.trim()
    const res: any = await request.post('/v1/query-workbench/text-to-sql', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      tableNames: selectedTables.value,
      prompt: cleanPrompt,
      naturalLanguagePrompt: cleanPrompt
    })
    const data = res?.data || {}
    if (!data.sql) {
      throw new Error('未能根据当前描述生成有效的只读 SQL，请补充更明确的条件或表名')
    }
    result.value = {
      sql: String(data.sql),
      explanation: data.explanation ? String(data.explanation) : '',
      tablesUsed: Array.isArray(data.tablesUsed) ? data.tablesUsed : selectedTables.value,
      ddlOnlyEnforced: data.ddlOnlyEnforced !== false,
      readOnlyVerified: data.readOnlyVerified !== false,
      maskingSideChannelPassed: data.maskingSideChannelPassed !== false,
      mode: data.mode ? String(data.mode) : undefined,
      warnings: Array.isArray(data.warnings) ? data.warnings : []
    }
  } catch (err: any) {
    errorMessage.value = err?.response?.data?.message || err?.message || '生成只读 SQL 失败，请重试'
  } finally {
    generating.value = false
  }
}

const copyGeneratedSql = async () => {
  if (!result.value?.sql) return
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(result.value.sql)
      ElMessage.success('已复制生成的只读 SQL')
      return
    }
  } catch {
    // Fallback below
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = result.value.sql
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    if (ok) ElMessage.success('已复制生成的只读 SQL')
  } catch {
    ElMessage.error('复制失败，请手动选中 SQL 复制')
  }
}

const handleApplySql = () => {
  if (!result.value?.sql) return
  emit('apply-sql', result.value.sql)
  emit('update:modelValue', false)
}
</script>

<style scoped>
.t2s-container {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.t2s-privacy-badge {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 11px 13px;
  border-radius: 8px;
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
  color: var(--c-success-strong);
  font-size: 12.5px;
  line-height: 1.55;
}

.privacy-icon {
  font-size: 18px;
  margin-top: 2px;
  flex-shrink: 0;
  color: var(--c-success);
}

.t2s-context-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12.5px;
  color: var(--c-text-2);
}

.ctx-count {
  margin-left: auto;
  color: var(--c-text-3);
  font-size: 12px;
}

.tbl-option-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}

.tbl-opt-name {
  font-weight: 600;
}

.tbl-opt-comment {
  color: var(--c-text-3);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 180px;
}

.t2s-chips-wrap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
}

.chips-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.prompt-chip {
  cursor: pointer;
  transition: all 0.15s ease;
}

.prompt-chip:hover {
  border-color: var(--c-accent);
  color: var(--c-accent);
  background: var(--c-accent-soft);
}

.t2s-actions-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.shortcut-tip {
  font-size: 12px;
  color: var(--c-text-3);
}

.action-btns {
  display: flex;
  gap: 8px;
}

.t2s-result-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px;
  border-radius: 8px;
  border: 1px solid var(--c-border-strong);
  background: var(--c-muted-bg);
}

.result-badges-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.sql-preview-box {
  border-radius: 6px;
  border: 1px solid var(--c-border);
  background: var(--c-surface);
  overflow: hidden;
}

.sql-preview-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 12px;
  background: var(--c-subtle);
  border-bottom: 1px solid var(--c-border);
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
}

.sql-preview-code {
  margin: 0;
  padding: 12px;
  font-family: var(--fwpt-font-mono, ui-monospace, SFMono-Regular, Consolas, monospace);
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--c-text);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 240px;
  overflow-y: auto;
}

.used-tables-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  color: var(--c-text-2);
}

.explanation-box {
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
}

.exp-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--c-text);
  margin-bottom: 4px;
}

.exp-body {
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--c-text-2);
}

.warning-list {
  margin: 4px 0 0 16px;
  padding: 0;
  font-size: 12px;
  line-height: 1.55;
}

.apply-footer {
  display: flex;
  justify-content: flex-end;
}

.mono-text {
  font-family: var(--fwpt-font-mono, ui-monospace, SFMono-Regular, Consolas, monospace);
}
</style>
