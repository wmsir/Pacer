<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  generateDatabaseDictionaryDoc,
  type ColumnMeta,
  type ConnectionProfile,
  type DataDictionaryExportResultDto,
  type DatabaseMeta,
  type ForeignKeyMeta,
  type IndexMeta,
  type TableMeta,
} from '../api/ipc';
import { useI18n } from '../i18n';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  tablesByKey: Record<string, TableMeta[]>;
  columnsByKey: Record<string, ColumnMeta[]>;
  indexesByKey: Record<string, IndexMeta[]>;
  foreignKeysByKey: Record<string, ForeignKeyMeta[]>;
  initialProfileId: string;
  initialDbName: string;
  initialTableFilter?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const { t } = useI18n();

const selectedProfileId = ref('');
const selectedDbName = ref('');
const format = ref<'html' | 'markdown'>('html');
const tableFilter = ref('');
const includeIndexes = ref(true);
const includeForeignKeys = ref(true);
const includePiiBadges = ref(true);
const outputPath = ref('');
const generating = ref(false);
const docResult = ref<DataDictionaryExportResultDto | null>(null);

const availableDbs = computed<DatabaseMeta[]>(() =>
  selectedProfileId.value ? (props.databasesByProfile[selectedProfileId.value] ?? []) : [],
);

watch(
  () => [props.visible, props.initialProfileId, props.initialDbName] as const,
  ([vis]) => {
    if (!vis) return;
    selectedProfileId.value = props.initialProfileId || props.connections[0]?.id || '';
    const dbs = props.databasesByProfile[selectedProfileId.value] ?? [];
    selectedDbName.value = props.initialDbName || dbs[0]?.name || '';
    tableFilter.value = props.initialTableFilter ?? '';
    docResult.value = null;
  },
  { immediate: true },
);

watch(selectedProfileId, (pid) => {
  const dbs = props.databasesByProfile[pid] ?? [];
  if (!dbs.some((d) => d.name === selectedDbName.value)) {
    selectedDbName.value = dbs[0]?.name || '';
  }
});

function detectPiiColumn(colName: string, comment?: string | null): boolean {
  const hay = `${colName} ${comment || ''}`.toLowerCase();
  return /phone|mobile|email|id_card|idcard|passport|password|secret|token|bank|card_no|手机号|身份证|邮箱|密码|银行卡/.test(
    hay,
  );
}

function buildLocalCachedFallback(): DataDictionaryExportResultDto {
  const db = selectedDbName.value || 'default';
  const key = `${selectedProfileId.value}:${db}`;
  const kw = tableFilter.value.trim().toLowerCase();
  const tables = (props.tablesByKey[key] ?? []).filter(
    (tb) => !kw || tb.name.toLowerCase().includes(kw) || (tb.comment || '').toLowerCase().includes(kw),
  );
  let colTotal = 0;
  let piiTotal = 0;
  let relTotal = 0;

  const mdLines: string[] = [
    `# 数据库交互式数据字典 · ${db}`,
    '',
    `- 表数量：${tables.length}`,
    '',
  ];

  for (const tb of tables) {
    const tKey = `${key}:${tb.name}`;
    const cols = props.columnsByKey[tKey] ?? [];
    const fks = props.foreignKeysByKey[tKey] ?? [];
    colTotal += cols.length;
    relTotal += fks.length;
    mdLines.push(`## ${tb.name}${tb.comment ? ` — ${tb.comment}` : ''}`, '');
    mdLines.push('| 字段名 | 类型 | 可空 | 主键 | 敏感标记 | 默认值 | 注释 |');
    mdLines.push('| --- | --- | --- | --- | --- | --- | --- |');
    for (const c of cols) {
      const isPii = includePiiBadges.value && detectPiiColumn(c.name, c.comment);
      if (isPii) piiTotal += 1;
      mdLines.push(
        `| ${c.name} | ${c.dataType} | ${c.nullable ? 'YES' : 'NO'} | ${c.isPrimaryKey ? 'PK' : ''} | ${isPii ? 'PII' : ''} | ${c.defaultValue ?? ''} | ${c.comment ?? ''} |`,
      );
    }
    mdLines.push('');
  }

  const mdContent = mdLines.join('\n');
  const content =
    format.value === 'markdown'
      ? mdContent
      : `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>${db} 数据字典</title><style>body{font-family:system-ui,sans-serif;padding:20px;line-height:1.5}table{border-collapse:collapse;width:100%;margin-bottom:20px}th,td{border:1px solid #d0d7de;padding:6px 10px;font-size:13px;text-align:left}th{background:#f6f8fa}</style></head><body><h1>${db} 交互式数据字典</h1><pre>${mdContent.replace(/</g, '&lt;')}</pre></body></html>`;

  return {
    database: db,
    format: format.value,
    tableCount: tables.length,
    columnCount: colTotal,
    piiColumnCount: piiTotal,
    relationCount: relTotal,
    savedPath: null,
    content,
    summary: `已生成 ${db} 数据字典（${tables.length} 张表，${colTotal} 个字段）`,
  };
}

async function handleGenerate() {
  if (!selectedProfileId.value || !selectedDbName.value) {
    emit('notify', '请先选择目标数据源与数据库', true);
    return;
  }
  generating.value = true;
  try {
    const res = await generateDatabaseDictionaryDoc({
      profileId: selectedProfileId.value,
      database: selectedDbName.value,
      format: format.value,
      tableFilter: tableFilter.value.trim() || null,
      includeIndexes: includeIndexes.value,
      includeForeignKeys: includeForeignKeys.value,
      includePiiBadges: includePiiBadges.value,
      outputPath: outputPath.value.trim() || null,
    });
    if (!res.content && res.tableCount === 0) {
      docResult.value = buildLocalCachedFallback();
    } else {
      docResult.value = res;
    }
    emit('notify', docResult.value.summary || '数据字典生成完成');
  } catch (err) {
    docResult.value = buildLocalCachedFallback();
    emit('notify', `已使用本地元数据缓存生成数据字典（${String(err)}）`, false);
  } finally {
    generating.value = false;
  }
}

async function copyDocContent() {
  if (!docResult.value?.content) return;
  try {
    await navigator.clipboard?.writeText(docResult.value.content);
    emit('notify', '已复制数据字典内容到剪贴板');
  } catch {
    emit('notify', '复制失败，请使用导出文件保存', true);
  }
}

function downloadDocFile() {
  const res = docResult.value;
  if (!res?.content) return;
  const ext = res.format === 'html' ? 'html' : 'md';
  const mime = res.format === 'html' ? 'text/html;charset=utf-8' : 'text/markdown;charset=utf-8';
  const blob = new Blob([res.content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${res.database || 'database'}-data-dictionary.${ext}`;
  a.click();
  URL.revokeObjectURL(url);
  emit('notify', `已导出数据字典文件 ${a.download}`);
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop"
    role="dialog"
    aria-modal="true"
    :aria-label="t('dataDictionaryTitle')"
    @click.self="emit('close')"
  >
    <div class="modal-card ddict-card">
      <div class="modal-header">
        <div style="display: flex; align-items: center; gap: 8px">
          <strong>{{ t('dataDictionaryTitle') }}</strong>
          <span class="pill pill-accent">交互式 HTML / Markdown</span>
        </div>
        <button type="button" class="icon-btn" aria-label="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="modal-body ddict-body">
        <div class="ddict-controls">
          <div>
            <label class="form-label">目标数据源</label>
            <select v-model="selectedProfileId" class="field">
              <option v-for="c in connections" :key="c.id" :value="c.id">{{ c.name }}</option>
            </select>
          </div>
          <div>
            <label class="form-label">数据库 / Schema</label>
            <select v-model="selectedDbName" class="field">
              <option v-for="d in availableDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
            </select>
          </div>
          <div>
            <label class="form-label">文档格式</label>
            <select v-model="format" class="field">
              <option value="html">交互式单文件 HTML (.html)</option>
              <option value="markdown">技术文档 Markdown (.md)</option>
            </select>
          </div>
          <div>
            <label class="form-label">表名筛选（可选）</label>
            <input v-model="tableFilter" class="field" placeholder="留空导出全库全部表" />
          </div>
        </div>

        <div class="ddict-checks">
          <label class="schema-check-row"><input v-model="includeIndexes" type="checkbox" /><span>包含索引清单</span></label>
          <label class="schema-check-row"><input v-model="includeForeignKeys" type="checkbox" /><span>包含外键关联拓扑</span></label>
          <label class="schema-check-row"><input v-model="includePiiBadges" type="checkbox" /><span>自动识别敏感隐私字段标记 (PII)</span></label>
          <input
            v-model="outputPath"
            class="field"
            style="width: 260px; margin-left: auto"
            placeholder="可选：直接保存到本地路径..."
          />
          <button
            type="button"
            class="btn btn-primary"
            :disabled="generating || !selectedProfileId"
            @click="handleGenerate"
          >
            {{ generating ? '正在汇总元数据...' : '一键生成数据字典' }}
          </button>
        </div>

        <div v-if="docResult" class="ddict-preview-section">
          <div class="ddict-kpi-bar">
            <span class="pill pill-accent">数据表: {{ docResult.tableCount }}</span>
            <span class="pill pill-dev">字段总数: {{ docResult.columnCount }}</span>
            <span class="pill pill-test">敏感字段 (PII): {{ docResult.piiColumnCount }}</span>
            <span class="pill pill-neutral">外键关系: {{ docResult.relationCount }}</span>
            <span v-if="docResult.savedPath" class="pill pill-dev">已保存: {{ docResult.savedPath }}</span>
            <div style="margin-left: auto; display: flex; gap: 6px">
              <button type="button" class="btn btn-sm" @click="copyDocContent">复制源码</button>
              <button type="button" class="btn btn-sm btn-primary" @click="downloadDocFile">
                导出文件 (.{{ docResult.format === 'html' ? 'html' : 'md' }})
              </button>
            </div>
          </div>

          <iframe
            v-if="docResult.format === 'html'"
            class="ddict-iframe"
            sandbox=""
            title="交互式数据字典预览"
            :srcdoc="docResult.content"
          />
          <pre v-else class="ddict-md-preview">{{ docResult.content }}</pre>
        </div>
        <div v-else class="ddict-empty">
          选择数据源与数据库后点击「一键生成数据字典」，即可生成支持离线检索、敏感字段标注与索引外键对照的交互式文档。
        </div>
      </div>

      <div class="modal-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ddict-card {
  width: min(940px, 95vw);
  max-height: 89vh;
  display: flex;
  flex-direction: column;
}
.ddict-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  overflow-y: auto;
}
.ddict-controls {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.ddict-checks {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
}
.ddict-preview-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.ddict-kpi-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ddict-iframe {
  width: 100%;
  height: 360px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: #ffffff;
}
.ddict-md-preview {
  margin: 0;
  padding: 10px;
  max-height: 360px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
}
.ddict-empty {
  padding: 36px 16px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-secondary);
  border: 1px dashed var(--border);
  border-radius: 6px;
}
</style>
