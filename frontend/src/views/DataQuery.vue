<template>
  <div class="data-query-workbench page-container">
    <!-- 顶部工作台标题栏 -->
    <div class="workbench-header">
      <div class="header-left">
        <div class="header-titles">
          <h2 class="main-title">数据查询控制台 (Data Explorer)</h2>
          <span class="sub-title">选择实例与数据库，即时浏览库表、查看字段结构及执行只读安全 SQL 查询</span>
        </div>
      </div>
      <div class="header-right">
        <el-tag effect="plain" type="danger" style="font-weight: 600; margin-right: 8px;">
          严格只读模式 (Read-Only)
        </el-tag>
        <el-button size="small" plain :icon="QuestionFilled" style="margin-right: 8px;" @click="shortcutHelpVisible = true">
          快捷键速查
        </el-button>
        <el-button :icon="CopyDocument" @click="openInNewWindow">在新窗口打开</el-button>
      </div>
    </div>

    <!-- 自动草稿恢复提示条 -->
    <el-alert
      v-if="showRestoredDraftBanner"
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 10px;"
    >
      <template #title>
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; width: 100%;">
          <span>已自动为您恢复上次未关闭的查询草稿（共 {{ queryTabs.length }} 个查询窗口），可继续编辑或清空重写。</span>
          <div style="display: flex; gap: 8px;">
            <el-button size="small" link type="primary" @click="showRestoredDraftBanner = false">知道了</el-button>
            <el-button size="small" link type="danger" @click="handleClearRestoredDrafts">清空草稿</el-button>
          </div>
        </div>
      </template>
    </el-alert>

    <!-- 顶部数据源选择与操作工具栏 -->
    <div class="query-top-toolbar">
      <div class="toolbar-items">
        <div class="toolbar-item">
          <span class="item-label">目标实例：</span>
          <el-select
            v-model="selectedInstanceId"
            placeholder="请选择数据库实例"
            style="width: 300px;"
            @change="handleInstanceChange"
            :loading="instancesLoading"
          >
            <el-option
              v-for="inst in instances"
              :key="inst.id"
              :label="`${inst.name} (${inst.env || 'PROD'} · ${inst.dbType || 'mysql'})`"
              :value="inst.id"
            >
              <div style="display: flex; justify-content: space-between; align-items: center;">
                <span style="font-weight: 600; color: var(--c-text);">{{ inst.name }}</span>
                <div style="display: flex; gap: 6px; align-items: center;">
                  <el-tag size="small" :type="inst.env === 'PROD' ? 'danger' : 'info'">{{ inst.env || 'PROD' }}</el-tag>
                  <el-tag size="small" :type="dbTypeTagType(inst.dbType)" effect="dark">{{ inst.dbType || 'mysql' }}</el-tag>
                </div>
              </div>
            </el-option>
          </el-select>
          <!-- 当前选中实例的数据库类型徽标 -->
          <el-tag
            v-if="selectedInstanceId && currentDbType"
            :type="dbTypeTagType(currentDbType)"
            effect="dark"
            style="margin-left: 8px; font-size: 13px; font-weight: 600; letter-spacing: 0.5px;"
          >
            {{ currentDbType.toUpperCase() }}
          </el-tag>
        </div>

        <div class="toolbar-item">
          <span class="item-label">执行数据库：</span>
          <el-select
            v-model="selectedDbName"
            placeholder="选择具体目标数据库"
            style="width: 200px;"
            @change="handleDbChange"
            :loading="databasesLoading"
            :disabled="!selectedInstanceId"
            no-data-text="未探测到数据库"
          >
            <el-option
              v-for="db in availableDatabases"
              :key="db"
              :label="db"
              :value="db"
            >
              <span style="float: left; font-family: monospace; font-weight: 600;">{{ db }}</span>
              <el-tag size="small" type="success" style="float: right;">业务库</el-tag>
            </el-option>
          </el-select>
        </div>

        <div class="toolbar-item">
          <span class="item-label">最大行数：</span>
          <el-select v-model="queryLimit" style="width: 105px;">
            <el-option label="50 行" :value="50" />
            <el-option label="100 行" :value="100" />
            <el-option label="200 行" :value="200" />
            <el-option label="500 行" :value="500" />
            <el-option label="1000 行" :value="1000" />
          </el-select>
        </div>

        <div class="toolbar-actions">
          <el-button
            type="primary"
            :icon="VideoPlay"
            :loading="currentTab?.loading || false"
            :disabled="!isQuerySupported"
            @click="handleExecuteCurrentStatement"
          >
            执行查询 (Ctrl+Enter)
          </el-button>
          <el-button
            type="success"
            plain
            :icon="Tickets"
            :loading="explainLoading"
            :disabled="!isQuerySupported"
            @click="handleExecuteExplain"
          >
            执行计划 (EXPLAIN)
          </el-button>
          <el-button type="warning" plain :icon="Hide" @click="() => handleGoToMasking()">
            脱敏配置
          </el-button>
          <el-tooltip
            :disabled="isQueryExportSupported"
            content="当前数据库实例未开启【支持数据导出】权限，严禁导出脱库"
            placement="top"
          >
            <span>
              <el-button
                :icon="Download"
                @click="handleExportCsv"
                :disabled="!isQueryExportSupported || !currentTab?.result || !currentTab?.result?.rows || currentTab.result.rows.length === 0"
              >
                导出 CSV
              </el-button>
            </span>
          </el-tooltip>
          <el-button
            type="success"
            plain
            :icon="MagicStick"
            :disabled="!selectedInstanceId || !selectedDbName"
            @click="textToSqlDrawerVisible = true"
          >
            AI 生成只读 SQL
          </el-button>
          <el-button
            type="primary"
            plain
            @click="openPowerDrawer('federated')"
          >
            跨库联邦 SQL
          </el-button>
          <el-button
            plain
            @click="openPowerDrawer('team-queries')"
          >
            团队共享库
          </el-button>
          <el-button
            plain
            @click="openPowerDrawer('data-profile')"
          >
            数据质量剖析
          </el-button>
          <el-button
            type="primary"
            plain
            :loading="quickLineageLoading"
            :disabled="!currentTab?.sql || !currentTab.sql.trim()"
            @click="openQuickLineagePreview"
          >
            SQL 字段血缘
          </el-button>
          <el-tooltip
            :disabled="isQueryExportSupported"
            content="当前数据库实例未开启【支持数据导出】权限，严禁导出脱库"
            placement="top"
          >
            <span>
              <el-button
                :icon="DocumentCopy"
                @click="handleExportJson"
                :disabled="!isQueryExportSupported || !currentTab?.result || !currentTab?.result?.rows || currentTab.result.rows.length === 0"
              >
                导出 JSON
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </div>
    </div>

    <!-- 主体左右分栏布局 -->
    <div class="main-split-layout">
      <!-- 左侧：数据表目录树 / 列表 (支持一键收起/展开) -->
      <div class="left-table-sidebar" :class="{ 'is-collapsed': isTableSidebarCollapsed }">
        <div class="sidebar-header" v-if="!isTableSidebarCollapsed">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
            <span class="sidebar-title">
              <el-icon><Grid /></el-icon>
              <span>数据表列表 ({{ filteredTables.length }})</span>
            </span>
            <div style="display: flex; align-items: center; gap: 4px;">
              <el-button size="small" link :icon="Refresh" @click="loadTablesForDb(selectedDbName)" :loading="tablesLoading">
                刷新
              </el-button>
              <el-tooltip content="收起库表目录栏以扩大编辑空间" placement="top">
                <el-button size="small" link :icon="Fold" @click="isTableSidebarCollapsed = true" />
              </el-tooltip>
            </div>
          </div>
          <el-input
            v-model="tableSearchQuery"
            placeholder="搜索表名或注释..."
            size="small"
            clearable
            :prefix-icon="Search"
          />
        </div>

        <div v-else class="sidebar-collapsed-rail" @click="isTableSidebarCollapsed = false" title="点击展开数据表列表">
          <el-icon :size="16"><Expand /></el-icon>
          <span class="collapsed-vertical-text">展开库表目录 ({{ filteredTables.length }})</span>
        </div>

        <div v-if="!isTableSidebarCollapsed" class="table-list-scroll" v-loading="tablesLoading">
          <div
            v-for="tbl in filteredTables"
            :key="tbl.tableName"
            class="table-list-item"
            :class="{ active: currentActiveTable === tbl.tableName }"
            @click="handleSelectTable(tbl.tableName)"
          >
            <div class="tbl-item-top">
              <el-icon class="tbl-icon"><Tickets /></el-icon>
              <span class="tbl-name" :title="tbl.tableName">{{ tbl.tableName }}</span>
              <el-tooltip
                :content="isTableGranted(tbl.tableName) ? '当前表已获查询授权，点击可续期' : '即用即申：快捷申请该表限时只读权限'"
                placement="top"
              >
                <el-button
                  size="small"
                  link
                  :type="isTableGranted(tbl.tableName) ? 'success' : 'warning'"
                  :icon="isTableGranted(tbl.tableName) ? Key : Lock"
                  style="margin-left: auto; padding: 0 2px;"
                  @click.stop="openQuickAccessDrawer([tbl.tableName])"
                />
              </el-tooltip>
            </div>
            <div class="tbl-item-desc" v-if="tbl.tableComment">
              {{ tbl.tableComment }}
            </div>
          </div>

          <div v-if="!tablesLoading && filteredTables.length === 0" class="empty-tables-tip">
            {{ selectedDbName ? '当前库下未发现数据表' : '请先在上方选择实例与数据库' }}
          </div>
        </div>
      </div>

      <!-- 右侧：多查询窗口标签栏 + SQL 编辑区与多结果展示 -->
      <div class="right-query-main">
        <!-- 多查询窗口标签栏 -->
        <div class="query-tabs-header-bar">
          <el-tabs
            v-model="activeTabId"
            type="card"
            editable
            @edit="handleTabEdit"
            class="multi-query-tabs"
          >
            <el-tab-pane
              v-for="tab in queryTabs"
              :key="tab.id"
              :name="tab.id"
            >
              <template #label>
                <div class="tab-pill-label" @dblclick="handleRenameTab(tab)">
                  <el-icon style="margin-right: 4px; font-size: 13px;"><Document /></el-icon>
                  <span class="tab-title-text" :title="tab.name">{{ tab.name }}</span>
                  <span v-if="tab.result && tab.result.success" class="tab-rows-tag">
                    {{ tab.result.totalRows }}行{{ tab.resultFrozen && tab.id !== activeTabId ? '·已冻结' : '' }}
                  </span>
                  <span v-else-if="tab.result && !tab.result.success" class="tab-err-tag">
                    报错
                  </span>
                  <el-tooltip content="重命名窗口" placement="top" :show-after="500">
                    <el-icon class="tab-edit-icon" @click.stop="handleRenameTab(tab)"><EditPen /></el-icon>
                  </el-tooltip>
                </div>
              </template>
            </el-tab-pane>
          </el-tabs>
        </div>

        <!-- P8: 多人实时协作排障条（队友光标徽标、共享 SQL、行内批注与共享结果快照） -->
        <LiveCollabRoomBar
          v-if="currentTab"
          :instance-id="selectedInstanceId"
          :db-name="selectedDbName"
          :current-sql="currentTab.sql"
          :cursor-line="editorCursorPos.lineNumber"
          :cursor-column="editorCursorPos.column"
          :current-username="userStore.userInfo?.username || userStore.realName || 'me'"
          @apply-shared-sql="handleApplyPowerSql"
          @apply-shared-result="handleApplyPowerResult"
        />

        <!-- SQL 编辑器卡片 -->
        <div class="editor-box" v-if="currentTab">
          <div class="editor-tools">
            <div class="tools-left">
              <span class="editor-label">
                <el-icon><EditPen /></el-icon>
                <span><b>{{ currentTab.name }}</b> · 只读 SQL 查询</span>
              </span>
              <el-tag size="small" effect="plain" type="info" class="quick-sql-tag" :title="currentActiveTable ? '' : '未选择数据表，将插入「表名」占位符'" @click="setSql(buildSelectSql(currentActiveTable || '表名', 50))">
                SELECT *
              </el-tag>
              <el-tag size="small" effect="plain" type="info" class="quick-sql-tag" :title="currentActiveTable ? '' : '未选择数据表，将插入「表名」占位符'" @click="setSql(`SELECT COUNT(*) FROM ${currentActiveTable || '表名'};`)">
                COUNT(*)
              </el-tag>
              <el-tag size="small" effect="plain" type="info" class="quick-sql-tag" @click="setSql(buildShowTablesSql())">
                SHOW TABLES
              </el-tag>
              <el-tag size="small" effect="plain" type="info" class="quick-sql-tag" :title="currentActiveTable ? '' : '未选择数据表，将插入「表名」占位符'" @click="setSql(buildDescribeSql(currentActiveTable || '表名'))">
                DESC 表结构
              </el-tag>
            </div>
            <div class="tools-right">
              <el-button
                size="small"
                type="primary"
                plain
                :icon="CaretRight"
                :loading="currentTab?.loading || false"
                :disabled="!isQuerySupported"
                @click="handleExecuteCurrentStatement"
              >
                执行当前 (Ctrl+Enter)
              </el-button>
              <el-button
                size="small"
                :icon="VideoPlay"
                :loading="currentTab?.loading || false"
                :disabled="!isQuerySupported"
                @click="handleExecuteAllSql"
              >
                执行全部
              </el-button>
              <el-button
                size="small"
                type="success"
                plain
                title="AI 内联改写选中或当前 SQL 并以绿/红差异预览 (Ctrl+I)"
                :disabled="!currentTab.sql || !currentTab.sql.trim()"
                @click="openInlineAiDiffToolbar"
              >
                AI 改写 (Ctrl+I)
              </el-button>
              <el-button-group size="small">
                <el-button
                  :type="splitEditorMode === 'horizontal' ? 'primary' : 'default'"
                  title="左右分屏对照 DDL 或其他标签页"
                  @click="toggleSplitMode('horizontal')"
                >
                  左右分屏
                </el-button>
                <el-button
                  :type="splitEditorMode === 'vertical' ? 'primary' : 'default'"
                  title="上下分屏对照 DDL 或其他标签页"
                  @click="toggleSplitMode('vertical')"
                >
                  上下分屏
                </el-button>
              </el-button-group>
              <el-button
                size="small"
                :icon="MagicStick"
                :disabled="!currentTab.sql || !currentTab.sql.trim()"
                title="格式化当前 SQL (Ctrl+Shift+F)"
                @click="handleFormatCurrentSql"
              >
                格式化
              </el-button>
              <el-button
                size="small"
                plain
                title="将光标处表名/列名后缀 (.sel / .cnt / .nn / .desc / .grp) 快捷展开为 SQL"
                @click="handleExpandPostfixAtCursor"
              >
                后缀展开
              </el-button>
              <el-button
                size="small"
                plain
                title="将 MyBatis / Hibernate 日志合并还原为可执行 SQL"
                @click="openPowerDrawer('orm-log')"
              >
                ORM 日志还原
              </el-button>
              <el-button
                size="small"
                :icon="Clock"
                @click="openHistoryDrawer"
              >
                查询历史{{ localHistory.length > 0 ? ` (${localHistory.length})` : '' }}
              </el-button>
              <el-button
                size="small"
                :icon="Star"
                :disabled="!currentTab.sql || !currentTab.sql.trim()"
                @click="openSaveQueryDialog"
              >
                收藏
              </el-button>
              <el-button size="small" type="warning" plain :icon="Key" @click="openQuickAccessDrawer(currentActiveTable ? [currentActiveTable] : [])">
                申请库表权限
              </el-button>
              <el-button size="small" type="success" plain @click="router.push('/data-export')">
                大表异步导出
              </el-button>
              <el-button size="small" link @click="currentTab.sql = ''">清空语句</el-button>
            </div>
          </div>

          <!-- P8: Ctrl+I 内联 AI 改写绿/红 Diff 栏（Tab 采纳 / Esc 放弃） -->
          <InlineAiDiffWidget
            v-model:visible="inlineAiVisible"
            :selected-sql="inlineAiTargetSql"
            :is-selection="inlineAiIsSelection"
            :instance-id="selectedInstanceId"
            :db-name="selectedDbName"
            :tables="currentTab.queriedTables"
            @accept="handleAcceptInlineAiRewrite"
          />

          <!-- P8: 可切换单屏 / 左右分屏 / 上下分屏 SQL 编辑器容器 -->
          <SplitSqlEditorPane
            v-model:split-mode="splitEditorMode"
            v-model:ratio-pct="splitRatioPct"
            :tabs="splitTabOptions"
            :active-tab-id="activeTabId"
            :active-table-name="currentActiveTable"
            :table-columns="tableColumnsData"
            :instance-id="selectedInstanceId"
            :db-name="selectedDbName"
            :tables="completionTables"
            @update-tab-sql="handleUpdateSecondaryTabSql"
            @run-secondary-sql="handleRunSecondarySplitSql"
            @swap-with-primary="handleSwapSplitPrimary"
          >
            <template #primary>
              <MonacoSqlEditor
                ref="sqlEditorRef"
                v-model="currentTab.sql"
                height="170px"
                class="data-query-monaco"
                :instance-id="selectedInstanceId"
                :db-name="selectedDbName"
                :tables="completionTables"
                placeholder="请输入只读 SQL 查询语句（如：SELECT * FROM 表名 LIMIT 50;），按 Ctrl+Enter 执行、Ctrl+I 唤起 AI 内联改写..."
                @run-sql="handleMonacoRunSql"
                @inline-ai="handleOpenInlineAiFromMonaco"
                @cursor-change="handleMonacoCursorChange"
              />
            </template>
          </SplitSqlEditorPane>
        </div>

        <!-- 结果展示 Tabs：数据结果集 vs 表结构定义 -->
        <div class="result-tabs-container" v-if="currentTab">
          <el-tabs v-model="currentTab.resultTab" class="custom-result-tabs">
            <!-- 结果集页签 -->
            <el-tab-pane label="数据结果集 (Data Grid)" name="data_grid">
              <div class="grid-card">
                <div class="grid-status-bar">
                  <div class="status-left">
                    <span class="status-tag" :class="{ success: currentTab.result?.success, error: currentTab.result && !currentTab.result.success }">
                      {{ currentTab.result ? (currentTab.result.success ? '查询成功' : '执行失败') : '就绪' }}
                    </span>
                    <span v-if="currentTab.result" class="meta-text">
                      目标库：<b>{{ currentTab.result.databaseName }}</b> | 返回：<b>{{ currentTab.result.totalRows }}</b> 行 | 耗时：<b>{{ currentTab.result.durationMs }}ms</b>
                      <span v-if="currentTab.result.effectiveMaxRows" style="margin-left: 6px; color: var(--c-text-3);">
                        (上限 {{ currentTab.result.effectiveMaxRows }} 行 · 超时 {{ currentTab.result.effectiveTimeoutSec || 15 }}s)
                      </span>
                      <el-tag
                        v-if="currentTab.result.routeNode"
                        size="small"
                        :type="currentTab.result.routeNode === 'SLAVE' ? 'success' : 'warning'"
                        effect="light"
                        style="margin-left: 8px; font-weight: 500;"
                        :title="currentTab.result.routeDescription"
                      >
                        {{ currentTab.result.routeNode === 'SLAVE' ? '只读从库 (Slave)' : '核心主库 (Master)' }}
                      </el-tag>
                      <el-tag
                        v-if="currentTab.result.truncatedCellsCount > 0"
                        size="small"
                        type="warning"
                        effect="plain"
                        style="margin-left: 6px;"
                        title="大文本或二进制列已在服务端安全截断以保护浏览器性能"
                      >
                        已截断 {{ currentTab.result.truncatedCellsCount }} 个大字段/二进制值
                      </el-tag>
                      <el-tag
                        v-if="currentTab.result.page && currentTab.result.page > 1"
                        size="small"
                        type="info"
                        effect="plain"
                        style="margin-left: 6px;"
                      >
                        服务端第 {{ currentTab.result.page }} 页
                      </el-tag>
                      <el-button
                        v-if="currentTab.result.hasMore"
                        size="small"
                        type="primary"
                        link
                        style="margin-left: 8px;"
                        :loading="currentTab.loading"
                        @click="handleLoadNextServerPage"
                      >
                        还有更多行 · 加载服务端下一页 →
                      </el-button>
                    </span>
                    <span v-else class="meta-text">
                      点击左侧表名或在上方输入 SQL 点击【执行查询】
                    </span>
                  </div>
                  <div class="status-right" v-if="currentTab.result && currentTab.result.rows && currentTab.result.rows.length > 0">
                    <el-tag
                      v-if="myRowBudgetSummary"
                      size="small"
                      :type="myRowBudgetSummary.circuitBroken ? 'danger' : 'info'"
                      effect="plain"
                      style="margin-right: 4px;"
                    >
                      今日敏感行配额：{{ myRowBudgetSummary.label }}
                    </el-tag>
                    <el-button
                      size="small"
                      :type="useVirtualGrid ? 'primary' : 'default'"
                      plain
                      @click="useVirtualGrid = !useVirtualGrid"
                    >
                      {{ useVirtualGrid ? '双轴虚拟网格' : '切换虚拟网格' }}
                    </el-button>
                    <el-tooltip
                      :disabled="isQueryExportSupported"
                      content="当前实例未开放数据导出/复制权限"
                      placement="top"
                    >
                      <span>
                        <el-button
                          size="small"
                          :icon="DocumentCopy"
                          :disabled="!isQueryExportSupported || pagedQueryResultRows.length === 0"
                          @click="handleCopyCurrentPageTsv"
                        >
                          复制当前页 TSV
                        </el-button>
                      </span>
                    </el-tooltip>
                    <el-input
                      v-model="currentTab.filterText"
                      placeholder="在当前窗口结果中过滤..."
                      size="small"
                      clearable
                      style="width: 200px;"
                    />
                  </div>
                </div>

                <!-- 错误报错提示（命中未授权库表时提供内嵌一键申请抽屉） -->
                <div v-if="currentTab.result && !currentTab.result.success" style="padding: 14px;">
                  <el-alert
                    :title="currentTab.result.errorMessage || '查询报错'"
                    type="error"
                    :closable="false"
                    show-icon
                  >
                    <template v-if="isUnauthorizedTableError(currentTab.result.errorMessage)" #default>
                      <div style="margin-top: 8px; display: flex; align-items: center; gap: 10px; flex-wrap: wrap;">
                        <span style="font-size: 12px; color: var(--c-text-2);">
                          无需跳转页面，可直接在此申请目标库表的临时只读权限：
                        </span>
                        <el-button
                          size="small"
                          type="warning"
                          :icon="Key"
                          @click="openQuickAccessForSql(currentTab.sql)"
                        >
                          立即申请库表查询权限
                        </el-button>
                      </div>
                    </template>
                  </el-alert>
                </div>

                <!-- 动态表格（支持双轴高性能虚拟结果网格与经典分页双模式切换） -->
                <div v-if="currentTab.result && currentTab.result.success" class="table-render-wrap">
                  <WebVirtualResultGrid
                    v-if="useVirtualGrid"
                    :columns="currentTab.result.columns || []"
                    :rows="sortedQueryResultRows"
                    :column-meta-map="columnMetaByName"
                    :get-mask-rule="getMaskRuleForCol"
                    :export-allowed="isQueryExportSupported"
                    :watermark-user="userStore.userInfo?.username || 'user'"
                    :watermark-tenant="String(userStore.userInfo?.tenantId || '1')"
                    :table-name-hint="currentActiveTable || selectedDbName || 'query_result'"
                    :pinned-label="pinnedResultSnapshot?.label || ''"
                    :enable-related-rows="true"
                    :max-height="410"
                    @drill-related-rows="handleDrillRelatedRows"
                    @pin-result="handlePinResultSnapshot"
                    @open-pinned-diff="pinnedDiffDialogVisible = true"
                  />
                  <template v-else>
                  <el-table
                    :key="`${currentTab.id}_${currentTab.resultVersion}`"
                    :data="pagedQueryResultRows"
                    :default-sort="currentTabDefaultSort"
                    size="small"
                    border
                    stripe
                    highlight-current-row
                    height="360px"
                    class="result-data-table"
                    style="width: 100%; font-family: monospace;"
                    @sort-change="handleResultSortChange"
                  >
                    <el-table-column type="index" :index="getRowIndex" label="#" width="56" align="center" fixed />
                    <el-table-column
                      v-for="col in (currentTab.result.columns || [])"
                      :key="col"
                      :prop="col"
                      :label="col"
                      sortable="custom"
                      min-width="155"
                      show-overflow-tooltip
                    >
                      <template #header>
                        <el-tooltip
                          :disabled="!getColumnMeta(col)"
                          :content="getColumnTooltip(col)"
                          placement="top"
                          :show-after="200"
                        >
                          <div class="grid-col-header">
                            <div class="grid-col-header-top">
                              <span class="grid-col-name">{{ col }}</span>
                              <el-tag
                                v-if="getMaskRuleForCol(col)"
                                size="small"
                                type="warning"
                                effect="light"
                                class="grid-mask-badge"
                              >
                                {{ getMaskRuleForCol(col) }}
                              </el-tag>
                            </div>
                            <span v-if="getColumnMeta(col)?.columnComment" class="grid-col-comment">
                              {{ getColumnMeta(col)?.columnComment }}
                            </span>
                          </div>
                        </el-tooltip>
                      </template>
                      <template #default="{ row }">
                        <div
                          class="grid-cell-wrap"
                          :class="{ 'is-copyable': isQueryExportSupported }"
                          :title="isQueryExportSupported ? `${row[col] ?? ''}（双击复制单元格）` : String(row[col] ?? '')"
                          @dblclick="handleCopyCellValue(row[col])"
                        >
                          <span
                            class="grid-cell-value"
                            :class="{ 'null-val': row[col] === 'NULL', 'masked-val': !!getMaskRuleForCol(col) }"
                          >
                            {{ row[col] }}
                          </span>
                          <div class="grid-cell-suffix">
                            <el-tooltip
                              v-if="getMaskRuleForCol(col) && row[col] !== 'NULL'"
                              :content="`该字段已生效【${getMaskRuleForCol(col)}】动态脱敏保护`"
                              placement="top"
                            >
                              <el-tag size="small" type="danger" effect="plain" style="font-size: 10px; height: 16px; line-height: 14px; padding: 0 3px;">
                                脱敏
                              </el-tag>
                            </el-tooltip>
                            <el-tooltip
                              v-if="isQueryExportSupported"
                              content="复制单元格内容"
                              placement="top"
                              :show-after="300"
                            >
                              <el-icon class="cell-copy-btn" @click.stop="handleCopyCellValue(row[col])">
                                <DocumentCopy />
                              </el-icon>
                            </el-tooltip>
                          </div>
                        </div>
                      </template>
                    </el-table-column>
                    <el-table-column label="操作" width="92" align="center" fixed="right">
                      <template #default="{ row }">
                        <el-tooltip
                          :disabled="isQueryExportSupported"
                          content="当前实例未开放数据导出/复制权限"
                          placement="left"
                        >
                          <span>
                            <el-button
                              size="small"
                              link
                              type="primary"
                              :disabled="!isQueryExportSupported"
                              @click="handleCopyRowJson(row)"
                            >
                              复制 JSON
                            </el-button>
                          </span>
                        </el-tooltip>
                      </template>
                    </el-table-column>
                  </el-table>

                  <!-- 查询结果分页栏 -->
                  <div class="pagination-bar" style="display: flex; justify-content: flex-end; margin-top: 10px;">
                    <el-pagination
                      v-model:current-page="currentTab.currentPage"
                      v-model:page-size="currentTab.pageSize"
                      :page-sizes="[20, 50, 100, 200]"
                      :total="sortedQueryResultRows.length"
                      layout="total, sizes, prev, pager, next, jumper"
                      background
                      small
                    />
                  </div>
                  </template>

                  <!-- P7: 外键关联行主子表底部联动分栏（Master-Detail） -->
                  <RelatedRowsMasterDetailPane
                    :visible="relatedRowsPane.visible"
                    :instance-id="selectedInstanceId"
                    :db-name="selectedDbName"
                    :table-name="relatedRowsPane.tableName"
                    :column-name="relatedRowsPane.columnName"
                    :cell-value="relatedRowsPane.cellValue"
                    :row-data="relatedRowsPane.rowData"
                    @close="closeRelatedRowsPane"
                    @apply-sql="handleApplyPowerSql"
                    @drill-deeper="handleDrillDeeperRelated"
                  />
                </div>

                <div v-if="!currentTab.result" class="empty-result-placeholder">
                  <el-empty description="在左侧点击任意数据表或输入 SELECT 语句开始查询" />
                </div>
              </div>
            </el-tab-pane>

            <!-- 表结构元数据页签（P4 模块化子组件） -->
            <el-tab-pane label="表结构元数据 (Schema)" name="schema">
              <DataQuerySchemaPane
                :table-name="currentActiveTable"
                :columns="tableColumnsData"
                :loading="columnsLoading"
                @refresh="loadTableColumns(currentActiveTable)"
              />
            </el-tab-pane>
          </el-tabs>
        </div>
      </div>
    </div>

    <!-- SQL 执行计划 (EXPLAIN) 深度分析弹窗（P4 模块化子组件） -->
    <DataQueryExplainDialog
      v-model="explainDialogVisible"
      :explain-result="explainResult"
      :diagnostics="explainDiagnostics"
    />

    <!-- P4: 受控 Text-to-SQL 自然语言生成只读查询侧栏（仅传 DDL 结构，绝不上传业务数据） -->
    <TextToSqlDrawer
      v-model="textToSqlDrawerVisible"
      :instance-id="selectedInstanceId"
      :db-name="selectedDbName"
      :tables="tableList"
      @apply-sql="handleApplyGeneratedSql"
    />

    <!-- P6: 跨库联邦 SQL / 团队参数化共享库与短链 / 数据质量剖析直方图 / ORM 日志还原 -->
    <WebQueryPowerDrawers
      :active-drawer="activePowerDrawer"
      :instances="instances"
      :selected-instance-id="selectedInstanceId"
      :selected-db-name="selectedDbName"
      :active-table-name="currentActiveTable"
      :current-sql="currentTab?.sql || ''"
      :local-columns="currentTab?.result?.columns || []"
      :local-rows="currentTab?.result?.rows || []"
      :permalink-code="activePermalinkCode"
      @close="closePowerDrawer"
      @apply-sql="handleApplyPowerSql"
      @apply-result="handleApplyPowerResult"
    />

    <!-- P7: 钉住结果集左右并排差异比对弹窗（静态同步引入） -->
    <PinnedResultDiffDialog
      v-model="pinnedDiffDialogVisible"
      :pinned-snapshot="pinnedResultSnapshot"
      :current-columns="currentTab?.result?.columns || []"
      :current-rows="sortedQueryResultRows"
      :current-label="currentTab?.name || '当前窗口'"
    />

    <!-- P7 模块化子组件：范围选择器 / 收藏弹窗 / 权限快捷申请抽屉 / 快捷键速查 -->
    <DataQueryQuickModals
      v-model:scope-picker-visible="scopePickerVisible"
      :scope-candidates="scopeCandidates"
      v-model:save-query-dialog-visible="saveQueryDialogVisible"
      v-model:save-query-title="saveQueryTitle"
      :save-query-submitting="saveQuerySubmitting"
      :current-sql="currentTab?.sql || ''"
      :instance-label="currentSelectedInstance?.name || (selectedInstanceId ? `实例 #${selectedInstanceId}` : '未选择实例')"
      :db-name="selectedDbName"
      v-model:quick-access-drawer-visible="quickAccessDrawerVisible"
      :quick-access-submitting="quickAccessSubmitting"
      :quick-access-form="quickAccessForm"
      v-model:shortcut-help-visible="shortcutHelpVisible"
      :shortcut-list="ideShortcutList"
      @choose-scope="executeChosenScope"
      @submit-save-query="submitSaveQuery"
      @submit-quick-access="submitQuickAccessRequest"
      @navigate-query-access="router.push('/query-access')"
    />

    <!-- SQL 查询历史与收藏抽屉（P7 模块化子组件） -->
    <DataQueryHistoryDrawer
      v-model="historyDrawerVisible"
      v-model:active-tab="historyActiveTab"
      :local-history-count="localHistory.length"
      v-model:local-history-keyword="localHistoryKeyword"
      :filtered-local-history="filteredLocalHistory"
      :can-view-server-history="canViewServerHistory"
      v-model:server-history-keyword="serverHistoryKeyword"
      v-model:server-history-only-mine="serverHistoryOnlyMine"
      :server-history-loading="serverHistoryLoading"
      :server-history-error="serverHistoryError"
      :server-history-list="serverHistoryList"
      v-model:my-history-keyword="myHistoryKeyword"
      :my-history-loading="myHistoryLoading"
      :my-history-list="myHistoryList"
      :saved-queries-count="savedQueries.length"
      v-model:saved-keyword="savedKeyword"
      :saved-loading="savedLoading"
      :filtered-saved-queries="filteredSavedQueries"
      :format-time="formatHistoryTime"
      :saved-target-label="savedTargetLabel"
      @tab-change="handleHistoryTabChange"
      @clear-local-history="clearLocalHistory"
      @apply-sql="applyHistorySql"
      @delete-local-item="deleteLocalHistoryItem"
      @fetch-server-history="fetchServerHistory"
      @fetch-my-history="fetchMyHistory"
      @fetch-saved-queries="fetchSavedQueries"
      @apply-saved="applySavedQuery"
      @rename-saved="renameSavedQuery"
      @delete-saved="deleteSavedQuery"
    />

    <!-- P8: 当前 SQL 字段级血缘实时预览弹窗 -->
    <el-dialog
      v-model="quickLineageVisible"
      title="当前 SQL 字段级数据血缘预览"
      width="860px"
      append-to-body
    >
      <div style="display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 10px;">
        <span style="font-size: 12.5px; color: var(--c-text-3);">
          已提取 <b>{{ quickLineageEdges.length }}</b> 条字段级映射边（含敏感脱敏级别继承标记）
        </span>
        <el-button size="small" type="primary" plain @click="goToFullLineageHub">
          前往完整血缘与爆炸半径中心 →
        </el-button>
      </div>
      <div v-if="quickLineageSvg.edges.length > 0" style="overflow-x: auto; border: 1px solid var(--c-border); border-radius: 8px; padding: 8px; background: var(--c-muted-bg); margin-bottom: 10px;">
        <svg :viewBox="`0 0 ${quickLineageSvg.width} ${quickLineageSvg.height}`" width="100%" :height="quickLineageSvg.height" role="img" aria-label="当前 SQL 字段血缘图">
          <g v-for="edge in quickLineageSvg.edges" :key="edge.id">
            <path :d="edge.pathD" fill="none" :stroke="edge.maskMeta.stroke" stroke-width="2" />
          </g>
          <g v-for="node in quickLineageSvg.sourceNodes" :key="node.id">
            <rect :x="node.x" :y="node.y" :width="node.width" :height="node.height" rx="8" fill="var(--c-surface)" :stroke="node.maskMeta.stroke" stroke-width="1.5" />
            <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">{{ node.tableOrObject }}</text>
            <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-accent)">.{{ node.columnName }} ({{ node.maskMeta.level }})</text>
          </g>
          <g v-for="node in quickLineageSvg.targetNodes" :key="node.id">
            <rect :x="node.x" :y="node.y" :width="node.width" :height="node.height" rx="8" fill="var(--c-surface)" :stroke="node.maskMeta.stroke" stroke-width="1.5" />
            <text :x="node.x + 12" :y="node.y + 21" font-size="11.5" font-weight="700" fill="var(--c-text)">{{ node.tableOrObject }}</text>
            <text :x="node.x + 12" :y="node.y + 39" font-size="12" font-family="monospace" fill="var(--c-success)">.{{ node.columnName }}</text>
          </g>
        </svg>
      </div>
      <el-table v-if="quickLineageEdges.length > 0" :data="quickLineageEdges" size="small" border stripe max-height="220">
        <el-table-column label="源表字段" min-width="180">
          <template #default="{ row }"><code>{{ row.sourceTable }}.{{ row.sourceColumn }}</code></template>
        </el-table-column>
        <el-table-column label="输出列" min-width="160">
          <template #default="{ row }"><code>{{ row.targetName }}.{{ row.targetColumn }}</code></template>
        </el-table-column>
        <el-table-column prop="transformExpr" label="投影 / 转换表达式" min-width="190" show-overflow-tooltip />
        <el-table-column label="继承敏感级别" width="110" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.inheritedMaskLevel === 'L4' ? 'danger' : (row.inheritedMaskLevel === 'L3' ? 'warning' : 'info')">
              {{ row.inheritedMaskLevel || 'NONE' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="未能从当前 SQL 中提取出表列投影血缘，请检查 SELECT 字段与 FROM 表名" :image-size="52" />
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, shallowRef, computed, markRaw, onMounted, onBeforeUnmount, watch, nextTick } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  CopyDocument, DocumentCopy, VideoPlay, Download, Grid,
  Tickets, Refresh, Search, EditPen, Hide, Document, Fold, Expand,
  Clock, CaretRight, Star, Key, Lock, MagicStick, QuestionFilled
} from '@element-plus/icons-vue'
import request from '../utils/request'
import { useUserStore } from '../store/user'
import { normalizeSql } from '../utils/sqlNormalize'
import MonacoSqlEditor from '../components/MonacoSqlEditor.vue'
import WebVirtualResultGrid from '../components/query/WebVirtualResultGrid.vue'
import TextToSqlDrawer from '../components/TextToSqlDrawer.vue'
import DataQueryExplainDialog from '../components/DataQueryExplainDialog.vue'
import DataQuerySchemaPane from '../components/DataQuerySchemaPane.vue'
import WebQueryPowerDrawers, { type PowerDrawerKind } from '../components/query/WebQueryPowerDrawers.vue'
import RelatedRowsMasterDetailPane from '../components/query/RelatedRowsMasterDetailPane.vue'
import PinnedResultDiffDialog from '../components/query/PinnedResultDiffDialog.vue'
import DataQueryQuickModals from '../components/query/DataQueryQuickModals.vue'
import DataQueryHistoryDrawer from '../components/query/DataQueryHistoryDrawer.vue'
import SplitSqlEditorPane from '../components/query/SplitSqlEditorPane.vue'
import InlineAiDiffWidget from '../components/query/InlineAiDiffWidget.vue'
import LiveCollabRoomBar from '../components/query/LiveCollabRoomBar.vue'
import {
  buildColumnLineageSvgLayout,
  extractLocalColumnLineageFromSql,
  type ColumnLineageEdgeItem,
  type SplitEditorMode
} from '../utils/nextGenGovernanceTools'
import {
  freezeTabResultSnapshot,
  type PinnedResultSnapshot
} from '../utils/ultimateParityHelpers'
import type { GridRow } from '../utils/webGridTools'
import {
  extractWebExecutableRanges,
  type WebExecutableRange
} from '../utils/webSqlIntel'
import { embedBlindWatermark } from '../utils/blindWatermark'
import {
  seedWebTablesCache,
  seedWebColumnsCache,
  fetchWebColumnsCached,
  extractSqlTableReferences,
  type WebTableMeta,
  type WebColumnMeta
} from '../utils/monacoSqlCompletion'
import {
  capSqlForStorage,
  getScopedSqlStorageKey
} from '../utils/sqlCompletionCache'
import { isHarmonyRuntime, saveFileViaHarmony } from '../utils/harmony'

const router = useRouter()
const route = useRoute()
const userStore = useUserStore()

const showRestoredDraftBanner = ref(false)
const textToSqlDrawerVisible = ref(false)
const activePowerDrawer = ref<PowerDrawerKind>('none')
const activePermalinkCode = ref('')
const scopePickerVisible = ref(false)
const scopeCandidates = ref<WebExecutableRange[]>([])

// P8: 分屏编辑器、Ctrl+I 内联 AI 改写、协作光标与快速 SQL 字段血缘预览
const splitEditorMode = ref<SplitEditorMode>('none')
const splitRatioPct = ref(50)
const inlineAiVisible = ref(false)
const inlineAiTargetSql = ref('')
const inlineAiIsSelection = ref(false)
const editorCursorPos = ref({ lineNumber: 1, column: 1 })
const quickLineageVisible = ref(false)
const quickLineageLoading = ref(false)
const quickLineageEdges = ref<ColumnLineageEdgeItem[]>([])

const quickLineageSvg = computed(() =>
  buildColumnLineageSvgLayout(quickLineageEdges.value, { width: 800, nodeWidth: 230, nodeHeight: 50 })
)

const splitTabOptions = computed(() =>
  queryTabs.value.map((t) => ({ id: t.id, name: t.name, sql: t.sql }))
)

const toggleSplitMode = (mode: 'horizontal' | 'vertical') => {
  splitEditorMode.value = splitEditorMode.value === mode ? 'none' : mode
  nextTick(() => sqlEditorRef.value?.layout())
}

const handleUpdateSecondaryTabSql = (payload: { tabId: string; sql: string }) => {
  const target = queryTabs.value.find((t) => t.id === payload.tabId)
  if (target) {
    target.sql = payload.sql
  }
}

const handleRunSecondarySplitSql = (sql: string) => {
  if (sql && sql.trim()) {
    handleExecuteQuery(sql)
  }
}

const handleSwapSplitPrimary = (secondarySql: string) => {
  if (!currentTab.value || !secondarySql) return
  currentTab.value.sql = secondarySql
  ElMessage.success('已将副窗 SQL 载入主编辑器')
}

const handleMonacoCursorChange = (pos: { lineNumber: number; column: number }) => {
  editorCursorPos.value = pos
}

const handleOpenInlineAiFromMonaco = (payload: { sql: string; isSelection: boolean }) => {
  const sql = (payload?.sql || currentTab.value?.sql || '').trim()
  if (!sql) {
    ElMessage.warning('请先输入或选中需要 AI 改写的 SQL')
    return
  }
  inlineAiTargetSql.value = sql
  inlineAiIsSelection.value = Boolean(payload?.isSelection)
  inlineAiVisible.value = true
}

const openInlineAiDiffToolbar = () => {
  const picked = sqlEditorRef.value?.getSelectedOrCurrentStatement()
  handleOpenInlineAiFromMonaco({
    sql: picked?.sql || currentTab.value?.sql || '',
    isSelection: Boolean(picked?.isSelection)
  })
}

const handleAcceptInlineAiRewrite = (payload: { rewrittenSql: string; isSelection: boolean }) => {
  if (!currentTab.value || !payload?.rewrittenSql) return
  if (sqlEditorRef.value?.replaceSelectionOrAll) {
    sqlEditorRef.value.replaceSelectionOrAll(payload.rewrittenSql, payload.isSelection)
  } else {
    currentTab.value.sql = payload.rewrittenSql
  }
  ElMessage.success('已采纳 AI 改写后的 SQL')
}

const openQuickLineagePreview = async () => {
  const sql = (sqlEditorRef.value?.getSelectedOrCurrentStatement()?.sql || currentTab.value?.sql || '').trim()
  if (!sql) {
    ElMessage.warning('请先输入一条 SQL 查询语句')
    return
  }
  quickLineageLoading.value = true
  try {
    const res: any = await request.post(
      '/v1/nextgen-gov/lineage/analyze-sql',
      {
        instanceId: selectedInstanceId.value || undefined,
        dbName: selectedDbName.value || undefined,
        targetType: 'SAVED_QUERY',
        targetName: currentTab.value?.name || 'current_query',
        sql
      },
      { silentError: true } as any
    )
    const d = res?.data
    const list = Array.isArray(d) ? d : Array.isArray(d?.edges) ? d.edges : []
    quickLineageEdges.value =
      list.length > 0
        ? list.map((it: any) => ({
            sourceTable: it.sourceTable || it.source_table || '',
            sourceColumn: it.sourceColumn || it.source_column || '',
            targetType: it.targetType || it.target_type || 'QUERY',
            targetName: it.targetName || it.target_name || 'current_query',
            targetColumn: it.targetColumn || it.target_column || '',
            transformExpr: it.transformExpr || it.transform_expr || '',
            inheritedMaskLevel: it.inheritedMaskLevel || it.inherited_mask_level || 'NONE'
          }))
        : extractLocalColumnLineageFromSql(sql, currentTab.value?.name || 'current_query')
  } catch {
    quickLineageEdges.value = extractLocalColumnLineageFromSql(sql, currentTab.value?.name || 'current_query')
  } finally {
    quickLineageLoading.value = false
    quickLineageVisible.value = true
  }
}

const goToFullLineageHub = () => {
  quickLineageVisible.value = false
  router.push({
    path: '/data-service-hub',
    query: {
      tab: 'lineage',
      ...(selectedInstanceId.value ? { instanceId: String(selectedInstanceId.value) } : {}),
      ...(selectedDbName.value ? { dbName: selectedDbName.value } : {})
    }
  })
}

// P7: 钉住结果快照 (shallowRef 降低大快照响应式追踪开销) 与左右并排比对弹窗
const pinnedResultSnapshot = shallowRef<PinnedResultSnapshot | null>(null)
const pinnedDiffDialogVisible = ref(false)

// P7: 外键关联行主子表底部联动分栏状态
const relatedRowsPane = ref<{
  visible: boolean
  tableName: string
  columnName: string
  cellValue: unknown
  rowData: Record<string, unknown> | null
}>({
  visible: false,
  tableName: '',
  columnName: '',
  cellValue: null,
  rowData: null
})

const handlePinResultSnapshot = (payload: { columns: string[]; rows: GridRow[] }) => {
  const now = new Date()
  const hhmmss = `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(now.getSeconds()).padStart(2, '0')}`
  const recs = payload.rows.map((r) => {
    if (r && !Array.isArray(r) && typeof r === 'object') return r as Record<string, unknown>
    const rec: Record<string, unknown> = {}
    payload.columns.forEach((c, idx) => { rec[c] = Array.isArray(r) ? r[idx] : undefined })
    return rec
  })
  pinnedResultSnapshot.value = Object.freeze({
    id: `pin_${Date.now()}`,
    label: `${currentTab.value?.name || '快照'} @${hhmmss}`,
    tableName: currentActiveTable.value || selectedDbName.value || 'query_result',
    pinnedAt: hhmmss,
    columns: Object.freeze([...payload.columns]) as unknown as string[],
    rows: Object.freeze(recs) as unknown as Array<Record<string, unknown>>
  })
  ElMessage.success(`已钉住基线快照【${pinnedResultSnapshot.value.label}】（${recs.length} 行），执行新查询后可一键左右并排比对`)
}

const handleDrillRelatedRows = (payload: { column: string; value: unknown; row: GridRow; rowIndex: number }) => {
  const targetTable = currentTab.value?.queriedTables?.[0] || currentActiveTable.value
  if (!targetTable) {
    ElMessage.warning('未能识别当前结果所属数据表，请先从左侧选择表或在 SQL 中指定表名')
    return
  }
  const rowObj =
    payload.row && !Array.isArray(payload.row) && typeof payload.row === 'object'
      ? (payload.row as Record<string, unknown>)
      : null
  relatedRowsPane.value = {
    visible: true,
    tableName: targetTable,
    columnName: payload.column,
    cellValue: payload.value,
    rowData: rowObj
  }
}

const handleDrillDeeperRelated = (payload: { tableName: string; columnName: string; cellValue: unknown; rowData: Record<string, unknown> }) => {
  relatedRowsPane.value = {
    visible: true,
    tableName: payload.tableName,
    columnName: payload.columnName,
    cellValue: payload.cellValue,
    rowData: payload.rowData
  }
}

const closeRelatedRowsPane = () => {
  relatedRowsPane.value.visible = false
}

const openPowerDrawer = (kind: PowerDrawerKind) => {
  activePowerDrawer.value = kind
}

const closePowerDrawer = () => {
  activePowerDrawer.value = 'none'
}

const handleApplyPowerSql = (sql: string) => {
  if (!currentTab.value || !sql) return
  currentTab.value.sql = sql
  ElMessage.success('已填入主查询编辑器')
}

const handleApplyPowerResult = (payload: { sql: string; result: any; label?: string }) => {
  if (!currentTab.value) return
  currentTab.value.sql = payload.sql || currentTab.value.sql
  if (payload.result) {
    currentTab.value.result = markRaw(payload.result)
    currentTab.value.resultVersion += 1
    currentTab.value.resultTab = 'data_grid'
  }
}

const handleExpandPostfixAtCursor = () => {
  const res = sqlEditorRef.value?.expandPostfixAtCursor?.()
  if (res?.expanded) {
    ElMessage.success(`已展开后缀模板：${res.label || '快捷 SQL'}`)
  } else {
    ElMessage.info('请将光标置于后缀指令末尾（支持 .sel / .cnt / .nn / .desc / .grp），如 orders.sel')
  }
}

const executeChosenScope = (item: WebExecutableRange) => {
  scopePickerVisible.value = false
  handleExecuteQuery(item.sql)
}

const tryRunWithScopePicker = (manualSql?: string, isSelection = false) => {
  if (isSelection && manualSql && manualSql.trim()) {
    handleExecuteQuery(manualSql)
    return
  }
  const fullSql = currentTab.value?.sql || ''
  const offset = sqlEditorRef.value?.getCursorOffset?.() ?? fullSql.length
  const candidates = extractWebExecutableRanges(fullSql, offset)
  const hasInnerScope = candidates.some((c) => c.kind === 'inner_subquery' || c.kind === 'cte_body')
  if (hasInnerScope && candidates.length > 1) {
    scopeCandidates.value = candidates
    scopePickerVisible.value = true
    return
  }
  handleExecuteQuery(manualSql || candidates[0]?.sql || fullSql)
}

const handleApplyGeneratedSql = (sql: string) => {
  if (!currentTab.value || !sql) return
  currentTab.value.sql = sql
  textToSqlDrawerVisible.value = false
  ElMessage.success('已将校验通过的只读 SQL 填入当前查询窗口')
}
const useVirtualGrid = ref(true)
const myRowBudgetSummary = ref<{ label: string; circuitBroken: boolean } | null>(null)

const fetchMyRowBudgetStatus = async () => {
  try {
    const res: any = await request.get('/v1/compliance/row-budget/my', { silentError: true } as any)
    const data = res?.data
    const levels = data?.levels || data?.usage || []
    if (Array.isArray(levels) && levels.length > 0) {
      const l4 = levels.find((x: any) => String(x.level || x.sensitivityLevel).toUpperCase() === 'L4') || levels[0]
      const used = Number(l4.consumed ?? l4.rowsConsumed ?? 0)
      const limit = Number(l4.limit ?? l4.dailyLimit ?? 5000)
      const broken = levels.some((x: any) => Boolean(x.circuitBroken))
      myRowBudgetSummary.value = {
        label: `${l4.level || l4.sensitivityLevel || 'L4'} ${used}/${limit}`,
        circuitBroken: broken
      }
    }
  } catch {
    // ignore optional budget status errors
  }
}

const applyCopyBlindWatermark = (plainText: string, sourceTag: string): string => {
  const username = userStore.userInfo?.username || 'anonymous'
  const tenantId = String(userStore.userInfo?.tenantId || '1')
  return embedBlindWatermark(plainText, {
    username,
    tenantId,
    epochSec: Math.floor(Date.now() / 1000),
    sourceTag
  })
}
const shortcutHelpVisible = ref(false)
const quickAccessDrawerVisible = ref(false)
const quickAccessSubmitting = ref(false)
const quickAccessForm = ref({
  tablesText: '',
  expireHours: 24,
  reason: ''
})
const activeGrantedTables = ref<Set<string>>(new Set())

const ideShortcutList = [
  { keys: 'Ctrl / ⌘ + Enter', desc: '执行当前光标所在或选中的 SQL 语句' },
  { keys: 'Ctrl / ⌘ + I', desc: '唤起 AI 内联改写绿/红差异预览（Tab 采纳 / Esc 放弃）' },
  { keys: 'Ctrl / ⌘ + Shift + F', desc: '一键规范格式化当前窗口 SQL' },
  { keys: 'Alt + 1 ~ 9', desc: '快速切换第 1 至第 9 个查询标签页' },
  { keys: 'Ctrl / ⌘ + K', desc: '打开全局命令面板（跨工单、实例、库表检索）' },
  { keys: 'Shift + ?', desc: '打开 / 关闭快捷键速查面板（非编辑态）' }
]

interface InstanceItem {
  id: number
  name: string
  dbType: string
  env: string
  tags?: string
  supportedOps?: string
}

interface TableItem {
  tableName: string
  tableComment: string
  tableRows: number
  dataLength: number
}

interface QueryTabItem {
  id: string
  name: string
  sql: string
  result: any
  resultFrozen: boolean
  resultVersion: number
  resultTab: string
  filterText: string
  currentPage: number
  pageSize: number
  loading: boolean
  sortProp: string
  sortOrder: 'ascending' | 'descending' | null
  queriedTables: string[]
  resultColumnMeta: Record<string, WebColumnMeta>
}

interface LocalQueryHistoryItem {
  id: string
  timestamp: number
  instanceId: number | string
  instanceName: string
  dbName: string
  sql: string
  success: boolean
  totalRows: number
  durationMs: number
}

interface ServerQueryHistoryItem {
  id: number | string
  instanceId?: number | string
  instanceName?: string
  dbName?: string
  username?: string
  realName?: string
  opType?: string
  sqlText?: string
  costMs?: number
  resultRows?: number
  status?: string
  errorMsg?: string
  createTime?: string | number
}

const sqlEditorRef = ref<InstanceType<typeof MonacoSqlEditor> | null>(null)
const instances = ref<InstanceItem[]>([])
const availableDatabases = ref<string[]>([])
const tableList = ref<TableItem[]>([])
const tableColumnsData = ref<any[]>([])

const selectedInstanceId = ref<number | string>('')
const selectedDbName = ref('')
const currentActiveTable = ref('')
const tableSearchQuery = ref('')
const queryLimit = ref(100)
const isTableSidebarCollapsed = ref(false)

const completionTables = computed<WebTableMeta[]>(() =>
  tableList.value.map(t => ({
    tableName: t.tableName,
    tableComment: t.tableComment || ''
  }))
)

let sidebarLayoutTimer: ReturnType<typeof setTimeout> | null = null
watch(isTableSidebarCollapsed, () => {
  if (sidebarLayoutTimer) clearTimeout(sidebarLayoutTimer)
  sidebarLayoutTimer = setTimeout(() => {
    sidebarLayoutTimer = null
    sqlEditorRef.value?.layout()
  }, 240)
})

const makeQueryTab = (id: string, name: string, sql: string): QueryTabItem => ({
  id,
  name,
  sql,
  result: null,
  resultFrozen: false,
  resultVersion: 0,
  resultTab: 'data_grid',
  filterText: '',
  currentPage: 1,
  pageSize: 50,
  loading: false,
  sortProp: '',
  sortOrder: null,
  queriedTables: [],
  resultColumnMeta: {}
})

let tabCounter = 1
const queryTabs = ref<QueryTabItem[]>([makeQueryTab('tab_1', '查询窗口 1', '')])
const activeTabId = ref('tab_1')

// P7: 切换标签页时对后台非激活标签的结果集执行惰性冻结（Object.freeze + markRaw），降低多标签内存与响应式追踪开销
watch(activeTabId, (nextId, prevId) => {
  if (!prevId || prevId === nextId) return
  const prevTab = queryTabs.value.find((t) => t.id === prevId)
  if (prevTab && prevTab.result && !prevTab.resultFrozen) {
    prevTab.result = freezeTabResultSnapshot(prevTab.result)
    prevTab.resultFrozen = true
  }
})

const currentTab = computed(() => {
  return queryTabs.value.find(t => t.id === activeTabId.value) || queryTabs.value[0]
})

// 新建查询窗口并切换过去，返回窗口名称
const createQueryTab = (sql: string, nameHint?: string): string => {
  tabCounter++
  const newId = `tab_${Date.now()}_${tabCounter}`
  const newName = nameHint ? `${nameHint}` : `查询窗口 ${tabCounter}`
  queryTabs.value.push(makeQueryTab(newId, newName, sql))
  activeTabId.value = newId
  return newName
}

// ==================== 查询窗口与实例/库选择的本地持久化（按 tenantId:userId 隔离） ====================
const MAX_LOCAL_HISTORY = 30
const MAX_HISTORY_SQL_CHARS = 8 * 1024
const MAX_PERSISTED_TABS = 20
const MAX_PERSISTED_TABS_BYTES = 256 * 1024

const scopedLsKey = (suffix: string): string =>
  getScopedSqlStorageKey(suffix, userStore.userInfo?.id ?? userStore.userInfo?.username)

const readLs = (suffix: string): string | null => {
  try { return localStorage.getItem(scopedLsKey(suffix)) } catch { return null }
}

// ==================== W3：SQL 查询历史（本地 + 服务端审计） ====================
const loadLocalHistory = (): LocalQueryHistoryItem[] => {
  if (!userStore.token) return []
  try {
    const raw = readLs('dataQuery.history')
    if (!raw) return []
    const arr = JSON.parse(raw)
    if (!Array.isArray(arr)) return []
    return arr
      .filter((item: any) => item && typeof item.sql === 'string' && item.sql.trim())
      .slice(0, MAX_LOCAL_HISTORY)
      .map((item: any) => ({
        id: String(item.id || `hist_${item.timestamp || Date.now()}`),
        timestamp: Number(item.timestamp) || Date.now(),
        instanceId: item.instanceId ?? '',
        instanceName: String(item.instanceName || ''),
        dbName: String(item.dbName || ''),
        sql: capSqlForStorage(String(item.sql), MAX_HISTORY_SQL_CHARS),
        success: Boolean(item.success),
        totalRows: Number(item.totalRows) || 0,
        durationMs: Number(item.durationMs) || 0
      }))
  } catch {
    return []
  }
}

const historyDrawerVisible = ref(false)
const historyActiveTab = ref<'local' | 'server' | 'mine' | 'saved'>('local')
const localHistory = ref<LocalQueryHistoryItem[]>(loadLocalHistory())
const localHistoryKeyword = ref('')

const serverHistoryList = ref<ServerQueryHistoryItem[]>([])
const serverHistoryLoading = ref(false)
const serverHistoryLoaded = ref(false)
const serverHistoryError = ref('')
const serverHistoryKeyword = ref('')
const serverHistoryOnlyMine = ref(true)

const SERVER_HISTORY_ROLES = new Set(['ADMIN', 'SUPER_ADMIN', 'DBA', 'AUDITOR'])
const canViewServerHistory = computed(() => {
  if (userStore.isAdmin) return true
  const rawRole = String(userStore.userInfo?.role || userStore.userRole || '').toUpperCase()
  const tokens = rawRole
    .split(/[\s,;]+/)
    .map(r => r.replace(/^ROLE_/, '').trim())
    .filter(Boolean)
  if (tokens.some(r => SERVER_HISTORY_ROLES.has(r))) return true
  if (Array.isArray(userStore.userInfo?.roles)) {
    return userStore.userInfo.roles.some((r: any) =>
      SERVER_HISTORY_ROLES.has(String(r || '').toUpperCase().replace(/^ROLE_/, '').trim())
    )
  }
  return false
})

watch(canViewServerHistory, (allowed) => {
  if (!allowed && historyActiveTab.value === 'server') {
    historyActiveTab.value = 'local'
  }
})

const saveLocalHistory = () => {
  if (!userStore.token) return
  try {
    const trimmedList = localHistory.value.slice(0, MAX_LOCAL_HISTORY).map(item => ({
      ...item,
      sql: capSqlForStorage(item.sql, MAX_HISTORY_SQL_CHARS)
    }))
    localStorage.setItem(scopedLsKey('dataQuery.history'), JSON.stringify(trimmedList))
  } catch {}
}

const recordLocalHistory = (entry: {
  sql: string
  success: boolean
  totalRows: number
  durationMs: number
}) => {
  const trimmedSql = capSqlForStorage((entry.sql || '').trim(), MAX_HISTORY_SQL_CHARS)
  if (!trimmedSql) return
  const newItem: LocalQueryHistoryItem = {
    id: `hist_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    timestamp: Date.now(),
    instanceId: selectedInstanceId.value,
    instanceName: currentSelectedInstance.value?.name || String(selectedInstanceId.value || ''),
    dbName: selectedDbName.value,
    sql: trimmedSql,
    success: entry.success,
    totalRows: entry.totalRows,
    durationMs: entry.durationMs
  }
  // 连续相同 SQL 去重（更新为最新一次执行状态与耗时）
  if (localHistory.value.length > 0 && localHistory.value[0].sql.trim() === trimmedSql) {
    localHistory.value.splice(0, 1, newItem)
  } else {
    localHistory.value.unshift(newItem)
    if (localHistory.value.length > MAX_LOCAL_HISTORY) {
      localHistory.value = localHistory.value.slice(0, MAX_LOCAL_HISTORY)
    }
  }
  saveLocalHistory()
}

const filteredLocalHistory = computed(() => {
  const kw = localHistoryKeyword.value.trim().toLowerCase()
  if (!kw) return localHistory.value
  return localHistory.value.filter(item =>
    item.sql.toLowerCase().includes(kw) ||
    item.dbName.toLowerCase().includes(kw) ||
    item.instanceName.toLowerCase().includes(kw)
  )
})

const deleteLocalHistoryItem = (id: string) => {
  const idx = localHistory.value.findIndex(item => item.id === id)
  if (idx !== -1) {
    localHistory.value.splice(idx, 1)
    saveLocalHistory()
  }
}

const clearLocalHistory = async () => {
  if (localHistory.value.length === 0) return
  try {
    await ElMessageBox.confirm('确定清空全部本地 SQL 查询历史吗？此操作不可撤销。', '清空本地历史', {
      confirmButtonText: '确认清空',
      cancelButtonText: '取消',
      type: 'warning'
    })
    localHistory.value = []
    saveLocalHistory()
    ElMessage.success('已清空本地查询历史')
  } catch {}
}

let serverHistorySeq = 0
const fetchServerHistory = async () => {
  if (!canViewServerHistory.value) return
  const seq = ++serverHistorySeq
  serverHistoryLoading.value = true
  serverHistoryError.value = ''
  try {
    const currentUsername = userStore.userInfo?.username || ''
    const params: Record<string, any> = {
      page: 1,
      size: 30
    }
    if (serverHistoryOnlyMine.value && currentUsername) {
      params.username = currentUsername
    }
    if (serverHistoryKeyword.value.trim()) {
      params.keyword = serverHistoryKeyword.value.trim()
    }
    const res: any = await request.get('/v1/audit/query-logs', {
      params,
      silentError: true
    } as any)
    if (seq !== serverHistorySeq) return
    const records = res?.data?.records
    serverHistoryList.value = Array.isArray(records) ? records : []
    serverHistoryLoaded.value = true
  } catch (err: any) {
    if (seq !== serverHistorySeq) return
    const status = err?.response?.status
    if (status === 403) {
      serverHistoryError.value = '当前账号无权查看服务端查询记录（需要 ADMIN / DBA / AUDITOR 角色）'
    } else {
      serverHistoryError.value = err?.response?.data?.message || '暂无法加载服务端查询记录，请稍后重试'
    }
    serverHistoryList.value = []
  } finally {
    if (seq === serverHistorySeq) {
      serverHistoryLoading.value = false
    }
  }
}

const openHistoryDrawer = () => {
  historyDrawerVisible.value = true
  if (historyActiveTab.value === 'server' && canViewServerHistory.value) {
    fetchServerHistory()
  } else if (historyActiveTab.value === 'mine') {
    fetchMyHistory()
  } else if (historyActiveTab.value === 'saved') {
    fetchSavedQueries()
  }
}

const handleHistoryTabChange = (tabName: string | number) => {
  if (tabName === 'server' && canViewServerHistory.value && !serverHistoryLoaded.value) {
    fetchServerHistory()
  } else if (tabName === 'mine' && !myHistoryLoaded.value) {
    fetchMyHistory()
  } else if (tabName === 'saved') {
    fetchSavedQueries()
  }
}

// ========== 我的查询记录（服务端审计日志中本人的记录） ==========
const myHistoryList = ref<any[]>([])
const myHistoryLoading = ref(false)
const myHistoryLoaded = ref(false)
const myHistoryKeyword = ref('')
let myHistorySeq = 0
const fetchMyHistory = async () => {
  const seq = ++myHistorySeq
  myHistoryLoading.value = true
  try {
    const params: Record<string, any> = { page: 1, size: 50 }
    if (myHistoryKeyword.value.trim()) params.keyword = myHistoryKeyword.value.trim()
    const res: any = await request.get('/v1/query/my-history', { params })
    if (seq !== myHistorySeq) return
    myHistoryList.value = Array.isArray(res?.data?.records) ? res.data.records : []
    myHistoryLoaded.value = true
  } catch {
    if (seq === myHistorySeq) myHistoryList.value = []
  } finally {
    if (seq === myHistorySeq) myHistoryLoading.value = false
  }
}

// ========== 收藏 SQL ==========
interface SavedQueryItem {
  id: number
  title: string
  sqlText: string
  instanceId?: number | null
  dbName?: string | null
  updateTime?: string
}
const savedQueries = ref<SavedQueryItem[]>([])
const savedLoading = ref(false)
const savedKeyword = ref('')
const saveQueryDialogVisible = ref(false)
const saveQueryTitle = ref('')
const saveQuerySubmitting = ref(false)

const filteredSavedQueries = computed(() => {
  const kw = savedKeyword.value.trim().toLowerCase()
  if (!kw) return savedQueries.value
  return savedQueries.value.filter(q =>
    (q.title || '').toLowerCase().includes(kw) || (q.sqlText || '').toLowerCase().includes(kw)
  )
})

const fetchSavedQueries = async () => {
  savedLoading.value = true
  try {
    const res: any = await request.get('/v1/query/saved')
    savedQueries.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    // 拦截器已提示
  } finally {
    savedLoading.value = false
  }
}

const savedTargetLabel = (q: SavedQueryItem) => {
  if (!q.instanceId) return '未指定实例'
  const inst = instances.value.find((i: any) => String(i.id) === String(q.instanceId))
  return `${inst?.name || `实例 #${q.instanceId}`} / ${q.dbName || '-'}`
}

const openSaveQueryDialog = () => {
  if (!currentTab.value?.sql?.trim()) return
  saveQueryTitle.value = ''
  saveQueryDialogVisible.value = true
}

const submitSaveQuery = async () => {
  const sql = currentTab.value?.sql?.trim()
  if (!sql || saveQuerySubmitting.value) return
  saveQuerySubmitting.value = true
  try {
    await request.post('/v1/query/saved', {
      title: saveQueryTitle.value.trim(),
      sqlText: sql,
      instanceId: selectedInstanceId.value || null,
      dbName: selectedDbName.value || null
    })
    saveQueryDialogVisible.value = false
    ElMessage.success('已收藏，可在「查询历史 → 我的收藏」里找到')
    fetchSavedQueries()
  } catch {
    // 拦截器已提示
  } finally {
    saveQuerySubmitting.value = false
  }
}

const applySavedQuery = async (q: SavedQueryItem, target: 'current' | 'new') => {
  if (q.instanceId && String(q.instanceId) !== String(selectedInstanceId.value)) {
    const inst = instances.value.find((i: any) => String(i.id) === String(q.instanceId))
    if (inst) {
      selectedInstanceId.value = inst.id
      resetTabResultState(currentTab.value)
      await loadDatabases(inst.id, q.dbName || null)
    } else {
      ElMessage.warning('收藏时所在的实例已不可用，SQL 仍会载入到当前实例')
    }
  } else if (q.dbName && q.dbName !== selectedDbName.value && availableDatabases.value.includes(q.dbName)) {
    selectedDbName.value = q.dbName
    resetTabResultState(currentTab.value)
    await loadTablesForDb(q.dbName)
  }
  applyHistorySql(q.sqlText, target)
}

const renameSavedQuery = async (q: SavedQueryItem) => {
  try {
    const { value } = await ElMessageBox.prompt('新的名称', '改名', {
      inputValue: q.title,
      inputValidator: (v: string) => (v && v.trim().length > 0 && v.trim().length <= 100) || '名称为 1～100 个字',
      confirmButtonText: '保存',
      cancelButtonText: '取消'
    })
    await request.put(`/v1/query/saved/${q.id}`, {
      title: value.trim(),
      sqlText: q.sqlText,
      instanceId: q.instanceId ?? null,
      dbName: q.dbName ?? null
    })
    ElMessage.success('已改名')
    fetchSavedQueries()
  } catch {
    // 取消或拦截器已提示
  }
}

const deleteSavedQuery = async (q: SavedQueryItem) => {
  try {
    await ElMessageBox.confirm(`确定删除收藏「${q.title}」吗？`, '删除收藏', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning'
    })
    await request.delete(`/v1/query/saved/${q.id}`)
    savedQueries.value = savedQueries.value.filter(item => item.id !== q.id)
    ElMessage.success('已删除')
  } catch {
    // 取消或拦截器已提示
  }
}

const applyHistorySql = (sql: string, target: 'current' | 'new') => {
  const clean = (sql || '').trim()
  if (!clean) return
  if (target === 'new') {
    const tabName = createQueryTab(clean)
    ElMessage.success(`已在新窗口【${tabName}】载入 SQL`)
  } else if (currentTab.value) {
    currentTab.value.sql = clean
    ElMessage.success(`已载入到【${currentTab.value.name}】`)
  }
  historyDrawerVisible.value = false
  nextTick(() => {
    sqlEditorRef.value?.focus()
  })
}

const formatHistoryTime = (value?: string | number): string => {
  if (!value) return '-'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return String(value)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

// 启动时读取上次的实例与库（仅在仍存在于列表中时恢复）
const savedInstanceId = readLs('dataQuery.lastInstanceId')
const savedDbName = readLs('dataQuery.lastDbName')

const restoreQueryTabs = () => {
  if (!userStore.token) return
  try {
    const raw = readLs('dataQuery.tabs')
    if (!raw) return
    const arr = JSON.parse(raw)
    if (!Array.isArray(arr) || arr.length === 0) return
    const restored = arr
      .filter((t: any) => t && typeof t.id === 'string' && t.id)
      .slice(0, MAX_PERSISTED_TABS)
      .map((t: any) =>
        makeQueryTab(
          t.id,
          typeof t.name === 'string' && t.name ? t.name : '查询窗口',
          typeof t.sql === 'string' ? capSqlForStorage(t.sql) : ''
        )
      )
    if (restored.length === 0) return
    queryTabs.value = restored
    tabCounter = Math.max(restored.length, ...restored.map(t => {
      const m = /查询窗口\s*(\d+)$/.exec(t.name)
      return m ? parseInt(m[1], 10) : 0
    }))
    const savedActive = readLs('dataQuery.activeTabId')
    activeTabId.value = savedActive && restored.some(t => t.id === savedActive) ? savedActive : restored[0].id
    if (restored.some(t => t.sql && t.sql.trim().length > 0)) {
      showRestoredDraftBanner.value = true
    }
  } catch {
    // 本地数据损坏时忽略
  }
}
restoreQueryTabs()

const handleClearRestoredDrafts = () => {
  showRestoredDraftBanner.value = false
  queryTabs.value = [makeQueryTab('tab_1', '查询窗口 1', '')]
  activeTabId.value = 'tab_1'
  persistNow()
  ElMessage.info('已清空上次查询草稿')
}

let persistTimer: ReturnType<typeof setTimeout> | null = null
const tabsDirtyVersion = ref(0)

const persistNow = () => {
  if (persistTimer) {
    clearTimeout(persistTimer)
    persistTimer = null
  }
  if (!userStore.token) return
  try {
    const enc = new TextEncoder()
    let remainingBudget = MAX_PERSISTED_TABS_BYTES
    const persistedTabs = queryTabs.value.slice(0, MAX_PERSISTED_TABS).map(t => {
      const capped = capSqlForStorage(t.sql)
      const sql = capped.length > remainingBudget ? capped.slice(0, Math.max(0, remainingBudget)) : capped
      remainingBudget = Math.max(0, remainingBudget - enc.encode(sql).byteLength - 128)
      return {
        id: t.id,
        name: t.name,
        sql
      }
    })
    let serialized = JSON.stringify(persistedTabs)
    while (enc.encode(serialized).byteLength > MAX_PERSISTED_TABS_BYTES && persistedTabs.length > 1) {
      const dropIdx = persistedTabs.findIndex(item => item.id !== activeTabId.value)
      persistedTabs.splice(dropIdx >= 0 ? dropIdx : persistedTabs.length - 1, 1)
      serialized = JSON.stringify(persistedTabs)
    }
    if (enc.encode(serialized).byteLength <= MAX_PERSISTED_TABS_BYTES) {
      localStorage.setItem(scopedLsKey('dataQuery.tabs'), serialized)
    }
    localStorage.setItem(scopedLsKey('dataQuery.activeTabId'), activeTabId.value)
    if (selectedInstanceId.value !== '' && selectedInstanceId.value !== null && selectedInstanceId.value !== undefined) {
      localStorage.setItem(scopedLsKey('dataQuery.lastInstanceId'), String(selectedInstanceId.value))
    }
    if (selectedDbName.value) {
      localStorage.setItem(scopedLsKey('dataQuery.lastDbName'), selectedDbName.value)
    }
  } catch {}
}

watch(
  () => [
    currentTab.value?.sql,
    currentTab.value?.name,
    queryTabs.value.length,
    activeTabId.value,
    selectedInstanceId.value,
    selectedDbName.value,
    tabsDirtyVersion.value
  ],
  () => {
    if (!userStore.token) return
    if (persistTimer) clearTimeout(persistTimer)
    persistTimer = setTimeout(persistNow, 500)
  }
)

const tabQuerySeqMap = new Map<string, number>()

watch(
  () => userStore.token,
  (nextToken) => {
    if (!nextToken) {
      if (persistTimer) {
        clearTimeout(persistTimer)
        persistTimer = null
      }
      localHistory.value = []
      queryTabs.value = [makeQueryTab('tab_1', '查询窗口 1', '')]
      activeTabId.value = 'tab_1'
      tabQuerySeqMap.clear()
    }
  }
)

// ==================== 方言感知的快捷 SQL ====================
const sqlDialect = computed<'mysql' | 'postgres' | 'oracle'>(() => {
  const t = (currentDbType.value || '').toLowerCase()
  if (t.includes('postgres') || t === 'pg' || t.includes('kingbase') || t.includes('opengauss') || t.includes('gauss')) return 'postgres'
  if (t.includes('oracle') || t.includes('dameng') || t === 'dm') return 'oracle'
  return 'mysql'
})

const buildSelectSql = (table: string, limit: number) => {
  if (sqlDialect.value === 'oracle') return `SELECT * FROM ${table} WHERE ROWNUM <= ${limit};`
  return `SELECT * FROM ${table} LIMIT ${limit};`
}

const buildShowTablesSql = () => {
  if (sqlDialect.value === 'postgres') return 'SELECT tablename FROM pg_tables WHERE schemaname = current_schema();'
  if (sqlDialect.value === 'oracle') return 'SELECT table_name FROM user_tables;'
  return 'SHOW TABLES;'
}

const buildDescribeSql = (table: string) => {
  const safe = table.replace(/'/g, "''")
  if (sqlDialect.value === 'postgres') {
    return `SELECT column_name, data_type, is_nullable, column_default FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = '${safe}' ORDER BY ordinal_position;`
  }
  if (sqlDialect.value === 'oracle') {
    return `SELECT column_name, data_type FROM user_tab_columns WHERE table_name = UPPER('${safe}') ORDER BY column_id;`
  }
  return `DESCRIBE ${table};`
}

const instancesLoading = ref(false)
const databasesLoading = ref(false)
const tablesLoading = ref(false)
const columnsLoading = ref(false)
const explainLoading = ref(false)
const explainDialogVisible = ref(false)
const explainResult = ref<any>(null)

const handleTabEdit = (targetName: any, action: 'add' | 'remove') => {
  if (action === 'add') {
    const newName = createQueryTab(currentActiveTable.value ? buildSelectSql(currentActiveTable.value, queryLimit.value) : '')
    ElMessage.success(`已新建【${newName}】`)
  } else if (action === 'remove') {
    if (queryTabs.value.length <= 1) {
      queryTabs.value[0].sql = ''
      queryTabs.value[0].result = null
      queryTabs.value[0].resultVersion++
      queryTabs.value[0].sortProp = ''
      queryTabs.value[0].sortOrder = null
      queryTabs.value[0].queriedTables = []
      queryTabs.value[0].resultColumnMeta = {}
      ElMessage.info('已重置当前查询窗口')
      return
    }
    const idx = queryTabs.value.findIndex(t => t.id === targetName)
    if (idx !== -1) {
      tabQuerySeqMap.delete(String(targetName))
      queryTabs.value.splice(idx, 1)
      if (activeTabId.value === targetName) {
        const nextTab = queryTabs.value[idx] || queryTabs.value[idx - 1]
        activeTabId.value = nextTab.id
      }
      tabsDirtyVersion.value += 1
    }
  }
}

const handleRenameTab = async (tab: QueryTabItem) => {
  try {
    const { value } = await ElMessageBox.prompt('请输入新的查询窗口名称：', '重命名查询窗口', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      inputValue: tab.name,
      inputPattern: /\S+/,
      inputErrorMessage: '窗口名称不能为空'
    })
    if (value && value.trim()) {
      tab.name = value.trim()
      tabsDirtyVersion.value += 1
      ElMessage.success('重命名成功')
    }
  } catch (e) {}
}

const explainDiagnostics = computed(() => {
  if (!explainResult.value || !explainResult.value.rows || explainResult.value.rows.length === 0) {
    return ['未获取到执行计划详情']
  }
  const tips: string[] = []
  const rows = explainResult.value.rows

  let hasAllScan = false
  let hasIndexScan = false
  let hasFilesort = false
  let hasTempTable = false

  rows.forEach((r: any) => {
    const type = String(r.type || r.TYPE || '').toUpperCase()
    const extra = String(r.Extra || r.extra || '')
    const key = String(r.key || r.KEY || '')

    if (type === 'ALL') hasAllScan = true
    if (['EQ_REF', 'CONST', 'REF', 'RANGE'].includes(type) || (key && key !== 'NULL')) hasIndexScan = true
    if (extra.includes('Using filesort')) hasFilesort = true
    if (extra.includes('Using temporary')) hasTempTable = true
  })

  if (hasAllScan) {
    tips.push('⚠️ 存在全表扫描 (type = ALL)：若表数据量较大，建议在 WHERE / JOIN 关联字段上建立合适的索引以提升查询效率。')
  } else if (hasIndexScan) {
    tips.push('✓ 成功命中索引：查询已有效利用索引进行快速定位检索，性能表现优异。')
  }

  if (hasFilesort) {
    tips.push('⚠️ 包含文件排序 (Using filesort)：ORDER BY 排序未能完全利用索引覆盖，建议根据排序字段与过滤字段联合建立复合索引。')
  }
  if (hasTempTable) {
    tips.push('⚠️ 包含内存/磁盘临时表 (Using temporary)：GROUP BY 或 DISTINCT 产生临时表，若数据量大可能产生性能瓶颈。')
  }
  if (tips.length === 0) {
    tips.push('✓ SQL 执行计划结构正常，未检测到明显性能隐患。')
  }
  return tips
})

const currentSelectedInstance = computed(() => {
  return instances.value.find(i => String(i.id) === String(selectedInstanceId.value))
})

// 当前选中实例的数据库类型
const currentDbType = computed(() => currentSelectedInstance.value?.dbType || '')

// 根据数据库类型返回标签颜色：MySQL/TiDB→success, Oracle/达梦→warning, PostgreSQL/openGauss→primary, 其他→info
const dbTypeTagType = (dbType?: string): string => {
  const t = (dbType || '').toLowerCase()
  if (t === 'mysql' || t === 'tidb' || t === 'oceanbase') return 'success'
  if (t === 'oracle' || t === 'dameng') return 'warning'
  if (t === 'postgresql' || t === 'opengauss') return 'primary'
  if (t === 'kingbase') return 'danger'
  return 'info'
}

const parseInstanceSupportedOps = (opsRaw?: string): string[] => {
  if (!opsRaw) return ['支持上线', '支持查询', '支持DML变更', '支持DDL结构变更', '支持数据导出', '支持事务预执行', '支持数据脱敏', '支持历史回滚']
  try {
    const arr = JSON.parse(opsRaw)
    return Array.isArray(arr) && arr.length > 0 ? arr : ['支持上线', '支持查询', '支持DML变更', '支持DDL结构变更']
  } catch (e) {
    return opsRaw.split(/[,，]/).filter(Boolean)
  }
}

const currentInstanceSupportedOps = computed(() => {
  return parseInstanceSupportedOps(currentSelectedInstance.value?.supportedOps)
})

const isQuerySupported = computed(() => {
  return currentInstanceSupportedOps.value.includes('支持查询')
})

const isQueryExportSupported = computed(() => {
  return currentInstanceSupportedOps.value.includes('支持数据导出')
})

const openInNewWindow = () => {
  if (isHarmonyRuntime()) {
    ElMessage.info('当前处于鸿蒙 PC 桌面端，可直接点击上方 + 号新增多个查询标签页')
    return
  }
  const href = router.resolve('/data-query').href
  window.open(href, '_blank', 'noopener,noreferrer')
}

let instancesLoadSeq = 0
let dbLoadSeq = 0
let tableLoadSeq = 0
let columnLoadSeq = 0
let explainReqSeq = 0

// 加载实例列表（支持从工作台 / Ctrl+K 传入 instanceId / db / table / savedId 深度定位）
const loadInstances = async () => {
  const seq = ++instancesLoadSeq
  instancesLoading.value = true
  try {
    const res: any = await request.get('/v1/instance/list')
    if (seq !== instancesLoadSeq) return
    instances.value = Array.isArray(res.data) ? res.data : []
    if (instances.value.length > 0) {
      const qInstId = route.query.instanceId ? String(route.query.instanceId) : ''
      const qDb = route.query.db ? String(route.query.db) : (route.query.dbName ? String(route.query.dbName) : '')
      const qTable = route.query.table ? String(route.query.table) : ''
      const qSavedId = route.query.savedId ? String(route.query.savedId) : ''

      const routeInst = qInstId ? instances.value.find(i => String(i.id) === qInstId) : undefined
      const restoredInst = savedInstanceId
        ? instances.value.find(i => String(i.id) === String(savedInstanceId))
        : undefined
      const target = routeInst || restoredInst || instances.value[0]
      selectedInstanceId.value = target.id
      const preferredDb = qDb || (restoredInst ? savedDbName : null)
      await loadDatabases(target.id, preferredDb, qTable || null)

      if (qSavedId) {
        try {
          const sqRes: any = await request.get('/v1/query/saved')
          const list = Array.isArray(sqRes?.data) ? sqRes.data : []
          const matched = list.find((s: any) => String(s.id) === qSavedId)
          if (matched && currentTab.value) {
            currentTab.value.sql = matched.sqlText || ''
            ElMessage.success(`已载入收藏脚本【${matched.title}】`)
          }
        } catch {}
      }
    }
  } catch (err) {
    if (seq !== instancesLoadSeq) return
    console.error('Failed to load instances', err)
  } finally {
    if (seq === instancesLoadSeq) {
      instancesLoading.value = false
    }
  }
}

// 加载数据库列表
const loadDatabases = async (instanceId: number | string, preferredDb?: string | null, preferredTable?: string | null) => {
  if (!instanceId) return
  const seq = ++dbLoadSeq
  tableLoadSeq++
  columnLoadSeq++
  databasesLoading.value = true
  try {
    const res: any = await request.get(`/v1/instance/${encodeURIComponent(String(instanceId))}/databases`)
    if (seq !== dbLoadSeq) return
    availableDatabases.value = Array.isArray(res.data) ? res.data : []
    if (availableDatabases.value.length > 0) {
      const targetDb = preferredDb && availableDatabases.value.includes(preferredDb) ? preferredDb : availableDatabases.value[0]
      selectedDbName.value = targetDb
      await loadTablesForDb(targetDb, preferredTable)
    } else {
      selectedDbName.value = ''
      tableList.value = []
      currentActiveTable.value = ''
      tableColumnsData.value = []
      activeGrantedTables.value = new Set()
    }
  } catch (err) {
    if (seq !== dbLoadSeq) return
    console.error('Failed to load databases', err)
  } finally {
    if (seq === dbLoadSeq) {
      databasesLoading.value = false
    }
  }
}

// 加载当前实例与库下用户已生效的临时查询授权表
const loadActiveGrantsForContext = async (instId: number | string, dbName: string) => {
  if (!instId || !dbName) {
    activeGrantedTables.value = new Set()
    return
  }
  try {
    const res: any = await request.get('/v1/query-access/active', {
      params: { instanceId: instId, dbName },
      // @ts-expect-error custom flag
      silentError: true
    })
    const set = new Set<string>()
    const rows = Array.isArray(res?.data) ? res.data : []
    for (const g of rows) {
      try {
        const parsed = JSON.parse(g.tableNames || '[]')
        if (Array.isArray(parsed)) {
          parsed.forEach((t: any) => set.add(String(t).toLowerCase()))
        }
      } catch {
        String(g.tableNames || '').split(',').forEach(t => {
          const clean = t.trim().toLowerCase()
          if (clean) set.add(clean)
        })
      }
    }
    activeGrantedTables.value = set
  } catch {
    activeGrantedTables.value = new Set()
  }
}

const isTableGranted = (tableName: string): boolean => {
  if (userStore.isAdmin) return true
  if (activeGrantedTables.value.has('*')) return true
  return activeGrantedTables.value.has(String(tableName || '').toLowerCase())
}

// 加载指定库的数据表列表
const loadTablesForDb = async (dbName: string, preferredTable?: string | null) => {
  if (!selectedInstanceId.value || !dbName) return
  const instId = selectedInstanceId.value
  const seq = ++tableLoadSeq
  columnLoadSeq++
  tablesLoading.value = true
  void loadActiveGrantsForContext(instId, dbName)
  try {
    const res: any = await request.get(
      `/v1/instance/${encodeURIComponent(String(instId))}/databases/${encodeURIComponent(dbName)}/tables`
    )
    if (seq !== tableLoadSeq || String(selectedInstanceId.value) !== String(instId) || selectedDbName.value !== dbName) return
    tableList.value = Array.isArray(res.data) ? res.data : []
    if (tableList.value.length > 0) {
      seedWebTablesCache(instId, dbName, tableList.value)
      const matchedPreferred = preferredTable
        ? tableList.value.find(t => t.tableName.toLowerCase() === preferredTable.toLowerCase())
        : undefined
      const initialTable = matchedPreferred ? matchedPreferred.tableName : tableList.value[0].tableName
      currentActiveTable.value = initialTable
      if (matchedPreferred || !currentTab.value.sql) {
        currentTab.value.sql = buildSelectSql(initialTable, queryLimit.value)
      }
      loadTableColumns(initialTable)
    } else {
      currentActiveTable.value = ''
      tableColumnsData.value = []
    }
  } catch (err) {
    if (seq !== tableLoadSeq) return
    console.error('Failed to load tables', err)
    tableList.value = []
  } finally {
    if (seq === tableLoadSeq) {
      tablesLoading.value = false
    }
  }
}

// 加载指定表的字段元数据
const loadTableColumns = async (tableName: string) => {
  if (!selectedInstanceId.value || !selectedDbName.value || !tableName) return
  const instId = selectedInstanceId.value
  const dbName = selectedDbName.value
  const seq = ++columnLoadSeq
  columnsLoading.value = true
  try {
    const res: any = await request.get(
      `/v1/instance/${encodeURIComponent(String(instId))}/databases/${encodeURIComponent(dbName)}/tables/${encodeURIComponent(tableName)}/columns`
    )
    if (seq !== columnLoadSeq || String(selectedInstanceId.value) !== String(instId) || selectedDbName.value !== dbName) return
    tableColumnsData.value = Array.isArray(res.data) ? res.data : []
    if (tableColumnsData.value.length > 0) {
      seedWebColumnsCache(instId, dbName, tableName, tableColumnsData.value)
    }
  } catch (err) {
    if (seq !== columnLoadSeq) return
    console.error('Failed to load columns', err)
    tableColumnsData.value = []
  } finally {
    if (seq === columnLoadSeq) {
      columnsLoading.value = false
    }
  }
}

const resetTabResultState = (tab?: QueryTabItem) => {
  if (!tab) return
  tabQuerySeqMap.set(tab.id, (tabQuerySeqMap.get(tab.id) ?? 0) + 1)
  tab.loading = false
  tab.result = null
  tab.resultVersion++
  tab.sortProp = ''
  tab.sortOrder = null
  tab.queriedTables = []
  tab.resultColumnMeta = {}
}

const handleInstanceChange = async (val: any) => {
  resetTabResultState(currentTab.value)
  await loadDatabases(val)
}

const handleDbChange = async (val: any) => {
  resetTabResultState(currentTab.value)
  await loadTablesForDb(val)
}

const handleSelectTable = (tblName: string) => {
  currentActiveTable.value = tblName
  loadTableColumns(tblName)
  const generated = buildSelectSql(tblName, queryLimit.value)
  const curSql = (currentTab.value?.sql || '').trim()
  if (currentTab.value && curSql && curSql !== generated) {
    // 当前窗口已有其它语句：不覆盖，新开一个查询窗口执行
    createQueryTab(generated, tblName)
  } else if (currentTab.value) {
    currentTab.value.sql = generated
  }
  handleExecuteQuery(generated)
}

const setSql = (sql: string) => {
  if (currentTab.value) {
    currentTab.value.sql = sql
  }
}

// 编辑器 Ctrl/Cmd + Enter 回调：有选区直接执行，位于子查询/CTE 内时弹出执行范围选择器
const handleMonacoRunSql = (payload: { sql: string; isSelection: boolean }) => {
  tryRunWithScopePicker(payload?.sql, Boolean(payload?.isSelection))
}

const handleExecuteCurrentStatement = () => {
  const picked = sqlEditorRef.value?.getSelectedOrCurrentStatement()
  tryRunWithScopePicker(picked?.sql, Boolean(picked?.isSelection))
}

const handleExecuteAllSql = () => {
  handleExecuteQuery(currentTab.value?.sql)
}

const filteredTables = computed(() => {
  if (!tableSearchQuery.value) return tableList.value
  const q = tableSearchQuery.value.toLowerCase()
  return tableList.value.filter(t =>
    t.tableName.toLowerCase().includes(q) ||
    (t.tableComment && t.tableComment.toLowerCase().includes(q))
  )
})

// 针对当前查询语句提取关联表并加载缓存字段元数据（用于结果集表头 Tooltip）
const populateResultColumnMeta = async (
  tab: QueryTabItem,
  instanceId: number | string,
  dbName: string,
  sql: string,
  expectedQuerySeq: number
) => {
  if (!instanceId || !dbName || !sql) {
    tab.queriedTables = []
    tab.resultColumnMeta = {}
    return
  }
  const { tables } = extractSqlTableReferences(sql)
  const canonTables = tables.slice(0, 4).map(t => {
    const matched = tableList.value.find(item => item.tableName.toLowerCase() === t.toLowerCase())
    return matched ? matched.tableName : t
  })
  tab.queriedTables = canonTables
  if (canonTables.length === 0) {
    tab.resultColumnMeta = {}
    return
  }
  try {
    const colLists = await Promise.all(
      canonTables.map(tbl => fetchWebColumnsCached(instanceId, dbName, tbl))
    )
    if (tabQuerySeqMap.get(tab.id) !== expectedQuerySeq) return
    const map: Record<string, WebColumnMeta> = {}
    for (const cols of colLists) {
      for (const col of cols) {
        const key = col.columnName.toLowerCase()
        if (!map[key]) {
          map[key] = col
        }
      }
    }
    tab.resultColumnMeta = map
  } catch {
    // 元数据拉取失败静默忽略
  }
}

// 执行只读查询（sqlOverride：仅执行选中的 SQL 片段或当前语句）
const handleExecuteQuery = async (sqlOverride?: string, serverPage = 1) => {
  const sqlToRun = typeof sqlOverride === 'string' && sqlOverride.trim() ? sqlOverride : (currentTab.value?.sql || '')
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先选择目标数据库实例')
    return
  }
  if (!selectedDbName.value) {
    ElMessage.warning('请选择目标数据库')
    return
  }
  if (!currentTab.value || !sqlToRun || sqlToRun.trim().length === 0) {
    ElMessage.warning('请输入待执行的 SQL 查询语句')
    return
  }

  if (!isQuerySupported.value) {
    ElMessage.error('当前数据库实例未开启【支持查询】操作权限，严禁在线执行数据检索！')
    return
  }

  const tab = currentTab.value
  const querySeq = (tabQuerySeqMap.get(tab.id) ?? 0) + 1
  tabQuerySeqMap.set(tab.id, querySeq)
  const instanceIdSnapshot = selectedInstanceId.value
  const dbNameSnapshot = selectedDbName.value
  const startedAt = Date.now()
  tab.loading = true
  tab.resultTab = 'data_grid'
  tab.currentPage = 1
  tab.sortProp = ''
  tab.sortOrder = null
  tab.resultVersion++
  try {
    const payload: Record<string, any> = {
      instanceId: instanceIdSnapshot,
      dbName: dbNameSnapshot,
      sql: sqlToRun,
      limit: queryLimit.value
    }
    if (serverPage > 1) {
      payload.page = serverPage
      payload.pageSize = queryLimit.value
    }
    const res: any = await request.post('/v1/ticket/query', payload)
    if (tabQuerySeqMap.get(tab.id) !== querySeq) return
    const rawData = res.data
    if (rawData && Array.isArray(rawData.rows)) {
      rawData.rows = markRaw(
        rawData.rows.map((row: any) => (row && typeof row === 'object' ? markRaw(row) : row))
      )
    }
    tab.result = rawData && typeof rawData === 'object' ? markRaw(rawData) : rawData
    tab.resultFrozen = false
    const durationMs = Number(rawData?.durationMs ?? (Date.now() - startedAt))
    const totalRows = Number(rawData?.totalRows ?? rawData?.rows?.length ?? 0)
    recordLocalHistory({
      sql: sqlToRun,
      success: Boolean(rawData?.success),
      totalRows: rawData?.success ? totalRows : 0,
      durationMs
    })
    if (rawData?.success) {
      populateResultColumnMeta(tab, instanceIdSnapshot, dbNameSnapshot, sqlToRun, querySeq)
      ElMessage.success(`【${tab.name}】查询成功，耗时 ${durationMs}ms，共返回 ${totalRows} 行数据`)
    } else {
      ElMessage.error(rawData?.errorMessage || '查询执行报错')
    }
  } catch (err: any) {
    if (tabQuerySeqMap.get(tab.id) !== querySeq) return
    console.error('Execute query failed', err)
    recordLocalHistory({
      sql: sqlToRun,
      success: false,
      totalRows: 0,
      durationMs: Date.now() - startedAt
    })
    const errMsg = err?.response?.data?.message || err?.message || '查询执行失败'
    tab.result = markRaw({
      success: false,
      errorMessage: errMsg,
      databaseName: dbNameSnapshot,
      totalRows: 0,
      durationMs: Date.now() - startedAt,
      columns: [],
      rows: []
    })
    if (!(err as any)?.__toastShown) {
      if (errMsg && !err?.isAxiosError) {
        ElMessage.error(errMsg)
      }
    }
  } finally {
    if (tabQuerySeqMap.get(tab.id) === querySeq) {
      tab.loading = false
    }
  }
}

// 加载服务端下一页结果 (S4)
const handleLoadNextServerPage = () => {
  const curPage = Number(currentTab.value?.result?.page || 1)
  handleExecuteQuery(undefined, curPage + 1)
}

// 执行 SQL 执行计划 (EXPLAIN) 分析
const handleExecuteExplain = async () => {
  if (!selectedInstanceId.value) {
    ElMessage.warning('请先选择目标数据库实例')
    return
  }
  if (!selectedDbName.value) {
    ElMessage.warning('请选择目标数据库')
    return
  }
  const explainSql = sqlEditorRef.value?.getSelectedOrCurrentStatement()?.sql || currentTab.value?.sql || ''
  if (!currentTab.value || !explainSql.trim()) {
    ElMessage.warning('请输入待分析执行计划的 SQL 语句')
    return
  }

  const seq = ++explainReqSeq
  explainLoading.value = true
  try {
    const payload = {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      sql: explainSql
    }
    const res: any = await request.post('/v1/ticket/explain', payload)
    if (seq !== explainReqSeq) return
    if (res.data && res.data.success) {
      explainResult.value = res.data
      explainDialogVisible.value = true
      ElMessage.success('执行计划分析成功生成！')
    } else {
      ElMessage.error(res.data?.errorMessage || '执行计划生成失败')
    }
  } catch (err: any) {
    if (seq !== explainReqSeq) return
    if (!(err as any)?.__toastShown) {
      ElMessage.error(err?.response?.data?.message || err?.message || '生成执行计划异常')
    }
  } finally {
    if (seq === explainReqSeq) {
      explainLoading.value = false
    }
  }
}

// ==================== W4：结果网格排序、跨页行号、表头元数据与受控复制 ====================
watch(
  () => currentTab.value?.filterText,
  () => {
    if (currentTab.value) {
      currentTab.value.currentPage = 1
    }
  }
)

const getRowIndex = (idx: number) => {
  const page = currentTab.value?.currentPage || 1
  const size = currentTab.value?.pageSize || 50
  return (page - 1) * size + idx + 1
}

const currentTabDefaultSort = computed(() => {
  const tab = currentTab.value
  if (tab?.sortProp && tab?.sortOrder) {
    return { prop: tab.sortProp, order: tab.sortOrder }
  }
  return undefined
})

const handleResultSortChange = ({ prop, order }: { prop?: string; order?: 'ascending' | 'descending' | null }) => {
  if (!currentTab.value) return
  const nextProp = order && prop ? prop : ''
  const nextOrder = order || null
  const changed = currentTab.value.sortProp !== nextProp || currentTab.value.sortOrder !== nextOrder
  currentTab.value.sortProp = nextProp
  currentTab.value.sortOrder = nextOrder
  if (changed) {
    currentTab.value.currentPage = 1
  }
}

const filteredQueryResultRows = computed(() => {
  const curRes = currentTab.value?.result
  if (!curRes || !curRes.rows) return []
  const text = (currentTab.value?.filterText || '').trim().toLowerCase()
  if (!text) return curRes.rows
  return curRes.rows.filter((row: any) => {
    return Object.values(row).some(v => String(v).toLowerCase().includes(text))
  })
})

const isNullLikeCell = (val: any) => val === null || val === undefined || val === 'NULL'

const compareCellValues = (a: any, b: any): number => {
  const sa = String(a).trim()
  const sb = String(b).trim()
  const numRe = /^-?\d+(?:\.\d+)?$/
  if (numRe.test(sa) && numRe.test(sb)) {
    if (sa.length <= 15 && sb.length <= 15) {
      const na = Number(sa)
      const nb = Number(sb)
      if (Number.isFinite(na) && Number.isFinite(nb)) {
        return na - nb
      }
    } else if (!sa.includes('.') && !sb.includes('.')) {
      try {
        const ba = BigInt(sa)
        const bb = BigInt(sb)
        return ba < bb ? -1 : ba > bb ? 1 : 0
      } catch {}
    }
  }
  return sa.localeCompare(sb, 'zh-CN', { numeric: true })
}

const sortedQueryResultRows = computed(() => {
  const rows = filteredQueryResultRows.value
  const prop = currentTab.value?.sortProp
  const order = currentTab.value?.sortOrder
  if (!prop || !order || rows.length <= 1) return rows
  const factor = order === 'descending' ? -1 : 1
  return [...rows].sort((r1: any, r2: any) => {
    const v1 = r1?.[prop]
    const v2 = r2?.[prop]
    const aNull = isNullLikeCell(v1)
    const bNull = isNullLikeCell(v2)
    if (aNull && bNull) return 0
    if (aNull) return 1
    if (bNull) return -1
    return compareCellValues(v1, v2) * factor
  })
})

const pagedQueryResultRows = computed(() => {
  const page = currentTab.value?.currentPage || 1
  const size = currentTab.value?.pageSize || 50
  const start = (page - 1) * size
  return sortedQueryResultRows.value.slice(start, start + size)
})

const columnMetaByName = computed<Record<string, WebColumnMeta>>(() => {
  const map: Record<string, WebColumnMeta> = {}
  const tab = currentTab.value
  const allowSidebarFallback =
    !tab ||
    tab.queriedTables.length === 0 ||
    tab.queriedTables.some(t => t.toLowerCase() === currentActiveTable.value.toLowerCase())

  if (allowSidebarFallback) {
    for (const raw of tableColumnsData.value) {
      const name = raw?.columnName || raw?.COLUMN_NAME || raw?.name
      if (!name) continue
      map[String(name).toLowerCase()] = {
        columnName: String(name),
        columnType: String(raw.columnType || raw.COLUMN_TYPE || raw.dataType || ''),
        dataType: String(raw.dataType || raw.DATA_TYPE || raw.columnType || ''),
        columnComment: String(raw.columnComment || raw.COLUMN_COMMENT || raw.comment || ''),
        isNullable: String(raw.isNullable || raw.IS_NULLABLE || ''),
        columnKey: String(raw.columnKey || raw.COLUMN_KEY || '')
      }
    }
  }

  if (tab?.resultColumnMeta) {
    Object.assign(map, tab.resultColumnMeta)
  }
  return map
})

const getColumnMeta = (col: string): WebColumnMeta | undefined => {
  if (!col) return undefined
  return columnMetaByName.value[col.toLowerCase()]
}

const getColumnTooltip = (col: string): string => {
  const meta = getColumnMeta(col)
  if (!meta) return col
  const parts: string[] = [meta.columnName || col]
  const typeText = meta.columnType || meta.dataType
  if (typeText) parts.push(typeText)
  if (meta.columnKey === 'PRI') parts.push('主键')
  if (meta.columnComment) parts.push(meta.columnComment)
  return parts.join(' · ')
}

const copyTextToClipboard = async (text: string): Promise<boolean> => {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // 非安全上下文或权限受限时走 execCommand 兜底
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.top = '-9999px'
    ta.style.left = '-9999px'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

const handleCopyCellValue = async (val: any) => {
  if (!isQueryExportSupported.value) {
    ElMessage.warning('当前实例未开放数据导出/复制权限')
    return
  }
  const text = val === null || val === undefined ? '' : String(val)
  const ok = await copyTextToClipboard(applyCopyBlindWatermark(text, 'web_cell_copy'))
  if (ok) {
    ElMessage.success('已复制单元格内容（已嵌入防泄密溯源盲水印）')
  } else {
    ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }
}

const handleCopyCurrentPageTsv = async () => {
  if (!isQueryExportSupported.value) {
    ElMessage.warning('当前实例未开放数据导出/复制权限')
    return
  }
  const cols: string[] = currentTab.value?.result?.columns || []
  const rows = pagedQueryResultRows.value
  if (cols.length === 0 || rows.length === 0) {
    ElMessage.warning('当前页暂无可复制的数据')
    return
  }
  const sanitize = (v: any) => {
    if (v === null || v === undefined) return ''
    return String(v).replace(/[\t\r\n]+/g, ' ')
  }
  const headerLine = cols.map(sanitize).join('\t')
  const dataLines = rows.map((row: any) => cols.map(c => sanitize(row?.[c])).join('\t'))
  const ok = await copyTextToClipboard(applyCopyBlindWatermark([headerLine, ...dataLines].join('\n'), 'web_tsv_copy'))
  if (ok) {
    ElMessage.success(`已复制当前页 ${rows.length} 行数据 (TSV · 已嵌入溯源盲水印)`)
  } else {
    ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }
}

const handleCopyRowJson = async (row: any) => {
  if (!isQueryExportSupported.value) {
    ElMessage.warning('当前实例未开放数据导出/复制权限')
    return
  }
  const cols: string[] = currentTab.value?.result?.columns || Object.keys(row || {})
  const obj: Record<string, any> = {}
  for (const col of cols) {
    obj[col] = row?.[col]
  }
  const ok = await copyTextToClipboard(applyCopyBlindWatermark(JSON.stringify(obj, null, 2), 'web_json_copy'))
  if (ok) {
    ElMessage.success('已复制当前行 JSON（已嵌入防泄密溯源盲水印）')
  } else {
    ElMessage.error('复制失败，请检查浏览器剪贴板权限')
  }
}

const PURE_FINITE_NUMBER_RE = /^[+-]?\d+(?:\.\d+)?$/
const CSV_FORMULA_PREFIX_RE = /^[\t\r ]*[=+\-@]/

const escapeCsvCell = (value: unknown): string => {
  if (value === null || value === undefined) return ''
  if (typeof value === 'number') {
    return Number.isFinite(value) ? String(value) : ''
  }
  let s = typeof value === 'object' ? JSON.stringify(value) : String(value)
  if (!PURE_FINITE_NUMBER_RE.test(s.trim()) && CSV_FORMULA_PREFIX_RE.test(s)) {
    s = `'${s}`
  }
  return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

const handleExportCsv = async () => {
  if (!isQueryExportSupported.value) {
    ElMessage.error('当前数据库实例未开启【支持数据导出】权限，严禁导出脱库！')
    return
  }
  const curRes = currentTab.value?.result
  if (!curRes || !curRes.rows || curRes.rows.length === 0) {
    ElMessage.warning('当前窗口暂无查询结果可供导出')
    return
  }
  const cols = curRes.columns || []
  const rows = curRes.rows || []

  const headerLine = cols.map((c: string) => escapeCsvCell(c)).join(',')
  const dataLines = rows.map((r: any) =>
    cols.map((c: string) => escapeCsvCell(r?.[c])).join(',')
  )
  const csvContent = '\uFEFF' + [headerLine, ...dataLines].join('\n') + '\n'
  const filename = `${selectedDbName.value}_${currentTab.value?.name || 'query'}_${Date.now()}.csv`

  if (isHarmonyRuntime()) {
    try {
      const saved = await saveFileViaHarmony(filename, csvContent, 'text/csv;charset=utf-8;')
      if (saved) ElMessage.success('CSV 数据已保存到本地')
    } catch (err: any) {
      ElMessage.error(err?.message || 'CSV 导出保存失败')
    }
    return
  }

  const blob = new Blob([csvContent], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success('CSV 数据导出成功')
}

const handleExportJson = async () => {
  if (!isQueryExportSupported.value) {
    ElMessage.error('当前数据库实例未开启【支持数据导出】权限，严禁导出脱库！')
    return
  }
  const curRes = currentTab.value?.result
  if (!curRes || !curRes.rows || curRes.rows.length === 0) {
    ElMessage.warning('当前窗口暂无查询结果可供导出')
    return
  }
  const jsonStr = JSON.stringify(curRes.rows, null, 2)
  const filename = `${selectedDbName.value}_${currentTab.value?.name || 'query'}_${Date.now()}.json`

  if (isHarmonyRuntime()) {
    try {
      const saved = await saveFileViaHarmony(filename, jsonStr, 'application/json;charset=utf-8;')
      if (saved) ElMessage.success('JSON 数据已保存到本地')
    } catch (err: any) {
      ElMessage.error(err?.message || 'JSON 导出保存失败')
    }
    return
  }

  const blob = new Blob([jsonStr], { type: 'application/json;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  URL.revokeObjectURL(url)
  ElMessage.success('JSON 数据导出成功')
}

const handleGoToMasking = (tableName?: string) => {
  const query: any = {}
  if (selectedInstanceId.value) query.instanceId = selectedInstanceId.value
  if (selectedDbName.value) query.dbName = selectedDbName.value
  if (typeof tableName === 'string' && tableName) {
    query.tableName = tableName
  } else if (currentActiveTable.value) {
    query.tableName = currentActiveTable.value
  }
  router.push({ path: '/data-masking', query })
}

const getMaskRuleForCol = (col: string): string => {
  if (!col) return ''
  // 1. 优先读取后端直接返回的动态脱敏字段映射 (字段名 -> 规则名)
  const res = currentTab.value?.result
  if (res?.maskedColumns && res.maskedColumns[col]) {
    return res.maskedColumns[col]
  }
  // 2. 字段名敏感模式匹配兜底提示
  const lower = col.toLowerCase()
  if (lower.includes('phone') || lower.includes('mobile') || lower.includes('tel')) return '手机号掩码'
  if (lower.includes('id_card') || lower.includes('idcard') || lower.includes('identity')) return '身份证掩码'
  if (lower.includes('email') || lower.includes('mail')) return '邮箱掩码'
  if (lower.includes('bank') || lower.includes('card_no')) return '银行卡掩码'
  if (lower.includes('password') || lower.includes('passwd') || lower.includes('secret') || lower.includes('token')) return '密码掩码'
  if (lower.includes('address') || lower.includes('addr')) return '地址掩码'
  if (lower === 'name' || lower === 'real_name' || lower === 'username' || lower.includes('owner')) return '姓名掩码'
  return ''
}

const isUnauthorizedTableError = (msg?: string): boolean => {
  if (!msg) return false
  return /未授权|查询权限|临时权限|申请权限|query-access|无权查询/i.test(msg)
}

const openQuickAccessDrawer = (tables: string[] = []) => {
  if (!selectedInstanceId.value || !selectedDbName.value) {
    ElMessage.warning('请先选择目标数据库实例和数据库')
    return
  }
  const clean = tables.map(t => t.trim()).filter(Boolean)
  quickAccessForm.value = {
    tablesText: clean.length > 0 ? clean.join(', ') : (currentActiveTable.value || '*'),
    expireHours: 24,
    reason: ''
  }
  quickAccessDrawerVisible.value = true
}

const openQuickAccessForSql = (sql?: string) => {
  const { tables } = extractSqlTableReferences(sql || '')
  openQuickAccessDrawer(tables.length > 0 ? tables : (currentActiveTable.value ? [currentActiveTable.value] : ['*']))
}

const submitQuickAccessRequest = async () => {
  const tables = quickAccessForm.value.tablesText
    .split(/[,，\s]+/)
    .map(s => s.trim())
    .filter(Boolean)
  if (tables.length === 0) {
    ElMessage.warning('请至少填写一张目标表名（或 * 表示整库）')
    return
  }
  if (!quickAccessForm.value.reason.trim()) {
    ElMessage.warning('请填写业务排查原因')
    return
  }
  quickAccessSubmitting.value = true
  try {
    await request.post('/v1/query-access', {
      instanceId: selectedInstanceId.value,
      dbName: selectedDbName.value,
      tables,
      expireHours: quickAccessForm.value.expireHours,
      reason: quickAccessForm.value.reason.trim()
    })
    ElMessage.success('库表临时查询权限申请已提交，审批通过后将自动生效')
    quickAccessDrawerVisible.value = false
    void loadActiveGrantsForContext(selectedInstanceId.value, selectedDbName.value)
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '提交查询权限申请失败')
    }
  } finally {
    quickAccessSubmitting.value = false
  }
}

const handleFormatCurrentSql = () => {
  if (!currentTab.value || !currentTab.value.sql || !currentTab.value.sql.trim()) return
  currentTab.value.sql = normalizeSql(currentTab.value.sql)
  ElMessage.success('已完成 SQL 规范格式化')
}

const handleDataQueryKeyDown = (e: KeyboardEvent) => {
  // Ctrl/Cmd + I：唤起 AI 内联改写差异预览
  if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === 'i') {
    e.preventDefault()
    openInlineAiDiffToolbar()
    return
  }
  // Ctrl/Cmd + Shift + F：格式化当前 SQL
  if ((e.ctrlKey || e.metaKey) && e.shiftKey && e.key.toLowerCase() === 'f') {
    e.preventDefault()
    handleFormatCurrentSql()
    return
  }
  // Alt + 1..9：切换查询窗口标签页
  if (e.altKey && !e.ctrlKey && !e.metaKey && e.key >= '1' && e.key <= '9') {
    const idx = parseInt(e.key, 10) - 1
    if (idx >= 0 && idx < queryTabs.value.length) {
      e.preventDefault()
      activeTabId.value = queryTabs.value[idx].id
    }
    return
  }
  // 非输入态下 Shift + ? 唤起快捷键速查
  const target = e.target as HTMLElement | null
  const inEditable = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable)
  if (!inEditable && e.shiftKey && e.key === '?') {
    e.preventDefault()
    shortcutHelpVisible.value = !shortcutHelpVisible.value
  }
}

const checkPermalinkFromRoute = () => {
  const raw = route.query.permalink
  const code = Array.isArray(raw) ? raw[0] : raw
  if (code && String(code).trim()) {
    activePermalinkCode.value = String(code).trim()
    activePowerDrawer.value = 'team-queries'
  }
}

watch(
  () => route.query.permalink,
  () => {
    checkPermalinkFromRoute()
  }
)

onMounted(() => {
  window.addEventListener('beforeunload', persistNow)
  window.addEventListener('keydown', handleDataQueryKeyDown)
  loadInstances()
  void fetchMyRowBudgetStatus()
  checkPermalinkFromRoute()
})

onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', persistNow)
  window.removeEventListener('keydown', handleDataQueryKeyDown)
  if (sidebarLayoutTimer) {
    clearTimeout(sidebarLayoutTimer)
    sidebarLayoutTimer = null
  }
  if (persistTimer) persistNow()
})
</script>

<style scoped>
.data-query-workbench {
  min-height: 100%;
  height: auto;
  width: 100%;
  min-width: 0;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
}

.workbench-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
  gap: 10px;
}

.header-titles .main-title {
  font-size: 18px;
  font-weight: 700;
  color: var(--c-text);
  margin: 0;
}

.header-titles .sub-title {
  font-size: 13px;
  color: var(--c-text-3);
  margin-top: 4px;
  display: block;
}

.header-right {
  display: flex;
  align-items: center;
}

.query-top-toolbar {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 12px 16px;
  margin-bottom: 12px;
  box-shadow: var(--shadow-sm);
}

.toolbar-items {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 16px;
}

.toolbar-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.item-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text-2);
}

.toolbar-actions {
  margin-left: auto;
  display: flex;
  gap: 10px;
}

/* ==================== 左右分栏布局 ==================== */
.main-split-layout {
  display: flex;
  gap: 14px;
  flex: 1;
  min-height: 520px;
}

.left-table-sidebar {
  width: 270px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  display: flex;
  flex-direction: column;
  box-shadow: var(--shadow-sm);
  flex-shrink: 0;
  transition: width 0.22s ease;
}

.left-table-sidebar.is-collapsed {
  width: 40px;
}

.sidebar-collapsed-rail {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 14px 4px;
  gap: 10px;
  cursor: pointer;
  height: 100%;
  color: var(--c-text-2);
  user-select: none;
  transition: background 0.2s;
}

.sidebar-collapsed-rail:hover {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.collapsed-vertical-text {
  writing-mode: vertical-rl;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 2px;
}

.sidebar-header {
  padding: 12px;
  border-bottom: 1px solid var(--c-border);
  background: var(--c-muted-bg);
}

.sidebar-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
  display: flex;
  align-items: center;
  gap: 6px;
}

.table-list-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 6px;
}

.table-list-item {
  padding: 8px 10px;
  border-radius: 4px;
  cursor: pointer;
  margin-bottom: 4px;
  transition: all 0.2s;
}

.table-list-item:hover {
  background-color: var(--c-accent-soft);
}

.table-list-item.active {
  background-color: var(--c-accent-border);
  border-left: 3px solid var(--c-accent);
}

.tbl-item-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.kbd-chip {
  display: inline-block;
  padding: 2px 7px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  border-radius: 5px;
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text);
}

.tbl-icon {
  color: var(--c-accent);
  font-size: 14px;
}

.tbl-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tbl-item-desc {
  font-size: 11px;
  color: var(--c-text-3);
  margin-top: 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.empty-tables-tip {
  text-align: center;
  color: var(--c-text-3);
  font-size: 12px;
  padding: 30px 10px;
}

/* ==================== 右侧主区 ==================== */
.right-query-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.editor-box {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  overflow: hidden;
  box-shadow: var(--shadow-sm);
}

.editor-tools {
  background: var(--c-subtle);
  padding: 8px 14px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  border-bottom: 1px solid var(--c-border);
}

.tools-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.tools-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.editor-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
  display: flex;
  align-items: center;
  gap: 6px;
  margin-right: 6px;
}

.quick-sql-tag {
  cursor: pointer;
  transition: all 0.2s;
}

.quick-sql-tag:hover {
  border-color: var(--c-accent);
  color: var(--c-accent);
  background: var(--c-accent-soft);
}

.data-query-monaco {
  border: none !important;
  border-radius: 0 !important;
}

.result-tabs-container {
  flex: 1;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  box-shadow: var(--shadow-sm);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.custom-result-tabs :deep(.el-tabs__header) {
  margin: 0;
  background: var(--c-muted-bg);
  padding: 0 12px;
}

.grid-card {
  display: flex;
  flex-direction: column;
}

.grid-status-bar {
  background: var(--c-muted-bg);
  padding: 8px 14px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  border-bottom: 1px solid var(--c-border);
}

.status-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.status-tag {
  font-size: 12px;
  font-weight: bold;
  padding: 2px 8px;
  border-radius: 4px;
  background: var(--c-text-3);
  color: #ffffff;
  margin-right: 10px;
}

.status-tag.success {
  background: var(--c-success);
}

.status-tag.error {
  background: var(--c-danger);
}

.meta-text {
  font-size: 12px;
  color: var(--c-text-2);
}

.meta-text b {
  color: var(--c-text);
}

.table-render-wrap {
  padding: 8px;
}

.result-data-table :deep(th.el-table__cell.is-sortable .cell) {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.grid-col-header {
  display: inline-flex;
  flex-direction: column;
  align-items: flex-start;
  line-height: 1.25;
  min-width: 0;
  max-width: calc(100% - 22px);
}

.grid-col-header-top {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.grid-col-name {
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.grid-mask-badge {
  font-size: 10px;
  padding: 0 4px;
  height: 18px;
  line-height: 16px;
  border-radius: 3px;
  flex-shrink: 0;
}

.grid-col-comment {
  font-size: 10.5px;
  font-weight: 400;
  color: var(--c-text-3);
  max-width: 140px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
}

.grid-cell-wrap {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  width: 100%;
  min-width: 0;
}

.grid-cell-wrap.is-copyable {
  cursor: copy;
}

.grid-cell-value {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.grid-cell-suffix {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.cell-copy-btn {
  font-size: 13px;
  color: var(--c-text-3);
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.15s ease, color 0.15s ease;
}

.grid-cell-wrap:hover .cell-copy-btn {
  opacity: 1;
}

.cell-copy-btn:hover {
  color: var(--c-accent);
}

/* ==================== W3：SQL 查询历史抽屉样式 ==================== */
.history-drawer-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}

.history-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.history-empty-wrap {
  padding: 24px 0;
}

.server-history-body {
  min-height: 160px;
}

.history-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-height: calc(100vh - 200px);
  overflow-y: auto;
  padding-right: 4px;
}

.history-card {
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-surface);
  padding: 10px 12px;
  transition: border-color 0.2s ease, box-shadow 0.2s ease;
}

.history-card:hover {
  border-color: var(--c-accent);
  box-shadow: var(--shadow-sm);
}

.history-card-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.history-meta-left {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex: 1;
}

.history-target {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-time {
  font-size: 11px;
  color: var(--c-text-3);
  white-space: nowrap;
  flex-shrink: 0;
}

.history-card-sql {
  margin: 0 0 8px 0;
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  font-family: 'JetBrains Mono', Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.45;
  color: var(--c-text);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 92px;
  overflow-y: auto;
}

.history-card-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.history-stats {
  font-size: 11.5px;
  color: var(--c-text-3);
}

.history-card-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.null-val {
  color: var(--c-text-4);
  font-style: italic;
}

.empty-result-placeholder {
  padding: 40px 0;
}

.schema-card {
  padding: 10px;
}

.schema-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 4px 12px 4px;
  font-size: 13px;
  color: var(--c-text-2);
}

/* ==================== 多查询窗口标签栏样式 ==================== */
.query-tabs-header-bar {
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-bottom: none;
  border-top-left-radius: 6px;
  border-top-right-radius: 6px;
  padding: 4px 8px 0 8px;
}

.multi-query-tabs :deep(.el-tabs__header) {
  margin: 0;
  border-bottom: none;
}

.multi-query-tabs :deep(.el-tabs__nav) {
  border-radius: 4px 4px 0 0;
  border-color: var(--c-border-strong);
}

.multi-query-tabs :deep(.el-tabs__item) {
  font-size: 12.5px;
  font-weight: 500;
  height: 34px;
  line-height: 34px;
  padding: 0 14px !important;
  color: var(--c-text-3);
  border-color: var(--c-border-strong);
  background: var(--c-subtle);
  transition: all 0.2s ease;
}

.multi-query-tabs :deep(.el-tabs__item.is-active) {
  color: var(--c-accent);
  background: var(--c-surface);
  font-weight: 600;
  border-bottom-color: var(--c-surface);
}

.tab-pill-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
}

.tab-title-text {
  max-width: 130px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tab-rows-tag {
  font-size: 10.5px;
  background: var(--c-success-soft);
  color: var(--c-success);
  border: 1px solid var(--c-success-border);
  border-radius: 10px;
  padding: 0 5px;
  line-height: 16px;
  font-weight: 600;
}

.tab-err-tag {
  font-size: 10.5px;
  background: var(--c-danger-soft);
  color: var(--c-danger);
  border: 1px solid var(--c-danger-border);
  border-radius: 10px;
  padding: 0 5px;
  line-height: 16px;
  font-weight: 600;
}

.tab-edit-icon {
  margin-left: 2px;
  font-size: 12px;
  color: var(--c-text-4);
  opacity: 0;
  transition: opacity 0.2s;
}

.tab-pill-label:hover .tab-edit-icon {
  opacity: 1;
}

.scope-picker-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.scope-picker-item {
  border: 1px solid var(--c-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--c-muted-bg);
  cursor: pointer;
  transition: border-color 0.16s ease, background 0.16s ease;
}

.scope-picker-item:hover {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
}

.scope-item-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}

.scope-item-idx {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 4px;
  background: var(--c-accent);
  color: #fff;
  font-size: 11px;
  font-weight: 700;
}

.scope-item-lines {
  margin-left: auto;
  font-size: 12px;
  color: var(--c-text-3);
}

.scope-item-preview {
  display: block;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  color: var(--c-text-2);
  word-break: break-all;
}
</style>
