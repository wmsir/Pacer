<script setup lang="ts">
import type { WorkspaceFileEntry } from '../api/ipc';
import { formatBytes } from '../utils/sqlTools';
import { pathsEqual } from '../utils/projectScripts';
import IdeIcon from './IdeIcon.vue';

defineOptions({ name: 'FileTreeNode' });

const props = defineProps<{
  entry: WorkspaceFileEntry;
  depth: number;
  expandedDirs: Record<string, boolean>;
  childrenByDir: Record<string, WorkspaceFileEntry[]>;
  activeFilePath: string | null;
  selectedDirPath: string;
  filterText: string;
  activeMenuPath?: string | null;
}>();

const emit = defineEmits<{
  (e: 'toggle-dir', path: string): void;
  (e: 'select-dir', path: string): void;
  (e: 'open-file', path: string): void;
  (e: 'context-menu', payload: { entry: WorkspaceFileEntry; x: number; y: number; anchorEl?: HTMLElement | null }): void;
  (e: 'quick-create-in-dir', payload: { dirPath: string; kind: 'sql' | 'md' | 'dir' }): void;
}>();

function visibleChildren(dirPath: string): WorkspaceFileEntry[] {
  const list = props.childrenByDir[dirPath] ?? [];
  const q = props.filterText.trim().toLowerCase();
  if (!q) return list;
  return list.filter((child) => child.isDir || child.name.toLowerCase().includes(q));
}

function fileBadge(entry: WorkspaceFileEntry): { label: string; cls: string } {
  const ext = (entry.extension ?? '').toLowerCase();
  if (ext === 'sql' || ext === 'ddl' || ext === 'dml' || ext === 'psql') {
    return { label: 'SQL', cls: 'is-sql' };
  }
  if (ext === 'md' || ext === 'markdown' || ext === 'mdx') {
    return { label: 'MD', cls: 'is-md' };
  }
  if (ext === 'json') {
    return { label: 'JSON', cls: 'is-json' };
  }
  if (ext === 'csv' || ext === 'xlsx') {
    return { label: ext.toUpperCase(), cls: 'is-data' };
  }
  return { label: ext ? ext.slice(0, 4).toUpperCase() : 'TXT', cls: 'is-txt' };
}

function handleRowClick() {
  if (props.entry.isDir) {
    emit('select-dir', props.entry.path);
    emit('toggle-dir', props.entry.path);
  } else {
    emit('open-file', props.entry.path);
  }
}

function openRowContextMenu(ev: MouseEvent) {
  ev.preventDefault();
  ev.stopPropagation();
  if (props.entry.isDir) {
    emit('select-dir', props.entry.path);
  }
  emit('context-menu', { entry: props.entry, x: ev.clientX, y: ev.clientY, anchorEl: null });
}

function openRowMoreMenu(ev: MouseEvent) {
  ev.stopPropagation();
  const btn = ev.currentTarget as HTMLElement;
  if (props.entry.isDir) {
    emit('select-dir', props.entry.path);
  }
  const rect = btn.getBoundingClientRect();
  emit('context-menu', {
    entry: props.entry,
    x: rect.right,
    y: rect.bottom + 4,
    anchorEl: btn,
  });
}
</script>

<template>
  <div>
    <div
      class="tree-row script-tree-row"
      :class="{
        selected: !entry.isDir && pathsEqual(entry.path, activeFilePath),
        'dir-target': entry.isDir && pathsEqual(entry.path, selectedDirPath),
        'menu-open': activeMenuPath && pathsEqual(entry.path, activeMenuPath),
      }"
      :style="{ paddingLeft: `${entry.isDir ? 6 + depth * 12 : 10 + depth * 12}px` }"
      :data-file-path="entry.path"
      :title="entry.isDir ? entry.path : `${entry.path} (${formatBytes(entry.size)})`"
      @click="handleRowClick"
      @contextmenu="openRowContextMenu"
    >
      <span v-if="entry.isDir" class="tree-chevron">
        {{ expandedDirs[entry.path] ? '▾' : '›' }}
      </span>

      <span v-if="entry.isDir" class="script-folder-glyph" aria-hidden="true">
        <IdeIcon name="folder" :size="14" />
      </span>
      <span v-else class="script-ext-badge" :class="fileBadge(entry).cls">
        {{ fileBadge(entry).label }}
      </span>

      <span class="tree-label" :style="entry.isDir ? { fontWeight: 500 } : undefined">
        {{ entry.name }}
      </span>

      <span class="oi-row-actions" @click.stop>
        <button
          v-if="entry.isDir"
          type="button"
          class="oi-icon-btn xs"
          title="在此目录新建 SQL 脚本"
          aria-label="在此目录新建 SQL 脚本"
          @click="emit('quick-create-in-dir', { dirPath: entry.path, kind: 'sql' })"
        >
          <IdeIcon name="plus" :size="13" />
        </button>
        <button
          type="button"
          class="oi-icon-btn xs"
          :aria-expanded="Boolean(activeMenuPath && pathsEqual(entry.path, activeMenuPath))"
          aria-haspopup="menu"
          :title="entry.isDir ? '目录更多操作' : '脚本更多操作'"
          :aria-label="entry.isDir ? '目录更多操作' : '脚本更多操作'"
          @click="openRowMoreMenu"
        >
          <IdeIcon name="more-horizontal" :size="14" />
        </button>
      </span>
    </div>

    <div v-if="entry.isDir && expandedDirs[entry.path]">
      <FileTreeNode
        v-for="child in visibleChildren(entry.path)"
        :key="child.path"
        :entry="child"
        :depth="depth + 1"
        :expanded-dirs="expandedDirs"
        :children-by-dir="childrenByDir"
        :active-file-path="activeFilePath"
        :selected-dir-path="selectedDirPath"
        :filter-text="filterText"
        :active-menu-path="activeMenuPath"
        @toggle-dir="emit('toggle-dir', $event)"
        @select-dir="emit('select-dir', $event)"
        @open-file="emit('open-file', $event)"
        @context-menu="emit('context-menu', $event)"
        @quick-create-in-dir="emit('quick-create-in-dir', $event)"
      />
      <div
        v-if="(childrenByDir[entry.path] ?? []).length === 0"
        class="script-empty-dir-hint"
        :style="{ paddingLeft: `${26 + depth * 12}px` }"
      >
        （空目录，可右键或点 + 新建）
      </div>
    </div>
  </div>
</template>
