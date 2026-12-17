# 授权码：签发、激活与运维

Pacer 服务端用 **Ed25519 离线签名授权码**区分版本。授权码在客户服务器本地校验，不需要联网，也不会向任何外部服务上报。

## 1. 版本与默认配额

| 版本 | 数据库实例 | 启用用户 | 功能 |
| :--- | :--- | :--- | :--- |
| 社区版（无授权码，仅限非商业使用） | 3 | 10 | 核心工单、审批、在线查询、审计 |
| 专业版 `PROFESSIONAL` | 20 | 100 | 社区版 + AI 助手、数据脱敏规则、自定义审批流、消息通知、审计导出 |
| 企业版 `ENTERPRISE` | 不限 | 不限 | 专业版 + Open API、企业统一身份同步（SSO） |

签发时可以用 `--max-instances`、`--max-users`、`--features` 覆盖默认值。数值以 `backend/src/main/java/com/wmdb/license/Edition.java` 为准；价格见 [PRICING.md](./PRICING.md)。

社区版只授予非商业使用权（[PolyForm Noncommercial](../LICENSE)）。配额是技术限制，不是使用许可：即使用量在社区版配额以内，**商业使用也必须持有专业版或企业版授权码**。

到期后有 **14 天宽限期**，功能照常；宽限期结束回到社区版。降级只会阻止**新增**实例和用户，已有数据和账号都保留，服务不会因授权问题停止。

## 2. 一次性准备：生成密钥对

```bash
node tools/license/pacer-license.mjs keygen --out ~/.pacer/license-private.pem
```

- 私钥写到仓库之外（命令会拒绝写进仓库目录），文件权限 600。**请离线备份**，丢失后无法再签发，泄露后任何人都能签发。
- 公钥写到 `backend/src/main/resources/license/pacer-license-public.key`，**提交到仓库**，随后端一起打包。没有这个文件的构建只能以社区版运行。
- 公钥不支持通过环境变量替换，避免客户自行换成自己的公钥。
- 如果要在 CI 里签发，把私钥 PEM 内容存成 GitHub Secret（如 `PACER_LICENSE_PRIVATE_KEY`），用 `--private-key env` 读取。

## 3. 签发授权码

客户在「授权管理」页复制**安装 ID**（形如 `PCR-XXXX-XXXX-XXXX-XXXX`）发给你，然后：

```bash
node tools/license/pacer-license.mjs issue \
  --private-key ~/.pacer/license-private.pem \
  --edition PROFESSIONAL \
  --licensee "某某科技有限公司" \
  --expires 2027-12-31 \
  --installation-id PCR-XXXX-XXXX-XXXX-XXXX
```

标准输出就是授权码（`PACER1.` 开头），签发内容打印在标准错误里便于存档。常用参数：

| 参数 | 说明 |
| :--- | :--- |
| `--edition` | `PROFESSIONAL` / `ENTERPRISE` |
| `--licensee` | 被授权方名称，显示在授权页 |
| `--expires` | `YYYY-MM-DD`，或 `never` 表示永久 |
| `--installation-id` | 绑定到某个安装；不填则任何安装都能用（适合多副本集群用环境变量下发） |
| `--max-instances` / `--max-users` | 覆盖默认配额，`unlimited` 表示不限 |
| `--features` | 逗号分隔，覆盖默认功能列表 |
| `--product` | `pacer-server`（默认）、`pacer-desktop` 或 `pacer`（全部产品） |
| `--id` | 授权编号，默认随机生成，建议与合同号对应 |

检查一个授权码：`node tools/license/pacer-license.mjs inspect <授权码>`。

## 4. 客户如何激活

二选一：

1. **控制台导入**：管理员登录后打开「授权管理」，点击「导入授权码」粘贴即可。授权码保存在数据目录 `license.lic`。
2. **环境变量**：设置 `WMDB_LICENSE_KEY=<授权码>`，优先于控制台导入的授权。适合 Kubernetes 多副本（见 `helm/wmdb/values.yaml` 的 `license`）。

数据目录由 `WMDB_DATA_DIR`（默认 `./data`）指定，里面还有安装 ID 和首次安装口令，**必须挂载持久卷**，否则重启后安装 ID 会变化，绑定安装的授权会失效。

## 5. 给自己的线上站点签发授权

自用的 fwpt.cn 部署合并本改动后同样会按社区版限制运行（最多 3 个实例、10 个启用用户，AI 等功能需要授权）。上线前请给自己签发一张企业版授权：

```bash
node tools/license/pacer-license.mjs issue --private-key ~/.pacer/license-private.pem \
  --edition ENTERPRISE --licensee "fwpt.cn 自用" --expires never --id LIC-FWPT-SELF
```

然后在服务器上用 `-Dwmdb.license.key=...` 或环境变量 `WMDB_LICENSE_KEY` 启动，或部署后在「授权管理」页导入。

## 6. 授权码格式

```
PACER1.<base64url(JSON 内容)>.<base64url(Ed25519 签名)>
```

签名覆盖 ASCII 字符串 `PACER1.<base64url(JSON 内容)>`。JSON 字段：`v`（固定 1）、`id`、`product`、`edition`、`licensee`、`issuedAt`、可选 `expiresAt`、`maxInstances`、`maxUsers`、`features`、`installationId`。未知字段会被忽略，方便以后扩展。
