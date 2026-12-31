<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  executeSql,
  listColumns,
  listDatabases,
  listForeignKeys,
  listTables,
  mockDataInsert,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type ForeignKeyMeta,
  type MockDataColumnRuleDto,
  type MockDataInsertResultDto,
  type TableMeta,
} from '../api/ipc';
import {
  MOCK_GENERATOR_OPTIONS,
  generateMockPreviewRows,
  inferMockRulesForTable,
  type MockDataColumnRule,
  type MockDataGeneratorKind,
} from '../utils/mockDataGen';
import {
  formatSqlLiteral,
  getEngineDisplayName,
  isConnectionProfileReadOnly,
  isRedisEngineKey,
  quoteIdentifier,
} from '../utils/sqlTools';

interface EditableRuleRow extends MockDataColumnRule {
  enabled: boolean;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  optionsText: string;
  nullRatePct: number;
}

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  tablesByKey?: Record<string, TableMeta[]>;
  columnsByKey?: Record<string, ColumnMeta[]>;
  foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialTableName?: string;
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (e: 'data-inserted', profileId: string, dbName: string, tableName: string, rowCount: number): void;
}>();

const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const localTables = reactive<Record<string, TableMeta[]>>({});
const localCols = reactive<Record<string, ColumnMeta[]>>({});
const localFks = reactive<Record<string, ForeignKeyMeta[]>>({});

const selectedProfileId = ref('');
const selectedDbName = ref('');
const selectedTableName = ref('');
const dbOptions = ref<DatabaseMeta[]>([]);
const tableOptions = ref<TableMeta[]>([]);
const ruleRows = ref<EditableRuleRow[]>([]);
const fkSamplePool = reactive<Record<string, unknown[]>>({});

const loadingMeta = ref(false);
const samplingFk = ref(false);
const running = ref(false);
const errorMsg = ref('');
const rowCount = ref(100);
const batchSize = ref(200);
const previewSeed = ref(20260401);
const prodConfirmChecked = ref(false);
const prodConfirmTableInput = ref('');
const lastResult = ref<MockDataInsertResultDto | null>(null);

const ROW_COUNT_PRESETS = [10, 100, 1000, 10000, 50000, 100000];

function engineKeyOfProfile(prof: ConnectionProfile | undefined | null): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOfProfile(c))),
);

const selectedProfile = computed(
  () => sqlConnections.value.find((c) => c.id === selectedProfileId.value) ?? null,
);

const isReadOnlyTarget = computed(() => isConnectionProfileReadOnly(selectedProfile.value));
const isProdTarget = computed(() => selectedProfile.value?.env === 'PROD');

const prodGuardSatisfied = computed(() => {
  if (!isProdTarget.value) return true;
  return (
    prodConfirmChecked.value &&
    prodConfirmTableInput.value.trim() === selectedTableName.value.trim()
  );
});

const activeDtoRules = computed<MockDataColumnRuleDto[]>(() =>
  ruleRows.value
    .filter((r) => r.enabled)
    .map((r) => {
      const options = r.optionsText
        .split(/[,，\n]/)
        .map((s) => s.trim())
        .filter(Boolean);
      const nullRate = Math.max(0, Math.min(1, (Number(r.nullRatePct) || 0) / 100));
      return {
        columnName: r.columnName,
        generator: r.generator,
        min: r.min !== undefined && r.min !== null && String(r.min) !== '' ? Number(r.min) : null,
        max: r.max !== undefined && r.max !== null && String(r.max) !== '' ? Number(r.max) : null,
        options: options.length > 0 ? options : undefined,
        pattern: r.pattern?.trim() ? r.pattern.trim() : null,
        nullRate,
        fkTable: r.fkTable?.trim() || null,
        fkColumn: r.fkColumn?.trim() || null,
      };
    }),
);

const previewRows = computed<Record<string, unknown>[]>(() => {
  if (activeDtoRules.value.length === 0) return [];
  return generateMockPreviewRows(activeDtoRules.value, 20, {
    seed: previewSeed.value,
    fkSamples: fkSamplePool,
  });
});

const previewColumns = computed(() => activeDtoRules.value.map((r) => r.columnName));

async function fetchDbsCached(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile?.[profileId]?.length) return props.databasesByProfile[profileId];
  if (localDbs[profileId]?.length) return localDbs[profileId];
  const list = await listDatabases(profileId);
  localDbs[profileId] = list;
  return list;
}

async function fetchTablesCached(profileId: string, dbName: string): Promise<TableMeta[]> {
  if (!profileId || !dbName) return [];
  const k = `${profileId}:${dbName}`;
  if (props.tablesByKey?.[k]?.length) return props.tablesByKey[k];
  if (localTables[k]?.length) return localTables[k];
  const list = await listTables(profileId, dbName);
  localTables[k] = list;
  return list;
}

async function fetchColsCached(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<ColumnMeta[]> {
  if (!profileId || !dbName || !tableName) return [];
  const k = `${profileId}:${dbName}:${tableName}`;
  if (props.columnsByKey?.[k]?.length) return props.columnsByKey[k];
  if (localCols[k]?.length) return localCols[k];
  const list = await listColumns(profileId, dbName, tableName);
  localCols[k] = list;
  return list;
}

async function fetchFksCached(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<ForeignKeyMeta[]> {
  if (!profileId || !dbName || !tableName) return [];
  const k = `${profileId}:${dbName}:${tableName}`;
  if (props.foreignKeysByKey?.[k]) return props.foreignKeysByKey[k];
  if (localFks[k]) return localFks[k];
  try {
    const list = await listForeignKeys(profileId, dbName, tableName);
    localFks[k] = list;
    return list;
  } catch {
    return [];
  }
}

function buildEditableRules(cols: ColumnMeta[], fks: ForeignKeyMeta[]): EditableRuleRow[] {
  const inferred = inferMockRulesForTable(cols, fks);
  return cols.map((col, idx) => {
    const base = inferred[idx];
    return {
      ...base,
      enabled: true,
      dataType: col.dataType,
      nullable: col.nullable,
      isPrimaryKey: col.isPrimaryKey,
      optionsText: (base.options ?? []).join(', '),
      nullRatePct: Math.round((base.nullRate ?? 0) * 100),
    };
  });
}

async function loadTargetColumns() {
  errorMsg.value = '';
  lastResult.value = null;
  prodConfirmChecked.value = false;
  prodConfirmTableInput.value = '';
  if (!selectedProfileId.value || !selectedDbName.value || !selectedTableName.value) {
    ruleRows.value = [];
    return;
  }
  loadingMeta.value = true;
  try {
    const [cols, fks] = await Promise.all([
      fetchColsCached(selectedProfileId.value, selectedDbName.value, selectedTableName.value),
      fetchFksCached(selectedProfileId.value, selectedDbName.value, selectedTableName.value),
    ]);
    ruleRows.value = buildEditableRules(cols, fks);
    for (const k of Object.keys(fkSamplePool)) delete fkSamplePool[k];
  } catch (err) {
    errorMsg.value = `加载表结构失败：${String(err)}`;
    ruleRows.value = [];
  } finally {
    loadingMeta.value = false;
  }
}

async function onSelectionChange(level: 'profile' | 'db' | 'table') {
  errorMsg.value = '';
  lastResult.value = null;
  if (level === 'profile') {
    dbOptions.value = await fetchDbsCached(selectedProfileId.value).catch(() => []);
    if (!dbOptions.value.some((d) => d.name === selectedDbName.value)) {
      selectedDbName.value = dbOptions.value[0]?.name ?? '';
    }
  }
  if (level === 'profile' || level === 'db') {
    const rawTables = selectedDbName.value
      ? await fetchTablesCached(selectedProfileId.value, selectedDbName.value).catch(() => [])
      : [];
    tableOptions.value = rawTables.filter(
      (t) => !(t.tableType ?? '').toUpperCase().includes('VIEW'),
    );
    if (!tableOptions.value.some((t) => t.name === selectedTableName.value)) {
      selectedTableName.value = tableOptions.value[0]?.name ?? '';
    }
  }
  await loadTargetColumns();
}

function onGeneratorKindChange(row: EditableRuleRow, kind: MockDataGeneratorKind) {
  row.generator = kind;
  if (kind === 'int_range' && row.min == null && row.max == null) {
    row.min = 1;
    row.max = 1000;
  } else if (kind === 'decimal_range' && row.min == null && row.max == null) {
    row.min = 1;
    row.max = 9999;
  } else if (kind === 'sequence' && row.min == null) {
    row.min = 1;
  } else if (kind === 'enum_list' && !row.optionsText.trim()) {
    row.optionsText = 'ACTIVE, PENDING, DISABLED';
  } else if ((kind === 'date_range' || kind === 'datetime_range') && !row.pattern) {
    row.pattern = '2024-01-01..2026-12-31';
  } else if (kind === 'regex_simple' && !row.pattern) {
    row.pattern = 'ORD-[0-9]{6}';
  }
}

async function sampleForeignKeyValues() {
  const fkRules = ruleRows.value.filter(
    (r) => r.enabled && r.generator === 'fk_sample' && r.fkTable && r.fkColumn,
  );
  if (fkRules.length === 0) {
    emit('notify', '当前没有配置父表与关联列的外键采样规则');
    return;
  }
  if (!selectedProfileId.value || !selectedDbName.value) return;
  samplingFk.value = true;
  const eng = engineKeyOfProfile(selectedProfile.value);
  let loadedCount = 0;
  try {
    for (const rule of fkRules) {
      const qCol = quoteIdentifier(rule.fkColumn!, eng);
      const qTbl = quoteIdentifier(rule.fkTable!, eng);
      const qDb =
        selectedDbName.value && selectedDbName.value !== 'main' && selectedDbName.value !== 'default'
          ? `${quoteIdentifier(selectedDbName.value, eng)}.`
          : '';
      const sql = `SELECT DISTINCT ${qCol} AS fk_val FROM ${qDb}${qTbl} WHERE ${qCol} IS NOT NULL LIMIT 60`;
      const values: unknown[] = [];
      try {
        await executeSql(selectedProfileId.value, selectedDbName.value, sql, 60, (chunk) => {
          for (const item of chunk.rows) {
            const v = item.fk_val ?? Object.values(item)[0];
            if (v !== null && v !== undefined) values.push(v);
          }
        });
        if (values.length > 0) {
          fkSamplePool[rule.columnName] = values;
          loadedCount += 1;
        }
      } catch {
        // Keep fallback range for inaccessible FK table
      }
    }
    previewSeed.value += 1;
    emit('notify', `已完成 ${loadedCount}/${fkRules.length} 个外键字段父表值采样`);
  } finally {
    samplingFk.value = false;
  }
}

function clampRowCount() {
  const n = Math.floor(Number(rowCount.value) || 100);
  rowCount.value = Math.max(10, Math.min(100000, n));
}

function formatCellPreview(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

function buildLocalInsertSqlPreview(): string {
  const rows = previewRows.value;
  if (rows.length === 0 || !selectedTableName.value) return '';
  const eng = engineKeyOfProfile(selectedProfile.value);
  const q = (id: string) => quoteIdentifier(id, eng);
  const tableRef =
    selectedDbName.value && selectedDbName.value !== 'main' && selectedDbName.value !== 'default'
      ? `${q(selectedDbName.value)}.${q(selectedTableName.value)}`
      : q(selectedTableName.value);
  const cols = previewColumns.value;
  const colList = cols.map(q).join(', ');
  const tuples = rows.map((r) => `(${cols.map((c) => formatSqlLiteral(r[c])).join(', ')})`);
  return `-- 仿真测试数据预览 SQL (${rows.length} 行)\nINSERT INTO ${tableRef} (${colList}) VALUES\n${tuples.join(',\n')};`;
}

function sendSampleSqlToEditor() {
  const sql =
    lastResult.value && lastResult.value.sampleSql.length > 0
      ? lastResult.value.sampleSql.join('\n')
      : buildLocalInsertSqlPreview();
  if (!sql) return;
  emit('send-sql-to-editor', sql, selectedProfileId.value, selectedDbName.value);
  emit('close');
}

async function runMockBatchInsert() {
  clampRowCount();
  if (!selectedProfileId.value || !selectedDbName.value || !selectedTableName.value) {
    errorMsg.value = '请完整选择目标连接、数据库与数据表';
    return;
  }
  if (activeDtoRules.value.length === 0) {
    errorMsg.value = '请至少勾选 1 个需要生成数据的字段';
    return;
  }
  if (isReadOnlyTarget.value) {
    errorMsg.value = '目标连接处于只读模式，无法写入仿真测试数据';
    return;
  }
  if (!prodGuardSatisfied.value) {
    errorMsg.value = `目标为生产环境 (PROD)，请勾选风险确认并准确输入目标表名「${selectedTableName.value}」`;
    return;
  }

  running.value = true;
  errorMsg.value = '';
  lastResult.value = null;
  try {
    const res = await mockDataInsert({
      profileId: selectedProfileId.value,
      dbName: selectedDbName.value,
      tableName: selectedTableName.value,
      rowCount: rowCount.value,
      batchSize: Math.max(10, Math.min(2000, Math.floor(batchSize.value || 200))),
      rules: activeDtoRules.value,
      previewOnly: false,
    });
    lastResult.value = res;
    emit(
      'notify',
      `仿真造数完成：向 ${selectedTableName.value} 写入 ${res.insertedRows} 行（耗时 ${res.durationMs} ms）`,
    );
    emit(
      'data-inserted',
      selectedProfileId.value,
      selectedDbName.value,
      selectedTableName.value,
      res.insertedRows,
    );
  } catch (err) {
    errorMsg.value = `批量写入失败：${String(err)}`;
  } finally {
    running.value = false;
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    selectedProfileId.value = props.initialProfileId || sqlConnections.value[0]?.id || '';
    selectedDbName.value = props.initialDbName || '';
    selectedTableName.value = props.initialTableName || '';
    await onSelectionChange('profile');
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card mock-modal-card">
      <div class="modal-header">
        <div class="mock-title-group">
          <span>仿真测试数据生成器</span>
          <span v-if="selectedProfile" class="pill" :class="isProdTarget ? 'pill-prod' : 'pill-neutral'">
            {{ selectedProfile.name }} · {{ selectedProfile.env }}
          </span>
        </div>
        <button class="icon-btn compact" type="button" @click="emit('close')">×</button>
      </div>

      <!-- Target Selector -->
      <div class="mock-target-bar">
        <div class="mock-picker-item">
          <label>数据源</label>
          <select v-model="selectedProfileId" class="field" @change="onSelectionChange('profile')">
            <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
              {{ c.name }} ({{ getEngineDisplayName(engineKeyOfProfile(c)) }})
            </option>
          </select>
        </div>
        <div class="mock-picker-item">
          <label>数据库</label>
          <select v-model="selectedDbName" class="field" @change="onSelectionChange('db')">
            <option v-for="d in dbOptions" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
        </div>
        <div class="mock-picker-item">
          <label>目标数据表</label>
          <select v-model="selectedTableName" class="field" @change="onSelectionChange('table')">
            <option v-for="t in tableOptions" :key="t.name" :value="t.name">{{ t.name }}</option>
          </select>
        </div>
        <div class="mock-picker-actions">
          <button
            class="btn btn-sm"
            type="button"
            :disabled="loadingMeta || !selectedTableName"
            @click="loadTargetColumns"
          >
            重新智能推断
          </button>
          <button
            class="btn btn-sm"
            type="button"
            :disabled="samplingFk || !ruleRows.some((r) => r.generator === 'fk_sample')"
            @click="sampleForeignKeyValues"
          >
            {{ samplingFk ? '采样中...' : '采样父表外键' }}
          </button>
        </div>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 10px">
        {{ errorMsg }}
      </div>

      <!-- Rules Table -->
      <div class="mock-section-head">
        <strong>字段生成规则配置 ({{ activeDtoRules.length }}/{{ ruleRows.length }} 列启用)</strong>
        <span class="mock-hint">已根据字段名、类型与外键约束自动推断，可逐列微调参数与空值率</span>
      </div>

      <div class="mock-rules-wrap">
        <table class="designer-table mock-rules-table">
          <thead>
            <tr>
              <th style="width: 34px; text-align: center">启用</th>
              <th style="width: 150px">字段名 / 类型</th>
              <th style="width: 164px">生成规则</th>
              <th>规则参数 (区间 / 枚举 / 正则 / 外键)</th>
              <th style="width: 82px">空值率 %</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="loadingMeta">
              <td colspan="5" class="mock-empty-cell">正在读取目标表字段与外键元数据...</td>
            </tr>
            <tr v-else-if="ruleRows.length === 0">
              <td colspan="5" class="mock-empty-cell">请选择数据表以配置仿真造数规则</td>
            </tr>
            <tr v-for="row in ruleRows" :key="row.columnName" :class="{ disabled: !row.enabled }">
              <td style="text-align: center">
                <input v-model="row.enabled" type="checkbox" />
              </td>
              <td>
                <div class="mock-col-name">
                  <span class="mono">{{ row.columnName }}</span>
                  <span v-if="row.isPrimaryKey" class="mock-pk-tag">PK</span>
                </div>
                <div class="mock-col-type">{{ row.dataType }}</div>
              </td>
              <td>
                <select
                  :value="row.generator"
                  class="field mock-compact-field"
                  :disabled="!row.enabled"
                  @change="onGeneratorKindChange(row, ($event.target as HTMLSelectElement).value as MockDataGeneratorKind)"
                >
                  <option v-for="opt in MOCK_GENERATOR_OPTIONS" :key="opt.value" :value="opt.value">
                    {{ opt.label }}
                  </option>
                </select>
              </td>
              <td>
                <div v-if="row.generator === 'int_range' || row.generator === 'decimal_range'" class="mock-param-inline">
                  <span>最小</span>
                  <input v-model.number="row.min" type="number" class="field mock-compact-field" style="width: 84px" :disabled="!row.enabled" />
                  <span>最大</span>
                  <input v-model.number="row.max" type="number" class="field mock-compact-field" style="width: 84px" :disabled="!row.enabled" />
                </div>
                <div v-else-if="row.generator === 'sequence'" class="mock-param-inline">
                  <span>起始值</span>
                  <input v-model.number="row.min" type="number" class="field mock-compact-field" style="width: 100px" :disabled="!row.enabled" />
                </div>
                <div v-else-if="row.generator === 'enum_list'" class="mock-param-inline">
                  <input
                    v-model="row.optionsText"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 100%"
                    placeholder="逗号分隔枚举值，如 ACTIVE, PENDING, CLOSED"
                    :disabled="!row.enabled"
                  />
                </div>
                <div v-else-if="row.generator === 'date_range' || row.generator === 'datetime_range'" class="mock-param-inline">
                  <input
                    v-model="row.pattern"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 100%"
                    placeholder="2024-01-01..2026-12-31"
                    :disabled="!row.enabled"
                  />
                </div>
                <div v-else-if="row.generator === 'regex_simple'" class="mock-param-inline">
                  <input
                    v-model="row.pattern"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 100%"
                    placeholder="如 ORD-[0-9]{6} 或 (VIP|PRO)-[A-Z]{3}"
                    :disabled="!row.enabled"
                  />
                </div>
                <div v-else-if="row.generator === 'fixed'" class="mock-param-inline">
                  <input
                    v-model="row.pattern"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 100%"
                    placeholder="输入固定写入内容"
                    :disabled="!row.enabled"
                  />
                </div>
                <div v-else-if="row.generator === 'fk_sample'" class="mock-param-inline">
                  <input
                    v-model="row.fkTable"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 120px"
                    placeholder="父表名"
                    :disabled="!row.enabled"
                  />
                  <span>.</span>
                  <input
                    v-model="row.fkColumn"
                    type="text"
                    class="field mock-compact-field"
                    style="width: 100px"
                    placeholder="父表列"
                    :disabled="!row.enabled"
                  />
                  <span v-if="fkSamplePool[row.columnName]?.length" class="mock-fk-badge">
                    已采样 {{ fkSamplePool[row.columnName].length }} 值
                  </span>
                </div>
                <span v-else class="mock-hint">
                  {{ MOCK_GENERATOR_OPTIONS.find((o) => o.value === row.generator)?.hint }}
                </span>
              </td>
              <td>
                <input
                  v-model.number="row.nullRatePct"
                  type="number"
                  min="0"
                  max="100"
                  class="field mock-compact-field"
                  style="width: 64px"
                  :disabled="!row.enabled || row.isPrimaryKey || row.generator === 'null'"
                />
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- Live 20-Row Local Preview -->
      <div class="mock-section-head" style="margin-top: 12px">
        <div style="display: flex; align-items: center; gap: 8px">
          <strong>实时仿真预览 (前 20 行本地预览)</strong>
          <span class="mock-hint">写入前可直观核查数据分布与空值比例</span>
        </div>
        <button class="btn btn-sm" type="button" :disabled="previewRows.length === 0" @click="previewSeed += 1">
          换一批预览数据
        </button>
      </div>

      <div class="mock-preview-wrap">
        <table class="designer-table mock-preview-table">
          <thead>
            <tr>
              <th style="width: 38px">#</th>
              <th v-for="col in previewColumns" :key="col">{{ col }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(r, idx) in previewRows" :key="idx">
              <td class="mock-row-num">{{ idx + 1 }}</td>
              <td v-for="col in previewColumns" :key="col" class="mono">
                <span v-if="r[col] === null || r[col] === undefined" class="mock-null-pill">NULL</span>
                <span v-else>{{ formatCellPreview(r[col]) }}</span>
              </td>
            </tr>
            <tr v-if="previewRows.length === 0">
              <td :colspan="Math.max(1, previewColumns.length + 1)" class="mock-empty-cell">
                暂无预览行
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- Batch Settings & PROD Guard -->
      <div class="mock-config-bar">
        <div class="mock-param-inline" style="flex-wrap: wrap">
          <label class="mock-inline-label">生成行数 (10 ~ 100,000)</label>
          <input
            v-model.number="rowCount"
            type="number"
            min="10"
            max="100000"
            class="field mock-compact-field"
            style="width: 108px"
            @blur="clampRowCount"
          />
          <button
            v-for="preset in ROW_COUNT_PRESETS"
            :key="preset"
            type="button"
            class="commercial-chip"
            :class="{ active: rowCount === preset }"
            @click="rowCount = preset"
          >
            {{ preset.toLocaleString() }}
          </button>
        </div>
        <div class="mock-param-inline">
          <label class="mock-inline-label">每批 INSERT 行数</label>
          <select v-model.number="batchSize" class="field mock-compact-field" style="width: 84px">
            <option :value="50">50</option>
            <option :value="200">200</option>
            <option :value="500">500</option>
            <option :value="1000">1000</option>
          </select>
        </div>
      </div>

      <div v-if="isProdTarget" class="mock-prod-alert">
        <div class="mock-prod-alert-title">
          ⚠ 生产环境写入强提醒：当前连接「{{ selectedProfile?.name }}」标记为 PROD，写入仿真数据可能污染线上业务！
        </div>
        <div class="mock-prod-confirm-row">
          <label class="commercial-check" style="color: var(--prod); font-weight: 600">
            <input v-model="prodConfirmChecked" type="checkbox" />
            <span>我已知晓风险并确认向生产表写入 {{ rowCount.toLocaleString() }} 行测试数据</span>
          </label>
          <input
            v-model="prodConfirmTableInput"
            type="text"
            class="field mock-compact-field"
            style="width: 210px"
            :placeholder="`请输入表名 ${selectedTableName} 以解锁`"
          />
        </div>
      </div>

      <div v-if="lastResult" class="mock-result-banner">
        <div>
          <strong>写入完成：</strong>成功写入 <b>{{ lastResult.insertedRows.toLocaleString() }}</b> 行，
          失败批次 <b>{{ lastResult.failedBatches }}</b>，耗时 <b>{{ lastResult.durationMs }} ms</b>
        </div>
        <div v-if="lastResult.warnings.length > 0" class="mock-warnings">
          <div v-for="(w, i) in lastResult.warnings" :key="i">⚠ {{ w }}</div>
        </div>
      </div>

      <div class="modal-footer" style="margin-top: 12px">
        <button
          class="btn btn-sm"
          type="button"
          :disabled="previewRows.length === 0"
          @click="sendSampleSqlToEditor"
        >
          发送预览 SQL 到编辑器
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn btn-sm" type="button" :disabled="running" @click="emit('close')">
            关闭
          </button>
          <button
            class="btn btn-sm btn-primary"
            type="button"
            :disabled="
              running ||
              busy ||
              isReadOnlyTarget ||
              !selectedTableName ||
              activeDtoRules.length === 0 ||
              !prodGuardSatisfied
            "
            @click="runMockBatchInsert"
          >
            {{ running ? '批量写入中...' : `批量写入 ${rowCount.toLocaleString()} 行` }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mock-modal-card {
  width: min(1080px, 96vw);
  max-height: 92dvh;
  display: flex;
  flex-direction: column;
}

.mock-title-group {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.mock-target-bar {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
}

.mock-picker-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 170px;
  flex: 1;
}

.mock-picker-item label {
  font-size: 11px;
  color: var(--text-muted);
  font-weight: 600;
}

.mock-picker-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.mock-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 12px;
}

.mock-hint {
  font-size: 11px;
  color: var(--text-muted);
}

.mock-rules-wrap {
  max-height: 240px;
  overflow: auto;
  border: 1px solid var(--border-control);
  border-radius: 8px;
  background: var(--bg-editor);
}

.mock-rules-table tr.disabled {
  opacity: 0.45;
}

.mock-col-name {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 600;
}

.mock-col-type {
  font-size: 10.5px;
  color: var(--text-muted);
  font-family: var(--font-mono);
}

.mock-pk-tag {
  font-size: 9.5px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--test-bg);
  color: var(--test);
  font-weight: 700;
}

.mock-fk-badge {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 10px;
  background: var(--dev-bg);
  color: var(--dev);
  white-space: nowrap;
}

.mock-compact-field {
  padding: 3px 7px;
  font-size: 12px;
  height: 26px;
}

.mock-param-inline {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.mock-inline-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}

.mock-preview-wrap {
  max-height: 195px;
  overflow: auto;
  border: 1px solid var(--border-control);
  border-radius: 8px;
  background: var(--bg-editor);
}

.mock-preview-table td,
.mock-preview-table th {
  font-size: 11.5px;
  white-space: nowrap;
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
}

.mock-row-num {
  color: var(--text-muted);
  text-align: center;
  font-variant-numeric: tabular-nums;
}

.mock-null-pill {
  font-size: 10px;
  padding: 0 5px;
  border-radius: 3px;
  background: var(--bg-control);
  color: var(--text-muted);
  font-style: italic;
}

.mock-empty-cell {
  text-align: center;
  padding: 20px !important;
  color: var(--text-muted);
}

.mock-config-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--bg-editor);
  border: 1px solid var(--border-subtle);
}

.mock-prod-alert {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--prod);
  background: var(--prod-bg);
}

.mock-prod-alert-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--prod);
  margin-bottom: 8px;
}

.mock-prod-confirm-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.mock-result-banner {
  margin-top: 10px;
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--dev-bg);
  color: var(--dev);
  font-size: 12px;
}

.mock-warnings {
  margin-top: 5px;
  color: var(--test);
  font-size: 11.5px;
}

.mono {
  font-family: var(--font-mono);
}
</style>
