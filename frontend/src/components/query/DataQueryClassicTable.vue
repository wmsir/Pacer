<template>
  <div>
    <el-table
      :key="tableKey"
      :data="pagedRows"
      :default-sort="defaultSort"
      size="small"
      border
      stripe
      highlight-current-row
      height="360px"
      class="result-data-table"
      style="width: 100%; font-family: monospace;"
      @sort-change="handleSortChange"
    >
      <el-table-column type="index" :index="getRowIndex" label="#" width="56" align="center" fixed />
      <el-table-column
        v-for="col in columns"
        :key="col"
        :prop="col"
        :label="col"
        sortable="custom"
        min-width="155"
        show-overflow-tooltip
      >
        <template #header>
          <el-tooltip
            :disabled="!getColumnMeta(col)"
            :content="getColumnTooltip(col)"
            placement="top"
            :show-after="200"
          >
            <div class="grid-col-header">
              <div class="grid-col-header-top">
                <span class="grid-col-name">{{ col }}</span>
                <el-tag
                  v-if="getMaskRuleForCol(col)"
                  size="small"
                  type="warning"
                  effect="light"
                  class="grid-mask-badge"
                >
                  {{ getMaskRuleForCol(col) }}
                </el-tag>
              </div>
              <span v-if="getColumnMeta(col)?.columnComment" class="grid-col-comment">
                {{ getColumnMeta(col)?.columnComment }}
              </span>
            </div>
          </el-tooltip>
        </template>
        <template #default="{ row }">
          <div
            class="grid-cell-wrap"
            :class="{ 'is-copyable': exportAllowed }"
            :title="exportAllowed ? `${row[col] ?? ''}（双击复制单元格）` : String(row[col] ?? '')"
            @dblclick="emit('copy-cell', row[col])"
          >
            <span
              class="grid-cell-value"
              :class="{ 'null-val': row[col] === 'NULL' || row[col] === null, 'masked-val': !!getMaskRuleForCol(col) }"
            >
              {{ row[col] === null ? 'NULL' : row[col] }}
            </span>
            <div class="grid-cell-suffix">
              <el-tooltip
                v-if="getMaskRuleForCol(col) && row[col] !== 'NULL' && row[col] !== null"
                :content="`该字段已生效【${getMaskRuleForCol(col)}】动态脱敏保护`"
                placement="top"
              >
                <el-tag size="small" type="danger" effect="plain" class="mask-mini-tag">
                  脱敏
                </el-tag>
              </el-tooltip>
              <el-tooltip v-if="exportAllowed" content="复制单元格内容" placement="top" :show-after="300">
                <el-icon class="cell-copy-btn" @click.stop="emit('copy-cell', row[col])">
                  <DocumentCopy />
                </el-icon>
              </el-tooltip>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="136" align="center" fixed="right">
        <template #default="{ row, $index }">
          <el-button size="small" link type="primary" @click="emit('inspect-row-form', getAbsoluteIndex($index))">
            表单
          </el-button>
          <el-tooltip :disabled="exportAllowed" content="当前实例未开放数据导出/复制权限" placement="left">
            <span>
              <el-button
                size="small"
                link
                type="primary"
                :disabled="!exportAllowed"
                @click="emit('copy-row-json', row)"
              >
                复制 JSON
              </el-button>
            </span>
          </el-tooltip>
        </template>
      </el-table-column>
    </el-table>

    <div class="pagination-bar">
      <el-pagination
        :current-page="currentPage"
        :page-size="pageSize"
        :page-sizes="[20, 50, 100, 200]"
        :total="totalCount"
        layout="total, sizes, prev, pager, next, jumper"
        background
        small
        @update:current-page="(p: number) => emit('update:currentPage', p)"
        @update:page-size="(s: number) => emit('update:pageSize', s)"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
import { DocumentCopy } from '@element-plus/icons-vue'
import type { WebColumnMeta } from '../../utils/monacoSqlCompletion'

const props = defineProps<{
  tableKey: string
  columns: string[]
  pagedRows: any[]
  totalCount: number
  currentPage: number
  pageSize: number
  defaultSort?: { prop: string; order: 'ascending' | 'descending' }
  exportAllowed: boolean
  getColumnMeta: (col: string) => WebColumnMeta | undefined
  getColumnTooltip: (col: string) => string
  getMaskRuleForCol: (col: string) => string
}>()

const emit = defineEmits<{
  (e: 'sort-change', payload: { prop?: string; order?: 'ascending' | 'descending' | null }): void
  (e: 'copy-cell', val: any): void
  (e: 'copy-row-json', row: any): void
  (e: 'inspect-row-form', rowIdx: number): void
  (e: 'update:currentPage', page: number): void
  (e: 'update:pageSize', size: number): void
}>()

const getAbsoluteIndex = (idx: number) => (props.currentPage - 1) * props.pageSize + idx
const getRowIndex = (idx: number) => getAbsoluteIndex(idx) + 1

const handleSortChange = (payload: any) => {
  emit('sort-change', payload)
}
</script>

<style scoped>
.result-data-table :deep(th.el-table__cell.is-sortable .cell) {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.grid-col-header {
  display: inline-flex;
  flex-direction: column;
  align-items: flex-start;
  line-height: 1.25;
  min-width: 0;
  max-width: calc(100% - 22px);
}

.grid-col-header-top {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.grid-col-name {
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.grid-mask-badge {
  font-size: 10px;
  padding: 0 4px;
  height: 18px;
  line-height: 16px;
  border-radius: 3px;
  flex-shrink: 0;
}

.grid-col-comment {
  font-size: 10.5px;
  font-weight: 400;
  color: var(--c-text-3);
  max-width: 140px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
}

.grid-cell-wrap {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  width: 100%;
  min-width: 0;
}

.grid-cell-wrap.is-copyable {
  cursor: copy;
}

.grid-cell-value {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.grid-cell-suffix {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.mask-mini-tag {
  font-size: 10px;
  height: 16px;
  line-height: 14px;
  padding: 0 3px;
}

.cell-copy-btn {
  font-size: 13px;
  color: var(--c-text-3);
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.15s ease, color 0.15s ease;
}

.grid-cell-wrap:hover .cell-copy-btn {
  opacity: 1;
}

.cell-copy-btn:hover {
  color: var(--c-accent);
}

.null-val {
  color: var(--c-text-4);
  font-style: italic;
}

.pagination-bar {
  display: flex;
  justify-content: flex-end;
  margin-top: 10px;
}
</style>
