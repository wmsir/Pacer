# 🐎 稳骥 Pacer —— 企业级数据库协同治理与安全变更平台

> **产品命名**：Web 与后端平台统一命名为 **稳骥 Pacer**；原生桌面数据库 IDE 命名为 **Pacer Studio**（目录 `pacergrip/`）  
> **技术栈**：Spring Boot 3.2 (Java 17) + Flyway + MyBatis-Plus + Flowable 7 + Vue 3.5 / TypeScript / Element Plus / Monaco + Flutter 3.x  
> **核心定位**：面向私有化与多云环境的 SQL 审核规则引擎、动态多级审批流、只读查询与脱敏防绕过、在线无锁变更与合规审计平台

---

## 一、支持数据库与真实能力矩阵

> **平台自身元数据库**：生产环境推荐使用 **MySQL 8.0+**（由 Flyway `V1`–`V6` 自动托管版本化迁移）；同时在 `backend/src/main/resources/db/{dameng,kingbase,opengauss,oracle}/schema.sql` 维护了对应的方言建表脚本供信创部署参考。

| 目标纳管数据库 | JDBC / 驱动状态 | SQL 变更工单与审核 | 只读查询与脱敏 | 表结构对比与漂移巡检 |
| :--- | :--- | :---: | :---: | :---: |
| **MySQL / TiDB / OceanBase** | 内置 `mysql-connector-j` | ✅ 完整支持（含 `gh-ost` / `pt-osc` 与主键分批） | ✅ 完整支持 | ✅ 完整支持 |
| **PostgreSQL** | 内置 `org.postgresql:postgresql` | ✅ 完整支持 | ✅ 完整支持 | ✅ 完整支持 |
| **华为 openGauss** | 内置 `opengauss-jdbc` (`6.0.0-og`) | ✅ 完整支持 | ✅ 完整支持 | ✅ 完整支持 |
| **Oracle** | 内置 `ojdbc11` | ✅ 完整支持 | ✅ 完整支持 | ✅ 完整支持 |
| **达梦 DM8** | 内置 `DmJdbcDriver18` | ✅ 完整支持 | ✅ 完整支持 | ✅ 完整支持 |
| **人大金仓 KingbaseES** | 需客户自备 `kingbase8-*.jar` 挂载 `/app/drivers` | ✅ 挂载驱动后支持 | ✅ 挂载驱动后支持 | ✅ 挂载驱动后支持 |
| **Microsoft SQL Server** | 内置 `mssql-jdbc` | ✅ 完整支持 | ✅ 完整支持 | ✅ 完整支持 |
| **ClickHouse** | 内置只读 HTTP 接口（`readonly=1`） | — | ✅ 受控只读查询 | — |
| **MongoDB** | 内置 `mongodb-driver-sync` | — | ✅ `find` / `count` / `listCollections` 白名单只读 | — |
| **Redis** | 内置 Lettuce 客户端 | — | ✅ `GET` / `HGETALL` / `SCAN` 等只读白名单 | — |

---

## 二、核心功能一览

### 1. SQL 审核、预执行与变更执行控制
- **可配置 SQL 审核规则库（`F1`）**：内置 **36 条**覆盖 DML/DDL/命名/索引/大表风险的规则（社区版内置 10 条核心规则，专业版解锁全量规则与自定义正则规则），支持按环境启用、设为 `ERROR`/`WARN` 阻断级别。
- **常用变更向导（`F12`）**：表单化生成建表、加字段、改字段、加索引、改表注释 DDL，自动按方言语法拼装。
- **收紧事务预执行与 EXPLAIN 校验（`B11`/`B12`）**：优先在只读从库/沙箱实例运行，检测非事务引擎并拦截；EXPLAIN 自动切换目标库，失败不再静默放行，扫描行数阈值可配置。
- **执行超时可配与无锁大表变更（`B3`/`F5`）**：支持按实例与工单配置 DML/DDL 超时（DDL 默认不限时），支持为 MySQL 实例配置 `gh-ost` 或 `pt-online-schema-change` 无锁在线变更。
- **实时取消、断点续跑与真正主键分批（`S2`/`F8`/`B19`）**：执行中支持 `Statement.cancel()` 实时中断，失败后可逐条查看执行进度并「从失败语句续跑」或「跳过失败语句继续」；单主键表 DML 分批基于主键区间游标切片执行。
- **多库批量变更与多环境流水线（`F14`）**：支持分库分表并行派发（`MULTI_SHARD`）或按 `DEV → TEST → PROD` 逐级推进（`ENV_PIPELINE`）。
- **变更与查询时间窗口 / 节假日封网（`F18`）**：按环境或实例限定允许执行的星期与每日时段（含跨午夜维护窗），支持节假日/大促封网日期一键冻结。

### 2. 动态审批流、权限隔离与企业认证
- **真正可配置的多级审批流（`B7`/`F3`）**：由审批流设计器发布的节点配置直接驱动运行时任意 1..N 级审批，支持按角色、指定人、资源组负责人、或签/会签、SLA 超时提醒与自动升级，并自动清理已完结 Flowable 实例。
- **严格资源组与状态机隔离（`B8`/`B9`）**：审批、驳回、立即执行、取消、续跑均严格校验资源组归属与工单状态机。
- **企业单点登录与双因素认证（`F4`）**：支持 TOTP 双因素认证（含一次性恢复码）、LDAP/AD 目录登录以及 OIDC（钉钉/企业微信/飞书/通用 OIDC）单点登录；支持管理员一键关闭自助注册（`B15`）。

### 3. 在线只读查询、防绕过脱敏与异步导出
- **AST 级脱敏防绕过（`B4`）**：结合 Druid SQL 解析追踪列血缘，阻止通过列别名、函数包装（`CONCAT`/`SUBSTR`）或子查询绕过敏感字段脱敏，无法溯源时按安全默认策略强制全掩码。
- **按库/表临时查询授权（`F2`）**：支持按实例开启精细表级授权开关，开发人员提交限时库表查询申请，审批通过自动生效、到期定时收回。
- **异步受控大数据导出（`F6`）**：超过 1000 行的导出走审批工单，后台流式拉取、自动脱敏、防 CSV 公式注入并附带导出人水印头，24 小时自动清理过期文件。
- **慢查询分析与 AI 索引优化（`F9`/`F16`）**：采集 MySQL `performance_schema` / PostgreSQL `pg_stat_statements`（无权限时平滑回退平台查询审计日志），结合用户有权限的表结构上下文与 AI 每日配额给出索引优化建议。

### 4. 结构漂移检测、GitOps 与防篡改合规审计
- **表结构对比与线上漂移巡检（`F13`）**：支持双库表结构对比生成同步 DDL，并支持持久化基线快照、定时与手动漂移巡检，及时发现绕过平台的手工改库。
- **GitOps 变更流水线（`F15`）**：支持 GitHub（HMAC-SHA256 验签）与 GitLab（常量时间 Token 验签）Webhook，自动从 PR/MR 提取 SQL 创建工单并将审核结果回写为 PR/MR 评论。
- **防篡改审计链校验与合规导出（`B13`/`F10`）**：写入加锁防止并发分叉，签名覆盖执行人、时间、工单号、状态与 SQL，提供一键链完整性校验与按人/实例/时段统计的 HTML/PDF 合规审计报表导出。
- **标准通知渠道与 Prometheus 监控（`F7`/`S9`）**：支持邮件、钉钉、飞书、企业微信群机器人（Webhook）、通用 HMAC-SHA256 Webhook 通知，以及 `/actuator/prometheus` 指标暴露。
- **品牌白标、双语界面与在线授权（`U3`/`U5`/`U8`/`B20`/`F11`）**：支持企业名称/官网/客服邮箱自定义、中英文实时切换、首次登录 4 步上手引导、硬件指纹绑定、防时钟回拨水印与在线授权激活。

---

## 三、生产环境快速部署（U4）

### 方式一：一键安全安装脚本（推荐）

```bash
chmod +x scripts/install.sh
./scripts/install.sh
```

脚本会自动检测 Docker / Compose、基于 [`.env.example`](.env.example) 生成高强度随机密钥（`chmod 600 .env`）、可选配置 HTTPS（443 端口），并启动全栈服务。

### 方式二：手动 Docker Compose 部署

```bash
cp .env.example .env
# 编辑 .env，填入强随机密码与 JWT / AES 密钥

# HTTP 模式
docker compose up -d --build

# HTTPS 模式（将证书放至 ./certs/fullchain.pem 与 ./certs/privkey.pem）
docker compose -f docker-compose.yml -f docker-compose.https.yml up -d --build
```

### 首次管理员初始化

生产环境**无任何内置默认密码**。首次启动后从后端日志获取一次性安装口令：

```bash
docker logs wmdb-backend | grep -i setup-token
```

访问登录页点击 **「初始化管理员」** 输入该口令即可创建首个超级管理员账号，创建完成后口令立即失效。

---

## 四、版本功能矩阵

| 能力模块 | 社区版（非商业免费） | 专业版 | 企业版 |
| :--- | :---: | :---: | :---: |
| 实例 / 用户配额 | 3 实例 / 10 用户 | 按授权 | 不限 |
| SQL 审核规则库 | 10 条核心规则 | 全部 36+ 规则 + 自定义正则 | 全部 + 自定义 |
| 审批流引擎 | 固定标准模板 | 可视化自定义多级审批 / 会签 / SLA 升级 | 完整支持 |
| 脱敏防绕过 & 只读查询 | ✅ | ✅ | ✅ |
| DML 自动回滚 / 无锁 DDL (`gh-ost`/`pt-osc`) | — | ✅ | ✅ |
| 库表级查询申请 (`F2`) & 异步脱敏导出 (`F6`) | — | ✅ | ✅ |
| 2FA 双因素认证 & AI 感知表结构调优 | — | ✅ | ✅ |
| LDAP / OIDC 企业单点登录 (`F4`) | — | — | ✅ |
| 开放接口密钥管理 & GitOps Webhook (`F15`) | — | — | ✅ |
| 多库批量发布 (`F14`) / 结构漂移巡检 (`F13`) / 封网窗口 (`F18`) | — | — | ✅ |
| 合规审计链校验与报表导出 (`F10`) | 基础查看 | ✅ | 完整合规报表 |

---

## 五、文档导航

- 📦 [生产升级、全量备份与回滚手册 (`docs/UPGRADE_AND_BACKUP.md`)](docs/UPGRADE_AND_BACKUP.md)
- 📱 [多端客户端验收清单 (`docs/CLIENT_ACCEPTANCE_CHECKLIST.md`)](docs/CLIENT_ACCEPTANCE_CHECKLIST.md)
- 🗄️ [多数据库与国产信创驱动指南 (`docs/MULTI_DATABASE_GUIDE.md`)](docs/MULTI_DATABASE_GUIDE.md)
- 🔌 [开放接口签名规范 (`docs/OPENAPI.md`)](docs/OPENAPI.md)
- 🔐 [授权签发与在线激活说明 (`docs/LICENSING.md`)](docs/LICENSING.md)
