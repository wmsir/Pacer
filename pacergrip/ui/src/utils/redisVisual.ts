export function quoteRedisToken(arg: string): string {
  if (!arg || /[\s"'\\\x00-\x1f]/.test(arg)) {
    const escaped = arg
      .replace(/\\/g, '\\\\')
      .replace(/"/g, '\\"')
      .replace(/\r/g, '\\r')
      .replace(/\n/g, '\\n')
      .replace(/\t/g, '\\t');
    return `"${escaped}"`;
  }
  return arg;
}

export type RedisKeyType = 'string' | 'hash' | 'list' | 'set' | 'zset' | 'stream' | 'other';

export interface RedisKeyItem {
  key: string;
  keyType: RedisKeyType;
  ttl: number | null;
}

export interface RedisJsonParseResult {
  ok: boolean;
  isStructured: boolean;
  value?: unknown;
  pretty?: string;
  compact?: string;
  error?: string;
}

export interface JsonTreeRow {
  path: string;
  keyLabel: string;
  depth: number;
  kind: 'object' | 'array' | 'string' | 'number' | 'boolean' | 'null';
  preview: string;
  valueText: string;
  isExpandable: boolean;
  isExpanded: boolean;
  childCount: number;
}

export interface RedisKeyspaceDbStat {
  db: string;
  dbIndex: number;
  keys: number;
  expires: number;
  avgTtlMs: number;
}

export interface RedisServerOverview {
  version: string;
  mode: string;
  os: string;
  uptimeSeconds: number;
  uptimeLabel: string;
  connectedClients: number;
  blockedClients: number;
  maxClients: number;
  usedMemoryBytes: number;
  usedMemoryHuman: string;
  usedMemoryPeakHuman: string;
  maxMemoryBytes: number;
  maxMemoryHuman: string;
  memFragmentationRatio: string;
  opsPerSec: number;
  totalCommandsProcessed: number;
  keyspaceHits: number;
  keyspaceMisses: number;
  hitRatePct: number | null;
  role: string;
  connectedSlaves: number;
  aofEnabled: boolean;
  rdbLastSaveStatus: string;
  totalKeys: number;
  keyspaceDbs: RedisKeyspaceDbStat[];
  sections: Record<string, Array<{ property: string; value: string }>>;
}

export interface RedisCreateKeyDraft {
  key: string;
  keyType: Exclude<RedisKeyType, 'other'>;
  ttlSeconds: number | null;
  stringValue?: string;
  hashEntries?: Array<{ field: string; value: string }>;
  listItems?: string[];
  setMembers?: string[];
  zsetMembers?: Array<{ member: string; score: string }>;
  streamFields?: Array<{ field: string; value: string }>;
  streamId?: string;
}

export function normalizeRedisKeyType(raw?: string | null): RedisKeyType {
  const s = (raw ?? '').trim().toLowerCase();
  if (s === 'string' || s === 'str') return 'string';
  if (s === 'hash') return 'hash';
  if (s === 'list') return 'list';
  if (s === 'set') return 'set';
  if (s === 'zset' || s === 'sortedset') return 'zset';
  if (s === 'stream') return 'stream';
  return 'other';
}

export function redisTypeBadgeLabel(kind: RedisKeyType): string {
  switch (kind) {
    case 'string':
      return 'STR';
    case 'hash':
      return 'HASH';
    case 'list':
      return 'LIST';
    case 'set':
      return 'SET';
    case 'zset':
      return 'ZSET';
    case 'stream':
      return 'STREAM';
    default:
      return 'KEY';
  }
}

export function formatRedisTtl(ttlSec: number | null | undefined): string {
  if (ttlSec === null || ttlSec === undefined || !Number.isFinite(ttlSec)) return '-';
  const n = Math.floor(ttlSec);
  if (n === -1) return '永久';
  if (n <= -2) return '已过期';
  if (n < 60) return `${n}s`;
  const days = Math.floor(n / 86400);
  const hours = Math.floor((n % 86400) / 3600);
  const mins = Math.floor((n % 3600) / 60);
  const secs = n % 60;
  if (days > 0) return `${days}d ${hours}h ${mins}m`;
  if (hours > 0) return `${hours}h ${mins}m ${secs}s`;
  return `${mins}m ${secs}s`;
}

export function formatRedisUptime(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) return '-';
  const s = Math.floor(seconds);
  const days = Math.floor(s / 86400);
  const hours = Math.floor((s % 86400) / 3600);
  const mins = Math.floor((s % 3600) / 60);
  if (days > 0) return `${days} 天 ${hours} 小时`;
  if (hours > 0) return `${hours} 小时 ${mins} 分钟`;
  return `${mins} 分钟`;
}

export function formatRedisBytes(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || !Number.isFinite(bytes) || bytes < 0) return '-';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export function formatRedisHexDump(text: string, maxBytes = 4096): string {
  const encoder = new TextEncoder();
  const full = encoder.encode(text ?? '');
  const truncated = full.length > maxBytes;
  const slice = truncated ? full.subarray(0, maxBytes) : full;
  if (slice.length === 0) return '(empty 0 bytes)';

  const lines: string[] = [];
  for (let offset = 0; offset < slice.length; offset += 16) {
    const chunk = slice.subarray(offset, Math.min(offset + 16, slice.length));
    const addr = offset.toString(16).padStart(8, '0');
    const hexLeft: string[] = [];
    const hexRight: string[] = [];
    let ascii = '';
    for (let i = 0; i < 16; i += 1) {
      if (i < chunk.length) {
        const b = chunk[i];
        const h = b.toString(16).padStart(2, '0');
        if (i < 8) hexLeft.push(h);
        else hexRight.push(h);
        ascii += b >= 0x20 && b <= 0x7e ? String.fromCharCode(b) : '.';
      } else {
        if (i < 8) hexLeft.push('  ');
        else hexRight.push('  ');
      }
    }
    lines.push(`${addr}  ${hexLeft.join(' ')}  ${hexRight.join(' ')}  |${ascii}|`);
  }
  if (truncated) {
    lines.push(`... (已截断显示前 ${maxBytes} 字节，总计 ${full.length} 字节)`);
  }
  return lines.join('\n');
}

export function tryParseRedisJson(raw: string): RedisJsonParseResult {
  const trimmed = (raw ?? '').trim();
  if (!trimmed) {
    return { ok: false, isStructured: false, error: '空内容' };
  }
  try {
    const parsed = JSON.parse(trimmed);
    const isStructured = parsed !== null && typeof parsed === 'object';
    return {
      ok: true,
      isStructured,
      value: parsed,
      pretty: JSON.stringify(parsed, null, 2),
      compact: JSON.stringify(parsed),
    };
  } catch (err) {
    return {
      ok: false,
      isStructured: false,
      error: err instanceof Error ? err.message : String(err),
    };
  }
}

export function flattenJsonTree(
  rootValue: unknown,
  expandedPaths: ReadonlySet<string>,
  searchQuery = '',
  maxNodes = 1500,
): JsonTreeRow[] {
  const out: JsonTreeRow[] = [];
  const q = searchQuery.trim().toLowerCase();

  function classifyKind(v: unknown): JsonTreeRow['kind'] {
    if (v === null) return 'null';
    if (Array.isArray(v)) return 'array';
    const t = typeof v;
    if (t === 'object') return 'object';
    if (t === 'number') return 'number';
    if (t === 'boolean') return 'boolean';
    return 'string';
  }

  function visit(val: unknown, path: string, keyLabel: string, depth: number) {
    if (out.length >= maxNodes) return;
    const kind = classifyKind(val);
    if (kind === 'object' || kind === 'array') {
      const entries: Array<[string, unknown]> =
        kind === 'array'
          ? (val as unknown[]).map((item, idx) => [`[${idx}]`, item])
          : Object.entries(val as Record<string, unknown>);
      const isExpanded = depth === 0 || expandedPaths.has(path) || q.length > 0;
      const preview =
        kind === 'array' ? `Array(${entries.length})` : `Object(${entries.length} keys)`;
      const row: JsonTreeRow = {
        path,
        keyLabel,
        depth,
        kind,
        preview,
        valueText: preview,
        isExpandable: entries.length > 0,
        isExpanded,
        childCount: entries.length,
      };
      const startIdx = out.length;
      out.push(row);
      if (isExpanded) {
        for (const [childKey, childVal] of entries) {
          if (out.length >= maxNodes) break;
          const childPath = path ? `${path}.${childKey}` : childKey;
          visit(childVal, childPath, childKey, depth + 1);
        }
      }
      if (q && out.length === startIdx + 1) {
        const selfMatch =
          keyLabel.toLowerCase().includes(q) || preview.toLowerCase().includes(q);
        if (!selfMatch) {
          out.pop();
        }
      }
      return;
    }

    const valueText =
      kind === 'null'
        ? 'null'
        : kind === 'string'
          ? JSON.stringify(val)
          : String(val);
    if (q) {
      const matched =
        keyLabel.toLowerCase().includes(q) || valueText.toLowerCase().includes(q);
      if (!matched) return;
    }
    out.push({
      path,
      keyLabel,
      depth,
      kind,
      preview: valueText,
      valueText,
      isExpandable: false,
      isExpanded: false,
      childCount: 0,
    });
  }

  visit(rootValue, '$', 'root', 0);
  return out;
}

export function parseRedisStreamEntryTime(entryId: string): string {
  const trimmed = (entryId ?? '').trim();
  const dashIdx = trimmed.indexOf('-');
  const msStr = dashIdx >= 0 ? trimmed.slice(0, dashIdx) : trimmed;
  if (!/^\d{10,16}$/.test(msStr)) return '-';
  const ms = Number(msStr);
  if (!Number.isFinite(ms) || ms <= 0) return '-';
  const d = new Date(ms);
  if (Number.isNaN(d.getTime())) return '-';
  const pad = (n: number, len = 2) => String(n).padStart(len, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`;
}

export function parseRedisInfoRows(
  rows: Array<Record<string, unknown>>,
): RedisServerOverview {
  const flat: Record<string, string> = {};
  const sections: Record<string, Array<{ property: string; value: string }>> = {};
  const keyspaceDbs: RedisKeyspaceDbStat[] = [];

  for (const r of rows) {
    const sec = String(r.section ?? 'Server').trim() || 'Server';
    const prop = String(r.property ?? '').trim();
    const val = String(r.value ?? '').trim();
    if (!prop) continue;
    flat[prop] = val;
    if (!sections[sec]) sections[sec] = [];
    sections[sec].push({ property: prop, value: val });

    const dbMatch = prop.match(/^db(\d+)$/i);
    if (dbMatch && (sec.toLowerCase() === 'keyspace' || val.includes('keys='))) {
      const dbIndex = Number(dbMatch[1]);
      const keysM = val.match(/keys=(\d+)/);
      const expM = val.match(/expires=(\d+)/);
      const avgM = val.match(/avg_ttl=(\d+)/);
      keyspaceDbs.push({
        db: `db${dbIndex}`,
        dbIndex,
        keys: keysM ? Number(keysM[1]) : 0,
        expires: expM ? Number(expM[1]) : 0,
        avgTtlMs: avgM ? Number(avgM[1]) : 0,
      });
    }
  }

  keyspaceDbs.sort((a, b) => a.dbIndex - b.dbIndex);

  const num = (k: string) => {
    const n = Number(flat[k]);
    return Number.isFinite(n) ? n : 0;
  };

  const uptimeSeconds = num('uptime_in_seconds');
  const hits = num('keyspace_hits');
  const misses = num('keyspace_misses');
  const hitRatePct = hits + misses > 0 ? Number(((hits / (hits + misses)) * 100).toFixed(2)) : null;
  const usedMemBytes = num('used_memory');
  const maxMemBytes = num('maxmemory');
  const totalKeys = keyspaceDbs.reduce((acc, d) => acc + d.keys, 0);

  return {
    version: flat.redis_version || '-',
    mode: flat.redis_mode || 'standalone',
    os: flat.os || '-',
    uptimeSeconds,
    uptimeLabel: formatRedisUptime(uptimeSeconds),
    connectedClients: num('connected_clients'),
    blockedClients: num('blocked_clients'),
    maxClients: num('maxclients'),
    usedMemoryBytes: usedMemBytes,
    usedMemoryHuman: flat.used_memory_human || formatRedisBytes(usedMemBytes),
    usedMemoryPeakHuman: flat.used_memory_peak_human || formatRedisBytes(num('used_memory_peak')),
    maxMemoryBytes: maxMemBytes,
    maxMemoryHuman:
      maxMemBytes > 0 ? flat.maxmemory_human || formatRedisBytes(maxMemBytes) : '不限',
    memFragmentationRatio: flat.mem_fragmentation_ratio || '-',
    opsPerSec: num('instantaneous_ops_per_sec'),
    totalCommandsProcessed: num('total_commands_processed'),
    keyspaceHits: hits,
    keyspaceMisses: misses,
    hitRatePct,
    role: flat.role || 'master',
    connectedSlaves: num('connected_slaves'),
    aofEnabled: flat.aof_enabled === '1',
    rdbLastSaveStatus: flat.rdb_last_bgsave_status || '-',
    totalKeys,
    keyspaceDbs,
    sections,
  };
}

// ==================== Production-Safe Incremental Redis Command Builders ====================

export function buildRedisScanCommand(
  cursor = '0',
  pattern = '*',
  count = 200,
  typeFilter?: RedisKeyType | 'all',
): string {
  const safeCursor = /^\d+$/.test(cursor.trim()) ? cursor.trim() : '0';
  const safePattern = pattern.trim() || '*';
  const safeCount = Math.max(10, Math.min(2000, Math.floor(count || 200)));
  let cmd = `SCAN ${safeCursor} MATCH ${quoteRedisToken(safePattern)} COUNT ${safeCount}`;
  if (typeFilter && typeFilter !== 'all' && typeFilter !== 'other') {
    cmd += ` TYPE ${typeFilter}`;
  }
  return cmd;
}

export function buildRedisStringSaveCommand(
  key: string,
  value: string,
  ttlSeconds?: number | null,
): string {
  const qk = quoteRedisToken(key.trim());
  const qv = quoteRedisToken(value);
  if (ttlSeconds !== null && ttlSeconds !== undefined && Number.isFinite(ttlSeconds) && ttlSeconds > 0) {
    return `SET ${qk} ${qv} EX ${Math.floor(ttlSeconds)}`;
  }
  return `SET ${qk} ${qv}`;
}

export function buildRedisTtlCommand(key: string, ttlSeconds: number): string {
  const qk = quoteRedisToken(key.trim());
  if (!Number.isFinite(ttlSeconds) || ttlSeconds < 0) {
    return `PERSIST ${qk}`;
  }
  return `EXPIRE ${qk} ${Math.max(1, Math.floor(ttlSeconds))}`;
}

export function buildRedisRenameCommand(oldKey: string, newKey: string): string {
  return `RENAME ${quoteRedisToken(oldKey.trim())} ${quoteRedisToken(newKey.trim())}`;
}

export function buildRedisDeleteCommand(key: string, nonBlocking = true): string {
  return `${nonBlocking ? 'UNLINK' : 'DEL'} ${quoteRedisToken(key.trim())}`;
}

export function buildRedisHashUpsertCommands(
  key: string,
  field: string,
  value: string,
  originalField?: string,
): string[] {
  const qk = quoteRedisToken(key.trim());
  const cmds: string[] = [`HSET ${qk} ${quoteRedisToken(field)} ${quoteRedisToken(value)}`];
  if (originalField !== undefined && originalField !== field) {
    cmds.push(`HDEL ${qk} ${quoteRedisToken(originalField)}`);
  }
  return cmds;
}

export function buildRedisHashDeleteCommand(key: string, field: string): string {
  return `HDEL ${quoteRedisToken(key.trim())} ${quoteRedisToken(field)}`;
}

export function buildRedisListEditCommand(key: string, index: number, value: string): string {
  const idx = Math.max(0, Math.floor(index));
  return `LSET ${quoteRedisToken(key.trim())} ${idx} ${quoteRedisToken(value)}`;
}

export function buildRedisListPushCommand(
  key: string,
  value: string,
  direction: 'head' | 'tail' = 'tail',
): string {
  const op = direction === 'head' ? 'LPUSH' : 'RPUSH';
  return `${op} ${quoteRedisToken(key.trim())} ${quoteRedisToken(value)}`;
}

export function buildRedisListRemoveCommand(key: string, value: string, count = 1): string {
  return `LREM ${quoteRedisToken(key.trim())} ${Math.trunc(count)} ${quoteRedisToken(value)}`;
}

export function buildRedisSetAddCommand(key: string, member: string): string {
  return `SADD ${quoteRedisToken(key.trim())} ${quoteRedisToken(member)}`;
}

export function buildRedisSetRemoveCommand(key: string, member: string): string {
  return `SREM ${quoteRedisToken(key.trim())} ${quoteRedisToken(member)}`;
}

export function buildRedisSetReplaceCommands(
  key: string,
  oldMember: string,
  newMember: string,
): string[] {
  const qk = quoteRedisToken(key.trim());
  if (oldMember === newMember) return [];
  return [
    `SREM ${qk} ${quoteRedisToken(oldMember)}`,
    `SADD ${qk} ${quoteRedisToken(newMember)}`,
  ];
}

export function buildRedisZsetUpsertCommands(
  key: string,
  member: string,
  score: string | number,
  originalMember?: string,
): string[] {
  const qk = quoteRedisToken(key.trim());
  const parsed = Number(score);
  const safeScore = Number.isFinite(parsed) ? String(parsed) : '0';
  const cmds: string[] = [`ZADD ${qk} ${safeScore} ${quoteRedisToken(member)}`];
  if (originalMember !== undefined && originalMember !== member) {
    cmds.push(`ZREM ${qk} ${quoteRedisToken(originalMember)}`);
  }
  return cmds;
}

export function buildRedisZsetDeleteCommand(key: string, member: string): string {
  return `ZREM ${quoteRedisToken(key.trim())} ${quoteRedisToken(member)}`;
}

export function buildRedisStreamAddCommand(
  key: string,
  fields: Array<{ field: string; value: string }>,
  entryId = '*',
): string {
  const valid = fields.filter((f) => f.field.trim().length > 0);
  if (valid.length === 0) return '';
  const safeId = entryId.trim() || '*';
  const pairs = valid.flatMap((f) => [quoteRedisToken(f.field.trim()), quoteRedisToken(f.value)]);
  return `XADD ${quoteRedisToken(key.trim())} ${safeId} ${pairs.join(' ')}`;
}

export function buildRedisStreamDeleteCommand(key: string, entryId: string): string {
  return `XDEL ${quoteRedisToken(key.trim())} ${quoteRedisToken(entryId.trim())}`;
}

export function buildRedisCreateKeyCommands(draft: RedisCreateKeyDraft): string[] {
  const key = draft.key.trim();
  if (!key) return [];
  const qk = quoteRedisToken(key);
  const cmds: string[] = [];

  if (draft.keyType === 'string') {
    cmds.push(buildRedisStringSaveCommand(key, draft.stringValue ?? '', draft.ttlSeconds));
    return cmds;
  }

  if (draft.keyType === 'hash') {
    const valid = (draft.hashEntries ?? []).filter((e) => e.field.trim().length > 0);
    if (valid.length === 0) return [];
    const args = valid.flatMap((e) => [quoteRedisToken(e.field.trim()), quoteRedisToken(e.value)]);
    cmds.push(`HSET ${qk} ${args.join(' ')}`);
  } else if (draft.keyType === 'list') {
    const valid = (draft.listItems ?? []).filter((v) => v.length > 0);
    if (valid.length === 0) return [];
    cmds.push(`RPUSH ${qk} ${valid.map((v) => quoteRedisToken(v)).join(' ')}`);
  } else if (draft.keyType === 'set') {
    const valid = (draft.setMembers ?? []).filter((v) => v.length > 0);
    if (valid.length === 0) return [];
    cmds.push(`SADD ${qk} ${valid.map((v) => quoteRedisToken(v)).join(' ')}`);
  } else if (draft.keyType === 'zset') {
    const valid = (draft.zsetMembers ?? []).filter((e) => e.member.trim().length > 0);
    if (valid.length === 0) return [];
    const args = valid.flatMap((e) => {
      const s = Number(e.score);
      return [Number.isFinite(s) ? String(s) : '0', quoteRedisToken(e.member)];
    });
    cmds.push(`ZADD ${qk} ${args.join(' ')}`);
  } else if (draft.keyType === 'stream') {
    const xadd = buildRedisStreamAddCommand(key, draft.streamFields ?? [], draft.streamId || '*');
    if (!xadd) return [];
    cmds.push(xadd);
  }

  if (draft.ttlSeconds !== null && draft.ttlSeconds !== undefined && Number.isFinite(draft.ttlSeconds) && draft.ttlSeconds > 0) {
    cmds.push(`EXPIRE ${qk} ${Math.floor(draft.ttlSeconds)}`);
  }
  return cmds;
}
