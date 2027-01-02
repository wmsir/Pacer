<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  decodeBinaryPayload,
  type BinaryPayloadDecodeResultDto,
} from '../api/ipc';
import {
  inspectEncodedPayloadInstant,
  parseProtoFieldMap,
} from '../utils/binaryPayloadTools';
import { formatHexDump } from '../utils/commercialTools';
import {
  decompressGzipBytesToUtf8,
  encodeBytesToCellPayload,
  inspectBinaryCellPayload,
  type BinaryPayloadInspection,
} from '../utils/datagripGridTools';
import { decodeCellToBinaryDownload, parseGeoGeometry } from '../utils/gridPivotTools';
import { formatSqlLiteral, quoteIdentifier } from '../utils/sqlTools';
import {
  inspectCellWhitespace,
  lookupEnumLabel,
  parseEnumDictFromComment,
} from '../utils/virtualFkAndDict';
import GeoPreviewSvg from './GeoPreviewSvg.vue';
import JsonTreeSurgicalEditor from './grid/JsonTreeSurgicalEditor.vue';

export interface DrawerColumnMetaItem {
  name: string;
  typeName?: string;
  comment?: string;
  isPk?: boolean;
  nullable?: boolean;
  enumOptions?: Array<{ value: string; label: string }>;
}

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
  database?: string | null;
  primaryKeys?: string[];
  engineKey?: string;
  rowValues?: Record<string, unknown> | null;
  rowIndex?: number;
  totalRows?: number;
  columnsMeta?: DrawerColumnMetaItem[];
  editable?: boolean;
  dirtyColumns?: Set<string>;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string): void;
  (e: 'edit-record-cell', payload: { column: string; value: unknown; isNull: boolean }): void;
  (e: 'step-record-row', delta: -1 | 1): void;
  (e: 'send-sql-to-editor', sql: string): void;
  (
    e: 'upload-cell-binary',
    payload: {
      column: string;
      value: string;
      filename: string;
      byteLength: number;
      encoding: 'hex' | 'base64';
    },
  ): void;
}>();

type DrawerTopTab = 'preview' | 'form';
type PreviewMode = 'auto' | 'text' | 'json' | 'json-tree' | 'hex' | 'geo' | 'media' | 'payload';

const activeTopTab = ref<DrawerTopTab>('preview');
const mode = ref<PreviewMode>('auto');
const wrapLines = ref(true);
const showWhitespaceSymbols = ref(false);
const formFilterText = ref('');

// Binary / Compressed / Serialized Payload Auto-Inspector state
const protoFieldMapText = ref('');
const deepDecodeLoading = ref(false);
const deepDecodeError = ref<string | null>(null);
const deepDecodeResult = ref<BinaryPayloadDecodeResultDto | null>(null);

const parsedProtoFieldMap = computed(() => parseProtoFieldMap(protoFieldMapText.value));

// Binary upload & Gzip async preview state
const binaryUploadInputRef = ref<HTMLInputElement | null>(null);
const binaryUploadEncoding = ref<'hex' | 'base64'>('hex');
const gzipLoading = ref(false);
const gzipError = ref<string | null>(null);
const gzipDecodedText = ref('');
const gzipDecodedBytes = ref(0);
let gzipReqSeq = 0;

const isNull = computed(() => props.value === null || props.value === undefined);
const detectedGeo = computed(() => (isNull.value ? null : parseGeoGeometry(props.value)));
const binaryInspection = computed<BinaryPayloadInspection | null>(() =>
  isNull.value ? null : inspectBinaryCellPayload(props.value),
);
const wsInfo = computed(() => inspectCellWhitespace(props.value));

const isBinaryColumnHint = computed(() =>
  /\b(?:tinyblob|mediumblob|longblob|blob|varbinary|binary|bytea|raw|image)\b/i.test(
    props.columnType ?? '',
  ),
);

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
    if (props.value instanceof Uint8Array) return null;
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

const effectiveMode = computed<'text' | 'json' | 'json-tree' | 'hex' | 'geo' | 'media' | 'payload'>(() => {
  if (mode.value !== 'auto') {
    if (mode.value === 'geo' && detectedGeo.value === null) return 'text';
    if ((mode.value === 'json' || mode.value === 'json-tree') && parsedJsonPretty.value === null) {
      return 'text';
    }
    if (mode.value === 'media' && binaryInspection.value === null) return 'text';
    if (mode.value === 'payload' && isNull.value) return 'text';
    return mode.value;
  }
  const inst = instantPayload.value;
  if (
    inst &&
    (inst.jwt !== null ||
      inst.finalFormat === 'msgpack' ||
      inst.finalFormat === 'protobuf' ||
      (inst.compression !== null && inst.compression.codec !== 'gzip'))
  ) {
    return 'payload';
  }
  const bin = binaryInspection.value;
  if (bin && (bin.isImage || bin.isPdf || bin.isGzip)) return 'media';
  if (detectedGeo.value !== null) return 'geo';
  if (parsedJsonPretty.value !== null) return 'json';
  return 'text';
});

const instantPayload = computed(() =>
  isNull.value ? null : inspectEncodedPayloadInstant(rawText.value, parsedProtoFieldMap.value),
);

const hasSmartPayloadMatch = computed(() => {
  const inst = instantPayload.value;
  if (!inst) return false;
  return (
    inst.jwt !== null ||
    inst.compression !== null ||
    inst.finalFormat === 'msgpack' ||
    inst.finalFormat === 'protobuf' ||
    inst.detectedChain.includes('base64')
  );
});

const effectivePayloadCopyJson = computed<string | null>(() => {
  const deep = deepDecodeResult.value;
  if (deep) {
    for (let i = deep.layers.length - 1; i >= 0; i -= 1) {
      if (deep.layers[i].structuredJson !== undefined) {
        try {
          return JSON.stringify(deep.layers[i].structuredJson, null, 2);
        } catch {
          // ignore
        }
      }
    }
  }
  return instantPayload.value?.copyableJson ?? null;
});

async function runDeepBinaryDecode() {
  if (isNull.value || !rawText.value.trim()) return;
  deepDecodeLoading.value = true;
  deepDecodeError.value = null;
  try {
    const fieldMap = parsedProtoFieldMap.value;
    deepDecodeResult.value = await decodeBinaryPayload({
      rawValue: rawText.value,
      encodingHint: 'auto',
      protoFieldMap: Object.keys(fieldMap).length > 0 ? fieldMap : undefined,
    });
  } catch (err) {
    deepDecodeError.value = err instanceof Error ? err.message : String(err);
  } finally {
    deepDecodeLoading.value = false;
  }
}

function copyDecodedPayloadJson() {
  const target =
    effectivePayloadCopyJson.value ??
    deepDecodeResult.value?.finalPreview ??
    instantPayload.value?.finalPreview ??
    '';
  if (!target) return;
  copyText(target, '解码后 JSON');
}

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
  if (binaryInspection.value) return binaryInspection.value.byteLength;
  if (isNull.value) return 0;
  try {
    return new TextEncoder().encode(rawText.value).length;
  } catch {
    return rawText.value.length;
  }
});

function formatHumanBytes(size: number): string {
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  return `${(size / (1024 * 1024)).toFixed(2)} MB`;
}

function sourceEncodingLabel(enc: BinaryPayloadInspection['sourceEncoding']): string {
  if (enc === 'hex') return 'Hex 0x';
  if (enc === 'pg_bytea') return 'Bytea \\x';
  if (enc === 'data_uri') return 'Data URI';
  if (enc === 'base64') return 'Base64';
  if (enc === 'svg_text') return 'SVG XML';
  return '字节数组';
}

watch(
  () => [props.columnName, props.value],
  () => {
    mode.value = 'auto';
    deepDecodeResult.value = null;
    deepDecodeError.value = null;
  },
);

watch(
  () => binaryInspection.value,
  async (bin) => {
    gzipReqSeq += 1;
    const seq = gzipReqSeq;
    gzipError.value = null;
    gzipDecodedText.value = '';
    gzipDecodedBytes.value = 0;
    if (!bin || !bin.isGzip) {
      gzipLoading.value = false;
      return;
    }
    gzipLoading.value = true;
    const res = await decompressGzipBytesToUtf8(bin.bytes);
    if (seq !== gzipReqSeq) return;
    gzipLoading.value = false;
    if (!res.ok) {
      gzipError.value = res.error || 'Gzip 解压失败';
      return;
    }
    gzipDecodedBytes.value = res.byteLength;
    const trimmed = res.text.trim();
    if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
      try {
        gzipDecodedText.value = JSON.stringify(JSON.parse(trimmed), null, 2);
        return;
      } catch {
        // Use raw UTF-8 text
      }
    }
    gzipDecodedText.value = res.text;
  },
  { immediate: true },
);

// ==================== Single-Record Editable Form View ====================
const activeFormRow = computed<Record<string, unknown>>(
  () => props.rowValues ?? props.row ?? {},
);

const effectiveRowIndex = computed(() => Math.max(0, props.rowIndex ?? 0));
const effectiveTotalRows = computed(() =>
  props.totalRows !== undefined ? Math.max(0, props.totalRows) : props.row || props.rowValues ? 1 : 0,
);
const canStepPrev = computed(() => effectiveRowIndex.value > 0);
const canStepNext = computed(
  () => effectiveTotalRows.value > 0 && effectiveRowIndex.value < effectiveTotalRows.value - 1,
);

const dirtyCount = computed(() => props.dirtyColumns?.size ?? 0);

interface ResolvedFormField {
  name: string;
  typeName: string;
  comment: string;
  isPk: boolean;
  nullable: boolean;
  enumOptions: Array<{ value: string; label: string }>;
}

const formFields = computed<ResolvedFormField[]>(() => {
  const metaMap = new Map<string, DrawerColumnMetaItem>();
  for (const m of props.columnsMeta ?? []) {
    metaMap.set(m.name.toLowerCase(), m);
  }
  const names =
    props.columns.length > 0
      ? props.columns
      : (props.columnsMeta ?? []).map((m) => m.name);

  return names.map((name) => {
    const meta = metaMap.get(name.toLowerCase());
    const comment = meta?.comment?.trim() ?? '';
    let enumOptions = meta?.enumOptions ?? [];
    if (enumOptions.length === 0 && comment) {
      const parsed = parseEnumDictFromComment(comment);
      if (parsed.length > 0) {
        enumOptions = parsed.map((entry) => ({ value: entry.code, label: entry.label }));
      }
    }
    return {
      name,
      typeName: meta?.typeName?.trim() ?? '',
      comment,
      isPk: Boolean(meta?.isPk),
      nullable: meta?.nullable !== false,
      enumOptions,
    };
  });
});

const filteredFormFields = computed(() => {
  const q = formFilterText.value.trim().toLowerCase();
  if (!q) return formFields.value;
  return formFields.value.filter(
    (f) => f.name.toLowerCase().includes(q) || f.comment.toLowerCase().includes(q),
  );
});

function isFormFieldNull(col: string): boolean {
  const v = activeFormRow.value[col];
  return v === null || v === undefined;
}

function isFormFieldDirty(col: string): boolean {
  return Boolean(props.dirtyColumns?.has(col));
}

function formatFormFieldInputValue(col: string): string {
  const v = activeFormRow.value[col];
  if (v === null || v === undefined) return '';
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v, null, 2);
    } catch {
      return String(v);
    }
  }
  return String(v);
}

function isFormFieldMultiline(col: string): boolean {
  const s = formatFormFieldInputValue(col);
  return s.includes('\n') || s.length > 72;
}

function hasEnumValueInOptions(field: ResolvedFormField, rawVal: string): boolean {
  return field.enumOptions.some((o) => o.value === rawVal);
}

function onFormTextInput(col: string, ev: Event) {
  if (!props.editable) return;
  const val = (ev.target as HTMLInputElement | HTMLTextAreaElement).value;
  emit('edit-record-cell', { column: col, value: val, isNull: false });
}

function onFormEnumSelectChange(col: string, ev: Event) {
  if (!props.editable) return;
  const val = (ev.target as HTMLSelectElement).value;
  if (val === '__PACER_FORM_NULL__') {
    emit('edit-record-cell', { column: col, value: null, isNull: true });
    return;
  }
  emit('edit-record-cell', { column: col, value: val, isNull: false });
}

function toggleFormFieldNull(col: string) {
  if (!props.editable) return;
  const currentlyNull = isFormFieldNull(col);
  emit('edit-record-cell', {
    column: col,
    value: currentlyNull ? '' : null,
    isNull: !currentlyNull,
  });
}

function stepFormRow(delta: -1 | 1) {
  emit('step-record-row', delta);
}

// ==================== Copy, Download & Binary Upload Actions ====================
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

function copyGzipDecodedText() {
  if (!gzipDecodedText.value) return;
  copyText(gzipDecodedText.value, 'Gzip 解压内容');
}

function copyCsvRow() {
  const rowObj = props.rowValues ?? props.row;
  if (!rowObj) return;
  const cells = props.columns.map((c) => {
    const v = rowObj[c];
    if (v === null || v === undefined) return '';
    const s = typeof v === 'string' ? v : JSON.stringify(v);
    return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  });
  copyText(cells.join(','), 'CSV 行');
}

function copyMarkdownTable() {
  const rowObj = props.rowValues ?? props.row;
  if (!rowObj || props.columns.length === 0) return;
  const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
  const header = `| ${props.columns.map(esc).join(' | ')} |`;
  const sep = `| ${props.columns.map(() => '---').join(' | ')} |`;
  const vals = props.columns.map((c) => {
    const v = rowObj[c];
    if (v === null || v === undefined) return '*NULL*';
    return esc(typeof v === 'string' ? v : JSON.stringify(v));
  });
  const body = `| ${vals.join(' | ')} |`;
  copyText(`${header}\n${sep}\n${body}`, 'Markdown 表格');
}

function copyInsertSql() {
  const rowObj = props.rowValues ?? props.row;
  if (!rowObj || props.columns.length === 0) return;
  const eng = props.engineKey || 'mysql';
  const tbl = quoteIdentifier(props.tableName || 'table_name', eng);
  const cols = props.columns.map((c) => quoteIdentifier(c, eng)).join(', ');
  const vals = props.columns.map((c) => formatSqlLiteral(rowObj[c])).join(', ');
  copyText(`INSERT INTO ${tbl} (${cols}) VALUES (${vals});`, 'INSERT 语句');
}

function downloadRawBinaryFile() {
  const bin = binaryInspection.value;
  if (!bin) {
    saveCellToLocalFile();
    return;
  }
  const safeBase = (props.columnName || 'binary_cell').replace(/[^\w.-]/g, '_').slice(0, 40) || 'binary_cell';
  const filename = `${safeBase}.${bin.ext}`;
  const safeBytes = new Uint8Array(bin.bytes.byteLength);
  safeBytes.set(bin.bytes);
  const blob = new Blob([safeBytes], { type: bin.mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
  emit('notify', `已下载原始二进制文件：${filename}（${formatHumanBytes(bin.byteLength)}）`);
}

function saveCellToLocalFile() {
  if (isNull.value) return;
  if (binaryInspection.value) {
    downloadRawBinaryFile();
    return;
  }
  const preferBinary = effectiveMode.value === 'hex' || isBinaryColumnHint.value;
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

function openBinaryUploadPicker() {
  if (!props.editable || !props.columnName) return;
  binaryUploadInputRef.value?.click();
}

async function handleBinaryUploadSelected(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file || !props.editable || !props.columnName) return;

  const MAX_BYTES = 4 * 1024 * 1024;
  if (file.size > MAX_BYTES) {
    emit(
      'notify',
      `文件超过 4 MB 上限（当前 ${formatHumanBytes(file.size)}），请选择更小文件写入单元格`,
    );
    return;
  }

  try {
    const ab = await file.arrayBuffer();
    const bytes = new Uint8Array(ab);
    const encoded = encodeBytesToCellPayload(bytes, binaryUploadEncoding.value);
    emit('upload-cell-binary', {
      column: props.columnName,
      value: encoded,
      filename: file.name,
      byteLength: bytes.byteLength,
      encoding: binaryUploadEncoding.value,
    });
  } catch (err) {
    emit('notify', `读取本地二进制文件失败：${String(err)}`);
  }
}

function setTopTab(tab: DrawerTopTab) {
  activeTopTab.value = tab;
}

function setPreviewMode(next: PreviewMode) {
  mode.value = next;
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
        <span v-else class="cpd-meta-len">
          {{ binaryInspection ? `${binaryInspection.label} · ${formatHumanBytes(byteLength)}` : `${rawText.length} 字符 · ${byteLength} B` }}
        </span>
        <span v-if="resolvedEnumLabel" class="cpd-enum-pill" title="来自列注释或自定义字典的枚举译文">
          译文: {{ resolvedEnumLabel }}
        </span>
      </div>
      <button type="button" class="cpd-close-btn" aria-label="关闭预览抽屉" @click="emit('close')">
        ×
      </button>
    </div>

    <!-- Dual Top Tab Switcher: Cell Preview | Single-Record Form View -->
    <div class="cpd-top-tabs" role="tablist" aria-label="抽屉视图模式">
      <button
        type="button"
        role="tab"
        class="cpd-top-tab"
        :aria-selected="activeTopTab === 'preview'"
        :class="{ active: activeTopTab === 'preview' }"
        @click="setTopTab('preview')"
      >
        单元格预览
      </button>
      <button
        type="button"
        role="tab"
        class="cpd-top-tab"
        :aria-selected="activeTopTab === 'form'"
        :class="{ active: activeTopTab === 'form' }"
        @click="setTopTab('form')"
      >
        <span>单行表单编辑</span>
        <span v-if="dirtyCount > 0" class="cpd-dirty-badge">{{ dirtyCount }}</span>
      </button>
    </div>

    <!-- ==================== Tab 1: Cell Preview ==================== -->
    <template v-if="activeTopTab === 'preview'">
      <div class="cpd-toolbar">
        <div class="cpd-seg">
          <button
            type="button"
            :class="{ active: effectiveMode === 'text' }"
            @click="setPreviewMode('text')"
          >
            文本
          </button>
          <button
            type="button"
            :disabled="parsedJsonPretty === null"
            :class="{ active: effectiveMode === 'json' }"
            @click="setPreviewMode('json')"
          >
            JSON
          </button>
          <button
            type="button"
            :disabled="parsedJsonPretty === null"
            :class="{ active: effectiveMode === 'json-tree' }"
            title="可视化折叠树浏览 JSON 并一键生成 JSON_SET / jsonb_set 局部更新 SQL"
            @click="setPreviewMode('json-tree')"
          >
            JSON 树修补
          </button>
          <button
            type="button"
            :disabled="binaryInspection === null"
            :class="{ active: effectiveMode === 'media' }"
            title="魔数嗅探预览 PNG / JPEG / GIF / WebP / SVG / PDF / Gzip"
            @click="setPreviewMode('media')"
          >
            媒体/二进制{{ binaryInspection ? ' ●' : '' }}
          </button>
          <button
            type="button"
            :disabled="isNull"
            :class="{ active: effectiveMode === 'payload' }"
            title="自动解析 Base64 / JWT / Gzip / Zlib / Zstd / Snappy / MessagePack / Protobuf"
            @click="setPreviewMode('payload')"
          >
            载荷解码{{ hasSmartPayloadMatch ? ' ●' : '' }}
          </button>
          <button
            type="button"
            :class="{ active: effectiveMode === 'hex' }"
            @click="setPreviewMode('hex')"
          >
            HEX
          </button>
          <button
            type="button"
            :disabled="detectedGeo === null"
            :class="{ active: effectiveMode === 'geo' }"
            title="纯离线 WKT / GeoJSON 空间几何预览"
            @click="setPreviewMode('geo')"
          >
            空间地图{{ detectedGeo ? ' ●' : '' }}
          </button>
        </div>
        <div class="cpd-toolbar-toggles">
          <label
            v-if="effectiveMode === 'text' && !isNull"
            class="cpd-wrap-toggle"
            title="可视化空格、制表符、换行与零宽字符"
          >
            <input v-model="showWhitespaceSymbols" type="checkbox" />
            <span>显影空白</span>
          </label>
          <label v-if="effectiveMode !== 'media' && effectiveMode !== 'geo'" class="cpd-wrap-toggle">
            <input v-model="wrapLines" type="checkbox" />
            <span>自动换行</span>
          </label>
        </div>
      </div>

      <div v-if="whitespaceDiagnostics.length > 0 && effectiveMode === 'text'" class="cpd-ws-diag-bar">
        <span class="cpd-ws-diag-title">不可见字符诊断</span>
        <span v-for="tag in whitespaceDiagnostics" :key="tag" class="cpd-ws-diag-pill">
          {{ tag }}
        </span>
      </div>

      <!-- Editable Binary Upload Bar (shown for binary columns, detected binary payloads, or HEX mode) -->
      <div
        v-if="editable && columnName && (binaryInspection || isBinaryColumnHint || effectiveMode === 'hex')"
        class="cpd-bin-upload-bar"
      >
        <input
          ref="binaryUploadInputRef"
          type="file"
          style="display: none"
          @change="handleBinaryUploadSelected"
        />
        <select v-model="binaryUploadEncoding" class="cpd-bin-enc-select" title="写入单元格的二进制编码格式">
          <option value="hex">Hex (0x...)</option>
          <option value="base64">Base64</option>
        </select>
        <button
          type="button"
          class="cpd-copy-btn"
          title="读取本地图片/PDF/任意二进制文件并写入当前单元格编辑缓冲"
          @click="openBinaryUploadPicker"
        >
          从本地文件写入二进制
        </button>
      </div>

      <div class="cpd-body">
        <div v-if="isNull" class="cpd-null-state">
          <span class="cpd-null-badge">NULL</span>
          <p>该单元格为 SQL 空值（非空字符串）</p>
          <button
            v-if="editable && columnName && isBinaryColumnHint"
            type="button"
            class="cpd-copy-btn"
            style="flex: 0 0 auto"
            @click="openBinaryUploadPicker"
          >
            从本地文件写入二进制
          </button>
        </div>

        <GeoPreviewSvg
          v-else-if="effectiveMode === 'geo' && detectedGeo"
          :geometry="detectedGeo"
          @notify="(msg) => emit('notify', msg)"
        />

        <!-- Auto-Inspector: Base64 / JWT / Gzip / Zlib / Zstd / Snappy / MessagePack / Protobuf -->
        <div v-else-if="effectiveMode === 'payload' && instantPayload" class="cpd-payload-card">
          <div class="cpd-binary-meta-row">
            <span
              v-for="step in (deepDecodeResult?.detectedChain ?? instantPayload.detectedChain)"
              :key="`chain-${step}`"
              class="cpd-bin-badge kind"
            >
              {{ step.toUpperCase() }}
            </span>
            <span
              v-if="instantPayload.jwt"
              class="cpd-bin-badge"
              :class="instantPayload.jwt.expired ? 'cpd-jwt-exp' : 'cpd-jwt-ok'"
            >
              JWT {{ instantPayload.jwt.algorithm }} · {{ instantPayload.jwt.expirySummary }}
            </span>
            <span v-if="instantPayload.compression" class="cpd-bin-badge">
              {{ instantPayload.compression.label }} ({{ instantPayload.compression.magicHex }})
            </span>
            <span class="cpd-bin-badge">{{ formatHumanBytes(instantPayload.byteLength) }}</span>
          </div>

          <div class="cpd-payload-actions">
            <button
              type="button"
              class="cpd-mini-btn"
              :disabled="deepDecodeLoading"
              title="调用原生多层解码引擎解压 Gzip / Zlib / Zstd / Snappy 与嵌套二进制流"
              @click="runDeepBinaryDecode"
            >
              {{ deepDecodeLoading ? '解码中...' : '原生深度解码' }}
            </button>
            <button
              type="button"
              class="cpd-mini-btn"
              :disabled="!effectivePayloadCopyJson && !instantPayload.finalPreview"
              @click="copyDecodedPayloadJson"
            >
              一键复制 JSON
            </button>
          </div>

          <div v-if="deepDecodeError" class="cpd-gzip-state is-error">{{ deepDecodeError }}</div>

          <!-- JWT Structured Breakdown -->
          <div v-if="instantPayload.jwt" class="cpd-jwt-box">
            <div class="cpd-jwt-meta">
              <span v-if="instantPayload.jwt.issuedAtIso">签发: {{ instantPayload.jwt.issuedAtIso }}</span>
              <span v-if="instantPayload.jwt.expiresAtIso">过期: {{ instantPayload.jwt.expiresAtIso }}</span>
            </div>
            <pre class="cpd-code wrapped json">{{ instantPayload.finalPreview }}</pre>
          </div>

          <!-- Protobuf Wire Tags + Custom .proto Field Map -->
          <div
            v-if="instantPayload.protobufFields.length > 0 || instantPayload.finalFormat === 'binary' || instantPayload.finalFormat === 'protobuf'"
            class="cpd-proto-box"
          >
            <label class="cpd-proto-label">自定义 .proto 字段映射（支持 JSON / `1=user_id` / `.proto` 语法）</label>
            <textarea
              v-model="protoFieldMapText"
              class="cpd-form-input cpd-form-textarea"
              rows="2"
              placeholder="例如：1=user_id&#10;2=order_no 或 string user_name = 2;"
            />
            <table v-if="instantPayload.protobufFields.length > 0" class="cpd-proto-table">
              <thead>
                <tr>
                  <th>Tag #</th>
                  <th>字段名</th>
                  <th>Wire 类型</th>
                  <th>解码值</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(pf, pIdx) in instantPayload.protobufFields" :key="`pf-${pf.fieldNumber}-${pIdx}`">
                  <td>#{{ pf.fieldNumber }}</td>
                  <td>{{ pf.fieldName }}</td>
                  <td>{{ pf.wireTypeName }}</td>
                  <td>{{ pf.rawDisplay }}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- Decoded Layers Preview -->
          <div
            v-for="(layer, lIdx) in (deepDecodeResult?.layers ?? instantPayload.layers)"
            :key="`lay-${lIdx}-${layer.format}`"
            class="cpd-layer-box"
          >
            <div class="cpd-layer-head">
              <strong>{{ layer.layer }}</strong>
              <span class="cpd-bin-badge">{{ layer.format }} · {{ formatHumanBytes(layer.byteLength) }}</span>
            </div>
            <div class="cpd-form-comment">{{ layer.summary }}</div>
            <pre class="cpd-code wrapped">{{ layer.previewText }}</pre>
          </div>
        </div>

        <!-- Magic-Number Binary / Image / SVG / PDF / Gzip Preview Card -->
        <div v-else-if="effectiveMode === 'media' && binaryInspection" class="cpd-binary-card">
          <div class="cpd-binary-meta-row">
            <span class="cpd-bin-badge kind">{{ binaryInspection.label }}</span>
            <span class="cpd-bin-badge">{{ binaryInspection.mime }}</span>
            <span class="cpd-bin-badge">{{ formatHumanBytes(binaryInspection.byteLength) }}</span>
            <span class="cpd-bin-badge">{{ sourceEncodingLabel(binaryInspection.sourceEncoding) }}</span>
            <span v-if="binaryInspection.pdfVersion" class="cpd-bin-badge">
              v{{ binaryInspection.pdfVersion }}
            </span>
          </div>

          <!-- Raster Image or SVG Visual Preview -->
          <div v-if="binaryInspection.isImage && binaryInspection.dataUrl" class="cpd-image-stage">
            <img
              :src="binaryInspection.dataUrl"
              :alt="`${columnName} 二进制图片预览`"
              class="cpd-image-preview"
            />
          </div>

          <!-- PDF Document Summary Card -->
          <div v-else-if="binaryInspection.isPdf" class="cpd-doc-card">
            <div class="cpd-doc-icon">PDF</div>
            <div class="cpd-doc-info">
              <strong>PDF 文档载荷{{ binaryInspection.pdfVersion ? ` (PDF ${binaryInspection.pdfVersion})` : '' }}</strong>
              <span>文件大小：{{ formatHumanBytes(binaryInspection.byteLength) }}</span>
              <span class="cpd-hex-snippet">头字节：{{ binaryInspection.hexPreview }}</span>
            </div>
            <button type="button" class="cpd-copy-btn primary" @click="downloadRawBinaryFile">
              下载原始 PDF 文件
            </button>
          </div>

          <!-- Gzip Decompression Preview -->
          <div v-else-if="binaryInspection.isGzip" class="cpd-gzip-box">
            <div class="cpd-gzip-head">
              <strong>Gzip 解压文本预览</strong>
              <span v-if="!gzipLoading && !gzipError" class="cpd-bin-badge">
                解压后 {{ formatHumanBytes(gzipDecodedBytes) }}
              </span>
              <button
                v-if="gzipDecodedText"
                type="button"
                class="cpd-mini-btn"
                @click="copyGzipDecodedText"
              >
                复制解压内容
              </button>
            </div>
            <div v-if="gzipLoading" class="cpd-gzip-state">正在解压 Gzip 流...</div>
            <div v-else-if="gzipError" class="cpd-gzip-state is-error">{{ gzipError }}</div>
            <pre v-else class="cpd-code wrapped">{{ gzipDecodedText || '(空内容)' }}</pre>
          </div>

          <!-- Generic Binary Payload -->
          <div v-else class="cpd-generic-bin">
            <div class="cpd-hex-snippet">头部字节：{{ binaryInspection.hexPreview }}</div>
            <pre class="cpd-code">{{ formatHexDump(rawText) }}</pre>
          </div>

          <div class="cpd-binary-actions">
            <button type="button" class="cpd-copy-btn primary" @click="downloadRawBinaryFile">
              下载原始二进制文件 (.{{ binaryInspection.ext }})
            </button>
          </div>
        </div>

        <JsonTreeSurgicalEditor
          v-else-if="effectiveMode === 'json-tree' && parsedJsonPretty !== null"
          :value="value"
          :column-name="columnName"
          :table-name="tableName"
          :database="database"
          :dialect="engineKey"
          :row="rowValues ?? row"
          :primary-keys="primaryKeys"
          :editable="editable"
          @apply-json-value="
            (nextJson) => emit('edit-record-cell', { column: columnName, value: nextJson, isNull: false })
          "
          @send-sql-to-editor="(sql) => emit('send-sql-to-editor', sql)"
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
          {{ binaryInspection ? '下载原始文件' : '另存为文件' }}
        </button>
        <button type="button" class="cpd-copy-btn" :disabled="!row && !rowValues" @click="copyCsvRow">
          复制 CSV 行
        </button>
        <button type="button" class="cpd-copy-btn" :disabled="!row && !rowValues" @click="copyMarkdownTable">
          复制 Markdown
        </button>
        <button type="button" class="cpd-copy-btn primary" :disabled="!row && !rowValues" @click="copyInsertSql">
          复制 INSERT
        </button>
      </div>
    </template>

    <!-- ==================== Tab 2: Editable Single-Record Form View ==================== -->
    <template v-else>
      <div class="cpd-form-toolbar">
        <div class="cpd-form-nav">
          <button
            type="button"
            class="cpd-mini-btn"
            :disabled="!canStepPrev"
            title="切换到上一行"
            @click="stepFormRow(-1)"
          >
            &lt; 上一行
          </button>
          <span class="cpd-form-pos">
            第 {{ effectiveTotalRows > 0 ? effectiveRowIndex + 1 : 0 }} / {{ effectiveTotalRows }} 行
          </span>
          <button
            type="button"
            class="cpd-mini-btn"
            :disabled="!canStepNext"
            title="切换到下一行"
            @click="stepFormRow(1)"
          >
            下一行 &gt;
          </button>
        </div>
        <input
          v-model="formFilterText"
          type="text"
          class="cpd-form-search"
          placeholder="按列名或注释过滤字段..."
        />
      </div>

      <div v-if="!editable" class="cpd-form-readonly-hint">
        当前结果集为只读或视图模式，表单仅支持浏览与复制。
      </div>

      <div class="cpd-body cpd-form-body">
        <div v-if="filteredFormFields.length === 0" class="cpd-null-state">
          <p>暂无匹配的字段列</p>
        </div>

        <div
          v-for="field in filteredFormFields"
          :key="`form-${field.name}`"
          class="cpd-form-field"
          :class="{
            active: field.name === columnName,
            dirty: isFormFieldDirty(field.name),
          }"
        >
          <div class="cpd-form-field-head">
            <div class="cpd-form-field-title">
              <span v-if="field.isPk" class="cpd-pk-pill">PK</span>
              <span class="cpd-form-col-name" :title="field.name">{{ field.name }}</span>
              <span v-if="field.typeName" class="cpd-type-pill">{{ field.typeName }}</span>
              <span v-if="!field.nullable" class="cpd-notnull-tag" title="非空约束">NN</span>
              <span v-if="isFormFieldDirty(field.name)" class="cpd-dirty-tag">已改</span>
            </div>
            <button
              type="button"
              class="cpd-null-toggle"
              :class="{ active: isFormFieldNull(field.name) }"
              :disabled="!editable"
              title="切换当前字段为 SQL NULL 或空值"
              @click="toggleFormFieldNull(field.name)"
            >
              NULL
            </button>
          </div>

          <div v-if="field.comment" class="cpd-form-comment">{{ field.comment }}</div>

          <select
            v-if="field.enumOptions.length > 0"
            class="cpd-form-input"
            :disabled="!editable"
            :value="isFormFieldNull(field.name) ? '__PACER_FORM_NULL__' : formatFormFieldInputValue(field.name)"
            @change="onFormEnumSelectChange(field.name, $event)"
          >
            <option value="__PACER_FORM_NULL__">&lt;NULL&gt;</option>
            <option
              v-if="!isFormFieldNull(field.name) && !hasEnumValueInOptions(field, formatFormFieldInputValue(field.name))"
              :value="formatFormFieldInputValue(field.name)"
            >
              {{ formatFormFieldInputValue(field.name) }}（当前值）
            </option>
            <option v-for="opt in field.enumOptions" :key="`opt-${field.name}-${opt.value}`" :value="opt.value">
              {{ opt.value }} — {{ opt.label }}
            </option>
          </select>

          <textarea
            v-else-if="isFormFieldMultiline(field.name)"
            class="cpd-form-input cpd-form-textarea"
            rows="3"
            :readonly="!editable"
            :placeholder="isFormFieldNull(field.name) ? '<NULL>' : ''"
            :value="formatFormFieldInputValue(field.name)"
            @input="onFormTextInput(field.name, $event)"
          />

          <input
            v-else
            type="text"
            class="cpd-form-input"
            :readonly="!editable"
            :placeholder="isFormFieldNull(field.name) ? '<NULL>' : ''"
            :value="formatFormFieldInputValue(field.name)"
            @input="onFormTextInput(field.name, $event)"
          />
        </div>
      </div>

      <div class="cpd-footer">
        <button type="button" class="cpd-copy-btn" :disabled="!row && !rowValues" @click="copyCsvRow">
          复制 CSV 行
        </button>
        <button type="button" class="cpd-copy-btn" :disabled="!row && !rowValues" @click="copyMarkdownTable">
          复制 Markdown
        </button>
        <button type="button" class="cpd-copy-btn primary" :disabled="!row && !rowValues" @click="copyInsertSql">
          复制 INSERT
        </button>
      </div>
    </template>
  </aside>
</template>

<style scoped>
.cell-preview-drawer {
  position: relative;
  display: flex;
  flex-direction: column;
  width: 390px;
  min-width: 300px;
  max-width: 50%;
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
  padding: 9px 12px;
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

.cpd-top-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.cpd-top-tab {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  padding: 5px 8px;
  cursor: pointer;
}

.cpd-top-tab.active {
  background: var(--bg-elevated);
  border-color: var(--border);
  color: var(--accent);
  font-weight: 600;
  box-shadow: var(--shadow-card);
}

.cpd-dirty-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 17px;
  height: 17px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--test);
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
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

.cpd-bin-upload-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.cpd-bin-enc-select {
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 11.5px;
  padding: 4px 6px;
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
  gap: 6px;
  flex-wrap: wrap;
  padding: 7px 10px;
  border-bottom: 1px solid var(--border-subtle);
}

.cpd-seg {
  display: inline-flex;
  background: var(--bg-control);
  border-radius: 7px;
  padding: 2px;
  gap: 2px;
  flex-wrap: wrap;
}

.cpd-seg button {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11px;
  padding: 4px 7px;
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

/* Binary / Image / PDF / Gzip Preview Card */
.cpd-binary-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.cpd-binary-meta-row {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.cpd-bin-badge {
  font-size: 11px;
  font-family: var(--font-mono);
  padding: 2px 7px;
  border-radius: 6px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.cpd-bin-badge.kind {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
  font-family: inherit;
}

.cpd-image-stage {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 150px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background-image:
    linear-gradient(45deg, rgba(128, 128, 128, 0.12) 25%, transparent 25%),
    linear-gradient(-45deg, rgba(128, 128, 128, 0.12) 25%, transparent 25%),
    linear-gradient(45deg, transparent 75%, rgba(128, 128, 128, 0.12) 75%),
    linear-gradient(-45deg, transparent 75%, rgba(128, 128, 128, 0.12) 75%);
  background-size: 16px 16px;
  background-position: 0 0, 0 8px, 8px -8px, -8px 0;
}

.cpd-image-preview {
  max-width: 100%;
  max-height: 280px;
  object-fit: contain;
  border-radius: 4px;
}

.cpd-doc-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-chrome);
}

.cpd-doc-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 4px 10px;
  border-radius: 6px;
  background: rgba(220, 38, 38, 0.15);
  color: #dc2626;
  font-weight: 700;
  font-size: 12px;
  font-family: var(--font-mono);
}

.cpd-doc-info {
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 12px;
  color: var(--text-primary);
}

.cpd-hex-snippet {
  font-size: 11px;
  font-family: var(--font-mono);
  color: var(--text-muted);
  word-break: break-all;
}

.cpd-gzip-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
}

.cpd-gzip-head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12px;
}

.cpd-gzip-state {
  font-size: 12px;
  color: var(--text-secondary);
}

.cpd-gzip-state.is-error {
  color: var(--prod);
}

.cpd-generic-bin {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.cpd-binary-actions {
  display: flex;
  gap: 6px;
}

/* Editable Single-Record Form View */
.cpd-form-toolbar {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.cpd-form-nav {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.cpd-form-pos {
  font-size: 11.5px;
  font-family: var(--font-mono);
  color: var(--text-secondary);
}

.cpd-mini-btn {
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 11px;
  padding: 3px 8px;
  cursor: pointer;
}

.cpd-mini-btn:hover:not(:disabled) {
  background: var(--bg-hover);
}

.cpd-mini-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.cpd-form-search {
  width: 100%;
  box-sizing: border-box;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 11.5px;
  padding: 4px 8px;
}

.cpd-form-readonly-hint {
  padding: 5px 10px;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-control);
  border-bottom: 1px solid var(--border-subtle);
}

.cpd-form-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cpd-form-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 9px;
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-elevated);
}

.cpd-form-field.active {
  border-color: var(--accent);
}

.cpd-form-field.dirty {
  border-color: var(--test);
  background: rgba(245, 158, 11, 0.06);
}

.cpd-form-field-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.cpd-form-field-title {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  flex-wrap: wrap;
}

.cpd-form-col-name {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
  word-break: break-all;
}

.cpd-pk-pill {
  font-size: 9.5px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
}

.cpd-notnull-tag {
  font-size: 9.5px;
  font-family: var(--font-mono);
  padding: 0 4px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-muted);
}

.cpd-dirty-tag {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--test-bg);
  color: var(--test);
}

.cpd-null-toggle {
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 600;
  padding: 2px 6px;
  cursor: pointer;
  flex-shrink: 0;
}

.cpd-null-toggle.active {
  background: var(--test-bg);
  border-color: var(--test);
  color: var(--test);
}

.cpd-null-toggle:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.cpd-form-comment {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.35;
}

.cpd-form-input {
  width: 100%;
  box-sizing: border-box;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12px;
  padding: 5px 8px;
}

.cpd-form-textarea {
  resize: vertical;
  min-height: 60px;
  line-height: 1.45;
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

.cpd-payload-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cpd-payload-actions {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.cpd-jwt-ok {
  background: var(--dev-bg);
  color: var(--dev);
}

.cpd-jwt-exp {
  background: var(--prod-bg);
  color: var(--prod);
}

.cpd-jwt-meta {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 11px;
  color: var(--text-muted);
  margin-bottom: 4px;
}

.cpd-proto-box,
.cpd-layer-box {
  padding: 7px 9px;
  border-radius: 7px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-elevated);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.cpd-proto-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
}

.cpd-proto-table {
  width: 100%;
  border-collapse: collapse;
  font-family: var(--font-mono);
  font-size: 11px;
}

.cpd-proto-table th,
.cpd-proto-table td {
  padding: 3px 6px;
  border-bottom: 1px solid var(--border-subtle);
  text-align: left;
  word-break: break-all;
}

.cpd-layer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 11.5px;
}
</style>
