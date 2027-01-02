<script setup lang="ts">
import type { MarkdownSqlBlock } from '../../api/ipc';

defineProps<{
  segments: Array<any>;
  mdViewMode: string;
  highlightedMdBlockIdx: number | null;
  busy: boolean;
  hasActiveProfile: boolean;
  runBlockLabel: string;
}>();

const emit = defineEmits<{
  (e: 'heading-click', line: number): void;
  (e: 'run-block', block: MarkdownSqlBlock): void;
  (e: 'explain-block', block: MarkdownSqlBlock): void;
  (e: 'open-block-console', block: MarkdownSqlBlock): void;
  (e: 'copy-text', text: string): void;
}>();
</script>

<template>
  <template v-for="(seg, idx) in segments" :key="idx">
    <component
      :is="`h${Math.min(seg.level, 4)}`"
      v-if="seg.kind === 'heading'"
      style="cursor: pointer"
      :title="mdViewMode === 'preview' ? '点击切至分屏并跳转到源码行' : '点击跳转到源码行'"
      @click="emit('heading-click', seg.line)"
    >
      {{ seg.text }}
    </component>

    <hr
      v-else-if="seg.kind === 'hr'"
      style="border: none; border-top: 1px solid var(--border); margin: 12px 0"
    />

    <blockquote v-else-if="seg.kind === 'blockquote'">
      {{ seg.text }}
    </blockquote>

    <ul v-else-if="seg.kind === 'list'" style="margin: 6px 0; padding-left: 20px">
      <li v-for="(item, liIdx) in seg.items" :key="liIdx">{{ item }}</li>
    </ul>

    <div v-else-if="seg.kind === 'table'" class="md-table-wrap">
      <table class="md-preview-table">
        <thead>
          <tr>
            <th v-for="(hdr, hIdx) in seg.headers" :key="hIdx">{{ hdr }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, rIdx) in seg.rows" :key="rIdx">
            <td v-for="(cell, cIdx) in row" :key="cIdx">{{ cell }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <p v-else-if="seg.kind === 'paragraph'" style="margin: 6px 0; white-space: pre-wrap">
      {{ seg.text }}
    </p>

    <div
      v-else-if="seg.kind === 'sql-code'"
      class="md-sql-card"
      :class="{ 'md-sql-card-flash': highlightedMdBlockIdx === seg.block.index }"
      :data-md-block-idx="seg.block.index"
    >
      <div class="md-sql-card-head">
        <span>
          SQL 块 #{{ seg.block.index + 1 }} · {{ seg.block.language.toUpperCase() }}
          · L{{ seg.block.startLine }}-L{{ seg.block.endLine }}
        </span>
        <div style="display: flex; gap: 5px">
          <button
            type="button"
            class="cm-md-sql-lens-btn"
            :disabled="busy || !hasActiveProfile"
            @click="emit('run-block', seg.block)"
          >
            {{ runBlockLabel }}
          </button>
          <button
            type="button"
            class="cm-md-sql-lens-btn secondary"
            :disabled="busy || !hasActiveProfile"
            @click="emit('explain-block', seg.block)"
          >
            EXPLAIN
          </button>
          <button
            type="button"
            class="cm-md-sql-lens-btn secondary"
            @click="emit('open-block-console', seg.block)"
          >
            控制台打开
          </button>
          <button
            type="button"
            class="cm-md-sql-lens-btn secondary"
            title="复制此 SQL 块"
            @click="emit('copy-text', seg.block.sql)"
          >
            复制
          </button>
        </div>
      </div>
      <pre>{{ seg.block.sql }}</pre>
    </div>

    <div v-else-if="seg.kind === 'code'" class="md-sql-card">
      <div class="md-sql-card-head">
        <span>{{ seg.language }}</span>
        <button
          type="button"
          class="cm-md-sql-lens-btn secondary"
          title="复制代码内容"
          @click="emit('copy-text', seg.text)"
        >
          复制
        </button>
      </div>
      <pre>{{ seg.text }}</pre>
    </div>
  </template>
</template>
