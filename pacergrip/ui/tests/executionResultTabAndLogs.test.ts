import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const uiRoot = path.resolve(__dirname, '..');

test('consoleLogs never mutates shallowRef array in place (prevents stale ResultGrid computed)', () => {
  const app = fs.readFileSync(path.join(uiRoot, 'src', 'App.vue'), 'utf8');
  assert.doesNotMatch(
    app,
    /consoleLogs\.value\.push\s*\(/,
    'pushProjectLog must replace consoleLogs.value with a new array reference instead of mutating in place',
  );
  assert.doesNotMatch(
    app,
    /triggerRef\s*\(\s*consoleLogs\s*\)/,
    'triggerRef(consoleLogs) does not invalidate child prop equality in Vue 3; replace the array reference instead',
  );
  assert.match(
    app,
    /consoleLogs\.value\s*=\s*[\s\S]*\[\.\.\.prev[\s\S]*,\s*entry\]/,
    'pushProjectLog must assign a fresh consoleLogs array reference',
  );
});

test('SQL execution defaults to the result tab and never kicks users to output on errors', () => {
  const app = fs.readFileSync(path.join(uiRoot, 'src', 'App.vue'), 'utf8');
  assert.doesNotMatch(
    app,
    /openServiceTab\(\s*lastError\s*&&\s*focusTab\.columns\.length\s*===\s*0\s*\?\s*'output'\s*:\s*'result'\s*\)/,
    'executeStatementsBatch must keep the result tab active instead of switching to output',
  );

  const batchStart = app.indexOf('async function executeStatementsBatch(');
  const batchEnd = app.indexOf('async function handleServerQueryPage(');
  assert.ok(batchStart > 0 && batchEnd > batchStart, 'executeStatementsBatch block must exist');
  const batchBody = app.slice(batchStart, batchEnd);
  assert.doesNotMatch(
    batchBody,
    /openServiceTab\(\s*'output'\s*\)/,
    'executeStatementsBatch (including catch) must not switch away to output tab',
  );
  assert.match(
    batchBody,
    /openServiceTab\(\s*'result'\s*\)/,
    'executeStatementsBatch must open the result tab',
  );

  const explainStart = app.indexOf('async function runExplainSql(');
  const explainEnd = app.indexOf('async function formatActiveSql(');
  assert.ok(explainStart > 0 && explainEnd > explainStart, 'runExplainSql block must exist');
  const explainBody = app.slice(explainStart, explainEnd);
  assert.match(explainBody, /busy\.value\s*=\s*true;\s*openServiceTab\(\s*'result'\s*\)/);

  const gridExecStart = app.indexOf('async function runGridSqlExecution(');
  const gridExecEnd = app.indexOf('async function handleExecuteGridSql(');
  assert.ok(gridExecStart > 0 && gridExecEnd > gridExecStart, 'runGridSqlExecution block must exist');
  const gridExecBody = app.slice(gridExecStart, gridExecEnd);
  assert.doesNotMatch(
    gridExecBody,
    /openServiceTab\(\s*'output'\s*\)/,
    'runGridSqlExecution must keep user on result grid instead of kicking to output',
  );
});

test('ResultGrid renders inline SQL error card inside result tab and auto-scrolls console output', () => {
  const grid = fs.readFileSync(
    path.join(uiRoot, 'src', 'components', 'ResultGrid.vue'),
    'utf8',
  );
  assert.match(
    grid,
    /v-else-if="currentResult\.summary && !currentResult\.summary\.success"\s+class="result-error-card"/,
    'ResultGrid must render an explicit inline error card inside the result tab when SQL fails',
  );
  assert.match(
    grid,
    /emit\('update:activeServiceTab',\s*'output'\)/,
    'ResultGrid error card should offer a one-click button to view full console output',
  );
  assert.match(
    grid,
    /watch\(\s*\[\s*\(\)\s*=>\s*props\.consoleLogs\.length,\s*\(\)\s*=>\s*props\.activeServiceTab,\s*\(\)\s*=>\s*props\.minimized\s*\]/,
    'ResultGrid console output should auto-scroll on both new logs and switching to the output tab',
  );
});

test('Selected SQL execution splits multi-statement selections and guards concurrent re-entry', () => {
  const app = fs.readFileSync(path.join(uiRoot, 'src', 'App.vue'), 'utf8');
  const srcStart = app.indexOf('async function executeEditorTabSource(');
  const srcEnd = app.indexOf('// 2. Markdown mode:', srcStart);
  assert.ok(srcStart > 0 && srcEnd > srcStart);
  const selBranch = app.slice(srcStart, srcEnd);
  assert.match(
    selBranch,
    /splitSqlStatementsWithRanges\(selected/,
    'Selected SQL execution must split multi-statement selections',
  );
  assert.match(
    app,
    /async function runActiveEditor\(runAll: boolean\)\s*\{[\s\S]{0,140}if\s*\((?:queryExecuting\.value|isTabExecuting\(tab\.id\))\)/,
    'runActiveEditor must prevent overlapping duplicate execution in the same tab',
  );
});
