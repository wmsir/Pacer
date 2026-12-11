# Pacer 原生数据库 IDE · HarmonyOS 鸿蒙客户端（PC / 平板 / 手机全端）

本工程为 **Pacer（`pacergrip/`）原生多引擎数据库 IDE** 的 **HarmonyOS 5+ (API 12+ Stage Model)** 鸿蒙客户端，基于 **Rust `napi-ohos` 原生引擎 (`libpacer_ohos.so`) + ArkTS + ArkWeb + Vue 3 + CodeMirror 6** 构建，统一覆盖 **鸿蒙电脑（`2in1`）、鸿蒙平板（`tablet`）与鸿蒙手机（`default`）** 三种形态。

## 核心架构与特性

1. **纯血 Rust N-API 原生数据库内核 (`crates/pacer-ohos` → `libpacer_ohos.so`)**
   - 复用 `crates/pacer-runtime`、`pacer-drivers`（纯 Rust `rustls` + `ring` + `webpki-roots` TLS 栈，免 OpenSSL 交叉编译依赖）、`pacer-sql-ast`、`pacer-dbeaver-io`、`pacer-core`；
   - 原生支持直连 **SQLite（含离线演示库）、MySQL / MariaDB / TiDB / OceanBase、PostgreSQL / openGauss / KingbaseES、Redis（含 `rediss://` TLS）、SQL Server 与 ClickHouse**；
   - 非阻塞异步 Tokio 命令调度与流式结果集分片推送（`execute_sql_cmd` / `run_sql_file_cmd` / `export_query_to_file_cmd`），宽表大结果集毫秒级流畅呈现。
2. **三端响应式工作台（PC / 平板 / 手机）**
   - **鸿蒙 PC (`2in1`)**：完整 JetBrains DataGrip New UI 三栏自由窗口体验，启动自动按 `densityPixels` 适配 HiDPI 窗口尺寸；
   - **鸿蒙平板 (`tablet`)**：侧边工具窗自动切换为抽屉浮层，保障宽阔的 SQL 编辑器与网格视野；
   - **鸿蒙手机 (`default`)**：底部 5 项单手导航栏（数据库 / 编辑器 / 结果集 / 文件 / 新建连接）、软键盘自动避让（`RESIZE_CONTENT`）与系统返回手势逐级关闭弹窗/抽屉。
3. **系统级原生能力与 AGC 隐私合规**
   - 首次启动展示原生 ArkTS `PrivacyConsentGate`（内置离线《隐私政策》与《用户协议》全文），同意前零联网；应用内「帮助 → 隐私政策与鸿蒙合规说明」随时可复查并一键**撤回隐私同意**；
   - 虚拟 HTTPS 源 `https://app.pacer.local` 严格 CSP 托管本地静态资源，阻断 WebView 旁路外网直连；
   - 通过 `@kit.CoreFileKit` `DocumentViewPicker` 完整打通 `.sql` / `.md` / `.dbp` / `.xlsx` / `.csv` / `.json` 打开、编辑回写与导出，以及文件管理器「打开方式 → Pacer 数据库 IDE」。

## 云端自动构建（推荐 · GitHub Actions）

仓库已内置云端自动化流水线，无需在本机生成重型编译缓存：

- **独立鸿蒙构建验证**：`.github/workflows/build-pacergrip-harmonyos.yml`（支持手动 `workflow_dispatch` 与 PR/推送自动构建 `Pacer-*-harmonyos-arm64-unsigned.hap`）；
- **统一全平台发布**：`.github/workflows/release-pacergrip.yml`（推送 `pacer-v*` 标签后同步产出 Windows + macOS + HarmonyOS `.hap` 与统一 `SHA256SUMS.txt`）。

## 签名上架提示（华为 AppGallery Connect）

将云端产出的 `Pacer-*-harmonyos-arm64-unsigned.hap` 或使用华为 Command Line Tools `hap-sign-tool.jar` 搭配 `cn.fwpt.pacer` 的发布 `.p12` / `.cer` / `.p7b` 完成签名验签后即可安装实测或上传 AGC。
