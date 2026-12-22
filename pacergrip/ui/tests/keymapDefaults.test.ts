import test from 'node:test';
import assert from 'node:assert/strict';
import {
  KEYMAP_PRESETS,
  SHORTCUT_ACTIONS,
  comboToCodeMirrorKey,
  normalizeCombo,
} from '../src/utils/keymap.ts';

test('default keymap preset aligns with DataGrip / JetBrains IDEA shortcuts', () => {
  const idea = KEYMAP_PRESETS.idea;

  assert.equal(idea.runCurrent, 'Ctrl+Enter');
  assert.equal(idea.runAll, 'Ctrl+Shift+Enter');
  assert.equal(idea.cancelQuery, 'Ctrl+F2');
  assert.equal(idea.formatSql, 'Ctrl+Alt+L');
  assert.equal(idea.newConsole, 'Ctrl+Shift+L');
  assert.equal(idea.searchEverywhere, 'Ctrl+Shift+A');
  assert.equal(idea.maximizeEditor, 'Ctrl+Shift+F12');
  assert.equal(idea.refreshSchema, 'Ctrl+Alt+Y');
  assert.equal(idea.toggleDbPanel, 'Alt+1');
  assert.equal(idea.toggleFilesPanel, 'Alt+2');
  assert.equal(idea.toggleStructurePanel, 'Alt+7');
  assert.equal(idea.toggleBottomPanel, 'Alt+8');
  assert.equal(idea.toggleComment, 'Ctrl+/');
  assert.equal(idea.toggleBlockComment, 'Ctrl+Shift+/');
  assert.equal(idea.duplicateLine, 'Ctrl+D');
  assert.equal(idea.deleteLine, 'Ctrl+Y');
  assert.equal(idea.toggleCase, 'Ctrl+Shift+U');
  assert.equal(idea.moveLineUp, 'Alt+Shift+ArrowUp');
  assert.equal(idea.moveLineDown, 'Alt+Shift+ArrowDown');
  assert.equal(idea.findInFile, 'Ctrl+F');
  assert.equal(idea.findReplace, 'Ctrl+R');
  assert.equal(idea.prevTab, 'Alt+ArrowLeft');
  assert.equal(idea.nextTab, 'Alt+ArrowRight');
  assert.ok(idea.toggleFullscreen === 'F11' || idea.toggleFullscreen === 'Ctrl+Alt+F');
  assert.ok(idea.closeTab === 'Ctrl+F4' || idea.closeTab === 'Ctrl+W');
  assert.ok(idea.openKeymap === 'Ctrl+Alt+S' || idea.openKeymap === 'Ctrl+,');
});

test('every declared shortcut action exists in both IDEA and VS Code presets', () => {
  for (const def of SHORTCUT_ACTIONS) {
    assert.ok(def.id in KEYMAP_PRESETS.idea, `missing ${def.id} in IDEA preset`);
    assert.ok(def.id in KEYMAP_PRESETS.vscode, `missing ${def.id} in VS Code preset`);
    assert.equal(
      normalizeCombo(def.defaultCombo),
      normalizeCombo(KEYMAP_PRESETS.idea[def.id]),
      `defaultCombo mismatch for ${def.id}`,
    );
  }
});

test('comboToCodeMirrorKey translates DataGrip editor shortcuts accurately', () => {
  assert.equal(comboToCodeMirrorKey('Ctrl+Shift+U'), 'Mod-Shift-u');
  assert.equal(comboToCodeMirrorKey('Ctrl+Alt+L'), 'Mod-Alt-l');
  assert.equal(comboToCodeMirrorKey('Alt+Shift+ArrowUp'), 'Alt-Shift-ArrowUp');
  assert.equal(comboToCodeMirrorKey('Ctrl+Shift+/'), 'Mod-Shift-/');
  assert.equal(comboToCodeMirrorKey('F11'), 'F11');
});
