import type { ConnectionProfile, EnvLevel } from '../api/ipc';

export function isNonProdEnv(env?: string | null): boolean {
  const norm = (env ?? '').trim().toUpperCase();
  return norm === 'DEV' || norm === 'SIT' || norm === 'UAT' || norm === 'TEST' || norm === 'LOCAL';
}

export function getEnvPillClass(env?: string | null): 'pill-prod' | 'pill-test' | 'pill-dev' | 'pill-neutral' {
  const norm = (env ?? '').trim().toUpperCase();
  if (norm === 'PROD') return 'pill-prod';
  if (norm === 'TEST' || norm === 'SIT' || norm === 'UAT') return 'pill-test';
  if (norm === 'DEV' || norm === 'LOCAL') return 'pill-dev';
  return 'pill-neutral';
}

export function getEnvDisplayLabel(env?: string | null): string {
  const norm = (env ?? '').trim().toUpperCase();
  switch (norm) {
    case 'PROD':
      return 'PROD 生产';
    case 'SIT':
      return 'SIT 集成测试';
    case 'UAT':
      return 'UAT 用户验收';
    case 'TEST':
      return 'TEST 测试';
    case 'DEV':
      return 'DEV 开发';
    case 'LOCAL':
      return 'LOCAL 本机';
    default:
      return norm || 'UNKNOWN';
  }
}

export interface SmartSqlSummary {
  ticketType: 'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE';
  opLabel: string;
  tables: string[];
  statementCount: number;
  isWrite: boolean;
  suggestedRollbackSql: string;
}

function stripSqlComments(sql: string): string {
  return sql
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/--[^\r\n]*/g, ' ')
    .replace(/#[^\r\n]*/g, ' ');
}

function cleanIdent(raw: string): string {
  return raw.replace(/^[`"\[]|[`"\]]$/g, '').trim();
}

export function analyzeSqlForTicketDefaults(rawSql: string): SmartSqlSummary {
  const cleaned = stripSqlComments(rawSql || '');
  const stmts = cleaned
    .split(';')
    .map((s) => s.trim())
    .filter(Boolean);

  let hasDdl = false;
  let hasDml = false;
  const opCounts = new Map<string, number>();
  const tables: string[] = [];
  const rollbackHints: string[] = [];

  const pushTable = (t?: string) => {
    if (!t) return;
    const norm = cleanIdent(t.split('.').pop() || t);
    if (norm && !tables.includes(norm)) {
      tables.push(norm);
    }
  };

  for (const stmt of stmts) {
    const upper = stmt.toUpperCase();
    const firstWord = upper.match(/^([A-Z]+)/)?.[1] || '';

    if (['CREATE', 'ALTER', 'DROP', 'TRUNCATE', 'RENAME'].includes(firstWord)) {
      hasDdl = true;
      opCounts.set(firstWord, (opCounts.get(firstWord) ?? 0) + 1);
    } else if (['INSERT', 'UPDATE', 'DELETE', 'REPLACE', 'MERGE'].includes(firstWord)) {
      hasDml = true;
      opCounts.set(firstWord, (opCounts.get(firstWord) ?? 0) + 1);
    }

    const tblMatch =
      stmt.match(/\bUPDATE\s+(?:LOW_PRIORITY\s+)?(?:IGNORE\s+)?([`"\w.\[\]]+)/i) ||
      stmt.match(/\bINSERT\s+(?:IGNORE\s+)?INTO\s+([`"\w.\[\]]+)/i) ||
      stmt.match(/\bREPLACE\s+INTO\s+([`"\w.\[\]]+)/i) ||
      stmt.match(/\bDELETE\s+FROM\s+([`"\w.\[\]]+)/i) ||
      stmt.match(/\bALTER\s+TABLE\s+([`"\w.\[\]]+)/i) ||
      stmt.match(/\bCREATE\s+(?:TEMPORARY\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"\w.\[\]]+)/i) ||
      stmt.match(/\bDROP\s+TABLE\s+(?:IF\s+EXISTS\s+)?([`"\w.\[\]]+)/i) ||
      stmt.match(/\bTRUNCATE\s+(?:TABLE\s+)?([`"\w.\[\]]+)/i);
    if (tblMatch?.[1]) {
      pushTable(tblMatch[1]);
    }

    // Helpful starter rollback suggestions for common DDL statements
    const createTbl = stmt.match(
      /^CREATE\s+(?:TEMPORARY\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"\w.\[\]]+)/i,
    );
    if (createTbl?.[1]) {
      rollbackHints.push(`DROP TABLE IF EXISTS ${createTbl[1]};`);
    }
    const addCol = stmt.match(
      /^ALTER\s+TABLE\s+([`"\w.\[\]]+)\s+ADD\s+(?:COLUMN\s+)?([`"\w\[\]]+)\s+/i,
    );
    if (addCol?.[1] && addCol?.[2]) {
      const colWord = cleanIdent(addCol[2]).toUpperCase();
      if (!['INDEX', 'KEY', 'UNIQUE', 'PRIMARY', 'CONSTRAINT', 'FOREIGN', 'FULLTEXT'].includes(colWord)) {
        rollbackHints.push(`ALTER TABLE ${addCol[1]} DROP COLUMN ${addCol[2]};`);
      }
    }
  }

  const ticketType: SmartSqlSummary['ticketType'] = hasDdl
    ? 'DDL_CHANGE'
    : hasDml
      ? 'DML_CHANGE'
      : 'SQL_AUDIT';

  let opLabel = 'SQL 变更';
  if (hasDdl && hasDml) {
    opLabel = 'DDL+DML 变更';
  } else if (opCounts.size === 1) {
    const only = Array.from(opCounts.keys())[0];
    const map: Record<string, string> = {
      UPDATE: '更新',
      INSERT: '新增',
      DELETE: '删除',
      REPLACE: '替换',
      ALTER: '变更表结构',
      CREATE: '新建对象',
      DROP: '删除对象',
      TRUNCATE: '清空表',
    };
    opLabel = map[only] || only;
  } else if (hasDdl) {
    opLabel = 'DDL 结构变更';
  } else if (hasDml) {
    opLabel = 'DML 数据变更';
  }

  return {
    ticketType,
    opLabel,
    tables: tables.slice(0, 5),
    statementCount: Math.max(1, stmts.length),
    isWrite: hasDdl || hasDml,
    suggestedRollbackSql: rollbackHints.join('\n'),
  };
}

export interface SmartTicketDefaults {
  ticketType: 'SQL_AUDIT' | 'DML_CHANGE' | 'DDL_CHANGE';
  reason: string;
  rollbackSqlText: string;
  tables: string[];
  statementCount: number;
  isWrite: boolean;
}

export function buildSmartTicketDefaults(opts: {
  sql: string;
  profile?: ConnectionProfile | null;
  env?: EnvLevel | string | null;
  dbName?: string | null;
  tabTitle?: string | null;
  reasonTemplate?: string | null;
}): SmartTicketDefaults {
  const summary = analyzeSqlForTicketDefaults(opts.sql);
  const envStr = String(opts.env || opts.profile?.env || 'DEV').toUpperCase();
  const dbStr = (opts.dbName || '').trim();
  const tableLabel =
    summary.tables.length === 0
      ? dbStr || '目标库'
      : summary.tables.length <= 2
        ? summary.tables.join(', ')
        : `${summary.tables.slice(0, 2).join(', ')} 等 ${summary.tables.length} 张表`;

  const template =
    (opts.reasonTemplate || '').trim() || '[{env}][{op}] 变更 {tables}（{count} 条语句）';

  let reason = template
    .replace(/\{env\}/gi, envStr)
    .replace(/\{op\}/gi, summary.opLabel)
    .replace(/\{type\}/gi, summary.ticketType)
    .replace(/\{tables\}/gi, tableLabel)
    .replace(/\{db\}/gi, dbStr || 'default')
    .replace(/\{count\}/gi, String(summary.statementCount))
    .replace(/\{profile\}/gi, opts.profile?.name || '');

  const cleanTab = (opts.tabTitle || '').trim();
  if (cleanTab && !cleanTab.startsWith('控制台') && !reason.includes(cleanTab)) {
    reason = `${reason} · ${cleanTab}`;
  }

  return {
    ticketType: summary.ticketType,
    reason: reason.slice(0, 200),
    rollbackSqlText: summary.suggestedRollbackSql,
    tables: summary.tables,
    statementCount: summary.statementCount,
    isWrite: summary.isWrite,
  };
}
