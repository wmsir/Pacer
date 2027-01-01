<template>
  <div class="ops-subpanel">
    <div class="panel-header-row">
      <div>
        <strong>开发特性分支沙箱库 (Database Branching)</strong>
        <div class="panel-sub">
          基于主干库一键克隆隔离的开发特性分支（仅表结构或自动脱敏样本数据），开发完成后自动对比主干差异并生成受控合并变更工单，支持 TTL 自动到期回收。
        </div>
      </div>
      <div class="panel-btn-group">
        <el-button size="small" :loading="loading" @click="loadBranches">刷新分支</el-button>
        <el-button size="small" type="primary" @click="openCreateDialog">+ 一键克隆特性分支库</el-button>
      </div>
    </div>

    <div class="kpi-strip">
      <div class="kpi-box">
        <span class="kpi-lbl">沙箱分支总数</span>
        <strong class="kpi-num">{{ branches.length }}</strong>
      </div>
      <div class="kpi-box is-success">
        <span class="kpi-lbl">活跃分支</span>
        <strong class="kpi-num">{{ activeCount }}</strong>
      </div>
      <div class="kpi-box is-warning">
        <span class="kpi-lbl">含脱敏样本分支</span>
        <strong class="kpi-num">{{ maskedSeedCount }}</strong>
      </div>
      <div class="kpi-box">
        <span class="kpi-lbl">已生成合并工单</span>
        <strong class="kpi-num">{{ mergedCount }}</strong>
      </div>
    </div>

    <el-table :data="branches" v-loading="loading" border stripe size="small">
      <el-table-column prop="branchName" label="特性分支名称" min-width="155">
        <template #default="{ row }">
          <div style="font-weight: 600;">{{ row.branchName }}</div>
          <code class="mono-inline muted-sub">{{ row.branchSchemaName }}</code>
        </template>
      </el-table-column>
      <el-table-column label="主干源库" min-width="180">
        <template #default="{ row }">
          <b>{{ getInstanceName(row.parentInstanceId) }}</b> / <code>{{ row.parentDbName }}</code>
        </template>
      </el-table-column>
      <el-table-column label="克隆模式" width="145" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.seedMode === 'MASKED_SAMPLE' ? 'warning' : 'primary'" effect="plain">
            {{ row.seedMode === 'MASKED_SAMPLE' ? `脱敏样本 (${row.sampleRowsLimit || 100}行)` : '仅克隆表结构' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="TTL / 到期回收" width="170">
        <template #default="{ row }">
          <div>有效期 <b>{{ row.ttlHours || 24 }}h</b></div>
          <div class="muted-sub">{{ formatTime(row.expiresAt) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="合并工单" width="110" align="center">
        <template #default="{ row }">
          <el-button v-if="row.mergedTicketId" link type="primary" size="small" @click="goToTicket(row.mergedTicketId)">
            #{{ row.mergedTicketId }}
          </el-button>
          <span v-else class="muted-sub">未合并</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="96" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="statusTagType(row.status)" effect="dark">{{ formatStatus(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="215" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="String(row.status || '').toUpperCase() === 'ACTIVE'"
            link
            type="primary"
            :loading="actionId === row.id && actionKind === 'merge'"
            @click="diffAndMergeTicket(row)"
          >
            Diff 并一键合并提单
          </el-button>
          <el-button
            v-if="String(row.status || '').toUpperCase() === 'ACTIVE'"
            link
            type="danger"
            :loading="actionId === row.id && actionKind === 'drop'"
            @click="dropBranch(row)"
          >
            立即回收
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- Diff 合并预览反馈 -->
    <el-card v-if="lastMergePreview" shadow="never">
      <template #header>
        <div class="panel-header-row" style="margin-bottom: 0;">
          <strong>主干 vs 分支结构差异与合并工单 · {{ lastMergePreview.branchName }}</strong>
          <div class="panel-btn-group">
            <el-button v-if="lastMergePreview.ticketId" size="small" type="primary" @click="goToTicket(lastMergePreview.ticketId)">
              打开合并工单 #{{ lastMergePreview.ticketId }}
            </el-button>
            <el-button size="small" link @click="lastMergePreview = null">收起</el-button>
          </div>
        </div>
      </template>
      <p class="panel-sub" style="margin-bottom: 8px;">{{ lastMergePreview.summary }}</p>
      <pre class="code-panel">{{ lastMergePreview.diffSql }}</pre>
    </el-card>

    <!-- 新建开发特性分支库弹窗 -->
    <el-dialog v-model="createDialogVisible" title="一键克隆开发特性分支沙箱库" width="560px" append-to-body destroy-on-close>
      <el-form :model="form" label-width="115px">
        <el-form-item label="主干实例" required>
          <el-select v-model="form.parentInstanceId" filterable style="width: 100%;">
            <el-option v-for="inst in instances" :key="`br-${inst.id}`" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="主干数据库" required>
          <el-input v-model="form.parentDbName" placeholder="如 orders_prod" />
        </el-form-item>
        <el-form-item label="分支标识名" required>
          <el-input v-model="form.branchName" placeholder="例如：feat_coupon_v2（自动映射为 pacer_branch_feat_coupon_v2）" />
        </el-form-item>
        <el-form-item label="数据初始化模式">
          <el-radio-group v-model="form.seedMode">
            <el-radio value="SCHEMA_ONLY">仅克隆表结构 (秒级)</el-radio>
            <el-radio value="MASKED_SAMPLE">表结构 + 动态脱敏样本数据</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.seedMode === 'MASKED_SAMPLE'" label="每表脱敏行数">
          <el-input-number v-model="form.sampleRowsLimit" :min="10" :max="2000" :step="50" />
        </el-form-item>
        <el-form-item label="自动回收 TTL">
          <el-input-number v-model="form.ttlHours" :min="1" :max="720" :step="12" />
          <span class="muted-sub" style="margin-left: 8px;">小时后自动清理隔离分支库</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreateBranch">立即克隆分支</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../utils/request'

const props = defineProps<{
  instances: any[]
  instanceId?: number | string | ''
  dbName?: string
}>()

const router = useRouter()
const loading = ref(false)
const creating = ref(false)
const branches = ref<any[]>([])
const createDialogVisible = ref(false)
const actionId = ref<number | string | null>(null)
const actionKind = ref<'merge' | 'drop' | ''>('')
const lastMergePreview = ref<{ branchName: string; summary: string; diffSql: string; ticketId?: number | string } | null>(null)

const form = reactive({
  parentInstanceId: '' as number | string | '',
  parentDbName: '',
  branchName: '',
  seedMode: 'SCHEMA_ONLY' as 'SCHEMA_ONLY' | 'MASKED_SAMPLE',
  sampleRowsLimit: 100,
  ttlHours: 24
})

const activeCount = computed(() =>
  branches.value.filter((b) => String(b.status || '').toUpperCase() === 'ACTIVE').length
)
const maskedSeedCount = computed(() =>
  branches.value.filter((b) => String(b.seedMode || '').toUpperCase() === 'MASKED_SAMPLE').length
)
const mergedCount = computed(() => branches.value.filter((b) => Boolean(b.mergedTicketId)).length)

const getInstanceName = (id: number | string | null | undefined) => {
  const hit = props.instances.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
}

const formatStatus = (s?: string) => {
  const map: Record<string, string> = {
    ACTIVE: '活跃运行',
    MERGED: '已合并',
    DROPPED: '已回收',
    EXPIRED: '已过期回收'
  }
  return map[String(s || '').toUpperCase()] || s || '活跃'
}

const statusTagType = (s?: string): 'success' | 'info' | 'warning' | 'danger' => {
  const u = String(s || '').toUpperCase()
  if (u === 'ACTIVE') return 'success'
  if (u === 'MERGED') return 'warning'
  return 'info'
}

const formatTime = (v?: string) => (v ? String(v).replace('T', ' ').slice(0, 19) : '-')

const loadBranches = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/branches', {
      params: { parentInstanceId: props.instanceId || undefined }
    })
    branches.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    branches.value = []
  } finally {
    loading.value = false
  }
}

const openCreateDialog = () => {
  form.parentInstanceId = props.instanceId || props.instances[0]?.id || ''
  form.parentDbName = props.dbName || ''
  form.branchName = ''
  form.seedMode = 'SCHEMA_ONLY'
  form.sampleRowsLimit = 100
  form.ttlHours = 24
  createDialogVisible.value = true
}

const submitCreateBranch = async () => {
  if (!form.parentInstanceId || !form.parentDbName.trim() || !form.branchName.trim()) {
    ElMessage.warning('请完整填写主干实例、主干数据库与分支名称')
    return
  }
  creating.value = true
  try {
    await request.post('/v1/platform-parity/branches/create', {
      parentInstanceId: form.parentInstanceId,
      parentDbName: form.parentDbName.trim(),
      branchName: form.branchName.trim(),
      seedMode: form.seedMode,
      sampleRowsLimit: form.sampleRowsLimit,
      ttlHours: form.ttlHours
    })
    ElMessage.success(`开发特性分支沙箱「${form.branchName}」克隆成功`)
    createDialogVisible.value = false
    await loadBranches()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '克隆沙箱分支失败')
  } finally {
    creating.value = false
  }
}

const diffAndMergeTicket = async (row: any) => {
  actionId.value = row.id
  actionKind.value = 'merge'
  try {
    const res: any = await request.post(`/v1/platform-parity/branches/${encodeURIComponent(String(row.id))}/diff-merge-ticket`, {})
    const d = res?.data || {}
    lastMergePreview.value = {
      branchName: row.branchName,
      summary: d.summary || '已完成分支与主干结构差异比对并生成合并变更工单',
      diffSql: d.diffSql || d.mergeSql || '-- 当前分支与主干结构完全一致，无需变更',
      ticketId: d.ticketId || d.mergedTicketId
    }
    ElMessage.success(d.ticketId ? `已生成合并审批工单 #${d.ticketId}` : '分支结构差异比对完成')
    await loadBranches()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '分支比对与合并提单失败')
  } finally {
    actionId.value = null
    actionKind.value = ''
  }
}

const dropBranch = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认立即销毁并回收沙箱分支「${row.branchSchemaName || row.branchName}」吗？该操作不影响主干库。`, '回收确认', {
      type: 'warning'
    })
  } catch {
    return
  }
  actionId.value = row.id
  actionKind.value = 'drop'
  try {
    await request.post(`/v1/platform-parity/branches/${encodeURIComponent(String(row.id))}/drop`, {})
    ElMessage.success('沙箱分支已安全回收')
    await loadBranches()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '回收沙箱分支失败')
  } finally {
    actionId.value = null
    actionKind.value = ''
  }
}

const goToTicket = (ticketId: number | string) => {
  router.push(`/ticket/${ticketId}`)
}

watch(() => props.instanceId, () => {
  void loadBranches()
})

onMounted(() => {
  void loadBranches()
})

defineExpose({ refresh: loadBranches })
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
.muted-sub { font-size: 11.5px; color: var(--c-text-3); margin-top: 2px; }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
.code-panel { margin: 0; padding: 12px 14px; border-radius: 8px; background: #0f172a; color: #e2e8f0; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; overflow-x: auto; max-height: 280px; white-space: pre-wrap; }
</style>
