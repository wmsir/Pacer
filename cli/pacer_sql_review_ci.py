#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
稳骥 Pacer CI/CD SQL 审核门禁 CLI（零第三方依赖）

用法示例：
  python pacer_sql_review_ci.py \
      --url https://pacer.example.com \
      --api-key "ak_xxx:sk_yyy" \
      --dialect mysql \
      --files migrations/V2026_01.sql migrations/V2026_02.sql \
      --fail-on-warn \
      --output-markdown sql-review-report.md

退出码约定：
  0  审核通过
  2  审核未通过（存在阻断级问题，或开启 --fail-on-warn 时存在警告）
  1  参数错误、文件读取失败或服务端接口通信/鉴权异常
"""

import argparse
import glob
import hashlib
import hmac
import json
import os
import pathlib
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Dict, List, Tuple

REVIEW_ENDPOINT_PATH = "/api/v1/openapi/sql-review-ci"


def parse_api_key(raw_key: str, raw_secret: str) -> Tuple[str, str]:
    key = (raw_key or "").strip()
    secret = (raw_secret or "").strip()
    if not key:
        raise ValueError("缺少 --api-key（格式为 AK:SK，或同时提供 --api-secret）")
    if ":" in key and not secret:
        ak, sk = key.split(":", 1)
        ak, sk = ak.strip(), sk.strip()
        if not ak or not sk:
            raise ValueError("--api-key 格式无效，请使用 AK:SK 或通过 --api-secret 单独指定密钥")
        return ak, sk
    if not secret:
        raise ValueError("未提供签名密钥，请使用 --api-key AK:SK 或附加 --api-secret SK")
    return key, secret


def build_endpoint_url(base_url: str) -> str:
    url = (base_url or "").strip().rstrip("/")
    if not url:
        raise ValueError("缺少 --url 服务端地址")
    if url.endswith(REVIEW_ENDPOINT_PATH):
        return url
    return url + REVIEW_ENDPOINT_PATH


def expand_sql_files(file_args: List[str]) -> List[pathlib.Path]:
    resolved: List[pathlib.Path] = []
    seen = set()
    for raw in file_args:
        for token in raw.split(","):
            pattern = token.strip()
            if not pattern:
                continue
            matches = glob.glob(pattern, recursive=True)
            candidates = [pathlib.Path(m) for m in sorted(matches)] if matches else [pathlib.Path(pattern)]
            for p in candidates:
                if p.is_dir():
                    for child in sorted(p.rglob("*.sql")):
                        rp = child.resolve()
                        if rp not in seen:
                            seen.add(rp)
                            resolved.append(child)
                else:
                    if not p.exists():
                        raise FileNotFoundError(f"SQL 文件不存在: {p}")
                    rp = p.resolve()
                    if rp not in seen:
                        seen.add(rp)
                        resolved.append(p)
    if not resolved:
        raise ValueError("未匹配到任何待审核 SQL 文件")
    return resolved


def sign_openapi_headers(access_key: str, secret_key: str, method: str, endpoint_url: str, body_bytes: bytes) -> Dict[str, str]:
    parsed = urllib.parse.urlsplit(endpoint_url)
    path = parsed.path or "/"
    query = parsed.query or ""
    timestamp = str(int(time.time() * 1000))
    nonce = secrets.token_hex(12)
    body_sha256 = hashlib.sha256(body_bytes).hexdigest()
    canonical = f"{method.upper()}\n{path}\n{query}\n{timestamp}\n{nonce}\n{body_sha256}"
    signature = hmac.new(
        secret_key.encode("utf-8"),
        canonical.encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    return {
        "Content-Type": "application/json; charset=utf-8",
        "Accept": "application/json",
        "X-Access-Key": access_key,
        "X-Timestamp": timestamp,
        "X-Nonce": nonce,
        "X-Content-SHA256": body_sha256,
        "X-Signature": signature,
    }


def invoke_review_api(endpoint_url: str, access_key: str, secret_key: str, payload: dict, timeout: int) -> dict:
    body_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = sign_openapi_headers(access_key, secret_key, "POST", endpoint_url, body_bytes)
    req = urllib.request.Request(endpoint_url, data=body_bytes, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw_text = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw_text)
    except urllib.error.HTTPError as e:
        err_body = ""
        try:
            err_body = e.read().decode("utf-8", errors="replace")
        except Exception:
            pass
        raise RuntimeError(f"审核接口返回 HTTP {e.code}: {err_body or e.reason}") from e
    except urllib.error.URLError as e:
        raise RuntimeError(f"无法连接审核服务 {endpoint_url}: {e.reason}") from e


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="pacer_sql_review_ci",
        description="稳骥 Pacer CI/CD SQL 自动审核门禁工具（阻断返回码 2，通过返回码 0）",
    )
    parser.add_argument("--url", default=os.environ.get("PACER_URL", ""), help="Pacer 服务地址（如 https://pacer.example.com）")
    parser.add_argument("--api-key", default=os.environ.get("PACER_API_KEY", ""), help="OpenAPI 密钥（格式 AK:SK，或搭配 --api-secret）")
    parser.add_argument("--api-secret", default=os.environ.get("PACER_API_SECRET", ""), help="可选：独立指定 OpenAPI SecretKey")
    parser.add_argument("--dialect", default="mysql", help="数据库方言（mysql / postgresql / oracle / dameng / tidb / oceanbase / sqlserver）")
    parser.add_argument("--env", default="PROD", help="目标环境（DEV / TEST / UAT / GRAY / PROD）")
    parser.add_argument("--files", nargs="+", required=True, help="待审核 SQL 文件路径、目录或通配符列表")
    parser.add_argument("--fail-on-warn", action="store_true", help="存在 WARN 级别告警时也触发阻断（返回码 2）")
    parser.add_argument("--output-markdown", default="", help="可选：将 Markdown 评审报告写入指定文件")
    parser.add_argument("--timeout", type=int, default=30, help="HTTP 请求超时秒数（默认 30）")
    return parser


def main(argv: List[str] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    try:
        endpoint_url = build_endpoint_url(args.url)
        access_key, secret_key = parse_api_key(args.api_key, args.api_secret)
        sql_files = expand_sql_files(args.files)

        file_entries = []
        for path in sql_files:
            content = path.read_text(encoding="utf-8")
            file_entries.append({
                "path": path.as_posix(),
                "content": content,
            })

        payload = {
            "dialect": args.dialect,
            "env": args.env,
            "failOnWarn": bool(args.fail_on_warn),
            "files": file_entries,
        }
        resp = invoke_review_api(endpoint_url, access_key, secret_key, payload, max(5, args.timeout))
    except Exception as exc:
        print(f"[Pacer SQL Review CI] 执行失败: {exc}", file=sys.stderr)
        return 1

    code = str(resp.get("code", ""))
    if code != "00000":
        print(f"[Pacer SQL Review CI] 接口返回错误 ({code}): {resp.get('message', '未知错误')}", file=sys.stderr)
        return 1

    data = resp.get("data") or {}
    passed = bool(data.get("passed", False))
    score = data.get("score", 0)
    blocking_count = int(data.get("blockingCount", 0))
    warning_count = int(data.get("warningCount", 0))
    markdown_summary = str(data.get("markdownSummary") or "")

    if args.fail_on_warn and warning_count > 0:
        passed = False

    if args.output_markdown:
        out_path = pathlib.Path(args.output_markdown)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(markdown_summary + "\n", encoding="utf-8")

    print(markdown_summary)
    print(f"[Pacer SQL Review CI] conclusion={'passed' if passed else 'blocked'} score={score} blocking={blocking_count} warning={warning_count}")
    return 0 if passed else 2


if __name__ == "__main__":
    sys.exit(main())
