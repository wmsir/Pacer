<template>
  <div class="notebook-workspace page-container">
    <!-- 顶部横幅 -->
    <header class="ws-hero">
      <div>
        <div class="ws-title-row">
          <h2 class="ws-title">交互式 SQL 笔记本 · 运营零 SQL 卡片 · 定时脱敏报表</h2>
          <el-tag size="small" type="primary" effect="plain">协作分析与自助运营</el-tag>
        </div>
        <p class="ws-subtitle">
          集多实例 SQL 分析笔记本、业务/客服零 SQL 安全操作卡片与定时加密脱敏推送报表于一体，全链路执行只读防越权、动态脱敏与受控审批保护。
        </p>
      </div>
      <div class="ws-hero-actions">
        <el-button size="small" plain @click="refreshActiveTab">刷新当前页签</el-button>
      </div>
    </header>

    <el-tabs v-model="activeTab" type="border-card" class="ws-tabs" @tab-change="handleTabChange">
      <!-- ==================== Tab 1: 交互式 SQL 笔记本 ==================== -->
      <el-tab-pane label="交互式 SQL 笔记本" name="notebooks">
        <div class="nb-split">
          <!-- 左：笔记本目录 -->
          <aside class="nb-sidebar" v-loading="nbLoading">
            <div class="nb-side-head">
              <strong>笔记本目录 ({{ notebooks.length }})</strong>
              <el-button size="small" type="primary" @click="createNewNotebook">+ 新建</el-button>
            </div>
            <el-input
              v-model="nbSearch"
              size="small"
              clearable
              placeholder="筛选标题或标签..."
              style="margin-bottom: 8px;"
            />
            <div class="nb-list">
              <div
                v-for="doc in filteredNotebooks"
                :key="doc.id"
                class="nb-item"
                :class="{ 'is-active': activeNotebookId === doc.id }"
                @click="selectNotebook(doc)"
              >
                <div class="nb-item-title">{{ doc.title }}</div>
                <div class="nb-item-meta">
                  <el-tag size="small" :type="Number(doc.sharedFlag) === 1 ? 'success' : 'info'" effect="plain">
                    {{ Number(doc.sharedFlag) === 1 ? '团队共享' : '个人草稿' }}
                  </el-tag>
                  <span>{{ doc.createdByName || '-' }}</span>
                </div>
              </div>
              <el-empty v-if="filteredNotebooks.length === 0" description="暂无已保存笔记本" :image-size="48" />
            </div>
          </aside>

          <!-- 右：多 Cell 协作画布 -->
          <section class="nb-canvas">
            <div class="nb-toolbar">
              <div class="nb-meta-inputs">
                <el-input v-model="editorDoc.title" placeholder="输入笔记本标题..." style="width: 260px;" size="small" />
                <el-input v-model="editorDoc.tags" placeholder="标签（逗号分隔）" style="width: 160px;" size="small" />
                <el-checkbox v-model="editorDoc.shared" size="small">团队共享可见</el-checkbox>
              </div>
              <div class="nb-toolbar-btns">
                <el-button size="small" plain @click="addCell('MARKDOWN')">+ Markdown 块</el-button>
                <el-button size="small" type="primary" plain @click="addCell('SQL')">+ SQL 分析块</el-button>
                <el-button size="small" type="success" plain :loading="runningAllCells" @click="runAllSqlCells">
                  顺序运行全链
                </el-button>
                <el-button size="small" type="primary" :loading="savingNotebook" @click="saveNotebook">
                  保存笔记本
                </el-button>
                <el-button size="small" plain @click="exportNotebookHtml">
                  导出离线 HTML 报告
                </el-button>
              </div>
            </div>

            <el-input
              v-model="editorDoc.description"
              size="small"
              placeholder="输入本次数据分析背景或排查目标摘要..."
              style="margin-bottom: 12px;"
            />

            <!-- Cell 列表 -->
            <div class="nb-cells">
              <div v-for="(cell, idx) in editorDoc.cells" :key="cell.id" class="nb-cell-card">
                <div class="nb-cell-head">
                  <div class="nb-cell-head-left">
                    <el-tag size="small" :type="cell.type === 'SQL' ? 'primary' : 'info'" effect="dark">
                      {{ cell.type === 'SQL' ? `$${cell.alias}` : `MD #${idx + 1}` }}
                    </el-tag>
                    <el-input v-model="cell.title" size="small" style="width: 200px;" placeholder="分析块标题" />
                    <template v-if="cell.type === 'SQL'">
                      <el-select v-model="cell.instanceId" size="small" filterable placeholder="选择实例" style="width: 175px;">
                        <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
                      </el-select>
                      <el-input v-model="cell.dbName" size="small" placeholder="数据库名" style="width: 125px;" />
                    </template>
                    <el-tag v-if="cell.pinnedSnapshot" size="small" type="warning" effect="light">已固化快照</el-tag>
                  </div>
                  <div class="nb-cell-head-right">
                    <el-button
                      v-if="cell.type === 'SQL'"
                      size="small"
                      type="primary"
                      :loading="runningCellId === cell.id"
                      @click="executeSingleCell(cell)"
                    >
                      运行块
                    </el-button>
                    <el-button
                      v-if="cell.type === 'SQL' && cell.result"
                      size="small"
                      :type="cell.pinnedSnapshot ? 'warning' : 'default'"
                      plain
                      @click="togglePinSnapshot(cell)"
                    >
                      {{ cell.pinnedSnapshot ? '取消固化' : '固化快照' }}
                    </el-button>
                    <el-button size="small" link :disabled="idx === 0" @click="moveCell(idx, -1)">上移</el-button>
                    <el-button size="small" link :disabled="idx === editorDoc.cells.length - 1" @click="moveCell(idx, 1)">下移</el-button>
                    <el-button size="small" link type="danger" :disabled="editorDoc.cells.length <= 1" @click="removeCell(idx)">删除</el-button>
                  </div>
                </div>

                <!-- Markdown 叙事块 -->
                <div v-if="cell.type === 'MARKDOWN'" class="md-editor-row">
                  <el-input
                    v-model="cell.content"
                    type="textarea"
                    :rows="3"
                    placeholder="输入分析背景、排查结论或指标口径说明（支持标题/列表/要点排版）..."
                  />
                </div>

                <!-- SQL 分析块 -->
                <div v-else>
                  <div v-if="getUpstreamAliases(idx).length > 0" class="upstream-ref-bar">
                    <span class="muted-sub">可引用上游结果集：</span>
                    <el-tag
                      v-for="up in getUpstreamAliases(idx)"
                      :key="up"
                      size="small"
                      class="ref-chip"
                      effect="plain"
                      @click="insertCellRef(cell, up)"
                    >
                      ${{ up }}
                    </el-tag>
                    <el-tag
                      v-if="getCellRefs(cell.content).length > 0"
                      size="small"
                      :type="isCrossInstanceFederatedCell(cell, idx) ? 'success' : 'primary'"
                      effect="light"
                    >
                      {{ isCrossInstanceFederatedCell(cell, idx) ? '跨实例 $cell_N 联邦引擎 · 上限 50,000 行' : '$cell_N 链式物化 · 上限 50,000 行' }}
                    </el-tag>
                    <span v-if="getCellRefs(cell.content).length > 0" class="muted-sub" style="margin-left: auto;">
                      已引用：{{ getCellRefs(cell.content).map((r) => `$${r}`).join(', ') }}
                    </span>
                  </div>

                  <el-input
                    v-model="cell.content"
                    type="textarea"
                    :rows="4"
                    class="sql-textarea"
                    placeholder="输入只读 SELECT 语句，可直接引用上游分析块结果，例如：SELECT status, COUNT(*) AS cnt FROM $cell_1 GROUP BY status"
                  />

                  <!-- 结果表格 + 内联 SVG 图表展示 -->
                  <div v-if="cell.result" class="cell-result-box">
                    <el-alert
                      v-if="cell.result.errorMessage"
                      type="error"
                      :title="cell.result.errorMessage"
                      :closable="false"
                      show-icon
                    />
                    <template v-else>
                      <div class="cell-result-bar">
                        <span class="muted-sub">
                          返回 <b>{{ cell.result.rows.length }}</b> 行 · 耗时 <b>{{ cell.result.durationMs ?? 0 }}ms</b>
                          <el-tag
                            v-if="(cell.result as any).federatedEngine"
                            size="small"
                            type="success"
                            effect="plain"
                            style="margin-left: 6px;"
                          >
                            跨实例联邦物化（上限 {{ Number((cell.result as any).maxFederatedRows || 50000).toLocaleString() }} 行）
                          </el-tag>
                        </span>
                        <div class="chart-controls">
                          <el-radio-group v-model="cell.chartType" size="small">
                            <el-radio-button value="table">数据表</el-radio-button>
                            <el-radio-button value="bar">柱状图</el-radio-button>
                            <el-radio-button value="line">折线图</el-radio-button>
                            <el-radio-button value="pie">饼图</el-radio-button>
                          </el-radio-group>
                          <template v-if="cell.chartType && cell.chartType !== 'table'">
                            <el-select v-model="cell.chartLabelCol" size="small" style="width: 120px;" placeholder="维度列">
                              <el-option v-for="col in cell.result.columns" :key="`lbl-${col}`" :label="col" :value="col" />
                            </el-select>
                            <el-select v-model="cell.chartValueCol" size="small" style="width: 120px;" placeholder="指标列">
                              <el-option v-for="col in cell.result.columns" :key="`val-${col}`" :label="col" :value="col" />
                            </el-select>
                          </template>
                        </div>
                      </div>

                      <!-- 内联 SVG 柱状 / 折线 / 饼图 -->
                      <div v-if="cell.chartType && cell.chartType !== 'table'" class="svg-chart-box">
                        <svg
                          :viewBox="`0 0 ${getCellChart(cell).width} ${getCellChart(cell).height}`"
                          width="100%"
                          :height="getCellChart(cell).height"
                          role="img"
                          aria-label="分析结果可视化图表"
                        >
                          <template v-if="cell.chartType === 'pie'">
                            <path
                              v-for="(pt, pIdx) in getCellChart(cell).points"
                              :key="`pie-${pIdx}`"
                              :d="pt.arcPath"
                              :fill="pt.color"
                              stroke="#ffffff"
                              stroke-width="1.5"
                            >
                              <title>{{ pt.label }}: {{ pt.value }} ({{ pt.pct }}%)</title>
                            </path>
                            <g
                              v-for="(pt, pIdx) in getCellChart(cell).points.slice(0, 10)"
                              :key="`leg-${pIdx}`"
                              :transform="`translate(${Math.round(getCellChart(cell).width * 0.62)}, ${24 + pIdx * 20})`"
                            >
                              <rect width="10" height="10" rx="2" :fill="pt.color" />
                              <text x="16" y="9" font-size="11" fill="var(--c-text-2)">{{ pt.label.slice(0, 16) }} ({{ pt.pct }}%)</text>
                            </g>
                          </template>
                          <template v-else-if="cell.chartType === 'bar'">
                            <line x1="40" :y1="getCellChart(cell).height - 34" :x2="getCellChart(cell).width - 14" :y2="getCellChart(cell).height - 34" stroke="#cbd5e1" />
                            <g v-for="(pt, pIdx) in getCellChart(cell).points" :key="`bar-${pIdx}`">
                              <rect :x="pt.x" :y="pt.y" :width="pt.width" :height="pt.height" rx="3" :fill="pt.color">
                                <title>{{ pt.label }}: {{ pt.value }}</title>
                              </rect>
                              <text :x="pt.x + pt.width / 2" :y="getCellChart(cell).height - 14" text-anchor="middle" font-size="10" fill="var(--c-text-3)">
                                {{ pt.label.slice(0, 10) }}
                              </text>
                            </g>
                          </template>
                          <template v-else>
                            <line x1="40" :y1="getCellChart(cell).height - 34" :x2="getCellChart(cell).width - 14" :y2="getCellChart(cell).height - 34" stroke="#cbd5e1" />
                            <path :d="getCellChart(cell).areaPath" fill="rgba(37,99,235,0.12)" />
                            <path :d="getCellChart(cell).linePath" fill="none" stroke="#2563eb" stroke-width="2.2" />
                            <g v-for="(pt, pIdx) in getCellChart(cell).points" :key="`ln-${pIdx}`">
                              <circle :cx="pt.x" :cy="pt.y" r="3.6" fill="#2563eb">
                                <title>{{ pt.label }}: {{ pt.value }}</title>
                              </circle>
                              <text :x="pt.x" :y="getCellChart(cell).height - 14" text-anchor="middle" font-size="10" fill="var(--c-text-3)">
                                {{ pt.label.slice(0, 10) }}
                              </text>
                            </g>
                          </template>
                        </svg>
                      </div>

                      <el-table :data="cell.result.rows.slice(0, 100)" size="small" border stripe max-height="240">
                        <el-table-column
                          v-for="col in cell.result.columns"
                          :key="col"
                          :prop="col"
                          :label="col"
                          min-width="115"
                          show-overflow-tooltip
                        />
                      </el-table>
                    </template>
                  </div>
                </div>
              </div>
            </div>
          </section>
        </div>
      </el-tab-pane>

      <!-- ==================== Tab 2: 运营零 SQL 操作卡片 ==================== -->
      <el-tab-pane label="运营零 SQL 操作卡片" name="action-cards">
        <div class="panel-header-row">
          <div>
            <strong>业务 / 客服零 SQL 自助操作卡片与 DBA 卡片配置器</strong>
            <div class="panel-sub">
              业务与客服人员无需接触数据库与 SQL，直接填写受校验参数表单完成脱敏点查或受审批单行订正提单；参数严格采用预编译绑定，杜绝注入风险。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-radio-group v-model="cardMode" size="small">
              <el-radio-button value="OPS_RUN">业务 / 客服执行台</el-radio-button>
              <el-radio-button value="DBA_CONFIG">DBA 卡片配置器</el-radio-button>
            </el-radio-group>
            <el-button size="small" :loading="cardsLoading" @click="loadActionCards">刷新卡片</el-button>
            <el-button v-if="cardMode === 'DBA_CONFIG'" size="small" type="primary" @click="openCardDialog()">
              + 新建零 SQL 卡片
            </el-button>
          </div>
        </div>

        <!-- 业务/客服视角：卡片墙 + 参数执行面板 -->
        <div v-if="cardMode === 'OPS_RUN'" v-loading="cardsLoading">
          <div class="filter-bar">
            <el-input v-model="cardKeyword" size="small" clearable placeholder="搜索业务场景、卡片名称或编号..." style="width: 260px;" />
            <el-radio-group v-model="cardKindFilter" size="small">
              <el-radio-button value="ALL">全部</el-radio-button>
              <el-radio-button value="READ_LOOKUP">只读脱敏点查</el-radio-button>
              <el-radio-button value="APPROVED_PATCH">受审批订正提单</el-radio-button>
            </el-radio-group>
          </div>

          <div class="cards-grid">
            <div
              v-for="card in filteredCards"
              :key="card.id"
              class="ops-card-tile"
              :class="{ 'is-selected': activeCard?.id === card.id }"
              @click="selectActionCard(card)"
            >
              <div class="tile-head">
                <el-tag size="small" :type="card.actionKind === 'APPROVED_PATCH' ? 'warning' : 'success'" effect="dark">
                  {{ card.actionKind === 'APPROVED_PATCH' ? '单行订正提单' : '只读脱敏点查' }}
                </el-tag>
                <span class="muted-sub">{{ card.category || '通用运营' }}</span>
                <span class="muted-sub" style="margin-left: auto;">已用 {{ card.runCount ?? 0 }} 次</span>
              </div>
              <div class="tile-title">{{ card.title }}</div>
              <div class="tile-desc">{{ card.description || '点击填写参数表单立即安全执行' }}</div>
              <div class="tile-foot">
                <code>{{ card.cardCode }}</code>
                <span>{{ getInstanceName(card.instanceId) }} / {{ card.dbName }}</span>
              </div>
            </div>
          </div>
          <el-empty v-if="filteredCards.length === 0" description="暂无可用运营操作卡片" :image-size="60" />

          <!-- 选中卡片的参数化执行表单 -->
          <el-card v-if="activeCard" shadow="never" style="margin-top: 14px;">
            <template #header>
              <div class="panel-header-row" style="margin-bottom: 0;">
                <div>
                  <strong>{{ activeCard.title }}</strong>
                  <el-tag size="small" :type="activeCard.actionKind === 'APPROVED_PATCH' ? 'warning' : 'success'" style="margin-left: 8px;">
                    {{ activeCard.actionKind === 'APPROVED_PATCH' ? '提交受控审批工单' : '只读脱敏实时点查' }}
                  </el-tag>
                </div>
                <el-button size="small" link @click="activeCard = null">收起面板</el-button>
              </div>
            </template>

            <el-form label-width="130px" size="default" style="max-width: 680px;">
              <el-form-item
                v-for="field in activeCardFields"
                :key="field.name"
                :label="field.label || field.name"
                :required="field.required !== false"
              >
                <el-select
                  v-if="field.type === 'enum' && Array.isArray(field.options) && field.options.length > 0"
                  v-model="cardParamValues[field.name]"
                  style="width: 100%;"
                  placeholder="请选择"
                >
                  <el-option v-for="opt in field.options" :key="String(opt)" :label="String(opt)" :value="String(opt)" />
                </el-select>
                <el-date-picker
                  v-else-if="field.type === 'date'"
                  v-model="cardParamValues[field.name]"
                  type="date"
                  value-format="YYYY-MM-DD"
                  style="width: 100%;"
                  placeholder="选择日期"
                />
                <el-input
                  v-else
                  v-model="cardParamValues[field.name]"
                  :placeholder="field.placeholder || `请输入 ${field.label || field.name} (${field.type || 'string'})`"
                  clearable
                />
              </el-form-item>
              <el-form-item v-if="activeCard.actionKind === 'APPROVED_PATCH'" label="业务订正原因" required>
                <el-input v-model="cardPatchReason" placeholder="填写工单/客诉编号及订正说明，将自动进入审批流" />
              </el-form-item>
              <el-form-item>
                <el-button type="primary" :loading="executingCard" @click="executeSelectedCard">
                  {{ activeCard.actionKind === 'APPROVED_PATCH' ? '校验参数并提交审批订正工单' : '执行只读脱敏查询' }}
                </el-button>
              </el-form-item>
            </el-form>

            <!-- 执行结果展示 -->
            <div v-if="cardExecResult" style="margin-top: 12px;">
              <el-alert
                v-if="cardExecResult.ticketId"
                type="success"
                show-icon
                :closable="false"
                :title="`已成功提交受控单行订正审批工单 #${cardExecResult.ticketId}`"
              >
                <template #default>
                  <el-button size="small" type="primary" link @click="router.push(`/ticket/${cardExecResult.ticketId}`)">
                    立即前往工单详情查看审批进度 →
                  </el-button>
                </template>
              </el-alert>
              <template v-else-if="Array.isArray(cardExecResult.rows)">
                <div class="muted-sub" style="margin-bottom: 6px;">
                  查询返回 <b>{{ cardExecResult.rows.length }}</b> 行（敏感字段已按策略自动脱敏）
                </div>
                <el-table :data="cardExecResult.rows" size="small" border stripe max-height="280">
                  <el-table-column
                    v-for="col in cardExecColumns"
                    :key="col"
                    :prop="col"
                    :label="col"
                    min-width="120"
                    show-overflow-tooltip
                  />
                </el-table>
              </template>
            </div>
          </el-card>
        </div>

        <!-- DBA 卡片配置器表格视图 -->
        <div v-else v-loading="cardsLoading">
          <el-table :data="actionCards" border stripe size="small">
            <el-table-column prop="cardCode" label="编码" width="130">
              <template #default="{ row }"><code class="mono-inline">{{ row.cardCode }}</code></template>
            </el-table-column>
            <el-table-column prop="title" label="卡片名称" min-width="170" />
            <el-table-column prop="category" label="分类" width="110" />
            <el-table-column label="执行模式" width="130" align="center">
              <template #default="{ row }">
                <el-tag size="small" :type="row.actionKind === 'APPROVED_PATCH' ? 'warning' : 'success'">
                  {{ row.actionKind === 'APPROVED_PATCH' ? '审批订正提单' : '只读脱敏点查' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="目标库" min-width="160">
              <template #default="{ row }">{{ getInstanceName(row.instanceId) }} / {{ row.dbName }}</template>
            </el-table-column>
            <el-table-column prop="allowedRoles" label="允许角色" width="120" />
            <el-table-column prop="runCount" label="调用次数" width="85" align="center" />
            <el-table-column label="操作" width="140" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openCardDialog(row)">编辑配置</el-button>
                <el-button link type="success" @click="jumpToRunCard(row)">试跑</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <!-- ==================== Tab 3: 定时脱敏报表订阅 ==================== -->
      <el-tab-pane label="定时脱敏报表订阅" name="subscriptions">
        <div class="panel-header-row">
          <div>
            <strong>定时只读脱敏报表与多渠道加密推送订阅</strong>
            <div class="panel-sub">
              按 Cron 周期自动执行脱敏只读 SQL，附带图表摘要与可选加密归档附件，定向推送至飞书、钉钉、企业微信或企业邮箱，并支持一键立即试跑验证。
            </div>
          </div>
          <div class="panel-btn-group">
            <el-button size="small" :loading="subsLoading" @click="loadSubscriptions">刷新订阅</el-button>
            <el-button size="small" type="primary" @click="openSubDialog()">+ 新建报表订阅</el-button>
          </div>
        </div>

        <el-table :data="subscriptions" v-loading="subsLoading" border stripe size="small">
          <el-table-column prop="title" label="报表名称" min-width="175" />
          <el-table-column label="目标库" min-width="165">
            <template #default="{ row }">
              <b>{{ getInstanceName(row.instanceId) }}</b> / <code>{{ row.dbName }}</code>
            </template>
          </el-table-column>
          <el-table-column prop="cronExpr" label="调度 Cron" width="135">
            <template #default="{ row }"><code class="mono-inline">{{ row.cronExpr }}</code></template>
          </el-table-column>
          <el-table-column label="图表 / 加密附件" width="145" align="center">
            <template #default="{ row }">
              <el-tag size="small" type="info" effect="plain">{{ row.chartType || 'TABLE' }}</el-tag>
              <el-tag v-if="Number(row.encryptAttachment) === 1 || row.encryptAttachment === true" size="small" type="success" effect="plain" style="margin-left: 4px;">
                加密附件
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="推送渠道" width="115" align="center">
            <template #default="{ row }">
              <el-tag size="small" type="primary" effect="light">{{ formatChannel(row.deliveryChannel) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="最近投递" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">
              <div v-if="row.lastRunStatus">
                <el-tag size="small" :type="row.lastRunStatus === 'SUCCESS' ? 'success' : 'danger'">{{ row.lastRunStatus }}</el-tag>
                <span class="muted-sub" style="margin-left: 6px;">{{ row.lastRunSummary || '' }}</span>
              </div>
              <span v-else class="muted-sub">尚未试跑或调度</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="76" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="Number(row.enabled) === 1 || row.enabled === true ? 'success' : 'info'">
                {{ Number(row.enabled) === 1 || row.enabled === true ? '启用' : '停用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="160" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" :loading="runningSubId === row.id" @click="runSubscriptionNow(row)">
                立即试跑
              </el-button>
              <el-button link type="warning" @click="openSubDialog(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>

        <!-- 立即试跑结果反馈 -->
        <el-card v-if="lastSubRunOutput" shadow="never" style="margin-top: 14px;">
          <template #header>
            <div class="panel-header-row" style="margin-bottom: 0;">
              <strong>报表试跑与脱敏推送回执 · {{ lastSubRunOutput.title }}</strong>
              <el-button size="small" link @click="lastSubRunOutput = null">收起</el-button>
            </div>
          </template>
          <el-alert
            type="success"
            :title="lastSubRunOutput.summary"
            :closable="false"
            show-icon
            style="margin-bottom: 10px;"
          />
          <el-table v-if="lastSubRunOutput.rows.length > 0" :data="lastSubRunOutput.rows.slice(0, 50)" size="small" border stripe max-height="220">
            <el-table-column
              v-for="col in lastSubRunOutput.columns"
              :key="col"
              :prop="col"
              :label="col"
              min-width="115"
              show-overflow-tooltip
            />
          </el-table>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 新建/编辑 运营零 SQL 卡片配置弹窗 -->
    <el-dialog v-model="cardDialogVisible" :title="cardForm.id ? '编辑运营操作卡片' : '新建运营零 SQL 操作卡片'" width="680px" append-to-body destroy-on-close>
      <el-form :model="cardForm" label-width="115px" size="small">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="卡片编码" required>
              <el-input v-model="cardForm.cardCode" placeholder="如 ops_order_lookup" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="业务分类">
              <el-input v-model="cardForm.category" placeholder="如 客服点查 / 财务对账" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="卡片标题" required>
          <el-input v-model="cardForm.title" placeholder="例如：按订单号查询客户脱敏流水" />
        </el-form-item>
        <el-form-item label="使用说明">
          <el-input v-model="cardForm.description" placeholder="给业务/客服人员的操作说明" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标实例" required>
              <el-select v-model="cardForm.instanceId" filterable style="width: 100%;">
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-input v-model="cardForm.dbName" placeholder="如 shop_prod" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="动作模式">
              <el-radio-group v-model="cardForm.actionKind">
                <el-radio value="READ_LOOKUP">只读脱敏点查</el-radio>
                <el-radio value="APPROVED_PATCH">受审批单行订正</el-radio>
              </el-radio-group>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="允许角色">
              <el-input v-model="cardForm.allowedRoles" placeholder="ALL 或 OPS,DBA,DEV_LEAD" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="参数化 SQL" required>
          <el-input
            v-model="cardForm.parameterizedSql"
            type="textarea"
            :rows="4"
            placeholder="使用 :param 占位符（执行时严格走预编译参数绑定），如 SELECT order_no, buyer_phone, status FROM orders WHERE order_no = :order_no LIMIT 20"
          />
          <div v-if="detectedCardParams.length > 0" class="muted-sub" style="margin-top: 4px;">
            自动识别表单参数：{{ detectedCardParams.map((p) => `:${p.name}(${p.type})`).join('、') }}
          </div>
        </el-form-item>
        <el-form-item label="表单字段定义 JSON">
          <el-input
            v-model="cardForm.formFieldsJson"
            type="textarea"
            :rows="3"
            placeholder='留空则按 SQL 参数自动生成，也可自定义 [{"name":"order_no","label":"订单号","type":"string","regex":"^[A-Za-z0-9_-]{4,32}$"}]'
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="cardDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingCard" @click="submitSaveCard">保存卡片</el-button>
      </template>
    </el-dialog>

    <!-- 新建/编辑 定时脱敏报表订阅弹窗 -->
    <el-dialog v-model="subDialogVisible" :title="subForm.id ? '编辑定时报表订阅' : '新建定时脱敏报表订阅'" width="660px" append-to-body destroy-on-close>
      <el-form :model="subForm" label-width="115px" size="small">
        <el-form-item label="报表标题" required>
          <el-input v-model="subForm.title" placeholder="例如：每日核心订单履约率与异常退款脱敏日报" />
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="目标实例" required>
              <el-select v-model="subForm.instanceId" filterable style="width: 100%;">
                <el-option v-for="inst in instances" :key="inst.id" :label="`${inst.name} (${inst.dbType})`" :value="inst.id" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="目标数据库" required>
              <el-input v-model="subForm.dbName" placeholder="如 orders_prod" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="Cron 周期" required>
              <el-input v-model="subForm.cronExpr" placeholder="0 0 9 * * ?" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="图表样式">
              <el-select v-model="subForm.chartType" style="width: 100%;">
                <el-option value="TABLE" label="汇总数据表 (TABLE)" />
                <el-option value="BAR" label="柱状对比图 (BAR)" />
                <el-option value="LINE" label="趋势折线图 (LINE)" />
                <el-option value="PIE" label="占比饼图 (PIE)" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="推送渠道">
              <el-select v-model="subForm.deliveryChannel" style="width: 100%;">
                <el-option value="FEISHU" label="飞书机器人 / 交互卡片" />
                <el-option value="DINGTALK" label="钉钉群机器人" />
                <el-option value="WECOM" label="企业微信群机器人" />
                <el-option value="EMAIL" label="企业加密邮件" />
                <el-option value="WEBHOOK" label="自定义安全 Webhook" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="加密归档附件">
              <el-switch v-model="subForm.encryptAttachment" active-text="开启密码加密 ZIP" inactive-text="仅推送摘要" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="接收人 / 地址" required>
          <el-input v-model="subForm.recipientsConfig" placeholder="输入 Webhook URL 或收件邮箱列表（逗号分隔）" />
        </el-form-item>
        <el-form-item label="定时只读 SQL" required>
          <el-input
            v-model="subForm.sqlQuery"
            type="textarea"
            :rows="5"
            placeholder="SELECT DATE(created_at) AS dt, COUNT(*) AS order_cnt, SUM(amount) AS gmv FROM orders GROUP BY DATE(created_at) ORDER BY dt DESC LIMIT 14"
          />
        </el-form-item>
        <el-form-item label="启用订阅">
          <el-switch v-model="subForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="subDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingSub" @click="submitSaveSubscription">保存订阅</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '../utils/request'
import { extractSqlNamedParams } from '../utils/webSqlIntel'
import {
  buildInlineSvgChartData,
  buildNotebookStandaloneHtml,
  extractCellReferences,
  type NotebookCellData
} from '../utils/ultimateParityHelpers'

const router = useRouter()
const activeTab = ref<'notebooks' | 'action-cards' | 'subscriptions'>('notebooks')
const instances = ref<any[]>([])

const getInstanceName = (id: number | string | null | undefined) => {
  const hit = instances.value.find((i) => String(i.id) === String(id))
  return hit ? hit.name : `实例 #${id || '-'}`
}

const loadInstances = async () => {
  try {
    const res: any = await request.get('/v1/instance/list')
    instances.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    instances.value = []
  }
}

// ==================== Tab 1: 交互式 SQL 笔记本 ====================
const nbLoading = ref(false)
const savingNotebook = ref(false)
const runningAllCells = ref(false)
const runningCellId = ref<string | null>(null)
const notebooks = ref<any[]>([])
const nbSearch = ref('')
const activeNotebookId = ref<number | string | null>(null)

const createDefaultCells = (): NotebookCellData[] => [
  {
    id: `c_${Date.now()}_1`,
    alias: 'cell_1',
    type: 'MARKDOWN',
    title: '分析背景与指标口径',
    content: '本分析笔记本用于多实例只读指标关联分析，下游 SQL 块可通过 $cell_1 等占位符引用上游执行结果。'
  },
  {
    id: `c_${Date.now()}_2`,
    alias: 'cell_1',
    type: 'SQL',
    title: '基础业务汇总查询',
    content: 'SELECT 1 AS metric_id, 100 AS total_value;',
    instanceId: instances.value[0]?.id || '',
    dbName: '',
    chartType: 'table',
    pinnedSnapshot: false,
    result: null
  }
]

const editorDoc = reactive<{
  id: number | string | null
  title: string
  description: string
  tags: string
  shared: boolean
  cells: NotebookCellData[]
}>({
  id: null,
  title: '未命名分析笔记本',
  description: '',
  tags: '',
  shared: false,
  cells: createDefaultCells()
})

const filteredNotebooks = computed(() => {
  const kw = nbSearch.value.trim().toLowerCase()
  if (!kw) return notebooks.value
  return notebooks.value.filter(
    (n) =>
      String(n.title || '').toLowerCase().includes(kw) ||
      String(n.tags || '').toLowerCase().includes(kw)
  )
})

const nextSqlAlias = () => {
  const existing = new Set(editorDoc.cells.filter((c) => c.type === 'SQL').map((c) => c.alias))
  let idx = 1
  while (existing.has(`cell_${idx}`)) idx += 1
  return `cell_${idx}`
}

const getUpstreamAliases = (currentIdx: number): string[] =>
  editorDoc.cells
    .slice(0, currentIdx)
    .filter((c) => c.type === 'SQL' && c.alias)
    .map((c) => c.alias)

const getCellRefs = (sql: string) => extractCellReferences(sql)

const isCrossInstanceFederatedCell = (cell: NotebookCellData, currentIdx: number): boolean => {
  const refs = extractCellReferences(cell.content || '')
  if (refs.length === 0) return false
  const curInst = String(cell.instanceId || '')
  const upstreamCells = editorDoc.cells.slice(0, currentIdx).filter((c) => c.type === 'SQL' && refs.includes(c.alias))
  if (upstreamCells.length > 1) {
    const instSet = new Set(upstreamCells.map((u) => String(u.instanceId || '')))
    if (curInst) instSet.add(curInst)
    if (instSet.size > 1) return true
  }
  return upstreamCells.some((u) => u.instanceId && curInst && String(u.instanceId) !== curInst)
}

const insertCellRef = (cell: NotebookCellData, alias: string) => {
  cell.content = `${cell.content || ''}${cell.content && !cell.content.endsWith(' ') ? ' ' : ''}$${alias}`
}

const getCellChart = (cell: NotebookCellData) => {
  const cols = cell.result?.columns || []
  const rows = cell.result?.rows || []
  const cType = cell.chartType === 'bar' || cell.chartType === 'line' || cell.chartType === 'pie' ? cell.chartType : 'bar'
  return buildInlineSvgChartData(
    cols,
    rows,
    cell.chartLabelCol || cols[0] || '',
    cell.chartValueCol || cols[1] || cols[0] || '',
    cType,
    580,
    230
  )
}

const loadNotebooks = async () => {
  nbLoading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/notebooks')
    notebooks.value = Array.isArray(res?.data) ? res.data : []
    if (notebooks.value.length > 0 && !activeNotebookId.value) {
      selectNotebook(notebooks.value[0])
    }
  } catch {
    notebooks.value = []
  } finally {
    nbLoading.value = false
  }
}

const selectNotebook = (doc: any) => {
  activeNotebookId.value = doc.id
  editorDoc.id = doc.id
  editorDoc.title = doc.title || '未命名分析笔记本'
  editorDoc.description = doc.description || ''
  editorDoc.tags = doc.tags || ''
  editorDoc.shared = Number(doc.sharedFlag) === 1 || doc.sharedFlag === true
  try {
    const parsed = typeof doc.cellsJson === 'string' ? JSON.parse(doc.cellsJson) : doc.cells
    if (Array.isArray(parsed) && parsed.length > 0) {
      editorDoc.cells = parsed.map((c: any, idx: number) => ({
        id: c.id || `c_${idx}_${Date.now()}`,
        alias: c.alias || `cell_${idx + 1}`,
        type: c.type === 'MARKDOWN' ? 'MARKDOWN' : 'SQL',
        title: c.title || `块 ${idx + 1}`,
        content: c.content || c.sql || '',
        instanceId: c.instanceId || instances.value[0]?.id || '',
        dbName: c.dbName || '',
        chartType: c.chartType || 'table',
        chartLabelCol: c.chartLabelCol || '',
        chartValueCol: c.chartValueCol || '',
        pinnedSnapshot: Boolean(c.pinnedSnapshot),
        result: c.result || null
      }))
      return
    }
  } catch {
    // fallback
  }
  editorDoc.cells = createDefaultCells()
}

const createNewNotebook = () => {
  activeNotebookId.value = null
  editorDoc.id = null
  editorDoc.title = `分析笔记本 ${notebooks.value.length + 1}`
  editorDoc.description = ''
  editorDoc.tags = ''
  editorDoc.shared = false
  editorDoc.cells = createDefaultCells()
}

const addCell = (type: 'MARKDOWN' | 'SQL') => {
  editorDoc.cells.push({
    id: `c_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
    alias: type === 'SQL' ? nextSqlAlias() : `md_${editorDoc.cells.length + 1}`,
    type,
    title: type === 'SQL' ? `SQL 查询块 ${editorDoc.cells.length + 1}` : '分析说明段落',
    content: '',
    instanceId: instances.value[0]?.id || '',
    dbName: '',
    chartType: 'table',
    pinnedSnapshot: false,
    result: null
  })
}

const moveCell = (idx: number, delta: number) => {
  const target = idx + delta
  if (target < 0 || target >= editorDoc.cells.length) return
  const arr = [...editorDoc.cells]
  const [item] = arr.splice(idx, 1)
  arr.splice(target, 0, item)
  editorDoc.cells = arr
}

const removeCell = (idx: number) => {
  if (editorDoc.cells.length <= 1) return
  editorDoc.cells.splice(idx, 1)
}

const togglePinSnapshot = (cell: NotebookCellData) => {
  cell.pinnedSnapshot = !cell.pinnedSnapshot
  ElMessage.success(cell.pinnedSnapshot ? '已固化该分析块结果快照' : '已取消快照固化')
}

const saveNotebook = async (): Promise<number | string | null> => {
  if (!editorDoc.title.trim()) {
    ElMessage.warning('请填写笔记本标题')
    return null
  }
  savingNotebook.value = true
  try {
    const res: any = await request.post('/v1/platform-parity/notebooks', {
      id: editorDoc.id || undefined,
      title: editorDoc.title.trim(),
      description: editorDoc.description.trim(),
      tags: editorDoc.tags.trim(),
      sharedFlag: editorDoc.shared ? 1 : 0,
      cellsJson: JSON.stringify(editorDoc.cells)
    })
    const saved = res?.data
    if (saved?.id) {
      editorDoc.id = saved.id
      activeNotebookId.value = saved.id
    }
    ElMessage.success('SQL 笔记本已保存')
    await loadNotebooks()
    return editorDoc.id
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存笔记本失败')
    return null
  } finally {
    savingNotebook.value = false
  }
}

const executeSingleCell = async (cell: NotebookCellData) => {
  if (cell.type !== 'SQL' || !cell.content.trim()) {
    ElMessage.warning('请输入只读 SQL 语句')
    return
  }
  let nbId = editorDoc.id
  if (!nbId) {
    nbId = await saveNotebook()
    if (!nbId) return
  }
  runningCellId.value = cell.id
  try {
    const upstreamResults: Record<string, any> = {}
    for (const c of editorDoc.cells) {
      if (c.id === cell.id) break
      if (c.type === 'SQL' && c.alias && c.result && Array.isArray(c.result.rows)) {
        upstreamResults[c.alias] = { columns: c.result.columns, rows: c.result.rows }
      }
    }
    const res: any = await request.post(`/v1/platform-parity/notebooks/${encodeURIComponent(String(nbId))}/execute-cell`, {
      cellId: cell.id,
      alias: cell.alias,
      instanceId: cell.instanceId || instances.value[0]?.id,
      dbName: cell.dbName || '',
      sql: cell.content,
      upstreamResults
    })
    const d = res?.data || {}
    const rows = Array.isArray(d.rows) ? d.rows : []
    const cols = Array.isArray(d.columns) ? d.columns : (rows[0] ? Object.keys(rows[0]) : [])
    cell.result = {
      columns: cols,
      rows,
      durationMs: Number(d.durationMs || 0),
      totalRows: rows.length,
      errorMessage: d.errorMessage || undefined,
      ...(d.federatedEngine || d.executionEngine === 'IN_MEMORY_FEDERATED'
        ? { federatedEngine: true, maxFederatedRows: Number(d.maxFederatedRows || 50000) }
        : {})
    } as any
    if (!cell.chartLabelCol && cols.length > 0) cell.chartLabelCol = cols[0]
    if (!cell.chartValueCol && cols.length > 1) cell.chartValueCol = cols[1]
    ElMessage.success(`分析块 $${cell.alias} 执行完成（${rows.length} 行）`)
  } catch (e: any) {
    cell.result = {
      columns: [],
      rows: [],
      errorMessage: e?.message || 'SQL 分析块执行失败'
    }
  } finally {
    runningCellId.value = null
  }
}

const runAllSqlCells = async () => {
  runningAllCells.value = true
  try {
    for (const cell of editorDoc.cells) {
      if (cell.type === 'SQL' && cell.content.trim()) {
        await executeSingleCell(cell)
      }
    }
  } finally {
    runningAllCells.value = false
  }
}

const exportNotebookHtml = async () => {
  let html = ''
  if (editorDoc.id) {
    try {
      const res: any = await request.get(
        `/v1/platform-parity/notebooks/${encodeURIComponent(String(editorDoc.id))}/export-html`,
        { responseType: 'text', silentError: true } as any
      )
      if (typeof res === 'string' && res.includes('<html')) {
        html = res
      } else if (typeof res?.data === 'string' && res.data.includes('<html')) {
        html = res.data
      }
    } catch {
      // fall back to client standalone report generator
    }
  }
  if (!html) {
    html = buildNotebookStandaloneHtml({
      title: editorDoc.title,
      description: editorDoc.description,
      cells: editorDoc.cells
    })
  }
  const blob = new Blob([html], { type: 'text/html;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `${(editorDoc.title || 'sql_notebook').replace(/[^\w\u4e00-\u9fa5-]+/g, '_')}.html`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
  ElMessage.success('离线交互 HTML 报告已导出下载')
}

// ==================== Tab 2: 运营零 SQL 操作卡片 ====================
const cardMode = ref<'OPS_RUN' | 'DBA_CONFIG'>('OPS_RUN')
const cardsLoading = ref(false)
const savingCard = ref(false)
const executingCard = ref(false)
const actionCards = ref<any[]>([])
const cardKeyword = ref('')
const cardKindFilter = ref('ALL')
const activeCard = ref<any>(null)
const cardParamValues = reactive<Record<string, string>>({})
const cardPatchReason = ref('')
const cardExecResult = ref<any>(null)
const cardDialogVisible = ref(false)

const cardForm = reactive({
  id: null as number | string | null,
  cardCode: '',
  title: '',
  category: '运营点查',
  description: '',
  instanceId: '' as number | string | '',
  dbName: '',
  actionKind: 'READ_LOOKUP' as 'READ_LOOKUP' | 'APPROVED_PATCH',
  parameterizedSql: '',
  formFieldsJson: '',
  allowedRoles: 'ALL',
  requireApproval: 0
})

const detectedCardParams = computed(() => extractSqlNamedParams(cardForm.parameterizedSql))

const filteredCards = computed(() => {
  const kw = cardKeyword.value.trim().toLowerCase()
  return actionCards.value.filter((c) => {
    if (cardKindFilter.value !== 'ALL' && c.actionKind !== cardKindFilter.value) return false
    if (!kw) return true
    return (
      String(c.title || '').toLowerCase().includes(kw) ||
      String(c.cardCode || '').toLowerCase().includes(kw) ||
      String(c.category || '').toLowerCase().includes(kw)
    )
  })
})

const activeCardFields = computed<any[]>(() => {
  const c = activeCard.value
  if (!c) return []
  if (c.formFieldsJson) {
    try {
      const arr = JSON.parse(String(c.formFieldsJson))
      if (Array.isArray(arr) && arr.length > 0) return arr
    } catch {
      // fall through
    }
  }
  return extractSqlNamedParams(String(c.parameterizedSql || '')).map((p) => ({
    name: p.name,
    label: p.label,
    type: p.type,
    required: true
  }))
})

const cardExecColumns = computed<string[]>(() => {
  const r = cardExecResult.value
  if (!r) return []
  if (Array.isArray(r.columns)) return r.columns
  if (Array.isArray(r.rows) && r.rows.length > 0) return Object.keys(r.rows[0])
  return []
})

const loadActionCards = async () => {
  cardsLoading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/action-cards')
    actionCards.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    actionCards.value = []
  } finally {
    cardsLoading.value = false
  }
}

const selectActionCard = (card: any) => {
  activeCard.value = card
  cardExecResult.value = null
  cardPatchReason.value = ''
  for (const k of Object.keys(cardParamValues)) delete cardParamValues[k]
  for (const f of activeCardFields.value) {
    cardParamValues[f.name] = String(f.defaultValue || '')
  }
}

const jumpToRunCard = (card: any) => {
  cardMode.value = 'OPS_RUN'
  selectActionCard(card)
}

const executeSelectedCard = async () => {
  if (!activeCard.value) return
  for (const f of activeCardFields.value) {
    const val = String(cardParamValues[f.name] ?? '').trim()
    if (f.required !== false && !val) {
      ElMessage.warning(`请填写参数「${f.label || f.name}」`)
      return
    }
    if (val && f.regex) {
      try {
        if (!new RegExp(f.regex).test(val)) {
          ElMessage.warning(`参数「${f.label || f.name}」格式不符合校验规则`)
          return
        }
      } catch {
        // ignore invalid regex
      }
    }
  }
  if (activeCard.value.actionKind === 'APPROVED_PATCH' && !cardPatchReason.value.trim()) {
    ElMessage.warning('订正类操作卡片必须填写业务原因以便审批留痕')
    return
  }
  executingCard.value = true
  try {
    const res: any = await request.post(
      `/v1/platform-parity/action-cards/${encodeURIComponent(String(activeCard.value.id))}/execute`,
      {
        params: { ...cardParamValues },
        reason: cardPatchReason.value.trim() || undefined
      }
    )
    cardExecResult.value = res?.data || {}
    ElMessage.success(
      cardExecResult.value?.ticketId
        ? `已生成单行订正审批工单 #${cardExecResult.value.ticketId}`
        : '零 SQL 脱敏点查执行成功'
    )
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '操作卡片执行失败')
  } finally {
    executingCard.value = false
  }
}

const openCardDialog = (row?: any) => {
  if (row) {
    Object.assign(cardForm, {
      id: row.id,
      cardCode: row.cardCode || '',
      title: row.title || '',
      category: row.category || '运营点查',
      description: row.description || '',
      instanceId: row.instanceId || '',
      dbName: row.dbName || '',
      actionKind: row.actionKind || 'READ_LOOKUP',
      parameterizedSql: row.parameterizedSql || '',
      formFieldsJson: row.formFieldsJson || '',
      allowedRoles: row.allowedRoles || 'ALL',
      requireApproval: Number(row.requireApproval || 0)
    })
  } else {
    Object.assign(cardForm, {
      id: null,
      cardCode: `ops_${Date.now().toString(36)}`,
      title: '',
      category: '运营点查',
      description: '',
      instanceId: instances.value[0]?.id || '',
      dbName: '',
      actionKind: 'READ_LOOKUP',
      parameterizedSql: '',
      formFieldsJson: '',
      allowedRoles: 'ALL',
      requireApproval: 0
    })
  }
  cardDialogVisible.value = true
}

const submitSaveCard = async () => {
  if (!cardForm.cardCode.trim() || !cardForm.title.trim() || !cardForm.instanceId || !cardForm.dbName.trim() || !cardForm.parameterizedSql.trim()) {
    ElMessage.warning('请完整填写卡片编码、标题、目标库与参数化 SQL')
    return
  }
  const fieldsJson =
    cardForm.formFieldsJson.trim() ||
    JSON.stringify(detectedCardParams.value.map((p) => ({ name: p.name, label: p.label, type: p.type, required: true })))
  savingCard.value = true
  try {
    await request.post('/v1/platform-parity/action-cards', {
      ...cardForm,
      cardCode: cardForm.cardCode.trim(),
      title: cardForm.title.trim(),
      dbName: cardForm.dbName.trim(),
      formFieldsJson: fieldsJson,
      requireApproval: cardForm.actionKind === 'APPROVED_PATCH' ? 1 : 0
    })
    ElMessage.success('运营零 SQL 操作卡片已保存')
    cardDialogVisible.value = false
    await loadActionCards()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存卡片失败')
  } finally {
    savingCard.value = false
  }
}

// ==================== Tab 3: 定时脱敏报表订阅 ====================
const subsLoading = ref(false)
const savingSub = ref(false)
const runningSubId = ref<number | string | null>(null)
const subscriptions = ref<any[]>([])
const subDialogVisible = ref(false)
const lastSubRunOutput = ref<{ title: string; summary: string; columns: string[]; rows: any[] } | null>(null)

const subForm = reactive({
  id: null as number | string | null,
  title: '',
  instanceId: '' as number | string | '',
  dbName: '',
  sqlQuery: '',
  cronExpr: '0 0 9 * * ?',
  chartType: 'TABLE',
  deliveryChannel: 'FEISHU',
  recipientsConfig: '',
  encryptAttachment: true,
  enabled: true
})

const formatChannel = (c?: string) => {
  const map: Record<string, string> = {
    FEISHU: '飞书推送',
    DINGTALK: '钉钉推送',
    WECOM: '企业微信',
    EMAIL: '加密邮件',
    WEBHOOK: 'Webhook'
  }
  return map[String(c || '').toUpperCase()] || c || '飞书'
}

const loadSubscriptions = async () => {
  subsLoading.value = true
  try {
    const res: any = await request.get('/v1/platform-parity/report-subscriptions')
    subscriptions.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    subscriptions.value = []
  } finally {
    subsLoading.value = false
  }
}

const openSubDialog = (row?: any) => {
  if (row) {
    Object.assign(subForm, {
      id: row.id,
      title: row.title || '',
      instanceId: row.instanceId || '',
      dbName: row.dbName || '',
      sqlQuery: row.sqlQuery || '',
      cronExpr: row.cronExpr || '0 0 9 * * ?',
      chartType: row.chartType || 'TABLE',
      deliveryChannel: row.deliveryChannel || 'FEISHU',
      recipientsConfig: row.recipientsConfig || '',
      encryptAttachment: Number(row.encryptAttachment) === 1 || row.encryptAttachment === true,
      enabled: Number(row.enabled) === 1 || row.enabled === true
    })
  } else {
    Object.assign(subForm, {
      id: null,
      title: '',
      instanceId: instances.value[0]?.id || '',
      dbName: '',
      sqlQuery: '',
      cronExpr: '0 0 9 * * ?',
      chartType: 'TABLE',
      deliveryChannel: 'FEISHU',
      recipientsConfig: '',
      encryptAttachment: true,
      enabled: true
    })
  }
  subDialogVisible.value = true
}

const submitSaveSubscription = async () => {
  if (!subForm.title.trim() || !subForm.instanceId || !subForm.dbName.trim() || !subForm.sqlQuery.trim()) {
    ElMessage.warning('请完整填写报表标题、目标库与只读 SQL')
    return
  }
  savingSub.value = true
  try {
    await request.post('/v1/platform-parity/report-subscriptions', {
      ...subForm,
      title: subForm.title.trim(),
      dbName: subForm.dbName.trim(),
      encryptAttachment: subForm.encryptAttachment ? 1 : 0,
      enabled: subForm.enabled ? 1 : 0
    })
    ElMessage.success('定时脱敏报表订阅已保存')
    subDialogVisible.value = false
    await loadSubscriptions()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '保存订阅失败')
  } finally {
    savingSub.value = false
  }
}

const runSubscriptionNow = async (row: any) => {
  runningSubId.value = row.id
  try {
    const res: any = await request.post(
      `/v1/platform-parity/report-subscriptions/${encodeURIComponent(String(row.id))}/run-now`,
      {}
    )
    const d = res?.data || {}
    const rows = Array.isArray(d.rows) ? d.rows : Array.isArray(d.previewRows) ? d.previewRows : []
    const cols = Array.isArray(d.columns) ? d.columns : (rows[0] ? Object.keys(rows[0]) : [])
    lastSubRunOutput.value = {
      title: row.title,
      summary: d.summary || `试跑完成：共采集 ${rows.length} 行脱敏数据，已按 ${formatChannel(row.deliveryChannel)} 通道生成推送报告`,
      columns: cols,
      rows
    }
    ElMessage.success(`报表「${row.title}」立即试跑完成`)
    await loadSubscriptions()
  } catch (e: any) {
    if (!e?.__toastShown) ElMessage.error(e?.message || '报表立即试跑失败')
  } finally {
    runningSubId.value = null
  }
}

const refreshActiveTab = () => {
  if (activeTab.value === 'notebooks') void loadNotebooks()
  else if (activeTab.value === 'action-cards') void loadActionCards()
  else void loadSubscriptions()
}

const handleTabChange = () => {
  refreshActiveTab()
}

onMounted(async () => {
  await loadInstances()
  await loadNotebooks()
})
</script>

<style scoped>
.notebook-workspace { display: flex; flex-direction: column; gap: 14px; }
.ws-hero { display: flex; justify-content: space-between; align-items: flex-start; flex-wrap: wrap; gap: 12px; background: var(--c-surface); border: 1px solid var(--c-border); border-radius: 10px; padding: 16px 20px; }
.ws-title-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.ws-title { margin: 0; font-size: 19px; font-weight: 700; color: var(--c-text); }
.ws-subtitle { margin: 6px 0 0; font-size: 13px; color: var(--c-text-3); max-width: 760px; }
.nb-split { display: grid; grid-template-columns: 240px 1fr; gap: 14px; min-height: 520px; }
@media (max-width: 960px) { .nb-split { grid-template-columns: 1fr; } }
.nb-sidebar { border: 1px solid var(--c-border); border-radius: 8px; padding: 12px; background: var(--c-muted-bg); display: flex; flex-direction: column; }
.nb-side-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; font-size: 13px; }
.nb-list { display: flex; flex-direction: column; gap: 6px; overflow-y: auto; max-height: 540px; }
.nb-item { padding: 8px 10px; border-radius: 6px; border: 1px solid var(--c-border); background: var(--c-surface); cursor: pointer; }
.nb-item.is-active { border-color: var(--c-accent); background: rgba(37, 99, 235, 0.06); }
.nb-item-title { font-weight: 600; font-size: 13px; color: var(--c-text); }
.nb-item-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; font-size: 11.5px; color: var(--c-text-3); }
.nb-canvas { display: flex; flex-direction: column; min-width: 0; }
.nb-toolbar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.nb-meta-inputs, .nb-toolbar-btns { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.nb-cells { display: flex; flex-direction: column; gap: 12px; }
.nb-cell-card { border: 1px solid var(--c-border); border-radius: 8px; padding: 12px; background: var(--c-surface); }
.nb-cell-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.nb-cell-head-left, .nb-cell-head-right { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.upstream-ref-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.ref-chip { cursor: pointer; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; }
.sql-textarea :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12.5px; }
.cell-result-box { margin-top: 10px; border-top: 1px dashed var(--c-border); padding-top: 10px; }
.cell-result-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.chart-controls { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.svg-chart-box { border: 1px solid var(--c-border); border-radius: 8px; padding: 8px; margin-bottom: 8px; background: var(--c-muted-bg); }
.panel-header-row { display: flex; justify-content: space-between; align-items: flex-start; flex-wrap: wrap; gap: 10px; margin-bottom: 12px; }
.panel-sub { margin-top: 4px; font-size: 12.5px; color: var(--c-text-3); }
.panel-btn-group { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.cards-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 12px; }
.ops-card-tile { border: 1px solid var(--c-border); border-radius: 8px; padding: 12px 14px; background: var(--c-surface); cursor: pointer; transition: border-color 0.15s ease; display: flex; flex-direction: column; gap: 6px; }
.ops-card-tile:hover, .ops-card-tile.is-selected { border-color: var(--c-accent); background: rgba(37, 99, 235, 0.04); }
.tile-head { display: flex; align-items: center; gap: 6px; }
.tile-title { font-weight: 700; font-size: 14px; color: var(--c-text); }
.tile-desc { font-size: 12px; color: var(--c-text-2); line-height: 1.5; }
.tile-foot { display: flex; justify-content: space-between; align-items: center; font-size: 11.5px; color: var(--c-text-3); margin-top: auto; padding-top: 4px; border-top: 1px dashed var(--c-border); }
.muted-sub { font-size: 11.5px; color: var(--c-text-3); }
.mono-inline { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; }
</style>
