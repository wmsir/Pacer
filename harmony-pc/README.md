# 稳骥 PacerSQL · 华为鸿蒙 PC 原生客户端（HarmonyOS 5+ / `2in1`）

本目录为 **稳骥 PacerSQL**（包名：`cn.fwpt.pacer`）的华为鸿蒙电脑（HarmonyOS 5+ / API 12+ Stage Model `2in1`）原生客户端工程，基于 **ArkTS + ArkWeb + `@kit.NetworkKit` + `@kit.CoreFileKit`** 构建，完整满足华为应用市场 AppGallery Connect（AGC）上架合规与安全规范。

## 已内置的鸿蒙 PC 原生能力与合规特性

1. **严格隐私合规闸门（同意前零联网）**
   - 首次启动在 ArkTS 原生层弹出《隐私政策》与《用户协议》明示确认页（内置完整条款全文，无需联网即可阅读），提供对等的「暂不同意并退出」与「同意并继续」按钮。
   - 用户明确同意前，不挂载 WebView 且原生网络桥接拒绝所有外网请求；同意后可随时在应用内「隐私政策与关于」中复查条款或**撤回隐私同意**。
2. **双模式开箱即用（免登录本地 SQL 工作台 + 企业联机治理）**
   - **本地 SQL 离线工作台（免登录可用）**：内置 DataGrip 风格 `INSERT` 字段名内联提示、双击字段速查浮窗、AST 静态风险预检、SQL 规范化对比，以及通过鸿蒙原生 `DocumentViewPicker` 打开/保存 `.sql` 文件（支持从文件管理器双击 `.sql` 直接唤起）。
   - **企业联机治理模式**：默认连接官方 HTTPS 加密节点 `https://fwpt.cn`（支持自定义企业内网私有部署服务端地址），通过 `@kit.NetworkKit` 原生网络通道免 CORS 通信，支持工单提单、BPMN 2.0 多级审批、只读数据查询与原生文件保存导出 CSV/JSON。
3. **鸿蒙电脑桌面窗口与最小权限规范**
   - `deviceTypes: ["2in1"]`，支持自由窗口、分屏与全屏（`supportWindowMode: ["fullscreen", "split", "floating"]`），默认启动尺寸 `1360 × 860`，最小尺寸 `1024 × 680`。
   - 严格遵循最小必要权限原则，仅申请 `ohos.permission.INTERNET`，不申请任何受限 ACL 权限或敏感个人权限，无第三方广告与统计 SDK，无站外 APK 下载导流。

## 命令行一键编译与打包 `.hap` / `.app`

```powershell
# 1. 编译前端鸿蒙产物并自动构建 Release .hap 与 .app（支持自动签名）
python C:\project\fwpt\scripts\build_pacer_harmony_app.py --tools-dir C:\harmony-tools --allow-unsigned

# 2. （首次上架前）生成 ECDSA secp256r1 正式发布私钥库 (.p12) 与证书请求 (.csr)
python C:\project\fwpt\scripts\build_pacer_harmony_app.py --tools-dir C:\harmony-tools --init-keystore
```

## 华为 AGC 上架与工信部备案资料

完整逐项填写指南（应用基础信息、介绍文案、权限声明、隐私政策全文、审核备注、证书指纹与备案表单）请见：
- [`../docs/HARMONYOS_PC_PUBLISHING_GUIDE.md`](../docs/HARMONYOS_PC_PUBLISHING_GUIDE.md)
