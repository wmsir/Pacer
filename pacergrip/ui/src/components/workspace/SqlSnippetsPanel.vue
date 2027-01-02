<script setup lang="ts">
import { useI18n } from '../../i18n';
import type { SqlSnippet } from '../../utils/sqlTools';
import type { SqlLiveTemplate } from '../../utils/liveTemplates';

defineProps<{
  snippets: SqlSnippet[];
  categories: string[];
  quickLiveTemplates: SqlLiveTemplate[];
  filter: string;
  categoryFilter: string;
  showEditorForm: boolean;
  editingSnippetId: string | null;
  draftTitle: string;
  draftCategory: string;
  draftSql: string;
}>();

const emit = defineEmits<{
  (e: 'update:filter', value: string): void;
  (e: 'update:categoryFilter', value: string): void;
  (e: 'update:showEditorForm', value: boolean): void;
  (e: 'update:draftTitle', value: string): void;
  (e: 'update:draftCategory', value: string): void;
  (e: 'update:draftSql', value: string): void;
  (e: 'open-templates'): void;
  (e: 'save-current'): void;
  (e: 'open-new'): void;
  (e: 'export'): void;
  (e: 'import'): void;
  (e: 'close'): void;
  (e: 'save-draft'): void;
  (e: 'expand-live-template', tpl: SqlLiveTemplate): void;
  (e: 'edit-snippet', snip: SqlSnippet): void;
  (e: 'remove-snippet', id: string): void;
  (e: 'insert-snippet', sql: string): void;
}>();

const { t } = useI18n();

function onFilterInput(e: Event) {
  emit('update:filter', (e.target as HTMLInputElement).value);
}

function onDraftTitleInput(e: Event) {
  emit('update:draftTitle', (e.target as HTMLInputElement).value);
}

function onDraftCategoryInput(e: Event) {
  emit('update:draftCategory', (e.target as HTMLInputElement).value);
}

function onDraftSqlInput(e: Event) {
  emit('update:draftSql', (e.target as HTMLTextAreaElement).value);
}
</script>

<template>
  <div style="display: flex; flex-direction: column; flex: 1; min-height: 0">
    <div class="tw-header">
      <span class="tw-title">
        <span class="tw-title-text">{{ t('toolSnippets') }}</span>
      </span>
      <div class="tw-actions" style="gap: 4px">
        <button
          class="icon-btn compact"
          title="管理与自定义 SQL 缩写模板 (输入 sel 按 Tab 自动展开)"
          @click="emit('open-templates')"
        >
          缩写
        </button>
        <button
          class="icon-btn compact"
          title="保存当前选中/编辑器 SQL 为片段"
          @click="emit('save-current')"
        >
          快存
        </button>
        <button
          class="icon-btn compact"
          title="手动新建自定义代码片段"
          @click="emit('open-new')"
        >
          新建
        </button>
        <button
          class="icon-btn compact"
          title="导出自定义代码片段为 JSON"
          @click="emit('export')"
        >
          导出
        </button>
        <button
          class="icon-btn compact"
          title="从 JSON 文件导入代码片段"
          @click="emit('import')"
        >
          导入
        </button>
        <button
          class="icon-btn compact"
          title="收起左侧栏"
          @click="emit('close')"
        >
          收起
        </button>
      </div>
    </div>
    <div class="tw-search" style="display: flex; flex-direction: column; gap: 6px">
      <input
        :value="filter"
        class="field"
        placeholder="筛选 SQL 模板..."
        @input="onFilterInput"
      />
      <div class="snippet-category-pills">
        <button
          v-for="cat in categories"
          :key="cat"
          class="icon-btn compact"
          :class="{ active: categoryFilter === cat }"
          @click="emit('update:categoryFilter', cat)"
        >
          {{ cat === 'ALL' ? '全部' : cat }}
        </button>
      </div>
    </div>
    <div class="tw-body">
      <div v-if="showEditorForm" class="snippet-editor-card">
        <div style="font-size: 12px; font-weight: 600; margin-bottom: 6px">
          {{ editingSnippetId ? '编辑代码片段' : '新建自定义代码片段' }}
        </div>
        <div style="display: flex; gap: 6px; margin-bottom: 6px">
          <input
            :value="draftTitle"
            class="field"
            placeholder="片段标题..."
            style="flex: 1"
            @input="onDraftTitleInput"
          />
          <input
            :value="draftCategory"
            class="field"
            placeholder="分组..."
            style="width: 82px"
            @input="onDraftCategoryInput"
          />
        </div>
        <textarea
          :value="draftSql"
          class="field"
          rows="4"
          style="font-family: var(--font-mono); font-size: 11px; margin-bottom: 6px"
          placeholder="输入 SQL / Redis 模板..."
          @input="onDraftSqlInput"
        />
        <div style="display: flex; justify-content: flex-end; gap: 6px">
          <button class="btn btn-sm" @click="emit('update:showEditorForm', false)">取消</button>
          <button class="btn btn-sm btn-primary" @click="emit('save-draft')">保存</button>
        </div>
      </div>

      <div v-if="quickLiveTemplates.length > 0" class="live-tpl-strip">
        <div class="live-tpl-strip-title">
          <span>SQL 缩写快插 (编辑器输入缩写按 Tab)</span>
          <button
            class="icon-btn compact"
            title="自定义或新增 SQL 缩写模板"
            @click="emit('open-templates')"
          >
            自定义
          </button>
        </div>
        <div class="live-tpl-chips">
          <button
            v-for="tpl in quickLiveTemplates"
            :key="tpl.id"
            class="live-tpl-chip"
            :title="`${tpl.description}\n点击立即插入，或输入 ${tpl.abbrev} 后按 Tab 展开`"
            @click="emit('expand-live-template', tpl)"
          >
            <span class="live-tpl-abbr">{{ tpl.abbrev }}</span>
            <span class="live-tpl-tab">Tab</span>
          </button>
        </div>
      </div>

      <div
        v-for="snip in snippets"
        :key="snip.id"
        style="
          padding: 8px;
          margin-bottom: 6px;
          border: 1px solid var(--border);
          border-radius: 6px;
          background: var(--bg-chrome);
        "
      >
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 6px;
            margin-bottom: 4px;
          "
        >
          <span style="font-size: 12px; font-weight: 600">{{ snip.title }}</span>
          <span class="pill pill-neutral">{{ snip.category }}</span>
        </div>
        <pre
          style="
            margin: 0 0 6px;
            padding: 6px;
            background: var(--bg-editor);
            border-radius: 4px;
            font-family: var(--font-mono);
            font-size: 11px;
            max-height: 78px;
            overflow: hidden;
            color: var(--text-secondary);
          "
        >{{ snip.sql }}</pre>
        <div style="display: flex; justify-content: flex-end; gap: 4px">
          <button
            v-if="snip.id.startsWith('custom-')"
            class="btn btn-sm"
            @click="emit('edit-snippet', snip)"
          >
            编辑
          </button>
          <button
            v-if="snip.id.startsWith('custom-')"
            class="btn btn-sm"
            @click="emit('remove-snippet', snip.id)"
          >
            {{ t('btnDelete') }}
          </button>
          <button class="btn btn-sm btn-primary" @click="emit('insert-snippet', snip.sql)">
            {{ t('insertSnippet') }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>
