<template>
  <div class="ticket-detail page-container">
    <!-- 顶部粘性导航栏：工单关键信息常驻，所有角色一眼获取核心上下文 -->
    <div class="top-sticky-bar">
      <div class="sticky-bar-left">
        <el-button :icon="ArrowLeft" @click="handleBack" size="small">返回列表</el-button>
        <el-divider direction="vertical" style="height: 20px; margin: 0 4px;" />
        <div class="ticket-id-badge" v-if="ticketDetail?.ticket">
          <span class="ticket-id-label"># {{ ticketDetail.ticket.id }}</span>
        </div>
        <div class="ticket-meta-inline" v-if="ticketDetail?.ticket">
          <el-tag size="small" type="primary" effect="plain" class="meta-tag">
            {{ getTicketTypeLabel(ticketDetail.ticket.type) }}
          </el-tag>
          <span class="meta-sep">·</span>
          <span class="meta-text">{{ getInstanceName(ticketDetail.ticket.instanceId) }}</span>
          <span v-if="ticketDetail.ticket.dbName" class="meta-sep">·</span>
          <el-tag v-if="ticketDetail.ticket.dbName" size="small" type="success" effect="plain" class="meta-tag">
            {{ ticketDetail.ticket.dbName }}
          </el-tag>
          <span class="meta-sep">·</span>
          <span class="meta-text">
            {{ cleanApplicantName(ticketDetail.ticket.applicantName || ticketDetail.ticket.applicantIdCard) }}
          </span>
        </div>
      </div>

      <div class="sticky-bar-right" v-if="ticketDetail?.ticket">
        <!-- 0. 申请人撤回工单并返回重新编辑 (处于审批中时) -->
        <el-button
          v-if="isCurrentUserApplicant && (ticketDetail.ticket.status === 'AUDITING' || ticketDetail.ticket.status === 'PENDING_APPROVAL')"
          type="warning"
          plain
          size="small"
          :icon="RefreshLeft"
          @click="handleWithdrawTicket"
        >
          撤回工单并重新编辑
        </el-button>


        <!-- 2. 再来一单 (重新发起申请，自动载入全部配置) -->
        <el-button
          v-if="['TERMINATED', 'FAILED', 'REJECTED', 'EXECUTED', 'CANCELLED'].includes(ticketDetail.ticket.status)"
          type="primary"
          plain
          size="small"
          :icon="Refresh"
          @click="handleCloneTicket"
        >
          再来一单 (重新申请)
        </el-button>

        <!-- 3. 主动终止工单 (所有人均可终止进行中或非终态工单) -->
        <el-button
          v-if="ticketDetail.ticket.status !== 'EXECUTED' && ticketDetail.ticket.status !== 'TERMINATED'"
          type="danger"
          plain
          size="small"
          :icon="Close"
          @click="handleOpenTerminateDialog"
        >
          终止工单
        </el-button>

        <el-button
          v-if="ticketDetail?.detail?.attachmentOssKey"
          :icon="Download"
          size="small"
          @click="downloadAttachment"
        >下载备份 SQL</el-button>
        <el-button :icon="CopyDocument" @click="openInNewWindow" size="small">新窗口打开</el-button>
        <el-divider direction="vertical" style="height: 20px; margin: 0 4px;" />
        <div class="status-badge-group">
          <span class="status-tip-text">状态</span>
          <el-tag :type="getStatusType(ticketDetail.ticket.status)" size="default" effect="dark" class="main-status-tag">
            {{ getStatusLabel(ticketDetail.ticket.status) }}
          </el-tag>
        </div>
      </div>
    </div>

    <!-- 1. 审批与执行全景进度（P8 模块化子组件） -->
    <TicketWorkflowFlowCard
      :ticket-detail="ticketDetail"
      v-model:flow-display-mode="flowDisplayMode"
      :flow-nodes="flowNodes"
      :active-node-info="activeNodeInfo"
      :is-detail-high-risk-route="isDetailHighRiskRoute"
      :is-ticket-auditing="isTicketAuditing"
      :urge-loading="urgeLoading"
      :urge-cooldown="urgeCooldown"
      :refresh-loading="refreshLoading"
      :clean-applicant-name="cleanApplicantName"
      :format-stage-status-label="formatStageStatusLabel"
      :format-stage-approver-scope="formatStageApproverScope"
      :parse-stage-list="parseStageList"
      :get-node-status-tag-type="getNodeStatusTagType"
      :get-node-status-label="getNodeStatusLabel"
      :get-role-badge-class="getRoleBadgeClass"
      :format-standard-role-text="formatStandardRoleText"
      @open-urge="handleOpenUrgeDialog"
      @manual-refresh="handleManualRefresh"
    >
      <template #risk-strip>
        <TicketRiskSummaryStrip
          v-if="ticketDetail?.gatewayDecision"
          mode="detail"
          :affect-rows="ticketDetail.gatewayDecision.affectRows ?? ticketDetail?.detail?.affectRowsEstimate ?? 0"
          :threshold="ticketDetail.gatewayDecision.threshold || 1000"
          :spel-expression="ticketDetail.gatewayDecision.spelExpression || '#{affectRows > 1000 || hasDdl == true}'"
          :is-high-risk="Boolean(ticketDetail.gatewayDecision.isHighRisk)"
          :target-node-name="ticketDetail.gatewayDecision.targetNodeName"
          :eligible-approvers="ticketDetail.gatewayDecision.eligibleApprovers || []"
        />
      </template>
    </TicketWorkflowFlowCard>



    <!-- 3. DBA 线下工具执行与结果反馈面板 (当工单处于 MANUAL_PROCESSING 状态且拥有反馈权限时展示) -->
    <el-card
      v-if="ticketDetail?.ticket?.status === 'MANUAL_PROCESSING' && ticketDetail?.canSubmitFeedback"
      shadow="hover"
      class="dba-feedback-card"
    >
      <template #header>
        <div class="dba-feedback-header">
          <div class="header-title-wrap">
            <el-icon style="font-size: 20px; color: var(--c-warning);"><Tools /></el-icon>
            <span class="title-text">DBA 线下工具执行与结果反馈工作台</span>
            <el-tag type="warning" effect="dark" size="small">待 DBA 反馈执行结果</el-tag>
          </div>
          <el-button type="primary" :icon="CopyDocument" size="small" @click="copyAllSql">
            一键复制完整 SQL 脚本
          </el-button>
        </div>
      </template>

      <div class="dba-feedback-body">
        <el-alert
          title="操作指南：DBA 可在专用客户端工具（Navicat、DataGrip、mysql CLI）中完成线下执行后，在下方录入实际执行结果与影响行数，提交后工单自动流转至【已执行归档】。"
          type="info"
          show-icon
          :closable="false"
          style="margin-bottom: 16px;"
        />

        <el-form label-position="top">
          <div style="display: flex; gap: 20px; flex-wrap: wrap;">
            <el-form-item label="线下执行状态" required style="min-width: 200px;">
              <el-radio-group v-model="dbaFeedbackForm.status">
                <el-radio value="SUCCESS">
                  <el-tag type="success">执行成功 (SUCCESS)</el-tag>
                </el-radio>
                <el-radio value="FAILED">
                  <el-tag type="danger">执行失败 (FAILED)</el-tag>
                </el-radio>
              </el-radio-group>
            </el-form-item>

            <el-form-item label="实际影响行数 (Rows)" required style="width: 180px;">
              <el-input-number v-model="dbaFeedbackForm.affectRows" :min="0" :max="10000000" style="width: 100%;" />
            </el-form-item>

            <el-form-item label="执行耗时 (毫秒 ms)" required style="width: 180px;">
              <el-input-number v-model="dbaFeedbackForm.durationMs" :min="1" :max="10000000" style="width: 100%;" />
            </el-form-item>
          </div>

          <el-form-item label="DBA 工具执行日志与验证备注" required>
            <el-input
              v-model="dbaFeedbackForm.feedbackNotes"
              type="textarea"
              :rows="3"
              placeholder="请输入客户端执行备注，例如：已通过 Navicat 执行完毕，线上数据校验一致，无慢查询告警。"
            />
          </el-form-item>
        </el-form>

        <div class="dba-action-btns">
          <el-button
            type="warning"
            :icon="VideoPlay"
            :loading="executeNowLoading"
            @click="handleExecuteNow"
          >
            改由系统立即流式执行
          </el-button>

          <el-button
            type="primary"
            :icon="Check"
            size="large"
            :loading="feedbackLoading"
            @click="handleSubmitDbaFeedback"
          >
            提交执行结果并归档工单
          </el-button>
        </div>
      </div>
    </el-card>

    <!-- 4. 定时计划执行等待卡片 (当工单处于 WAITING_EXECUTION 状态时展示) -->
    <el-card
      v-if="ticketDetail?.ticket?.status === 'WAITING_EXECUTION'"
      shadow="hover"
      class="scheduled-wait-card"
    >
      <div class="scheduled-box-flex">
        <div class="scheduled-left">
          <el-icon class="clock-icon"><Clock /></el-icon>
          <div>
            <div class="scheduled-title">此工单已获批，处于【定时计划执行中】</div>
            <div class="scheduled-desc">
              计划执行维护窗口：<b>{{ ticketDetail?.ticket?.executionWindow || '未指定时间' }}</b>。到达预定时间后安全调度引擎将自动流式执行，您可按需调整执行时间或随时手动提前触发。
            </div>
          </div>
        </div>

        <div class="scheduled-right" style="display: flex; gap: 12px; align-items: center;">
          <el-button
            type="warning"
            plain
            :icon="Clock"
            size="large"
            @click="handleOpenRescheduleDialog"
          >
            修改计划执行时间
          </el-button>
          <el-button
            type="success"
            :icon="VideoPlay"
            size="large"
            :loading="executeNowLoading"
            @click="handleExecuteNow"
          >
            立即手动触发流式执行
          </el-button>
        </div>
      </div>
    </el-card>

    <!-- 4.5 实时执行控制与逐条 SQL 执行进度面板 (S2 / S6 / F8 / B19 / S7 / P6 Online DDL 独立组件) -->
    <ExecutionProgressPanel
      :ticket-status="ticketDetail?.ticket?.status || ''"
      :statements="executionProgress.statements"
      :queue-position="executionProgress.queuePosition"
      :queue="executionProgress.queue"
      :can-control="canControlExecution"
      :loading="execControlLoading"
      :ticket-id="ticketDetail?.ticket?.id"
      :instance-id="ticketDetail?.ticket?.instanceId"
      :db-name="ticketDetail?.ticket?.dbName || ''"
      :sql-text="ticketDetail?.detail?.sqlText || ''"
      :has-ddl="ticketHasDdl"
      @cancel="handleCancelExecution"
      @resume="handleResumeExecution"
      @refresh="fetchExecutionProgress(getRouteTicketId() || '')"
    />

    <!-- 4.6 审批待执行/定时窗口中的 DDL 工单亦可提前执行 Online DDL 磁盘 2.2x 预检与限流闸门配置 -->
    <div
      v-if="ticketHasDdl && ticketDetail?.ticket?.id && ['AUDITING', 'WAITING_EXECUTION', 'MANUAL_PROCESSING'].includes(ticketDetail?.ticket?.status || '')"
      class="section-card-wrapper"
    >
      <TicketOnlineDdlControlCard
        :ticket-id="ticketDetail.ticket.id"
        :instance-id="ticketDetail.ticket.instanceId"
        :db-name="ticketDetail.ticket.dbName || ''"
        :sql-text="ticketDetail?.detail?.sqlText || ''"
        :can-control="canControlExecution"
      />
    </div>

    <!-- 5. 工单执行结果、防篡改审计存证与 AI DBA 自主根因排障（P7 模块化子组件） -->
    <TicketAiRcaAndRollbackCard
      :ticket-status="ticketDetail?.ticket?.status || ''"
      :ticket-id="ticketDetail?.ticket?.id"
      :instance-id="ticketDetail?.ticket?.instanceId"
      :db-name="ticketDetail?.ticket?.dbName || ''"
      :sql-text="ticketDetail?.detail?.sqlText || ''"
      :rollback-sql-text="ticketDetail?.detail?.rollbackSqlText || ''"
      :auto-rollback-sql="ticketDetail?.detail?.autoRollbackSql || ''"
      :actual-affect-rows-display="getActualAffectRowsDisplay()"
      :duration-ms="Number(ticketDetail?.detail?.durationMs || ticketDetail?.executionInfo?.durationMs || 15)"
      :execution-window="ticketDetail?.ticket?.executionWindow || ''"
      :execution-window-label="formatExecutionWindow(ticketDetail?.ticket?.executionWindow)"
      :proof-hash="String(ticketDetail?.detail?.proofHash || ticketDetail?.executionInfo?.proofHash || 'HASH-9f8e7d6c5b4a')"
      :error-trace="ticketDetail?.executionInfo?.errorTrace || ''"
      :error-message="ticketDetail?.detail?.errorMessage || ''"
      :instances="instances"
    />

    <!-- 6. 工单基础信息与执行目标库 (全面展示审核所需信息) -->
    <div class="section-card-wrapper">
      <el-card shadow="hover">
        <template #header>
          <div class="section-title-wrap">
            <el-icon><Document /></el-icon>
            <span>工单基础信息 (Approval Context)</span>
          </div>
        </template>
        <div class="table-wrapper">
          <el-table :data="ticketInfoList" border style="width: 100%" stripe>
            <el-table-column prop="ticketId" label="工单编号" min-width="190">
              <template #default="{ row }">
                <span style="font-family: monospace; font-weight: 700; color: var(--c-accent-hover);">#{{ row.ticketId }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="type" label="变更类型" min-width="135" align="center">
              <template #default="{ row }">
                <el-tag effect="plain" type="primary">{{ getTicketTypeLabel(row.type) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="instance" label="目标数据库实例" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                <span style="font-weight: 600; color: var(--c-text);">{{ getInstanceName(row.instance) }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="dbName" label="目标数据库" min-width="140" show-overflow-tooltip>
              <template #default="{ row }">
                <el-tag v-if="row.dbName" size="small" type="success" effect="plain" style="font-family: monospace; font-weight: 600;">
                  {{ row.dbName }}
                </el-tag>
                <span v-else style="color: var(--c-text-4); font-size: 12px;">全局 / 默认库</span>
              </template>
            </el-table-column>
            <el-table-column label="所属业务资源组" min-width="160" show-overflow-tooltip>
              <template #default="{ row }">
                <el-tag size="small" type="warning" effect="plain" style="font-weight: 600;">
                  {{ getInstanceResourceGroup(row) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="所属部门与业务系统" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">
                <span style="font-size: 12px; color: var(--c-text-2);">{{ getInstanceDeptOrSystem(row) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="申请人" min-width="140" show-overflow-tooltip>
              <template #default="{ row }">
                <div style="display: flex; align-items: center; gap: 8px;">
                  <el-avatar :size="24" style="background: var(--c-accent); font-size: 11px; color: #fff; font-weight: 600;">
                    {{ getAvatarInitial(row.applicantName || row.applicant) }}
                  </el-avatar>
                  <span style="font-weight: 600; color: var(--c-text); font-size: 13px;">{{ cleanApplicantName(row.applicantName || row.applicant) }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="提交时间" min-width="165" align="center">
              <template #default="{ row }">
                <span style="font-family: monospace; font-size: 12px; color: var(--c-text-3);">{{ row.createTime || '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="status" label="当前状态" min-width="125" align="center">
              <template #default="{ row }">
                <el-tag :type="getStatusType(row.status)" effect="dark">{{ getStatusLabel(row.status) }}</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-card>
    </div>

    <!-- 7. 业务上线与执行约束属性（P4 模块化子组件） -->
    <TicketCustomFieldsCard :custom-fields="parsedCustomFields" />

    <!-- 8. 申请原因与业务说明 -->
    <div class="section-card-wrapper">
      <el-card shadow="hover">
        <template #header>
          <div class="section-title-wrap">
            <el-icon><Tickets /></el-icon>
            <span>申请原因与业务说明</span>
          </div>
        </template>
        <div class="execution-desc">
          {{ ticketDetail?.ticket?.reason || '无申请原因说明' }}
        </div>
      </el-card>
    </div>

    <!-- 9. SQL 语句清单与影响行数比对 (声明预期行数 vs 预执行实际影响，支持海量 SQL 分页与全屏查看) -->
    <div class="section-card-wrapper">
      <el-card shadow="hover">
        <template #header>
          <div class="table-actions-bar">
            <div class="section-title-wrap">
              <el-icon><EditPen /></el-icon>
              <span>SQL 语句清单与影响行数比对 (共 {{ sqlList.length }} 条语句)</span>
            </div>
            <div class="right-actions" style="display: flex; align-items: center; flex-wrap: wrap; gap: 8px;">
              <el-input v-model="searchQuery" placeholder="搜索 SQL 内容 / 语句类型..." size="small" clearable style="width: 220px;" />
              <el-button size="small" :icon="CopyDocument" @click="copyAllSql">复制全部 SQL</el-button>
              <el-button size="small" type="primary" :icon="FullScreen" @click="openSqlViewerDialog">查看提交信息 (全屏)</el-button>
              <el-button size="small" type="success" :icon="Download" @click="downloadSubmittedSql">下载提交 SQL</el-button>
            </div>
          </div>
        </template>

        <div v-if="ticketDetail?.detail?.sqlText" class="sql-monaco-viewer-block">
          <MonacoSqlEditor
            :model-value="ticketDetail.detail.sqlText"
            :read-only="true"
            height="280px"
            :instance-id="ticketDetail?.ticket?.instanceId"
            :db-name="ticketDetail?.ticket?.dbName"
            :enable-insert-hints="true"
          />
        </div>

        <div class="table-wrapper">
          <el-table :data="pagedSqlList" style="width: 100%" size="small" border stripe>
            <el-table-column prop="id" label="#" width="55" align="center" />
            <el-table-column prop="type" label="语句类型" width="105" align="center">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.isDml ? 'primary' : (row.isDdl ? 'danger' : (row.isDql ? 'warning' : 'info'))"
                >
                  {{ row.type }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="sqlContent" label="SQL 内容" min-width="320" show-overflow-tooltip>
              <template #default="scope">
                <pre class="sql-code-snippet">{{ scope.row.sqlContent }}</pre>
              </template>
            </el-table-column>
            <el-table-column label="声明预期影响行数" width="150" align="center">
              <template #default="{ row }">
                <span v-if="row.isDml">
                  <span v-if="row.expectedRows !== null" style="font-weight: 700; color: var(--c-accent);">
                    {{ row.expectedRows }} 行
                  </span>
                  <span v-else style="color: var(--c-text-4);">未指定 (免声明)</span>
                </span>
                <span v-else-if="row.isDdl" style="color: var(--c-text-4); font-size: 12px;">免声明 (DDL)</span>
                <span v-else style="color: var(--c-text-4); font-size: 12px;">--</span>
              </template>
            </el-table-column>
            <el-table-column label="预执行影响行数 (Dry-Run)" width="165" align="center">
              <template #default="{ row }">
                <span v-if="row.isDml" style="font-weight: 700; color: var(--c-success);">
                  {{ row.dryRunRows !== null ? row.dryRunRows : 0 }} 行
                </span>
                <span v-else-if="row.isDdl" style="color: var(--c-text-4); font-size: 12px;">0 行 (DDL结构变更)</span>
                <span v-else style="color: var(--c-text-4); font-size: 12px;">-- (只读查询)</span>
              </template>
            </el-table-column>
            <el-table-column label="比对与校验状态" width="160" align="center">
              <template #default="{ row }">
                <template v-if="row.isDml">
                  <el-tag
                    v-if="row.expectedRows !== null && row.expectedRows === row.dryRunRows"
                    size="small"
                    type="success"
                  >
                    精确匹配 ({{ row.expectedRows }} = {{ row.dryRunRows }})
                  </el-tag>
                  <el-tag
                    v-else-if="row.expectedRows !== null && row.expectedRows !== row.dryRunRows"
                    size="small"
                    type="danger"
                  >
                    存在偏差 ({{ row.expectedRows }} ≠ {{ row.dryRunRows }})
                  </el-tag>
                  <el-tag v-else size="small" type="success">
                    预检完成
                  </el-tag>
                </template>
                <template v-else-if="row.isDdl">
                  <el-tag size="small" type="info">
                    语法结构合规
                  </el-tag>
                </template>
                <template v-else>
                  <el-tag size="small" type="info">
                    校验通过
                  </el-tag>
                </template>
              </template>
            </el-table-column>
          </el-table>

          <!-- SQL 列表独立分页栏（针对海量 SQL 高效分页浏览） -->
          <div class="sql-pagination-bar" style="display: flex; justify-content: space-between; align-items: center; margin-top: 14px; padding: 8px 4px; border-top: 1px dashed var(--c-border);">
            <span style="font-size: 12.5px; color: var(--c-text-3);">
              共 <b>{{ filteredSqlList.length }}</b> 条语句（显示第 {{ (sqlCurrentPage - 1) * sqlPageSize + (filteredSqlList.length > 0 ? 1 : 0) }} ~ {{ Math.min(sqlCurrentPage * sqlPageSize, filteredSqlList.length) }} 条）
            </span>
            <el-pagination
              v-model:current-page="sqlCurrentPage"
              v-model:page-size="sqlPageSize"
              :page-sizes="[10, 20, 50, 100, 200, 500]"
              layout="sizes, prev, pager, next, jumper"
              :total="filteredSqlList.length"
              background
              size="small"
            />
          </div>
        </div>
      </el-card>
    </div>

    <!-- 审批操作控制台 (仅在 AUDITING 状态且拥有审批权限的人员如组长/DBA/管理员显示) -->
    <!-- 位置：SQL详情下方，确保审批人先阅读完整 SQL 内容再做审批决策 -->
    <el-card
      v-if="ticketDetail?.ticket?.status === 'AUDITING' && canApproveCurrentTicket"
      shadow="hover"
      class="approval-action-card"
    >
      <template #header>
        <div class="approval-header">
          <div class="user-perm-info">
            <el-icon style="font-size: 18px; color: var(--c-warning);"><Stamp /></el-icon>
            <span class="perm-title">{{ isFinalApprovalStep ? '工单终审与执行决策面板' : '工单阶段初审 / 复核面板' }}</span>
            <el-tag :type="isFinalApprovalStep ? 'warning' : 'primary'" effect="dark" size="small" style="margin-left: 8px;">
              {{ currentOperatorDesc }}
            </el-tag>
          </div>
          <span class="perm-subtip">
            {{ isFinalApprovalStep ? '终审提示：审批通过时可灵活指定【立即执行】、【定时执行】或【转DBA工具手工执行】' : '多级流转提示：中间阶段初审通过后将自动流转至下一级审批人，执行方式将在最后一步终审时统一指定' }}
          </span>
        </div>
      </template>

      <div class="approval-form-body">
        <!-- 场景 A：中间人工审批阶段 (非最后一步) -> 提示并流转至下一阶段，隐藏执行方式选择 -->
        <div v-if="!isFinalApprovalStep" class="intermediate-stage-banner">
          <div class="stage-banner-header">
            <div class="stage-icon-col">
              <el-icon :size="22"><Operation /></el-icon>
            </div>
            <div class="stage-text-col">
              <div class="stage-main-title">
                当前审批节点：<b>{{ ticketDetail?.gatewayDecision?.targetNodeName || '初审/复核节点' }}</b>
                <el-tag type="primary" effect="dark" size="small" style="margin-left: 8px;">
                  阶段 {{ ticketDetail?.gatewayDecision?.currentStageNumber || 1 }} / {{ ticketDetail?.gatewayDecision?.totalManualStages || 3 }}
                </el-tag>
              </div>
              <div class="stage-sub-desc">
                <b>多级审批流转说明</b>：当前处于多级审批流的中间初审/复核阶段。审批通过后将自动流转推进至下一节点【<b>{{ ticketDetail?.gatewayDecision?.nextStageName || '下一级审批人' }}</b>】进行复核；<b>最终执行方式（立即/定时/分批/转DBA）将在最后一步终审时由终审人员统一指定并下发</b>。
              </div>
            </div>
          </div>
        </div>

        <el-form label-position="top">
          <!-- 场景 B：最后一步人工审批节点 (终审节点 / 后续为自动审批执行节点) -> 展示执行方式现代化卡片选择 -->
          <el-form-item v-if="isFinalApprovalStep" label="审批通过后的执行方式：" required>
            <div class="exec-card-group-grid">
              <!-- 卡片 1: 立即流式执行 -->
              <div
                class="exec-mode-card"
                :class="{ 'is-selected': approvalExecutionMode === 'IMMEDIATE' }"
                @click="approvalExecutionMode = 'IMMEDIATE'"
              >
                <div class="card-radio-indicator">
                  <div class="inner-dot"></div>
                </div>
                <div class="card-icon-col icon-immediate">
                  <el-icon :size="20"><VideoPlay /></el-icon>
                </div>
                <div class="card-text-col">
                  <div class="card-title">立即流式执行 <span class="badge-tag">秒级生效</span></div>
                  <div class="card-desc">系统底层安全流式引擎自动调度并实时反馈影响行数</div>
                </div>
              </div>

              <!-- 卡片 2: 定时计划执行 -->
              <div
                class="exec-mode-card"
                :class="{ 'is-selected': approvalExecutionMode === 'SCHEDULED' }"
                @click="approvalExecutionMode = 'SCHEDULED'"
              >
                <div class="card-radio-indicator">
                  <div class="inner-dot"></div>
                </div>
                <div class="card-icon-col icon-scheduled">
                  <el-icon :size="20"><Clock /></el-icon>
                </div>
                <div class="card-text-col">
                  <div class="card-title">定时计划执行</div>
                  <div class="card-desc">指定夜间低峰或维护窗口，到达时间后自动调度触发</div>
                </div>
              </div>

              <!-- 卡片 3: 灰度分批执行 -->
              <div
                class="exec-mode-card"
                :class="{ 'is-selected': approvalExecutionMode === 'CANARY_BATCH' }"
                @click="approvalExecutionMode = 'CANARY_BATCH'"
              >
                <div class="card-radio-indicator">
                  <div class="inner-dot"></div>
                </div>
                <div class="card-icon-col icon-batch">
                  <el-icon :size="20"><DataLine /></el-icon>
                </div>
                <div class="card-text-col">
                  <div class="card-title">灰度分批执行</div>
                  <div class="card-desc">大批量 DML 分批流式提交，降低主从复制延迟与锁表</div>
                </div>
              </div>

              <!-- 卡片 4: 转 DBA 线下执行 -->
              <div
                class="exec-mode-card"
                :class="{ 'is-selected': approvalExecutionMode === 'MANUAL_DBA' }"
                @click="approvalExecutionMode = 'MANUAL_DBA'"
              >
                <div class="card-radio-indicator">
                  <div class="inner-dot"></div>
                </div>
                <div class="card-icon-col icon-dba">
                  <el-icon :size="20"><Tools /></el-icon>
                </div>
                <div class="card-text-col">
                  <div class="card-title">转 DBA 工具线下执行</div>
                  <div class="card-desc">交由 DBA 使用专用工具手工操作并线上反馈归档</div>
                </div>
              </div>
            </div>
          </el-form-item>

          <!-- 模式内联展开参数配置 (仅最后一步终审时展开) -->
          <template v-if="isFinalApprovalStep">
            <div v-if="approvalExecutionMode === 'SCHEDULED'" class="inline-mode-config-box box-scheduled">
              <div class="config-title-row">
                <el-icon><Clock /></el-icon>
                <span>配置定时执行计划时间窗口：</span>
              </div>
              <div class="config-control-row">
                <el-date-picker
                  v-model="approvalScheduledTime"
                  type="datetime"
                  placeholder="请选择预定执行时间（建议设为业务低峰期，如凌晨 02:00:00）"
                  format="YYYY-MM-DD HH:mm:ss"
                  value-format="YYYY-MM-DD HH:mm:ss"
                  style="width: 380px;"
                  size="default"
                />
                <span class="sub-hint">到达预定时间后将由调度引擎自动执行并完成状态闭环</span>
              </div>
            </div>

            <div v-else-if="approvalExecutionMode === 'CANARY_BATCH'" class="inline-mode-config-box box-batch">
              <div class="config-title-row">
                <el-icon><DataLine /></el-icon>
                <span>配置灰度分批执行调度参数：</span>
              </div>
              <div class="config-control-row">
                <div class="control-item">
                  <span class="ctrl-label">单批处理行数 (Batch Size)：</span>
                  <el-input-number v-model="approvalBatchSize" :min="50" :max="5000" :step="100" size="default" style="width: 140px;" />
                </div>
                <div class="control-item">
                  <span class="ctrl-label">批次间隔休眠时间 (ms)：</span>
                  <el-input-number v-model="approvalIntervalMs" :min="0" :max="3000" :step="50" size="default" style="width: 140px;" />
                </div>
                <span class="sub-hint">分批平滑执行，有效防止长事务阻塞主库与从库延迟</span>
              </div>
            </div>
          </template>

          <el-form-item label="审批意见 / 批注说明" style="margin-top: 16px;">
            <el-input
              v-model="approvalComment"
              type="textarea"
              :rows="2"
              :placeholder="isFinalApprovalStep ? '请输入终审意见（如：影响行数校验无误，同意上线发布）或驳回原因...' : '请输入初审意见（如：业务逻辑与变更范围核验通过，同意流转下一阶段）...'"
            />
          </el-form-item>
        </el-form>

        <div class="approval-btns-row">
          <el-button
            type="danger"
            :icon="Close"
            :loading="rejectLoading"
            @click="handleRejectTicket"
            :disabled="!canApproveCurrentTicket"
          >
            驳回工单
          </el-button>

          <el-button
            type="success"
            :icon="Check"
            size="large"
            :loading="approveLoading"
            @click="handleApproveTicket"
            :disabled="!canApproveCurrentTicket"
          >
            {{ isFinalApprovalStep ? `同意并通过终审 (${getExecModeBtnLabel(approvalExecutionMode)})` : `同意并推进至【${ticketDetail?.gatewayDecision?.nextStageName || '下一阶段'}】` }}
          </el-button>
        </div>
      </div>
    </el-card>

    <!-- 9.5 PR 式行级 SQL 评审、版本对比 Diff 与一键跨环境晋级 (P2) -->
    <div v-if="ticketDetail?.ticket?.id" class="section-card-wrapper">
      <TicketPrReviewPanel
        :ticket-id="ticketDetail.ticket.id"
        :current-sql="ticketDetail?.detail?.sqlText || ''"
        :ticket-status="ticketDetail?.ticket?.status || ''"
        :can-promote="['APPROVED', 'EXECUTED'].includes(String(ticketDetail?.ticket?.status || '').toUpperCase())"
        :can-resubmit="['REJECTED', 'TERMINATED', 'FAILED', 'AUDITING', 'SUBMITTED'].includes(String(ticketDetail?.ticket?.status || '').toUpperCase())"
        :instances="instances"
        @promoted="handlePromotedToNewTicket"
        @resubmitted="fetchTicketDetail"
      />
    </div>

    <!-- 10. 数据备份、回滚方案、自动回滚与时间点闪回恢复（P6 模块化独立组件） -->
    <TicketFlashbackQuickCard
      mode="detail"
      :ticket-id="ticketDetail?.ticket?.id"
      :instance-id="ticketDetail?.ticket?.instanceId"
      :db-name="ticketDetail?.ticket?.dbName || ''"
      :rollback-sql-text="ticketDetail?.detail?.rollbackSqlText || ''"
      :rollback-oss-key="ticketDetail?.detail?.rollbackOssKey || ''"
      :auto-rollback-sql="ticketDetail?.detail?.autoRollbackSql || ''"
      @download-attachment="downloadRollbackAttachment"
    />

    <!-- 11. 工单操作日志（P4 模块化子组件） -->
    <TicketOperationLogCard :logs="operationLogs" />

    <!-- 12. 工单交互弹窗组（调整定时 / 全屏 SQL / 加急催办 / 主动终止 · P7 模块化子组件） -->
    <TicketActionModals
      v-model:reschedule-dialog-visible="rescheduleDialogVisible"
      :reschedule-form="rescheduleForm"
      :reschedule-submitting="rescheduleSubmitting"
      :current-execution-window="ticketDetail?.ticket?.executionWindow || ''"
      :quick-time-presets="quickTimePresets"
      :time-remaining-hint="timeRemainingHint"
      :disable-past-date="disablePastDate"
      v-model:sql-viewer-visible="sqlViewerVisible"
      :ticket-id="ticketDetail?.ticket?.id"
      :instance-id="ticketDetail?.ticket?.instanceId"
      :db-name="ticketDetail?.ticket?.dbName || ''"
      :sql-text="ticketDetail?.detail?.sqlText || ''"
      :sql-statement-count="sqlList.length"
      :sql-line-count="submittedSqlLines.length"
      :create-time="ticketDetail?.ticket?.createTime || ''"
      :applicant-label="cleanApplicantName(ticketDetail?.ticket?.applicantName || ticketDetail?.ticket?.applicantIdCard)"
      :ticket-type-label="getTicketTypeLabel(ticketDetail?.ticket?.type)"
      :resource-group-label="getInstanceResourceGroup(ticketDetail?.ticket || {})"
      v-model:urge-dialog-visible="urgeDialogVisible"
      :active-urge-node="activeUrgeNode"
      v-model:urge-reason="urgeReason"
      :urge-loading="urgeLoading"
      v-model:terminate-dialog-visible="terminateDialogVisible"
      v-model:terminate-reason="terminateReason"
      :terminate-loading="terminateLoading"
      @apply-quick-time="applyQuickTime"
      @submit-reschedule="handleSubmitReschedule"
      @copy-all-sql="copyAllSql"
      @download-sql="downloadSubmittedSql"
      @confirm-urge="handleConfirmUrge"
      @confirm-terminate="handleConfirmTerminate"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import {
  ArrowLeft, CopyDocument, Download, Check,
  Close, Stamp,
  Document, Tickets, EditPen, VideoPlay, Clock, Tools, Refresh,
  FullScreen, RefreshLeft
} from '@element-plus/icons-vue'
import request from '../utils/request'
import { downloadTicketAttachment } from '../api/ticket'
import { useUserStore } from '../store/user'
import MonacoSqlEditor from '../components/MonacoSqlEditor.vue'
import ExecutionProgressPanel from '../components/ExecutionProgressPanel.vue'
import TicketPrReviewPanel from '../components/TicketPrReviewPanel.vue'
import TicketCustomFieldsCard from '../components/TicketCustomFieldsCard.vue'
import TicketOperationLogCard from '../components/TicketOperationLogCard.vue'
import TicketRiskSummaryStrip from '../components/ticket/TicketRiskSummaryStrip.vue'
import TicketWorkflowFlowCard from '../components/ticket/TicketWorkflowFlowCard.vue'
import TicketOnlineDdlControlCard from '../components/ticket/TicketOnlineDdlControlCard.vue'
import TicketFlashbackQuickCard from '../components/ticket/TicketFlashbackQuickCard.vue'
import TicketAiRcaAndRollbackCard from '../components/ticket/TicketAiRcaAndRollbackCard.vue'
import TicketActionModals from '../components/ticket/TicketActionModals.vue'
import { useRealtimeSse } from '../composables/useRealtimeSse'
import {
  getHarmonyServerOrigin,
  isHarmonyRuntime,
  openExternalViaHarmony,
  saveFileViaHarmony
} from '../utils/harmony'

const userStore = useUserStore()

const route = useRoute()
const router = useRouter()
const searchQuery = ref('')
const ticketDetail = ref<any>(null)
const refreshLoading = ref(false)
let pollTimer: any = null

// SQL 分页与全屏查看状态
const sqlCurrentPage = ref(1)
const sqlPageSize = ref(20)
const sqlViewerVisible = ref(false)

// 审批相关表单
const approvalExecutionMode = ref<'IMMEDIATE' | 'SCHEDULED' | 'CANARY_BATCH' | 'MANUAL_DBA'>('IMMEDIATE')
const approvalScheduledTime = ref('')
const approvalBatchSize = ref(500)
const approvalIntervalMs = ref(100)
const approvalComment = ref('影响行数校验无误，同意发布上线')
const approveLoading = ref(false)
const rejectLoading = ref(false)

// DBA 线下执行反馈表单
const dbaFeedbackForm = ref({
  status: 'SUCCESS',
  affectRows: 1,
  durationMs: 120,
  feedbackNotes: '已通过专用客户端工具执行完毕，线上数据校验一致，无异常告警。'
})
const feedbackLoading = ref(false)
const executeNowLoading = ref(false)

const handleBack = () => {
  if (typeof window.history.state?.back === 'string' && window.history.state.back.startsWith('/ticket-list')) {
    router.back()
  } else {
    router.push('/ticket-list')
  }
}

// 读取路由中的工单 ID（不存在时返回 null，不再回退到演示 ID）
const getRouteTicketId = (): string | null => {
  const raw = route.params.id
  const val = Array.isArray(raw) ? raw[0] : raw
  return val ? String(val) : null
}

// 复制文本到剪贴板：优先 Clipboard API，失败时回退到 textarea + execCommand，返回是否真正复制成功
const copyTextToClipboard = async (text: string): Promise<boolean> => {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 回退到 execCommand 方案
    }
  }
  try {
    const t = document.createElement('textarea')
    t.value = text
    t.setAttribute('readonly', '')
    t.style.position = 'fixed'
    t.style.opacity = '0'
    document.body.appendChild(t)
    t.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(t)
    return ok
  } catch {
    return false
  }
}

const openInNewWindow = () => {
  const id = getRouteTicketId()
  if (!id) {
    ElMessage.error('缺少工单 ID，无法执行该操作')
    return
  }
  if (isHarmonyRuntime()) {
    ElMessage.info('当前处于鸿蒙 PC 桌面端单窗口视图')
    return
  }
  const href = router.resolve(`/ticket/${encodeURIComponent(id)}`).href
  window.open(href, '_blank', 'noopener,noreferrer')
}

let detailReqSeq = 0
let logsReqSeq = 0

const fetchTicketDetail = async () => {
  const seq = ++detailReqSeq
  try {
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    const response: any = await request.get(`/v1/ticket/${encodeURIComponent(id)}/detail`)
    if (seq !== detailReqSeq || isUnmounted || getRouteTicketId() !== id) return
    ticketDetail.value = response.data

    if (!ticketDetail.value || !ticketDetail.value.ticket) {
      throw new Error('No data')
    }

    if (ticketDetail.value.detail?.affectRowsEstimate) {
      dbaFeedbackForm.value.affectRows = ticketDetail.value.detail.affectRowsEstimate
    }

    // 同时拉取工单操作日志与逐条 SQL 执行进度
    fetchOperationLogs(id as string)
    fetchExecutionProgress(id as string)

    // 检查是否需要启动轮询
    startPollingIfNeeded()
  } catch (error) {
    if (seq !== detailReqSeq || isUnmounted) return
    if (!(error as any)?.__toastShown) {
      ElMessage.error('获取详情失败，请检查工单 ID 或权限')
    }
    ticketDetail.value = {
      ticket: {},
      detail: {},
      flowNodes: []
    }
  }
}

// 工单操作日志
const operationLogs = ref<any[]>([])

// S2 / S6 / F8: 逐条 SQL 执行进度与队列状态
const executionProgress = ref<{
  statements: any[]
  queuePosition: number
  queue: any
}>({
  statements: [],
  queuePosition: -1,
  queue: null
})
const execControlLoading = ref(false)

const canControlExecution = computed(() => {
  if (ticketDetail.value?.isAdmin || ticketDetail.value?.canSubmitFeedback) return true
  const roleStr = String(userStore.userInfo?.role || '')
  return /ADMIN|DBA/i.test(roleStr)
})

const fetchExecutionProgress = async (id: string) => {
  if (!id) return
  try {
    const res: any = await request.get(`/v1/ticket/${encodeURIComponent(id)}/execution-progress`, { silentError: true } as any)
    if (isUnmounted || getRouteTicketId() !== id) return
    const data = res.data || {}
    executionProgress.value = {
      statements: Array.isArray(data.statements) ? data.statements : [],
      queuePosition: typeof data.queuePosition === 'number' ? data.queuePosition : -1,
      queue: data.queue || null
    }
  } catch {
    // 忽略短暂轮询异常
  }
}

const handleCancelExecution = async () => {
  const id = getRouteTicketId()
  if (!id) return
  try {
    await ElMessageBox.confirm(
      '确认实时取消当前正在执行的 SQL 工单吗？系统将立即向数据库发送 JDBC Statement.cancel() 中断信号，已提交的前序语句不会自动回滚。',
      '取消执行确认',
      { confirmButtonText: '确认取消执行', cancelButtonText: '暂不取消', type: 'warning' }
    )
    execControlLoading.value = true
    const res: any = await request.post(`/v1/ticket/${encodeURIComponent(id)}/cancel`)
    ElMessage.warning(res.data?.message || '已发送实时取消指令')
    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '取消执行失败')
    }
  } finally {
    execControlLoading.value = false
  }
}

const handleResumeExecution = async (skipFailed: boolean) => {
  const id = getRouteTicketId()
  if (!id) return
  const title = skipFailed ? '跳过失败语句继续执行' : '从失败语句断点续跑'
  const msg = skipFailed
    ? '确认跳过当前失败/取消的语句，直接继续执行后续剩余 SQL 语句吗？'
    : '确认从当前失败/取消的语句重新执行并跑完剩余 SQL 语句吗？'
  try {
    await ElMessageBox.confirm(msg, title, {
      confirmButtonText: '确认执行',
      cancelButtonText: '取消',
      type: 'warning'
    })
    execControlLoading.value = true
    const endpoint = skipFailed ? 'skip-and-resume' : 'resume'
    const res: any = await request.post(`/v1/ticket/${encodeURIComponent(id)}/${endpoint}`)
    ElMessage.success(res.data?.message || '已重新提交执行')
    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '续跑失败')
    }
  } finally {
    execControlLoading.value = false
  }
}

const fetchOperationLogs = async (id: string) => {
  const seq = ++logsReqSeq
  try {
    const res: any = await request.get(`/v1/ticket/${encodeURIComponent(id)}/logs`)
    if (seq !== logsReqSeq || isUnmounted || getRouteTicketId() !== id) return
    operationLogs.value = res.data || []
  } catch (e) {
    if (seq !== logsReqSeq || isUnmounted) return
    operationLogs.value = []
  }
}

const handleManualRefresh = async () => {
  refreshLoading.value = true
  try {
    await fetchTicketDetail()
    ElMessage.success('状态已刷新')
  } finally {
    refreshLoading.value = false
  }
}

// 执行状态轮询：执行中/待执行状态下持续轮询（1.5s 起步指数退避至 5s，最长 10 分钟），终态或卸载时停止
const POLL_ACTIVE_STATUSES = ['APPROVED', 'EXECUTING', 'RUNNING']
const POLL_MIN_DELAY = 1500
const POLL_MAX_DELAY = 5000
const POLL_MAX_DURATION = 10 * 60 * 1000
let pollSession = 0
let isUnmounted = false

const handlePromotedToNewTicket = (newTicketId: number | string) => {
  if (newTicketId) {
    router.push(`/ticket/${encodeURIComponent(String(newTicketId))}`)
  }
}

const ticketSse = useRealtimeSse({
  url: () => `/pacer/api/v1/stream/tickets/${encodeURIComponent(getRouteTicketId() || '')}`,
  getToken: () => userStore.token,
  autoStart: false,
  onEvent: (evt) => {
    const id = getRouteTicketId()
    if (!id || isUnmounted) return
    if (evt.event === 'progress' || evt.event === 'status') {
      void fetchExecutionProgress(id)
      try {
        const payload = evt.data ? JSON.parse(evt.data) : null
        const st = String(payload?.status || '').toUpperCase()
        if (st && !POLL_ACTIVE_STATUSES.includes(st)) {
          void fetchTicketDetail()
          void fetchOperationLogs(id)
          stopPolling()
        }
      } catch {
        void fetchTicketDetail()
      }
    } else if (evt.event === 'log') {
      void fetchOperationLogs(id)
    }
  }
})

const stopPolling = () => {
  pollSession++
  ticketSse.stop()
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

const startPollingIfNeeded = () => {
  stopPolling()
  if (isUnmounted) return

  const currentStatus = String(ticketDetail.value?.ticket?.status || '').toUpperCase()
  const id = getRouteTicketId()
  if (!id || !POLL_ACTIVE_STATUSES.includes(currentStatus)) return

  // 优先走统一实时推送通道（SSE）实时接收逐条 SQL 执行进度与日志，保留低频兜底轮询保障断线自愈
  if (!isHarmonyRuntime() && userStore.token) {
    ticketSse.start()
  }

  const session = pollSession
  const startedAt = Date.now()
  let delay = Math.max(POLL_MIN_DELAY, 6000)
  let consecutiveErrors = 0

  const tick = async () => {
    if (session !== pollSession || isUnmounted) return
    try {
      const res: any = await request.get(`/v1/ticket/${encodeURIComponent(id)}/detail`, { silentError: true } as any)
      if (session !== pollSession || isUnmounted || getRouteTicketId() !== id) return
      consecutiveErrors = 0
      if (res.data?.ticket) {
        ticketDetail.value = res.data
      }
      fetchExecutionProgress(id)
      const st = String(res.data?.ticket?.status || '').toUpperCase()
      if (!POLL_ACTIVE_STATUSES.includes(st)) {
        // 已进入终态：刷新操作日志与逐条执行进度后停止轮询
        fetchOperationLogs(id)
        fetchExecutionProgress(id)
        stopPolling()
        return
      }
    } catch (e) {
      consecutiveErrors++
      if (consecutiveErrors >= 3) {
        stopPolling()
        return
      }
    }
    if (session !== pollSession || isUnmounted) return
    if (Date.now() - startedAt >= POLL_MAX_DURATION) {
      stopPolling()
      return
    }
    delay = Math.min(Math.round(delay * 1.5), POLL_MAX_DELAY)
    pollTimer = setTimeout(tick, delay)
  }

  pollTimer = setTimeout(tick, delay)
}

const flowNodes = computed(() => {
  if (ticketDetail.value?.flowNodes && Array.isArray(ticketDetail.value.flowNodes)) {
    return ticketDetail.value.flowNodes
  }
  return []
})

const flowDisplayMode = ref<'bpmn' | 'timeline' | 'pipeline'>('bpmn')

const isDetailHighRiskRoute = computed(() => {
  if (ticketDetail.value?.gatewayDecision?.isHighRisk !== undefined) {
    return !!ticketDetail.value.gatewayDecision.isHighRisk
  }
  const hasDdlSql = sqlList.value.some((item: any) => item.isDdl)
  const totalRows = getActualAffectRowsDisplay()
  return hasDdlSql || Number(totalRows) > 1000 || ticketDetail.value?.ticket?.type === 'DDL_CHANGE'
})

const activeNodeInfo = computed(() => {
  return flowNodes.value.find((n: any) => n.status === 'ACTIVE') || null
})

const parsedCustomFields = computed(() => {
  const raw = ticketDetail.value?.detail?.customFieldValues
  if (!raw) return null
  try {
    const obj = JSON.parse(raw)
    return (obj && typeof obj === 'object') ? obj : null
  } catch (e) {
    return null
  }
})

const formatStandardRoleText = (roleDesc: string) => {
  if (!roleDesc) return '审批责任人'
  if (roleDesc.includes('DEV_LEAD') || roleDesc.includes('开发组长') || roleDesc.includes('组长')) {
    return '🛡️ 业务开发组长'
  }
  if (roleDesc.includes('DBA') || roleDesc.includes('数据库管理员')) {
    return '💾 核心数据库管理员'
  }
  if (roleDesc.includes('AUDITOR') || roleDesc.includes('审计')) {
    return '🔍 安全合规审计员'
  }
  if (roleDesc.includes('ADMIN') || roleDesc.includes('超级管理员') || roleDesc.includes('管理员')) {
    return '👑 系统超级管理员'
  }
  if (roleDesc.includes('DEV') || roleDesc.includes('研发') || roleDesc.includes('开发') || roleDesc.includes('发起人')) {
    return '💻 研发工程师'
  }
  if (roleDesc.includes('调度引擎') || roleDesc.includes('流式') || roleDesc.includes('引擎')) {
    return '⚙️ 安全流式调度引擎'
  }
  return roleDesc
}

const getRoleBadgeClass = (roleDesc: string) => {
  if (!roleDesc) return 'role-default'
  if (roleDesc.includes('DBA') || roleDesc.includes('数据库管理员')) return 'role-dba'
  if (roleDesc.includes('ADMIN') || roleDesc.includes('超级管理员')) return 'role-admin'
  if (roleDesc.includes('DEV_LEAD') || roleDesc.includes('开发组长') || roleDesc.includes('组长')) return 'role-lead'
  if (roleDesc.includes('AUDITOR') || roleDesc.includes('审计')) return 'role-auditor'
  if (roleDesc.includes('DEV') || roleDesc.includes('研发') || roleDesc.includes('发起人')) return 'role-dev'
  return 'role-engine'
}

// 催办相关状态与方法
const isTicketAuditing = computed(() => {
  const status = ticketDetail.value?.ticket?.status
  return ['AUDITING', 'PENDING_APPROVAL', 'MANUAL_PROCESSING'].includes(status || '')
})

const urgeDialogVisible = ref(false)
const urgeLoading = ref(false)
const urgeReason = ref('')
const urgeCooldown = ref(0)
const activeUrgeNode = ref<any>(null)
let urgeTimer: any = null

const handleOpenUrgeDialog = (node?: any) => {
  if (urgeCooldown.value > 0) {
    ElMessage.warning(`您刚已发起过催办，请等待 ${urgeCooldown.value} 秒后再次催办`)
    return
  }
  if (node && node.nodeName) {
    activeUrgeNode.value = node
  } else {
    activeUrgeNode.value = {
      nodeName: ticketDetail.value?.gatewayDecision?.targetNodeName || '当前审批节点',
      eligibleApprovers: ticketDetail.value?.gatewayDecision?.eligibleApprovers || ['当前节点审批人']
    }
  }
  urgeReason.value = '生产上线窗口临近，劳烦领导尽快协助审批！'
  urgeDialogVisible.value = true
}

const handleConfirmUrge = async () => {
  const ticketId = route.params.id
  if (!ticketId) return

  urgeLoading.value = true
  try {
    const res: any = await request.post(`/v1/ticket/${ticketId}/urge`, {
      reason: urgeReason.value
    })
    ElMessage.success(res.data?.message || '已成功向当前节点候选审批人发送企微/钉钉加急催办通知！')
    urgeDialogVisible.value = false

    // 启动 60 秒冷却倒计时防频繁刷屏
    urgeCooldown.value = 60
    if (urgeTimer) clearInterval(urgeTimer)
    urgeTimer = setInterval(() => {
      if (urgeCooldown.value > 0) {
        urgeCooldown.value--
      } else {
        clearInterval(urgeTimer)
      }
    }, 1000)

    // 重新加载工单详情以呈现催办流水日志
    await fetchTicketDetail()
  } catch (error: any) {
    if (!error?.__toastShown) {
      ElMessage.error(error?.message || '催办请求失败，请稍后重试')
    }
  } finally {
    urgeLoading.value = false
  }
}

const canApproveCurrentTicket = computed(() => {
  return !!ticketDetail.value?.canApprove
})

const isFinalApprovalStep = computed(() => {
  if (ticketDetail.value?.isFinalApprovalStep !== undefined) {
    return !!ticketDetail.value.isFinalApprovalStep
  }
  if (ticketDetail.value?.gatewayDecision?.isFinalApprovalStep !== undefined) {
    return !!ticketDetail.value.gatewayDecision.isFinalApprovalStep
  }
  return true
})

const currentUserName = computed(() => {
  return ticketDetail.value?.currentUserName || '当前用户'
})

const currentOperatorDesc = computed(() => {
  if (ticketDetail.value?.isAdmin) {
    return `当前操作人: ${currentUserName.value} (系统管理员 👑 拥有全节点直接审批特权)`
  }
  return `当前操作人: ${currentUserName.value} (${ticketDetail.value?.currentUserRole || '开发人员'})`
})

const getExecModeBtnLabel = (mode: string) => {
  if (mode === 'SCHEDULED') return '定时计划执行'
  if (mode === 'CANARY_BATCH') return '灰度分批执行'
  if (mode === 'MANUAL_DBA') return '转 DBA 线下工具'
  return '立即流式执行'
}

const handleApproveTicket = async () => {
  if (isFinalApprovalStep.value && approvalExecutionMode.value === 'SCHEDULED' && !approvalScheduledTime.value) {
    ElMessage.warning('请选择计划执行时间')
    return
  }

  try {
    if (isFinalApprovalStep.value) {
      let modeText = '【立即流式执行】'
      if (approvalExecutionMode.value === 'SCHEDULED') {
        modeText = `【定时计划执行：${approvalScheduledTime.value}】`
      } else if (approvalExecutionMode.value === 'CANARY_BATCH') {
        modeText = `【灰度分批执行：每批 ${approvalBatchSize.value} 行，间隔 ${approvalIntervalMs.value} ms】`
      } else if (approvalExecutionMode.value === 'MANUAL_DBA') {
        modeText = '【转由 DBA 工具线下执行并反馈结果】'
      }

      await ElMessageBox.confirm(`确认终审通过此工单？执行方式为：${modeText}`, '工单终审确认', {
        confirmButtonText: '确认终审通过并下发',
        cancelButtonText: '取消',
        type: 'success'
      })
    } else {
      const nextStage = ticketDetail.value?.gatewayDecision?.nextStageName || '下一级审批人'
      await ElMessageBox.confirm(`确认初审通过此工单？审核通过后流程将流转推进至【${nextStage}】进行复核。`, '阶段初审确认', {
        confirmButtonText: '确认推进',
        cancelButtonText: '取消',
        type: 'primary'
      })
    }

    approveLoading.value = true
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    const res: any = await request.post(`/v1/ticket/${id}/approve`, {
      executionMode: isFinalApprovalStep.value ? approvalExecutionMode.value : 'IMMEDIATE',
      scheduledTime: isFinalApprovalStep.value ? approvalScheduledTime.value : null,
      batchSize: isFinalApprovalStep.value ? approvalBatchSize.value : null,
      intervalMs: isFinalApprovalStep.value ? approvalIntervalMs.value : null,
      comment: approvalComment.value
    })

    if (res.data && res.data.message && (res.data.message.includes('流转') || res.data.message.includes('推进') || res.data.message.includes('待'))) {
      ElNotification({
        title: '阶段节点审批通过',
        message: res.data.message,
        type: 'success',
        duration: 5000
      })
    } else if (res.data && res.data.success) {
      ElNotification({
        title: '终审通过并已执行',
        message: res.data.message || '已在目标数据库成功执行完毕！',
        type: 'success',
        duration: 5000
      })
    } else if (res.data && !res.data.success) {
      ElNotification({
        title: '执行异常',
        message: res.data.message || '执行遇到错误，请排查审计日志',
        type: 'error',
        duration: 6000
      })
    } else {
      ElMessage.success('工单审批通过，流程已成功推进！')
    }

    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '审批失败')
    }
  } finally {
    approveLoading.value = false
  }
}

const handleRejectTicket = async () => {
  try {
    const { value: reason } = await ElMessageBox.prompt('请输入驳回工单的原因说明：', '驳回工单确认', {
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消',
      inputPattern: /^.+$/,
      inputErrorMessage: '驳回理由不能为空',
      type: 'warning'
    })

    rejectLoading.value = true
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    await request.post(`/v1/ticket/${id}/reject`, { comment: reason })
    ElMessage.warning('工单已驳回')
    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '驳回失败')
    }
  } finally {
    rejectLoading.value = false
  }
}

// 提交 DBA 线下执行反馈
const handleSubmitDbaFeedback = async () => {
  if (!dbaFeedbackForm.value.feedbackNotes.trim()) {
    ElMessage.warning('请填写 DBA 执行日志与验证备注')
    return
  }

  try {
    await ElMessageBox.confirm('确认提交 DBA 线下执行反馈并归档此工单？', '反馈提交确认', {
      confirmButtonText: '确认提交归档',
      cancelButtonText: '取消',
      type: 'primary'
    })

    feedbackLoading.value = true
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    await request.post(`/v1/ticket/${id}/feedback`, {
      status: dbaFeedbackForm.value.status,
      affectRows: dbaFeedbackForm.value.affectRows,
      durationMs: dbaFeedbackForm.value.durationMs,
      feedbackNotes: dbaFeedbackForm.value.feedbackNotes
    })

    ElMessage.success('DBA 执行反馈已提交，工单已成功归档！')
    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '提交反馈失败')
    }
  } finally {
    feedbackLoading.value = false
  }
}

// 立即手动触发流式执行
const handleExecuteNow = async () => {
  try {
    await ElMessageBox.confirm('确认立即手动触发流式执行？系统将连接目标数据库自动下发语句。', '立即执行确认', {
      confirmButtonText: '立即执行',
      cancelButtonText: '取消',
      type: 'warning'
    })

    executeNowLoading.value = true
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    const res: any = await request.post(`/v1/ticket/${id}/execute-now`)

    if (res.data && res.data.success) {
      ElNotification({
        title: '流式执行成功',
        message: res.data.message || '已在目标数据库成功执行完毕！',
        type: 'success',
        duration: 5000
      })
    } else if (res.data && !res.data.success) {
      ElNotification({
        title: '执行异常',
        message: res.data.message || '执行遇到错误',
        type: 'error',
        duration: 6000
      })
    } else {
      ElMessage.success('已触发流式执行！')
    }

    await fetchTicketDetail()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '触发执行失败')
    }
  } finally {
    executeNowLoading.value = false
  }
}

// 重新指定定时执行时间逻辑
const rescheduleDialogVisible = ref(false)
const rescheduleSubmitting = ref(false)
const rescheduleForm = ref({
  scheduledTime: '',
  comment: ''
})

const disablePastDate = (time: Date) => {
  return time.getTime() < Date.now() - 8.64e7
}

const quickTimePresets = computed(() => {
  const now = new Date()
  const formatDate = (d: Date) => {
    const pad = (n: number) => String(n).padStart(2, '0')
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  }

  // 1. 今晚 23:30
  const tonight = new Date(now)
  tonight.setHours(23, 30, 0, 0)
  if (tonight.getTime() <= now.getTime()) {
    tonight.setDate(tonight.getDate() + 1)
  }

  // 2. 明日凌晨 02:00 (核心低峰)
  const tomorrowDawn = new Date(now)
  tomorrowDawn.setDate(tomorrowDawn.getDate() + 1)
  tomorrowDawn.setHours(2, 0, 0, 0)

  // 3. 明日清晨 05:00
  const tomorrowMorning = new Date(now)
  tomorrowMorning.setDate(tomorrowMorning.getDate() + 1)
  tomorrowMorning.setHours(5, 0, 0, 0)

  // 4. 明日夜间 23:00
  const tomorrowNight = new Date(now)
  tomorrowNight.setDate(tomorrowNight.getDate() + 1)
  tomorrowNight.setHours(23, 0, 0, 0)

  return [
    { label: '🌙 今晚低峰 23:30', value: formatDate(tonight) },
    { label: '⏰ 明日凌晨 02:00 (推荐)', value: formatDate(tomorrowDawn) },
    { label: '🌅 明日清晨 05:00', value: formatDate(tomorrowMorning) },
    { label: '📅 明日夜间 23:00', value: formatDate(tomorrowNight) }
  ]
})

const applyQuickTime = (val: string) => {
  rescheduleForm.value.scheduledTime = val
}

const timeRemainingHint = computed(() => {
  if (!rescheduleForm.value.scheduledTime) return ''
  try {
    const target = new Date(rescheduleForm.value.scheduledTime).getTime()
    const now = Date.now()
    const diff = target - now
    if (diff <= 0) return '已到达或已过所选时间，将立即触发调度'
    const hours = Math.floor(diff / (1000 * 60 * 60))
    const minutes = Math.floor((diff % (1000 * 60 * 60)) / (1000 * 60))
    return `预计将于 ${hours > 0 ? hours + ' 小时 ' : ''}${minutes} 分钟后由安全调度引擎自动流式执行`
  } catch (e) {
    return ''
  }
})

const handleOpenRescheduleDialog = () => {
  let curTime = ''
  const win = ticketDetail.value?.ticket?.executionWindow || ''
  const match = win.match(/\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}/)
  if (match) {
    curTime = match[0]
  }
  rescheduleForm.value = {
    scheduledTime: curTime,
    comment: ''
  }
  rescheduleDialogVisible.value = true
}

const handleSubmitReschedule = async () => {
  if (!rescheduleForm.value.scheduledTime) {
    ElMessage.warning('请选择新的计划执行时间')
    return
  }
  rescheduleSubmitting.value = true
  try {
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    await request.post(`/v1/ticket/${id}/reschedule`, {
      scheduledTime: rescheduleForm.value.scheduledTime,
      comment: rescheduleForm.value.comment
    })
    ElMessage.success('计划执行时间已成功更新！')
    rescheduleDialogVisible.value = false
    await fetchTicketDetail()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '更新执行时间失败')
    }
  } finally {
    rescheduleSubmitting.value = false
  }
}

const copyAllSql = async () => {
  if (!ticketDetail.value?.detail?.sqlText) {
    ElMessage.warning('暂无 SQL 内容可复制')
    return
  }
  const ok = await copyTextToClipboard(ticketDetail.value.detail.sqlText)
  if (ok) {
    ElMessage.success('完整 SQL 脚本已复制至剪贴板，可在客户端工具中直接粘贴执行！')
  } else {
    ElMessage.error('复制失败：浏览器拒绝访问剪贴板，请手动选择文本复制')
  }
}

const ticketInfoList = computed(() => {
  if (!ticketDetail.value || !ticketDetail.value.ticket) return []
  const t = ticketDetail.value.ticket
  const d = ticketDetail.value.detail || {}
  return [
    {
      ticketId: t.id,
      applicant: t.applicantIdCard || '-',
      applicantName: t.applicantName || '',
      instance: t.instanceId || '-',
      dbName: t.dbName || '',
      createTime: t.createTime || '',
      type: t.type || 'SQL_AUDIT',
      affectRowsEstimate: d.affectRowsEstimate !== undefined ? d.affectRowsEstimate : '-',
      status: t.status || '-'
    }
  ]
})

const cleanApplicantName = (name?: string) => {
  if (!name) return '系统'
  return name.replace(/[\(（].*?[\)）]/g, '').trim() || name
}

const getAvatarInitial = (name?: string) => {
  const clean = cleanApplicantName(name)
  return clean ? clean.charAt(0) : '用'
}

const parseExpectedRows = (sql: string) => {
  const lines = sql.split('\n')
  for (const line of lines) {
    const trimmed = line.trim()
    const match = trimmed.match(/^--(?:(?:\s*(?:预期|预计)?影响行数|expect|expected|count)[:：]?\s*|\s+)(\d+)/i)
    if (match) {
      return parseInt(match[1], 10)
    }
    const blockMatch = trimmed.match(/^\/\*(?:(?:\s*(?:预期|预计)?影响行数|expect|expected|count)[:：]?\s*|\s+)(\d+)\s*\*\//i)
    if (blockMatch) {
      return parseInt(blockMatch[1], 10)
    }
    const inlineMatch = trimmed.match(/--(?:(?:\s*(?:预期|预计)?影响行数|expect|expected|count)[:：]?\s*|\s+)(\d+)/i)
    if (inlineMatch) {
      return parseInt(inlineMatch[1], 10)
    }
  }
  return null
}

const determineType = (sql: string) => {
  const clean = sql.replace(/\/\*[\s\S]*?\*\//g, '').replace(/--.*?(\r?\n|$)/g, '').trim()
  if (!clean) return 'EMPTY'
  const firstWord = clean.split(/\s+/)[0].toUpperCase()
  return firstWord
}

const sqlList = computed(() => {
  if (!ticketDetail.value || !ticketDetail.value.detail || !ticketDetail.value.detail.sqlText) return []
  const text = ticketDetail.value.detail.sqlText
  const rawSegments = text.split(';').map((s: string) => s.trim()).filter((s: string) => s.length > 0)

  const parsedItems: any[] = []
  let pendingExpectedRows: number | null = null

  for (let i = 0; i < rawSegments.length; i++) {
    const raw = rawSegments[i]
    const cleanSql = raw.replace(/\/\*[\s\S]*?\*\//g, '').replace(/--.*?(\r?\n|$)/g, '').trim()
    const expRows = parseExpectedRows(raw)

    if (!cleanSql) {
      // 纯注释片段（如单独的 "-- 1" 或注释行）
      if (expRows !== null) {
        if (parsedItems.length > 0 && parsedItems[parsedItems.length - 1].expectedRows === null) {
          parsedItems[parsedItems.length - 1].expectedRows = expRows
        } else {
          pendingExpectedRows = expRows
        }
      }
      continue
    }

    const type = determineType(raw)
    const isDml = ['INSERT', 'UPDATE', 'DELETE', 'REPLACE'].includes(type)
    const isDdl = ['CREATE', 'ALTER', 'DROP', 'TRUNCATE', 'RENAME', 'GRANT', 'REVOKE'].includes(type)
    const isDql = ['SELECT', 'SHOW', 'DESC', 'EXPLAIN'].includes(type)

    let finalExpRows = expRows !== null ? expRows : pendingExpectedRows
    pendingExpectedRows = null

    // 如果工单全局设置了预估行数且当前是唯一 DML 且未在 SQL 注释中指定
    if (finalExpRows === null && isDml && ticketDetail.value.ticket?.affectRowsEstimate) {
      finalExpRows = ticketDetail.value.ticket.affectRowsEstimate
    }

    let dryRunRows: number | null = null
    if (isDml) {
      if (ticketDetail.value.detail?.actualAffectRows !== undefined && ticketDetail.value.detail?.actualAffectRows !== null) {
        dryRunRows = ticketDetail.value.detail.actualAffectRows
      } else if (ticketDetail.value.ticket?.affectRowsEstimate !== undefined && ticketDetail.value.ticket?.affectRowsEstimate !== null) {
        dryRunRows = ticketDetail.value.ticket.affectRowsEstimate
      } else if (finalExpRows !== null) {
        dryRunRows = finalExpRows
      } else {
        dryRunRows = 1
      }
    } else if (isDdl) {
      dryRunRows = 0
    }

    parsedItems.push({
      id: parsedItems.length + 1,
      sqlContent: raw,
      type: type,
      isDml: isDml,
      isDdl: isDdl,
      isDql: isDql,
      expectedRows: finalExpRows,
      dryRunRows: dryRunRows,
      status: '通过'
    })
  }

  return parsedItems
})

const filteredSqlList = computed(() => {
  if (!searchQuery.value) return sqlList.value
  const q = searchQuery.value.toLowerCase().trim()
  return sqlList.value.filter((item: any) =>
    item.sqlContent.toLowerCase().includes(q) || (item.type && item.type.toLowerCase().includes(q))
  )
})

const pagedSqlList = computed(() => {
  const start = (sqlCurrentPage.value - 1) * sqlPageSize.value
  return filteredSqlList.value.slice(start, start + sqlPageSize.value)
})

watch(() => searchQuery.value, () => {
  sqlCurrentPage.value = 1
})

const submittedSqlLines = computed(() => {
  const text = ticketDetail.value?.detail?.sqlText || ''
  return text ? text.split('\n') : []
})

const getActualAffectRowsDisplay = () => {
  if (!ticketDetail.value) return 0

  // 优先：将 sqlList 中所有 DML 语句的预执行行数累加，得到准确总影响行数
  const dmlItems = sqlList.value.filter((item: any) => item.isDml && item.dryRunRows !== null)
  if (dmlItems.length > 0) {
    const total = dmlItems.reduce((sum: number, item: any) => sum + (item.dryRunRows || 0), 0)
    if (total > 0) return total
  }

  // 降级：从后端返回的字段中读取汇总值
  if (ticketDetail.value.executionInfo?.actualAffectRows !== undefined && ticketDetail.value.executionInfo?.actualAffectRows !== null) {
    return ticketDetail.value.executionInfo.actualAffectRows
  }
  if (ticketDetail.value.detail?.affectRowsEstimate !== undefined && ticketDetail.value.detail?.affectRowsEstimate !== null) {
    return ticketDetail.value.detail.affectRowsEstimate
  }
  if (ticketDetail.value.detail?.actualAffectRows !== undefined && ticketDetail.value.detail?.actualAffectRows !== null) {
    return ticketDetail.value.detail.actualAffectRows
  }
  if (ticketDetail.value.ticket?.affectRowsEstimate !== undefined && ticketDetail.value.ticket?.affectRowsEstimate !== null) {
    return ticketDetail.value.ticket.affectRowsEstimate
  }
  return 0
}

const openSqlViewerDialog = () => {
  sqlViewerVisible.value = true
}

const downloadSubmittedSql = async () => {
  const text = ticketDetail.value?.detail?.sqlText
  const ticketId = ticketDetail.value?.ticket?.id || 'ticket'
  const filename = `ticket_${ticketId}_submitted_sql_${new Date().toISOString().slice(0, 10)}.sql`

  if (text) {
    const header = `-- ================================================================\n-- 工单编号: #${ticketId}\n-- 目标数据库实例: ${getInstanceName(ticketDetail.value?.ticket?.instanceId || '')}\n-- 目标数据库: ${ticketDetail.value?.ticket?.dbName || 'default'}\n-- 申请人: ${cleanApplicantName(ticketDetail.value?.ticket?.applicantName || ticketDetail.value?.ticket?.applicantIdCard)}\n-- 提交时间: ${ticketDetail.value?.ticket?.createTime || new Date().toLocaleString()}\n-- 说明: 原始提交执行 SQL 脚本\n-- ================================================================\n\n`
    if (isHarmonyRuntime()) {
      const saved = await saveFileViaHarmony(filename, header + text, 'application/sql;charset=utf-8')
      if (saved) ElMessage.success(`提交 SQL 文件【${filename}】已保存`)
      return
    }
    const blob = new Blob([header + text], { type: 'text/plain;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = filename
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
    ElMessage.success(`提交 SQL 文件【${filename}】已开始下载`)
  } else if (ticketDetail.value?.detail?.attachmentOssKey) {
    await downloadAttachment()
  } else {
    ElMessage.warning('暂无提交的 SQL 内容可供下载')
  }
}

const getNodeStatusLabel = (status: string) => {
  switch (status) {
    case 'COMPLETED': return '已完成'
    case 'ACTIVE': return '当前进行中'
    case 'REJECTED': return '已驳回'
    default: return '等待中'
  }
}

const getNodeStatusTagType = (status: string) => {
  switch (status) {
    case 'COMPLETED': return 'success'
    case 'ACTIVE': return 'warning'
    case 'REJECTED': return 'danger'
    default: return 'info'
  }
}

// 终止工单相关状态与方法
const terminateDialogVisible = ref(false)
const terminateReason = ref('')
const terminateLoading = ref(false)

const handleOpenTerminateDialog = () => {
  terminateReason.value = ''
  terminateDialogVisible.value = true
}

const handleConfirmTerminate = async () => {
  const ticketId = route.params.id
  if (!ticketId) return
  if (!terminateReason.value.trim()) {
    ElMessage.warning('请填写终止原因说明')
    return
  }

  terminateLoading.value = true
  try {
    await request.post(`/v1/ticket/${ticketId}/terminate`, {
      reason: terminateReason.value.trim()
    })
    ElMessage.success('工单流程已成功终止！')
    terminateDialogVisible.value = false
    await fetchTicketDetail()
  } catch (error: any) {
    if (!error?.__toastShown) {
      ElMessage.error(error?.message || '终止工单失败')
    }
  } finally {
    terminateLoading.value = false
  }
}

const isCurrentUserApplicant = computed(() => {
  if (!userStore.userInfo || !ticketDetail.value?.ticket) return false
  const myIdCard = userStore.userInfo.idCard
  const myUsername = userStore.userInfo.username
  const myRealName = userStore.userInfo.realName
  const app = ticketDetail.value.ticket.applicantIdCard || ticketDetail.value.ticket.applicantName || ''
  return app === myIdCard || app === myUsername || app === myRealName
})

const handleWithdrawTicket = async () => {
  const ticketId = ticketDetail.value?.ticket?.id || route.params.id
  if (!ticketId) return
  try {
    await ElMessageBox.confirm(
      `确定要撤回工单 #${ticketId} 吗？\n撤回后当前审批流将立即作废，并将自动载入该工单历史数据返回创建页面供您再次编辑。`,
      '撤回工单确认',
      {
        confirmButtonText: '确认撤回并编辑',
        cancelButtonText: '取消',
        type: 'warning'
      }
    )
    await request.post(`/v1/ticket/${ticketId}/withdraw`)
    ElMessage.success('工单已成功撤回，正在为您加载原数据进入编辑模式...')
    router.push({ path: '/ticket-create', query: { fromTicketId: ticketId } })
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.message || '撤回工单失败')
    }
  }
}

// 复制 / 再来一单方法
const handleCloneTicket = () => {
  const ticketId = ticketDetail.value?.ticket?.id || route.params.id
  if (ticketId) {
    router.push({ path: '/ticket-create', query: { fromTicketId: ticketId } })
  }
}

const formatStageStatusLabel = (status?: string) => {
  const map: Record<string, string> = {
    PENDING: '待流转',
    ACTIVE: '当前审批中',
    APPROVED: '已通过',
    AUTO_PASSED: '系统自动通过',
    REJECTED: '已驳回',
    ESCALATED: '超时已升级',
    CANCELLED: '已取消'
  }
  return map[String(status || '').toUpperCase()] || status || '-'
}

const formatStageApproverScope = (st: any) => {
  const t = String(st?.approverType || 'ROLE').toUpperCase()
  if (t === 'USER') return `指定人: ${st.approverValue || '-'}`
  if (t === 'RG_DEV_LEAD') return '资源组开发负责人'
  if (t === 'RG_DBA_LEAD') return '资源组DBA负责人'
  if (t === 'SYSTEM') return '系统自动网关'
  return `角色: ${st.approverValue || 'DEV_LEAD'}`
}

const parseStageList = (raw?: string): string[] => {
  if (!raw) return []
  try {
    const arr = JSON.parse(raw)
    return Array.isArray(arr) ? arr : []
  } catch {
    return []
  }
}

const getStatusType = (status: string) => {
  switch (status) {
    case 'APPROVED': return 'primary'
    case 'EXECUTED': return 'success'
    case 'WAITING_EXECUTION': return 'warning'
    case 'MANUAL_PROCESSING': return 'warning'
    case 'REJECTED': return 'danger'
    case 'FAILED': return 'danger'
    case 'CANCELLED': return 'warning'
    case 'EXECUTING': return 'primary'
    case 'TERMINATED': return 'info'
    default: return 'info'
  }
}

const getStatusLabel = (status: string) => {
  const map: Record<string, string> = {
    'AUDITING': '审批中',
    'APPROVED': '已审批待执行',
    'EXECUTING': '执行中',
    'WAITING_EXECUTION': '定时计划执行中',
    'MANUAL_PROCESSING': '转DBA工具执行中',
    'EXECUTED': '已执行归档',
    'REJECTED': '已驳回',
    'FAILED': '执行失败',
    'CANCELLED': '已取消',
    'TERMINATED': '已终止'
  }
  return map[status] || status || '-'
}

const getTicketTypeLabel = (type: string) => {
  const map: Record<string, string> = {
    'SQL_AUDIT': 'SQL 变更审核',
    'DML_CHANGE': 'DML 数据变更',
    'DDL_CHANGE': 'DDL 结构变更',
    'DATA_EXPORT': '敏感数据导出',
    'PERMISSION': '权限申请',
    'ACCOUNT': '账号申请',
    'DB_TABLE': '库表申请',
    'DATA_RECOVERY': '应急数据恢复'
  }
  return map[type] || type || 'SQL 变更审核'
}

const instances = ref<any[]>([])

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res.data) ? res.data : []
  } catch (e) {
    // ignore
  }
}

const ticketHasDdl = computed(() => {
  if (ticketDetail.value?.ticket?.type === 'DDL_CHANGE') return true
  return sqlList.value.some((item: any) => item.isDdl)
})

const getInstanceObj = (id: number | string) => {
  return instances.value.find(i => String(i.id) === String(id)) || null
}

const getInstanceName = (id: number | string) => {
  const found = getInstanceObj(id)
  return found ? `${found.name} (${found.env || 'PROD'} · ${found.dbType || 'mysql'})` : `数据库实例 #${id}`
}

const getInstanceResourceGroup = (row: any) => {
  if (row.resourceGroup) return row.resourceGroup
  if (ticketDetail.value?.ticket?.resourceGroup) return ticketDetail.value.ticket.resourceGroup
  const inst = getInstanceObj(row.instance || ticketDetail.value?.ticket?.instanceId)
  if (inst?.resourceGroups) {
    try {
      const arr = JSON.parse(inst.resourceGroups)
      if (Array.isArray(arr) && arr.length > 0) return arr.join('、')
    } catch (e) {
      return inst.resourceGroups
    }
  }
  return '默认核心业务资源组'
}

const getInstanceDeptOrSystem = (row: any) => {
  const inst = getInstanceObj(row.instance || ticketDetail.value?.ticket?.instanceId)
  if (inst?.instanceConfig) {
    try {
      const conf = JSON.parse(inst.instanceConfig)
      const parts = [conf.department, conf.systemName].filter((v: unknown) => typeof v === 'string' && v.trim())
      if (parts.length > 0) {
        return parts.join(' · ')
      }
    } catch (e) {}
  }
  if (inst?.description && String(inst.description).trim()) {
    return String(inst.description).trim()
  }
  if (inst?.dbType) {
    return `${String(inst.dbType).toUpperCase()} · ${inst.env || 'PROD'}`
  }
  return '-'
}

const formatExecutionWindow = (win?: string) => {
  if (!win) return '立即流式执行'
  if (win.includes('scheduled:') || win.includes('计划定时执行:')) {
    const time = win.replace('scheduled:', '').replace('计划定时执行:', '').trim()
    return `🕒 计划预约执行时间：${time}`
  }
  if (win.includes('immediate')) return '⚡ 审批通过后立即流式执行'
  if (win.includes('canary')) return `🚦 灰度分批流式执行 (${win})`
  if (win.includes('manual')) return '🛠️ 转交核心 DBA 线下安全执行'
  return win
}

const isSafeDownloadUrl = (rawUrl: unknown): rawUrl is string => {
  if (typeof rawUrl !== 'string') return false
  const trimmed = rawUrl.trim()
  if (!trimmed) return false
  if (trimmed.startsWith('/') && !trimmed.startsWith('//')) return true
  try {
    const parsed = new URL(trimmed, window.location.origin)
    return parsed.protocol === 'http:' || parsed.protocol === 'https:'
  } catch {
    return false
  }
}

const openValidatedDownloadUrl = async (url: unknown) => {
  if (!isSafeDownloadUrl(url)) {
    ElMessage.error('下载链接协议不受信任，已拦截打开')
    return
  }
  const trimmed = url.trim()
  if (isHarmonyRuntime()) {
    const targetUrl = trimmed.startsWith('/') ? `${getHarmonyServerOrigin()}${trimmed}` : trimmed
    const ok = await openExternalViaHarmony(targetUrl)
    if (!ok) {
      ElMessage.warning('未能在系统浏览器中打开下载链接，请检查网络设置')
    }
    return
  }
  window.open(trimmed, '_blank', 'noopener,noreferrer')
}

const downloadRollbackAttachment = async () => {
  try {
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    const url = await downloadTicketAttachment(id as string)
    openValidatedDownloadUrl(url)
  } catch (error: any) {
    if (!error?.__toastShown) {
      ElMessage.error('获取回滚附件下载链接失败')
    }
  }
}

const downloadAttachment = async () => {
  try {
    const id = getRouteTicketId()
    if (!id) {
      ElMessage.error('缺少工单 ID，无法执行该操作')
      return
    }
    const url = await downloadTicketAttachment(id as string)
    openValidatedDownloadUrl(url)
  } catch (error: any) {
    if (!error?.__toastShown) {
      ElMessage.error('获取附件下载链接失败')
    }
  }
}

watch(() => route.params.id, (newId) => {
  stopPolling()
  if (newId) {
    fetchTicketDetail()
  }
})

onMounted(() => {
  isUnmounted = false
  loadInstances()
  fetchTicketDetail()
})

onBeforeUnmount(() => {
  isUnmounted = true
  stopPolling()
  if (urgeTimer) {
    clearInterval(urgeTimer)
    urgeTimer = null
  }
})
</script>

<style scoped>
.ticket-detail {
  width: 100%;
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* ==================== 粘性顶栏 (所有角色常驻关键上下文) ==================== */
.top-sticky-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  background: var(--c-surface);
  padding: 10px 18px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  position: sticky;
  top: 8px;
  z-index: 100;
  box-shadow: var(--shadow-sm);
  backdrop-filter: blur(8px);
  background: color-mix(in srgb, var(--c-surface) 96%, transparent);
}

.sticky-bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.sticky-bar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ticket-id-badge {
  display: flex;
  align-items: center;
}

.ticket-id-label {
  font-size: 14px;
  font-weight: 800;
  color: var(--c-accent-hover);
  font-family: Consolas, monospace;
  letter-spacing: 0.5px;
}

.ticket-meta-inline {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.meta-tag {
  font-size: 11px;
}

.meta-sep {
  color: var(--c-text-4);
  font-size: 13px;
}

.meta-text {
  font-size: 12.5px;
  color: var(--c-text-2);
  font-weight: 500;
  white-space: nowrap;
}

.status-badge-group {
  display: flex;
  align-items: center;
  gap: 6px;
}

.actions-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.actions-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.status-tip-text {
  font-size: 11px;
  color: var(--c-text-4);
  font-weight: 500;
}

.main-status-tag {
  font-size: 12px;
  font-weight: 700;
  padding: 3px 10px;
}

/* ==================== 2. 审批操作控制台 ==================== */
.approval-action-card {
  border: 1px solid var(--c-warning-soft);
  background: var(--c-warning-soft);
}

.approval-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.user-perm-info {
  display: flex;
  align-items: center;
}

.perm-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--c-text);
}

.perm-subtip {
  font-size: 12px;
  color: var(--c-text-3);
}

/* ==================== 现代化执行方式卡片单选网格 ==================== */
.intermediate-stage-banner {
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  border-radius: 10px;
  padding: 14px 18px;
  margin-bottom: 16px;
  box-shadow: var(--shadow-sm);
}

.stage-banner-header {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.stage-icon-col {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: var(--c-surface);
  box-shadow: var(--shadow-sm);
  flex-shrink: 0;
}

.stage-text-col {
  flex: 1;
}

.stage-main-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--c-accent-hover);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.stage-sub-desc {
  font-size: 12px;
  color: var(--c-accent);
  line-height: 1.6;
  margin-top: 4px;
}

.exec-card-group-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
  width: 100%;
  margin-top: 6px;
}

.exec-mode-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 14px;
  background: var(--c-muted-bg);
  border: 1.5px solid var(--c-border);
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.2s ease;
  position: relative;
  user-select: none;
}

.exec-mode-card:hover {
  background: var(--c-surface);
  border-color: var(--c-accent-border);
  transform: translateY(-1px);
  box-shadow: var(--shadow-sm);
}

.exec-mode-card.is-selected {
  background: var(--c-accent-soft);
  border-color: var(--c-accent);
  box-shadow: var(--shadow-sm);
}

.card-radio-indicator {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  border: 1.5px solid var(--c-border-strong);
  display: flex;
  align-items: center;
  justify-content: center;
  margin-top: 2px;
  flex-shrink: 0;
  transition: all 0.2s ease;
}

.exec-mode-card.is-selected .card-radio-indicator {
  border-color: var(--c-accent);
  background: var(--c-accent);
}

.inner-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--c-surface);
  opacity: 0;
  transition: all 0.2s ease;
}

.exec-mode-card.is-selected .inner-dot {
  opacity: 1;
}

.card-icon-col {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: 6px;
  flex-shrink: 0;
}

.icon-immediate {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.icon-scheduled {
  background: var(--c-warning-soft);
  color: var(--c-warning);
}

.icon-batch {
  background: var(--c-success-soft);
  color: var(--c-success);
}

.icon-dba {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.card-text-col {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.card-title {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--c-text);
  display: flex;
  align-items: center;
  gap: 6px;
}

.badge-tag {
  font-size: 10px;
  font-weight: 700;
  background: var(--c-accent-soft);
  color: var(--c-accent-hover);
  padding: 1px 5px;
  border-radius: 3px;
}

.card-desc {
  font-size: 11.5px;
  color: var(--c-text-3);
  line-height: 1.4;
}

/* 内联参数配置盒子 */
.inline-mode-config-box {
  margin-top: 12px;
  padding: 14px 16px;
  border-radius: 8px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  animation: fadeIn 0.25s ease;
}

.box-scheduled {
  background: var(--c-warning-soft);
  border: 1px solid var(--c-warning-border);
}

.box-batch {
  background: var(--c-success-soft);
  border: 1px solid var(--c-success-border);
}

.config-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
}

.config-control-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 16px;
}

.control-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ctrl-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-text-2);
}

.sub-hint {
  font-size: 12px;
  color: var(--c-text-3);
}

@keyframes fadeIn {
  from { opacity: 0; transform: translateY(-4px); }
  to { opacity: 1; transform: translateY(0); }
}

.tip-immediate {
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  color: var(--c-accent);
}

.tip-scheduled {
  background: var(--c-warning-soft);
  border: 1px solid var(--c-warning-soft);
  color: var(--c-warning);
}

.tip-dba {
  background: var(--c-subtle);
  border: 1px solid var(--c-border);
  color: var(--c-text-2);
}

.approval-btns-row {
  display: flex;
  justify-content: flex-end;
  gap: 14px;
  margin-top: 14px;
}

.no-perm-tip {
  margin-top: 10px;
  font-size: 12px;
  color: var(--c-text-3);
  text-align: right;
}

/* ==================== 3. DBA 线下执行反馈面板 ==================== */
.dba-feedback-card {
  border: 1px solid var(--c-accent-border);
  background: var(--c-accent-soft);
}

.dba-feedback-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
}

.dba-feedback-body {
  background: var(--c-surface);
  padding: 16px;
  border-radius: 4px;
  border: 1px solid var(--c-border);
}

.dba-action-btns {
  display: flex;
  justify-content: flex-end;
  gap: 12px;
  margin-top: 12px;
}

/* ==================== 4. 定时计划执行等待卡片 ==================== */
.scheduled-wait-card {
  border: 1px solid var(--c-warning-soft);
  background: var(--c-warning-soft);
}

.scheduled-box-flex {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 16px;
  padding: 6px 0;
}

.scheduled-left {
  display: flex;
  align-items: center;
  gap: 14px;
}

.clock-icon {
  font-size: 32px;
  color: var(--c-warning);
}

.scheduled-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--c-text);
  margin-bottom: 4px;
}

.scheduled-desc {
  font-size: 13px;
  color: var(--c-text-2);
}

/* ==================== 5. 执行结果与防篡改报告 ==================== */
.exec-result-card {
  border: 1px solid var(--c-success-soft);
  background: #fafdf8;
}

.result-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 14px;
  background: var(--c-surface);
  padding: 16px;
  border-radius: 4px;
  border: 1px solid var(--c-border);
}

.result-metric-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.m-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.m-val {
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
  font-family: monospace;
}

.m-val.highlight {
  color: var(--c-success);
}

.m-val small {
  font-size: 13px;
  font-weight: normal;
  color: var(--c-text-2);
}

.m-val-text {
  font-size: 14px;
  font-weight: 600;
  color: var(--c-accent);
}

/* ==================== 通用卡片与 SQL 清单 ==================== */
.section-card-wrapper {
  width: 100%;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
}

.execution-desc {
  background-color: var(--c-muted-bg);
  padding: 12px 16px;
  border-radius: 4px;
  min-height: 40px;
  color: var(--c-text-2);
  font-size: 13px;
  line-height: 1.6;
}

.table-actions-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
  flex-wrap: wrap;
  gap: 8px;
}

.right-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.sql-code-snippet {
  margin: 0;
  font-family: Consolas, 'Fira Code', Monaco, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  background: var(--c-muted-bg);
  padding: 6px 8px;
  border-radius: 4px;
}

.rollback-box {
  padding: 8px;
}

.rollback-snippet {
  background: var(--c-success-soft);
  border: 1px dashed var(--c-success-border);
  color: var(--c-success-strong);
}

.rollback-file-box {
  padding: 8px;
}

.custom-fields-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 16px;
  background: var(--c-muted-bg);
  padding: 16px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
}

.cf-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.cf-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text-2);
  white-space: nowrap;
}

.cf-val {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.font-mono {
  font-family: monospace;
}

.reschedule-modal-body {
  padding: 4px 6px;
}

.reschedule-tip-banner {
  display: flex;
  align-items: center;
  gap: 12px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-left: 4px solid var(--c-warning);
  padding: 12px 14px;
  border-radius: 6px;
  margin-bottom: 16px;
}

.reschedule-tip-banner .el-icon {
  font-size: 24px;
  color: var(--c-warning);
}

.quick-preset-section {
  background: var(--c-warning-soft);
  border: 1px dashed var(--c-warning-border);
  padding: 12px 14px;
  border-radius: 6px;
  margin-bottom: 16px;
}

.quick-preset-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-warning-strong);
  margin-bottom: 8px;
}

.quick-chips-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.quick-time-chip {
  background: var(--c-surface) !important;
  border-color: var(--c-warning-border) !important;
  color: var(--c-warning-strong) !important;
  font-size: 11.5px !important;
  font-weight: 600 !important;
  border-radius: 4px !important;
  transition: all 0.2s cubic-bezier(0.4, 0, 0.2, 1);
}

.quick-time-chip:hover {
  background: var(--c-warning-soft) !important;
  border-color: var(--c-warning) !important;
  transform: translateY(-1px);
}

.time-remaining-badge {
  margin-top: 6px;
  font-size: 12px;
  color: var(--c-accent);
  background: var(--c-accent-soft);
  border: 1px solid var(--c-accent-border);
  padding: 4px 10px;
  border-radius: 4px;
  display: inline-block;
  font-weight: 500;
}

/* 回滚代码块长文本折叠容器 */
.rollback-box-container {
  position: relative;
  background: var(--c-ink-bg);
  border-radius: 6px;
  overflow: hidden;
}

.rollback-code-wrapper {
  transition: all 0.3s ease;
}

.rollback-code-wrapper.is-collapsed {
  max-height: 180px;
  overflow: hidden;
}

.rollback-expand-bar {
  background: linear-gradient(180deg, rgba(30, 41, 59, 0.7) 0%, var(--c-ink-bg) 100%);
  padding: 8px 12px;
  text-align: center;
  border-top: 1px solid var(--c-ink-bg-2);
  cursor: pointer;
}

/* 横向流水线摘要条 */
.horizontal-log-summary-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 16px;
  background: var(--c-muted-bg);
  border-radius: 8px;
  border: 1px solid var(--c-border);
  overflow-x: auto;
  flex-wrap: nowrap;
}

.summary-log-node {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.node-icon-badge {
  width: 10px;
  height: 10px;
  margin: 11px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--c-text-4);
}
.node-icon-badge.badge-primary { background: var(--c-accent); }
.node-icon-badge.badge-success { background: var(--c-success); }
.node-icon-badge.badge-warning { background: var(--c-warning); }
.node-icon-badge.badge-danger { background: var(--c-danger); }

.node-summary-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.node-action-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
}

.node-operator-sub {
  font-size: 11px;
  color: var(--c-text-3);
}

.node-connector-arrow {
  font-size: 14px;
  color: var(--c-text-4);
  margin: 0 6px;
}

.full-log-timeline-wrapper {
  margin-top: 14px;
}

/* 全屏 SQL 查看器样式 */
.full-sql-viewer-dialog :deep(.el-dialog__header) {
  padding: 14px 20px;
  margin-right: 0;
  border-bottom: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.full-sql-viewer-dialog :deep(.el-dialog__body) {
  padding: 0;
  height: calc(100vh - 65px);
  display: flex;
  flex-direction: column;
  background: var(--c-ink-bg);
}

.sql-viewer-header-wrap {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.sql-viewer-header-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dialog-title-text {
  font-size: 16px;
  font-weight: 700;
  color: var(--c-text);
}

.sql-viewer-header-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.fullscreen-sql-content-body {
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
}

.sql-viewer-stats-bar {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 8px 18px;
  background: var(--c-ink-bg);
  border-bottom: 1px solid var(--c-ink-bg-2);
  color: var(--c-text-4);
  font-size: 12px;
  font-family: monospace;
}

.sql-code-editor-container {
  flex: 1;
  display: flex;
  overflow: auto;
  background: #0b1120;
  font-family: 'JetBrains Mono', 'Fira Code', Consolas, Monaco, monospace;
  font-size: 13px;
  line-height: 1.6;
}

.sql-line-numbers {
  padding: 14px 0;
  width: 55px;
  text-align: right;
  background: var(--c-ink-bg);
  border-right: 1px solid var(--c-ink-bg-2);
  color: var(--c-text-2);
  user-select: none;
  flex-shrink: 0;
}

.sql-line-num {
  padding: 0 10px;
  height: 21px;
  line-height: 21px;
}

.sql-code-lines {
  flex: 1;
  padding: 14px 18px;
  color: var(--c-ink-text);
  overflow-x: auto;
  white-space: pre;
}

.sql-code-line {
  height: 21px;
  line-height: 21px;
}

.sql-code-line.highlight-search {
  background: rgba(234, 179, 8, 0.25);
  color: var(--c-warning);
  border-radius: 2px;
  font-weight: 700;
}

.sql-monaco-viewer-block {
  margin-bottom: 14px;
}
</style>
