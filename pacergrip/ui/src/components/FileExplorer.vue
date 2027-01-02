<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { useI18n } from '../i18n';
import {
  gitWorkspaceCommit,
  gitWorkspaceDiff,
  gitWorkspaceStatus,
  isNativeRuntime,
  pickDirectoryToMount,
  type GitWorkspaceFileDto,
  type GitWorkspaceStatusDto,
  type WorkspaceFileEntry,
  type WorkspaceProject,
} from '../api/ipc';
import {
  addAttachedExternalDir,
  loadAttachedExternalDirs,
  loadLocalScratches,
  removeAttachedExternalDir,
  saveLocalScratches,
  suggestNextScratchName,
  type AttachedExternalDirItem,
  type ScratchFileMeta,
} from '../utils/datagripWorkbenchTools';
import { FILE_MANAGER_LABEL } from '../utils/keymap';
import {
  buildStarterFileContent,
  ensureExtensionIfMissing,
  getPathBaseName,
  normalizeFsPath,
  pathsEqual,
  suggestNextEntryName,
  validateScriptEntryName,
} from '../utils/projectScripts';
import { isDirectQueryableDataFile } from '../utils/omniStudioTools';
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
  scratches?: ScratchFileMeta[];
  attachedDirs?: Array<{ path: string; name?: string }>;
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
  (e: 'create-scratch', payload: { fileName: string; initialContent: string }): void;
  (e: 'open-scratch', scratch: ScratchFileMeta): void;
  (e: 'delete-scratch', id: string): void;
  (e: 'attach-external-dir', dirPath?: string): void;
  (e: 'detach-external-dir', dirPath: string): void;
  (e: 'open-attached-dir', dirPath: string): void;
  (e: 'run-sql-script-stream', filePath: string): void;
  (e: 'direct-query-data-file', filePath: string): void;
}>();

const { t } = useI18n();
const filterText = ref('');
const recentCollapsed = ref<boolean>(localStorage.getItem('pacer.recentFilesCollapsed') === '1');
const bodyEl = ref<HTMLDivElement | null>(null);
const selectedDirPath = ref<string>('');
const optionsMenuOpen = ref(false);
const optionsBtnRef = ref<HTMLButtonElement | null>(null);

// ==================== Scratches & Attached External Dirs ====================
const scratchesCollapsed = ref(false);
const attachedDirsCollapsed = ref(false);
const localScratches = ref<ScratchFileMeta[]>(loadLocalScratches());
const localAttachedDirs = ref<AttachedExternalDirItem[]>(loadAttachedExternalDirs());

const effectiveScratches = computed<ScratchFileMeta[]>(() => {
  const src = props.scratches ?? localScratches.value;
  const q = filterText.value.trim().toLowerCase();
  if (!q) return src;
  return src.filter((s) => s.name.toLowerCase().includes(q));
});

const effectiveAttachedDirs = computed<AttachedExternalDirItem[]>(() => {
  const merged = new Map<string, AttachedExternalDirItem>();
  for (const d of localAttachedDirs.value) {
    merged.set(normalizeFsPath(d.path).toLowerCase(), d);
  }
  for (const d of props.attachedDirs ?? []) {
    const key = normalizeFsPath(d.path).toLowerCase();
    if (!merged.has(key)) {
      merged.set(key, {
        path: d.path,
        name: d.name || baseName(d.path),
        addedAt: Date.now(),
      });
    }
  }
  const list = Array.from(merged.values());
  const q = filterText.value.trim().toLowerCase();
  if (!q) return list;
  return list.filter(
    (d) => d.name.toLowerCase().includes(q) || d.path.toLowerCase().includes(q),
  );
});

function isSqlScriptFile(filePath: string): boolean {
  return /\.(?:sql|ddl|dml|psql)$/i.test(filePath.trim());
}

function handleCreateScratch() {
  const existingNames = (props.scratches ?? localScratches.value).map((s) => s.name);
  const fileName = suggestNextScratchName(existingNames);
  const initialContent = `-- 临时草稿 ${fileName}（独立存放，不污染项目 Git 仓库）\nSELECT 1 AS ok;\n`;
  if (props.scratches === undefined) {
    const next: ScratchFileMeta[] = [
      {
        id: `scratch_${Date.now().toString(36)}`,
        name: fileName,
        updatedAt: new Date().toISOString().slice(0, 16).replace('T', ' '),
      },
      ...localScratches.value,
    ];
    localScratches.value = next;
    saveLocalScratches(next);
  }
  scratchesCollapsed.value = false;
  emit('create-scratch', { fileName, initialContent });
}

function handleOpenScratch(item: ScratchFileMeta) {
  if (item.path) {
    emit('open-file', item.path);
  }
  emit('open-scratch', item);
}

function handleDeleteScratch(id: string) {
  if (props.scratches === undefined) {
    localScratches.value = localScratches.value.filter((s) => s.id !== id);
    saveLocalScratches(localScratches.value);
  }
  emit('delete-scratch', id);
}

async function handleAttachExternalDir() {
  if (isNativeRuntime()) {
    try {
      const picked = await pickDirectoryToMount();
      if (picked) {
        localAttachedDirs.value = addAttachedExternalDir(picked);
        attachedDirsCollapsed.value = false;
        emit('attach-external-dir', picked);
        return;
      }
      return;
    } catch {
      // Fall back to parent handler
    }
  }
  emit('attach-external-dir');
}

function handleDetachExternalDir(dirPath: string) {
  localAttachedDirs.value = removeAttachedExternalDir(dirPath);
  emit('detach-external-dir', dirPath);
}

function handleOpenAttachedDir(dirPath: string) {
  emit('open-attached-dir', dirPath);
}

// ==================== Workspace Git Integration State ====================
const gitStatus = ref<GitWorkspaceStatusDto>({
  isGitRepo: false,
  branch: '',
  ahead: 0,
  behind: 0,
  files: [],
});
const gitLoading = ref(false);
const gitChangesExpanded = ref(true);
const gitModalOpen = ref(false);
const gitDiffTargetFile = ref<string | null>(null);
const gitDiffText = ref('');
const gitDiffLoading = ref(false);
const gitSelectedFiles = ref<Record<string, boolean>>({});
const gitCommitMessage = ref('');
const gitCommitting = ref(false);
const gitFeedback = ref<{ kind: 'ok' | 'err'; text: string } | null>(null);

function normalizeGitBadge(rawStatus: string): 'M' | 'A' | '?' | 'D' | 'R' {
  const s = (rawStatus || '').trim();
  if (s.includes('?')) return '?';
  if (s.includes('A')) return 'A';
  if (s.includes('D')) return 'D';
  if (s.includes('R')) return 'R';
  return 'M';
}

function joinMountedAndRel(rootDir: string, relPath: string): string {
  const root = normalizeFsPath(rootDir);
  const rel = relPath.replace(/\\/g, '/').replace(/^\/+/, '');
  if (!root) return rel;
  if (rel.toLowerCase().startsWith(root.toLowerCase())) return normalizeFsPath(rel);
  return `${root}/${rel}`;
}

const gitStatusByAbsPath = computed<Map<string, { badge: string; file: GitWorkspaceFileDto }>>(() => {
  const map = new Map<string, { badge: string; file: GitWorkspaceFileDto }>();
  if (!gitStatus.value.isGitRepo || !props.mountedDir) return map;
  for (const f of gitStatus.value.files) {
    const abs = joinMountedAndRel(props.mountedDir, f.path).toLowerCase();
    map.set(abs, { badge: normalizeGitBadge(f.status), file: f });
  }
  return map;
});

function syncGitTreeBadges() {
  if (!bodyEl.value) return;
  const lookup = gitStatusByAbsPath.value;
  const rows = bodyEl.value.querySelectorAll<HTMLElement>('[data-file-path]');
  for (const row of rows) {
    const rawPath = row.dataset.filePath ?? '';
    const norm = normalizeFsPath(rawPath).toLowerCase();
    const hit = lookup.get(norm);
    if (hit) {
      row.setAttribute('data-git-status', hit.badge);
    } else {
      row.removeAttribute('data-git-status');
    }
  }
}

async function refreshGitStatus() {
  const dir = props.mountedDir?.trim();
  if (!dir) {
    gitStatus.value = { isGitRepo: false, branch: '', ahead: 0, behind: 0, files: [] };
    await nextTick();
    syncGitTreeBadges();
    return;
  }
  gitLoading.value = true;
  try {
    const res = await gitWorkspaceStatus(dir);
    gitStatus.value = res ?? { isGitRepo: false, branch: '', ahead: 0, behind: 0, files: [] };
    const nextSel: Record<string, boolean> = {};
    for (const f of gitStatus.value.files) {
      nextSel[f.path] = gitSelectedFiles.value[f.path] ?? true;
    }
    gitSelectedFiles.value = nextSel;
  } catch {
    gitStatus.value = { isGitRepo: false, branch: '', ahead: 0, behind: 0, files: [] };
  } finally {
    gitLoading.value = false;
    await nextTick();
    syncGitTreeBadges();
  }
}

async function loadGitDiff(filePath: string | null) {
  if (!props.mountedDir) return;
  gitDiffTargetFile.value = filePath;
  gitDiffLoading.value = true;
  gitFeedback.value = null;
  try {
    const diff = await gitWorkspaceDiff(props.mountedDir, filePath);
    gitDiffText.value = diff || '';
  } catch (err) {
    gitDiffText.value = '';
    gitFeedback.value = {
      kind: 'err',
      text: err instanceof Error ? err.message : String(err),
    };
  } finally {
    gitDiffLoading.value = false;
  }
}

async function openGitDiffModal(filePath: string | null = null) {
  gitModalOpen.value = true;
  gitFeedback.value = null;
  if (!gitStatus.value.isGitRepo) {
    await refreshGitStatus();
  }
  await loadGitDiff(filePath);
}

const gitDiffLines = computed(() => {
  if (!gitDiffText.value) return [];
  return gitDiffText.value.split(/\r?\n/).map((line, idx) => {
    let kind: 'meta' | 'hunk' | 'add' | 'del' | 'ctx' = 'ctx';
    if (line.startsWith('diff --git') || line.startsWith('---') || line.startsWith('+++') || line.startsWith('index ')) {
      kind = 'meta';
    } else if (line.startsWith('@@')) {
      kind = 'hunk';
    } else if (line.startsWith('+')) {
      kind = 'add';
    } else if (line.startsWith('-')) {
      kind = 'del';
    }
    return { idx, kind, text: line };
  });
});

const selectedGitFilePaths = computed(() =>
  gitStatus.value.files.filter((f) => gitSelectedFiles.value[f.path]).map((f) => f.path),
);

async function submitGitCommit() {
  if (!props.mountedDir || gitCommitting.value) return;
  const msg = gitCommitMessage.value.trim();
  if (!msg) {
    gitFeedback.value = { kind: 'err', text: '请输入提交说明（Commit Message）' };
    return;
  }
  const filesToCommit = selectedGitFilePaths.value;
  if (gitStatus.value.files.length > 0 && filesToCommit.length === 0) {
    gitFeedback.value = { kind: 'err', text: '请至少勾选一个待提交文件' };
    return;
  }
  gitCommitting.value = true;
  gitFeedback.value = null;
  try {
    const out = await gitWorkspaceCommit(
      props.mountedDir,
      msg,
      filesToCommit.length > 0 ? filesToCommit : undefined,
    );
    gitCommitMessage.value = '';
    gitFeedback.value = { kind: 'ok', text: out?.trim() || 'Git 提交成功' };
    await refreshGitStatus();
    await loadGitDiff(null);
  } catch (err) {
    gitFeedback.value = {
      kind: 'err',
      text: err instanceof Error ? err.message : String(err),
    };
  } finally {
    gitCommitting.value = false;
  }
}

function handleRefreshAll() {
  emit('refresh-dir');
  void refreshGitStatus();
}

function openGitFileInEditor(relPath: string) {
  if (!props.mountedDir) return;
  emit('open-file', joinMountedAndRel(props.mountedDir, relPath));
}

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
    void refreshGitStatus();
  },
  { immediate: true },
);

watch(
  [() => props.rootEntries, () => props.childrenByDir, () => props.expandedDirs, filterText],
  async () => {
    await nextTick();
    syncGitTreeBadges();
  },
  { deep: true },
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

  const fileItems: ActionMenuEntry[] = [
    {
      id: 'ctx-open-file',
      label: '打开编辑',
      icon: 'file-plus',
      run: () => emit('open-file', entry.path),
    },
  ];
  if (isSqlScriptFile(entry.path)) {
    fileItems.push({
      id: 'ctx-run-sql-stream',
      label: '流式执行大脚本 (Run SQL Script...)',
      icon: 'play-all',
      run: () => emit('run-sql-script-stream', entry.path),
    });
  }
  if (isDirectQueryableDataFile(entry.path)) {
    fileItems.push({
      id: 'ctx-direct-query-file',
      label: '直查数据文件',
      icon: 'database',
      run: () => emit('direct-query-data-file', entry.path),
    });
  }
  fileItems.push(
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
  );
  if (gitStatus.value.isGitRepo) {
    const absLow = normalizeFsPath(entry.path).toLowerCase();
    const hit = gitStatusByAbsPath.value.get(absLow);
    fileItems.push({
      id: 'ctx-git-diff',
      label: hit ? `查看 Git Diff (${hit.badge})` : '查看 Git Diff',
      icon: 'split',
      run: () => void openGitDiffModal(hit?.file.path ?? entry.path),
    });
  }
  fileItems.push(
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
  );
  return fileItems;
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

defineExpose({ scrollToActiveFile, refreshGitStatus, openGitDiffModal });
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
          @click="handleRefreshAll"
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

    <!-- Git Workspace Branch & Changes Bar -->
    <div v-if="mountedDir && gitStatus.isGitRepo" class="git-ws-bar">
      <div class="git-ws-left">
        <span class="git-branch-pill" :title="`当前 Git 分支：${gitStatus.branch || 'HEAD'}`">
          ⎇ {{ gitStatus.branch || 'HEAD' }}
        </span>
        <span v-if="gitStatus.ahead > 0 || gitStatus.behind > 0" class="git-sync-pill">
          <template v-if="gitStatus.ahead > 0">↑{{ gitStatus.ahead }}</template>
          <template v-if="gitStatus.behind > 0">↓{{ gitStatus.behind }}</template>
        </span>
        <span
          class="git-dirty-pill"
          :class="{ clean: gitStatus.files.length === 0 }"
          :title="gitStatus.files.length > 0 ? `${gitStatus.files.length} 个文件有未提交改动` : '工作区干净'"
        >
          {{ gitStatus.files.length > 0 ? `${gitStatus.files.length} 改动` : '干净' }}
        </span>
      </div>
      <div class="git-ws-actions">
        <button
          type="button"
          class="oi-chip-btn"
          :disabled="gitLoading"
          title="刷新 Git 状态"
          @click="refreshGitStatus"
        >
          {{ gitLoading ? '刷新中' : '同步' }}
        </button>
        <button
          type="button"
          class="oi-chip-btn is-accent"
          title="查看统一 Diff 并提交变更"
          @click="openGitDiffModal(null)"
        >
          Diff / 提交
        </button>
      </div>
    </div>

    <!-- Collapsible Git Changed Files Quick List -->
    <div v-if="mountedDir && gitStatus.isGitRepo && gitStatus.files.length > 0" class="git-changes-panel">
      <div class="git-changes-head" @click="gitChangesExpanded = !gitChangesExpanded">
        <span>{{ gitChangesExpanded ? '▾' : '›' }} 未提交变更 ({{ gitStatus.files.length }})</span>
        <button
          type="button"
          class="git-mini-link"
          @click.stop="openGitDiffModal(null)"
        >
          全部 Diff
        </button>
      </div>
      <div v-if="gitChangesExpanded" class="git-changes-list">
        <div
          v-for="gf in gitStatus.files"
          :key="gf.path"
          class="git-change-row"
          :title="`${gf.path} (${gf.status})`"
          @click="openGitDiffModal(gf.path)"
        >
          <span class="git-status-badge" :class="`is-${normalizeGitBadge(gf.status) === '?' ? 'U' : normalizeGitBadge(gf.status)}`">
            {{ normalizeGitBadge(gf.status) }}
          </span>
          <span class="git-change-path">{{ gf.path }}</span>
          <button
            type="button"
            class="git-row-open-btn"
            title="在编辑器中打开"
            @click.stop="openGitFileInEditor(gf.path)"
          >
            打开
          </button>
        </div>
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

      <!-- Global Scratches Section (Isolated from Project Git Repo) -->
      <div class="fe-extra-section">
        <div class="recent-files-header" @click="scratchesCollapsed = !scratchesCollapsed">
          <span style="display: inline-flex; align-items: center; gap: 5px">
            <span class="tree-chevron">{{ scratchesCollapsed ? '›' : '▾' }}</span>
            <span>临时草稿 (Scratches)</span>
            <span class="pill pill-neutral">{{ effectiveScratches.length }}</span>
          </span>
          <span style="display: inline-flex; align-items: center; gap: 2px" @click.stop>
            <button
              type="button"
              class="oi-chip-btn is-accent"
              title="新建独立 SQL 临时草稿（不污染当前项目 Git 仓库）"
              @click="handleCreateScratch"
            >
              + 新建草稿
            </button>
          </span>
        </div>

        <template v-if="!scratchesCollapsed">
          <div v-if="effectiveScratches.length === 0" class="fe-section-empty">
            暂无临时草稿，点击「+ 新建草稿」快速创建 scratch_1.sql
          </div>
          <div
            v-for="sc in effectiveScratches"
            :key="sc.id"
            class="tree-row"
            style="padding-left: 14px"
            :class="{ selected: Boolean(sc.path && activeFilePath && pathsEqual(sc.path, activeFilePath)) }"
            :title="sc.path || `${sc.name}（独立草稿，不进入 Git 变更）`"
            @click="handleOpenScratch(sc)"
          >
            <span class="fe-scratch-pill">SQL</span>
            <span class="tree-label">{{ sc.name }}</span>
            <span class="oi-row-actions" @click.stop>
              <button
                v-if="sc.path && isSqlScriptFile(sc.path)"
                type="button"
                class="oi-icon-btn xs"
                title="流式执行大脚本"
                @click="emit('run-sql-script-stream', sc.path)"
              >
                <IdeIcon name="play-all" :size="12" />
              </button>
              <button
                type="button"
                class="oi-icon-btn xs"
                title="删除此草稿"
                @click="handleDeleteScratch(sc.id)"
              >
                ×
              </button>
            </span>
          </div>
        </template>
      </div>

      <!-- Attached External Directories Section (Persisted to localStorage) -->
      <div class="fe-extra-section">
        <div class="recent-files-header" @click="attachedDirsCollapsed = !attachedDirsCollapsed">
          <span style="display: inline-flex; align-items: center; gap: 5px">
            <span class="tree-chevron">{{ attachedDirsCollapsed ? '›' : '▾' }}</span>
            <span>已挂载外部目录 (Attached Dirs)</span>
            <span class="pill pill-neutral">{{ effectiveAttachedDirs.length }}</span>
          </span>
          <span style="display: inline-flex; align-items: center; gap: 2px" @click.stop>
            <button
              type="button"
              class="oi-chip-btn"
              title="挂载外部本地脚本目录（持久化记忆，多目录快速切换）"
              @click="handleAttachExternalDir"
            >
              + 挂载目录
            </button>
          </span>
        </div>

        <template v-if="!attachedDirsCollapsed">
          <div v-if="effectiveAttachedDirs.length === 0" class="fe-section-empty">
            可挂载多个外部 SQL 目录以便跨项目快速切换
          </div>
          <div
            v-for="adir in effectiveAttachedDirs"
            :key="adir.path"
            class="tree-row"
            style="padding-left: 14px"
            :class="{ selected: Boolean(mountedDir && pathsEqual(adir.path, mountedDir)) }"
            :title="adir.path"
            @click="handleOpenAttachedDir(adir.path)"
          >
            <span class="script-folder-glyph" aria-hidden="true">
              <IdeIcon name="folder" :size="13" />
            </span>
            <span class="tree-label">{{ adir.name }}</span>
            <span class="oi-row-actions" @click.stop>
              <button
                type="button"
                class="oi-icon-btn xs"
                :title="`在${FILE_MANAGER_LABEL}中显示`"
                @click="emit('reveal-path', adir.path)"
              >
                <IdeIcon name="external" :size="12" />
              </button>
              <button
                type="button"
                class="oi-icon-btn xs"
                title="移除此挂载目录"
                @click="handleDetachExternalDir(adir.path)"
              >
                ×
              </button>
            </span>
          </div>
        </template>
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

    <!-- Unified Git Diff & Commit Modal -->
    <div
      v-if="gitModalOpen"
      class="git-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="Git 变更对比与提交"
      @keydown.esc.prevent="gitModalOpen = false"
      @mousedown.self="gitModalOpen = false"
    >
      <div class="git-modal">
        <header class="git-modal-header">
          <div class="git-modal-title-group">
            <span class="git-modal-title">Git 变更对比与提交</span>
            <span class="git-branch-pill">⎇ {{ gitStatus.branch || 'HEAD' }}</span>
            <span class="git-modal-count">{{ gitStatus.files.length }} 个变更文件</span>
          </div>
          <div class="git-modal-head-ops">
            <button type="button" class="git-m-btn" @click="refreshGitStatus(); loadGitDiff(gitDiffTargetFile)">
              刷新
            </button>
            <button type="button" class="git-m-close" aria-label="关闭" @click="gitModalOpen = false">
              ×
            </button>
          </div>
        </header>

        <div class="git-modal-body">
          <aside class="git-file-sidebar">
            <button
              type="button"
              class="git-side-item"
              :class="{ active: gitDiffTargetFile === null }"
              @click="loadGitDiff(null)"
            >
              <span>全部变更文件</span>
              <span class="git-side-count">{{ gitStatus.files.length }}</span>
            </button>
            <div v-if="gitStatus.files.length === 0" class="git-side-empty">
              当前工作区无未提交修改
            </div>
            <div
              v-for="gf in gitStatus.files"
              :key="gf.path"
              class="git-side-file-row"
              :class="{ active: gitDiffTargetFile === gf.path }"
              @click="loadGitDiff(gf.path)"
            >
              <input
                v-model="gitSelectedFiles[gf.path]"
                type="checkbox"
                @click.stop
              />
              <span
                class="git-status-badge"
                :class="`is-${normalizeGitBadge(gf.status) === '?' ? 'U' : normalizeGitBadge(gf.status)}`"
              >
                {{ normalizeGitBadge(gf.status) }}
              </span>
              <span class="git-side-path" :title="gf.path">{{ gf.path }}</span>
            </div>
          </aside>

          <section class="git-diff-viewer">
            <div class="git-diff-bar">
              <span>{{ gitDiffTargetFile ? `Diff: ${gitDiffTargetFile}` : '统一 Diff 视图（全部变更）' }}</span>
            </div>
            <div v-if="gitDiffLoading" class="git-diff-empty">正在读取 Git Diff...</div>
            <div v-else-if="gitDiffLines.length === 0" class="git-diff-empty">
              暂无差异内容（新建未跟踪文件提交后将自动纳入版本记录）
            </div>
            <div v-else class="git-diff-scroll">
              <div
                v-for="dl in gitDiffLines"
                :key="dl.idx"
                class="git-diff-line"
                :class="`is-${dl.kind}`"
              >
                {{ dl.text || ' ' }}
              </div>
            </div>
          </section>
        </div>

        <footer class="git-modal-footer">
          <div v-if="gitFeedback" class="git-feedback" :class="`is-${gitFeedback.kind}`">
            {{ gitFeedback.text }}
          </div>
          <div class="git-commit-row">
            <input
              v-model="gitCommitMessage"
              class="git-commit-input"
              placeholder="输入 Commit Message，例如：feat: 新增月度对账报表 SQL 脚本"
              @keydown.ctrl.enter.prevent="submitGitCommit"
              @keydown.meta.enter.prevent="submitGitCommit"
            />
            <button
              type="button"
              class="git-m-btn primary"
              :disabled="gitCommitting || !gitCommitMessage.trim()"
              @click="submitGitCommit"
            >
              {{ gitCommitting ? '提交中...' : `一键提交 (${selectedGitFilePaths.length})` }}
            </button>
          </div>
        </footer>
      </div>
    </div>
  </div>
</template>

<style scoped>
.git-ws-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 5px 8px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
  font-size: 11px;
}

.git-ws-left,
.git-ws-actions {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}

.git-branch-pill {
  max-width: 115px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 600;
}

.git-sync-pill {
  font-family: var(--font-mono);
  font-size: 10.5px;
  color: var(--text-secondary);
}

.git-dirty-pill {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--test-bg);
  color: var(--test);
  font-weight: 600;
  font-size: 10.5px;
}

.git-dirty-pill.clean {
  background: var(--dev-bg);
  color: var(--dev);
}

.git-changes-panel {
  border-bottom: 1px solid var(--border);
  background: var(--bg-surface, var(--bg-island));
}

.git-changes-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 8px;
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  cursor: pointer;
}

.git-mini-link {
  border: none;
  background: transparent;
  color: var(--accent);
  font-size: 11px;
  cursor: pointer;
}

.git-changes-list {
  max-height: 116px;
  overflow-y: auto;
  padding: 0 4px 4px;
}

.git-change-row {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 2px 6px;
  border-radius: 4px;
  cursor: pointer;
  font-size: 11.5px;
}

.git-change-row:hover {
  background: var(--bg-hover);
}

.git-change-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11px;
}

.git-row-open-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 10.5px;
  cursor: pointer;
  opacity: 0;
}

.git-change-row:hover .git-row-open-btn {
  opacity: 1;
}

.git-row-open-btn:hover {
  color: var(--accent);
}

.git-status-badge {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 15px;
  height: 15px;
  border-radius: 3px;
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 700;
}

.git-status-badge.is-M,
.git-status-badge.is-R {
  background: var(--test-bg);
  color: var(--test);
}

.git-status-badge.is-A,
.git-status-badge.is-U {
  background: var(--dev-bg);
  color: var(--dev);
}

.git-status-badge.is-D {
  background: var(--prod-bg);
  color: var(--prod);
}

/* Inline Git status markers injected onto FileTreeNode rows via data-git-status */
:deep(.tree-row[data-git-status='M'] .tree-label) {
  color: var(--test);
}

:deep(.tree-row[data-git-status='A'] .tree-label),
:deep(.tree-row[data-git-status='?'] .tree-label) {
  color: var(--dev);
}

:deep(.tree-row[data-git-status='D'] .tree-label) {
  color: var(--prod);
  text-decoration: line-through;
}

:deep(.tree-row[data-git-status])::after {
  content: attr(data-git-status);
  margin-left: auto;
  margin-right: 4px;
  padding: 0 4px;
  border-radius: 3px;
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 700;
  background: var(--bg-control);
  color: var(--text-secondary);
}

:deep(.tree-row[data-git-status='M'])::after {
  background: var(--test-bg);
  color: var(--test);
}

:deep(.tree-row[data-git-status='A'])::after,
:deep(.tree-row[data-git-status='?'])::after {
  background: var(--dev-bg);
  color: var(--dev);
}

:deep(.tree-row[data-git-status='D'])::after {
  background: var(--prod-bg);
  color: var(--prod);
}

/* Unified Git Diff & Commit Modal */
.git-modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: 125;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(10, 14, 22, 0.5);
  padding: 18px;
}

.git-modal {
  width: min(980px, 94vw);
  height: min(680px, 86vh);
  display: flex;
  flex-direction: column;
  border-radius: 10px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-sheet);
  color: var(--text-primary);
  overflow: hidden;
}

.git-modal-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.git-modal-title-group,
.git-modal-head-ops {
  display: flex;
  align-items: center;
  gap: 8px;
}

.git-modal-title {
  font-size: 13.5px;
  font-weight: 600;
}

.git-modal-count {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.git-m-close {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 17px;
  cursor: pointer;
}

.git-m-close:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.git-modal-body {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
}

.git-file-sidebar {
  border-right: 1px solid var(--border);
  background: var(--bg-raised);
  overflow-y: auto;
  padding: 8px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.git-side-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 8px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.git-side-item.active,
.git-side-file-row.active {
  background: var(--accent-soft);
  border-color: var(--accent);
}

.git-side-count {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
}

.git-side-empty {
  padding: 14px 8px;
  font-size: 12px;
  color: var(--text-secondary);
  text-align: center;
}

.git-side-file-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 7px;
  border-radius: 6px;
  border: 1px solid transparent;
  cursor: pointer;
}

.git-side-file-row:hover {
  background: var(--bg-hover);
}

.git-side-path {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.git-diff-viewer {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--bg-editor);
}

.git-diff-bar {
  padding: 7px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised);
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-secondary);
}

.git-diff-empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--text-secondary);
  font-size: 12.5px;
}

.git-diff-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 6px 0;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
}

.git-diff-line {
  padding: 0 12px;
  white-space: pre;
}

.git-diff-line.is-meta {
  color: var(--text-secondary);
  font-weight: 600;
}

.git-diff-line.is-hunk {
  background: var(--accent-soft);
  color: var(--accent);
}

.git-diff-line.is-add {
  background: color-mix(in srgb, var(--dev) 14%, transparent);
  color: var(--dev);
}

.git-diff-line.is-del {
  background: color-mix(in srgb, var(--prod) 14%, transparent);
  color: var(--prod);
}

.git-modal-footer {
  padding: 10px 14px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.git-feedback {
  padding: 6px 10px;
  border-radius: 6px;
  font-size: 12px;
}

.git-feedback.is-ok {
  background: var(--dev-bg);
  color: var(--dev);
}

.git-feedback.is-err {
  background: var(--prod-bg);
  color: var(--prod);
}

.git-commit-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.git-commit-input {
  flex: 1;
  min-width: 0;
  height: 30px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12.5px;
}

.git-commit-input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.git-m-btn {
  height: 30px;
  padding: 0 12px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
}

.git-m-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 500;
}

.git-m-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.fe-extra-section {
  margin-top: 10px;
  padding-top: 4px;
  border-top: 1px solid var(--border-subtle);
}

.fe-section-empty {
  padding: 5px 14px 6px;
  font-size: 11px;
  color: var(--text-muted);
}

.fe-scratch-pill {
  font-size: 9px;
  font-family: var(--font-mono);
  font-weight: 700;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--accent-soft);
  color: var(--accent);
  flex-shrink: 0;
}
</style>
