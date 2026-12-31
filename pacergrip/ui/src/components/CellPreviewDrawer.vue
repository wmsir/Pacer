<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { formatHexDump } from '../utils/commercialTools';
import { decodeCellToBinaryDownload, parseGeoGeometry } from '../utils/gridPivotTools';
import { formatSqlLiteral, quoteIdentifier } from '../utils/sqlTools';
import {
  inspectCellWhitespace,
  lookupEnumLabel,
  parseEnumDictFromComment,
} from '../utils/virtualFkAndDict';
import GeoPreviewSvg from './GeoPreviewSvg.vue';

const props = defineProps<{
  visible: boolean;
  columnName: string;
  columnType?: string | null;
  columnComment?: string | null;
  enumLabel?: string | null;
  value: unknown;
  row: Record<string, unknown> | null;
  columns: string[];
  tableName?: string | null;
  engineKey?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string): void;
}>();

type PreviewMode = 'auto' | 'text' | 'json' | 'hex' | 'geo';
const mode = ref<PreviewMode>('auto');
const wrapLines = ref(true);
const showWhitespaceSymbols = ref(false);

const isNull = computed(() => props.value === null || props.value === undefined);
const detectedGeo = computed(() => (isNull.value ? null : parseGeoGeometry(props.value)));
const wsInfo = computed(() => inspectCellWhitespace(props.value));

const resolvedEnumLabel = computed<string | null>(() => {
  if (props.enumLabel && props.enumLabel.trim()) return props.enumLabel.trim();
  if (!props.columnComment || isNull.value) return null;
  const dict = parseEnumDictFromComment(props.columnComment);
  return lookupEnumLabel(props.value, dict);
});

const whitespaceDiagnostics = computed<string[]>(() => {
  const info = wsInfo.value;
  if (info.isNull) return [];
  const tags: string[] = [];
  if (info.isEmptyString) tags.push('空字符串 ""');
  if (info.leadingSpaces > 0) tags.push(`前导空格 ${info.leadingSpaces}`);
  if (info.trailingSpaces > 0) tags.push(`尾随空格 ${info.trailingSpaces}`);
  if (info.hasZeroWidth) tags.push(`零宽字符 ${info.zeroWidthCount}`);
  if (info.hasTab) tags.push('含 TAB');
  if (info.crlfCount > 0) tags.push(`CRLF ×${info.crlfCount}`);
  if (info.lfCount > 0) tags.push(`LF ×${info.lfCount}`);
  if (info.crCount > 0) tags.push(`CR ×${info.crCount}`);
  return tags;
});

const rawText = computed(() => {
  if (isNull.value) return '';
  if (typeof props.value === 'string') return props.value;
  try {
    return JSON.stringify(props.value, null, 2);
  } catch {
    return String(props.value);
  }
});

const parsedJsonPretty = computed<string | null>(() => {
  if (isNull.value) return null;
  if (typeof props.value === 'object') {
    try {
      return JSON.stringify(props.value, null, 2);
    } catch {
      return null;
    }
  }
  if (typeof props.value === 'string') {
    const t = props.value.trim();
    if ((t.startsWith('{') && t.endsWith('}')) || (t.startsWith('[') && t.endsWith(']'))) {
      try {
        return JSON.stringify(JSON.parse(t), null, 2);
      } catch {
        return null;
      }
    }
  }
  return null;
});

const effectiveMode = computed<'text' | 'json' | 'hex' | 'geo'>(() => {
  if (mode.value !== 'auto') {
    if (mode.value === 'geo' && detectedGeo.value === null) return 'text';
    if (mode.value === 'json' && parsedJsonPretty.value === null) return 'text';
    return mode.value;
  }
  if (detectedGeo.value !== null) return 'geo';
  if (parsedJsonPretty.value !== null) return 'json';
  return 'text';
});

const displayContent = computed(() => {
  if (isNull.value) return 'NULL';
  if (effectiveMode.value === 'json' && parsedJsonPretty.value !== null) {
    return parsedJsonPretty.value;
  }
  if (effectiveMode.value === 'hex') {
    return formatHexDump(rawText.value);
  }
  if (showWhitespaceSymbols.value) {
    return wsInfo.value.visualPreview;
  }
  return rawText.value;
});

const byteLength = computed(() => {
  if (isNull.value) return 0;
  try {
    return new TextEncoder().encode(rawText.value).length;
  } catch {
    return rawText.value.length;
  }
});

watch(
  () => [props.columnName, props.value],
  () => {
    mode.value = 'auto';
  },
);

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text);
    emit('notify', `已复制${label}`);
  } catch {
    emit('notify', `复制${label}失败`);
  }
}

function copySingleValue() {
  copyText(isNull.value ? 'NULL' : rawText.value, '单元格值');
}

function copyCsvRow() {
  if (!props.row) return;
  const cells = props.columns.map((c) => {
    const v = props.row?.[c];
    if (v === null || v === undefined) return '';
    const s = typeof v === 'string' ? v : JSON.stringify(v);
    return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  });
  copyText(cells.join(','), 'CSV 行');
}

function copyMarkdownTable() {
  if (!props.row || props.columns.length === 0) return;
  const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
  const header = `| ${props.columns.map(esc).join(' | ')} |`;
  const sep = `| ${props.columns.map(() => '---').join(' | ')} |`;
  const vals = props.columns.map((c) => {
    const v = props.row?.[c];
    if (v === null || v === undefined) return '*NULL*';
    return esc(typeof v === 'string' ? v : JSON.stringify(v));
  });
  const body = `| ${vals.join(' | ')} |`;
  copyText(`${header}\n${sep}\n${body}`, 'Markdown 表格');
}

function copyInsertSql() {
  if (!props.row || props.columns.length === 0) return;
  const eng = props.engineKey || 'mysql';
  const tbl = quoteIdentifier(props.tableName || 'table_name', eng);
  const cols = props.columns.map((c) => quoteIdentifier(c, eng)).join(', ');
  const vals = props.columns.map((c) => formatSqlLiteral(props.row?.[c])).join(', ');
  copyText(`INSERT INTO ${tbl} (${cols}) VALUES (${vals});`, 'INSERT 语句');
}

function saveCellToLocalFile() {
  if (isNull.value) return;
  const preferBinary =
    effectiveMode.value === 'hex' ||
    /\b(?:tinyblob|mediumblob|longblob|blob|varbinary|binary|bytea|raw|image)\b/i.test(
      props.columnType ?? '',
    );
  const decoded = decodeCellToBinaryDownload(props.value, preferBinary, props.columnName);
  const safeBytes = new Uint8Array(decoded.bytes.byteLength);
  safeBytes.set(decoded.bytes);
  const blob = new Blob([safeBytes], { type: decoded.mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = decoded.filename;
  a.click();
  URL.revokeObjectURL(url);
  emit('notify', `已另存为本地文件：${decoded.filename}（${decoded.bytes.byteLength} 字节）`);
}
</script>

<template>
  <aside
    v-if="visible"
    class="cell-preview-drawer"
    role="region"
    aria-label="单元格内容预览抽屉"
  >
    <div class="cpd-header">
      <div class="cpd-title-block">
        <span class="cpd-col-name">{{ columnName || '未选择列' }}</span>
        <span v-if="columnType" class="cpd-type-pill">{{ columnType }}</span>
        <span v-if="isNull" class="cpd-null-pill">NULL</span>
        <span v-else-if="wsInfo.isEmptyString" class="cpd-empty-pill">"" 空串</span>
        <span v-else class="cpd-meta-len">{{ rawText.length }} 字符 · {{ byteLength }} B</span>
        <span v-if="resolvedEnumLabel" class="cpd-enum-pill" title="来自列注释或自定义字典的枚举译文">
          译文: {{ resolvedEnumLabel }}
        </span>
      </div>
      <button type="button" class="cpd-close-btn" aria-label="关闭预览抽屉" @click="emit('close')">
        ×
      </button>
    </div>

    <div class="cpd-toolbar">
      <div class="cpd-seg">
        <button
          type="button"
          :class="{ active: effectiveMode === 'text' }"
          @click="mode = 'text'"
        >
          文本
        </button>
        <button
          type="button"
          :disabled="parsedJsonPretty === null"
          :class="{ active: effectiveMode === 'json' }"
          @click="mode = 'json'"
        >
          JSON
        </button>
        <button
          type="button"
          :class="{ active: effectiveMode === 'hex' }"
          @click="mode = 'hex'"
        >
          HEX / 二进制
        </button>
        <button
          type="button"
          :disabled="detectedGeo === null"
          :class="{ active: effectiveMode === 'geo' }"
          title="纯离线 WKT / GeoJSON 空间几何预览"
          @click="mode = 'geo'"
        >
          空间地图{{ detectedGeo ? ' ●' : '' }}
        </button>
      </div>
      <div class="cpd-toolbar-toggles">
        <label v-if="effectiveMode === 'text' && !isNull" class="cpd-wrap-toggle" title="可视化空格、制表符、换行与零宽字符">
          <input v-model="showWhitespaceSymbols" type="checkbox" />
          <span>显影空白</span>
        </label>
        <label class="cpd-wrap-toggle">
          <input v-model="wrapLines" type="checkbox" />
          <span>自动换行</span>
        </label>
      </div>
    </div>

    <div v-if="whitespaceDiagnostics.length > 0" class="cpd-ws-diag-bar">
      <span class="cpd-ws-diag-title">不可见字符诊断</span>
      <span v-for="tag in whitespaceDiagnostics" :key="tag" class="cpd-ws-diag-pill">
        {{ tag }}
      </span>
    </div>

    <div class="cpd-body">
      <div v-if="isNull" class="cpd-null-state">
        <span class="cpd-null-badge">NULL</span>
        <p>该单元格为 SQL 空值（非空字符串）</p>
      </div>
      <GeoPreviewSvg
        v-else-if="effectiveMode === 'geo' && detectedGeo"
        :geometry="detectedGeo"
        @notify="(msg) => emit('notify', msg)"
      />
      <pre v-else class="cpd-code" :class="{ wrapped: wrapLines, json: effectiveMode === 'json' }">{{ displayContent }}</pre>
    </div>

    <div class="cpd-footer">
      <button type="button" class="cpd-copy-btn" @click="copySingleValue">复制单值</button>
      <button
        type="button"
        class="cpd-copy-btn"
        :disabled="isNull"
        title="将二进制 / HEX / Base64 或长文本内容直接保存为本地文件"
        @click="saveCellToLocalFile"
      >
        另存为文件
      </button>
      <button type="button" class="cpd-copy-btn" :disabled="!row" @click="copyCsvRow">复制 CSV 行</button>
      <button type="button" class="cpd-copy-btn" :disabled="!row" @click="copyMarkdownTable">复制 Markdown</button>
      <button type="button" class="cpd-copy-btn primary" :disabled="!row" @click="copyInsertSql">复制 INSERT</button>
    </div>
  </aside>
</template>

<style scoped>
.cell-preview-drawer {
  position: relative;
  display: flex;
  flex-direction: column;
  width: 360px;
  min-width: 280px;
  max-width: 48%;
  height: 100%;
  background: var(--bg-elevated);
  border-left: 1px solid var(--border);
  box-shadow: var(--shadow-card);
  z-index: 6;
}

.cpd-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
}

.cpd-title-block {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  min-width: 0;
}

.cpd-col-name {
  font-weight: 600;
  font-size: 13px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
}

.cpd-type-pill,
.cpd-null-pill,
.cpd-meta-len {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 6px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.cpd-null-pill {
  background: var(--test-bg);
  color: var(--test);
  font-weight: 600;
}

.cpd-empty-pill {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 6px;
  background: rgba(245, 158, 11, 0.16);
  color: #d97706;
  font-family: var(--font-mono);
  font-weight: 600;
}

.cpd-enum-pill {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 6px;
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.cpd-toolbar-toggles {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.cpd-ws-diag-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: rgba(245, 158, 11, 0.08);
}

.cpd-ws-diag-title {
  font-size: 11px;
  font-weight: 600;
  color: #d97706;
}

.cpd-ws-diag-pill {
  font-size: 10.5px;
  font-family: var(--font-mono);
  padding: 1px 6px;
  border-radius: 5px;
  background: rgba(245, 158, 11, 0.16);
  color: var(--text-primary);
}

.cpd-close-btn {
  width: 26px;
  height: 26px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 16px;
  cursor: pointer;
}

.cpd-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.cpd-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--border-subtle);
}

.cpd-seg {
  display: inline-flex;
  background: var(--bg-control);
  border-radius: 7px;
  padding: 2px;
  gap: 2px;
}

.cpd-seg button {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  padding: 4px 8px;
  border-radius: 5px;
  cursor: pointer;
}

.cpd-seg button.active {
  background: var(--bg-elevated);
  color: var(--accent);
  font-weight: 600;
  box-shadow: var(--shadow-card);
}

.cpd-seg button:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.cpd-wrap-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--text-secondary);
  cursor: pointer;
}

.cpd-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 10px 12px;
  background: var(--bg-editor);
}

.cpd-null-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  height: 100%;
  color: var(--text-muted);
  font-size: 12.5px;
}

.cpd-null-badge {
  font-family: var(--font-mono);
  font-size: 13px;
  font-weight: 700;
  padding: 4px 12px;
  border-radius: 999px;
  background: var(--test-bg);
  color: var(--test);
}

.cpd-code {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-primary);
  white-space: pre;
}

.cpd-code.wrapped {
  white-space: pre-wrap;
  word-break: break-word;
}

.cpd-code.json {
  color: var(--accent);
}

.cpd-footer {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 8px 12px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
}

.cpd-copy-btn {
  flex: 1 1 auto;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 11.5px;
  padding: 5px 8px;
  cursor: pointer;
}

.cpd-copy-btn:hover:not(:disabled) {
  background: var(--bg-hover);
  border-color: var(--border-strong);
}

.cpd-copy-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.cpd-copy-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
</style>
