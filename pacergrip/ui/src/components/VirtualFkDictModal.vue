<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { ColumnMeta } from '../api/ipc';
import {
  deriveTableSingularStems,
  loadColumnEnumDictOverrides,
  loadVirtualFkRules,
  parseEnumDictFromComment,
  parseEnumDictInputText,
  saveColumnEnumDictOverrides,
  saveVirtualFkRules,
  type ColumnEnumDictOverride,
  type EnumDictEntry,
  type VirtualFkRule,
} from '../utils/virtualFkAndDict';

const props = defineProps<{
  visible: boolean;
  availableTables?: string[];
  currentTable?: string | null;
  currentColumns?: ColumnMeta[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'updated'): void;
  (e: 'notify', message: string): void;
}>();

type ModalTab = 'virtual_fk' | 'enum_dict';
const activeTab = ref<ModalTab>('virtual_fk');

// ==================== Tab 1: Virtual Foreign Keys ====================
const fkRules = ref<VirtualFkRule[]>([]);
const fkSourceTable = ref('*');
const fkSourceColumn = ref('');
const fkTargetTable = ref('');
const fkTargetColumn = ref('id');
const fkNote = ref('');

interface VirtualFkPreset {
  label: string;
  sourceTablePattern: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  note: string;
}

const quickFkPresets = computed<VirtualFkPreset[]>(() => {
  const base: VirtualFkPreset[] = [
    {
      label: '*.user_id → users.id',
      sourceTablePattern: '*',
      sourceColumn: 'user_id',
      targetTable: 'users',
      targetColumn: 'id',
      note: '通用用户外键',
    },
    {
      label: '*.order_id → orders.id',
      sourceTablePattern: '*',
      sourceColumn: 'order_id',
      targetTable: 'orders',
      targetColumn: 'id',
      note: '订单主从关联',
    },
    {
      label: '*.tenant_id → tenants.id',
      sourceTablePattern: '*',
      sourceColumn: 'tenant_id',
      targetTable: 'tenants',
      targetColumn: 'id',
      note: '多租户隔离主键',
    },
    {
      label: '*.dept_id → departments.id',
      sourceTablePattern: '*',
      sourceColumn: 'dept_id',
      targetTable: 'departments',
      targetColumn: 'id',
      note: '部门组织关联',
    },
    {
      label: '*.created_by → users.id',
      sourceTablePattern: '*',
      sourceColumn: 'created_by',
      targetTable: 'users',
      targetColumn: 'id',
      note: '创建人关联',
    },
  ];
  const cur = (props.currentTable ?? '').trim();
  if (cur) {
    const stems = deriveTableSingularStems(cur);
    const stem = stems[1] ?? stems[0] ?? cur.toLowerCase();
    const dyn: VirtualFkPreset = {
      label: `*.${stem}_id → ${cur}.id`,
      sourceTablePattern: '*',
      sourceColumn: `${stem}_id`,
      targetTable: cur,
      targetColumn: 'id',
      note: `当前表 ${cur} 反向子表关联`,
    };
    if (!base.some((p) => p.label === dyn.label)) {
      return [dyn, ...base];
    }
  }
  return base;
});

function reloadAll() {
  fkRules.value = loadVirtualFkRules();
  enumOverrides.value = loadColumnEnumDictOverrides();
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    reloadAll();
    if (!fkTargetTable.value && props.currentTable) {
      fkTargetTable.value = props.currentTable;
    }
    if (!dictTablePattern.value) {
      dictTablePattern.value = props.currentTable || '*';
    }
  },
  { immediate: true },
);

function addVirtualFkRule() {
  const srcTbl = fkSourceTable.value.trim() || '*';
  const srcCol = fkSourceColumn.value.trim();
  const tgtTbl = fkTargetTable.value.trim();
  const tgtCol = fkTargetColumn.value.trim() || 'id';
  if (!srcCol || !tgtTbl) {
    emit('notify', '请填写来源字段与目标表名');
    return;
  }
  const newRule: VirtualFkRule = {
    id: `vfk-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    sourceTablePattern: srcTbl,
    sourceColumn: srcCol,
    targetTable: tgtTbl,
    targetColumn: tgtCol,
    enabled: true,
    ...(fkNote.value.trim() ? { note: fkNote.value.trim() } : {}),
  };
  fkRules.value = saveVirtualFkRules([newRule, ...fkRules.value]);
  fkSourceColumn.value = '';
  fkNote.value = '';
  emit('updated');
  emit('notify', `已新增虚拟外键：${srcTbl}.${srcCol} → ${tgtTbl}.${tgtCol}`);
}

function applyFkPreset(preset: VirtualFkPreset) {
  const exists = fkRules.value.some(
    (r) =>
      r.sourceTablePattern.toLowerCase() === preset.sourceTablePattern.toLowerCase() &&
      r.sourceColumn.toLowerCase() === preset.sourceColumn.toLowerCase() &&
      r.targetTable.toLowerCase() === preset.targetTable.toLowerCase() &&
      r.targetColumn.toLowerCase() === preset.targetColumn.toLowerCase(),
  );
  if (exists) {
    emit('notify', `模板规则已存在：${preset.label}`);
    return;
  }
  const newRule: VirtualFkRule = {
    id: `vfk-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    sourceTablePattern: preset.sourceTablePattern,
    sourceColumn: preset.sourceColumn,
    targetTable: preset.targetTable,
    targetColumn: preset.targetColumn,
    enabled: true,
    note: preset.note,
  };
  fkRules.value = saveVirtualFkRules([newRule, ...fkRules.value]);
  emit('updated');
  emit('notify', `已添加快捷模板：${preset.label}`);
}

function toggleFkRule(id: string) {
  fkRules.value = saveVirtualFkRules(
    fkRules.value.map((r) => (r.id === id ? { ...r, enabled: !r.enabled } : r)),
  );
  emit('updated');
}

function removeFkRule(id: string) {
  fkRules.value = saveVirtualFkRules(fkRules.value.filter((r) => r.id !== id));
  emit('updated');
  emit('notify', '已删除虚拟外键规则');
}

// ==================== Tab 2: Column Enum Dictionary Overrides ====================
const enumOverrides = ref<ColumnEnumDictOverride[]>([]);
const dictTablePattern = ref('*');
const dictColumnName = ref('');
const dictMappingText = ref('');
const dictNote = ref('');

const parsedCommentDictPreviews = computed(() => {
  const cols = props.currentColumns ?? [];
  const out: Array<{ colName: string; comment: string; entries: EnumDictEntry[] }> = [];
  for (const col of cols) {
    const entries = parseEnumDictFromComment(col.comment);
    if (entries.length > 0) {
      out.push({
        colName: col.name,
        comment: col.comment ?? '',
        entries,
      });
    }
  }
  return out;
});

const liveParsedInputEntries = computed(() => parseEnumDictInputText(dictMappingText.value));

function seedOverrideFromComment(item: { colName: string; entries: EnumDictEntry[] }) {
  dictTablePattern.value = props.currentTable || '*';
  dictColumnName.value = item.colName;
  dictMappingText.value = item.entries.map((e) => `${e.code}=${e.label}`).join(', ');
  dictNote.value = '基于列注释微调';
}

function addEnumDictOverride() {
  const tbl = dictTablePattern.value.trim() || '*';
  const col = dictColumnName.value.trim();
  const entries = liveParsedInputEntries.value;
  if (!col) {
    emit('notify', '请填写字段名称');
    return;
  }
  if (entries.length === 0) {
    emit('notify', '未能解析出有效的字典映射，请使用如 02-待核保, 04-已生效 或 0=禁用, 1=启用 格式');
    return;
  }
  const existingIdx = enumOverrides.value.findIndex(
    (o) =>
      o.tablePattern.toLowerCase() === tbl.toLowerCase() &&
      o.columnName.toLowerCase() === col.toLowerCase(),
  );
  const nextItem: ColumnEnumDictOverride = {
    id:
      existingIdx >= 0
        ? enumOverrides.value[existingIdx].id
        : `dict-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
    tablePattern: tbl,
    columnName: col,
    entries,
    enabled: true,
    ...(dictNote.value.trim() ? { note: dictNote.value.trim() } : {}),
  };
  const nextList =
    existingIdx >= 0
      ? enumOverrides.value.map((o, i) => (i === existingIdx ? nextItem : o))
      : [nextItem, ...enumOverrides.value];
  enumOverrides.value = saveColumnEnumDictOverrides(nextList);
  dictColumnName.value = '';
  dictMappingText.value = '';
  dictNote.value = '';
  emit('updated');
  emit('notify', `已保存字段字典覆写：${tbl}.${col}（共 ${entries.length} 项）`);
}

function toggleEnumOverride(id: string) {
  enumOverrides.value = saveColumnEnumDictOverrides(
    enumOverrides.value.map((o) => (o.id === id ? { ...o, enabled: !o.enabled } : o)),
  );
  emit('updated');
}

function removeEnumOverride(id: string) {
  enumOverrides.value = saveColumnEnumDictOverrides(enumOverrides.value.filter((o) => o.id !== id));
  emit('updated');
  emit('notify', '已删除自定义字段字典');
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop vfk-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label="虚拟外键与字段枚举字典配置"
    @click.self="emit('close')"
    @keydown.esc.prevent="emit('close')"
  >
    <div class="modal-card vfk-card">
      <div class="vfk-header">
        <div class="vfk-title-wrap">
          <h3 class="vfk-title">虚拟外键 & 字段枚举字典</h3>
          <span class="vfk-subtitle">
            在无物理外键约束的业务库中定义主从表联动关系，并为状态码字段配置内联译文与下拉候选项
          </span>
        </div>
        <button
          type="button"
          class="icon-btn compact"
          aria-label="关闭虚拟外键与字典配置窗"
          @click="emit('close')"
        >
          ×
        </button>
      </div>

      <div class="vfk-tabs">
        <button
          type="button"
          class="vfk-tab-btn"
          :class="{ active: activeTab === 'virtual_fk' }"
          @click="activeTab = 'virtual_fk'"
        >
          虚拟外键规则 ({{ fkRules.length }})
        </button>
        <button
          type="button"
          class="vfk-tab-btn"
          :class="{ active: activeTab === 'enum_dict' }"
          @click="activeTab = 'enum_dict'"
        >
          字段枚举字典覆写 ({{ enumOverrides.length }})
        </button>
      </div>

      <!-- ==================== Tab 1: Virtual Foreign Keys ==================== -->
      <div v-if="activeTab === 'virtual_fk'" class="vfk-body">
        <div class="vfk-section">
          <div class="vfk-section-title">快速套用常用外键模板</div>
          <div class="vfk-preset-row">
            <button
              v-for="preset in quickFkPresets"
              :key="preset.label"
              type="button"
              class="vfk-preset-chip"
              :title="preset.note"
              @click="applyFkPreset(preset)"
            >
              + {{ preset.label }}
            </button>
          </div>
        </div>

        <div class="vfk-section vfk-form-card">
          <div class="vfk-section-title">新增虚拟外键规则</div>
          <div class="vfk-form-grid">
            <label class="vfk-field">
              <span>子表 / 来源表（支持精确表名或 * 通配）</span>
              <div class="vfk-input-row">
                <input
                  v-model="fkSourceTable"
                  class="field"
                  list="vfk-tables-datalist"
                  placeholder="例如 * 或 order_items"
                />
                <button type="button" class="btn btn-sm" @click="fkSourceTable = '*'">*</button>
                <button
                  v-if="currentTable"
                  type="button"
                  class="btn btn-sm"
                  @click="fkSourceTable = currentTable"
                >
                  当前表
                </button>
              </div>
            </label>
            <label class="vfk-field">
              <span>子表外键列</span>
              <input
                v-model="fkSourceColumn"
                class="field"
                list="vfk-cols-datalist"
                placeholder="例如 user_id / order_no"
              />
            </label>
            <label class="vfk-field">
              <span>主表 / 目标表</span>
              <input
                v-model="fkTargetTable"
                class="field"
                list="vfk-tables-datalist"
                placeholder="例如 users / orders"
              />
            </label>
            <label class="vfk-field">
              <span>主表关联列</span>
              <input v-model="fkTargetColumn" class="field" placeholder="默认 id" />
            </label>
          </div>
          <div class="vfk-form-footer">
            <input
              v-model="fkNote"
              class="field vfk-note-input"
              placeholder="备注说明（可选，例如：保单主从明细关联）"
              @keydown.enter.prevent="!$event.isComposing && addVirtualFkRule()"
            />
            <button type="button" class="btn btn-sm btn-primary" @click="addVirtualFkRule">
              + 添加虚拟外键
            </button>
          </div>
          <datalist id="vfk-tables-datalist">
            <option v-for="tb in availableTables ?? []" :key="`tb-${tb}`" :value="tb" />
          </datalist>
          <datalist id="vfk-cols-datalist">
            <option v-for="col in currentColumns ?? []" :key="`col-${col.name}`" :value="col.name" />
          </datalist>
        </div>

        <div class="vfk-section">
          <div class="vfk-section-title">已配置的虚拟外键 ({{ fkRules.length }})</div>
          <div v-if="fkRules.length === 0" class="vfk-empty">
            暂无虚拟外键规则。点击上方快捷模板或自定义填写即可开启主从子表联动与快速跳转。
          </div>
          <div v-else class="vfk-list">
            <div
              v-for="rule in fkRules"
              :key="rule.id"
              class="vfk-rule-row"
              :class="{ disabled: !rule.enabled }"
            >
              <label class="vfk-rule-main">
                <input
                  type="checkbox"
                  :checked="rule.enabled"
                  @change="toggleFkRule(rule.id)"
                />
                <span class="pill" :class="rule.sourceTablePattern.includes('*') ? 'pill-test' : 'pill-dev'">
                  {{ rule.sourceTablePattern.includes('*') ? '通配' : '精确' }}
                </span>
                <code class="vfk-rule-expr">
                  {{ rule.sourceTablePattern }}.{{ rule.sourceColumn }} → {{ rule.targetTable }}.{{ rule.targetColumn }}
                </code>
                <span v-if="rule.note" class="vfk-rule-note">{{ rule.note }}</span>
              </label>
              <button
                type="button"
                class="btn btn-sm vfk-del-btn"
                @click="removeFkRule(rule.id)"
              >
                删除
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- ==================== Tab 2: Column Enum Dictionary Overrides ==================== -->
      <div v-else class="vfk-body">
        <div class="vfk-section">
          <div class="vfk-section-title">
            当前表注释自动识别结果 ({{ parsedCommentDictPreviews.length }} 列)
          </div>
          <div v-if="parsedCommentDictPreviews.length === 0" class="vfk-empty">
            当前结果集列注释中暂未识别到枚举字典（支持格式如「状态: 02-待核保, 04-已生效」「0:禁用 1:启用」「类型(1=个人, 2=企业)」）。
          </div>
          <div v-else class="vfk-list">
            <div
              v-for="item in parsedCommentDictPreviews"
              :key="`auto-${item.colName}`"
              class="vfk-auto-card"
            >
              <div class="vfk-auto-head">
                <strong class="vfk-mono">{{ item.colName }}</strong>
                <span class="vfk-comment-raw" :title="item.comment">{{ item.comment }}</span>
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="seedOverrideFromComment(item)"
                >
                  转为自定义覆写
                </button>
              </div>
              <div class="vfk-chip-row">
                <span v-for="e in item.entries" :key="`ae-${e.code}`" class="vfk-dict-chip">
                  <code>{{ e.code }}</code> → {{ e.label }}
                </span>
              </div>
            </div>
          </div>
        </div>

        <div class="vfk-section vfk-form-card">
          <div class="vfk-section-title">新增 / 覆写字段枚举字典</div>
          <div class="vfk-form-grid two-col">
            <label class="vfk-field">
              <span>表名匹配（精确表名或 * 全局生效）</span>
              <div class="vfk-input-row">
                <input
                  v-model="dictTablePattern"
                  class="field"
                  list="vfk-tables-datalist"
                  placeholder="例如 * 或 prp_policy"
                />
                <button type="button" class="btn btn-sm" @click="dictTablePattern = '*'">*</button>
                <button
                  v-if="currentTable"
                  type="button"
                  class="btn btn-sm"
                  @click="dictTablePattern = currentTable"
                >
                  当前表
                </button>
              </div>
            </label>
            <label class="vfk-field">
              <span>字段名称</span>
              <input
                v-model="dictColumnName"
                class="field"
                list="vfk-cols-datalist"
                placeholder="例如 businessstatus / status"
              />
            </label>
          </div>
          <label class="vfk-field" style="margin-top: 8px">
            <span>代码 → 译文映射（支持逗号、分号、斜杠或换行分隔）</span>
            <textarea
              v-model="dictMappingText"
              class="field vfk-textarea"
              rows="3"
              placeholder="示例：02-待核保, 04-已生效, 10-已退保&#10;或每行一条：&#10;0=禁用&#10;1=启用"
            />
          </label>
          <div v-if="liveParsedInputEntries.length > 0" class="vfk-chip-row" style="margin-top: 6px">
            <span class="vfk-preview-label">解析预览：</span>
            <span
              v-for="e in liveParsedInputEntries"
              :key="`pv-${e.code}`"
              class="vfk-dict-chip preview"
            >
              <code>{{ e.code }}</code> → {{ e.label }}
            </span>
          </div>
          <div class="vfk-form-footer" style="margin-top: 8px">
            <input
              v-model="dictNote"
              class="field vfk-note-input"
              placeholder="备注说明（可选）"
            />
            <button type="button" class="btn btn-sm btn-primary" @click="addEnumDictOverride">
              保存字段字典
            </button>
          </div>
        </div>

        <div class="vfk-section">
          <div class="vfk-section-title">已保存的自定义覆写 ({{ enumOverrides.length }})</div>
          <div v-if="enumOverrides.length === 0" class="vfk-empty">
            暂无自定义字段枚举字典覆写。
          </div>
          <div v-else class="vfk-list">
            <div
              v-for="ov in enumOverrides"
              :key="ov.id"
              class="vfk-auto-card"
              :class="{ disabled: !ov.enabled }"
            >
              <div class="vfk-auto-head">
                <label class="vfk-rule-main">
                  <input
                    type="checkbox"
                    :checked="ov.enabled"
                    @change="toggleEnumOverride(ov.id)"
                  />
                  <code class="vfk-rule-expr">{{ ov.tablePattern }}.{{ ov.columnName }}</code>
                  <span v-if="ov.note" class="vfk-rule-note">{{ ov.note }}</span>
                </label>
                <button
                  type="button"
                  class="btn btn-sm vfk-del-btn"
                  @click="removeEnumOverride(ov.id)"
                >
                  删除
                </button>
              </div>
              <div class="vfk-chip-row">
                <span v-for="e in ov.entries" :key="`ov-${ov.id}-${e.code}`" class="vfk-dict-chip">
                  <code>{{ e.code }}</code> → {{ e.label }}
                </span>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div class="vfk-footer">
        <span class="vfk-footer-hint">配置保存在本地工作区，实时生效于网格主从子表、外键跳转、内联译文与下拉编辑</span>
        <button type="button" class="btn btn-sm btn-primary" @click="emit('close')">完成</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.vfk-backdrop {
  z-index: 130;
}

.vfk-card {
  width: min(820px, 94vw);
  max-height: 86vh;
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.vfk-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 16px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
}

.vfk-title-wrap {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.vfk-title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.vfk-subtitle {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.vfk-tabs {
  display: flex;
  gap: 6px;
  padding: 8px 16px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-elevated);
}

.vfk-tab-btn {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-size: 12px;
  padding: 5px 12px;
  cursor: pointer;
}

.vfk-tab-btn.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}

.vfk-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  background: var(--bg-editor);
}

.vfk-section {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.vfk-section-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}

.vfk-form-card {
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
}

.vfk-preset-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.vfk-preset-chip {
  border: 1px dashed var(--border-strong);
  border-radius: 999px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 3px 10px;
  cursor: pointer;
}

.vfk-preset-chip:hover {
  border-color: var(--accent);
  color: var(--accent);
  background: var(--accent-soft);
}

.vfk-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.vfk-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.vfk-input-row {
  display: flex;
  gap: 4px;
}

.vfk-input-row .field {
  flex: 1;
  min-width: 0;
}

.vfk-textarea {
  font-family: var(--font-mono);
  font-size: 11.5px;
  resize: vertical;
}

.vfk-form-footer {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
}

.vfk-note-input {
  flex: 1;
}

.vfk-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.vfk-rule-row,
.vfk-auto-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-elevated);
}

.vfk-rule-row {
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
}

.vfk-rule-row.disabled,
.vfk-auto-card.disabled {
  opacity: 0.55;
}

.vfk-rule-main {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
  cursor: pointer;
}

.vfk-rule-expr,
.vfk-mono {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--text-primary);
}

.vfk-rule-note {
  font-size: 11px;
  color: var(--text-muted);
}

.vfk-auto-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.vfk-comment-raw {
  flex: 1;
  min-width: 120px;
  font-size: 11px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vfk-chip-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
}

.vfk-preview-label {
  font-size: 11px;
  color: var(--text-secondary);
}

.vfk-dict-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  border-radius: 6px;
  font-size: 11px;
  background: var(--bg-control);
  color: var(--text-primary);
}

.vfk-dict-chip.preview {
  background: var(--accent-soft);
  color: var(--accent);
}

.vfk-dict-chip code {
  font-family: var(--font-mono);
  font-weight: 600;
}

.vfk-del-btn {
  color: var(--prod);
  flex-shrink: 0;
}

.vfk-empty {
  padding: 16px 12px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
  border: 1px dashed var(--border);
  border-radius: 7px;
}

.vfk-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 16px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
}

.vfk-footer-hint {
  font-size: 11px;
  color: var(--text-secondary);
}
</style>
