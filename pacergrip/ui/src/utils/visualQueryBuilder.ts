/**
 * Visual Drag-and-Drop Query Builder — Pure TypeScript Model, Join Suggester,
 * Cross-Dialect SQL Generator & Bidirectional SELECT Parser.
 *
 * Zero runtime imports so it runs directly under both Vite and Node native test runner.
 */

export type VisualJoinType = 'INNER' | 'LEFT' | 'RIGHT' | 'FULL';

export type VisualAggregateFn = '' | 'COUNT' | 'SUM' | 'AVG' | 'MIN' | 'MAX';

export type VisualWhereOp =
  | '='
  | '!='
  | '>'
  | '>='
  | '<'
  | '<='
  | 'LIKE'
  | 'NOT LIKE'
  | 'IN'
  | 'NOT IN'
  | 'IS NULL'
  | 'IS NOT NULL'
  | 'BETWEEN';

export type VisualHavingOp = '=' | '!=' | '>' | '>=' | '<' | '<=';

export interface VisualQueryColumn {
  name: string;
  dataType?: string;
  nullable?: boolean;
  isPrimaryKey?: boolean;
  comment?: string | null;
}

export interface VisualQueryTable {
  id: string;
  name: string;
  alias: string;
  x: number;
  y: number;
  columns: VisualQueryColumn[];
}

export interface VisualQueryJoin {
  id: string;
  leftTableId: string;
  leftCol: string;
  rightTableId: string;
  rightCol: string;
  joinType: VisualJoinType;
}

export interface VisualQueryProjection {
  tableId: string;
  col: string;
  aggregate?: VisualAggregateFn;
  alias?: string;
}

export interface VisualQueryCondition {
  id: string;
  combinator: 'AND' | 'OR';
  tableId: string;
  col: string;
  op: VisualWhereOp;
  value: string;
}

export interface VisualQueryGroupBy {
  tableId: string;
  col: string;
}

export interface VisualQueryHaving {
  id: string;
  combinator: 'AND' | 'OR';
  aggregate: Exclude<VisualAggregateFn, ''>;
  tableId: string;
  col: string;
  op: VisualHavingOp;
  value: string;
}

export interface VisualQueryOrderBy {
  id: string;
  tableId: string;
  col: string;
  aggregate?: VisualAggregateFn;
  direction: 'ASC' | 'DESC';
}

export interface VisualQueryModel {
  tables: VisualQueryTable[];
  joins: VisualQueryJoin[];
  projections: VisualQueryProjection[];
  whereConditions: VisualQueryCondition[];
  groupBy: VisualQueryGroupBy[];
  having: VisualQueryHaving[];
  orderBy: VisualQueryOrderBy[];
  limit: number | null;
  distinct: boolean;
}

export interface VisualFkMetaLike {
  name?: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
}

export interface VirtualFkRuleEntry {
  id?: string;
  sourceTablePattern: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  enabled?: boolean;
  note?: string;
}

export interface SuggestedVisualJoin {
  leftTableId: string;
  leftTableName: string;
  leftCol: string;
  rightTableId: string;
  rightTableName: string;
  rightCol: string;
  joinType: VisualJoinType;
  origin: 'physical_fk' | 'virtual_fk' | 'convention';
  reason: string;
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem?(key: string, value: string): void;
}

export interface ParseVisualSqlResult {
  model: VisualQueryModel;
  warnings: string[];
}

export const VIRTUAL_FK_STORAGE_KEY = 'pacer.virtualFks.v1';

const RESERVED_ALIASES = new Set([
  'as',
  'at',
  'by',
  'do',
  'go',
  'if',
  'in',
  'is',
  'no',
  'of',
  'on',
  'or',
  'to',
  'all',
  'and',
  'any',
  'asc',
  'end',
  'for',
  'not',
  'set',
  'top',
  'from',
  'join',
  'left',
  'full',
  'desc',
  'into',
  'null',
  'true',
  'case',
  'when',
  'then',
  'else',
]);

export function createEmptyVisualQueryModel(): VisualQueryModel {
  return {
    tables: [],
    joins: [],
    projections: [],
    whereConditions: [],
    groupBy: [],
    having: [],
    orderBy: [],
    limit: 100,
    distinct: false,
  };
}

export function quoteVisualIdent(ident: string, engineKey = 'mysql'): string {
  const trimmed = ident.trim();
  if (!trimmed || trimmed === '*') return trimmed;
  const eng = (engineKey || 'mysql').toLowerCase();
  if (eng.includes('sqlserver') || eng.includes('mssql')) {
    return `[${trimmed.replace(/\]/g, ']]')}]`;
  }
  if (
    eng.includes('postgres') ||
    eng === 'pg' ||
    eng.includes('kingbase') ||
    eng.includes('gauss') ||
    eng.includes('oracle') ||
    eng.includes('dameng') ||
    eng === 'dm'
  ) {
    return `"${trimmed.replace(/"/g, '""')}"`;
  }
  return `\`${trimmed.replace(/`/g, '``')}\``;
}

export function stripIdentQuotes(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2) {
    if ((s.startsWith('`') && s.endsWith('`')) || (s.startsWith('"') && s.endsWith('"'))) {
      return s.slice(1, -1).replace(/``/g, '`').replace(/""/g, '"');
    }
    if (s.startsWith('[') && s.endsWith(']')) {
      return s.slice(1, -1).replace(/\]\]/g, ']');
    }
  }
  return s;
}

export function allocateTableAlias(
  tableName: string,
  existingTables: Array<{ alias: string }>,
): string {
  const used = new Set(existingTables.map((t) => t.alias.toLowerCase()));
  const clean = stripIdentQuotes(tableName).replace(/[^A-Za-z0-9_]/g, '');
  const parts = clean.split('_').filter(Boolean);
  let base =
    parts.length > 1
      ? parts
          .map((p) => p[0] ?? '')
          .join('')
          .toLowerCase()
          .slice(0, 4)
      : (parts[0]?.[0] ?? 't').toLowerCase();

  if (!base || /^\d/.test(base) || RESERVED_ALIASES.has(base)) {
    base = `t${base && !/^\d/.test(base) ? base[0] : ''}`;
  }
  if (!used.has(base)) return base;
  let seq = 2;
  while (used.has(`${base}${seq}`)) seq += 1;
  return `${base}${seq}`;
}

function resolveStorage(explicit?: StorageLike | null): StorageLike | null {
  if (explicit !== undefined) return explicit;
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch {
    // Ignore restricted storage environments
  }
  return null;
}

export function loadVirtualFkRulesForQueryBuilder(
  storage?: StorageLike | null,
): VirtualFkRuleEntry[] {
  const store = resolveStorage(storage);
  if (!store) return [];
  try {
    const raw = store.getItem(VIRTUAL_FK_STORAGE_KEY);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    const list = Array.isArray(parsed)
      ? parsed
      : parsed && typeof parsed === 'object' && Array.isArray((parsed as { rules?: unknown[] }).rules)
        ? (parsed as { rules: unknown[] }).rules
        : [];
    const out: VirtualFkRuleEntry[] = [];
    for (const item of list) {
      if (!item || typeof item !== 'object') continue;
      const obj = item as Partial<VirtualFkRuleEntry>;
      if (obj.enabled === false) continue;
      if (!obj.sourceColumn || !obj.targetTable || !obj.targetColumn) continue;
      out.push({
        id: typeof obj.id === 'string' ? obj.id : undefined,
        sourceTablePattern:
          typeof obj.sourceTablePattern === 'string' && obj.sourceTablePattern.trim()
            ? obj.sourceTablePattern.trim()
            : '*',
        sourceColumn: obj.sourceColumn.trim(),
        targetTable: obj.targetTable.trim(),
        targetColumn: obj.targetColumn.trim(),
        enabled: true,
        note: typeof obj.note === 'string' ? obj.note : undefined,
      });
    }
    return out;
  } catch {
    return [];
  }
}

function matchesTablePattern(tableName: string, pattern: string): boolean {
  const pat = pattern.trim().toLowerCase();
  const tbl = tableName.trim().toLowerCase();
  if (!pat || pat === '*') return true;
  if (!pat.includes('*')) return pat === tbl;
  const escaped = pat.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
  return new RegExp(`^${escaped}$`, 'i').test(tbl);
}

export function singularizeTableName(name: string): string {
  const low = stripIdentQuotes(name).toLowerCase();
  if (low.endsWith('ies') && low.length > 4) {
    return `${low.slice(0, -3)}y`;
  }
  if (/(ses|xes|zes|ches|shes)$/.test(low) && low.length > 4) {
    return low.slice(0, -2);
  }
  if (low.endsWith('s') && !low.endsWith('ss') && !low.endsWith('us') && low.length > 2) {
    return low.slice(0, -1);
  }
  return low;
}

function findColumnCaseInsensitive(
  table: VisualQueryTable,
  colName: string,
): VisualQueryColumn | undefined {
  const target = colName.toLowerCase();
  return table.columns.find((c) => c.name.toLowerCase() === target);
}

function lookupForeignKeysForTable(
  tableName: string,
  foreignKeysByKey?: Record<string, VisualFkMetaLike[]>,
  keyPrefix?: string,
): VisualFkMetaLike[] {
  if (!foreignKeysByKey) return [];
  const candidates: string[] = [];
  if (keyPrefix) {
    candidates.push(`${keyPrefix}:${tableName}`);
  }
  candidates.push(tableName);

  for (const k of candidates) {
    if (foreignKeysByKey[k]?.length) return foreignKeysByKey[k];
  }

  const lowerSuffix = `:${tableName.toLowerCase()}`;
  const lowerExact = tableName.toLowerCase();
  for (const [key, list] of Object.entries(foreignKeysByKey)) {
    if (!list || list.length === 0) continue;
    const lk = key.toLowerCase();
    if (keyPrefix && !lk.startsWith(`${keyPrefix.toLowerCase()}:`)) {
      continue;
    }
    if (lk === lowerExact || lk.endsWith(lowerSuffix)) {
      return list;
    }
  }
  return [];
}

function makeJoinPairSignature(
  aTableId: string,
  aCol: string,
  bTableId: string,
  bCol: string,
): string {
  const p1 = `${aTableId}.${aCol.toLowerCase()}`;
  const p2 = `${bTableId}.${bCol.toLowerCase()}`;
  return p1 < p2 ? `${p1}=${p2}` : `${p2}=${p1}`;
}

/**
 * Automatically suggests JOIN edges between tables currently placed on the canvas,
 * ranked by priority:
 * 1. Physical Foreign Keys (`foreignKeysByKey`)
 * 2. Virtual Foreign Keys (`pacer.virtualFks.v1` or passed explicitly)
 * 3. `<singular>_id` / `<tableName>_id` naming convention
 */
export function suggestJoinsForTables(
  tables: VisualQueryTable[],
  options: {
    foreignKeysByKey?: Record<string, VisualFkMetaLike[]>;
    keyPrefix?: string;
    virtualFks?: VirtualFkRuleEntry[];
    existingJoins?: VisualQueryJoin[];
    storage?: StorageLike | null;
  } = {},
): SuggestedVisualJoin[] {
  if (tables.length < 2) return [];

  const existingSigs = new Set<string>();
  const existingTablePairs = new Set<string>();
  for (const j of options.existingJoins ?? []) {
    existingSigs.add(makeJoinPairSignature(j.leftTableId, j.leftCol, j.rightTableId, j.rightCol));
    const pair = j.leftTableId < j.rightTableId
      ? `${j.leftTableId}|${j.rightTableId}`
      : `${j.rightTableId}|${j.leftTableId}`;
    existingTablePairs.add(pair);
  }

  const virtualRules =
    options.virtualFks !== undefined
      ? options.virtualFks.filter((r) => r.enabled !== false)
      : loadVirtualFkRulesForQueryBuilder(options.storage);

  const suggestions: SuggestedVisualJoin[] = [];
  const seenSigs = new Set<string>();

  const pushSuggestion = (item: SuggestedVisualJoin) => {
    if (item.leftTableId === item.rightTableId) return;
    const sig = makeJoinPairSignature(
      item.leftTableId,
      item.leftCol,
      item.rightTableId,
      item.rightCol,
    );
    if (existingSigs.has(sig) || seenSigs.has(sig)) return;
    seenSigs.add(sig);
    suggestions.push(item);
  };

  // Priority 1: Physical foreign keys
  for (const leftTbl of tables) {
    const fks = lookupForeignKeysForTable(
      leftTbl.name,
      options.foreignKeysByKey,
      options.keyPrefix,
    );
    for (const fk of fks) {
      const refLower = stripIdentQuotes(fk.referencedTable).toLowerCase();
      for (const rightTbl of tables) {
        if (rightTbl.id === leftTbl.id) continue;
        if (stripIdentQuotes(rightTbl.name).toLowerCase() !== refLower) continue;
        const leftCol = findColumnCaseInsensitive(leftTbl, fk.columnName)?.name ?? fk.columnName;
        const rightCol =
          findColumnCaseInsensitive(rightTbl, fk.referencedColumn)?.name ?? fk.referencedColumn;
        pushSuggestion({
          leftTableId: leftTbl.id,
          leftTableName: leftTbl.name,
          leftCol,
          rightTableId: rightTbl.id,
          rightTableName: rightTbl.name,
          rightCol,
          joinType: 'INNER',
          origin: 'physical_fk',
          reason: `物理外键 ${fk.name || `${leftTbl.name}.${leftCol} -> ${rightTbl.name}.${rightCol}`}`,
        });
      }
    }
  }

  // Priority 2: Virtual foreign keys from pacer.virtualFks.v1
  for (const rule of virtualRules) {
    const targetLower = stripIdentQuotes(rule.targetTable).toLowerCase();
    for (const srcTbl of tables) {
      if (!matchesTablePattern(srcTbl.name, rule.sourceTablePattern)) continue;
      const srcCol = findColumnCaseInsensitive(srcTbl, rule.sourceColumn);
      if (!srcCol) continue;
      for (const tgtTbl of tables) {
        if (tgtTbl.id === srcTbl.id) continue;
        if (stripIdentQuotes(tgtTbl.name).toLowerCase() !== targetLower) continue;
        const tgtCol = findColumnCaseInsensitive(tgtTbl, rule.targetColumn);
        if (!tgtCol && tgtTbl.columns.length > 0) continue;
        pushSuggestion({
          leftTableId: srcTbl.id,
          leftTableName: srcTbl.name,
          leftCol: srcCol.name,
          rightTableId: tgtTbl.id,
          rightTableName: tgtTbl.name,
          rightCol: tgtCol?.name ?? rule.targetColumn,
          joinType: 'LEFT',
          origin: 'virtual_fk',
          reason: rule.note
            ? `虚拟外键：${rule.note}`
            : `虚拟外键规则 ${rule.sourceTablePattern}.${rule.sourceColumn} -> ${rule.targetTable}.${rule.targetColumn}`,
        });
      }
    }
  }

  // Priority 3: <singular>_id / <table>_id naming convention
  for (const childTbl of tables) {
    for (const col of childTbl.columns) {
      const colLow = col.name.toLowerCase();
      if (!colLow.endsWith('_id') || colLow === 'id') continue;
      const stem = colLow.slice(0, -3);
      if (!stem) continue;

      for (const parentTbl of tables) {
        if (parentTbl.id === childTbl.id) continue;
        const pairKey =
          childTbl.id < parentTbl.id
            ? `${childTbl.id}|${parentTbl.id}`
            : `${parentTbl.id}|${childTbl.id}`;
        if (existingTablePairs.has(pairKey)) continue;

        const parentLow = stripIdentQuotes(parentTbl.name).toLowerCase();
        const parentSingular = singularizeTableName(parentLow);
        const parentUnprefixed = parentLow.replace(/^(?:t|tb|tbl|sys|biz)_/, '');
        const parentUnprefixedSing = singularizeTableName(parentUnprefixed);

        const stemMatched =
          stem === parentSingular ||
          stem === parentLow ||
          stem === parentUnprefixedSing ||
          stem === parentUnprefixed;
        if (!stemMatched) continue;

        const targetCol =
          findColumnCaseInsensitive(parentTbl, 'id') ??
          findColumnCaseInsensitive(parentTbl, col.name) ??
          parentTbl.columns.find((c) => c.isPrimaryKey);
        if (!targetCol) continue;

        pushSuggestion({
          leftTableId: childTbl.id,
          leftTableName: childTbl.name,
          leftCol: col.name,
          rightTableId: parentTbl.id,
          rightTableName: parentTbl.name,
          rightCol: targetCol.name,
          joinType: 'LEFT',
          origin: 'convention',
          reason: `字段命名推导 ${childTbl.name}.${col.name} -> ${parentTbl.name}.${targetCol.name}`,
        });
      }
    }
  }

  return suggestions;
}

const PURE_NUM_RE = /^[+-]?(?:\d+\.?\d*|\.\d+)$/;
const PARAM_TOKEN_RE = /^(?::[A-Za-z_][A-Za-z0-9_]*|\{\{\s*[A-Za-z0-9_.-]+\s*\}\}|#\{[^}]+\}|\$\{[^}]+\}|\?)$/;

function formatConditionValue(raw: string): string {
  const s = raw.trim();
  if (!s) return "''";
  if (PARAM_TOKEN_RE.test(s)) return s;
  if (PURE_NUM_RE.test(s)) return s;
  if (/^(?:true|false|null)$/i.test(s)) return s.toUpperCase();
  if (
    (s.startsWith("'") && s.endsWith("'") && s.length >= 2) ||
    (s.startsWith('"') && s.endsWith('"') && s.length >= 2)
  ) {
    return s;
  }
  return `'${s.replace(/'/g, "''")}'`;
}

function formatWhereExpression(
  colRef: string,
  op: VisualWhereOp,
  value: string,
): string {
  if (op === 'IS NULL' || op === 'IS NOT NULL') {
    return `${colRef} ${op}`;
  }
  if (op === 'IN' || op === 'NOT IN') {
    const trimmed = value.trim();
    if (trimmed.startsWith('(') && trimmed.endsWith(')')) {
      return `${colRef} ${op} ${trimmed}`;
    }
    const items = trimmed
      .split(/[,，]/)
      .map((item) => item.trim())
      .filter(Boolean);
    if (items.length === 0) return `${colRef} ${op} ('')`;
    return `${colRef} ${op} (${items.map(formatConditionValue).join(', ')})`;
  }
  if (op === 'BETWEEN') {
    const parts = value
      .split(/\s+AND\s+|[,，]/i)
      .map((p) => p.trim())
      .filter(Boolean);
    const low = formatConditionValue(parts[0] ?? '0');
    const high = formatConditionValue(parts[1] ?? parts[0] ?? '0');
    return `${colRef} BETWEEN ${low} AND ${high}`;
  }
  return `${colRef} ${op} ${formatConditionValue(value)}`;
}

function formatQualifiedCol(
  tableById: Map<string, VisualQueryTable>,
  tableId: string,
  col: string,
  engineKey: string,
  useAliasPrefix: boolean,
): string {
  const tbl = tableById.get(tableId);
  const colText = col.trim() === '*' ? '*' : quoteVisualIdent(col, engineKey);
  if (!tbl || !useAliasPrefix) return colText;
  const prefix = tbl.alias.trim()
    ? quoteVisualIdent(tbl.alias.trim(), engineKey)
    : quoteVisualIdent(tbl.name, engineKey);
  return `${prefix}.${colText}`;
}

/**
 * Generates clean, cross-dialect SQL from a VisualQueryModel.
 */
export function generateVisualQuerySql(
  model: VisualQueryModel,
  engineKey = 'mysql',
): string {
  if (!model.tables || model.tables.length === 0) return '';

  const eng = (engineKey || 'mysql').toLowerCase();
  const isSqlServer = eng.includes('sqlserver') || eng.includes('mssql');
  const isOracle = eng.includes('oracle');

  const tableById = new Map<string, VisualQueryTable>();
  for (const t of model.tables) {
    tableById.set(t.id, t);
  }
  const useAliasPrefix = model.tables.length > 1 || model.tables.some((t) => Boolean(t.alias.trim()));

  // 1. SELECT clause
  const selectParts: string[] = [];
  for (const p of model.projections) {
    if (!tableById.has(p.tableId)) continue;
    const baseRef =
      p.col.trim() === '*' && p.aggregate === 'COUNT'
        ? '*'
        : formatQualifiedCol(tableById, p.tableId, p.col, engineKey, useAliasPrefix);
    const expr = p.aggregate ? `${p.aggregate}(${baseRef})` : baseRef;
    const aliasText = p.alias?.trim()
      ? ` AS ${quoteVisualIdent(p.alias.trim(), engineKey)}`
      : '';
    selectParts.push(`${expr}${aliasText}`);
  }
  if (selectParts.length === 0) {
    const first = model.tables[0];
    const prefix = first.alias.trim()
      ? `${quoteVisualIdent(first.alias.trim(), engineKey)}.*`
      : '*';
    selectParts.push(prefix);
  }

  const limitNum =
    model.limit !== null && Number.isFinite(model.limit) && model.limit > 0
      ? Math.floor(model.limit)
      : null;

  let selectHead = 'SELECT';
  if (model.distinct) selectHead += ' DISTINCT';
  if (isSqlServer && limitNum !== null) selectHead += ` TOP ${limitNum}`;

  const lines: string[] = [];
  lines.push(`${selectHead}\n  ${selectParts.join(',\n  ')}`);

  // 2. FROM & JOIN clauses (BFS over join graph so every JOIN references an already-introduced table)
  const formatTableWithAlias = (t: VisualQueryTable): string => {
    const tblIdent = quoteVisualIdent(t.name, engineKey);
    const alias = t.alias.trim();
    if (!alias || alias === t.name) return tblIdent;
    return `${tblIdent} ${quoteVisualIdent(alias, engineKey)}`;
  };

  const placed = new Set<string>();
  const usedJoinIds = new Set<string>();
  const firstTable = model.tables[0];
  placed.add(firstTable.id);
  lines.push(`FROM ${formatTableWithAlias(firstTable)}`);

  let progressed = true;
  while (progressed) {
    progressed = false;
    for (const j of model.joins) {
      if (usedJoinIds.has(j.id)) continue;
      if (!tableById.has(j.leftTableId) || !tableById.has(j.rightTableId)) continue;
      const leftIn = placed.has(j.leftTableId);
      const rightIn = placed.has(j.rightTableId);
      if (leftIn && !rightIn) {
        const rightTbl = tableById.get(j.rightTableId)!;
        const leftRef = formatQualifiedCol(tableById, j.leftTableId, j.leftCol, engineKey, true);
        const rightRef = formatQualifiedCol(tableById, j.rightTableId, j.rightCol, engineKey, true);
        // Gather any extra joins between rightTbl and already-placed tables
        const extraConds: string[] = [];
        usedJoinIds.add(j.id);
        for (const j2 of model.joins) {
          if (usedJoinIds.has(j2.id)) continue;
          const matchesRight =
            (j2.rightTableId === rightTbl.id && placed.has(j2.leftTableId)) ||
            (j2.leftTableId === rightTbl.id && placed.has(j2.rightTableId));
          if (matchesRight) {
            const l2 = formatQualifiedCol(tableById, j2.leftTableId, j2.leftCol, engineKey, true);
            const r2 = formatQualifiedCol(tableById, j2.rightTableId, j2.rightCol, engineKey, true);
            extraConds.push(`${l2} = ${r2}`);
            usedJoinIds.add(j2.id);
          }
        }
        const onText = [ `${leftRef} = ${rightRef}`, ...extraConds ].join(' AND ');
        lines.push(`${j.joinType} JOIN ${formatTableWithAlias(rightTbl)}\n  ON ${onText}`);
        placed.add(rightTbl.id);
        progressed = true;
      } else if (rightIn && !leftIn) {
        const leftTbl = tableById.get(j.leftTableId)!;
        const flippedJoin: VisualJoinType =
          j.joinType === 'LEFT' ? 'RIGHT' : j.joinType === 'RIGHT' ? 'LEFT' : j.joinType;
        const leftRef = formatQualifiedCol(tableById, j.leftTableId, j.leftCol, engineKey, true);
        const rightRef = formatQualifiedCol(tableById, j.rightTableId, j.rightCol, engineKey, true);
        usedJoinIds.add(j.id);
        lines.push(`${flippedJoin} JOIN ${formatTableWithAlias(leftTbl)}\n  ON ${rightRef} = ${leftRef}`);
        placed.add(leftTbl.id);
        progressed = true;
      }
    }
  }

  // Remaining unjoined tables on canvas
  for (const t of model.tables) {
    if (placed.has(t.id)) continue;
    lines.push(`CROSS JOIN ${formatTableWithAlias(t)}`);
    placed.add(t.id);
  }

  // 3. WHERE clause
  const validWhere = model.whereConditions.filter((w) => tableById.has(w.tableId) && w.col.trim());
  if (validWhere.length > 0) {
    const condLines = validWhere.map((w, idx) => {
      const colRef = formatQualifiedCol(tableById, w.tableId, w.col, engineKey, useAliasPrefix);
      const expr = formatWhereExpression(colRef, w.op, w.value);
      return idx === 0 ? expr : `${w.combinator} ${expr}`;
    });
    lines.push(`WHERE ${condLines.join('\n  ')}`);
  }

  // 4. GROUP BY clause
  const validGroup = model.groupBy.filter((g) => tableById.has(g.tableId) && g.col.trim());
  if (validGroup.length > 0) {
    const groupExprs = validGroup.map((g) =>
      formatQualifiedCol(tableById, g.tableId, g.col, engineKey, useAliasPrefix),
    );
    lines.push(`GROUP BY ${groupExprs.join(', ')}`);
  }

  // 5. HAVING clause
  const validHaving = model.having.filter((h) => tableById.has(h.tableId) && h.col.trim());
  if (validHaving.length > 0) {
    const havingLines = validHaving.map((h, idx) => {
      const baseRef =
        h.col.trim() === '*' && h.aggregate === 'COUNT'
          ? '*'
          : formatQualifiedCol(tableById, h.tableId, h.col, engineKey, useAliasPrefix);
      const expr = `${h.aggregate}(${baseRef}) ${h.op} ${formatConditionValue(h.value)}`;
      return idx === 0 ? expr : `${h.combinator} ${expr}`;
    });
    lines.push(`HAVING ${havingLines.join('\n  ')}`);
  }

  // 6. ORDER BY clause
  const validOrder = model.orderBy.filter((o) => tableById.has(o.tableId) && o.col.trim());
  if (validOrder.length > 0) {
    const orderExprs = validOrder.map((o) => {
      const baseRef =
        o.col.trim() === '*' && o.aggregate === 'COUNT'
          ? '*'
          : formatQualifiedCol(tableById, o.tableId, o.col, engineKey, useAliasPrefix);
      const expr = o.aggregate ? `${o.aggregate}(${baseRef})` : baseRef;
      return `${expr} ${o.direction}`;
    });
    lines.push(`ORDER BY ${orderExprs.join(', ')}`);
  }

  // 7. LIMIT / FETCH FIRST
  if (limitNum !== null && !isSqlServer) {
    if (isOracle) {
      lines.push(`FETCH FIRST ${limitNum} ROWS ONLY`);
    } else {
      lines.push(`LIMIT ${limitNum}`);
    }
  }

  return `${lines.join('\n')};`;
}

// ============================================================================
// Bidirectional SELECT SQL -> VisualQueryModel Parser
// ============================================================================

function stripSqlCommentsPreservingStrings(sql: string): string {
  let out = '';
  let i = 0;
  const n = sql.length;
  while (i < n) {
    const ch = sql[i];
    const next = sql[i + 1] ?? '';
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i += 1;
      out += ' ';
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(n, i + 2);
      out += ' ';
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      const quote = ch;
      out += ch;
      i += 1;
      while (i < n) {
        out += sql[i];
        if (sql[i] === '\\' && i + 1 < n) {
          out += sql[i + 1];
          i += 2;
          continue;
        }
        if (sql[i] === quote) {
          if (sql[i + 1] === quote) {
            out += sql[i + 1];
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        i += 1;
      }
      continue;
    }
    out += ch;
    i += 1;
  }
  return out.trim().replace(/;+\s*$/, '');
}

function splitTopLevel(input: string, delimiter: ',' | 'AND_OR'): Array<{ text: string; sep?: 'AND' | 'OR' }> {
  const parts: Array<{ text: string; sep?: 'AND' | 'OR' }> = [];
  let depth = 0;
  let quote: string | null = null;
  let start = 0;
  let pendingSep: 'AND' | 'OR' | undefined;
  let betweenSkipAnd = false;

  const isWordBoundary = (ch: string | undefined) => !ch || !/[A-Za-z0-9_$]/.test(ch);

  for (let i = 0; i < input.length; i += 1) {
    const ch = input[i];
    if (quote) {
      if (ch === '\\' && i + 1 < input.length) {
        i += 1;
        continue;
      }
      if (ch === quote) {
        if (input[i + 1] === quote) {
          i += 1;
          continue;
        }
        quote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      quote = ch;
      continue;
    }
    if (ch === '(') {
      depth += 1;
      continue;
    }
    if (ch === ')') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth !== 0) continue;

    if (delimiter === ',') {
      if (ch === ',') {
        parts.push({ text: input.slice(start, i).trim() });
        start = i + 1;
      }
    } else {
      const rest = input.slice(i);
      const prev = i > 0 ? input[i - 1] : undefined;
      if (isWordBoundary(prev)) {
        if (/^BETWEEN\b/i.test(rest)) {
          betweenSkipAnd = true;
          i += 6;
          continue;
        }
        const andMatch = /^AND\b/i.exec(rest);
        if (andMatch) {
          if (betweenSkipAnd) {
            betweenSkipAnd = false;
            i += 2;
            continue;
          }
          parts.push({ text: input.slice(start, i).trim(), sep: pendingSep });
          pendingSep = 'AND';
          start = i + 3;
          i += 2;
          continue;
        }
        const orMatch = /^OR\b/i.exec(rest);
        if (orMatch) {
          parts.push({ text: input.slice(start, i).trim(), sep: pendingSep });
          pendingSep = 'OR';
          start = i + 2;
          i += 1;
          continue;
        }
      }
    }
  }
  const tail = input.slice(start).trim();
  if (tail) parts.push({ text: tail, sep: pendingSep });
  return parts;
}

function findTopLevelKeyword(sql: string, regex: RegExp, fromIndex = 0): { index: number; length: number; match: RegExpExecArray } | null {
  let depth = 0;
  let quote: string | null = null;
  for (let i = fromIndex; i < sql.length; i += 1) {
    const ch = sql[i];
    if (quote) {
      if (ch === '\\' && i + 1 < sql.length) {
        i += 1;
        continue;
      }
      if (ch === quote) {
        if (sql[i + 1] === quote) {
          i += 1;
          continue;
        }
        quote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"' || ch === '`') {
      quote = ch;
      continue;
    }
    if (ch === '(') {
      depth += 1;
      continue;
    }
    if (ch === ')') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth !== 0) continue;
    const prev = i > 0 ? sql[i - 1] : '';
    if (prev && /[A-Za-z0-9_$]/.test(prev)) continue;
    const slice = sql.slice(i);
    const m = regex.exec(slice);
    if (m && m.index === 0) {
      return { index: i, length: m[0].length, match: m };
    }
  }
  return null;
}

function parseTableRefToken(raw: string): { tableName: string; alias: string } | null {
  const s = raw.trim();
  if (!s) return null;
  const m =
    /^(?:(?:[`"\[]?[A-Za-z0-9_$-]+[`"\]]?)\s*\.\s*)?([`"\[]?[A-Za-z0-9_$-]+[`"\]]?)(?:\s+(?:AS\s+)?([`"\[]?[A-Za-z0-9_$-]+[`"\]]?))?$/i.exec(
      s,
    );
  if (!m) return null;
  const tableName = stripIdentQuotes(m[1]);
  const maybeAlias = m[2] ? stripIdentQuotes(m[2]) : '';
  const alias =
    maybeAlias && !/^(?:on|where|join|inner|left|right|full|cross|group|order|having|limit)$/i.test(maybeAlias)
      ? maybeAlias
      : '';
  return { tableName, alias };
}

function parseQualifiedColumnRef(
  expr: string,
  tables: VisualQueryTable[],
): { tableId: string; col: string } | null {
  const s = expr.trim();
  if (!s) return null;
  if (s === '*') {
    return tables[0] ? { tableId: tables[0].id, col: '*' } : null;
  }
  const dotIdx = s.lastIndexOf('.');
  if (dotIdx > 0) {
    const rawOwner = stripIdentQuotes(s.slice(0, dotIdx)).toLowerCase();
    const rawCol = stripIdentQuotes(s.slice(dotIdx + 1));
    const matched = tables.find(
      (t) => t.alias.toLowerCase() === rawOwner || t.name.toLowerCase() === rawOwner,
    );
    if (matched) return { tableId: matched.id, col: rawCol };
  }
  const cleanCol = stripIdentQuotes(s);
  const byCol = tables.find((t) =>
    t.columns.some((c) => c.name.toLowerCase() === cleanCol.toLowerCase()),
  );
  if (byCol) return { tableId: byCol.id, col: cleanCol };
  if (tables[0]) return { tableId: tables[0].id, col: cleanCol };
  return null;
}

/**
 * Parses a standard SELECT SQL statement back into a VisualQueryModel for bidirectional
 * SQL <-> Canvas synchronization.
 */
export function parseSelectSqlToVisualModel(
  sql: string,
  availableTables: Array<{ name: string; columns?: VisualQueryColumn[] }> = [],
): ParseVisualSqlResult {
  const warnings: string[] = [];
  const model = createEmptyVisualQueryModel();
  model.limit = null;

  const cleaned = stripSqlCommentsPreservingStrings(sql);
  if (!cleaned) {
    warnings.push('SQL 内容为空');
    return { model, warnings };
  }
  if (/^WITH\b/i.test(cleaned)) {
    warnings.push('检测到 WITH CTE 公用表表达式，画布仅反向同步主 SELECT 部分');
  }
  if (findTopLevelKeyword(cleaned, /^UNION(?:\s+ALL)?\b/i)) {
    warnings.push('检测到 UNION 集合查询，画布仅解析首个 SELECT 分支');
  }

  const selectKw = findTopLevelKeyword(cleaned, /^SELECT\b/i);
  if (!selectKw) {
    warnings.push('当前仅支持将 SELECT 查询语句反向同步至可视化画布');
    return { model, warnings };
  }

  const unionKw = findTopLevelKeyword(cleaned, /^UNION(?:\s+ALL)?\b/i, selectKw.index + selectKw.length);
  const mainSql = unionKw ? cleaned.slice(selectKw.index, unionKw.index).trim() : cleaned.slice(selectKw.index).trim();

  const fromKw = findTopLevelKeyword(mainSql, /^FROM\b/i, 6);
  if (!fromKw) {
    warnings.push('未找到 FROM 子句，无法解析数据表');
    return { model, warnings };
  }

  let selectSection = mainSql.slice(6, fromKw.index).trim();
  if (/^DISTINCT\b/i.test(selectSection)) {
    model.distinct = true;
    selectSection = selectSection.replace(/^DISTINCT\b\s*/i, '');
  }
  const topMatch = /^TOP\s+(\d+)\b\s*/i.exec(selectSection);
  if (topMatch) {
    model.limit = Number(topMatch[1]);
    selectSection = selectSection.slice(topMatch[0].length);
  }

  const afterFromStart = fromKw.index + fromKw.length;
  const whereKw = findTopLevelKeyword(mainSql, /^WHERE\b/i, afterFromStart);
  const groupKw = findTopLevelKeyword(mainSql, /^GROUP\s+BY\b/i, whereKw ? whereKw.index : afterFromStart);
  const havingKw = findTopLevelKeyword(mainSql, /^HAVING\b/i, groupKw ? groupKw.index : afterFromStart);
  const orderKw = findTopLevelKeyword(mainSql, /^ORDER\s+BY\b/i, havingKw ? havingKw.index : groupKw ? groupKw.index : whereKw ? whereKw.index : afterFromStart);
  const limitKw = findTopLevelKeyword(mainSql, /^(?:LIMIT|FETCH\s+(?:FIRST|NEXT))\b/i, orderKw ? orderKw.index : afterFromStart);

  const clausePoints = [whereKw, groupKw, havingKw, orderKw, limitKw]
    .filter((x): x is NonNullable<typeof x> => Boolean(x))
    .sort((a, b) => a.index - b.index);

  const fromEnd = clausePoints[0]?.index ?? mainSql.length;
  const fromSection = mainSql.slice(afterFromStart, fromEnd).trim();

  const sliceBetween = (
    startKw: { index: number; length: number } | null,
  ): string => {
    if (!startKw) return '';
    const next = clausePoints.find((c) => c.index > startKw.index);
    return mainSql.slice(startKw.index + startKw.length, next ? next.index : mainSql.length).trim();
  };

  const whereSection = sliceBetween(whereKw);
  const groupSection = sliceBetween(groupKw);
  const havingSection = sliceBetween(havingKw);
  const orderSection = sliceBetween(orderKw);
  const limitSection = sliceBetween(limitKw);

  const lookupAvailableColumns = (tableName: string): VisualQueryColumn[] => {
    const low = tableName.toLowerCase();
    const found = availableTables.find((t) => stripIdentQuotes(t.name).toLowerCase() === low);
    return found?.columns ? found.columns.map((c) => ({ ...c })) : [];
  };

  const addCanvasTable = (tableName: string, explicitAlias: string): VisualQueryTable => {
    const idx = model.tables.length;
    const alias = explicitAlias || allocateTableAlias(tableName, model.tables);
    const tbl: VisualQueryTable = {
      id: `vq-tbl-${idx + 1}`,
      name: tableName,
      alias,
      x: 36 + (idx % 3) * 280,
      y: 32 + Math.floor(idx / 3) * 235,
      columns: lookupAvailableColumns(tableName),
    };
    model.tables.push(tbl);
    return tbl;
  };

  // Parse FROM + JOIN segments
  const joinRegex = /^(?:(INNER|LEFT(?:\s+OUTER)?|RIGHT(?:\s+OUTER)?|FULL(?:\s+OUTER)?|CROSS)\s+)?JOIN\b/i;
  const joinMatches: Array<{ index: number; length: number; joinType: VisualJoinType | 'CROSS' }> = [];
  let searchPos = 0;
  while (searchPos < fromSection.length) {
    const found = findTopLevelKeyword(fromSection, joinRegex, searchPos);
    if (!found) break;
    const rawKind = (found.match[1] ?? 'INNER').toUpperCase();
    const joinType: VisualJoinType | 'CROSS' = rawKind.startsWith('LEFT')
      ? 'LEFT'
      : rawKind.startsWith('RIGHT')
        ? 'RIGHT'
        : rawKind.startsWith('FULL')
          ? 'FULL'
          : rawKind.startsWith('CROSS')
            ? 'CROSS'
            : 'INNER';
    joinMatches.push({ index: found.index, length: found.length, joinType });
    searchPos = found.index + found.length;
  }

  const baseFromChunk = (
    joinMatches.length > 0 ? fromSection.slice(0, joinMatches[0].index) : fromSection
  ).trim();

  for (const rawTbl of splitTopLevel(baseFromChunk, ',')) {
    const parsed = parseTableRefToken(rawTbl.text);
    if (parsed) {
      addCanvasTable(parsed.tableName, parsed.alias);
    } else if (rawTbl.text) {
      warnings.push(`跳过无法解析的 FROM 片段：${rawTbl.text.slice(0, 48)}`);
    }
  }

  for (let i = 0; i < joinMatches.length; i += 1) {
    const jm = joinMatches[i];
    const segEnd = joinMatches[i + 1]?.index ?? fromSection.length;
    const segBody = fromSection.slice(jm.index + jm.length, segEnd).trim();
    const onKw = findTopLevelKeyword(segBody, /^ON\b/i);
    const tblPart = onKw ? segBody.slice(0, onKw.index).trim() : segBody;
    const onPart = onKw ? segBody.slice(onKw.index + onKw.length).trim() : '';

    const parsedTbl = parseTableRefToken(tblPart);
    if (!parsedTbl) {
      warnings.push(`无法解析 JOIN 目标表：${tblPart.slice(0, 48)}`);
      continue;
    }
    const rightTbl = addCanvasTable(parsedTbl.tableName, parsedTbl.alias);

    if (jm.joinType !== 'CROSS' && onPart) {
      const eqConds = splitTopLevel(onPart, 'AND_OR');
      for (const cond of eqConds) {
        const cleanCond = cond.text.replace(/^\(+|\)+$/g, '').trim();
        const eqMatch = /^([^=<>!]+?)\s*=\s*([^=<>!]+)$/.exec(cleanCond);
        if (!eqMatch) continue;
        const sideA = parseQualifiedColumnRef(eqMatch[1], model.tables);
        const sideB = parseQualifiedColumnRef(eqMatch[2], model.tables);
        if (!sideA || !sideB || sideA.tableId === sideB.tableId) continue;

        const leftSide = sideB.tableId === rightTbl.id ? sideA : sideB;
        const rightSide = sideB.tableId === rightTbl.id ? sideB : sideA;
        model.joins.push({
          id: `vq-join-${model.joins.length + 1}`,
          leftTableId: leftSide.tableId,
          leftCol: leftSide.col,
          rightTableId: rightSide.tableId,
          rightCol: rightSide.col,
          joinType: jm.joinType,
        });
      }
    }
  }

  // Parse SELECT projections
  if (selectSection && model.tables.length > 0) {
    for (const part of splitTopLevel(selectSection, ',')) {
      const rawExpr = part.text.trim();
      if (!rawExpr) continue;
      if (rawExpr === '*' || /^[`"\[]?[A-Za-z0-9_$-]+[`"\]]?\.\*$/.test(rawExpr)) {
        continue;
      }
      // Match optional alias (`expr AS alias` or `expr alias`)
      let exprBody = rawExpr;
      let alias = '';
      const asMatch = /^(.*)\s+AS\s+([`"\[]?[A-Za-z0-9_$-]+[`"\]]?)$/i.exec(rawExpr);
      if (asMatch) {
        exprBody = asMatch[1].trim();
        alias = stripIdentQuotes(asMatch[2]);
      } else {
        const implicitAlias = /^([A-Za-z0-9_`"\[\].$*()]+)\s+([`"\[]?[A-Za-z0-9_$-]+[`"\]]?)$/.exec(rawExpr);
        if (implicitAlias) {
          exprBody = implicitAlias[1].trim();
          alias = stripIdentQuotes(implicitAlias[2]);
        }
      }

      const aggMatch = /^(COUNT|SUM|AVG|MIN|MAX)\s*\(\s*(?:DISTINCT\s+)?([^)]+)\s*\)$/i.exec(exprBody);
      if (aggMatch) {
        const aggregate = aggMatch[1].toUpperCase() as VisualAggregateFn;
        const inner = aggMatch[2].trim();
        const colRef =
          inner === '*'
            ? { tableId: model.tables[0].id, col: '*' }
            : parseQualifiedColumnRef(inner, model.tables);
        if (colRef) {
          model.projections.push({
            tableId: colRef.tableId,
            col: colRef.col,
            aggregate,
            alias: alias || undefined,
          });
        }
        continue;
      }

      const colRef = parseQualifiedColumnRef(exprBody, model.tables);
      if (colRef) {
        model.projections.push({
          tableId: colRef.tableId,
          col: colRef.col,
          aggregate: '',
          alias: alias || undefined,
        });
      } else {
        warnings.push(`未映射复杂列表达式：${rawExpr.slice(0, 48)}`);
      }
    }
  }

  // Parse WHERE conditions
  if (whereSection && model.tables.length > 0) {
    const chunks = splitTopLevel(whereSection, 'AND_OR');
    for (const chunk of chunks) {
      const expr = chunk.text.replace(/^\(+|\)+$/g, '').trim();
      if (!expr) continue;
      const combinator: 'AND' | 'OR' = chunk.sep === 'OR' ? 'OR' : 'AND';

      const isNullMatch = /^(.+?)\s+IS\s+(NOT\s+)?NULL$/i.exec(expr);
      if (isNullMatch) {
        const ref = parseQualifiedColumnRef(isNullMatch[1], model.tables);
        if (ref) {
          model.whereConditions.push({
            id: `vq-where-${model.whereConditions.length + 1}`,
            combinator,
            tableId: ref.tableId,
            col: ref.col,
            op: isNullMatch[2] ? 'IS NOT NULL' : 'IS NULL',
            value: '',
          });
          continue;
        }
      }

      const betweenMatch = /^(.+?)\s+BETWEEN\s+(.+?)\s+AND\s+(.+)$/i.exec(expr);
      if (betweenMatch) {
        const ref = parseQualifiedColumnRef(betweenMatch[1], model.tables);
        if (ref) {
          model.whereConditions.push({
            id: `vq-where-${model.whereConditions.length + 1}`,
            combinator,
            tableId: ref.tableId,
            col: ref.col,
            op: 'BETWEEN',
            value: `${betweenMatch[2].trim()}, ${betweenMatch[3].trim()}`,
          });
          continue;
        }
      }

      const inMatch = /^(.+?)\s+(NOT\s+)?IN\s*\((.+)\)$/i.exec(expr);
      if (inMatch) {
        const ref = parseQualifiedColumnRef(inMatch[1], model.tables);
        if (ref) {
          model.whereConditions.push({
            id: `vq-where-${model.whereConditions.length + 1}`,
            combinator,
            tableId: ref.tableId,
            col: ref.col,
            op: inMatch[2] ? 'NOT IN' : 'IN',
            value: inMatch[3].trim(),
          });
          continue;
        }
      }

      const likeMatch = /^(.+?)\s+(NOT\s+)?LIKE\s+(.+)$/i.exec(expr);
      if (likeMatch) {
        const ref = parseQualifiedColumnRef(likeMatch[1], model.tables);
        if (ref) {
          model.whereConditions.push({
            id: `vq-where-${model.whereConditions.length + 1}`,
            combinator,
            tableId: ref.tableId,
            col: ref.col,
            op: likeMatch[2] ? 'NOT LIKE' : 'LIKE',
            value: unquoteSingleLiteral(likeMatch[3].trim()),
          });
          continue;
        }
      }

      const binMatch = /^(.+?)\s*(!=|<>|>=|<=|=|>|<)\s*(.+)$/.exec(expr);
      if (binMatch) {
        const ref = parseQualifiedColumnRef(binMatch[1], model.tables);
        if (ref) {
          const op = (binMatch[2] === '<>' ? '!=' : binMatch[2]) as VisualWhereOp;
          model.whereConditions.push({
            id: `vq-where-${model.whereConditions.length + 1}`,
            combinator,
            tableId: ref.tableId,
            col: ref.col,
            op,
            value: unquoteSingleLiteral(binMatch[3].trim()),
          });
          continue;
        }
      }

      warnings.push(`跳过复杂 WHERE 条件：${expr.slice(0, 48)}`);
    }
  }

  // Parse GROUP BY
  if (groupSection && model.tables.length > 0) {
    for (const part of splitTopLevel(groupSection, ',')) {
      const ref = parseQualifiedColumnRef(part.text, model.tables);
      if (ref) model.groupBy.push({ tableId: ref.tableId, col: ref.col });
    }
  }

  // Parse HAVING
  if (havingSection && model.tables.length > 0) {
    for (const chunk of splitTopLevel(havingSection, 'AND_OR')) {
      const expr = chunk.text.replace(/^\(+|\)+$/g, '').trim();
      const m = /^(COUNT|SUM|AVG|MIN|MAX)\s*\(\s*([^)]+)\s*\)\s*(!=|<>|>=|<=|=|>|<)\s*(.+)$/i.exec(expr);
      if (!m) continue;
      const aggregate = m[1].toUpperCase() as Exclude<VisualAggregateFn, ''>;
      const inner = m[2].trim();
      const ref =
        inner === '*'
          ? { tableId: model.tables[0].id, col: '*' }
          : parseQualifiedColumnRef(inner, model.tables);
      if (ref) {
        model.having.push({
          id: `vq-having-${model.having.length + 1}`,
          combinator: chunk.sep === 'OR' ? 'OR' : 'AND',
          aggregate,
          tableId: ref.tableId,
          col: ref.col,
          op: (m[3] === '<>' ? '!=' : m[3]) as VisualHavingOp,
          value: unquoteSingleLiteral(m[4].trim()),
        });
      }
    }
  }

  // Parse ORDER BY
  if (orderSection && model.tables.length > 0) {
    for (const part of splitTopLevel(orderSection, ',')) {
      const m = /^(.+?)(?:\s+(ASC|DESC))?$/i.exec(part.text.trim());
      if (!m) continue;
      const rawExpr = m[1].trim();
      const direction: 'ASC' | 'DESC' = (m[2]?.toUpperCase() === 'DESC' ? 'DESC' : 'ASC');
      const aggMatch = /^(COUNT|SUM|AVG|MIN|MAX)\s*\(\s*([^)]+)\s*\)$/i.exec(rawExpr);
      if (aggMatch) {
        const inner = aggMatch[2].trim();
        const ref =
          inner === '*'
            ? { tableId: model.tables[0].id, col: '*' }
            : parseQualifiedColumnRef(inner, model.tables);
        if (ref) {
          model.orderBy.push({
            id: `vq-order-${model.orderBy.length + 1}`,
            tableId: ref.tableId,
            col: ref.col,
            aggregate: aggMatch[1].toUpperCase() as VisualAggregateFn,
            direction,
          });
        }
      } else {
        const ref = parseQualifiedColumnRef(rawExpr, model.tables);
        if (ref) {
          model.orderBy.push({
            id: `vq-order-${model.orderBy.length + 1}`,
            tableId: ref.tableId,
            col: ref.col,
            direction,
          });
        }
      }
    }
  }

  // Parse LIMIT / FETCH FIRST
  if (limitSection) {
    const numMatch = /(\d+)/.exec(limitSection);
    if (numMatch) {
      model.limit = Number(numMatch[1]);
    }
  }

  return { model, warnings };
}

function unquoteSingleLiteral(raw: string): string {
  if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
    return raw.slice(1, -1).replace(/''/g, "'");
  }
  return raw;
}
