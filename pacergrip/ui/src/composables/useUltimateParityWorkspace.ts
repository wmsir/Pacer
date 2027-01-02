import { ref, type Ref } from 'vue';
import type { ActionMenuEntry } from '../components/ActionMenu.vue';
import type { CommandPaletteAction } from '../components/CommandPaletteModal.vue';
import type { SearchEverywhereItem } from '../components/Modals.vue';
import type { MppLakeStreamTab } from '../components/MppLakeStreamModal.vue';
import {
  freezeInactiveResultTabPool,
  type FrozenTabResultLike,
} from '../utils/pinnedResultDiffTools';

export interface UltimateParityOpenContext {
  profileId?: string;
  dbName?: string;
  sql?: string;
  workspacePath?: string;
  activeFilePath?: string | null;
}

export const ULTIMATE_PARITY_PALETTE_ACTIONS: readonly CommandPaletteAction[] = [
  {
    id: 'sql-notebook',
    label: '打开交互式 SQL 笔记本 (多单元链式查询 + 内联图表 + HTML 报告)',
    group: '查询与分析',
    badge: 'Notebook',
    keywords: ['notebook', 'markdown', 'chart', 'pipeline', 'cell', 'bijiben'],
  },
  {
    id: 'workspace-git',
    label: '打开工作区原生 Git 工具窗 (分支 / SVG 历史图 / SQL Blame / 并排 Diff)',
    group: '版本与协作',
    badge: 'Git',
    keywords: ['git', 'blame', 'diff', 'branch', 'commit', 'dag', 'banben'],
  },
  {
    id: 'mpp-lake-stream-doris',
    label: 'Doris / StarRocks MPP 集群运维 (FE/BE · Routine Load · 物化视图)',
    group: '多引擎工作台',
    badge: 'MPP',
    keywords: ['doris', 'starrocks', 'fe', 'be', 'routine load', 'mpp'],
  },
  {
    id: 'mpp-lake-stream-cloud',
    label: '云数仓 REST SQL 工作台 (Snowflake / Databricks / BigQuery / Trino)',
    group: '云与湖仓',
    badge: 'Cloud DW',
    keywords: ['snowflake', 'databricks', 'bigquery', 'trino', 'warehouse', 'yunshucang'],
  },
  {
    id: 'mpp-lake-stream-es',
    label: 'Elasticsearch 深度检索 (_mapping 补全 · _sql/DSL 聚合 · 分片/ILM)',
    group: '多引擎工作台',
    badge: 'ES Deep',
    keywords: ['elasticsearch', 'mapping', 'shard', 'ilm', 'dsl', 'es'],
  },
  {
    id: 'mpp-lake-stream-stream',
    label: 'Kafka Topic 消息采样与 TDengine / InfluxDB 时序降采样工作台',
    group: '多引擎工作台',
    badge: 'Stream/TS',
    keywords: ['kafka', 'topic', 'tdengine', 'influxdb', 'timeseries', 'stream'],
  },
  {
    id: 'routine-pl-debugger',
    label: '存储过程 / 函数断点单步调试器 (Step Over / Into / Dry-Run 回滚)',
    group: '开发与调优',
    badge: 'PL Debug',
    keywords: ['debug', 'breakpoint', 'step', 'routine', 'pl', 'tiaoshi'],
  },
  {
    id: 'parallel-chunked-backup',
    label: '多表并行分块压缩备份 (.pacer-bk + S3 预签名) 与单表秒级选择性恢复',
    group: '运维与导入导出',
    badge: '并行备份',
    keywords: ['parallel', 'chunk', 'backup', 'selective', 'restore', 's3', 'beifen'],
  },
  {
    id: 'freeze-inactive-tabs',
    label: '立即冻结非活跃结果页内存（释放离屏缓存）',
    group: '性能与内存',
    badge: '内存治理',
    keywords: ['freeze', 'memory', 'gc', 'shed', 'neicun', 'dongjie'],
  },
];

export interface CommandPaletteCatalogContext {
  hasTab: boolean;
  hasProfile: boolean;
  hasSplitTab: boolean;
  isWindowFullscreen: boolean;
  mcpRunning: boolean;
  editorVimMode: boolean;
  editorInlayHints: boolean;
  splitEditorDirection: 'right' | 'down';
  getShortcut: (actionId: string) => string;
}

export function buildAppCommandPaletteActions(
  ctx: CommandPaletteCatalogContext,
): CommandPaletteAction[] {
  const { hasTab, hasProfile, getShortcut } = ctx;
  return [
    {
      id: 'sql-structure-outline',
      label: 'SQL AST 脚本结构大纲与单 CTE 独立运行 (Alt+7)',
      group: '开发与调优',
      shortcut: 'Alt+7',
      badge: 'Alt+7',
      disabled: !hasTab,
      keywords: ['outline', 'ast', 'cte', 'structure', 'alt+7', 'dagang', 'jiegou'],
    },
    {
      id: 'quick-object-doc',
      label: '快速对象文档速查弹窗 (Ctrl+Q · 字段/索引/外键/DDL/样例行)',
      group: '查询与分析',
      shortcut: 'Ctrl+Q',
      badge: 'Ctrl+Q',
      disabled: !hasProfile,
      keywords: ['quick doc', 'ctrl+q', 'describe', 'table', 'ddl', 'sucha', 'wendang'],
    },
    {
      id: 'plan-regression-hint',
      label: '执行计划退化监控基线与索引 Hint 固化工作台',
      group: '开发与调优',
      badge: '计划护航',
      disabled: !hasProfile,
      keywords: ['plan', 'regression', 'baseline', 'hint', 'explain', 'zhixingjihua', 'tuihua'],
    },
    {
      id: 'policy-as-code-dsl',
      label: '策略即代码 (Policy-as-Code) 自定义 SQL 审计 DSL 与测试矩阵',
      group: '治理与审计',
      badge: 'Policy DSL',
      keywords: ['policy', 'dsl', 'audit', 'lint', 'sarif', 'celue', 'shenji'],
    },
    {
      id: 'pg-rls-simulator',
      label: 'PostgreSQL 行级安全策略 (RLS) 可视化设计与多角色沙盒模拟器',
      group: '治理与审计',
      badge: 'PG RLS',
      keywords: ['rls', 'row level security', 'postgres', 'policy', 'sandbox', 'hangjianquan'],
    },
    {
      id: 'connection-folder-organizer',
      label: '多级连接文件夹分组整理与环境色带配置 (如 生产核心/交易库)',
      group: '数据源连接',
      badge: '目录分组',
      keywords: ['folder', 'group', 'ribbon', 'color', 'mulu', 'fenzu', 'lianjie'],
    },
    {
      id: 'export-redacted-diag',
      label: '一键导出脱敏诊断包 (.pacer-diag · 自动擦除密码与密钥)',
      group: '系统与诊断',
      badge: '.pacer-diag',
      keywords: ['diagnostic', 'bundle', 'redact', 'support', 'zhenduan', 'tuomin'],
    },
    {
      id: 'competitor-migration',
      label: '第三方客户端连接一键迁移向导 (Navicat .ncx / DataGrip / TablePlus / HeidiSQL / .env / DSN)',
      group: '数据源连接',
      badge: '一键迁移',
      keywords: ['navicat', 'ncx', 'datagrip', 'tableplus', 'heidisql', 'env', 'dsn', 'qianyi', 'import'],
    },
    {
      id: 'visual-modify-table',
      label: '可视化设计/修改表结构 (Ctrl+F6 · 字段/索引/外键/检查约束/分区与破坏性风险评估)',
      group: '建模与同步',
      shortcut: 'Ctrl+F6',
      badge: 'Ctrl+F6',
      keywords: ['modify table', 'alter table', 'ctrl+f6', 'column', 'index', 'gaijiegou', 'xiugaibiao'],
    },
    {
      id: 'interactive-data-dict',
      label: '一键生成交互式数据库数据字典 (单文件 HTML / Markdown · 敏感字段标注与导出)',
      group: '建模与同步',
      badge: '数据字典',
      keywords: ['dictionary', 'html', 'markdown', 'pii', 'shujuzidian', 'wendang'],
    },
    {
      id: 'cross-db-data-sync',
      label: '跨库表数据实时比对与脱敏幂等同步 (INSERT / UPDATE / DELETE & 动态脱敏)',
      group: '数据检索与对比',
      badge: '跨库同步',
      keywords: ['data sync', 'reconcile', 'upsert', 'mask', 'kuaku', 'tongbu'],
    },
    {
      id: 'logical-shard-query',
      label: '多库逻辑分片广播汇聚查询工作台 (分库分表并发直查)',
      group: '查询与分析',
      badge: '逻辑分片',
      keywords: ['shard', 'sharding', 'broadcast', 'fenpian', 'fenku', 'fenbiao'],
    },
    {
      id: 'sql-unit-test-sarif',
      label: '事务沙盒 SQL 单元测试执行器与 SARIF 2.1.0 静态审查报告导出',
      group: '开发与调优',
      badge: '单测/SARIF',
      keywords: ['unit test', 'junit', 'sarif', 'ci', 'sandbox', 'danyuanceshi'],
    },
    {
      id: 'vector-graph-studio',
      label: '向量语义检索 / 图库拓扑 / ClickHouse 深度观测与字段血缘工作台',
      group: '多引擎工作台',
      badge: 'Vector/Graph',
      keywords: ['vector', 'pgvector', 'milvus', 'qdrant', 'neo4j', 'clickhouse', 'lineage', 'xiangliang', 'xueyuan'],
    },
    {
      id: 'column-lineage-studio',
      label: 'SQL 字段级血缘与 DROP/MODIFY COLUMN 影响半径分析 DAG',
      group: '重构与血缘',
      badge: 'Lineage',
      keywords: ['lineage', 'impact', 'blast', 'column', 'dag', 'xueyuan', 'yingxiang'],
    },
    {
      id: 'cloud-tunnel-manager',
      label: '云原生 Kubernetes 端口转发与多跳 SSH ProxyJump 私网隧道管理',
      group: '数据源连接',
      badge: 'K8s/SSH',
      keywords: ['k8s', 'kubernetes', 'port-forward', 'ssh', 'proxyjump', 'tunnel', 'suidao'],
    },
    {
      id: 'inline-ai-diff-rewrite',
      label: '行内 AI SQL 改写与红绿差异对比 (Ctrl+I · Tab 接受 / Esc 取消)',
      group: '智能辅助',
      shortcut: 'Ctrl+I',
      badge: 'Ctrl+I',
      keywords: ['inline', 'ai', 'diff', 'rewrite', 'ctrl+i', 'gaixie'],
    },
    {
      id: 'streaming-volume-backup',
      label: '恒定内存滚动分卷流式备份与选择性恢复',
      group: '运维与导入导出',
      badge: '流式分卷',
      keywords: ['streaming', 'volume', 'backup', 'restore', 'liushi', 'fenjuan'],
    },
    {
      id: 'toggle-studio-dock-mode',
      label: '切换工作台打开方式：中央内联停靠标签 / 居中悬浮窗口',
      group: '视图布局',
      badge: 'Dock/Float',
      keywords: ['dock', 'float', 'tab', 'modal', 'tingkao', 'xuanfu'],
    },
    ...ULTIMATE_PARITY_PALETTE_ACTIONS,
    { id: 'new-console', label: '新建 SQL 查询控制台', group: '编辑器', shortcut: getShortcut('newConsole'), keywords: ['console', 'sql', 'new', 'xinjian'] },
    { id: 'run-current', label: '执行当前 SQL / 选中语句', group: '编辑器', shortcut: getShortcut('runCurrent'), disabled: !hasTab || !hasProfile, keywords: ['run', 'exec', 'zhixing'] },
    { id: 'run-all', label: '执行整个脚本 (全部语句)', group: '编辑器', shortcut: getShortcut('runAll'), disabled: !hasTab || !hasProfile, keywords: ['run all', 'script'] },
    { id: 'explain-plan', label: '生成执行计划 (EXPLAIN)', group: '编辑器', shortcut: getShortcut('explainSql'), disabled: !hasTab, keywords: ['explain', 'plan', 'jihua'] },
    { id: 'format-sql', label: '格式化 SQL 代码', group: '编辑器', shortcut: getShortcut('formatSql'), disabled: !hasTab, keywords: ['format', 'beautify', 'geshihua'] },
    { id: 'sql-formatter-profile', label: '配置 SQL 代码格式化风格规范 (大小写/前导逗号/团队模板)', group: '编辑器', keywords: ['style', 'formatter', 'comma', 'guifan', 'geshihua'] },
    { id: 'visual-query-builder', label: '可视化拖拽查询构建器 (多表连线拼 SQL)', group: '查询与分析', badge: '可视化', keywords: ['query builder', 'visual', 'join', 'keshihua', 'goujian'] },
    { id: 'bi-dashboard', label: '多图表持久化 BI 数据看板与汇报导出', group: '查询与分析', badge: 'BI 看板', keywords: ['bi', 'dashboard', 'chart', 'kpi', 'kanban', 'tubiao'] },
    { id: 'sql-profiler', label: 'SQL 阶段耗时火焰图与改写 A/B 性能对比', group: '性能调优', badge: '火焰图', keywords: ['profile', 'flame', 'ab', 'xingneng', 'huoyantu'] },
    { id: 'index-advisor', label: '智能索引推荐顾问 (最左前缀联合索引 / 冗余索引)', group: '性能调优', badge: '索引顾问', keywords: ['index', 'advisor', 'suoyin', 'tuijian'] },
    { id: 'routine-designer', label: '存储过程与函数可视化设计器与调试台', group: '建模与同步', keywords: ['routine', 'procedure', 'function', 'guocheng'] },
    { id: 'olap-cluster', label: 'OLAP 数仓集群监控 (Doris / StarRocks / ClickHouse)', group: '运维与导入导出', badge: 'OLAP', keywords: ['doris', 'starrocks', 'clickhouse', 'olap', 'shucang'] },
    { id: 'virtual-fk-dict', label: '管理客户端虚拟外键与字段注释枚举字典', group: '数据检索与对比', badge: '虚拟外键', keywords: ['virtual fk', 'enum', 'dict', 'xuni', 'zidian'] },
    { id: 'ai-sql-assist', label: 'AI SQL 智能助手 (自然语言生成 / 报错修复 / 调优)', group: '智能辅助', badge: 'AI', keywords: ['ai', 'text to sql', 'fix', 'optimize', 'zhushou'] },
    { id: 'local-history', label: '查看本地版本历史与行级 Diff 恢复', group: '编辑器', disabled: !hasTab, keywords: ['history', 'snapshot', 'diff', 'lishi'] },
    { id: 'split-editor', label: ctx.hasSplitTab ? '关闭右侧分屏对比' : '开启右侧分屏对比编辑器', group: '视图布局', keywords: ['split', 'fenping', 'compare'] },
    { id: 'detach-window', label: '独立窗口弹出当前标签 (多屏对比)', group: '视图布局', disabled: !hasTab, keywords: ['detach', 'popout', 'window', 'duoping'] },
    { id: 'find-in-db', label: '全库按内容查数据 (Find in Database)', group: '数据检索与对比', badge: '全库搜索', keywords: ['find', 'search', 'data', 'quanku', 'sou'] },
    { id: 'object-search', label: '全局搜索库表与字段对象', group: '数据检索与对比', keywords: ['object', 'table', 'column', 'duixiang'] },
    { id: 'whole-db-diff', label: '整库结构对比与一键同步 DDL', group: '建模与同步', badge: '整库同步', keywords: ['schema', 'diff', 'sync', 'zhengku', 'jiegou'] },
    { id: 'table-schema-diff', label: '单表结构差异对比与同步 DDL', group: '建模与同步', keywords: ['table', 'schema', 'diff'] },
    { id: 'data-diff', label: '表数据对比与流式增量同步 SQL', group: '数据检索与对比', keywords: ['data diff', 'shuju', 'duibi'] },
    { id: 'data-transfer', label: '跨库 / 跨引擎数据迁移向导', group: '运维与导入导出', keywords: ['transfer', 'migrate', 'qianyi'] },
    { id: 'data-dict', label: '导出数据库数据字典 (Word / Excel / PDF / MD)', group: '建模与同步', badge: 'Word/Excel/PDF', keywords: ['dict', 'docx', 'xlsx', 'pdf', 'zidian'] },
    { id: 'er-diagram', label: 'ER 关系图与正向可视化建模', group: '建模与同步', badge: '正向建模', keywords: ['er', 'erd', 'diagram', 'mermaid', 'plantuml', 'jianmo'] },
    { id: 'create-table', label: '可视化新建数据表 (7 页签完整设计器)', group: '建模与同步', keywords: ['create table', 'designer', 'jianbiao'] },
    { id: 'mock-data', label: '仿真测试数据批量生成器 (10 万行级)', group: '运维与导入导出', badge: '造数', keywords: ['mock', 'fake', 'zaoshu', 'ceshi'] },
    { id: 'backup-wizard', label: '可视化数据库备份 (分表/压缩 .sql.gz)', group: '运维与导入导出', keywords: ['backup', 'dump', 'beifen'] },
    { id: 'restore-wizard', label: '可视化 SQL 还原与错误明细导入', group: '运维与导入导出', keywords: ['restore', 'import', 'huanyuan'] },
    { id: 'streaming-import', label: '流式数据导入向导 (CSV / XLSX / JSON / Parquet)', group: '运维与导入导出', keywords: ['csv', 'xlsx', 'parquet', 'json', 'daoru'] },
    { id: 'automation-tasks', label: '本地批处理与定时自动化任务调度', group: '运维与导入导出', badge: 'Cron', keywords: ['automation', 'cron', 'schedule', 'dingshi', 'renwu'] },
    { id: 'user-privileges', label: '可视化数据库用户与权限矩阵管理', group: '安全与治理', keywords: ['user', 'grant', 'revoke', 'role', 'quanxian', 'yonghu'] },
    { id: 'server-monitor', label: '服务器实时监控、锁等待阻塞链与参数变量', group: '运维与导入导出', badge: '监控/锁链', keywords: ['monitor', 'lock', 'qps', 'tps', 'session', 'jiankong'] },
    { id: 'mongo-studio', label: '打开 MongoDB 文档与聚合管道工作台', group: '多引擎工作台', keywords: ['mongodb', 'nosql', 'aggregate', 'document'] },
    { id: 'duckdb-studio', label: '打开 DuckDB 本地文件 (Parquet/CSV/JSON) SQL 分析', group: '多引擎工作台', badge: '免建库', keywords: ['duckdb', 'parquet', 'csv', 'local file', 'fenxi'] },
    { id: 'es-studio', label: '打开 Elasticsearch 索引与 REST 调试工作台', group: '多引擎工作台', keywords: ['elasticsearch', 'es', 'rest', 'index'] },
    { id: 'new-connection', label: '新建数据库连接 (支持多跳 SSH / 代理 / 云鉴权)', group: '数据源连接', keywords: ['connection', 'ssh', 'proxy', 'lianjie'] },
    { id: 'data-sources', label: '管理全部数据源与连接配置', group: '数据源连接', shortcut: getShortcut('openDataSources'), keywords: ['datasource', 'shujuyuan'] },
    { id: 'import-export-conn', label: '跨电脑导出 / 导入连接包 (.pacer-conn / DBeaver)', group: '数据源连接', keywords: ['pacer-conn', 'dbeaver', 'export', 'import'] },
    { id: 'cloud-backup', label: '官方账号云端连接备份与多机同步', group: '数据源连接', keywords: ['cloud', 'backup', 'sync', 'yunduan'] },
    { id: 'mcp-server', label: 'AI MCP 本地服务与安全策略配置', group: '安全与治理', badge: ctx.mcpRunning ? '运行中' : undefined, keywords: ['mcp', 'agent', 'policy'] },
    { id: 'local-drivers', label: '本地外置驱动目录管理 (JDBC / ODBC)', group: '安全与治理', keywords: ['driver', 'jdbc', 'odbc', 'qudong'] },
    { id: 'keymap-config', label: '快捷键方案配置 (DataGrip / IDEA)', group: '视图布局', shortcut: getShortcut('openKeymap'), keywords: ['keymap', 'shortcut', 'kuaijiejian'] },
    { id: 'toggle-fullscreen', label: ctx.isWindowFullscreen ? '退出窗口全屏模式' : '切换窗口全屏模式', group: '视图布局', shortcut: getShortcut('toggleFullscreen'), keywords: ['fullscreen', 'quanping'] },
    { id: 'maximize-editor', label: '隐藏全部工具窗口 / 最大化编辑器', group: '视图布局', shortcut: getShortcut('maximizeEditor'), keywords: ['maximize', 'zen', 'zuidahua'] },
    { id: 'theme-light', label: '切换外观主题：明亮浅色', group: '视图布局', keywords: ['theme', 'light', 'qianse'] },
    { id: 'theme-dark', label: '切换外观主题：深邃暗黑', group: '视图布局', keywords: ['theme', 'dark', 'anhei'] },
    { id: 'theme-eyecare', label: '切换外观主题：清新护眼', group: '视图布局', keywords: ['theme', 'eyecare', 'huyan'] },
    { id: 'visual-explain-dag', label: '图形化执行计划算子树与火焰图 (Visual Explain)', group: '性能与诊断', keywords: ['explain', 'dag', 'flamegraph', 'zhixingjihua'] },
    { id: 'find-db-usages', label: '查找跨库对象与脚本引用 (Find Usages)', group: '重构与血缘', shortcut: getShortcut('findUsages'), keywords: ['usages', 'reference', 'yinyong', 'alt+f7'] },
    { id: 'sql-generator-ddl', label: '多对象 DDL SQL 生成器 (拓扑排序)', group: '结构与建模', shortcut: getShortcut('sqlGenerator'), keywords: ['generator', 'ddl', 'export', 'ctrl+alt+g'] },
    { id: 'session-stream-mgr', label: '控制台独立会话管理与大脚本流式执行', group: '执行与会话', keywords: ['session', 'stream', 'transaction', 'huihua'] },
    { id: 'clipboard-virtual-grid', label: '剪贴板历史 / 选区对比 / 终端表格转虚拟网格', group: '编辑与效率', shortcut: getShortcut('clipboardHistory'), keywords: ['clipboard', 'ascii', 'virtual', 'diff', 'jianqieban'] },
    { id: 'toggle-vim-mode', label: ctx.editorVimMode ? '关闭编辑器 Vim 模态编辑模式' : '开启编辑器 Vim 模态编辑模式', group: '编辑与效率', keywords: ['vim', 'ideavim', 'modal'] },
    { id: 'toggle-inlay-hints', label: ctx.editorInlayHints ? '隐藏 INSERT 行内列名提示标签' : '显示 INSERT 行内列名提示标签', group: '编辑与效率', keywords: ['inlay', 'hints', 'insert'] },
    { id: 'toggle-split-direction', label: ctx.splitEditorDirection === 'right' ? '切换编辑器为上下分屏 (Split Down)' : '切换编辑器为左右分屏 (Split Right)', group: '视图布局', keywords: ['split', 'fenping', 'down', 'right'] },
    { id: 'new-scratch-sql', label: '新建临时草稿 SQL (Scratch File)', group: '文件与草稿', shortcut: getShortcut('newScratch'), keywords: ['scratch', 'caogao', 'temp'] },
    { id: 'data-profiling-omni', label: '一键表/结果集数据质量剖析与字段直方图 (Data Profiling)', group: '分析与治理', keywords: ['profile', 'histogram', 'quality', 'pouxi'] },
    { id: 'federated-sql-omni', label: '跨实例异构数据库联邦 SQL 查询台 (Federated Query)', group: '分析与治理', keywords: ['federated', 'cross', 'join', 'lianbang'] },
    { id: 'migration-assess-omni', label: '异构数据库迁移语法兼容性评估与改写报告', group: '分析与治理', keywords: ['migration', 'oracle', 'assess', 'qianyi'] },
    { id: 'serverless-lakehouse-omni', label: 'Serverless (Turso/D1) & 远程 S3/MinIO Parquet 湖仓直查', group: '云与湖仓', keywords: ['turso', 'libsql', 'd1', 'parquet', 's3', 'minio'] },
  ];
}

export interface SearchBaseActionsContext {
  t: (key: any) => string;
  filesDockSide: 'left' | 'right';
  dialectLabel: string;
  localeNativeName: string;
  getShortcut: (actionId: string) => string;
}

export function buildAppSearchEverywhereBaseActions(
  ctx: SearchBaseActionsContext,
): SearchEverywhereItem[] {
  const { t, getShortcut } = ctx;
  return [
    { id: 'act-vector-graph-studio', category: 'action', label: '向量 / 图库 / ClickHouse 深度观测与字段血缘工作台', detail: 'pgvector/Milvus/Qdrant PCA 散点 · Neo4j 力导图 · ClickHouse MV · 字段血缘 DAG', badge: 'Vector/Graph' },
    { id: 'act-cloud-tunnel', category: 'action', label: '云原生 K8s port-forward 与多跳 SSH ProxyJump 隧道管理', detail: '浏览 kubeconfig 上下文、启动端口转发与多跳堡垒机链并一键填入连接', badge: 'K8s/SSH' },
    { id: 'act-inline-ai-diff', category: 'action', label: '行内 AI SQL 改写差异栏 (Ctrl+I)', detail: '对选中 SQL 生成红绿行级差异，按 Tab 接受或 Esc 取消', badge: 'Ctrl+I' },
    { id: 'act-sql-notebook', category: 'action', label: '交互式 SQL 笔记本 (多单元链式分析 / 图表 / HTML 报告)', detail: '支持 Markdown 说明与多库 $cell_1 链式关联查询', badge: 'Notebook' },
    { id: 'act-workspace-git', category: 'action', label: '工作区原生 Git 工具窗 (分支 / DAG / Blame / Diff)', detail: '对本地 SQL 脚本仓库执行暂存、提交、分支切换与行级追溯', badge: 'Git' },
    { id: 'act-mpp-workbench', category: 'action', label: 'MPP 数仓 / 云数仓 / ES / Kafka & 时序工作台', detail: 'Doris/StarRocks、Snowflake/Databricks/BigQuery/Trino、ES、Kafka、TDengine/InfluxDB', badge: '多引擎' },
    { id: 'act-open-file', category: 'action', label: t('openFile'), detail: '打开本地 Markdown / SQL 文件并检测编码', badge: getShortcut('openFile') },
    { id: 'act-open-folder', category: 'action', label: t('openFolder'), detail: '挂载本地目录到文件资源管理器', badge: '文件' },
    { id: 'act-demo-md', category: 'action', label: t('openDemoMd'), detail: '体验 Markdown 内联 CodeLens 与选中执行 SQL', badge: '示例' },
    { id: 'act-new-project', category: 'action', label: t('newProject'), detail: '新建多数据源工作区项目（共享统一控制台日志）', badge: '项目' },
    { id: 'act-dock-files', category: 'action', label: `将本地文件面板移至${ctx.filesDockSide === 'right' ? '左侧' : '右侧'}`, detail: '自由配置本地文件与脚本停靠在左侧或右侧', badge: '布局' },
    { id: 'act-locate-file', category: 'action', label: '在文件树中定位当前打开的文件', detail: '自动展开目录树并滚动高亮当前文档', badge: getShortcut('locateFile') },
    { id: 'act-new-conn', category: 'action', label: t('newConnection'), detail: '配置 TiDB / MySQL / PostgreSQL / SQLite / Redis 数据源', badge: '数据库' },
    { id: 'act-open-datasources', category: 'action', label: '数据源与连接配置管理器...', detail: '按快捷键快速打开数据源列表与连接属性设置窗', badge: getShortcut('openDataSources') },
    { id: 'act-local-drivers', category: 'action', label: '本地驱动目录管理 (JDBC / ODBC)...', detail: '导入官方 JDBC (.jar) 或选用系统 ODBC 驱动接管本地直连，免等待客户端发版', badge: '驱动' },
    { id: 'act-ai-mcp', category: 'action', label: 'AI MCP 模式与高危策略...', detail: '启动本地 MCP 服务供 AI 助手安全访问数据库，配置无 WHERE 拦截与只读防线', badge: 'MCP' },
    { id: 'act-test-all-conn', category: 'action', label: '批量测活当前项目数据源', detail: '并发探测数据源连通性并更新健康状态指示点', badge: '运维' },
    { id: 'act-create-table', category: 'action', label: '可视化新建数据表...', detail: '零手写 DDL，可视化设计字段、主键、自增与索引并实时预览生成 SQL', badge: '建模' },
    { id: 'act-object-search', category: 'action', label: '在数据库中全局查找表/字段/Key...', detail: '跨表检索表名、列名、注释与 Redis Key 模式', badge: '搜索' },
    { id: 'act-schema-diff', category: 'action', label: '表结构对比与同步 DDL...', detail: '对比任意两张表或跨环境差异并生成 ALTER 同步脚本', badge: '比对' },
    { id: 'act-data-diff', category: 'action', label: '表数据内容对比与同步 SQL...', detail: '按主键比对两表真实数据行差异并生成 INSERT/UPDATE/DELETE 同步脚本', badge: '同步' },
    { id: 'act-data-transfer', category: 'action', label: '跨库 / 跨引擎数据迁移向导...', detail: '支持 MySQL/PostgreSQL/SQLite 自动方言建表与分批高效迁移数据', badge: '迁移' },
    { id: 'act-data-dict', category: 'action', label: '生成并导出数据库数据字典...', detail: '批量汇总字段/索引/外键/例程元数据并导出 Markdown / HTML 文档', badge: '文档' },
    { id: 'act-split-editor', category: 'action', label: '开启 / 关闭双栏分屏编辑器', detail: '同时并排查看或对照编辑两份 SQL 脚本', badge: '分屏' },
    { id: 'act-er-diagram', category: 'action', label: '查看当前库 ER 关系图谱...', detail: '交互式画布展示数据表关联并支持导出 SVG', badge: 'ER图' },
    { id: 'act-server-monitor', category: 'action', label: '打开实例服务器监控与会话管理...', detail: '实时监控 QPS/内存/活跃会话，支持安全终止异常查询', badge: '监控' },
    { id: 'act-import', category: 'action', label: t('importDbeaver'), detail: '扫描本机 DBeaver 或导入 data-sources.json / .dbp / .xml', badge: 'DBeaver' },
    { id: 'act-new-console', category: 'action', label: t('newConsole'), detail: '新建 SQL 查询控制台标签页', badge: getShortcut('newConsole') },
    { id: 'act-gen-explain', category: 'action', label: `生成当前查询执行计划 (${ctx.dialectLabel})`, detail: '按当前数据源方言生成标准 / ANALYZE / 详细执行计划 SQL', badge: ctx.dialectLabel },
    { id: 'act-format', category: 'action', label: t('formatSql'), detail: '格式化当前控制台 SQL', badge: getShortcut('formatSql') },
    { id: 'act-minify-sql', category: 'action', label: '压缩为单行 SQL', detail: '去除换行与注释，适合日志/命令行快速复制粘贴', badge: 'SQL' },
    { id: 'act-copy-java-sql', category: 'action', label: '复制 SQL 为 Java 代码字符串', detail: '自动转义引号与换行，直接粘贴进 Java 工程代码', badge: '代码' },
    { id: 'act-theme-light', category: 'action', label: `切换主题：${t('themeLight')}`, detail: '清爽明亮的浅色外观与编辑器配色', badge: '主题' },
    { id: 'act-theme-dark', category: 'action', label: `切换主题：${t('themeDark')}`, detail: '沉稳柔和的深色外观与编辑器配色', badge: '主题' },
    { id: 'act-theme-eyecare', category: 'action', label: `切换主题：${t('themeEyecare')}`, detail: '柔和护眼纸感配色，适合长时间阅读', badge: '护眼' },
    { id: 'act-lang', category: 'action', label: `${t('langLabel')} (${ctx.localeNativeName})`, detail: '16 languages / 17 locales instant switch', badge: 'i18n' },
    { id: 'act-encoding', category: 'action', label: t('encodingModalTitle'), detail: '重新解码 GBK/UTF-8 BOM 或转换保存编码', badge: '编码' },
    { id: 'act-shortcuts', category: 'action', label: '快捷键配置', detail: '自定义修改所有菜单与编辑器快捷键，支持 IDEA / VS Code 预设', badge: getShortcut('openKeymap') },
    { id: 'act-live-templates', category: 'action', label: 'SQL 缩写模板配置 (sel + Tab)', detail: '自定义输入缩写按 Tab 展开 SQL，并自动弹出当前库表与字段列表', badge: 'Tab' },
  ];
}

export interface WorkspaceMenusContext {
  t: (key: any) => string;
  getShortcut: (actionId: string) => string;
  leftTool: string | null;
  rightTool: string | null;
  filesDockSide: 'left' | 'right';
  bottomVisible: boolean;
  activeServiceTab: string;
  mcpRunning: boolean;
  hasActiveTab: boolean;
  hasSplitTab: boolean;
  splitEditorDirection: 'right' | 'down';
  editorCollapsed: boolean;
  canLocateCurrentFile: boolean;
  astOverallKind: string | null;
  astWarnCount: number;
  canUseGovernance: boolean;
  isMarkdownTab: boolean;
  busy: boolean;
  pacerQuickAuditing: boolean;
  callbacks: {
    toggleLeftTool: (tool: 'database' | 'snippets') => void;
    toggleRightTool: (tool: 'structure' | 'extensions') => void;
    toggleFilesPanel: () => void;
    openServiceTab: (tab: 'result' | 'output' | 'history' | 'problems') => void;
    openMcpServerModal: () => void;
    openLocalDriversModal: () => void;
    restoreDefaultIdeLayout: () => void;
    createNewConsoleTab: () => void;
    openFileFromDialog: () => void;
    saveActiveTab: () => void;
    toggleSplitEditor: () => void;
    detachActiveTab: () => void;
    openLocalHistory: () => void;
    openDemoMarkdown: () => void;
    toggleEditorMinimize: () => void;
    closeActiveTab: () => void;
    archiveEditorSql: () => void;
    toggleSplitDirection: () => void;
    openDataGripPowerModal: (mode: 'explain' | 'usages-rename' | 'sql-generator' | 'sessions-stream' | 'clipboard-grid') => void;
    openCompetitorOmniModal: (tab: 'profiling' | 'federated' | 'migration' | 'lakehouse') => void;
    openAiSqlAssistant: () => void;
    openVisualQueryBuilder: () => void;
    openRoutineProfilerModal: (tab: 'profiler' | 'debugger') => void;
    openSqlFormatterProfile: () => void;
    locateCurrentFile: () => void;
    quickServerAudit: () => void;
    openPacerTicketSubmit: () => void;
    openSqlNotebook: () => void;
    openWorkspaceGit: () => void;
    openMppLakeStream: (tab: MppLakeStreamTab) => void;
    openVectorGraphStudio?: (tab?: 'vector' | 'graph' | 'clickhouse' | 'lineage') => void;
    openCloudTunnelModal?: () => void;
    openInlineAiDiff?: () => void;
    toggleStudioDockMode?: () => void;
    openCompetitorMigration?: () => void;
    openVisualModifyTable?: () => void;
    openInteractiveDataDict?: () => void;
    openDataSyncReconciler?: (tab?: 'sync' | 'shard' | 'unittest') => void;
    freezeInactiveTabsNow: () => void;
  };
}

export function buildStripeMoreMenuEntries(ctx: WorkspaceMenusContext): ActionMenuEntry[] {
  const { t, getShortcut, callbacks: cb } = ctx;
  return [
    { kind: 'header', label: '侧边工具窗口' },
    { id: 'tw-db', label: t('toolDatabase'), icon: 'database', checked: ctx.leftTool === 'database', shortcut: getShortcut('toggleDbPanel'), run: () => cb.toggleLeftTool('database') },
    {
      id: 'tw-files',
      label: '项目脚本文件夹',
      icon: 'folder',
      checked: (ctx.filesDockSide === 'right' && ctx.rightTool === 'files') || (ctx.filesDockSide === 'left' && ctx.leftTool === 'files'),
      shortcut: getShortcut('toggleFilesPanel'),
      run: () => cb.toggleFilesPanel(),
    },
    { id: 'tw-structure', label: t('toolStructure'), icon: 'structure', checked: ctx.rightTool === 'structure', shortcut: getShortcut('toggleStructurePanel'), run: () => cb.toggleRightTool('structure') },
    { id: 'tw-snippets', label: t('toolSnippets'), icon: 'snippets', checked: ctx.leftTool === 'snippets', run: () => cb.toggleLeftTool('snippets') },
    { id: 'tw-extensions', label: t('toolExtensions'), icon: 'extensions', checked: ctx.rightTool === 'extensions', run: () => cb.toggleRightTool('extensions') },
    { kind: 'separator' },
    { kind: 'header', label: '底部服务窗口' },
    { id: 'tw-result', label: '结果集', icon: 'services', checked: ctx.bottomVisible && ctx.activeServiceTab === 'result', shortcut: getShortcut('toggleBottomPanel'), run: () => cb.openServiceTab('result') },
    { id: 'tw-output', label: '控制台输出', checked: ctx.bottomVisible && ctx.activeServiceTab === 'output', run: () => cb.openServiceTab('output') },
    { id: 'tw-history', label: '执行历史', icon: 'history', checked: ctx.bottomVisible && ctx.activeServiceTab === 'history', run: () => cb.openServiceTab('history') },
    { id: 'tw-problems', label: 'SQL 静态检查', icon: 'warning', checked: ctx.bottomVisible && ctx.activeServiceTab === 'problems', run: () => cb.openServiceTab('problems') },
    { kind: 'separator' },
    { kind: 'header', label: '工具与布局' },
    { id: 'tw-notebook', label: '交互式 SQL 笔记本 (Notebook)...', icon: 'file-md', run: () => cb.openSqlNotebook() },
    { id: 'tw-git', label: '工作区原生 Git 工具窗...', icon: 'history', run: () => cb.openWorkspaceGit() },
    { id: 'tw-mpp', label: '数仓 / ES / Kafka & 时序工作台...', icon: 'database', run: () => cb.openMppLakeStream('mpp') },
    { id: 'tw-mcp', label: 'AI MCP 服务与策略...', icon: 'sparkle', badge: ctx.mcpRunning ? '运行中' : undefined, run: () => cb.openMcpServerModal() },
    { id: 'tw-drivers', label: '本地驱动目录 (JDBC / ODBC)...', icon: 'sliders', run: () => cb.openLocalDriversModal() },
    { id: 'tw-reset', label: '恢复默认工作台布局', icon: 'refresh', run: () => cb.restoreDefaultIdeLayout() },
  ];
}

export function buildTabMoreMenuEntries(ctx: WorkspaceMenusContext): ActionMenuEntry[] {
  const { t, getShortcut, callbacks: cb } = ctx;
  return [
    { kind: 'header', label: '控制台与标签页' },
    { id: 'tab-new-console', label: t('newConsole'), icon: 'plus', shortcut: getShortcut('newConsole'), run: () => cb.createNewConsoleTab() },
    { id: 'tab-open-file', label: t('openFile'), icon: 'folder', shortcut: getShortcut('openFile'), run: () => cb.openFileFromDialog() },
    { id: 'tab-save', label: t('saveFile'), icon: 'save', shortcut: getShortcut('saveFile'), disabled: !ctx.hasActiveTab, run: () => cb.saveActiveTab() },
    { kind: 'separator' },
    { id: 'tab-split', label: ctx.hasSplitTab ? '关闭右侧分屏对比' : '开启右侧分屏对比', icon: 'split', checked: ctx.hasSplitTab, run: () => cb.toggleSplitEditor() },
    { id: 'tab-detach-window', label: '在独立窗口打开当前标签 (多屏对比)', icon: 'external', disabled: !ctx.hasActiveTab, run: () => cb.detachActiveTab() },
    { id: 'tab-local-history', label: '本地版本历史与 Diff 恢复...', icon: 'history', disabled: !ctx.hasActiveTab, run: () => cb.openLocalHistory() },
    { id: 'tab-demo-md', label: t('openDemoMd'), icon: 'file-md', run: () => cb.openDemoMarkdown() },
    { id: 'tab-collapse', label: ctx.editorCollapsed ? '展开 SQL 编辑器' : '收起 SQL 编辑器', icon: 'hide', run: () => cb.toggleEditorMinimize() },
    { kind: 'separator' },
    { id: 'tab-close-cur', label: '关闭当前标签页', shortcut: getShortcut('closeTab'), disabled: !ctx.hasActiveTab, run: () => cb.closeActiveTab() },
  ];
}

export function buildSubbarMoreMenuEntries(ctx: WorkspaceMenusContext): ActionMenuEntry[] {
  const { callbacks: cb } = ctx;
  const items: ActionMenuEntry[] = [
    { kind: 'header', label: '高阶工作台 (Notebook · Git · 数仓流式)' },
    { id: 'subbar-competitor-mig', label: '第三方客户端连接一键迁移 (Navicat / DataGrip / DSN)...', icon: 'database', run: () => cb.openCompetitorMigration?.() },
    { id: 'subbar-visual-modify', label: '可视化设计/修改表结构 (Ctrl+F6)...', icon: 'structure', shortcut: 'Ctrl+F6', run: () => cb.openVisualModifyTable?.() },
    { id: 'subbar-interactive-dict', label: '一键生成交互式数据字典 (HTML / Markdown)...', icon: 'file-md', run: () => cb.openInteractiveDataDict?.() },
    { id: 'subbar-cross-db-sync', label: '跨库表数据比对与脱敏同步...', icon: 'split', run: () => cb.openDataSyncReconciler?.('sync') },
    { id: 'subbar-logical-shard', label: '多库逻辑分片广播查询...', icon: 'database', run: () => cb.openDataSyncReconciler?.('shard') },
    { id: 'subbar-sql-unittest', label: '事务沙盒单元测试 & SARIF 2.1.0 导出...', icon: 'play-outline', run: () => cb.openDataSyncReconciler?.('unittest') },
    { id: 'subbar-sql-notebook', label: '交互式 SQL 笔记本 (多库链式分析与图表)...', icon: 'file-md', run: () => cb.openSqlNotebook() },
    { id: 'subbar-vector-graph', label: '向量 / 图库 / ClickHouse 与字段血缘工作台...', icon: 'sparkle', run: () => cb.openVectorGraphStudio?.('vector') },
    { id: 'subbar-column-lineage', label: 'SQL 字段级血缘与变更影响半径 DAG...', icon: 'structure', run: () => cb.openVectorGraphStudio?.('lineage') },
    { id: 'subbar-cloud-tunnel', label: '云原生 K8s 端口转发 / 多跳 SSH ProxyJump...', icon: 'external', run: () => cb.openCloudTunnelModal?.() },
    { id: 'subbar-inline-ai-diff', label: '行内 AI SQL 改写差异对比 (Ctrl+I)...', icon: 'sparkle', run: () => cb.openInlineAiDiff?.() },
    { id: 'subbar-workspace-git', label: '工作区原生 Git 工具窗 (DAG / Blame / Diff)...', icon: 'history', run: () => cb.openWorkspaceGit() },
    { id: 'subbar-mpp-lake-stream', label: '数仓 / 云数仓 / ES / Kafka & 时序工作台...', icon: 'database', run: () => cb.openMppLakeStream('mpp') },
    { id: 'subbar-pl-debugger', label: '存储过程 / 函数断点单步调试器...', icon: 'play-outline', run: () => cb.openRoutineProfilerModal('debugger') },
    { id: 'subbar-freeze-tabs', label: '冻结非活跃结果页内存（离屏释放）', icon: 'sliders', run: () => cb.freezeInactiveTabsNow() },
    { kind: 'separator' },
    { kind: 'header', label: '脚本与分屏' },
    { id: 'subbar-archive', label: '存入 SQL / 文档...', icon: 'archive', disabled: !ctx.hasActiveTab, run: () => cb.archiveEditorSql() },
    { id: 'subbar-split', label: ctx.hasSplitTab ? '关闭右侧分屏对比' : '开启右侧分屏对比', icon: 'split', checked: ctx.hasSplitTab, run: () => cb.toggleSplitEditor() },
    { id: 'subbar-split-direction', label: ctx.splitEditorDirection === 'right' ? '切换为上下分屏 (Split Down)' : '切换为左右分屏 (Split Right)', icon: 'split', run: () => cb.toggleSplitDirection() },
    { id: 'subbar-visual-explain', label: '图形化执行计划与火焰图 (Visual Explain)...', icon: 'plan', run: () => cb.openDataGripPowerModal('explain') },
    { id: 'subbar-find-usages', label: '查找数据库与脚本引用 (Alt+F7)...', icon: 'search', run: () => cb.openDataGripPowerModal('usages-rename') },
    { id: 'subbar-sql-generator', label: '多对象 DDL SQL 生成器 (Ctrl+Alt+G)...', icon: 'file-sql', run: () => cb.openDataGripPowerModal('sql-generator') },
    { id: 'subbar-sessions-stream', label: '控制台独立会话管理与大脚本流式执行...', icon: 'sliders', run: () => cb.openDataGripPowerModal('sessions-stream') },
    { id: 'subbar-clipboard-grid', label: '剪贴板历史 / 对比 / 终端表格转虚拟网格 (Ctrl+Shift+V)...', icon: 'copy', run: () => cb.openDataGripPowerModal('clipboard-grid') },
    { id: 'subbar-data-profiling', label: '一键表/结果集数据质量剖析与字段直方图...', icon: 'plan', run: () => cb.openCompetitorOmniModal('profiling') },
    { id: 'subbar-federated-sql', label: '跨实例异构数据库联邦 SQL 查询台...', icon: 'database', run: () => cb.openCompetitorOmniModal('federated') },
    { id: 'subbar-migration-assess', label: '异构数据库国产化迁移语法兼容性评估...', icon: 'sliders', run: () => cb.openCompetitorOmniModal('migration') },
    { id: 'subbar-serverless-lakehouse', label: 'Serverless (Turso/D1) 与远程 Parquet 湖仓直查...', icon: 'external', run: () => cb.openCompetitorOmniModal('lakehouse') },
    { id: 'subbar-local-history', label: '本地版本历史与快照对比...', icon: 'history', disabled: !ctx.hasActiveTab, run: () => cb.openLocalHistory() },
    { id: 'subbar-ai-assist', label: 'AI SQL 智能助手 (生成 / 诊断 / 调优)...', icon: 'sparkle', run: () => cb.openAiSqlAssistant() },
    { id: 'subbar-query-builder', label: '可视化拖拽查询构建器...', icon: 'plan', run: () => cb.openVisualQueryBuilder() },
    { id: 'subbar-profiler', label: 'SQL 耗时火焰图与智能索引顾问...', icon: 'sliders', run: () => cb.openRoutineProfilerModal('profiler') },
    { id: 'subbar-formatter-profile', label: 'SQL 代码格式化风格规范...', icon: 'format', run: () => cb.openSqlFormatterProfile() },
    { id: 'subbar-detach-window', label: '在独立窗口中弹出当前标签...', icon: 'external', disabled: !ctx.hasActiveTab, run: () => cb.detachActiveTab() },
  ];
  if (ctx.canLocateCurrentFile) {
    items.push({ id: 'subbar-locate', label: '在项目脚本树中定位当前文件', icon: 'locate', run: () => cb.locateCurrentFile() });
  }
  if (ctx.astOverallKind) {
    items.push(
      { kind: 'separator' },
      { kind: 'header', label: 'SQL 检查与诊断' },
      {
        id: 'subbar-ast',
        label: 'SQL 静态检查详情',
        icon: 'warning',
        badge: ctx.astWarnCount > 0 ? `${ctx.astOverallKind} · ${ctx.astWarnCount}` : ctx.astOverallKind,
        run: () => cb.openServiceTab('problems'),
      },
    );
  }
  if (ctx.canUseGovernance && !ctx.isMarkdownTab) {
    items.push(
      { kind: 'separator' },
      { kind: 'header', label: '企业治理与工单' },
      {
        id: 'subbar-gov-audit',
        label: ctx.pacerQuickAuditing ? '校验中...' : '服务端规则校验 SQL',
        icon: 'sparkle',
        disabled: ctx.busy || ctx.pacerQuickAuditing || !ctx.hasActiveTab,
        run: () => cb.quickServerAudit(),
      },
      {
        id: 'subbar-gov-ticket',
        label: '打开完整 SQL 工单表单...',
        icon: 'external',
        disabled: ctx.busy || !ctx.hasActiveTab,
        run: () => cb.openPacerTicketSubmit(),
      },
    );
  }
  return items;
}

export function useUltimateParityWorkspace() {
  const sqlNotebookVisible = ref(false);
  const sqlNotebookProfileId = ref('');
  const sqlNotebookDbName = ref('');
  const sqlNotebookInitialSql = ref('');

  const workspaceGitVisible = ref(false);
  const workspaceGitPath = ref('');
  const workspaceGitActiveFile = ref<string | null>(null);

  const mppLakeStreamVisible = ref(false);
  const mppLakeStreamTab = ref<MppLakeStreamTab>('mpp');
  const mppLakeStreamProfileId = ref('');
  const mppLakeStreamDbName = ref('');

  const frozenResultTabCount = ref(0);
  const shedOffscreenRowCount = ref(0);
  const autoFreezeInactiveTabs = ref(true);

  function openSqlNotebook(ctx?: UltimateParityOpenContext) {
    sqlNotebookProfileId.value = ctx?.profileId ?? '';
    sqlNotebookDbName.value = ctx?.dbName ?? '';
    sqlNotebookInitialSql.value = ctx?.sql ?? '';
    sqlNotebookVisible.value = true;
  }

  function openWorkspaceGit(ctx?: UltimateParityOpenContext) {
    workspaceGitPath.value = ctx?.workspacePath ?? '';
    workspaceGitActiveFile.value = ctx?.activeFilePath ?? null;
    workspaceGitVisible.value = true;
  }

  function openMppLakeStream(tab: MppLakeStreamTab = 'mpp', ctx?: UltimateParityOpenContext) {
    mppLakeStreamTab.value = tab;
    mppLakeStreamProfileId.value = ctx?.profileId ?? '';
    mppLakeStreamDbName.value = ctx?.dbName ?? '';
    mppLakeStreamVisible.value = true;
  }

  function freezeInactiveResultTabs<T extends FrozenTabResultLike>(
    tabsRef: Ref<T[]>,
    activeResultTabId: string,
    maxColdRows = 2000,
  ) {
    if (!autoFreezeInactiveTabs.value) {
      return { frozenTabIds: [], shedTabIds: [], totalRowsFrozen: 0, totalRowsShed: 0 };
    }
    const outcome = freezeInactiveResultTabPool(tabsRef.value, activeResultTabId, maxColdRows);
    frozenResultTabCount.value = tabsRef.value.filter(
      (t) => t.id !== activeResultTabId && Array.isArray(t.rows) && Object.isFrozen(t.rows),
    ).length;
    if (outcome.totalRowsShed > 0) {
      shedOffscreenRowCount.value += outcome.totalRowsShed;
    }
    return outcome;
  }

  return {
    sqlNotebookVisible,
    sqlNotebookProfileId,
    sqlNotebookDbName,
    sqlNotebookInitialSql,
    workspaceGitVisible,
    workspaceGitPath,
    workspaceGitActiveFile,
    mppLakeStreamVisible,
    mppLakeStreamTab,
    mppLakeStreamProfileId,
    mppLakeStreamDbName,
    frozenResultTabCount,
    shedOffscreenRowCount,
    autoFreezeInactiveTabs,
    openSqlNotebook,
    openWorkspaceGit,
    openMppLakeStream,
    freezeInactiveResultTabs,
  };
}
