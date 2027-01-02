<template>
  <div class="zenith-hub-page page-container">
    <!-- 顶部总控栏 -->
    <header class="zhub-hero">
      <div class="zhub-hero-left">
        <div class="zhub-title-row">
          <h2 class="zhub-title">智能治理、零常设特权与安全策略中心</h2>
          <el-tag size="small" type="primary" effect="plain">企业级合规治理台</el-tag>
        </div>
        <p class="zhub-subtitle">
          集中覆盖执行计划退化检测与 Hint 基线固钉、主从复制拓扑与切换就绪度体检、JIT 零常设特权临时授权与会话回放、企业全局变更日历与封网冲突热力图、自定义 SQL 审核规则 DSL 沙盒矩阵，以及 PostgreSQL 行级安全（RLS）可视化策略模拟与工单前镜像快照一键恢复。
        </p>
      </div>
      <div class="zhub-context-bar">
        <el-select
          v-model="selectedInstanceId"
          placeholder="选择目标数据库实例"
          filterable
          style="width: 235px;"
          :loading="instancesLoading"
          @change="handleInstanceChanged"
        >
          <el-option
            v-for="inst in instances"
            :key="inst.id"
            :label="`${inst.name} (${inst.env || 'PROD'} · ${inst.dbType || 'mysql'})`"
            :value="inst.id"
          />
        </el-select>
        <el-select
          v-model="selectedDbName"
          placeholder="选择目标数据库"
          filterable
          clearable
          style="width: 175px;"
          :loading="databasesLoading"
          :disabled="!selectedInstanceId"
          @change="handleDbChanged"
        >
          <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
        </el-select>
        <el-button :icon="Refresh" @click="refreshActiveTab">刷新当前页签</el-button>
      </div>
    </header>

    <el-alert
      v-if="bannerError"
      type="error"
      :title="bannerError"
      show-icon
      closable
      style="margin-bottom: 10px;"
      @close="clearBannerError"
    />

    <el-tabs v-model="activeTab" type="border-card" class="zhub-tabs" @tab-change="handleTabChange">
      <!-- ==================== (1) 执行计划退化检测与 Hint 基线固钉 ==================== -->
      <el-tab-pane label="执行计划退化与 Hint 固钉" name="plan-regression">
        <div class="panel-header-row">
          <div>
            <strong>SQL 执行计划基线监控、退化分级预警与方言原生优化器 Hint 固钉</strong>
            <div class="panel-sub">
              自动提取 SQL 指纹基线并持续比对访问路径（索引退化全表扫描 / 连接顺序反转 / 代价激增 3 倍），一键生成 MySQL / PostgreSQL / Oracle 优化器固钉 Hint。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="planBaselinesLoading" @click="loadPlanBaselines">
              刷新基线列表
            </el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <el-col :xs="24" :lg="10">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>采集基线 / 执行退化比对检测</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" plain :loading="planChecking" @click="recordPlanBaseline">
                      登记新基线
                    </el-button>
                    <el-button size="small" type="primary" :loading="planChecking" @click="checkPlanRegression">
                      执行退化检测
                    </el-button>
                  </div>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-form-item label="目标业务 SQL（支持自动标准化指纹）">
                  <el-input
                    v-model="planForm.sql"
                    type="textarea"
                    :rows="4"
                    class="mono-textarea"
                    placeholder="SELECT id, amount, status FROM orders WHERE user_id = 1001 AND status = 'PAID' ORDER BY created_at DESC LIMIT 50;"
                  />
                </el-form-item>
                <el-row :gutter="10">
                  <el-col :span="12">
                    <el-form-item label="可选：目标表名（用于 Hint 固钉）">
                      <el-input v-model="planForm.tableName" placeholder="如 orders" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="12">
                    <el-form-item label="可选：候选固钉索引名">
                      <el-input v-model="planForm.indexName" placeholder="如 idx_orders_uid_status" />
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="可选：自定义 EXPLAIN 载荷 JSON（离线演练时可粘贴）">
                  <el-input
                    v-model="planForm.explainPayload"
                    type="textarea"
                    :rows="2"
                    class="mono-textarea"
                    placeholder='留空则实时探测目标实例；或粘贴 {"accessType":"ALL","cost":9850.5,"joinOrder":"orders->users"}'
                  />
                </el-form-item>
              </el-form>

              <div v-if="latestPlanCheckResult" class="result-highlight-box">
                <div class="metric-strip">
                  <el-tag size="small" :type="planStatusTag(latestPlanCheckResult.status)" effect="dark">
                    {{ latestPlanCheckResult.status || 'CHECKED' }}
                  </el-tag>
                  <el-tag size="small" :type="regressionTag(latestPlanCheckResult.regressionType)">
                    退化判定：{{ latestPlanCheckResult.regressionType || 'NONE' }}
                  </el-tag>
                  <span class="muted-sub">
                    基线代价 {{ latestPlanCheckResult.baselineCost ?? '-' }} → 最新 {{ latestPlanCheckResult.latestCost ?? '-' }}
                  </span>
                </div>
                <pre v-if="latestPlanCheckResult.pinnedHintSql" class="code-preview">{{ latestPlanCheckResult.pinnedHintSql }}</pre>
              </div>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="14">
            <el-card shadow="never" class="inner-card" v-loading="planBaselinesLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>已纳管 SQL 执行计划基线 ({{ planBaselines.length }})</strong>
                  <span class="muted-sub">对退化基线点击「固钉 Hint」即可生成防退化语句</span>
                </div>
              </template>

              <el-empty
                v-if="!planBaselinesLoading && planBaselines.length === 0"
                description="暂无执行计划基线，请在左侧录入核心 SQL 采集基线"
                :image-size="54"
              />
              <div v-else class="scroll-table-region" role="region" aria-label="执行计划基线列表" tabindex="0">
                <el-table :data="planBaselines" size="small" border stripe max-height="410">
                  <el-table-column prop="dbName" label="数据库" width="110" show-overflow-tooltip />
                  <el-table-column prop="sampleSql" label="示例 SQL" min-width="200" show-overflow-tooltip>
                    <template #default="{ row }">
                      <code class="mono-inline">{{ row.sampleSql }}</code>
                    </template>
                  </el-table-column>
                  <el-table-column label="访问路径对比" width="150">
                    <template #default="{ row }">
                      <span>{{ row.baselineAccessType || '-' }} → <b>{{ row.latestAccessType || row.baselineAccessType || '-' }}</b></span>
                    </template>
                  </el-table-column>
                  <el-table-column label="代价变化" width="125">
                    <template #default="{ row }">
                      {{ row.baselineCost ?? '-' }} → <b>{{ row.latestCost ?? row.baselineCost ?? '-' }}</b>
                    </template>
                  </el-table-column>
                  <el-table-column prop="regressionType" label="退化类型" width="140">
                    <template #default="{ row }">
                      <el-tag size="small" :type="regressionTag(row.regressionType)" effect="plain">
                        {{ row.regressionType || 'NONE' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="status" label="状态" width="98" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="planStatusTag(row.status)">{{ row.status || 'HEALTHY' }}</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="操作" width="115" fixed="right" align="center">
                    <template #default="{ row }">
                      <el-button
                        size="small"
                        type="primary"
                        link
                        :loading="pinningBaselineId === row.id"
                        @click="pinHintForBaseline(row)"
                      >
                        固钉 Hint
                      </el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </div>

              <div v-if="pinnedHintPreviewSql" class="result-highlight-box" style="margin-top: 10px;">
                <div class="card-head-flex" style="margin-bottom: 6px;">
                  <strong>已验证固钉 Hint SQL</strong>
                  <el-button size="small" link type="primary" @click="copyTextQuick(pinnedHintPreviewSql)">
                    复制 Hint SQL
                  </el-button>
                </div>
                <pre class="code-preview">{{ pinnedHintPreviewSql }}</pre>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (2) 主从复制拓扑图谱（SVG 节点连线）与切换就绪度体检 ==================== -->
      <el-tab-pane label="主从拓扑与切换体检" name="replication">
        <div class="panel-header-row">
          <div>
            <strong>主从复制拓扑可视化图谱（Primary → Replica）、延迟监测与高可用切换就绪度体检</strong>
            <div class="panel-sub">
              实时探测 MySQL 复制延迟 / GTID 追平与 PostgreSQL LSN 字节差距、识别从库 <code>read_only</code> 漂移风险，并量化故障切换就绪度评分（0–100）。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" type="primary" :loading="topologyLoading" @click="inspectReplicationTopology">
              立即拓扑体检
            </el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <el-col :xs="24" :lg="16">
            <el-card shadow="never" class="inner-card" v-loading="topologyLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>主从复制拓扑节点连线图 (SVG)</strong>
                  <div class="metric-strip" style="margin-bottom: 0;">
                    <el-tag size="small" type="info">节点数 {{ topologyNodes.length }}</el-tag>
                    <el-tag size="small" :type="Number(topologyData?.maxLagSec ?? 0) > 5 ? 'danger' : 'success'">
                      最大延迟 {{ topologyData?.maxLagSec ?? 0 }}s
                    </el-tag>
                    <el-tag size="small" type="primary" effect="plain">
                      最大字节差 {{ formatBytes(topologyData?.maxLagBytes ?? 0) }}
                    </el-tag>
                  </div>
                </div>
              </template>

              <el-empty
                v-if="!topologyLoading && topologyNodes.length === 0"
                description="点击右上角「立即拓扑体检」扫描当前实例主从复制关系"
                :image-size="56"
              />
              <div v-else class="svg-chart-wrap" role="region" aria-label="主从复制拓扑 SVG 关系图" tabindex="0">
                <svg
                  :viewBox="`0 0 ${topoSvgLayout.width} ${topoSvgLayout.height}`"
                  class="block-svg"
                  role="img"
                  aria-label="主从复制节点连线图谱"
                >
                  <defs>
                    <marker id="topo-arrow-ok" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="#10b981" />
                    </marker>
                    <marker id="topo-arrow-warn" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="#f59e0b" />
                    </marker>
                    <marker id="topo-arrow-err" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                      <path d="M 0 1 L 10 5 L 0 9 z" fill="#ef4444" />
                    </marker>
                  </defs>

                  <!-- 复制连线 -->
                  <g v-for="edge in topoSvgLayout.edges" :key="edge.id">
                    <path
                      :d="edge.pathD"
                      fill="none"
                      :stroke="edge.stroke"
                      stroke-width="2.2"
                      :stroke-dasharray="edge.lagSec > 10 ? '6 4' : undefined"
                      :marker-end="`url(#${edge.markerId})`"
                    />
                    <rect :x="edge.labelX - 58" :y="edge.labelY - 12" width="116" height="22" rx="11" fill="var(--c-surface)" :stroke="edge.stroke" stroke-width="1" />
                    <text :x="edge.labelX" :y="edge.labelY + 3" text-anchor="middle" font-size="10.5" font-weight="600" :fill="edge.stroke">
                      {{ edge.label }}
                    </text>
                  </g>

                  <!-- 节点卡片 -->
                  <g v-for="node in topoSvgLayout.nodes" :key="node.id">
                    <rect
                      :x="node.x"
                      :y="node.y"
                      :width="node.w"
                      :height="node.h"
                      rx="10"
                      fill="var(--c-surface)"
                      :stroke="node.stroke"
                      stroke-width="2"
                    />
                    <rect
                      :x="node.x"
                      :y="node.y"
                      :width="node.w"
                      height="24"
                      rx="10"
                      :fill="node.headerFill"
                    />
                    <text :x="node.x + 12" :y="node.y + 16" font-size="11" font-weight="700" fill="#ffffff">
                      {{ node.roleLabel }} · {{ node.dbType }}
                    </text>
                    <text :x="node.x + 12" :y="node.y + 44" font-size="12.5" font-weight="700" fill="var(--c-text)">
                      {{ node.name }}
                    </text>
                    <text :x="node.x + 12" :y="node.y + 62" font-size="11" font-family="monospace" fill="var(--c-text-3)">
                      {{ node.subtitle }}
                    </text>
                  </g>
                </svg>
              </div>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="8">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <strong>切换就绪度体检评分 (Failover Readiness)</strong>
              </template>

              <div class="readiness-score-box">
                <el-progress
                  type="dashboard"
                  :percentage="failoverScore"
                  :color="failoverScoreColor"
                  :width="148"
                >
                  <template #default="{ percentage }">
                    <div class="score-num">{{ percentage }}</div>
                    <div class="score-sub">切换就绪分</div>
                  </template>
                </el-progress>
                <div class="readiness-summary">
                  {{ topologyData?.summary || '等待拓扑体检结果...' }}
                </div>
              </div>

              <div class="sub-section-title" style="margin-top: 12px;">
                只读漂移与风险预警 ({{ readOnlyDriftWarnings.length }})
              </div>
              <el-alert
                v-if="readOnlyDriftWarnings.length === 0"
                type="success"
                title="未检测到从库 read_only / super_read_only 漂移或严重复制断链"
                show-icon
                :closable="false"
              />
              <div v-else class="warning-stack">
                <el-alert
                  v-for="(w, idx) in readOnlyDriftWarnings"
                  :key="`rw-${idx}`"
                  type="warning"
                  :title="typeof w === 'string' ? w : (w.message || JSON.stringify(w))"
                  show-icon
                  :closable="false"
                />
              </div>
            </el-card>
          </el-col>
        </el-row>

        <el-card v-if="topologyNodes.length > 0" shadow="never" class="inner-card" style="margin-top: 14px;">
          <template #header>
            <strong>拓扑节点明细与同步位点</strong>
          </template>
          <el-table :data="topologyNodes" size="small" border stripe>
            <el-table-column prop="name" label="节点名称" min-width="150" />
            <el-table-column prop="role" label="复制角色" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="isPrimaryRole(row.role) ? 'primary' : 'success'" effect="dark">
                  {{ row.role }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="host" label="连接地址" min-width="150" show-overflow-tooltip />
            <el-table-column label="复制延迟" width="120">
              <template #default="{ row }">
                {{ row.lagSeconds ?? row.lagSec ?? 0 }}s ({{ formatBytes(row.lagBytes ?? 0) }})
              </template>
            </el-table-column>
            <el-table-column prop="gtidOrLsn" label="GTID / LSN 位点" min-width="170" show-overflow-tooltip>
              <template #default="{ row }">
                <code class="mono-inline">{{ row.gtidOrLsn || row.gtidExecuted || row.lsn || '-' }}</code>
              </template>
            </el-table-column>
            <el-table-column label="只读状态" width="110" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.readOnly ? 'success' : (isPrimaryRole(row.role) ? 'info' : 'danger')">
                  {{ row.readOnly ? 'READ_ONLY' : (isPrimaryRole(row.role) ? 'READ_WRITE' : '漂移可写') }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- ==================== (3) JIT 零常设特权临时授权、倒计时与会话回放 ==================== -->
      <el-tab-pane label="JIT 零常设特权与会话回放" name="jit-access">
        <div class="panel-header-row">
          <div>
            <strong>JIT 零常设特权临时授权（15–240 分钟有界令牌）、实时倒计时、一键紧急熔断与会话回放</strong>
            <div class="panel-sub">
              消除长期高危常设账号风险：按需申请限时临时权限，审批后签发一次性加密令牌并全程录制 SQL 会话轨迹，支持毫秒级紧急熔断吊销。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-select v-model="jitStatusFilter" size="small" style="width: 130px;" @change="loadJitGrants">
              <el-option value="" label="全部状态" />
              <el-option value="PENDING" label="待审批" />
              <el-option value="ACTIVE" label="生效中" />
              <el-option value="REVOKED" label="已吊销" />
              <el-option value="EXPIRED" label="已过期" />
            </el-select>
            <el-button size="small" :loading="jitLoading" @click="loadJitGrants">刷新授权单</el-button>
          </div>
        </div>

        <el-alert
          v-if="issuedEphemeralToken"
          type="success"
          show-icon
          closable
          style="margin-bottom: 12px;"
          @close="issuedEphemeralToken = ''"
        >
          <template #title>
            一次性临时特权令牌已签发（仅展示本次，请妥善交付申请人）：
            <code class="mono-inline">{{ issuedEphemeralToken }}</code>
            <el-button size="small" link type="primary" style="margin-left: 8px;" @click="copyTextQuick(issuedEphemeralToken)">
              复制令牌
            </el-button>
          </template>
        </el-alert>

        <el-row :gutter="16">
          <el-col :xs="24" :lg="8">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <strong>发起 JIT 临时特权申请</strong>
              </template>
              <el-form label-position="top" size="small">
                <el-form-item label="特权范围 (Privilege Scope)">
                  <el-select v-model="jitForm.privilegeScope" style="width: 100%;">
                    <el-option value="READ_ONLY" label="限时只读排查 (READ_ONLY)" />
                    <el-option value="DML_WRITE" label="受限应急订正 (DML_WRITE)" />
                    <el-option value="DDL_ADMIN" label="临时结构维护 (DDL_ADMIN)" />
                    <el-option value="EMERGENCY_DBA" label="应急值班特权 (EMERGENCY_DBA)" />
                  </el-select>
                </el-form-item>
                <el-form-item label="有效时长（15 ~ 240 分钟自动回收）">
                  <el-slider v-model="jitForm.durationMinutes" :min="15" :max="240" :step="15" show-input />
                </el-form-item>
                <el-form-item label="目标表白名单（逗号分隔，留空或 * 表示当前库）">
                  <el-input v-model="jitForm.tableScope" placeholder="orders, payment_records" />
                </el-form-item>
                <el-form-item label="申请业务事由（必填）">
                  <el-input
                    v-model="jitForm.reason"
                    type="textarea"
                    :rows="2"
                    placeholder="请填写线上故障工单号、排查范围及预期影响..."
                  />
                </el-form-item>
                <el-button type="primary" size="small" :loading="jitSubmitting" style="width: 100%;" @click="submitJitGrantRequest">
                  提交 JIT 临时特权申请
                </el-button>
              </el-form>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="16">
            <el-card shadow="never" class="inner-card" v-loading="jitLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>JIT 临时授权台账与实时倒计时 ({{ jitGrants.length }})</strong>
                  <span class="muted-sub">到期将自动失效回收，高风险异常可随时点击「紧急熔断吊销」</span>
                </div>
              </template>

              <el-empty v-if="!jitLoading && jitGrants.length === 0" description="暂无 JIT 临时授权记录" :image-size="52" />
              <div v-else class="scroll-table-region" role="region" aria-label="JIT 临时特权授权列表" tabindex="0">
                <el-table :data="jitGrants" size="small" border stripe max-height="390">
                  <el-table-column prop="grantCode" label="授权单号" width="130" show-overflow-tooltip>
                    <template #default="{ row }">
                      <code class="mono-inline">{{ row.grantCode || `#${row.id}` }}</code>
                    </template>
                  </el-table-column>
                  <el-table-column label="申请人 / 库表" min-width="155">
                    <template #default="{ row }">
                      <div><b>{{ row.username }}</b> · {{ row.dbName || '-' }}</div>
                      <div class="muted-sub">{{ row.privilegeScope }} · {{ row.tableScope || '*' }}</div>
                    </template>
                  </el-table-column>
                  <el-table-column prop="status" label="状态" width="96" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="jitStatusTag(row.status)" effect="dark">
                        {{ row.status }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="剩余倒计时" width="115" align="center">
                    <template #default="{ row }">
                      <span v-if="row.status === 'ACTIVE'" class="jit-countdown-pill">
                        {{ formatRemainingCountdown(row.expiresAt) }}
                      </span>
                      <span v-else class="muted-sub">{{ row.durationMinutes }}m</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="reason" label="申请事由" min-width="150" show-overflow-tooltip />
                  <el-table-column label="治理动作" width="215" fixed="right">
                    <template #default="{ row }">
                      <div class="panel-btn-group">
                        <el-button
                          v-if="row.status === 'PENDING'"
                          size="small"
                          type="success"
                          link
                          @click="approveJitGrant(row)"
                        >
                          一键批准
                        </el-button>
                        <el-button
                          v-if="row.status === 'PENDING'"
                          size="small"
                          type="info"
                          link
                          @click="rejectJitGrant(row)"
                        >
                          驳回
                        </el-button>
                        <el-button
                          v-if="row.status === 'ACTIVE'"
                          size="small"
                          type="danger"
                          plain
                          @click="revokeJitGrantNow(row)"
                        >
                          紧急熔断吊销
                        </el-button>
                        <el-button size="small" type="primary" link @click="openJitTranscript(row)">
                          会话回放
                        </el-button>
                      </div>
                    </template>
                  </el-table-column>
                </el-table>
              </div>
            </el-card>
          </el-col>
        </el-row>

        <el-drawer
          v-model="transcriptDrawerVisible"
          :title="`JIT 特权会话审计回放 · ${activeTranscriptGrant?.grantCode || ''}`"
          size="min(620px, 92vw)"
          append-to-body
        >
          <div v-loading="transcriptLoading" class="transcript-box">
            <el-empty v-if="!transcriptLoading && transcriptEntries.length === 0" description="该授权会话暂无已录制的 SQL 执行轨迹" :image-size="52" />
            <div v-else class="transcript-timeline">
              <div v-for="(ev, idx) in transcriptEntries" :key="`tr-${idx}`" class="transcript-item">
                <div class="tr-head">
                  <el-tag size="small" :type="ev.status === 'SUCCESS' || ev.status === 'OK' ? 'success' : 'danger'">
                    {{ ev.status || 'LOG' }}
                  </el-tag>
                  <span class="muted-sub">{{ ev.timestamp || ev.executedAt || '' }} · {{ ev.durationMs ?? 0 }}ms</span>
                </div>
                <pre class="code-preview compact">{{ ev.sql || ev.statement || JSON.stringify(ev) }}</pre>
              </div>
            </div>
          </div>
        </el-drawer>
      </el-tab-pane>

      <!-- ==================== (4) 企业全局变更日历、封网冲突热力图与错峰黄金窗口推荐 ==================== -->
      <el-tab-pane label="变更日历与冲突热力图" name="change-calendar">
        <div class="panel-header-row">
          <div>
            <strong>企业全局变更排期日历、同表碰撞 / 封网冲突热力图与 Top 3 错峰黄金窗口推荐</strong>
            <div class="panel-sub">
              统一汇聚 SQL 变更工单、分片波次、数据归档与节假日封网策略，提前拦截同实例同表并发碰撞并推荐最低风险变更时段。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-date-picker
              v-model="calendarDateRange"
              type="daterange"
              size="small"
              value-format="YYYY-MM-DD"
              start-placeholder="开始日期"
              end-placeholder="结束日期"
              @change="loadChangeCalendar"
            />
            <el-button size="small" type="primary" :loading="calendarLoading" @click="loadChangeCalendar">
              刷新变更日历
            </el-button>
          </div>
        </div>

        <!-- Top 3 推荐错峰黄金窗口 -->
        <div v-if="recommendedWindows.length > 0" class="golden-windows-grid">
          <div v-for="(win, idx) in recommendedWindows.slice(0, 3)" :key="`gw-${idx}`" class="golden-window-card">
            <div class="gw-head">
              <el-tag size="small" type="success" effect="dark">黄金推荐 #{{ idx + 1 }}</el-tag>
              <span class="gw-score">风险分 {{ win.riskScore ?? 0 }}</span>
            </div>
            <div class="gw-time">{{ win.date || win.startTime }} {{ win.timeSlot || win.windowLabel || '' }}</div>
            <div class="muted-sub">{{ win.reason || '无封网重叠且同实例并发变更密度最低' }}</div>
          </div>
        </div>

        <el-row :gutter="16" style="margin-top: 12px;">
          <el-col :xs="24" :lg="14">
            <el-card shadow="never" class="inner-card" v-loading="calendarLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>变更冲突热力图矩阵（按日期 × 时段）</strong>
                  <div class="cal-legend">
                    <span><i class="cal-dot safe" />空闲低风险</span>
                    <span><i class="cal-dot busy" />存在排期</span>
                    <span><i class="cal-dot conflict" />冲突 / 封网重叠</span>
                  </div>
                </div>
              </template>

              <el-empty v-if="!calendarLoading && heatmapSlots.length === 0" description="当前日期区间暂无排期热力槽位" :image-size="52" />
              <div v-else class="cal-heatmap-grid" role="region" aria-label="变更时段冲突热力图" tabindex="0">
                <div
                  v-for="(slot, idx) in heatmapSlots"
                  :key="`hs-${idx}`"
                  class="cal-slot-cell"
                  :class="calendarSlotClass(slot)"
                  :title="`${slot.date || ''} ${slot.hourLabel || slot.slot || `${slot.hour ?? 0}:00`} · 变更数 ${slot.eventCount ?? slot.changeCount ?? slot.count ?? 0}`"
                >
                  <div class="cs-date">{{ slot.date || slot.day || '' }}</div>
                  <div class="cs-hour">{{ slot.hourLabel || slot.slot || `${slot.hour ?? 0}:00` }}</div>
                  <div class="cs-badge">
                    <span v-if="slot.frozen || slot.freezeOverlap || slot.isFreeze">封网</span>
                    <span v-else-if="slot.hasCollision || Number(slot.collisionCount ?? 0) > 0">碰撞 ({{ slot.collisionCount }})</span>
                    <span v-else>{{ slot.eventCount ?? slot.changeCount ?? slot.count ?? 0 }} 项</span>
                  </div>
                </div>
              </div>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="10">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <strong>同表碰撞与封网冲突告警 ({{ calendarConflicts.length }})</strong>
              </template>
              <el-empty v-if="calendarConflicts.length === 0" description="当前窗口无变更碰撞或封网冲突" :image-size="48" />
              <div v-else class="warning-stack">
                <el-alert
                  v-for="(cf, idx) in calendarConflicts"
                  :key="`cf-${idx}`"
                  :type="cf.severity === 'CRITICAL' || cf.severity === 'HIGH' || cf.conflictType === 'FREEZE_WINDOW_OVERLAP' ? 'error' : 'warning'"
                  :title="cf.title || cf.conflictType || '变更窗口冲突'"
                  :description="cf.description || cf.detail || cf.message || JSON.stringify(cf)"
                  show-icon
                  :closable="false"
                />
              </div>

              <div v-if="calendarEvents.length > 0" style="margin-top: 12px;">
                <div class="sub-section-title">近期计划变更清单 ({{ calendarEvents.length }})</div>
                <el-table :data="calendarEvents.slice(0, 12)" size="small" border max-height="220">
                  <el-table-column prop="sourceType" label="类型" width="95" />
                  <el-table-column prop="title" label="变更主题" min-width="145" show-overflow-tooltip />
                  <el-table-column prop="scheduledAt" label="排期时间" width="145" show-overflow-tooltip />
                </el-table>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (5) Policy-as-Code 自定义 SQL 审核规则 DSL 构建器与沙盒矩阵 ==================== -->
      <el-tab-pane label="Policy-as-Code 审核规则 DSL" name="policy-dsl">
        <div class="panel-header-row">
          <div>
            <strong>声明式自定义 SQL 审核规则 DSL 构建器（7 大规则原语）与正反例沙盒测试矩阵</strong>
            <div class="panel-sub">
              无需编写复杂脚本，即可声明强制必备列、最大索引数、VARCHAR 长度上限、IN 项上限、命名正则、禁用语句子句与必备注释策略，并用正反例矩阵一键验真。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="dslRulesLoading" @click="loadDslRules">刷新规则库</el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <el-col :xs="24" :lg="11">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>规则 DSL 可视化构建与正反例沙盒验证</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" type="warning" plain :loading="dslTesting" @click="runDslSandboxMatrix">
                      运行正反例沙盒测试
                    </el-button>
                    <el-button size="small" type="primary" :loading="dslSaving" @click="saveDslRuleNow">
                      保存规则
                    </el-button>
                  </div>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="10">
                    <el-form-item label="规则编码">
                      <el-input v-model="dslForm.ruleCode" placeholder="如 COR_REQ_AUDIT_COLS" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="14">
                    <el-form-item label="规则名称">
                      <el-input v-model="dslForm.title" placeholder="如 建表必须包含 created_at / updated_at" />
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-row :gutter="10">
                  <el-col :span="10">
                    <el-form-item label="DSL 规则原语 (7 类)">
                      <el-select v-model="dslForm.dslKind" style="width: 100%;" @change="applyDslPresetForKind">
                        <el-option v-for="k in DSL_KINDS" :key="k.value" :label="k.label" :value="k.value" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="7">
                    <el-form-item label="严重级别">
                      <el-select v-model="dslForm.severity" style="width: 100%;">
                        <el-option value="BLOCK" label="阻断 (BLOCK)" />
                        <el-option value="WARN" label="告警 (WARN)" />
                        <el-option value="INFO" label="提示 (INFO)" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="7">
                    <el-form-item label="生效环境">
                      <el-select v-model="dslForm.envScope" style="width: 100%;">
                        <el-option value="ALL" label="全环境" />
                        <el-option value="PROD" label="仅生产 (PROD)" />
                        <el-option value="TEST" label="仅测试" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-form-item label="规则 DSL 配置 JSON">
                  <el-input v-model="dslForm.dslConfigJson" type="textarea" :rows="2" class="mono-textarea" />
                </el-form-item>
                <el-form-item label="正例 SQL（预期必须通过 PASS，每行一条）">
                  <el-input v-model="dslForm.positiveSamplesText" type="textarea" :rows="2" class="mono-textarea" />
                </el-form-item>
                <el-form-item label="反例 SQL（预期必须拦截 TRIGGER，每行一条）">
                  <el-input v-model="dslForm.negativeSamplesText" type="textarea" :rows="2" class="mono-textarea" />
                </el-form-item>
              </el-form>

              <div v-if="dslSandboxResult" class="result-highlight-box">
                <div class="metric-strip">
                  <el-tag size="small" :type="dslSandboxResult.allPassed ? 'success' : 'danger'" effect="dark">
                    {{ dslSandboxResult.allPassed ? '正反例测试矩阵全部通过' : '存在未达预期的测试样本' }}
                  </el-tag>
                  <span class="muted-sub">
                    通过 {{ dslSandboxResult.passedSamples ?? dslSandboxResult.passedCount ?? 0 }} / {{ dslSandboxResult.totalSamples ?? dslSandboxResult.totalCount ?? dslSandboxCases.length }}
                  </span>
                </div>
                <el-table v-if="dslSandboxCases.length > 0" :data="dslSandboxCases" size="small" border max-height="190">
                  <el-table-column prop="sampleType" label="类型" width="84" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.sampleType === 'POSITIVE' ? 'success' : 'warning'" effect="plain">
                        {{ row.sampleType === 'POSITIVE' ? '正例' : '反例' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="sql" label="测试 SQL" min-width="180" show-overflow-tooltip />
                  <el-table-column label="验真结果" width="84" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.passed ? 'success' : 'danger'">
                        {{ row.passed ? 'PASS' : 'FAIL' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                </el-table>
              </div>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="13">
            <el-card shadow="never" class="inner-card" v-loading="dslRulesLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>已发布自定义审核 DSL 规则库 ({{ dslRules.length }})</strong>
                  <el-button size="small" plain @click="resetDslForm">新建空白规则</el-button>
                </div>
              </template>

              <el-empty v-if="!dslRulesLoading && dslRules.length === 0" description="暂无自定义 DSL 规则" :image-size="48" />
              <el-table v-else :data="dslRules" size="small" border stripe max-height="255">
                <el-table-column prop="ruleCode" label="规则编码" width="140" show-overflow-tooltip />
                <el-table-column prop="title" label="名称" min-width="150" show-overflow-tooltip />
                <el-table-column prop="dslKind" label="原语类型" width="150" show-overflow-tooltip />
                <el-table-column prop="severity" label="级别" width="90" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.severity === 'BLOCK' || row.severity === 'BLOCKER' ? 'danger' : 'warning'">{{ row.severity }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="沙盒状态" width="90" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.lastTestPassed ? 'success' : 'info'" effect="plain">
                      {{ row.lastTestPassed ? '已验真' : '待验证' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="110" align="center">
                  <template #default="{ row }">
                    <el-button size="small" link type="primary" @click="editDslRule(row)">编辑</el-button>
                    <el-button size="small" link type="danger" @click="deleteDslRule(row)">删除</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>

            <!-- 实时 SQL 规则试算 -->
            <el-card shadow="never" class="inner-card" style="margin-top: 12px;">
              <template #header>
                <div class="card-head-flex">
                  <strong>即时 SQL 规则集试算评估</strong>
                  <el-button size="small" type="primary" :loading="dslEvaluating" @click="evaluateSqlAgainstRules">
                    执行规则评估
                  </el-button>
                </div>
              </template>
              <el-input
                v-model="dslEvalSql"
                type="textarea"
                :rows="2"
                class="mono-textarea"
                placeholder="粘贴待审核 DDL/DML SQL，立即按全部启用的 DSL 规则检验命中结果..."
              />
              <div v-if="dslEvalResult" class="result-highlight-box" style="margin-top: 8px;">
                <div class="metric-strip">
                  <el-tag size="small" :type="dslEvalViolations.length === 0 ? 'success' : 'danger'" effect="dark">
                    {{ dslEvalViolations.length === 0 ? '0 违规 · 审核通过' : `命中 ${dslEvalViolations.length} 条违规` }}
                  </el-tag>
                </div>
                <div v-for="(v, idx) in dslEvalViolations" :key="`ev-${idx}`" class="violation-pill">
                  <el-tag size="small" :type="v.severity === 'BLOCK' || v.severity === 'BLOCKER' ? 'danger' : 'warning'">{{ v.ruleCode || v.dslKind }}</el-tag>
                  <span>{{ v.message || v.detail }}</span>
                </div>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (6) PostgreSQL 行级安全（RLS）策略模拟与工单前镜像快照一键恢复 ==================== -->
      <el-tab-pane label="PG 行级安全与回滚快照恢复" name="rls-rollback">
        <div class="panel-header-row">
          <div>
            <strong>PostgreSQL 行级安全（RLS）多租户零越权模拟与工单前镜像回滚快照一键生成恢复工单</strong>
            <div class="panel-sub">
              在严格事务回滚沙盒中验证不同租户/角色行级可见性并生成标准 RLS DDL；统一审计受保护工单前镜像快照 SHA-256 指纹并一键派生逆向恢复工单。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="rlsLoading" @click="loadRlsPolicies">刷新 RLS 策略</el-button>
            <el-button size="small" :loading="snapshotsLoading" @click="loadRollbackSnapshots">刷新回滚快照</el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <!-- 左：PostgreSQL RLS 设计器与多租户沙盒模拟 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>PostgreSQL 行级安全 (RLS) 策略设计与多租户沙盒模拟</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" type="warning" plain :loading="rlsSimulating" @click="runRlsSimulation">
                      运行多租户模拟
                    </el-button>
                    <el-button size="small" type="primary" :loading="rlsSaving" @click="saveRlsPolicy">
                      生成并保存策略
                    </el-button>
                  </div>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="8">
                    <el-form-item label="Schema">
                      <el-input v-model="rlsForm.schemaName" placeholder="public" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="数据表名">
                      <el-input v-model="rlsForm.tableName" placeholder="orders" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="策略名称">
                      <el-input v-model="rlsForm.policyName" placeholder="tenant_isolation_policy" />
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-row :gutter="10">
                  <el-col :span="10">
                    <el-form-item label="适用命令">
                      <el-select v-model="rlsForm.commandScope" style="width: 100%;">
                        <el-option value="ALL" label="ALL（全读写）" />
                        <el-option value="SELECT" label="SELECT（仅查询）" />
                        <el-option value="INSERT" label="INSERT" />
                        <el-option value="UPDATE" label="UPDATE" />
                        <el-option value="DELETE" label="DELETE" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="14">
                    <el-form-item label="目标角色 (TO)">
                      <el-input v-model="rlsForm.targetRoles" placeholder="app_user, analyst_role" />
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-form-item label="USING 可见性谓词表达式">
                  <el-input v-model="rlsForm.usingExpr" placeholder="tenant_id = current_setting('app.tenant_id', true)" />
                </el-form-item>
                <el-form-item label="WITH CHECK 写入校验表达式">
                  <el-input v-model="rlsForm.withCheckExpr" placeholder="tenant_id = current_setting('app.tenant_id', true)" />
                </el-form-item>
                <el-form-item label="模拟测试租户身份（逗号分隔）">
                  <el-input v-model="rlsForm.personasText" placeholder="tenant_a, tenant_b, tenant_c" />
                </el-form-item>
              </el-form>

              <div v-if="rlsGeneratedDdl" class="result-highlight-box">
                <div class="card-head-flex" style="margin-bottom: 4px;">
                  <strong>生成标准 RLS DDL</strong>
                  <el-button size="small" link type="primary" @click="copyTextQuick(rlsGeneratedDdl)">复制 DDL</el-button>
                </div>
                <pre class="code-preview compact">{{ rlsGeneratedDdl }}</pre>
              </div>

              <div v-if="rlsSimResult" class="result-highlight-box" style="margin-top: 8px;">
                <div class="metric-strip">
                  <el-tag size="small" :type="hasRlsLeakage ? 'danger' : 'success'" effect="dark">
                    {{ hasRlsLeakage ? '发现跨租户泄露风险！' : '零跨租户越权（事务沙盒已回滚验证）' }}
                  </el-tag>
                </div>
                <el-table v-if="rlsSimPersonas.length > 0" :data="rlsSimPersonas" size="small" border max-height="170">
                  <el-table-column prop="tenantId" label="模拟身份" width="120" />
                  <el-table-column prop="visibleRowCount" label="可见行数" width="90" align="center" />
                  <el-table-column label="越权行数" width="90" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="Number(row.leakedRowCount ?? row.leakCount ?? 0) > 0 ? 'danger' : 'success'">
                        {{ row.leakedRowCount ?? row.leakCount ?? 0 }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="验证说明" min-width="140" show-overflow-tooltip>
                    <template #default="{ row }">
                      {{ row.summary || row.note || (row.passed ? '隔离验证通过' : '存在越权风险') }}
                    </template>
                  </el-table-column>
                </el-table>
              </div>

              <el-table v-if="rlsPolicies.length > 0" :data="rlsPolicies.slice(0, 6)" size="small" border style="margin-top: 10px;" max-height="160">
                <el-table-column prop="policyName" label="策略名" min-width="130" />
                <el-table-column label="库表" width="125">
                  <template #default="{ row }">{{ row.schemaName || 'public' }}.{{ row.tableName }}</template>
                </el-table-column>
                <el-table-column prop="commandScope" label="范围" width="76" align="center" />
              </el-table>
            </el-card>
          </el-col>

          <!-- 右：工单前镜像回滚快照与一键生成逆向恢复工单 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card" v-loading="snapshotsLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>工单前镜像回滚快照台账 ({{ rollbackSnapshots.length }})</strong>
                  <div class="panel-btn-group">
                    <el-input
                      v-model="snapshotTicketIdFilter"
                      size="small"
                      placeholder="按工单号筛选"
                      clearable
                      style="width: 120px;"
                      @keyup.enter="loadRollbackSnapshots"
                    />
                    <el-button size="small" plain @click="loadRollbackSnapshots">查询</el-button>
                    <el-button size="small" type="primary" plain @click="captureSnapshotModalVisible = true">
                      手动采集快照
                    </el-button>
                  </div>
                </div>
              </template>

              <el-empty
                v-if="!snapshotsLoading && rollbackSnapshots.length === 0"
                description="暂无工单前镜像回滚快照记录"
                :image-size="52"
              />
              <div v-else class="snapshot-card-list">
                <div v-for="snap in rollbackSnapshots" :key="snap.id" class="snapshot-card">
                  <div class="snap-head">
                    <div class="snap-title-wrap">
                      <strong>工单 #{{ snap.ticketId }} · {{ snap.dbName }}</strong>
                      <el-tag size="small" type="info" effect="plain">备份 {{ snap.backedUpRows ?? 0 }} 行</el-tag>
                      <el-tag
                        v-if="snap.failClosedEnforced"
                        size="small"
                        type="danger"
                        effect="plain"
                      >
                        Fail-Closed 强保护
                      </el-tag>
                      <el-tag size="small" :type="snap.status === 'RESTORE_TICKET_CREATED' ? 'success' : 'primary'">
                        {{ snap.status || 'READY' }}
                      </el-tag>
                    </div>
                    <div class="panel-btn-group">
                      <el-button
                        v-if="snap.restoreTicketId"
                        size="small"
                        type="success"
                        link
                        @click="goToTicketDetail(snap.restoreTicketId)"
                      >
                        查看恢复工单 #{{ snap.restoreTicketId }} →
                      </el-button>
                      <el-button
                        v-else
                        size="small"
                        type="warning"
                        :loading="creatingRestoreId === snap.id"
                        @click="createRestoreTicketFromSnapshot(snap)"
                      >
                        一键生成逆向恢复工单
                      </el-button>
                    </div>
                  </div>
                  <div class="snap-meta">
                    SHA-256 指纹：<code class="mono-inline">{{ snap.snapshotSha256 || '-' }}</code>
                  </div>
                  <pre class="code-preview compact">{{ snap.rollbackSql || '-- 无逆向回滚 SQL' }}</pre>
                </div>
              </div>
            </el-card>
          </el-col>
        </el-row>

        <el-dialog v-model="captureSnapshotModalVisible" title="采集工单变更前镜像回滚快照" width="540px" append-to-body>
          <el-form label-position="top" size="small">
            <el-row :gutter="10">
              <el-col :span="12">
                <el-form-item label="关联工单号 (Ticket ID)">
                  <el-input-number v-model="captureSnapForm.ticketId" :min="1" style="width: 100%;" />
                </el-form-item>
              </el-col>
              <el-col :span="12">
                <el-form-item label="备份行数">
                  <el-input-number v-model="captureSnapForm.backedUpRows" :min="0" style="width: 100%;" />
                </el-form-item>
              </el-col>
            </el-row>
            <el-form-item label="生产 Fail-Closed 保护模式">
              <el-switch v-model="captureSnapForm.failClosedEnforced" active-text="开启（备份失败强制中止变更）" inactive-text="常规模式" />
            </el-form-item>
            <el-form-item label="逆向回滚补偿 SQL">
              <el-input v-model="captureSnapForm.rollbackSql" type="textarea" :rows="4" class="mono-textarea" />
            </el-form-item>
          </el-form>
          <template #footer>
            <el-button @click="captureSnapshotModalVisible = false">取消</el-button>
            <el-button type="primary" :loading="capturingSnap" @click="submitCaptureSnapshot">保存快照</el-button>
          </template>
        </el-dialog>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'

const route = useRoute()
const router = useRouter()

type ZenithTabName =
  | 'plan-regression'
  | 'replication'
  | 'jit-access'
  | 'change-calendar'
  | 'policy-dsl'
  | 'rls-rollback'

const activeTab = ref<ZenithTabName>('plan-regression')
const bannerError = ref('')
const clearBannerError = () => {
  bannerError.value = ''
}

// ==================== 全局实例与数据库上下文 ====================
const instances = ref<any[]>([])
const databases = ref<string[]>([])
const instancesLoading = ref(false)
const databasesLoading = ref(false)
const selectedInstanceId = ref<number | string>('')
const selectedDbName = ref('')

const loadInstances = async () => {
  instancesLoading.value = true
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
    const qInst = route.query.instanceId ? String(route.query.instanceId) : ''
    const matched = qInst ? instances.value.find((x) => String(x.id) === qInst) : instances.value[0]
    if (matched) {
      selectedInstanceId.value = matched.id
      await loadDatabases(matched.id)
    }
  } catch (err: any) {
    bannerError.value = err?.message || '加载数据库实例列表失败'
  } finally {
    instancesLoading.value = false
  }
}

const loadDatabases = async (instanceId: number | string) => {
  if (!instanceId) return
  databasesLoading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(instanceId))}/databases`, {
      silentError: true
    } as any)
    databases.value = Array.isArray(res?.data) ? res.data : []
    const qDb = route.query.dbName ? String(route.query.dbName) : ''
    selectedDbName.value = qDb && databases.value.includes(qDb) ? qDb : (databases.value[0] || '')
  } catch {
    databases.value = []
    selectedDbName.value = ''
  } finally {
    databasesLoading.value = false
  }
}

const handleInstanceChanged = async () => {
  await loadDatabases(selectedInstanceId.value)
  refreshActiveTab()
}

const handleDbChanged = () => {
  refreshActiveTab()
}

const copyTextQuick = async (text: string) => {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.error('复制失败，请手动复制')
  }
}

const formatBytes = (bytes: number): string => {
  const n = Number(bytes || 0)
  if (!Number.isFinite(n) || n <= 0) return '0 B'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(2)} MB`
}

// ==================== (1) 执行计划退化检测与 Hint 基线固钉 ====================
const planBaselines = ref<any[]>([])
const planBaselinesLoading = ref(false)
const planChecking = ref(false)
const pinningBaselineId = ref<number | string | null>(null)
const latestPlanCheckResult = ref<any>(null)
const pinnedHintPreviewSql = ref('')

const planForm = reactive({
  sql: "SELECT id, amount, status FROM orders WHERE user_id = 1001 AND status = 'PAID' ORDER BY created_at DESC LIMIT 50;",
  tableName: 'orders',
  indexName: 'idx_orders_uid_status',
  explainPayload: ''
})

const planStatusTag = (status?: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'REGRESSED') return 'danger'
  if (s === 'PINNED') return 'warning'
  return 'success'
}

const regressionTag = (regType?: string) => {
  const s = String(regType || 'NONE').toUpperCase()
  if (s === 'NONE') return 'success'
  if (s === 'INDEX_TO_FULL_SCAN' || s === 'COST_SPIKE_3X') return 'danger'
  return 'warning'
}

const loadPlanBaselines = async () => {
  planBaselinesLoading.value = true
  try {
    const res: any = await request.get('/api/v1/zenith-gov/plan-baselines', {
      params: { instanceId: selectedInstanceId.value || undefined },
      silentError: true
    } as any)
    planBaselines.value = Array.isArray(res?.data) ? res.data : []
  } catch (err: any) {
    bannerError.value = err?.message || '加载执行计划基线失败'
  } finally {
    planBaselinesLoading.value = false
  }
}

const buildPlanRequestBody = () => {
  const payload: Record<string, any> = {
    instanceId: selectedInstanceId.value || 1,
    dbName: selectedDbName.value || 'default',
    sql: planForm.sql.trim(),
    tableName: planForm.tableName.trim() || undefined,
    indexName: planForm.indexName.trim() || undefined
  }
  if (planForm.explainPayload.trim()) {
    try {
      payload.explainOverride = JSON.parse(planForm.explainPayload.trim())
    } catch {
      payload.rawExplain = planForm.explainPayload.trim()
    }
  }
  return payload
}

const recordPlanBaseline = async () => {
  if (!planForm.sql.trim()) {
    ElMessage.warning('请先输入需要登记基线的 SQL')
    return
  }
  planChecking.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/plan-baselines', buildPlanRequestBody())
    latestPlanCheckResult.value = res?.data || null
    ElMessage.success('已登记/刷新执行计划基线')
    await loadPlanBaselines()
  } finally {
    planChecking.value = false
  }
}

const checkPlanRegression = async () => {
  if (!planForm.sql.trim()) {
    ElMessage.warning('请先输入待检测 SQL')
    return
  }
  planChecking.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/plan-baselines/check', buildPlanRequestBody())
    latestPlanCheckResult.value = res?.data || null
    ElMessage.success('执行计划退化比对完成')
    await loadPlanBaselines()
  } finally {
    planChecking.value = false
  }
}

const pinHintForBaseline = async (row: any) => {
  if (!row?.id) return
  pinningBaselineId.value = row.id
  try {
    const res: any = await request.post(`/api/v1/zenith-gov/plan-baselines/${row.id}/pin-hint`, {
      tableName: planForm.tableName.trim() || undefined,
      indexName: planForm.indexName.trim() || undefined
    })
    pinnedHintPreviewSql.value = res?.data?.pinnedHintSql || res?.data?.hintSql || ''
    ElMessage.success('已生成并固钉优化器 Hint 基线')
    await loadPlanBaselines()
  } finally {
    pinningBaselineId.value = null
  }
}

// ==================== (2) 主从复制拓扑图谱与切换就绪度体检 ====================
const topologyLoading = ref(false)
const topologyData = ref<any>(null)

const topologyNodes = computed<any[]>(() =>
  Array.isArray(topologyData.value?.nodes) ? topologyData.value.nodes : []
)

const topologyEdges = computed<any[]>(() =>
  Array.isArray(topologyData.value?.edges) ? topologyData.value.edges : []
)

const failoverScore = computed(() => {
  const n = Number(topologyData.value?.failoverReadinessScore ?? 0)
  return Math.max(0, Math.min(100, Math.round(Number.isFinite(n) ? n : 0)))
})

const failoverScoreColor = computed(() => {
  if (failoverScore.value >= 80) return '#10b981'
  if (failoverScore.value >= 55) return '#f59e0b'
  return '#ef4444'
})

const readOnlyDriftWarnings = computed<any[]>(() =>
  Array.isArray(topologyData.value?.readOnlyDriftWarnings)
    ? topologyData.value.readOnlyDriftWarnings
    : []
)

const isPrimaryRole = (role?: string): boolean => {
  const r = String(role || '').toUpperCase()
  return r.includes('PRIMARY') || r.includes('MASTER')
}

const topoSvgLayout = computed(() => {
  const rawNodes = topologyNodes.value
  const primaries = rawNodes.filter((n) => isPrimaryRole(n.role))
  const replicas = rawNodes.filter((n) => !isPrimaryRole(n.role))
  const leftList = primaries.length > 0 ? primaries : rawNodes.slice(0, 1)
  const rightList = primaries.length > 0 ? replicas : rawNodes.slice(1)

  const nodeW = 225
  const nodeH = 74
  const gapY = 26
  const maxColCount = Math.max(1, leftList.length, rightList.length)
  const width = 760
  const height = Math.max(210, maxColCount * (nodeH + gapY) + 34)

  const positioned = new Map<string, any>()
  const renderedNodes: any[] = []

  const placeColumn = (list: any[], x: number, isPrim: boolean) => {
    const totalH = list.length * nodeH + Math.max(0, list.length - 1) * gapY
    const startY = Math.max(18, (height - totalH) / 2)
    list.forEach((n, idx) => {
      const id = String(n.id ?? n.instanceId ?? n.name ?? idx)
      const y = startY + idx * (nodeH + gapY)
      const lagSec = Number(n.lagSeconds ?? n.lagSec ?? 0)
      const stroke = isPrim ? '#2563eb' : lagSec > 10 ? '#ef4444' : lagSec > 2 ? '#f59e0b' : '#10b981'
      const item = {
        id,
        x,
        y,
        w: nodeW,
        h: nodeH,
        name: String(n.name || id).slice(0, 22),
        roleLabel: isPrim ? 'PRIMARY' : 'REPLICA',
        dbType: String(n.dbType || 'DB').toUpperCase(),
        subtitle: isPrim ? (n.host || '主库可写节点') : `延迟 ${lagSec}s · ${n.readOnly ? 'RO' : 'RW'}`,
        stroke,
        headerFill: stroke
      }
      positioned.set(id, item)
      renderedNodes.push(item)
    })
  }

  placeColumn(leftList, 28, true)
  placeColumn(rightList, width - nodeW - 28, false)

  const renderedEdges: any[] = []
  const edgeSource =
    topologyEdges.value.length > 0
      ? topologyEdges.value
      : leftList.length > 0
        ? rightList.map((r, idx) => ({
            id: `auto-e-${idx}`,
            from: String(leftList[0].id ?? leftList[0].instanceId ?? leftList[0].name ?? 0),
            to: String(r.id ?? r.instanceId ?? r.name ?? idx),
            lagSec: Number(r.lagSeconds ?? r.lagSec ?? 0),
            lagBytes: Number(r.lagBytes ?? 0)
          }))
        : []

  edgeSource.forEach((e, idx) => {
    const src = positioned.get(String(e.from ?? e.sourceId ?? e.primaryId ?? ''))
    const dst = positioned.get(String(e.to ?? e.targetId ?? e.replicaId ?? ''))
    if (!src || !dst) return
    const x1 = src.x + src.w
    const y1 = src.y + src.h / 2
    const x2 = dst.x
    const y2 = dst.y + dst.h / 2
    const cx = (x1 + x2) / 2
    const lagSec = Number(e.lagSec ?? e.lagSeconds ?? 0)
    const stroke = lagSec > 10 ? '#ef4444' : lagSec > 2 ? '#f59e0b' : '#10b981'
    const markerId = lagSec > 10 ? 'topo-arrow-err' : lagSec > 2 ? 'topo-arrow-warn' : 'topo-arrow-ok'
    renderedEdges.push({
      id: String(e.id || `edge-${idx}`),
      pathD: `M ${x1} ${y1} C ${cx} ${y1}, ${cx} ${y2}, ${x2} ${y2}`,
      labelX: cx,
      labelY: (y1 + y2) / 2,
      lagSec,
      stroke,
      markerId,
      label: `${lagSec}s · ${formatBytes(Number(e.lagBytes ?? 0))}`
    })
  })

  return { width, height, nodes: renderedNodes, edges: renderedEdges }
})

const inspectReplicationTopology = async () => {
  topologyLoading.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/replication/topology', {
      instanceId: selectedInstanceId.value || undefined
    })
    topologyData.value = res?.data || null
  } catch (err: any) {
    bannerError.value = err?.message || '主从拓扑体检失败'
  } finally {
    topologyLoading.value = false
  }
}

// ==================== (3) JIT 零常设特权临时授权、倒计时与会话回放 ====================
const jitGrants = ref<any[]>([])
const jitLoading = ref(false)
const jitSubmitting = ref(false)
const jitStatusFilter = ref('')
const issuedEphemeralToken = ref('')
const nowTickMs = ref(Date.now())
let jitCountdownTimer: ReturnType<typeof setInterval> | null = null

const jitForm = reactive({
  privilegeScope: 'READ_ONLY',
  durationMinutes: 30,
  tableScope: '*',
  reason: ''
})

const transcriptDrawerVisible = ref(false)
const transcriptLoading = ref(false)
const activeTranscriptGrant = ref<any>(null)
const transcriptEntries = ref<any[]>([])

const jitStatusTag = (status?: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'ACTIVE') return 'success'
  if (s === 'PENDING') return 'warning'
  if (s === 'REVOKED' || s === 'REJECTED') return 'danger'
  return 'info'
}

const formatRemainingCountdown = (expiresAt?: string | number): string => {
  if (!expiresAt) return '--:--'
  const ts = typeof expiresAt === 'number' ? expiresAt : Date.parse(String(expiresAt).replace(' ', 'T'))
  if (!Number.isFinite(ts)) return String(expiresAt)
  const diffSec = Math.max(0, Math.floor((ts - nowTickMs.value) / 1000))
  if (diffSec === 0) return '已到期'
  const h = Math.floor(diffSec / 3600)
  const m = Math.floor((diffSec % 3600) / 60)
  const s = diffSec % 60
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m ${String(s).padStart(2, '0')}s`
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

const loadJitGrants = async () => {
  jitLoading.value = true
  try {
    const res: any = await request.get('/api/v1/zenith-gov/jit/grants', {
      params: { status: jitStatusFilter.value || undefined },
      silentError: true
    } as any)
    jitGrants.value = Array.isArray(res?.data) ? res.data : []
  } catch (err: any) {
    bannerError.value = err?.message || '加载 JIT 授权单失败'
  } finally {
    jitLoading.value = false
  }
}

const submitJitGrantRequest = async () => {
  if (!jitForm.reason.trim()) {
    ElMessage.warning('请填写 JIT 临时特权申请事由')
    return
  }
  jitSubmitting.value = true
  try {
    await request.post('/api/v1/zenith-gov/jit/grants', {
      instanceId: selectedInstanceId.value || 1,
      dbName: selectedDbName.value || 'default',
      privilegeScope: jitForm.privilegeScope,
      durationMinutes: jitForm.durationMinutes,
      tableScope: jitForm.tableScope.trim() || '*',
      reason: jitForm.reason.trim()
    })
    jitForm.reason = ''
    ElMessage.success('JIT 临时特权申请已提交，等待管理员/DBA 审批')
    await loadJitGrants()
  } finally {
    jitSubmitting.value = false
  }
}

const approveJitGrant = async (row: any) => {
  try {
    const res: any = await request.post(`/api/v1/zenith-gov/jit/grants/${row.id}/approve`, {
      comment: '控制台一键批准临时特权'
    })
    const tok = res?.data?.ephemeralToken || res?.data?.token || ''
    if (tok) issuedEphemeralToken.value = tok
    ElMessage.success('已批准 JIT 临时特权并启动倒计时')
    await loadJitGrants()
  } catch {
    // handled by request interceptor
  }
}

const rejectJitGrant = async (row: any) => {
  try {
    const { value } = await ElMessageBox.prompt('请输入驳回理由：', '驳回 JIT 特权申请', {
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消',
      inputValue: '申请范围过大，请缩小至单表只读'
    })
    await request.post(`/api/v1/zenith-gov/jit/grants/${row.id}/reject`, { comment: value || '已驳回' })
    ElMessage.success('已驳回该 JIT 申请')
    await loadJitGrants()
  } catch {
    // cancelled
  }
}

const revokeJitGrantNow = async (row: any) => {
  try {
    await ElMessageBox.confirm(
      `确认立即熔断吊销【${row.username}】的临时特权单 ${row.grantCode || `#${row.id}`}？该操作立即生效且不可恢复。`,
      '紧急熔断吊销确认',
      { type: 'warning', confirmButtonText: '立即熔断吊销', cancelButtonText: '取消' }
    )
    await request.post(`/api/v1/zenith-gov/jit/grants/${row.id}/revoke`, {
      reason: '安全值班人员紧急熔断吊销'
    })
    ElMessage.success('已立即熔断吊销临时特权')
    await loadJitGrants()
  } catch {
    // cancelled
  }
}

const openJitTranscript = async (row: any) => {
  activeTranscriptGrant.value = row
  transcriptDrawerVisible.value = true
  transcriptLoading.value = true
  try {
    const res: any = await request.get(`/api/v1/zenith-gov/jit/grants/${row.id}/transcript`, {
      silentError: true
    } as any)
    const d = res?.data
    transcriptEntries.value = Array.isArray(d) ? d : Array.isArray(d?.entries) ? d.entries : Array.isArray(d?.transcript) ? d.transcript : []
  } catch {
    transcriptEntries.value = []
  } finally {
    transcriptLoading.value = false
  }
}

// ==================== (4) 企业全局变更日历、封网冲突热力图与错峰黄金窗口推荐 ====================
const calendarLoading = ref(false)
const calendarData = ref<any>(null)

const todayIso = () => {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
const addDaysIso = (days: number) => {
  const d = new Date(Date.now() + days * 86400000)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

const calendarDateRange = ref<[string, string]>([todayIso(), addDaysIso(7)])

const heatmapSlots = computed<any[]>(() =>
  Array.isArray(calendarData.value?.heatmapSlots)
    ? calendarData.value.heatmapSlots
    : Array.isArray(calendarData.value?.heatmap)
      ? calendarData.value.heatmap
      : []
)

const calendarConflicts = computed<any[]>(() =>
  Array.isArray(calendarData.value?.conflicts) ? calendarData.value.conflicts : []
)

const recommendedWindows = computed<any[]>(() =>
  Array.isArray(calendarData.value?.recommendedWindows)
    ? calendarData.value.recommendedWindows
    : Array.isArray(calendarData.value?.goldenWindows)
      ? calendarData.value.goldenWindows
      : []
)

const calendarEvents = computed<any[]>(() =>
  Array.isArray(calendarData.value?.events) ? calendarData.value.events : []
)

const calendarSlotClass = (slot: any) => {
  if (
    slot.frozen ||
    slot.freezeOverlap ||
    slot.isFreeze ||
    slot.hasCollision ||
    Number(slot.collisionCount ?? 0) > 0
  ) {
    return 'is-conflict'
  }
  if (Number(slot.eventCount ?? slot.changeCount ?? slot.count ?? 0) > 0) return 'is-busy'
  return 'is-safe'
}

const loadChangeCalendar = async () => {
  calendarLoading.value = true
  try {
    const [startDate, endDate] = calendarDateRange.value || [todayIso(), addDaysIso(7)]
    const res: any = await request.get('/api/v1/zenith-gov/change-calendar', {
      params: {
        startDate,
        endDate,
        instanceId: selectedInstanceId.value || undefined
      },
      silentError: true
    } as any)
    calendarData.value = res?.data || null
  } catch (err: any) {
    bannerError.value = err?.message || '加载变更日历失败'
  } finally {
    calendarLoading.value = false
  }
}

// ==================== (5) Policy-as-Code 自定义 SQL 审核规则 DSL 构建器与沙盒矩阵 ====================
const DSL_KINDS = [
  { value: 'TABLE_REQUIRED_COLUMNS', label: '建表必备审计列 (TABLE_REQUIRED_COLUMNS)' },
  { value: 'MAX_INDEX_COUNT', label: '单表索引上限 (MAX_INDEX_COUNT)' },
  { value: 'MAX_VARCHAR_LEN', label: 'VARCHAR 长度上限 (MAX_VARCHAR_LEN)' },
  { value: 'MAX_IN_ITEMS', label: 'IN 条件项数上限 (MAX_IN_ITEMS)' },
  { value: 'NAMING_REGEX', label: '表/列命名正则规范 (NAMING_REGEX)' },
  { value: 'FORBIDDEN_AST_CLAUSE', label: '禁用 SQL 语法子句 (FORBIDDEN_AST_CLAUSE)' },
  { value: 'REQUIRE_COMMENT', label: '强制表/字段注释 (REQUIRE_COMMENT)' }
]

const dslRules = ref<any[]>([])
const dslRulesLoading = ref(false)
const dslSaving = ref(false)
const dslTesting = ref(false)
const dslEvaluating = ref(false)
const dslSandboxResult = ref<any>(null)
const dslEvalSql = ref('CREATE TABLE bad_table (id BIGINT PRIMARY KEY, name VARCHAR(2000));')
const dslEvalResult = ref<any>(null)

const dslForm = reactive({
  id: null as number | null,
  ruleCode: 'CORP_REQ_AUDIT_COLS',
  title: '核心业务表必须包含 created_at 与 updated_at',
  category: 'DDL',
  severity: 'BLOCK',
  envScope: 'PROD',
  dslKind: 'TABLE_REQUIRED_COLUMNS',
  dslConfigJson: '{"requiredColumns":["created_at","updated_at"]}',
  positiveSamplesText: 'CREATE TABLE orders (id BIGINT PRIMARY KEY, created_at DATETIME, updated_at DATETIME);',
  negativeSamplesText: 'CREATE TABLE orders (id BIGINT PRIMARY KEY, amount DECIMAL(10,2));'
})

const dslSandboxCases = computed<any[]>(() => {
  const r = dslSandboxResult.value
  if (!r) return []
  if (Array.isArray(r.positiveResults) || Array.isArray(r.negativeResults)) {
    return [
      ...(Array.isArray(r.positiveResults) ? r.positiveResults : []),
      ...(Array.isArray(r.negativeResults) ? r.negativeResults : [])
    ]
  }
  if (Array.isArray(r.cases)) return r.cases
  if (Array.isArray(r.results)) return r.results
  return []
})

const dslEvalViolations = computed<any[]>(() => {
  const r = dslEvalResult.value
  if (!r) return []
  return Array.isArray(r.violations) ? r.violations : Array.isArray(r) ? r : []
})

const applyDslPresetForKind = () => {
  const presets: Record<string, { cfg: string; pos: string; neg: string }> = {
    TABLE_REQUIRED_COLUMNS: {
      cfg: '{"requiredColumns":["created_at","updated_at"]}',
      pos: 'CREATE TABLE t_demo (id BIGINT, created_at DATETIME, updated_at DATETIME);',
      neg: 'CREATE TABLE t_demo (id BIGINT, title VARCHAR(64));'
    },
    MAX_INDEX_COUNT: {
      cfg: '{"maxIndexes":5}',
      pos: 'CREATE TABLE t_ok (id BIGINT PRIMARY KEY, a INT, KEY idx_a (a));',
      neg: 'CREATE TABLE t_many (id BIGINT PRIMARY KEY, a INT, b INT, c INT, d INT, e INT, f INT, KEY k1(a), KEY k2(b), KEY k3(c), KEY k4(d), KEY k5(e), KEY k6(f));'
    },
    MAX_VARCHAR_LEN: {
      cfg: '{"maxLength":512}',
      pos: 'CREATE TABLE t_ok (id BIGINT, title VARCHAR(128));',
      neg: 'CREATE TABLE t_big (id BIGINT, payload VARCHAR(4096));'
    },
    MAX_IN_ITEMS: {
      cfg: '{"maxItems":5}',
      pos: 'SELECT * FROM orders WHERE id IN (1, 2, 3);',
      neg: 'SELECT * FROM orders WHERE id IN (1, 2, 3, 4, 5, 6, 7);'
    },
    NAMING_REGEX: {
      cfg: '{"pattern":"^[a-z][a-z0-9_]*$"}',
      pos: 'CREATE TABLE user_orders (id BIGINT);',
      neg: 'CREATE TABLE UserOrdersBad (id BIGINT);'
    },
    FORBIDDEN_AST_CLAUSE: {
      cfg: '{"clauses":["SELECT_STAR","CROSS_JOIN"]}',
      pos: 'SELECT id, status FROM orders WHERE id = 1;',
      neg: 'SELECT * FROM orders;'
    },
    REQUIRE_COMMENT: {
      cfg: '{"requireTableComment":true}',
      pos: "CREATE TABLE orders (id BIGINT COMMENT '主键') COMMENT='订单表';",
      neg: 'CREATE TABLE orders (id BIGINT);'
    }
  }
  const hit = presets[dslForm.dslKind]
  if (hit) {
    dslForm.dslConfigJson = hit.cfg
    dslForm.positiveSamplesText = hit.pos
    dslForm.negativeSamplesText = hit.neg
  }
}

const resetDslForm = () => {
  dslForm.id = null
  dslForm.ruleCode = ''
  dslForm.title = ''
  dslSandboxResult.value = null
}

const editDslRule = (row: any) => {
  dslForm.id = row.id ?? null
  dslForm.ruleCode = row.ruleCode || ''
  dslForm.title = row.title || ''
  dslForm.category = row.category || 'DDL'
  dslForm.severity = row.severity || 'WARN'
  dslForm.envScope = row.envScope || 'ALL'
  dslForm.dslKind = row.dslKind || 'TABLE_REQUIRED_COLUMNS'
  dslForm.dslConfigJson = typeof row.dslConfigJson === 'string' ? row.dslConfigJson : JSON.stringify(row.dslConfig || {})
  const posArr = Array.isArray(row.positiveSamples) ? row.positiveSamples : safeJsonArray(row.positiveSamplesJson)
  const negArr = Array.isArray(row.negativeSamples) ? row.negativeSamples : safeJsonArray(row.negativeSamplesJson)
  dslForm.positiveSamplesText = posArr.join('\n')
  dslForm.negativeSamplesText = negArr.join('\n')
}

const safeJsonArray = (raw: unknown): string[] => {
  if (Array.isArray(raw)) return raw.map(String)
  if (typeof raw !== 'string' || !raw.trim()) return []
  try {
    const parsed = JSON.parse(raw)
    return Array.isArray(parsed) ? parsed.map(String) : []
  } catch {
    return []
  }
}

const buildDslPayload = () => {
  let dslConfig: any = {}
  try {
    dslConfig = JSON.parse(dslForm.dslConfigJson || '{}')
  } catch {
    dslConfig = {}
  }
  return {
    id: dslForm.id || undefined,
    ruleCode: dslForm.ruleCode.trim(),
    title: dslForm.title.trim(),
    category: dslForm.category,
    severity: dslForm.severity,
    envScope: dslForm.envScope,
    dslKind: dslForm.dslKind,
    dslConfigJson: dslForm.dslConfigJson,
    dslConfig,
    positiveSamples: dslForm.positiveSamplesText.split(/\r?\n/).map((s) => s.trim()).filter(Boolean),
    negativeSamples: dslForm.negativeSamplesText.split(/\r?\n/).map((s) => s.trim()).filter(Boolean),
    enabled: 1
  }
}

const loadDslRules = async () => {
  dslRulesLoading.value = true
  try {
    const res: any = await request.get('/api/v1/zenith-gov/policy-dsl/rules', { silentError: true } as any)
    dslRules.value = Array.isArray(res?.data) ? res.data : []
  } catch (err: any) {
    bannerError.value = err?.message || '加载自定义审核规则库失败'
  } finally {
    dslRulesLoading.value = false
  }
}

const saveDslRuleNow = async () => {
  if (!dslForm.ruleCode.trim() || !dslForm.title.trim()) {
    ElMessage.warning('请填写规则编码和规则名称')
    return
  }
  dslSaving.value = true
  try {
    await request.post('/api/v1/zenith-gov/policy-dsl/rules', buildDslPayload())
    ElMessage.success('已保存自定义审核 DSL 规则')
    await loadDslRules()
  } finally {
    dslSaving.value = false
  }
}

const deleteDslRule = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认删除审核规则【${row.title || row.ruleCode}】？`, '删除规则确认', {
      type: 'warning'
    })
    await request.delete(`/api/v1/zenith-gov/policy-dsl/rules/${row.id}`)
    ElMessage.success('已删除审核规则')
    await loadDslRules()
  } catch {
    // cancelled
  }
}

const runDslSandboxMatrix = async () => {
  dslTesting.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/policy-dsl/sandbox-test', buildDslPayload())
    dslSandboxResult.value = res?.data || null
    ElMessage.success('正反例沙盒测试执行完成')
    await loadDslRules()
  } finally {
    dslTesting.value = false
  }
}

const evaluateSqlAgainstRules = async () => {
  if (!dslEvalSql.value.trim()) {
    ElMessage.warning('请输入待评估 SQL')
    return
  }
  dslEvaluating.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/policy-dsl/evaluate', {
      sql: dslEvalSql.value.trim(),
      env: dslForm.envScope || 'PROD'
    })
    dslEvalResult.value = res?.data || null
  } finally {
    dslEvaluating.value = false
  }
}

// ==================== (6) PostgreSQL 行级安全（RLS）模拟与工单前镜像快照恢复 ====================
const rlsPolicies = ref<any[]>([])
const rlsLoading = ref(false)
const rlsSaving = ref(false)
const rlsSimulating = ref(false)
const rlsGeneratedDdl = ref('')
const rlsSimResult = ref<any>(null)

const rlsForm = reactive({
  schemaName: 'public',
  tableName: 'orders',
  policyName: 'tenant_isolation_policy',
  commandScope: 'ALL',
  targetRoles: 'app_user',
  usingExpr: "tenant_id = current_setting('app.tenant_id', true)",
  withCheckExpr: "tenant_id = current_setting('app.tenant_id', true)",
  personasText: 'tenant_a, tenant_b'
})

const rlsSimPersonas = computed<any[]>(() => {
  const r = rlsSimResult.value
  if (!r) return []
  return Array.isArray(r.personas) ? r.personas : Array.isArray(r.results) ? r.results : []
})

const hasRlsLeakage = computed(() => {
  const r = rlsSimResult.value
  if (!r) return false
  if (r.zeroLeakageProven === false) return true
  if (Number(r.totalLeakedRows ?? 0) > 0) return true
  return Boolean(r.crossTenantLeakDetected)
})

const loadRlsPolicies = async () => {
  rlsLoading.value = true
  try {
    const res: any = await request.get('/api/v1/zenith-gov/rls/policies', {
      params: { instanceId: selectedInstanceId.value || undefined },
      silentError: true
    } as any)
    rlsPolicies.value = Array.isArray(res?.data) ? res.data : []
  } finally {
    rlsLoading.value = false
  }
}

const saveRlsPolicy = async () => {
  if (!rlsForm.tableName.trim() || !rlsForm.policyName.trim()) {
    ElMessage.warning('请填写表名与 RLS 策略名')
    return
  }
  rlsSaving.value = true
  try {
    const res: any = await request.post('/api/v1/zenith-gov/rls/policies', {
      instanceId: selectedInstanceId.value || 1,
      dbName: selectedDbName.value || 'postgres',
      schemaName: rlsForm.schemaName.trim() || 'public',
      tableName: rlsForm.tableName.trim(),
      policyName: rlsForm.policyName.trim(),
      commandScope: rlsForm.commandScope,
      targetRoles: rlsForm.targetRoles.trim(),
      usingExpr: rlsForm.usingExpr.trim(),
      withCheckExpr: rlsForm.withCheckExpr.trim()
    })
    rlsGeneratedDdl.value = res?.data?.generatedDdl || ''
    ElMessage.success('已生成并保存 PostgreSQL 行级安全策略')
    await loadRlsPolicies()
  } finally {
    rlsSaving.value = false
  }
}

const runRlsSimulation = async () => {
  rlsSimulating.value = true
  try {
    const personas = rlsForm.personasText
      .split(/[,，\s]+/)
      .map((s) => s.trim())
      .filter(Boolean)
      .map((tenantId) => ({ tenantId, role: rlsForm.targetRoles.split(',')[0]?.trim() || 'app_user' }))
    const res: any = await request.post('/api/v1/zenith-gov/rls/simulate', {
      instanceId: selectedInstanceId.value || 1,
      dbName: selectedDbName.value || 'postgres',
      schemaName: rlsForm.schemaName.trim() || 'public',
      tableName: rlsForm.tableName.trim() || 'orders',
      usingExpr: rlsForm.usingExpr.trim(),
      personas
    })
    rlsSimResult.value = res?.data || null
    ElMessage.success('已完成多租户行级可见性沙盒模拟（事务已安全回滚）')
  } finally {
    rlsSimulating.value = false
  }
}

const rollbackSnapshots = ref<any[]>([])
const snapshotsLoading = ref(false)
const snapshotTicketIdFilter = ref('')
const creatingRestoreId = ref<number | string | null>(null)
const captureSnapshotModalVisible = ref(false)
const capturingSnap = ref(false)

const captureSnapForm = reactive({
  ticketId: 1001,
  backedUpRows: 12,
  failClosedEnforced: true,
  rollbackSql: "UPDATE orders SET status = 'PAID' WHERE id = 1001;"
})

const loadRollbackSnapshots = async () => {
  snapshotsLoading.value = true
  try {
    const tid = snapshotTicketIdFilter.value.trim()
    const res: any = await request.get('/api/v1/zenith-gov/rollback-snapshots', {
      params: { ticketId: tid ? Number(tid) : undefined },
      silentError: true
    } as any)
    rollbackSnapshots.value = Array.isArray(res?.data) ? res.data : []
  } finally {
    snapshotsLoading.value = false
  }
}

const submitCaptureSnapshot = async () => {
  if (!captureSnapForm.rollbackSql.trim()) {
    ElMessage.warning('请填写逆向回滚 SQL')
    return
  }
  capturingSnap.value = true
  try {
    await request.post('/api/v1/zenith-gov/rollback-snapshots', {
      ticketId: captureSnapForm.ticketId,
      instanceId: selectedInstanceId.value || 1,
      dbName: selectedDbName.value || 'default',
      backedUpRows: captureSnapForm.backedUpRows,
      failClosedEnforced: captureSnapForm.failClosedEnforced,
      rollbackSql: captureSnapForm.rollbackSql.trim()
    })
    captureSnapshotModalVisible.value = false
    ElMessage.success('已持久化前镜像回滚快照与 SHA-256 指纹')
    await loadRollbackSnapshots()
  } finally {
    capturingSnap.value = false
  }
}

const createRestoreTicketFromSnapshot = async (snap: any) => {
  if (!snap?.id) return
  creatingRestoreId.value = snap.id
  try {
    const res: any = await request.post(`/api/v1/zenith-gov/rollback-snapshots/${snap.id}/create-restore-ticket`, {})
    const restoreId = res?.data?.restoreTicketId || res?.data?.ticketId
    ElMessage.success(restoreId ? `已生成逆向恢复工单 #${restoreId}` : '已成功生成逆向恢复工单')
    await loadRollbackSnapshots()
  } finally {
    creatingRestoreId.value = null
  }
}

const goToTicketDetail = (ticketId: number | string) => {
  router.push(`/ticket/${ticketId}`)
}

// ==================== 页签切换与生命周期 ====================
const refreshActiveTab = () => {
  clearBannerError()
  if (activeTab.value === 'plan-regression') void loadPlanBaselines()
  else if (activeTab.value === 'replication') void inspectReplicationTopology()
  else if (activeTab.value === 'jit-access') void loadJitGrants()
  else if (activeTab.value === 'change-calendar') void loadChangeCalendar()
  else if (activeTab.value === 'policy-dsl') void loadDslRules()
  else if (activeTab.value === 'rls-rollback') {
    void loadRlsPolicies()
    void loadRollbackSnapshots()
  }
}

const handleTabChange = () => {
  refreshActiveTab()
}

onMounted(async () => {
  const qTab = String(route.query.tab || '')
  if (
    ['plan-regression', 'replication', 'jit-access', 'change-calendar', 'policy-dsl', 'rls-rollback'].includes(
      qTab
    )
  ) {
    activeTab.value = qTab as ZenithTabName
  }
  jitCountdownTimer = setInterval(() => {
    nowTickMs.value = Date.now()
  }, 1000)
  await loadInstances()
  refreshActiveTab()
})

onBeforeUnmount(() => {
  if (jitCountdownTimer !== null) {
    clearInterval(jitCountdownTimer)
    jitCountdownTimer = null
  }
})
</script>

<style scoped>
.zenith-hub-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-inline-size: 0;
}

.zhub-hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 16px;
  padding: 16px 20px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
}

.zhub-hero-left {
  flex: 1 1 420px;
  min-inline-size: 0;
}

.zhub-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.zhub-title {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--c-text);
}

.zhub-subtitle {
  margin: 6px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--c-text-3);
}

.zhub-context-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.panel-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}

.panel-sub {
  font-size: 12px;
  color: var(--c-text-3);
  margin-top: 3px;
  line-height: 1.5;
}

.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.inner-card {
  border-radius: 8px;
}

.card-head-flex {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mono-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12.5px;
}

.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
}

.muted-sub {
  font-size: 12px;
  color: var(--c-text-3);
}

.metric-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.result-highlight-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.code-preview {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  line-height: 1.45;
  white-space: pre-wrap;
  word-break: break-all;
  max-block-size: 210px;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.code-preview.compact {
  max-block-size: 135px;
}

.scroll-table-region {
  overflow-x: auto;
  overscroll-behavior: contain;
}

.svg-chart-wrap {
  overflow-x: auto;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
  padding: 10px;
}

.block-svg {
  display: block;
  width: 100%;
  min-width: 580px;
  height: auto;
}

.readiness-score-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 8px 0;
}

.score-num {
  font-size: 26px;
  font-weight: 700;
  color: var(--c-text);
}

.score-sub {
  font-size: 11.5px;
  color: var(--c-text-3);
}

.readiness-summary {
  font-size: 12.5px;
  color: var(--c-text-2);
  text-align: center;
  line-height: 1.5;
}

.sub-section-title {
  font-size: 12.5px;
  font-weight: 600;
  margin-bottom: 6px;
  color: var(--c-text-2);
}

.warning-stack {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.jit-countdown-pill {
  display: inline-block;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--c-warning-soft);
  color: var(--c-warning);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.transcript-box {
  min-height: 120px;
}

.transcript-timeline {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.transcript-item {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--c-muted-bg);
}

.tr-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
}

.golden-windows-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
  gap: 12px;
}

.golden-window-card {
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--c-success-border);
  background: var(--c-success-soft);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.gw-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.gw-score {
  font-size: 12px;
  font-weight: 700;
  color: var(--c-success);
}

.gw-time {
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}

.cal-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: var(--c-text-2);
}

.cal-dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 2px;
  margin-right: 4px;
}

.cal-dot.safe { background: #10b981; }
.cal-dot.busy { background: #f59e0b; }
.cal-dot.conflict { background: #ef4444; }

.cal-heatmap-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(112px, 1fr));
  gap: 8px;
  max-block-size: 360px;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.cal-slot-cell {
  padding: 8px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 11.5px;
}

.cal-slot-cell.is-safe {
  background: color-mix(in srgb, var(--c-success-soft) 70%, var(--c-surface));
  border-color: var(--c-success-border);
}

.cal-slot-cell.is-busy {
  background: color-mix(in srgb, var(--c-warning-soft) 80%, var(--c-surface));
  border-color: var(--c-warning-border);
}

.cal-slot-cell.is-conflict {
  background: color-mix(in srgb, var(--c-danger-soft) 85%, var(--c-surface));
  border-color: var(--c-danger-border);
}

.cs-date {
  font-weight: 600;
  color: var(--c-text);
}

.cs-hour {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  color: var(--c-text-3);
}

.cs-badge {
  font-weight: 700;
  color: var(--c-text-2);
}

.violation-pill {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 8px;
  margin-top: 6px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-danger-border);
  font-size: 12px;
}

.snapshot-card-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-block-size: 560px;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.snapshot-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-muted-bg);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.snap-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.snap-title-wrap {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.snap-meta {
  font-size: 11.5px;
  color: var(--c-text-3);
  word-break: break-all;
}
</style>
