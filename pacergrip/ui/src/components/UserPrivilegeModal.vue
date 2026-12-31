<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  executeDbPrivilegeSql,
  isNativeRuntime,
  listDatabases,
  listDbUsers,
  listTables,
  type ConnectionProfile,
  type DatabaseMeta,
  type DbUserPrivilegeDto,
  type TableMeta,
} from '../api/ipc';
import {
  getEngineDisplayName,
  isConnectionProfileReadOnly,
  isRedisEngineKey,
} from '../utils/sqlTools';
import {
  ALL_DB_PRIVILEGES,
  detectDialectFamily,
  generateUserPrivilegeSql,
  type DbPrivilegeKey,
} from '../utils/erdForwardDdl';

const props = defineProps<{
  visible: boolean;
  connections: ConnectionProfile[];
  databasesByProfile?: Record<string, DatabaseMeta[]>;
  tablesByKey?: Record<string, TableMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', sql: string, profileId?: string, dbName?: string): void;
  (e: 'notify', message: string): void;
}>();

function engineKeyOf(prof: ConnectionProfile | null | undefined): string {
  if (!prof) return 'mysql';
  if (typeof prof.dbType === 'string') return prof.dbType;
  return Object.values(prof.dbType)[0] ?? 'mysql';
}

const sqlConnections = computed(() =>
  props.connections.filter((c) => !isRedisEngineKey(engineKeyOf(c))),
);

const selectedProfileId = ref('');
const activeProfile = computed(
  () => sqlConnections.value.find((c) => c.id === selectedProfileId.value) ?? null,
);
const activeEngineKey = computed(() => engineKeyOf(activeProfile.value));
const activeDialectFamily = computed(() => detectDialectFamily(activeEngineKey.value));
const isProdTarget = computed(() => activeProfile.value?.env === 'PROD');
const isReadOnlyTarget = computed(() => isConnectionProfileReadOnly(activeProfile.value));

const users = ref<DbUserPrivilegeDto[]>([]);
const userFilter = ref('');
const loadingUsers = ref(false);
const executing = ref(false);
const errorMsg = ref('');
const previewNotice = ref('');

const selectedUserKey = ref('');
const activeTab = ref<'matrix' | 'create' | 'password'>('matrix');

// Local DB/Table cache for scope selectors
const localDbs = reactive<Record<string, DatabaseMeta[]>>({});
const localTables = reactive<Record<string, TableMeta[]>>({});

// Create User form
const newUsername = ref('');
const newHost = ref('%');
const newPassword = ref('');
const newRolesText = ref('');
const newLocked = ref(false);

// Change Password form
const changePwdValue = ref('');

// Privilege Matrix form
const matrixAction = ref<'grant' | 'revoke'>('grant');
const scopeDb = ref('*');
const scopeTable = ref('*');
const withGrantOption = ref(false);
const privChecks = reactive<Record<DbPrivilegeKey, boolean>>({
  SELECT: true,
  INSERT: false,
  UPDATE: false,
  DELETE: false,
  CREATE: false,
  ALTER: false,
  DROP: false,
  INDEX: false,
  EXECUTE: false,
});

// PROD guard
const prodConfirmed = ref(false);

function userKeyOf(u: DbUserPrivilegeDto): string {
  return `${u.username}@${u.host ?? ''}`;
}

const filteredUsers = computed(() => {
  const q = userFilter.value.trim().toLowerCase();
  if (!q) return users.value;
  return users.value.filter(
    (u) =>
      u.username.toLowerCase().includes(q) ||
      (u.host ?? '').toLowerCase().includes(q) ||
      u.roles.some((r) => r.toLowerCase().includes(q)),
  );
});

const selectedUser = computed(
  () => users.value.find((u) => userKeyOf(u) === selectedUserKey.value) ?? null,
);

const availableDbs = computed(() => {
  if (!selectedProfileId.value) return [];
  return props.databasesByProfile?.[selectedProfileId.value] ?? localDbs[selectedProfileId.value] ?? [];
});

const availableTables = computed(() => {
  if (!selectedProfileId.value || !scopeDb.value || scopeDb.value === '*') return [];
  const k = `${selectedProfileId.value}:${scopeDb.value}`;
  return props.tablesByKey?.[k] ?? localTables[k] ?? [];
});

async function loadUsersForProfile() {
  errorMsg.value = '';
  previewNotice.value = '';
  prodConfirmed.value = false;
  if (!selectedProfileId.value) {
    users.value = [];
    return;
  }
  loadingUsers.value = true;
  try {
    if (isNativeRuntime()) {
      const list = await listDbUsers(selectedProfileId.value);
      users.value = list;
      if (!availableDbs.value.length) {
        try {
          localDbs[selectedProfileId.value] = await listDatabases(selectedProfileId.value);
        } catch {
          // Non-fatal
        }
      }
    } else {
      previewNotice.value =
        '当前处于纯浏览器预览视图，已加载示例账号数据供权限矩阵与多方言 SQL 预览。';
      users.value = [
        {
          username: 'app_readonly',
          host: '%',
          roles: ['role_reader'],
          isSuperuser: false,
          locked: false,
          grants: ["GRANT SELECT ON `biz_db`.* TO 'app_readonly'@'%'"],
        },
        {
          username: 'app_writer',
          host: '10.0.%',
          roles: ['role_dml'],
          isSuperuser: false,
          locked: false,
          grants: ["GRANT SELECT, INSERT, UPDATE ON `biz_db`.* TO 'app_writer'@'10.0.%'"],
        },
        {
          username: 'dba_admin',
          host: 'localhost',
          roles: ['SUPER', 'DBA'],
          isSuperuser: true,
          locked: false,
          grants: ["GRANT ALL PRIVILEGES ON *.* TO 'dba_admin'@'localhost' WITH GRANT OPTION"],
        },
      ];
    }
    if (users.value.length > 0 && !users.value.some((u) => userKeyOf(u) === selectedUserKey.value)) {
      selectedUserKey.value = userKeyOf(users.value[0]);
    }
  } catch (err) {
    errorMsg.value = `查询数据库用户列表失败：${String(err)}`;
    users.value = [];
  } finally {
    loadingUsers.value = false;
  }
}

async function onScopeDbChange() {
  scopeTable.value = '*';
  if (!selectedProfileId.value || scopeDb.value === '*') return;
  const k = `${selectedProfileId.value}:${scopeDb.value}`;
  if ((props.tablesByKey?.[k]?.length ?? 0) > 0 || (localTables[k]?.length ?? 0) > 0) return;
  if (!isNativeRuntime()) return;
  try {
    localTables[k] = await listTables(selectedProfileId.value, scopeDb.value);
  } catch {
    // Non-fatal
  }
}

function applyPrivilegePreset(preset: 'readonly' | 'dml' | 'all' | 'clear') {
  const presets: Record<typeof preset, DbPrivilegeKey[]> = {
    readonly: ['SELECT'],
    dml: ['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'EXECUTE'],
    all: [...ALL_DB_PRIVILEGES],
    clear: [],
  };
  const set = new Set(presets[preset]);
  for (const k of ALL_DB_PRIVILEGES) {
    privChecks[k] = set.has(k);
  }
}

function generateStrongPassword(): string {
  const chars = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%&*';
  let out = 'P@';
  for (let i = 0; i < 14; i += 1) {
    out += chars[Math.floor(Math.random() * chars.length)];
  }
  return out;
}

const checkedPrivileges = computed<DbPrivilegeKey[]>(() =>
  ALL_DB_PRIVILEGES.filter((p) => privChecks[p]),
);

const generatedPlan = computed(() => {
  if (activeTab.value === 'create') {
    const roles = newRolesText.value
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    return generateUserPrivilegeSql({
      engineKey: activeEngineKey.value,
      mode: 'create_user',
      username: newUsername.value,
      host: newHost.value,
      password: newPassword.value,
      locked: newLocked.value,
      database: scopeDb.value,
      roles,
    });
  }

  const user = selectedUser.value;
  if (!user) {
    return { statements: [] as string[], warnings: ['请先在左侧选择目标账号或切换到「新建用户」。'] };
  }

  if (activeTab.value === 'password') {
    return generateUserPrivilegeSql({
      engineKey: activeEngineKey.value,
      mode: 'change_password',
      username: user.username,
      host: user.host ?? '%',
      password: changePwdValue.value,
    });
  }

  return generateUserPrivilegeSql({
    engineKey: activeEngineKey.value,
    mode: matrixAction.value,
    username: user.username,
    host: user.host ?? '%',
    database: scopeDb.value,
    table: scopeTable.value,
    privileges: checkedPrivileges.value,
    withGrantOption: withGrantOption.value,
  });
});

const previewSqlText = computed(() => {
  if (generatedPlan.value.statements.length === 0) {
    return '-- 请完善上方账号或权限配置以生成跨方言权限 SQL 预览。';
  }
  return generatedPlan.value.statements.join('\n');
});

const canExecuteNow = computed(() => {
  if (executing.value || props.busy || generatedPlan.value.statements.length === 0) return false;
  if (isReadOnlyTarget.value) return false;
  if (isProdTarget.value && !prodConfirmed.value) return false;
  return true;
});

async function toggleUserLock(user: DbUserPrivilegeDto) {
  if (isReadOnlyTarget.value) {
    emit('notify', '当前数据源处于只读模式，已禁止修改账号状态');
    return;
  }
  const plan = generateUserPrivilegeSql({
    engineKey: activeEngineKey.value,
    mode: 'toggle_lock',
    username: user.username,
    host: user.host ?? '%',
    locked: !user.locked,
  });
  if (plan.statements.length === 0) return;
  if (!isNativeRuntime()) {
    emit('send-sql-to-editor', `${plan.statements.join('\n')}\n`, selectedProfileId.value, props.initialDbName);
    emit('notify', '已将账号锁定/解锁语句发送至编辑器');
    return;
  }
  executing.value = true;
  errorMsg.value = '';
  try {
    const res = await executeDbPrivilegeSql(selectedProfileId.value, plan.statements);
    emit('notify', res.message || `已${user.locked ? '解锁' : '锁定'}账号 ${user.username}`);
    await loadUsersForProfile();
  } catch (err) {
    errorMsg.value = `变更账号状态失败：${String(err)}`;
  } finally {
    executing.value = false;
  }
}

async function copySqlPreview() {
  if (generatedPlan.value.statements.length === 0) return;
  try {
    await navigator.clipboard.writeText(previewSqlText.value);
    emit('notify', '已复制权限管理 SQL 到剪贴板');
  } catch {
    emit('notify', '复制 SQL 失败');
  }
}

function sendSqlToEditor() {
  if (generatedPlan.value.statements.length === 0) return;
  emit(
    'send-sql-to-editor',
    `-- 权限管理 (${activeProfile.value?.name ?? ''})\n${previewSqlText.value}\n`,
    selectedProfileId.value,
    scopeDb.value === '*' ? props.initialDbName : scopeDb.value,
  );
  emit('close');
}

async function executePrivilegeChanges() {
  if (!canExecuteNow.value) return;
  const stmts = generatedPlan.value.statements;
  if (!isNativeRuntime()) {
    emit('notify', '纯浏览器视图仅支持预览或复制到编辑器，请在桌面客户端执行权限 SQL。');
    return;
  }
  executing.value = true;
  errorMsg.value = '';
  try {
    const res = await executeDbPrivilegeSql(selectedProfileId.value, stmts);
    emit('notify', res.message || `已成功执行 ${res.executed} 条权限变更语句`);
    if (activeTab.value === 'create') {
      newPassword.value = '';
      activeTab.value = 'matrix';
    } else if (activeTab.value === 'password') {
      changePwdValue.value = '';
    }
    prodConfirmed.value = false;
    await loadUsersForProfile();
  } catch (err) {
    errorMsg.value = `执行权限 SQL 失败：${String(err)}`;
  } finally {
    executing.value = false;
  }
}

watch(
  () => props.visible,
  async (vis) => {
    if (!vis) return;
    selectedProfileId.value = props.initialProfileId || sqlConnections.value[0]?.id || '';
    scopeDb.value = props.initialDbName || '*';
    scopeTable.value = '*';
    activeTab.value = 'matrix';
    prodConfirmed.value = false;
    await loadUsersForProfile();
    if (scopeDb.value !== '*') {
      await onScopeDbChange();
    }
  },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card priv-modal">
      <div class="modal-header">
        <span style="display: inline-flex; align-items: center; gap: 8px">
          <span>可视化用户 / 角色与权限管理</span>
          <span v-if="activeProfile" class="pill pill-neutral">
            {{ getEngineDisplayName(activeEngineKey) }}
          </span>
          <span v-if="isProdTarget" class="pill pill-prod">PROD 生产实例</span>
        </span>
        <button class="icon-btn compact" @click="emit('close')">×</button>
      </div>

      <!-- Top Connection Selector -->
      <div class="priv-top-bar">
        <select
          v-model="selectedProfileId"
          class="field"
          style="width: 240px"
          @change="loadUsersForProfile"
        >
          <option v-for="c in sqlConnections" :key="c.id" :value="c.id">
            {{ c.name }} ({{ c.env }} · {{ getEngineDisplayName(engineKeyOf(c)) }})
          </option>
        </select>

        <button
          type="button"
          class="btn btn-sm"
          :disabled="loadingUsers"
          @click="loadUsersForProfile"
        >
          {{ loadingUsers ? '刷新中...' : '刷新用户列表' }}
        </button>

        <button
          type="button"
          class="btn btn-primary btn-sm"
          @click="activeTab = 'create'"
        >
          + 新建用户
        </button>

        <span style="margin-left: auto; font-size: 11.5px; color: var(--text-secondary)">
          共 {{ users.length }} 个账号 / 角色
        </span>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin-bottom: 8px">
        {{ errorMsg }}
      </div>
      <div v-if="previewNotice" class="diff-warning-box">
        {{ previewNotice }}
      </div>

      <!-- Main Split Layout -->
      <div class="priv-split">
        <!-- Left Users List -->
        <div class="priv-user-pane">
          <div class="priv-user-search">
            <input
              v-model="userFilter"
              class="field"
              style="width: 100%; padding: 3px 7px; font-size: 11.5px"
              placeholder="筛选账号、主机或角色..."
            />
          </div>
          <div class="priv-user-list">
            <div v-if="loadingUsers" class="priv-empty">正在读取账号与权限...</div>
            <div v-else-if="filteredUsers.length === 0" class="priv-empty">
              未查询到匹配用户（可点击「+ 新建用户」）
            </div>
            <div
              v-for="u in filteredUsers"
              :key="userKeyOf(u)"
              class="priv-user-row"
              :class="{ active: selectedUserKey === userKeyOf(u) && activeTab !== 'create' }"
              @click="
                selectedUserKey = userKeyOf(u);
                if (activeTab === 'create') activeTab = 'matrix';
              "
            >
              <div class="priv-user-main">
                <span class="priv-user-name">{{ u.username }}</span>
                <span v-if="u.host" class="priv-user-host">@{{ u.host }}</span>
              </div>
              <div class="priv-user-badges">
                <span v-if="u.isSuperuser" class="pill pill-prod" style="font-size: 9.5px">SUPER</span>
                <span v-if="u.locked" class="pill pill-test" style="font-size: 9.5px">已锁定</span>
                <span
                  v-for="r in u.roles.slice(0, 2)"
                  :key="r"
                  class="pill pill-neutral"
                  style="font-size: 9.5px"
                >
                  {{ r }}
                </span>
              </div>
            </div>
          </div>
        </div>

        <!-- Right Management Panel -->
        <div class="priv-right-pane">
          <div class="conn-tabs-bar" style="margin: 0 0 8px; padding-bottom: 6px">
            <div class="conn-tab-list">
              <button
                type="button"
                class="conn-tab"
                :class="{ active: activeTab === 'matrix' }"
                @click="activeTab = 'matrix'"
              >
                库 / 表权限矩阵
              </button>
              <button
                type="button"
                class="conn-tab"
                :class="{ active: activeTab === 'password' }"
                @click="activeTab = 'password'"
              >
                修改密码与状态
              </button>
              <button
                type="button"
                class="conn-tab"
                :class="{ active: activeTab === 'create' }"
                @click="activeTab = 'create'"
              >
                新建用户
              </button>
            </div>
          </div>

          <!-- Selected User Header Summary -->
          <div v-if="selectedUser && activeTab !== 'create'" class="priv-selected-summary">
            <div>
              <strong style="font-family: var(--font-mono)">
                {{ selectedUser.username }}<template v-if="selectedUser.host">@{{ selectedUser.host }}</template>
              </strong>
              <span class="pill" :class="selectedUser.locked ? 'pill-test' : 'pill-dev'" style="margin-left: 6px">
                {{ selectedUser.locked ? '账号已锁定' : '正常启用' }}
              </span>
              <span v-if="selectedUser.roles.length > 0" style="margin-left: 8px; font-size: 11px; color: var(--text-secondary)">
                角色：{{ selectedUser.roles.join(', ') }}
              </span>
            </div>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="executing || isReadOnlyTarget"
              @click="toggleUserLock(selectedUser)"
            >
              {{ selectedUser.locked ? '解锁账号' : '锁定账号' }}
            </button>
          </div>

          <!-- Tab 1: Privilege Matrix -->
          <div v-if="activeTab === 'matrix'" class="priv-section">
            <div class="priv-scope-row">
              <div class="form-field" style="width: 120px">
                <label>操作类型</label>
                <select v-model="matrixAction" class="field">
                  <option value="grant">GRANT 授予</option>
                  <option value="revoke">REVOKE 回收</option>
                </select>
              </div>
              <div class="form-field" style="flex: 1">
                <label>目标库 / Schema</label>
                <select v-model="scopeDb" class="field" style="font-family: var(--font-mono)" @change="onScopeDbChange">
                  <option value="*">* (全局 / 所有库)</option>
                  <option v-for="d in availableDbs" :key="d.name" :value="d.name">
                    {{ d.name }}
                  </option>
                </select>
              </div>
              <div class="form-field" style="flex: 1">
                <label>目标表</label>
                <select
                  v-model="scopeTable"
                  class="field"
                  style="font-family: var(--font-mono)"
                  :disabled="scopeDb === '*'"
                >
                  <option value="*">* (该库下全部对象)</option>
                  <option v-for="tb in availableTables" :key="tb.name" :value="tb.name">
                    {{ tb.name }}
                  </option>
                </select>
              </div>
            </div>

            <div class="priv-preset-bar">
              <span style="font-size: 11.5px; font-weight: 600">权限勾选矩阵：</span>
              <button type="button" class="cell-inline-btn" @click="applyPrivilegePreset('readonly')">只读查询</button>
              <button type="button" class="cell-inline-btn" @click="applyPrivilegePreset('dml')">业务读写</button>
              <button type="button" class="cell-inline-btn" @click="applyPrivilegePreset('all')">全选 9 项</button>
              <button type="button" class="cell-inline-btn" @click="applyPrivilegePreset('clear')">清空</button>
              <label
                v-if="matrixAction === 'grant'"
                style="margin-left: auto; display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; cursor: pointer"
              >
                <input v-model="withGrantOption" type="checkbox" /> WITH GRANT OPTION
              </label>
            </div>

            <div class="priv-matrix-grid">
              <label
                v-for="pKey in ALL_DB_PRIVILEGES"
                :key="pKey"
                class="priv-matrix-cell"
                :class="{ checked: privChecks[pKey] }"
              >
                <input v-model="privChecks[pKey]" type="checkbox" />
                <span style="font-family: var(--font-mono); font-weight: 600">{{ pKey }}</span>
              </label>
            </div>

            <!-- Existing Grants Viewer -->
            <div v-if="selectedUser" style="margin-top: 8px">
              <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin-bottom: 3px">
                当前已有权限声明 ({{ selectedUser.grants.length }})
              </div>
              <pre class="code-viewer" style="max-height: 82px; font-size: 11px">{{
                selectedUser.grants.length > 0
                  ? selectedUser.grants.join('\n')
                  : '-- 暂未查询到显式 GRANT 语句（或无独立对象授权）'
              }}</pre>
            </div>
          </div>

          <!-- Tab 2: Change Password -->
          <div v-else-if="activeTab === 'password'" class="priv-section">
            <div class="form-field" style="margin-bottom: 8px">
              <label>新密码</label>
              <div style="display: flex; gap: 6px">
                <input
                  v-model="changePwdValue"
                  type="password"
                  class="field"
                  style="flex: 1; font-family: var(--font-mono)"
                  placeholder="输入新密码（建议包含大小写字母、数字与符号）"
                />
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="changePwdValue = generateStrongPassword()"
                >
                  生成强密码
                </button>
              </div>
            </div>
          </div>

          <!-- Tab 3: Create New User -->
          <div v-else class="priv-section">
            <div class="priv-create-grid">
              <div class="form-field">
                <label>新用户名</label>
                <input
                  v-model="newUsername"
                  class="field"
                  style="font-family: var(--font-mono)"
                  placeholder="例如：svc_reporting"
                />
              </div>
              <div v-if="activeDialectFamily === 'mysql'" class="form-field">
                <label>允许登录主机 (Host)</label>
                <input
                  v-model="newHost"
                  class="field"
                  style="font-family: var(--font-mono)"
                  placeholder="% 或 10.0.% 或 localhost"
                />
              </div>
              <div class="form-field">
                <label>初始密码</label>
                <div style="display: flex; gap: 4px">
                  <input
                    v-model="newPassword"
                    type="password"
                    class="field"
                    style="flex: 1; font-family: var(--font-mono)"
                    placeholder="设置强密码"
                  />
                  <button
                    type="button"
                    class="btn btn-sm"
                    @click="newPassword = generateStrongPassword()"
                  >
                    随机
                  </button>
                </div>
              </div>
              <div class="form-field">
                <label>初始角色（可选，逗号分隔）</label>
                <input
                  v-model="newRolesText"
                  class="field"
                  style="font-family: var(--font-mono)"
                  placeholder="例如：role_reader"
                />
              </div>
            </div>
            <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 12px; cursor: pointer; margin-top: 6px">
              <input v-model="newLocked" type="checkbox" /> 创建后初始设为锁定状态
            </label>
          </div>

          <!-- Warnings & Real-Time Cross-Dialect SQL Preview -->
          <div v-if="generatedPlan.warnings.length > 0" class="diff-warning-box" style="margin-top: 8px">
            <div v-for="(w, wi) in generatedPlan.warnings" :key="wi">{{ w }}</div>
          </div>

          <div style="margin-top: 8px">
            <div style="font-size: 11.5px; font-weight: 600; margin-bottom: 4px">
              跨方言权限 SQL 预览（{{ getEngineDisplayName(activeEngineKey) }}）
            </div>
            <pre class="code-viewer" style="max-height: 120px">{{ previewSqlText }}</pre>
          </div>

          <!-- PROD Guard -->
          <div
            v-if="isProdTarget && generatedPlan.statements.length > 0"
            class="priv-prod-guard"
          >
            <label style="display: inline-flex; align-items: center; gap: 6px; cursor: pointer">
              <input v-model="prodConfirmed" type="checkbox" />
              <strong>生产实例确认：</strong>我已核对账号权限范围符合最小权限原则，确认立即执行。
            </label>
          </div>
        </div>
      </div>

      <div class="priv-footer">
        <button type="button" class="btn" @click="emit('close')">关闭</button>
        <button
          type="button"
          class="btn"
          :disabled="generatedPlan.statements.length === 0"
          @click="copySqlPreview"
        >
          复制 SQL
        </button>
        <button
          type="button"
          class="btn"
          :disabled="generatedPlan.statements.length === 0"
          @click="sendSqlToEditor"
        >
          发送至编辑器
        </button>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="!canExecuteNow"
          @click="executePrivilegeChanges"
        >
          {{ executing ? '执行中...' : '一键执行权限变更' }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.priv-modal {
  width: min(1020px, 96vw);
  display: flex;
  flex-direction: column;
}

.priv-top-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.priv-split {
  display: grid;
  grid-template-columns: 270px 1fr;
  gap: 10px;
  min-height: 390px;
}

.priv-user-pane {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg-editor);
  overflow: hidden;
  max-height: 58vh;
}

.priv-user-search {
  padding: 6px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.priv-user-list {
  flex: 1;
  overflow-y: auto;
  padding: 4px;
}

.priv-empty {
  padding: 20px 10px;
  text-align: center;
  font-size: 11.5px;
  color: var(--text-muted);
}

.priv-user-row {
  padding: 6px 8px;
  border-radius: 5px;
  cursor: pointer;
  margin-bottom: 2px;
}

.priv-user-row:hover {
  background: var(--bg-hover);
}

.priv-user-row.active {
  background: var(--bg-selection);
  color: var(--text-on-selection);
}

.priv-user-main {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  word-break: break-all;
}

.priv-user-host {
  font-weight: 400;
  color: var(--text-secondary);
}

.priv-user-badges {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
  margin-top: 3px;
}

.priv-right-pane {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.priv-selected-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--bg-raised);
  border: 1px solid var(--border-subtle);
  margin-bottom: 8px;
}

.priv-section {
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 10px;
  background: var(--bg-editor);
}

.priv-scope-row {
  display: flex;
  gap: 8px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}

.priv-preset-bar {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.priv-matrix-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 6px;
}

.priv-matrix-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 9px;
  border-radius: 5px;
  border: 1px solid var(--border);
  background: var(--bg-raised);
  cursor: pointer;
  font-size: 12px;
}

.priv-matrix-cell.checked {
  border-color: var(--accent);
  background: var(--accent-soft);
  color: var(--accent);
}

.priv-create-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.priv-prod-guard {
  margin-top: 8px;
  padding: 7px 10px;
  border-radius: 6px;
  border: 1px solid var(--prod);
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
}

.priv-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 12px;
}
</style>
