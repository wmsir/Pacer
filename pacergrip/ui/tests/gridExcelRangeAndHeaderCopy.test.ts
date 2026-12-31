import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  computeFillDownChanges,
  computeFillHandleChanges,
  computeFillHandlePreviewBounds,
  computeFillRightChanges,
  expandPasteMatrixToSelection,
  formatColumnNamesForCopy,
  getSelectedRangeColumns,
  getSelectedRangeRowIndices,
  isCoordInsideBounds,
  normalizeSelectionBounds,
} from '../src/utils/gridRangeTools.ts';
import { generateGridMutationSql } from '../src/utils/sqlTools.ts';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, '..');

test('normalizeSelectionBounds & range slices work cleanly for reversed drags and clamped coords', () => {
  const cols = ['businessstatus', 'policyno', 'proposalno'];
  const rows = [
    { origIdx: 10, row: { businessstatus: '04', policyno: null, proposalno: '7208202600040404' } },
    { origIdx: 11, row: { businessstatus: '10', policyno: null, proposalno: '7208202600040403' } },
    { origIdx: 12, row: { businessstatus: '02', policyno: null, proposalno: '7208202600040402' } },
  ];

  // Dragging bottom-right to top-left reverses cleanly
  const bounds = normalizeSelectionBounds({ dispRow: 2, colIdx: 1 }, { dispRow: 0, colIdx: 0 }, rows.length, cols.length);
  assert.deepEqual(bounds, { r1: 0, r2: 2, c1: 0, c2: 1 });
  assert.deepEqual(getSelectedRangeColumns(bounds, cols), ['businessstatus', 'policyno']);
  assert.deepEqual(getSelectedRangeRowIndices(bounds, rows), [10, 11, 12]);
  assert.equal(isCoordInsideBounds(bounds, 1, 1), true);
  assert.equal(isCoordInsideBounds(bounds, 1, 2), false);
});

test('Excel broadcast paste fills multi-cell selection from 1x1, 1xW, and Hx1 clipboards', () => {
  const bounds = { r1: 1, r2: 3, c1: 0, c2: 1 }; // 3 rows x 2 cols

  // 1x1 value -> broadcasts across all 6 cells (preserves leading-zero string "04")
  const single = expandPasteMatrixToSelection([['04']], bounds);
  assert.equal(single.broadcast, true);
  assert.deepEqual(single.rows, [
    ['04', '04'],
    ['04', '04'],
    ['04', '04'],
  ]);

  // 1x2 single row -> tiles vertically across all 3 rows
  const oneRow = expandPasteMatrixToSelection([['02', 'POL-001']], bounds);
  assert.equal(oneRow.broadcast, true);
  assert.deepEqual(oneRow.rows, [
    ['02', 'POL-001'],
    ['02', 'POL-001'],
    ['02', 'POL-001'],
  ]);

  // 3x1 single column -> tiles horizontally across both columns
  const oneCol = expandPasteMatrixToSelection([['A'], ['B'], ['C']], bounds);
  assert.equal(oneCol.broadcast, true);
  assert.deepEqual(oneCol.rows, [
    ['A', 'A'],
    ['B', 'B'],
    ['C', 'C'],
  ]);

  // Arbitrary 2x2 matrix -> keeps original matrix without distorting
  const arb = expandPasteMatrixToSelection(
    [
      ['X', 'Y'],
      ['Z', 'W'],
    ],
    bounds,
  );
  assert.equal(arb.broadcast, false);
  assert.equal(arb.rows.length, 2);
});

test('Excel fill handle, Ctrl+D fill down, and Ctrl+R fill right preserve string codes & NULL', () => {
  const cols = ['businessstatus', 'policyno', 'proposalno'];
  const rows = [
    { origIdx: 0, row: { businessstatus: '04', policyno: null, proposalno: '7208202600040404' } },
    { origIdx: 1, row: { businessstatus: '10', policyno: 'P1', proposalno: '7208202600040403' } },
    { origIdx: 2, row: { businessstatus: '02', policyno: 'P2', proposalno: '7208202600040402' } },
    { origIdx: 3, row: { businessstatus: '02', policyno: 'P3', proposalno: '7208202600040397' } },
  ];

  // Fill handle dragging row 0 col 0..1 down to row 3
  const src = { r1: 0, r2: 0, c1: 0, c2: 1 };
  const preview = computeFillHandlePreviewBounds(src, 3, 1);
  assert.ok(preview);
  assert.equal(preview.axis, 'down');
  assert.deepEqual(preview.targetBounds, { r1: 1, r2: 3, c1: 0, c2: 1 });

  const handleChanges = computeFillHandleChanges(src, preview.axis, preview.targetBounds, cols, rows);
  assert.equal(handleChanges.length, 6);
  assert.deepEqual(handleChanges[0], { origIdx: 1, col: 'businessstatus', newValue: '04' });
  assert.deepEqual(handleChanges[1], { origIdx: 1, col: 'policyno', newValue: null });

  // Ctrl+D fill down across rows 0..2 on businessstatus
  const downChanges = computeFillDownChanges({ r1: 0, r2: 2, c1: 0, c2: 0 }, cols, rows);
  assert.deepEqual(downChanges, [
    { origIdx: 1, col: 'businessstatus', newValue: '04' },
    { origIdx: 2, col: 'businessstatus', newValue: '04' },
  ]);

  // Ctrl+R fill right from businessstatus into policyno on rows 0..1
  const rightChanges = computeFillRightChanges({ r1: 0, r2: 1, c1: 0, c2: 1 }, cols, rows);
  assert.deepEqual(rightChanges, [
    { origIdx: 0, col: 'policyno', newValue: '04' },
    { origIdx: 1, col: 'policyno', newValue: '10' },
  ]);

  // Verify multi-column range edits emit accurate PK-locked UPDATE SQL
  const sqlPlan = generateGridMutationSql({
    tableName: 'prp_policy',
    dbName: 'policy_uat',
    engineKey: 'mysql',
    columns: ['proposalno', 'businessstatus', 'policyno'],
    primaryKeys: ['proposalno'],
    originalRows: rows.map((r) => r.row),
    modifiedCells: {
      1: { businessstatus: '04', policyno: null },
      2: { businessstatus: '04', policyno: null },
    },
    deletedRowIndices: [],
    insertedRows: [],
  });
  assert.equal(sqlPlan.statements.length, 2);
  assert.equal(
    sqlPlan.statements[0],
    "UPDATE `policy_uat`.`prp_policy` SET `businessstatus` = '04', `policyno` = NULL WHERE `proposalno` = '7208202600040403';",
  );
});

test('formatColumnNamesForCopy supports plain, comma, lines, SQL quoted, and table-qualified formats', () => {
  const cols = ['businessstatus_code', 'policyno_full', 'proposalno_full'];
  assert.equal(formatColumnNamesForCopy(['businessstatus_code'], 'plain', 'mysql'), 'businessstatus_code');
  assert.equal(
    formatColumnNamesForCopy(cols, 'comma', 'mysql'),
    'businessstatus_code, policyno_full, proposalno_full',
  );
  assert.equal(
    formatColumnNamesForCopy(cols, 'lines', 'mysql'),
    'businessstatus_code\npolicyno_full\nproposalno_full',
  );
  assert.equal(
    formatColumnNamesForCopy(cols, 'quoted', 'mysql'),
    '`businessstatus_code`, `policyno_full`, `proposalno_full`',
  );
  assert.equal(
    formatColumnNamesForCopy(cols, 'quoted', 'postgres'),
    '"businessstatus_code", "policyno_full", "proposalno_full"',
  );
  assert.equal(
    formatColumnNamesForCopy(['businessstatus_code'], 'qualified', 'mysql', 'prp_policy'),
    '`prp_policy`.`businessstatus_code`',
  );
});

test('ResultGrid & BatchColumnEditModal wire Excel drag selection, fill handle, range edit & header right-click copy', () => {
  const gridSrc = fs.readFileSync(path.join(uiRoot, 'src/components/ResultGrid.vue'), 'utf8');
  const modalSrc = fs.readFileSync(path.join(uiRoot, 'src/components/BatchColumnEditModal.vue'), 'utf8');

  // Column header right-click menu & selection handlers
  assert.ok(gridSrc.includes('@contextmenu.prevent.stop="openHeaderContextMenu($event, rc.col)"'));
  assert.ok(gridSrc.includes('@contextmenu.prevent.stop="openHeaderContextMenu($event, pc.col)"'));
  assert.ok(gridSrc.includes('aria-label="列标题操作菜单"'));
  assert.ok(gridSrc.includes('copyColumnNames([headerCtxMenu.col], \'plain\')'));

  // Excel drag selection + fill handle + range batch bar + range preservation on right click
  assert.ok(gridSrc.includes('onCellMouseDown($event, item.origIdx, rc.col, rowWindow.start + localIdx)'));
  assert.ok(gridSrc.includes('class="cell-fill-handle"'));
  assert.ok(gridSrc.includes('class="grid-range-bar"'));
  assert.ok(gridSrc.includes('expandPasteMatrixToSelection'));
  assert.ok(gridSrc.includes('keepRange'));

  // Modal supports range scope & all-range-columns mode
  assert.ok(modalSrc.includes("scope.value === 'range'"));
  assert.ok(modalSrc.includes('ALL_RANGE_COLS_TOKEN'));
});
