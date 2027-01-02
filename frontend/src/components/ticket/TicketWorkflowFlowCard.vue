<template>
  <el-card shadow="never" class="workflow-card">
    <template #header>
      <div class="card-header-flex">
        <div class="header-title-group">
          <el-icon class="title-icon"><Connection /></el-icon>
          <span class="title-text">审批流转与执行进度</span>
          <el-tag
            :type="ticketDetail?.workflowTemplateInfo?.isPinned ? 'warning' : 'info'"
            effect="plain"
            size="small"
            style="margin-left: 8px;"
          >
            {{ ticketDetail?.workflowTemplateInfo?.isPinned ? '专属固定审批流：' : '流程模板：' }}{{ ticketDetail?.workflowTemplateInfo?.templateName || ticketDetail?.ticket?.workflowTemplateName || '标准生产 SQL 变更审批流' }}
          </el-tag>
        </div>

        <div class="header-tag-group">
          <el-button
            v-if="['AUDITING', 'SUBMITTED', 'PENDING_APPROVAL'].includes(ticketDetail?.ticket?.status)"
            size="small"
            type="danger"
            :icon="Bell"
            :loading="urgeLoading"
            :disabled="urgeCooldown > 0"
            @click="emit('open-urge')"
          >
            {{ urgeCooldown > 0 ? `已催办 (${urgeCooldown}s)` : '加急催办' }}
          </el-button>

          <el-button
            size="small"
            :icon="Refresh"
            :loading="refreshLoading"
            @click="emit('manual-refresh')"
          >
            刷新状态
          </el-button>
        </div>
      </div>
    </template>

    <!-- 实时审批阶段流转追踪条 -->
    <div
      v-if="ticketDetail?.approvalStages && ticketDetail.approvalStages.length > 0"
      style="margin-bottom: 14px; padding: 12px 14px; border: 1px solid var(--c-border); border-radius: 8px; background: var(--c-muted-bg);"
    >
      <div style="font-size: 12.5px; font-weight: 700; color: var(--c-text-2); margin-bottom: 10px; display: flex; justify-content: space-between; align-items: center;">
        <span>实时审批阶段流转（由审批流模板配置驱动 · 共 {{ ticketDetail.approvalStages.length }} 级）</span>
        <span style="font-weight: 400; color: var(--c-text-3);">支持或签 / 会签 / 指定人 / 资源组负责人 / SLA 超时升级</span>
      </div>
      <div style="display: flex; gap: 10px; flex-wrap: wrap;">
        <div
          v-for="st in ticketDetail.approvalStages"
          :key="st.id || st.stageOrder"
          style="flex: 1; min-width: 200px; padding: 10px 12px; border-radius: 6px; background: var(--c-surface); border: 1px solid var(--c-border);"
          :style="st.status === 'ACTIVE' ? 'border-color: var(--c-accent); box-shadow: 0 0 0 1px var(--c-accent);' : (st.status === 'ESCALATED' ? 'border-color: var(--c-danger);' : '')"
        >
          <div style="display: flex; justify-content: space-between; align-items: center; gap: 6px;">
            <span style="font-weight: 700; font-size: 13px; color: var(--c-text);">{{ st.stageOrder }}. {{ st.stageName }}</span>
            <el-tag
              size="small"
              :type="st.status === 'APPROVED' || st.status === 'AUTO_PASSED' ? 'success' : (st.status === 'ACTIVE' ? 'primary' : (st.status === 'ESCALATED' || st.status === 'REJECTED' ? 'danger' : 'info'))"
              effect="dark"
            >
              {{ formatStageStatusLabel(st.status) }}
            </el-tag>
          </div>
          <div style="font-size: 12px; color: var(--c-text-3); margin-top: 6px; display: flex; gap: 6px; flex-wrap: wrap;">
            <el-tag size="small" effect="plain">{{ st.approvalMode === 'COUNTERSIGN' ? '会签 (全票)' : (st.approvalMode === 'SEQUENTIAL' ? '顺签' : '或签 (任一)') }}</el-tag>
            <el-tag size="small" type="info" effect="plain">{{ formatStageApproverScope(st) }}</el-tag>
            <el-tag v-if="st.timeoutMinutes > 0" size="small" type="warning" effect="plain">SLA {{ st.timeoutMinutes }}分</el-tag>
          </div>
          <div v-if="parseStageList(st.approvedBy).length > 0" style="font-size: 11.5px; color: var(--c-success); margin-top: 6px;">
            已同意：{{ parseStageList(st.approvedBy).join('、') }}
          </div>
        </div>
      </div>
    </div>

    <!-- 智能排他网关判定横幅 -->
    <slot name="risk-strip" />

    <!-- 视图呈现切换栏与当前审批人快速指示 -->
    <div class="view-switch-row" style="display: flex; justify-content: space-between; align-items: center; margin: 12px 0 16px 0; padding: 0 4px; flex-wrap: wrap; gap: 8px;">
      <div style="display: flex; align-items: center; gap: 8px;">
        <span style="font-size: 13px; font-weight: 600; color: var(--c-text-2);">流转呈现模式：</span>
        <el-radio-group :model-value="flowDisplayMode" size="small" @update:model-value="handleDisplayModeChange">
          <el-radio-button value="bpmn">BPMN 2.0 拓扑全景图 (推荐)</el-radio-button>
          <el-radio-button value="timeline">Flowable 时间线视图</el-radio-button>
          <el-radio-button value="pipeline">管道节点视图</el-radio-button>
        </el-radio-group>
      </div>
      <div v-if="activeNodeInfo" style="display: flex; align-items: center; gap: 6px;">
        <el-tag type="danger" effect="dark" size="small" style="font-weight: 700;">
          当前停留节点：{{ activeNodeInfo.nodeName }}
        </el-tag>
        <el-tag type="warning" effect="plain" size="small" v-if="activeNodeInfo.eligibleApprovers && activeNodeInfo.eligibleApprovers.length > 0">
          责任审批人：{{ activeNodeInfo.eligibleApprovers.join('、') }}
        </el-tag>
      </div>
    </div>

    <!-- 模式 1: BPMN 2.0 5 阶段智能条件分支流转全景图 -->
    <div v-if="flowDisplayMode === 'bpmn'" class="bpmn-flow-visual-box" style="margin-bottom: 14px;">
      <div class="bpmn-stage-header-track">
        <div class="stage-col-head"><span class="stage-step-num">01</span> 变更发起</div>
        <div></div>
        <div class="stage-col-head"><span class="stage-step-num">02</span> 智能排他网关</div>
        <div></div>
        <div class="stage-col-head"><span class="stage-step-num">03</span> 条件分支审批 (二选一路由)</div>
        <div></div>
        <div class="stage-col-head"><span class="stage-step-num">04</span> 引擎事务执行</div>
        <div></div>
        <div class="stage-col-head"><span class="stage-step-num">05</span> 完结归档</div>
      </div>

      <div class="bpmn-stage-grid">
        <div class="bpmn-node-pill bpmn-start-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle start-circle"></div>
            <span class="bpmn-label">提交变更申请</span>
          </div>
          <span class="pill-sub-text">已发起 ({{ cleanApplicantName(ticketDetail?.ticket?.applicantName || ticketDetail?.ticket?.applicantIdCard) }})</span>
        </div>

        <div class="bpmn-svg-arrow-wrap">
          <svg class="bpmn-flow-svg-line" width="44" height="36" viewBox="0 0 44 36">
            <line x1="2" y1="18" x2="34" y2="18" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
            <polygon points="33,13 42,18 33,23" fill="#10b981" />
          </svg>
        </div>

        <div class="bpmn-gateway-card">
          <div class="bpmn-gateway-diamond">
            <span class="diamond-x">✕</span>
          </div>
          <div class="gw-card-title">SpEL 排他网关</div>
          <code class="gw-spel-pill">{{ ticketDetail?.gatewayDecision?.spelExpression || '#{affectRows > 1000 || hasDdl == true}' }}</code>
        </div>

        <div class="bpmn-branch-fork-svg-wrap">
          <svg class="bpmn-fork-svg" width="68" height="158" viewBox="0 0 68 158">
            <path
              d="M 2 79 C 30 79, 28 34, 58 34"
              fill="none"
              :stroke="isDetailHighRiskRoute ? '#dc2626' : '#cbd5e1'"
              :stroke-width="isDetailHighRiskRoute ? 3 : 2"
              :class="isDetailHighRiskRoute ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon points="56,29 66,34 56,39" :fill="isDetailHighRiskRoute ? '#dc2626' : '#94a3b8'" />
            <rect x="10" y="18" width="36" height="15" rx="4" :fill="isDetailHighRiskRoute ? '#dc2626' : '#fee2e2'" :stroke="isDetailHighRiskRoute ? '#dc2626' : '#fca5a5'" stroke-width="1" />
            <text x="28" y="28.5" font-size="9" font-weight="800" :fill="isDetailHighRiskRoute ? '#ffffff' : '#dc2626'" text-anchor="middle">TRUE</text>

            <path
              d="M 2 79 C 30 79, 28 124, 58 124"
              fill="none"
              :stroke="!isDetailHighRiskRoute ? '#2563eb' : '#cbd5e1'"
              :stroke-width="!isDetailHighRiskRoute ? 3 : 2"
              :class="!isDetailHighRiskRoute ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon points="56,119 66,124 56,129" :fill="!isDetailHighRiskRoute ? '#2563eb' : '#94a3b8'" />
            <rect x="9" y="124" width="38" height="15" rx="4" :fill="!isDetailHighRiskRoute ? '#2563eb' : '#dbeafe'" :stroke="!isDetailHighRiskRoute ? '#2563eb' : '#93c5fd'" stroke-width="1" />
            <text x="28" y="134.5" font-size="9" font-weight="800" :fill="!isDetailHighRiskRoute ? '#ffffff' : '#1d4ed8'" text-anchor="middle">FALSE</text>
          </svg>
        </div>

        <div class="bpmn-branches-col">
          <div class="bpmn-branch-card branch-card-high" :class="isDetailHighRiskRoute ? 'is-active-high' : 'is-standby-branch'">
            <div class="branch-card-topbar">
              <span class="branch-tag-label high-label">
                左分支 (高危): <code>{{ ticketDetail?.gatewayDecision?.spelExpression || '#{affectRows > 1000 || hasDdl == true}' }}</code>
              </span>
              <span class="branch-hit-badge" :class="isDetailHighRiskRoute ? 'badge-hit-high' : 'badge-standby'">
                {{ isDetailHighRiskRoute ? (ticketDetail?.ticket?.status === 'EXECUTED' ? '已审批通过' : '命中当前分支') : '未触发分支' }}
              </span>
            </div>
            <div class="branch-card-body">
              <div class="task-icon-col icon-box-dba">
                <el-icon :size="18"><UserFilled /></el-icon>
              </div>
              <div class="task-title-col">
                <div class="t-name-row">
                  <span class="t-name">核心DBA安全复核</span>
                  <span class="role-code-chip chip-dba">DBA</span>
                </div>
                <div class="t-role">具备数据库最高执行与否决特权</div>
              </div>
            </div>
          </div>

          <div class="bpmn-branch-card branch-card-normal" :class="!isDetailHighRiskRoute ? 'is-active-normal' : 'is-standby-branch'">
            <div class="branch-card-topbar">
              <span class="branch-tag-label normal-label">
                右分支 (常规): 默认安全放行流 (行数 ≤ {{ ticketDetail?.gatewayDecision?.threshold || 1000 }})
              </span>
              <span class="branch-hit-badge" :class="!isDetailHighRiskRoute ? 'badge-hit-normal' : 'badge-standby'">
                {{ !isDetailHighRiskRoute ? (ticketDetail?.ticket?.status === 'EXECUTED' ? '已审批通过' : '✓ 命中当前分支') : '未触发分支' }}
              </span>
            </div>
            <div class="branch-card-body">
              <div class="task-icon-col icon-box-lead">
                <el-icon :size="18"><User /></el-icon>
              </div>
              <div class="task-title-col">
                <div class="t-name-row">
                  <span class="t-name">业务开发组长初审</span>
                  <span class="role-code-chip chip-lead">DEV_LEAD</span>
                </div>
                <div class="t-role">业务逻辑与日常常规变更初审</div>
              </div>
            </div>
          </div>
        </div>

        <div class="bpmn-branch-join-svg-wrap">
          <svg class="bpmn-join-svg" width="68" height="158" viewBox="0 0 68 158">
            <path
              d="M 2 34 C 34 34, 34 79, 58 79"
              fill="none"
              :stroke="isDetailHighRiskRoute ? '#10b981' : '#cbd5e1'"
              :stroke-width="isDetailHighRiskRoute ? 3 : 2"
              :class="isDetailHighRiskRoute ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <path
              d="M 2 124 C 34 124, 34 79, 58 79"
              fill="none"
              :stroke="!isDetailHighRiskRoute ? '#10b981' : '#cbd5e1'"
              :stroke-width="!isDetailHighRiskRoute ? 3 : 2"
              :class="!isDetailHighRiskRoute ? 'bpmn-flow-dash-anim' : ''"
              stroke-dasharray="5,3"
            />
            <polygon points="56,74 66,79 56,84" fill="#10b981" />
          </svg>
        </div>

        <div class="bpmn-task-card task-service">
          <div class="task-icon-col icon-box-service">
            <el-icon :size="18"><Tools /></el-icon>
          </div>
          <div class="task-title-col">
            <div class="t-name-row">
              <span class="t-name">JDBC安全流式执行</span>
            </div>
            <div class="t-role">
              {{ ticketDetail?.ticket?.status === 'EXECUTED' ? '事务已安全提交' : '底层事务控制与自动备份保护' }}
            </div>
          </div>
        </div>

        <div class="bpmn-svg-arrow-wrap">
          <svg class="bpmn-flow-svg-line" width="44" height="36" viewBox="0 0 44 36">
            <line x1="2" y1="18" x2="34" y2="18" stroke="#10b981" stroke-width="2.5" class="bpmn-flow-dash-anim" />
            <polygon points="33,13 42,18 33,23" fill="#10b981" />
          </svg>
        </div>

        <div class="bpmn-node-pill bpmn-end-pill">
          <div class="pill-main-row">
            <div class="bpmn-circle end-circle"></div>
            <span class="bpmn-label">{{ ticketDetail?.ticket?.status === 'EXECUTED' ? '已闭环归档' : (ticketDetail?.ticket?.status === 'REJECTED' ? '已驳回归档' : '变更完成归档') }}</span>
          </div>
          <span class="pill-sub-text">审计存证与状态闭环</span>
        </div>
      </div>
    </div>

    <!-- 模式 2: Flowable 时间线视图 -->
    <div v-if="flowDisplayMode === 'timeline'" class="flow-timeline-container" style="padding: 16px 20px; background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 8px; margin-bottom: 16px;">
      <el-timeline>
        <el-timeline-item
          v-for="(node, idx) in flowNodes"
          :key="node.nodeKey"
          :type="node.status === 'COMPLETED' ? 'success' : (node.status === 'ACTIVE' ? 'primary' : (node.status === 'REJECTED' ? 'danger' : 'info'))"
          :size="node.status === 'ACTIVE' ? 'large' : 'normal'"
          :timestamp="node.finishTime || (node.status === 'ACTIVE' ? '正在审批中 (当前责任节点)' : '等待前序节点流转')"
          placement="top"
        >
          <el-card shadow="never" class="timeline-node-card" :style="node.status === 'ACTIVE' ? 'border: 2px solid #3b82f6; background: #eff6ff;' : (node.status === 'COMPLETED' ? 'border-left: 4px solid #10b981;' : 'border-left: 4px solid #94a3b8;')">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
              <div style="display: flex; align-items: center; gap: 8px;">
                <span style="font-weight: 700; font-size: 14px; color: var(--c-text);">{{ Number(idx) + 1 }}. {{ node.nodeName }}</span>
                <el-tag size="small" :type="getNodeStatusTagType(node.status)" effect="light">
                  {{ getNodeStatusLabel(node.status) }}
                </el-tag>
                <el-tag v-if="node.status === 'ACTIVE'" size="small" type="danger" effect="dark" style="font-weight: 700;">
                  当前审批节点
                </el-tag>
              </div>
              <span style="font-size: 12px; color: var(--c-text-3); font-family: monospace;">
                Flowable 任务定义: {{ node.nodeKey }}
              </span>
            </div>

            <div style="display: flex; flex-wrap: wrap; gap: 16px; font-size: 13px; margin-top: 6px; color: var(--c-text-2);">
              <div>
                <span style="color: var(--c-text-3);">审批角色：</span>
                <span class="role-badge" :class="getRoleBadgeClass(node.approverRole)">{{ formatStandardRoleText(node.approverRole) }}</span>
              </div>
              <div>
                <span style="color: var(--c-text-3); font-weight: 600;">责任审批人：</span>
                <template v-if="node.eligibleApprovers && node.eligibleApprovers.length > 0">
                  <el-tag
                    v-for="approver in node.eligibleApprovers"
                    :key="approver"
                    size="small"
                    :type="node.status === 'ACTIVE' ? 'danger' : 'primary'"
                    effect="light"
                    style="margin-right: 4px; font-weight: 600;"
                  >
                    {{ approver }}
                  </el-tag>
                </template>
                <span v-else style="color: var(--c-text-4);">系统指定责任人</span>
              </div>
              <div v-if="node.actualApprover">
                <span style="color: var(--c-text-3);">实际操作人：</span>
                <span style="font-weight: 600; color: var(--c-success);">{{ node.actualApprover }}</span>
              </div>
              <div v-if="node.finishTime">
                <span style="color: var(--c-text-3);">完成时间：</span>
                <span style="font-family: monospace;">{{ node.finishTime }}</span>
              </div>
            </div>

            <div v-if="node.comment" style="margin-top: 8px; padding: 6px 10px; background: rgba(0,0,0,0.03); border-radius: 4px; font-size: 12px; color: var(--c-text-2);">
              <b>审批意见：</b>{{ node.comment }}
            </div>

            <div v-if="node.status === 'ACTIVE' && isTicketAuditing" style="margin-top: 10px;">
              <el-button
                size="small"
                type="warning"
                plain
                :loading="urgeLoading"
                :disabled="urgeCooldown > 0"
                @click.stop="emit('open-urge', node)"
              >
                <el-icon style="margin-right: 4px;"><Bell /></el-icon>
                {{ urgeCooldown > 0 ? `已催办 (${urgeCooldown}s)` : '一键催办此节点 (企微/钉钉)' }}
              </el-button>
            </div>
          </el-card>
        </el-timeline-item>
      </el-timeline>
    </div>

    <!-- 模式 3: 管道节点卡片视图 -->
    <div v-if="flowDisplayMode === 'pipeline'" class="flow-pipeline-container">
      <div v-for="(node, idx) in flowNodes" :key="node.nodeKey" class="pipeline-node-wrapper">
        <div class="pipeline-node-card" :class="`node-state-${node.status.toLowerCase()}`">
          <div class="node-head-row">
            <div class="node-badge-circle">
              <el-icon v-if="node.status === 'COMPLETED'"><Check /></el-icon>
              <el-icon v-else-if="node.status === 'ACTIVE'" class="rotating-icon"><Loading /></el-icon>
              <el-icon v-else-if="node.status === 'REJECTED'"><Close /></el-icon>
              <span v-else>{{ Number(idx) + 1 }}</span>
            </div>
            <span class="node-title-text">{{ node.nodeName }}</span>
            <el-tag size="small" :type="getNodeStatusTagType(node.status)" effect="light" class="node-status-pill node-status-inline">
              {{ getNodeStatusLabel(node.status) }}
            </el-tag>
          </div>

          <div class="node-role-row">
            <span class="role-badge" :class="getRoleBadgeClass(node.approverRole)">
              {{ formatStandardRoleText(node.approverRole) }}
            </span>
          </div>

          <div class="node-target-approver">
            <span class="lbl">候选审批人：</span>
            <div class="val-box approvers-tag-wrap">
              <template v-if="node.eligibleApprovers && node.eligibleApprovers.length > 0">
                <el-tag
                  v-for="approver in node.eligibleApprovers"
                  :key="approver"
                  size="small"
                  type="primary"
                  effect="light"
                  class="approver-name-tag"
                >
                  <el-icon style="margin-right: 2px;"><User /></el-icon>{{ approver }}
                </el-tag>
              </template>
              <span v-else class="val-name">系统指定责任人</span>
            </div>
          </div>

          <div v-if="node.status === 'ACTIVE' && isTicketAuditing" class="node-urge-box">
            <el-button
              size="small"
              type="warning"
              plain
              class="urge-btn"
              :loading="urgeLoading"
              :disabled="urgeCooldown > 0"
              @click.stop="emit('open-urge', node)"
            >
              <el-icon style="margin-right: 4px;"><Bell /></el-icon>
              {{ urgeCooldown > 0 ? `已催办 (${urgeCooldown}s)` : '一键催办 (企微/钉钉)' }}
            </el-button>
          </div>

          <div v-if="node.actualApprover || node.comment || node.finishTime" class="node-record-details">
            <div v-if="node.actualApprover" class="detail-row">
              <span class="detail-lbl">操作人：</span>
              <span class="detail-val">{{ node.actualApprover }}</span>
            </div>
            <div v-if="node.finishTime" class="detail-row">
              <span class="detail-lbl">时间：</span>
              <span class="detail-val font-mono">{{ node.finishTime }}</span>
            </div>
            <div v-if="node.comment" class="detail-comment-row">
              <el-icon style="margin-right: 4px;"><ChatLineSquare /></el-icon>
              <span class="comment-text">{{ node.comment }}</span>
            </div>
          </div>
        </div>

        <div v-if="Number(idx) < flowNodes.length - 1" class="pipeline-connector-line-wrapper">
          <div class="pipeline-line"></div>
          <div class="pipeline-arrow">→</div>
        </div>
      </div>

      <div class="pipeline-node-wrapper is-end-wrapper">
        <div class="pipeline-connector-line-wrapper">
          <div class="pipeline-line"></div>
          <div class="pipeline-arrow">→</div>
        </div>
        <div
          class="pipeline-node-card end-node-card"
          :class="ticketDetail?.ticket?.status === 'EXECUTED' ? 'node-state-completed' : (ticketDetail?.ticket?.status === 'REJECTED' ? 'node-state-rejected' : 'node-state-pending')"
        >
          <div class="node-head-row">
            <div class="node-badge-circle">
              <el-icon v-if="ticketDetail?.ticket?.status === 'EXECUTED'"><Check /></el-icon>
              <el-icon v-else-if="ticketDetail?.ticket?.status === 'REJECTED'"><Close /></el-icon>
              <el-icon v-else><Finished /></el-icon>
            </div>
            <span class="node-title-text">{{ ticketDetail?.ticket?.status === 'EXECUTED' ? '变更执行成功归档' : (ticketDetail?.ticket?.status === 'REJECTED' ? '工单已驳回归档' : '等待执行后归档') }}</span>
            <el-tag
              size="small"
              :type="ticketDetail?.ticket?.status === 'EXECUTED' ? 'success' : (ticketDetail?.ticket?.status === 'REJECTED' ? 'danger' : 'info')"
              effect="light"
              class="node-status-inline"
            >
              {{ ticketDetail?.ticket?.status === 'EXECUTED' ? '已归档' : (ticketDetail?.ticket?.status === 'REJECTED' ? '已驳回归档' : '待归档') }}
            </el-tag>
          </div>
          <div class="end-node-desc">
            <span v-if="ticketDetail?.ticket?.status === 'EXECUTED'">全流程已顺利闭环归档</span>
            <span v-else-if="ticketDetail?.ticket?.status === 'REJECTED'">工单已终止流转</span>
            <span v-else>前置审批与执行通过后自动归档</span>
          </div>
        </div>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import {
  Bell,
  ChatLineSquare,
  Check,
  Close,
  Connection,
  Finished,
  Loading,
  Refresh,
  Tools,
  User,
  UserFilled
} from '@element-plus/icons-vue'

defineProps<{
  ticketDetail: any
  flowDisplayMode: 'bpmn' | 'timeline' | 'pipeline'
  flowNodes: any[]
  activeNodeInfo: any
  isDetailHighRiskRoute: boolean
  isTicketAuditing: boolean
  urgeLoading: boolean
  urgeCooldown: number
  refreshLoading: boolean
  cleanApplicantName: (name?: string) => string
  formatStageStatusLabel: (status?: string) => string
  formatStageApproverScope: (st: any) => string
  parseStageList: (raw?: string) => string[]
  getNodeStatusTagType: (status: string) => any
  getNodeStatusLabel: (status: string) => string
  getRoleBadgeClass: (role: string) => string
  formatStandardRoleText: (role: string) => string
}>()

const emit = defineEmits<{
  (e: 'update:flowDisplayMode', mode: 'bpmn' | 'timeline' | 'pipeline'): void
  (e: 'open-urge', node?: any): void
  (e: 'manual-refresh'): void
}>()

const handleDisplayModeChange = (val: string | number | boolean | undefined) => {
  if (val === 'bpmn' || val === 'timeline' || val === 'pipeline') {
    emit('update:flowDisplayMode', val)
  }
}
</script>

<style scoped>
.workflow-card :deep(.el-card__header) { padding: 12px 18px; }
.card-header-flex { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.header-title-group { display: flex; align-items: center; gap: 8px; }
.title-icon { font-size: 18px; color: var(--c-accent); }
.title-text { font-size: 15px; font-weight: 700; color: var(--c-text); }
.bpmn-flow-visual-box {
  display: flex;
  flex-direction: column;
  background: radial-gradient(var(--c-border-strong) 1px, transparent 1px), linear-gradient(180deg, #f8fafc 0%, #f1f5f9 100%);
  background-size: 16px 16px, 100% 100%;
  padding: 12px 16px 16px 16px;
  border-radius: 10px;
  border: 1px solid var(--c-border-strong);
  overflow-x: auto;
  box-shadow: inset 0 1px 2px rgba(255, 255, 255, 0.8), 0 2px 6px rgba(0, 0, 0, 0.03);
}
.bpmn-stage-header-track { display: grid; grid-template-columns: 142px 44px 168px 68px 305px 68px 186px 44px 132px; align-items: center; margin-bottom: 10px; padding-bottom: 8px; border-bottom: 1px solid rgba(203, 213, 225, 0.75); min-width: 1157px; }
.stage-col-head { display: flex; align-items: center; justify-content: center; gap: 5px; font-size: 11px; font-weight: 700; color: var(--c-text-2); }
.stage-step-num { background: var(--c-accent); color: #ffffff; border-radius: 4px; padding: 1px 5px; font-size: 10px; font-family: monospace; font-weight: 800; }
.bpmn-stage-grid { display: grid; grid-template-columns: 142px 44px 168px 68px 305px 68px 186px 44px 132px; align-items: center; min-width: 1157px; }
.bpmn-node-pill { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 3px; padding: 10px 12px; border-radius: 12px; font-size: 13px; font-weight: 700; white-space: nowrap; flex-shrink: 0; box-shadow: var(--shadow-sm); }
.pill-main-row { display: flex; align-items: center; gap: 6px; }
.pill-sub-text { font-size: 10px; color: var(--c-text-3); font-weight: 500; }
.bpmn-start-pill { background: var(--c-success-soft); border: 2px solid var(--c-success); color: var(--c-success-strong); }
.bpmn-end-pill { background: var(--c-surface); border: 2px solid var(--c-ink-bg-2); color: var(--c-text); }
.bpmn-circle { width: 12px; height: 12px; border-radius: 50%; }
.start-circle { background: var(--c-success); border: 2px solid var(--c-success); box-shadow: var(--shadow-sm); }
.end-circle { background: var(--c-ink-bg); border: 3px solid var(--c-text-3); }
.bpmn-svg-arrow-wrap, .bpmn-branch-fork-svg-wrap, .bpmn-branch-join-svg-wrap { display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.bpmn-gateway-card { display: flex; flex-direction: column; align-items: center; background: var(--c-surface); border: 1.5px solid var(--c-warning); border-radius: 10px; padding: 9px 8px; box-shadow: var(--shadow-sm); }
.bpmn-gateway-diamond { width: 34px; height: 34px; border: 2px solid var(--c-warning); border-radius: 6px; background: var(--c-warning-soft); transform: rotate(45deg); display: flex; align-items: center; justify-content: center; margin-bottom: 7px; box-shadow: var(--shadow-sm); }
.diamond-x { transform: rotate(-45deg); font-weight: 900; font-size: 15px; color: var(--c-warning-strong); }
.gw-card-title { font-size: 11.5px; font-weight: 800; color: var(--c-text); margin-bottom: 3px; }
.gw-spel-pill { color: var(--c-warning); font-family: 'JetBrains Mono', Consolas, monospace; font-size: 10px; background: var(--c-warning-soft); border: 1px solid var(--c-warning-border); padding: 2px 5px; border-radius: 4px; text-align: center; line-height: 1.3; word-break: break-all; }
.bpmn-branches-col { display: flex; flex-direction: column; gap: 10px; flex-shrink: 0; }
.bpmn-branch-card { border-radius: 10px; padding: 8px 11px; background: var(--c-surface); border: 2px solid var(--c-border-strong); display: flex; flex-direction: column; gap: 5px; transition: all 0.25s ease; }
.branch-card-high { border-color: var(--c-danger-border); background: var(--c-danger-soft); }
.branch-card-normal { border-color: var(--c-accent-border); background: var(--c-accent-soft); }
.bpmn-branch-card.is-active-high { border-color: var(--c-danger); background: var(--c-danger-soft); box-shadow: var(--shadow-sm); }
.bpmn-branch-card.is-active-normal { border-color: var(--c-accent); background: var(--c-accent-soft); box-shadow: var(--shadow-sm); }
.bpmn-branch-card.is-standby-branch { opacity: 0.72; filter: saturate(0.75); }
.branch-card-topbar { display: flex; align-items: center; justify-content: space-between; gap: 4px; }
.branch-tag-label { font-size: 10.5px; font-weight: 700; line-height: 1.2; }
.branch-tag-label code { font-family: 'JetBrains Mono', Consolas, monospace; font-size: 10px; }
.high-label { color: var(--c-danger); }
.normal-label { color: var(--c-accent); }
.branch-hit-badge { font-size: 10px; font-weight: 800; padding: 1px 6px; border-radius: 999px; white-space: nowrap; flex-shrink: 0; }
.badge-hit-high { background: var(--c-danger); color: #ffffff; }
.badge-hit-normal { background: var(--c-accent); color: #ffffff; }
.badge-standby { background: var(--c-border); color: var(--c-text-3); }
.branch-card-body { display: flex; align-items: center; gap: 9px; }
.bpmn-task-card { display: flex; align-items: center; gap: 9px; padding: 10px 12px; border-radius: 10px; border: 2px solid var(--c-border-strong); background: var(--c-surface); box-shadow: var(--shadow-sm); }
.task-service { border-color: var(--c-success); background: var(--c-success-soft); }
.task-icon-col { width: 30px; height: 30px; border-radius: 8px; display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.icon-box-dba { background: var(--c-danger-soft); border: 1px solid var(--c-danger-border); }
.icon-box-lead { background: var(--c-accent-soft); border: 1px solid var(--c-accent-border); }
.icon-box-service { background: var(--c-success-soft); border: 1px solid var(--c-success-border); }
.task-title-col { display: flex; flex-direction: column; min-width: 0; }
.t-name-row { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.t-name { font-size: 12.5px; font-weight: 800; color: var(--c-text); }
.role-code-chip { font-size: 10px; font-family: monospace; font-weight: 700; padding: 0 5px; border-radius: 4px; }
.chip-dba { background: var(--c-danger-soft); color: var(--c-danger-strong); }
.chip-lead { background: var(--c-accent-soft); color: var(--c-accent-hover); }
.t-role { font-size: 11px; color: var(--c-text-3); }
.bpmn-flow-dash-anim { stroke-dasharray: 6, 4; animation: bpmnFlowDashMove 0.85s linear infinite; }
@keyframes bpmnFlowDashMove { from { stroke-dashoffset: 20; } to { stroke-dashoffset: 0; } }
.flow-pipeline-container { display: flex; align-items: stretch; gap: 8px; overflow-x: auto; padding: 8px 4px 16px 4px; scrollbar-width: thin; }
.pipeline-node-wrapper { display: flex; align-items: center; gap: 8px; flex: 1; min-width: 220px; max-width: 300px; }
.pipeline-node-wrapper.is-end-wrapper { flex: 0.9; min-width: 190px; max-width: 260px; }
.pipeline-node-card { background: var(--c-surface); border: 1px solid var(--c-border); border-radius: 10px; padding: 12px 14px; display: flex; flex-direction: column; gap: 8px; flex: 1; box-shadow: var(--shadow-sm); position: relative; border-left-width: 3px; overflow: hidden; }
.pipeline-node-card.node-state-completed { border-color: var(--c-success-border); border-left-color: var(--c-success); background: var(--c-success-soft); }
.pipeline-node-card.node-state-active { border-color: var(--c-accent); border-left-color: var(--c-accent); background: var(--c-accent-soft); }
.pipeline-node-card.node-state-rejected { border-color: var(--c-danger-border); border-left-color: var(--c-danger); background: var(--c-danger-soft); }
.pipeline-node-card.node-state-pending { border-color: var(--c-border); border-left-color: var(--c-border-strong); background: var(--c-muted-bg); opacity: 0.75; }
.node-head-row { display: flex; align-items: center; gap: 8px; }
.node-status-inline { margin-left: auto; flex-shrink: 0; }
.node-badge-circle { width: 26px; height: 26px; border-radius: 50%; background: var(--c-text-4); color: #ffffff; display: inline-flex; align-items: center; justify-content: center; font-size: 12px; font-weight: 800; flex-shrink: 0; }
.node-state-completed .node-badge-circle { background: var(--c-success); }
.node-state-active .node-badge-circle { background: var(--c-accent); }
.node-state-rejected .node-badge-circle { background: var(--c-danger); }
.node-title-text { font-size: 13px; font-weight: 700; color: var(--c-text); line-height: 1.3; flex: 1; min-width: 0; }
.node-role-row { display: flex; align-items: center; }
.role-badge { font-size: 11px; font-weight: 600; padding: 2px 8px; border-radius: 4px; }
.role-dev { background: var(--c-subtle); color: var(--c-text-2); border: 1px solid var(--c-border-strong); }
.role-lead { background: var(--c-accent-soft); color: var(--c-accent-hover); border: 1px solid var(--c-accent-border); }
.role-dba { background: var(--c-warning-soft); color: var(--c-warning); border: 1px solid var(--c-warning-border); }
.role-auditor { background: var(--c-success-soft); color: var(--c-success); border: 1px solid var(--c-success-border); }
.role-admin { background: var(--c-danger-soft); color: var(--c-danger-strong); border: 1px solid var(--c-danger-border); }
.role-engine { background: var(--c-muted-bg); color: var(--c-success); border: 1px solid var(--c-success-border); }
.node-target-approver { display: flex; flex-direction: column; gap: 2px; background: rgba(248, 250, 252, 0.8); border: 1px solid var(--c-border); border-radius: 6px; padding: 5px 9px; }
.node-target-approver .lbl { font-size: 10px; color: var(--c-text-3); font-weight: 600; }
.node-target-approver .val-box { display: flex; align-items: center; flex: 1; }
.approvers-tag-wrap { display: flex; flex-wrap: wrap; gap: 4px; }
.approver-name-tag { font-size: 11.5px; font-weight: 600; border-radius: 4px; }
.node-urge-box { margin-top: 4px; display: flex; }
.urge-btn { font-size: 11.5px; font-weight: 600; border-radius: 4px; padding: 4px 10px; }
.node-target-approver .val-name { font-size: 12.5px; font-weight: 700; color: var(--c-text); }
.node-record-details { display: flex; flex-direction: column; gap: 4px; padding-top: 6px; border-top: 1px dashed var(--c-border); font-size: 11px; }
.detail-row { display: flex; justify-content: space-between; color: var(--c-text-2); }
.detail-lbl { color: var(--c-text-4); }
.detail-val { font-weight: 600; }
.detail-comment-row { display: flex; align-items: flex-start; background: var(--c-success-soft); border: 1px solid var(--c-success-border); border-radius: 4px; padding: 4px 8px; color: var(--c-success); font-size: 11px; margin-top: 2px; }
.comment-text { line-height: 1.4; }
.pipeline-connector-line-wrapper { display: flex; flex-direction: column; align-items: center; justify-content: center; color: var(--c-text-4); flex-shrink: 0; }
.pipeline-line { display: none; }
.pipeline-arrow { font-size: 20px; color: var(--c-text-4); line-height: 1; }
.end-node-desc { font-size: 11.5px; color: var(--c-text-3); line-height: 1.4; }
.font-mono { font-family: monospace; }
</style>
