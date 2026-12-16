#!/usr/bin/env bash
set -euo pipefail

# =========================================================================
# 稳骥 Pacer 生产环境一键部署脚本（U4）
# 功能：依赖检查 -> 自动生成高强度随机密钥 .env -> 可选 HTTPS 证书准备 -> 拉起全栈容器
# =========================================================================

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "============================================================"
echo "  稳骥 Pacer 企业级数据库协同治理平台 · 生产部署向导"
echo "============================================================"

if ! command -v docker >/dev/null 2>&1; then
  echo "[ERROR] 未检测到 docker，请先安装 Docker Engine 24+。"
  exit 1
fi

if ! docker compose version >/dev/null 2>&1; then
  echo "[ERROR] 未检测到 docker compose v2 插件，请先安装 docker-compose-plugin。"
  exit 1
fi

gen_secret() {
  local bytes="${1:-32}"
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex "$bytes"
  else
    head -c "$bytes" /dev/urandom | od -An -tx1 | tr -d ' \n'
  fi
}

if [[ ! -f .env ]]; then
  echo "[1/4] 正在基于 .env.example 生成安全随机密钥配置 .env ..."
  cp .env.example .env

  MYSQL_PWD="$(gen_secret 18)"
  REDIS_PWD="$(gen_secret 18)"
  MINIO_SEC="$(gen_secret 20)"
  JWT_SEC="$(gen_secret 32)"
  AES_KEY="$(gen_secret 16)"

  read -r -p "请输入前端访问域名或地址（如 https://pacer.example.com，留空默认 http://localhost）: " DOMAIN_INPUT
  DOMAIN_VAL="${DOMAIN_INPUT:-http://localhost}"

  sed -i.bak \
    -e "s|CHANGE_ME_STRONG_MYSQL_PASSWORD|${MYSQL_PWD}|g" \
    -e "s|CHANGE_ME_STRONG_REDIS_PASSWORD|${REDIS_PWD}|g" \
    -e "s|CHANGE_ME_STRONG_MINIO_SECRET|${MINIO_SEC}|g" \
    -e "s|CHANGE_ME_AT_LEAST_48_CHARS_RANDOM_JWT_SECRET_KEY|${JWT_SEC}|g" \
    -e "s|CHANGE_ME_32_CHAR_AES_MASTER_KEY|${AES_KEY}|g" \
    -e "s|https://pacer.example.com|${DOMAIN_VAL}|g" \
    .env
  rm -f .env.bak
  chmod 600 .env
  echo "[OK] 已生成 .env 并设置 600 权限。"
else
  echo "[1/4] 检测到已有 .env，保留现有密钥配置。"
fi

USE_HTTPS="n"
if [[ -f certs/fullchain.pem && -f certs/privkey.pem ]]; then
  USE_HTTPS="y"
else
  read -r -p "是否启用 HTTPS（443 端口，若无正式证书将自动签发自签名证书）? [y/N]: " ans
  if [[ "${ans,,}" == "y" ]]; then
    USE_HTTPS="y"
    mkdir -p certs
    if command -v openssl >/dev/null 2>&1; then
      openssl req -x509 -nodes -days 825 -newkey rsa:2048 \
        -keyout certs/privkey.pem -out certs/fullchain.pem \
        -subj "/CN=pacer.local/O=Pacer/C=CN" >/dev/null 2>&1
      chmod 600 certs/privkey.pem
      echo "[OK] 已在 ./certs/ 生成自签名 TLS 证书，生产上线后请替换为正式 CA 证书。"
    else
      echo "[ERROR] 缺少 openssl，无法自动签发证书，请手动放置 certs/fullchain.pem 与 certs/privkey.pem。"
      exit 1
    fi
  fi
fi

echo "[2/4] 正在构建并启动容器集群..."
if [[ "$USE_HTTPS" == "y" ]]; then
  docker compose -f docker-compose.yml -f docker-compose.https.yml up -d --build
else
  docker compose up -d --build
fi

echo "[3/4] 等待后端健康检查就绪..."
for i in $(seq 1 40); do
  if docker exec wmdb-backend curl -sf http://127.0.0.1:8088/api/v1/auth/health >/dev/null 2>&1; then
    echo "[OK] 后端服务健康检查通过！"
    break
  fi
  sleep 3
done

echo "[4/4] 首次初始化提示："
echo "  - 查看首次安装口令：docker logs wmdb-backend | grep -i setup-token"
echo "  - 浏览器访问平台并在登录页点击「初始化管理员」即可创建首个超级管理员账号。"
echo "  - 升级、备份与回滚手册见：docs/UPGRADE_AND_BACKUP.md"
