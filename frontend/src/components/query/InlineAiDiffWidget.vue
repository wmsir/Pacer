<template>
  <section
    v-if="visible"
    class="inline-ai-diff-bar"
    role="region"
    aria-label="AI 内联 SQL 改写对比"
  >
    <div class="ai-diff-top">
      <div class="ai-diff-title">
        <el-tag size="small" type="primary" effect="dark">AI 内联改写 (Ctrl+I)</el-tag>
        <span class="ai-scope-hint">
          作用范围：<b>{{ isSelection ? '当前选中 SQL 片段' : '当前 SQL 语句' }}</b>
        </span>
      </div>
      <div class="ai-diff-mode-controls">
        <el-radio-group v-model="engineMode" size="small">
          <el-radio-button value="diagnose">根因诊断改写</el-radio-button>
          <el-radio-button value="optimize">智能优化改写</el-radio-button>
        </el-radio-group>
        <el-button size="small" link @click="handleDismiss">关闭 (Esc)</el-button>
      </div>
    </div>

    <div class="ai-prompt-row">
      <el-input
        ref="promptInputRef"
        v-model="instruction"
        size="small"
        clearable
        placeholder="输入改写指令，例如：消除全表扫描并改写 YEAR() 为范围索引条件、补齐安全分页..."
        @keydown.enter.prevent="runAiRewrite"
        @keydown.esc.prevent="handleDismiss"
      />
      <el-button size="small" type="primary" :loading="loading" @click="runAiRewrite">
        生成改写对比
      </el-button>
    </div>

    <div class="ai-preset-chips">
      <el-tag
        v-for="preset in QUICK_PRESETS"
        :key="preset"
        size="small"
        effect="plain"
        class="preset-chip"
        @click="applyPresetAndRun(preset)"
      >
        {{ preset }}
      </el-tag>
    </div>

    <div v-if="errorMessage" class="ai-diff-error">
      <el-alert :title="errorMessage" type="warning" :closable="false" show-icon />
    </div>

    <!-- 绿/红行级 Diff 预览与 Tab 采纳 / Esc 放弃 -->
    <div v-if="rewrittenSql" class="diff-preview-box">
      <div class="diff-preview-head">
        <div class="diff-stats">
          <span class="stat-removed">-{{ diffResult.removedCount }} 行</span>
          <span class="stat-added">+{{ diffResult.addedCount }} 行</span>
          <span v-if="summaryNote" class="diff-note">{{ summaryNote }}</span>
        </div>
        <div class="diff-actions">
          <el-button size="small" type="success" @click="handleAccept">
            采纳改写 (Tab)
          </el-button>
          <el-button size="small" plain @click="handleDismiss">
            放弃 (Esc)
          </el-button>
        </div>
      </div>

      <div class="diff-lines-scroll">
        <div
          v-for="(line, idx) in diffResult.lines"
          :key="`dl-${idx}`"
          class="diff-line"
          :class="`is-${line.kind.toLowerCase()}`"
        >
          <span class="dl-gutter">{{ line.kind === 'REMOVED' ? '-' : (line.kind === 'ADDED' ? '+' : ' ') }}</span>
          <span class="dl-num">{{ line.oldLineNo ?? '' }}</span>
          <span class="dl-num">{{ line.newLineNo ?? '' }}</span>
          <code class="dl-text">{{ line.text }}</code>
        </div>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import {
  computeInlineSqlDiff,
  extractSqlFromAiResponse
} from '../../utils/nextGenGovernanceTools'

const props = withDefaults(
  defineProps<{
    visible: boolean
    selectedSql: string
    isSelection?: boolean
    instanceId?: string | number | ''
    dbName?: string
    tables?: string[]
  }>(),
  {
    isSelection: false,
    instanceId: '',
    dbName: '',
    tables: () => []
  }
)

const emit = defineEmits<{
  (e: 'update:visible', val: boolean): void
  (e: 'accept', payload: { rewrittenSql: string; isSelection: boolean }): void
  (e: 'dismiss'): void
}>()

const QUICK_PRESETS = [
  '消除全表扫描与函数索引失效，输出等价高性能 SQL',
  '优化深分页与排序开销并避免 SELECT *',
  '规范关键字格式、补全表别名并限制返回行数'
]

const engineMode = ref<'diagnose' | 'optimize'>('diagnose')
const instruction = ref('')
const loading = ref(false)
const rewrittenSql = ref('')
const summaryNote = ref('')
const errorMessage = ref('')
const promptInputRef = ref<{ focus?: () => void } | null>(null)

const diffResult = computed(() =>
  computeInlineSqlDiff(props.selectedSql || '', rewrittenSql.value || '')
)

watch(
  () => props.visible,
  (open) => {
    if (open) {
      errorMessage.value = ''
      rewrittenSql.value = ''
      summaryNote.value = ''
      nextTick(() => {
        promptInputRef.value?.focus?.()
      })
    }
  }
)

const applyPresetAndRun = (preset: string) => {
  instruction.value = preset
  void runAiRewrite()
}

const runAiRewrite = async () => {
  const sourceSql = (props.selectedSql || '').trim()
  if (!sourceSql) {
    ElMessage.warning('请先在编辑器中选中或输入一条 SQL 语句')
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    if (engineMode.value === 'diagnose' && props.instanceId) {
      const res: any = await request.post('/v1/ai/agent/diagnose', {
        instanceId: props.instanceId,
        dbName: props.dbName || undefined,
        sql: sourceSql,
        question: instruction.value.trim() || '请给出等价高性能改写 SQL 并消除索引失效隐患',
        includeLlmSynthesis: true
      })
      const d = res?.data || {}
      const extracted = extractSqlFromAiResponse(d.rewrittenSql || d)
      if (extracted) {
        rewrittenSql.value = extracted
        summaryNote.value = String(d.summary || d.conclusion || '已完成只读诊断与等价 SQL 改写').slice(0, 88)
        return
      }
    }

    const optRes: any = await request.post('/v1/ai/optimize', {
      instanceId: props.instanceId || undefined,
      dbName: props.dbName || undefined,
      tables: props.tables,
      sql: instruction.value.trim()
        ? `-- 优化目标: ${instruction.value.trim()}\n${sourceSql}`
        : sourceSql
    })
    const extractedOpt = extractSqlFromAiResponse(optRes?.data ?? optRes)
    if (extractedOpt) {
      rewrittenSql.value = extractedOpt
      summaryNote.value = '已根据表结构上下文完成智能优化改写'
    } else {
      errorMessage.value = 'AI 暂未返回可直接替换的 SQL 片段，请调整指令后重试'
    }
  } catch (e: any) {
    errorMessage.value = e?.message || 'AI 改写请求失败，请检查模型配置后重试'
  } finally {
    loading.value = false
  }
}

const handleAccept = () => {
  if (!rewrittenSql.value.trim()) return
  emit('accept', {
    rewrittenSql: rewrittenSql.value,
    isSelection: Boolean(props.isSelection)
  })
  emit('update:visible', false)
}

const handleDismiss = () => {
  emit('update:visible', false)
  emit('dismiss')
}

const handleWidgetKeyDown = (e: KeyboardEvent) => {
  if (!props.visible) return
  if (e.key === 'Escape') {
    e.preventDefault()
    handleDismiss()
    return
  }
  if (e.key === 'Tab' && rewrittenSql.value.trim()) {
    const target = e.target as HTMLElement | null
    const inTextInput = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')
    if (!inTextInput) {
      e.preventDefault()
      handleAccept()
    }
  }
}

onMounted(() => {
  window.addEventListener('keydown', handleWidgetKeyDown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleWidgetKeyDown)
})
</script>

<style scoped>
.inline-ai-diff-bar {
  border: 1px solid var(--c-accent-border);
  background: var(--c-surface);
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 8px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  box-shadow: var(--shadow-sm);
}
.ai-diff-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.ai-diff-title,
.ai-diff-mode-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ai-scope-hint {
  font-size: 12px;
  color: var(--c-text-3);
}
.ai-prompt-row {
  display: flex;
  gap: 8px;
  align-items: center;
}
.ai-preset-chips {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.preset-chip {
  cursor: pointer;
}
.diff-preview-box {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  overflow: hidden;
  background: var(--c-muted-bg);
}
.diff-preview-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 10px;
  background: var(--c-subtle);
  border-bottom: 1px solid var(--c-border);
}
.diff-stats,
.diff-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.stat-removed {
  color: #dc2626;
  font-weight: 700;
  font-size: 12px;
}
.stat-added {
  color: #059669;
  font-weight: 700;
  font-size: 12px;
}
.diff-note {
  font-size: 12px;
  color: var(--c-text-3);
}
.diff-lines-scroll {
  max-height: 210px;
  overflow: auto;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  line-height: 1.55;
}
.diff-line {
  display: grid;
  grid-template-columns: 18px 34px 34px 1fr;
  padding: 1px 8px;
  white-space: pre-wrap;
  word-break: break-all;
}
.diff-line.is-removed {
  background: rgba(239, 68, 68, 0.14);
  color: #991b1b;
}
.diff-line.is-added {
  background: rgba(16, 185, 129, 0.15);
  color: #065f46;
}
.dl-gutter {
  font-weight: 700;
  user-select: none;
}
.dl-num {
  color: var(--c-text-4);
  text-align: right;
  padding-right: 6px;
  user-select: none;
}
.dl-text {
  font-family: inherit;
}
</style>
