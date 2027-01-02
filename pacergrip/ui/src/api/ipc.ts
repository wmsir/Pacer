import { Channel, invoke as tauriInvoke } from '@tauri-apps/api/core';
import { listen, type UnlistenFn } from '@tauri-apps/api/event';

export interface OhosPlatformInfo {
  platform: 'harmonyos';
  deviceType: string;
  clientId: string;
  appVersion: string;
  dataDir: string;
  exportsDir: string;
  cacheDir: string;
}

interface PacerOhosBridge {
  startCommand: (requestId: string, cmd: string, payloadJson: string) => string;
  invokeCommand: (cmd: string, payloadJson: string) => string;
  pollEvents: () => string;
  getPlatformInfo: () => string;
  setWindowTheme?: (theme: string) => void;
  copyText?: (text: string) => boolean;
  openUrl?: (url: string) => boolean;
  setCanConsumeBack?: (canConsume: boolean) => void;
  startPickPath?: (
    requestId: string,
    kind: string,
    defaultPath: string,
    filtersJson: string,
  ) => string;
  startCommitSavedFile?: (requestId: string, stagedPath: string) => string;
  consumePendingOpenFile?: () => string;
  revokePrivacyConsent?: () => boolean;
  exitApp?: () => void;
}

declare global {
  interface Window {
    __TAURI_INTERNALS__?: unknown;
    __PACER_OHOS__?: PacerOhosBridge;
    __PACER_HANDLE_BACK__?: () => boolean;
  }
}

export type EnvLevel = 'DEV' | 'SIT' | 'UAT' | 'TEST' | 'PROD' | 'UNKNOWN';
export type SqlAccessKind = 'READ_ONLY' | 'WRITE_DML' | 'WRITE_DDL' | 'ADMIN_OR_DCL' | 'UNKNOWN';
export type RiskLevel = 'INFO' | 'MEDIUM' | 'HIGH' | 'CRITICAL';

export interface CapabilityFlags {
  canQuery: boolean;
  canDml: boolean;
  canDdl: boolean;
  canExport: boolean;
  canDryRun: boolean;
  hasMasking: boolean;
  canRollback: boolean;
  canRelease: boolean;
}

export interface SshJumpHop {
  host: string;
  port: number;
  username: string;
  keyFile?: string | null;
}

export interface SshTunnelConfig {
  id?: string | null;
  configName?: string | null;
  host: string;
  port: number;
  username: string;
  authType: string;
  keyFile?: string | null;
  localPort?: number | null;
  enabled: boolean;
  password?: string | null;
  passphrase?: string | null;
  sshJumpHosts?: SshJumpHop[];
  useSshAgent?: boolean;
  proxyUrl?: string | null;
  keepaliveSecs?: number | null;
}

export interface SslConfig {
  enabled: boolean;
  caCert?: string | null;
  clientCert?: string | null;
  clientKey?: string | null;
  mode?: string | null;
  useIdeTruststore?: boolean;
  useSystemTruststore?: boolean;
  clientKeyPasswordSaveMode?: string | null;
}

export interface ConnectionOptionsConfig {
  transactionControl?: string | null;
  switchSchema?: string | null;
  timeZone?: string | null;
  singleSessionMode?: boolean;
  keepAliveEnabled?: boolean;
  keepAliveSec?: number | null;
  autoDisconnectEnabled?: boolean;
  autoDisconnectSec?: number | null;
  startupScript?: string | null;
  autoSync?: boolean;
  introspectionLevel?: string | null;
  queryTimeoutSec?: number | null;
}

export type LocalDriverOverrideMode = 'auto' | 'builtin' | 'jdbc' | 'odbc';

export interface DirectConfig {
  dbType: string | Record<string, string>;
  host?: string | null;
  port?: number | null;
  database?: string | null;
  jdbcUrl: string;
  driverRef?: string | null;
  driverClass?: string | null;
  username?: string | null;
  driverProperties?: Record<string, string>;
  readOnly: boolean;
  ssh?: SshTunnelConfig | null;
  ssl?: SslConfig | null;
  schemaPattern?: string | null;
  objectFilter?: string | null;
  options?: ConnectionOptionsConfig | null;
  connectionType?: 'default' | 'socket' | 'urlOnly' | string | null;
  authType?: 'userPassword' | 'noAuth' | string | null;
  passwordSaveMode?: 'forever' | 'session' | 'never' | string | null;
  socketPath?: string | null;
  hasSavedPassword?: boolean;
  driverOverrideMode?: LocalDriverOverrideMode | string | null;
  externalDriverJar?: string | null;
  externalDriverClass?: string | null;
  odbcDriverName?: string | null;
  odbcConnectionString?: string | null;
  proxyUrl?: string | null;
  cloudAuthType?: string | null;
  colorTag?: string | null;
}

export interface ConnectionFingerprint {
  dbType: string | Record<string, string>;
  host?: string | null;
  port?: number | null;
  database?: string | null;
}

export interface WorkspaceProject {
  id: string;
  name: string;
  description?: string | null;
  color?: string | null;
  rootDir?: string | null;
  createdAt: string;
}

export interface ProjectDraft {
  id?: string | null;
  name: string;
  description?: string | null;
  color?: string | null;
  rootDir?: string | null;
}

export interface ConnectionProfile {
  id: string;
  name: string;
  projectId?: string | null;
  sourceUuid?: string | null;
  dbType: string | Record<string, string>;
  env: EnvLevel;
  color?: string | null;
  comment?: string | null;
  tags: string[];
  resourceGroups: string[];
  capabilities: CapabilityFlags;
  mode: {
    kind: 'direct' | 'hybrid' | 'pacerManaged';
    config: DirectConfig | Record<string, unknown>;
  };
  fingerprint: ConnectionFingerprint;
}

export interface ConnectionDraft {
  id?: string | null;
  projectId?: string | null;
  name: string;
  dbType: string | Record<string, string>;
  host?: string | null;
  port?: number | null;
  database?: string | null;
  jdbcUrl?: string | null;
  username?: string | null;
  env?: EnvLevel;
  color?: string | null;
  readOnly?: boolean;
  comment?: string | null;
  connectionType?: 'default' | 'socket' | 'urlOnly' | string | null;
  authType?: 'userPassword' | 'noAuth' | string | null;
  passwordSaveMode?: 'forever' | 'session' | 'never' | string | null;
  socketPath?: string | null;
  driverProperties?: Record<string, string>;
  sslMode?: string | null;
  ssl?: SslConfig | null;
  ssh?: SshTunnelConfig | null;
  schemaPattern?: string | null;
  objectFilter?: string | null;
  options?: ConnectionOptionsConfig | null;
  preferServerProxy?: boolean | null;
  pacerInstanceId?: number | null;
  driverOverrideMode?: LocalDriverOverrideMode | string | null;
  externalDriverJar?: string | null;
  externalDriverClass?: string | null;
  odbcDriverName?: string | null;
  odbcConnectionString?: string | null;
  proxyUrl?: string | null;
  cloudAuthType?: string | null;
  colorTag?: string | null;
}

export interface DbeaverDiscoveryItem {
  path: string;
  workspaceName: string;
  format: string;
  connectionCount: number;
  hasCredentialsFile: boolean;
}

export interface PingMetrics {
  success: boolean;
  latencyMs: number;
  serverVersion?: string | null;
  message: string;
}

export interface DatabaseMeta {
  name: string;
  charset?: string | null;
  collation?: string | null;
  tableCount?: number | null;
  dataSizeMb?: number | null;
  isSystem: boolean;
  comment?: string | null;
}

export interface TableMeta {
  name: string;
  tableType?: string | null;
  engine?: string | null;
  estimatedRows?: number | null;
  dataSizeKb?: number | null;
  comment?: string | null;
}

export interface ColumnMeta {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  defaultValue?: string | null;
  comment?: string | null;
  maskingRule?: string | null;
}

export interface IndexMeta {
  name: string;
  unique: boolean;
  columns: string[];
  indexType?: string | null;
}

export interface ForeignKeyMeta {
  name: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
  onDelete?: string | null;
  onUpdate?: string | null;
}

export interface RoutineMeta {
  name: string;
  kind: string;
  returnType?: string | null;
  definition?: string | null;
  comment?: string | null;
}

export interface TransactionStatus {
  supported: boolean;
  manualMode: boolean;
  inTransaction: boolean;
  pendingStatements: number;
}

export interface QueryChunk {
  columns: string[];
  rows: Record<string, unknown>[];
  batchIndex: number;
  isLast: boolean;
  maskedColumns: Record<string, string>;
}

export interface QuerySummary {
  success: boolean;
  database: string;
  totalRows: number;
  affectedRows?: number | null;
  isDmlOrDdl: boolean;
  durationMs: number;
  routeNode?: string | null;
  routeDescription?: string | null;
  maskedColumns: Record<string, string>;
  errorMessage?: string | null;
}

export interface ExplainResult {
  success: boolean;
  columns: string[];
  rows: Record<string, unknown>[];
  durationMs: number;
  errorMessage?: string | null;
}

export interface ScriptAnalysis {
  overallKind: SqlAccessKind;
  requiresTicket: boolean;
  totalExpectedRowsHint?: number | null;
  statements: Array<{
    index: number;
    sql: string;
    accessKind: SqlAccessKind;
    statementType: string;
    expectedRowsHint?: number | null;
    warnings: Array<{
      code: string;
      level: RiskLevel;
      message: string;
      statementIndex: number;
    }>;
  }>;
}

export interface QueryHistoryEntry {
  id: string;
  timestamp: string;
  projectId?: string | null;
  profileId: string;
  profileName: string;
  database?: string | null;
  sql: string;
  durationMs: number;
  rowCount: number;
  affectedRows?: number | null;
  success: boolean;
  errorMessage?: string | null;
  pinned?: boolean;
}

export interface ExportResultDto {
  path: string;
  count: number;
  includedPasswords: boolean;
  files: string[];
}

export interface ExtensionMeta {
  id: string;
  name: string;
  version: string;
  kind: 'GOVERNANCE' | 'AI_ASSISTANT' | 'DRIVER' | 'AUTH';
  description: string;
  enabled: boolean;
}

export interface MarkdownSqlBlock {
  index: number;
  language: string;
  startLine: number;
  endLine: number;
  contentStartLine: number;
  contentEndLine: number;
  sql: string;
  title?: string | null;
}

export interface OpenedFileDto {
  path: string;
  name: string;
  content: string;
  encoding: string;
  hasBom: boolean;
  lineEnding: string;
  lineCount: number;
  charCount: number;
  byteSize: number;
  fileKind: 'markdown' | 'sql' | 'json' | 'xml' | 'text' | string;
  sqlBlocks: MarkdownSqlBlock[];
}

export interface FileStatsDto {
  path: string;
  encoding: string;
  hasBom: boolean;
  lineEnding: string;
  lineCount: number;
  charCount: number;
  byteSize: number;
}

export interface WorkspaceFileEntry {
  path: string;
  name: string;
  isDir: boolean;
  size: number;
  extension?: string | null;
}

export function isTauriOnlyRuntime(): boolean {
  return typeof window !== 'undefined' && Boolean(window.__TAURI_INTERNALS__);
}

export function isOhosRuntime(): boolean {
  return typeof window !== 'undefined' && Boolean(window.__PACER_OHOS__);
}

export function isNativeRuntime(): boolean {
  return isTauriOnlyRuntime() || isOhosRuntime();
}

export function isTauriRuntime(): boolean {
  return isNativeRuntime();
}

export function getOhosPlatformInfo(): OhosPlatformInfo | null {
  if (!isOhosRuntime() || !window.__PACER_OHOS__?.getPlatformInfo) {
    return null;
  }
  try {
    const raw = window.__PACER_OHOS__.getPlatformInfo();
    return raw ? (JSON.parse(raw) as OhosPlatformInfo) : null;
  } catch {
    return null;
  }
}

export function isOhosTouchDevice(): boolean {
  const info = getOhosPlatformInfo();
  if (!info) return false;
  const dt = (info.deviceType || '').toLowerCase();
  return dt === 'default' || dt === 'phone' || dt === 'tablet';
}

export function syncOhosWindowTheme(theme: string): void {
  if (isOhosRuntime()) {
    try {
      window.__PACER_OHOS__?.setWindowTheme?.(theme);
    } catch {
      // Ignore host window theme error
    }
  }
}

export function setOhosCanConsumeBack(canConsume: boolean): void {
  if (isOhosRuntime()) {
    try {
      window.__PACER_OHOS__?.setCanConsumeBack?.(canConsume);
    } catch {
      // Ignore host back flag error
    }
  }
}

export function consumeOhosPendingOpenFile(): string | null {
  if (!isOhosRuntime() || !window.__PACER_OHOS__?.consumePendingOpenFile) {
    return null;
  }
  try {
    const path = window.__PACER_OHOS__.consumePendingOpenFile();
    return path && path.trim().length > 0 ? path.trim() : null;
  } catch {
    return null;
  }
}

export function revokeOhosPrivacyConsent(): boolean {
  if (!isOhosRuntime() || !window.__PACER_OHOS__?.revokePrivacyConsent) {
    return false;
  }
  try {
    return Boolean(window.__PACER_OHOS__.revokePrivacyConsent());
  } catch {
    return false;
  }
}

export function exitOhosApp(): void {
  if (isOhosRuntime()) {
    try {
      window.__PACER_OHOS__?.exitApp?.();
    } catch {
      // Ignore
    }
  }
}

export function installOhosClipboardBridge(): void {
  if (!isOhosRuntime() || typeof navigator === 'undefined') return;
  const ohos = window.__PACER_OHOS__;
  if (!ohos?.copyText) return;
  const origWriteText = navigator.clipboard?.writeText?.bind(navigator.clipboard);
  try {
    const bridgeWriteText = async (text: string): Promise<void> => {
      const ok = ohos.copyText?.(text);
      if (ok) return;
      if (origWriteText) {
        await origWriteText(text);
        return;
      }
      throw new Error('鸿蒙系统剪贴板写入失败');
    };
    if (navigator.clipboard) {
      Object.defineProperty(navigator.clipboard, 'writeText', {
        configurable: true,
        value: bridgeWriteText,
      });
    } else {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: { writeText: bridgeWriteText },
      });
    }
  } catch {
    // Ignore read-only clipboard property on restricted engines
  }
}

interface PendingOhosPromise {
  resolve: (data: unknown) => void;
  reject: (err: Error) => void;
}

const ohosPendingCommands = new Map<string, PendingOhosPromise>();
const ohosPendingDialogs = new Map<string, PendingOhosPromise>();
const ohosStreamHandlers = new Map<string, (data: unknown) => void>();
const ohosEventSubscribers = new Map<string, Set<(payload: unknown) => void>>();
let ohosPollTimer: ReturnType<typeof setInterval> | null = null;
let ohosReqSeq = 0;

function nextOhosReqId(prefix: string): string {
  ohosReqSeq += 1;
  return `${prefix}-${Date.now().toString(36)}-${ohosReqSeq}`;
}

function countOhosEventSubscribers(): number {
  let total = 0;
  ohosEventSubscribers.forEach((set) => {
    total += set.size;
  });
  return total;
}

function maybeStopOhosPump(): void {
  if (
    ohosPollTimer !== null &&
    ohosPendingCommands.size === 0 &&
    ohosPendingDialogs.size === 0 &&
    ohosStreamHandlers.size === 0 &&
    countOhosEventSubscribers() === 0
  ) {
    clearInterval(ohosPollTimer);
    ohosPollTimer = null;
  }
}

function drainOhosEvents(): void {
  const raw = window.__PACER_OHOS__?.pollEvents?.();
  if (!raw || raw === '[]') return;
  try {
    const events = JSON.parse(raw) as Array<{ type: string; payload: unknown }>;
    for (const ev of events) {
      if (ev.type === 'stream-event') {
        const p = (ev.payload || {}) as { id?: string; channel?: string; data?: unknown };
        if (p.id) {
          ohosStreamHandlers.get(p.id)?.(p.data);
        }
        continue;
      }
      if (ev.type === 'cmd-result') {
        const p = (ev.payload || {}) as {
          id?: string;
          ok?: boolean;
          data?: unknown;
          error?: string;
        };
        if (p.id && ohosPendingCommands.has(p.id)) {
          const pending = ohosPendingCommands.get(p.id)!;
          ohosPendingCommands.delete(p.id);
          ohosStreamHandlers.delete(p.id);
          if (p.ok) {
            pending.resolve(p.data);
          } else {
            pending.reject(new Error(p.error || '鸿蒙原生命令执行失败'));
          }
          maybeStopOhosPump();
        }
        continue;
      }
      if (ev.type === 'ohos-dialog-result') {
        const p = (ev.payload || {}) as {
          id?: string;
          ok?: boolean;
          path?: string | null;
          error?: string;
        };
        if (p.id && ohosPendingDialogs.has(p.id)) {
          const pending = ohosPendingDialogs.get(p.id)!;
          ohosPendingDialogs.delete(p.id);
          if (p.ok) {
            pending.resolve(p.path ?? null);
          } else {
            pending.reject(new Error(p.error || '鸿蒙文件对话框操作失败'));
          }
          maybeStopOhosPump();
        }
        continue;
      }
      ohosEventSubscribers.get(ev.type)?.forEach((fn) => fn(ev.payload));
    }
  } catch {
    // Ignore malformed event payload
  }
}

function ensureOhosPump(): void {
  if (ohosPollTimer === null && isOhosRuntime()) {
    ohosPollTimer = setInterval(drainOhosEvents, 16);
  }
}

export function onOhosEvent(
  eventType: string,
  handler: (payload: unknown) => void,
): () => void {
  if (!ohosEventSubscribers.has(eventType)) {
    ohosEventSubscribers.set(eventType, new Set());
  }
  ohosEventSubscribers.get(eventType)!.add(handler);
  ensureOhosPump();
  return () => {
    ohosEventSubscribers.get(eventType)?.delete(handler);
    maybeStopOhosPump();
  };
}

function startOhosCommand<T>(
  cmd: string,
  args: Record<string, unknown> = {},
  onStream?: (data: unknown) => void,
): Promise<T> {
  const ohos = window.__PACER_OHOS__;
  if (!ohos) {
    return Promise.reject(new Error('鸿蒙原生运行桥未就绪'));
  }
  if (typeof ohos.startCommand === 'function') {
    return new Promise<T>((resolve, reject) => {
      const reqId = nextOhosReqId('cmd');
      ohosPendingCommands.set(reqId, {
        resolve: resolve as (data: unknown) => void,
        reject,
      });
      if (onStream) {
        ohosStreamHandlers.set(reqId, onStream);
      }
      ensureOhosPump();
      try {
        const ackRaw = ohos.startCommand(reqId, cmd, JSON.stringify(args));
        if (ackRaw) {
          const ack = JSON.parse(ackRaw) as { ok?: boolean; error?: string };
          if (ack.ok === false) {
            ohosPendingCommands.delete(reqId);
            ohosStreamHandlers.delete(reqId);
            maybeStopOhosPump();
            reject(new Error(ack.error || `鸿蒙命令启动失败: ${cmd}`));
          }
        }
      } catch (err) {
        ohosPendingCommands.delete(reqId);
        ohosStreamHandlers.delete(reqId);
        maybeStopOhosPump();
        reject(err instanceof Error ? err : new Error(String(err)));
      }
    });
  }
  try {
    const raw = ohos.invokeCommand(cmd, JSON.stringify(args));
    const parsed = JSON.parse(raw) as { ok?: boolean; data?: T; error?: string };
    if (parsed.ok) {
      return Promise.resolve(parsed.data as T);
    }
    return Promise.reject(new Error(parsed.error || `鸿蒙命令执行失败: ${cmd}`));
  } catch (err) {
    return Promise.reject(err instanceof Error ? err : new Error(String(err)));
  }
}

function runOhosDialog(starter: (reqId: string) => string): Promise<string | null> {
  return new Promise<string | null>((resolve, reject) => {
    const reqId = nextOhosReqId('dlg');
    ohosPendingDialogs.set(reqId, {
      resolve: resolve as (data: unknown) => void,
      reject,
    });
    ensureOhosPump();
    try {
      const ackRaw = starter(reqId);
      if (ackRaw) {
        const ack = JSON.parse(ackRaw) as { ok?: boolean; error?: string };
        if (ack.ok === false) {
          ohosPendingDialogs.delete(reqId);
          maybeStopOhosPump();
          reject(new Error(ack.error || '鸿蒙原生对话框调用失败'));
        }
      }
    } catch (err) {
      ohosPendingDialogs.delete(reqId);
      maybeStopOhosPump();
      reject(err instanceof Error ? err : new Error(String(err)));
    }
  });
}

async function commitOhosSavedFileIfNeeded(path: string): Promise<void> {
  if (!isOhosRuntime() || !window.__PACER_OHOS__?.startCommitSavedFile || !path) {
    return;
  }
  await runOhosDialog((reqId) => window.__PACER_OHOS__!.startCommitSavedFile!(reqId, path));
}

async function invoke<T>(cmd: string, args: Record<string, unknown> = {}): Promise<T> {
  if (isTauriOnlyRuntime()) {
    return tauriInvoke<T>(cmd, args);
  }
  if (isOhosRuntime()) {
    return startOhosCommand<T>(cmd, args);
  }
  throw new Error('当前运行在纯浏览器视图，请运行桌面端或鸿蒙客户端以启用原生 SQL 驱动与文件系统能力。');
}

function assertTauri(): void {
  if (!isNativeRuntime()) {
    throw new Error('当前运行在纯浏览器视图，请运行桌面端或鸿蒙客户端以启用原生 SQL 驱动与文件系统能力。');
  }
}

interface DialogFilterArg {
  name: string;
  extensions: string[];
}

async function pickViaBackendDialog(
  kind: 'openFile' | 'openTextFile' | 'openDir' | 'saveFile',
  defaultPath?: string,
  filters?: DialogFilterArg[],
): Promise<string | null> {
  assertTauri();
  if (isOhosRuntime()) {
    const ohos = window.__PACER_OHOS__;
    if (!ohos?.startPickPath) {
      throw new Error('当前鸿蒙宿主未提供系统文件选择器桥接');
    }
    return runOhosDialog((reqId) =>
      ohos.startPickPath!(
        reqId,
        kind,
        defaultPath ?? '',
        JSON.stringify(filters ?? []),
      ),
    );
  }
  return tauriInvoke<string | null>('pick_dialog_path_cmd', {
    kind,
    defaultPath: defaultPath ?? null,
    filters: filters ?? null,
  });
}

export async function pickTextFileToOpen(defaultPath?: string): Promise<string | null> {
  return pickViaBackendDialog('openTextFile', defaultPath, [
    { name: 'SQL & Markdown', extensions: ['md', 'markdown', 'sql', 'ddl', 'dml', 'txt'] },
    { name: 'Markdown', extensions: ['md', 'markdown', 'mdx'] },
    { name: 'SQL 脚本', extensions: ['sql', 'ddl', 'dml', 'psql'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickDirectoryToMount(defaultPath?: string): Promise<string | null> {
  return pickViaBackendDialog('openDir', defaultPath);
}

export async function pickSaveFilePath(defaultPath?: string): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    { name: 'SQL / Markdown', extensions: ['sql', 'md', 'txt'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickDbeaverImportFile(): Promise<string | null> {
  return pickViaBackendDialog('openFile', undefined, [
    { name: 'Pacer / DBeaver Connections', extensions: ['pacer-conn', 'json', 'dbp', 'zip', 'xml'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickPacerBundleFile(): Promise<string | null> {
  return pickViaBackendDialog('openFile', undefined, [
    { name: 'Pacer 连接迁移包 (.pacer-conn)', extensions: ['pacer-conn', 'json'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickSavePacerBundlePath(
  defaultPath = 'pacer-connections.pacer-conn',
): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    { name: 'Pacer 连接迁移包 (.pacer-conn)', extensions: ['pacer-conn'] },
  ]);
}

export async function pickDbeaverFolder(): Promise<string | null> {
  return pickViaBackendDialog('openDir');
}

export async function pickSaveDbeaverDbpPath(
  defaultPath = 'pacer-dbeaver-export.dbp',
): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    { name: 'DBeaver Project Archive (.dbp)', extensions: ['dbp', 'zip'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickSaveXlsxPath(defaultPath = 'export.xlsx'): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    { name: 'Excel 工作簿 (.xlsx)', extensions: ['xlsx'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickExportFolderPath(): Promise<string | null> {
  return pickViaBackendDialog('openDir');
}

export async function pickCertificateOrKeyFile(
  kind: 'cert' | 'key' = 'cert',
): Promise<string | null> {
  return pickViaBackendDialog('openFile', undefined, [
    {
      name: kind === 'key' ? 'Private Key / Identity Files' : 'Certificates / PEM Files',
      extensions: ['pem', 'crt', 'cer', 'key', 'p12', 'pfx', 'ppk'],
    },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickDataImportFile(): Promise<string | null> {
  return pickViaBackendDialog('openFile', undefined, [
    { name: 'Excel / CSV / TSV / JSON Data', extensions: ['xlsx', 'csv', 'tsv', 'json', 'txt'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickQueryExportPath(
  defaultPath: string,
  format: 'csv' | 'xlsx' | 'json',
): Promise<string | null> {
  const filter =
    format === 'xlsx'
      ? { name: 'Excel 工作簿 (.xlsx)', extensions: ['xlsx'] }
      : format === 'csv'
        ? { name: 'CSV 表格 (.csv)', extensions: ['csv'] }
        : { name: 'JSON 数据 (.json)', extensions: ['json'] };
  return pickViaBackendDialog('saveFile', defaultPath, [
    filter,
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickSaveSqlDumpPath(defaultPath = 'dump.sql'): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    { name: 'SQL 转储文件 (.sql)', extensions: ['sql'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickSqlScriptFile(): Promise<string | null> {
  return pickViaBackendDialog('openFile', undefined, [
    { name: 'SQL 脚本文件 (.sql)', extensions: ['sql', 'txt'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function pickSaveDocPath(
  defaultPath: string,
  format: 'md' | 'html',
): Promise<string | null> {
  return pickViaBackendDialog('saveFile', defaultPath, [
    format === 'html'
      ? { name: 'HTML 数据字典 (.html)', extensions: ['html', 'htm'] }
      : { name: 'Markdown 数据字典 (.md)', extensions: ['md'] },
    { name: '所有文件', extensions: ['*'] },
  ]);
}

export async function listProjects(): Promise<WorkspaceProject[]> {
  assertTauri();
  return invoke('list_projects_cmd');
}

export async function saveProject(draft: ProjectDraft): Promise<WorkspaceProject> {
  assertTauri();
  return invoke('save_project_cmd', { draft });
}

export async function deleteProject(projectId: string): Promise<WorkspaceProject[]> {
  assertTauri();
  return invoke('delete_project_cmd', { projectId });
}

export async function ensureProjectScriptsDir(projectId: string): Promise<WorkspaceProject> {
  if (!isNativeRuntime()) {
    return previewEnsureProjectScriptsDir(projectId);
  }
  return invoke('ensure_project_scripts_dir_cmd', { projectId });
}

export async function bindProjectRootDir(
  projectId: string,
  dirPath: string | null,
): Promise<WorkspaceProject> {
  if (!isNativeRuntime()) {
    return previewBindProjectRootDir(projectId, dirPath);
  }
  return invoke('bind_project_root_dir_cmd', { projectId, dirPath });
}

export async function assignConnectionProject(
  profileId: string,
  projectId: string,
): Promise<ConnectionProfile> {
  assertTauri();
  return invoke('assign_connection_project_cmd', { profileId, projectId });
}

export async function listConnections(): Promise<ConnectionProfile[]> {
  assertTauri();
  return invoke('list_connections');
}

export async function saveConnection(
  draft: ConnectionDraft,
  password?: string | null,
): Promise<ConnectionProfile> {
  assertTauri();
  return invoke('save_connection', { draft, password: password ?? null });
}

export async function deleteConnection(profileId: string): Promise<void> {
  assertTauri();
  return invoke('delete_connection', { profileId });
}

export async function testConnection(
  profileId: string,
  password?: string | null,
): Promise<PingMetrics> {
  assertTauri();
  return invoke('test_connection_cmd', { profileId, password: password ?? null });
}

export async function testConnectionDraft(
  draft: ConnectionDraft,
  password?: string | null,
): Promise<PingMetrics> {
  assertTauri();
  return invoke('test_connection_draft_cmd', { draft, password: password ?? null });
}

export async function createDemoSqliteConnection(
  projectId?: string | null,
): Promise<ConnectionProfile> {
  assertTauri();
  return invoke('create_demo_sqlite_connection', { projectId: projectId ?? null });
}

export async function discoverDbeaver(): Promise<DbeaverDiscoveryItem[]> {
  if (!isTauriRuntime()) return [];
  return invoke('discover_dbeaver_cmd');
}

export async function importDbeaverPath(
  path: string,
  includePasswords = true,
  projectId?: string | null,
): Promise<ConnectionProfile[]> {
  assertTauri();
  return invoke('import_dbeaver_path_cmd', {
    path,
    includePasswords,
    projectId: projectId ?? null,
  });
}

export async function importDbeaverText(
  text: string,
  projectId?: string | null,
): Promise<ConnectionProfile[]> {
  assertTauri();
  return invoke('import_dbeaver_text_cmd', { text, projectId: projectId ?? null });
}

export async function exportDbeaverJson(profileIds?: string[]): Promise<string> {
  assertTauri();
  return invoke('export_dbeaver_json_cmd', { profileIds: profileIds ?? null });
}

export async function exportDbeaverDbp(
  path: string,
  includePasswords = true,
  profileIds?: string[],
): Promise<ExportResultDto> {
  assertTauri();
  const res = await invoke<ExportResultDto>('export_dbeaver_dbp_cmd', {
    path,
    includePasswords,
    profileIds: profileIds ?? null,
  });
  await commitOhosSavedFileIfNeeded(path);
  return res;
}

export async function exportDbeaverFolder(
  dirPath: string,
  includePasswords = true,
  profileIds?: string[],
): Promise<ExportResultDto> {
  assertTauri();
  return invoke('export_dbeaver_folder_cmd', {
    dirPath,
    includePasswords,
    profileIds: profileIds ?? null,
  });
}

export async function exportConnectionsXlsx(
  path: string,
  includePasswords = false,
  profileIds?: string[],
): Promise<ExportResultDto> {
  assertTauri();
  const res = await invoke<ExportResultDto>('export_connections_xlsx_cmd', {
    path,
    includePasswords,
    profileIds: profileIds ?? null,
  });
  await commitOhosSavedFileIfNeeded(path);
  return res;
}

export async function exportRowsXlsx(
  path: string,
  sheetName: string,
  columns: string[],
  rows: Record<string, unknown>[],
): Promise<number> {
  assertTauri();
  const res = await invoke<number>('export_rows_xlsx_cmd', {
    path,
    sheetName,
    columns,
    rows,
  });
  await commitOhosSavedFileIfNeeded(path);
  return res;
}

export async function listDatabases(
  profileId: string,
  password?: string | null,
): Promise<DatabaseMeta[]> {
  assertTauri();
  return invoke('list_databases_cmd', { profileId, password: password ?? null });
}

export async function listDatabasesDraft(
  draft: ConnectionDraft,
  password?: string | null,
): Promise<DatabaseMeta[]> {
  assertTauri();
  return invoke('list_databases_draft_cmd', { draft, password: password ?? null });
}

export async function listTables(profileId: string, dbName: string): Promise<TableMeta[]> {
  assertTauri();
  return invoke('list_tables_cmd', { profileId, dbName });
}

export async function listColumns(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<ColumnMeta[]> {
  assertTauri();
  return invoke('list_columns_cmd', { profileId, dbName, tableName });
}

export async function listIndexes(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<IndexMeta[]> {
  assertTauri();
  return invoke('list_indexes_cmd', { profileId, dbName, tableName });
}

export async function listForeignKeys(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<ForeignKeyMeta[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_foreign_keys_cmd', { profileId, dbName, tableName });
}

export async function listRoutines(
  profileId: string,
  dbName: string,
): Promise<RoutineMeta[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_routines_cmd', { profileId, dbName });
}

export async function cancelQuery(queryId: string): Promise<boolean> {
  if (!isTauriRuntime()) return false;
  return invoke('cancel_query_cmd', { queryId });
}

export async function disconnectConnection(profileId: string): Promise<boolean> {
  if (!isTauriRuntime()) return false;
  return invoke('disconnect_connection_cmd', { profileId });
}

export async function listActiveConnections(): Promise<string[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_active_connections_cmd');
}

export async function getTransactionStatus(
  profileId: string,
  sessionId?: string | null,
): Promise<TransactionStatus> {
  if (!isTauriRuntime()) {
    return { supported: false, manualMode: false, inTransaction: false, pendingStatements: 0 };
  }
  return invoke('get_transaction_status_cmd', { profileId, sessionId: sessionId ?? null });
}

export async function setTransactionMode(
  profileId: string,
  manual: boolean,
  sessionId?: string | null,
): Promise<TransactionStatus> {
  assertTauri();
  return invoke('set_transaction_mode_cmd', { profileId, manual, sessionId: sessionId ?? null });
}

export async function commitTransaction(
  profileId: string,
  sessionId?: string | null,
): Promise<TransactionStatus> {
  assertTauri();
  return invoke('commit_transaction_cmd', { profileId, sessionId: sessionId ?? null });
}

export async function rollbackTransaction(
  profileId: string,
  sessionId?: string | null,
): Promise<TransactionStatus> {
  assertTauri();
  return invoke('rollback_transaction_cmd', { profileId, sessionId: sessionId ?? null });
}

export async function getTableDdl(
  profileId: string,
  dbName: string,
  tableName: string,
): Promise<string> {
  assertTauri();
  return invoke('get_table_ddl_cmd', { profileId, dbName, tableName });
}

export async function executeSql(
  profileId: string,
  dbName: string | null,
  sql: string,
  limit: number | null,
  onData: (chunk: QueryChunk) => void,
  queryId?: string,
  timeoutSec?: number | null,
  skipHistory?: boolean,
  sessionId?: string | null,
): Promise<QuerySummary> {
  assertTauri();
  if (isOhosRuntime()) {
    return startOhosCommand<QuerySummary>(
      'execute_sql_cmd',
      {
        profileId,
        dbName,
        sql,
        limit,
        queryId: queryId ?? null,
        timeoutSec: timeoutSec ?? null,
        skipHistory: skipHistory ?? false,
        sessionId: sessionId ?? null,
      },
      (chunk) => {
        if (chunk) {
          onData(chunk as QueryChunk);
        }
      },
    );
  }

  const onChunk = new Channel<QueryChunk>();
  let sawLastChunk = false;
  let receivedRows = 0;
  let resolveLastChunk: (() => void) | null = null;
  const lastChunkDone = new Promise<void>((resolve) => {
    resolveLastChunk = resolve;
  });

  onChunk.onmessage = (chunk) => {
    receivedRows += chunk.rows?.length ?? 0;
    onData(chunk);
    if (chunk.isLast && !sawLastChunk) {
      sawLastChunk = true;
      resolveLastChunk?.();
    }
  };

  const summary = await tauriInvoke<QuerySummary>('execute_sql_cmd', {
    profileId,
    dbName,
    sql,
    limit,
    queryId: queryId ?? null,
    timeoutSec: timeoutSec ?? null,
    skipHistory: skipHistory ?? false,
    sessionId: sessionId ?? null,
    onChunk,
  });

  // Guard against WebView2 Channel message delivery arriving slightly after command return on wide tables.
  if (
    !sawLastChunk &&
    summary.success &&
    !summary.isDmlOrDdl &&
    (summary.totalRows > receivedRows || summary.totalRows === 0)
  ) {
    await Promise.race([
      lastChunkDone,
      new Promise<void>((resolve) => {
        setTimeout(resolve, 1500);
      }),
    ]);
  }
  return summary;
}

export async function explainSql(
  profileId: string,
  dbName: string,
  sql: string,
): Promise<ExplainResult> {
  assertTauri();
  return invoke('explain_sql_cmd', { profileId, dbName, sql });
}

export async function analyzeSql(
  sql: string,
  dbType: string | Record<string, string>,
): Promise<ScriptAnalysis> {
  if (!isTauriRuntime()) {
    return {
      overallKind: 'READ_ONLY',
      requiresTicket: false,
      statements: [],
      totalExpectedRowsHint: null,
    };
  }
  return invoke('analyze_sql_cmd', { sql, dbType });
}

export async function formatSql(sql: string): Promise<string> {
  if (!isTauriRuntime()) return sql;
  return invoke('format_sql_cmd', { sql });
}

export async function extractStatementAtCursor(
  sql: string,
  cursorOffset: number,
): Promise<string | null> {
  if (!isTauriRuntime()) return sql;
  return invoke('extract_statement_at_cursor_cmd', { sql, cursorOffset });
}

export async function extractMarkdownSqlBlocks(content: string): Promise<MarkdownSqlBlock[]> {
  if (!isTauriRuntime()) return [];
  return invoke('extract_markdown_sql_blocks_cmd', { content });
}

export async function openTextFile(
  path: string,
  encodingOverride?: string | null,
): Promise<OpenedFileDto> {
  if (!isNativeRuntime()) {
    return previewOpenTextFile(path);
  }
  return invoke('open_text_file_cmd', {
    path,
    encodingOverride: encodingOverride ?? null,
  });
}

export async function saveTextFile(
  path: string,
  content: string,
  encoding: string,
  lineEnding: string,
  withBom: boolean,
): Promise<FileStatsDto> {
  if (!isNativeRuntime()) {
    return previewSaveTextFile(path, content, encoding, lineEnding, withBom);
  }
  const stats = await invoke<FileStatsDto>('save_text_file_cmd', {
    path,
    content,
    encoding,
    lineEnding,
    withBom,
  });
  await commitOhosSavedFileIfNeeded(path);
  return stats;
}

export async function listWorkspaceFiles(dirPath: string): Promise<WorkspaceFileEntry[]> {
  if (!isNativeRuntime()) {
    return previewListWorkspaceFiles(dirPath);
  }
  return invoke('list_workspace_files_cmd', { dirPath });
}

export async function createWorkspaceFile(
  parentDir: string,
  fileName: string,
  initialContent?: string | null,
): Promise<OpenedFileDto> {
  if (!isNativeRuntime()) {
    return previewCreateWorkspaceFile(parentDir, fileName, initialContent ?? '');
  }
  return invoke('create_workspace_file_cmd', {
    parentDir,
    fileName,
    initialContent: initialContent ?? null,
  });
}

export async function createWorkspaceDir(
  parentDir: string,
  dirName: string,
): Promise<WorkspaceFileEntry> {
  if (!isNativeRuntime()) {
    return previewCreateWorkspaceDir(parentDir, dirName);
  }
  return invoke('create_workspace_dir_cmd', { parentDir, dirName });
}

export async function renameWorkspaceEntry(
  oldPath: string,
  newName: string,
): Promise<WorkspaceFileEntry> {
  if (!isNativeRuntime()) {
    return previewRenameWorkspaceEntry(oldPath, newName);
  }
  return invoke('rename_workspace_entry_cmd', { oldPath, newName });
}

export async function duplicateWorkspaceFile(
  sourcePath: string,
  newName?: string | null,
): Promise<OpenedFileDto> {
  if (!isNativeRuntime()) {
    return previewDuplicateWorkspaceFile(sourcePath, newName ?? null);
  }
  return invoke('duplicate_workspace_file_cmd', {
    sourcePath,
    newName: newName ?? null,
  });
}

export async function deleteWorkspaceEntry(
  targetPath: string,
  recursive = false,
): Promise<void> {
  if (!isNativeRuntime()) {
    previewDeleteWorkspaceEntry(targetPath, recursive);
    return;
  }
  return invoke('delete_workspace_entry_cmd', { targetPath, recursive });
}

// ==================== Browser Preview Virtual Project Scripts FS ====================
// Used strictly when running outside native desktop/HarmonyOS hosts (e.g. Vite UI preview).

const PREVIEW_DEFAULT_SCRIPTS_ROOT = '/pacer-workspace/projects/default/scripts';

interface PreviewFsNode {
  isDir: boolean;
  content: string;
}

const previewFsStore = new Map<string, PreviewFsNode>([
  [PREVIEW_DEFAULT_SCRIPTS_ROOT, { isDir: true, content: '' }],
  [
    `${PREVIEW_DEFAULT_SCRIPTS_ROOT}/01_daily_orders.sql`,
    {
      isDir: false,
      content:
        '-- 项目日常订单巡检脚本\nSELECT status, COUNT(*) AS order_cnt, SUM(amount) AS total_amount\nFROM orders\nGROUP BY status\nORDER BY order_cnt DESC;\n',
    },
  ],
  [
    `${PREVIEW_DEFAULT_SCRIPTS_ROOT}/02_user_growth.sql`,
    {
      isDir: false,
      content:
        '-- 近 7 日活跃用户统计\nSELECT DATE(created_at) AS biz_date, COUNT(*) AS active_users\nFROM users\nGROUP BY DATE(created_at)\nORDER BY biz_date DESC\nLIMIT 7;\n',
    },
  ],
  [
    `${PREVIEW_DEFAULT_SCRIPTS_ROOT}/README.md`,
    {
      isDir: false,
      content:
        '# 项目脚本说明\n\n在右侧「项目脚本」面板中，可直接新建、重命名、复制或删除 SQL 与 Markdown 脚本。\n\n```sql\nSELECT 1 AS health_check;\n```\n',
    },
  ],
  [`${PREVIEW_DEFAULT_SCRIPTS_ROOT}/reports`, { isDir: true, content: '' }],
  [
    `${PREVIEW_DEFAULT_SCRIPTS_ROOT}/reports/weekly_kpi.sql`,
    {
      isDir: false,
      content: '-- 周度经营指标汇总\nSELECT region, SUM(gmv) AS gmv_total\nFROM sales_summary\nGROUP BY region;\n',
    },
  ],
]);

function previewNorm(p: string): string {
  return p.replace(/\\/g, '/').replace(/\/+$/, '') || '/';
}

function previewInferKind(path: string): string {
  const low = path.toLowerCase();
  if (low.endsWith('.md') || low.endsWith('.markdown')) return 'markdown';
  if (low.endsWith('.sql') || low.endsWith('.ddl') || low.endsWith('.dml')) return 'sql';
  if (low.endsWith('.json')) return 'json';
  return 'text';
}

function previewBuildOpenedDto(path: string, content: string): OpenedFileDto {
  const norm = previewNorm(path);
  const name = norm.split('/').pop() || 'script.sql';
  const lines = content ? content.split('\n').length : 1;
  return {
    path: norm,
    name,
    content,
    encoding: 'UTF-8',
    hasBom: false,
    lineEnding: 'LF',
    lineCount: lines,
    charCount: content.length,
    byteSize: new TextEncoder().encode(content).length,
    fileKind: previewInferKind(norm),
    sqlBlocks: [],
  };
}

function previewEnsureProjectScriptsDir(projectId: string): WorkspaceProject {
  const safeId = projectId.replace(/[^a-zA-Z0-9_-]/g, '_') || 'default';
  const root = `/pacer-workspace/projects/${safeId}/scripts`;
  if (!previewFsStore.has(root)) {
    previewFsStore.set(root, { isDir: true, content: '' });
    previewFsStore.set(`${root}/01_scratch.sql`, {
      isDir: false,
      content: '-- 新建项目默认脚本\nSELECT 1 AS status;\n',
    });
  }
  return {
    id: projectId,
    name: projectId === 'default' ? '默认项目' : projectId,
    description: null,
    color: '#1a73e8',
    rootDir: root,
    createdAt: new Date().toISOString().slice(0, 19).replace('T', ' '),
  };
}

function previewBindProjectRootDir(
  projectId: string,
  dirPath: string | null,
): WorkspaceProject {
  const root = dirPath?.trim() ? previewNorm(dirPath.trim()) : null;
  if (root && !previewFsStore.has(root)) {
    previewFsStore.set(root, { isDir: true, content: '' });
  }
  return {
    id: projectId,
    name: projectId === 'default' ? '默认项目' : projectId,
    description: null,
    color: '#1a73e8',
    rootDir: root,
    createdAt: new Date().toISOString().slice(0, 19).replace('T', ' '),
  };
}

function previewListWorkspaceFiles(dirPath: string): WorkspaceFileEntry[] {
  const base = previewNorm(dirPath);
  const prefix = `${base}/`;
  const entries: WorkspaceFileEntry[] = [];
  for (const [k, node] of previewFsStore.entries()) {
    if (!k.startsWith(prefix)) continue;
    const rest = k.slice(prefix.length);
    if (!rest || rest.includes('/')) continue;
    const dot = rest.lastIndexOf('.');
    entries.push({
      path: k,
      name: rest,
      isDir: node.isDir,
      size: node.isDir ? 0 : new TextEncoder().encode(node.content).length,
      extension: node.isDir || dot <= 0 ? null : rest.slice(dot + 1).toLowerCase(),
    });
  }
  entries.sort((a, b) =>
    a.isDir === b.isDir ? a.name.localeCompare(b.name) : a.isDir ? -1 : 1,
  );
  return entries;
}

function previewOpenTextFile(path: string): OpenedFileDto {
  const norm = previewNorm(path);
  const node = previewFsStore.get(norm);
  if (!node || node.isDir) {
    throw new Error(`文件不存在: ${norm}`);
  }
  return previewBuildOpenedDto(norm, node.content);
}

function previewSaveTextFile(
  path: string,
  content: string,
  encoding: string,
  lineEnding: string,
  withBom: boolean,
): FileStatsDto {
  const norm = previewNorm(path);
  previewFsStore.set(norm, { isDir: false, content });
  return {
    path: norm,
    encoding: encoding || 'UTF-8',
    hasBom: withBom,
    lineEnding: lineEnding === 'CRLF' ? 'CRLF' : 'LF',
    lineCount: content ? content.split('\n').length : 1,
    charCount: content.length,
    byteSize: new TextEncoder().encode(content).length,
  };
}

function previewCreateWorkspaceFile(
  parentDir: string,
  fileName: string,
  initialContent: string,
): OpenedFileDto {
  const target = `${previewNorm(parentDir)}/${fileName.trim()}`;
  if (previewFsStore.has(target)) {
    throw new Error(`文件已存在: ${fileName.trim()}`);
  }
  previewFsStore.set(target, { isDir: false, content: initialContent });
  return previewBuildOpenedDto(target, initialContent);
}

function previewCreateWorkspaceDir(
  parentDir: string,
  dirName: string,
): WorkspaceFileEntry {
  const name = dirName.trim();
  const target = `${previewNorm(parentDir)}/${name}`;
  if (previewFsStore.has(target)) {
    throw new Error(`目录或文件已存在: ${name}`);
  }
  previewFsStore.set(target, { isDir: true, content: '' });
  return { path: target, name, isDir: true, size: 0, extension: null };
}

function previewRenameWorkspaceEntry(
  oldPath: string,
  newName: string,
): WorkspaceFileEntry {
  const oldNorm = previewNorm(oldPath);
  const node = previewFsStore.get(oldNorm);
  if (!node) throw new Error(`路径不存在: ${oldNorm}`);
  const parent = oldNorm.slice(0, oldNorm.lastIndexOf('/'));
  const target = `${parent}/${newName.trim()}`;
  if (target !== oldNorm && previewFsStore.has(target)) {
    throw new Error(`目标名称已存在: ${newName.trim()}`);
  }
  const updates: Array<[string, string, PreviewFsNode]> = [];
  for (const [k, v] of previewFsStore.entries()) {
    if (k === oldNorm) {
      updates.push([k, target, v]);
    } else if (k.startsWith(`${oldNorm}/`)) {
      updates.push([k, `${target}${k.slice(oldNorm.length)}`, v]);
    }
  }
  for (const [oldK] of updates) previewFsStore.delete(oldK);
  for (const [, newK, v] of updates) previewFsStore.set(newK, v);
  const dot = newName.trim().lastIndexOf('.');
  return {
    path: target,
    name: newName.trim(),
    isDir: node.isDir,
    size: node.isDir ? 0 : new TextEncoder().encode(node.content).length,
    extension: node.isDir || dot <= 0 ? null : newName.trim().slice(dot + 1).toLowerCase(),
  };
}

function previewDuplicateWorkspaceFile(
  sourcePath: string,
  newName: string | null,
): OpenedFileDto {
  const srcNorm = previewNorm(sourcePath);
  const node = previewFsStore.get(srcNorm);
  if (!node || node.isDir) throw new Error('仅支持复制文件');
  const parent = srcNorm.slice(0, srcNorm.lastIndexOf('/'));
  const base = srcNorm.split('/').pop() || 'script.sql';
  const dot = base.lastIndexOf('.');
  const stem = dot > 0 ? base.slice(0, dot) : base;
  const ext = dot > 0 ? base.slice(dot) : '';
  let candidate = newName?.trim() || `${stem}_copy${ext}`;
  let idx = 2;
  while (previewFsStore.has(`${parent}/${candidate}`)) {
    candidate = `${stem}_copy${idx}${ext}`;
    idx += 1;
  }
  const target = `${parent}/${candidate}`;
  previewFsStore.set(target, { isDir: false, content: node.content });
  return previewBuildOpenedDto(target, node.content);
}

function previewDeleteWorkspaceEntry(targetPath: string, recursive: boolean): void {
  const norm = previewNorm(targetPath);
  const node = previewFsStore.get(norm);
  if (!node) throw new Error(`路径不存在: ${norm}`);
  if (node.isDir && !recursive) {
    for (const k of previewFsStore.keys()) {
      if (k.startsWith(`${norm}/`)) {
        throw new Error('目录非空，请确认递归删除');
      }
    }
  }
  for (const k of [...previewFsStore.keys()]) {
    if (k === norm || k.startsWith(`${norm}/`)) {
      previewFsStore.delete(k);
    }
  }
}

export function getPreviewDefaultScriptsRoot(): string {
  return PREVIEW_DEFAULT_SCRIPTS_ROOT;
}

export async function createDemoMarkdownFile(): Promise<OpenedFileDto> {
  assertTauri();
  return invoke('create_demo_markdown_file_cmd');
}

export async function revealInExplorer(path: string): Promise<void> {
  assertTauri();
  return invoke('reveal_in_explorer_cmd', { path });
}

export async function listQueryHistory(): Promise<QueryHistoryEntry[]> {
  assertTauri();
  return invoke('list_query_history_cmd');
}

export async function listExtensions(): Promise<ExtensionMeta[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_extensions_cmd');
}

export interface WorkspaceInfoDto {
  workspaceDir: string;
  consolesDir: string;
  pluginsDir: string;
  isPortable: boolean;
  appVersion?: string;
}

export interface UpdateCheckResultDto {
  currentVersion: string;
  latestVersion: string;
  minVersion: string;
  hasUpdate: boolean;
  forceUpdate: boolean;
  downloadUrl: string;
  releaseNotes: string;
  publishedAt: string;
  source: 'server' | 'official-mirror' | 'offline' | string;
  serverReported: boolean;
  serverUrl: string;
  reportedIp?: string | null;
  localIp?: string | null;
  installId: string;
  checkedAt: string;
  error?: string | null;
}

export interface PluginSnippetItem {
  title: string;
  category?: string | null;
  sql: string;
}

export interface PluginSqlRule {
  code: string;
  level: string;
  pattern: string;
  message: string;
}

export interface GovernanceResponseMapping {
  ticketIdPath?: string | null;
  ticketUrlTemplate?: string | null;
  messagePath?: string | null;
  errorMessagePath?: string | null;
  successCodePath?: string | null;
  successCodeValues?: string[];
  listItemsPath?: string | null;
  itemIdPath?: string | null;
  itemTitlePath?: string | null;
  itemStatusPath?: string | null;
  itemInstancePath?: string | null;
  itemDbPath?: string | null;
  itemEnvPath?: string | null;
  itemSqlPath?: string | null;
  itemCreatorPath?: string | null;
  itemTimePath?: string | null;
  auditViolationsPath?: string | null;
  violationLevelPath?: string | null;
  violationRulePath?: string | null;
  violationMessagePath?: string | null;
  instancesListPath?: string | null;
  instanceIdPath?: string | null;
  instanceNamePath?: string | null;
  instanceDbTypePath?: string | null;
  groupsListPath?: string | null;
  groupIdPath?: string | null;
  groupNamePath?: string | null;
}

export type GovernanceAuthType = 'login-token' | 'static-token' | 'api-key' | 'basic' | 'none';

export interface GovernanceProviderConfig {
  kind: 'pacer' | 'http-webhook' | string;
  preset?: 'pacer' | 'archery' | 'yearning' | 'sqle' | 'bytebase' | 'custom-http' | string | null;
  displayName: string;
  serverUrl: string;
  webConsoleUrl?: string | null;
  tenantId?: string | null;
  allowInsecureLanHttp?: boolean;
  authType?: GovernanceAuthType | string;
  loginPath?: string | null;
  loginMethod?: string | null;
  refreshPath?: string | null;
  instancesPath?: string | null;
  groupsPath?: string | null;
  auditPath?: string | null;
  auditMethod?: string | null;
  submitPath?: string | null;
  submitMethod?: string | null;
  submitContentType?: 'json' | 'form' | string;
  listTicketsPath?: string | null;
  listTicketsMethod?: string | null;
  ticketDetailPath?: string | null;
  recordChangePath?: string | null;
  authHeaderName?: string;
  authScheme?: string;
  tokenJsonPath?: string;
  refreshTokenJsonPath?: string | null;
  extraHeaders?: Record<string, string>;
  loginBodyTemplate?: Record<string, unknown> | null;
  refreshBodyTemplate?: Record<string, unknown> | null;
  auditBodyTemplate?: Record<string, unknown> | null;
  submitBodyTemplate?: Record<string, unknown> | null;
  recordBodyTemplate?: Record<string, unknown> | null;
  defaultFields?: Record<string, unknown>;
  connectionBindings?: Record<string, Record<string, unknown>>;
  responseMapping?: GovernanceResponseMapping | null;
  defaultReasonTemplate?: string | null;
  defaultTicketType?: string | null;
  autoApproveEnvs?: string[];
  autoRecordNonProdDirect?: boolean;
}

export function isThirdPartyGovernancePlugin(
  plg: LocalPluginManifest | null | undefined,
): plg is LocalPluginManifest {
  if (!plg?.enabled || !plg.governanceProvider) return false;
  return plg.governanceProvider.kind !== 'pacer';
}

export interface LocalPluginManifest {
  id: string;
  name: string;
  version: string;
  author?: string | null;
  description: string;
  enabled: boolean;
  snippets: PluginSnippetItem[];
  sqlRules: PluginSqlRule[];
  governanceProvider?: GovernanceProviderConfig | null;
  manifestPath: string;
}

export async function getWorkspaceInfo(): Promise<WorkspaceInfoDto | null> {
  if (!isTauriRuntime()) return null;
  return invoke('get_workspace_info_cmd');
}

export async function checkAppUpdate(options?: {
  serverUrl?: string;
  locale?: string;
  trigger?: 'startup' | 'manual' | string;
}): Promise<UpdateCheckResultDto | null> {
  if (!isTauriRuntime()) return null;
  return invoke('check_app_update_cmd', {
    serverUrl: options?.serverUrl ?? null,
    locale: options?.locale ?? null,
    trigger: options?.trigger ?? 'startup',
  });
}

export async function openExternalUrl(url: string): Promise<void> {
  if (isOhosRuntime() && window.__PACER_OHOS__?.openUrl) {
    window.__PACER_OHOS__.openUrl(url);
    return;
  }
  if (!isTauriOnlyRuntime()) {
    window.open(url, '_blank', 'noopener,noreferrer');
    return;
  }
  await tauriInvoke('open_external_url_cmd', { url });
}

export async function saveConsoleScratch(
  fileName: string,
  content: string,
): Promise<string | null> {
  if (!isTauriRuntime()) return null;
  return invoke('save_console_scratch_cmd', { fileName, content });
}

export async function listLocalPlugins(): Promise<LocalPluginManifest[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_local_plugins_cmd');
}

export async function createSamplePlugin(): Promise<LocalPluginManifest[]> {
  if (!isTauriRuntime()) return [];
  return invoke('create_sample_plugin_cmd');
}

export interface ObjectSearchHit {
  kind: string;
  database: string;
  tableName: string;
  columnName?: string | null;
  dataType?: string | null;
  comment?: string | null;
}

export interface SqlDumpResultDto {
  path: string;
  tableCount: number;
  rowCount: number;
  truncatedTables: string[];
}

export async function searchObjects(
  profileId: string,
  dbName: string,
  query: string,
): Promise<ObjectSearchHit[]> {
  assertTauri();
  return invoke('search_objects_cmd', { profileId, dbName, query });
}

export interface SqlScriptProgress {
  executedStatements: number;
  failedStatements: number;
  bytesRead: number;
  totalBytes: number;
  currentStatementPreview: string;
  lastError?: string | null;
  done: boolean;
}

export interface SqlScriptRunResult {
  totalStatements: number;
  succeededStatements: number;
  failedStatements: number;
  durationMs: number;
  cancelled: boolean;
  errors: string[];
}

export interface QueryExportProgress {
  exportedRows: number;
  bytesWritten: number;
  done: boolean;
}

export interface QueryExportResult {
  path: string;
  format: string;
  exportedRows: number;
  durationMs: number;
}

export interface XlsxSheetPreview {
  sheetNames: string[];
  activeSheet: string;
  headers: string[];
  rows: string[][];
  totalRows: number;
  truncated: boolean;
}

export async function toggleHistoryPin(historyId: string): Promise<boolean> {
  assertTauri();
  return invoke('toggle_history_pin_cmd', { historyId });
}

export async function deleteHistoryEntry(historyId: string): Promise<boolean> {
  assertTauri();
  return invoke('delete_history_entry_cmd', { historyId });
}

export async function readXlsxSheet(
  path: string,
  sheetName?: string | null,
  maxRows = 1000,
): Promise<XlsxSheetPreview> {
  assertTauri();
  return invoke('read_xlsx_sheet_cmd', {
    path,
    sheetName: sheetName ?? null,
    maxRows,
  });
}

export async function runSqlFileStream(
  profileId: string,
  dbName: string | null,
  path: string,
  continueOnError: boolean,
  onProgressUpdate: (progress: SqlScriptProgress) => void,
  queryId?: string,
): Promise<SqlScriptRunResult> {
  assertTauri();
  if (isOhosRuntime()) {
    return startOhosCommand<SqlScriptRunResult>(
      'run_sql_file_cmd',
      {
        profileId,
        dbName,
        path,
        continueOnError,
        queryId: queryId ?? null,
      },
      (p) => {
        if (p) onProgressUpdate(p as SqlScriptProgress);
      },
    );
  }
  const onProgress = new Channel<SqlScriptProgress>();
  onProgress.onmessage = (p) => onProgressUpdate(p);
  return tauriInvoke('run_sql_file_cmd', {
    profileId,
    dbName,
    path,
    continueOnError,
    queryId: queryId ?? null,
    onProgress,
  });
}

export async function exportQueryToFile(req: {
  profileId: string;
  dbName: string | null;
  sql: string;
  format: 'csv' | 'xlsx' | 'json';
  path: string;
  sheetName?: string | null;
  queryId?: string;
  onProgressUpdate?: (progress: QueryExportProgress) => void;
}): Promise<QueryExportResult> {
  assertTauri();
  if (isOhosRuntime()) {
    const res = await startOhosCommand<QueryExportResult>(
      'export_query_to_file_cmd',
      {
        profileId: req.profileId,
        dbName: req.dbName,
        sql: req.sql,
        format: req.format,
        path: req.path,
        sheetName: req.sheetName ?? null,
        queryId: req.queryId ?? null,
      },
      (p) => {
        if (p) req.onProgressUpdate?.(p as QueryExportProgress);
      },
    );
    await commitOhosSavedFileIfNeeded(req.path);
    return res;
  }
  const onProgress = new Channel<QueryExportProgress>();
  onProgress.onmessage = (p) => req.onProgressUpdate?.(p);
  return tauriInvoke('export_query_to_file_cmd', {
    profileId: req.profileId,
    dbName: req.dbName,
    sql: req.sql,
    format: req.format,
    path: req.path,
    sheetName: req.sheetName ?? null,
    queryId: req.queryId ?? null,
    onProgress,
  });
}

export async function exportSqlDump(req: {
  profileId: string;
  dbName: string;
  tableNames?: string[] | null;
  includeData: boolean;
  maxRowsPerTable?: number;
  path: string;
}): Promise<SqlDumpResultDto> {
  assertTauri();
  const res = await invoke<SqlDumpResultDto>('export_sql_dump_cmd', { req });
  await commitOhosSavedFileIfNeeded(req.path);
  return res;
}

export async function getInitialLocale(): Promise<string | null> {
  if (!isTauriRuntime() || isOhosRuntime()) return null;
  try {
    return await tauriInvoke<string | null>('get_initial_locale_cmd');
  } catch {
    return null;
  }
}

// ==================== Pacer Governance Server Integration IPC ====================

export interface PacerManagedModeInfo {
  workspaceUrl: string;
  instanceId: number;
  env: EnvLevel;
}

export interface HybridProxyModeInfo {
  pacerInstanceId: number;
  preferServerProxy: boolean;
  direct: Partial<DirectConfig>;
}

export function getDirectConfig(
  profile: ConnectionProfile | null | undefined,
): Partial<DirectConfig> {
  if (!profile || !profile.mode) return {};
  if (profile.mode.kind === 'direct') {
    return (profile.mode.config ?? {}) as Partial<DirectConfig>;
  }
  if (profile.mode.kind === 'hybrid') {
    const cfg = (profile.mode.config ?? {}) as Record<string, unknown>;
    return ((cfg.direct as Partial<DirectConfig> | undefined) ?? {}) as Partial<DirectConfig>;
  }
  return {};
}

export function getHybridProxyInfo(
  profile: ConnectionProfile | null | undefined,
): HybridProxyModeInfo | null {
  if (!profile || profile.mode?.kind !== 'hybrid') return null;
  const cfg = (profile.mode.config ?? {}) as Record<string, unknown>;
  const rawId = cfg.pacer_instance_id ?? cfg.pacerInstanceId;
  const pacerInstanceId = typeof rawId === 'number' ? rawId : Number(rawId);
  if (!Number.isFinite(pacerInstanceId) || pacerInstanceId <= 0) return null;
  const preferServerProxy = Boolean(cfg.prefer_server_proxy ?? cfg.preferServerProxy ?? false);
  const direct = ((cfg.direct as Partial<DirectConfig> | undefined) ?? {}) as Partial<DirectConfig>;
  return { pacerInstanceId, preferServerProxy, direct };
}

export function isHybridServerProxyProfile(
  profile: ConnectionProfile | null | undefined,
): boolean {
  return Boolean(getHybridProxyInfo(profile)?.preferServerProxy);
}

export function getPacerManagedInfo(
  profile: ConnectionProfile | null | undefined,
): PacerManagedModeInfo | null {
  if (!profile || profile.mode?.kind !== 'pacerManaged') return null;
  const cfg = (profile.mode.config ?? {}) as Record<string, unknown>;
  const rawId = cfg.instance_id ?? cfg.instanceId;
  const instanceId = typeof rawId === 'number' ? rawId : Number(rawId);
  if (!Number.isFinite(instanceId) || instanceId <= 0) return null;
  const workspaceUrl = String(cfg.workspace_url ?? cfg.workspaceUrl ?? '');
  const env = (cfg.env as EnvLevel | undefined) ?? profile.env ?? 'UNKNOWN';
  return { workspaceUrl, instanceId, env };
}

export function isPacerManagedProfile(
  profile: ConnectionProfile | null | undefined,
): boolean {
  return getPacerManagedInfo(profile) !== null;
}

export function isServerProxiedProfile(
  profile: ConnectionProfile | null | undefined,
): boolean {
  return isPacerManagedProfile(profile) || isHybridServerProxyProfile(profile);
}

export function getEffectivePacerInstanceId(
  profile: ConnectionProfile | null | undefined,
): number | null {
  const managed = getPacerManagedInfo(profile);
  if (managed) return managed.instanceId;
  const hybrid = getHybridProxyInfo(profile);
  if (hybrid) return hybrid.pacerInstanceId;
  return null;
}

export function normalizeLocalDbType(
  dbType: string | Record<string, string> | null | undefined,
): string {
  if (!dbType) return '';
  const raw = typeof dbType === 'string' ? dbType : (Object.values(dbType)[0] ?? '');
  const norm = raw.trim().toLowerCase();
  if (!norm) return '';
  if (norm === 'dm' || norm === 'dm8' || norm.includes('dameng')) return 'dameng';
  if (norm === 'pg' || norm === 'postgres' || norm.includes('postgresql')) return 'postgresql';
  if (norm === 'kingbase8' || norm.includes('kingbase')) return 'kingbase';
  if (norm === 'mssql' || norm.includes('sqlserver')) return 'sqlserver';
  if (norm.includes('opengauss') || norm === 'gauss') return 'opengauss';
  if (norm.includes('mariadb')) return 'mariadb';
  if (norm.includes('tidb')) return 'tidb';
  if (norm.includes('oceanbase')) return 'oceanbase';
  if (norm.includes('clickhouse')) return 'clickhouse';
  if (norm.includes('oracle')) return 'oracle';
  if (norm.includes('mysql')) return 'mysql';
  if (norm.includes('mongo')) return 'mongodb';
  if (norm.includes('sqlite')) return 'sqlite';
  if (norm.includes('redis')) return 'redis';
  return norm;
}

export interface LocalDriverBadgeInfo {
  mode: 'jdbc' | 'odbc';
  label: string;
  shortLabel: string;
  detail: string;
}

export function getLocalDriverOverrideMode(
  profile: ConnectionProfile | null | undefined,
): LocalDriverOverrideMode | null {
  if (!profile || isServerProxiedProfile(profile)) return null;
  const cfg = getDirectConfig(profile) as Record<string, unknown>;
  const raw = String(cfg.driverOverrideMode ?? cfg.driver_override_mode ?? '')
    .trim()
    .toLowerCase();
  if (raw === 'jdbc' || raw === 'odbc' || raw === 'builtin' || raw === 'auto') {
    return raw;
  }
  return null;
}

export function getLocalDriverBadgeInfo(
  profile: ConnectionProfile | null | undefined,
): LocalDriverBadgeInfo | null {
  const mode = getLocalDriverOverrideMode(profile);
  if (mode !== 'jdbc' && mode !== 'odbc') return null;
  const cfg = getDirectConfig(profile) as Record<string, unknown>;
  if (mode === 'jdbc') {
    const jar = String(cfg.externalDriverJar ?? cfg.external_driver_jar ?? '').trim();
    const cls = String(cfg.externalDriverClass ?? cfg.external_driver_class ?? '').trim();
    const suffix = [jar, cls].filter(Boolean).join(' · ');
    return {
      mode: 'jdbc',
      label: '本地 JDBC',
      shortLabel: 'JDBC',
      detail: suffix
        ? `本地外置 JDBC 驱动接管直连：${suffix}`
        : '本地外置 JDBC 驱动接管直连（跟随驱动目录匹配）',
    };
  }
  const drv = String(cfg.odbcDriverName ?? cfg.odbc_driver_name ?? '').trim();
  const connStr = String(cfg.odbcConnectionString ?? cfg.odbc_connection_string ?? '').trim();
  return {
    mode: 'odbc',
    label: '本地 ODBC',
    shortLabel: 'ODBC',
    detail: drv
      ? `系统 ODBC 驱动接管直连：${drv}`
      : connStr
        ? '系统 ODBC 自定义连接串接管直连'
        : '系统 ODBC 驱动接管直连',
  };
}

export interface ParsedPacerError {
  kind: 'auth' | 'permission' | 'approval' | 'mdm' | 'network' | 'api' | 'proxy_recommended' | 'unknown';
  code?: string;
  matchedInstanceId?: number | null;
  message: string;
  raw: string;
}

export function parsePacerError(err: unknown): ParsedPacerError {
  const raw = err instanceof Error ? err.message : String(err ?? '');
  const trimmed = raw.trim();
  const extract = (prefix: string) => trimmed.slice(trimmed.indexOf(prefix) + prefix.length).trim();

  if (trimmed.includes('ENTERPRISE_MDM_BLOCKED:')) {
    return { kind: 'mdm', message: extract('ENTERPRISE_MDM_BLOCKED:'), raw };
  }
  const proxyMatch = trimmed.match(/PACER_PROXY_RECOMMENDED(?:\[instanceId=(\d+)\])?:\s*(.*)$/);
  if (proxyMatch) {
    const matchedInstanceId = proxyMatch[1] ? Number(proxyMatch[1]) : null;
    return {
      kind: 'proxy_recommended',
      matchedInstanceId: Number.isFinite(matchedInstanceId) ? matchedInstanceId : null,
      message: proxyMatch[2].trim(),
      raw,
    };
  }
  if (trimmed.includes('EXTENSION_APPROVAL_REQUIRED:')) {
    return { kind: 'approval', message: extract('EXTENSION_APPROVAL_REQUIRED:'), raw };
  }
  if (trimmed.includes('PACER_AUTH_REQUIRED:')) {
    return { kind: 'auth', message: extract('PACER_AUTH_REQUIRED:'), raw };
  }
  if (trimmed.includes('PACER_PERMISSION_DENIED:')) {
    return { kind: 'permission', message: extract('PACER_PERMISSION_DENIED:'), raw };
  }
  if (trimmed.includes('PACER_NETWORK_ERROR:')) {
    return { kind: 'network', message: extract('PACER_NETWORK_ERROR:'), raw };
  }
  const apiMatch = trimmed.match(/PACER_API_ERROR\[([^\]]+)\]:\s*(.*)$/);
  if (apiMatch) {
    return { kind: 'api', code: apiMatch[1], message: apiMatch[2].trim(), raw };
  }
  return { kind: 'unknown', message: trimmed, raw };
}

export interface PacerUserInfoDto {
  id?: number | null;
  username: string;
  realName?: string | null;
  idCard?: string | null;
  role?: string | null;
  roles: string[];
  resourceGroups: string[];
  permissions: string[];
  isAdmin: boolean;
  isDba: boolean;
  isDevLead: boolean;
  isAuditor: boolean;
}

export interface PacerServerProbeDto {
  reachable: boolean;
  normalizedUrl: string;
  isHttps: boolean;
  allowInsecureLanHttp: boolean;
  productName: string;
  companyName?: string | null;
  allowSelfRegister: boolean;
  smsEnabled: boolean;
  emailEnabled: boolean;
  sm2Enabled: boolean;
  ldapEnabled: boolean;
  oidcEnabled: boolean;
  oidcProviderName?: string | null;
  message: string;
}

export interface PacerSessionDto {
  connected: boolean;
  expired: boolean;
  serverUrl?: string | null;
  tenantId: string;
  allowInsecureLanHttp: boolean;
  isHttps: boolean;
  productName?: string | null;
  lastSyncAt?: string | null;
  managedCount: number;
  user?: PacerUserInfoDto | null;
}

export interface PacerLoginInput {
  serverUrl: string;
  tenantId?: string | null;
  allowInsecureLanHttp?: boolean;
  loginMode?: 'password' | 'phone' | 'ldap';
  account?: string | null;
  password?: string | null;
  phone?: string | null;
  code?: string | null;
  totpCode?: string | null;
}

export interface PacerLoginOutput {
  requires2fa: boolean;
  message?: string | null;
  session?: PacerSessionDto | null;
  syncedCount: number;
  localMatchCount: number;
}

export interface PacerQrLoginDto {
  qrKey: string;
  channel?: string | null;
  channelName?: string | null;
  qrUrl?: string | null;
  qrContent?: string | null;
  status: string;
  statusMsg?: string | null;
  expireSeconds?: number | null;
}

export interface PacerQrPollResult {
  status: string;
  statusMsg?: string | null;
  expireSeconds?: number | null;
  login?: PacerLoginOutput | null;
}

export interface PacerInstanceDto {
  id: number;
  name: string;
  dbType?: string | null;
  host?: string | null;
  port?: number | null;
  databaseName?: string | null;
  env?: string | null;
  status?: string | null;
  resourceGroups?: string | null;
  tags?: string | null;
  supportedOps?: string | null;
  fixedWorkflowTemplateName?: string | null;
  description?: string | null;
}

export interface PacerMatchResultDto {
  localProfileId: string;
  localName: string;
  matchKind: 'EXACT_HOST_PORT_DB' | 'HOST_PORT_ONLY' | 'NAME_ONLY' | 'UNMATCHED';
  matchedPacerInstanceId?: number | null;
  matchedPacerName?: string | null;
  matchedEnv?: EnvLevel | null;
  upgradeRecommended: boolean;
}

export interface PacerSyncResultDto {
  syncedCount: number;
  removedCount: number;
  instances: PacerInstanceDto[];
  localMatches: PacerMatchResultDto[];
  syncedAt: string;
}

export interface PacerDryRunItemDto {
  index: number;
  statementType?: string | null;
  dml: boolean;
  sqlSnippet?: string | null;
  expectedRows?: number | null;
  actualRows?: number | null;
  status?: string | null;
  message?: string | null;
  durationMs: number;
}

export interface PacerDryRunResultDto {
  passed: boolean;
  totalStatements: number;
  dmlCount: number;
  totalExpectedRows: number;
  totalActualRows: number;
  summaryMessage?: string | null;
  items: PacerDryRunItemDto[];
}

export interface PacerSubmitTicketInput {
  instanceId: number;
  dbName?: string | null;
  ticketType?: string | null;
  reason: string;
  sqlText: string;
  expectedRows?: number | null;
  rollbackSqlText?: string | null;
  customFieldValues?: string | null;
  recordOnly?: boolean | null;
}

export interface SavedGovernanceServer {
  id: string;
  name: string;
  serverUrl: string;
  tenantId: string;
  allowInsecureLanHttp: boolean;
  pluginId?: string | null;
}

export type DirectAuditMode = 'off' | 'audit_and_record_non_prod' | 'enforce_prod_ticket';

export interface PacerClientPrefsDto {
  pluginEnabled: boolean;
  activePluginId?: string | null;
  directAuditMode: DirectAuditMode | string;
  defaultReasonTemplate: string;
  oneClickSkipModalNonProd: boolean;
  localInstanceBindings: Record<string, number>;
  savedServers: SavedGovernanceServer[];
  autoCloudBackup?: boolean;
}

export interface NonProdGovernancePolicyDto {
  autoApproveNonProdEnabled: boolean;
  recordClientChangesEnabled: boolean;
  recordOnlyMode: boolean;
  blockOnAuditError: boolean;
  autoApproveEnvs: string[];
  defaultReasonTemplate?: string | null;
  updateTime?: string | null;
}

export interface ClientChangeRecordInput {
  instanceId?: number | null;
  connectionName?: string | null;
  dbType?: string | null;
  env: string;
  dbName?: string | null;
  ticketType?: string | null;
  reason?: string | null;
  sqlText: string;
  rollbackSqlText?: string | null;
  affectedRows?: number | null;
  durationMs?: number | null;
  executionStatus?: 'EXECUTED' | 'FAILED' | string | null;
  clientSource?: string | null;
}

export interface CustomPluginInvokeInput {
  pluginId: string;
  action:
    | 'session'
    | 'login'
    | 'save_credentials'
    | 'logout'
    | 'probe'
    | 'preview'
    | 'list_instances'
    | 'list_groups'
    | 'audit'
    | 'submit'
    | 'record_change'
    | 'list_tickets'
    | 'ticket_detail';
  payload?: Record<string, unknown>;
}

export interface PacerSqlTicketDto {
  id: string;
  businessKey?: string | null;
  instanceId?: number | null;
  status?: string | null;
  riskLevel?: string | null;
  type?: string | null;
  reason?: string | null;
  workflowTemplateName?: string | null;
  applicantName?: string | null;
  dbName?: string | null;
  createTime?: string | null;
}

export interface PacerTicketStatusCountsDto {
  all: number;
  mySubmit: number;
  pendingMe: number;
  auditing: number;
  waitingExecution: number;
  executing: number;
  executed: number;
  failed: number;
  rejected: number;
  terminated: number;
}

export interface PacerTicketWorkbenchItemDto {
  id: string;
  businessKey?: string | null;
  instanceId?: number | null;
  instanceName?: string | null;
  env?: string | null;
  dbType?: string | null;
  dbName?: string | null;
  type?: string | null;
  status?: string | null;
  riskLevel?: string | null;
  reason?: string | null;
  applicantIdCard?: string | null;
  applicantName?: string | null;
  workflowTemplateName?: string | null;
  executionWindow?: string | null;
  createTime?: string | null;
  affectRows?: number | null;
  currentStageIndex: number;
  approvedStages: number;
  totalStages: number;
  currentStageName?: string | null;
  currentApproverRole?: string | null;
  canApprove: boolean;
  canReject: boolean;
  canExecuteNow: boolean;
  canWithdraw: boolean;
  canCancel: boolean;
  canResubmit: boolean;
  canUrge: boolean;
}

export interface PacerTicketWorkbenchResponseDto {
  records: PacerTicketWorkbenchItemDto[];
  total: number;
  current: number;
  size: number;
  pages: number;
  statusCounts: PacerTicketStatusCountsDto;
  dataScope?: string | null;
}

export interface PacerPendingApprovalDto {
  id: string;
  businessKey?: string | null;
  type?: string | null;
  status?: string | null;
  env?: string | null;
  riskLevel?: string | null;
  instanceId?: number | null;
  instanceName?: string | null;
  dbName?: string | null;
  applicantIdCard?: string | null;
  applicantName?: string | null;
  reason?: string | null;
  currentNodeName?: string | null;
  currentApproverRole?: string | null;
  affectRows?: number | null;
  createTime?: unknown;
}

export interface PacerTicketActionInput {
  ticketId: string;
  action:
    | 'approve'
    | 'reject'
    | 'execute_now'
    | 'withdraw'
    | 'terminate'
    | 'urge'
    | 'resubmit'
    | 'reschedule'
    | 'cancel'
    | 'resume'
    | 'skip_and_resume'
    | 'feedback';
  comment?: string | null;
  executionMode?: 'IMMEDIATE' | 'SCHEDULED' | 'CANARY_BATCH' | 'MANUAL_DBA' | string | null;
  scheduledTime?: string | null;
  batchSize?: number | null;
  intervalMs?: number | null;
  sqlText?: string | null;
  rollbackSqlText?: string | null;
  reason?: string | null;
  expectedRows?: number | null;
  customFieldValues?: string | null;
  feedbackStatus?: string | null;
  affectRows?: number | null;
  durationMs?: number | null;
}

export interface PacerDbSessionDto {
  id: number;
  user?: string | null;
  host?: string | null;
  db?: string | null;
  command?: string | null;
  time?: number | null;
  state?: string | null;
  info?: string | null;
}

export async function pacerProbeServer(
  serverUrl: string,
  allowInsecureLanHttp = false,
): Promise<PacerServerProbeDto> {
  assertTauri();
  return invoke('pacer_probe_server_cmd', { serverUrl, allowInsecureLanHttp });
}

export async function pacerGetSession(verifyRemote = false): Promise<PacerSessionDto> {
  assertTauri();
  return invoke('pacer_get_session_cmd', { verifyRemote });
}

export async function pacerSendSmsCode(
  serverUrl: string,
  phone: string,
  opts?: { allowInsecureLanHttp?: boolean; tenantId?: string | null },
): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_send_sms_code_cmd', {
    serverUrl,
    allowInsecureLanHttp: opts?.allowInsecureLanHttp ?? false,
    tenantId: opts?.tenantId ?? null,
    phone,
  });
}

export async function pacerLogin(req: PacerLoginInput): Promise<PacerLoginOutput> {
  assertTauri();
  return invoke('pacer_login_cmd', { req });
}

export async function pacerQrGenerate(
  serverUrl: string,
  channel = 'wechat',
  opts?: { allowInsecureLanHttp?: boolean; tenantId?: string | null },
): Promise<PacerQrLoginDto> {
  assertTauri();
  return invoke('pacer_qr_generate_cmd', {
    serverUrl,
    allowInsecureLanHttp: opts?.allowInsecureLanHttp ?? false,
    tenantId: opts?.tenantId ?? null,
    channel,
  });
}

export async function pacerQrPoll(
  serverUrl: string,
  qrKey: string,
  opts?: { allowInsecureLanHttp?: boolean; tenantId?: string | null },
): Promise<PacerQrPollResult> {
  assertTauri();
  return invoke('pacer_qr_poll_cmd', {
    serverUrl,
    allowInsecureLanHttp: opts?.allowInsecureLanHttp ?? false,
    tenantId: opts?.tenantId ?? null,
    qrKey,
  });
}

export async function pacerLogout(): Promise<PacerSessionDto> {
  assertTauri();
  return invoke('pacer_logout_cmd');
}

export async function pacerSyncInstances(): Promise<PacerSyncResultDto> {
  assertTauri();
  return invoke('pacer_sync_instances_cmd');
}

export async function pacerAuditCheck(
  sql: string,
  dbType?: string | null,
  env?: string | null,
): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_audit_check_cmd', {
    sql,
    dbType: dbType ?? null,
    env: env ?? null,
  });
}

export async function pacerDryRun(
  instanceId: number,
  dbName: string | null,
  sqlText: string,
): Promise<PacerDryRunResultDto> {
  assertTauri();
  return invoke('pacer_dry_run_cmd', {
    instanceId,
    dbName: dbName || null,
    sqlText,
  });
}

export async function pacerPreviewWorkflow(
  instanceId: number,
  opts?: {
    ticketType?: string | null;
    expectedRows?: number | null;
    sqlSnippet?: string | null;
  },
): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_preview_workflow_cmd', {
    instanceId,
    ticketType: opts?.ticketType ?? null,
    expectedRows: opts?.expectedRows ?? null,
    sqlSnippet: opts?.sqlSnippet ?? null,
  });
}

export async function pacerSubmitTicket(
  req: PacerSubmitTicketInput,
): Promise<PacerSqlTicketDto> {
  assertTauri();
  return invoke('pacer_submit_ticket_cmd', { req });
}

export async function pacerTicketWorkbench(opts?: {
  page?: number;
  size?: number;
  scope?: 'ALL' | 'MY_SUBMIT' | 'PENDING_ME' | string;
  status?: string | null;
  instanceId?: number | null;
  keyword?: string | null;
}): Promise<PacerTicketWorkbenchResponseDto> {
  assertTauri();
  return invoke('pacer_ticket_workbench_cmd', {
    page: opts?.page ?? 1,
    size: opts?.size ?? 20,
    scope: opts?.scope ?? 'ALL',
    status: opts?.status ?? null,
    instanceId: opts?.instanceId ?? null,
    keyword: opts?.keyword ?? null,
  });
}

export async function pacerPendingApprovals(): Promise<PacerPendingApprovalDto[]> {
  assertTauri();
  return invoke('pacer_pending_approvals_cmd');
}

export async function pacerTicketDetail(ticketId: string): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_ticket_detail_cmd', { ticketId });
}

export async function pacerTicketProgress(ticketId: string): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_ticket_progress_cmd', { ticketId });
}

export async function pacerTicketAction(
  req: PacerTicketActionInput,
): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_ticket_action_cmd', { req });
}

export async function pacerListSessions(instanceId: number): Promise<PacerDbSessionDto[]> {
  assertTauri();
  return invoke('pacer_list_sessions_cmd', { instanceId });
}

export async function pacerKillSession(instanceId: number, processId: number): Promise<void> {
  assertTauri();
  return invoke('pacer_kill_session_cmd', { instanceId, processId });
}

export async function toggleLocalPlugin(
  pluginId: string,
  enabled: boolean,
): Promise<LocalPluginManifest[]> {
  assertTauri();
  return invoke('toggle_local_plugin_cmd', { pluginId, enabled });
}

export async function saveGovernancePlugin(
  manifest: Omit<LocalPluginManifest, 'manifestPath'> & { manifestPath?: string },
): Promise<LocalPluginManifest[]> {
  assertTauri();
  return invoke('save_governance_plugin_cmd', {
    manifest: { ...manifest, manifestPath: manifest.manifestPath ?? '' },
  });
}

export async function deleteLocalPlugin(pluginId: string): Promise<LocalPluginManifest[]> {
  assertTauri();
  return invoke('delete_local_plugin_cmd', { pluginId });
}

export async function pacerGetClientPrefs(): Promise<PacerClientPrefsDto> {
  assertTauri();
  return invoke('pacer_get_client_prefs_cmd');
}

export async function pacerSaveClientPrefs(
  prefs: PacerClientPrefsDto,
): Promise<PacerClientPrefsDto> {
  assertTauri();
  return invoke('pacer_save_client_prefs_cmd', { prefs });
}

export async function pacerGetNonProdPolicy(): Promise<NonProdGovernancePolicyDto> {
  assertTauri();
  return invoke('pacer_get_non_prod_policy_cmd');
}

export async function pacerUpdateNonProdPolicy(
  policy: NonProdGovernancePolicyDto,
): Promise<NonProdGovernancePolicyDto> {
  assertTauri();
  return invoke('pacer_update_non_prod_policy_cmd', { policy });
}

export async function pacerRecordChange(
  req: ClientChangeRecordInput,
): Promise<PacerSqlTicketDto> {
  assertTauri();
  return invoke('pacer_record_change_cmd', { req });
}

export async function pacerCustomPluginInvoke(
  req: CustomPluginInvokeInput,
): Promise<Record<string, unknown>> {
  assertTauri();
  return invoke('pacer_custom_plugin_invoke_cmd', {
    req: {
      pluginId: req.pluginId,
      action: req.action,
      payload: req.payload ?? {},
    },
  });
}

// ==================== Server Proxy Routing & Dynamic Driver Hot-Swap ====================

export interface ServerDetectedDriverDto {
  className: string;
  version: string;
}

export interface ServerDriverEngineDto {
  dbType: string;
  displayName: string;
  category: string;
  status: 'ACTIVE' | 'MISSING' | string;
  source: 'EXTERNAL_HOT' | 'BUILTIN' | 'NONE' | string;
  driverClassName?: string | null;
  driverVersion?: string | null;
  jarFileName?: string | null;
  jarSizeBytes?: number | null;
  jarSha256?: string | null;
  loadedAt?: string | null;
  hotSwappable: boolean;
  notes?: string | null;
}

export interface ServerExternalJarDto {
  fileName: string;
  sizeBytes: number;
  sha256: string;
  uploadedAt?: string | null;
  boundDbTypes: string[];
  detectedDrivers: ServerDetectedDriverDto[];
}

export interface ServerDriverOverviewDto {
  driversDir: string;
  hotSwapSupported: boolean;
  canManage: boolean;
  lastReloadAt?: string | null;
  engines: ServerDriverEngineDto[];
  externalJars: ServerExternalJarDto[];
}

export interface ServerDriverReloadResultDto {
  overview: ServerDriverOverviewDto;
  evictedPools: number;
  reloadedJars: string[];
  reloadedCount: number;
}

export interface ServerDriverUploadResultDto {
  overview: ServerDriverOverviewDto;
  uploadedJar?: ServerExternalJarDto | null;
  evictedPools: number;
}

export interface ServerDriverTestResultDto {
  success: boolean;
  dbType: string;
  driverClassName?: string | null;
  driverVersion?: string | null;
  source?: string | null;
  databaseProductName?: string | null;
  databaseProductVersion?: string | null;
  latencyMs: number;
  message?: string | null;
}

export async function setProfileProxyMode(
  profileId: string,
  useServerProxy: boolean,
  pacerInstanceId?: number | null,
): Promise<ConnectionProfile> {
  assertTauri();
  return invoke('set_profile_proxy_mode', {
    profileId,
    useServerProxy,
    pacerInstanceId: pacerInstanceId ?? null,
  });
}

export async function pacerListServerDrivers(): Promise<ServerDriverOverviewDto> {
  assertTauri();
  return invoke('pacer_list_server_drivers');
}

export async function pacerReloadServerDrivers(): Promise<ServerDriverReloadResultDto> {
  assertTauri();
  return invoke('pacer_reload_server_drivers');
}

export async function pacerUploadServerDriver(
  filePath: string,
  opts?: { dbType?: string | null; driverClassName?: string | null },
): Promise<ServerDriverUploadResultDto> {
  assertTauri();
  return invoke('pacer_upload_server_driver', {
    filePath,
    dbType: opts?.dbType ?? null,
    driverClassName: opts?.driverClassName ?? null,
  });
}

export async function pacerBindServerDriver(
  dbType: string,
  jarFileName: string | null,
  driverClassName?: string | null,
): Promise<ServerDriverOverviewDto> {
  assertTauri();
  return invoke('pacer_bind_server_driver', {
    dbType,
    jarFileName: jarFileName ?? '',
    driverClassName: driverClassName ?? null,
  });
}

export async function pacerDeleteServerDriver(
  fileName: string,
): Promise<ServerDriverOverviewDto> {
  assertTauri();
  return invoke('pacer_delete_server_driver', { fileName });
}

export async function pacerTestServerDriver(req: {
  dbType: string;
  jdbcUrl?: string | null;
  username?: string | null;
  password?: string | null;
}): Promise<ServerDriverTestResultDto> {
  assertTauri();
  return invoke('pacer_test_server_driver', {
    dbType: req.dbType,
    jdbcUrl: req.jdbcUrl ?? null,
    username: req.username ?? null,
    password: req.password ?? null,
  });
}

export async function pickJdbcDriverJar(): Promise<string | null> {
  assertTauri();
  if (isOhosRuntime()) {
    return pickViaBackendDialog('openFile', undefined, [
      { name: '数据库驱动包 (.jar)', extensions: ['jar'] },
    ]);
  }
  return tauriInvoke<string | null>('pick_jdbc_driver_jar');
}

// ==================== Local External Driver Directory (JDBC / ODBC) ====================

export interface LocalOdbcDriverDto {
  name: string;
  platform: string;
  attributes?: Record<string, string> | string | null;
}

export interface LocalOdbcDsnDto {
  name: string;
  driver?: string | null;
  scope: string;
}

export interface LocalDriverEnvDto {
  javaAvailable: boolean;
  javacAvailable: boolean;
  javaExecutable?: string | null;
  javaVersion?: string | null;
  customJavaHome?: string | null;
  odbcBridgeAvailable: boolean;
  odbcBridgeKind: string;
  odbcDrivers: LocalOdbcDriverDto[];
  odbcDsns: LocalOdbcDsnDto[];
}

export interface LocalDetectedJdbcDriverDto {
  className: string;
  inferredDbTypes: string[];
}

export interface LocalDriverJarDto {
  fileName: string;
  fullPath: string;
  sizeBytes: number;
  sha256: string;
  modifiedAt?: string | null;
  manifestVersion?: string | null;
  detectedDrivers: LocalDetectedJdbcDriverDto[];
  boundDbTypes: string[];
}

export interface LocalDriverEngineBindingDto {
  dbType: string;
  displayName: string;
  hasBuiltinDirect: boolean;
  mode: 'builtin' | 'jdbc' | 'odbc' | string;
  jarFileName?: string | null;
  driverClassName?: string | null;
  odbcDriverName?: string | null;
  odbcConnectionString?: string | null;
  status: 'READY' | 'NEEDS_RUNTIME' | 'MISSING' | string;
  statusMessage: string;
}

export interface LocalDriverOverviewDto {
  driversDir: string;
  isCustomDir: boolean;
  env: LocalDriverEnvDto;
  jars: LocalDriverJarDto[];
  engines: LocalDriverEngineBindingDto[];
  lastScannedAt?: string | null;
}

export interface LocalDriverTestResultDto {
  success: boolean;
  mode: string;
  dbType: string;
  driverInfo?: string | null;
  serverVersion?: string | null;
  latencyMs: number;
  message: string;
}

export async function localDriversOverview(): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_overview');
}

export async function localDriversRescan(): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_rescan');
}

export async function localDriversSetConfig(opts: {
  driversDir?: string | null;
  customJavaHome?: string | null;
}): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_set_config', {
    driversDir: opts.driversDir ?? null,
    customJavaHome: opts.customJavaHome ?? null,
  });
}

export async function localDriversImportJar(req: {
  sourcePath: string;
  dbType?: string | null;
  driverClassName?: string | null;
}): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_import_jar', {
    sourcePath: req.sourcePath,
    dbType: req.dbType ?? null,
    driverClassName: req.driverClassName ?? null,
  });
}

export async function localDriversDeleteJar(fileName: string): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_delete_jar', { fileName });
}

export async function localDriversBindEngine(req: {
  dbType: string;
  mode: string;
  jarFileName?: string | null;
  driverClassName?: string | null;
  odbcDriverName?: string | null;
  odbcConnectionString?: string | null;
}): Promise<LocalDriverOverviewDto> {
  assertTauri();
  return invoke('local_drivers_bind_engine', {
    dbType: req.dbType,
    mode: req.mode,
    jarFileName: req.jarFileName ?? null,
    driverClassName: req.driverClassName ?? null,
    odbcDriverName: req.odbcDriverName ?? null,
    odbcConnectionString: req.odbcConnectionString ?? null,
  });
}

export async function localDriversTest(req: {
  dbType: string;
  mode: string;
  jarFileName?: string | null;
  driverClassName?: string | null;
  odbcDriverName?: string | null;
  odbcConnectionString?: string | null;
  jdbcUrl?: string | null;
  username?: string | null;
  password?: string | null;
}): Promise<LocalDriverTestResultDto> {
  assertTauri();
  return invoke('local_drivers_test', {
    dbType: req.dbType,
    mode: req.mode,
    jarFileName: req.jarFileName ?? null,
    driverClassName: req.driverClassName ?? null,
    odbcDriverName: req.odbcDriverName ?? null,
    odbcConnectionString: req.odbcConnectionString ?? null,
    jdbcUrl: req.jdbcUrl ?? null,
    username: req.username ?? null,
    password: req.password ?? null,
  });
}

export async function localDriversOpenDir(): Promise<string> {
  assertTauri();
  return invoke('local_drivers_open_dir');
}

export async function pickLocalDriversDir(title?: string | null): Promise<string | null> {
  assertTauri();
  if (isOhosRuntime()) {
    return pickViaBackendDialog('openDir');
  }
  return tauriInvoke<string | null>('pick_local_drivers_dir', {
    title: title ?? null,
  });
}

// ==================== AI MCP Server Mode & High-Risk Security Policy ====================

export type McpPolicyPreset = 'strict_readonly' | 'dev_safe_write' | 'custom';

export interface McpAllowedOperationsDto {
  allowMetadata: boolean;
  allowSelect: boolean;
  allowInsert: boolean;
  allowUpdate: boolean;
  allowDelete: boolean;
  allowDdlCreate: boolean;
  allowDdlAlter: boolean;
  allowDdlDrop: boolean;
  allowTruncate: boolean;
  allowDclAdmin: boolean;
  allowRedisRead: boolean;
  allowRedisWrite: boolean;
}

export interface McpHighRiskRulesDto {
  blockDeleteWithoutWhere: boolean;
  blockUpdateWithoutWhere: boolean;
  blockTautologyWhere: boolean;
  blockTruncate: boolean;
  blockDropDatabaseOrSchema: boolean;
  blockDropTable: boolean;
  blockMultiStatement: boolean;
  blockProdWrite: boolean;
  blockReadOnlyConnWrite: boolean;
  blockUnparseableSql: boolean;
  blockRedisDangerousCmds: boolean;
  blockSelectStarWithoutLimit: boolean;
}

export interface McpPolicyConfigDto {
  preset: McpPolicyPreset | string;
  operations: McpAllowedOperationsDto;
  highRiskRules: McpHighRiskRulesDto;
  maxQueryRows: number;
  queryTimeoutSec: number;
  restrictConnections: boolean;
  allowedConnectionIds: string[];
  customBlockedPatterns: string[];
}

export interface McpServerConfigDto {
  enabled: boolean;
  host: string;
  port: number;
  requireAuthToken: boolean;
  authToken: string;
  policy: McpPolicyConfigDto;
}

export interface McpClientSnippetsDto {
  streamableHttpUrl: string;
  sseUrl: string;
  executablePath: string;
  streamableHttpJson: string;
  sseJson: string;
  stdioJson: string;
}

export interface McpStatusDto {
  running: boolean;
  boundAddress?: string | null;
  startedAt?: string | null;
  activeSseSessions: number;
  totalRequests: number;
  allowedRequests: number;
  blockedRequests: number;
  lastError?: string | null;
  toolCount: number;
  config: McpServerConfigDto;
  snippets: McpClientSnippetsDto;
}

export interface McpRuleViolationDto {
  ruleId: string;
  severity: 'CRITICAL' | 'HIGH' | 'MEDIUM' | string;
  statementIndex: number;
  message: string;
  suggestion?: string | null;
}

export interface McpPolicyEvalResultDto {
  allowed: boolean;
  operationKind: string;
  summary: string;
  violations: McpRuleViolationDto[];
}

export interface McpAuditEntryDto {
  id: string;
  timestamp: string;
  transport: string;
  toolName: string;
  profileId?: string | null;
  profileName?: string | null;
  database?: string | null;
  statementPreview: string;
  decision: 'ALLOWED' | 'BLOCKED' | 'ERROR' | string;
  ruleIds: string[];
  message: string;
  durationMs: number;
  rowCount?: number | null;
}

export async function mcpGetStatus(): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_get_status');
}

export async function mcpSaveConfig(config: McpServerConfigDto): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_save_config', { config });
}

export async function mcpStartServer(): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_start_server');
}

export async function mcpStopServer(): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_stop_server');
}

export async function mcpRegenerateToken(): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_regenerate_token');
}

export async function mcpEvaluateSql(req: {
  sql: string;
  dbType: string;
  env?: string | null;
  readOnly?: boolean | null;
  policy?: McpPolicyConfigDto | null;
}): Promise<McpPolicyEvalResultDto> {
  assertTauri();
  return invoke('mcp_evaluate_sql', {
    sql: req.sql,
    dbType: req.dbType,
    env: req.env ?? null,
    readOnly: req.readOnly ?? null,
    policy: req.policy ?? null,
  });
}

export async function mcpListAuditLogs(opts?: {
  limit?: number | null;
  decision?: string | null;
}): Promise<McpAuditEntryDto[]> {
  assertTauri();
  return invoke('mcp_list_audit_logs', {
    limit: opts?.limit ?? null,
    decision: opts?.decision ?? null,
  });
}

export async function mcpClearAuditLogs(): Promise<number> {
  assertTauri();
  return invoke('mcp_clear_audit_logs');
}

export async function mcpApplyPreset(preset: McpPolicyPreset | string): Promise<McpStatusDto> {
  assertTauri();
  return invoke('mcp_apply_preset', { preset });
}

// ============================================================================
// Pacer Studio Enhanced IPC (Streaming Query, Optimistic Grid Edit, 4-Format I/O,
// Zero-Leak Vault, Four-Category Permission Approval, SQLite Audit & Least Privilege)
// ============================================================================

export type ActionCategory = 'ReadSchema' | 'WriteDml' | 'DdlAlter' | 'DangerousAdminBulk';
export type PolicyDecision = 'Allow' | 'Ask' | 'Deny';
export type CallerType = 'User' | 'McpAgent';
export type IoFormat = 'csv' | 'xlsx' | 'json' | 'parquet';
export type ImportErrorStrategy = 'AbortOnError' | 'SkipAndCollect';

export interface ResultBatch {
  queryId: string;
  batchIndex: number;
  columns: string[];
  rows: unknown[][];
  totalRowsSoFar: number;
  isLast: boolean;
  durationMs: number;
  error?: string | null;
}

export interface CellEditDelta {
  rowIndex: number;
  pkColumns: string[];
  pkValues: unknown[];
  column: string;
  oldValue: unknown;
  newValue: unknown;
}

export interface CommitConflict {
  rowIndex: number;
  column: string;
  reason: string;
}

export interface CommitOutcome {
  committed: boolean;
  updatedRows: number;
  conflicts: CommitConflict[];
  executedSqlCount: number;
  message: string;
}

export interface InferredColumn {
  name: string;
  logicalType: Record<string, unknown>;
  logicalTypeLabel: string;
  dialectSqlType: string;
  nullable: boolean;
  nullCount: number;
  nullRatio: number;
  sampleValues: string[];
}

export interface ImportWarning {
  code: string;
  column?: string | null;
  rowIndex?: number | null;
  message: string;
}

export interface ImportPreview {
  filePath: string;
  format: IoFormat;
  detectedEncoding: string;
  availableSheets: string[];
  activeSheet?: string | null;
  totalSampledRows: number;
  fileBytes: number;
  columns: InferredColumn[];
  previewRows: unknown[][];
  warnings: ImportWarning[];
}

export interface ImportColumnMapping {
  sourceColumn: string;
  targetColumn: string;
  targetSqlType?: string | null;
}

export interface ImportStartRequest {
  connectionId: string;
  database?: string | null;
  table: string;
  filePath: string;
  format: IoFormat;
  sheetName?: string | null;
  hasHeaders?: boolean;
  delimiter?: string | null;
  mappings: ImportColumnMapping[];
  batchSize?: number;
  errorStrategy?: ImportErrorStrategy;
}

export interface ExportStartRequest {
  connectionId: string;
  database?: string | null;
  sql: string;
  filePath: string;
  format: IoFormat;
  ndjson?: boolean;
  sheetName?: string | null;
  maxRows?: number | null;
}

export interface IoProgressEvent {
  job_id: string;
  direction: 'import' | 'export';
  rows_processed: number;
  bytes_processed: number;
  rows_per_sec: number;
  error_count: number;
  state: 'running' | 'completed' | 'failed' | 'cancelled';
  message?: string | null;
}

export interface ConnectionPolicy {
  connection_id: string;
  env: string;
  readonly_default: boolean;
  max_rows_agent: number;
  timeout_ms_agent: number;
  user_rules: [PolicyDecision, PolicyDecision, PolicyDecision, PolicyDecision];
  agent_rules: [PolicyDecision, PolicyDecision, PolicyDecision, PolicyDecision];
}

export interface ApprovalRequestPayload {
  approvalId: string;
  callerType: CallerType;
  callerId: string;
  connectionId: string;
  connectionName: string;
  env: string;
  dialect: string;
  actionCategory: ActionCategory;
  reason: string;
  sqlRedacted: string;
  estimatedRows?: number | null;
  timeoutSec: number;
}

export interface AuditFilter {
  connectionId?: string | null;
  callerType?: string | null;
  env?: string | null;
  actionCategory?: string | null;
  status?: string | null;
  keyword?: string | null;
  fromTsMs?: number | null;
  toTsMs?: number | null;
  limit?: number | null;
  offset?: number | null;
}

export interface AuditLogEntry {
  id: string;
  tsMs: number;
  connectionId: string;
  connectionName: string;
  env: string;
  dialect: string;
  callerType: 'user' | 'mcp_agent' | string;
  callerId?: string | null;
  sqlRedacted: string;
  actionCategory: ActionCategory | string;
  policyDecision: PolicyDecision | string;
  approvalResult?: string | null;
  durationMs: number;
  rowCount?: number | null;
  status: 'ok' | 'error' | 'denied' | 'cancelled' | string;
  errorRedacted?: string | null;
}

export interface LeastPrivilegeTemplate {
  dialectLabel: string;
  title: string;
  description: string;
  sql: string;
  checklist: string[];
}

export async function subscribeHostEvent<T>(
  eventName: string,
  handler: (payload: T) => void,
): Promise<UnlistenFn> {
  if (!isTauriOnlyRuntime()) {
    return () => {};
  }
  return listen<T>(eventName, (ev) => handler(ev.payload));
}

export async function queryStreamStart(
  connectionId: string,
  database: string | null,
  sql: string,
  pageSize: number,
  onBatch: (batch: ResultBatch) => void,
): Promise<string> {
  assertTauri();
  const channel = new Channel<ResultBatch>();
  channel.onmessage = onBatch;
  return invoke('query_stream_start', {
    connectionId,
    database,
    sql,
    pageSize,
    onBatch: channel,
  });
}

export async function queryStreamCancel(queryId: string): Promise<void> {
  assertTauri();
  return invoke('query_stream_cancel', { queryId });
}

export async function gridCommitEdits(
  connectionId: string,
  database: string | null,
  table: string,
  deltas: CellEditDelta[],
): Promise<CommitOutcome> {
  assertTauri();
  return invoke('grid_commit_edits', {
    connectionId,
    database,
    table,
    deltas,
  });
}

export async function pickWizardImportFile(): Promise<string | null> {
  assertTauri();
  return invoke('pick_dialog_path_cmd', {
    kind: 'openFile',
    defaultPath: null,
    filters: [
      {
        name: 'Data Files (CSV / Excel / JSON / Parquet)',
        extensions: ['csv', 'tsv', 'xlsx', 'xls', 'json', 'ndjson', 'jsonl', 'parquet'],
      },
    ],
  });
}

export async function pickWizardExportFile(defaultName: string, format: IoFormat): Promise<string | null> {
  assertTauri();
  return invoke('pick_dialog_path_cmd', {
    kind: 'saveFile',
    defaultPath: defaultName,
    filters: [
      {
        name: `${format.toUpperCase()} File`,
        extensions: [format],
      },
    ],
  });
}

export async function ioPreviewImport(req: {
  connectionId: string;
  filePath: string;
  format: IoFormat;
  sheetName?: string | null;
  hasHeaders?: boolean;
}): Promise<ImportPreview> {
  assertTauri();
  return invoke('io_preview_import', {
    connectionId: req.connectionId,
    filePath: req.filePath,
    format: req.format,
    sheetName: req.sheetName ?? null,
    hasHeaders: req.hasHeaders ?? true,
  });
}

export async function ioStartImport(request: ImportStartRequest): Promise<string> {
  assertTauri();
  return invoke('io_start_import', { request });
}

export async function ioStartExport(request: ExportStartRequest): Promise<string> {
  assertTauri();
  return invoke('io_start_export', { request });
}

export async function ioCancelJob(jobId: string): Promise<void> {
  assertTauri();
  return invoke('io_cancel_job', { jobId });
}

export type VaultBackendKind =
  | 'os_keychain'
  | 'dpapi_fallback'
  | 'master_password_fallback'
  | 'locked';

export interface VaultBackendStatus {
  activeBackend: VaultBackendKind;
  preferOsKeychain: boolean;
  keychainAvailable: boolean;
  masterPasswordConfigured: boolean;
  dpapiAvailable: boolean;
  fallbackFilePresent: boolean;
  lastKeychainError?: string | null;
}

export async function vaultSetSecret(
  connectionId: string,
  kind: string,
  value: string,
): Promise<void> {
  assertTauri();
  return invoke('vault_set_secret', { connectionId, kind, value });
}

export async function vaultHasSecret(connectionId: string, kind: string): Promise<boolean> {
  assertTauri();
  return invoke('vault_has_secret', { connectionId, kind });
}

export async function vaultDeleteSecret(connectionId: string, kind: string): Promise<void> {
  assertTauri();
  return invoke('vault_delete_secret', { connectionId, kind });
}

export async function vaultGetStatus(): Promise<VaultBackendStatus> {
  assertTauri();
  return invoke('vault_get_status');
}

export async function vaultSetMasterPassword(password: string): Promise<VaultBackendStatus> {
  assertTauri();
  return invoke('vault_set_master_password', { password });
}

export async function vaultChangeMasterPassword(
  oldPassword: string,
  newPassword: string,
): Promise<number> {
  assertTauri();
  return invoke('vault_change_master_password', { oldPassword, newPassword });
}

export interface VaultLockResultDto {
  locked: boolean;
  clearedPasswords: number;
  evictedConnections: number;
  vaultStatus: VaultBackendStatus;
}

export async function vaultLockNow(): Promise<VaultLockResultDto> {
  assertTauri();
  return invoke('vault_lock_now');
}

// ============================================================================
// Enterprise Desktop MDM Policy, Managed Gateway Proxy, Audit Sync & PROD Forward
// ============================================================================

export interface DesktopMdmPolicy {
  allowDirectConnections: boolean;
  allowLocalUnwatermarkedExport: boolean;
  allowDbeaverImport: boolean;
  allowConnectionExport: boolean;
  allowLocalMcpManaged: boolean;
  enforceManagedGateway: boolean;
  vaultLockTimeoutSec: number;
  syncDesktopAuditToServer: boolean;
  tenantId?: string | null;
  updatedBy?: string | null;
  updatedAt?: string | null;
  enterpriseManagedActive: boolean;
}

export interface ManagedQueryRequest {
  instanceId: number;
  dbName?: string | null;
  sql: string;
  limit?: number | null;
  page?: number | null;
  pageSize?: number | null;
}

export interface ManagedQueryResultDto {
  success: boolean;
  databaseName?: string | null;
  sql?: string | null;
  columns: string[];
  rows: Record<string, unknown>[];
  maskedColumns: Record<string, string>;
  totalRows: number;
  durationMs: number;
  errorMessage?: string | null;
  routeNode?: string | null;
  routeDescription?: string | null;
}

export interface DesktopAuditSyncResultDto {
  syncedCount: number;
  skippedCount: number;
  failedCount?: number;
  latestSyncedTsMs?: number | null;
  message?: string | null;
}

export interface ForwardProdTicketInput {
  instanceId?: number | null;
  connectionId?: string | null;
  dbName?: string | null;
  sqlText: string;
  rollbackSqlText?: string | null;
  actionCategory?: string | null;
  reason?: string | null;
}

export interface ForwardProdTicketResultDto {
  ticketId: string;
  businessKey?: string | null;
  status?: string | null;
  ticketUrl?: string | null;
}

export async function pacerGetMdmPolicy(refreshRemote = false): Promise<DesktopMdmPolicy> {
  assertTauri();
  return invoke('pacer_get_mdm_policy', { refreshRemote });
}

export async function pacerManagedListInstances(): Promise<PacerInstanceDto[]> {
  assertTauri();
  return invoke('pacer_managed_list_instances');
}

export async function pacerManagedListDatabases(instanceId: number): Promise<string[]> {
  assertTauri();
  return invoke('pacer_managed_list_databases', { instanceId });
}

export async function pacerManagedListTables(
  instanceId: number,
  dbName: string,
): Promise<Record<string, unknown>[]> {
  assertTauri();
  return invoke('pacer_managed_list_tables', { instanceId, dbName });
}

export async function pacerManagedGetColumns(
  instanceId: number,
  dbName: string,
  tableName: string,
): Promise<Record<string, unknown>[]> {
  assertTauri();
  return invoke('pacer_managed_get_columns', { instanceId, dbName, tableName });
}

export async function pacerManagedExecuteQuery(
  req: ManagedQueryRequest,
): Promise<ManagedQueryResultDto> {
  assertTauri();
  return invoke('pacer_managed_execute_query', { req });
}

export async function pacerSyncAuditToServer(
  limit?: number | null,
): Promise<DesktopAuditSyncResultDto> {
  assertTauri();
  return invoke('pacer_sync_audit_to_server', { limit: limit ?? null });
}

export async function pacerForwardProdTicket(
  req: ForwardProdTicketInput,
): Promise<ForwardProdTicketResultDto> {
  assertTauri();
  return invoke('pacer_forward_prod_ticket', { req });
}

export async function permissionRespondApproval(
  approvalId: string,
  approved: boolean,
): Promise<void> {
  assertTauri();
  return invoke('permission_respond_approval', { approvalId, approved });
}

export async function permissionGetConnectionPolicy(
  connectionId: string,
): Promise<ConnectionPolicy> {
  assertTauri();
  return invoke('permission_get_connection_policy', { connectionId });
}

export async function permissionSaveConnectionPolicy(
  policy: ConnectionPolicy,
): Promise<ConnectionPolicy> {
  assertTauri();
  return invoke('permission_save_connection_policy', { policy });
}

export async function auditSearchHistory(filter: AuditFilter = {}): Promise<AuditLogEntry[]> {
  assertTauri();
  return invoke('audit_search_history', { filter });
}

export async function auditGenerateLeastPrivilegeSql(
  dialect?: string | null,
  database?: string | null,
): Promise<LeastPrivilegeTemplate[]> {
  assertTauri();
  return invoke('audit_generate_least_privilege_sql', {
    dialect: dialect ?? null,
    database: database ?? null,
  });
}

// ============================================================================
// Portable Cross-PC Connection Bundle (.pacer-conn) & FWPT Cloud Backup Sync
// ============================================================================

export interface PortableBundleInspectDto {
  format: string;
  encrypted: boolean;
  includeCredentials: boolean;
  exportedAt?: string | null;
  deviceName?: string | null;
  appVersion?: string | null;
  projectCount: number;
  connectionCount: number;
  credentialCount: number;
  connectionNames: string[];
}

export interface PortableBundleImportResultDto {
  importedProjects: number;
  importedConnections: number;
  updatedConnections: number;
  importedCredentials: number;
  warnings: string[];
  profiles: ConnectionProfile[];
}

export interface ClientBackupMetaDto {
  exists: boolean;
  formatVersion: number;
  payloadSha256?: string | null;
  deviceName?: string | null;
  appVersion?: string | null;
  projectCount: number;
  connectionCount: number;
  credentialCount: number;
  hasSyncPassphrase: boolean;
  revision: number;
  updatedAt?: string | null;
}

export interface CloudBackupRestoreResultDto {
  meta: ClientBackupMetaDto;
  result: PortableBundleImportResultDto;
}

export async function exportPacerBundle(
  path: string,
  includePasswords = true,
  passphrase?: string | null,
  profileIds?: string[],
): Promise<ExportResultDto> {
  assertTauri();
  const res = await invoke<ExportResultDto>('export_pacer_bundle_cmd', {
    path,
    includePasswords,
    passphrase: passphrase?.trim() || null,
    profileIds: profileIds && profileIds.length > 0 ? profileIds : null,
  });
  await commitOhosSavedFileIfNeeded(path);
  return res;
}

export async function inspectPacerBundle(path: string): Promise<PortableBundleInspectDto> {
  assertTauri();
  return invoke('inspect_pacer_bundle_cmd', { path });
}

export async function importPacerBundle(
  path: string,
  passphrase?: string | null,
  mergeMode: 'merge' | 'replace' = 'merge',
): Promise<PortableBundleImportResultDto> {
  assertTauri();
  return invoke('import_pacer_bundle_cmd', {
    path,
    passphrase: passphrase?.trim() || null,
    mergeMode,
  });
}

export async function pacerCloudBackupMeta(): Promise<ClientBackupMetaDto> {
  assertTauri();
  return invoke('pacer_cloud_backup_meta_cmd');
}

export async function pacerCloudBackupUpload(
  passphrase?: string | null,
  includePasswords = true,
): Promise<ClientBackupMetaDto> {
  assertTauri();
  return invoke('pacer_cloud_backup_upload_cmd', {
    passphrase: passphrase?.trim() || null,
    includePasswords,
  });
}

export async function pacerCloudBackupRestore(
  passphrase?: string | null,
  mergeMode: 'merge' | 'replace' = 'merge',
): Promise<CloudBackupRestoreResultDto> {
  assertTauri();
  return invoke('pacer_cloud_backup_restore_cmd', {
    passphrase: passphrase?.trim() || null,
    mergeMode,
  });
}

export async function pacerCloudBackupDelete(): Promise<boolean> {
  assertTauri();
  return invoke('pacer_cloud_backup_delete_cmd');
}

export async function toggleWindowFullscreen(): Promise<boolean> {
  if (isTauriRuntime()) {
    try {
      const { getCurrentWindow } = await import('@tauri-apps/api/window');
      const win = getCurrentWindow();
      const current = await win.isFullscreen();
      await win.setFullscreen(!current);
      return !current;
    } catch {
      // Fall through to DOM Fullscreen API
    }
  }
  if (typeof document !== 'undefined') {
    if (document.fullscreenElement) {
      await document.exitFullscreen().catch(() => {});
      return false;
    }
    await document.documentElement.requestFullscreen().catch(() => {});
    return Boolean(document.fullscreenElement);
  }
  return false;
}

// ==================== v0.10.22 Competitive Parity Power Studio IPC Contract ====================

export interface FindInDatabaseRequest {
  profileId: string;
  dbName: string;
  keyword: string;
  matchMode: 'contains' | 'exact' | 'starts_with';
  tables?: string[];
  maxMatchesPerTable?: number;
  maxTotalMatches?: number;
}

export interface FindInDatabaseMatchDto {
  tableName: string;
  columnName: string;
  matchedValue: string;
  rowPreview: Record<string, unknown>;
  primaryKeyWhere?: string | null;
}

export interface FindInDatabaseResultDto {
  scannedTables: number;
  scannedColumns: number;
  durationMs: number;
  truncated: boolean;
  matches: FindInDatabaseMatchDto[];
}

export interface WholeDbSchemaDiffRequest {
  sourceProfileId: string;
  sourceDb: string;
  targetProfileId: string;
  targetDb: string;
  tables?: string[];
  includeIndexes?: boolean;
  includeForeignKeys?: boolean;
}

export interface TableSchemaDiffSummaryDto {
  tableName: string;
  status: 'only_source' | 'only_target' | 'different' | 'identical';
  addedColumns: string[];
  removedColumns: string[];
  modifiedColumns: string[];
  indexChanges: string[];
  fkChanges: string[];
  syncStatements: string[];
}

export interface WholeDbSchemaDiffResultDto {
  sourceDb: string;
  targetDb: string;
  totalTables: number;
  onlySourceCount: number;
  onlyTargetCount: number;
  differentCount: number;
  identicalCount: number;
  tables: TableSchemaDiffSummaryDto[];
  orderedSyncStatements: string[];
  warnings: string[];
}

export interface StreamingDataDiffRequest {
  sourceProfileId: string;
  sourceDb: string;
  sourceTable: string;
  targetProfileId: string;
  targetDb: string;
  targetTable: string;
  keyColumns?: string[];
  chunkSize?: number;
  maxRows?: number;
}

export interface StreamingDataDiffRowDto {
  kind: 'insert' | 'update' | 'delete';
  keyLabel: string;
  changedColumns: string[];
  sourceRow?: Record<string, unknown> | null;
  targetRow?: Record<string, unknown> | null;
}

export interface StreamingDataDiffResultDto {
  comparedSourceRows: number;
  comparedTargetRows: number;
  insertCount: number;
  updateCount: number;
  deleteCount: number;
  identicalCount: number;
  truncated: boolean;
  durationMs: number;
  sampleDiffs: StreamingDataDiffRowDto[];
  syncStatements: string[];
  rollbackStatements: string[];
  warnings: string[];
}

export interface MockDataColumnRuleDto {
  columnName: string;
  generator:
    | 'auto'
    | 'chinese_name'
    | 'phone_cn'
    | 'email'
    | 'id_card_cn'
    | 'uuid'
    | 'int_range'
    | 'decimal_range'
    | 'date_range'
    | 'datetime_range'
    | 'enum_list'
    | 'fixed'
    | 'null'
    | 'sequence'
    | 'regex_simple'
    | 'fk_sample';
  min?: number | null;
  max?: number | null;
  options?: string[];
  pattern?: string | null;
  nullRate?: number;
  fkTable?: string | null;
  fkColumn?: string | null;
}

export interface MockDataInsertRequest {
  profileId: string;
  dbName: string;
  tableName: string;
  rowCount: number;
  batchSize?: number;
  rules: MockDataColumnRuleDto[];
  previewOnly?: boolean;
}

export interface MockDataInsertResultDto {
  insertedRows: number;
  failedBatches: number;
  durationMs: number;
  previewRows: Record<string, unknown>[];
  sampleSql: string[];
  warnings: string[];
}

export interface DbUserPrivilegeDto {
  username: string;
  host?: string | null;
  roles: string[];
  isSuperuser: boolean;
  locked: boolean;
  grants: string[];
}

export interface DbExtraObjectsDto {
  triggers: Array<{ name: string; tableName: string; timing: string; event: string; definition?: string | null }>;
  events: Array<{ name: string; schedule: string; status: string; definition?: string | null }>;
  sequences: Array<{ name: string; currentValue?: string | null; incrementBy?: string | null }>;
  partitions: Array<{ tableName: string; partitionName: string; method?: string | null; tableRows?: number | null }>;
  tableStats: Record<string, { approxRows?: number | null; dataBytes?: number | null; comment?: string | null }>;
}

export interface GitWorkspaceFileDto {
  path: string;
  status: string;
  staged: boolean;
}

export interface GitWorkspaceStatusDto {
  isGitRepo: boolean;
  branch: string;
  ahead: number;
  behind: number;
  files: GitWorkspaceFileDto[];
}

export interface AutomationTaskDto {
  id: string;
  name: string;
  kind: 'query_export' | 'sql_backup' | 'schema_diff' | 'data_transfer' | 'sql_script';
  profileId: string;
  dbName?: string | null;
  enabled: boolean;
  scheduleCron: string;
  configJson: string;
  lastRunAt?: string | null;
  lastStatus?: 'ok' | 'error' | 'never' | string;
  lastMessage?: string | null;
  webhookUrl?: string | null;
  webhookKind?: 'feishu' | 'dingtalk' | 'wecom' | 'generic' | null;
  notifyOn?: 'always' | 'failure' | 'never';
}

export interface AutomationRunLogDto {
  taskId: string;
  startedAt: string;
  durationMs: number;
  success: boolean;
  summary: string;
  outputPath?: string | null;
}

export interface EnhancedSqlDumpRequest {
  profileId: string;
  dbName: string;
  outputPath: string;
  tables?: string[];
  mode: 'both' | 'schema_only' | 'data_only';
  batchInsertSize?: number;
  gzip?: boolean;
  includeDropTable?: boolean;
  includeRoutines?: boolean;
}

export interface EnhancedSqlDumpResultDto {
  outputPath: string;
  tableCount: number;
  rowCount: number;
  bytesWritten: number;
  compressed: boolean;
  durationMs: number;
}

export interface EnhancedSqlRestoreRequest {
  profileId: string;
  dbName: string;
  filePath: string;
  continueOnError?: boolean;
  useTransaction?: boolean;
}

export interface EnhancedSqlRestoreResultDto {
  executedStatements: number;
  failedStatements: number;
  durationMs: number;
  errors: Array<{ statementIndex: number; snippet: string; message: string }>;
}

export interface ServerLockWaitDto {
  blockedSessionId: string;
  blockingSessionId: string;
  blockedUser?: string | null;
  blockingUser?: string | null;
  waitSeconds: number;
  lockedObject?: string | null;
  blockedQuery: string;
  blockingQuery: string;
}

export interface ServerVariableDto {
  name: string;
  value: string;
  category?: string | null;
}

export interface ServerMonitorSnapshotDto {
  capturedAtMs: number;
  engineKey: string;
  uptimeSeconds: number;
  activeConnections: number;
  maxConnections: number;
  qps: number;
  tps: number;
  bufferPoolHitRate?: number | null;
  bytesReceivedPerSec?: number | null;
  bytesSentPerSec?: number | null;
  locks: ServerLockWaitDto[];
  variables: ServerVariableDto[];
}

export interface MongoCollectionInfoDto {
  name: string;
  approxCount?: number | null;
  capped?: boolean;
}

export interface MongoFindRequest {
  profileId: string;
  dbName: string;
  collection: string;
  filterJson?: string;
  sortJson?: string;
  projectionJson?: string;
  skip?: number;
  limit?: number;
}

export interface MongoFindResultDto {
  documents: Record<string, unknown>[];
  totalEstimated: number;
  durationMs: number;
}

export interface MongoMutateRequest {
  profileId: string;
  dbName: string;
  collection: string;
  action: 'insert_one' | 'update_one' | 'delete_one' | 'create_index' | 'drop_index';
  filterJson?: string;
  documentJson?: string;
  indexSpecJson?: string;
  indexName?: string;
}

export interface SshConfigHostEntryDto {
  alias: string;
  hostName: string;
  port: number;
  user?: string | null;
  identityFile?: string | null;
  proxyJump?: string | null;
}

export interface LargeFileSliceDto {
  path: string;
  totalBytes: number;
  offsetBytes: number;
  nextOffsetBytes: number;
  eof: boolean;
  content: string;
}

export interface AiSqlAssistRequest {
  mode: 'text_to_sql' | 'fix_error' | 'optimize';
  prompt: string;
  dialect: string;
  schemaDdlContext: string;
  currentSql?: string;
  errorMessage?: string;
  endpointUrl?: string;
  apiKey?: string;
  model?: string;
}

export interface AiSqlAssistResultDto {
  sql: string;
  explanation: string;
  suggestions: string[];
  usedOfflineHeuristic: boolean;
}

export async function findInDatabase(request: FindInDatabaseRequest): Promise<FindInDatabaseResultDto> {
  assertTauri();
  return invoke('find_in_database_cmd', { request });
}

export async function wholeDbSchemaDiff(
  request: WholeDbSchemaDiffRequest,
): Promise<WholeDbSchemaDiffResultDto> {
  assertTauri();
  return invoke('whole_db_schema_diff_cmd', { request });
}

export async function streamingDataDiff(
  request: StreamingDataDiffRequest,
): Promise<StreamingDataDiffResultDto> {
  assertTauri();
  return invoke('streaming_data_diff_cmd', { request });
}

export async function mockDataInsert(
  request: MockDataInsertRequest,
): Promise<MockDataInsertResultDto> {
  assertTauri();
  return invoke('mock_data_insert_cmd', { request });
}

export async function listDbUsers(profileId: string): Promise<DbUserPrivilegeDto[]> {
  assertTauri();
  return invoke('list_db_users_cmd', { profileId });
}

export async function executeDbPrivilegeSql(
  profileId: string,
  statements: string[],
): Promise<{ executed: number; message: string }> {
  assertTauri();
  return invoke('execute_db_privilege_sql_cmd', { profileId, statements });
}

export async function listDbObjectsExtra(
  profileId: string,
  dbName: string,
): Promise<DbExtraObjectsDto> {
  assertTauri();
  return invoke('list_db_objects_extra_cmd', { profileId, dbName });
}

export async function gitWorkspaceStatus(dirPath: string): Promise<GitWorkspaceStatusDto> {
  if (!isTauriRuntime()) {
    return { isGitRepo: false, branch: '', ahead: 0, behind: 0, files: [] };
  }
  return invoke('git_workspace_status_cmd', { dirPath });
}

export async function gitWorkspaceDiff(dirPath: string, filePath?: string | null): Promise<string> {
  assertTauri();
  return invoke('git_workspace_diff_cmd', { dirPath, filePath: filePath || null });
}

export async function gitWorkspaceCommit(
  dirPath: string,
  message: string,
  files?: string[],
): Promise<string> {
  assertTauri();
  return invoke('git_workspace_commit_cmd', { dirPath, message, files: files ?? null });
}

export async function automationListTasks(): Promise<AutomationTaskDto[]> {
  if (!isTauriRuntime()) return [];
  return invoke('automation_list_tasks_cmd');
}

export async function automationSaveTask(task: AutomationTaskDto): Promise<AutomationTaskDto[]> {
  assertTauri();
  return invoke('automation_save_task_cmd', { task });
}

export async function automationDeleteTask(taskId: string): Promise<AutomationTaskDto[]> {
  assertTauri();
  return invoke('automation_delete_task_cmd', { taskId });
}

export async function automationRunTask(taskId: string): Promise<AutomationRunLogDto> {
  assertTauri();
  return invoke('automation_run_task_cmd', { taskId });
}

export async function enhancedSqlDump(
  request: EnhancedSqlDumpRequest,
): Promise<EnhancedSqlDumpResultDto> {
  assertTauri();
  const res = await invoke<EnhancedSqlDumpResultDto>('enhanced_sql_dump_cmd', { request });
  await commitOhosSavedFileIfNeeded(request.outputPath);
  return res;
}

export async function enhancedSqlRestore(
  request: EnhancedSqlRestoreRequest,
): Promise<EnhancedSqlRestoreResultDto> {
  assertTauri();
  return invoke('enhanced_sql_restore_cmd', { request });
}

export async function serverMonitorSnapshot(profileId: string): Promise<ServerMonitorSnapshotDto> {
  assertTauri();
  return invoke('server_monitor_snapshot_cmd', { profileId });
}

export async function mongoListCollections(
  profileId: string,
  dbName: string,
): Promise<MongoCollectionInfoDto[]> {
  assertTauri();
  return invoke('mongo_list_collections_cmd', { profileId, dbName });
}

export async function mongoFindDocuments(request: MongoFindRequest): Promise<MongoFindResultDto> {
  assertTauri();
  return invoke('mongo_find_documents_cmd', { request });
}

export async function mongoMutateDocument(
  request: MongoMutateRequest,
): Promise<{ ok: boolean; affected: number; message: string }> {
  assertTauri();
  return invoke('mongo_mutate_document_cmd', { request });
}

export async function mongoAggregate(
  profileId: string,
  dbName: string,
  collection: string,
  pipelineJson: string,
): Promise<MongoFindResultDto> {
  assertTauri();
  return invoke('mongo_aggregate_cmd', { profileId, dbName, collection, pipelineJson });
}

export async function mongoListIndexes(
  profileId: string,
  dbName: string,
  collection: string,
): Promise<Array<{ name: string; key: Record<string, unknown>; unique: boolean }>> {
  assertTauri();
  return invoke('mongo_list_indexes_cmd', { profileId, dbName, collection });
}

export async function duckdbQueryLocalFile(
  filePath: string,
  sql: string,
  limit = 500,
): Promise<{ columns: string[]; rows: Record<string, unknown>[]; durationMs: number; engineUsed: string }> {
  assertTauri();
  return invoke('duckdb_query_local_file_cmd', { filePath, sql, limit });
}

export async function esQueryEndpoint(
  profileId: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  bodyJson?: string | null,
): Promise<{ status: number; durationMs: number; bodyText: string }> {
  assertTauri();
  return invoke('es_query_endpoint_cmd', { profileId, method, path, bodyJson: bodyJson || null });
}

export async function parseLocalSshConfig(): Promise<SshConfigHostEntryDto[]> {
  if (!isTauriRuntime()) return [];
  return invoke('parse_local_ssh_config_cmd');
}

export async function readLargeFileSlice(
  path: string,
  offsetBytes: number,
  maxBytes = 262_144,
): Promise<LargeFileSliceDto> {
  assertTauri();
  return invoke('read_large_file_slice_cmd', { path, offsetBytes, maxBytes });
}

export async function aiSqlAssist(request: AiSqlAssistRequest): Promise<AiSqlAssistResultDto> {
  assertTauri();
  return invoke('ai_sql_assist_cmd', { request });
}

export async function openDetachedEditorWindow(
  windowLabel: string,
  title: string,
  queryString: string,
): Promise<boolean> {
  if (!isTauriRuntime()) {
    try {
      const base = window.location.href.split('?')[0];
      const opened = window.open(`${base}?${queryString}`, windowLabel, 'width=1180,height=780');
      return Boolean(opened);
    } catch {
      return false;
    }
  }
  return invoke('open_detached_editor_window_cmd', { windowLabel, title, queryString });
}

// ============================================================================
// v0.10.23 Competitive Parity Power APIs
// ============================================================================

export interface WebhookTestResultDto {
  ok: boolean;
  status: number;
  message: string;
}

export interface DownloadableJdbcDriverDto {
  key: string;
  name: string;
  engine: string;
  driverClass: string;
  version: string;
  fileName: string;
  primaryUrl: string;
  fallbackUrl: string;
  installed: boolean;
}

export interface DownloadedJdbcDriverResultDto {
  fileName: string;
  sha256: string;
  bytes: number;
  boundEngine: string;
}

export interface DuckDbMultiFileAliasDto {
  alias: string;
  path: string;
}

export interface DuckDbMultiFileQueryOutputDto {
  columns: string[];
  rows: Record<string, unknown>[];
  durationMs: number;
  engineUsed: string;
  aliases: DuckDbMultiFileAliasDto[];
}

export interface MongoGridFsFileDto {
  id: string;
  filename: string;
  length: number;
  chunkSize: number;
  uploadDate: string;
  contentType?: string | null;
  md5?: string | null;
}

export interface CloudAuthTokenRequest {
  provider: string;
  host: string;
  port: number;
  username: string;
  region?: string;
  accessKeyId?: string;
  secretAccessKey?: string;
  sessionToken?: string;
}

export interface CloudAuthTokenResultDto {
  token: string;
  expiresInSecs: number;
  summary: string;
}

export interface SqlProfileStageDto {
  stage: string;
  durationUs: number;
  pct: number;
  category: string;
}

export interface SqlProfileResultDto {
  totalDurationUs: number;
  rowsReturned: number;
  stages: SqlProfileStageDto[];
  explainRows: Array<Record<string, unknown>>;
  summary: string;
}

export interface IndexAdviceItemDto {
  tableName: string;
  columns: string[];
  stars: number;
  ddl: string;
  reason: string;
  estimatedReductionPct: number;
  kind: 'create' | 'redundant';
}

export interface IndexAdviceResultDto {
  items: IndexAdviceItemDto[];
  analyzedTables: string[];
  summary: string;
}

export interface OlapClusterSnapshotDto {
  engine: string;
  nodes: Array<Record<string, unknown>>;
  partitionsOrParts: Array<Record<string, unknown>>;
  backgroundJobs: Array<Record<string, unknown>>;
  summary: string;
}

export async function automationListLogs(
  taskId?: string | null,
): Promise<AutomationRunLogDto[]> {
  if (!isTauriRuntime()) return [];
  return invoke('automation_list_logs_cmd', { taskId: taskId || null });
}

export async function automationTestWebhook(
  webhookUrl: string,
  webhookKind: string,
): Promise<WebhookTestResultDto> {
  assertTauri();
  return invoke('automation_test_webhook_cmd', { webhookUrl, webhookKind });
}

export async function listDownloadableJdbcDrivers(): Promise<DownloadableJdbcDriverDto[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_downloadable_jdbc_drivers_cmd');
}

export async function downloadOfficialJdbcDriver(
  driverKey: string,
): Promise<DownloadedJdbcDriverResultDto> {
  assertTauri();
  return invoke('download_official_jdbc_driver_cmd', { driverKey });
}

export async function duckdbQueryMultiFiles(
  filePaths: string[],
  sql: string,
  limit = 500,
): Promise<DuckDbMultiFileQueryOutputDto> {
  assertTauri();
  return invoke('duckdb_query_multi_files_cmd', { filePaths, sql, limit });
}

export async function mongoGridfsList(
  profileId: string,
  dbName: string,
  bucket = 'fs',
  limit = 100,
): Promise<MongoGridFsFileDto[]> {
  assertTauri();
  return invoke('mongo_gridfs_list_cmd', { profileId, dbName, bucket, limit });
}

export async function mongoWatchChangesPoll(
  profileId: string,
  dbName: string,
  collection?: string | null,
  limit = 50,
): Promise<Array<Record<string, unknown>>> {
  assertTauri();
  return invoke('mongo_watch_changes_poll_cmd', {
    profileId,
    dbName,
    collection: collection || null,
    limit,
  });
}

export async function generateCloudAuthToken(
  request: CloudAuthTokenRequest,
): Promise<CloudAuthTokenResultDto> {
  assertTauri();
  return invoke('generate_cloud_auth_token_cmd', { request });
}

export async function profileSqlExecution(
  profileId: string,
  dbName: string,
  sql: string,
): Promise<SqlProfileResultDto> {
  assertTauri();
  return invoke('profile_sql_execution_cmd', { profileId, dbName, sql });
}

export async function adviseSqlIndexes(
  profileId: string,
  dbName: string,
  sql: string,
): Promise<IndexAdviceResultDto> {
  assertTauri();
  return invoke('advise_sql_indexes_cmd', { profileId, dbName, sql });
}

export async function inspectOlapClusterMetadata(
  profileId: string,
  dbName?: string | null,
): Promise<OlapClusterSnapshotDto> {
  assertTauri();
  return invoke('inspect_olap_cluster_metadata_cmd', {
    profileId,
    dbName: dbName || null,
  });
}

// ============================================================================
// v0.10.24 DataGrip Parity Power APIs
// ============================================================================

export interface ConsoleSessionInfoDto {
  sessionKey: string;
  profileId: string;
  profileName: string;
  sessionId: string;
  inTransaction: boolean;
  manualMode: boolean;
  pendingStatements: number;
  searchPath: string[];
  lastUsedSecsAgo: number;
}

export interface VisualExplainNodeDto {
  id: string;
  parentId?: string | null;
  operation: string;
  objectName?: string | null;
  indexName?: string | null;
  totalCost: number;
  selfCost: number;
  costPct: number;
  actualTimeMs?: number | null;
  estRows: number;
  actualRows?: number | null;
  rowSkewRatio?: number | null;
  warnings: string[];
  filter?: string | null;
  rawAttributes: Record<string, unknown>;
}

export interface VisualExplainPlanDto {
  dialect: string;
  totalCost: number;
  totalTimeMs?: number | null;
  nodes: VisualExplainNodeDto[];
  bottleneckNodeId?: string | null;
  summaryWarnings: string[];
  rawFormat: string;
}

export interface DbObjectUsageHitDto {
  sourceKind: 'view' | 'routine' | 'trigger' | 'foreign_key' | 'script_file';
  objectName: string;
  schemaName: string;
  filePath?: string | null;
  line: number;
  snippet: string;
}

export interface SafeRenameRefactorPlanDto {
  targetKind: 'table' | 'column';
  schemaName: string;
  tableName: string;
  oldName: string;
  newName: string;
  ddlStatements: string[];
  dependentUsages: DbObjectUsageHitDto[];
  warnings: string[];
}

export interface SchemaCacheSnapshotDto {
  profileId: string;
  updatedAtEpochMs: number;
  signature: string;
  databases: DatabaseMeta[];
  tablesByDb: Record<string, TableMeta[]>;
  columnsByTable: Record<string, ColumnMeta[]>;
  extraObjectsByDb?: Record<string, DbExtraObjectsDto>;
}

export interface StreamingSqlScriptProgressDto {
  jobId: string;
  filePath: string;
  bytesProcessed: number;
  totalBytes: number;
  statementsExecuted: number;
  statementsFailed: number;
  durationMs: number;
  state: 'running' | 'completed' | 'failed' | 'cancelled';
  lastError?: string | null;
  errorsSample: string[];
}

export async function listConsoleSessions(
  profileId?: string | null,
): Promise<ConsoleSessionInfoDto[]> {
  if (!isTauriRuntime()) return [];
  return invoke('list_console_sessions_cmd', { profileId: profileId || null });
}

export async function closeConsoleSession(
  profileId: string,
  sessionId: string,
): Promise<boolean> {
  if (!isTauriRuntime()) return false;
  return invoke('close_console_session_cmd', { profileId, sessionId });
}

export async function setSessionSearchPath(
  profileId: string,
  dbName: string,
  schemas: string[],
  sessionId?: string | null,
): Promise<string[]> {
  assertTauri();
  return invoke('set_session_search_path_cmd', {
    profileId,
    dbName,
    schemas,
    sessionId: sessionId ?? null,
  });
}

export async function explainVisualPlan(
  profileId: string,
  dbName: string,
  sql: string,
  analyze = false,
): Promise<VisualExplainPlanDto> {
  assertTauri();
  return invoke('explain_visual_plan_cmd', { profileId, dbName, sql, analyze });
}

export async function findDatabaseObjectUsages(
  profileId: string,
  dbName: string,
  targetName: string,
  parentTable?: string | null,
  workspaceDir?: string | null,
): Promise<DbObjectUsageHitDto[]> {
  assertTauri();
  return invoke('find_database_object_usages_cmd', {
    profileId,
    dbName,
    targetName,
    parentTable: parentTable ?? null,
    workspaceDir: workspaceDir ?? null,
  });
}

export async function previewSafeRenameRefactor(
  profileId: string,
  dbName: string,
  targetKind: 'table' | 'column',
  tableName: string,
  oldName: string,
  newName: string,
  workspaceDir?: string | null,
): Promise<SafeRenameRefactorPlanDto> {
  assertTauri();
  return invoke('preview_safe_rename_refactor_cmd', {
    profileId,
    dbName,
    targetKind,
    tableName,
    oldName,
    newName,
    workspaceDir: workspaceDir ?? null,
  });
}

const SCHEMA_CACHE_LS_PREFIX = 'pacer.schemaCache.v1.';

export async function loadSchemaCacheSnapshot(
  profileId: string,
): Promise<SchemaCacheSnapshotDto | null> {
  if (!isTauriRuntime()) {
    try {
      const raw = globalThis.localStorage?.getItem(`${SCHEMA_CACHE_LS_PREFIX}${profileId}`);
      return raw ? (JSON.parse(raw) as SchemaCacheSnapshotDto) : null;
    } catch {
      return null;
    }
  }
  return invoke('load_schema_cache_snapshot_cmd', { profileId });
}

export async function saveSchemaCacheSnapshot(
  snapshot: SchemaCacheSnapshotDto,
): Promise<boolean> {
  if (!isTauriRuntime()) {
    try {
      globalThis.localStorage?.setItem(
        `${SCHEMA_CACHE_LS_PREFIX}${snapshot.profileId}`,
        JSON.stringify(snapshot),
      );
      return true;
    } catch {
      return false;
    }
  }
  return invoke('save_schema_cache_snapshot_cmd', { snapshot });
}

export async function runLargeSqlScriptStream(
  profileId: string,
  dbName: string,
  filePath: string,
  continueOnError = false,
  sessionId?: string | null,
): Promise<StreamingSqlScriptProgressDto> {
  assertTauri();
  return invoke('run_large_sql_script_stream_cmd', {
    profileId,
    dbName,
    filePath,
    continueOnError,
    sessionId: sessionId ?? null,
  });
}

// ============================================================================
// v0.10.25 Full Competitor Parity Power APIs
// ============================================================================

export interface ColumnProfileHistogramBinDto {
  label: string;
  count: number;
  pct: number;
}

export interface ColumnDataProfileDto {
  columnName: string;
  inferredType: string;
  totalRows: number;
  nullCount: number;
  nullPct: number;
  distinctCount: number;
  distinctPct: number;
  minValue?: string | null;
  maxValue?: string | null;
  avgValue?: number | null;
  p50Value?: number | null;
  p95Value?: number | null;
  minLen?: number | null;
  maxLen?: number | null;
  avgLen?: number | null;
  topPattern?: string | null;
  topValues: ColumnProfileHistogramBinDto[];
}

export interface TableDataProfileResultDto {
  targetLabel: string;
  sampledRows: number;
  durationMs: number;
  columns: ColumnDataProfileDto[];
}

export interface BlockingSessionNodeDto {
  sessionId: string;
  blockingSessionId?: string | null;
  depth: number;
  isRootBlocker: boolean;
  downstreamBlockedCount: number;
  userName?: string | null;
  host?: string | null;
  dbName?: string | null;
  state?: string | null;
  waitEvent?: string | null;
  waitSeconds: number;
  sqlPreview: string;
}

export interface DeadlockTransactionDto {
  txId: string;
  threadId?: string | null;
  sqlText: string;
  lockDetail: string;
  isVictim: boolean;
}

export interface DeadlockCycleDto {
  detectedAt?: string | null;
  summary: string;
  transactions: DeadlockTransactionDto[];
}

export interface LockBlockingAnalysisDto {
  engine: string;
  rootBlockerCount: number;
  totalBlockedCount: number;
  nodes: BlockingSessionNodeDto[];
  deadlocks: DeadlockCycleDto[];
  summary: string;
}

export interface FederationSourceSpecDto {
  alias: string;
  profileId: string;
  dbName: string;
  tableOrSql: string;
  limit?: number;
}

export interface FederatedQueryOutputDto {
  columns: string[];
  rows: Record<string, unknown>[];
  sourceRowCounts: Record<string, number>;
  durationMs: number;
  summary: string;
}

export interface MigrationIssueItemDto {
  severity: 'error' | 'warn' | 'info';
  category: string;
  construct: string;
  line: number;
  message: string;
  suggestion: string;
}

export interface MigrationAssessmentReportDto {
  sourceDialect: string;
  targetDialect: string;
  compatibilityScore: number;
  totalStatements: number;
  issues: MigrationIssueItemDto[];
  rewrittenSql: string;
  summary: string;
}

export interface MultiTableSeedTableSpecDto {
  tableName: string;
  rowCount?: number;
}

export interface MultiTableSeedResultDto {
  orderedTables: string[];
  insertedCounts: Record<string, number>;
  previewStatements: string[];
  dryRun: boolean;
  durationMs: number;
  summary: string;
}

export interface ServerlessOrRemoteParquetRequest {
  provider: 'turso_libsql' | 'cloudflare_d1' | 'remote_parquet_http' | 'remote_csv_http';
  endpointUrl: string;
  authToken?: string | null;
  accountId?: string | null;
  databaseId?: string | null;
  sql: string;
  limit?: number;
}

export interface RemoteQueryOutputDto {
  provider: string;
  columns: string[];
  rows: Record<string, unknown>[];
  durationMs: number;
  summary: string;
}

export interface RedisClusterNodeSlotDto {
  nodeId: string;
  address: string;
  role: 'master' | 'replica' | string;
  masterId?: string | null;
  slots: string;
  slotCount: number;
  status: string;
}

export interface RedisPrefixMemoryEntryDto {
  prefix: string;
  keyCount: number;
  estimatedBytes: number;
  pct: number;
}

export interface RedisBigKeyEntryDto {
  key: string;
  keyType: string;
  estimatedBytes: number;
  ttlSeconds: number;
}

export interface RedisClusterAndMemoryDto {
  isCluster: boolean;
  totalSlotsCovered: number;
  clusterNodes: RedisClusterNodeSlotDto[];
  sampledKeyCount: number;
  totalEstimatedBytes: number;
  prefixStats: RedisPrefixMemoryEntryDto[];
  bigKeys: RedisBigKeyEntryDto[];
  publishedReceivers?: number | null;
  summary: string;
}

export async function profileTableOrQueryData(
  profileId: string,
  dbName: string,
  sqlOrTable: string,
  isTable = true,
  sampleLimit = 5000,
): Promise<TableDataProfileResultDto> {
  assertTauri();
  return invoke('profile_table_data_cmd', {
    profileId,
    dbName,
    sqlOrTable,
    isTable,
    sampleLimit,
  });
}

export async function analyzeLockBlockingTree(
  profileId: string,
): Promise<LockBlockingAnalysisDto> {
  assertTauri();
  return invoke('analyze_lock_blocking_tree_cmd', { profileId });
}

export async function executeCrossInstanceFederatedSql(
  sources: FederationSourceSpecDto[],
  federatedSql: string,
  limit = 1000,
): Promise<FederatedQueryOutputDto> {
  assertTauri();
  return invoke('execute_cross_instance_federated_sql_cmd', {
    sources,
    federatedSql,
    limit,
  });
}

export async function assessSqlMigrationCompatibility(
  sourceDialect: string,
  targetDialect: string,
  sqlOrDdlBatch: string,
  profileId?: string | null,
  dbName?: string | null,
): Promise<MigrationAssessmentReportDto> {
  assertTauri();
  return invoke('assess_sql_migration_compatibility_cmd', {
    sourceDialect,
    targetDialect,
    sqlOrDdlBatch,
    profileId: profileId ?? null,
    dbName: dbName ?? null,
  });
}

export async function seedMultiTableFkCoordinatedData(
  profileId: string,
  dbName: string,
  tables: MultiTableSeedTableSpecDto[],
  rowsPerRoot = 50,
  distribution: 'uniform' | 'pareto' = 'pareto',
  dryRun = false,
): Promise<MultiTableSeedResultDto> {
  assertTauri();
  return invoke('seed_multi_table_fk_data_cmd', {
    profileId,
    dbName,
    tables,
    rowsPerRoot,
    distribution,
    dryRun,
  });
}

export async function queryServerlessOrRemoteLakehouse(
  request: ServerlessOrRemoteParquetRequest,
): Promise<RemoteQueryOutputDto> {
  assertTauri();
  return invoke('query_serverless_or_remote_lakehouse_cmd', { request });
}

export async function redisInspectClusterAndMemory(
  profileId: string,
  dbIndex = 0,
  sampleKeys = 300,
  publishChannel?: string | null,
  publishMessage?: string | null,
): Promise<RedisClusterAndMemoryDto> {
  assertTauri();
  return invoke('redis_inspect_cluster_and_memory_cmd', {
    profileId,
    dbIndex,
    sampleKeys,
    publishChannel: publishChannel ?? null,
    publishMessage: publishMessage ?? null,
  });
}

// ============================================================================
// v0.10.26 Ultimate Competitor Parity APIs
// ============================================================================

export interface VirtualFkRuleInputDto {
  fromTable: string;
  fromColumn: string;
  toTable: string;
  toColumn: string;
}

export interface RelatedRowsDrillRequestDto {
  profileId: string;
  dbName: string;
  tableName: string;
  rowValues: Record<string, unknown>;
  direction?: 'both' | 'parents' | 'children';
  limitPerRelation?: number;
  virtualFks?: VirtualFkRuleInputDto[];
}

export interface RelatedRowsLinkResultDto {
  relationKind: 'parent' | 'child';
  constraintName: string;
  sourceTable: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  matchValue: string;
  sqlExecuted: string;
  columns: string[];
  rows: Record<string, unknown>[];
  rowCount: number;
  truncated: boolean;
  error?: string | null;
}

export interface RelatedRowsDrillResultDto {
  tableName: string;
  parentLinks: RelatedRowsLinkResultDto[];
  childLinks: RelatedRowsLinkResultDto[];
  totalRelations: number;
  durationMs: number;
  summary: string;
}

export interface BinaryPayloadDecodeRequestDto {
  rawValue: string;
  encodingHint?: 'auto' | 'hex' | 'base64' | 'utf8' | 'jwt' | 'gzip' | 'zlib' | 'msgpack' | 'protobuf';
  protoFieldMap?: Record<string, string>;
}

export interface BinaryDecodedLayerDto {
  layer: string;
  format: string;
  summary: string;
  previewText: string;
  structuredJson?: unknown;
  byteLength: number;
}

export interface BinaryPayloadDecodeResultDto {
  detectedChain: string[];
  layers: BinaryDecodedLayerDto[];
  finalFormat: string;
  finalPreview: string;
  jwtExpired?: boolean | null;
  byteLength: number;
  warnings: string[];
}

export interface RoutineDebugRequestDto {
  profileId: string;
  dbName: string;
  routineName: string;
  routineBody: string;
  parameters: Record<string, string>;
  breakpoints: number[];
  dryRunRollback?: boolean;
  maxSteps?: number;
}

export interface RoutineDebugFrameDto {
  stepIndex: number;
  lineNumber: number;
  statement: string;
  hitBreakpoint: boolean;
  callStack: string[];
  variables: Record<string, string>;
  elapsedMs: number;
  status: 'ok' | 'breakpoint' | 'error' | 'returned';
  outputNote?: string | null;
}

export interface RoutineDebugResultDto {
  routineName: string;
  dialect: string;
  engineMode: 'pldbgapi_live' | 'savepoint_trace' | 'static_trace';
  dryRunRolledBack: boolean;
  frames: RoutineDebugFrameDto[];
  finalVariables: Record<string, string>;
  warnings: string[];
  durationMs: number;
}

export interface WorkspaceGitRequestDto {
  workspacePath: string;
  action:
    | 'status'
    | 'branches'
    | 'checkout'
    | 'log_graph'
    | 'blame'
    | 'diff'
    | 'stage'
    | 'unstage'
    | 'commit'
    | 'pull'
    | 'push';
  targetPath?: string | null;
  branchName?: string | null;
  commitMessage?: string | null;
  limit?: number | null;
}

export interface GitFileStatusDto {
  path: string;
  indexStatus: string;
  workTreeStatus: string;
  staged: boolean;
  conflicted: boolean;
}

export interface GitCommitNodeDto {
  hash: string;
  shortHash: string;
  parents: string[];
  author: string;
  date: string;
  subject: string;
  refs: string[];
  graphLine: string;
}

export interface GitBlameLineDto {
  lineNumber: number;
  commitHash: string;
  author: string;
  date: string;
  content: string;
}

export interface WorkspaceGitResultDto {
  isGitRepo: boolean;
  currentBranch: string;
  ahead: number;
  behind: number;
  files: GitFileStatusDto[];
  branches: string[];
  commits: GitCommitNodeDto[];
  blameLines: GitBlameLineDto[];
  diffText: string;
  stdout: string;
  summary: string;
}

export interface MppLakeStreamRequestDto {
  mode:
    | 'doris_starrocks_ops'
    | 'cloud_warehouse_sql'
    | 'elasticsearch_deep'
    | 'kafka_topic_browse'
    | 'timeseries_downsample';
  profileId?: string | null;
  dbName?: string | null;
  endpointUrl?: string | null;
  authHeader?: string | null;
  engineVendor?: string | null;
  indexOrTopic?: string | null;
  sqlOrDsl?: string | null;
  bucketInterval?: string | null;
  limit?: number | null;
}

export interface MppLakeStreamResultDto {
  mode: string;
  vendor: string;
  summary: string;
  columns: string[];
  rows: Record<string, unknown>[];
  mappingFields: string[];
  shardsOrNodes: Record<string, unknown>[];
  jobsOrPolicies: Record<string, unknown>[];
  rawJsonPreview?: string | null;
  durationMs: number;
}

export interface ParallelBackupRequestDto {
  profileId: string;
  dbName: string;
  tables: string[];
  outputDir: string;
  concurrency?: number;
  chunkRows?: number;
  compressGzip?: boolean;
  presignedUploadUrl?: string | null;
}

export interface ParallelBackupTableDigestDto {
  tableName: string;
  fileName: string;
  rowCount: number;
  bytesWritten: number;
  sha256: string;
  durationMs: number;
}

export interface ParallelBackupResultDto {
  archiveDir: string;
  manifestPath: string;
  totalTables: number;
  totalRows: number;
  totalBytes: number;
  tables: ParallelBackupTableDigestDto[];
  uploadedRemote: boolean;
  durationMs: number;
  summary: string;
}

export interface SelectiveRestoreRequestDto {
  profileId: string;
  dbName: string;
  manifestPath: string;
  tables: string[];
  truncateBeforeRestore?: boolean;
  dryRun?: boolean;
}

export interface SelectiveRestoreResultDto {
  restoredTables: string[];
  totalRowsRestored: number;
  verifiedChecksums: boolean;
  dryRun: boolean;
  warnings: string[];
  durationMs: number;
  summary: string;
}

export interface NotebookCellSpecDto {
  cellId: string;
  alias: string;
  profileId: string;
  dbName: string;
  sql: string;
  useAnalyticalChain?: boolean;
}

export interface NotebookPipelineRequestDto {
  cells: NotebookCellSpecDto[];
  rowLimitPerCell?: number;
}

export interface NotebookCellRunResultDto {
  cellId: string;
  alias: string;
  columns: string[];
  rows: Record<string, unknown>[];
  rowCount: number;
  durationMs: number;
  engineUsed: string;
  error?: string | null;
}

export interface NotebookPipelineResultDto {
  results: NotebookCellRunResultDto[];
  totalDurationMs: number;
  summary: string;
}

export interface AutomationCatchUpRequestDto {
  nowEpochMs?: number;
  policy: 'skip' | 'run_latest_once';
  dryRun?: boolean;
}

export interface AutomationCatchUpEntryDto {
  taskId: string;
  taskName: string;
  cronExpr: string;
  missedSlots: number;
  actionTaken: string;
  lastRunAt?: string | null;
}

export interface AutomationCatchUpResultDto {
  checkedTasks: number;
  missedTasks: number;
  executedCount: number;
  entries: AutomationCatchUpEntryDto[];
  summary: string;
}

export async function relatedRowsDrillDown(
  request: RelatedRowsDrillRequestDto,
): Promise<RelatedRowsDrillResultDto> {
  if (!isNativeRuntime()) {
    return {
      tableName: request.tableName,
      parentLinks: [],
      childLinks: [],
      totalRelations: 0,
      durationMs: 0,
      summary: '非桌面运行态未执行关联行钻取',
    };
  }
  return invoke('related_rows_drill_down_cmd', { request });
}

export async function decodeBinaryPayload(
  request: BinaryPayloadDecodeRequestDto,
): Promise<BinaryPayloadDecodeResultDto> {
  if (!isNativeRuntime()) {
    return {
      detectedChain: ['utf8'],
      layers: [
        {
          layer: 'raw',
          format: 'utf8',
          summary: '原始文本',
          previewText: request.rawValue,
          byteLength: request.rawValue.length,
        },
      ],
      finalFormat: 'utf8',
      finalPreview: request.rawValue,
      jwtExpired: null,
      byteLength: request.rawValue.length,
      warnings: [],
    };
  }
  return invoke('decode_binary_payload_cmd', { request });
}

export async function routineDebugStepRun(
  request: RoutineDebugRequestDto,
): Promise<RoutineDebugResultDto> {
  if (!isNativeRuntime()) {
    return {
      routineName: request.routineName,
      dialect: 'sql',
      engineMode: 'static_trace',
      dryRunRolledBack: request.dryRunRollback ?? true,
      frames: [],
      finalVariables: { ...request.parameters },
      warnings: ['当前为非桌面运行态'],
      durationMs: 0,
    };
  }
  return invoke('routine_debug_step_run_cmd', { request });
}

export async function workspaceGitExec(
  request: WorkspaceGitRequestDto,
): Promise<WorkspaceGitResultDto> {
  if (!isNativeRuntime()) {
    return {
      isGitRepo: false,
      currentBranch: '',
      ahead: 0,
      behind: 0,
      files: [],
      branches: [],
      commits: [],
      blameLines: [],
      diffText: '',
      stdout: '',
      summary: '仅桌面运行态支持本地工作区 Git 操作',
    };
  }
  return invoke('workspace_git_exec_cmd', { request });
}

export async function mppLakeStreamInspect(
  request: MppLakeStreamRequestDto,
): Promise<MppLakeStreamResultDto> {
  if (!isNativeRuntime()) {
    return {
      mode: request.mode,
      vendor: request.engineVendor ?? 'auto',
      summary: '仅桌面运行态支持实时多引擎探测',
      columns: [],
      rows: [],
      mappingFields: [],
      shardsOrNodes: [],
      jobsOrPolicies: [],
      rawJsonPreview: null,
      durationMs: 0,
    };
  }
  return invoke('mpp_lake_stream_inspect_cmd', { request });
}

export async function parallelChunkedBackup(
  request: ParallelBackupRequestDto,
): Promise<ParallelBackupResultDto> {
  assertTauri();
  return invoke('parallel_chunked_backup_cmd', { request });
}

export async function selectiveTableRestore(
  request: SelectiveRestoreRequestDto,
): Promise<SelectiveRestoreResultDto> {
  assertTauri();
  return invoke('selective_table_restore_cmd', { request });
}

export async function notebookExecutePipeline(
  request: NotebookPipelineRequestDto,
): Promise<NotebookPipelineResultDto> {
  assertTauri();
  return invoke('notebook_execute_pipeline_cmd', { request });
}

export async function automationCatchUpMissedRuns(
  request: AutomationCatchUpRequestDto,
): Promise<AutomationCatchUpResultDto> {
  if (!isNativeRuntime()) {
    return {
      checkedTasks: 0,
      missedTasks: 0,
      executedCount: 0,
      entries: [],
      summary: '仅桌面运行态支持后台守护任务补跑',
    };
  }
  return invoke('automation_catch_up_missed_runs_cmd', { request });
}

// ============================================================================
// v0.10.27 Next-Gen Competitor Parity APIs
// ============================================================================

export interface VectorSemanticExploreRequestDto {
  mode: 'inspect_stats' | 'knn_search' | 'build_index_ddl' | 'pca_projection' | 'external_rest_search';
  profileId?: string | null;
  dbName?: string | null;
  tableName?: string | null;
  vectorColumn?: string | null;
  idColumn?: string | null;
  labelColumn?: string | null;
  metric?: 'cosine' | 'l2' | 'ip';
  indexType?: 'hnsw' | 'ivfflat';
  hnswM?: number;
  hnswEfConstruction?: number;
  ivfLists?: number;
  queryVector?: number[];
  sampleVectors?: { id: string; label?: string; values: number[] }[];
  topK?: number;
  endpointUrl?: string | null;
  authHeader?: string | null;
  collectionName?: string | null;
  vendor?: 'pgvector' | 'oceanbase' | 'tidb' | 'milvus' | 'qdrant';
}

export interface VectorPointProjectionDto {
  id: string;
  label: string;
  x: number;
  y: number;
  norm: number;
  dimension: number;
  distance?: number | null;
}

export interface VectorSemanticExploreResultDto {
  mode: string;
  vendor: string;
  dimension: number;
  avgNorm: number;
  sparsityRatio: number;
  generatedDdl: string;
  executedSql: string;
  columns: string[];
  rows: Record<string, unknown>[];
  projections: VectorPointProjectionDto[];
  summary: string;
  durationMs: number;
}

export interface SshJumpHopSpecDto {
  host: string;
  port: number;
  username: string;
  authKind: 'password' | 'private_key';
  secret?: string | null;
  privateKeyPath?: string | null;
  passphrase?: string | null;
}

export interface CloudTunnelRequestDto {
  action:
    | 'list_kube_contexts'
    | 'start_k8s_forward'
    | 'start_ssh_jump_chain'
    | 'list_active_tunnels'
    | 'stop_tunnel';
  kubeconfigPath?: string | null;
  kubeContext?: string | null;
  namespace?: string | null;
  resourceTarget?: string | null;
  remotePort?: number | null;
  localPort?: number | null;
  hops?: SshJumpHopSpecDto[];
  targetHost?: string | null;
  targetPort?: number | null;
  tunnelId?: string | null;
}

export interface KubeContextInfoDto {
  name: string;
  cluster: string;
  namespace: string;
  server: string;
  isCurrent: boolean;
}

export interface ActiveCloudTunnelDto {
  tunnelId: string;
  kind: 'k8s_port_forward' | 'ssh_proxy_jump';
  label: string;
  localHost: string;
  localPort: number;
  remoteTarget: string;
  hopCount: number;
  status: 'running' | 'stopped' | 'error';
  createdAtMs: number;
}

export interface CloudTunnelResultDto {
  action: string;
  kubeContexts: KubeContextInfoDto[];
  activeTunnels: ActiveCloudTunnelDto[];
  tunnel?: ActiveCloudTunnelDto | null;
  summary: string;
}

export interface RoutineDebugSessionActionRequestDto {
  action: 'start' | 'step_over' | 'step_into' | 'continue' | 'set_variable' | 'stop';
  sessionId?: string | null;
  profileId?: string | null;
  dbName?: string | null;
  routineName?: string | null;
  routineBody?: string | null;
  parameters?: Record<string, string>;
  breakpoints?: number[];
  dryRunRollback?: boolean;
  variableName?: string | null;
  variableValue?: string | null;
}

export interface RoutineDebugSessionStateDto {
  sessionId: string;
  routineName: string;
  dialect: string;
  engineMode: 'pldbgapi_live' | 'live_tx_step' | 'static_step';
  status: 'paused' | 'running' | 'completed' | 'stopped' | 'error';
  currentStepIndex: number;
  totalSteps: number;
  currentLineNumber: number;
  currentStatement: string;
  dryRunRolledBack: boolean;
  callStack: string[];
  variables: Record<string, string>;
  historyFrames: RoutineDebugFrameDto[];
  warnings: string[];
  summary: string;
}

export interface StreamingVolumeBackupRequestDto {
  profileId: string;
  dbName: string;
  tables: string[];
  outputDir: string;
  rowsPerVolume?: number;
  concurrency?: number;
  compressZip?: boolean;
}

export interface StreamingVolumePartDto {
  tableName: string;
  partIndex: number;
  fileName: string;
  rowCount: number;
  bytesWritten: number;
  sha256: string;
}

export interface StreamingVolumeBackupResultDto {
  manifestVersion: number;
  archiveDir: string;
  manifestPath: string;
  totalTables: number;
  totalVolumes: number;
  totalRows: number;
  totalBytes: number;
  estimatedPeakMemMb: number;
  volumes: StreamingVolumePartDto[];
  durationMs: number;
  summary: string;
}

export interface StreamingVolumeRestoreRequestDto {
  profileId: string;
  dbName: string;
  manifestPath: string;
  tables: string[];
  truncateBeforeRestore?: boolean;
  dryRun?: boolean;
}

export interface StreamingVolumeRestoreResultDto {
  restoredTables: string[];
  volumesProcessed: number;
  totalRowsRestored: number;
  verifiedChecksums: boolean;
  dryRun: boolean;
  warnings: string[];
  durationMs: number;
  summary: string;
}

export interface GraphAndClickhouseRequestDto {
  mode: 'neo4j_cypher' | 'nebulagraph_ngql' | 'clickhouse_deep_ops';
  profileId?: string | null;
  dbName?: string | null;
  endpointUrl?: string | null;
  username?: string | null;
  password?: string | null;
  queryText?: string | null;
  limit?: number | null;
}

export interface GraphVisualNodeDto {
  id: string;
  labels: string[];
  displayLabel: string;
  properties: Record<string, unknown>;
}

export interface GraphVisualEdgeDto {
  id: string;
  source: string;
  target: string;
  relationType: string;
  properties: Record<string, unknown>;
}

export interface GraphAndClickhouseResultDto {
  mode: string;
  nodes: GraphVisualNodeDto[];
  edges: GraphVisualEdgeDto[];
  partsStats: Record<string, unknown>[];
  replicationQueue: Record<string, unknown>[];
  mvPipelineEdges: { sourceTable: string; viewName: string; targetTable: string; engine: string }[];
  columns: string[];
  rows: Record<string, unknown>[];
  summary: string;
  durationMs: number;
}

export interface LocalColumnLineageEdgeDto {
  sourceTable: string;
  sourceColumn: string;
  targetName: string;
  targetColumn: string;
  transformExpr: string;
  relationKind: 'direct' | 'expression' | 'aggregate' | 'cte';
}

export interface LocalColumnLineageRequestDto {
  sql: string;
  dialect?: string;
  targetObjectName?: string | null;
  droppedOrAlteredColumn?: string | null;
}

export interface LocalColumnLineageResultDto {
  edges: LocalColumnLineageEdgeDto[];
  impactedOutputs: string[];
  referencedTables: string[];
  warnings: string[];
  summary: string;
}

export interface TrayResidentStatusDto {
  trayInitialized: boolean;
  keepInTrayEnabled: boolean;
  platformSupported: boolean;
  summary: string;
}

export async function vectorSemanticExplore(
  request: VectorSemanticExploreRequestDto,
): Promise<VectorSemanticExploreResultDto> {
  if (!isNativeRuntime()) {
    return {
      mode: request.mode,
      vendor: request.vendor ?? 'pgvector',
      dimension: 0,
      avgNorm: 0,
      sparsityRatio: 0,
      generatedDdl: '',
      executedSql: '',
      columns: [],
      rows: [],
      projections: [],
      summary: '仅桌面运行态支持向量引擎检索',
      durationMs: 0,
    };
  }
  return invoke('vector_semantic_explore_cmd', { request });
}

export async function cloudTunnelManage(
  request: CloudTunnelRequestDto,
): Promise<CloudTunnelResultDto> {
  if (!isNativeRuntime()) {
    return {
      action: request.action,
      kubeContexts: [],
      activeTunnels: [],
      tunnel: null,
      summary: '仅桌面运行态支持云原生私网隧道托管',
    };
  }
  return invoke('cloud_tunnel_manage_cmd', { request });
}

export async function routineDebugSessionAction(
  request: RoutineDebugSessionActionRequestDto,
): Promise<RoutineDebugSessionStateDto> {
  if (!isNativeRuntime()) {
    return {
      sessionId: request.sessionId ?? 'browser-preview',
      routineName: request.routineName ?? 'routine',
      dialect: 'sql',
      engineMode: 'static_step',
      status: 'completed',
      currentStepIndex: 0,
      totalSteps: 0,
      currentLineNumber: 1,
      currentStatement: '',
      dryRunRolledBack: request.dryRunRollback ?? true,
      callStack: [],
      variables: { ...(request.parameters ?? {}) },
      historyFrames: [],
      warnings: ['当前为非桌面运行态'],
      summary: '非桌面运行态未启动交互调试会话',
    };
  }
  return invoke('routine_debug_session_action_cmd', { request });
}

export async function streamingVolumeBackup(
  request: StreamingVolumeBackupRequestDto,
): Promise<StreamingVolumeBackupResultDto> {
  assertTauri();
  return invoke('streaming_volume_backup_cmd', { request });
}

export async function streamingVolumeRestore(
  request: StreamingVolumeRestoreRequestDto,
): Promise<StreamingVolumeRestoreResultDto> {
  assertTauri();
  return invoke('streaming_volume_restore_cmd', { request });
}

export async function graphAndClickhouseOps(
  request: GraphAndClickhouseRequestDto,
): Promise<GraphAndClickhouseResultDto> {
  if (!isNativeRuntime()) {
    return {
      mode: request.mode,
      nodes: [],
      edges: [],
      partsStats: [],
      replicationQueue: [],
      mvPipelineEdges: [],
      columns: [],
      rows: [],
      summary: '仅桌面运行态支持图库与列式引擎深度观测',
      durationMs: 0,
    };
  }
  return invoke('graph_and_clickhouse_ops_cmd', { request });
}

export async function analyzeColumnLineageLocal(
  request: LocalColumnLineageRequestDto,
): Promise<LocalColumnLineageResultDto> {
  if (!isNativeRuntime()) {
    return {
      edges: [],
      impactedOutputs: [],
      referencedTables: [],
      warnings: [],
      summary: '仅桌面运行态执行本地字段血缘分析',
    };
  }
  return invoke('analyze_column_lineage_local_cmd', { request });
}

export async function setTrayResidentPolicy(
  keepInTray: boolean,
): Promise<TrayResidentStatusDto> {
  if (!isNativeRuntime()) {
    return {
      trayInitialized: false,
      keepInTrayEnabled: keepInTray,
      platformSupported: false,
      summary: '非桌面运行态不支持系统托盘常驻',
    };
  }
  return invoke('set_tray_resident_policy_cmd', { keepInTray });
}

export async function getTrayResidentStatus(): Promise<TrayResidentStatusDto> {
  if (!isNativeRuntime()) {
    return {
      trayInitialized: false,
      keepInTrayEnabled: false,
      platformSupported: false,
      summary: '非桌面运行态',
    };
  }
  return invoke('get_tray_resident_status_cmd');
}

// ============================================================================
// v0.10.28 Omni Flagship Competitor Parity APIs (Locked Shared Contract)
// ============================================================================

export type CompetitorSourceType =
  | 'navicat_ncx'
  | 'datagrip_xml'
  | 'tableplus_json'
  | 'heidisql_txt'
  | 'env_or_dsn';

export interface CompetitorConfigCandidateDto {
  sourceType: CompetitorSourceType;
  label: string;
  filePath: string;
  sizeBytes: number;
  detectedCountHint: number;
}

export interface CompetitorImportRequestDto {
  sourceType: CompetitorSourceType;
  content?: string | null;
  filePath?: string | null;
  saveToWorkspace?: boolean;
  targetProjectId?: string | null;
  defaultEnv?: EnvLevel | null;
}

export interface ImportedCompetitorProfileSummaryDto {
  id: string;
  name: string;
  engine: string;
  host: string;
  port: number;
  database: string;
  username: string;
  hasPasswordStoredInVault: boolean;
  sourceType: CompetitorSourceType;
  warnings: string[];
}

export interface CompetitorImportResultDto {
  sourceType: CompetitorSourceType;
  parsedCount: number;
  savedCount: number;
  skippedCount: number;
  profiles: ImportedCompetitorProfileSummaryDto[];
  warnings: string[];
  summary: string;
}

export interface VisualColumnSpecDto {
  originalName?: string | null;
  name: string;
  dataType: string;
  nullable: boolean;
  defaultValue?: string | null;
  comment?: string | null;
  primaryKey?: boolean;
  autoIncrement?: boolean;
  drop?: boolean;
}

export interface VisualIndexSpecDto {
  originalName?: string | null;
  name: string;
  columns: string[];
  unique: boolean;
  drop?: boolean;
}

export interface VisualForeignKeySpecDto {
  originalName?: string | null;
  name: string;
  columns: string[];
  refTable: string;
  refColumns: string[];
  onDelete?: string | null;
  onUpdate?: string | null;
  drop?: boolean;
}

export interface VisualCheckSpecDto {
  originalName?: string | null;
  name: string;
  expression: string;
  drop?: boolean;
}

export interface VisualModifyTableRequestDto {
  profileId?: string | null;
  dialect: string;
  database?: string | null;
  tableName: string;
  newTableName?: string | null;
  tableComment?: string | null;
  originalTableComment?: string | null;
  partitionClause?: string | null;
  originalColumns: VisualColumnSpecDto[];
  desiredColumns: VisualColumnSpecDto[];
  originalIndexes?: VisualIndexSpecDto[];
  desiredIndexes?: VisualIndexSpecDto[];
  originalForeignKeys?: VisualForeignKeySpecDto[];
  desiredForeignKeys?: VisualForeignKeySpecDto[];
  originalChecks?: VisualCheckSpecDto[];
  desiredChecks?: VisualCheckSpecDto[];
}

export interface VisualAlterRiskItemDto {
  code: string;
  severity: 'HIGH' | 'MEDIUM' | 'INFO';
  target: string;
  message: string;
}

export interface VisualModifyTablePlanDto {
  dialect: string;
  tableName: string;
  statements: string[];
  fullSql: string;
  destructiveCount: number;
  risks: VisualAlterRiskItemDto[];
  summary: string;
}

export interface DataDictionaryExportRequestDto {
  profileId: string;
  database: string;
  format: 'html' | 'markdown';
  tableFilter?: string | null;
  includeIndexes?: boolean;
  includeForeignKeys?: boolean;
  includePiiBadges?: boolean;
  outputPath?: string | null;
}

export interface DataDictionaryExportResultDto {
  database: string;
  format: 'html' | 'markdown';
  tableCount: number;
  columnCount: number;
  piiColumnCount: number;
  relationCount: number;
  savedPath?: string | null;
  content: string;
  summary: string;
}

export interface CrossDbColumnMappingDto {
  sourceColumn: string;
  targetColumn: string;
  maskTransform?: 'none' | 'phone' | 'email' | 'id_card' | 'hash' | null;
}

export interface CrossDbTableSyncRequestDto {
  mode: 'preview' | 'apply';
  sourceProfileId: string;
  sourceDb: string;
  sourceTable: string;
  targetProfileId: string;
  targetDb: string;
  targetTable: string;
  keyColumns: string[];
  columnMappings?: CrossDbColumnMappingDto[];
  includeInserts?: boolean;
  includeUpdates?: boolean;
  includeDeletes?: boolean;
  maxRows?: number;
  batchSize?: number;
}

export interface CrossDbSyncRowSampleDto {
  action: 'INSERT' | 'UPDATE' | 'DELETE';
  keyDisplay: string;
  changedColumns: string[];
  beforePreview?: string | null;
  afterPreview?: string | null;
}

export interface CrossDbTableSyncResultDto {
  mode: 'preview' | 'apply';
  sourceCount: number;
  targetCount: number;
  toInsert: number;
  toUpdate: number;
  toDelete: number;
  unchanged: number;
  appliedRows: number;
  maskedColumns: string[];
  samples: CrossDbSyncRowSampleDto[];
  previewSql: string;
  warnings: string[];
  durationMs: number;
  summary: string;
}

export interface StudioSqlUnitTestCaseDto {
  name: string;
  setupSql?: string | null;
  actSql: string;
  assertionMode: 'EXPECTED_SCALAR' | 'EXPECTED_ROW_COUNT' | 'ZERO_ROWS' | 'NOT_EMPTY' | 'NO_ERROR';
  expectedValue?: string | null;
}

export interface StudioSqlUnitTestSuiteRequestDto {
  profileId: string;
  database?: string | null;
  suiteName: string;
  cases: StudioSqlUnitTestCaseDto[];
  junitOutputPath?: string | null;
}

export interface StudioSqlUnitTestCaseOutcomeDto {
  name: string;
  passed: boolean;
  durationMs: number;
  actualSummary: string;
  message: string;
}

export interface StudioSqlUnitTestSuiteResultDto {
  suiteName: string;
  total: number;
  passed: number;
  failed: number;
  rolledBackCleanly: boolean;
  durationMs: number;
  outcomes: StudioSqlUnitTestCaseOutcomeDto[];
  junitXml: string;
  savedJunitPath?: string | null;
  summary: string;
}

export interface StudioSarifExportRequestDto {
  sql: string;
  dialect?: string | null;
  sourceUri?: string | null;
  outputPath?: string | null;
}

export interface StudioSarifExportResultDto {
  issueCount: number;
  errorCount: number;
  warningCount: number;
  sarifJson: string;
  savedPath?: string | null;
  summary: string;
}

export interface FkLookupRequestDto {
  profileId: string;
  database: string;
  parentTable: string;
  parentColumn: string;
  labelColumn?: string | null;
  keyword?: string | null;
  limit?: number;
}

export interface FkLookupCandidateDto {
  value: string;
  label: string;
  extraPreview?: string | null;
}

export interface StudioLogicalShardTargetDto {
  shardId: string;
  profileId: string;
  database: string;
  physicalTable?: string | null;
}

export interface StudioLogicalShardQueryRequestDto {
  logicalTable: string;
  sql: string;
  shards: StudioLogicalShardTargetDto[];
  maxRowsPerShard?: number;
  maxTotalRows?: number;
}

export interface StudioShardExecutionStatDto {
  shardId: string;
  profileId: string;
  database: string;
  rowCount: number;
  durationMs: number;
  error?: string | null;
}

export interface StudioLogicalShardQueryResultDto {
  columns: string[];
  rows: (string | number | boolean | null)[][];
  totalRows: number;
  shardStats: StudioShardExecutionStatDto[];
  aggregatedSummary?: Record<string, string | number | null> | null;
  durationMs: number;
  summary: string;
}

export async function discoverCompetitorConfigs(): Promise<CompetitorConfigCandidateDto[]> {
  if (!isNativeRuntime()) {
    return [];
  }
  return invoke('discover_competitor_configs_cmd');
}

export async function importCompetitorConnections(
  request: CompetitorImportRequestDto,
): Promise<CompetitorImportResultDto> {
  if (!isNativeRuntime()) {
    return {
      sourceType: request.sourceType,
      parsedCount: 0,
      savedCount: 0,
      skippedCount: 0,
      profiles: [],
      warnings: ['当前为非桌面运行态，请使用桌面客户端执行凭据安全导入'],
      summary: '非桌面运行态未导入连接',
    };
  }
  return invoke('import_competitor_connections_cmd', { request });
}

export async function generateModifyTableAlterDdl(
  request: VisualModifyTableRequestDto,
): Promise<VisualModifyTablePlanDto> {
  if (!isNativeRuntime()) {
    return {
      dialect: request.dialect,
      tableName: request.tableName,
      statements: [],
      fullSql: '-- 非桌面运行态暂不生成服务端校验 DDL',
      destructiveCount: 0,
      risks: [],
      summary: '非桌面运行态',
    };
  }
  return invoke('generate_modify_table_alter_ddl_cmd', { request });
}

export async function generateDatabaseDictionaryDoc(
  request: DataDictionaryExportRequestDto,
): Promise<DataDictionaryExportResultDto> {
  if (!isNativeRuntime()) {
    return {
      database: request.database,
      format: request.format,
      tableCount: 0,
      columnCount: 0,
      piiColumnCount: 0,
      relationCount: 0,
      savedPath: null,
      content: '',
      summary: '仅桌面运行态支持生成本地离线数据字典',
    };
  }
  return invoke('generate_database_dictionary_doc_cmd', { request });
}

export async function crossDbTableDataSync(
  request: CrossDbTableSyncRequestDto,
): Promise<CrossDbTableSyncResultDto> {
  if (!isNativeRuntime()) {
    return {
      mode: request.mode,
      sourceCount: 0,
      targetCount: 0,
      toInsert: 0,
      toUpdate: 0,
      toDelete: 0,
      unchanged: 0,
      appliedRows: 0,
      maskedColumns: [],
      samples: [],
      previewSql: '',
      warnings: ['仅桌面运行态支持跨库数据同步'],
      durationMs: 0,
      summary: '非桌面运行态',
    };
  }
  return invoke('cross_db_table_data_sync_cmd', { request });
}

export async function runSqlUnitTestSuite(
  request: StudioSqlUnitTestSuiteRequestDto,
): Promise<StudioSqlUnitTestSuiteResultDto> {
  if (!isNativeRuntime()) {
    return {
      suiteName: request.suiteName,
      total: request.cases.length,
      passed: 0,
      failed: 0,
      rolledBackCleanly: true,
      durationMs: 0,
      outcomes: [],
      junitXml: '',
      savedJunitPath: null,
      summary: '仅桌面运行态支持本地事务沙盒单元测试',
    };
  }
  return invoke('run_sql_unit_test_suite_cmd', { request });
}

export async function exportSqlLintSarif(
  request: StudioSarifExportRequestDto,
): Promise<StudioSarifExportResultDto> {
  if (!isNativeRuntime()) {
    return {
      issueCount: 0,
      errorCount: 0,
      warningCount: 0,
      sarifJson: '{"version":"2.1.0","runs":[]}',
      savedPath: null,
      summary: '非桌面运行态',
    };
  }
  return invoke('export_sql_lint_sarif_cmd', { request });
}

export async function lookupFkCandidateRows(
  request: FkLookupRequestDto,
): Promise<FkLookupCandidateDto[]> {
  if (!isNativeRuntime()) {
    return [];
  }
  return invoke('lookup_fk_candidate_rows_cmd', { request });
}

export async function logicalShardQueryStudio(
  request: StudioLogicalShardQueryRequestDto,
): Promise<StudioLogicalShardQueryResultDto> {
  if (!isNativeRuntime()) {
    return {
      columns: [],
      rows: [],
      totalRows: 0,
      shardStats: [],
      aggregatedSummary: null,
      durationMs: 0,
      summary: '仅桌面运行态支持本地多库逻辑分片广播查询',
    };
  }
  return invoke('logical_shard_query_studio_cmd', { request });
}

// ============================================================================
// v0.10.29 Zenith Competitor Excellence APIs (Locked Shared Contract)
// ============================================================================

export interface ObjectQuickDocRequestDto {
  profileId: string;
  database: string;
  objectName: string;
  sampleLimit?: number;
}

export interface ObjectQuickDocColumnDto {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  defaultValue?: string | null;
  comment?: string | null;
}

export interface ObjectQuickDocResultDto {
  database: string;
  objectName: string;
  objectKind: string;
  dialect: string;
  estimatedRows: number;
  comment?: string | null;
  primaryKeys: string[];
  indexes: string[];
  foreignKeys: string[];
  ddlPreview: string;
  columns: ObjectQuickDocColumnDto[];
  sampleColumns: string[];
  sampleRows: (string | number | boolean | null)[][];
  summary: string;
}

export interface SqlStructureOutlineRequestDto {
  sql: string;
  dialect?: string | null;
}

export interface SqlStructureCteNodeDto {
  name: string;
  startLine: number;
  endLine: number;
  dependencies: string[];
  referencedTables: string[];
  isolatedRunSql: string;
}

export interface SqlStructureStatementNodeDto {
  index: number;
  kind: string;
  label: string;
  startLine: number;
  endLine: number;
  referencedTables: string[];
  subqueryDepth: number;
  sqlPreview: string;
}

export interface SqlStructureOutlineResultDto {
  statementCount: number;
  statements: SqlStructureStatementNodeDto[];
  ctes: SqlStructureCteNodeDto[];
  allTables: string[];
  warnings: string[];
  summary: string;
}

export interface SurgicalJsonPathUpdateRequestDto {
  dialect: string;
  database?: string | null;
  tableName: string;
  jsonColumn: string;
  jsonPath: string;
  operation: 'set' | 'remove';
  newValueJson?: string | null;
  expectedOldValueJson?: string | null;
  pkColumns: string[];
  pkValues: (string | number | boolean | null)[];
}

export interface SurgicalJsonPathUpdateResultDto {
  dialect: string;
  normalizedPath: string;
  sql: string;
  optimisticWhereApplied: boolean;
  warnings: string[];
  summary: string;
}

export interface LiveTableTailRequestDto {
  profileId: string;
  database: string;
  tableName: string;
  cursorColumn?: string | null;
  lastCursorValue?: string | null;
  filterKeyword?: string | null;
  limit?: number;
}

export interface LiveTableTailResultDto {
  tableName: string;
  cursorColumn: string;
  nextCursorValue?: string | null;
  columns: string[];
  rows: (string | number | boolean | null)[][];
  newRowCount: number;
  durationMs: number;
  summary: string;
}

export interface DirtyImportCleanRulesDto {
  trimWhitespace?: boolean;
  emptyToNull?: boolean;
  stripCurrencyThousands?: boolean;
  normalizeIsoDates?: boolean;
  caseMode?: 'none' | 'upper' | 'lower' | null;
  regexPattern?: string | null;
  regexReplacement?: string | null;
  regexTargetColumns?: string[];
  deduplicateColumns?: string[];
  deduplicateKeep?: 'first' | 'last';
}

export interface DirtyImportCleanRequestDto {
  filePath: string;
  format?: IoFormat | null;
  sheetName?: string | null;
  hasHeaders?: boolean;
  maxPreviewRows?: number;
  rules: DirtyImportCleanRulesDto;
  applyToFilePath?: string | null;
}

export interface DirtyImportCleanStatsDto {
  inputRows: number;
  outputRows: number;
  trimmedCells: number;
  nullifiedCells: number;
  currencyNormalizedCells: number;
  dateNormalizedCells: number;
  caseChangedCells: number;
  regexReplacedCells: number;
  deduplicatedRows: number;
}

export interface DirtyImportCleanResultDto {
  columns: string[];
  beforeRows: (string | number | boolean | null)[][];
  afterRows: (string | number | boolean | null)[][];
  stats: DirtyImportCleanStatsDto;
  savedCleanedPath?: string | null;
  warnings: string[];
  summary: string;
}

export interface PgRlsPersonaSpecDto {
  label: string;
  roleName?: string | null;
  tenantId?: string | null;
  userId?: string | null;
  extraClaimsJson?: string | null;
}

export interface PgRlsPolicySimRequestDto {
  profileId?: string | null;
  database?: string | null;
  schemaName?: string | null;
  tableName: string;
  policyName: string;
  commandScope: 'ALL' | 'SELECT' | 'INSERT' | 'UPDATE' | 'DELETE';
  targetRoles: string[];
  usingExpr: string;
  withCheckExpr?: string | null;
  forceRls?: boolean;
  personas: PgRlsPersonaSpecDto[];
}

export interface PgRlsPersonaOutcomeDto {
  label: string;
  roleName: string;
  tenantId?: string | null;
  visibleRows: number;
  executedInSandbox: boolean;
  sampleRows: (string | number | boolean | null)[][];
  note: string;
}

export interface PgRlsPolicySimResultDto {
  generatedDdl: string;
  rolledBackCleanly: boolean;
  outcomes: PgRlsPersonaOutcomeDto[];
  warnings: string[];
  summary: string;
}

export interface StudioPlanRegressionRequestDto {
  profileId: string;
  database: string;
  sql: string;
  action: 'check' | 'save_baseline' | 'list' | 'pin_hint';
  preferredIndex?: string | null;
}

export interface StudioPlanBaselineEntryDto {
  fingerprint: string;
  database: string;
  sampleSql: string;
  baselineAccessType: string;
  baselineCost: number;
  latestAccessType: string;
  latestCost: number;
  regressionType: 'NONE' | 'INDEX_TO_FULL_SCAN' | 'JOIN_ORDER_FLIP' | 'COST_SPIKE_3X';
  pinnedHintSql?: string | null;
  updatedAt: string;
}

export interface StudioPlanRegressionResultDto {
  action: string;
  currentFingerprint: string;
  regressionType: 'NONE' | 'INDEX_TO_FULL_SCAN' | 'JOIN_ORDER_FLIP' | 'COST_SPIKE_3X';
  baselineCost: number;
  latestCost: number;
  pinnedHintSql: string;
  baselines: StudioPlanBaselineEntryDto[];
  summary: string;
}

export interface StudioPolicyDslRuleSpecDto {
  ruleCode: string;
  title: string;
  severity: 'BLOCK' | 'WARN' | 'INFO';
  dslKind:
    | 'TABLE_REQUIRED_COLUMNS'
    | 'MAX_INDEX_COUNT'
    | 'MAX_VARCHAR_LEN'
    | 'MAX_IN_ITEMS'
    | 'NAMING_REGEX'
    | 'FORBIDDEN_AST_CLAUSE'
    | 'REQUIRE_COMMENT';
  configJson: string;
}

export interface StudioPolicyDslEvalRequestDto {
  sql: string;
  dialect?: string | null;
  rules: StudioPolicyDslRuleSpecDto[];
  positiveSamples?: string[];
  negativeSamples?: string[];
  includeSarif?: boolean;
}

export interface StudioPolicyDslViolationDto {
  ruleCode: string;
  title: string;
  severity: 'BLOCK' | 'WARN' | 'INFO';
  line: number;
  message: string;
}

export interface StudioPolicyDslSandboxCaseDto {
  kind: 'positive' | 'negative';
  sql: string;
  expectedPass: boolean;
  actualPass: boolean;
  matched: boolean;
  detail: string;
}

export interface StudioPolicyDslEvalResultDto {
  passed: boolean;
  violations: StudioPolicyDslViolationDto[];
  sandboxResults: StudioPolicyDslSandboxCaseDto[];
  sarifJson?: string | null;
  summary: string;
}

export interface DiagnosticBundleExportRequestDto {
  outputPath?: string | null;
  includeRecentErrors?: boolean;
  includeDriverStatus?: boolean;
}

export interface DiagnosticBundleExportResultDto {
  savedPath?: string | null;
  bundleJson: string;
  redactedSecretHits: number;
  connectionCount: number;
  recentErrorCount: number;
  summary: string;
}

export async function inspectObjectQuickDoc(
  request: ObjectQuickDocRequestDto,
): Promise<ObjectQuickDocResultDto> {
  if (!isNativeRuntime()) {
    return {
      database: request.database,
      objectName: request.objectName,
      objectKind: 'TABLE',
      dialect: 'sql',
      estimatedRows: 0,
      comment: null,
      primaryKeys: [],
      indexes: [],
      foreignKeys: [],
      ddlPreview: '',
      columns: [],
      sampleColumns: [],
      sampleRows: [],
      summary: '仅桌面运行态支持实时对象速查',
    };
  }
  return invoke('inspect_object_quick_doc_cmd', { request });
}

export async function parseSqlStructureOutline(
  request: SqlStructureOutlineRequestDto,
): Promise<SqlStructureOutlineResultDto> {
  if (!isNativeRuntime()) {
    return {
      statementCount: 0,
      statements: [],
      ctes: [],
      allTables: [],
      warnings: [],
      summary: '非桌面运行态使用本地脚本大纲',
    };
  }
  return invoke('parse_sql_structure_outline_cmd', { request });
}

export async function buildSurgicalJsonPathUpdate(
  request: SurgicalJsonPathUpdateRequestDto,
): Promise<SurgicalJsonPathUpdateResultDto> {
  if (!isNativeRuntime()) {
    return {
      dialect: request.dialect,
      normalizedPath: request.jsonPath,
      sql: '',
      optimisticWhereApplied: false,
      warnings: ['非桌面运行态'],
      summary: '非桌面运行态',
    };
  }
  return invoke('build_surgical_json_path_update_cmd', { request });
}

export async function tailTableLiveChanges(
  request: LiveTableTailRequestDto,
): Promise<LiveTableTailResultDto> {
  if (!isNativeRuntime()) {
    return {
      tableName: request.tableName,
      cursorColumn: request.cursorColumn ?? 'id',
      nextCursorValue: request.lastCursorValue ?? null,
      columns: [],
      rows: [],
      newRowCount: 0,
      durationMs: 0,
      summary: '仅桌面运行态支持表实时流式追踪',
    };
  }
  return invoke('tail_table_live_changes_cmd', { request });
}

export async function cleanAndPreviewImportData(
  request: DirtyImportCleanRequestDto,
): Promise<DirtyImportCleanResultDto> {
  if (!isNativeRuntime()) {
    return {
      columns: [],
      beforeRows: [],
      afterRows: [],
      stats: {
        inputRows: 0,
        outputRows: 0,
        trimmedCells: 0,
        nullifiedCells: 0,
        currencyNormalizedCells: 0,
        dateNormalizedCells: 0,
        caseChangedCells: 0,
        regexReplacedCells: 0,
        deduplicatedRows: 0,
      },
      savedCleanedPath: null,
      warnings: ['仅桌面运行态支持本地导入数据清洗'],
      summary: '非桌面运行态',
    };
  }
  return invoke('clean_and_preview_import_data_cmd', { request });
}

export async function simulatePgRlsPolicy(
  request: PgRlsPolicySimRequestDto,
): Promise<PgRlsPolicySimResultDto> {
  if (!isNativeRuntime()) {
    return {
      generatedDdl: '',
      rolledBackCleanly: true,
      outcomes: [],
      warnings: ['仅桌面运行态支持实时行级安全策略模拟'],
      summary: '非桌面运行态',
    };
  }
  return invoke('simulate_pg_rls_policy_cmd', { request });
}

export async function detectPlanRegressionStudio(
  request: StudioPlanRegressionRequestDto,
): Promise<StudioPlanRegressionResultDto> {
  if (!isNativeRuntime()) {
    return {
      action: request.action,
      currentFingerprint: '',
      regressionType: 'NONE',
      baselineCost: 0,
      latestCost: 0,
      pinnedHintSql: '',
      baselines: [],
      summary: '仅桌面运行态支持本地执行计划退化对比',
    };
  }
  return invoke('detect_plan_regression_studio_cmd', { request });
}

export async function evaluateCustomPolicyDslStudio(
  request: StudioPolicyDslEvalRequestDto,
): Promise<StudioPolicyDslEvalResultDto> {
  if (!isNativeRuntime()) {
    return {
      passed: true,
      violations: [],
      sandboxResults: [],
      sarifJson: null,
      summary: '非桌面运行态',
    };
  }
  return invoke('evaluate_custom_policy_dsl_studio_cmd', { request });
}

export async function exportRedactedDiagnosticBundle(
  request: DiagnosticBundleExportRequestDto,
): Promise<DiagnosticBundleExportResultDto> {
  if (!isNativeRuntime()) {
    return {
      savedPath: null,
      bundleJson: '{}',
      redactedSecretHits: 0,
      connectionCount: 0,
      recentErrorCount: 0,
      summary: '仅桌面运行态支持生成本地脱敏诊断包',
    };
  }
  return invoke('export_redacted_diagnostic_bundle_cmd', { request });
}
