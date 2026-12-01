import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { webview } from '@kit.ArkWeb';
import { HarmonyBridge, HarmonyRuntimeHolder } from '../bridge/HarmonyBridge';

const DOMAIN = 0x0000;
const TAG = 'PacerWeb';
const APP_ORIGIN = 'https://app.pacer.local';
const APP_ENTRY_URL = `${APP_ORIGIN}/index.html`;
const MAX_RENDER_RETRIES = 3;
const RENDER_RETRY_WINDOW_MS = 30000;

const APP_CSP_HEADER =
  "default-src 'self' https://app.pacer.local; " +
  "script-src 'self' blob:; " +
  "worker-src 'self' blob:; " +
  "style-src 'self' 'unsafe-inline'; " +
  "img-src 'self' data: blob:; " +
  "font-src 'self' data:; " +
  "connect-src 'self' https://app.pacer.local; " +
  "frame-ancestors 'none'; " +
  "object-src 'none'; " +
  "base-uri 'self'";

const PRIVACY_FULL_TEXT = `稳骥 PacerSQL 鸿蒙 PC 版隐私政策（生效日期：2026 年 12 月 1 日）

一、运营主体
本应用（包名：cn.fwpt.pacer）由包头市青山区精诚科创网络科技工作室（统一社会信用代码：92150204MA7N301753，主体备案号：陕ICP备2026025219号）开发与运营。

二、信息收集与使用（最小必要原则）
1. 本地离线 SQL 工作台（零个人信息收集）：您无需注册或登录即可使用 SQL 编辑器、DataGrip 风格 INSERT 字段内联提示、AST 静态风险预检与本地 .sql 文件编辑，所有计算均在鸿蒙电脑本地完成，绝不上传您的 SQL 文本。
2. 企业联机治理模式（您主动登录后生效）：当您主动连接官方云节点（https://fwpt.cn）或企业自建 Pacer 服务端并注册/登录账号时，为完成身份鉴权、角色路由、工单审批流转与安全审计，服务端仅收集您主动提交的账号资料（用户名、真实姓名、电子邮箱、选填手机号及所属业务资源组）及必要操作日志（时间、请求 IP、审批记录）；个人中心可选维护的企业协同账号信息亦由您自愿填写。
3. 本地文件读写：仅在您主动选择打开或导出 .sql / .csv / .json / .xml 文件时调用系统 DocumentViewPicker，仅访问您单次授权的指定文件。

三、系统权限说明
本应用仅申请网络访问权限（ohos.permission.INTERNET），用于您同意本政策并主动使用联机治理功能时与服务端加密通信。本应用不申请通讯录、定位、相机、麦克风、短信、剪贴板后台监听或广告标识符（OAID）等敏感权限。

四、第三方 SDK 声明
本应用未集成任何第三方商业广告 SDK、用户行为统计追踪 SDK 或大数据画像 SDK，零广告打扰。

五、您的权利与联系方式
您可随时在应用内「隐私政策与关于」中再次查阅本政策或点击「撤回同意」（撤回后将清除本地会话、缓存、Cookie 及本地配置并停止联网），亦可在「个人中心」自助注销账号或发送邮件至 admin@fwpt.cn 申请注销与数据删除（15 个工作日内完成处理）。在线隐私政策地址：https://fwpt.cn/privacy`;

const TERMS_FULL_TEXT = `稳骥 PacerSQL 用户服务协议（更新日期：2026 年 12 月 1 日）

1. 服务说明
稳骥 PacerSQL（cn.fwpt.pacer，由包头市青山区精诚科创网络科技工作室开发与运营）为研发人员、DBA 与企业运维团队提供离线 SQL 编辑与风险预检工具，以及联机数据库变更工单、BPMN 多级审批流、只读数据查询和审计闭环服务。

2. 合规使用规范
用户应妥善保管个人登录凭据与访问令牌，不得利用本软件对未经授权的数据库系统实施越权访问、恶意破坏或违规数据导出。在生产环境提交或执行变更前，请结合 AST 预检与 Dry-Run 影响行数校验进行人工核验。

3. 知识产权与责任边界
本软件的全部代码、界面设计与文档归运营主体所有。对于因不可抗力、企业私有网络故障或用户误操作造成的业务影响，运营方在合理范围内提供技术协助但不承担间接损失责任。

4. 法律适用与联系
本协议适用中华人民共和国法律。在线条款地址：https://fwpt.cn/terms，联系邮箱：admin@fwpt.cn。`;

@Entry
@Component
struct Index {
  private controller: webview.WebviewController = new webview.WebviewController();
  private bridge: HarmonyBridge = new HarmonyBridge();
  private readyTimer: number = -1;
  private renderRetryTimestamps: number[] = [];
  @State private privacyAccepted: boolean = false;
  @State private consentErrorText: string = '';
  @State private legalTab: 'summary' | 'privacy' | 'terms' = 'summary';
  @State private pageReady: boolean = false;
  @State private renderCrashed: boolean = false;

  aboutToAppear(): void {
    if (!HarmonyRuntimeHolder.getContext()) {
      const hostCtx = this.getUIContext().getHostContext() as common.UIAbilityContext | undefined;
      if (hostCtx) {
        HarmonyRuntimeHolder.setContext(hostCtx);
      }
    }
    webview.WebviewController.setWebDebuggingAccess(false);
    this.privacyAccepted = this.bridge.readPrivacyAccepted();
    HarmonyRuntimeHolder.setPrivacyChangedCallback((accepted: boolean) => {
      if (!accepted) {
        this.clearWebResidueAndResetController();
        this.privacyAccepted = false;
        this.pageReady = false;
        this.renderCrashed = false;
        this.legalTab = 'summary';
      } else {
        this.privacyAccepted = true;
        this.renderCrashed = false;
        this.armReadyTimer();
      }
    });
    HarmonyRuntimeHolder.setOpenFileCallback(() => {
      if (this.privacyAccepted && this.pageReady && !this.renderCrashed) {
        this.controller
          .runJavaScript("window.dispatchEvent(new CustomEvent('pacer-harmony-open-file'))")
          .catch(() => {});
      }
    });
    if (this.privacyAccepted) {
      this.armReadyTimer();
    }
  }

  aboutToDisappear(): void {
    HarmonyRuntimeHolder.setPrivacyChangedCallback(null);
    HarmonyRuntimeHolder.setOpenFileCallback(null);
    this.clearReadyTimer();
  }

  onBackPress(): boolean {
    if (this.privacyAccepted && !this.renderCrashed) {
      try {
        if (this.controller.accessBackward()) {
          this.controller.backward();
          return true;
        }
      } catch {
        // ignore WebView history check error
      }
    }
    return false;
  }

  private clearWebResidueAndResetController(): void {
    try {
      this.controller.removeCache(true);
    } catch {
      // ignore
    }
    try {
      webview.WebCookieManager.clearAllCookiesSync();
    } catch {
      // ignore
    }
    try {
      webview.WebStorage.deleteAllData();
    } catch {
      // ignore
    }
    this.controller = new webview.WebviewController();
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

  private acceptPrivacy(): void {
    this.consentErrorText = '';
    const saved = this.bridge.writePrivacyAcceptedInternal(true);
    if (!saved) {
      this.consentErrorText = '保存隐私协议确认状态失败，请检查设备存储空间后重试。';
      return;
    }
    this.pageReady = false;
    this.renderCrashed = false;
    this.privacyAccepted = true;
    this.armReadyTimer();
  }

  private declinePrivacy(): void {
    void this.bridge.exitApp();
  }

  private recoverFromCrash(): void {
    this.renderRetryTimestamps = [];
    this.clearWebResidueAndResetController();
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
    let rel = requestUrl.slice(APP_ORIGIN.length);
    const hashIdx = rel.indexOf('#');
    if (hashIdx >= 0) {
      rel = rel.slice(0, hashIdx);
    }
    const queryIdx = rel.indexOf('?');
    if (queryIdx >= 0) {
      rel = rel.slice(0, queryIdx);
    }
    rel = rel.replace(/^\/+/, '');
    try {
      rel = decodeURIComponent(rel);
    } catch {
      // 保留原始路径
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
    const lower = rawPath.toLowerCase();
    if (lower.endsWith('.html') || lower.endsWith('.htm')) return 'text/html';
    if (lower.endsWith('.js') || lower.endsWith('.mjs')) return 'application/javascript';
    if (lower.endsWith('.css')) return 'text/css';
    if (lower.endsWith('.json')) return 'application/json';
    if (lower.endsWith('.svg')) return 'image/svg+xml';
    if (lower.endsWith('.png')) return 'image/png';
    if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
    if (lower.endsWith('.webp')) return 'image/webp';
    if (lower.endsWith('.gif')) return 'image/gif';
    if (lower.endsWith('.ico')) return 'image/x-icon';
    if (lower.endsWith('.woff2')) return 'font/woff2';
    if (lower.endsWith('.woff')) return 'font/woff';
    if (lower.endsWith('.ttf')) return 'font/ttf';
    if (lower.endsWith('.otf')) return 'font/otf';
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
    const response = new WebResourceResponse();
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

  /**
   * 通过虚拟 HTTPS 源托管 rawfile 中的 Vite ES Module 与 Monaco Worker 资源，
   * 并附加严格 CSP / X-Content-Type-Options / X-Frame-Options 安全响应头。
   */
  private serveLocalAsset(rawPath: string): WebResourceResponse {
    if (!rawPath) {
      return this.buildStatusResponse(403, 'Forbidden', 'Forbidden');
    }
    const ctx = HarmonyRuntimeHolder.getContext() ?? (this.getUIContext().getHostContext() as common.UIAbilityContext);
    let effectivePath = rawPath;
    let bytes: Uint8Array;
    try {
      bytes = ctx.resourceManager.getRawFileContentSync(effectivePath);
    } catch {
      const lastSeg = effectivePath.split('/').pop() ?? '';
      if (!lastSeg.includes('.')) {
        effectivePath = 'web/index.html';
        try {
          bytes = ctx.resourceManager.getRawFileContentSync(effectivePath);
        } catch {
          hilog.warn(DOMAIN, TAG, 'SPA fallback index.html missing');
          return this.buildStatusResponse(404, 'Not Found', 'Not Found');
        }
      } else {
        hilog.warn(DOMAIN, TAG, 'Local rawfile not found: %{private}s', rawPath);
        return this.buildStatusResponse(404, 'Not Found', 'Not Found');
      }
    }

    const buffer = new ArrayBuffer(bytes.byteLength);
    new Uint8Array(buffer).set(bytes);
    const mime = this.getMimeType(effectivePath);
    const headers: Array<Header> = [
      { headerKey: 'Access-Control-Allow-Origin', headerValue: APP_ORIGIN },
      { headerKey: 'X-Content-Type-Options', headerValue: 'nosniff' },
      {
        headerKey: 'Cache-Control',
        headerValue: effectivePath.startsWith('web/assets/') ? 'public, max-age=31536000, immutable' : 'no-cache'
      }
    ];
    if (mime === 'text/html') {
      headers.push({ headerKey: 'Content-Security-Policy', headerValue: APP_CSP_HEADER });
      headers.push({ headerKey: 'X-Frame-Options', headerValue: 'DENY' });
    }
    const response = new WebResourceResponse();
    response.setResponseData(buffer);
    response.setResponseMimeType(mime);
    response.setResponseEncoding(this.isTextMime(mime) ? 'utf-8' : '');
    response.setResponseCode(200);
    response.setReasonMessage('OK');
    response.setResponseHeader(headers);
    response.setResponseIsReady(true);
    return response;
  }

  @Builder
  private PrivacyConsentGate() {
    Column() {
      Column({ space: 16 }) {
        Row({ space: 12 }) {
          Stack() {
            Text('骥')
              .fontSize(22)
              .fontWeight(FontWeight.Bold)
              .fontColor('#FFFFFF')
          }
          .width(44)
          .height(44)
          .borderRadius(12)
          .linearGradient({
            angle: 135,
            colors: [['#6D28D9', 0.0], ['#2563EB', 1.0]]
          })

          Column({ space: 2 }) {
            Text('欢迎使用 稳骥 PacerSQL')
              .fontSize(20)
              .fontWeight(FontWeight.Bold)
              .fontColor('#0F172A')
            Text('鸿蒙 PC 企业级数据库协同治理与智能 SQL 工作台')
              .fontSize(13)
              .fontColor('#64748B')
          }
          .alignItems(HorizontalAlign.Start)
        }
        .width('100%')

        Row({ space: 8 }) {
          Button('隐私保护摘要')
            .type(ButtonType.Normal)
            .fontSize(13)
            .height(34)
            .borderRadius(8)
            .backgroundColor(this.legalTab === 'summary' ? '#EEF2FF' : '#F1F5F9')
            .fontColor(this.legalTab === 'summary' ? '#4F46E5' : '#475569')
            .onClick(() => {
              this.legalTab = 'summary';
            })

          Button('《隐私政策》全文')
            .type(ButtonType.Normal)
            .fontSize(13)
            .height(34)
            .borderRadius(8)
            .backgroundColor(this.legalTab === 'privacy' ? '#EEF2FF' : '#F1F5F9')
            .fontColor(this.legalTab === 'privacy' ? '#4F46E5' : '#475569')
            .onClick(() => {
              this.legalTab = 'privacy';
            })

          Button('《用户协议》全文')
            .type(ButtonType.Normal)
            .fontSize(13)
            .height(34)
            .borderRadius(8)
            .backgroundColor(this.legalTab === 'terms' ? '#EEF2FF' : '#F1F5F9')
            .fontColor(this.legalTab === 'terms' ? '#4F46E5' : '#475569')
            .onClick(() => {
              this.legalTab = 'terms';
            })
        }
        .width('100%')

        Scroll() {
          Column({ space: 10 }) {
            if (this.legalTab === 'summary') {
              Text('在您开始使用前，请仔细阅读并充分理解《隐私政策》与《用户协议》。您点击「同意并继续」之前，本应用不会发起任何网络请求，也不会收集任何个人信息。')
                .fontSize(13.5)
                .lineHeight(22)
                .fontColor('#334155')

              Text('1. 最小必要权限：仅申请网络访问权限（ohos.permission.INTERNET），用于您主动登录官方云节点或企业私有 Pacer 服务端时进行加密通信。不申请定位、通讯录、相机、麦克风、剪贴板后台监听或 OAID。')
                .fontSize(13)
                .lineHeight(21)
                .fontColor('#475569')

              Text('2. 免登录离线工作台：支持直接进入「本地 SQL 工作台」，在本地完成 DataGrip 风格 INSERT 字段内联提示、AST 风险预检与 .sql 脚本编辑，零数据上传。')
                .fontSize(13)
                .lineHeight(21)
                .fontColor('#475569')

              Text('3. 零第三方广告与追踪 SDK：无开屏广告、无商业追踪 SDK。您可随时在应用内再次查看政策、一键撤回同意（清除全部本地缓存），或在「个人中心」/联系 admin@fwpt.cn 注销账号。')
                .fontSize(13)
                .lineHeight(21)
                .fontColor('#475569')
            } else if (this.legalTab === 'privacy') {
              Text(PRIVACY_FULL_TEXT)
                .fontSize(13)
                .lineHeight(22)
                .fontColor('#334155')
            } else {
              Text(TERMS_FULL_TEXT)
                .fontSize(13)
                .lineHeight(22)
                .fontColor('#334155')
            }
          }
          .alignItems(HorizontalAlign.Start)
          .width('100%')
          .padding(14)
        }
        .width('100%')
        .height(270)
        .backgroundColor('#F8FAFC')
        .borderRadius(10)
        .border({ width: 1, color: '#E2E8F0' })

        if (this.consentErrorText.length > 0) {
          Text(this.consentErrorText)
            .fontSize(12.5)
            .fontColor('#DC2626')
            .width('100%')
        }

        Row({ space: 12 }) {
          Button('暂不同意并退出')
            .type(ButtonType.Normal)
            .layoutWeight(1)
            .height(42)
            .borderRadius(10)
            .backgroundColor('#F1F5F9')
            .fontColor('#475569')
            .fontSize(14)
            .onClick(() => {
              this.declinePrivacy();
            })

          Button('同意并继续')
            .type(ButtonType.Normal)
            .layoutWeight(1)
            .height(42)
            .borderRadius(10)
            .backgroundColor('#4F46E5')
            .fontColor('#FFFFFF')
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .onClick(() => {
              this.acceptPrivacy();
            })
        }
        .width('100%')

        Text('运营主体：包头市青山区精诚科创网络科技工作室 · 陕ICP备2026025219号 · admin@fwpt.cn')
          .fontSize(11.5)
          .fontColor('#94A3B8')
      }
      .width(660)
      .padding(28)
      .backgroundColor('#FFFFFF')
      .borderRadius(16)
      .border({ width: 1, color: '#E2E8F0' })
      .shadow({ radius: 28, color: '#1A0F172A', offsetX: 0, offsetY: 12 })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .backgroundColor('#F1F5F9')
  }

  @Builder
  private RenderCrashFallback() {
    Column({ space: 14 }) {
      Text('渲染引擎发生异常中断')
        .fontSize(18)
        .fontWeight(FontWeight.Bold)
        .fontColor('#0F172A')
      Text('检测到工作台渲染进程连续异常退出，已暂停自动重载以保护系统资源。')
        .fontSize(13.5)
        .fontColor('#64748B')
      Row({ space: 12 }) {
        Button('清理缓存并重新加载')
          .type(ButtonType.Normal)
          .height(38)
          .borderRadius(8)
          .backgroundColor('#4F46E5')
          .fontColor('#FFFFFF')
          .fontSize(13.5)
          .onClick(() => {
            this.recoverFromCrash();
          })
        Button('退出应用')
          .type(ButtonType.Normal)
          .height(38)
          .borderRadius(8)
          .backgroundColor('#F1F5F9')
          .fontColor('#475569')
          .fontSize(13.5)
          .onClick(() => {
            void this.bridge.exitApp();
          })
      }
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .backgroundColor('#F8FAFC')
  }

  build() {
    if (!this.privacyAccepted) {
      this.PrivacyConsentGate();
    } else if (this.renderCrashed) {
      this.RenderCrashFallback();
    } else {
      Stack() {
        Web({
          src: APP_ENTRY_URL,
          controller: this.controller
        })
          .width('100%')
          .height('100%')
          .backgroundColor('#FFFFFF')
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
          .onInterceptRequest((event) => {
            const requestUrl = event?.request?.getRequestUrl() ?? '';
            const rawPath = this.resolveRawFilePath(requestUrl);
            if (rawPath !== null) {
              return this.serveLocalAsset(rawPath);
            }
            // 所有外部 HTTP/HTTPS 流量必须走经过隐私闸门与同源校验的原生 HarmonyBridge，直接阻断 ArkWeb 旁路直连
            if (/^https?:\/\//i.test(requestUrl)) {
              hilog.warn(DOMAIN, TAG, 'Blocked direct external WebView request');
              return this.buildStatusResponse(403, 'Forbidden', 'Direct external requests are blocked');
            }
            return null;
          })
          .onLoadIntercept((event) => {
            const req = event?.data;
            const url = req?.getRequestUrl() ?? '';
            if (!url) return true;
            if (this.isAppOriginUrl(url) || url === 'about:blank' || url.startsWith('blob:')) {
              return false;
            }
            const isMain = req ? req.isMainFrame() : true;
            if (isMain && /^(?:https?:\/\/|mailto:)/i.test(url)) {
              void this.bridge.openExternalUrl(url);
              return true;
            }
            // 严禁外部子框架与顶层 data:/file: 跳转
            return true;
          })
          .onFirstContentfulPaint(() => {
            this.markPageReady();
          })
          .onPageEnd(() => {
            this.markPageReady();
          })
          .onErrorReceive((event) => {
            const errInfo = event?.error?.getErrorInfo() ?? '';
            hilog.error(DOMAIN, TAG, 'Web error: %{private}s', errInfo);
            this.markPageReady();
          })
          .onHttpErrorReceive((event) => {
            const code = event?.response?.getResponseCode() ?? 0;
            hilog.warn(DOMAIN, TAG, 'Web HTTP %{public}d', code);
          })
          .onConsole((event) => {
            const msg = event?.message;
            if (msg && msg.getMessageLevel() === MessageLevel.Error) {
              hilog.error(DOMAIN, TAG, 'WebConsole error: %{private}s', msg.getMessage());
            }
            return false;
          })
          .onRenderExited((event) => {
            const now = Date.now();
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
            object: this.bridge,
            name: '__PACER_HARMONY__',
            methodList: [
              'getPlatform',
              'getAppVersion',
              'readPrivacyAccepted',
              'revokePrivacyConsent',
              'readServerUrl',
              'writeServerUrl',
              'consumePendingOpenFile'
            ],
            asyncMethodList: [
              'httpRequest',
              'probeServerHealth',
              'saveFile',
              'openTextFile',
              'openExternalUrl',
              'windowAction',
              'exitApp'
            ],
            controller: this.controller
          })

        if (!this.pageReady) {
          Column({ space: 12 }) {
            LoadingProgress()
              .width(36)
              .height(36)
              .color('#4F46E5')
            Text('稳骥 PacerSQL')
              .fontSize(15)
              .fontColor('#64748B')
          }
          .width('100%')
          .height('100%')
          .justifyContent(FlexAlign.Center)
          .alignItems(HorizontalAlign.Center)
          .backgroundColor('#FFFFFF')
        }
      }
      .width('100%')
      .height('100%')
      .backgroundColor('#FFFFFF')
    }
  }
}
