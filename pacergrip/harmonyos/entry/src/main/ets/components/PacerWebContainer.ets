import { common, Want } from '@kit.AbilityKit';
import { BusinessError, deviceInfo, pasteboard } from '@kit.BasicServicesKit';
import { fileIo, fileUri, picker } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { webview } from '@kit.ArkWeb';
import nativeCore from 'libpacer_ohos.so';
import {
  applyWindowTheme,
  ensureDir,
  ensureNativeInitialized,
  flushPendingWantUri,
  getThemeBgColor,
  ohosHostState,
  registerBackHandler,
  sanitizeLocalFilename,
  setBackConsumable,
  takePendingOpenPath,
  unregisterBackHandler,
  writePrivacyAccepted
} from '../common/OhosHostState';

const DOMAIN = 0x0000;
const TAG = 'PacerWeb';
const APP_ORIGIN = 'https://app.pacer.local';
const APP_ENTRY_URL = `${APP_ORIGIN}/index.html`;
const APP_VERSION = '0.10.14';
const MAX_RENDER_RETRIES = 3;
const RENDER_RETRY_WINDOW_MS = 30000;
const MAX_PICKED_FILE_BYTES = 100 * 1024 * 1024;

const APP_CSP_HEADER =
  "default-src 'self' https://app.pacer.local; " +
  "script-src 'self'; " +
  "style-src 'self' 'unsafe-inline'; " +
  "img-src 'self' data: blob:; " +
  "font-src 'self' data:; " +
  "connect-src 'self' https://app.pacer.local; " +
  "frame-ancestors 'none'; " +
  "object-src 'none'; " +
  "base-uri 'self'";

interface DialogFilterSpec {
  name?: string;
  extensions?: Array<string>;
}

interface PlatformInfoPayload {
  platform: string;
  deviceType: string;
  clientId: string;
  appVersion: string;
  dataDir: string;
  exportsDir: string;
  cacheDir: string;
}

interface SimpleAck {
  ok: boolean;
  error?: string;
}

interface ApprovePathResult {
  ok: boolean;
  path?: string;
  error?: string;
}

interface DialogPathResult {
  id: string;
  ok: boolean;
  path?: string | null;
  error?: string;
}

interface OpenFileEventPayload {
  path: string;
}

function buildSuffixFilters(filtersJson: string): Array<string> {
  if (!filtersJson) {
    return [];
  }
  try {
    const specs: Array<DialogFilterSpec> = JSON.parse(filtersJson) as Array<DialogFilterSpec>;
    const out: Array<string> = [];
    for (let i = 0; i < specs.length; i++) {
      const exts: Array<string> | undefined = specs[i].extensions;
      if (!exts || exts.length === 0) {
        continue;
      }
      const cleanExts: Array<string> = [];
      for (let j = 0; j < exts.length; j++) {
        const raw: string = (exts[j] || '').trim().toLowerCase();
        if (!raw || raw === '*') {
          continue;
        }
        cleanExts.push(raw.startsWith('.') ? raw : `.${raw}`);
      }
      if (cleanExts.length > 0) {
        const label: string = (specs[i].name || '文件').replace(/\|/g, ' ').trim();
        out.push(`${label}|${cleanExts.join(',')}`);
      }
    }
    return out;
  } catch {
    return [];
  }
}

class PacerOhosBridgeProxy {
  private clientId: string;
  private onThemeChanged: (theme: string) => void;
  private onRevokePrivacy: () => void;

  constructor(
    clientId: string,
    onThemeChanged: (theme: string) => void,
    onRevokePrivacy: () => void
  ) {
    this.clientId = clientId;
    this.onThemeChanged = onThemeChanged;
    this.onRevokePrivacy = onRevokePrivacy;
  }

  private getContext(): common.UIAbilityContext | undefined {
    return ohosHostState.mainContext;
  }

  startCommand(requestId: string, cmd: string, payloadJson: string): string {
    try {
      return nativeCore.startCommand(this.clientId, requestId, cmd, payloadJson);
    } catch (err) {
      const ack: SimpleAck = { ok: false, error: String(err) };
      return JSON.stringify(ack);
    }
  }

  invokeCommand(cmd: string, payloadJson: string): string {
    try {
      return nativeCore.invokeCommand(cmd, payloadJson);
    } catch (err) {
      const ack: SimpleAck = { ok: false, error: String(err) };
      return JSON.stringify(ack);
    }
  }

  pollEvents(): string {
    try {
      return nativeCore.pollEventsFor(this.clientId);
    } catch {
      return '[]';
    }
  }

  getPlatformInfo(): string {
    const payload: PlatformInfoPayload = {
      platform: 'harmonyos',
      deviceType: deviceInfo.deviceType || 'default',
      clientId: this.clientId,
      appVersion: APP_VERSION,
      dataDir: ohosHostState.dataDir,
      exportsDir: ohosHostState.exportsDir,
      cacheDir: ohosHostState.cacheDir
    };
    return JSON.stringify(payload);
  }

  setWindowTheme(theme: string): void {
    const clean: string = (theme === 'light' || theme === 'eyecare') ? theme : 'dark';
    this.onThemeChanged(clean);
    applyWindowTheme(ohosHostState.mainWindow, clean);
  }

  copyText(text: string): boolean {
    try {
      const pasteData: pasteboard.PasteData = pasteboard.createData(
        pasteboard.MIMETYPE_TEXT_PLAIN,
        text
      );
      const sysPasteboard: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
      sysPasteboard.setData(pasteData).catch(() => {});
      return true;
    } catch {
      return false;
    }
  }

  openUrl(rawUrl: string): boolean {
    const clean: string = (rawUrl || '').trim();
    if (!clean || /[\u0000-\u001f\u007f\s]/.test(clean)) {
      return false;
    }
    if (!/^https?:\/\//i.test(clean) && !/^mailto:[^\s@]+@[^\s@]+$/i.test(clean)) {
      return false;
    }
    const ctx: common.UIAbilityContext | undefined = this.getContext();
    if (!ctx) {
      return false;
    }
    try {
      const wantInfo: Want = {
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: clean
      };
      ctx.startAbility(wantInfo).catch(() => {});
      return true;
    } catch {
      return false;
    }
  }

  setCanConsumeBack(canConsume: boolean): void {
    setBackConsumable(canConsume);
  }

  consumePendingOpenFile(): string {
    return takePendingOpenPath();
  }

  revokePrivacyConsent(): boolean {
    const ctx: common.UIAbilityContext | undefined = this.getContext();
    ohosHostState.pendingOpenPath = '';
    ohosHostState.pendingWantUri = '';
    ohosHostState.stagedToUri.clear();
    const ok: boolean = writePrivacyAccepted(ctx, false);
    this.onRevokePrivacy();
    return ok;
  }

  exitApp(): void {
    const ctx: common.UIAbilityContext | undefined = this.getContext();
    if (ctx) {
      ctx.terminateSelf().catch(() => {});
    }
  }

  private emitDialogResult(res: DialogPathResult): void {
    try {
      nativeCore.emitClientEvent(this.clientId, 'ohos-dialog-result', JSON.stringify(res));
    } catch {
      // Ignore emit error
    }
  }

  startPickPath(
    requestId: string,
    kind: string,
    defaultPath: string,
    filtersJson: string
  ): string {
    const ctx: common.UIAbilityContext | undefined = this.getContext();
    if (!ctx) {
      const ack: SimpleAck = { ok: false, error: 'UIAbilityContext 不可用' };
      return JSON.stringify(ack);
    }

    if (kind === 'saveFile') {
      return this.startSavePicker(ctx, requestId, defaultPath);
    }
    if (kind === 'openDir') {
      return this.startFolderPicker(ctx, requestId);
    }
    return this.startOpenFilePicker(ctx, requestId, kind, filtersJson);
  }

  private startSavePicker(
    ctx: common.UIAbilityContext,
    requestId: string,
    defaultPath: string
  ): string {
    try {
      const cleanName: string = sanitizeLocalFilename(defaultPath || 'export.sql', 'export.sql');
      const saveOpts: picker.DocumentSaveOptions = new picker.DocumentSaveOptions();
      saveOpts.newFileNames = [cleanName];
      const dotIdx: number = cleanName.lastIndexOf('.');
      if (dotIdx > 0 && dotIdx < cleanName.length - 1) {
        const ext: string = cleanName.slice(dotIdx).toLowerCase();
        if (/^\.[a-z0-9]{1,8}$/.test(ext)) {
          saveOpts.fileSuffixChoices = [ext];
        }
      }
      const viewPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      viewPicker.save(saveOpts)
        .then((uris: Array<string>) => {
          if (!uris || uris.length === 0) {
            this.emitDialogResult({ id: requestId, ok: true, path: null });
            return;
          }
          const targetUri: string = uris[0];
          ensureDir(ohosHostState.exportsDir);
          const stagedPath: string = `${ohosHostState.exportsDir}/${requestId}_${cleanName}`;
          const approveRaw: string = nativeCore.approveExternalPath('saveFile', stagedPath);
          const approved: ApprovePathResult = JSON.parse(approveRaw) as ApprovePathResult;
          if (!approved.ok || !approved.path) {
            this.emitDialogResult({
              id: requestId,
              ok: false,
              error: approved.error || '注册导出暂存路径失败'
            });
            return;
          }
          ohosHostState.stagedToUri.set(approved.path, targetUri);
          this.emitDialogResult({ id: requestId, ok: true, path: approved.path });
        })
        .catch((err: BusinessError) => {
          this.emitDialogResult({
            id: requestId,
            ok: false,
            error: err?.message || `系统保存对话框失败 (${err?.code ?? -1})`
          });
        });
      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    } catch (err) {
      const ack: SimpleAck = { ok: false, error: String(err) };
      return JSON.stringify(ack);
    }
  }

  private startFolderPicker(ctx: common.UIAbilityContext, requestId: string): string {
    try {
      const docOpts: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      docOpts.maxSelectNumber = 1;
      try {
        docOpts.selectMode = picker.DocumentSelectMode.FOLDER;
      } catch {
        // Fallback when device restricts folder select mode
      }
      const viewPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      viewPicker.select(docOpts)
        .then((uris: Array<string>) => {
          if (!uris || uris.length === 0) {
            this.emitDialogResult({ id: requestId, ok: true, path: null });
            return;
          }
          let resolvedDir: string = '';
          try {
            const parsedUri: fileUri.FileUri = new fileUri.FileUri(uris[0]);
            if (parsedUri.path && fileIo.accessSync(parsedUri.path)) {
              const st: fileIo.Stat = fileIo.statSync(parsedUri.path);
              if (st.isDirectory()) {
                resolvedDir = parsedUri.path;
              }
            }
          } catch {
            // Sandbox-restricted folder URI falls back to app docs workspace directory
          }
          const finalDir: string = resolvedDir || `${ohosHostState.dataDir}/docs`;
          ensureDir(finalDir);
          const approveRaw: string = nativeCore.approveExternalPath('openDir', finalDir);
          const approved: ApprovePathResult = JSON.parse(approveRaw) as ApprovePathResult;
          if (!approved.ok || !approved.path) {
            this.emitDialogResult({
              id: requestId,
              ok: false,
              error: approved.error || '注册目录授权失败'
            });
            return;
          }
          this.emitDialogResult({ id: requestId, ok: true, path: approved.path });
        })
        .catch(() => {
          const fallbackDir: string = `${ohosHostState.dataDir}/docs`;
          ensureDir(fallbackDir);
          const approveRaw: string = nativeCore.approveExternalPath('openDir', fallbackDir);
          const approved: ApprovePathResult = JSON.parse(approveRaw) as ApprovePathResult;
          this.emitDialogResult({
            id: requestId,
            ok: Boolean(approved.ok),
            path: approved.path || null,
            error: approved.error
          });
        });
      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    } catch (err) {
      const ack: SimpleAck = { ok: false, error: String(err) };
      return JSON.stringify(ack);
    }
  }

  private startOpenFilePicker(
    ctx: common.UIAbilityContext,
    requestId: string,
    kind: string,
    filtersJson: string
  ): string {
    try {
      const docOpts: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      docOpts.maxSelectNumber = 1;
      const suffixFilters: Array<string> = buildSuffixFilters(filtersJson);
      if (suffixFilters.length > 0) {
        docOpts.fileSuffixFilters = suffixFilters;
      }
      const viewPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      viewPicker.select(docOpts)
        .then((uris: Array<string>) => {
          if (!uris || uris.length === 0) {
            this.emitDialogResult({ id: requestId, ok: true, path: null });
            return;
          }
          const uri: string = uris[0];
          const stageDir: string = `${ohosHostState.cacheDir}/${requestId}`;
          ensureDir(ohosHostState.cacheDir);
          ensureDir(stageDir);
          const safeName: string = sanitizeLocalFilename(uri, 'file.sql');
          const destPath: string = `${stageDir}/${safeName}`;
          let srcFile: fileIo.File | undefined = undefined;
          try {
            srcFile = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
            const st: fileIo.Stat = fileIo.statSync(srcFile.fd);
            if (!st.isFile()) {
              this.emitDialogResult({ id: requestId, ok: false, error: '所选路径不是有效文件' });
              return;
            }
            if (st.size > MAX_PICKED_FILE_BYTES) {
              this.emitDialogResult({
                id: requestId,
                ok: false,
                error: '所选文件超过 100 MB 单次读取上限'
              });
              return;
            }
            fileIo.copyFileSync(srcFile.fd, destPath);
          } catch (copyErr) {
            this.emitDialogResult({
              id: requestId,
              ok: false,
              error: `读取所选文件失败: ${String(copyErr)}`
            });
            return;
          } finally {
            if (srcFile !== undefined) {
              try {
                fileIo.closeSync(srcFile);
              } catch {
                // Ignore
              }
            }
          }

          const approveKind: string = kind === 'openTextFile' ? 'openTextFile' : 'openFile';
          const approveRaw: string = nativeCore.approveExternalPath(approveKind, destPath);
          const approved: ApprovePathResult = JSON.parse(approveRaw) as ApprovePathResult;
          if (!approved.ok || !approved.path) {
            this.emitDialogResult({
              id: requestId,
              ok: false,
              error: approved.error || '注册已选文件授权失败'
            });
            return;
          }
          if (approveKind === 'openTextFile') {
            ohosHostState.stagedToUri.set(approved.path, uri);
          }
          this.emitDialogResult({ id: requestId, ok: true, path: approved.path });
        })
        .catch((err: BusinessError) => {
          this.emitDialogResult({
            id: requestId,
            ok: false,
            error: err?.message || `系统文件选择器失败 (${err?.code ?? -1})`
          });
        });

      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    } catch (err) {
      const ack: SimpleAck = { ok: false, error: String(err) };
      return JSON.stringify(ack);
    }
  }

  startCommitSavedFile(requestId: string, stagedPath: string): string {
    const targetUri: string | undefined = ohosHostState.stagedToUri.get(stagedPath);
    if (!targetUri) {
      this.emitDialogResult({ id: requestId, ok: true, path: stagedPath });
      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    }

    let srcFile: fileIo.File | undefined = undefined;
    let dstFile: fileIo.File | undefined = undefined;
    try {
      srcFile = fileIo.openSync(stagedPath, fileIo.OpenMode.READ_ONLY);
      try {
        dstFile = fileIo.openSync(targetUri, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      } catch {
        dstFile = fileIo.openSync(targetUri, fileIo.OpenMode.READ_WRITE);
        try {
          fileIo.truncateSync(dstFile.fd, 0);
        } catch {
          // Some document providers do not support pre-truncate
        }
      }
      fileIo.copyFileSync(srcFile.fd, dstFile.fd);
      this.emitDialogResult({ id: requestId, ok: true, path: targetUri });
      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    } catch (err) {
      hilog.warn(DOMAIN, TAG, 'commitSavedFile sync back skipped: %{private}s', String(err));
      this.emitDialogResult({
        id: requestId,
        ok: false,
        error: `写回系统授权文件失败（已保留于应用导出目录）: ${String(err)}`
      });
      const ack: SimpleAck = { ok: true };
      return JSON.stringify(ack);
    } finally {
      if (dstFile !== undefined) {
        try {
          fileIo.closeSync(dstFile);
        } catch {
          // Ignore
        }
      }
      if (srcFile !== undefined) {
        try {
          fileIo.closeSync(srcFile);
        } catch {
          // Ignore
        }
      }
    }
  }
}

@Component
export struct PacerWebContainer {
  @State private pageBgColor: string = getThemeBgColor(ohosHostState.currentTheme);
  @State private pageReady: boolean = false;
  @State private renderCrashed: boolean = false;
  private controller: webview.WebviewController = new webview.WebviewController();
  private bridgeProxy: PacerOhosBridgeProxy | undefined = undefined;
  private readyTimer: number = -1;
  private renderRetryTimestamps: Array<number> = [];

  aboutToAppear(): void {
    const ctx: common.UIAbilityContext | undefined =
      ohosHostState.mainContext ?? (this.getUIContext().getHostContext() as common.UIAbilityContext | undefined);
    if (ctx) {
      ensureNativeInitialized(ctx);
      flushPendingWantUri(ctx);
    }
    webview.WebviewController.setWebDebuggingAccess(false);
    try {
      nativeCore.registerClient('main');
    } catch {
      // Ignore
    }
    registerBackHandler(this.controller);
    this.bridgeProxy = new PacerOhosBridgeProxy(
      'main',
      (theme: string) => {
        this.pageBgColor = getThemeBgColor(theme);
      },
      () => {
        this.clearWebResidue();
      }
    );
    ohosHostState.openFileCallback = (path: string) => {
      const payload: OpenFileEventPayload = { path };
      try {
        nativeCore.emitClientEvent('main', 'pacer-ohos-open-file', JSON.stringify(payload));
      } catch {
        // Ignore
      }
      if (this.pageReady && !this.renderCrashed) {
        try {
          const serialized: string = JSON.stringify(payload);
          this.controller
            .runJavaScript(`window.dispatchEvent(new CustomEvent('pacer-ohos-open-file', { detail: ${serialized} }))`)
            .catch(() => {});
        } catch {
          // Ignore
        }
      }
    };
    this.armReadyTimer();
  }

  aboutToDisappear(): void {
    this.clearReadyTimer();
    ohosHostState.openFileCallback = null;
    unregisterBackHandler();
    try {
      nativeCore.unregisterClient('main');
    } catch {
      // Ignore
    }
    try {
      this.controller.deleteJavaScriptRegister('__PACER_OHOS__');
    } catch {
      // Ignore
    }
  }

  private clearWebResidue(): void {
    try {
      this.controller.removeCache(true);
    } catch {
      // Ignore
    }
    try {
      webview.WebCookieManager.clearAllCookiesSync();
    } catch {
      // Ignore
    }
    try {
      webview.WebStorage.deleteAllData();
    } catch {
      // Ignore
    }
  }

  private armReadyTimer(): void {
    this.clearReadyTimer();
    this.readyTimer = setTimeout(() => {
      this.pageReady = true;
    }, 3500);
  }

  private clearReadyTimer(): void {
    if (this.readyTimer !== -1) {
      clearTimeout(this.readyTimer);
      this.readyTimer = -1;
    }
  }

  private markPageReady(): void {
    this.clearReadyTimer();
    if (!this.pageReady) {
      this.pageReady = true;
    }
  }

  private recoverFromCrash(): void {
    this.renderRetryTimestamps = [];
    this.clearWebResidue();
    this.controller = new webview.WebviewController();
    registerBackHandler(this.controller);
    this.renderCrashed = false;
    this.pageReady = false;
    this.armReadyTimer();
  }

  private isAppOriginUrl(url: string): boolean {
    return (
      url === APP_ORIGIN ||
      url.startsWith(`${APP_ORIGIN}/`) ||
      url.startsWith(`${APP_ORIGIN}?`) ||
      url.startsWith(`${APP_ORIGIN}#`)
    );
  }

  private resolveRawFilePath(requestUrl: string): string | null {
    if (!this.isAppOriginUrl(requestUrl)) {
      return null;
    }
    let rel: string = requestUrl.slice(APP_ORIGIN.length);
    const hashIdx: number = rel.indexOf('#');
    if (hashIdx >= 0) {
      rel = rel.slice(0, hashIdx);
    }
    const queryIdx: number = rel.indexOf('?');
    if (queryIdx >= 0) {
      rel = rel.slice(0, queryIdx);
    }
    rel = rel.replace(/^\/+/, '');
    try {
      rel = decodeURIComponent(rel);
    } catch {
      // Preserve raw path
    }
    if (!rel || rel.endsWith('/')) {
      rel = `${rel}index.html`;
    }
    if (rel.includes('..') || rel.includes('\\') || rel.includes('\0')) {
      return '';
    }
    return `web/${rel}`;
  }

  private getMimeType(rawPath: string): string {
    const lower: string = rawPath.toLowerCase();
    if (lower.endsWith('.html') || lower.endsWith('.htm')) return 'text/html';
    if (lower.endsWith('.js') || lower.endsWith('.mjs')) return 'application/javascript';
    if (lower.endsWith('.css')) return 'text/css';
    if (lower.endsWith('.json')) return 'application/json';
    if (lower.endsWith('.svg')) return 'image/svg+xml';
    if (lower.endsWith('.png')) return 'image/png';
    if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
    if (lower.endsWith('.webp')) return 'image/webp';
    if (lower.endsWith('.ico')) return 'image/x-icon';
    if (lower.endsWith('.woff2')) return 'font/woff2';
    if (lower.endsWith('.woff')) return 'font/woff';
    if (lower.endsWith('.ttf')) return 'font/ttf';
    if (lower.endsWith('.wasm')) return 'application/wasm';
    return 'application/octet-stream';
  }

  private isTextMime(mime: string): boolean {
    return (
      mime.startsWith('text/') ||
      mime === 'application/javascript' ||
      mime === 'application/json' ||
      mime === 'image/svg+xml'
    );
  }

  private buildStatusResponse(code: number, reason: string, body: string): WebResourceResponse {
    const response: WebResourceResponse = new WebResourceResponse();
    response.setResponseData(body);
    response.setResponseMimeType('text/plain');
    response.setResponseEncoding('utf-8');
    response.setResponseCode(code);
    response.setReasonMessage(reason);
    response.setResponseHeader([
      { headerKey: 'X-Content-Type-Options', headerValue: 'nosniff' }
    ]);
    response.setResponseIsReady(true);
    return response;
  }

  private serveLocalAsset(rawPath: string): WebResourceResponse {
    if (!rawPath) {
      return this.buildStatusResponse(403, 'Forbidden', 'Forbidden');
    }
    const ctx: common.UIAbilityContext | undefined =
      ohosHostState.mainContext ?? (this.getUIContext().getHostContext() as common.UIAbilityContext | undefined);
    if (!ctx) {
      return this.buildStatusResponse(500, 'Internal Error', 'Context unavailable');
    }
    let effectivePath: string = rawPath;
    let bytes: Uint8Array;
    try {
      bytes = ctx.resourceManager.getRawFileContentSync(effectivePath);
    } catch {
      const lastSeg: string = effectivePath.split('/').pop() ?? '';
      if (!lastSeg.includes('.')) {
        effectivePath = 'web/index.html';
        try {
          bytes = ctx.resourceManager.getRawFileContentSync(effectivePath);
        } catch {
          return this.buildStatusResponse(404, 'Not Found', 'Not Found');
        }
      } else {
        return this.buildStatusResponse(404, 'Not Found', 'Not Found');
      }
    }

    const buffer: ArrayBuffer = new ArrayBuffer(bytes.byteLength);
    new Uint8Array(buffer).set(bytes);
    const mime: string = this.getMimeType(effectivePath);
    const headers: Array<Header> = [
      { headerKey: 'Access-Control-Allow-Origin', headerValue: APP_ORIGIN },
      { headerKey: 'X-Content-Type-Options', headerValue: 'nosniff' },
      {
        headerKey: 'Cache-Control',
        headerValue: effectivePath.startsWith('web/assets/')
          ? 'public, max-age=31536000, immutable'
          : 'no-cache'
      }
    ];
    if (mime === 'text/html') {
      headers.push({ headerKey: 'Content-Security-Policy', headerValue: APP_CSP_HEADER });
      headers.push({ headerKey: 'X-Frame-Options', headerValue: 'DENY' });
    }
    const response: WebResourceResponse = new WebResourceResponse();
    response.setResponseData(buffer);
    response.setResponseMimeType(mime);
    response.setResponseEncoding(this.isTextMime(mime) ? 'utf-8' : '');
    response.setResponseCode(200);
    response.setReasonMessage('OK');
    response.setResponseHeader(headers);
    response.setResponseIsReady(true);
    return response;
  }

  build() {
    Column() {
      if (this.renderCrashed) {
        Column({ space: 14 }) {
          Text('渲染引擎发生异常中断')
            .fontSize(18)
            .fontWeight(FontWeight.Bold)
            .fontColor('#DFE1E5')
          Text('检测到工作台渲染进程连续异常退出，已暂停自动重载以保护系统资源。')
            .fontSize(13.5)
            .fontColor('#868A91')
          Row({ space: 12 }) {
            Button('清理缓存并重新加载')
              .type(ButtonType.Normal)
              .height(38)
              .borderRadius(8)
              .backgroundColor('#3574F0')
              .fontColor('#FFFFFF')
              .fontSize(13.5)
              .onClick(() => {
                this.recoverFromCrash();
              })
            Button('退出应用')
              .type(ButtonType.Normal)
              .height(38)
              .borderRadius(8)
              .backgroundColor('#31343A')
              .fontColor('#DFE1E5')
              .fontSize(13.5)
              .onClick(() => {
                this.bridgeProxy?.exitApp();
              })
          }
        }
        .width('100%')
        .height('100%')
        .justifyContent(FlexAlign.Center)
        .alignItems(HorizontalAlign.Center)
        .padding(24)
        .backgroundColor(this.pageBgColor)
      } else if (this.bridgeProxy) {
        Stack() {
          Web({
            src: APP_ENTRY_URL,
            controller: this.controller
          })
            .width('100%')
            .height('100%')
            .backgroundColor(this.pageBgColor)
            .javaScriptAccess(true)
            .domStorageAccess(true)
            .databaseAccess(false)
            .geolocationAccess(false)
            .fileAccess(false)
            .imageAccess(true)
            .onlineImageAccess(false)
            .zoomAccess(false)
            .multiWindowAccess(false)
            .mixedMode(MixedMode.None)
            .keyboardAvoidMode(WebKeyboardAvoidMode.RESIZE_CONTENT)
            .onInterceptRequest((event) => {
              const requestUrl: string = event?.request?.getRequestUrl() ?? '';
              const rawPath: string | null = this.resolveRawFilePath(requestUrl);
              if (rawPath !== null) {
                return this.serveLocalAsset(rawPath);
              }
              if (/^https?:\/\//i.test(requestUrl)) {
                hilog.warn(DOMAIN, TAG, 'Blocked direct external WebView request');
                return this.buildStatusResponse(403, 'Forbidden', 'Direct external requests are blocked');
              }
              return null;
            })
            .onLoadIntercept((event) => {
              const req = event?.data;
              const url: string = req?.getRequestUrl() ?? '';
              if (!url) {
                return true;
              }
              if (this.isAppOriginUrl(url) || url === 'about:blank' || url.startsWith('blob:')) {
                return false;
              }
              const isMain: boolean = req ? req.isMainFrame() : true;
              if (isMain && /^(?:https?:\/\/|mailto:)/i.test(url)) {
                this.bridgeProxy?.openUrl(url);
                return true;
              }
              return true;
            })
            .onFirstContentfulPaint(() => {
              this.markPageReady();
            })
            .onPageEnd(() => {
              this.markPageReady();
            })
            .onErrorReceive((event) => {
              const errInfo: string = event?.error?.getErrorInfo() ?? '';
              hilog.error(DOMAIN, TAG, 'Web error: %{private}s', errInfo);
              this.markPageReady();
            })
            .onRenderExited((event) => {
              const now: number = Date.now();
              this.renderRetryTimestamps = this.renderRetryTimestamps.filter(
                (ts: number) => now - ts < RENDER_RETRY_WINDOW_MS
              );
              this.renderRetryTimestamps.push(now);
              hilog.error(
                DOMAIN,
                TAG,
                'Web render exited (reason=%{public}d, retries=%{public}d)',
                event?.renderExitReason ?? -1,
                this.renderRetryTimestamps.length
              );
              if (this.renderRetryTimestamps.length > MAX_RENDER_RETRIES) {
                this.renderCrashed = true;
                return;
              }
              try {
                this.controller.loadUrl(APP_ENTRY_URL);
              } catch {
                this.renderCrashed = true;
              }
            })
            .javaScriptProxy({
              object: this.bridgeProxy,
              name: '__PACER_OHOS__',
              methodList: [
                'startCommand',
                'invokeCommand',
                'pollEvents',
                'getPlatformInfo',
                'setWindowTheme',
                'copyText',
                'openUrl',
                'setCanConsumeBack',
                'startPickPath',
                'startCommitSavedFile',
                'consumePendingOpenFile',
                'revokePrivacyConsent',
                'exitApp'
              ],
              controller: this.controller
            })
            .onShowFileSelector((event): boolean => {
              if (!event) {
                return false;
              }
              const ctx: common.UIAbilityContext | undefined =
                ohosHostState.mainContext ??
                (this.getUIContext().getHostContext() as common.UIAbilityContext | undefined);
              if (!ctx) {
                event.result.handleFileList([]);
                return true;
              }
              const mode: FileSelectorMode = event.fileSelector.getMode();
              const docOpts: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
              docOpts.maxSelectNumber = mode === FileSelectorMode.FileOpenMultipleMode ? 16 : 1;
              const viewPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
              viewPicker.select(docOpts)
                .then((uris: Array<string>) => {
                  event.result.handleFileList(uris || []);
                })
                .catch(() => {
                  event.result.handleFileList([]);
                });
              return true;
            })

          if (!this.pageReady) {
            Column({ space: 12 }) {
              LoadingProgress()
                .width(36)
                .height(36)
                .color('#3574F0')
              Text('Pacer — 原生数据库 IDE')
                .fontSize(15)
                .fontColor('#868A91')
            }
            .width('100%')
            .height('100%')
            .justifyContent(FlexAlign.Center)
            .alignItems(HorizontalAlign.Center)
            .backgroundColor(this.pageBgColor)
          }
        }
        .width('100%')
        .height('100%')
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.pageBgColor)
  }
}
