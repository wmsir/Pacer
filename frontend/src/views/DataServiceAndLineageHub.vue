<template>
  <div class="gov-hub-page page-container">
    <!-- 顶部总控横幅 -->
    <header class="hub-hero">
      <div class="hub-hero-left">
        <div class="hub-title-row">
          <h2 class="hub-title">数据治理、字段血缘与低代码数据服务中心</h2>
          <el-tag size="small" type="primary" effect="plain">企业级可信数据资产治理</el-tag>
        </div>
        <p class="hub-subtitle">
          统一覆盖字段级血缘与变更爆炸半径评估、低代码受控脱敏 Data API 发布与试调、数据库内核参数跨实例对比与 CIS 基线体检，以及 SQL 质量断言与外键闭包脱敏测试子集导出。
        </p>
      </div>
      <div class="hub-context-bar">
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
          style="width: 185px;"
          :loading="databasesLoading"
          :disabled="!selectedInstanceId"
          @change="handleDbChanged"
        >
          <el-option v-for="db in databases" :key="db" :label="db" :value="db" />
        </el-select>
        <el-button :icon="Refresh" @click="refreshActiveTab">刷新当前模块</el-button>
      </div>
    </header>

    <el-tabs v-model="activeTab" type="border-card" class="hub-tabs" @tab-change="handleTabChange">
      <!-- ==================== Tab 1: 字段级数据血缘与爆炸半径 ==================== -->
      <el-tab-pane label="字段级数据血缘与爆炸半径" name="lineage">
        <div class="panel-header-row">
          <div>
            <strong>交互式字段级血缘图谱（Source Table.Col → Target Object.Col）</strong>
            <div class="panel-sub">
              自动追踪视图、写入查询、运营卡片与报表订阅中的字段引用及 L1~L4 敏感脱敏级别继承关系，并在执行 ALTER TABLE DROP/MODIFY COLUMN 前实时评估下游爆炸半径。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-input
              v-model="lineageTableFilter"
              size="small"
              clearable
              placeholder="过滤源表或字段名..."
              style="width: 180px;"
            />
            <el-button size="small" :loading="lineageLoading" @click="loadLineageGraph">刷新血缘图谱</el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <!-- 左：SQL 血缘解析与图谱入库 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>SQL 字段血缘解析与入库登记</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" plain @click="fillSampleLineageSql">载入示例视图 SQL</el-button>
                    <el-button size="small" type="primary" :loading="analyzingSql" @click="analyzeSqlLineage">
                      解析并刷新血缘
                    </el-button>
                  </div>
                </div>
              </template>
              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="12">
                    <el-form-item label="目标对象名称">
                      <el-input v-model="lineageAnalyzeForm.targetName" placeholder="如 v_order_customer_summary" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="12">
                    <el-form-item label="对象类型">
                      <el-select v-model="lineageAnalyzeForm.targetType" style="width: 100%;">
                        <el-option value="VIEW" label="视图 (VIEW)" />
                        <el-option value="ACTION_CARD" label="运营零 SQL 卡片" />
                        <el-option value="REPORT_SUB" label="定时脱敏报表" />
                        <el-option value="SAVED_QUERY" label="收藏查询" />
                        <el-option value="TABLE" label="下游落表 (INSERT...SELECT)" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="待解析 SQL 语句">
                  <el-input
                    v-model="lineageAnalyzeForm.sql"
                    type="textarea"
                    :rows="4"
                    class="mono-textarea"
                    placeholder="CREATE VIEW v_order_summary AS SELECT o.order_no, u.buyer_phone AS contact_phone, o.amount FROM orders o JOIN users u ON o.user_id = u.id;"
                  />
                </el-form-item>
              </el-form>
            </el-card>
          </el-col>

          <!-- 右：ALTER TABLE 爆炸半径实时评估 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>字段变更爆炸半径评估 (Blast Radius)</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" plain @click="fillSampleAlterDdl">载入删列示例</el-button>
                    <el-button size="small" type="danger" :loading="impactLoading" @click="evaluateBlastRadius">
                      评估下游受影响对象
                    </el-button>
                  </div>
                </div>
              </template>
              <el-form label-position="top" size="small">
                <el-form-item label="待评估 DDL 语句（ALTER TABLE ... DROP / MODIFY / CHANGE COLUMN）">
                  <el-input
                    v-model="impactDdlSql"
                    type="textarea"
                    :rows="4"
                    class="mono-textarea"
                    placeholder="ALTER TABLE users DROP COLUMN buyer_phone, MODIFY COLUMN id_card VARCHAR(32);"
                  />
                </el-form-item>
                <div v-if="localAlterClauses.length > 0" class="alter-chips">
                  <span class="muted-sub">识别变更列：</span>
                  <el-tag
                    v-for="(c, i) in localAlterClauses"
                    :key="`alt-${i}`"
                    size="small"
                    :type="c.action === 'DROP_COLUMN' ? 'danger' : 'warning'"
                    effect="light"
                  >
                    {{ c.action }} · {{ c.tableName }}.{{ c.columnName }}
                  </el-tag>
                </div>
              </el-form>
            </el-card>
          </el-col>
        </el-row>

        <!-- 爆炸半径评估报告 -->
        <el-card v-if="impactReport" shadow="never" class="inner-card" style="margin-top: 12px;">
          <template #header>
            <div class="card-head-flex">
              <div class="panel-btn-group">
                <strong>变更爆炸半径评估结果</strong>
                <el-tag size="small" :type="riskGradeTagType(impactReport.riskGrade)" effect="dark">
                  风险等级：{{ impactReport.riskGrade || 'LOW' }}
                </el-tag>
                <span class="muted-sub">共波及 <b>{{ impactObjects.length }}</b> 个下游对象</span>
              </div>
              <el-button size="small" type="primary" plain @click="prefillAlterToTicket">
                携带 DDL 前往新建工单复核
              </el-button>
            </div>
          </template>
          <el-alert
            :type="impactObjects.length > 0 ? 'warning' : 'success'"
            :title="impactReport.summary || (impactObjects.length > 0 ? `检测到 ${impactObjects.length} 个下游视图/报表/卡片依赖该字段，请通知责任人同步改造` : '未发现下游依赖对象，变更爆炸半径可控')"
            :closable="false"
            show-icon
            style="margin-bottom: 10px;"
          />
          <el-table v-if="impactObjects.length > 0" :data="impactObjects" size="small" border stripe max-height="240">
            <el-table-column prop="targetType" label="受影响对象类型" width="130" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="plain">{{ row.targetType || 'VIEW' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="targetName" label="下游对象名称" min-width="180" />
            <el-table-column label="依赖源字段 → 下游字段" min-width="230">
              <template #default="{ row }">
                <code class="mono-inline">{{ row.sourceTable }}.{{ row.sourceColumn }} → {{ row.targetColumn }}</code>
              </template>
            </el-table-column>
            <el-table-column label="继承敏感级别" width="120" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="maskTagType(row.inheritedMaskLevel)" effect="dark">
                  {{ row.inheritedMaskLevel || 'NONE' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="impactReason" label="影响说明" min-width="210" show-overflow-tooltip>
              <template #default="{ row }">
                {{ row.impactReason || row.transformExpr || '直接字段引用，删改列将导致下游报错或脱敏失配' }}
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 交互式 SVG 字段级血缘连线图谱 -->
        <el-card shadow="never" class="inner-card" style="margin-top: 12px;" v-loading="lineageLoading">
          <template #header>
            <div class="card-head-flex">
              <div class="panel-btn-group">
                <strong>字段级血缘连线拓扑图 ({{ filteredLineageEdges.length }} 条边)</strong>
                <el-tag size="small" type="danger" effect="plain">L4 极敏感</el-tag>
                <el-tag size="small" type="warning" effect="plain">L3 高敏感</el-tag>
                <el-tag size="small" type="primary" effect="plain">L1/L2 内部</el-tag>
              </div>
              <span v-if="selectedLineageEdge" class="muted-sub">
                已选中：<code>{{ selectedLineageEdge.sourceTable }}.{{ selectedLineageEdge.sourceColumn }} → {{ selectedLineageEdge.targetName }}.{{ selectedLineageEdge.targetColumn }}</code>
                （表达式：<code>{{ selectedLineageEdge.transformExpr || '-' }}</code>）
              </span>
            </div>
          </template>

          <div v-if="lineageSvgLayout.edges.length > 0" class="svg-lineage-stage">
            <svg
              :viewBox="`0 0 ${lineageSvgLayout.width} ${lineageSvgLayout.height}`"
              :width="lineageSvgLayout.width"
              :height="lineageSvgLayout.height"
              role="img"
              aria-label="字段级数据血缘连线图谱"
              class="lineage-svg"
            >
              <defs>
                <marker id="gov-lineage-arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
                </marker>
              </defs>

              <text x="28" y="24" font-size="12" font-weight="700" fill="var(--c-text-2)">源表字段 (Source Columns)</text>
              <text :x="lineageSvgLayout.width - 278" y="24" font-size="12" font-weight="700" fill="var(--c-text-2)">下游视图 / 报表 / 卡片字段 (Target Columns)</text>

              <!-- 血缘贝塞尔连线 -->
              <g v-for="edge in lineageSvgLayout.edges" :key="edge.id">
                <path
                  :d="edge.pathD"
                  fill="none"
                  :stroke="selectedLineageEdge === edge.raw ? '#2563eb' : edge.maskMeta.stroke"
                  :stroke-width="selectedLineageEdge === edge.raw ? 3 : 2"
                  marker-end="url(#gov-lineage-arrow)"
                  class="lineage-edge-path"
                  @click="selectedLineageEdge = edge.raw"
                >
                  <title>{{ edge.raw.sourceTable }}.{{ edge.raw.sourceColumn }} → {{ edge.raw.targetName }}.{{ edge.raw.targetColumn }} ({{ edge.maskMeta.label }})</title>
                </path>
                <rect
                  v-if="edge.maskMeta.level !== 'NONE'"
                  :x="edge.labelX - 24"
                  :y="edge.labelY - 11"
                  width="48"
                  height="16"
                  rx="8"
                  :fill="edge.maskMeta.fill"
                  :stroke="edge.maskMeta.stroke"
                  stroke-width="1"
                />
                <text
                  v-if="edge.maskMeta.level !== 'NONE'"
                  :x="edge.labelX"
                  :y="edge.labelY"
                  text-anchor="middle"
                  font-size="10"
                  font-weight="700"
                  :fill="edge.maskMeta.textColor"
                >
                  {{ edge.maskMeta.level }}
                </text>
              </g>

              <!-- 源字段节点 -->
              <g v-for="node in lineageSvgLayout.sourceNodes" :key="node.id">
                <rect
                  :x="node.x"
                  :y="node.y"
                  :width="node.width"
                  :height="node.height"
                  rx="8"
                  fill="var(--c-surface)"
                  :stroke="node.maskMeta.stroke"
                  stroke-width="1.6"
                />
                <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">
                  {{ node.tableOrObject }}
                </text>
                <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-accent)">
                  .{{ node.columnName }}
                </text>
                <rect
                  :x="node.x + node.width - 74"
                  :y="node.y + 16"
                  width="64"
                  height="20"
                  rx="10"
                  :fill="node.maskMeta.fill"
                />
                <text
                  :x="node.x + node.width - 42"
                  :y="node.y + 30"
                  text-anchor="middle"
                  font-size="10"
                  font-weight="700"
                  :fill="node.maskMeta.textColor"
                >
                  {{ node.maskMeta.label.slice(0, 6) }}
                </text>
              </g>

              <!-- 目标对象字段节点 -->
              <g v-for="node in lineageSvgLayout.targetNodes" :key="node.id">
                <rect
                  :x="node.x"
                  :y="node.y"
                  :width="node.width"
                  :height="node.height"
                  rx="8"
                  fill="var(--c-surface)"
                  :stroke="node.maskMeta.stroke"
                  stroke-width="1.6"
                />
                <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">
                  [{{ node.targetType }}] {{ node.tableOrObject.slice(0, 18) }}
                </text>
                <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-success)">
                  .{{ node.columnName }}
                </text>
                <rect
                  :x="node.x + node.width - 74"
                  :y="node.y + 16"
                  width="64"
                  height="20"
                  rx="10"
                  :fill="node.maskMeta.fill"
                />
                <text
                  :x="node.x + node.width - 42"
                  :y="node.y + 30"
                  text-anchor="middle"
                  font-size="10"
                  font-weight="700"
                  :fill="node.maskMeta.textColor"
                >
                  {{ node.maskMeta.level }}
                </text>
              </g>
            </svg>
          </div>
          <el-empty v-else description="暂无字段级血缘边，请在上方输入视图或查询 SQL 点击「解析并刷新血缘」" :image-size="56" />
        </el-card>
      </el-tab-pane>

      <!-- ==================== Tab 2: 低代码受控 Data API 服务中心 ==================== -->
      <el-tab-pane label="低代码受控 Data API 服务中心" name="data-apis">
        <div class="panel-header-row">
          <div>
            <strong>参数化脱敏只读 SQL 一键发布为受控标准 REST 接口</strong>
            <div class="panel-sub">
              所有 `:param` 参数严格预编译绑定杜绝注入，内置作用域令牌签发轮换、滑动窗口 QPS 限流、TTL 缓存、IP CIDR 白名单、动态脱敏与 OpenAPI 3.0 规范自动导出。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="apisLoading" @click="loadDataApis">刷新接口</el-button>
            <el-button size="small" type="primary" @click="openApiDialog()">+ 发布 Data API</el-button>
          </div>
        </div>

        <div class="kpi-strip">
          <div class="kpi-box">
            <span class="kpi-lbl">已发布 Data API</span>
            <strong class="kpi-num">{{ dataApis.length }}</strong>
          </div>
          <div class="kpi-box is-success">
            <span class="kpi-lbl">启用中服务</span>
            <strong class="kpi-num">{{ enabledApiCount }}</strong>
          </div>
          <div class="kpi-box">
            <span class="kpi-lbl">累计安全调用</span>
            <strong class="kpi-num">{{ totalApiCalls.toLocaleString() }}</strong>
          </div>
          <div class="kpi-box is-warning">
            <span class="kpi-lbl">最高限流配置</span>
            <strong class="kpi-num">{{ maxApiQps }} QPS</strong>
          </div>
        </div>

        <el-alert
          v-if="newlyIssuedToken"
          type="warning"
          show-icon
          closable
          @close="newlyIssuedToken = ''"
          style="margin-top: 10px;"
        >
          <template #title>
            <div class="token-reveal-row">
              <span>新签发 / 轮换的作用域令牌（仅展示一次，请妥善保存）：<code class="mono-inline">{{ newlyIssuedToken }}</code></span>
              <el-button size="small" type="primary" link @click="copyText(newlyIssuedToken, 'API 令牌')">立即复制令牌</el-button>
            </div>
          </template>
        </el-alert>

        <el-table :data="dataApis" v-loading="apisLoading" border stripe size="small" style="margin-top: 10px;">
          <el-table-column prop="title" label="接口名称 / 路由" min-width="210">
            <template #default="{ row }">
              <div style="font-weight: 600;">{{ row.title }}</div>
              <code class="mono-inline">/v1/nextgen-gov/data-apis/invoke/{{ row.pathSlug }}</code>
            </template>
          </el-table-column>
          <el-table-column label="目标库" min-width="150">
            <template #default="{ row }">
              <b>{{ getInstanceName(row.instanceId) }}</b> / <code>{{ row.dbName }}</code>
            </template>
          </el-table-column>
          <el-table-column label="令牌前缀" width="125">
            <template #default="{ row }">
              <code class="mono-inline">{{ row.tokenPrefix || 'pacer_****' }}</code>
            </template>
          </el-table-column>
          <el-table-column label="QPS / 缓存 TTL" width="135" align="center">
            <template #default="{ row }">
              <el-tag size="small" type="primary" effect="plain">{{ row.qpsLimit ?? 30 }} QPS</el-tag>
              <span class="muted-sub" style="margin-left: 4px;">{{ row.cacheTtlSec ?? 30 }}s</span>
            </template>
          </el-table-column>
          <el-table-column prop="ipAllowlist" label="IP 白名单" width="145" show-overflow-tooltip>
            <template #default="{ row }">
              <span>{{ row.ipAllowlist || '不限内网' }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="callCount" label="调用量" width="85" align="right" />
          <el-table-column label="状态" width="80" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="Number(row.enabled) === 1 || row.enabled === true ? 'success' : 'info'">
                {{ Number(row.enabled) === 1 || row.enabled === true ? '启用' : '停用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="290" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openTryApiDialog(row)">在线试调</el-button>
              <el-button link type="success" @click="viewOpenApiSpec(row)">OpenAPI 3.0</el-button>
              <el-button link type="warning" :loading="rotatingApiId === row.id" @click="rotateApiToken(row)">轮换令牌</el-button>
              <el-button link type="info" @click="openApiDialog(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <!-- ==================== Tab 3: 数据库内核参数对比与基线体检 ==================== -->
      <el-tab-pane label="数据库内核参数对比与基线体检" name="db-params">
        <div class="panel-header-row">
          <div>
            <strong>跨实例 / 主从 / 测试与生产内核参数并排对比 &amp; CIS 调优体检</strong>
            <div class="panel-sub">
              在线采集实例运行参数快照并落库留痕，自动对标 CIS 安全与高并发基线规则（如 <code>local_infile</code>、<code>sync_binlog</code>、<code>innodb_flush_log_at_trx_commit</code>、<code>fsync</code>、<code>max_connections</code>）。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="paramSnapshotsLoading" @click="loadParamSnapshots">刷新快照</el-button>
            <el-button size="small" type="primary" :loading="capturingParams" @click="captureCurrentParams">
              采集当前实例参数快照
            </el-button>
          </div>
        </div>

        <el-card shadow="never" class="inner-card">
          <div class="compare-toolbar">
            <div class="compare-field">
              <span class="muted-sub">基准源实例（如 TEST / 主库）：</span>
              <el-select v-model="paramCompareForm.sourceInstanceId" filterable size="small" style="width: 220px;" placeholder="选择源实例">
                <el-option v-for="inst in instances" :key="`ps-${inst.id}`" :label="`${inst.name} (${inst.env || 'PROD'})`" :value="inst.id" />
              </el-select>
            </div>
            <div class="compare-field">
              <span class="muted-sub">对比目标实例（如 PROD / 从库）：</span>
              <el-select v-model="paramCompareForm.targetInstanceId" filterable size="small" style="width: 220px;" placeholder="选择目标实例">
                <el-option v-for="inst in instances" :key="`pt-${inst.id}`" :label="`${inst.name} (${inst.env || 'PROD'})`" :value="inst.id" />
              </el-select>
            </div>
            <el-button size="small" type="primary" :loading="comparingParams" @click="compareDbParams">
              并排对比与基线体检
            </el-button>
          </div>

          <div class="kpi-strip" style="margin-top: 12px;" v-if="classifiedParams.entries.length > 0">
            <div class="kpi-box">
              <span class="kpi-lbl">已对比参数项</span>
              <strong class="kpi-num">{{ classifiedParams.stats.total }}</strong>
            </div>
            <div class="kpi-box is-warning">
              <span class="kpi-lbl">存在差异项</span>
              <strong class="kpi-num">{{ classifiedParams.stats.changedCount }}</strong>
            </div>
            <div class="kpi-box is-danger">
              <span class="kpi-lbl">CIS / 调优偏离告警</span>
              <strong class="kpi-num">{{ classifiedParams.stats.alertCount }}</strong>
            </div>
            <div class="kpi-box is-danger">
              <span class="kpi-lbl">高危阻断偏离</span>
              <strong class="kpi-num">{{ classifiedParams.stats.criticalCount }}</strong>
            </div>
          </div>

          <div class="filter-bar" style="margin-top: 12px;">
            <el-radio-group v-model="paramCategoryFilter" size="small">
              <el-radio-button value="ALL">全部分类</el-radio-button>
              <el-radio-button value="SECURITY">安全与认证</el-radio-button>
              <el-radio-button value="DURABILITY_LOG">持久化与日志</el-radio-button>
              <el-radio-button value="CONCURRENCY_LOCK">高并发与锁</el-radio-button>
              <el-radio-button value="MEMORY_BUFFER">内存与缓冲池</el-radio-button>
              <el-radio-button value="CHARSET_SQL_MODE">字符集与语义</el-radio-button>
            </el-radio-group>
            <el-input v-model="paramKeyword" size="small" clearable placeholder="搜索参数名或建议..." style="width: 210px;" />
            <el-checkbox v-model="paramOnlyChanged" size="small">仅看差异项</el-checkbox>
            <el-checkbox v-model="paramOnlyAlerts" size="small">仅看 CIS 偏离告警</el-checkbox>
          </div>

          <el-table :data="filteredParamEntries" v-loading="comparingParams" border stripe size="small" max-height="360">
            <el-table-column prop="name" label="内核参数名" min-width="210">
              <template #default="{ row }">
                <code class="mono-inline">{{ row.name }}</code>
              </template>
            </el-table-column>
            <el-table-column prop="categoryLabel" label="分类" width="120" align="center">
              <template #default="{ row }">
                <el-tag size="small" type="info" effect="plain">{{ row.categoryLabel }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="sourceValue" label="基准源值" min-width="135" show-overflow-tooltip />
            <el-table-column prop="targetValue" label="目标实例值" min-width="135" show-overflow-tooltip>
              <template #default="{ row }">
                <span :class="row.changed ? 'diff-val-changed' : ''">{{ row.targetValue || '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="差异 / 体检级别" width="135" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.severity !== 'OK'" size="small" :type="paramSeverityTagType(row.severity)" effect="dark">
                  {{ row.severity }}
                </el-tag>
                <el-tag v-else-if="row.changed" size="small" type="warning" effect="plain">存在差异</el-tag>
                <el-tag v-else size="small" type="success" effect="plain">合规一致</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="CIS 基线规则与调优建议" min-width="260">
              <template #default="{ row }">
                <div v-if="row.baselineRule" style="font-weight: 600; font-size: 12px;">{{ row.baselineRule }}</div>
                <div class="muted-sub">{{ row.recommendation || '-' }}</div>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <el-card shadow="never" class="inner-card" style="margin-top: 12px;">
          <template #header>
            <strong>历史参数基线快照 ({{ paramSnapshots.length }})</strong>
          </template>
          <el-table :data="paramSnapshots" v-loading="paramSnapshotsLoading" size="small" border stripe max-height="210">
            <el-table-column prop="snapshotLabel" label="快照标签" min-width="190" />
            <el-table-column label="实例 / 类型" width="190">
              <template #default="{ row }">{{ getInstanceName(row.instanceId) }} · {{ row.dbType }}</template>
            </el-table-column>
            <el-table-column prop="capturedBy" label="采集人" width="120" />
            <el-table-column prop="createdAt" label="采集时间" width="170" />
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- ==================== Tab 4: SQL 业务数据质量断言 & 外键闭包脱敏子集导出 ==================== -->
      <el-tab-pane label="SQL 质量断言与脱敏子集导出" name="quality-subset">
        <el-row :gutter="16">
          <!-- 左：SQL 业务数据质量断言集 -->
          <el-col :xs="24" :xl="14">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <div>
                    <strong>SQL 业务数据质量断言集 (Data Quality Assertions)</strong>
                    <div class="panel-sub">支持 <code>ZERO_ROWS</code> / <code>SCALAR_EQUALS</code> / <code>NON_NEGATIVE</code> / <code>ROW_COUNT_MATCH</code> 变更前后不变量校验。</div>
                  </div>
                  <div class="panel-btn-group">
                    <el-button size="small" :loading="assertionsLoading" @click="loadAssertions">刷新</el-button>
                    <el-button size="small" type="success" :loading="runningSuite" @click="runAssertionSuite">
                      立即执行断言集
                    </el-button>
                    <el-button size="small" type="primary" @click="openAssertionDialog()">+ 新建断言</el-button>
                  </div>
                </div>
              </template>

              <el-alert
                v-if="suiteRunSummary"
                :type="suiteRunSummary.blockerFailed > 0 ? 'error' : (suiteRunSummary.failedCount > 0 ? 'warning' : 'success')"
                :title="suiteRunSummary.message"
                show-icon
                closable
                @close="suiteRunSummary = null"
                style="margin-bottom: 10px;"
              />

              <el-table :data="assertions" v-loading="assertionsLoading" size="small" border stripe max-height="360">
                <el-table-column prop="suiteName" label="断言套件" width="130" show-overflow-tooltip />
                <el-table-column label="断言类型 / 级别" width="145">
                  <template #default="{ row }">
                    <el-tag size="small" type="primary" effect="plain">{{ row.assertionType }}</el-tag>
                    <el-tag size="small" :type="row.severity === 'BLOCKER' ? 'danger' : 'warning'" effect="dark" style="margin-left: 4px;">
                      {{ row.severity || 'BLOCKER' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column prop="assertionSql" label="只读校验 SQL" min-width="220" show-overflow-tooltip>
                  <template #default="{ row }"><code class="mono-inline">{{ row.assertionSql }}</code></template>
                </el-table-column>
                <el-table-column prop="expectedValue" label="期望值" width="85" align="center" />
                <el-table-column label="工单绑定" width="82" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="Number(row.bindToTicketExecution) === 1 || row.bindToTicketExecution === true ? 'success' : 'info'">
                      {{ Number(row.bindToTicketExecution) === 1 || row.bindToTicketExecution === true ? '绑定' : '独立' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="最近结果" width="110" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="assertionStatusTagType(row.lastStatus)">
                      {{ row.lastStatus || '未执行' }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </el-col>

          <!-- 右：外键闭包一致脱敏测试子集导出 -->
          <el-col :xs="24" :xl="10">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <div>
                    <strong>外键闭包一致脱敏子集导出 (Referential Subsetting)</strong>
                    <div class="panel-sub">自动沿父子外键拓扑抽取参照完整测试集，并采用确定性 HMAC 脱敏确保跨表外键关联不断裂。</div>
                  </div>
                </div>
              </template>

              <el-form :model="subsetForm" label-width="115px" size="small">
                <el-form-item label="根业务表名" required>
                  <el-input v-model="subsetForm.rootTable" placeholder="如 orders" />
                </el-form-item>
                <el-form-item label="安全过滤条件">
                  <el-input v-model="subsetForm.whereClause" placeholder="选填，如 status = 'PAID' AND id > 1000" />
                </el-form-item>
                <el-row :gutter="10">
                  <el-col :span="12">
                    <el-form-item label="根表行数上限">
                      <el-input-number v-model="subsetForm.rowLimit" :min="1" :max="5000" :step="50" style="width: 100%;" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="12">
                    <el-form-item label="外键遍历深度">
                      <el-input-number v-model="subsetForm.maxDepth" :min="1" :max="5" style="width: 100%;" />
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="确定性脱敏">
                  <el-switch v-model="subsetForm.deterministicMasking" active-text="开启 HMAC 一致脱敏（推荐）" />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="exportingSubset" @click="runSubsetExport">
                    生成外键闭包脱敏测试包
                  </el-button>
                  <el-button v-if="subsetExportResult?.sqlScript" type="success" plain @click="downloadSubsetSql">
                    下载 .sql 脚本
                  </el-button>
                </el-form-item>
              </el-form>

              <div v-if="subsetExportResult" class="subset-result-box">
                <el-alert
                  type="success"
                  :closable="false"
                  show-icon
                  :title="`已抽取 ${subsetExportResult.tableCount ?? 0} 张关联表，共计 ${subsetExportResult.totalRows ?? 0} 行参照完整脱敏数据`"
                  style="margin-bottom: 8px;"
                />
                <div v-if="subsetExportResult.topologicalOrder?.length" class="alter-chips" style="margin-bottom: 8px;">
                  <span class="muted-sub">拓扑写入顺序：</span>
                  <el-tag v-for="t in subsetExportResult.topologicalOrder" :key="t" size="small" effect="plain">{{ t }}</el-tag>
                </div>
                <pre class="code-panel" style="max-height: 220px;">{{ subsetExportResult.sqlScript }}</pre>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>
    </el-tabs>

    <!-- 发布/编辑 Data API 弹窗 -->
    <el-dialog v-model="apiDialogVisible" :title="apiForm.id ? '编辑受控 Data API' : '发布低代码脱敏 Data API'" width="660px" append-to-body destroy-on-close>
      <el-form :model="apiForm" label-width="115px" size="small">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="接口标题" required>
              <el-input v-model="apiForm.title" placeholder="例如：订单详情只读查询服务" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="路由标识 (Slug)" required>
              <el-input v-model="apiForm.pathSlug" placeholder="如 orders-by-status" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标实例" required>
              <el-select v-model="apiForm.instanceId" filterable style="width: 100%;">
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-input v-model="apiForm.dbName" placeholder="如 shop_prod" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="QPS 限流">
              <el-input-number v-model="apiForm.qpsLimit" :min="1" :max="2000" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="缓存 TTL (秒)">
              <el-input-number v-model="apiForm.cacheTtlSec" :min="0" :max="3600" style="width: 100%;" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="启用服务">
              <el-switch v-model="apiForm.enabled" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="IP / CIDR 白名单">
          <el-input v-model="apiForm.ipAllowlist" placeholder="选填，逗号分隔，如 10.0.0.0/8,192.168.1.10" />
        </el-form-item>
        <el-form-item label="参数化只读 SQL" required>
          <el-input
            v-model="apiForm.parameterizedSql"
            type="textarea"
            :rows="5"
            class="mono-textarea"
            placeholder="SELECT order_no, buyer_phone, amount FROM orders WHERE status = :status LIMIT 50"
          />
          <div v-if="detectedApiParams.length > 0" class="muted-sub" style="margin-top: 4px;">
            已识别绑定参数：{{ detectedApiParams.map((p) => `:${p.name}`).join('、') }}
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="apiDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingApi" @click="submitSaveApi">保存并发布</el-button>
      </template>
    </el-dialog>

    <!-- OpenAPI 3.0 规范弹窗 -->
    <el-dialog v-model="openApiDialogVisible" :title="`OpenAPI 3.0 接口规范 · ${openApiSummary.title}`" width="720px" append-to-body>
      <div class="openapi-meta-strip">
        <el-tag size="small" type="primary" effect="dark">OpenAPI {{ openApiSummary.openapiVersion }}</el-tag>
        <el-tag v-for="m in openApiSummary.methods" :key="m" size="small" type="success" effect="plain">{{ m }}</el-tag>
        <code class="mono-inline">{{ openApiSummary.endpointPath || '-' }}</code>
        <el-button size="small" plain style="margin-left: auto;" @click="copyText(openApiSummary.prettyJson, 'OpenAPI 3.0 JSON')">
          复制规范 JSON
        </el-button>
      </div>
      <div v-if="openApiCurl" style="margin-bottom: 10px;">
        <div class="muted-sub" style="margin-bottom: 4px;">cURL 调用示例：</div>
        <pre class="code-panel" style="max-height: 110px;">{{ openApiCurl }}</pre>
      </div>
      <pre class="code-panel" style="max-height: 340px;">{{ openApiSummary.prettyJson }}</pre>
    </el-dialog>

    <!-- 在线试调 Data API 弹窗 -->
    <el-dialog v-model="tryApiDialogVisible" :title="`在线试调 Data API · ${tryApiTarget?.title || ''}`" width="680px" append-to-body>
      <el-form label-width="115px" size="small">
        <el-form-item label="接口路径">
          <code class="mono-inline">POST /v1/nextgen-gov/data-apis/invoke/{{ tryApiTarget?.pathSlug }}</code>
        </el-form-item>
        <el-form-item label="API 作用域令牌" required>
          <el-input v-model="tryApiToken" placeholder="粘贴签发或轮换后的 API 令牌" show-password clearable />
        </el-form-item>
        <el-form-item label="请求参数 JSON">
          <el-input v-model="tryApiParamsJson" type="textarea" :rows="4" class="mono-textarea" placeholder='{"status": "PAID"}' />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="tryApiLoading" @click="executeTryApi">发送脱敏试调请求</el-button>
        </el-form-item>
      </el-form>
      <div v-if="tryApiResponse">
        <div class="muted-sub" style="margin-bottom: 6px;">
          返回状态：<b>{{ tryApiResponse.cacheHit || tryApiResponse.cached ? '命中 TTL 缓存' : '实时脱敏查询' }}</b> · 耗时 <b>{{ tryApiResponse.durationMs ?? 0 }}ms</b>
        </div>
        <pre class="code-panel" style="max-height: 260px;">{{ JSON.stringify(tryApiResponse, null, 2) }}</pre>
      </div>
    </el-dialog>

    <!-- 新建 SQL 质量断言弹窗 -->
    <el-dialog v-model="assertionDialogVisible" title="新建 SQL 业务数据质量断言" width="620px" append-to-body destroy-on-close>
      <el-form :model="assertionForm" label-width="115px" size="small">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="断言套件名" required>
              <el-input v-model="assertionForm.suiteName" placeholder="如 order_finance_invariants" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标业务表">
              <el-input v-model="assertionForm.targetTable" placeholder="如 orders" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="断言规则类型">
              <el-select v-model="assertionForm.assertionType" style="width: 100%;">
                <el-option value="ZERO_ROWS" label="ZERO_ROWS（零异常行）" />
                <el-option value="SCALAR_EQUALS" label="SCALAR_EQUALS（标量相等）" />
                <el-option value="NON_NEGATIVE" label="NON_NEGATIVE（指标非负）" />
                <el-option value="ROW_COUNT_MATCH" label="ROW_COUNT_MATCH（行数匹配）" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="告警级别">
              <el-radio-group v-model="assertionForm.severity">
                <el-radio value="BLOCKER">BLOCKER（阻断）</el-radio>
                <el-radio value="WARN">WARN（告警）</el-radio>
              </el-radio-group>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item v-if="assertionForm.assertionType === 'SCALAR_EQUALS' || assertionForm.assertionType === 'ROW_COUNT_MATCH'" label="期望值">
          <el-input v-model="assertionForm.expectedValue" placeholder="如 0 或 100" />
        </el-form-item>
        <el-form-item label="只读断言 SQL" required>
          <el-input
            v-model="assertionForm.assertionSql"
            type="textarea"
            :rows="4"
            class="mono-textarea"
            placeholder="SELECT id FROM orders WHERE amount < 0 LIMIT 10"
          />
        </el-form-item>
        <el-form-item label="绑定工单执行">
          <el-switch v-model="assertionForm.bindToTicketExecution" active-text="允许工单提交时勾选为变更后自动校验门禁" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="assertionDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingAssertion" @click="submitSaveAssertion">保存质量断言</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import { setTicketPrefill } from '../utils/ticketPrefill'
import { extractSqlNamedParams } from '../utils/webSqlIntel'
import {
  buildColumnLineageSvgLayout,
  buildCurlInvokeSnippet,
  classifyParamDiffEntries,
  extractLocalColumnLineageFromSql,
  formatOpenApiSpecSummary,
  parseAlterColumnImpactLocal,
  type ColumnLineageEdgeItem
} from '../utils/nextGenGovernanceTools'

const route = useRoute()
const router = useRouter()

type HubTabKey = 'lineage' | 'data-apis' | 'db-params' | 'quality-subset'
const activeTab = ref<HubTabKey>('lineage')

const instances = ref<any[]>([])
const instancesLoading = ref(false)
const databases = ref<string[]>([])
const databasesLoading = ref(false)
const selectedInstanceId = ref<number | string | ''>('')
const selectedDbName = ref('')

const getInstanceName = (id: number | string | null | undefined) => {
  const hit = instances.value.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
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
      paramCompareForm.sourceInstanceId = hit.id
      paramCompareForm.targetInstanceId = instances.value[1]?.id || hit.id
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

// ==================== Tab 1: 字段级数据血缘与爆炸半径 ====================
const lineageLoading = ref(false)
const analyzingSql = ref(false)
const impactLoading = ref(false)
const lineageEdges = ref<ColumnLineageEdgeItem[]>([])
const lineageTableFilter = ref('')
const selectedLineageEdge = ref<ColumnLineageEdgeItem | null>(null)
const impactDdlSql = ref('')
const impactReport = ref<any>(null)

const lineageAnalyzeForm = reactive({
  targetName: 'v_order_customer_summary',
  targetType: 'VIEW',
  sql: ''
})

const localAlterClauses = computed(() => parseAlterColumnImpactLocal(impactDdlSql.value))

const filteredLineageEdges = computed(() => {
  const kw = lineageTableFilter.value.trim().toLowerCase()
  if (!kw) return lineageEdges.value
  return lineageEdges.value.filter(
    (e) =>
      e.sourceTable.toLowerCase().includes(kw) ||
      e.sourceColumn.toLowerCase().includes(kw) ||
      e.targetName.toLowerCase().includes(kw) ||
      e.targetColumn.toLowerCase().includes(kw)
  )
})

const lineageSvgLayout = computed(() => buildColumnLineageSvgLayout(filteredLineageEdges.value))

const impactObjects = computed<any[]>(() => {
  const r = impactReport.value
  if (!r) return []
  if (Array.isArray(r.impactedTargets)) return r.impactedTargets
  if (Array.isArray(r.impactedObjects)) return r.impactedObjects
  if (Array.isArray(r.impactedEdges)) return r.impactedEdges
  if (Array.isArray(r.impacts)) return r.impacts
  if (Array.isArray(r.items)) return r.items
  return []
})

const riskGradeTagType = (grade?: string): 'danger' | 'warning' | 'primary' | 'success' => {
  const g = String(grade || '').toUpperCase()
  if (g === 'CRITICAL' || g === 'HIGH') return 'danger'
  if (g === 'MEDIUM' || g === 'WARN') return 'warning'
  return 'success'
}

const maskTagType = (lvl?: string): 'danger' | 'warning' | 'primary' | 'info' => {
  const s = String(lvl || '').toUpperCase()
  if (s.includes('L4')) return 'danger'
  if (s.includes('L3')) return 'warning'
  if (s.includes('L2') || s.includes('L1')) return 'primary'
  return 'info'
}

const fillSampleLineageSql = () => {
  lineageAnalyzeForm.targetName = 'v_order_customer_summary'
  lineageAnalyzeForm.targetType = 'VIEW'
  lineageAnalyzeForm.sql =
    'CREATE VIEW v_order_customer_summary AS\nSELECT o.order_no, u.buyer_phone AS contact_phone, u.id_card AS masked_identity, o.amount AS total_amount\nFROM orders o\nJOIN users u ON o.user_id = u.id;'
}

const fillSampleAlterDdl = () => {
  impactDdlSql.value = 'ALTER TABLE users DROP COLUMN buyer_phone, MODIFY COLUMN id_card VARCHAR(32);'
}

const loadLineageGraph = async () => {
  lineageLoading.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/lineage/graph', {
      params: {
        instanceId: selectedInstanceId.value || undefined,
        dbName: selectedDbName.value || undefined
      }
    })
    const d = res?.data
    const list = Array.isArray(d) ? d : Array.isArray(d?.edges) ? d.edges : []
    lineageEdges.value = list.map((it: any) => ({
      id: it.id,
      sourceDb: it.sourceDb || selectedDbName.value,
      sourceTable: it.sourceTable || it.source_table || '',
      sourceColumn: it.sourceColumn || it.source_column || '',
      targetType: it.targetType || it.target_type || 'VIEW',
      targetName: it.targetName || it.target_name || '',
      targetColumn: it.targetColumn || it.target_column || '',
      transformExpr: it.transformExpr || it.transform_expr || '',
      inheritedMaskLevel: it.inheritedMaskLevel || it.inherited_mask_level || 'NONE'
    }))
  } catch {
    lineageEdges.value = []
  } finally {
    lineageLoading.value = false
  }
}

const analyzeSqlLineage = async () => {
  if (!lineageAnalyzeForm.sql.trim()) {
    ElMessage.warning('请先输入待解析的 SQL 语句')
    return
  }
  analyzingSql.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/lineage/analyze-sql', {
      instanceId: selectedInstanceId.value || undefined,
      dbName: selectedDbName.value || undefined,
      targetType: lineageAnalyzeForm.targetType,
      targetName: lineageAnalyzeForm.targetName.trim() || 'query_view',
      sql: lineageAnalyzeForm.sql
    })
    const d = res?.data
    const serverEdges = Array.isArray(d) ? d : Array.isArray(d?.edges) ? d.edges : []
    if (serverEdges.length > 0) {
      lineageEdges.value = serverEdges.map((it: any) => ({
        id: it.id,
        sourceDb: it.sourceDb || selectedDbName.value,
        sourceTable: it.sourceTable || it.source_table || '',
        sourceColumn: it.sourceColumn || it.source_column || '',
        targetType: it.targetType || it.target_type || lineageAnalyzeForm.targetType,
        targetName: it.targetName || it.target_name || lineageAnalyzeForm.targetName,
        targetColumn: it.targetColumn || it.target_column || '',
        transformExpr: it.transformExpr || it.transform_expr || '',
        inheritedMaskLevel: it.inheritedMaskLevel || it.inherited_mask_level || 'NONE'
      }))
    } else {
      await loadLineageGraph()
    }
    ElMessage.success('字段级血缘解析与图谱同步完成')
  } catch (e: any) {
    const localEdges = extractLocalColumnLineageFromSql(lineageAnalyzeForm.sql, lineageAnalyzeForm.targetName)
    if (localEdges.length > 0) {
      lineageEdges.value = localEdges
      ElMessage.warning('已使用本地语法解析展示字段血缘预览')
    } else if (!e?.__toastShown) {
      ElMessage.error(e?.message || '解析字段血缘失败')
    }
  } finally {
    analyzingSql.value = false
  }
}

const evaluateBlastRadius = async () => {
  if (!impactDdlSql.value.trim()) {
    ElMessage.warning('请输入 ALTER TABLE DROP/MODIFY/CHANGE COLUMN 语句')
    return
  }
  impactLoading.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/lineage/impact-radius', {
      instanceId: selectedInstanceId.value || undefined,
      dbName: selectedDbName.value || undefined,
      ddlSql: impactDdlSql.value,
      sql: impactDdlSql.value
    })
    impactReport.value = res?.data || { riskGrade: 'LOW', impactedObjects: [] }
    ElMessage.success('字段变更爆炸半径评估完成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '爆炸半径评估失败')
  } finally {
    impactLoading.value = false
  }
}

const prefillAlterToTicket = () => {
  if (!selectedInstanceId.value || !impactDdlSql.value.trim()) return
  setTicketPrefill({
    instanceId: selectedInstanceId.value,
    dbName: selectedDbName.value,
    sqlText: impactDdlSql.value,
    type: 'DDL_CHANGE',
    reason: `字段级血缘爆炸半径复核变更（波及 ${impactObjects.value.length} 个下游对象）`
  })
  router.push({ path: '/ticket-create', query: { prefill: '1' } })
}

// ==================== Tab 2: 低代码受控 Data API 服务中心 ====================
const apisLoading = ref(false)
const savingApi = ref(false)
const rotatingApiId = ref<number | string | null>(null)
const dataApis = ref<any[]>([])
const newlyIssuedToken = ref('')
const apiDialogVisible = ref(false)
const openApiDialogVisible = ref(false)
const openApiSummary = ref(formatOpenApiSpecSummary(null))
const openApiCurl = ref('')
const tryApiDialogVisible = ref(false)
const tryApiTarget = ref<any>(null)
const tryApiToken = ref('')
const tryApiParamsJson = ref('{}')
const tryApiLoading = ref(false)
const tryApiResponse = ref<any>(null)

const apiForm = reactive({
  id: null as number | string | null,
  apiCode: '',
  title: '',
  description: '',
  pathSlug: '',
  instanceId: '' as number | string | '',
  dbName: '',
  parameterizedSql: '',
  qpsLimit: 30,
  cacheTtlSec: 30,
  ipAllowlist: '',
  enabled: true
})

const detectedApiParams = computed(() => extractSqlNamedParams(apiForm.parameterizedSql))
const enabledApiCount = computed(() => dataApis.value.filter((a) => Number(a.enabled) === 1 || a.enabled === true).length)
const totalApiCalls = computed(() => dataApis.value.reduce((acc, a) => acc + Number(a.callCount || 0), 0))
const maxApiQps = computed(() => dataApis.value.reduce((mx, a) => Math.max(mx, Number(a.qpsLimit || 0)), 0))

const loadDataApis = async () => {
  apisLoading.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/data-apis', {
      params: { instanceId: selectedInstanceId.value || undefined }
    })
    dataApis.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    dataApis.value = []
  } finally {
    apisLoading.value = false
  }
}

const openApiDialog = (row?: any) => {
  if (row) {
    Object.assign(apiForm, {
      id: row.id,
      apiCode: row.apiCode || '',
      title: row.title || '',
      description: row.description || '',
      pathSlug: row.pathSlug || '',
      instanceId: row.instanceId || selectedInstanceId.value || '',
      dbName: row.dbName || selectedDbName.value || '',
      parameterizedSql: row.parameterizedSql || '',
      qpsLimit: Number(row.qpsLimit || 30),
      cacheTtlSec: Number(row.cacheTtlSec ?? 30),
      ipAllowlist: row.ipAllowlist || '',
      enabled: Number(row.enabled) === 1 || row.enabled === true
    })
  } else {
    Object.assign(apiForm, {
      id: null,
      apiCode: `api_${Date.now().toString(36)}`,
      title: '',
      description: '',
      pathSlug: `service-${Date.now().toString(36).slice(-4)}`,
      instanceId: selectedInstanceId.value || instances.value[0]?.id || '',
      dbName: selectedDbName.value || '',
      parameterizedSql: '',
      qpsLimit: 30,
      cacheTtlSec: 30,
      ipAllowlist: '',
      enabled: true
    })
  }
  apiDialogVisible.value = true
}

const submitSaveApi = async () => {
  if (!apiForm.title.trim() || !apiForm.pathSlug.trim() || !apiForm.instanceId || !apiForm.dbName.trim() || !apiForm.parameterizedSql.trim()) {
    ElMessage.warning('请完整填写接口名称、路由标识、目标库与参数化只读 SQL')
    return
  }
  savingApi.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/data-apis', {
      ...apiForm,
      title: apiForm.title.trim(),
      pathSlug: apiForm.pathSlug.trim(),
      dbName: apiForm.dbName.trim(),
      enabled: apiForm.enabled ? 1 : 0,
      paramsSchemaJson: JSON.stringify(detectedApiParams.value.map((p) => ({ name: p.name, type: p.type, required: true })))
    })
    const plainToken = res?.data?.plainToken || res?.data?.token || res?.data?.scopeToken || ''
    if (plainToken) {
      newlyIssuedToken.value = String(plainToken)
      tryApiToken.value = String(plainToken)
    }
    ElMessage.success('低代码受控 Data API 已发布保存')
    apiDialogVisible.value = false
    await loadDataApis()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '发布 Data API 失败')
  } finally {
    savingApi.value = false
  }
}

const rotateApiToken = async (row: any) => {
  rotatingApiId.value = row.id
  try {
    const res: any = await request.post(`/v1/nextgen-gov/data-apis/${encodeURIComponent(String(row.id))}/rotate-token`, {})
    const token = res?.data?.plainToken || res?.data?.token || res?.data?.scopeToken || ''
    if (token) {
      newlyIssuedToken.value = String(token)
      tryApiToken.value = String(token)
    }
    ElMessage.success(`接口「${row.title}」令牌已完成安全轮换`)
    await loadDataApis()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '轮换令牌失败')
  } finally {
    rotatingApiId.value = null
  }
}

const viewOpenApiSpec = async (row: any) => {
  try {
    const res: any = await request.get(`/v1/nextgen-gov/data-apis/${encodeURIComponent(String(row.id))}/openapi-spec`)
    openApiSummary.value = formatOpenApiSpecSummary(res?.data || res)
    const sampleParams: Record<string, string> = {}
    for (const p of openApiSummary.value.parameters) {
      sampleParams[p.name] = p.schemaType === 'number' || p.schemaType === 'integer' ? '1' : 'sample'
    }
    openApiCurl.value = buildCurlInvokeSnippet(row.pathSlug, sampleParams, `${row.tokenPrefix || 'pacer_'}***`, window.location.origin)
    openApiDialogVisible.value = true
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '获取 OpenAPI 3.0 规范失败')
  }
}

const openTryApiDialog = (row: any) => {
  tryApiTarget.value = row
  tryApiResponse.value = null
  const params = extractSqlNamedParams(String(row.parameterizedSql || ''))
  const obj: Record<string, string> = {}
  params.forEach((p) => { obj[p.name] = '' })
  tryApiParamsJson.value = JSON.stringify(obj, null, 2)
  if (newlyIssuedToken.value && !tryApiToken.value) {
    tryApiToken.value = newlyIssuedToken.value
  }
  tryApiDialogVisible.value = true
}

const executeTryApi = async () => {
  if (!tryApiTarget.value) return
  if (!tryApiToken.value.trim()) {
    ElMessage.warning('请填写接口作用域令牌（可在列表点击「轮换令牌」获取新令牌）')
    return
  }
  let parsedParams: Record<string, unknown> = {}
  try {
    parsedParams = JSON.parse(tryApiParamsJson.value || '{}')
  } catch {
    ElMessage.warning('请求参数必须是合法 JSON 对象')
    return
  }
  tryApiLoading.value = true
  try {
    const res: any = await request.post(
      `/v1/nextgen-gov/data-apis/invoke/${encodeURIComponent(String(tryApiTarget.value.pathSlug))}`,
      { params: parsedParams, ...parsedParams },
      { headers: { 'X-Pacer-Api-Token': tryApiToken.value.trim() } }
    )
    tryApiResponse.value = res?.data || res
    ElMessage.success('在线试调调用成功（已执行参数绑定与脱敏）')
    await loadDataApis()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '在线试调失败')
  } finally {
    tryApiLoading.value = false
  }
}

// ==================== Tab 3: 数据库内核参数对比与基线体检 ====================
const paramSnapshotsLoading = ref(false)
const capturingParams = ref(false)
const comparingParams = ref(false)
const paramSnapshots = ref<any[]>([])
const rawParamDiffs = ref<any[]>([])
const paramCategoryFilter = ref('ALL')
const paramKeyword = ref('')
const paramOnlyChanged = ref(false)
const paramOnlyAlerts = ref(false)

const paramCompareForm = reactive({
  sourceInstanceId: '' as number | string | '',
  targetInstanceId: '' as number | string | ''
})

const classifiedParams = computed(() => classifyParamDiffEntries(rawParamDiffs.value))

const filteredParamEntries = computed(() => {
  const kw = paramKeyword.value.trim().toLowerCase()
  return classifiedParams.value.entries.filter((e) => {
    if (paramCategoryFilter.value !== 'ALL' && e.category !== paramCategoryFilter.value) return false
    if (paramOnlyChanged.value && !e.changed) return false
    if (paramOnlyAlerts.value && e.severity === 'OK') return false
    if (!kw) return true
    return (
      e.name.toLowerCase().includes(kw) ||
      String(e.baselineRule || '').toLowerCase().includes(kw) ||
      String(e.recommendation || '').toLowerCase().includes(kw)
    )
  })
})

const paramSeverityTagType = (sev: string): 'danger' | 'warning' | 'info' => {
  if (sev === 'CRITICAL' || sev === 'HIGH') return 'danger'
  if (sev === 'WARN') return 'warning'
  return 'info'
}

const loadParamSnapshots = async () => {
  paramSnapshotsLoading.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/db-params/snapshots', {
      params: { instanceId: selectedInstanceId.value || undefined }
    })
    paramSnapshots.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    paramSnapshots.value = []
  } finally {
    paramSnapshotsLoading.value = false
  }
}

const captureCurrentParams = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先在顶部选择目标实例')
    return
  }
  capturingParams.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/db-params/capture', {
      instanceId: selectedInstanceId.value,
      snapshotLabel: `${getInstanceName(selectedInstanceId.value)} 基线快照`
    })
    const violations = Array.isArray(res?.data?.violations) ? res.data.violations : []
    ElMessage.success(`已采集内核参数快照（检出 ${violations.length} 项基线偏离）`)
    await loadParamSnapshots()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '采集内核参数失败')
  } finally {
    capturingParams.value = false
  }
}

const compareDbParams = async () => {
  if (!paramCompareForm.sourceInstanceId || !paramCompareForm.targetInstanceId) {
    ElMessage.warning('请选择基准源实例与对比目标实例')
    return
  }
  comparingParams.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/db-params/compare', {
      sourceInstanceId: paramCompareForm.sourceInstanceId,
      targetInstanceId: paramCompareForm.targetInstanceId
    })
    const d = res?.data || {}
    rawParamDiffs.value = Array.isArray(d.diffs)
      ? d.diffs
      : Array.isArray(d.items)
        ? d.items
        : Array.isArray(d.parameters)
          ? d.parameters
          : []
    ElMessage.success(`内核参数对比完成，共扫描 ${rawParamDiffs.value.length} 项运行变量`)
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '内核参数对比失败')
  } finally {
    comparingParams.value = false
  }
}

// ==================== Tab 4: SQL 质量断言 & 外键闭包脱敏子集导出 ====================
const assertionsLoading = ref(false)
const savingAssertion = ref(false)
const runningSuite = ref(false)
const assertions = ref<any[]>([])
const assertionDialogVisible = ref(false)
const suiteRunSummary = ref<{ message: string; failedCount: number; blockerFailed: number } | null>(null)

const assertionForm = reactive({
  suiteName: 'core_data_invariants',
  targetTable: '',
  assertionType: 'ZERO_ROWS',
  assertionSql: '',
  expectedValue: '0',
  severity: 'BLOCKER',
  bindToTicketExecution: true
})

const subsetForm = reactive({
  rootTable: '',
  whereClause: '',
  rowLimit: 200,
  maxDepth: 3,
  deterministicMasking: true
})
const exportingSubset = ref(false)
const subsetExportResult = ref<any>(null)

const assertionStatusTagType = (status?: string): 'success' | 'danger' | 'warning' | 'info' => {
  const s = String(status || '').toUpperCase()
  if (s === 'PASSED' || s === 'PASS' || s === 'SUCCESS') return 'success'
  if (s === 'FAILED' || s === 'FAIL' || s === 'BLOCKED' || s === 'ERROR') return 'danger'
  if (s === 'WARN') return 'warning'
  return 'info'
}

const loadAssertions = async () => {
  assertionsLoading.value = true
  try {
    const res: any = await request.get('/v1/nextgen-gov/quality-assertions', {
      params: { instanceId: selectedInstanceId.value || undefined }
    })
    assertions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    assertions.value = []
  } finally {
    assertionsLoading.value = false
  }
}

const openAssertionDialog = () => {
  assertionForm.suiteName = 'core_data_invariants'
  assertionForm.targetTable = ''
  assertionForm.assertionType = 'ZERO_ROWS'
  assertionForm.assertionSql = ''
  assertionForm.expectedValue = '0'
  assertionForm.severity = 'BLOCKER'
  assertionForm.bindToTicketExecution = true
  assertionDialogVisible.value = true
}

const submitSaveAssertion = async () => {
  if (!selectedInstanceId.value || !selectedDbName.value) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  if (!assertionForm.suiteName.trim() || !assertionForm.assertionSql.trim()) {
    ElMessage.warning('请填写断言套件名与只读断言 SQL')
    return
  }
  savingAssertion.value = true
  try {
    await request.post('/v1/nextgen-gov/quality-assertions', {
      suiteName: assertionForm.suiteName.trim(),
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      targetTable: assertionForm.targetTable.trim() || undefined,
      assertionType: assertionForm.assertionType,
      assertionSql: assertionForm.assertionSql.trim(),
      expectedValue: assertionForm.expectedValue,
      severity: assertionForm.severity,
      bindToTicketExecution: assertionForm.bindToTicketExecution ? 1 : 0,
      enabled: 1
    })
    ElMessage.success('SQL 数据质量断言已保存')
    assertionDialogVisible.value = false
    await loadAssertions()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存质量断言失败')
  } finally {
    savingAssertion.value = false
  }
}

const runAssertionSuite = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先在顶部选择目标实例')
    return
  }
  runningSuite.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/quality-assertions/run-suite', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined
    })
    const d = res?.data || {}
    const total = Number(d.total ?? d.totalCount ?? 0)
    const passed = Number(d.passed ?? d.passedCount ?? 0)
    const failed = Number(d.failed ?? d.failedCount ?? Math.max(0, total - passed))
    const blockerFailed = Number(d.blockerFailed ?? d.blockerFailures ?? 0)
    suiteRunSummary.value = {
      message:
        d.summary ||
        `断言套件执行完毕：通过 ${passed}/${total}，失败 ${failed}（其中阻断级 BLOCKER 失败 ${blockerFailed} 项）`,
      failedCount: failed,
      blockerFailed
    }
    ElMessage.success('SQL 质量断言集执行完成')
    await loadAssertions()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '执行质量断言集失败')
  } finally {
    runningSuite.value = false
  }
}

const runSubsetExport = async () => {
  if (!selectedInstanceId.value || !selectedDbName.value) {
    ElMessage.warning('请先在顶部选择目标实例与数据库')
    return
  }
  if (!subsetForm.rootTable.trim()) {
    ElMessage.warning('请输入根业务表名')
    return
  }
  exportingSubset.value = true
  try {
    const res: any = await request.post('/v1/nextgen-gov/subset/export', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      rootTable: subsetForm.rootTable.trim(),
      whereClause: subsetForm.whereClause.trim() || undefined,
      rowLimit: subsetForm.rowLimit,
      maxDepth: subsetForm.maxDepth,
      deterministicMasking: subsetForm.deterministicMasking
    })
    subsetExportResult.value = res?.data || null
    ElMessage.success('外键闭包脱敏测试子集已生成')
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '生成脱敏子集失败')
  } finally {
    exportingSubset.value = false
  }
}

const downloadSubsetSql = () => {
  const sql = subsetExportResult.value?.sqlScript
  if (!sql) return
  const blob = new Blob([sql], { type: 'text/sql;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `subset_${subsetForm.rootTable || 'export'}_${Date.now()}.sql`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
  ElMessage.success('已下载外键闭包脱敏测试集 .sql 文件')
}

const refreshActiveTab = () => {
  if (activeTab.value === 'lineage') void loadLineageGraph()
  else if (activeTab.value === 'data-apis') void loadDataApis()
  else if (activeTab.value === 'db-params') void loadParamSnapshots()
  else void loadAssertions()
}

const handleTabChange = () => {
  refreshActiveTab()
}

onMounted(async () => {
  const qTab = String(route.query.tab || '')
  if (['lineage', 'data-apis', 'db-params', 'quality-subset'].includes(qTab)) {
    activeTab.value = qTab as HubTabKey
  }
  await loadInstances()
  refreshActiveTab()
})
</script>

<style scoped>
.gov-hub-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}
.hub-hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 12px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 10px;
  padding: 16px 20px;
}
.hub-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.hub-title {
  margin: 0;
  font-size: 19px;
  font-weight: 700;
  color: var(--c-text);
}
.hub-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--c-text-3);
  max-width: 780px;
}
.hub-context-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.panel-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}
.card-head-flex {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.panel-sub {
  margin-top: 4px;
  font-size: 12.5px;
  color: var(--c-text-3);
}
.panel-btn-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.inner-card {
  border: 1px solid var(--c-border);
  min-width: 0;
}
.kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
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
.kpi-lbl { font-size: 12px; color: var(--c-text-3); }
.kpi-num { font-size: 20px; font-weight: 700; color: var(--c-text); }
.kpi-box.is-success .kpi-num { color: var(--c-success); }
.kpi-box.is-warning .kpi-num { color: var(--c-warning); }
.kpi-box.is-danger .kpi-num { color: var(--c-danger); }
.svg-lineage-stage {
  overflow-x: auto;
  scrollbar-gutter: stable;
  padding: 8px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}
.lineage-svg {
  display: block;
  min-width: 720px;
}
.lineage-edge-path {
  cursor: pointer;
  transition: stroke-width 0.15s ease;
}
.lineage-edge-path:hover {
  stroke-width: 3.2;
}
.alter-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.compare-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
.compare-field {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.diff-val-changed {
  color: var(--c-danger);
  font-weight: 700;
}
.token-reveal-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.openapi-meta-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.subset-result-box {
  margin-top: 10px;
  border-top: 1px dashed var(--c-border);
  padding-top: 10px;
}
.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}
.mono-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12.5px;
}
.code-panel {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  overflow: auto;
  white-space: pre-wrap;
}
.muted-sub {
  font-size: 12px;
  color: var(--c-text-3);
}
</style>
