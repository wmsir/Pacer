<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import {
  Compartment,
  EditorSelection,
  EditorState,
  Prec,
  RangeSetBuilder,
  StateEffect,
  StateField,
} from '@codemirror/state';
import {
  Decoration,
  type DecorationSet,
  EditorView,
  GutterMarker,
  type PluginValue,
  type Tooltip,
  ViewPlugin,
  type ViewUpdate,
  WidgetType,
  crosshairCursor,
  drawSelection,
  gutter,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
  hoverTooltip,
  keymap,
  lineNumbers,
  rectangularSelection,
  showTooltip,
} from '@codemirror/view';
import {
  copyLineDown,
  defaultKeymap,
  deleteLine,
  history,
  historyKeymap,
  indentWithTab,
  moveLineDown,
  moveLineUp,
  toggleBlockComment,
  toggleLineComment,
} from '@codemirror/commands';
import {
  HighlightStyle,
  LanguageDescription,
  bracketMatching,
  defaultHighlightStyle,
  foldGutter,
  foldKeymap,
  indentOnInput,
  syntaxHighlighting,
} from '@codemirror/language';
import { tags as lezerTags } from '@lezer/highlight';
import {
  highlightSelectionMatches,
  openSearchPanel,
  searchKeymap,
  selectNextOccurrence,
} from '@codemirror/search';
import {
  acceptCompletion,
  autocompletion,
  closeBrackets,
  closeBracketsKeymap,
  closeCompletion,
  completionKeymap,
  completionStatus,
  hasNextSnippetField,
  hasPrevSnippetField,
  nextSnippetField,
  pickedCompletion,
  prevSnippetField,
  snippet,
  startCompletion,
  type Completion,
  type CompletionContext,
  type CompletionResult,
} from '@codemirror/autocomplete';
import {
  MySQL,
  PostgreSQL,
  SQLite,
  StandardSQL,
  sql as sqlLang,
} from '@codemirror/lang-sql';
import { markdown as markdownLang } from '@codemirror/lang-markdown';
import { oneDark } from '@codemirror/theme-one-dark';

import {
  isNativeRuntime,
  readLargeFileSlice,
  type ColumnMeta,
  type ForeignKeyMeta,
  type MarkdownSqlBlock,
} from '../api/ipc';
import {
  analyzeSqlDiagnostics,
  applyRenameSymbol,
  getSqlIntentionActions,
  prepareRenameSymbol,
  resolveDbSymbolAtOffset,
  type RenameSymbolContext,
  type SqlDiagnosticItem,
  type SqlIntentionAction,
  type SqlIntentionEventPayload,
} from '../utils/sqlDiagnostics';
import {
  buildPostfixCompletions,
  createVimModeExtension,
  extractExecutableRangesAtOffset,
  getFunctionParameterInfoAtOffset,
  type ActiveFunctionParamInfo,
  type ExecutableSqlCandidate,
  type VimMode,
} from '../utils/datagripEditorIntel';
import { useI18n } from '../i18n';
import { extractMarkdownSqlBlocksLocal } from '../utils/sqlTools';
import {
  MAX_FULL_PARSE_CHARS,
  MAX_INLAY_WIDGETS_PER_RENDER,
  findActiveInsertPair,
  formatInsertInlayLabel,
  getPairedJumpRange,
  parseInsertStatements,
  type ActiveInsertPair,
  type InsertStatementInfo,
} from '../utils/insertHints';
import {
  detectUpdateSetColumnTarget,
  extractHoverIdentifierAtPos,
  findActiveUpdatePair,
  parseUpdateStatements,
  splitSqlStatementsWithRanges,
  type SqlErrorDiagnostic,
  type SqlStatementRange,
  type UpdateStatementInfo,
} from '../utils/sqlIntel';
import { comboToCodeMirrorKey, useKeymap } from '../utils/keymap';
import {
  formatSqlWithProfile,
  loadSqlFormatterProfile,
  suggestSmartJoinClauses,
  type SqlFormatterProfile,
} from '../utils/smartJoinAndFormatter';
import {
  buildLimitClauseForEngine,
  extractReferencedTablesInStatement,
  formatCompletionIdentifier,
  formatTemplatePreview,
  normalizeLiveTemplate,
  resolveLiveTemplateForContext,
  useLiveTemplates,
  type SqlLiveTemplate,
} from '../utils/liveTemplates';
import {
  expandStudioPostfixSql,
  listStudioPostfixSuggestions,
} from '../utils/omniStudioTools';

export interface InsertCursorSummary {
  tableName: string;
  schemaName: string | null;
  columnName: string | null;
  columnIndex: number;
  columnCount: number;
  activeSide: 'value' | 'column';
  isOverflow: boolean;
  fromSchema: boolean;
  columnFrom: number | null;
  columnTo: number | null;
  valueFrom: number | null;
  valueTo: number | null;
  dataType?: string | null;
  comment?: string | null;
  isPrimaryKey?: boolean;
}

export interface GotoDefinitionPayload {
  kind: 'table' | 'column';
  tableName: string;
  columnName?: string | null;
  aliasName?: string | null;
}

export interface DbObjectDragPayload {
  kind?: 'table' | 'column' | 'columns' | string;
  table?: string;
  tableName?: string;
  column?: string;
  columnName?: string;
  columns?: string[];
  dbName?: string;
  engineKey?: string;
}

export interface EditorCursorTelemetry {
  line: number;
  col: number;
  lineCount: number;
  charCount: number;
  cursorOffset: number;
  selectedText: string;
  selectedChars: number;
  selectedLines: number;
  insertPair?: InsertCursorSummary | null;
  activeStatement?: {
    from: number;
    to: number;
    startLine: number;
    endLine: number;
  } | null;
  diagnosticCounts?: {
    errors: number;
    warnings: number;
    info: number;
  };
  bookmarkedLines?: number[];
}

const recomputeInsertHintsEffect = StateEffect.define<void>();
const setDiagnosticsEffect = StateEffect.define<SqlDiagnosticItem[]>();
const toggleBookmarkLineEffect = StateEffect.define<number>();
const clearBookmarksEffect = StateEffect.define<void>();
const setRunScopeHighlightEffect = StateEffect.define<{ from: number; to: number } | null>();

const props = withDefaults(
  defineProps<{
    modelValue: string;
    fileKind: string;
    engineKey: string;
    theme: 'dark' | 'light' | 'eyecare';
    readOnly?: boolean;
    fontSize?: number;
    wordWrap?: boolean;
    insertHints?: boolean;
    showInlayHints?: boolean;
    vimMode?: boolean;
    schemaMap?: Record<string, string[]>;
    columnMetaMap?: Record<string, ColumnMeta[]>;
    tableCommentMap?: Record<string, string>;
    foreignKeyMap?: Record<string, ForeignKeyMeta[]>;
    errorDiagnostic?: SqlErrorDiagnostic | null;
    maxRowsLimit?: number | null;
    runLabel?: string;
    explainLabel?: string;
    copyConsoleLabel?: string;
    diagnosticsEnabled?: boolean;
    filePath?: string | null;
    totalBytes?: number | null;
    largeFileThresholdBytes?: number;
  }>(),
  {
    showInlayHints: true,
    vimMode: false,
  },
);

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void;
  (e: 'cursor-change', telemetry: EditorCursorTelemetry): void;
  (e: 'run-shortcut', all: boolean): void;
  (e: 'run-statement', payload: { sql: string; from: number; to: number }): void;
  (e: 'run-pinned', payload: { sql: string; from: number; to: number }): void;
  (e: 'visual-explain', payload: { sql: string; from: number; to: number }): void;
  (
    e: 'find-usages',
    payload: SqlIntentionEventPayload & { sql?: string },
  ): void;
  (e: 'safe-rename-db', payload: SqlIntentionEventPayload): void;
  (e: 'vim-mode-status', mode: VimMode | null): void;
  (e: 'goto-table', tableName: string): void;
  (e: 'goto-definition', payload: GotoDefinitionPayload): void;
  (e: 'explain-shortcut'): void;
  (e: 'save-shortcut'): void;
  (e: 'format-shortcut'): void;
  (e: 'open-formatter-profile'): void;
  (e: 'run-md-block', block: MarkdownSqlBlock): void;
  (e: 'explain-md-block', block: MarkdownSqlBlock): void;
  (e: 'open-md-block-console', block: MarkdownSqlBlock): void;
  (e: 'ensure-schema-loaded'): void;
  (e: 'table-picked', tableName: string): void;
  (e: 'bookmarks-change', lines: number[]): void;
  (e: 'diagnostics-change', items: SqlDiagnosticItem[]): void;
  (
    e: 'open-ai-assistant',
    payload: { mode: 'text_to_sql' | 'fix_error' | 'optimize'; sql: string; selectedSql: string },
  ): void;
  (
    e: 'inline-ai-rewrite',
    payload: { sql: string; selectedSql: string },
  ): void;
  (e: 'open-local-history'): void;
  (e: 'open-split-compare'): void;
  (e: 'object-dropped', payload: { kind: string; text: string }): void;
}>();

const { t } = useI18n();
const userKeymap = useKeymap();
const liveTemplates = useLiveTemplates();
const shellEl = ref<HTMLDivElement | null>(null);
const hostEl = ref<HTMLDivElement | null>(null);
let view: EditorView | null = null;
let syncingFromProp = false;
let lastEmittedDoc = props.modelValue;
let schemaReconfigureTimer: number | null = null;
let diagnosticsTimer: number | null = null;
let cachedDocRef: EditorState['doc'] | null = null;
let cachedDocText = '';

// ==================== IDE Power UI Overlay States ====================
const SLICE_CHUNK_BYTES = 262_144;
const largeFileForceFullEdit = ref(false);
const sliceOffsetBytes = ref(0);
const sliceNextOffsetBytes = ref(0);
const sliceTotalBytes = ref(0);
const sliceEof = ref(true);
const sliceLoading = ref(false);
const sliceError = ref<string | null>(null);
const sliceText = ref<string | null>(null);

const isDbObjectDragging = ref(false);
let dragDepth = 0;

const intentionMenu = ref<{
  open: boolean;
  x: number;
  y: number;
  actions: SqlIntentionAction[];
  activeIdx: number;
}>({
  open: false,
  x: 16,
  y: 16,
  actions: [],
  activeIdx: 0,
});

const renameBar = ref<{
  open: boolean;
  x: number;
  y: number;
  context: RenameSymbolContext | null;
  draft: string;
  error: string;
}>({
  open: false,
  x: 16,
  y: 16,
  context: null,
  draft: '',
  error: '',
});
const intentionMenuRef = ref<HTMLDivElement | null>(null);
const renameInputRef = ref<HTMLInputElement | null>(null);
const quickDocCardRef = ref<HTMLDivElement | null>(null);
const runScopeMenuRef = ref<HTMLDivElement | null>(null);
const gutterRunMenuRef = ref<HTMLDivElement | null>(null);

const runScopeMenu = ref<{
  open: boolean;
  x: number;
  y: number;
  candidates: ExecutableSqlCandidate[];
  activeIdx: number;
}>({
  open: false,
  x: 16,
  y: 16,
  candidates: [],
  activeIdx: 0,
});

const gutterRunMenu = ref<{
  open: boolean;
  x: number;
  y: number;
  stmt: SqlStatementRange | null;
  activeIdx: number;
}>({
  open: false,
  x: 16,
  y: 16,
  stmt: null,
  activeIdx: 0,
});

const paramInfoPopup = ref<{
  open: boolean;
  x: number;
  y: number;
  info: ActiveFunctionParamInfo | null;
}>({
  open: false,
  x: 16,
  y: 16,
  info: null,
});

const activeVimMode = ref<VimMode | null>(null);
const inlayHintsEnabled = computed(
  () => props.showInlayHints !== false && props.insertHints !== false,
);

interface QuickDocColumnRow {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  fkTarget: string | null;
  defaultValue: string | null;
  comment: string | null;
}

const quickDoc = ref<{
  open: boolean;
  x: number;
  y: number;
  tableName: string;
  aliasName: string | null;
  tableComment: string;
  columns: QuickDocColumnRow[];
  highlightColumn: string | null;
}>({
  open: false,
  x: 16,
  y: 16,
  tableName: '',
  aliasName: null,
  tableComment: '',
  columns: [],
  highlightColumn: null,
});

const liveDiagnostics = ref<SqlDiagnosticItem[]>([]);
const bookmarkedLinesRef = ref<number[]>([]);

const largeFileThreshold = computed(() => props.largeFileThresholdBytes ?? 524_288);
const effectiveTotalBytes = computed(() => {
  if (typeof props.totalBytes === 'number' && props.totalBytes > 0) {
    return props.totalBytes;
  }
  return props.modelValue ? props.modelValue.length : 0;
});
const isLargeFileActive = computed(
  () => !largeFileForceFullEdit.value && effectiveTotalBytes.value > largeFileThreshold.value,
);
const effectiveReadOnly = computed(() => Boolean(props.readOnly) || isLargeFileActive.value);

function formatSizeShort(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

const MAX_MARKDOWN_SCAN_CHARS = 1_000_000;
const MAX_FALLBACK_COLUMN_COMPLETIONS = 500;
const MAX_TABLE_COMPLETIONS = 1000;

function getDocString(doc: EditorState['doc']): string {
  if (doc === cachedDocRef) return cachedDocText;
  cachedDocRef = doc;
  cachedDocText = doc.toString();
  return cachedDocText;
}

interface IndexedSchemaMetadata {
  tableKeyByLower: Map<string, string>;
  columnsByTable: Map<string, string[]>;
  colMetaByTableLower: Map<string, Map<string, ColumnMeta>>;
  tableCommentByKey: Map<string, string>;
  tableKeys: string[];
}

const metadataIndex = computed<IndexedSchemaMetadata>(() => {
  const schema = props.schemaMap ?? {};
  const colMetaMap = props.columnMetaMap ?? {};
  const tblComments = props.tableCommentMap ?? {};

  const tableKeyByLower = new Map<string, string>();
  const columnsByTable = new Map<string, string[]>();
  const tableCommentByKey = new Map<string, string>();
  const tableKeys = Object.keys(schema);

  for (let i = 0; i < tableKeys.length; i += 1) {
    const tbl = tableKeys[i];
    const low = tbl.toLowerCase();
    if (!tableKeyByLower.has(low)) tableKeyByLower.set(low, tbl);
    columnsByTable.set(tbl, schema[tbl] ?? []);
    const cmt = tblComments[tbl]?.trim();
    if (cmt) tableCommentByKey.set(tbl, cmt);
  }

  const colMetaByTableLower = new Map<string, Map<string, ColumnMeta>>();
  for (const [rawKey, cols] of Object.entries(colMetaMap)) {
    if (!cols || cols.length === 0) continue;
    const lowKey = rawKey.toLowerCase();
    let colMap = colMetaByTableLower.get(lowKey);
    if (!colMap) {
      colMap = new Map<string, ColumnMeta>();
      colMetaByTableLower.set(lowKey, colMap);
    }
    for (let i = 0; i < cols.length; i += 1) {
      const c = cols[i];
      const lowCol = c.name.toLowerCase();
      if (!colMap.has(lowCol)) colMap.set(lowCol, c);
    }
  }

  return {
    tableKeyByLower,
    columnsByTable,
    colMetaByTableLower,
    tableCommentByKey,
    tableKeys,
  };
});

function parseMarkdownBlocksForState(state: EditorState): MarkdownSqlBlock[] {
  if (props.fileKind !== 'markdown') return [];
  const docLen = state.doc.length;
  if (docLen === 0 || docLen > MAX_MARKDOWN_SCAN_CHARS) return [];
  return extractMarkdownSqlBlocksLocal(getDocString(state.doc));
}

const markdownBlocksField = StateField.define<MarkdownSqlBlock[]>({
  create(state) {
    return parseMarkdownBlocksForState(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || forced) {
      return parseMarkdownBlocksForState(tr.state);
    }
    return prev;
  },
});

const langCompartment = new Compartment();
const themeCompartment = new Compartment();
const readOnlyCompartment = new Compartment();
const lensCompartment = new Compartment();
const keymapCompartment = new Compartment();
const fontCompartment = new Compartment();
const wrapCompartment = new Compartment();
const vimCompartment = new Compartment();

class MarkdownSqlLensWidget extends WidgetType {
  constructor(
    private readonly block: MarkdownSqlBlock,
    private readonly runLabel: string,
    private readonly explainLabel: string,
    private readonly copyLabel: string,
  ) {
    super();
  }

  eq(other: MarkdownSqlLensWidget): boolean {
    return (
      other.block.index === this.block.index &&
      other.block.startLine === this.block.startLine &&
      other.block.endLine === this.block.endLine &&
      other.block.sql === this.block.sql &&
      other.runLabel === this.runLabel
    );
  }

  toDOM(): HTMLElement {
    const bar = document.createElement('div');
    bar.className = 'cm-md-sql-lens';

    const runBtn = document.createElement('button');
    runBtn.type = 'button';
    runBtn.className = 'cm-md-sql-lens-btn';
    runBtn.textContent = `▶ ${this.runLabel}`;
    runBtn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      emit('run-md-block', this.block);
    });

    const expBtn = document.createElement('button');
    expBtn.type = 'button';
    expBtn.className = 'cm-md-sql-lens-btn secondary';
    expBtn.textContent = this.explainLabel;
    expBtn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      emit('explain-md-block', this.block);
    });

    const openBtn = document.createElement('button');
    openBtn.type = 'button';
    openBtn.className = 'cm-md-sql-lens-btn secondary';
    openBtn.textContent = `⧉ ${this.copyLabel}`;
    openBtn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      emit('open-md-block-console', this.block);
    });

    const meta = document.createElement('span');
    const titlePart = this.block.title ? ` · ${this.block.title}` : '';
    meta.textContent = `${this.block.language.toUpperCase()} #${this.block.index + 1} (L${this.block.contentStartLine}-${this.block.contentEndLine})${titlePart}`;

    bar.append(runBtn, expBtn, openBtn, meta);
    return bar;
  }

  ignoreEvent(): boolean {
    return true;
  }
}

function buildMarkdownLensExtension() {
  if (props.fileKind !== 'markdown') return [];

  const runText = props.runLabel || '执行';
  const explainText = props.explainLabel || 'EXPLAIN';
  const copyText = props.copyConsoleLabel || '控制台打开';

  const computeDecorations = (state: EditorState): DecorationSet => {
    const blocks = state.field(markdownBlocksField, false) ?? parseMarkdownBlocksForState(state);
    const builder = new RangeSetBuilder<Decoration>();
    for (const blk of blocks) {
      if (blk.startLine >= 1 && blk.startLine <= state.doc.lines) {
        const line = state.doc.line(blk.startLine);
        builder.add(
          line.from,
          line.from,
          Decoration.widget({
            widget: new MarkdownSqlLensWidget(blk, runText, explainText, copyText),
            block: true,
            side: -1,
          }),
        );
      }
    }
    return builder.finish();
  };

  return StateField.define<DecorationSet>({
    create(state) {
      return computeDecorations(state);
    },
    update(decos, tr) {
      const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
      if (tr.docChanged || forced) {
        return computeDecorations(tr.state);
      }
      return decos;
    },
    provide: (f) => EditorView.decorations.from(f),
  });
}

function lookupColumnMeta(
  tableName: string,
  schemaName: string | null,
  columnName: string | null,
): ColumnMeta | null {
  if (!columnName) return null;
  const idx = metadataIndex.value.colMetaByTableLower;
  if (idx.size === 0) return null;
  const lowCol = columnName.toLowerCase();
  if (schemaName) {
    const qualHit = idx.get(`${schemaName}.${tableName}`.toLowerCase())?.get(lowCol);
    if (qualHit) return qualHit;
  }
  return idx.get(tableName.toLowerCase())?.get(lowCol) ?? null;
}

function buildInsertCursorSummary(pair: ActiveInsertPair | null): InsertCursorSummary | null {
  if (!pair) return null;
  const meta = lookupColumnMeta(pair.statement.tableName, pair.statement.schemaName, pair.columnName);
  const firstVal = pair.activeValue ?? pair.matchingValues[0] ?? null;
  return {
    tableName: pair.statement.tableName,
    schemaName: pair.statement.schemaName,
    columnName: pair.columnName,
    columnIndex: pair.columnIndex + 1,
    columnCount: pair.columnCount,
    activeSide: pair.activeSide,
    isOverflow: pair.isOverflow,
    fromSchema: pair.fromSchema,
    columnFrom: pair.columnSpan ? pair.columnSpan.from : null,
    columnTo: pair.columnSpan ? pair.columnSpan.to : null,
    valueFrom: firstVal ? firstVal.from : null,
    valueTo: firstVal ? firstVal.to : null,
    dataType: meta?.dataType ?? null,
    comment: meta?.comment ?? null,
    isPrimaryKey: meta?.isPrimaryKey ?? false,
  };
}

let parsedInsertWindowFrom = 0;
let parsedInsertWindowTo = 0;

const INSERT_KEYWORD_FAST_RE = /\binsert\b/i;
const UPDATE_KEYWORD_FAST_RE = /\bupdate\b/i;

function isSqlOrMarkdownKind(kind: string): boolean {
  return kind === 'sql' || kind === 'markdown' || !kind;
}

function parseInsertForState(state: EditorState): InsertStatementInfo[] {
  const docLen = state.doc.length;
  if (docLen === 0 || !isSqlOrMarkdownKind(props.fileKind)) {
    parsedInsertWindowFrom = 0;
    parsedInsertWindowTo = 0;
    return [];
  }

  if (docLen <= MAX_FULL_PARSE_CHARS) {
    parsedInsertWindowFrom = 0;
    parsedInsertWindowTo = docLen;
    const text = getDocString(state.doc);
    if (!INSERT_KEYWORD_FAST_RE.test(text)) return [];
    return parseInsertStatements(text, {
      engineKey: props.engineKey,
      schemaMap: props.schemaMap,
      fileKind: props.fileKind,
    });
  }

  // Huge SQL dumps (> 400 KB): parse an 80 KB window around the cursor so typing stays 60fps.
  const head = state.selection.main.head;
  let winFrom = Math.max(0, head - 40_000);
  const winTo = Math.min(docLen, head + 40_000);
  if (winFrom > 0) {
    const probe = state.sliceDoc(winFrom, Math.min(docLen, winFrom + 4_000));
    const semiIdx = probe.indexOf(';');
    const nlIdx = probe.indexOf('\n');
    if (semiIdx >= 0) {
      winFrom += semiIdx + 1;
    } else if (nlIdx >= 0) {
      winFrom += nlIdx + 1;
    }
  }
  parsedInsertWindowFrom = winFrom;
  parsedInsertWindowTo = winTo;
  const slice = state.sliceDoc(winFrom, winTo);
  if (!INSERT_KEYWORD_FAST_RE.test(slice)) return [];
  return parseInsertStatements(slice, {
    engineKey: props.engineKey,
    schemaMap: props.schemaMap,
    fileKind: props.fileKind === 'markdown' ? 'sql' : props.fileKind,
    baseOffset: winFrom,
  });
}

const insertStatementsField = StateField.define<InsertStatementInfo[]>({
  create(state) {
    return parseInsertForState(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || forced) {
      return parseInsertForState(tr.state);
    }
    if (tr.selection && tr.state.doc.length > MAX_FULL_PARSE_CHARS) {
      const head = tr.state.selection.main.head;
      if (head < parsedInsertWindowFrom + 4_000 || head > parsedInsertWindowTo - 4_000) {
        return parseInsertForState(tr.state);
      }
    }
    return prev;
  },
});

interface SqlStatementsState {
  statements: SqlStatementRange[];
  byStartLine: Map<number, SqlStatementRange>;
  activeStmt: SqlStatementRange | null;
}

function findActiveStatementBinary(
  statements: SqlStatementRange[],
  state: EditorState,
  offset: number,
): SqlStatementRange | null {
  const len = statements.length;
  if (len === 0) return null;

  let lo = 0;
  let hi = len - 1;
  let idx = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (statements[mid].from <= offset) {
      idx = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }

  // 1. Direct containment (inclusive of end offset)
  if (idx >= 0 && offset <= statements[idx].to) {
    return statements[idx];
  }

  // 2. Same line as statement start/end via O(log N) rope lookup (no doc.toString())
  const clamped = Math.max(0, Math.min(offset, state.doc.length));
  const line = state.doc.lineAt(clamped);
  if (idx >= 0 && statements[idx].to >= line.from && statements[idx].from <= line.to) {
    return statements[idx];
  }
  if (idx + 1 < len && statements[idx + 1].from <= line.to && statements[idx + 1].to >= line.from) {
    return statements[idx + 1];
  }

  // 3. Nearest preceding statement if cursor sits right after `;` in whitespace
  return idx >= 0 ? statements[idx] : statements[0];
}

function parseStatementsState(state: EditorState): SqlStatementsState {
  if (state.doc.length === 0 || state.doc.length > MAX_FULL_PARSE_CHARS || !isSqlOrMarkdownKind(props.fileKind)) {
    return { statements: [], byStartLine: new Map(), activeStmt: null };
  }
  const statements = splitSqlStatementsWithRanges(getDocString(state.doc), {
    engineKey: props.engineKey,
    fileKind: props.fileKind,
  });
  const byStartLine = new Map<number, SqlStatementRange>();
  for (let i = 0; i < statements.length; i += 1) {
    const s = statements[i];
    if (!byStartLine.has(s.startLine)) {
      byStartLine.set(s.startLine, s);
    }
  }
  const activeStmt = findActiveStatementBinary(statements, state, state.selection.main.head);
  return { statements, byStartLine, activeStmt };
}

const sqlStatementsField = StateField.define<SqlStatementsState>({
  create(state) {
    return parseStatementsState(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || forced) {
      return parseStatementsState(tr.state);
    }
    if (tr.selection && prev.statements.length > 0) {
      const nextActive = findActiveStatementBinary(
        prev.statements,
        tr.state,
        tr.state.selection.main.head,
      );
      if (nextActive !== prev.activeStmt) {
        return {
          statements: prev.statements,
          byStartLine: prev.byStartLine,
          activeStmt: nextActive,
        };
      }
    }
    return prev;
  },
});

function parseUpdateForState(state: EditorState): UpdateStatementInfo[] {
  if (state.doc.length === 0 || state.doc.length > MAX_FULL_PARSE_CHARS || !isSqlOrMarkdownKind(props.fileKind)) {
    return [];
  }
  const text = getDocString(state.doc);
  if (!UPDATE_KEYWORD_FAST_RE.test(text)) return [];
  return parseUpdateStatements(text, {
    engineKey: props.engineKey,
    fileKind: props.fileKind,
  });
}

const updateStatementsField = StateField.define<UpdateStatementInfo[]>({
  create(state) {
    return parseUpdateForState(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || forced) {
      return parseUpdateForState(tr.state);
    }
    return prev;
  },
});

function buildActiveStatementFrameDecorations(state: EditorState): DecorationSet {
  if (props.fileKind === 'markdown') return Decoration.none;
  const sqlStmtsState = state.field(sqlStatementsField, false);
  const activeStmt = sqlStmtsState?.activeStmt ?? null;
  if (!activeStmt || state.doc.lines === 0) return Decoration.none;

  const isMulti = (sqlStmtsState?.statements.length ?? 0) >= 2;
  const sLine = Math.max(1, Math.min(activeStmt.startLine, state.doc.lines));
  const eLine = Math.max(sLine, Math.min(activeStmt.endLine, state.doc.lines));
  // Show subtle frame whenever there are multiple statements or a multi-line active statement
  if (!isMulti && eLine === sLine && state.doc.lines <= 1) {
    // Still render soft left accent bar so Ctrl+Enter boundary is clear
  }

  const builder = new RangeSetBuilder<Decoration>();
  for (let ln = sLine; ln <= eLine; ln += 1) {
    const lineInfo = state.doc.line(ln);
    let cls = isMulti ? 'cm-active-stmt-line is-multi-stmt' : 'cm-active-stmt-line';
    if (ln === sLine) cls += ' cm-active-stmt-first';
    if (ln === eLine) cls += ' cm-active-stmt-last';
    builder.add(lineInfo.from, lineInfo.from, Decoration.line({ class: cls }));
  }
  return builder.finish();
}

const activeStatementFrameField = StateField.define<DecorationSet>({
  create(state) {
    return buildActiveStatementFrameDecorations(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || tr.selection || forced) {
      return buildActiveStatementFrameDecorations(tr.state);
    }
    return prev;
  },
  provide: (f) => EditorView.decorations.from(f),
});

function buildRunScopeHighlightDecorations(
  state: EditorState,
  range: { from: number; to: number } | null,
): DecorationSet {
  if (!range || state.doc.length === 0) return Decoration.none;
  const docLen = state.doc.length;
  const from = Math.max(0, Math.min(range.from, docLen));
  const to = Math.max(from, Math.min(range.to, docLen));
  if (to <= from) return Decoration.none;

  const entries: Array<{ from: number; to: number; side: number; deco: Decoration }> = [];
  const startLine = state.doc.lineAt(from).number;
  const endLine = state.doc.lineAt(Math.max(from, to - 1)).number;

  for (let ln = startLine; ln <= endLine; ln += 1) {
    const lineInfo = state.doc.line(ln);
    let cls = 'cm-run-scope-line';
    if (ln === startLine) cls += ' is-first';
    if (ln === endLine) cls += ' is-last';
    entries.push({
      from: lineInfo.from,
      to: lineInfo.from,
      side: -500,
      deco: Decoration.line({ class: cls }),
    });
  }

  entries.push({
    from,
    to,
    side: 2,
    deco: Decoration.mark({ class: 'cm-run-scope-highlight' }),
  });

  entries.sort((a, b) => a.from - b.from || a.side - b.side || a.to - b.to);
  const builder = new RangeSetBuilder<Decoration>();
  for (const e of entries) {
    builder.add(e.from, e.to, e.deco);
  }
  return builder.finish();
}

const runScopeHighlightField = StateField.define<DecorationSet>({
  create() {
    return Decoration.none;
  },
  update(prev, tr) {
    for (const ef of tr.effects) {
      if (ef.is(setRunScopeHighlightEffect)) {
        return buildRunScopeHighlightDecorations(tr.state, ef.value);
      }
    }
    if (tr.docChanged) {
      return Decoration.none;
    }
    return prev;
  },
  provide: (f) => EditorView.decorations.from(f),
});

function openGutterRunMenuForStmt(stmt: SqlStatementRange, clientX: number, clientY: number) {
  const shell = shellEl.value;
  let x = 24;
  let y = 24;
  if (shell) {
    const rect = shell.getBoundingClientRect();
    x = Math.max(12, Math.min(clientX - rect.left + 8, Math.max(12, rect.width - 250)));
    y = Math.max(12, Math.min(clientY - rect.top + 4, Math.max(12, rect.height - 180)));
  }
  closeAllPopups();
  gutterRunMenu.value = {
    open: true,
    x,
    y,
    stmt,
    activeIdx: 0,
  };
  void nextTick(() => {
    gutterRunMenuRef.value?.focus();
  });
}

class RunStatementGutterMarker extends GutterMarker {
  constructor(
    private readonly stmt: SqlStatementRange,
    private readonly active: boolean,
  ) {
    super();
  }

  eq(other: GutterMarker): boolean {
    return (
      other instanceof RunStatementGutterMarker &&
      other.stmt.from === this.stmt.from &&
      other.stmt.to === this.stmt.to &&
      other.active === this.active
    );
  }

  toDOM(editorView: EditorView): HTMLElement {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `cm-run-gutter-btn${this.active ? ' is-active' : ''}`;
    btn.textContent = '▶';
    btn.title = `执行选项菜单 (L${this.stmt.startLine}${this.stmt.endLine > this.stmt.startLine ? `-${this.stmt.endLine}` : ''} · 点击或右键展开)`;
    btn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      const clamped = Math.max(0, Math.min(this.stmt.from, editorView.state.doc.length));
      editorView.dispatch({ selection: { anchor: clamped } });
      if (ev.shiftKey && ev.button === 0) {
        emit('run-statement', {
          sql: this.stmt.sql,
          from: this.stmt.from,
          to: this.stmt.to,
        });
        return;
      }
      openGutterRunMenuForStmt(this.stmt, ev.clientX, ev.clientY);
    });
    btn.addEventListener('contextmenu', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      const clamped = Math.max(0, Math.min(this.stmt.from, editorView.state.doc.length));
      editorView.dispatch({ selection: { anchor: clamped } });
      openGutterRunMenuForStmt(this.stmt, ev.clientX, ev.clientY);
    });
    return btn;
  }
}

class RunGutterSpacerMarker extends GutterMarker {
  toDOM() {
    const spacer = document.createElement('span');
    spacer.className = 'cm-run-gutter-spacer';
    spacer.textContent = '▶';
    return spacer;
  }
}

const runGutterSpacer = new RunGutterSpacerMarker();

const sqlDiagnosticsField = StateField.define<SqlDiagnosticItem[]>({
  create() {
    return [];
  },
  update(prev, tr) {
    for (const ef of tr.effects) {
      if (ef.is(setDiagnosticsEffect)) {
        return ef.value;
      }
    }
    if (tr.docChanged && prev.length > 0) {
      // Keep mapped ranges transiently until debounced re-analysis finishes
      const docLen = tr.state.doc.length;
      const mapped: SqlDiagnosticItem[] = [];
      for (const item of prev) {
        const nextFrom = Math.max(0, Math.min(tr.changes.mapPos(item.from, 1), docLen));
        const nextTo = Math.max(nextFrom, Math.min(tr.changes.mapPos(item.to, -1), docLen));
        if (nextTo > nextFrom) {
          mapped.push({ ...item, from: nextFrom, to: nextTo });
        }
      }
      return mapped;
    }
    return prev;
  },
});

const bookmarksField = StateField.define<number[]>({
  create() {
    return [];
  },
  update(prev, tr) {
    let lines = prev;
    if (tr.docChanged && lines.length > 0) {
      const remapped = new Set<number>();
      for (const ln of lines) {
        if (ln >= 1 && ln <= tr.startState.doc.lines) {
          const oldStart = tr.startState.doc.line(ln).from;
          const mappedPos = Math.max(0, Math.min(tr.changes.mapPos(oldStart, 1), tr.state.doc.length));
          remapped.add(tr.state.doc.lineAt(mappedPos).number);
        }
      }
      lines = Array.from(remapped).sort((a, b) => a - b);
    }
    for (const ef of tr.effects) {
      if (ef.is(clearBookmarksEffect)) {
        lines = [];
      } else if (ef.is(toggleBookmarkLineEffect)) {
        const target = ef.value;
        const set = new Set(lines);
        if (set.has(target)) set.delete(target);
        else set.add(target);
        lines = Array.from(set).sort((a, b) => a - b);
      }
    }
    return lines;
  },
});

class BookmarkGutterMarker extends GutterMarker {
  constructor(private readonly lineNumber: number) {
    super();
  }

  eq(other: GutterMarker): boolean {
    return other instanceof BookmarkGutterMarker && other.lineNumber === this.lineNumber;
  }

  toDOM(editorView: EditorView): HTMLElement {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'cm-bookmark-marker';
    btn.textContent = '★';
    btn.title = `第 ${this.lineNumber} 行书签（点击取消 · F11 切换 · Shift+F11 跳转下一个）`;
    btn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      toggleBookmarkAtLine(editorView, this.lineNumber);
    });
    return btn;
  }
}

class BookmarkSpacerMarker extends GutterMarker {
  toDOM() {
    const s = document.createElement('span');
    s.className = 'cm-bookmark-spacer';
    s.textContent = '★';
    return s;
  }
}

const bookmarkSpacer = new BookmarkSpacerMarker();

function toggleBookmarkAtLine(editorView: EditorView, lineNumber: number) {
  const clamped = Math.max(1, Math.min(lineNumber, editorView.state.doc.lines));
  editorView.dispatch({
    effects: toggleBookmarkLineEffect.of(clamped),
  });
  const updated = editorView.state.field(bookmarksField, false) ?? [];
  bookmarkedLinesRef.value = updated;
  emit('bookmarks-change', updated);
}

const bookmarkGutter = gutter({
  class: 'cm-bookmark-gutter',
  lineMarker(editorView, line) {
    const lines = editorView.state.field(bookmarksField, false);
    if (!lines || lines.length === 0) return null;
    const ln = editorView.state.doc.lineAt(line.from).number;
    return lines.includes(ln) ? new BookmarkGutterMarker(ln) : null;
  },
  lineMarkerChange(update) {
    return (
      update.docChanged ||
      update.transactions.some((tr) =>
        tr.effects.some((e) => e.is(toggleBookmarkLineEffect) || e.is(clearBookmarksEffect)),
      )
    );
  },
  domEventHandlers: {
    mousedown(editorView, line, ev) {
      const mouseEv = ev as MouseEvent;
      if (mouseEv.button !== 0) return false;
      const ln = editorView.state.doc.lineAt(line.from).number;
      toggleBookmarkAtLine(editorView, ln);
      return true;
    },
  },
  initialSpacer() {
    return bookmarkSpacer;
  },
});

const runStatementGutter = gutter({
  class: 'cm-run-gutter',
  lineMarker(editorView, line) {
    if (props.fileKind === 'markdown') return null;
    const stmtsState = editorView.state.field(sqlStatementsField, false);
    if (!stmtsState || stmtsState.statements.length === 0) return null;
    const lineNum = editorView.state.doc.lineAt(line.from).number;
    const stmt = stmtsState.byStartLine.get(lineNum);
    if (!stmt) return null;
    return new RunStatementGutterMarker(stmt, stmtsState.activeStmt?.index === stmt.index);
  },
  lineMarkerChange(update) {
    if (
      update.docChanged ||
      update.transactions.some((tr) => tr.effects.some((e) => e.is(recomputeInsertHintsEffect)))
    ) {
      return true;
    }
    if (update.selectionSet) {
      const prevIdx = update.startState.field(sqlStatementsField, false)?.activeStmt?.index ?? -1;
      const nextIdx = update.state.field(sqlStatementsField, false)?.activeStmt?.index ?? -1;
      return prevIdx !== nextIdx;
    }
    return false;
  },
  domEventHandlers: {
    contextmenu(editorView, line, ev) {
      if (props.fileKind === 'markdown') return false;
      const stmtsState = editorView.state.field(sqlStatementsField, false);
      if (!stmtsState || stmtsState.statements.length === 0) return false;
      const lineNum = editorView.state.doc.lineAt(line.from).number;
      const stmt =
        stmtsState.byStartLine.get(lineNum) ??
        stmtsState.statements.find((s) => lineNum >= s.startLine && lineNum <= s.endLine) ??
        null;
      if (!stmt) return false;
      const mouseEv = ev as MouseEvent;
      mouseEv.preventDefault();
      mouseEv.stopPropagation();
      openGutterRunMenuForStmt(stmt, mouseEv.clientX, mouseEv.clientY);
      return true;
    },
  },
  initialSpacer() {
    return runGutterSpacer;
  },
});

function resolveTableInSchema(name: string | null | undefined): string | null {
  if (!name) return null;
  const idx = metadataIndex.value;
  if (idx.columnsByTable.has(name)) return name;
  return idx.tableKeyByLower.get(name.toLowerCase()) ?? null;
}

function extractHoverIdentWindowed(state: EditorState, pos: number) {
  const docLen = state.doc.length;
  const rawStart = Math.max(0, pos - 4096);
  const winStart = rawStart > 0 ? state.doc.lineAt(rawStart).from : 0;
  const winEnd = Math.min(docLen, pos + 1024);
  const docWindow = state.sliceDoc(winStart, winEnd);
  const relPos = pos - winStart;
  const ident = extractHoverIdentifierAtPos(docWindow, relPos, props.engineKey);
  if (!ident) return null;
  return {
    ident: {
      ...ident,
      from: ident.from + winStart,
      to: ident.to + winStart,
    },
    docWindow,
    relPos,
  };
}

function buildSqlHoverTooltipExtension() {
  return hoverTooltip(
    (editorView, pos): Tooltip | null => {
      const state = editorView.state;
      const docLen = state.doc.length;

      // 1. Active execution error diagnostic hover takes top priority
      const errDiag = props.errorDiagnostic;
      if (errDiag && errDiag.from >= 0 && errDiag.from <= docLen) {
        const errLine = state.doc.lineAt(Math.min(errDiag.from, docLen));
        const hoverLine = state.doc.lineAt(Math.min(pos, docLen));
        if ((pos >= errDiag.from && pos <= errDiag.to) || hoverLine.number === errLine.number) {
          return {
            pos: errDiag.from,
            end: Math.min(docLen, Math.max(errDiag.to, errDiag.from + 1)),
            above: true,
            create() {
              const dom = document.createElement('div');
              dom.className = 'cm-sql-hover-card is-error';
              const header = document.createElement('div');
              header.className = 'cm-sql-hover-title';
              header.textContent = 'SQL 执行错误';
              const body = document.createElement('div');
              body.className = 'cm-sql-hover-msg';
              body.textContent = errDiag.message;
              dom.append(header, body);
              return { dom };
            },
          };
        }
      }

      // 1b. Static SQL syntax/semantic diagnostics hover card
      const staticDiags = state.field(sqlDiagnosticsField, false) ?? [];
      const hitDiag = staticDiags.find((d) => pos >= d.from && pos <= d.to);
      if (hitDiag) {
        return {
          pos: hitDiag.from,
          end: Math.min(docLen, Math.max(hitDiag.to, hitDiag.from + 1)),
          above: true,
          create() {
            const dom = document.createElement('div');
            dom.className = `cm-sql-hover-card is-diag-${hitDiag.severity}`;
            const head = document.createElement('div');
            head.className = 'cm-sql-hover-head';
            const badge = document.createElement('span');
            badge.className = `cm-sql-hover-badge is-diag-${hitDiag.severity}`;
            badge.textContent =
              hitDiag.severity === 'error' ? '语法错误' : hitDiag.severity === 'warning' ? '语义告警' : '重构建议';
            const title = document.createElement('span');
            title.className = 'cm-sql-hover-name';
            title.textContent = hitDiag.message;
            head.append(badge, title);
            dom.appendChild(head);
            if (hitDiag.detail) {
              const detailEl = document.createElement('div');
              detailEl.className = 'cm-sql-hover-comment';
              detailEl.textContent = hitDiag.detail;
              dom.appendChild(detailEl);
            }
            const hint = document.createElement('div');
            hint.className = 'cm-sql-hover-hint';
            hint.textContent = hitDiag.quickFixTitle
              ? `按 Alt+Enter 快速操作：${hitDiag.quickFixTitle}`
              : '按 Alt+Enter 查看可用意图修复与重构菜单';
            dom.appendChild(hint);
            return { dom };
          },
        };
      }

      if (!isCursorInSqlContext(state, pos)) return null;
      const schema = props.schemaMap ?? {};
      if (metadataIndex.value.tableKeys.length === 0) return null;

      const hoverCtx = extractHoverIdentWindowed(state, pos);
      if (!hoverCtx) return null;
      const { ident, docWindow, relPos } = hoverCtx;
      const { tables, aliases } = extractReferencedTablesInStatement(docWindow, relPos);

      const renderColumnCard = (tableName: string, meta: ColumnMeta) => {
        return {
          pos: ident.from,
          end: ident.to,
          above: true,
          create() {
            const dom = document.createElement('div');
            dom.className = 'cm-sql-hover-card';

            const head = document.createElement('div');
            head.className = 'cm-sql-hover-head';
            const badge = document.createElement('span');
            badge.className = 'cm-sql-hover-badge';
            badge.textContent = meta.isPrimaryKey ? 'PK' : '列';
            const nameEl = document.createElement('span');
            nameEl.className = 'cm-sql-hover-name';
            nameEl.textContent = `${tableName}.${meta.name}`;
            head.append(badge, nameEl);
            dom.appendChild(head);

            const typeRow = document.createElement('div');
            typeRow.className = 'cm-sql-hover-type';
            const bits = [
              meta.dataType || 'UNKNOWN',
              meta.nullable ? 'NULL' : 'NOT NULL',
              meta.defaultValue !== null && meta.defaultValue !== undefined && meta.defaultValue !== ''
                ? `DEFAULT ${meta.defaultValue}`
                : '',
            ].filter(Boolean);
            typeRow.textContent = bits.join(' · ');
            dom.appendChild(typeRow);

            if (meta.comment) {
              const cmt = document.createElement('div');
              cmt.className = 'cm-sql-hover-comment';
              cmt.textContent = meta.comment;
              dom.appendChild(cmt);
            }
            return { dom };
          },
        };
      };

      const renderTableCard = (tableName: string, aliasLabel?: string) => {
        const cols = props.columnMetaMap?.[tableName] ?? [];
        const colNames = schema[tableName] ?? [];
        const tblComment = props.tableCommentMap?.[tableName]?.trim() ?? '';
        return {
          pos: ident.from,
          end: ident.to,
          above: true,
          create() {
            const dom = document.createElement('div');
            dom.className = 'cm-sql-hover-card';

            const head = document.createElement('div');
            head.className = 'cm-sql-hover-head';
            const badge = document.createElement('span');
            badge.className = 'cm-sql-hover-badge is-table';
            badge.textContent = '表';
            const nameEl = document.createElement('span');
            nameEl.className = 'cm-sql-hover-name';
            nameEl.textContent = aliasLabel ? `${tableName} (别名 ${aliasLabel})` : tableName;
            const countEl = document.createElement('span');
            countEl.className = 'cm-sql-hover-count';
            countEl.textContent = `${colNames.length} 列`;
            head.append(badge, nameEl, countEl);
            dom.appendChild(head);

            if (tblComment) {
              const cmt = document.createElement('div');
              cmt.className = 'cm-sql-hover-comment';
              cmt.textContent = tblComment;
              dom.appendChild(cmt);
            }

            const previewCols = cols.length > 0 ? cols.slice(0, 7) : null;
            if (previewCols && previewCols.length > 0) {
              const list = document.createElement('div');
              list.className = 'cm-sql-hover-col-list';
              for (const c of previewCols) {
                const row = document.createElement('div');
                row.className = 'cm-sql-hover-col-row';
                const cn = document.createElement('span');
                cn.className = 'cm-sql-hover-col-name';
                cn.textContent = c.isPrimaryKey ? `[PK] ${c.name}` : c.name;
                const ct = document.createElement('span');
                ct.className = 'cm-sql-hover-col-type';
                ct.textContent = c.dataType;
                row.append(cn, ct);
                if (c.comment) {
                  const cc = document.createElement('span');
                  cc.className = 'cm-sql-hover-col-cmt';
                  cc.textContent = c.comment.length > 18 ? `${c.comment.slice(0, 17)}…` : c.comment;
                  row.appendChild(cc);
                }
                list.appendChild(row);
              }
              if (cols.length > previewCols.length) {
                const more = document.createElement('div');
                more.className = 'cm-sql-hover-hint';
                more.textContent = `… 还有 ${cols.length - previewCols.length} 列 · Ctrl+点击定位表结构`;
                list.appendChild(more);
              } else {
                const hint = document.createElement('div');
                hint.className = 'cm-sql-hover-hint';
                hint.textContent = 'Ctrl+点击定位表结构';
                list.appendChild(hint);
              }
              dom.appendChild(list);
            } else {
              const hint = document.createElement('div');
              hint.className = 'cm-sql-hover-hint';
              hint.textContent = 'Ctrl+点击定位表结构';
              dom.appendChild(hint);
            }

            return { dom };
          },
        };
      };

      // Case A: qualified `alias.col` or `table.col`
      if (ident.qualifier) {
        const resolvedTbl = resolveTableInSchema(
          aliases[ident.qualifier.toLowerCase()] ?? ident.qualifier,
        );
        if (resolvedTbl) {
          const meta = lookupColumnMeta(resolvedTbl, null, ident.word);
          if (meta) return renderColumnCard(resolvedTbl, meta);
        }
      }

      // Case B: table name or table alias (e.g. `FROM users u`, or `u` in `u.id`)
      const directTable = resolveTableInSchema(ident.word);
      if (directTable && !ident.qualifier) {
        return renderTableCard(directTable);
      }
      const aliasTarget = resolveTableInSchema(aliases[ident.word.toLowerCase()]);
      if (aliasTarget && (ident.isQualifier || !ident.qualifier)) {
        return renderTableCard(aliasTarget, ident.word);
      }

      // Case C: bare column belonging to a table referenced in the current statement
      for (const tbl of tables) {
        const resolvedTbl = resolveTableInSchema(tbl);
        if (!resolvedTbl) continue;
        const meta = lookupColumnMeta(resolvedTbl, null, ident.word);
        if (meta) return renderColumnCard(resolvedTbl, meta);
      }

      return null;
    },
    { hoverTime: 320 },
  );
}

const ctrlClickGotoTableHandler = EditorView.domEventHandlers({
  mousedown(ev, editorView) {
    if (!(ev.ctrlKey || ev.metaKey) || ev.altKey || ev.shiftKey || ev.button !== 0) {
      return false;
    }
    const pos = editorView.posAtCoords({ x: ev.clientX, y: ev.clientY });
    if (pos === null || !isCursorInSqlContext(editorView.state, pos)) return false;

    const hoverCtx = extractHoverIdentWindowed(editorView.state, pos);
    if (!hoverCtx) return false;
    const { ident, docWindow, relPos } = hoverCtx;
    const { tables, aliases } = extractReferencedTablesInStatement(docWindow, relPos);

    // 1. Qualified column `alias.col` or `table.col`
    if (ident.qualifier) {
      const targetTbl = resolveTableInSchema(
        aliases[ident.qualifier.toLowerCase()] ?? ident.qualifier,
      );
      if (targetTbl) {
        ev.preventDefault();
        emit('goto-definition', {
          kind: 'column',
          tableName: targetTbl,
          columnName: ident.word,
          aliasName: aliases[ident.qualifier.toLowerCase()] ? ident.qualifier : null,
        });
        emit('goto-table', targetTbl);
        return true;
      }
    }

    // 2. Direct table name or table alias
    const directTable = resolveTableInSchema(ident.word);
    if (directTable && !ident.qualifier) {
      ev.preventDefault();
      emit('goto-definition', {
        kind: 'table',
        tableName: directTable,
        columnName: null,
        aliasName: null,
      });
      emit('goto-table', directTable);
      return true;
    }

    const aliasTarget = resolveTableInSchema(aliases[ident.word.toLowerCase()]);
    if (aliasTarget) {
      ev.preventDefault();
      emit('goto-definition', {
        kind: 'table',
        tableName: aliasTarget,
        columnName: null,
        aliasName: ident.word,
      });
      emit('goto-table', aliasTarget);
      return true;
    }

    // 3. Bare column belonging to one of the referenced tables
    for (const tbl of tables) {
      const resolvedTbl = resolveTableInSchema(tbl);
      if (!resolvedTbl) continue;
      const cols = metadataIndex.value.columnsByTable.get(resolvedTbl) ?? [];
      const matchedCol = cols.find((c) => c.toLowerCase() === ident.word.toLowerCase());
      if (matchedCol) {
        ev.preventDefault();
        emit('goto-definition', {
          kind: 'column',
          tableName: resolvedTbl,
          columnName: matchedCol,
          aliasName: null,
        });
        emit('goto-table', resolvedTbl);
        return true;
      }
    }

    return false;
  },
});

class InsertColHintWidget extends WidgetType {
  constructor(
    private readonly label: string,
    private readonly active: boolean,
    private readonly isOverflow: boolean,
    private readonly fromSchema: boolean,
    private readonly tooltipText: string,
    private readonly valueFrom: number,
    private readonly jumpFrom: number | null,
    private readonly jumpTo: number | null,
  ) {
    super();
  }

  eq(other: InsertColHintWidget): boolean {
    return (
      other.label === this.label &&
      other.active === this.active &&
      other.isOverflow === this.isOverflow &&
      other.fromSchema === this.fromSchema &&
      other.tooltipText === this.tooltipText &&
      other.valueFrom === this.valueFrom &&
      other.jumpFrom === this.jumpFrom &&
      other.jumpTo === this.jumpTo
    );
  }

  toDOM(editorView: EditorView): HTMLElement {
    const pill = document.createElement('span');
    let cls = 'cm-insert-col-hint';
    if (this.active) cls += ' is-active';
    if (this.isOverflow) cls += ' is-overflow';
    if (this.fromSchema) cls += ' is-schema';
    pill.className = cls;
    pill.textContent = this.label;
    pill.title = this.tooltipText;
    pill.setAttribute('aria-hidden', 'true');

    pill.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      const docLen = editorView.state.doc.length;
      if ((ev.ctrlKey || ev.metaKey) && this.jumpFrom !== null && this.jumpTo !== null) {
        const from = Math.max(0, Math.min(this.jumpFrom, docLen));
        const to = Math.max(from, Math.min(this.jumpTo, docLen));
        editorView.dispatch({
          selection: { anchor: from, head: to },
          effects: EditorView.scrollIntoView(from, { y: 'center' }),
        });
        editorView.focus();
        return;
      }
      const pos = Math.max(0, Math.min(this.valueFrom, docLen));
      editorView.dispatch({
        selection: { anchor: pos },
      });
      editorView.focus();
    });

    return pill;
  }

  ignoreEvent(): boolean {
    return true;
  }
}

function buildInsertDecorations(editorView: EditorView): DecorationSet {
  const state = editorView.state;
  const stmts = state.field(insertStatementsField, false) ?? [];
  const updateStmts = state.field(updateStatementsField, false) ?? [];

  const sel = state.selection.main;
  const activePair = stmts.length > 0 ? findActiveInsertPair(stmts, sel.from, sel.to) : null;
  const activeUpdatePair =
    !activePair && updateStmts.length > 0 ? findActiveUpdatePair(updateStmts, sel.from, sel.to) : null;
  const showInlineHints = inlayHintsEnabled.value;

  const entries: Array<{ from: number; to: number; side: number; deco: Decoration }> = [];
  const docLen = state.doc.length;
  const visible = editorView.visibleRanges;

  // 0b. Execution error diagnostic underline + error line tint
  const errDiag = props.errorDiagnostic;
  if (errDiag && errDiag.from >= 0 && errDiag.from < docLen) {
    const errLine = state.doc.lineAt(Math.min(errDiag.from, docLen));
    entries.push({
      from: errLine.from,
      to: errLine.from,
      side: -999,
      deco: Decoration.line({ class: 'cm-sql-error-line' }),
    });
    const mFrom = Math.max(0, Math.min(errDiag.from, docLen));
    const mTo = Math.max(mFrom, Math.min(errDiag.to, docLen));
    if (mTo > mFrom) {
      entries.push({
        from: mFrom,
        to: mTo,
        side: 0,
        deco: Decoration.mark({ class: 'cm-sql-error-mark' }),
      });
    }
  }

  // 0c. Inline real-time diagnostics squiggles (errors / warnings / info hints)
  const staticDiags = state.field(sqlDiagnosticsField, false) ?? [];
  for (const d of staticDiags) {
    const mFrom = Math.max(0, Math.min(d.from, docLen));
    const mTo = Math.max(mFrom, Math.min(d.to, docLen));
    if (mTo <= mFrom) continue;
    let inVis = false;
    for (const vr of visible) {
      if (mTo >= vr.from && mFrom <= vr.to) {
        inVis = true;
        break;
      }
    }
    if (!inVis) continue;
    const cls =
      d.severity === 'error'
        ? 'cm-sql-diag-error'
        : d.severity === 'warning'
          ? 'cm-sql-diag-warning'
          : 'cm-sql-diag-info';
    entries.push({
      from: mFrom,
      to: mTo,
      side: 1,
      deco: Decoration.mark({ class: cls }),
    });
  }

  // 1. Inline column-name capsules before each VALUES literal inside visible viewport ranges
  if (showInlineHints && stmts.length > 0) {
    let renderedInlayCount = 0;
    outerInsert: for (const stmt of stmts) {
      let stmtVisible = false;
      for (const vr of visible) {
        if (stmt.to >= vr.from && stmt.from <= vr.to) {
          stmtVisible = true;
          break;
        }
      }
      if (!stmtVisible) continue;

      const qualifiedTable = stmt.schemaName
        ? `${stmt.schemaName}.${stmt.tableName}`
        : stmt.tableName;

      for (const row of stmt.rows) {
        let rowVisible = false;
        for (const vr of visible) {
          if (row.to >= vr.from && row.from <= vr.to) {
            rowVisible = true;
            break;
          }
        }
        if (!rowVisible) continue;

        for (const val of row.values) {
          if (renderedInlayCount >= MAX_INLAY_WIDGETS_PER_RENDER) {
            break outerInsert;
          }
          if (val.from < 0 || val.from > docLen) continue;
          const isActiveVal =
            activePair !== null &&
            activePair.statement === stmt &&
            activePair.columnIndex === val.index &&
            (activePair.activeSide === 'column' || activePair.activeValue === val);

          // For empty slots (mid-typing), only show hint when cursor is actively inside that slot
          if (val.empty) {
            if (!isActiveVal || val.isOverflow || !val.columnName) continue;
          }

          if (!val.columnName && !val.isOverflow) continue;

          let inVisibleRange = false;
          for (const vr of visible) {
            if (val.from >= vr.from && val.from <= vr.to) {
              inVisibleRange = true;
              break;
            }
          }
          if (!inVisibleRange) continue;

          const label = formatInsertInlayLabel(val.columnName, val.index);
          const meta = lookupColumnMeta(stmt.tableName, stmt.schemaName, val.columnName);
          const metaParts: string[] = [];
          if (meta?.dataType) metaParts.push(meta.dataType);
          if (meta?.isPrimaryKey) metaParts.push('PK');
          if (meta?.comment) metaParts.push(meta.comment);
          const metaSuffix = metaParts.length > 0 ? ` (${metaParts.join(' · ')})` : '';
          const tip = val.isOverflow
            ? `第 ${val.index + 1} 项超出列数定义（共 ${stmt.columnCount} 列 · ${qualifiedTable}）`
            : `字段 ${val.index + 1}/${stmt.columnCount}: ${qualifiedTable}.${val.columnName}${metaSuffix}${
                val.columnSpan
                  ? ' — Ctrl+点击定位到列名'
                  : val.fromSchema
                    ? '（来自表结构缓存）'
                    : ''
              }`;

          renderedInlayCount += 1;
          entries.push({
            from: val.from,
            to: val.from,
            side: -1,
            deco: Decoration.widget({
              widget: new InsertColHintWidget(
                label,
                isActiveVal,
                val.isOverflow,
                val.fromSchema,
                tip,
                val.from,
                val.columnSpan ? val.columnSpan.from : null,
                val.columnSpan ? val.columnSpan.to : null,
              ),
              side: -1,
            }),
          });
        }
      }
    }
  }

  // 1b. UPDATE ... SET inline column type/comment hint pill (when column metadata is loaded)
  if (showInlineHints && updateStmts.length > 0 && props.columnMetaMap) {
    for (const uStmt of updateStmts) {
      let uVis = false;
      for (const vr of visible) {
        if (uStmt.to >= vr.from && uStmt.from <= vr.to) {
          uVis = true;
          break;
        }
      }
      if (!uVis) continue;
      for (const a of uStmt.assignments) {
        if (a.valFrom < 0 || a.valFrom > docLen || a.valFrom >= a.valTo) continue;
        let inVis = false;
        for (const vr of visible) {
          if (a.valFrom >= vr.from && a.valFrom <= vr.to) {
            inVis = true;
            break;
          }
        }
        if (!inVis) continue;
        const meta = lookupColumnMeta(a.tableName, a.schemaName, a.columnName);
        if (!meta) continue;
        const cmt = meta.comment?.trim() ?? '';
        const rawPill = cmt
          ? `${cmt.length > 12 ? `${cmt.slice(0, 11)}…` : cmt} · ${meta.dataType}`
          : meta.dataType;
        if (!rawPill) continue;
        const isActiveU = activeUpdatePair?.assignment === a;
        const tip = `UPDATE 字段 ${a.index + 1}/${a.totalAssignments}: ${a.tableName}.${a.columnName} (${meta.dataType}${meta.isPrimaryKey ? ' · PK' : ''})${cmt ? ` · ${cmt}` : ''} — Ctrl+点击定位到列名`;
        entries.push({
          from: a.valFrom,
          to: a.valFrom,
          side: -1,
          deco: Decoration.widget({
            widget: new InsertColHintWidget(
              rawPill,
              isActiveU,
              false,
              true,
              tip,
              a.valFrom,
              a.colFrom,
              a.colTo,
            ),
            side: -1,
          }),
        });
      }
    }
  }

  // 2. Paired column <-> value highlighting (INSERT & UPDATE)
  if (activePair) {
    if (activePair.activeSide === 'value') {
      const col = activePair.columnSpan;
      if (col && col.from >= 0 && col.to <= docLen && col.from < col.to) {
        entries.push({
          from: col.from,
          to: col.to,
          side: 0,
          deco: Decoration.mark({ class: 'cm-insert-pair-col' }),
        });
      }
      const av = activePair.activeValue;
      if (av && !av.empty && sel.empty && av.from >= 0 && av.to <= docLen && av.from < av.to) {
        entries.push({
          from: av.from,
          to: av.to,
          side: 0,
          deco: Decoration.mark({ class: 'cm-insert-pair-val-subtle' }),
        });
      }
    } else {
      for (const mv of activePair.matchingValues) {
        if (!mv.empty && mv.from >= 0 && mv.to <= docLen && mv.from < mv.to) {
          entries.push({
            from: mv.from,
            to: mv.to,
            side: 0,
            deco: Decoration.mark({ class: 'cm-insert-pair-val' }),
          });
        }
      }
    }
  } else if (activeUpdatePair) {
    const a = activeUpdatePair.assignment;
    if (activeUpdatePair.activeSide === 'value' && a.colFrom < a.colTo && a.colTo <= docLen) {
      entries.push({
        from: a.colFrom,
        to: a.colTo,
        side: 0,
        deco: Decoration.mark({ class: 'cm-insert-pair-col' }),
      });
    } else if (activeUpdatePair.activeSide === 'column' && a.valFrom < a.valTo && a.valTo <= docLen) {
      entries.push({
        from: a.valFrom,
        to: a.valTo,
        side: 0,
        deco: Decoration.mark({ class: 'cm-insert-pair-val' }),
      });
    }
  }

  if (entries.length === 0) return Decoration.none;

  entries.sort((a, b) => a.from - b.from || a.side - b.side || a.to - b.to);
  const builder = new RangeSetBuilder<Decoration>();
  for (const item of entries) {
    builder.add(item.from, item.to, item.deco);
  }
  return builder.finish();
}

const insertHintsDecorationsPlugin = ViewPlugin.fromClass(
  class implements PluginValue {
    decorations: DecorationSet;

    constructor(editorView: EditorView) {
      this.decorations = buildInsertDecorations(editorView);
    }

    update(update: ViewUpdate) {
      const forced = update.transactions.some((tr) =>
        tr.effects.some((e) => e.is(recomputeInsertHintsEffect) || e.is(setDiagnosticsEffect)),
      );
      if (update.docChanged || update.viewportChanged || update.selectionSet || forced) {
        this.decorations = buildInsertDecorations(update.view);
      }
    }
  },
  {
    decorations: (plugin) => plugin.decorations,
  },
);

function computeInsertSelectionTooltip(state: EditorState): Tooltip | null {
  const sel = state.selection.main;
  if (sel.empty) return null;
  if (completionStatus(state) === 'active') return null;

  const stmts = state.field(insertStatementsField, false) ?? [];
  const pair = stmts.length > 0 ? findActiveInsertPair(stmts, sel.from, sel.to) : null;
  if (!pair) {
    // Fallback: UPDATE ... SET col = val double-click tooltip
    const updateStmts = state.field(updateStatementsField, false) ?? [];
    const uPair = updateStmts.length > 0 ? findActiveUpdatePair(updateStmts, sel.from, sel.to) : null;
    if (!uPair) return null;
    const a = uPair.assignment;
    const meta = lookupColumnMeta(a.tableName, a.schemaName, a.columnName);
    const qualifiedTable = a.schemaName ? `${a.schemaName}.${a.tableName}` : a.tableName;
    return {
      pos: sel.from,
      end: sel.to,
      above: true,
      create() {
        const dom = document.createElement('div');
        dom.className = 'cm-insert-pair-tooltip';
        const idxBadge = document.createElement('span');
        idxBadge.className = 'cm-insert-tip-idx';
        idxBadge.textContent = `SET ${a.index + 1}/${a.totalAssignments}`;
        dom.appendChild(idxBadge);
        const colNameEl = document.createElement('span');
        colNameEl.className = 'cm-insert-tip-col';
        colNameEl.textContent = a.columnName;
        dom.appendChild(colNameEl);
        if (meta?.dataType) {
          const typeEl = document.createElement('span');
          typeEl.className = 'cm-insert-tip-meta';
          typeEl.textContent = meta.isPrimaryKey ? `${meta.dataType} · PK` : meta.dataType;
          dom.appendChild(typeEl);
        }
        if (meta?.comment) {
          const cmtEl = document.createElement('span');
          cmtEl.className = 'cm-insert-tip-comment';
          cmtEl.textContent = meta.comment.length > 28 ? `${meta.comment.slice(0, 27)}…` : meta.comment;
          cmtEl.title = meta.comment;
          dom.appendChild(cmtEl);
        }
        const tblEl = document.createElement('span');
        tblEl.className = 'cm-insert-tip-table';
        tblEl.textContent = qualifiedTable;
        dom.appendChild(tblEl);
        return { dom };
      },
    };
  }

  const meta = lookupColumnMeta(pair.statement.tableName, pair.statement.schemaName, pair.columnName);
  const jumpRange = getPairedJumpRange(pair);
  const qualifiedTable = pair.statement.schemaName
    ? `${pair.statement.schemaName}.${pair.statement.tableName}`
    : pair.statement.tableName;

  // Preview paired value text when user double-clicks a column name
  let pairedValuePreview = '';
  if (pair.activeSide === 'column' && pair.matchingValues.length > 0) {
    const first = pair.matchingValues[0];
    if (!first.empty && first.to > first.from) {
      const raw = state.sliceDoc(first.from, Math.min(first.to, first.from + 60)).replace(/\s+/g, ' ').trim();
      pairedValuePreview = raw.length > 36 ? `${raw.slice(0, 35)}…` : raw;
    } else {
      pairedValuePreview = '(空)';
    }
  }

  return {
    pos: sel.from,
    end: sel.to,
    above: true,
    create(editorView) {
      const dom = document.createElement('div');
      dom.className = `cm-insert-pair-tooltip${pair.isOverflow ? ' is-overflow' : ''}`;

      const idxBadge = document.createElement('span');
      idxBadge.className = 'cm-insert-tip-idx';
      idxBadge.textContent = pair.isOverflow
        ? `⚠ #${pair.columnIndex + 1}`
        : `${pair.columnIndex + 1}/${pair.columnCount}`;
      dom.appendChild(idxBadge);

      if (pair.activeSide === 'value') {
        const colNameEl = document.createElement('span');
        colNameEl.className = 'cm-insert-tip-col';
        colNameEl.textContent = pair.columnName ?? `超出列数 (共 ${pair.columnCount} 列)`;
        dom.appendChild(colNameEl);

        if (meta?.dataType) {
          const typeEl = document.createElement('span');
          typeEl.className = 'cm-insert-tip-meta';
          typeEl.textContent = meta.isPrimaryKey ? `${meta.dataType} · PK` : meta.dataType;
          dom.appendChild(typeEl);
        }

        if (meta?.comment) {
          const cmtEl = document.createElement('span');
          cmtEl.className = 'cm-insert-tip-comment';
          cmtEl.textContent = meta.comment.length > 28 ? `${meta.comment.slice(0, 27)}…` : meta.comment;
          cmtEl.title = meta.comment;
          dom.appendChild(cmtEl);
        }

        const tblEl = document.createElement('span');
        tblEl.className = 'cm-insert-tip-table';
        tblEl.textContent = qualifiedTable;
        dom.appendChild(tblEl);
      } else {
        const valLabelEl = document.createElement('span');
        valLabelEl.className = 'cm-insert-tip-meta';
        valLabelEl.textContent = '对应值';
        dom.appendChild(valLabelEl);

        const valEl = document.createElement('span');
        valEl.className = 'cm-insert-tip-col';
        valEl.textContent = pairedValuePreview || '(未匹配)';
        dom.appendChild(valEl);

        if (pair.matchingValues.length > 1) {
          const multiEl = document.createElement('span');
          multiEl.className = 'cm-insert-tip-table';
          multiEl.textContent = `共 ${pair.matchingValues.length} 行`;
          dom.appendChild(multiEl);
        }
      }

      if (jumpRange) {
        const jumpBtn = document.createElement('button');
        jumpBtn.type = 'button';
        jumpBtn.className = 'cm-insert-tip-jump';
        jumpBtn.textContent = pair.activeSide === 'value' ? '↑ 定位列' : '↓ 定位值';
        jumpBtn.addEventListener('mousedown', (ev) => {
          ev.preventDefault();
          ev.stopPropagation();
          const len = editorView.state.doc.length;
          const from = Math.max(0, Math.min(jumpRange.from, len));
          const to = Math.max(from, Math.min(jumpRange.to, len));
          editorView.dispatch({
            selection: { anchor: from, head: to },
            effects: EditorView.scrollIntoView(from, { y: 'center' }),
          });
          editorView.focus();
        });
        dom.appendChild(jumpBtn);
      }

      return { dom };
    },
  };
}

const insertTooltipField = StateField.define<Tooltip | null>({
  create(state) {
    return computeInsertSelectionTooltip(state);
  },
  update(prev, tr) {
    const forced = tr.effects.some((e) => e.is(recomputeInsertHintsEffect));
    if (tr.docChanged || tr.selection || forced) {
      return computeInsertSelectionTooltip(tr.state);
    }
    return prev;
  },
  provide: (f) => showTooltip.from(f),
});

function sqlDialectFor(engine: string) {
  const e = engine.toLowerCase();
  if (e.includes('sqlite')) return SQLite;
  if (e.includes('postgres') || e.includes('gauss') || e.includes('kingbase')) {
    return PostgreSQL;
  }
  if (e.includes('mysql') || e.includes('maria') || e.includes('tidb') || e.includes('oceanbase')) {
    return MySQL;
  }
  return StandardSQL;
}

function buildLanguageExtension() {
  const schema = props.schemaMap ?? {};
  const activeSqlSupport = sqlLang({
    dialect: sqlDialectFor(props.engineKey),
    schema,
    upperCaseKeywords: true,
  });

  if (props.fileKind === 'markdown') {
    const mdCodeLanguages = [
      LanguageDescription.of({
        name: 'SQL',
        alias: ['sql', 'ddl', 'dml', 'dm', 'dameng', 'oracle', 'plsql', 'tsql', 'mssql', 'sqlserver', 'clickhouse'],
        support: activeSqlSupport,
      }),
      LanguageDescription.of({
        name: 'MySQL',
        alias: ['mysql', 'mariadb', 'tidb', 'oceanbase'],
        support: sqlLang({ dialect: MySQL, schema, upperCaseKeywords: true }),
      }),
      LanguageDescription.of({
        name: 'PostgreSQL',
        alias: ['postgresql', 'postgres', 'pgsql', 'plpgsql', 'kingbase', 'opengauss'],
        support: sqlLang({ dialect: PostgreSQL, schema, upperCaseKeywords: true }),
      }),
      LanguageDescription.of({
        name: 'SQLite',
        alias: ['sqlite', 'sqlite3'],
        support: sqlLang({ dialect: SQLite, schema, upperCaseKeywords: true }),
      }),
    ];
    return markdownLang({ codeLanguages: mdCodeLanguages });
  }
  return activeSqlSupport;
}

const ideaLightHighlightStyle = HighlightStyle.define([
  { tag: [lezerTags.keyword, lezerTags.operatorKeyword], color: '#0033B3', fontWeight: '600' },
  { tag: [lezerTags.string, lezerTags.special(lezerTags.string)], color: '#067D17' },
  { tag: [lezerTags.number, lezerTags.integer, lezerTags.float], color: '#1750EB' },
  { tag: [lezerTags.comment, lezerTags.lineComment, lezerTags.blockComment], color: '#8C8C8C', fontStyle: 'italic' },
  { tag: [lezerTags.typeName, lezerTags.className], color: '#00627A' },
  { tag: [lezerTags.function(lezerTags.variableName), lezerTags.propertyName], color: '#871094' },
  { tag: [lezerTags.punctuation, lezerTags.operator], color: '#4A4D57' },
]);

function buildThemeExtension() {
  if (props.theme === 'dark') {
    return [
      oneDark,
      EditorView.theme(
        {
          '&': { backgroundColor: '#191A1C', color: '#D1D3D9' },
          '.cm-content': { caretColor: '#3871E1', lineHeight: '22px' },
          '.cm-cursor, .cm-dropCursor': { borderLeftColor: '#71A1FE' },
          '.cm-gutters': {
            backgroundColor: '#191A1C',
            color: '#4B5059',
            borderRight: 'none',
            paddingRight: '6px',
          },
          '.cm-activeLine': { backgroundColor: '#1F2024' },
          '.cm-activeLineGutter': { backgroundColor: '#1F2024', color: '#D1D3D9' },
          '&.cm-focused .cm-selectionBackground, ::selection': {
            backgroundColor: '#2A4371',
          },
        },
        { dark: true },
      ),
    ];
  }
  if (props.theme === 'eyecare') {
    return [
      syntaxHighlighting(ideaLightHighlightStyle, { fallback: true }),
      syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
      EditorView.theme(
        {
          '&': { backgroundColor: '#F7FBF8', color: '#17261C' },
          '.cm-content': { caretColor: '#26734D', lineHeight: '22px' },
          '.cm-cursor, .cm-dropCursor': { borderLeftColor: '#26734D' },
          '.cm-gutters': {
            backgroundColor: '#F7FBF8',
            color: '#637B6B',
            borderRight: 'none',
            paddingRight: '6px',
          },
          '.cm-activeLine': { backgroundColor: 'rgba(38, 115, 77, 0.055)' },
          '.cm-activeLineGutter': { backgroundColor: 'rgba(38, 115, 77, 0.09)', color: '#17261C' },
          '&.cm-focused .cm-selectionBackground, ::selection': {
            backgroundColor: '#C9E8D5',
          },
          '.cm-panels': { backgroundColor: '#EEF5F0', color: '#17261C' },
          '.cm-tooltip': {
            backgroundColor: '#FFFFFF',
            border: '1px solid #C5D7CB',
            color: '#17261C',
          },
        },
        { dark: false },
      ),
    ];
  }
  return [
    syntaxHighlighting(ideaLightHighlightStyle, { fallback: true }),
    syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
    EditorView.theme(
      {
        '&': { backgroundColor: '#FFFFFF', color: '#080808' },
        '.cm-content': { caretColor: '#3871E1', lineHeight: '22px' },
        '.cm-cursor, .cm-dropCursor': { borderLeftColor: '#3871E1' },
        '.cm-gutters': {
          backgroundColor: '#FFFFFF',
          color: '#9FA2A8',
          borderRight: 'none',
          paddingRight: '6px',
        },
        '.cm-activeLine': { backgroundColor: '#F5F8FE' },
        '.cm-activeLineGutter': { backgroundColor: '#F5F8FE', color: '#080808' },
        '&.cm-focused .cm-selectionBackground, ::selection': {
          backgroundColor: '#D0DFFE',
        },
      },
      { dark: false },
    ),
  ];
}

function emitCursorTelemetry(state: EditorState) {
  const sel = state.selection.main;
  const lineInfo = state.doc.lineAt(sel.head);
  const selectedText = sel.empty ? '' : state.sliceDoc(sel.from, sel.to);
  const selectedLines = sel.empty
    ? 0
    : state.doc.lineAt(sel.to).number - state.doc.lineAt(sel.from).number + 1;
  const stmts = state.field(insertStatementsField, false);
  const activeInsertPair = stmts ? findActiveInsertPair(stmts, sel.from, sel.to) : null;
  const activeStmt = state.field(sqlStatementsField, false)?.activeStmt ?? null;

  const diags = state.field(sqlDiagnosticsField, false) ?? [];
  let errors = 0;
  let warnings = 0;
  let info = 0;
  for (const d of diags) {
    if (d.severity === 'error') errors += 1;
    else if (d.severity === 'warning') warnings += 1;
    else info += 1;
  }
  const bookmarks = state.field(bookmarksField, false) ?? [];

  emit('cursor-change', {
    line: lineInfo.number,
    col: sel.head - lineInfo.from + 1,
    lineCount: state.doc.lines,
    charCount: state.doc.length,
    cursorOffset: sel.head,
    selectedText,
    selectedChars: selectedText.length,
    selectedLines,
    insertPair: buildInsertCursorSummary(activeInsertPair),
    activeStatement: activeStmt
      ? {
          from: activeStmt.from,
          to: activeStmt.to,
          startLine: activeStmt.startLine,
          endLine: activeStmt.endLine,
        }
      : null,
    diagnosticCounts: { errors, warnings, info },
    bookmarkedLines: bookmarks,
  });
}

function toggleSelectionCase(v: EditorView): boolean {
  const tr = v.state.changeByRange((range) => {
    let from = range.from;
    let to = range.to;
    if (from === to) {
      const word = v.state.wordAt(from);
      if (!word) return { range };
      from = word.from;
      to = word.to;
    }
    const text = v.state.sliceDoc(from, to);
    const hasLower = text !== text.toUpperCase();
    const replaced = hasLower ? text.toUpperCase() : text.toLowerCase();
    return {
      changes: { from, to, insert: replaced },
      range: EditorSelection.range(from, from + replaced.length),
    };
  });
  v.dispatch(tr);
  return true;
}

function buildCustomKeymapExtension() {
  const b = userKeymap.bindings;
  const entries: Array<{ key: string; run: (v: EditorView) => boolean }> = [];
  const add = (combo: string, run: (v: EditorView) => boolean) => {
    const cmKey = comboToCodeMirrorKey(combo);
    if (cmKey) entries.push({ key: cmKey, run });
  };
  add(b.runCurrent, () => {
    return handleRunCurrentCommand();
  });
  add(b.runAll, () => {
    emit('run-shortcut', true);
    return true;
  });
  add(b.explainSql, () => {
    emit('explain-shortcut');
    return true;
  });
  add(b.saveFile, () => {
    emit('save-shortcut');
    return true;
  });
  add(b.formatSql, () => {
    emit('format-shortcut');
    return true;
  });
  add(b.toggleComment, toggleLineComment);
  add(b.toggleBlockComment, toggleBlockComment);
  add(b.duplicateLine, copyLineDown);
  add(b.deleteLine, deleteLine);
  add(b.toggleCase, toggleSelectionCase);
  add(b.moveLineUp, moveLineUp);
  add(b.moveLineDown, moveLineDown);
  add(b.findInFile, openSearchPanel);
  add(b.findReplace, openSearchPanel);
  return keymap.of(entries);
}

function buildFontExtension() {
  const sz = Math.max(10, Math.min(26, props.fontSize ?? 13));
  return EditorView.theme({
    '.cm-content': { fontSize: `${sz}px` },
    '.cm-gutters': { fontSize: `${Math.max(10, sz - 1)}px` },
  });
}

function buildWrapExtension() {
  return props.wordWrap ? EditorView.lineWrapping : [];
}

function buildVimExtension() {
  if (!props.vimMode) {
    activeVimMode.value = null;
    emit('vim-mode-status', null);
    return [];
  }
  return createVimModeExtension((mode) => {
    activeVimMode.value = mode;
    emit('vim-mode-status', mode);
  });
}

const TABLE_PLACEHOLDER_RE = /^(table\d*|tbl\d*|table_name)$/i;
const COLUMN_PLACEHOLDER_RE = /^(column\d*|col\d*|col_name|columns|pk)$/i;

function isCursorInSqlContext(state: EditorState, pos: number): boolean {
  if (props.fileKind !== 'markdown') return true;
  const blocks = state.field(markdownBlocksField, false) ?? [];
  if (blocks.length === 0) return false;
  const lineNum = state.doc.lineAt(pos).number;
  return blocks.some((b) => lineNum >= b.contentStartLine && lineNum <= b.contentEndLine);
}

function applyIdentifierCompletion(
  v: EditorView,
  completion: Completion,
  from: number,
  to: number,
  rawName: string,
  isTable: boolean,
) {
  const trSpec =
    v.state.selection.ranges.length > 1
      ? v.state.changeByRange((range) => {
          const prevChar = range.from > 0 ? v.state.sliceDoc(range.from - 1, range.from) : '';
          const embedded = /[A-Za-z0-9_$]/.test(prevChar);
          const text = formatCompletionIdentifier(rawName, props.engineKey, embedded);
          return {
            changes: { from: range.from, to: range.to, insert: text },
            range: EditorSelection.cursor(range.from + text.length),
          };
        })
      : (() => {
          const prevChar = from > 0 ? v.state.sliceDoc(from - 1, from) : '';
          const embedded = /[A-Za-z0-9_$]/.test(prevChar);
          const text = formatCompletionIdentifier(rawName, props.engineKey, embedded);
          return {
            changes: { from, to, insert: text },
            selection: EditorSelection.cursor(from + text.length),
          };
        })();

  v.dispatch({
    ...trSpec,
    annotations: pickedCompletion.of(completion),
  });

  if (isTable) {
    emit('table-picked', rawName);
  }
}

function maybeTriggerPlaceholderCompletion(v: EditorView) {
  const sel = v.state.selection.main;
  if (sel.empty || !isCursorInSqlContext(v.state, sel.from)) return;
  const selectedText = v.state.sliceDoc(sel.from, sel.to).trim();
  if (TABLE_PLACEHOLDER_RE.test(selectedText)) {
    if (Object.keys(props.schemaMap ?? {}).length === 0) {
      emit('ensure-schema-loaded');
    }
    startCompletion(v);
  } else if (COLUMN_PLACEHOLDER_RE.test(selectedText)) {
    startCompletion(v);
  }
}

function expandLiveTemplate(v: EditorView, tpl: SqlLiveTemplate, from: number, to: number) {
  closeCompletion(v);
  const resolved = resolveLiveTemplateForContext(tpl.template, props.engineKey, props.maxRowsLimit);
  const normalized = normalizeLiveTemplate(resolved);
  snippet(normalized)(v, null, from, to);
  v.focus();
  window.setTimeout(() => {
    if (view === v) {
      maybeTriggerPlaceholderCompletion(v);
    }
  }, 0);
}

function columnCompletionDetail(table: string, col: string): { detail: string; info?: string } {
  const meta = lookupColumnMeta(table, null, col);
  const fallback = t('completionColFallback', { table });
  if (!meta) return { detail: fallback };
  const head = [meta.dataType, meta.isPrimaryKey ? 'PK' : ''].filter(Boolean).join(' · ');
  const comment = meta.comment?.trim() ?? '';
  const shortComment = comment.length > 24 ? `${comment.slice(0, 23)}…` : comment;
  const detail = [shortComment, head || fallback].filter(Boolean).join('  ');
  const infoLines = [
    `${table}.${col}`,
    `${meta.dataType || '-'}${meta.isPrimaryKey ? ' · PK' : ''}${meta.nullable ? '' : ' · NOT NULL'}`,
  ];
  if (meta.defaultValue !== null && meta.defaultValue !== undefined && meta.defaultValue !== '') {
    infoLines.push(`DEFAULT: ${meta.defaultValue}`);
  }
  if (comment) infoLines.push(comment);
  return { detail, info: infoLines.join('\n') };
}

function buildTableCompletions(
  _schema: Record<string, string[]>,
  boostBase = 90,
  typedPrefix = '',
): Completion[] {
  const idx = metadataIndex.value;
  let keys = idx.tableKeys;
  if (keys.length > MAX_TABLE_COMPLETIONS) {
    const lowPrefix = typedPrefix.toLowerCase();
    if (lowPrefix) {
      const starts: string[] = [];
      const contains: string[] = [];
      for (let i = 0; i < keys.length; i += 1) {
        const k = keys[i];
        const lk = k.toLowerCase();
        if (lk.startsWith(lowPrefix)) starts.push(k);
        else if (lk.includes(lowPrefix)) contains.push(k);
        if (starts.length >= MAX_TABLE_COMPLETIONS) break;
      }
      keys = starts.concat(contains).slice(0, MAX_TABLE_COMPLETIONS);
    } else {
      keys = keys.slice(0, MAX_TABLE_COMPLETIONS);
    }
  }
  return keys.map((tblName, i) => {
    const colCount = idx.columnsByTable.get(tblName)?.length ?? 0;
    const tblComment = idx.tableCommentByKey.get(tblName) ?? '';
    const shortTblComment = tblComment.length > 24 ? `${tblComment.slice(0, 23)}…` : tblComment;
    const baseDetail =
      colCount > 0
        ? t('completionTableDetail', { count: colCount })
        : t('completionTableFallback');
    return {
      label: tblName,
      detail: shortTblComment ? `${shortTblComment}  ${baseDetail}` : baseDetail,
      info: tblComment ? `${tblName}\n${tblComment}` : undefined,
      type: 'class',
      boost: Math.max(10, boostBase - Math.min(i, 20) * 0.1),
      apply: (v, completion, from, to) =>
        applyIdentifierCompletion(v, completion, from, to, tblName, true),
    };
  });
}

function buildColumnCompletionsForTables(
  _schema: Record<string, string[]>,
  preferredTables: string[],
  boostBase = 85,
): Completion[] {
  const idx = metadataIndex.value;
  const seen = new Set<string>();
  const options: Completion[] = [];

  for (const tbl of preferredTables) {
    const canonical = idx.columnsByTable.has(tbl)
      ? tbl
      : idx.tableKeyByLower.get(tbl.toLowerCase());
    if (!canonical) continue;
    const cols = idx.columnsByTable.get(canonical);
    if (!cols) continue;
    for (let i = 0; i < cols.length; i += 1) {
      const col = cols[i];
      const key = `${canonical}.${col}`;
      if (seen.has(key)) continue;
      seen.add(key);
      const d = columnCompletionDetail(canonical, col);
      options.push({
        label: col,
        detail: d.detail,
        info: d.info,
        type: 'property',
        boost: boostBase,
        apply: (v, completion, from, to) =>
          applyIdentifierCompletion(v, completion, from, to, col, false),
      });
    }
  }

  if (options.length === 0) {
    outer: for (let tIdx = 0; tIdx < idx.tableKeys.length; tIdx += 1) {
      const tblName = idx.tableKeys[tIdx];
      const cols = idx.columnsByTable.get(tblName);
      if (!cols) continue;
      for (let cIdx = 0; cIdx < cols.length; cIdx += 1) {
        const col = cols[cIdx];
        const key = `${tblName}.${col}`;
        if (seen.has(key)) continue;
        seen.add(key);
        const d = columnCompletionDetail(tblName, col);
        options.push({
          label: col,
          detail: d.detail,
          info: d.info,
          type: 'property',
          boost: boostBase - 15,
          apply: (v, completion, from, to) =>
            applyIdentifierCompletion(v, completion, from, to, col, false),
        });
        if (options.length >= MAX_FALLBACK_COLUMN_COMPLETIONS) {
          break outer;
        }
      }
    }
  }
  return options;
}

function pacerSqlCompletionSource(context: CompletionContext): CompletionResult | null {
  if (!isCursorInSqlContext(context.state, context.pos)) return null;
  const schema = props.schemaMap ?? {};
  const tableNames = metadataIndex.value.tableKeys;
  const sel = context.state.selection.main;
  const winStart = Math.max(0, context.pos - 4096);
  const winEnd = Math.min(context.state.doc.length, context.pos + 1024);
  const docWindow = context.state.sliceDoc(winStart, winEnd);
  const relPos = context.pos - winStart;
  const relSelFrom = Math.max(0, Math.min(docWindow.length, sel.from - winStart));

  // 1. Active placeholder selected from Live Template (`table` / `column`)
  if (!sel.empty) {
    const placeholder = context.state.sliceDoc(sel.from, sel.to).trim();
    if (TABLE_PLACEHOLDER_RE.test(placeholder) && tableNames.length > 0) {
      return {
        from: sel.from,
        to: sel.to,
        options: buildTableCompletions(schema, 95),
        filter: false,
      };
    }
    if (COLUMN_PLACEHOLDER_RE.test(placeholder)) {
      const { tables } = extractReferencedTablesInStatement(docWindow, relSelFrom);
      const colOpts = buildColumnCompletionsForTables(schema, tables, 95);
      if (colOpts.length > 0) {
        return {
          from: sel.from,
          to: sel.to,
          options: colOpts,
          filter: false,
        };
      }
    }
    return null;
  }

  // 2. Qualified `alias.` / `table.` column completion + DataGrip Postfix templates (`orders.sel`, `user_id.nn`, etc.)
  const qualifierMatch = context.matchBefore(/(?:[`"]?([A-Za-z0-9_$]+)[`"]?)\.\s*([A-Za-z0-9_$]*)$/);
  if (qualifierMatch) {
    const inner = /(?:[`"]?([A-Za-z0-9_$]+)[`"]?)\.\s*([A-Za-z0-9_$]*)$/.exec(
      qualifierMatch.text,
    );
    if (inner) {
      const targetAliasOrTable = inner[1];
      const typedCol = inner[2] ?? '';
      const { aliases } = extractReferencedTablesInStatement(docWindow, relPos);
      const resolvedTable = aliases[targetAliasOrTable.toLowerCase()] ?? targetAliasOrTable;
      const colOpts = buildColumnCompletionsForTables(schema, [resolvedTable], 90);

      const postfixCandidates = buildPostfixCompletions(docWindow, relPos, {
        engineKey: props.engineKey,
        schemaMap: schema,
        includeOmniExtras: true,
      });
      const omniSuggestions = listStudioPostfixSuggestions(docWindow, relPos, {
        dialect: props.engineKey,
        defaultLimit: typeof props.maxRowsLimit === 'number' ? props.maxRowsLimit : 100,
        schemaMap: schema,
      });
      const seenTriggers = new Set(postfixCandidates.map((p) => p.trigger));
      for (const extra of omniSuggestions) {
        if (!seenTriggers.has(extra.trigger)) {
          postfixCandidates.push({
            trigger: extra.trigger,
            label: extra.trigger,
            detail: `后缀模板 · ${extra.description}`,
            preview: extra.insertText.trim(),
            expr: extra.expr,
            replaceFrom: extra.replaceFrom,
            replaceTo: extra.replaceTo,
            insertText: extra.insertText,
            cursorOffset: extra.cursorOffset,
            boost: 78,
          });
        }
      }
      const postfixOpts: Completion[] = postfixCandidates.map((pf) => ({
        label: pf.trigger,
        detail: pf.detail,
        info: pf.preview,
        type: 'template',
        boost: pf.boost,
        apply: (v, completion) => {
          const absFrom = Math.max(0, Math.min(winStart + pf.replaceFrom, v.state.doc.length));
          const absTo = Math.max(absFrom, Math.min(winStart + pf.replaceTo, v.state.doc.length));
          const nextCursor = absFrom + pf.cursorOffset;
          v.dispatch({
            changes: { from: absFrom, to: absTo, insert: pf.insertText },
            selection: EditorSelection.cursor(nextCursor),
            annotations: pickedCompletion.of(completion),
          });
        },
      }));

      const combinedOpts = colOpts.length > 0 ? [...colOpts, ...postfixOpts] : postfixOpts;
      if (combinedOpts.length > 0) {
        return {
          from: context.pos - typedCol.length,
          options: combinedOpts,
          validFor: /^[A-Za-z0-9_$]*$/,
        };
      }
    }
  }

  // 2b. Smart JOIN ON whole-clause autocomplete (Physical FK > Virtual FK > Naming Convention)
  const sqlBeforeCursor = docWindow.slice(0, relPos);
  const joinCtxMatch =
    /\b(?:(?:inner|left|right|full|cross)\s+(?:outer\s+)?)?join\s+([`"'\[]?[A-Za-z0-9_$]*)$/i.exec(
      sqlBeforeCursor,
    );
  if (joinCtxMatch) {
    const typedRaw = joinCtxMatch[1] ?? '';
    const typedClean = typedRaw.replace(/^[`"'\[]/, '');
    const smartSuggestions = suggestSmartJoinClauses({
      sqlBeforeCursor,
      typedPrefix: typedClean,
      schemaMap: schema,
      foreignKeyMap: props.foreignKeyMap,
      engineKey: props.engineKey,
    });
    const joinOptions: Completion[] = smartSuggestions.map((s) => ({
      label: s.label,
      detail: s.detail,
      info: s.reason,
      type: 'class',
      boost: 99,
      apply: (v, completion, from, to) => {
        v.dispatch({
          changes: { from, to, insert: s.insertText },
          selection: EditorSelection.cursor(from + s.insertText.length),
          annotations: pickedCompletion.of(completion),
        });
        emit('table-picked', s.targetTable);
      },
    }));
    if (
      tableNames.length > 0 &&
      (typedClean.length > 0 || context.explicit || joinOptions.length > 0)
    ) {
      joinOptions.push(...buildTableCompletions(schema, 85, typedClean));
    }
    if (joinOptions.length > 0) {
      return {
        from: context.pos - typedRaw.length,
        options: joinOptions,
        validFor:
          metadataIndex.value.tableKeys.length > MAX_TABLE_COMPLETIONS
            ? undefined
            : /^[`"'\[]?[A-Za-z0-9_$]*$/,
      };
    }
  }

  // 3. Table completion directly after FROM / JOIN / INTO / UPDATE / ALTER TABLE / TRUNCATE
  const tableCtx = context.matchBefore(
    /\b(?:from|join|into|update|table|truncate)\s+([`"']?[A-Za-z0-9_$]*)$/i,
  );
  if (tableCtx && tableNames.length > 0) {
    const m = /\b(?:from|join|into|update|table|truncate)\s+([`"']?[A-Za-z0-9_$]*)$/i.exec(
      tableCtx.text,
    );
    const typedRaw = m?.[1] ?? '';
    const typedClean = typedRaw.replace(/^[`"']/, '');
    if (typedClean.length > 0 || context.explicit) {
      return {
        from: context.pos - typedRaw.length,
        options: buildTableCompletions(schema, 85, typedClean),
        validFor:
          metadataIndex.value.tableKeys.length > MAX_TABLE_COMPLETIONS
            ? undefined
            : /^[`"']?[A-Za-z0-9_$]*$/,
      };
    }
  }

  // 3b. UPDATE <table> SET col completion: strictly scope columns to the UPDATE target table
  const updateSetTable = detectUpdateSetColumnTarget(docWindow.slice(0, relPos));
  if (updateSetTable && tableNames.length > 0) {
    const colWord = context.matchBefore(/[`"]?[A-Za-z0-9_$]*$/);
    const typedCol = colWord?.text ?? '';
    if (typedCol.length > 0 || context.explicit) {
      const colOpts = buildColumnCompletionsForTables(schema, [updateSetTable], 96);
      if (colOpts.length > 0) {
        return {
          from: context.pos - typedCol.length,
          options: colOpts,
          validFor: /^[`"]?[A-Za-z0-9_$]*$/,
        };
      }
    }
  }

  // 4. SQL Live Templates + Columns of tables referenced in current statement
  const word = context.matchBefore(/[A-Za-z_][A-Za-z0-9_]*/);
  if (!word && !context.explicit) return null;

  const fromPos = word ? word.from : context.pos;
  const prevChar = fromPos > 0 ? context.state.sliceDoc(fromPos - 1, fromPos) : '';
  if (prevChar === '.' || prevChar === "'" || prevChar === '"' || prevChar === '`') {
    return null;
  }

  const typed = word ? word.text.toLowerCase() : '';
  const options: Completion[] = [];

  for (const tpl of liveTemplates.templates) {
    if (!tpl.enabled) continue;
    const abbrLow = tpl.abbrev.toLowerCase();
    if (!typed || abbrLow.startsWith(typed)) {
      const hasLimitVar = /\$\{LIMIT_CLAUSE\}|\$LIMIT_CLAUSE\$|\$\{LIMIT\}|\$LIMIT\$/i.test(
        tpl.template,
      );
      let limitBadge = '';
      if (hasLimitVar) {
        if (props.maxRowsLimit === null) {
          limitBadge = ' · 不限行';
        } else {
          const eng = (props.engineKey || 'mysql').toLowerCase();
          const numLim =
            typeof props.maxRowsLimit === 'number' && props.maxRowsLimit > 0
              ? Math.trunc(props.maxRowsLimit)
              : 100;
          const clause = buildLimitClauseForEngine(props.engineKey, props.maxRowsLimit).trim();
          const tag =
            (eng.includes('sqlserver') || eng.includes('mssql')) && !/\border\s+by\b/i.test(tpl.template)
              ? `TOP ${numLim}`
              : clause || `LIMIT ${numLim}`;
          limitBadge = ` · ${tag}`;
        }
      }
      options.push({
        label: tpl.abbrev,
        detail: `${tpl.description}${limitBadge} [Tab]`,
        info: formatTemplatePreview(tpl.template, props.engineKey, props.maxRowsLimit),
        type: 'template',
        boost: abbrLow === typed ? 99 : 70,
        apply: (v, _completion, from, to) => expandLiveTemplate(v, tpl, from, to),
      });
    }
  }

  const { tables } = extractReferencedTablesInStatement(docWindow, relPos);
  if (tables.length > 0) {
    options.push(...buildColumnCompletionsForTables(schema, tables, 55));
  }

  if (options.length === 0) return null;
  return {
    from: fromPos,
    options,
    validFor: /^[A-Za-z0-9_]*$/,
  };
}

function tryHandleEditorTab(v: EditorView): boolean {
  const state = v.state;
  const sel = state.selection.main;

  // 1a. Postfix template exact match right before cursor (`orders.sel` + Tab, `user_id.nn` + Tab)
  if (sel.empty && isCursorInSqlContext(state, sel.head)) {
    const winStart = Math.max(0, sel.head - 256);
    const slice = state.sliceDoc(winStart, sel.head);
    const relPos = sel.head - winStart;
    const omniExact = expandStudioPostfixSql(slice, relPos, {
      dialect: props.engineKey,
      defaultLimit: typeof props.maxRowsLimit === 'number' ? props.maxRowsLimit : 100,
      schemaMap: props.schemaMap,
    });
    const postfixList = buildPostfixCompletions(slice, relPos, {
      engineKey: props.engineKey,
      schemaMap: props.schemaMap,
      includeOmniExtras: true,
    });
    const dotPos = slice.lastIndexOf('.');
    const typedSuffix = dotPos >= 0 ? slice.slice(dotPos + 1).toLowerCase() : '';
    const exactPf = omniExact
      ? {
          trigger: omniExact.trigger,
          expr: omniExact.expr,
          replaceFrom: omniExact.replaceFrom,
          replaceTo: omniExact.replaceTo,
          insertText: omniExact.insertText,
          cursorOffset: omniExact.cursorOffset,
        }
      : typedSuffix
        ? postfixList.find((p) => p.trigger === typedSuffix)
        : undefined;
    if (exactPf) {
      // Do not hijack Tab if `expr` is a table whose real column matches `typedSuffix`
      const resolvedTbl = resolveTableInSchema(exactPf.expr.replace(/^[`"\[]|[`"\]]$/g, ''));
      const realCols = resolvedTbl ? metadataIndex.value.columnsByTable.get(resolvedTbl) ?? [] : [];
      const isRealCol = realCols.some((c) => c.toLowerCase() === typedSuffix);
      if (!isRealCol) {
        closeCompletion(v);
        const absFrom = winStart + exactPf.replaceFrom;
        const absTo = winStart + exactPf.replaceTo;
        v.dispatch({
          changes: { from: absFrom, to: absTo, insert: exactPf.insertText },
          selection: EditorSelection.cursor(absFrom + exactPf.cursorOffset),
        });
        v.focus();
        return true;
      }
    }
  }

  // 1b. Live Template abbreviation right before cursor (`sel` + Tab -> expands template + opens table picker)
  if (sel.empty && isCursorInSqlContext(state, sel.head)) {
    const lineInfo = state.doc.lineAt(sel.head);
    const lineBefore = state.sliceDoc(lineInfo.from, sel.head);
    const wordMatch = /([A-Za-z_][A-Za-z0-9_]*)$/.exec(lineBefore);
    if (wordMatch) {
      const word = wordMatch[1];
      const wordFrom = sel.head - word.length;
      const beforeWord = state.sliceDoc(Math.max(0, wordFrom - 36), wordFrom);
      const isQualifiedOrQuoted =
        beforeWord.endsWith('.') ||
        beforeWord.endsWith('`') ||
        beforeWord.endsWith('"') ||
        beforeWord.endsWith("'");
      const afterTableKw = /\b(?:from|join|into|update|table|truncate)\s+$/i.test(beforeWord);
      if (!isQualifiedOrQuoted && !afterTableKw) {
        const matchedTpl = liveTemplates.findByAbbrev(word);
        if (matchedTpl) {
          expandLiveTemplate(v, matchedTpl, wordFrom, sel.head);
          return true;
        }
      }
    }
  }

  // 2. Active autocomplete item -> accept
  if (completionStatus(state) === 'active') {
    if (acceptCompletion(v)) {
      return true;
    }
  }

  // 3. Active snippet placeholder -> advance & auto-pop next table/column completions
  if (hasNextSnippetField(state)) {
    if (nextSnippetField(v)) {
      window.setTimeout(() => {
        if (view === v) {
          maybeTriggerPlaceholderCompletion(v);
        }
      }, 0);
      return true;
    }
  }

  return false;
}

function tryHandleEditorShiftTab(v: EditorView): boolean {
  if (hasPrevSnippetField(v.state) && prevSnippetField(v)) {
    window.setTimeout(() => {
      if (view === v) {
        maybeTriggerPlaceholderCompletion(v);
      }
    }, 0);
    return true;
  }
  return false;
}

function computePopupCoords(pos: number, estWidth = 340, estHeight = 240): { x: number; y: number } {
  const shell = shellEl.value;
  if (!view || !shell) return { x: 24, y: 24 };
  const shellRect = shell.getBoundingClientRect();
  const coords = view.coordsAtPos(Math.max(0, Math.min(pos, view.state.doc.length)));
  if (!coords) return { x: 24, y: 24 };
  const rawX = coords.left - shellRect.left;
  const rawY = coords.bottom - shellRect.top + 6;
  const maxX = Math.max(12, shellRect.width - estWidth - 12);
  const maxY = Math.max(12, shellRect.height - estHeight - 12);
  return {
    x: Math.max(12, Math.min(rawX, maxX)),
    y: Math.max(12, Math.min(rawY, maxY)),
  };
}

function clearRunScopeHighlight() {
  if (!view) return;
  view.dispatch({ effects: setRunScopeHighlightEffect.of(null) });
}

function previewRunScopeCandidate(idx: number) {
  const list = runScopeMenu.value.candidates;
  if (list.length === 0) return;
  const safeIdx = ((idx % list.length) + list.length) % list.length;
  runScopeMenu.value.activeIdx = safeIdx;
  const cand = list[safeIdx];
  if (view && cand) {
    const docLen = view.state.doc.length;
    const from = Math.max(0, Math.min(cand.from, docLen));
    const to = Math.max(from, Math.min(cand.to, docLen));
    view.dispatch({
      effects: [
        setRunScopeHighlightEffect.of({ from, to }),
        EditorView.scrollIntoView(from, { y: 'nearest' }),
      ],
    });
  }
}

function closeRunScopeMenu(refocus = true) {
  if (runScopeMenu.value.open) {
    runScopeMenu.value.open = false;
    runScopeMenu.value.candidates = [];
  }
  clearRunScopeHighlight();
  if (refocus) view?.focus();
}

function executeRunScopeCandidate(cand: ExecutableSqlCandidate) {
  closeRunScopeMenu(true);
  if (cand.kind === 'full_script') {
    emit('run-shortcut', true);
    return;
  }
  emit('run-statement', {
    sql: cand.executableSql,
    from: cand.from,
    to: cand.to,
  });
}

function openRunScopeChooser(): boolean {
  if (!view) return false;
  const text = getDocString(view.state.doc);
  const head = view.state.selection.main.head;
  const candidates = extractExecutableRangesAtOffset(text, head, {
    engineKey: props.engineKey,
  });
  if (candidates.length <= 1) return false;

  closeAllPopups();
  const pt = computePopupCoords(head, 420, 260);
  runScopeMenu.value = {
    open: true,
    x: pt.x,
    y: pt.y,
    candidates,
    activeIdx: 0,
  };
  previewRunScopeCandidate(0);
  void nextTick(() => {
    runScopeMenuRef.value?.focus();
  });
  return true;
}

function handleRunCurrentCommand(): boolean {
  if (!view) {
    emit('run-shortcut', false);
    return true;
  }
  const sel = view.state.selection.main;
  if (!sel.empty || props.fileKind === 'markdown') {
    emit('run-shortcut', false);
    return true;
  }
  const text = getDocString(view.state.doc);
  const candidates = extractExecutableRangesAtOffset(text, sel.head, {
    engineKey: props.engineKey,
  });
  if (candidates.length > 1) {
    closeAllPopups();
    const pt = computePopupCoords(sel.head, 420, 260);
    runScopeMenu.value = {
      open: true,
      x: pt.x,
      y: pt.y,
      candidates,
      activeIdx: 0,
    };
    previewRunScopeCandidate(0);
    void nextTick(() => {
      runScopeMenuRef.value?.focus();
    });
    return true;
  }
  emit('run-shortcut', false);
  return true;
}

function handleRunScopeKeydown(ev: KeyboardEvent) {
  if (!runScopeMenu.value.open) return;
  const total = runScopeMenu.value.candidates.length;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    closeRunScopeMenu(true);
    return;
  }
  if (total === 0) return;
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    previewRunScopeCandidate(runScopeMenu.value.activeIdx + 1);
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    previewRunScopeCandidate(runScopeMenu.value.activeIdx - 1);
  } else if (ev.key === 'Enter') {
    ev.preventDefault();
    const chosen = runScopeMenu.value.candidates[runScopeMenu.value.activeIdx];
    if (chosen) executeRunScopeCandidate(chosen);
  } else if (/^[1-9]$/.test(ev.key)) {
    const idx = parseInt(ev.key, 10) - 1;
    if (idx < total) {
      ev.preventDefault();
      executeRunScopeCandidate(runScopeMenu.value.candidates[idx]);
    }
  }
}

function resolveGutterUsagePayload(stmt: SqlStatementRange): SqlIntentionEventPayload & { sql?: string } {
  const { tables } = extractReferencedTablesInStatement(stmt.sql, 0);
  if (tables.length > 0) {
    const canonical = resolveTableInSchema(tables[0]) ?? tables[0];
    return {
      objectName: canonical,
      objectKind: 'table',
      tableName: canonical,
      sql: stmt.sql,
    };
  }
  if (view) {
    const sym = resolveDbSymbolAtOffset(
      getDocString(view.state.doc),
      view.state.selection.main.head,
      props.schemaMap,
      props.engineKey,
    );
    if (sym) return { ...sym, sql: stmt.sql };
  }
  return {
    objectName: stmt.sql.slice(0, 48).trim(),
    objectKind: 'symbol',
    sql: stmt.sql,
  };
}

function executeGutterRunAction(action: 'run' | 'run-pinned' | 'visual-explain' | 'find-usages') {
  const stmt = gutterRunMenu.value.stmt;
  gutterRunMenu.value.open = false;
  gutterRunMenu.value.stmt = null;
  if (!stmt) return;

  if (action === 'run') {
    emit('run-statement', { sql: stmt.sql, from: stmt.from, to: stmt.to });
  } else if (action === 'run-pinned') {
    emit('run-pinned', { sql: stmt.sql, from: stmt.from, to: stmt.to });
  } else if (action === 'visual-explain') {
    emit('visual-explain', { sql: stmt.sql, from: stmt.from, to: stmt.to });
  } else if (action === 'find-usages') {
    emit('find-usages', resolveGutterUsagePayload(stmt));
  }
  view?.focus();
}

function handleGutterRunKeydown(ev: KeyboardEvent) {
  if (!gutterRunMenu.value.open) return;
  const actions: Array<'run' | 'run-pinned' | 'visual-explain' | 'find-usages'> = [
    'run',
    'run-pinned',
    'visual-explain',
    'find-usages',
  ];
  if (ev.key === 'Escape') {
    ev.preventDefault();
    gutterRunMenu.value.open = false;
    view?.focus();
    return;
  }
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    gutterRunMenu.value.activeIdx = (gutterRunMenu.value.activeIdx + 1) % actions.length;
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    gutterRunMenu.value.activeIdx = (gutterRunMenu.value.activeIdx - 1 + actions.length) % actions.length;
  } else if (ev.key === 'Enter') {
    ev.preventDefault();
    executeGutterRunAction(actions[gutterRunMenu.value.activeIdx] ?? 'run');
  }
}

function computeAbovePopupCoords(pos: number, estWidth = 420, estHeight = 110): { x: number; y: number } {
  const shell = shellEl.value;
  if (!view || !shell) return { x: 24, y: 12 };
  const shellRect = shell.getBoundingClientRect();
  const coords = view.coordsAtPos(Math.max(0, Math.min(pos, view.state.doc.length)));
  if (!coords) return { x: 24, y: 12 };
  const rawX = coords.left - shellRect.left;
  const aboveY = coords.top - shellRect.top - estHeight - 8;
  const belowY = coords.bottom - shellRect.top + 8;
  const maxX = Math.max(12, shellRect.width - estWidth - 12);
  const maxY = Math.max(12, shellRect.height - estHeight - 12);
  const chosenY = aboveY >= 8 ? aboveY : Math.min(belowY, maxY);
  return {
    x: Math.max(12, Math.min(rawX, maxX)),
    y: Math.max(8, chosenY),
  };
}

function refreshParameterInfo(openIfFound: boolean): boolean {
  if (!view) return false;
  const state = view.state;
  const head = state.selection.main.head;
  if (!isCursorInSqlContext(state, head)) {
    paramInfoPopup.value.open = false;
    return false;
  }
  const text = getDocString(state.doc);
  const info = getFunctionParameterInfoAtOffset(text, head, { engineKey: props.engineKey });
  if (!info) {
    paramInfoPopup.value.open = false;
    paramInfoPopup.value.info = null;
    return false;
  }
  if (!openIfFound && !paramInfoPopup.value.open) {
    return false;
  }
  const pt = computeAbovePopupCoords(info.openParenPos, 430, 108);
  paramInfoPopup.value = {
    open: true,
    x: pt.x,
    y: pt.y,
    info,
  };
  return true;
}

function showParameterInfo(): boolean {
  return refreshParameterInfo(true);
}

function triggerFindUsages(): boolean {
  if (!view) return false;
  const text = getDocString(view.state.doc);
  const head = view.state.selection.main.head;
  const sym = resolveDbSymbolAtOffset(text, head, props.schemaMap, props.engineKey);
  if (!sym) return false;
  emit('find-usages', { ...sym, sql: text });
  return true;
}

function handleEscapeInEditor(): boolean {
  if (
    runScopeMenu.value.open ||
    gutterRunMenu.value.open ||
    paramInfoPopup.value.open ||
    intentionMenu.value.open ||
    renameBar.value.open ||
    quickDoc.value.open
  ) {
    closeAllPopups();
    return true;
  }
  return false;
}

function closeAllPopups() {
  intentionMenu.value.open = false;
  renameBar.value.open = false;
  quickDoc.value.open = false;
  gutterRunMenu.value.open = false;
  paramInfoPopup.value.open = false;
  if (runScopeMenu.value.open) {
    runScopeMenu.value.open = false;
    runScopeMenu.value.candidates = [];
    clearRunScopeHighlight();
  }
}

function handleShellMousedown(ev: MouseEvent) {
  const target = ev.target as HTMLElement | null;
  if (intentionMenu.value.open && !target?.closest?.('.ce-intention-menu')) {
    intentionMenu.value.open = false;
  }
  if (quickDoc.value.open && !target?.closest?.('.ce-quickdoc-card')) {
    quickDoc.value.open = false;
  }
  if (runScopeMenu.value.open && !target?.closest?.('.ce-run-scope-menu')) {
    closeRunScopeMenu(false);
  }
  if (gutterRunMenu.value.open && !target?.closest?.('.ce-gutter-run-menu') && !target?.closest?.('.cm-run-gutter')) {
    gutterRunMenu.value.open = false;
  }
  if (paramInfoPopup.value.open && !target?.closest?.('.ce-param-info-card')) {
    paramInfoPopup.value.open = false;
  }
}

function handleIntentionFormat() {
  intentionMenu.value.open = false;
  formatWithActiveProfile();
}

function handleIntentionOpenFormatterProfile() {
  intentionMenu.value.open = false;
  emit('open-formatter-profile');
}

function closeRenameBar() {
  renameBar.value.open = false;
  view?.focus();
}

function closeQuickDoc() {
  quickDoc.value.open = false;
  view?.focus();
}

function handleQuickDocGotoTable() {
  emit('goto-definition', {
    kind: 'table',
    tableName: quickDoc.value.tableName,
    aliasName: quickDoc.value.aliasName,
  });
  emit('goto-table', quickDoc.value.tableName);
  quickDoc.value.open = false;
}

function closeParamInfoPopup() {
  paramInfoPopup.value.open = false;
  view?.focus();
}

function scheduleDiagnosticsRun(immediate = false) {
  if (diagnosticsTimer !== null) {
    window.clearTimeout(diagnosticsTimer);
    diagnosticsTimer = null;
  }
  const exec = () => {
    diagnosticsTimer = null;
    if (!view) return;
    if (
      props.diagnosticsEnabled === false ||
      isLargeFileActive.value ||
      props.fileKind === 'markdown' ||
      view.state.doc.length > MAX_FULL_PARSE_CHARS
    ) {
      if (liveDiagnostics.value.length > 0) {
        liveDiagnostics.value = [];
        view.dispatch({ effects: setDiagnosticsEffect.of([]) });
        emit('diagnostics-change', []);
      }
      return;
    }
    const text = getDocString(view.state.doc);
    const items = analyzeSqlDiagnostics(text, {
      engineKey: props.engineKey,
      schemaColumns: props.schemaMap,
      columnMetaMap: props.columnMetaMap,
    });
    liveDiagnostics.value = items;
    view.dispatch({ effects: setDiagnosticsEffect.of(items) });
    emit('diagnostics-change', items);
    emitCursorTelemetry(view.state);
  };

  if (immediate) {
    exec();
  } else {
    diagnosticsTimer = window.setTimeout(exec, 180);
  }
}

function openIntentionsMenu(): boolean {
  if (!view || effectiveReadOnly.value) return false;
  const text = getDocString(view.state.doc);
  const head = view.state.selection.main.head;
  const actions = getSqlIntentionActions(text, head, {
    engineKey: props.engineKey,
    schemaColumns: props.schemaMap,
    columnMetaMap: props.columnMetaMap,
  });
  closeAllPopups();
  const pt = computePopupCoords(head, 380, 280);
  intentionMenu.value = {
    open: true,
    x: pt.x,
    y: pt.y,
    actions,
    activeIdx: 0,
  };
  void nextTick(() => {
    intentionMenuRef.value?.focus();
  });
  return true;
}

function executeIntentionAction(action: SqlIntentionAction) {
  if (!view) return;
  intentionMenu.value.open = false;

  if (action.kind === 'rename-symbol' && action.renameContext) {
    openRenameBarWithContext(action.renameContext);
    return;
  }

  if (action.kind === 'find-usages' && action.eventPayload) {
    emit('find-usages', { ...action.eventPayload, sql: getDocString(view.state.doc) });
    view.focus();
    return;
  }

  if (action.kind === 'safe-rename-db' && action.eventPayload) {
    emit('safe-rename-db', action.eventPayload);
    view.focus();
    return;
  }

  if (action.edits && action.edits.length > 0) {
    const docLen = view.state.doc.length;
    const changes = [...action.edits]
      .sort((a, b) => a.from - b.from)
      .map((e) => ({
        from: Math.max(0, Math.min(e.from, docLen)),
        to: Math.max(0, Math.min(e.to, docLen)),
        insert: e.insert,
      }));
    view.dispatch({ changes });
    view.focus();
  }
}

function handleIntentionKeydown(ev: KeyboardEvent) {
  if (!intentionMenu.value.open) return;
  const total = intentionMenu.value.actions.length;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    intentionMenu.value.open = false;
    view?.focus();
    return;
  }
  if (total === 0) return;
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    intentionMenu.value.activeIdx = (intentionMenu.value.activeIdx + 1) % total;
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    intentionMenu.value.activeIdx = (intentionMenu.value.activeIdx - 1 + total) % total;
  } else if (ev.key === 'Enter') {
    ev.preventDefault();
    const chosen = intentionMenu.value.actions[intentionMenu.value.activeIdx];
    if (chosen) executeIntentionAction(chosen);
  }
}

async function openRenameBarWithContext(ctx: RenameSymbolContext) {
  if (!view) return;
  const pt = computePopupCoords(view.state.selection.main.head, 320, 110);
  intentionMenu.value.open = false;
  quickDoc.value.open = false;
  renameBar.value = {
    open: true,
    x: pt.x,
    y: pt.y,
    context: ctx,
    draft: ctx.currentName,
    error: '',
  };
  await nextTick();
  renameInputRef.value?.focus();
  renameInputRef.value?.select();
}

function openRenameSymbol(): boolean {
  if (!view || effectiveReadOnly.value) return false;
  const text = getDocString(view.state.doc);
  const head = view.state.selection.main.head;
  const ctx = prepareRenameSymbol(text, head, props.engineKey);
  if (ctx) {
    void openRenameBarWithContext(ctx);
    return true;
  }
  const dbSym = resolveDbSymbolAtOffset(text, head, props.schemaMap, props.engineKey);
  if (dbSym && (dbSym.objectKind === 'table' || dbSym.objectKind === 'column')) {
    emit('safe-rename-db', dbSym);
    return true;
  }
  return false;
}

function confirmRenameSymbol() {
  if (!view || !renameBar.value.context) return;
  const nextName = renameBar.value.draft.trim();
  if (!nextName || /\s/.test(nextName)) {
    renameBar.value.error = '请输入合法的标识符名称（不能包含空格）';
    return;
  }
  const text = getDocString(view.state.doc);
  const anchorPos = renameBar.value.context.occurrences[0]?.from ?? view.state.selection.main.head;
  const applied = applyRenameSymbol(text, anchorPos, nextName, props.engineKey);
  if (!applied) {
    renameBar.value.error = '重命名失败，请重新定位光标到别名或 CTE 名称处';
    return;
  }
  const docLen = view.state.doc.length;
  const changes = [...applied.edits]
    .sort((a, b) => a.from - b.from)
    .map((e) => ({
      from: Math.max(0, Math.min(e.from, docLen)),
      to: Math.max(0, Math.min(e.to, docLen)),
      insert: e.insert,
    }));
  view.dispatch({ changes });
  renameBar.value.open = false;
  view.focus();
}

function lookupForeignKeysForTable(tableName: string): Map<string, string> {
  const map = new Map<string, string>();
  const fkMap = props.foreignKeyMap;
  if (!fkMap) return map;
  const targetLow = tableName.toLowerCase();
  for (const [k, fks] of Object.entries(fkMap)) {
    if (k.toLowerCase() === targetLow || k.toLowerCase().endsWith(`.${targetLow}`)) {
      for (const fk of fks) {
        map.set(fk.columnName.toLowerCase(), `${fk.referencedTable}.${fk.referencedColumn}`);
      }
    }
  }
  return map;
}

function showQuickDoc(): boolean {
  if (!view) return false;
  const state = view.state;
  const pos = state.selection.main.head;
  if (!isCursorInSqlContext(state, pos)) return false;

  const hoverCtx = extractHoverIdentWindowed(state, pos);
  if (!hoverCtx) return false;
  const { ident, docWindow, relPos } = hoverCtx;
  const { tables, aliases } = extractReferencedTablesInStatement(docWindow, relPos);

  let resolvedTable: string | null = null;
  let aliasName: string | null = null;
  let highlightColumn: string | null = null;

  if (ident.qualifier) {
    const mapped = aliases[ident.qualifier.toLowerCase()];
    resolvedTable = resolveTableInSchema(mapped ?? ident.qualifier);
    if (mapped) aliasName = ident.qualifier;
    highlightColumn = ident.word;
  } else {
    resolvedTable = resolveTableInSchema(ident.word);
    if (!resolvedTable) {
      const mapped = aliases[ident.word.toLowerCase()];
      if (mapped) {
        resolvedTable = resolveTableInSchema(mapped);
        aliasName = ident.word;
      }
    }
    if (!resolvedTable) {
      for (const tbl of tables) {
        const canon = resolveTableInSchema(tbl);
        if (!canon) continue;
        const cols = metadataIndex.value.columnsByTable.get(canon) ?? [];
        if (cols.some((c) => c.toLowerCase() === ident.word.toLowerCase())) {
          resolvedTable = canon;
          highlightColumn = ident.word;
          break;
        }
      }
    }
  }

  if (!resolvedTable) return false;

  const fkLookup = lookupForeignKeysForTable(resolvedTable);
  const colNames = metadataIndex.value.columnsByTable.get(resolvedTable) ?? [];
  const metaRows = props.columnMetaMap?.[resolvedTable] ?? [];
  const metaByLow = new Map<string, ColumnMeta>();
  for (const m of metaRows) metaByLow.set(m.name.toLowerCase(), m);

  const orderedNames = metaRows.length > 0 ? metaRows.map((m) => m.name) : colNames;
  const columns: QuickDocColumnRow[] = orderedNames.map((name) => {
    const m = metaByLow.get(name.toLowerCase());
    return {
      name,
      dataType: m?.dataType ?? '',
      nullable: m?.nullable ?? true,
      isPrimaryKey: m?.isPrimaryKey ?? false,
      fkTarget: fkLookup.get(name.toLowerCase()) ?? null,
      defaultValue: m?.defaultValue ?? null,
      comment: m?.comment ?? null,
    };
  });

  const pt = computePopupCoords(pos, 460, 320);
  intentionMenu.value.open = false;
  renameBar.value.open = false;
  quickDoc.value = {
    open: true,
    x: pt.x,
    y: pt.y,
    tableName: resolvedTable,
    aliasName,
    tableComment: props.tableCommentMap?.[resolvedTable]?.trim() ?? '',
    columns,
    highlightColumn,
  };
  void nextTick(() => {
    quickDocCardRef.value?.focus();
  });
  return true;
}

function insertQuickDocColumns() {
  if (!quickDoc.value.open || quickDoc.value.columns.length === 0) return;
  const prefix = quickDoc.value.aliasName ? `${quickDoc.value.aliasName}.` : '';
  const text = quickDoc.value.columns
    .map((c) => `${prefix}${formatCompletionIdentifier(c.name, props.engineKey, false)}`)
    .join(', ');
  insertText(text);
  quickDoc.value.open = false;
}

function toggleBookmark(): boolean {
  if (!view) return false;
  const ln = view.state.doc.lineAt(view.state.selection.main.head).number;
  toggleBookmarkAtLine(view, ln);
  return true;
}

function jumpNextBookmark(): boolean {
  if (!view) return false;
  const lines = view.state.field(bookmarksField, false) ?? [];
  if (lines.length === 0) return false;
  const curLine = view.state.doc.lineAt(view.state.selection.main.head).number;
  const next = lines.find((ln) => ln > curLine) ?? lines[0];
  jumpToLine(next);
  return true;
}

function jumpPrevBookmark(): boolean {
  if (!view) return false;
  const lines = view.state.field(bookmarksField, false) ?? [];
  if (lines.length === 0) return false;
  const curLine = view.state.doc.lineAt(view.state.selection.main.head).number;
  const prev = [...lines].reverse().find((ln) => ln < curLine) ?? lines[lines.length - 1];
  jumpToLine(prev);
  return true;
}

function getBookmarks(): number[] {
  if (!view) return [];
  return [...(view.state.field(bookmarksField, false) ?? [])];
}

function getDiagnostics(): SqlDiagnosticItem[] {
  return [...liveDiagnostics.value];
}

// ==================== Drag & Drop DB Object Receiver ====================
function isDbObjectTransfer(dt: DataTransfer | null): boolean {
  if (!dt) return false;
  return Array.from(dt.types ?? []).includes('application/x-pacer-db-object');
}

function handleShellDragEnter(ev: DragEvent) {
  if (!isDbObjectTransfer(ev.dataTransfer)) return;
  dragDepth += 1;
  isDbObjectDragging.value = true;
}

function handleShellDragOver(ev: DragEvent) {
  if (!isDbObjectTransfer(ev.dataTransfer)) return;
  ev.preventDefault();
  if (ev.dataTransfer) {
    ev.dataTransfer.dropEffect = 'copy';
  }
  isDbObjectDragging.value = true;
}

function handleShellDragLeave(ev: DragEvent) {
  if (!isDbObjectTransfer(ev.dataTransfer)) return;
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) {
    isDbObjectDragging.value = false;
  }
}

function handleShellDrop(ev: DragEvent) {
  dragDepth = 0;
  isDbObjectDragging.value = false;
  if (!view || effectiveReadOnly.value) return;
  const dt = ev.dataTransfer;
  if (!dt || !isDbObjectTransfer(dt)) return;

  ev.preventDefault();
  ev.stopPropagation();

  const rawJson = dt.getData('application/x-pacer-db-object');
  if (!rawJson) return;

  let payload: DbObjectDragPayload | null = null;
  try {
    payload = JSON.parse(rawJson) as DbObjectDragPayload;
  } catch {
    return;
  }
  if (!payload) return;

  const targetEngine = payload.engineKey || props.engineKey;
  const tableName = (payload.table || payload.tableName || '').trim();
  const singleCol = (payload.column || payload.columnName || '').trim();
  const multiCols = Array.isArray(payload.columns)
    ? payload.columns.map((c) => String(c).trim()).filter(Boolean)
    : [];

  let snippetText = '';
  let droppedKind = payload.kind || 'table';

  if (multiCols.length > 0) {
    droppedKind = 'columns';
    snippetText = multiCols
      .map((c) => formatCompletionIdentifier(c, targetEngine, false))
      .join(', ');
  } else if (payload.kind === 'column' && singleCol) {
    const colFmt = formatCompletionIdentifier(singleCol, targetEngine, false);
    if (ev.shiftKey && tableName) {
      snippetText = `${formatCompletionIdentifier(tableName, targetEngine, false)}.${colFmt}`;
    } else {
      snippetText = colFmt;
    }
  } else if (tableName) {
    droppedKind = 'table';
    const tblFmt = formatCompletionIdentifier(tableName, targetEngine, false);
    if (ev.shiftKey) {
      const limitClause = buildLimitClauseForEngine(targetEngine, props.maxRowsLimit ?? 100);
      snippetText = `SELECT * FROM ${tblFmt}${limitClause};`;
    } else {
      snippetText = tblFmt;
    }
  } else {
    const fallback = dt.getData('text/plain').trim();
    if (!fallback) return;
    snippetText = fallback;
  }

  const dropPos = view.posAtCoords({ x: ev.clientX, y: ev.clientY });
  const insertAt = dropPos !== null ? dropPos : view.state.selection.main.from;
  const replaceTo = dropPos !== null ? dropPos : view.state.selection.main.to;

  view.dispatch({
    changes: { from: insertAt, to: replaceTo, insert: snippetText },
    selection: { anchor: insertAt + snippetText.length },
  });
  view.focus();
  emit('object-dropped', { kind: droppedKind, text: snippetText });
}

// ==================== Large File Slice Loader ====================
function applySliceContentToView(content: string) {
  if (!view) return;
  const current = getDocString(view.state.doc);
  if (current === content) return;
  syncingFromProp = true;
  view.dispatch({
    changes: { from: 0, to: current.length, insert: content },
  });
  syncingFromProp = false;
  emitCursorTelemetry(view.state);
}

async function loadLargeFileSliceAt(offset: number) {
  const safeOffset = Math.max(0, offset);
  sliceLoading.value = true;
  sliceError.value = null;

  try {
    if (props.filePath && isNativeRuntime()) {
      const dto = await readLargeFileSlice(props.filePath, safeOffset, SLICE_CHUNK_BYTES);
      sliceOffsetBytes.value = dto.offsetBytes;
      sliceNextOffsetBytes.value = dto.nextOffsetBytes;
      sliceTotalBytes.value = dto.totalBytes;
      sliceEof.value = dto.eof;
      sliceText.value = dto.content;
      applySliceContentToView(dto.content);
      return;
    }
    // Pure in-memory slicing fallback
    const full = props.modelValue || '';
    const total = full.length;
    const end = Math.min(total, safeOffset + SLICE_CHUNK_BYTES);
    const chunk = full.slice(safeOffset, end);
    sliceOffsetBytes.value = safeOffset;
    sliceNextOffsetBytes.value = end;
    sliceTotalBytes.value = total;
    sliceEof.value = end >= total;
    sliceText.value = chunk;
    applySliceContentToView(chunk);
  } catch (err) {
    sliceError.value = err instanceof Error ? err.message : String(err);
    // Fallback to in-memory slice if native slice read fails
    const full = props.modelValue || '';
    const end = Math.min(full.length, safeOffset + SLICE_CHUNK_BYTES);
    sliceOffsetBytes.value = safeOffset;
    sliceNextOffsetBytes.value = end;
    sliceTotalBytes.value = full.length;
    sliceEof.value = end >= full.length;
    sliceText.value = full.slice(safeOffset, end);
    applySliceContentToView(sliceText.value);
  } finally {
    sliceLoading.value = false;
  }
}

function switchToFullEditMode() {
  largeFileForceFullEdit.value = true;
  sliceText.value = null;
  if (view) {
    applySliceContentToView(props.modelValue);
    view.dispatch({
      effects: readOnlyCompartment.reconfigure(EditorState.readOnly.of(Boolean(props.readOnly))),
    });
  }
}

onMounted(() => {
  if (!hostEl.value) return;

  const initialDoc = isLargeFileActive.value
    ? props.modelValue.slice(0, SLICE_CHUNK_BYTES)
    : props.modelValue;

  const state = EditorState.create({
    doc: initialDoc,
    extensions: [
      keymapCompartment.of(buildCustomKeymapExtension()),
      Prec.high(
        keymap.of([
          { key: 'Tab', run: tryHandleEditorTab },
          { key: 'Shift-Tab', run: tryHandleEditorShiftTab },
          { key: 'Mod-d', run: selectNextOccurrence },
          { key: 'Mod-i', run: () => triggerInlineAiRewrite() },
          { key: 'Alt-j', run: selectNextOccurrence },
          { key: 'Alt-Enter', run: () => openIntentionsMenu() },
          { key: 'Shift-F6', run: () => openRenameSymbol() },
          { key: 'Alt-F7', run: () => triggerFindUsages() },
          { key: 'Ctrl-p', run: () => showParameterInfo() },
          { key: 'Ctrl-q', run: () => showQuickDoc() },
          { key: 'Escape', run: () => handleEscapeInEditor() },
          { key: 'F11', run: () => toggleBookmark() },
          { key: 'Shift-F11', run: () => jumpNextBookmark() },
          { key: 'Alt-F11', run: () => jumpPrevBookmark() },
        ]),
      ),
      vimCompartment.of(buildVimExtension()),
      lineNumbers(),
      bookmarkGutter,
      runStatementGutter,
      highlightActiveLineGutter(),
      highlightSpecialChars(),
      history(),
      foldGutter(),
      drawSelection(),
      EditorState.allowMultipleSelections.of(true),
      rectangularSelection(),
      crosshairCursor(),
      indentOnInput(),
      bracketMatching(),
      closeBrackets(),
      autocompletion({
        activateOnTyping: true,
        maxRenderedOptions: 60,
      }),
      EditorState.languageData.of(() => [{ autocomplete: pacerSqlCompletionSource }]),
      highlightActiveLine(),
      highlightSelectionMatches(),
      keymap.of([
        ...closeBracketsKeymap,
        ...defaultKeymap,
        ...searchKeymap,
        ...historyKeymap,
        ...foldKeymap,
        ...completionKeymap,
        indentWithTab,
      ]),
      langCompartment.of(buildLanguageExtension()),
      themeCompartment.of(buildThemeExtension()),
      readOnlyCompartment.of(EditorState.readOnly.of(effectiveReadOnly.value)),
      markdownBlocksField,
      lensCompartment.of(buildMarkdownLensExtension()),
      fontCompartment.of(buildFontExtension()),
      wrapCompartment.of(buildWrapExtension()),
      insertStatementsField,
      sqlStatementsField,
      activeStatementFrameField,
      runScopeHighlightField,
      updateStatementsField,
      sqlDiagnosticsField,
      bookmarksField,
      insertHintsDecorationsPlugin,
      insertTooltipField,
      buildSqlHoverTooltipExtension(),
      ctrlClickGotoTableHandler,
      EditorView.updateListener.of((update) => {
        if (update.docChanged && !syncingFromProp && !isLargeFileActive.value) {
          const nextText = getDocString(update.state.doc);
          lastEmittedDoc = nextText;
          emit('update:modelValue', nextText);
          scheduleDiagnosticsRun(false);

          // Auto-open Ctrl+P parameter info when typing `,` or `(` inside a SQL function call
          let typedTrigger = false;
          update.changes.iterChanges((_fA, _tA, _fB, _tB, inserted) => {
            const s = inserted.toString();
            if (s === ',' || s === '(' || s === '()') typedTrigger = true;
          });
          if (typedTrigger) {
            refreshParameterInfo(true);
          } else if (paramInfoPopup.value.open) {
            refreshParameterInfo(false);
          }
        } else if (update.selectionSet && paramInfoPopup.value.open) {
          refreshParameterInfo(false);
        }
        if (update.docChanged || update.selectionSet) {
          emitCursorTelemetry(update.state);
        }
      }),
    ],
  });

  lastEmittedDoc = props.modelValue;
  view = new EditorView({
    state,
    parent: hostEl.value,
  });
  emitCursorTelemetry(state);
  if (isLargeFileActive.value) {
    void loadLargeFileSliceAt(0);
  } else {
    scheduleDiagnosticsRun(true);
  }
});

watch(
  () => props.modelValue,
  (next) => {
    if (!view) return;
    if (isLargeFileActive.value) {
      if (sliceText.value === null) {
        void loadLargeFileSliceAt(0);
      }
      return;
    }
    if (next === lastEmittedDoc) return;
    const current = getDocString(view.state.doc);
    lastEmittedDoc = next;
    if (next !== current) {
      syncingFromProp = true;
      view.dispatch({
        changes: { from: 0, to: current.length, insert: next },
      });
      syncingFromProp = false;
      emitCursorTelemetry(view.state);
      scheduleDiagnosticsRun(false);
    }
  },
);

watch(
  [() => props.filePath, () => props.totalBytes],
  () => {
    largeFileForceFullEdit.value = false;
    if (isLargeFileActive.value && view) {
      void loadLargeFileSliceAt(0);
    }
  },
);

watch(
  [() => props.fileKind, () => props.engineKey, () => props.schemaMap, () => props.columnMetaMap],
  () => {
    if (schemaReconfigureTimer !== null) {
      window.clearTimeout(schemaReconfigureTimer);
    }
    schemaReconfigureTimer = window.setTimeout(() => {
      schemaReconfigureTimer = null;
      if (!view) return;
      view.dispatch({
        effects: [
          langCompartment.reconfigure(buildLanguageExtension()),
          lensCompartment.reconfigure(buildMarkdownLensExtension()),
          recomputeInsertHintsEffect.of(undefined),
        ],
      });
      scheduleDiagnosticsRun(true);
      emitCursorTelemetry(view.state);
      if (view.hasFocus && !view.state.selection.main.empty) {
        const selected = view.state
          .sliceDoc(view.state.selection.main.from, view.state.selection.main.to)
          .trim();
        if (TABLE_PLACEHOLDER_RE.test(selected) || COLUMN_PLACEHOLDER_RE.test(selected)) {
          window.setTimeout(() => {
            if (view) startCompletion(view);
          }, 0);
        }
      }
    }, 150);
  },
);

watch(
  [() => props.insertHints, () => props.showInlayHints, () => props.errorDiagnostic],
  () => {
    if (!view) return;
    view.dispatch({
      effects: recomputeInsertHintsEffect.of(undefined),
    });
  },
);

watch(
  () => props.vimMode,
  () => {
    if (!view) return;
    view.dispatch({
      effects: vimCompartment.reconfigure(buildVimExtension()),
    });
  },
);

watch(
  () => props.diagnosticsEnabled,
  () => {
    scheduleDiagnosticsRun(true);
  },
);

watch(
  () => props.theme,
  () => {
    if (!view) return;
    view.dispatch({
      effects: themeCompartment.reconfigure(buildThemeExtension()),
    });
  },
);

watch(
  effectiveReadOnly,
  (ro) => {
    if (!view) return;
    view.dispatch({
      effects: readOnlyCompartment.reconfigure(EditorState.readOnly.of(Boolean(ro))),
    });
  },
);

watch(
  [() => props.runLabel, () => props.explainLabel, () => props.copyConsoleLabel],
  () => {
    if (!view) return;
    view.dispatch({
      effects: lensCompartment.reconfigure(buildMarkdownLensExtension()),
    });
  },
);

watch(
  () => ({ ...userKeymap.bindings }),
  () => {
    if (!view) return;
    view.dispatch({
      effects: keymapCompartment.reconfigure(buildCustomKeymapExtension()),
    });
  },
  { deep: true },
);

watch(
  () => props.fontSize,
  () => {
    if (!view) return;
    view.dispatch({
      effects: fontCompartment.reconfigure(buildFontExtension()),
    });
  },
);

watch(
  () => props.wordWrap,
  () => {
    if (!view) return;
    view.dispatch({
      effects: wrapCompartment.reconfigure(buildWrapExtension()),
    });
  },
);

function jumpToLine(lineNum: number) {
  if (!view) return;
  const clamped = Math.max(1, Math.min(lineNum, view.state.doc.lines));
  const line = view.state.doc.line(clamped);
  view.dispatch({
    selection: { anchor: line.from },
    effects: EditorView.scrollIntoView(line.from, { y: 'center' }),
  });
  view.focus();
}

function jumpToRange(from: number, to?: number) {
  if (!view) return;
  const docLen = view.state.doc.length;
  const clampedFrom = Math.max(0, Math.min(from, docLen));
  const clampedTo = to !== undefined ? Math.max(clampedFrom, Math.min(to, docLen)) : clampedFrom;
  view.dispatch({
    selection: { anchor: clampedFrom, head: clampedTo },
    effects: EditorView.scrollIntoView(clampedFrom, { y: 'center' }),
  });
  view.focus();
}

function insertText(snippet: string) {
  if (!view) return;
  const sel = view.state.selection.main;
  view.dispatch({
    changes: { from: sel.from, to: sel.to, insert: snippet },
    selection: { anchor: sel.from + snippet.length },
  });
  view.focus();
}

function focus() {
  view?.focus();
}

function replaceSelection(text: string) {
  if (!view) return;
  const sel = view.state.selection.main;
  view.dispatch({
    changes: { from: sel.from, to: sel.to, insert: text },
    selection: { anchor: sel.from, head: sel.from + text.length },
  });
  view.focus();
}

function expandTemplate(tpl: SqlLiveTemplate) {
  if (!view) return;
  const sel = view.state.selection.main;
  expandLiveTemplate(view, tpl, sel.from, sel.to);
}

function getStatements(): SqlStatementRange[] {
  if (!view) return [];
  return view.state.field(sqlStatementsField, false)?.statements ?? [];
}

function getSelectedText(): string {
  if (!view) return '';
  const sel = view.state.selection.main;
  return sel.empty ? '' : view.state.sliceDoc(sel.from, sel.to);
}

function replaceAll(text: string) {
  if (!view) return;
  const docLen = view.state.doc.length;
  view.dispatch({
    changes: { from: 0, to: docLen, insert: text },
    selection: { anchor: 0 },
  });
  view.focus();
}

function formatWithActiveProfile(overrideProfile?: SqlFormatterProfile): string {
  const profile = overrideProfile ?? loadSqlFormatterProfile();
  if (!view) {
    return formatSqlWithProfile(props.modelValue || '', profile);
  }
  const state = view.state;
  const sel = state.selection.main;
  const formatSelectionOnly = state.selection.ranges.length === 1 && !sel.empty;
  const sourceText = formatSelectionOnly
    ? state.sliceDoc(sel.from, sel.to)
    : getDocString(state.doc);
  const formatted = formatSqlWithProfile(sourceText, profile);
  if (!effectiveReadOnly.value && formatted !== sourceText) {
    if (formatSelectionOnly) {
      view.dispatch({
        changes: { from: sel.from, to: sel.to, insert: formatted },
        selection: { anchor: sel.from, head: sel.from + formatted.length },
      });
    } else {
      view.dispatch({
        changes: { from: 0, to: state.doc.length, insert: formatted },
        selection: { anchor: Math.min(sel.head, formatted.length) },
      });
    }
    view.focus();
  }
  return formatted;
}

function triggerAiAssistant(mode: 'text_to_sql' | 'fix_error' | 'optimize' = 'text_to_sql') {
  const sql = view ? getDocString(view.state.doc) : props.modelValue;
  emit('open-ai-assistant', { mode, sql, selectedSql: getSelectedText() });
}

function triggerInlineAiRewrite(): boolean {
  const sql = view ? getDocString(view.state.doc) : props.modelValue;
  emit('inline-ai-rewrite', { sql, selectedSql: getSelectedText() });
  return true;
}

defineExpose({
  jumpToLine,
  jumpToRange,
  insertText,
  focus,
  replaceSelection,
  replaceAll,
  formatWithActiveProfile,
  expandTemplate,
  getStatements,
  openIntentionsMenu,
  openRenameSymbol,
  openRunScopeChooser,
  showParameterInfo,
  triggerFindUsages,
  showQuickDoc,
  toggleBookmark,
  jumpNextBookmark,
  jumpPrevBookmark,
  getBookmarks,
  getDiagnostics,
  getSelectedText,
  triggerAiAssistant,
  closeAllPopups,
});

onBeforeUnmount(() => {
  if (schemaReconfigureTimer !== null) {
    window.clearTimeout(schemaReconfigureTimer);
    schemaReconfigureTimer = null;
  }
  if (diagnosticsTimer !== null) {
    window.clearTimeout(diagnosticsTimer);
    diagnosticsTimer = null;
  }
  cachedDocRef = null;
  cachedDocText = '';
  view?.destroy();
  view = null;
});
</script>

<template>
  <div
    ref="shellEl"
    class="cm-editor-shell"
    :class="{ 'is-drop-active': isDbObjectDragging }"
    @dragenter="handleShellDragEnter"
    @dragover="handleShellDragOver"
    @dragleave="handleShellDragLeave"
    @drop="handleShellDrop"
    @mousedown="handleShellMousedown"
  >
    <!-- Large File Read-Only Slice Viewer Banner -->
    <div v-if="isLargeFileActive" class="ce-large-slice-bar" role="status">
      <div class="ce-slice-info">
        <span class="ce-slice-badge">大文件分片只读模式</span>
        <span class="ce-slice-range">
          当前片段：{{ formatSizeShort(sliceOffsetBytes) }} – {{ formatSizeShort(sliceNextOffsetBytes) }}
          / 共 {{ formatSizeShort(sliceTotalBytes || effectiveTotalBytes) }}
        </span>
        <span v-if="sliceError" class="ce-slice-err">{{ sliceError }}</span>
      </div>
      <div class="ce-slice-actions">
        <button
          type="button"
          class="ce-slice-btn"
          :disabled="sliceLoading || sliceOffsetBytes <= 0"
          @click="loadLargeFileSliceAt(Math.max(0, sliceOffsetBytes - SLICE_CHUNK_BYTES))"
        >
          上一片
        </button>
        <button
          type="button"
          class="ce-slice-btn"
          :disabled="sliceLoading || sliceEof"
          @click="loadLargeFileSliceAt(sliceNextOffsetBytes)"
        >
          下一片
        </button>
        <button
          type="button"
          class="ce-slice-btn is-accent"
          title="加载完整内容进入编辑模式（超大脚本可能影响流畅度）"
          @click="switchToFullEditMode"
        >
          切换完整编辑
        </button>
      </div>
    </div>

    <!-- Primary Editor Mount Host -->
    <div ref="hostEl" class="cm-host" />

    <!-- Drag-and-Drop DB Object Overlay Hint -->
    <div v-if="isDbObjectDragging" class="ce-drop-banner">
      释放以插入数据库对象 · 按住 Shift 拖入表名自动生成 SELECT 语句
    </div>

    <!-- Alt+Enter Intention Actions Floating Menu -->
    <div
      v-if="intentionMenu.open"
      ref="intentionMenuRef"
      class="ce-intention-menu"
      :style="{ left: `${intentionMenu.x}px`, top: `${intentionMenu.y}px` }"
      tabindex="-1"
      role="menu"
      aria-label="SQL 意图修复与重构菜单"
      @keydown="handleIntentionKeydown"
    >
      <div class="ce-popup-head">
        <span>意图修复与快速重构</span>
        <span class="ce-kbd">Alt+Enter</span>
      </div>
      <div v-if="intentionMenu.actions.length === 0" class="ce-popup-empty">
        当前光标位置暂无可执行的自动修复或重构建议
      </div>
      <button
        v-for="(act, idx) in intentionMenu.actions"
        :key="act.id"
        type="button"
        role="menuitem"
        class="ce-intention-item"
        :class="{ active: idx === intentionMenu.activeIdx }"
        @mouseenter="intentionMenu.activeIdx = idx"
        @click="executeIntentionAction(act)"
      >
        <div class="ce-intention-row">
          <span class="ce-intention-title">{{ act.title }}</span>
          <span v-if="act.badge" class="ce-intention-badge">{{ act.badge }}</span>
        </div>
        <div class="ce-intention-desc">{{ act.description }}</div>
      </button>
      <div class="ce-intention-footer">
        <button
          type="button"
          class="ce-intention-foot-btn"
          @click="handleIntentionFormat"
        >
          按当前规范格式化 SQL
        </button>
        <button
          type="button"
          class="ce-intention-foot-btn is-accent"
          @click="handleIntentionOpenFormatterProfile"
        >
          SQL 格式化规范…
        </button>
      </div>
    </div>

    <!-- Nested Subquery / CTE Smart Execution Scope Chooser -->
    <div
      v-if="runScopeMenu.open"
      ref="runScopeMenuRef"
      class="ce-run-scope-menu"
      :style="{ left: `${runScopeMenu.x}px`, top: `${runScopeMenu.y}px` }"
      tabindex="-1"
      role="menu"
      aria-label="选择要执行的语句范围"
      @keydown="handleRunScopeKeydown"
    >
      <div class="ce-popup-head is-emerald">
        <span>选择要执行的语句范围</span>
        <span class="ce-kbd">↑↓ / Enter / Esc</span>
      </div>
      <button
        v-for="(cand, idx) in runScopeMenu.candidates"
        :key="cand.id"
        type="button"
        role="menuitem"
        class="ce-scope-item"
        :class="{ active: idx === runScopeMenu.activeIdx }"
        @mouseenter="previewRunScopeCandidate(idx)"
        @click="executeRunScopeCandidate(cand)"
      >
        <div class="ce-scope-row">
          <span class="ce-scope-index">{{ idx + 1 }}</span>
          <span class="ce-scope-label">{{ cand.label }}</span>
          <span class="ce-scope-kind">
            {{
              cand.kind === 'inner_subquery'
                ? '子查询'
                : cand.kind === 'cte_body'
                  ? 'CTE'
                  : cand.kind === 'top_statement'
                    ? '当前语句'
                    : '整脚本'
            }}
          </span>
        </div>
        <div class="ce-scope-preview">{{ cand.preview }}</div>
      </button>
    </div>

    <!-- Gutter Run Triangle Rich Context Menu -->
    <div
      v-if="gutterRunMenu.open && gutterRunMenu.stmt"
      ref="gutterRunMenuRef"
      class="ce-gutter-run-menu"
      :style="{ left: `${gutterRunMenu.x}px`, top: `${gutterRunMenu.y}px` }"
      tabindex="-1"
      role="menu"
      aria-label="语句执行菜单"
      @keydown="handleGutterRunKeydown"
    >
      <div class="ce-popup-head">
        <span>语句快捷操作 (L{{ gutterRunMenu.stmt.startLine }})</span>
        <span class="ce-kbd">Esc</span>
      </div>
      <button
        type="button"
        role="menuitem"
        class="ce-gutter-item"
        :class="{ active: gutterRunMenu.activeIdx === 0 }"
        @mouseenter="gutterRunMenu.activeIdx = 0"
        @click="executeGutterRunAction('run')"
      >
        <span class="ce-gutter-icon is-run">▶</span>
        <span class="ce-gutter-label">执行语句</span>
        <span class="ce-kbd">Ctrl+Enter</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="ce-gutter-item"
        :class="{ active: gutterRunMenu.activeIdx === 1 }"
        @mouseenter="gutterRunMenu.activeIdx = 1"
        @click="executeGutterRunAction('run-pinned')"
      >
        <span class="ce-gutter-icon">📌</span>
        <span class="ce-gutter-label">在新固定结果页执行</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="ce-gutter-item"
        :class="{ active: gutterRunMenu.activeIdx === 2 }"
        @mouseenter="gutterRunMenu.activeIdx = 2"
        @click="executeGutterRunAction('visual-explain')"
      >
        <span class="ce-gutter-icon">⚡</span>
        <span class="ce-gutter-label">图形化执行计划</span>
      </button>
      <button
        type="button"
        role="menuitem"
        class="ce-gutter-item"
        :class="{ active: gutterRunMenu.activeIdx === 3 }"
        @mouseenter="gutterRunMenu.activeIdx = 3"
        @click="executeGutterRunAction('find-usages')"
      >
        <span class="ce-gutter-icon">🔎</span>
        <span class="ce-gutter-label">查找数据库引用</span>
        <span class="ce-kbd">Alt+F7</span>
      </button>
    </div>

    <!-- Ctrl+P SQL Function Parameter Signature Info Popup -->
    <div
      v-if="paramInfoPopup.open && paramInfoPopup.info"
      class="ce-param-info-card"
      :style="{ left: `${paramInfoPopup.x}px`, top: `${paramInfoPopup.y}px` }"
      role="status"
      aria-label="函数参数签名信息"
    >
      <div class="ce-param-sig-line">
        <span class="ce-param-fn-name">{{ paramInfoPopup.info.signature.name }}</span>
        <span class="ce-param-paren">(</span>
        <template v-for="(p, pIdx) in paramInfoPopup.info.signature.params" :key="`${p.name}-${pIdx}`">
          <span v-if="pIdx > 0" class="ce-param-comma">, </span>
          <span
            class="ce-param-token"
            :class="{ 'is-active-param': pIdx === paramInfoPopup.info.displayParamIndex }"
          >
            {{ p.optional ? `[${p.name}]` : p.name }}<span v-if="p.type" class="ce-param-type">: {{ p.type }}</span>
          </span>
        </template>
        <span class="ce-param-paren">)</span>
        <span class="ce-param-ret">→ {{ paramInfoPopup.info.signature.returnType }}</span>
        <button
          type="button"
          class="ce-param-close"
          aria-label="关闭参数提示"
          @click="closeParamInfoPopup"
        >
          ×
        </button>
      </div>
      <div class="ce-param-desc-line">
        <span
          v-if="paramInfoPopup.info.signature.params[paramInfoPopup.info.displayParamIndex]?.description"
          class="ce-param-active-desc"
        >
          当前参数：{{ paramInfoPopup.info.signature.params[paramInfoPopup.info.displayParamIndex]?.description }}
        </span>
        <span class="ce-param-summary">{{ paramInfoPopup.info.signature.summary }}</span>
      </div>
      <div v-if="paramInfoPopup.info.signature.example" class="ce-param-example">
        示例：<code>{{ paramInfoPopup.info.signature.example }}</code>
      </div>
    </div>

    <!-- Modal Vim Mode Status Indicator -->
    <div
      v-if="props.vimMode && activeVimMode"
      class="ce-vim-badge"
      :class="`is-${activeVimMode.toLowerCase().replace(/\s+/g, '-')}`"
      role="status"
      aria-label="Vim 编辑模式状态"
    >
      -- {{ activeVimMode }} --
    </div>

    <!-- Shift+F6 Inline Rename Symbol Floating Bar -->
    <div
      v-if="renameBar.open && renameBar.context"
      class="ce-rename-bar"
      :style="{ left: `${renameBar.x}px`, top: `${renameBar.y}px` }"
      role="dialog"
      aria-label="重构重命名"
    >
      <div class="ce-popup-head">
        <span>
          重命名{{ renameBar.context.kind === 'cte' ? ' CTE' : '表别名' }}
          （{{ renameBar.context.occurrences.length }} 处同步修改）
        </span>
        <span class="ce-kbd">Shift+F6</span>
      </div>
      <div class="ce-rename-row">
        <input
          ref="renameInputRef"
          v-model="renameBar.draft"
          class="ce-rename-input"
          placeholder="输入新名称..."
          @input="renameBar.error = ''"
          @keydown.enter.prevent="confirmRenameSymbol"
          @keydown.esc.prevent="closeRenameBar"
        />
        <button type="button" class="ce-mini-btn primary" @click="confirmRenameSymbol">应用</button>
        <button type="button" class="ce-mini-btn" @click="closeRenameBar">
          取消
        </button>
      </div>
      <div v-if="renameBar.error" class="ce-rename-err">{{ renameBar.error }}</div>
    </div>

    <!-- Ctrl+Q Quick Documentation Floating Card -->
    <div
      v-if="quickDoc.open"
      ref="quickDocCardRef"
      tabindex="-1"
      class="ce-quickdoc-card"
      :style="{ left: `${quickDoc.x}px`, top: `${quickDoc.y}px` }"
      role="dialog"
      aria-label="数据表快速文档"
      @keydown.esc.prevent="closeQuickDoc"
    >
      <div class="ce-qd-header">
        <div class="ce-qd-title-group">
          <span class="ce-qd-badge">表结构</span>
          <span class="ce-qd-name">{{ quickDoc.tableName }}</span>
          <span v-if="quickDoc.aliasName" class="ce-qd-alias">AS {{ quickDoc.aliasName }}</span>
          <span class="ce-qd-count">{{ quickDoc.columns.length }} 列</span>
        </div>
        <button
          type="button"
          class="ce-qd-close"
          aria-label="关闭文档卡"
          @click="closeQuickDoc"
        >
          ×
        </button>
      </div>
      <div v-if="quickDoc.tableComment" class="ce-qd-comment">{{ quickDoc.tableComment }}</div>
      <div class="ce-qd-cols">
        <table class="ce-qd-table">
          <thead>
            <tr>
              <th>字段名</th>
              <th>类型</th>
              <th>键 / 约束</th>
              <th>注释</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="col in quickDoc.columns"
              :key="col.name"
              :class="{
                'is-highlight':
                  quickDoc.highlightColumn &&
                  col.name.toLowerCase() === quickDoc.highlightColumn.toLowerCase(),
              }"
            >
              <td class="ce-qd-col-name">{{ col.name }}</td>
              <td class="ce-qd-col-type">{{ col.dataType || '-' }}</td>
              <td class="ce-qd-col-keys">
                <span v-if="col.isPrimaryKey" class="ce-key-pill pk">PK</span>
                <span v-if="col.fkTarget" class="ce-key-pill fk" :title="`外键引用 ${col.fkTarget}`">
                  FK → {{ col.fkTarget }}
                </span>
                <span v-if="!col.nullable" class="ce-key-pill nn">NOT NULL</span>
              </td>
              <td class="ce-qd-col-cmt" :title="col.comment || ''">{{ col.comment || '' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="ce-qd-footer">
        <span class="ce-qd-tip">Ctrl+Q 快捷文档 · Esc 关闭</span>
        <div class="ce-qd-actions">
          <button type="button" class="ce-mini-btn" @click="insertQuickDocColumns">
            插入全字段
          </button>
          <button
            type="button"
            class="ce-mini-btn primary"
            @click="handleQuickDocGotoTable"
          >
            定位表结构
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.cm-editor-shell {
  position: relative;
  flex: 1;
  min-width: 0;
  min-height: 0;
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.cm-editor-shell.is-drop-active {
  box-shadow: inset 0 0 0 2px var(--accent);
}

.ce-large-slice-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 5px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--test-bg);
  color: var(--text-primary);
  font-size: 11.5px;
}

.ce-slice-info,
.ce-slice-actions {
  display: flex;
  align-items: center;
  gap: 7px;
}

.ce-slice-badge {
  padding: 1px 7px;
  border-radius: 4px;
  background: var(--test);
  color: #ffffff;
  font-weight: 600;
  font-size: 11px;
}

.ce-slice-range {
  font-family: var(--font-mono);
  color: var(--text-secondary);
}

.ce-slice-err {
  color: var(--prod);
}

.ce-slice-btn {
  height: 24px;
  padding: 0 9px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-popup, var(--bg-island));
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}

.ce-slice-btn.is-accent {
  border-color: var(--accent);
  color: var(--accent);
}

.ce-slice-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.ce-drop-banner {
  position: absolute;
  bottom: 12px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 40;
  padding: 6px 14px;
  border-radius: 999px;
  background: var(--accent);
  color: #ffffff;
  font-size: 12px;
  font-weight: 500;
  box-shadow: var(--shadow-popup);
  pointer-events: none;
}

.ce-intention-menu,
.ce-rename-bar,
.ce-quickdoc-card {
  position: absolute;
  z-index: 55;
  border-radius: 8px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-popup);
  color: var(--text-primary);
  overflow: hidden;
}

.ce-intention-menu {
  width: min(390px, calc(100% - 24px));
  max-height: 290px;
  overflow-y: auto;
}

.ce-popup-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 10px;
  background: var(--bg-raised, var(--bg-chrome));
  border-bottom: 1px solid var(--border);
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.ce-kbd {
  font-family: var(--font-mono);
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.ce-popup-empty {
  padding: 12px;
  font-size: 12px;
  color: var(--text-secondary);
}

.ce-intention-item {
  width: 100%;
  border: none;
  border-bottom: 1px solid var(--border-subtle, var(--border));
  background: transparent;
  padding: 7px 10px;
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 2px;
  color: var(--text-primary);
}

.ce-intention-item:last-child {
  border-bottom: none;
}

.ce-intention-item.active,
.ce-intention-item:hover {
  background: var(--accent-soft);
}

.ce-intention-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.ce-intention-title {
  font-size: 12px;
  font-weight: 600;
}

.ce-intention-badge {
  flex-shrink: 0;
  font-size: 10px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--accent);
  font-weight: 600;
}

.ce-intention-desc {
  font-size: 11px;
  color: var(--text-secondary);
}

.ce-intention-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 8px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.ce-intention-foot-btn {
  height: 24px;
  padding: 0 8px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 11px;
  cursor: pointer;
}

.ce-intention-foot-btn:hover {
  background: var(--bg-hover);
}

.ce-intention-foot-btn.is-accent {
  border-color: var(--accent);
  color: var(--accent);
}

.ce-rename-bar {
  width: min(340px, calc(100% - 24px));
}

.ce-rename-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
}

.ce-rename-input {
  flex: 1;
  min-width: 0;
  height: 28px;
  padding: 0 8px;
  border-radius: 5px;
  border: 1px solid var(--accent);
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12px;
}

.ce-rename-err {
  padding: 0 10px 8px;
  font-size: 11px;
  color: var(--prod);
}

.ce-mini-btn {
  height: 26px;
  padding: 0 9px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}

.ce-mini-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.ce-quickdoc-card {
  width: min(520px, calc(100% - 24px));
  max-height: 360px;
  display: flex;
  flex-direction: column;
}

.ce-qd-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  background: var(--bg-raised, var(--bg-chrome));
  border-bottom: 1px solid var(--border);
}

.ce-qd-title-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.ce-qd-badge {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.ce-qd-name {
  font-family: var(--font-mono);
  font-size: 12.5px;
  font-weight: 700;
}

.ce-qd-alias {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
}

.ce-qd-count {
  font-size: 11px;
  color: var(--text-secondary);
}

.ce-qd-close {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 16px;
  cursor: pointer;
}

.ce-qd-comment {
  padding: 6px 10px;
  font-size: 11.5px;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border-subtle, var(--border));
}

.ce-qd-cols {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.ce-qd-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
}

.ce-qd-table th {
  position: sticky;
  top: 0;
  background: var(--bg-raised);
  text-align: left;
  padding: 4px 8px;
  font-weight: 600;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border);
}

.ce-qd-table td {
  padding: 4px 8px;
  border-bottom: 1px solid var(--border-subtle, var(--border));
  vertical-align: top;
}

.ce-qd-table tr.is-highlight {
  background: var(--accent-soft);
}

.ce-qd-col-name,
.ce-qd-col-type {
  font-family: var(--font-mono);
  white-space: nowrap;
}

.ce-qd-col-type {
  color: var(--text-secondary);
}

.ce-qd-col-keys {
  white-space: nowrap;
}

.ce-key-pill {
  display: inline-block;
  margin-right: 3px;
  padding: 0 4px;
  border-radius: 3px;
  font-size: 10px;
  font-weight: 600;
  font-family: var(--font-mono);
}

.ce-key-pill.pk {
  background: var(--test-bg);
  color: var(--test);
}

.ce-key-pill.fk {
  background: var(--accent-soft);
  color: var(--accent);
}

.ce-key-pill.nn {
  background: var(--bg-control);
  color: var(--text-secondary);
}

.ce-qd-col-cmt {
  color: var(--text-secondary);
  max-width: 170px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ce-qd-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 10px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised);
}

.ce-qd-tip {
  font-size: 11px;
  color: var(--text-secondary);
}

.ce-qd-actions {
  display: flex;
  gap: 6px;
}

/* Inline Diagnostic Squiggles & Bookmark Gutter Decorations */
:deep(.cm-sql-diag-error) {
  text-decoration: underline wavy var(--prod, #e66c75);
  text-underline-offset: 2px;
  background: color-mix(in srgb, var(--prod, #e66c75) 12%, transparent);
  border-radius: 2px;
}

:deep(.cm-sql-diag-warning) {
  text-decoration: underline wavy var(--test, #e5a93c);
  text-underline-offset: 2px;
  background: color-mix(in srgb, var(--test, #e5a93c) 10%, transparent);
  border-radius: 2px;
}

:deep(.cm-sql-diag-info) {
  text-decoration: underline dotted var(--accent, #3871e1);
  text-underline-offset: 3px;
}

:deep(.cm-bookmark-gutter) {
  width: 15px;
  cursor: pointer;
  text-align: center;
}

:deep(.cm-bookmark-spacer) {
  visibility: hidden;
  font-size: 10px;
}

:deep(.cm-bookmark-marker) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  padding: 0;
  border: none;
  background: transparent;
  color: var(--test, #e5a93c);
  font-size: 11px;
  line-height: 1;
  cursor: pointer;
}

:deep(.cm-sql-hover-badge.is-diag-error) {
  background: var(--prod-bg);
  color: var(--prod);
}

:deep(.cm-sql-hover-badge.is-diag-warning) {
  background: var(--test-bg);
  color: var(--test);
}

:deep(.cm-sql-hover-badge.is-diag-info) {
  background: var(--accent-soft);
  color: var(--accent);
}

/* ==================== DataGrip Pro Overlays & Editor Decorations ==================== */
.ce-run-scope-menu,
.ce-gutter-run-menu,
.ce-param-info-card {
  position: absolute;
  z-index: 58;
  border-radius: 8px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-popup);
  color: var(--text-primary);
  overflow: hidden;
}

.ce-run-scope-menu {
  width: min(440px, calc(100% - 24px));
  max-height: 290px;
  overflow-y: auto;
  border-color: rgba(16, 185, 129, 0.55);
}

.ce-popup-head.is-emerald {
  background: rgba(16, 185, 129, 0.12);
  color: #059669;
  border-bottom-color: rgba(16, 185, 129, 0.28);
}

.ce-scope-item {
  width: 100%;
  border: none;
  border-bottom: 1px solid var(--border-subtle, var(--border));
  background: transparent;
  padding: 7px 10px;
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
  color: var(--text-primary);
}

.ce-scope-item:last-child {
  border-bottom: none;
}

.ce-scope-item.active,
.ce-scope-item:hover {
  background: rgba(16, 185, 129, 0.14);
}

.ce-scope-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.ce-scope-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 4px;
  background: rgba(16, 185, 129, 0.18);
  color: #059669;
  font-family: var(--font-mono);
  font-size: 10.5px;
  font-weight: 700;
  flex-shrink: 0;
}

.ce-scope-label {
  font-size: 12px;
  font-weight: 600;
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ce-scope-kind {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-weight: 600;
  flex-shrink: 0;
}

.ce-scope-preview {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  padding-left: 23px;
}

.ce-gutter-run-menu {
  width: 242px;
}

.ce-gutter-item {
  width: 100%;
  border: none;
  border-bottom: 1px solid var(--border-subtle, var(--border));
  background: transparent;
  padding: 7px 10px;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--text-primary);
  text-align: left;
  cursor: pointer;
}

.ce-gutter-item:last-child {
  border-bottom: none;
}

.ce-gutter-item.active,
.ce-gutter-item:hover {
  background: var(--accent-soft);
}

.ce-gutter-icon {
  width: 15px;
  text-align: center;
  font-size: 11.5px;
  flex-shrink: 0;
}

.ce-gutter-icon.is-run {
  color: #10b981;
}

.ce-gutter-label {
  flex: 1;
  min-width: 0;
}

.ce-param-info-card {
  max-width: min(560px, calc(100% - 24px));
  padding: 7px 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  z-index: 60;
}

.ce-param-sig-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 1px;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.45;
}

.ce-param-fn-name {
  font-weight: 700;
  color: var(--accent, #3871e1);
}

.ce-param-paren,
.ce-param-comma {
  color: var(--text-secondary);
}

.ce-param-token {
  padding: 0 3px;
  border-radius: 3px;
  color: var(--text-primary);
}

.ce-param-token.is-active-param {
  font-weight: 700;
  background: var(--accent-soft);
  color: var(--accent, #3871e1);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--accent, #3871e1) 35%, transparent);
}

.ce-param-type {
  font-size: 10.5px;
  color: var(--text-secondary);
  font-weight: 400;
}

.ce-param-ret {
  margin-left: 8px;
  font-size: 10.5px;
  color: var(--text-secondary);
}

.ce-param-close {
  margin-left: auto;
  padding: 0 4px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 14px;
  line-height: 1;
  cursor: pointer;
}

.ce-param-desc-line {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 10px;
  font-size: 11px;
  color: var(--text-secondary);
}

.ce-param-active-desc {
  color: var(--text-primary);
  font-weight: 500;
}

.ce-param-example {
  font-size: 10.5px;
  color: var(--text-secondary);
}

.ce-param-example code {
  font-family: var(--font-mono);
  padding: 1px 4px;
  border-radius: 3px;
  background: var(--bg-control);
  color: var(--text-primary);
}

.ce-vim-badge {
  position: absolute;
  right: 12px;
  bottom: 8px;
  z-index: 42;
  padding: 2px 8px;
  border-radius: 4px;
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.04em;
  background: var(--accent);
  color: #ffffff;
  pointer-events: none;
  opacity: 0.9;
}

.ce-vim-badge.is-insert {
  background: #10b981;
}

.ce-vim-badge.is-visual,
.ce-vim-badge.is-visual-line {
  background: #d97706;
}

/* Active statement real-time visual bounding box */
:deep(.cm-active-stmt-line) {
  box-shadow: inset 2px 0 0 rgba(53, 116, 240, 0.45);
  background: rgba(53, 116, 240, 0.032);
}

:deep(.cm-active-stmt-line.is-multi-stmt) {
  box-shadow: inset 3px 0 0 rgba(53, 116, 240, 0.62);
  background: rgba(53, 116, 240, 0.048);
}

:deep(.cm-active-stmt-first) {
  border-top: 1px solid rgba(53, 116, 240, 0.14);
}

:deep(.cm-active-stmt-last) {
  border-bottom: 1px solid rgba(53, 116, 240, 0.14);
}

/* Emerald live preview range highlight for execution scope chooser */
:deep(.cm-run-scope-line) {
  box-shadow: inset 3px 0 0 #10b981;
  background: rgba(16, 185, 129, 0.09) !important;
}

:deep(.cm-run-scope-line.is-first) {
  border-top: 1px solid rgba(16, 185, 129, 0.55);
}

:deep(.cm-run-scope-line.is-last) {
  border-bottom: 1px solid rgba(16, 185, 129, 0.55);
}

:deep(.cm-run-scope-highlight) {
  background: rgba(16, 185, 129, 0.18);
  outline: 1px solid rgba(16, 185, 129, 0.65);
  border-radius: 2px;
}

/* Read-only gray micro-capsule for INSERT VALUES inlay parameter hints */
:deep(.cm-insert-col-hint) {
  display: inline-block;
  margin-right: 4px;
  padding: 0 5px;
  border-radius: 4px;
  background: rgba(127, 136, 153, 0.16);
  color: var(--text-secondary, #6b7280);
  font-family: var(--font-mono);
  font-size: 0.84em;
  line-height: 1.35;
  user-select: none;
  vertical-align: baseline;
  cursor: pointer;
}
</style>
