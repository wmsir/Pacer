<template>
  <div
    class="local-workbench-page"
    @dragenter.prevent="onDragEnter"
    @dragover.prevent="onDragOver"
    @dragleave.prevent="onDragLeave"
    @drop.prevent="onFileDrop"
  >
    <!-- 顶部桌面工作台工具栏 -->
    <header class="wb-topbar">
      <div class="wb-brand">
        <div class="wb-logo">骥</div>
        <div class="wb-title-group">
          <div class="wb-title">
            稳骥 PacerSQL · 本地 SQL 智能工作台
            <el-tag size="small" type="success" effect="plain" round>纯本地离线模式</el-tag>
          </div>
          <div class="wb-subtitle">
            DataGrip 风格 INSERT 字段内联提示 · 双击字段速查 · AST 风险预检 · 原生 .sql 读写（零联网）
          </div>
        </div>
      </div>

      <div class="wb-actions">
        <el-select v-model="activeTab.dbType" size="small" style="width: 124px" title="SQL 数据库方言">
          <el-option label="MySQL 8.0" value="MYSQL" />
          <el-option label="PostgreSQL" value="POSTGRESQL" />
          <el-option label="TiDB" value="TIDB" />
          <el-option label="达梦 DM8" value="DAMENG" />
          <el-option label="Oracle" value="ORACLE" />
        </el-select>

        <el-dropdown trigger="click" @command="handleInsertTemplate">
          <el-button size="small">SQL 模板 ▾</el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="wide_insert">宽表 INSERT（体验字段内联提示）</el-dropdown-item>
              <el-dropdown-item command="batch_insert">批量多行 INSERT 映射示例</el-dropdown-item>
              <el-dropdown-item command="safe_dml">安全 UPDATE / DELETE（含影响行数注释）</el-dropdown-item>
              <el-dropdown-item command="ddl_standard">标准建表与索引 DDL 规范</el-dropdown-item>
              <el-dropdown-item command="risk_demo">高危 SQL 风控检出演练</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>

        <el-button size="small" title="Ctrl+O 打开本地 .sql 文件" @click="handleOpenLocalSql">
          打开 .sql
        </el-button>
        <el-button size="small" title="Ctrl+S 保存到本地 .sql 文件" @click="handleSaveLocalSql">
          保存 .sql
        </el-button>
        <el-button size="small" link type="info" @click="openCompliance('privacy')">隐私与关于</el-button>
        <el-button size="small" type="primary" @click="goToLoginOrConsole">
          {{ userStore.isAuthenticated ? '返回控制台' : '登录联机平台' }}
        </el-button>
      </div>
    </header>

    <!-- 多标签页切换栏 -->
    <div class="wb-tabbar">
      <div class="wb-tabs-scroll">
        <div
          v-for="tab in tabs"
          :key="tab.id"
          class="wb-tab-item"
          :class="{ active: tab.id === activeTabId }"
          @click="activeTabId = tab.id"
        >
          <span class="tab-dialect-dot" :class="`d-${tab.dbType.toLowerCase()}`"></span>
          <span class="tab-name" :title="tab.name">{{ tab.name }}</span>
          <span v-if="tab.dirty" class="tab-dirty-dot" title="已修改（已自动暂存本地）">●</span>
          <button
            v-if="tabs.length > 1"
            type="button"
            class="tab-close-btn"
            title="关闭标签页"
            @click.stop="closeTab(tab.id)"
          >
            ×
          </button>
        </div>
        <button type="button" class="wb-new-tab-btn" title="新建空白 SQL 脚本" @click="createBlankTab">
          + 新建脚本
        </button>
      </div>

      <div class="wb-tabbar-status">
        <el-tag size="small" type="info" effect="plain">共 {{ sqlStats.statementCount }} 条语句</el-tag>
        <el-tag size="small" type="info" effect="plain">DML {{ sqlStats.dmlCount }} 条</el-tag>
        <el-tag v-if="sqlStats.highRiskCount > 0" size="small" type="danger" effect="dark">
          高危 {{ sqlStats.highRiskCount }}
        </el-tag>
        <el-tag v-else-if="sqlStats.mediumRiskCount > 0" size="small" type="warning" effect="plain">
          中危 {{ sqlStats.mediumRiskCount }}
        </el-tag>
        <el-tag v-else size="small" type="success" effect="plain">语法与风控通过</el-tag>
      </div>
    </div>

    <!-- 快捷使用提示条 -->
    <div class="wb-tip-strip">
      <div class="tip-left">
        <span class="hint-desc">
          💡 <strong>DataGrip 字段提示已开启</strong>：在 <code>INSERT INTO ... VALUES (...)</code> 中每个值前自动显示对应字段名；<strong>双击任意值或字段</strong>弹出映射浮窗；支持直接拖入 <code>.sql</code> 文件，快捷键 <code>Ctrl+O</code> 打开 / <code>Ctrl+S</code> 保存。
        </span>
      </div>
    </div>

    <!-- 主工作区：全高铺满的 Monaco SQL 智能工作台（内置交互式风险诊断与修改建议侧栏） -->
    <main class="wb-main-split">
      <section class="wb-editor-stage">
        <SqlMonacoWorkbench
          v-model="activeTab.sql"
          :db-type="activeTab.dbType"
          height="100%"
          placeholder="在此编写、粘贴或拖入本地 .sql 脚本..."
          @update:model-value="markActiveDirty"
          @stats-change="handleWorkbenchStatsChange"
        />
      </section>
    </main>

    <!-- 拖拽文件遮罩 -->
    <div v-if="isDragOver" class="wb-drop-overlay">
      <div class="wb-drop-card">
        <div class="drop-title">松开鼠标以在新标签页打开 SQL 脚本</div>
        <div class="drop-sub">支持 .sql / .ddl / .dml / .md / .txt（纯本地读取，不上传服务器，上限 5 MB）</div>
      </div>
    </div>

    <!-- 隐藏 Web 文件输入（仅非鸿蒙浏览器兜底使用） -->
    <input
      ref="webFileInputRef"
      type="file"
      accept=".sql,.md,.txt,.ddl,.dml"
      style="display: none"
      @change="onWebFilePicked"
    />

    <HarmonyComplianceDialog v-model="complianceVisible" :initial-tab="complianceTab" />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import SqlMonacoWorkbench from '../components/SqlMonacoWorkbench.vue'
import HarmonyComplianceDialog from '../components/HarmonyComplianceDialog.vue'
import { useUserStore } from '../store/user'
import {
  consumePendingOpenFileViaHarmony,
  isHarmonyRuntime,
  openTextFileViaHarmony,
  saveFileViaHarmony
} from '../utils/harmony'

interface LocalSqlTab {
  id: string
  name: string
  dbType: string
  sql: string
  dirty: boolean
}

const STORAGE_KEY = 'pacer.localWorkbench.tabs.v1'
const ENCRYPTED_SESSION_STORAGE_KEY = 'pacer.localWorkbench.tabs.enc.v1'
const MAX_TABS = 12
const MAX_PERSIST_SQL_LEN = 32 * 1024
const MAX_TOTAL_PERSIST_BYTES = 256 * 1024
const ALLOWED_LOCAL_EXT_RE = /\.(sql|ddl|dml|md|txt)$/i

const TEMPLATES: Record<string, { name: string; dbType: string; sql: string }> = {
  wide_insert: {
    name: '宽表INSERT示例.sql',
    dbType: 'MYSQL',
    sql: `-- 1) 插入全国级复杂开关主表（体验 DataGrip 风格字段内联提示：每个值前自动显示对应字段名，双击任意值弹出映射浮窗）
INSERT INTO CFG_BUSINESS_SWITCH (
    SEQUENCEID, CREATEDATE, UPDATEDATE,
    CONFIGTYPEID, CONFIGTYPENAME, DESCRIPTION,
    KIND1, NAME1, KIND2, NAME2,
    PRODUCTCODE, STATUS, STRUCTURECODE, SYSTEMID
) VALUES (
    20261201093001, NOW(), NOW(),
    'useSealDefaultLogoSwitch', '18070001是否使用签章logo开关', 'XA_NOAT-0005451 CYJ渠道主模板配置',
    'NPT-06-18070001-SCW-cyj', '主模板编号', 'SCW', '对接渠道代码',
    ',18070001,', 'Effective', '00000000', ',B102,'
);

-- 2) 批量多行插入示例（多组 VALUES 同样自动对齐字段提示）
INSERT INTO sys_release_window (window_code, env_level, start_time, end_time, owner_name, enabled)
VALUES
    ('WIN_NIGHT_01', 'PROD', '02:00:00', '04:00:00', 'DBA值班组', 1),
    ('WIN_NOON_02', 'TEST', '12:30:00', '13:30:00', '研发效能组', 1);

-- 3) 预期影响行数规范示例（联机 Dry-Run 将自动核对实际变更行数）
-- 影响行数: 1
UPDATE cfg_business_switch
SET status = 'Inactive', updatedate = NOW()
WHERE sequenceid = 20261201093001;
`
  },
  batch_insert: {
    name: '批量多行INSERT.sql',
    dbType: 'MYSQL',
    sql: `-- 批量多行插入：每行 VALUES 的每个位置都会显示对应列名徽标
INSERT INTO biz_channel_route (
    route_id, channel_code, region_code, priority, weight_pct, fallback_node, status
) VALUES
    (10001, 'CH_NORTH', 'CN-BJ', 1, 60, 'node-bj-02', 'ENABLED'),
    (10002, 'CH_EAST', 'CN-SH', 1, 80, 'node-sh-02', 'ENABLED'),
    (10003, 'CH_SOUTH', 'CN-SZ', 2, 50, 'node-sz-02', 'STANDBY');
`
  },
  safe_dml: {
    name: '安全DML变更规范.sql',
    dbType: 'MYSQL',
    sql: `-- 生产 DML 变更规范：显式声明预期影响行数 + 精准主键 WHERE 条件
-- 影响行数: 1
UPDATE order_settlement_config
SET settle_cycle_days = 3, updated_by = 'dba_review', updated_at = NOW()
WHERE tenant_id = 'T2026' AND config_code = 'SETTLE_DEFAULT';

-- 影响行数: 2
DELETE FROM temp_import_staging
WHERE batch_no = 'BATCH_20261201' AND status = 'EXPIRED';
`
  },
  ddl_standard: {
    name: '标准建表DDL.sql',
    dbType: 'MYSQL',
    sql: `-- 符合企业审计规范的建表与索引定义
CREATE TABLE IF NOT EXISTS biz_approval_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    ticket_no VARCHAR(64) NOT NULL COMMENT '变更工单编号',
    db_name VARCHAR(64) NOT NULL COMMENT '目标数据库名',
    risk_score INT NOT NULL DEFAULT 0 COMMENT 'AST 风险评分',
    reviewer_name VARCHAR(64) NOT NULL COMMENT '复核人',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_ticket_no (ticket_no),
    KEY idx_db_created (db_name, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='SQL 变更审批快照表';
`
  },
  risk_demo: {
    name: '高危SQL风控演练.sql',
    dbType: 'MYSQL',
    sql: `-- 风控检出演练：下方语句刻意包含多类生产禁忌，可观察右侧实时风控面板与编辑器标红告警
-- 1) 缺失 WHERE 条件的全表更新（高危阻断）
UPDATE cfg_business_switch SET status = 'Disabled';

-- 2) 生产禁止的 TRUNCATE / DROP 语句（高危阻断）
TRUNCATE TABLE audit_temp_cache;

-- 3) SELECT * 与小写关键字规范提醒
select * from cfg_business_switch where kind2 = 'SCW';
`
  }
}

const router = useRouter()
const userStore = useUserStore()

function makeTabId(): string {
  return `tab_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`
}

function normalizeLoadedTabs(parsed: unknown): LocalSqlTab[] | null {
  if (!Array.isArray(parsed) || parsed.length === 0) return null
  return parsed.slice(0, MAX_TABS).map((item: any, idx: number) => ({
    id: typeof item?.id === 'string' ? item.id : makeTabId(),
    name: typeof item?.name === 'string' && item.name.trim() ? item.name : `脚本_${idx + 1}.sql`,
    dbType: typeof item?.dbType === 'string' ? item.dbType : 'MYSQL',
    sql: typeof item?.sql === 'string' ? item.sql : '',
    dirty: Boolean(item?.dirty)
  }))
}

async function deriveSessionAesKey(tokenSeed: string): Promise<CryptoKey | null> {
  if (!tokenSeed || typeof crypto === 'undefined' || !crypto.subtle) return null
  const seedBytes = new TextEncoder().encode(`pacer-local-wb-v1::${tokenSeed}`)
  const digest = await crypto.subtle.digest('SHA-256', seedBytes)
  return crypto.subtle.importKey('raw', digest, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt'])
}

async function encryptSessionPayload(plaintext: string, tokenSeed: string): Promise<string | null> {
  const key = await deriveSessionAesKey(tokenSeed)
  if (!key) return null
  const iv = crypto.getRandomValues(new Uint8Array(12))
  const cipherBuf = await crypto.subtle.encrypt(
    { name: 'AES-GCM', iv },
    key,
    new TextEncoder().encode(plaintext)
  )
  const combined = new Uint8Array(iv.length + cipherBuf.byteLength)
  combined.set(iv, 0)
  combined.set(new Uint8Array(cipherBuf), iv.length)
  let bin = ''
  for (let i = 0; i < combined.length; i += 0x2000) {
    bin += String.fromCharCode(...combined.subarray(i, i + 0x2000))
  }
  return btoa(bin)
}

async function decryptSessionPayload(encoded: string, tokenSeed: string): Promise<string | null> {
  const key = await deriveSessionAesKey(tokenSeed)
  if (!key) return null
  const bin = atob(encoded)
  const bytes = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i += 1) {
    bytes[i] = bin.charCodeAt(i)
  }
  if (bytes.length <= 12) return null
  const iv = bytes.subarray(0, 12)
  const cipher = bytes.subarray(12)
  const plainBuf = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, cipher)
  return new TextDecoder().decode(plainBuf)
}

function loadInitialTabs(): LocalSqlTab[] {
  if (!userStore.isAuthenticated) {
    try {
      const raw = localStorage.getItem(STORAGE_KEY)
      if (raw) {
        const normalized = normalizeLoadedTabs(JSON.parse(raw))
        if (normalized) return normalized
      }
    } catch {
      // fallback to sample tab
    }
  }
  return [
    {
      id: 'tab_default_sample',
      name: TEMPLATES.wide_insert.name,
      dbType: TEMPLATES.wide_insert.dbType,
      sql: TEMPLATES.wide_insert.sql,
      dirty: false
    }
  ]
}

async function hydrateEncryptedSessionTabs() {
  if (!userStore.isAuthenticated || !userStore.token) return
  try {
    const encRaw = sessionStorage.getItem(ENCRYPTED_SESSION_STORAGE_KEY)
    if (encRaw) {
      const decrypted = await decryptSessionPayload(encRaw, userStore.token)
      if (decrypted) {
        const normalized = normalizeLoadedTabs(JSON.parse(decrypted))
        if (normalized) {
          tabs.value = normalized
          activeTabId.value = normalized[0].id
        }
      }
    }
    // 已登录会话不再在 localStorage 明文留存历史本地脚本
    localStorage.removeItem(STORAGE_KEY)
  } catch {
    // 忽略过期会话密文
  }
}

const tabs = ref<LocalSqlTab[]>(loadInitialTabs())
const activeTabId = ref<string>(tabs.value[0].id)
const isDragOver = ref(false)
let dragDepth = 0
const webFileInputRef = ref<HTMLInputElement | null>(null)
const complianceVisible = ref(false)
const complianceTab = ref<'privacy' | 'terms' | 'about'>('privacy')

const activeTab = computed<LocalSqlTab>(() => {
  return tabs.value.find(t => t.id === activeTabId.value) || tabs.value[0]
})

const sqlStats = ref({
  statementCount: 0,
  dmlCount: 0,
  highRiskCount: 0,
  mediumRiskCount: 0,
  lowRiskCount: 0
})

const handleWorkbenchStatsChange = (stats: any) => {
  if (!stats) return
  sqlStats.value = {
    statementCount: Number(stats.stmtCount) || 0,
    dmlCount: Number(stats.dmlCount) || 0,
    highRiskCount: Number(stats.highRiskCount) || 0,
    mediumRiskCount: Number(stats.mediumRiskCount) || 0,
    lowRiskCount: Number(stats.lowRiskCount) || 0
  }
}

let persistTimer: ReturnType<typeof setTimeout> | null = null
const schedulePersistTabs = () => {
  if (persistTimer) clearTimeout(persistTimer)
  persistTimer = setTimeout(() => {
    persistTimer = null
    try {
      const enc = new TextEncoder()
      let remainingBudget = MAX_TOTAL_PERSIST_BYTES
      const payload = tabs.value.slice(0, MAX_TABS).map(t => {
        const cap = Math.min(MAX_PERSIST_SQL_LEN, Math.max(0, remainingBudget))
        const truncatedSql = t.sql.length > cap ? t.sql.slice(0, cap) : t.sql
        const usedBytes = enc.encode(truncatedSql).byteLength + 128
        remainingBudget = Math.max(0, remainingBudget - usedBytes)
        return {
          id: t.id,
          name: t.name,
          dbType: t.dbType,
          sql: truncatedSql,
          dirty: t.dirty
        }
      })
      let serialized = JSON.stringify(payload)
      while (enc.encode(serialized).byteLength > MAX_TOTAL_PERSIST_BYTES && payload.length > 1) {
        // 优先保留当前激活标签，淘汰最早的非激活标签
        const dropIdx = payload.findIndex(item => item.id !== activeTabId.value)
        payload.splice(dropIdx >= 0 ? dropIdx : payload.length - 1, 1)
        serialized = JSON.stringify(payload)
      }
      if (enc.encode(serialized).byteLength <= MAX_TOTAL_PERSIST_BYTES) {
        if (userStore.isAuthenticated && userStore.token) {
          localStorage.removeItem(STORAGE_KEY)
          void encryptSessionPayload(serialized, userStore.token)
            .then(cipher => {
              if (cipher) {
                sessionStorage.setItem(ENCRYPTED_SESSION_STORAGE_KEY, cipher)
              }
            })
            .catch(() => {})
        } else {
          localStorage.setItem(STORAGE_KEY, serialized)
        }
      }
    } catch {
      // ignore localStorage quota
    }
  }, 400)
}

watch(
  () => [tabs.value.length, activeTabId.value, activeTab.value?.dbType],
  () => schedulePersistTabs()
)

const markActiveDirty = () => {
  if (activeTab.value && !activeTab.value.dirty) {
    activeTab.value.dirty = true
  }
  schedulePersistTabs()
}

const openInNewOrCurrentTab = (name: string, content: string, dbType = 'MYSQL') => {
  if (tabs.value.length >= MAX_TABS) {
    activeTab.value.name = name
    activeTab.value.sql = content
    activeTab.value.dbType = dbType
    activeTab.value.dirty = false
    schedulePersistTabs()
    return
  }
  const newTab: LocalSqlTab = {
    id: makeTabId(),
    name,
    dbType,
    sql: content,
    dirty: false
  }
  tabs.value.push(newTab)
  activeTabId.value = newTab.id
  schedulePersistTabs()
}

const createBlankTab = () => {
  if (tabs.value.length >= MAX_TABS) {
    ElMessage.warning(`最多同时打开 ${MAX_TABS} 个本地 SQL 标签页`)
    return
  }
  const idx = tabs.value.length + 1
  openInNewOrCurrentTab(`未命名脚本_${idx}.sql`, '-- 在此编写 SQL 脚本\n', activeTab.value?.dbType || 'MYSQL')
}

const closeTab = (id: string) => {
  if (tabs.value.length <= 1) return
  const idx = tabs.value.findIndex(t => t.id === id)
  if (idx < 0) return
  tabs.value.splice(idx, 1)
  if (activeTabId.value === id) {
    activeTabId.value = tabs.value[Math.max(0, idx - 1)].id
  }
  schedulePersistTabs()
}

const handleInsertTemplate = (key: string) => {
  const tpl = TEMPLATES[key]
  if (!tpl) return
  openInNewOrCurrentTab(tpl.name, tpl.sql, tpl.dbType)
  ElMessage.success(`已载入模板：${tpl.name}`)
}

const openCompliance = (tab: 'privacy' | 'terms' | 'about') => {
  complianceTab.value = tab
  complianceVisible.value = true
}

const handleOpenLocalSql = async () => {
  if (isHarmonyRuntime()) {
    const file = await openTextFileViaHarmony()
    if (!file) return
    if (file.ok === false || file.error) {
      ElMessage.error(file.error || '打开本地文件失败')
      return
    }
    if (typeof file.content === 'string') {
      openInNewOrCurrentTab(file.name || '本地脚本.sql', file.content, activeTab.value?.dbType || 'MYSQL')
      ElMessage.success(`已打开本地文件：${file.name || '本地脚本.sql'}`)
    }
    return
  }
  webFileInputRef.value?.click()
}

const loadLocalFileObject = (file: File) => {
  if (!ALLOWED_LOCAL_EXT_RE.test(file.name || '')) {
    ElMessage.warning('仅支持打开 .sql / .ddl / .dml / .md / .txt 文本脚本文件')
    return
  }
  if (file.size > 5 * 1024 * 1024) {
    ElMessage.error('本地 SQL 文件不能超过 5 MB')
    return
  }
  const reader = new FileReader()
  reader.onload = () => {
    openInNewOrCurrentTab(file.name, String(reader.result || ''), activeTab.value?.dbType || 'MYSQL')
    ElMessage.success(`已打开本地文件：${file.name}`)
  }
  reader.onerror = () => {
    ElMessage.error('读取本地文件失败，请检查文件权限或编码格式')
  }
  reader.readAsText(file, 'utf-8')
}

const onWebFilePicked = (e: Event) => {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (file) {
    loadLocalFileObject(file)
  }
  input.value = ''
}

const onDragEnter = () => {
  dragDepth += 1
  isDragOver.value = true
}

const onDragOver = () => {
  isDragOver.value = true
}

const onDragLeave = () => {
  dragDepth = Math.max(0, dragDepth - 1)
  if (dragDepth === 0) {
    isDragOver.value = false
  }
}

const onFileDrop = (e: DragEvent) => {
  dragDepth = 0
  isDragOver.value = false
  const file = e.dataTransfer?.files?.[0]
  if (file) {
    loadLocalFileObject(file)
  }
}

const handleSaveLocalSql = async () => {
  const tab = activeTab.value
  if (!tab) return
  const filename = tab.name.endsWith('.sql') ? tab.name : `${tab.name || 'pacer-script'}.sql`
  if (isHarmonyRuntime()) {
    try {
      const savedUri = await saveFileViaHarmony(filename, tab.sql || '', 'application/sql')
      if (savedUri) {
        tab.dirty = false
        schedulePersistTabs()
        ElMessage.success(`已保存 SQL 脚本：${filename}`)
      }
    } catch (err: any) {
      ElMessage.error(err?.message || '保存本地 SQL 文件失败')
    }
    return
  }
  const blob = new Blob([tab.sql || ''], { type: 'application/sql;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  tab.dirty = false
  schedulePersistTabs()
  ElMessage.success(`已导出 SQL 脚本：${filename}`)
}

const consumeIncomingHarmonyFile = () => {
  let pending = consumePendingOpenFileViaHarmony()
  if (!pending) {
    try {
      const raw = sessionStorage.getItem('pacer_pending_open_file')
      if (raw) {
        sessionStorage.removeItem('pacer_pending_open_file')
        pending = JSON.parse(raw)
      }
    } catch {
      // ignore
    }
  }
  if (pending && (pending.ok === false || pending.error)) {
    ElMessage.error(pending.error || '打开本地 SQL 文件失败')
    return
  }
  if (pending && typeof pending.content === 'string') {
    openInNewOrCurrentTab(pending.name || '打开的脚本.sql', pending.content, activeTab.value?.dbType || 'MYSQL')
    ElMessage.success(`已从系统文件管理器打开：${pending.name || '打开的脚本.sql'}`)
  }
}

const handleGlobalKeydown = (e: KeyboardEvent) => {
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === 's') {
    e.preventDefault()
    void handleSaveLocalSql()
  } else if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === 'o') {
    e.preventDefault()
    void handleOpenLocalSql()
  }
}

const goToLoginOrConsole = () => {
  if (userStore.isAuthenticated) {
    router.push(userStore.isAdmin ? '/dashboard' : '/ticket-create')
  } else {
    router.push('/login')
  }
}

onMounted(() => {
  void hydrateEncryptedSessionTabs()
  consumeIncomingHarmonyFile()
  window.addEventListener('pacer-harmony-open-file', consumeIncomingHarmonyFile)
  window.addEventListener('keydown', handleGlobalKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('pacer-harmony-open-file', consumeIncomingHarmonyFile)
  window.removeEventListener('keydown', handleGlobalKeydown)
  if (persistTimer) {
    clearTimeout(persistTimer)
    persistTimer = null
  }
})
</script>

<style scoped>
.local-workbench-page {
  height: 100vh;
  width: 100vw;
  display: flex;
  flex-direction: column;
  background: var(--el-bg-color-page);
  overflow: hidden;
  position: relative;
}

.wb-topbar {
  height: 56px;
  padding: 0 18px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  background: var(--el-bg-color);
  border-bottom: 1px solid var(--el-border-color-lighter);
  flex-shrink: 0;
}

.wb-brand {
  display: flex;
  align-items: center;
  gap: 11px;
  min-width: 0;
}

.wb-logo {
  width: 34px;
  height: 34px;
  border-radius: 9px;
  background: linear-gradient(135deg, #6d28d9 0%, #2563eb 100%);
  color: #ffffff;
  font-weight: 700;
  font-size: 17px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.wb-title-group {
  min-width: 0;
}

.wb-title {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  display: flex;
  align-items: center;
  gap: 8px;
}

.wb-subtitle {
  font-size: 11.5px;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.wb-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.wb-tabbar {
  height: 38px;
  padding: 0 16px;
  background: var(--el-bg-color);
  border-bottom: 1px solid var(--el-border-color-lighter);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-shrink: 0;
}

.wb-tabs-scroll {
  display: flex;
  align-items: center;
  gap: 4px;
  overflow-x: auto;
  min-width: 0;
  flex: 1;
}

.wb-tab-item {
  height: 30px;
  padding: 0 10px;
  border-radius: 7px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--el-text-color-regular);
  cursor: pointer;
  border: 1px solid transparent;
  background: transparent;
  white-space: nowrap;
  transition: background 0.15s ease, border-color 0.15s ease;
}

.wb-tab-item:hover {
  background: var(--el-fill-color-light);
}

.wb-tab-item.active {
  background: var(--el-color-primary-light-9);
  border-color: var(--el-color-primary-light-5);
  color: var(--el-color-primary);
  font-weight: 600;
}

.tab-dialect-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #3b82f6;
}

.tab-dialect-dot.d-postgresql { background: #2563eb; }
.tab-dialect-dot.d-tidb { background: #dc2626; }
.tab-dialect-dot.d-dameng { background: #7c3aed; }
.tab-dialect-dot.d-oracle { background: #ea580c; }

.tab-name {
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tab-dirty-dot {
  font-size: 9px;
  color: #f59e0b;
}

.tab-close-btn {
  border: none;
  background: transparent;
  color: var(--el-text-color-secondary);
  font-size: 14px;
  line-height: 1;
  padding: 0 2px;
  cursor: pointer;
  border-radius: 4px;
}

.tab-close-btn:hover {
  background: var(--el-fill-color-darker);
  color: var(--el-text-color-primary);
}

.wb-new-tab-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px dashed var(--el-border-color);
  background: transparent;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}

.wb-new-tab-btn:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}

.wb-tabbar-status {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.wb-tip-strip {
  padding: 6px 18px;
  background: var(--el-fill-color-lighter);
  border-bottom: 1px solid var(--el-border-color-lighter);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  flex-shrink: 0;
}

.hint-desc code {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--el-bg-color);
  color: var(--el-text-color-primary);
}

.wb-main-split {
  flex: 1;
  min-height: 0;
  display: flex;
  gap: 12px;
  padding: 12px 16px 14px;
}

.wb-editor-stage {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.wb-editor-stage :deep(.sql-monaco-workbench) {
  flex: 1;
  min-height: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
}

.wb-drop-overlay {
  position: absolute;
  inset: 0;
  z-index: 200;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(4px);
  display: flex;
  align-items: center;
  justify-content: center;
  pointer-events: none;
}

.wb-drop-card {
  padding: 28px 40px;
  border-radius: 14px;
  background: #ffffff;
  border: 2px dashed #4f46e5;
  text-align: center;
  box-shadow: 0 20px 40px rgba(15, 23, 42, 0.25);
}

.drop-title {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
  margin-bottom: 6px;
}

.drop-sub {
  font-size: 12.5px;
  color: #64748b;
}
</style>
