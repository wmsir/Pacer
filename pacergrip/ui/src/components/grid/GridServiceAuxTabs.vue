<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue';
import { useI18n } from '../../i18n';
import QueryHistoryPanel from '../QueryHistoryPanel.vue';
import { IS_MAC } from '../../utils/keymap';
import type {
  ConnectionProfile,
  QueryHistoryEntry,
  ScriptAnalysis,
  WorkspaceProject,
} from '../../api/ipc';
import type { ConsoleLogEntry } from '../ResultGrid.vue';

const props = defineProps<{
  activeServiceTab: 'result' | 'output' | 'ddl' | 'history' | 'problems';
  minimized?: boolean;
  executing?: boolean;
  projects: WorkspaceProject[];
  connections: ConnectionProfile[];
  activeProfileName?: string;
  activeDbName?: string;
  consoleLogs: ConsoleLogEntry[];
  ddlText: string;
  ddlTitle: string;
  historyEntries: QueryHistoryEntry[];
  astAnalysis: ScriptAnalysis | null;
  currentEngineKey?: string;
  currentDbName?: string;
}>();

const emit = defineEmits<{
  (e: 'clear-console-logs', projectId: string): void;
  (e: 'run-console-sql', sql: string): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (e: 'jump-to-editor-range', payload: { tabId?: string; from: number; to: number }): void;
  (e: 'load-history-sql', entry: QueryHistoryEntry): void;
  (e: 'toggle-history-pin', entry: QueryHistoryEntry): void;
  (e: 'delete-history-entry', entry: QueryHistoryEntry): void;
  (e: 'rerun-history-sql', entry: QueryHistoryEntry): void;
  (e: 'archive-history-sql', entry: QueryHistoryEntry, projectName: string): void;
  (e: 'update:error-log-count', count: number): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const { t } = useI18n();

// ==================== Shared Project Helpers (O(1) Indexed Maps) ====================
const defaultProjectId = computed(() => props.projects[0]?.id || 'default-project');

const projectByIdMap = computed(() => {
  const m = new Map<string, WorkspaceProject>();
  for (const p of props.projects) m.set(p.id, p);
  return m;
});

const connectionByIdMap = computed(() => {
  const m = new Map<string, ConnectionProfile>();
  for (const c of props.connections) m.set(c.id, c);
  return m;
});

function connectionProjectId(conn: ConnectionProfile): string {
  return conn.projectId || defaultProjectId.value;
}

function connectionsInProject(pid: string): ConnectionProfile[] {
  return props.connections.filter((c) => connectionProjectId(c) === pid);
}

function projectNameById(pid?: string | null): string {
  if (!pid) return props.projects[0]?.name ?? '默认项目';
  return projectByIdMap.value.get(pid)?.name ?? '默认项目';
}

function projectColorById(pid?: string | null): string {
  if (!pid) return props.projects[0]?.color || 'var(--accent)';
  return projectByIdMap.value.get(pid)?.color || 'var(--accent)';
}

async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', t('copiedNotice'));
  } catch {
    emit('notify', '剪贴板复制失败');
  }
}

// ==================== Unified Output Console (Windowed + Debounced) ====================
const logProjectFilter = ref<string>('ALL');
const logProfileFilter = ref<string>('ALL');
const logOnlyErrors = ref<boolean>(false);
const logSearchText = ref<string>('');
const debouncedLogSearch = ref<string>('');
let logSearchTimer: number | null = null;
watch(logSearchText, (next) => {
  if (logSearchTimer !== null) {
    window.clearTimeout(logSearchTimer);
    logSearchTimer = null;
  }
  if (!next.trim()) {
    debouncedLogSearch.value = '';
    return;
  }
  logSearchTimer = window.setTimeout(() => {
    logSearchTimer = null;
    debouncedLogSearch.value = logSearchText.value;
  }, 120);
});

const visibleConsoleLogLimit = ref<number>(200);
const quickConsoleSql = ref<string>('');
const consoleScrollEl = ref<HTMLDivElement | null>(null);

const logScopedEntries = computed(() =>
  props.consoleLogs.filter((entry) => {
    const pid = entry.projectId || defaultProjectId.value;
    if (logProjectFilter.value !== 'ALL' && pid !== logProjectFilter.value) return false;
    if (logProfileFilter.value !== 'ALL' && entry.profileId !== logProfileFilter.value) return false;
    return true;
  }),
);

const errorLogCount = computed(
  () => logScopedEntries.value.filter((l) => l.level === 'error').length,
);

watch(
  errorLogCount,
  (count) => {
    emit('update:error-log-count', count);
  },
  { immediate: true },
);

const filteredConsoleLogs = computed(() => {
  if (props.minimized || props.activeServiceTab !== 'output') return [];
  const q = debouncedLogSearch.value.trim().toLowerCase();
  return logScopedEntries.value.filter((entry) => {
    if (logOnlyErrors.value && entry.level !== 'error') return false;
    if (q) {
      const hay = `${projectNameById(entry.projectId)} ${entry.profileName} ${entry.dbName ?? ''} ${entry.summary} ${entry.detail ?? ''}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

const visibleConsoleLogs = computed(() => {
  const list = filteredConsoleLogs.value;
  if (list.length <= visibleConsoleLogLimit.value) return list;
  return list.slice(list.length - visibleConsoleLogLimit.value);
});

watch([logProjectFilter, () => props.projects, () => props.connections], () => {
  if (
    logProjectFilter.value !== 'ALL' &&
    !props.projects.some((p) => p.id === logProjectFilter.value)
  ) {
    logProjectFilter.value = 'ALL';
  }
  if (logProfileFilter.value !== 'ALL') {
    const visibleConns =
      logProjectFilter.value === 'ALL'
        ? props.connections
        : connectionsInProject(logProjectFilter.value);
    if (!visibleConns.some((c) => c.id === logProfileFilter.value)) {
      logProfileFilter.value = 'ALL';
    }
  }
});

function formatLogEntryAsText(entry: ConsoleLogEntry): string {
  const proj = projectNameById(entry.projectId);
  const scope = entry.dbName ? `${entry.profileName}/${entry.dbName}` : entry.profileName;
  const tag = entry.level.toUpperCase();
  const head = `[${entry.timestamp}] [${tag}] [${proj} · ${scope}] ${entry.summary}`;
  return entry.detail ? `${head}\n${entry.detail}` : head;
}

function copyAllFilteredLogs() {
  const text = filteredConsoleLogs.value.map(formatLogEntryAsText).join('\n\n');
  if (!text) return;
  void copyText(text);
}

function copyOnlyErrorLogs() {
  const text = logScopedEntries.value
    .filter((e) => e.level === 'error')
    .map(formatLogEntryAsText)
    .join('\n\n');
  if (!text) {
    emit('notify', '当前筛选范围内暂无报错日志');
    return;
  }
  void copyText(text);
}

function jumpToLogError(entry: ConsoleLogEntry) {
  if (entry.errorFrom === undefined) return;
  emit('jump-to-editor-range', {
    tabId: entry.sourceTabId,
    from: entry.errorFrom,
    to: entry.errorTo ?? entry.errorFrom,
  });
}

function toggleLogOnlyErrors() {
  logOnlyErrors.value = !logOnlyErrors.value;
}

function loadMoreConsoleLogs() {
  visibleConsoleLogLimit.value += 200;
}

function submitQuickConsoleSql(ev?: Event) {
  if (ev instanceof KeyboardEvent && ev.isComposing) return;
  const sql = quickConsoleSql.value.trim();
  if (!sql) return;
  if (props.executing) {
    emit('notify', '当前已有查询正在执行，请稍候或先点击停止', 'warn');
    return;
  }
  if (!props.activeProfileName) {
    emit('notify', '请先在顶部工具栏选择一个目标数据源', 'warn');
    return;
  }
  emit('run-console-sql', sql);
  quickConsoleSql.value = '';
}

function scrollConsoleToBottom() {
  if (consoleScrollEl.value) {
    consoleScrollEl.value.scrollTop = consoleScrollEl.value.scrollHeight;
  }
}

defineExpose({ scrollConsoleToBottom });

// ==================== History Filtering (Windowed + O(1) Lookup + Debounced) ====================
const historyViewMode = ref<'session' | 'audit'>('session');
const historyProjectFilter = ref<string>('ALL');
const historyProfileFilter = ref<string>('ALL');
const historyStatusFilter = ref<'ALL' | 'OK' | 'ERR'>('ALL');
const historyPinnedOnly = ref<boolean>(false);
const historyDateRange = ref<'all' | 'today' | '7d' | '30d'>('all');
const historySearchText = ref<string>('');
const debouncedHistorySearch = ref<string>('');
let historySearchTimer: number | null = null;
const HISTORY_PAGE_STEP = 120;
const visibleHistoryLimit = ref<number>(HISTORY_PAGE_STEP);

watch(historySearchText, (next) => {
  if (historySearchTimer !== null) {
    window.clearTimeout(historySearchTimer);
    historySearchTimer = null;
  }
  if (!next.trim()) {
    debouncedHistorySearch.value = '';
    visibleHistoryLimit.value = HISTORY_PAGE_STEP;
    return;
  }
  historySearchTimer = window.setTimeout(() => {
    historySearchTimer = null;
    debouncedHistorySearch.value = historySearchText.value;
    visibleHistoryLimit.value = HISTORY_PAGE_STEP;
  }, 120);
});

watch(
  [historyProjectFilter, historyProfileFilter, historyStatusFilter, historyPinnedOnly, historyDateRange],
  () => {
    visibleHistoryLimit.value = HISTORY_PAGE_STEP;
  },
);

function resolveHistoryProjectId(entry: QueryHistoryEntry): string {
  if (entry.projectId) return entry.projectId;
  const conn = connectionByIdMap.value.get(entry.profileId);
  return conn?.projectId || defaultProjectId.value;
}

const legacyHistoryProfiles = computed(() => {
  if (props.minimized || props.activeServiceTab !== 'history') return [];
  const activeMap = connectionByIdMap.value;
  const map = new Map<string, string>();
  for (const h of props.historyEntries) {
    if (activeMap.has(h.profileId)) continue;
    const pid = resolveHistoryProjectId(h);
    if (historyProjectFilter.value === 'ALL' || pid === historyProjectFilter.value) {
      if (!map.has(h.profileId)) {
        map.set(h.profileId, `${h.profileName} (已移除)`);
      }
    }
  }
  return [...map.entries()].map(([id, name]) => ({ id, name }));
});

watch([historyProjectFilter, () => props.projects, () => props.connections], () => {
  if (
    historyProjectFilter.value !== 'ALL' &&
    !props.projects.some((p) => p.id === historyProjectFilter.value)
  ) {
    historyProjectFilter.value = 'ALL';
  }
  if (historyProfileFilter.value !== 'ALL') {
    const activeVisible =
      historyProjectFilter.value === 'ALL'
        ? props.connections
        : connectionsInProject(historyProjectFilter.value);
    const hasMatch =
      activeVisible.some((c) => c.id === historyProfileFilter.value) ||
      legacyHistoryProfiles.value.some((c) => c.id === historyProfileFilter.value);
    if (!hasMatch) {
      historyProfileFilter.value = 'ALL';
    }
  }
});

const filteredHistoryEntries = computed(() => {
  if (props.minimized || props.activeServiceTab !== 'history') return [];
  const q = debouncedHistorySearch.value.trim().toLowerCase();
  const nowMs = Date.now();
  const todayStart = new Date();
  todayStart.setHours(0, 0, 0, 0);
  const cutoffMs =
    historyDateRange.value === 'today'
      ? todayStart.getTime()
      : historyDateRange.value === '7d'
        ? nowMs - 7 * 86_400_000
        : historyDateRange.value === '30d'
          ? nowMs - 30 * 86_400_000
          : 0;

  const pinned: QueryHistoryEntry[] = [];
  const regular: QueryHistoryEntry[] = [];
  for (let i = 0; i < props.historyEntries.length; i += 1) {
    const item = props.historyEntries[i];
    const pid = resolveHistoryProjectId(item);
    if (historyProjectFilter.value !== 'ALL' && pid !== historyProjectFilter.value) continue;
    if (historyProfileFilter.value !== 'ALL' && item.profileId !== historyProfileFilter.value) {
      continue;
    }
    if (historyStatusFilter.value === 'OK' && !item.success) continue;
    if (historyStatusFilter.value === 'ERR' && item.success) continue;
    if (historyPinnedOnly.value && !item.pinned) continue;
    if (cutoffMs > 0) {
      const ts = Date.parse(item.timestamp.replace(' ', 'T'));
      if (Number.isFinite(ts) && ts < cutoffMs) continue;
    }
    if (q) {
      const hay = `${projectNameById(pid)} ${item.profileName} ${item.database ?? ''} ${item.sql} ${item.errorMessage ?? ''}`.toLowerCase();
      if (!hay.includes(q)) continue;
    }
    if (item.pinned) pinned.push(item);
    else regular.push(item);
  }

  return pinned.length > 0 ? pinned.concat(regular) : regular;
});

const visibleHistoryEntries = computed(() => {
  const list = filteredHistoryEntries.value;
  return list.length > visibleHistoryLimit.value
    ? list.slice(0, visibleHistoryLimit.value)
    : list;
});

const astWarnings = computed(
  () => props.astAnalysis?.statements.flatMap((s) => s.warnings) ?? [],
);

function setHistoryViewMode(mode: 'session' | 'audit') {
  historyViewMode.value = mode;
}

function loadMoreHistoryEntries() {
  visibleHistoryLimit.value += HISTORY_PAGE_STEP;
}

function showAllHistoryEntries() {
  visibleHistoryLimit.value = filteredHistoryEntries.value.length;
}

onBeforeUnmount(() => {
  if (logSearchTimer !== null) {
    window.clearTimeout(logSearchTimer);
    logSearchTimer = null;
  }
  if (historySearchTimer !== null) {
    window.clearTimeout(historySearchTimer);
    historySearchTimer = null;
  }
});
</script>

<template>
  <!-- ==================== 2. Unified Project Output Console (Copyable + Red Errors) ==================== -->
  <template v-if="activeServiceTab === 'output'">
    <div class="console-toolbar">
      <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
        <select
          v-model="logProjectFilter"
          class="field"
          style="width: auto; max-width: 175px; padding: 2px 6px; font-size: 11.5px"
          title="按项目筛选控制台日志（默认全部项目）"
        >
          <option value="ALL">全部项目</option>
          <option v-for="proj in projects" :key="proj.id" :value="proj.id">
            {{ proj.name }}
          </option>
        </select>

        <select
          v-model="logProfileFilter"
          class="field"
          style="width: auto; max-width: 195px; padding: 2px 6px; font-size: 11.5px"
          title="按数据源筛选控制台日志"
        >
          <option value="ALL">全部数据源</option>
          <template v-if="logProjectFilter === 'ALL' && projects.length > 1">
            <optgroup v-for="proj in projects" :key="proj.id" :label="proj.name">
              <option
                v-for="conn in connectionsInProject(proj.id)"
                :key="conn.id"
                :value="conn.id"
              >
                {{ conn.name }}
              </option>
            </optgroup>
          </template>
          <template v-else>
            <option
              v-for="conn in logProjectFilter === 'ALL' ? connections : connectionsInProject(logProjectFilter)"
              :key="conn.id"
              :value="conn.id"
            >
              {{ conn.name }}
            </option>
          </template>
        </select>

        <button
          type="button"
          class="icon-btn compact"
          :class="{ active: logOnlyErrors }"
          @click="toggleLogOnlyErrors"
        >
          {{ t('onlyErrors') }} ({{ errorLogCount }})
        </button>

        <input
          v-model="logSearchText"
          class="field"
          style="width: 170px; padding: 2px 8px; font-size: 11.5px; height: 26px"
          placeholder="搜索日志或报错..."
        />
      </div>

      <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
        <button
          type="button"
          class="btn btn-sm"
          :disabled="filteredConsoleLogs.length === 0"
          @click="copyAllFilteredLogs"
        >
          {{ t('copyAllLogs') }}
        </button>
        <button
          type="button"
          class="btn btn-sm btn-danger"
          :disabled="errorLogCount === 0"
          @click="copyOnlyErrorLogs"
        >
          {{ t('copyErrorLogs') }}
        </button>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="logScopedEntries.length === 0"
          @click="emit('clear-console-logs', logProjectFilter)"
        >
          {{ t('clearLogs') }}
        </button>
      </div>
    </div>

    <div ref="consoleScrollEl" class="console-output-area">
      <div v-if="filteredConsoleLogs.length === 0" class="empty-state" style="padding: 12px 4px">
        当前筛选范围内尚无控制台执行日志。所有项目及数据源的 SQL 执行、结果集修改提交与报错都会汇总展示在这里，支持鼠标划选与一键复制。
      </div>

      <div
        v-if="filteredConsoleLogs.length > visibleConsoleLogs.length"
        style="display: flex; align-items: center; justify-content: center; gap: 8px; padding: 6px 8px"
      >
        <button type="button" class="btn btn-sm" @click="loadMoreConsoleLogs">
          加载更早日志（当前显示最新 {{ visibleConsoleLogs.length }} / {{ filteredConsoleLogs.length }} 条）
        </button>
      </div>

      <div
        v-for="entry in visibleConsoleLogs"
        :key="entry.id"
        class="log-entry"
        :class="`level-${entry.level}`"
      >
        <div class="log-entry-head">
          <span class="log-ts">[{{ entry.timestamp }}]</span>
          <span class="pill pill-neutral" style="display: inline-flex; align-items: center; gap: 4px">
            <span
              class="project-dot"
              :style="{ background: projectColorById(entry.projectId), width: '6px', height: '6px' }"
            />
            {{ projectNameById(entry.projectId) }}
          </span>
          <span class="log-source-badge">
            {{ entry.dbName ? `${entry.profileName} / ${entry.dbName}` : entry.profileName }}
          </span>
          <span v-if="entry.level === 'error'" class="pill pill-prod">ERROR</span>
          <span v-else-if="entry.level === 'success'" class="pill pill-dev">OK</span>
          <span v-else-if="entry.level === 'warn'" class="pill pill-test">WARN</span>
          <span style="font-weight: 500">{{ entry.summary }}</span>

          <div class="log-entry-actions">
            <button
              type="button"
              class="cell-inline-btn"
              title="复制该条日志"
              @click="copyText(formatLogEntryAsText(entry))"
            >
              复制
            </button>
            <button
              v-if="entry.level === 'error' && entry.errorFrom !== undefined"
              type="button"
              class="cell-inline-btn"
              style="color: var(--prod)"
              title="在 SQL 编辑器中定位报错位置"
              @click="jumpToLogError(entry)"
            >
              定位错误
            </button>
            <button
              v-if="entry.level === 'sql' && entry.detail"
              type="button"
              class="cell-inline-btn"
              title="发送到查询编辑器"
              @click="emit('send-sql-to-editor', entry.detail)"
            >
              打开编辑器
            </button>
          </div>
        </div>
        <pre v-if="entry.detail" class="log-detail">{{ entry.detail }}</pre>
      </div>
    </div>

    <!-- Quick Paste & Run Bar inside Console -->
    <div class="console-paste-bar">
      <span style="font-size: 11.5px; color: var(--text-secondary); white-space: nowrap">
        快捷执行
      </span>
      <span
        class="pill"
        :class="activeProfileName ? 'pill-neutral' : 'pill-test'"
        style="white-space: nowrap; flex-shrink: 0"
        :title="
          activeProfileName
            ? `当前目标数据源: ${activeProfileName}${activeDbName ? ` / ${activeDbName}` : ''}`
            : '请先在顶部工具栏选择一个目标数据源'
        "
      >
        {{
          activeProfileName
            ? activeDbName
              ? `${activeProfileName} / ${activeDbName}`
              : activeProfileName
            : '未选数据源'
        }}
      </span>
      <input
        v-model="quickConsoleSql"
        class="field"
        style="font-family: var(--font-mono); padding: 4px 10px; font-size: 12px"
        :placeholder="`可直接 ${IS_MAC ? '⌘+V' : 'Ctrl+V'} 粘贴单条 SQL 并按 Enter 在当前数据源执行...`"
        @keydown.enter="submitQuickConsoleSql($event)"
      />
      <button
        type="button"
        class="btn btn-sm btn-primary"
        :disabled="!quickConsoleSql.trim() || executing"
        @click="submitQuickConsoleSql()"
      >
        执行
      </button>
    </div>
  </template>

  <!-- ==================== 3. DDL Tab ==================== -->
  <template v-else-if="activeServiceTab === 'ddl'">
    <div class="grid-toolbar">
      <span style="font-weight: 600">{{ ddlTitle || t('ddlLabel') }}</span>
      <button v-if="ddlText" type="button" class="btn btn-sm" @click="copyText(ddlText)">
        {{ t('copyDdl') }}
      </button>
    </div>
    <div style="flex: 1; overflow: auto; padding: 10px; background: var(--bg-editor)">
      <pre class="code-viewer" style="border: none; padding: 0">{{
        ddlText || '在左侧数据库树右键数据表并选择「查看建表 DDL」以显示建表语句。'
      }}</pre>
    </div>
  </template>

  <!-- ==================== 4. History Tab (Filterable by Project & Data Source) ==================== -->
  <template v-else-if="activeServiceTab === 'history'">
    <div class="console-toolbar" style="justify-content: space-between">
      <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
        <div style="display: inline-flex; gap: 2px; padding: 2px; border-radius: 7px; background: var(--bg-control)">
          <button
            type="button"
            class="icon-btn compact"
            :class="{ active: historyViewMode === 'session' }"
            @click="setHistoryViewMode('session')"
          >
            会话历史 ({{ historyEntries.length }})
          </button>
          <button
            type="button"
            class="icon-btn compact"
            :class="{ active: historyViewMode === 'audit' }"
            @click="setHistoryViewMode('audit')"
          >
            本地审计与最小权限模板
          </button>
        </div>
        <template v-if="historyViewMode === 'session'">
          <select
            v-model="historyProjectFilter"
            class="field"
            style="width: auto; max-width: 175px; padding: 2px 6px; font-size: 11.5px"
            title="按项目筛选执行历史（与左侧项目列表一致）"
          >
            <option value="ALL">全部项目</option>
            <option v-for="proj in projects" :key="proj.id" :value="proj.id">
              {{ proj.name }}
            </option>
          </select>

          <select
            v-model="historyProfileFilter"
            class="field"
            style="width: auto; max-width: 195px; padding: 2px 6px; font-size: 11.5px"
            title="按数据源筛选执行历史"
          >
            <option value="ALL">全部数据源</option>
            <template v-if="historyProjectFilter === 'ALL' && projects.length > 1">
              <optgroup v-for="proj in projects" :key="proj.id" :label="proj.name">
                <option
                  v-for="conn in connectionsInProject(proj.id)"
                  :key="conn.id"
                  :value="conn.id"
                >
                  {{ conn.name }}
                </option>
              </optgroup>
            </template>
            <template v-else>
              <option
                v-for="conn in historyProjectFilter === 'ALL' ? connections : connectionsInProject(historyProjectFilter)"
                :key="conn.id"
                :value="conn.id"
              >
                {{ conn.name }}
              </option>
            </template>
            <option v-for="opt in legacyHistoryProfiles" :key="opt.id" :value="opt.id">
              {{ opt.name }}
            </option>
          </select>

          <select
            v-model="historyStatusFilter"
            class="field"
            style="width: auto; padding: 2px 6px; font-size: 11.5px"
            title="按执行状态筛选"
          >
            <option value="ALL">全部状态</option>
            <option value="OK">仅成功</option>
            <option value="ERR">仅失败</option>
          </select>

          <select
            v-model="historyDateRange"
            class="field"
            style="width: auto; padding: 2px 6px; font-size: 11.5px"
            title="按时间范围筛选"
          >
            <option value="all">全部时间</option>
            <option value="today">今天</option>
            <option value="7d">近 7 天</option>
            <option value="30d">近 30 天</option>
          </select>

          <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 12px; cursor: pointer">
            <input v-model="historyPinnedOnly" type="checkbox" />
            <span>仅置顶收藏</span>
          </label>

          <input
            v-model="historySearchText"
            class="field"
            style="width: 185px; padding: 2px 8px; font-size: 12px; height: 26px"
            placeholder="搜索历史 SQL / 报错..."
          />
        </template>
      </div>

      <span v-if="historyViewMode === 'session'" style="font-size: 11.5px; color: var(--text-secondary)">
        显示 {{ filteredHistoryEntries.length }} / {{ historyEntries.length }} 条记录
      </span>
    </div>

    <QueryHistoryPanel
      v-if="historyViewMode === 'audit'"
      :active-dialect="currentEngineKey"
      :active-database="currentDbName"
      @load-sql="(sql) => emit('send-sql-to-editor', sql)"
      @notify="(msg) => emit('notify', msg)"
    />

    <div v-else-if="filteredHistoryEntries.length === 0" class="empty-state">
      {{ historyEntries.length === 0 ? t('emptyHistoryHint') : '当前筛选条件下无匹配的执行历史记录。' }}
    </div>
    <div v-else class="grid-scroll">
      <table class="dg-grid">
        <thead>
          <tr>
            <th style="width: 148px">时间</th>
            <th style="width: 115px">项目</th>
            <th style="width: 158px">数据源 / 库</th>
            <th style="width: 68px">状态</th>
            <th style="width: 78px">耗时</th>
            <th>SQL 语句（点击载入编辑器）</th>
            <th style="width: 224px">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="item in visibleHistoryEntries"
            :key="item.id"
            style="cursor: pointer"
            @click="emit('load-history-sql', item)"
          >
            <td>{{ item.timestamp }}</td>
            <td>
              <span class="pill pill-neutral">
                {{ projectNameById(resolveHistoryProjectId(item)) }}
              </span>
            </td>
            <td>{{ item.profileName }}{{ item.database ? ` / ${item.database}` : '' }}</td>
            <td>
              <span class="pill" :class="item.success ? 'pill-dev' : 'pill-prod'">
                {{ item.success ? '成功' : '失败' }}
              </span>
            </td>
            <td class="num-cell">{{ item.durationMs }} ms</td>
            <td :title="item.errorMessage ? `${item.sql}\n\nERROR: ${item.errorMessage}` : item.sql">
              <span v-if="item.pinned" class="pill pill-test" style="margin-right: 6px">置顶</span>
              <span>{{ item.sql }}</span>
              <span
                v-if="!item.success && item.errorMessage"
                style="color: var(--prod); margin-left: 8px; font-weight: 500"
              >
                {{ item.errorMessage }}
              </span>
            </td>
            <td @click.stop>
              <div class="history-action-group">
                <button
                  type="button"
                  class="history-action-btn"
                  :class="{ active: item.pinned }"
                  :title="item.pinned ? '取消置顶' : '置顶收藏'"
                  @click="emit('toggle-history-pin', item)"
                >
                  {{ item.pinned ? '已置顶' : '置顶' }}
                </button>
                <button
                  type="button"
                  class="history-action-btn"
                  title="直接重新执行该 SQL"
                  @click="emit('rerun-history-sql', item)"
                >
                  运行
                </button>
                <button
                  type="button"
                  class="history-action-btn"
                  title="复制 SQL"
                  @click="copyText(item.sql)"
                >
                  复制
                </button>
                <button
                  type="button"
                  class="history-action-btn"
                  title="添加到文档（附用途描述）"
                  @click="emit('archive-history-sql', item, projectNameById(resolveHistoryProjectId(item)))"
                >
                  存文档
                </button>
                <button
                  type="button"
                  class="history-action-btn danger"
                  title="删除此条历史"
                  @click="emit('delete-history-entry', item)"
                >
                  删除
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div
        v-if="filteredHistoryEntries.length > visibleHistoryEntries.length"
        style="display: flex; align-items: center; justify-content: center; gap: 8px; padding: 10px 12px"
      >
        <button type="button" class="btn btn-sm" @click="loadMoreHistoryEntries">
          加载更多历史（已显示 {{ visibleHistoryEntries.length }} / {{ filteredHistoryEntries.length }} 条）
        </button>
        <button type="button" class="btn btn-sm" @click="showAllHistoryEntries">
          显示全部
        </button>
      </div>
    </div>
  </template>

  <!-- ==================== 5. AST Inspections / Problems Tab ==================== -->
  <template v-else-if="activeServiceTab === 'problems'">
    <div style="flex: 1; overflow: auto; padding: 10px">
      <div v-if="!astAnalysis" class="empty-state">暂无 SQL 检查结果。</div>
      <template v-else>
        <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 10px">
          <span class="pill pill-neutral">分类: {{ astAnalysis.overallKind }}</span>
          <span class="pill" :class="astAnalysis.requiresTicket ? 'pill-prod' : 'pill-dev'">
            {{ astAnalysis.requiresTicket ? '含变更/高危语句' : '只读安全' }}
          </span>
          <span style="font-size: 11px; color: var(--text-secondary)">
            共解析 {{ astAnalysis.statements.length }} 条 SQL 语句
          </span>
        </div>

        <div v-if="astWarnings.length === 0" class="empty-state" style="padding: 8px 0">
          ✓ 未检测到高危 SQL 规则告警。
        </div>
        <div
          v-for="(w, idx) in astWarnings"
          :key="idx"
          style="
            display: flex;
            align-items: center;
            gap: 8px;
            padding: 7px 10px;
            margin-bottom: 6px;
            border-radius: 5px;
            border: 1px solid var(--border);
            background: var(--bg-chrome);
          "
        >
          <span
            class="pill"
            :class="w.level === 'CRITICAL' || w.level === 'HIGH' ? 'pill-prod' : 'pill-test'"
          >
            {{ w.level }}
          </span>
          <strong>{{ w.code }}</strong>
          <span style="color: var(--text-secondary)">{{ w.message }}</span>
        </div>
      </template>
    </div>
  </template>
</template>
