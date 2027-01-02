<script setup lang="ts">
defineProps<{
  newConsoleKey: string;
  openFileKey: string;
  reopenTabKey: string;
  searchEverywhereKey: string;
  openKeymapKey: string;
  hasClosedTabs: boolean;
}>();

const emit = defineEmits<{
  (e: 'new-console'): void;
  (e: 'open-file'): void;
  (e: 'reopen-tab'): void;
}>();
</script>

<template>
  <div class="editor-empty-workspace">
    <span class="editor-empty-title">没有打开的 SQL 控制台或文档</span>
    <div class="editor-empty-shortcuts">
      <span>新建查询控制台</span>
      <span><kbd>{{ newConsoleKey }}</kbd></span>
      <span>打开 .md / .sql 文件</span>
      <span><kbd>{{ openFileKey }}</kbd></span>
      <span>恢复刚关闭的标签页</span>
      <span><kbd>{{ reopenTabKey }}</kbd></span>
      <span>随处搜索 / 快捷键配置</span>
      <span><kbd>{{ searchEverywhereKey }}</kbd> / <kbd>{{ openKeymapKey }}</kbd></span>
    </div>
    <div style="display: flex; gap: 8px; flex-wrap: wrap">
      <button type="button" class="btn btn-primary btn-sm" @click="emit('new-console')">
        新建查询控制台
      </button>
      <button type="button" class="btn btn-sm" @click="emit('open-file')">
        打开本地文件
      </button>
      <button v-if="hasClosedTabs" type="button" class="btn btn-sm" @click="emit('reopen-tab')">
        恢复刚关闭的标签页
      </button>
    </div>
  </div>
</template>
