<template>
  <el-dialog
    title="SQL 执行计划深度分析 (EXPLAIN Analysis)"
    :model-value="modelValue"
    width="920px"
    append-to-body
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-if="explainResult" class="explain-container">
      <!-- 待测 SQL 预览 -->
      <div class="explain-sql-preview">
        <div class="explain-sql-label">待分析 SQL 语句：</div>
        <code class="explain-sql-code">{{ explainResult.sql }}</code>
      </div>

      <!-- 智能诊断建议卡片 -->
      <div class="explain-diag-card">
        <div class="explain-diag-title">性能与索引命中智能诊断建议：</div>
        <div class="explain-diag-list">
          <div v-for="(tip, idx) in diagnostics" :key="idx" class="explain-diag-item">
            • {{ tip }}
          </div>
        </div>
      </div>

      <!-- 执行计划结构化表格 -->
      <el-table
        :data="explainResult.rows || []"
        size="small"
        border
        stripe
        class="explain-table"
      >
        <el-table-column
          v-for="col in explainResult.columns || []"
          :key="col"
          :prop="col"
          :label="col"
          min-width="110"
          show-overflow-tooltip
        >
          <template #default="{ row }">
            <span v-if="col.toLowerCase() === 'type'">
              <el-tag
                size="small"
                :type="getScanTypeTag(row[col])"
                effect="dark"
              >
                {{ row[col] }}
              </el-tag>
            </span>
            <span v-else-if="col.toLowerCase() === 'key'">
              <el-tag
                size="small"
                :type="row[col] && row[col] !== 'NULL' ? 'success' : 'info'"
                effect="plain"
              >
                {{ row[col] }}
              </el-tag>
            </span>
            <span v-else :class="{ 'null-val': row[col] === 'NULL' }">
              {{ row[col] }}
            </span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">关闭分析</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
withDefaults(
  defineProps<{
    modelValue: boolean
    explainResult: any | null
    diagnostics?: string[]
  }>(),
  {
    diagnostics: () => []
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const getScanTypeTag = (val: unknown): 'danger' | 'success' | 'warning' => {
  const s = String(val || '').trim()
  if (s.toUpperCase() === 'ALL') return 'danger'
  if (['eq_ref', 'const', 'ref', 'range'].includes(s.toLowerCase())) return 'success'
  return 'warning'
}
</script>

<style scoped>
.explain-sql-preview {
  margin-bottom: 12px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 10px 14px;
}

.explain-sql-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--c-text-3);
  margin-bottom: 4px;
}

.explain-sql-code {
  font-size: 13px;
  color: var(--c-text);
  word-break: break-all;
}

.explain-diag-card {
  margin-bottom: 14px;
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
  border-radius: 6px;
  padding: 12px 16px;
}

.explain-diag-title {
  font-weight: 700;
  color: var(--c-success-strong);
  font-size: 13px;
  margin-bottom: 6px;
}

.explain-diag-list {
  font-size: 12px;
  color: var(--c-success);
  line-height: 1.6;
}

.explain-diag-item {
  margin-bottom: 3px;
}

.explain-table {
  width: 100%;
  font-family: var(--fwpt-font-mono, monospace);
}

.null-val {
  color: var(--c-text-4);
  font-style: italic;
}
</style>
