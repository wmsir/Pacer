<template>
  <el-card shadow="never" class="gitops-card">
    <template #header>
      <div class="card-header">
        <div>
          <strong>GitOps 仓库自动化变更与 PR / MR SQL 审核集成</strong>
          <div class="sub">监听 PR / MR 中的 SQL 变更自动评分审核、回写评审表格评论与提交状态，并支持在 CI 流水线接入命令行门禁。</div>
        </div>
        <div style="display: flex; gap: 8px;">
          <el-button size="small" plain @click="ciGuideVisible = !ciGuideVisible">
            {{ ciGuideVisible ? '收起 CI 门禁配置' : 'CI 门禁脚本配置说明' }}
          </el-button>
          <el-button type="primary" size="small" @click="openDialog()">新增仓库集成</el-button>
        </div>
      </div>
    </template>

    <el-alert type="info" :closable="false" style="margin-bottom: 12px">
      <template #title>
        Webhook 接收端点：GitHub 请配置 <code>{{ origin }}/api/v1/gitops/webhook/github</code>，GitLab 请配置 <code>{{ origin }}/api/v1/gitops/webhook/gitlab</code>
      </template>
    </el-alert>

    <!-- CI 门禁命令行 cli/pacer_sql_review_ci.py 一键复制配置说明 -->
    <div v-if="ciGuideVisible" class="ci-guide-box">
      <div class="ci-guide-head">
        <div>
          <strong>持续集成 SQL 审核门禁脚本（<code>cli/pacer_sql_review_ci.py</code>）</strong>
          <span class="ci-guide-sub">对接 <code>POST /api/v1/openapi/sql-review-ci</code> · 通过返回码 <code>0</code> · 阻断返回码 <code>2</code></span>
        </div>
        <div style="display: flex; gap: 8px;">
          <el-button size="small" type="primary" plain @click="copyCiCommand">一键复制执行命令</el-button>
          <el-button size="small" plain @click="copyCiYaml">复制流水线 YAML 示例</el-button>
        </div>
      </div>
      <pre class="ci-code-block">{{ ciCommandSnippet }}</pre>
      <pre class="ci-code-block" style="margin-top: 8px;">{{ ciPipelineYamlSnippet }}</pre>
    </div>

    <el-table :data="configs" v-loading="loading" size="small" border>
      <el-table-column prop="name" label="集成名称" min-width="140" />
      <el-table-column prop="provider" label="平台" width="90" />
      <el-table-column prop="repoFullName" label="仓库标识" min-width="165" />
      <el-table-column label="目标实例 / 库" min-width="145">
        <template #default="{ row }">实例 #{{ row.instanceId }} / {{ row.dbName }}</template>
      </el-table-column>
      <el-table-column label="PR/MR 自动审核回评" width="160" align="center">
        <template #default="{ row }">
          <el-tag :type="row.autoReviewPr !== false ? 'success' : 'info'" size="small" effect="plain">
            {{ row.autoReviewPr !== false ? '开启自动回评' : '仅同步工单' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="submitterUsername" label="提交身份" width="105" />
      <el-table-column label="状态" width="80">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '启用' : '停用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="125">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDialog(row)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="form.id ? '编辑 GitOps 集成' : '新增 GitOps 集成'" width="600px">
      <el-form :model="form" label-width="140px">
        <el-form-item label="集成名称" required>
          <el-input v-model="form.name" placeholder="例如：核心交易库 PR SQL 审核" />
        </el-form-item>
        <el-form-item label="代码托管平台">
          <el-radio-group v-model="form.provider">
            <el-radio value="GITHUB">GitHub</el-radio>
            <el-radio value="GITLAB">GitLab</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="仓库标识" required>
          <el-input v-model="form.repoFullName" placeholder="例如：myorg/orders-migrations" />
        </el-form-item>
        <el-form-item label="目标分支">
          <el-input v-model="form.targetBranch" placeholder="main" />
        </el-form-item>
        <el-form-item label="目标实例" required>
          <el-select v-model="form.instanceId" filterable style="width: 100%" placeholder="选择实例">
            <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (#${inst.id})`" :value="inst.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标数据库" required>
          <el-input v-model="form.dbName" placeholder="例如：orders_prod" />
        </el-form-item>
        <el-form-item label="Webhook Secret" required>
          <el-input v-model="form.secret" type="password" show-password :placeholder="form.id ? '留空表示保持原有密钥不变' : '用于校验签名/Token'" />
        </el-form-item>
        <el-form-item label="API 回写 Token">
          <el-input v-model="form.apiToken" type="password" show-password placeholder="可选：配置后自动向 PR/MR 回写审核评论与 Commit Status" />
        </el-form-item>
        <el-form-item label="API Base URL">
          <el-input v-model="form.apiBaseUrl" :placeholder="form.provider === 'GITHUB' ? 'https://api.github.com' : 'https://gitlab.com/api/v4'" />
        </el-form-item>
        <el-form-item label="PR/MR 自动审核回评">
          <el-switch
            v-model="form.autoReviewPr"
            active-text="开启 SQL 评分并回写评审表格"
            inactive-text="关闭"
          />
        </el-form-item>
        <el-form-item label="高危阻断写回状态">
          <el-switch
            v-model="form.postCommitStatus"
            active-text="阻断时标记 Commit Status 失败"
            inactive-text="仅回写评论"
          />
        </el-form-item>
        <el-form-item label="默认提单账号">
          <el-input v-model="form.submitterUsername" placeholder="admin" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="handleSave">保存配置</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'

const loading = ref(false)
const saving = ref(false)
const configs = ref<any[]>([])
const instances = ref<any[]>([])
const dialogVisible = ref(false)
const ciGuideVisible = ref(true)
const origin = window.location.origin

const ciCommandSnippet = computed(
  () =>
    `python3 cli/pacer_sql_review_ci.py \\\n  --url "${origin}/api/v1/openapi/sql-review-ci" \\\n  --api-key "$PACER_OPENAPI_KEY" \\\n  --dialect mysql \\\n  --files "db/migrations/*.sql" \\\n  --output-markdown review_report.md`
)

const ciPipelineYamlSnippet = computed(
  () =>
    `sql_review_gate:\n  stage: test\n  script:\n    - python3 cli/pacer_sql_review_ci.py --url "${origin}/api/v1/openapi/sql-review-ci" --api-key "$PACER_OPENAPI_KEY" --dialect mysql --files "db/migrations/*.sql" --fail-on-warn\n  artifacts:\n    when: always\n    paths:\n      - review_report.md`
)

const form = reactive<any>({
  id: null,
  name: '',
  provider: 'GITHUB',
  repoFullName: '',
  targetBranch: 'main',
  instanceId: undefined,
  dbName: '',
  secret: '',
  apiToken: '',
  apiBaseUrl: '',
  submitterUsername: 'admin',
  autoReviewPr: true,
  postCommitStatus: true,
  enabled: true
})

const copyCiCommand = async () => {
  try {
    await navigator.clipboard.writeText(ciCommandSnippet.value)
    ElMessage.success('已复制 CI SQL 审核门禁命令')
  } catch {
    ElMessage.warning('剪贴板受限，请手动复制')
  }
}

const copyCiYaml = async () => {
  try {
    await navigator.clipboard.writeText(ciPipelineYamlSnippet.value)
    ElMessage.success('已复制 CI 流水线配置示例')
  } catch {
    ElMessage.warning('剪贴板受限，请手动复制')
  }
}

const loadData = async () => {
  loading.value = true
  try {
    const [cRes, iRes]: any = await Promise.all([
      request.get('/v1/gitops/configs'),
      request.get('/v1/instance/list')
    ])
    configs.value = cRes?.data || []
    instances.value = Array.isArray(iRes?.data) ? iRes.data : []
  } catch {
    configs.value = []
  } finally {
    loading.value = false
  }
}

const openDialog = (row?: any) => {
  if (row) {
    Object.assign(form, {
      ...row,
      secret: '',
      apiToken: '',
      autoReviewPr: row.autoReviewPr !== false,
      postCommitStatus: row.postCommitStatus !== false
    })
  } else {
    Object.assign(form, {
      id: null,
      name: '',
      provider: 'GITHUB',
      repoFullName: '',
      targetBranch: 'main',
      instanceId: undefined,
      dbName: '',
      secret: '',
      apiToken: '',
      apiBaseUrl: '',
      submitterUsername: 'admin',
      autoReviewPr: true,
      postCommitStatus: true,
      enabled: true
    })
  }
  dialogVisible.value = true
}

const handleSave = async () => {
  saving.value = true
  try {
    await request.post('/v1/gitops/configs', { ...form })
    ElMessage.success('GitOps 集成配置已保存')
    dialogVisible.value = false
    await loadData()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存 GitOps 配置失败')
  } finally {
    saving.value = false
  }
}

const handleDelete = async (id: number) => {
  try {
    await ElMessageBox.confirm('确定删除该 GitOps Webhook 配置吗？', '删除确认', { type: 'warning' })
    await request.delete(`/v1/gitops/configs/${id}`)
    ElMessage.success('已删除')
    await loadData()
  } catch {
    // cancelled
  }
}

onMounted(loadData)
</script>

<style scoped>
.gitops-card { margin-top: 20px; }
.card-header { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.sub { font-size: 12px; color: #64748b; margin-top: 4px; font-weight: normal; }
.ci-guide-box {
  margin-bottom: 14px;
  padding: 12px 14px;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
}
.ci-guide-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.ci-guide-sub {
  margin-left: 8px;
  font-size: 12px;
  color: var(--c-text-3);
}
.ci-code-block {
  margin: 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  overflow-x: auto;
}
</style>
