<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  ioCancelJob,
  ioPreviewImport,
  ioStartImport,
  pickWizardImportFile,
  subscribeHostEvent,
  type ColumnMeta,
  type ImportErrorStrategy,
  type ImportPreview,
  type IoFormat,
  type IoProgressEvent,
} from '../api/ipc';

const props = defineProps<{
  visible: boolean;
  connectionId: string;
  connectionName: string;
  database: string;
  tableName: string;
  tableColumns: ColumnMeta[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'completed', jobId: string): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const dialogRef = ref<HTMLDialogElement | null>(null);
const filePath = ref('');
const format = ref<IoFormat>('csv');
const sheetName = ref('');
const hasHeaders = ref(true);
const batchSize = ref(500);
const errorStrategy = ref<ImportErrorStrategy>('AbortOnError');

const loadingPreview = ref(false);
const preview = ref<ImportPreview | null>(null);
const previewError = ref('');
const columnMappings = reactive<Record<string, string>>({});
const typeOverrides = reactive<Record<string, string>>({});

const activeJobId = ref<string | null>(null);
const progress = ref<IoProgressEvent | null>(null);
const startingJob = ref(false);
let unlistenProgress: (() => void) | null = null;

function inferFormatFromPath(path: string): IoFormat {
  const lower = path.toLowerCase();
  if (lower.endsWith('.xlsx') || lower.endsWith('.xls') || lower.endsWith('.ods')) return 'xlsx';
  if (lower.endsWith('.json') || lower.endsWith('.ndjson') || lower.endsWith('.jsonl')) return 'json';
  if (lower.endsWith('.parquet') || lower.endsWith('.pq')) return 'parquet';
  return 'csv';
}

watch(
  () => props.visible,
  (open) => {
    const dlg = dialogRef.value;
    if (!dlg) return;
    if (open) {
      if (!dlg.open) dlg.showModal();
    } else if (dlg.open) {
      dlg.close();
    }
  },
  { flush: 'post' },
);

onMounted(async () => {
  unlistenProgress = await subscribeHostEvent<IoProgressEvent>('io:progress', (ev) => {
    if (!activeJobId.value || ev.job_id !== activeJobId.value) return;
    progress.value = ev;
    if (ev.state === 'completed') {
      emit('notify', ev.message || `导入完成（${ev.rows_processed} 行）`, 'info');
      emit('completed', ev.job_id);
      activeJobId.value = null;
    } else if (ev.state === 'failed') {
      emit('notify', ev.message || '批量导入失败', 'error');
      activeJobId.value = null;
    } else if (ev.state === 'cancelled') {
      emit('notify', '导入任务已取消', 'warn');
      activeJobId.value = null;
    }
  });
});

onBeforeUnmount(() => {
  if (unlistenProgress) {
    unlistenProgress();
    unlistenProgress = null;
  }
});

function autoMapColumns(pv: ImportPreview) {
  for (const k of Object.keys(columnMappings)) delete columnMappings[k];
  for (const k of Object.keys(typeOverrides)) delete typeOverrides[k];
  const normalize = (s: string) => s.toLowerCase().replace(/[^a-z0-9]/g, '');
  for (const col of pv.columns) {
    typeOverrides[col.name] = col.dialectSqlType;
    const exact = props.tableColumns.find((t) => t.name.toLowerCase() === col.name.toLowerCase());
    if (exact) {
      columnMappings[col.name] = exact.name;
      continue;
    }
    const fuzzy = props.tableColumns.find((t) => normalize(t.name) === normalize(col.name));
    columnMappings[col.name] = fuzzy ? fuzzy.name : '';
  }
}

async function pickFileAndPreview() {
  try {
    const picked = await pickWizardImportFile();
    if (!picked) return;
    filePath.value = picked;
    format.value = inferFormatFromPath(picked);
    sheetName.value = '';
    await refreshPreview();
  } catch (err) {
    previewError.value = String(err);
  }
}

async function refreshPreview() {
  if (!filePath.value || !props.connectionId) return;
  loadingPreview.value = true;
  previewError.value = '';
  try {
    const pv = await ioPreviewImport({
      connectionId: props.connectionId,
      filePath: filePath.value,
      format: format.value,
      sheetName: sheetName.value || null,
      hasHeaders: hasHeaders.value,
    });
    preview.value = pv;
    sheetName.value = pv.activeSheet || '';
    autoMapColumns(pv);
  } catch (err) {
    preview.value = null;
    previewError.value = String(err);
  } finally {
    loadingPreview.value = false;
  }
}

const mappedCount = computed(() =>
  Object.values(columnMappings).filter((v) => Boolean(v && v.trim())).length,
);

const isRunning = computed(() => activeJobId.value !== null && progress.value?.state === 'running');

async function startImport() {
  if (!preview.value || mappedCount.value === 0) {
    emit('notify', '请先选择数据文件并至少映射一个目标列', 'warn');
    return;
  }
  startingJob.value = true;
  progress.value = null;
  try {
    const mappings = preview.value.columns
      .filter((c) => Boolean(columnMappings[c.name]))
      .map((c) => ({
        sourceColumn: c.name,
        targetColumn: columnMappings[c.name],
        targetSqlType: typeOverrides[c.name] || c.dialectSqlType,
      }));
    const jobId = await ioStartImport({
      connectionId: props.connectionId,
      database: props.database || null,
      table: props.tableName,
      filePath: filePath.value,
      format: format.value,
      sheetName: sheetName.value || null,
      hasHeaders: hasHeaders.value,
      mappings,
      batchSize: batchSize.value,
      errorStrategy: errorStrategy.value,
    });
    activeJobId.value = jobId;
    progress.value = {
      job_id: jobId,
      direction: 'import',
      rows_processed: 0,
      bytes_processed: 0,
      rows_per_sec: 0,
      error_count: 0,
      state: 'running',
    };
  } catch (err) {
    emit('notify', `启动导入失败: ${String(err)}`, 'error');
  } finally {
    startingJob.value = false;
  }
}

async function cancelRunningJob() {
  if (!activeJobId.value) return;
  try {
    await ioCancelJob(activeJobId.value);
  } catch {
    // ignore
  }
}

function handleDialogClose() {
  if (dialogRef.value) dialogRef.value.returnValue = '';
  emit('close');
}
</script>

<template>
  <dialog
    ref="dialogRef"
    class="studio-modal import-wizard-dialog"
    aria-labelledby="import-wizard-title"
    @close="handleDialogClose"
  >
    <div class="iw-header">
      <div>
        <h1 id="import-wizard-title" class="iw-title">流式数据导入向导</h1>
        <p class="iw-sub">
          目标：{{ connectionName }} / {{ database || 'default' }}.{{ tableName }} · 支持 CSV / XLSX / JSON / Parquet
        </p>
      </div>
      <button type="button" class="iw-close" aria-label="关闭向导" @click="emit('close')">×</button>
    </div>

    <div class="iw-body">
      <div class="iw-file-row">
        <button type="button" class="iw-btn primary" :disabled="isRunning" @click="pickFileAndPreview">
          选择数据文件...
        </button>
        <span class="iw-file-path">{{ filePath || '尚未选择文件（支持 GBK/UTF-8 BOM CSV、多 Sheet Excel、NDJSON、Parquet）' }}</span>
        <select v-model="format" class="iw-select" :disabled="isRunning" @change="refreshPreview">
          <option value="csv">CSV</option>
          <option value="xlsx">Excel (.xlsx)</option>
          <option value="json">JSON / NDJSON</option>
          <option value="parquet">Parquet</option>
        </select>
        <select
          v-if="format === 'xlsx' && preview && preview.availableSheets.length > 1"
          v-model="sheetName"
          class="iw-select"
          :disabled="isRunning"
          @change="refreshPreview"
        >
          <option v-for="sh in preview.availableSheets" :key="sh" :value="sh">{{ sh }}</option>
        </select>
        <label class="iw-check">
          <input v-model="hasHeaders" type="checkbox" :disabled="isRunning" @change="refreshPreview" />
          <span>首行为列名</span>
        </label>
      </div>

      <div v-if="loadingPreview" class="iw-status-box">正在采样前 1,000 行推断字段类型与数据质量...</div>
      <div v-else-if="previewError" class="iw-error-box">{{ previewError }}</div>

      <template v-if="preview">
        <div class="iw-meta-strip">
          <span>探测编码：<strong>{{ preview.detectedEncoding }}</strong></span>
          <span>采样行数：<strong>{{ preview.totalSampledRows }}</strong></span>
          <span>列数：<strong>{{ preview.columns.length }}</strong></span>
          <span>已映射列：<strong>{{ mappedCount }}</strong></span>
        </div>

        <div v-if="preview.warnings.length > 0" class="iw-warnings">
          <div v-for="(w, i) in preview.warnings" :key="i" class="iw-warning-item">
            [{{ w.code }}] {{ w.message }}
          </div>
        </div>

        <section class="iw-section">
          <h2 class="iw-sec-title">1. Schema 推断与目标列映射</h2>
          <div class="iw-table-wrap" tabindex="0" role="region" aria-label="列映射与类型推断表">
            <table class="iw-table">
              <thead>
                <tr>
                  <th scope="col">源列名</th>
                  <th scope="col">推断类型</th>
                  <th scope="col">空值率</th>
                  <th scope="col">目标方言类型</th>
                  <th scope="col">目标表字段</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="col in preview.columns" :key="col.name">
                  <td class="mono">{{ col.name }}</td>
                  <td><span class="iw-pill">{{ col.logicalTypeLabel }}</span></td>
                  <td>{{ (col.nullRatio * 100).toFixed(1) }}%</td>
                  <td>
                    <input v-model="typeOverrides[col.name]" class="iw-input mono" :disabled="isRunning" />
                  </td>
                  <td>
                    <select v-model="columnMappings[col.name]" class="iw-select full" :disabled="isRunning">
                      <option value="">（跳过不导入）</option>
                      <option v-for="tc in tableColumns" :key="tc.name" :value="tc.name">
                        {{ tc.name }} ({{ tc.dataType }})
                      </option>
                    </select>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <section class="iw-section">
          <h2 class="iw-sec-title">2. 首 {{ preview.previewRows.length }} 行数据预览</h2>
          <div class="iw-table-wrap preview" tabindex="0" role="region" aria-label="前50行预览表">
            <table class="iw-table">
              <thead>
                <tr>
                  <th scope="col">#</th>
                  <th v-for="c in preview.columns" :key="c.name" scope="col">{{ c.name }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, rIdx) in preview.previewRows" :key="rIdx">
                  <td class="mono muted">{{ rIdx + 1 }}</td>
                  <td v-for="(_, cIdx) in preview.columns" :key="cIdx" class="mono">
                    <span v-if="row[cIdx] === null || row[cIdx] === undefined" class="muted">NULL</span>
                    <span v-else>{{ String(row[cIdx]) }}</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <div class="iw-strategy-row">
          <label>
            每批写入行数
            <input v-model.number="batchSize" type="number" min="10" max="2000" class="iw-input small" :disabled="isRunning" />
          </label>
          <label>
            错误策略
            <select v-model="errorStrategy" class="iw-select" :disabled="isRunning">
              <option value="AbortOnError">遇错立即中止并回滚当前批（默认）</option>
              <option value="SkipAndCollect">跳过坏行并导出 _errors.csv 诊断报告</option>
            </select>
          </label>
        </div>
      </template>

      <div v-if="progress" class="iw-progress-panel" :class="progress.state">
        <div class="iw-progress-top">
          <span>状态：<strong>{{ progress.state }}</strong></span>
          <span>已处理 {{ progress.rows_processed }} 行 · {{ progress.rows_per_sec.toFixed(0) }} 行/秒 · 错误 {{ progress.error_count }}</span>
        </div>
        <div v-if="progress.message" class="iw-progress-msg">{{ progress.message }}</div>
      </div>
    </div>

    <div class="iw-footer">
      <button v-if="isRunning" type="button" class="iw-btn danger" @click="cancelRunningJob">
        取消任务
      </button>
      <button type="button" class="iw-btn" @click="emit('close')">关闭</button>
      <button
        type="button"
        class="iw-btn primary"
        :disabled="startingJob || isRunning || !preview || mappedCount === 0"
        @click="startImport"
      >
        {{ isRunning ? '导入进行中...' : '确认映射并开始流式导入' }}
      </button>
    </div>
  </dialog>
</template>

<style scoped>
.import-wizard-dialog {
  width: min(960px, 92vw);
  max-height: 88vh;
  padding: 0;
  border: 1px solid var(--border-strong);
  border-radius: 14px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  box-shadow: var(--shadow-sheet);
  overflow: hidden;
}

.import-wizard-dialog[open] {
  display: flex;
  flex-direction: column;
}

.import-wizard-dialog:modal {
  overscroll-behavior: contain;
}

.import-wizard-dialog::backdrop {
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(3px);
  overflow: hidden;
  overscroll-behavior: contain;
}

.iw-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border);
}

.iw-title {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
}

.iw-sub {
  margin: 3px 0 0;
  font-size: 12px;
  color: var(--text-secondary);
}

.iw-close {
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 18px;
  cursor: pointer;
}

.iw-close:hover {
  background: var(--bg-hover);
}

.iw-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.iw-file-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.iw-file-path {
  flex: 1;
  min-width: 200px;
  font-size: 12px;
  font-family: var(--font-mono);
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.iw-meta-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 12px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--bg-control);
}

.iw-warnings {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--test-bg);
  color: var(--test);
  font-size: 12px;
}

.iw-error-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12.5px;
}

.iw-status-box {
  padding: 14px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-secondary);
}

.iw-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.iw-sec-title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
}

.iw-table-wrap {
  max-height: 210px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
}

.iw-table-wrap.preview {
  max-height: 180px;
}

.iw-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 12px;
}

.iw-table thead {
  position: sticky;
  top: 0;
  background: var(--bg-chrome);
  z-index: 1;
}

.iw-table th,
.iw-table td {
  padding: 6px 8px;
  text-align: left;
  border-bottom: 1px solid var(--border-subtle);
  white-space: nowrap;
}

.iw-pill {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
  font-size: 11px;
}

.iw-select,
.iw-input {
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-input);
  color: var(--text-primary);
  font-size: 12px;
  padding: 4px 8px;
}

.iw-select.full {
  width: 100%;
}

.iw-input.small {
  width: 90px;
}

.iw-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
}

.iw-strategy-row {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  align-items: center;
  font-size: 12px;
}

.iw-strategy-row label {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.iw-progress-panel {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-control);
  font-size: 12px;
}

.iw-progress-panel.completed {
  background: var(--dev-bg);
  color: var(--dev);
}

.iw-progress-panel.failed {
  background: var(--prod-bg);
  color: var(--prod);
}

.iw-progress-top {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}

.iw-progress-msg {
  margin-top: 4px;
}

.iw-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 18px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
}

.iw-btn {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 12.5px;
  padding: 6px 14px;
  cursor: pointer;
}

.iw-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 600;
}

.iw-btn.danger {
  background: var(--stop-red);
  border-color: var(--stop-red);
  color: #ffffff;
}

.iw-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.mono {
  font-family: var(--font-mono);
}

.muted {
  color: var(--text-muted);
}
</style>
