import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const uiRoot = path.resolve(__dirname, '..');
const tauriRoot = path.resolve(uiRoot, '..', 'src-tauri');

test('index.html has zero inline style/script tags so desktop CSP never disables unsafe-inline style-src', () => {
  const html = fs.readFileSync(path.join(uiRoot, 'index.html'), 'utf8');
  assert.doesNotMatch(
    html,
    /<style\b[^>]*>[\s\S]*?<\/style>/i,
    'index.html must not contain inline <style> blocks; Tauri auto-hashes them into style-src and breaks CodeMirror style-mod + Vue :style bindings',
  );
  const inlineScripts = [...html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)].filter(
    (m) => !/\bsrc\s*=/.test(m[1] || '') && (m[2] || '').trim().length > 0,
  );
  assert.equal(inlineScripts.length, 0, 'index.html must not contain inline <script> blocks');
  assert.match(html, /href="\.\/boot\.css"/, 'index.html should load ./boot.css');
  assert.match(html, /src="\.\/theme-init\.js"/, 'index.html should load ./theme-init.js');
  assert.equal(fs.existsSync(path.join(uiRoot, 'public', 'boot.css')), true);
  assert.equal(fs.existsSync(path.join(uiRoot, 'public', 'theme-init.js')), true);
});

test('tauri.conf.json disables style-src CSP hash rewriting and permits style-mod + style-src-attr', () => {
  const raw = fs.readFileSync(path.join(tauriRoot, 'tauri.conf.json'), 'utf8');
  const conf = JSON.parse(raw) as {
    app?: {
      security?: {
        csp?: string;
        dangerousDisableAssetCspModification?: boolean | string[];
      };
    };
  };
  const sec = conf.app?.security;
  assert.ok(sec, 'app.security must be present');
  const csp = sec.csp || '';
  assert.match(csp, /style-src\s+[^;]*'unsafe-inline'/);
  assert.match(csp, /style-src-attr\s+[^;]*'unsafe-inline'/);
  assert.doesNotMatch(csp, /script-src\s+[^;]*'unsafe-inline'/);
  assert.ok(
    sec.dangerousDisableAssetCspModification === true ||
      (Array.isArray(sec.dangerousDisableAssetCspModification) &&
        sec.dangerousDisableAssetCspModification.includes('style-src')),
    'dangerousDisableAssetCspModification must include style-src',
  );
});

test('datagrip.css guarantees horizontal flex layout for CodeMirror gutters and content', () => {
  const css = fs.readFileSync(path.join(uiRoot, 'src', 'styles', 'datagrip.css'), 'utf8');
  assert.match(css, /\.cm-host\s+\.cm-scroller\s*\{[^}]*display:\s*flex\s*!important/s);
  assert.match(css, /\.cm-host\s+\.cm-gutters\s*\{[^}]*display:\s*flex/s);
  assert.match(css, /\.cm-host\s+\.cm-gutter\s*\{[^}]*flex-direction:\s*column/s);
  assert.match(css, /\.cm-host\s+\.cm-content\.cm-lineWrapping\s*\{[^}]*white-space:\s*pre-wrap/s);
  assert.match(css, /\.dropdown-menu\s*\{[^}]*max-height:\s*min\(/s, 'dropdown menus must clamp height to viewport');
  assert.match(css, /@media\s*\(max-width:\s*1100px\)\s*\{\s*\.ide-header/s, 'header should stay single-row at 1280px+');
});

test('App.vue keeps header decluttered with workspace-tools popover and subbar overflow menu', () => {
  const app = fs.readFileSync(path.join(uiRoot, 'src', 'App.vue'), 'utf8');
  assert.match(app, /openMenu\s*===\s*'workspace-tools'/);
  assert.match(app, /openMenu\s*===\s*'subbar-more'/);
  assert.match(app, /role="toolbar"/);
});

