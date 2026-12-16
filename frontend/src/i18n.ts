import { createI18n } from 'vue-i18n'

export const messages = {
  zh: {
    menu: {
      dashboard: '平台总览',
      tickets: '工单中心',
      ticketList: '工单列表',
      ticketCreate: '新建工单',
      batchRelease: '多库批量发布',
      aiSqlReview: 'AI 智能审核',
      sqlAuditRules: 'SQL 审核规则库',
      dataSecurity: '数据操作与安全',
      dataQuery: '数据查询控制台',
      queryAccess: '查询权限申请',
      dataExport: '异步数据导出',
      dataMasking: '动态脱敏配置',
      auditDashboard: 'SQL 审计大盘',
      instances: '实例与资源管理',
      instanceList: '实例列表',
      resourceGroups: '业务资源组',
      instanceDatabases: '数据库管理',
      instanceAccounts: '账号权限管理',
      schemaCompare: '表结构对比',
      instanceSessions: '会话监控与强杀',
      slowQuery: '慢查询分析',
      instanceParams: '全局参数查看',
      instanceConfig: '安全参数策略',
      usersPerms: '用户与权限',
      userList: '用户管理',
      roleList: '角色与权限',
      system: '系统与配置',
      workflowDesigner: '流程设计与模板',
      timeWindows: '时间窗口与封网',
      aiConfig: 'AI 模型配置',
      notificationConfig: '消息通知与告警',
      license: '授权管理',
      settings: '自定义主题与水印'
    },
    header: {
      welcome: '欢迎您',
      logout: '退出登录',
      collapse: '收起',
      website: '官网',
      switchLang: '切换中英文'
    },
    dashboard: {
      newTicket: '新建工单',
      dataQuery: '数据查询',
      aiReview: 'AI 审核',
      refresh: '刷新数据'
    },
    onboarding: {
      title: '快速上手引导（首次使用清单）',
      subtitle: '完成以下 4 步核心配置，即可在 10 分钟内跑通团队数据库审核与发布闭环',
      dismiss: '不再提示',
      done: '已完成',
      go: '去配置',
      step1Title: '1. 添加首个数据库实例',
      step1Desc: '接入 MySQL / PG / Oracle / 国产信创或 NoSQL 实例',
      step2Title: '2. 配置业务资源组',
      step2Desc: '按项目或部门隔离审批权限与实例访问范围',
      step3Title: '3. 添加团队成员与角色',
      step3Desc: '分配开发、组长、DBA 与合规审计角色',
      step4Title: '4. 提交首张 SQL 变更工单',
      step4Desc: '体验 36+ 审核规则、预执行与审批流闭环'
    }
  },
  en: {
    menu: {
      dashboard: 'Dashboard',
      tickets: 'Ticket Center',
      ticketList: 'Tickets',
      ticketCreate: 'New SQL Ticket',
      batchRelease: 'Batch Release',
      aiSqlReview: 'AI SQL Review',
      sqlAuditRules: 'SQL Audit Rules',
      dataSecurity: 'Data & Security',
      dataQuery: 'SQL Query Console',
      queryAccess: 'Query Access',
      dataExport: 'Async Data Export',
      dataMasking: 'Data Masking',
      auditDashboard: 'Audit Dashboard',
      instances: 'Instances & Resources',
      instanceList: 'DB Instances',
      resourceGroups: 'Resource Groups',
      instanceDatabases: 'Databases',
      instanceAccounts: 'DB Accounts',
      schemaCompare: 'Schema Compare & Drift',
      instanceSessions: 'Sessions',
      slowQuery: 'Slow Query Advisor',
      instanceParams: 'Global Parameters',
      instanceConfig: 'Security Policies',
      usersPerms: 'Users & Access',
      userList: 'Users',
      roleList: 'Roles & Permissions',
      system: 'System & Settings',
      workflowDesigner: 'Workflow Designer',
      timeWindows: 'Time Windows',
      aiConfig: 'AI Providers',
      notificationConfig: 'Notifications',
      license: 'Licensing',
      settings: 'Theme, SSO & GitOps'
    },
    header: {
      welcome: 'Welcome',
      logout: 'Logout',
      collapse: 'Collapse',
      website: 'Website',
      switchLang: 'Switch Language'
    },
    dashboard: {
      newTicket: 'New Ticket',
      dataQuery: 'SQL Query',
      aiReview: 'AI Review',
      refresh: 'Refresh'
    },
    onboarding: {
      title: 'Quick-Start Onboarding Checklist',
      subtitle: 'Complete these 4 setup steps to get your database governance workflow running',
      dismiss: 'Dismiss',
      done: 'Done',
      go: 'Configure',
      step1Title: '1. Add First Database Instance',
      step1Desc: 'Connect MySQL, PostgreSQL, Oracle, SQL Server, or NoSQL',
      step2Title: '2. Create Resource Groups',
      step2Desc: 'Isolate approval and access boundaries per team',
      step3Title: '3. Invite Team Members',
      step3Desc: 'Assign Developer, Dev Lead, DBA, and Auditor roles',
      step4Title: '4. Submit First SQL Ticket',
      step4Desc: 'Experience SQL audit rules, dry-run, and approval stages'
    }
  }
}

export type AppLocale = 'zh' | 'en'

export function getSavedLocale(): AppLocale {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem('language') : null
    return raw === 'en' ? 'en' : 'zh'
  } catch {
    return 'zh'
  }
}

const i18n = createI18n({
  legacy: false,
  locale: getSavedLocale(),
  fallbackLocale: 'zh',
  messages
})

export function setAppLocale(lang: AppLocale): void {
  i18n.global.locale.value = lang
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem('language', lang)
    }
  } catch {
    // ignore
  }
}

export default i18n
