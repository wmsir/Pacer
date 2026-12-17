import test from 'node:test';
import assert from 'node:assert/strict';
import {
  detectDocFormat,
  extractCommentSummaryFromSql,
  formatSqlDocEntry,
  mergeDocContent,
} from '../src/utils/sqlDocArchive.ts';

test('detectDocFormat classifies markdown, sql, and text paths accurately', () => {
  assert.equal(detectDocFormat('C:/notes/policy-queries.md'), 'markdown');
  assert.equal(detectDocFormat('/tmp/archive.MARKDOWN'), 'markdown');
  assert.equal(detectDocFormat('/tmp/uat_checks.sql'), 'sql');
  assert.equal(detectDocFormat('/tmp/memo.txt'), 'text');
});

test('extractCommentSummaryFromSql extracts inline and block comments without matching string literals', () => {
  const sql =
    "select * from PLC_TARIFF_POLICY_MESSAGE where status in ('0','9') -- 只取“未报送(0)”和特定(9)的记录\nand note != '-- not a comment'";
  const summary = extractCommentSummaryFromSql(sql);
  assert.equal(summary, '只取“未报送(0)”和特定(9)的记录');
});

test('formatSqlDocEntry produces runnable Markdown with description, metadata, and safe fence', () => {
  const out = formatSqlDocEntry(
    {
      sql: "select * from PLC_TARIFF_POLICY_MESSAGE where status in ('0','9')",
      title: '排查未报送费率保单',
      description: '用于核对 UAT 环境未报送(0)及特定(9)状态的保单报文',
      projectName: '核心承保UAT',
      profileName: 'policy_uat',
      database: 'policy_d01',
      timestamp: '2026-12-17 16:39:21',
      durationMs: 199,
      success: true,
      includeMeta: true,
    },
    'markdown',
  );
  assert.ok(out.includes('## 排查未报送费率保单'));
  assert.ok(out.includes('> 用于核对 UAT 环境未报送(0)及特定(9)状态的保单报文'));
  assert.ok(out.includes('核心承保UAT · policy_uat / policy_d01'));
  assert.ok(out.includes('```sql\nselect * from PLC_TARIFF_POLICY_MESSAGE'));
});

test('formatSqlDocEntry formats .sql files with clean SQL comments and trailing semicolon', () => {
  const out = formatSqlDocEntry(
    {
      sql: 'SELECT COUNT(*) FROM orders',
      title: '订单总量统计',
      description: '第一行说明\n第二行说明',
      includeMeta: false,
    },
    'sql',
  );
  assert.ok(out.includes('-- 标题：订单总量统计'));
  assert.ok(out.includes('-- 说明：第一行说明'));
  assert.ok(out.includes('--       第二行说明'));
  assert.ok(out.endsWith('SELECT COUNT(*) FROM orders;'));
});

test('mergeDocContent adds H1 for new markdown, preserves H1 on prepend, and preserves CRLF', () => {
  const entry1 = formatSqlDocEntry({ sql: 'SELECT 1', title: '记录一', includeMeta: false }, 'markdown');
  const created = mergeDocContent('', entry1, {
    format: 'markdown',
    filePath: 'D:\\docs\\核心承保常用SQL.md',
    position: 'append',
    lineEnding: 'LF',
  });
  assert.ok(created.startsWith('# 核心承保常用SQL\n\n## 记录一'));

  const entry2 = formatSqlDocEntry({ sql: 'SELECT 2', title: '记录二', includeMeta: false }, 'markdown');
  const prepended = mergeDocContent(created, entry2, {
    format: 'markdown',
    filePath: 'D:\\docs\\核心承保常用SQL.md',
    position: 'prepend',
    lineEnding: 'CRLF',
  });
  assert.ok(prepended.startsWith('# 核心承保常用SQL\r\n\r\n## 记录二'));
  assert.ok(prepended.indexOf('## 记录二') < prepended.indexOf('## 记录一'));
});
