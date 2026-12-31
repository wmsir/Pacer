import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ALL_DB_PRIVILEGES,
  PACER_DB_OBJECT_MIME,
  buildDbObjectDragPayload,
  buildFindInDatabaseLocateSql,
  buildFullAlterTableDdl,
  buildFullCreateTableDdl,
  buildLocalWholeDbDiffPreview,
  buildRoutineCallTemplate,
  computeForceDirectedErdLayout,
  computeLayeredErdLayout,
  formatApproxRowCount,
  generateErdForwardDdl,
  generateErdMermaid,
  generateErdPlantUml,
  generateUserPrivilegeSql,
  parseDbObjectDragPayload,
  resolveProfileColorTag,
  splitDdlStatements,
  topologicalSortTables,
  type ErdForeignKeyModel,
  type ErdTableModel,
} from '../src/utils/erdForwardDdl.ts';

const SAMPLE_ERD_TABLES: ErdTableModel[] = [
  {
    tableName: 'order_items',
    comment: '订单明细表',
    columns: [
      { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true, autoIncrement: true },
      { name: 'order_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
      { name: 'sku_code', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
    ],
  },
  {
    tableName: 'orders',
    comment: '订单主表',
    columns: [
      { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true, autoIncrement: true },
      { name: 'customer_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
      { name: 'order_no', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: false },
    ],
  },
  {
    tableName: 'customers',
    comment: '客户主表',
    columns: [
      { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true, autoIncrement: true },
      { name: 'name', dataType: 'VARCHAR(128)', nullable: false, isPrimaryKey: false, comment: '客户名称' },
    ],
  },
];

const SAMPLE_ERD_FKS: ErdForeignKeyModel[] = [
  {
    id: 'fk1',
    name: 'fk_orders_customer',
    fromTable: 'orders',
    fromColumn: 'customer_id',
    toTable: 'customers',
    toColumn: 'id',
    onDelete: 'RESTRICT',
    onUpdate: 'CASCADE',
  },
  {
    id: 'fk2',
    name: 'fk_items_order',
    fromTable: 'order_items',
    fromColumn: 'order_id',
    toTable: 'orders',
    toColumn: 'id',
    onDelete: 'CASCADE',
    onUpdate: 'CASCADE',
  },
];

test('topologicalSortTables orders parent tables before child tables and handles cycles', () => {
  const topo = topologicalSortTables(
    ['order_items', 'orders', 'customers'],
    SAMPLE_ERD_FKS,
  );
  assert.equal(topo.hasCycle, false);
  assert.deepEqual(topo.ordered, ['customers', 'orders', 'order_items']);

  // Self-referencing FK should NOT be treated as a cycle
  const selfRef = topologicalSortTables(
    ['categories'],
    [{ fromTable: 'categories', toTable: 'categories' }],
  );
  assert.equal(selfRef.hasCycle, false);
  assert.deepEqual(selfRef.ordered, ['categories']);

  // True 2-node cycle reports hasCycle and lists cycle tables
  const cyclic = topologicalSortTables(
    ['node_a', 'node_b'],
    [
      { fromTable: 'node_a', toTable: 'node_b' },
      { fromTable: 'node_b', toTable: 'node_a' },
    ],
  );
  assert.equal(cyclic.hasCycle, true);
  assert.equal(cyclic.cycleTables.length, 2);
});

test('generateErdForwardDdl generates topologically ordered DDL, reverse drops, and deferred cyclic FKs', () => {
  const res = generateErdForwardDdl(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS, {
    engineKey: 'mysql',
    dbName: 'shop',
    dropIfExists: true,
    includeForeignKeys: true,
    includeComments: true,
  });

  assert.deepEqual(res.orderedTables, ['customers', 'orders', 'order_items']);
  assert.equal(res.warnings.length, 0);

  // Drop order must be child-first
  const dropItemsIdx = res.sql.indexOf('DROP TABLE IF EXISTS `shop`.`order_items`;');
  const dropCustomersIdx = res.sql.indexOf('DROP TABLE IF EXISTS `shop`.`customers`;');
  assert.ok(dropItemsIdx >= 0 && dropCustomersIdx > dropItemsIdx);

  // Create order must be parent-first
  const createCustomersIdx = res.sql.indexOf('CREATE TABLE `shop`.`customers`');
  const createOrdersIdx = res.sql.indexOf('CREATE TABLE `shop`.`orders`');
  const createItemsIdx = res.sql.indexOf('CREATE TABLE `shop`.`order_items`');
  assert.ok(createCustomersIdx < createOrdersIdx && createOrdersIdx < createItemsIdx);
  assert.ok(res.sql.includes('ON DELETE CASCADE ON UPDATE CASCADE'));

  // PostgreSQL dialect uses BIGSERIAL & COMMENT ON TABLE/COLUMN
  const pgRes = generateErdForwardDdl(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS, {
    engineKey: 'postgres',
    dbName: 'public',
  });
  assert.ok(pgRes.sql.includes('BIGSERIAL'));
  assert.ok(pgRes.sql.includes('COMMENT ON TABLE "public"."customers"'));

  // Cyclic FK automatically defers to ALTER TABLE ADD CONSTRAINT
  const cyclicRes = generateErdForwardDdl(
    [
      {
        tableName: 'a',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'b_id', dataType: 'BIGINT', nullable: true, isPrimaryKey: false },
        ],
      },
      {
        tableName: 'b',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'a_id', dataType: 'BIGINT', nullable: true, isPrimaryKey: false },
        ],
      },
    ],
    [
      { id: '1', fromTable: 'a', fromColumn: 'b_id', toTable: 'b', toColumn: 'id' },
      { id: '2', fromTable: 'b', fromColumn: 'a_id', toTable: 'a', toColumn: 'id' },
    ],
    { engineKey: 'mysql' },
  );
  assert.equal(cyclicRes.warnings.length, 1);
  assert.ok(cyclicRes.sql.includes('ALTER TABLE `a` ADD CONSTRAINT'));
});

test('generateErdMermaid and generateErdPlantUml produce valid diagram specs', () => {
  const mmd = generateErdMermaid(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS);
  assert.ok(mmd.startsWith('erDiagram'));
  assert.ok(mmd.includes('BIGINT id PK'));
  assert.ok(mmd.includes('BIGINT customer_id FK'));
  assert.ok(mmd.includes('customers ||--o{ orders : "customer_id -> id"'));

  const puml = generateErdPlantUml(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS);
  assert.ok(puml.startsWith('@startuml'));
  assert.ok(puml.endsWith('@enduml'));
  assert.ok(puml.includes('entity "customers" as customers'));
  assert.ok(puml.includes('<<PK>>'));
  assert.ok(puml.includes('<<FK>>'));
  assert.ok(puml.includes('orders ||--o{ order_items : "order_id -> id"'));
});

test('computeLayeredErdLayout and computeForceDirectedErdLayout produce valid non-overlapping positions', () => {
  const layered = computeLayeredErdLayout(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS);
  assert.equal(layered.customers.layer, 0);
  assert.equal(layered.orders.layer, 1);
  assert.equal(layered.order_items.layer, 2);
  assert.ok(layered.customers.y < layered.orders.y);
  assert.ok(layered.orders.y < layered.order_items.y);

  const forced = computeForceDirectedErdLayout(SAMPLE_ERD_TABLES, SAMPLE_ERD_FKS, 60);
  const list = Object.values(forced);
  assert.equal(list.length, 3);
  for (let i = 0; i < list.length; i += 1) {
    for (let j = i + 1; j < list.length; j += 1) {
      const a = list[i];
      const b = list[j];
      const overlapsX = a.x < b.x + b.width && a.x + a.width > b.x;
      const overlapsY = a.y < b.y + b.height && a.y + a.height > b.y;
      assert.equal(overlapsX && overlapsY, false, `Cards ${a.tableName} and ${b.tableName} must not overlap`);
    }
  }
});

test('buildFullCreateTableDdl supports all 7 designer tabs and splitDdlStatements preserves trigger blocks', () => {
  const ddl = buildFullCreateTableDdl(
    {
      dbName: 'erp',
      tableName: 'policy_orders',
      columns: [
        {
          name: 'id',
          dataType: 'BIGINT',
          length: '',
          nullable: false,
          primaryKey: true,
          autoIncrement: true,
          unsigned: true,
          defaultValue: '',
          comment: '主键',
        },
        {
          name: 'customer_id',
          dataType: 'BIGINT',
          length: '',
          nullable: false,
          primaryKey: false,
          defaultValue: '',
          comment: '客户ID',
        },
        {
          name: 'title',
          dataType: 'VARCHAR',
          length: '255',
          nullable: false,
          defaultValue: '',
          comment: '标题',
        },
        {
          name: 'amount',
          dataType: 'DECIMAL(18,2)',
          nullable: false,
          defaultValue: '0.00',
          comment: '金额',
        },
        {
          name: 'created_at',
          dataType: 'DATETIME',
          nullable: false,
          defaultValue: 'CURRENT_TIMESTAMP',
          comment: '创建时间',
        },
      ],
      indexes: [
        { name: 'idx_title_prefix', indexKind: 'NORMAL', columns: 'title(64), created_at', method: 'BTREE' },
        { name: 'ft_title', indexKind: 'FULLTEXT', columns: 'title' },
      ],
      foreignKeys: [
        {
          name: 'fk_po_customer',
          columns: 'customer_id',
          refTable: 'customers',
          refColumns: 'id',
          onDelete: 'RESTRICT',
          onUpdate: 'CASCADE',
        },
      ],
      checks: [
        { name: 'chk_amount_nonneg', expression: 'amount >= 0', enforced: true },
      ],
      triggers: [
        {
          name: 'trg_po_bi',
          timing: 'BEFORE',
          event: 'INSERT',
          body: 'SET NEW.created_at = COALESCE(NEW.created_at, CURRENT_TIMESTAMP);',
        },
      ],
      partition: {
        enabled: true,
        method: 'RANGE',
        expression: 'YEAR(created_at)',
        definitions: [
          { name: 'p2025', valuesExpr: '2026' },
          { name: 'pmax', valuesExpr: 'MAXVALUE' },
        ],
      },
      options: {
        engine: 'InnoDB',
        charset: 'utf8mb4',
        collation: 'utf8mb4_0900_ai_ci',
        autoIncrementStart: '10001',
        comment: '保单订单主表',
      },
    },
    'mysql',
  );

  assert.ok(ddl.includes('`id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT'));
  assert.ok(ddl.includes('KEY `idx_title_prefix` (`title`(64), `created_at`) USING BTREE'));
  assert.ok(ddl.includes('FULLTEXT KEY `ft_title` (`title`)'));
  assert.ok(ddl.includes('CONSTRAINT `fk_po_customer` FOREIGN KEY (`customer_id`) REFERENCES `erp`.`customers` (`id`) ON DELETE RESTRICT ON UPDATE CASCADE'));
  assert.ok(ddl.includes('CONSTRAINT `chk_amount_nonneg` CHECK (amount >= 0)'));
  assert.ok(ddl.includes("ENGINE=InnoDB AUTO_INCREMENT=10001 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='保单订单主表'"));
  assert.ok(ddl.includes('PARTITION BY RANGE (YEAR(created_at))'));
  assert.ok(ddl.includes('PARTITION `pmax` VALUES LESS THAN MAXVALUE'));
  assert.ok(ddl.includes('CREATE TRIGGER `erp`.`trg_po_bi`'));

  // splitDdlStatements must keep the CREATE TABLE and CREATE TRIGGER as 2 intact statements
  const split = splitDdlStatements(ddl);
  assert.equal(split.length, 2);
  assert.ok(split[0].startsWith('CREATE TABLE'));
  assert.ok(split[1].startsWith('CREATE TRIGGER'));
  assert.ok(split[1].includes('END'));
});

test('buildFullAlterTableDdl generates incremental ALTER statements across columns, indexes, FKs, checks, triggers, partitions, and options', () => {
  const res = buildFullAlterTableDdl(
    {
      dbName: 'erp',
      tableName: 'policy_orders',
      originalColumns: [
        { name: 'id', dataType: 'BIGINT', nullable: false },
        { name: 'old_col', dataType: 'VARCHAR(32)', nullable: true },
        { name: 'obsolete_col', dataType: 'INT', nullable: true },
      ],
      draftColumns: [
        { originalName: 'id', name: 'id', dataType: 'BIGINT', nullable: false, defaultValue: '', comment: '' },
        {
          originalName: 'old_col',
          name: 'biz_code',
          dataType: 'VARCHAR(64)',
          nullable: false,
          defaultValue: '',
          comment: '业务编码',
        },
        { originalName: 'obsolete_col', name: 'obsolete_col', dataType: 'INT', nullable: true, defaultValue: '', comment: '', deleted: true },
        { name: 'extra_tag', dataType: 'VARCHAR(32)', nullable: true, defaultValue: 'NONE', comment: '标签', isNew: true },
      ],
      originalIndexes: [{ name: 'idx_old', unique: false, columns: ['old_col'] }],
      draftIndexes: [
        { originalName: 'idx_old', name: 'idx_old', indexKind: 'NORMAL', columns: 'old_col', deleted: true },
        { name: 'uk_biz_code', indexKind: 'UNIQUE', columns: 'biz_code(32)', method: 'BTREE', isNew: true },
      ],
      originalForeignKeys: [
        { name: 'fk_old', columnName: 'old_col', referencedTable: 'ref_t', referencedColumn: 'id' },
      ],
      draftForeignKeys: [
        { originalName: 'fk_old', name: 'fk_old', columns: 'old_col', refTable: 'ref_t', refColumns: 'id', onDelete: 'RESTRICT', onUpdate: 'RESTRICT', deleted: true },
        { name: 'fk_new', columns: 'biz_code', refTable: 'biz_dict', refColumns: 'code', onDelete: 'SET NULL', onUpdate: 'CASCADE', isNew: true },
      ],
      draftChecks: [
        { name: 'chk_tag', expression: "extra_tag <> ''", enforced: true, isNew: true },
      ],
      draftTriggers: [
        { originalName: 'trg_old', name: 'trg_old', timing: 'BEFORE', event: 'INSERT', body: '', deleted: true },
        { name: 'trg_new', timing: 'AFTER', event: 'UPDATE', body: 'SET @x = 1;', isNew: true },
      ],
      partition: {
        enabled: true,
        method: 'HASH',
        expression: 'id',
        hashCount: 8,
        definitions: [],
      },
      originalOptions: { engine: 'MyISAM', charset: 'utf8', comment: '旧注释' },
      draftOptions: { engine: 'InnoDB', charset: 'utf8mb4', collation: 'utf8mb4_unicode_ci', autoIncrementStart: '500', comment: '新注释' },
    },
    'mysql',
  );

  const joined = res.statements.join('\n');
  assert.ok(joined.includes('CHANGE COLUMN `old_col` `biz_code` VARCHAR(64) NOT NULL'));
  assert.ok(joined.includes('DROP COLUMN `obsolete_col`'));
  assert.ok(joined.includes("ADD COLUMN `extra_tag` VARCHAR(32) NULL DEFAULT 'NONE'"));
  assert.ok(joined.includes('DROP INDEX `idx_old`'));
  assert.ok(joined.includes('ADD UNIQUE INDEX `uk_biz_code` (`biz_code`(32)) USING BTREE'));
  assert.ok(joined.includes('DROP FOREIGN KEY `fk_old`'));
  assert.ok(joined.includes('ADD CONSTRAINT `fk_new` FOREIGN KEY (`biz_code`) REFERENCES `erp`.`biz_dict` (`code`) ON DELETE SET NULL ON UPDATE CASCADE'));
  assert.ok(joined.includes("ADD CONSTRAINT `chk_tag` CHECK (extra_tag <> '')"));
  assert.ok(joined.includes('DROP TRIGGER IF EXISTS `erp`.`trg_old`'));
  assert.ok(joined.includes('CREATE TRIGGER `erp`.`trg_new`'));
  assert.ok(joined.includes('PARTITION BY HASH (id)'));
  assert.ok(joined.includes('PARTITIONS 8'));
  assert.ok(joined.includes('ENGINE=InnoDB'));
  assert.ok(joined.includes('CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci'));
  assert.ok(joined.includes('AUTO_INCREMENT=500'));
  assert.ok(res.warnings.length > 0); // Drop column warning
});

test('generateUserPrivilegeSql handles MySQL/TiDB, PostgreSQL/openGauss, SQL Server, and Oracle dialects', () => {
  assert.equal(ALL_DB_PRIVILEGES.length, 9);

  // MySQL create + grant
  const myCreate = generateUserPrivilegeSql({
    engineKey: 'tidb',
    mode: 'create_user',
    username: 'svc_bi',
    host: '10.0.%',
    password: 'Secret!123',
    locked: false,
  });
  assert.ok(myCreate.statements[0].includes("CREATE USER IF NOT EXISTS 'svc_bi'@'10.0.%' IDENTIFIED BY 'Secret!123';"));
  assert.equal(myCreate.statements.at(-1), 'FLUSH PRIVILEGES;');

  const myGrant = generateUserPrivilegeSql({
    engineKey: 'mysql',
    mode: 'grant',
    username: 'svc_bi',
    host: '%',
    database: 'analytics',
    table: 'orders',
    privileges: ['SELECT', 'INSERT', 'EXECUTE'],
    withGrantOption: true,
  });
  assert.ok(
    myGrant.statements[0].includes(
      "GRANT SELECT, INSERT, EXECUTE ON `analytics`.`orders` TO 'svc_bi'@'%' WITH GRANT OPTION;",
    ),
  );

  // PostgreSQL / openGauss
  const pgGrant = generateUserPrivilegeSql({
    engineKey: 'opengauss',
    mode: 'grant',
    username: 'analyst',
    database: 'finance',
    table: '*',
    privileges: ['SELECT', 'CREATE', 'EXECUTE', 'DROP'],
  });
  const pgJoined = pgGrant.statements.join('\n');
  assert.ok(pgJoined.includes('GRANT USAGE ON SCHEMA "finance" TO "analyst";'));
  assert.ok(pgJoined.includes('GRANT SELECT ON ALL TABLES IN SCHEMA "finance" TO "analyst";'));
  assert.ok(pgJoined.includes('GRANT CREATE ON SCHEMA "finance" TO "analyst";'));
  assert.ok(pgJoined.includes('GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA "finance" TO "analyst";'));
  assert.ok(pgGrant.warnings.some((w) => w.includes('DROP')));

  // SQL Server
  const mssqlCreate = generateUserPrivilegeSql({
    engineKey: 'sqlserver',
    mode: 'create_user',
    username: 'app_user',
    password: 'Strong#Password1',
    database: 'SalesDb',
    locked: true,
  });
  assert.ok(mssqlCreate.statements.some((s) => s.includes("CREATE LOGIN [app_user] WITH PASSWORD = N'Strong#Password1';")));
  assert.ok(mssqlCreate.statements.some((s) => s.includes('CREATE USER [app_user] FOR LOGIN [app_user];')));
  assert.ok(mssqlCreate.statements.some((s) => s.includes('ALTER LOGIN [app_user] DISABLE;')));

  // Oracle
  const oraRevoke = generateUserPrivilegeSql({
    engineKey: 'oracle',
    mode: 'revoke',
    username: 'report_ro',
    database: 'HR',
    table: 'EMPLOYEES',
    privileges: ['SELECT', 'UPDATE'],
  });
  assert.ok(oraRevoke.statements[0].includes('REVOKE SELECT, UPDATE ON "HR"."EMPLOYEES" FROM "report_ro";'));
});

test('buildLocalWholeDbDiffPreview categorizes all 4 statuses and topologically orders sync DDL', () => {
  const diff = buildLocalWholeDbDiffPreview({
    sourceDb: 'dev_db',
    targetDb: 'uat_db',
    targetEngineKey: 'mysql',
    sourceTables: [
      {
        name: 'child_orders',
        columns: [
          { name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true },
          { name: 'parent_id', dataType: 'BIGINT', nullable: false, isPrimaryKey: false },
        ],
        foreignKeys: [
          { name: 'fk_child_parent', columnName: 'parent_id', referencedTable: 'parent_users', referencedColumn: 'id' },
        ],
      },
      {
        name: 'parent_users',
        columns: [{ name: 'id', dataType: 'BIGINT', nullable: false, isPrimaryKey: true }],
      },
      {
        name: 'settings',
        columns: [
          { name: 'k', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: true },
          { name: 'v', dataType: 'TEXT', nullable: true, isPrimaryKey: false },
          { name: 'remark', dataType: 'VARCHAR(128)', nullable: true, isPrimaryKey: false },
        ],
      },
      {
        name: 'unchanged_tbl',
        columns: [{ name: 'id', dataType: 'INT', nullable: false, isPrimaryKey: true }],
      },
    ],
    targetTables: [
      {
        name: 'settings',
        columns: [
          { name: 'k', dataType: 'VARCHAR(64)', nullable: false, isPrimaryKey: true },
          { name: 'v', dataType: 'VARCHAR(255)', nullable: true, isPrimaryKey: false },
        ],
      },
      {
        name: 'unchanged_tbl',
        columns: [{ name: 'id', dataType: 'INT', nullable: false, isPrimaryKey: true }],
      },
      {
        name: 'legacy_only_tgt',
        columns: [{ name: 'id', dataType: 'INT', nullable: false, isPrimaryKey: true }],
      },
    ],
  });

  assert.equal(diff.onlySourceCount, 2);
  assert.equal(diff.differentCount, 1);
  assert.equal(diff.onlyTargetCount, 1);
  assert.equal(diff.identicalCount, 1);

  const allSync = diff.orderedSyncStatements.join('\n');
  const parentPos = allSync.indexOf('CREATE TABLE `uat_db`.`parent_users`');
  const childPos = allSync.indexOf('CREATE TABLE `uat_db`.`child_orders`');
  assert.ok(parentPos >= 0 && childPos > parentPos, 'parent_users must precede child_orders in topological sync DDL');
});

test('FindInDatabase locate SQL, drag payload, routine templates, colorTag, and row formatting', () => {
  const loc = buildFindInDatabaseLocateSql({
    dbName: 'policy_db',
    tableName: 'policies',
    columnName: 'policy_no',
    matchedValue: 'POL-2026-888',
    primaryKeyWhere: '`id` = 42',
    engineKey: 'mysql',
  });
  assert.equal(loc.whereClause, 'WHERE `id` = 42');
  assert.equal(loc.sql, 'SELECT * FROM `policy_db`.`policies` WHERE `id` = 42 LIMIT 100;');

  const locFallback = buildFindInDatabaseLocateSql({
    dbName: 'dbo',
    tableName: 'orders',
    columnName: 'mobile',
    matchedValue: '13800138000',
    primaryKeyWhere: null,
    engineKey: 'sqlserver',
  });
  assert.equal(locFallback.sql, "SELECT TOP 100 * FROM [dbo].[orders] WHERE [mobile] = '13800138000';");

  // Drag payload round-trip
  const dragTbl = buildDbObjectDragPayload({
    kind: 'table',
    table: 'orders',
    dbName: 'shop',
    engineKey: 'mysql',
  });
  assert.equal(dragTbl.mime, PACER_DB_OBJECT_MIME);
  assert.equal(dragTbl.plainText, 'orders');
  assert.deepEqual(parseDbObjectDragPayload(dragTbl.json), {
    kind: 'table',
    table: 'orders',
    column: undefined,
    dbName: 'shop',
    engineKey: 'mysql',
  });

  const dragCol = buildDbObjectDragPayload({
    kind: 'column',
    table: 'orders',
    column: 'order_no',
    dbName: 'shop',
    engineKey: 'postgres',
  });
  assert.equal(dragCol.plainText, 'order_no');
  assert.equal(parseDbObjectDragPayload(dragCol.json)?.column, 'order_no');

  // Routine call templates
  const callProc = buildRoutineCallTemplate({
    name: 'sp_recalc_balance',
    kind: 'PROCEDURE',
    dbName: 'finance',
    engineKey: 'mysql',
    definition: 'CREATE PROCEDURE sp_recalc_balance(IN user_id BIGINT, IN cutoff DATE) BEGIN END',
  });
  assert.equal(callProc, 'CALL `finance`.`sp_recalc_balance`(:user_id, :cutoff);');

  const callFuncOra = buildRoutineCallTemplate({
    name: 'fn_tax',
    kind: 'FUNCTION',
    dbName: 'FIN',
    engineKey: 'oracle',
    definition: 'FUNCTION fn_tax(amt NUMBER) RETURN NUMBER',
  });
  assert.equal(callFuncOra, 'SELECT "FIN"."fn_tax"(:amt) FROM DUAL;');

  // Color tag resolution
  assert.equal(resolveProfileColorTag({ colorTag: '#e11d48', color: '#3871e1' }), '#e11d48');
  assert.equal(resolveProfileColorTag({ color: '#10b981' }), '#10b981');
  assert.equal(resolveProfileColorTag({ mode: { config: { colorTag: '#f59e0b' } } }), '#f59e0b');
  assert.equal(resolveProfileColorTag({ tags: ['core', 'color:#6366f1'] }), '#6366f1');
  assert.equal(resolveProfileColorTag({}), null);

  // Approx row formatting
  assert.equal(formatApproxRowCount(null), '');
  assert.equal(formatApproxRowCount(842), '842');
  assert.equal(formatApproxRowCount(25_600), '2.6万');
});
