# 稳骥 Pacer 多端客户端验收清单（U9）

本文档说明 Web 端、Flutter 移动端（`app/`）、鸿蒙 PC 客户端（`harmony-pc/`）以及原生桌面 IDE（**Pacer Studio**，`pacergrip/`）的自动化验证状态与真机验收清单。

## 一、CI 自动化验证覆盖

| 客户端 | 工程目录 | CI 自动化检查 | 近期清理项 |
| --- | --- | --- | --- |
| Web 工作台 | `frontend/` | `npm test` + `vue-tsc -b` + `vite build` | 统一品牌名、中英双语切换、首次上手引导、核心组件拆分 |
| Flutter 移动端 | `app/` | `flutter pub get` + `flutter analyze` | 移除硬编码公网测试 IP 与假指标兜底，改为 `--dart-define=PACER_API_URL` 可配置网关 |
| 原生桌面 IDE | `pacergrip/` | Tauri 配置与品牌一致性审查 | 统一窗口标题为 `Pacer Studio — 原生数据库 IDE`，移除硬编码外部 CSP 域名 |
| 鸿蒙 PC | `harmony-pc/` | `build:harmony` 模式构建兼容 | 保留 `.sql` 文件关联与隐私合规弹窗 |

## 二、真机手工验收清单（交付前请在实际硬件上逐项勾选）

### 1. Flutter 移动端（Android / iOS 真机）
- [ ] 使用 `--dart-define=PACER_API_URL=https://<客户域名>` 构建并安装至真机；
- [ ] 在登录页验证账号密码登录 + 2FA TOTP 二次验证码流程；
- [ ] 在工单列表查看待审批工单并完成「通过 / 驳回」，确认 Web 端状态同步更新；
- [ ] 验证移动端扫描 Web 端二维码授权登录；
- [ ] 验证断网或后端不可达时明确提示错误，不再展示虚假示例工单或假 QPS。

### 2. Pacer Studio 原生桌面 IDE（Windows / macOS）
- [ ] 验证通过 GitHub Actions 云端打包的 Windows `.exe`/`.msi` 与 macOS `.dmg` 安装启动；
- [ ] 验证直连 MySQL / PostgreSQL / SQL Server / Oracle / 达梦查询与导出；
- [ ] 验证应用窗口标题与菜单显示为 **Pacer Studio**。

### 3. 鸿蒙 PC 客户端（HarmonyOS PC 真机）
- [ ] 验证通过 DevEco Studio 签名安装后正常打开登录页与本地工作台；
- [ ] 验证双击本地 `.sql` 文件正确唤起并加载至本地 SQL 编辑器；
- [ ] 验证导出 `.sql` 同步脚本正常调用系统文件保存器。
