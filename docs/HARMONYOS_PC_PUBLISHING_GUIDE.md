# 稳骥 PacerSQL · 华为鸿蒙电脑（HarmonyOS PC / `2in1`）应用市场上架与备案填写指南

> 本文档面向 **华为 AppGallery Connect（AGC）** 鸿蒙电脑应用发布与 **工信部鸿蒙 APP 备案**，提供所有表单字段的**标准可直接复制填写内容**、合规自检清单与一键编译签名命令。
>
> - **工程目录**：`pacer/harmony-pc/`
> - **构建脚本**：`scripts/build_pacer_harmony_app.py`
> - **当前编译版本**：`v1.0.0`（`versionCode: 1000000`，`compatibleSdkVersion: 5.0.0(12)`）
> - **华为 `CodeLinter` 静态检查**：`No defects found in your code.`（0 Errors / 0 Warnings / 0 Suggestions）
> - **自动化安全与 E2E 校验**：严格 CSP（零 `'unsafe-inline'` 脚本）+ Playwright 鸿蒙桥接 E2E（0 控制台错误 / 0 CSP 违规）+ Spring Boot 19 项单测 + Rust 105 项单测与零警告 Clippy 全部通过

---

## 一、AGC「新建应用」基础信息（逐项复制）

| AGC 表单字段 | 推荐填写内容 | 说明 / 核对要点 |
|---|---|---|
| **应用平台 / 类型** | `HarmonyOS应用` | 选择纯血鸿蒙应用（非 Android APK） |
| **支持设备** | `PC/2in1` | 与 `harmony-pc/entry/src/main/module.json5` 中 `"deviceTypes": ["2in1"]` 严格一致 |
| **应用名称** | `稳骥 PacerSQL` | 与 `AppScope/resources/base/element/string.json` 中 `app_name` 严格一致 |
| **应用包名（Bundle Name）** | `cn.fwpt.pacer` | 与 `AppScope/app.json5`、`tauri.conf.json`、`build.gradle` 保持全端统一 |
| **应用分类** | `应用` → 一级：`实用工具`（或 `商务`）→ 二级：`效率` / `办公` | 若列表含「开发工具」可优先选「开发工具」，否则选「实用工具 → 效率」 |
| **默认语言** | `简体中文` | 中文界面为主 |
| **所属项目** | `PacerSQL`（或现有 `FWPT` 项目） | 建议归入同一开发者项目便于管理 |
| **Profile 名称** | `pacer_release`（类型：`发布`） | **不勾选任何受限 ACL 权限**（本应用仅使用基础 `INTERNET` 权限） |

---

## 二、AGC「应用信息」展示文案与链接（直接复制）

### 1. 网址与联系方式

| 表单字段 | 直接复制填写 |
|---|---|
| **官方网站** | `https://fwpt.cn/pacer/` |
| **隐私政策网址** | `https://fwpt.cn/privacy` |
| **用户协议 / 服务条款网址** | `https://fwpt.cn/terms` |
| **客服 / 技术支持邮箱** | `admin@fwpt.cn` |
| **开发者 / 运营主体** | `包头市青山区精诚科创网络科技工作室` |
| **ICP 主体备案号** | `陕ICP备2026025219号` |

### 2. 一句话简介（≤ 80 字）

```text
企业级数据库协同治理与智能 SQL 工作台，支持 INSERT 字段内联提示、风险预检与多级工单审批。
```

### 3. 应用详细介绍（无夸大违禁词、无站外导流，可直接复制）

```text
稳骥 PacerSQL 是一款专为华为鸿蒙电脑（HarmonyOS PC / 2in1）打造的数据库协同治理与智能 SQL 编辑工作台，兼顾“免登录本地离线 SQL 审查”与“企业级数据库变更工单闭环”两大核心场景，零广告、无第三方追踪 SDK。

【核心功能亮点】
1. 本地 SQL 智能工作台（免登录离线可用）
- 内置专业代码编辑器，支持 MySQL、PostgreSQL、TiDB、达梦 DM8、Oracle 等多数据库方言语法高亮；
- 独创类 DataGrip 的 INSERT 字段名内联提示：自动在 VALUES 每个值前方展示对应字段名徽标，支持列与值联动高亮，双击任意值或字段即可弹出完整字段映射浮窗，大幅降低宽表插入与核对出错率；
- 内置词法级 SQL 静态风险分析器：自动识别 DROP、TRUNCATE、缺失 WHERE 条件的 UPDATE/DELETE 等高危操作并给出修改建议；
- 支持 SQL 关键字与排版规范化对比（Diff），支持通过鸿蒙系统原生文件选择器打开与保存本地 .sql 脚本，并支持在文件管理器中直接关联打开 .sql 文件。

2. 企业级数据库变更治理与工单审批（联机模式）
- 支持连接官方加密服务节点（https://fwpt.cn）或企业私有部署的 Pacer 服务端；
- 覆盖 SQL 变更工单提交、AST 语法树审查、事务级 Dry-Run 影响行数模拟回滚校验、BPMN 2.0 可视化多级审批（开发组长初审 / DBA 安全复审）与定时窗口发布；
- 独立只读数据查询工作台：提供库表结构树、列注释悬浮提示、查询历史、动态数据脱敏，并支持调用鸿蒙原生文件对话框导出 CSV / JSON 数据。

3. 原生适配鸿蒙 PC 与隐私安全保障
- 原生支持自由窗口、分屏与全屏多窗口布局，适配桌面键鼠高频快捷键；
- 严格遵循最小必要权限原则，仅在联机使用时申请网络访问权限，不采集无关设备信息；所有联机通信均采用 HTTPS 加密传输，本地退出登录自动清理缓存。
```

### 4. 新版本更新说明（首发 `v1.0.0`）

```text
稳骥 PacerSQL 鸿蒙电脑（HarmonyOS PC / 2in1）v1.0.0 首发上线：
1. 新增免登录「本地 SQL 智能工作台」，支持 DataGrip 风格 INSERT 字段名内联提示、双击字段映射浮窗与语句级 SQL 风险预检；
2. 支持鸿蒙系统原生文件选择器打开与保存 .sql 脚本及 CSV / JSON 查询结果，并支持 .sql 文件关联打开；
3. 支持连接官方云节点或企业私有部署 Pacer 服务端，提供 SQL 变更工单、BPMN 多级审批与受控只读数据查询；
4. 全栈安全与隐私合规加固：启动隐私同意闸门（同意前零联网）、零第三方广告 SDK、自由窗口/分屏原生适配。
```

### 5. 搜索关键词 / 应用标签（参考填写）

```text
数据库,SQL编辑器,SQL审核,DBA工具,工单审批,数据治理,信创数据库,查询工作台
```

---

## 三、视觉素材清单与截图规范

### 1. 应用图标（已按华为 AGC 规范生成直角纯底色 PNG，无透明边、无预裁圆角）

| 文件名 | 尺寸 | 仓库路径 / 本地资产路径 | 用途 |
|---|---|---|---|
| `pacer_icon_1024x1024.png` | `1024 × 1024`（RGB PNG） | `pacer/harmony-pc/store-assets/pacer_icon_1024x1024.png` | **AGC 应用市场推荐上传图标** |
| `pacer_icon_216x216.png` | `216 × 216`（RGB PNG） | `pacer/harmony-pc/store-assets/pacer_icon_216x216.png` | AGC 216 规格备用图标 |
| `foreground.png` + `background.png` | `1024 × 1024` | `pacer/harmony-pc/AppScope/resources/base/media/` | 鸿蒙桌面分层图标（已编译入包） |
| `start_icon.png` | `256 × 256` | `pacer/harmony-pc/entry/src/main/resources/base/media/` | 鸿蒙冷启动图标（通过 `CodeLinter` 性能规范） |

### 2. PC / `2in1` 商店截图（已生成 4 张标准 `1920 × 1080` 高清横屏 PNG，可直接上传）

存放目录：`pacer/harmony-pc/store-assets/pc/`（同步复制于本机 `C:\project\fwpt\secrets\harmony\pacer\store-assets\pc\`）：

| 文件名 | 分辨率 | 展示画面与卖点 |
|---|---|---|
| `pc_01_local_insert_hints.png` | `1920 × 1080` | **本地 SQL 智能工作台**：DataGrip 风格 `INSERT` 字段名内联提示、列/值联动高亮与底部字段映射状态栏 |
| `pc_02_sql_risk_audit.png` | `1920 × 1080` | **多标签 SQL 风险预检与一键修复**：无 `WHERE` 更新 / `TRUNCATE` 高危阻断标红、交互式定位与一键采纳建议 |
| `pc_03_login_harmony_pc.png` | `1920 × 1080` | **稳骥 PacerSQL 鸿蒙 PC 登录与节点配置**：纯净桌面登录界面、企业私有节点切换与免登录本地工作台入口 |
| `pc_04_privacy_compliance.png` | `1920 × 1080` | **隐私政策与系统权限透明清单**：内置完整《隐私政策》《用户协议》、`INTERNET` 权限说明与撤回同意/账号注销指引 |

---

## 四、版本信息、付费广告、年龄分级与隐私合规表单

### 1. 版本基础属性

| 表单字段 | 填写内容 |
|---|---|
| **版本号 / VersionCode** | `1.0.0` / `1000000` |
| **收费模式** | `免费`（不含应用内购买 IAP） |
| **是否包含广告** | `否`（无开屏广告、无横幅/插屏/信息流广告） |
| **发布国家/地区** | `中国大陆` |
| **是否需要登录使用** | **否（部分功能需登录）** — 请在审核备注中注明「本地 SQL 智能工作台免登录即可完整使用；联机审批与数据查询需登录」 |

### 2. 内容分级 / 年龄分级问卷逐项勾选

| 问卷项目 | 勾选选项 |
|---|---|
| 暴力 / 血腥 / 恐怖内容 | 无 |
| 色情 / 裸露 / 成人内容 | 无 |
| 赌博 / 博彩 / 模拟赌博 | 无 |
| 烟草 / 酒精 / 违禁药物 | 无 |
| 粗俗语言 / 仇恨言论 | 无 |
| 用户自由社交聊天 / 陌生人交友 / 直播 | 无 |
| 支付 / 充值 / 抽奖开箱 | 无 |
| **建议分级结果** | **`3+`（或按系统自动评定为 `3+` / `全年龄`）** |

### 3. 系统权限申请声明（`module.json5` 严格最小化）

| 权限名称 | 是否受限 ACL | 申请原因与使用场景说明（直接复制到 AGC 权限说明栏） |
|---|---|---|
| `ohos.permission.INTERNET` | 否（普通权限） | 仅在用户阅读并同意《隐私政策》后，主动连接官方服务节点（`https://fwpt.cn`）或企业私有部署的 Pacer 服务端进行账号登录、SQL 工单提交审批、只读数据查询时用于加密网络通信；本地离线 SQL 工作台无需联网即可运行。 |

> **确认不申请的敏感权限**：通讯录、短信、通话记录、位置信息、麦克风、摄像头、剪贴板后台读取、媒体库全盘扫描、广告标识符（OAID）。

### 4. 隐私标签（收集的个人信息清单）与第三方 SDK 声明

| 分类 | 信息项 | 收集场景与目的 | 是否强制 |
|---|---|---|---|
| **账号信息** | 用户名、真实姓名、电子邮箱、选填手机号及业务资源组 | 仅在用户主动注册或登录联机治理平台时，用于身份鉴权、角色权限匹配与审批通知（个人中心可选维护的企业协同账号信息由用户自愿填写） | 仅联机模式需要（离线本地工作台不收集） |
| **安全与审计日志** | 操作时间、请求 IP、工单审批记录 | 仅在联机提交/审批数据库工单时，用于满足企业级数据库变更审计与安全回溯要求 | 仅联机模式需要 |
| **第三方 SDK 清单** | **无** | 本应用未集成任何第三方广告 SDK、统计分析 SDK、推送 SDK 或社交登录 SDK | — |

### 5. 华为 HarmonyOS PC 上架 12 项合规红线自检（已全部在代码层落实）

| 序号 | 华为 AGC 审核核查项 | 本工程落实位置与验证结果 | 状态 |
|---|---|---|---|
| 1 | 首次启动明示弹出《隐私政策》与《用户协议》，无默认勾选 | `harmony-pc/entry/src/main/ets/pages/Index.ets` 原生 `PrivacyConsentGate` | ✅ 已落实 |
| 2 | 弹窗提供对等的「同意并继续」与「暂不同意并退出」（拒绝优雅退出） | `Index.ets` 双等宽按钮，`declinePrivacy()` 调用 `terminateSelf()` | ✅ 已落实 |
| 3 | 用户点击同意前**严格零联网、零个人信息采集** | 未同意时不挂载 `<Web>` 且 `HarmonyBridge.httpRequest()` / `probeServerHealth()` 硬拦截，不向 JS 暴露 `writePrivacyAccepted` | ✅ 已落实 |
| 4 | 隐私政策与用户协议可离线在应用内随时复查 | `Index.ets` + `HarmonyComplianceDialog.vue` 均内置完整条款全文 | ✅ 已落实 |
| 5 | 支持用户随时**撤回隐私政策同意** | `HarmonyComplianceDialog.vue`「关于与账号注销」页提供「撤回同意」按钮，彻底清空本地会话、本地工作台缓存、WebView Cookie/Storage 与节点配置并退回原生确认页 | ✅ 已落实 |
| 6 | 明确提供**应用内自助账号注销**与 15 个工作日响应承诺 | 登录后「个人中心 → 账号安全与注销」支持自助提交注销（`POST /v1/user/delete-account`），并同步保留邮箱 `admin@fwpt.cn` 人工注销渠道 | ✅ 已落实 |
| 7 | 不得含站外 APK / 第三方平台安装包下载导流 | `vite.config.ts` 在 `harmony` 构建期直接物理剥离 `#pacerGlobalAssistant` 源码，产包与 `.hap` 归档静态检索零 `.apk` 残留 | ✅ 已落实 |
| 8 | 仅申请最小必要权限，无冗余权限与受限 ACL | `module.json5` 仅声明 `ohos.permission.INTERNET` | ✅ 已落实 |
| 9 | 禁止明文 HTTP 公网通信、SSRF 与 WebView 调试/XSS 残留 | `setWebDebuggingAccess(false)`、严格无 `'unsafe-inline'` `script-src 'self' blob:` CSP、`onlineImageAccess(false)`/`fileAccess(false)`、原生请求同源锁绑定 `readServerUrl()`、公网强制 HTTPS | ✅ 已落实 |
| 10 | 鸿蒙 PC（`2in1`）自由窗口/分屏/全屏与 HiDPI 尺寸适配 | `deviceTypes: ["2in1"]`、`supportWindowMode` 三模式、按 `densityPixels` 自适应缩放初始窗口（最小 `1024×680`） | ✅ 已落实 |
| 11 | 本地文件导入导出使用系统原生 Picker（无越权全盘访问） | `@kit.CoreFileKit` `DocumentViewPicker` 单次授权打开/保存，拒绝访问应用沙箱目录并限制单文件体积上限 | ✅ 已落实 |
| 12 | 华为官方 `CodeLinter` 静态规范与自动化 E2E 校验通过 | `codelinter` 实测 `No defects found in your code.`（0 缺陷），严格 CSP + Playwright E2E 全部通过 | ✅ 已通过 |

---

## 五、AGC「给审核人员的备注」填写模板（直接复制）

> 提交审核前，如需审核员同步测试联机审批/查询功能，请将下方 `<审核专用测试账号>` 与 `<审核专用密码>` 替换为后台创建的正式演示账号（审核通过后可禁用或改密）。

```text
尊敬的华为应用市场审核老师，您好！

「稳骥 PacerSQL」鸿蒙电脑客户端同时支持【免登录离线本地工作台】与【企业联机数据库治理】两种使用模式，方便您快速体验与核验：

1. 首次启动隐私合规验证：
- 打开应用将首先展示《隐私政策》与《用户协议》明示确认页（支持直接查阅完整全文）；点击「暂不同意并退出」将优雅退出应用，同意前不发起任何联网请求。
- 进入应用后，可随时点击右上角「隐私政策与关于」或个人下拉菜单再次查阅条款、查看账号注销指引，或点击「撤回同意」测试撤回流程。

2. 免登录核心功能体验（推荐优先体验）：
- 点击登录页右上角【本地 SQL 工作台（免登录）】，无需账号即可直接使用：
  * 预置多条真实 SQL 示例，包含 DataGrip 风格 INSERT 字段名内联提示（每个值前自动显示对应字段名）；
  * 双击 INSERT 语句中的任意值或字段名，可弹出对应关系速查浮窗；
  * 支持实时 SQL 语句级高危风险分析、一键规范化 Diff 对比、切换数据库方言，以及通过系统文件选择器打开/保存本地 .sql 脚本。

3. 联机治理模式体验（可选）：
- 默认连接官方 HTTPS 加密服务节点：https://fwpt.cn（点击右上角「节点：fwpt.cn」可切换为企业私有部署地址）。
- 审核体验账号：<请填写审核专用测试用户名>
- 审核体验密码：<请填写审核专用测试密码>
- 登录后可体验：数据库变更工单提交、AST/Dry-Run 风险校验、只读数据查询工作台与原生 CSV/JSON 导出。

如有任何审核疑问，欢迎随时联系：admin@fwpt.cn，感谢您的审核与支持！
```

---

## 六、签名证书、打包产物与工信部鸿蒙 APP 备案指南

### 1. 本次已编译完成的 Release 产物（Monaco 瘦身与二轮安全加固版，已通过归档与 E2E 校验）

| 产物文件 | 大小 | SHA-256 校验和 | 说明 |
|---|---|---|---|
| `C:\project\fwpt\secrets\harmony\pacer\release\PacerSQL-v1.0.0-harmony-pc-unsigned.app` | `3,129,634 bytes`（2.98 MB，瘦身 -48.0%） | `b15a92f466aa6d87459c58888e5f57e8e430ee115e2f28bc0aa6dbf260bf4b97` | 鸿蒙正式上架包结构（签名后上传 AGC） |
| `C:\project\fwpt\secrets\harmony\pacer\release\PacerSQL-v1.0.0-harmony-pc-unsigned.hap` | `9,013,794 bytes`（8.60 MB，瘦身 -54.4%） | `1e2dd6879b9e1d69ae324df4c5e123edc364fbbd54672fa46063427149d22c6f` | 鸿蒙 PC 真机/模拟器安装测试包 |

### 2. 完成正式签名的两步操作（推荐复用同一开发者发布证书）

华为开发者账号最多可创建 2 个正式发布证书，**强烈推荐方案 A（复用现有发布证书）**，无需重新生成密钥库：

- **方案 A（推荐，30 秒完成）**：
  1. 登录华为 AppGallery Connect →「证书、APP ID 和 Profile」→ 创建应用 `cn.fwpt.pacer` 后，在「Profile」中点击「添加」：
     - Profile 名称：`pacer_release`
     - 类型：`发布`
     - 选择应用：`稳骥 PacerSQL (cn.fwpt.pacer)`
     - 选择证书：勾选账号下已有的正式发布证书（如 `XyNote` 对应的发布证书）
     - 受限权限 ACL：**全部不勾选**
  2. 下载生成的 `pacer_releaseRelease.p7b` 放入本机目录 `C:\project\fwpt\secrets\harmony\pacer\`。
  3. 执行一键编译与正式签名脚本（自动识别并复用上级目录 `secrets\harmony\` 中的 `.p12` 与 `.cer`）：
     ```powershell
     python C:\project\fwpt\scripts\build_pacer_harmony_app.py --tools-dir C:\harmony-tools
     ```
  4. 脚本将在 `C:\project\fwpt\secrets\harmony\pacer\release\` 自动签出：
     - `PacerSQL-v1.0.0-harmony-pc-signed.app`（**直接上传至华为 AGC**）
     - `PacerSQL-v1.0.0-harmony-pc-signed.hap`（**直接装入鸿蒙 PC 实测**）

- **方案 B（需要为 Pacer 申请独立发布证书时）**：
  1. 先生成独立 ECDSA `secp256r1` 密钥库与 CSR：
     ```powershell
     python C:\project\fwpt\scripts\build_pacer_harmony_app.py --tools-dir C:\harmony-tools --init-keystore
     ```
  2. 将生成的 `C:\project\fwpt\secrets\harmony\pacer\pacer_release.csr` 上传至华为 AGC 申请 `.cer` 和 `.p7b` 并下载放入同目录。
  3. 再次运行 `python C:\project\fwpt\scripts\build_pacer_harmony_app.py --tools-dir C:\harmony-tools` 即可签出正式包。

### 3. 工信部鸿蒙 APP 备案填写对照

> 注意：鸿蒙平台（`HarmonyOS`）与 Android 平台包名须分别完成 APP 备案；备案通过后，在华为 AGC 填写备案号即可提交上架审核。

| 工信部 APP 备案字段 | 填写值 | 说明 |
|---|---|---|
| **主体备案号** | `陕ICP备2026025219号` | 在现有网站主体下新增 APP 备案 |
| **操作系统平台** | `HarmonyOS`（鸿蒙） | 勾选鸿蒙平台 |
| **具体使用的域名** | `fwpt.cn` | 在已有备案域名下拉选择 |
| **鸿蒙平台软件包名称** | `cn.fwpt.pacer` | 填工程 `bundleName`，不要填中文名 |
| **公钥（130 位十六进制）** | *见本机 `secrets\harmony\pacer\store-assets\鸿蒙上架与备案资料汇总.md`* | 若采用方案 A 复用同一发布证书，与现有 `XyNote.cer` 叶子证书公钥完全一致 |
| **证书 MD5 / SHA-256 指纹** | *同上（或用下述命令从新 `.cer` 提取）* | 32 位无冒号 MD5 用于备案；冒号分隔 SHA-256 用于 AGC 公钥指纹 |

如采用方案 B 签发了全新 `.cer`，可用如下单行命令提取第 3 段叶子证书公钥、MD5 与 SHA-256 指纹：
```powershell
python -c "import re,ssl,hashlib,subprocess; txt=open(r'C:\project\fwpt\secrets\harmony\pacer\Pacer.cer').read(); pems=re.findall(r'-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----',txt,re.S); der=ssl.PEM_cert_to_DER_cert(pems[-1]); print('MD5:', hashlib.md5(der).hexdigest()); print('SHA256:', ':'.join(f'{b:02X}' for b in hashlib.sha256(der).digest()))"
```

### 4. 资质与上线前核查清单

- [ ] **工信部 APP 备案**：确认 `cn.fwpt.pacer`（HarmonyOS 平台）备案审核通过并同步至 AGC。
- [ ] **电子版权认证 / 软著**：如上架分类触发版权证明要求，可准备软件著作权登记证书或华为生态电子版权证书（主体需与开发者账号一致）。
- [ ] **审核测试账号**：在 `https://fwpt.cn/pacer/` 后台创建一个专用演示账号填入 AGC 审核备注（非管理员生产高危权限，具备基础工单与只读查询演示权限即可）。
- [x] **PC 16:9 截图**：已生成 4 张标准 `1920×1080` 高清横屏截图（`pacer/harmony-pc/store-assets/pc/`），可直接上传至 AGC「PC/2in1 截图」栏。
- [x] **在线隐私政策核对**：已在 `https://fwpt.cn/privacy`（`index/privacy.html`）增设 `稳骥 PacerSQL (cn.fwpt.pacer)` 专项隐私与权限合规章节。
- [ ] **正式签名上传**：放入 `.p7b` 运行一键打包脚本，上传 `PacerSQL-v1.0.0-harmony-pc-signed.app` 并提交审核。
