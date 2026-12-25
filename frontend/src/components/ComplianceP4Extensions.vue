<template>
  <section class="p4-ext-root" aria-label="企业级高级治理扩展">
    <div class="p4-ext-header">
      <div class="p4-ext-title-group">
        <h2 class="p4-ext-title">企业级零信任与自动化治理扩展</h2>
        <p class="p4-ext-subtitle">
          外置驱动四眼审批与进程沙箱 · 桌面端 MDM 管控 · 外部云 KMS / 国密 HSM · 数据库密码自动轮换与临时子账号 · SIEM Kafka 实时通道 · 企业通讯录自动同步与 Passkey 管理
        </p>
      </div>
      <el-button size="small" :icon="Refresh" :loading="refreshingActive" @click="refreshCurrentSection">
        刷新当前模块
      </el-button>
    </div>

    <el-tabs v-model="activeSection" type="border-card" class="p4-ext-tabs" @tab-change="handleSectionChange">
      <!-- 1. 外置驱动四眼审批与进程沙箱 -->
      <el-tab-pane label="外置驱动四眼审批与沙箱" name="drivers">
        <div class="p4-kpi-strip" v-loading="loadingDrivers">
          <article class="p4-kpi-card">
            <span class="kpi-label">进程隔离沙箱状态</span>
            <strong class="kpi-value" :class="sandboxStatus.sandboxWorkerEnabled ? 'text-success' : 'text-muted'">
              {{ sandboxStatus.sandboxWorkerEnabled ? '已启用独立进程隔离' : '未启用 (可按需开启)' }}
            </strong>
            <span class="kpi-sub">子进程零主密钥可见，防止外置驱动越权读取凭据</span>
          </article>
          <article class="p4-kpi-card">
            <span class="kpi-label">已剥离敏感环境变量</span>
            <strong class="kpi-value mono-text">{{ sandboxStatus.isolatedEnvKeysStripped ?? 0 }} 项</strong>
            <span class="kpi-sub">自动清洗密钥、令牌与连接密文环境项</span>
          </article>
          <article class="p4-kpi-card">
            <span class="kpi-label">沙箱最大内存上限</span>
            <strong class="kpi-value mono-text">{{ sandboxStatus.maxHeapMb ?? 256 }} MB</strong>
            <span class="kpi-sub">异常超时自动强制终止回收</span>
          </article>
          <article class="p4-kpi-card" :class="{ 'is-warning': pendingDriverCount > 0 }">
            <span class="kpi-label">待安全保密员审批驱动</span>
            <strong class="kpi-value">{{ pendingDriverCount }}</strong>
            <span class="kpi-sub">强制上传人与审批人双人四眼分离</span>
          </article>
        </div>

        <el-card shadow="never" class="p4-inner-card" v-loading="loadingDrivers">
          <template #header>
            <div class="p4-card-head">
              <span>非白名单外置数据库驱动四眼审批台账</span>
              <div class="head-controls">
                <el-select
                  v-model="driverStatusFilter"
                  size="small"
                  style="width: 170px;"
                  @change="loadDriverApprovals"
                >
                  <el-option label="全部状态" value="" />
                  <el-option label="待安全保密员审批" value="PENDING_SEC_APPROVAL" />
                  <el-option label="已批准放行" value="APPROVED" />
                  <el-option label="已驳回" value="REJECTED" />
                </el-select>
                <el-button size="small" :icon="Refresh" @click="loadDriversAll">刷新</el-button>
              </div>
            </div>
          </template>

          <el-table :data="driverRequests" size="small" border stripe empty-text="暂无非白名单驱动审批记录">
            <el-table-column prop="jarFilename" label="驱动包名称" min-width="175" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="mono-text">{{ row.jarFilename }}</span>
              </template>
            </el-table-column>
            <el-table-column label="SHA-256 指纹" min-width="170" show-overflow-tooltip>
              <template #default="{ row }">
                <code class="code-pill">{{ shortHash(row.sha256Hash) }}</code>
              </template>
            </el-table-column>
            <el-table-column label="大小" width="85" align="right">
              <template #default="{ row }">{{ formatBytes(row.fileSizeBytes) }}</template>
            </el-table-column>
            <el-table-column prop="uploaderUsername" label="上传人" width="110" />
            <el-table-column prop="reason" label="申请原因" min-width="150" show-overflow-tooltip />
            <el-table-column label="状态" width="125" align="center">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.status === 'APPROVED' ? 'success' : row.status === 'REJECTED' ? 'danger' : 'warning'"
                  effect="dark"
                >
                  {{ formatDriverStatus(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="审批人 / 意见" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">
                <span v-if="row.approverUsername">
                  {{ row.approverUsername }}<span v-if="row.approverComment">：{{ row.approverComment }}</span>
                </span>
                <span v-else class="text-muted">待审核</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="145" align="center" fixed="right">
              <template #default="{ row }">
                <template v-if="row.status === 'PENDING_SEC_APPROVAL'">
                  <el-button
                    size="small"
                    type="success"
                    link
                    :loading="driverActionId === row.id"
                    @click="handleDriverDecision(row, 'approve')"
                  >
                    批准放行
                  </el-button>
                  <el-button
                    size="small"
                    type="danger"
                    link
                    :loading="driverActionId === row.id"
                    @click="handleDriverDecision(row, 'reject')"
                  >
                    驳回
                  </el-button>
                </template>
                <span v-else class="text-muted">{{ formatDateTime(row.approvedAt || row.updatedAt) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 2. 桌面端 MDM 集中管控策略 -->
      <el-tab-pane label="桌面端 MDM 集中管控" name="desktop-mdm">
        <el-card shadow="never" class="p4-inner-card" v-loading="loadingMdm">
          <template #header>
            <div class="p4-card-head">
              <div>
                <span>桌面端企业级终端安全管控策略 (MDM)</span>
                <span v-if="mdmPolicy.updatedAt" class="head-meta">
                  最近更新：{{ mdmPolicy.updatedBy || '-' }} · {{ formatDateTime(mdmPolicy.updatedAt) }}
                </span>
              </div>
              <el-button type="primary" size="small" :loading="savingMdm" @click="saveMdmPolicy">
                保存并下发策略
              </el-button>
            </div>
          </template>

          <el-alert
            type="info"
            :closable="false"
            show-icon
            style="margin-bottom: 14px;"
            title="策略保存后将对所有已接入本平台的企业桌面客户端自动生效，强制收口直连凭据、无水印导出与审计留痕边界。"
          />

          <div class="mdm-grid">
            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>禁止新建私连 (仅允许纳管实例)</strong>
                <span>禁止桌面端用户手工录入私有数据库直连配置与明文密码</span>
              </div>
              <el-switch v-model="forbidDirectConnections" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>禁止无水印本地数据导出</strong>
                <span>阻断客户端绕过平台脱敏与盲水印规则的本地结果集导出</span>
              </div>
              <el-switch v-model="forbidUnwatermarkedExport" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>禁止 DBeaver 密码导入</strong>
                <span>禁止从第三方本地客户端配置文件中批量导入与解密连接凭据</span>
              </div>
              <el-switch v-model="forbidDbeaverImport" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>禁止连接配置导出</strong>
                <span>阻止将企业纳管或本地数据库凭据打包导出为便携连接文件</span>
              </div>
              <el-switch v-model="forbidConnectionExport" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>强制受管网关代理模式</strong>
                <span>所有桌面端查询强制经服务端脱敏与配额网关代理执行，终端零凭据落盘</span>
              </div>
              <el-switch v-model="mdmPolicy.enforceManagedGateway" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>桌面审计日志自动同步至平台</strong>
                <span>定时将脱敏后的桌面端 SQL 执行记录归集至服务端防篡改审计链</span>
              </div>
              <el-switch v-model="mdmPolicy.syncDesktopAuditToServer" />
            </label>

            <label class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>允许本地受管智能助手通道</strong>
                <span>控制桌面端是否在受管策略约束下启用本地智能查询辅助通道</span>
              </div>
              <el-switch v-model="mdmPolicy.allowLocalMcpManaged" />
            </label>

            <div class="mdm-toggle-card">
              <div class="mdm-toggle-text">
                <strong>锁屏 / 闲置自动清擦保险库超时 (秒)</strong>
                <span>终端闲置达到设定时长后立即清擦内存密码并锁定本地保险库（0 为关闭）</span>
              </div>
              <div class="mdm-timeout-ctrl">
                <el-input-number
                  v-model="mdmPolicy.vaultLockTimeoutSec"
                  :min="0"
                  :max="86400"
                  :step="60"
                  size="small"
                />
                <div class="timeout-presets">
                  <el-button size="small" link type="primary" @click="mdmPolicy.vaultLockTimeoutSec = 300">5分</el-button>
                  <el-button size="small" link type="primary" @click="mdmPolicy.vaultLockTimeoutSec = 900">15分</el-button>
                  <el-button size="small" link type="primary" @click="mdmPolicy.vaultLockTimeoutSec = 1800">30分</el-button>
                </div>
              </div>
            </div>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 3. 外部云 KMS / Vault / 国密 HSM 适配器 -->
      <el-tab-pane label="外部 KMS / Vault / 国密 HSM" name="external-kms">
        <el-card shadow="never" class="p4-inner-card" v-loading="loadingKmsProvider">
          <template #header>
            <div class="p4-card-head">
              <span>外部云 KMS / Vault / 国密 HSM 密钥信封托管适配器</span>
              <div class="head-controls">
                <el-button size="small" :loading="testingKmsProvider" @click="handleTestKmsProvider">
                  一键加解密自测
                </el-button>
                <el-button type="primary" size="small" :loading="savingKmsProvider" @click="saveKmsProvider">
                  保存适配器配置
                </el-button>
              </div>
            </div>
          </template>

          <el-form :model="kmsProviderForm" label-width="180px">
            <el-form-item label="当前激活托管适配器" required>
              <el-radio-group v-model="kmsProviderForm.activeProvider">
                <el-radio-button value="LOCAL_ENVELOPE">本地信封 (LOCAL_ENVELOPE)</el-radio-button>
                <el-radio-button value="HASHICORP_VAULT">HashiCorp Vault</el-radio-button>
                <el-radio-button value="ALIYUN_KMS">阿里云 KMS</el-radio-button>
                <el-radio-button value="AWS_KMS">AWS KMS</el-radio-button>
                <el-radio-button value="GM_HSM">国密 HSM (SM4)</el-radio-button>
              </el-radio-group>
            </el-form-item>

            <template v-if="kmsProviderForm.activeProvider !== 'LOCAL_ENVELOPE'">
              <el-form-item label="服务端点地址 (Endpoint URL)">
                <el-input
                  v-model="kmsProviderForm.endpointUrl"
                  :placeholder="kmsEndpointPlaceholder"
                  clearable
                />
              </el-form-item>

              <el-form-item label="密钥标识 / Transit 路径">
                <el-input
                  v-model="kmsProviderForm.keyIdOrPath"
                  :placeholder="kmsKeyRefPlaceholder"
                  clearable
                />
              </el-form-item>

              <el-form-item
                v-if="kmsProviderForm.activeProvider === 'ALIYUN_KMS' || kmsProviderForm.activeProvider === 'AWS_KMS'"
                label="云服务地域 (Region)"
              >
                <el-input
                  v-model="kmsProviderForm.region"
                  :placeholder="kmsProviderForm.activeProvider === 'AWS_KMS' ? '例如：ap-east-1 / us-east-1' : '例如：cn-hangzhou'"
                  style="max-width: 300px;"
                />
              </el-form-item>

              <el-form-item
                v-if="kmsProviderForm.activeProvider === 'HASHICORP_VAULT' || kmsProviderForm.activeProvider === 'GM_HSM'"
                label="访问令牌 (Auth Token)"
              >
                <el-input
                  v-model="kmsProviderForm.authToken"
                  type="password"
                  show-password
                  :placeholder="kmsProviderMeta.hasAuthToken ? '已加密保存凭据（留空保持不变）' : '请输入 Vault Token 或 HSM 网关访问令牌'"
                />
              </el-form-item>

              <template v-if="kmsProviderForm.activeProvider === 'ALIYUN_KMS' || kmsProviderForm.activeProvider === 'AWS_KMS'">
                <el-form-item label="AccessKey ID">
                  <el-input v-model="kmsProviderForm.accessKeyId" placeholder="请输入云 KMS AccessKey ID" />
                </el-form-item>
                <el-form-item label="AccessKey Secret">
                  <el-input
                    v-model="kmsProviderForm.accessSecret"
                    type="password"
                    show-password
                    :placeholder="kmsProviderMeta.hasAccessSecret ? '已加密保存密钥（留空保持不变）' : '请输入云 KMS AccessKey Secret'"
                  />
                </el-form-item>
              </template>

              <el-form-item label="启用 TLS 证书严格校验">
                <el-switch v-model="kmsProviderForm.tlsVerify" />
                <span class="form-hint">生产环境建议始终开启，防中间人攻击</span>
              </el-form-item>
            </template>

            <el-alert
              v-else
              type="info"
              :closable="false"
              show-icon
              title="当前使用平台内置分层信封加密模式（LOCAL_ENVELOPE），无需配置外部密钥端点，可直接点击「一键加解密自测」验证密钥环状态。"
            />
          </el-form>

          <div v-if="kmsTestResult" class="test-result-banner" :class="kmsTestResult.verified ? 'is-ok' : 'is-fail'">
            <el-tag size="small" :type="kmsTestResult.verified ? 'success' : 'danger'" effect="dark">
              {{ kmsTestResult.verified ? '加解密闭环自测通过' : '自测未通过' }}
            </el-tag>
            <span class="test-msg">{{ kmsTestResult.message }}</span>
            <code v-if="kmsTestResult.wrappedPreview" class="code-pill">{{ kmsTestResult.wrappedPreview }}</code>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 4. 纳管库密码定期轮换与临时子账号 -->
      <el-tab-pane label="库密码轮换与临时子账号" name="db-rotation">
        <!-- 上半部分：定期轮换策略表 -->
        <el-card shadow="never" class="p4-inner-card" v-loading="loadingRotation">
          <template #header>
            <div class="p4-card-head">
              <span>纳管数据库账号定期改密轮换策略</span>
              <div class="head-controls">
                <el-button size="small" :icon="Refresh" @click="loadRotationAll">刷新</el-button>
                <el-button type="primary" size="small" :icon="Plus" @click="openPolicyDialog">
                  新增轮换策略
                </el-button>
              </div>
            </div>
          </template>

          <el-table :data="rotationPolicies" size="small" border stripe empty-text="暂未配置数据库密码定期轮换策略">
            <el-table-column label="目标实例" min-width="160" show-overflow-tooltip>
              <template #default="{ row }">
                <strong>{{ row.instanceName || `实例 #${row.instanceId}` }}</strong>
                <el-tag v-if="row.dbType" size="small" effect="plain" style="margin-left: 6px;">
                  {{ row.dbType }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="目标账号" min-width="140">
              <template #default="{ row }">
                <span class="mono-text">{{ row.targetUsername }}@{{ row.targetHost || '%' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="轮换周期" width="95" align="center">
              <template #default="{ row }">{{ row.rotationIntervalDays }} 天</template>
            </el-table-column>
            <el-table-column label="自动调度" width="85" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled ? 'success' : 'info'">
                  {{ row.enabled ? '已启用' : '暂停' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="上次轮换 / 状态" min-width="170">
              <template #default="{ row }">
                <div class="cell-stack">
                  <el-tag
                    size="small"
                    :type="row.lastStatus === 'SUCCESS' ? 'success' : row.lastStatus === 'FAILED' ? 'danger' : 'info'"
                  >
                    {{ row.lastStatus || 'PENDING' }}
                  </el-tag>
                  <span class="mono-text">{{ formatDateTime(row.lastRotatedAt) }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="下次计划轮换" width="145">
              <template #default="{ row }">
                <span class="mono-text">{{ formatDateTime(row.nextRotationAt) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="145" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  size="small"
                  link
                  type="primary"
                  :loading="rotatingPolicyId === row.id"
                  @click="handleRotatePolicyNow(row)"
                >
                  立即轮换
                </el-button>
                <el-button
                  size="small"
                  link
                  type="danger"
                  @click="handleDeletePolicy(row)"
                >
                  删除
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 下半部分：动态临时子账号租约台账 -->
        <el-card shadow="never" class="p4-inner-card" style="margin-top: 14px;" v-loading="loadingRotation">
          <template #header>
            <div class="p4-card-head">
              <span>动态最小权限临时子账号签发与吊销台账</span>
              <el-button type="warning" size="small" :icon="Key" @click="openLeaseDialog">
                签发临时子账号
              </el-button>
            </div>
          </template>

          <div v-if="issuedLeaseSecret" class="one-time-cred-box" role="status">
            <div class="cred-head">
              <span>一次性临时子账号凭据已签发（密码仅展示这一次，过期后自动回收）：</span>
              <el-button size="small" link @click="issuedLeaseSecret = null">关闭</el-button>
            </div>
            <div class="cred-grid">
              <span>账号：<code class="code-pill">{{ issuedLeaseSecret.ephemeralUsername }}</code></span>
              <span>临时密码：<code class="code-pill">{{ issuedLeaseSecret.oneTimePassword }}</code></span>
              <span>过期时间：<code class="code-pill">{{ formatDateTime(issuedLeaseSecret.expiresAt) }}</code></span>
              <el-button
                size="small"
                type="primary"
                plain
                :icon="CopyDocument"
                @click="copyText(`${issuedLeaseSecret.ephemeralUsername} / ${issuedLeaseSecret.oneTimePassword}`, '临时子账号凭据')"
              >
                复制账号密码
              </el-button>
            </div>
          </div>

          <el-table :data="ephemeralLeases" size="small" border stripe empty-text="暂无动态临时子账号签发记录">
            <el-table-column label="临时子账号" min-width="155">
              <template #default="{ row }">
                <span class="mono-text">{{ row.ephemeralUsername }}</span>
              </template>
            </el-table-column>
            <el-table-column label="实例 / 目标库" min-width="175" show-overflow-tooltip>
              <template #default="{ row }">
                <span>{{ row.instanceName || `实例 #${row.instanceId}` }}</span>
                <span v-if="row.dbName" class="mono-text"> / {{ row.dbName }}</span>
              </template>
            </el-table-column>
            <el-table-column label="签发方式" width="130" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="row.leaseSource === 'VAULT_DB_ENGINE' ? 'primary' : 'info'">
                  {{ row.leaseSource === 'VAULT_DB_ENGINE' ? 'Vault 动态引擎' : '目标库直签' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="issuedBy" label="签发人" width="105" />
            <el-table-column label="状态" width="95" align="center">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.status === 'ACTIVE' ? 'success' : row.status === 'REVOKED' ? 'danger' : 'info'"
                  effect="dark"
                >
                  {{ row.status === 'ACTIVE' ? '生效中' : row.status === 'REVOKED' ? '已吊销' : '已过期' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="到期时间" width="150">
              <template #default="{ row }">
                <span class="mono-text">{{ formatDateTime(row.expiresAt) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="95" align="center" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="row.status === 'ACTIVE'"
                  size="small"
                  link
                  type="danger"
                  :loading="revokingLeaseId === row.id"
                  @click="handleRevokeLease(row)"
                >
                  立即吊销
                </el-button>
                <span v-else class="text-muted">-</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 5. SIEM Kafka 实时通道 -->
      <el-tab-pane label="SIEM Kafka 实时通道" name="siem-kafka">
        <div class="p4-kpi-strip" v-loading="loadingKafka">
          <article class="p4-kpi-card">
            <span class="kpi-label">Kafka 实时流状态</span>
            <strong class="kpi-value" :class="kafkaForm.enabled ? 'text-success' : 'text-muted'">
              {{ kafkaForm.enabled ? '已启用实时外发' : '未启用' }}
            </strong>
            <span class="kpi-sub">惰性连接，停用时零后台连接开销</span>
          </article>
          <article class="p4-kpi-card">
            <span class="kpi-label">累计投递成功</span>
            <strong class="kpi-value text-success mono-text">{{ kafkaMetrics.sentCount }}</strong>
            <span class="kpi-sub">异步非阻塞投递至企业 SOC / SIEM</span>
          </article>
          <article class="p4-kpi-card" :class="{ 'is-warning': kafkaMetrics.failedCount > 0 }">
            <span class="kpi-label">累计投递失败</span>
            <strong class="kpi-value mono-text">{{ kafkaMetrics.failedCount }}</strong>
            <span class="kpi-sub">{{ kafkaMetrics.lastError || '链路运行平稳' }}</span>
          </article>
        </div>

        <el-card shadow="never" class="p4-inner-card" v-loading="loadingKafka">
          <template #header>
            <div class="p4-card-head">
              <div class="head-controls">
                <span>SIEM Kafka 审计实时发布配置</span>
                <el-switch v-model="kafkaForm.enabled" active-text="启用通道" inactive-text="停用" />
              </div>
              <div class="head-controls">
                <el-button size="small" :loading="testingKafka" @click="handleTestKafka">
                  一键连通性测试
                </el-button>
                <el-button type="primary" size="small" :loading="savingKafka" @click="saveKafkaConfig">
                  保存 Kafka 配置
                </el-button>
              </div>
            </div>
          </template>

          <el-form :model="kafkaForm" label-width="175px">
            <el-form-item label="Kafka 集群地址" required>
              <el-input
                v-model="kafkaForm.bootstrapServers"
                placeholder="例如：kafka-1.corp.internal:9092,kafka-2.corp.internal:9092"
              />
            </el-form-item>

            <div class="inline-row">
              <el-form-item label="目标 Topic" style="flex: 1.5;">
                <el-input v-model="kafkaForm.topic" placeholder="pacer-audit-events" />
              </el-form-item>
              <el-form-item label="确认策略 (acks)" style="flex: 1;">
                <el-select v-model="kafkaForm.acks" style="width: 100%;">
                  <el-option value="all" label="all (高可靠全副本确认)" />
                  <el-option value="1" label="1 (主副本确认)" />
                  <el-option value="0" label="0 (极致吞吐不等待)" />
                </el-select>
              </el-form-item>
            </div>

            <div class="inline-row">
              <el-form-item label="安全传输协议" style="flex: 1;">
                <el-select v-model="kafkaForm.securityProtocol" style="width: 100%;">
                  <el-option value="PLAINTEXT" label="PLAINTEXT (明文内网)" />
                  <el-option value="SSL" label="SSL / TLS 加密" />
                  <el-option value="SASL_PLAINTEXT" label="SASL_PLAINTEXT" />
                  <el-option value="SASL_SSL" label="SASL_SSL (推荐)" />
                </el-select>
              </el-form-item>

              <el-form-item
                v-if="kafkaForm.securityProtocol.startsWith('SASL_')"
                label="SASL 认证机制"
                style="flex: 1;"
              >
                <el-select v-model="kafkaForm.saslMechanism" style="width: 100%;">
                  <el-option value="PLAIN" label="PLAIN" />
                  <el-option value="SCRAM-SHA-256" label="SCRAM-SHA-256" />
                  <el-option value="SCRAM-SHA-512" label="SCRAM-SHA-512" />
                </el-select>
              </el-form-item>
            </div>

            <template v-if="kafkaForm.securityProtocol.startsWith('SASL_')">
              <div class="inline-row">
                <el-form-item label="SASL 用户名" style="flex: 1;">
                  <el-input v-model="kafkaForm.saslUsername" placeholder="请输入 Kafka SASL 用户名" />
                </el-form-item>
                <el-form-item label="SASL 密码" style="flex: 1;">
                  <el-input
                    v-model="kafkaForm.saslPassword"
                    type="password"
                    show-password
                    :placeholder="kafkaMetrics.hasSaslPassword ? '已加密保存密码（留空保持不变）' : '请输入 Kafka SASL 密码'"
                  />
                </el-form-item>
              </div>
            </template>
          </el-form>

          <div v-if="kafkaTestResult" class="test-result-banner" :class="kafkaTestResult.success ? 'is-ok' : 'is-fail'">
            <el-tag size="small" :type="kafkaTestResult.success ? 'success' : 'danger'" effect="dark">
              {{ kafkaTestResult.success ? 'Kafka 连通性测试通过' : '测试失败' }}
            </el-tag>
            <span class="test-msg">{{ kafkaTestResult.message }}</span>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 6. 企业通讯录自动同步 & Passkey 管理 -->
      <el-tab-pane label="通讯录同步与 Passkey" name="hr-passkey">
        <el-card shadow="never" class="p4-inner-card" v-loading="loadingHrSync">
          <template #header>
            <div class="p4-card-head">
              <div class="head-controls">
                <span>企业通讯录（飞书 / 钉钉 / 企业微信 / LDAP）自动同步</span>
                <el-switch v-model="hrForm.enabled" active-text="已启用" inactive-text="已停用" />
              </div>
              <div class="head-controls">
                <el-button size="small" :loading="syncingLdap" @click="handleTriggerLdapSync">
                  手动触发 LDAP 增量同步
                </el-button>
                <el-button type="primary" size="small" :loading="savingHrSync" @click="saveHrSyncConfig">
                  保存同步配置
                </el-button>
              </div>
            </div>
          </template>

          <!-- 原生 Webhook 回调地址列表 -->
          <div class="webhook-urls-box">
            <div v-for="ch in hrWebhookRows" :key="ch.key" class="webhook-url-row">
              <span class="wh-label">{{ ch.label }}回调地址</span>
              <code class="wh-url">{{ ch.url }}</code>
              <el-button size="small" link type="primary" :icon="CopyDocument" @click="copyText(ch.url, `${ch.label}回调地址`)">
                复制
              </el-button>
            </div>
          </div>

          <div class="hr-channels-grid">
            <!-- 飞书 -->
            <div class="hr-channel-box">
              <div class="channel-head">
                <strong>飞书通讯录事件订阅</strong>
                <el-switch v-model="hrForm.feishuWebhookEnabled" />
              </div>
              <el-form label-position="top" size="small">
                <el-form-item label="Encrypt Key（留空保持不变）">
                  <el-input
                    v-model="hrForm.feishuEncryptKey"
                    type="password"
                    show-password
                    :placeholder="hrMeta.hasFeishuEncryptKey ? '已加密配置（留空不变）' : '可选：飞书事件签名 Encrypt Key'"
                  />
                </el-form-item>
                <el-form-item label="Verification Token（留空保持不变）">
                  <el-input
                    v-model="hrForm.feishuVerifyToken"
                    type="password"
                    show-password
                    :placeholder="hrMeta.hasFeishuVerifyToken ? '已配置哈希（留空不变）' : '飞书事件校验 Verification Token'"
                  />
                </el-form-item>
              </el-form>
            </div>

            <!-- 钉钉 -->
            <div class="hr-channel-box">
              <div class="channel-head">
                <strong>钉钉通讯录变更回调</strong>
                <el-switch v-model="hrForm.dingtalkWebhookEnabled" />
              </div>
              <el-form label-position="top" size="small">
                <el-form-item label="事件签名密钥 Secret（留空保持不变）">
                  <el-input
                    v-model="hrForm.dingtalkSecret"
                    type="password"
                    show-password
                    :placeholder="hrMeta.hasDingtalkSecret ? '已加密配置（留空不变）' : '钉钉应用事件回调签名密钥'"
                  />
                </el-form-item>
              </el-form>
            </div>

            <!-- 企业微信 -->
            <div class="hr-channel-box">
              <div class="channel-head">
                <strong>企业微信通讯录同步回调</strong>
                <el-switch v-model="hrForm.wecomWebhookEnabled" />
              </div>
              <el-form label-position="top" size="small">
                <el-form-item label="回调校验 Token（留空保持不变）">
                  <el-input
                    v-model="hrForm.wecomToken"
                    type="password"
                    show-password
                    :placeholder="hrMeta.hasWecomToken ? '已配置校验凭据（留空不变）' : '企业微信通讯录接收事件 Token'"
                  />
                </el-form-item>
              </el-form>
            </div>
          </div>

          <!-- LDAP / AD 定时增量同步 -->
          <div class="ldap-sync-bar">
            <div class="ldap-left">
              <el-switch v-model="hrForm.ldapSyncEnabled" active-text="开启 LDAP/AD 定时增量同步" />
              <div class="ldap-interval">
                <span>同步周期：</span>
                <el-input-number v-model="hrForm.ldapSyncIntervalMinutes" :min="5" :max="1440" :step="5" size="small" />
                <span>分钟</span>
              </div>
            </div>
            <div class="ldap-status">
              <span>最近同步：{{ formatDateTime(hrMeta.lastSyncAt) }}</span>
              <span v-if="hrMeta.lastSyncSummary" class="ldap-summary">{{ hrMeta.lastSyncSummary }}</span>
            </div>
          </div>
        </el-card>

        <!-- 内嵌个人 Passkey 通行密钥管理卡 -->
        <div style="margin-top: 14px;">
          <PasskeyManagerCard />
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- 新增数据库密码轮换策略弹窗 -->
    <el-dialog v-model="policyDialogVisible" title="新增 / 更新纳管库密码定期轮换策略" width="480px" append-to-body destroy-on-close>
      <el-form :model="policyForm" label-width="125px">
        <el-form-item label="目标数据库实例" required>
          <el-select v-model="policyForm.instanceId" filterable placeholder="请选择纳管实例" style="width: 100%;">
            <el-option
              v-for="inst in instanceOptions"
              :key="inst.id"
              :label="`${inst.name} (${inst.env || 'PROD'} · ${inst.dbType || 'mysql'})`"
              :value="inst.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="目标账号名">
          <el-input v-model="policyForm.targetUsername" placeholder="留空则默认使用实例已登记账号" />
        </el-form-item>
        <el-form-item label="目标主机白名单">
          <el-input v-model="policyForm.targetHost" placeholder="默认 %" />
        </el-form-item>
        <el-form-item label="轮换周期 (天)">
          <el-input-number v-model="policyForm.rotationIntervalDays" :min="1" :max="365" />
        </el-form-item>
        <el-form-item label="Vault 角色 (选填)">
          <el-input v-model="policyForm.vaultSecretsRole" placeholder="可选：Vault Database Engine 角色名" />
        </el-form-item>
        <el-form-item label="立即启用定时轮换">
          <el-switch v-model="policyForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="policyDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingPolicy" :disabled="!policyForm.instanceId" @click="submitPolicy">
          保存策略
        </el-button>
      </template>
    </el-dialog>

    <!-- 签发临时子账号弹窗 -->
    <el-dialog v-model="leaseDialogVisible" title="签发动态最小权限临时子账号" width="460px" append-to-body destroy-on-close>
      <el-form :model="leaseForm" label-width="120px">
        <el-form-item label="目标数据库实例" required>
          <el-select v-model="leaseForm.instanceId" filterable placeholder="请选择纳管实例" style="width: 100%;">
            <el-option
              v-for="inst in instanceOptions"
              :key="inst.id"
              :label="`${inst.name} (${inst.env || 'PROD'} · ${inst.dbType || 'mysql'})`"
              :value="inst.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="限定数据库名">
          <el-input v-model="leaseForm.dbName" placeholder="例如：orders_db（留空使用实例默认库）" />
        </el-form-item>
        <el-form-item label="有效时长 (分钟)">
          <el-input-number v-model="leaseForm.ttlMinutes" :min="5" :max="480" :step="15" />
        </el-form-item>
        <el-form-item label="Vault 角色 (选填)">
          <el-input v-model="leaseForm.vaultRole" placeholder="留空则直连目标库签发最小权限临时账号" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="leaseDialogVisible = false">取消</el-button>
        <el-button type="warning" :loading="issuingLease" :disabled="!leaseForm.instanceId" @click="submitIssueLease">
          立即签发临时账号
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CopyDocument, Key, Plus, Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import PasskeyManagerCard from './PasskeyManagerCard.vue'

type P4SectionName =
  | 'drivers'
  | 'desktop-mdm'
  | 'external-kms'
  | 'db-rotation'
  | 'siem-kafka'
  | 'hr-passkey'

const activeSection = ref<P4SectionName>('drivers')
const refreshingActive = ref(false)
const loadedSections = reactive<Record<P4SectionName, boolean>>({
  drivers: false,
  'desktop-mdm': false,
  'external-kms': false,
  'db-rotation': false,
  'siem-kafka': false,
  'hr-passkey': false
})

// ==================== 1. 外置驱动四眼审批与沙箱 ====================
const loadingDrivers = ref(false)
const driverStatusFilter = ref('')
const driverRequests = ref<any[]>([])
const driverActionId = ref<number | null>(null)
const sandboxStatus = reactive({
  sandboxWorkerEnabled: false,
  javaBin: '',
  isolatedEnvKeysStripped: 0,
  maxHeapMb: 256
})

const pendingDriverCount = computed(
  () => driverRequests.value.filter(r => r.status === 'PENDING_SEC_APPROVAL').length
)

const loadDriverApprovals = async () => {
  const res: any = await request.get('/v1/drivers/approvals', {
    params: driverStatusFilter.value ? { status: driverStatusFilter.value } : undefined,
    silentError: true
  } as any)
  driverRequests.value = Array.isArray(res?.data) ? res.data : []
}

const loadDriversAll = async () => {
  loadingDrivers.value = true
  try {
    const [, sbRes] = await Promise.all([
      loadDriverApprovals(),
      request.get('/v1/drivers/approvals/sandbox-status', { silentError: true } as any)
    ])
    const sb = (sbRes as any)?.data || {}
    sandboxStatus.sandboxWorkerEnabled = Boolean(sb.sandboxWorkerEnabled)
    sandboxStatus.javaBin = String(sb.javaBin || '')
    sandboxStatus.isolatedEnvKeysStripped = Number(sb.isolatedEnvKeysStripped ?? 0)
    sandboxStatus.maxHeapMb = Number(sb.maxHeapMb ?? 256)
    loadedSections.drivers = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载驱动四眼审批台账失败')
    }
  } finally {
    loadingDrivers.value = false
  }
}

const handleDriverDecision = async (row: any, decision: 'approve' | 'reject') => {
  const isApprove = decision === 'approve'
  try {
    const { value } = await ElMessageBox.prompt(
      isApprove
        ? `请输入批准驱动「${row.jarFilename}」的审核意见（强制上传人与审批人不同）：`
        : `请输入驳回驱动「${row.jarFilename}」的原因说明：`,
      isApprove ? '四眼审批通过确认' : '驳回驱动申请确认',
      {
        confirmButtonText: isApprove ? '确认批准' : '确认驳回',
        cancelButtonText: '取消',
        inputPlaceholder: isApprove ? '例如：已核对官方 SHA-256 校验码无误' : '例如：来源不明，拒绝入库',
        type: isApprove ? 'success' : 'warning'
      }
    )
    driverActionId.value = row.id
    await request.post(`/v1/drivers/approvals/${encodeURIComponent(String(row.id))}/${decision}`, {
      comment: String(value || '').trim()
    })
    ElMessage.success(isApprove ? '驱动四眼审批已批准放行' : '已驳回该驱动申请')
    await loadDriverApprovals()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '驱动审批操作失败')
    }
  } finally {
    driverActionId.value = null
  }
}

// ==================== 2. 桌面端 MDM 集中管控 ====================
const loadingMdm = ref(false)
const savingMdm = ref(false)
const mdmPolicy = reactive({
  allowDirectConnections: true,
  allowLocalUnwatermarkedExport: true,
  allowDbeaverImport: true,
  allowConnectionExport: true,
  allowLocalMcpManaged: false,
  enforceManagedGateway: false,
  vaultLockTimeoutSec: 900,
  syncDesktopAuditToServer: true,
  updatedBy: '',
  updatedAt: '' as string | number | null
})

const forbidDirectConnections = computed({
  get: () => !mdmPolicy.allowDirectConnections,
  set: (v: boolean) => {
    mdmPolicy.allowDirectConnections = !v
  }
})
const forbidUnwatermarkedExport = computed({
  get: () => !mdmPolicy.allowLocalUnwatermarkedExport,
  set: (v: boolean) => {
    mdmPolicy.allowLocalUnwatermarkedExport = !v
  }
})
const forbidDbeaverImport = computed({
  get: () => !mdmPolicy.allowDbeaverImport,
  set: (v: boolean) => {
    mdmPolicy.allowDbeaverImport = !v
  }
})
const forbidConnectionExport = computed({
  get: () => !mdmPolicy.allowConnectionExport,
  set: (v: boolean) => {
    mdmPolicy.allowConnectionExport = !v
  }
})

const loadMdmPolicy = async () => {
  loadingMdm.value = true
  try {
    const res: any = await request.get('/v1/compliance/desktop-mdm/policy', { silentError: true } as any)
    const d = res?.data || {}
    mdmPolicy.allowDirectConnections = d.allowDirectConnections !== false
    mdmPolicy.allowLocalUnwatermarkedExport = d.allowLocalUnwatermarkedExport !== false
    mdmPolicy.allowDbeaverImport = d.allowDbeaverImport !== false
    mdmPolicy.allowConnectionExport = d.allowConnectionExport !== false
    mdmPolicy.allowLocalMcpManaged = Boolean(d.allowLocalMcpManaged)
    mdmPolicy.enforceManagedGateway = Boolean(d.enforceManagedGateway)
    mdmPolicy.vaultLockTimeoutSec = Number(d.vaultLockTimeoutSec ?? 900)
    mdmPolicy.syncDesktopAuditToServer = d.syncDesktopAuditToServer !== false
    mdmPolicy.updatedBy = d.updatedBy || ''
    mdmPolicy.updatedAt = d.updatedAt || null
    loadedSections['desktop-mdm'] = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载桌面端 MDM 管控策略失败')
    }
  } finally {
    loadingMdm.value = false
  }
}

const saveMdmPolicy = async () => {
  savingMdm.value = true
  try {
    await request.put('/v1/compliance/desktop-mdm/policy', {
      allowDirectConnections: mdmPolicy.allowDirectConnections,
      allowLocalUnwatermarkedExport: mdmPolicy.allowLocalUnwatermarkedExport,
      allowDbeaverImport: mdmPolicy.allowDbeaverImport,
      allowConnectionExport: mdmPolicy.allowConnectionExport,
      allowLocalMcpManaged: mdmPolicy.allowLocalMcpManaged,
      enforceManagedGateway: mdmPolicy.enforceManagedGateway,
      vaultLockTimeoutSec: mdmPolicy.vaultLockTimeoutSec,
      syncDesktopAuditToServer: mdmPolicy.syncDesktopAuditToServer
    })
    ElMessage.success('桌面端 MDM 集中管控策略已保存并生效')
    await loadMdmPolicy()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存桌面端 MDM 策略失败')
    }
  } finally {
    savingMdm.value = false
  }
}

// ==================== 3. 外部云 KMS / Vault / 国密 HSM 适配器 ====================
const loadingKmsProvider = ref(false)
const savingKmsProvider = ref(false)
const testingKmsProvider = ref(false)
const kmsTestResult = ref<any>(null)

const kmsProviderForm = reactive({
  activeProvider: 'LOCAL_ENVELOPE',
  endpointUrl: '',
  region: '',
  keyIdOrPath: '',
  authToken: '',
  accessKeyId: '',
  accessSecret: '',
  tlsVerify: true
})

const kmsProviderMeta = reactive({
  hasAuthToken: false,
  hasAccessSecret: false
})

const kmsEndpointPlaceholder = computed(() => {
  switch (kmsProviderForm.activeProvider) {
    case 'HASHICORP_VAULT':
      return '例如：https://vault.corp.internal:8200'
    case 'ALIYUN_KMS':
      return '例如：https://kms.cn-hangzhou.aliyuncs.com'
    case 'AWS_KMS':
      return '例如：https://kms.ap-east-1.amazonaws.com'
    case 'GM_HSM':
      return '可选：国密 HSM 网关 HTTPS 地址（留空使用本地 SM4 硬件派生信封）'
    default:
      return ''
  }
})

const kmsKeyRefPlaceholder = computed(() => {
  switch (kmsProviderForm.activeProvider) {
    case 'HASHICORP_VAULT':
      return '例如：transit/pacer-master'
    case 'ALIYUN_KMS':
    case 'AWS_KMS':
      return '例如：key-xxx / alias/pacer-master-key'
    case 'GM_HSM':
      return '例如：sm4-master-key-01'
    default:
      return ''
  }
})

const loadKmsProvider = async () => {
  loadingKmsProvider.value = true
  try {
    const res: any = await request.get('/v1/compliance/kms/provider', { silentError: true } as any)
    const d = res?.data || {}
    kmsProviderForm.activeProvider = d.activeProvider || 'LOCAL_ENVELOPE'
    kmsProviderForm.endpointUrl = d.endpointUrl || ''
    kmsProviderForm.region = d.region || ''
    kmsProviderForm.keyIdOrPath = d.keyIdOrPath || ''
    kmsProviderForm.accessKeyId = d.accessKeyId || ''
    kmsProviderForm.tlsVerify = d.tlsVerify !== false
    kmsProviderForm.authToken = ''
    kmsProviderForm.accessSecret = ''
    kmsProviderMeta.hasAuthToken = Boolean(d.hasAuthToken)
    kmsProviderMeta.hasAccessSecret = Boolean(d.hasAccessSecret)
    loadedSections['external-kms'] = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载外部 KMS 适配器配置失败')
    }
  } finally {
    loadingKmsProvider.value = false
  }
}

const saveKmsProvider = async () => {
  savingKmsProvider.value = true
  try {
    const payload: Record<string, any> = {
      activeProvider: kmsProviderForm.activeProvider,
      endpointUrl: kmsProviderForm.endpointUrl.trim(),
      region: kmsProviderForm.region.trim(),
      keyIdOrPath: kmsProviderForm.keyIdOrPath.trim(),
      accessKeyId: kmsProviderForm.accessKeyId.trim(),
      tlsVerify: kmsProviderForm.tlsVerify
    }
    if (kmsProviderForm.authToken.trim()) {
      payload.authToken = kmsProviderForm.authToken.trim()
    }
    if (kmsProviderForm.accessSecret.trim()) {
      payload.accessSecret = kmsProviderForm.accessSecret.trim()
    }
    await request.put('/v1/compliance/kms/provider', payload)
    ElMessage.success('外部密钥托管适配器配置已保存')
    await loadKmsProvider()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存外部 KMS 配置失败')
    }
  } finally {
    savingKmsProvider.value = false
  }
}

const handleTestKmsProvider = async () => {
  testingKmsProvider.value = true
  kmsTestResult.value = null
  try {
    const res: any = await request.post('/v1/compliance/kms/provider/test')
    kmsTestResult.value = res?.data || null
    if (kmsTestResult.value?.verified) {
      ElMessage.success(kmsTestResult.value.message || '外部 KMS 加解密闭环自测通过')
    } else {
      ElMessage.warning(kmsTestResult.value?.message || '外部 KMS 自测未通过')
    }
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '外部 KMS 自测异常')
    }
  } finally {
    testingKmsProvider.value = false
  }
}

// ==================== 4. 纳管库密码定期轮换与临时子账号 ====================
const loadingRotation = ref(false)
const rotationPolicies = ref<any[]>([])
const ephemeralLeases = ref<any[]>([])
const instanceOptions = ref<any[]>([])
const rotatingPolicyId = ref<number | null>(null)
const revokingLeaseId = ref<number | null>(null)

const policyDialogVisible = ref(false)
const savingPolicy = ref(false)
const policyForm = reactive({
  instanceId: '' as number | string,
  targetUsername: '',
  targetHost: '%',
  rotationIntervalDays: 30,
  vaultSecretsRole: '',
  enabled: true
})

const leaseDialogVisible = ref(false)
const issuingLease = ref(false)
const issuedLeaseSecret = ref<any>(null)
const leaseForm = reactive({
  instanceId: '' as number | string,
  dbName: '',
  ttlMinutes: 30,
  vaultRole: ''
})

const loadInstanceOptions = async () => {
  if (instanceOptions.value.length > 0) return
  try {
    const res: any = await request.get('/v1/instance/list', { silentError: true } as any)
    instanceOptions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instanceOptions.value = []
  }
}

const loadRotationAll = async () => {
  loadingRotation.value = true
  try {
    const [polRes, leaseRes] = await Promise.all([
      request.get('/v1/compliance/db-rotation/policies', { silentError: true } as any),
      request.get('/v1/compliance/db-rotation/leases', { silentError: true } as any),
      loadInstanceOptions()
    ])
    rotationPolicies.value = Array.isArray((polRes as any)?.data) ? (polRes as any).data : []
    ephemeralLeases.value = Array.isArray((leaseRes as any)?.data) ? (leaseRes as any).data : []
    loadedSections['db-rotation'] = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载数据库密码轮换与临时子账号台账失败')
    }
  } finally {
    loadingRotation.value = false
  }
}

const openPolicyDialog = () => {
  void loadInstanceOptions()
  policyForm.instanceId = instanceOptions.value[0]?.id ?? ''
  policyForm.targetUsername = ''
  policyForm.targetHost = '%'
  policyForm.rotationIntervalDays = 30
  policyForm.vaultSecretsRole = ''
  policyForm.enabled = true
  policyDialogVisible.value = true
}

const submitPolicy = async () => {
  if (!policyForm.instanceId || savingPolicy.value) return
  savingPolicy.value = true
  try {
    await request.post('/v1/compliance/db-rotation/policies', {
      instanceId: policyForm.instanceId,
      targetUsername: policyForm.targetUsername.trim() || undefined,
      targetHost: policyForm.targetHost.trim() || '%',
      rotationIntervalDays: policyForm.rotationIntervalDays,
      vaultSecretsRole: policyForm.vaultSecretsRole.trim() || undefined,
      enabled: policyForm.enabled
    })
    ElMessage.success('数据库密码定期轮换策略已保存')
    policyDialogVisible.value = false
    await loadRotationAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存轮换策略失败')
    }
  } finally {
    savingPolicy.value = false
  }
}

const handleRotatePolicyNow = async (row: any) => {
  try {
    await ElMessageBox.confirm(
      `确认立即轮换「${row.instanceName || `实例 #${row.instanceId}`}」上账号 ${row.targetUsername}@${row.targetHost || '%'} 的登录密码吗？系统将先校验新密码连通性后再同步更新托管密文。`,
      '立即轮换数据库密码确认',
      { confirmButtonText: '立即轮换', cancelButtonText: '取消', type: 'warning' }
    )
  } catch {
    return
  }

  rotatingPolicyId.value = row.id
  try {
    const res: any = await request.post(
      `/v1/compliance/db-rotation/policies/${encodeURIComponent(String(row.id))}/rotate-now`
    )
    ElMessage.success(res?.data?.message || '目标库账号密码已安全轮换并同步验活')
    await loadRotationAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '立即轮换数据库密码失败')
    }
  } finally {
    rotatingPolicyId.value = null
  }
}

const handleDeletePolicy = async (row: any) => {
  try {
    await ElMessageBox.confirm(
      `确认删除账号 ${row.targetUsername}@${row.targetHost || '%'} 的密码轮换策略吗？`,
      '删除轮换策略确认',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' }
    )
    await request.delete(`/v1/compliance/db-rotation/policies/${encodeURIComponent(String(row.id))}`)
    ElMessage.success('轮换策略已删除')
    await loadRotationAll()
  } catch (err: any) {
    if (err !== 'cancel' && !err?.__toastShown) {
      ElMessage.error(err?.message || '删除轮换策略失败')
    }
  }
}

const openLeaseDialog = () => {
  void loadInstanceOptions()
  leaseForm.instanceId = instanceOptions.value[0]?.id ?? ''
  leaseForm.dbName = ''
  leaseForm.ttlMinutes = 30
  leaseForm.vaultRole = ''
  leaseDialogVisible.value = true
}

const submitIssueLease = async () => {
  if (!leaseForm.instanceId || issuingLease.value) return
  issuingLease.value = true
  try {
    const res: any = await request.post('/v1/compliance/db-rotation/leases/issue', {
      instanceId: leaseForm.instanceId,
      dbName: leaseForm.dbName.trim() || undefined,
      ttlMinutes: leaseForm.ttlMinutes,
      vaultRole: leaseForm.vaultRole.trim() || undefined
    })
    issuedLeaseSecret.value = res?.data || null
    leaseDialogVisible.value = false
    ElMessage.success('已签发动态临时子账号，请及时复制一次性凭据')
    await loadRotationAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '签发临时子账号失败')
    }
  } finally {
    issuingLease.value = false
  }
}

const handleRevokeLease = async (row: any) => {
  try {
    await ElMessageBox.confirm(
      `确认立即吊销临时子账号「${row.ephemeralUsername}」并在目标库清理其账号权限吗？`,
      '立即吊销临时子账号',
      { confirmButtonText: '确认吊销', cancelButtonText: '取消', type: 'warning' }
    )
  } catch {
    return
  }

  revokingLeaseId.value = row.id
  try {
    await request.post(`/v1/compliance/db-rotation/leases/${encodeURIComponent(String(row.id))}/revoke`)
    ElMessage.success('已吊销该临时子账号租约')
    await loadRotationAll()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '吊销临时子账号失败')
    }
  } finally {
    revokingLeaseId.value = null
  }
}

// ==================== 5. SIEM Kafka 实时通道 ====================
const loadingKafka = ref(false)
const savingKafka = ref(false)
const testingKafka = ref(false)
const kafkaTestResult = ref<any>(null)

const kafkaForm = reactive({
  enabled: false,
  bootstrapServers: '',
  topic: 'pacer-audit-events',
  securityProtocol: 'PLAINTEXT',
  saslMechanism: 'SCRAM-SHA-256',
  saslUsername: '',
  saslPassword: '',
  acks: 'all'
})

const kafkaMetrics = reactive({
  hasSaslPassword: false,
  sentCount: 0,
  failedCount: 0,
  lastError: ''
})

const loadKafkaConfig = async () => {
  loadingKafka.value = true
  try {
    const res: any = await request.get('/v1/compliance/siem/kafka', { silentError: true } as any)
    const d = res?.data || {}
    kafkaForm.enabled = Boolean(d.enabled)
    kafkaForm.bootstrapServers = d.bootstrapServers || ''
    kafkaForm.topic = d.topic || 'pacer-audit-events'
    kafkaForm.securityProtocol = d.securityProtocol || 'PLAINTEXT'
    kafkaForm.saslMechanism = d.saslMechanism || 'SCRAM-SHA-256'
    kafkaForm.saslUsername = d.saslUsername || ''
    kafkaForm.saslPassword = ''
    kafkaForm.acks = d.acks || 'all'
    kafkaMetrics.hasSaslPassword = Boolean(d.hasSaslPassword)
    kafkaMetrics.sentCount = Number(d.sentCount ?? 0)
    kafkaMetrics.failedCount = Number(d.failedCount ?? 0)
    kafkaMetrics.lastError = d.lastError || ''
    loadedSections['siem-kafka'] = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载 SIEM Kafka 通道配置失败')
    }
  } finally {
    loadingKafka.value = false
  }
}

const saveKafkaConfig = async () => {
  savingKafka.value = true
  try {
    const payload: Record<string, any> = {
      enabled: kafkaForm.enabled,
      bootstrapServers: kafkaForm.bootstrapServers.trim(),
      topic: kafkaForm.topic.trim() || 'pacer-audit-events',
      securityProtocol: kafkaForm.securityProtocol,
      saslMechanism: kafkaForm.securityProtocol.startsWith('SASL_') ? kafkaForm.saslMechanism : '',
      saslUsername: kafkaForm.saslUsername.trim(),
      acks: kafkaForm.acks
    }
    if (kafkaForm.saslPassword.trim()) {
      payload.saslPassword = kafkaForm.saslPassword.trim()
    }
    await request.put('/v1/compliance/siem/kafka', payload)
    ElMessage.success('SIEM Kafka 实时通道配置已保存')
    await loadKafkaConfig()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存 Kafka 通道配置失败')
    }
  } finally {
    savingKafka.value = false
  }
}

const handleTestKafka = async () => {
  testingKafka.value = true
  kafkaTestResult.value = null
  try {
    const res: any = await request.post('/v1/compliance/siem/kafka/test')
    kafkaTestResult.value = res?.data || null
    if (kafkaTestResult.value?.success) {
      ElMessage.success(kafkaTestResult.value.message || 'Kafka 通道连通性测试通过')
    } else {
      ElMessage.warning(kafkaTestResult.value?.message || 'Kafka 通道测试未通过')
    }
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || 'Kafka 连通性测试异常')
    }
  } finally {
    testingKafka.value = false
  }
}

// ==================== 6. 企业通讯录自动同步 & Passkey 管理 ====================
const loadingHrSync = ref(false)
const savingHrSync = ref(false)
const syncingLdap = ref(false)

const hrForm = reactive({
  enabled: false,
  ldapSyncEnabled: false,
  ldapSyncIntervalMinutes: 30,
  feishuWebhookEnabled: false,
  feishuEncryptKey: '',
  feishuVerifyToken: '',
  dingtalkWebhookEnabled: false,
  dingtalkSecret: '',
  wecomWebhookEnabled: false,
  wecomToken: ''
})

const hrMeta = reactive({
  hasFeishuEncryptKey: false,
  hasFeishuVerifyToken: false,
  hasDingtalkSecret: false,
  hasWecomToken: false,
  lastSyncAt: null as string | number | null,
  lastSyncSummary: '',
  webhookEndpoints: {} as Record<string, string>
})

const hrWebhookRows = computed(() => {
  const origin = typeof window !== 'undefined' ? window.location.origin : ''
  const buildUrl = (provider: string) => {
    const fromServer = hrMeta.webhookEndpoints?.[provider]
    if (fromServer && /^https?:\/\//i.test(fromServer)) return fromServer
    const path = fromServer || `/pacer/api/v1/hr/webhook/${provider}`
    return `${origin}${path.startsWith('/') ? path : '/' + path}`
  }
  return [
    { key: 'feishu', label: '飞书', url: buildUrl('feishu') },
    { key: 'dingtalk', label: '钉钉', url: buildUrl('dingtalk') },
    { key: 'wecom', label: '企业微信', url: buildUrl('wecom') }
  ]
})

const loadHrSyncConfig = async () => {
  loadingHrSync.value = true
  try {
    const res: any = await request.get('/v1/compliance/hr-sync/config', { silentError: true } as any)
    const d = res?.data || {}
    hrForm.enabled = Boolean(d.enabled)
    hrForm.ldapSyncEnabled = Boolean(d.ldapSyncEnabled)
    hrForm.ldapSyncIntervalMinutes = Number(d.ldapSyncIntervalMinutes ?? 30)
    hrForm.feishuWebhookEnabled = Boolean(d.feishuWebhookEnabled)
    hrForm.dingtalkWebhookEnabled = Boolean(d.dingtalkWebhookEnabled)
    hrForm.wecomWebhookEnabled = Boolean(d.wecomWebhookEnabled)
    hrForm.feishuEncryptKey = ''
    hrForm.feishuVerifyToken = ''
    hrForm.dingtalkSecret = ''
    hrForm.wecomToken = ''
    hrMeta.hasFeishuEncryptKey = Boolean(d.hasFeishuEncryptKey)
    hrMeta.hasFeishuVerifyToken = Boolean(d.hasFeishuVerifyToken)
    hrMeta.hasDingtalkSecret = Boolean(d.hasDingtalkSecret)
    hrMeta.hasWecomToken = Boolean(d.hasWecomToken)
    hrMeta.lastSyncAt = d.lastSyncAt || null
    hrMeta.lastSyncSummary = d.lastSyncSummary || ''
    hrMeta.webhookEndpoints = d.webhookEndpoints || {}
    loadedSections['hr-passkey'] = true
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '加载企业通讯录同步配置失败')
    }
  } finally {
    loadingHrSync.value = false
  }
}

const saveHrSyncConfig = async () => {
  savingHrSync.value = true
  try {
    const payload: Record<string, any> = {
      enabled: hrForm.enabled,
      ldapSyncEnabled: hrForm.ldapSyncEnabled,
      ldapSyncIntervalMinutes: hrForm.ldapSyncIntervalMinutes,
      feishuWebhookEnabled: hrForm.feishuWebhookEnabled,
      dingtalkWebhookEnabled: hrForm.dingtalkWebhookEnabled,
      wecomWebhookEnabled: hrForm.wecomWebhookEnabled
    }
    if (hrForm.feishuEncryptKey.trim()) payload.feishuEncryptKey = hrForm.feishuEncryptKey.trim()
    if (hrForm.feishuVerifyToken.trim()) payload.feishuVerifyToken = hrForm.feishuVerifyToken.trim()
    if (hrForm.dingtalkSecret.trim()) payload.dingtalkSecret = hrForm.dingtalkSecret.trim()
    if (hrForm.wecomToken.trim()) payload.wecomToken = hrForm.wecomToken.trim()

    await request.put('/v1/compliance/hr-sync/config', payload)
    ElMessage.success('企业通讯录同步配置已保存')
    await loadHrSyncConfig()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '保存企业通讯录同步配置失败')
    }
  } finally {
    savingHrSync.value = false
  }
}

const handleTriggerLdapSync = async () => {
  syncingLdap.value = true
  try {
    const res: any = await request.post('/v1/compliance/hr-sync/ldap-sync-now')
    const msg = res?.data?.summary || res?.data?.message || 'LDAP/AD 增量同步已执行完成'
    ElMessage.success(msg)
    await loadHrSyncConfig()
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '触发 LDAP 增量同步失败')
    }
  } finally {
    syncingLdap.value = false
  }
}

// ==================== 公共格式化与导航控制 ====================
const formatDriverStatus = (status?: string): string => {
  if (status === 'APPROVED') return '已批准放行'
  if (status === 'REJECTED') return '已驳回'
  return '待安全保密员审批'
}

const shortHash = (hash?: string): string => {
  if (!hash) return '-'
  return hash.length > 20 ? `${hash.slice(0, 12)}...${hash.slice(-6)}` : hash
}

const formatBytes = (bytes?: number): string => {
  const n = Number(bytes || 0)
  if (n <= 0) return '0 B'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(2)} MB`
}

const formatDateTime = (val?: string | number | null): string => {
  if (!val) return '-'
  const d = new Date(val)
  if (Number.isNaN(d.getTime())) return String(val)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

const copyText = async (text: string, label: string) => {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
      ElMessage.success(`已复制${label}`)
      return
    }
  } catch {
    // fallback below
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    if (ok) ElMessage.success(`已复制${label}`)
  } catch {
    ElMessage.error(`复制${label}失败，请手动选中复制`)
  }
}

const loadSection = async (name: P4SectionName) => {
  switch (name) {
    case 'drivers':
      await loadDriversAll()
      break
    case 'desktop-mdm':
      await loadMdmPolicy()
      break
    case 'external-kms':
      await loadKmsProvider()
      break
    case 'db-rotation':
      await loadRotationAll()
      break
    case 'siem-kafka':
      await loadKafkaConfig()
      break
    case 'hr-passkey':
      await loadHrSyncConfig()
      break
  }
}

const handleSectionChange = (tabName: string | number) => {
  const sec = String(tabName) as P4SectionName
  if (!loadedSections[sec]) {
    void loadSection(sec)
  }
}

const refreshCurrentSection = async () => {
  refreshingActive.value = true
  try {
    await loadSection(activeSection.value)
  } finally {
    refreshingActive.value = false
  }
}

onMounted(() => {
  void loadSection(activeSection.value)
})
</script>

<style scoped>
.p4-ext-root {
  margin-top: 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.p4-ext-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 10px;
}

.p4-ext-title {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: var(--c-text);
}

.p4-ext-subtitle {
  margin: 4px 0 0 0;
  font-size: 12.5px;
  color: var(--c-text-3);
}

.p4-kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.p4-kpi-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.p4-kpi-card.is-warning {
  border-color: var(--c-warning-border);
  background: var(--c-warning-soft);
}

.kpi-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.kpi-value {
  font-size: 18px;
  font-weight: 700;
  color: var(--c-text);
}

.kpi-sub {
  font-size: 11.5px;
  color: var(--c-text-3);
}

.p4-inner-card {
  border-radius: 8px;
}

.p4-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-weight: 600;
}

.head-meta {
  margin-left: 10px;
  font-size: 12px;
  font-weight: 400;
  color: var(--c-text-3);
}

.head-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.mdm-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: 12px;
}

.mdm-toggle-card {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.mdm-toggle-text {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.mdm-toggle-text strong {
  font-size: 13px;
  color: var(--c-text);
}

.mdm-toggle-text span {
  font-size: 11.5px;
  color: var(--c-text-3);
  line-height: 1.45;
}

.mdm-timeout-ctrl {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 4px;
}

.timeout-presets {
  display: flex;
  gap: 6px;
}

.form-hint {
  margin-left: 10px;
  font-size: 12px;
  color: var(--c-text-3);
}

.test-result-banner {
  margin-top: 12px;
  padding: 10px 14px;
  border-radius: 6px;
  border: 1px solid var(--c-border);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  font-size: 12.5px;
}

.test-result-banner.is-ok {
  background: var(--c-success-soft);
  border-color: var(--c-success-border);
  color: var(--c-success-strong);
}

.test-result-banner.is-fail {
  background: var(--c-danger-soft);
  border-color: var(--c-danger-border);
  color: var(--c-danger-strong);
}

.one-time-cred-box {
  margin-bottom: 12px;
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--c-warning-soft);
  border: 1px solid var(--c-warning-border);
}

.cred-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--c-warning-strong);
  margin-bottom: 8px;
}

.cred-grid {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12.5px;
}

.cell-stack {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.inline-row {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
}

.webhook-urls-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  margin-bottom: 14px;
}

.webhook-url-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 12.5px;
}

.wh-label {
  min-width: 115px;
  font-weight: 600;
  color: var(--c-text-2);
}

.wh-url {
  flex: 1;
  min-width: 220px;
  font-family: var(--fwpt-font-mono, monospace);
  font-size: 12px;
  padding: 3px 8px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-accent);
  word-break: break-all;
}

.hr-channels-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.hr-channel-box {
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.channel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 10px;
  font-size: 13px;
}

.ldap-sync-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.ldap-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 14px;
}

.ldap-interval {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--c-text-2);
}

.ldap-status {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
  font-size: 12px;
  color: var(--c-text-3);
}

.ldap-summary {
  color: var(--c-text-2);
}

.code-pill {
  font-family: var(--fwpt-font-mono, monospace);
  font-size: 12px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-accent);
}

.mono-text {
  font-family: var(--fwpt-font-mono, monospace);
  font-size: 12px;
}

.text-success {
  color: var(--c-success);
}

.text-muted {
  color: var(--c-text-3);
  font-size: 12px;
}
</style>
