<template>
  <div class="omni-hub-page page-container">
    <!-- 顶部总控栏 -->
    <header class="hub-hero">
      <div class="hub-hero-left">
        <div class="hub-title-row">
          <h2 class="hub-title">全栈逻辑分片、性能模拟与数据安全治理旗舰中心</h2>
          <el-tag size="small" type="primary" effect="plain">企业旗舰管控台</el-tag>
        </div>
        <p class="hub-subtitle">
          一站式覆盖逻辑分片并行广播查询与金丝雀波次发布、ASH 活跃会话等待时间轴与假想索引压测、PII 敏感列自动探查与多角色脱敏同屏预演、全库交互式数据字典与日志统一闪回、动态数据接口与签名事件推送，以及事务回滚 SQL 单元测试与持续集成标准报告导出。
        </p>
      </div>
      <div class="hub-context-bar">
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
          style="width: 180px;"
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
      style="margin-bottom: 12px;"
      @close="clearBannerError"
    />

    <el-tabs v-model="activeTab" type="border-card" class="hub-tabs" @tab-change="handleTabChange">
      <!-- ==================== (a) 逻辑分片广播查询与金丝雀波次发布 ==================== -->
      <el-tab-pane label="逻辑分片与金丝雀波次" name="shards">
        <div class="panel-header-row">
          <div>
            <strong>逻辑分片组拓扑管理、并行广播查询（自动打标 _shard_id）与金丝雀波次变更管控</strong>
            <div class="panel-sub">
              统一纳管跨实例/分库分表拓扑，自动改写物理表名并行下发只读聚合查询；结构变更按「金丝雀单分片 → 灰度批次 → 全量分片」三阶段受控推进，异常随时暂停或中止。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="shardGroupsLoading" @click="loadShardGroups">刷新分片组</el-button>
            <el-button size="small" type="primary" @click="openNewShardGroupModal">新建逻辑分片组</el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <!-- 左：逻辑分片组列表 -->
          <el-col :xs="24" :lg="9">
            <el-card shadow="never" class="inner-card" v-loading="shardGroupsLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>已注册逻辑分片组 ({{ shardGroups.length }})</strong>
                  <el-tag v-if="activeShardGroup" size="small" type="success" effect="plain">
                    当前选中：{{ activeShardGroup.groupCode }}
                  </el-tag>
                </div>
              </template>

              <el-empty
                v-if="!shardGroupsLoading && shardGroups.length === 0"
                description="暂无逻辑分片组，点击右上角新建分片拓扑"
                :image-size="56"
              />
              <div v-else class="shard-group-list" role="region" aria-label="逻辑分片组列表" tabindex="0">
                <div
                  v-for="grp in shardGroups"
                  :key="grp.id"
                  class="shard-group-item"
                  :class="{ active: activeShardGroupId === grp.id }"
                  @click="selectShardGroup(grp)"
                >
                  <div class="sg-top">
                    <span class="sg-title">{{ grp.title || grp.groupCode }}</span>
                    <el-tag size="small" :type="rolloutStatusTag(grp.lastRolloutStatus)" effect="plain">
                      {{ grp.lastRolloutStatus || 'IDLE' }}
                    </el-tag>
                  </div>
                  <div class="sg-meta">
                    <code>{{ grp.logicalTablePattern }}</code> · 路由键 <code>{{ grp.shardKeyColumn || 'id' }}</code> · {{ grp.routingStrategy || 'HASH_MOD' }}
                  </div>
                  <div class="sg-actions">
                    <span class="muted-sub">共 {{ parseTopologyCount(grp) }} 个物理分片</span>
                    <div class="panel-btn-group">
                      <el-button size="small" link type="primary" @click.stop="openEditShardGroupModal(grp)">编辑拓扑</el-button>
                      <el-button size="small" link type="danger" @click.stop="deleteShardGroup(grp)">删除</el-button>
                    </div>
                  </div>
                </div>
              </div>
            </el-card>
          </el-col>

          <!-- 右：并行广播查询 + 金丝雀波次 DDL 发布 -->
          <el-col :xs="24" :lg="15">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>跨分片并行广播只读查询（含跨分片二次聚合）</strong>
                  <div class="panel-btn-group">
                    <el-input-number
                      v-model="shardQueryForm.maxRowsPerShard"
                      size="small"
                      :min="10"
                      :max="1000"
                      :step="50"
                      title="单分片返回上限"
                    />
                    <el-button
                      size="small"
                      type="primary"
                      :loading="shardQueryLoading"
                      :disabled="!activeShardGroupId"
                      @click="runShardBroadcastQuery"
                    >
                      执行并行广播查询
                    </el-button>
                  </div>
                </div>
              </template>

              <el-input
                v-model="shardQueryForm.sql"
                type="textarea"
                :rows="3"
                class="mono-textarea"
                placeholder="输入针对逻辑表名的只读 SELECT 语句，例如：SELECT status, COUNT(*) AS cnt FROM orders GROUP BY status ORDER BY cnt DESC LIMIT 50;"
              />

              <div v-if="shardQueryResult" class="result-block">
                <div class="metric-strip">
                  <el-tag size="small" type="success">总返回 {{ shardQueryRows.length }} 行</el-tag>
                  <el-tag size="small" type="info">总耗时 {{ shardQueryResult.durationMs ?? shardQueryResult.costMs ?? 0 }} ms</el-tag>
                  <el-tag
                    v-for="sh in shardHitSummaries"
                    :key="sh.shardId"
                    size="small"
                    :type="sh.error ? 'danger' : 'primary'"
                    effect="plain"
                  >
                    {{ sh.shardId }}: {{ sh.error ? '异常' : `${sh.rowCount}行 (${sh.durationMs}ms)` }}
                  </el-tag>
                </div>

                <div class="scroll-table-region" role="region" aria-label="分片广播查询结果表" tabindex="0">
                  <el-table :data="shardQueryRows" size="small" border stripe max-height="240">
                    <el-table-column prop="_shard_id" label="来源分片 (_shard_id)" width="155" fixed="left">
                      <template #default="{ row }">
                        <el-tag size="small" type="primary" effect="dark">{{ row._shard_id || row.shardId || 'ALL_AGG' }}</el-tag>
                      </template>
                    </el-table-column>
                    <el-table-column
                      v-for="col in shardDisplayColumns"
                      :key="col"
                      :prop="col"
                      :label="col"
                      min-width="130"
                      show-overflow-tooltip
                    />
                  </el-table>
                </div>
              </div>
            </el-card>

            <!-- 金丝雀波次发布控制卡 -->
            <el-card shadow="never" class="inner-card" style="margin-top: 12px;">
              <template #header>
                <div class="card-head-flex">
                  <strong>多分片金丝雀波次变更管控（Stage 1 金丝雀 → Stage 2 灰度 → Stage 3 全量）</strong>
                  <div class="panel-btn-group">
                    <el-switch v-model="shardRolloutForm.dryRun" active-text="预检演练" inactive-text="正式波次" />
                    <el-button
                      size="small"
                      type="primary"
                      :loading="shardRolloutLoading"
                      :disabled="!activeShardGroupId"
                      @click="triggerShardWaveRollout"
                    >
                      启动波次发布
                    </el-button>
                  </div>
                </div>
              </template>

              <el-input
                v-model="shardRolloutForm.ddlSql"
                type="textarea"
                :rows="2"
                class="mono-textarea"
                placeholder="输入针对逻辑表的结构变更 DDL，例如：ALTER TABLE orders ADD COLUMN trace_tag VARCHAR(64) DEFAULT '';"
              />

              <div class="wave-control-bar">
                <div class="wave-status-badges">
                  <span class="muted-sub">波次状态控制：</span>
                  <el-tag size="small" :type="rolloutStatusTag(currentRolloutWaveStatus)" effect="dark">
                    {{ currentRolloutWaveStatus || 'IDLE' }}
                  </el-tag>
                </div>
                <div class="panel-btn-group">
                  <el-button
                    size="small"
                    type="warning"
                    plain
                    :loading="waveControlLoading === 'PAUSE'"
                    :disabled="!activeShardGroupId"
                    @click="controlShardWave('PAUSE')"
                  >
                    暂停波次 (Pause)
                  </el-button>
                  <el-button
                    size="small"
                    type="success"
                    plain
                    :loading="waveControlLoading === 'RESUME'"
                    :disabled="!activeShardGroupId"
                    @click="controlShardWave('RESUME')"
                  >
                    恢复推进 (Resume)
                  </el-button>
                  <el-button
                    size="small"
                    type="danger"
                    plain
                    :loading="waveControlLoading === 'ABORT'"
                    :disabled="!activeShardGroupId"
                    @click="controlShardWave('ABORT')"
                  >
                    紧急中止 (Abort)
                  </el-button>
                </div>
              </div>

              <div v-if="shardRolloutStages.length > 0" class="wave-stage-grid">
                <div v-for="(st, idx) in shardRolloutStages" :key="`ws-${idx}`" class="wave-stage-card">
                  <div class="ws-head">
                    <strong>{{ st.stageName || `波次 #${idx + 1}` }}</strong>
                    <el-tag size="small" :type="rolloutStatusTag(st.status)">{{ st.status || 'DONE' }}</el-tag>
                  </div>
                  <div class="muted-sub">覆盖分片：{{ Array.isArray(st.shards) ? st.shards.join(', ') : (st.shardCount || '-') }}</div>
                  <div v-if="st.message" class="ws-msg">{{ st.message }}</div>
                </div>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (b) ASH 会话等待时间轴、假想索引与容量耗尽预测 ==================== -->
      <el-tab-pane label="ASH 等待·假想索引与容量预测" name="ash">
        <div class="panel-header-row">
          <div>
            <strong>活跃会话历史 (ASH) 等待事件堆叠时间轴、无锁假想/不可见索引压测与容量耗尽预测</strong>
            <div class="panel-sub">
              按 CPU / IO / 锁等待 / 网络 / 事务提交五维剖析实时负载瓶颈，零物理建索引风险模拟执行计划收益，并基于最小二乘线性回归预测磁盘耗尽剩余天数 (Days-to-Full)。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-select v-model="ashWindowMinutes" size="small" style="width: 120px;" @change="loadAshTimeline">
              <el-option :value="15" label="近 15 分钟" />
              <el-option :value="60" label="近 1 小时" />
              <el-option :value="240" label="近 4 小时" />
            </el-select>
            <el-button size="small" :loading="ashSampling" :disabled="!selectedInstanceId" @click="captureAshSampleNow">
              立即采样一次
            </el-button>
            <el-button size="small" type="primary" :loading="ashLoading" :disabled="!selectedInstanceId" @click="loadAshTimeline">
              刷新时间轴
            </el-button>
          </div>
        </div>

        <!-- ASH SVG 堆叠条形图 -->
        <el-card shadow="never" class="inner-card" v-loading="ashLoading">
          <template #header>
            <div class="card-head-flex">
              <strong>ASH 活跃会话等待时间轴（SVG 堆叠分布）</strong>
              <div class="ash-legend">
                <span v-for="cat in ASH_CATEGORIES" :key="cat.key" class="ash-legend-item">
                  <i class="ash-dot" :style="{ background: cat.color }" />
                  {{ cat.label }}
                </span>
              </div>
            </div>
          </template>

          <el-empty
            v-if="!ashLoading && ashSvgBuckets.length === 0"
            description="当前时间窗口暂无 ASH 采样数据，可点击右上角「立即采样一次」采集实时活跃会话"
            :image-size="56"
          />
          <div v-else class="svg-chart-wrap" role="region" aria-label="ASH 活跃会话等待堆叠柱状图" tabindex="0">
            <svg :viewBox="`0 0 ${ASH_SVG_W} ${ASH_SVG_H}`" class="block-svg" role="img" aria-label="活跃会话等待分类时间轴">
              <!-- 水平刻度网格线 -->
              <g v-for="tick in ashYAxisTicks" :key="`ay-${tick.val}`">
                <line :x1="46" :y1="tick.y" :x2="ASH_SVG_W - 16" :y2="tick.y" stroke="var(--c-border)" stroke-dasharray="3 3" />
                <text :x="38" :y="tick.y + 4" text-anchor="end" font-size="10.5" fill="var(--c-text-3)">{{ tick.val }}</text>
              </g>
              <!-- 堆叠柱 -->
              <g v-for="b in ashSvgBuckets" :key="b.label">
                <rect
                  v-for="seg in b.segments"
                  :key="`${b.label}-${seg.category}`"
                  :x="b.x"
                  :y="seg.y"
                  :width="b.width"
                  :height="seg.height"
                  :fill="seg.color"
                  rx="2"
                >
                  <title>{{ b.label }} · {{ seg.category }}: {{ seg.count }} 个活跃会话</title>
                </rect>
                <text :x="b.x + b.width / 2" :y="ASH_SVG_H - 8" text-anchor="middle" font-size="10" fill="var(--c-text-3)">
                  {{ b.shortLabel }}
                </text>
              </g>
            </svg>
          </div>

          <el-row v-if="ashTopBlockers.length > 0 || ashTopFingerprints.length > 0" :gutter="12" style="margin-top: 10px;">
            <el-col :xs="24" :md="12">
              <div class="sub-section-title">根阻塞源会话 (Root Blockers)</div>
              <el-table :data="ashTopBlockers" size="small" border max-height="160">
                <el-table-column prop="blockingSessionId" label="阻塞会话 ID" width="120" />
                <el-table-column prop="waitEvent" label="等待事件" min-width="140" />
                <el-table-column prop="blockedCount" label="受阻会话数" width="100" align="center" />
              </el-table>
            </el-col>
            <el-col :xs="24" :md="12">
              <div class="sub-section-title">高频等待 SQL 指纹排行</div>
              <el-table :data="ashTopFingerprints" size="small" border max-height="160">
                <el-table-column prop="sqlFingerprint" label="指纹标识" width="130" show-overflow-tooltip />
                <el-table-column prop="sampleSql" label="示例 SQL" min-width="180" show-overflow-tooltip />
                <el-table-column prop="samples" label="命中次数" width="90" align="center" />
              </el-table>
            </el-col>
          </el-row>
        </el-card>

        <el-row :gutter="16" style="margin-top: 14px;">
          <!-- 左：假想/不可见索引压测模拟 -->
          <el-col :xs="24" :lg="13">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>假想索引收益压测 (What-If) 与不可见索引金丝雀切换</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" :loading="whatIfLoading" :disabled="!selectedInstanceId" @click="runHypotheticalIndexSim">
                      模拟索引收益
                    </el-button>
                    <el-button size="small" type="warning" plain :loading="invisibleCanaryLoading" :disabled="!selectedInstanceId" @click="runInvisibleIndexCanary(true)">
                      生成不可见索引灰度 DDL
                    </el-button>
                  </div>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="8">
                    <el-form-item label="目标表名">
                      <el-input v-model="whatIfForm.tableName" placeholder="如 orders" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="候选索引名">
                      <el-input v-model="whatIfForm.indexName" placeholder="如 idx_orders_status_created" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="索引组合列 (逗号分隔)">
                      <el-input v-model="whatIfForm.columnsText" placeholder="status, created_at" />
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="压测目标慢查询 SQL">
                  <el-input
                    v-model="whatIfForm.targetSql"
                    type="textarea"
                    :rows="2"
                    class="mono-textarea"
                    placeholder="SELECT id, amount FROM orders WHERE status = 'PAID' ORDER BY created_at DESC LIMIT 50;"
                  />
                </el-form-item>
              </el-form>

              <div v-if="whatIfResult" class="whatif-summary-box">
                <div class="metric-strip">
                  <el-tag size="small" type="info">优化前代价：{{ whatIfResult.costBefore ?? '-' }}</el-tag>
                  <el-tag size="small" type="success">优化后代价：{{ whatIfResult.costAfter ?? '-' }}</el-tag>
                  <el-tag size="small" type="primary" effect="dark">
                    预估加速提升：{{ Number(whatIfResult.improvementPct ?? 0).toFixed(1) }}%
                  </el-tag>
                </div>
                <pre class="code-preview">{{ whatIfResult.indexDdl || whatIfResult.canaryDdl || '' }}</pre>
              </div>

              <el-table v-if="indexExperiments.length > 0" :data="indexExperiments.slice(0, 6)" size="small" border style="margin-top: 10px;" max-height="170">
                <el-table-column prop="tableName" label="表名" width="110" />
                <el-table-column prop="indexName" label="索引名" min-width="145" show-overflow-tooltip />
                <el-table-column label="代价变化" width="145">
                  <template #default="{ row }">
                    {{ row.costBefore ?? '-' }} → <b>{{ row.costAfter ?? '-' }}</b>
                  </template>
                </el-table-column>
                <el-table-column label="收益" width="90" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" type="success">+{{ Number(row.improvementPct ?? 0).toFixed(1) }}%</el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </el-col>

          <!-- 右：磁盘容量耗尽预测 (Days-to-Full) 与冗余前缀索引检测 -->
          <el-col :xs="24" :lg="11">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>磁盘容量耗尽预测 (Days-to-Full) 与冗余前缀索引回收</strong>
                  <el-button size="small" type="primary" :loading="forecastLoading" @click="runStorageForecast">
                    测算容量趋势
                  </el-button>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="10">
                    <el-form-item label="磁盘总配额 (GB)">
                      <el-input-number v-model="forecastForm.diskCapacityGb" :min="10" :max="100000" style="width: 100%;" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="14">
                    <el-form-item label="历史采样点 (天序号:已用GB，逗号分隔)">
                      <el-input v-model="forecastForm.pointsText" placeholder="0:120, 7:134, 14:149, 21:163" />
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="待体检索引清单 (索引名:列1+列2，每行一条)">
                  <el-input
                    v-model="forecastForm.indexesText"
                    type="textarea"
                    :rows="2"
                    class="mono-textarea"
                    placeholder="idx_orders_uid:user_id&#10;idx_orders_uid_status:user_id+status"
                  />
                </el-form-item>
              </el-form>

              <div v-if="forecastResult" class="forecast-kpi-box">
                <div class="forecast-big-row">
                  <div>
                    <div class="muted-sub">预计距离磁盘满载剩余</div>
                    <div class="days-to-full-num" :class="{ danger: Number(forecastResult.daysToFull ?? 999) <= 30 }">
                      {{ forecastResult.daysToFull !== undefined && forecastResult.daysToFull !== null ? `${forecastResult.daysToFull} 天` : '容量充裕（无增长风险）' }}
                    </div>
                  </div>
                  <div>
                    <div class="muted-sub">日均净增长速率</div>
                    <strong>{{ Number(forecastResult.dailyGrowthGb ?? forecastResult.slopeGbPerDay ?? 0).toFixed(2) }} GB / 天</strong>
                  </div>
                </div>

                <div v-if="redundantIndexes.length > 0" style="margin-top: 10px;">
                  <div class="sub-section-title">识别到可安全回收的左前缀冗余索引 ({{ redundantIndexes.length }})</div>
                  <div v-for="(ri, idx) in redundantIndexes" :key="`ri-${idx}`" class="redundant-idx-pill">
                    <div>
                      <el-tag size="small" type="warning">{{ ri.redundantIndex || ri.indexName }}</el-tag>
                      <span class="muted-sub" style="margin-left: 6px;">已被 <b>{{ ri.coveredByIndex || ri.coveredBy }}</b> 左前缀完全覆盖</span>
                    </div>
                    <code v-if="ri.invisibleCanarySql || ri.reclaimDdl" class="mono-inline">{{ ri.invisibleCanarySql || ri.reclaimDdl }}</code>
                  </div>
                </div>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (c) 全库 PII 敏感列自动探查与多角色脱敏同屏预演 ==================== -->
      <el-tab-pane label="PII 探查与多角色脱敏预演" name="pii">
        <div class="panel-header-row">
          <div>
            <strong>全库 PII 敏感字段自动探查（身份证/银行卡校验位、手机、邮箱、高熵密钥）与多角色同屏脱敏沙盒</strong>
            <div class="panel-sub">
              自动扫描列元数据与有界内存样本（零明文敏感样本落盘），一键批量绑定动态脱敏策略，并同屏对比不同业务角色执行同一查询时的真实脱敏输出。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="piiFindingsLoading" :disabled="!selectedInstanceId" @click="loadPiiFindings">
              刷新发现清单
            </el-button>
            <el-button size="small" type="primary" :loading="piiScanning" :disabled="!selectedInstanceId" @click="runPiiAutoScan">
              启动全库敏感列探查
            </el-button>
            <el-button
              size="small"
              type="success"
              :loading="piiBinding"
              :disabled="selectedPiiFindingIds.length === 0"
              @click="batchBindSelectedPiiRules"
            >
              一键绑定脱敏规则 ({{ selectedPiiFindingIds.length }})
            </el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <!-- 左：PII 探查结果表格 -->
          <el-col :xs="24" :lg="13">
            <el-card shadow="never" class="inner-card" v-loading="piiFindingsLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>PII 敏感字段探查清单 ({{ piiFindings.length }})</strong>
                  <span class="muted-sub">勾选待保护字段后点击「一键绑定脱敏规则」</span>
                </div>
              </template>

              <el-empty
                v-if="!piiFindingsLoading && piiFindings.length === 0"
                description="暂未发现未处理的敏感列，点击「启动全库敏感列探查」立即扫描"
                :image-size="56"
              />
              <el-table
                v-else
                :data="piiFindings"
                size="small"
                border
                stripe
                max-height="360"
                @selection-change="handlePiiSelectionChange"
              >
                <el-table-column type="selection" width="42" />
                <el-table-column label="库表.字段" min-width="175">
                  <template #default="{ row }">
                    <code>{{ row.tableName }}.{{ row.columnName }}</code>
                  </template>
                </el-table-column>
                <el-table-column prop="detectedPiiType" label="敏感类型" width="115">
                  <template #default="{ row }">
                    <el-tag size="small" type="danger" effect="plain">{{ row.detectedPiiType }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column prop="confidenceScore" label="置信度" width="88" align="center">
                  <template #default="{ row }">
                    <b>{{ row.confidenceScore }}%</b>
                  </template>
                </el-table-column>
                <el-table-column prop="recommendedMaskType" label="推荐脱敏算法" width="130" />
                <el-table-column prop="status" label="状态" width="90" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.status === 'BOUND' ? 'success' : 'warning'">
                      {{ row.status === 'BOUND' ? '已绑定' : '待绑定' }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </el-col>

          <!-- 右：多角色同屏脱敏沙盒预演 -->
          <el-col :xs="24" :lg="11">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>多角色同屏脱敏沙盒预演 (Dry-Run)</strong>
                  <el-button
                    size="small"
                    type="primary"
                    :loading="maskPreviewLoading"
                    :disabled="!selectedInstanceId"
                    @click="runMultiRoleMaskPreview"
                  >
                    同屏对比预演
                  </el-button>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-form-item label="对比模拟角色（支持多选同屏并排对比）">
                  <el-checkbox-group v-model="maskPreviewForm.roles">
                    <el-checkbox value="DEV" label="研发工程师 (DEV)" />
                    <el-checkbox value="OPS" label="运维工程师 (OPS)" />
                    <el-checkbox value="ANALYST" label="数据分析师 (ANALYST)" />
                    <el-checkbox value="AUDITOR" label="合规审计员 (AUDITOR)" />
                  </el-checkbox-group>
                </el-form-item>
                <el-form-item label="预演只读查询 SQL">
                  <el-input
                    v-model="maskPreviewForm.sql"
                    type="textarea"
                    :rows="2"
                    class="mono-textarea"
                    placeholder="SELECT id, real_name, mobile_phone, id_card, email FROM users LIMIT 5;"
                  />
                </el-form-item>
              </el-form>

              <div v-if="roleMaskComparisonCards.length > 0" class="role-sandbox-grid">
                <div v-for="card in roleMaskComparisonCards" :key="card.roleCode" class="role-sandbox-card">
                  <div class="rs-head">
                    <strong>角色视角：{{ card.roleCode }}</strong>
                    <el-tag size="small" type="warning" effect="plain">
                      命中 {{ card.ruleCount }} 条脱敏规则
                    </el-tag>
                  </div>
                  <div v-if="card.ruleTraces.length > 0" class="rs-traces">
                    <el-tag v-for="(tr, idx) in card.ruleTraces" :key="`rt-${idx}`" size="small" type="info">
                      {{ tr }}
                    </el-tag>
                  </div>
                  <pre class="code-preview compact">{{ card.samplePreview }}</pre>
                </div>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (d) 全库交互式数据字典导出与统一日志闪回向导 ==================== -->
      <el-tab-pane label="数据字典与统一闪回" name="dict-flashback">
        <el-row :gutter="16">
          <!-- 左：全库交互式 HTML / Markdown 数据字典导出 -->
          <el-col :xs="24" :lg="11">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>全库交互式离线数据字典生成与导出</strong>
                  <div class="panel-btn-group">
                    <el-radio-group v-model="dictExportFormat" size="small">
                      <el-radio-button value="HTML">单文件 HTML</el-radio-button>
                      <el-radio-button value="MARKDOWN">Markdown</el-radio-button>
                    </el-radio-group>
                    <el-button
                      size="small"
                      type="primary"
                      :loading="dictExportLoading"
                      :disabled="!selectedInstanceId || !selectedDbName"
                      @click="generateAndPreviewDictionary"
                    >
                      生成数据字典
                    </el-button>
                    <el-button
                      v-if="dictExportContent"
                      size="small"
                      type="success"
                      plain
                      @click="downloadDictionaryFile"
                    >
                      下载文件
                    </el-button>
                  </div>
                </div>
              </template>

              <p class="panel-sub" style="margin-top: 0;">
                自动汇总表注释、列类型、主外键与索引约束、敏感字段脱敏分级标记及内联实体关系拓扑图，支持零外部依赖离线查阅。
              </p>

              <el-empty
                v-if="!dictExportContent && !dictExportLoading"
                description="选择实例与数据库后点击「生成数据字典」即可在线预览并下载"
                :image-size="56"
              />
              <div v-else-if="dictExportFormat === 'HTML' && dictExportContent" class="dict-preview-frame-wrap">
                <iframe
                  sandbox=""
                  :srcdoc="dictExportContent"
                  title="交互式数据字典沙盒预览"
                  class="dict-preview-iframe"
                />
              </div>
              <pre v-else-if="dictExportContent" class="code-preview tall">{{ dictExportContent }}</pre>
            </el-card>
          </el-col>

          <!-- 右：MySQL Binlog / PostgreSQL 逻辑日志统一闪回补偿工单向导 -->
          <el-col :xs="24" :lg="13">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>MySQL Binlog / PostgreSQL 逻辑解码统一闪回补偿向导</strong>
                  <div class="panel-btn-group">
                    <el-button
                      v-if="flashbackForm.sourceType === 'PG_LOGICAL'"
                      size="small"
                      :loading="pgDecoding"
                      @click="decodePgLogicalLog"
                    >
                      1. 解析 PG 逻辑日志
                    </el-button>
                    <el-button
                      size="small"
                      type="primary"
                      :loading="undoGenerating"
                      @click="generateFlashbackUndoSql"
                    >
                      生成逆向补偿 SQL
                    </el-button>
                  </div>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="8">
                    <el-form-item label="日志来源协议">
                      <el-select v-model="flashbackForm.sourceType" style="width: 100%;">
                        <el-option value="PG_LOGICAL" label="PostgreSQL 逻辑日志 (wal2json / pgoutput)" />
                        <el-option value="MYSQL_BINLOG" label="MySQL 行级变更日志 (Binlog ROW)" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="目标恢复表名">
                      <el-input v-model="flashbackForm.tableName" placeholder="如 orders" />
                    </el-form-item>
                  </el-col>
                  <el-col :span="8">
                    <el-form-item label="主键列 (逗号分隔)">
                      <el-input v-model="flashbackForm.pkColumnsText" placeholder="id" />
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-form-item label="变更日志载荷（支持粘贴 wal2json 事件、pgoutput Hex 报文或行级前后镜像 JSON）">
                  <el-input
                    v-model="flashbackForm.rawPayload"
                    type="textarea"
                    :rows="4"
                    class="mono-textarea"
                    placeholder='{"change":[{"kind":"delete","schema":"public","table":"orders","oldkeys":{"keynames":["id","status"],"keyvalues":[1001,"PAID"]}}]}'
                  />
                </el-form-item>
              </el-form>

              <div v-if="flashbackUndoSql" class="result-block">
                <div class="card-head-flex" style="margin-bottom: 6px;">
                  <strong>自动生成的乐观锁逆向补偿 SQL（倒序回放）</strong>
                  <el-button size="small" type="warning" @click="prefillUndoToRecoveryTicket">
                    携带补偿 SQL 创建恢复工单 →
                  </el-button>
                </div>
                <pre class="code-preview">{{ flashbackUndoSql }}</pre>
              </div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (e) 动态过滤 / 只读 GraphQL 数据 API 与 HMAC Webhook 中心 ==================== -->
      <el-tab-pane label="动态 API·GraphQL 与事件推送" name="api-webhook">
        <el-row :gutter="16">
          <!-- 左：动态过滤 / 只读 GraphQL 调试台 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>已发布数据服务：动态条件查询与只读 GraphQL 调试台</strong>
                  <el-radio-group v-model="dataApiDebugMode" size="small">
                    <el-radio-button value="DYNAMIC">动态条件过滤</el-radio-button>
                    <el-radio-button value="GRAPHQL">只读 GraphQL</el-radio-button>
                  </el-radio-group>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="12">
                    <el-form-item label="接口访问令牌 (X-Pacer-Api-Token)">
                      <el-input v-model="dataApiDebugForm.scopeToken" show-password placeholder="粘贴受控接口访问令牌" />
                    </el-form-item>
                  </el-col>
                  <el-col v-if="dataApiDebugMode === 'DYNAMIC'" :span="12">
                    <el-form-item label="接口路径标识 (Slug)">
                      <el-input v-model="dataApiDebugForm.slug" placeholder="如 orders-summary" />
                    </el-form-item>
                  </el-col>
                </el-row>

                <template v-if="dataApiDebugMode === 'DYNAMIC'">
                  <el-form-item label="动态过滤与投影规范 JSON (支持 eq/ne/gt/gte/lt/lte/in/like、selectFields、orderBy、limit)">
                    <el-input
                      v-model="dataApiDebugForm.dynamicSpecJson"
                      type="textarea"
                      :rows="4"
                      class="mono-textarea"
                    />
                  </el-form-item>
                  <el-button size="small" type="primary" :loading="dataApiInvoking" @click="invokeDynamicDataApi">
                    发送动态过滤查询
                  </el-button>
                </template>

                <template v-else>
                  <el-form-item label="只读 GraphQL 查询语句（仅允许白名单查询，严格拦截变更语法）">
                    <el-input
                      v-model="dataApiDebugForm.graphqlQuery"
                      type="textarea"
                      :rows="4"
                      class="mono-textarea"
                    />
                  </el-form-item>
                  <el-button size="small" type="primary" :loading="dataApiInvoking" @click="invokeGraphqlDataApi">
                    执行只读 GraphQL 查询
                  </el-button>
                </template>
              </el-form>

              <pre v-if="dataApiDebugOutput" class="code-preview" style="margin-top: 10px;">{{ dataApiDebugOutput }}</pre>
            </el-card>
          </el-col>

          <!-- 右：HMAC 签名 Outbound Webhook 订阅与死信重放中心 -->
          <el-col :xs="24" :lg="12">
            <el-card shadow="never" class="inner-card" v-loading="webhooksLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>HMAC-SHA256 签名事件推送 (Webhook) 与死信重放中心</strong>
                  <div class="panel-btn-group">
                    <el-button size="small" @click="loadWebhooks">刷新</el-button>
                    <el-button size="small" type="primary" @click="openWebhookModal()">新增事件订阅</el-button>
                  </div>
                </div>
              </template>

              <el-empty
                v-if="!webhooksLoading && webhooks.length === 0"
                description="暂未配置外发事件推送订阅"
                :image-size="56"
              />
              <el-table v-else :data="webhooks" size="small" border stripe max-height="330">
                <el-table-column prop="title" label="订阅名称" min-width="130" show-overflow-tooltip />
                <el-table-column prop="eventTopics" label="订阅主题" min-width="150" show-overflow-tooltip />
                <el-table-column label="投递统计" width="115" align="center">
                  <template #default="{ row }">
                    <span style="color: var(--c-success);">{{ row.successCount ?? 0 }}</span> /
                    <span style="color: var(--c-danger);">{{ row.failureCount ?? 0 }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="195" align="center" fixed="right">
                  <template #default="{ row }">
                    <el-button size="small" link type="primary" @click="testWebhookNow(row)">测试</el-button>
                    <el-button
                      size="small"
                      link
                      type="warning"
                      :disabled="!row.lastDeadLetterJson && !(row.failureCount > 0)"
                      @click="replayWebhookDeadLetter(row)"
                    >
                      重放死信
                    </el-button>
                    <el-button size="small" link type="danger" @click="deleteWebhookItem(row)">删除</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>

      <!-- ==================== (f) 事务回滚 SQL 单元测试套件与 CI 标准报告导出 ==================== -->
      <el-tab-pane label="事务 SQL 单测与 CI 报告" name="sql-ci">
        <div class="panel-header-row">
          <div>
            <strong>强制事务回滚 (Zero-Dirty-Write) SQL 单元测试套件运行器与持续集成 SARIF 2.1.0 / JUnit XML 报告导出</strong>
            <div class="panel-sub">
              每条测试用例均在独立未提交事务中执行 Setup 与验证查询，结束后强制回滚绝不污染数据；支持一键导出持续集成流水线通用的 SARIF 2.1.0 静态扫描报告与 JUnit XML 单测报告。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-input v-model="activeTestSuiteName" size="small" placeholder="测试套件名" style="width: 150px;" />
            <el-button size="small" :loading="sqlTestsLoading" @click="loadSqlUnitTests">刷新用例</el-button>
            <el-button size="small" @click="openNewSqlTestModal">新增单测用例</el-button>
            <el-button
              size="small"
              type="primary"
              :loading="sqlSuiteRunning"
              :disabled="!selectedInstanceId"
              @click="runSqlTestSuiteNow"
            >
              运行事务回滚单测套件
            </el-button>
            <el-button size="small" type="success" plain :loading="junitExporting" @click="exportJunitXmlReport">
              导出 JUnit XML
            </el-button>
          </div>
        </div>

        <el-row :gutter="16">
          <el-col :xs="24" :lg="14">
            <el-card shadow="never" class="inner-card" v-loading="sqlTestsLoading">
              <template #header>
                <div class="card-head-flex">
                  <strong>SQL 单元测试用例清单 ({{ sqlUnitTests.length }})</strong>
                  <div v-if="suiteRunSummary" class="panel-btn-group">
                    <el-tag size="small" type="success">通过 {{ suiteRunSummary.passed }}</el-tag>
                    <el-tag size="small" :type="suiteRunSummary.failed > 0 ? 'danger' : 'info'">
                      失败 {{ suiteRunSummary.failed }}
                    </el-tag>
                  </div>
                </div>
              </template>

              <el-empty
                v-if="!sqlTestsLoading && sqlUnitTests.length === 0"
                description="当前套件下暂无 SQL 单元测试用例，点击上方「新增单测用例」创建"
                :image-size="56"
              />
              <el-table v-else :data="sqlUnitTests" size="small" border stripe max-height="340">
                <el-table-column prop="suiteName" label="套件" width="120" show-overflow-tooltip />
                <el-table-column prop="caseName" label="用例名称" min-width="150" show-overflow-tooltip />
                <el-table-column prop="assertionMode" label="断言模式" width="145" />
                <el-table-column prop="lastStatus" label="最近结果" width="95" align="center">
                  <template #default="{ row }">
                    <el-tag
                      v-if="row.lastStatus"
                      size="small"
                      :type="row.lastStatus === 'PASSED' || row.lastStatus === 'PASS' ? 'success' : 'danger'"
                    >
                      {{ row.lastStatus }}
                    </el-tag>
                    <span v-else class="muted-sub">未运行</span>
                  </template>
                </el-table-column>
                <el-table-column prop="lastDurationMs" label="耗时" width="85" align="right">
                  <template #default="{ row }">
                    {{ row.lastDurationMs !== undefined && row.lastDurationMs !== null ? `${row.lastDurationMs}ms` : '-' }}
                  </template>
                </el-table-column>
                <el-table-column prop="lastMessage" label="断言详情" min-width="160" show-overflow-tooltip />
              </el-table>
            </el-card>
          </el-col>

          <el-col :xs="24" :lg="10">
            <el-card shadow="never" class="inner-card">
              <template #header>
                <div class="card-head-flex">
                  <strong>持续集成 SQL 审核 SARIF 2.1.0 标准报告生成</strong>
                  <el-button size="small" type="primary" :loading="sarifExporting" @click="generateAndExportSarif">
                    生成并下载 SARIF 2.1.0
                  </el-button>
                </div>
              </template>

              <el-form label-position="top" size="small">
                <el-row :gutter="10">
                  <el-col :span="10">
                    <el-form-item label="数据库方言">
                      <el-select v-model="sarifForm.dbType" style="width: 100%;">
                        <el-option value="mysql" label="MySQL" />
                        <el-option value="postgresql" label="PostgreSQL" />
                        <el-option value="oracle" label="Oracle" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="14">
                    <el-form-item label="迁移脚本源文件标识 (artifactLocation)">
                      <el-input v-model="sarifForm.sourceUri" placeholder="db/migrations/V2027_01__orders.sql" />
                    </el-form-item>
                  </el-col>
                </el-row>
                <el-form-item label="待静态扫描 SQL 脚本">
                  <el-input
                    v-model="sarifForm.sql"
                    type="textarea"
                    :rows="4"
                    class="mono-textarea"
                    placeholder="ALTER TABLE orders DROP COLUMN legacy_flag;&#10;UPDATE orders SET status = 'CLOSED';"
                  />
                </el-form-item>
              </el-form>

              <pre v-if="ciReportPreview" class="code-preview compact">{{ ciReportPreview }}</pre>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>
    </el-tabs>

    <!-- 弹窗 1：新建 / 编辑逻辑分片组拓扑 -->
    <el-dialog v-model="shardModalVisible" :title="shardGroupForm.id ? '编辑逻辑分片组拓扑' : '新建逻辑分片组拓扑'" width="700px" append-to-body>
      <el-form label-position="top" size="small">
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="分片组编码" required>
              <el-input v-model="shardGroupForm.groupCode" placeholder="如 orders_sharded" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="分片组名称" required>
              <el-input v-model="shardGroupForm.title" placeholder="如 核心订单 4 分片组" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="逻辑表名" required>
              <el-input v-model="shardGroupForm.logicalTablePattern" placeholder="如 orders" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="分片键列">
              <el-input v-model="shardGroupForm.shardKeyColumn" placeholder="如 user_id" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="路由策略">
              <el-select v-model="shardGroupForm.routingStrategy" style="width: 100%;">
                <el-option value="HASH_MOD" label="哈希取模 (HASH_MOD)" />
                <el-option value="RANGE" label="区间分片 (RANGE)" />
                <el-option value="TENANT_LIST" label="租户列表 (TENANT_LIST)" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="灰度批次比例 (%)">
              <el-input-number v-model="shardGroupForm.grayPct" :min="10" :max="90" :step="10" style="width: 100%;" />
            </el-form-item>
          </el-col>
        </el-row>

        <div class="card-head-flex" style="margin-bottom: 6px;">
          <strong>物理分片节点映射 ({{ shardGroupForm.nodes.length }})</strong>
          <el-button size="small" plain @click="addShardTopologyNode">+ 添加物理分片节点</el-button>
        </div>
        <el-table :data="shardGroupForm.nodes" size="small" border>
          <el-table-column label="分片标识 (_shard_id)" width="145">
            <template #default="{ row }">
              <el-input v-model="row.shardId" size="small" placeholder="shard_00" />
            </template>
          </el-table-column>
          <el-table-column label="物理实例" min-width="175">
            <template #default="{ row }">
              <el-select v-model="row.instanceId" size="small" style="width: 100%;">
                <el-option v-for="inst in instances" :key="inst.id" :label="inst.name" :value="inst.id" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="物理库名" width="135">
            <template #default="{ row }">
              <el-input v-model="row.dbName" size="small" placeholder="orders_db_0" />
            </template>
          </el-table-column>
          <el-table-column label="物理表名" width="135">
            <template #default="{ row }">
              <el-input v-model="row.physicalTablePattern" size="small" placeholder="orders_00" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="66" align="center">
            <template #default="{ $index }">
              <el-button size="small" link type="danger" @click="removeShardTopologyNode($index)">移除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-form>
      <template #footer>
        <el-button @click="shardModalVisible = false">取消</el-button>
        <el-button type="primary" :loading="shardSaving" @click="saveShardGroupNow">保存分片组</el-button>
      </template>
    </el-dialog>

    <!-- 弹窗 2：新增事件推送 Webhook -->
    <el-dialog v-model="webhookModalVisible" title="配置 HMAC-SHA256 签名事件推送订阅" width="560px" append-to-body>
      <el-form label-position="top" size="small">
        <el-row :gutter="10">
          <el-col :span="10">
            <el-form-item label="订阅编码" required>
              <el-input v-model="webhookForm.webhookCode" placeholder="ops_sec_hook" />
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="订阅标题" required>
              <el-input v-model="webhookForm.title" placeholder="生产变更与质量告警推送" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="回调目标 HTTPS 地址（自动执行外发防内网探测安全校验）" required>
          <el-input v-model="webhookForm.targetUrl" placeholder="https://hooks.example.com/pacer/events" />
        </el-form-item>
        <el-form-item label="订阅事件主题">
          <el-checkbox-group v-model="webhookForm.topics">
            <el-checkbox value="ticket.executed" label="工单执行完成" />
            <el-checkbox value="data_api.invoked" label="数据接口调用" />
            <el-checkbox value="quality.failed" label="质量断言阻断" />
            <el-checkbox value="pii.found" label="新发现敏感列" />
            <el-checkbox value="shard.rollout" label="分片波次状态" />
            <el-checkbox value="cdc.lag" label="同步延迟告警" />
          </el-checkbox-group>
        </el-form-item>
        <el-row :gutter="10">
          <el-col :span="16">
            <el-form-item label="HMAC-SHA256 签名密钥（生成 X-Pacer-Signature-256 请求头）">
              <el-input v-model="webhookForm.hmacSecret" show-password placeholder="留空则保持原密钥或由服务端生成" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="最大重试次数">
              <el-input-number v-model="webhookForm.retryMax" :min="0" :max="10" style="width: 100%;" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <template #footer>
        <el-button @click="webhookModalVisible = false">取消</el-button>
        <el-button type="primary" :loading="webhookSaving" @click="saveWebhookNow">保存订阅</el-button>
      </template>
    </el-dialog>

    <!-- 弹窗 3：新增事务回滚 SQL 单元测试用例 -->
    <el-dialog v-model="sqlTestModalVisible" title="新增事务回滚 SQL 单元测试用例" width="600px" append-to-body>
      <el-form label-position="top" size="small">
        <el-row :gutter="10">
          <el-col :span="12">
            <el-form-item label="所属测试套件" required>
              <el-input v-model="sqlTestForm.suiteName" placeholder="core_accounting_suite" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="测试用例名称" required>
              <el-input v-model="sqlTestForm.caseName" placeholder="订单金额不可出现负值" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="前置准备 SQL (Setup SQL · 在同一未提交事务内执行，测试结束后自动回滚)">
          <el-input
            v-model="sqlTestForm.setupSql"
            type="textarea"
            :rows="2"
            class="mono-textarea"
            placeholder="可选：INSERT INTO orders(id, amount) VALUES (999991, 128.00);"
          />
        </el-form-item>
        <el-form-item label="被测验证 SQL (Act SQL)" required>
          <el-input
            v-model="sqlTestForm.actSql"
            type="textarea"
            :rows="2"
            class="mono-textarea"
            placeholder="SELECT COUNT(*) FROM orders WHERE amount < 0;"
          />
        </el-form-item>
        <el-row :gutter="10">
          <el-col :span="11">
            <el-form-item label="断言模式">
              <el-select v-model="sqlTestForm.assertionMode" style="width: 100%;">
                <el-option value="EXPECTED_SCALAR" label="首行首列标量等于 (EXPECTED_SCALAR)" />
                <el-option value="EXPECTED_ROW_COUNT" label="返回行数等于 (EXPECTED_ROW_COUNT)" />
                <el-option value="ZERO_ROWS" label="必须返回 0 行异常数据 (ZERO_ROWS)" />
                <el-option value="NOT_EMPTY" label="结果集非空 (NOT_EMPTY)" />
                <el-option value="NO_ERROR" label="语法与执行零报错 (NO_ERROR)" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="13">
            <el-form-item label="期望值 JSON (标量或目标行数)">
              <el-input v-model="sqlTestForm.expectedJson" placeholder='例如：0 或 {"scalar":0}' />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <template #footer>
        <el-button @click="sqlTestModalVisible = false">取消</el-button>
        <el-button type="primary" :loading="sqlTestSaving" @click="saveSqlUnitTestNow">保存用例</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import request from '../utils/request'
import { setTicketPrefill } from '../utils/ticketPrefill'
import { isHarmonyRuntime, saveFileViaHarmony } from '../utils/harmony'

const router = useRouter()
const route = useRoute()

const activeTab = ref<'shards' | 'ash' | 'pii' | 'dict-flashback' | 'api-webhook' | 'sql-ci'>('shards')
const bannerError = ref('')
const clearBannerError = () => {
  bannerError.value = ''
}

const instances = ref<any[]>([])
const databases = ref<string[]>([])
const instancesLoading = ref(false)
const databasesLoading = ref(false)
const selectedInstanceId = ref<number | string>('')
const selectedDbName = ref('')

const downloadTextArtifact = async (filename: string, content: string, mime = 'text/plain;charset=utf-8;') => {
  if (isHarmonyRuntime()) {
    await saveFileViaHarmony(filename, content, mime)
    ElMessage.success(`已导出文件：${filename}`)
    return
  }
  const blob = new Blob([content], { type: mime })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success(`已下载：${filename}`)
}

const loadInstances = async () => {
  instancesLoading.value = true
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
    if (instances.value.length > 0 && !selectedInstanceId.value) {
      const qInst = route.query.instanceId ? String(route.query.instanceId) : ''
      const hit = qInst ? instances.value.find((i) => String(i.id) === qInst) : instances.value[0]
      selectedInstanceId.value = hit ? hit.id : instances.value[0].id
      await loadDatabasesForInstance(selectedInstanceId.value)
    }
  } catch (err: any) {
    bannerError.value = err?.message || '加载数据库实例列表失败'
  } finally {
    instancesLoading.value = false
  }
}

const loadDatabasesForInstance = async (instId: number | string) => {
  if (!instId) return
  databasesLoading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(instId))}/databases`)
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
  await loadDatabasesForInstance(selectedInstanceId.value)
  refreshActiveTab()
}

const handleDbChanged = () => {
  refreshActiveTab()
}

// ==================== Tab (a): 逻辑分片广播查询与金丝雀波次 ====================
const shardGroups = ref<any[]>([])
const shardGroupsLoading = ref(false)
const activeShardGroupId = ref<number | null>(null)
const shardModalVisible = ref(false)
const shardSaving = ref(false)

const activeShardGroup = computed(() =>
  shardGroups.value.find((g) => g.id === activeShardGroupId.value) || null
)

const shardGroupForm = reactive<{
  id: number | null
  groupCode: string
  title: string
  logicalTablePattern: string
  shardKeyColumn: string
  routingStrategy: string
  grayPct: number
  nodes: Array<{ shardId: string; instanceId: number | string; dbName: string; physicalTablePattern: string }>
}>({
  id: null,
  groupCode: '',
  title: '',
  logicalTablePattern: 'orders',
  shardKeyColumn: 'user_id',
  routingStrategy: 'HASH_MOD',
  grayPct: 50,
  nodes: []
})

const shardQueryForm = reactive({
  sql: 'SELECT status, COUNT(*) AS total_cnt FROM orders GROUP BY status ORDER BY total_cnt DESC LIMIT 50;',
  maxRowsPerShard: 200,
  maxTotalRows: 1000
})
const shardQueryLoading = ref(false)
const shardQueryResult = ref<any>(null)

const shardRolloutForm = reactive({
  ddlSql: "ALTER TABLE orders ADD COLUMN trace_tag VARCHAR(64) DEFAULT '';",
  dryRun: true
})
const shardRolloutLoading = ref(false)
const waveControlLoading = ref<'' | 'PAUSE' | 'RESUME' | 'ABORT'>('')
const shardRolloutResult = ref<any>(null)

const parseTopologyArray = (grp: any): any[] => {
  if (Array.isArray(grp?.shards)) return grp.shards
  try {
    const parsed = JSON.parse(grp?.shardTopologyJson || '[]')
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
}

const parseTopologyCount = (grp: any): number => parseTopologyArray(grp).length

const rolloutStatusTag = (status?: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'COMPLETED' || s === 'SUCCESS' || s === 'DONE') return 'success'
  if (s === 'PAUSED' || s === 'CANARY' || s === 'GRAY') return 'warning'
  if (s === 'ABORTED' || s === 'FAILED' || s === 'HALTED') return 'danger'
  return 'info'
}

const loadShardGroups = async () => {
  shardGroupsLoading.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/shards/groups', { silentError: true } as any)
    const list = Array.isArray(res?.data) ? res.data : (res?.data?.items || res?.data?.records || [])
    shardGroups.value = list
    if (list.length > 0 && !activeShardGroupId.value) {
      activeShardGroupId.value = list[0].id
    }
  } catch (err: any) {
    bannerError.value = err?.message || '加载逻辑分片组失败'
  } finally {
    shardGroupsLoading.value = false
  }
}

const selectShardGroup = (grp: any) => {
  activeShardGroupId.value = grp.id
  if (grp.logicalTablePattern) {
    shardQueryForm.sql = `SELECT * FROM ${grp.logicalTablePattern} LIMIT 50;`
    shardRolloutForm.ddlSql = `ALTER TABLE ${grp.logicalTablePattern} ADD COLUMN remark_ext VARCHAR(64) DEFAULT '';`
  }
}

const openNewShardGroupModal = () => {
  const defInst = selectedInstanceId.value || instances.value[0]?.id || ''
  const defDb = selectedDbName.value || 'app_db'
  shardGroupForm.id = null
  shardGroupForm.groupCode = 'orders_shard_grp'
  shardGroupForm.title = '订单核心逻辑分片组'
  shardGroupForm.logicalTablePattern = 'orders'
  shardGroupForm.shardKeyColumn = 'user_id'
  shardGroupForm.routingStrategy = 'HASH_MOD'
  shardGroupForm.grayPct = 50
  shardGroupForm.nodes = [
    { shardId: 'shard_00', instanceId: defInst, dbName: defDb, physicalTablePattern: 'orders_00' },
    { shardId: 'shard_01', instanceId: defInst, dbName: defDb, physicalTablePattern: 'orders_01' }
  ]
  shardModalVisible.value = true
}

const openEditShardGroupModal = (grp: any) => {
  const topo = parseTopologyArray(grp)
  let grayPct = 50
  try {
    const pol = JSON.parse(grp.canaryPolicyJson || '{}')
    if (pol.grayPct) grayPct = Number(pol.grayPct)
  } catch {}
  shardGroupForm.id = grp.id
  shardGroupForm.groupCode = grp.groupCode || ''
  shardGroupForm.title = grp.title || ''
  shardGroupForm.logicalTablePattern = grp.logicalTablePattern || 'orders'
  shardGroupForm.shardKeyColumn = grp.shardKeyColumn || 'id'
  shardGroupForm.routingStrategy = grp.routingStrategy || 'HASH_MOD'
  shardGroupForm.grayPct = grayPct
  shardGroupForm.nodes = topo.map((n: any, idx: number) => ({
    shardId: n.shardId || `shard_0${idx}`,
    instanceId: n.instanceId ?? selectedInstanceId.value,
    dbName: n.dbName || selectedDbName.value,
    physicalTablePattern: n.physicalTablePattern || n.physicalTable || `${grp.logicalTablePattern}_0${idx}`
  }))
  shardModalVisible.value = true
}

const addShardTopologyNode = () => {
  const idx = shardGroupForm.nodes.length
  shardGroupForm.nodes.push({
    shardId: `shard_${String(idx).padStart(2, '0')}`,
    instanceId: selectedInstanceId.value || instances.value[0]?.id || '',
    dbName: selectedDbName.value || '',
    physicalTablePattern: `${shardGroupForm.logicalTablePattern || 'tbl'}_${String(idx).padStart(2, '0')}`
  })
}

const removeShardTopologyNode = (index: number) => {
  shardGroupForm.nodes.splice(index, 1)
}

const saveShardGroupNow = async () => {
  if (!shardGroupForm.groupCode.trim() || !shardGroupForm.logicalTablePattern.trim()) {
    ElMessage.warning('请填写分片组编码与逻辑表名')
    return
  }
  if (shardGroupForm.nodes.length === 0) {
    ElMessage.warning('请至少添加一个物理分片节点')
    return
  }
  shardSaving.value = true
  try {
    const payload = {
      id: shardGroupForm.id || undefined,
      groupCode: shardGroupForm.groupCode.trim(),
      title: shardGroupForm.title.trim() || shardGroupForm.groupCode.trim(),
      logicalTablePattern: shardGroupForm.logicalTablePattern.trim(),
      shardKeyColumn: shardGroupForm.shardKeyColumn.trim(),
      routingStrategy: shardGroupForm.routingStrategy,
      shards: shardGroupForm.nodes,
      shardTopologyJson: JSON.stringify(shardGroupForm.nodes),
      canaryPolicyJson: JSON.stringify({ grayPct: shardGroupForm.grayPct, haltOnBlocker: true }),
      enabled: 1
    }
    const res: any = await request.post('/api/v1/omni-gov/shards/groups', payload)
    shardModalVisible.value = false
    ElMessage.success('逻辑分片组拓扑已保存')
    await loadShardGroups()
    if (res?.data?.id) activeShardGroupId.value = res.data.id
  } finally {
    shardSaving.value = false
  }
}

const deleteShardGroup = async (grp: any) => {
  try {
    await ElMessageBox.confirm(`确认删除逻辑分片组【${grp.title || grp.groupCode}】吗？`, '删除确认', {
      type: 'warning'
    })
    await request.delete(`/api/v1/omni-gov/shards/groups/${grp.id}`)
    ElMessage.success('已删除逻辑分片组')
    if (activeShardGroupId.value === grp.id) activeShardGroupId.value = null
    await loadShardGroups()
  } catch {}
}

const runShardBroadcastQuery = async () => {
  if (!activeShardGroupId.value || !shardQueryForm.sql.trim()) return
  shardQueryLoading.value = true
  try {
    const res: any = await request.post(
      `/api/v1/omni-gov/shards/groups/${activeShardGroupId.value}/query`,
      {
        sql: shardQueryForm.sql.trim(),
        maxRowsPerShard: shardQueryForm.maxRowsPerShard,
        maxTotalRows: shardQueryForm.maxTotalRows
      }
    )
    shardQueryResult.value = res?.data || {}
    ElMessage.success('跨分片并行广播查询执行完成')
  } finally {
    shardQueryLoading.value = false
  }
}

const shardQueryRows = computed<any[]>(() => {
  const r = shardQueryResult.value
  if (!r) return []
  return Array.isArray(r.rows) ? r.rows : (Array.isArray(r.mergedRows) ? r.mergedRows : [])
})

const shardDisplayColumns = computed<string[]>(() => {
  const r = shardQueryResult.value
  if (!r) return []
  const cols: string[] = Array.isArray(r.columns) && r.columns.length > 0
    ? r.columns
    : (shardQueryRows.value[0] ? Object.keys(shardQueryRows.value[0]) : [])
  return cols.filter((c) => c !== '_shard_id' && c !== 'shardId')
})

const shardHitSummaries = computed<any[]>(() => {
  const r = shardQueryResult.value
  return Array.isArray(r?.shardSummaries) ? r.shardSummaries : (Array.isArray(r?.shards) ? r.shards : [])
})

const currentRolloutWaveStatus = computed(() =>
  shardRolloutResult.value?.status || activeShardGroup.value?.lastRolloutStatus || 'IDLE'
)

const shardRolloutStages = computed<any[]>(() => {
  const r = shardRolloutResult.value
  if (Array.isArray(r?.stages)) return r.stages
  if (Array.isArray(r?.waves)) return r.waves
  return []
})

const triggerShardWaveRollout = async () => {
  if (!activeShardGroupId.value || !shardRolloutForm.ddlSql.trim()) return
  shardRolloutLoading.value = true
  try {
    const res: any = await request.post(
      `/api/v1/omni-gov/shards/groups/${activeShardGroupId.value}/rollout`,
      {
        ddlSql: shardRolloutForm.ddlSql.trim(),
        dryRun: shardRolloutForm.dryRun,
        assertionIds: []
      }
    )
    shardRolloutResult.value = res?.data || {}
    ElMessage.success(shardRolloutForm.dryRun ? '金丝雀波次预检演练已完成' : '金丝雀波次变更已推进')
    await loadShardGroups()
  } finally {
    shardRolloutLoading.value = false
  }
}

const controlShardWave = async (action: 'PAUSE' | 'RESUME' | 'ABORT') => {
  if (!activeShardGroupId.value) return
  waveControlLoading.value = action
  try {
    const res: any = await request.post(
      `/api/v1/omni-gov/shards/groups/${activeShardGroupId.value}/rollout/control`,
      { action }
    )
    shardRolloutResult.value = res?.data || { status: action }
    ElMessage.success(`波次控制指令已下发：${action}`)
    await loadShardGroups()
  } finally {
    waveControlLoading.value = ''
  }
}

// ==================== Tab (b): ASH 等待时间轴、假想索引与容量耗尽预测 ====================
const ASH_SVG_W = 760
const ASH_SVG_H = 210
const ASH_CATEGORIES = [
  { key: 'CPU', label: 'CPU 计算', color: '#10b981' },
  { key: 'IO', label: '磁盘 I/O', color: '#3b82f6' },
  { key: 'LOCK', label: '行锁/元数据锁', color: '#ef4444' },
  { key: 'NETWORK', label: '网络传输', color: '#f59e0b' },
  { key: 'COMMIT', label: '日志刷盘提交', color: '#8b5cf6' },
  { key: 'OTHER', label: '其他等待', color: '#94a3b8' }
] as const

const ashWindowMinutes = ref(60)
const ashLoading = ref(false)
const ashSampling = ref(false)
const ashTimelineRaw = ref<any>(null)

const loadAshTimeline = async () => {
  if (!selectedInstanceId.value) return
  ashLoading.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/ash/timeline', {
      params: {
        instanceId: selectedInstanceId.value,
        dbName: selectedDbName.value || undefined,
        minutes: ashWindowMinutes.value
      },
      silentError: true
    } as any)
    ashTimelineRaw.value = res?.data || {}
    await loadIndexExperiments()
  } finally {
    ashLoading.value = false
  }
}

const captureAshSampleNow = async () => {
  if (!selectedInstanceId.value) return
  ashSampling.value = true
  try {
    await request.post('/api/v1/omni-gov/ash/sample', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined
    })
    ElMessage.success('已完成一次实时活跃会话等待采样')
    await loadAshTimeline()
  } finally {
    ashSampling.value = false
  }
}

const ashBucketsRaw = computed<any[]>(() => {
  const d = ashTimelineRaw.value
  return Array.isArray(d?.buckets) ? d.buckets : (Array.isArray(d?.timeline) ? d.timeline : [])
})

const ashMaxTotal = computed(() => {
  let max = 4
  for (const b of ashBucketsRaw.value) {
    const counts = b.counts || b.categories || b
    const sum = ASH_CATEGORIES.reduce((acc, c) => acc + Number(counts[c.key] ?? counts[c.key.toLowerCase()] ?? 0), 0)
    if (sum > max) max = sum
  }
  return max
})

const ashYAxisTicks = computed(() => {
  const max = ashMaxTotal.value
  const plotTop = 18
  const plotBottom = ASH_SVG_H - 26
  const plotH = plotBottom - plotTop
  return [0, Math.round(max / 2), max].map((val) => ({
    val,
    y: Number((plotBottom - (val / max) * plotH).toFixed(1))
  }))
})

const ashSvgBuckets = computed(() => {
  const list = ashBucketsRaw.value
  if (list.length === 0) return []
  const max = ashMaxTotal.value
  const left = 52
  const right = ASH_SVG_W - 20
  const plotTop = 18
  const plotBottom = ASH_SVG_H - 26
  const plotH = plotBottom - plotTop
  const slotW = (right - left) / Math.max(1, list.length)
  const barW = Math.max(8, Math.min(36, slotW * 0.68))

  return list.map((b, idx) => {
    const label = String(b.bucket || b.timeLabel || b.sampledAt || `#${idx + 1}`)
    const shortLabel = label.length > 8 ? label.slice(-8) : label
    const counts = b.counts || b.categories || b
    let curY = plotBottom
    const segments: Array<{ category: string; count: number; y: number; height: number; color: string }> = []

    for (const cat of ASH_CATEGORIES) {
      const cnt = Number(counts[cat.key] ?? counts[cat.key.toLowerCase()] ?? 0)
      if (cnt <= 0) continue
      const h = Math.max(2, (cnt / max) * plotH)
      curY -= h
      segments.push({
        category: cat.label,
        count: cnt,
        y: Number(curY.toFixed(1)),
        height: Number(h.toFixed(1)),
        color: cat.color
      })
    }

    return {
      label,
      shortLabel,
      x: Number((left + idx * slotW + (slotW - barW) / 2).toFixed(1)),
      width: Number(barW.toFixed(1)),
      segments
    }
  })
})

const ashTopBlockers = computed<any[]>(() =>
  Array.isArray(ashTimelineRaw.value?.rootBlockers)
    ? ashTimelineRaw.value.rootBlockers
    : (Array.isArray(ashTimelineRaw.value?.topBlockers) ? ashTimelineRaw.value.topBlockers : [])
)

const ashTopFingerprints = computed<any[]>(() =>
  Array.isArray(ashTimelineRaw.value?.topSql)
    ? ashTimelineRaw.value.topSql
    : (Array.isArray(ashTimelineRaw.value?.topFingerprints) ? ashTimelineRaw.value.topFingerprints : [])
)

const whatIfForm = reactive({
  tableName: 'orders',
  indexName: 'idx_orders_status_created',
  columnsText: 'status, created_at',
  targetSql: "SELECT id, amount FROM orders WHERE status = 'PAID' ORDER BY created_at DESC LIMIT 50;"
})
const whatIfLoading = ref(false)
const invisibleCanaryLoading = ref(false)
const whatIfResult = ref<any>(null)
const indexExperiments = ref<any[]>([])

const loadIndexExperiments = async () => {
  if (!selectedInstanceId.value) return
  try {
    const res: any = await request.get('/api/v1/omni-gov/index-whatif/simulate', {
      params: { instanceId: selectedInstanceId.value },
      silentError: true
    } as any)
    indexExperiments.value = Array.isArray(res?.data) ? res.data : (res?.data?.items || [])
  } catch {
    indexExperiments.value = []
  }
}

const runHypotheticalIndexSim = async () => {
  if (!selectedInstanceId.value || !whatIfForm.tableName.trim()) return
  whatIfLoading.value = true
  try {
    const cols = whatIfForm.columnsText.split(',').map((s) => s.trim()).filter(Boolean)
    const res: any = await request.post('/api/v1/omni-gov/index-whatif/simulate', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || 'default',
      tableName: whatIfForm.tableName.trim(),
      indexName: whatIfForm.indexName.trim() || `idx_${whatIfForm.tableName.trim()}_sim`,
      columns: cols,
      targetSql: whatIfForm.targetSql.trim(),
      unique: false
    })
    whatIfResult.value = res?.data || {}
    ElMessage.success('假想索引执行计划收益评估完成')
    await loadIndexExperiments()
  } finally {
    whatIfLoading.value = false
  }
}

const runInvisibleIndexCanary = async (invisible: boolean) => {
  if (!selectedInstanceId.value || !whatIfForm.tableName.trim() || !whatIfForm.indexName.trim()) {
    ElMessage.warning('请填写表名与目标索引名称')
    return
  }
  invisibleCanaryLoading.value = true
  try {
    const res: any = await request.post('/api/v1/omni-gov/index-whatif/invisible-canary', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || 'default',
      tableName: whatIfForm.tableName.trim(),
      indexName: whatIfForm.indexName.trim(),
      invisible,
      apply: false
    })
    whatIfResult.value = { ...(whatIfResult.value || {}), ...(res?.data || {}) }
    ElMessage.success('已生成不可见索引安全灰度脚本')
  } finally {
    invisibleCanaryLoading.value = false
  }
}

const forecastForm = reactive({
  diskCapacityGb: 500,
  pointsText: '0:210, 7:228, 14:245, 21:264',
  indexesText: 'idx_orders_uid:user_id\nidx_orders_uid_created:user_id+created_at'
})
const forecastLoading = ref(false)
const forecastResult = ref<any>(null)

const redundantIndexes = computed<any[]>(() => {
  const r = forecastResult.value
  return Array.isArray(r?.redundantIndexes) ? r.redundantIndexes : []
})

const runStorageForecast = async () => {
  forecastLoading.value = true
  try {
    const daySizePoints = forecastForm.pointsText
      .split(',')
      .map((pair) => pair.trim().split(':').map((n) => Number(n.trim())))
      .filter((arr) => arr.length === 2 && Number.isFinite(arr[0]) && Number.isFinite(arr[1]))

    const indexes = forecastForm.indexesText
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter(Boolean)
      .map((line) => {
        const [idxName, colsPart] = line.split(':')
        return {
          tableName: whatIfForm.tableName || 'orders',
          indexName: (idxName || '').trim(),
          columns: (colsPart || '').split('+').map((c) => c.trim()).filter(Boolean),
          unique: false
        }
      })
      .filter((it) => it.indexName && it.columns.length > 0)

    const res: any = await request.post('/api/v1/omni-gov/storage/forecast-and-redundant', {
      instanceId: selectedInstanceId.value || undefined,
      dbName: selectedDbName.value || undefined,
      diskCapacityGb: forecastForm.diskCapacityGb,
      daySizePoints,
      indexes
    })
    forecastResult.value = res?.data?.forecast
      ? { ...res.data.forecast, redundantIndexes: res.data.redundantIndexes || [] }
      : (res?.data || {})
    ElMessage.success('容量耗尽预测与冗余索引体检已完成')
  } finally {
    forecastLoading.value = false
  }
}

// ==================== Tab (c): 全库 PII 探查与多角色脱敏同屏预演 ====================
const piiFindings = ref<any[]>([])
const piiFindingsLoading = ref(false)
const piiScanning = ref(false)
const piiBinding = ref(false)
const selectedPiiFindingIds = ref<number[]>([])

const loadPiiFindings = async () => {
  if (!selectedInstanceId.value) return
  piiFindingsLoading.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/pii-scan/findings', {
      params: {
        instanceId: selectedInstanceId.value,
        dbName: selectedDbName.value || undefined
      },
      silentError: true
    } as any)
    piiFindings.value = Array.isArray(res?.data) ? res.data : (res?.data?.items || res?.data?.findings || [])
  } finally {
    piiFindingsLoading.value = false
  }
}

const runPiiAutoScan = async () => {
  if (!selectedInstanceId.value) return
  piiScanning.value = true
  try {
    const res: any = await request.post('/api/v1/omni-gov/pii-scan/run', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value || undefined,
      sampleLimit: 50
    })
    const scanned = Array.isArray(res?.data) ? res.data : (res?.data?.findings || null)
    if (scanned) piiFindings.value = scanned
    else await loadPiiFindings()
    ElMessage.success('全库敏感字段自动探查完成（零明文样本落盘）')
  } finally {
    piiScanning.value = false
  }
}

const handlePiiSelectionChange = (rows: any[]) => {
  selectedPiiFindingIds.value = rows.map((r) => Number(r.id)).filter((id) => Number.isFinite(id))
}

const batchBindSelectedPiiRules = async () => {
  if (selectedPiiFindingIds.value.length === 0) return
  piiBinding.value = true
  try {
    await request.post('/api/v1/omni-gov/pii-scan/bind-rules', {
      findingIds: selectedPiiFindingIds.value
    })
    ElMessage.success(`已为 ${selectedPiiFindingIds.value.length} 个敏感字段批量创建并绑定动态脱敏策略`)
    selectedPiiFindingIds.value = []
    await loadPiiFindings()
  } finally {
    piiBinding.value = false
  }
}

const maskPreviewForm = reactive({
  roles: ['DEV', 'ANALYST'] as string[],
  sql: 'SELECT id, real_name, mobile_phone, id_card, email FROM users LIMIT 5;'
})
const maskPreviewLoading = ref(false)
const roleMaskComparisonCards = ref<Array<{
  roleCode: string
  ruleCount: number
  ruleTraces: string[]
  samplePreview: string
}>>([])

const runMultiRoleMaskPreview = async () => {
  if (!selectedInstanceId.value || !maskPreviewForm.sql.trim() || maskPreviewForm.roles.length === 0) {
    ElMessage.warning('请选择至少一个模拟角色并输入预演 SQL')
    return
  }
  maskPreviewLoading.value = true
  try {
    const results = await Promise.all(
      maskPreviewForm.roles.map(async (roleCode) => {
        const res: any = await request.post('/api/v1/omni-gov/mask-preview', {
          instanceId: selectedInstanceId.value,
          dbName: selectedDbName.value || undefined,
          sql: maskPreviewForm.sql.trim(),
          simulateRoleCode: roleCode
        })
        const d = res?.data || {}
        const traces: string[] = Array.isArray(d.ruleTraces)
          ? d.ruleTraces.map((t: any) => (typeof t === 'string' ? t : `${t.column || t.columnName}: ${t.maskType || t.ruleName}`))
          : (d.maskedColumns ? Object.entries(d.maskedColumns).map(([k, v]) => `${k} → ${v}`) : [])
        const previewData = d.rows || d.maskedRows || d.previewRows || d
        return {
          roleCode,
          ruleCount: traces.length || Number(d.hitRuleCount ?? 0),
          ruleTraces: traces,
          samplePreview: JSON.stringify(previewData, null, 2)
        }
      })
    )
    roleMaskComparisonCards.value = results
  } finally {
    maskPreviewLoading.value = false
  }
}

// ==================== Tab (d): 数据字典导出与统一日志闪回补偿 ====================
const dictExportFormat = ref<'HTML' | 'MARKDOWN'>('HTML')
const dictExportLoading = ref(false)
const dictExportContent = ref('')

const generateAndPreviewDictionary = async () => {
  if (!selectedInstanceId.value || !selectedDbName.value) {
    ElMessage.warning('请先在右上角选择实例与目标数据库')
    return
  }
  dictExportLoading.value = true
  try {
    const res: any = await request.post('/api/v1/omni-gov/data-dictionary/export', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      format: dictExportFormat.value
    })
    const d = res?.data
    dictExportContent.value =
      typeof d === 'string' ? d : String(d?.content || d?.html || d?.markdown || JSON.stringify(d, null, 2))
    ElMessage.success('全库数据字典已生成')
  } finally {
    dictExportLoading.value = false
  }
}

const downloadDictionaryFile = async () => {
  if (!dictExportContent.value) return
  const ext = dictExportFormat.value === 'HTML' ? 'html' : 'md'
  const mime = dictExportFormat.value === 'HTML' ? 'text/html;charset=utf-8;' : 'text/markdown;charset=utf-8;'
  await downloadTextArtifact(`${selectedDbName.value || 'database'}_dictionary.${ext}`, dictExportContent.value, mime)
}

const flashbackForm = reactive({
  sourceType: 'PG_LOGICAL' as 'PG_LOGICAL' | 'MYSQL_BINLOG',
  tableName: 'orders',
  pkColumnsText: 'id',
  rawPayload: '{"change":[{"kind":"delete","schema":"public","table":"orders","oldkeys":{"keynames":["id","status","amount"],"keyvalues":[1001,"PAID",299.0]}}]}'
})
const pgDecoding = ref(false)
const undoGenerating = ref(false)
const decodedFlashbackEvents = ref<any[]>([])
const flashbackUndoSql = ref('')

const decodePgLogicalLog = async () => {
  if (!flashbackForm.rawPayload.trim()) return
  pgDecoding.value = true
  try {
    const trimmed = flashbackForm.rawPayload.trim()
    const isJson = trimmed.startsWith('{') || trimmed.startsWith('[')
    const res: any = await request.post('/api/v1/omni-gov/flashback/decode-pg-logical', {
      format: isJson ? 'WAL2JSON' : 'PGOUTPUT_HEX',
      payload: trimmed,
      wal2json: isJson ? trimmed : undefined,
      hexPayload: !isJson ? trimmed : undefined,
      tableName: flashbackForm.tableName.trim() || undefined
    })
    const events = Array.isArray(res?.data) ? res.data : (res?.data?.events || res?.data?.rows || [])
    decodedFlashbackEvents.value = events
    ElMessage.success(`已解码 ${events.length} 条逻辑变更记录`)
  } finally {
    pgDecoding.value = false
  }
}

const generateFlashbackUndoSql = async () => {
  undoGenerating.value = true
  try {
    let events = decodedFlashbackEvents.value
    if (events.length === 0 && flashbackForm.rawPayload.trim()) {
      try {
        const parsed = JSON.parse(flashbackForm.rawPayload.trim())
        events = Array.isArray(parsed) ? parsed : (Array.isArray(parsed.change) ? parsed.change : [parsed])
      } catch {
        events = []
      }
    }
    const pkColumns = flashbackForm.pkColumnsText.split(',').map((s) => s.trim()).filter(Boolean)
    const res: any = await request.post('/api/v1/omni-gov/flashback/generate-undo', {
      sourceType: flashbackForm.sourceType,
      dialect: flashbackForm.sourceType === 'PG_LOGICAL' ? 'postgresql' : 'mysql',
      tableName: flashbackForm.tableName.trim() || 'orders',
      pkColumns,
      events,
      payload: flashbackForm.rawPayload.trim()
    })
    const d = res?.data
    flashbackUndoSql.value =
      typeof d === 'string'
        ? d
        : Array.isArray(d?.undoStatements)
          ? d.undoStatements.join('\n')
          : String(d?.undoSql || d?.sql || '')
    ElMessage.success('已生成逆向闪回补偿 SQL')
  } finally {
    undoGenerating.value = false
  }
}

const prefillUndoToRecoveryTicket = () => {
  if (!flashbackUndoSql.value.trim()) return
  setTicketPrefill({
    instanceId: selectedInstanceId.value || '',
    dbName: selectedDbName.value || '',
    type: 'DML_CHANGE',
    reason: `应急闪回数据恢复 (${flashbackForm.sourceType} · 表 ${flashbackForm.tableName})`,
    sqlText: flashbackUndoSql.value
  })
  router.push('/ticket-create')
}

// ==================== Tab (e): 动态过滤 / 只读 GraphQL 与 HMAC Webhook ====================
const dataApiDebugMode = ref<'DYNAMIC' | 'GRAPHQL'>('DYNAMIC')
const dataApiInvoking = ref(false)
const dataApiDebugOutput = ref('')
const dataApiDebugForm = reactive({
  scopeToken: '',
  slug: 'orders-by-status',
  dynamicSpecJson: JSON.stringify(
    {
      selectFields: ['id', 'order_no', 'status', 'amount'],
      filters: [{ field: 'status', op: 'eq', value: 'PAID' }],
      orderBy: 'id DESC',
      limit: 20,
      offset: 0
    },
    null,
    2
  ),
  graphqlQuery: 'query {\n  orders_by_status(where: { status: "PAID" }, limit: 20) {\n    id\n    order_no\n    amount\n  }\n}'
})

const invokeDynamicDataApi = async () => {
  if (!dataApiDebugForm.slug.trim()) {
    ElMessage.warning('请输入已发布接口的 Slug 标识')
    return
  }
  let spec: Record<string, any> = {}
  try {
    spec = JSON.parse(dataApiDebugForm.dynamicSpecJson || '{}')
  } catch {
    ElMessage.warning('动态过滤 JSON 格式有误，请检查括号与引号')
    return
  }
  dataApiInvoking.value = true
  try {
    const res: any = await request.post(
      `/api/v1/omni-gov/data-apis/${encodeURIComponent(dataApiDebugForm.slug.trim())}/query`,
      { ...spec, scopeToken: dataApiDebugForm.scopeToken || undefined },
      {
        headers: dataApiDebugForm.scopeToken
          ? { 'X-Pacer-Api-Token': dataApiDebugForm.scopeToken.trim() }
          : undefined
      }
    )
    dataApiDebugOutput.value = JSON.stringify(res?.data ?? res, null, 2)
  } finally {
    dataApiInvoking.value = false
  }
}

const invokeGraphqlDataApi = async () => {
  if (!dataApiDebugForm.graphqlQuery.trim()) return
  dataApiInvoking.value = true
  try {
    const res: any = await request.post(
      '/api/v1/omni-gov/data-apis/graphql',
      {
        query: dataApiDebugForm.graphqlQuery.trim(),
        graphqlQuery: dataApiDebugForm.graphqlQuery.trim(),
        variables: {},
        scopeToken: dataApiDebugForm.scopeToken || undefined
      },
      {
        headers: dataApiDebugForm.scopeToken
          ? { 'X-Pacer-Api-Token': dataApiDebugForm.scopeToken.trim() }
          : undefined
      }
    )
    dataApiDebugOutput.value = JSON.stringify(res?.data ?? res, null, 2)
  } finally {
    dataApiInvoking.value = false
  }
}

const webhooks = ref<any[]>([])
const webhooksLoading = ref(false)
const webhookModalVisible = ref(false)
const webhookSaving = ref(false)
const webhookForm = reactive({
  id: null as number | null,
  webhookCode: '',
  title: '',
  targetUrl: '',
  topics: ['ticket.executed', 'quality.failed', 'pii.found'] as string[],
  hmacSecret: '',
  retryMax: 3
})

const loadWebhooks = async () => {
  webhooksLoading.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/webhooks', { silentError: true } as any)
    webhooks.value = Array.isArray(res?.data) ? res.data : (res?.data?.items || [])
  } finally {
    webhooksLoading.value = false
  }
}

const openWebhookModal = () => {
  webhookForm.id = null
  webhookForm.webhookCode = `hook_${Date.now().toString(36)}`
  webhookForm.title = '核心数据库治理事件推送'
  webhookForm.targetUrl = 'https://hooks.example.com/pacer/events'
  webhookForm.topics = ['ticket.executed', 'quality.failed', 'pii.found', 'shard.rollout']
  webhookForm.hmacSecret = ''
  webhookForm.retryMax = 3
  webhookModalVisible.value = true
}

const saveWebhookNow = async () => {
  if (!webhookForm.targetUrl.trim() || !webhookForm.title.trim()) {
    ElMessage.warning('请填写订阅标题与 HTTPS 回调地址')
    return
  }
  webhookSaving.value = true
  try {
    await request.post('/api/v1/omni-gov/webhooks', {
      id: webhookForm.id || undefined,
      webhookCode: webhookForm.webhookCode.trim() || `hook_${Date.now()}`,
      title: webhookForm.title.trim(),
      targetUrl: webhookForm.targetUrl.trim(),
      eventTopics: webhookForm.topics.join(','),
      hmacSecret: webhookForm.hmacSecret || undefined,
      retryMax: webhookForm.retryMax,
      enabled: 1
    })
    webhookModalVisible.value = false
    ElMessage.success('事件推送订阅已保存')
    await loadWebhooks()
  } finally {
    webhookSaving.value = false
  }
}

const testWebhookNow = async (row: any) => {
  await request.post(`/api/v1/omni-gov/webhooks/${row.id}/test`, {})
  ElMessage.success('签名测试事件已发送')
  await loadWebhooks()
}

const replayWebhookDeadLetter = async (row: any) => {
  await request.post(`/api/v1/omni-gov/webhooks/${row.id}/replay-dead-letter`, {})
  ElMessage.success('死信报文已重新签名并重放投递')
  await loadWebhooks()
}

const deleteWebhookItem = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认删除事件订阅【${row.title}】吗？`, '删除订阅', { type: 'warning' })
    await request.delete(`/api/v1/omni-gov/webhooks/${row.id}`)
    ElMessage.success('已删除事件订阅')
    await loadWebhooks()
  } catch {}
}

// ==================== Tab (f): 事务回滚 SQL 单元测试与 CI SARIF / JUnit ====================
const activeTestSuiteName = ref('default_suite')
const sqlUnitTests = ref<any[]>([])
const sqlTestsLoading = ref(false)
const sqlSuiteRunning = ref(false)
const suiteRunSummary = ref<{ passed: number; failed: number } | null>(null)

const sqlTestModalVisible = ref(false)
const sqlTestSaving = ref(false)
const sqlTestForm = reactive({
  suiteName: 'default_suite',
  caseName: '',
  setupSql: '',
  actSql: 'SELECT COUNT(*) FROM orders WHERE amount < 0;',
  assertionMode: 'EXPECTED_SCALAR',
  expectedJson: '0'
})

const sarifForm = reactive({
  dbType: 'mysql',
  sourceUri: 'db/migrations/V2027_01__schema_change.sql',
  sql: "SELECT * FROM orders;\nUPDATE orders SET status = 'CLOSED';"
})
const sarifExporting = ref(false)
const junitExporting = ref(false)
const ciReportPreview = ref('')

const loadSqlUnitTests = async () => {
  sqlTestsLoading.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/sql-tests', {
      params: {
        instanceId: selectedInstanceId.value || undefined,
        suiteName: activeTestSuiteName.value.trim() || undefined
      },
      silentError: true
    } as any)
    sqlUnitTests.value = Array.isArray(res?.data) ? res.data : (res?.data?.items || res?.data?.cases || [])
  } finally {
    sqlTestsLoading.value = false
  }
}

const openNewSqlTestModal = () => {
  sqlTestForm.suiteName = activeTestSuiteName.value.trim() || 'default_suite'
  sqlTestForm.caseName = ''
  sqlTestForm.setupSql = ''
  sqlTestForm.actSql = 'SELECT COUNT(*) FROM orders WHERE amount < 0;'
  sqlTestForm.assertionMode = 'EXPECTED_SCALAR'
  sqlTestForm.expectedJson = '0'
  sqlTestModalVisible.value = true
}

const saveSqlUnitTestNow = async () => {
  if (!selectedInstanceId.value || !selectedDbName.value) {
    ElMessage.warning('请先在顶部选择执行单测的目标实例与数据库')
    return
  }
  if (!sqlTestForm.caseName.trim() || !sqlTestForm.actSql.trim()) {
    ElMessage.warning('请填写用例名称与验证 SQL')
    return
  }
  sqlTestSaving.value = true
  try {
    await request.post('/api/v1/omni-gov/sql-tests', {
      suiteName: sqlTestForm.suiteName.trim() || 'default_suite',
      caseName: sqlTestForm.caseName.trim(),
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      setupSql: sqlTestForm.setupSql,
      actSql: sqlTestForm.actSql.trim(),
      assertionMode: sqlTestForm.assertionMode,
      expectedJson: sqlTestForm.expectedJson.trim()
    })
    sqlTestModalVisible.value = false
    activeTestSuiteName.value = sqlTestForm.suiteName.trim() || 'default_suite'
    ElMessage.success('事务回滚 SQL 单测用例已保存')
    await loadSqlUnitTests()
  } finally {
    sqlTestSaving.value = false
  }
}

const runSqlTestSuiteNow = async () => {
  if (!selectedInstanceId.value) return
  sqlSuiteRunning.value = true
  try {
    const res: any = await request.post('/api/v1/omni-gov/sql-tests/run', {
      suiteName: activeTestSuiteName.value.trim() || 'default_suite',
      instanceId: selectedInstanceId.value
    })
    const d = res?.data || {}
    suiteRunSummary.value = {
      passed: Number(d.passed ?? d.passedCount ?? 0),
      failed: Number(d.failed ?? d.failedCount ?? 0)
    }
    ElMessage.success(`单测套件运行完成（全部事务已自动安全回滚）：通过 ${suiteRunSummary.value.passed}，失败 ${suiteRunSummary.value.failed}`)
    await loadSqlUnitTests()
  } finally {
    sqlSuiteRunning.value = false
  }
}

const generateAndExportSarif = async () => {
  if (!sarifForm.sql.trim()) {
    ElMessage.warning('请输入需要扫描导出 SARIF 2.1.0 报告的 SQL 脚本')
    return
  }
  sarifExporting.value = true
  try {
    const res: any = await request.post('/api/v1/omni-gov/ci/lint-sarif', {
      sql: sarifForm.sql.trim(),
      dbType: sarifForm.dbType,
      sourceUri: sarifForm.sourceUri.trim() || 'migration.sql'
    })
    const payload = typeof res?.data === 'string' ? res.data : JSON.stringify(res?.data ?? {}, null, 2)
    ciReportPreview.value = payload
    await downloadTextArtifact('pacer-sql-audit.sarif.json', payload, 'application/sarif+json;charset=utf-8;')
  } finally {
    sarifExporting.value = false
  }
}

const exportJunitXmlReport = async () => {
  junitExporting.value = true
  try {
    const res: any = await request.get('/api/v1/omni-gov/ci/junit-xml', {
      params: {
        suiteName: activeTestSuiteName.value.trim() || 'default_suite',
        instanceId: selectedInstanceId.value || undefined
      }
    })
    const xml =
      typeof res?.data === 'string'
        ? res.data
        : String(res?.data?.xml || res?.data?.junitXml || (res ?? ''))
    ciReportPreview.value = xml
    await downloadTextArtifact(`${activeTestSuiteName.value || 'sql-tests'}.junit.xml`, xml, 'application/xml;charset=utf-8;')
  } finally {
    junitExporting.value = false
  }
}

// ==================== 页签切换与刷新协调 ====================
const refreshActiveTab = () => {
  clearBannerError()
  if (activeTab.value === 'shards') void loadShardGroups()
  else if (activeTab.value === 'ash') void loadAshTimeline()
  else if (activeTab.value === 'pii') void loadPiiFindings()
  else if (activeTab.value === 'api-webhook') void loadWebhooks()
  else if (activeTab.value === 'sql-ci') void loadSqlUnitTests()
}

const handleTabChange = () => {
  refreshActiveTab()
}

onMounted(async () => {
  const qTab = String(route.query.tab || '')
  if (['shards', 'ash', 'pii', 'dict-flashback', 'api-webhook', 'sql-ci'].includes(qTab)) {
    activeTab.value = qTab as any
  }
  await loadInstances()
  refreshActiveTab()
})
</script>

<style scoped>
.omni-hub-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-inline-size: 0;
}

.hub-hero {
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

.hub-hero-left {
  flex: 1 1 420px;
  min-inline-size: 0;
}

.hub-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.hub-title {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--c-text);
}

.hub-subtitle {
  margin: 6px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--c-text-3);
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

.shard-group-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-block-size: 460px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}

.shard-group-item {
  padding: 10px 12px;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  cursor: pointer;
  background: var(--c-surface);
  transition: border-color 0.15s ease, background 0.15s ease;
}

.shard-group-item:hover,
.shard-group-item.active {
  border-color: var(--c-accent);
  background: rgba(37, 99, 235, 0.04);
}

.sg-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.sg-title {
  font-weight: 600;
  font-size: 13.5px;
  color: var(--c-text);
}

.sg-meta {
  margin-top: 4px;
  font-size: 12px;
  color: var(--c-text-2);
}

.sg-actions {
  margin-top: 6px;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.mono-textarea :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12.5px;
}

.result-block {
  margin-top: 12px;
}

.metric-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.scroll-table-region {
  overflow-x: auto;
  overscroll-behavior: contain;
}

.wave-control-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--c-border);
}

.wave-status-badges {
  display: flex;
  align-items: center;
  gap: 6px;
}

.wave-stage-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 10px;
  margin-top: 10px;
}

.wave-stage-card {
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-muted-bg);
}

.ws-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 4px;
  font-size: 12.5px;
}

.ws-msg {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--c-text-2);
}

.ash-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--c-text-2);
}

.ash-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.ash-dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 2px;
}

.svg-chart-wrap {
  overflow-x: auto;
  border: 1px solid var(--c-border);
  border-radius: 8px;
  background: var(--c-muted-bg);
  padding: 8px;
}

.block-svg {
  display: block;
  width: 100%;
  min-width: 560px;
  height: auto;
}

.sub-section-title {
  font-size: 12.5px;
  font-weight: 600;
  margin-bottom: 6px;
  color: var(--c-text-2);
}

.whatif-summary-box,
.forecast-kpi-box {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.forecast-big-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}

.days-to-full-num {
  font-size: 22px;
  font-weight: 700;
  color: var(--c-success);
}

.days-to-full-num.danger {
  color: var(--c-danger);
}

.redundant-idx-pill {
  padding: 8px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  margin-bottom: 6px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.role-sandbox-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 10px;
  margin-top: 10px;
}

.role-sandbox-card {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px;
  background: var(--c-muted-bg);
  min-inline-size: 0;
}

.rs-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 12.5px;
}

.rs-traces {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 6px;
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
  max-block-size: 220px;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.code-preview.compact {
  max-block-size: 165px;
}

.code-preview.tall {
  max-block-size: 380px;
}

.dict-preview-frame-wrap {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  overflow: clip;
  background: #fff;
}

.dict-preview-iframe {
  display: block;
  width: 100%;
  height: 380px;
  border: 0;
}

.mono-inline {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 11.5px;
  color: var(--c-text-2);
}

.muted-sub {
  font-size: 12px;
  color: var(--c-text-3);
}
</style>
