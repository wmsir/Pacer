import { common } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { webview } from '@kit.ArkWeb';
import nativeCore from 'libpacer_ohos.so';

const DOMAIN = 0x0000;
const TAG = 'PacerOhosState';
const MAX_INCOMING_FILE_BYTES = 20 * 1024 * 1024;

interface ApprovePathResponse {
  ok: boolean;
  path?: string;
  error?: string;
}

interface InitRuntimeResponse {
  ok: boolean;
  error?: string;
}

class PacerHostStateStore {
  mainContext: common.UIAbilityContext | undefined = undefined;
  mainWindow: window.Window | undefined = undefined;
  dataDir: string = '';
  exportsDir: string = '';
  cacheDir: string = '';
  initialized: boolean = false;
  currentTheme: string = 'dark';
  canConsumeBack: boolean = false;
  webController: webview.WebviewController | undefined = undefined;
  pendingWantUri: string = '';
  pendingOpenPath: string = '';
  stagedToUri: Map<string, string> = new Map<string, string>();
  privacyChangedCallback: ((accepted: boolean) => void) | null = null;
  openFileCallback: ((path: string) => void) | null = null;
}

export const ohosHostState: PacerHostStateStore = new PacerHostStateStore();

export function ensureDir(dirPath: string): void {
  if (!dirPath) {
    return;
  }
  try {
    if (!fileIo.accessSync(dirPath)) {
      fileIo.mkdirSync(dirPath, true);
    }
  } catch {
    try {
      fileIo.mkdirSync(dirPath);
    } catch {
      // Directory already exists or parent inaccessible
    }
  }
}

export function sanitizeLocalFilename(raw: string, fallback: string): string {
  let candidate: string = (raw || '').split('/').pop() || fallback;
  try {
    candidate = decodeURIComponent(candidate);
  } catch {
    // Keep raw segment if percent decoding fails
  }
  let cleaned: string = candidate.replace(/[\\/:*?"<>|\u0000-\u001f\u007f]/g, '_').trim();
  while (cleaned.includes('..')) {
    cleaned = cleaned.replace('..', '_');
  }
  cleaned = cleaned.replace(/^\.+/, '').slice(0, 120).trim();
  if (!cleaned || cleaned === '.' || cleaned === '..') {
    return fallback;
  }
  return cleaned;
}

export function isSafeExternalFileUri(ctx: common.UIAbilityContext | undefined, uri: string): boolean {
  const trimmed: string = (uri || '').trim();
  if (!trimmed || !trimmed.startsWith('file://') || /[\u0000-\u001f\u007f]/.test(trimmed)) {
    return false;
  }
  const lower: string = trimmed.toLowerCase();
  if (lower.includes('..') || lower.includes('/data/storage/')) {
    return false;
  }
  if (ctx) {
    const filesDir: string = ctx.filesDir ? ctx.filesDir.toLowerCase() : '';
    const cacheDir: string = ctx.cacheDir ? ctx.cacheDir.toLowerCase() : '';
    if ((filesDir && lower.includes(filesDir)) || (cacheDir && lower.includes(cacheDir))) {
      return false;
    }
  }
  return true;
}

function getWorkspaceRoot(ctx: common.UIAbilityContext): string {
  const root: string = `${ctx.filesDir}/pacer-workspace`;
  ensureDir(root);
  return root;
}

function writeAtomicText(filePath: string, text: string): boolean {
  try {
    const tmpPath: string = `${filePath}.tmp`;
    const file: fileIo.File = fileIo.openSync(
      tmpPath,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.TRUNC
    );
    try {
      fileIo.writeSync(file.fd, text);
    } finally {
      fileIo.closeSync(file);
    }
    fileIo.renameSync(tmpPath, filePath);
    return true;
  } catch (err) {
    hilog.error(DOMAIN, TAG, 'writeAtomicText failed: %{private}s', String(err));
    return false;
  }
}

export function readPrivacyAccepted(ctx: common.UIAbilityContext | undefined): boolean {
  if (!ctx) {
    return false;
  }
  const flagPath: string = `${getWorkspaceRoot(ctx)}/privacy.flag`;
  try {
    if (!fileIo.accessSync(flagPath)) {
      return false;
    }
    return fileIo.readTextSync(flagPath).trim() === '1';
  } catch {
    return false;
  }
}

export function writePrivacyAccepted(ctx: common.UIAbilityContext | undefined, accepted: boolean): boolean {
  if (!ctx) {
    return false;
  }
  const flagPath: string = `${getWorkspaceRoot(ctx)}/privacy.flag`;
  const ok: boolean = writeAtomicText(flagPath, accepted ? '1' : '0');
  if (ok && ohosHostState.privacyChangedCallback) {
    ohosHostState.privacyChangedCallback(accepted);
  }
  return ok;
}

export function ensureNativeInitialized(context: common.UIAbilityContext): boolean {
  ohosHostState.mainContext = context;
  const dataDir: string = getWorkspaceRoot(context);
  const exportsDir: string = `${dataDir}/exports`;
  const cacheDir: string = `${context.cacheDir}/picked`;

  ensureDir(dataDir);
  ensureDir(`${dataDir}/consoles`);
  ensureDir(`${dataDir}/plugins`);
  ensureDir(`${dataDir}/docs`);
  ensureDir(exportsDir);
  ensureDir(cacheDir);

  ohosHostState.dataDir = dataDir;
  ohosHostState.exportsDir = exportsDir;
  ohosHostState.cacheDir = cacheDir;

  if (ohosHostState.initialized) {
    return true;
  }
  try {
    const raw: string = nativeCore.initRuntime(dataDir, exportsDir, cacheDir);
    const parsed: InitRuntimeResponse = JSON.parse(raw) as InitRuntimeResponse;
    if (parsed.ok) {
      ohosHostState.initialized = true;
      return true;
    }
    hilog.error(DOMAIN, TAG, 'initRuntime returned error: %{private}s', parsed.error || 'unknown');
    return false;
  } catch (err) {
    hilog.error(DOMAIN, TAG, 'initRuntime threw: %{private}s', String(err));
    return false;
  }
}

export function stageIncomingWantUri(context: common.UIAbilityContext, uri: string): string {
  if (!isSafeExternalFileUri(context, uri)) {
    return '';
  }
  if (!ensureNativeInitialized(context)) {
    ohosHostState.pendingWantUri = uri;
    return '';
  }
  const incomingDir: string = `${ohosHostState.cacheDir}/incoming`;
  ensureDir(incomingDir);
  const safeName: string = sanitizeLocalFilename(uri, 'script.sql');
  const destPath: string = `${incomingDir}/${Date.now()}_${safeName}`;
  let srcFile: fileIo.File | undefined = undefined;
  try {
    srcFile = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
    const st: fileIo.Stat = fileIo.statSync(srcFile.fd);
    if (!st.isFile() || st.size > MAX_INCOMING_FILE_BYTES) {
      return '';
    }
    fileIo.copyFileSync(srcFile.fd, destPath);
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'stageIncomingWantUri copy failed: %{private}s', String(err));
    return '';
  } finally {
    if (srcFile !== undefined) {
      try {
        fileIo.closeSync(srcFile);
      } catch {
        // Ignore close failure
      }
    }
  }

  try {
    const approveRaw: string = nativeCore.approveExternalPath('openTextFile', destPath);
    const approved: ApprovePathResponse = JSON.parse(approveRaw) as ApprovePathResponse;
    if (approved.ok && approved.path) {
      ohosHostState.stagedToUri.set(approved.path, uri);
      ohosHostState.pendingOpenPath = approved.path;
      ohosHostState.pendingWantUri = '';
      if (ohosHostState.openFileCallback) {
        ohosHostState.openFileCallback(approved.path);
      }
      return approved.path;
    }
  } catch (err) {
    hilog.warn(DOMAIN, TAG, 'stageIncomingWantUri approve failed: %{private}s', String(err));
  }
  return '';
}

export function flushPendingWantUri(context: common.UIAbilityContext): void {
  const uri: string = ohosHostState.pendingWantUri;
  if (!uri) {
    return;
  }
  ohosHostState.pendingWantUri = '';
  stageIncomingWantUri(context, uri);
}

export function takePendingOpenPath(): string {
  const path: string = ohosHostState.pendingOpenPath;
  ohosHostState.pendingOpenPath = '';
  return path;
}

export function getThemeBgColor(theme: string): string {
  if (theme === 'light') {
    return '#F7F8FA';
  }
  if (theme === 'eyecare') {
    return '#C0DFC3';
  }
  return '#1E1F22';
}

export function applyWindowTheme(win: window.Window | undefined, theme: string): void {
  const normalized: string = (theme === 'light' || theme === 'eyecare') ? theme : 'dark';
  ohosHostState.currentTheme = normalized;
  if (!win) {
    return;
  }
  const bgColor: string = getThemeBgColor(normalized);
  const isLight: boolean = normalized !== 'dark';
  const barBg: string = normalized === 'light'
    ? '#F7F8FA'
    : (normalized === 'eyecare' ? '#C0DFC3' : '#2B2D30');
  const barContentColor: string = isLight ? '#181A1F' : '#DFE1E5';
  try {
    win.setWindowBackgroundColor(bgColor);
  } catch {
    // Ignore on devices restricting background updates
  }
  try {
    const props: window.SystemBarProperties = {
      statusBarColor: barBg,
      navigationBarColor: barBg,
      statusBarContentColor: barContentColor,
      navigationBarContentColor: barContentColor,
      isStatusBarLightIcon: !isLight,
      isNavigationBarLightIcon: !isLight
    };
    win.setWindowSystemBarProperties(props).catch(() => {
      // Ignore on unsupported 2in1/desktop bar modes
    });
  } catch {
    // Ignore on unsupported window types
  }
}

export function registerBackHandler(controller: webview.WebviewController): void {
  ohosHostState.webController = controller;
}

export function unregisterBackHandler(): void {
  ohosHostState.canConsumeBack = false;
  ohosHostState.webController = undefined;
}

export function setBackConsumable(canConsume: boolean): void {
  ohosHostState.canConsumeBack = canConsume;
}

export function handleBackPress(): boolean {
  if (!ohosHostState.canConsumeBack || !ohosHostState.webController) {
    return false;
  }
  try {
    ohosHostState.webController
      .runJavaScript('window.__PACER_HANDLE_BACK__ && window.__PACER_HANDLE_BACK__()')
      .catch(() => {});
    return true;
  } catch {
    return false;
  }
}

export function clearRuntimeRefs(): void {
  ohosHostState.mainWindow = undefined;
  ohosHostState.mainContext = undefined;
  ohosHostState.webController = undefined;
  ohosHostState.canConsumeBack = false;
  ohosHostState.privacyChangedCallback = null;
  ohosHostState.openFileCallback = null;
}
