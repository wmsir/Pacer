<template>
  <div class="stream-section-card gov-gate-card" id="form-item-governance-gate">
    <div class="section-badge-row">
      <div class="section-badge" style="margin-bottom: 0; padding-bottom: 0; border-bottom: none;">
        <span class="badge-num">G</span>
        <span class="badge-title">提交前字段血缘爆炸半径评估 &amp; SQL 质量断言门禁</span>
        <el-tag v-if="selectedAssertionIds.length > 0" size="small" type="success" effect="light" style="margin-left: 6px;">
          已绑定 {{ selectedAssertionIds.length }} 条质量断言
        </el-tag>
      </div>
      <div class="gate-header-actions">
        <el-button
          size="small"
          type="warning"
          plain
          :loading="impactLoading"
          :disabled="!sqlText.trim()"
          @click="runBlastRadiusPreview"
        >
          评估字段血缘爆炸半径
        </el-button>
        <el-button size="small" plain :loading="assertionsLoading" @click="loadAvailableAssertions">
          刷新断言集
        </el-button>
      </div>
    </div>

    <div class="gov-gate-grid">
      <!-- 左：提交前字段变更爆炸半径预览 -->
      <div class="gov-sub-box">
        <div class="sub-box-head">
          <strong>字段级变更爆炸半径预览 (Column Blast Radius)</strong>
          <el-tag v-if="impactReport" size="small" :type="riskTagType(impactReport.riskGrade)" effect="dark">
            风险：{{ impactReport.riskGrade || 'LOW' }}
          </el-tag>
        </div>

        <div v-if="alterClauses.length > 0" class="alter-preview-chips">
          <span class="muted-sub">检测到列变更 DDL：</span>
          <el-tag
            v-for="(c, i) in alterClauses"
            :key="`ac-${i}`"
            size="small"
            :type="c.action === 'DROP_COLUMN' ? 'danger' : 'warning'"
            effect="light"
          >
            {{ c.action }} · {{ c.tableName }}.{{ c.columnName }}
          </el-tag>
        </div>
        <div v-else class="muted-sub">
          当前 SQL 未检测到 <code>ALTER TABLE DROP/MODIFY/CHANGE COLUMN</code> 语句；如涉及删改列，点击上方按钮即可评估受影响的下游视图、运营卡片与定时报表。
        </div>

        <div v-if="impactReport" class="impact-summary-wrap">
          <el-alert
            :type="impactItems.length > 0 ? 'warning' : 'success'"
            :title="impactReport.summary || (impactItems.length > 0 ? `预计波及 ${impactItems.length} 个下游对象，请审批前协同下游确认` : '未发现受影响的下游血缘对象')"
            :closable="false"
            show-icon
          />
          <div v-if="impactItems.length > 0" class="impact-mini-list">
            <div v-for="(it, idx) in impactItems.slice(0, 6)" :key="`im-${idx}`" class="impact-mini-row">
              <el-tag size="small" effect="plain">{{ it.targetType || 'VIEW' }}</el-tag>
              <b>{{ it.targetName }}</b>
              <code class="mono-inline">{{ it.sourceTable }}.{{ it.sourceColumn }} → {{ it.targetColumn }}</code>
              <el-tag v-if="it.inheritedMaskLevel && it.inheritedMaskLevel !== 'NONE'" size="small" type="danger" effect="plain">
                {{ it.inheritedMaskLevel }}
              </el-tag>
            </div>
          </div>
        </div>
      </div>

      <!-- 右：SQL 业务数据质量断言绑定选择器 -->
      <div class="gov-sub-box">
        <div class="sub-box-head">
          <strong>变更后 SQL 业务数据质量断言门禁</strong>
          <span class="muted-sub">可选绑定至本次工单执行后自动校验</span>
        </div>

        <el-select
          :model-value="selectedAssertionIds"
          multiple
          filterable
          clearable
          collapse-tags
          collapse-tags-tooltip
          size="small"
          style="width: 100%;"
          placeholder="选择要绑定的 SQL 质量断言（ZERO_ROWS / SCALAR_EQUALS / NON_NEGATIVE / ROW_COUNT_MATCH）"
          :loading="assertionsLoading"
          @update:model-value="handleSelectionChange"
        >
          <el-option
            v-for="item in availableAssertions"
            :key="item.id"
            :label="`[${item.severity || 'BLOCKER'}] ${item.suiteName} · ${item.assertionType} (${item.targetTable || item.dbName})`"
            :value="item.id"
          />
        </el-select>

        <div v-if="selectedAssertionDetails.length > 0" class="selected-assertions-list">
          <div v-for="qa in selectedAssertionDetails" :key="qa.id" class="qa-chip-row">
            <el-tag size="small" :type="qa.severity === 'BLOCKER' ? 'danger' : 'warning'" effect="dark">
              {{ qa.severity || 'BLOCKER' }}
            </el-tag>
            <el-tag size="small" type="primary" effect="plain">{{ qa.assertionType }}</el-tag>
            <span class="qa-sql-preview" :title="qa.assertionSql">{{ qa.assertionSql }}</span>
          </div>
        </div>
        <div v-else class="muted-sub" style="margin-top: 6px;">
          当前实例可用断言 {{ availableAssertions.length }} 条；绑定 <b>BLOCKER</b> 级断言可在工单执行后自动核验业务不变量。
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../utils/request'
import { parseAlterColumnImpactLocal } from '../../utils/nextGenGovernanceTools'

const props = withDefaults(
  defineProps<{
    instanceId?: string | number | ''
    dbName?: string
    sqlText?: string
    selectedAssertionIds: Array<number | string>
  }>(),
  {
    instanceId: '',
    dbName: '',
    sqlText: ''
  }
)

const emit = defineEmits<{
  (e: 'update:selectedAssertionIds', ids: Array<number | string>): void
}>()

const impactLoading = ref(false)
const impactReport = ref<any>(null)
const assertionsLoading = ref(false)
const availableAssertions = ref<any[]>([])

const alterClauses = computed(() => parseAlterColumnImpactLocal(props.sqlText || ''))

const impactItems = computed<any[]>(() => {
  const r = impactReport.value
  if (!r) return []
  if (Array.isArray(r.impactedTargets)) return r.impactedTargets
  if (Array.isArray(r.impactedObjects)) return r.impactedObjects
  if (Array.isArray(r.impactedEdges)) return r.impactedEdges
  if (Array.isArray(r.impacts)) return r.impacts
  return []
})

const selectedAssertionDetails = computed(() =>
  availableAssertions.value.filter((a) => props.selectedAssertionIds.includes(a.id))
)

const riskTagType = (grade?: string): 'danger' | 'warning' | 'success' => {
  const g = String(grade || '').toUpperCase()
  if (g === 'CRITICAL' || g === 'HIGH') return 'danger'
  if (g === 'MEDIUM' || g === 'WARN') return 'warning'
  return 'success'
}

const handleSelectionChange = (val: Array<number | string>) => {
  emit('update:selectedAssertionIds', Array.isArray(val) ? val : [])
}

const loadAvailableAssertions = async () => {
  if (!props.instanceId) {
    availableAssertions.value = []
    return
  }
  assertionsLoading.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/quality-assertions', {
      params: { instanceId: props.instanceId },
      // @ts-expect-error custom silent flag
      silentError: true
    })
    availableAssertions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    availableAssertions.value = []
  } finally {
    assertionsLoading.value = false
  }
}

const runBlastRadiusPreview = async () => {
  if (!props.sqlText || !props.sqlText.trim()) {
    ElMessage.warning('请先编写待评估的变更 SQL')
    return
  }
  impactLoading.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/lineage/impact-radius', {
      instanceId: props.instanceId || undefined,
      dbName: props.dbName || undefined,
      ddlSql: props.sqlText,
      sql: props.sqlText
    })
    impactReport.value = res?.data || { riskGrade: 'LOW', impactedObjects: [] }
    ElMessage.success('字段变更爆炸半径预评估完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '爆炸半径评估失败')
  } finally {
    impactLoading.value = false
  }
}

watch(
  () => props.instanceId,
  () => {
    void loadAvailableAssertions()
  },
  { immediate: true }
)
</script>

<style scoped>
.gov-gate-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.section-badge-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.gate-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.gov-gate-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 12px;
}
.gov-sub-box {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 12px;
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}
.sub-box-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
}
.alter-preview-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.impact-summary-wrap {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.impact-mini-list,
.selected-assertions-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 140px;
  overflow-y: auto;
}
.impact-mini-row,
.qa-chip-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 4px 8px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  font-size: 12px;
}
.qa-sql-preview {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
  color: var(--c-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex: 1;
  min-width: 0;
}
.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
}
.muted-sub {
  font-size: 12px;
  color: var(--c-text-3);
  line-height: 1.5;
}
</style>
