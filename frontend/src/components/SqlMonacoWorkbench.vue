<template>
  <div class="sql-monaco-workbench" :class="{ 'is-fullscreen': isFullscreen, 'is-dark': isDarkTheme }">
    <!-- 工具栏头部 -->
    <div class="workbench-toolbar">
      <div class="toolbar-left">
        <el-radio-group v-model="editorThemeMode" size="small" @change="handleThemeChange">
          <el-radio-button value="auto">跟随系统</el-radio-button>
          <el-radio-button value="light">浅色模式</el-radio-button>
          <el-radio-button value="dark">深色模式</el-radio-button>
        </el-radio-group>

        <el-divider direction="vertical" />

        <el-button size="small" type="primary" plain :icon="MagicStick" :disabled="disabled" @click="handleFormatSql">
          规范化 SQL (大写/分号)
        </el-button>
        <el-button size="small" type="success" plain :icon="DocumentAdd" :disabled="disabled" @click="handleInsertSafetyAnnotation">
          插入安全注释 (-- 1)
        </el-button>
        <el-button size="small" type="warning" plain :icon="View" @click="diffDialogVisible = true">
          并排对比 (原 SQL / 改后 SQL)
        </el-button>
        <el-button
          size="small"
          :type="showInsertHints ? 'primary' : 'default'"
          :plain="showInsertHints"
          @click="toggleInsertHints"
        >
          {{ showInsertHints ? 'INSERT 列提示: 开' : 'INSERT 列提示: 关' }}
        </el-button>
      </div>

      <div class="toolbar-right">
        <!-- 风险计数徽标 -->
        <div class="risk-badge-group">
          <el-tag v-if="riskSummary.high > 0" size="small" type="danger" effect="dark" class="risk-pill">
            高危 {{ riskSummary.high }}
          </el-tag>
          <el-tag v-if="riskSummary.medium > 0" size="small" type="warning" effect="dark" class="risk-pill">
            中危 {{ riskSummary.medium }}
          </el-tag>
          <el-tag v-if="riskSummary.low > 0" size="small" type="info" effect="plain" class="risk-pill">
            建议 {{ riskSummary.low }}
          </el-tag>
          <el-tag v-if="riskSummary.total === 0 && hasSqlContent" size="small" type="success" effect="light" class="risk-pill">
            语法审核安全
          </el-tag>
        </div>

        <el-divider direction="vertical" />

        <el-button
          size="small"
          :type="isFullscreen ? 'warning' : 'default'"
          :icon="isFullscreen ? ScaleToOriginal : FullScreen"
          @click="toggleFullscreen"
        >
          {{ isFullscreen ? '还原 (Esc)' : '全屏' }}
        </el-button>
      </div>
    </div>

    <!-- 编辑器与右侧诊断主体分栏 -->
    <div
      class="workbench-main"
      :class="{ 'is-fill-height': !isFullscreen && height === '100%' }"
      :style="!isFullscreen && height && height !== '100%' ? { height } : undefined"
    >
      <!-- 左侧 Monaco Editor 容器 -->
      <div class="editor-col">
        <div ref="editorContainerRef" class="monaco-host-container"></div>
        <div v-if="placeholder && liveCharCount === 0" class="workbench-placeholder">
          {{ placeholder }}
        </div>
      </div>

      <!-- 右侧 风险诊断与修改建议面板 -->
      <div class="diagnostics-col" :class="{ 'collapsed': isPanelCollapsed }">
        <div class="panel-header">
          <div class="panel-title-wrap">
            <span class="panel-title">风险诊断与修改建议</span>
            <span class="panel-count" v-if="riskItems.length > 0">({{ riskItems.length }})</span>
          </div>
          <div class="panel-actions">
            <el-button size="small" link @click="isPanelCollapsed = !isPanelCollapsed">
              {{ isPanelCollapsed ? '展开 →' : '收起 ✕' }}
            </el-button>
          </div>
        </div>

        <div v-if="!isPanelCollapsed" class="panel-body">
          <!-- 风险级别过滤 -->
          <div class="filter-row" v-if="riskItems.length > 0">
            <el-radio-group v-model="filterRiskLevel" size="small">
              <el-radio-button value="ALL">全部 ({{ riskItems.length }})</el-radio-button>
              <el-radio-button value="HIGH" v-if="riskSummary.high > 0">高危</el-radio-button>
              <el-radio-button value="MEDIUM" v-if="riskSummary.medium > 0">中危</el-radio-button>
              <el-radio-button value="LOW" v-if="riskSummary.low > 0">建议</el-radio-button>
            </el-radio-group>
          </div>

          <!-- 风险列表 -->
          <div v-if="filteredRiskItems.length > 0" class="risk-item-list">
            <div
              v-for="(item, idx) in filteredRiskItems"
              :key="idx"
              class="risk-card"
              :class="`risk-card-${item.level.toLowerCase()}`"
              @click="jumpToLine(item.line, item.col)"
            >
              <div class="risk-card-top">
                <div class="risk-card-tag-wrap">
                  <el-tag
                    size="small"
                    :type="item.level === 'HIGH' ? 'danger' : (item.level === 'MEDIUM' ? 'warning' : 'info')"
                    effect="dark"
                  >
                    {{ item.levelText }}
                  </el-tag>
                  <span class="risk-line-num">第 <b>{{ item.line }}</b> 行</span>
                </div>
                <el-button size="small" type="primary" link @click.stop="jumpToLine(item.line, item.col)">
                  定位 →
                </el-button>
              </div>

              <div class="risk-code-snippet">
                <code>{{ item.snippet }}</code>
              </div>

              <div class="risk-reason-box">
                <span class="lbl-reason">【原因】</span>
                <span class="text-reason">{{ item.reason }}</span>
              </div>

              <div class="risk-suggestion-box">
                <span class="lbl-sug">【建议】</span>
                <span class="text-sug">{{ item.suggestion }}</span>
              </div>

              <div class="risk-card-actions" v-if="item.autoFix">
                <el-button size="small" type="success" plain :disabled="disabled" @click.stop="applyAutoFix(item)">
                  一键采纳建议
                </el-button>
              </div>
            </div>
          </div>

          <!-- 空状态 -->
          <div v-else class="empty-risk-state">
            <el-empty
              v-if="!hasSqlContent"
              description="请输入 SQL 语句，系统将自动进行静态风险诊断与规范检查"
              :image-size="60"
            />
            <div v-else class="safe-congratulations">
              <div class="safe-title">未发现高危语法隐患</div>
              <div class="safe-desc">当前编写的 SQL 脚本符合防全表变更与语法合规规范，可正常发起预执行校验！</div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 底部状态栏 -->
    <div class="workbench-statusbar">
      <div class="sb-left">
        <span class="sb-item">行数: <b>{{ editorStats.lineCount }}</b></span>
        <span class="sb-item">字符数: <b>{{ editorStats.charCount }}</b></span>
        <span class="sb-item">语句数: <b>{{ editorStats.stmtCount }}</b> (DML: {{ editorStats.dmlCount }})</span>
        <button
          v-if="activeInsertHint"
          type="button"
          class="sb-insert-pill"
          :class="{ 'is-overflow': activeInsertHint.isOverflow }"
          :title="
            activeInsertHint.isOverflow
              ? `第 ${activeInsertHint.columnIndex} 项超出列数定义（共 ${activeInsertHint.columnCount} 列）`
              : `点击定位到对应${activeInsertHint.activeSide === 'value' ? '列名' : '值'}`
          "
          @click="jumpToActiveInsertPair"
        >
          <template v-if="activeInsertHint.isOverflow">
            ⚠ 超出列数 #{{ activeInsertHint.columnIndex }}/{{ activeInsertHint.columnCount }}
          </template>
          <template v-else>
            字段: {{ activeInsertHint.tableName }}.{{ activeInsertHint.columnName }}
            ({{ activeInsertHint.columnIndex }}/{{ activeInsertHint.columnCount }})
          </template>
        </button>
      </div>
      <div class="sb-right">
        <span class="sb-tip">在编辑器中风险行已用红/黄/蓝波浪线标识，鼠标悬浮可查看详细审核规则</span>
      </div>
    </div>

    <!-- 并排对比 Dialog: 原 SQL vs 改后/规范化 SQL -->
    <el-dialog
      v-model="diffDialogVisible"
      title="原 SQL / 改后规范化 SQL 并排对比审计"
      width="86%"
      destroy-on-close
      append-to-body
      class="sql-diff-dialog"
    >
      <div class="diff-dialog-header-hint">
        <span>已自动对原始 SQL 进行了安全加固（关键字大写规范化、分号补齐、DML 预期行数标记与危险语句校验）。请比对两栏差异：</span>
      </div>

      <el-alert
        v-if="isDiffTruncated"
        type="warning"
        show-icon
        :closable="false"
        style="margin-bottom: 12px;"
        :title="`SQL 总行数共 ${totalDiffLineCount} 行，为保障页面流畅，并排对比仅预览前 ${MAX_DIFF_LINES} 行；点击下方「采纳并替换」仍会应用完整规范化 SQL。`"
      />

      <div class="side-by-side-diff-grid">
        <!-- 左侧: 原 SQL -->
        <div class="diff-side-col diff-original">
          <div class="side-title-bar original-bar">
            <span>原提交 SQL (Original)</span>
            <el-tag size="small" type="info">原始输入</el-tag>
          </div>
          <div class="code-view-box">
            <div class="code-line-row" v-for="(line, idx) in originalLines" :key="idx">
              <span class="line-no">{{ idx + 1 }}</span>
              <pre class="line-content" :class="{ 'is-diff-removed': isLineDifferent(idx) }">{{ line || ' ' }}</pre>
            </div>
          </div>
        </div>

        <!-- 右侧: 改后规范化 SQL -->
        <div class="diff-side-col diff-modified">
          <div class="side-title-bar modified-bar">
            <span>改后/规范化 SQL (Modified & Safe)</span>
            <el-tag size="small" type="success">安全加固建议</el-tag>
          </div>
          <div class="code-view-box">
            <div class="code-line-row" v-for="(line, idx) in modifiedLines" :key="idx">
              <span class="line-no">{{ idx + 1 }}</span>
              <pre class="line-content" :class="{ 'is-diff-added': isLineDifferent(idx) }">{{ line || ' ' }}</pre>
            </div>
          </div>
        </div>
      </div>

      <template #footer>
        <div class="diff-footer">
          <el-button @click="diffDialogVisible = false">取消比对</el-button>
          <el-button type="primary" :icon="Check" :disabled="disabled" @click="applyModifiedSql">
            采纳并替换为改后规范化 SQL
          </el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { monaco } from '../utils/monacoSql'
import {
  MagicStick,
  DocumentAdd,
  View,
  FullScreen,
  ScaleToOriginal,
  Check
} from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { normalizeSql } from '../utils/sqlNormalize'
import { analyzeSqlStatements, type SqlRiskLevel } from '../utils/sqlRiskAnalyzer'
import { attachSqlCompletionToModel } from '../utils/monacoSqlCompletion'
import {
  findActiveInsertPair,
  parseInsertStatements,
  type ActiveInsertPair,
  type InsertStatementInfo,
} from '../utils/insertHints'

const props = defineProps<{
  modelValue: string
  disabled?: boolean
  height?: string
  instanceId?: string | number | null
  dbName?: string | null
  dbType?: string
  placeholder?: string
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'stats-change', stats: any): void
}>()

const mapDbTypeToMonacoLang = (dbType?: string): 'mysql' | 'pgsql' | 'sql' => {
  const upper = String(dbType || '').toUpperCase().trim()
  if (upper === 'MYSQL' || upper === 'TIDB' || upper === 'MARIADB' || upper === 'OCEANBASE') {
    return 'mysql'
  }
  if (
    upper === 'POSTGRESQL' ||
    upper === 'POSTGRES' ||
    upper === 'PGSQL' ||
    upper === 'OPENGAUSS' ||
    upper === 'KINGBASE'
  ) {
    return 'pgsql'
  }
  return 'sql'
}

const editorContainerRef = ref<HTMLElement | null>(null)
let editorInstance: monaco.editor.IStandaloneCodeEditor | null = null
let completionDisposable: monaco.IDisposable | null = null
let inlayProviderDisposable: monaco.IDisposable | null = null
let insertPairDecorations: monaco.editor.IEditorDecorationsCollection | null = null
let insertTooltipWidget: monaco.editor.IContentWidget | null = null
let themeObserver: MutationObserver | null = null
let colorSchemeMediaQuery: MediaQueryList | null = null
let parsedInsertStmts: InsertStatementInfo[] = []
let syncingFromProp = false
let lastEmittedValue = props.modelValue || ''
let analysisDebounceTimer: ReturnType<typeof setTimeout> | null = null
let selectionHighlightTimer: ReturnType<typeof setTimeout> | null = null
const ANALYSIS_DEBOUNCE_MS = 180
const SELECTION_HIGHLIGHT_DEBOUNCE_MS = 60
const MAX_PAIRED_HIGHLIGHT_DECOS = 200
const MAX_DIFF_LINES = 2000
const inlayHintsChangedEmitter = new monaco.Emitter<void>()

const THEME_STORAGE_KEY = 'pacer.workbenchTheme'
const loadSavedThemeMode = (): 'auto' | 'light' | 'dark' => {
  try {
    const saved = localStorage.getItem(THEME_STORAGE_KEY)
    if (saved === 'auto' || saved === 'light' || saved === 'dark') {
      return saved
    }
  } catch {}
  return 'auto'
}

const showInsertHints = ref<boolean>(localStorage.getItem('pacer.webInsertHints') !== '0')

interface WebInsertHintSummary {
  tableName: string
  columnName: string | null
  columnIndex: number
  columnCount: number
  activeSide: 'value' | 'column'
  isOverflow: boolean
  columnFrom: number | null
  columnTo: number | null
  valueFrom: number | null
  valueTo: number | null
}

const activeInsertHint = ref<WebInsertHintSummary | null>(null)

const isFullscreen = ref(false)
const isPanelCollapsed = ref(false)
const filterRiskLevel = ref('ALL')
const diffDialogVisible = ref(false)
const editorThemeMode = ref<'auto' | 'light' | 'dark'>(loadSavedThemeMode())
const isDarkTheme = ref(false)

// 风险项定义
export interface RiskItem {
  line: number
  col: number
  endLine: number
  endCol: number
  level: SqlRiskLevel
  levelText: string
  snippet: string
  reason: string
  suggestion: string
  severity: monaco.MarkerSeverity
  autoFix?: () => void
}

const riskItems = ref<RiskItem[]>([])

const riskSummary = computed(() => {
  const high = riskItems.value.filter(i => i.level === 'HIGH').length
  const medium = riskItems.value.filter(i => i.level === 'MEDIUM').length
  const low = riskItems.value.filter(i => i.level === 'LOW').length
  return { high, medium, low, total: riskItems.value.length }
})

const filteredRiskItems = computed(() => {
  if (filterRiskLevel.value === 'ALL') return riskItems.value
  return riskItems.value.filter(i => i.level === filterRiskLevel.value)
})

// 轻量行数计算（不分配 split 数组）
const countLinesFast = (text: string): number => {
  if (!text) return 1
  let count = 1
  let idx = text.indexOf('\n')
  while (idx !== -1) {
    count += 1
    idx = text.indexOf('\n', idx + 1)
  }
  return count
}

// 共享单次语句分析统计结果（防抖更新，避免每次击键双跑 analyzeSqlStatements）
const liveLineCount = ref(countLinesFast(props.modelValue || ''))
const liveCharCount = ref((props.modelValue || '').length)
const hasSqlContent = ref(Boolean((props.modelValue || '').trim()))
const analyzedStmtCount = ref(0)
const analyzedDmlCount = ref(0)

// 统计信息
const editorStats = computed(() => ({
  lineCount: liveLineCount.value,
  charCount: liveCharCount.value,
  stmtCount: analyzedStmtCount.value,
  dmlCount: analyzedDmlCount.value,
  riskCount: riskItems.value.length,
  highRiskCount: riskSummary.value.high,
  mediumRiskCount: riskSummary.value.medium,
  lowRiskCount: riskSummary.value.low,
}))

// 比对行（仅在打开并排对比弹窗时计算，最多渲染 2000 行防止大 SQL 冻结 DOM）
const originalAllLines = computed(() => (diffDialogVisible.value ? (props.modelValue || '').split('\n') : []))
const modifiedText = computed(() => (diffDialogVisible.value ? generateStandardizedSql(props.modelValue || '') : ''))
const modifiedAllLines = computed(() => (diffDialogVisible.value ? modifiedText.value.split('\n') : []))
const totalDiffLineCount = computed(() => Math.max(originalAllLines.value.length, modifiedAllLines.value.length))
const isDiffTruncated = computed(() => totalDiffLineCount.value > MAX_DIFF_LINES)
const originalLines = computed(() => originalAllLines.value.slice(0, MAX_DIFF_LINES))
const modifiedLines = computed(() => modifiedAllLines.value.slice(0, MAX_DIFF_LINES))

const isLineDifferent = (idx: number) => {
  const orig = originalLines.value[idx] ?? ''
  const mod = modifiedLines.value[idx] ?? ''
  return orig.trim() !== mod.trim()
}

// 主题定义与切换
const initMonacoThemes = () => {
  monaco.editor.defineTheme('pacer-light', {
    base: 'vs',
    inherit: true,
    rules: [
      { token: 'keyword', foreground: '0284c7', fontStyle: 'bold' },
      { token: 'comment', foreground: '64748b', fontStyle: 'italic' },
      { token: 'string', foreground: '059669' },
      { token: 'number', foreground: 'd97706' }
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
      'editorInlayHint.parameterForeground': '#64748b'
    }
  })

  monaco.editor.defineTheme('pacer-dark', {
    base: 'vs-dark',
    inherit: true,
    rules: [
      { token: 'keyword', foreground: '38bdf8', fontStyle: 'bold' },
      { token: 'comment', foreground: '94a3b8', fontStyle: 'italic' },
      { token: 'string', foreground: '34d399' },
      { token: 'number', foreground: 'fbbf24' }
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
      'editorInlayHint.parameterForeground': '#94a3b8'
    }
  })
}

const checkSystemDark = () => {
  const isHtmlDark =
    document.documentElement.classList.contains('dark') ||
    document.documentElement.getAttribute('data-theme') === 'dark'
  if (isHtmlDark) return true
  try {
    const savedScheme = localStorage.getItem('vueuse-color-scheme')
    if (savedScheme === 'light') return false
    if (savedScheme === 'dark') return true
  } catch {}
  return typeof window.matchMedia === 'function' && window.matchMedia('(prefers-color-scheme: dark)').matches
}

const applyTheme = () => {
  let isDark = false
  if (editorThemeMode.value === 'auto') {
    isDark = checkSystemDark()
  } else {
    isDark = editorThemeMode.value === 'dark'
  }
  isDarkTheme.value = isDark
  monaco.editor.setTheme(isDark ? 'pacer-dark' : 'pacer-light')
}

const handleThemeChange = () => {
  try {
    localStorage.setItem(THEME_STORAGE_KEY, editorThemeMode.value)
  } catch {}
  applyTheme()
}

const handleColorSchemeMediaChange = () => {
  if (editorThemeMode.value === 'auto') {
    applyTheme()
  }
}

const mapRiskSeverity = (level: SqlRiskLevel): monaco.MarkerSeverity => {
  if (level === 'HIGH') return monaco.MarkerSeverity.Error
  if (level === 'MEDIUM') return monaco.MarkerSeverity.Warning
  return monaco.MarkerSeverity.Info
}

// 静态 SQL 风险审查引擎（词法感知语句级规则，单次分析同时产出语句统计与风险项）
const analyzeSqlRisks = (sql: string) => {
  const nonEmpty = sql.trim().length > 0
  hasSqlContent.value = nonEmpty
  if (!nonEmpty) {
    analyzedStmtCount.value = 0
    analyzedDmlCount.value = 0
    riskItems.value = []
    if (editorInstance) {
      const model = editorInstance.getModel()
      if (model) monaco.editor.setModelMarkers(model, 'pacer-risk', [])
    }
    return
  }

  const analysis = analyzeSqlStatements(sql)
  analyzedStmtCount.value = analysis.stmtCount
  analyzedDmlCount.value = analysis.dmlCount

  const items: RiskItem[] = analysis.risks.map(item => ({
    line: item.line,
    col: item.col,
    endLine: item.endLine,
    endCol: item.endCol,
    level: item.level,
    levelText: item.levelText,
    snippet: item.snippet,
    reason: item.reason,
    suggestion: item.suggestion,
    severity: mapRiskSeverity(item.level),
    autoFix: item.canAutoFix ? () => handleFormatSql() : undefined,
  }))

  riskItems.value = items

  // 在 Monaco Editor 中标定风险波浪线与 Gutter
  if (editorInstance) {
    const model = editorInstance.getModel()
    if (model) {
      const maxLine = model.getLineCount()
      const markers: monaco.editor.IMarkerData[] = items.map(item => {
        const startLineNumber = Math.min(Math.max(1, item.line), maxLine)
        const endLineNumber = Math.min(Math.max(startLineNumber, item.endLine), maxLine)
        const startColumn = Math.min(Math.max(1, item.col), model.getLineMaxColumn(startLineNumber))
        const endColumn = Math.min(Math.max(startColumn, item.endCol), model.getLineMaxColumn(endLineNumber))
        return {
          startLineNumber,
          startColumn,
          endLineNumber,
          endColumn,
          message: `[${item.levelText}] ${item.reason} ➔ 建议：${item.suggestion}`,
          severity: item.severity,
        }
      })
      monaco.editor.setModelMarkers(model, 'pacer-risk', markers)
    }
  }
}

// 跳转到行
const jumpToLine = (line: number, col: number) => {
  if (!editorInstance) return
  editorInstance.revealLineInCenter(line)
  editorInstance.setPosition({ lineNumber: line, column: col || 1 })
  editorInstance.focus()
}

// 一键采纳建议
const applyAutoFix = (item: RiskItem) => {
  if (item.autoFix) {
    item.autoFix()
  } else {
    ElMessage.info('已为您聚焦定位该行，请根据修改建议修正')
    jumpToLine(item.line, item.col)
  }
}

// 插入安全注释
const handleInsertSafetyAnnotation = () => {
  if (props.disabled) return
  const current = editorInstance?.getValue() ?? props.modelValue ?? ''
  if (!current.trim()) {
    const sample = `-- 1 (声明预期影响 1 行)\nUPDATE users SET status = 'ACTIVE' WHERE id = 1001;`
    replaceEditorContent(sample)
    ElMessage.success('已插入安全注释范例')
    return
  }

  // 为开头的 DML 补充 -- 1
  const lines = current.split('\n')
  const newLines: string[] = []
  lines.forEach(l => {
    const up = l.trim().toUpperCase()
    if ((up.startsWith('UPDATE') || up.startsWith('DELETE') || up.startsWith('INSERT')) && !newLines[newLines.length - 1]?.trim().startsWith('--')) {
      newLines.push('-- 1')
    }
    newLines.push(l)
  })
  const res = newLines.join('\n')
  replaceEditorContent(res)
  ElMessage.success('已为 DML 语句自动补齐安全预期行数注释 (-- 1)')
}

// 以可撤销方式整体替换编辑器内容（支持 Ctrl+Z 撤销；executeEdits 会自动触发 onDidChangeModelContent 同步 v-model）
const replaceEditorContent = (text: string) => {
  if (!editorInstance) {
    lastEmittedValue = text
    emit('update:modelValue', text)
    return
  }
  const model = editorInstance.getModel()
  if (!model || model.getValue() === text) return
  editorInstance.pushUndoStop()
  editorInstance.executeEdits('pacer', [{ range: model.getFullModelRange(), text, forceMoveMarkers: true }])
  editorInstance.pushUndoStop()
}

// 规范化 SQL（词法感知：仅大写字符串/注释之外的关键字，每条语句末尾补齐单个分号）
const generateStandardizedSql = (raw: string) => normalizeSql(raw)

const handleFormatSql = () => {
  if (props.disabled) return
  const current = editorInstance?.getValue() ?? props.modelValue ?? ''
  const formatted = generateStandardizedSql(current)
  if (formatted) {
    replaceEditorContent(formatted)
    ElMessage.success('已自动规范化 SQL：关键字转为标准大写并补齐分号')
  }
}

// 采纳比对结果
const applyModifiedSql = () => {
  if (props.disabled) return
  const mod = modifiedText.value
  replaceEditorContent(mod)
  diffDialogVisible.value = false
  ElMessage.success('已采纳改后规范化 SQL 并应用到表单！')
}

// ==================== DataGrip 风格 INSERT 字段内联提示与双向配对高亮 ====================
const removeInsertTooltipWidget = () => {
  if (editorInstance && insertTooltipWidget) {
    editorInstance.removeContentWidget(insertTooltipWidget)
    insertTooltipWidget = null
  }
}

const jumpToOffsetRange = (from: number, to: number) => {
  if (!editorInstance) return
  const model = editorInstance.getModel()
  if (!model) return
  const startPos = model.getPositionAt(from)
  const endPos = model.getPositionAt(to)
  const range = new monaco.Range(startPos.lineNumber, startPos.column, endPos.lineNumber, endPos.column)
  editorInstance.setSelection(range)
  editorInstance.revealRangeInCenter(range)
  editorInstance.focus()
}

const jumpToActiveInsertPair = () => {
  const hint = activeInsertHint.value
  if (!hint) return
  if (hint.activeSide === 'value' && hint.columnFrom !== null && hint.columnTo !== null) {
    jumpToOffsetRange(hint.columnFrom, hint.columnTo)
  } else if (hint.activeSide === 'column' && hint.valueFrom !== null && hint.valueTo !== null) {
    jumpToOffsetRange(hint.valueFrom, hint.valueTo)
  }
}

const toggleInsertHints = () => {
  showInsertHints.value = !showInsertHints.value
  localStorage.setItem('pacer.webInsertHints', showInsertHints.value ? '1' : '0')
  editorInstance?.updateOptions({
    inlayHints: {
      enabled: showInsertHints.value ? 'on' : 'off',
      fontSize: 12,
      padding: true,
    }
  })
  inlayHintsChangedEmitter.fire()
}

const showSelectionInsertTooltip = (
  pair: ActiveInsertPair,
  selPos: monaco.IPosition,
  model: monaco.editor.ITextModel,
) => {
  removeInsertTooltipWidget()
  if (!editorInstance) return

  const dom = document.createElement('div')
  dom.className = `monaco-insert-pair-tooltip${pair.isOverflow ? ' is-overflow' : ''}`

  const idxBadge = document.createElement('span')
  idxBadge.className = 'monaco-insert-tip-idx'
  idxBadge.textContent = pair.isOverflow
    ? `⚠ #${pair.columnIndex + 1}`
    : `${pair.columnIndex + 1}/${pair.columnCount}`
  dom.appendChild(idxBadge)

  const colEl = document.createElement('span')
  colEl.className = 'monaco-insert-tip-col'
  if (pair.activeSide === 'value') {
    colEl.textContent = pair.columnName ?? `超出列数 (共 ${pair.columnCount} 列)`
  } else {
    const first = pair.matchingValues[0]
    let preview = '(空)'
    if (first && !first.empty && first.to > first.from) {
      const pStart = model.getPositionAt(first.from)
      const pEnd = model.getPositionAt(Math.min(first.to, first.from + 48))
      const raw = model
        .getValueInRange(new monaco.Range(pStart.lineNumber, pStart.column, pEnd.lineNumber, pEnd.column))
        .replace(/\s+/g, ' ')
        .trim()
      preview = raw.length > 34 ? `${raw.slice(0, 33)}…` : raw
    }
    colEl.textContent = `对应值: ${preview}`
  }
  dom.appendChild(colEl)

  const tblEl = document.createElement('span')
  tblEl.className = 'monaco-insert-tip-table'
  tblEl.textContent = pair.statement.schemaName
    ? `${pair.statement.schemaName}.${pair.statement.tableName}`
    : pair.statement.tableName
  dom.appendChild(tblEl)

  const targetRange =
    pair.activeSide === 'value' && pair.columnSpan
      ? { from: pair.columnSpan.from, to: pair.columnSpan.to }
      : pair.activeSide === 'column' && pair.matchingValues[0]
        ? { from: pair.matchingValues[0].from, to: pair.matchingValues[0].to }
        : null

  if (targetRange) {
    const jumpBtn = document.createElement('button')
    jumpBtn.type = 'button'
    jumpBtn.className = 'monaco-insert-tip-jump'
    jumpBtn.textContent = pair.activeSide === 'value' ? '↑ 定位列' : '↓ 定位值'
    jumpBtn.addEventListener('mousedown', (ev) => {
      ev.preventDefault()
      ev.stopPropagation()
      jumpToOffsetRange(targetRange.from, targetRange.to)
    })
    dom.appendChild(jumpBtn)
  }

  insertTooltipWidget = {
    getId: () => 'pacer.insert.pair.tooltip',
    getDomNode: () => dom,
    getPosition: () => ({
      position: selPos,
      preference: [
        monaco.editor.ContentWidgetPositionPreference.ABOVE,
        monaco.editor.ContentWidgetPositionPreference.BELOW,
      ],
    }),
  }
  editorInstance.addContentWidget(insertTooltipWidget)
}

const refreshInsertPairHighlight = () => {
  if (selectionHighlightTimer) {
    clearTimeout(selectionHighlightTimer)
    selectionHighlightTimer = null
  }
  if (!editorInstance) return
  const model = editorInstance.getModel()
  const sel = editorInstance.getSelection()
  if (!model || !sel || parsedInsertStmts.length === 0) {
    insertPairDecorations?.set([])
    activeInsertHint.value = null
    removeInsertTooltipWidget()
    return
  }

  const fromOffset = model.getOffsetAt(sel.getStartPosition())
  const toOffset = model.getOffsetAt(sel.getEndPosition())
  const pair = findActiveInsertPair(parsedInsertStmts, fromOffset, toOffset)

  if (!pair) {
    insertPairDecorations?.set([])
    activeInsertHint.value = null
    removeInsertTooltipWidget()
    return
  }

  const firstVal = pair.activeValue ?? pair.matchingValues[0] ?? null
  activeInsertHint.value = {
    tableName: pair.statement.tableName,
    columnName: pair.columnName,
    columnIndex: pair.columnIndex + 1,
    columnCount: pair.columnCount,
    activeSide: pair.activeSide,
    isOverflow: pair.isOverflow,
    columnFrom: pair.columnSpan ? pair.columnSpan.from : null,
    columnTo: pair.columnSpan ? pair.columnSpan.to : null,
    valueFrom: firstVal ? firstVal.from : null,
    valueTo: firstVal ? firstVal.to : null,
  }

  const decos: monaco.editor.IModelDeltaDecoration[] = []
  if (pair.activeSide === 'value' && pair.columnSpan) {
    const s = model.getPositionAt(pair.columnSpan.from)
    const e = model.getPositionAt(pair.columnSpan.to)
    decos.push({
      range: new monaco.Range(s.lineNumber, s.column, e.lineNumber, e.column),
      options: {
        inlineClassName: 'monaco-insert-pair-highlight',
        hoverMessage: {
          value: `INSERT 第 **${pair.columnIndex + 1}/${pair.columnCount}** 列：\`${pair.columnSpan.name}\``,
        },
      },
    })
  } else if (pair.activeSide === 'column') {
    for (const mv of pair.matchingValues) {
      if (decos.length >= MAX_PAIRED_HIGHLIGHT_DECOS) break
      if (mv.empty || mv.to <= mv.from) continue
      const s = model.getPositionAt(mv.from)
      const e = model.getPositionAt(mv.to)
      decos.push({
        range: new monaco.Range(s.lineNumber, s.column, e.lineNumber, e.column),
        options: {
          inlineClassName: 'monaco-insert-pair-highlight',
        },
      })
    }
  }
  insertPairDecorations?.set(decos)

  if (!sel.isEmpty()) {
    showSelectionInsertTooltip(pair, sel.getStartPosition(), model)
  } else {
    removeInsertTooltipWidget()
  }
}

const scheduleRefreshInsertPairHighlight = () => {
  if (selectionHighlightTimer) clearTimeout(selectionHighlightTimer)
  selectionHighlightTimer = setTimeout(() => {
    selectionHighlightTimer = null
    refreshInsertPairHighlight()
  }, SELECTION_HIGHLIGHT_DEBOUNCE_MS)
}

const refreshParsedInserts = (sqlText: string) => {
  parsedInsertStmts = parseInsertStatements(sqlText)
  inlayHintsChangedEmitter.fire()
  refreshInsertPairHighlight()
}

const runWorkbenchAnalysisNow = (sqlText: string) => {
  if (analysisDebounceTimer) {
    clearTimeout(analysisDebounceTimer)
    analysisDebounceTimer = null
  }
  const m = editorInstance?.getModel()
  liveLineCount.value = m ? m.getLineCount() : countLinesFast(sqlText)
  liveCharCount.value = sqlText.length
  analyzeSqlRisks(sqlText)
  refreshParsedInserts(sqlText)
  emit('stats-change', editorStats.value)
}

const scheduleWorkbenchAnalysis = (sqlText: string) => {
  if (analysisDebounceTimer) clearTimeout(analysisDebounceTimer)
  analysisDebounceTimer = setTimeout(() => {
    analysisDebounceTimer = null
    runWorkbenchAnalysisNow(sqlText)
  }, ANALYSIS_DEBOUNCE_MS)
}

// 全屏切换
const toggleFullscreen = () => {
  isFullscreen.value = !isFullscreen.value
  nextTick(() => {
    editorInstance?.layout()
  })
}

// 键盘快捷键监听
const handleKeyDown = (e: KeyboardEvent) => {
  if (e.key === 'Escape' && isFullscreen.value) {
    toggleFullscreen()
  }
}

onMounted(() => {
  window.addEventListener('keydown', handleKeyDown)
  initMonacoThemes()

  themeObserver = new MutationObserver(() => {
    if (editorThemeMode.value === 'auto') {
      applyTheme()
    }
  })
  themeObserver.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ['class', 'data-theme'],
  })

  if (typeof window.matchMedia === 'function') {
    colorSchemeMediaQuery = window.matchMedia('(prefers-color-scheme: dark)')
    colorSchemeMediaQuery.addEventListener?.('change', handleColorSchemeMediaChange)
  }

  nextTick(() => {
    if (!editorContainerRef.value) return

    editorInstance = monaco.editor.create(editorContainerRef.value, {
      value: props.modelValue || '',
      language: mapDbTypeToMonacoLang(props.dbType),
      theme: 'pacer-light',
      readOnly: Boolean(props.disabled),
      automaticLayout: true,
      fontSize: 13.5,
      lineNumbers: 'on',
      fontFamily: "'JetBrains Mono', 'Fira Code', 'Consolas', 'Courier New', monospace",
      minimap: { enabled: false },
      scrollBeyondLastLine: false,
      tabSize: 2,
      wordWrap: 'on',
      folding: true,
      lineDecorationsWidth: 10,
      renderLineHighlight: 'all',
      suggestOnTriggerCharacters: true,
      quickSuggestions: { other: true, comments: false, strings: false },
      inlayHints: {
        enabled: showInsertHints.value ? 'on' : 'off',
        fontSize: 12,
        padding: true,
      }
    })

    const model = editorInstance.getModel()
    if (model) {
      completionDisposable = attachSqlCompletionToModel(model, {
        getInstanceId: () => props.instanceId,
        getDbName: () => props.dbName,
      })
    }

    editorInstance.addAction({
      id: 'pacer.formatSql',
      label: '规范化 SQL',
      keybindings: [
        monaco.KeyMod.CtrlCmd | monaco.KeyMod.Shift | monaco.KeyCode.KeyF,
        monaco.KeyMod.Alt | monaco.KeyMod.Shift | monaco.KeyCode.KeyF,
      ],
      run: () => {
        if (!props.disabled) {
          handleFormatSql()
        }
      },
    })

    insertPairDecorations = editorInstance.createDecorationsCollection()

    inlayProviderDisposable = monaco.languages.registerInlayHintsProvider(['sql', 'mysql', 'pgsql'], {
      onDidChangeInlayHints: inlayHintsChangedEmitter.event,
      provideInlayHints(model, range) {
        if (!showInsertHints.value || model !== editorInstance?.getModel()) {
          return { hints: [], dispose: () => {} }
        }
        const hints: monaco.languages.InlayHint[] = []
        const rangeStart = model.getOffsetAt(range.getStartPosition())
        const rangeEnd = model.getOffsetAt(range.getEndPosition())

        for (const stmt of parsedInsertStmts) {
          if (stmt.to < rangeStart || stmt.from > rangeEnd) continue
          const qualTable = stmt.schemaName ? `${stmt.schemaName}.${stmt.tableName}` : stmt.tableName
          for (const row of stmt.rows) {
            if (row.to < rangeStart || row.from > rangeEnd) continue
            for (const val of row.values) {
              if (val.empty) continue
              if (val.from < rangeStart || val.from > rangeEnd) continue
              if (!val.columnName && !val.isOverflow) continue
              const pos = model.getPositionAt(val.from)
              hints.push({
                position: pos,
                label: val.columnName ?? `⚠ #${val.index + 1}`,
                kind: monaco.languages.InlayHintKind.Parameter,
                paddingRight: true,
                tooltip: val.isOverflow
                  ? `第 ${val.index + 1} 项超出列数定义（共 ${stmt.columnCount} 列 · ${qualTable}）`
                  : `字段 ${val.index + 1}/${stmt.columnCount}: ${qualTable}.${val.columnName}`,
              })
            }
          }
        }
        return { hints, dispose: () => {} }
      },
    })

    applyTheme()

    editorInstance.onDidChangeModelContent(() => {
      if (syncingFromProp) return
      const m = editorInstance?.getModel()
      const val = m ? m.getValue() : ''
      lastEmittedValue = val
      liveLineCount.value = m ? m.getLineCount() : countLinesFast(val)
      liveCharCount.value = val.length
      if (val.length === 0) {
        hasSqlContent.value = false
      }
      emit('update:modelValue', val)
      scheduleWorkbenchAnalysis(val)
    })

    editorInstance.onDidChangeCursorSelection(() => {
      scheduleRefreshInsertPairHighlight()
    })

    runWorkbenchAnalysisNow(props.modelValue || '')
  })
})

watch(() => props.modelValue, (newVal) => {
  const normalized = newVal || ''
  if (normalized === lastEmittedValue) return
  if (editorInstance && editorInstance.getValue() !== normalized) {
    lastEmittedValue = normalized
    syncingFromProp = true
    try {
      editorInstance.setValue(normalized)
    } finally {
      syncingFromProp = false
    }
    runWorkbenchAnalysisNow(normalized)
  } else {
    lastEmittedValue = normalized
  }
})

watch(() => props.dbType, (nextDbType) => {
  const model = editorInstance?.getModel()
  if (model) {
    monaco.editor.setModelLanguage(model, mapDbTypeToMonacoLang(nextDbType))
  }
})

watch(() => props.disabled, (val) => {
  editorInstance?.updateOptions({ readOnly: Boolean(val) })
})

watch(() => props.height, () => {
  nextTick(() => {
    editorInstance?.layout()
  })
})

onBeforeUnmount(() => {
  if (analysisDebounceTimer) {
    clearTimeout(analysisDebounceTimer)
    analysisDebounceTimer = null
  }
  if (selectionHighlightTimer) {
    clearTimeout(selectionHighlightTimer)
    selectionHighlightTimer = null
  }
  window.removeEventListener('keydown', handleKeyDown)
  themeObserver?.disconnect()
  themeObserver = null
  colorSchemeMediaQuery?.removeEventListener?.('change', handleColorSchemeMediaChange)
  colorSchemeMediaQuery = null
  completionDisposable?.dispose()
  completionDisposable = null
  removeInsertTooltipWidget()
  inlayProviderDisposable?.dispose()
  inlayProviderDisposable = null
  inlayHintsChangedEmitter.dispose()
  if (editorInstance) {
    editorInstance.dispose()
    editorInstance = null
  }
})
</script>

<style scoped>
.sql-monaco-workbench {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--c-surface);
  box-shadow: var(--shadow-sm);
  transition: all 0.2s ease;
}

.sql-monaco-workbench.is-dark {
  border-color: var(--c-ink-bg-2);
  background: var(--c-ink-bg);
}

.sql-monaco-workbench.is-fullscreen {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 2999;
  border-radius: 0;
}

/* 顶部工具栏 */
.workbench-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
  flex-wrap: wrap;
  gap: 8px;
}

.is-dark .workbench-toolbar {
  background: var(--c-ink-bg);
  border-bottom-color: var(--c-ink-bg-2);
}

.toolbar-left, .toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.toolbar-left :deep(.el-radio-group) {
  display: inline-flex;
  flex-wrap: nowrap;
  flex-shrink: 0;
}

.risk-badge-group {
  display: flex;
  align-items: center;
  gap: 6px;
}

.risk-pill {
  font-weight: 600;
  font-size: 11px;
}

/* 主体分栏 */
.workbench-main {
  display: flex;
  height: 440px;
  position: relative;
}

.workbench-main.is-fill-height {
  flex: 1;
  min-height: 360px;
  height: auto;
}

.is-fullscreen .workbench-main {
  height: calc(100vh - 84px);
}

.editor-col {
  flex: 1;
  height: 100%;
  position: relative;
  min-width: 0;
}

.monaco-host-container {
  width: 100%;
  height: 100%;
}

.workbench-placeholder {
  position: absolute;
  top: 8px;
  left: 62px;
  right: 16px;
  pointer-events: none;
  font-family: 'JetBrains Mono', 'Fira Code', Consolas, monospace;
  font-size: 13px;
  color: var(--c-text-4);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 右侧风险建议面板 */
.diagnostics-col {
  width: 360px;
  border-left: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  transition: width 0.2s ease;
  overflow: hidden;
}

.is-dark .diagnostics-col {
  border-left-color: var(--c-ink-bg-2);
  background: var(--c-ink-bg);
}

.diagnostics-col.collapsed {
  width: 44px;
}

.panel-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  background: var(--c-subtle);
  border-bottom: 1px solid var(--c-border);
}

.is-dark .panel-header {
  background: var(--c-ink-bg);
  border-bottom-color: var(--c-ink-bg-2);
}

.panel-title {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--c-text);
}

.is-dark .panel-title {
  color: var(--c-ink-text);
}

.panel-count {
  font-size: 12px;
  color: var(--c-danger);
  font-weight: 700;
  margin-left: 4px;
}

.panel-body {
  flex: 1;
  overflow-y: auto;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.filter-row {
  margin-bottom: 4px;
}

.risk-item-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.risk-card {
  padding: 10px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
  background: var(--c-surface);
  cursor: pointer;
  transition: all 0.15s ease;
}

.is-dark .risk-card {
  background: var(--c-ink-bg);
  border-color: var(--c-ink-bg-2);
}

.risk-card:hover {
  transform: translateY(-1px);
  box-shadow: var(--shadow-sm);
}

.risk-card-high {
  border-left: 4px solid var(--c-danger);
  background: var(--c-danger-soft);
}
.is-dark .risk-card-high {
  background: rgba(239, 68, 68, 0.12);
}

.risk-card-medium {
  border-left: 4px solid var(--c-warning);
  background: var(--c-warning-soft);
}
.is-dark .risk-card-medium {
  background: rgba(245, 158, 11, 0.12);
}

.risk-card-low {
  border-left: 4px solid var(--c-accent);
  background: var(--c-accent-soft);
}
.is-dark .risk-card-low {
  background: rgba(2, 132, 199, 0.12);
}

.risk-card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
}

.risk-card-tag-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
}

.risk-line-num {
  font-size: 11.5px;
  color: var(--c-text-2);
}

.is-dark .risk-line-num {
  color: var(--c-text-4);
}

.risk-code-snippet {
  background: rgba(0, 0, 0, 0.04);
  padding: 4px 6px;
  border-radius: 4px;
  font-size: 11px;
  font-family: monospace;
  color: var(--c-text);
  margin-bottom: 6px;
  word-break: break-all;
}

.is-dark .risk-code-snippet {
  background: color-mix(in srgb, var(--c-surface) 6%, transparent);
  color: var(--c-ink-text);
}

.risk-reason-box, .risk-suggestion-box {
  font-size: 12px;
  line-height: 1.5;
  margin-top: 4px;
}

.lbl-reason {
  color: var(--c-danger);
  font-weight: 700;
}

.lbl-sug {
  color: var(--c-success);
  font-weight: 700;
}

.text-reason, .text-sug {
  color: var(--c-text-2);
}

.is-dark .text-reason, .is-dark .text-sug {
  color: var(--c-text-4);
}

.risk-card-actions {
  margin-top: 8px;
  text-align: right;
}

.empty-risk-state {
  padding: 20px 10px;
  text-align: center;
}

.safe-congratulations {
  padding: 24px 12px;
  background: var(--c-success-soft);
  border: 1px dashed var(--c-success-border);
  border-radius: 8px;
  text-align: center;
}

.is-dark .safe-congratulations {
  background: rgba(22, 101, 52, 0.2);
  border-color: var(--c-success);
}

.safe-icon {
  font-size: 32px;
  margin-bottom: 6px;
}

.safe-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--c-success-strong);
  margin-bottom: 4px;
}

.is-dark .safe-title {
  color: var(--c-success);
}

.safe-desc {
  font-size: 12px;
  color: var(--c-success);
  line-height: 1.5;
}

.is-dark .safe-desc {
  color: var(--c-success);
}

/* 状态栏 */
.workbench-statusbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 12px;
  background: var(--c-muted-bg);
  border-top: 1px solid var(--c-border);
  font-size: 11.5px;
  color: var(--c-text-3);
}

.is-dark .workbench-statusbar {
  background: var(--c-ink-bg);
  border-top-color: var(--c-ink-bg-2);
  color: var(--c-text-4);
}

.sb-left {
  display: flex;
  gap: 12px;
}

.sb-tip {
  font-size: 11px;
}

/* 并排比对 Grid */
.diff-dialog-header-hint {
  padding: 8px 12px;
  background: var(--c-accent-soft);
  border-radius: 6px;
  color: var(--c-accent-hover);
  font-size: 12.5px;
  margin-bottom: 12px;
}

.side-by-side-diff-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  border: 1px solid var(--c-border-strong);
  border-radius: 6px;
  overflow: hidden;
  height: 480px;
}

.diff-side-col {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--c-surface);
}

.side-title-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  font-size: 13px;
  font-weight: 600;
  border-bottom: 1px solid var(--c-border-strong);
}

.original-bar {
  background: var(--c-muted-bg);
  color: var(--c-text-2);
}

.modified-bar {
  background: var(--c-success-soft);
  color: var(--c-success-strong);
}

.code-view-box {
  flex: 1;
  overflow-y: auto;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 12px;
  padding: 4px 0;
  background: var(--c-muted-bg);
}

.code-line-row {
  display: flex;
  line-height: 20px;
  min-height: 20px;
}

.line-no {
  width: 40px;
  text-align: right;
  padding-right: 10px;
  color: var(--c-text-4);
  user-select: none;
  background: var(--c-subtle);
  border-right: 1px solid var(--c-border);
}

.line-content {
  flex: 1;
  margin: 0;
  padding: 0 8px;
  white-space: pre-wrap;
  word-break: break-all;
  font-family: inherit;
}

.is-diff-removed {
  background: var(--c-danger-soft);
  color: var(--c-danger-strong);
}

.is-diff-added {
  background: var(--c-success-soft);
  color: var(--c-success-strong);
  font-weight: 600;
}

.diff-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}

.sb-insert-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 8px;
  border-radius: 4px;
  border: 1px solid rgba(124, 58, 237, 0.34);
  background: rgba(139, 92, 246, 0.12);
  color: #6d28d9;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
}

.is-dark .sb-insert-pill {
  background: rgba(139, 92, 246, 0.22);
  border-color: rgba(167, 139, 250, 0.45);
  color: #ddd6fe;
}

.sb-insert-pill.is-overflow {
  border-color: rgba(239, 68, 68, 0.48);
  background: rgba(239, 68, 68, 0.14);
  color: #dc2626;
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

:deep(.monaco-insert-pair-tooltip) {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  width: max-content;
  max-width: none;
  padding: 5px 10px;
  border-radius: 6px;
  background: #ffffff;
  border: 1px solid rgba(124, 58, 237, 0.36);
  box-shadow: 0 6px 18px rgba(15, 23, 42, 0.16);
  color: #1e293b;
  font-size: 11.5px;
  line-height: 1.3;
  white-space: nowrap;
  z-index: 40;
}

.is-dark :deep(.monaco-insert-pair-tooltip) {
  background: #1e293b;
  border-color: rgba(167, 139, 250, 0.5);
  color: #e2e8f0;
  box-shadow: 0 6px 20px rgba(0, 0, 0, 0.4);
}

:deep(.monaco-insert-tip-idx) {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  background: #ede9fe;
  color: #5b21b6;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 10.5px;
  font-weight: 700;
}

.is-dark :deep(.monaco-insert-tip-idx) {
  background: rgba(139, 92, 246, 0.3);
  color: #ddd6fe;
}

:deep(.monaco-insert-pair-tooltip.is-overflow .monaco-insert-tip-idx) {
  background: rgba(239, 68, 68, 0.2);
  color: #ef4444;
}

:deep(.monaco-insert-tip-col) {
  flex-shrink: 0;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-weight: 700;
}

:deep(.monaco-insert-tip-table) {
  flex-shrink: 0;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(100, 116, 139, 0.12);
  color: #475569;
}

.is-dark :deep(.monaco-insert-tip-table) {
  background: rgba(148, 163, 184, 0.18);
  color: #cbd5e1;
}

:deep(.monaco-insert-tip-jump) {
  flex-shrink: 0;
  border: 1px solid rgba(124, 58, 237, 0.35);
  background: transparent;
  color: #6d28d9;
  border-radius: 4px;
  padding: 2px 7px;
  font-size: 10.5px;
  font-weight: 600;
  cursor: pointer;
}

.is-dark :deep(.monaco-insert-tip-jump) {
  color: #c4b5fd;
  border-color: rgba(167, 139, 250, 0.45);
}

:deep(.monaco-insert-tip-jump:hover) {
  background: #7c3aed;
  border-color: #7c3aed;
  color: #ffffff;
}
</style>
