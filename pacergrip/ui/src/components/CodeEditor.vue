<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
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
  type PluginValue,
  type Tooltip,
  ViewPlugin,
  type ViewUpdate,
  WidgetType,
  drawSelection,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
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
  toggleLineComment,
} from '@codemirror/commands';
import {
  LanguageDescription,
  bracketMatching,
  defaultHighlightStyle,
  foldGutter,
  foldKeymap,
  indentOnInput,
  syntaxHighlighting,
} from '@codemirror/language';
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
import { extractMarkdownSqlBlocksLocal } from '../utils/sqlTools';
import {
  MAX_FULL_PARSE_CHARS,
  findActiveInsertPair,
  getPairedJumpRange,
  parseInsertStatements,
  type ActiveInsertPair,
  type InsertStatementInfo,
} from '../utils/insertHints';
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
  maxRowsLimit?: number | null;
  runLabel?: string;
  explainLabel?: string;
  copyConsoleLabel?: string;
}>();

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void;
  (e: 'cursor-change', telemetry: EditorCursorTelemetry): void;
  (e: 'run-shortcut', all: boolean): void;
  (e: 'explain-shortcut'): void;
  (e: 'save-shortcut'): void;
  (e: 'format-shortcut'): void;
  (e: 'run-md-block', block: MarkdownSqlBlock): void;
  (e: 'explain-md-block', block: MarkdownSqlBlock): void;
  (e: 'open-md-block-console', block: MarkdownSqlBlock): void;
  (e: 'ensure-schema-loaded'): void;
  (e: 'table-picked', tableName: string): void;
}>();

const userKeymap = useKeymap();
const liveTemplates = useLiveTemplates();
const hostEl = ref<HTMLDivElement | null>(null);
let view: EditorView | null = null;
let syncingFromProp = false;
let lastEmittedDoc = props.modelValue;
let schemaReconfigureTimer: number | null = null;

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
    expBtn.textContent = `⚡ ${this.explainLabel}`;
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
    const text = state.doc.toString();
    const blocks = extractMarkdownSqlBlocksLocal(text);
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
      if (tr.docChanged) {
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
  if (!columnName || !props.columnMetaMap) return null;
  const map = props.columnMetaMap;
  const candidates = schemaName ? [`${schemaName}.${tableName}`, tableName] : [tableName];
  let cols: ColumnMeta[] | undefined;
  for (const cand of candidates) {
    if (map[cand]?.length) {
      cols = map[cand];
      break;
    }
  }
  if (!cols) {
    const lowTable = tableName.toLowerCase();
    const lowQual = schemaName ? `${schemaName}.${tableName}`.toLowerCase() : null;
    for (const [k, v] of Object.entries(map)) {
      const lk = k.toLowerCase();
      if (lk === lowTable || (lowQual && lk === lowQual)) {
        cols = v;
        break;
      }
    }
  }
  if (!cols || cols.length === 0) return null;
  const lowCol = columnName.toLowerCase();
  return cols.find((c) => c.name.toLowerCase() === lowCol) ?? null;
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

function parseInsertForState(state: EditorState): InsertStatementInfo[] {
  const docLen = state.doc.length;
  if (docLen === 0) {
    parsedInsertWindowFrom = 0;
    parsedInsertWindowTo = 0;
    return [];
  }

  if (docLen <= MAX_FULL_PARSE_CHARS) {
    parsedInsertWindowFrom = 0;
    parsedInsertWindowTo = docLen;
    return parseInsertStatements(state.doc.toString(), {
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
  const stmts = state.field(insertStatementsField, false);
  if (!stmts || stmts.length === 0) return Decoration.none;

  const sel = state.selection.main;
  const activePair = findActiveInsertPair(stmts, sel.from, sel.to);
  const showInlineHints = props.insertHints !== false;

  const entries: Array<{ from: number; to: number; side: number; deco: Decoration }> = [];
  const docLen = state.doc.length;

  // 1. Inline column-name pills before each value inside visible viewport ranges
  if (showInlineHints) {
    const visible = editorView.visibleRanges;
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

  // 2. Paired column <-> value highlighting (DataGrip style: works regardless of inline hint toggle)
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

  const stmts = state.field(insertStatementsField, false);
  if (!stmts || stmts.length === 0) return null;

  const pair = findActiveInsertPair(stmts, sel.from, sel.to);
  if (!pair) return null;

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

function buildThemeExtension() {
  if (props.theme === 'dark') {
    return [
      oneDark,
      EditorView.theme(
        {
          '&': { backgroundColor: '#1E1F22', color: '#DFE1E5' },
          '.cm-gutters': {
            backgroundColor: '#1E1F22',
            color: '#6F737A',
            borderRight: '1px solid #323438',
          },
          '.cm-activeLine': { backgroundColor: 'rgba(255,255,255,0.035)' },
          '.cm-activeLineGutter': { backgroundColor: '#2B2D30', color: '#DFE1E5' },
          '&.cm-focused .cm-selectionBackground, ::selection': {
            backgroundColor: '#2E436E',
          },
        },
        { dark: true },
      ),
    ];
  }
  if (props.theme === 'eyecare') {
    return [
      syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
      EditorView.theme(
        {
          '&': { backgroundColor: '#CCE8CF', color: '#1C2B20' },
          '.cm-content': { caretColor: '#1C2B20' },
          '.cm-cursor, .cm-dropCursor': { borderLeftColor: '#1C2B20' },
          '.cm-gutters': {
            backgroundColor: '#C0DFC3',
            color: '#58725E',
            borderRight: '1px solid #A9CCA9',
          },
          '.cm-activeLine': { backgroundColor: 'rgba(34,122,82,0.085)' },
          '.cm-activeLineGutter': { backgroundColor: '#B4D6B8', color: '#1C2B20' },
          '&.cm-focused .cm-selectionBackground, ::selection': {
            backgroundColor: '#98CCA4',
          },
          '.cm-panels': { backgroundColor: '#C0DFC3', color: '#1C2B20' },
          '.cm-tooltip': {
            backgroundColor: '#D7EFD9',
            border: '1px solid #9FC4A4',
            color: '#1C2B20',
          },
        },
        { dark: false },
      ),
    ];
  }
  return [
    syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
    EditorView.theme(
      {
        '&': { backgroundColor: '#FFFFFF', color: '#181A1F' },
        '.cm-gutters': {
          backgroundColor: '#F7F8FA',
          color: '#818594',
          borderRight: '1px solid #E7E9EE',
        },
        '.cm-activeLine': { backgroundColor: 'rgba(53,116,240,0.055)' },
        '.cm-activeLineGutter': { backgroundColor: '#EBEEF5', color: '#181A1F' },
        '&.cm-focused .cm-selectionBackground, ::selection': {
          backgroundColor: '#D4E2FF',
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
  });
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
  add(b.duplicateLine, copyLineDown);
  add(b.deleteLine, deleteLine);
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
  const lineNum = state.doc.lineAt(pos).number;
  const blocks = extractMarkdownSqlBlocksLocal(state.doc.toString());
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
  if (!meta) return { detail: `${table} 字段` };
  const head = [meta.dataType, meta.isPrimaryKey ? 'PK' : ''].filter(Boolean).join(' · ');
  const comment = meta.comment?.trim() ?? '';
  const shortComment = comment.length > 24 ? `${comment.slice(0, 23)}…` : comment;
  const detail = [shortComment, head || `${table} 字段`].filter(Boolean).join('  ');
  const infoLines = [
    `${table}.${col}`,
    `类型: ${meta.dataType || '-'}${meta.isPrimaryKey ? '（主键）' : ''}${meta.nullable ? '' : ' · NOT NULL'}`,
  ];
  if (meta.defaultValue !== null && meta.defaultValue !== undefined && meta.defaultValue !== '') {
    infoLines.push(`默认值: ${meta.defaultValue}`);
  }
  if (comment) infoLines.push(`注释: ${comment}`);
  return { detail, info: infoLines.join('\n') };
}

function buildTableCompletions(schema: Record<string, string[]>, boostBase = 90): Completion[] {
  return Object.keys(schema).map((tblName, idx) => {
    const colCount = schema[tblName]?.length ?? 0;
    const tblComment = props.tableCommentMap?.[tblName]?.trim() ?? '';
    const shortTblComment = tblComment.length > 24 ? `${tblComment.slice(0, 23)}…` : tblComment;
    const baseDetail = colCount > 0 ? `数据表 · ${colCount} 列` : '当前库数据表';
    return {
      label: tblName,
      detail: shortTblComment ? `${shortTblComment}  ${baseDetail}` : baseDetail,
      info: tblComment ? `${tblName}\n注释: ${tblComment}` : undefined,
      type: 'class',
      boost: Math.max(10, boostBase - Math.min(idx, 20) * 0.1),
      apply: (v, completion, from, to) =>
        applyIdentifierCompletion(v, completion, from, to, tblName, true),
    };
  });
}

function buildColumnCompletionsForTables(
  schema: Record<string, string[]>,
  preferredTables: string[],
  boostBase = 85,
): Completion[] {
  const seen = new Set<string>();
  const options: Completion[] = [];
  const schemaEntries = Object.entries(schema);
  const findColsFor = (tblQuery: string) => {
    const exact = schema[tblQuery];
    if (exact) return { table: tblQuery, cols: exact };
    const low = tblQuery.toLowerCase();
    const match = schemaEntries.find(([k]) => k.toLowerCase() === low);
    return match ? { table: match[0], cols: match[1] } : null;
  };

  for (const tbl of preferredTables) {
    const resolved = findColsFor(tbl);
    if (!resolved) continue;
    for (const col of resolved.cols) {
      const key = `${resolved.table}.${col}`;
      if (seen.has(key)) continue;
      seen.add(key);
      const d = columnCompletionDetail(resolved.table, col);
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
    for (const [tblName, cols] of schemaEntries) {
      for (const col of cols) {
        if (seen.has(`${tblName}.${col}`)) continue;
        seen.add(`${tblName}.${col}`);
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
      }
    }
  }
  return options;
}

function pacerSqlCompletionSource(context: CompletionContext): CompletionResult | null {
  if (!isCursorInSqlContext(context.state, context.pos)) return null;
  const schema = props.schemaMap ?? {};
  const tableNames = Object.keys(schema);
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
        options: buildTableCompletions(schema, 85),
        validFor: /^[`"']?[A-Za-z0-9_$]*$/,
      };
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
      lensCompartment.of(buildMarkdownLensExtension()),
      fontCompartment.of(buildFontExtension()),
      wrapCompartment.of(buildWrapExtension()),
      insertStatementsField,
      insertHintsDecorationsPlugin,
      insertTooltipField,
      EditorView.updateListener.of((update) => {
        if (update.docChanged && !syncingFromProp) {
          const nextText = update.state.doc.toString();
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
    const current = view.state.doc.toString();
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
  () => props.insertHints,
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

defineExpose({ jumpToLine, jumpToRange, insertText, focus, replaceSelection, expandTemplate });

onBeforeUnmount(() => {
  if (schemaReconfigureTimer !== null) {
    window.clearTimeout(schemaReconfigureTimer);
    schemaReconfigureTimer = null;
  }
  view?.destroy();
  view = null;
});
</script>

<template>
  <div ref="hostEl" class="cm-host" />
</template>
