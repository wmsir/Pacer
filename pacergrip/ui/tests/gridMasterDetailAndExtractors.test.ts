import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  COLUMN_ENUM_DICT_STORAGE_KEY,
  VIRTUAL_FK_STORAGE_KEY,
  computeHorizontalColumnWindow,
  deleteVirtualFkRule,
  estimateColumnAutoFitWidth,
  evaluateConditionalFormats,
  exportRowsAsCode,
  inspectCellWhitespace,
  loadColumnEnumDictOverrides,
  loadVirtualFkRules,
  lookupEnumLabel,
  matchesTablePattern,
  parseEnumDictFromComment,
  resolveChildRelationsForTable,
  resolveColumnEnumDict,
  resolveParentFkForColumn,
  saveColumnEnumDictOverrides,
  saveVirtualFkRules,
  sortRowsMultiColumn,
  upsertVirtualFkRule,
  type ColumnEnumDictOverride,
  type ConditionalFormatRule,
  type VirtualFkRule,
} from '../src/utils/virtualFkAndDict.ts';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, '..');

function createMemoryStorage() {
  const map = new Map<string, string>();
  return {
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null;
    },
    setItem(key: string, value: string) {
      map.set(key, value);
    },
    rawMap: map,
  };
}

test('Virtual FK storage CRUD persists under pacer.virtualFks.v1 and matches exact/glob/wildcard table patterns', () => {
  assert.equal(VIRTUAL_FK_STORAGE_KEY, 'pacer.virtualFks.v1');
  const store = createMemoryStorage();

  // Resilient to empty / invalid JSON
  assert.deepEqual(loadVirtualFkRules(store), []);
  store.setItem(VIRTUAL_FK_STORAGE_KEY, '{bad-json');
  assert.deepEqual(loadVirtualFkRules(store), []);

  const saved = saveVirtualFkRules(
    [
      {
        id: 'r1',
        sourceTablePattern: '*',
        sourceColumn: 'user_id',
        targetTable: 'users',
        targetColumn: 'id',
        enabled: true,
        note: 'Global user FK',
      },
      {
        id: 'r2',
        sourceTablePattern: 'order_*',
        sourceColumn: 'order_no',
        targetTable: 'orders',
        targetColumn: 'order_no',
        enabled: true,
      },
    ],
    store,
  );
  assert.equal(saved.length, 2);
  assert.equal(loadVirtualFkRules(store).length, 2);

  // Upsert existing & insert new
  const afterUpsert = upsertVirtualFkRule(
    {
      id: 'r1',
      sourceTablePattern: '*',
      sourceColumn: 'user_id',
      targetTable: 'users',
      targetColumn: 'uid',
      enabled: false,
    },
    store,
  );
  assert.equal(afterUpsert.find((r) => r.id === 'r1')?.targetColumn, 'uid');
  assert.equal(afterUpsert.find((r) => r.id === 'r1')?.enabled, false);

  const afterDel = deleteVirtualFkRule('r2', store);
  assert.equal(afterDel.length, 1);

  // Table pattern matching
  assert.equal(matchesTablePattern('db_prod.order_items', 'order_*'), true);
  assert.equal(matchesTablePattern('order_items', '*'), true);
  assert.equal(matchesTablePattern('`users`', 'users'), true);
  assert.equal(matchesTablePattern('invoices', 'order_*'), false);
});

test('resolveChildRelationsForTable merges physical, virtual (exact & wildcard), and convention relations with dedup priority', () => {
  const availableTables = ['users', 'orders', 'order_items', 'user_profiles', 'audit_logs'];
  const allFks = {
    'prof1:shop_db:orders': [
      {
        name: 'fk_orders_user',
        columnName: 'user_id',
        referencedTable: 'users',
        referencedColumn: 'id',
      },
    ],
  };
  const virtualRules: VirtualFkRule[] = [
    {
      id: 'v1',
      sourceTablePattern: '*',
      sourceColumn: 'user_id',
      targetTable: 'users',
      targetColumn: 'id',
      enabled: true,
    },
    {
      id: 'v2',
      sourceTablePattern: 'audit_logs',
      sourceColumn: 'actor_id',
      targetTable: 'users',
      targetColumn: 'id',
      enabled: true,
      note: '操作人审计关联',
    },
    {
      id: 'v_disabled',
      sourceTablePattern: 'order_items',
      sourceColumn: 'buyer_id',
      targetTable: 'users',
      targetColumn: 'id',
      enabled: false,
    },
  ];
  const columnsByTable = {
    orders: ['id', 'user_id', 'total'],
    order_items: ['id', 'order_id', 'sku'],
    user_profiles: ['id', 'user_id', 'bio'],
    audit_logs: ['id', 'actor_id', 'action'],
  };

  const rels = resolveChildRelationsForTable(
    'users',
    availableTables,
    allFks,
    virtualRules,
    columnsByTable,
  );

  // orders.user_id is deduplicated and keeps highest-priority 'physical' origin
  const ordersRel = rels.find((r) => r.childTable === 'orders' && r.childColumn === 'user_id');
  assert.ok(ordersRel);
  assert.equal(ordersRel.origin, 'physical');

  // user_profiles.user_id matched by wildcard virtual rule (filtered cleanly by columnsByTable!)
  const profileRel = rels.find((r) => r.childTable === 'user_profiles');
  assert.ok(profileRel);
  assert.equal(profileRel.origin, 'virtual');

  // audit_logs.actor_id matched by exact virtual rule
  const auditRel = rels.find((r) => r.childTable === 'audit_logs' && r.childColumn === 'actor_id');
  assert.ok(auditRel);
  assert.equal(auditRel.origin, 'virtual');

  // order_items does NOT have user_id and v_disabled is off -> excluded from users children
  assert.equal(
    rels.some((r) => r.childTable === 'order_items'),
    false,
  );

  // Convention discovery for orders -> order_items via order_id
  const orderChildren = resolveChildRelationsForTable(
    'orders',
    availableTables,
    {},
    [],
    columnsByTable,
  );
  assert.equal(orderChildren.length, 1);
  assert.deepEqual(orderChildren[0], {
    childTable: 'order_items',
    childColumn: 'order_id',
    masterColumn: 'id',
    origin: 'convention',
  });
});

test('resolveParentFkForColumn prioritizes physical FK > exact virtual FK > wildcard virtual FK > convention', () => {
  const virtualRules: VirtualFkRule[] = [
    {
      id: 'v-wild',
      sourceTablePattern: '*',
      sourceColumn: 'owner_id',
      targetTable: 'users',
      targetColumn: 'id',
      enabled: true,
    },
    {
      id: 'v-exact',
      sourceTablePattern: 'tickets',
      sourceColumn: 'owner_id',
      targetTable: 'agents',
      targetColumn: 'agent_id',
      enabled: true,
    },
  ];

  // Physical wins over everything
  const phys = resolveParentFkForColumn(
    'tickets',
    'owner_id',
    [{ columnName: 'owner_id', referencedTable: 'staff', referencedColumn: 'staff_no' }],
    virtualRules,
    ['users', 'agents', 'staff'],
  );
  assert.equal(phys?.origin, 'physical');
  assert.equal(phys?.referencedTable, 'staff');

  // Exact virtual rule beats '*' wildcard rule
  const exactVirt = resolveParentFkForColumn('tickets', 'owner_id', [], virtualRules);
  assert.equal(exactVirt?.origin, 'virtual');
  assert.equal(exactVirt?.referencedTable, 'agents');
  assert.equal(exactVirt?.referencedColumn, 'agent_id');

  // Wildcard virtual rule works on other tables
  const wildVirt = resolveParentFkForColumn('projects', 'owner_id', [], virtualRules);
  assert.equal(wildVirt?.origin, 'virtual');
  assert.equal(wildVirt?.referencedTable, 'users');

  // Convention maps category_id -> categories.id
  const conv = resolveParentFkForColumn(
    'products',
    'category_id',
    [],
    [],
    ['products', 'categories'],
  );
  assert.equal(conv?.origin, 'convention');
  assert.equal(conv?.referencedTable, 'categories');
  assert.equal(conv?.referencedColumn, 'id');
});

test('parseEnumDictFromComment parses all Chinese/English comment patterns, preserves leading zeros, and supports custom overrides', () => {
  assert.equal(COLUMN_ENUM_DICT_STORAGE_KEY, 'pacer.columnEnumDicts.v1');

  const d1 = parseEnumDictFromComment('状态: 02-待核保, 04-已生效, 10-已退保');
  assert.deepEqual(d1, [
    { code: '02', label: '待核保' },
    { code: '04', label: '已生效' },
    { code: '10', label: '已退保' },
  ]);
  assert.equal(lookupEnumLabel('04', d1), '已生效');
  assert.equal(lookupEnumLabel('99', d1), null);
  assert.equal(lookupEnumLabel(null, d1), null);

  const d2 = parseEnumDictFromComment('0:禁用 1:启用');
  assert.deepEqual(d2, [
    { code: '0', label: '禁用' },
    { code: '1', label: '启用' },
  ]);
  assert.equal(lookupEnumLabel(0, d2), '禁用');
  assert.equal(lookupEnumLabel(1, d2), '启用');

  const d3 = parseEnumDictFromComment('类型(1=个人, 2=企业)');
  assert.deepEqual(d3, [
    { code: '1', label: '个人' },
    { code: '2', label: '企业' },
  ]);

  const d4 = parseEnumDictFromComment('A-草稿/B-审核中');
  assert.deepEqual(d4, [
    { code: 'A', label: '草稿' },
    { code: 'B', label: '审核中' },
  ]);
  assert.equal(lookupEnumLabel('a', d4), '草稿');

  // Non-enum prose & dates must not produce false positives
  assert.deepEqual(parseEnumDictFromComment('创建时间 2026-01-01'), []);
  assert.deepEqual(parseEnumDictFromComment('用户手机号'), []);

  // Custom override storage & merge precedence
  const store = createMemoryStorage();
  const overrides: ColumnEnumDictOverride[] = [
    {
      id: 'ov1',
      tablePattern: 'prp_policy',
      columnName: 'businessstatus',
      entries: [
        { code: '04', label: '正式承保' },
        { code: '99', label: '已注销' },
      ],
      enabled: true,
    },
  ];
  saveColumnEnumDictOverrides(overrides, store);
  const loaded = loadColumnEnumDictOverrides(store);
  assert.equal(loaded.length, 1);

  const merged = resolveColumnEnumDict(
    'prp_policy',
    'businessstatus',
    '状态: 02-待核保, 04-已生效',
    loaded,
  );
  assert.equal(lookupEnumLabel('02', merged), '待核保');
  assert.equal(lookupEnumLabel('04', merged), '正式承保');
  assert.equal(lookupEnumLabel('99', merged), '已注销');
});

test('exportRowsAsCode generates idiomatic TypeScript interfaces/fixtures and Java records/List.of', () => {
  const cols = ['id', 'user_name', 'amount', 'is_active', 'note'];
  const rows = [
    { id: 1001, user_name: 'Alice', amount: 88.5, is_active: true, note: null },
    { id: 1002, user_name: 'Bob "B"', amount: 120, is_active: false, note: 'VIP' },
  ];

  const ts = exportRowsAsCode('typescript', 'order_items', cols, rows);
  assert.ok(ts.includes('export interface OrderItemsRow {'));
  assert.ok(ts.includes('id: number;'));
  assert.ok(ts.includes('is_active: boolean;'));
  assert.ok(ts.includes('note: string | null;'));
  assert.ok(ts.includes('export const orderItemsFixtures: OrderItemsRow[] = ['));
  assert.ok(ts.includes('note: null'));

  const java = exportRowsAsCode('java', 'order_items', cols, rows);
  assert.ok(java.includes('public record OrderItemsRow('));
  assert.ok(java.includes('Long id'));
  assert.ok(java.includes('Double amount'));
  assert.ok(java.includes('Boolean isActive'));
  assert.ok(java.includes('List.of('));
  assert.ok(java.includes('new OrderItemsRow(1001L, "Alice", 88.5d, true, null)'));
});

test('exportRowsAsCode generates Go structs, Python Pandas DataFrame, Pytest fixtures, and MyBatis ResultMap XML', () => {
  const cols = ['id', 'order_code', 'paid', 'remark'];
  const rows = [
    { id: 1, order_code: 'ORD-01', paid: true, remark: null },
    { id: 2, order_code: 'ORD-02', paid: false, remark: 'A & B <test>' },
  ];

  const goCode = exportRowsAsCode('go', 'sales_orders', cols, rows);
  assert.ok(goCode.includes('type SalesOrdersRow struct {'));
  assert.ok(goCode.includes('OrderCode string `json:"order_code"`'));
  assert.ok(goCode.includes('[]SalesOrdersRow{'));

  const pandas = exportRowsAsCode('python_pandas', 'sales_orders', cols, rows);
  assert.ok(pandas.includes('import pandas as pd'));
  assert.ok(pandas.includes('df = pd.DataFrame(['));
  assert.ok(pandas.includes('"paid": True'));
  assert.ok(pandas.includes('"remark": None'));

  const pytest = exportRowsAsCode('pytest', 'sales_orders', cols, rows);
  assert.ok(pytest.includes('@pytest.fixture'));
  assert.ok(pytest.includes('def sales_orders_rows():'));
  assert.ok(pytest.includes('return ['));

  const mybatis = exportRowsAsCode('mybatis', 'sales_orders', cols, rows);
  assert.ok(mybatis.includes('<resultMap id="SalesOrdersMap" type="SalesOrders">'));
  assert.ok(mybatis.includes('<id column="id" property="id" jdbcType="BIGINT"/>'));
  assert.ok(mybatis.includes('<result column="order_code" property="orderCode" jdbcType="VARCHAR"/>'));
  assert.ok(mybatis.includes('</resultMap>'));
});

test('evaluateConditionalFormats supports all 8 operators, disabled rules, and cell-over-row scope precedence', () => {
  const rules: ConditionalFormatRule[] = [
    { id: 'r-row', column: 'status', op: '=', value: 'FAILED', scope: 'row', color: 'red', enabled: true },
    { id: 'r-gt', column: 'amount', op: '>', value: '100', scope: 'cell', color: 'green', enabled: true },
    { id: 'r-lt', column: 'amount', op: '<', value: '0', scope: 'cell', color: 'amber', enabled: true },
    { id: 'r-null', column: 'remark', op: 'is_null', value: '', scope: 'cell', color: 'purple', enabled: true },
    { id: 'r-empty', column: 'code', op: 'empty_str', value: '', scope: 'cell', color: 'blue', enabled: true },
    { id: 'r-contains', column: 'note', op: 'contains', value: 'urgent', scope: 'cell', color: 'red', enabled: true },
    { id: 'r-disabled', column: 'status', op: '!=', value: 'OK', scope: 'cell', color: 'blue', enabled: false },
  ];

  const row = { status: 'FAILED', amount: 250, remark: null, code: '', note: 'URGENT check' };

  // Cell rule (amount > 100 -> green) takes precedence over row rule (status = FAILED -> red)
  assert.equal(evaluateConditionalFormats(rules, row, 'amount', 250)?.color, 'green');
  assert.equal(evaluateConditionalFormats(rules, row, 'amount', 250)?.scope, 'cell');

  // Unmatched cell in same row inherits row highlight (red)
  const statusMatch = evaluateConditionalFormats(rules, row, 'status', 'FAILED');
  assert.equal(statusMatch?.color, 'red');
  assert.equal(statusMatch?.scope, 'row');

  assert.equal(evaluateConditionalFormats(rules, row, 'remark', null)?.color, 'purple');
  assert.equal(evaluateConditionalFormats(rules, row, 'code', '')?.color, 'blue');
  assert.equal(evaluateConditionalFormats(rules, row, 'note', 'URGENT check')?.color, 'red');

  // Test not_null and != explicitly
  const extraRules: ConditionalFormatRule[] = [
    { id: 'r-nn', column: 'tag', op: 'not_null', value: '', scope: 'cell', color: 'green', enabled: true },
    { id: 'r-ne', column: 'env', op: '!=', value: 'DEV', scope: 'cell', color: 'amber', enabled: true },
  ];
  assert.equal(evaluateConditionalFormats(extraRules, { tag: 'v1', env: 'PROD' }, 'tag', 'v1')?.color, 'green');
  assert.equal(evaluateConditionalFormats(extraRules, { tag: 'v1', env: 'PROD' }, 'env', 'PROD')?.color, 'amber');
  assert.equal(evaluateConditionalFormats(extraRules, { tag: null, env: 'DEV' }, 'env', 'DEV'), null);
});

test('inspectCellWhitespace distinguishes NULL, empty string, leading/trailing spaces, tabs, CRLF/LF, and zero-width chars', () => {
  const nullInfo = inspectCellWhitespace(null);
  assert.equal(nullInfo.isNull, true);
  assert.equal(nullInfo.isEmptyString, false);
  assert.equal(nullInfo.visualPreview, '<NULL>');

  const emptyInfo = inspectCellWhitespace('');
  assert.equal(emptyInfo.isNull, false);
  assert.equal(emptyInfo.isEmptyString, true);
  assert.equal(emptyInfo.visualPreview, '""');

  const dirty = inspectCellWhitespace('  hello\tworld\r\nline2\n\u200B ');
  assert.equal(dirty.isNull, false);
  assert.equal(dirty.isEmptyString, false);
  assert.equal(dirty.leadingSpaces, 2);
  assert.equal(dirty.trailingSpaces, 1);
  assert.equal(dirty.hasTab, true);
  assert.equal(dirty.hasNewline, true);
  assert.equal(dirty.crlfCount, 1);
  assert.equal(dirty.lfCount, 1);
  assert.equal(dirty.hasZeroWidth, true);
  assert.equal(dirty.zeroWidthCount, 1);
  assert.equal(dirty.visualPreview, '··hello⇥world↵line2↵◌·');

  const clean = inspectCellWhitespace('normal text');
  assert.equal(clean.hasAnyAnomaly, false);
  assert.equal(clean.visualPreview, 'normal text');
});

test('sortRowsMultiColumn sorts deterministically by multiple priority columns with NULLs last and preserves immutability', () => {
  const rows = [
    { dept: 'B', score: 90, name: 'Zoe' },
    { dept: 'A', score: 80, name: 'Bob' },
    { dept: 'A', score: 95, name: 'Amy' },
    { dept: 'A', score: 80, name: 'Alan' },
    { dept: null, score: 100, name: 'NullDept' },
    { dept: 'A', score: null, name: 'NullScore' },
  ];
  const snapshot = JSON.stringify(rows);

  const sorted = sortRowsMultiColumn(rows, [
    { col: 'dept', dir: 'asc' },
    { col: 'score', dir: 'desc' },
    { col: 'name', dir: 'asc' },
  ]);

  // Input array not mutated
  assert.equal(JSON.stringify(rows), snapshot);

  assert.deepEqual(
    sorted.map((r) => r.name),
    ['Amy', 'Alan', 'Bob', 'NullScore', 'Zoe', 'NullDept'],
  );
});

test('computeHorizontalColumnWindow virtualizes 120-column wide tables with exact pixel spacers', () => {
  const widths = Array.from({ length: 120 }, (_, i) => (i % 3 === 0 ? 150 : 100));
  const totalExpected = widths.reduce((acc, w) => acc + w, 0);

  // Scrolled to start
  const w0 = computeHorizontalColumnWindow(widths, 0, 800, 200);
  assert.equal(w0.start, 0);
  assert.equal(w0.leftSpacerPx, 0);
  assert.ok(w0.end < 20);
  assert.equal(w0.totalWidthPx, totalExpected);

  // Scrolled to middle (5000px)
  const wMid = computeHorizontalColumnWindow(widths, 5000, 900, 240);
  assert.ok(wMid.start > 25);
  assert.ok(wMid.end < 75);
  const visWidth = wMid.visibleIndices.reduce((acc, idx) => acc + widths[idx], 0);
  assert.equal(wMid.leftSpacerPx + visWidth + wMid.rightSpacerPx, totalExpected);

  // Scrolled past far right
  const wEnd = computeHorizontalColumnWindow(widths, totalExpected, 900, 200);
  assert.equal(wEnd.end, 120);
  assert.equal(wEnd.rightSpacerPx, 0);

  // Empty edge case
  const wEmpty = computeHorizontalColumnWindow([], 0, 800);
  assert.deepEqual(wEmpty, {
    start: 0,
    end: 0,
    leftSpacerPx: 0,
    rightSpacerPx: 0,
    totalWidthPx: 0,
    visibleIndices: [],
  });
});

test('estimateColumnAutoFitWidth scales properly for CJK text, enum labels, and respects bounds', () => {
  const narrow = estimateColumnAutoFitWidth('id', [1, 2, 3]);
  const wideCjk = estimateColumnAutoFitWidth('status', ['04'], {
    enumDict: [{ code: '04', label: '保单正式核保通过生效' }],
  });
  const huge = estimateColumnAutoFitWidth('payload', ['x'.repeat(500)]);

  assert.ok(narrow >= 72 && narrow <= 180);
  assert.ok(wideCjk > narrow + 60);
  assert.equal(huge, 520);
});

test('ResultGrid, CellPreviewDrawer, and VirtualFkDictModal wire all Pro v2 features cleanly with zero tech-stack leakage', () => {
  const gridSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultGrid.vue'), 'utf8');
  const drawerSrc = fs.readFileSync(path.join(uiRoot, 'src/components/CellPreviewDrawer.vue'), 'utf8');
  const modalSrc = fs.readFileSync(path.join(uiRoot, 'src/components/VirtualFkDictModal.vue'), 'utf8');

  // Backward-compatible ResultGrid API + new prop/emit
  assert.ok(gridSrc.includes('defineExpose({ clearDraft, pruneTabState })'));
  assert.ok(gridSrc.includes('allForeignKeysByKey?: Record<string, ForeignKeyMeta[]>'));
  assert.ok(gridSrc.includes("(e: 'open-virtual-fk-modal'): void"));

  // Master-Detail panel + shortcut + virtual FK modal wiring
  assert.ok(gridSrc.includes('resolveChildRelationsForTable'));
  assert.ok(gridSrc.includes('子表联动'));
  assert.ok(gridSrc.includes('查看关联子表 (Master-Detail'));
  assert.ok(gridSrc.includes("ev.key === 'ArrowDown'"));
  assert.ok(gridSrc.includes('VirtualFkDictModal'));

  // Comment enum dictionary inline badges + editor options
  assert.ok(gridSrc.includes('字典翻译'));
  assert.ok(gridSrc.includes('enum-dict-pill'));
  assert.ok(gridSrc.includes('editingEnumMergedOptions'));

  // Shift+Click multi-column priority sort + Pin Left/Right + Auto-Fit + Wide Table Virtualization
  assert.ok(gridSrc.includes('sortRowsMultiColumn'));
  assert.ok(gridSrc.includes('sort-priority-badge'));
  assert.ok(gridSrc.includes('pinned-col-right'));
  assert.ok(gridSrc.includes('固定到左侧'));
  assert.ok(gridSrc.includes('固定到右侧'));
  assert.ok(gridSrc.includes('col-resizer'));
  assert.ok(gridSrc.includes('自适应全部列宽'));
  assert.ok(gridSrc.includes('computeHorizontalColumnWindow'));

  // Conditional formatting + Whitespace toggle + Code/ORM extractors
  assert.ok(gridSrc.includes('cond-format-popover'));
  assert.ok(gridSrc.includes('空白显影'));
  assert.ok(gridSrc.includes('empty-str-pill'));
  assert.ok(gridSrc.includes('exportRowsAsCode'));
  assert.ok(gridSrc.includes('MyBatis ResultMap XML'));

  // CellPreviewDrawer invisible-character diagnostics + enum label
  assert.ok(drawerSrc.includes('inspectCellWhitespace'));
  assert.ok(drawerSrc.includes('不可见字符诊断'));
  assert.ok(drawerSrc.includes('resolvedEnumLabel'));

  // VirtualFkDictModal two tabs + quick presets
  assert.ok(modalSrc.includes('虚拟外键规则'));
  assert.ok(modalSrc.includes('字段枚举字典覆写'));
  assert.ok(modalSrc.includes('*.user_id → users.id'));

  // Strict copy policy check on new/edited UI components (no tech-stack exposure)
  const forbidden =
    /\b(?:Tauri|TanStack|CodeMirror|Electron|WebView2|WebAssembly|SQLCipher)\b|Vue\s*3|Rust\s*原生|github\.com\/wmsir/i;
  assert.equal(forbidden.test(modalSrc), false);
  assert.equal(forbidden.test(drawerSrc), false);
});
