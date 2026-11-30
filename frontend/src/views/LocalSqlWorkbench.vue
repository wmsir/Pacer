<template>
  <div class="local-workbench-page">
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
            支持 DataGrip 风格 INSERT 字段内联提示、双击字段速查、AST 风险预检与 SQL 规范化对比（零联网）
          </div>
        </div>
      </div>

      <div class="wb-actions">
        <el-select v-model="dbType" size="small" style="width: 132px" title="SQL 数据库方言">
          <el-option label="MySQL 8.0" value="MYSQL" />
          <el-option label="PostgreSQL" value="POSTGRESQL" />
          <el-option label="TiDB" value="TIDB" />
          <el-option label="达梦 DM8" value="DAMENG" />
          <el-option label="Oracle" value="ORACLE" />
        </el-select>

        <el-button size="small" @click="handleOpenLocalSql">打开 .sql 文件</el-button>
        <el-button size="small" @click="handleSaveLocalSql">保存 .sql</el-button>
        <el-button size="small" @click="loadSampleSql">加载示例</el-button>
        <el-button size="small" link type="info" @click="openCompliance('privacy')">隐私与关于</el-button>
        <el-button size="small" type="primary" @click="goToLoginOrConsole">
          {{ userStore.isAuthenticated ? '返回控制台' : '登录联机平台' }}
        </el-button>
      </div>
    </header>

    <!-- 快捷使用提示条 -->
    <div class="wb-tip-strip">
      <div class="tip-left">
        <span class="file-pill">当前文档：<strong>{{ currentFileName }}</strong></span>
        <span class="hint-desc">
          💡 小技巧：在 <code>INSERT INTO ... VALUES (...)</code> 中可直接看到每个值对应的字段名徽标；<strong>双击任意值或字段</strong>可弹出对应关系浮窗。
        </span>
      </div>
      <div class="tip-right">
        <el-tag size="small" type="info" effect="plain">共 {{ sqlStats.statementCount }} 条语句</el-tag>
        <el-tag v-if="sqlStats.highRiskCount > 0" size="small" type="danger" effect="dark">
          发现 {{ sqlStats.highRiskCount }} 项高危 SQL 风险
        </el-tag>
        <el-tag v-else size="small" type="success" effect="plain">无高危阻断项</el-tag>
      </div>
    </div>

    <!-- 主编辑区：复用已具备 DataGrip INSERT 提示 + 风险预检 + SQL 规范化的 Monaco 工作台 -->
    <main class="wb-editor-stage">
      <SqlMonacoWorkbench
        v-model="sqlText"
        :db-type="dbType"
        height="100%"
        placeholder="在此编写、粘贴或打开本地 .sql 脚本..."
      />
    </main>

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
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import SqlMonacoWorkbench from '../components/SqlMonacoWorkbench.vue'
import HarmonyComplianceDialog from '../components/HarmonyComplianceDialog.vue'
import { analyzeSqlStatements } from '../utils/sqlRiskAnalyzer'
import { useUserStore } from '../store/user'
import {
  consumePendingOpenFileViaHarmony,
  isHarmonyRuntime,
  openTextFileViaHarmony,
  saveFileViaHarmony
} from '../utils/harmony'

const SAMPLE_SQL = `-- 1) 插入全国级复杂开关主表（体验 DataGrip 风格字段内联提示：每个值前自动显示对应字段名，双击可查看完整映射）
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

const router = useRouter()
const userStore = useUserStore()

const dbType = ref('MYSQL')
const currentFileName = ref('示例变更脚本.sql')
const sqlText = ref(SAMPLE_SQL)
const webFileInputRef = ref<HTMLInputElement | null>(null)
const complianceVisible = ref(false)
const complianceTab = ref<'privacy' | 'terms' | 'about'>('privacy')

const sqlStats = computed(() => {
  const analysis = analyzeSqlStatements(sqlText.value || '')
  const highRiskCount = analysis.risks.filter((r) => r.level === 'HIGH').length
  return {
    statementCount: analysis.stmtCount,
    highRiskCount
  }
})

const openCompliance = (tab: 'privacy' | 'terms' | 'about') => {
  complianceTab.value = tab
  complianceVisible.value = true
}

const loadSampleSql = () => {
  sqlText.value = SAMPLE_SQL
  currentFileName.value = '示例变更脚本.sql'
  ElMessage.success('已加载 DataGrip 字段提示与风控预检示例脚本')
}

const handleOpenLocalSql = async () => {
  if (isHarmonyRuntime()) {
    const file = await openTextFileViaHarmony()
    if (!file) return
    sqlText.value = file.content
    currentFileName.value = file.name || '本地脚本.sql'
    ElMessage.success(`已打开本地文件：${currentFileName.value}`)
    return
  }
  webFileInputRef.value?.click()
}

const onWebFilePicked = (e: Event) => {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  if (file.size > 5 * 1024 * 1024) {
    ElMessage.error('本地 SQL 文件不能超过 5 MB')
    input.value = ''
    return
  }
  const reader = new FileReader()
  reader.onload = () => {
    sqlText.value = String(reader.result || '')
    currentFileName.value = file.name
    ElMessage.success(`已打开本地文件：${file.name}`)
  }
  reader.readAsText(file, 'utf-8')
  input.value = ''
}

const handleSaveLocalSql = async () => {
  const filename = currentFileName.value.endsWith('.sql')
    ? currentFileName.value
    : `${currentFileName.value || 'pacer-script'}.sql`
  if (isHarmonyRuntime()) {
    const savedUri = await saveFileViaHarmony(filename, sqlText.value || '', 'application/sql')
    if (savedUri) {
      ElMessage.success(`已保存 SQL 脚本：${filename}`)
    }
    return
  }
  const blob = new Blob([sqlText.value || ''], { type: 'application/sql;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success(`已导出 SQL 脚本：${filename}`)
}

const goToLoginOrConsole = () => {
  if (userStore.isAuthenticated) {
    router.push(userStore.isAdmin ? '/dashboard' : '/ticket-create')
  } else {
    router.push('/login')
  }
}

onMounted(() => {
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
  if (pending && pending.content) {
    sqlText.value = pending.content
    currentFileName.value = pending.name || '打开的脚本.sql'
    ElMessage.success(`已从系统文件管理器打开：${currentFileName.value}`)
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
}

.wb-topbar {
  height: 58px;
  padding: 0 20px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  background: var(--el-bg-color);
  border-bottom: 1px solid var(--el-border-color-lighter);
  flex-shrink: 0;
}

.wb-brand {
  display: flex;
  align-items: center;
  gap: 12px;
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

.wb-tip-strip {
  padding: 8px 20px;
  background: var(--el-fill-color-lighter);
  border-bottom: 1px solid var(--el-border-color-lighter);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12.5px;
  color: var(--el-text-color-regular);
  flex-shrink: 0;
}

.tip-left {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
}

.file-pill {
  white-space: nowrap;
}

.hint-desc {
  color: var(--el-text-color-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.hint-desc code {
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--el-bg-color);
}

.tip-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.wb-editor-stage {
  flex: 1;
  min-height: 0;
  padding: 12px 16px 16px;
  display: flex;
  flex-direction: column;
}

.wb-editor-stage :deep(.sql-workbench) {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
</style>
