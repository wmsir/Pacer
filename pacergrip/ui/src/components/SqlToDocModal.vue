<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { pickSaveFilePath, pickTextFileToOpen } from '../api/ipc';
import IdeIcon from './IdeIcon.vue';
import {
  detectDocFormat,
  extractCommentSummaryFromSql,
  extractFileName,
  formatNowTimestamp,
  formatSqlDocEntry,
  type SqlDocFormat,
  type SqlDocInsertPosition,
} from '../utils/sqlDocArchive';

export interface SqlToDocContext {
  sql: string;
  projectName?: string;
  profileName?: string;
  database?: string;
  timestamp?: string;
  durationMs?: number | null;
  success?: boolean | null;
}

export interface SqlDocCandidate {
  path: string;
  title: string;
}

export interface SqlToDocSubmitPayload {
  targetPath: string;
  sql: string;
  title: string;
  description: string;
  position: SqlDocInsertPosition;
  includeMeta: boolean;
  openAfterSave: boolean;
  projectName?: string;
  profileName?: string;
  database?: string;
  timestamp?: string;
  durationMs?: number | null;
  success?: boolean | null;
}

const PREF_KEY = 'pacergrip.sqlToDocPrefs';

const props = defineProps<{
  visible: boolean;
  context: SqlToDocContext | null;
  openDocPaths: SqlDocCandidate[];
  workspaceDocPaths: SqlDocCandidate[];
  recentDocPaths: string[];
  saving: boolean;
  errorMessage: string | null;
  needsReauthorize: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'confirm', payload: SqlToDocSubmitPayload): void;
  (e: 'clear-error'): void;
}>();

const targetPath = ref('');
const titleInput = ref('');
const descriptionInput = ref('');
const sqlInput = ref('');
const insertPosition = ref<SqlDocInsertPosition>('append');
const includeMeta = ref(true);
const openAfterSave = ref(true);
const activePreviewTab = ref<'sql' | 'preview'>('sql');
const pickingFile = ref(false);
const descTextareaRef = ref<HTMLTextAreaElement | null>(null);

function loadPrefs() {
  try {
    const raw = localStorage.getItem(PREF_KEY);
    if (!raw) return;
    const parsed = JSON.parse(raw) as Partial<{
      position: SqlDocInsertPosition;
      includeMeta: boolean;
      openAfterSave: boolean;
    }>;
    if (parsed.position === 'append' || parsed.position === 'prepend') {
      insertPosition.value = parsed.position;
    }
    if (typeof parsed.includeMeta === 'boolean') includeMeta.value = parsed.includeMeta;
    if (typeof parsed.openAfterSave === 'boolean') openAfterSave.value = parsed.openAfterSave;
  } catch {
    // ignore corrupted storage
  }
}

function persistPrefs() {
  try {
    localStorage.setItem(
      PREF_KEY,
      JSON.stringify({
        position: insertPosition.value,
        includeMeta: includeMeta.value,
        openAfterSave: openAfterSave.value,
      }),
    );
  } catch {
    // ignore storage quota
  }
}

watch(
  () => [props.visible, props.context] as const,
  async ([vis, ctx]) => {
    if (!vis || !ctx) return;
    loadPrefs();
    sqlInput.value = ctx.sql || '';
    titleInput.value = '';
    descriptionInput.value = '';
    activePreviewTab.value = 'sql';
    emit('clear-error');

    // 自动预选上一次归档的文档，或首个已打开的文档，或工作区首个文档
    const preferred =
      props.recentDocPaths[0] ||
      props.openDocPaths[0]?.path ||
      props.workspaceDocPaths[0]?.path ||
      '';
    targetPath.value = preferred;

    await nextTick();
    descTextareaRef.value?.focus();
  },
);

const normalizedOpenSet = computed(() => new Set(props.openDocPaths.map((d) => d.path)));

const dedupedRecentPaths = computed(() =>
  props.recentDocPaths.filter((p) => p && !normalizedOpenSet.value.has(p)),
);

const dedupedWorkspaceDocs = computed(() => {
  const seen = new Set<string>([
    ...props.openDocPaths.map((d) => d.path),
    ...props.recentDocPaths,
  ]);
  return props.workspaceDocPaths.filter((d) => d.path && !seen.has(d.path));
});

const allSelectablePaths = computed(() => {
  const set = new Set<string>();
  for (const d of props.openDocPaths) set.add(d.path);
  for (const p of props.recentDocPaths) set.add(p);
  for (const d of props.workspaceDocPaths) set.add(d.path);
  return set;
});

const detectedFormat = computed<SqlDocFormat>(() => detectDocFormat(targetPath.value));

const formatLabel = computed(() => {
  if (detectedFormat.value === 'markdown') return 'Markdown (.md) · 支持文档内直接运行 SQL';
  if (detectedFormat.value === 'sql') return 'SQL 脚本 (.sql) · 标准注释头格式';
  return '纯文本文档 (.txt)';
});

const extractedCommentHint = computed(() => extractCommentSummaryFromSql(sqlInput.value));

const previewContent = computed(() =>
  formatSqlDocEntry(
    {
      sql: sqlInput.value,
      title: titleInput.value,
      description: descriptionInput.value,
      projectName: props.context?.projectName,
      profileName: props.context?.profileName,
      database: props.context?.database,
      timestamp: props.context?.timestamp || formatNowTimestamp(),
      durationMs: props.context?.durationMs,
      success: props.context?.success,
      includeMeta: includeMeta.value,
    },
    detectedFormat.value,
  ),
);

const canSubmit = computed(
  () => !props.saving && !pickingFile.value && Boolean(targetPath.value.trim()) && Boolean(sqlInput.value.trim()),
);

function applyExtractedComment() {
  if (!extractedCommentHint.value) return;
  if (!descriptionInput.value.trim()) {
    descriptionInput.value = extractedCommentHint.value;
  } else if (!descriptionInput.value.includes(extractedCommentHint.value)) {
    descriptionInput.value = `${descriptionInput.value.trim()}\n${extractedCommentHint.value}`;
  }
  if (!titleInput.value.trim()) {
    const first = extractedCommentHint.value.split(/[；;\n]/)[0]?.trim() || '';
    if (first) {
      titleInput.value = first.length > 36 ? `${first.slice(0, 36)}…` : first;
    }
  }
}

async function handlePickExistingDoc() {
  pickingFile.value = true;
  emit('clear-error');
  try {
    const picked = await pickTextFileToOpen();
    if (picked) {
      targetPath.value = picked;
    }
  } finally {
    pickingFile.value = false;
  }
}

async function handleCreateNewDoc() {
  pickingFile.value = true;
  emit('clear-error');
  try {
    const defaultName = props.context?.projectName
      ? `${props.context.projectName.replace(/[\\/:*?"<>|\s]+/g, '_')}_SQL记录.md`
      : 'SQL记录手册.md';
    const picked = await pickSaveFilePath(defaultName);
    if (picked) {
      targetPath.value = picked;
    }
  } finally {
    pickingFile.value = false;
  }
}

function handleSubmit() {
  if (!canSubmit.value) return;
  persistPrefs();
  emit('confirm', {
    targetPath: targetPath.value.trim(),
    sql: sqlInput.value,
    title: titleInput.value.trim(),
    description: descriptionInput.value.trim(),
    position: insertPosition.value,
    includeMeta: includeMeta.value,
    openAfterSave: openAfterSave.value,
    projectName: props.context?.projectName,
    profileName: props.context?.profileName,
    database: props.context?.database,
    timestamp: props.context?.timestamp || formatNowTimestamp(),
    durationMs: props.context?.durationMs,
    success: props.context?.success,
  });
}

function handleKeydown(ev: KeyboardEvent) {
  if (!props.visible) return;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    emit('close');
  } else if ((ev.ctrlKey || ev.metaKey) && ev.key === 'Enter') {
    ev.preventDefault();
    handleSubmit();
  }
}
</script>

<template>
  <div
    v-if="visible && context"
    class="modal-backdrop"
    @click.self="emit('close')"
    @keydown="handleKeydown"
  >
    <div class="modal-card sql-doc-modal-card" style="width: min(680px, 94vw)">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 7px">
          <IdeIcon name="doc-add" :size="16" />
          <span>将 SQL 添加到文档文件</span>
        </span>
        <button class="icon-btn compact" title="关闭 (Esc)" @click="emit('close')">×</button>
      </div>

      <!-- 来源上下文概览条 -->
      <div class="sql-doc-meta-strip">
        <span v-if="context.projectName" class="pill pill-neutral">
          项目: {{ context.projectName }}
        </span>
        <span v-if="context.profileName" class="pill pill-neutral">
          数据源: {{ context.profileName }}{{ context.database ? ` / ${context.database}` : '' }}
        </span>
        <span v-if="context.timestamp" class="sql-doc-meta-muted">
          {{ context.timestamp }}
        </span>
        <span
          v-if="typeof context.success === 'boolean'"
          class="pill"
          :class="context.success ? 'pill-dev' : 'pill-prod'"
        >
          {{ context.success ? '成功' : '失败'
          }}{{ typeof context.durationMs === 'number' ? ` · ${context.durationMs} ms` : '' }}
        </span>
      </div>

      <!-- 1. 目标文档文件选择 -->
      <div class="form-field">
        <label>目标文档文件（支持 .md / .sql / .txt）</label>
        <div class="sql-doc-picker-row">
          <select
            v-model="targetPath"
            class="field"
            style="flex: 1; min-width: 0"
            @change="emit('clear-error')"
          >
            <option value="">-- 请选择已打开 / 最近使用文档，或点击右侧浏览/新建 --</option>
            <option
              v-if="targetPath && !allSelectablePaths.has(targetPath)"
              :value="targetPath"
            >
              [当前选定] {{ extractFileName(targetPath) }}
            </option>
            <optgroup v-if="openDocPaths.length > 0" label="当前已打开的文档">
              <option v-for="doc in openDocPaths" :key="`open-${doc.path}`" :value="doc.path">
                {{ doc.title }} — {{ doc.path }}
              </option>
            </optgroup>
            <optgroup v-if="dedupedRecentPaths.length > 0" label="最近归档文档">
              <option v-for="p in dedupedRecentPaths" :key="`recent-${p}`" :value="p">
                {{ extractFileName(p) }} — {{ p }}
              </option>
            </optgroup>
            <optgroup v-if="dedupedWorkspaceDocs.length > 0" label="工作区文档">
              <option
                v-for="doc in dedupedWorkspaceDocs"
                :key="`ws-${doc.path}`"
                :value="doc.path"
              >
                {{ doc.title }} — {{ doc.path }}
              </option>
            </optgroup>
          </select>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="pickingFile || saving"
            title="从本地磁盘选择已有文档并追加写入"
            @click="handlePickExistingDoc"
          >
            <IdeIcon name="folder-open" :size="12" /> 选择已有文档...
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="pickingFile || saving"
            title="新建本地文档文件并将该 SQL 写入"
            @click="handleCreateNewDoc"
          >
            <IdeIcon name="plus" :size="12" /> 新建文档...
          </button>
        </div>
        <div v-if="targetPath" class="sql-doc-path-banner">
          <span class="sql-doc-path-text" :title="targetPath">{{ targetPath }}</span>
          <span class="pill pill-neutral" style="flex-shrink: 0">{{ formatLabel }}</span>
        </div>
      </div>

      <!-- 权限/错误提示条 -->
      <div v-if="errorMessage" class="sql-doc-error-box">
        <div style="flex: 1">{{ errorMessage }}</div>
        <button
          v-if="needsReauthorize"
          type="button"
          class="btn btn-sm btn-primary"
          @click="handlePickExistingDoc"
        >
          重新选择文件授权
        </button>
      </div>

      <!-- 2. 标题与用途描述 -->
      <div class="form-field">
        <label>记录标题（选填，留空自动从描述首行生成）</label>
        <input
          v-model="titleInput"
          class="field"
          placeholder="例如：排查核心承保 UAT 未报送及特定状态保单报文"
          maxlength="120"
        />
      </div>

      <div class="form-field">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
          <label style="margin: 0">用途描述（记录这条 SQL 主要做了什么、适用场景或注意事项）</label>
          <button
            v-if="extractedCommentHint"
            type="button"
            class="cell-inline-btn"
            title="将 SQL 中包含的注释自动填入用途描述"
            @click="applyExtractedComment"
          >
            ✨ 从 SQL 注释提取
          </button>
        </div>
        <textarea
          ref="descTextareaRef"
          v-model="descriptionInput"
          class="field"
          rows="3"
          placeholder="例如：只取未报送(0)和特定(9)状态的费率保单报文记录，用于每日对账与异常排查..."
          style="resize: vertical; line-height: 1.5; margin-top: 4px"
        />
      </div>

      <!-- 3. 写入选项 -->
      <div class="sql-doc-options-row">
        <div style="display: inline-flex; align-items: center; gap: 6px; font-size: 11.5px">
          <span style="color: var(--text-secondary)">写入位置:</span>
          <select v-model="insertPosition" class="field" style="width: auto; padding: 2px 6px; font-size: 11.5px">
            <option value="append">追加到文件末尾</option>
            <option value="prepend">插入到开头（最新在上）</option>
          </select>
        </div>

        <label class="sql-doc-check">
          <input v-model="includeMeta" type="checkbox" />
          <span>附带来源元信息（时间 / 项目 / 数据源）</span>
        </label>

        <label class="sql-doc-check">
          <input v-model="openAfterSave" type="checkbox" />
          <span>写入后在编辑器打开该文档</span>
        </label>
      </div>

      <!-- 4. SQL 内容编辑 / 写入格式实时预览 -->
      <div class="form-field" style="margin-bottom: 0">
        <div class="sql-doc-preview-tabs">
          <button
            type="button"
            class="sql-doc-tab-btn"
            :class="{ active: activePreviewTab === 'sql' }"
            @click="activePreviewTab = 'sql'"
          >
            SQL 内容（可微调）
          </button>
          <button
            type="button"
            class="sql-doc-tab-btn"
            :class="{ active: activePreviewTab === 'preview' }"
            @click="activePreviewTab = 'preview'"
          >
            写入内容预览
          </button>
        </div>

        <textarea
          v-if="activePreviewTab === 'sql'"
          v-model="sqlInput"
          class="field sql-doc-code-box"
          rows="6"
          spellcheck="false"
        />
        <pre v-else class="sql-doc-preview-box">{{ previewContent }}</pre>
      </div>

      <!-- Footer -->
      <div class="sql-doc-footer">
        <span style="font-size: 11px; color: var(--text-secondary)">
          支持 Ctrl+Enter 快速写入 · 原文档内容与编码完整保留
        </span>
        <div style="display: flex; gap: 8px">
          <button type="button" class="btn" :disabled="saving" @click="emit('close')">取消</button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="!canSubmit"
            @click="handleSubmit"
          >
            <IdeIcon name="doc-add" :size="12" />
            {{ saving ? '正在写入文档...' : '确认添加到文档' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.sql-doc-modal-card {
  max-height: 90vh;
  overflow-y: auto;
}
.sql-doc-meta-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 12px;
  padding: 6px 8px;
  border-radius: 5px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
  font-size: 11.5px;
}
.sql-doc-meta-muted {
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11px;
}
.sql-doc-picker-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.sql-doc-path-banner {
  margin-top: 6px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 8px;
  border-radius: 4px;
  background: var(--bg-chrome);
  border: 1px dashed var(--border);
}
.sql-doc-path-text {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.sql-doc-error-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
  padding: 8px 10px;
  border-radius: 5px;
  border: 1px solid rgba(239, 68, 68, 0.45);
  background: rgba(239, 68, 68, 0.1);
  color: var(--prod);
  font-size: 11.5px;
}
.sql-doc-options-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 12px;
  padding: 6px 8px;
  border-radius: 5px;
  background: var(--bg-chrome);
  border: 1px solid var(--border);
}
.sql-doc-check {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  cursor: pointer;
}
.sql-doc-preview-tabs {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-bottom: 6px;
}
.sql-doc-tab-btn {
  padding: 3px 10px;
  border-radius: 4px;
  border: 1px solid var(--border);
  background: var(--bg-chrome);
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
}
.sql-doc-tab-btn.active {
  background: var(--accent-soft, rgba(59, 130, 246, 0.16));
  border-color: var(--accent, #3b82f6);
  color: var(--text-primary);
  font-weight: 600;
}
.sql-doc-code-box {
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  resize: vertical;
}
.sql-doc-preview-box {
  margin: 0;
  padding: 8px 10px;
  border-radius: 5px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  max-height: 170px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}
.sql-doc-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 14px;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}
</style>
