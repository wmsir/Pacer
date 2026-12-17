export type SqlDocFormat = 'markdown' | 'sql' | 'text';
export type SqlDocInsertPosition = 'append' | 'prepend';

export interface SqlDocEntryInput {
  sql: string;
  title?: string;
  description?: string;
  projectName?: string;
  profileName?: string;
  database?: string;
  timestamp?: string;
  durationMs?: number | null;
  success?: boolean | null;
  includeMeta?: boolean;
}

export interface MergeDocOptions {
  format: SqlDocFormat;
  filePath: string;
  position: SqlDocInsertPosition;
  lineEnding: 'LF' | 'CRLF';
}

export function detectDocFormat(filePath: string): SqlDocFormat {
  const lower = (filePath || '').trim().toLowerCase();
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
  return 'text';
}

export function extractFileName(filePath: string): string {
  const normalized = (filePath || '').replace(/\\/g, '/').trim();
  if (!normalized) return '';
  const parts = normalized.split('/');
  return parts[parts.length - 1] || normalized;
}

export function stripFileExtension(fileName: string): string {
  return fileName.replace(/\.[^.]+$/, '');
}

/**
 * 从 SQL 语句中提取 `-- ...` 或 `/* ... *\/` 注释，辅助预填用途描述。
 */
export function extractCommentSummaryFromSql(sql: string): string {
  if (!sql || !sql.trim()) return '';
  const found: string[] = [];

  // 1. 块注释 /* ... */
  const blockRe = /\/\*([\s\S]*?)\*\//g;
  let m: RegExpExecArray | null;
  while ((m = blockRe.exec(sql)) !== null) {
    const cleaned = m[1]
      .split(/\r?\n/)
      .map((line) => line.replace(/^\s*\*+\s?/, '').trim())
      .filter((line) => line && !/^[-=_*]{3,}$/.test(line))
      .join(' ');
    if (cleaned) found.push(cleaned);
  }

  // 2. 行注释 -- ...（跳过单引号字符串内的 --）
  const lines = sql.split(/\r?\n/);
  for (const line of lines) {
    let inSingle = false;
    let inDouble = false;
    for (let i = 0; i < line.length - 1; i++) {
      const ch = line[i];
      if (ch === "'" && !inDouble) {
        if (inSingle && line[i + 1] === "'") {
          i++;
          continue;
        }
        inSingle = !inSingle;
      } else if (ch === '"' && !inSingle) {
        inDouble = !inDouble;
      } else if (!inSingle && !inDouble && ch === '-' && line[i + 1] === '-') {
        const comment = line.slice(i + 2).trim();
        if (comment && !/^[-=_*]{3,}$/.test(comment)) {
          found.push(comment);
        }
        break;
      }
    }
  }

  // 去重并合并
  const unique = Array.from(new Set(found));
  return unique.join('；').slice(0, 300);
}

function resolveHeadingTitle(input: SqlDocEntryInput): string {
  const custom = (input.title || '').trim();
  if (custom) return custom;
  const descFirstLine = (input.description || '')
    .trim()
    .split(/\r?\n/)[0]
    ?.trim();
  if (descFirstLine) {
    return descFirstLine.length > 42 ? `${descFirstLine.slice(0, 42)}…` : descFirstLine;
  }
  const ts = (input.timestamp || '').trim();
  return ts ? `SQL 记录 (${ts})` : 'SQL 记录';
}

function buildSourceLine(input: SqlDocEntryInput): string {
  const parts: string[] = [];
  if (input.projectName && input.projectName.trim()) {
    parts.push(input.projectName.trim());
  }
  if (input.profileName && input.profileName.trim()) {
    const target = input.database?.trim()
      ? `${input.profileName.trim()} / ${input.database.trim()}`
      : input.profileName.trim();
    parts.push(target);
  } else if (input.database && input.database.trim()) {
    parts.push(input.database.trim());
  }
  return parts.join(' · ');
}

function chooseMarkdownFence(sql: string): string {
  let maxRun = 2;
  const matches = sql.match(/`+/g);
  if (matches) {
    for (const run of matches) {
      if (run.length > maxRun) maxRun = run.length;
    }
  }
  return '`'.repeat(Math.max(3, maxRun + 1));
}

/**
 * 将 SQL 及用途描述按目标文件格式渲染为可阅读、可管理的文档片段（统一以 \n 换行，由 mergeDocContent 适配行尾）。
 */
export function formatSqlDocEntry(input: SqlDocEntryInput, format: SqlDocFormat): string {
  const cleanSql = (input.sql || '').replace(/\r\n/g, '\n').trim();
  const heading = resolveHeadingTitle(input);
  const desc = (input.description || '').replace(/\r\n/g, '\n').trim();
  const includeMeta = input.includeMeta !== false;
  const sourceLine = buildSourceLine(input);
  const ts = (input.timestamp || '').trim();
  const statusPart =
    typeof input.success === 'boolean'
      ? `${input.success ? '成功' : '失败'}${typeof input.durationMs === 'number' ? ` (${input.durationMs} ms)` : ''}`
      : '';

  if (format === 'markdown') {
    const lines: string[] = [`## ${heading}`, ''];
    if (desc) {
      for (const dLine of desc.split('\n')) {
        lines.push(dLine.trim() ? `> ${dLine}` : '>');
      }
      lines.push('');
    }
    if (includeMeta) {
      const metaLines: string[] = [];
      if (ts) metaLines.push(`- **记录时间**：${ts}`);
      if (sourceLine) metaLines.push(`- **项目 / 数据源**：\`${sourceLine}\``);
      if (statusPart) metaLines.push(`- **执行状态**：${statusPart}`);
      if (metaLines.length > 0) {
        lines.push(...metaLines, '');
      }
    }
    const fence = chooseMarkdownFence(cleanSql);
    lines.push(`${fence}sql`, cleanSql, fence);
    return lines.join('\n');
  }

  if (format === 'sql') {
    const lines: string[] = [
      '-- ============================================================',
      `-- 标题：${heading}`,
    ];
    if (desc) {
      const descLines = desc.split('\n');
      lines.push(`-- 说明：${descLines[0]}`);
      for (let i = 1; i < descLines.length; i++) {
        lines.push(`--       ${descLines[i]}`);
      }
    }
    if (includeMeta) {
      const metaItems = [sourceLine, ts, statusPart].filter(Boolean);
      if (metaItems.length > 0) {
        lines.push(`-- 来源：${metaItems.join(' | ')}`);
      }
    }
    lines.push('-- ============================================================');
    const sqlWithSemi = cleanSql.endsWith(';') ? cleanSql : `${cleanSql};`;
    lines.push(sqlWithSemi);
    return lines.join('\n');
  }

  // Plain text (.txt / others)
  const lines: string[] = [
    '============================================================',
    `[${heading}]${includeMeta && ts ? ` (${ts})` : ''}`,
  ];
  if (desc) {
    lines.push(`说明：${desc}`);
  }
  if (includeMeta) {
    const metaItems = [sourceLine, statusPart].filter(Boolean);
    if (metaItems.length > 0) {
      lines.push(`来源：${metaItems.join(' | ')}`);
    }
  }
  lines.push('------------------------------------------------------------', cleanSql, '============================================================');
  return lines.join('\n');
}

/**
 * 将格式化后的新 SQL 片段安全合并到原文档内容中：
 * - 新建 Markdown 文件自动补充一级标题；
 * - prepend 模式对以 `# 一级标题` 开头的 Markdown 会智能插在标题下方；
 * - 严格保留原文件 LF / CRLF 换行风格。
 */
export function mergeDocContent(
  existingContent: string,
  newEntry: string,
  options: MergeDocOptions,
): string {
  const eol = options.lineEnding === 'CRLF' ? '\r\n' : '\n';
  const normalizedExisting = (existingContent || '').replace(/\r\n/g, '\n');
  const normalizedEntry = (newEntry || '').replace(/\r\n/g, '\n').trim();
  const baseName = stripFileExtension(extractFileName(options.filePath)) || 'SQL 记录文档';

  let mergedLf: string;
  if (!normalizedExisting.trim()) {
    if (options.format === 'markdown') {
      mergedLf = `# ${baseName}\n\n${normalizedEntry}\n`;
    } else {
      mergedLf = `${normalizedEntry}\n`;
    }
  } else if (options.position === 'prepend') {
    if (options.format === 'markdown') {
      // 若 Markdown 首行是一级标题（# Title），新条目插在标题后面而不是把标题挤下去
      const h1Match = normalizedExisting.match(/^([ \t]*# [^\n]+(?:\n[ \t]*\n)?)/);
      if (h1Match) {
        const headerPart = h1Match[1].trimEnd();
        const restPart = normalizedExisting.slice(h1Match[1].length).replace(/^\n+/, '');
        mergedLf = restPart
          ? `${headerPart}\n\n${normalizedEntry}\n\n${restPart.trimEnd()}\n`
          : `${headerPart}\n\n${normalizedEntry}\n`;
      } else {
        mergedLf = `${normalizedEntry}\n\n${normalizedExisting.trimStart().trimEnd()}\n`;
      }
    } else {
      mergedLf = `${normalizedEntry}\n\n${normalizedExisting.trimStart().trimEnd()}\n`;
    }
  } else {
    mergedLf = `${normalizedExisting.trimEnd()}\n\n${normalizedEntry}\n`;
  }

  return eol === '\r\n' ? mergedLf.replace(/\n/g, '\r\n') : mergedLf;
}

export function isUnauthorizedFileError(err: unknown): boolean {
  const msg = String(err || '');
  return msg.includes('安全限制') || msg.includes('未授权');
}

export function isFileNotFoundError(err: unknown): boolean {
  const msg = String(err || '').toLowerCase();
  return (
    msg.includes('not found') ||
    msg.includes('no such file') ||
    msg.includes('os error 2') ||
    msg.includes('不存在') ||
    msg.includes('找不到指定的文件')
  );
}

export function formatNowTimestamp(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}
