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

test('App.vue mounts all v0.10.22 competitive-parity modals, drawers & multi-engine workbench', () => {
  const app = readUi('App.vue');
  const expectedComponents = [
    '<MongoWorkspace',
    '<SqlParamPromptModal',
    '<LocalHistoryModal',
    '<AiSqlAssistantDrawer',
    '<WholeDbSchemaDiffModal',
    '<FindInDatabaseModal',
    '<UserPrivilegeModal',
    '<MockDataModal',
    '<BackupRestoreModal',
    '<AutomationTasksModal',
    '<CommandPaletteModal',
  ];
  for (const tag of expectedComponents) {
    assert.ok(app.includes(tag), `App.vue must mount ${tag}`);
  }
});

test('App.vue wires DatabaseTree, CodeEditor & ErDiagramModal new v0.10.22 events', () => {
  const app = readUi('App.vue');
  const expectedEvents = [
    '@open-find-in-db=',
    '@open-whole-db-diff=',
    '@open-user-privileges=',
    '@open-backup-restore=',
    '@open-mock-data=',
    '@call-routine=',
    '@inspect-extra-object=',
    '@goto-definition="handleGotoDefinitionFromEditor"',
    '@open-ai-assistant=',
    '@open-local-history="openLocalHistoryForActiveTab"',
    '@open-split-compare="toggleSplitEditor"',
    '@run-statements="handleRunWholeDbOrErdStatements"',
  ];
  for (const ev of expectedEvents) {
    assert.ok(app.includes(ev), `App.vue must wire ${ev}`);
  }
});

test('App.vue includes Ctrl+Shift+A Command Palette, Long-Tx Lock Timer, Auto-Reconnect & Multi-Screen Detach', () => {
  const app = readUi('App.vue');
  assert.ok(app.includes("commandPaletteVisible.value = !commandPaletteVisible.value"), 'Ctrl+Shift+A toggles CommandPaletteModal');
  assert.ok(app.includes('syncTxHoldClock('), 'Long-transaction hold timer clock must be wired');
  assert.ok(app.includes('tx-lock-timer'), 'Long-transaction lock timer pill must be rendered in subbar');
  assert.ok(app.includes('looksLikeTransientIdleDisconnect('), 'Silent idle-disconnect auto-reconnect must be wired');
  assert.ok(app.includes('openDetachedEditorWindow('), 'Multi-screen detached editor window helper must be wired');
  assert.ok(app.includes("new URLSearchParams(window.location.search).get('detached')"), 'Detached window startup hydration must be present');
  assert.ok(app.includes('parseSqlParameters('), 'Enhanced SQL parameter prompt must intercept execution');
  assert.ok(app.includes('recordActiveTabHistorySnapshot('), 'Local History auto-snapshot must run on save and execute');
});

test('Modals.vue exposes DuckDB, Elasticsearch, Multi-Hop SSH ProxyJump, Proxy URL & Cloud Auth', () => {
  const modals = readUi('components/Modals.vue');
  assert.ok(modals.includes("value: 'duckDb'"), 'DuckDB engine option must be present');
  assert.ok(modals.includes("value: 'elasticsearch'"), 'Elasticsearch engine option must be present');
  assert.ok(modals.includes('sshJumpHosts'), 'Multi-hop SSH ProxyJump state must be present');
  assert.ok(modals.includes('parseLocalSshConfig'), 'One-click ~/.ssh/config import must be wired');
  assert.ok(modals.includes('proxyUrl'), 'SOCKS5/HTTP proxy URL field must be present');
  assert.ok(modals.includes('cloudAuthType'), 'Cloud IAM / RAM / Kerberos auth selector must be present');
  assert.ok(modals.includes('colorTag'), 'Connection custom color tag must be present');
});

test('ipc.ts exposes all 25 v0.10.22 command wrappers', () => {
  const ipc = readUi('api/ipc.ts');
  const expectedFns = [
    'export async function findInDatabase(',
    'export async function wholeDbSchemaDiff(',
    'export async function streamingDataDiff(',
    'export async function mockDataInsert(',
    'export async function listDbUsers(',
    'export async function executeDbPrivilegeSql(',
    'export async function listDbObjectsExtra(',
    'export async function gitWorkspaceStatus(',
    'export async function gitWorkspaceDiff(',
    'export async function gitWorkspaceCommit(',
    'export async function automationListTasks(',
    'export async function automationSaveTask(',
    'export async function automationDeleteTask(',
    'export async function automationRunTask(',
    'export async function enhancedSqlDump(',
    'export async function enhancedSqlRestore(',
    'export async function serverMonitorSnapshot(',
    'export async function mongoListCollections(',
    'export async function mongoFindDocuments(',
    'export async function mongoMutateDocument(',
    'export async function mongoAggregate(',
    'export async function mongoListIndexes(',
    'export async function duckdbQueryLocalFile(',
    'export async function esQueryEndpoint(',
    'export async function parseLocalSshConfig(',
    'export async function readLargeFileSlice(',
    'export async function aiSqlAssist(',
    'export async function openDetachedEditorWindow(',
  ];
  for (const fn of expectedFns) {
    assert.ok(ipc.includes(fn), `ipc.ts must export ${fn}`);
  }
});
