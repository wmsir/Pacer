<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  findInDatabase,
  isNativeRuntime,
  listDatabases,
  listTables,
  type ConnectionProfile,
  type DatabaseMeta,
  type FindInDatabaseMatchDto,
  type FindInDatabaseResultDto,
  type TableMeta,
} from '../api/ipc';
import { getEngineDisplayName, isRedisEngineKey, isViewTableType } from '../utils/sqlTools';
import { buildFindInDatabaseLocateSql } from '../utils/erdForwardDdl';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (
    e: 'locate-row',
    payload: {
      profileId: string;
      dbName: string;
      tableName: string;
      sql: string;
      whereClause: string;
    },
  ): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (e: 'notify', message: string): void;
}>();

function engineKeyOf(prof: ConnectionProfile | null | undefined): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOf(c))),
);

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const localTables = reactive<Record<string, TableMeta[]>>({});

const selectedProfileId = ref('');
const selectedDbName = ref('');
const keyword = ref('');
const matchMode = ref<'contains' | 'exact' | 'starts_with'>('contains');
const maxMatchesPerTable = ref(20);
const maxTotalMatches = ref(200);
const tableFilterText = ref('');
const selectedTables = reactive<Record<string, boolean>>({});
const showTablePicker = ref(true);

const searching = ref(false);
const errorMsg = ref('');
const previewNotice = ref('');
const result = ref<FindInDatabaseResultDto | null>(null);
const activeMatchIdx = ref(-1);

const activeProfile = computed(
  () => sqlConnections.value.find((c) => c.id === selectedProfileId.value) ?? null,
);
const activeEngineKey = computed(() => engineKeyOf(activeProfile.value));

const dbsForProfile = computed(() => {
  if (!selectedProfileId.value) return [];
  return props.databasesByProfile[selectedProfileId.value] ?? localDbs[selectedProfileId.value] ?? [];
});

const allTablesForDb = computed<TableMeta[]>(() => {
  if (!selectedProfileId.value || !selectedDbName.value) return [];
  const k = `${selectedProfileId.value}:${selectedDbName.value}`;
  const list = props.tablesByKey[k] ?? localTables[k] ?? [];
  return list.filter((t) => !isViewTableType(t.tableType));
});

const filteredTableList = computed(() => {
  const q = tableFilterText.value.trim().toLowerCase();
  if (!q) return allTablesForDb.value;
  return allTablesForDb.value.filter(
    (t) =>
      t.name.toLowerCase().includes(q) ||
      Boolean(t.comment && t.comment.toLowerCase().includes(q)),
  );
});

const checkedTableNames = computed(() =>
  allTablesForDb.value.filter((t) => selectedTables[t.name]).map((t) => t.name),
);

async function loadDbsForSelectedProfile() {
  errorMsg.value = '';
  if (!selectedProfileId.value) return;
  let dbs = props.databasesByProfile[selectedProfileId.value] ?? localDbs[selectedProfileId.value];
  if (!dbs?.length && isNativeRuntime()) {
    try {
      dbs = await listDatabases(selectedProfileId.value);
      localDbs[selectedProfileId.value] = dbs;
    } catch (err) {
      errorMsg.value = `加载数据库失败：${String(err)}`;
      dbs = [];
    }
  }
  const list = dbs ?? [];
  if (!list.some((d) => d.name === selectedDbName.value)) {
    selectedDbName.value = list.find((d) => !d.isSystem)?.name ?? list[0]?.name ?? '';
  }
  await loadTablesForSelectedDb();
}

async function loadTablesForSelectedDb() {
  errorMsg.value = '';
  result.value = null;
  activeMatchIdx.value = -1;
  if (!selectedProfileId.value || !selectedDbName.value) return;
  const k = `${selectedProfileId.value}:${selectedDbName.value}`;
  let tbls = props.tablesByKey[k] ?? localTables[k];
  if (!tbls?.length && isNativeRuntime()) {
    try {
      tbls = await listTables(selectedProfileId.value, selectedDbName.value);
      localTables[k] = tbls;
    } catch (err) {
      errorMsg.value = `加载数据表失败：${String(err)}`;
      tbls = [];
    }
  }
  for (const key of Object.keys(selectedTables)) delete selectedTables[key];
  for (const t of (tbls ?? []).filter((x) => !isViewTableType(x.tableType))) {
    selectedTables[t.name] = true;
  }
}

function selectAllVisibleTables() {
  for (const t of filteredTableList.value) {
    selectedTables[t.name] = true;
  }
}

function invertVisibleTables() {
  for (const t of filteredTableList.value) {
    selectedTables[t.name] = !selectedTables[t.name];
  }
}

function clearVisibleTables() {
  for (const t of filteredTableList.value) {
    selectedTables[t.name] = false;
  }
}

async function executeFind() {
  const kw = keyword.value.trim();
  errorMsg.value = '';
  previewNotice.value = '';
  if (!kw) {
    errorMsg.value = '请输入要检索的业务值（如订单号、保单号、手机号或任意文本）。';
    return;
  }
  if (!selectedProfileId.value || !selectedDbName.value) {
    errorMsg.value = '请先选择目标数据源和数据库。';
    return;
  }

  const chosenTables = checkedTableNames.value;
  if (allTablesForDb.value.length > 0 && chosenTables.length === 0) {
    errorMsg.value = '请至少勾选一张需要扫描的数据表。';
    return;
  }

  searching.value = true;
  try {
    if (isNativeRuntime()) {
      const res = await findInDatabase({
        profileId: selectedProfileId.value,
        dbName: selectedDbName.value,
        keyword: kw,
        matchMode: matchMode.value,
        tables: chosenTables.length > 0 ? chosenTables : undefined,
        maxMatchesPerTable: maxMatchesPerTable.value,
        maxTotalMatches: maxTotalMatches.value,
      });
      result.value = res;
      activeMatchIdx.value = res.matches.length > 0 ? 0 : -1;
    } else {
      previewNotice.value =
        '当前运行在纯浏览器预览模式，已返回示例命中结果用于界面预览（请运行桌面客户端执行真实全库内容扫描）。';
      result.value = {
        scannedTables: Math.max(1, chosenTables.length || 3),
        scannedColumns: Math.max(4, (chosenTables.length || 3) * 6),
        durationMs: 18,
        truncated: false,
        matches: [
          {
            tableName: chosenTables[0] || 'biz_orders',
            columnName: 'order_no',
            matchedValue: kw,
            primaryKeyWhere: '`id` = 10086',
            rowPreview: {
              id: 10086,
              order_no: kw,
              customer_name: '张示例',
              status: 'PAID',
              updated_at: '2026-04-01 10:30:00',
            },
          },
        ],
      };
      activeMatchIdx.value = 0;
    }
  } catch (err) {
    errorMsg.value = `全库检索失败：${String(err)}`;
  } finally {
    searching.value = false;
  }
}

const activeMatch = computed<FindInDatabaseMatchDto | null>(() => {
  if (!result.value || activeMatchIdx.value < 0) return null;
  return result.value.matches[activeMatchIdx.value] ?? null;
});

function locateMatchInGrid(match: FindInDatabaseMatchDto) {
  const { sql, whereClause } = buildFindInDatabaseLocateSql({
    dbName: selectedDbName.value,
    tableName: match.tableName,
    columnName: match.columnName,
    matchedValue: match.matchedValue,
    primaryKeyWhere: match.primaryKeyWhere,
    engineKey: activeEngineKey.value,
  });
  emit('locate-row', {
    profileId: selectedProfileId.value,
    dbName: selectedDbName.value,
    tableName: match.tableName,
    sql,
    whereClause,
  });
  emit('close');
}

function sendMatchSqlToEditor(match: FindInDatabaseMatchDto) {
  const { sql } = buildFindInDatabaseLocateSql({
    dbName: selectedDbName.value,
    tableName: match.tableName,
    columnName: match.columnName,
    matchedValue: match.matchedValue,
    primaryKeyWhere: match.primaryKeyWhere,
    engineKey: activeEngineKey.value,
  });
  emit('send-sql-to-editor', `${sql}\n`, selectedProfileId.value, selectedDbName.value);
  emit('close');
}

async function copyWhereClause(match: FindInDatabaseMatchDto) {
  const { whereClause } = buildFindInDatabaseLocateSql({
    dbName: selectedDbName.value,
    tableName: match.tableName,
    columnName: match.columnName,
    matchedValue: match.matchedValue,
    primaryKeyWhere: match.primaryKeyWhere,
    engineKey: activeEngineKey.value,
  });
  try {
    await navigator.clipboard.writeText(whereClause);
    emit('notify', `已复制条件：${whereClause}`);
  } catch {
    emit('notify', whereClause);
  }
}

function formatPreviewSnippet(row: Record<string, unknown>): string {
  const entries = Object.entries(row).slice(0, 4);
  return entries
    .map(([k, v]) => `${k}=${v === null || v === undefined ? 'NULL' : String(v)}`)
    .join(' · ');
}

function formatCellValue(v: unknown): string {
  if (v === null || v === undefined) return 'NULL';
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    errorMsg.value = '';
    previewNotice.value = '';
    result.value = null;
    activeMatchIdx.value = -1;
    selectedProfileId.value = props.initialProfileId || sqlConnections.value[0]?.id || '';
    selectedDbName.value = props.initialDbName || '';
    await loadDbsForSelectedProfile();
  },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card finddb-modal">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 8px">
          <span>全库按内容查数据（跨表值定位）</span>
          <span v-if="activeProfile" class="pill pill-neutral">
            {{ activeProfile.name }} · {{ getEngineDisplayName(activeEngineKey) }}
          </span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <!-- Query Form Row -->
      <div class="finddb-top-bar">
        <select
          v-model="selectedProfileId"
          class="field"
          style="width: 170px"
          @change="loadDbsForSelectedProfile"
        >
          <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
            {{ c.name }} ({{ c.env }})
          </option>
        </select>

        <select
          v-model="selectedDbName"
          class="field"
          style="width: 145px"
          @change="loadTablesForSelectedDb"
        >
          <option v-for="d in dbsForProfile" :key="d.name" :value="d.name">
            {{ d.name }}
          </option>
        </select>

        <input
          v-model="keyword"
          class="field"
          style="flex: 1"
          placeholder="输入任意业务值（如订单号、保单号、手机号、流水号），回车开始全库扫描..."
          @keydown.enter.prevent="executeFind"
        />

        <select v-model="matchMode" class="field" style="width: 112px">
          <option value="contains">包含匹配</option>
          <option value="exact">精确匹配</option>
          <option value="starts_with">前缀匹配</option>
        </select>

        <button
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="searching"
          @click="executeFind"
        >
          {{ searching ? '扫描中...' : '全库查找' }}
        </button>
      </div>

      <!-- Scope & Limits Strip -->
      <div class="finddb-options-row">
        <button
          type="button"
          class="btn btn-sm"
          @click="showTablePicker = !showTablePicker"
        >
          {{ showTablePicker ? '收起扫描表范围' : '展开扫描表范围' }}
          ({{ checkedTableNames.length }} / {{ allTablesForDb.length }})
        </button>

        <label class="finddb-opt-item">
          <span>单表上限</span>
          <select v-model.number="maxMatchesPerTable" class="field finddb-mini-select">
            <option :value="10">10 条</option>
            <option :value="20">20 条</option>
            <option :value="50">50 条</option>
          </select>
        </label>

        <label class="finddb-opt-item">
          <span>总命中上限</span>
          <select v-model.number="maxTotalMatches" class="field finddb-mini-select">
            <option :value="100">100 条</option>
            <option :value="200">200 条</option>
            <option :value="500">500 条</option>
          </select>
        </label>

        <span v-if="result" class="finddb-stats">
          扫描 {{ result.scannedTables }} 张表 · {{ result.scannedColumns }} 个字段 · 命中
          <strong>{{ result.matches.length }}</strong> 条 · 耗时 {{ result.durationMs }} ms
          <span v-if="result.truncated" class="pill pill-test" style="margin-left: 4px">
            已达上限截断
          </span>
        </span>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 8px">
        {{ errorMsg }}
      </div>
      <div v-if="previewNotice" class="diff-warning-box">
        {{ previewNotice }}
      </div>

      <!-- Main Workspace -->
      <div class="finddb-body" :class="{ 'no-picker': !showTablePicker }">
        <!-- Left Table Picker -->
        <div v-if="showTablePicker" class="finddb-picker">
          <div class="finddb-picker-head">
            <input
              v-model="tableFilterText"
              class="field"
              style="flex: 1; padding: 2px 6px; font-size: 11px"
              placeholder="过滤表名..."
            />
          </div>
          <div class="finddb-picker-actions">
            <button type="button" class="cell-inline-btn" @click="selectAllVisibleTables">全选</button>
            <button type="button" class="cell-inline-btn" @click="invertVisibleTables">反选</button>
            <button type="button" class="cell-inline-btn" @click="clearVisibleTables">清空</button>
            <span style="margin-left: auto; font-size: 10.5px; color: var(--text-muted)">
              已选 {{ checkedTableNames.length }}
            </span>
          </div>
          <div class="finddb-picker-list">
            <div v-if="filteredTableList.length === 0" class="finddb-empty-small">
              暂无可选数据表
            </div>
            <label
              v-for="tbl in filteredTableList"
              :key="tbl.name"
              class="finddb-table-item"
              :title="tbl.comment ? `${tbl.name} — ${tbl.comment}` : tbl.name"
            >
              <input v-model="selectedTables[tbl.name]" type="checkbox" />
              <span class="finddb-table-name">{{ tbl.name }}</span>
            </label>
          </div>
        </div>

        <!-- Right Hits Table + Row Inspector -->
        <div class="finddb-results-col">
          <div class="designer-scroll finddb-hits-scroll">
            <div v-if="!result" class="finddb-empty-state">
              输入业务关键值（如订单号、保单号、手机号）后点击「全库查找」，快速定位该值散落在哪些表与哪几行记录中。
            </div>
            <div v-else-if="result.matches.length === 0" class="finddb-empty-state">
              已扫描 {{ result.scannedTables }} 张表（{{ result.scannedColumns }} 列），未找到包含「{{ keyword }}」的记录。
            </div>
            <table v-else class="designer-table">
              <thead>
                <tr>
                  <th style="width: 150px">命中表</th>
                  <th style="width: 120px">命中列</th>
                  <th style="width: 170px">匹配值</th>
                  <th>整行字段摘要</th>
                  <th style="width: 220px; text-align: right">快捷定位</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(m, idx) in result.matches"
                  :key="`${m.tableName}-${m.columnName}-${idx}`"
                  :class="{ 'finddb-row-active': activeMatchIdx === idx }"
                  style="cursor: pointer"
                  @click="activeMatchIdx = idx"
                >
                  <td style="font-family: var(--font-mono); font-weight: 600">{{ m.tableName }}</td>
                  <td style="font-family: var(--font-mono); color: var(--accent)">{{ m.columnName }}</td>
                  <td>
                    <span class="finddb-hit-badge">{{ m.matchedValue }}</span>
                  </td>
                  <td class="finddb-row-summary" :title="formatPreviewSnippet(m.rowPreview)">
                    {{ formatPreviewSnippet(m.rowPreview) }}
                  </td>
                  <td style="text-align: right; white-space: nowrap" @click.stop>
                    <button
                      type="button"
                      class="cell-inline-btn"
                      title="生成带主键 WHERE 的查询并在结果集打开定位"
                      @click="locateMatchInGrid(m)"
                    >
                      定位此行
                    </button>
                    <button
                      type="button"
                      class="cell-inline-btn"
                      title="复制 WHERE 条件"
                      @click="copyWhereClause(m)"
                    >
                      复制WHERE
                    </button>
                    <button
                      type="button"
                      class="cell-inline-btn"
                      title="发送完整 SELECT 语句到编辑器"
                      @click="sendMatchSqlToEditor(m)"
                    >
                      SQL
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- Selected Row Full Field Preview -->
          <div v-if="activeMatch" class="finddb-row-inspector">
            <div class="finddb-inspector-head">
              <span>
                整行字段预览 ·
                <strong style="font-family: var(--font-mono)">
                  {{ activeMatch.tableName }}.{{ activeMatch.columnName }}
                </strong>
                <span v-if="activeMatch.primaryKeyWhere" class="pill pill-dev" style="margin-left: 6px">
                  PK: {{ activeMatch.primaryKeyWhere }}
                </span>
              </span>
              <div style="display: flex; gap: 6px">
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="copyWhereClause(activeMatch)"
                >
                  复制 WHERE 条件
                </button>
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  @click="locateMatchInGrid(activeMatch)"
                >
                  一键在结果集定位此行
                </button>
              </div>
            </div>
            <div class="finddb-kv-grid">
              <div
                v-for="[col, val] in Object.entries(activeMatch.rowPreview)"
                :key="col"
                class="finddb-kv-item"
                :class="{ matched: col.toLowerCase() === activeMatch.columnName.toLowerCase() }"
              >
                <span class="finddb-kv-key">{{ col }}</span>
                <span class="finddb-kv-val">{{ formatCellValue(val) }}</span>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div class="finddb-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.finddb-modal {
  width: min(1080px, 96vw);
  display: flex;
  flex-direction: column;
}

.finddb-top-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.finddb-options-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
  font-size: 11.5px;
}

.finddb-opt-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--text-secondary);
}

.finddb-mini-select {
  width: auto;
  padding: 2px 6px;
  font-size: 11.5px;
}

.finddb-stats {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.finddb-body {
  display: grid;
  grid-template-columns: 230px 1fr;
  gap: 10px;
  min-height: 360px;
  max-height: 58vh;
}

.finddb-body.no-picker {
  grid-template-columns: 1fr;
}

.finddb-picker {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  overflow: hidden;
}

.finddb-picker-head {
  display: flex;
  padding: 6px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.finddb-picker-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 6px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
}

.finddb-picker-list {
  flex: 1;
  overflow-y: auto;
  padding: 4px;
}

.finddb-empty-small {
  padding: 14px 8px;
  text-align: center;
  font-size: 11.5px;
  color: var(--text-muted);
}

.finddb-table-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 6px;
  border-radius: 4px;
  cursor: pointer;
  font-size: 11.5px;
}

.finddb-table-item:hover {
  background: var(--bg-hover);
}

.finddb-table-name {
  font-family: var(--font-mono);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.finddb-results-col {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
  overflow: hidden;
}

.finddb-hits-scroll {
  flex: 1;
  min-height: 190px;
}

.finddb-empty-state {
  padding: 34px 18px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12px;
}

.finddb-row-active {
  background: var(--bg-selection) !important;
}

.finddb-hit-badge {
  display: inline-block;
  max-width: 165px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--test-bg);
  color: var(--test);
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 600;
}

.finddb-row-summary {
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
}

.finddb-row-inspector {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--bg-raised);
}

.finddb-inspector-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 12px;
  flex-wrap: wrap;
}

.finddb-kv-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(185px, 1fr));
  gap: 5px;
  max-height: 120px;
  overflow-y: auto;
}

.finddb-kv-item {
  display: flex;
  flex-direction: column;
  padding: 4px 7px;
  border-radius: 4px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  font-size: 11px;
}

.finddb-kv-item.matched {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.finddb-kv-key {
  font-family: var(--font-mono);
  font-size: 10.5px;
  color: var(--text-secondary);
}

.finddb-kv-val {
  font-family: var(--font-mono);
  font-weight: 600;
  word-break: break-all;
}

.finddb-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 10px;
}
</style>
