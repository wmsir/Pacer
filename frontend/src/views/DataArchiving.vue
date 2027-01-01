<template>
  <div class="archiving-page page-container">
    <!-- 顶部标题栏 -->
    <div class="page-header">
      <div>
        <h2>冷热数据归档治理 (Data Archiving Governance)</h2>
        <p class="subtitle">
          面向大表历史冷数据的自动化分层归档：支持按主键分批限流迁移、目标库活跃锁熔断保护、SHA-256 摘要校验及校验后安全清理源表。
        </p>
      </div>
      <div class="header-actions">
        <el-button :icon="Refresh" :loading="loadingPolicies || loadingJobs" @click="refreshAll">
          刷新状态
        </el-button>
        <el-button type="primary" :icon="Plus" @click="openCreateDialog">
          新建归档策略
        </el-button>
      </div>
    </div>

    <!-- 概览统计卡片 -->
    <el-row :gutter="14" class="kpi-row">
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="kpi-card">
          <div class="kpi-label">归档策略总数</div>
          <div class="kpi-value">{{ policies.length }}</div>
          <div class="kpi-sub">已启用 {{ enabledPolicyCount }} 条</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="kpi-card">
          <div class="kpi-label">开启校验后清理策略</div>
          <div class="kpi-value is-warn">{{ purgePolicyCount }}</div>
          <div class="kpi-sub">强制先校验行数与摘要再清理</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="kpi-card">
          <div class="kpi-label">累计归档行数</div>
          <div class="kpi-value is-accent">{{ totalArchivedRows.toLocaleString() }}</div>
          <div class="kpi-sub">累计安全清理 {{ totalPurgedRows.toLocaleString() }} 行</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="6">
        <el-card shadow="never" class="kpi-card">
          <div class="kpi-label">执行审计记录 / 限流暂停</div>
          <div class="kpi-value">{{ jobs.length }} <span class="kpi-sep">/</span> {{ totalThrottledPauses }}</div>
          <div class="kpi-sub">自动锁熔断与节流避让保护</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 主内容 Tabs：归档策略 vs 任务审计日志 -->
    <el-card shadow="never" class="main-card">
      <el-tabs v-model="activeTab" @tab-change="handleTabChange">
        <el-tab-pane :label="`归档策略管理 (${policies.length})`" name="policies">
          <div class="filter-bar">
            <el-input
              v-model="policyKeyword"
              placeholder="搜索策略名称、数据库、表名或筛选条件..."
              clearable
              size="small"
              :prefix-icon="Search"
              style="width: 300px;"
            />
            <el-select v-model="filterTargetMode" size="small" clearable placeholder="归档目标模式" style="width: 150px;">
              <el-option value="ARCHIVE_DB" label="归档库 (ARCHIVE_DB)" />
              <el-option value="COLD_FILE" label="冷存文件 (COLD_FILE)" />
            </el-select>
          </div>

          <el-table :data="filteredPolicies" v-loading="loadingPolicies" border stripe style="width: 100%;">
            <el-table-column prop="policyName" label="策略名称 / 调度周期" min-width="190">
              <template #default="{ row }">
                <div class="cell-title">{{ row.policyName }}</div>
                <div class="cell-sub">
                  <el-tag size="small" type="info" effect="plain">
                    {{ row.scheduleCron || '手动触发' }}
                  </el-tag>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="源表与主键" min-width="210">
              <template #default="{ row }">
                <div class="cell-mono">{{ row.sourceInstanceName || resolveInstanceName(row.sourceInstanceId) }}</div>
                <div class="cell-sub">
                  <code>{{ row.sourceDbName }}.{{ row.sourceTableName }}</code>
                  <el-tag size="small" effect="plain" style="margin-left: 6px;">PK: {{ row.pkColumn || 'id' }}</el-tag>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="冷数据筛选与保留策略" min-width="210">
              <template #default="{ row }">
                <div class="cell-sub" style="margin-bottom: 4px;">
                  保留周期：<b>{{ row.retentionDays ?? 180 }} 天</b>
                </div>
                <code class="filter-code" :title="row.filterCondition">{{ row.filterCondition || '按保留天数自动筛选' }}</code>
              </template>
            </el-table-column>

            <el-table-column label="目标模式" width="165">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.targetMode === 'ARCHIVE_DB' ? 'primary' : 'warning'"
                  effect="light"
                >
                  {{ row.targetMode === 'ARCHIVE_DB' ? '归档库' : '冷存文件' }}
                </el-tag>
                <div v-if="row.targetMode === 'ARCHIVE_DB'" class="cell-sub" style="margin-top: 4px;">
                  {{ row.targetInstanceName || resolveInstanceName(row.targetInstanceId) }} / {{ row.targetDbName || '-' }}.{{ row.targetTableName || '-' }}
                </div>
                <div v-else class="cell-sub" style="margin-top: 4px;">
                  安全隔离冷存归档目录
                </div>
              </template>
            </el-table-column>

            <el-table-column label="限流与熔断阈值" width="175">
              <template #default="{ row }">
                <div class="cell-sub">批次：<b>{{ row.batchSize || 1000 }}</b> 行 · 休眠 <b>{{ row.sleepMs ?? 200 }}ms</b></div>
                <div class="cell-sub">锁熔断阈值：<b>{{ row.maxActiveLocks ?? 10 }}</b> 活跃锁</div>
                <div style="margin-top: 4px;">
                  <el-tag v-if="row.purgeSource" size="small" type="danger" effect="plain">校验后清理源表</el-tag>
                  <el-tag v-else size="small" type="info" effect="plain">仅归档保留源表</el-tag>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="启用" width="76" align="center">
              <template #default="{ row }">
                <el-switch
                  :model-value="Boolean(row.enabled)"
                  :loading="togglingPolicyId === row.id"
                  @change="(val: string | number | boolean) => handleToggleEnabled(row, Boolean(val))"
                />
              </template>
            </el-table-column>

            <el-table-column label="最近状态" min-width="150">
              <template #default="{ row }">
                <el-tag v-if="row.lastStatus" size="small" :type="statusTagType(row.lastStatus)">
                  {{ statusLabel(row.lastStatus) }}
                </el-tag>
                <span v-else class="cell-sub">尚未执行</span>
                <div v-if="row.lastRunAt" class="cell-sub" style="margin-top: 4px;">{{ formatTime(row.lastRunAt) }}</div>
                <div v-if="row.lastSummary" class="cell-sub ellipsis-line" :title="row.lastSummary">{{ row.lastSummary }}</div>
              </template>
            </el-table-column>

            <el-table-column label="操作" width="290" fixed="right">
              <template #default="{ row }">
                <div class="row-actions">
                  <el-button
                    size="small"
                    type="primary"
                    plain
                    :loading="dryRunPolicyId === row.id"
                    @click="handleDryRun(row)"
                  >
                    预检估算
                  </el-button>
                  <el-button
                    size="small"
                    type="warning"
                    plain
                    :loading="executingPolicyId === row.id"
                    @click="handleExecutePolicy(row)"
                  >
                    立即执行
                  </el-button>
                  <el-button size="small" link type="primary" @click="openPolicyJobsDrawer(row)">
                    日志
                  </el-button>
                  <el-button size="small" link @click="openEditDialog(row)">
                    编辑
                  </el-button>
                  <el-button size="small" link type="danger" @click="handleDeletePolicy(row)">
                    删除
                  </el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- 全量任务审计日志 Tab -->
        <el-tab-pane :label="`归档任务审计日志 (${jobs.length})`" name="jobs">
          <div class="filter-bar">
            <el-select
              v-model="selectedJobPolicyId"
              size="small"
              clearable
              placeholder="按归档策略筛选"
              style="width: 240px;"
              @change="fetchJobs"
            >
              <el-option v-for="p in policies" :key="p.id" :label="p.policyName" :value="p.id" />
            </el-select>
            <el-button size="small" :icon="Refresh" :loading="loadingJobs" @click="fetchJobs">刷新日志</el-button>
          </div>

          <el-table :data="jobs" v-loading="loadingJobs" border stripe style="width: 100%;">
            <el-table-column prop="id" label="任务 ID" width="84" align="center" />
            <el-table-column prop="policyName" label="归档策略" min-width="170" show-overflow-tooltip />
            <el-table-column label="执行模式" width="105" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.dryRun ? 'info' : 'primary'" effect="plain">
                  {{ row.dryRun ? '预检估算' : '正式归档' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="命中 / 归档 / 清理行数" width="195">
              <template #default="{ row }">
                <div class="counts-strip">
                  <span>命中 <b>{{ row.matchedRows ?? 0 }}</b></span>
                  <span>归档 <b class="text-accent">{{ row.archivedRows ?? 0 }}</b></span>
                  <span>清理 <b class="text-danger">{{ row.purgedRows ?? 0 }}</b></span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="行数 / SHA-256 校验" width="165" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.dryRun" size="small" type="info" effect="plain">预检免校验</el-tag>
                <div v-else class="checksum-cell">
                  <el-tag v-if="row.checksumVerified" size="small" type="success" effect="dark">
                    ✓ 行数 + 哈希一致
                  </el-tag>
                  <el-tag v-else size="small" type="warning" effect="plain">
                    未校验 / 不一致
                  </el-tag>
                  <div v-if="row.sha256 || row.checksumDigest" class="cell-sub" :title="row.sha256 || row.checksumDigest">
                    <code>{{ String(row.sha256 || row.checksumDigest).slice(0, 12) }}…</code>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="锁熔断暂停" width="110" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="(row.throttledPauses || 0) > 0 ? 'warning' : 'info'" effect="plain">
                  {{ row.throttledPauses || 0 }} 次
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="105" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="statusTagType(row.status)">
                  {{ statusLabel(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="摘要与产物路径" min-width="220" show-overflow-tooltip>
              <template #default="{ row }">
                <div>{{ row.errorMessage || row.summary || '-' }}</div>
                <div v-if="row.coldFilePath" class="cell-sub">
                  冷存路径：<code>{{ row.coldFilePath }}</code>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="触发人 / 时间" width="170">
              <template #default="{ row }">
                <div>{{ row.triggeredBy || '系统调度' }}</div>
                <div class="cell-sub">{{ formatTime(row.startedAt) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="回捞操作" width="145" fixed="right" align="center">
              <template #default="{ row }">
                <el-button
                  v-if="canUnarchiveJob(row)"
                  size="small"
                  type="primary"
                  plain
                  :loading="unarchivingJobId === row.id"
                  @click="handleUnarchiveJob(row)"
                >
                  一键冷数据回捞
                </el-button>
                <span v-else class="cell-sub">—</span>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- 新建 / 编辑归档策略对话框 -->
    <el-dialog
      v-model="policyDialogVisible"
      :title="editingPolicyId ? '编辑冷热数据归档策略' : '新建冷热数据归档策略'"
      width="760px"
      destroy-on-close
      append-to-body
    >
      <el-form :model="policyForm" label-position="top" class="policy-form">
        <el-row :gutter="14">
          <el-col :span="14">
            <el-form-item label="策略名称" required>
              <el-input v-model="policyForm.policyName" placeholder="例如：订单明细表 180 天冷数据按月归档" maxlength="100" />
            </el-form-item>
          </el-col>
          <el-col :span="10">
            <el-form-item label="启用状态">
              <el-switch v-model="policyForm.enabled" active-text="立即启用" inactive-text="暂不启用" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-divider content-position="left">1. 源表范围与冷数据筛选条件</el-divider>

        <el-row :gutter="14">
          <el-col :span="8">
            <el-form-item label="源数据库实例" required>
              <el-select
                v-model="policyForm.sourceInstanceId"
                filterable
                placeholder="请选择源实例"
                style="width: 100%;"
                @change="handleSourceInstanceChange"
              >
                <el-option
                  v-for="inst in instances"
                  :key="inst.id"
                  :label="`${inst.name} (${inst.env || 'PROD'})`"
                  :value="inst.id"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="源数据库" required>
              <el-select
                v-model="policyForm.sourceDbName"
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入库名"
                style="width: 100%;"
                :loading="sourceDbsLoading"
                @change="handleSourceDbChange"
              >
                <el-option v-for="db in sourceDbs" :key="db" :label="db" :value="db" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="源数据表" required>
              <el-select
                v-model="policyForm.sourceTableName"
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入表名"
                style="width: 100%;"
                :loading="sourceTablesLoading"
              >
                <el-option v-for="tbl in sourceTables" :key="tbl" :label="tbl" :value="tbl" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>

        <el-row :gutter="14">
          <el-col :span="8">
            <el-form-item label="主键列 (用于分批游标扫描)" required>
              <el-input v-model="policyForm.pkColumn" placeholder="默认 id" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="热数据保留天数">
              <el-input-number v-model="policyForm.retentionDays" :min="1" :max="3650" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="定时 Cron 表达式">
              <el-input v-model="policyForm.scheduleCron" placeholder="如 0 0 2 * * ? (留空仅手动)" clearable />
            </el-form-item>
          </el-col>
        </el-row>

        <div class="cron-chips">
          <span class="chip-label">快捷 Cron：</span>
          <el-tag size="small" class="preset-tag" @click="policyForm.scheduleCron = '0 0 2 * * ?'">每日 02:00</el-tag>
          <el-tag size="small" class="preset-tag" @click="policyForm.scheduleCron = '0 0 3 ? * SUN'">每周日 03:00</el-tag>
          <el-tag size="small" class="preset-tag" @click="policyForm.scheduleCron = '0 30 2 1 * ?'">每月 1 日 02:30</el-tag>
          <el-tag size="small" class="preset-tag" @click="policyForm.scheduleCron = ''">仅手动触发</el-tag>
        </div>

        <el-form-item label="WHERE 筛选条件 (不含 WHERE 关键字，禁止分号及写操作)" required style="margin-top: 8px;">
          <el-input
            v-model="policyForm.filterCondition"
            type="textarea"
            :rows="2"
            placeholder="例如：created_at < DATE_SUB(NOW(), INTERVAL 180 DAY) AND status = 'CLOSED'"
          />
          <div class="cron-chips" style="margin-top: 6px;">
            <span class="chip-label">常用模板：</span>
            <el-tag
              size="small"
              type="info"
              class="preset-tag"
              @click="policyForm.filterCondition = `created_at < DATE_SUB(NOW(), INTERVAL ${policyForm.retentionDays || 180} DAY)`"
            >
              created_at 超过保留天数
            </el-tag>
            <el-tag
              size="small"
              type="info"
              class="preset-tag"
              @click="policyForm.filterCondition = `create_time < DATE_SUB(NOW(), INTERVAL ${policyForm.retentionDays || 180} DAY) AND status = 'ARCHIVED'`"
            >
              create_time + 已完结状态
            </el-tag>
          </div>
        </el-form-item>

        <el-divider content-position="left">2. 归档目标模式</el-divider>

        <el-form-item label="目标存储方式" required>
          <el-radio-group v-model="policyForm.targetMode">
            <el-radio-button value="ARCHIVE_DB">归档库 (ARCHIVE_DB)</el-radio-button>
            <el-radio-button value="COLD_FILE">冷存文件 (COLD_FILE)</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-row v-if="policyForm.targetMode === 'ARCHIVE_DB'" :gutter="14">
          <el-col :span="8">
            <el-form-item label="目标归档实例" required>
              <el-select
                v-model="policyForm.targetInstanceId"
                filterable
                placeholder="选择归档实例"
                style="width: 100%;"
                @change="handleTargetInstanceChange"
              >
                <el-option
                  v-for="inst in instances"
                  :key="inst.id"
                  :label="`${inst.name} (${inst.env || 'PROD'})`"
                  :value="inst.id"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="目标归档库" required>
              <el-select
                v-model="policyForm.targetDbName"
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入目标库"
                style="width: 100%;"
              >
                <el-option v-for="db in targetDbs" :key="db" :label="db" :value="db" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="目标归档表" required>
              <el-input
                v-model="policyForm.targetTableName"
                placeholder="默认与源表同名或加 _archive"
              />
            </el-form-item>
          </el-col>
        </el-row>
        <el-alert
          v-else
          type="info"
          :closable="false"
          show-icon
          title="冷存文件模式将按主键分批流式导出为标准 NDJSON 归档文件并生成 SHA-256 完整性校验摘要。"
          style="margin-bottom: 12px;"
        />

        <el-divider content-position="left">3. 限流节奏、锁熔断与源表清理安全保护</el-divider>

        <el-row :gutter="14">
          <el-col :span="8">
            <el-form-item label="单批处理行数 (Batch Size)">
              <el-input-number v-model="policyForm.batchSize" :min="100" :max="5000" :step="100" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="批次间隔休眠 (ms)">
              <el-input-number v-model="policyForm.sleepMs" :min="0" :max="10000" :step="50" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="活跃锁熔断阈值 (Max Locks)">
              <el-input-number v-model="policyForm.maxActiveLocks" :min="1" :max="500" style="width: 100%;" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="校验后清理源表冷数据 (Purge After Verify)">
          <div class="purge-row">
            <el-switch v-model="policyForm.purgeSource" active-text="开启源表清理" inactive-text="仅归档，保留源表数据" />
          </div>
          <el-alert
            v-if="policyForm.purgeSource"
            type="error"
            show-icon
            :closable="false"
            style="margin-top: 8px;"
            title="高危安全警示：开启后将在每批归档完成且行数 + SHA-256 摘要双重校验一致后，按主键分批参数化删除源表数据！上线前请务必先执行【预检估算 (Dry-Run)】核验命中行数与主键区间。"
          />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="policyDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingPolicy" @click="handleSavePolicy">
          {{ editingPolicyId ? '保存修改' : '创建策略' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 预检估算 (Dry-Run) 结果弹窗 -->
    <el-dialog v-model="dryRunDialogVisible" title="冷数据归档预检估算 (Dry-Run)" width="620px" append-to-body>
      <div v-if="dryRunResult" class="dry-run-body">
        <el-alert
          :title="dryRunResult.summary || '预检完成，未对源表及目标库执行任何写入或删除操作。'"
          type="success"
          show-icon
          :closable="false"
          style="margin-bottom: 14px;"
        />

        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="策略名称">{{ dryRunResult.policyName || activeDryRunPolicy?.policyName }}</el-descriptions-item>
          <el-descriptions-item label="目标模式">
            {{ (dryRunResult.targetMode || activeDryRunPolicy?.targetMode) === 'ARCHIVE_DB' ? '归档库' : '冷存文件' }}
          </el-descriptions-item>
          <el-descriptions-item label="预估命中行数">
            <b class="text-accent">{{ (dryRunResult.matchedRows ?? dryRunResult.estimatedRows ?? 0).toLocaleString() }} 行</b>
          </el-descriptions-item>
          <el-descriptions-item label="预估分批次数">
            <b>{{ dryRunResult.estimatedBatches ?? dryRunResult.batchCount ?? 0 }} 批</b>
            （每批 {{ dryRunResult.batchSize ?? activeDryRunPolicy?.batchSize ?? 1000 }} 行）
          </el-descriptions-item>
          <el-descriptions-item label="主键范围下界 (Min PK)">
            <code>{{ dryRunResult.minPk ?? '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="主键范围上界 (Max PK)">
            <code>{{ dryRunResult.maxPk ?? '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="校验后清理源表" :span="2">
            <el-tag :type="activeDryRunPolicy?.purgeSource ? 'danger' : 'info'" size="small">
              {{ activeDryRunPolicy?.purgeSource ? '已开启（归档校验一致后自动分批清理源表）' : '未开启（仅归档，不删除源表数据）' }}
            </el-tag>
          </el-descriptions-item>
        </el-descriptions>
      </div>
      <template #footer>
        <el-button @click="dryRunDialogVisible = false">关闭</el-button>
        <el-button
          v-if="activeDryRunPolicy"
          type="warning"
          :loading="executingPolicyId === activeDryRunPolicy.id"
          @click="executeFromDryRun"
        >
          立即执行归档
        </el-button>
      </template>
    </el-dialog>

    <!-- 单策略执行审计日志抽屉 -->
    <el-drawer
      v-model="policyJobsDrawerVisible"
      :title="`归档执行审计日志 · ${drawerPolicy?.policyName || ''}`"
      size="min(780px, 92vw)"
      append-to-body
    >
      <div class="drawer-toolbar">
        <span class="cell-sub">共 {{ drawerJobs.length }} 条记录</span>
        <el-button size="small" :icon="Refresh" :loading="drawerJobsLoading" @click="refreshDrawerJobs">
          刷新
        </el-button>
      </div>
      <el-table :data="drawerJobs" v-loading="drawerJobsLoading" border stripe size="small">
        <el-table-column prop="id" label="ID" width="68" align="center" />
        <el-table-column label="模式" width="88" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.dryRun ? 'info' : 'primary'" effect="plain">
              {{ row.dryRun ? '预检' : '正式' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="命中 / 归档 / 清理" width="170">
          <template #default="{ row }">
            {{ row.matchedRows ?? 0 }} / <b class="text-accent">{{ row.archivedRows ?? 0 }}</b> / <b class="text-danger">{{ row.purgedRows ?? 0 }}</b>
          </template>
        </el-table-column>
        <el-table-column label="校验" width="110" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.dryRun" size="small" type="info">预检</el-tag>
            <el-tag v-else-if="row.checksumVerified" size="small" type="success" effect="dark">行数+哈希✓</el-tag>
            <el-tag v-else size="small" type="warning">未校验</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="熔断暂停" width="84" align="center">
          <template #default="{ row }">{{ row.throttledPauses || 0 }} 次</template>
        </el-table-column>
        <el-table-column label="状态" width="92" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="statusTagType(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="详情" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.errorMessage || row.summary || row.coldFilePath || '-' }}
          </template>
        </el-table-column>
        <el-table-column label="开始时间" width="150">
          <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
        </el-table-column>
        <el-table-column label="回捞" width="110" fixed="right" align="center">
          <template #default="{ row }">
            <el-button
              v-if="canUnarchiveJob(row)"
              size="small"
              link
              type="primary"
              :loading="unarchivingJobId === row.id"
              @click="handleUnarchiveJob(row)"
            >
              一键回捞
            </el-button>
            <span v-else class="cell-sub">—</span>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import request from '../utils/request'

export interface ArchivePolicyItem {
  id: number
  policyName: string
  sourceInstanceId: number
  sourceDbName: string
  sourceTableName: string
  pkColumn: string
  filterCondition: string
  retentionDays: number
  targetMode: 'ARCHIVE_DB' | 'COLD_FILE'
  targetInstanceId?: number | null
  targetDbName?: string | null
  targetTableName?: string | null
  batchSize: number
  sleepMs: number
  maxActiveLocks: number
  purgeSource: boolean
  scheduleCron?: string | null
  enabled: boolean
  lastRunAt?: string | null
  lastStatus?: string | null
  lastSummary?: string | null
}

export interface ArchiveJobLogItem {
  id: number
  policyId: number
  policyName: string
  dryRun: boolean
  matchedRows: number
  archivedRows: number
  purgedRows: number
  checksumVerified: boolean
  sha256?: string | null
  checksumDigest?: string | null
  throttledPauses: number
  coldFilePath?: string | null
  status: string
  summary?: string | null
  errorMessage?: string | null
  triggeredBy?: string | null
  startedAt?: string | null
  finishedAt?: string | null
}

const activeTab = ref<'policies' | 'jobs'>('policies')
const instances = ref<any[]>([])
const policies = ref<ArchivePolicyItem[]>([])
const jobs = ref<ArchiveJobLogItem[]>([])
const loadingPolicies = ref(false)
const loadingJobs = ref(false)
const policyKeyword = ref('')
const filterTargetMode = ref('')
const selectedJobPolicyId = ref<number | undefined>(undefined)

const togglingPolicyId = ref<number | null>(null)
const dryRunPolicyId = ref<number | null>(null)
const executingPolicyId = ref<number | null>(null)
const unarchivingJobId = ref<number | null>(null)

const policyDialogVisible = ref(false)
const editingPolicyId = ref<number | null>(null)
const savingPolicy = ref(false)
const sourceDbs = ref<string[]>([])
const sourceTables = ref<string[]>([])
const targetDbs = ref<string[]>([])
const sourceDbsLoading = ref(false)
const sourceTablesLoading = ref(false)

const dryRunDialogVisible = ref(false)
const dryRunResult = ref<any>(null)
const activeDryRunPolicy = ref<ArchivePolicyItem | null>(null)

const policyJobsDrawerVisible = ref(false)
const drawerPolicy = ref<ArchivePolicyItem | null>(null)
const drawerJobs = ref<ArchiveJobLogItem[]>([])
const drawerJobsLoading = ref(false)

const createDefaultForm = () => ({
  policyName: '',
  sourceInstanceId: undefined as number | undefined,
  sourceDbName: '',
  sourceTableName: '',
  pkColumn: 'id',
  filterCondition: '',
  retentionDays: 180,
  targetMode: 'ARCHIVE_DB' as 'ARCHIVE_DB' | 'COLD_FILE',
  targetInstanceId: undefined as number | undefined,
  targetDbName: '',
  targetTableName: '',
  batchSize: 1000,
  sleepMs: 200,
  maxActiveLocks: 10,
  purgeSource: false,
  scheduleCron: '0 0 2 * * ?',
  enabled: true
})

const policyForm = reactive(createDefaultForm())

const enabledPolicyCount = computed(() => policies.value.filter((p) => p.enabled).length)
const purgePolicyCount = computed(() => policies.value.filter((p) => p.purgeSource).length)
const totalArchivedRows = computed(() =>
  jobs.value.reduce((acc, j) => acc + (j.dryRun ? 0 : Number(j.archivedRows || 0)), 0)
)
const totalPurgedRows = computed(() =>
  jobs.value.reduce((acc, j) => acc + (j.dryRun ? 0 : Number(j.purgedRows || 0)), 0)
)
const totalThrottledPauses = computed(() =>
  jobs.value.reduce((acc, j) => acc + Number(j.throttledPauses || 0), 0)
)

const filteredPolicies = computed(() => {
  const kw = policyKeyword.value.trim().toLowerCase()
  return policies.value.filter((p) => {
    if (filterTargetMode.value && p.targetMode !== filterTargetMode.value) return false
    if (!kw) return true
    return (
      String(p.policyName || '').toLowerCase().includes(kw) ||
      String(p.sourceDbName || '').toLowerCase().includes(kw) ||
      String(p.sourceTableName || '').toLowerCase().includes(kw) ||
      String(p.filterCondition || '').toLowerCase().includes(kw)
    )
  })
})

const resolveInstanceName = (id?: number | null): string => {
  if (!id) return '-'
  const found = instances.value.find((inst) => Number(inst.id) === Number(id))
  return found ? found.name : `实例 #${id}`
}

const statusTagType = (status?: string | null): string => {
  const s = String(status || '').toUpperCase()
  if (s === 'SUCCESS' || s === 'COMPLETED' || s === 'DRY_RUN_OK') return 'success'
  if (s === 'RUNNING' || s === 'PENDING') return 'primary'
  if (s === 'CIRCUIT_BROKEN' || s === 'THROTTLED_ABORTED' || s === 'ABORTED' || s === 'PARTIAL') return 'warning'
  if (s === 'FAILED' || s === 'ERROR') return 'danger'
  return 'info'
}

const statusLabel = (status?: string | null): string => {
  const s = String(status || '').toUpperCase()
  const map: Record<string, string> = {
    SUCCESS: '执行成功',
    COMPLETED: '执行成功',
    DRY_RUN_OK: '预检完成',
    RUNNING: '执行中',
    CIRCUIT_BROKEN: '锁熔断中止',
    THROTTLED_ABORTED: '锁熔断中止',
    ABORTED: '安全中止',
    PARTIAL: '部分完成',
    FAILED: '执行失败',
    ERROR: '执行异常'
  }
  return map[s] || status || '-'
}

const formatTime = (val?: string | null): string => {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 19)
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instances.value = []
  }
}

const fetchPolicies = async () => {
  loadingPolicies.value = true
  try {
    const res: any = await request.get('/v1/data-archiving/policies')
    policies.value = Array.isArray(res?.data) ? res.data : []
  } catch (e: any) {
    ElMessage.error(e?.message || '加载冷热归档策略失败')
  } finally {
    loadingPolicies.value = false
  }
}

const fetchJobs = async () => {
  loadingJobs.value = true
  try {
    const params: Record<string, any> = {}
    if (selectedJobPolicyId.value) params.policyId = selectedJobPolicyId.value
    const res: any = await request.get('/v1/data-archiving/jobs', { params })
    jobs.value = Array.isArray(res?.data) ? res.data : []
  } catch (e: any) {
    ElMessage.error(e?.message || '加载归档任务审计日志失败')
  } finally {
    loadingJobs.value = false
  }
}

const refreshAll = async () => {
  await Promise.all([fetchPolicies(), fetchJobs()])
}

const handleTabChange = (tab: string | number) => {
  if (tab === 'jobs') void fetchJobs()
}

const loadDatabasesFor = async (instanceId: number, target: 'source' | 'target') => {
  if (!instanceId) return
  if (target === 'source') sourceDbsLoading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(instanceId))}/databases`)
    const list = Array.isArray(res?.data) ? res.data : []
    if (target === 'source') sourceDbs.value = list
    else targetDbs.value = list
  } catch {
    if (target === 'source') sourceDbs.value = []
    else targetDbs.value = []
  } finally {
    if (target === 'source') sourceDbsLoading.value = false
  }
}

const loadSourceTables = async (instanceId: number, dbName: string) => {
  if (!instanceId || !dbName) {
    sourceTables.value = []
    return
  }
  sourceTablesLoading.value = true
  try {
    const res: any = await request.get(
      `/v1/instance/${encodeURIComponent(String(instanceId))}/databases/${encodeURIComponent(dbName)}/tables`
    )
    const rows = Array.isArray(res?.data) ? res.data : []
    sourceTables.value = rows.map((t: any) => (typeof t === 'string' ? t : t.tableName)).filter(Boolean)
  } catch {
    sourceTables.value = []
  } finally {
    sourceTablesLoading.value = false
  }
}

const handleSourceInstanceChange = (instId: number) => {
  policyForm.sourceDbName = ''
  policyForm.sourceTableName = ''
  sourceTables.value = []
  void loadDatabasesFor(instId, 'source')
}

const handleSourceDbChange = (dbName: string) => {
  policyForm.sourceTableName = ''
  if (policyForm.sourceInstanceId && dbName) {
    void loadSourceTables(policyForm.sourceInstanceId, dbName)
  }
}

const handleTargetInstanceChange = (instId: number) => {
  policyForm.targetDbName = ''
  void loadDatabasesFor(instId, 'target')
}

const openCreateDialog = () => {
  editingPolicyId.value = null
  Object.assign(policyForm, createDefaultForm())
  if (instances.value.length > 0) {
    policyForm.sourceInstanceId = instances.value[0].id
    void loadDatabasesFor(instances.value[0].id, 'source')
  }
  policyDialogVisible.value = true
}

const openEditDialog = (row: ArchivePolicyItem) => {
  editingPolicyId.value = row.id
  Object.assign(policyForm, {
    policyName: row.policyName || '',
    sourceInstanceId: row.sourceInstanceId,
    sourceDbName: row.sourceDbName || '',
    sourceTableName: row.sourceTableName || '',
    pkColumn: row.pkColumn || 'id',
    filterCondition: row.filterCondition || '',
    retentionDays: row.retentionDays ?? 180,
    targetMode: row.targetMode || 'ARCHIVE_DB',
    targetInstanceId: row.targetInstanceId ?? undefined,
    targetDbName: row.targetDbName || '',
    targetTableName: row.targetTableName || '',
    batchSize: row.batchSize || 1000,
    sleepMs: row.sleepMs ?? 200,
    maxActiveLocks: row.maxActiveLocks ?? 10,
    purgeSource: Boolean(row.purgeSource),
    scheduleCron: row.scheduleCron || '',
    enabled: Boolean(row.enabled)
  })
  if (row.sourceInstanceId) {
    void loadDatabasesFor(row.sourceInstanceId, 'source')
    if (row.sourceDbName) void loadSourceTables(row.sourceInstanceId, row.sourceDbName)
  }
  if (row.targetInstanceId) {
    void loadDatabasesFor(row.targetInstanceId, 'target')
  }
  policyDialogVisible.value = true
}

const validatePolicyForm = (): string | null => {
  if (!policyForm.policyName.trim()) return '请填写归档策略名称'
  if (!policyForm.sourceInstanceId) return '请选择源数据库实例'
  if (!policyForm.sourceDbName.trim()) return '请选择或输入源数据库名称'
  if (!policyForm.sourceTableName.trim()) return '请选择或输入源数据表名称'
  if (!/^[A-Za-z0-9_$]+$/.test(policyForm.pkColumn.trim())) return '主键列仅允许字母、数字、下划线或 $'
  if (!policyForm.filterCondition.trim()) return '请填写冷数据 WHERE 筛选条件'
  if (policyForm.filterCondition.includes(';') || /--|\/\*/.test(policyForm.filterCondition)) {
    return '筛选条件禁止包含分号或注释符号'
  }
  if (policyForm.targetMode === 'ARCHIVE_DB') {
    if (!policyForm.targetInstanceId) return '归档库模式下请选择目标实例'
    if (!policyForm.targetDbName.trim()) return '归档库模式下请填写目标归档库'
    if (!policyForm.targetTableName.trim()) return '归档库模式下请填写目标归档表'
  }
  return null
}

const handleSavePolicy = async () => {
  const err = validatePolicyForm()
  if (err) {
    ElMessage.warning(err)
    return
  }
  savingPolicy.value = true
  const payload = {
    policyName: policyForm.policyName.trim(),
    sourceInstanceId: policyForm.sourceInstanceId,
    sourceDbName: policyForm.sourceDbName.trim(),
    sourceTableName: policyForm.sourceTableName.trim(),
    pkColumn: policyForm.pkColumn.trim() || 'id',
    filterCondition: policyForm.filterCondition.trim(),
    retentionDays: policyForm.retentionDays,
    targetMode: policyForm.targetMode,
    targetInstanceId: policyForm.targetMode === 'ARCHIVE_DB' ? policyForm.targetInstanceId : null,
    targetDbName: policyForm.targetMode === 'ARCHIVE_DB' ? policyForm.targetDbName.trim() : null,
    targetTableName: policyForm.targetMode === 'ARCHIVE_DB' ? policyForm.targetTableName.trim() : null,
    batchSize: policyForm.batchSize,
    sleepMs: policyForm.sleepMs,
    maxActiveLocks: policyForm.maxActiveLocks,
    purgeSource: policyForm.purgeSource,
    scheduleCron: policyForm.scheduleCron.trim() || null,
    enabled: policyForm.enabled
  }
  try {
    if (editingPolicyId.value) {
      await request.put(`/v1/data-archiving/policies/${editingPolicyId.value}`, payload)
      ElMessage.success('归档策略已更新')
    } else {
      await request.post('/v1/data-archiving/policies', payload)
      ElMessage.success('归档策略创建成功')
    }
    policyDialogVisible.value = false
    await fetchPolicies()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存归档策略失败')
  } finally {
    savingPolicy.value = false
  }
}

const handleToggleEnabled = async (row: ArchivePolicyItem, nextEnabled: boolean) => {
  togglingPolicyId.value = row.id
  try {
    await request.put(`/v1/data-archiving/policies/${row.id}`, { ...row, enabled: nextEnabled })
    row.enabled = nextEnabled
    ElMessage.success(nextEnabled ? '已启用归档策略' : '已停用归档策略')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '切换策略状态失败')
  } finally {
    togglingPolicyId.value = null
  }
}

const handleDeletePolicy = async (row: ArchivePolicyItem) => {
  try {
    await ElMessageBox.confirm(`确定删除归档策略「${row.policyName}」吗？历史审计日志仍将保留。`, '删除确认', {
      type: 'warning',
      confirmButtonText: '确认删除',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  try {
    await request.delete(`/v1/data-archiving/policies/${row.id}`)
    ElMessage.success('已删除归档策略')
    await fetchPolicies()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '删除策略失败')
  }
}

const handleDryRun = async (row: ArchivePolicyItem) => {
  dryRunPolicyId.value = row.id
  activeDryRunPolicy.value = row
  try {
    const res: any = await request.post(`/v1/data-archiving/policies/${row.id}/dry-run`)
    dryRunResult.value = res?.data || {}
    dryRunDialogVisible.value = true
    void fetchJobs()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '预检估算执行失败')
  } finally {
    dryRunPolicyId.value = null
  }
}

const handleExecutePolicy = async (row: ArchivePolicyItem) => {
  const warnText = row.purgeSource
    ? `策略「${row.policyName}」已开启【校验后清理源表】，归档并完成 SHA-256 校验后将按主键分批删除源表冷数据！确定立即执行？`
    : `确定立即按策略「${row.policyName}」执行分批归档吗？（当前仅归档，不清理源表数据）`
  try {
    await ElMessageBox.confirm(warnText, '确认立即执行归档', {
      type: row.purgeSource ? 'error' : 'warning',
      confirmButtonText: '立即执行',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  executingPolicyId.value = row.id
  try {
    const res: any = await request.post(`/v1/data-archiving/policies/${row.id}/execute`)
    const data = res?.data || {}
    ElMessage.success(
      data.summary ||
        `归档执行完成：命中 ${data.matchedRows ?? 0} 行，归档 ${data.archivedRows ?? 0} 行，清理 ${data.purgedRows ?? 0} 行`
    )
    await refreshAll()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '执行冷数据归档失败')
  } finally {
    executingPolicyId.value = null
  }
}

const executeFromDryRun = async () => {
  const p = activeDryRunPolicy.value
  dryRunDialogVisible.value = false
  if (p) await handleExecutePolicy(p)
}

const canUnarchiveJob = (row: ArchiveJobLogItem): boolean => {
  if (!row || row.dryRun) return false
  if (Number(row.archivedRows || 0) <= 0) return false
  const st = String(row.status || '').toUpperCase()
  return st === 'SUCCESS' || st === 'COMPLETED' || st === 'PARTIAL'
}

const handleUnarchiveJob = async (row: ArchiveJobLogItem) => {
  try {
    await ElMessageBox.confirm(
      `确认对归档任务 #${row.id}（${row.policyName}，共 ${row.archivedRows} 行）执行【一键冷数据回捞 (Unarchive)】？系统将自动复核 SHA-256 摘要并幂等写回源表。`,
      '一键冷数据回捞确认',
      {
        type: 'warning',
        confirmButtonText: '确认回捞恢复',
        cancelButtonText: '取消'
      }
    )
  } catch {
    return
  }
  unarchivingJobId.value = row.id
  try {
    const res: any = await request.post(`/v1/data-archiving/jobs/${encodeURIComponent(String(row.id))}/unarchive`, {
      dryRun: false
    })
    const d = res?.data || {}
    ElMessage.success(
      d.summary ||
        `冷数据回捞完成：校验通过并幂等恢复 ${d.restoredRows ?? d.unarchivedRows ?? row.archivedRows} 行`
    )
    await fetchJobs()
    if (policyJobsDrawerVisible.value) await refreshDrawerJobs()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '冷数据回捞失败')
  } finally {
    unarchivingJobId.value = null
  }
}

const refreshDrawerJobs = async () => {
  if (!drawerPolicy.value) return
  drawerJobsLoading.value = true
  try {
    const res: any = await request.get('/v1/data-archiving/jobs', {
      params: { policyId: drawerPolicy.value.id }
    })
    drawerJobs.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    drawerJobs.value = []
  } finally {
    drawerJobsLoading.value = false
  }
}

const openPolicyJobsDrawer = (row: ArchivePolicyItem) => {
  drawerPolicy.value = row
  policyJobsDrawerVisible.value = true
  void refreshDrawerJobs()
}

onMounted(async () => {
  await loadInstances()
  await refreshAll()
})
</script>

<style scoped>
.archiving-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 12px;
}

.page-header h2 {
  margin: 0 0 6px;
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
}

.subtitle {
  margin: 0;
  font-size: 13px;
  color: var(--c-text-3);
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.kpi-row {
  margin-bottom: 2px;
}

.kpi-card :deep(.el-card__body) {
  padding: 14px 16px;
}

.kpi-label {
  font-size: 12px;
  color: var(--c-text-3);
  margin-bottom: 6px;
}

.kpi-value {
  font-size: 22px;
  font-weight: 700;
  color: var(--c-text);
  font-variant-numeric: tabular-nums;
}

.kpi-value.is-accent {
  color: var(--c-accent);
}

.kpi-value.is-warn {
  color: var(--c-warning);
}

.kpi-sep {
  color: var(--c-text-4);
  font-weight: 400;
}

.kpi-sub {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--c-text-3);
}

.filter-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.cell-title {
  font-weight: 600;
  color: var(--c-text);
  margin-bottom: 4px;
}

.cell-mono {
  font-weight: 600;
  font-size: 12.5px;
  color: var(--c-text);
}

.cell-sub {
  font-size: 12px;
  color: var(--c-text-3);
}

.ellipsis-line {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 190px;
}

.filter-code {
  display: inline-block;
  max-width: 210px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-size: 11.5px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.row-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.counts-strip {
  display: flex;
  gap: 8px;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.text-accent {
  color: var(--c-accent);
}

.text-danger {
  color: var(--c-danger);
}

.cron-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.chip-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.preset-tag {
  cursor: pointer;
}

.purge-row {
  width: 100%;
}

.drawer-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 10px;
}
</style>
