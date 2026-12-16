<template>
  <div class="sql-audit-rules page-container">
    <div class="page-header-bar">
      <div>
        <h2 style="margin: 0; font-size: 20px; color: var(--c-text);">SQL 审核规则库</h2>
        <p style="margin: 4px 0 0; font-size: 13px; color: var(--c-text-3);">
          内置 36 条 DML / DDL / 命名 / 性能 / 安全规则，支持按环境与引擎灵活启停、调整阻断级别及扩展自定义正则规则。
        </p>
      </div>
      <div style="display: flex; gap: 10px; align-items: center; flex-wrap: wrap;">
        <el-button type="primary" plain @click="testerDrawerVisible = true">在线试跑 SQL 预检</el-button>
        <el-button v-if="canEdit" type="primary" @click="openCustomDialog">+ 新增自定义正则规则</el-button>
        <el-button @click="loadRules" :loading="loading">刷新</el-button>
      </div>
    </div>

    <el-alert
      v-if="!proUnlocked"
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 14px;"
      title="当前为社区版授权：已自动启用 10 条核心安全规则（全量生效且支持自由调整）；标注【专业版】的 26 条深度规则及自定义正则规则在导入专业版/企业版授权后解锁。"
    />

    <!-- KPI 概览 -->
    <div class="kpi-strip">
      <div class="kpi-card">
        <div class="kpi-lbl">规则总数</div>
        <div class="kpi-val">{{ rules.length }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-lbl">当前已启用</div>
        <div class="kpi-val" style="color: var(--c-success);">{{ enabledCount }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-lbl">阻断级 (BLOCK)</div>
        <div class="kpi-val" style="color: var(--c-danger);">{{ blockCount }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-lbl">告警 / 建议</div>
        <div class="kpi-val" style="color: var(--c-warning);">{{ warnInfoCount }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-lbl">自定义规则</div>
        <div class="kpi-val" style="color: var(--c-accent);">{{ customCount }}</div>
      </div>
    </div>

    <!-- 过滤工具条 -->
    <el-card shadow="never" style="margin-bottom: 14px;">
      <div style="display: flex; gap: 12px; align-items: center; flex-wrap: wrap;">
        <el-radio-group v-model="filterCategory" size="small">
          <el-radio-button value="ALL">全部</el-radio-button>
          <el-radio-button value="DML">DML 安全</el-radio-button>
          <el-radio-button value="DDL">DDL 结构</el-radio-button>
          <el-radio-button value="NAMING">命名规范</el-radio-button>
          <el-radio-button value="PERFORMANCE">性能防劣化</el-radio-button>
          <el-radio-button value="SECURITY">高危权限</el-radio-button>
          <el-radio-button value="CUSTOM">自定义</el-radio-button>
        </el-radio-group>
        <el-select v-model="filterEdition" size="small" style="width: 130px;">
          <el-option label="全部版本" value="ALL" />
          <el-option label="社区版核心" value="COMMUNITY" />
          <el-option label="专业版高级" value="PRO" />
        </el-select>
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索规则名称、编码或说明..."
          style="width: 240px;"
        />
      </div>
    </el-card>

    <!-- 规则列表 -->
    <el-card shadow="never">
      <el-table :data="filteredRules" v-loading="loading" border stripe size="small" style="width: 100%;">
        <el-table-column label="规则名称与编码" min-width="240">
          <template #default="{ row }">
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap;">
              <span style="font-weight: 600; color: var(--c-text);">{{ row.ruleName }}</span>
              <el-tag size="small" :type="row.edition === 'PRO' ? 'warning' : 'success'" effect="plain">
                {{ row.edition === 'PRO' ? '专业版' : '社区版' }}
              </el-tag>
              <el-tag v-if="row.builtIn === 0" size="small" type="primary" effect="plain">自定义</el-tag>
            </div>
            <div style="font-family: monospace; font-size: 11px; color: var(--c-text-3); margin-top: 2px;">
              {{ row.ruleCode }}
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="category" label="分类" width="100" align="center">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ categoryLabel(row.category) }}</el-tag>
          </template>
        </el-table-column>

        <el-table-column label="严重级别" width="120" align="center">
          <template #default="{ row }">
            <el-select
              :model-value="row.severity"
              size="small"
              :disabled="!canModifyRule(row)"
              @change="(val: string) => patchRule(row, { severity: val })"
            >
              <el-option label="阻断 (BLOCK)" value="BLOCK" />
              <el-option label="告警 (WARN)" value="WARN" />
              <el-option label="建议 (INFO)" value="INFO" />
            </el-select>
          </template>
        </el-table-column>

        <el-table-column label="生效环境" width="118" align="center">
          <template #default="{ row }">
            <el-select
              :model-value="row.envScope"
              size="small"
              :disabled="!canModifyRule(row)"
              @change="(val: string) => patchRule(row, { envScope: val })"
            >
              <el-option label="全部环境" value="ALL" />
              <el-option label="仅生产 PROD" value="PROD" />
              <el-option label="仅非生产" value="NON_PROD" />
            </el-select>
          </template>
        </el-table-column>

        <el-table-column prop="paramValue" label="阈值 / 正则参数" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">
            <code v-if="row.paramValue" style="font-size: 11.5px;">{{ row.paramValue }}</code>
            <span v-else style="color: var(--c-text-4);">-</span>
          </template>
        </el-table-column>

        <el-table-column prop="description" label="规则说明与建议" min-width="260" show-overflow-tooltip>
          <template #default="{ row }">
            <div style="font-size: 12px; color: var(--c-text-2);">{{ row.description }}</div>
            <div v-if="row.fixSuggestion" style="font-size: 11.5px; color: var(--c-accent); margin-top: 2px;">
              建议：{{ row.fixSuggestion }}
            </div>
          </template>
        </el-table-column>

        <el-table-column label="启用" width="76" align="center" fixed="right">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled === 1"
              :disabled="!canModifyRule(row)"
              @change="(val: boolean) => patchRule(row, { enabled: val ? 1 : 0 })"
            />
          </template>
        </el-table-column>

        <el-table-column label="操作" width="110" align="center" fixed="right" v-if="canEdit">
          <template #default="{ row }">
            <el-button link type="primary" size="small" :disabled="!canModifyRule(row)" @click="openEditParamDialog(row)">
              编辑参数
            </el-button>
            <el-button v-if="row.builtIn === 0" link type="danger" size="small" @click="handleDeleteRule(row)">
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 编辑参数弹窗 -->
    <el-dialog v-model="editDialogVisible" title="编辑规则策略与参数" width="520px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="规则名称">
          <el-input :model-value="editForm.ruleName" disabled />
        </el-form-item>
        <el-form-item label="适用数据库引擎（ALL 或逗号分隔，如 mysql,tidb,postgresql）">
          <el-input v-model="editForm.dbTypes" />
        </el-form-item>
        <el-form-item label="阈值参数或正则表达式">
          <el-input v-model="editForm.paramValue" placeholder="例如 60 / idx_,uk_ / 正则表达式" />
        </el-form-item>
        <el-form-item label="修改建议文案">
          <el-input v-model="editForm.fixSuggestion" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveRuleParam">保存</el-button>
      </template>
    </el-dialog>

    <!-- 新增自定义规则弹窗 -->
    <el-dialog v-model="customDialogVisible" title="新增企业自定义 SQL 正则审核规则" width="560px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="规则名称" required>
          <el-input v-model="customForm.ruleName" placeholder="例如 禁止业务 SQL 直接引用 sys_ 内部表" />
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="规则编码（可选，自动补 CUSTOM_ 前缀）">
              <el-input v-model="customForm.ruleCode" placeholder="例如 CUSTOM_FORBID_SYS_TABLE" />
            </el-form-item>
          </el-col>
          <el-col :span="6">
            <el-form-item label="严重级别">
              <el-select v-model="customForm.severity" style="width: 100%;">
                <el-option label="阻断" value="BLOCK" />
                <el-option label="告警" value="WARN" />
                <el-option label="建议" value="INFO" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="6">
            <el-form-item label="生效环境">
              <el-select v-model="customForm.envScope" style="width: 100%;">
                <el-option label="全部" value="ALL" />
                <el-option label="仅生产" value="PROD" />
                <el-option label="仅非生产" value="NON_PROD" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="匹配正则表达式（不区分大小写，命中即违规）" required>
          <el-input v-model="customForm.paramValue" placeholder="例如 \b(?:FROM|JOIN|UPDATE|INTO)\s+`?sys_[a-z0-9_]+" />
        </el-form-item>
        <el-form-item label="规则说明">
          <el-input v-model="customForm.description" />
        </el-form-item>
        <el-form-item label="修复建议">
          <el-input v-model="customForm.fixSuggestion" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="customDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCustomRule">创建规则</el-button>
      </template>
    </el-dialog>

    <!-- 在线 SQL 审核测试器抽屉 -->
    <el-drawer v-model="testerDrawerVisible" title="在线试跑 SQL 审核规则库" size="680px">
      <el-form label-position="top">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="模拟数据库引擎">
              <el-select v-model="testForm.dbType" style="width: 100%;">
                <el-option label="MySQL" value="mysql" />
                <el-option label="PostgreSQL" value="postgresql" />
                <el-option label="Oracle" value="oracle" />
                <el-option label="达梦 DM8" value="dameng" />
                <el-option label="TiDB" value="tidb" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="模拟运行环境">
              <el-select v-model="testForm.env" style="width: 100%;">
                <el-option label="生产环境 (PROD)" value="PROD" />
                <el-option label="测试环境 (TEST)" value="TEST" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="待检测 SQL 脚本">
          <el-input v-model="testForm.sqlText" type="textarea" :rows="8" style="font-family: monospace;" />
        </el-form-item>
        <el-button type="primary" :loading="testing" @click="runRuleCheckTest">执行规则库检测</el-button>
      </el-form>
      <AuditRuleViolationsPanel :report="testReport" />
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'
import { useUserStore } from '../store/user'
import AuditRuleViolationsPanel, { type AuditRuleReport } from '../components/AuditRuleViolationsPanel.vue'

const userStore = useUserStore()
const rules = ref<any[]>([])
const proUnlocked = ref(false)
const loading = ref(false)
const saving = ref(false)
const filterCategory = ref('ALL')
const filterEdition = ref('ALL')
const keyword = ref('')

const canEdit = computed(() => {
  if (userStore.isAdmin) return true
  const r = String(userStore.userRole || '').toUpperCase()
  return r.includes('ADMIN') || r.includes('DBA')
})

const canModifyRule = (row: any) => {
  if (!canEdit.value) return false
  if (row.edition === 'PRO' && !proUnlocked.value) return false
  return true
}

const filteredRules = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return rules.value.filter(r => {
    if (filterCategory.value !== 'ALL' && r.category !== filterCategory.value) return false
    if (filterEdition.value !== 'ALL' && r.edition !== filterEdition.value) return false
    if (kw) {
      const hay = `${r.ruleCode || ''} ${r.ruleName || ''} ${r.description || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

const enabledCount = computed(() => rules.value.filter(r => r.enabled === 1 && (r.edition !== 'PRO' || proUnlocked.value)).length)
const blockCount = computed(() => rules.value.filter(r => r.severity === 'BLOCK').length)
const warnInfoCount = computed(() => rules.value.filter(r => r.severity !== 'BLOCK').length)
const customCount = computed(() => rules.value.filter(r => r.builtIn === 0).length)

const categoryLabel = (cat: string) => {
  const map: Record<string, string> = {
    DML: 'DML 安全',
    DDL: 'DDL 结构',
    NAMING: '命名规范',
    PERFORMANCE: '性能防劣化',
    SECURITY: '高危权限',
    CUSTOM: '自定义'
  }
  return map[cat] || cat
}

const loadRules = async () => {
  loading.value = true
  try {
    const res: any = await request.get('/v1/audit-rules')
    rules.value = res.data?.rules || []
    proUnlocked.value = Boolean(res.data?.proUnlocked)
  } catch {
    ElMessage.error('加载 SQL 审核规则库失败')
  } finally {
    loading.value = false
  }
}

const patchRule = async (row: any, patch: Record<string, any>) => {
  try {
    const res: any = await request.put(`/v1/audit-rules/${row.id}`, patch)
    Object.assign(row, res.data || patch)
    ElMessage.success('规则策略已更新并立即生效')
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '更新失败')
    }
    loadRules()
  }
}

const editDialogVisible = ref(false)
const editForm = reactive({ id: 0, ruleName: '', dbTypes: 'ALL', paramValue: '', fixSuggestion: '' })
const openEditParamDialog = (row: any) => {
  editForm.id = row.id
  editForm.ruleName = row.ruleName
  editForm.dbTypes = row.dbTypes || 'ALL'
  editForm.paramValue = row.paramValue || ''
  editForm.fixSuggestion = row.fixSuggestion || ''
  editDialogVisible.value = true
}

const saveRuleParam = async () => {
  saving.value = true
  try {
    await request.put(`/v1/audit-rules/${editForm.id}`, {
      dbTypes: editForm.dbTypes,
      paramValue: editForm.paramValue,
      fixSuggestion: editForm.fixSuggestion
    })
    ElMessage.success('规则参数已保存')
    editDialogVisible.value = false
    await loadRules()
  } finally {
    saving.value = false
  }
}

const customDialogVisible = ref(false)
const customForm = reactive({
  ruleName: '',
  ruleCode: '',
  severity: 'WARN',
  envScope: 'ALL',
  paramValue: '',
  description: '',
  fixSuggestion: ''
})

const openCustomDialog = () => {
  if (!proUnlocked.value) {
    ElMessage.warning('自定义正则规则属于专业版功能，请先在【授权管理】导入专业版或企业版授权')
    return
  }
  Object.assign(customForm, { ruleName: '', ruleCode: '', severity: 'WARN', envScope: 'ALL', paramValue: '', description: '', fixSuggestion: '' })
  customDialogVisible.value = true
}

const submitCustomRule = async () => {
  if (!customForm.ruleName.trim() || !customForm.paramValue.trim()) {
    ElMessage.warning('请填写规则名称与正则表达式')
    return
  }
  saving.value = true
  try {
    await request.post('/v1/audit-rules', { ...customForm })
    ElMessage.success('自定义规则已创建并立即生效')
    customDialogVisible.value = false
    await loadRules()
  } finally {
    saving.value = false
  }
}

const handleDeleteRule = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认删除自定义规则【${row.ruleName}】吗？`, '删除确认', { type: 'warning' })
    await request.delete(`/v1/audit-rules/${row.id}`)
    ElMessage.success('已删除')
    await loadRules()
  } catch {}
}

const testerDrawerVisible = ref(false)
const testing = ref(false)
const testReport = ref<AuditRuleReport | null>(null)
const testForm = reactive({
  dbType: 'mysql',
  env: 'PROD',
  sqlText: "CREATE TABLE demo_order (\n  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',\n  amount FLOAT COMMENT '金额',\n  PRIMARY KEY (id)\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='示例订单表';"
})

const runRuleCheckTest = async () => {
  if (!testForm.sqlText.trim()) {
    ElMessage.warning('请输入测试 SQL')
    return
  }
  testing.value = true
  try {
    const res: any = await request.post('/v1/audit-rules/check', { ...testForm })
    testReport.value = res.data || null
  } finally {
    testing.value = false
  }
}

onMounted(loadRules)
</script>

<style scoped>
.page-container {
  padding: 20px 24px;
}
.page-header-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
  gap: 12px;
  flex-wrap: wrap;
}
.kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}
.kpi-card {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 12px 16px;
}
.kpi-lbl {
  font-size: 12px;
  color: var(--c-text-3);
}
.kpi-val {
  font-size: 24px;
  font-weight: 700;
  color: var(--c-text);
  margin-top: 4px;
}
</style>
