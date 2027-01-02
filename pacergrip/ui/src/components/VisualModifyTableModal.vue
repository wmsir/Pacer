<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  generateModifyTableAlterDdl,
  type ColumnMeta,
  type ConnectionProfile,
  type ForeignKeyMeta,
  type IndexMeta,
  type VisualAlterRiskItemDto,
  type VisualCheckSpecDto,
  type VisualColumnSpecDto,
  type VisualForeignKeySpecDto,
  type VisualIndexSpecDto,
  type VisualModifyTablePlanDto,
} from '../api/ipc';
import { useI18n } from '../i18n';

const props = defineProps<{
  visible: boolean;
  profile: ConnectionProfile | null;
  dbName: string;
  tableName: string;
  tableComment?: string | null;
  columns: ColumnMeta[];
  indexes: IndexMeta[];
  foreignKeys: ForeignKeyMeta[];
  availableTables?: string[];
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'execute-alter', payload: { statements: string[]; fullSql: string; profileId: string; dbName: string; tableName: string }): void;
  (e: 'send-to-editor', payload: { sql: string; profileId: string; dbName: string }): void;
  (e: 'submit-ticket', payload: { sql: string; profileId: string; dbName: string; reason: string }): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const { t } = useI18n();

type DesignerTab = 'columns' | 'indexes' | 'fks' | 'checks' | 'partitions';

const activeTab = ref<DesignerTab>('columns');
const newTableName = ref('');
const desiredTableComment = ref('');
const partitionClause = ref('');

const originalCols = ref<VisualColumnSpecDto[]>([]);
const desiredCols = ref<VisualColumnSpecDto[]>([]);

const originalIdxs = ref<VisualIndexSpecDto[]>([]);
const desiredIdxs = ref<VisualIndexSpecDto[]>([]);

const originalFks = ref<VisualForeignKeySpecDto[]>([]);
const desiredFks = ref<VisualForeignKeySpecDto[]>([]);

const originalChecks = ref<VisualCheckSpecDto[]>([]);
const desiredChecks = ref<VisualCheckSpecDto[]>([]);

const generatingPlan = ref(false);
const remotePlan = ref<VisualModifyTablePlanDto | null>(null);

const COMMON_TYPES = [
  'BIGINT',
  'INT',
  'SMALLINT',
  'VARCHAR(64)',
  'VARCHAR(255)',
  'TEXT',
  'DECIMAL(18,2)',
  'BOOLEAN',
  'DATETIME',
  'TIMESTAMP',
  'DATE',
  'JSON',
];

const dialectKey = computed(() => {
  const raw = props.profile?.dbType || 'mysql';
  return String(raw).toLowerCase();
});

function hydrateFromProps() {
  activeTab.value = 'columns';
  newTableName.value = props.tableName || '';
  desiredTableComment.value = props.tableComment ?? '';
  partitionClause.value = '';

  const mappedCols: VisualColumnSpecDto[] = (props.columns ?? []).map((c) => ({
    originalName: c.name,
    name: c.name,
    dataType: c.dataType || 'VARCHAR(255)',
    nullable: c.nullable !== false,
    defaultValue: c.defaultValue ?? null,
    comment: c.comment ?? null,
    primaryKey: Boolean(c.isPrimaryKey),
    autoIncrement: /auto_increment|serial|identity/i.test(`${c.dataType || ''} ${c.defaultValue || ''}`),
    drop: false,
  }));
  originalCols.value = mappedCols.map((c) => ({ ...c }));
  desiredCols.value = mappedCols.map((c) => ({ ...c }));

  const mappedIdxs: VisualIndexSpecDto[] = (props.indexes ?? []).map((ix) => ({
    originalName: ix.name,
    name: ix.name,
    columns: Array.isArray(ix.columns) ? [...ix.columns] : [],
    unique: Boolean(ix.unique),
    drop: false,
  }));
  originalIdxs.value = mappedIdxs.map((ix) => ({ ...ix, columns: [...ix.columns] }));
  desiredIdxs.value = mappedIdxs.map((ix) => ({ ...ix, columns: [...ix.columns] }));

  const mappedFks: VisualForeignKeySpecDto[] = (props.foreignKeys ?? []).map((fk, i) => ({
    originalName: fk.name || `fk_${props.tableName}_${i + 1}`,
    name: fk.name || `fk_${props.tableName}_${i + 1}`,
    columns: [fk.columnName],
    refTable: fk.referencedTable,
    refColumns: [fk.referencedColumn],
    onDelete: fk.onDelete ?? 'NO ACTION',
    onUpdate: fk.onUpdate ?? 'NO ACTION',
    drop: false,
  }));
  originalFks.value = mappedFks.map((fk) => ({ ...fk, columns: [...fk.columns], refColumns: [...fk.refColumns] }));
  desiredFks.value = mappedFks.map((fk) => ({ ...fk, columns: [...fk.columns], refColumns: [...fk.refColumns] }));

  originalChecks.value = [];
  desiredChecks.value = [];
  void refreshAlterPlan();
}

watch(
  () => [props.visible, props.tableName, props.columns.length] as const,
  ([vis]) => {
    if (vis) hydrateFromProps();
  },
  { immediate: true },
);

function buildLocalFallbackPlan(): VisualModifyTablePlanDto {
  const tbl = props.tableName || 'target_table';
  const stmts: string[] = [];
  const risks: VisualAlterRiskItemDto[] = [];
  let destructiveCount = 0;

  if (newTableName.value.trim() && newTableName.value.trim() !== tbl) {
    stmts.push(`ALTER TABLE ${tbl} RENAME TO ${newTableName.value.trim()};`);
    risks.push({
      code: 'RENAME_TABLE',
      severity: 'MEDIUM',
      target: tbl,
      message: `重命名表 ${tbl} -> ${newTableName.value.trim()} 可能影响依赖视图或应用查询`,
    });
  }

  const origByName = new Map(originalCols.value.map((c) => [c.originalName || c.name, c]));
  for (const col of desiredCols.value) {
    if (!col.name.trim()) continue;
    const orig = col.originalName ? origByName.get(col.originalName) : undefined;
    if (col.drop) {
      if (orig) {
        stmts.push(`ALTER TABLE ${tbl} DROP COLUMN ${orig.name};`);
        destructiveCount += 1;
        risks.push({
          code: 'DROP_COLUMN',
          severity: 'HIGH',
          target: orig.name,
          message: `删除字段 ${orig.name} 将永久丢失该列历史数据`,
        });
      }
      continue;
    }
    if (!orig) {
      const nullSql = col.nullable ? 'NULL' : 'NOT NULL';
      const defSql = col.defaultValue ? ` DEFAULT ${col.defaultValue}` : '';
      stmts.push(`ALTER TABLE ${tbl} ADD COLUMN ${col.name.trim()} ${col.dataType} ${nullSql}${defSql};`);
      continue;
    }
    if (orig.name !== col.name.trim()) {
      stmts.push(`ALTER TABLE ${tbl} RENAME COLUMN ${orig.name} TO ${col.name.trim()};`);
      risks.push({
        code: 'RENAME_COLUMN',
        severity: 'MEDIUM',
        target: orig.name,
        message: `字段改名 ${orig.name} -> ${col.name.trim()} 请同步核对业务 SQL 引用`,
      });
    }
    if (
      orig.dataType !== col.dataType ||
      orig.nullable !== col.nullable ||
      (orig.defaultValue ?? '') !== (col.defaultValue ?? '') ||
      (orig.comment ?? '') !== (col.comment ?? '')
    ) {
      const nullSql = col.nullable ? 'NULL' : 'NOT NULL';
      const defSql = col.defaultValue ? ` DEFAULT ${col.defaultValue}` : '';
      if (dialectKey.value.includes('postgres')) {
        if (orig.dataType !== col.dataType) {
          stmts.push(`ALTER TABLE ${tbl} ALTER COLUMN ${col.name.trim()} TYPE ${col.dataType};`);
        }
        if (orig.nullable !== col.nullable) {
          stmts.push(
            `ALTER TABLE ${tbl} ALTER COLUMN ${col.name.trim()} ${col.nullable ? 'DROP NOT NULL' : 'SET NOT NULL'};`,
          );
        }
      } else {
        const cmtSql = col.comment ? ` COMMENT '${col.comment.replace(/'/g, "''")}'` : '';
        stmts.push(`ALTER TABLE ${tbl} MODIFY COLUMN ${col.name.trim()} ${col.dataType} ${nullSql}${defSql}${cmtSql};`);
      }
      if (orig.dataType !== col.dataType) {
        risks.push({
          code: 'ALTER_COLUMN_TYPE',
          severity: 'MEDIUM',
          target: col.name.trim(),
          message: `变更字段类型 ${orig.dataType} -> ${col.dataType} 可能触发表重写或精度截断`,
        });
      }
    }
  }

  for (const ix of desiredIdxs.value) {
    if (!ix.name.trim()) continue;
    if (ix.drop && ix.originalName) {
      stmts.push(`DROP INDEX ${ix.originalName} ON ${tbl};`);
    } else if (!ix.originalName && ix.columns.length > 0) {
      stmts.push(
        `CREATE ${ix.unique ? 'UNIQUE ' : ''}INDEX ${ix.name.trim()} ON ${tbl} (${ix.columns.join(', ')});`,
      );
    }
  }

  for (const fk of desiredFks.value) {
    if (!fk.name.trim()) continue;
    if (fk.drop && fk.originalName) {
      stmts.push(`ALTER TABLE ${tbl} DROP FOREIGN KEY ${fk.originalName};`);
    } else if (!fk.originalName && fk.columns.length > 0 && fk.refTable.trim()) {
      stmts.push(
        `ALTER TABLE ${tbl} ADD CONSTRAINT ${fk.name.trim()} FOREIGN KEY (${fk.columns.join(', ')}) REFERENCES ${fk.refTable.trim()} (${fk.refColumns.join(', ') || 'id'});`,
      );
    }
  }

  for (const ck of desiredChecks.value) {
    if (!ck.name.trim() || !ck.expression.trim()) continue;
    if (ck.drop && ck.originalName) {
      stmts.push(`ALTER TABLE ${tbl} DROP CONSTRAINT ${ck.originalName};`);
    } else if (!ck.originalName) {
      stmts.push(`ALTER TABLE ${tbl} ADD CONSTRAINT ${ck.name.trim()} CHECK (${ck.expression.trim()});`);
    }
  }

  if (partitionClause.value.trim()) {
    stmts.push(`ALTER TABLE ${tbl} ${partitionClause.value.trim()};`);
  }

  return {
    dialect: dialectKey.value,
    tableName: tbl,
    statements: stmts,
    fullSql: stmts.length > 0 ? stmts.join('\n') : '-- 当前尚未产生结构变更',
    destructiveCount,
    risks,
    summary: stmts.length > 0 ? `共生成 ${stmts.length} 条变更语句` : '无结构差异',
  };
}

let refreshTimer: ReturnType<typeof setTimeout> | null = null;

function schedulePlanRefresh() {
  if (refreshTimer) clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => {
    void refreshAlterPlan();
  }, 160);
}

async function refreshAlterPlan() {
  generatingPlan.value = true;
  try {
    const plan = await generateModifyTableAlterDdl({
      profileId: props.profile?.id ?? null,
      dialect: dialectKey.value,
      database: props.dbName || null,
      tableName: props.tableName,
      newTableName:
        newTableName.value.trim() && newTableName.value.trim() !== props.tableName
          ? newTableName.value.trim()
          : null,
      tableComment: desiredTableComment.value || null,
      originalTableComment: props.tableComment ?? null,
      partitionClause: partitionClause.value.trim() || null,
      originalColumns: originalCols.value,
      desiredColumns: desiredCols.value,
      originalIndexes: originalIdxs.value,
      desiredIndexes: desiredIdxs.value,
      originalForeignKeys: originalFks.value,
      desiredForeignKeys: desiredFks.value,
      originalChecks: originalChecks.value,
      desiredChecks: desiredChecks.value,
    });
    if (plan.statements.length === 0 && plan.summary === '非桌面运行态') {
      remotePlan.value = buildLocalFallbackPlan();
    } else {
      remotePlan.value = plan;
    }
  } catch {
    remotePlan.value = buildLocalFallbackPlan();
  } finally {
    generatingPlan.value = false;
  }
}

const effectivePlan = computed<VisualModifyTablePlanDto>(
  () => remotePlan.value ?? buildLocalFallbackPlan(),
);

function addColumnRow() {
  desiredCols.value.push({
    originalName: null,
    name: `new_col_${desiredCols.value.length + 1}`,
    dataType: 'VARCHAR(255)',
    nullable: true,
    defaultValue: null,
    comment: '',
    primaryKey: false,
    autoIncrement: false,
    drop: false,
  });
  schedulePlanRefresh();
}

function toggleOrRemoveColumn(idx: number) {
  const item = desiredCols.value[idx];
  if (!item) return;
  if (!item.originalName) {
    desiredCols.value.splice(idx, 1);
  } else {
    item.drop = !item.drop;
  }
  schedulePlanRefresh();
}

function addIndexRow() {
  const firstCol = desiredCols.value.find((c) => !c.drop)?.name || 'id';
  desiredIdxs.value.push({
    originalName: null,
    name: `idx_${props.tableName}_${desiredIdxs.value.length + 1}`,
    columns: [firstCol],
    unique: false,
    drop: false,
  });
  schedulePlanRefresh();
}

function updateIndexColsText(ix: VisualIndexSpecDto, raw: string) {
  ix.columns = raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  schedulePlanRefresh();
}

function toggleOrRemoveIndex(idx: number) {
  const item = desiredIdxs.value[idx];
  if (!item) return;
  if (!item.originalName) desiredIdxs.value.splice(idx, 1);
  else item.drop = !item.drop;
  schedulePlanRefresh();
}

function addFkRow() {
  const firstCol = desiredCols.value.find((c) => !c.drop)?.name || 'user_id';
  desiredFks.value.push({
    originalName: null,
    name: `fk_${props.tableName}_${desiredFks.value.length + 1}`,
    columns: [firstCol],
    refTable: props.availableTables?.[0] || 'users',
    refColumns: ['id'],
    onDelete: 'RESTRICT',
    onUpdate: 'CASCADE',
    drop: false,
  });
  schedulePlanRefresh();
}

function toggleOrRemoveFk(idx: number) {
  const item = desiredFks.value[idx];
  if (!item) return;
  if (!item.originalName) desiredFks.value.splice(idx, 1);
  else item.drop = !item.drop;
  schedulePlanRefresh();
}

function addCheckRow() {
  desiredChecks.value.push({
    originalName: null,
    name: `chk_${props.tableName}_${desiredChecks.value.length + 1}`,
    expression: 'amount >= 0',
    drop: false,
  });
  schedulePlanRefresh();
}

function toggleOrRemoveCheck(idx: number) {
  const item = desiredChecks.value[idx];
  if (!item) return;
  if (!item.originalName) desiredChecks.value.splice(idx, 1);
  else item.drop = !item.drop;
  schedulePlanRefresh();
}

function handlePushToEditor() {
  const plan = effectivePlan.value;
  if (!plan.fullSql.trim()) return;
  emit('send-to-editor', {
    sql: plan.fullSql,
    profileId: props.profile?.id ?? '',
    dbName: props.dbName,
  });
}

function handleSubmitTicket() {
  const plan = effectivePlan.value;
  if (plan.statements.length === 0) return;
  emit('submit-ticket', {
    sql: plan.fullSql,
    profileId: props.profile?.id ?? '',
    dbName: props.dbName,
    reason: `可视化修改表结构 ${props.dbName}.${props.tableName}（共 ${plan.statements.length} 条 ALTER 语句）`,
  });
}

function handleExecuteNow() {
  const plan = effectivePlan.value;
  if (plan.statements.length === 0 || !props.profile) return;
  emit('execute-alter', {
    statements: plan.statements,
    fullSql: plan.fullSql,
    profileId: props.profile.id,
    dbName: props.dbName,
    tableName: props.tableName,
  });
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop"
    role="dialog"
    aria-modal="true"
    :aria-label="t('visualModifyTableTitle')"
    @click.self="emit('close')"
  >
    <div class="modal-card vmt-card">
      <div class="modal-header">
        <div class="vmt-head-left">
          <strong>{{ t('visualModifyTableTitle') }}</strong>
          <span class="pill pill-neutral">Ctrl+F6</span>
          <span class="pill pill-accent">{{ profile?.name || '本地连接' }} · {{ dbName }}.{{ tableName }}</span>
          <span v-if="effectivePlan.destructiveCount > 0" class="pill pill-prod">
            破坏性变更 {{ effectivePlan.destructiveCount }} 项
          </span>
        </div>
        <button type="button" class="icon-btn" aria-label="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="modal-body vmt-body">
        <div class="vmt-tab-strip">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'columns' }"
            @click="activeTab = 'columns'"
          >
            字段列 ({{ desiredCols.length }})
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'indexes' }"
            @click="activeTab = 'indexes'"
          >
            索引 ({{ desiredIdxs.length }})
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'fks' }"
            @click="activeTab = 'fks'"
          >
            外键 ({{ desiredFks.length }})
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'checks' }"
            @click="activeTab = 'checks'"
          >
            检查约束 ({{ desiredChecks.length }})
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeTab === 'partitions' }"
            @click="activeTab = 'partitions'"
          >
            表名·注释·分区
          </button>
          <button
            type="button"
            class="btn btn-sm"
            style="margin-left: auto"
            @click="hydrateFromProps"
          >
            重置修改
          </button>
        </div>

        <!-- Tab 1: Columns -->
        <div v-if="activeTab === 'columns'" class="vmt-pane">
          <div class="vmt-pane-toolbar">
            <button type="button" class="btn btn-sm btn-primary" @click="addColumnRow">
              + 新增字段列
            </button>
            <span class="vmt-hint">支持无损改名（保留原字段映射生成 RENAME / CHANGE COLUMN）、改类型、非空与默认值</span>
          </div>
          <div class="vmt-table-scroll">
            <table class="dg-grid">
              <thead>
                <tr>
                  <th style="width: 155px">字段名</th>
                  <th style="width: 145px">数据类型</th>
                  <th style="width: 64px">允许空</th>
                  <th style="width: 58px">主键</th>
                  <th style="width: 120px">默认值</th>
                  <th>字段注释</th>
                  <th style="width: 78px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(col, idx) in desiredCols"
                  :key="col.originalName || `new-${idx}`"
                  :class="{ 'vmt-row-drop': col.drop }"
                >
                  <td>
                    <input
                      v-model="col.name"
                      class="field vmt-cell-input"
                      :disabled="col.drop"
                      @input="schedulePlanRefresh"
                    />
                    <span
                      v-if="col.originalName && col.originalName !== col.name"
                      class="vmt-orig-tag"
                    >
                      原: {{ col.originalName }}
                    </span>
                  </td>
                  <td>
                    <input
                      v-model="col.dataType"
                      list="vmt-common-types"
                      class="field vmt-cell-input"
                      :disabled="col.drop"
                      @input="schedulePlanRefresh"
                    />
                  </td>
                  <td style="text-align: center">
                    <input
                      v-model="col.nullable"
                      type="checkbox"
                      :disabled="col.drop"
                      @change="schedulePlanRefresh"
                    />
                  </td>
                  <td style="text-align: center">
                    <input
                      v-model="col.primaryKey"
                      type="checkbox"
                      :disabled="col.drop"
                      @change="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <input
                      v-model="col.defaultValue"
                      class="field vmt-cell-input"
                      placeholder="无"
                      :disabled="col.drop"
                      @input="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <input
                      v-model="col.comment"
                      class="field vmt-cell-input"
                      placeholder="可选注释"
                      :disabled="col.drop"
                      @input="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <button
                      type="button"
                      class="btn btn-sm"
                      :class="{ 'btn-danger': !col.drop && Boolean(col.originalName) }"
                      @click="toggleOrRemoveColumn(idx)"
                    >
                      {{ !col.originalName ? '移除' : col.drop ? '恢复' : '删列' }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
            <datalist id="vmt-common-types">
              <option v-for="tp in COMMON_TYPES" :key="tp" :value="tp" />
            </datalist>
          </div>
        </div>

        <!-- Tab 2: Indexes -->
        <div v-else-if="activeTab === 'indexes'" class="vmt-pane">
          <div class="vmt-pane-toolbar">
            <button type="button" class="btn btn-sm btn-primary" @click="addIndexRow">
              + 新增索引
            </button>
          </div>
          <div class="vmt-table-scroll">
            <table class="dg-grid">
              <thead>
                <tr>
                  <th style="width: 210px">索引名称</th>
                  <th>包含列名（逗号分隔）</th>
                  <th style="width: 80px">唯一索引</th>
                  <th style="width: 84px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(ix, idx) in desiredIdxs"
                  :key="ix.originalName || `ix-${idx}`"
                  :class="{ 'vmt-row-drop': ix.drop }"
                >
                  <td>
                    <input
                      v-model="ix.name"
                      class="field vmt-cell-input"
                      :disabled="ix.drop"
                      @input="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <input
                      :value="ix.columns.join(', ')"
                      class="field vmt-cell-input"
                      placeholder="col1, col2"
                      :disabled="ix.drop"
                      @input="updateIndexColsText(ix, ($event.target as HTMLInputElement).value)"
                    />
                  </td>
                  <td style="text-align: center">
                    <input
                      v-model="ix.unique"
                      type="checkbox"
                      :disabled="ix.drop"
                      @change="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <button type="button" class="btn btn-sm" @click="toggleOrRemoveIndex(idx)">
                      {{ !ix.originalName ? '移除' : ix.drop ? '恢复' : '删除' }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Tab 3: Foreign Keys -->
        <div v-else-if="activeTab === 'fks'" class="vmt-pane">
          <div class="vmt-pane-toolbar">
            <button type="button" class="btn btn-sm btn-primary" @click="addFkRow">
              + 新增外键约束
            </button>
          </div>
          <div class="vmt-table-scroll">
            <table class="dg-grid">
              <thead>
                <tr>
                  <th style="width: 170px">外键名</th>
                  <th style="width: 140px">本表列</th>
                  <th style="width: 150px">引用父表</th>
                  <th style="width: 130px">父表主键列</th>
                  <th style="width: 120px">ON DELETE</th>
                  <th style="width: 84px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(fk, idx) in desiredFks"
                  :key="fk.originalName || `fk-${idx}`"
                  :class="{ 'vmt-row-drop': fk.drop }"
                >
                  <td>
                    <input v-model="fk.name" class="field vmt-cell-input" :disabled="fk.drop" @input="schedulePlanRefresh" />
                  </td>
                  <td>
                    <input
                      :value="fk.columns.join(', ')"
                      class="field vmt-cell-input"
                      :disabled="fk.drop"
                      @input="fk.columns = ($event.target as HTMLInputElement).value.split(',').map((s) => s.trim()).filter(Boolean); schedulePlanRefresh()"
                    />
                  </td>
                  <td>
                    <input v-model="fk.refTable" class="field vmt-cell-input" :disabled="fk.drop" @input="schedulePlanRefresh" />
                  </td>
                  <td>
                    <input
                      :value="fk.refColumns.join(', ')"
                      class="field vmt-cell-input"
                      :disabled="fk.drop"
                      @input="fk.refColumns = ($event.target as HTMLInputElement).value.split(',').map((s) => s.trim()).filter(Boolean); schedulePlanRefresh()"
                    />
                  </td>
                  <td>
                    <select v-model="fk.onDelete" class="field vmt-cell-input" :disabled="fk.drop" @change="schedulePlanRefresh">
                      <option value="NO ACTION">NO ACTION</option>
                      <option value="RESTRICT">RESTRICT</option>
                      <option value="CASCADE">CASCADE</option>
                      <option value="SET NULL">SET NULL</option>
                    </select>
                  </td>
                  <td>
                    <button type="button" class="btn btn-sm" @click="toggleOrRemoveFk(idx)">
                      {{ !fk.originalName ? '移除' : fk.drop ? '恢复' : '删除' }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Tab 4: Check Constraints -->
        <div v-else-if="activeTab === 'checks'" class="vmt-pane">
          <div class="vmt-pane-toolbar">
            <button type="button" class="btn btn-sm btn-primary" @click="addCheckRow">
              + 新增 CHECK 约束
            </button>
          </div>
          <div class="vmt-table-scroll">
            <table class="dg-grid">
              <thead>
                <tr>
                  <th style="width: 220px">约束名称</th>
                  <th>校验布尔表达式</th>
                  <th style="width: 84px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(ck, idx) in desiredChecks" :key="`ck-${idx}`" :class="{ 'vmt-row-drop': ck.drop }">
                  <td>
                    <input v-model="ck.name" class="field vmt-cell-input" @input="schedulePlanRefresh" />
                  </td>
                  <td>
                    <input
                      v-model="ck.expression"
                      class="field vmt-cell-input"
                      placeholder="例如 status IN (0, 1, 2) AND total_amount >= 0"
                      @input="schedulePlanRefresh"
                    />
                  </td>
                  <td>
                    <button type="button" class="btn btn-sm" @click="toggleOrRemoveCheck(idx)">移除</button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Tab 5: Table Rename, Comment & Partitions -->
        <div v-else class="vmt-pane vmt-form-grid">
          <div>
            <label class="form-label">目标表名（修改将生成 RENAME TABLE）</label>
            <input v-model="newTableName" class="field" @input="schedulePlanRefresh" />
          </div>
          <div>
            <label class="form-label">表业务注释 (COMMENT)</label>
            <input v-model="desiredTableComment" class="field" placeholder="填写表用途说明" @input="schedulePlanRefresh" />
          </div>
          <div style="grid-column: 1 / -1">
            <label class="form-label">分区定义或附加分区变更子句（可选）</label>
            <input
              v-model="partitionClause"
              class="field"
              style="font-family: var(--font-mono)"
              placeholder="例如 ADD PARTITION (PARTITION p202701 VALUES LESS THAN (202702))"
              @input="schedulePlanRefresh"
            />
          </div>
        </div>

        <!-- Destructive & Risk Assessment Badges -->
        <div v-if="effectivePlan.risks.length > 0" class="vmt-risks">
          <div
            v-for="(risk, idx) in effectivePlan.risks"
            :key="`rk-${idx}`"
            class="vmt-risk-item"
            :class="`sev-${risk.severity.toLowerCase()}`"
          >
            <span
              class="pill"
              :class="risk.severity === 'HIGH' ? 'pill-prod' : risk.severity === 'MEDIUM' ? 'pill-test' : 'pill-neutral'"
            >
              {{ risk.severity === 'HIGH' ? '高危破坏性' : risk.severity === 'MEDIUM' ? '锁表/兼容提醒' : '提示' }}
            </span>
            <strong style="font-family: var(--font-mono)">{{ risk.target }}</strong>
            <span>{{ risk.message }}</span>
          </div>
        </div>

        <!-- Live ALTER SQL Preview -->
        <div class="vmt-sql-preview">
          <div class="vmt-sql-head">
            <span>实时生成的 ALTER TABLE 差异 SQL ({{ effectivePlan.dialect.toUpperCase() }} · {{ effectivePlan.statements.length }} 条)</span>
            <span v-if="generatingPlan" style="opacity: 0.75">校验中...</span>
          </div>
          <pre class="vmt-sql-code">{{ effectivePlan.fullSql }}</pre>
        </div>
      </div>

      <div class="modal-footer" style="justify-content: space-between">
        <button type="button" class="btn" @click="emit('close')">取消</button>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <button
            type="button"
            class="btn"
            :disabled="effectivePlan.statements.length === 0"
            @click="handlePushToEditor"
          >
            推送至 SQL 编辑器
          </button>
          <button
            type="button"
            class="btn"
            :class="{ 'btn-primary': profile?.env === 'PROD' || effectivePlan.destructiveCount > 0 }"
            :disabled="effectivePlan.statements.length === 0"
            @click="handleSubmitTicket"
          >
            提交变更审批工单
          </button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="Boolean(busy) || effectivePlan.statements.length === 0"
            @click="handleExecuteNow"
          >
            立即执行变更 ({{ effectivePlan.statements.length }})
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.vmt-card {
  width: min(980px, 95vw);
  max-height: 90vh;
  display: flex;
  flex-direction: column;
}
.vmt-head-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.vmt-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  overflow-y: auto;
}
.vmt-tab-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.vmt-pane {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.vmt-pane-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.vmt-hint {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.vmt-table-scroll {
  max-height: 240px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 6px;
}
.vmt-cell-input {
  padding: 2px 6px;
  height: 26px;
  font-size: 12px;
}
.vmt-row-drop {
  opacity: 0.55;
  text-decoration: line-through;
}
.vmt-orig-tag {
  display: block;
  font-size: 10px;
  color: var(--accent);
  font-family: var(--font-mono);
}
.vmt-form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  padding: 6px 2px;
}
.vmt-risks {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.vmt-risk-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border-radius: 5px;
  font-size: 11.5px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
}
.vmt-sql-preview {
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  overflow: hidden;
}
.vmt-sql-head {
  display: flex;
  justify-content: space-between;
  padding: 5px 10px;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border);
  background: var(--bg-surface);
}
.vmt-sql-code {
  margin: 0;
  padding: 10px;
  max-height: 155px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
}
</style>
