<template>
  <!-- ==================== 模式 A：工单详情页回滚与闪回恢复卡片 ==================== -->
  <div v-if="mode === 'detail'" class="ticket-flashback-quick-card">
    <div class="section-card-wrapper">
      <el-card shadow="hover">
        <template #header>
          <div class="table-actions-bar">
            <div class="section-title-wrap">
              <el-icon style="color: var(--c-success);"><Check /></el-icon>
              <span>数据备份与回滚方案 (Rollback & Flashback)</span>
              <el-tag
                size="small"
                :type="rollbackSqlText || rollbackOssKey ? 'success' : 'info'"
                effect="light"
                style="margin-left: 8px;"
              >
                {{ rollbackSqlText || rollbackOssKey ? '已附带应急回滚方案' : '未附带回滚方案' }}
              </el-tag>
            </div>
            <div class="right-actions" style="display: flex; gap: 8px; flex-wrap: wrap;">
              <el-button size="small" type="warning" plain @click="goEnterpriseFlashback">
                时间点闪回回滚工作台
              </el-button>
              <template v-if="rollbackSqlText">
                <el-button size="small" type="primary" plain :icon="Download" @click="handleDownloadRollbackSql">
                  下载回滚 SQL (.sql)
                </el-button>
                <el-button size="small" :icon="CopyDocument" @click="handleCopyText(rollbackSqlText, '回滚 SQL')">
                  复制回滚 SQL
                </el-button>
              </template>
            </div>
          </div>
        </template>

        <div v-if="rollbackSqlText" class="rollback-box-container">
          <MonacoSqlEditor
            :model-value="rollbackSqlText"
            :read-only="true"
            :height="isRollbackExpanded ? '420px' : '260px'"
            :instance-id="instanceId"
            :db-name="dbName"
            :enable-insert-hints="true"
          />
          <div v-if="isRollbackLong" class="rollback-expand-bar" @click="toggleExpand">
            <el-button type="primary" link size="small">
              {{ isRollbackExpanded ? '▲ 收起回滚 SQL 预览高度' : '▼ 展开完整回滚脚本' }}
            </el-button>
          </div>
        </div>
        <div v-else-if="rollbackOssKey" class="rollback-file-box">
          <el-alert title="已上传数据备份/回滚文件" type="success" :closable="false" show-icon>
            <template #default>
              <div style="margin-top: 6px;">
                <span>备份文件 Key：<code>{{ rollbackOssKey }}</code></span>
                <el-button size="small" type="primary" :icon="Download" style="margin-left: 12px;" @click="emit('download-attachment')">
                  下载回滚备份文件
                </el-button>
              </div>
            </template>
          </el-alert>
        </div>
        <div v-else class="text-muted" style="padding: 12px; color: var(--c-text-3);">
          该工单提交时未提供独立回滚脚本；如需按时间点或 Binlog 精准恢复，可点击上方「时间点闪回回滚工作台」。
        </div>
      </el-card>
    </div>

    <!-- 执行前自动备份生成的回滚脚本 -->
    <div v-if="autoRollbackSql" class="section-card-wrapper">
      <el-card shadow="hover">
        <template #header>
          <div class="table-actions-bar">
            <div class="section-title-wrap">
              <el-icon style="color: var(--c-success);"><Check /></el-icon>
              <span>执行前自动备份的回滚脚本</span>
              <el-tag size="small" type="success" effect="light" style="margin-left: 8px;">系统自动生成</el-tag>
            </div>
            <div class="right-actions" style="display: flex; gap: 8px; flex-wrap: wrap;">
              <el-button size="small" type="primary" @click="submitAutoRollbackTicket">提交回滚工单</el-button>
              <el-button size="small" plain :icon="Download" @click="handleDownloadAutoRollback">下载 .sql</el-button>
              <el-button size="small" :icon="CopyDocument" @click="handleCopyText(autoRollbackSql, '自动回滚脚本')">复制</el-button>
            </div>
          </div>
        </template>
        <el-alert
          type="info"
          :closable="false"
          show-icon
          style="margin-bottom: 10px;"
          title="执行 UPDATE / DELETE 前，系统在同一事务里读取了改动前的数据。回滚前请确认这些行在变更后没有被其他业务再次修改。"
        />
        <MonacoSqlEditor
          :model-value="autoRollbackSql"
          :read-only="true"
          height="300px"
          :instance-id="instanceId"
          :db-name="dbName"
        />
      </el-card>
    </div>
  </div>

  <!-- ==================== 模式 B：新建工单页回滚编辑与闪回快捷卡 ==================== -->
  <div v-else class="ticket-flashback-create-card">
    <div class="input-mode-tabs" style="margin-top: 8px;">
      <el-radio-group :model-value="rollbackInputMode" size="default" @update:model-value="emit('update:rollbackInputMode', $event as 'TEXT' | 'FILE')">
        <el-radio-button value="TEXT">在线编写 / 粘贴回滚 SQL</el-radio-button>
        <el-radio-button value="FILE">上传 .sql 备份附件</el-radio-button>
      </el-radio-group>

      <div class="quick-tools" v-if="rollbackInputMode === 'TEXT'">
        <el-button size="small" type="warning" plain @click="goEnterpriseFlashback">
          时间点闪回生成 Undo
        </el-button>
        <el-button size="small" type="success" plain :icon="DocumentCopy" @click="emit('insert-sample')">
          插入标准回滚 SQL 范例
        </el-button>
        <el-button size="small" link @click="emit('clear-rollback')">清空</el-button>
      </div>
    </div>

    <div v-if="rollbackInputMode === 'TEXT'" class="editor-workbench-container rollback-workbench">
      <MonacoSqlEditor
        :model-value="rollbackSqlText || ''"
        height="170px"
        :instance-id="instanceId"
        :db-name="dbName"
        placeholder="在此输入反向回滚 SQL 脚本（如对应 UPDATE 的旧值恢复语句或 DELETE 的补偿插入语句）..."
        @update:model-value="emit('update:rollbackSqlText', $event)"
      />

      <div v-if="rollbackStats" class="editor-status-bar" style="background: var(--c-success-soft); border-color: var(--c-success-border);">
        <div class="status-left">
          <span class="status-chip">
            <el-icon style="vertical-align: middle; margin-right: 2px;"><Tickets /></el-icon>
            行数: <b>{{ rollbackStats.lineCount }}</b> 行
          </span>
          <span class="status-chip">
            <el-icon style="vertical-align: middle; margin-right: 2px;"><Document /></el-icon>
            字符数: <b>{{ rollbackStats.charCount }}</b> 字符
          </span>
          <span class="status-chip">
            <el-icon style="vertical-align: middle; margin-right: 2px;"><Check /></el-icon>
            语句数: <b>{{ rollbackStats.stmtCount }}</b> 条
          </span>
        </div>
        <div class="status-right">
          <el-tag
            v-if="rollbackStats.invalidStatements.length === 0 && (rollbackSqlText || '').trim()"
            size="small"
            type="success"
            effect="light"
          >
            回滚 SQL 语法合规
          </el-tag>
          <el-tag
            v-else-if="rollbackStats.invalidStatements.length > 0"
            size="small"
            type="danger"
            effect="dark"
          >
            存在 {{ rollbackStats.invalidStatements.length }} 处非 SQL 文本
          </el-tag>
        </div>
      </div>
    </div>

    <div v-if="rollbackSqlText && rollbackSqlText.trim() && rollbackCorrelation" class="rollback-correlation-card" style="margin-top: 10px;">
      <el-alert :type="rollbackCorrelation.type" show-icon :closable="false">
        <template #title>
          <div style="font-weight: 700; font-size: 13px;">{{ rollbackCorrelation.title }}</div>
        </template>
        <template #default>
          <div style="font-size: 12px; line-height: 1.6; margin-top: 4px;">
            <div>{{ rollbackCorrelation.desc }}</div>
            <div style="display: flex; gap: 14px; margin-top: 6px; flex-wrap: wrap; align-items: center;">
              <span style="color: var(--c-text-2);">
                执行脚本涉及表：
                <el-tag v-for="t in rollbackCorrelation.execTables" :key="t" size="small" type="primary" effect="plain" style="margin-right: 4px;">{{ t }}</el-tag>
                <span v-if="rollbackCorrelation.execTables.length === 0" style="color: var(--c-text-4);">暂未解析到表名</span>
              </span>
              <span style="color: var(--c-text-2);">
                回滚方案目标表：
                <el-tag v-for="t in rollbackCorrelation.rollbackTables" :key="t" size="small" :type="rollbackCorrelation.matched ? 'success' : 'danger'" effect="plain" style="margin-right: 4px;">{{ t }}</el-tag>
                <span v-if="rollbackCorrelation.rollbackTables.length === 0" style="color: var(--c-text-4);">暂未解析到表名</span>
              </span>
            </div>
          </div>
        </template>
      </el-alert>
    </div>

    <div v-if="rollbackInputMode === 'FILE'" class="upload-wrapper">
      <slot name="upload" />
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Check, CopyDocument, Document, DocumentCopy, Download, Tickets } from '@element-plus/icons-vue'
import MonacoSqlEditor from '../MonacoSqlEditor.vue'
import { setTicketPrefill } from '../../utils/ticketPrefill'
import { isHarmonyRuntime, saveFileViaHarmony } from '../../utils/harmony'

const props = withDefaults(
  defineProps<{
    mode: 'detail' | 'create'
    ticketId?: number | string | null
    instanceId?: number | string | null
    dbName?: string
    rollbackSqlText?: string
    rollbackOssKey?: string
    autoRollbackSql?: string
    rollbackInputMode?: 'TEXT' | 'FILE'
    rollbackStats?: {
      lineCount: number
      charCount: number
      stmtCount: number
      invalidStatements: any[]
    } | null
    rollbackCorrelation?: {
      type: 'success' | 'warning' | 'info' | 'error'
      title: string
      desc: string
      execTables: string[]
      rollbackTables: string[]
      matched: boolean
    } | null
  }>(),
  {
    ticketId: null,
    instanceId: null,
    dbName: '',
    rollbackSqlText: '',
    rollbackOssKey: '',
    autoRollbackSql: '',
    rollbackInputMode: 'TEXT',
    rollbackStats: null,
    rollbackCorrelation: null
  }
)

const emit = defineEmits<{
  (e: 'download-attachment'): void
  (e: 'update:rollbackSqlText', value: string): void
  (e: 'update:rollbackInputMode', value: 'TEXT' | 'FILE'): void
  (e: 'insert-sample'): void
  (e: 'clear-rollback'): void
}>()

const router = useRouter()
const isRollbackExpanded = ref(false)

const isRollbackLong = computed(() => {
  const text = props.rollbackSqlText || ''
  return text.split('\n').length > 6 || text.length > 300
})

const toggleExpand = () => {
  isRollbackExpanded.value = !isRollbackExpanded.value
}

const goEnterpriseFlashback = () => {
  const query: Record<string, string> = { tab: 'flashback' }
  if (props.instanceId) query.instanceId = String(props.instanceId)
  if (props.dbName) query.dbName = props.dbName
  router.push({ path: '/enterprise-ops', query })
}

const handleCopyText = async (text: string, label: string) => {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制至剪贴板`)
  } catch {
    ElMessage.warning('浏览器剪贴板受限，请手动选择复制')
  }
}

const downloadSqlFile = async (filename: string, content: string) => {
  if (isHarmonyRuntime()) {
    const saved = await saveFileViaHarmony(filename, content, 'application/sql;charset=utf-8')
    if (saved) ElMessage.success(`已保存【${filename}】`)
    return
  }
  const blob = new Blob([content], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
  ElMessage.success(`回滚脚本文件【${filename}】已开始下载`)
}

const handleDownloadRollbackSql = async () => {
  if (!props.rollbackSqlText) return
  const tid = props.ticketId || 'ticket'
  const header = `-- 工单编号: #${tid}\n-- 目标数据库: ${props.dbName || 'default'}\n-- 导出时间: ${new Date().toLocaleString()}\n\n`
  await downloadSqlFile(`ticket_${tid}_rollback_${new Date().toISOString().slice(0, 10)}.sql`, header + props.rollbackSqlText)
}

const handleDownloadAutoRollback = async () => {
  if (!props.autoRollbackSql) return
  const tid = props.ticketId || 'ticket'
  await downloadSqlFile(`ticket_${tid}_auto_rollback.sql`, props.autoRollbackSql)
}

const submitAutoRollbackTicket = () => {
  if (!props.autoRollbackSql || !props.instanceId) return
  setTicketPrefill({
    instanceId: props.instanceId,
    dbName: props.dbName || '',
    sqlText: props.autoRollbackSql,
    type: 'DML_CHANGE',
    reason: `回滚工单 #${props.ticketId || ''} 的数据变更`
  })
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}
</script>

<style scoped>
.rollback-expand-bar {
  text-align: center;
  padding: 6px 0;
  border-top: 1px dashed var(--c-border);
  cursor: pointer;
}

.input-mode-tabs {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 10px;
  flex-wrap: wrap;
  gap: 10px;
}

.quick-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.editor-status-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 12px;
  border: 1px solid var(--c-border);
  border-top: none;
  border-radius: 0 0 6px 6px;
  font-size: 12px;
}

.status-left {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
}
</style>
