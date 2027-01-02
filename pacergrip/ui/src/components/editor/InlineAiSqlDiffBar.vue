<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { aiSqlAssist, isNativeRuntime } from '../../api/ipc';
import {
  buildLocalHeuristicSqlRewrite,
  computeInlineSqlLineDiff,
} from '../../utils/inlineSqlDiffTools';

interface SavedAiEndpointPrefs {
  useCustomEndpoint?: boolean;
  endpointUrl?: string;
  model?: string;
  apiKey?: string;
}

const AI_PREFS_LS_KEY = 'pacer.aiSqlAssistantPrefs.v1';

const QUICK_PROMPTS = [
  '优化查询性能',
  '修复语法报错',
  '格式化并大写关键字',
  '补充 LIMIT 保护',
];

const props = defineProps<{
  visible: boolean;
  dialect: string;
  selectedSql: string;
  fullSql: string;
  schemaDdlContext?: string;
  lastErrorMessage?: string | null;
}>();

const emit = defineEmits<{
  (e: 'accept', rewrittenSql: string): void;
  (e: 'dismiss'): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const promptInputRef = ref<HTMLInputElement | null>(null);
const instruction = ref('');
const generating = ref(false);
const rewrittenSql = ref<string | null>(null);
const rationale = ref('');
const usedLocalFallback = ref(false);
const errorText = ref('');

const isSelectionMode = computed(() => Boolean(props.selectedSql && props.selectedSql.trim()));
const targetSql = computed(() => (isSelectionMode.value ? props.selectedSql : props.fullSql));

const diffSummary = computed(() => {
  if (rewrittenSql.value === null) return null;
  return computeInlineSqlLineDiff(targetSql.value, rewrittenSql.value);
});

const canAccept = computed(
  () => props.visible && !generating.value && rewrittenSql.value !== null,
);

function readSavedAiPrefs(): SavedAiEndpointPrefs {
  try {
    if (typeof localStorage === 'undefined') return {};
    const raw = localStorage.getItem(AI_PREFS_LS_KEY);
    if (!raw) return {};
    return JSON.parse(raw) as SavedAiEndpointPrefs;
  } catch {
    return {};
  }
}

function inferAssistMode(promptText: string): 'text_to_sql' | 'fix_error' | 'optimize' {
  if (
    /修复|报错|语法|错误|异常|fix|error/i.test(promptText) ||
    Boolean(props.lastErrorMessage && !promptText.trim())
  ) {
    return 'fix_error';
  }
  if (!targetSql.value.trim()) {
    return 'text_to_sql';
  }
  return 'optimize';
}

async function generateRewrite() {
  const promptText =
    instruction.value.trim() ||
    (props.lastErrorMessage ? '修复语法报错' : QUICK_PROMPTS[0]);
  instruction.value = promptText;
  generating.value = true;
  errorText.value = '';
  usedLocalFallback.value = false;

  const sourceSql = targetSql.value;
  const dialect = props.dialect || 'mysql';

  try {
    if (isNativeRuntime()) {
      const prefs = readSavedAiPrefs();
      const mode = inferAssistMode(promptText);
      const res = await aiSqlAssist({
        mode,
        prompt: promptText,
        dialect,
        schemaDdlContext: props.schemaDdlContext ?? '',
        currentSql: sourceSql || undefined,
        errorMessage: mode === 'fix_error' ? props.lastErrorMessage || undefined : undefined,
        endpointUrl: prefs.useCustomEndpoint ? prefs.endpointUrl?.trim() || undefined : undefined,
        apiKey: prefs.useCustomEndpoint ? prefs.apiKey?.trim() || undefined : undefined,
        model: prefs.useCustomEndpoint ? prefs.model?.trim() || undefined : undefined,
      });

      const candidate = (res.sql || '').trim();
      if (candidate && candidate !== sourceSql.trim()) {
        rewrittenSql.value = candidate;
        rationale.value = res.explanation || '已完成智能改写建议，按 Tab 接受或 Esc 取消。';
        usedLocalFallback.value = Boolean(res.usedOfflineHeuristic);
        return;
      }

      // If AI returned identical or empty SQL, run deterministic local heuristic enhancement.
      const localRes = buildLocalHeuristicSqlRewrite(sourceSql, promptText, dialect);
      rewrittenSql.value = localRes.rewrittenSql;
      rationale.value = localRes.rationale;
      usedLocalFallback.value = true;
      return;
    }

    const localRes = buildLocalHeuristicSqlRewrite(sourceSql, promptText, dialect);
    rewrittenSql.value = localRes.rewrittenSql;
    rationale.value = localRes.rationale;
    usedLocalFallback.value = true;
  } catch (err) {
    const localRes = buildLocalHeuristicSqlRewrite(sourceSql, promptText, dialect);
    rewrittenSql.value = localRes.rewrittenSql;
    rationale.value = `${localRes.rationale}（远端服务不可用，已切换本地规则预览）`;
    usedLocalFallback.value = true;
    errorText.value = '';
    emit('notify', `AI 接口暂不可用，已自动切换本地智能 SQL 改写预览：${String(err)}`);
  } finally {
    generating.value = false;
  }
}

function applyQuickPrompt(chip: string) {
  instruction.value = chip;
  void generateRewrite();
}

function handleAccept() {
  if (!canAccept.value || rewrittenSql.value === null) return;
  const accepted = rewrittenSql.value;
  rewrittenSql.value = null;
  rationale.value = '';
  emit('accept', accepted);
  emit('notify', '已将内联 SQL 改写应用到编辑器');
}

function handleDismiss() {
  rewrittenSql.value = null;
  rationale.value = '';
  errorText.value = '';
  emit('dismiss');
}

function handleGlobalKeydown(ev: KeyboardEvent) {
  if (!props.visible) return;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    ev.stopPropagation();
    handleDismiss();
    return;
  }
  if (
    ev.key === 'Tab' &&
    !ev.shiftKey &&
    !ev.ctrlKey &&
    !ev.metaKey &&
    !ev.altKey &&
    canAccept.value
  ) {
    ev.preventDefault();
    ev.stopPropagation();
    handleAccept();
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    rewrittenSql.value = null;
    rationale.value = '';
    errorText.value = '';
    usedLocalFallback.value = false;
    if (props.lastErrorMessage && !instruction.value.trim()) {
      instruction.value = '修复语法报错';
    }
    await nextTick();
    promptInputRef.value?.focus();
    promptInputRef.value?.select();
  },
);

onMounted(() => {
  window.addEventListener('keydown', handleGlobalKeydown, true);
});

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleGlobalKeydown, true);
});
</script>

<template>
  <section v-if="visible" class="inline-ai-bar" aria-label="内联 AI SQL 改写栏">
    <div class="inline-ai-top">
      <div class="inline-ai-title-row">
        <span class="inline-ai-badge">AI 内联改写 · Ctrl+I</span>
        <span class="inline-ai-scope">{{ isSelectionMode ? '选中片段' : '当前 SQL' }}</span>
        <span class="inline-ai-dialect mono">{{ dialect || 'mysql' }}</span>
        <span v-if="lastErrorMessage" class="inline-ai-err-pill" :title="lastErrorMessage">
          已附带最近报错上下文
        </span>
      </div>
      <button
        type="button"
        class="icon-btn compact"
        title="取消 (Esc)"
        aria-label="关闭内联 AI 改写栏"
        @click="handleDismiss"
      >
        ×
      </button>
    </div>

    <div class="inline-ai-input-row">
      <input
        ref="promptInputRef"
        v-model="instruction"
        type="text"
        class="field inline-ai-input"
        placeholder="输入改写指令，例如：优化查询性能、修复语法报错、补充 LIMIT 50..."
        @keydown.enter.prevent="generateRewrite"
      />
      <button
        type="button"
        class="btn btn-sm btn-primary"
        :disabled="generating"
        @click="generateRewrite"
      >
        {{ generating ? '生成中...' : '生成改写' }}
      </button>
      <button type="button" class="btn btn-sm" @click="handleDismiss">取消 (Esc)</button>
    </div>

    <div class="inline-ai-chips">
      <button
        v-for="chip in QUICK_PROMPTS"
        :key="chip"
        type="button"
        class="commercial-chip"
        :disabled="generating"
        @click="applyQuickPrompt(chip)"
      >
        {{ chip }}
      </button>
    </div>

    <div v-if="errorText" class="status-banner-error">{{ errorText }}</div>

    <div v-if="diffSummary" class="inline-ai-diff-card">
      <div class="inline-ai-diff-head">
        <div class="inline-ai-diff-meta">
          <span class="inline-ai-diff-pill add">+{{ diffSummary.addedCount }}</span>
          <span class="inline-ai-diff-pill del">-{{ diffSummary.removedCount }}</span>
          <span v-if="usedLocalFallback" class="inline-ai-fallback-tag">本地规则预览</span>
          <span class="inline-ai-rationale">{{ rationale }}</span>
        </div>
        <div class="inline-ai-diff-actions">
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="!canAccept"
            @click="handleAccept"
          >
            接受更改 (Tab)
          </button>
          <button type="button" class="btn btn-sm" :disabled="generating" @click="generateRewrite">
            重试
          </button>
          <button type="button" class="btn btn-sm" @click="handleDismiss">取消 (Esc)</button>
        </div>
      </div>

      <div class="inline-ai-diff-scroll mono">
        <div
          v-for="(line, idx) in diffSummary.lines"
          :key="`aid-${idx}`"
          class="inline-ai-diff-line"
          :class="`is-${line.kind}`"
        >
          <span class="aid-ln">{{ line.oldLineNumber ?? '' }}</span>
          <span class="aid-ln">{{ line.newLineNumber ?? '' }}</span>
          <span class="aid-sign">{{
            line.kind === 'added' ? '+' : line.kind === 'removed' ? '-' : ' '
          }}</span>
          <span class="aid-text">{{ line.text || ' ' }}</span>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.inline-ai-bar {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  background: var(--bg-elevated);
  border-bottom: 1px solid var(--accent);
  box-shadow: 0 4px 14px rgba(0, 0, 0, 0.12);
  flex-shrink: 0;
  z-index: 25;
}

.inline-ai-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.inline-ai-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.inline-ai-badge {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent);
}

.inline-ai-scope,
.inline-ai-dialect {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.inline-ai-err-pill {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(220, 38, 38, 0.14);
  color: var(--prod, #dc2626);
}

.inline-ai-input-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.inline-ai-input {
  flex: 1;
  min-width: 0;
  height: 30px;
  font-size: 12.5px;
}

.inline-ai-chips {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.inline-ai-diff-card {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-editor);
  overflow: hidden;
}

.inline-ai-diff-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 8px;
  background: var(--bg-control);
  border-bottom: 1px solid var(--border-subtle, var(--border));
  flex-wrap: wrap;
}

.inline-ai-diff-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
  flex-wrap: wrap;
}

.inline-ai-diff-pill {
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 4px;
}

.inline-ai-diff-pill.add {
  background: rgba(22, 163, 74, 0.16);
  color: #16a34a;
}

.inline-ai-diff-pill.del {
  background: rgba(220, 38, 38, 0.16);
  color: #dc2626;
}

.inline-ai-fallback-tag {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
}

.inline-ai-rationale {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.inline-ai-diff-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.inline-ai-diff-scroll {
  max-height: 220px;
  overflow: auto;
  padding: 4px 0;
  font-size: 12px;
  line-height: 1.5;
}

.inline-ai-diff-line {
  display: grid;
  grid-template-columns: 34px 34px 16px minmax(0, 1fr);
  align-items: baseline;
  padding: 0 8px;
}

.inline-ai-diff-line.is-added {
  background: rgba(22, 163, 74, 0.16);
}

.inline-ai-diff-line.is-removed {
  background: rgba(220, 38, 38, 0.16);
}

.aid-ln {
  text-align: right;
  padding-right: 6px;
  color: var(--text-muted);
  font-size: 11px;
  user-select: none;
}

.aid-sign {
  font-weight: 700;
  text-align: center;
  user-select: none;
}

.inline-ai-diff-line.is-added .aid-sign {
  color: #16a34a;
}

.inline-ai-diff-line.is-removed .aid-sign {
  color: #dc2626;
}

.aid-text {
  white-space: pre-wrap;
  word-break: break-word;
}

.mono {
  font-family: var(--font-mono);
}
</style>
