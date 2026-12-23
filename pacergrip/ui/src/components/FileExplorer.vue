<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { useI18n } from '../i18n';
import type { WorkspaceFileEntry, WorkspaceProject } from '../api/ipc';
import { FILE_MANAGER_LABEL } from '../utils/keymap';
import {
  buildStarterFileContent,
  ensureExtensionIfMissing,
  getPathBaseName,
  pathsEqual,
  suggestNextEntryName,
  validateScriptEntryName,
} from '../utils/projectScripts';
import FileTreeNode from './FileTreeNode.vue';
import IdeIcon from './IdeIcon.vue';
import ActionMenu, { type ActionMenuEntry } from './ActionMenu.vue';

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
const optionsMenuOpen = ref(false);
const optionsBtnRef = ref<HTMLButtonElement | null>(null);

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
  x: number | null;
  y: number | null;
  anchorEl: HTMLElement | null;
  isRoot: boolean;
  entry: WorkspaceFileEntry | null;
}

const ctxMenu = ref<ContextMenuState>({
  visible: false,
  x: null,
  y: null,
  anchorEl: null,
  isRoot: false,
  entry: null,
});

const projectRootDir = computed(() => props.activeProject?.rootDir?.trim() || '');
const isViewingProjectFolder = computed(() =>
  Boolean(projectRootDir.value && props.mountedDir && pathsEqual(props.mountedDir, projectRootDir.value)),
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
  optionsMenuOpen.value = false;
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

function openEntryContextMenu(payload: {
  entry: WorkspaceFileEntry;
  x: number;
  y: number;
  anchorEl?: HTMLElement | null;
}) {
  optionsMenuOpen.value = false;
  ctxMenu.value = {
    visible: true,
    x: payload.anchorEl ? null : payload.x,
    y: payload.anchorEl ? null : payload.y,
    anchorEl: payload.anchorEl ?? null,
    isRoot: false,
    entry: payload.entry,
  };
}

function openRootContextMenu(ev: MouseEvent) {
  ev.preventDefault();
  ev.stopPropagation();
  if (!props.mountedDir) return;
  selectedDirPath.value = props.mountedDir;
  optionsMenuOpen.value = false;
  ctxMenu.value = {
    visible: true,
    x: ev.clientX,
    y: ev.clientY,
    anchorEl: null,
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
  optionsMenuOpen.value = false;
  ctxMenu.value = {
    visible: true,
    x: null,
    y: null,
    anchorEl: ev.currentTarget as HTMLElement,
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
  ctxMenu.value.anchorEl = null;
}

// OpenIDEA-style Tool Window Options (⋮) Menu Items
const optionsMenuItems = computed<ActionMenuEntry[]>(() => {
  const items: ActionMenuEntry[] = [];
  if (props.mountedDir) {
    items.push(
      { kind: 'header', label: '新建脚本与目录' },
      {
        id: 'new-sql',
        label: '新建 SQL 脚本 (.sql)',
        icon: 'file-plus',
        run: () => void openInlineCreate('sql'),
      },
      {
        id: 'new-md',
        label: '新建 Markdown 文档 (.md)',
        icon: 'file-md',
        run: () => void openInlineCreate('md'),
      },
      {
        id: 'new-dir',
        label: '新建子文件夹',
        icon: 'folder-plus',
        run: () => void openInlineCreate('dir'),
      },
      { kind: 'separator' },
    );
  }

  items.push({ kind: 'header', label: '项目脚本目录' });
  items.push({
    id: 'bind-dir',
    label: '绑定 / 更换项目脚本文件夹...',
    icon: 'folder',
    run: () => emit('bind-project-folder'),
  });
  if (props.activeProject && !projectRootDir.value) {
    items.push({
      id: 'init-dir',
      label: '创建项目默认脚本目录',
      icon: 'folder-plus',
      run: () => emit('init-project-scripts-dir'),
    });
  }
  if (props.activeProject && projectRootDir.value) {
    items.push({
      id: 'unbind-dir',
      label: '解除项目脚本目录绑定',
      run: () => emit('unbind-project-folder'),
    });
  }
  items.push(
    {
      id: 'open-file',
      label: '打开本地文件 (.sql / .md)...',
      run: () => emit('open-file-dialog'),
    },
    {
      id: 'mount-other',
      label: '临时浏览其他本地文件夹...',
      run: () => emit('mount-folder'),
    },
  );
  if (props.workspaceDir) {
    items.push({
      id: 'open-ws',
      label: '打开工作空间目录',
      run: () => emit('open-workspace-dir'),
    });
  }
  if (props.showDemoManual !== false) {
    items.push({
      id: 'open-demo',
      label: '打开示例查询手册 (.md)',
      icon: 'file-md',
      run: () => emit('open-demo-md'),
    });
  }

  items.push(
    { kind: 'separator' },
    { kind: 'header', label: '视图与停靠' },
    {
      id: 'reveal-dir',
      label: `在${FILE_MANAGER_LABEL}中显示`,
      icon: 'external',
      disabled: !props.activeFilePath && !props.mountedDir,
      run: () => emit('reveal-path', props.activeFilePath || props.mountedDir),
    },
    {
      id: 'locate',
      label: '定位当前打开的文件',
      icon: 'locate',
      disabled: !props.activeFilePath,
      run: () => emit('locate-active-file'),
    },
    {
      id: 'collapse-all',
      label: '全部折叠目录树',
      icon: 'collapse-all',
      run: () => emit('collapse-all-dirs'),
    },
    {
      id: 'toggle-recent',
      label: '显示最近打开的文件',
      checked: props.showRecentFiles,
      run: () => emit('toggle-show-recent'),
    },
    { kind: 'separator' },
    {
      id: 'dock-side',
      label: props.dockSide === 'right' ? '移至左侧停靠' : '移至右侧停靠',
      icon: props.dockSide === 'right' ? 'dock-left' : 'dock-right',
      run: () => emit('toggle-dock-side'),
    },
    {
      id: 'hide-panel',
      label: '隐藏面板',
      icon: 'hide',
      run: () => emit('minimize-panel'),
    },
  );
  return items;
});

// OpenIDEA-style Row / Context Action Menu Items
const ctxMenuItems = computed<ActionMenuEntry[]>(() => {
  const entry = ctxMenu.value.entry;
  if (!entry) return [];
  if (entry.isDir) {
    const items: ActionMenuEntry[] = [
      {
        id: 'ctx-new-sql',
        label: '新建 SQL 脚本 (.sql)',
        icon: 'file-plus',
        run: () => void openInlineCreate('sql', entry.path),
      },
      {
        id: 'ctx-new-md',
        label: '新建 Markdown 文档 (.md)',
        icon: 'file-md',
        run: () => void openInlineCreate('md', entry.path),
      },
      {
        id: 'ctx-new-dir',
        label: '新建子文件夹',
        icon: 'folder-plus',
        run: () => void openInlineCreate('dir', entry.path),
      },
      { kind: 'separator' },
    ];
    if (!ctxMenu.value.isRoot) {
      items.push({
        id: 'ctx-rename-dir',
        label: '重命名文件夹',
        icon: 'edit',
        run: () => void openInlineRename(entry),
      });
    }
    items.push(
      {
        id: 'ctx-refresh',
        label: '刷新目录',
        icon: 'refresh',
        run: () => emit('refresh-dir'),
      },
      {
        id: 'ctx-copy-path',
        label: '复制路径',
        icon: 'copy',
        run: () => emit('copy-path', entry.path),
      },
      {
        id: 'ctx-reveal',
        label: `在${FILE_MANAGER_LABEL}中显示`,
        icon: 'external',
        run: () => emit('reveal-path', entry.path),
      },
    );
    if (!ctxMenu.value.isRoot) {
      items.push(
        { kind: 'separator' },
        {
          id: 'ctx-del-dir',
          label: '删除文件夹...',
          icon: 'trash',
          danger: true,
          run: () => requestDeleteEntry(entry),
        },
      );
    } else {
      items.push(
        { kind: 'separator' },
        {
          id: 'ctx-rebind',
          label: '更换项目脚本文件夹...',
          icon: 'folder',
          run: () => emit('bind-project-folder'),
        },
        {
          id: 'ctx-close-root',
          label: '关闭当前目录视图',
          run: () => emit('close-mounted-dir'),
        },
      );
    }
    return items;
  }

  return [
    {
      id: 'ctx-open-file',
      label: '打开编辑',
      icon: 'file-plus',
      run: () => emit('open-file', entry.path),
    },
    {
      id: 'ctx-rename-file',
      label: '重命名',
      icon: 'edit',
      run: () => void openInlineRename(entry),
    },
    {
      id: 'ctx-dup-file',
      label: '复制一份',
      icon: 'copy',
      run: () => emit('duplicate-file', entry.path),
    },
    { kind: 'separator' },
    {
      id: 'ctx-copy-file-path',
      label: '复制路径',
      run: () => emit('copy-path', entry.path),
    },
    {
      id: 'ctx-reveal-file',
      label: `在${FILE_MANAGER_LABEL}中显示`,
      icon: 'external',
      run: () => emit('reveal-path', entry.path),
    },
    { kind: 'separator' },
    {
      id: 'ctx-del-file',
      label: '删除文件...',
      icon: 'trash',
      danger: true,
      run: () => requestDeleteEntry(entry),
    },
  ];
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
    <!-- OpenIDEA Tool Window Header: Title + Quiet Icon Actions + ⋮ Options + — Hide -->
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
          class="oi-icon-btn"
          :title="`在 ${baseName(activeTargetDir)} 中新建 SQL 脚本`"
          aria-label="新建 SQL 脚本"
          @click="openInlineCreate('sql')"
        >
          <IdeIcon name="file-plus" :size="15" />
        </button>
        <button
          v-if="mountedDir"
          type="button"
          class="oi-icon-btn"
          :title="`在 ${baseName(activeTargetDir)} 中新建子文件夹`"
          aria-label="新建子文件夹"
          @click="openInlineCreate('dir')"
        >
          <IdeIcon name="folder-plus" :size="15" />
        </button>
        <button
          v-if="mountedDir"
          type="button"
          class="oi-icon-btn"
          :disabled="!activeFilePath"
          title="在脚本树中定位当前文件"
          aria-label="定位当前文件"
          @click="emit('locate-active-file')"
        >
          <IdeIcon name="locate" :size="15" />
        </button>
        <button
          v-if="mountedDir"
          type="button"
          class="oi-icon-btn"
          :title="t('btnRefresh')"
          aria-label="刷新目录"
          @click="emit('refresh-dir')"
        >
          <IdeIcon name="refresh" :size="15" />
        </button>
        <button
          ref="optionsBtnRef"
          type="button"
          class="oi-icon-btn"
          :class="{ active: optionsMenuOpen }"
          aria-haspopup="menu"
          :aria-expanded="optionsMenuOpen"
          title="项目脚本选项 (更多操作与布局)"
          aria-label="项目脚本更多选项"
          @click.stop="closeContextMenu(); optionsMenuOpen = !optionsMenuOpen"
        >
          <IdeIcon name="more-vertical" :size="15" />
        </button>
        <button
          type="button"
          class="oi-icon-btn"
          title="隐藏项目脚本面板"
          aria-label="隐藏项目脚本面板"
          @click="emit('minimize-panel')"
        >
          <IdeIcon name="hide" :size="15" />
        </button>
      </div>
    </div>

    <!-- Slim Project Context Row -->
    <div v-if="activeProject" class="project-scripts-bar">
      <div class="project-scripts-meta">
        <span class="project-scripts-name" :title="projectRootDir || '尚未绑定项目脚本文件夹'">
          {{ activeProject.name }}
        </span>
        <span v-if="isViewingProjectFolder" class="script-bound-pill">项目目录</span>
        <button
          v-else-if="projectRootDir"
          type="button"
          class="oi-chip-btn is-accent"
          :title="`切回项目脚本目录: ${projectRootDir}`"
          @click="emit('switch-to-project-folder')"
        >
          切回项目目录
        </button>
        <span v-else class="script-unbound-hint">未绑定</span>
      </div>
      <div class="project-scripts-actions">
        <button
          v-if="!projectRootDir"
          type="button"
          class="oi-chip-btn is-accent"
          title="为当前项目一键创建默认脚本目录"
          @click="emit('init-project-scripts-dir')"
        >
          初始化
        </button>
        <button
          type="button"
          class="oi-chip-btn"
          :title="projectRootDir ? `更换项目脚本文件夹 (${projectRootDir})` : '绑定本地文件夹作为当前项目的脚本目录'"
          @click="emit('bind-project-folder')"
        >
          {{ projectRootDir ? '换目录' : '绑定目录' }}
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

    <!-- OpenIDEA Leading-Icon Search Field -->
    <div class="tw-search">
      <div class="oi-search-wrap">
        <span class="oi-search-icon"><IdeIcon name="search" :size="14" /></span>
        <input v-model="filterText" class="field oi-search-input" placeholder="筛选项目脚本 (.sql / .md)..." />
      </div>
    </div>

    <div ref="bodyEl" class="tw-body">
      <template v-if="mountedDir">
        <!-- Root Project / Mounted Folder Row -->
        <div
          class="tree-row script-root-row"
          :class="{
            'dir-target': pathsEqual(mountedDir, selectedDirPath),
            'menu-open': ctxMenu.visible && ctxMenu.isRoot,
          }"
          style="padding-left: 6px; font-weight: 600"
          :title="mountedDir"
          @click="selectedDirPath = mountedDir; emit('toggle-root-dir')"
          @contextmenu="openRootContextMenu"
        >
          <span class="tree-chevron">{{ rootExpanded ? '▾' : '›' }}</span>
          <span class="script-folder-glyph is-root" aria-hidden="true">
            <IdeIcon name="folder" :size="14" />
          </span>
          <span class="tree-label">{{ baseName(mountedDir) || mountedDir }}</span>
          <span class="oi-row-actions" @click.stop>
            <button
              type="button"
              class="oi-icon-btn xs"
              title="在根目录新建 SQL 脚本"
              aria-label="在根目录新建 SQL 脚本"
              @click="openInlineCreate('sql', mountedDir)"
            >
              <IdeIcon name="plus" :size="13" />
            </button>
            <button
              type="button"
              class="oi-icon-btn xs"
              :aria-expanded="ctxMenu.visible && ctxMenu.isRoot"
              aria-haspopup="menu"
              title="根目录更多操作"
              aria-label="根目录更多操作"
              @click="openRootMoreButton"
            >
              <IdeIcon name="more-horizontal" :size="14" />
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
            :active-menu-path="ctxMenu.visible && !ctxMenu.isRoot ? ctxMenu.entry?.path ?? null : null"
            @toggle-dir="emit('toggle-dir', $event)"
            @select-dir="selectedDirPath = $event"
            @open-file="emit('open-file', $event)"
            @context-menu="openEntryContextMenu"
            @quick-create-in-dir="openInlineCreate($event.kind, $event.dirPath)"
          />
          <div v-if="filteredRootEntries.length === 0" class="script-empty-dir-hint" style="padding-left: 24px">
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
          在右侧直接管理项目 SQL 脚本与 Markdown 手册，支持新建、编辑、重命名、复制与删除。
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

      <div v-if="showRecentFiles && recentFiles.length > 0" style="margin-top: 10px">
        <div class="recent-files-header" @click="toggleRecentCollapsed">
          <span style="display: inline-flex; align-items: center; gap: 5px">
            <span class="tree-chevron">{{ recentCollapsed ? '›' : '▾' }}</span>
            <span>{{ t('recentFiles') }}</span>
            <span class="pill pill-neutral">{{ recentFiles.length }}</span>
          </span>
          <span style="display: inline-flex; align-items: center; gap: 2px" @click.stop>
            <button
              type="button"
              class="oi-chip-btn"
              title="清空最近打开记录"
              @click="emit('clear-recent-files')"
            >
              清空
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
            <span class="oi-row-actions" @click.stop>
              <button
                type="button"
                class="oi-icon-btn xs"
                :title="`在${FILE_MANAGER_LABEL}中定位`"
                @click="emit('reveal-path', rf)"
              >
                <IdeIcon name="external" :size="13" />
              </button>
              <button
                type="button"
                class="oi-icon-btn xs"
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

    <!-- OpenIDEA Tool Window Options Menu (⋮) -->
    <ActionMenu
      :open="optionsMenuOpen"
      :anchor-el="optionsBtnRef"
      align="end"
      :items="optionsMenuItems"
      :min-width="224"
      @close="optionsMenuOpen = false"
    />

    <!-- OpenIDEA Row / Tree Context Menu (⋯ / Right-Click) -->
    <ActionMenu
      :open="ctxMenu.visible"
      :anchor-el="ctxMenu.anchorEl"
      :x="ctxMenu.x"
      :y="ctxMenu.y"
      align="end"
      :items="ctxMenuItems"
      :min-width="208"
      @close="closeContextMenu"
    />
  </div>
</template>
