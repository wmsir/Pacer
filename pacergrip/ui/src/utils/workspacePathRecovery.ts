export const DEMO_HANDBOOK_FILENAME = '示例查询手册.md';

function extractBaseName(filePath: string): string {
  const normalized = (filePath || '').replace(/\\/g, '/').trim();
  if (!normalized) return '';
  const parts = normalized.split('/');
  return parts[parts.length - 1] || normalized;
}

function isUnauthorizedError(err: unknown): boolean {
  const msg = String(err || '');
  return msg.includes('安全限制') || msg.includes('未授权');
}

function isNotFoundError(err: unknown): boolean {
  const msg = String(err || '').toLowerCase();
  return (
    msg.includes('not found') ||
    msg.includes('no such file') ||
    msg.includes('os error 2') ||
    msg.includes('不存在') ||
    msg.includes('找不到指定的文件')
  );
}

/**
 * Strips Windows verbatim prefixes (`\\?\` / `//?/`) and normalizes path separators to `/`,
 * trimming trailing slashes while keeping drive roots (`C:/`) and POSIX root (`/`).
 */
export function normalizeSlashPath(path: string): string {
  let norm = (path || '').trim().replace(/\\/g, '/');
  if (norm.startsWith('//?/UNC/')) {
    norm = `//${norm.slice('//?/UNC/'.length)}`;
  } else if (norm.startsWith('//?/')) {
    norm = norm.slice('//?/'.length);
  }
  if (/^[a-zA-Z]:\/+$/.test(norm)) {
    return `${norm[0].toUpperCase()}:/`;
  }
  if (/^[a-z]:\//.test(norm)) {
    norm = `${norm[0].toUpperCase()}${norm.slice(1)}`;
  }
  if (/^\/+$/.test(norm)) {
    return '/';
  }
  return norm.replace(/\/+$/, '');
}

export function sameFsPath(a?: string | null, b?: string | null): boolean {
  if (!a || !b) return false;
  return normalizeSlashPath(a).toLowerCase() === normalizeSlashPath(b).toLowerCase();
}

export function getParentDirPath(path: string): string {
  const norm = normalizeSlashPath(path);
  if (!norm || norm === '/' || /^[a-zA-Z]:\/$/.test(norm)) return norm;
  const idx = norm.lastIndexOf('/');
  if (idx < 0) return '';
  if (idx === 0) return '/';
  const parent = norm.slice(0, idx);
  if (/^[a-zA-Z]:$/.test(parent)) return `${parent}/`;
  return parent;
}

export function isPathInsideDir(targetPath?: string | null, rootDir?: string | null): boolean {
  if (!targetPath || !rootDir) return false;
  const target = normalizeSlashPath(targetPath).toLowerCase();
  const root = normalizeSlashPath(rootDir).toLowerCase();
  if (!target || !root) return false;
  if (target === root) return true;
  const prefix = root.endsWith('/') ? root : `${root}/`;
  return target.startsWith(prefix);
}

/**
 * Detects whether a file path refers to Pacer's built-in sample Markdown query handbook.
 */
export function isDemoHandbookPath(path?: string | null): boolean {
  if (!path) return false;
  return extractBaseName(normalizeSlashPath(path)) === DEMO_HANDBOOK_FILENAME;
}

/**
 * Detects stale demo handbook paths left over from a previous install location or portable run
 * (for example `C:/Users/.../Downloads/pacer-workspace/示例查询手册.md` when active workspace moved).
 */
export function isStaleExternalDemoHandbookPath(
  path?: string | null,
  currentWorkspaceDir?: string | null,
): boolean {
  if (!isDemoHandbookPath(path)) return false;
  if (!currentWorkspaceDir || !currentWorkspaceDir.trim()) return true;
  const activeDemo = `${normalizeSlashPath(currentWorkspaceDir)}/${DEMO_HANDBOOK_FILENAME}`;
  return !sameFsPath(path, activeDemo);
}

/**
 * Removes a stale entry from `recentFiles` and optionally prepends its replacement without duplicates.
 */
export function replaceRecentFilePath(
  list: string[],
  stalePath: string,
  replacementPath?: string | null,
  limit = 12,
): string[] {
  const staleNorm = normalizeSlashPath(stalePath).toLowerCase();
  const nextNorm = replacementPath ? normalizeSlashPath(replacementPath) : '';
  const nextLower = nextNorm.toLowerCase();

  const filtered = list
    .map((item) => normalizeSlashPath(item))
    .filter((item) => {
      const lower = item.toLowerCase();
      if (!lower || lower === staleNorm) return false;
      if (nextLower && lower === nextLower) return false;
      return true;
    });

  if (nextNorm) {
    filtered.unshift(nextNorm);
  }
  return filtered.slice(0, limit);
}

export type FileAccessErrorKind = 'unauthorized' | 'not_found' | 'other';

export interface ClassifiedFileError {
  kind: FileAccessErrorKind;
  fileName: string;
  summary: string;
}

export function classifyFileAccessError(
  err: unknown,
  targetPath: string,
  action: 'read' | 'write' | 'dir' | 'reveal',
): ClassifiedFileError {
  const norm = normalizeSlashPath(targetPath);
  const fileName = extractBaseName(norm) || norm || '目标路径';
  if (isUnauthorizedError(err)) {
    const summaryByAction: Record<typeof action, string> = {
      read: `文件「${fileName}」位于当前工作区之外，重新选择一次即可自动记住授权并打开`,
      write: `文件「${fileName}」所在路径尚未授权写入，可另存为以确认授权`,
      dir: `目录「${fileName}」尚未在当前工作区授权访问，请重新选择该文件夹`,
      reveal: `路径「${fileName}」尚未在当前工作区授权，暂无法直接定位`,
    };
    return { kind: 'unauthorized', fileName, summary: summaryByAction[action] };
  }
  if (isNotFoundError(err)) {
    const summaryByAction: Record<typeof action, string> = {
      read: `找不到文件「${fileName}」（可能已移动、重命名或删除）`,
      write: `目标保存路径不存在: ${fileName}`,
      dir: `目录「${fileName}」不存在（可能已移动或删除）`,
      reveal: `路径「${fileName}」已不存在`,
    };
    return { kind: 'not_found', fileName, summary: summaryByAction[action] };
  }
  return {
    kind: 'other',
    fileName,
    summary: String(err || '未知文件错误'),
  };
}
