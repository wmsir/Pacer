<template>
  <div class="web-query-power-drawers">
    <!-- ==================== 1. 跨实例异构联邦 SQL 查询抽屉 ==================== -->
    <el-drawer
      :model-value="activeDrawer === 'federated'"
      title="跨实例异构联邦 SQL 查询台"
      size="740px"
      append-to-body
      @update:model-value="handleDrawerToggle('federated', $event)"
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px;"
        title="配置 2~8 个跨实例数据源别名，服务端自动校验各源权限与动态脱敏后在内存中执行只读联邦 JOIN 与聚合分析。"
      />

      <div class="drawer-section-head">
        <strong>联邦数据源别名配置 ({{ federatedSources.length }} 个源)</strong>
        <el-button size="small" type="primary" plain @click="addFederatedSource" :disabled="federatedSources.length >= 8">
          + 添加数据源
        </el-button>
      </div>

      <div class="fed-source-list">
        <div v-for="(src, idx) in federatedSources" :key="idx" class="fed-source-card">
          <div class="fed-source-row">
            <el-input v-model="src.alias" placeholder="别名 (如 src_a)" style="width: 110px;" size="small" />
            <el-select v-model="src.instanceId" placeholder="选择实例" filterable size="small" style="width: 210px;">
              <el-option
                v-for="inst in instances"
                :key="inst.id"
                :label="`${inst.name} (${inst.dbType || 'mysql'})`"
                :value="inst.id"
              />
            </el-select>
            <el-input v-model="src.dbName" placeholder="数据库名" size="small" style="width: 135px;" />
            <el-input-number v-model="src.limit" :min="10" :max="3000" :step="100" size="small" style="width: 115px;" />
            <el-button
              size="small"
              link
              type="danger"
              :disabled="federatedSources.length <= 1"
              @click="removeFederatedSource(idx)"
            >
              移除
            </el-button>
          </div>
          <el-input
            v-model="src.tableOrSql"
            size="small"
            placeholder="源表名或只读 SELECT 语句（例如：orders 或 SELECT id, user_id, amount FROM orders LIMIT 500）"
            style="margin-top: 6px;"
          />
        </div>
      </div>

      <div class="drawer-section-head" style="margin-top: 14px;">
        <strong>联邦查询 SQL（仅支持单条只读 SELECT）</strong>
        <el-button size="small" plain @click="fillSampleFederatedSql">填充示例 JOIN</el-button>
      </div>
      <el-input
        v-model="federatedSql"
        type="textarea"
        :rows="5"
        placeholder="SELECT a.id, a.amount, b.username FROM src_a a LEFT JOIN src_b b ON a.user_id = b.id ORDER BY a.amount DESC LIMIT 100"
      />

      <div class="drawer-actions-row">
        <el-button type="primary" :loading="federatedLoading" @click="executeFederatedQuery">
          执行跨库联邦查询
        </el-button>
      </div>

      <div v-if="federatedResult" class="fed-result-wrap">
        <div class="drawer-section-head">
          <span>
            返回 <b>{{ federatedRows.length }}</b> 行 · 耗时 <b>{{ federatedResult.durationMs ?? 0 }}ms</b>
          </span>
          <el-button size="small" plain @click="copyFederatedJson">复制结果 JSON</el-button>
        </div>
        <el-table :data="federatedRows" size="small" border stripe max-height="290">
          <el-table-column
            v-for="col in federatedColumns"
            :key="col"
            :prop="col"
            :label="col"
            min-width="120"
            show-overflow-tooltip
          />
        </el-table>
      </div>
    </el-drawer>

    <!-- ==================== 2. 团队参数化共享查询库与短链抽屉 ==================== -->
    <el-drawer
      :model-value="activeDrawer === 'team-queries'"
      title="团队参数化共享查询库与排障短链"
      size="660px"
      append-to-body
      @update:model-value="handleDrawerToggle('team-queries', $event)"
    >
      <div class="drawer-section-head">
        <el-input
          v-model="teamKeyword"
          size="small"
          clearable
          placeholder="搜索共享模板标题、标签或 SQL..."
          style="width: 260px;"
        />
        <div style="display: flex; gap: 8px;">
          <el-button size="small" :loading="teamLoading" @click="loadTeamQueries">刷新</el-button>
          <el-button size="small" type="primary" @click="openSaveTeamForm">
            + 将当前 SQL 存为团队模板
          </el-button>
        </div>
      </div>

      <!-- 新建共享查询模板表单 -->
      <el-card v-if="showSaveTeamCard" shadow="never" style="margin-bottom: 12px;">
        <el-form label-width="88px" size="small">
          <el-form-item label="模板名称" required>
            <el-input v-model="saveTeamForm.title" placeholder="例如：按订单号排障查流水" />
          </el-form-item>
          <el-form-item label="模板说明">
            <el-input v-model="saveTeamForm.description" placeholder="适用排障场景与注意事项" />
          </el-form-item>
          <el-form-item label="标签">
            <el-input v-model="saveTeamForm.tags" placeholder="逗号分隔，如 订单,排障" />
          </el-form-item>
          <el-form-item label="参数化 SQL" required>
            <el-input
              v-model="saveTeamForm.sqlTemplate"
              type="textarea"
              :rows="4"
              placeholder="使用 :param 占位符，例如 SELECT * FROM orders WHERE order_no = :order_no AND status = :status LIMIT 50;"
            />
          </el-form-item>
          <el-form-item v-if="saveTeamDetectedParams.length > 0" label="识别参数">
            <div style="display: flex; gap: 6px; flex-wrap: wrap;">
              <el-tag v-for="p in saveTeamDetectedParams" :key="p.name" size="small" type="primary" effect="plain">
                :{{ p.name }} ({{ p.type }})
              </el-tag>
            </div>
          </el-form-item>
          <el-form-item>
            <el-button @click="showSaveTeamCard = false">取消</el-button>
            <el-button type="primary" :loading="savingTeam" @click="submitSaveTeamQuery">保存至团队共享库</el-button>
          </el-form-item>
        </el-form>
      </el-card>

      <!-- 当前选中的参数化执行表单（也用于 ?permalink= 自动载入） -->
      <el-card v-if="activeTeamQuery" shadow="never" class="active-team-card">
        <template #header>
          <div class="drawer-section-head" style="margin-bottom: 0;">
            <div>
              <strong>{{ activeTeamQuery.title }}</strong>
              <el-tag v-if="loadedViaPermalink" size="small" type="success" style="margin-left: 8px;">短链直达</el-tag>
            </div>
            <div style="display: flex; gap: 6px;">
              <el-button size="small" plain :loading="generatingPermalink" @click="createPermalink(activeTeamQuery)">
                生成排障短链
              </el-button>
              <el-button size="small" link @click="clearActiveTeamQuery">收起</el-button>
            </div>
          </div>
        </template>

        <p v-if="activeTeamQuery.description" class="panel-sub" style="margin-bottom: 8px;">
          {{ activeTeamQuery.description }}
        </p>

        <div v-if="activeTeamParams.length > 0" class="param-form-box">
          <div class="param-form-title">可视化参数表单（自动识别 {{ activeTeamParams.length }} 个参数）</div>
          <el-form label-width="115px" size="small">
            <el-form-item v-for="p in activeTeamParams" :key="p.name" :label="`:${p.name}`">
              <el-input
                v-model="teamParamValues[p.name]"
                :placeholder="`输入 ${p.label} (${p.type})`"
                clearable
              />
            </el-form-item>
          </el-form>
        </div>

        <pre class="mini-sql-box">{{ renderedTeamSqlPreview }}</pre>

        <div v-if="generatedPermalinkUrl" class="permalink-banner">
          <span>内网排障短链：</span>
          <code class="mono-inline">{{ generatedPermalinkUrl }}</code>
          <el-button size="small" link type="primary" @click="copyPermalinkUrl">复制链接</el-button>
        </div>

        <div class="drawer-actions-row">
          <el-button type="primary" size="small" :loading="executingTeamQuery" @click="executeActiveTeamQuery">
            带参数安全执行
          </el-button>
          <el-button size="small" plain @click="applyTeamSqlToEditor">载入主编辑器</el-button>
        </div>
      </el-card>

      <!-- 团队模板列表 -->
      <div v-loading="teamLoading" class="team-list-wrap">
        <el-empty v-if="!teamLoading && filteredTeamQueries.length === 0" description="暂无团队共享查询模板" :image-size="60" />
        <div v-for="q in filteredTeamQueries" :key="q.id" class="team-query-item">
          <div class="team-query-head">
            <strong>{{ q.title }}</strong>
            <div style="display: flex; gap: 6px; align-items: center;">
              <el-tag size="small" type="info" effect="plain">执行 {{ q.runCount ?? 0 }} 次</el-tag>
              <el-button size="small" link type="primary" @click="selectTeamQuery(q)">填参执行</el-button>
              <el-button size="small" link type="success" @click="createPermalink(q)">短链</el-button>
              <el-button size="small" link type="danger" @click="deleteTeamQuery(q)">删除</el-button>
            </div>
          </div>
          <div class="team-query-meta">
            <span>{{ q.dbName || '-' }} · 创建人 {{ q.createdByName || '-' }}</span>
            <span v-if="q.tags"> · {{ q.tags }}</span>
          </div>
          <pre class="mini-sql-box">{{ q.sqlTemplate }}</pre>
        </div>
      </div>
    </el-drawer>

    <!-- ==================== 3. 一键数据质量剖析直方图抽屉 ==================== -->
    <el-drawer
      :model-value="activeDrawer === 'data-profile'"
      title="一键数据质量剖析与分布直方图"
      size="720px"
      append-to-body
      @update:model-value="handleDrawerToggle('data-profile', $event)"
    >
      <div class="drawer-section-head">
        <el-radio-group v-model="profileMode" size="small">
          <el-radio-button value="local">当前结果集即时剖析 (零延迟)</el-radio-button>
          <el-radio-button value="server">服务端在线采样剖析</el-radio-button>
        </el-radio-group>
        <div style="display: flex; gap: 8px; align-items: center;">
          <el-input-number
            v-if="profileMode === 'server'"
            v-model="profileSampleLimit"
            :min="50"
            :max="5000"
            :step="200"
            size="small"
            style="width: 120px;"
          />
          <el-button
            v-if="profileMode === 'server'"
            size="small"
            type="primary"
            :loading="serverProfileLoading"
            @click="runServerDataProfile"
          >
            开始在线采样剖析
          </el-button>
        </div>
      </div>

      <div v-if="activeProfileReport" class="profile-body">
        <div class="profile-kpi-row">
          <el-tag type="primary" effect="plain">来源：{{ activeProfileReport.sourceLabel }}</el-tag>
          <el-tag type="success" effect="plain">采样行数：{{ activeProfileReport.sampledRows }}</el-tag>
          <el-tag type="info" effect="plain">字段列数：{{ activeProfileReport.columnCount }}</el-tag>
        </div>

        <el-table
          :data="activeProfileReport.columns"
          size="small"
          border
          stripe
          max-height="250"
          highlight-current-row
          @row-click="handleSelectProfileColumn"
          style="margin-bottom: 14px;"
        >
          <el-table-column prop="columnName" label="列名" min-width="130">
            <template #default="{ row }">
              <code class="mono-inline">{{ row.columnName }}</code>
            </template>
          </el-table-column>
          <el-table-column prop="inferredType" label="推断类型" width="88" align="center" />
          <el-table-column label="空值率" width="110">
            <template #default="{ row }">
              <span :class="row.nullPct >= 30 ? 'text-danger' : ''">{{ row.nullPct }}% ({{ row.nullCount }})</span>
            </template>
          </el-table-column>
          <el-table-column label="唯一率" width="110">
            <template #default="{ row }">{{ row.distinctPct }}% ({{ row.distinctCount }})</template>
          </el-table-column>
          <el-table-column label="范围 / 均值" min-width="170" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.avgValue !== null">
                {{ row.minValue }} ~ {{ row.maxValue }} (avg {{ row.avgValue }})
              </span>
              <span v-else>{{ row.minValue ?? '-' }} ~ {{ row.maxValue ?? '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="质量标签" min-width="120">
            <template #default="{ row }">
              <el-tag
                v-for="flag in row.qualityFlags || []"
                :key="flag"
                size="small"
                :type="flag.includes('空值') ? 'danger' : 'warning'"
                effect="plain"
                style="margin-right: 4px;"
              >
                {{ flag }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>

        <!-- Top-10 值频次分布直方图 -->
        <div v-if="selectedProfileCol" class="hist-card">
          <div class="drawer-section-head">
            <strong>字段【{{ selectedProfileCol.columnName }}】Top-10 值分布直方图</strong>
            <span class="panel-sub" style="margin: 0;">
              <template v-if="selectedProfileCol.p50Value !== null">
                P50: {{ selectedProfileCol.p50Value }} · P95: {{ selectedProfileCol.p95Value }}
              </template>
              <template v-else-if="selectedProfileCol.maxLength !== null">
                长度区间: {{ selectedProfileCol.minLength }} ~ {{ selectedProfileCol.maxLength }} 字符
              </template>
            </span>
          </div>
          <div v-if="selectedProfileCol.topValues.length === 0" class="panel-sub">该列无非空值样本</div>
          <div v-for="(item, idx) in selectedProfileCol.topValues" :key="idx" class="hist-row">
            <span class="hist-val" :title="item.value">{{ item.value }}</span>
            <div class="hist-track">
              <div class="hist-bar" :style="{ width: `${Math.max(4, Math.min(100, item.pct))}%` }" />
            </div>
            <span class="hist-stat">{{ item.count }} ({{ item.pct }}%)</span>
          </div>
        </div>
      </div>
      <el-empty v-else description="请先执行一次查询或切换到「服务端在线采样剖析」" :image-size="64" />
    </el-drawer>

    <!-- ==================== 4. MyBatis / Hibernate ORM 日志一键还原弹窗 ==================== -->
    <el-dialog
      :model-value="activeDrawer === 'orm-log'"
      title="MyBatis / Hibernate 日志一键合并还原为可执行 SQL"
      width="720px"
      append-to-body
      @update:model-value="handleDrawerToggle('orm-log', $event)"
    >
      <div class="drawer-section-head">
        <span class="panel-sub" style="margin: 0;">粘贴包含 Preparing/Parameters 或 Hibernate binding parameter 的应用日志</span>
        <el-button size="small" plain @click="fillSampleOrmLog">载入示例日志</el-button>
      </div>
      <el-input
        v-model="ormLogInput"
        type="textarea"
        :rows="6"
        placeholder="==>  Preparing: SELECT id, order_no, amount FROM orders WHERE user_id = ? AND status = ?\n==> Parameters: 10086(Long), PAID(String)"
      />
      <div class="drawer-actions-row">
        <el-button type="primary" @click="runOrmLogMerge">立即合并还原</el-button>
      </div>
      <div v-if="ormMergeResult" style="margin-top: 12px;">
        <el-alert
          :type="ormMergeResult.success ? 'success' : 'warning'"
          :title="ormMergeResult.message"
          :closable="false"
          show-icon
          style="margin-bottom: 10px;"
        />
        <pre v-if="ormMergeResult.mergedSql" class="mini-sql-box" style="max-height: 220px;">{{ ormMergeResult.mergedSql }}</pre>
      </div>
      <template #footer>
        <el-button @click="emit('close')">关闭</el-button>
        <el-button
          v-if="ormMergeResult?.mergedSql"
          type="primary"
          @click="applyMergedOrmSql"
        >
          填入主查询编辑器
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '../../utils/request'
import {
  computeWebDataProfile,
  extractSqlNamedParams,
  mergeOrmLogToSql,
  renderParameterizedSqlPreview,
  type DataProfileColumnSummary,
  type OrmLogMergeResult,
  type TeamQueryParamDef,
  type WebDataProfileReport
} from '../../utils/webSqlIntel'

export type PowerDrawerKind = 'none' | 'federated' | 'team-queries' | 'data-profile' | 'orm-log'

const props = withDefaults(
  defineProps<{
    activeDrawer: PowerDrawerKind
    instances: any[]
    selectedInstanceId: number | string
    selectedDbName: string
    activeTableName: string
    currentSql: string
    localColumns: string[]
    localRows: Array<Record<string, unknown>>
    permalinkCode?: string
  }>(),
  {
    permalinkCode: ''
  }
)

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'apply-sql', sql: string): void
  (e: 'apply-result', payload: { sql: string; result: any; label?: string }): void
}>()

const handleDrawerToggle = (kind: PowerDrawerKind, visible: boolean) => {
  if (!visible && props.activeDrawer === kind) {
    emit('close')
  }
}

// ==================== 1. 跨实例异构联邦 SQL 查询 ====================
interface FedSourceItem {
  alias: string
  instanceId: number | string | ''
  dbName: string
  tableOrSql: string
  limit: number
}

const federatedSources = ref<FedSourceItem[]>([
  { alias: 'src_a', instanceId: '', dbName: '', tableOrSql: '', limit: 500 },
  { alias: 'src_b', instanceId: '', dbName: '', tableOrSql: '', limit: 500 }
])
const federatedSql = ref('')
const federatedLoading = ref(false)
const federatedResult = ref<any>(null)

const syncDefaultFederatedSource = () => {
  if (federatedSources.value.length > 0 && !federatedSources.value[0].instanceId && props.selectedInstanceId) {
    federatedSources.value[0].instanceId = props.selectedInstanceId
    federatedSources.value[0].dbName = props.selectedDbName
    if (props.activeTableName) federatedSources.value[0].tableOrSql = props.activeTableName
  }
}

const addFederatedSource = () => {
  const letter = String.fromCharCode(97 + federatedSources.value.length)
  federatedSources.value.push({
    alias: `src_${letter}`,
    instanceId: props.selectedInstanceId || '',
    dbName: props.selectedDbName || '',
    tableOrSql: '',
    limit: 500
  })
}

const removeFederatedSource = (idx: number) => {
  if (federatedSources.value.length > 1) {
    federatedSources.value.splice(idx, 1)
  }
}

const fillSampleFederatedSql = () => {
  const a = federatedSources.value[0]?.alias || 'src_a'
  const b = federatedSources.value[1]?.alias || 'src_b'
  federatedSql.value = `SELECT a.*, b.id AS ref_id\nFROM ${a} a\nLEFT JOIN ${b} b ON a.id = b.id\nLIMIT 100`
}

const federatedColumns = computed<string[]>(() => {
  const r = federatedResult.value
  if (!r) return []
  if (Array.isArray(r.columns)) return r.columns
  if (Array.isArray(r.rows) && r.rows.length > 0) return Object.keys(r.rows[0])
  return []
})

const federatedRows = computed<any[]>(() => {
  const r = federatedResult.value
  return Array.isArray(r?.rows) ? r.rows : []
})

const executeFederatedQuery = async () => {
  const validSources = federatedSources.value.filter(
    (s) => s.alias.trim() && s.instanceId && s.dbName.trim() && s.tableOrSql.trim()
  )
  if (validSources.length === 0) {
    ElMessage.warning('请至少配置一个完整的联邦数据源（别名、实例、库名与表名/SQL）')
    return
  }
  if (!federatedSql.value.trim()) {
    ElMessage.warning('请输入联邦查询 SQL')
    return
  }
  federatedLoading.value = true
  try {
    const res: any = await request.post('/v1/power-ops/federated-query/execute', {
      sources: validSources,
      federatedSql: federatedSql.value.trim()
    })
    federatedResult.value = res?.data || null
    ElMessage.success(`跨库联邦查询完成，返回 ${federatedRows.value.length} 行`)
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '跨库联邦查询失败')
  } finally {
    federatedLoading.value = false
  }
}

const copyFederatedJson = async () => {
  try {
    await navigator.clipboard.writeText(JSON.stringify(federatedRows.value, null, 2))
    ElMessage.success('已复制联邦查询结果 JSON')
  } catch {
    ElMessage.warning('复制失败')
  }
}

// ==================== 2. 团队参数化共享查询库与短链 ====================
const teamLoading = ref(false)
const savingTeam = ref(false)
const executingTeamQuery = ref(false)
const generatingPermalink = ref(false)
const teamQueries = ref<any[]>([])
const teamKeyword = ref('')
const showSaveTeamCard = ref(false)
const activeTeamQuery = ref<any>(null)
const loadedViaPermalink = ref(false)
const teamParamValues = reactive<Record<string, string>>({})
const generatedPermalinkUrl = ref('')

const saveTeamForm = reactive({
  title: '',
  description: '',
  tags: '',
  sqlTemplate: ''
})

const saveTeamDetectedParams = computed(() => extractSqlNamedParams(saveTeamForm.sqlTemplate))

const filteredTeamQueries = computed(() => {
  const kw = teamKeyword.value.trim().toLowerCase()
  if (!kw) return teamQueries.value
  return teamQueries.value.filter(
    (q) =>
      String(q.title || '').toLowerCase().includes(kw) ||
      String(q.tags || '').toLowerCase().includes(kw) ||
      String(q.sqlTemplate || '').toLowerCase().includes(kw)
  )
})

const activeTeamParams = computed<TeamQueryParamDef[]>(() => {
  const q = activeTeamQuery.value
  if (!q) return []
  if (q.paramsSchemaJson) {
    try {
      const parsed = JSON.parse(String(q.paramsSchemaJson))
      if (Array.isArray(parsed) && parsed.length > 0) {
        return parsed.map((p: any) => ({
          name: String(p.name || p),
          label: String(p.label || p.name || p),
          type: (p.type === 'number' || p.type === 'date' ? p.type : 'string') as TeamQueryParamDef['type'],
          defaultValue: String(p.defaultValue || '')
        }))
      }
    } catch {
      // fall back to static extraction
    }
  }
  return extractSqlNamedParams(String(q.sqlTemplate || ''))
})

const renderedTeamSqlPreview = computed(() =>
  renderParameterizedSqlPreview(
    String(activeTeamQuery.value?.sqlTemplate || ''),
    teamParamValues,
    activeTeamParams.value
  )
)

const loadTeamQueries = async () => {
  teamLoading.value = true
  try {
    const res: any = await request.get('/v1/team-queries/list')
    teamQueries.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    teamQueries.value = []
  } finally {
    teamLoading.value = false
  }
}

const openSaveTeamForm = () => {
  saveTeamForm.title = ''
  saveTeamForm.description = ''
  saveTeamForm.tags = ''
  saveTeamForm.sqlTemplate = props.currentSql || ''
  showSaveTeamCard.value = true
}

const submitSaveTeamQuery = async () => {
  if (!saveTeamForm.title.trim() || !saveTeamForm.sqlTemplate.trim()) {
    ElMessage.warning('请填写模板名称与参数化 SQL')
    return
  }
  if (!props.selectedInstanceId || !props.selectedDbName) {
    ElMessage.warning('请先在主控制台选择目标实例与数据库')
    return
  }
  savingTeam.value = true
  try {
    await request.post('/v1/team-queries/save', {
      title: saveTeamForm.title.trim(),
      description: saveTeamForm.description.trim(),
      tags: saveTeamForm.tags.trim(),
      instanceId: props.selectedInstanceId,
      dbName: props.selectedDbName,
      sqlTemplate: saveTeamForm.sqlTemplate
    })
    ElMessage.success('已保存到团队参数化共享查询库')
    showSaveTeamCard.value = false
    await loadTeamQueries()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存模板失败')
  } finally {
    savingTeam.value = false
  }
}

const selectTeamQuery = (q: any, viaPermalink = false) => {
  activeTeamQuery.value = q
  loadedViaPermalink.value = viaPermalink
  generatedPermalinkUrl.value = ''
  for (const k of Object.keys(teamParamValues)) delete teamParamValues[k]
  for (const p of activeTeamParams.value) {
    teamParamValues[p.name] = p.defaultValue || ''
  }
}

const clearActiveTeamQuery = () => {
  activeTeamQuery.value = null
  loadedViaPermalink.value = false
  generatedPermalinkUrl.value = ''
}

const executeActiveTeamQuery = async () => {
  const q = activeTeamQuery.value
  if (!q?.id) return
  executingTeamQuery.value = true
  try {
    const res: any = await request.post(`/v1/team-queries/${encodeURIComponent(String(q.id))}/execute`, {
      params: { ...teamParamValues }
    })
    const data = res?.data
    emit('apply-result', {
      sql: renderedTeamSqlPreview.value || q.sqlTemplate,
      result: data,
      label: q.title
    })
    ElMessage.success(`共享查询【${q.title}】执行完成`)
    emit('close')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '执行共享查询失败')
  } finally {
    executingTeamQuery.value = false
  }
}

const applyTeamSqlToEditor = () => {
  if (!renderedTeamSqlPreview.value) return
  emit('apply-sql', renderedTeamSqlPreview.value)
  emit('close')
}

const createPermalink = async (q: any) => {
  if (!q?.id) return
  generatingPermalink.value = true
  try {
    const res: any = await request.post(`/v1/team-queries/${encodeURIComponent(String(q.id))}/permalink`, {})
    const code = res?.data?.permalinkCode || res?.data?.code || ''
    if (code) {
      const base = `${window.location.origin}${window.location.pathname}`
      generatedPermalinkUrl.value = `${base}?permalink=${encodeURIComponent(String(code))}`
      selectTeamQuery(q, false)
      generatedPermalinkUrl.value = `${base}?permalink=${encodeURIComponent(String(code))}`
      await copyPermalinkUrl()
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '生成排障短链失败')
  } finally {
    generatingPermalink.value = false
  }
}

const copyPermalinkUrl = async () => {
  if (!generatedPermalinkUrl.value) return
  try {
    await navigator.clipboard.writeText(generatedPermalinkUrl.value)
    ElMessage.success('已复制内网排障短链')
  } catch {
    ElMessage.warning('剪贴板受限，请手动复制上方短链')
  }
}

const deleteTeamQuery = async (q: any) => {
  try {
    await ElMessageBox.confirm(`确定删除团队共享模板「${q.title}」吗？`, '删除确认', { type: 'warning' })
    await request.delete(`/v1/team-queries/${encodeURIComponent(String(q.id))}`)
    if (activeTeamQuery.value?.id === q.id) clearActiveTeamQuery()
    ElMessage.success('已删除共享模板')
    await loadTeamQueries()
  } catch {
    // cancelled
  }
}

const loadPermalinkByCode = async (code: string) => {
  if (!code) return
  teamLoading.value = true
  try {
    const res: any = await request.get(`/v1/team-queries/permalink/${encodeURIComponent(code)}`)
    if (res?.data) {
      selectTeamQuery(res.data, true)
      ElMessage.success(`已通过排障短链载入团队模板【${res.data.title || code}】`)
    }
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '排障短链无效或已过期')
  } finally {
    teamLoading.value = false
  }
}

// ==================== 3. 一键数据质量剖析直方图 ====================
const profileMode = ref<'local' | 'server'>('local')
const profileSampleLimit = ref(1000)
const serverProfileLoading = ref(false)
const serverProfileReport = ref<WebDataProfileReport | null>(null)
const selectedProfileColName = ref('')

const localProfileReport = computed<WebDataProfileReport | null>(() => {
  if (!props.localColumns.length || !props.localRows.length) return null
  return computeWebDataProfile(
    props.localColumns,
    props.localRows,
    props.activeTableName ? `当前结果集 (${props.activeTableName})` : '当前查询结果集'
  )
})

const activeProfileReport = computed<WebDataProfileReport | null>(() =>
  profileMode.value === 'server' ? serverProfileReport.value : localProfileReport.value
)

const selectedProfileCol = computed<DataProfileColumnSummary | null>(() => {
  const cols = activeProfileReport.value?.columns || []
  if (cols.length === 0) return null
  if (selectedProfileColName.value) {
    const hit = cols.find((c) => c.columnName === selectedProfileColName.value)
    if (hit) return hit
  }
  return cols[0]
})

const handleSelectProfileColumn = (row: DataProfileColumnSummary) => {
  selectedProfileColName.value = row.columnName
}

const runServerDataProfile = async () => {
  if (!props.selectedInstanceId || !props.selectedDbName) {
    ElMessage.warning('请先选择目标实例与数据库')
    return
  }
  const target = props.activeTableName || props.currentSql.trim()
  if (!target) {
    ElMessage.warning('请先选择数据表或输入只读 SQL')
    return
  }
  serverProfileLoading.value = true
  try {
    const res: any = await request.post('/v1/power-ops/data-profile', {
      instanceId: props.selectedInstanceId,
      dbName: props.selectedDbName,
      tableName: props.activeTableName || undefined,
      sql: !props.activeTableName ? props.currentSql.trim() : undefined,
      sampleLimit: profileSampleLimit.value
    })
    const d = res?.data || {}
    const rawCols = Array.isArray(d.columns) ? d.columns : []
    serverProfileReport.value = {
      sourceLabel: d.sourceLabel || `${props.selectedDbName}.${props.activeTableName || 'SQL'} (在线采样)`,
      sampledRows: Number(d.sampledRows ?? d.rowCount ?? 0),
      columnCount: rawCols.length,
      columns: rawCols.map((c: any) => ({
        columnName: String(c.columnName || c.name || ''),
        inferredType: c.inferredType || 'string',
        totalRows: Number(c.totalRows ?? d.sampledRows ?? 0),
        nullCount: Number(c.nullCount ?? 0),
        nullPct: Number(c.nullPct ?? 0),
        distinctCount: Number(c.distinctCount ?? 0),
        distinctPct: Number(c.distinctPct ?? 0),
        minValue: c.minValue != null ? String(c.minValue) : c.min != null ? String(c.min) : null,
        maxValue: c.maxValue != null ? String(c.maxValue) : c.max != null ? String(c.max) : null,
        avgValue: c.avgValue != null ? Number(c.avgValue) : c.avg != null ? Number(c.avg) : null,
        p50Value: c.p50Value != null ? Number(c.p50Value) : null,
        p95Value: c.p95Value != null ? Number(c.p95Value) : null,
        minLength: c.minLength ?? null,
        maxLength: c.maxLength ?? null,
        topValues: Array.isArray(c.topValues)
          ? c.topValues.map((tv: any) => ({
              value: String(tv.value ?? tv.label ?? ''),
              count: Number(tv.count ?? 0),
              pct: Number(tv.pct ?? tv.ratio ?? 0)
            }))
          : [],
        qualityFlags: Array.isArray(c.qualityFlags) ? c.qualityFlags : []
      }))
    }
    ElMessage.success('服务端在线数据质量剖析完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '在线数据质量剖析失败')
  } finally {
    serverProfileLoading.value = false
  }
}

// ==================== 4. MyBatis / Hibernate ORM 日志还原 ====================
const ormLogInput = ref('')
const ormMergeResult = ref<OrmLogMergeResult | null>(null)

const fillSampleOrmLog = () => {
  ormLogInput.value = `2027-01-01 10:00:01 DEBUG c.w.mapper.OrderMapper.selectRecent - ==>  Preparing: SELECT id, order_no, amount, status FROM orders WHERE user_id = ? AND status = ? AND created_at >= ? LIMIT ?
2027-01-01 10:00:01 DEBUG c.w.mapper.OrderMapper.selectRecent - ==> Parameters: 10086(Long), PAID(String), 2027-01-01 00:00:00(Timestamp), 50(Integer)`
}

const runOrmLogMerge = () => {
  ormMergeResult.value = mergeOrmLogToSql(ormLogInput.value)
}

const applyMergedOrmSql = () => {
  if (!ormMergeResult.value?.mergedSql) return
  emit('apply-sql', ormMergeResult.value.mergedSql)
  emit('close')
}

watch(
  () => props.activeDrawer,
  (next) => {
    if (next === 'federated') {
      syncDefaultFederatedSource()
    } else if (next === 'team-queries') {
      void loadTeamQueries()
    }
  }
)

watch(
  () => props.permalinkCode,
  (code) => {
    if (code) {
      void loadPermalinkByCode(code)
    }
  },
  { immediate: true }
)

defineExpose({ loadPermalinkByCode })
</script>

<style scoped>
.drawer-section-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.panel-sub {
  font-size: 12.5px;
  color: var(--c-text-3);
  margin: 4px 0;
}

.fed-source-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.fed-source-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--c-muted-bg);
}

.fed-source-row {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.drawer-actions-row {
  margin-top: 10px;
  display: flex;
  gap: 8px;
}

.fed-result-wrap {
  margin-top: 14px;
}

.active-team-card {
  margin-bottom: 14px;
  border-color: var(--c-accent);
}

.param-form-box {
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 10px 12px 2px;
  margin-bottom: 10px;
}

.param-form-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--c-text-2);
  margin-bottom: 8px;
}

.mini-sql-box {
  margin: 0;
  padding: 8px 10px;
  border-radius: 6px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  overflow-x: auto;
  white-space: pre-wrap;
}

.permalink-banner {
  margin-top: 10px;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.team-list-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.team-query-item {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-surface);
}

.team-query-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.team-query-meta {
  font-size: 12px;
  color: var(--c-text-3);
  margin: 4px 0 6px;
}

.profile-kpi-row {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.text-danger {
  color: var(--c-danger);
  font-weight: 600;
}

.hist-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 12px;
  background: var(--c-muted-bg);
}

.hist-row {
  display: grid;
  grid-template-columns: 150px 1fr 110px;
  align-items: center;
  gap: 10px;
  margin-top: 6px;
  font-size: 12px;
}

.hist-val {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hist-track {
  height: 14px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 4px;
  overflow: hidden;
}

.hist-bar {
  height: 100%;
  background: linear-gradient(90deg, #3b82f6, #06b6d4);
  border-radius: 3px;
}

.hist-stat {
  text-align: right;
  font-family: monospace;
  color: var(--c-text-2);
}
</style>
