import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import {
  buildStarterFileContent,
  clampPopupPosition,
  ensureExtensionIfMissing,
  getPathBaseName,
  getPathParentDir,
  inferScriptFileKind,
  isPathEqualOrDescendant,
  normalizeFsPath,
  pathsEqual,
  remapPathAfterRename,
  suggestNextEntryName,
  validateScriptEntryName,
} from '../src/utils/projectScripts.ts';

test('normalizeFsPath strips Windows verbatim prefixes and trailing slashes', () => {
  assert.equal(normalizeFsPath('\\\\?\\C:\\Users\\demo\\scripts\\'), 'C:/Users/demo/scripts');
  assert.equal(normalizeFsPath('//?/C:/Users/demo/scripts/'), 'C:/Users/demo/scripts');
  assert.equal(normalizeFsPath('//?/UNC/server/share/sql/'), '//server/share/sql');
  assert.equal(getPathBaseName('C:\\work\\scripts\\01.sql'), '01.sql');
  assert.equal(getPathParentDir('C:\\work\\scripts\\01.sql'), 'C:/work/scripts');
});

test('pathsEqual and isPathEqualOrDescendant handle case-insensitivity and slashes', () => {
  assert.equal(pathsEqual('C:\\Proj\\Scripts', 'c:/proj/scripts/'), true);
  assert.equal(isPathEqualOrDescendant('C:/Proj/Scripts/a/b.sql', 'c:\\proj\\scripts'), true);
  assert.equal(isPathEqualOrDescendant('C:/Proj/Scripts2/a.sql', 'C:/Proj/Scripts'), false);
});

test('validateScriptEntryName rejects path traversal, illegal chars, and Windows reserved names', () => {
  assert.equal(validateScriptEntryName('01_daily_orders.sql'), null);
  assert.equal(validateScriptEntryName('报表查询.sql'), null);
  assert.ok(validateScriptEntryName(''));
  assert.ok(validateScriptEntryName('..'));
  assert.ok(validateScriptEntryName('../escape.sql'));
  assert.ok(validateScriptEntryName('a/b.sql'));
  assert.ok(validateScriptEntryName('a\\b.sql'));
  assert.ok(validateScriptEntryName('bad:name.sql'));
  assert.ok(validateScriptEntryName('CON.sql'));
  assert.ok(validateScriptEntryName('aux'));
  assert.ok(validateScriptEntryName('trailing.'));
});

test('ensureExtensionIfMissing and suggestNextEntryName produce clean sequential names', () => {
  assert.equal(ensureExtensionIfMissing('orders', '.sql'), 'orders.sql');
  assert.equal(ensureExtensionIfMissing('orders.ddl', '.sql'), 'orders.ddl');
  assert.equal(ensureExtensionIfMissing('guide', '.md'), 'guide.md');

  assert.equal(suggestNextEntryName([], 'sql'), 'query_01.sql');
  assert.equal(suggestNextEntryName(['query_01.sql', 'QUERY_02.SQL'], 'sql'), 'query_03.sql');
  assert.equal(suggestNextEntryName(['notes_01.md'], 'md'), 'notes_02.md');
  assert.equal(suggestNextEntryName([], 'dir'), 'scripts');
  assert.equal(suggestNextEntryName(['scripts'], 'dir'), 'scripts_01');
});

test('remapPathAfterRename updates exact file and nested descendants cleanly', () => {
  assert.equal(
    remapPathAfterRename('C:/proj/scripts/old.sql', 'C:/proj/scripts/old.sql', 'C:/proj/scripts/new.sql'),
    'C:/proj/scripts/new.sql',
  );
  assert.equal(
    remapPathAfterRename(
      'C:/proj/scripts/reports/weekly.sql',
      'C:/proj/scripts/reports',
      'C:/proj/scripts/analytics',
    ),
    'C:/proj/scripts/analytics/weekly.sql',
  );
  assert.equal(
    remapPathAfterRename(
      'C:/proj/scripts/reports_v2/weekly.sql',
      'C:/proj/scripts/reports',
      'C:/proj/scripts/analytics',
    ),
    null,
  );
});

test('buildStarterFileContent, inferScriptFileKind, and clampPopupPosition behave reliably', () => {
  assert.ok(buildStarterFileContent('report.sql', '核心账务').includes('SELECT 1'));
  assert.ok(buildStarterFileContent('guide.md', '核心账务').includes('```sql'));
  assert.equal(inferScriptFileKind('a.SQL'), 'sql');
  assert.equal(inferScriptFileKind('doc.md'), 'markdown');
  assert.equal(inferScriptFileKind('meta.json'), 'json');

  const clamped = clampPopupPosition(1240, 760, 212, 260, 1280, 800);
  assert.ok(clamped.x <= 1280 - 212 - 8);
  assert.ok(clamped.y <= 800 - 260 - 8);
  assert.ok(clamped.x >= 8 && clamped.y >= 8);
});

test('OpenIDEA Islands palette tokens, vertical tool stripes, ActionMenu, and right-side project scripts docking are wired', () => {
  const uiRoot = path.resolve(import.meta.dirname, '..');
  const css = fs.readFileSync(path.join(uiRoot, 'src', 'styles', 'datagrip.css'), 'utf8');
  const appVue = fs.readFileSync(path.join(uiRoot, 'src', 'App.vue'), 'utf8');
  const fileExplorer = fs.readFileSync(
    path.join(uiRoot, 'src', 'components', 'FileExplorer.vue'),
    'utf8',
  );
  const dbTree = fs.readFileSync(
    path.join(uiRoot, 'src', 'components', 'DatabaseTree.vue'),
    'utf8',
  );

  assert.equal(fs.existsSync(path.join(uiRoot, 'src', 'components', 'IdeIcon.vue')), true);
  assert.equal(fs.existsSync(path.join(uiRoot, 'src', 'components', 'ActionMenu.vue')), true);
  assert.match(css, /--bg-frame:\s*#e9eaee/i);
  assert.match(css, /--bg-island:\s*#ffffff/i);
  assert.match(css, /--accent:\s*#3871e1/i);
  assert.match(css, /--bg-frame:\s*#26282c/i);
  assert.match(css, /--bg-island:\s*#191a1c/i);
  assert.match(css, /\.oi-stripe\s*\{/);
  assert.match(css, /\.oi-menu-popup\s*\{/);
  assert.match(css, /@media\s*\(forced-colors:\s*active\)/i);
  assert.match(appVue, /localStorage\.getItem\('pacer\.filesDockSide'\)\s*===\s*'left'\s*\?\s*'left'\s*:\s*'right'/);
  assert.match(appVue, /oi-stripe-left/);
  assert.match(appVue, /oi-stripe-right/);
  assert.match(appVue, /name="more-horizontal"/);
  assert.match(fileExplorer, /name="more-vertical"/);
  assert.match(dbTree, /name="more-vertical"/);
  assert.doesNotMatch(fileExplorer, /···/);
  assert.doesNotMatch(dbTree, /···/);
});
