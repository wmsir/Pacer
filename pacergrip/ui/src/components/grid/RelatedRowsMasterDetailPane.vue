<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import {
  relatedRowsDrillDown,
  type RelatedRowsDrillResultDto,
  type RelatedRowsLinkResultDto,
  type VirtualFkRuleInputDto,
} from '../../api/ipc';
import type { VirtualFkRule } from '../../utils/virtualFkAndDict';

const props = defineProps<{
  visible: boolean;
  profileId: string;
  dbName: string;
  tableName: string;
  engineKey: string;
  masterRow: Record<string, unknown> | null;
  masterRowIndex: number;
  virtualFkRules?: VirtualFkRule[];
  initialDirection?: 'both' | 'parents' | 'children';
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'open-virtual-fk-modal'): void;
  (e: 'open-link-as-tab', link: RelatedRowsLinkResultDto): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const loading = ref(false);
const errorMsg = ref<string | null>(null);
const drillResult = ref<RelatedRowsDrillResultDto | null>(null);
const directionFilter = ref<'both' | 'parents' | 'children'>('both');
const selectedLinkKey = ref('');
const limitPerRelation = ref(100);

let reqSeq = 0;
let debounceTimer: number | null = null;

function linkKeyOf(link: RelatedRowsLinkResultDto): string {
  return `${link.relationKind}:${link.sourceTable}.${link.sourceColumn}->${link.targetTable}.${link.targetColumn}`;
}

const allLinks = computed<RelatedRowsLinkResultDto[]>(() => {
  const res = drillResult.value;
  if (!res) return [];
  if (directionFilter.value === 'parents') return res.parentLinks;
  if (directionFilter.value === 'children') return res.childLinks;
  return [...res.parentLinks, ...res.childLinks];
});

const parentCount = computed(() => drillResult.value?.parentLinks.length ?? 0);
const childCount = computed(() => drillResult.value?.childLinks.length ?? 0);

const activeLink = computed<RelatedRowsLinkResultDto | null>(() => {
  const list = allLinks.value;
  if (list.length === 0) return null;
  if (selectedLinkKey.value) {
    const matched = list.find((l) => linkKeyOf(l) === selectedLinkKey.value);
    if (matched) return matched;
  }
  return list[0];
});

function formatCellValue(v: unknown): string {
  if (v === null || v === undefined) return 'NULL';
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v);
    } catch {
      return String(v);
    }
  }
  return String(v);
}

function isNumericVal(v: unknown): boolean {
  return typeof v === 'number' && Number.isFinite(v);
}

function mapVirtualFks(): VirtualFkRuleInputDto[] {
  return (props.virtualFkRules ?? [])
    .filter((r) => r.enabled)
    .map((r) => ({
      fromTable: r.sourceTablePattern,
      fromColumn: r.sourceColumn,
      toTable: r.targetTable,
      toColumn: r.targetColumn,
    }));
}

async function runDrillDownNow() {
  if (!props.visible) return;
  if (!props.profileId || !props.tableName || !props.masterRow) {
    drillResult.value = null;
    errorMsg.value = props.tableName
      ? '请先在主表结果网格中选择任意一行记录'
      : '当前结果集未绑定具体数据表，无法自动发现外键关联';
    return;
  }

  reqSeq += 1;
  const mySeq = reqSeq;
  loading.value = true;
  errorMsg.value = null;

  try {
    const res = await relatedRowsDrillDown({
      profileId: props.profileId,
      dbName: props.dbName,
      tableName: props.tableName,
      rowValues: { ...props.masterRow },
      direction: 'both',
      limitPerRelation: limitPerRelation.value,
      virtualFks: mapVirtualFks(),
    });
    if (mySeq !== reqSeq) return;
    drillResult.value = res;
    if (
      selectedLinkKey.value &&
      ![...res.parentLinks, ...res.childLinks].some((l) => linkKeyOf(l) === selectedLinkKey.value)
    ) {
      selectedLinkKey.value = '';
    }
  } catch (err) {
    if (mySeq !== reqSeq) return;
    drillResult.value = null;
    errorMsg.value = err instanceof Error ? err.message : String(err);
  } finally {
    if (mySeq === reqSeq) loading.value = false;
  }
}

function scheduleReload(immediate = false) {
  if (debounceTimer !== null) {
    window.clearTimeout(debounceTimer);
    debounceTimer = null;
  }
  if (!props.visible) return;
  if (immediate) {
    void runDrillDownNow();
    return;
  }
  debounceTimer = window.setTimeout(() => {
    debounceTimer = null;
    void runDrillDownNow();
  }, 110);
}

function selectLink(link: RelatedRowsLinkResultDto) {
  selectedLinkKey.value = linkKeyOf(link);
}

function setDirection(dir: 'both' | 'parents' | 'children') {
  directionFilter.value = dir;
}

function openActiveLinkInFullTab() {
  if (!activeLink.value) return;
  emit('open-link-as-tab', activeLink.value);
}

async function copyExecutedSql() {
  const sql = activeLink.value?.sqlExecuted;
  if (!sql) return;
  try {
    await navigator.clipboard.writeText(sql);
    emit('notify', '已复制关联钻取 SQL', 'info');
  } catch {
    emit('notify', '复制 SQL 失败', 'warn');
  }
}

watch(
  () => props.initialDirection,
  (dir) => {
    if (dir) directionFilter.value = dir;
  },
  { immediate: true },
);

watch(
  () => [
    props.visible,
    props.profileId,
    props.dbName,
    props.tableName,
    props.masterRowIndex,
    props.masterRow,
  ],
  ([vis]) => {
    if (!vis) return;
    scheduleReload(false);
  },
  { immediate: true },
);

onBeforeUnmount(() => {
  if (debounceTimer !== null) {
    window.clearTimeout(debounceTimer);
    debounceTimer = null;
  }
});
</script>

<template>
  <div v-if="visible" class="rrmd-panel" aria-label="主从关联父子表联动面板">
    <div class="rrmd-header">
      <div class="rrmd-title-group">
        <span class="pill pill-accent">关联行钻取 F4</span>
        <span class="rrmd-master-badge mono">
          {{ tableName || '当前结果集' }} · 行 #{{ masterRowIndex + 1 }}
        </span>

        <div class="rrmd-dir-switch">
          <button
            type="button"
            class="rrmd-dir-btn"
            :class="{ active: directionFilter === 'both' }"
            @click="setDirection('both')"
          >
            全部 ({{ parentCount + childCount }})
          </button>
          <button
            type="button"
            class="rrmd-dir-btn"
            :class="{ active: directionFilter === 'parents' }"
            @click="setDirection('parents')"
          >
            ↑ 父表 ({{ parentCount }})
          </button>
          <button
            type="button"
            class="rrmd-dir-btn"
            :class="{ active: directionFilter === 'children' }"
            @click="setDirection('children')"
          >
            ↓ 子表 ({{ childCount }})
          </button>
        </div>
      </div>

      <div class="rrmd-actions">
        <span v-if="drillResult && !loading" class="rrmd-stats mono">
          {{ drillResult.durationMs }} ms
        </span>
        <button
          v-if="activeLink?.sqlExecuted"
          type="button"
          class="btn btn-sm"
          title="复制当前关联查询 SQL"
          @click="copyExecutedSql"
        >
          复制 SQL
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="loading"
          @click="scheduleReload(true)"
        >
          {{ loading ? '加载中...' : '刷新' }}
        </button>
        <button
          v-if="activeLink"
          type="button"
          class="btn btn-sm btn-primary"
          title="在新的完整结果页打开当前关联记录"
          @click="openActiveLinkInFullTab"
        >
          新结果页打开
        </button>
        <button
          type="button"
          class="btn btn-sm"
          title="管理客户端虚拟外键关联规则"
          @click="emit('open-virtual-fk-modal')"
        >
          虚拟外键
        </button>
        <button
          type="button"
          class="icon-btn compact"
          title="关闭主从关联面板"
          @click="emit('close')"
        >
          ×
        </button>
      </div>
    </div>

    <!-- Link Relation Tabs Strip -->
    <div v-if="allLinks.length > 0" class="rrmd-link-tabs">
      <button
        v-for="link in allLinks"
        :key="linkKeyOf(link)"
        type="button"
        class="rrmd-link-tab"
        :class="{ active: activeLink && linkKeyOf(activeLink) === linkKeyOf(link) }"
        :title="`${link.sourceTable}.${link.sourceColumn} = ${link.matchValue} -> ${link.targetTable}.${link.targetColumn}`"
        @click="selectLink(link)"
      >
        <span class="rrmd-kind-pill" :class="link.relationKind">
          {{ link.relationKind === 'parent' ? '↑ 父' : '↓ 子' }}
        </span>
        <span class="mono">{{ link.targetTable }}</span>
        <span class="rrmd-col-hint">({{ link.targetColumn }}={{ link.matchValue }})</span>
        <span class="rrmd-cnt-pill">{{ link.rowCount }}{{ link.truncated ? '+' : '' }}</span>
      </button>
    </div>

    <!-- Body -->
    <div class="rrmd-body">
      <div v-if="loading" class="rrmd-state">
        正在沿外键钻取 {{ tableName }} 第 #{{ masterRowIndex + 1 }} 行的上游父表与下游子表...
      </div>
      <div v-else-if="errorMsg" class="rrmd-state is-error">
        <span>{{ errorMsg }}</span>
        <button type="button" class="btn btn-sm" @click="emit('open-virtual-fk-modal')">
          配置虚拟外键
        </button>
      </div>
      <div v-else-if="allLinks.length === 0" class="rrmd-state">
        <span>
          {{ drillResult?.summary || `未发现表「${tableName}」的上下游外键关联记录。点击主表其他行将自动刷新，或配置虚拟外键关联。` }}
        </span>
        <button type="button" class="btn btn-sm btn-primary" @click="emit('open-virtual-fk-modal')">
          添加虚拟外键
        </button>
      </div>
      <div v-else-if="activeLink?.error" class="rrmd-state is-error">
        <span>{{ activeLink.error }}</span>
      </div>
      <div v-else-if="!activeLink || activeLink.rows.length === 0" class="rrmd-state">
        关联表 {{ activeLink?.targetTable }} 匹配 {{ activeLink?.targetColumn }} = {{ activeLink?.matchValue }} 返回 0 行
      </div>
      <div v-else class="rrmd-table-scroll">
        <table class="dg-grid rrmd-table">
          <thead>
            <tr>
              <th class="row-num">#</th>
              <th v-for="col in activeLink.columns" :key="`rrmd-h-${col}`">{{ col }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, rIdx) in activeLink.rows" :key="`rrmd-r-${rIdx}`">
              <td class="row-num">{{ rIdx + 1 }}</td>
              <td
                v-for="col in activeLink.columns"
                :key="`rrmd-c-${rIdx}-${col}`"
                :class="{ 'num-cell': isNumericVal(row[col]) }"
              >
                <span v-if="row[col] === null || row[col] === undefined" class="null-pill">&lt;NULL&gt;</span>
                <span v-else>{{ formatCellValue(row[col]) }}</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.rrmd-panel {
  border-top: 2px solid var(--accent);
  background: var(--bg-island);
  display: flex;
  flex-direction: column;
  height: 245px;
  min-height: 170px;
  flex-shrink: 0;
}

.rrmd-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.rrmd-title-group,
.rrmd-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.rrmd-master-badge {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.rrmd-dir-switch {
  display: inline-flex;
  padding: 2px;
  border-radius: 6px;
  background: var(--bg-control);
  gap: 2px;
}

.rrmd-dir-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 4px;
  cursor: pointer;
}

.rrmd-dir-btn.active {
  background: var(--bg-island);
  color: var(--accent);
  font-weight: 600;
}

.rrmd-stats {
  font-size: 11px;
  color: var(--text-muted);
}

.rrmd-link-tabs {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 5px 10px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  overflow-x: auto;
}

.rrmd-link-tab {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-island);
  color: var(--text-primary);
  border-radius: 6px;
  padding: 3px 8px;
  font-size: 11.5px;
  cursor: pointer;
  white-space: nowrap;
}

.rrmd-link-tab.active {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
}

.rrmd-kind-pill {
  padding: 0 5px;
  border-radius: 4px;
  font-size: 10px;
  font-weight: 600;
}

.rrmd-kind-pill.parent {
  background: var(--accent-soft);
  color: var(--accent);
}

.rrmd-kind-pill.child {
  background: var(--dev-bg);
  color: var(--dev);
}

.rrmd-col-hint {
  font-size: 10.5px;
  color: var(--text-muted);
}

.rrmd-cnt-pill {
  padding: 0 5px;
  border-radius: 999px;
  background: var(--bg-control);
  font-size: 10px;
  font-weight: 600;
}

.rrmd-body {
  flex: 1;
  min-height: 0;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.rrmd-state {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 16px;
  font-size: 12px;
  color: var(--text-muted);
}

.rrmd-state.is-error {
  color: var(--prod);
}

.rrmd-table-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.rrmd-table {
  width: 100%;
  font-size: 12px;
}

.mono {
  font-family: var(--font-mono);
}
</style>
