<template>
  <el-container class="layout-container" :class="{ 'is-sidebar-collapsed': isCollapse }">
    <!-- 左侧现代暗黑科技风导航栏 -->
    <el-aside :width="isCollapse ? '64px' : '240px'" class="layout-aside">
      <!-- 品牌 Logo 区域 -->
      <div class="brand-header" @click="router.push(userStore.isAdmin ? '/dashboard' : '/workbench')">
        <div class="brand-logo-icon" aria-hidden="true">骥</div>
        <div class="brand-text-wrap" v-if="!isCollapse">
          <div class="brand-title">{{ brandingState.productName }}</div>
        </div>
      </div>

      <!-- 导航菜单 -->
      <el-scrollbar class="aside-menu-scrollbar">
        <el-menu
          :default-active="activeMenu"
          :default-openeds="isCollapse ? [] : defaultOpenGroups"
          :collapse="isCollapse"
          class="el-menu-vertical"
          router
          :collapse-transition="false"
        >
          <!-- 0. 角色定制个人工作台（全角色首页） -->
          <el-menu-item index="/workbench">
            <el-icon class="menu-icon"><Grid /></el-icon>
            <template #title>
              <span class="menu-title">个人工作台</span>
              <el-tag
                v-if="!userStore.isAdmin && pendingApprovals.length > 0"
                size="small"
                effect="dark"
                type="danger"
                class="menu-badge"
              >
                {{ pendingApprovals.length }}
              </el-tag>
            </template>
          </el-menu-item>

          <!-- 1. 平台总览 (仅超级管理员/管理角色可见) -->
          <el-menu-item index="/dashboard" v-if="userStore.isAdmin || userStore.hasPermission('/dashboard')">
            <el-icon class="menu-icon"><Odometer /></el-icon>
            <template #title>
              <span class="menu-title">{{ $t('menu.dashboard') }}</span>
              <el-tag size="small" effect="dark" type="danger" class="menu-badge" v-if="pendingApprovals.length > 0">
                {{ pendingApprovals.length }}
              </el-tag>
            </template>
          </el-menu-item>

          <!-- 2. 工单中心 -->
          <el-sub-menu index="/tickets" v-if="hasAnyPermission(['/ticket-list', '/ticket-create', '/batch-release', '/ai-sql-review', '/sql-audit-rules'])">
            <template #title>
              <el-icon class="menu-icon"><Document /></el-icon>
              <span>{{ $t('menu.tickets') }}</span>
            </template>
            <el-menu-item index="/ticket-list" v-if="userStore.hasPermission('/ticket-list')">
              <el-icon><Tickets /></el-icon>
              <template #title><span>{{ $t('menu.ticketList') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/ticket-create" v-if="userStore.hasPermission('/ticket-create')">
              <el-icon><EditPen /></el-icon>
              <template #title><span>{{ $t('menu.ticketCreate') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/batch-release" v-if="userStore.hasPermission('/batch-release')">
              <el-icon><CopyDocument /></el-icon>
              <template #title><span>{{ $t('menu.batchRelease') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/ai-sql-review" v-if="userStore.hasPermission('/ai-sql-review')">
              <el-icon><MagicStick /></el-icon>
              <template #title><span>{{ $t('menu.aiSqlReview') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/sql-audit-rules" v-if="userStore.hasPermission('/sql-audit-rules')">
              <el-icon><Setting /></el-icon>
              <template #title><span>{{ $t('menu.sqlAuditRules') }}</span></template>
            </el-menu-item>
          </el-sub-menu>

          <!-- 3. 数据操作与安全 -->
          <el-sub-menu index="/data" v-if="hasAnyPermission(['/data-query', '/sql-notebook', '/query-access', '/data-export', '/data-archiving', '/data-masking', '/enterprise-ops', '/data-service-hub', '/omni-flagship-hub', '/zenith-gov-hub', '/audit-dashboard'])">
            <template #title>
              <el-icon class="menu-icon"><Search /></el-icon>
              <span>{{ $t('menu.dataSecurity') }}</span>
            </template>
            <el-menu-item index="/data-query" v-if="userStore.hasPermission('/data-query')">
              <el-icon><Search /></el-icon>
              <template #title><span>{{ $t('menu.dataQuery') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/sql-notebook" v-if="userStore.hasPermission('/sql-notebook') || userStore.hasPermission('/data-query')">
              <el-icon><Document /></el-icon>
              <template #title><span>SQL 笔记本与零 SQL 卡片</span></template>
            </el-menu-item>
            <el-menu-item index="/query-access" v-if="userStore.hasPermission('/query-access')">
              <el-icon><Key /></el-icon>
              <template #title><span>{{ $t('menu.queryAccess') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/data-export" v-if="userStore.hasPermission('/data-export')">
              <el-icon><Download /></el-icon>
              <template #title><span>{{ $t('menu.dataExport') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/data-archiving" v-if="userStore.hasPermission('/data-archiving') || userStore.hasPermission('/data-export')">
              <el-icon><FolderOpened /></el-icon>
              <template #title><span>冷热数据归档</span></template>
            </el-menu-item>
            <el-menu-item index="/data-masking" v-if="userStore.hasPermission('/data-masking')">
              <el-icon><Hide /></el-icon>
              <template #title><span>{{ $t('menu.dataMasking') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/enterprise-ops" v-if="userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/schema-compare') || userStore.hasPermission('/data-masking')">
              <el-icon><Operation /></el-icon>
              <template #title><span>企业运维与安全总控</span></template>
            </el-menu-item>
            <el-menu-item index="/data-service-hub" v-if="userStore.hasPermission('/data-service-hub') || userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking')">
              <el-icon><Share /></el-icon>
              <template #title><span>数据服务与血缘中心</span></template>
            </el-menu-item>
            <el-menu-item index="/omni-flagship-hub" v-if="userStore.hasPermission('/omni-flagship-hub') || userStore.hasPermission('/data-service-hub') || userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking')">
              <el-icon><Cpu /></el-icon>
              <template #title><span>全栈分片与治理旗舰</span></template>
            </el-menu-item>
            <el-menu-item index="/zenith-gov-hub" v-if="userStore.hasPermission('/zenith-gov-hub') || userStore.hasPermission('/omni-flagship-hub') || userStore.hasPermission('/data-service-hub') || userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking')">
              <el-icon><Lock /></el-icon>
              <template #title><span>智能治理与安全策略</span></template>
            </el-menu-item>
            <el-menu-item index="/audit-dashboard" v-if="userStore.hasPermission('/audit-dashboard')">
              <el-icon><DataAnalysis /></el-icon>
              <template #title><span>{{ $t('menu.auditDashboard') }}</span></template>
            </el-menu-item>
          </el-sub-menu>

          <!-- 4. 实例与资源管理 (业务资源组统一归纳于此，操作路径最顺畅) -->
          <el-sub-menu index="/instances" v-if="hasAnyPermission(['/instance-list', '/resource-group-list', '/instance-databases', '/instance-accounts', '/instance-sessions', '/slow-query', '/instance-params', '/instance-config', '/schema-compare'])">
            <template #title>
              <el-icon class="menu-icon"><Coin /></el-icon>
              <span>{{ $t('menu.instances') }}</span>
            </template>
            <el-menu-item index="/instance-list" v-if="userStore.hasPermission('/instance-list')">
              <el-icon><List /></el-icon>
              <template #title><span>{{ $t('menu.instanceList') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/resource-group-list" v-if="userStore.hasPermission('/resource-group-list')">
              <el-icon><Suitcase /></el-icon>
              <template #title>
                <span>{{ $t('menu.resourceGroups') }}</span>
              </template>
            </el-menu-item>
            <el-menu-item index="/instance-databases" v-if="userStore.hasPermission('/instance-databases')">
              <el-icon><FolderOpened /></el-icon>
              <template #title><span>{{ $t('menu.instanceDatabases') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/instance-accounts" v-if="userStore.hasPermission('/instance-accounts')">
              <el-icon><User /></el-icon>
              <template #title><span>{{ $t('menu.instanceAccounts') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/schema-compare" v-if="userStore.hasPermission('/schema-compare')">
              <el-icon><Switch /></el-icon>
              <template #title><span>{{ $t('menu.schemaCompare') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/instance-sessions" v-if="userStore.hasPermission('/instance-sessions')">
              <el-icon><DataLine /></el-icon>
              <template #title><span>{{ $t('menu.instanceSessions') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/slow-query" v-if="userStore.hasPermission('/slow-query')">
              <el-icon><Timer /></el-icon>
              <template #title><span>{{ $t('menu.slowQuery') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/instance-params" v-if="userStore.hasPermission('/instance-params')">
              <el-icon><Monitor /></el-icon>
              <template #title><span>{{ $t('menu.instanceParams') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/instance-config" v-if="userStore.hasPermission('/instance-config') || userStore.hasPermission('/instance-list')">
              <el-icon><Setting /></el-icon>
              <template #title><span>{{ $t('menu.instanceConfig') }}</span></template>
            </el-menu-item>
          </el-sub-menu>

          <!-- 5. 用户与权限组织 -->
          <el-sub-menu index="/perms" v-if="hasAnyPermission(['/user-list', '/role-list'])">
            <template #title>
              <el-icon class="menu-icon"><UserFilled /></el-icon>
              <span>{{ $t('menu.usersPerms') }}</span>
            </template>
            <el-menu-item index="/user-list" v-if="userStore.hasPermission('/user-list')">
              <el-icon><User /></el-icon>
              <template #title><span>{{ $t('menu.userList') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/role-list" v-if="userStore.hasPermission('/role-list')">
              <el-icon><Lock /></el-icon>
              <template #title><span>{{ $t('menu.roleList') }}</span></template>
            </el-menu-item>
          </el-sub-menu>

          <!-- 6. 系统与配置 -->
          <el-sub-menu index="/system" v-if="hasAnyPermission(['/workflow-designer', '/time-windows', '/compliance-center', '/ai-config', '/notification-config', '/license', '/settings'])">
            <template #title>
              <el-icon class="menu-icon"><Operation /></el-icon>
              <span>{{ $t('menu.system') }}</span>
            </template>
            <el-menu-item index="/workflow-designer" v-if="userStore.hasPermission('/workflow-designer')">
              <el-icon><Share /></el-icon>
              <template #title><span>{{ $t('menu.workflowDesigner') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/time-windows" v-if="userStore.hasPermission('/time-windows')">
              <el-icon><Clock /></el-icon>
              <template #title><span>{{ $t('menu.timeWindows') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/compliance-center" v-if="userStore.isAdmin || userStore.hasPermission('/compliance-center')">
              <el-icon><Lock /></el-icon>
              <template #title><span>企业合规中心</span></template>
            </el-menu-item>
            <el-menu-item index="/ai-config" v-if="userStore.hasPermission('/ai-config') || userStore.hasPermission('/settings')">
              <el-icon><Cpu /></el-icon>
              <template #title>
                <span>{{ $t('menu.aiConfig') }}</span>
              </template>
            </el-menu-item>
            <el-menu-item index="/notification-config" v-if="userStore.hasPermission('/notification-config') || userStore.hasPermission('/settings')">
              <el-icon><Bell /></el-icon>
              <template #title>
                <span>{{ $t('menu.notificationConfig') }}</span>
              </template>
            </el-menu-item>
            <el-menu-item index="/license" v-if="userStore.hasPermission('/license')">
              <el-icon><Key /></el-icon>
              <template #title><span>{{ $t('menu.license') }}</span></template>
            </el-menu-item>
            <el-menu-item index="/settings" v-if="userStore.hasPermission('/settings')">
              <el-icon><Brush /></el-icon>
              <template #title><span>{{ $t('menu.settings') }}</span></template>
            </el-menu-item>
          </el-sub-menu>
        </el-menu>
      </el-scrollbar>

      <!-- 侧边栏底部折叠切换器 -->
      <div class="aside-footer" @click="isCollapse = !isCollapse">
        <el-icon class="collapse-icon">
          <Fold v-if="!isCollapse" />
          <Expand v-else />
        </el-icon>
        <span class="collapse-text" v-if="!isCollapse">收起</span>
      </div>
    </el-aside>

    <!-- 右侧主体内容容器 -->
    <el-container class="inner-container">
      <!-- 现代化精致 Header -->
      <el-header class="layout-header">
        <div class="header-left">
          <!-- 返回官网快捷入口（仅配置了企业官网时显示） -->
          <template v-if="!inHarmony && !brandingState.airGappedMode && brandingState.website">
            <a :href="brandingState.website" target="_blank" rel="noopener noreferrer" class="portal-return-link" title="访问官网">
              <el-icon><Back /></el-icon>
              <span>官网</span>
            </a>
            <span class="header-split" aria-hidden="true"></span>
          </template>
          <!-- 面包屑导航 -->
          <el-breadcrumb separator="/" class="layout-breadcrumb">
            <el-breadcrumb-item v-if="currentModuleTitle">
              <span>{{ currentModuleTitle }}</span>
            </el-breadcrumb-item>
            <el-breadcrumb-item>
              <span class="active-crumb">{{ currentPageTitle }}</span>
            </el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="header-right">
          <!-- 快捷全局功能与跨实体命令面板 (Ctrl + K) -->
          <div class="quick-search-trigger" role="button" tabindex="0" aria-label="打开全局命令面板" @click="handleOpenSearchDialog" @keydown.enter.prevent="handleOpenSearchDialog">
            <el-icon><Search /></el-icon>
            <span>全局搜索</span>
            <kbd class="shortcut-key">{{ shortcutLabel }}</kbd>
          </div>

          <!-- 16 语言 / 17 区域原生名称切换（热更新 + RTL） -->
          <el-select
            :model-value="String(locale)"
            size="small"
            class="header-lang-select"
            :aria-label="$t('header.switchLang')"
            data-i18n-skip
            @update:model-value="handleChangeLocale"
          >
            <el-option
              v-for="item in SUPPORTED_LOCALES"
              :key="item.code"
              :label="item.nativeName"
              :value="item.code"
              data-i18n-skip
            />
          </el-select>

          <!-- 意见反馈与官方回复入口（离线隔离模式下隐藏） -->
          <el-badge v-if="!brandingState.airGappedMode" :value="feedbackUnread" :hidden="feedbackUnread === 0" :max="99">
            <el-button size="small" plain @click="openFeedbackDialog">
              <el-icon style="margin-right: 4px;"><ChatDotRound /></el-icon>意见反馈
            </el-button>
          </el-badge>

          <!-- 待办审批提醒通知中心 -->
          <el-popover
            placement="bottom-end"
            :width="380"
            trigger="click"
            popper-class="notification-popover"
          >
            <template #reference>
              <div class="header-tool-btn" :class="{ 'has-badge': pendingApprovals.length > 0 }">
                <el-badge :value="pendingApprovals.length" :hidden="pendingApprovals.length === 0" :max="99">
                  <el-button circle class="bell-btn">
                    <el-icon :size="17"><Bell /></el-icon>
                  </el-button>
                </el-badge>
              </div>
            </template>

            <!-- 待办审批列表弹窗内容 -->
            <div class="notification-card">
              <div class="n-header">
                <div class="n-title">
                  <span>待我审批</span>
                  <span class="n-count" v-if="pendingApprovals.length">{{ pendingApprovals.length }}</span>
                </div>
                <el-button link type="primary" size="small" :icon="Refresh" @click="fetchPendingApprovals">刷新</el-button>
              </div>

              <div class="n-body" v-if="pendingApprovals.length > 0">
                <div
                  v-for="item in pendingApprovals"
                  :key="item.id"
                  class="n-item"
                  @click="handleGoToApproval(item.id)"
                >
                  <div class="n-item-top">
                    <span class="n-item-type">[{{ formatType(item.type) }}]</span>
                    <span class="n-item-id">#{{ item.id }} {{ item.businessKey }}</span>
                    <el-tag size="small" type="warning" effect="plain" class="n-item-node">
                      {{ item.currentNodeName || '待初审/复审' }}
                    </el-tag>
                  </div>
                  <div class="n-item-meta">
                    <span>目标库：<b>{{ item.instanceName }} / {{ item.dbName }}</b></span>
                  </div>
                  <div class="n-item-desc" :title="item.reason">
                    {{ item.reason || '无描述' }}
                  </div>
                  <div class="n-item-footer">
                    <span class="n-item-applicant">申请人：{{ item.applicantName || item.applicantIdCard }}</span>
                    <span class="n-item-time">{{ formatTime(item.createTime) }}</span>
                  </div>
                </div>
              </div>

              <el-empty v-else description="没有待你审批的工单" :image-size="64" style="padding: 20px 0;" />

              <div class="n-footer" v-if="pendingApprovals.length > 0">
                <el-button type="primary" size="small" style="width: 100%;" @click="handleGoToAllTickets">
                  查看全部工单列表
                </el-button>
              </div>
            </div>
          </el-popover>

          <!-- 分隔线 -->
          <div class="header-divider"></div>

          <!-- 用户头像与角色信息 -->
          <el-dropdown @command="handleUserCommand" trigger="click">
            <div class="user-profile-badge">
              <div class="avatar-box">
                <el-avatar size="small" class="custom-avatar">
                  {{ userRealName ? userRealName.substring(0, 1) : '管' }}
                </el-avatar>
                <span class="status-dot"></span>
              </div>
              <div class="user-text-info">
                <span class="user-name">{{ userRealName }}</span>
                <span class="role-pill">{{ formatRoleNameZh(userStore.userRole) }}</span>
              </div>
              <el-icon class="arrow-icon"><ArrowDown /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu class="custom-dropdown-menu">
                <div class="user-dropdown-header">
                  <div class="u-name">{{ userRealName }}</div>
                  <div class="u-role">权限身份：{{ formatRoleNameZh(userStore.userRole) }}</div>
                </div>
                <el-dropdown-item command="profile">
                  <el-icon><User /></el-icon>个人中心 / 账号设置
                </el-dropdown-item>
                <el-dropdown-item command="ai-config" v-if="userStore.isAdmin || userStore.hasPermission('/ai-config')">
                  <el-icon><Cpu /></el-icon>AI 模型与配置中心
                </el-dropdown-item>
                <el-dropdown-item command="notification-config" v-if="userStore.isAdmin || userStore.hasPermission('/notification-config')">
                  <el-icon><Bell /></el-icon>消息通知与告警配置
                </el-dropdown-item>
                <el-dropdown-item command="settings" v-if="userStore.isAdmin || userStore.hasPermission('/settings')">
                  <el-icon><Brush /></el-icon>个性化外观与主题
                </el-dropdown-item>
                <el-dropdown-item command="local-workbench">
                  <el-icon><EditPen /></el-icon>本地 SQL 离线工作台
                </el-dropdown-item>
                <el-dropdown-item v-if="!brandingState.airGappedMode" command="feedback">
                  <el-icon><ChatDotRound /></el-icon>意见反馈与官方回复
                </el-dropdown-item>
                <el-dropdown-item command="privacy">
                  <el-icon><Lock /></el-icon>隐私政策与关于
                </el-dropdown-item>
                <el-dropdown-item v-if="brandingState.allowSelfDeleteAccount" command="delete-account">
                  <el-icon><Warning /></el-icon>永久注销账号
                </el-dropdown-item>
                <el-dropdown-item command="logout" divided class="logout-item">
                  <el-icon><SwitchButton /></el-icon>退出登录
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <!-- 主视图路由展示区域 -->
      <el-main class="layout-main">
        <router-view v-slot="{ Component }">
          <transition name="fade-transform" mode="out-in">
            <component :is="Component" />
          </transition>
        </router-view>
      </el-main>
    </el-container>

    <!-- 全局跨实体命令面板 (Ctrl + K) -->
    <el-dialog
      v-model="searchDialogVisible"
      title="全局命令面板"
      width="640px"
      :show-close="false"
      class="quick-search-dialog"
      align-center
      @opened="searchInputRef?.focus()"
    >
      <el-input
        v-model="searchKeyword"
        placeholder="输入工单号、实例别名、库/表名、收藏 SQL 或功能页名称；回车直达首项"
        :prefix-icon="Search"
        clearable
        size="large"
        ref="searchInputRef"
        class="search-dialog-input"
        @keydown.enter.prevent="handleQuickNavigateFirst"
      />
      <div class="search-results-list" v-loading="globalSearchLoading">
        <template v-if="globalSearchResults.tickets.length > 0">
          <div class="palette-group-title">变更工单 ({{ globalSearchResults.tickets.length }})</div>
          <div
            v-for="t in globalSearchResults.tickets"
            :key="`t-${t.id}`"
            class="search-result-item"
            @click="handleQuickNavigate(`/ticket/${t.id}`)"
          >
            <div class="s-meta">
              <div class="s-title">#{{ t.id }} {{ t.reason || t.businessKey || 'SQL 变更工单' }}</div>
              <div class="s-desc">{{ t.dbName || '默认库' }} · 申请人 {{ t.applicantName || '-' }}</div>
            </div>
            <el-tag size="small" type="warning" effect="plain">{{ t.status }}</el-tag>
          </div>
        </template>

        <template v-if="globalSearchResults.instances.length > 0">
          <div class="palette-group-title">数据库实例 ({{ globalSearchResults.instances.length }})</div>
          <div
            v-for="inst in globalSearchResults.instances"
            :key="`i-${inst.id}`"
            class="search-result-item"
            @click="handleQuickNavigateQuery('/data-query', { instanceId: String(inst.id), ...(inst.databaseName ? { db: inst.databaseName } : {}) })"
          >
            <div class="s-meta">
              <div class="s-title">{{ inst.name }}</div>
              <div class="s-desc">{{ inst.dbType || 'mysql' }} · {{ inst.databaseName || '默认库' }} {{ inst.resourceGroup ? `· ${inst.resourceGroup}` : '' }}</div>
            </div>
            <el-tag size="small" :type="inst.env === 'PROD' ? 'danger' : 'info'" effect="plain">{{ inst.env || 'PROD' }}</el-tag>
          </div>
        </template>

        <template v-if="globalSearchResults.tables.length > 0">
          <div class="palette-group-title">常用库表 ({{ globalSearchResults.tables.length }})</div>
          <div
            v-for="tbl in globalSearchResults.tables"
            :key="`tbl-${tbl.instanceId}-${tbl.dbName}-${tbl.tableName}`"
            class="search-result-item"
            @click="handleQuickNavigateQuery('/data-query', { instanceId: String(tbl.instanceId), db: tbl.dbName || '', table: tbl.tableName })"
          >
            <div class="s-meta">
              <div class="s-title">{{ tbl.tableName }}</div>
              <div class="s-desc">{{ tbl.instanceName }} / {{ tbl.dbName || '-' }}</div>
            </div>
            <el-tag size="small" type="success" effect="plain">直达查询</el-tag>
          </div>
        </template>

        <template v-if="globalSearchResults.savedQueries.length > 0">
          <div class="palette-group-title">我的收藏 SQL ({{ globalSearchResults.savedQueries.length }})</div>
          <div
            v-for="sq in globalSearchResults.savedQueries"
            :key="`sq-${sq.id}`"
            class="search-result-item"
            @click="handleQuickNavigateQuery('/data-query', { ...(sq.instanceId ? { instanceId: String(sq.instanceId) } : {}), ...(sq.dbName ? { db: sq.dbName } : {}), savedId: String(sq.id) })"
          >
            <div class="s-meta">
              <div class="s-title">{{ sq.title }}</div>
              <div class="s-desc">{{ sq.sqlPreview }}</div>
            </div>
            <el-tag size="small" type="primary" effect="plain">收藏脚本</el-tag>
          </div>
        </template>

        <template v-if="filteredQuickNavItems.length > 0">
          <div class="palette-group-title">功能页面 ({{ filteredQuickNavItems.length }})</div>
          <div
            v-for="item in filteredQuickNavItems"
            :key="item.path"
            class="search-result-item"
            @click="handleQuickNavigate(item.path)"
          >
            <div class="s-meta">
              <div class="s-title">{{ item.name }}</div>
              <div class="s-desc">{{ item.desc }}</div>
            </div>
            <el-tag size="small" type="info" effect="plain">{{ item.category }}</el-tag>
          </div>
        </template>

        <el-empty v-if="totalCommandPaletteHits === 0 && !globalSearchLoading" description="未找到匹配的工单、实例、库表或页面" :image-size="60" />
      </div>
    </el-dialog>

    <HarmonyComplianceDialog v-model="complianceVisible" initial-tab="privacy" />

    <!-- P4: 全局高危操作二次身份核验弹窗（捕获全站任意接口 A0428 自动验证并重放） -->
    <StepUpMfaDialog
      v-model="globalStepUpVisible"
      :action-code="globalStepUpReq.actionCode"
      :action-label="globalStepUpReq.actionLabel"
      :target-ref="globalStepUpReq.targetRef"
      @verified="handleGlobalStepUpVerified"
    />

    <!-- 统一登录态意见反馈与官方回复弹窗 -->
    <el-dialog v-model="feedbackVisible" title="意见反馈与官方回复 · 稳骥 PacerSQL" width="580px" align-center>
      <el-tabs v-model="feedbackTab" @tab-change="(n: any) => n === 'mine' && fetchMyFeedbacks()">
        <el-tab-pane label="提交反馈" name="submit">
          <el-form label-width="82px" size="default">
            <el-form-item label="反馈类型">
              <el-radio-group v-model="fbForm.category">
                <el-radio-button value="feature">功能建议</el-radio-button>
                <el-radio-button value="bug">故障 / Bug</el-radio-button>
                <el-radio-button value="ux">交互体验</el-radio-button>
                <el-radio-button value="other">其他</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="满意度">
              <el-rate v-model="fbForm.rating" />
            </el-form-item>
            <el-form-item label="标题">
              <el-input v-model="fbForm.title" maxlength="120" placeholder="简短标题（选填）" />
            </el-form-item>
            <el-form-item label="详细说明" required>
              <el-input
                v-model="fbForm.content"
                type="textarea"
                :rows="4"
                maxlength="2000"
                show-word-limit
                placeholder="请描述遇到的问题、工单场景或改进建议（至少 4 个字）..."
              />
            </el-form-item>
            <el-form-item label="联系方式">
              <el-input v-model="fbForm.contact" maxlength="120" placeholder="邮箱或手机号（选填）" />
            </el-form-item>
          </el-form>
          <div style="display:flex;justify-content:flex-end;gap:8px;">
            <el-button @click="feedbackVisible = false">取消</el-button>
            <el-button type="primary" :loading="fbSubmitting" @click="submitFeedbackNow">提交反馈</el-button>
          </div>
        </el-tab-pane>
        <el-tab-pane :label="feedbackUnread > 0 ? `我的反馈 (${feedbackUnread})` : '我的反馈'" name="mine">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;">
            <span style="font-size:12px;color:#64748b;">共 {{ myFeedbacks.length }} 条记录</span>
            <div style="display:flex;gap:8px;">
              <el-button v-if="feedbackUnread > 0" size="small" type="primary" plain @click="markAllFeedbacksRead">全部已读</el-button>
              <el-button size="small" :loading="fbLoadingList" @click="fetchMyFeedbacks">刷新</el-button>
            </div>
          </div>
          <el-empty v-if="myFeedbacks.length === 0" description="暂无反馈记录" :image-size="60" />
          <div v-else style="display:flex;flex-direction:column;gap:10px;max-height:340px;overflow-y:auto;">
            <div v-for="item in myFeedbacks" :key="item.id" style="padding:10px 12px;border:1px solid #e2e8f0;border-radius:8px;">
              <div style="display:flex;justify-content:space-between;font-size:12px;color:#64748b;">
                <span>{{ item.ticket_no }} · {{ item.created_at }}</span>
                <el-tag size="small" :type="item.admin_reply ? 'success' : 'info'">{{ item.status }}</el-tag>
              </div>
              <div v-if="item.title" style="font-weight:600;margin-top:4px;">{{ item.title }}</div>
              <div style="margin-top:4px;white-space:pre-wrap;font-size:13px;">{{ item.content }}</div>
              <div v-if="item.admin_reply" style="margin-top:8px;padding:8px 10px;border-radius:6px;background:#eff6ff;border:1px solid #bfdbfe;">
                <div style="font-size:12px;font-weight:600;color:#1d4ed8;">
                  官方回复 <span v-if="!item.user_read">· NEW</span> · {{ item.replied_at }}
                </div>
                <div style="margin-top:4px;white-space:pre-wrap;font-size:13px;">{{ item.admin_reply }}</div>
              </div>
            </div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-dialog>

    <!-- 个人信息保护法自助注销账号弹窗 -->
    <el-dialog v-model="deleteAccVisible" title="永久注销账号（不可撤销）" width="440px" align-center>
      <p style="font-size:13px;color:#dc2626;line-height:1.6;margin:0 0 12px;">
        注销后将立即失效全部登录凭证并停用账号，且无法自行恢复。请输入当前登录密码确认操作。
      </p>
      <el-input v-model="deleteAccPassword" type="password" show-password placeholder="请输入当前登录密码" />
      <template #footer>
        <el-button @click="deleteAccVisible = false">取消</el-button>
        <el-button type="danger" :loading="deleteAccBusy" @click="confirmDeleteAccount">确认永久注销</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted, onUnmounted } from 'vue'
import { ElMessage, ElNotification } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { setAppLocale, SUPPORTED_LOCALES, getLocaleNativeName } from '../i18n'
import { useRouter, useRoute } from 'vue-router'
import { useUserStore } from '../store/user'
import request from '../utils/request'
import { useRealtimeSse } from '../composables/useRealtimeSse'
import HarmonyComplianceDialog from '../components/HarmonyComplianceDialog.vue'
import StepUpMfaDialog from '../components/StepUpMfaDialog.vue'
import {
  registerGlobalStepUpHandler,
  unregisterGlobalStepUpHandler,
  type StepUpRequestPayload
} from '../utils/stepUpBus'
import { isHarmonyRuntime } from '../utils/harmony'
import { brandingState, loadPublicConfig } from '../utils/branding'
import {
  ArrowDown,
  Odometer,
  Document,
  Tickets,
  EditPen,
  MagicStick,
  Search,
  Coin,
  List,
  DataLine,
  FolderOpened,
  User,
  Setting,
  Monitor,
  UserFilled,
  Suitcase,
  Lock,
  Operation,
  Share,
  Key,
  Brush,
  Hide,
  Bell,
  Refresh,
  SwitchButton,
  DataAnalysis,
  Cpu,
  Fold,
  Expand,
  Back,
  ChatDotRound,
  Warning,
  Switch,
  Download,
  CopyDocument,
  Timer,
  Clock,
  Grid
} from '@element-plus/icons-vue'

const router = useRouter()
const route = useRoute()
const { locale, t } = useI18n()
const handleChangeLocale = (next: string) => {
  const resolved = setAppLocale(next)
  ElMessage.success(`${t('header.langSwitched')}: ${getLocaleNativeName(resolved)}`)
}
const userStore = useUserStore()

const isCollapse = ref(false)
const inHarmony = computed(() => isHarmonyRuntime())
const complianceVisible = ref(false)
const globalStepUpVisible = ref(false)
const globalStepUpReq = reactive<StepUpRequestPayload>({
  actionCode: 'DANGEROUS_DDL',
  actionLabel: '高危操作二次身份核验',
  targetRef: ''
})
let globalStepUpResolve: ((token: string) => void) | null = null
let globalStepUpReject: ((err: Error) => void) | null = null

const handleGlobalStepUpVerified = (token: string) => {
  const resolve = globalStepUpResolve
  globalStepUpResolve = null
  globalStepUpReject = null
  globalStepUpVisible.value = false
  if (resolve) resolve(token)
}

watch(globalStepUpVisible, (visible) => {
  if (!visible && globalStepUpReject) {
    const reject = globalStepUpReject
    globalStepUpResolve = null
    globalStepUpReject = null
    reject(new Error('用户已取消二次身份核验'))
  }
})
const feedbackVisible = ref(false)
const feedbackTab = ref<'submit' | 'mine'>('submit')
const feedbackUnread = ref(0)
const fbSubmitting = ref(false)
const fbLoadingList = ref(false)
const myFeedbacks = ref<any[]>([])
const fbForm = reactive({
  category: 'feature',
  rating: 5,
  title: '',
  content: '',
  contact: ''
})
const deleteAccVisible = ref(false)
const deleteAccPassword = ref('')
const deleteAccBusy = ref(false)

const getFeedbackAuthHeaders = () => ({
  'Content-Type': 'application/json',
  Accept: 'application/json',
  Authorization: `Bearer ${userStore.token || localStorage.getItem('token') || ''}`
})

const fetchMyFeedbacks = async () => {
  if (!userStore.token) return
  fbLoadingList.value = true
  try {
    const resp = await fetch('/api/v1/inquiry/feedback/mine?app_key=pacer', {
      headers: getFeedbackAuthHeaders()
    })
    const j = await resp.json().catch(() => ({}))
    if (resp.ok && j.code === '00000' && j.data) {
      myFeedbacks.value = j.data.items || []
      feedbackUnread.value = j.data.unread_count || 0
    }
  } catch {
    // ignore transient error
  } finally {
    fbLoadingList.value = false
  }
}

const openFeedbackDialog = () => {
  if (!userStore.token) {
    ElMessage.warning('请先登录账号后再提交意见反馈')
    return
  }
  feedbackVisible.value = true
  void fetchMyFeedbacks()
}

const submitFeedbackNow = async () => {
  if (fbForm.content.trim().length < 4) {
    ElMessage.warning('反馈内容请至少填写 4 个字')
    return
  }
  fbSubmitting.value = true
  try {
    const resp = await fetch('/api/v1/inquiry/feedback/submit', {
      method: 'POST',
      headers: getFeedbackAuthHeaders(),
      body: JSON.stringify({
        app_key: 'pacer',
        app_name: '稳骥 PacerSQL',
        category: fbForm.category,
        rating: fbForm.rating,
        title: fbForm.title.trim(),
        content: fbForm.content.trim(),
        contact: fbForm.contact.trim(),
        channel: inHarmony.value ? 'harmonyos-pc' : 'web',
        diagnostics: { route: route.path, userAgent: navigator.userAgent.slice(0, 120) }
      })
    })
    const j = await resp.json().catch(() => ({}))
    if (!resp.ok || j.code !== '00000') {
      throw new Error(j.message || '提交反馈失败')
    }
    const no = j.data?.ticket_no || ''
    ElMessage.success(no ? `反馈已提交（工单号 ${no}）` : '反馈已提交，感谢您的建议')
    fbForm.title = ''
    fbForm.content = ''
    feedbackTab.value = 'mine'
    await fetchMyFeedbacks()
  } catch (err: any) {
    ElMessage.error(err?.message || '提交失败，请稍后重试')
  } finally {
    fbSubmitting.value = false
  }
}

const markAllFeedbacksRead = async () => {
  try {
    await fetch('/api/v1/inquiry/feedback/mark-read', {
      method: 'POST',
      headers: getFeedbackAuthHeaders(),
      body: JSON.stringify({ all: true })
    })
    myFeedbacks.value = myFeedbacks.value.map((it) => ({ ...it, user_read: true }))
    feedbackUnread.value = 0
    ElMessage.success('已全部标记为已读')
  } catch {
    // ignore
  }
}

const confirmDeleteAccount = async () => {
  if (!deleteAccPassword.value) {
    ElMessage.warning('请输入当前登录密码')
    return
  }
  deleteAccBusy.value = true
  try {
    await request.post('/v1/user/delete-account', {
      password: deleteAccPassword.value,
      confirm: 'DELETE'
    })
    ElMessage.success('账号已永久注销')
    deleteAccVisible.value = false
    deleteAccPassword.value = ''
    await handleLogout()
  } catch (err: any) {
    ElMessage.error(err?.message || '注销账号失败')
  } finally {
    deleteAccBusy.value = false
  }
}
const searchDialogVisible = ref(false)
const searchKeyword = ref('')
const searchInputRef = ref<{ focus: () => void } | null>(null)
const globalSearchLoading = ref(false)
const globalSearchResults = ref<{
  tickets: any[]
  instances: any[]
  tables: any[]
  savedQueries: any[]
}>({ tickets: [], instances: [], tables: [], savedQueries: [] })
let globalSearchTimer: ReturnType<typeof setTimeout> | null = null
let globalSearchSeq = 0

const fetchGlobalSearch = async (kw: string) => {
  if (!userStore.token) return
  const seq = ++globalSearchSeq
  globalSearchLoading.value = true
  try {
    const res: any = await request.get('/v1/search/global', {
      params: { q: kw },
      // @ts-expect-error custom silent flag
      silentError: true
    })
    if (seq !== globalSearchSeq) return
    const d = res?.data || {}
    globalSearchResults.value = {
      tickets: Array.isArray(d.tickets) ? d.tickets : [],
      instances: Array.isArray(d.instances) ? d.instances : [],
      tables: Array.isArray(d.tables) ? d.tables : [],
      savedQueries: Array.isArray(d.savedQueries) ? d.savedQueries : []
    }
  } catch {
    if (seq === globalSearchSeq) {
      globalSearchResults.value = { tickets: [], instances: [], tables: [], savedQueries: [] }
    }
  } finally {
    if (seq === globalSearchSeq) {
      globalSearchLoading.value = false
    }
  }
}

watch(searchKeyword, (val) => {
  if (!searchDialogVisible.value) return
  if (globalSearchTimer) clearTimeout(globalSearchTimer)
  globalSearchTimer = setTimeout(() => {
    void fetchGlobalSearch(val.trim())
  }, 220)
})

const hasAnyPermission = (paths: string[]) => {
  if (userStore.isAdmin) return true
  return paths.some(p => userStore.hasPermission(p))
}

const formatRoleNameZh = (role: string) => {
  if (!role) return '研发工程师'
  const r = role.toUpperCase().trim()
  if (r === 'ADMIN' || r === 'ROLE_ADMIN' || r.includes('ADMIN')) return '系统管理员'
  if (r === 'DBA' || r === 'ROLE_DBA' || r.includes('DBA')) return '核心 DBA'
  if (r === 'DEV_LEAD' || r === 'LEAD' || r.includes('LEAD')) return '开发组长'
  if (r === 'AUDITOR' || r === 'SECURITY_AUDITOR' || r.includes('AUDIT')) return '合规审计员'
  if (r === 'OPS' || r === 'ROLE_OPS' || r.includes('OPS')) return '运维工程师'
  if (r === 'DEV' || r === 'DEVELOPER' || r === 'ROLE_DEV') return '研发工程师'
  return role
}

const pendingApprovals = ref<any[]>([])
let pollTimer: number | null = null

const activeMenu = computed(() => {
  const path = route.path
  if (path.startsWith('/instance/edit') || path === '/instance/create') {
    return '/instance-list'
  }
  return path
})

const userRealName = computed(() => userStore.realName || '管理员')

// 面包屑标题映射
const routeTitleMap: Record<string, { module: string; page: string }> = {
  '/workbench': { module: '概览', page: '个人工作台' },
  '/dashboard': { module: '概览', page: '平台总览' },
  '/ticket-list': { module: '工单中心', page: '工单列表' },
  '/ticket-create': { module: '工单中心', page: '新建工单' },
  '/ai-sql-review': { module: '工单中心', page: 'AI 智能审核' },
  '/sql-audit-rules': { module: '工单中心', page: 'SQL 审核规则库' },
  '/data-query': { module: '数据操作与安全', page: '数据查询控制台' },
  '/sql-notebook': { module: '数据操作与安全', page: 'SQL 笔记本与运营卡片' },
  '/query-access': { module: '数据操作与安全', page: '查询权限申请' },
  '/data-export': { module: '数据操作与安全', page: '异步数据导出' },
  '/data-archiving': { module: '数据操作与安全', page: '冷热数据归档' },
  '/data-masking': { module: '数据操作与安全', page: '动态脱敏配置' },
  '/enterprise-ops': { module: '数据操作与安全', page: '企业运维与安全总控' },
  '/data-service-hub': { module: '数据操作与安全', page: '数据服务与血缘中心' },
  '/omni-flagship-hub': { module: '数据操作与安全', page: '全栈分片与治理旗舰中心' },
  '/zenith-gov-hub': { module: '数据操作与安全', page: '智能治理与安全策略中心' },
  '/audit-dashboard': { module: '数据操作与安全', page: 'SQL 审计大盘' },
  '/instance-list': { module: '实例与资源管理', page: '实例列表' },
  '/resource-group-list': { module: '实例与资源管理', page: '业务资源组' },
  '/instance-databases': { module: '实例与资源管理', page: '数据库管理' },
  '/instance-accounts': { module: '实例与资源管理', page: '账号权限管理' },
  '/instance-sessions': { module: '实例与资源管理', page: '会话监控与强杀' },
  '/instance-params': { module: '实例与资源管理', page: '全局参数查看' },
  '/schema-compare': { module: '实例与资源管理', page: '表结构对比' },
  '/instance-config': { module: '实例与资源管理', page: '安全参数策略' },
  '/user-list': { module: '用户与权限', page: '用户管理' },
  '/role-list': { module: '用户与权限', page: '角色与权限' },
  '/workflow-designer': { module: '系统与配置', page: '流程设计与模板' },
  '/time-windows': { module: '系统与配置', page: '变更时间窗口与封网' },
  '/compliance-center': { module: '系统与配置', page: '企业合规与治理中心' },
  '/ai-config': { module: '系统与配置', page: 'AI 模型配置' },
  '/notification-config': { module: '系统与配置', page: '消息通知与告警配置' },
  '/license': { module: '系统与配置', page: '授权管理' },
  '/settings': { module: '系统与配置', page: '自定义主题与水印' },
  '/user-profile': { module: '个人中心', page: '个人设置' }
}

const currentModuleTitle = computed(() => {
  const item = routeTitleMap[route.path]
  return item ? item.module : ''
})

const currentPageTitle = computed(() => {
  const item = routeTitleMap[route.path]
  if (item) return item.page
  if (route.path.startsWith('/ticket/')) return '工单详情与审批'
  return route.name ? String(route.name) : '当前页面'
})

// 全局快捷搜索导航项
const quickNavItems = [
  { name: '个人工作台', desc: '在途工单、待审聚合、到期权限续期与常用库表', path: '/workbench', icon: '🏠', category: '概览' },
  { name: '平台总览 (Dashboard)', desc: '系统运行指标、工单趋势与拦截统计', path: '/dashboard', icon: '📊', category: '平台总览' },
  { name: '工单列表', desc: '检索历史变更、追踪审批进度', path: '/ticket-list', icon: '📋', category: '工单中心' },
  { name: '新建 SQL 工单', desc: '提交 DML/DDL 变更并执行 Dry-Run 预检', path: '/ticket-create', icon: '✍️', category: '工单中心' },
  { name: 'AI 智能审核', desc: '大模型 SQL 性能诊断、重写与风险审计', path: '/ai-sql-review', icon: '🤖', category: '工单中心' },
  { name: 'SQL 审核规则库', desc: '配置 36+ 条 DML/DDL/命名/性能拦截规则与自定义正则', path: '/sql-audit-rules', icon: '📏', category: '工单中心' },
  { name: '数据查询控制台', desc: '安全 Web SQL 查询与分页浏览', path: '/data-query', icon: '🔍', category: '数据与安全' },
  { name: 'SQL 笔记本与零 SQL 卡片', desc: '交互式多块 SQL 笔记本、运营零 SQL 操作卡片与定时脱敏报表订阅', path: '/sql-notebook', icon: '📓', category: '数据与安全' },
  { name: '查询权限申请', desc: '按库或表申请限时只读查询权限，审批后生效并到期自动收回', path: '/query-access', icon: '🔑', category: '数据与安全' },
  { name: '异步数据导出', desc: '超 1000 行大数据受控导出审批，自动脱敏并加防泄密水印', path: '/data-export', icon: '📥', category: '数据与安全' },
  { name: '冷热数据归档治理', desc: '按主键分批限流归档、活跃锁熔断保护、SHA-256 校验与冷数据安全清理', path: '/data-archiving', icon: '🧊', category: '数据与安全' },
  { name: '动态脱敏配置', desc: '手机号、身份证、银行卡等脱敏规则策略', path: '/data-masking', icon: '🛡️', category: '数据与安全' },
  { name: '企业运维与安全总控', desc: '时间点闪回回滚、全库敏感探测、分区生命周期、健康巡检主从拓扑血缘与异构迁移评估', path: '/enterprise-ops', icon: '🧭', category: '数据与安全' },
  { name: '数据服务与血缘中心', desc: '字段级数据血缘与爆炸半径、低代码脱敏 Data API、内核参数基线对比、SQL 质量断言与外键闭包子集导出', path: '/data-service-hub', icon: '🔗', category: '数据与安全' },
  { name: '全栈分片与治理旗舰中心', desc: '逻辑分片广播查询与金丝雀波次、ASH 会话等待时间轴、假想索引压测、PII 敏感列自动探查、数据字典导出、动态数据接口与事务 SQL 单测', path: '/omni-flagship-hub', icon: '🚀', category: '数据与安全' },
  { name: '智能治理与安全策略中心', desc: '执行计划退化与 Hint 基线固钉、主从拓扑与切换就绪度、JIT 零常设特权临时授权与会话回放、变更日历冲突热力图、SQL 审核 DSL 沙盒、PG 行级安全与回滚快照恢复', path: '/zenith-gov-hub', icon: '🛡️', category: '数据与安全' },
  { name: 'SQL 审计大盘', desc: '操作流水日志、合规看板与风险拦截', path: '/audit-dashboard', icon: '📈', category: '数据与安全' },
  { name: '实例列表', desc: '数据库实例注册、连通性探测', path: '/instance-list', icon: '🗄️', category: '实例与资源' },
  { name: '业务资源组', desc: '业务线与实例绑定划分、多组归属', path: '/resource-group-list', icon: '💼', category: '实例与资源' },
  { name: '会话管理 (Kill Session)', desc: '活跃连接监控、慢查询排查与会话强杀', path: '/instance-sessions', icon: '⚡', category: '实例与资源' },
  { name: '数据库管理 (Schema)', desc: '库清单、字符集与数据空间容量', path: '/instance-databases', icon: '📁', category: '实例与资源' },
  { name: '账号管理 (Accounts)', desc: '原生数据库账号与权限配置', path: '/instance-accounts', icon: '👤', category: '实例与资源' },
  { name: '全局参数查看 (Variables)', desc: 'MySQL 系统全局参数与平台策略', path: '/instance-params', icon: '⚙️', category: '实例与资源' },
  { name: '表结构对比与同步', desc: '两个库的表、字段、索引差异与同步 DDL', path: '/schema-compare', icon: '🔁', category: '实例与资源' },
  { name: '流程设计与模板 (BPMN)', desc: '可视化工作流拓扑编排与模板绑定', path: '/workflow-designer', icon: '🔀', category: '系统配置' },
  { name: '企业合规与治理中心', desc: '三员分立互斥、高危二次核验、敏感行配额、SCIM 联动、密钥轮换与审计外发', path: '/compliance-center', icon: '🛡️', category: '系统配置' },
  { name: 'AI 模型配置', desc: 'DeepSeek、Qwen、OpenAI、Ollama 接入配置与连通自检', path: '/ai-config', icon: '🧠', category: '系统配置' },
  { name: '消息通知与告警配置', desc: '企业微信工作消息、阿里钉钉机器人、电话语音外呼与频次策略', path: '/notification-config', icon: '🔔', category: '系统配置' },
  { name: '用户管理', desc: '系统人员账号维护与组织分配', path: '/user-list', icon: '👥', category: '用户与权限' },
  { name: '角色权限', desc: '系统角色定义与页签权限矩阵', path: '/role-list', icon: '🔐', category: '用户与权限' },
  { name: '自定义主题与水印', desc: '系统外观风格、主色调与防泄密水印', path: '/settings', icon: '🎨', category: '系统配置' },
  { name: '安全参数策略', desc: '实例级执行策略与安全阈值', path: '/instance-config', icon: '', category: '实例与资源' },
  { name: '授权管理', desc: '查看版本、配额并导入授权码', path: '/license', icon: '', category: '系统配置' },
  { name: '个人中心', desc: '个人资料、联系方式与修改密码', path: '/user-profile', icon: '', category: '个人' }
]

const userAccessibleQuickNavItems = computed(() => {
  return quickNavItems.filter(item =>
    item.path === '/workbench' ||
    item.path === '/user-profile' ||
    userStore.isAdmin ||
    userStore.hasPermission(item.path) ||
    (item.path === '/data-archiving' && userStore.hasPermission('/data-export')) ||
    (item.path === '/sql-notebook' && userStore.hasPermission('/data-query')) ||
    (item.path === '/enterprise-ops' && (userStore.hasPermission('/schema-compare') || userStore.hasPermission('/data-masking'))) ||
    (item.path === '/data-service-hub' && (userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking') || userStore.hasPermission('/schema-compare'))) ||
    (item.path === '/omni-flagship-hub' && (userStore.hasPermission('/data-service-hub') || userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking') || userStore.hasPermission('/schema-compare'))) ||
    (item.path === '/zenith-gov-hub' && (userStore.hasPermission('/omni-flagship-hub') || userStore.hasPermission('/data-service-hub') || userStore.hasPermission('/enterprise-ops') || userStore.hasPermission('/data-masking') || userStore.hasPermission('/schema-compare')))
  )
})

const filteredQuickNavItems = computed(() => {
  const baseList = userAccessibleQuickNavItems.value
  if (!searchKeyword.value.trim()) return baseList
  const q = searchKeyword.value.trim().toLowerCase()
  return baseList.filter(item => 
    item.name.toLowerCase().includes(q) || 
    item.desc.toLowerCase().includes(q) ||
    item.category.toLowerCase().includes(q)
  )
})

const totalCommandPaletteHits = computed(() =>
  globalSearchResults.value.tickets.length +
  globalSearchResults.value.instances.length +
  globalSearchResults.value.tables.length +
  globalSearchResults.value.savedQueries.length +
  filteredQuickNavItems.value.length
)

const handleOpenSearchDialog = () => {
  searchKeyword.value = ''
  searchDialogVisible.value = true
  void fetchGlobalSearch('')
}

const handleQuickNavigateQuery = (path: string, query: Record<string, string>) => {
  searchDialogVisible.value = false
  router.push({ path, query })
}

const handleQuickNavigateFirst = () => {
  const r = globalSearchResults.value
  if (searchKeyword.value.trim()) {
    if (r.tickets.length > 0) {
      handleQuickNavigate(`/ticket/${r.tickets[0].id}`)
      return
    }
    if (r.instances.length > 0) {
      const inst = r.instances[0]
      handleQuickNavigateQuery('/data-query', { instanceId: String(inst.id), ...(inst.databaseName ? { db: inst.databaseName } : {}) })
      return
    }
    if (r.tables.length > 0) {
      const tbl = r.tables[0]
      handleQuickNavigateQuery('/data-query', { instanceId: String(tbl.instanceId), db: tbl.dbName || '', table: tbl.tableName })
      return
    }
    if (r.savedQueries.length > 0) {
      const sq = r.savedQueries[0]
      handleQuickNavigateQuery('/data-query', { ...(sq.instanceId ? { instanceId: String(sq.instanceId) } : {}), ...(sq.dbName ? { db: sq.dbName } : {}), savedId: String(sq.id) })
      return
    }
  }
  const first = filteredQuickNavItems.value[0]
  if (first) handleQuickNavigate(first.path)
}

const shortcutLabel = /Mac|iPhone|iPad/i.test(navigator.platform || navigator.userAgent) ? '⌘K' : 'Ctrl K'

// 侧栏只展开当前页面所在的分组，菜单不再一眼望不到头
const menuGroups: Record<string, string[]> = {
  '/tickets': ['/ticket-list', '/ticket-create', '/ai-sql-review', '/ticket/'],
  '/data': ['/data-query', '/sql-notebook', '/query-access', '/data-export', '/data-archiving', '/data-masking', '/enterprise-ops', '/data-service-hub', '/omni-flagship-hub', '/zenith-gov-hub', '/audit-dashboard'],
  '/instances': ['/instance-list', '/resource-group-list', '/instance-databases', '/instance-accounts', '/instance-sessions', '/instance-params', '/instance-config', '/schema-compare', '/instance/'],
  '/perms': ['/user-list', '/role-list'],
  '/system': ['/workflow-designer', '/time-windows', '/compliance-center', '/ai-config', '/notification-config', '/license', '/settings']
}
const defaultOpenGroups = computed(() => {
  const path = route.path
  const hit = Object.keys(menuGroups).find(key => menuGroups[key].some(p => (p.endsWith('/') ? path.startsWith(p) : path === p)))
  return hit ? [hit] : ['/tickets']
})

const handleQuickNavigate = (path: string) => {
  searchDialogVisible.value = false
  router.push(path)
}

const handleKeyDown = (e: KeyboardEvent) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    if (!searchDialogVisible.value) {
      handleOpenSearchDialog()
    } else {
      searchDialogVisible.value = false
    }
  }
}

let pendingApprovalsInFlight = false

const fetchPendingApprovals = async () => {
  if (!userStore.token) return
  if (typeof document !== 'undefined' && document.hidden) return
  if (pendingApprovalsInFlight) return
  pendingApprovalsInFlight = true
  try {
    const res: any = await request.get('/v1/ticket/pending-approvals', {
      // @ts-expect-error custom flag supported by request interceptor
      silentError: true
    })
    pendingApprovals.value = Array.isArray(res.data) ? res.data : []
  } catch {
    // ignore background polling errors
  } finally {
    pendingApprovalsInFlight = false
  }
}

const approvalSse = useRealtimeSse({
  url: '/pacer/api/v1/stream/events',
  getToken: () => userStore.token,
  autoStart: false,
  fallbackPollFn: fetchPendingApprovals,
  fallbackIntervalMs: 30000,
  onEvent: (evt) => {
    if (evt.event === 'pending-approvals') {
      void fetchPendingApprovals()
    } else if (evt.event === 'security-alert' && evt.data) {
      try {
        const parsed = JSON.parse(evt.data)
        ElNotification({
          title: parsed.title || '安全合规告警',
          message: parsed.detail || parsed.message || '检测到高优先级安全事件，请及时核查',
          type: 'warning',
          duration: 8000
        })
      } catch {
        // ignore non-json alert payload
      }
    }
  }
})

const startApprovalPolling = () => {
  if (!userStore.token) return
  if (isHarmonyRuntime()) {
    if (pollTimer !== null) return
    pollTimer = window.setInterval(fetchPendingApprovals, 20000)
    return
  }
  approvalSse.start()
}

const stopApprovalPolling = () => {
  approvalSse.stop()
  if (pollTimer !== null) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

const handleVisibilityChange = () => {
  if (typeof document === 'undefined') return
  if (document.hidden) {
    stopApprovalPolling()
  } else {
    void fetchPendingApprovals()
    startApprovalPolling()
  }
}

const handleResponsiveSidebar = () => {
  if (window.innerWidth < 1024 && !isCollapse.value) {
    isCollapse.value = true
  }
}

const handleGoToApproval = (ticketId: number | string) => {
  router.push(`/ticket/${ticketId}`)
}

const handleGoToAllTickets = () => {
  router.push({ path: '/ticket-list', query: { status: 'AUDITING' } })
}

const formatType = (type: string) => {
  const map: Record<string, string> = {
    SQL_AUDIT: 'SQL 变更审核',
    DML_CHANGE: 'DML 数据变更',
    DDL_CHANGE: 'DDL 结构变更',
    DATA_EXPORT: '敏感数据导出',
    PERMISSION: '权限申请',
    ACCOUNT: '账号申请',
    DB_TABLE: '库表申请',
    DATA_RECOVERY: '应急数据恢复',
    DATA_QUERY: '数据查询'
  }
  return map[type] || type || 'SQL 变更审核'
}

const formatTime = (timeStr: any) => {
  if (!timeStr) return ''
  const str = String(timeStr).trim()
  if (str.includes('-') && str.includes(':')) {
    return str
  }
  if (str.length >= 14 && (str.startsWith('2025') || str.startsWith('2026') || str.startsWith('2027'))) {
    const y = str.substring(0, 4)
    const m = str.substring(4, 6)
    const d = str.substring(6, 8)
    const h = str.substring(8, 10)
    const mi = str.substring(10, 12)
    const s = str.substring(12, 14)
    return `${y}-${m}-${d} ${h}:${mi}:${s}`
  }
  const num = Number(str)
  if (num && num > 1000000000000) {
    const d = new Date(num)
    const year = d.getFullYear()
    const month = String(d.getMonth() + 1).padStart(2, '0')
    const day = String(d.getDate()).padStart(2, '0')
    const hours = String(d.getHours()).padStart(2, '0')
    const minutes = String(d.getMinutes()).padStart(2, '0')
    const seconds = String(d.getSeconds()).padStart(2, '0')
    return `${year}-${month}-${day} ${hours}:${minutes}:${seconds}`
  }
  return str
}

const handleLogout = async () => {
  try {
    await request.post('/v1/auth/logout', {})
  } catch {
    // 忽略网络异常，确保本地会话必定清除
  }
  userStore.logout()
  router.push('/login')
}

const handleUserCommand = (cmd: string) => {
  if (cmd === 'profile') {
    router.push('/user-profile')
  } else if (cmd === 'ai-config') {
    router.push('/ai-config')
  } else if (cmd === 'notification-config') {
    router.push('/notification-config')
  } else if (cmd === 'settings') {
    router.push('/settings')
  } else if (cmd === 'local-workbench') {
    router.push('/local-workbench')
  } else if (cmd === 'feedback') {
    openFeedbackDialog()
  } else if (cmd === 'privacy') {
    complianceVisible.value = true
  } else if (cmd === 'delete-account') {
    if (!brandingState.allowSelfDeleteAccount) {
      ElMessage.warning('当前企业安全策略已禁用员工自助永久销户，请联系管理员处理')
      return
    }
    deleteAccPassword.value = ''
    deleteAccVisible.value = true
  } else if (cmd === 'logout') {
    handleLogout()
  }
}

onMounted(async () => {
  await loadPublicConfig()
  userStore.fetchUserInfo()
  handleResponsiveSidebar()
  fetchPendingApprovals()
  if (!brandingState.airGappedMode) {
    void fetchMyFeedbacks()
  }
  if (typeof document === 'undefined' || !document.hidden) {
    startApprovalPolling()
  }
  registerGlobalStepUpHandler((payload) => {
    return new Promise<string>((resolve, reject) => {
      globalStepUpReq.actionCode = payload.actionCode
      globalStepUpReq.actionLabel = payload.actionLabel
      globalStepUpReq.targetRef = payload.targetRef || ''
      globalStepUpResolve = resolve
      globalStepUpReject = reject
      globalStepUpVisible.value = true
    })
  })
  document.addEventListener('visibilitychange', handleVisibilityChange)
  window.addEventListener('keydown', handleKeyDown)
  window.addEventListener('resize', handleResponsiveSidebar)
})

onUnmounted(() => {
  unregisterGlobalStepUpHandler()
  if (globalStepUpReject) {
    globalStepUpReject(new Error('页面已卸载，二次身份核验中止'))
    globalStepUpResolve = null
    globalStepUpReject = null
  }
  stopApprovalPolling()
  if (globalSearchTimer) {
    clearTimeout(globalSearchTimer)
    globalSearchTimer = null
  }
  document.removeEventListener('visibilitychange', handleVisibilityChange)
  window.removeEventListener('keydown', handleKeyDown)
  window.removeEventListener('resize', handleResponsiveSidebar)
})
</script>

<style scoped>
/* ============ 框架：侧栏 + 顶栏 + 内容区（极简） ============ */
.layout-container {
  height: 100vh;
  width: 100%;
  overflow: hidden;
  background: var(--c-bg);
}

/* ---- 侧栏 ---- */
.layout-aside {
  height: 100vh;
  display: flex;
  flex-direction: column;
  background: var(--c-surface);
  border-right: 1px solid var(--c-border);
  transition: width 0.2s ease;
  overflow: hidden;
}
.brand-header {
  height: 56px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 18px;
  cursor: pointer;
}
.is-sidebar-collapsed .brand-header { justify-content: center; padding: 0; }
.brand-logo-icon {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 7px;
  background: var(--c-text);
  color: var(--c-surface);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  font-weight: 700;
  line-height: 1;
}
.brand-text-wrap { min-width: 0; }
.brand-title {
  font-size: 15px;
  font-weight: 650;
  color: var(--c-text);
  letter-spacing: -0.01em;
  white-space: nowrap;
}

.aside-menu-scrollbar { flex: 1; min-height: 0; }
.el-menu-vertical {
  --el-menu-bg-color: transparent;
  --el-menu-hover-bg-color: var(--c-subtle);
  --el-menu-text-color: var(--c-text-2);
  --el-menu-active-color: var(--c-text);
  --el-menu-item-height: 36px;
  --el-menu-sub-item-height: 34px;
  --el-menu-base-level-padding: 18px;
  --el-menu-level-padding: 14px;
  border-right: none;
  padding: 4px 10px 16px;
}
.el-menu-vertical:not(.el-menu--collapse) { width: 100%; }
:deep(.el-menu-item),
:deep(.el-sub-menu__title) {
  border-radius: var(--radius-sm);
  font-size: 13.5px;
  margin-bottom: 1px;
}
:deep(.el-sub-menu__title) {
  font-weight: 500;
  color: var(--c-text-2);
}
:deep(.el-sub-menu__title:hover),
:deep(.el-menu-item:hover) { background: var(--c-subtle); }
:deep(.el-sub-menu .el-menu) { background: transparent; }
:deep(.el-sub-menu .el-menu-item) {
  padding-left: 42px !important;
  color: var(--c-text-3);
}
:deep(.el-menu-item.is-active) {
  background: var(--c-subtle);
  color: var(--c-text);
  font-weight: 600;
}
:deep(.el-menu-item .el-icon),
:deep(.el-sub-menu__title .el-icon) {
  color: var(--c-text-4);
  font-size: 16px;
}
:deep(.el-menu-item.is-active .el-icon) { color: var(--c-accent); }
:deep(.el-sub-menu .el-menu-item .el-icon) { display: none; }
:deep(.el-menu--collapse .el-sub-menu .el-menu-item .el-icon) { display: inline-flex; }
.menu-icon { margin-right: 10px; }
.menu-badge {
  margin-left: auto;
  height: 18px;
  min-width: 18px;
  padding: 0 5px;
  border-radius: 9px;
  font-size: 11px;
  line-height: 18px;
  background: var(--c-danger);
  color: #fff;
  border: none;
}

.aside-footer {
  height: 44px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 22px;
  border-top: 1px solid var(--c-border);
  color: var(--c-text-3);
  font-size: 13px;
  cursor: pointer;
}
.is-sidebar-collapsed .aside-footer { justify-content: center; padding: 0; }
.aside-footer:hover { color: var(--c-text); }
.collapse-icon { font-size: 16px; }

/* ---- 顶栏 ---- */
.inner-container {
  height: 100vh;
  min-width: 0;
  flex-direction: column;
  overflow: hidden;
}
.layout-header {
  height: 56px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 0 24px;
  background: var(--c-surface);
  border-bottom: 1px solid var(--c-border);
}
.header-left {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
}
.portal-return-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 13px;
  color: var(--c-text-3);
  text-decoration: none;
  white-space: nowrap;
}
.portal-return-link:hover { color: var(--c-text); }
.header-split {
  width: 1px;
  height: 16px;
  background: var(--c-border);
}
.layout-breadcrumb { font-size: 13px; white-space: nowrap; }
:deep(.layout-breadcrumb .el-breadcrumb__inner) { color: var(--c-text-3); font-weight: 400; }
:deep(.layout-breadcrumb .el-breadcrumb__separator) { color: var(--c-text-4); margin: 0 8px; }
.active-crumb { color: var(--c-text); font-weight: 600; }

.header-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.quick-search-trigger {
  height: 32px;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 8px 0 10px;
  min-width: 200px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  color: var(--c-text-4);
  font-size: 13px;
  cursor: pointer;
}
.quick-search-trigger:hover { border-color: var(--c-border-strong); color: var(--c-text-3); }
.shortcut-key {
  margin-left: auto;
  font-size: 11px;
  padding: 1px 5px;
  border-radius: 4px;
  border: 1px solid var(--c-border);
  color: var(--c-text-3);
  background: var(--c-muted-bg);
}
.header-tool-btn { display: flex; align-items: center; }
.bell-btn {
  width: 32px;
  height: 32px;
  border: none;
  background: transparent;
  color: var(--c-text-3);
}
.bell-btn:hover { background: var(--c-subtle); color: var(--c-text); }
:deep(.el-badge__content) { border: none; height: 16px; line-height: 16px; padding: 0 5px; font-size: 11px; }
.header-divider {
  width: 1px;
  height: 18px;
  background: var(--c-border);
  margin: 0 4px;
}
.user-profile-badge {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 6px 3px 3px;
  border-radius: var(--radius-sm);
  cursor: pointer;
}
.user-profile-badge:hover { background: var(--c-subtle); }
.avatar-box { position: relative; display: flex; }
.custom-avatar {
  --el-avatar-size: 28px;
  background: var(--c-subtle);
  color: var(--c-text);
  font-weight: 600;
  font-size: 13px;
}
.status-dot { display: none; }
.user-text-info {
  display: flex;
  flex-direction: column;
  line-height: 1.25;
}
.user-name { font-size: 13px; font-weight: 600; color: var(--c-text); }
.role-pill { font-size: 11.5px; color: var(--c-text-3); }
.arrow-icon { color: var(--c-text-4); font-size: 12px; }

.custom-dropdown-menu { min-width: 200px; }
.user-dropdown-header {
  padding: 10px 16px 8px;
  border-bottom: 1px solid var(--c-border);
  margin-bottom: 4px;
}
.u-name { font-size: 14px; font-weight: 600; color: var(--c-text); }
.u-role { font-size: 12px; color: var(--c-text-3); margin-top: 2px; }
.logout-item { color: var(--c-danger); }

/* ---- 内容区 ---- */
.layout-main {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 24px 28px 40px;
  background: var(--c-bg);
}
.fade-transform-enter-active,
.fade-transform-leave-active { transition: opacity 0.15s ease; }
.fade-transform-enter-from,
.fade-transform-leave-to { opacity: 0; }

/* ---- 待办审批弹出层 ---- */
.notification-card { margin: -4px; }
.n-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 4px 10px;
  border-bottom: 1px solid var(--c-border);
}
.n-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
  color: var(--c-text);
}
.n-count {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-danger);
}
.n-body { max-height: 380px; overflow-y: auto; }
.n-item {
  padding: 12px 4px;
  border-bottom: 1px solid var(--c-border);
  cursor: pointer;
}
.n-item:last-child { border-bottom: none; }
.n-item:hover { background: var(--c-muted-bg); }
.n-item-top {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}
.n-item-type { color: var(--c-text-3); }
.n-item-id {
  font-weight: 600;
  color: var(--c-text);
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.n-item-node { flex-shrink: 0; }
.n-item-meta,
.n-item-desc,
.n-item-footer {
  font-size: 12.5px;
  color: var(--c-text-3);
  margin-top: 4px;
}
.n-item-meta b { color: var(--c-text-2); font-weight: 500; }
.n-item-desc {
  color: var(--c-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.n-item-footer { display: flex; justify-content: space-between; }
.n-footer { padding-top: 10px; border-top: 1px solid var(--c-border); }

/* ---- 跳转搜索 ---- */
.quick-search-dialog :deep(.el-dialog__header) { padding-bottom: 8px; }
.quick-search-dialog :deep(.el-dialog__body) { padding-top: 4px; }
.search-dialog-input { margin-bottom: 8px; }
.search-results-list {
  max-height: 440px;
  overflow-y: auto;
  margin: 0 -8px;
}
.palette-group-title {
  padding: 8px 10px 4px;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: var(--c-text-3);
  text-transform: uppercase;
}
.search-result-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 9px 10px;
  border-radius: var(--radius-sm);
  cursor: pointer;
}
.search-result-item:hover,
.search-result-item:first-child { background: var(--c-subtle); }
.search-results-list:hover .search-result-item:first-child:not(:hover) { background: transparent; }
.s-meta { flex: 1; min-width: 0; }
.s-title { font-size: 14px; font-weight: 500; color: var(--c-text); }
.s-desc {
  font-size: 12.5px;
  color: var(--c-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

@media (max-width: 1100px) {
  .quick-search-trigger { min-width: 0; }
  .quick-search-trigger > span { display: none; }
  .user-text-info { display: none; }
}
@media (max-width: 760px) {
  .layout-header { padding: 0 12px; }
  .layout-main { padding: 16px 12px 32px; }
  .layout-breadcrumb, .header-split { display: none; }
}
</style>
