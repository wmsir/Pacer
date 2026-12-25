<template>
  <div class="schema-card">
    <div class="schema-header">
      <span>
        当前数据表：<b class="schema-table-name">{{ tableName || '未选择' }}</b>
      </span>
      <el-button
        size="small"
        link
        :icon="Refresh"
        :disabled="!tableName"
        @click="emit('refresh')"
      >
        刷新字段元数据
      </el-button>
    </div>

    <el-table
      :data="columns"
      size="small"
      border
      stripe
      height="380px"
      v-loading="loading"
    >
      <el-table-column type="index" label="#" width="45" align="center" />
      <el-table-column prop="columnName" label="字段名称" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="col-name-mono">{{ row.columnName }}</span>
          <el-tag v-if="row.columnKey === 'PRI'" size="small" type="danger" style="margin-left: 6px;">
            主键
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="columnType" label="字段类型" min-width="140">
        <template #default="{ row }">
          <span class="col-type-mono">{{ row.columnType }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="isNullable" label="允许为空" width="90" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.isNullable === 'YES' ? 'success' : 'danger'">
            {{ row.isNullable === 'YES' ? 'YES' : 'NO' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="columnDefault" label="默认值" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">
          <span class="col-default-mono">
            {{ row.columnDefault !== null && row.columnDefault !== undefined ? row.columnDefault : 'NULL' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="columnComment" label="字段注释" min-width="180" show-overflow-tooltip />
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { Refresh } from '@element-plus/icons-vue'

withDefaults(
  defineProps<{
    tableName: string
    columns?: any[]
    loading?: boolean
  }>(),
  {
    columns: () => [],
    loading: false
  }
)

const emit = defineEmits<{
  (e: 'refresh'): void
}>()
</script>

<style scoped>
.schema-card {
  padding: 10px;
}

.schema-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 4px 12px 4px;
  font-size: 13px;
  color: var(--c-text-2);
}

.schema-table-name {
  color: var(--c-accent);
  font-family: var(--fwpt-font-mono, monospace);
}

.col-name-mono {
  font-family: var(--fwpt-font-mono, monospace);
  font-weight: 600;
}

.col-type-mono {
  font-family: var(--fwpt-font-mono, monospace);
  font-size: 12px;
  color: var(--c-text-2);
}

.col-default-mono {
  color: var(--c-text-3);
  font-family: var(--fwpt-font-mono, monospace);
}
</style>
