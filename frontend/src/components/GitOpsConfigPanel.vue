<template>
  <el-card shadow="never" class="gitops-card">
    <template #header>
      <div class="card-header">
        <div>
          <strong>GitOps 仓库自动化变更集成（GitHub / GitLab Webhook）</strong>
          <div class="sub">监听 PR / MR 中的 SQL 变更并自动生成审核工单，审核结果自动回写为 PR / MR 评论。</div>
        </div>
        <el-button type="primary" size="small" @click="openDialog()">新增仓库集成</el-button>
      </div>
    </template>

    <el-alert type="info" :closable="false" style="margin-bottom: 12px">
      <template #title>
        Webhook 接收端点：GitHub 请配置 <code>{{ origin }}/api/v1/gitops/webhook/github</code>，GitLab 请配置 <code>{{ origin }}/api/v1/gitops/webhook/gitlab</code>
      </template>
    </el-alert>

    <el-table :data="configs" v-loading="loading" size="small" border>
      <el-table-column prop="name" label="集成名称" min-width="140" />
      <el-table-column prop="provider" label="平台" width="95" />
      <el-table-column prop="repoFullName" label="仓库标识" min-width="170" />
      <el-table-column label="目标实例 / 库" min-width="150">
        <template #default="{ row }">实例 #{{ row.instanceId }} / {{ row.dbName }}</template>
      </el-table-column>
      <el-table-column prop="submitterUsername" label="提交身份" width="110" />
      <el-table-column label="状态" width="85">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '启用' : '停用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="130">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDialog(row)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="form.id ? '编辑 GitOps 集成' : '新增 GitOps 集成'" width="580px">
      <el-form :model="form" label-width="120px">
        <el-form-item label="集成名称" required>
          <el-input v-model="form.name" placeholder="例如：核心交易库 GitHub PR 审核" />
        </el-form-item>
        <el-form-item label="Git 平台">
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
          <el-input v-model="form.apiToken" type="password" show-password placeholder="可选：配置后自动向 PR/MR 回写审核评论" />
        </el-form-item>
        <el-form-item label="API Base URL">
          <el-input v-model="form.apiBaseUrl" :placeholder="form.provider === 'GITHUB' ? 'https://api.github.com' : 'https://gitlab.com/api/v4'" />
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
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../utils/request'

const loading = ref(false)
const saving = ref(false)
const configs = ref<any[]>([])
const instances = ref<any[]>([])
const dialogVisible = ref(false)
const origin = window.location.origin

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
  enabled: true
})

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
    Object.assign(form, { ...row, secret: '', apiToken: '' })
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
.card-header { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.sub { font-size: 12px; color: #64748b; margin-top: 4px; font-weight: normal; }
</style>
