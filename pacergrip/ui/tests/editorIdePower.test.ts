import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  applySqlParameters,
  clearParamHistory,
  formatSqlParamValue,
  getRememberedParamValue,
  hasSqlParameters,
  parseSqlParameters,
  saveParamHistory,
  type StorageLike,
} from '../src/utils/sqlParams.ts';

import {
  analyzeSqlDiagnostics,
  applyRenameSymbol,
  completeGroupBy,
  convertSqlDialect,
  expandSelectStar,
  extractSubqueryToCte,
  getSqlIntentionActions,
  prepareRenameSymbol,
} from '../src/utils/sqlDiagnostics.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const uiRoot = path.resolve(__dirname, '..');

function createMemoryStorage(): StorageLike {
  const map = new Map<string, string>();
  return {
    getItem: (k) => (map.has(k) ? map.get(k)! : null),
    setItem: (k, v) => {
      map.set(k, v);
    },
    removeItem: (k) => {
      map.delete(k);
    },
  };
}

// ==================== 1. SQL Parameter Parsing, Escaping & History ====================

test('parseSqlParameters extracts :name, #{name}, ${name}, and positional ? while skipping quotes & comments', () => {
  const sql = `
    -- ignore :comment_param and #{ignored} and ?
    /* block comment :blk_param ${'${blk_var}'} ? */
    SELECT \`col:name\`, "col?two", 'literal :str #{str2} \${str3} ?',
           created_at::date, @x := 1
    FROM \${table_name}
    WHERE user_id = :userId
      AND status = #{status, jdbcType=VARCHAR}
      AND tenant_id = :userId
      AND region = ?
      AND amount > ?
    LIMIT :pageLimit
  `;

  const params = parseSqlParameters(sql, { engineKey: 'postgresql' });
  const keys = params.map((p) => p.key);
  assert.deepEqual(keys, ['table_name', 'userId', 'status', '?1', '?2', 'pageLimit']);

  assert.equal(params[0].syntax, 'dollar');
  assert.equal(params[0].defaultType, 'raw');

  assert.equal(params[1].syntax, 'colon');
  assert.equal(params[1].occurrences.length, 2);
  assert.equal(params[1].defaultType, 'number');

  assert.equal(params[2].syntax, 'mybatis');
  assert.equal(params[2].occurrences[0].raw, '#{status, jdbcType=VARCHAR}');

  assert.equal(params[3].syntax, 'positional');
  assert.equal(params[3].position, 1);
  assert.equal(params[4].position, 2);

  assert.equal(params[5].defaultType, 'number');
  assert.equal(hasSqlParameters("SELECT ':nope', '12:30:00' FROM users -- ?"), false);
});

test('applySqlParameters formats string/number/boolean/null/raw safely and substitutes all occurrences', () => {
  const sql =
    "SELECT * FROM ${tbl} WHERE name = :name AND age >= #{minAge} AND active = :isActive AND deleted_at IS :del AND note = ? AND backup_name = :name";

  const res = applySqlParameters(
    sql,
    {
      tbl: { value: 'users', type: 'raw' },
      name: { value: "O'Brien", type: 'string' },
      minAge: { value: '18', type: 'number' },
      isActive: { value: 'true', type: 'boolean' },
      del: { value: '', type: 'null' },
      '?1': { value: 'hello', type: 'string' },
    },
    { engineKey: 'postgresql' },
  );

  assert.equal(res.missingKeys.length, 0);
  assert.deepEqual(res.errors, {});
  assert.equal(res.replacedCount, 7);
  assert.equal(
    res.sql,
    "SELECT * FROM users WHERE name = 'O''Brien' AND age >= 18 AND active = TRUE AND deleted_at IS NULL AND note = 'hello' AND backup_name = 'O''Brien'",
  );

  // Invalid numeric validation
  const badNum = formatSqlParamValue('abc123', 'number', 'mysql');
  assert.ok(badNum.error);
});

test('SQL parameter history remembers values and recent value list across runs', () => {
  const storage = createMemoryStorage();
  saveParamHistory(
    {
      userId: { value: '1001', type: 'number' },
      status: { value: 'PAID', type: 'string' },
    },
    storage,
  );
  saveParamHistory(
    {
      userId: { value: '2002', type: 'number' },
    },
    storage,
  );

  const u = getRememberedParamValue('userId', storage);
  assert.ok(u);
  assert.equal(u.value, '2002');
  assert.equal(u.type, 'number');
  assert.deepEqual(u.recentValues, ['2002', '1001']);

  const s = getRememberedParamValue('status', storage);
  assert.equal(s?.value, 'PAID');

  clearParamHistory(storage);
  assert.equal(getRememberedParamValue('userId', storage), null);
});

// ==================== 2. Real-Time SQL Diagnostics ====================

test('analyzeSqlDiagnostics detects unclosed quotes, unmatched parens, and missing WHERE on UPDATE/DELETE', () => {
  const d1 = analyzeSqlDiagnostics("SELECT 'unterminated FROM users;");
  assert.ok(d1.some((d) => d.code === 'unclosed-quote' && d.severity === 'error'));

  const d2 = analyzeSqlDiagnostics('SELECT (a + b FROM t;');
  assert.ok(d2.some((d) => d.code === 'unclosed-paren' && d.severity === 'error'));

  const d3 = analyzeSqlDiagnostics('SELECT a + b) FROM t;');
  assert.ok(d3.some((d) => d.code === 'unexpected-closing-paren' && d.severity === 'error'));

  const d4 = analyzeSqlDiagnostics('UPDATE orders SET status = 1; DELETE FROM orders;');
  assert.ok(d4.some((d) => d.code === 'missing-where-update' && d.severity === 'warning'));
  assert.ok(d4.some((d) => d.code === 'missing-where-delete' && d.severity === 'warning'));

  const dSafe = analyzeSqlDiagnostics('UPDATE orders SET status = 1 WHERE id = 10;');
  assert.equal(
    dSafe.some((d) => d.code === 'missing-where-update'),
    false,
  );
});

test('analyzeSqlDiagnostics validates unknown tables and unknown columns against schemaColumns while respecting CTEs', () => {
  const schemaColumns = {
    users: ['id', 'username', 'email', 'dept_id'],
    orders: ['id', 'user_id', 'amount', 'status'],
  };

  const sql = `
    WITH active_users AS (
      SELECT id, username FROM users
    )
    SELECT u.id, u.nonexistent_col, o.amount
    FROM users u
    JOIN orders o ON u.id = o.user_id
    JOIN ghost_table g ON g.id = o.id
    JOIN active_users au ON au.id = u.id;
  `;

  const diags = analyzeSqlDiagnostics(sql, { engineKey: 'mysql', schemaColumns });
  const unknownTables = diags.filter((d) => d.code === 'unknown-table');
  const unknownCols = diags.filter((d) => d.code === 'unknown-column');

  assert.equal(unknownTables.length, 1);
  assert.equal(sql.slice(unknownTables[0].from, unknownTables[0].to), 'ghost_table');

  assert.equal(unknownCols.length, 1);
  assert.equal(sql.slice(unknownCols[0].from, unknownCols[0].to), 'nonexistent_col');
});

test('analyzeSqlDiagnostics flags unqualified unknown columns when all referenced tables are in schema', () => {
  const schemaColumns = {
    users: ['id', 'username', 'email'],
  };
  const sql = 'SELECT id, wrong_field FROM users WHERE bad_col = 1;';
  const diags = analyzeSqlDiagnostics(sql, { engineKey: 'mysql', schemaColumns });
  const badCols = diags
    .filter((d) => d.code === 'unknown-column')
    .map((d) => sql.slice(d.from, d.to));
  assert.deepEqual(badCols, ['wrong_field', 'bad_col']);
});

// ==================== 3. Intention Actions & Refactorings ====================

test('expandSelectStar expands SELECT * and alias.* using dialect quotes and alias prefixes', () => {
  const schema = {
    users: ['id', 'name', 'email'],
    orders: ['id', 'user_id', 'total'],
  };

  const sql1 = 'SELECT * FROM users WHERE id = 1;';
  const exp1 = expandSelectStar(sql1, 7, schema, 'mysql');
  assert.ok(exp1);
  assert.equal(exp1.expandedCount, 3);
  assert.equal(exp1.sql, 'SELECT `id`, `name`, `email` FROM users WHERE id = 1;');

  const sql2 = 'SELECT u.*, o.total FROM users u JOIN orders o ON u.id = o.user_id;';
  const exp2 = expandSelectStar(sql2, 8, schema, 'postgresql');
  assert.ok(exp2);
  assert.equal(
    exp2.sql,
    'SELECT u."id", u."name", u."email", o.total FROM users u JOIN orders o ON u.id = o.user_id;',
  );
});

test('completeGroupBy appends missing non-aggregate columns or inserts GROUP BY before ORDER BY', () => {
  const sql1 = 'SELECT dept_id, status, COUNT(*) AS cnt FROM orders ORDER BY cnt DESC;';
  const fix1 = completeGroupBy(sql1, 10, 'mysql');
  assert.ok(fix1);
  assert.deepEqual(fix1.addedColumns, ['dept_id', 'status']);
  assert.ok(fix1.sql.includes('GROUP BY dept_id, status\nORDER BY cnt DESC;'));

  const sql2 = 'SELECT u.dept_id, u.role, SUM(o.amount) FROM users u JOIN orders o ON u.id = o.user_id GROUP BY u.dept_id HAVING SUM(o.amount) > 100;';
  const fix2 = completeGroupBy(sql2, 10, 'postgresql');
  assert.ok(fix2);
  assert.deepEqual(fix2.addedColumns, ['u.role']);
  assert.ok(fix2.sql.includes('GROUP BY u.dept_id, u.role HAVING'));
});

test('extractSubqueryToCte lifts FROM/JOIN subqueries into WITH ... AS (...) and appends to existing WITH', () => {
  const sql = 'SELECT sub.user_id, sub.cnt FROM (SELECT user_id, COUNT(*) AS cnt FROM orders GROUP BY user_id) sub WHERE sub.cnt > 5;';
  const subPos = sql.indexOf('(SELECT user_id') + 5;
  const res = extractSubqueryToCte(sql, subPos, undefined, 'postgresql');
  assert.ok(res);
  assert.equal(res.cteName, 'sub_cte');
  assert.ok(res.sql.startsWith('WITH sub_cte AS (\n'));
  assert.ok(res.sql.includes('FROM sub_cte sub WHERE sub.cnt > 5;'));

  // Appending to existing WITH
  const withSql =
    'WITH base AS (SELECT id FROM users)\nSELECT t.id FROM (SELECT user_id AS id FROM orders) t JOIN base b ON b.id = t.id;';
  const res2 = extractSubqueryToCte(withSql, withSql.indexOf('(SELECT user_id') + 3, 'order_ids');
  assert.ok(res2);
  assert.equal(res2.cteName, 'order_ids');
  assert.ok(res2.sql.includes('WITH base AS (SELECT id FROM users),\norder_ids AS ('));
  assert.ok(res2.sql.includes('FROM order_ids t JOIN base b'));
});

test('prepareRenameSymbol and applyRenameSymbol rename table alias and CTE references atomically (Shift+F6)', () => {
  const aliasSql = 'SELECT u.id, u.name FROM users u JOIN orders o ON u.id = o.user_id WHERE u.status = 1;';
  const cursorOnAlias = aliasSql.indexOf('u.name');
  const ctx = prepareRenameSymbol(aliasSql, cursorOnAlias);
  assert.ok(ctx);
  assert.equal(ctx.kind, 'alias');
  assert.equal(ctx.currentName, 'u');
  assert.equal(ctx.occurrences.length, 5); // u.id, u.name, users u, u.id, u.status

  const renamed = applyRenameSymbol(aliasSql, cursorOnAlias, 'usr');
  assert.ok(renamed);
  assert.equal(
    renamed.sql,
    'SELECT usr.id, usr.name FROM users usr JOIN orders o ON usr.id = o.user_id WHERE usr.status = 1;',
  );

  // CTE rename
  const cteSql = 'WITH hot_orders AS (SELECT id FROM orders)\nSELECT hot_orders.id FROM hot_orders;';
  const cteCursor = cteSql.indexOf('hot_orders');
  const cteRenamed = applyRenameSymbol(cteSql, cteCursor + 2, 'recent_orders');
  assert.ok(cteRenamed);
  assert.equal(cteRenamed.count, 3);
  assert.equal(
    cteRenamed.sql,
    'WITH recent_orders AS (SELECT id FROM orders)\nSELECT recent_orders.id FROM recent_orders;',
  );
});

test('convertSqlDialect translates quotes, pagination, functions, and auto-increment across MySQL/PG/Oracle without corrupting strings', () => {
  const mysqlSql = `
    SELECT \`id\`, IFNULL(\`nickname\`, 'IFNULL(keep_literal)'), DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s'), NOW()
    FROM \`users\`
    LIMIT 20, 10;
  `;

  const toPg = convertSqlDialect(mysqlSql, 'mysql', 'postgresql');
  assert.ok(toPg.sql.includes('"id"'));
  assert.ok(toPg.sql.includes('COALESCE("nickname"'));
  assert.ok(toPg.sql.includes("'IFNULL(keep_literal)'"));
  assert.ok(toPg.sql.includes("TO_CHAR(created_at, 'YYYY-MM-DD HH24:MI:SS')"));
  assert.ok(toPg.sql.includes('CURRENT_TIMESTAMP'));
  assert.ok(toPg.sql.includes('LIMIT 10 OFFSET 20'));

  const toOracle = convertSqlDialect(mysqlSql, 'mysql', 'oracle');
  assert.ok(toOracle.sql.includes('NVL("nickname"'));
  assert.ok(toOracle.sql.includes('SYSDATE'));
  assert.ok(toOracle.sql.includes('OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY'));

  const backToMysql = convertSqlDialect(toOracle.sql, 'oracle', 'mysql');
  assert.ok(backToMysql.sql.includes('`id`'));
  assert.ok(backToMysql.sql.includes('IFNULL(`nickname`'));
  assert.ok(backToMysql.sql.includes('LIMIT 10 OFFSET 20'));

  const ddlMysql = 'CREATE TABLE `t` (`id` BIGINT AUTO_INCREMENT PRIMARY KEY, `flag` TINYINT(1), `created_at` DATETIME);';
  const ddlPg = convertSqlDialect(ddlMysql, 'mysql', 'postgresql');
  assert.ok(ddlPg.sql.includes('BIGSERIAL'));
  assert.ok(ddlPg.sql.includes('BOOLEAN'));
  assert.ok(ddlPg.sql.includes('TIMESTAMP'));

  const ddlOra = convertSqlDialect(ddlMysql, 'mysql', 'oracle');
  assert.ok(ddlOra.sql.includes('GENERATED BY DEFAULT AS IDENTITY'));
  assert.ok(ddlOra.sql.includes('NUMBER(1)'));
});

test('getSqlIntentionActions surfaces all context-sensitive fixes and refactorings', () => {
  const schema = { orders: ['id', 'status', 'amount'] };
  const sql = 'SELECT *, COUNT(*) FROM (SELECT * FROM orders) sub LIMIT 10, 5;';
  const actions = getSqlIntentionActions(sql, 7, { engineKey: 'mysql', schemaColumns: schema });
  const kinds = new Set(actions.map((a) => a.kind));
  assert.ok(kinds.has('extract-cte'));
  assert.ok(kinds.has('convert-dialect'));
});

// ==================== 4. Component Wiring & Policy Smoke Checks ====================

test('new IDE power components and upgraded CodeEditor/FileExplorer expose expected integrations', () => {
  const codeEditor = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'CodeEditor.vue'), 'utf8');
  const fileExplorer = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'FileExplorer.vue'), 'utf8');
  const paramModal = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'SqlParamPromptModal.vue'), 'utf8');
  const historyModal = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'LocalHistoryModal.vue'), 'utf8');
  const aiDrawer = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'AiSqlAssistantDrawer.vue'), 'utf8');

  // CodeEditor IDE integrations
  assert.match(codeEditor, /application\/x-pacer-db-object/);
  assert.match(codeEditor, /goto-definition/);
  assert.match(codeEditor, /Alt-Enter/);
  assert.match(codeEditor, /Shift-F6/);
  assert.match(codeEditor, /Ctrl-q/);
  assert.match(codeEditor, /F11/);
  assert.match(codeEditor, /readLargeFileSlice/);
  assert.match(codeEditor, /cm-sql-diag-error/);

  // FileExplorer Git integration
  assert.match(fileExplorer, /gitWorkspaceStatus/);
  assert.match(fileExplorer, /gitWorkspaceDiff/);
  assert.match(fileExplorer, /gitWorkspaceCommit/);
  assert.doesNotMatch(fileExplorer, /···/);

  // Modals & AI Drawer essentials
  assert.match(paramModal, /Ctrl\+Enter/);
  assert.match(historyModal, /computeLineDiff/);
  assert.match(historyModal, /recordLocalHistorySnapshot/);
  assert.match(aiDrawer, /仅发送表结构 DDL，不发送任何业务数据/);
  assert.match(aiDrawer, /aiSqlAssist/);
});
