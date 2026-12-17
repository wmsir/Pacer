import test from 'node:test';
import assert from 'node:assert/strict';
import { generateGridMutationSql, generateSingleCellUpdatePlan } from '../src/utils/sqlTools.ts';

test('single-row and batch updates anchor strictly on primary key for uniqueness', () => {
  const rows = [
    { id: 101, policyNo: 'P001', status: '0' },
    { id: 102, policyNo: 'P002', status: '9' },
    { id: 103, policyNo: 'P003', status: '1' },
  ];

  // Whole-page batch update of status -> '1' (skipping unchanged row 103)
  const plan = generateGridMutationSql({
    tableName: 'PLC_TARIFF_POLICY_MESSAGE',
    dbName: 'policy_d01',
    engineKey: 'mysql',
    columns: ['id', 'policyNo', 'status'],
    primaryKeys: ['ID'], // case-insensitive match
    originalRows: rows,
    modifiedCells: {
      0: { status: '1' },
      1: { status: '1' },
      2: { status: '1' }, // unchanged
    },
    deletedRowIndices: [],
    insertedRows: [],
  });

  assert.equal(plan.usedPrimaryKey, true);
  assert.equal(plan.keyStrategy, 'primary_key');
  assert.deepEqual(plan.keyColumns, ['id']);
  assert.equal(plan.warning, null);
  assert.equal(plan.statements.length, 2);
  assert.equal(
    plan.statements[0],
    "UPDATE `policy_d01`.`PLC_TARIFF_POLICY_MESSAGE` SET `status` = '1' WHERE `id` = 101;",
  );
  assert.equal(
    plan.statements[1],
    "UPDATE `policy_d01`.`PLC_TARIFF_POLICY_MESSAGE` SET `status` = '1' WHERE `id` = 102;",
  );
  assert.equal(plan.canMergePkIn, true);
  assert.deepEqual(plan.mergedStatements, [
    "UPDATE `policy_d01`.`PLC_TARIFF_POLICY_MESSAGE` SET `status` = '1' WHERE `id` IN (101, 102);",
  ]);
});

test('composite primary key with a missing column in SELECT does NOT emit unsafe partial PK WHERE', () => {
  const plan = generateSingleCellUpdatePlan({
    tableName: 'policy_item',
    dbName: 'policy_d01',
    engineKey: 'mysql',
    columns: ['policy_id', 'status'], // missing composite PK column item_no!
    primaryKeys: ['policy_id', 'item_no'],
    originalRow: { policy_id: 55, status: '0' },
    targetColumn: 'status',
    newValue: '1',
  });

  assert.ok(plan);
  assert.equal(plan.usedPrimaryKey, false);
  assert.equal(plan.keyStrategy, 'all_columns');
  assert.ok(plan.warning?.includes('item_no'));
  assert.ok(plan.sql.includes("WHERE `policy_id` = 55 AND `status` = '0'"));
});

test('falls back to unique index when primary key is absent', () => {
  const plan = generateSingleCellUpdatePlan({
    tableName: 'policy_msg',
    dbName: 'policy_d01',
    engineKey: 'mysql',
    columns: ['policy_no', 'status', 'remark'],
    primaryKeys: [],
    uniqueKeys: [['policy_no']],
    originalRow: { policy_no: 'POL-2026-01', status: '0', remark: 'old' },
    targetColumn: 'status',
    newValue: '1',
  });

  assert.ok(plan);
  assert.equal(plan.usedPrimaryKey, true);
  assert.equal(plan.keyStrategy, 'unique_index');
  assert.deepEqual(plan.keyColumns, ['policy_no']);
  assert.equal(
    plan.sql,
    "UPDATE `policy_d01`.`policy_msg` SET `status` = '1' WHERE `policy_no` = 'POL-2026-01';",
  );
});

test('falls back to all columns for a row whose unique key value is NULL', () => {
  const plan = generateGridMutationSql({
    tableName: 'policy_msg',
    dbName: 'policy_d01',
    engineKey: 'mysql',
    columns: ['policy_no', 'status'],
    primaryKeys: [],
    uniqueKeys: [['policy_no']],
    originalRows: [{ policy_no: null, status: '0' }],
    modifiedCells: { 0: { status: '1' } },
    deletedRowIndices: [],
    insertedRows: [],
  });

  assert.equal(plan.statements.length, 1);
  assert.ok(plan.statements[0].includes("WHERE `policy_no` IS NULL AND `status` = '0'"));
  assert.ok(plan.warning?.includes('NULL'));
});
