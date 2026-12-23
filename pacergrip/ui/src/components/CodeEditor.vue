<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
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
  drawSelection,
  gutter,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
  hoverTooltip,
  keymap,
  lineNumbers,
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
import { highlightSelectionMatches, openSearchPanel, searchKeymap } from '@codemirror/search';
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

import type { ColumnMeta, MarkdownSqlBlock } from '../api/ipc';
import { useI18n } from '../i18n';
import { extractMarkdownSqlBlocksLocal } from '../utils/sqlTools';
import {
  MAX_FULL_PARSE_CHARS,
  findActiveInsertPair,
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
  buildLimitClauseForEngine,
  extractReferencedTablesInStatement,
  formatCompletionIdentifier,
  formatTemplatePreview,
  normalizeLiveTemplate,
  resolveLiveTemplateForContext,
  useLiveTemplates,
  type SqlLiveTemplate,
} from '../utils/liveTemplates';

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
}

const recomputeInsertHintsEffect = StateEffect.define<void>();

const props = defineProps<{
  modelValue: string;
  fileKind: string;
  engineKey: string;
  theme: 'dark' | 'light' | 'eyecare';
  readOnly?: boolean;
  fontSize?: number;
  wordWrap?: boolean;
  insertHints?: boolean;
  schemaMap?: Record<string, string[]>;
  columnMetaMap?: Record<string, ColumnMeta[]>;
  tableCommentMap?: Record<string, string>;
  errorDiagnostic?: SqlErrorDiagnostic | null;
  maxRowsLimit?: number | null;
  runLabel?: string;
  explainLabel?: string;
  copyConsoleLabel?: string;
}>();

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void;
  (e: 'cursor-change', telemetry: EditorCursorTelemetry): void;
  (e: 'run-shortcut', all: boolean): void;
  (e: 'run-statement', payload: { sql: string; from: number; to: number }): void;
  (e: 'goto-table', tableName: string): void;
  (e: 'explain-shortcut'): void;
  (e: 'save-shortcut'): void;
  (e: 'format-shortcut'): void;
  (e: 'run-md-block', block: MarkdownSqlBlock): void;
  (e: 'explain-md-block', block: MarkdownSqlBlock): void;
  (e: 'open-md-block-console', block: MarkdownSqlBlock): void;
  (e: 'ensure-schema-loaded'): void;
  (e: 'table-picked', tableName: string): void;
}>();

const { t } = useI18n();
const userKeymap = useKeymap();
const liveTemplates = useLiveTemplates();
const hostEl = ref<HTMLDivElement | null>(null);
let view: EditorView | null = null;
let syncingFromProp = false;
let lastEmittedDoc = props.modelValue;
let schemaReconfigureTimer: number | null = null;
let cachedDocRef: EditorState['doc'] | null = null;
let cachedDocText = '';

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
    btn.title = `执行此 SQL 语句 (L${this.stmt.startLine}${this.stmt.endLine > this.stmt.startLine ? `-${this.stmt.endLine}` : ''})`;
    btn.addEventListener('mousedown', (ev) => {
      ev.preventDefault();
      ev.stopPropagation();
      const clamped = Math.max(0, Math.min(this.stmt.from, editorView.state.doc.length));
      editorView.dispatch({ selection: { anchor: clamped } });
      emit('run-statement', {
        sql: this.stmt.sql,
        from: this.stmt.from,
        to: this.stmt.to,
      });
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

    let resolved = resolveTableInSchema(ident.word);
    if (!resolved) {
      const { aliases } = extractReferencedTablesInStatement(docWindow, relPos);
      resolved = resolveTableInSchema(aliases[ident.word.toLowerCase()]);
    }
    if (!resolved) return false;

    ev.preventDefault();
    emit('goto-table', resolved);
    return true;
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
  const sqlStmtsState = state.field(sqlStatementsField, false);
  const sqlStmts = sqlStmtsState?.statements ?? [];

  const sel = state.selection.main;
  const activePair = stmts.length > 0 ? findActiveInsertPair(stmts, sel.from, sel.to) : null;
  const activeUpdatePair =
    !activePair && updateStmts.length > 0 ? findActiveUpdatePair(updateStmts, sel.from, sel.to) : null;
  const showInlineHints = props.insertHints !== false;

  const entries: Array<{ from: number; to: number; side: number; deco: Decoration }> = [];
  const docLen = state.doc.length;
  const visible = editorView.visibleRanges;

  // 0a. Active SQL statement line highlight (when document contains 2+ statements so Ctrl+Enter scope is unmistakable)
  if (sqlStmts.length >= 2) {
    const activeStmt = sqlStmtsState?.activeStmt ?? null;
    if (activeStmt) {
      const sLine = Math.max(1, Math.min(activeStmt.startLine, state.doc.lines));
      const eLine = Math.max(sLine, Math.min(activeStmt.endLine, state.doc.lines));
      for (let ln = sLine; ln <= eLine; ln += 1) {
        const lineInfo = state.doc.line(ln);
        let inVis = false;
        for (const vr of visible) {
          if (lineInfo.to >= vr.from && lineInfo.from <= vr.to) {
            inVis = true;
            break;
          }
        }
        if (!inVis) continue;
        entries.push({
          from: lineInfo.from,
          to: lineInfo.from,
          side: -1000,
          deco: Decoration.line({ class: 'cm-active-stmt-line' }),
        });
      }
    }
  }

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

  // 1. Inline column-name pills before each value inside visible viewport ranges
  if (showInlineHints && stmts.length > 0) {
    for (const stmt of stmts) {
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

          const rawLabel = val.columnName ?? `⚠ #${val.index + 1}`;
          const label = rawLabel.length > 28 ? `${rawLabel.slice(0, 27)}…` : rawLabel;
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
        tr.effects.some((e) => e.is(recomputeInsertHintsEffect)),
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
    emit('run-shortcut', false);
    return true;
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

  // 2. Qualified `alias.` or `table.` column completion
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
      if (colOpts.length > 0) {
        return {
          from: context.pos - typedCol.length,
          options: colOpts,
          validFor: /^[A-Za-z0-9_$]*$/,
        };
      }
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

  // 1. Live Template abbreviation right before cursor (`sel` + Tab -> expands template + opens table picker)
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

onMounted(() => {
  if (!hostEl.value) return;

  const state = EditorState.create({
    doc: props.modelValue,
    extensions: [
      keymapCompartment.of(buildCustomKeymapExtension()),
      Prec.high(
        keymap.of([
          { key: 'Tab', run: tryHandleEditorTab },
          { key: 'Shift-Tab', run: tryHandleEditorShiftTab },
        ]),
      ),
      lineNumbers(),
      runStatementGutter,
      highlightActiveLineGutter(),
      highlightSpecialChars(),
      history(),
      foldGutter(),
      drawSelection(),
      EditorState.allowMultipleSelections.of(true),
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
      readOnlyCompartment.of(EditorState.readOnly.of(Boolean(props.readOnly))),
      markdownBlocksField,
      lensCompartment.of(buildMarkdownLensExtension()),
      fontCompartment.of(buildFontExtension()),
      wrapCompartment.of(buildWrapExtension()),
      insertStatementsField,
      sqlStatementsField,
      updateStatementsField,
      insertHintsDecorationsPlugin,
      insertTooltipField,
      buildSqlHoverTooltipExtension(),
      ctrlClickGotoTableHandler,
      EditorView.updateListener.of((update) => {
        if (update.docChanged && !syncingFromProp) {
          const nextText = getDocString(update.state.doc);
          lastEmittedDoc = nextText;
          emit('update:modelValue', nextText);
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
});

watch(
  () => props.modelValue,
  (next) => {
    if (!view) return;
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
  [() => props.insertHints, () => props.errorDiagnostic],
  () => {
    if (!view) return;
    view.dispatch({
      effects: recomputeInsertHintsEffect.of(undefined),
    });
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
  () => props.readOnly,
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

defineExpose({ jumpToLine, jumpToRange, insertText, focus, replaceSelection, expandTemplate, getStatements });

onBeforeUnmount(() => {
  if (schemaReconfigureTimer !== null) {
    window.clearTimeout(schemaReconfigureTimer);
    schemaReconfigureTimer = null;
  }
  cachedDocRef = null;
  cachedDocText = '';
  view?.destroy();
  view = null;
});
</script>

<template>
  <div ref="hostEl" class="cm-host" />
</template>
