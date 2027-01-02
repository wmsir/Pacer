<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  inspectObjectQuickDoc,
  parseSqlStructureOutline,
  type ColumnMeta,
  type ForeignKeyMeta,
  type IndexMeta,
  type ObjectQuickDocResultDto,
  type SqlStructureCteNodeDto,
  type SqlStructureOutlineResultDto,
  type SqlStructureStatementNodeDto,
} from '../../api/ipc';

const props = defineProps<{
  visible: boolean;
  mode: 'outline' | 'quickdoc';
  sql: string;
  dialect?: string;
  profileId?: string;
  database?: string;
  objectName?: string;
  cachedColumns?: ColumnMeta[];
  cachedIndexes?: IndexMeta[];
  cachedForeignKeys?: ForeignKeyMeta[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'update:mode', mode: 'outline' | 'quickdoc'): void;
  (e: 'jump-to-line', line: number): void;
  (e: 'run-isolated-sql', sql: string, label: string): void;
  (e: 'inspect-object', objectName: string): void;
  (e: 'query-top100', objectName: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const outlineLoading = ref(false);
const outlineResult = ref<SqlStructureOutlineResultDto | null>(null);
const quickDocLoading = ref(false);
const quickDocResult = ref<ObjectQuickDocResultDto | null>(null);
const quickDocInput = ref('');
const quickDocTab = ref<'columns' | 'ddl' | 'sample'>('columns');

function buildLocalFallbackOutline(sql: string): SqlStructureOutlineResultDto {
  const statements: SqlStructureStatementNodeDto[] = [];
  const ctes: SqlStructureCteNodeDto[] = [];
  const tableSet = new Set<string>();
  const lines = sql.split(/\r?\n/);

  const cteRe = /\b(?:WITH|,)\s+([a-zA-Z_][a-zA-Z0-9_]*)\s+AS\s*\(/gi;
  let m: RegExpExecArray | null;
  while ((m = cteRe.exec(sql)) !== null) {
    const cteName = m[1];
    const startLine = sql.slice(0, m.index).split(/\r?\n/).length;
    const endLine = Math.min(lines.length, startLine + 4);
    ctes.push({
      name: cteName,
      startLine,
      endLine,
      dependencies: [],
      referencedTables: [],
      isolatedRunSql: `${sql.trim().replace(/;+\s*$/, '')}\n-- 独立预览 CTE: ${cteName}\nSELECT * FROM ${cteName} LIMIT 100;`,
    });
  }

  const tblRe = /\b(?:FROM|JOIN|UPDATE|INTO)\s+[`"\[]?([a-zA-Z_][a-zA-Z0-9_.]*)[`"\]]?/gi;
  while ((m = tblRe.exec(sql)) !== null) {
    const name = m[1];
    if (!ctes.some((c) => c.name.toLowerCase() === name.toLowerCase())) {
      tableSet.add(name);
    }
  }

  let offset = 0;
  const rawParts = sql.split(';');
  rawParts.forEach((part, idx) => {
    const trimmed = part.trim();
    if (!trimmed) {
      offset += part.length + 1;
      return;
    }
    const leadingSpaces = part.indexOf(trimmed);
    const startLine = sql.slice(0, offset + Math.max(0, leadingSpaces)).split(/\r?\n/).length;
    const endLine = startLine + trimmed.split(/\r?\n/).length - 1;
    const firstWord = trimmed.replace(/^--.*$/gm, '').trim().split(/\s+/)[0]?.toUpperCase() || 'SQL';
    statements.push({
      index: idx + 1,
      kind: firstWord,
      label: `${firstWord} #${statements.length + 1}`,
      startLine,
      endLine,
      referencedTables: Array.from(tableSet),
      subqueryDepth: (trimmed.match(/\(\s*SELECT\b/gi) ?? []).length,
      sqlPreview: trimmed.replace(/\s+/g, ' ').slice(0, 120),
    });
    offset += part.length + 1;
  });

  return {
    statementCount: statements.length,
    statements,
    ctes,
    allTables: Array.from(tableSet),
    warnings: [],
    summary: `共解析 ${statements.length} 条语句、${ctes.length} 个 CTE、${tableSet.size} 张引用表`,
  };
}

function buildLocalFallbackQuickDoc(objName: string): ObjectQuickDocResultDto {
  const cols = (props.cachedColumns ?? []).map((c) => ({
    name: c.name,
    dataType: c.dataType,
    nullable: c.nullable,
    isPrimaryKey: c.isPrimaryKey,
    defaultValue: c.defaultValue ?? null,
    comment: c.comment ?? null,
  }));
  return {
    database: props.database || 'default',
    objectName: objName,
    objectKind: 'TABLE',
    dialect: props.dialect || 'sql',
    estimatedRows: 0,
    comment: null,
    primaryKeys: cols.filter((c) => c.isPrimaryKey).map((c) => c.name),
    indexes: (props.cachedIndexes ?? []).map((i) => `${i.name} (${i.columns.join(', ')})`),
    foreignKeys: (props.cachedForeignKeys ?? []).map(
      (f) => `${f.columnName} -> ${f.referencedTable}.${f.referencedColumn}`,
    ),
    ddlPreview: cols.length
      ? `CREATE TABLE ${objName} (\n${cols.map((c) => `  ${c.name} ${c.dataType}${c.nullable ? '' : ' NOT NULL'}`).join(',\n')}\n);`
      : `-- 暂无缓存 DDL，请在桌面运行态直连刷新 ${objName}`,
    columns: cols,
    sampleColumns: [],
    sampleRows: [],
    summary: `对象 ${objName} · ${cols.length} 列`,
  };
}

async function refreshOutline() {
  outlineLoading.value = true;
  try {
    const res = await parseSqlStructureOutline({
      sql: props.sql || '',
      dialect: props.dialect || null,
    });
    if (res.statementCount > 0 || res.ctes.length > 0 || !props.sql.trim()) {
      outlineResult.value = res;
    } else {
      outlineResult.value = buildLocalFallbackOutline(props.sql);
    }
  } catch {
    outlineResult.value = buildLocalFallbackOutline(props.sql);
  } finally {
    outlineLoading.value = false;
  }
}

async function refreshQuickDoc(targetName?: string) {
  const obj = (targetName ?? quickDocInput.value ?? props.objectName ?? '').trim();
  if (!obj) {
    quickDocResult.value = null;
    return;
  }
  quickDocInput.value = obj;
  quickDocLoading.value = true;
  try {
    if (props.profileId) {
      const res = await inspectObjectQuickDoc({
        profileId: props.profileId,
        database: props.database || '',
        objectName: obj,
        sampleLimit: 5,
      });
      if (res.columns.length > 0 || res.ddlPreview) {
        quickDocResult.value = res;
      } else {
        quickDocResult.value = buildLocalFallbackQuickDoc(obj);
      }
    } else {
      quickDocResult.value = buildLocalFallbackQuickDoc(obj);
    }
  } catch {
    quickDocResult.value = buildLocalFallbackQuickDoc(obj);
  } finally {
    quickDocLoading.value = false;
  }
}

const activeTitle = computed(() =>
  props.mode === 'outline' ? 'SQL 脚本结构大纲 (Alt+7)' : '快速对象文档速查 (Ctrl+Q)',
);

watch(
  () => [props.visible, props.mode, props.sql] as const,
  ([vis, mode]) => {
    if (!vis) return;
    if (mode === 'outline') {
      void refreshOutline();
    } else if (props.objectName) {
      void refreshQuickDoc(props.objectName);
    }
  },
  { immediate: true },
);

watch(
  () => props.objectName,
  (nextObj) => {
    if (props.visible && props.mode === 'quickdoc' && nextObj) {
      void refreshQuickDoc(nextObj);
    }
  },
);

async function copyDdl() {
  if (!quickDocResult.value?.ddlPreview) return;
  try {
    await navigator.clipboard.writeText(quickDocResult.value.ddlPreview);
    emit('notify', '已复制对象 DDL 预览');
  } catch {
    emit('notify', '复制失败', 'warn');
  }
}

function inspectTableFromOutline(tbl: string) {
  emit('update:mode', 'quickdoc');
  emit('inspect-object', tbl);
  void refreshQuickDoc(tbl);
}
</script>

<template>
  <aside
    v-if="visible"
    class="soqd-drawer"
    role="complementary"
    :aria-label="activeTitle"
  >
    <div class="soqd-header">
      <div class="soqd-tabs">
        <button
          type="button"
          class="soqd-tab"
          :class="{ active: mode === 'outline' }"
          @click="emit('update:mode', 'outline')"
        >
          结构大纲 (Alt+7)
        </button>
        <button
          type="button"
          class="soqd-tab"
          :class="{ active: mode === 'quickdoc' }"
          @click="emit('update:mode', 'quickdoc')"
        >
          对象速查 (Ctrl+Q)
        </button>
      </div>
      <div class="soqd-actions">
        <button
          type="button"
          class="icon-btn compact"
          title="重新解析"
          @click="mode === 'outline' ? refreshOutline() : refreshQuickDoc()"
        >
          刷新
        </button>
        <button type="button" class="icon-btn compact" aria-label="关闭抽屉" @click="emit('close')">
          ×
        </button>
      </div>
    </div>

    <!-- Mode A: SQL Structure Outline (Alt+7) -->
    <div v-if="mode === 'outline'" class="soqd-body">
      <div v-if="outlineLoading" class="soqd-empty">正在解析 SQL 结构大纲...</div>
      <template v-else-if="outlineResult">
        <div class="soqd-summary">{{ outlineResult.summary }}</div>

        <div v-if="outlineResult.warnings.length > 0" class="soqd-warn-list">
          <div v-for="(w, i) in outlineResult.warnings" :key="i" class="soqd-warn">{{ w }}</div>
        </div>

        <!-- CTE Nodes with Isolated Run -->
        <section v-if="outlineResult.ctes.length > 0" class="soqd-section">
          <div class="soqd-sec-title">CTE 公共表表达式 ({{ outlineResult.ctes.length }})</div>
          <div v-for="cte in outlineResult.ctes" :key="cte.name" class="soqd-card">
            <div class="soqd-card-top">
              <button
                type="button"
                class="soqd-link"
                @click="emit('jump-to-line', cte.startLine)"
              >
                WITH {{ cte.name }}
              </button>
              <span class="soqd-line">L{{ cte.startLine }}-L{{ cte.endLine }}</span>
            </div>
            <div v-if="cte.dependencies.length > 0" class="soqd-meta">
              依赖 CTE: {{ cte.dependencies.join(', ') }}
            </div>
            <div class="soqd-card-actions">
              <button
                type="button"
                class="btn btn-sm btn-primary"
                @click="emit('run-isolated-sql', cte.isolatedRunSql, `CTE: ${cte.name}`)"
              >
                ▶ 单独运行此 CTE
              </button>
              <button type="button" class="btn btn-sm" @click="emit('jump-to-line', cte.startLine)">
                定位
              </button>
            </div>
          </div>
        </section>

        <!-- Statements -->
        <section class="soqd-section">
          <div class="soqd-sec-title">语句列表 ({{ outlineResult.statements.length }})</div>
          <div v-if="outlineResult.statements.length === 0" class="soqd-empty">
            当前控制台暂无可解析 SQL 语句
          </div>
          <button
            v-for="stmt in outlineResult.statements"
            :key="stmt.index"
            type="button"
            class="soqd-stmt-item"
            @click="emit('jump-to-line', stmt.startLine)"
          >
            <div class="soqd-card-top">
              <span class="pill pill-dev">{{ stmt.kind }}</span>
              <span class="soqd-stmt-label">{{ stmt.label }}</span>
              <span class="soqd-line">L{{ stmt.startLine }}</span>
            </div>
            <div class="soqd-preview">{{ stmt.sqlPreview }}</div>
            <div v-if="stmt.subqueryDepth > 0" class="soqd-meta">
              子查询层级: {{ stmt.subqueryDepth }}
            </div>
          </button>
        </section>

        <!-- Referenced Tables -->
        <section v-if="outlineResult.allTables.length > 0" class="soqd-section">
          <div class="soqd-sec-title">引用数据表 ({{ outlineResult.allTables.length }})</div>
          <div class="soqd-chip-wrap">
            <button
              v-for="tbl in outlineResult.allTables"
              :key="tbl"
              type="button"
              class="soqd-tbl-chip"
              title="点击查看快速对象文档 (Ctrl+Q)"
              @click="inspectTableFromOutline(tbl)"
            >
              {{ tbl }}
            </button>
          </div>
        </section>
      </template>
    </div>

    <!-- Mode B: Quick Object Doc (Ctrl+Q) -->
    <div v-else class="soqd-body">
      <div class="soqd-search-row">
        <input
          v-model="quickDocInput"
          class="field soqd-search-inp"
          placeholder="输入表名/视图名按回车速查..."
          @keydown.enter.prevent="refreshQuickDoc(quickDocInput)"
        />
        <button type="button" class="btn btn-sm btn-primary" @click="refreshQuickDoc(quickDocInput)">
          速查
        </button>
      </div>

      <div v-if="quickDocLoading" class="soqd-empty">正在读取对象结构、索引与样例数据...</div>
      <template v-else-if="quickDocResult">
        <div class="soqd-qd-hero">
          <div class="soqd-card-top">
            <strong class="mono">{{ quickDocResult.database }}.{{ quickDocResult.objectName }}</strong>
            <span class="pill pill-neutral">{{ quickDocResult.objectKind }}</span>
          </div>
          <div class="soqd-meta">
            方言: {{ quickDocResult.dialect }} · 估算行数: {{ quickDocResult.estimatedRows.toLocaleString() }}
          </div>
          <div v-if="quickDocResult.comment" class="soqd-meta">{{ quickDocResult.comment }}</div>
          <div class="soqd-card-actions" style="margin-top: 4px">
            <button
              type="button"
              class="btn btn-sm btn-primary"
              @click="emit('query-top100', quickDocResult.objectName)"
            >
              查询前 100 行
            </button>
            <button type="button" class="btn btn-sm" @click="copyDdl">复制 DDL</button>
          </div>
        </div>

        <div class="soqd-subtabs">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': quickDocTab === 'columns' }"
            @click="quickDocTab = 'columns'"
          >
            字段与索引 ({{ quickDocResult.columns.length }})
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': quickDocTab === 'ddl' }"
            @click="quickDocTab = 'ddl'"
          >
            DDL 预览
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': quickDocTab === 'sample' }"
            @click="quickDocTab = 'sample'"
          >
            样例数据 ({{ quickDocResult.sampleRows.length }})
          </button>
        </div>

        <template v-if="quickDocTab === 'columns'">
          <table class="dg-grid soqd-table">
            <thead>
              <tr>
                <th>字段</th>
                <th>类型</th>
                <th>约束 / 注释</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="col in quickDocResult.columns" :key="col.name">
                <td class="mono">
                  <span v-if="col.isPrimaryKey" class="tree-kind-tag pk">PK</span>
                  {{ col.name }}
                </td>
                <td class="mono muted">{{ col.dataType }}</td>
                <td>
                  <span v-if="!col.nullable" class="pill pill-neutral">NN</span>
                  <span v-if="col.comment" class="muted" style="margin-left: 4px">{{ col.comment }}</span>
                </td>
              </tr>
            </tbody>
          </table>

          <div v-if="quickDocResult.indexes.length > 0" class="soqd-section">
            <div class="soqd-sec-title">索引 ({{ quickDocResult.indexes.length }})</div>
            <div v-for="(idx, i) in quickDocResult.indexes" :key="i" class="soqd-meta mono">{{ idx }}</div>
          </div>
          <div v-if="quickDocResult.foreignKeys.length > 0" class="soqd-section">
            <div class="soqd-sec-title">外键 ({{ quickDocResult.foreignKeys.length }})</div>
            <div v-for="(fk, i) in quickDocResult.foreignKeys" :key="i" class="soqd-meta mono">{{ fk }}</div>
          </div>
        </template>

        <pre v-else-if="quickDocTab === 'ddl'" class="soqd-ddl">{{ quickDocResult.ddlPreview }}</pre>

        <div v-else class="soqd-sample-wrap">
          <div v-if="quickDocResult.sampleRows.length === 0" class="soqd-empty">暂无样例数据行</div>
          <table v-else class="dg-grid soqd-table">
            <thead>
              <tr>
                <th v-for="c in quickDocResult.sampleColumns" :key="c">{{ c }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(r, ri) in quickDocResult.sampleRows" :key="ri">
                <td v-for="(v, ci) in r" :key="ci" class="mono">
                  {{ v === null ? 'NULL' : String(v) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <div v-else class="soqd-empty">
        将光标停留在表名上按 <strong>Ctrl+Q</strong>，或在上方输入表名查询完整字段、索引与样例数据。
      </div>
    </div>
  </aside>
</template>

<style scoped>
.soqd-drawer {
  width: 340px;
  max-width: 44vw;
  height: 100%;
  display: flex;
  flex-direction: column;
  border-left: 1px solid var(--border);
  background: var(--bg-elevated);
  flex-shrink: 0;
}

.soqd-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 8px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
  gap: 6px;
}

.soqd-tabs,
.soqd-actions,
.soqd-card-actions,
.soqd-subtabs {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.soqd-tab {
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  padding: 3px 8px;
  cursor: pointer;
}

.soqd-tab.active {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.soqd-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.soqd-summary {
  font-size: 11.5px;
  color: var(--text-secondary);
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--bg-control);
}

.soqd-warn-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.soqd-warn {
  font-size: 11px;
  padding: 5px 8px;
  border-radius: 5px;
  background: var(--test-bg);
  color: var(--test);
}

.soqd-section {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.soqd-sec-title {
  font-size: 11px;
  font-weight: 700;
  color: var(--text-secondary);
  text-transform: uppercase;
}

.soqd-card,
.soqd-qd-hero {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 7px 8px;
  background: var(--bg-editor);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.soqd-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.soqd-link {
  border: none;
  background: transparent;
  padding: 0;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 700;
  color: var(--accent);
  cursor: pointer;
}

.soqd-line {
  font-family: var(--font-mono);
  font-size: 10.5px;
  color: var(--text-muted);
}

.soqd-stmt-item {
  width: 100%;
  text-align: left;
  border: 1px solid var(--border-subtle);
  border-radius: 6px;
  background: var(--bg-editor);
  color: var(--text-primary);
  padding: 6px 8px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.soqd-stmt-item:hover {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.soqd-stmt-label {
  font-size: 11.5px;
  font-weight: 600;
  flex: 1;
}

.soqd-preview {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.soqd-meta {
  font-size: 11px;
  color: var(--text-secondary);
}

.soqd-chip-wrap {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.soqd-tbl-chip {
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--bg-control);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 2px 7px;
  cursor: pointer;
}

.soqd-tbl-chip:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.soqd-search-row {
  display: flex;
  gap: 6px;
}

.soqd-search-inp {
  flex: 1;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.soqd-table {
  width: 100%;
  font-size: 11px;
}

.soqd-ddl {
  margin: 0;
  padding: 8px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 11px;
  white-space: pre-wrap;
  word-break: break-all;
}

.soqd-sample-wrap {
  overflow: auto;
}

.soqd-empty {
  padding: 16px 8px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

.muted {
  color: var(--text-secondary);
}
</style>
