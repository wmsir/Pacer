import test from 'node:test';
import assert from 'node:assert/strict';

import {
  classifyFileAccessError,
  getParentDirPath,
  isDemoHandbookPath,
  isPathInsideDir,
  isStaleExternalDemoHandbookPath,
  normalizeSlashPath,
  replaceRecentFilePath,
  sameFsPath,
} from '../src/utils/workspacePathRecovery.ts';

test('normalizeSlashPath strips Windows verbatim prefix and normalizes slashes', () => {
  assert.equal(
    normalizeSlashPath('\\\\?\\C:\\Users\\Administrator\\Downloads\\pacer-workspace\\示例查询手册.md'),
    'C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md',
  );
  assert.equal(
    normalizeSlashPath('//?/C:/Users/Administrator/AppData/Local/Pacer/pacer-workspace/'),
    'C:/Users/Administrator/AppData/Local/Pacer/pacer-workspace',
  );
  assert.equal(normalizeSlashPath('C:\\'), 'C:/');
  assert.equal(normalizeSlashPath('/'), '/');
});

test('sameFsPath and isPathInsideDir compare paths case-insensitively', () => {
  assert.equal(
    sameFsPath(
      'C:\\Users\\Admin\\Downloads\\pacer-workspace\\示例查询手册.md',
      'c:/users/admin/downloads/pacer-workspace/示例查询手册.md',
    ),
    true,
  );
  assert.equal(
    isPathInsideDir(
      'C:/Users/Admin/AppData/Local/Pacer/pacer-workspace/projects/default/scripts/q.sql',
      'c:\\Users\\Admin\\AppData\\Local\\Pacer\\pacer-workspace\\projects',
    ),
    true,
  );
  assert.equal(
    isPathInsideDir(
      'C:/Users/Admin/Downloads/pacer-workspace/示例查询手册.md',
      'C:/Users/Admin/AppData/Local/Pacer/pacer-workspace',
    ),
    false,
  );
});

test('detects stale portable demo handbook path outside active workspace', () => {
  const staleDownloadsDemo = 'C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md';
  const activeWs = 'C:/Users/Administrator/AppData/Local/Pacer/pacer-workspace';
  const activeDemo = `${activeWs}/示例查询手册.md`;

  assert.equal(isDemoHandbookPath(staleDownloadsDemo), true);
  assert.equal(isDemoHandbookPath('C:/Users/Administrator/Downloads/other.md'), false);
  assert.equal(isStaleExternalDemoHandbookPath(staleDownloadsDemo, activeWs), true);
  assert.equal(isStaleExternalDemoHandbookPath(activeDemo, activeWs), false);
});

test('replaceRecentFilePath heals stale entry and deduplicates case-insensitively', () => {
  const stale = 'C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md';
  const active = 'C:/Users/Administrator/AppData/Local/Pacer/pacer-workspace/示例查询手册.md';
  const list = [
    stale,
    'D:/work/report.sql',
    'c:\\Users\\Administrator\\AppData\\Local\\Pacer\\pacer-workspace\\示例查询手册.md',
  ];

  assert.deepEqual(replaceRecentFilePath(list, stale, active), [active, 'D:/work/report.sql']);
  assert.deepEqual(replaceRecentFilePath(list, stale, null), ['D:/work/report.sql', active]);
});

test('getParentDirPath extracts Windows and POSIX parent folders', () => {
  assert.equal(
    getParentDirPath('C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md'),
    'C:/Users/Administrator/Downloads/pacer-workspace',
  );
  assert.equal(getParentDirPath('C:/test.sql'), 'C:/');
  assert.equal(getParentDirPath('/opt/scripts/init.sql'), '/opt/scripts');
});

test('classifyFileAccessError distinguishes unauthorized vs not-found errors', () => {
  const unauth = classifyFileAccessError(
    '安全限制：拒绝读取未授权工作区或未通过系统对话框选择的文件 (C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md)',
    'C:/Users/Administrator/Downloads/pacer-workspace/示例查询手册.md',
    'read',
  );
  assert.equal(unauth.kind, 'unauthorized');
  assert.equal(unauth.fileName, '示例查询手册.md');
  assert.ok(unauth.summary.includes('重新选择一次即可自动记住授权'));

  const missing = classifyFileAccessError(
    '无法解析目标路径: 系统找不到指定的文件。 (os error 2)',
    'D:/tmp/deleted.sql',
    'read',
  );
  assert.equal(missing.kind, 'not_found');
  assert.ok(missing.summary.includes('找不到文件'));
});
