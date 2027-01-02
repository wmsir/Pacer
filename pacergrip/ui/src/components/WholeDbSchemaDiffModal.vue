<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  isNativeRuntime,
  listDatabases,
  wholeDbSchemaDiff,
  type ColumnMeta,
  type ConnectionProfile,
  type DatabaseMeta,
  type ForeignKeyMeta,
  type IndexMeta,
  type TableMeta,
  type TableSchemaDiffSummaryDto,
  type WholeDbSchemaDiffResultDto,
} from '../api/ipc';
import {
  getEngineDisplayName,
  isConnectionProfileReadOnly,
  isRedisEngineKey,
} from '../utils/sqlTools';
import {
  buildLocalWholeDbDiffPreview,
  splitDdlStatements,
  type LocalDiffTableInput,
} from '../utils/erdForwardDdl';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey?: Record<string, TableMeta[]>;
  columnsByKey?: Record<string, ColumnMeta[]>;
  indexesByKey?: Record<string, IndexMeta[]>;
  foreignKeysByKey?: Record<string, ForeignKeyMeta[]>;
  initialSourceProfileId?: string;
  initialSourceDb?: string;
  initialTargetProfileId?: string;
  initialTargetDb?: string;
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (
    e: 'run-statements',
    statements: string[],
    label: string,
    profileId: string,
    dbName: string,
    refreshDb?: boolean,
  ): void;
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
const sourceProfileId = ref('');
const sourceDb = ref('');
const targetProfileId = ref('');
const targetDb = ref('');
const includeIndexes = ref(true);
const includeForeignKeys = ref(true);

const loading = ref(false);
const errorMsg = ref('');
const previewModeNotice = ref('');
const diffResult = ref<WholeDbSchemaDiffResultDto | null>(null);
const selectedTableName = ref('');
const treeFilter = ref('');
const checkedTables = reactive<Record<string, boolean>>({});
const collapsedGroups = reactive<Record<string, boolean>>({
  only_source: false,
  different: false,
  only_target: false,
  identical: true,
});

// PROD safety guard
const prodAckChecked = ref(false);
const prodDbConfirmInput = ref('');

const sourceProfile = computed(
  () => sqlConnections.value.find((c) => c.id === sourceProfileId.value) ?? null,
);
const targetProfile = computed(
  () => sqlConnections.value.find((c) => c.id === targetProfileId.value) ?? null,
);
const targetIsProd = computed(() => targetProfile.value?.env === 'PROD');
const targetIsReadOnly = computed(() => isConnectionProfileReadOnly(targetProfile.value));

const sourceDbs = computed(() => {
  if (!sourceProfileId.value) return [];
  return props.databasesByProfile[sourceProfileId.value] ?? localDbs[sourceProfileId.value] ?? [];
});

const targetDbs = computed(() => {
  if (!targetProfileId.value) return [];
  return props.databasesByProfile[targetProfileId.value] ?? localDbs[targetProfileId.value] ?? [];
});

async function ensureDbsLoaded(profileId: string): Promise<DatabaseMeta[]> {
  if (!profileId) return [];
  if (props.databasesByProfile[profileId]?.length) return props.databasesByProfile[profileId];
  if (localDbs[profileId]?.length) return localDbs[profileId];
  if (!isNativeRuntime()) return [];
  try {
    const dbs = await listDatabases(profileId);
    localDbs[profileId] = dbs;
    return dbs;
  } catch (err) {
    errorMsg.value = `加载数据库列表失败：${String(err)}`;
    return [];
  }
}

async function onSideProfileChange(side: 'source' | 'target') {
  errorMsg.value = '';
  const pid = side === 'source' ? sourceProfileId.value : targetProfileId.value;
  const dbs = await ensureDbsLoaded(pid);
  const firstNonSys = dbs.find((d) => !d.isSystem)?.name ?? dbs[0]?.name ?? '';
  if (side === 'source') {
    if (!dbs.some((d) => d.name === sourceDb.value)) sourceDb.value = firstNonSys;
  } else {
    if (!dbs.some((d) => d.name === targetDb.value)) {
      targetDb.value =
        dbs.find((d) => d.name === sourceDb.value)?.name ?? firstNonSys;
    }
    prodAckChecked.value = false;
    prodDbConfirmInput.value = '';
  }
}

function swapSides() {
  const sp = sourceProfileId.value;
  const sd = sourceDb.value;
  sourceProfileId.value = targetProfileId.value;
  sourceDb.value = targetDb.value;
  targetProfileId.value = sp;
  targetDb.value = sd;
  prodAckChecked.value = false;
  prodDbConfirmInput.value = '';
}

function collectCachedTablesForSide(profileId: string, dbName: string): LocalDiffTableInput[] {
  const key = `${profileId}:${dbName}`;
  const tbls = props.tablesByKey?.[key] ?? [];
  return tbls.map((t) => {
    const tk = `${profileId}:${dbName}:${t.name}`;
    return {
      name: t.name,
      comment: t.comment,
      columns: props.columnsByKey?.[tk] ?? [],
      indexes: props.indexesByKey?.[tk] ?? [],
      foreignKeys: props.foreignKeysByKey?.[tk] ?? [],
    };
  });
}

function buildDemoFallbackResult(): WholeDbSchemaDiffResultDto {
  const srcSample: LocalDiffTableInput[] = [
    {
      name: 'customers',
      comment: '客户主表',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'customer_no', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
        { name: 'phone', dataType: 'VARCHAR(32)', nullable: true, isPrimaryKey: false },
        { name: 'vip_level', dataType: 'TINYINT', nullable: false, isPrimaryKey: false, defaultValue: '0' },
      ],
      indexes: [{ name: 'uk_customer_no', unique: true, columns: ['customer_no'] }],
    },
    {
      name: 'orders',
      comment: '业务订单表',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'customer_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
        { name: 'order_no', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
        { name: 'amount', dataType: 'DECIMAL(18,2)', nullable: false, isPrimaryKey: false, defaultValue: '0.00' },
      ],
      indexes: [{ name: 'idx_orders_customer', unique: false, columns: ['customer_id'] }],
      foreignKeys: [
        {
          name: 'fk_orders_customer',
          columnName: 'customer_id',
          referencedTable: 'customers',
          referencedColumn: 'id',
          onDelete: 'RESTRICT',
          onUpdate: 'CASCADE',
        },
      ],
    },
    {
      name: 'order_audit_log',
      comment: '订单变更审计表',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'order_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
        { name: 'action', dataType: 'VARCHAR(32)', nullable: false, isPrimaryKey: false },
      ],
      foreignKeys: [
        {
          name: 'fk_audit_order',
          columnName: 'order_id',
          referencedTable: 'orders',
          referencedColumn: 'id',
        },
      ],
    },
  ];
  const tgtSample: LocalDiffTableInput[] = [
    {
      name: 'customers',
      comment: '客户主表',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'customer_no', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
        { name: 'phone', dataType: 'VARCHAR(20)', nullable: true, isPrimaryKey: false },
      ],
      indexes: [],
    },
    {
      name: 'orders',
      comment: '业务订单表',
      columns: [
        { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
        { name: 'customer_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
        { name: 'order_no', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
        { name: 'amount', dataType: 'DECIMAL(18,2)', nullable: false, isPrimaryKey: false, defaultValue: '0.00' },
      ],
      indexes: [{ name: 'idx_orders_customer', unique: false, columns: ['customer_id'] }],
      foreignKeys: [
        {
          name: 'fk_orders_customer',
          columnName: 'customer_id',
          referencedTable: 'customers',
          referencedColumn: 'id',
        },
      ],
    },
    {
      name: 'legacy_temp_import',
      comment: '历史临时表',
      columns: [{ name: 'id', dataType: 'INT', nullable: false, isPrimaryKey: true }],
    },
  ];
  return buildLocalWholeDbDiffPreview({
    sourceDb: sourceDb.value || 'source_db',
    targetDb: targetDb.value || 'target_db',
    sourceTables: srcSample,
    targetTables: tgtSample,
    targetEngineKey: engineKeyOf(targetProfile.value),
    includeIndexes: includeIndexes.value,
    includeForeignKeys: includeForeignKeys.value,
  });
}

function applyDiffResult(res: WholeDbSchemaDiffResultDto) {
  diffResult.value = res;
  for (const k of Object.keys(checkedTables)) delete checkedTables[k];
  for (const t of res.tables) {
    // Check actionable non-destructive items by default (only_source & different)
    checkedTables[t.tableName] = t.status === 'only_source' || t.status === 'different';
  }
  const firstInteresting =
    res.tables.find((t) => t.status === 'only_source' || t.status === 'different') ??
    res.tables[0];
  selectedTableName.value = firstInteresting?.tableName ?? '';
}

async function runWholeDbCompare() {
  errorMsg.value = '';
  previewModeNotice.value = '';
  prodAckChecked.value = false;
  prodDbConfirmInput.value = '';

  if (!sourceProfileId.value || !targetProfileId.value) {
    errorMsg.value = '请先选择源数据源与目标数据源。';
    return;
  }
  if (!sourceDb.value || !targetDb.value) {
    if (!isNativeRuntime()) {
      previewModeNotice.value =
        '当前处于纯浏览器预览模式，已使用离线示例结构演示整库拓扑对比与同步 DDL 生成。';
      applyDiffResult(buildDemoFallbackResult());
      return;
    }
    errorMsg.value = '请先选择源数据库与目标数据库。';
    return;
  }

  loading.value = true;
  try {
    if (isNativeRuntime()) {
      const res = await wholeDbSchemaDiff({
        sourceProfileId: sourceProfileId.value,
        sourceDb: sourceDb.value,
        targetProfileId: targetProfileId.value,
        targetDb: targetDb.value,
        includeIndexes: includeIndexes.value,
        includeForeignKeys: includeForeignKeys.value,
      });
      applyDiffResult(res);
    } else {
      const cachedSrc = collectCachedTablesForSide(sourceProfileId.value, sourceDb.value);
      const cachedTgt = collectCachedTablesForSide(targetProfileId.value, targetDb.value);
      if (cachedSrc.length > 0 || cachedTgt.length > 0) {
        previewModeNotice.value =
          '当前为非桌面运行环境，已基于已缓存的元数据生成本地结构对比预览（连接桌面端可执行全库实时元数据深度对比）。';
        applyDiffResult(
          buildLocalWholeDbDiffPreview({
            sourceDb: sourceDb.value,
            targetDb: targetDb.value,
            sourceTables: cachedSrc,
            targetTables: cachedTgt,
            targetEngineKey: engineKeyOf(targetProfile.value),
            includeIndexes: includeIndexes.value,
            includeForeignKeys: includeForeignKeys.value,
          }),
        );
      } else {
        previewModeNotice.value =
          '当前为纯浏览器预览视图，已载入示例库结构以展示整库分组对比与外键拓扑排序同步向导。';
        applyDiffResult(buildDemoFallbackResult());
      }
    }
  } catch (err) {
    errorMsg.value = `整库结构对比失败：${String(err)}`;
  } finally {
    loading.value = false;
  }
}

interface DiffGroupMeta {
  key: TableSchemaDiffSummaryDto['status'];
  label: string;
  badgeClass: string;
}

const GROUPS: DiffGroupMeta[] = [
  { key: 'only_source', label: '仅源库（需建表）', badgeClass: 'pill-dev' },
  { key: 'different', label: '结构差异（需 ALTER）', badgeClass: 'pill-test' },
  { key: 'only_target', label: '仅目标库', badgeClass: 'pill-prod' },
  { key: 'identical', label: '完全一致', badgeClass: 'pill-neutral' },
];

const tablesByStatus = computed(() => {
  const q = treeFilter.value.trim().toLowerCase();
  const map: Record<TableSchemaDiffSummaryDto['status'], TableSchemaDiffSummaryDto[]> = {
    only_source: [],
    different: [],
    only_target: [],
    identical: [],
  };
  for (const t of diffResult.value?.tables ?? []) {
    if (q && !t.tableName.toLowerCase().includes(q)) continue;
    map[t.status].push(t);
  }
  return map;
});

const activeTableDiff = computed(
  () =>
    diffResult.value?.tables.find((t) => t.tableName === selectedTableName.value) ?? null,
);

function setGroupChecked(status: TableSchemaDiffSummaryDto['status'], val: boolean) {
  for (const t of tablesByStatus.value[status]) {
    checkedTables[t.tableName] = val;
  }
}

function selectAllActionable(includeOnlyTarget = false) {
  for (const t of diffResult.value?.tables ?? []) {
    checkedTables[t.tableName] =
      t.status === 'only_source' ||
      t.status === 'different' ||
      (includeOnlyTarget && t.status === 'only_target');
  }
}

function clearAllSelection() {
  for (const t of diffResult.value?.tables ?? []) {
    checkedTables[t.tableName] = false;
  }
}

const checkedTableCount = computed(
  () =>
    (diffResult.value?.tables ?? []).filter(
      (t) => checkedTables[t.tableName] && t.syncStatements.length > 0,
    ).length,
);

/**
 * Computes the complete topologically ordered sync DDL for the currently checked tables.
 * Preserves server-computed `orderedSyncStatements` order when all actionable tables are selected,
 * or preserves table topological order from `diffResult.tables` for custom table subsets.
 */
const selectedSyncStatements = computed<string[]>(() => {
  const res = diffResult.value;
  if (!res) return [];
  const actionable = res.tables.filter((t) => t.syncStatements.length > 0);
  const checked = actionable.filter((t) => checkedTables[t.tableName]);
  if (checked.length === 0) return [];
  if (checked.length === actionable.length && res.orderedSyncStatements.length > 0) {
    return res.orderedSyncStatements;
  }
  const stmts: string[] = [];
  for (const tbl of checked) {
    stmts.push(`-- [${tbl.status.toUpperCase()}] ${tbl.tableName}`);
    stmts.push(...tbl.syncStatements);
  }
  return stmts;
});

const executableStatements = computed(() =>
  selectedSyncStatements.value
    .flatMap((s) => splitDdlStatements(s))
    .filter((s) => {
      const stripped = s.replace(/--[^\n]*/g, '').trim();
      return stripped.length > 0;
    }),
);

const syncDdlPreview = computed(() => {
  if (!diffResult.value) return '';
  if (selectedSyncStatements.value.length === 0) {
    return '-- 请在左侧勾选需要同步的数据表（仅源库 / 结构差异 / 仅目标库）以预览同步 DDL。';
  }
  return selectedSyncStatements.value.join('\n\n');
});

const canExecuteSync = computed(() => {
  if (props.busy || executableStatements.value.length === 0) return false;
  if (!targetProfile.value || targetIsReadOnly.value) return false;
  if (targetIsProd.value) {
    return (
      prodAckChecked.value &&
      prodDbConfirmInput.value.trim() === (targetDb.value || '').trim()
    );
  }
  return true;
});

async function copySyncDdl() {
  if (selectedSyncStatements.value.length === 0) return;
  try {
    await navigator.clipboard.writeText(syncDdlPreview.value);
    emit('notify', `已复制 ${checkedTableCount.value} 张表的整库同步 DDL`);
  } catch {
    emit('notify', '复制同步 DDL 失败');
  }
}

function sendSyncToEditor() {
  if (selectedSyncStatements.value.length === 0) return;
  const header = `-- 整库结构同步：${sourceDb.value} -> ${targetDb.value}（已勾选 ${checkedTableCount.value} 张表）\n`;
  emit('send-sql-to-editor', `${header}${syncDdlPreview.value}\n`, targetProfileId.value, targetDb.value);
  emit('close');
}

function executeSyncDdl() {
  if (!canExecuteSync.value || !targetProfile.value) return;
  emit(
    'run-statements',
    executableStatements.value,
    `整库结构同步 ${sourceDb.value} -> ${targetDb.value}`,
    targetProfile.value.id,
    targetDb.value,
    true,
  );
  emit('close');
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    errorMsg.value = '';
    previewModeNotice.value = '';
    diffResult.value = null;
    prodAckChecked.value = false;
    prodDbConfirmInput.value = '';

    const defaultSrc = props.initialSourceProfileId || sqlConnections.value[0]?.id || '';
    const defaultTgt =
      props.initialTargetProfileId ||
      sqlConnections.value.find((c) => c.id !== defaultSrc)?.id ||
      defaultSrc;

    sourceProfileId.value = defaultSrc;
    sourceDb.value = props.initialSourceDb || '';
    targetProfileId.value = defaultTgt;
    targetDb.value = props.initialTargetDb || '';

    await onSideProfileChange('source');
    await onSideProfileChange('target');
  },
);
</script>

<template>
  <div
    v-if="visible"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div :class="docked ? 'studio-docked-card wdiff-modal' : 'modal-card wdiff-modal'">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 8px">
          <span>整库多表结构对比与一键同步向导</span>
          <span v-if="targetProfile" class="pill pill-neutral">
            目标方言：{{ getEngineDisplayName(engineKeyOf(targetProfile)) }}
          </span>
          <span v-if="targetIsProd" class="pill pill-prod">PROD 生产目标</span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <!-- Source & Target Selector Bar -->
      <div class="wdiff-top-grid">
        <div class="diff-side-box">
          <div class="wdiff-side-title" style="color: var(--dev)">
            源数据库（基准期望结构）
          </div>
          <div class="wdiff-side-controls">
            <select
              v-model="sourceProfileId"
              class="field"
              style="flex: 1"
              @change="onSideProfileChange('source')"
            >
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ c.env }})
              </option>
            </select>
            <select v-model="sourceDb" class="field" style="width: 150px">
              <option v-for="d in sourceDbs" :key="d.name" :value="d.name">
                {{ d.name }}
              </option>
            </select>
          </div>
        </div>

        <div class="wdiff-swap-col">
          <button
            type="button"
            class="btn btn-sm"
            title="互换源库与目标库"
            @click="swapSides"
          >
            ⇄
          </button>
        </div>

        <div class="diff-side-box">
          <div class="wdiff-side-title" style="color: var(--test)">
            目标数据库（待同步变更）
          </div>
          <div class="wdiff-side-controls">
            <select
              v-model="targetProfileId"
              class="field"
              style="flex: 1"
              @change="onSideProfileChange('target')"
            >
              <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
                {{ c.name }} ({{ c.env }})
              </option>
            </select>
            <select v-model="targetDb" class="field" style="width: 150px">
              <option v-for="d in targetDbs" :key="d.name" :value="d.name">
                {{ d.name }}
              </option>
            </select>
          </div>
        </div>
      </div>

      <!-- Options & Compare Trigger -->
      <div class="wdiff-action-bar">
        <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
          <label class="wdiff-check-label">
            <input v-model="includeIndexes" type="checkbox" /> 对比索引变更
          </label>
          <label class="wdiff-check-label">
            <input v-model="includeForeignKeys" type="checkbox" /> 对比外键并按依赖拓扑排序
          </label>
        </div>
        <button
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="loading"
          @click="runWholeDbCompare"
        >
          {{ loading ? '正在分析整库结构...' : '开始整库对比' }}
        </button>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 8px">
        {{ errorMsg }}
      </div>
      <div v-if="previewModeNotice" class="diff-warning-box">
        {{ previewModeNotice }}
      </div>

      <!-- Summary Pills -->
      <div v-if="diffResult" class="wdiff-summary-row">
        <span class="pill pill-neutral">总计 {{ diffResult.totalTables }} 张表</span>
        <span class="pill pill-dev">仅源库 +{{ diffResult.onlySourceCount }}</span>
        <span class="pill pill-test">结构差异 ~{{ diffResult.differentCount }}</span>
        <span class="pill pill-prod">仅目标库 -{{ diffResult.onlyTargetCount }}</span>
        <span class="pill pill-neutral">完全一致 ={{ diffResult.identicalCount }}</span>
        <span style="margin-left: auto; font-size: 11px; color: var(--text-secondary)">
          已勾选同步 {{ checkedTableCount }} 张表 · 共 {{ executableStatements.length }} 条可执行语句
        </span>
      </div>

      <div v-if="diffResult && diffResult.warnings.length > 0" class="diff-warning-box">
        <div v-for="(w, wi) in diffResult.warnings" :key="wi">{{ w }}</div>
      </div>

      <!-- Main Split Pane -->
      <div v-if="diffResult" class="wdiff-split">
        <!-- Left Grouped Tree -->
        <div class="wdiff-tree-pane">
          <div class="wdiff-tree-toolbar">
            <input
              v-model="treeFilter"
              class="field"
              style="flex: 1; padding: 3px 7px; font-size: 11.5px"
              placeholder="筛选表名..."
            />
            <button type="button" class="cell-inline-btn" @click="selectAllActionable(false)">
              选差异
            </button>
            <button type="button" class="cell-inline-btn" @click="clearAllSelection">
              清空
            </button>
          </div>

          <div class="wdiff-tree-scroll">
            <div v-for="grp in GROUPS" :key="grp.key" class="wdiff-group">
              <div
                class="wdiff-group-header"
                @click="collapsedGroups[grp.key] = !collapsedGroups[grp.key]"
              >
                <span class="wdiff-chevron">{{ collapsedGroups[grp.key] ? '›' : '▾' }}</span>
                <span class="wdiff-group-title">{{ grp.label }}</span>
                <span class="pill" :class="grp.badgeClass" style="font-size: 10px">
                  {{ tablesByStatus[grp.key].length }}
                </span>
                <span
                  v-if="grp.key !== 'identical' && tablesByStatus[grp.key].length > 0"
                  class="wdiff-group-ops"
                  @click.stop
                >
                  <button
                    type="button"
                    class="cell-inline-btn"
                    @click="setGroupChecked(grp.key, true)"
                  >
                    全选
                  </button>
                  <button
                    type="button"
                    class="cell-inline-btn"
                    @click="setGroupChecked(grp.key, false)"
                  >
                    取消
                  </button>
                </span>
              </div>

              <div v-if="!collapsedGroups[grp.key]">
                <div
                  v-if="tablesByStatus[grp.key].length === 0"
                  class="wdiff-empty-group"
                >
                  无匹配数据表
                </div>
                <div
                  v-for="tbl in tablesByStatus[grp.key]"
                  :key="tbl.tableName"
                  class="wdiff-table-row"
                  :class="{ active: selectedTableName === tbl.tableName }"
                  @click="selectedTableName = tbl.tableName"
                >
                  <input
                    v-if="grp.key !== 'identical'"
                    v-model="checkedTables[tbl.tableName]"
                    type="checkbox"
                    @click.stop
                  />
                  <span v-else class="wdiff-eq-dot">=</span>
                  <span class="wdiff-table-name" :title="tbl.tableName">{{ tbl.tableName }}</span>
                  <span class="wdiff-table-stat">
                    <template v-if="tbl.status === 'only_source'">
                      +{{ tbl.addedColumns.length }}列
                    </template>
                    <template v-else-if="tbl.status === 'only_target'">
                      DROP
                    </template>
                    <template v-else-if="tbl.status === 'different'">
                      +{{ tbl.addedColumns.length }}/~{{ tbl.modifiedColumns.length }}/-{{ tbl.removedColumns.length }}
                    </template>
                  </span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Right Detail & Complete Sync DDL -->
        <div class="wdiff-detail-pane">
          <div v-if="activeTableDiff" class="wdiff-table-detail">
            <div class="wdiff-detail-header">
              <span style="font-family: var(--font-mono); font-weight: 700">
                {{ activeTableDiff.tableName }}
              </span>
              <span
                class="pill"
                :class="
                  activeTableDiff.status === 'only_source'
                    ? 'pill-dev'
                    : activeTableDiff.status === 'different'
                      ? 'pill-test'
                      : activeTableDiff.status === 'only_target'
                        ? 'pill-prod'
                        : 'pill-neutral'
                "
              >
                {{
                  activeTableDiff.status === 'only_source'
                    ? '仅源库（新建表）'
                    : activeTableDiff.status === 'different'
                      ? '结构差异（ALTER）'
                      : activeTableDiff.status === 'only_target'
                        ? '仅目标库（目标多余）'
                        : '完全一致'
                }}
              </span>
            </div>

            <div class="wdiff-change-grid">
              <div class="wdiff-change-card">
                <div class="wdiff-change-label" style="color: var(--dev)">
                  新增字段 ({{ activeTableDiff.addedColumns.length }})
                </div>
                <div v-if="activeTableDiff.addedColumns.length === 0" class="wdiff-muted">无</div>
                <div v-for="c in activeTableDiff.addedColumns" :key="`a-${c}`" class="wdiff-chip add">
                  + {{ c }}
                </div>
              </div>

              <div class="wdiff-change-card">
                <div class="wdiff-change-label" style="color: var(--test)">
                  修改字段 ({{ activeTableDiff.modifiedColumns.length }})
                </div>
                <div v-if="activeTableDiff.modifiedColumns.length === 0" class="wdiff-muted">无</div>
                <div v-for="c in activeTableDiff.modifiedColumns" :key="`m-${c}`" class="wdiff-chip mod">
                  ~ {{ c }}
                </div>
              </div>

              <div class="wdiff-change-card">
                <div class="wdiff-change-label" style="color: var(--prod)">
                  删除字段 ({{ activeTableDiff.removedColumns.length }})
                </div>
                <div v-if="activeTableDiff.removedColumns.length === 0" class="wdiff-muted">无</div>
                <div v-for="c in activeTableDiff.removedColumns" :key="`r-${c}`" class="wdiff-chip del">
                  - {{ c }}
                </div>
              </div>

              <div class="wdiff-change-card">
                <div class="wdiff-change-label">
                  索引 & 外键变更 ({{ activeTableDiff.indexChanges.length + activeTableDiff.fkChanges.length }})
                </div>
                <div
                  v-if="activeTableDiff.indexChanges.length === 0 && activeTableDiff.fkChanges.length === 0"
                  class="wdiff-muted"
                >
                  无
                </div>
                <div v-for="ic in activeTableDiff.indexChanges" :key="`i-${ic}`" class="wdiff-chip">
                  [IDX] {{ ic }}
                </div>
                <div v-for="fc in activeTableDiff.fkChanges" :key="`f-${fc}`" class="wdiff-chip">
                  [FK] {{ fc }}
                </div>
              </div>
            </div>
          </div>

          <!-- Full Topologically Ordered Sync DDL -->
          <div class="wdiff-ddl-section">
            <div class="wdiff-ddl-header">
              <span>完整同步 DDL 预览（已按外键依赖拓扑排序）</span>
              <span style="font-size: 11px; color: var(--text-secondary)">
                已选 {{ checkedTableCount }} 张表
              </span>
            </div>
            <pre class="code-viewer wdiff-ddl-viewer">{{ syncDdlPreview }}</pre>
          </div>
        </div>
      </div>

      <div v-else class="wdiff-placeholder">
        选择源数据库与目标数据库后，点击「开始整库对比」，自动识别新建表、字段/索引/外键差异并按外键依赖拓扑顺序生成同步 DDL。
      </div>

      <!-- PROD Environment Strong Confirmation Banner -->
      <div
        v-if="diffResult && targetIsProd && executableStatements.length > 0"
        class="wdiff-prod-guard"
      >
        <div style="font-weight: 700; margin-bottom: 4px">
          高危生产环境确认：目标数据源「{{ targetProfile?.name }}」标记为 PROD，直接执行结构同步将修改生产表结构！
        </div>
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <label class="wdiff-check-label">
            <input v-model="prodAckChecked" type="checkbox" />
            我已逐行复核全部 DDL 并确认变更窗口与备份
          </label>
          <input
            v-model="prodDbConfirmInput"
            class="field"
            style="width: 220px; padding: 3px 8px; font-family: var(--font-mono)"
            :placeholder="`请输入目标库名 ${targetDb} 以解锁执行`"
          />
        </div>
      </div>

      <div v-if="targetIsReadOnly && diffResult" class="diff-warning-box" style="margin-top: 8px">
        目标数据源「{{ targetProfile?.name }}」当前为只读模式，仅支持复制或发送 DDL 到编辑器，已禁用直接执行。
      </div>

      <div class="wdiff-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
        <button
          type="button"
          class="btn"
          :disabled="selectedSyncStatements.length === 0"
          @click="copySyncDdl"
        >
          复制同步 DDL
        </button>
        <button
          type="button"
          class="btn"
          :disabled="selectedSyncStatements.length === 0"
          @click="sendSyncToEditor"
        >
          发送至编辑器
        </button>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="!canExecuteSync"
          @click="executeSyncDdl"
        >
          {{ targetIsProd ? '确认同步生产库' : '一键执行同步' }} ({{ executableStatements.length }})
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.wdiff-modal {
  width: min(1100px, 96vw);
  display: flex;
  flex-direction: column;
}

.wdiff-top-grid {
  display: grid;
  grid-template-columns: 1fr auto 1fr;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}

.wdiff-side-title {
  font-size: 11.5px;
  font-weight: 700;
  margin-bottom: 5px;
}

.wdiff-side-controls {
  display: flex;
  gap: 6px;
}

.wdiff-swap-col {
  display: flex;
  align-items: center;
  justify-content: center;
}

.wdiff-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}

.wdiff-check-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  cursor: pointer;
}

.wdiff-summary-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.wdiff-split {
  display: grid;
  grid-template-columns: 310px 1fr;
  gap: 10px;
  min-height: 360px;
  max-height: 56vh;
}

.wdiff-tree-pane {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  overflow: hidden;
}

.wdiff-tree-toolbar {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 6px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.wdiff-tree-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 4px 0;
}

.wdiff-group {
  margin-bottom: 2px;
}

.wdiff-group-header {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 4px 8px;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  user-select: none;
  background: var(--bg-raised);
}

.wdiff-group-header:hover {
  background: var(--bg-hover);
}

.wdiff-chevron {
  width: 12px;
  color: var(--text-secondary);
}

.wdiff-group-title {
  flex: 1;
}

.wdiff-group-ops {
  display: inline-flex;
  gap: 2px;
}

.wdiff-empty-group {
  padding: 4px 24px;
  font-size: 11px;
  color: var(--text-muted);
}

.wdiff-table-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px 4px 18px;
  font-size: 12px;
  cursor: pointer;
}

.wdiff-table-row:hover {
  background: var(--bg-hover);
}

.wdiff-table-row.active {
  background: var(--bg-selection);
  color: var(--text-on-selection);
}

.wdiff-eq-dot {
  width: 14px;
  text-align: center;
  color: var(--text-muted);
  font-family: var(--font-mono);
}

.wdiff-table-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.wdiff-table-stat {
  font-size: 10.5px;
  font-family: var(--font-mono);
  color: var(--text-secondary);
}

.wdiff-detail-pane {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
  overflow: hidden;
}

.wdiff-table-detail {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--bg-editor);
}

.wdiff-detail-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.wdiff-change-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
  max-height: 150px;
  overflow-y: auto;
}

.wdiff-change-card {
  border: 1px solid var(--border-subtle);
  border-radius: 5px;
  padding: 5px 7px;
  background: var(--bg-raised);
  font-size: 11px;
}

.wdiff-change-label {
  font-weight: 600;
  margin-bottom: 3px;
}

.wdiff-muted {
  color: var(--text-muted);
}

.wdiff-chip {
  font-family: var(--font-mono);
  font-size: 10.5px;
  padding: 1px 4px;
  border-radius: 3px;
  margin-bottom: 2px;
  word-break: break-all;
}

.wdiff-chip.add {
  background: var(--dev-bg);
  color: var(--dev);
}

.wdiff-chip.mod {
  background: var(--test-bg);
  color: var(--test);
}

.wdiff-chip.del {
  background: var(--prod-bg);
  color: var(--prod);
}

.wdiff-ddl-section {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.wdiff-ddl-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
  font-weight: 600;
  margin-bottom: 4px;
}

.wdiff-ddl-viewer {
  flex: 1;
  min-height: 150px;
  max-height: 240px;
  overflow: auto;
}

.wdiff-placeholder {
  padding: 36px 20px;
  text-align: center;
  border: 1px dashed var(--border-strong);
  border-radius: 7px;
  color: var(--text-secondary);
  font-size: 12.5px;
}

.wdiff-prod-guard {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--prod);
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
}

.wdiff-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 12px;
}
</style>
