import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const UI_SRC = path.resolve(__dirname, '../src');

function readUi(relPath: string): string {
  return fs.readFileSync(path.join(UI_SRC, relPath), 'utf8');
}

test('App.vue mounts all v0.10.23 modals and wires Master-Detail, Virtual FKs, Formatter & Tab Pin/Color/Concurrency', () => {
  const app = readUi('App.vue');
  for (const tag of [
    '<VisualQueryBuilderModal',
    '<BiDashboardModal',
    '<RoutineDesignerProfilerModal',
    '<VirtualFkDictModal',
    '<SqlFormatterProfileModal',
  ]) {
    assert.ok(app.includes(tag), `App.vue must mount ${tag}`);
  }
  assert.ok(app.includes(':all-foreign-keys-by-key="foreignKeysByKey"'), 'ResultGrid receives allForeignKeysByKey');
  assert.ok(app.includes('@open-virtual-fk-modal="virtualFkModalVisible = true"'), 'ResultGrid virtual FK modal wired');
  assert.ok(app.includes('@open-formatter-profile="sqlFormatterProfileVisible = true"'), 'CodeEditor formatter profile wired');
  assert.ok(app.includes('togglePinEditorTab('), 'Tab pinning must be wired');
  assert.ok(app.includes('setEditorTabColor('), 'Tab color swatches must be wired');
  assert.ok(app.includes('executingQueryByTab'), 'Per-tab concurrent execution map must be wired');
  assert.ok(app.includes('formatSqlWithProfile('), 'SQL formatter must use active style profile');
});

test('ErDiagramModal.vue merges client-side Virtual Foreign Keys', () => {
  const erd = readUi('components/ErDiagramModal.vue');
  assert.ok(erd.includes('loadVirtualFkRules'), 'ER diagram imports Virtual FK rules');
  assert.ok(erd.includes('vfk:'), 'ER diagram emits virtual FK edges');
});

test('Modals.vue includes OLAP quick presets (Doris/StarRocks/Trino/Hive/DB2) and live Cloud IAM token test', () => {
  const modals = readUi('components/Modals.vue');
  assert.ok(modals.includes('Apache Doris'), 'Apache Doris preset present');
  assert.ok(modals.includes('StarRocks'), 'StarRocks preset present');
  assert.ok(modals.includes('Trino / Presto'), 'Trino preset present');
  assert.ok(modals.includes('IBM DB2'), 'DB2 preset present');
  assert.ok(modals.includes('generateCloudAuthToken'), 'Cloud IAM dynamic token test wired');
});

test('ipc.ts exposes all 11 v0.10.23 backend commands', () => {
  const ipc = readUi('api/ipc.ts');
  for (const fn of [
    'export async function automationListLogs(',
    'export async function automationTestWebhook(',
    'export async function listDownloadableJdbcDrivers(',
    'export async function downloadOfficialJdbcDriver(',
    'export async function duckdbQueryMultiFiles(',
    'export async function mongoGridfsList(',
    'export async function mongoWatchChangesPoll(',
    'export async function generateCloudAuthToken(',
    'export async function profileSqlExecution(',
    'export async function adviseSqlIndexes(',
    'export async function inspectOlapClusterMetadata(',
  ]) {
    assert.ok(ipc.includes(fn), `ipc.ts must export ${fn}`);
  }
});
