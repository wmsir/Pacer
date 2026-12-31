import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  BUILTIN_SQL_FORMATTER_PRESETS,
  DEFAULT_SQL_FORMATTER_PROFILE,
  SQL_FORMATTER_PROFILE_STORAGE_KEY,
  VIRTUAL_FK_STORAGE_KEY,
  extractReferencedTablesAndAliases,
  formatSqlWithProfile,
  generateTableAlias,
  loadSqlFormatterProfile,
  loadVirtualFkRules,
  normalizeSqlFormatterProfile,
  saveSqlFormatterProfile,
  suggestSmartJoinClauses,
  type ForeignKeyLike,
  type StorageLike,
  type VirtualFkRule,
} from '../src/utils/smartJoinAndFormatter.ts';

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

// ==================== 1. Referenced Table & Alias Extraction ====================

test('extractReferencedTablesAndAliases parses FROM/JOIN aliases, quoted identifiers, and skips strings/comments/previous statements', () => {
  const sql = `
    SELECT * FROM ignored_prev_stmt prev;
    -- FROM comment_tbl ct
    /* LEFT JOIN block_comment_tbl bct ON 1=1 */
    SELECT 'FROM literal_tbl lt', o.id
    FROM \`shop\`.\`orders\` AS o
    INNER JOIN "public"."users" u ON u.id = o.user_id
    LEFT OUTER JOIN [dbo].[departments] d ON d.id = u.dept_id
    LEFT JOIN 
  `;

  const refs = extractReferencedTablesAndAliases(sql);
  assert.deepEqual(
    refs.map((r) => ({ table: r.tableName, schema: r.schemaName, alias: r.alias, explicit: r.explicitAlias })),
    [
      { table: 'orders', schema: 'shop', alias: 'o', explicit: true },
      { table: 'users', schema: 'public', alias: 'u', explicit: true },
      { table: 'departments', schema: 'dbo', alias: 'd', explicit: true },
    ],
  );

  // Table without explicit alias falls back to table name as alias
  const noAlias = extractReferencedTablesAndAliases('SELECT * FROM orders LEFT JOIN ');
  assert.equal(noAlias.length, 1);
  assert.equal(noAlias[0].tableName, 'orders');
  assert.equal(noAlias[0].alias, 'orders');
  assert.equal(noAlias[0].explicitAlias, false);
});

test('extractReferencedTablesAndAliases scopes correctly to open subqueries and ignores closed subquery internals', () => {
  const closedSub = `
    WITH cte_base AS (SELECT id FROM hidden_inner hi)
    SELECT * FROM cte_base cb INNER JOIN 
  `;
  const refsOuter = extractReferencedTablesAndAliases(closedSub);
  assert.deepEqual(
    refsOuter.map((r) => r.tableName),
    ['cte_base'],
  );

  const openSub = `
    SELECT * FROM outer_orders oo
    WHERE EXISTS (
      SELECT 1 FROM payments p INNER JOIN 
  `;
  const refsInner = extractReferencedTablesAndAliases(openSub);
  assert.deepEqual(
    refsInner.map((r) => ({ t: r.tableName, a: r.alias })),
    [{ t: 'payments', a: 'p' }],
  );
});

// ==================== 2. Smart JOIN ON Whole-Clause Recommender ====================

test('suggestSmartJoinClauses generates physical FK joins in both directions (child->parent and parent->child)', () => {
  const schemaMap = {
    users: ['id', 'username', 'email'],
    orders: ['id', 'user_id', 'total_amount'],
    order_items: ['id', 'order_id', 'product_id', 'qty'],
  };
  const foreignKeyMap: Record<string, ForeignKeyLike[]> = {
    orders: [{ name: 'fk_orders_user', columnName: 'user_id', referencedTable: 'users', referencedColumn: 'id' }],
    order_items: [{ name: 'fk_items_order', columnName: 'order_id', referencedTable: 'orders', referencedColumn: 'id' }],
  };

  const suggestions = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM orders o LEFT JOIN ',
    typedPrefix: '',
    schemaMap,
    foreignKeyMap,
    virtualFkRules: [],
  });

  const userJoin = suggestions.find((s) => s.targetTable === 'users');
  assert.ok(userJoin);
  assert.equal(userJoin.insertText, 'users u ON u.id = o.user_id');
  assert.equal(userJoin.origin, 'physical_fk');
  assert.equal(userJoin.detail, '物理外键关联');

  const itemsJoin = suggestions.find((s) => s.targetTable === 'order_items');
  assert.ok(itemsJoin);
  assert.equal(itemsJoin.insertText, 'order_items oi ON oi.order_id = o.id');
  assert.equal(itemsJoin.origin, 'physical_fk');
  assert.equal(itemsJoin.detail, '物理外键关联');
});

test('suggestSmartJoinClauses reads Virtual FK rules from localStorage key pacer.virtualFks.v1 including wildcard patterns', () => {
  const storage = createMemoryStorage();
  const rules: VirtualFkRule[] = [
    {
      id: 'vfk-1',
      sourceTablePattern: '*',
      sourceColumn: 'tenant_code',
      targetTable: 'tenants',
      targetColumn: 'code',
      enabled: true,
    },
    {
      id: 'vfk-disabled',
      sourceTablePattern: 'orders',
      sourceColumn: 'legacy_ref',
      targetTable: 'legacy_tbl',
      targetColumn: 'id',
      enabled: false,
    },
  ];
  storage.setItem(VIRTUAL_FK_STORAGE_KEY, JSON.stringify(rules));

  const loaded = loadVirtualFkRules(storage);
  assert.equal(loaded.length, 2);

  const schemaMap = {
    orders: ['id', 'tenant_code', 'legacy_ref'],
    tenants: ['code', 'tenant_name'],
    legacy_tbl: ['id'],
  };

  // Child -> Parent via wildcard virtual FK
  const childToParent = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM orders o JOIN ',
    schemaMap,
    foreignKeyMap: {},
    storage,
  });

  assert.equal(childToParent.length, 1);
  assert.equal(childToParent[0].insertText, 'tenants t ON t.code = o.tenant_code');
  assert.equal(childToParent[0].origin, 'virtual_fk');
  assert.equal(childToParent[0].detail, '虚拟外键关联');

  // Parent -> Child via wildcard virtual FK
  const parentToChild = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM tenants t LEFT JOIN ',
    schemaMap,
    foreignKeyMap: {},
    storage,
  });

  assert.equal(parentToChild.length, 1);
  assert.equal(parentToChild[0].insertText, 'orders o ON o.tenant_code = t.code');
  assert.equal(parentToChild[0].origin, 'virtual_fk');
});

test('suggestSmartJoinClauses infers <singular>_id, plural ies->y, and table-prefixed convention joins without physical FKs', () => {
  const schemaMap = {
    orders: ['id', 'customer_id', 'category_id'],
    customers: ['id', 'full_name'],
    categories: ['id', 'title'],
    t_order_shipments: ['id', 'order_id', 'tracking_no'],
  };

  const suggestions = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM orders o INNER JOIN ',
    schemaMap,
    foreignKeyMap: {},
    virtualFkRules: [],
  });

  const byTable = new Map(suggestions.map((s) => [s.targetTable, s]));
  assert.equal(byTable.get('customers')?.insertText, 'customers c ON c.id = o.customer_id');
  assert.equal(byTable.get('customers')?.origin, 'convention');
  assert.equal(byTable.get('customers')?.detail, '智能字段推导');

  assert.equal(byTable.get('categories')?.insertText, 'categories c ON c.id = o.category_id');
  assert.equal(
    byTable.get('t_order_shipments')?.insertText,
    't_order_shipments tos ON tos.order_id = o.id',
  );
});

test('suggestSmartJoinClauses prioritizes physical_fk > virtual_fk > convention and deduplicates overlapping relations', () => {
  const schemaMap = {
    orders: ['id', 'user_id', 'merchant_id', 'warehouse_id'],
    users: ['id', 'name'],
    merchants: ['id', 'title'],
    warehouses: ['id', 'city'],
  };

  const suggestions = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM orders o JOIN ',
    schemaMap,
    foreignKeyMap: {
      orders: [{ columnName: 'user_id', referencedTable: 'users', referencedColumn: 'id' }],
    },
    virtualFkRules: [
      {
        sourceTablePattern: 'orders',
        sourceColumn: 'user_id',
        targetTable: 'users',
        targetColumn: 'id',
        enabled: true,
      },
      {
        sourceTablePattern: 'orders',
        sourceColumn: 'merchant_id',
        targetTable: 'merchants',
        targetColumn: 'id',
        enabled: true,
      },
    ],
  });

  // `users` appears once with physical_fk winning over virtual_fk and convention
  const userMatches = suggestions.filter((s) => s.targetTable === 'users');
  assert.equal(userMatches.length, 1);
  assert.equal(userMatches[0].origin, 'physical_fk');

  // Strict score order: physical_fk > virtual_fk > convention
  assert.deepEqual(
    suggestions.map((s) => s.origin),
    ['physical_fk', 'virtual_fk', 'convention'],
  );
  assert.deepEqual(
    suggestions.map((s) => s.targetTable),
    ['users', 'merchants', 'warehouses'],
  );
});

test('suggestSmartJoinClauses avoids duplicate table aliases (u -> u2, u3) and supports typedPrefix filtering', () => {
  assert.equal(generateTableAlias('users', new Set(['o'])), 'u');
  assert.equal(generateTableAlias('users', new Set(['u'])), 'u2');
  assert.equal(generateTableAlias('users', new Set(['u', 'u2'])), 'u3');
  // Avoids reserved SQL short keyword `in` for `invoice_notes`
  const safeAlias = generateTableAlias('invoice_notes', new Set());
  assert.notEqual(safeAlias, 'in');

  const schemaMap = {
    units: ['id', 'user_id'],
    users: ['id', 'name'],
    order_items: ['id', 'unit_id'],
  };

  const suggestions = suggestSmartJoinClauses({
    sqlBeforeCursor: 'SELECT * FROM units u LEFT JOIN ',
    typedPrefix: '`us',
    schemaMap,
    foreignKeyMap: {
      units: [{ columnName: 'user_id', referencedTable: 'users', referencedColumn: 'id' }],
    },
    virtualFkRules: [],
  });

  assert.equal(suggestions.length, 1);
  assert.equal(suggestions[0].targetAlias, 'u2');
  assert.equal(suggestions[0].insertText, 'users u2 ON u2.id = u.user_id');
});

// ==================== 3. Configurable SQL Style Formatter Profiles ====================

test('SQL formatter profile presets, persistence, and JSON normalization work reliably', () => {
  const storage = createMemoryStorage();
  assert.equal(BUILTIN_SQL_FORMATTER_PRESETS.length, 3);
  assert.equal(BUILTIN_SQL_FORMATTER_PRESETS[0].presetName, 'DataGrip 标准 (大写+后置逗号)');
  assert.equal(BUILTIN_SQL_FORMATTER_PRESETS[1].presetName, '紧凑小写风格');
  assert.equal(
    BUILTIN_SQL_FORMATTER_PRESETS[2].presetName,
    '数据仓库前导逗号风格 (Leading Comma)',
  );

  // Default fallback when storage is empty
  assert.deepEqual(loadSqlFormatterProfile(storage), DEFAULT_SQL_FORMATTER_PROFILE);

  // Save and reload leading-comma preset
  const saved = saveSqlFormatterProfile(BUILTIN_SQL_FORMATTER_PRESETS[2], storage);
  assert.equal(saved.commaStyle, 'leading');
  assert.equal(saved.indentSize, 4);
  assert.ok(storage.getItem(SQL_FORMATTER_PROFILE_STORAGE_KEY));
  assert.deepEqual(loadSqlFormatterProfile(storage), BUILTIN_SQL_FORMATTER_PRESETS[2]);

  // Corrupt or partial JSON normalizes safely
  const norm = normalizeSqlFormatterProfile({
    presetName: 'Team Custom',
    keywordCase: 'lower',
    commaStyle: 'leading',
    indentSize: 99, // invalid -> falls back to default 2
  });
  assert.equal(norm.presetName, 'Team Custom');
  assert.equal(norm.keywordCase, 'lower');
  assert.equal(norm.commaStyle, 'leading');
  assert.equal(norm.indentSize, 2);
});

test('formatSqlWithProfile renders trailing vs leading commas and 2 vs 4 space indentation accurately', () => {
  const raw =
    'select u.id, u.username, o.total_amount from users u inner join orders o on o.user_id = u.id where u.status = 1 and o.total_amount >= 100 group by u.id, u.username order by o.total_amount desc limit 20;';

  const trailing = formatSqlWithProfile(raw, BUILTIN_SQL_FORMATTER_PRESETS[0]);
  assert.ok(trailing.includes('SELECT\n  u.id,\n  u.username,\n  o.total_amount\nFROM users u'));
  assert.ok(trailing.includes('INNER JOIN orders o\n  ON o.user_id = u.id'));
  assert.ok(trailing.includes('WHERE u.status = 1\n  AND o.total_amount >= 100'));
  assert.ok(trailing.includes('GROUP BY\n  u.id,\n  u.username'));
  assert.ok(trailing.endsWith('LIMIT 20;'));

  const leading = formatSqlWithProfile(raw, BUILTIN_SQL_FORMATTER_PRESETS[2]);
  assert.ok(
    leading.includes('SELECT\n    u.id\n    , u.username\n    , o.total_amount\nFROM users u'),
  );
  assert.ok(leading.includes('INNER JOIN orders o\n    ON o.user_id = u.id'));
  assert.ok(leading.includes('WHERE u.status = 1\n    AND o.total_amount >= 100'));
  assert.ok(leading.includes('GROUP BY\n    u.id\n    , u.username'));
});

test('formatSqlWithProfile respects keywordCase (upper / lower / preserve) without corrupting qualified column names', () => {
  const raw = 'Select u.order, u.from, u.select From users u Where u.status = 1;';

  const lower = formatSqlWithProfile(raw, {
    ...BUILTIN_SQL_FORMATTER_PRESETS[1],
    keywordCase: 'lower',
  });
  assert.ok(lower.startsWith('select u.order, u.from, u.select\nfrom users u\nwhere u.status = 1;'));

  const preserved = formatSqlWithProfile(raw, {
    ...DEFAULT_SQL_FORMATTER_PROFILE,
    keywordCase: 'preserve',
    alignClauses: false,
  });
  assert.ok(preserved.startsWith('Select u.order, u.from, u.select\nFrom users u\nWhere u.status = 1;'));
});

test('formatSqlWithProfile respects spaceAroundOperators, newlineBeforeAndOr, and keeps BETWEEN ... AND ... intact', () => {
  const raw =
    'SELECT o.id, o.qty * o.price AS amt FROM orders o WHERE o.created_at BETWEEN :startDate AND :endDate AND o.amount >= 50 OR o.vip = 1;';

  const compactOps = formatSqlWithProfile(raw, {
    ...DEFAULT_SQL_FORMATTER_PROFILE,
    alignClauses: false,
    spaceAroundOperators: false,
    newlineBeforeAndOr: false,
  });

  assert.ok(compactOps.includes('o.qty*o.price AS amt'));
  assert.ok(compactOps.includes('o.created_at BETWEEN :startDate AND :endDate AND o.amount>=50 OR o.vip=1;'));

  const splitAndOr = formatSqlWithProfile(raw, {
    ...DEFAULT_SQL_FORMATTER_PROFILE,
    alignClauses: true,
    spaceAroundOperators: true,
    newlineBeforeAndOr: true,
  });

  // BETWEEN :startDate AND :endDate must NOT break onto a new line, while following AND/OR DO break
  assert.ok(splitAndOr.includes('WHERE o.created_at BETWEEN :startDate AND :endDate\n  AND o.amount >= 50\n  OR o.vip = 1;'));
});

test('formatSqlWithProfile strictly preserves string literals, comments, PostgreSQL casts, and :param / #{param} placeholders', () => {
  const raw = `
    -- keep comment: select a,b from c where x=1
    /* block comment: from t where a = 1 and b = 2 */
    select u.id, 'select a, b from fake where x = 1 and y = 2' as txt, u.created_at::date
    from users u
    where u.id = :userId and u.status = #{orderStatus, jdbcType=VARCHAR} and u.tenant = \${tenantId};
  `;

  const formatted = formatSqlWithProfile(raw, BUILTIN_SQL_FORMATTER_PRESETS[0]);
  assert.ok(formatted.includes('-- keep comment: select a,b from c where x=1'));
  assert.ok(formatted.includes('/* block comment: from t where a = 1 and b = 2 */'));
  assert.ok(formatted.includes("'select a, b from fake where x = 1 and y = 2'"));
  assert.ok(formatted.includes('u.created_at::date'));
  assert.ok(formatted.includes('u.id = :userId'));
  assert.ok(formatted.includes('u.status = #{orderStatus, jdbcType=VARCHAR}'));
  assert.ok(formatted.includes('u.tenant = ${tenantId}'));
});

test('formatSqlWithProfile formats WITH CTE, INSERT, UPDATE, DELETE, and UNION ALL statements cleanly', () => {
  const cteUnion = `
    with a as (select id, name from users where active = 1),
    b as (select id, name from archived_users where active = 0)
    select id, name from a union all select id, name from b;
  `;
  const fmtCte = formatSqlWithProfile(cteUnion, BUILTIN_SQL_FORMATTER_PRESETS[0]);
  assert.ok(fmtCte.startsWith('WITH a AS (\n  SELECT\n    id,\n    name\n  FROM users'));
  assert.ok(fmtCte.includes('\n),\nb AS (\n  SELECT'));
  assert.ok(fmtCte.includes('\nUNION ALL\nSELECT'));

  const dml = `
    insert into users (id, username) values (1, 'alice'), (2, 'bob');
    update users set username = 'alice_v2', status = 1 where id = 1 and deleted = 0;
    delete from users where status = 0 and id > 100;
  `;
  const fmtDml = formatSqlWithProfile(dml, BUILTIN_SQL_FORMATTER_PRESETS[0]);
  assert.ok(fmtDml.includes("INSERT INTO users (id, username)\nVALUES\n  (1, 'alice'),\n  (2, 'bob');"));
  assert.ok(
    fmtDml.includes(
      "UPDATE users\nSET\n  username = 'alice_v2',\n  status = 1\nWHERE id = 1\n  AND deleted = 0;",
    ),
  );
  assert.ok(fmtDml.includes('DELETE FROM users\nWHERE status = 0\n  AND id > 100;'));
});

// ==================== 4. CodeEditor & Modal Wiring Verification ====================

test('CodeEditor.vue and SqlFormatterProfileModal.vue wire multi-cursor, rectangular selection, smart JOIN ON, and formatter profile cleanly', () => {
  const codeEditor = fs.readFileSync(path.join(uiRoot, 'src', 'components', 'CodeEditor.vue'), 'utf8');
  const modal = fs.readFileSync(
    path.join(uiRoot, 'src', 'components', 'SqlFormatterProfileModal.vue'),
    'utf8',
  );

  // Multi-cursor & rectangular column block editing
  assert.match(codeEditor, /EditorState\.allowMultipleSelections\.of\(true\)/);
  assert.match(codeEditor, /rectangularSelection\(\)/);
  assert.match(codeEditor, /crosshairCursor\(\)/);
  assert.match(codeEditor, /selectNextOccurrence/);
  assert.match(codeEditor, /key:\s*'Mod-d',\s*run:\s*selectNextOccurrence/);
  assert.match(codeEditor, /key:\s*'Alt-j',\s*run:\s*selectNextOccurrence/);

  // Smart JOIN ON whole-clause autocomplete
  assert.match(codeEditor, /suggestSmartJoinClauses/);
  assert.match(codeEditor, /boost:\s*99/);

  // Formatter profile expose & quick menu emit
  assert.match(codeEditor, /formatWithActiveProfile/);
  assert.match(codeEditor, /open-formatter-profile/);

  // SqlFormatterProfileModal props & emits & features
  assert.match(modal, /visible:\s*boolean/);
  assert.match(modal, /sampleSql\?:\s*string/);
  assert.match(modal, /'apply-to-editor'/);
  assert.match(modal, /保存并格式化当前 SQL/);
  assert.match(modal, /formatSqlWithProfile/);
});
