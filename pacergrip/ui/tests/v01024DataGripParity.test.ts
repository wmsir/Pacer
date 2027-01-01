import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';

const UI_ROOT = path.resolve(import.meta.dirname, '..');
const PACERGRIP_ROOT = path.resolve(UI_ROOT, '..');

function readRel(base: string, rel: string): string {
  return fs.readFileSync(path.join(base, rel), 'utf8');
}

test('v0.10.24 shared IPC contract exposes all 9 new DataGrip parity commands and sessionId support', () => {
  const ipcSrc = readRel(UI_ROOT, 'src/api/ipc.ts');
  for (const cmd of [
    'list_console_sessions_cmd',
    'close_console_session_cmd',
    'set_session_search_path_cmd',
    'explain_visual_plan_cmd',
    'find_database_object_usages_cmd',
    'preview_safe_rename_refactor_cmd',
    'load_schema_cache_snapshot_cmd',
    'save_schema_cache_snapshot_cmd',
    'run_large_sql_script_stream_cmd',
  ]) {
    assert.ok(ipcSrc.includes(cmd), `ipc.ts missing command ${cmd}`);
  }
  assert.ok(ipcSrc.includes('sessionId?: string | null'), 'ipc.ts missing optional sessionId parameter');
});

test('v0.10.24 Tauri commands, lib.rs handler, and HarmonyOS bridge register all 9 commands as async', () => {
  const tauriMod = readRel(PACERGRIP_ROOT, 'src-tauri/src/commands/mod.rs');
  const tauriLib = readRel(PACERGRIP_ROOT, 'src-tauri/src/lib.rs');
  const ohosBridge = readRel(PACERGRIP_ROOT, 'crates/pacer-runtime/src/bridge.rs');

  for (const cmd of [
    'list_console_sessions_cmd',
    'close_console_session_cmd',
    'set_session_search_path_cmd',
    'explain_visual_plan_cmd',
    'find_database_object_usages_cmd',
    'preview_safe_rename_refactor_cmd',
    'load_schema_cache_snapshot_cmd',
    'save_schema_cache_snapshot_cmd',
    'run_large_sql_script_stream_cmd',
  ]) {
    assert.ok(
      tauriMod.includes(`pub async fn ${cmd}`),
      `src-tauri/src/commands/mod.rs missing pub async fn ${cmd}`,
    );
    assert.ok(tauriLib.includes(`commands::${cmd}`), `src-tauri/src/lib.rs missing commands::${cmd}`);
    assert.ok(ohosBridge.includes(`"${cmd}"`), `crates/pacer-runtime/src/bridge.rs missing "${cmd}"`);
  }
});

test('v0.10.24 App.vue statically imports and wires DataGripPowerModals, sessions, cache, Vim, and unified Search Everywhere', () => {
  const appSrc = readRel(UI_ROOT, 'src/App.vue');
  const keymapSrc = readRel(UI_ROOT, 'src/utils/keymap.ts');

  assert.ok(appSrc.includes("import DataGripPowerModals"), 'App.vue must statically import DataGripPowerModals');
  assert.ok(appSrc.includes('<DataGripPowerModals'), 'App.vue must mount <DataGripPowerModals>');
  assert.ok(appSrc.includes(':symbols="searchEverywhereSymbols"'), 'CommandPaletteModal must receive :symbols');
  assert.ok(appSrc.includes(':files="searchEverywhereFiles"'), 'CommandPaletteModal must receive :files');
  assert.ok(appSrc.includes(':vim-mode="editorVimMode"'), 'CodeEditor must receive :vim-mode');
  assert.ok(appSrc.includes(':show-inlay-hints="editorInlayHints"'), 'CodeEditor must receive :show-inlay-hints');
  assert.ok(appSrc.includes('@navigate-related-rows="handleNavigateRelatedRows"'), 'ResultGrid must wire @navigate-related-rows');
  assert.ok(appSrc.includes('hydrateSchemaCacheForProfile'), 'App.vue must hydrate persistent schema cache');
  assert.ok(appSrc.includes('schedulePersistSchemaCache'), 'App.vue must persist schema cache');
  assert.ok(appSrc.includes('sessionIsolationMode'), 'App.vue must support per-console session isolation');
  assert.ok(appSrc.includes('splitEditorDirection'), 'App.vue must support Split Right & Split Down');

  for (const id of ['columnStructure', 'findUsages', 'sqlGenerator', 'clipboardHistory', 'newScratch']) {
    assert.ok(keymapSrc.includes(`'${id}'`), `keymap.ts missing shortcut ${id}`);
  }
});
