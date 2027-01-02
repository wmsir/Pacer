export interface InlineDiffLine {
  kind: 'unchanged' | 'removed' | 'added';
  oldLineNumber: number | null;
  newLineNumber: number | null;
  text: string;
}

export interface InlineDiffSummary {
  lines: InlineDiffLine[];
  addedCount: number;
  removedCount: number;
  unchangedCount: number;
  hasChanges: boolean;
}

const MAX_LCS_CELLS = 2_500_000;

function splitNormalizedLines(text: string): string[] {
  if (!text) return [];
  return text.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
}

/**
 * Computes an aligned LCS-based line diff between original and rewritten SQL,
 * attaching 1-based line numbers for removed (`-`), added (`+`), and unchanged lines.
 */
export function computeInlineSqlLineDiff(
  originalSql: string,
  rewrittenSql: string,
): InlineDiffSummary {
  const oldLines = splitNormalizedLines(originalSql);
  const newLines = splitNormalizedLines(rewrittenSql);

  if (oldLines.length === 0 && newLines.length === 0) {
    return {
      lines: [],
      addedCount: 0,
      removedCount: 0,
      unchangedCount: 0,
      hasChanges: false,
    };
  }

  let prefixLen = 0;
  const minLen = Math.min(oldLines.length, newLines.length);
  while (prefixLen < minLen && oldLines[prefixLen] === newLines[prefixLen]) {
    prefixLen += 1;
  }

  let suffixLen = 0;
  while (
    suffixLen < minLen - prefixLen &&
    oldLines[oldLines.length - 1 - suffixLen] === newLines[newLines.length - 1 - suffixLen]
  ) {
    suffixLen += 1;
  }

  const lines: InlineDiffLine[] = [];
  let oldLineNo = 1;
  let newLineNo = 1;
  let addedCount = 0;
  let removedCount = 0;
  let unchangedCount = 0;

  for (let i = 0; i < prefixLen; i += 1) {
    lines.push({
      kind: 'unchanged',
      oldLineNumber: oldLineNo,
      newLineNumber: newLineNo,
      text: oldLines[i],
    });
    oldLineNo += 1;
    newLineNo += 1;
    unchangedCount += 1;
  }

  const oldMid = oldLines.slice(prefixLen, oldLines.length - suffixLen);
  const newMid = newLines.slice(prefixLen, newLines.length - suffixLen);
  const m = oldMid.length;
  const n = newMid.length;

  if (m === 0 && n > 0) {
    for (let j = 0; j < n; j += 1) {
      lines.push({
        kind: 'added',
        oldLineNumber: null,
        newLineNumber: newLineNo,
        text: newMid[j],
      });
      newLineNo += 1;
      addedCount += 1;
    }
  } else if (n === 0 && m > 0) {
    for (let i = 0; i < m; i += 1) {
      lines.push({
        kind: 'removed',
        oldLineNumber: oldLineNo,
        newLineNumber: null,
        text: oldMid[i],
      });
      oldLineNo += 1;
      removedCount += 1;
    }
  } else if (m > 0 && n > 0) {
    if (m * n <= MAX_LCS_CELLS) {
      // Bottom-up LCS table using flat Int32Array for low allocation overhead.
      const stride = n + 1;
      const dp = new Int32Array((m + 1) * stride);
      for (let i = m - 1; i >= 0; i -= 1) {
        const rowOffset = i * stride;
        const nextRowOffset = (i + 1) * stride;
        const oldLine = oldMid[i];
        for (let j = n - 1; j >= 0; j -= 1) {
          if (oldLine === newMid[j]) {
            dp[rowOffset + j] = dp[nextRowOffset + j + 1] + 1;
          } else {
            const down = dp[nextRowOffset + j];
            const right = dp[rowOffset + j + 1];
            dp[rowOffset + j] = down >= right ? down : right;
          }
        }
      }

      let i = 0;
      let j = 0;
      while (i < m && j < n) {
        if (oldMid[i] === newMid[j]) {
          lines.push({
            kind: 'unchanged',
            oldLineNumber: oldLineNo,
            newLineNumber: newLineNo,
            text: oldMid[i],
          });
          oldLineNo += 1;
          newLineNo += 1;
          unchangedCount += 1;
          i += 1;
          j += 1;
        } else if (dp[(i + 1) * stride + j] >= dp[i * stride + (j + 1)]) {
          lines.push({
            kind: 'removed',
            oldLineNumber: oldLineNo,
            newLineNumber: null,
            text: oldMid[i],
          });
          oldLineNo += 1;
          removedCount += 1;
          i += 1;
        } else {
          lines.push({
            kind: 'added',
            oldLineNumber: null,
            newLineNumber: newLineNo,
            text: newMid[j],
          });
          newLineNo += 1;
          addedCount += 1;
          j += 1;
        }
      }

      while (i < m) {
        lines.push({
          kind: 'removed',
          oldLineNumber: oldLineNo,
          newLineNumber: null,
          text: oldMid[i],
        });
        oldLineNo += 1;
        removedCount += 1;
        i += 1;
      }

      while (j < n) {
        lines.push({
          kind: 'added',
          oldLineNumber: null,
          newLineNumber: newLineNo,
          text: newMid[j],
        });
        newLineNo += 1;
        addedCount += 1;
        j += 1;
      }
    } else {
      // Bounded fallback for very large diverging blocks.
      for (let i = 0; i < m; i += 1) {
        lines.push({
          kind: 'removed',
          oldLineNumber: oldLineNo,
          newLineNumber: null,
          text: oldMid[i],
        });
        oldLineNo += 1;
        removedCount += 1;
      }
      for (let j = 0; j < n; j += 1) {
        lines.push({
          kind: 'added',
          oldLineNumber: null,
          newLineNumber: newLineNo,
          text: newMid[j],
        });
        newLineNo += 1;
        addedCount += 1;
      }
    }
  }

  for (let s = 0; s < suffixLen; s += 1) {
    const idx = oldLines.length - suffixLen + s;
    lines.push({
      kind: 'unchanged',
      oldLineNumber: oldLineNo,
      newLineNumber: newLineNo,
      text: oldLines[idx],
    });
    oldLineNo += 1;
    newLineNo += 1;
    unchangedCount += 1;
  }

  return {
    lines,
    addedCount,
    removedCount,
    unchangedCount,
    hasChanges: addedCount > 0 || removedCount > 0,
  };
}

interface ProtectedSegment {
  placeholder: string;
  raw: string;
}

function protectQuotedAndComments(sql: string): {
  masked: string;
  segments: ProtectedSegment[];
} {
  const segments: ProtectedSegment[] = [];
  let idx = 0;
  const tokenRegex =
    /(--[^\n]*|\/\*[\s\S]*?\*\/|'(?:''|\\'|[^'])*'|"(?:""|\\"|[^"])*"|`(?:``|[^`])*`)/g;
  const masked = sql.replace(tokenRegex, (match) => {
    const placeholder = `__PACER_SEG_${idx}__`;
    idx += 1;
    segments.push({ placeholder, raw: match });
    return placeholder;
  });
  return { masked, segments };
}

function restoreProtectedSegments(sql: string, segments: ProtectedSegment[]): string {
  let out = sql;
  for (const seg of segments) {
    out = out.replace(seg.placeholder, () => seg.raw);
  }
  return out;
}

const SQL_KEYWORDS_TO_UPPER = [
  'select',
  'distinct',
  'from',
  'where',
  'inner',
  'left',
  'right',
  'full',
  'outer',
  'cross',
  'join',
  'on',
  'group',
  'by',
  'having',
  'order',
  'asc',
  'desc',
  'limit',
  'offset',
  'fetch',
  'first',
  'next',
  'rows',
  'only',
  'top',
  'union',
  'all',
  'with',
  'as',
  'and',
  'or',
  'not',
  'in',
  'exists',
  'between',
  'like',
  'ilike',
  'is',
  'null',
  'case',
  'when',
  'then',
  'else',
  'end',
  'insert',
  'into',
  'values',
  'update',
  'set',
  'delete',
  'create',
  'alter',
  'drop',
  'table',
  'index',
  'view',
  'count',
  'sum',
  'avg',
  'min',
  'max',
  'coalesce',
];

const KEYWORD_REGEX = new RegExp(`\\b(${SQL_KEYWORDS_TO_UPPER.join('|')})\\b`, 'gi');

function uppercaseSqlKeywords(maskedSql: string): string {
  return maskedSql.replace(KEYWORD_REGEX, (kw) => kw.toUpperCase());
}

function formatSqlClauses(maskedSql: string): string {
  let formatted = maskedSql.replace(/[ \t]+/g, ' ').replace(/\n{3,}/g, '\n\n').trim();
  const clausePatterns: Array<[RegExp, string]> = [
    [/\s+(FROM)\b/g, '\n$1'],
    [/\s+((?:LEFT|RIGHT|INNER|FULL|CROSS)(?:\s+OUTER)?\s+JOIN)\b/g, '\n$1'],
    [/\s+(JOIN)\b/g, '\n$1'],
    [/\s+(WHERE)\b/g, '\n$1'],
    [/\s+(GROUP\s+BY)\b/g, '\n$1'],
    [/\s+(HAVING)\b/g, '\n$1'],
    [/\s+(ORDER\s+BY)\b/g, '\n$1'],
    [/\s+(LIMIT)\b/g, '\n$1'],
    [/\s+(OFFSET)\b/g, '\n$1'],
    [/\s+(FETCH\s+FIRST)\b/g, '\n$1'],
    [/\s+(UNION(?:\s+ALL)?)\b/g, '\n$1\n'],
  ];

  for (const [re, replacement] of clausePatterns) {
    formatted = formatted.replace(re, replacement);
  }

  // Clean accidental duplicate line breaks introduced around JOIN keywords
  formatted = formatted.replace(
    /\n((?:LEFT|RIGHT|INNER|FULL|CROSS)(?:\s+OUTER)?)\n(JOIN)\b/g,
    '\n$1 $2',
  );

  return formatted
    .split('\n')
    .map((line) => line.trimEnd())
    .join('\n')
    .trim();
}

function extractRequestedLimit(instruction: string): number {
  const explicitMatch =
    /(?:limit|top|前|限制|返回|条数|rows?)\s*[=:]?\s*(\d{1,6})/i.exec(instruction) ??
    /(\d{1,6})\s*(?:条|行|rows?)/i.exec(instruction);
  if (explicitMatch) {
    const parsed = Number.parseInt(explicitMatch[1], 10);
    if (Number.isFinite(parsed) && parsed > 0) {
      return Math.min(100_000, parsed);
    }
  }
  return 100;
}

function applyDialectLimit(maskedSql: string, limitCount: number, dialect?: string): string {
  const hasSemicolon = /;\s*$/.test(maskedSql);
  const body = maskedSql.replace(/;\s*$/, '').trimEnd();
  const d = (dialect || 'mysql').toLowerCase();

  let updated = body;
  if (d.includes('sqlserver') || d.includes('mssql')) {
    updated = body.replace(/^(\s*SELECT\s+(?:DISTINCT\s+)?)/i, `$1TOP ${limitCount} `);
  } else if (d.includes('oracle') || d === 'dm' || d.includes('dameng')) {
    updated = `${body}\nFETCH FIRST ${limitCount} ROWS ONLY`;
  } else {
    updated = `${body}\nLIMIT ${limitCount}`;
  }

  return hasSemicolon ? `${updated};` : updated;
}

/**
 * Deterministic local SQL rewrite engine used as an immediate fallback
 * when remote AI providers are unconfigured or unreachable.
 */
export function buildLocalHeuristicSqlRewrite(
  sql: string,
  instruction: string,
  dialect?: string,
): { rewrittenSql: string; rationale: string } {
  const trimmedSql = (sql || '').replace(/\r\n/g, '\n').trim();
  const inst = (instruction || '').trim();
  const lowerInst = inst.toLowerCase();

  if (!trimmedSql) {
    const limitVal = extractRequestedLimit(inst);
    const tableHintMatch = /(?:表|from|table)\s*[`"'[]?([a-zA-Z_][a-zA-Z0-9_]*)[`"'\]]?/i.exec(inst);
    const tableName = tableHintMatch?.[1] || 'target_table';
    const generated = applyDialectLimit(
      `SELECT id, created_at\nFROM ${tableName}\nORDER BY id DESC;`,
      limitVal,
      dialect,
    );
    return {
      rewrittenSql: generated,
      rationale: `基于指令在本地生成了 ${tableName} 的安全查询模板（含排序与 ${limitVal} 行保护）。`,
    };
  }

  const wantFormat = /格式|美化|大写|排版|format|upper|pretty|indent/i.test(lowerInst);
  const wantLimit = /limit|分页|保护|限制|top|条数|前\s*\d+|pagination/i.test(lowerInst);
  const wantFix = /修复|报错|语法|错误|空值|null|join|fix|error|bug/i.test(lowerInst);
  const wantOptimize = /优化|性能|索引|慢查询|select\s*\*|回表|optimi[sz]e|perf|scan/i.test(lowerInst);
  const wantOrder = /排序|order\s*by|倒序|升序|最新|sort/i.test(lowerInst);
  const generalRewrite = !wantFormat && !wantLimit && !wantFix && !wantOptimize && !wantOrder;

  const { masked, segments } = protectQuotedAndComments(trimmedSql);
  let next = masked;
  const reasons: string[] = [];

  // 1. Fix SQL NULL comparison anti-patterns (`= NULL`, `!= NULL`, `<> NULL`)
  if (/(?:!=|<>)\s*null\b/i.test(next)) {
    next = next.replace(/(?:!=|<>)\s*null\b/gi, 'IS NOT NULL');
    reasons.push('将 `!= NULL` / `<> NULL` 修正为标准 `IS NOT NULL`');
  }
  if (/(?<![!<>])=\s*null\b/i.test(next)) {
    next = next.replace(/(?<![!<>])=\s*null\b/gi, 'IS NULL');
    reasons.push('将 `= NULL` 修正为标准 `IS NULL`');
  }

  // 2. Fix accidental trailing comma right before SQL clause keywords
  if (/,\s+(?=(?:from|where|group\s+by|order\s+by|limit)\b)/i.test(next)) {
    next = next.replace(/,\s+(?=(?:from|where|group\s+by|order\s+by|limit)\b)/gi, ' ');
    reasons.push('移除了子句前的多余逗号语法错误');
  }

  // 3. Remove redundant `WHERE 1 = 1 AND` predicates
  if (/\bwhere\s+1\s*=\s*1\s+and\b/i.test(next)) {
    next = next.replace(/\bwhere\s+1\s*=\s*1\s+and\b/gi, 'WHERE');
    reasons.push('精简了冗余恒真条件 `WHERE 1=1 AND`');
  } else if (/\bwhere\s+1\s*=\s*1\s*(?=(?:order\s+by|group\s+by|limit|;|$))/i.test(next)) {
    next = next.replace(/\bwhere\s+1\s*=\s*1\s*/gi, '');
    reasons.push('移除了无过滤意义的 `WHERE 1=1`');
  }

  // 4. Convert simple implicit comma-join to explicit `INNER JOIN ... ON ...`
  const commaJoinRegex =
    /\bfrom\s+([a-zA-Z0-9_$.]+(?:\s+(?:as\s+)?[a-zA-Z0-9_]+)?)\s*,\s*([a-zA-Z0-9_$.]+(?:\s+(?:as\s+)?[a-zA-Z0-9_]+)?)\s+where\s+([a-zA-Z0-9_]+\.[a-zA-Z0-9_]+\s*=\s*[a-zA-Z0-9_]+\.[a-zA-Z0-9_]+)(\s+and\b)?/i;
  if ((wantFix || wantOptimize || generalRewrite) && commaJoinRegex.test(next)) {
    next = next.replace(
      commaJoinRegex,
      (_full, leftTbl: string, rightTbl: string, joinCond: string, trailingAnd?: string) => {
        const tail = trailingAnd ? '\nWHERE' : '';
        return `FROM ${leftTbl.trim()}\nINNER JOIN ${rightTbl.trim()} ON ${joinCond.trim()}${tail}`;
      },
    );
    reasons.push('将隐式逗号连接改写为显式 `INNER JOIN ... ON` 结构');
  }

  // 5. Balance simple unmatched open parentheses when fixing syntax
  if (wantFix || generalRewrite) {
    const openParens = (next.match(/\(/g) ?? []).length;
    const closeParens = (next.match(/\)/g) ?? []).length;
    if (openParens > closeParens && openParens - closeParens <= 2) {
      const missing = ')'.repeat(openParens - closeParens);
      if (/;\s*$/.test(next)) {
        next = next.replace(/;\s*$/, `${missing};`);
      } else {
        next = `${next}${missing}`;
      }
      reasons.push(`补齐了缺失的 ${openParens - closeParens} 个右括号`);
    }
  }

  // 6. Uppercase SQL keywords & format major clauses onto readable lines
  if (wantFormat || wantOptimize || wantFix || wantLimit || wantOrder || generalRewrite) {
    const uppercased = uppercaseSqlKeywords(next);
    if (uppercased !== next) {
      next = uppercased;
      reasons.push('统一了 SQL 核心关键字为大写风格');
    }
    const formatted = formatSqlClauses(next);
    if (formatted !== next) {
      next = formatted;
      reasons.push('按标准子句缩进与换行排版');
    }
  }

  // 7. Highlight `SELECT *` projection optimization hint (keeps SQL directly runnable)
  const isSelectStmt = /^\s*(?:WITH\b[\s\S]*?\bSELECT|SELECT)\b/i.test(next);
  if (isSelectStmt && (wantOptimize || generalRewrite) && /\bSELECT\s+(?:DISTINCT\s+)?\*/i.test(next)) {
    if (!trimmedSql.includes('显式指定所需字段')) {
      next = next.replace(
        /\b(SELECT\s+(?:DISTINCT\s+)?)\*/i,
        '$1/* 建议显式指定所需字段以减少回表与传输开销 */ *',
      );
      reasons.push('标注了 `SELECT *` 列裁剪优化提示（保持语句可直接执行）');
    }
  }

  // 8. Add ORDER BY when requested and missing
  if (isSelectStmt && wantOrder && !/\bORDER\s+BY\b/i.test(next)) {
    const orderCol = /\bid\b/i.test(next) ? 'id' : '1';
    const hasSemi = /;\s*$/.test(next);
    const body = next.replace(/;\s*$/, '').trimEnd();
    if (/\bLIMIT\b/i.test(body)) {
      next = body.replace(/\n?(LIMIT\b)/i, `\nORDER BY ${orderCol} DESC\n$1`);
    } else {
      next = `${body}\nORDER BY ${orderCol} DESC`;
    }
    if (hasSemi) next = `${next};`;
    reasons.push(`补充了 \`ORDER BY ${orderCol} DESC\` 排序子句`);
  }

  // 9. Add dialect-safe LIMIT / TOP / FETCH FIRST protection on unbounded SELECT statements
  const hasRowBound =
    /\bLIMIT\s+\d+/i.test(next) ||
    /\bFETCH\s+(?:FIRST|NEXT)\s+\d+/i.test(next) ||
    /\bSELECT\s+(?:DISTINCT\s+)?TOP\s+\d+/i.test(next) ||
    /\bROWNUM\s*<=?\s*\d+/i.test(next);
  const isAggregateOnly =
    /\bSELECT\s+(?:COUNT|SUM|AVG|MIN|MAX)\s*\(/i.test(next) && !/\bGROUP\s+BY\b/i.test(next);

  if (isSelectStmt && !hasRowBound && (wantLimit || ((wantOptimize || generalRewrite) && !isAggregateOnly))) {
    const limitVal = extractRequestedLimit(inst);
    next = applyDialectLimit(next, limitVal, dialect);
    reasons.push(`补充了结果行数保护（最多返回 ${limitVal} 行）`);
  }

  const rewrittenSql = restoreProtectedSegments(next, segments);
  const rationale =
    reasons.length > 0
      ? `本地规则改写：${reasons.join('；')}。`
      : '本地规则已完成扫描，当前 SQL 结构已较为规范，无需额外改动。';

  return { rewrittenSql, rationale };
}
