import test from 'node:test';
import assert from 'node:assert/strict';

import {
  buildRedisCreateKeyCommands,
  buildRedisHashDeleteCommand,
  buildRedisHashUpsertCommands,
  buildRedisListEditCommand,
  buildRedisListPushCommand,
  buildRedisScanCommand,
  buildRedisSetReplaceCommands,
  buildRedisStreamAddCommand,
  buildRedisStringSaveCommand,
  buildRedisTtlCommand,
  buildRedisZsetUpsertCommands,
  flattenJsonTree,
  formatRedisBytes,
  formatRedisHexDump,
  formatRedisTtl,
  parseRedisInfoRows,
  parseRedisStreamEntryTime,
  tryParseRedisJson,
} from '../src/utils/redisVisual.ts';

test('formatRedisTtl and formatRedisBytes format human-readable metrics', () => {
  assert.equal(formatRedisTtl(-1), '永久');
  assert.equal(formatRedisTtl(-2), '已过期');
  assert.equal(formatRedisTtl(45), '45s');
  assert.equal(formatRedisTtl(125), '2m 5s');
  assert.equal(formatRedisTtl(3665), '1h 1m 5s');
  assert.equal(formatRedisTtl(90061), '1d 1h 1m');

  assert.equal(formatRedisBytes(512), '512 B');
  assert.equal(formatRedisBytes(2048), '2.0 KB');
  assert.equal(formatRedisBytes(1024 * 1024 * 2.5), '2.50 MB');
  assert.equal(formatRedisBytes(null), '-');
});

test('tryParseRedisJson and flattenJsonTree expand structured JSON cleanly', () => {
  const parsed = tryParseRedisJson('{"user":{"id":101,"name":"Alice"},"tags":["vip","pro"]}');
  assert.equal(parsed.ok, true);
  assert.equal(parsed.isStructured, true);

  const collapsed = flattenJsonTree(parsed.value, new Set());
  assert.equal(collapsed.length, 3); // root + user + tags
  assert.equal(collapsed[0].preview, 'Object(2 keys)');

  const expanded = flattenJsonTree(parsed.value, new Set(['$.user', '$.tags']));
  assert.equal(expanded.length, 7);
  assert.ok(expanded.some((r) => r.path === '$.user.name' && r.valueText === '"Alice"'));
  assert.ok(expanded.some((r) => r.path === '$.tags.[0]' && r.valueText === '"vip"'));

  const filtered = flattenJsonTree(parsed.value, new Set(), 'alice');
  assert.ok(filtered.some((r) => r.path === '$.user.name'));
  assert.ok(!filtered.some((r) => r.path === '$.tags.[0]'));
});

test('formatRedisHexDump emits canonical offset, hex bytes, and ASCII gutter', () => {
  const dump = formatRedisHexDump('{"ok":true}');
  assert.match(dump, /^00000000\s+7b 22 6f 6b 22 3a 74 72\s+75 65 7d/);
  assert.ok(dump.includes('|\{"ok":true\}|') || dump.includes('|{"ok":true}|'));
});

test('parseRedisInfoRows computes hit rate, memory, and sorted keyspace db stats', () => {
  const overview = parseRedisInfoRows([
    { section: 'Server', property: 'redis_version', value: '7.2.5' },
    { section: 'Server', property: 'redis_mode', value: 'standalone' },
    { section: 'Server', property: 'uptime_in_seconds', value: '172800' },
    { section: 'Clients', property: 'connected_clients', value: '24' },
    { section: 'Memory', property: 'used_memory', value: '10485760' },
    { section: 'Memory', property: 'used_memory_human', value: '10.00M' },
    { section: 'Memory', property: 'maxmemory', value: '0' },
    { section: 'Stats', property: 'instantaneous_ops_per_sec', value: '1420' },
    { section: 'Stats', property: 'keyspace_hits', value: '900' },
    { section: 'Stats', property: 'keyspace_misses', value: '100' },
    { section: 'Keyspace', property: 'db2', value: 'keys=50,expires=5,avg_ttl=12000' },
    { section: 'Keyspace', property: 'db0', value: 'keys=1200,expires=300,avg_ttl=60000' },
  ]);

  assert.equal(overview.version, '7.2.5');
  assert.equal(overview.uptimeLabel, '2 天 0 小时');
  assert.equal(overview.hitRatePct, 90);
  assert.equal(overview.maxMemoryHuman, '不限');
  assert.equal(overview.totalKeys, 1250);
  assert.deepEqual(
    overview.keyspaceDbs.map((d) => d.db),
    ['db0', 'db2'],
  );
  assert.equal(overview.keyspaceDbs[0].keys, 1200);
});

test('incremental Redis mutation builders never emit destructive DEL rewrites', () => {
  assert.equal(
    buildRedisStringSaveCommand('user:1', '{"name":"Bob"}', 300),
    'SET user:1 "{\\"name\\":\\"Bob\\"}" EX 300',
  );
  assert.equal(buildRedisStringSaveCommand('user:1', 'hello', -1), 'SET user:1 hello');

  assert.equal(buildRedisTtlCommand('user:1', -1), 'PERSIST user:1');
  assert.equal(buildRedisTtlCommand('user:1', 60), 'EXPIRE user:1 60');

  assert.deepEqual(buildRedisHashUpsertCommands('h:1', 'role', 'admin'), [
    'HSET h:1 role admin',
  ]);
  assert.deepEqual(buildRedisHashUpsertCommands('h:1', 'new_field', 'v', 'old_field'), [
    'HSET h:1 new_field v',
    'HDEL h:1 old_field',
  ]);
  assert.equal(buildRedisHashDeleteCommand('h:1', 'role'), 'HDEL h:1 role');

  assert.equal(buildRedisListEditCommand('q:jobs', 2, 'done'), 'LSET q:jobs 2 done');
  assert.equal(buildRedisListPushCommand('q:jobs', 'first', 'head'), 'LPUSH q:jobs first');

  assert.deepEqual(buildRedisSetReplaceCommands('s:tags', 'old', 'new'), [
    'SREM s:tags old',
    'SADD s:tags new',
  ]);

  assert.deepEqual(buildRedisZsetUpsertCommands('z:rank', 'alice', '99.5'), [
    'ZADD z:rank 99.5 alice',
  ]);
  assert.deepEqual(buildRedisZsetUpsertCommands('z:rank', 'alice2', '99.5', 'alice'), [
    'ZADD z:rank 99.5 alice2',
    'ZREM z:rank alice',
  ]);

  assert.equal(
    buildRedisStreamAddCommand('stream:events', [
      { field: 'event', value: 'paid' },
      { field: 'amount', value: '88' },
    ]),
    'XADD stream:events * event paid amount 88',
  );

  assert.equal(
    buildRedisScanCommand('128', 'user:*', 200, 'hash'),
    'SCAN 128 MATCH user:* COUNT 200 TYPE hash',
  );
  assert.equal(
    buildRedisScanCommand('0', '*', 100, 'all'),
    'SCAN 0 MATCH * COUNT 100',
  );

  const createdStream = buildRedisCreateKeyCommands({
    key: 'stream:orders',
    keyType: 'stream',
    ttlSeconds: 3600,
    streamFields: [{ field: 'orderId', value: 'O-1' }],
  });
  assert.deepEqual(createdStream, [
    'XADD stream:orders * orderId O-1',
    'EXPIRE stream:orders 3600',
  ]);
});

test('parseRedisStreamEntryTime decodes millisecond prefix safely', () => {
  const formatted = parseRedisStreamEntryTime('1700000000000-0');
  assert.match(formatted, /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.000$/);
  assert.equal(parseRedisStreamEntryTime('invalid'), '-');
});

test('multi-line JSON string values escape newlines safely for single-line Redis dispatch', () => {
  const multiline = '{\n  "msg": "line1\\nline2",\n  "tab": "\t"\n}';
  const cmd = buildRedisStringSaveCommand('cfg:app', multiline, -1);
  assert.ok(!cmd.includes('\n'), 'command must stay single-line');
  assert.ok(cmd.includes('\\n'), 'newlines must be backslash-escaped');
  assert.ok(cmd.includes('\\t'), 'tabs must be backslash-escaped');
});
