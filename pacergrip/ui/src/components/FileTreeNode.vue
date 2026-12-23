<script setup lang="ts">
import type { WorkspaceFileEntry } from '../api/ipc';
import { formatBytes } from '../utils/sqlTools';
import { pathsEqual } from '../utils/projectScripts';

defineOptions({ name: 'FileTreeNode' });

const props = defineProps<{
  entry: WorkspaceFileEntry;
  depth: number;
  expandedDirs: Record<string, boolean>;
  childrenByDir: Record<string, WorkspaceFileEntry[]>;
  activeFilePath: string | null;
  selectedDirPath: string;
  filterText: string;
}>();

const emit = defineEmits<{
  (e: 'toggle-dir', path: string): void;
  (e: 'select-dir', path: string): void;
  (e: 'open-file', path: string): void;
  (e: 'context-menu', payload: { entry: WorkspaceFileEntry; x: number; y: number }): void;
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
  emit('context-menu', { entry: props.entry, x: ev.clientX, y: ev.clientY });
}

function openRowMoreMenu(ev: MouseEvent) {
  ev.stopPropagation();
  const rect = (ev.currentTarget as HTMLElement).getBoundingClientRect();
  if (props.entry.isDir) {
    emit('select-dir', props.entry.path);
  }
  emit('context-menu', {
    entry: props.entry,
    x: rect.right - 180,
    y: rect.bottom + 4,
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
        <svg viewBox="0 0 16 16" width="14" height="14" fill="none">
          <path
            d="M2 4.25C2 3.56 2.56 3 3.25 3H6.2l1.25 1.4h5.3c.69 0 1.25.56 1.25 1.25v6.1c0 .69-.56 1.25-1.25 1.25H3.25C2.56 13 2 12.44 2 11.75V4.25Z"
            stroke="currentColor"
            stroke-width="1.35"
            stroke-linejoin="round"
          />
        </svg>
      </span>
      <span v-else class="script-ext-badge" :class="fileBadge(entry).cls">
        {{ fileBadge(entry).label }}
      </span>

      <span class="tree-label" :style="entry.isDir ? { fontWeight: 500 } : undefined">
        {{ entry.name }}
      </span>

      <span class="tree-hover-actions" @click.stop>
        <button
          v-if="entry.isDir"
          type="button"
          class="icon-btn compact script-row-btn"
          title="在此目录新建 SQL 脚本"
          @click="emit('quick-create-in-dir', { dirPath: entry.path, kind: 'sql' })"
        >
          +
        </button>
        <button
          type="button"
          class="icon-btn compact script-row-btn"
          :title="entry.isDir ? '目录更多操作' : '脚本更多操作'"
          :aria-label="entry.isDir ? '目录更多操作' : '脚本更多操作'"
          @click="openRowMoreMenu"
        >
          ···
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
        @toggle-dir="emit('toggle-dir', $event)"
        @select-dir="emit('select-dir', $event)"
        @open-file="emit('open-file', $event)"
        @context-menu="emit('context-menu', $event)"
        @quick-create-in-dir="emit('quick-create-in-dir', $event)"
      />
      <div
        v-if="(childrenByDir[entry.path] ?? []).length === 0"
        class="script-empty-dir-hint"
        :style="{ paddingLeft: `${28 + depth * 14}px` }"
      >
        （空目录，可右键或点 + 新建脚本）
      </div>
    </div>
  </div>
</template>
