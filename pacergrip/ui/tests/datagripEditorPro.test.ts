import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { EditorState } from '@codemirror/state';

import {
  SQL_FUNCTION_SIGNATURES,
  SQL_POSTFIX_TEMPLATES,
  buildPostfixCompletions,
  createInitialVimState,
  createVimModeExtension,
  extractExecutableRangesAtOffset,
  getFunctionParameterInfoAtOffset,
  lookupSqlFunctionSignature,
  stepVimKey,
  type VimInternalState,
  type VimMode,
} from '../src/utils/datagripEditorIntel.ts';

import {
  analyzeSqlDiagnostics,
  convertCommaJoinToInnerJoin,
  findClosestColumnMatch,
  formatEmbeddedJsonAtOffset,
  getSqlIntentionActions,
  levenshteinDistance,
  mergeConsecutiveInserts,
  qualifyAllColumns,
  resolveDbSymbolAtOffset,
  unqualifyRedundantColumns,
  wrapWithSelectCount,
} from '../src/utils/sqlDiagnostics.ts';

import {
  MAX_INLAY_HINT_LABEL_LEN,
  formatInsertInlayLabel,
  parseInsertStatements,
} from '../src/utils/insertHints.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const uiRoot = path.resolve(__dirname, '..');

function runVimSequence(
  initialDoc: string,
  initialPos: number,
  keys: string[],
): { doc: string; anchor: number; head: number; vim: VimInternalState; undoCount: number } {
  let doc = initialDoc;
  let anchor = initialPos;
  let head = initialPos;
  let vim = createInitialVimState();
  let undoCount = 0;

  for (const key of keys) {
    const selFrom = Math.min(anchor, head);
    const selTo = Math.max(anchor, head);
    const res = stepVimKey(doc, selFrom, selTo, head, key, vim);
    vim = res.nextVim;
    if (res.triggerUndo) {
      undoCount += 1;
      continue;
    }
    if (res.changes) {
      doc = doc.slice(0, res.changes.from) + res.changes.insert + doc.slice(res.changes.to);
    }
    if (res.selection) {
      anchor = Math.max(0, Math.min(res.selection.anchor, doc.length));
      head = Math.max(0, Math.min(res.selection.head, doc.length));
    }
  }

  return { doc, anchor, head, vim, undoCount };
}

// ==================== 1. Nested Subquery / CTE Smart Execution Range Selector ====================

test('extractExecutableRangesAtOffset extracts nested subqueries from innermost to outermost', () => {
  const sql = `SELECT *
FROM (
  SELECT user_id, total
  FROM (
    SELECT user_id, SUM(amount) AS total FROM orders GROUP BY user_id
  ) inner_agg
  WHERE total > 100
) outer_sub;`;

  const offset = sql.indexOf('SUM(amount)');
  const ranges = extractExecutableRangesAtOffset(sql, offset);

  assert.equal(ranges.length, 3);
  assert.equal(ranges[0].kind, 'inner_subquery');
  assert.equal(ranges[1].kind, 'inner_subquery');
  assert.equal(ranges[2].kind, 'top_statement');
  assert.ok(ranges[0].executableSql.startsWith('SELECT user_id, SUM(amount)'));
  assert.ok(ranges[1].executableSql.startsWith('SELECT user_id, total'));
  assert.ok(ranges[0].to - ranges[0].from < ranges[1].to - ranges[1].from);
  assert.ok(ranges[1].to - ranges[1].from < ranges[2].to - ranges[2].from);
});

test('extractExecutableRangesAtOffset auto-prepends transitive CTE dependencies when cursor is in a CTE body', () => {
  const sql = `WITH
  paid_orders AS (SELECT id, user_id, amount FROM orders WHERE status = 'PAID'),
  user_totals AS (SELECT user_id, SUM(amount) AS total FROM paid_orders GROUP BY user_id),
  vip_users AS (SELECT u.name, ut.total FROM users u JOIN user_totals ut ON ut.user_id = u.id)
SELECT * FROM vip_users ORDER BY total DESC;`;

  // Cursor inside `vip_users` -> depends transitively on `paid_orders` and `user_totals`
  const vipOffset = sql.indexOf('JOIN user_totals');
  const vipRanges = extractExecutableRangesAtOffset(sql, vipOffset);
  assert.equal(vipRanges.length, 2);
  assert.equal(vipRanges[0].kind, 'cte_body');
  assert.equal(vipRanges[0].cteName, 'vip_users');
  assert.deepEqual(vipRanges[0].dependencyCtes, ['paid_orders', 'user_totals']);
  assert.ok(vipRanges[0].executableSql.startsWith('WITH paid_orders AS'));
  assert.ok(vipRanges[0].executableSql.includes('user_totals AS'));
  assert.ok(vipRanges[0].executableSql.endsWith('SELECT u.name, ut.total FROM users u JOIN user_totals ut ON ut.user_id = u.id'));

  // Cursor inside `paid_orders` -> no prior dependencies, executes bare inner SELECT
  const baseOffset = sql.indexOf("status = 'PAID'");
  const baseRanges = extractExecutableRangesAtOffset(sql, baseOffset);
  assert.equal(baseRanges[0].kind, 'cte_body');
  assert.equal(baseRanges[0].dependencyCtes, undefined);
  assert.equal(
    baseRanges[0].executableSql,
    "SELECT id, user_id, amount FROM orders WHERE status = 'PAID'",
  );
});

test('extractExecutableRangesAtOffset orders inner_subquery -> cte_body -> top_statement -> full_script for multi-statement scripts', () => {
  const sql = `SELECT 1;
WITH recent AS (
  SELECT * FROM (SELECT id, user_id FROM orders WHERE amount > 50) s
)
SELECT * FROM recent;`;

  const offset = sql.indexOf('amount > 50');
  const ranges = extractExecutableRangesAtOffset(sql, offset);
  assert.deepEqual(
    ranges.map((r) => r.kind),
    ['inner_subquery', 'cte_body', 'top_statement', 'full_script'],
  );
  assert.equal(ranges[0].executableSql, 'SELECT id, user_id FROM orders WHERE amount > 50');
  assert.ok(ranges[3].label.includes('2 条语句'));
});

test('extractExecutableRangesAtOffset returns single candidate for plain single-level statement', () => {
  const sql = 'SELECT id, name FROM users WHERE id = 1;';
  const ranges = extractExecutableRangesAtOffset(sql, 12);
  assert.equal(ranges.length, 1);
  assert.equal(ranges[0].kind, 'top_statement');
  assert.equal(ranges[0].executableSql, 'SELECT id, name FROM users WHERE id = 1');
});

// ==================== 2. Postfix Templates Completion Engine ====================

test('buildPostfixCompletions expands all 12 core DataGrip postfix templates with accurate cursor offsets', () => {
  assert.equal(SQL_POSTFIX_TEMPLATES.length, 12);

  const cases: Array<{ input: string; trigger: string; expected: string; expectedCursor: number }> = [
    { input: 'orders.sel', trigger: 'sel', expected: 'SELECT * FROM orders WHERE ', expectedCursor: 'SELECT * FROM orders WHERE '.length },
    { input: 'orders.cnt', trigger: 'cnt', expected: 'SELECT COUNT(*) FROM orders', expectedCursor: 'SELECT COUNT(*) FROM orders'.length },
    { input: 'orders.dist', trigger: 'dist', expected: 'SELECT DISTINCT  FROM orders', expectedCursor: 'SELECT DISTINCT '.length },
    { input: 'user_id.nn', trigger: 'nn', expected: 'user_id IS NOT NULL', expectedCursor: 'user_id IS NOT NULL'.length },
    { input: 'user_id.null', trigger: 'null', expected: 'user_id IS NULL', expectedCursor: 'user_id IS NULL'.length },
    { input: 'created_at.ord', trigger: 'ord', expected: 'ORDER BY created_at', expectedCursor: 'ORDER BY created_at'.length },
    { input: 'created_at.desc', trigger: 'desc', expected: 'ORDER BY created_at DESC', expectedCursor: 'ORDER BY created_at DESC'.length },
    { input: 'status.grp', trigger: 'grp', expected: 'GROUP BY status', expectedCursor: 'GROUP BY status'.length },
    { input: 'orders.wh', trigger: 'wh', expected: 'SELECT * FROM orders WHERE ', expectedCursor: 'SELECT * FROM orders WHERE '.length },
    { input: 'orders.ins', trigger: 'ins', expected: 'INSERT INTO orders () VALUES ()', expectedCursor: 'INSERT INTO orders ('.length },
    { input: 'orders.upd', trigger: 'upd', expected: 'UPDATE orders SET  WHERE ', expectedCursor: 'UPDATE orders SET '.length },
    { input: 'orders.del', trigger: 'del', expected: 'DELETE FROM orders WHERE ', expectedCursor: 'DELETE FROM orders WHERE '.length },
  ];

  for (const c of cases) {
    const list = buildPostfixCompletions(c.input, c.input.length);
    const hit = list.find((item) => item.trigger === c.trigger);
    assert.ok(hit, `Expected postfix "${c.trigger}" for "${c.input}"`);
    assert.equal(hit.replaceFrom, 0);
    assert.equal(hit.replaceTo, c.input.length);
    assert.equal(hit.insertText, c.expected);
    assert.equal(hit.cursorOffset, c.expectedCursor);
  }
});

test('buildPostfixCompletions supports qualified expressions, prefix filtering, and ignores strings/comments', () => {
  const sql = 'SELECT * FROM orders o WHERE o.user_id.nn';
  const hits = buildPostfixCompletions(sql, sql.length);
  assert.equal(hits.length, 1);
  assert.equal(hits[0].insertText, 'o.user_id IS NOT NULL');
  assert.equal(sql.slice(0, hits[0].replaceFrom) + hits[0].insertText, 'SELECT * FROM orders o WHERE o.user_id IS NOT NULL');

  const partial = buildPostfixCompletions('orders.de', 'orders.de'.length);
  assert.deepEqual(
    partial.map((p) => p.trigger).sort(),
    ['del', 'desc'],
  );

  // Must ignore inside string literals and comments
  assert.deepEqual(buildPostfixCompletions("SELECT 'orders.sel", "SELECT 'orders.sel".length), []);
  assert.deepEqual(buildPostfixCompletions('-- orders.sel', '-- orders.sel'.length), []);
});

// ==================== 3. Deep Schema Semantic Diagnostics ====================

test('analyzeSqlDiagnostics computes Levenshtein suggestions for misspelled columns and provides one-click fix', () => {
  assert.equal(levenshteinDistance('usename', 'username'), 1);
  assert.equal(findClosestColumnMatch('usename', ['id', 'username', 'email']), 'username');

  const schemaColumns = {
    users: ['id', 'username', 'email', 'created_at'],
  };
  const sql = 'SELECT u.id, u.usename, emial FROM users u;';
  const diags = analyzeSqlDiagnostics(sql, { engineKey: 'mysql', schemaColumns });
  const colDiags = diags.filter((d) => d.code === 'unknown-column');
  assert.equal(colDiags.length, 2);

  assert.equal(colDiags[0].suggestedReplacement, 'username');
  assert.ok(colDiags[0].message.includes('是否想输入 "username"?'));
  assert.equal(colDiags[1].suggestedReplacement, 'email');
  assert.ok(colDiags[1].message.includes('是否想输入 "email"?'));

  const actions = getSqlIntentionActions(sql, sql.indexOf('usename') + 2, {
    engineKey: 'mysql',
    schemaColumns,
  });
  const typoFix = actions.find((a) => a.kind === 'fix-typo-column');
  assert.ok(typoFix);
  assert.ok(typoFix.previewSql?.includes('u.username'));
});

test('analyzeSqlDiagnostics flags = NULL / != NULL / <> NULL with quick fixes while sparing UPDATE SET and <=>', () => {
  const sql = 'SELECT * FROM orders WHERE deleted_at = NULL AND paid_at != NULL AND note <> NULL AND flag <=> NULL;';
  const diags = analyzeSqlDiagnostics(sql, { engineKey: 'mysql' });
  const nullDiags = diags.filter((d) => d.code === 'null-comparison');
  assert.equal(nullDiags.length, 3);
  assert.equal(nullDiags[0].suggestedReplacement, 'IS NULL');
  assert.equal(nullDiags[1].suggestedReplacement, 'IS NOT NULL');
  assert.equal(nullDiags[2].suggestedReplacement, 'IS NOT NULL');

  const actions = getSqlIntentionActions(sql, sql.indexOf('= NULL') + 2, { engineKey: 'mysql' });
  const fixNull = actions.find((a) => a.kind === 'fix-null-comparison');
  assert.ok(fixNull);
  assert.ok(fixNull.previewSql?.includes('deleted_at IS NULL'));

  // UPDATE SET assignment `= NULL` must NOT be flagged
  const safeUpdate = 'UPDATE orders SET deleted_at = NULL WHERE id = 10;';
  const updateDiags = analyzeSqlDiagnostics(safeUpdate, { engineKey: 'mysql' });
  assert.equal(updateDiags.filter((d) => d.code === 'null-comparison').length, 0);
});

test('analyzeSqlDiagnostics warns on JOIN missing ON/USING while permitting CROSS JOIN and NATURAL JOIN', () => {
  const badSql = 'SELECT * FROM users u LEFT JOIN orders o WHERE u.id = 1;';
  const badDiags = analyzeSqlDiagnostics(badSql);
  assert.equal(badDiags.filter((d) => d.code === 'join-missing-on').length, 1);

  const okSql =
    'SELECT * FROM users u INNER JOIN orders o ON u.id = o.user_id CROSS JOIN tenants t NATURAL JOIN roles r JOIN profiles p USING (id);';
  const okDiags = analyzeSqlDiagnostics(okSql);
  assert.equal(okDiags.filter((d) => d.code === 'join-missing-on').length, 0);
});

test('analyzeSqlDiagnostics flags ambiguous unqualified columns in multi-table JOIN and offers alias qualification fixes', () => {
  const schemaColumns = {
    users: ['id', 'username', 'created_at'],
    orders: ['id', 'user_id', 'amount', 'created_at'],
  };
  const sql = 'SELECT id, username, amount FROM users u JOIN orders o ON u.id = o.user_id ORDER BY created_at DESC;';
  const diags = analyzeSqlDiagnostics(sql, { schemaColumns });
  const ambig = diags.filter((d) => d.code === 'ambiguous-column');
  assert.deepEqual(
    ambig.map((d) => sql.slice(d.from, d.to)),
    ['id', 'created_at'],
  );

  const actions = getSqlIntentionActions(sql, sql.indexOf('id') + 1, { schemaColumns });
  const ambigFixes = actions.filter((a) => a.kind === 'qualify-ambiguous-column');
  assert.ok(ambigFixes.some((a) => a.title.includes('u.id')));
  assert.ok(ambigFixes.some((a) => a.title.includes('o.id')));
});

test('analyzeSqlDiagnostics detects implicit type conversion when character columns compare against numeric literals', () => {
  const schemaColumns = {
    users: ['id', 'phone', 'order_code'],
  };
  const columnMetaMap = {
    users: [
      { name: 'id', dataType: 'BIGINT' },
      { name: 'phone', dataType: 'VARCHAR(20)' },
      { name: 'order_code', dataType: 'CHAR(12)' },
    ],
  };
  const sql = 'SELECT * FROM users u WHERE u.id = 100 AND u.phone = 13800138000 AND order_code IN (1001, 1002);';
  const diags = analyzeSqlDiagnostics(sql, { schemaColumns, columnMetaMap });
  const typeDiags = diags.filter((d) => d.code === 'implicit-type-conversion');
  assert.equal(typeDiags.length, 2);
  assert.ok(typeDiags[0].message.includes('phone'));
  assert.ok(typeDiags[1].message.includes('order_code'));

  const actions = getSqlIntentionActions(sql, sql.indexOf('13800138000'), {
    schemaColumns,
    columnMetaMap,
  });
  const fixType = actions.find((a) => a.kind === 'fix-implicit-type');
  assert.ok(fixType);
  assert.ok(fixType.previewSql?.includes("u.phone = '13800138000'"));
});

// ==================== 4. Extended Alt+Enter Refactoring Intentions ====================

test('qualifyAllColumns and unqualifyRedundantColumns round-trip cleanly without creating ambiguity', () => {
  const schema = {
    users: ['id', 'username', 'email'],
    orders: ['id', 'user_id', 'amount'],
  };

  const sql = 'SELECT username, amount FROM users u JOIN orders o ON u.id = o.user_id WHERE email = \'a@b.com\';';
  const qualified = qualifyAllColumns(sql, 10, schema);
  assert.ok(qualified);
  assert.equal(qualified.count, 3);
  assert.equal(
    qualified.sql,
    "SELECT u.username, o.amount FROM users u JOIN orders o ON u.id = o.user_id WHERE u.email = 'a@b.com';",
  );

  // Unqualify removes u.username, o.amount, u.email, o.user_id (unique cols) while keeping u.id (ambiguous!)
  const unqualified = unqualifyRedundantColumns(qualified.sql, 10, schema);
  assert.ok(unqualified);
  assert.ok(unqualified.sql.includes('SELECT username, amount'));
  assert.ok(unqualified.sql.includes('ON u.id = user_id'));
  assert.ok(unqualified.sql.includes("WHERE email = 'a@b.com'"));
});

test('convertCommaJoinToInnerJoin converts implicit comma joins and lifts join predicates from WHERE into ON', () => {
  const sql = "SELECT u.name, o.amount FROM users u, orders o WHERE u.id = o.user_id AND o.status = 'PAID';";
  const res = convertCommaJoinToInnerJoin(sql, 25);
  assert.ok(res);
  assert.equal(res.joinedTables, 2);
  assert.ok(res.sql.includes('FROM users u\nINNER JOIN orders o ON u.id = o.user_id'));
  assert.ok(res.sql.includes("WHERE o.status = 'PAID';"));
});

test('mergeConsecutiveInserts merges adjacent same-table INSERT statements into multi-row VALUES', () => {
  const sql = [
    "INSERT INTO logs (id, msg) VALUES (1, 'boot');",
    "INSERT INTO logs (id, msg) VALUES (2, 'ready');",
    "INSERT INTO logs (id, msg) VALUES (3, 'ok');",
    "INSERT INTO audit (id) VALUES (9);",
  ].join('\n');

  const res = mergeConsecutiveInserts(sql, 10);
  assert.ok(res);
  assert.equal(res.mergedCount, 3);
  assert.equal(res.tableName, 'logs');
  assert.ok(res.sql.includes("INSERT INTO logs (id, msg) VALUES\n  (1, 'boot'),\n  (2, 'ready'),\n  (3, 'ok');"));
  assert.ok(res.sql.includes('INSERT INTO audit (id) VALUES (9);'));
});

test('wrapWithSelectCount wraps SELECT and WITH queries in SELECT COUNT(*) FROM (...) t', () => {
  const sql = 'SELECT id, status FROM orders WHERE amount > 100;';
  const wrapped = wrapWithSelectCount(sql, 5);
  assert.ok(wrapped);
  assert.equal(
    wrapped.sql,
    'SELECT COUNT(*)\nFROM (\n  SELECT id, status FROM orders WHERE amount > 100\n) t;',
  );
});

test('formatEmbeddedJsonAtOffset pretty-formats and compacts JSON inside SQL string literals', () => {
  const sql = `UPDATE configs SET payload = '{"env":"prod","flags":[1,2]}' WHERE id = 1;`;
  const cursor = sql.indexOf('"env"');
  const prettyRes = formatEmbeddedJsonAtOffset(sql, cursor);
  assert.ok(prettyRes);
  assert.equal(prettyRes.mode, 'pretty');
  assert.ok(prettyRes.sql.includes('\n  "env": "prod"'));

  // Invoking again on already pretty-printed JSON compacts it back to single line
  const compactRes = formatEmbeddedJsonAtOffset(prettyRes.sql, prettyRes.sql.indexOf('"env"'));
  assert.ok(compactRes);
  assert.equal(compactRes.mode, 'compact');
  assert.ok(compactRes.sql.includes(`'{"env":"prod","flags":[1,2]}'`));
});

test('resolveDbSymbolAtOffset and getSqlIntentionActions expose Alt+F7 find-usages and Shift+F6 safe-rename-db', () => {
  const schema = { orders: ['id', 'user_id', 'status'] };
  const sql = 'SELECT o.status FROM orders o WHERE o.user_id = 5;';

  const colSym = resolveDbSymbolAtOffset(sql, sql.indexOf('status') + 2, schema);
  assert.deepEqual(colSym, {
    objectName: 'orders.status',
    objectKind: 'column',
    tableName: 'orders',
    columnName: 'status',
  });

  const actions = getSqlIntentionActions(sql, sql.indexOf('orders') + 2, { schemaColumns: schema });
  const findAct = actions.find((a) => a.kind === 'find-usages');
  const renameDbAct = actions.find((a) => a.kind === 'safe-rename-db');
  assert.ok(findAct && findAct.eventPayload?.objectName === 'orders');
  assert.ok(renameDbAct && renameDbAct.eventPayload?.objectName === 'orders');
});

// ==================== 5. INSERT Inlay Capsule Formatting & Ctrl+P Function Parameter Info ====================

test('formatInsertInlayLabel and parseInsertStatements produce user_id:/status: capsules with safe truncation', () => {
  assert.equal(formatInsertInlayLabel('user_id', 0), 'user_id:');
  assert.equal(formatInsertInlayLabel('status', 1), 'status:');
  assert.equal(formatInsertInlayLabel(null, 3), '⚠ #4:');

  const longName = 'extremely_verbose_enterprise_column_identifier_name';
  const truncated = formatInsertInlayLabel(longName, 0);
  assert.ok(truncated.endsWith('…:'));
  assert.equal(truncated.length, MAX_INLAY_HINT_LABEL_LEN + 1);

  const insSql = "INSERT INTO orders (user_id, status, amount) VALUES (101, 'PAID', 99.5), (102, 'PENDING', 42.0);";
  const parsed = parseInsertStatements(insSql);
  assert.equal(parsed.length, 1);
  assert.equal(parsed[0].rows.length, 2);
  assert.deepEqual(
    parsed[0].rows[0].values.map((v) => formatInsertInlayLabel(v.columnName, v.index)),
    ['user_id:', 'status:', 'amount:'],
  );
  assert.deepEqual(
    parsed[0].rows[1].values.map((v) => formatInsertInlayLabel(v.columnName, v.index)),
    ['user_id:', 'status:', 'amount:'],
  );
});

test('SQL_FUNCTION_SIGNATURES covers 40+ functions and getFunctionParameterInfoAtOffset tracks nested calls & parameter indices', () => {
  assert.ok(SQL_FUNCTION_SIGNATURES.length >= 40, `Expected >= 40 signatures, got ${SQL_FUNCTION_SIGNATURES.length}`);

  const requiredFns = [
    'SUBSTRING', 'COALESCE', 'DATE_ADD', 'DATE_FORMAT', 'TO_CHAR', 'JSON_EXTRACT',
    'REGEXP_REPLACE', 'LAG', 'LEAD', 'NTILE', 'ROUND', 'CONCAT_WS',
    'NULLIF', 'IFNULL', 'STR_TO_DATE', 'TIMESTAMPDIFF',
  ];
  for (const fn of requiredFns) {
    assert.ok(lookupSqlFunctionSignature(fn), `Missing signature for ${fn}`);
  }

  // Nested call: cursor on 3rd argument of SUBSTRING inside COALESCE
  const sql = "SELECT COALESCE(SUBSTRING(user_name, 1, 8), 'a,b,c', 'fallback') FROM users;";
  const subArg3Pos = sql.indexOf('8');
  const subInfo = getFunctionParameterInfoAtOffset(sql, subArg3Pos);
  assert.ok(subInfo);
  assert.equal(subInfo.signature.name, 'SUBSTRING');
  assert.equal(subInfo.activeParamIndex, 2);
  assert.equal(subInfo.displayParamIndex, 2);

  // Cursor after closing SUBSTRING paren, on 3rd argument of COALESCE (skipping commas inside 'a,b,c'!)
  const coalArg3Pos = sql.indexOf("'fallback'") + 2;
  const coalInfo = getFunctionParameterInfoAtOffset(sql, coalArg3Pos);
  assert.ok(coalInfo);
  assert.equal(coalInfo.signature.name, 'COALESCE');
  assert.equal(coalInfo.activeParamIndex, 2);
  assert.equal(coalInfo.displayParamIndex, 2);
});

// ==================== 6. Built-in Modal Vim Mode (IdeaVim) ====================

test('Vim mode supports NORMAL/INSERT/VISUAL/VISUAL LINE transitions and i/I/a/A/o/O/Esc commands', () => {
  // Enter INSERT with `i`, return with `Escape`
  const r1 = runVimSequence('  SELECT id', 4, ['i']);
  assert.equal(r1.vim.mode, 'INSERT');
  const r1b = stepVimKey(r1.doc, r1.anchor, r1.head, r1.head, 'Escape', r1.vim);
  assert.equal(r1b.nextVim.mode, 'NORMAL');

  // `I` jumps to first non-whitespace and enters INSERT; `A` jumps to end of line
  const rI = runVimSequence('  SELECT id', 6, ['I']);
  assert.equal(rI.vim.mode, 'INSERT');
  assert.equal(rI.head, 2);

  const rA = runVimSequence('  SELECT id', 2, ['A']);
  assert.equal(rA.vim.mode, 'INSERT');
  assert.equal(rA.head, 11);

  // `o` opens new line below and enters INSERT; `O` opens above
  const rO = runVimSequence('SELECT 1\nSELECT 2', 2, ['o']);
  assert.equal(rO.vim.mode, 'INSERT');
  assert.equal(rO.doc, 'SELECT 1\n\nSELECT 2');

  const rUpperO = runVimSequence('SELECT 1\nSELECT 2', 11, ['O']);
  assert.equal(rUpperO.vim.mode, 'INSERT');
  assert.equal(rUpperO.doc, 'SELECT 1\n\nSELECT 2');
  assert.equal(rUpperO.head, 9);

  // `v` -> VISUAL, `V` -> VISUAL LINE, `Escape` -> NORMAL
  const rVis = runVimSequence('SELECT id\nFROM users', 0, ['v', 'l', 'l']);
  assert.equal(rVis.vim.mode, 'VISUAL');
  assert.equal(rVis.doc.slice(rVis.anchor, rVis.head), 'SEL');

  const rVline = runVimSequence('SELECT id\nFROM users', 3, ['V']);
  assert.equal(rVline.vim.mode, 'VISUAL LINE');
  assert.equal(rVline.doc.slice(rVline.anchor, rVline.head), 'SELECT id\n');
});

test('Vim mode supports h/j/k/l, w/b/e, 0/^/$, and gg/G motions', () => {
  const doc = '  SELECT id, name\n  FROM users\n  WHERE id = 1';

  const rWord = runVimSequence(doc, 2, ['w', 'w', 'b']);
  assert.equal(doc.slice(rWord.head, rWord.head + 2), 'id');

  const rEnd = runVimSequence(doc, 2, ['e']);
  assert.equal(rEnd.head, 7); // 'T' of SELECT

  const rLine = runVimSequence(doc, 10, ['0']);
  assert.equal(rLine.head, 0);

  const rCaret = runVimSequence(doc, 10, ['^']);
  assert.equal(rCaret.head, 2);

  const rDollar = runVimSequence(doc, 2, ['$']);
  assert.equal(doc[rDollar.head], 'e'); // end of line 1 ('name')

  const rNav = runVimSequence(doc, 2, ['G', 'k', 'g', 'g']);
  assert.equal(rNav.head, 0);

  const rG = runVimSequence(doc, 0, ['G']);
  assert.equal(doc.slice(rG.head), '  WHERE id = 1');
});

test('Vim mode supports x, dd/dw/d$, cc/cw/ci\'/ci"/ci(, yy/yw/p/P, and u undo trigger', () => {
  // `x` deletes char under cursor
  const rX = runVimSequence('SELECT', 1, ['x']);
  assert.equal(rX.doc, 'SLECT');

  // `dd` deletes line and `p` pastes below; `P` pastes above
  const rDdP = runVimSequence('line1\nline2\nline3', 0, ['d', 'd', 'p']);
  assert.equal(rDdP.doc, 'line2\nline1\nline3');

  // `yy` + `P` duplicates line above
  const rYyP = runVimSequence('line1\nline2', 6, ['y', 'y', 'P']);
  assert.equal(rYyP.doc, 'line1\nline2\nline2');

  // `dw` and `d$`
  const rDw = runVimSequence('SELECT id FROM users', 7, ['d', 'w']);
  assert.equal(rDw.doc, 'SELECT FROM users');

  const rD$ = runVimSequence('SELECT id FROM users', 9, ['d', '$']);
  assert.equal(rD$.doc, 'SELECT id');

  // `cc` clears line and enters INSERT; `cw` changes word and enters INSERT
  const rCc = runVimSequence('  SELECT 1\n  SELECT 2', 4, ['c', 'c']);
  assert.equal(rCc.vim.mode, 'INSERT');
  assert.equal(rCc.doc, '  \n  SELECT 2');

  const rCw = runVimSequence('SELECT old_col FROM t', 7, ['c', 'w']);
  assert.equal(rCw.vim.mode, 'INSERT');
  assert.equal(rCw.doc, 'SELECT  FROM t');

  // `ci'`, `ci"`, `ci(` inner text objects
  const rCiSingle = runVimSequence("WHERE status = 'PENDING'", 18, ['c', 'i', "'"]);
  assert.equal(rCiSingle.vim.mode, 'INSERT');
  assert.equal(rCiSingle.doc, "WHERE status = ''");
  assert.equal(rCiSingle.head, 16);

  const rCiDouble = runVimSequence('SELECT "old_alias" FROM t', 10, ['c', 'i', '"']);
  assert.equal(rCiDouble.vim.mode, 'INSERT');
  assert.equal(rCiDouble.doc, 'SELECT "" FROM t');

  const rCiParen = runVimSequence('WHERE id IN (1, 2, 3)', 15, ['c', 'i', '(']);
  assert.equal(rCiParen.vim.mode, 'INSERT');
  assert.equal(rCiParen.doc, 'WHERE id IN ()');
  assert.equal(rCiParen.head, 13);

  // `u` triggers undo
  const rUndo = runVimSequence('SELECT 1', 0, ['u']);
  assert.equal(rUndo.undoCount, 1);
});

test('createVimModeExtension attaches to EditorState cleanly and CodeEditor.vue wires all 6 DataGrip Pro capabilities cleanly', () => {
  const reportedModes: VimMode[] = [];
  const state = EditorState.create({
    doc: 'SELECT 1;',
    extensions: [createVimModeExtension((m) => reportedModes.push(m))],
  });
  assert.ok(state.doc.toString() === 'SELECT 1;');
  assert.equal(reportedModes[0], 'NORMAL');

  const codeEditorSrc = fs.readFileSync(
    path.join(uiRoot, 'src', 'components', 'CodeEditor.vue'),
    'utf8',
  );

  // Verify props, emits, shortcuts, and overlays
  assert.match(codeEditorSrc, /showInlayHints\?:\s*boolean/);
  assert.match(codeEditorSrc, /vimMode\?:\s*boolean/);
  assert.match(codeEditorSrc, /'run-pinned'/);
  assert.match(codeEditorSrc, /'visual-explain'/);
  assert.match(codeEditorSrc, /'find-usages'/);
  assert.match(codeEditorSrc, /'safe-rename-db'/);
  assert.match(codeEditorSrc, /'vim-mode-status'/);
  assert.match(codeEditorSrc, /选择要执行的语句范围/);
  assert.match(codeEditorSrc, /activeStatementFrameField/);
  assert.match(codeEditorSrc, /runScopeHighlightField/);
  assert.match(codeEditorSrc, /buildPostfixCompletions/);
  assert.match(codeEditorSrc, /getFunctionParameterInfoAtOffset/);
  assert.match(codeEditorSrc, /Ctrl-p/);
  assert.match(codeEditorSrc, /Alt-F7/);
  assert.match(codeEditorSrc, /createVimModeExtension/);
  assert.match(codeEditorSrc, /vimCompartment/);

  // Verify ZERO inline `if (` statements inside <template> event handlers
  const templateMatch = /<template>([\s\S]*?)<\/template>/.exec(codeEditorSrc);
  assert.ok(templateMatch);
  const templateHtml = templateMatch[1];
  const inlineHandlers = templateHtml.match(/@[a-zA-Z0-9.:-]+="[^"]*"/g) ?? [];
  for (const h of inlineHandlers) {
    assert.doesNotMatch(h, /\bif\s*\(/, `Disallowed inline if() in template handler: ${h}`);
  }
});
