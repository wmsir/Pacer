<template>
  <div v-if="routingPreview" class="routing-preview-card" :class="{ 'is-pinned-flow': routingPreview.isPinned }">
    <div class="routing-card-header">
      <div class="preview-header-left">
        <div class="preview-icon-badge" :class="{ 'is-pinned': routingPreview.isPinned }">
          <el-icon :size="15"><Share /></el-icon>
        </div>
        <span class="preview-title">
          当前匹配 BPMN 审批流程：<b>{{ routingPreview.templateName }}</b>
        </span>
      </div>
      <div class="preview-header-right-tags">
        <span class="bpmn-top-pill" :class="effectiveDryRunEnforced ? 'pill-danger' : 'pill-success'">
          预检策略：{{ effectiveDryRunEnforced ? '强制预执行校验 (必须通过)' : '推荐预执行校验 (允许跳过)' }}
        </span>
        <span v-if="routingPreview.spelExpression" class="bpmn-top-pill pill-spel">
          规则表达式: {{ routingPreview.spelExpression }}
        </span>
        <span class="bpmn-top-pill" :class="routingPreview.isPinned ? 'pill-pinned' : 'pill-smart'">
          {{ routingPreview.isPinned ? '专属固定审批流 (专库专流)' : '动态综合智能决策' }}
        </span>
        <el-button
          size="small"
          link
          type="primary"
          @click="emit('update:collapsed', !collapsed)"
        >
          {{ collapsed ? '展开流转画布' : '收起画布' }}
        </el-button>
      </div>
    </div>

    <!-- 结构化判定依据栏与实时命中路径指示器 -->
    <div class="decision-basis-bar">
      <div class="basis-left-items">
        <span class="basis-main-label">判定依据：</span>
        <template v-if="parsedRoutingBasis.structured">
          <span class="basis-chip">
            资源组 <b>{{ parsedRoutingBasis.resourceGroup }}</b>
          </span>
          <span class="basis-plus">+</span>
          <span class="basis-chip">
            变更类型 <b>{{ parsedRoutingBasis.changeType }}</b>
          </span>
          <template v-if="parsedRoutingBasis.tags.length > 0">
            <span class="basis-plus">+</span>
            <span class="basis-chip">
              实例标签
              <span v-for="t in parsedRoutingBasis.tags" :key="t" class="basis-mini-tag">{{ t }}</span>
            </span>
          </template>
          <span v-if="parsedRoutingBasis.thresholdNote" class="basis-chip basis-chip-rule">
            {{ parsedRoutingBasis.thresholdNote }}
          </span>
        </template>
        <template v-else>
          <span class="basis-raw-text">{{ routingPreview.routingReason }}</span>
        </template>
        <span v-if="routingPreview.triggerCondition" class="basis-chip basis-chip-trigger">
          触发规则：{{ routingPreview.triggerCondition }}
        </span>
      </div>

      <!-- 实时分支流向指示与沙盘预览切换 (仅排他网关显示) -->
      <div v-if="routingPreview.isGateway" class="basis-right-controls">
        <div
          class="active-route-pill"
          :class="isGatewayHighRiskActive ? 'route-pill-high' : 'route-pill-normal'"
        >
          <span
            class="route-pulse-dot"
            :style="{ background: isGatewayHighRiskActive ? '#dc2626' : '#2563eb' }"
          />
          <span>
            当前实时流向：{{
              isGatewayHighRiskActive
                ? '左分支 · 核心DBA安全复核 (高危)'
                : '右分支 · 业务开发组长初审 (常规)'
            }}
          </span>
        </div>
        <div class="branch-preview-switcher" title="点击可切换查看不同分支命中时的节点流转状态">
          <button
            type="button"
            class="sw-btn"
            :class="{ active: gatewayPreviewMode === 'auto' }"
            @click="emit('update:gatewayPreviewMode', 'auto')"
          >
            自动跟随
          </button>
          <button
            type="button"
            class="sw-btn sw-normal"
            :class="{ active: gatewayPreviewMode === 'normal' }"
            @click="emit('update:gatewayPreviewMode', 'normal')"
          >
            常规流
          </button>
          <button
            type="button"
            class="sw-btn sw-high"
            :class="{ active: gatewayPreviewMode === 'high' }"
            @click="emit('update:gatewayPreviewMode', 'high')"
          >
            高危流
          </button>
        </div>
      </div>
    </div>

    <!-- 模式 A：BPMN 2.0 分支图形可视化看板 (5 阶段全景高清流转图) -->
    <div v-if="routingPreview.isGateway" v-show="!collapsed" class="bpmn-flow-visual-box">
      <div class="bpmn-stage-header-track">
        <div class="stage-col-head"><span class="stage-step-num">01</span> 变更发起</div>
        <div />
        <div class="stage-col-head"><span class="stage-step-num">02</span> 智能排他网关</div>
        <div />
        <div class="stage-col-head"><span class="stage-step-num">03</span> 条件分支审批 (二选一路由)</div>
        <div />
        <div class="stage-col-head"><span class="stage-step-num">04</span> 引擎事务执行</div>
        <div />
        <div class="stage-col-head"><span class="stage-step-num">05</span> 完结归档</div>
      </div>

      <div class="bpmn-stage-grid">
        <!-- 阶段 01：起点 -->
        <div class="bpmn-node-pill bpmn-start-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle start-circle" />
            <span class="bpmn-label">提交变更申请</span>
          </div>
          <span class="pill-sub-text">工单创建与预检触发</span>
        </div>

        <!-- 连线 1 -->
        <div class="bpmn-svg-arrow-wrap">
          <svg class="bpmn-flow-svg-line" width="44" height="36" viewBox="0 0 44 36">
            <line x1="2" y1="18" x2="34" y2="18" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
            <polygon points="33,13 42,18 33,23" fill="#10b981" />
          </svg>
        </div>

        <!-- 阶段 02：排他条件网关 -->
        <div class="bpmn-gateway-card">
          <div class="bpmn-gateway-diamond">
            <span class="diamond-x">✕</span>
          </div>
          <div class="gw-card-title">条件排他网关</div>
          <code class="gw-spel-pill">{{ routingPreview.spelExpression || '#{affectRows > 1000 || hasDdl == true}' }}</code>
        </div>

        <!-- 分叉导向 SVG 连线 -->
        <div class="bpmn-branch-fork-svg-wrap">
          <svg class="bpmn-fork-svg" width="68" height="158" viewBox="0 0 68 158">
            <path
              d="M 2 79 C 30 79, 28 34, 58 34"
              fill="none"
              :stroke="isGatewayHighRiskActive ? '#dc2626' : '#cbd5e1'"
              :stroke-width="isGatewayHighRiskActive ? 3 : 2"
              :class="isGatewayHighRiskActive ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon
              points="56,29 66,34 56,39"
              :fill="isGatewayHighRiskActive ? '#dc2626' : '#94a3b8'"
            />
            <rect
              x="10"
              y="18"
              width="36"
              height="15"
              rx="4"
              :fill="isGatewayHighRiskActive ? '#dc2626' : '#fee2e2'"
              :stroke="isGatewayHighRiskActive ? '#dc2626' : '#fca5a5'"
              stroke-width="1"
            />
            <text
              x="28"
              y="28.5"
              font-size="9"
              font-weight="800"
              :fill="isGatewayHighRiskActive ? '#ffffff' : '#dc2626'"
              text-anchor="middle"
            >
              TRUE
            </text>

            <path
              d="M 2 79 C 30 79, 28 124, 58 124"
              fill="none"
              :stroke="!isGatewayHighRiskActive ? '#2563eb' : '#cbd5e1'"
              :stroke-width="!isGatewayHighRiskActive ? 3 : 2"
              :class="!isGatewayHighRiskActive ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon
              points="56,119 66,124 56,129"
              :fill="!isGatewayHighRiskActive ? '#2563eb' : '#94a3b8'"
            />
            <rect
              x="9"
              y="124"
              width="38"
              height="15"
              rx="4"
              :fill="!isGatewayHighRiskActive ? '#2563eb' : '#dbeafe'"
              :stroke="!isGatewayHighRiskActive ? '#2563eb' : '#93c5fd'"
              stroke-width="1"
            />
            <text
              x="28"
              y="134.5"
              font-size="9"
              font-weight="800"
              :fill="!isGatewayHighRiskActive ? '#ffffff' : '#1d4ed8'"
              text-anchor="middle"
            >
              FALSE
            </text>
          </svg>
        </div>

        <!-- 阶段 03：上下双分支任务卡片 -->
        <div class="bpmn-branches-col">
          <div
            class="bpmn-branch-card branch-card-high"
            :class="isGatewayHighRiskActive ? 'is-active-high' : 'is-standby-branch'"
          >
            <div class="branch-card-topbar">
              <span class="branch-tag-label high-label">
                左分支 (高危): <code>{{ routingPreview.spelExpression || '#{affectRows > 1000 || hasDdl == true}' }}</code>
              </span>
              <span
                class="branch-hit-badge"
                :class="isGatewayHighRiskActive ? 'badge-hit-high' : 'badge-standby'"
              >
                {{ isGatewayHighRiskActive ? '当前命中路径' : '候选分支' }}
              </span>
            </div>
            <div class="branch-card-body">
              <div class="task-icon-col icon-box-dba">
                <el-icon :size="18"><UserFilled /></el-icon>
              </div>
              <div class="task-title-col">
                <div class="t-name-row">
                  <span class="t-name">核心DBA安全复核</span>
                  <span class="role-code-chip chip-dba">{{ routingPreview.highRiskRole || 'DBA' }}</span>
                </div>
                <div class="t-role">具备数据库最高执行与否决特权</div>
              </div>
            </div>
          </div>

          <div
            class="bpmn-branch-card branch-card-normal"
            :class="!isGatewayHighRiskActive ? 'is-active-normal' : 'is-standby-branch'"
          >
            <div class="branch-card-topbar">
              <span class="branch-tag-label normal-label">
                右分支 (常规): 默认安全放行流 (行数 ≤ {{ routingPreview.affectRowsThreshold || 1000 }})
              </span>
              <span
                class="branch-hit-badge"
                :class="!isGatewayHighRiskActive ? 'badge-hit-normal' : 'badge-standby'"
              >
                {{ !isGatewayHighRiskActive ? '✓ 当前命中路径' : '候选分支' }}
              </span>
            </div>
            <div class="branch-card-body">
              <div class="task-icon-col icon-box-lead">
                <el-icon :size="18"><User /></el-icon>
              </div>
              <div class="task-title-col">
                <div class="t-name-row">
                  <span class="t-name">业务开发组长初审</span>
                  <span class="role-code-chip chip-lead">{{ routingPreview.lowRiskRole || 'DEV_LEAD' }}</span>
                </div>
                <div class="t-role">业务逻辑与日常常规变更初审</div>
              </div>
            </div>
          </div>
        </div>

        <!-- 汇聚导向 SVG 连线 -->
        <div class="bpmn-branch-join-svg-wrap">
          <svg class="bpmn-join-svg" width="68" height="158" viewBox="0 0 68 158">
            <path
              d="M 2 34 C 34 34, 34 79, 58 79"
              fill="none"
              :stroke="isGatewayHighRiskActive ? '#10b981' : '#cbd5e1'"
              :stroke-width="isGatewayHighRiskActive ? 3 : 2"
              :class="isGatewayHighRiskActive ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <path
              d="M 2 124 C 34 124, 34 79, 58 79"
              fill="none"
              :stroke="!isGatewayHighRiskActive ? '#10b981' : '#cbd5e1'"
              :stroke-width="!isGatewayHighRiskActive ? 3 : 2"
              :class="!isGatewayHighRiskActive ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon points="56,74 66,79 56,84" fill="#10b981" />
          </svg>
        </div>

        <!-- 阶段 04：安全流式执行 -->
        <div class="bpmn-task-card task-service">
          <div class="task-icon-col icon-box-service">
            <el-icon :size="18"><Setting /></el-icon>
          </div>
          <div class="task-title-col">
            <div class="t-name-row">
              <span class="t-name">安全流式执行引擎</span>
            </div>
            <div class="t-role">底层事务控制与自动备份保护</div>
          </div>
        </div>

        <!-- 连线 2 -->
        <div class="bpmn-svg-arrow-wrap">
          <svg class="bpmn-flow-svg-line" width="44" height="36" viewBox="0 0 44 36">
            <line x1="2" y1="18" x2="34" y2="18" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
            <polygon points="33,13 42,18 33,23" fill="#10b981" />
          </svg>
        </div>

        <!-- 阶段 05：归档完成 -->
        <div class="bpmn-node-pill bpmn-end-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle end-circle" />
            <span class="bpmn-label">变更完成归档</span>
          </div>
          <span class="pill-sub-text">审计留痕与通知推送</span>
        </div>
      </div>
    </div>

    <!-- 模式 B：顺序多级审批流 / 测试免审直通流 (线性管道) -->
    <div v-else v-show="!collapsed" class="bpmn-flow-visual-box bpmn-pipeline-flow">
      <div class="bpmn-linear-track">
        <div class="bpmn-node-pill bpmn-start-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle start-circle" />
            <span class="bpmn-label">提交变更申请</span>
          </div>
          <span class="pill-sub-text">阶段 01 · 发起</span>
        </div>

        <template v-for="(node, nIdx) in (routingPreview.nodes || []).slice(1)" :key="nIdx">
          <div class="bpmn-svg-arrow-wrap">
            <svg class="bpmn-flow-svg-line" width="40" height="28" viewBox="0 0 40 28">
              <line x1="2" y1="14" x2="30" y2="14" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
              <polygon points="29,9 38,14 29,19" fill="#10b981" />
            </svg>
          </div>

          <div
            class="bpmn-task-card"
            :class="getNodeCardClass(node.role)"
            style="min-width: 170px; padding: 10px 14px;"
          >
            <div class="task-icon-col icon-box-lead">
              <el-icon :size="18"><component :is="getNodeIcon(node.role)" /></el-icon>
            </div>
            <div class="task-title-col">
              <div class="t-name-row">
                <span class="t-name">{{ node.nodeName }}</span>
                <span class="role-code-chip chip-lead">STEP 0{{ Number(nIdx) + 2 }}</span>
              </div>
              <div class="t-role">{{ node.approverRole || formatRoleText(node.role) }}</div>
            </div>
          </div>
        </template>

        <div class="bpmn-svg-arrow-wrap">
          <svg class="bpmn-flow-svg-line" width="40" height="28" viewBox="0 0 40 28">
            <line x1="2" y1="14" x2="30" y2="14" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
            <polygon points="29,9 38,14 29,19" fill="#10b981" />
          </svg>
        </div>

        <div class="bpmn-node-pill bpmn-end-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle end-circle" />
            <span class="bpmn-label">变更完成归档</span>
          </div>
          <span class="pill-sub-text">审计留痕归档</span>
        </div>
      </div>
    </div>

    <!-- 影响行数语法提示框 -->
    <div v-show="!collapsed" class="syntax-tip-card">
      <div class="tip-header">
        <el-icon><InfoFilled /></el-icon>
        <span>DML 影响行数注解说明</span>
      </div>
      <div class="tip-body">
        在每条 DML 语句上方书写 <code>-- 1</code> 或 <code>-- 影响行数: 1</code>，系统将在目标库事务中自动校验影响行数是否严格一致，杜绝多删漏更风险！
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import {
  InfoFilled,
  Lock,
  Operation,
  Setting,
  Share,
  User,
  UserFilled
} from '@element-plus/icons-vue'

const props = withDefaults(
  defineProps<{
    routingPreview: any
    gatewayPreviewMode: 'auto' | 'normal' | 'high'
    isGatewayHighRiskActive: boolean
    collapsed: boolean
    isDryRunEnforced?: boolean
  }>(),
  {
    isDryRunEnforced: undefined
  }
)

const emit = defineEmits<{
  (e: 'update:gatewayPreviewMode', value: 'auto' | 'normal' | 'high'): void
  (e: 'update:collapsed', value: boolean): void
}>()

const effectiveDryRunEnforced = computed(() => {
  if (props.isDryRunEnforced !== undefined) return props.isDryRunEnforced
  return props.routingPreview?.enforceDryRun !== false
})

const parsedRoutingBasis = computed(() => {
  const raw = String(props.routingPreview?.routingReason || '')
  const rgMatch = raw.match(/资源组【([^】]+)】/)
  const ctMatch = raw.match(/变更类型【([^】]+)】/)
  if (!rgMatch && !ctMatch) {
    return {
      structured: false,
      resourceGroup: '',
      changeType: '',
      tags: [] as string[],
      thresholdNote: ''
    }
  }
  let tags: string[] = []
  const tagArrMatch = raw.match(/实例标签(\[[^\]]+\])/)
  if (tagArrMatch) {
    try {
      const parsed = JSON.parse(tagArrMatch[1])
      if (Array.isArray(parsed)) {
        tags = parsed.map(x => String(x))
      }
    } catch {
      tags = tagArrMatch[1]
        .replace(/[\[\]"']/g, '')
        .split(',')
        .map(s => s.trim())
        .filter(Boolean)
    }
  }
  const noteMatch = raw.match(/[（(]([^）)]*阈值[^）)]*)[）)]/)
  return {
    structured: true,
    resourceGroup: rgMatch ? rgMatch[1] : '默认资源组',
    changeType: ctMatch ? ctMatch[1] : 'SQL_AUDIT',
    tags,
    thresholdNote: noteMatch ? noteMatch[1] : ''
  }
})

const getNodeCardClass = (role?: string) => {
  if (!role) return 'task-lead'
  const r = role.toUpperCase()
  if (r.includes('SYSTEM') || r.includes('AUTO') || r.includes('预检') || r.includes('直通')) {
    return 'task-lead'
  }
  if (r.includes('DBA') || r.includes('ADMIN')) return 'task-dba'
  if (r.includes('SERVICE') || r.includes('EXEC')) return 'task-service'
  return 'task-lead'
}

const getNodeIcon = (role?: string) => {
  if (!role) return User
  const r = role.toUpperCase()
  if (r.includes('SYSTEM') || r.includes('AUTO') || r.includes('预检') || r.includes('直通')) {
    return Operation
  }
  if (r.includes('DBA') || r.includes('ADMIN')) return UserFilled
  if (r.includes('SERVICE') || r.includes('EXEC')) return Setting
  if (r.includes('AUDITOR') || r.includes('SECURITY')) return Lock
  return User
}

const formatRoleText = (role?: string) => {
  if (!role) return '审批人'
  const map: Record<string, string> = {
    DEV_LEAD: '业务开发组长',
    DBA: '核心数据库管理员',
    ADMIN: '系统管理员终审',
    AUDITOR: '安全合规审计员',
    OPS: '业务系统运维',
    SECURITY: '数据安全官',
    SYSTEM: '系统预检引擎 (自动)',
    SERVICE: '安全流式执行引擎'
  }
  return map[role.toUpperCase()] || role
}
</script>

<style scoped>
.routing-preview-card {
  margin-top: 10px;
  background: var(--c-surface);
  border: 1px solid var(--c-border-strong);
  border-top: 3px solid var(--c-accent);
  border-radius: 12px;
  padding: 12px 16px;
  width: 100%;
  max-width: 100%;
  min-width: 0;
  box-sizing: border-box;
  overflow: hidden;
  box-shadow: var(--shadow-sm);
}

.routing-preview-card.is-pinned-flow {
  border-top-color: var(--c-warning);
  background: var(--c-warning-soft);
}

.routing-card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding-bottom: 10px;
  border-bottom: 1px dashed var(--c-border);
}

.preview-header-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.preview-icon-badge {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  color: var(--c-accent);
  display: flex;
  align-items: center;
  justify-content: center;
}

.preview-icon-badge.is-pinned {
  background: var(--c-warning-soft);
  border-color: var(--c-warning-border);
  color: var(--c-warning);
}

.preview-title {
  font-weight: 600;
  font-size: 13.5px;
  color: var(--c-text-2);
}

.preview-title b {
  font-weight: 800;
  color: var(--c-text);
}

.preview-header-right-tags {
  display: flex;
  gap: 6px;
  align-items: center;
  flex-wrap: wrap;
}

.bpmn-top-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 9px;
  border-radius: 6px;
  font-size: 11.5px;
  font-weight: 600;
}

.bpmn-top-pill.pill-danger {
  background: var(--c-danger-soft);
  border: 1px solid var(--c-danger-border);
  color: var(--c-danger);
}

.bpmn-top-pill.pill-success {
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
  color: var(--c-success);
}

.bpmn-top-pill.pill-spel {
  background: var(--c-warning-soft);
  border: 1px solid var(--c-warning-border);
  color: var(--c-warning);
  font-family: var(--fwpt-font-mono, Consolas, monospace);
}

.bpmn-top-pill.pill-smart {
  background: var(--c-success);
  color: #ffffff;
  box-shadow: var(--shadow-sm);
}

.bpmn-top-pill.pill-pinned {
  background: var(--c-warning);
  color: #ffffff;
}

.decision-basis-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 8px 12px;
  margin: 10px 0 12px 0;
  font-size: 12px;
}

.basis-left-items {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.basis-main-label {
  font-weight: 700;
  color: var(--c-text);
}

.basis-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border-strong);
  border-radius: 5px;
  padding: 2px 7px;
  color: var(--c-text-2);
  font-size: 11.5px;
}

.basis-chip b {
  color: var(--c-text);
  font-weight: 700;
}

.basis-mini-tag {
  background: var(--c-accent-soft);
  color: var(--c-accent);
  border: 1px solid var(--c-accent-border);
  border-radius: 4px;
  padding: 0 5px;
  font-size: 10.5px;
  font-weight: 600;
}

.basis-chip-rule {
  background: var(--c-warning-soft);
  border-color: var(--c-warning-border);
  color: var(--c-warning-strong);
}

.basis-chip-trigger {
  background: var(--c-subtle);
  border-color: var(--c-border-strong);
  color: var(--c-text-2);
}

.basis-plus {
  color: var(--c-text-4);
  font-weight: 700;
}

.basis-raw-text {
  color: var(--c-text-2);
  font-weight: 500;
}

.basis-right-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.active-route-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 700;
}

.route-pill-normal {
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  color: var(--c-accent-hover);
}

.route-pill-high {
  background: var(--c-danger-soft);
  border: 1px solid var(--c-danger-border);
  color: var(--c-danger-strong);
}

.route-pulse-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  display: inline-block;
  animation: routePulseGlow 1.6s infinite;
}

@keyframes routePulseGlow {
  0%,
  100% {
    transform: scale(1);
    opacity: 1;
  }
  50% {
    transform: scale(1.35);
    opacity: 0.55;
  }
}

.branch-preview-switcher {
  display: inline-flex;
  background: var(--c-border);
  padding: 2px;
  border-radius: 6px;
  gap: 2px;
}

.sw-btn {
  border: none;
  background: transparent;
  color: var(--c-text-2);
  font-size: 11px;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.sw-btn:hover {
  color: var(--c-text);
}

.sw-btn.active {
  background: var(--c-surface);
  color: var(--c-text);
  box-shadow: var(--shadow-sm);
}

.sw-btn.sw-normal.active {
  background: var(--c-accent);
  color: #ffffff;
}

.sw-btn.sw-high.active {
  background: var(--c-danger);
  color: #ffffff;
}

.bpmn-flow-visual-box {
  display: block;
  width: 100%;
  max-width: 100%;
  min-width: 0;
  box-sizing: border-box;
  background:
    radial-gradient(var(--c-border-strong) 1px, transparent 1px),
    linear-gradient(180deg, #f8fafc 0%, #f1f5f9 100%);
  background-size: 16px 16px, 100% 100%;
  padding: 12px 16px 16px 16px;
  border-radius: 10px;
  border: 1px solid var(--c-border-strong);
  overflow-x: auto;
  box-shadow: inset 0 1px 2px rgba(255, 255, 255, 0.8), 0 2px 6px rgba(0, 0, 0, 0.03);
}

.bpmn-stage-header-track {
  display: grid;
  grid-template-columns:
    minmax(115px, 1fr) 36px minmax(145px, 1.2fr) 56px minmax(260px, 2.2fr) 56px
    minmax(150px, 1.2fr) 36px minmax(115px, 1fr);
  align-items: center;
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid rgba(203, 213, 225, 0.75);
  min-width: 920px;
}

.stage-col-head {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  font-size: 11px;
  font-weight: 700;
  color: var(--c-text-2);
}

.stage-step-num {
  background: var(--c-accent);
  color: #ffffff;
  border-radius: 4px;
  padding: 1px 5px;
  font-size: 10px;
  font-family: monospace;
  font-weight: 800;
}

.bpmn-stage-grid {
  display: grid;
  grid-template-columns:
    minmax(115px, 1fr) 36px minmax(145px, 1.2fr) 56px minmax(260px, 2.2fr) 56px
    minmax(150px, 1.2fr) 36px minmax(115px, 1fr);
  align-items: center;
  min-width: 920px;
}

.bpmn-linear-track {
  display: flex;
  align-items: center;
  flex-wrap: nowrap;
  gap: 6px;
  padding: 4px 2px;
}

.bpmn-node-pill {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  padding: 10px 12px;
  border-radius: 12px;
  font-size: 13px;
  font-weight: 700;
  white-space: nowrap;
  flex-shrink: 0;
  box-shadow: var(--shadow-sm);
}

.pill-main-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pill-sub-text {
  font-size: 10px;
  color: var(--c-text-3);
  font-weight: 500;
}

.bpmn-start-pill {
  background: var(--c-success-soft);
  border: 2px solid var(--c-success);
  color: var(--c-success-strong);
}

.bpmn-end-pill {
  background: var(--c-surface);
  border: 2px solid var(--c-ink-bg-2);
  color: var(--c-text);
}

.bpmn-circle {
  width: 12px;
  height: 12px;
  border-radius: 50%;
}

.start-circle {
  background: var(--c-success);
  border: 2px solid var(--c-success);
}

.end-circle {
  background: var(--c-ink-bg);
  border: 3px solid var(--c-text-3);
}

.bpmn-svg-arrow-wrap,
.bpmn-branch-fork-svg-wrap,
.bpmn-branch-join-svg-wrap {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.bpmn-gateway-card {
  display: flex;
  flex-direction: column;
  align-items: center;
  background: var(--c-surface);
  border: 1.5px solid var(--c-warning);
  border-radius: 10px;
  padding: 9px 8px;
  box-shadow: var(--shadow-sm);
}

.bpmn-gateway-diamond {
  width: 34px;
  height: 34px;
  border: 2px solid var(--c-warning);
  border-radius: 6px;
  background: var(--c-warning-soft);
  transform: rotate(45deg);
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 7px;
  transition: transform 0.2s ease;
}

.bpmn-gateway-diamond:hover {
  transform: rotate(45deg) scale(1.06);
}

.diamond-x {
  transform: rotate(-45deg);
  font-weight: 900;
  font-size: 15px;
  color: var(--c-warning-strong);
}

.gw-card-title {
  font-size: 11.5px;
  font-weight: 800;
  color: var(--c-text);
  margin-bottom: 3px;
}

.gw-spel-pill {
  color: var(--c-warning);
  font-family: var(--fwpt-font-mono, Consolas, monospace);
  font-size: 10px;
  background: var(--c-warning-soft);
  border: 1px solid var(--c-warning-border);
  padding: 2px 5px;
  border-radius: 4px;
  text-align: center;
  line-height: 1.3;
  word-break: break-all;
}

.bpmn-branches-col {
  display: flex;
  flex-direction: column;
  gap: 10px;
  flex-shrink: 0;
}

.bpmn-branch-card {
  border-radius: 10px;
  padding: 8px 11px;
  background: var(--c-surface);
  border: 2px solid var(--c-border-strong);
  display: flex;
  flex-direction: column;
  gap: 5px;
  transition: all 0.25s ease;
}

.branch-card-high {
  border-color: var(--c-danger-border);
  background: var(--c-danger-soft);
}

.branch-card-normal {
  border-color: var(--c-accent-border);
  background: var(--c-accent-soft);
}

.bpmn-branch-card.is-active-high {
  border-color: var(--c-danger);
  background: var(--c-danger-soft);
  box-shadow: var(--shadow-sm);
}

.bpmn-branch-card.is-active-normal {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
  box-shadow: var(--shadow-sm);
}

.bpmn-branch-card.is-standby-branch {
  opacity: 0.72;
  filter: saturate(0.75);
}

.branch-card-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}

.branch-tag-label {
  font-size: 10.5px;
  font-weight: 700;
  line-height: 1.2;
}

.branch-tag-label code {
  font-family: var(--fwpt-font-mono, Consolas, monospace);
  font-size: 10px;
}

.high-label {
  color: var(--c-danger);
}

.normal-label {
  color: var(--c-accent);
}

.branch-hit-badge {
  font-size: 10px;
  font-weight: 800;
  padding: 1px 6px;
  border-radius: 999px;
  white-space: nowrap;
  flex-shrink: 0;
}

.badge-hit-high {
  background: var(--c-danger);
  color: #ffffff;
}

.badge-hit-normal {
  background: var(--c-accent);
  color: #ffffff;
}

.badge-standby {
  background: var(--c-border);
  color: var(--c-text-3);
}

.branch-card-body {
  display: flex;
  align-items: center;
  gap: 9px;
}

.bpmn-task-card {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 2px solid var(--c-border-strong);
  background: var(--c-surface);
  box-shadow: var(--shadow-sm);
  transition: transform 0.2s ease, box-shadow 0.2s ease;
}

.bpmn-task-card:hover {
  transform: translateY(-1px);
}

.task-dba {
  border-color: var(--c-danger);
  background: var(--c-danger-soft);
}

.task-lead {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
}

.task-service {
  border-color: var(--c-success);
  background: var(--c-success-soft);
}

.task-icon-col {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.icon-box-dba {
  background: var(--c-danger-soft);
  border: 1px solid var(--c-danger-border);
}

.icon-box-lead {
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
}

.icon-box-service {
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
}

.task-title-col {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.t-name-row {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.t-name {
  font-size: 12.5px;
  font-weight: 800;
  color: var(--c-text);
}

.role-code-chip {
  font-size: 10px;
  font-family: monospace;
  font-weight: 700;
  padding: 0 5px;
  border-radius: 4px;
}

.chip-dba {
  background: var(--c-danger-soft);
  color: var(--c-danger-strong);
}

.chip-lead {
  background: var(--c-accent-soft);
  color: var(--c-accent-hover);
}

.t-role {
  font-size: 11px;
  color: var(--c-text-3);
}

.bpmn-flow-dash-anim {
  stroke-dasharray: 6 4;
  animation: bpmnFlowDash 1s linear infinite;
}

@keyframes bpmnFlowDash {
  to {
    stroke-dashoffset: -20;
  }
}

.syntax-tip-card {
  margin-top: 12px;
  background: var(--c-accent-soft);
  border-left: 4px solid var(--c-accent);
  border-radius: 4px;
  padding: 12px 14px;
}

.syntax-tip-card .tip-header {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
  color: var(--c-accent);
  font-size: 13px;
  margin-bottom: 6px;
}

.syntax-tip-card .tip-body {
  font-size: 12px;
  color: var(--c-text-2);
  line-height: 1.6;
}

.syntax-tip-card code {
  background: var(--c-accent-border);
  padding: 1px 5px;
  border-radius: 3px;
  color: var(--c-warning);
  font-weight: bold;
}
</style>
