import { common, Want } from '@kit.AbilityKit';
import { fileIo as fs, picker } from '@kit.CoreFileKit';
import { http } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { url as arkUrl, util } from '@kit.ArkTS';
import { window } from '@kit.ArkUI';

const DOMAIN = 0x0000;
const TAG = 'PacerBridge';
const DEFAULT_SERVER_URL = 'https://fwpt.cn';
const MAX_LOCAL_TEXT_BYTES = 5 * 1024 * 1024;
const MAX_HTTP_RESPONSE_BYTES = 16 * 1024 * 1024;
const MAX_HTTP_BODY_BASE64_LEN = 22 * 1024 * 1024; // ~16 MB decoded
const MAX_SAVE_BASE64_LEN = 28 * 1024 * 1024; // ~20 MB decoded

const IPV4_PRIVATE_10_RE = /^10\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/;
const IPV4_PRIVATE_192_RE = /^192\.168\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/;
const IPV4_PRIVATE_172_RE = /^172\.(1[6-9]|2\d|3[0-1])\.(25[0-5]|2[0-4]\d|1?\d?\d)\.(25[0-5]|2[0-4]\d|1?\d?\d)$/;

interface NativeHttpRequestPayload {
  url?: string;
  method?: string;
  headers?: Record<string, string>;
  body?: string;
  bodyBase64?: string;
  timeoutMs?: number;
}

interface NativeHttpResponsePayload {
  ok: boolean;
  status: number;
  headers?: Record<string, string>;
  body?: string;
  error?: string;
}

interface OpenedLocalFilePayload {
  ok: boolean;
  name?: string;
  content?: string;
  uri?: string;
  error?: string;
}

interface ParsedOriginResult {
  valid: boolean;
  origin: string;
}

/**
 * 保持鸿蒙 PC 主窗口、UIAbilityContext 与生命周期回调引用
 */
export class HarmonyRuntimeHolder {
  private static abilityContext: common.UIAbilityContext | null = null;
  private static mainWindow: window.Window | null = null;
  private static pendingFileUri: string | null = null;
  private static privacyChangedCallback: ((accepted: boolean) => void) | null = null;
  private static openFileCallback: (() => void) | null = null;

  static setContext(ctx: common.UIAbilityContext): void {
    HarmonyRuntimeHolder.abilityContext = ctx;
  }

  static getContext(): common.UIAbilityContext | null {
    return HarmonyRuntimeHolder.abilityContext;
  }

  static setMainWindow(win: window.Window): void {
    HarmonyRuntimeHolder.mainWindow = win;
  }

  static getMainWindow(): window.Window | null {
    return HarmonyRuntimeHolder.mainWindow;
  }

  static setPendingFileUri(uri: string | null): void {
    HarmonyRuntimeHolder.pendingFileUri = uri;
  }

  static takePendingFileUri(): string | null {
    const uri = HarmonyRuntimeHolder.pendingFileUri;
    HarmonyRuntimeHolder.pendingFileUri = null;
    return uri;
  }

  static setPrivacyChangedCallback(cb: ((accepted: boolean) => void) | null): void {
    HarmonyRuntimeHolder.privacyChangedCallback = cb;
  }

  static notifyPrivacyChanged(accepted: boolean): void {
    if (HarmonyRuntimeHolder.privacyChangedCallback) {
      HarmonyRuntimeHolder.privacyChangedCallback(accepted);
    }
  }

  static setOpenFileCallback(cb: (() => void) | null): void {
    HarmonyRuntimeHolder.openFileCallback = cb;
  }

  static notifyOpenFile(): void {
    if (HarmonyRuntimeHolder.openFileCallback) {
      HarmonyRuntimeHolder.openFileCallback();
    }
  }

  static clearRuntimeRefs(): void {
    HarmonyRuntimeHolder.mainWindow = null;
    HarmonyRuntimeHolder.abilityContext = null;
    HarmonyRuntimeHolder.pendingFileUri = null;
    HarmonyRuntimeHolder.privacyChangedCallback = null;
    HarmonyRuntimeHolder.openFileCallback = null;
  }
}

/**
 * 注入到 ArkWeb 的 `window.__PACER_HARMONY__` 原生桥接对象
 */
export class HarmonyBridge {
  readonly platform: string = 'harmonyos-pc';
  readonly appVersion: string = '1.0.0';

  getPlatform(): string {
    return 'harmonyos-pc';
  }

  getAppVersion(): string {
    return this.appVersion;
  }

  private getDataDir(): string | null {
    const ctx = HarmonyRuntimeHolder.getContext();
    if (!ctx) return null;
    const dataDir = `${ctx.filesDir}/Pacer-data`;
    try {
      if (!fs.accessSync(dataDir)) {
        fs.mkdirSync(dataDir);
      }
    } catch {
      try {
        fs.mkdirSync(dataDir);
      } catch {
        return null;
      }
    }
    return dataDir;
  }

  private writeAtomicText(filePath: string, text: string): boolean {
    try {
      const tmpPath = `${filePath}.tmp`;
      const file = fs.openSync(tmpPath, fs.OpenMode.CREATE | fs.OpenMode.WRITE_ONLY | fs.OpenMode.TRUNC);
      try {
        fs.writeSync(file.fd, text);
      } finally {
        fs.closeSync(file);
      }
      fs.renameSync(tmpPath, filePath);
      return true;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'writeAtomicText failed: %{private}s', String(err));
      return false;
    }
  }

  /** 读取用户是否已在首次启动时明确同意《用户协议》与《隐私政策》 */
  readPrivacyAccepted(): boolean {
    const dataDir = this.getDataDir();
    if (!dataDir) return false;
    const flagPath = `${dataDir}/privacy.flag`;
    try {
      if (!fs.accessSync(flagPath)) return false;
      return fs.readTextSync(flagPath).trim() === '1';
    } catch {
      return false;
    }
  }

  /**
   * 持久化记录用户隐私政策同意状态（仅由原生 PrivacyConsentGate 调用，不暴露给 WebView JS）
   */
  writePrivacyAcceptedInternal(accepted: boolean): boolean {
    const dataDir = this.getDataDir();
    if (!dataDir) return false;
    const ok = this.writeAtomicText(`${dataDir}/privacy.flag`, accepted ? '1' : '0');
    if (ok) {
      HarmonyRuntimeHolder.notifyPrivacyChanged(accepted);
    }
    return ok;
  }

  /** 撤回隐私同意：清理已保存的服务端配置与待打开文件，清除同意标记并切回首次启动确认页 */
  revokePrivacyConsent(): boolean {
    HarmonyRuntimeHolder.setPendingFileUri(null);
    const dataDir = this.getDataDir();
    if (dataDir) {
      const confPath = `${dataDir}/server.conf`;
      try {
        if (fs.accessSync(confPath)) {
          fs.unlinkSync(confPath);
        }
      } catch {
        // ignore cleanup error
      }
    }
    return this.writePrivacyAcceptedInternal(false);
  }

  private isPrivateOrLocalHost(hostname: string): boolean {
    const lower = hostname.toLowerCase();
    return (
      lower === 'localhost' ||
      lower === '127.0.0.1' ||
      lower === '[::1]' ||
      lower === '::1' ||
      IPV4_PRIVATE_10_RE.test(lower) ||
      IPV4_PRIVATE_192_RE.test(lower) ||
      IPV4_PRIVATE_172_RE.test(lower)
    );
  }

  /**
   * 严格解析并规范化合法的 HTTP/HTTPS Origin：
   * - 使用 @kit.ArkTS url.URL 规范解析，彻底防 userinfo@、反斜杠与控制字符绕过；
   * - 公网域名/IP 强制要求 HTTPS；仅允许精确回环或精确 RFC1918 私网 IPv4 使用 HTTP；
   * - 拒绝包含内嵌账号密码（username/password）的 URL；
   * - 返回规范化的 `scheme://host[:port]`。
   */
  private parseAllowedOrigin(rawUrl: string): ParsedOriginResult {
    const trimmed = typeof rawUrl === 'string' ? rawUrl.trim() : '';
    if (!trimmed || /[\u0000-\u001f\u007f\\]/.test(trimmed)) {
      return { valid: false, origin: '' };
    }
    let parsed: arkUrl.URL;
    try {
      parsed = arkUrl.URL.parseURL(trimmed);
    } catch {
      return { valid: false, origin: '' };
    }
    const protocol = (parsed.protocol || '').toLowerCase();
    if (protocol !== 'https:' && protocol !== 'http:') {
      return { valid: false, origin: '' };
    }
    if ((parsed.username && parsed.username.length > 0) || (parsed.password && parsed.password.length > 0)) {
      return { valid: false, origin: '' };
    }
    const hostname = (parsed.hostname || '').toLowerCase();
    if (!hostname || hostname.includes('@') || hostname.includes(' ')) {
      return { valid: false, origin: '' };
    }
    // 禁止链接本地元数据地址 (169.254.0.0/16) 与 0.0.0.0
    if (hostname.startsWith('169.254.') || hostname === '0.0.0.0') {
      return { valid: false, origin: '' };
    }
    if (protocol === 'http:' && !this.isPrivateOrLocalHost(hostname)) {
      return { valid: false, origin: '' };
    }
    const hostPort = parsed.host;
    if (!hostPort) {
      return { valid: false, origin: '' };
    }
    return { valid: true, origin: `${protocol}//${hostPort.toLowerCase()}` };
  }

  readServerUrl(): string {
    const dataDir = this.getDataDir();
    if (!dataDir) return DEFAULT_SERVER_URL;
    const confPath = `${dataDir}/server.conf`;
    try {
      if (!fs.accessSync(confPath)) return DEFAULT_SERVER_URL;
      const saved = fs.readTextSync(confPath).trim();
      const parsed = this.parseAllowedOrigin(saved);
      if (parsed.valid) {
        return parsed.origin;
      }
    } catch {
      // fallback
    }
    return DEFAULT_SERVER_URL;
  }

  writeServerUrl(rawUrl: string): boolean {
    const parsed = this.parseAllowedOrigin(rawUrl);
    if (!parsed.valid) return false;
    const dataDir = this.getDataDir();
    if (!dataDir) return false;
    return this.writeAtomicText(`${dataDir}/server.conf`, parsed.origin);
  }

  private mapMethod(method: string): http.RequestMethod {
    const upper = method.toUpperCase();
    if (upper === 'POST') return http.RequestMethod.POST;
    if (upper === 'PUT') return http.RequestMethod.PUT;
    if (upper === 'DELETE') return http.RequestMethod.DELETE;
    if (upper === 'HEAD') return http.RequestMethod.HEAD;
    if (upper === 'OPTIONS') return http.RequestMethod.OPTIONS;
    return http.RequestMethod.GET;
  }

  private async executeNativeHttp(
    targetUrl: string,
    method: string,
    headers: Record<string, string>,
    timeoutMs: number,
    body?: string,
    bodyBase64?: string
  ): Promise<string> {
    const options: http.HttpRequestOptions = {
      method: this.mapMethod(method),
      header: headers,
      expectDataType: http.HttpDataType.STRING,
      usingCache: false,
      connectTimeout: Math.min(15000, timeoutMs),
      readTimeout: timeoutMs,
      maxLimit: MAX_HTTP_RESPONSE_BYTES
    };

    const client = http.createHttp();
    try {
      if (typeof bodyBase64 === 'string' && bodyBase64.length > 0) {
        if (bodyBase64.length > MAX_HTTP_BODY_BASE64_LEN) {
          const tooBig: NativeHttpResponsePayload = {
            ok: false,
            status: 0,
            error: '上传内容超过单次安全传输上限（16 MB）'
          };
          return JSON.stringify(tooBig);
        }
        const helper = new util.Base64Helper();
        const bytes = helper.decodeSync(bodyBase64);
        const bodyBuf = new ArrayBuffer(bytes.byteLength);
        new Uint8Array(bodyBuf).set(bytes);
        options.extraData = bodyBuf;
      } else if (typeof body === 'string' && body.length > 0) {
        if (body.length > MAX_HTTP_RESPONSE_BYTES) {
          const tooBig: NativeHttpResponsePayload = {
            ok: false,
            status: 0,
            error: '请求体超过单次安全传输上限（16 MB）'
          };
          return JSON.stringify(tooBig);
        }
        options.extraData = body;
      }

      const res = await client.request(targetUrl, options);
      const resHeaders: Record<string, string> = {};
      if (res.header) {
        const hdrObj = res.header as Record<string, Object>;
        const hdrKeys = Object.keys(hdrObj);
        for (let i = 0; i < hdrKeys.length; i++) {
          const hk = hdrKeys[i];
          resHeaders[hk.toLowerCase()] = String(hdrObj[hk]);
        }
      }

      let bodyStr = '';
      if (typeof res.result === 'string') {
        bodyStr = res.result;
      } else if (res.result instanceof ArrayBuffer) {
        const dec = util.TextDecoder.create('utf-8');
        bodyStr = dec.decodeToString(new Uint8Array(res.result));
      } else if (res.result !== null && res.result !== undefined) {
        bodyStr = JSON.stringify(res.result);
      }

      if (bodyStr.length > MAX_HTTP_RESPONSE_BYTES) {
        const tooBig: NativeHttpResponsePayload = {
          ok: false,
          status: res.responseCode,
          error: '服务端返回数据超过单次安全读取上限（16 MB），请缩小查询范围'
        };
        return JSON.stringify(tooBig);
      }

      const out: NativeHttpResponsePayload = {
        ok: res.responseCode >= 200 && res.responseCode < 300,
        status: res.responseCode,
        headers: resHeaders,
        body: bodyStr
      };
      return JSON.stringify(out);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      hilog.warn(DOMAIN, TAG, 'executeNativeHttp failed: %{private}s', msg);
      const failed: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: `网络请求失败：${msg}`
      };
      return JSON.stringify(failed);
    } finally {
      client.destroy();
    }
  }

  /**
   * 节点连通性探测专用接口（不携带 Authorization 令牌，仅允许 GET <origin>/pacer/api/v1/auth/health）
   */
  async probeServerHealth(rawOrigin: string): Promise<string> {
    if (!this.readPrivacyAccepted()) {
      const blocked: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '请先阅读并同意《用户协议》与《隐私政策》后再启用联网功能'
      };
      return JSON.stringify(blocked);
    }
    const parsed = this.parseAllowedOrigin(rawOrigin);
    if (!parsed.valid) {
      const invalid: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '服务端地址不符合安全传输规范（公网地址必须使用 HTTPS）'
      };
      return JSON.stringify(invalid);
    }
    const probeUrl = `${parsed.origin}/pacer/api/v1/auth/health`;
    return this.executeNativeHttp(probeUrl, 'GET', { 'Accept': 'application/json' }, 8000);
  }

  /**
   * 鸿蒙原生业务网络请求桥接：
   * 1. 强合规闸门：用户未同意隐私政策前直接拒绝一切联网请求；
   * 2. 严格同源绑定：只允许访问当前已保存的服务端节点（readServerUrl），杜绝任意目标 SSRF；
   * 3. 使用 @kit.NetworkKit 发起加密请求并限制响应体上限（16 MB）。
   */
  async httpRequest(requestJson: string): Promise<string> {
    if (!this.readPrivacyAccepted()) {
      const blocked: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '请先阅读并同意《用户协议》与《隐私政策》后再启用联网功能'
      };
      return JSON.stringify(blocked);
    }

    let payload: NativeHttpRequestPayload;
    try {
      payload = JSON.parse(requestJson) as NativeHttpRequestPayload;
    } catch {
      const bad: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '无效的网络请求参数'
      };
      return JSON.stringify(bad);
    }

    const reqUrl = typeof payload.url === 'string' ? payload.url.trim() : '';
    const parsed = this.parseAllowedOrigin(reqUrl);
    if (!parsed.valid) {
      const invalid: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '请求目标地址不符合安全传输规范（公网地址必须使用 HTTPS）'
      };
      return JSON.stringify(invalid);
    }

    const configuredOrigin = this.readServerUrl();
    if (parsed.origin !== configuredOrigin) {
      const denied: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '安全拦截：请求目标与当前配置的服务端节点不一致，请先保存节点配置'
      };
      return JSON.stringify(denied);
    }

    const timeoutMs = typeof payload.timeoutMs === 'number'
      ? Math.min(120000, Math.max(5000, payload.timeoutMs))
      : 30000;
    const reqHeaders: Record<string, string> = {};
    if (payload.headers) {
      const keys = Object.keys(payload.headers);
      for (let i = 0; i < keys.length; i++) {
        const k = keys[i];
        const v = payload.headers[k];
        if (typeof v === 'string' && !/[\r\n]/.test(k) && !/[\r\n]/.test(v)) {
          reqHeaders[k] = v;
        }
      }
    }

    return this.executeNativeHttp(
      reqUrl,
      payload.method || 'GET',
      reqHeaders,
      timeoutMs,
      payload.body,
      payload.bodyBase64
    );
  }

  private isSafeReadableUri(uri: string): boolean {
    const trimmed = uri.trim();
    if (!trimmed || !trimmed.startsWith('file://') || /[\u0000-\u001f\u007f]/.test(trimmed)) {
      return false;
    }
    const lower = trimmed.toLowerCase();
    if (lower.includes('..') || lower.includes('/data/storage/')) {
      return false;
    }
    const ctx = HarmonyRuntimeHolder.getContext();
    if (ctx) {
      const filesDir = ctx.filesDir ? ctx.filesDir.toLowerCase() : '';
      const cacheDir = ctx.cacheDir ? ctx.cacheDir.toLowerCase() : '';
      if ((filesDir && lower.includes(filesDir)) || (cacheDir && lower.includes(cacheDir))) {
        return false;
      }
    }
    return true;
  }

  private extractSafeFilename(uri: string): string {
    const parts = uri.split('/');
    const rawSeg = parts.length > 0 ? parts[parts.length - 1] : '';
    let decoded = rawSeg;
    try {
      decoded = decodeURIComponent(rawSeg);
    } catch {
      // 文件名包含未转义 '%' 时保留原始段名
    }
    const clean = decoded.replace(/[\\/:*?"<>|\u0000-\u001f\u007f]/g, '_').trim();
    return clean.length > 0 ? clean : 'script.sql';
  }

  private readTextFileByUri(uri: string): OpenedLocalFilePayload {
    if (!this.isSafeReadableUri(uri)) {
      return { ok: false, error: '拒绝读取不受信任或应用内部沙箱路径的文件' };
    }
    try {
      const file = fs.openSync(uri, fs.OpenMode.READ_ONLY);
      try {
        const st = fs.statSync(file.fd);
        if (!st.isFile()) {
          return { ok: false, error: '所选路径不是普通文本文件' };
        }
        if (st.size > MAX_LOCAL_TEXT_BYTES) {
          hilog.warn(DOMAIN, TAG, 'Selected file exceeds 5MB limit: %{public}d', st.size);
          return { ok: false, error: '本地 SQL 文件不能超过 5 MB' };
        }
        if (st.size === 0) {
          return { ok: true, name: this.extractSafeFilename(uri), content: '', uri };
        }
        const totalSize = st.size;
        const merged = new Uint8Array(totalSize);
        let offset = 0;
        const chunkBuf = new ArrayBuffer(Math.min(65536, totalSize));
        while (offset < totalSize) {
          const remain = totalSize - offset;
          const readLen = fs.readSync(file.fd, chunkBuf, { offset, length: Math.min(chunkBuf.byteLength, remain) });
          if (readLen <= 0) break;
          merged.set(new Uint8Array(chunkBuf, 0, readLen), offset);
          offset += readLen;
        }
        const dec = util.TextDecoder.create('utf-8');
        const content = dec.decodeToString(merged.subarray(0, offset));
        return { ok: true, name: this.extractSafeFilename(uri), content, uri };
      } finally {
        fs.closeSync(file);
      }
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'readTextFileByUri failed: %{private}s', String(err));
      return { ok: false, error: '读取本地文件失败，请确认文件可读且为 UTF-8 文本格式' };
    }
  }

  /** 读取从鸿蒙文件管理器双击 .sql / .md 文件传入的内容 */
  consumePendingOpenFile(): string {
    const uri = HarmonyRuntimeHolder.takePendingFileUri();
    if (!uri) return '';
    return JSON.stringify(this.readTextFileByUri(uri));
  }

  /** 调用鸿蒙系统原生文件选择器打开本地 .sql / .md / .txt 文件 */
  async openTextFile(): Promise<string> {
    const ctx = HarmonyRuntimeHolder.getContext();
    if (!ctx) return '';
    try {
      const selectOpts = new picker.DocumentSelectOptions();
      selectOpts.maxSelectNumber = 1;
      selectOpts.fileSuffixFilters = ['SQL 脚本|.sql,.ddl,.dml', 'Markdown/文本|.md,.txt'];
      const docPicker = new picker.DocumentViewPicker(ctx);
      const uris = await docPicker.select(selectOpts);
      if (!uris || uris.length === 0) return '';
      return JSON.stringify(this.readTextFileByUri(uris[0]));
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'openTextFile failed: %{private}s', String(err));
      return JSON.stringify({ ok: false, error: '打开系统文件选择器失败' });
    }
  }

  /** 调用鸿蒙系统原生文件保存对话框导出 CSV / JSON / SQL / BPMN 文件 */
  async saveFile(filename: string, contentBase64: string, _mimeType: string): Promise<string> {
    const ctx = HarmonyRuntimeHolder.getContext();
    if (!ctx) return '';
    if (typeof contentBase64 !== 'string' || contentBase64.length > MAX_SAVE_BASE64_LEN) {
      hilog.warn(DOMAIN, TAG, 'saveFile rejected oversized payload');
      return '';
    }
    try {
      const cleanName = (filename || 'pacer-export.sql')
        .replace(/[\\/:*?"<>|\u0000-\u001f\u007f]/g, '_')
        .replace(/^\.+/, '')
        .slice(0, 120) || 'pacer-export.sql';
      const saveOpts = new picker.DocumentSaveOptions();
      saveOpts.newFileNames = [cleanName];
      const dotIdx = cleanName.lastIndexOf('.');
      if (dotIdx > 0 && dotIdx < cleanName.length - 1) {
        const ext = cleanName.slice(dotIdx).toLowerCase();
        if (/^\.[a-z0-9]{1,8}$/.test(ext)) {
          saveOpts.fileSuffixChoices = [ext];
        }
      }
      const docPicker = new picker.DocumentViewPicker(ctx);
      const uris = await docPicker.save(saveOpts);
      if (!uris || uris.length === 0) return '';
      const targetUri = uris[0];
      const helper = new util.Base64Helper();
      const bytes = helper.decodeSync(contentBase64);
      const payload = new ArrayBuffer(bytes.byteLength);
      new Uint8Array(payload).set(bytes);
      let file: fs.File;
      try {
        file = fs.openSync(targetUri, fs.OpenMode.READ_WRITE | fs.OpenMode.TRUNC);
      } catch {
        file = fs.openSync(targetUri, fs.OpenMode.READ_WRITE);
        try {
          fs.truncateSync(file.fd, 0);
        } catch {
          // 若提供者不支持先 truncate，则在写入后再次 truncate
        }
      }
      try {
        fs.writeSync(file.fd, payload);
        try {
          fs.truncateSync(file.fd, payload.byteLength);
        } catch {
          // 部分文档提供者不支持 truncateSync，已通过 TRUNC 标志保证
        }
      } finally {
        fs.closeSync(file);
      }
      return targetUri;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'saveFile failed: %{private}s', String(err));
      return '';
    }
  }

  /** 通过鸿蒙系统浏览器打开外部链接（仅允许安全 HTTPS / 私网 HTTP / mailto） */
  async openExternalUrl(rawUrl: string): Promise<boolean> {
    const ctx = HarmonyRuntimeHolder.getContext();
    const trimmed = typeof rawUrl === 'string' ? rawUrl.trim() : '';
    if (!ctx || !trimmed || /[\u0000-\u001f\u007f\s]/.test(trimmed)) return false;
    const isMailto = /^mailto:[^\s@]+@[^\s@]+$/i.test(trimmed);
    const isHttpAllowed = this.parseAllowedOrigin(trimmed).valid;
    if (!isMailto && !isHttpAllowed) return false;
    try {
      const want: Want = {
        action: 'ohos.want.action.viewData',
        entities: ['entity.system.browsable'],
        uri: trimmed
      };
      await ctx.startAbility(want);
      return true;
    } catch {
      return false;
    }
  }

  /** 用户拒绝隐私政策时优雅退出应用 */
  async exitApp(): Promise<void> {
    const ctx = HarmonyRuntimeHolder.getContext();
    if (ctx) {
      try {
        await ctx.terminateSelf();
        return;
      } catch (err) {
        hilog.warn(DOMAIN, TAG, 'terminateSelf failed: %{private}s', String(err));
      }
    }
    await this.windowAction('close');
  }

  /** 鸿蒙 PC 窗口最小化 / 最大化 / 关闭控制 */
  async windowAction(action: string): Promise<void> {
    const win = HarmonyRuntimeHolder.getMainWindow();
    if (!win) return;
    try {
      if (action === 'minimize') {
        await win.minimize();
      } else if (action === 'toggleMaximize') {
        if (win.getWindowStatus() === window.WindowStatusType.MAXIMIZE) {
          await win.recover();
        } else {
          await win.maximize();
        }
      } else if (action === 'close') {
        await win.destroyWindow();
      }
    } catch {
      // 忽略当前窗口模式不支持的操作
    }
  }
}
