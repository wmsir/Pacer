<template>
  <main class="compliance-page page-container" aria-labelledby="compliance-heading">
    <!-- 顶部标题与全局动作栏 -->
    <header class="cc-hero">
      <div class="cc-hero-left">
        <div class="cc-title-row">
          <h1 id="compliance-heading" class="cc-title">安全合规治理中心</h1>
          <el-tag size="small" type="primary" effect="plain">企业级合规基线</el-tag>
          <el-tag
            v-if="triadConfig.triadEnabled"
            size="small"
            type="success"
            effect="light"
          >
            三员分立已启用
          </el-tag>
          <el-tag
            v-if="triadConfig.stepUpMfaEnabled"
            size="small"
            type="warning"
            effect="light"
          >
            高危二次核验生效中
          </el-tag>
        </div>
        <p class="cc-subtitle">
          集中治理三员分立与高危二次核验、防拖库敏感行配额与盲水印溯源、SCIM 身份生命周期联动、密钥版本在线无感轮换及审计实时外发通道。
        </p>
      </div>
      <div class="cc-hero-actions">
        <el-button :icon="Refresh" :loading="refreshingCurrent" @click="refreshActiveTab">
          刷新当前面板
        </el-button>
      </div>
    </header>

    <!-- 五大治理板块标签页 -->
    <el-tabs v-model="activeTab" class="cc-tabs" @tab-change="handleTabChange">
      <!-- 1. 三员分立与高危二次核验 -->
      <el-tab-pane label="三员分立与高危二次核验" name="triad">
        <div class="cc-kpi-strip">
          <article class="cc-kpi-card">
            <span class="kpi-label">三员分立状态</span>
            <strong class="kpi-value">{{ triadConfig.triadEnabled ? '已开启' : '未开启' }}</strong>
            <span class="kpi-sub">系统管理 / 安全保密 / 安全审计职责隔离</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">高危二次核验 (Step-Up)</span>
            <strong class="kpi-value">{{ triadConfig.stepUpMfaEnabled ? '已强制' : '未开启' }}</strong>
            <span class="kpi-sub">单次授权有效 {{ triadConfig.stepUpTtlSeconds }} 秒</span>
          </article>
          <article class="cc-kpi-card" :class="{ 'is-danger': triadConflicts.length > 0 }">
            <span class="kpi-label">三员互斥冲突账号</span>
            <strong class="kpi-value">{{ triadConflicts.length }}</strong>
            <span class="kpi-sub">{{ triadConflicts.length === 0 ? '全员角色符合互斥规范' : '请尽快整改角色兼任风险' }}</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">累计二次核验次数</span>
            <strong class="kpi-value">{{ triadReport.stepUpTotalCount ?? triadReport.stepUpVerificationCount ?? 0 }}</strong>
            <span class="kpi-sub">
              近 24h 核验 {{ triadReport.stepUpLast24hCount ?? 0 }} 次 · 就绪度 {{ triadReport.readinessScore ?? 100 }} 分
            </span>
          </article>
        </div>

        <div class="cc-two-col">
          <!-- 左侧策略配置 -->
          <el-card shadow="never" class="cc-card" v-loading="loadingTriad">
            <template #header>
              <div class="cc-card-head">
                <span>三员分立与 6 大高危操作核验策略</span>
                <el-button type="primary" size="small" :loading="savingTriad" @click="requestSaveTriadConfig">
                  保存治理策略
                </el-button>
              </div>
            </template>

            <el-form :model="triadConfig" label-width="170px" size="default">
              <el-form-item label="启用三员分立模式">
                <el-switch v-model="triadConfig.triadEnabled" />
                <span class="form-hint">隔离系统管理员、安全保密员与安全审计员的操作边界</span>
              </el-form-item>
              <el-form-item label="强制角色严格互斥">
                <el-switch v-model="triadConfig.strictMutualExclusion" />
                <span class="form-hint">禁止同一账号同时担任两类及以上三员角色</span>
              </el-form-item>
              <el-divider />
              <el-form-item label="启用高危二次核验">
                <el-switch v-model="triadConfig.stepUpMfaEnabled" />
                <span class="form-hint">命中下列高危动作时强制要求动态口令实时核验</span>
              </el-form-item>
              <el-form-item label="核验令牌有效时长 (秒)">
                <el-input-number v-model="triadConfig.stepUpTtlSeconds" :min="60" :max="1800" :step="60" />
              </el-form-item>
              <el-form-item label="允许未绑动态口令密码回退">
                <el-switch v-model="triadConfig.allowPasswordFallback" />
              </el-form-item>

              <div class="stepup-matrix-title">6 大高危操作二次核验策略开关</div>
              <div class="stepup-matrix">
                <label class="stepup-toggle-item">
                  <span>生产实例新增 / 变更</span>
                  <el-switch v-model="triadConfig.requireStepUpProdInstance" />
                </label>
                <label class="stepup-toggle-item">
                  <span>生产会话强杀 (Kill)</span>
                  <el-switch v-model="triadConfig.requireStepUpSessionKill" />
                </label>
                <label class="stepup-toggle-item">
                  <span>高危结构变更 (DDL) 执行</span>
                  <el-switch v-model="triadConfig.requireStepUpDangerousDdl" />
                </label>
                <label class="stepup-toggle-item">
                  <span>数据脱敏规则修改</span>
                  <el-switch v-model="triadConfig.requireStepUpMaskingRule" />
                </label>
                <label class="stepup-toggle-item">
                  <span>敏感导出归档下载</span>
                  <el-switch v-model="triadConfig.requireStepUpExportDownload" />
                </label>
                <label class="stepup-toggle-item">
                  <span>开放接口密钥管理</span>
                  <el-switch v-model="triadConfig.requireStepUpOpenapiKey" />
                </label>
              </div>
            </el-form>
          </el-card>

          <!-- 右侧在线合规冲突体检报告 -->
          <el-card shadow="never" class="cc-card" v-loading="loadingTriad">
            <template #header>
              <div class="cc-card-head">
                <span>在线合规冲突体检报告</span>
                <el-button size="small" :icon="Refresh" @click="loadTriadAll">立即重新体检</el-button>
              </div>
            </template>

            <el-alert
              :type="triadConflicts.length === 0 ? 'success' : 'error'"
              :closable="false"
              show-icon
              style="margin-bottom: 14px;"
              :title="
                triadConflicts.length === 0
                  ? `体检通过：共扫描 ${triadReport.totalActiveUsers ?? triadReport.totalUsersScanned ?? 0} 个活跃账号，未发现三员职责兼任冲突（2FA 覆盖率 ${triadReport.totpCoveragePct ?? 0}%）。`
                  : `发现 ${triadConflicts.length} 个账号存在三员角色冲突，请在角色与成员管理中立即剥离兼任角色。`
              "
            />

            <ul v-if="triadRecommendations.length > 0" class="triad-rec-list">
              <li v-for="(rec, idx) in triadRecommendations" :key="`rec-${idx}`">{{ rec }}</li>
            </ul>

            <el-table :data="triadConflicts" size="small" border stripe empty-text="无三员互斥违规账号">
              <el-table-column prop="username" label="账号" width="120" />
              <el-table-column prop="realName" label="姓名" width="110" />
              <el-table-column label="当前持有角色" min-width="150">
                <template #default="{ row }">
                  <span class="mono-text">{{ row.roles || row.role || '-' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="冲突说明" min-width="180">
                <template #default="{ row }">
                  <el-tag type="danger" size="small">
                    {{ Array.isArray(row.conflicts) ? row.conflicts.join(' / ') : row.reason || '三员角色互斥冲突' }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- 2. 敏感行配额与盲水印溯源 -->
      <el-tab-pane label="敏感行配额与盲水印溯源" name="row-budget">
        <div class="cc-two-col">
          <!-- L1~L4 日累计敏感行配额策略 -->
          <el-card shadow="never" class="cc-card" v-loading="loadingBudget">
            <template #header>
              <div class="cc-card-head">
                <span>L1~L4 日累计敏感行防拖库配额</span>
                <el-button type="primary" size="small" :loading="savingBudget" @click="saveBudgetConfig">
                  保存配额策略
                </el-button>
              </div>
            </template>

            <el-form :model="budgetConfig" label-width="185px">
              <el-form-item label="启用敏感行日配额管控">
                <el-switch v-model="budgetConfig.enabled" />
              </el-form-item>
              <el-form-item label="超限自动触发安全熔断">
                <el-switch v-model="budgetConfig.circuitBreakEnabled" />
                <span class="form-hint">达到单日上限后阻断继续翻页查询并实时上报告警</span>
              </el-form-item>
              <el-form-item label="L4 极敏感日上限 (行)">
                <el-input-number v-model="budgetConfig.l4DailyLimit" :min="100" :max="10000000" :step="500" />
                <span class="form-hint">身份证 / 银行卡 / 护照等</span>
              </el-form-item>
              <el-form-item label="L3 高敏感日上限 (行)">
                <el-input-number v-model="budgetConfig.l3DailyLimit" :min="100" :max="10000000" :step="1000" />
                <span class="form-hint">手机号 / 住址 / 薪资等</span>
              </el-form-item>
              <el-form-item label="L2 中敏感日上限 (行)">
                <el-input-number v-model="budgetConfig.l2DailyLimit" :min="500" :max="10000000" :step="5000" />
                <span class="form-hint">邮箱 / 姓名 / 自定义脱敏字段</span>
              </el-form-item>
              <el-form-item label="L1 一般敏感日上限 (行)">
                <el-input-number v-model="budgetConfig.l1DailyLimit" :min="1000" :max="50000000" :step="10000" />
              </el-form-item>
              <el-form-item label="预警阈值百分比 (%)">
                <el-slider v-model="budgetConfig.alertThresholdPct" :min="50" :max="99" show-input style="max-width: 320px;" />
              </el-form-item>
            </el-form>
          </el-card>

          <!-- 泄露文本 / 导出片段盲水印溯源解析器 -->
          <el-card shadow="never" class="cc-card">
            <template #header>
              <div class="cc-card-head">
                <span>泄露文本 / 导出片段盲水印溯源解析器</span>
                <el-tag size="small" type="info" effect="plain">零宽隐写 · CRC8 完整性校验</el-tag>
              </div>
            </template>

            <p class="card-desc">
              将疑似外泄的表格文本、CSV 片段、聊天转发内容或剪贴板数据粘贴至下方，系统将自动提取不可见溯源水印并核验校验码，精准定位操作人、租户与导出时间。
            </p>

            <el-input
              v-model="watermarkInput"
              type="textarea"
              :rows="5"
              placeholder="请粘贴包含疑似外泄数据的文本片段..."
            />

            <div class="wm-actions">
              <el-button
                type="primary"
                :loading="decodingWatermark"
                :disabled="!watermarkInput"
                @click="handleDecodeWatermark"
              >
                解析盲水印溯源
              </el-button>
              <el-button
                :disabled="!watermarkInput"
                @click="
                  watermarkInput = '';
                  watermarkResult = null
                "
              >
                清空
              </el-button>
            </div>

            <div v-if="watermarkResult" class="wm-result-box" :class="`wm-${watermarkResult.state}`">
              <div class="wm-result-head">
                <el-tag
                  size="small"
                  :type="watermarkResult.state === 'valid' ? 'success' : watermarkResult.state === 'tampered' ? 'danger' : 'info'"
                  effect="dark"
                >
                  {{
                    watermarkResult.state === 'valid'
                      ? '溯源命中 · 校验通过'
                      : watermarkResult.state === 'tampered'
                        ? '检测到水印但校验失败（疑似被篡改或截断）'
                        : '未检测到不可见盲水印'
                  }}
                </el-tag>
                <span class="wm-source-note">{{ watermarkResult.sourceLabel }}</span>
              </div>

              <div v-if="watermarkResult.payload" class="wm-kv-grid">
                <div class="wm-kv">
                  <span class="wm-k">溯源账号</span>
                  <strong class="wm-v mono-text">{{ watermarkResult.payload.username }}</strong>
                </div>
                <div class="wm-kv">
                  <span class="wm-k">所属租户</span>
                  <span class="wm-v mono-text">{{ watermarkResult.payload.tenantId }}</span>
                </div>
                <div class="wm-kv">
                  <span class="wm-k">导出/复制时间</span>
                  <span class="wm-v mono-text">{{ formatEpoch(watermarkResult.payload.epochSec) }}</span>
                </div>
                <div class="wm-kv">
                  <span class="wm-k">行为来源标记</span>
                  <span class="wm-v mono-text">{{ watermarkResult.payload.sourceTag }}</span>
                </div>
                <div class="wm-kv">
                  <span class="wm-k">水印协议版本</span>
                  <span class="wm-v mono-text">{{ watermarkResult.payload.version }}</span>
                </div>
              </div>
            </div>
          </el-card>
        </div>

        <!-- 熔断告警与单日敏感行消费台账 -->
        <el-card shadow="never" class="cc-card" style="margin-top: 14px;" v-loading="loadingBudget">
          <template #header>
            <div class="cc-card-head">
              <span>敏感行用量与安全熔断告警记录</span>
              <div class="head-controls">
                <el-date-picker
                  v-model="budgetQueryDate"
                  type="date"
                  value-format="YYYY-MM-DD"
                  placeholder="按日期筛选"
                  size="small"
                  style="width: 145px;"
                  @change="loadBudgetUsage"
                />
                <el-checkbox v-model="onlyBrokenUsage" @change="loadBudgetUsage">仅看已熔断</el-checkbox>
                <el-button size="small" :icon="Refresh" @click="loadBudgetUsage">刷新</el-button>
              </div>
            </div>
          </template>

          <el-table :data="budgetUsageList" size="small" border stripe empty-text="当日暂无敏感数据查询消费记录">
            <el-table-column prop="username" label="用户账号" width="130" />
            <el-table-column prop="usageDate" label="统计日期" width="115" />
            <el-table-column label="敏感分级" width="95" align="center">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.sensitivityLevel === 'L4' ? 'danger' : row.sensitivityLevel === 'L3' ? 'warning' : 'info'"
                  effect="dark"
                >
                  {{ row.sensitivityLevel }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="已消费行数" width="130" align="right">
              <template #default="{ row }">
                <span class="mono-text">{{ Number(row.rowsConsumed || 0).toLocaleString() }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="queryCount" label="查询次数" width="95" align="right" />
            <el-table-column label="最近访问库" min-width="170">
              <template #default="{ row }">
                <span class="mono-text">
                  {{ row.lastInstanceId ? `#${row.lastInstanceId}` : '-' }} / {{ row.lastDbName || '-' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="风控状态" width="115" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.circuitBroken" type="danger" size="small" effect="dark">已熔断阻断</el-tag>
                <el-tag v-else-if="row.alertSent" type="warning" size="small">已触发预警</el-tag>
                <el-tag v-else type="success" size="small">正常</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="120" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  size="small"
                  link
                  type="primary"
                  :loading="resettingBudgetUser === row.username"
                  @click="handleResetUserBudget(row.username)"
                >
                  重置当日配额
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 3. SCIM 身份生命周期联动 -->
      <el-tab-pane label="SCIM 身份生命周期联动" name="scim">
        <div class="cc-two-col">
          <el-card shadow="never" class="cc-card" v-loading="loadingScim">
            <template #header>
              <div class="cc-card-head">
                <span>SCIM 2.0 目录同步与自动处置策略</span>
                <div class="head-controls">
                  <el-button size="small" plain @click="simulateDialogVisible = true">
                    模拟转岗 / 离职演练
                  </el-button>
                  <el-button type="primary" size="small" :loading="savingScim" @click="saveScimConfig">
                    保存联动策略
                  </el-button>
                </div>
              </div>
            </template>

            <div class="scim-endpoint-box">
              <div class="endpoint-row">
                <span class="endpoint-label">SCIM 2.0 端点地址</span>
                <code class="endpoint-url">{{ scimEndpointUrl }}</code>
                <el-button size="small" link type="primary" :icon="CopyDocument" @click="copyText(scimEndpointUrl, 'SCIM 端点地址')">
                  复制
                </el-button>
              </div>
              <div class="endpoint-row">
                <span class="endpoint-label">Bearer 认证令牌</span>
                <code class="endpoint-hint">{{ scimConfig.bearerTokenHint || '尚未生成令牌' }}</code>
                <el-button
                  size="small"
                  type="warning"
                  plain
                  :loading="rotatingScimToken"
                  @click="handleRotateScimToken"
                >
                  轮换访问令牌
                </el-button>
              </div>
            </div>

            <div v-if="newlyRotatedScimToken" class="one-time-secret-box" role="status">
              <div class="secret-head">新 SCIM Bearer Token 已生成（仅展示这一次，请立即写入企业身份源）：</div>
              <div class="secret-val-row">
                <code class="secret-val">{{ newlyRotatedScimToken }}</code>
                <el-button size="small" type="primary" plain :icon="CopyDocument" @click="copyText(newlyRotatedScimToken, 'SCIM Bearer 令牌')">
                  复制令牌
                </el-button>
              </div>
            </div>

            <el-form :model="scimConfig" label-width="195px" style="margin-top: 14px;">
              <el-form-item label="启用 SCIM 2.0 目录接入">
                <el-switch v-model="scimConfig.enabled" />
              </el-form-item>
              <el-form-item label="转岗自动冻结临时查询授权">
                <el-switch v-model="scimConfig.autoFreezeMoverGrants" />
                <span class="form-hint">部门或资源组变更时自动撤销原库表访问授权</span>
              </el-form-item>
              <el-form-item label="离职自动吊销会话与密钥">
                <el-switch v-model="scimConfig.autoRevokeLeaverSessions" />
                <span class="form-hint">即刻冻结账号、拉黑活跃令牌并停用名下开放密钥</span>
              </el-form-item>
              <el-form-item label="离职自动终止待执行定时工单">
                <el-switch v-model="scimConfig.autoCancelLeaverScheduled" />
              </el-form-item>
              <el-form-item label="离职审批兜底交接主管">
                <el-input
                  v-model="scimConfig.fallbackHandoffManager"
                  placeholder="请输入接管待审批任务的兜底主管账号"
                  style="max-width: 280px;"
                />
              </el-form-item>
            </el-form>
          </el-card>

          <!-- SCIM 生命周期事件审计流水 -->
          <el-card shadow="never" class="cc-card" v-loading="loadingScim">
            <template #header>
              <div class="cc-card-head">
                <span>转岗 / 离职生命周期处置审计流水</span>
                <el-button size="small" :icon="Refresh" @click="loadScimAll">刷新流水</el-button>
              </div>
            </template>

            <el-table :data="scimEvents" size="small" border stripe empty-text="暂无身份生命周期同步事件">
              <el-table-column label="事件类型" width="95" align="center">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    :type="row.eventType === 'LEAVER' ? 'danger' : row.eventType === 'MOVER' ? 'warning' : 'primary'"
                    effect="dark"
                  >
                    {{ formatScimEventType(row.eventType) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="username" label="目标账号" width="115" />
              <el-table-column label="部门 / 组变更" min-width="150">
                <template #default="{ row }">
                  <span v-if="row.previousDepartment || row.newDepartment" class="mono-text">
                    {{ row.previousDepartment || '-' }} → {{ row.newDepartment || '-' }}
                  </span>
                  <span v-else class="cell-muted">-</span>
                </template>
              </el-table-column>
              <el-table-column prop="actionsTaken" label="自动处置动作" min-width="200" show-overflow-tooltip />
              <el-table-column label="时间" width="145">
                <template #default="{ row }">
                  <span class="mono-text">{{ formatDateTime(row.createdAt) }}</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- 4. 密钥信封与在线无感轮换 -->
      <el-tab-pane label="密钥信封与在线无感轮换" name="kms">
        <div class="cc-kpi-strip">
          <article class="cc-kpi-card">
            <span class="kpi-label">当前激活密钥版本</span>
            <strong class="kpi-value mono-text">
              {{ Number(kmsStatus.activeVersion ?? 0) > 0 ? `v${kmsStatus.activeVersion}` : 'v0 (兼容)' }}
            </strong>
            <span class="kpi-sub">分层信封加密 · 历史版本自动兼容解密</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">密钥环已注册版本</span>
            <strong class="kpi-value">{{ kmsVersions.length }}</strong>
            <span class="kpi-sub">全程仅展示摘要指纹，零明文密钥暴露</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">历史轮换作业数</span>
            <strong class="kpi-value">{{ kmsRotationJobs.length }}</strong>
            <span class="kpi-sub">全库实例凭证与云端备份在线重加密</span>
          </article>
          <article class="cc-kpi-card cc-kpi-action">
            <span class="kpi-label">在线无感轮换</span>
            <el-button
              type="primary"
              :icon="Key"
              :loading="rotatingKms"
              @click="openKmsRotateDialog"
            >
              触发全库密钥无感轮换
            </el-button>
            <span class="kpi-sub">受高危二次核验 (Step-Up) 强保护</span>
          </article>
        </div>

        <div class="cc-two-col">
          <el-card shadow="never" class="cc-card" v-loading="loadingKms">
            <template #header>
              <div class="cc-card-head">
                <span>密钥版本与摘要指纹台账</span>
                <el-button size="small" :icon="Refresh" @click="loadKmsStatus">刷新</el-button>
              </div>
            </template>

            <el-table :data="kmsVersions" size="small" border stripe empty-text="暂无密钥版本记录">
              <el-table-column label="版本" width="80" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'" effect="dark">
                    v{{ row.keyVersion }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="keyAlias" label="密钥别名" min-width="140" />
              <el-table-column prop="providerType" label="托管模式" width="135" />
              <el-table-column label="密钥摘要指纹" min-width="170">
                <template #default="{ row }">
                  <code class="fingerprint-code">{{ row.keyFingerprint }}</code>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="95" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'">
                    {{ row.status === 'ACTIVE' ? '当前激活' : '历史兼容' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="创建时间" width="145">
                <template #default="{ row }">
                  <span class="mono-text">{{ formatDateTime(row.createdAt) }}</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>

          <el-card shadow="never" class="cc-card" v-loading="loadingKms">
            <template #header>
              <div class="cc-card-head">
                <span>在线重加密轮换任务历史</span>
              </div>
            </template>

            <el-table :data="kmsRotationJobs" size="small" border stripe empty-text="尚未执行过在线密钥轮换">
              <el-table-column label="版本演进" width="110" align="center">
                <template #default="{ row }">
                  <span class="mono-text">v{{ row.fromVersion }} → v{{ row.toVersion }}</span>
                </template>
              </el-table-column>
              <el-table-column prop="operatorUsername" label="执行人" width="105" />
              <el-table-column label="重加密统计" min-width="165">
                <template #default="{ row }">
                  <span>实例 {{ row.instancesReencrypted ?? 0 }} · 备份 {{ row.backupsReencrypted ?? 0 }}</span>
                  <span v-if="row.failedCount" class="text-danger"> · 失败 {{ row.failedCount }}</span>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="95" align="center">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    :type="row.status === 'SUCCESS' || row.status === 'COMPLETED' ? 'success' : 'danger'"
                  >
                    {{ row.status }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="remark" label="轮换说明" min-width="140" show-overflow-tooltip />
              <el-table-column label="完成时间" width="145">
                <template #default="{ row }">
                  <span class="mono-text">{{ formatDateTime(row.finishedAt || row.startedAt) }}</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- 5. 审计实时外发 (SIEM) -->
      <el-tab-pane label="审计实时外发 (SIEM)" name="siem">
        <div class="cc-kpi-strip">
          <article class="cc-kpi-card">
            <span class="kpi-label">累计成功投递</span>
            <strong class="kpi-value text-success">{{ siemMetrics.sentCount }}</strong>
            <span class="kpi-sub">异步无阻塞审计外发管道</span>
          </article>
          <article class="cc-kpi-card" :class="{ 'is-danger': siemMetrics.failedCount > 0 }">
            <span class="kpi-label">投递失败数</span>
            <strong class="kpi-value">{{ siemMetrics.failedCount }}</strong>
            <span class="kpi-sub">详见下方失败日志与链路诊断</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">背压丢弃数</span>
            <strong class="kpi-value">{{ siemMetrics.droppedCount }}</strong>
            <span class="kpi-sub">有界队列保护，绝不阻塞线上 SQL 执行</span>
          </article>
          <article class="cc-kpi-card">
            <span class="kpi-label">当前异步队列深度</span>
            <strong class="kpi-value mono-text">{{ siemMetrics.queueDepth }}</strong>
            <span class="kpi-sub">实时待外发审计事件数</span>
          </article>
        </div>

        <el-card shadow="never" class="cc-card" v-loading="loadingSiem">
          <template #header>
            <div class="cc-card-head">
              <div class="head-controls">
                <span>审计外发通道配置</span>
                <el-switch
                  v-model="siemConfig.enabled"
                  active-text="全局外发已启用"
                  inactive-text="已停用"
                />
              </div>
              <div class="head-controls">
                <el-button size="small" :loading="testingSiem" @click="handleTestSiem">
                  一键连通性测试
                </el-button>
                <el-button type="primary" size="small" :loading="savingSiem" @click="saveSiemConfig">
                  保存外发配置
                </el-button>
              </div>
            </div>
          </template>

          <div class="siem-channels-grid">
            <!-- Syslog (RFC 5424 / CEF) -->
            <section class="siem-channel-box">
              <div class="channel-head">
                <strong>Syslog 通道 (RFC 5424 / CEF)</strong>
                <el-switch v-model="siemConfig.syslogEnabled" />
              </div>
              <el-form :model="siemConfig" label-position="top" size="small">
                <el-form-item label="Syslog 服务器主机 / IP">
                  <el-input v-model="siemConfig.syslogHost" placeholder="例如：siem.corp.internal" />
                </el-form-item>
                <div class="inline-fields">
                  <el-form-item label="端口" style="flex: 1;">
                    <el-input-number v-model="siemConfig.syslogPort" :min="1" :max="65535" style="width: 100%;" />
                  </el-form-item>
                  <el-form-item label="传输协议" style="flex: 1;">
                    <el-select v-model="siemConfig.syslogProtocol" style="width: 100%;">
                      <el-option value="UDP" label="UDP" />
                      <el-option value="TCP" label="TCP" />
                    </el-select>
                  </el-form-item>
                  <el-form-item label="Facility" style="flex: 1;">
                    <el-input-number v-model="siemConfig.syslogFacility" :min="0" :max="23" style="width: 100%;" />
                  </el-form-item>
                </div>
              </el-form>
            </section>

            <!-- HTTP JSON Webhook -->
            <section class="siem-channel-box">
              <div class="channel-head">
                <strong>HTTP JSON Webhook 通道</strong>
                <el-switch v-model="siemConfig.webhookEnabled" />
              </div>
              <el-form :model="siemConfig" label-position="top" size="small">
                <el-form-item label="Webhook 接收地址 (HTTPS)">
                  <el-input v-model="siemConfig.webhookUrl" placeholder="https://soc.example.com/ingest/pacer-audit" />
                </el-form-item>
                <el-form-item label="HMAC-SHA256 签名密钥（留空则保持不变）">
                  <el-input
                    v-model="siemConfig.webhookSecret"
                    type="password"
                    show-password
                    :placeholder="siemConfig.hasWebhookSecret ? '已配置签名密钥（留空保持原值）' : '可选：配置外发请求签名密钥'"
                  />
                </el-form-item>
              </el-form>
            </section>

            <!-- WORM 不可变归档 -->
            <section class="siem-channel-box">
              <div class="channel-head">
                <strong>WORM 不可变审计归档</strong>
                <el-switch v-model="siemConfig.wormEnabled" />
              </div>
              <el-form :model="siemConfig" label-position="top" size="small">
                <el-form-item label="归档对象存储桶（可选，留空写本地只追加账本）">
                  <el-input v-model="siemConfig.wormBucket" placeholder="例如：pacer-audit-worm" />
                </el-form-item>
                <div class="inline-fields">
                  <el-form-item label="归档路径前缀" style="flex: 2;">
                    <el-input v-model="siemConfig.wormPrefix" placeholder="audit-worm/" />
                  </el-form-item>
                  <el-form-item label="法定留存天数" style="flex: 1;">
                    <el-input-number v-model="siemConfig.retentionDays" :min="30" :max="3650" style="width: 100%;" />
                  </el-form-item>
                </div>
              </el-form>
            </section>
          </div>

          <div v-if="siemTestResults.length > 0" class="siem-test-results">
            <div class="test-res-title">最近一次连通性测试结果：</div>
            <div class="test-res-tags">
              <el-tag
                v-for="item in siemTestResults"
                :key="item.target"
                size="small"
                :type="item.ok ? 'success' : 'danger'"
                effect="light"
              >
                {{ item.target }}：{{ item.ok ? `成功 (${item.latencyMs}ms)` : `失败 · ${item.message}` }}
              </el-tag>
            </div>
          </div>
        </el-card>

        <el-card shadow="never" class="cc-card" style="margin-top: 14px;" v-loading="loadingSiem">
          <template #header>
            <div class="cc-card-head">
              <span>审计外发投递与异常明细</span>
              <el-button size="small" :icon="Refresh" @click="loadSiemAll">刷新投递日志</el-button>
            </div>
          </template>

          <el-table :data="siemDeliveryLogs" size="small" border stripe empty-text="暂无外发投递记录">
            <el-table-column label="外发时间" width="150">
              <template #default="{ row }">
                <span class="mono-text">{{ formatDateTime(row.createdAt) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="目标通道" width="110" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="plain">{{ row.targetType }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="投递状态" width="100" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'SUCCESS' ? 'success' : 'danger'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="耗时" width="85" align="right">
              <template #default="{ row }">
                <span class="mono-text">{{ row.latencyMs ?? 0 }} ms</span>
              </template>
            </el-table-column>
            <el-table-column prop="errorMessage" label="异常详情" min-width="200" show-overflow-tooltip />
            <el-table-column prop="payloadPreview" label="外发摘要预览" min-width="220" show-overflow-tooltip />
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 6. 高级基础设施与终端治理 (P4) -->
      <el-tab-pane label="高级治理与终端管控" name="p4-ext">
        <ComplianceP4Extensions />
      </el-tab-pane>
    </el-tabs>

    <!-- 模拟 SCIM 转岗 / 离职演练弹窗 -->
    <el-dialog
      v-model="simulateDialogVisible"
      title="模拟企业身份源转岗 / 离职演练"
      width="500px"
      destroy-on-close
    >
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 14px;"
        title="演练将真实触发对应账号的转岗授权冻结或离职会话吊销动作，请优先使用测试账号验证！"
      />
      <el-form :model="simulateForm" label-width="110px">
        <el-form-item label="演练事件类型" required>
          <el-radio-group v-model="simulateForm.eventType">
            <el-radio-button value="MOVER">转岗 (MOVER)</el-radio-button>
            <el-radio-button value="LEAVER">离职 (LEAVER)</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="目标账号" required>
          <el-input v-model="simulateForm.username" placeholder="请输入演练目标用户名" />
        </el-form-item>
        <template v-if="simulateForm.eventType === 'MOVER'">
          <el-form-item label="新部门">
            <el-input v-model="simulateForm.newDepartment" placeholder="例如：风控数据平台部" />
          </el-form-item>
          <el-form-item label="新资源组">
            <el-input v-model="simulateForm.newResourceGroup" placeholder="例如：analytics-group" />
          </el-form-item>
        </template>
        <el-form-item v-else label="任务交接主管">
          <el-input v-model="simulateForm.handoffManager" placeholder="留空则使用默认兜底主管" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="simulateDialogVisible = false">取消</el-button>
        <el-button
          type="danger"
          :loading="simulatingScim"
          :disabled="!simulateForm.username.trim()"
          @click="handleSimulateScim"
        >
          执行生命周期演练
        </el-button>
      </template>
    </el-dialog>

    <!-- 密钥无感轮换参数弹窗 -->
    <el-dialog
      v-model="kmsRotateDialogVisible"
      title="触发全库密钥信封无感轮换"
      width="500px"
      destroy-on-close
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 14px;"
        title="轮换将签发新版本数据加密密钥并在线重加密全部实例凭证与云端备份；历史密钥继续保留在密钥环内以确保在线业务零中断。下一步需完成二次身份核验。"
      />
      <el-form :model="kmsRotateForm" label-width="110px">
        <el-form-item label="轮换备注" required>
          <el-input
            v-model="kmsRotateForm.remark"
            placeholder="例如：2026 Q2 季度合规密钥定期轮换"
          />
        </el-form-item>
        <el-form-item label="外部密钥引用">
          <el-input
            v-model="kmsRotateForm.externalKeyRef"
            placeholder="可选：对接企业 KMS 主密钥 ARN / KeyId"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="kmsRotateDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="proceedKmsStepUp">
          下一步：二次身份核验
        </el-button>
      </template>
    </el-dialog>

    <!-- 高危操作二次身份核验弹窗 -->
    <StepUpMfaDialog
      v-model="stepUpVisible"
      :action-code="stepUpContext.actionCode"
      :action-label="stepUpContext.actionLabel"
      :target-ref="stepUpContext.targetRef"
      @verified="handleStepUpVerified"
    />
  </main>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CopyDocument, Key, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import StepUpMfaDialog from '../components/StepUpMfaDialog.vue'
import ComplianceP4Extensions from '../components/ComplianceP4Extensions.vue'
import { inspectBlindWatermark } from '../utils/blindWatermark'

const activeTab = ref<'triad' | 'row-budget' | 'scim' | 'kms' | 'siem' | 'p4-ext'>('triad')
const refreshingCurrent = ref(false)

// ---- 1. 三员分立与高危二次核验 ----
const loadingTriad = ref(false)
const savingTriad = ref(false)
const triadConfig = reactive({
  triadEnabled: false,
  strictMutualExclusion: true,
  stepUpMfaEnabled: false,
  stepUpTtlSeconds: 300,
  requireStepUpProdInstance: true,
  requireStepUpSessionKill: true,
  requireStepUpDangerousDdl: true,
  requireStepUpMaskingRule: true,
  requireStepUpExportDownload: true,
  requireStepUpOpenapiKey: true,
  allowPasswordFallback: true
})
const triadReport = ref<Record<string, any>>({})
const triadConflicts = computed<any[]>(() =>
  Array.isArray(triadReport.value?.conflicts) ? triadReport.value.conflicts : []
)
const triadRecommendations = computed<string[]>(() =>
  Array.isArray(triadReport.value?.recommendations) ? triadReport.value.recommendations : []
)

// ---- 2. 敏感行配额与盲水印溯源 ----
const loadingBudget = ref(false)
const savingBudget = ref(false)
const budgetConfig = reactive({
  enabled: true,
  circuitBreakEnabled: true,
  l4DailyLimit: 5000,
  l3DailyLimit: 10000,
  l2DailyLimit: 50000,
  l1DailyLimit: 200000,
  alertThresholdPct: 80
})
const budgetQueryDate = ref('')
const onlyBrokenUsage = ref(false)
const budgetUsageList = ref<any[]>([])
const resettingBudgetUser = ref<string | null>(null)

const watermarkInput = ref('')
const decodingWatermark = ref(false)
const watermarkResult = ref<{
  state: 'valid' | 'tampered' | 'none'
  sourceLabel: string
  payload: {
    version: string
    username: string
    tenantId: string
    epochSec: number
    sourceTag: string
  } | null
} | null>(null)

// ---- 3. SCIM 身份生命周期联动 ----
const loadingScim = ref(false)
const savingScim = ref(false)
const rotatingScimToken = ref(false)
const newlyRotatedScimToken = ref('')
const scimConfig = reactive({
  enabled: false,
  bearerTokenHint: '',
  autoFreezeMoverGrants: true,
  autoRevokeLeaverSessions: true,
  autoCancelLeaverScheduled: true,
  fallbackHandoffManager: ''
})
const scimEvents = ref<any[]>([])
const simulateDialogVisible = ref(false)
const simulatingScim = ref(false)
const simulateForm = reactive({
  eventType: 'MOVER' as 'MOVER' | 'LEAVER',
  username: '',
  newDepartment: '',
  newResourceGroup: '',
  handoffManager: ''
})

const scimBasePath = ref('/scim/v2')
const scimEndpointUrl = computed(() => {
  const origin = typeof window !== 'undefined' ? window.location.origin : ''
  return `${origin}${scimBasePath.value}/Users`
})

// ---- 4. KMS 密钥信封与无感轮换 ----
const loadingKms = ref(false)
const rotatingKms = ref(false)
const kmsStatus = ref<Record<string, any>>({ activeVersion: 0 })
const kmsVersions = computed<any[]>(() => {
  const d = kmsStatus.value
  return Array.isArray(d?.keys)
    ? d.keys
    : Array.isArray(d?.versions)
      ? d.versions
      : Array.isArray(d?.keyVersions)
        ? d.keyVersions
        : []
})
const kmsRotationJobs = computed<any[]>(() => {
  const d = kmsStatus.value
  return Array.isArray(d?.recentJobs)
    ? d.recentJobs
    : Array.isArray(d?.jobs)
      ? d.jobs
      : Array.isArray(d?.rotationJobs)
        ? d.rotationJobs
        : []
})
const kmsRotateDialogVisible = ref(false)
const kmsRotateForm = reactive({
  remark: '周期性合规密钥信封无感轮换',
  externalKeyRef: ''
})

// ---- 5. SIEM 审计实时外发 ----
const loadingSiem = ref(false)
const savingSiem = ref(false)
const testingSiem = ref(false)
const siemConfig = reactive({
  enabled: false,
  syslogEnabled: false,
  syslogHost: '',
  syslogPort: 514,
  syslogProtocol: 'UDP',
  syslogFacility: 16,
  webhookEnabled: false,
  webhookUrl: '',
  webhookSecret: '',
  hasWebhookSecret: false,
  wormEnabled: false,
  wormBucket: '',
  wormPrefix: 'audit-worm/',
  retentionDays: 180
})
const siemMetrics = reactive({
  sentCount: 0,
  failedCount: 0,
  droppedCount: 0,
  queueDepth: 0
})
const siemDeliveryLogs = ref<any[]>([])
const siemTestResults = ref<Array<{ target: string; ok: boolean; latencyMs: number; message: string }>>([])

// ---- Step-Up MFA 协调状态 ----
const stepUpVisible = ref(false)
const stepUpContext = reactive({
  actionCode: 'KMS_ROTATE',
  actionLabel: '触发全库密钥信封无感轮换',
  targetRef: 'kms-key-ring'
})
let pendingStepUpAction: ((token: string) => Promise<void>) | null = null

// ---- 通用辅助函数 ----
const formatDateTime = (val?: string) => {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
}

const formatEpoch = (epochSec?: number) => {
  if (!epochSec || !Number.isFinite(epochSec)) return '-'
  const d = new Date(epochSec * 1000)
  if (Number.isNaN(d.getTime())) return String(epochSec)
  return d.toLocaleString('zh-CN', { hour12: false })
}

const formatScimEventType = (type?: string) => {
  const map: Record<string, string> = {
    MOVER: '转岗',
    LEAVER: '离职',
    CREATE: '入职开通',
    UPDATE: '属性变更',
    DELETE: '目录移除'
  }
  return map[String(type || '').toUpperCase()] || type || '-'
}

const copyText = async (text: string, label: string) => {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`已复制${label}`)
  } catch {
    ElMessage.warning('剪贴板写入受限，请手动选中复制')
  }
}

// ---- API 加载与提交实现 ----
const loadTriadAll = async () => {
  loadingTriad.value = true
  try {
    const [cfgRes, rptRes]: any[] = await Promise.all([
      request.get('/v1/compliance/triad/config', { silentError: true } as any),
      request.get('/v1/compliance/triad/report', { silentError: true } as any)
    ])
    if (cfgRes?.data) {
      Object.assign(triadConfig, cfgRes.data)
    }
    triadReport.value = rptRes?.data || {}
  } finally {
    loadingTriad.value = false
  }
}

const performSaveTriadConfig = async (stepUpToken?: string) => {
  savingTriad.value = true
  try {
    await request.put(
      '/v1/compliance/triad/config',
      { ...triadConfig },
      stepUpToken ? { headers: { 'X-Pacer-Step-Up': stepUpToken } } : undefined
    )
    ElMessage.success('三员分立与高危二次核验策略已生效')
    await loadTriadAll()
  } catch (err: any) {
    const msg = String(err?.message || '')
    if (msg.includes('Step-Up') || msg.includes('二次身份核验')) {
      stepUpContext.actionCode = 'TRIAD_CONFIG_CHANGE'
      stepUpContext.actionLabel = '修改三员分立与二次核验安全策略'
      stepUpContext.targetRef = 'triad-config'
      pendingStepUpAction = performSaveTriadConfig
      stepUpVisible.value = true
      return
    }
    if (!err?.__toastShown) {
      ElMessage.error(msg || '保存三员分立策略失败')
    }
  } finally {
    savingTriad.value = false
  }
}

const requestSaveTriadConfig = () => {
  void performSaveTriadConfig()
}

const loadBudgetConfig = async () => {
  try {
    const res: any = await request.get('/v1/compliance/row-budget/config', { silentError: true } as any)
    if (res?.data) {
      Object.assign(budgetConfig, res.data)
    }
  } catch {
    // keep defaults
  }
}

const loadBudgetUsage = async () => {
  try {
    const res: any = await request.get('/v1/compliance/row-budget/usage', {
      params: {
        ...(budgetQueryDate.value ? { date: budgetQueryDate.value } : {}),
        onlyBroken: onlyBrokenUsage.value
      },
      silentError: true
    } as any)
    budgetUsageList.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    budgetUsageList.value = []
  }
}

const loadBudgetAll = async () => {
  loadingBudget.value = true
  try {
    await Promise.all([loadBudgetConfig(), loadBudgetUsage()])
  } finally {
    loadingBudget.value = false
  }
}

const saveBudgetConfig = async () => {
  savingBudget.value = true
  try {
    await request.put('/v1/compliance/row-budget/config', { ...budgetConfig })
    ElMessage.success('敏感行日累计配额策略已保存')
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存配额策略失败')
    }
  } finally {
    savingBudget.value = false
  }
}

const handleResetUserBudget = async (username: string) => {
  if (!username) return
  try {
    await ElMessageBox.confirm(
      `确认重置用户「${username}」今日的敏感行累计配额并解除熔断状态吗？`,
      '重置敏感行配额',
      { type: 'warning', confirmButtonText: '确认重置', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  resettingBudgetUser.value = username
  try {
    await request.post(`/v1/compliance/row-budget/reset/${encodeURIComponent(username)}`)
    ElMessage.success(`已重置 ${username} 的当日敏感行配额`)
    await loadBudgetUsage()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '重置用户配额失败')
    }
  } finally {
    resettingBudgetUser.value = null
  }
}

const handleDecodeWatermark = async () => {
  const text = watermarkInput.value
  if (!text) return
  decodingWatermark.value = true
  const localCheck = inspectBlindWatermark(text)
  try {
    const res: any = await request.post(
      '/v1/compliance/watermark/decode',
      { text },
      { silentError: true } as any
    )
    const data = res?.data
    if (data?.found && data?.payload && data.payload.valid !== false) {
      watermarkResult.value = {
        state: 'valid',
        sourceLabel: '服务端权威验签通过',
        payload: {
          version: data.payload.version || 'v1',
          username: data.payload.username || '-',
          tenantId: String(data.payload.tenantId ?? '1'),
          epochSec: Number(data.payload.epochSec ?? 0),
          sourceTag: data.payload.sourceTag || '-'
        }
      }
      return
    }
    if (localCheck.valid && localCheck.payload) {
      watermarkResult.value = {
        state: 'valid',
        sourceLabel: '本地编码器校验通过',
        payload: {
          version: localCheck.payload.version,
          username: localCheck.payload.username,
          tenantId: localCheck.payload.tenantId,
          epochSec: localCheck.payload.epochSec,
          sourceTag: localCheck.payload.sourceTag
        }
      }
    } else if (localCheck.tampered || data?.tampered) {
      watermarkResult.value = {
        state: 'tampered',
        sourceLabel: 'CRC8 校验不匹配',
        payload: null
      }
    } else {
      watermarkResult.value = {
        state: 'none',
        sourceLabel: '已完成全文本扫描',
        payload: null
      }
    }
  } catch {
    if (localCheck.valid && localCheck.payload) {
      watermarkResult.value = {
        state: 'valid',
        sourceLabel: '离线解析校验通过',
        payload: {
          version: localCheck.payload.version,
          username: localCheck.payload.username,
          tenantId: localCheck.payload.tenantId,
          epochSec: localCheck.payload.epochSec,
          sourceTag: localCheck.payload.sourceTag
        }
      }
    } else if (localCheck.tampered) {
      watermarkResult.value = {
        state: 'tampered',
        sourceLabel: 'CRC8 校验不匹配',
        payload: null
      }
    } else {
      watermarkResult.value = {
        state: 'none',
        sourceLabel: '未发现隐写标记',
        payload: null
      }
    }
  } finally {
    decodingWatermark.value = false
  }
}

const loadScimAll = async () => {
  loadingScim.value = true
  try {
    const [cfgRes, evtRes]: any[] = await Promise.all([
      request.get('/v1/compliance/scim/config', { silentError: true } as any),
      request.get('/v1/compliance/scim/events', { params: { limit: 50 }, silentError: true } as any)
    ])
    if (cfgRes?.data) {
      Object.assign(scimConfig, cfgRes.data)
    }
    scimEvents.value = Array.isArray(evtRes?.data) ? evtRes.data : []
  } finally {
    loadingScim.value = false
  }
}

const saveScimConfig = async () => {
  savingScim.value = true
  try {
    await request.put('/v1/compliance/scim/config', {
      enabled: scimConfig.enabled,
      autoFreezeMoverGrants: scimConfig.autoFreezeMoverGrants,
      autoRevokeLeaverSessions: scimConfig.autoRevokeLeaverSessions,
      autoCancelLeaverScheduled: scimConfig.autoCancelLeaverScheduled,
      fallbackHandoffManager: scimConfig.fallbackHandoffManager
    })
    ElMessage.success('SCIM 身份生命周期联动策略已保存')
    await loadScimAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存 SCIM 配置失败')
    }
  } finally {
    savingScim.value = false
  }
}

const handleRotateScimToken = async () => {
  try {
    await ElMessageBox.confirm(
      '轮换后旧的 SCIM Bearer Token 将立即失效，需同步更新企业身份目录配置，是否继续？',
      '轮换 SCIM 访问令牌',
      { type: 'warning', confirmButtonText: '确认轮换', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  rotatingScimToken.value = true
  try {
    const res: any = await request.post('/v1/compliance/scim/rotate-token')
    const data = res?.data || {}
    newlyRotatedScimToken.value = String(data.bearerToken || data.token || '')
    if (data.bearerTokenHint) {
      scimConfig.bearerTokenHint = data.bearerTokenHint
    }
    if (data.scimBasePath && typeof data.scimBasePath === 'string') {
      scimBasePath.value = data.scimBasePath
    }
    ElMessage.success('已生成新的 SCIM 访问令牌，请立即妥善保存')
    await loadScimAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '轮换 SCIM 令牌失败')
    }
  } finally {
    rotatingScimToken.value = false
  }
}

const handleSimulateScim = async () => {
  if (!simulateForm.username.trim()) return
  simulatingScim.value = true
  try {
    await request.post('/v1/compliance/scim/simulate-event', {
      eventType: simulateForm.eventType,
      username: simulateForm.username.trim(),
      newDepartment: simulateForm.newDepartment.trim() || undefined,
      newResourceGroup: simulateForm.newResourceGroup.trim() || undefined,
      handoffManager: simulateForm.handoffManager.trim() || undefined
    })
    ElMessage.success('已完成身份生命周期处置演练，请查看审计流水')
    simulateDialogVisible.value = false
    await loadScimAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '演练执行失败')
    }
  } finally {
    simulatingScim.value = false
  }
}

const loadKmsStatus = async () => {
  loadingKms.value = true
  try {
    const res: any = await request.get('/v1/compliance/kms/status', { silentError: true } as any)
    kmsStatus.value = res?.data || { activeVersion: 1 }
  } finally {
    loadingKms.value = false
  }
}

const openKmsRotateDialog = () => {
  kmsRotateForm.remark = `合规周期密钥轮换 (${new Date().toISOString().slice(0, 10)})`
  kmsRotateForm.externalKeyRef = ''
  kmsRotateDialogVisible.value = true
}

const executeKmsRotation = async (stepUpToken: string) => {
  rotatingKms.value = true
  try {
    await request.post(
      '/v1/compliance/kms/rotate',
      {
        remark: kmsRotateForm.remark.trim() || '管理员手动触发密钥无感轮换',
        externalKeyRef: kmsRotateForm.externalKeyRef.trim() || undefined
      },
      {
        headers: { 'X-Pacer-Step-Up': stepUpToken }
      }
    )
    ElMessage.success('全库密钥信封无感轮换已完成，全部凭证已升级至新版本密文')
    await loadKmsStatus()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '密钥轮换失败')
    }
  } finally {
    rotatingKms.value = false
  }
}

const proceedKmsStepUp = () => {
  kmsRotateDialogVisible.value = false
  stepUpContext.actionCode = 'KMS_ROTATE'
  stepUpContext.actionLabel = '密钥信封全库无感轮换与凭证重加密'
  stepUpContext.targetRef = 'kms-key-ring'
  pendingStepUpAction = executeKmsRotation
  stepUpVisible.value = true
}

const handleStepUpVerified = async (token: string) => {
  const fn = pendingStepUpAction
  pendingStepUpAction = null
  if (fn) {
    await fn(token)
  }
}

const loadSiemAll = async () => {
  loadingSiem.value = true
  try {
    const [cfgRes, stRes]: any[] = await Promise.all([
      request.get('/v1/compliance/siem/config', { silentError: true } as any),
      request.get('/v1/compliance/siem/status', { silentError: true } as any)
    ])
    if (cfgRes?.data) {
      Object.assign(siemConfig, {
        ...cfgRes.data,
        webhookSecret: '',
        hasWebhookSecret: Boolean(cfgRes.data.hasWebhookSecret || cfgRes.data.webhookSecretConfigured)
      })
    }
    const st = stRes?.data || {}
    siemMetrics.sentCount = Number(st.sentCount ?? 0)
    siemMetrics.failedCount = Number(st.failedCount ?? 0)
    siemMetrics.droppedCount = Number(st.droppedCount ?? 0)
    siemMetrics.queueDepth = Number(st.queueDepth ?? 0)
    siemDeliveryLogs.value = Array.isArray(st.deliveryLogs)
      ? st.deliveryLogs
      : Array.isArray(st.recentLogs)
        ? st.recentLogs
        : []
  } finally {
    loadingSiem.value = false
  }
}

const saveSiemConfig = async () => {
  savingSiem.value = true
  try {
    const payload: Record<string, any> = {
      enabled: siemConfig.enabled,
      syslogEnabled: siemConfig.syslogEnabled,
      syslogHost: siemConfig.syslogHost.trim(),
      syslogPort: siemConfig.syslogPort,
      syslogProtocol: siemConfig.syslogProtocol,
      syslogFacility: siemConfig.syslogFacility,
      webhookEnabled: siemConfig.webhookEnabled,
      webhookUrl: siemConfig.webhookUrl.trim(),
      wormEnabled: siemConfig.wormEnabled,
      wormBucket: siemConfig.wormBucket.trim(),
      wormPrefix: siemConfig.wormPrefix.trim(),
      retentionDays: siemConfig.retentionDays
    }
    if (siemConfig.webhookSecret.trim()) {
      payload.webhookSecret = siemConfig.webhookSecret.trim()
    }
    await request.put('/v1/compliance/siem/config', payload)
    ElMessage.success('审计实时外发通道配置已保存')
    await loadSiemAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存审计外发配置失败')
    }
  } finally {
    savingSiem.value = false
  }
}

const handleTestSiem = async () => {
  testingSiem.value = true
  siemTestResults.value = []
  try {
    const res: any = await request.post('/v1/compliance/siem/test')
    const data = res?.data
    if (Array.isArray(data?.results)) {
      siemTestResults.value = data.results.map((r: any) => ({
        target: r.target || r.targetType || 'CHANNEL',
        ok: Boolean(r.ok ?? r.success),
        latencyMs: Number(r.latencyMs ?? 0),
        message: r.message || r.errorMessage || ''
      }))
    } else if (data && typeof data === 'object') {
      const parsed: Array<{ target: string; ok: boolean; latencyMs: number; message: string }> = []
      for (const [k, v] of Object.entries(data)) {
        if (v && typeof v === 'object') {
          const item = v as any
          parsed.push({
            target: k.toUpperCase(),
            ok: Boolean(item.ok ?? item.success ?? item.status === 'SUCCESS'),
            latencyMs: Number(item.latencyMs ?? 0),
            message: item.message || item.error || item.errorMessage || ''
          })
        }
      }
      siemTestResults.value = parsed
    }
    ElMessage.success('连通性探测执行完毕')
    await loadSiemAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '连通性测试失败')
    }
  } finally {
    testingSiem.value = false
  }
}

const refreshActiveTab = async () => {
  refreshingCurrent.value = true
  try {
    if (activeTab.value === 'triad') await loadTriadAll()
    else if (activeTab.value === 'row-budget') await loadBudgetAll()
    else if (activeTab.value === 'scim') await loadScimAll()
    else if (activeTab.value === 'kms') await loadKmsStatus()
    else if (activeTab.value === 'siem') await loadSiemAll()
  } finally {
    refreshingCurrent.value = false
  }
}

const handleTabChange = () => {
  void refreshActiveTab()
}

onMounted(() => {
  void loadTriadAll()
})
</script>

<style scoped>
.compliance-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.cc-hero {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 18px 20px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
}

.cc-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.cc-title {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
}

.cc-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--c-text-3);
}

.cc-kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.cc-kpi-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 14px 16px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
}

.cc-kpi-card.is-danger {
  border-color: var(--c-danger-border);
  background: var(--c-danger-soft);
}

.cc-kpi-action {
  justify-content: space-between;
  align-items: flex-start;
}

.kpi-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.kpi-value {
  font-size: 24px;
  font-weight: 700;
  color: var(--c-text);
  line-height: 1.15;
}

.kpi-sub {
  font-size: 12px;
  color: var(--c-text-3);
}

.cc-two-col {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(420px, 1fr));
  gap: 14px;
}

.cc-card {
  border-radius: var(--radius-md);
}

.cc-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.head-controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.form-hint {
  margin-left: 10px;
  font-size: 12px;
  color: var(--c-text-3);
}

.stepup-matrix-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
  margin: 8px 0 10px;
}

.stepup-matrix {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 8px;
}

.stepup-toggle-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  font-size: 12.5px;
  color: var(--c-text-2);
}

.card-desc {
  margin: 0 0 12px;
  font-size: 12.5px;
  color: var(--c-text-3);
  line-height: 1.55;
}

.wm-actions {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.wm-result-box {
  margin-top: 14px;
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.wm-result-box.wm-valid {
  border-color: var(--c-success-border);
  background: var(--c-success-soft);
}

.wm-result-box.wm-tampered {
  border-color: var(--c-danger-border);
  background: var(--c-danger-soft);
}

.wm-result-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wm-source-note {
  font-size: 12px;
  color: var(--c-text-3);
}

.wm-kv-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 8px;
  margin-top: 10px;
}

.wm-kv {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  border: 1px solid var(--c-border);
}

.wm-k {
  font-size: 11px;
  color: var(--c-text-3);
}

.wm-v {
  font-size: 13px;
  color: var(--c-text);
}

.scim-endpoint-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.endpoint-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12.5px;
}

.endpoint-label {
  min-width: 116px;
  color: var(--c-text-3);
}

.endpoint-url,
.endpoint-hint,
.fingerprint-code {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-text);
  word-break: break-all;
}

.one-time-secret-box {
  margin-top: 12px;
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-warning-border);
  background: var(--c-warning-soft);
}

.secret-head {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--c-warning-strong);
  margin-bottom: 8px;
}

.secret-val-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.secret-val {
  font-family: var(--fwpt-font-mono);
  font-size: 12.5px;
  padding: 4px 8px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-warning-border);
  color: var(--c-text);
  word-break: break-all;
}

.siem-channels-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(290px, 1fr));
  gap: 14px;
}

.siem-channel-box {
  padding: 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.channel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
  font-size: 13.5px;
  color: var(--c-text);
}

.inline-fields {
  display: flex;
  gap: 8px;
}

.siem-test-results {
  margin-top: 14px;
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.test-res-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
  margin-bottom: 6px;
}

.test-res-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.mono-text {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
}

.triad-rec-list {
  margin: 0 0 14px;
  padding-left: 18px;
  font-size: 12.5px;
  color: var(--c-text-2);
  line-height: 1.65;
}

.cell-muted {
  color: var(--c-text-4);
}
</style>
