import { common, Want } from '@kit.AbilityKit';
import { fileIo as fs, picker } from '@kit.CoreFileKit';
import { http } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { window } from '@kit.ArkUI';

const DOMAIN = 0x0000;
const TAG = 'PacerBridge';
const DEFAULT_SERVER_URL = 'https://fwpt.cn';
const MAX_LOCAL_TEXT_BYTES = 5 * 1024 * 1024;
const MAX_HTTP_RESPONSE_BYTES = 16 * 1024 * 1024;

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
  name: string;
  content: string;
  uri?: string;
}

/**
 * 保持鸿蒙 PC 主窗口、UIAbilityContext 与隐私同意状态回调引用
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
      hilog.error(DOMAIN, TAG, 'writeAtomicText failed: %{public}s', String(err));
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

  /** 持久化记录用户隐私政策同意状态 */
  writePrivacyAccepted(accepted: boolean): boolean {
    const dataDir = this.getDataDir();
    if (!dataDir) return false;
    const ok = this.writeAtomicText(`${dataDir}/privacy.flag`, accepted ? '1' : '0');
    if (ok) {
      HarmonyRuntimeHolder.notifyPrivacyChanged(accepted);
    }
    return ok;
  }

  /** 撤回隐私同意：清除同意标记并切回首次启动确认页 */
  revokePrivacyConsent(): boolean {
    return this.writePrivacyAccepted(false);
  }

  /** 校验服务端或请求 URL 合法性（公网强制 HTTPS，允许企业私有内网 HTTP） */
  private isAllowedHttpUrl(rawUrl: string): boolean {
    const trimmed = rawUrl.trim();
    if (!trimmed || /[\u0000-\u001f\u007f]/.test(trimmed)) return false;
    if (trimmed.startsWith('https://')) return true;
    if (trimmed.startsWith('http://')) {
      const afterScheme = trimmed.slice('http://'.length);
      const hostPort = afterScheme.split('/')[0].toLowerCase();
      const host = hostPort.startsWith('[') ? hostPort.slice(1, hostPort.indexOf(']')) : hostPort.split(':')[0];
      return (
        host === 'localhost' ||
        host === '127.0.0.1' ||
        host === '::1' ||
        host.startsWith('10.') ||
        host.startsWith('192.168.') ||
        /^172\.(1[6-9]|2\d|3[0-1])\./.test(host)
      );
    }
    return false;
  }

  readServerUrl(): string {
    const dataDir = this.getDataDir();
    if (!dataDir) return DEFAULT_SERVER_URL;
    const confPath = `${dataDir}/server.conf`;
    try {
      if (!fs.accessSync(confPath)) return DEFAULT_SERVER_URL;
      const saved = fs.readTextSync(confPath).trim();
      if (saved && this.isAllowedHttpUrl(saved)) {
        return saved.replace(/\/+$/, '');
      }
    } catch {
      // fallback
    }
    return DEFAULT_SERVER_URL;
  }

  writeServerUrl(url: string): boolean {
    const trimmed = typeof url === 'string' ? url.trim().replace(/\/+$/, '') : '';
    if (!this.isAllowedHttpUrl(trimmed)) return false;
    const dataDir = this.getDataDir();
    if (!dataDir) return false;
    return this.writeAtomicText(`${dataDir}/server.conf`, trimmed);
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

  /**
   * 鸿蒙原生网络请求桥接：
   * 1. 强合规闸门：用户未同意隐私政策前直接拒绝一切联网请求；
   * 2. 使用 @kit.NetworkKit 发起 HTTPS 请求，彻底避免 ArkWeb 虚拟源跨源 CORS 问题。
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

    const url = typeof payload.url === 'string' ? payload.url.trim() : '';
    if (!this.isAllowedHttpUrl(url)) {
      const invalid: NativeHttpResponsePayload = {
        ok: false,
        status: 0,
        error: '请求目标地址不符合安全传输规范（公网地址必须使用 HTTPS）'
      };
      return JSON.stringify(invalid);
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

    const options: http.HttpRequestOptions = {
      method: this.mapMethod(payload.method || 'GET'),
      header: reqHeaders,
      expectDataType: http.HttpDataType.STRING,
      usingCache: false,
      connectTimeout: Math.min(15000, timeoutMs),
      readTimeout: timeoutMs
    };

    if (typeof payload.bodyBase64 === 'string' && payload.bodyBase64.length > 0) {
      const helper = new util.Base64Helper();
      const bytes = helper.decodeSync(payload.bodyBase64);
      options.extraData = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
    } else if (typeof payload.body === 'string' && payload.body.length > 0) {
      options.extraData = payload.body;
    }

    const client = http.createHttp();
    try {
      const res = await client.request(url, options);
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
      hilog.warn(DOMAIN, TAG, 'httpRequest failed for %{public}s: %{public}s', url, msg);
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

  private readTextFileByUri(uri: string): OpenedLocalFilePayload | null {
    try {
      const file = fs.openSync(uri, fs.OpenMode.READ_ONLY);
      try {
        const st = fs.statSync(file.fd);
        if (st.size > MAX_LOCAL_TEXT_BYTES) {
          hilog.warn(DOMAIN, TAG, 'Selected file exceeds 5MB limit: %{public}d', st.size);
          return null;
        }
        const buf = new ArrayBuffer(st.size);
        const readLen = fs.readSync(file.fd, buf);
        const dec = util.TextDecoder.create('utf-8');
        const content = dec.decodeToString(new Uint8Array(buf, 0, readLen));
        const segments = decodeURIComponent(uri).split('/');
        const name = segments.length > 0 && segments[segments.length - 1]
          ? segments[segments.length - 1]
          : 'script.sql';
        return { name, content, uri };
      } finally {
        fs.closeSync(file);
      }
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'readTextFileByUri failed: %{public}s', String(err));
      return null;
    }
  }

  /** 读取从鸿蒙文件管理器双击 .sql / .md 文件传入的内容 */
  consumePendingOpenFile(): string {
    const uri = HarmonyRuntimeHolder.takePendingFileUri();
    if (!uri) return '';
    const loaded = this.readTextFileByUri(uri);
    return loaded ? JSON.stringify(loaded) : '';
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
      const loaded = this.readTextFileByUri(uris[0]);
      return loaded ? JSON.stringify(loaded) : '';
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'openTextFile failed: %{public}s', String(err));
      return '';
    }
  }

  /** 调用鸿蒙系统原生文件保存对话框导出 CSV / JSON / SQL 文件 */
  async saveFile(filename: string, contentBase64: string, _mimeType: string): Promise<string> {
    const ctx = HarmonyRuntimeHolder.getContext();
    if (!ctx) return '';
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
      const payload: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      let file: fs.File;
      try {
        file = fs.openSync(targetUri, fs.OpenMode.READ_WRITE | fs.OpenMode.TRUNC);
      } catch {
        file = fs.openSync(targetUri, fs.OpenMode.READ_WRITE);
      }
      try {
        fs.writeSync(file.fd, payload);
      } finally {
        fs.closeSync(file);
      }
      return targetUri;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'saveFile failed for %{public}s: %{public}s', filename, String(err));
      return '';
    }
  }

  /** 通过鸿蒙系统浏览器打开外部链接（如在线隐私政策、官网或邮件） */
  async openExternalUrl(url: string): Promise<boolean> {
    const ctx = HarmonyRuntimeHolder.getContext();
    const trimmed = typeof url === 'string' ? url.trim() : '';
    if (!ctx || !trimmed || /[\u0000-\u001f\u007f]/.test(trimmed)) return false;
    if (!/^(?:https?:\/\/|mailto:)\S/i.test(trimmed)) return false;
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
        hilog.warn(DOMAIN, TAG, 'terminateSelf failed: %{public}s', String(err));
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
