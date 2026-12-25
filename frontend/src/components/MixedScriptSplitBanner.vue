<template>
  <div v-if="analysis.isMixed" class="mixed-split-banner" role="alert">
    <div class="banner-main">
      <div class="banner-head">
        <el-icon class="banner-icon"><WarningFilled /></el-icon>
        <strong class="banner-title">智能语法边界识别：检测到 DDL 与 DML 混排脚本（存在隐式提交事务风险）</strong>
      </div>
      <p class="banner-desc">{{ analysis.riskSummary }}</p>

      <!-- 有序子单段预览胶囊 -->
      <div class="segment-flow" aria-label="建议拆分执行顺序">
        <template v-for="(seg, idx) in analysis.segments" :key="seg.order">
          <span
            class="segment-pill"
            :class="`seg-${seg.category.toLowerCase()}`"
            :title="`第 ${seg.startLine}-${seg.endLine} 行，共 ${seg.statementCount} 条语句`"
          >
            <span class="seg-order">子单 {{ seg.order }}</span>
            <span class="seg-dot">·</span>
            <span class="seg-cat">{{ seg.category }}</span>
            <span class="seg-cnt">({{ seg.statementCount }} 条)</span>
          </span>
          <span v-if="idx < analysis.segments.length - 1" class="seg-arrow" aria-hidden="true">→</span>
        </template>
      </div>
    </div>

    <div class="banner-actions">
      <el-button size="small" plain @click="previewDialogVisible = true">
        查看拆分预览 ({{ analysis.segments.length }} 段)
      </el-button>
      <el-button
        size="small"
        type="warning"
        :icon="Connection"
        @click="openSplitSubmitDialog"
      >
        一键拆分为有序关联子工单
      </el-button>
    </div>

    <!-- 拆分预览弹窗 -->
    <el-dialog
      v-model="previewDialogVisible"
      title="DDL / DML 事务边界拆分预览"
      width="740px"
      destroy-on-close
    >
      <p class="preview-lead">
        系统按语法边界自动切分为 <b>{{ analysis.segments.length }}</b> 个有序执行段：可点击单段「仅载入此段 SQL」分步提交，或一键生成有序关联子工单链。
      </p>

      <div class="preview-segments">
        <article
          v-for="seg in analysis.segments"
          :key="`preview-${seg.order}`"
          class="preview-segment-card"
        >
          <div class="preview-seg-header">
            <div class="preview-seg-meta">
              <el-tag
                size="small"
                :type="seg.category === 'DDL' ? 'danger' : seg.category === 'DML' ? 'primary' : 'info'"
                effect="dark"
              >
                子单 {{ seg.order }} · {{ seg.category }}
              </el-tag>
              <span class="preview-seg-lines">
                行 L{{ seg.startLine }}~L{{ seg.endLine }} · 共 {{ seg.statementCount }} 条语句
              </span>
            </div>
            <el-button
              size="small"
              link
              type="primary"
              @click="handleApplySegment(seg.sqlText)"
            >
              仅载入此段 SQL
            </el-button>
          </div>
          <pre class="preview-seg-sql">{{ seg.sqlText }}</pre>
        </article>
      </div>

      <template #footer>
        <el-button @click="previewDialogVisible = false">关闭</el-button>
        <el-button
          type="warning"
          :icon="Connection"
          @click="
            previewDialogVisible = false;
            openSplitSubmitDialog()
          "
        >
          一键拆分为有序关联子工单
        </el-button>
      </template>
    </el-dialog>

    <!-- 确认拆分并提交弹窗 -->
    <el-dialog
      v-model="submitDialogVisible"
      title="一键拆分为有序关联子工单"
      width="560px"
      destroy-on-close
    >
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 14px;"
        :title="`将按顺序创建 ${analysis.segments.length} 条关联子工单（DDL 与 DML 严格隔离），并在工单链路中自动记录先后依赖序号。`"
      />

      <el-form label-width="96px">
        <el-form-item label="目标实例">
          <span class="mono-val">{{ instanceId ? `实例 #${instanceId}` : '未选择实例（请先在上方选择）' }}</span>
        </el-form-item>
        <el-form-item label="目标数据库">
          <span class="mono-val">{{ dbName || '未选择数据库（请先在上方选择）' }}</span>
        </el-form-item>
        <el-form-item label="统一变更说明" required>
          <el-input
            v-model="splitReason"
            type="textarea"
            :rows="3"
            placeholder="例如：订单表新增字段并同步回填历史状态，按事务边界拆分有序执行"
          />
        </el-form-item>
      </el-form>

      <div v-if="createdTickets.length > 0" class="created-tickets-box">
        <div class="created-title">已成功创建以下有序子工单：</div>
        <div class="created-tags">
          <el-tag
            v-for="(tk, idx) in createdTickets"
            :key="tk.id || idx"
            type="success"
            effect="light"
          >
            #{{ tk.id || tk.ticketId }} · 子单 {{ idx + 1 }}
          </el-tag>
        </div>
      </div>

      <template #footer>
        <el-button @click="submitDialogVisible = false">关闭</el-button>
        <el-button
          type="primary"
          :loading="submittingSplit"
          :disabled="!instanceId || !dbName"
          @click="handleSplitSubmit"
        >
          确认拆分并提交 ({{ analysis.segments.length }} 单)
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Connection, WarningFilled } from '@element-plus/icons-vue'
import request from '../utils/request'
import { analyzeMixedSqlScript } from '../utils/sqlDiffAndSplit'

const props = withDefaults(
  defineProps<{
    sqlText: string
    instanceId?: number | null
    dbName?: string
  }>(),
  {
    instanceId: null,
    dbName: ''
  }
)

const emit = defineEmits<{
  (e: 'apply-segment', sql: string): void
  (e: 'split-submitted', tickets: any[]): void
}>()

const previewDialogVisible = ref(false)
const submitDialogVisible = ref(false)
const submittingSplit = ref(false)
const splitReason = ref('DDL 与 DML 混合脚本按事务边界有序拆分执行')
const createdTickets = ref<any[]>([])

const analysis = computed(() => analyzeMixedSqlScript(props.sqlText || ''))

const handleApplySegment = (sql: string) => {
  emit('apply-segment', sql)
  previewDialogVisible.value = false
  ElMessage.success('已将所选分段 SQL 载入编辑器')
}

const openSplitSubmitDialog = () => {
  createdTickets.value = []
  submitDialogVisible.value = true
}

const handleSplitSubmit = async () => {
  if (!props.instanceId || !props.dbName) {
    ElMessage.warning('请先选择目标数据库实例和数据库后再执行一键拆分提交')
    return
  }
  if (!splitReason.value.trim()) {
    ElMessage.warning('请填写变更说明')
    return
  }
  submittingSplit.value = true
  try {
    const res: any = await request.post('/v1/ticket/split-submit', {
      instanceId: props.instanceId,
      dbName: props.dbName,
      sqlText: props.sqlText,
      reason: splitReason.value.trim(),
      segments: analysis.value.segments.map(seg => ({
        order: seg.order,
        category: seg.category,
        sqlText: seg.sqlText
      }))
    })
    const rawData = res?.data
    const list = Array.isArray(rawData)
      ? rawData
      : Array.isArray(rawData?.tickets)
        ? rawData.tickets
        : Array.isArray(rawData?.createdTickets)
          ? rawData.createdTickets
          : []
    createdTickets.value = list
    ElMessage.success(`已成功拆分为 ${list.length || analysis.value.segments.length} 个有序关联子工单`)
    emit('split-submitted', list)
    submitDialogVisible.value = false
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '拆分提交关联子工单失败')
    }
  } finally {
    submittingSplit.value = false
  }
}
</script>

<style scoped>
.mixed-split-banner {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 12px;
  padding: 14px 16px;
  margin-bottom: 12px;
  border-radius: var(--radius-md);
  border: 1px solid var(--c-warning-border);
  background: var(--c-warning-soft);
  color: var(--c-warning-strong);
}

.banner-main {
  flex: 1;
  min-width: 280px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.banner-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.banner-icon {
  font-size: 17px;
  color: var(--c-warning);
  flex-shrink: 0;
}

.banner-title {
  font-size: 13.5px;
  font-weight: 700;
}

.banner-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  opacity: 0.92;
}

.segment-flow {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 2px;
}

.segment-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  border: 1px solid transparent;
  background: var(--c-surface);
  color: var(--c-text);
}

.segment-pill.seg-ddl {
  border-color: var(--c-danger-border);
  color: var(--c-danger-strong);
}

.segment-pill.seg-dml {
  border-color: var(--c-accent-border);
  color: var(--c-accent);
}

.segment-pill.seg-other {
  border-color: var(--c-border);
  color: var(--c-text-2);
}

.seg-cnt {
  font-weight: 400;
  opacity: 0.8;
}

.seg-arrow {
  font-weight: 700;
  color: var(--c-warning);
}

.banner-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.preview-lead {
  margin: 0 0 12px;
  font-size: 13px;
  color: var(--c-text-2);
}

.preview-segments {
  display: flex;
  flex-direction: column;
  gap: 12px;
  max-height: 460px;
  overflow-y: auto;
}

.preview-segment-card {
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--c-surface);
}

.preview-seg-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.preview-seg-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}

.preview-seg-lines {
  font-size: 12px;
  color: var(--c-text-3);
  font-family: var(--fwpt-font-mono);
}

.preview-seg-sql {
  margin: 0;
  padding: 10px 12px;
  font-family: var(--fwpt-font-mono);
  font-size: 12.5px;
  line-height: 1.55;
  background: var(--c-ink-bg);
  color: var(--c-ink-text);
  overflow-x: auto;
  white-space: pre-wrap;
}

.mono-val {
  font-family: var(--fwpt-font-mono);
  font-size: 13px;
  color: var(--c-text);
}

.created-tickets-box {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
}

.created-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-success-strong);
  margin-bottom: 6px;
}

.created-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
