import type { GovernanceAuthType, GovernanceProviderConfig, GovernanceResponseMapping } from '../api/ipc';

export type GovernancePresetId =
  | 'archery'
  | 'yearning'
  | 'sqle'
  | 'bytebase'
  | 'custom-http'
  | 'pacer';

export interface ExtraFieldSpec {
  key: string;
  label: string;
  type: 'text' | 'number' | 'boolean' | 'select';
  placeholder?: string;
  help?: string;
  options?: Array<{ label: string; value: string | number }>;
  required?: boolean;
}

export interface GovernancePresetDefinition {
  id: GovernancePresetId;
  badge: string;
  name: string;
  shortDesc: string;
  guideHint: string;
  kind: 'pacer' | 'http-webhook';
  defaultId: string;
  defaultDisplayName: string;
  placeholderUrl: string;
  authType: GovernanceAuthType;
  authHeaderName: string;
  authScheme: string;
  tokenJsonPath: string;
  refreshTokenJsonPath?: string | null;
  loginPath: string;
  loginMethod?: string;
  refreshPath?: string;
  instancesPath?: string;
  groupsPath?: string;
  auditPath: string;
  auditMethod?: string;
  submitPath: string;
  submitMethod?: string;
  submitContentType: 'json' | 'form';
  recordChangePath?: string;
  listTicketsPath: string;
  listTicketsMethod?: string;
  ticketDetailPath?: string;
  loginBodyTemplate?: Record<string, unknown> | null;
  refreshBodyTemplate?: Record<string, unknown> | null;
  auditBodyTemplate?: Record<string, unknown> | null;
  submitBodyTemplate?: Record<string, unknown> | null;
  recordBodyTemplate?: Record<string, unknown> | null;
  defaultFields: Record<string, unknown>;
  responseMapping: GovernanceResponseMapping;
  extraFieldSpecs: ExtraFieldSpec[];
}

export const GOVERNANCE_PRESETS: GovernancePresetDefinition[] = [
  {
    id: 'archery',
    badge: '开源推荐',
    name: 'Archery SQL 审核平台',
    shortDesc: '原生适配 hhyo/Archery OpenAPI v1（JWT 登录、实例/资源组拉取、Inception 校验、一键建单与详情直跳）',
    guideHint:
      '需确保 Archery 账号已加入 API 访问权限（/api/auth/token/ 与 /api/v1/workflow/）。支持点击「测试连通与拉取远端实例」自动选择默认实例与资源组。',
    kind: 'http-webhook',
    defaultId: 'archery-review',
    defaultDisplayName: 'Archery SQL 审核',
    placeholderUrl: 'https://archery.company.com',
    authType: 'login-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'access',
    refreshTokenJsonPath: 'refresh',
    loginPath: '/api/auth/token/',
    loginMethod: 'POST',
    refreshPath: '/api/auth/token/refresh/',
    instancesPath: '/api/v1/instance/?limit=200',
    groupsPath: '/api/v1/group/?limit=200',
    auditPath: '/api/v1/workflow/sqlcheck/',
    auditMethod: 'POST',
    submitPath: '/api/v1/workflow/',
    submitMethod: 'POST',
    submitContentType: 'json',
    recordChangePath: '',
    listTicketsPath: '/api/v1/workflow/?limit=50',
    listTicketsMethod: 'GET',
    ticketDetailPath: '/api/v1/workflow/{{ticketId}}/',
    loginBodyTemplate: {
      username: '{{username}}',
      password: '{{password}}',
    },
    refreshBodyTemplate: {
      refresh: '{{refreshToken}}',
    },
    auditBodyTemplate: {
      instance_id: '{{$int:instanceId}}',
      db_name: '{{dbName}}',
      full_sql: '{{sql}}',
    },
    submitBodyTemplate: {
      workflow: {
        workflow_name: '{{reason}}',
        demand_url: '{{$opt:demandUrl}}',
        group_id: '{{$int:groupId}}',
        group_name: '{{groupName}}',
        instance: '{{$int:instanceId}}',
        db_name: '{{dbName}}',
        syntax_type: '{{$int:syntaxType|2}}',
        is_backup: '{{$bool:isBackup|true}}',
        engineer: '{{username}}',
      },
      sql_content: '{{sql}}',
    },
    defaultFields: {
      instanceId: 1,
      groupId: 1,
      groupName: '默认研发组',
      isBackup: true,
      syntaxType: 2,
      demandUrl: '',
    },
    responseMapping: {
      ticketIdPath: 'workflow_id',
      ticketUrlTemplate: '{{serverUrl}}/detail/{{ticketId}}/',
      errorMessagePath: 'detail',
      listItemsPath: 'results',
      itemIdPath: 'id',
      itemTitlePath: 'workflow_name',
      itemStatusPath: 'status',
      itemInstancePath: 'instance_name',
      itemDbPath: 'db_name',
      itemEnvPath: 'group_name',
      itemSqlPath: 'sql_content',
      itemCreatorPath: 'engineer_display',
      itemTimePath: 'create_time',
      auditViolationsPath: 'rows',
      instancesListPath: 'results',
      instanceIdPath: 'id',
      instanceNamePath: 'instance_name',
      instanceDbTypePath: 'db_type',
      groupsListPath: 'results',
      groupIdPath: 'group_id',
      groupNamePath: 'group_name',
    },
    extraFieldSpecs: [
      {
        key: 'instanceId',
        label: 'Archery 目标实例 ID (instance)',
        type: 'number',
        placeholder: '1',
        help: '对应 Archery 数据库实例主键 ID，登录后可自动从服务端下拉选择',
        required: true,
      },
      {
        key: 'groupId',
        label: '资源组 ID (group_id)',
        type: 'number',
        placeholder: '1',
        help: '决定工单归属与审批流模板，登录后可自动拉取选择',
        required: true,
      },
      {
        key: 'groupName',
        label: '资源组名称 (group_name)',
        type: 'text',
        placeholder: '如：订单研发组',
      },
      {
        key: 'isBackup',
        label: '开启回滚备份 (is_backup)',
        type: 'boolean',
      },
      {
        key: 'syntaxType',
        label: 'SQL 类型 (syntax_type)',
        type: 'select',
        options: [
          { label: 'DML 数据变更 (2)', value: 2 },
          { label: 'DDL 结构变更 (1)', value: 1 },
        ],
      },
      {
        key: 'demandUrl',
        label: '关联需求链接 (demand_url，可选)',
        type: 'text',
        placeholder: 'https://jira.company.com/browse/PROJ-101',
      },
    ],
  },
  {
    id: 'yearning',
    badge: '开源',
    name: 'Yearning SQL 审核',
    shortDesc: '适配 Yearning v2 REST API（JWT 登录、PUT 预检、DDL/DML 工单提审）',
    guideHint:
      'Yearning 提交时按数据源名称（source）和审核人（assigned）路由工单，可在此提前配置默认值实现一键提交。',
    kind: 'http-webhook',
    defaultId: 'yearning-review',
    defaultDisplayName: 'Yearning SQL 审核',
    placeholderUrl: 'https://yearning.company.com',
    authType: 'login-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'payload.token',
    loginPath: '/login',
    loginMethod: 'POST',
    instancesPath: '',
    groupsPath: '',
    auditPath: '/api/v2/fetch/test',
    auditMethod: 'PUT',
    submitPath: '/api/v2/common/post',
    submitMethod: 'POST',
    submitContentType: 'json',
    recordChangePath: '',
    listTicketsPath: '',
    listTicketsMethod: 'GET',
    loginBodyTemplate: {
      username: '{{username}}',
      password: '{{password}}',
    },
    auditBodyTemplate: {
      source: '{{instanceName}}',
      data_base: '{{dbName}}',
      sql: '{{sql}}',
    },
    submitBodyTemplate: {
      idc: '{{idc|default}}',
      source: '{{instanceName}}',
      data_base: '{{dbName}}',
      text: '{{reason}}',
      sql: '{{sql}}',
      assigned: '{{assigned}}',
      type: '{{$int:orderType|0}}',
      backup: '{{$int:backupFlag|1}}',
      delay: 'none',
    },
    defaultFields: {
      idc: 'default',
      instanceName: 'mysql-prod',
      assigned: 'admin',
      orderType: 0,
      backupFlag: 1,
    },
    responseMapping: {
      ticketIdPath: 'payload.work_id',
      ticketUrlTemplate: '{{serverUrl}}/#/order/list',
      messagePath: 'text',
      errorMessagePath: 'text',
      successCodePath: 'code',
      successCodeValues: ['1200', '200', '0'],
      auditViolationsPath: 'payload',
    },
    extraFieldSpecs: [
      {
        key: 'idc',
        label: '环境 / 机房标识 (idc)',
        type: 'text',
        placeholder: '如：生产环境 / SIT',
        required: true,
      },
      {
        key: 'instanceName',
        label: 'Yearning 数据源名称 (source)',
        type: 'text',
        placeholder: '如：mysql-order-master',
        required: true,
      },
      {
        key: 'assigned',
        label: '指定审核人账号 (assigned)',
        type: 'text',
        placeholder: '如：dba_admin',
        required: true,
      },
      {
        key: 'orderType',
        label: '工单类型 (type)',
        type: 'select',
        options: [
          { label: 'DDL (0)', value: 0 },
          { label: 'DML (1)', value: 1 },
        ],
      },
      {
        key: 'backupFlag',
        label: '备份选项 (backup)',
        type: 'select',
        options: [
          { label: '开启备份 (1)', value: 1 },
          { label: '不备份 (0)', value: 0 },
        ],
      },
    ],
  },
  {
    id: 'sqle',
    badge: '企业级',
    name: 'SQLE (ActionTech)',
    shortDesc: '适配爱可生 SQLE REST API（按项目动态路由、实例发现、工单创建与进度列表）',
    guideHint:
      'SQLE 接口按项目名路径隔离（/v1/projects/{{projectName}}/...），请在下方填写默认项目名与数据源名；如部署为旧版无 Bearer 前缀，可将认证前缀置空。',
    kind: 'http-webhook',
    defaultId: 'sqle-review',
    defaultDisplayName: 'SQLE SQL 管控',
    placeholderUrl: 'https://sqle.company.com',
    authType: 'login-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'data.token',
    loginPath: '/v1/login',
    loginMethod: 'POST',
    instancesPath: '/v1/projects/{{projectName}}/instances',
    groupsPath: '',
    auditPath: '/v1/projects/{{projectName}}/tasks/audits',
    auditMethod: 'POST',
    submitPath: '/v1/projects/{{projectName}}/workflows',
    submitMethod: 'POST',
    submitContentType: 'json',
    recordChangePath: '',
    listTicketsPath: '/v1/projects/{{projectName}}/workflows?page_index=1&page_size=50',
    listTicketsMethod: 'GET',
    loginBodyTemplate: {
      username: '{{username}}',
      password: '{{password}}',
    },
    auditBodyTemplate: {
      instance_name: '{{instanceName}}',
      instance_schema: '{{dbName}}',
      sql: '{{sql}}',
    },
    submitBodyTemplate: {
      workflow_subject: '{{reason}}',
      desc: '{{reason}}',
      instance_name: '{{instanceName}}',
      instance_schema: '{{dbName}}',
      sql: '{{sql}}',
    },
    defaultFields: {
      projectName: 'default',
      instanceName: 'mysql-1',
    },
    responseMapping: {
      ticketIdPath: 'data.workflow_id',
      ticketUrlTemplate: '{{serverUrl}}/project/{{projectName}}/order/{{ticketId}}',
      messagePath: 'message',
      errorMessagePath: 'message',
      successCodePath: 'code',
      successCodeValues: ['0'],
      listItemsPath: 'data',
      itemIdPath: 'workflow_id',
      itemTitlePath: 'subject',
      itemStatusPath: 'status',
      itemCreatorPath: 'create_user_name',
      itemTimePath: 'create_time',
      instancesListPath: 'data',
      instanceIdPath: 'instance_name',
      instanceNamePath: 'instance_name',
      instanceDbTypePath: 'db_type',
    },
    extraFieldSpecs: [
      {
        key: 'projectName',
        label: 'SQLE 项目名称 (projectName)',
        type: 'text',
        placeholder: 'default',
        required: true,
      },
      {
        key: 'instanceName',
        label: 'SQLE 数据源名称 (instance_name)',
        type: 'text',
        placeholder: 'mysql-1',
        required: true,
      },
    ],
  },
  {
    id: 'bytebase',
    badge: '云原生',
    name: 'Bytebase',
    shortDesc: '适配 Bytebase v1 REST API（支持 Service Account 静态 Token 或邮箱登录创建变更 Issue）',
    guideHint:
      '推荐使用 Bytebase Service Account Token（静态令牌模式），或切换为账号密码登录（/v1/auth/login）。',
    kind: 'http-webhook',
    defaultId: 'bytebase-review',
    defaultDisplayName: 'Bytebase 变更平台',
    placeholderUrl: 'https://bytebase.company.com',
    authType: 'static-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'token',
    loginPath: '/v1/auth/login',
    loginMethod: 'POST',
    instancesPath: '',
    groupsPath: '',
    auditPath: '',
    auditMethod: 'POST',
    submitPath: '/v1/projects/{{projectName}}/issues',
    submitMethod: 'POST',
    submitContentType: 'json',
    recordChangePath: '',
    listTicketsPath: '/v1/projects/{{projectName}}/issues',
    listTicketsMethod: 'GET',
    loginBodyTemplate: {
      email: '{{username}}',
      password: '{{password}}',
    },
    auditBodyTemplate: null,
    submitBodyTemplate: {
      title: '{{reason}}',
      description: '{{sql}}',
      type: 'DATABASE_CHANGE',
      database: '{{dbName}}',
    },
    defaultFields: {
      projectName: 'default',
    },
    responseMapping: {
      ticketIdPath: 'name',
      ticketUrlTemplate: '{{serverUrl}}/projects/{{projectName}}/issues/{{ticketId}}',
      errorMessagePath: 'message',
      listItemsPath: 'issues',
      itemIdPath: 'name',
      itemTitlePath: 'title',
      itemStatusPath: 'status',
      itemSqlPath: 'description',
      itemCreatorPath: 'creator',
      itemTimePath: 'createTime',
    },
    extraFieldSpecs: [
      {
        key: 'projectName',
        label: 'Bytebase 项目 ID (projectName)',
        type: 'text',
        placeholder: 'project-sample',
        required: true,
      },
    ],
  },
  {
    id: 'custom-http',
    badge: '通用万能',
    name: '自定义 HTTP / Webhook 平台',
    shortDesc: '按配置对接任意公司自研审核系统、ITSM/Jira/飞书/钉钉接口（自定义模板 + 多种鉴权 + JSON/Form）',
    guideHint:
      '在下方填写接口路径、鉴权方式与请求 JSON 模板即可完成对接。模板支持 {{sql}}、{{reason}}、{{dbName}}、{{env}}、{{instanceId}}、{{$int:...}}、{{$bool:...}} 等变量。',
    kind: 'http-webhook',
    defaultId: 'custom-sql-review',
    defaultDisplayName: '自研 SQL 审核平台',
    placeholderUrl: 'https://ops.company.com',
    authType: 'login-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'data.token',
    loginPath: '/api/login',
    loginMethod: 'POST',
    instancesPath: '',
    groupsPath: '',
    auditPath: '/api/sql/audit',
    auditMethod: 'POST',
    submitPath: '/api/tickets/submit',
    submitMethod: 'POST',
    submitContentType: 'json',
    recordChangePath: '/api/tickets/record-change',
    listTicketsPath: '/api/tickets',
    listTicketsMethod: 'GET',
    loginBodyTemplate: {
      username: '{{username}}',
      password: '{{password}}',
    },
    auditBodyTemplate: {
      sql: '{{sql}}',
      dbName: '{{dbName}}',
      dbType: '{{dbType}}',
      env: '{{env}}',
    },
    submitBodyTemplate: {
      title: '{{reason}}',
      sql: '{{sql}}',
      rollbackSql: '{{$opt:rollbackSql}}',
      dbName: '{{dbName}}',
      dbType: '{{dbType}}',
      env: '{{env}}',
      ticketType: '{{ticketType}}',
      connectionName: '{{connectionName}}',
      recordOnly: '{{$bool:recordOnly|false}}',
    },
    defaultFields: {},
    responseMapping: {
      ticketIdPath: 'data.id',
      ticketUrlTemplate: '',
      messagePath: 'message',
      errorMessagePath: 'message',
      listItemsPath: 'data.records',
    },
    extraFieldSpecs: [],
  },
  {
    id: 'pacer',
    badge: '原生协议',
    name: '额外 Pacer 服务端节点',
    shortDesc: '接入另一套 Pacer 企业治理环境（如测试网 / 独立子公司节点），完整支持托管代理与免审留痕',
    guideHint: '保存后点击「连接此节点」即可带入服务器地址与租户号进行原生登录。',
    kind: 'pacer',
    defaultId: 'pacer-env-node',
    defaultDisplayName: 'Pacer 测试环境节点',
    placeholderUrl: 'https://pacer-sit.company.com',
    authType: 'login-token',
    authHeaderName: 'Authorization',
    authScheme: 'Bearer',
    tokenJsonPath: 'data.token',
    loginPath: '',
    auditPath: '',
    submitPath: '',
    submitContentType: 'json',
    listTicketsPath: '',
    defaultFields: {},
    responseMapping: {},
    extraFieldSpecs: [],
  },
];

export function findGovernancePreset(
  presetId?: string | null,
): GovernancePresetDefinition | null {
  if (!presetId) return null;
  return GOVERNANCE_PRESETS.find((p) => p.id === presetId) ?? null;
}

export function getPresetBadgeLabel(provider?: GovernanceProviderConfig | null): string {
  if (!provider) return '插件';
  if (provider.kind === 'pacer') return 'Pacer 节点';
  const preset = findGovernancePreset(provider.preset);
  if (preset) return preset.name;
  return '外部 HTTP 平台';
}

export function getExtraFieldSpecsForProvider(
  provider?: GovernanceProviderConfig | null,
): ExtraFieldSpec[] {
  if (!provider) return [];
  const preset = findGovernancePreset(provider.preset);
  const specs: ExtraFieldSpec[] = preset ? [...preset.extraFieldSpecs] : [];
  const knownKeys = new Set(specs.map((s) => s.key));

  // Surface any user-defined extra defaultFields in custom plugins automatically!
  for (const [key, val] of Object.entries(provider.defaultFields ?? {})) {
    if (knownKeys.has(key)) continue;
    if (typeof val === 'boolean') {
      specs.push({ key, label: key, type: 'boolean' });
    } else if (typeof val === 'number') {
      specs.push({ key, label: key, type: 'number' });
    } else if (typeof val === 'string') {
      specs.push({ key, label: key, type: 'text' });
    }
  }
  return specs;
}

export function getAuthTypeLabel(authType?: string | null): string {
  switch ((authType || 'login-token').toLowerCase()) {
    case 'login-token':
      return '账号密码换取 Token (JWT)';
    case 'static-token':
      return '固定 Token / PAT 令牌';
    case 'api-key':
      return 'API Key 请求头';
    case 'basic':
      return 'HTTP Basic 认证';
    case 'none':
      return '无需认证 (直连提交)';
    default:
      return authType || 'Token 认证';
  }
}

/**
 * Merges a third-party plugin's global `defaultFields` with any per-local-connection
 * target overrides stored in `connectionBindings[profileId]`.
 */
export function resolvePluginFieldsForConnection(
  provider?: GovernanceProviderConfig | null,
  profileId?: string | null,
): Record<string, unknown> {
  const merged: Record<string, unknown> = {
    ...(provider?.defaultFields ?? {}),
  };
  if (profileId && provider?.connectionBindings?.[profileId]) {
    const bound = provider.connectionBindings[profileId];
    for (const [k, v] of Object.entries(bound)) {
      if (v !== undefined && v !== null && v !== '') {
        merged[k] = v;
      }
    }
  }
  return merged;
}
