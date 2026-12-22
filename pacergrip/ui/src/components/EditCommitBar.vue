<script setup lang="ts">
import { computed, ref } from 'vue';
import type { CommitConflict } from '../api/ipc';

const props = defineProps<{
  dirtyRowCount: number;
  dirtyCellCount: number;
  sqlPreviewLines: string[];
  conflicts: CommitConflict[];
  committing: boolean;
  canEdit: boolean;
  tableName?: string | null;
  env?: string;
}>();

const emit = defineEmits<{
  (e: 'commit'): void;
  (e: 'revert-all'): void;
  (e: 'copy-sql'): void;
}>();

const showDiff = ref(false);

const visible = computed(() => props.dirtyCellCount > 0 || props.conflicts.length > 0);
const isProd = computed(() => (props.env || '').toUpperCase() === 'PROD');
</script>

<template>
  <div v-if="visible" class="edit-commit-bar" :class="{ conflict: conflicts.length > 0, prod: isProd }">
    <div class="ecb-summary-row">
      <div class="ecb-left">
        <span class="ecb-badge" :class="conflicts.length > 0 ? 'danger' : 'accent'">
          {{ conflicts.length > 0 ? `并发冲突 ${conflicts.length}` : `暂存修改 ${dirtyCellCount}` }}
        </span>
        <span class="ecb-desc">
          <template v-if="conflicts.length > 0">
            {{ conflicts[0].reason }}（事务已自动回滚）
          </template>
          <template v-else>
            表 <strong>{{ tableName || '当前结果' }}</strong> 共 {{ dirtyRowCount }} 行 / {{ dirtyCellCount }} 格待乐观锁事务提交
          </template>
        </span>
      </div>
      <div class="ecb-actions">
        <button type="button" class="ecb-btn" @click="showDiff = !showDiff">
          {{ showDiff ? '收起 SQL Diff' : '预览 SQL Diff' }}
        </button>
        <button type="button" class="ecb-btn" :disabled="sqlPreviewLines.length === 0" @click="emit('copy-sql')">
          复制 SQL
        </button>
        <button type="button" class="ecb-btn" :disabled="committing" @click="emit('revert-all')">
          全部撤销
        </button>
        <button
          type="button"
          class="ecb-btn primary"
          :disabled="committing || !canEdit || dirtyCellCount === 0"
          @click="emit('commit')"
        >
          {{ committing ? '事务提交中...' : '乐观锁事务 Commit' }}
        </button>
      </div>
    </div>

    <div v-if="showDiff" class="ecb-diff-drawer">
      <div class="ecb-diff-head">
        <span>待执行乐观锁 SQL 预览（单事务原子提交，任一行影响行数 ≠ 1 自动回滚）</span>
        <span>{{ sqlPreviewLines.length }} 条</span>
      </div>
      <pre class="ecb-diff-code">{{ sqlPreviewLines.join('\n') }}</pre>
    </div>
  </div>
</template>

<style scoped>
.edit-commit-bar {
  display: flex;
  flex-direction: column;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
  padding: 8px 12px;
  gap: 8px;
}

.edit-commit-bar.conflict {
  background: var(--prod-bg);
  border-top-color: var(--prod);
}

.edit-commit-bar.prod:not(.conflict) {
  border-top: 2px solid var(--prod);
}

.ecb-summary-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.ecb-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.ecb-badge {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 8px;
  border-radius: 999px;
  white-space: nowrap;
}

.ecb-badge.accent {
  background: var(--accent-soft);
  color: var(--accent);
}

.ecb-badge.danger {
  background: var(--stop-red);
  color: #ffffff;
}

.ecb-desc {
  font-size: 12px;
  color: var(--text-primary);
}

.ecb-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ecb-btn {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 12px;
  padding: 5px 10px;
  cursor: pointer;
}

.ecb-btn:hover:not(:disabled) {
  background: var(--bg-hover);
}

.ecb-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 600;
}

.ecb-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.ecb-diff-drawer {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-editor);
  overflow: hidden;
}

.ecb-diff-head {
  display: flex;
  justify-content: space-between;
  padding: 6px 10px;
  font-size: 11px;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-control);
}

.ecb-diff-code {
  margin: 0;
  padding: 8px 10px;
  max-height: 150px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
