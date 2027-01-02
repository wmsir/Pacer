<template>
  <div class="enterprise-ops-page page-container">
    <!-- 顶部总控栏 -->
    <header class="ops-hero">
      <div class="ops-hero-left">
        <div class="ops-title-row">
          <h2 class="ops-title">企业级数据库运维与数据安全总控台</h2>
          <el-tag size="small" type="primary" effect="plain">全链路可信治理</el-tag>
        </div>
        <p class="ops-subtitle">
          集中覆盖时间点行级闪回回滚、全库敏感字段自动探测与一键脱敏、分区表生命周期预建清理、真实健康巡检与主从拓扑血缘，以及异构数据库迁移兼容性评估。
        </p>
      </div>
      <div class="ops-context-bar">
        <el-select
          v-model="selectedInstanceId"
          placeholder="选择目标实例"
          filterable
          style="width: 240px;"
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
          style="width: 190px;"
          :loading="databasesLoading"
          :disabled="!selectedInstanceId"
          @change="handleDbChanged"
        >
          <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
        </el-select>
        <el-button type="primary" plain @click="openAiRcaDrawer">AI DBA 根因诊断</el-button>
        <el-button :icon="Refresh" @click="refreshActiveTab">刷新当前模块</el-button>
      </div>
    </header>

    <el-tabs v-model="activeTab" type="border-card" class="ops-tabs" @tab-change="handleTabChange">
      <!-- ==================== Tab 1: 时间点闪回与误删改回滚 ==================== -->
      <el-tab-pane label="时间点闪回与误删改回滚" name="flashback">
        <div class="panel-header-row">
          <div>
            <strong>行级时间点闪回与逆向回滚生成</strong>
            <div class="panel-sub">
              支持粘贴 ROW 模式 Binlog 日志片段，或指定实例与时间窗口自动提取误删改前后镜像并生成精准补偿 Undo SQL。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-radio-group v-model="flashbackForm.mode" size="small">
              <el-radio-button value="BINLOG">粘贴 Binlog 片段解析</el-radio-button>
              <el-radio-button value="LIVE_EXTRACT">在线直连拉取 Binlog / 多方言闪回</el-radio-button>
              <el-radio-button value="AS_OF_TIMESTAMP">按实例时间点快照回溯</el-radio-button>
            </el-radio-group>
            <el-button size="small" plain @click="insertSampleBinlog">载入示例 Binlog</el-button>
          </div>
        </div>

        <el-form label-width="110px" class="compact-form">
          <el-row :gutter="16">
            <el-col :xs="24" :md="8">
              <el-form-item label="目标表名">
                <el-input v-model="flashbackForm.tableName" placeholder="选填，如 orders（留空自动解析）" clearable />
              </el-form-item>
            </el-col>
            <el-col :xs="24" :md="8">
              <el-form-item label="开始时间">
                <el-date-picker
                  v-model="flashbackForm.startTime"
                  type="datetime"
                  value-format="YYYY-MM-DD HH:mm:ss"
                  placeholder="选择误操作开始时间"
                  style="width: 100%;"
                />
              </el-form-item>
            </el-col>
            <el-col :xs="24" :md="8">
              <el-form-item label="结束时间">
                <el-date-picker
                  v-model="flashbackForm.endTime"
                  type="datetime"
                  value-format="YYYY-MM-DD HH:mm:ss"
                  placeholder="选择误操作结束时间"
                  style="width: 100%;"
                />
              </el-form-item>
            </el-col>
          </el-row>

          <el-form-item v-if="flashbackForm.mode === 'BINLOG'" label="Binlog 片段">
            <el-input
              v-model="flashbackForm.binlogText"
              type="textarea"
              :rows="6"
              placeholder="粘贴 mysqlbinlog -v --base64-output=DECODE-ROWS 导出的 ROW 片段（含 ### UPDATE / ### DELETE / ### INSERT 与 @1=... 行镜像）"
            />
          </el-form-item>

          <template v-if="flashbackForm.mode === 'LIVE_EXTRACT'">
            <el-alert
              type="info"
              :closable="false"
              show-icon
              style="margin-bottom: 12px;"
              title="无需手工登录服务器导出日志：平台将直连目标实例，按数据库方言自动采集 Binlog 位点事件、逻辑复制槽变更或时间点快照并构建逆向 Undo SQL。"
            />
            <el-row :gutter="16">
              <el-col :xs="24" :md="6">
                <el-form-item label="闪回提取方言">
                  <el-select v-model="flashbackForm.liveDialect" style="width: 100%;">
                    <el-option value="AUTO" label="自动识别实例方言" />
                    <el-option value="MYSQL" label="MySQL / MariaDB / OceanBase" />
                    <el-option value="POSTGRESQL" label="PostgreSQL 逻辑槽 (WAL)" />
                    <el-option value="ORACLE" label="Oracle / 达梦时间点闪回" />
                    <el-option value="TIDB" label="TiDB 历史快照回溯" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :xs="24" :md="6">
                <el-form-item label="日志文件 / 槽名">
                  <el-input v-model="flashbackForm.binlogFile" placeholder="选填，如 mysql-bin.000012 或逻辑槽名" clearable />
                </el-form-item>
              </el-col>
              <el-col :xs="24" :md="6">
                <el-form-item label="起始位点 (Pos)">
                  <el-input-number v-model="flashbackForm.startPosition" :min="0" :step="100" style="width: 100%;" />
                </el-form-item>
              </el-col>
              <el-col :xs="24" :md="6">
                <el-form-item label="最大提取条数">
                  <el-input-number v-model="flashbackForm.maxEvents" :min="10" :max="2000" :step="50" style="width: 100%;" />
                </el-form-item>
              </el-col>
            </el-row>
            <el-row :gutter="16">
              <el-col :xs="24" :md="12">
                <el-form-item label="ROW 二进制协议">
                  <el-switch
                    v-model="flashbackForm.useBinaryDumpProtocol"
                    active-text="启用直连 ROW 二进制流协议解包（COM_BINLOG_DUMP）"
                    inactive-text="标准事件采集"
                  />
                </el-form-item>
              </el-col>
              <el-col :xs="24" :md="12">
                <el-form-item label="离线二进制 Base64">
                  <el-input
                    v-model="flashbackForm.rawBinaryBase64"
                    placeholder="选填：粘贴原始 .bin 日志 Base64 字节流直接按 ROW 协议解码"
                    clearable
                  />
                </el-form-item>
              </el-col>
            </el-row>
          </template>

          <el-form-item>
            <el-button type="primary" :loading="flashbackLoading" @click="runFlashbackPreview">
              解析前后镜像并生成 Undo SQL
            </el-button>
            <el-button
              v-if="flashbackUndoSql"
              type="success"
              :loading="flashbackTicketLoading"
              @click="createFlashbackTicket"
            >
              一键转审批工单
            </el-button>
            <el-button v-if="flashbackUndoSql" plain @click="prefillFlashbackToCreateTicket">
              带入新建工单页复核
            </el-button>
            <el-button v-if="flashbackUndoSql" plain @click="copyText(flashbackUndoSql, 'Undo 回滚脚本')">
              复制 Undo SQL
            </el-button>
          </el-form-item>
        </el-form>

        <div v-if="flashbackResult" class="result-section">
          <el-alert
            type="success"
            :closable="false"
            show-icon
            style="margin-bottom: 12px;"
            :title="flashbackResult.summary || `已解析 ${flashbackDiffRows.length} 行变更镜像，并生成对应逆向 Undo 回滚 SQL`"
          />

          <h4 class="sub-heading">行级前后镜像对比 ({{ flashbackDiffRows.length }} 行)</h4>
          <el-table :data="flashbackDiffRows" border stripe size="small" max-height="300" style="margin-bottom: 14px;">
            <el-table-column type="index" label="#" width="52" align="center" />
            <el-table-column label="原事件" width="100" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="flashbackOpTagType(row.operation || row.eventType)">
                  {{ row.operation || row.eventType || 'UPDATE' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="tableName" label="目标表" width="160" show-overflow-tooltip />
            <el-table-column label="变更前镜像 (Before)" min-width="230">
              <template #default="{ row }">
                <code class="json-snippet before-cell">{{ formatImageObject(row.beforeValues ?? row.before) }}</code>
              </template>
            </el-table-column>
            <el-table-column label="变更后镜像 (After)" min-width="230">
              <template #default="{ row }">
                <code class="json-snippet after-cell">{{ formatImageObject(row.afterValues ?? row.after) }}</code>
              </template>
            </el-table-column>
            <el-table-column label="单行 Undo SQL" min-width="260" show-overflow-tooltip>
              <template #default="{ row }">
                <code class="mono-inline">{{ row.undoSql || '-' }}</code>
              </template>
            </el-table-column>
          </el-table>

          <h4 class="sub-heading">完整补偿 Undo SQL 脚本</h4>
          <pre class="code-panel">{{ flashbackUndoSql }}</pre>
        </div>
      </el-tab-pane>

      <!-- ==================== Tab 2: 全库敏感字段自动探测 ==================== -->
      <el-tab-pane label="全库敏感字段自动探测" name="discovery">
        <div class="panel-header-row">
          <div>
            <strong>全库敏感字段自动发现与批量脱敏治理</strong>
            <div class="panel-sub">
              结合元数据字段语义与低负载样本正则及校验和规则，自动识别手机号、身份证、银行卡、邮箱、密钥等 L1~L4 敏感列。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button type="primary" :loading="discoveryScanning" @click="triggerSensitiveScan">
              启动敏感字段扫描
            </el-button>
            <el-button
              type="success"
              :disabled="selectedFindings.length === 0"
              :loading="discoveryApplying"
              @click="applySelectedMaskingRules"
            >
              一键批量写入脱敏规则 ({{ selectedFindings.length }})
            </el-button>
          </div>
        </div>

        <div class="kpi-strip">
          <div class="kpi-box">
            <span class="kpi-lbl">探测命中字段总数</span>
            <strong class="kpi-num">{{ discoveryFindings.length }}</strong>
          </div>
          <div class="kpi-box is-danger">
            <span class="kpi-lbl">L4 极敏感</span>
            <strong class="kpi-num">{{ countFindingsByLevel('L4') }}</strong>
          </div>
          <div class="kpi-box is-warning">
            <span class="kpi-lbl">L3 高敏感</span>
            <strong class="kpi-num">{{ countFindingsByLevel('L3') }}</strong>
          </div>
          <div class="kpi-box">
            <span class="kpi-lbl">L1 / L2 一般与较敏感</span>
            <strong class="kpi-num">{{ countFindingsByLevel('L1') + countFindingsByLevel('L2') }}</strong>
          </div>
          <div class="kpi-box is-success">
            <span class="kpi-lbl">已写入脱敏规则</span>
            <strong class="kpi-num">{{ appliedFindingsCount }}</strong>
          </div>
        </div>

        <div class="filter-bar">
          <el-radio-group v-model="discoveryLevelFilter" size="small">
            <el-radio-button value="ALL">全部级别</el-radio-button>
            <el-radio-button value="L4">L4 极敏感</el-radio-button>
            <el-radio-button value="L3">L3 高敏感</el-radio-button>
            <el-radio-button value="L2">L2 较敏感</el-radio-button>
            <el-radio-button value="L1">L1 内部级</el-radio-button>
          </el-radio-group>
          <el-input
            v-model="discoveryKeyword"
            size="small"
            clearable
            placeholder="过滤表名、列名或敏感类别..."
            style="width: 240px;"
          />
          <el-checkbox v-model="discoveryOnlyUnapplied" size="small">仅显示未落盘规则</el-checkbox>
          <el-button size="small" :loading="discoveryLoading" @click="loadSensitiveFindings">刷新结果</el-button>
        </div>

        <el-table
          :data="filteredFindings"
          v-loading="discoveryLoading"
          border
          stripe
          size="small"
          row-key="id"
          @selection-change="handleFindingSelectionChange"
        >
          <el-table-column type="selection" width="46" :selectable="isFindingSelectable" />
          <el-table-column prop="dbName" label="数据库" width="130" show-overflow-tooltip />
          <el-table-column prop="tableName" label="表名" width="160" show-overflow-tooltip />
          <el-table-column prop="columnName" label="敏感列名" width="150">
            <template #default="{ row }">
              <code class="mono-inline">{{ row.columnName }}</code>
            </template>
          </el-table-column>
          <el-table-column prop="dataType" label="字段类型" width="110" />
          <el-table-column label="敏感分类" width="125">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ formatSensitiveCategory(row.sensitiveCategory) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="敏感级别" width="95" align="center">
            <template #default="{ row }">
              <el-tag size="small" effect="dark" :type="levelTagType(row.sensitivityLevel)">
                {{ row.sensitivityLevel || 'L3' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="置信度" width="120">
            <template #default="{ row }">
              <el-progress :percentage="Number(row.confidenceScore || 80)" :stroke-width="10" />
            </template>
          </el-table-column>
          <el-table-column prop="recommendedAlgorithm" label="建议脱敏算法" width="140" />
          <el-table-column label="规则状态" width="105" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="isRuleApplied(row) ? 'success' : 'warning'">
                {{ isRuleApplied(row) ? '已生效' : '待配置' }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- ==================== Tab 3: 分区表自动预建与生命周期 ==================== -->
      <el-tab-pane label="分区表自动预建与生命周期" name="partition">
        <div class="panel-header-row">
          <div>
            <strong>分区表自动预建与过期分区生命周期策略</strong>
            <div class="panel-sub">
              按天 / 按月 / 按季自动预建未来 RANGE 分区，避免零点写入失败，并按保留周期安全清理过期历史分区。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="partitionLoading" @click="loadPartitionPolicies">刷新策略</el-button>
            <el-button type="primary" size="small" @click="openPartitionDialog()">+ 新增分区策略</el-button>
          </div>
        </div>

        <el-table :data="partitionPolicies" v-loading="partitionLoading" border stripe size="small">
          <el-table-column prop="policyName" label="策略名称" min-width="160" />
          <el-table-column label="目标库表" min-width="190">
            <template #default="{ row }">
              <span>{{ getInstanceLabel(row.instanceId) }} / <b>{{ row.dbName }}.{{ row.tableName }}</b></span>
            </template>
          </el-table-column>
          <el-table-column prop="partitionColumn" label="分区键" width="115" />
          <el-table-column label="周期粒度" width="100" align="center">
            <template #default="{ row }">
              <el-tag size="small" type="primary" effect="plain">{{ formatGranularity(row.granularity) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="预建 / 保留" width="130" align="center">
            <template #default="{ row }">
              提前 {{ row.advanceCount ?? 3 }} · 保留 {{ row.retentionCount ?? 12 }}
            </template>
          </el-table-column>
          <el-table-column label="清理过期" width="90" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="Number(row.dropExpired) === 1 || row.dropExpired === true ? 'warning' : 'info'">
                {{ Number(row.dropExpired) === 1 || row.dropExpired === true ? '自动卸载' : '仅预建' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="最近执行" min-width="160">
            <template #default="{ row }">
              <div v-if="row.lastRunStatus">
                <el-tag size="small" :type="row.lastRunStatus === 'SUCCESS' ? 'success' : 'danger'">
                  {{ row.lastRunStatus }}
                </el-tag>
                <span class="time-muted">{{ formatDateTime(row.lastRunAt) }}</span>
              </div>
              <span v-else class="time-muted">尚未执行</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="80" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="Number(row.enabled) === 1 || row.enabled === true ? 'success' : 'info'">
                {{ Number(row.enabled) === 1 || row.enabled === true ? '启用' : '停用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="230" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" :loading="runningPolicyId === row.id" @click="runPartitionPolicy(row, true)">
                预演 DDL
              </el-button>
              <el-button link type="success" :loading="runningPolicyId === row.id" @click="runPartitionPolicy(row, false)">
                立即执行
              </el-button>
              <el-button link type="warning" @click="openPartitionDialog(row)">编辑</el-button>
              <el-button link type="danger" @click="deletePartitionPolicy(row.id)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <!-- 分区策略执行结果展示 -->
        <el-card v-if="partitionRunOutput" shadow="never" style="margin-top: 14px;">
          <template #header>
            <div class="panel-header-row" style="margin-bottom: 0;">
              <strong>最近分区策略执行 / 预演结果（{{ partitionRunOutput.policyName }}）</strong>
              <el-button size="small" plain @click="copyText(partitionRunOutput.ddlText, '分区 DDL')">复制 DDL</el-button>
            </div>
          </template>
          <p class="panel-sub" style="margin-bottom: 8px;">{{ partitionRunOutput.summary }}</p>
          <pre class="code-panel">{{ partitionRunOutput.ddlText }}</pre>
        </el-card>
      </el-tab-pane>

      <!-- ==================== Tab 4: 健康巡检 · 主从拓扑 · 数据资产血缘 ==================== -->
      <el-tab-pane label="健康巡检 · 主从拓扑 · 资产血缘" name="inspection">
        <el-row :gutter="16">
          <!-- 左：真实数据库健康巡检 -->
          <el-col :xs="24" :lg="14">
            <el-card shadow="never" class="inner-card" v-loading="inspectionLoading">
              <template #header>
                <div class="panel-header-row" style="margin-bottom: 0;">
                  <strong>数据库真实健康巡检</strong>
                  <div class="panel-btn-group">
                    <el-button type="primary" size="small" :loading="generatingInspection" @click="generateInspectionReport">
                      立即执行巡检
                    </el-button>
                    <el-button
                      v-if="activeInspectionReport?.id"
                      size="small"
                      plain
                      @click="exportInspectionHtml(activeInspectionReport.id)"
                    >
                      导出 HTML 报告
                    </el-button>
                  </div>
                </div>
              </template>

              <div v-if="activeInspectionReport" class="inspection-hero">
                <div class="score-gauge">
                  <svg viewBox="0 0 120 120" width="112" height="112" aria-label="健康评分">
                    <circle cx="60" cy="60" r="50" fill="none" stroke="var(--c-border)" stroke-width="10" />
                    <circle
                      cx="60"
                      cy="60"
                      r="50"
                      fill="none"
                      :stroke="scoreColor(activeInspectionReport.healthScore)"
                      stroke-width="10"
                      stroke-linecap="round"
                      :stroke-dasharray="`${Math.round((activeInspectionReport.healthScore / 100) * 314)} 314`"
                      transform="rotate(-90 60 60)"
                    />
                    <text x="60" y="58" text-anchor="middle" font-size="24" font-weight="700" fill="currentColor">
                      {{ activeInspectionReport.healthScore }}
                    </text>
                    <text x="60" y="76" text-anchor="middle" font-size="11" fill="var(--c-text-3)">健康分</text>
                  </svg>
                </div>
                <div class="inspection-summary-col">
                  <div class="insp-meta-line">
                    <b>{{ activeInspectionReport.instanceName || getInstanceLabel(selectedInstanceId) }}</b>
                    <el-tag size="small" :type="scoreTagType(activeInspectionReport.healthScore)">
                      {{ activeInspectionReport.healthScore >= 85 ? '健康良好' : activeInspectionReport.healthScore >= 65 ? '存在隐患' : '高危需治理' }}
                    </el-tag>
                    <span class="time-muted">{{ formatDateTime(activeInspectionReport.createdAt) }}</span>
                  </div>
                  <p class="panel-sub">{{ activeInspectionReport.summaryText || '已完成真实元数据、索引、碎片率与自增键水位采集。' }}</p>
                  <div class="metric-chips">
                    <el-tag v-for="(val, key) in activeInspectionMetrics" :key="String(key)" size="small" effect="plain" type="info">
                      {{ formatInspectionMetricKey(String(key)) }}: <b>{{ val }}</b>
                    </el-tag>
                  </div>
                </div>
              </div>
              <el-empty v-else description="点击「立即执行巡检」采集当前实例真实健康评分" :image-size="64" />

              <el-table
                v-if="activeInspectionFindings.length > 0"
                :data="activeInspectionFindings"
                size="small"
                border
                stripe
                max-height="240"
                style="margin-top: 12px;"
              >
                <el-table-column label="级别" width="84" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="severityTagType(row.severity || row.level)">
                      {{ row.severity || row.level || 'WARN' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column prop="category" label="检查项" width="120" />
                <el-table-column label="风险明细" min-width="200" show-overflow-tooltip>
                  <template #default="{ row }">{{ row.detail || row.message || row.title }}</template>
                </el-table-column>
                <el-table-column label="治理建议" min-width="190" show-overflow-tooltip>
                  <template #default="{ row }">{{ row.suggestion || row.recommendation || '-' }}</template>
                </el-table-column>
              </el-table>

              <div v-if="inspectionReports.length > 0" style="margin-top: 14px;">
                <h4 class="sub-heading">历史巡检报告 ({{ inspectionReports.length }})</h4>
                <el-table :data="inspectionReports" size="small" border max-height="170">
                  <el-table-column prop="reportCode" label="报告编号" width="150" />
                  <el-table-column prop="instanceName" label="实例" min-width="130" />
                  <el-table-column label="健康分" width="85" align="center">
                    <template #default="{ row }">
                      <el-tag size="small" :type="scoreTagType(row.healthScore)">{{ row.healthScore }} 分</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="时间" width="155">
                    <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
                  </el-table-column>
                  <el-table-column label="操作" width="135">
                    <template #default="{ row }">
                      <el-button link type="primary" @click="selectInspectionReport(row)">查看</el-button>
                      <el-button link type="success" @click="exportInspectionHtml(row.id)">导出 HTML</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </div>
            </el-card>
          </el-col>

          <!-- 右：主从复制延迟拓扑 -->
          <el-col :xs="24" :lg="10">
            <el-card shadow="never" class="inner-card" v-loading="topologyLoading">
              <template #header>
                <div class="panel-header-row" style="margin-bottom: 0;">
                  <strong>主从复制拓扑与实时延迟</strong>
                  <el-button size="small" plain @click="loadTopology">探测拓扑</el-button>
                </div>
              </template>

              <div v-if="topologyNodes.length > 0" class="topology-stage">
                <div class="topology-note" v-if="topologyProbeNote">{{ topologyProbeNote }}</div>
                <div class="topology-list">
                  <div
                    v-for="(node, idx) in topologyNodes"
                    :key="node.id || idx"
                    class="topo-node-card"
                    :class="node.role === 'MASTER' || node.role === 'PRIMARY' ? 'is-master' : 'is-replica'"
                  >
                    <div class="topo-node-head">
                      <el-tag size="small" :type="node.role === 'MASTER' || node.role === 'PRIMARY' ? 'danger' : 'primary'" effect="dark">
                        {{ node.role || 'NODE' }}
                      </el-tag>
                      <strong class="topo-host">{{ node.host || node.name || `节点 #${idx + 1}` }}</strong>
                      <el-tag
                        v-if="node.lagSeconds !== null && node.lagSeconds !== undefined"
                        size="small"
                        :type="Number(node.lagSeconds) > 5 ? 'danger' : 'success'"
                        style="margin-left: auto;"
                      >
                        延迟 {{ node.lagSeconds }}s
                      </el-tag>
                    </div>
                    <div class="topo-meta-grid">
                      <span>IO 线程：<b>{{ node.ioRunning ?? '-' }}</b></span>
                      <span>SQL 线程：<b>{{ node.sqlRunning ?? '-' }}</b></span>
                      <span>状态：<b>{{ node.status || 'ONLINE' }}</b></span>
                    </div>
                    <div v-if="node.gtid || node.position" class="topo-gtid">
                      位点 / GTID：<code>{{ node.gtid || node.position }}</code>
                    </div>
                  </div>
                </div>
              </div>
              <el-empty v-else description="暂未探测到主从节点（或当前为单机模式）" :image-size="60" />
            </el-card>
          </el-col>
        </el-row>

        <!-- 下半区：数据资产概览与交互式 SVG 表血缘关系图 -->
        <el-card shadow="never" class="inner-card" style="margin-top: 16px;" v-loading="assetLoading">
          <template #header>
            <div class="panel-header-row" style="margin-bottom: 0;">
              <div>
                <strong>数据资产概览与交互式表血缘图谱</strong>
                <span class="panel-sub" style="margin-left: 10px;">聚合外键约束、视图依赖与审计关联 SQL 自动推导上下游关系</span>
              </div>
              <div class="panel-btn-group">
                <el-input
                  v-model="lineageTableFilter"
                  size="small"
                  clearable
                  placeholder="输入核心表名过滤血缘（可选）"
                  style="width: 210px;"
                  @keyup.enter="loadAssetAndLineage"
                />
                <el-button size="small" type="primary" plain @click="loadAssetAndLineage">刷新血缘图谱</el-button>
              </div>
            </div>
          </template>

          <div v-if="assetOverviewItems.length > 0" class="kpi-strip" style="margin-bottom: 14px;">
            <div v-for="item in assetOverviewItems" :key="item.label" class="kpi-box">
              <span class="kpi-lbl">{{ item.label }}</span>
              <strong class="kpi-num">{{ item.value }}</strong>
            </div>
          </div>

          <div v-if="lineageLayout.nodes.length > 0" class="lineage-svg-stage">
            <div class="lineage-legend">
              <span>节点数：<b>{{ lineageLayout.nodes.length }}</b> · 血缘边：<b>{{ lineageLayout.edges.length }}</b></span>
              <span v-if="selectedLineageNodeId" class="lineage-focus-tip">
                已聚焦：<b>{{ selectedLineageNodeId }}</b>（高亮上下游关联表）
                <el-button link size="small" type="primary" @click="clearLineageSelection">清除聚焦</el-button>
              </span>
              <span v-else class="time-muted">点击任意表节点可高亮上下游血缘链路</span>
            </div>
            <div class="lineage-scroll">
              <svg :width="lineageLayout.width" :height="lineageLayout.height" :viewBox="`0 0 ${lineageLayout.width} ${lineageLayout.height}`">
                <defs>
                  <marker id="ops-lineage-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
                    <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
                  </marker>
                  <marker id="ops-lineage-arrow-hi" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
                    <path d="M 0 1 L 10 5 L 0 9 z" fill="#2563eb" />
                  </marker>
                </defs>
                <g v-for="(edge, idx) in lineageLayout.edges" :key="`le-${idx}`">
                  <path
                    :d="edge.path"
                    fill="none"
                    :stroke="isEdgeHighlighted(edge) ? '#2563eb' : '#94a3b8'"
                    :stroke-width="isEdgeHighlighted(edge) ? 2.4 : 1.5"
                    :opacity="selectedLineageNodeId && !isEdgeHighlighted(edge) ? 0.25 : 0.9"
                    :marker-end="isEdgeHighlighted(edge) ? 'url(#ops-lineage-arrow-hi)' : 'url(#ops-lineage-arrow)'"
                  />
                  <text
                    v-if="edge.label"
                    :x="edge.labelX"
                    :y="edge.labelY"
                    text-anchor="middle"
                    font-size="10.5"
                    fill="#475569"
                  >
                    {{ edge.label }}
                  </text>
                </g>
                <g
                  v-for="node in lineageLayout.nodes"
                  :key="node.id"
                  class="lineage-node-g"
                  :opacity="selectedLineageNodeId && !isNodeHighlighted(node.id) ? 0.3 : 1"
                  @click="toggleLineageNode(node.id)"
                >
                  <rect
                    :x="node.x"
                    :y="node.y"
                    :width="node.w"
                    :height="node.h"
                    rx="8"
                    :fill="selectedLineageNodeId === node.id ? '#eff6ff' : 'var(--c-surface)'"
                    :stroke="selectedLineageNodeId === node.id ? '#2563eb' : (node.kind === 'VIEW' ? '#10b981' : '#cbd5e1')"
                    :stroke-width="selectedLineageNodeId === node.id ? 2.4 : 1.4"
                  />
                  <text :x="node.x + 12" :y="node.y + 22" font-size="12.5" font-weight="700" fill="var(--c-text)">
                    {{ truncateLabel(node.label, 20) }}
                  </text>
                  <text :x="node.x + 12" :y="node.y + 40" font-size="10.5" fill="var(--c-text-3)">
                    {{ node.kind || 'TABLE' }}{{ node.subtitle ? ` · ${truncateLabel(node.subtitle, 16)}` : '' }}
                  </text>
                </g>
              </svg>
            </div>
          </div>
          <el-empty v-else description="当前数据库暂无可渲染的血缘节点，请点击刷新血缘图谱" :image-size="64" />
        </el-card>
      </el-tab-pane>

      <!-- ==================== Tab 5: 异构数据库迁移语法兼容性评估 ==================== -->
      <el-tab-pane label="异构迁移语法兼容性评估" name="migration">
        <div class="panel-header-row">
          <div>
            <strong>多引擎异构数据库迁移兼容性扫描与自动改写</strong>
            <div class="panel-sub">
              支持 Oracle / MySQL / PostgreSQL / TiDB / OceanBase / 达梦源目标方言互评，输出兼容率仪表、风险点清单及左右改写对比。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" plain @click="insertSampleMigrationSql">载入 Oracle → PG 示例</el-button>
          </div>
        </div>

        <div class="migration-controls">
          <div class="dialect-pair">
            <span class="ctrl-lbl">源数据库方言：</span>
            <el-select v-model="migrationForm.sourceDialect" style="width: 155px;">
              <el-option v-for="d in DIALECT_OPTIONS" :key="d.value" :label="d.label" :value="d.value" />
            </el-select>
            <el-button size="small" plain @click="swapMigrationDialects">⇄ 互换</el-button>
            <span class="ctrl-lbl">目标数据库方言：</span>
            <el-select v-model="migrationForm.targetDialect" style="width: 155px;">
              <el-option v-for="d in DIALECT_OPTIONS" :key="d.value" :label="d.label" :value="d.value" />
            </el-select>
          </div>
          <el-checkbox v-model="migrationForm.includeDbSampling">同时结合当前选中库抽样 DDL 评估</el-checkbox>
          <el-button type="primary" :loading="migrationLoading" @click="runMigrationAssess">
            执行兼容性评估与改写
          </el-button>
        </div>

        <el-input
          v-model="migrationForm.sqlText"
          type="textarea"
          :rows="6"
          placeholder="粘贴待迁移的建表 DDL、视图、函数或业务 SQL 批处理脚本..."
          style="margin-bottom: 14px;"
        />

        <div v-if="migrationReport" class="result-section">
          <div class="migration-summary-row">
            <div class="score-gauge">
              <svg viewBox="0 0 120 120" width="110" height="110" aria-label="迁移兼容率">
                <circle cx="60" cy="60" r="50" fill="none" stroke="var(--c-border)" stroke-width="10" />
                <circle
                  cx="60"
                  cy="60"
                  r="50"
                  fill="none"
                  :stroke="scoreColor(migrationScore)"
                  stroke-width="10"
                  stroke-linecap="round"
                  :stroke-dasharray="`${Math.round((migrationScore / 100) * 314)} 314`"
                  transform="rotate(-90 60 60)"
                />
                <text x="60" y="58" text-anchor="middle" font-size="22" font-weight="700" fill="currentColor">
                  {{ migrationScore }}%
                </text>
                <text x="60" y="76" text-anchor="middle" font-size="11" fill="var(--c-text-3)">兼容率</text>
              </svg>
            </div>
            <div class="kpi-strip" style="flex: 1; margin-bottom: 0;">
              <div class="kpi-box">
                <span class="kpi-lbl">迁移方向</span>
                <strong class="kpi-num" style="font-size: 16px;">{{ migrationForm.sourceDialect }} → {{ migrationForm.targetDialect }}</strong>
              </div>
              <div class="kpi-box is-danger">
                <span class="kpi-lbl">需人工介入项</span>
                <strong class="kpi-num">{{ migrationBlockingCount }}</strong>
              </div>
              <div class="kpi-box is-warning">
                <span class="kpi-lbl">语法差异提示</span>
                <strong class="kpi-num">{{ migrationIssues.length }}</strong>
              </div>
              <div class="kpi-box is-success">
                <span class="kpi-lbl">自动改写状态</span>
                <strong class="kpi-num" style="font-size: 16px;">{{ migrationRewrittenSql ? '已生成改写 SQL' : '无需改写' }}</strong>
              </div>
            </div>
          </div>

          <h4 class="sub-heading" style="margin-top: 14px;">不兼容语法与改造明细 ({{ migrationIssues.length }})</h4>
          <el-table :data="migrationIssues" border stripe size="small" max-height="230" style="margin-bottom: 14px;">
            <el-table-column label="级别" width="90" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="severityTagType(row.severity)">{{ row.severity || 'WARN' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="ruleCode" label="规则编码" width="150" show-overflow-tooltip />
            <el-table-column label="源语法特征" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.sourceConstruct || row.feature || row.original || '-' }}</template>
            </el-table-column>
            <el-table-column label="问题与改写建议" min-width="260">
              <template #default="{ row }">{{ row.suggestion || row.message || row.description || '-' }}</template>
            </el-table-column>
            <el-table-column label="自动改写" width="95" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.autoRewritten ? 'success' : 'warning'">
                  {{ row.autoRewritten ? '已自动改写' : '人工复核' }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>

          <div class="panel-header-row" style="margin-bottom: 8px;">
            <h4 class="sub-heading" style="margin: 0;">源方言 vs 目标方言自动改写左右对比</h4>
            <div class="panel-btn-group">
              <el-button size="small" plain @click="copyText(migrationRewrittenSql, '改写后目标 SQL')">复制目标 SQL</el-button>
              <el-button size="small" type="primary" plain @click="sendRewrittenToTicket">携带改写脚本建变更工单</el-button>
            </div>
          </div>
          <div class="side-diff-box">
            <div class="side-diff-head">
              <span>源方言 SQL ({{ migrationForm.sourceDialect }})</span>
              <span>自动改写目标 SQL ({{ migrationForm.targetDialect }})</span>
            </div>
            <div class="side-diff-body">
              <div v-for="(row, idx) in migrationDiffRows" :key="idx" class="side-diff-row">
                <div class="diff-cell" :class="`diff-${row.leftType.toLowerCase()}`">
                  <span class="diff-ln">{{ row.leftLineNo ?? '' }}</span>
                  <span class="diff-txt">{{ row.leftText }}</span>
                </div>
                <div class="diff-cell" :class="`diff-${row.rightType.toLowerCase()}`">
                  <span class="diff-ln">{{ row.rightLineNo ?? '' }}</span>
                  <span class="diff-txt">{{ row.rightText }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>

      <!-- ==================== Tab 6: CDC 流式复制管道 ==================== -->
      <el-tab-pane label="CDC 流式复制管道" name="cdc">
        <CdcPipelinePanel
          ref="cdcPanelRef"
          :instances="instances"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
        />
      </el-tab-pane>

      <!-- ==================== Tab 7: 版本化 Schema 迁移台账 ==================== -->
      <el-tab-pane label="Schema 版本迁移台账" name="migrations">
        <MigrationLedgerPanel
          ref="migrationsPanelRef"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
        />
      </el-tab-pane>

      <!-- ==================== Tab 8: 生产流量回放与影子压测 ==================== -->
      <el-tab-pane label="流量回放与影子压测" name="replay">
        <WorkloadReplayPanel
          ref="replayPanelRef"
          :instances="instances"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
        />
      </el-tab-pane>

      <!-- ==================== Tab 9: 开发特性分支沙箱库 ==================== -->
      <el-tab-pane label="开发特性分支沙箱" name="branches">
        <DatabaseBranchPanel
          ref="branchesPanelRef"
          :instances="instances"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
        />
      </el-tab-pane>

      <!-- ==================== Tab 10: 表空间存储热力图与瘦身顾问 ==================== -->
      <el-tab-pane label="表空间热力图与瘦身" name="storage-bloat">
        <StorageBloatAdvisorPanel
          ref="storageBloatPanelRef"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
        />
      </el-tab-pane>
    </el-tabs>

    <!-- AI DBA 自主只读工具链根因诊断抽屉（静态同步引入） -->
    <AiDbaRcaDrawer
      v-model="aiRcaDrawerVisible"
      :instances="instances"
      :instance-id="selectedInstanceId"
      :db-name="selectedDbName"
    />

    <!-- 新建/编辑分区生命周期策略弹窗 -->
    <el-dialog v-model="partitionDialogVisible" :title="partitionForm.id ? '编辑分区生命周期策略' : '新增分区生命周期策略'" width="580px" destroy-on-close>
      <el-form :model="partitionForm" label-width="120px">
        <el-form-item label="策略名称" required>
          <el-input v-model="partitionForm.policyName" placeholder="例如：订单流水表按月自动预建" />
        </el-form-item>
        <el-form-item label="目标实例" required>
          <el-select v-model="partitionForm.instanceId" filterable style="width: 100%;" placeholder="选择实例">
            <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标数据库" required>
          <el-input v-model="partitionForm.dbName" placeholder="例如：orders_prod" />
        </el-form-item>
        <el-form-item label="目标分区表" required>
          <el-input v-model="partitionForm.tableName" placeholder="例如：order_events" />
        </el-form-item>
        <el-form-item label="分区时间字段" required>
          <el-input v-model="partitionForm.partitionColumn" placeholder="created_at" />
        </el-form-item>
        <el-form-item label="分区粒度">
          <el-radio-group v-model="partitionForm.granularity">
            <el-radio value="DAILY">按天 (DAILY)</el-radio>
            <el-radio value="MONTHLY">按月 (MONTHLY)</el-radio>
            <el-radio value="QUARTERLY">按季 (QUARTERLY)</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="提前预建个数">
              <el-input-number v-model="partitionForm.advanceCount" :min="1" :max="24" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="保留周期个数">
              <el-input-number v-model="partitionForm.retentionCount" :min="1" :max="120" style="width: 100%;" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="自动卸载过期">
          <el-switch v-model="partitionForm.dropExpired" active-text="开启过期清理" inactive-text="仅预建不删除" />
        </el-form-item>
        <el-form-item label="启用定时巡检">
          <el-switch v-model="partitionForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="partitionDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="partitionSaving" @click="savePartitionPolicy">保存策略</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import { setTicketPrefill } from '../utils/ticketPrefill'
import { buildSideBySideDdlDiff } from '../utils/webSqlIntel'
import CdcPipelinePanel from '../components/ops/CdcPipelinePanel.vue'
import MigrationLedgerPanel from '../components/ops/MigrationLedgerPanel.vue'
import WorkloadReplayPanel from '../components/ops/WorkloadReplayPanel.vue'
import DatabaseBranchPanel from '../components/ops/DatabaseBranchPanel.vue'
import StorageBloatAdvisorPanel from '../components/ops/StorageBloatAdvisorPanel.vue'
import AiDbaRcaDrawer from '../components/ops/AiDbaRcaDrawer.vue'

const route = useRoute()
const router = useRouter()

type OpsTabKey =
  | 'flashback'
  | 'discovery'
  | 'partition'
  | 'inspection'
  | 'migration'
  | 'cdc'
  | 'migrations'
  | 'replay'
  | 'branches'
  | 'storage-bloat'

const activeTab = ref<OpsTabKey>('flashback')
const aiRcaDrawerVisible = ref(false)
const cdcPanelRef = ref<InstanceType<typeof CdcPipelinePanel> | null>(null)
const migrationsPanelRef = ref<InstanceType<typeof MigrationLedgerPanel> | null>(null)
const replayPanelRef = ref<InstanceType<typeof WorkloadReplayPanel> | null>(null)
const branchesPanelRef = ref<InstanceType<typeof DatabaseBranchPanel> | null>(null)
const storageBloatPanelRef = ref<InstanceType<typeof StorageBloatAdvisorPanel> | null>(null)

const openAiRcaDrawer = () => {
  aiRcaDrawerVisible.value = true
}
const instances = ref<any[]>([])
const instancesLoading = ref(false)
const databases = ref<string[]>([])
const databasesLoading = ref(false)
const selectedInstanceId = ref<number | string | ''>('')
const selectedDbName = ref('')

const DIALECT_OPTIONS = [
  { label: 'Oracle', value: 'ORACLE' },
  { label: 'MySQL', value: 'MYSQL' },
  { label: 'PostgreSQL', value: 'POSTGRESQL' },
  { label: 'TiDB', value: 'TIDB' },
  { label: 'OceanBase', value: 'OCEANBASE' },
  { label: '达梦 (Dameng)', value: 'DAMENG' }
]

const getInstanceLabel = (id: number | string | null | undefined) => {
  const hit = instances.value.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
}

const formatDateTime = (v: any) => {
  if (!v) return '-'
  const d = new Date(v)
  return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString()
}

const copyText = async (text: string, label: string) => {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`已复制${label}`)
  } catch {
    ElMessage.warning('浏览器剪贴板受限，请手动选择复制')
  }
}

const loadInstances = async () => {
  instancesLoading.value = true
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
    const qInst = route.query.instanceId ? String(route.query.instanceId) : ''
    const qDb = route.query.dbName ? String(route.query.dbName) : ''
    const hit = qInst ? instances.value.find((i) => String(i.id) === qInst) : instances.value[0]
    if (hit) {
      selectedInstanceId.value = hit.id
      await loadDatabases(hit.id, qDb)
    }
  } catch {
    instances.value = []
  } finally {
    instancesLoading.value = false
  }
}

const loadDatabases = async (instanceId: number | string, preferredDb = '') => {
  if (!instanceId) {
    databases.value = []
    selectedDbName.value = ''
    return
  }
  databasesLoading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(instanceId))}/databases`)
    databases.value = Array.isArray(res?.data) ? res.data : []
    if (preferredDb && databases.value.includes(preferredDb)) {
      selectedDbName.value = preferredDb
    } else if (!selectedDbName.value || !databases.value.includes(selectedDbName.value)) {
      selectedDbName.value = databases.value[0] || ''
    }
  } catch {
    databases.value = []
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

// ==================== Tab 1: 时间点闪回与误删改回滚 ====================
const flashbackForm = reactive({
  mode: 'BINLOG' as 'BINLOG' | 'LIVE_EXTRACT' | 'AS_OF_TIMESTAMP',
  tableName: '',
  startTime: '',
  endTime: '',
  binlogText: '',
  liveDialect: 'AUTO',
  binlogFile: '',
  startPosition: 4,
  maxEvents: 200,
  useBinaryDumpProtocol: true,
  rawBinaryBase64: ''
})
const flashbackLoading = ref(false)
const flashbackTicketLoading = ref(false)
const flashbackResult = ref<any>(null)

const flashbackDiffRows = computed<any[]>(() => {
  const r = flashbackResult.value
  if (!r) return []
  return Array.isArray(r.rows)
    ? r.rows
    : Array.isArray(r.diffs)
      ? r.diffs
      : Array.isArray(r.changes)
        ? r.changes
        : Array.isArray(r.events)
          ? r.events
          : []
})

const flashbackUndoSql = computed(() => {
  const r = flashbackResult.value
  if (!r) return ''
  if (typeof r.undoSql === 'string' && r.undoSql.trim()) return r.undoSql
  if (typeof r.undoScript === 'string' && r.undoScript.trim()) return r.undoScript
  if (typeof r.rollbackSql === 'string' && r.rollbackSql.trim()) return r.rollbackSql
  if (Array.isArray(r.undoStatements)) return r.undoStatements.join('\n')
  return flashbackDiffRows.value.map((row) => row.undoSql).filter(Boolean).join('\n')
})

const insertSampleBinlog = () => {
  flashbackForm.mode = 'BINLOG'
  flashbackForm.tableName = flashbackForm.tableName || 'orders'
  const db = selectedDbName.value || 'shop_prod'
  flashbackForm.binlogText = `### UPDATE \`${db}\`.\`orders\`
### WHERE
###   @1=10086
###   @2='PAID'
###   @3=299.00
### SET
###   @1=10086
###   @2='CANCELLED'
###   @3=0.00
### DELETE FROM \`${db}\`.\`orders\`
### WHERE
###   @1=10087
###   @2='PAID'
###   @3=599.00`
}

const runFlashbackPreview = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先在顶部选择目标数据库实例')
    return
  }
  if (flashbackForm.mode === 'BINLOG' && !flashbackForm.binlogText.trim()) {
    ElMessage.warning('请粘贴 Binlog 片段或点击「载入示例 Binlog」')
    return
  }
  flashbackLoading.value = true
  try {
    if (flashbackForm.mode === 'LIVE_EXTRACT') {
      if (flashbackForm.rawBinaryBase64.trim()) {
        const decRes: any = await request.post('/v1/power-ops/flashback/decode-row-binlog', {
          instanceId: selectedInstanceId.value,
          dbName: selectedDbName.value,
          tableName: flashbackForm.tableName.trim() || undefined,
          binlogBase64: flashbackForm.rawBinaryBase64.trim(),
          maxEvents: flashbackForm.maxEvents
        })
        flashbackResult.value = decRes?.data || null
        ElMessage.success('ROW 二进制流帧解码与逆向 Undo SQL 生成完成')
        return
      }
      const res: any = await request.post('/v1/power-ops/flashback/extract-live', {
        instanceId: selectedInstanceId.value,
        dbName: selectedDbName.value,
        tableName: flashbackForm.tableName.trim() || undefined,
        dialect: flashbackForm.liveDialect === 'AUTO' ? undefined : flashbackForm.liveDialect,
        binlogFile: flashbackForm.binlogFile.trim() || undefined,
        logicalSlotName: flashbackForm.binlogFile.trim() || undefined,
        startPosition: flashbackForm.startPosition || undefined,
        startTime: flashbackForm.startTime || undefined,
        endTime: flashbackForm.endTime || undefined,
        targetTimestamp: flashbackForm.startTime || undefined,
        useBinaryDumpProtocol: flashbackForm.useBinaryDumpProtocol,
        limit: flashbackForm.maxEvents
      })
      flashbackResult.value = res?.data || null
      ElMessage.success(
        flashbackForm.useBinaryDumpProtocol
          ? '已通过 ROW 二进制协议直连解包并生成逆向 Undo SQL'
          : '在线直连闪回事件拉取与逆向 Undo SQL 生成完成'
      )
      return
    }
    const res: any = await request.post('/v1/power-ops/flashback/preview', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      tableName: flashbackForm.tableName.trim() || undefined,
      targetTimestamp: flashbackForm.startTime || undefined,
      binlogText: flashbackForm.mode === 'BINLOG' ? flashbackForm.binlogText : undefined,
      mode: flashbackForm.mode
    })
    flashbackResult.value = res?.data || null
    ElMessage.success('时间点闪回镜像解析与 Undo SQL 生成完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '闪回解析失败')
  } finally {
    flashbackLoading.value = false
  }
}

const createFlashbackTicket = async () => {
  if (!flashbackUndoSql.value) return
  flashbackTicketLoading.value = true
  try {
    const res: any = await request.post('/v1/power-ops/flashback/create-ticket', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      undoSql: flashbackUndoSql.value,
      autoSubmit: true,
      expectedRows: Math.max(1, flashbackDiffRows.value.length),
      reason: `时间点闪回误删改数据恢复（表：${flashbackForm.tableName || '自动解析'}）`
    })
    const data = res?.data || {}
    if (data.ticketId || data.id) {
      ElMessage.success(`已成功创建闪回恢复工单 #${data.ticketId || data.id}`)
      router.push(`/ticket/${data.ticketId || data.id}`)
      return
    }
    prefillFlashbackToCreateTicket()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '生成恢复工单失败')
  } finally {
    flashbackTicketLoading.value = false
  }
}

const prefillFlashbackToCreateTicket = () => {
  if (!flashbackUndoSql.value || !selectedInstanceId.value) return
  setTicketPrefill({
    instanceId: selectedInstanceId.value,
    dbName: selectedDbName.value,
    sqlText: flashbackUndoSql.value,
    type: 'DML_CHANGE',
    reason: `时间点闪回补偿恢复（${selectedDbName.value || '默认库'}${flashbackForm.tableName ? '.' + flashbackForm.tableName : ''}）`
  })
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}

const flashbackOpTagType = (op?: string): 'danger' | 'warning' | 'success' | 'info' => {
  const s = String(op || '').toUpperCase()
  if (s.includes('DELETE')) return 'danger'
  if (s.includes('UPDATE')) return 'warning'
  if (s.includes('INSERT')) return 'success'
  return 'info'
}

const formatImageObject = (obj: any) => {
  if (!obj) return '-'
  if (typeof obj === 'string') return obj
  try {
    return JSON.stringify(obj)
  } catch {
    return String(obj)
  }
}

// ==================== Tab 2: 全库敏感字段自动探测 ====================
const discoveryLoading = ref(false)
const discoveryScanning = ref(false)
const discoveryApplying = ref(false)
const discoveryFindings = ref<any[]>([])
const selectedFindings = ref<any[]>([])
const discoveryLevelFilter = ref('ALL')
const discoveryKeyword = ref('')
const discoveryOnlyUnapplied = ref(false)

const isRuleApplied = (row: any) => Number(row?.ruleApplied) === 1 || row?.ruleApplied === true
const isFindingSelectable = (row: any) => !isRuleApplied(row)

const countFindingsByLevel = (lvl: string) =>
  discoveryFindings.value.filter((f) => String(f.sensitivityLevel || '').toUpperCase() === lvl).length

const appliedFindingsCount = computed(() => discoveryFindings.value.filter(isRuleApplied).length)

const filteredFindings = computed(() => {
  const kw = discoveryKeyword.value.trim().toLowerCase()
  return discoveryFindings.value.filter((f) => {
    if (discoveryLevelFilter.value !== 'ALL' && String(f.sensitivityLevel || '').toUpperCase() !== discoveryLevelFilter.value) {
      return false
    }
    if (discoveryOnlyUnapplied.value && isRuleApplied(f)) return false
    if (!kw) return true
    return (
      String(f.tableName || '').toLowerCase().includes(kw) ||
      String(f.columnName || '').toLowerCase().includes(kw) ||
      String(f.sensitiveCategory || '').toLowerCase().includes(kw) ||
      String(f.columnComment || '').toLowerCase().includes(kw)
    )
  })
})

const handleFindingSelectionChange = (rows: any[]) => {
  selectedFindings.value = rows
}

const loadSensitiveFindings = async () => {
  discoveryLoading.value = true
  try {
    const res: any = await request.get('/v1/power-ops/sensitive-discovery/findings', {
      params: {
        instanceId: selectedInstanceId.value || undefined,
        dbName: selectedDbName.value || undefined
      }
    })
    const raw = res?.data
    discoveryFindings.value = Array.isArray(raw) ? raw : Array.isArray(raw?.findings) ? raw.findings : []
  } catch {
    discoveryFindings.value = []
  } finally {
    discoveryLoading.value = false
  }
}

const triggerSensitiveScan = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先选择目标数据库实例')
    return
  }
  discoveryScanning.value = true
  try {
    const res: any = await request.post('/v1/power-ops/sensitive-discovery/scan', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined,
      sampleData: true
    })
    const data = res?.data
    const count = Array.isArray(data?.findings) ? data.findings.length : Number(data?.foundCount ?? 0)
    ElMessage.success(`全库敏感字段扫描完成，发现 ${count} 个候选敏感列`)
    await loadSensitiveFindings()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '敏感字段扫描失败')
  } finally {
    discoveryScanning.value = false
  }
}

const applySelectedMaskingRules = async () => {
  const ids = selectedFindings.value.map((r) => r.id).filter(Boolean)
  if (ids.length === 0) return
  discoveryApplying.value = true
  try {
    const res: any = await request.post('/v1/power-ops/sensitive-discovery/apply-rules', {
      findingIds: ids,
      instanceId: selectedInstanceId.value || undefined,
      dbName: selectedDbName.value || undefined
    })
    const applied = res?.data?.appliedCount ?? ids.length
    ElMessage.success(`已批量写入并激活 ${applied} 条动态脱敏规则`)
    selectedFindings.value = []
    await loadSensitiveFindings()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '批量写入脱敏规则失败')
  } finally {
    discoveryApplying.value = false
  }
}

const levelTagType = (lvl?: string): 'danger' | 'warning' | 'primary' | 'info' => {
  const s = String(lvl || '').toUpperCase()
  if (s === 'L4') return 'danger'
  if (s === 'L3') return 'warning'
  if (s === 'L2') return 'primary'
  return 'info'
}

const formatSensitiveCategory = (cat?: string) => {
  const map: Record<string, string> = {
    PHONE: '手机号',
    ID_CARD: '身份证号',
    BANK_CARD: '银行卡号',
    EMAIL: '电子邮箱',
    NAME: '个人姓名',
    ADDRESS: '居住地址',
    SECRET_TOKEN: '密钥/令牌'
  }
  return map[String(cat || '').toUpperCase()] || cat || '敏感字段'
}

// ==================== Tab 3: 分区表自动预建与生命周期 ====================
const partitionLoading = ref(false)
const partitionSaving = ref(false)
const runningPolicyId = ref<number | null>(null)
const partitionPolicies = ref<any[]>([])
const partitionDialogVisible = ref(false)
const partitionRunOutput = ref<{ policyName: string; summary: string; ddlText: string } | null>(null)

const partitionForm = reactive<any>({
  id: null,
  policyName: '',
  instanceId: '',
  dbName: '',
  tableName: '',
  partitionColumn: 'created_at',
  granularity: 'MONTHLY',
  advanceCount: 3,
  retentionCount: 12,
  dropExpired: false,
  enabled: true
})

const formatGranularity = (g?: string) => {
  const map: Record<string, string> = { DAILY: '按天', MONTHLY: '按月', QUARTERLY: '按季' }
  return map[String(g || '').toUpperCase()] || g || '按月'
}

const loadPartitionPolicies = async () => {
  partitionLoading.value = true
  try {
    const res: any = await request.get('/v1/power-ops/partition-policies', {
      params: { instanceId: selectedInstanceId.value || undefined }
    })
    partitionPolicies.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    partitionPolicies.value = []
  } finally {
    partitionLoading.value = false
  }
}

const openPartitionDialog = (row?: any) => {
  if (row) {
    Object.assign(partitionForm, {
      id: row.id,
      policyName: row.policyName || '',
      instanceId: row.instanceId,
      dbName: row.dbName || '',
      tableName: row.tableName || '',
      partitionColumn: row.partitionColumn || 'created_at',
      granularity: row.granularity || 'MONTHLY',
      advanceCount: Number(row.advanceCount ?? 3),
      retentionCount: Number(row.retentionCount ?? 12),
      dropExpired: Number(row.dropExpired) === 1 || row.dropExpired === true,
      enabled: Number(row.enabled) === 1 || row.enabled === true
    })
  } else {
    Object.assign(partitionForm, {
      id: null,
      policyName: '',
      instanceId: selectedInstanceId.value || '',
      dbName: selectedDbName.value || '',
      tableName: '',
      partitionColumn: 'created_at',
      granularity: 'MONTHLY',
      advanceCount: 3,
      retentionCount: 12,
      dropExpired: false,
      enabled: true
    })
  }
  partitionDialogVisible.value = true
}

const savePartitionPolicy = async () => {
  if (!partitionForm.policyName.trim() || !partitionForm.instanceId || !partitionForm.dbName.trim() || !partitionForm.tableName.trim()) {
    ElMessage.warning('请完整填写策略名称、实例、数据库与分区表名')
    return
  }
  partitionSaving.value = true
  try {
    await request.post('/v1/power-ops/partition-policies', {
      ...partitionForm,
      dropExpired: partitionForm.dropExpired ? 1 : 0,
      enabled: partitionForm.enabled ? 1 : 0
    })
    ElMessage.success('分区表生命周期策略已保存')
    partitionDialogVisible.value = false
    await loadPartitionPolicies()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存策略失败')
  } finally {
    partitionSaving.value = false
  }
}

const deletePartitionPolicy = async (id: number) => {
  try {
    await ElMessageBox.confirm('确定删除该分区生命周期策略吗？不会影响数据库中已存在的分区数据。', '删除确认', {
      type: 'warning'
    })
    await request.delete(`/v1/power-ops/partition-policies/${id}`)
    ElMessage.success('已删除策略')
    await loadPartitionPolicies()
  } catch {
    // cancelled
  }
}

const runPartitionPolicy = async (row: any, dryRun: boolean) => {
  runningPolicyId.value = row.id
  try {
    const res: any = await request.post(`/v1/power-ops/partition-policies/${row.id}/run`, { dryRun })
    const d = res?.data || {}
    const ddlList: string[] = Array.isArray(d.ddlStatements)
      ? d.ddlStatements
      : Array.isArray(d.generatedDdl)
        ? d.generatedDdl
        : d.ddl
          ? [String(d.ddl)]
          : []
    partitionRunOutput.value = {
      policyName: row.policyName,
      summary: d.summary || (dryRun ? '预演完成，未对目标库执行真实变更' : '分区维护执行完成'),
      ddlText: ddlList.join('\n') || '-- 当前未来分区均已齐备，无需新增 DDL'
    }
    ElMessage.success(dryRun ? '分区维护 DDL 预演成功' : '分区表自动维护已执行')
    await loadPartitionPolicies()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '执行分区策略失败')
  } finally {
    runningPolicyId.value = null
  }
}

// ==================== Tab 4: 真实健康巡检 · 主从拓扑 · 数据资产血缘 ====================
const inspectionLoading = ref(false)
const generatingInspection = ref(false)
const inspectionReports = ref<any[]>([])
const activeInspectionReport = ref<any>(null)

const topologyLoading = ref(false)
const topologyData = ref<any>(null)

const assetLoading = ref(false)
const assetOverview = ref<any>(null)
const lineageRaw = ref<any>(null)
const lineageTableFilter = ref('')
const selectedLineageNodeId = ref<string | null>(null)

const parseMaybeJson = (v: any) => {
  if (!v) return null
  if (typeof v === 'object') return v
  try {
    return JSON.parse(String(v))
  } catch {
    return null
  }
}

const activeInspectionFindings = computed<any[]>(() => {
  const r = activeInspectionReport.value
  if (!r) return []
  const arr = r.findings ?? parseMaybeJson(r.findingsJson)
  return Array.isArray(arr) ? arr : []
})

const activeInspectionMetrics = computed<Record<string, any>>(() => {
  const r = activeInspectionReport.value
  if (!r) return {}
  const m = r.metrics ?? parseMaybeJson(r.metricsJson)
  return m && typeof m === 'object' && !Array.isArray(m) ? m : {}
})

const formatInspectionMetricKey = (k: string) => {
  const map: Record<string, string> = {
    tablesWithoutPk: '无主键表',
    redundantIndexes: '冗余索引',
    highFragmentTables: '高碎片表',
    autoIncWarnings: '自增键预警',
    longTransactions: '长事务',
    connectionUsagePct: '连接池水位%',
    totalTables: '扫描总表数',
    replicationLagSec: '主从延迟(s)'
  }
  return map[k] || k
}

const scoreColor = (score: number) => {
  if (score >= 85) return '#10b981'
  if (score >= 65) return '#f59e0b'
  return '#ef4444'
}

const scoreTagType = (score: number): 'success' | 'warning' | 'danger' => {
  if (score >= 85) return 'success'
  if (score >= 65) return 'warning'
  return 'danger'
}

const severityTagType = (sev?: string): 'danger' | 'warning' | 'info' | 'success' => {
  const s = String(sev || '').toUpperCase()
  if (s === 'HIGH' || s === 'CRITICAL' || s === 'BLOCK' || s === 'ERROR') return 'danger'
  if (s === 'MEDIUM' || s === 'WARN' || s === 'WARNING') return 'warning'
  if (s === 'LOW' || s === 'OK' || s === 'PASS') return 'success'
  return 'info'
}

const loadInspectionReports = async () => {
  inspectionLoading.value = true
  try {
    const res: any = await request.get('/v1/inspection/reports', {
      params: { instanceId: selectedInstanceId.value || undefined }
    })
    const list = Array.isArray(res?.data) ? res.data : []
    inspectionReports.value = list
    if (list.length > 0 && !activeInspectionReport.value) {
      activeInspectionReport.value = list[0]
    }
  } catch {
    inspectionReports.value = []
  } finally {
    inspectionLoading.value = false
  }
}

const selectInspectionReport = (row: any) => {
  activeInspectionReport.value = row
}

const generateInspectionReport = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先选择要巡检的数据库实例')
    return
  }
  generatingInspection.value = true
  try {
    const res: any = await request.post('/v1/inspection/generate', null, {
      params: { instanceId: selectedInstanceId.value }
    })
    if (res?.data) {
      activeInspectionReport.value = res.data
    }
    ElMessage.success('真实数据库健康巡检完成')
    await loadInspectionReports()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '生成巡检报告失败')
  } finally {
    generatingInspection.value = false
  }
}

const exportInspectionHtml = async (reportId: number | string) => {
  try {
    const res: any = await request.get(`/v1/inspection/reports/${encodeURIComponent(String(reportId))}/export-html`, {
      responseType: 'text'
    })
    const html = typeof res === 'string' ? res : typeof res?.data === 'string' ? res.data : ''
    if (!html) {
      ElMessage.warning('未获取到可导出的巡检报告内容')
      return
    }
    const blob = new Blob([html], { type: 'text/html;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `inspection_report_${reportId}.html`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
    ElMessage.success('巡检 HTML 报告已下载')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '导出巡检 HTML 报告失败')
  }
}

const topologyNodes = computed<any[]>(() => {
  const d = topologyData.value
  if (!d) return []
  if (Array.isArray(d.nodes)) return d.nodes
  const list: any[] = []
  if (d.master) list.push({ role: 'MASTER', ...d.master })
  if (Array.isArray(d.replicas)) {
    for (const r of d.replicas) list.push({ role: 'REPLICA', ...r })
  }
  if (Array.isArray(d.slaves)) {
    for (const s of d.slaves) list.push({ role: 'REPLICA', ...s })
  }
  if (list.length === 0 && (d.host || d.role || d.instanceName)) {
    list.push({
      role: d.role || 'STANDALONE',
      host: d.host || d.instanceName,
      lagSeconds: d.secondsBehindMaster ?? d.lagSeconds ?? 0,
      ioRunning: d.ioRunning ?? d.slaveIoRunning,
      sqlRunning: d.sqlRunning ?? d.slaveSqlRunning,
      gtid: d.gtid || d.executedGtidSet,
      status: d.status || 'ONLINE'
    })
  }
  return list
})

const topologyProbeNote = computed(() => topologyData.value?.probeStatus || topologyData.value?.message || '')

const loadTopology = async () => {
  if (!selectedInstanceId.value) return
  topologyLoading.value = true
  try {
    const res: any = await request.get('/v1/release/topology', {
      params: { instanceId: selectedInstanceId.value }
    })
    topologyData.value = res?.data || null
  } catch {
    topologyData.value = null
  } finally {
    topologyLoading.value = false
  }
}

const assetOverviewItems = computed(() => {
  const d = assetOverview.value
  if (!d || typeof d !== 'object') return []
  const items: Array<{ label: string; value: string | number }> = []
  const mapping: Array<[string, string]> = [
    ['totalInstances', '纳管实例数'],
    ['instanceCount', '纳管实例数'],
    ['totalDatabases', '数据库总数'],
    ['totalTables', '表资产总数'],
    ['tableCount', '表资产总数'],
    ['sensitiveColumns', '已识别敏感列'],
    ['maskingRuleCount', '生效脱敏规则'],
    ['lineageEdgeCount', '血缘关联边']
  ]
  const seen = new Set<string>()
  for (const [key, label] of mapping) {
    if (d[key] !== undefined && !seen.has(label)) {
      seen.add(label)
      items.push({ label, value: d[key] })
    }
  }
  return items
})

const loadAssetAndLineage = async () => {
  assetLoading.value = true
  try {
    const [ovRes, linRes]: any = await Promise.all([
      request.get('/v1/asset/overview', {
        params: { instanceId: selectedInstanceId.value || undefined, dbName: selectedDbName.value || undefined },
        silentError: true
      } as any),
      request.get('/v1/asset/lineage', {
        params: {
          instanceId: selectedInstanceId.value || undefined,
          dbName: selectedDbName.value || undefined,
          tableName: lineageTableFilter.value.trim() || undefined
        },
        silentError: true
      } as any)
    ])
    assetOverview.value = ovRes?.data || null
    lineageRaw.value = linRes?.data || null
    selectedLineageNodeId.value = null
  } catch {
    lineageRaw.value = null
  } finally {
    assetLoading.value = false
  }
}

const lineageLayout = computed(() => {
  const raw = lineageRaw.value
  const rawNodes: Array<{ id: string; label: string; kind: string; subtitle: string }> = []
  const rawEdges: Array<{ from: string; to: string; label: string }> = []
  const nodeMap = new Map<string, { id: string; label: string; kind: string; subtitle: string }>()

  const ensureNode = (id: string, kind = 'TABLE', subtitle = '') => {
    if (!id) return
    if (!nodeMap.has(id)) {
      const n = { id, label: id, kind, subtitle }
      nodeMap.set(id, n)
      rawNodes.push(n)
    }
  }

  if (Array.isArray(raw)) {
    for (const item of raw) {
      const src = String(item.source || item.from || item.upstream || '')
      const dst = String(item.target || item.to || item.downstream || '')
      if (src) ensureNode(src, 'TABLE')
      if (dst) ensureNode(dst, 'TABLE')
      if (src && dst) rawEdges.push({ from: src, to: dst, label: String(item.relation || item.type || '') })
    }
  } else if (raw && typeof raw === 'object') {
    for (const n of Array.isArray(raw.nodes) ? raw.nodes : []) {
      const id = String(n.id || n.name || n.tableName || '')
      ensureNode(id, String(n.type || n.kind || 'TABLE').toUpperCase(), String(n.dbName || n.comment || ''))
    }
    for (const e of Array.isArray(raw.edges) ? raw.edges : []) {
      const src = String(e.source || e.from || '')
      const dst = String(e.target || e.to || '')
      if (src) ensureNode(src)
      if (dst) ensureNode(dst)
      if (src && dst) rawEdges.push({ from: src, to: dst, label: String(e.relation || e.label || e.type || '') })
    }
  }

  if (rawNodes.length === 0) {
    return { width: 640, height: 180, nodes: [], edges: [] }
  }

  // Assign layered columns via simple topological depth
  const inDeg = new Map<string, number>()
  const adj = new Map<string, string[]>()
  for (const n of rawNodes) {
    inDeg.set(n.id, 0)
    adj.set(n.id, [])
  }
  for (const e of rawEdges) {
    if (e.from !== e.to) {
      adj.get(e.from)?.push(e.to)
      inDeg.set(e.to, (inDeg.get(e.to) || 0) + 1)
    }
  }
  const layerMap = new Map<string, number>()
  const queue = rawNodes.filter((n) => (inDeg.get(n.id) || 0) === 0).map((n) => n.id)
  if (queue.length === 0) queue.push(rawNodes[0].id)
  for (const id of queue) layerMap.set(id, 0)
  while (queue.length > 0) {
    const cur = queue.shift()!
    const curLayer = layerMap.get(cur) || 0
    for (const nxt of adj.get(cur) || []) {
      const nextLayer = Math.min(curLayer + 1, 5)
      if (!layerMap.has(nxt) || (layerMap.get(nxt) || 0) < nextLayer) {
        layerMap.set(nxt, nextLayer)
        queue.push(nxt)
      }
    }
  }
  for (const n of rawNodes) {
    if (!layerMap.has(n.id)) layerMap.set(n.id, 0)
  }

  const columns = new Map<number, typeof rawNodes>()
  for (const n of rawNodes) {
    const col = layerMap.get(n.id) || 0
    const bucket = columns.get(col) || []
    bucket.push(n)
    columns.set(col, bucket)
  }

  const nodeW = 186
  const nodeH = 54
  const gapX = 96
  const gapY = 24
  const padX = 24
  const padY = 24

  const positionedNodes: Array<{ id: string; label: string; kind: string; subtitle: string; x: number; y: number; w: number; h: number }> = []
  const posById = new Map<string, { x: number; y: number; w: number; h: number }>()
  let maxRows = 1
  const sortedColKeys = Array.from(columns.keys()).sort((a, b) => a - b)

  sortedColKeys.forEach((colKey, colIdx) => {
    const bucket = columns.get(colKey) || []
    if (bucket.length > maxRows) maxRows = bucket.length
    bucket.forEach((n, rowIdx) => {
      const x = padX + colIdx * (nodeW + gapX)
      const y = padY + rowIdx * (nodeH + gapY)
      positionedNodes.push({ ...n, x, y, w: nodeW, h: nodeH })
      posById.set(n.id, { x, y, w: nodeW, h: nodeH })
    })
  })

  const positionedEdges = rawEdges
    .map((e) => {
      const fromPos = posById.get(e.from)
      const toPos = posById.get(e.to)
      if (!fromPos || !toPos) return null
      const x1 = fromPos.x + fromPos.w
      const y1 = fromPos.y + fromPos.h / 2
      const x2 = toPos.x
      const y2 = toPos.y + toPos.h / 2
      const cx = (x1 + x2) / 2
      return {
        from: e.from,
        to: e.to,
        label: e.label,
        path: `M ${x1} ${y1} C ${cx} ${y1}, ${cx} ${y2}, ${x2} ${y2}`,
        labelX: cx,
        labelY: (y1 + y2) / 2 - 5
      }
    })
    .filter((x): x is NonNullable<typeof x> => Boolean(x))

  const width = Math.max(680, padX * 2 + sortedColKeys.length * nodeW + Math.max(0, sortedColKeys.length - 1) * gapX)
  const height = Math.max(200, padY * 2 + maxRows * nodeH + Math.max(0, maxRows - 1) * gapY)
  return { width, height, nodes: positionedNodes, edges: positionedEdges }
})

const toggleLineageNode = (id: string) => {
  selectedLineageNodeId.value = selectedLineageNodeId.value === id ? null : id
}

const clearLineageSelection = () => {
  selectedLineageNodeId.value = null
}

const isEdgeHighlighted = (edge: { from: string; to: string }) => {
  if (!selectedLineageNodeId.value) return false
  return edge.from === selectedLineageNodeId.value || edge.to === selectedLineageNodeId.value
}

const isNodeHighlighted = (nodeId: string) => {
  if (!selectedLineageNodeId.value) return true
  if (nodeId === selectedLineageNodeId.value) return true
  return lineageLayout.value.edges.some(
    (e) =>
      (e.from === selectedLineageNodeId.value && e.to === nodeId) ||
      (e.to === selectedLineageNodeId.value && e.from === nodeId)
  )
}

const truncateLabel = (s: string, max: number) => (s.length <= max ? s : `${s.slice(0, max - 1)}…`)

// ==================== Tab 5: 异构数据库迁移语法兼容性评估 ====================
const migrationForm = reactive({
  sourceDialect: 'ORACLE',
  targetDialect: 'POSTGRESQL',
  sqlText: '',
  includeDbSampling: false
})
const migrationLoading = ref(false)
const migrationReport = ref<any>(null)

const insertSampleMigrationSql = () => {
  migrationForm.sourceDialect = 'ORACLE'
  migrationForm.targetDialect = 'POSTGRESQL'
  migrationForm.sqlText = `CREATE TABLE T_ORDER_AUDIT (
  ID NUMBER(19) PRIMARY KEY,
  ORDER_NO VARCHAR2(64) NOT NULL,
  STATUS_TEXT VARCHAR2(32) DEFAULT NVL(NULL, 'INIT'),
  CREATED_AT DATE DEFAULT SYSDATE
);
SELECT ORDER_NO, DECODE(STATUS_TEXT, 'INIT', '初始化', '已完成') AS LABEL
FROM T_ORDER_AUDIT
WHERE ROWNUM <= 50;`
}

const swapMigrationDialects = () => {
  const prev = migrationForm.sourceDialect
  migrationForm.sourceDialect = migrationForm.targetDialect
  migrationForm.targetDialect = prev
}

const runMigrationAssess = async () => {
  if (!migrationForm.sqlText.trim() && !migrationForm.includeDbSampling) {
    ElMessage.warning('请先粘贴待评估的 SQL/DDL，或勾选「结合当前选中库抽样 DDL 评估」')
    return
  }
  migrationLoading.value = true
  try {
    const res: any = await request.post('/v1/power-ops/migration-assess', {
      sourceDialect: migrationForm.sourceDialect,
      targetDialect: migrationForm.targetDialect,
      sqlBatch: migrationForm.sqlText,
      sqlOrDdlBatch: migrationForm.sqlText,
      instanceId: migrationForm.includeDbSampling ? selectedInstanceId.value || undefined : undefined,
      dbName: migrationForm.includeDbSampling ? selectedDbName.value || undefined : undefined
    })
    migrationReport.value = res?.data || null
    ElMessage.success('异构数据库迁移兼容性评估完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '兼容性评估失败')
  } finally {
    migrationLoading.value = false
  }
}

const migrationScore = computed(() =>
  Math.max(0, Math.min(100, Number(migrationReport.value?.compatibilityScore ?? migrationReport.value?.score ?? 100)))
)

const migrationIssues = computed<any[]>(() => {
  const r = migrationReport.value
  if (!r) return []
  return Array.isArray(r.issues) ? r.issues : Array.isArray(r.findings) ? r.findings : []
})

const migrationBlockingCount = computed(() =>
  migrationIssues.value.filter((i) => !i.autoRewritten && /HIGH|ERROR|BLOCK|CRITICAL/i.test(String(i.severity || ''))).length
)

const migrationRewrittenSql = computed(() =>
  String(migrationReport.value?.rewrittenSql || migrationReport.value?.convertedSql || migrationForm.sqlText || '')
)

const migrationDiffRows = computed(() =>
  buildSideBySideDdlDiff(migrationReport.value?.sourceSql || migrationForm.sqlText || '', migrationRewrittenSql.value).rows
)

const sendRewrittenToTicket = () => {
  if (!migrationRewrittenSql.value || !selectedInstanceId.value) {
    ElMessage.warning('请先在顶部选择目标实例后再跳转建单')
    return
  }
  setTicketPrefill({
    instanceId: selectedInstanceId.value,
    dbName: selectedDbName.value,
    sqlText: migrationRewrittenSql.value,
    type: 'DDL_CHANGE',
    reason: `异构数据库迁移改写脚本（${migrationForm.sourceDialect} → ${migrationForm.targetDialect}）`
  })
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}

// ==================== Tab 切换与初始化 ====================
const refreshActiveTab = () => {
  if (activeTab.value === 'discovery') {
    void loadSensitiveFindings()
  } else if (activeTab.value === 'partition') {
    void loadPartitionPolicies()
  } else if (activeTab.value === 'inspection') {
    void loadInspectionReports()
    void loadTopology()
    void loadAssetAndLineage()
  } else if (activeTab.value === 'cdc') {
    void cdcPanelRef.value?.refresh?.()
  } else if (activeTab.value === 'migrations') {
    void migrationsPanelRef.value?.refresh?.()
  } else if (activeTab.value === 'replay') {
    void replayPanelRef.value?.refresh?.()
  } else if (activeTab.value === 'branches') {
    void branchesPanelRef.value?.refresh?.()
  } else if (activeTab.value === 'storage-bloat') {
    void storageBloatPanelRef.value?.refresh?.()
  }
}

const handleTabChange = () => {
  refreshActiveTab()
}

watch(
  () => route.query.tab,
  (tab) => {
    const t = String(tab || '')
    if (
      [
        'flashback',
        'discovery',
        'partition',
        'inspection',
        'migration',
        'cdc',
        'migrations',
        'replay',
        'branches',
        'storage-bloat'
      ].includes(t)
    ) {
      activeTab.value = t as OpsTabKey
    }
  },
  { immediate: true }
)

onMounted(async () => {
  await loadInstances()
  refreshActiveTab()
})
</script>

<style scoped>
.enterprise-ops-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.ops-hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 14px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
  padding: 16px 20px;
}

.ops-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.ops-title {
  margin: 0;
  font-size: 19px;
  font-weight: 700;
  color: var(--c-text);
}

.ops-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--c-text-3);
  max-width: 720px;
}

.ops-context-bar {
  display: flex;
  align-items: center;
  gap: 10px;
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
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--c-text-3);
}

.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.compact-form {
  margin-top: 6px;
}

.sub-heading {
  margin: 0 0 8px;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--c-text);
}

.code-panel {
  margin: 0;
  padding: 12px 14px;
  border-radius: 8px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12.5px;
  overflow-x: auto;
  max-height: 300px;
  white-space: pre-wrap;
}

.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.json-snippet {
  display: block;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
  padding: 4px 6px;
  border-radius: 4px;
  word-break: break-all;
}

.before-cell {
  background: rgba(239, 68, 68, 0.08);
  color: #b91c1c;
}

.after-cell {
  background: rgba(16, 185, 129, 0.08);
  color: #047857;
}

.kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
  margin-bottom: 14px;
}

.kpi-box {
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 14px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.kpi-lbl {
  font-size: 12px;
  color: var(--c-text-3);
}

.kpi-num {
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
}

.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-success .kpi-num { color: var(--c-success); }

.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.time-muted {
  margin-left: 6px;
  font-size: 12px;
  color: var(--c-text-3);
}

.inner-card {
  height: 100%;
}

.inspection-hero {
  display: flex;
  align-items: center;
  gap: 18px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.score-gauge {
  flex-shrink: 0;
  color: var(--c-text);
}

.inspection-summary-col {
  flex: 1;
  min-width: 0;
}

.insp-meta-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.metric-chips {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 8px;
}

.topology-note {
  font-size: 12px;
  color: var(--c-text-3);
  margin-bottom: 10px;
}

.topology-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.topo-node-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-muted-bg);
}

.topo-node-card.is-master {
  border-left: 4px solid #ef4444;
}

.topo-node-card.is-replica {
  border-left: 4px solid #2563eb;
  margin-left: 18px;
}

.topo-node-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.topo-host {
  font-size: 13px;
  color: var(--c-text);
}

.topo-meta-grid {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  margin-top: 6px;
  font-size: 12px;
  color: var(--c-text-2);
}

.topo-gtid {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--c-text-3);
  word-break: break-all;
}

.lineage-svg-stage {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
  padding: 10px;
}

.lineage-legend {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12.5px;
  margin-bottom: 8px;
}

.lineage-scroll {
  overflow-x: auto;
}

.lineage-node-g {
  cursor: pointer;
  transition: opacity 0.16s ease;
}

.migration-controls {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.dialect-pair {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ctrl-lbl {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text-2);
}

.migration-summary-row {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}

.side-diff-box {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  overflow: hidden;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.side-diff-head {
  display: grid;
  grid-template-columns: 1fr 1fr;
  background: var(--c-muted-bg);
  border-bottom: 1px solid var(--c-border);
  font-weight: 600;
  color: var(--c-text-2);
}

.side-diff-head span {
  padding: 7px 12px;
}

.side-diff-head span:first-child {
  border-right: 1px solid var(--c-border);
}

.side-diff-body {
  max-height: 320px;
  overflow: auto;
}

.side-diff-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  border-bottom: 1px solid var(--c-border);
}

.diff-cell {
  display: flex;
  gap: 8px;
  padding: 3px 8px;
  white-space: pre-wrap;
  word-break: break-all;
}

.diff-cell:first-child {
  border-right: 1px solid var(--c-border);
}

.diff-ln {
  width: 28px;
  flex-shrink: 0;
  text-align: right;
  color: var(--c-text-4);
  user-select: none;
}

.diff-removed {
  background: rgba(239, 68, 68, 0.1);
}

.diff-added {
  background: rgba(16, 185, 129, 0.1);
}

.diff-empty {
  background: var(--c-muted-bg);
}
</style>
