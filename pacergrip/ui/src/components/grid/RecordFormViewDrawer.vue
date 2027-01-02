<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  lookupFkCandidateRows,
  type ColumnMeta,
  type FkLookupCandidateDto,
  type ForeignKeyMeta,
} from '../../api/ipc';
import { useI18n } from '../../i18n';
import {
  buildClipboardInsertOrUpsertSql,
  parseClipboardTabularRows,
} from '../../utils/omniStudioTools';

const props = defineProps<{
  visible: boolean;
  initialTab?: 'form' | 'upsert';
  profileId: string;
  dbName: string;
  tableName: string;
  dialect: string;
  columns: string[];
  columnMeta?: ColumnMeta[];
  primaryKeys: string[];
  foreignKeys?: ForeignKeyMeta[];
  rowValues: Record<string, unknown> | null;
  rowIndex: number;
  totalRows: number;
  editable: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'step-row', delta: number): void;
  (e: 'edit-cell', payload: { column: string; value: string | null; isNull: boolean }): void;
  (e: 'append-draft-rows', rows: Array<Record<string, unknown>>): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const { t } = useI18n();

const activeTab = ref<'form' | 'upsert'>('form');
const fieldFilter = ref('');
const nonNullOnly = ref(false);

// Live FK Lookup dropdown state per column
const activeFkCol = ref<string | null>(null);
const fkKeyword = ref('');
const fkLoading = ref(false);
const fkCandidates = ref<FkLookupCandidateDto[]>([]);

// Clipboard Paste-to-Insert/Upsert Wizard state
const clipboardRaw = ref('');
const sqlBuildMode = ref<'insert' | 'upsert'>('upsert');
const selectedConflictCols = ref<string[]>([]);

watch(
  () => [props.visible, props.initialTab, props.tableName] as const,
  ([vis]) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    activeFkCol.value = null;
    selectedConflictCols.value =
      props.primaryKeys.length > 0 ? [...props.primaryKeys] : props.columns.slice(0, 1);
  },
  { immediate: true },
);

const fkByColumn = computed(() => {
  const map = new Map<string, ForeignKeyMeta>();
  for (const fk of props.foreignKeys ?? []) {
    map.set(fk.columnName.toLowerCase(), fk);
  }
  return map;
});

const metaByColumn = computed(() => {
  const map = new Map<string, ColumnMeta>();
  for (const m of props.columnMeta ?? []) {
    map.set(m.name.toLowerCase(), m);
  }
  return map;
});

const filteredFormColumns = computed(() => {
  const kw = fieldFilter.value.trim().toLowerCase();
  const row = props.rowValues ?? {};
  return props.columns.filter((col) => {
    if (nonNullOnly.value) {
      const v = row[col];
      if (v === null || v === undefined || v === '') return false;
    }
    if (!kw) return true;
    const cmt = metaByColumn.value.get(col.toLowerCase())?.comment || '';
    return col.toLowerCase().includes(kw) || cmt.toLowerCase().includes(kw);
  });
});

function formatFieldValue(val: unknown): string {
  if (val === null || val === undefined) return '';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

function isFieldNull(col: string): boolean {
  const v = props.rowValues?.[col];
  return v === null || v === undefined;
}

function onFieldInput(col: string, nextVal: string) {
  if (!props.editable) return;
  emit('edit-cell', { column: col, value: nextVal, isNull: false });
}

function makeUuidV4(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

function makeNowTimestamp(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function quickFillField(col: string, kind: 'uuid' | 'now' | 'null') {
  if (!props.editable) return;
  if (kind === 'null') {
    emit('edit-cell', { column: col, value: null, isNull: true });
  } else if (kind === 'uuid') {
    emit('edit-cell', { column: col, value: makeUuidV4(), isNull: false });
  } else {
    emit('edit-cell', { column: col, value: makeNowTimestamp(), isNull: false });
  }
}

async function openFkCandidates(col: string) {
  const fk = fkByColumn.value.get(col.toLowerCase());
  if (!fk) return;
  if (activeFkCol.value === col) {
    activeFkCol.value = null;
    return;
  }
  activeFkCol.value = col;
  fkKeyword.value = '';
  await queryFkCandidates(fk, '');
}

async function queryFkCandidates(fk: ForeignKeyMeta, kw: string) {
  if (!props.profileId) return;
  fkLoading.value = true;
  try {
    const rows = await lookupFkCandidateRows({
      profileId: props.profileId,
      database: props.dbName,
      parentTable: fk.referencedTable,
      parentColumn: fk.referencedColumn,
      keyword: kw.trim() || null,
      limit: 30,
    });
    fkCandidates.value = rows;
  } catch (err) {
    fkCandidates.value = [];
    emit('notify', `外键候选检索失败：${String(err)}`, 'warn');
  } finally {
    fkLoading.value = false;
  }
}

function applyFkCandidate(col: string, item: FkLookupCandidateDto) {
  emit('edit-cell', { column: col, value: item.value, isNull: false });
  activeFkCol.value = null;
}

const parsedClip = computed(() =>
  parseClipboardTabularRows(clipboardRaw.value, props.columns),
);

const generatedClipSql = computed(() =>
  buildClipboardInsertOrUpsertSql({
    rows: parsedClip.value.rows,
    columns: parsedClip.value.columns,
    tableName: props.tableName || 'target_table',
    dialect: props.dialect || 'mysql',
    mode: sqlBuildMode.value,
    conflictColumns: selectedConflictCols.value,
  }),
);

function toggleConflictKey(col: string) {
  const idx = selectedConflictCols.value.indexOf(col);
  if (idx >= 0) {
    if (selectedConflictCols.value.length > 1) {
      selectedConflictCols.value.splice(idx, 1);
    }
  } else {
    selectedConflictCols.value.push(col);
  }
}

async function pasteFromSystemClipboard() {
  try {
    const txt = await navigator.clipboard?.readText();
    if (txt) clipboardRaw.value = txt;
  } catch {
    emit('notify', '请直接在下方文本框粘贴表格数据', 'info');
  }
}

async function copyGeneratedUpsertSql() {
  if (!generatedClipSql.value.sql) return;
  try {
    await navigator.clipboard?.writeText(generatedClipSql.value.sql);
    emit('notify', `已复制 ${generatedClipSql.value.rowCount} 行 ${generatedClipSql.value.dialectClause} SQL`);
  } catch {
    emit('notify', '复制失败', 'error');
  }
}

function appendClipboardRowsToGrid() {
  if (parsedClip.value.rows.length === 0) return;
  emit('append-draft-rows', parsedClip.value.rows);
}

const drawerState = reactive({ widthPx: 430 });
</script>

<template>
  <aside
    v-if="visible"
    class="rfv-drawer"
    :style="{ width: `${drawerState.widthPx}px` }"
    role="complementary"
    :aria-label="t('recordFormViewTitle')"
  >
    <div class="rfv-header">
      <div class="rfv-tabs">
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': activeTab === 'form' }"
          @click="activeTab = 'form'"
        >
          单记录表单编辑
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :class="{ 'btn-primary': activeTab === 'upsert' }"
          @click="activeTab = 'upsert'"
        >
          剪贴板转 INSERT/UPSERT
        </button>
      </div>
      <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">✕</button>
    </div>

    <!-- TAB 1: Vertical Single-Record Form View -->
    <div v-if="activeTab === 'form'" class="rfv-body">
      <div class="rfv-nav-bar">
        <button
          type="button"
          class="btn btn-sm"
          :disabled="rowIndex <= 0"
          @click="emit('step-row', -1)"
        >
          ◀ 上一条
        </button>
        <span class="rfv-row-indicator">
          第 {{ Math.min(totalRows, rowIndex + 1) }} / {{ totalRows }} 行
        </span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="rowIndex >= totalRows - 1"
          @click="emit('step-row', 1)"
        >
          下一条 ▶
        </button>
      </div>

      <div class="rfv-filter-bar">
        <input
          v-model="fieldFilter"
          class="field"
          style="flex: 1; height: 26px; font-size: 12px"
          placeholder="搜索字段名或业务注释..."
        />
        <label class="schema-check-row" style="font-size: 11.5px; white-space: nowrap">
          <input v-model="nonNullOnly" type="checkbox" />
          <span>仅非空</span>
        </label>
      </div>

      <div class="rfv-fields-scroll">
        <div v-for="col in filteredFormColumns" :key="col" class="rfv-field-card">
          <div class="rfv-field-head">
            <span v-if="primaryKeys.includes(col)" class="tree-kind-tag pk">PK</span>
            <strong class="rfv-col-name">{{ col }}</strong>
            <span v-if="metaByColumn.get(col.toLowerCase())?.dataType" class="rfv-col-type">
              {{ metaByColumn.get(col.toLowerCase())?.dataType }}
            </span>
            <span v-if="isFieldNull(col)" class="null-pill">&lt;NULL&gt;</span>

            <div v-if="editable" class="rfv-quick-btns">
              <button
                v-if="fkByColumn.has(col.toLowerCase())"
                type="button"
                class="cell-chip-btn"
                title="实时检索父表外键可选记录"
                @click="openFkCandidates(col)"
              >
                FK 候选 ▾
              </button>
              <button type="button" class="cell-chip-btn" title="填入随机 UUID" @click="quickFillField(col, 'uuid')">
                UUID
              </button>
              <button type="button" class="cell-chip-btn" title="填入当前时间" @click="quickFillField(col, 'now')">
                当前时间
              </button>
              <button type="button" class="cell-chip-btn" title="置为 NULL" @click="quickFillField(col, 'null')">
                NULL
              </button>
            </div>
          </div>

          <div v-if="metaByColumn.get(col.toLowerCase())?.comment" class="rfv-col-comment">
            {{ metaByColumn.get(col.toLowerCase())?.comment }}
          </div>

          <input
            :value="formatFieldValue(rowValues?.[col])"
            :readonly="!editable"
            class="field rfv-input"
            :placeholder="isFieldNull(col) ? '<NULL>' : ''"
            @change="onFieldInput(col, ($event.target as HTMLInputElement).value)"
          />

          <!-- Live FK Candidate Dropdown -->
          <div v-if="activeFkCol === col && fkByColumn.get(col.toLowerCase())" class="rfv-fk-dropdown">
            <div class="rfv-fk-search">
              <input
                v-model="fkKeyword"
                class="field"
                style="height: 24px; font-size: 11.5px; flex: 1"
                placeholder="输入父表关键字实时检索..."
                @keydown.enter.prevent="queryFkCandidates(fkByColumn.get(col.toLowerCase())!, fkKeyword)"
              />
              <button
                type="button"
                class="btn btn-sm"
                :disabled="fkLoading"
                @click="queryFkCandidates(fkByColumn.get(col.toLowerCase())!, fkKeyword)"
              >
                检索
              </button>
            </div>
            <div v-if="fkLoading" class="rfv-fk-empty">正在查询关联父表候选值...</div>
            <div v-else-if="fkCandidates.length === 0" class="rfv-fk-empty">未找到匹配父表记录</div>
            <div v-else class="rfv-fk-list">
              <button
                v-for="cand in fkCandidates"
                :key="cand.value"
                type="button"
                class="rfv-fk-item"
                @click="applyFkCandidate(col, cand)"
              >
                <strong style="font-family: var(--font-mono)">{{ cand.value }}</strong>
                <span>{{ cand.label }}</span>
                <span v-if="cand.extraPreview" style="opacity: 0.7">{{ cand.extraPreview }}</span>
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- TAB 2: Clipboard Paste-to-Insert / Dialect-Aware Upsert Wizard -->
    <div v-else class="rfv-body">
      <div class="rfv-upsert-toolbar">
        <button type="button" class="btn btn-sm" @click="pasteFromSystemClipboard">读取系统剪贴板</button>
        <select v-model="sqlBuildMode" class="field" style="width: 175px">
          <option value="insert">多行批量 INSERT</option>
          <option value="upsert">方言幂等 UPSERT ({{ dialect || 'mysql' }})</option>
        </select>
      </div>

      <textarea
        v-model="clipboardRaw"
        class="field rfv-clip-textarea"
        rows="6"
        placeholder="粘贴 Excel / TSV / CSV 或 JSON 数组（首行可带列名自动对齐）..."
      />

      <div v-if="sqlBuildMode === 'upsert' && parsedClip.columns.length > 0" class="rfv-key-selector">
        <span style="font-size: 11px; color: var(--text-secondary)">冲突唯一键列：</span>
        <button
          v-for="col in parsedClip.columns"
          :key="`ck-${col}`"
          type="button"
          class="cell-chip-btn"
          :class="{ active: selectedConflictCols.includes(col) }"
          @click="toggleConflictKey(col)"
        >
          {{ col }}
        </button>
      </div>

      <div class="rfv-sql-box">
        <div class="rfv-sql-head">
          <span>
            {{ generatedClipSql.dialectClause }} · {{ generatedClipSql.rowCount }} 行
          </span>
        </div>
        <pre class="rfv-sql-pre">{{ generatedClipSql.sql || '-- 粘贴表格数据后自动生成 INSERT / UPSERT SQL' }}</pre>
      </div>

      <div class="rfv-upsert-actions">
        <button
          type="button"
          class="btn btn-sm"
          :disabled="!generatedClipSql.sql"
          @click="copyGeneratedUpsertSql"
        >
          复制 SQL
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="!generatedClipSql.sql"
          @click="emit('send-sql-to-editor', generatedClipSql.sql)"
        >
          推送至编辑器
        </button>
        <button
          v-if="editable"
          type="button"
          class="btn btn-sm btn-primary"
          :disabled="parsedClip.rows.length === 0"
          @click="appendClipboardRowsToGrid"
        >
          追加至网格暂存 ({{ parsedClip.rows.length }})
        </button>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.rfv-drawer {
  display: flex;
  flex-direction: column;
  border-left: 1px solid var(--border);
  background: var(--bg-island, var(--bg-surface));
  flex-shrink: 0;
  min-height: 0;
  max-width: 92vw;
}
.rfv-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 8px;
  border-bottom: 1px solid var(--border);
}
.rfv-tabs {
  display: flex;
  gap: 4px;
}
.rfv-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.rfv-nav-bar,
.rfv-filter-bar,
.rfv-upsert-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
}
.rfv-row-indicator {
  flex: 1;
  text-align: center;
  font-size: 11.5px;
  color: var(--text-secondary);
}
.rfv-fields-scroll {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rfv-field-card {
  padding: 6px 8px;
  border: 1px solid var(--border-subtle, var(--border));
  border-radius: 6px;
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rfv-field-head {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.rfv-col-name {
  font-family: var(--font-mono);
  font-size: 12px;
}
.rfv-col-type {
  font-size: 10.5px;
  color: var(--text-muted);
  font-family: var(--font-mono);
}
.rfv-quick-btns {
  margin-left: auto;
  display: inline-flex;
  gap: 3px;
}
.rfv-col-comment {
  font-size: 11px;
  color: var(--text-secondary);
}
.rfv-input {
  font-family: var(--font-mono);
  font-size: 12px;
  height: 26px;
  padding: 2px 6px;
}
.rfv-fk-dropdown {
  margin-top: 4px;
  padding: 6px;
  border: 1px solid var(--accent);
  border-radius: 5px;
  background: var(--bg-surface);
}
.rfv-fk-search {
  display: flex;
  gap: 4px;
  margin-bottom: 5px;
}
.rfv-fk-list {
  max-height: 130px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rfv-fk-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 6px;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--text-primary);
  font-size: 11.5px;
  text-align: left;
  cursor: pointer;
}
.rfv-fk-item:hover {
  background: var(--accent-soft, rgba(56, 113, 225, 0.14));
}
.rfv-fk-empty {
  font-size: 11px;
  color: var(--text-secondary);
  padding: 4px;
}
.rfv-clip-textarea {
  font-family: var(--font-mono);
  font-size: 11.5px;
  resize: vertical;
}
.rfv-key-selector {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.cell-chip-btn.active {
  background: var(--accent);
  color: #fff;
  border-color: var(--accent);
}
.rfv-sql-box {
  flex: 1;
  min-height: 110px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.rfv-sql-head {
  padding: 4px 8px;
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border);
  background: var(--bg-surface);
}
.rfv-sql-pre {
  margin: 0;
  padding: 8px;
  flex: 1;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
}
.rfv-upsert-actions {
  display: flex;
  gap: 6px;
  justify-content: flex-end;
  flex-wrap: wrap;
}
</style>
