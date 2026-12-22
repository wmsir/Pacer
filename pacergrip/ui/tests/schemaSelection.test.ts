import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ALL_SCHEMAS_PATTERN,
  EMPTY_SCHEMA_SELECTION_PATTERN,
  clearVisibleSchemasPattern,
  getSelectedSchemaNames,
  invertVisibleSchemasPattern,
  isAllSchemasChecked,
  isAllSchemasIndeterminate,
  isDefaultSchemaChecked,
  isExplicitEmptySchemaPattern,
  isSchemaSelected,
  matchesFilterPattern,
  selectAllVisibleSchemasPattern,
  toggleAllSchemasPattern,
  toggleDefaultSchemaPattern,
  toggleSingleSchemaPattern,
} from '../src/utils/sqlTools.ts';

const SAMPLE_SCHEMAS = [
  'INFORMATION_SCHEMA',
  'METRICS_SCHEMA',
  'NEWCLAIMCARDEV_ARCHIVE',
  'NEWCLAIMCARPROD_ARCHIVE',
];

test('default wildcard and empty pattern select all schemas; explicit -* selects none', () => {
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, '*'), true);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, ''), true);
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, '*'), false);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, '*'), SAMPLE_SCHEMAS);

  assert.equal(isExplicitEmptySchemaPattern(EMPTY_SCHEMA_SELECTION_PATTERN), true);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, EMPTY_SCHEMA_SELECTION_PATTERN), false);
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, EMPTY_SCHEMA_SELECTION_PATTERN), false);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, EMPTY_SCHEMA_SELECTION_PATTERN), []);
});

test('select all, clear, and invert cycle accurately without snapping back to all-selected', () => {
  // Start with '*' (all 4 selected), click 反选 -> 0 selected ('-*')
  const invertedFromAll = invertVisibleSchemasPattern(SAMPLE_SCHEMAS, SAMPLE_SCHEMAS, false, '*');
  assert.equal(invertedFromAll, EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, invertedFromAll), false);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, invertedFromAll), []);

  // Click 反选 again from '-*' -> all 4 selected ('*')
  const invertedBackToAll = invertVisibleSchemasPattern(
    SAMPLE_SCHEMAS,
    SAMPLE_SCHEMAS,
    false,
    invertedFromAll,
  );
  assert.equal(invertedBackToAll, ALL_SCHEMAS_PATTERN);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, invertedBackToAll), true);

  // Click 清空 -> '-*' (0 selected)
  const cleared = clearVisibleSchemasPattern(SAMPLE_SCHEMAS, SAMPLE_SCHEMAS, false, '*');
  assert.equal(cleared, EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, cleared), []);

  // Click 全选 -> '*' (all 4 selected)
  const selectedAll = selectAllVisibleSchemasPattern(SAMPLE_SCHEMAS, SAMPLE_SCHEMAS, false, cleared);
  assert.equal(selectedAll, ALL_SCHEMAS_PATTERN);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, selectedAll), SAMPLE_SCHEMAS);
});

test('single schema toggle and indeterminate state handle partial selections and last-item uncheck', () => {
  // Uncheck INFORMATION_SCHEMA from '*'
  const p1 = toggleSingleSchemaPattern(SAMPLE_SCHEMAS, 'INFORMATION_SCHEMA', '*');
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, p1), false);
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, p1), true);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, p1), [
    'METRICS_SCHEMA',
    'NEWCLAIMCARDEV_ARCHIVE',
    'NEWCLAIMCARPROD_ARCHIVE',
  ]);

  // Invert partial selection -> only INFORMATION_SCHEMA selected
  const p2 = invertVisibleSchemasPattern(SAMPLE_SCHEMAS, SAMPLE_SCHEMAS, false, p1);
  assert.equal(p2, 'INFORMATION_SCHEMA');
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, p2), true);

  // Uncheck the last remaining schema -> '-*' instead of empty string (which means all)
  const p3 = toggleSingleSchemaPattern(SAMPLE_SCHEMAS, 'INFORMATION_SCHEMA', p2);
  assert.equal(p3, EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, p3), false);
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, p3), false);
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, p3), []);
});

test('search-filtered select all, clear, and invert only mutate visible schemas', () => {
  const visibleArchive = ['NEWCLAIMCARDEV_ARCHIVE', 'NEWCLAIMCARPROD_ARCHIVE'];

  // Starting from '-*', select all visible ARCHIVE schemas -> only those 2 selected
  const p1 = selectAllVisibleSchemasPattern(
    SAMPLE_SCHEMAS,
    visibleArchive,
    true,
    EMPTY_SCHEMA_SELECTION_PATTERN,
  );
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, p1), visibleArchive);

  // Starting from 'INFORMATION_SCHEMA, NEWCLAIMCARDEV_ARCHIVE', invert only visible ARCHIVE schemas
  const p2 = invertVisibleSchemasPattern(
    SAMPLE_SCHEMAS,
    visibleArchive,
    true,
    'INFORMATION_SCHEMA, NEWCLAIMCARDEV_ARCHIVE',
  );
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, p2), [
    'INFORMATION_SCHEMA',
    'NEWCLAIMCARPROD_ARCHIVE',
  ]);

  // Clear only visible ARCHIVE schemas from '*' -> leaves non-visible schemas intact
  const p3 = clearVisibleSchemasPattern(SAMPLE_SCHEMAS, visibleArchive, true, '*');
  assert.deepEqual(getSelectedSchemaNames(SAMPLE_SCHEMAS, p3), [
    'INFORMATION_SCHEMA',
    'METRICS_SCHEMA',
  ]);
});

test('exclusion rules (*, -INFORMATION_SCHEMA) and Default schema behave accurately', () => {
  const excl = '*, -INFORMATION_SCHEMA';
  assert.equal(isSchemaSelected('INFORMATION_SCHEMA', excl), false);
  assert.equal(isSchemaSelected('METRICS_SCHEMA', excl), true);
  assert.equal(isAllSchemasChecked(SAMPLE_SCHEMAS, excl), false);
  assert.equal(isAllSchemasIndeterminate(SAMPLE_SCHEMAS, excl), true);

  // "default" with empty defaultDb must NOT match everything
  assert.equal(matchesFilterPattern('INFORMATION_SCHEMA', 'default', ''), false);
  assert.equal(isDefaultSchemaChecked('default'), true);

  // Toggling Default schema on from '*' yields 'default'; toggling off yields '-*'
  const defOn = toggleDefaultSchemaPattern('*');
  assert.equal(defOn, 'default');
  assert.equal(isSchemaSelected('NEWCLAIMCARDEV_ARCHIVE', defOn, 'NEWCLAIMCARDEV_ARCHIVE'), true);
  assert.equal(isSchemaSelected('METRICS_SCHEMA', defOn, 'NEWCLAIMCARDEV_ARCHIVE'), false);

  const defOff = toggleDefaultSchemaPattern(defOn);
  assert.equal(defOff, EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.equal(isDefaultSchemaChecked(defOff), false);
});

test('All schemas toggle works both with and without fetched schemas', () => {
  assert.equal(toggleAllSchemasPattern(SAMPLE_SCHEMAS, '*'), EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.equal(
    toggleAllSchemasPattern(SAMPLE_SCHEMAS, EMPTY_SCHEMA_SELECTION_PATTERN),
    ALL_SCHEMAS_PATTERN,
  );
  // Indeterminate -> clicking All schemas checks all
  assert.equal(toggleAllSchemasPattern(SAMPLE_SCHEMAS, 'INFORMATION_SCHEMA'), ALL_SCHEMAS_PATTERN);

  // Empty schema list (not fetched yet)
  assert.equal(isAllSchemasChecked([], ''), true);
  assert.equal(toggleAllSchemasPattern([], ''), EMPTY_SCHEMA_SELECTION_PATTERN);
  assert.equal(isAllSchemasChecked([], EMPTY_SCHEMA_SELECTION_PATTERN), false);
  assert.equal(toggleAllSchemasPattern([], EMPTY_SCHEMA_SELECTION_PATTERN), ALL_SCHEMAS_PATTERN);
});
