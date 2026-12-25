<template>
  <section class="pr-review-panel" aria-label="SQL 代码评审与版本演进">
    <!-- 顶部控制栏 -->
    <div class="pr-toolbar">
      <div class="pr-toolbar-left">
        <div class="pr-mode-switch" role="tablist" aria-label="评审视图切换">
          <button
            type="button"
            role="tab"
            :aria-selected="activeMode === 'review'"
            class="pr-mode-btn"
            :class="{ active: activeMode === 'review' }"
            @click="activeMode = 'review'"
          >
            行级代码评审
            <span v-if="openCommentCount > 0" class="pr-count-badge">{{ openCommentCount }}</span>
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="activeMode === 'diff'"
            class="pr-mode-btn"
            :class="{ active: activeMode === 'diff' }"
            @click="switchToDiffMode"
          >
            版本差异对比
            <span v-if="revisions.length > 0" class="pr-rev-pill">{{ revisions.length }} 版</span>
          </button>
        </div>

        <div v-if="activeMode === 'review'" class="pr-filter-group">
          <el-select
            v-if="revisions.length > 0"
            v-model="selectedRevisionNo"
            size="small"
            style="width: 155px;"
            aria-label="选择评审版本"
          >
            <el-option
              v-for="rev in revisions"
              :key="rev.revisionNo"
              :label="`v${rev.revisionNo} · ${rev.authorName || rev.authorUsername || '提交'}`"
              :value="rev.revisionNo"
            />
          </el-select>
          <el-radio-group v-model="commentFilter" size="small">
            <el-radio-button value="ALL">全部 ({{ comments.length }})</el-radio-button>
            <el-radio-button value="OPEN">待解决 ({{ openCommentCount }})</el-radio-button>
            <el-radio-button value="RESOLVED">已解决 ({{ resolvedCommentCount }})</el-radio-button>
          </el-radio-group>
        </div>

        <div v-else class="pr-diff-selectors">
          <el-select
            v-model="diffFromRev"
            size="small"
            style="width: 140px;"
            placeholder="基准版本"
            @change="loadRevisionDiff"
          >
            <el-option
              v-for="rev in revisions"
              :key="`from-${rev.revisionNo}`"
              :label="`基准 v${rev.revisionNo}`"
              :value="rev.revisionNo"
            />
          </el-select>
          <span class="pr-arrow" aria-hidden="true">→</span>
          <el-select
            v-model="diffToRev"
            size="small"
            style="width: 140px;"
            placeholder="目标版本"
            @change="loadRevisionDiff"
          >
            <el-option
              v-for="rev in revisions"
              :key="`to-${rev.revisionNo}`"
              :label="`目标 v${rev.revisionNo}`"
              :value="rev.revisionNo"
            />
          </el-select>
          <div class="pr-diff-stats" aria-label="变更行数统计">
            <span class="stat-add">+{{ activeDiff.addedCount }}</span>
            <span class="stat-del">-{{ activeDiff.removedCount }}</span>
            <span class="stat-ctx">{{ activeDiff.unchangedCount }} 行未变</span>
          </div>
        </div>
      </div>

      <div class="pr-toolbar-right">
        <el-button
          size="small"
          :icon="Refresh"
          :loading="loadingData"
          @click="refreshAll"
        >
          刷新
        </el-button>
        <el-button
          v-if="canResubmit"
          size="small"
          type="warning"
          plain
          :icon="EditPen"
          @click="openResubmitDrawer"
        >
          修改并重提 SQL
        </el-button>
        <el-button
          v-if="showPromoteButton"
          size="small"
          type="primary"
          :icon="Promotion"
          @click="openPromoteDialog"
        >
          一键晋级至预发/生产
        </el-button>
      </div>
    </div>

    <!-- 关联工单链路提示条（晋级 / 拆分子单） -->
    <div v-if="chainLinks.length > 0" class="pr-chain-bar">
      <span class="pr-chain-label">关联流转链路：</span>
      <div class="pr-chain-tags">
        <el-tag
          v-for="link in chainLinks"
          :key="link.id || `${link.parentTicketId}-${link.childTicketId}`"
          size="small"
          effect="plain"
          :type="link.linkType === 'PROMOTE' ? 'primary' : 'warning'"
        >
          {{ link.linkType === 'PROMOTE' ? '环境晋级' : `有序拆分子单 #${link.seqOrder || 1}` }}
          ：#{{ link.parentTicketId }} → #{{ link.childTicketId }}
          <template v-if="link.sourceEnv || link.targetEnv">
            ({{ link.sourceEnv || '-' }} → {{ link.targetEnv || '-' }})
          </template>
        </el-tag>
      </div>
    </div>

    <!-- 模式一：PR 风格行级代码评审 -->
    <div v-if="activeMode === 'review'" class="pr-code-frame" v-loading="loadingData">
      <div class="pr-code-hint">
        <span>点击任意行号右侧的 <b>+</b> 图标可在该行发起行级评审批注；修改 SQL 后将自动生成新版本快照并保留历史比对记录。</span>
        <span class="mono-meta">共 {{ displayedSqlLines.length }} 行</span>
      </div>

      <div v-if="displayedSqlLines.length === 0" class="pr-empty-code">
        当前工单暂无可评审的 SQL 脚本内容
      </div>

      <div v-else class="pr-code-scroll" tabindex="0" role="region" aria-label="可批注 SQL 代码视图">
        <table class="pr-code-table">
          <tbody>
            <template v-for="(lineText, idx) in displayedSqlLines" :key="`line-${idx + 1}`">
              <tr
                class="pr-code-row"
                :class="{
                  'has-open-comment': (openCountByLine.get(idx + 1) || 0) > 0,
                  'is-commenting': commentingLine === idx + 1
                }"
              >
                <td class="pr-line-gutter">
                  <button
                    type="button"
                    class="pr-add-comment-btn"
                    :aria-label="`在第 ${idx + 1} 行添加评审批注`"
                    title="在此行添加评审批注"
                    @click="openLineComposer(idx + 1)"
                  >
                    +
                  </button>
                  <span class="pr-line-no">{{ idx + 1 }}</span>
                </td>
                <td class="pr-code-cell">
                  <pre class="pr-code-line">{{ lineText || ' ' }}</pre>
                </td>
              </tr>

              <!-- 该行已有的批注讨论列表 -->
              <tr
                v-if="(visibleCommentsByLine.get(idx + 1) || []).length > 0"
                class="pr-thread-row"
              >
                <td colspan="2" class="pr-thread-cell">
                  <div class="pr-thread-list">
                    <article
                      v-for="item in visibleCommentsByLine.get(idx + 1)"
                      :key="item.id"
                      class="pr-comment-card"
                      :class="{ 'is-resolved': item.status === 'RESOLVED' }"
                    >
                      <div class="pr-comment-head">
                        <div class="pr-comment-author">
                          <strong>{{ item.authorName || item.authorUsername || '评审人' }}</strong>
                          <span class="pr-comment-meta">
                            L{{ item.lineNumber }}<template v-if="item.endLineNumber && item.endLineNumber !== item.lineNumber">-L{{ item.endLineNumber }}</template>
                            · v{{ item.revisionNo || selectedRevisionNo || 1 }}
                            · {{ formatDateTime(item.createdAt) }}
                          </span>
                        </div>
                        <div class="pr-comment-actions">
                          <el-tag
                            size="small"
                            :type="item.status === 'RESOLVED' ? 'success' : 'warning'"
                            effect="light"
                          >
                            {{ item.status === 'RESOLVED' ? '已解决' : '待处理' }}
                          </el-tag>
                          <el-button
                            size="small"
                            link
                            :type="item.status === 'RESOLVED' ? 'info' : 'success'"
                            :loading="resolvingCommentId === item.id"
                            @click="toggleResolveComment(item)"
                          >
                            {{ item.status === 'RESOLVED' ? '重新打开' : '标记已解决' }}
                          </el-button>
                        </div>
                      </div>
                      <p class="pr-comment-body">{{ item.content }}</p>
                      <div v-if="item.status === 'RESOLVED' && item.resolvedBy" class="pr-comment-resolved-note">
                        由 {{ item.resolvedBy }} 标记解决 {{ item.resolvedAt ? `· ${formatDateTime(item.resolvedAt)}` : '' }}
                      </div>
                    </article>
                  </div>
                </td>
              </tr>

              <!-- 行内新增批注输入框 -->
              <tr v-if="commentingLine === idx + 1" class="pr-composer-row">
                <td colspan="2" class="pr-composer-cell">
                  <div class="pr-composer-box">
                    <div class="pr-composer-title">
                      <span>在第 <b>L{{ idx + 1 }}</b> 行添加行级评审批注</span>
                      <span class="pr-composer-sub">支持指向风险点、索引建议或回滚约束</span>
                    </div>
                    <el-input
                      v-model="newCommentText"
                      type="textarea"
                      :rows="3"
                      placeholder="请输入具体评审意见，例如：建议补充复合索引或增加 WHERE 分批更新条件..."
                    />
                    <div class="pr-composer-footer">
                      <el-button size="small" @click="cancelLineComposer">取消</el-button>
                      <el-button
                        size="small"
                        type="primary"
                        :loading="submittingComment"
                        :disabled="!newCommentText.trim()"
                        @click="submitLineComment(idx + 1)"
                      >
                        发表行级批注
                      </el-button>
                    </div>
                  </div>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 模式二：版本差异对比 Diff -->
    <div v-else class="pr-diff-frame" v-loading="loadingDiff">
      <div v-if="revisions.length < 2 && activeDiff.lines.length === 0" class="pr-empty-code">
        当前仅存在 1 个 SQL 版本快照，修改并重提 SQL 后可在此逐行比对变更差异。
      </div>
      <div v-else class="pr-code-scroll" tabindex="0" role="region" aria-label="SQL 版本差异视图">
        <table class="pr-diff-table">
          <tbody>
            <tr
              v-for="(dline, dIdx) in activeDiff.lines"
              :key="`diff-${dIdx}`"
              class="pr-diff-row"
              :class="`diff-${dline.type.toLowerCase()}`"
            >
              <td class="pr-diff-ln">{{ dline.oldLineNo ?? '' }}</td>
              <td class="pr-diff-ln">{{ dline.newLineNo ?? '' }}</td>
              <td class="pr-diff-sign">
                {{ dline.type === 'ADDED' ? '+' : dline.type === 'REMOVED' ? '-' : ' ' }}
              </td>
              <td class="pr-diff-text">
                <pre class="pr-code-line">{{ dline.text || ' ' }}</pre>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 修改并重提 SQL 抽屉 -->
    <el-drawer
      v-model="resubmitDrawerVisible"
      title="修改并重提 SQL（生成新版本快照）"
      size="min(780px, 92vw)"
      destroy-on-close
    >
      <div class="resubmit-drawer-body">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          title="提交后将自动保存新版本快照并记录操作日志；下方实时展示与上一版本的逐行差异，便于评审人快速复核。"
        />

        <el-form label-position="top" class="resubmit-form">
          <el-form-item label="变更修订说明" required>
            <el-input
              v-model="resubmitForm.summary"
              placeholder="例如：根据 DBA 批注补充索引创建并缩小更新范围"
              maxlength="300"
              show-word-limit
            />
          </el-form-item>

          <el-form-item label="修订后 SQL 脚本" required>
            <el-input
              v-model="resubmitForm.sqlText"
              type="textarea"
              :rows="9"
              class="mono-textarea"
              placeholder="请输入修订后的 SQL 语句"
            />
          </el-form-item>

          <el-form-item label="配套回滚 SQL（可选）">
            <el-input
              v-model="resubmitForm.rollbackSqlText"
              type="textarea"
              :rows="4"
              class="mono-textarea"
              placeholder="可选：补充或更新对应的回滚脚本"
            />
          </el-form-item>
        </el-form>

        <div class="live-diff-box">
          <div class="live-diff-head">
            <span>提交前实时差异预览（对比当前生效 SQL）</span>
            <div class="pr-diff-stats">
              <span class="stat-add">+{{ resubmitPreviewDiff.addedCount }}</span>
              <span class="stat-del">-{{ resubmitPreviewDiff.removedCount }}</span>
              <span class="stat-ctx">{{ resubmitPreviewDiff.unchangedCount }} 行未变</span>
            </div>
          </div>
          <div class="live-diff-scroll">
            <table class="pr-diff-table">
              <tbody>
                <tr
                  v-for="(line, lIdx) in resubmitPreviewDiff.lines"
                  :key="`preview-${lIdx}`"
                  class="pr-diff-row"
                  :class="`diff-${line.type.toLowerCase()}`"
                >
                  <td class="pr-diff-ln">{{ line.oldLineNo ?? '' }}</td>
                  <td class="pr-diff-ln">{{ line.newLineNo ?? '' }}</td>
                  <td class="pr-diff-sign">
                    {{ line.type === 'ADDED' ? '+' : line.type === 'REMOVED' ? '-' : ' ' }}
                  </td>
                  <td class="pr-diff-text">
                    <pre class="pr-code-line">{{ line.text || ' ' }}</pre>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>

      <template #footer>
        <el-button @click="resubmitDrawerVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="submittingResubmit"
          :disabled="!resubmitForm.sqlText.trim()"
          @click="handleResubmitSql"
        >
          确认重提并保存新版本
        </el-button>
      </template>
    </el-drawer>

    <!-- 一键晋级至预发/生产弹窗 -->
    <el-dialog
      v-model="promoteDialogVisible"
      title="一键晋级工单至下游环境（预发 / 生产）"
      width="560px"
      destroy-on-close
    >
      <el-alert
        type="success"
        :closable="false"
        show-icon
        style="margin-bottom: 16px;"
        title="将自动携带当前已验证通过的 SQL 脚本与配套回滚脚本，并在工单链路中自动建立上下游追溯关系。"
      />

      <el-form :model="promoteForm" label-width="108px">
        <el-form-item label="目标实例" required>
          <el-select
            v-model="promoteForm.targetInstanceId"
            filterable
            placeholder="请选择下游预发或生产实例"
            style="width: 100%;"
            @change="handlePromoteInstanceChange"
          >
            <el-option
              v-for="inst in resolvedInstances"
              :key="inst.id"
              :label="`${inst.name}${inst.env ? ` (${inst.env})` : ''}`"
              :value="inst.id"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="目标数据库" required>
          <el-select
            v-if="promoteDbOptions.length > 0"
            v-model="promoteForm.targetDbName"
            filterable
            allow-create
            default-first-option
            placeholder="选择或输入目标数据库名"
            style="width: 100%;"
            :loading="loadingPromoteDbs"
          >
            <el-option v-for="db in promoteDbOptions" :key="db" :label="db" :value="db" />
          </el-select>
          <el-input
            v-else
            v-model="promoteForm.targetDbName"
            placeholder="请输入目标数据库名"
          />
        </el-form-item>

        <el-form-item label="晋级说明">
          <el-input
            v-model="promoteForm.reason"
            type="textarea"
            :rows="3"
            placeholder="例如：测试环境已验证通过，申请晋级发布至预发/生产环境"
          />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="promoteDialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="submittingPromote"
          :disabled="!promoteForm.targetInstanceId || !promoteForm.targetDbName.trim()"
          @click="handlePromoteSubmit"
        >
          确认创建下游晋级工单
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { EditPen, Promotion, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import { computeSqlLineDiff } from '../utils/sqlDiffAndSplit'
import type { SqlLineDiffResult } from '../utils/sqlDiffAndSplit'

export interface PrInstanceOption {
  id: number
  name: string
  env?: string
  dbType?: string
}

interface ReviewCommentItem {
  id: number | string
  revisionNo?: number
  lineNumber: number
  endLineNumber?: number
  authorUsername?: string
  authorName?: string
  content: string
  status: string
  resolvedBy?: string
  resolvedAt?: string
  createdAt?: string
}

interface SqlRevisionItem {
  id?: number | string
  revisionNo: number
  sqlText: string
  rollbackSqlText?: string
  summary?: string
  authorUsername?: string
  authorName?: string
  createdAt?: string
}

interface TicketChainLinkItem {
  id?: number | string
  parentTicketId: number | string
  childTicketId: number | string
  linkType: string
  seqOrder?: number
  sourceEnv?: string
  targetEnv?: string
}

const props = withDefaults(
  defineProps<{
    ticketId: string | number
    currentSql: string
    ticketStatus?: string
    canPromote?: boolean
    canResubmit?: boolean
    instances?: PrInstanceOption[]
  }>(),
  {
    ticketStatus: '',
    canPromote: false,
    canResubmit: false,
    instances: () => []
  }
)

const emit = defineEmits<{
  (e: 'promoted', newTicketId: number | string): void
  (e: 'resubmitted'): void
}>()

const activeMode = ref<'review' | 'diff'>('review')
const loadingData = ref(false)
const loadingDiff = ref(false)
const comments = ref<ReviewCommentItem[]>([])
const revisions = ref<SqlRevisionItem[]>([])
const chainLinks = ref<TicketChainLinkItem[]>([])
const selectedRevisionNo = ref<number | null>(null)
const commentFilter = ref<'ALL' | 'OPEN' | 'RESOLVED'>('ALL')

const commentingLine = ref<number | null>(null)
const newCommentText = ref('')
const submittingComment = ref(false)
const resolvingCommentId = ref<number | string | null>(null)

const diffFromRev = ref<number | null>(null)
const diffToRev = ref<number | null>(null)
const serverDiff = ref<SqlLineDiffResult | null>(null)

// 修改重提抽屉
const resubmitDrawerVisible = ref(false)
const submittingResubmit = ref(false)
const resubmitForm = reactive({
  sqlText: '',
  rollbackSqlText: '',
  summary: ''
})

// 一键晋级弹窗
const promoteDialogVisible = ref(false)
const submittingPromote = ref(false)
const fetchedInstances = ref<PrInstanceOption[]>([])
const promoteDbOptions = ref<string[]>([])
const loadingPromoteDbs = ref(false)
const promoteForm = reactive({
  targetInstanceId: null as number | null,
  targetDbName: '',
  reason: ''
})

const resolvedInstances = computed(() =>
  props.instances && props.instances.length > 0 ? props.instances : fetchedInstances.value
)

const showPromoteButton = computed(() => {
  if (props.canPromote) return true
  const st = String(props.ticketStatus || '').toUpperCase()
  return st === 'EXECUTED' || st === 'APPROVED'
})

const activeSqlText = computed(() => {
  if (selectedRevisionNo.value !== null) {
    const rev = revisions.value.find(r => r.revisionNo === selectedRevisionNo.value)
    if (rev && typeof rev.sqlText === 'string') {
      return rev.sqlText
    }
  }
  return props.currentSql || ''
})

const displayedSqlLines = computed(() => {
  const raw = activeSqlText.value
  if (!raw) return []
  return raw.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n')
})

const openCommentCount = computed(
  () => comments.value.filter(c => String(c.status || 'OPEN').toUpperCase() !== 'RESOLVED').length
)
const resolvedCommentCount = computed(
  () => comments.value.filter(c => String(c.status || '').toUpperCase() === 'RESOLVED').length
)

const filteredComments = computed(() => {
  if (commentFilter.value === 'OPEN') {
    return comments.value.filter(c => String(c.status || 'OPEN').toUpperCase() !== 'RESOLVED')
  }
  if (commentFilter.value === 'RESOLVED') {
    return comments.value.filter(c => String(c.status || '').toUpperCase() === 'RESOLVED')
  }
  return comments.value
})

const visibleCommentsByLine = computed(() => {
  const map = new Map<number, ReviewCommentItem[]>()
  for (const item of filteredComments.value) {
    const ln = Math.max(1, Number(item.lineNumber) || 1)
    const list = map.get(ln) || []
    list.push(item)
    map.set(ln, list)
  }
  return map
})

const openCountByLine = computed(() => {
  const map = new Map<number, number>()
  for (const item of comments.value) {
    if (String(item.status || 'OPEN').toUpperCase() !== 'RESOLVED') {
      const ln = Math.max(1, Number(item.lineNumber) || 1)
      map.set(ln, (map.get(ln) || 0) + 1)
    }
  }
  return map
})

const activeDiff = computed<SqlLineDiffResult>(() => {
  if (serverDiff.value) return serverDiff.value
  const oldRev = revisions.value.find(r => r.revisionNo === diffFromRev.value)
  const newRev = revisions.value.find(r => r.revisionNo === diffToRev.value)
  const oldSql = oldRev ? oldRev.sqlText : ''
  const newSql = newRev ? newRev.sqlText : props.currentSql || ''
  return computeSqlLineDiff(oldSql, newSql)
})

const resubmitPreviewDiff = computed(() =>
  computeSqlLineDiff(props.currentSql || '', resubmitForm.sqlText || '')
)

const formatDateTime = (val?: string) => {
  if (!val) return ''
  return String(val).replace('T', ' ').slice(0, 19)
}

const loadComments = async () => {
  try {
    const res: any = await request.get(`/v1/ticket/${props.ticketId}/review-comments`, {
      silentError: true
    } as any)
    comments.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    comments.value = []
  }
}

const loadRevisions = async () => {
  try {
    const res: any = await request.get(`/v1/ticket/${props.ticketId}/revisions`, {
      silentError: true
    } as any)
    const list: SqlRevisionItem[] = Array.isArray(res?.data) ? res.data : []
    revisions.value = list.sort((a, b) => a.revisionNo - b.revisionNo)
    if (revisions.value.length > 0) {
      const latest = revisions.value[revisions.value.length - 1]
      selectedRevisionNo.value = latest.revisionNo
      diffToRev.value = latest.revisionNo
      diffFromRev.value =
        revisions.value.length >= 2
          ? revisions.value[revisions.value.length - 2].revisionNo
          : latest.revisionNo
    } else {
      selectedRevisionNo.value = null
      diffFromRev.value = null
      diffToRev.value = null
    }
  } catch {
    revisions.value = []
  }
}

const loadChainLinks = async () => {
  try {
    const res: any = await request.get(`/v1/ticket/${props.ticketId}/links`, {
      silentError: true
    } as any)
    chainLinks.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    chainLinks.value = []
  }
}

const refreshAll = async () => {
  if (!props.ticketId) return
  loadingData.value = true
  try {
    await Promise.all([loadComments(), loadRevisions(), loadChainLinks()])
    if (activeMode.value === 'diff') {
      await loadRevisionDiff()
    }
  } finally {
    loadingData.value = false
  }
}

const loadRevisionDiff = async () => {
  if (diffFromRev.value === null || diffToRev.value === null) {
    serverDiff.value = null
    return
  }
  loadingDiff.value = true
  try {
    const res: any = await request.get(`/v1/ticket/${props.ticketId}/revisions/diff`, {
      params: {
        fromRev: diffFromRev.value,
        toRev: diffToRev.value
      },
      silentError: true
    } as any)
    const data = res?.data
    if (data && Array.isArray(data.lines)) {
      serverDiff.value = {
        lines: data.lines.map((ln: any) => ({
          type: String(ln.type || 'CONTEXT').toUpperCase() as 'CONTEXT' | 'ADDED' | 'REMOVED',
          oldLineNo: ln.oldLineNo ?? null,
          newLineNo: ln.newLineNo ?? null,
          text: ln.text ?? ''
        })),
        addedCount: Number(data.addedCount ?? 0),
        removedCount: Number(data.removedCount ?? 0),
        unchangedCount: Number(
          data.unchangedCount ??
            data.lines.filter((ln: any) => String(ln.type || '').toUpperCase() === 'CONTEXT').length
        )
      }
    } else {
      serverDiff.value = null
    }
  } catch {
    // Graceful client-side LCS fallback
    serverDiff.value = null
  } finally {
    loadingDiff.value = false
  }
}

const switchToDiffMode = () => {
  activeMode.value = 'diff'
  void loadRevisionDiff()
}

const openLineComposer = (lineNumber: number) => {
  commentingLine.value = lineNumber
  newCommentText.value = ''
}

const cancelLineComposer = () => {
  commentingLine.value = null
  newCommentText.value = ''
}

const submitLineComment = async (lineNumber: number) => {
  const content = newCommentText.value.trim()
  if (!content) return
  submittingComment.value = true
  try {
    await request.post(`/v1/ticket/${props.ticketId}/review-comments`, {
      lineNumber,
      endLineNumber: lineNumber,
      revisionNo: selectedRevisionNo.value ?? 1,
      content
    })
    ElMessage.success(`已在第 L${lineNumber} 行发表评审批注`)
    commentingLine.value = null
    newCommentText.value = ''
    await loadComments()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '发表行级批注失败')
    }
  } finally {
    submittingComment.value = false
  }
}

const toggleResolveComment = async (item: ReviewCommentItem) => {
  const nextResolved = String(item.status || '').toUpperCase() !== 'RESOLVED'
  resolvingCommentId.value = item.id
  try {
    await request.post(`/v1/ticket/${props.ticketId}/review-comments/${item.id}/resolve`, {
      resolved: nextResolved
    })
    ElMessage.success(nextResolved ? '已标记该条批注为已解决' : '已重新打开该条批注')
    await loadComments()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '更新批注状态失败')
    }
  } finally {
    resolvingCommentId.value = null
  }
}

const openResubmitDrawer = () => {
  const latestRev = revisions.value.length > 0 ? revisions.value[revisions.value.length - 1] : null
  resubmitForm.sqlText = props.currentSql || latestRev?.sqlText || ''
  resubmitForm.rollbackSqlText = latestRev?.rollbackSqlText || ''
  resubmitForm.summary = ''
  resubmitDrawerVisible.value = true
}

const handleResubmitSql = async () => {
  if (!resubmitForm.sqlText.trim()) {
    ElMessage.warning('请输入修订后的 SQL 脚本')
    return
  }
  submittingResubmit.value = true
  try {
    await request.post(`/v1/ticket/${props.ticketId}/resubmit-sql`, {
      sqlText: resubmitForm.sqlText,
      rollbackSqlText: resubmitForm.rollbackSqlText || undefined,
      summary: resubmitForm.summary.trim() || '修订并重提 SQL 脚本'
    })
    ElMessage.success('修订 SQL 已提交，已生成新的版本快照')
    resubmitDrawerVisible.value = false
    emit('resubmitted')
    await refreshAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '重提 SQL 失败')
    }
  } finally {
    submittingResubmit.value = false
  }
}

const openPromoteDialog = async () => {
  promoteForm.targetInstanceId = null
  promoteForm.targetDbName = ''
  promoteForm.reason = `由工单 #${props.ticketId} 一键晋级发布`
  promoteDbOptions.value = []
  promoteDialogVisible.value = true

  if (resolvedInstances.value.length === 0) {
    try {
      const res: any = await request.get('/v1/instance/list', { silentError: true } as any)
      fetchedInstances.value = Array.isArray(res?.data) ? res.data : []
    } catch {
      fetchedInstances.value = []
    }
  }
}

const handlePromoteInstanceChange = async (instId: number) => {
  promoteForm.targetDbName = ''
  promoteDbOptions.value = []
  if (!instId) return
  loadingPromoteDbs.value = true
  try {
    const res: any = await request.get(`/v1/instance/${instId}/databases`, {
      silentError: true
    } as any)
    promoteDbOptions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    promoteDbOptions.value = []
  } finally {
    loadingPromoteDbs.value = false
  }
}

const handlePromoteSubmit = async () => {
  if (!promoteForm.targetInstanceId || !promoteForm.targetDbName.trim()) {
    ElMessage.warning('请选择目标实例与目标数据库')
    return
  }
  submittingPromote.value = true
  try {
    const res: any = await request.post(`/v1/ticket/${props.ticketId}/promote`, {
      targetInstanceId: promoteForm.targetInstanceId,
      targetDbName: promoteForm.targetDbName.trim(),
      reason: promoteForm.reason.trim() || `由工单 #${props.ticketId} 晋级创建`
    })
    const newId =
      res?.data?.newTicketId ??
      res?.data?.ticket?.id ??
      res?.data?.childTicketId ??
      res?.data?.id ??
      ''
    ElMessage.success(newId ? `已成功创建下游晋级工单 #${newId}` : '已成功创建下游晋级工单')
    promoteDialogVisible.value = false
    if (newId !== '') {
      emit('promoted', newId)
    }
    await loadChainLinks()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '晋级创建工单失败')
    }
  } finally {
    submittingPromote.value = false
  }
}

watch(
  () => props.ticketId,
  () => {
    void refreshAll()
  }
)

onMounted(() => {
  void refreshAll()
})
</script>

<style scoped>
.pr-review-panel {
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
  background: var(--c-surface);
  overflow: hidden;
}

.pr-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 12px 16px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
}

.pr-toolbar-left,
.pr-toolbar-right,
.pr-filter-group,
.pr-diff-selectors {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.pr-mode-switch {
  display: inline-flex;
  padding: 2px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-surface);
}

.pr-mode-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: none;
  background: transparent;
  color: var(--c-text-2);
  font-size: 12.5px;
  font-weight: 500;
  padding: 5px 11px;
  min-block-size: 28px;
  border-radius: 4px;
  cursor: pointer;
  transition: background-color 0.15s, color 0.15s;
}

.pr-mode-btn.active {
  background: var(--c-accent-soft);
  color: var(--c-accent);
  font-weight: 600;
}

.pr-count-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-inline-size: 18px;
  padding: 0 5px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  background: var(--c-warning-soft);
  color: var(--c-warning-strong);
}

.pr-rev-pill {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--c-subtle);
  color: var(--c-text-3);
}

.pr-arrow {
  color: var(--c-text-3);
  font-weight: 600;
}

.pr-diff-stats {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
  padding: 3px 9px;
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  border: 1px solid var(--c-border);
}

.stat-add {
  color: var(--c-success);
  font-weight: 700;
}

.stat-del {
  color: var(--c-danger);
  font-weight: 700;
}

.stat-ctx {
  color: var(--c-text-3);
}

.pr-chain-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 16px;
  background: var(--c-accent-soft);
  border-bottom: 1px solid var(--c-border);
  font-size: 12.5px;
}

.pr-chain-label {
  font-weight: 600;
  color: var(--c-text-2);
}

.pr-chain-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.pr-code-hint {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 8px 14px;
  font-size: 12px;
  color: var(--c-text-3);
  border-bottom: 1px solid var(--c-border);
  background: var(--c-surface);
}

.mono-meta {
  font-family: var(--fwpt-font-mono);
}

.pr-empty-code {
  padding: 28px 16px;
  text-align: center;
  color: var(--c-text-3);
  font-size: 13px;
}

.pr-code-scroll {
  max-height: 460px;
  overflow: auto;
  contain: layout style;
}

.pr-code-table,
.pr-diff-table {
  width: 100%;
  border-collapse: collapse;
  font-family: var(--fwpt-font-mono);
  font-size: 12.5px;
  line-height: 1.6;
}

.pr-code-row:hover {
  background: var(--c-muted-bg);
}

.pr-code-row.has-open-comment {
  background: color-mix(in srgb, var(--c-warning-soft) 55%, transparent);
}

.pr-code-row.is-commenting {
  background: var(--c-accent-soft);
}

.pr-line-gutter {
  width: 72px;
  min-width: 72px;
  padding: 2px 10px 2px 6px;
  text-align: right;
  vertical-align: top;
  user-select: none;
  color: var(--c-text-4);
  border-right: 1px solid var(--c-border);
  white-space: nowrap;
}

.pr-add-comment-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-inline-size: 20px;
  min-block-size: 20px;
  margin-right: 6px;
  border: 1px solid var(--c-accent-border);
  border-radius: 4px;
  background: var(--c-accent-soft);
  color: var(--c-accent);
  font-weight: 700;
  font-size: 12px;
  line-height: 1;
  cursor: pointer;
  opacity: 0.35;
  transition: opacity 0.15s, background-color 0.15s;
}

.pr-code-row:hover .pr-add-comment-btn,
.pr-add-comment-btn:focus-visible,
.pr-code-row.is-commenting .pr-add-comment-btn {
  opacity: 1;
}

.pr-add-comment-btn:hover {
  background: var(--c-accent);
  color: var(--c-on-accent);
}

@media (hover: none) {
  .pr-add-comment-btn {
    opacity: 1;
  }
}

.pr-line-no {
  display: inline-block;
  min-width: 24px;
}

.pr-code-cell {
  padding: 2px 14px;
  vertical-align: top;
}

.pr-code-line {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  font-family: inherit;
}

.pr-thread-cell,
.pr-composer-cell {
  padding: 8px 14px 10px 72px;
  background: var(--c-bg);
  border-top: 1px solid var(--c-border);
  border-bottom: 1px solid var(--c-border);
  font-family: var(--font-sans);
}

.pr-thread-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.pr-comment-card {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-warning-border);
  background: var(--c-surface);
}

.pr-comment-card.is-resolved {
  border-color: var(--c-border);
  opacity: 0.85;
}

.pr-comment-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 6px;
}

.pr-comment-author {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--c-text);
}

.pr-comment-meta {
  font-size: 11.5px;
  color: var(--c-text-3);
  font-family: var(--fwpt-font-mono);
}

.pr-comment-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pr-comment-body {
  margin: 0;
  font-size: 13px;
  color: var(--c-text-2);
  white-space: pre-wrap;
  line-height: 1.55;
}

.pr-comment-resolved-note {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--c-success);
}

.pr-composer-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-accent-border);
  background: var(--c-surface);
}

.pr-composer-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--c-text);
}

.pr-composer-sub {
  font-size: 11.5px;
  color: var(--c-text-3);
}

.pr-composer-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.pr-diff-row.diff-added {
  background: var(--c-success-soft);
}

.pr-diff-row.diff-removed {
  background: var(--c-danger-soft);
}

.pr-diff-ln {
  width: 48px;
  min-width: 48px;
  padding: 2px 8px;
  text-align: right;
  color: var(--c-text-4);
  user-select: none;
  border-right: 1px solid var(--c-border);
}

.pr-diff-sign {
  width: 24px;
  min-width: 24px;
  text-align: center;
  font-weight: 700;
  user-select: none;
}

.pr-diff-row.diff-added .pr-diff-sign {
  color: var(--c-success-strong);
}

.pr-diff-row.diff-removed .pr-diff-sign {
  color: var(--c-danger-strong);
}

.pr-diff-text {
  padding: 2px 12px;
}

.resubmit-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.resubmit-form {
  margin-top: 4px;
}

.mono-textarea :deep(textarea) {
  font-family: var(--fwpt-font-mono);
  font-size: 12.5px;
  line-height: 1.55;
}

.live-diff-box {
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  overflow: hidden;
}

.live-diff-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-text);
}

.live-diff-scroll {
  max-height: 240px;
  overflow: auto;
}
</style>
