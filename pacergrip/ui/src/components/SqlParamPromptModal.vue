<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import {
  applySqlParameters,
  clearParamHistory,
  loadParamHistory,
  parseSqlParameters,
  saveParamHistory,
  type SqlParamBindingValue,
  type SqlParamHistoryEntry,
  type SqlParameterDescriptor,
  type SqlParamValueType,
} from '../utils/sqlParams';

const props = defineProps<{
  visible: boolean;
  sql: string;
  engineKey?: string;
  title?: string;
  runLabel?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'execute', payload: { sql: string; bindings: Record<string, SqlParamBindingValue> }): void;
  (e: 'copy', sql: string): void;
}>();

const bindings = ref<Record<string, SqlParamBindingValue>>({});
const historyMap = ref<Record<string, SqlParamHistoryEntry>>({});
const firstInputRef = ref<HTMLInputElement | null>(null);
const copiedPreview = ref(false);

const parameters = computed<SqlParameterDescriptor[]>(() =>
  parseSqlParameters(props.sql, { engineKey: props.engineKey }),
);

const previewResult = computed(() =>
  applySqlParameters(props.sql, bindings.value, { engineKey: props.engineKey }),
);

const hasErrors = computed(() => Object.keys(previewResult.value.errors).length > 0);
const hasMissing = computed(() => previewResult.value.missingKeys.length > 0);

const canExecute = computed(
  () => parameters.value.length > 0 && !hasErrors.value && !hasMissing.value,
);

function initBindings() {
  const hist = loadParamHistory();
  historyMap.value = hist;
  const next: Record<string, SqlParamBindingValue> = {};
  for (const p of parameters.value) {
    const remembered = hist[p.key];
    if (remembered) {
      next[p.key] = { value: remembered.value, type: remembered.type };
    } else {
      next[p.key] = {
        value: p.defaultType === 'boolean' ? 'true' : '',
        type: p.defaultType,
      };
    }
  }
  bindings.value = next;
  copiedPreview.value = false;
}

watch(
  () => [props.visible, props.sql] as const,
  async ([vis]) => {
    if (!vis) return;
    initBindings();
    await nextTick();
    firstInputRef.value?.focus();
    firstInputRef.value?.select();
  },
  { immediate: true },
);

function syntaxLabel(param: SqlParameterDescriptor): string {
  if (param.syntax === 'colon') return `:${param.name}`;
  if (param.syntax === 'mybatis') return `#{${param.name}}`;
  if (param.syntax === 'dollar') return `\${${param.name}}`;
  return `? (#${param.position ?? 1})`;
}

function updateValue(key: string, value: string) {
  const cur = bindings.value[key] ?? { value: '', type: 'string' as SqlParamValueType };
  bindings.value = { ...bindings.value, [key]: { ...cur, value } };
}

function updateType(key: string, type: SqlParamValueType) {
  const cur = bindings.value[key] ?? { value: '', type: 'string' as SqlParamValueType };
  const nextValue = type === 'boolean' && !cur.value ? 'true' : cur.value;
  bindings.value = { ...bindings.value, [key]: { value: nextValue, type } };
}

function applyRecentValue(key: string, val: string) {
  updateValue(key, val);
}

function handleClearHistory() {
  clearParamHistory();
  historyMap.value = {};
}

function handleExecute() {
  if (!canExecute.value) return;
  saveParamHistory(bindings.value);
  emit('execute', {
    sql: previewResult.value.sql,
    bindings: { ...bindings.value },
  });
}

async function handleCopyPreview() {
  const text = previewResult.value.sql;
  try {
    await navigator.clipboard?.writeText(text);
  } catch {
    // Fallback to parent handler
  }
  copiedPreview.value = true;
  emit('copy', text);
  window.setTimeout(() => {
    copiedPreview.value = false;
  }, 1600);
}

function handleKeydown(ev: KeyboardEvent) {
  if (ev.key === 'Escape') {
    ev.preventDefault();
    emit('close');
    return;
  }
  if ((ev.ctrlKey || ev.metaKey) && ev.key === 'Enter') {
    ev.preventDefault();
    handleExecute();
  }
}

function setFirstInputEl(el: unknown, index: number) {
  if (index === 0) {
    firstInputRef.value = el instanceof HTMLInputElement ? el : null;
  }
}
</script>

<template>
  <div
    v-if="visible"
    class="sp-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label="SQL 参数填充"
    @keydown="handleKeydown"
    @mousedown.self="emit('close')"
  >
    <div class="sp-modal">
      <header class="sp-header">
        <div class="sp-header-left">
          <span class="sp-title">{{ title || '填充 SQL 执行参数' }}</span>
          <span class="sp-count-pill">{{ parameters.length }} 个参数</span>
        </div>
        <div class="sp-header-right">
          <button
            v-if="Object.keys(historyMap).length > 0"
            type="button"
            class="sp-ghost-btn"
            title="清除已记忆的参数历史值"
            @click="handleClearHistory"
          >
            清空历史记忆
          </button>
          <button type="button" class="sp-close-btn" aria-label="关闭" @click="emit('close')">
            ×
          </button>
        </div>
      </header>

      <div class="sp-body">
        <div v-if="parameters.length === 0" class="sp-empty">
          当前 SQL 中未检测到参数占位符（支持 <code>:name</code>、<code>#{name}</code>、<code>${name}</code>、<code>?</code>）。
        </div>

        <div v-else class="sp-param-list">
          <div
            v-for="(param, idx) in parameters"
            :key="param.key"
            class="sp-param-row"
            :class="{
              'has-error': Boolean(previewResult.errors[param.key]),
              'is-missing': previewResult.missingKeys.includes(param.key),
            }"
          >
            <div class="sp-param-meta">
              <span class="sp-param-token">{{ syntaxLabel(param) }}</span>
              <span v-if="param.occurrences.length > 1" class="sp-occ-badge">
                ×{{ param.occurrences.length }}
              </span>
            </div>

            <div class="sp-param-controls">
              <select
                class="sp-select"
                :value="bindings[param.key]?.type ?? param.defaultType"
                aria-label="参数类型"
                @change="updateType(param.key, ($event.target as HTMLSelectElement).value as SqlParamValueType)"
              >
                <option value="string">字符串 (string)</option>
                <option value="number">数值 (number)</option>
                <option value="boolean">布尔 (boolean)</option>
                <option value="null">空值 (NULL)</option>
                <option value="raw">原始片段 (raw)</option>
              </select>

              <div v-if="bindings[param.key]?.type === 'null'" class="sp-null-display">
                NULL（将直接替换为 SQL NULL）
              </div>

              <div v-else-if="bindings[param.key]?.type === 'boolean'" class="sp-bool-group">
                <button
                  type="button"
                  class="sp-bool-btn"
                  :class="{ active: (bindings[param.key]?.value || 'true').toLowerCase() === 'true' }"
                  @click="updateValue(param.key, 'true')"
                >
                  TRUE
                </button>
                <button
                  type="button"
                  class="sp-bool-btn"
                  :class="{ active: (bindings[param.key]?.value || '').toLowerCase() === 'false' }"
                  @click="updateValue(param.key, 'false')"
                >
                  FALSE
                </button>
              </div>

              <input
                v-else
                :ref="(el) => setFirstInputEl(el, idx)"
                class="sp-input"
                :type="bindings[param.key]?.type === 'number' ? 'text' : 'text'"
                :inputmode="bindings[param.key]?.type === 'number' ? 'decimal' : 'text'"
                :value="bindings[param.key]?.value ?? ''"
                :placeholder="
                  bindings[param.key]?.type === 'number'
                    ? '输入数字，如 1001'
                    : bindings[param.key]?.type === 'raw'
                      ? '输入 SQL 片段，如 1, 2, 3 或 NOW()'
                      : '输入字符串值（自动转义单引号）'
                "
                @input="updateValue(param.key, ($event.target as HTMLInputElement).value)"
              />
            </div>

            <div v-if="previewResult.errors[param.key]" class="sp-error-text">
              {{ previewResult.errors[param.key] }}
            </div>

            <div
              v-if="(historyMap[param.key]?.recentValues?.length ?? 0) > 0 && bindings[param.key]?.type !== 'null'"
              class="sp-recent-chips"
            >
              <span class="sp-recent-label">历史值:</span>
              <button
                v-for="val in historyMap[param.key].recentValues"
                :key="val"
                type="button"
                class="sp-recent-chip"
                :title="`填充 ${val}`"
                @click="applyRecentValue(param.key, val)"
              >
                {{ val.length > 24 ? `${val.slice(0, 23)}…` : val }}
              </button>
            </div>
          </div>
        </div>

        <section class="sp-preview-section">
          <div class="sp-preview-header">
            <span class="sp-preview-title">可执行 SQL 实时预览</span>
            <div class="sp-preview-actions">
              <span v-if="hasMissing" class="sp-warn-pill">
                尚有 {{ previewResult.missingKeys.length }} 项待填
              </span>
              <span v-else-if="hasErrors" class="sp-err-pill">参数格式有误</span>
              <span v-else class="sp-ok-pill">已就绪</span>
              <button type="button" class="sp-ghost-btn" @click="handleCopyPreview">
                {{ copiedPreview ? '已复制' : '复制预览 SQL' }}
              </button>
            </div>
          </div>
          <pre class="sp-preview-code">{{ previewResult.sql }}</pre>
        </section>
      </div>

      <footer class="sp-footer">
        <span class="sp-shortcut-hint">提示：已按参数名自动记忆常用值 · 按 Ctrl+Enter 立即执行</span>
        <div class="sp-footer-actions">
          <button type="button" class="sp-btn" @click="emit('close')">取消</button>
          <button
            type="button"
            class="sp-btn sp-btn-primary"
            :disabled="!canExecute"
            @click="handleExecute"
          >
            {{ runLabel || '执行 SQL' }} (Ctrl+Enter)
          </button>
        </div>
      </footer>
    </div>
  </div>
</template>

<style scoped>
.sp-backdrop {
  position: fixed;
  inset: 0;
  z-index: 120;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(10, 14, 22, 0.48);
  padding: 20px;
}

.sp-modal {
  width: min(760px, 94vw);
  max-height: 86vh;
  display: flex;
  flex-direction: column;
  border-radius: 10px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-sheet);
  color: var(--text-primary);
  overflow: hidden;
}

.sp-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.sp-header-left,
.sp-header-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sp-title {
  font-size: 14px;
  font-weight: 600;
}

.sp-count-pill {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.sp-close-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 17px;
  line-height: 1;
  cursor: pointer;
}

.sp-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.sp-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.sp-empty {
  padding: 18px;
  border-radius: 8px;
  background: var(--bg-raised);
  color: var(--text-secondary);
  text-align: center;
  font-size: 12.5px;
}

.sp-param-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.sp-param-row {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-editor));
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.sp-param-row.has-error {
  border-color: var(--prod);
  background: color-mix(in srgb, var(--prod) 6%, var(--bg-editor));
}

.sp-param-row.is-missing {
  border-color: color-mix(in srgb, var(--test) 60%, var(--border-control));
}

.sp-param-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}

.sp-param-token {
  font-family: var(--font-mono);
  font-size: 12.5px;
  font-weight: 600;
  color: var(--accent);
}

.sp-occ-badge {
  font-size: 11px;
  padding: 0 6px;
  border-radius: 999px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.sp-param-controls {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sp-select {
  width: 150px;
  flex-shrink: 0;
  height: 30px;
  padding: 0 8px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12px;
}

.sp-input {
  flex: 1;
  min-width: 0;
  height: 30px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12.5px;
}

.sp-input:focus,
.sp-select:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.sp-null-display {
  flex: 1;
  height: 30px;
  display: flex;
  align-items: center;
  padding: 0 10px;
  border-radius: 6px;
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 12px;
  font-style: italic;
}

.sp-bool-group {
  display: inline-flex;
  gap: 6px;
}

.sp-bool-btn {
  height: 30px;
  padding: 0 14px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.sp-bool-btn.active {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.sp-error-text {
  font-size: 11.5px;
  color: var(--prod);
}

.sp-recent-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}

.sp-recent-label {
  font-size: 11px;
  color: var(--text-secondary);
}

.sp-recent-chip {
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11px;
  cursor: pointer;
}

.sp-recent-chip:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.sp-preview-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sp-preview-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.sp-preview-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.sp-preview-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sp-ok-pill,
.sp-warn-pill,
.sp-err-pill {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 999px;
  font-weight: 600;
}

.sp-ok-pill {
  background: var(--dev-bg);
  color: var(--dev);
}

.sp-warn-pill {
  background: var(--test-bg);
  color: var(--test);
}

.sp-err-pill {
  background: var(--prod-bg);
  color: var(--prod);
}

.sp-preview-code {
  margin: 0;
  padding: 10px 12px;
  max-height: 190px;
  overflow: auto;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
}

.sp-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 16px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.sp-shortcut-hint {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.sp-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sp-ghost-btn {
  padding: 3px 8px;
  border-radius: 5px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
}

.sp-ghost-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.sp-btn {
  height: 30px;
  padding: 0 12px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 12.5px;
  cursor: pointer;
}

.sp-btn:hover {
  background: var(--bg-hover);
}

.sp-btn-primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 500;
}

.sp-btn-primary:hover:not(:disabled) {
  background: var(--accent-hover, var(--accent));
}

.sp-btn-primary:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
</style>
