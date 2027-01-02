<script setup lang="ts">
export interface TabContextTabLike {
  id: string;
  title: string;
  path: string | null;
  pinned?: boolean;
  tabColor?: string | null;
}

defineProps<{
  visible: boolean;
  x: number;
  y: number;
  tab: TabContextTabLike | null;
  tabIndex: number;
  totalTabs: number;
  hasUnmodifiedTabs: boolean;
  closedTabsCount: number;
  closeTabShortcut: string;
  reopenTabShortcut: string;
  fileManagerLabel: string;
  colorSwatches: ReadonlyArray<{ label: string; value: string }>;
}>();

const emit = defineEmits<{
  (e: 'close-menu'): void;
  (e: 'close-tab', id: string): void;
  (e: 'close-other', id: string): void;
  (e: 'close-all'): void;
  (e: 'close-left', id: string): void;
  (e: 'close-right', id: string): void;
  (e: 'close-unmodified'): void;
  (e: 'toggle-pin', tab: TabContextTabLike): void;
  (e: 'set-color', tab: TabContextTabLike, color: string): void;
  (e: 'detach-window', tab: TabContextTabLike): void;
  (e: 'open-local-history', id: string): void;
  (e: 'reopen-closed'): void;
  (e: 'locate-in-tree', path: string): void;
  (e: 'reveal-in-explorer', path: string): void;
  (e: 'copy-text', text: string): void;
}>();
</script>

<template>
  <div
    v-if="visible && tab"
    class="context-menu"
    :style="{ left: `${x}px`, top: `${y}px`, zIndex: 95 }"
    @click.stop
  >
    <button
      type="button"
      class="dropdown-item"
      @click="
        emit('close-menu');
        emit('close-tab', tab.id);
      "
    >
      <span>关闭</span>
      <span class="shortcut-hint">{{ closeTabShortcut }}</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      :disabled="totalTabs <= 1"
      @click="
        emit('close-menu');
        emit('close-other', tab.id);
      "
    >
      <span>关闭其他标签页</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      @click="
        emit('close-menu');
        emit('close-all');
      "
    >
      <span>关闭所有标签页</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      :disabled="tabIndex <= 0"
      @click="
        emit('close-menu');
        emit('close-left', tab.id);
      "
    >
      <span>关闭左侧标签页</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      :disabled="tabIndex < 0 || tabIndex >= totalTabs - 1"
      @click="
        emit('close-menu');
        emit('close-right', tab.id);
      "
    >
      <span>关闭右侧标签页</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      :disabled="!hasUnmodifiedTabs"
      @click="
        emit('close-menu');
        emit('close-unmodified');
      "
    >
      <span>关闭未修改的标签页</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      @click="
        emit('close-menu');
        emit('toggle-pin', tab);
      "
    >
      <span>{{ tab.pinned ? '取消固定标签页' : '固定标签页 (Pin Tab)' }}</span>
    </button>
    <div class="tab-color-swatches" title="为当前标签页设置自定义颜色标记">
      <span style="font-size: 11px; color: var(--text-secondary)">颜色:</span>
      <button
        v-for="sw in colorSwatches"
        :key="sw.label"
        type="button"
        class="tab-color-swatch"
        :class="{ active: (tab.tabColor || '') === sw.value }"
        :style="{ background: sw.value || 'transparent' }"
        :title="sw.label"
        @click="
          emit('set-color', tab, sw.value);
          emit('close-menu');
        "
      />
    </div>
    <div class="dropdown-sep" />
    <button
      type="button"
      class="dropdown-item"
      @click="
        emit('close-menu');
        emit('detach-window', tab);
      "
    >
      <span>在独立窗口打开 (多屏对比)</span>
    </button>
    <button
      type="button"
      class="dropdown-item"
      @click="
        emit('close-menu');
        emit('open-local-history', tab.id);
      "
    >
      <span>查看本地版本历史...</span>
    </button>
    <div class="dropdown-sep" />
    <button
      type="button"
      class="dropdown-item"
      :disabled="closedTabsCount === 0"
      @click="
        emit('close-menu');
        emit('reopen-closed');
      "
    >
      <span>恢复刚关闭的标签页</span>
      <span class="shortcut-hint">{{ reopenTabShortcut }}</span>
    </button>
    <template v-if="tab.path">
      <div class="dropdown-sep" />
      <button
        type="button"
        class="dropdown-item"
        @click="
          emit('close-menu');
          emit('locate-in-tree', tab.path!);
        "
      >
        <span>在文件树中定位</span>
      </button>
      <button
        type="button"
        class="dropdown-item"
        @click="
          emit('close-menu');
          emit('reveal-in-explorer', tab.path!);
        "
      >
        <span>在{{ fileManagerLabel }}中定位</span>
      </button>
      <button
        type="button"
        class="dropdown-item"
        @click="
          emit('close-menu');
          emit('copy-text', tab.path!);
        "
      >
        <span>复制文件路径</span>
      </button>
    </template>
    <template v-else>
      <div class="dropdown-sep" />
      <button
        type="button"
        class="dropdown-item"
        @click="
          emit('close-menu');
          emit('copy-text', tab.title);
        "
      >
        <span>复制标签页名称</span>
      </button>
    </template>
  </div>
</template>
