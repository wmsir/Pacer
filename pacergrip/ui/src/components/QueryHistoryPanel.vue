<script setup lang="ts">
import { onMounted, ref } from 'vue';
import {
  auditGenerateLeastPrivilegeSql,
  auditSearchHistory,
  isTauriRuntime,
  type AuditLogEntry,
  type LeastPrivilegeTemplate,
} from '../api/ipc';

const props = defineProps<{
  activeDialect?: string;
  activeDatabase?: string;
}>();

const emit = defineEmits<{
  (e: 'load-sql', sql: string, connectionId: string): void;
  (e: 'notify', message: string): void;
}>();

const entries = ref<AuditLogEntry[]>([]);
const loading = ref(false);
const callerFilter = ref<'all' | 'user' | 'mcp_agent'>('all');
const statusFilter = ref<'all' | 'ok' | 'error' | 'denied' | 'cancelled'>('all');
const envFilter = ref<'all' | 'DEV' | 'TEST' | 'PROD'>('all');
const keyword = ref('');

const showLeastPrivilege = ref(false);
const templates = ref<LeastPrivilegeTemplate[]>([]);

async function loadAuditHistory() {
  if (!isTauriRuntime()) return;
  loading.value = true;
  try {
    entries.value = await auditSearchHistory({
      callerType: callerFilter.value === 'all' ? null : callerFilter.value,
      status: statusFilter.value === 'all' ? null : statusFilter.value,
      env: envFilter.value === 'all' ? null : envFilter.value,
      keyword: keyword.value.trim() || null,
      limit: 200,
    });
  } catch (err) {
    emit('notify', `读取本地审计历史失败: ${String(err)}`);
  } finally {
    loading.value = false;
  }
}

async function toggleLeastPrivilegePanel() {
  showLeastPrivilege.value = !showLeastPrivilege.value;
  if (showLeastPrivilege.value && templates.value.length === 0 && isTauriRuntime()) {
    try {
      templates.value = await auditGenerateLeastPrivilegeSql(
        props.activeDialect || null,
        props.activeDatabase || null,
      );
    } catch (err) {
      emit('notify', `生成最小权限账号模板失败: ${String(err)}`);
    }
  }
}

function formatTs(tsMs: number): string {
  try {
    return new Date(tsMs).toLocaleString();
  } catch {
    return String(tsMs);
  }
}

async function copyTemplate(tpl: LeastPrivilegeTemplate) {
  try {
    await navigator.clipboard.writeText(tpl.sql);
    emit('notify', `已复制 ${tpl.dialectLabel} 最小权限建号 SQL 模板`);
  } catch {
    emit('notify', '复制模板失败');
  }
}

onMounted(() => {
  void loadAuditHistory();
});
</script>

<template>
  <div class="query-history-panel">
    <div class="qhp-toolbar">
      <select v-model="callerFilter" class="qhp-select" @change="loadAuditHistory">
        <option value="all">全部调用方</option>
        <option value="user">桌面用户 (user)</option>
        <option value="mcp_agent">AI Agent (mcp_agent)</option>
      </select>
      <select v-model="envFilter" class="qhp-select" @change="loadAuditHistory">
        <option value="all">全部环境</option>
        <option value="DEV">DEV</option>
        <option value="TEST">TEST</option>
        <option value="PROD">PROD</option>
      </select>
      <select v-model="statusFilter" class="qhp-select" @change="loadAuditHistory">
        <option value="all">全部状态</option>
        <option value="ok">成功 (ok)</option>
        <option value="denied">已拦截 (denied)</option>
        <option value="error">报错 (error)</option>
        <option value="cancelled">已取消 (cancelled)</option>
      </select>
      <input
        v-model="keyword"
        class="qhp-search"
        type="search"
        placeholder="按 SQL / 连接名 / 错误信息搜索本地审计日志..."
        @keyup.enter="loadAuditHistory"
      />
      <button type="button" class="qhp-btn" :disabled="loading" @click="loadAuditHistory">
        {{ loading ? '加载中...' : '刷新审计' }}
      </button>
      <button
        type="button"
        class="qhp-btn accent"
        @click="toggleLeastPrivilegePanel"
      >
        {{ showLeastPrivilege ? '隐藏最小权限模板' : '最小权限账号体检' }}
      </button>
    </div>

    <div v-if="showLeastPrivilege" class="qhp-lp-panel">
      <div class="qhp-lp-note">
        客户端绝不代为提权；以下只读账号模板请交由 DBA 在目标库执行，配合本机凭据库与四类策略引擎实现纵深防护。
      </div>
      <div class="qhp-lp-grid">
        <div v-for="tpl in templates" :key="tpl.dialectLabel" class="qhp-lp-card">
          <div class="qhp-lp-card-head">
            <div>
              <strong>{{ tpl.title }}</strong>
              <p>{{ tpl.description }}</p>
            </div>
            <button type="button" class="qhp-btn" @click="copyTemplate(tpl)">一键复制 SQL</button>
          </div>
          <pre class="qhp-lp-code">{{ tpl.sql }}</pre>
          <ul class="qhp-lp-list">
            <li v-for="(item, idx) in tpl.checklist" :key="idx">{{ item }}</li>
          </ul>
        </div>
      </div>
    </div>

    <div class="qhp-table-wrap" tabindex="0" role="region" aria-label="本地 SQL 审计日志表">
      <table class="qhp-table">
        <thead>
          <tr>
            <th scope="col">时间</th>
            <th scope="col">调用方</th>
            <th scope="col">连接 / 环境</th>
            <th scope="col">类别 / 决策</th>
            <th scope="col">状态 / 耗时</th>
            <th scope="col">脱敏 SQL</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="entries.length === 0">
            <td colspan="7" class="qhp-empty">暂无匹配的本地审计记录</td>
          </tr>
          <tr v-for="row in entries" :key="row.id">
            <td class="mono muted">{{ formatTs(row.tsMs) }}</td>
            <td>
              <span class="qhp-pill" :class="row.callerType === 'mcp_agent' ? 'agent' : 'user'">
                {{ row.callerType === 'mcp_agent' ? 'AI Agent' : 'User' }}
              </span>
            </td>
            <td>
              <span class="qhp-env" :class="row.env.toLowerCase()">{{ row.env }}</span>
              {{ row.connectionName }}
            </td>
            <td>
              <span class="mono">{{ row.actionCategory }}</span>
              <span class="muted"> / {{ row.policyDecision }}</span>
              <span v-if="row.approvalResult" class="qhp-pill">{{ row.approvalResult }}</span>
            </td>
            <td>
              <span class="qhp-status" :class="row.status">{{ row.status }}</span>
              <span class="mono muted"> {{ row.durationMs }}ms</span>
              <span v-if="row.rowCount !== null && row.rowCount !== undefined" class="muted">
                ({{ row.rowCount }} 行)
              </span>
            </td>
            <td class="qhp-sql-cell mono" :title="row.errorRedacted || row.sqlRedacted">
              {{ row.sqlRedacted }}
            </td>
            <td>
              <button
                type="button"
                class="qhp-btn small"
                @click="emit('load-sql', row.sqlRedacted, row.connectionId)"
              >
                载入
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.query-history-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  gap: 8px;
  padding: 8px 10px;
  background: var(--bg-editor);
}

.qhp-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.qhp-select,
.qhp-search {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-input);
  color: var(--text-primary);
  font-size: 12px;
  padding: 5px 8px;
}

.qhp-search {
  flex: 1;
  min-width: 180px;
}

.qhp-btn {
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg-elevated);
  color: var(--text-primary);
  font-size: 12px;
  padding: 5px 10px;
  cursor: pointer;
}

.qhp-btn.accent {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}

.qhp-btn.small {
  padding: 2px 8px;
  font-size: 11px;
}

.qhp-lp-panel {
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-chrome);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 280px;
  overflow: auto;
}

.qhp-lp-note {
  font-size: 12px;
  color: var(--text-secondary);
}

.qhp-lp-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: 10px;
}

.qhp-lp-card {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-elevated);
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.qhp-lp-card-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 8px;
  font-size: 12px;
}

.qhp-lp-card-head p {
  margin: 2px 0 0;
  color: var(--text-secondary);
  font-size: 11.5px;
}

.qhp-lp-code {
  margin: 0;
  padding: 8px;
  border-radius: 6px;
  background: var(--bg-control);
  font-family: var(--font-mono);
  font-size: 11.5px;
  overflow: auto;
}

.qhp-lp-list {
  margin: 0;
  padding-left: 16px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.qhp-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 8px;
}

.qhp-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 12px;
}

.qhp-table thead {
  position: sticky;
  top: 0;
  background: var(--bg-chrome);
  z-index: 1;
}

.qhp-table th,
.qhp-table td {
  padding: 6px 8px;
  border-bottom: 1px solid var(--border-subtle);
  text-align: left;
  white-space: nowrap;
}

.qhp-sql-cell {
  max-width: 360px;
  overflow: hidden;
  text-overflow: ellipsis;
}

.qhp-pill {
  padding: 1px 6px;
  border-radius: 5px;
  font-size: 11px;
  background: var(--bg-control);
  margin-left: 4px;
}

.qhp-pill.agent {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.qhp-env {
  display: inline-block;
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 10.5px;
  font-weight: 700;
  margin-right: 4px;
}

.qhp-env.prod {
  background: var(--prod-bg);
  color: var(--prod);
}

.qhp-env.test {
  background: var(--test-bg);
  color: var(--test);
}

.qhp-env.dev {
  background: var(--dev-bg);
  color: var(--dev);
}

.qhp-status {
  font-weight: 600;
  font-size: 11.5px;
}

.qhp-status.ok {
  color: var(--run-green);
}

.qhp-status.denied,
.qhp-status.error {
  color: var(--stop-red);
}

.qhp-empty {
  text-align: center;
  padding: 24px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

.muted {
  color: var(--text-muted);
}
</style>
