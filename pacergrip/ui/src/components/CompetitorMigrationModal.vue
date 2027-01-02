<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  discoverCompetitorConfigs,
  importCompetitorConnections,
  type CompetitorConfigCandidateDto,
  type CompetitorImportResultDto,
  type CompetitorSourceType,
  type EnvLevel,
  type WorkspaceProject,
} from '../api/ipc';
import { useI18n } from '../i18n';

const props = defineProps<{
  visible: boolean;
  projects: WorkspaceProject[];
  activeProjectId: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'imported', result: CompetitorImportResultDto): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const { t } = useI18n();

const activeMode = ref<'discover' | 'paste'>('discover');
const scanning = ref(false);
const importing = ref(false);
const candidates = ref<CompetitorConfigCandidateDto[]>([]);
const selectedSourceType = ref<CompetitorSourceType>('navicat_ncx');
const customFilePath = ref('');
const pastedText = ref('');
const saveToWorkspace = ref(true);
const targetProjectId = ref('');
const defaultEnv = ref<EnvLevel>('DEV');
const lastResult = ref<CompetitorImportResultDto | null>(null);
const statusNotice = ref('');

const SOURCE_OPTIONS: ReadonlyArray<{
  value: CompetitorSourceType;
  label: string;
  extHint: string;
}> = [
  { value: 'navicat_ncx', label: 'Navicat 连接导出 (.ncx)', extHint: 'connections.ncx' },
  { value: 'datagrip_xml', label: 'DataGrip / JetBrains (dataSources.xml)', extHint: '.idea/dataSources.xml' },
  { value: 'tableplus_json', label: 'TablePlus / Sequel 配置 (.json / .plist)', extHint: 'Connections.json' },
  { value: 'heidisql_txt', label: 'HeidiSQL 导出配置 (.txt)', extHint: 'heidisql_settings.txt' },
  { value: 'env_or_dsn', label: '.env / docker-compose.yml / JDBC / DSN 连接串', extHint: '.env / DSN' },
];

const canRunImport = computed(() => {
  if (importing.value) return false;
  if (activeMode.value === 'paste') {
    return pastedText.value.trim().length > 0;
  }
  return customFilePath.value.trim().length > 0;
});

async function runAutoDiscover() {
  scanning.value = true;
  statusNotice.value = '';
  try {
    const found = await discoverCompetitorConfigs();
    candidates.value = found;
    if (found.length > 0 && !customFilePath.value) {
      selectCandidate(found[0]);
    }
    statusNotice.value =
      found.length > 0
        ? `已自动扫描发现 ${found.length} 份本机数据库客户端连接配置文件`
        : '未在默认目录发现现成配置文件，可手动填入路径或直接粘贴 .env / DSN 导入';
  } catch (err) {
    statusNotice.value = `扫描本机配置失败：${String(err)}`;
  } finally {
    scanning.value = false;
  }
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    targetProjectId.value = props.activeProjectId || props.projects[0]?.id || '';
    lastResult.value = null;
    void runAutoDiscover();
  },
  { immediate: true },
);

function selectCandidate(item: CompetitorConfigCandidateDto) {
  selectedSourceType.value = item.sourceType;
  customFilePath.value = item.filePath;
  activeMode.value = 'discover';
}

function fillPastePreset(kind: 'env' | 'compose' | 'dsn') {
  selectedSourceType.value = 'env_or_dsn';
  activeMode.value = 'paste';
  if (kind === 'env') {
    pastedText.value = [
      'DATABASE_URL=postgres://app_user:secret@127.0.0.1:5432/orders_db',
      'REDIS_URL=redis://:pass@127.0.0.1:6379/0',
      'MYSQL_DSN=mysql://root:123456@127.0.0.1:3306/analytics',
    ].join('\n');
  } else if (kind === 'compose') {
    pastedText.value = [
      'services:',
      '  postgres:',
      '    image: postgres:16',
      '    ports: ["5432:5432"]',
      '    environment:',
      '      POSTGRES_USER: postgres',
      '      POSTGRES_PASSWORD: devpassword',
      '      POSTGRES_DB: billing_dev',
    ].join('\n');
  } else {
    pastedText.value = 'jdbc:mysql://127.0.0.1:3306/crm_prod?user=readonly&useSSL=false';
  }
}

async function handleExecuteImport() {
  if (!canRunImport.value) return;
  importing.value = true;
  statusNotice.value = '';
  try {
    const sourceType: CompetitorSourceType =
      activeMode.value === 'paste' ? selectedSourceType.value : selectedSourceType.value;
    const res = await importCompetitorConnections({
      sourceType: activeMode.value === 'paste' && sourceType !== 'navicat_ncx' && sourceType !== 'datagrip_xml'
        ? sourceType
        : activeMode.value === 'paste' && !pastedText.value.trim().startsWith('<')
          ? 'env_or_dsn'
          : sourceType,
      filePath: activeMode.value === 'discover' ? customFilePath.value.trim() : null,
      content: activeMode.value === 'paste' ? pastedText.value : null,
      saveToWorkspace: saveToWorkspace.value,
      targetProjectId: targetProjectId.value || null,
      defaultEnv: defaultEnv.value,
    });
    lastResult.value = res;
    statusNotice.value = res.summary;
    emit('imported', res);
    emit(
      'notify',
      res.summary || `已解析 ${res.parsedCount} 个连接，成功导入 ${res.savedCount} 个数据源`,
      false,
    );
  } catch (err) {
    const msg = `导入连接配置失败：${String(err)}`;
    statusNotice.value = msg;
    emit('notify', msg, true);
  } finally {
    importing.value = false;
  }
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}
</script>

<template>
  <div
    v-if="visible"
    class="modal-backdrop"
    role="dialog"
    aria-modal="true"
    :aria-label="t('competitorMigrationTitle')"
    @click.self="emit('close')"
  >
    <div class="modal-card comp-mig-card">
      <div class="modal-header">
        <div class="comp-mig-head-title">
          <strong>{{ t('competitorMigrationTitle') }}</strong>
          <span class="pill pill-accent">Navicat / DataGrip / TablePlus / HeidiSQL / DSN</span>
        </div>
        <button type="button" class="icon-btn" aria-label="关闭" @click="emit('close')">✕</button>
      </div>

      <div class="modal-body comp-mig-body">
        <div class="comp-mig-tabs">
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeMode === 'discover' }"
            @click="activeMode = 'discover'"
          >
            本机配置自动发现与文件导入
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-primary': activeMode === 'paste' }"
            @click="
              activeMode = 'paste';
              selectedSourceType = 'env_or_dsn';
            "
          >
            粘贴 .env / docker-compose / JDBC / DSN
          </button>
          <button
            v-if="activeMode === 'discover'"
            type="button"
            class="btn btn-sm"
            style="margin-left: auto"
            :disabled="scanning"
            @click="runAutoDiscover"
          >
            {{ scanning ? '正在扫描...' : '重新扫描本机配置' }}
          </button>
        </div>

        <div v-if="activeMode === 'discover'" class="comp-mig-section">
          <div v-if="candidates.length > 0" class="comp-mig-candidates">
            <div class="comp-mig-subhead">检测到的本机客户端配置文件（点击一键选用）：</div>
            <div class="comp-mig-candidate-list">
              <button
                v-for="cand in candidates"
                :key="cand.filePath"
                type="button"
                class="comp-mig-cand-item"
                :class="{ active: customFilePath === cand.filePath }"
                @click="selectCandidate(cand)"
              >
                <div class="comp-mig-cand-top">
                  <strong>{{ cand.label }}</strong>
                  <span class="pill pill-dev">约 {{ cand.detectedCountHint }} 个连接 · {{ formatBytes(cand.sizeBytes) }}</span>
                </div>
                <div class="comp-mig-cand-path">{{ cand.filePath }}</div>
              </button>
            </div>
          </div>

          <div class="comp-mig-grid2">
            <div>
              <label class="form-label">来源客户端类型</label>
              <select v-model="selectedSourceType" class="field">
                <option v-for="opt in SOURCE_OPTIONS" :key="opt.value" :value="opt.value">
                  {{ opt.label }}
                </option>
              </select>
            </div>
            <div>
              <label class="form-label">配置文件完整路径</label>
              <input
                v-model="customFilePath"
                class="field"
                placeholder="例如 C:\Users\me\Documents\connections.ncx 或 .idea/dataSources.xml"
              />
            </div>
          </div>
        </div>

        <div v-else class="comp-mig-section">
          <div class="comp-mig-preset-bar">
            <span style="font-size: 11.5px; color: var(--text-secondary)">填充示例模板：</span>
            <button type="button" class="btn btn-sm" @click="fillPastePreset('env')">.env 环境变量</button>
            <button type="button" class="btn btn-sm" @click="fillPastePreset('compose')">docker-compose.yml</button>
            <button type="button" class="btn btn-sm" @click="fillPastePreset('dsn')">JDBC / DSN 连接串</button>
            <select v-model="selectedSourceType" class="field" style="width: 240px; margin-left: auto">
              <option v-for="opt in SOURCE_OPTIONS" :key="`p-${opt.value}`" :value="opt.value">
                {{ opt.label }}
              </option>
            </select>
          </div>
          <textarea
            v-model="pastedText"
            class="field comp-mig-textarea"
            rows="7"
            placeholder="支持直接粘贴 .env、docker-compose.yml、postgres:// / mysql:// / redis:// DSN、jdbc:... URL，或 Navicat .ncx / DataGrip dataSources.xml 文本内容..."
          />
        </div>

        <div class="comp-mig-options-row">
          <label class="schema-check-row" style="gap: 6px">
            <input v-model="saveToWorkspace" type="checkbox" />
            <span>直接写入当前工作区并加密保存凭据至本机保险库</span>
          </label>
          <div style="display: flex; align-items: center; gap: 8px; margin-left: auto; flex-wrap: wrap">
            <span style="font-size: 11.5px; color: var(--text-secondary)">归属项目:</span>
            <select v-model="targetProjectId" class="field" style="width: 160px">
              <option v-for="proj in projects" :key="proj.id" :value="proj.id">
                {{ proj.name }}
              </option>
            </select>
            <span style="font-size: 11.5px; color: var(--text-secondary)">默认环境:</span>
            <select v-model="defaultEnv" class="field" style="width: 105px">
              <option value="DEV">DEV 开发</option>
              <option value="TEST">TEST 测试</option>
              <option value="STAGE">STAGE 预发</option>
              <option value="PROD">PROD 生产</option>
            </select>
          </div>
        </div>

        <div v-if="statusNotice" class="comp-mig-notice">
          {{ statusNotice }}
        </div>

        <div v-if="lastResult" class="comp-mig-result">
          <div class="comp-mig-result-kpis">
            <span class="pill pill-accent">解析总数: {{ lastResult.parsedCount }}</span>
            <span class="pill pill-dev">已导入保存: {{ lastResult.savedCount }}</span>
            <span v-if="lastResult.skippedCount > 0" class="pill pill-test">
              跳过重复: {{ lastResult.skippedCount }}
            </span>
          </div>

          <div v-if="lastResult.warnings.length > 0" class="comp-mig-warns">
            <div v-for="(w, idx) in lastResult.warnings" :key="`w-${idx}`">⚠ {{ w }}</div>
          </div>

          <div v-if="lastResult.profiles.length > 0" class="comp-mig-table-wrap">
            <table class="dg-grid">
              <thead>
                <tr>
                  <th>连接名称</th>
                  <th>引擎</th>
                  <th>主机与端口</th>
                  <th>默认库</th>
                  <th>用户名</th>
                  <th>凭据状态</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="prof in lastResult.profiles" :key="prof.id || prof.name">
                  <td><strong>{{ prof.name }}</strong></td>
                  <td><span class="pill pill-neutral">{{ prof.engine }}</span></td>
                  <td style="font-family: var(--font-mono)">{{ prof.host }}:{{ prof.port }}</td>
                  <td style="font-family: var(--font-mono)">{{ prof.database || '-' }}</td>
                  <td>{{ prof.username || '-' }}</td>
                  <td>
                    <span class="pill" :class="prof.hasPasswordStoredInVault ? 'pill-dev' : 'pill-neutral'">
                      {{ prof.hasPasswordStoredInVault ? '已安全入库' : '免密/待填' }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>

      <div class="modal-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="!canRunImport"
          @click="handleExecuteImport"
        >
          {{ importing ? '正在解析并导入...' : saveToWorkspace ? '一键解析并导入工作区' : '仅解析预览连接' }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.comp-mig-card {
  width: min(860px, 94vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}
.comp-mig-head-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.comp-mig-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  overflow-y: auto;
}
.comp-mig-tabs {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.comp-mig-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.comp-mig-subhead {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}
.comp-mig-candidate-list {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 6px;
  max-height: 150px;
  overflow-y: auto;
}
.comp-mig-cand-item {
  text-align: left;
  padding: 7px 10px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-primary);
  cursor: pointer;
}
.comp-mig-cand-item.active {
  border-color: var(--accent);
  box-shadow: inset 0 0 0 1px var(--accent);
}
.comp-mig-cand-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
}
.comp-mig-cand-path {
  margin-top: 3px;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.comp-mig-grid2 {
  display: grid;
  grid-template-columns: 260px 1fr;
  gap: 10px;
}
.comp-mig-preset-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.comp-mig-textarea {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
  resize: vertical;
}
.comp-mig-options-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle, var(--border));
}
.comp-mig-notice {
  font-size: 12px;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--bg-editor);
  border: 1px solid var(--border);
  color: var(--text-secondary);
}
.comp-mig-result {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.comp-mig-result-kpis {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.comp-mig-warns {
  font-size: 11.5px;
  color: #d97706;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.comp-mig-table-wrap {
  max-height: 210px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 6px;
}
</style>
