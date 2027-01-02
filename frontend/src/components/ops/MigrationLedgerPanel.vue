<template>
  <div class="ops-subpanel">
    <div class="panel-header-row">
      <div>
        <strong>版本化 Schema 迁移台账 (V__ / R__ / U__ &amp; Git Webhook)</strong>
        <div class="panel-sub">
          全面支持 <code>V&lt;版本&gt;__*.sql</code> 版本迁移、<code>R__*.sql</code> 可重复视图/函数脚本（CRC 变化自动重应用）与 <code>U&lt;版本&gt;__*.sql</code> 配对撤回回滚脚本，并支持 Git Push Webhook 自动同步入库。
        </div>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" :loading="loading" @click="loadLedger">刷新台账</el-button>
        <el-button size="small" type="warning" plain :loading="verifying" @click="verifyMigrations">
          CRC 漂移与乱序检测
        </el-button>
        <el-button size="small" type="success" plain @click="gitWebhookDialogVisible = true">
          Git Webhook 自动同步
        </el-button>
        <el-button size="small" plain @click="openBaselineDialog">打基线标签</el-button>
        <el-button size="small" type="primary" @click="openImportDialog">+ 导入迁移脚本</el-button>
      </div>
    </div>

    <div class="kpi-strip">
      <div class="kpi-box">
        <span class="kpi-lbl">台账版本总数</span>
        <strong class="kpi-num">{{ ledgerRows.length }}</strong>
      </div>
      <div class="kpi-box is-success">
        <span class="kpi-lbl">已应用 / 基线</span>
        <strong class="kpi-num">{{ appliedCount }}</strong>
      </div>
      <div class="kpi-box is-warning">
        <span class="kpi-lbl">待应用版本</span>
        <strong class="kpi-num">{{ pendingCount }}</strong>
      </div>
      <div class="kpi-box is-danger">
        <span class="kpi-lbl">校验漂移 / 异常</span>
        <strong class="kpi-num">{{ driftedCount }}</strong>
      </div>
    </div>

    <el-alert
      v-if="verifyReport"
      :type="verifyReport.passed ? 'success' : 'error'"
      :title="verifyReport.summary"
      show-icon
      closable
      @close="verifyReport = null"
    />

    <el-table :data="ledgerRows" v-loading="loading" border stripe size="small">
      <el-table-column prop="versionRank" label="#" width="56" align="center" />
      <el-table-column label="版本号 / 类型" width="150">
        <template #default="{ row }">
          <el-tag size="small" :type="scriptKindTagType(row)" effect="dark">{{ row.versionTag }}</el-tag>
          <el-tag v-if="resolveScriptKind(row) === 'REPEATABLE'" size="small" type="success" effect="plain" style="margin-left: 4px;">
            R__ 可重复
          </el-tag>
          <el-tag v-else-if="resolveScriptKind(row) === 'UNDO'" size="small" type="warning" effect="plain" style="margin-left: 4px;">
            U__ 撤回
          </el-tag>
          <el-tag v-if="Number(row.baselineFlag) === 1 || row.baselineFlag === true" size="small" type="info" effect="plain" style="margin-left: 4px;">
            基线
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="scriptName" label="脚本文件名" min-width="210" show-overflow-tooltip>
        <template #default="{ row }">
          <code class="mono-inline">{{ row.scriptName }}</code>
          <div class="muted-sub">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="CRC32 校验和" width="130">
        <template #default="{ row }">
          <code class="mono-inline">{{ row.checksumCrc32 || '-' }}</code>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="stateTagType(row.state)" effect="light">
            {{ formatState(row.state) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="关联工单 / 执行人" width="155">
        <template #default="{ row }">
          <div v-if="row.ticketId">
            <el-button link type="primary" size="small" @click="goToTicket(row.ticketId)">
              工单 #{{ row.ticketId }}
            </el-button>
          </div>
          <div class="muted-sub">{{ row.installedBy || '-' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="登记时间" width="155">
        <template #default="{ row }">{{ formatTime(row.installedAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="185" fixed="right">
        <template #default="{ row }">
          <el-button link type="info" @click="previewScript(row)">查看 SQL</el-button>
          <el-button
            v-if="String(row.state || '').toUpperCase() === 'PENDING' || resolveScriptKind(row) === 'REPEATABLE' || resolveScriptKind(row) === 'UNDO'"
            link
            :type="resolveScriptKind(row) === 'UNDO' ? 'warning' : 'primary'"
            :loading="applyingId === row.id"
            @click="applyViaTicket(row)"
          >
            {{ resolveScriptKind(row) === 'UNDO' ? '生成回滚降级工单' : (resolveScriptKind(row) === 'REPEATABLE' ? '重应用提单' : '受控提单应用') }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 导入版本迁移脚本弹窗 -->
    <el-dialog v-model="importDialogVisible" title="导入版本化迁移脚本" width="660px" append-to-body destroy-on-close>
      <el-form :model="importForm" label-width="115px">
        <el-form-item label="脚本文件名" required>
          <el-input v-model="importForm.scriptName" placeholder="支持 V1.2.0__add_idx.sql / R__refresh_views.sql / U1.2.0__drop_idx.sql" />
          <div class="muted-sub" v-if="parsedVersionHint">
            已识别类型：<b>{{ parsedVersionHint.label }}</b> · 标识：<b>{{ parsedVersionHint.versionTag }}</b> · 说明：{{ parsedVersionHint.description }}
          </div>
        </el-form-item>
        <el-form-item label="迁移 SQL 脚本" required>
          <el-input
            v-model="importForm.scriptSql"
            type="textarea"
            :rows="7"
            placeholder="ALTER TABLE orders ADD COLUMN trace_id VARCHAR(64) NULL COMMENT '全链路追踪号';"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="importDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="importing" @click="submitImport">导入台账</el-button>
      </template>
    </el-dialog>

    <!-- 基线打标弹窗 -->
    <el-dialog v-model="baselineDialogVisible" title="设置 Schema 迁移基线版本" width="480px" append-to-body destroy-on-close>
      <el-form :model="baselineForm" label-width="100px">
        <el-form-item label="基线版本号" required>
          <el-input v-model="baselineForm.versionTag" placeholder="例如：V1.0.0" />
        </el-form-item>
        <el-form-item label="基线说明">
          <el-input v-model="baselineForm.description" placeholder="例如：存量生产库初始基线" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="baselineDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="baselining" @click="submitBaseline">确认打标</el-button>
      </template>
    </el-dialog>

    <!-- SQL 脚本预览弹窗 -->
    <el-dialog v-model="sqlPreviewVisible" :title="`迁移脚本详情 · ${previewRow?.scriptName || ''}`" width="660px" append-to-body>
      <pre class="code-panel">{{ previewRow?.scriptSql || '' }}</pre>
    </el-dialog>

    <!-- Git Push Webhook 自动同步配置与在线触发测试弹窗 -->
    <el-dialog v-model="gitWebhookDialogVisible" title="Git Push Webhook 自动同步迁移台账" width="660px" append-to-body destroy-on-close>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px;"
        title="将下方 Webhook 地址配置到内部 Git 仓库（如 GitLab / Gitea / 自建 Git 服务）的 Push 事件中，每次提交 migrations/*.sql（V__/R__/U__）将自动同步进台账并校验 CRC32。"
      />
      <el-form :model="webhookForm" label-width="115px" size="small">
        <el-form-item label="Webhook 地址">
          <el-input :model-value="webhookEndpointUrl" readonly>
            <template #append>
              <el-button @click="copyWebhookUrl">复制地址</el-button>
            </template>
          </el-input>
        </el-form-item>
        <el-row :gutter="10">
          <el-col :span="12">
            <el-form-item label="监听分支">
              <el-input v-model="webhookForm.branch" placeholder="main" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目录前缀">
              <el-input v-model="webhookForm.migrationsDir" placeholder="migrations/" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="模拟同步脚本名">
          <el-input v-model="webhookForm.testFileName" placeholder="migrations/R__sync_order_summary_view.sql" />
        </el-form-item>
        <el-form-item label="模拟同步 SQL">
          <el-input
            v-model="webhookForm.testSql"
            type="textarea"
            :rows="4"
            placeholder="CREATE OR REPLACE VIEW v_order_summary AS SELECT id, status, amount FROM orders;"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="gitWebhookDialogVisible = false">关闭</el-button>
        <el-button type="primary" :loading="webhookSyncing" @click="triggerGitWebhookSync">
          模拟 Push 事件同步入库
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import { parseMigrationScriptMeta } from '../../utils/nextGenGovernanceTools'

const props = defineProps<{
  instanceId?: number | string | ''
  dbName?: string
}>()

const router = useRouter()
const loading = ref(false)
const verifying = ref(false)
const importing = ref(false)
const baselining = ref(false)
const applyingId = ref<number | string | null>(null)
const ledgerRows = ref<any[]>([])
const verifyReport = ref<{ passed: boolean; summary: string } | null>(null)

const importDialogVisible = ref(false)
const baselineDialogVisible = ref(false)
const sqlPreviewVisible = ref(false)
const gitWebhookDialogVisible = ref(false)
const webhookSyncing = ref(false)
const previewRow = ref<any>(null)

const webhookForm = reactive({
  branch: 'main',
  migrationsDir: 'migrations/',
  testFileName: 'migrations/R__refresh_order_view.sql',
  testSql: 'CREATE OR REPLACE VIEW v_order_summary AS SELECT id, status, amount FROM orders;'
})

const webhookEndpointUrl = computed(
  () => `${typeof window !== 'undefined' ? window.location.origin : ''}/pacer/api/v1/platform-parity/migrations/git-webhook`
)

const copyWebhookUrl = async () => {
  try {
    await navigator.clipboard.writeText(webhookEndpointUrl.value)
    ElMessage.success('已复制 Git Webhook 同步地址')
  } catch {
    ElMessage.warning('复制失败，请手动复制')
  }
}

const triggerGitWebhookSync = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  webhookSyncing.value = true
  try {
    const res: any = await request.post('/v1/platform-parity/migrations/git-webhook', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      branch: webhookForm.branch.trim() || 'main',
      ref: `refs/heads/${webhookForm.branch.trim() || 'main'}`,
      files: [
        {
          path: webhookForm.testFileName.trim(),
          content: webhookForm.testSql
        }
      ]
    })
    const cnt = res?.data?.importedCount ?? res?.data?.syncedCount ?? 1
    ElMessage.success(`Git Push Webhook 自动同步成功（处理 ${cnt} 个迁移脚本）`)
    gitWebhookDialogVisible.value = false
    await loadLedger()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || 'Git Webhook 自动同步失败')
  } finally {
    webhookSyncing.value = false
  }
}

const importForm = reactive({
  scriptName: '',
  scriptSql: ''
})

const baselineForm = reactive({
  versionTag: 'V1.0.0',
  description: '存量生产库结构基线'
})

const parsedVersionHint = computed(() => parseMigrationScriptMeta(importForm.scriptName))

const resolveScriptKind = (row: any): 'VERSIONED' | 'REPEATABLE' | 'UNDO' | 'UNKNOWN' => {
  const raw = String(row?.scriptType || row?.migrationType || '').toUpperCase()
  if (raw === 'REPEATABLE' || raw === 'R') return 'REPEATABLE'
  if (raw === 'UNDO' || raw === 'U') return 'UNDO'
  const meta = parseMigrationScriptMeta(String(row?.scriptName || ''))
  if (meta) return meta.scriptKind
  const tag = String(row?.versionTag || '').toUpperCase()
  if (tag.startsWith('R__')) return 'REPEATABLE'
  if (tag.startsWith('U')) return 'UNDO'
  return 'VERSIONED'
}

const scriptKindTagType = (row: any): 'primary' | 'success' | 'warning' => {
  const k = resolveScriptKind(row)
  if (k === 'REPEATABLE') return 'success'
  if (k === 'UNDO') return 'warning'
  return 'primary'
}

const appliedCount = computed(() =>
  ledgerRows.value.filter((r) => ['APPLIED', 'BASELINE', 'SUCCESS'].includes(String(r.state || '').toUpperCase())).length
)
const pendingCount = computed(() =>
  ledgerRows.value.filter((r) => String(r.state || '').toUpperCase() === 'PENDING').length
)
const driftedCount = computed(() =>
  ledgerRows.value.filter((r) => ['DRIFTED', 'CHECKSUM_MISMATCH', 'OUT_OF_ORDER', 'FAILED'].includes(String(r.state || '').toUpperCase())).length
)

const formatState = (s?: string) => {
  const map: Record<string, string> = {
    APPLIED: '已应用',
    BASELINE: '基线版本',
    PENDING: '待应用',
    DRIFTED: 'CRC 漂移',
    CHECKSUM_MISMATCH: '校验漂移',
    OUT_OF_ORDER: '版本乱序',
    FAILED: '应用失败'
  }
  return map[String(s || '').toUpperCase()] || s || '待应用'
}

const stateTagType = (s?: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' => {
  const u = String(s || '').toUpperCase()
  if (u === 'APPLIED' || u === 'BASELINE') return 'success'
  if (u === 'PENDING') return 'warning'
  if (u === 'DRIFTED' || u === 'CHECKSUM_MISMATCH' || u === 'OUT_OF_ORDER' || u === 'FAILED') return 'danger'
  return 'info'
}

const formatTime = (v?: string) => (v ? String(v).replace('T', ' ').slice(0, 19) : '-')

const loadLedger = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/migrations/list', {
      params: {
        instanceId: props.instanceId || undefined,
        dbName: props.dbName || undefined
      }
    })
    ledgerRows.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    ledgerRows.value = []
  } finally {
    loading.value = false
  }
}

const openImportDialog = () => {
  importForm.scriptName = ''
  importForm.scriptSql = ''
  importDialogVisible.value = true
}

const submitImport = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  if (!importForm.scriptName.trim() || !importForm.scriptSql.trim()) {
    ElMessage.warning('请填写脚本文件名与 SQL 内容')
    return
  }
  importing.value = true
  try {
    await request.post('/v1/platform-parity/migrations/import', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      scriptName: importForm.scriptName.trim(),
      scriptSql: importForm.scriptSql,
      scripts: [{ scriptName: importForm.scriptName.trim(), scriptSql: importForm.scriptSql }]
    })
    ElMessage.success('版本迁移脚本已导入台账')
    importDialogVisible.value = false
    await loadLedger()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '导入迁移脚本失败')
  } finally {
    importing.value = false
  }
}

const openBaselineDialog = () => {
  baselineDialogVisible.value = true
}

const submitBaseline = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  baselining.value = true
  try {
    await request.post('/v1/platform-parity/migrations/baseline', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      versionTag: baselineForm.versionTag.trim() || 'V1.0.0',
      description: baselineForm.description.trim() || '基线版本'
    })
    ElMessage.success('Schema 迁移基线打标成功')
    baselineDialogVisible.value = false
    await loadLedger()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '基线打标失败')
  } finally {
    baselining.value = false
  }
}

const verifyMigrations = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  verifying.value = true
  try {
    const res: any = await request.post('/v1/platform-parity/migrations/verify', {
      instanceId: props.instanceId,
      dbName: props.dbName
    })
    const d = res?.data || {}
    const passed = d.passed !== false && Number(d.driftCount ?? d.driftedCount ?? 0) === 0
    verifyReport.value = {
      passed,
      summary: d.summary || (passed ? '全部已登记迁移脚本 CRC32 校验和一致，版本顺序完整无漂移' : `检测到 ${d.driftCount ?? d.driftedCount ?? 1} 项校验漂移或乱序异常`)
    }
    ElMessage.success(passed ? 'CRC 校验全部通过' : '发现版本漂移或乱序，请查看提示')
    await loadLedger()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '漂移检测失败')
  } finally {
    verifying.value = false
  }
}

const applyViaTicket = async (row: any) => {
  applyingId.value = row.id
  const isUndo = resolveScriptKind(row) === 'UNDO'
  const endpoint = isUndo
    ? `/v1/platform-parity/migrations/${encodeURIComponent(String(row.id))}/undo-ticket`
    : `/v1/platform-parity/migrations/${encodeURIComponent(String(row.id))}/apply-ticket`
  try {
    const res: any = await request.post(endpoint, {})
    const tid = res?.data?.ticketId || res?.data?.id
    if (tid) {
      ElMessage.success(
        isUndo
          ? `已为版本 ${row.versionTag} 创建 U__ 回滚降级审批工单 #${tid}`
          : `已为版本 ${row.versionTag} 创建受控变更审批工单 #${tid}`
      )
      router.push(`/ticket/${tid}`)
    } else {
      ElMessage.success(isUndo ? '已生成回滚降级工单' : '已生成受控变更工单')
      await loadLedger()
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '创建迁移工单失败')
  } finally {
    applyingId.value = null
  }
}

const previewScript = (row: any) => {
  previewRow.value = row
  sqlPreviewVisible.value = true
}

const goToTicket = (ticketId: number | string) => {
  router.push(`/ticket/${ticketId}`)
}

watch(() => [props.instanceId, props.dbName], () => {
  void loadLedger()
})

onMounted(() => {
  void loadLedger()
})

defineExpose({ refresh: loadLedger })
</script>

<style scoped>
.ops-subpanel { display: flex; flex-direction: column; gap: 12px; }
.panel-header-row { display: flex; justify-content: space-between; align-items: flex-start; flex-wrap: wrap; gap: 10px; }
.panel-sub { margin-top: 4px; font-size: 12.5px; color: var(--c-text-3); }
.panel-btn-group { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.kpi-strip { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
.kpi-box { background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 8px; padding: 10px 14px; display: flex; flex-direction: column; gap: 4px; }
.kpi-lbl { font-size: 12px; color: var(--c-text-3); }
.kpi-num { font-size: 20px; font-weight: 700; color: var(--c-text); }
.kpi-box.is-success .kpi-num { color: var(--c-success); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.muted-sub { font-size: 11.5px; color: var(--c-text-3); margin-top: 2px; }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.code-panel { margin: 0; padding: 12px 14px; border-radius: 8px; background: #0f172a; color: #e2e8f0; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; overflow-x: auto; max-height: 360px; white-space: pre-wrap; }
</style>
