export interface FileTabPathRef {
  path: string | null;
  title: string;
  fileKind: string;
}

const ILLEGAL_NAME_RE = /[<>:"/\\|?*\u0000-\u001f]/;
const RESERVED_WIN_NAMES = new Set([
  'CON',
  'PRN',
  'AUX',
  'NUL',
  'COM1',
  'COM2',
  'COM3',
  'COM4',
  'COM5',
  'COM6',
  'COM7',
  'COM8',
  'COM9',
  'LPT1',
  'LPT2',
  'LPT3',
  'LPT4',
  'LPT5',
  'LPT6',
  'LPT7',
  'LPT8',
  'LPT9',
]);

export function normalizeFsPath(raw?: string | null): string {
  if (!raw) return '';
  let s = raw.trim().replace(/\\/g, '/');
  if (s.startsWith('//?/UNC/')) {
    s = `//${s.slice('//?/UNC/'.length)}`;
  } else if (s.startsWith('//?/')) {
    s = s.slice('//?/'.length);
  }
  if (s.length > 1) {
    s = s.replace(/\/+$/, '');
  }
  return s;
}

export function pathsEqual(a?: string | null, b?: string | null): boolean {
  const na = normalizeFsPath(a).toLowerCase();
  const nb = normalizeFsPath(b).toLowerCase();
  return Boolean(na && nb && na === nb);
}

export function isPathEqualOrDescendant(targetPath?: string | null, ancestorPath?: string | null): boolean {
  const nt = normalizeFsPath(targetPath).toLowerCase();
  const na = normalizeFsPath(ancestorPath).toLowerCase();
  if (!nt || !na) return false;
  return nt === na || nt.startsWith(`${na}/`);
}

export function getPathBaseName(raw?: string | null): string {
  const norm = normalizeFsPath(raw);
  if (!norm) return '';
  const idx = norm.lastIndexOf('/');
  return idx >= 0 ? norm.slice(idx + 1) : norm;
}

export function getPathParentDir(raw?: string | null): string {
  const norm = normalizeFsPath(raw);
  if (!norm) return '';
  const idx = norm.lastIndexOf('/');
  if (idx <= 0) return norm;
  return norm.slice(0, idx);
}

export function validateScriptEntryName(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) return '名称不能为空';
  if (trimmed === '.' || trimmed === '..') return '名称不能为 . 或 ..';
  if (trimmed.length > 180) return '名称不能超过 180 个字符';
  if (trimmed.endsWith('.')) return '名称不能以英文句点结尾';
  if (ILLEGAL_NAME_RE.test(trimmed)) {
    return '名称不能包含路径分隔符或非法字符 (< > : " / \\ | ? *)';
  }
  const stem = trimmed.split('.')[0]?.toUpperCase() ?? '';
  if (RESERVED_WIN_NAMES.has(stem)) {
    return `名称使用了系统保留字: ${trimmed}`;
  }
  return null;
}

export function ensureExtensionIfMissing(rawName: string, defaultExt: '.sql' | '.md' | ''): string {
  const trimmed = rawName.trim();
  if (!trimmed || !defaultExt) return trimmed;
  if (trimmed.includes('.')) return trimmed;
  return `${trimmed}${defaultExt}`;
}

export function suggestNextEntryName(
  existingNames: string[],
  kind: 'sql' | 'md' | 'dir',
): string {
  const taken = new Set(existingNames.map((n) => n.toLowerCase()));
  const base = kind === 'sql' ? 'query' : kind === 'md' ? 'notes' : 'scripts';
  const ext = kind === 'sql' ? '.sql' : kind === 'md' ? '.md' : '';
  if (kind === 'dir' && !taken.has(base)) {
    return base;
  }
  for (let i = 1; i <= 999; i += 1) {
    const num = String(i).padStart(2, '0');
    const candidate = kind === 'dir' ? `${base}_${num}` : `${base}_${num}${ext}`;
    if (!taken.has(candidate.toLowerCase())) {
      return candidate;
    }
  }
  return `${base}_${Date.now()}${ext}`;
}

export function buildStarterFileContent(fileName: string, projectName?: string | null): string {
  const lower = fileName.trim().toLowerCase();
  const title = fileName.trim().replace(/\.[^.]+$/, '') || 'query';
  const projNote = projectName?.trim() ? `（项目：${projectName.trim()}）` : '';
  if (lower.endsWith('.md') || lower.endsWith('.markdown')) {
    return `# ${title}\n\n> 项目脚本手册${projNote}\n\n\`\`\`sql\nSELECT 1 AS status;\n\`\`\`\n`;
  }
  if (lower.endsWith('.sql') || lower.endsWith('.ddl') || lower.endsWith('.dml')) {
    return `-- ${fileName}${projNote}\n\nSELECT 1 AS status;\n`;
  }
  return '';
}

export function remapPathAfterRename(
  currentPath: string,
  oldEntryPath: string,
  newEntryPath: string,
): string | null {
  const curNorm = normalizeFsPath(currentPath);
  const oldNorm = normalizeFsPath(oldEntryPath);
  const newNorm = normalizeFsPath(newEntryPath);
  if (!curNorm || !oldNorm || !newNorm) return null;
  const curLow = curNorm.toLowerCase();
  const oldLow = oldNorm.toLowerCase();
  if (curLow === oldLow) {
    return newNorm;
  }
  if (curLow.startsWith(`${oldLow}/`)) {
    return `${newNorm}${curNorm.slice(oldNorm.length)}`;
  }
  return null;
}

export function inferScriptFileKind(fileName: string): 'sql' | 'markdown' | 'json' | 'xml' | 'text' {
  const lower = fileName.trim().toLowerCase();
  if (lower.endsWith('.md') || lower.endsWith('.markdown') || lower.endsWith('.mdx')) {
    return 'markdown';
  }
  if (
    lower.endsWith('.sql') ||
    lower.endsWith('.ddl') ||
    lower.endsWith('.dml') ||
    lower.endsWith('.psql')
  ) {
    return 'sql';
  }
  if (lower.endsWith('.json')) return 'json';
  if (lower.endsWith('.xml')) return 'xml';
  return 'text';
}

export function clampPopupPosition(
  x: number,
  y: number,
  menuWidth: number,
  menuHeight: number,
  viewportWidth: number,
  viewportHeight: number,
  margin = 8,
): { x: number; y: number } {
  const maxX = Math.max(margin, viewportWidth - menuWidth - margin);
  const maxY = Math.max(margin, viewportHeight - menuHeight - margin);
  return {
    x: Math.max(margin, Math.min(x, maxX)),
    y: Math.max(margin, Math.min(y, maxY)),
  };
}
