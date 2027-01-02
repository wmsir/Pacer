<template>
  <div
    class="pacer-monaco-sql-editor"
    :class="{ 'is-dark': isDark, 'is-readonly': readOnly }"
    :style="{ height: height || '180px' }"
  >
    <div ref="hostRef" class="pacer-monaco-host"></div>
    <div v-if="placeholder && !modelValue" class="pacer-monaco-placeholder">
      {{ placeholder }}
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { monaco } from '../utils/monacoSql'
import {
  attachSqlCompletionToModel,
  extractCurrentSqlStatement,
  type WebTableMeta,
} from '../utils/monacoSqlCompletion'
import {
  findActiveInsertPair,
  parseInsertStatements,
  type InsertStatementInfo,
} from '../utils/insertHints'
import { expandWebPostfixAtOffset } from '../utils/webSqlIntel'
import { expandPostfixSql } from '../utils/omniFlagshipTools'

const props = withDefaults(
  defineProps<{
    modelValue: string
    height?: string
    readOnly?: boolean
    placeholder?: string
    instanceId?: string | number | null
    dbName?: string | null
    tables?: WebTableMeta[]
    enableInsertHints?: boolean
  }>(),
  {
    height: '180px',
    readOnly: false,
    placeholder: '',
    instanceId: null,
    dbName: null,
    tables: () => [],
    enableInsertHints: true,
  },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'run-sql', payload: { sql: string; isSelection: boolean }): void
  (e: 'inline-ai', payload: { sql: string; isSelection: boolean }): void
  (e: 'cursor-change', payload: { lineNumber: number; column: number }): void
  (e: 'open-outline'): void
  (e: 'quick-doc', symbol: string): void
}>()

const hostRef = ref<HTMLElement | null>(null)
const isDark = ref(false)
let editor: monaco.editor.IStandaloneCodeEditor | null = null
let completionDisposable: monaco.IDisposable | null = null
let inlayDisposable: monaco.IDisposable | null = null
let pairDecorations: monaco.editor.IEditorDecorationsCollection | null = null
let parsedInserts: InsertStatementInfo[] = []
let themeObserver: MutationObserver | null = null
let syncingFromProp = false
let lastEmittedValue = props.modelValue || ''
let insertRefreshTimer: ReturnType<typeof setTimeout> | null = null
const MAX_PAIRED_HIGHLIGHT_DECOS = 200
const inlayEmitter = new monaco.Emitter<void>()

let themesRegistered = false
const ensureThemes = () => {
  if (themesRegistered) return
  themesRegistered = true
  monaco.editor.defineTheme('pacer-sql-light', {
    base: 'vs',
    inherit: true,
    rules: [
      { token: 'keyword', foreground: '0284c7', fontStyle: 'bold' },
      { token: 'comment', foreground: '64748b', fontStyle: 'italic' },
      { token: 'string', foreground: '059669' },
      { token: 'number', foreground: 'd97706' },
    ],
    colors: {
      'editor.background': '#ffffff',
      'editor.lineHighlightBackground': '#f1f5f9',
      'editorLineNumber.foreground': '#94a3b8',
      'editorLineNumber.activeForeground': '#0284c7',
      'editorGutter.background': '#f8fafc',
      'editorInlayHint.background': '#eceef2',
      'editorInlayHint.foreground': '#64748b',
      'editorInlayHint.parameterBackground': '#eceef2',
      'editorInlayHint.parameterForeground': '#64748b',
    },
  })
  monaco.editor.defineTheme('pacer-sql-dark', {
    base: 'vs-dark',
    inherit: true,
    rules: [
      { token: 'keyword', foreground: '38bdf8', fontStyle: 'bold' },
      { token: 'comment', foreground: '94a3b8', fontStyle: 'italic' },
      { token: 'string', foreground: '34d399' },
      { token: 'number', foreground: 'fbbf24' },
    ],
    colors: {
      'editor.background': '#0f172a',
      'editor.lineHighlightBackground': '#1e293b',
      'editorLineNumber.foreground': '#475569',
      'editorLineNumber.activeForeground': '#38bdf8',
      'editorGutter.background': '#0b0f19',
      'editorInlayHint.background': '#273247',
      'editorInlayHint.foreground': '#94a3b8',
      'editorInlayHint.parameterBackground': '#273247',
      'editorInlayHint.parameterForeground': '#94a3b8',
    },
  })
}

const syncTheme = () => {
  const dark =
    document.documentElement.classList.contains('dark') ||
    (document.documentElement.getAttribute('data-theme') === 'dark')
  isDark.value = dark
  monaco.editor.setTheme(dark ? 'pacer-sql-dark' : 'pacer-sql-light')
}

const refreshInsertDecorations = () => {
  if (!editor || !props.enableInsertHints) {
    pairDecorations?.set([])
    return
  }
  const model = editor.getModel()
  const sel = editor.getSelection()
  if (!model || !sel || parsedInserts.length === 0) {
    pairDecorations?.set([])
    return
  }
  const fromOffset = model.getOffsetAt(sel.getStartPosition())
  const toOffset = model.getOffsetAt(sel.getEndPosition())
  const pair = findActiveInsertPair(parsedInserts, fromOffset, toOffset)
  if (!pair) {
    pairDecorations?.set([])
    return
  }
  const decos: monaco.editor.IModelDeltaDecoration[] = []
  if (pair.activeSide === 'value' && pair.columnSpan) {
    const s = model.getPositionAt(pair.columnSpan.from)
    const e = model.getPositionAt(pair.columnSpan.to)
    decos.push({
      range: new monaco.Range(s.lineNumber, s.column, e.lineNumber, e.column),
      options: { inlineClassName: 'monaco-insert-pair-highlight' },
    })
  } else if (pair.activeSide === 'column') {
    for (const mv of pair.matchingValues) {
      if (decos.length >= MAX_PAIRED_HIGHLIGHT_DECOS) break
      if (mv.empty || mv.to <= mv.from) continue
      const s = model.getPositionAt(mv.from)
      const e = model.getPositionAt(mv.to)
      decos.push({
        range: new monaco.Range(s.lineNumber, s.column, e.lineNumber, e.column),
        options: { inlineClassName: 'monaco-insert-pair-highlight' },
      })
    }
  }
  pairDecorations?.set(decos)
}

const refreshInserts = (text: string) => {
  if (insertRefreshTimer) {
    clearTimeout(insertRefreshTimer)
    insertRefreshTimer = null
  }
  if (!props.enableInsertHints) return
  parsedInserts = parseInsertStatements(text)
  inlayEmitter.fire()
  refreshInsertDecorations()
}

const scheduleRefreshInserts = (text: string) => {
  if (!props.enableInsertHints) return
  if (insertRefreshTimer) clearTimeout(insertRefreshTimer)
  insertRefreshTimer = setTimeout(() => {
    insertRefreshTimer = null
    refreshInserts(text)
  }, 160)
}

const getSelectedOrCurrentStatement = (): { sql: string; isSelection: boolean } => {
  if (!editor) return { sql: (props.modelValue || '').trim(), isSelection: false }
  const model = editor.getModel()
  const sel = editor.getSelection()
  if (model && sel && !sel.isEmpty()) {
    const selected = model.getValueInRange(sel).trim()
    if (selected) return { sql: selected, isSelection: true }
  }
  const full = editor.getValue() || ''
  if (model && sel) {
    const offset = model.getOffsetAt(sel.getStartPosition())
    const stmt = extractCurrentSqlStatement(full, offset)
    if (stmt) return { sql: stmt, isSelection: false }
  }
  return { sql: full.trim(), isSelection: false }
}

const getCursorOffset = (): number => {
  if (!editor) return (props.modelValue || '').length
  const model = editor.getModel()
  const pos = editor.getPosition()
  if (!model || !pos) return (props.modelValue || '').length
  return model.getOffsetAt(pos)
}

const getSelectedText = (): string => {
  if (!editor) return ''
  const model = editor.getModel()
  const sel = editor.getSelection()
  if (!model || !sel || sel.isEmpty()) return ''
  return model.getValueInRange(sel).trim()
}

const expandPostfixAtCursor = (): { expanded: boolean; label?: string } => {
  if (!editor || props.readOnly) return { expanded: false }
  const model = editor.getModel()
  if (!model) return { expanded: false }
  const offset = getCursorOffset()
  const fullText = model.getValue()
  const knownTables = (props.tables || []).map((t) => t.tableName).filter(Boolean)
  const omniHit = expandPostfixSql(fullText, offset, { knownTables })
  if (omniHit) {
    const startPos = model.getPositionAt(omniHit.replacedFrom)
    const endPos = model.getPositionAt(omniHit.replacedTo)
    editor.executeEdits('pacer-postfix', [
      {
        range: new monaco.Range(startPos.lineNumber, startPos.column, endPos.lineNumber, endPos.column),
        text: omniHit.expanded,
        forceMoveMarkers: true
      }
    ])
    const nextPos = model.getPositionAt(omniHit.cursorOffset)
    editor.setPosition(nextPos)
    editor.focus()
    return { expanded: true, label: omniHit.label }
  }
  const hit = expandWebPostfixAtOffset(fullText, offset)
  if (!hit) return { expanded: false }
  const startPos = model.getPositionAt(hit.replacedFrom)
  const endPos = model.getPositionAt(hit.replacedTo)
  editor.executeEdits('pacer-postfix', [
    {
      range: new monaco.Range(startPos.lineNumber, startPos.column, endPos.lineNumber, endPos.column),
      text: hit.expandedSnippet,
      forceMoveMarkers: true
    }
  ])
  const nextPos = model.getPositionAt(hit.newCursorOffset)
  editor.setPosition(nextPos)
  editor.focus()
  return { expanded: true, label: hit.template.label }
}

const getCursorPosition = (): { lineNumber: number; column: number } => {
  const pos = editor?.getPosition()
  return { lineNumber: pos?.lineNumber ?? 1, column: pos?.column ?? 1 }
}

const replaceSelectionOrAll = (nextSql: string, replaceSelectionOnly = false) => {
  if (!editor || props.readOnly) return
  const model = editor.getModel()
  if (!model) return
  const sel = editor.getSelection()
  if (replaceSelectionOnly && sel && !sel.isEmpty()) {
    editor.executeEdits('pacer-inline-ai', [
      {
        range: sel,
        text: nextSql,
        forceMoveMarkers: true
      }
    ])
  } else {
    editor.executeEdits('pacer-inline-ai', [
      {
        range: model.getFullModelRange(),
        text: nextSql,
        forceMoveMarkers: true
      }
    ])
  }
  editor.focus()
}

const jumpToLine = (lineNumber: number) => {
  if (!editor) return
  const safeLine = Math.max(1, lineNumber)
  editor.revealLineInCenter(safeLine)
  editor.setPosition({ lineNumber: safeLine, column: 1 })
  editor.focus()
}

const getWordAtCursor = (): string => {
  if (!editor) return ''
  const model = editor.getModel()
  const pos = editor.getPosition()
  if (!model || !pos) return ''
  const word = model.getWordAtPosition(pos)
  return word?.word || ''
}

const focus = () => editor?.focus()
const layout = () => editor?.layout()

defineExpose({
  getSelectedOrCurrentStatement,
  getCursorOffset,
  getCursorPosition,
  getSelectedText,
  replaceSelectionOrAll,
  expandPostfixAtCursor,
  jumpToLine,
  getWordAtCursor,
  focus,
  layout
})

onMounted(() => {
  ensureThemes()
  nextTick(() => {
    if (!hostRef.value) return
    editor = monaco.editor.create(hostRef.value, {
      value: props.modelValue || '',
      language: 'sql',
      theme: 'pacer-sql-light',
      readOnly: Boolean(props.readOnly),
      automaticLayout: true,
      fontSize: 13,
      lineNumbers: 'on',
      fontFamily: "'JetBrains Mono', 'Fira Code', Consolas, monospace",
      minimap: { enabled: false },
      scrollBeyondLastLine: false,
      tabSize: 2,
      wordWrap: 'on',
      folding: true,
      lineDecorationsWidth: 8,
      renderLineHighlight: 'all',
      suggestOnTriggerCharacters: true,
      quickSuggestions: { other: true, comments: false, strings: false },
      inlayHints: {
        enabled: props.enableInsertHints ? 'on' : 'off',
        fontSize: 11.5,
        padding: true,
      },
    })

    syncTheme()
    themeObserver = new MutationObserver(() => syncTheme())
    themeObserver.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ['class', 'data-theme'],
    })

    const model = editor.getModel()
    if (model) {
      completionDisposable = attachSqlCompletionToModel(model, {
        getInstanceId: () => props.instanceId,
        getDbName: () => props.dbName,
        getTablesOverride: () => props.tables,
      })
    }

    pairDecorations = editor.createDecorationsCollection()

    if (props.enableInsertHints) {
      inlayDisposable = monaco.languages.registerInlayHintsProvider(['sql', 'mysql', 'pgsql'], {
        onDidChangeInlayHints: inlayEmitter.event,
        provideInlayHints(m, range) {
          if (!props.enableInsertHints || m !== editor?.getModel()) {
            return { hints: [], dispose: () => {} }
          }
          const hints: monaco.languages.InlayHint[] = []
          const rangeStart = m.getOffsetAt(range.getStartPosition())
          const rangeEnd = m.getOffsetAt(range.getEndPosition())
          for (const stmt of parsedInserts) {
            if (stmt.to < rangeStart || stmt.from > rangeEnd) continue
            for (const row of stmt.rows) {
              if (row.to < rangeStart || row.from > rangeEnd) continue
              for (const val of row.values) {
                if (val.empty || val.from < rangeStart || val.from > rangeEnd) continue
                if (!val.columnName && !val.isOverflow) continue
                hints.push({
                  position: m.getPositionAt(val.from),
                  label: val.columnName ?? `⚠ #${val.index + 1}`,
                  kind: monaco.languages.InlayHintKind.Parameter,
                  paddingRight: true,
                })
              }
            }
          }
          return { hints, dispose: () => {} }
        },
      })
    }

    // Ctrl/Cmd + Enter -> run selected SQL or current statement
    editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.Enter, () => {
      emit('run-sql', getSelectedOrCurrentStatement())
    })

    // Ctrl/Cmd + I -> open inline AI rewrite diff bar
    editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyI, () => {
      emit('inline-ai', getSelectedOrCurrentStatement())
    })

    // Ctrl/Cmd + Period -> instant DataGrip-style postfix SQL expansion (.sel/.cnt/.nn/.null/.in/.join/.grp/.ord)
    editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.Period, () => {
      expandPostfixAtCursor()
    })

    // Alt + 7 -> SQL AST Structure Outline & Single-CTE Runner
    editor.addCommand(monaco.KeyMod.Alt | monaco.KeyCode.Digit7, () => {
      emit('open-outline')
    })

    // Ctrl/Cmd + Q -> Quick Object Doc Popup
    editor.addCommand(monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyQ, () => {
      emit('quick-doc', getWordAtCursor())
    })

    editor.onDidChangeModelContent(() => {
      if (syncingFromProp) return
      const val = editor?.getValue() || ''
      lastEmittedValue = val
      emit('update:modelValue', val)
      scheduleRefreshInserts(val)
    })

    editor.onDidChangeCursorSelection(() => {
      refreshInsertDecorations()
      const pos = editor?.getPosition()
      if (pos) {
        emit('cursor-change', { lineNumber: pos.lineNumber, column: pos.column })
      }
    })

    refreshInserts(props.modelValue || '')
  })
})

watch(
  () => props.modelValue,
  (next) => {
    const normalized = next || ''
    if (normalized === lastEmittedValue) return
    if (editor && editor.getValue() !== normalized) {
      lastEmittedValue = normalized
      syncingFromProp = true
      try {
        editor.setValue(normalized)
      } finally {
        syncingFromProp = false
      }
      refreshInserts(normalized)
    } else {
      lastEmittedValue = normalized
    }
  },
)

watch(
  () => props.readOnly,
  (ro) => {
    editor?.updateOptions({ readOnly: Boolean(ro) })
  },
)

onBeforeUnmount(() => {
  if (insertRefreshTimer) {
    clearTimeout(insertRefreshTimer)
    insertRefreshTimer = null
  }
  themeObserver?.disconnect()
  themeObserver = null
  completionDisposable?.dispose()
  completionDisposable = null
  inlayDisposable?.dispose()
  inlayDisposable = null
  inlayEmitter.dispose()
  if (editor) {
    editor.dispose()
    editor = null
  }
})
</script>

<style scoped>
.pacer-monaco-sql-editor {
  position: relative;
  width: 100%;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  overflow: hidden;
  background: var(--c-surface);
}

.pacer-monaco-sql-editor.is-dark {
  border-color: var(--c-ink-bg-2);
  background: #0f172a;
}

.pacer-monaco-host {
  width: 100%;
  height: 100%;
}

.pacer-monaco-placeholder {
  position: absolute;
  top: 6px;
  left: 52px;
  right: 16px;
  pointer-events: none;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 12.5px;
  color: var(--c-text-4);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

:deep(.monaco-insert-pair-highlight) {
  background: rgba(147, 102, 245, 0.2);
  box-shadow: inset 0 0 0 1px rgba(124, 58, 237, 0.36);
  border-radius: 3px;
}

.is-dark :deep(.monaco-insert-pair-highlight) {
  background: rgba(139, 92, 246, 0.3);
  box-shadow: inset 0 0 0 1px rgba(167, 139, 250, 0.5);
}
</style>
