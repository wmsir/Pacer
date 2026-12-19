# 稳骥 Pacer - 多数据库纳管与元数据库部署指南

> **适用纳管数据库**：MySQL 5.7/8.0、PostgreSQL、达梦 DM8、人大金仓 KingbaseES、华为 openGauss、Oracle 12c+、TiDB、OceanBase  
> **平台自身元数据库说明（B21 / S1）**：平台元数据库**正式推荐 MySQL 8.0 / TiDB / OceanBase(MySQL 模式)**，已全面采用 **Flyway 版本化数据库迁移**（`classpath:db/migration/V1__*.sql`, `V2__*.sql` ...）。达梦、金仓、openGauss、Oracle 同步提供了完整的元数据库建表参考脚本（`db/{dameng,kingbase,opengauss,oracle}/schema.sql`），部署信创元数据库时需关闭 MySQL Flyway（`WMDB_FLYWAY_ENABLED=false`）并由 `DatabaseAutoInitializerRunner` 加载对应方言脚本。

---

## 一、 核心架构与多数据库自动适配原理

WMdb 智能云平台采用**「配置驱动 + 驱动元数据智能嗅探（Plan B 方案）」**的多数据库方言自适应架构。系统在后端容器（`wmdb-backend`）启动时，由 `DatabaseAutoInitializerRunner` 优先于业务逻辑自动嗅探当前连接的数据库类型，并精准加载该数据库专属方言的 DDL/DML 初始化脚本。

### 1. 自动化初始化与建表流转机制

```text
                     Spring Boot 启动 (wmdb-backend)
                                   │
                                   ▼
             [DatabaseAutoInitializerRunner (优先级 @Order(1))]
                                   │
                   嗅探 JDBC 连接串与 Connection MetaData
                                   │
       ┌───────────────────────────┼───────────────────────────┬──────────────────────┐
       ▼                           ▼                           ▼                      ▼
 【国产达梦 DM8】            【国产人大金仓 KES】        【国产华为 openGauss】    【MySQL / TiDB】
classpath:db/dameng/        classpath:db/kingbase/      classpath:db/opengauss/ classpath:db/mysql/
  schema.sql                  schema.sql                  schema.sql             schema.sql
       │                           │                           │                      │
       └───────────────────────────┼───────────────────────────┴──────────────────────┘
                                   │
                                   ▼
                     执行方言专属 DDL 脚本 (建表与索引)
                                   │
                                   ▼
             [TestDataInitializerRunner (优先级 @Order(2))]
             自动同步系统角色、8大业务资源组、真实工单及用户数据
                                   │
                                   ▼
                          平台就绪，对外提供服务！
```

### 2. 核心特性
- **开箱即用，零手动介入**：无需人工提前登录数据库客户端逐行执行建表脚本，服务容器启动后 5 秒内全自动完成建表与索引构建。
- **多次部署幂等保护 (`continue-on-error: true`)**：系统建表语句均具备方言级的幂等保护（如 MySQL `CREATE TABLE IF NOT EXISTS`、达梦与金仓自动忽略已存在对象报错），重复发布、容器重启绝不影响已有业务数据。
- **全量演练数据自动对齐**：建表完成后自动初始化核心角色权限、8 大业务资源组、测试人员账号以及 60+ 笔流转工单数据。

---

## 二、 核心配置参数清单 (`application.yml` 与环境变量)

系统支持通过配置文件（`application.yml`）、Java 命令行参数或 Docker `-e` 环境变量进行无侵入式配置：

| 配置项 | 对应环境变量 | 默认值 | 作用与说明 |
| :--- | :--- | :--- | :--- |
| `wmdb.database.auto-init` | `WMDB_DB_AUTO_INIT` | `true` | 是否开启系统启动时自动建表与表结构检查 |
| `wmdb.database.type` | `WMDB_DB_TYPE` | `auto` | 指定数据库方言。可选：`auto` (智能嗅探)、`mysql`、`dameng`、`kingbase`、`opengauss`、`oracle`、`tidb`、`oceanbase` |
| `wmdb.database.continue-on-error` | `WMDB_DB_CONTINUE_ON_ERROR` | `true` | 执行初始化脚本遇错时是否平滑继续（保证已有表结构不报错中断） |
| `spring.datasource.url` | `WMDB_DB_URL` | 云 RDS 地址 | 目标数据库的 JDBC 完整连接串 |
| `spring.datasource.username` | `WMDB_DB_USERNAME` | `root` | 数据库登录用户名 |
| `spring.datasource.password` | `WMDB_DB_PASSWORD` | - | 数据库登录密码 |
| `spring.datasource.driver-class-name` | `WMDB_DB_DRIVER` | `com.mysql.cj.jdbc.Driver` | 数据库 JDBC 驱动全类名 |

---

## 三、 各数据库实战部署操作配方 (Recipes)

### 配方 1：MySQL 8.0 / 阿里云 RDS / 腾讯云 CDB（标准推荐）

- **方言脚本路径**：`backend/src/main/resources/db/mysql/schema.sql`
- **驱动类名**：`com.mysql.cj.jdbc.Driver`
- **JDBC 连接格式**：`jdbc:mysql://<IP>:3306/<DB_NAME>?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8&allowMultiQueries=true`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -e WMDB_DB_URL="jdbc:mysql://192.168.1.50:3306/wmdb?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8" \
  -e WMDB_DB_USERNAME="wmdb_user" \
  -e WMDB_DB_PASSWORD="YourPassword123++" \
  -e WMDB_DB_DRIVER="com.mysql.cj.jdbc.Driver" \
  -e WMDB_DB_TYPE="mysql" \
  wmdb-backend:latest
```

---

### 配方 2：国产达梦数据库 (DaMeng DM8 / DM7)

- **支持版本**：达梦数据库 DM7 / DM8 各信创生产版本
- **内置驱动**：`dm.jdbc.driver.DmDriver`（系统 POM 已内置 `com.dameng:DmJdbcDriver18:8.1.3.140`）
- **方言脚本路径**：`backend/src/main/resources/db/dameng/schema.sql`
- **特性适配**：已适配达梦 `IDENTITY(1,1)` 纯自增主键语法、表名与列名大小写规范、大文本及注释语法。
- **JDBC 连接格式**：`jdbc:dm://<IP>:5236/<DB_NAME>?schema=SYSDBA&compatibleMode=mysql`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -e WMDB_DB_URL="jdbc:dm://192.168.1.60:5236/DAMENG?schema=SYSDBA" \
  -e WMDB_DB_USERNAME="SYSDBA" \
  -e WMDB_DB_PASSWORD="SYSDBA_PASSWORD_HERE" \
  -e WMDB_DB_DRIVER="dm.jdbc.driver.DmDriver" \
  -e WMDB_DB_TYPE="dameng" \
  wmdb-backend:latest
```

#### 启动成功日志标识：
```text
[DB-AUTO-INIT] 📌 底层驱动检测产品: 【DM DBMS】
[DB-AUTO-INIT] 🇨🇳 识别为国产【达梦数据库 (DaMeng DM)】引擎
[DB-AUTO-INIT] 📂 正在加载并执行初始化脚本: 【classpath:db/dameng/schema.sql】
[DB-AUTO-INIT] 🌟 脚本【schema.sql】批量执行完毕！
```

---

### 配方 3：国产人大金仓 (KingbaseES KES V8R3 / V8R6 / V9)

- **支持版本**：北京人大金仓 KingbaseES V8 系列及 V9 系列
- **驱动说明（需客户自备）**：`com.kingbase8.Driver`。由于人大金仓 JDBC 驱动未发布至 Maven 中央仓库，后端镜像默认不包含 `kingbase8-*.jar`。请从人大金仓官网或安装包中获取 `kingbase8-*.jar` 后放入宿主机的 `./drivers/` 目录，并在 `docker-compose.yml` 中取消 `- ./drivers:/app/drivers:ro` 挂载注释（或使用 `java -Dloader.path=/app/drivers -jar app.jar` 启动），后端会自动加载该驱动。
- **方言脚本路径**：`backend/src/main/resources/db/kingbase/schema.sql`
- **特性适配**：支持金仓 `BIGINT GENERATED BY DEFAULT AS IDENTITY` 自增序列与序列级幂等，兼容 PostgreSQL 语法。
- **JDBC 连接格式**：`jdbc:kingbase8://<IP>:54321/<DB_NAME>?currentSchema=public`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -v /path/to/drivers:/app/drivers:ro \
  -e WMDB_DB_URL="jdbc:kingbase8://192.168.1.61:54321/wmdb?currentSchema=public" \
  -e WMDB_DB_USERNAME="system" \
  -e WMDB_DB_PASSWORD="KingbasePassword++" \
  -e WMDB_DB_DRIVER="com.kingbase8.Driver" \
  -e WMDB_DB_TYPE="kingbase" \
  wmdb-backend:latest
```

#### 启动成功日志标识：
```text
[DB-AUTO-INIT] 📌 底层驱动检测产品: 【KingbaseES】
[DB-AUTO-INIT] 🇨🇳 识别为国产【人大金仓 (KingbaseES)】引擎
[DB-AUTO-INIT] 📂 正在加载并执行初始化脚本: 【classpath:db/kingbase/schema.sql】
[DB-AUTO-INIT] 🌟 脚本【schema.sql】批量执行完毕！
```

---

### 配方 4：国产华为 openGauss / MogDB / 统信 UOS

- **支持版本**：华为开源 openGauss 2.0+ / 3.0+ / 5.0+ / 6.0+、云和恩墨 MogDB
- **内置驱动**：`org.opengauss.Driver`（后端已内置 `org.opengauss:opengauss-jdbc:6.0.0-og`，独立包名不与 `org.postgresql.Driver` 冲突；若使用 `jdbc:postgresql://` 兼容串亦会自动选择 PostgreSQL 驱动）
- **方言脚本路径**：`backend/src/main/resources/db/opengauss/schema.sql`
- **特性适配**：适配 openGauss 原生 `BIGSERIAL` 自增列、模式隔离与时区特性。
- **JDBC 连接格式**：`jdbc:opengauss://<IP>:5432/<DB_NAME>?currentSchema=public`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -e WMDB_DB_URL="jdbc:opengauss://192.168.1.62:5432/wmdb?currentSchema=public" \
  -e WMDB_DB_USERNAME="opengauss" \
  -e WMDB_DB_PASSWORD="OpenGaussPassword++" \
  -e WMDB_DB_DRIVER="org.opengauss.Driver" \
  -e WMDB_DB_TYPE="opengauss" \
  wmdb-backend:latest
```

---

### 配方 5：企业商业数据库 Oracle 12c / 19c / 21c

- **支持版本**：Oracle Database 12c / 18c / 19c / 21c
- **内置驱动**：`oracle.jdbc.OracleDriver`（系统 POM 已内置 `com.oracle.database.jdbc:ojdbc11`，适配 JDK 17）
- **方言脚本路径**：`backend/src/main/resources/db/oracle/schema.sql`
- **特性适配**：采用 `NUMBER(20) GENERATED ALWAYS AS IDENTITY` 现代主键定义，兼容大写对象字典。
- **JDBC 连接格式**：`jdbc:oracle:thin:@//<IP>:1521/<SERVICE_NAME>`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -e WMDB_DB_URL="jdbc:oracle:thin:@//192.168.1.70:1521/ORCLPDB1" \
  -e WMDB_DB_USERNAME="wmdb_user" \
  -e WMDB_DB_PASSWORD="OraclePassword123" \
  -e WMDB_DB_DRIVER="oracle.jdbc.OracleDriver" \
  -e WMDB_DB_TYPE="oracle" \
  wmdb-backend:latest
```

---

### 配方 6：国产云原生分布式数据库 TiDB / OceanBase

- **支持版本**：PingCAP TiDB 5.0+ / 6.0+ / 7.0+；蚂蚁金服 OceanBase 3.x / 4.x (MySQL 模式)
- **驱动类名**：`com.mysql.cj.jdbc.Driver`
- **方言脚本路径**：`backend/src/main/resources/db/mysql/schema.sql` (100% 协议与 DDL 兼容)
- **JDBC 连接格式**：`jdbc:mysql://<IP>:4000/<DB_NAME>?useSSL=false&allowMultiQueries=true`

#### Docker 一键部署命令：
```bash
docker run -d --name wmdb-backend \
  --restart always \
  -p 8088:8088 \
  -e WMDB_DB_URL="jdbc:mysql://192.168.1.80:4000/wmdb?useSSL=false&allowMultiQueries=true" \
  -e WMDB_DB_USERNAME="root" \
  -e WMDB_DB_PASSWORD="TiDBPassword++" \
  -e WMDB_DB_TYPE="tidb" \
  wmdb-backend:latest
```

---

## 四、 本地开发与 Java 命令行直启测试

如果不使用 Docker 容器，直接在服务器或本地运行 JAR 包，只需传入对应参数：

```bash
# 以达梦数据库为例：
java -jar wmdb-backend-1.0.0-SNAPSHOT.jar \
  --server.port=8088 \
  --spring.datasource.url="jdbc:dm://127.0.0.1:5236/DAMENG" \
  --spring.datasource.username="SYSDBA" \
  --spring.datasource.password="SYSDBA001" \
  --spring.datasource.driver-class-name="dm.jdbc.driver.DmDriver" \
  --wmdb.database.type="dameng" \
  --wmdb.database.auto-init=true
```

---

## 五、 方言脚本文件结构与二次定制扩展指引

如需在企业特定场景下扩展建表字段或追加默认数据，直接编辑如下工程目录对应文件并重新编译打包即可：

```text
backend/src/main/resources/db/
├── dameng/
│   └── schema.sql       # 达梦专用：包含 IDENTITY 自增列及达梦注释 DDL
├── kingbase/
│   └── schema.sql       # 人大金仓专用：包含 KES 自增序列及标准表空间定义
├── opengauss/
│   └── schema.sql       # 华为 openGauss 专用：包含 SERIAL 主键及模式约束
├── oracle/
│   └── schema.sql       # Oracle 专用：包含 NUMBER(20) IDENTITY 定义
└── mysql/
    └── schema.sql       # MySQL / TiDB / OceanBase 专用：包含标准 AUTO_INCREMENT 定义
```

---

## 六、 常见问题与排障指南 (FAQ)

### Q1：启动时报告用户表或工单表已存在 (`Table already exists`) 会导致启动失败吗？
> **不会**。系统内置了 `wmdb.database.continue-on-error: true` 配置，并在各方言 SQL 中加入了幂等性控制。遇到已存在的表会自动跳过该建表语句并继续执行后续流程，保证生产平滑升级与热部署。

### Q2：达梦数据库提示表名找不到或大写问题？
> 达梦默认会对无双引号的对象名称转为大写。WMdb 的达梦方言脚本已采用规范的大写对象名称；若使用自定义用户，请确认 JDBC 连接参数中添加了 `?schema=YOUR_SCHEMA`。

### Q3：多数据库及国产数据库驱动需要单独下载吗？
> 后端 Fat JAR 已内置以下官方稳定版 JDBC 驱动，开箱即用：
> - **MySQL / TiDB / OceanBase (MySQL 模式)**：`com.mysql:mysql-connector-j`
> - **PostgreSQL**：`org.postgresql:postgresql`
> - **华为 openGauss**：`org.opengauss:opengauss-jdbc`（`-og` 独立包名版）
> - **Oracle**：`com.oracle.database.jdbc:ojdbc11`
> - **达梦 DM8**：`com.dameng:DmJdbcDriver18`
>
> **人大金仓 (KingbaseES)** 驱动 `kingbase8-*.jar` 需客户从金仓官方渠道获取，可直接通过「系统设置 → 驱动热更新」在线上传（零重启立即生效），或放入 `/app/drivers` 持久卷目录后点击热重载。

---

## 七、 零重启在线热更新与驱动替换指南

当企业目标数据库完成大版本升级（例如 MySQL 8.x 升级至 9.x、Oracle 19c 升级至 23ai、达梦 DM8 补丁升级、人大金仓 V8 升级至 V9），或首次纳管需要商业授权的国产数据库驱动时，稳骥 Pacer 支持**服务端零重启在线热替换 JDBC 驱动**，无需重启后端服务，亦无需升级或重装任何桌面客户端。

### 1. 工作原理与核心特性

1. **子优先隔离类加载（Child-First）**：服务端为外置驱动包构建独立的隔离类加载空间，除基础运行库与标准接口外，所有数据库驱动类均优先从外置 `.jar` 加载，从而无需重启即可覆盖内置旧版驱动。
2. **自动发现与清单持久化**：
   - 上传或扫描 `.jar` 时自动解析 `META-INF/services/java.sql.Driver`，读取驱动主次版本号并智能推断对应数据库引擎类型（同时支持管理员手动指定目标引擎与驱动类名）。
   - 绑定关系自动持久化至外置驱动目录下的 `driver_manifest.json`；容器重启后自动按清单恢复热加载状态。
3. **平滑连接池驱逐**：每次上传、热重载、切换绑定、恢复内置或删除驱动包后，服务端自动驱逐并安全关闭受影响引擎的旧连接池，随后立刻释放旧类加载器文件句柄，下一次查询与连接测试即刻切换至新版驱动。
4. **严格安全门禁**：强制校验 `.jar` 后缀、单段安全文件名（拦截路径穿越）、ZIP 归档魔数（`PK\x03\x04`）、单文件 64MB 上限以及合法 JDBC 驱动实现类，采用临时文件原子落盘替换。
5. **全端免重装联动**：桌面客户端通过「Pacer 服务端纳管代理」通道访问数据库时，所有元数据探测与 SQL 执行均透明经过服务端热换驱动引擎，服务端完成驱动升级后所有客户端立即受益。

### 2. 持久化目录与编排配置

| 配置项 | 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `wmdb.drivers.dir` | `WMDB_DRIVERS_DIR` | `/app/drivers` | 外置驱动存储与清单持久化目录；若不可写则自动回退至 `${wmdb.data.dir:./data}/drivers` |

`docker-compose.yml` 与 `docker-compose.https.yml` 已默认声明并挂载持久化卷：

```yaml
services:
  wmdb-backend:
    environment:
      - WMDB_DRIVERS_DIR=/app/drivers
    volumes:
      - wmdb-drivers:/app/drivers

volumes:
  wmdb-drivers:
```

### 3. 在线操作方式（Web 控制台 / 桌面端 / REST API）

- **方式一：管理台一键上传（推荐）**
  1. 以 `ADMIN` 或 `DBA` 账号登录 Web 管理台（或桌面端 Pacer 服务端面板），进入**「系统设置 → 驱动热更新」**。
  2. 点击对应数据库引擎的**「上传/热换驱动」**，选择官方 `.jar` 驱动包（支持拖拽上传，上限 64MB）。
  3. 上传校验通过后自动热加载并刷新受影响连接池；点击**「探测驱动」**即可实时验证版本号与目标库连通性。
  4. 如需回退，可随时点击**「恢复内置」**一键切回内置驱动，或在驱动列表中删除旧包。

- **方式二：宿主机放入文件 + 热重载目录**
  1. 将官方 `.jar` 文件拷贝至后端挂载的 `/app/drivers` 持久卷目录。
  2. 在管理台点击**「扫描目录热重载」**（或调用 `POST /api/v1/drivers/reload`），服务端将自动发现新包并激活生效。

- **方式三：REST 管理接口（需 Bearer Token 鉴权）**

| 接口 | 权限要求 | 说明 |
| :--- | :--- | :--- |
| `GET /api/v1/drivers` | 已登录用户 | 查询全量数据库引擎驱动状态矩阵与外置驱动包列表 |
| `POST /api/v1/drivers/upload` | ADMIN / DBA | `multipart/form-data` 上传 `.jar`（参数：`file`、可选 `dbType`、可选 `driverClassName`）并热加载 |
| `POST /api/v1/drivers/reload` | ADMIN / DBA | 重新扫描外置驱动目录并热重载，返回 `{ overview, evictedPools, reloadedJars }` |
| `POST /api/v1/drivers/bind` | ADMIN / DBA | 手动绑定 `{ dbType, jarFileName, driverClassName }`；`jarFileName` 置空即恢复内置驱动 |
| `DELETE /api/v1/drivers/{fileName}` | ADMIN / DBA | 安全卸载并删除外置驱动包，受影响引擎自动回退内置或待上传状态 |
| `POST /api/v1/drivers/test` | ADMIN / DBA | 探测 `{ dbType, jdbcUrl?, username?, password? }` 驱动加载或真实连通性 |

### 4. 支持的引擎范围（含热换与原生引擎）

- **支持零重启热替换的 JDBC 引擎**：MySQL、MariaDB、TiDB、OceanBase、PostgreSQL、华为 openGauss、人大金仓 KingbaseES、Oracle、达梦 DM8、SQL Server、ClickHouse（支持默认 HTTP 只读通道及热上传 JDBC 驱动升级）。
- **内置原生协议引擎**：MongoDB、Redis（内置只读安全客户端，无需额外上传 JDBC 驱动）。
