<script setup lang="ts">
import { useI18n } from '../../i18n';
import {
  getLocalDriverBadgeInfo,
  isServerProxiedProfile,
  normalizeLocalDbType,
  type ConnectionProfile,
  type UpdateCheckResultDto,
  type WorkspaceInfoDto,
  type WorkspaceProject,
} from '../../api/ipc';
import { formatBytes } from '../../utils/sqlTools';
import IdeIcon from '../IdeIcon.vue';

export interface StatusBarTabLike {
  title: string;
  fileKind: string;
  byteSize: number;
  lineEnding: 'CRLF' | 'LF';
  encoding: string;
  readOnly: boolean;
  cursor: {
    line: number;
    col: number;
    lineCount: number;
    selectedChars: number;
    selectedLines: number;
    insertPair?: {
      isOverflow: boolean;
      columnIndex: number;
      columnCount: number;
      tableName: string;
      columnName: string | null;
      dataType?: string | null;
      comment?: string | null;
      activeSide: 'value' | 'column';
    } | null;
  };
}

defineProps<{
  activeProfile: ConnectionProfile | null;
  activeProject: WorkspaceProject | undefined;
  activeTab: StatusBarTabLike | null;
  statusMessage: string;
  statusIsError: boolean;
  busy: boolean;
  frozenResultTabCount: number;
  editorInlayHints: boolean;
  editorVimMode: boolean;
  vimModeStatus: string | null;
  stopScriptOnError: boolean;
  editorInsertHints: boolean;
  editorWordWrap: boolean;
  editorFontSize: number;
  zoomInShortcut: string;
  zoomOutShortcut: string;
  activeDialectLabel: string;
  checkingUpdate: boolean;
  updateCheckResult: UpdateCheckResultDto | null;
  workspaceInfo: WorkspaceInfoDto | null;
}>();

const emit = defineEmits<{
  (e: 'open-server-drivers'): void;
  (e: 'open-local-drivers', dbType: string): void;
  (e: 'freeze-inactive-tabs'): void;
  (e: 'jump-insert-pair'): void;
  (e: 'focus-editor'): void;
  (e: 'toggle-line-ending'): void;
  (e: 'open-encoding'): void;
  (e: 'toggle-inlay-hints'): void;
  (e: 'toggle-vim-mode'): void;
  (e: 'toggle-stop-on-error'): void;
  (e: 'toggle-insert-hints'): void;
  (e: 'toggle-word-wrap'): void;
  (e: 'reset-font-size'): void;
  (e: 'toggle-read-only'): void;
  (e: 'open-update-modal'): void;
}>();

const { t } = useI18n();
</script>

<template>
  <footer class="ide-statusbar">
    <div class="status-left">
      <span
        v-if="activeProfile"
        class="pill"
        :class="
          activeProfile.env === 'PROD'
            ? 'pill-prod'
            : activeProfile.env === 'TEST'
              ? 'pill-test'
              : 'pill-dev'
        "
        style="margin-right: 6px"
      >
        {{ activeProfile.env }}
      </span>
      <button
        v-if="activeProfile && isServerProxiedProfile(activeProfile)"
        type="button"
        class="pill"
        style="
          margin-right: 6px;
          background: var(--accent-soft);
          color: var(--accent);
          border: none;
          cursor: pointer;
        "
        title="当前连接通过 Pacer 服务端纳管代理执行（点击查看或热更新服务端驱动状态）"
        @click="emit('open-server-drivers')"
      >
        服务端代理
      </button>
      <button
        v-else-if="activeProfile && getLocalDriverBadgeInfo(activeProfile)"
        type="button"
        class="pill"
        :style="
          getLocalDriverBadgeInfo(activeProfile)?.mode === 'jdbc'
            ? 'margin-right: 6px; background: var(--dev-bg); color: var(--dev); border: none; cursor: pointer'
            : 'margin-right: 6px; background: var(--test-bg); color: var(--test); border: none; cursor: pointer'
        "
        :title="`${getLocalDriverBadgeInfo(activeProfile)?.detail}（点击管理本地驱动目录）`"
        @click="emit('open-local-drivers', normalizeLocalDbType(activeProfile.dbType))"
      >
        {{ getLocalDriverBadgeInfo(activeProfile)?.label }}
      </button>
      <span v-if="activeProject" class="oi-breadcrumb">
        <IdeIcon name="folder" :size="12" />
        <span>{{ activeProject.name }}</span>
        <template v-if="activeTab">
          <span class="oi-breadcrumb-sep">›</span>
          <IdeIcon :name="activeTab.fileKind === 'markdown' ? 'file-md' : 'file-sql'" :size="12" />
          <span>{{ activeTab.title }}</span>
        </template>
      </span>
      <span v-if="statusMessage" class="status-divider" />
      <span class="status-msg" :class="{ error: statusIsError }" :title="statusMessage">
        {{ busy ? '正在执行... ' : '' }}{{ statusMessage }}
      </span>
      <button
        v-if="frozenResultTabCount > 0"
        type="button"
        class="pill pill-neutral"
        style="margin-left: 8px; border: none; cursor: pointer"
        title="非活跃结果页已自动冻结以降低内存占用（点击立即重新整理离屏缓存）"
        @click="emit('freeze-inactive-tabs')"
      >
        已冻结 {{ frozenResultTabCount }} 离屏页
      </button>
    </div>

    <div v-if="activeTab" class="status-right">
      <template v-if="activeTab.cursor.insertPair">
        <button
          type="button"
          class="status-widget status-insert-field"
          :class="{ 'is-overflow': activeTab.cursor.insertPair.isOverflow }"
          :title="
            activeTab.cursor.insertPair.isOverflow
              ? `第 ${activeTab.cursor.insertPair.columnIndex} 项超出列数定义（共 ${activeTab.cursor.insertPair.columnCount} 列）`
              : `INSERT 字段 ${activeTab.cursor.insertPair.columnIndex}/${activeTab.cursor.insertPair.columnCount}: ${activeTab.cursor.insertPair.tableName}.${activeTab.cursor.insertPair.columnName}${activeTab.cursor.insertPair.dataType ? ` (${activeTab.cursor.insertPair.dataType})` : ''}${activeTab.cursor.insertPair.comment ? ` · ${activeTab.cursor.insertPair.comment}` : ''}（点击跳转到${activeTab.cursor.insertPair.activeSide === 'value' ? '列定义' : '对应值'}）`
          "
          @click="emit('jump-insert-pair')"
        >
          <template v-if="activeTab.cursor.insertPair.isOverflow">
            超出列数 #{{ activeTab.cursor.insertPair.columnIndex }}/{{ activeTab.cursor.insertPair.columnCount }}
          </template>
          <template v-else>
            {{ activeTab.cursor.insertPair.tableName }}.{{ activeTab.cursor.insertPair.columnName }}
            ({{ activeTab.cursor.insertPair.columnIndex }}/{{ activeTab.cursor.insertPair.columnCount }})
          </template>
        </button>
        <span class="status-divider" />
      </template>

      <button type="button" class="status-widget" title="光标位置、总行数与选区统计" @click="emit('focus-editor')">
        {{ t('statusLineCol', { line: activeTab.cursor.line, col: activeTab.cursor.col }) }}
        · {{ t('statusTotalLines', { count: activeTab.cursor.lineCount }) }}
        <template v-if="activeTab.cursor.selectedChars > 0">
          · {{ t('statusSelection', { chars: activeTab.cursor.selectedChars, lines: activeTab.cursor.selectedLines }) }}
        </template>
      </button>

      <span class="status-divider status-secondary" />
      <span class="status-widget status-secondary" style="cursor: default" title="文件字节大小">
        {{ formatBytes(activeTab.byteSize) }}
      </span>

      <span class="status-divider status-secondary" />
      <button
        type="button"
        class="status-widget status-secondary"
        title="点击切换行尾换行符 (CRLF / LF)"
        @click="emit('toggle-line-ending')"
      >
        {{ activeTab.lineEnding }}
      </button>

      <span class="status-divider" />
      <button
        type="button"
        class="status-widget"
        title="点击切换文件解码编码或转换保存编码 (UTF-8 / UTF-8 BOM / GBK / UTF-16)"
        @click="emit('open-encoding')"
      >
        {{ activeTab.encoding }}
      </button>

      <span class="status-divider status-secondary" />
      <button
        type="button"
        class="status-widget status-secondary"
        :style="editorInlayHints ? 'color: var(--accent)' : undefined"
        title="切换 INSERT 行内参数列名提示标签"
        @click="emit('toggle-inlay-hints')"
      >
        Hints
      </button>

      <span class="status-divider status-secondary" />
      <button
        type="button"
        class="status-widget"
        :style="editorVimMode ? 'color: var(--dev); font-weight: 600' : undefined"
        title="切换 Vim 模态编辑模式 (Normal / Insert / Visual)"
        @click="emit('toggle-vim-mode')"
      >
        {{ editorVimMode ? `Vim · ${(vimModeStatus || 'NORMAL').toUpperCase()}` : 'Vim' }}
      </button>

      <span class="status-divider status-secondary" />
      <span class="status-widget status-secondary" style="cursor: default">
        {{ t('statusSpaces') }}
      </span>

      <span class="status-divider" />
      <button
        type="button"
        class="status-widget"
        :style="stopScriptOnError ? { color: 'var(--accent)', fontWeight: 600 } : { color: 'var(--test)' }"
        title="执行多条语句/整个脚本时，遇到失败是否立即停止后续语句（点击切换）"
        @click="emit('toggle-stop-on-error')"
      >
        {{ stopScriptOnError ? t('statusStopOnError') : t('statusContinueOnError') }}
      </button>

      <span class="status-divider status-compact-hide" />
      <button
        type="button"
        class="status-widget status-compact-hide"
        :style="editorInsertHints ? { color: 'var(--accent)', fontWeight: 600 } : undefined"
        title="点击开启/关闭 INSERT 语句值前的字段名内联提示"
        @click="emit('toggle-insert-hints')"
      >
        {{ editorInsertHints ? t('statusInsertHintsOn') : t('statusInsertHintsOff') }}
      </button>

      <span class="status-divider" />
      <button
        type="button"
        class="status-widget"
        :style="editorWordWrap ? { color: 'var(--accent)', fontWeight: 600 } : undefined"
        title="点击切换编辑器自动换行"
        @click="emit('toggle-word-wrap')"
      >
        {{ editorWordWrap ? t('statusWrapOn') : t('statusWrapOff') }}
      </button>

      <span class="status-divider status-compact-hide" />
      <button
        type="button"
        class="status-widget status-compact-hide"
        :title="`编辑器字号（${zoomInShortcut} / ${zoomOutShortcut} 调整，点击重置 13px）`"
        @click="emit('reset-font-size')"
      >
        {{ editorFontSize }}px
      </button>

      <span class="status-divider" />
      <span class="status-widget" style="cursor: default">{{ activeDialectLabel }}</span>

      <span class="status-divider status-secondary" />
      <button
        type="button"
        class="status-widget status-secondary"
        title="点击切换当前标签页只读/可写状态"
        @click="emit('toggle-read-only')"
      >
        {{ activeTab.readOnly ? t('statusReadOnly') : t('statusEditable') }}
      </button>

      <span class="status-divider" />
      <button
        type="button"
        class="status-widget"
        :style="updateCheckResult?.hasUpdate ? { color: 'var(--accent)', fontWeight: 600 } : undefined"
        :title="
          updateCheckResult?.hasUpdate
            ? `发现新版本 v${updateCheckResult.latestVersion}（点击查看详情并下载）`
            : `当前 Pacer 版本 v${workspaceInfo?.appVersion || '0.10.29'}（点击检查更新与服务器上报状态）`
        "
        @click="emit('open-update-modal')"
      >
        <span v-if="checkingUpdate">检测更新中...</span>
        <span v-else-if="updateCheckResult?.hasUpdate">新版本 v{{ updateCheckResult.latestVersion }}</span>
        <span v-else>v{{ workspaceInfo?.appVersion || '0.10.29' }}</span>
      </button>
    </div>
  </footer>
</template>
