# 开放接口（OpenAPI）接入指南

> 企业版功能。未激活企业版授权时，接口返回 `A0402`。

开放接口让 CI/CD、发布平台等外部系统以“机器账号”身份调用 Pacer：查询可用实例、提交 SQL 工单、查询工单状态与详情。

**接口的权限与绑定用户在页面上的权限完全一致**：只能看到该用户有权限的实例和工单；提交的工单照常走审批流，接口本身不能审批、执行或跳过审批。

## 一、配置 AccessKey

在后端配置（`application.yml` 或环境变量）中为每个调用方登记一组 AK/SK，并绑定一个**平台上已存在的用户**：

```yaml
wmdb:
  openapi:
    clients:
      ci-bot:                      # AccessKey
        secret-key: ${PACER_OPENAPI_CI_BOT_SK}   # 至少 32 位随机字符串，不要写进代码仓库
        principal: devops-bot      # 绑定的平台用户名，工单申请人即此用户
        tenant-id: "1"
        enabled: true
```

建议为每个调用方单独建一个平台用户并只授予需要的实例权限。未绑定用户（或用户不存在）的 AK 调用新接口会返回 `A0403`。

## 二、签名

每个请求带 4 个请求头（提交工单再加 1 个）：

| 请求头 | 说明 |
| --- | --- |
| `X-Access-Key` | AccessKey |
| `X-Timestamp` | 当前毫秒时间戳，与服务器相差不能超过 5 分钟 |
| `X-Nonce` | 8～128 位随机串，同一 AK 6 分钟内不能重复 |
| `X-Content-SHA256` | 仅带请求体的接口需要：请求体原始字节的 SHA-256（小写十六进制） |
| `X-Signature` | `HMAC-SHA256(SK, 规范串)` 的小写十六进制 |

规范串按行拼接（`\n` 分隔，末尾无换行）：

```
METHOD
PATH
QUERY            # 原样的查询串（不含 ?），没有就是空行
TIMESTAMP
NONCE
BODY_SHA256      # 仅当带 X-Content-SHA256 时才有这一行
```

`PATH` 是不含域名的路径，例如 `/api/v1/openapi/tickets`。请求体的哈希纳入了签名，服务端还会核对它与实际请求体一致，所以请求体不能在传输中被替换。

### Bash 示例

```bash
AK=ci-bot
SK="$PACER_OPENAPI_CI_BOT_SK"
HOST=https://pacer.example.com
PATH_=/api/v1/openapi/tickets
BODY='{"instanceId":1,"dbName":"app","type":"DDL_CHANGE","reason":"发布 v2.3","sqlText":"ALTER TABLE t_order ADD COLUMN remark VARCHAR(200)"}'

TS=$(($(date +%s%N)/1000000))
NONCE=$(openssl rand -hex 16)
BODY_SHA=$(printf '%s' "$BODY" | openssl dgst -sha256 -hex | awk '{print $NF}')
SIGN=$(printf 'POST\n%s\n\n%s\n%s\n%s' "$PATH_" "$TS" "$NONCE" "$BODY_SHA" \
  | openssl dgst -sha256 -hmac "$SK" -hex | awk '{print $NF}')

curl -s -X POST "$HOST$PATH_" \
  -H 'Content-Type: application/json' \
  -H "X-Access-Key: $AK" -H "X-Timestamp: $TS" -H "X-Nonce: $NONCE" \
  -H "X-Content-SHA256: $BODY_SHA" -H "X-Signature: $SIGN" \
  --data-binary "$BODY"
```

### Python 示例

```python
import hashlib, hmac, json, os, secrets, time, urllib.parse, requests

AK, SK = "ci-bot", os.environ["PACER_OPENAPI_CI_BOT_SK"]
HOST = "https://pacer.example.com"

def call(method, path, params=None, body=None):
    query = urllib.parse.urlencode(params or {})
    raw = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    ts, nonce = str(int(time.time() * 1000)), secrets.token_hex(16)
    lines = [method, path, query, ts, nonce]
    headers = {"X-Access-Key": AK, "X-Timestamp": ts, "X-Nonce": nonce}
    if raw is not None:
        body_sha = hashlib.sha256(raw).hexdigest()
        lines.append(body_sha)
        headers.update({"X-Content-SHA256": body_sha, "Content-Type": "application/json"})
    headers["X-Signature"] = hmac.new(SK.encode(), "\n".join(lines).encode(), hashlib.sha256).hexdigest()
    url = HOST + path + ("?" + query if query else "")
    return requests.request(method, url, headers=headers, data=raw).json()

print(call("GET", "/api/v1/openapi/instances"))
print(call("POST", "/api/v1/openapi/tickets", body={
    "instanceId": 1, "dbName": "app", "type": "DDL_CHANGE",
    "reason": "发布 v2.3", "sqlText": "ALTER TABLE t_order ADD COLUMN remark VARCHAR(200)"}))
```

## 三、接口列表

所有响应都是 `{"code": "00000", "message": "...", "data": ...}`，`code` 不是 `00000` 即失败。

### 1. 可用实例 `GET /api/v1/openapi/instances`

返回绑定用户有权限、且已启用的实例。不含任何地址、账号或密码。

```json
[{"instanceId": 1, "name": "订单库", "dbType": "mysql", "env": "PROD", "defaultDb": "app"}]
```

### 2. 提交工单 `POST /api/v1/openapi/tickets`

请求体（JSON，必须带 `X-Content-SHA256`）：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `instanceId` | 是 | 实例 ID |
| `dbName` | 是 | 目标库 |
| `sqlText` | 是 | 要执行的 SQL，最多 100 万字符 |
| `type` | 否 | `SQL_AUDIT`（默认，自动识别）、`DML_CHANGE`、`DDL_CHANGE` |
| `reason` | 否 | 变更说明，默认“通过开放接口提交（AK）” |
| `rollbackSqlText` | 否 | 回滚 SQL |

返回新工单的摘要（`ticketId`、`status` 等）。与页面提交一样会做语法检查和预检，不通过会返回对应错误。

### 3. 工单列表 `GET /api/v1/openapi/tickets?page=1&size=20&status=&instanceId=`

按 ID 倒序分页，`size` 最大 100。返回 `{records, total, page, size}`。

### 4. 工单详情 `GET /api/v1/openapi/tickets/{id}`

返回工单摘要，以及 `sqlText`、`rollbackSqlText`，和执行时自动生成的回滚脚本 `autoRollbackSql`（需专业版以上开启“DML 自动备份与回滚”）。

### 5. 工单状态 `GET /api/v1/openapi/ticket/{id}/status`

旧接口，保留兼容，只返回 `ticketId`、`status`、`instanceId`。

## 四、常见错误

| code | 含义 |
| --- | --- |
| `A0220`（HTTP 401） | 缺少认证头、签名错误、时间戳过期、Nonce 重复，或请求体与哈希不一致 |
| `A0402` | 当前授权版本不含开放接口 |
| `A0403` | AK 未绑定平台用户，或无权访问该实例/工单 |
| `A0400` | 参数错误 |
| `A0429` | 调用过于频繁（提交工单每分钟 30 次，查询每分钟 60～100 次） |
