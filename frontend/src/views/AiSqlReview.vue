<template>
  <div class="ai-sql-review-container">
    <div class="page-header-flex">
      <div>
        <h2 class="page-title">AI SQL 智能审查与架构诊断</h2>
        <div class="page-subtitle">基于大模型（DeepSeek / 通义千问 / OpenAI / 智谱 GLM）进行 SQL 性能优化、风险审计与执行计划深度解析</div>
      </div>
      <div class="header-actions">
        <el-tag size="default" type="info" effect="plain">
          今日配额: <b>{{ quota.usedToday }} / {{ quota.dailyLimit }}</b>（剩余 {{ quota.remaining }}）
        </el-tag>
        <el-tag size="default" type="success" effect="plain" class="model-badge">
          当前生效引擎: <b>{{ activeModelName }}</b>
        </el-tag>
        <el-button
          v-if="userStore.isAdmin || userStore.hasPermission('/ai-config')"
          type="primary"
          :icon="Setting"
          plain
          @click="router.push('/ai-config')"
        >
          AI 模型配置与连通测试
        </el-button>
      </div>
    </div>

    <el-row :gutter="16">
      <el-col :xs="24" :sm="24" :md="12" class="col-item">
        <el-card shadow="hover" class="box-card">
          <template #header>
            <div class="card-header">
              <span>输入区 (SQL 语句 / EXPLAIN 执行计划)</span>
            </div>
          </template>
          <div class="card-body-content">
            <!-- F9: 关联目标库表结构上下文，仅加载用户有权限的表 -->
            <div style="display: flex; gap: 8px; margin-bottom: 10px; flex-wrap: wrap;">
              <el-select v-model="selectedInstanceId" placeholder="可选：关联实例表结构" clearable size="small" style="width: 210px;" @change="loadDatabases">
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
              <el-select v-model="selectedDbName" placeholder="选择数据库（自动感知表结构）" clearable filterable size="small" style="width: 200px;" :disabled="!selectedInstanceId">
                <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
              </el-select>
              <el-button size="small" type="success" plain :loading="loading" @click="handleText2Sql">
                自然语言生成 SQL (Text2SQL)
              </el-button>
            </div>
            <el-input
              v-model="inputContent"
              type="textarea"
              :rows="11"
              placeholder="请在此粘贴您的 SQL 语句 / 执行计划，或直接输入中文自然语言需求后点击「自然语言生成 SQL」..."
            ></el-input>
            <div class="action-buttons">
              <el-button type="primary" :loading="loading" @click="handleAction('explain')">SQL 解释</el-button>
              <el-button :loading="loading" @click="handleAction('optimize')">SQL 优化</el-button>
              <el-button :loading="loading" @click="handleAction('rewrite')">SQL 重写</el-button>
              <el-button :loading="loading" @click="handleAction('risk')">风险分析</el-button>
              <el-button :loading="loading" @click="handleAction('explain-plan')">解析执行计划</el-button>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="24" :md="12" class="col-item">
        <el-card shadow="hover" class="box-card">
          <template #header>
            <div class="card-header">
              <span>AI 智能诊断结果</span>
            </div>
          </template>
          <div class="result-area" v-loading="loading">
             <div v-if="aiResult" class="markdown-body">
               <div v-if="isUnconfiguredHint" class="unconfigured-banner">
                 <div class="banner-title">尚未配置真实的 AI API Key</div>
                 <div class="banner-desc">{{ aiResult }}</div>
                 <el-button
                   v-if="userStore.isAdmin || userStore.hasPermission('/ai-config')"
                   type="primary"
                   size="small"
                   style="margin-top: 10px;"
                   @click="router.push('/ai-config')"
                 >
                   立即前往【AI 模型配置】页面配置 API Key
                 </el-button>
               </div>
               <div v-else>{{ aiResult }}</div>
             </div>
             <el-empty v-else description="暂无分析结果，请在左侧输入 SQL 后点击上方诊断按钮" />
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '../store/user'
import { Setting } from '@element-plus/icons-vue'
import request from '../utils/request'
import { ElMessage } from 'element-plus'

const router = useRouter()
const userStore = useUserStore()
const inputContent = ref('')
const aiResult = ref('')
const loading = ref(false)
const activeModelName = ref('DeepSeek (deepseek-chat)')
const quota = ref({ usedToday: 0, dailyLimit: 50, remaining: 50 })
const instances = ref<any[]>([])
const databases = ref<string[]>([])
const selectedInstanceId = ref<number | undefined>(undefined)
const selectedDbName = ref('')

const fetchQuota = async () => {
  try {
    const res: any = await request.get('/v1/ai/quota', { silentError: true } as any)
    if (res.data) quota.value = res.data
  } catch {}
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list', { silentError: true } as any)
    instances.value = Array.isArray(res.data) ? res.data : []
  } catch {}
}

const loadDatabases = async (instId?: number) => {
  databases.value = []
  selectedDbName.value = ''
  if (!instId) return
  try {
    const res: any = await request.get(`/v1/instance/${instId}/databases`, { silentError: true } as any)
    databases.value = Array.isArray(res.data) ? res.data : []
  } catch {}
}

const handleText2Sql = async () => {
  if (!inputContent.value.trim()) {
    ElMessage.warning('请先输入自然语言查询需求')
    return
  }
  loading.value = true
  aiResult.value = ''
  try {
    const inst = instances.value.find(i => i.id === selectedInstanceId.value)
    const res: any = await request.post('/v1/ai/text2sql', {
      prompt: inputContent.value,
      dbType: inst?.dbType || 'mysql',
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined
    })
    const sql = res.data?.sql || ''
    const explanation = res.data?.explanation || ''
    aiResult.value = (sql ? `生成的 SQL：\n${sql}\n\n` : '') + (explanation ? `说明：\n${explanation}` : JSON.stringify(res.data, null, 2))
    fetchQuota()
  } catch (err: any) {
    if (!err?.__toastShown) ElMessage.error(err?.response?.data?.message || 'AI 生成失败')
  } finally {
    loading.value = false
  }
}

const isUnconfiguredHint = computed(() => {
  return aiResult.value && (aiResult.value.includes('Mock LLM Response') || aiResult.value.includes('未配置真实 API Key') || aiResult.value.includes('(AI 提示)'))
})

const fetchActiveModel = async () => {
  try {
    const res: any = await request.get('/v1/ai/config')
    if (res.data) {
      const activeId = res.data.activeProvider || 'deepseek'
      const detail = res.data.providers?.[activeId]
      if (detail) {
        activeModelName.value = `${detail.providerName} (${detail.model})`
      }
    }
  } catch (err) {
    // ignore
  }
}

const handleAction = async (action: string) => {
  if (!inputContent.value.trim()) {
    ElMessage.warning('请输入需要分析的内容')
    return
  }

  loading.value = true
  aiResult.value = ''

  try {
    const res: any = await request.post(`/v1/ai/${action}`, {
      sql: inputContent.value,
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined
    })
    aiResult.value = res.data
    fetchQuota()
  } catch (error: any) {
    if (!error?.__toastShown) {
      ElMessage.error(error?.response?.data?.message || 'AI 服务请求失败，请检查配置')
    }
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  fetchActiveModel()
  fetchQuota()
  loadInstances()
})
</script>

<style scoped>
.ai-sql-review-container {
  width: 100%;
  box-sizing: border-box;
}

.page-header-flex {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 16px;
  flex-wrap: wrap;
  gap: 12px;
}

.page-title {
  font-size: 20px;
  font-weight: 600;
  color: var(--c-text);
  margin: 0 0 4px 0;
}

.page-subtitle {
  font-size: 13px;
  color: var(--c-text-3);
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}

.model-badge {
  font-size: 13px;
}

.col-item {
  margin-bottom: 16px;
}

.box-card {
  min-height: 480px;
  height: calc(100vh - 180px);
  display: flex;
  flex-direction: column;
}

:deep(.el-card__body) {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  padding: 16px;
}

.card-body-content {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

:deep(.card-body-content .el-textarea) {
  flex: 1;
  display: flex;
}

:deep(.card-body-content .el-textarea__inner) {
  height: 100% !important;
  font-family: 'Consolas', 'Courier New', monospace;
  font-size: 13px;
  resize: none;
}

.action-buttons {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.result-area {
  flex: 1;
  overflow-y: auto;
  padding: 8px;
  background-color: var(--c-muted-bg);
  border-radius: 4px;
}

.markdown-body {
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  color: var(--c-text);
}

.unconfigured-banner {
  background-color: var(--c-warning-soft);
  border: 1px solid var(--c-warning-border);
  padding: 16px;
  border-radius: 6px;
}

.banner-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--c-warning);
  margin-bottom: 8px;
}

.banner-desc {
  font-size: 13px;
  color: var(--c-text-2);
  line-height: 1.5;
}
</style>
