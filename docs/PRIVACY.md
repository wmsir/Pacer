# 隐私与数据说明（草稿，需法务审阅）

> 本文件描述软件实际的数据行为，供撰写正式隐私政策时参考。正式文本需要版权方或法务审定。

## 私有化部署（默认）

- 所有业务数据（数据库实例连接信息、工单、SQL、审计日志、用户账号）只保存在客户自己的 MySQL、Redis、MinIO 和数据目录中。
- 授权码在本地离线校验，**不联网**。
- 前端 Web 和移动端的匿名使用统计**默认关闭**，不会向外部发送任何数据。
- 外部统一认证中心在 Docker Compose 与 Helm 交付配置里**默认关闭**（`WMDB_AUTH_CENTER_ENABLED=false`）。
- AI 助手只在管理员配置了大模型服务地址和密钥、并且主动使用时，才会把相关 SQL 或问题文本发送给所配置的大模型服务商。

## 匿名使用统计（仅在构建时开启）

构建前端时设置 `VITE_FWPT_TELEMETRY=on`（移动端为 `--dart-define=FWPT_TELEMETRY=on`）才会开启。开启后每 30 分钟向 `https://fwpt.cn/api/v1/inquiry/device-ping` 发送一次：

| 字段 | 内容 |
| :--- | :--- |
| `appKey` | 固定为 `pacer` |
| `deviceId` | 浏览器本地随机生成的 32 位十六进制串，不含任何身份信息 |
| `appVersion` | 应用版本 |
| `os` | 操作系统类别（windows / macos / linux / android / ios / harmonyos / web） |
| `channel` | 渠道（web / app） |
| `locale` | 浏览器语言 |
| `screen` | 屏幕分辨率 |

不包含账号、数据库内容或 SQL；接收端服务器会看到请求的来源 IP。用户可在浏览器本地存储中设置 `fwpt_telemetry_optout=1` 关闭。版权方自有站点（fwpt.cn）的部署脚本默认开启此项。

## 待补充

- 数据控制者名称、联系方式、用户权利行使方式。
- 若提供 SaaS 托管版本，需要单独的隐私政策与数据处理协议（DPA）。
