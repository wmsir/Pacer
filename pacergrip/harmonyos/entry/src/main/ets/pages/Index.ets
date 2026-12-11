import { common } from '@kit.AbilityKit';
import { PacerWebContainer } from '../components/PacerWebContainer';
import {
  handleBackPress,
  ohosHostState,
  readPrivacyAccepted,
  writePrivacyAccepted
} from '../common/OhosHostState';

const PRIVACY_FULL_TEXT = `Pacer 原生数据库 IDE（鸿蒙版）隐私政策（生效日期：2026 年 12 月 10 日）

一、运营主体
本应用（包名：cn.fwpt.pacer）由包头市青山区精诚科创网络科技工作室（FWPT.CN，主体备案号：陕ICP备2026025219号-1）研发与运营。

二、最小必要原则与纯本地架构
1. 纯本地直连数据库（无云端中转）：您的数据库连接配置、凭据密文、查询历史、本地 SQLite 演示库与 SQL/Markdown 脚本均仅保存在设备应用沙箱目录内。您同意本政策后，仅在您主动测试连接或执行远程 SQL/Redis 查询时，由内置 Rust 原生引擎直接与您指定的目标数据库通信，不经任何第三方中转服务器。
2. 本地文件打开与导出：仅在您主动选择打开或导出 .sql / .md / .dbp / .xlsx / .csv / .json 文件时调用系统 DocumentViewPicker，仅访问您单次授权的文件。
3. 可选版本检查：若您开启版本检测，应用仅发送当前版本号、平台与架构信息，绝不上传数据库连接信息、SQL 语句或任何业务数据。

三、系统权限说明
本应用仅申请基础网络访问权限（ohos.permission.INTERNET 与 ohos.permission.GET_NETWORK_INFO）。不申请通讯录、定位、相机、麦克风、短信、剪贴板后台监听或广告标识符（OAID）等敏感权限。

四、第三方 SDK 声明
本应用未集成任何商业广告 SDK、用户行为追踪 SDK 或大数据画像 SDK，零广告打扰。

五、您的权利与联系方式
您可随时在应用内「帮助 → 隐私政策与鸿蒙合规说明」中复查全文或点击「撤回隐私同意」以清除本地界面缓存并返回本页。联系邮箱：admin@fwpt.cn。`;

const TERMS_FULL_TEXT = `Pacer 原生数据库 IDE 用户服务协议（更新日期：2026 年 12 月 10 日）

1. 软件说明与许可模式
Pacer（包名：cn.fwpt.pacer）是一款原生多引擎数据库 IDE，支持 SQLite、MySQL/MariaDB/TiDB/OceanBase、PostgreSQL/openGauss/KingbaseES、Redis、SQL Server 与 ClickHouse。
本软件遵循 PolyForm Noncommercial License 1.0.0（个人非商业学习与自用免费）；任何企业内部生产或商业使用请向版权方 FWPT.CN（admin@fwpt.cn）获取商业授权。

2. 合规安全使用规范
用户应妥善保管数据库凭据与证书，仅访问拥有合法授权的数据库实例；在生产环境执行 DML/DDL 变更前，请结合内置 SQL AST 静态风险提示进行人工确认。

3. 责任边界与法律适用
因目标数据库故障、网络中断或用户误操作导致的业务损失，运营方在合理范围内提供技术支持但不承担间接损失责任。本协议适用中华人民共和国法律。联系邮箱：admin@fwpt.cn。`;

@Entry
@Component
struct Index {
  @State private privacyAccepted: boolean = false;
  @State private legalTab: 'summary' | 'privacy' | 'terms' = 'summary';
  @State private consentErrorText: string = '';

  private resolveContext(): common.UIAbilityContext | undefined {
    if (ohosHostState.mainContext) {
      return ohosHostState.mainContext;
    }
    const hostCtx = this.getUIContext().getHostContext() as common.UIAbilityContext | undefined;
    if (hostCtx) {
      ohosHostState.mainContext = hostCtx;
    }
    return hostCtx;
  }

  aboutToAppear(): void {
    const ctx: common.UIAbilityContext | undefined = this.resolveContext();
    this.privacyAccepted = readPrivacyAccepted(ctx);
    ohosHostState.privacyChangedCallback = (accepted: boolean) => {
      this.privacyAccepted = accepted;
      if (!accepted) {
        this.legalTab = 'summary';
      }
    };
  }

  aboutToDisappear(): void {
    ohosHostState.privacyChangedCallback = null;
  }

  onBackPress(): boolean {
    if (!this.privacyAccepted) {
      return false;
    }
    return handleBackPress();
  }

  private acceptPrivacy(): void {
    this.consentErrorText = '';
    const ok: boolean = writePrivacyAccepted(this.resolveContext(), true);
    if (!ok) {
      this.consentErrorText = '保存隐私协议确认状态失败，请检查设备存储空间后重试。';
      return;
    }
    this.privacyAccepted = true;
  }

  private declinePrivacy(): void {
    const ctx: common.UIAbilityContext | undefined = this.resolveContext();
    if (ctx) {
      ctx.terminateSelf().catch(() => {});
    }
  }

  @Builder
  private PrivacyConsentGate() {
    Column() {
      Column({ space: 14 }) {
        Row({ space: 12 }) {
          Stack() {
            Text('P')
              .fontSize(22)
              .fontWeight(FontWeight.Bold)
              .fontColor('#FFFFFF')
          }
          .width(42)
          .height(42)
          .borderRadius(10)
          .linearGradient({
            angle: 135,
            colors: [['#3574F0', 0.0], ['#6D28D9', 1.0]]
          })

          Column({ space: 2 }) {
            Text('欢迎使用 Pacer 数据库 IDE')
              .fontSize(18)
              .fontWeight(FontWeight.Bold)
              .fontColor('#DFE1E5')
            Text('鸿蒙原生多引擎数据库工作台 · PC / 平板 / 手机全端适配')
              .fontSize(12)
              .fontColor('#868A91')
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)
        }
        .width('100%')

        Row({ space: 8 }) {
          Button('隐私摘要')
            .type(ButtonType.Normal)
            .fontSize(12.5)
            .height(32)
            .borderRadius(7)
            .backgroundColor(this.legalTab === 'summary' ? '#3574F0' : '#31343A')
            .fontColor('#FFFFFF')
            .onClick(() => {
              this.legalTab = 'summary';
            })

          Button('《隐私政策》')
            .type(ButtonType.Normal)
            .fontSize(12.5)
            .height(32)
            .borderRadius(7)
            .backgroundColor(this.legalTab === 'privacy' ? '#3574F0' : '#31343A')
            .fontColor('#FFFFFF')
            .onClick(() => {
              this.legalTab = 'privacy';
            })

          Button('《用户协议》')
            .type(ButtonType.Normal)
            .fontSize(12.5)
            .height(32)
            .borderRadius(7)
            .backgroundColor(this.legalTab === 'terms' ? '#3574F0' : '#31343A')
            .fontColor('#FFFFFF')
            .onClick(() => {
              this.legalTab = 'terms';
            })
        }
        .width('100%')

        Scroll() {
          Column({ space: 10 }) {
            if (this.legalTab === 'summary') {
              Text('在开始使用前，请仔细阅读并充分理解《隐私政策》与《用户协议》。您点击「同意并继续」之前，本应用不会初始化任何网络组件，也不会收集任何个人信息。')
                .fontSize(13)
                .lineHeight(21)
                .fontColor('#DFE1E5')

              Text('1. 原生 Rust 多库直连：支持 SQLite（内置离线演示库）、MySQL / TiDB / MariaDB / OceanBase、PostgreSQL / openGauss / KingbaseES、Redis、SQL Server 与 ClickHouse，所有连接凭据仅加密存储在本地沙箱。')
                .fontSize(12.5)
                .lineHeight(20)
                .fontColor('#AEB3BD')

              Text('2. 最小必要权限：仅申请网络访问权限（INTERNET / GET_NETWORK_INFO），不申请定位、通讯录、相机、麦克风或广告标识符（OAID）。')
                .fontSize(12.5)
                .lineHeight(20)
                .fontColor('#AEB3BD')

              Text('3. 随时可撤回同意：您可随时在「帮助 → 隐私政策与鸿蒙合规说明」中再次查阅全文或一键撤回同意。')
                .fontSize(12.5)
                .lineHeight(20)
                .fontColor('#AEB3BD')
            } else if (this.legalTab === 'privacy') {
              Text(PRIVACY_FULL_TEXT)
                .fontSize(12.5)
                .lineHeight(21)
                .fontColor('#DFE1E5')
            } else {
              Text(TERMS_FULL_TEXT)
                .fontSize(12.5)
                .lineHeight(21)
                .fontColor('#DFE1E5')
            }
          }
          .alignItems(HorizontalAlign.Start)
          .width('100%')
          .padding(14)
        }
        .width('100%')
        .constraintSize({ minHeight: 180, maxHeight: 280 })
        .backgroundColor('#1E1F22')
        .borderRadius(10)
        .border({ width: 1, color: '#393B40' })

        if (this.consentErrorText.length > 0) {
          Text(this.consentErrorText)
            .fontSize(12)
            .fontColor('#F75464')
            .width('100%')
        }

        Row({ space: 12 }) {
          Button('暂不同意并退出')
            .type(ButtonType.Normal)
            .layoutWeight(1)
            .height(40)
            .borderRadius(8)
            .backgroundColor('#31343A')
            .fontColor('#DFE1E5')
            .fontSize(13.5)
            .onClick(() => {
              this.declinePrivacy();
            })

          Button('同意并继续')
            .type(ButtonType.Normal)
            .layoutWeight(1)
            .height(40)
            .borderRadius(8)
            .backgroundColor('#3574F0')
            .fontColor('#FFFFFF')
            .fontSize(13.5)
            .fontWeight(FontWeight.Medium)
            .onClick(() => {
              this.acceptPrivacy();
            })
        }
        .width('100%')

        Text('运营主体：FWPT.CN · 陕ICP备2026025219号-1 · admin@fwpt.cn')
          .fontSize(11)
          .fontColor('#6F737A')
      }
      .width('92%')
      .constraintSize({ maxWidth: 640 })
      .padding(22)
      .backgroundColor('#2B2D30')
      .borderRadius(14)
      .border({ width: 1, color: '#393B40' })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Center)
    .padding(12)
    .backgroundColor('#1E1F22')
  }

  build() {
    Column() {
      if (!this.privacyAccepted) {
        this.PrivacyConsentGate();
      } else {
        PacerWebContainer()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor('#1E1F22')
  }
}
