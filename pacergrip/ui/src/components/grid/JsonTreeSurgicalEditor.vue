<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  buildSurgicalJsonPathUpdate,
  type SurgicalJsonPathUpdateResultDto,
} from '../../api/ipc';
import {
  buildSurgicalJsonUpdateFallback,
  flattenJsonToTreeNodes,
  mutateJsonAtPath,
  type JsonTreeNode,
} from '../../utils/zenithStudioTools';

const props = defineProps<{
  value: unknown;
  columnName: string;
  tableName?: string | null;
  database?: string | null;
  dialect?: string;
  row?: Record<string, unknown> | null;
  primaryKeys?: string[];
  editable?: boolean;
}>();

const emit = defineEmits<{
  (e: 'apply-json-value', nextJsonString: string): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (e: 'notify', message: string): void;
}>();

const parsedRoot = ref<unknown>(null);
const parseError = ref('');
const searchQuery = ref('');
const expandedPaths = ref<Set<string>>(new Set(['$']));
const selectedPath = ref('$');

const editModeOp = ref<'set' | 'remove'>('set');
const draftJsonText = ref('');
const optimisticLock = ref(true);
const generatingSql = ref(false);
const patchResult = ref<SurgicalJsonPathUpdateResultDto | null>(null);
const patchError = ref('');

function syncFromProp() {
  parseError.value = '';
  patchResult.value = null;
  patchError.value = '';
  const raw = props.value;
  if (raw === null || raw === undefined) {
    parsedRoot.value = {};
    return;
  }
  if (typeof raw === 'object') {
    parsedRoot.value = JSON.parse(JSON.stringify(raw));
    expandedPaths.value = new Set(['$']);
    selectedPath.value = '$';
    return;
  }
  try {
    parsedRoot.value = JSON.parse(String(raw));
    expandedPaths.value = new Set(['$']);
    selectedPath.value = '$';
  } catch (err) {
    parsedRoot.value = null;
    parseError.value = `非有效 JSON 结构：${err instanceof Error ? err.message : String(err)}`;
  }
}

watch(() => props.value, syncFromProp, { immediate: true });

const treeNodes = computed<JsonTreeNode[]>(() => {
  if (parsedRoot.value === null && parseError.value) return [];
  return flattenJsonToTreeNodes(parsedRoot.value, {
    expandedPaths: expandedPaths.value,
    search: searchQuery.value,
  });
});

const selectedNode = computed<JsonTreeNode | null>(
  () => treeNodes.value.find((n) => n.jsonPath === selectedPath.value) ?? treeNodes.value[0] ?? null,
);

watch(selectedNode, (node) => {
  if (!node) return;
  draftJsonText.value = JSON.stringify(node.value, null, node.isExpandable ? 2 : 0);
  editModeOp.value = 'set';
});

function toggleExpand(path: string) {
  const next = new Set(expandedPaths.value);
  if (next.has(path)) next.delete(path);
  else next.add(path);
  expandedPaths.value = next;
}

function expandAllNodes() {
  const all = flattenJsonToTreeNodes(parsedRoot.value, { expandedPaths: null });
  const next = new Set<string>();
  for (const n of all) {
    if (n.isExpandable) next.add(n.jsonPath);
  }
  expandedPaths.value = next;
}

function collapseAllNodes() {
  expandedPaths.value = new Set(['$']);
}

function selectNode(node: JsonTreeNode) {
  selectedPath.value = node.jsonPath;
  patchResult.value = null;
  patchError.value = '';
}

function resolvePkPairs(): { pkColumns: string[]; pkValues: (string | number | boolean | null)[] } {
  const pks = props.primaryKeys ?? [];
  const row = props.row ?? {};
  const pkColumns: string[] = [];
  const pkValues: (string | number | boolean | null)[] = [];
  for (const pk of pks) {
    pkColumns.push(pk);
    const v = row[pk];
    if (v === null || v === undefined || typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean') {
      pkValues.push(v ?? null);
    } else {
      pkValues.push(JSON.stringify(v));
    }
  }
  return { pkColumns, pkValues };
}

function parseDraftJsonValue(): { ok: boolean; value: unknown; jsonText: string } {
  const raw = draftJsonText.value.trim();
  if (!raw) return { ok: true, value: '', jsonText: '""' };
  try {
    const val = JSON.parse(raw);
    return { ok: true, value: val, jsonText: JSON.stringify(val) };
  } catch {
    // Treat plain unquoted text as JSON string literal
    return { ok: true, value: draftJsonText.value, jsonText: JSON.stringify(draftJsonText.value) };
  }
}

async function generateSurgicalPatch() {
  const node = selectedNode.value;
  if (!node) return;
  generatingSql.value = true;
  patchError.value = '';
  try {
    const parsedNew = editModeOp.value === 'set' ? parseDraftJsonValue() : null;
    const { pkColumns, pkValues } = resolvePkPairs();
    const request = {
      dialect: props.dialect || 'mysql',
      database: props.database ?? null,
      tableName: props.tableName || 'target_table',
      jsonColumn: props.columnName,
      jsonPath: node.jsonPath,
      operation: editModeOp.value,
      newValueJson: parsedNew ? parsedNew.jsonText : null,
      expectedOldValueJson: optimisticLock.value ? JSON.stringify(node.value) : null,
      pkColumns,
      pkValues,
    };
    const res = await buildSurgicalJsonPathUpdate(request);
    if (res && res.sql && res.sql.trim()) {
      patchResult.value = res;
    } else {
      patchResult.value = buildSurgicalJsonUpdateFallback(request);
    }
  } catch {
    const parsedNew = editModeOp.value === 'set' ? parseDraftJsonValue() : null;
    const { pkColumns, pkValues } = resolvePkPairs();
    patchResult.value = buildSurgicalJsonUpdateFallback({
      dialect: props.dialect || 'mysql',
      database: props.database ?? null,
      tableName: props.tableName || 'target_table',
      jsonColumn: props.columnName,
      jsonPath: node.jsonPath,
      operation: editModeOp.value,
      newValueJson: parsedNew ? parsedNew.jsonText : null,
      expectedOldValueJson: optimisticLock.value ? JSON.stringify(node.value) : null,
      pkColumns,
      pkValues,
    });
  } finally {
    generatingSql.value = false;
  }
}

function applyMutationToLocalCell() {
  const node = selectedNode.value;
  if (!node) return;
  const parsedNew = editModeOp.value === 'set' ? parseDraftJsonValue() : null;
  const updated = mutateJsonAtPath(
    parsedRoot.value,
    node.jsonPath,
    editModeOp.value,
    parsedNew?.value,
  );
  parsedRoot.value = updated;
  emit('apply-json-value', JSON.stringify(updated));
  emit('notify', `已在本地暂存 JSON 路径 ${node.jsonPath} 的修改`);
}

async function copyPatchSql() {
  if (!patchResult.value?.sql) return;
  try {
    await navigator.clipboard.writeText(patchResult.value.sql);
    emit('notify', '已复制局部 JSON 更新 SQL');
  } catch {
    emit('notify', '复制失败');
  }
}
</script>

<template>
  <div class="jte-root">
    <div class="jte-head">
      <div class="jte-head-left">
        <strong>JSON 树形浏览与精准路径修补</strong>
        <span class="pill pill-neutral">{{ (dialect || 'mysql').toUpperCase() }}</span>
      </div>
      <div class="jte-head-actions">
        <input
          v-model="searchQuery"
          class="field jte-search"
          placeholder="检索键名 / 路径 / 值..."
        />
        <button type="button" class="btn btn-sm" @click="expandAllNodes">全部展开</button>
        <button type="button" class="btn btn-sm" @click="collapseAllNodes">折叠</button>
      </div>
    </div>

    <div v-if="parseError" class="jte-error">{{ parseError }}</div>

    <template v-else>
      <div class="jte-tree-list" role="tree" aria-label="JSON 节点树">
        <div
          v-for="node in treeNodes"
          :key="node.id"
          class="jte-node-row"
          :class="{ active: selectedNode?.jsonPath === node.jsonPath }"
          :style="{ paddingLeft: `${8 + node.depth * 14}px` }"
          @click="selectNode(node)"
        >
          <button
            v-if="node.isExpandable"
            type="button"
            class="jte-chevron"
            :aria-label="expandedPaths.has(node.jsonPath) ? '折叠节点' : '展开节点'"
            @click.stop="toggleExpand(node.jsonPath)"
          >
            {{ expandedPaths.has(node.jsonPath) ? '▾' : '›' }}
          </button>
          <span v-else class="jte-chevron-spacer" />
          <span class="jte-key">{{ node.key }}</span>
          <span class="jte-type-tag" :class="`t-${node.valueType}`">{{ node.valueType }}</span>
          <span class="jte-preview" :title="node.preview">{{ node.preview }}</span>
        </div>
      </div>

      <!-- Surgical Node Patch Composer -->
      <div v-if="selectedNode" class="jte-patch-box">
        <div class="jte-patch-path-row">
          <span class="jte-path-label">路径:</span>
          <code class="jte-path-code">{{ selectedNode.jsonPath }}</code>
          <span class="jte-pg-path" :title="`PostgreSQL jsonb_set 路径: ${selectedNode.pgPath}`">
            PG: {{ selectedNode.pgPath }}
          </span>
        </div>

        <div class="jte-op-row">
          <label class="jte-radio">
            <input v-model="editModeOp" type="radio" value="set" />
            <span>局部更新 (JSON_SET / jsonb_set)</span>
          </label>
          <label class="jte-radio">
            <input
              v-model="editModeOp"
              type="radio"
              value="remove"
              :disabled="selectedNode.jsonPath === '$'"
            />
            <span>移除节点 (JSON_REMOVE / #-)</span>
          </label>
          <label class="jte-check">
            <input v-model="optimisticLock" type="checkbox" />
            <span>附加原值乐观锁 WHERE</span>
          </label>
        </div>

        <textarea
          v-if="editModeOp === 'set'"
          v-model="draftJsonText"
          class="field jte-val-editor"
          rows="3"
          placeholder='输入新 JSON 值（如 "vip"、128、true 或 {"tier":2}）'
        />

        <div class="jte-btn-row">
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="generatingSql"
            @click="generateSurgicalPatch"
          >
            {{ generatingSql ? '生成中...' : '一键生成精准 JSON Patch SQL' }}
          </button>
          <button
            v-if="editable"
            type="button"
            class="btn btn-sm"
            @click="applyMutationToLocalCell"
          >
            暂存至当前单元格
          </button>
        </div>

        <div v-if="patchError" class="jte-error">{{ patchError }}</div>

        <div v-if="patchResult" class="jte-sql-result">
          <div class="jte-sql-head">
            <span>
              {{ patchResult.summary }}
              <span v-if="patchResult.optimisticWhereApplied" class="pill pill-dev">已加乐观锁</span>
            </span>
            <div class="jte-head-actions">
              <button type="button" class="btn btn-sm" @click="copyPatchSql">复制 SQL</button>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                @click="emit('send-sql-to-editor', patchResult.sql)"
              >
                发送至编辑器
              </button>
            </div>
          </div>
          <div v-for="(w, idx) in patchResult.warnings" :key="idx" class="jte-warn">{{ w }}</div>
          <pre class="jte-sql-code">{{ patchResult.sql }}</pre>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.jte-root {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 100%;
  min-height: 0;
}

.jte-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px;
}

.jte-head-left,
.jte-head-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.jte-search {
  width: 165px;
  padding: 2px 7px;
  font-size: 11.5px;
}

.jte-error {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 11.5px;
}

.jte-tree-list {
  max-height: 230px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  padding: 4px 0;
}

.jte-node-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 8px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  cursor: pointer;
}

.jte-node-row:hover {
  background: var(--bg-hover);
}

.jte-node-row.active {
  background: var(--accent-soft);
}

.jte-chevron {
  width: 16px;
  height: 16px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  padding: 0;
}

.jte-chevron-spacer {
  width: 16px;
  display: inline-block;
}

.jte-key {
  font-weight: 600;
  color: var(--accent);
}

.jte-type-tag {
  font-size: 9.5px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.jte-type-tag.t-number {
  color: var(--dev);
}

.jte-type-tag.t-boolean {
  color: var(--test);
}

.jte-type-tag.t-null {
  color: var(--prod);
}

.jte-preview {
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1;
}

.jte-patch-box {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-chrome);
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.jte-patch-path-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
}

.jte-path-label {
  color: var(--text-secondary);
}

.jte-path-code {
  font-family: var(--font-mono);
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-editor);
  color: var(--accent);
}

.jte-pg-path {
  margin-left: auto;
  font-family: var(--font-mono);
  font-size: 10.5px;
  color: var(--text-muted);
}

.jte-op-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 11.5px;
}

.jte-radio,
.jte-check {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
}

.jte-val-editor {
  font-family: var(--font-mono);
  font-size: 11.5px;
  resize: vertical;
}

.jte-btn-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.jte-sql-result {
  border-top: 1px solid var(--border-subtle);
  padding-top: 7px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.jte-sql-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 11.5px;
  flex-wrap: wrap;
}

.jte-warn {
  font-size: 11px;
  color: var(--test);
  background: var(--test-bg);
  padding: 4px 8px;
  border-radius: 4px;
}

.jte-sql-code {
  margin: 0;
  padding: 8px;
  border-radius: 6px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
