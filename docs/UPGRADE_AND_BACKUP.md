# 稳骥 Pacer 生产环境升级、备份与回滚手册

本文档适用于基于 Docker Compose 部署的生产环境，所有表结构变更均由 **Flyway 版本化迁移**（`V1` ~ `V6`）自动托管执行。

---

## 一、日常与升级前全量备份

升级前**必须**依次备份三份核心持久化资产：平台元数据库（MySQL）、SQL 附件存储（MinIO）和平台密钥/授权目录（`/app/data`）。

```bash
#!/usr/bin/env bash
set -euo pipefail
source .env

BACKUP_DIR="./backups/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$BACKUP_DIR"

# 1. 备份 MySQL 平台元数据库（单事务一致性快照）
docker exec wmdb-mysql mysqldump \
  -uroot -p"${WMDB_DB_PASSWORD}" \
  --single-transaction --routines --triggers --events wmdb \
  | gzip > "${BACKUP_DIR}/wmdb_mysql.sql.gz"

# 2. 备份后端持久化数据卷（installation.id、授权文件、RSA 密钥、配置 JSON）
docker cp wmdb-backend:/app/data "${BACKUP_DIR}/backend_data"

# 3. 备份 MinIO SQL 附件与导出归档卷
docker run --rm \
  -v pacer_minio-data:/data:ro \
  -v "$(pwd)/${BACKUP_DIR}":/backup \
  alpine tar czf /backup/minio_data.tar.gz -C /data .

# 4. 记录当前运行镜像版本与 .env（加密或存放在安全隔离目录）
docker compose images > "${BACKUP_DIR}/images.txt"
cp .env "${BACKUP_DIR}/.env.bak" && chmod 600 "${BACKUP_DIR}/.env.bak"

echo "[OK] 全量备份完成：${BACKUP_DIR}"
```

---

## 二、标准升级步骤

1. **确认无正在执行的大表 DDL 工单**：
   - 登录平台查看「工单列表」，确认没有 `EXECUTING` 状态的变更工单。
2. **执行上述全量备份脚本**，并验证 `wmdb_mysql.sql.gz` 非空且可 `gzip -t` 校验通过。
3. **拉取新版本代码或镜像**：
   ```bash
   git pull --ff-only origin main
   ```
4. **对比 `.env.example` 检查新增环境变量**，按需补充到 `.env`。
5. **重建并滚动启动服务**（Flyway 会在后端启动时自动按序执行新版本 SQL 迁移脚本）：
   ```bash
   # HTTP 模式
   docker compose up -d --build wmdb-backend wmdb-frontend

   # 或 HTTPS 模式
   docker compose -f docker-compose.yml -f docker-compose.https.yml up -d --build wmdb-backend wmdb-frontend
   ```
6. **校验 Flyway 迁移与健康状态**：
   ```bash
   docker logs --tail 100 wmdb-backend | grep -E "Flyway|Started|ERROR"
   docker exec wmdb-mysql mysql -uroot -p"${WMDB_DB_PASSWORD}" wmdb \
     -e "SELECT version, description, installed_on, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 10;"
   ```
   确认全部迁移行 `success = 1`，且 `/api/v1/auth/health` 返回 HTTP 200。

---

## 三、异常回滚步骤

若升级后发生兼容性问题需要回退到升级前版本：

1. **立即停止应用容器**（防止回滚期间写入新数据）：
   ```bash
   docker compose stop wmdb-backend wmdb-frontend
   ```
2. **恢复 MySQL 元数据库快照**：
   ```bash
   source .env
   BACKUP_DIR="./backups/<备份时间戳>"
   gunzip -c "${BACKUP_DIR}/wmdb_mysql.sql.gz" \
     | docker exec -i wmdb-mysql mysql -uroot -p"${WMDB_DB_PASSWORD}" wmdb
   ```
3. **恢复 `/app/data` 目录**（若涉及配置变更）：
   ```bash
   docker cp "${BACKUP_DIR}/backend_data/." wmdb-backend:/app/data/
   ```
4. **切回旧版代码/镜像并重启**：
   ```bash
   git checkout <上一稳定版本 tag 或 commit>
   docker compose up -d --build wmdb-backend wmdb-frontend
   ```
5. **回归验证**：确认登录、工单列表、审计链校验接口（`GET /api/v1/audit/verify-chain`）返回正常。
