<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  cleanAndPreviewImportData,
  ioCancelJob,
  ioPreviewImport,
  ioStartImport,
  pickWizardImportFile,
  subscribeHostEvent,
  type ColumnMeta,
  type DirtyImportCleanResultDto,
  type DirtyImportCleanRulesDto,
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

// v0.10.29 Dirty-Data Wrangler state
const wranglerOpen = ref(false);
const wranglerBusy = ref(false);
const wranglerError = ref('');
const wranglerResult = ref<DirtyImportCleanResultDto | null>(null);
const useCleanedFileForImport = ref(false);
const wranglerForm = reactive({
  trimWhitespace: true,
  emptyToNull: true,
  stripCurrencyThousands: true,
  normalizeIsoDates: true,
  caseMode: 'none' as 'none' | 'upper' | 'lower',
  regexPattern: '',
  regexReplacement: '',
  regexTargetColumnsText: '',
  deduplicateColumnsText: '',
  deduplicateKeep: 'first' as 'first' | 'last',
});

function buildWranglerRules(): DirtyImportCleanRulesDto {
  const splitList = (raw: string) =>
    raw
      .split(/[,，\s]+/)
      .map((s) => s.trim())
      .filter(Boolean);
  return {
    trimWhitespace: wranglerForm.trimWhitespace,
    emptyToNull: wranglerForm.emptyToNull,
    stripCurrencyThousands: wranglerForm.stripCurrencyThousands,
    normalizeIsoDates: wranglerForm.normalizeIsoDates,
    caseMode: wranglerForm.caseMode,
    regexPattern: wranglerForm.regexPattern.trim() || null,
    regexReplacement: wranglerForm.regexPattern.trim() ? wranglerForm.regexReplacement : null,
    regexTargetColumns: splitList(wranglerForm.regexTargetColumnsText),
    deduplicateColumns: splitList(wranglerForm.deduplicateColumnsText),
    deduplicateKeep: wranglerForm.deduplicateKeep,
  };
}

async function runDirtyDataWrangler(saveCleanedFile = false) {
  if (!filePath.value) {
    emit('notify', '请先选择待导入数据文件后再执行脏数据清洗', 'warn');
    return;
  }
  wranglerBusy.value = true;
  wranglerError.value = '';
  try {
    const cleanedTarget = saveCleanedFile
      ? filePath.value.replace(/(\.[^.\\/]+)?$/, '.cleaned.csv')
      : null;
    const res = await cleanAndPreviewImportData({
      filePath: filePath.value,
      format: format.value,
      sheetName: sheetName.value || null,
      hasHeaders: hasHeaders.value,
      maxPreviewRows: 30,
      rules: buildWranglerRules(),
      applyToFilePath: cleanedTarget,
    });
    wranglerResult.value = res;
    if (res.savedCleanedPath) {
      useCleanedFileForImport.value = true;
    }
    emit('notify', res.summary || `清洗预览完成：${res.stats.inputRows} → ${res.stats.outputRows} 行`, 'info');
  } catch (err) {
    wranglerError.value = String(err);
  } finally {
    wranglerBusy.value = false;
  }
}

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
    const effectiveFilePath =
      useCleanedFileForImport.value && wranglerResult.value?.savedCleanedPath
        ? wranglerResult.value.savedCleanedPath
        : filePath.value;
    const jobId = await ioStartImport({
      connectionId: props.connectionId,
      database: props.database || null,
      table: props.tableName,
      filePath: effectiveFilePath,
      format: useCleanedFileForImport.value && wranglerResult.value?.savedCleanedPath ? 'csv' : format.value,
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
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
            <h2 class="iw-sec-title">2. 脏数据清洗预处理 (Dirty-Data Wrangler)</h2>
            <button
              type="button"
              class="iw-btn"
              :disabled="isRunning"
              @click="wranglerOpen = !wranglerOpen"
            >
              {{ wranglerOpen ? '收起清洗规则' : '配置脏数据清洗规则...' }}
            </button>
          </div>
          <div v-if="wranglerOpen" class="iw-wrangler-box">
            <div class="iw-wrangler-checks">
              <label class="iw-check"><input v-model="wranglerForm.trimWhitespace" type="checkbox" /><span>去除首尾空白 (Trim)</span></label>
              <label class="iw-check"><input v-model="wranglerForm.emptyToNull" type="checkbox" /><span>空串转 NULL</span></label>
              <label class="iw-check"><input v-model="wranglerForm.stripCurrencyThousands" type="checkbox" /><span>剥离货币符号与千分位 (¥/$,)</span></label>
              <label class="iw-check"><input v-model="wranglerForm.normalizeIsoDates" type="checkbox" /><span>统一标准化为 ISO 日期</span></label>
              <label class="iw-check">
                <span>大小写规范</span>
                <select v-model="wranglerForm.caseMode" class="iw-select">
                  <option value="none">保持原样</option>
                  <option value="upper">全部大写</option>
                  <option value="lower">全部小写</option>
                </select>
              </label>
            </div>
            <div class="iw-wrangler-inputs">
              <input v-model="wranglerForm.regexPattern" class="iw-input mono" placeholder="正则匹配表达式 (可选)" />
              <input v-model="wranglerForm.regexReplacement" class="iw-input mono" placeholder="正则替换值" />
              <input v-model="wranglerForm.regexTargetColumnsText" class="iw-input mono" placeholder="正则作用列 (逗号分隔，留空全列)" />
              <input v-model="wranglerForm.deduplicateColumnsText" class="iw-input mono" placeholder="主键去重列 (逗号分隔，如 id)" />
              <select v-model="wranglerForm.deduplicateKeep" class="iw-select">
                <option value="first">去重保留首条</option>
                <option value="last">去重保留末条</option>
              </select>
            </div>
            <div class="iw-wrangler-actions">
              <button type="button" class="iw-btn primary" :disabled="wranglerBusy || isRunning" @click="runDirtyDataWrangler(false)">
                {{ wranglerBusy ? '清洗预览中...' : '运行清洗前后对比预览' }}
              </button>
              <button type="button" class="iw-btn" :disabled="wranglerBusy || isRunning" @click="runDirtyDataWrangler(true)">
                生成清洗后文件并用于导入
              </button>
              <label v-if="wranglerResult?.savedCleanedPath" class="iw-check">
                <input v-model="useCleanedFileForImport" type="checkbox" />
                <span>导入时使用清洗后文件</span>
              </label>
            </div>
            <div v-if="wranglerError" class="iw-error-box">{{ wranglerError }}</div>
            <div v-if="wranglerResult" class="iw-wrangler-res">
              <div class="iw-meta-strip">
                <span>输入/输出行：<strong>{{ wranglerResult.stats.inputRows }} → {{ wranglerResult.stats.outputRows }}</strong></span>
                <span>去空白：<strong>{{ wranglerResult.stats.trimmedCells }}</strong></span>
                <span>转 NULL：<strong>{{ wranglerResult.stats.nullifiedCells }}</strong></span>
                <span>货币/千分位：<strong>{{ wranglerResult.stats.currencyNormalizedCells }}</strong></span>
                <span>ISO 日期：<strong>{{ wranglerResult.stats.dateNormalizedCells }}</strong></span>
                <span>正则替换：<strong>{{ wranglerResult.stats.regexReplacedCells }}</strong></span>
                <span>主键去重：<strong>{{ wranglerResult.stats.deduplicatedRows }}</strong></span>
              </div>
              <div v-if="wranglerResult.afterRows.length > 0" class="iw-table-wrap preview">
                <table class="iw-table">
                  <thead>
                    <tr>
                      <th>#</th>
                      <th v-for="col in wranglerResult.columns" :key="`w-${col}`">{{ col }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(afterRow, rIdx) in wranglerResult.afterRows.slice(0, 12)" :key="`wr-${rIdx}`">
                      <td class="mono muted">{{ rIdx + 1 }}</td>
                      <td v-for="(val, cIdx) in afterRow" :key="`wc-${cIdx}`" class="mono">
                        <span
                          v-if="wranglerResult.beforeRows[rIdx] && String(wranglerResult.beforeRows[rIdx][cIdx] ?? '') !== String(val ?? '')"
                          class="iw-wrangler-diff"
                          :title="`清洗前: ${String(wranglerResult.beforeRows[rIdx][cIdx] ?? 'NULL')}`"
                        >
                          {{ val === null ? 'NULL' : String(val) }}
                        </span>
                        <span v-else>{{ val === null ? 'NULL' : String(val) }}</span>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </section>

        <section class="iw-section">
          <h2 class="iw-sec-title">3. 首 {{ preview.previewRows.length }} 行数据预览</h2>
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

.iw-wrangler-box {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.iw-wrangler-checks,
.iw-wrangler-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}

.iw-wrangler-inputs {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 6px;
}

.iw-wrangler-res {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.iw-wrangler-diff {
  padding: 0 4px;
  border-radius: 4px;
  background: var(--dev-bg);
  color: var(--dev);
  font-weight: 600;
}
</style>
