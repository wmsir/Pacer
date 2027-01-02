<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from '../../i18n';
import {
  normalizeLocalDbType,
  type ColumnMeta,
  type ConnectionProfile,
  type ExtensionMeta,
  type ForeignKeyMeta,
  type IndexMeta,
  type LocalPluginManifest,
  type McpStatusDto,
  type PacerSessionDto,
  type WorkspaceInfoDto,
} from '../../api/ipc';
import { isRedisEngineKey } from '../../utils/sqlTools';
import { IS_MAC } from '../../utils/keymap';
import IdeIcon from '../IdeIcon.vue';

export interface InspectedTableRef {
  profileId: string;
  dbName: string;
  tableName: string;
}

const props = defineProps<{
  mode: 'structure' | 'extensions';
  connections: ConnectionProfile[];
  inspectedTable: InspectedTableRef | null;
  inspectedColumns: ColumnMeta[];
  inspectedIndexes: IndexMeta[];
  inspectedForeignKeys: ForeignKeyMeta[];
  inspectedIsView: boolean;
  pacerSession: PacerSessionDto | null;
  pacerPendingCount: number;
  pacerSyncing: boolean;
  mcpStatus: McpStatusDto | null;
  localPlugins: LocalPluginManifest[];
  workspaceInfo: WorkspaceInfoDto | null;
  extensions: ExtensionMeta[];
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'import-table-data', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-entity-code', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'gen-mock-data', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'view-ddl', profile: ConnectionProfile, dbName: string, tableName: string): void;
  (e: 'refresh-local-plugins'): void;
  (e: 'open-pacer-workflow', scope: 'PENDING_ME' | 'ALL'): void;
  (e: 'open-pacer-server', section?: 'overview' | 'drivers'): void;
  (e: 'sync-pacer-instances'): void;
  (e: 'open-pacer-plugin-hub', tab: 'plugins'): void;
  (e: 'open-local-drivers', dbType: string | null): void;
  (e: 'open-mcp-server'): void;
  (e: 'create-sample-plugin'): void;
  (e: 'reveal-in-explorer', path: string): void;
  (e: 'open-local-file', path: string): void;
}>();

const { t } = useI18n();

const inspectedProfile = computed<ConnectionProfile | undefined>(() => {
  if (!props.inspectedTable) return undefined;
  return props.connections.find((c) => c.id === props.inspectedTable?.profileId);
});

const inspectedIsRedis = computed(() => {
  const prof = inspectedProfile.value;
  if (!prof) return false;
  return isRedisEngineKey(normalizeLocalDbType(prof.dbType));
});

function handleImportTableData() {
  if (!inspectedProfile.value || !props.inspectedTable) return;
  emit('import-table-data', inspectedProfile.value, props.inspectedTable.dbName, props.inspectedTable.tableName);
}

function handleGenEntityCode() {
  if (!inspectedProfile.value || !props.inspectedTable) return;
  emit('gen-entity-code', inspectedProfile.value, props.inspectedTable.dbName, props.inspectedTable.tableName);
}

function handleGenMockData() {
  if (!inspectedProfile.value || !props.inspectedTable) return;
  emit('gen-mock-data', inspectedProfile.value, props.inspectedTable.dbName, props.inspectedTable.tableName);
}

function handleViewDdl() {
  if (!inspectedProfile.value || !props.inspectedTable) return;
  emit('view-ddl', inspectedProfile.value, props.inspectedTable.dbName, props.inspectedTable.tableName);
}

function handleOpenWorkflow() {
  emit('open-pacer-workflow', props.pacerPendingCount > 0 ? 'PENDING_ME' : 'ALL');
}
</script>

<template>
  <!-- Structure & Indexes Inspector -->
  <template v-if="mode === 'structure'">
    <div class="tw-header">
      <span class="tw-title">{{ t('toolStructure') }}</span>
      <div class="tw-actions" style="gap: 4px">
        <template v-if="inspectedTable">
          <template v-if="!inspectedIsRedis">
            <button
              v-if="!inspectedIsView"
              class="icon-btn compact"
              title="导入 CSV / JSON 数据到当前表"
              @click="handleImportTableData"
            >
              导入
            </button>
            <button
              class="icon-btn compact"
              title="生成实体代码 (Java/Go/TS/Python/C#)"
              @click="handleGenEntityCode"
            >
              代码
            </button>
            <button
              v-if="!inspectedIsView"
              class="icon-btn compact"
              title="生成 10 行 Mock INSERT 数据"
              @click="handleGenMockData"
            >
              Mock
            </button>
          </template>
          <button
            class="icon-btn compact"
            title="查看建表 DDL / Key 操作详情"
            @click="handleViewDdl"
          >
            {{ inspectedIsRedis ? 'INFO' : 'DDL' }}
          </button>
        </template>
        <button
          type="button"
          class="oi-icon-btn"
          title="隐藏右侧检查器面板"
          aria-label="隐藏右侧检查器面板"
          @click="emit('close')"
        >
          <IdeIcon name="hide" :size="15" />
        </button>
      </div>
    </div>

    <div class="tw-body">
      <div v-if="!inspectedTable" class="empty-state">
        {{ t('emptyStructureHint') }}
      </div>
      <template v-else>
        <div
          style="
            padding: 8px 10px;
            margin-bottom: 10px;
            background: var(--bg-elevated);
            border: 1px solid var(--border);
            border-radius: 9px;
            font-size: 12px;
          "
        >
          <div style="display: flex; align-items: center; gap: 6px; font-weight: 600; font-family: var(--font-mono)">
            <span>{{ inspectedTable.dbName }}.{{ inspectedTable.tableName }}</span>
            <span v-if="inspectedIsView" class="tree-view-badge">视图</span>
          </div>
          <div style="font-size: 11px; color: var(--text-secondary); margin-top: 3px">
            {{ t('columnsLabel') }}: {{ inspectedColumns.length }} ·
            {{ t('indexesLabel') }}: {{ inspectedIndexes.length }}
          </div>
        </div>

        <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 8px 2px 4px">
          {{ t('columnsLabel') }} ({{ inspectedColumns.length }})
        </div>
        <div
          v-for="col in inspectedColumns"
          :key="col.name"
          style="
            padding: 5px 6px;
            border-bottom: 1px solid var(--border-subtle);
            font-size: 12px;
          "
        >
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 6px">
            <div style="display: inline-flex; align-items: center; gap: 5px; min-width: 0; overflow: hidden; text-overflow: ellipsis">
              <span v-if="col.isPrimaryKey" class="tree-kind-tag pk">PK</span>
              <span style="font-family: var(--font-mono)">{{ col.name }}</span>
            </div>
            <div style="display: flex; align-items: center; gap: 4px; flex-shrink: 0">
              <span style="color: var(--text-secondary); font-family: var(--font-mono); font-size: 11px">
                {{ col.dataType }}
              </span>
              <span
                class="pill"
                :class="col.nullable ? 'pill-neutral' : 'pill-test'"
              >
                {{ col.nullable ? t('nullableYes') : t('nullableNo') }}
              </span>
            </div>
          </div>
          <div
            v-if="col.defaultValue || col.comment"
            style="
              font-size: 11px;
              color: var(--text-muted);
              margin-top: 2px;
              display: flex;
              gap: 8px;
              flex-wrap: wrap;
            "
          >
            <span v-if="col.defaultValue" style="font-family: var(--font-mono)">
              default={{ col.defaultValue }}
            </span>
            <span v-if="col.comment">{{ col.comment }}</span>
          </div>
        </div>

        <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 12px 2px 4px">
          {{ t('indexesLabel') }} ({{ inspectedIndexes.length }})
        </div>
        <div
          v-if="inspectedIndexes.length === 0"
          style="font-size: 11.5px; color: var(--text-muted); padding: 4px 6px"
        >
          无额外索引或驱动暂未返回索引信息
        </div>
        <div
          v-for="idx in inspectedIndexes"
          :key="idx.name"
          style="
            padding: 5px 6px;
            border-bottom: 1px solid var(--border-subtle);
            font-size: 12px;
          "
        >
          <div style="display: flex; align-items: center; gap: 5px">
            <span v-if="idx.unique" class="pill pill-dev">{{ t('uniqueLabel') }}</span>
            <span style="font-family: var(--font-mono); font-weight: 600">{{ idx.name }}</span>
          </div>
          <div style="font-size: 11px; color: var(--text-secondary); font-family: var(--font-mono); margin-top: 2px">
            ({{ idx.columns.join(', ') }})
          </div>
        </div>

        <div style="font-size: 11px; font-weight: 600; color: var(--text-secondary); margin: 12px 2px 4px">
          外键关联 ({{ inspectedForeignKeys.length }})
        </div>
        <div
          v-if="inspectedForeignKeys.length === 0"
          style="font-size: 11.5px; color: var(--text-muted); padding: 4px 6px"
        >
          无外键约束
        </div>
        <div
          v-for="fk in inspectedForeignKeys"
          :key="`${fk.name}-${fk.columnName}`"
          style="
            padding: 5px 6px;
            border-bottom: 1px solid var(--border-subtle);
            font-size: 12px;
          "
        >
          <div style="font-family: var(--font-mono); font-weight: 600">
            {{ fk.columnName }} → {{ fk.referencedTable }}.{{ fk.referencedColumn }}
          </div>
          <div style="font-size: 11px; color: var(--text-secondary); margin-top: 2px">
            {{ fk.name }}
            <template v-if="fk.onDelete"> · ON DELETE {{ fk.onDelete }}</template>
            <template v-if="fk.onUpdate"> · ON UPDATE {{ fk.onUpdate }}</template>
          </div>
        </div>
      </template>
    </div>
  </template>

  <!-- Pacer Extension Center (Hot-Loaded Local Plugins + Built-in Governance Hooks) -->
  <template v-else>
    <div class="tw-header">
      <span class="tw-title">
        <span class="tw-title-text">{{ t('extModalTitle') }}</span>
      </span>
      <div class="tw-actions">
        <button
          type="button"
          class="oi-icon-btn"
          title="重新扫描本地扩展插件"
          aria-label="刷新扩展插件"
          @click="emit('refresh-local-plugins')"
        >
          <IdeIcon name="refresh" :size="15" />
        </button>
        <button
          type="button"
          class="oi-icon-btn"
          title="隐藏右侧检查器面板"
          aria-label="隐藏右侧检查器面板"
          @click="emit('close')"
        >
          <IdeIcon name="hide" :size="15" />
        </button>
      </div>
    </div>
    <div class="tw-body" style="padding: 10px; font-size: 12px; line-height: 1.55">
      <p style="margin: 0 0 6px">{{ t('extEmptyP1') }}</p>
      <p style="margin: 0 0 10px; color: var(--text-secondary)">{{ t('extEmptyP2') }}</p>

      <!-- Built-in Pacer Integrated Enterprise Governance Hub -->
      <div
        style="
          padding: 10px 12px;
          border: 1px solid var(--border);
          border-radius: 10px;
          background: var(--bg-elevated);
          margin-bottom: 10px;
        "
      >
        <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px">
          <strong>Pacer 一体化治理引擎</strong>
          <span class="pill" :class="pacerSession?.connected ? 'pill-dev' : 'pill-neutral'">
            {{ pacerSession?.connected ? '已在线集成' : '未登录平台' }}
          </span>
        </div>
        <div style="font-size: 11.5px; color: var(--text-secondary); margin-bottom: 8px">
          <template v-if="pacerSession?.connected && pacerSession.user">
            当前账号：<strong>{{ pacerSession.user.realName || pacerSession.user.username }}</strong> ·
            已托管 <strong>{{ pacerSession.managedCount }}</strong> 个数据源 ·
            待审批 <strong>{{ pacerPendingCount }}</strong> 条
          </template>
          <template v-else>
            原生内置免编译启用：登录 Pacer 服务端即可零密码同步授权数据库、查询自动脱敏、写操作自动转审批工单并实时追踪流程进度。
          </template>
        </div>
        <div style="display: flex; gap: 6px; flex-wrap: wrap">
          <button
            v-if="pacerSession?.connected"
            class="btn btn-primary btn-sm"
            @click="handleOpenWorkflow"
          >
            流程进度中心{{ pacerPendingCount > 0 ? ` (${pacerPendingCount})` : '' }}
          </button>
          <button
            class="btn btn-sm"
            :class="{ 'btn-primary': !pacerSession?.connected }"
            @click="emit('open-pacer-server')"
          >
            {{ pacerSession?.connected ? '平台账号管理' : '立即登录 Pacer' }}
          </button>
          <button
            v-if="pacerSession?.connected"
            class="btn btn-sm"
            :disabled="pacerSyncing"
            @click="emit('sync-pacer-instances')"
          >
            {{ pacerSyncing ? '同步中...' : '同步托管库' }}
          </button>
          <button
            v-if="pacerSession?.connected"
            class="btn btn-sm"
            @click="emit('open-pacer-server', 'drivers')"
          >
            服务端驱动状态
          </button>
          <button
            class="btn btn-sm"
            @click="emit('open-pacer-plugin-hub', 'plugins')"
          >
            插件与免审策略
          </button>
          <button
            class="btn btn-sm"
            @click="emit('open-local-drivers', null)"
          >
            本地驱动目录
          </button>
          <button
            class="btn btn-sm"
            @click="emit('open-mcp-server')"
          >
            AI MCP 模式{{ mcpStatus?.running ? ' (运行中)' : '' }}
          </button>
        </div>
      </div>

      <!-- Local Workspace JSON Plugin Pack -->
      <div
        style="
          padding: 10px 12px;
          border: 1px solid var(--border);
          border-radius: 10px;
          background: var(--bg-elevated);
          margin-bottom: 10px;
        "
      >
        <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 5px">
          <strong>工作空间本地插件（热加载）</strong>
          <span class="pill pill-dev">{{ localPlugins.length }} 个已加载</span>
        </div>
        <div
          v-if="workspaceInfo"
          style="
            font-family: var(--font-mono);
            font-size: 10.5px;
            color: var(--text-secondary);
            word-break: break-all;
            margin-bottom: 8px;
          "
        >
          目录: {{ workspaceInfo.pluginsDir }}
          <span class="pill pill-neutral" style="margin-left: 4px">
            {{
              workspaceInfo.isPortable
                ? IS_MAC
                  ? '应用同级工作空间'
                  : 'EXE 同级工作空间'
                : '系统数据目录'
            }}
          </span>
        </div>
        <div style="display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 6px">
          <button class="btn btn-primary btn-sm" @click="emit('create-sample-plugin')">
            生成示例插件包
          </button>
          <button
            v-if="workspaceInfo"
            class="btn btn-sm"
            @click="emit('reveal-in-explorer', workspaceInfo.pluginsDir)"
          >
            打开插件目录
          </button>
          <button class="btn btn-sm" @click="emit('refresh-local-plugins')">
            重新扫描
          </button>
        </div>
        <div style="font-size: 11px; color: var(--text-secondary)">
          扩展方法：在插件目录下新建 <code>&lt;插件名&gt;/pacer-plugin.json</code>，配置
          <code>snippets</code>（自动加入「SQL 代码片段」）与 <code>sqlRules</code>（自动注入执行安全拦截规则），无需重新编译即可即时生效。
        </div>

        <div v-if="localPlugins.length > 0" style="margin-top: 8px; display: flex; flex-direction: column; gap: 6px">
          <div
            v-for="plg in localPlugins"
            :key="plg.id"
            style="
              padding: 8px 10px;
              border: 1px solid var(--border);
              border-radius: 8px;
              background: var(--bg-chrome);
            "
          >
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 6px">
              <strong style="font-size: 12px; overflow: hidden; text-overflow: ellipsis">
                {{ plg.name }}
              </strong>
              <span class="pill pill-neutral">v{{ plg.version || '1.0' }}</span>
            </div>
            <div style="font-size: 11px; color: var(--text-secondary); margin-top: 2px">
              {{ plg.description }}
            </div>
            <div style="display: flex; align-items: center; justify-content: space-between; margin-top: 4px; font-size: 10.5px; color: var(--text-muted)">
              <span>模板 {{ plg.snippets.length }} 条 · 审计规则 {{ plg.sqlRules.length }} 条</span>
              <button
                class="cell-inline-btn"
                @click="emit('open-local-file', plg.manifestPath)"
              >
                编辑 JSON
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- Built-in Core Extension Hooks -->
      <div
        style="
          padding: 10px 12px;
          border: 1px solid var(--border);
          border-radius: 10px;
          background: var(--bg-elevated);
          margin-bottom: 8px;
        "
      >
        <div style="font-weight: 600; margin-bottom: 6px">内置核心扩展能力（默认启用）</div>
        <div
          style="
            font-family: var(--font-mono);
            font-size: 10.8px;
            color: var(--text-secondary);
            word-break: break-all;
            display: flex;
            flex-direction: column;
            gap: 4px;
          "
        >
          <div>1. <code>GovernanceExtension</code>（执行前审批拦截 &amp; 审计上报）</div>
          <div>2. <code>AiSqlExtension</code>（Text2SQL &amp; 查询优化）</div>
          <div>3. 内置状态：<code>pacer-extension</code> 默认启用，开箱即用</div>
        </div>
      </div>

      <div v-if="extensions.length > 0">
        <div style="font-weight: 600; margin-bottom: 6px">已启用扩展插件</div>
        <div
          v-for="ext in extensions"
          :key="ext.id"
          style="
            padding: 8px 10px;
            border: 1px solid var(--border);
            border-radius: 8px;
            margin-bottom: 6px;
          "
        >
          <div style="display: flex; justify-content: space-between; align-items: center">
            <strong>{{ ext.name }}</strong>
            <span class="pill pill-neutral">{{ ext.kind }}</span>
          </div>
          <div style="font-size: 11px; color: var(--text-secondary); margin-top: 3px">
            {{ ext.description }}
          </div>
        </div>
      </div>
      <div v-else style="font-size: 11.5px; color: var(--text-muted)">
        当前运行在原生独立模式，已启用全部标准内置插件。
      </div>
    </div>
  </template>
</template>
