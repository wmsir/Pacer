<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from '../i18n';
import type { WorkspaceFileEntry, WorkspaceProject } from '../api/ipc';
import { FILE_MANAGER_LABEL } from '../utils/keymap';
import {
  buildStarterFileContent,
  clampPopupPosition,
  ensureExtensionIfMissing,
  getPathBaseName,
  pathsEqual,
  suggestNextEntryName,
  validateScriptEntryName,
} from '../utils/projectScripts';
import FileTreeNode from './FileTreeNode.vue';

const props = defineProps<{
  activeProject?: WorkspaceProject | null;
  mountedDir: string;
  rootExpanded: boolean;
  rootEntries: WorkspaceFileEntry[];
  childrenByDir: Record<string, WorkspaceFileEntry[]>;
  expandedDirs: Record<string, boolean>;
  recentFiles: string[];
  showRecentFiles: boolean;
  activeFilePath: string | null;
  dockSide: 'left' | 'right';
  workspaceDir?: string;
  showDemoManual?: boolean;
}>();

const emit = defineEmits<{
  (e: 'mount-folder'): void;
  (e: 'bind-project-folder'): void;
  (e: 'init-project-scripts-dir'): void;
  (e: 'unbind-project-folder'): void;
  (e: 'switch-to-project-folder'): void;
  (e: 'open-workspace-dir'): void;
  (e: 'toggle-root-dir'): void;
  (e: 'close-mounted-dir'): void;
  (e: 'toggle-dir', dirPath: string): void;
  (e: 'collapse-all-dirs'): void;
  (e: 'open-file-dialog'): void;
  (e: 'open-file', path: string): void;
  (e: 'locate-active-file'): void;
  (e: 'reveal-path', path: string): void;
  (e: 'toggle-dock-side'): void;
  (e: 'toggle-show-recent'): void;
  (e: 'remove-recent-file', path: string): void;
  (e: 'clear-recent-files'): void;
  (e: 'open-demo-md'): void;
  (e: 'refresh-dir'): void;
  (e: 'minimize-panel'): void;
  (e: 'create-file', payload: { parentDir: string; fileName: string; initialContent: string }): void;
  (e: 'create-dir', payload: { parentDir: string; dirName: string }): void;
  (e: 'rename-entry', payload: { oldPath: string; newName: string }): void;
  (e: 'duplicate-file', sourcePath: string): void;
  (e: 'delete-entry', payload: { targetPath: string; isDir: boolean; recursive: boolean }): void;
  (e: 'copy-path', path: string): void;
}>();

const { t } = useI18n();
const filterText = ref('');
const recentCollapsed = ref<boolean>(localStorage.getItem('pacer.recentFilesCollapsed') === '1');
const bodyEl = ref<HTMLDivElement | null>(null);
const selectedDirPath = ref<string>('');
const moreMenuOpen = ref(false);

interface InlineEditorState {
  mode: 'create-sql' | 'create-md' | 'create-dir' | 'rename';
  parentDir: string;
  targetPath: string;
  value: string;
  error: string;
}

const inlineEditor = ref<InlineEditorState | null>(null);
const inlineInputRef = ref<HTMLInputElement | null>(null);

interface DeleteConfirmState {
  targetPath: string;
  name: string;
  isDir: boolean;
}

const pendingDelete = ref<DeleteConfirmState | null>(null);

interface ContextMenuState {
  visible: boolean;
  x: number;
  y: number;
  isRoot: boolean;
  entry: WorkspaceFileEntry | null;
}

const ctxMenu = ref<ContextMenuState>({
  visible: false,
  x: 0,
  y: 0,
  isRoot: false,
  entry: null,
});

const projectRootDir = computed(() => props.activeProject?.rootDir?.trim() || '');
const isViewingProjectFolder = computed(
  () => Boolean(projectRootDir.value && props.mountedDir && pathsEqual(props.mountedDir, projectRootDir.value)),
);
const activeTargetDir = computed(() => selectedDirPath.value || props.mountedDir || '');

watch(
  () => props.mountedDir,
  (nextDir) => {
    selectedDirPath.value = nextDir || '';
    inlineEditor.value = null;
    pendingDelete.value = null;
    closeContextMenu();
  },
  { immediate: true },
);

const filteredRootEntries = computed(() => {
  const q = filterText.value.trim().toLowerCase();
  if (!q) return props.rootEntries;
  return props.rootEntries.filter((e) => e.isDir || e.name.toLowerCase().includes(q));
});

function toggleRecentCollapsed() {
  recentCollapsed.value = !recentCollapsed.value;
  localStorage.setItem('pacer.recentFilesCollapsed', recentCollapsed.value ? '1' : '0');
}

function baseName(path: string): string {
  return getPathBaseName(path) || path;
}

function existingNamesInDir(dirPath: string): string[] {
  if (pathsEqual(dirPath, props.mountedDir)) {
    return props.rootEntries.map((e) => e.name);
  }
  return (props.childrenByDir[dirPath] ?? []).map((e) => e.name);
}

async function openInlineCreate(kind: 'sql' | 'md' | 'dir', explicitDir?: string) {
  closeContextMenu();
  pendingDelete.value = null;
  moreMenuOpen.value = false;
  const targetDir = explicitDir || activeTargetDir.value;
  if (!targetDir) {
    emit('init-project-scripts-dir');
    return;
  }
  const suggested = suggestNextEntryName(existingNamesInDir(targetDir), kind);
  inlineEditor.value = {
    mode: kind === 'sql' ? 'create-sql' : kind === 'md' ? 'create-md' : 'create-dir',
    parentDir: targetDir,
    targetPath: '',
    value: suggested,
    error: '',
  };
  await nextTick();
  const input = inlineInputRef.value;
  if (input) {
    input.focus();
    const dot = suggested.lastIndexOf('.');
    input.setSelectionRange(0, dot > 0 ? dot : suggested.length);
  }
}

async function openInlineRename(entry: WorkspaceFileEntry) {
  closeContextMenu();
  pendingDelete.value = null;
  inlineEditor.value = {
    mode: 'rename',
    parentDir: '',
    targetPath: entry.path,
    value: entry.name,
    error: '',
  };
  await nextTick();
  const input = inlineInputRef.value;
  if (input) {
    input.focus();
    const dot = !entry.isDir ? entry.name.lastIndexOf('.') : -1;
    input.setSelectionRange(0, dot > 0 ? dot : entry.name.length);
  }
}

function cancelInlineEditor() {
  inlineEditor.value = null;
}

function submitInlineEditor() {
  const ed = inlineEditor.value;
  if (!ed) return;
  let finalName = ed.value.trim();
  if (ed.mode === 'create-sql') {
    finalName = ensureExtensionIfMissing(finalName, '.sql');
  } else if (ed.mode === 'create-md') {
    finalName = ensureExtensionIfMissing(finalName, '.md');
  }
  const err = validateScriptEntryName(finalName);
  if (err) {
    ed.error = err;
    return;
  }

  if (ed.mode === 'create-dir') {
    emit('create-dir', { parentDir: ed.parentDir, dirName: finalName });
  } else if (ed.mode === 'create-sql' || ed.mode === 'create-md') {
    emit('create-file', {
      parentDir: ed.parentDir,
      fileName: finalName,
      initialContent: buildStarterFileContent(finalName, props.activeProject?.name),
    });
  } else if (ed.mode === 'rename') {
    emit('rename-entry', { oldPath: ed.targetPath, newName: finalName });
  }
  inlineEditor.value = null;
}

function inlineEditorHeading(ed: InlineEditorState): string {
  const dirLabel = baseName(ed.parentDir);
  if (ed.mode === 'create-sql') return `在 ${dirLabel} 中新建 SQL 脚本`;
  if (ed.mode === 'create-md') return `在 ${dirLabel} 中新建 Markdown 文档`;
  if (ed.mode === 'create-dir') return `在 ${dirLabel} 中新建子文件夹`;
  return `重命名 ${baseName(ed.targetPath)}`;
}

function requestDeleteEntry(entry: WorkspaceFileEntry) {
  closeContextMenu();
  inlineEditor.value = null;
  pendingDelete.value = {
    targetPath: entry.path,
    name: entry.name,
    isDir: entry.isDir,
  };
}

function confirmDeleteEntry() {
  if (!pendingDelete.value) return;
  emit('delete-entry', {
    targetPath: pendingDelete.value.targetPath,
    isDir: pendingDelete.value.isDir,
    recursive: pendingDelete.value.isDir,
  });
  pendingDelete.value = null;
}

function openEntryContextMenu(payload: { entry: WorkspaceFileEntry; x: number; y: number }) {
  moreMenuOpen.value = false;
  const estHeight = payload.entry.isDir ? 270 : 210;
  const pos = clampPopupPosition(
    payload.x,
    payload.y,
    212,
    estHeight,
    window.innerWidth,
    window.innerHeight,
  );
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    isRoot: false,
    entry: payload.entry,
  };
}

function openRootContextMenu(ev: MouseEvent) {
  ev.preventDefault();
  ev.stopPropagation();
  if (!props.mountedDir) return;
  selectedDirPath.value = props.mountedDir;
  moreMenuOpen.value = false;
  const pos = clampPopupPosition(
    ev.clientX,
    ev.clientY,
    212,
    240,
    window.innerWidth,
    window.innerHeight,
  );
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    isRoot: true,
    entry: {
      path: props.mountedDir,
      name: baseName(props.mountedDir),
      isDir: true,
      size: 0,
      extension: null,
    },
  };
}

function openRootMoreButton(ev: MouseEvent) {
  ev.stopPropagation();
  if (!props.mountedDir) return;
  selectedDirPath.value = props.mountedDir;
  const rect = (ev.currentTarget as HTMLElement).getBoundingClientRect();
  const pos = clampPopupPosition(
    rect.right - 200,
    rect.bottom + 4,
    212,
    240,
    window.innerWidth,
    window.innerHeight,
  );
  ctxMenu.value = {
    visible: true,
    x: pos.x,
    y: pos.y,
    isRoot: true,
    entry: {
      path: props.mountedDir,
      name: baseName(props.mountedDir),
      isDir: true,
      size: 0,
      extension: null,
    },
  };
}

function closeContextMenu() {
  ctxMenu.value.visible = false;
  ctxMenu.value.entry = null;
}

function handleCtxOpenFile() {
  const path = ctxMenu.value.entry?.path;
  closeContextMenu();
  if (path) emit('open-file', path);
}

function handleCtxDuplicateFile() {
  const path = ctxMenu.value.entry?.path;
  closeContextMenu();
  if (path) emit('duplicate-file', path);
}

function handleCtxCopyPath() {
  const path = ctxMenu.value.entry?.path;
  closeContextMenu();
  if (path) emit('copy-path', path);
}

function handleCtxRevealPath() {
  const path = ctxMenu.value.entry?.path;
  closeContextMenu();
  if (path) emit('reveal-path', path);
}

function onGlobalDismiss() {
  if (ctxMenu.value.visible) closeContextMenu();
  if (moreMenuOpen.value) moreMenuOpen.value = false;
}

function onGlobalEscape(ev: KeyboardEvent) {
  if (ev.key === 'Escape') {
    if (ctxMenu.value.visible) closeContextMenu();
    if (moreMenuOpen.value) moreMenuOpen.value = false;
    if (pendingDelete.value) pendingDelete.value = null;
  }
}

onMounted(() => {
  window.addEventListener('click', onGlobalDismiss);
  window.addEventListener('keydown', onGlobalEscape);
});

onBeforeUnmount(() => {
  window.removeEventListener('click', onGlobalDismiss);
  window.removeEventListener('keydown', onGlobalEscape);
});

async function scrollToActiveFile(targetPath: string) {
  await nextTick();
  if (!bodyEl.value) return;
  const rows = bodyEl.value.querySelectorAll<HTMLElement>('[data-file-path]');
  for (const row of rows) {
    if (pathsEqual(row.dataset.filePath ?? '', targetPath)) {
      row.scrollIntoView({ behavior: 'smooth', block: 'center' });
      break;
    }
  }
}

defineExpose({ scrollToActiveFile });
</script>

<template>
  <div class="file-explorer-root">
    <div class="tw-header">
      <span class="tw-title" :title="activeProject ? `${activeProject.name} · 项目脚本文件夹` : t('toolFiles')">
        <span
          v-if="activeProject"
          class="project-color-dot"
          :style="{ background: activeProject.color || 'var(--accent)' }"
        />
        <span class="tw-title-text">项目脚本</span>
      </span>
      <div class="tw-actions">
        <button
          v-if="mountedDir"
          type="button"
          class="icon-btn compact"
          :title="t('btnRefresh')"
          @click="emit('refresh-dir')"
        >
          刷新
        </button>
        <div class="menu-trigger" @click.stop>
          <button
            type="button"
            class="icon-btn compact script-more-btn"
            :class="{ active: moreMenuOpen }"
            title="项目脚本与文件夹更多操作"
            aria-label="项目脚本与文件夹更多操作"
            @click="moreMenuOpen = !moreMenuOpen"
          >
            ···
          </button>
          <div v-if="moreMenuOpen" class="dropdown-menu align-right script-more-menu">
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('bind-project-folder')"
            >
              <span>绑定 / 更换项目脚本文件夹...</span>
            </button>
            <button
              v-if="activeProject && !projectRootDir"
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('init-project-scripts-dir')"
            >
              <span>创建项目默认脚本目录</span>
            </button>
            <button
              v-if="activeProject && projectRootDir"
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('unbind-project-folder')"
            >
              <span>解除当前项目脚本目录绑定</span>
            </button>
            <div class="dropdown-sep" />
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('open-file-dialog')"
            >
              <span>打开本地文件 (.sql / .md)...</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('mount-folder')"
            >
              <span>临时浏览其他本地文件夹...</span>
            </button>
            <button
              v-if="workspaceDir"
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('open-workspace-dir')"
            >
              <span>打开工作空间目录</span>
            </button>
            <button
              v-if="showDemoManual !== false"
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('open-demo-md')"
            >
              <span>打开示例查询手册 (.md)</span>
            </button>
            <div class="dropdown-sep" />
            <button
              type="button"
              class="dropdown-item"
              :disabled="!activeFilePath && !mountedDir"
              @click="moreMenuOpen = false; emit('reveal-path', activeFilePath || mountedDir)"
            >
              <span>在{{ FILE_MANAGER_LABEL }}中打开目录</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              :disabled="!activeFilePath"
              @click="moreMenuOpen = false; emit('locate-active-file')"
            >
              <span>在脚本树中定位当前文件</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('collapse-all-dirs')"
            >
              <span>全部折叠目录树</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('toggle-show-recent')"
            >
              <span>{{ showRecentFiles ? '隐藏最近打开的文件' : '显示最近打开的文件' }}</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              @click="moreMenuOpen = false; emit('toggle-dock-side')"
            >
              <span>{{ dockSide === 'right' ? '将脚本面板停靠至左侧' : '将脚本面板停靠至右侧' }}</span>
            </button>
          </div>
        </div>
        <button
          type="button"
          class="icon-btn compact"
          title="收起项目脚本面板"
          @click="emit('minimize-panel')"
        >
          收起
        </button>
      </div>
    </div>

    <!-- Project Script Folder Context Strip -->
    <div v-if="activeProject" class="project-scripts-bar">
      <div class="project-scripts-meta">
        <span class="project-scripts-name" :title="projectRootDir || '尚未绑定项目脚本文件夹'">
          {{ activeProject.name }}
        </span>
        <span v-if="isViewingProjectFolder" class="script-bound-pill">项目目录</span>
        <button
          v-else-if="projectRootDir"
          type="button"
          class="script-switch-btn"
          :title="`切回项目脚本目录: ${projectRootDir}`"
          @click="emit('switch-to-project-folder')"
        >
          返回项目目录
        </button>
        <span v-else class="script-unbound-hint">未绑定目录</span>
      </div>
      <div class="project-scripts-actions">
        <button
          v-if="!projectRootDir"
          type="button"
          class="icon-btn compact"
          title="为当前项目一键创建默认脚本目录"
          @click="emit('init-project-scripts-dir')"
        >
          初始化
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :title="projectRootDir ? `更换项目脚本文件夹 (${projectRootDir})` : '绑定本地文件夹作为当前项目的脚本目录'"
          @click="emit('bind-project-folder')"
        >
          {{ projectRootDir ? '换目录' : '绑定目录' }}
        </button>
      </div>
    </div>

    <!-- Clean Single-Row CRUD Action Strip when a directory is open -->
    <div v-if="mountedDir" class="file-toolbar-strip">
      <div class="script-crud-group">
        <button
          type="button"
          class="icon-btn compact script-new-primary"
          :title="`在 ${baseName(activeTargetDir)} 中新建 SQL 脚本`"
          @click="openInlineCreate('sql')"
        >
          + SQL
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :title="`在 ${baseName(activeTargetDir)} 中新建 Markdown 查询手册`"
          @click="openInlineCreate('md')"
        >
          + MD
        </button>
        <button
          type="button"
          class="icon-btn compact"
          :title="`在 ${baseName(activeTargetDir)} 中新建子文件夹`"
          @click="openInlineCreate('dir')"
        >
          + 目录
        </button>
      </div>

      <div class="script-crud-group">
        <button
          type="button"
          class="icon-btn compact"
          :disabled="!activeFilePath"
          title="在文件树中定位当前打开的文件"
          @click="emit('locate-active-file')"
        >
          定位
        </button>
      </div>
    </div>

    <!-- Inline Create / Rename Bar -->
    <div v-if="inlineEditor" class="script-inline-editor">
      <div class="script-inline-label">{{ inlineEditorHeading(inlineEditor) }}</div>
      <div class="script-inline-row">
        <input
          ref="inlineInputRef"
          v-model="inlineEditor.value"
          class="field script-inline-input"
          :placeholder="inlineEditor.mode === 'create-dir' ? '输入文件夹名称...' : '输入脚本文件名...'"
          @input="inlineEditor.error = ''"
          @keydown.enter.prevent="submitInlineEditor"
          @keydown.esc.prevent="cancelInlineEditor"
        />
        <button type="button" class="btn btn-primary btn-sm" @click="submitInlineEditor">确定</button>
        <button type="button" class="btn btn-sm" @click="cancelInlineEditor">取消</button>
      </div>
      <div v-if="inlineEditor.error" class="script-inline-error">{{ inlineEditor.error }}</div>
    </div>

    <!-- Inline Delete Confirmation Bar -->
    <div v-if="pendingDelete" class="script-delete-confirm" role="alertdialog">
      <div class="script-delete-title">
        确认删除{{ pendingDelete.isDir ? '文件夹' : '脚本文件' }}「{{ pendingDelete.name }}」？
      </div>
      <div v-if="pendingDelete.isDir" class="script-delete-sub">
        该操作将永久移除文件夹及其内部全部脚本文件，无法撤销。
      </div>
      <div class="script-delete-actions">
        <button type="button" class="btn btn-sm" @click="pendingDelete = null">取消</button>
        <button type="button" class="btn btn-danger btn-sm" @click="confirmDeleteEntry">确认删除</button>
      </div>
    </div>

    <div class="tw-search">
      <input v-model="filterText" class="field" placeholder="筛选项目脚本 (.sql / .md)..." />
    </div>

    <div ref="bodyEl" class="tw-body">
      <template v-if="mountedDir">
        <!-- Root Project / Mounted Folder Row -->
        <div
          class="tree-row script-root-row"
          :class="{ 'dir-target': pathsEqual(mountedDir, selectedDirPath) }"
          style="padding-left: 6px; font-weight: 600"
          :title="mountedDir"
          @click="selectedDirPath = mountedDir; emit('toggle-root-dir')"
          @contextmenu="openRootContextMenu"
        >
          <span class="tree-chevron">{{ rootExpanded ? '▾' : '›' }}</span>
          <span class="script-folder-glyph is-root" aria-hidden="true">
            <svg viewBox="0 0 16 16" width="14" height="14" fill="none">
              <path
                d="M2 4.25C2 3.56 2.56 3 3.25 3H6.2l1.25 1.4h5.3c.69 0 1.25.56 1.25 1.25v6.1c0 .69-.56 1.25-1.25 1.25H3.25C2.56 13 2 12.44 2 11.75V4.25Z"
                stroke="currentColor"
                stroke-width="1.4"
                stroke-linejoin="round"
              />
            </svg>
          </span>
          <span class="tree-label">{{ baseName(mountedDir) || mountedDir }}</span>
          <span class="tree-hover-actions" @click.stop>
            <button
              type="button"
              class="icon-btn compact script-row-btn"
              title="在根目录新建 SQL 脚本"
              @click="openInlineCreate('sql', mountedDir)"
            >
              +
            </button>
            <button
              type="button"
              class="icon-btn compact script-row-btn"
              title="根目录更多操作"
              aria-label="根目录更多操作"
              @click="openRootMoreButton"
            >
              ···
            </button>
          </span>
        </div>

        <div v-if="rootExpanded">
          <FileTreeNode
            v-for="entry in filteredRootEntries"
            :key="entry.path"
            :entry="entry"
            :depth="1"
            :expanded-dirs="expandedDirs"
            :children-by-dir="childrenByDir"
            :active-file-path="activeFilePath"
            :selected-dir-path="selectedDirPath"
            :filter-text="filterText"
            @toggle-dir="emit('toggle-dir', $event)"
            @select-dir="selectedDirPath = $event"
            @open-file="emit('open-file', $event)"
            @context-menu="openEntryContextMenu"
            @quick-create-in-dir="openInlineCreate($event.kind, $event.dirPath)"
          />
          <div v-if="filteredRootEntries.length === 0" class="script-empty-dir-hint" style="padding-left: 26px">
            <span>当前目录暂无脚本</span>
            <button
              type="button"
              class="script-inline-link"
              @click="openInlineCreate('sql', mountedDir)"
            >
              新建 SQL 脚本
            </button>
          </div>
        </div>
      </template>

      <div v-else class="script-empty-card">
        <div class="script-empty-title">
          {{ activeProject ? `为「${activeProject.name}」配置脚本文件夹` : '绑定本地项目脚本文件夹' }}
        </div>
        <p class="script-empty-desc">
          像桌面 SQL IDE 一样在右侧直接管理项目 SQL 脚本与 Markdown 查询手册，支持新建、编辑、重命名、复制与删除。
        </p>
        <div class="script-empty-actions">
          <button
            v-if="activeProject"
            type="button"
            class="btn btn-primary btn-sm"
            @click="emit('init-project-scripts-dir')"
          >
            创建默认脚本目录
          </button>
          <button
            type="button"
            class="btn btn-sm"
            @click="activeProject ? emit('bind-project-folder') : emit('mount-folder')"
          >
            绑定本地文件夹...
          </button>
          <button
            type="button"
            class="btn btn-sm"
            @click="emit('open-file-dialog')"
          >
            打开单个文件
          </button>
        </div>
      </div>

      <div v-if="showRecentFiles && recentFiles.length > 0" style="margin-top: 12px">
        <div class="recent-files-header" @click="toggleRecentCollapsed">
          <span style="display: inline-flex; align-items: center; gap: 5px">
            <span class="tree-chevron">{{ recentCollapsed ? '›' : '▾' }}</span>
            <span>{{ t('recentFiles') }}</span>
            <span class="pill pill-neutral">{{ recentFiles.length }}</span>
          </span>
          <span style="display: inline-flex; align-items: center; gap: 3px" @click.stop>
            <button
              type="button"
              class="icon-btn compact"
              title="清空最近打开记录"
              @click="emit('clear-recent-files')"
            >
              清空
            </button>
            <button
              type="button"
              class="icon-btn compact"
              title="隐藏最近打开的文件"
              @click="emit('toggle-show-recent')"
            >
              ×
            </button>
          </span>
        </div>

        <template v-if="!recentCollapsed">
          <div
            v-for="rf in recentFiles"
            :key="rf"
            class="tree-row"
            style="padding-left: 14px"
            :class="{ selected: activeFilePath && pathsEqual(rf, activeFilePath) }"
            :title="rf"
            @click="emit('open-file', rf)"
          >
            <span class="tree-label">{{ baseName(rf) }}</span>
            <span class="tree-hover-actions" @click.stop>
              <button
                type="button"
                class="icon-btn compact"
                :title="`在${FILE_MANAGER_LABEL}中定位`"
                @click="emit('reveal-path', rf)"
              >
                打开位置
              </button>
              <button
                type="button"
                class="icon-btn compact"
                title="从最近记录中移除"
                @click="emit('remove-recent-file', rf)"
              >
                ×
              </button>
            </span>
          </div>
        </template>
      </div>
    </div>

    <!-- Context Menu (Teleported to body so overflow containers never clip it) -->
    <Teleport to="body">
      <div
        v-if="ctxMenu.visible && ctxMenu.entry"
        class="context-menu script-context-menu"
        role="menu"
        :style="{ left: `${ctxMenu.x}px`, top: `${ctxMenu.y}px` }"
        @click.stop
      >
        <template v-if="ctxMenu.entry.isDir">
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="openInlineCreate('sql', ctxMenu.entry.path)"
          >
            <span>新建 SQL 脚本 (.sql)</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="openInlineCreate('md', ctxMenu.entry.path)"
          >
            <span>新建 Markdown 文档 (.md)</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="openInlineCreate('dir', ctxMenu.entry.path)"
          >
            <span>新建子文件夹</span>
          </button>
          <div class="dropdown-sep" />
          <button
            v-if="!ctxMenu.isRoot"
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="openInlineRename(ctxMenu.entry)"
          >
            <span>重命名文件夹</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="closeContextMenu(); emit('refresh-dir')"
          >
            <span>刷新目录</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxCopyPath"
          >
            <span>复制路径</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxRevealPath"
          >
            <span>在{{ FILE_MANAGER_LABEL }}中显示</span>
          </button>
          <template v-if="!ctxMenu.isRoot">
            <div class="dropdown-sep" />
            <button
              type="button"
              class="dropdown-item is-danger"
              role="menuitem"
              @click="requestDeleteEntry(ctxMenu.entry)"
            >
              <span>删除文件夹...</span>
            </button>
          </template>
          <template v-else>
            <div class="dropdown-sep" />
            <button
              type="button"
              class="dropdown-item"
              role="menuitem"
              @click="closeContextMenu(); emit('bind-project-folder')"
            >
              <span>更换项目脚本文件夹...</span>
            </button>
            <button
              type="button"
              class="dropdown-item"
              role="menuitem"
              @click="closeContextMenu(); emit('close-mounted-dir')"
            >
              <span>关闭当前目录视图</span>
            </button>
          </template>
        </template>

        <template v-else>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxOpenFile"
          >
            <span>打开编辑</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="openInlineRename(ctxMenu.entry)"
          >
            <span>重命名</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxDuplicateFile"
          >
            <span>复制一份</span>
          </button>
          <div class="dropdown-sep" />
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxCopyPath"
          >
            <span>复制路径</span>
          </button>
          <button
            type="button"
            class="dropdown-item"
            role="menuitem"
            @click="handleCtxRevealPath"
          >
            <span>在{{ FILE_MANAGER_LABEL }}中显示</span>
          </button>
          <div class="dropdown-sep" />
          <button
            type="button"
            class="dropdown-item is-danger"
            role="menuitem"
            @click="requestDeleteEntry(ctxMenu.entry)"
          >
            <span>删除文件...</span>
          </button>
        </template>
      </div>
    </Teleport>
  </div>
</template>
