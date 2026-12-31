/**
 * Pacer Studio — Schema Modeling, Full Table Designer DDL, ER Forward Engineering,
 * Cross-Dialect Privilege SQL, Whole-DB Diff Fallback & Object Tree Helpers.
 *
 * Self-contained pure TypeScript module (no relative runtime imports) so it runs
 * cleanly both inside the app bundle and directly under `node --test`.
 */

// ==================== Shared Dialect Helpers ====================

export type SqlDialectFamily =
  | 'mysql'
  | 'postgres'
  | 'sqlite'
  | 'mssql'
  | 'oracle'
  | 'clickhouse';

export function detectDialectFamily(engineKey: string): SqlDialectFamily {
  const eng = (engineKey || 'mysql').toLowerCase();
  if (eng.includes('sqlite')) return 'sqlite';
  if (eng.includes('sqlserver') || eng.includes('mssql')) return 'mssql';
  if (eng.includes('oracle') || eng.includes('dameng') || eng === 'dm') return 'oracle';
  if (eng.includes('clickhouse')) return 'clickhouse';
  if (
    eng.includes('postgres') ||
    eng.includes('kingbase') ||
    eng.includes('gauss') ||
    eng === 'pg'
  ) {
    return 'postgres';
  }
  return 'mysql';
}

export function quoteIdent(ident: string, engineKey: string): string {
  const clean = ident.trim();
  const fam = detectDialectFamily(engineKey);
  if (fam === 'mssql') {
    return `[${clean.replace(/\]/g, ']]')}]`;
  }
  if (fam === 'postgres' || fam === 'oracle') {
    return `"${clean.replace(/"/g, '""')}"`;
  }
  return `\`${clean.replace(/`/g, '``')}\``;
}

export function quoteStringLiteral(value: string): string {
  return `'${value.replace(/'/g, "''")}'`;
}

export function qualifyTableName(
  dbName: string | undefined | null,
  tableName: string,
  engineKey: string,
): string {
  const cleanDb = (dbName ?? '').trim();
  const cleanTable = tableName.trim() || 'new_table';
  const q = (id: string) => quoteIdent(id, engineKey);
  const fam = detectDialectFamily(engineKey);
  const skipDb =
    !cleanDb ||
    cleanDb === 'default' ||
    (fam === 'sqlite' && cleanDb === 'main');
  return skipDb ? q(cleanTable) : `${q(cleanDb)}.${q(cleanTable)}`;
}

export function formatDefaultExpr(raw: string): string {
  const def = raw.trim();
  if (!def) return '';
  if (
    /^(?:CURRENT_TIMESTAMP(?:\(\d*\))?|CURRENT_DATE|CURRENT_TIME|NOW\(\)|GETDATE\(\)|SYSDATE|SYSTIMESTAMP|NULL|TRUE|FALSE|-?\d+(?:\.\d+)?)$/i.test(
      def,
    ) ||
    (def.startsWith("'") && def.endsWith("'")) ||
    (def.startsWith('(') && def.endsWith(')'))
  ) {
    return def;
  }
  return quoteStringLiteral(def);
}

/**
 * Splits a multi-statement DDL script into executable individual statements while
 * preserving `BEGIN ... END` blocks (such as triggers) and quoted strings.
 */
export function splitDdlStatements(sql: string): string[] {
  const statements: string[] = [];
  let buf = '';
  let inSingle = false;
  let inDouble = false;
  let inBacktick = false;
  let inLineComment = false;
  let inBlockComment = false;
  let dollarTag: string | null = null;
  let beginDepth = 0;

  const isIdentChar = (ch: string) => /[A-Za-z0-9_$]/.test(ch);

  for (let i = 0; i < sql.length; i += 1) {
    const ch = sql[i];
    const next = sql[i + 1] ?? '';

    if (inLineComment) {
      buf += ch;
      if (ch === '\n') inLineComment = false;
      continue;
    }
    if (inBlockComment) {
      buf += ch;
      if (ch === '*' && next === '/') {
        buf += next;
        i += 1;
        inBlockComment = false;
      }
      continue;
    }
    if (dollarTag !== null) {
      if (sql.startsWith(dollarTag, i)) {
        buf += dollarTag;
        i += dollarTag.length - 1;
        dollarTag = null;
      } else {
        buf += ch;
      }
      continue;
    }
    if (inSingle) {
      buf += ch;
      if (ch === '\\' && next) {
        buf += next;
        i += 1;
      } else if (ch === "'" && next === "'") {
        buf += next;
        i += 1;
      } else if (ch === "'") {
        inSingle = false;
      }
      continue;
    }
    if (inDouble) {
      buf += ch;
      if (ch === '"' && next === '"') {
        buf += next;
        i += 1;
      } else if (ch === '"') {
        inDouble = false;
      }
      continue;
    }
    if (inBacktick) {
      buf += ch;
      if (ch === '`' && next === '`') {
        buf += next;
        i += 1;
      } else if (ch === '`') {
        inBacktick = false;
      }
      continue;
    }

    if (ch === '-' && next === '-') {
      inLineComment = true;
      buf += ch + next;
      i += 1;
      continue;
    }
    if (ch === '/' && next === '*') {
      inBlockComment = true;
      buf += ch + next;
      i += 1;
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      buf += ch;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      buf += ch;
      continue;
    }
    if (ch === '`') {
      inBacktick = true;
      buf += ch;
      continue;
    }
    if (ch === '$') {
      const m = sql.slice(i).match(/^\$[A-Za-z0-9_]*\$/);
      if (m) {
        dollarTag = m[0];
        buf += dollarTag;
        i += dollarTag.length - 1;
        continue;
      }
    }

    // Track BEGIN / END keyword depth for triggers
    if (isIdentChar(ch) && (i === 0 || !isIdentChar(sql[i - 1]))) {
      let j = i;
      while (j < sql.length && isIdentChar(sql[j])) j += 1;
      const word = sql.slice(i, j).toUpperCase();
      if (word === 'BEGIN') {
        beginDepth += 1;
      } else if (word === 'END' && beginDepth > 0) {
        beginDepth -= 1;
      }
      buf += sql.slice(i, j);
      i = j - 1;
      continue;
    }

    if (ch === ';' && beginDepth === 0) {
      const trimmed = buf.trim();
      if (trimmed) {
        statements.push(trimmed);
      }
      buf = '';
      continue;
    }

    buf += ch;
  }

  const tail = buf.trim();
  if (tail) {
    statements.push(tail);
  }
  return statements;
}

// ==================== 1. ER Bidirectional Forward Modeling & Layout ====================

export type FkCascadeAction = 'RESTRICT' | 'CASCADE' | 'SET NULL' | 'NO ACTION';

export interface ErdColumnModel {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  autoIncrement?: boolean;
  defaultValue?: string | null;
  comment?: string | null;
}

export interface ErdTableModel {
  tableName: string;
  comment?: string | null;
  estimatedRows?: number | null;
  columns: ErdColumnModel[];
  isDraft?: boolean;
}

export interface ErdForeignKeyModel {
  id: string;
  name?: string;
  fromTable: string;
  fromColumn: string;
  toTable: string;
  toColumn: string;
  onDelete?: FkCascadeAction;
  onUpdate?: FkCascadeAction;
  inferredReason?: string;
  isDraft?: boolean;
}

export interface ErdPositionedNode {
  tableName: string;
  x: number;
  y: number;
  width: number;
  height: number;
  layer: number;
}

export interface TopoSortResult {
  ordered: string[];
  hasCycle: boolean;
  cycleTables: string[];
}

/**
 * Topologically orders tables so referenced parent tables come before referencing child tables.
 * Self-references are ignored for ordering. Cycles are broken deterministically and reported.
 */
export function topologicalSortTables(
  tableNames: string[],
  foreignKeys: Array<{ fromTable: string; toTable: string }>,
): TopoSortResult {
  const canonicalByLower = new Map<string, string>();
  const uniqueTables: string[] = [];
  for (const name of tableNames) {
    const clean = name.trim();
    if (!clean) continue;
    const low = clean.toLowerCase();
    if (!canonicalByLower.has(low)) {
      canonicalByLower.set(low, clean);
      uniqueTables.push(clean);
    }
  }

  // parent -> children that depend on parent
  const dependents = new Map<string, Set<string>>();
  const inDegree = new Map<string, number>();
  for (const t of uniqueTables) {
    dependents.set(t, new Set());
    inDegree.set(t, 0);
  }

  for (const fk of foreignKeys) {
    const child = canonicalByLower.get(fk.fromTable.trim().toLowerCase());
    const parent = canonicalByLower.get(fk.toTable.trim().toLowerCase());
    if (!child || !parent || child === parent) continue;
    const set = dependents.get(parent)!;
    if (!set.has(child)) {
      set.add(child);
      inDegree.set(child, (inDegree.get(child) ?? 0) + 1);
    }
  }

  const queue: string[] = uniqueTables.filter((t) => (inDegree.get(t) ?? 0) === 0);
  const ordered: string[] = [];
  const visited = new Set<string>();

  while (queue.length > 0) {
    const cur = queue.shift()!;
    if (visited.has(cur)) continue;
    visited.add(cur);
    ordered.push(cur);
    for (const next of dependents.get(cur) ?? []) {
      const deg = (inDegree.get(next) ?? 1) - 1;
      inDegree.set(next, deg);
      if (deg === 0) {
        queue.push(next);
      }
    }
  }

  const cycleTables = uniqueTables.filter((t) => !visited.has(t));
  for (const rem of cycleTables) {
    ordered.push(rem);
  }

  return {
    ordered,
    hasCycle: cycleTables.length > 0,
    cycleTables,
  };
}

export interface ErdForwardDdlOptions {
  engineKey: string;
  dbName?: string;
  dropIfExists?: boolean;
  includeForeignKeys?: boolean;
  includeComments?: boolean;
  deferForeignKeys?: boolean;
}

export function generateErdForwardDdl(
  tables: ErdTableModel[],
  foreignKeys: ErdForeignKeyModel[],
  options: ErdForwardDdlOptions,
): { sql: string; orderedTables: string[]; warnings: string[] } {
  const engineKey = options.engineKey || 'mysql';
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  const includeFks = options.includeForeignKeys !== false;
  const includeComments = options.includeComments !== false;

  const tableMap = new Map<string, ErdTableModel>();
  for (const t of tables) {
    tableMap.set(t.tableName.toLowerCase(), t);
  }

  const topo = topologicalSortTables(
    tables.map((t) => t.tableName),
    includeFks ? foreignKeys : [],
  );
  const warnings: string[] = [];
  const deferFks = Boolean(options.deferForeignKeys) || (topo.hasCycle && fam !== 'sqlite');

  if (topo.hasCycle) {
    warnings.push(
      `检测到循环外键引用 (${topo.cycleTables.join(', ')})，已自动延后外键约束生成以确保脚本可直接执行。`,
    );
  }

  const blocks: string[] = [];
  const deferredFkStatements: string[] = [];

  if (options.dropIfExists) {
    const dropOrder = [...topo.ordered].reverse();
    for (const tName of dropOrder) {
      const qual = qualifyTableName(options.dbName, tName, engineKey);
      if (fam === 'oracle') {
        blocks.push(`DROP TABLE ${qual} CASCADE CONSTRAINTS;`);
      } else if (fam === 'mssql') {
        blocks.push(`DROP TABLE IF EXISTS ${qual};`);
      } else {
        blocks.push(`DROP TABLE IF EXISTS ${qual};`);
      }
    }
  }

  for (const tName of topo.ordered) {
    const tbl = tableMap.get(tName.toLowerCase());
    if (!tbl) continue;
    const qual = qualifyTableName(options.dbName, tbl.tableName, engineKey);
    const pkCols = tbl.columns.filter((c) => c.isPrimaryKey && c.name.trim());
    const colLines: string[] = [];

    for (const col of tbl.columns) {
      const cname = col.name.trim();
      if (!cname) continue;
      let typeExpr = (col.dataType || 'VARCHAR(128)').trim();
      if (fam === 'postgres' && col.autoIncrement) {
        typeExpr = typeExpr.toUpperCase().includes('BIG') ? 'BIGSERIAL' : 'SERIAL';
      } else if (fam === 'sqlite' && col.autoIncrement) {
        typeExpr = 'INTEGER';
      }
      const parts = [q(cname), typeExpr];
      if (!col.nullable || col.isPrimaryKey) {
        if (!(fam === 'sqlite' && col.autoIncrement && pkCols.length === 1)) {
          parts.push('NOT NULL');
        }
      }
      if (col.autoIncrement) {
        if (fam === 'mysql') parts.push('AUTO_INCREMENT');
        else if (fam === 'sqlite' && pkCols.length === 1 && col.isPrimaryKey) {
          parts.push('PRIMARY KEY AUTOINCREMENT');
        } else if (fam === 'mssql') parts.push('IDENTITY(1,1)');
        else if (fam === 'oracle') parts.push('GENERATED BY DEFAULT AS IDENTITY');
      }
      if (col.defaultValue && !(fam === 'postgres' && col.autoIncrement)) {
        parts.push(`DEFAULT ${formatDefaultExpr(col.defaultValue)}`);
      }
      if (includeComments && fam === 'mysql' && col.comment?.trim()) {
        parts.push(`COMMENT ${quoteStringLiteral(col.comment.trim())}`);
      }
      colLines.push(`  ${parts.join(' ')}`);
    }

    const sqliteInlinePk = fam === 'sqlite' && pkCols.length === 1 && Boolean(pkCols[0].autoIncrement);
    if (pkCols.length > 0 && !sqliteInlinePk && fam !== 'clickhouse') {
      colLines.push(`  PRIMARY KEY (${pkCols.map((c) => q(c.name)).join(', ')})`);
    }

    const tblFks = includeFks
      ? foreignKeys.filter((fk) => fk.fromTable.toLowerCase() === tbl.tableName.toLowerCase())
      : [];

    for (let idx = 0; idx < tblFks.length; idx += 1) {
      const fk = tblFks[idx];
      const constraintName =
        fk.name?.trim() || `fk_${tbl.tableName}_${fk.fromColumn}_${idx + 1}`;
      const refQual = qualifyTableName(options.dbName, fk.toTable, engineKey);
      const onDel = fk.onDelete && fk.onDelete !== 'NO ACTION' ? ` ON DELETE ${fk.onDelete}` : '';
      const onUpd =
        fam !== 'oracle' && fk.onUpdate && fk.onUpdate !== 'NO ACTION'
          ? ` ON UPDATE ${fk.onUpdate}`
          : '';
      const fkClause = `CONSTRAINT ${q(constraintName)} FOREIGN KEY (${q(fk.fromColumn)}) REFERENCES ${refQual} (${q(fk.toColumn)})${onDel}${onUpd}`;

      if (fam === 'clickhouse') {
        warnings.push(`ClickHouse 不支持外键约束 ${constraintName}，已自动忽略。`);
      } else if (deferFks) {
        deferredFkStatements.push(`ALTER TABLE ${qual} ADD ${fkClause};`);
      } else {
        colLines.push(`  ${fkClause}`);
      }
    }

    let suffix = ';';
    if (fam === 'mysql') {
      const cmt =
        includeComments && tbl.comment?.trim()
          ? ` COMMENT=${quoteStringLiteral(tbl.comment.trim())}`
          : '';
      suffix = ` ENGINE=InnoDB DEFAULT CHARSET=utf8mb4${cmt};`;
    } else if (fam === 'clickhouse') {
      const orderBy = pkCols.length > 0 ? pkCols.map((c) => q(c.name)).join(', ') : 'tuple()';
      suffix = ` ENGINE = MergeTree() ORDER BY (${orderBy});`;
    }

    blocks.push(`CREATE TABLE ${qual} (\n${colLines.join(',\n')}\n)${suffix}`);

    if (includeComments && (fam === 'postgres' || fam === 'oracle')) {
      if (tbl.comment?.trim()) {
        blocks.push(`COMMENT ON TABLE ${qual} IS ${quoteStringLiteral(tbl.comment.trim())};`);
      }
      for (const col of tbl.columns) {
        if (col.comment?.trim()) {
          blocks.push(
            `COMMENT ON COLUMN ${qual}.${q(col.name)} IS ${quoteStringLiteral(col.comment.trim())};`,
          );
        }
      }
    }
  }

  for (const stmt of deferredFkStatements) {
    blocks.push(stmt);
  }

  return {
    sql: blocks.join('\n\n'),
    orderedTables: topo.ordered,
    warnings,
  };
}

function sanitizeDiagramIdentifier(raw: string): string {
  const cleaned = raw.trim().replace(/[^A-Za-z0-9_]/g, '_');
  if (!cleaned) return 'unnamed';
  return /^[0-9]/.test(cleaned) ? `t_${cleaned}` : cleaned;
}

function sanitizeMermaidType(rawType: string): string {
  const cleaned = (rawType || 'string')
    .trim()
    .replace(/\s+/g, '_')
    .replace(/[^A-Za-z0-9_(),]/g, '');
  return cleaned || 'string';
}

export function generateErdMermaid(
  tables: ErdTableModel[],
  foreignKeys: ErdForeignKeyModel[],
): string {
  const fkColsByTable = new Map<string, Set<string>>();
  for (const fk of foreignKeys) {
    const key = fk.fromTable.toLowerCase();
    if (!fkColsByTable.has(key)) fkColsByTable.set(key, new Set());
    fkColsByTable.get(key)!.add(fk.fromColumn.toLowerCase());
  }

  const lines: string[] = ['erDiagram'];
  for (const tbl of tables) {
    const entity = sanitizeDiagramIdentifier(tbl.tableName);
    const fkSet = fkColsByTable.get(tbl.tableName.toLowerCase()) ?? new Set<string>();
    lines.push(`  ${entity} {`);
    for (const col of tbl.columns) {
      const mType = sanitizeMermaidType(col.dataType);
      const colIdent = sanitizeDiagramIdentifier(col.name);
      const flags: string[] = [];
      if (col.isPrimaryKey) flags.push('PK');
      if (fkSet.has(col.name.toLowerCase())) flags.push('FK');
      const flagPart = flags.length > 0 ? ` ${flags.join(',')}` : '';
      const commentPart = col.comment?.trim()
        ? ` "${col.comment.trim().replace(/"/g, "'")}"`
        : '';
      lines.push(`    ${mType} ${colIdent}${flagPart}${commentPart}`);
    }
    lines.push('  }');
  }

  for (const fk of foreignKeys) {
    const parent = sanitizeDiagramIdentifier(fk.toTable);
    const child = sanitizeDiagramIdentifier(fk.fromTable);
    const label = `${fk.fromColumn} -> ${fk.toColumn}`;
    lines.push(`  ${parent} ||--o{ ${child} : "${label}"`);
  }

  return lines.join('\n');
}

export function generateErdPlantUml(
  tables: ErdTableModel[],
  foreignKeys: ErdForeignKeyModel[],
): string {
  const fkColsByTable = new Map<string, Set<string>>();
  for (const fk of foreignKeys) {
    const key = fk.fromTable.toLowerCase();
    if (!fkColsByTable.has(key)) fkColsByTable.set(key, new Set());
    fkColsByTable.get(key)!.add(fk.fromColumn.toLowerCase());
  }

  const lines: string[] = [
    '@startuml',
    'hide circle',
    'skinparam linetype ortho',
    '',
  ];

  for (const tbl of tables) {
    const entity = sanitizeDiagramIdentifier(tbl.tableName);
    const fkSet = fkColsByTable.get(tbl.tableName.toLowerCase()) ?? new Set<string>();
    const pkCols = tbl.columns.filter((c) => c.isPrimaryKey);
    const otherCols = tbl.columns.filter((c) => !c.isPrimaryKey);
    lines.push(`entity "${tbl.tableName}" as ${entity} {`);
    for (const col of pkCols) {
      lines.push(`  * ${col.name} : ${col.dataType} <<PK>>`);
    }
    if (pkCols.length > 0 && otherCols.length > 0) {
      lines.push('  --');
    }
    for (const col of otherCols) {
      const marker = col.nullable ? ' ' : '*';
      const fkTag = fkSet.has(col.name.toLowerCase()) ? ' <<FK>>' : '';
      lines.push(`  ${marker} ${col.name} : ${col.dataType}${fkTag}`);
    }
    lines.push('}');
    lines.push('');
  }

  for (const fk of foreignKeys) {
    const parent = sanitizeDiagramIdentifier(fk.toTable);
    const child = sanitizeDiagramIdentifier(fk.fromTable);
    lines.push(`${parent} ||--o{ ${child} : "${fk.fromColumn} -> ${fk.toColumn}"`);
  }

  lines.push('@enduml');
  return lines.join('\n');
}

export function estimateErdCardHeight(columnCount: number): number {
  const visible = Math.min(Math.max(columnCount, 1), 10);
  return 38 + visible * 22 + (columnCount > 10 ? 22 : 10);
}

/**
 * Sugiyama-style topological layered layout: referenced parent tables are placed in
 * upper layers (layer 0), and referencing child tables flow downward cleanly.
 */
export function computeLayeredErdLayout(
  tables: ErdTableModel[],
  foreignKeys: ErdForeignKeyModel[],
): Record<string, ErdPositionedNode> {
  const cardWidth = 256;
  const colGap = 68;
  const rowGap = 64;
  const startX = 48;
  const startY = 48;

  const topo = topologicalSortTables(
    tables.map((t) => t.tableName),
    foreignKeys,
  );
  const tableMap = new Map<string, ErdTableModel>();
  for (const t of tables) tableMap.set(t.tableName.toLowerCase(), t);

  const parentsOf = new Map<string, Set<string>>();
  for (const t of topo.ordered) parentsOf.set(t.toLowerCase(), new Set());
  for (const fk of foreignKeys) {
    const child = fk.fromTable.toLowerCase();
    const parent = fk.toTable.toLowerCase();
    if (child !== parent && parentsOf.has(child) && tableMap.has(parent)) {
      parentsOf.get(child)!.add(parent);
    }
  }

  const layerOf = new Map<string, number>();
  for (const tName of topo.ordered) {
    const key = tName.toLowerCase();
    let maxParentLayer = -1;
    for (const p of parentsOf.get(key) ?? []) {
      const pLayer = layerOf.get(p);
      if (pLayer !== undefined && pLayer > maxParentLayer) {
        maxParentLayer = pLayer;
      }
    }
    layerOf.set(key, maxParentLayer + 1);
  }

  // Group into layers; wrap overly wide layers (max 4 cards per visual row)
  const rawLayers = new Map<number, ErdTableModel[]>();
  for (const tName of topo.ordered) {
    const tbl = tableMap.get(tName.toLowerCase());
    if (!tbl) continue;
    const layer = layerOf.get(tName.toLowerCase()) ?? 0;
    if (!rawLayers.has(layer)) rawLayers.set(layer, []);
    rawLayers.get(layer)!.push(tbl);
  }

  const sortedLayerKeys = Array.from(rawLayers.keys()).sort((a, b) => a - b);
  const visualRows: Array<{ layer: number; items: ErdTableModel[] }> = [];
  const maxPerRow = 4;
  for (const lk of sortedLayerKeys) {
    const items = rawLayers.get(lk)!;
    for (let i = 0; i < items.length; i += maxPerRow) {
      visualRows.push({ layer: lk, items: items.slice(i, i + maxPerRow) });
    }
  }

  const maxRowItems = Math.max(1, ...visualRows.map((r) => r.items.length));
  const totalCanvasWidth = maxRowItems * cardWidth + (maxRowItems - 1) * colGap;

  const result: Record<string, ErdPositionedNode> = {};
  let curY = startY;
  for (const row of visualRows) {
    const rowWidth = row.items.length * cardWidth + (row.items.length - 1) * colGap;
    const offsetX = startX + Math.round((totalCanvasWidth - rowWidth) / 2);
    let maxH = 0;
    row.items.forEach((tbl, idx) => {
      const h = estimateErdCardHeight(tbl.columns.length);
      if (h > maxH) maxH = h;
      result[tbl.tableName] = {
        tableName: tbl.tableName,
        x: offsetX + idx * (cardWidth + colGap),
        y: curY,
        width: cardWidth,
        height: h,
        layer: row.layer,
      };
    });
    curY += maxH + rowGap;
  }

  return result;
}

/**
 * Deterministic spring + repulsion force-directed layout with final AABB overlap resolution
 * so connected tables cluster nearby without colliding cards.
 */
export function computeForceDirectedErdLayout(
  tables: ErdTableModel[],
  foreignKeys: ErdForeignKeyModel[],
  iterations = 80,
): Record<string, ErdPositionedNode> {
  const n = tables.length;
  if (n === 0) return {};

  const cardWidth = 256;
  const radius = Math.max(240, n * 62);
  const centerX = radius + 160;
  const centerY = radius + 120;

  interface SimNode {
    tableName: string;
    x: number;
    y: number;
    vx: number;
    vy: number;
    width: number;
    height: number;
  }

  const nodes: SimNode[] = tables.map((tbl, i) => {
    const angle = (2 * Math.PI * i) / Math.max(1, n);
    return {
      tableName: tbl.tableName,
      x: centerX + Math.cos(angle) * radius,
      y: centerY + Math.sin(angle) * radius,
      vx: 0,
      vy: 0,
      width: cardWidth,
      height: estimateErdCardHeight(tbl.columns.length),
    };
  });

  const idxByName = new Map<string, number>();
  nodes.forEach((nd, i) => idxByName.set(nd.tableName.toLowerCase(), i));

  const edgePairs: Array<[number, number]> = [];
  for (const fk of foreignKeys) {
    const a = idxByName.get(fk.fromTable.toLowerCase());
    const b = idxByName.get(fk.toTable.toLowerCase());
    if (a !== undefined && b !== undefined && a !== b) {
      edgePairs.push([a, b]);
    }
  }

  const idealDist = 350;
  const repulsionK = 160000;
  const springK = 0.035;
  const gravityK = 0.012;
  const damping = 0.82;

  for (let step = 0; step < iterations; step += 1) {
    // Repulsion
    for (let i = 0; i < n; i += 1) {
      for (let j = i + 1; j < n; j += 1) {
        const dx = nodes[i].x - nodes[j].x;
        const dy = nodes[i].y - nodes[j].y;
        const distSq = Math.max(2500, dx * dx + dy * dy);
        const dist = Math.sqrt(distSq);
        const f = repulsionK / distSq;
        const fx = (dx / dist) * f;
        const fy = (dy / dist) * f;
        nodes[i].vx += fx;
        nodes[i].vy += fy;
        nodes[j].vx -= fx;
        nodes[j].vy -= fy;
      }
    }

    // Spring attraction along edges
    for (const [a, b] of edgePairs) {
      const dx = nodes[b].x - nodes[a].x;
      const dy = nodes[b].y - nodes[a].y;
      const dist = Math.max(1, Math.sqrt(dx * dx + dy * dy));
      const delta = dist - idealDist;
      const fx = (dx / dist) * delta * springK;
      const fy = (dy / dist) * delta * springK;
      nodes[a].vx += fx;
      nodes[a].vy += fy;
      nodes[b].vx -= fx;
      nodes[b].vy -= fy;
    }

    // Gentle centering gravity & velocity integration
    for (const nd of nodes) {
      nd.vx = (nd.vx + (centerX - nd.x) * gravityK) * damping;
      nd.vy = (nd.vy + (centerY - nd.y) * gravityK) * damping;
      nd.x += nd.vx;
      nd.y += nd.vy;
    }
  }

  // Final deterministic AABB overlap resolution pass
  const padX = 40;
  const padY = 36;
  for (let pass = 0; pass < 24; pass += 1) {
    let moved = false;
    for (let i = 0; i < n; i += 1) {
      for (let j = i + 1; j < n; j += 1) {
        const a = nodes[i];
        const b = nodes[j];
        const acx = a.x + a.width / 2;
        const acy = a.y + a.height / 2;
        const bcx = b.x + b.width / 2;
        const bcy = b.y + b.height / 2;
        const minW = (a.width + b.width) / 2 + padX;
        const minH = (a.height + b.height) / 2 + padY;
        const ox = minW - Math.abs(acx - bcx);
        const oy = minH - Math.abs(acy - bcy);
        if (ox > 0 && oy > 0) {
          moved = true;
          if (ox < oy) {
            const push = ox / 2 + 2;
            const dir = acx <= bcx ? -1 : 1;
            a.x += dir * push;
            b.x -= dir * push;
          } else {
            const push = oy / 2 + 2;
            const dir = acy <= bcy ? -1 : 1;
            a.y += dir * push;
            b.y -= dir * push;
          }
        }
      }
    }
    if (!moved) break;
  }

  // Normalize coordinates so top-left starts at (48, 48)
  const minX = Math.min(...nodes.map((nd) => nd.x));
  const minY = Math.min(...nodes.map((nd) => nd.y));
  const out: Record<string, ErdPositionedNode> = {};
  for (const nd of nodes) {
    out[nd.tableName] = {
      tableName: nd.tableName,
      x: Math.round(nd.x - minX + 48),
      y: Math.round(nd.y - minY + 48),
      width: nd.width,
      height: nd.height,
      layer: 0,
    };
  }
  return out;
}

// ==================== 2. Full Visual Table Designer (Create & Alter) ====================

export type DesignerIndexKind = 'NORMAL' | 'UNIQUE' | 'FULLTEXT';
export type DesignerIndexMethod = '' | 'BTREE' | 'HASH';
export type DesignerPartitionMethod = 'RANGE' | 'HASH' | 'LIST';

export interface DesignerColumnSpec {
  originalName?: string;
  name: string;
  dataType: string;
  length?: string;
  nullable: boolean;
  primaryKey?: boolean;
  autoIncrement?: boolean;
  unsigned?: boolean;
  defaultValue: string;
  comment: string;
  isNew?: boolean;
  deleted?: boolean;
}

export interface DesignerIndexSpec {
  originalName?: string;
  name: string;
  indexKind: DesignerIndexKind;
  /** Comma-separated columns, optional prefix length e.g. `title(64), status` */
  columns: string;
  method?: DesignerIndexMethod;
  comment?: string;
  isNew?: boolean;
  deleted?: boolean;
}

export interface DesignerForeignKeySpec {
  originalName?: string;
  name: string;
  columns: string;
  refTable: string;
  refColumns: string;
  onDelete: FkCascadeAction;
  onUpdate: FkCascadeAction;
  isNew?: boolean;
  deleted?: boolean;
}

export interface DesignerCheckSpec {
  originalName?: string;
  name: string;
  expression: string;
  enforced?: boolean;
  isNew?: boolean;
  deleted?: boolean;
}

export interface DesignerTriggerSpec {
  originalName?: string;
  name: string;
  timing: 'BEFORE' | 'AFTER';
  event: 'INSERT' | 'UPDATE' | 'DELETE';
  body: string;
  isNew?: boolean;
  deleted?: boolean;
}

export interface DesignerPartitionDef {
  name: string;
  valuesExpr: string;
}

export interface DesignerPartitionSpec {
  enabled: boolean;
  method: DesignerPartitionMethod;
  expression: string;
  hashCount?: number;
  definitions: DesignerPartitionDef[];
}

export interface DesignerTableOptions {
  engine?: string;
  charset?: string;
  collation?: string;
  autoIncrementStart?: string;
  comment?: string;
}

export interface FullCreateTableSpec {
  dbName?: string;
  tableName: string;
  columns: DesignerColumnSpec[];
  indexes: DesignerIndexSpec[];
  foreignKeys: DesignerForeignKeySpec[];
  checks: DesignerCheckSpec[];
  triggers: DesignerTriggerSpec[];
  partition?: DesignerPartitionSpec;
  options?: DesignerTableOptions;
}

function formatIndexColumnList(rawCols: string, engineKey: string): string {
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  return rawCols
    .split(',')
    .map((part) => part.trim())
    .filter(Boolean)
    .map((part) => {
      // Support `col_name(32) DESC` or `col_name(32)`
      const m = part.match(/^([A-Za-z0-9_$-]+)\s*(?:\(\s*(\d+)\s*\))?(?:\s+(ASC|DESC))?$/i);
      if (!m) return q(part);
      const col = q(m[1]);
      const prefix = m[2] && fam === 'mysql' ? `(${m[2]})` : '';
      const dir = m[3] ? ` ${m[3].toUpperCase()}` : '';
      return `${col}${prefix}${dir}`;
    })
    .join(', ');
}

function buildTriggerDdlStatement(
  trigger: DesignerTriggerSpec,
  dbName: string | undefined,
  tableName: string,
  engineKey: string,
): string {
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  const qualTbl = qualifyTableName(dbName, tableName, engineKey);
  const trigName = trigger.name.trim();
  const body = (trigger.body || '').trim() || '-- 触发器逻辑';

  if (fam === 'postgres') {
    const fnName = qualifyTableName(dbName, `fn_${trigName}`, engineKey);
    const bodyWithRet = /\bRETURN\b/i.test(body) ? body : `${body}\n  RETURN NEW;`;
    return [
      `CREATE OR REPLACE FUNCTION ${fnName}() RETURNS TRIGGER AS $$`,
      'BEGIN',
      `  ${bodyWithRet}`,
      'END;',
      '$$ LANGUAGE plpgsql;',
      `CREATE TRIGGER ${q(trigName)} ${trigger.timing} ${trigger.event} ON ${qualTbl} FOR EACH ROW EXECUTE FUNCTION ${fnName}();`,
    ].join('\n');
  }

  if (fam === 'mssql') {
    const mssqlTiming = trigger.timing === 'BEFORE' ? 'INSTEAD OF' : 'AFTER';
    const qualTrig = qualifyTableName(dbName, trigName, engineKey);
    return `CREATE TRIGGER ${qualTrig} ON ${qualTbl}\n${mssqlTiming} ${trigger.event}\nAS\nBEGIN\n  SET NOCOUNT ON;\n  ${body}\nEND;`;
  }

  if (fam === 'oracle') {
    const qualTrig = qualifyTableName(dbName, trigName, engineKey);
    return `CREATE OR REPLACE TRIGGER ${qualTrig}\n${trigger.timing} ${trigger.event} ON ${qualTbl}\nFOR EACH ROW\nBEGIN\n  ${body}\nEND;`;
  }

  const qualTrig = qualifyTableName(dbName, trigName, engineKey);
  const wrappedBody = /^BEGIN\b/i.test(body) ? body : `BEGIN\n  ${body}\nEND`;
  return `CREATE TRIGGER ${qualTrig}\n${trigger.timing} ${trigger.event} ON ${qualTbl}\nFOR EACH ROW\n${wrappedBody};`;
}

function buildPartitionClause(
  partition: DesignerPartitionSpec | undefined,
  engineKey: string,
): string {
  if (!partition || !partition.enabled) return '';
  const expr = partition.expression.trim();
  if (!expr) return '';
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);

  if (fam === 'postgres') {
    return `\nPARTITION BY ${partition.method} (${expr})`;
  }

  if (partition.method === 'HASH') {
    const cnt = Math.max(1, Number(partition.hashCount) || 4);
    return `\nPARTITION BY HASH (${expr})\nPARTITIONS ${cnt}`;
  }

  const validDefs = partition.definitions.filter((d) => d.name.trim() && d.valuesExpr.trim());
  if (validDefs.length === 0) {
    return `\nPARTITION BY ${partition.method} (${expr})`;
  }
  const keyword = partition.method === 'RANGE' ? 'VALUES LESS THAN' : 'VALUES IN';
  const defLines = validDefs.map((d) => {
    const v = d.valuesExpr.trim();
    const formattedVal =
      /^VALUES\s+/i.test(v)
        ? v
        : v.toUpperCase() === 'MAXVALUE'
          ? 'VALUES LESS THAN MAXVALUE'
          : `${keyword} (${v})`;
    return `  PARTITION ${q(d.name.trim())} ${formattedVal}`;
  });
  return `\nPARTITION BY ${partition.method} (${expr}) (\n${defLines.join(',\n')}\n)`;
}

export function buildFullCreateTableDdl(spec: FullCreateTableSpec, engineKey: string): string {
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  const qualTbl = qualifyTableName(spec.dbName, spec.tableName, engineKey);
  const opts = spec.options ?? {};

  const activeCols = spec.columns.filter((c) => !c.deleted && c.name.trim());
  const pkCols = activeCols.filter((c) => c.primaryKey);
  const items: string[] = [];

  for (const col of activeCols) {
    let typeExpr = (col.dataType.trim() || 'VARCHAR').toUpperCase();
    if (col.length?.trim() && !typeExpr.includes('(')) {
      typeExpr = `${typeExpr}(${col.length.trim()})`;
    }
    if (fam === 'postgres' && col.autoIncrement) {
      typeExpr = typeExpr.includes('BIG') ? 'BIGSERIAL' : 'SERIAL';
    } else if (fam === 'sqlite' && col.autoIncrement) {
      typeExpr = 'INTEGER';
    }
    if (fam === 'mysql' && col.unsigned && /INT|DECIMAL|FLOAT|DOUBLE/i.test(typeExpr)) {
      typeExpr = `${typeExpr} UNSIGNED`;
    }

    const parts = [q(col.name.trim()), typeExpr];
    if (!col.nullable || col.primaryKey) {
      if (!(fam === 'sqlite' && col.autoIncrement && pkCols.length === 1)) {
        parts.push('NOT NULL');
      }
    }
    if (col.autoIncrement) {
      if (fam === 'mysql') parts.push('AUTO_INCREMENT');
      else if (fam === 'sqlite' && pkCols.length === 1 && col.primaryKey) {
        parts.push('PRIMARY KEY AUTOINCREMENT');
      } else if (fam === 'mssql') parts.push('IDENTITY(1,1)');
      else if (fam === 'oracle') parts.push('GENERATED BY DEFAULT AS IDENTITY');
    }
    if (col.defaultValue.trim() && !(fam === 'postgres' && col.autoIncrement)) {
      parts.push(`DEFAULT ${formatDefaultExpr(col.defaultValue)}`);
    }
    if (fam === 'mysql' && col.comment.trim()) {
      parts.push(`COMMENT ${quoteStringLiteral(col.comment.trim())}`);
    }
    items.push(`  ${parts.join(' ')}`);
  }

  const sqliteInlinePk = fam === 'sqlite' && pkCols.length === 1 && Boolean(pkCols[0].autoIncrement);
  if (pkCols.length > 0 && !sqliteInlinePk && fam !== 'clickhouse') {
    items.push(`  PRIMARY KEY (${pkCols.map((c) => q(c.name.trim())).join(', ')})`);
  }

  // Inline indexes for MySQL (supports FULLTEXT, prefix lengths, BTREE/HASH, comments cleanly)
  const postStatements: string[] = [];
  for (const idx of spec.indexes) {
    if (idx.deleted || !idx.name.trim()) continue;
    const colsFormatted = formatIndexColumnList(idx.columns, engineKey);
    if (!colsFormatted) continue;
    const methodPart = idx.method ? ` USING ${idx.method}` : '';
    if (fam === 'mysql') {
      const kw =
        idx.indexKind === 'UNIQUE'
          ? 'UNIQUE KEY'
          : idx.indexKind === 'FULLTEXT'
            ? 'FULLTEXT KEY'
            : 'KEY';
      const cmtPart = idx.comment?.trim() ? ` COMMENT ${quoteStringLiteral(idx.comment.trim())}` : '';
      items.push(`  ${kw} ${q(idx.name.trim())} (${colsFormatted})${methodPart}${cmtPart}`);
    } else if (idx.indexKind === 'FULLTEXT' && fam === 'postgres') {
      const rawFirstCol = idx.columns.split(',')[0]?.trim().replace(/\(\d+\)/, '') || 'id';
      postStatements.push(
        `CREATE INDEX ${q(idx.name.trim())} ON ${qualTbl} USING GIN (to_tsvector('simple', coalesce(${q(rawFirstCol)}, '')));`,
      );
    } else {
      const kw = idx.indexKind === 'UNIQUE' ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
      const pgUsing = fam === 'postgres' && idx.method ? ` USING ${idx.method}` : '';
      postStatements.push(`${kw} ${q(idx.name.trim())} ON ${qualTbl}${pgUsing} (${colsFormatted});`);
    }
  }

  // Foreign keys
  for (const fk of spec.foreignKeys) {
    if (fk.deleted || !fk.columns.trim() || !fk.refTable.trim() || !fk.refColumns.trim()) continue;
    if (fam === 'clickhouse') continue;
    const fkName = fk.name.trim() || `fk_${spec.tableName.trim()}_${fk.columns.split(',')[0].trim()}`;
    const localCols = fk.columns
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
      .map(q)
      .join(', ');
    const refCols = fk.refColumns
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
      .map(q)
      .join(', ');
    const refQual = qualifyTableName(spec.dbName, fk.refTable.trim(), engineKey);
    const onDel = fk.onDelete && fk.onDelete !== 'NO ACTION' ? ` ON DELETE ${fk.onDelete}` : '';
    const onUpd =
      fam !== 'oracle' && fk.onUpdate && fk.onUpdate !== 'NO ACTION'
        ? ` ON UPDATE ${fk.onUpdate}`
        : '';
    items.push(
      `  CONSTRAINT ${q(fkName)} FOREIGN KEY (${localCols}) REFERENCES ${refQual} (${refCols})${onDel}${onUpd}`,
    );
  }

  // CHECK constraints
  for (const chk of spec.checks) {
    if (chk.deleted || !chk.expression.trim()) continue;
    const chkName = chk.name.trim();
    const enforcedClause = fam === 'mysql' && chk.enforced === false ? ' NOT ENFORCED' : '';
    const expr = chk.expression.trim();
    if (chkName) {
      items.push(`  CONSTRAINT ${q(chkName)} CHECK (${expr})${enforcedClause}`);
    } else {
      items.push(`  CHECK (${expr})${enforcedClause}`);
    }
  }

  // Table footer options
  let footer = '';
  if (fam === 'mysql') {
    const optParts: string[] = [];
    optParts.push(`ENGINE=${(opts.engine || 'InnoDB').trim()}`);
    if (opts.autoIncrementStart?.trim() && /^\d+$/.test(opts.autoIncrementStart.trim())) {
      optParts.push(`AUTO_INCREMENT=${opts.autoIncrementStart.trim()}`);
    }
    if (opts.charset?.trim()) {
      optParts.push(`DEFAULT CHARSET=${opts.charset.trim()}`);
    }
    if (opts.collation?.trim()) {
      optParts.push(`COLLATE=${opts.collation.trim()}`);
    }
    if (opts.comment?.trim()) {
      optParts.push(`COMMENT=${quoteStringLiteral(opts.comment.trim())}`);
    }
    footer = ` ${optParts.join(' ')}`;
  } else if (fam === 'clickhouse') {
    const orderCols = pkCols.length > 0 ? pkCols.map((c) => q(c.name.trim())).join(', ') : 'tuple()';
    footer = ` ENGINE = MergeTree() ORDER BY (${orderCols})`;
  }

  const partitionClause =
    fam === 'mysql' || fam === 'postgres' || fam === 'oracle'
      ? buildPartitionClause(spec.partition, engineKey)
      : '';

  const statements: string[] = [
    `CREATE TABLE ${qualTbl} (\n${items.join(',\n')}\n)${footer}${partitionClause};`,
  ];

  // PostgreSQL partition child tables if specified
  if (fam === 'postgres' && spec.partition?.enabled && spec.partition.definitions.length > 0) {
    for (const def of spec.partition.definitions) {
      if (!def.name.trim() || !def.valuesExpr.trim()) continue;
      const pQual = qualifyTableName(spec.dbName, def.name.trim(), engineKey);
      statements.push(
        `CREATE TABLE ${pQual} PARTITION OF ${qualTbl} FOR VALUES ${def.valuesExpr.trim()};`,
      );
    }
  }

  // PG / Oracle comments
  if (fam === 'postgres' || fam === 'oracle') {
    if (opts.comment?.trim()) {
      statements.push(`COMMENT ON TABLE ${qualTbl} IS ${quoteStringLiteral(opts.comment.trim())};`);
    }
    for (const col of activeCols) {
      if (col.comment.trim()) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${q(col.name.trim())} IS ${quoteStringLiteral(col.comment.trim())};`,
        );
      }
    }
  }

  for (const s of postStatements) {
    statements.push(s);
  }

  // Triggers
  for (const trig of spec.triggers) {
    if (trig.deleted || !trig.name.trim()) continue;
    statements.push(buildTriggerDdlStatement(trig, spec.dbName, spec.tableName, engineKey));
  }

  return statements.join('\n\n');
}

export interface FullAlterTableSpec {
  dbName?: string;
  tableName: string;
  originalColumns: Array<{
    name: string;
    dataType: string;
    nullable: boolean;
    defaultValue?: string | null;
    comment?: string | null;
  }>;
  draftColumns: DesignerColumnSpec[];
  originalIndexes: Array<{ name: string; unique: boolean; columns: string[]; indexType?: string | null }>;
  draftIndexes: DesignerIndexSpec[];
  originalForeignKeys: Array<{
    name: string;
    columnName: string;
    referencedTable: string;
    referencedColumn: string;
    onDelete?: string | null;
    onUpdate?: string | null;
  }>;
  draftForeignKeys: DesignerForeignKeySpec[];
  draftChecks: DesignerCheckSpec[];
  draftTriggers: DesignerTriggerSpec[];
  partition?: DesignerPartitionSpec;
  originalOptions?: DesignerTableOptions;
  draftOptions?: DesignerTableOptions;
}

function normDefault(v?: string | null): string {
  return (v ?? '').trim().replace(/^'+|'+$/g, '').toLowerCase();
}

function buildAlterColumnFragment(col: DesignerColumnSpec, engineKey: string): string {
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  let typeExpr = (col.dataType.trim() || 'VARCHAR(128)');
  if (col.length?.trim() && !typeExpr.includes('(')) {
    typeExpr = `${typeExpr}(${col.length.trim()})`;
  }
  if (fam === 'mysql' && col.unsigned && /INT|DECIMAL|FLOAT|DOUBLE/i.test(typeExpr) && !/UNSIGNED/i.test(typeExpr)) {
    typeExpr = `${typeExpr} UNSIGNED`;
  }
  const parts = [q(col.name.trim()), typeExpr, col.nullable ? 'NULL' : 'NOT NULL'];
  if (col.defaultValue.trim()) {
    parts.push(`DEFAULT ${formatDefaultExpr(col.defaultValue)}`);
  }
  if (fam === 'mysql' && col.comment.trim()) {
    parts.push(`COMMENT ${quoteStringLiteral(col.comment.trim())}`);
  }
  return parts.join(' ');
}

export function buildFullAlterTableDdl(
  spec: FullAlterTableSpec,
  engineKey: string,
): { statements: string[]; warnings: string[] } {
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  const qualTbl = qualifyTableName(spec.dbName, spec.tableName, engineKey);
  const statements: string[] = [];
  const warnings: string[] = [];

  // 1. Columns
  const origColMap = new Map(spec.originalColumns.map((c) => [c.name, c]));
  for (const col of spec.draftColumns) {
    const cleanName = col.name.trim();
    if (col.isNew) {
      if (col.deleted || !cleanName) continue;
      statements.push(
        `ALTER TABLE ${qualTbl} ADD COLUMN ${buildAlterColumnFragment(col, engineKey)};`,
      );
      if ((fam === 'postgres' || fam === 'oracle') && col.comment.trim()) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${q(cleanName)} IS ${quoteStringLiteral(col.comment.trim())};`,
        );
      }
      continue;
    }

    const orig = origColMap.get(col.originalName ?? cleanName);
    if (!orig) continue;
    if (col.deleted) {
      warnings.push(`将永久删除字段 ${orig.name} 及其数据，请执行前确认备份。`);
      statements.push(`ALTER TABLE ${qualTbl} DROP COLUMN ${q(orig.name)};`);
      continue;
    }

    const renamed = Boolean(cleanName && cleanName !== orig.name);
    const fullType = col.length?.trim() && !col.dataType.includes('(')
      ? `${col.dataType.trim()}(${col.length.trim()})`
      : col.dataType.trim();
    const typeChanged = fullType.toLowerCase() !== orig.dataType.trim().toLowerCase();
    const nullChanged = col.nullable !== orig.nullable;
    const defChanged = normDefault(col.defaultValue) !== normDefault(orig.defaultValue);
    const commentChanged = col.comment.trim() !== (orig.comment ?? '').trim();

    if (!renamed && !typeChanged && !nullChanged && !defChanged && !commentChanged) continue;

    if (fam === 'mysql') {
      const frag = buildAlterColumnFragment({ ...col, name: cleanName || orig.name }, engineKey);
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} CHANGE COLUMN ${q(orig.name)} ${frag};`);
      } else {
        statements.push(`ALTER TABLE ${qualTbl} MODIFY COLUMN ${frag};`);
      }
    } else if (fam === 'postgres') {
      let curName = orig.name;
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${q(orig.name)} TO ${q(cleanName)};`);
        curName = cleanName;
      }
      if (typeChanged) {
        statements.push(`ALTER TABLE ${qualTbl} ALTER COLUMN ${q(curName)} TYPE ${fullType};`);
      }
      if (nullChanged) {
        statements.push(
          `ALTER TABLE ${qualTbl} ALTER COLUMN ${q(curName)} ${col.nullable ? 'DROP NOT NULL' : 'SET NOT NULL'};`,
        );
      }
      if (defChanged) {
        const def = col.defaultValue.trim();
        statements.push(
          def
            ? `ALTER TABLE ${qualTbl} ALTER COLUMN ${q(curName)} SET DEFAULT ${formatDefaultExpr(def)};`
            : `ALTER TABLE ${qualTbl} ALTER COLUMN ${q(curName)} DROP DEFAULT;`,
        );
      }
      if (commentChanged) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${q(curName)} IS ${quoteStringLiteral(col.comment.trim())};`,
        );
      }
    } else if (fam === 'mssql') {
      let curName = orig.name;
      if (renamed) {
        statements.push(
          `EXEC sp_rename N'${spec.tableName}.${orig.name}', N'${cleanName}', N'COLUMN';`,
        );
        curName = cleanName;
      }
      if (typeChanged || nullChanged) {
        statements.push(
          `ALTER TABLE ${qualTbl} ALTER COLUMN ${q(curName)} ${fullType} ${col.nullable ? 'NULL' : 'NOT NULL'};`,
        );
      }
    } else if (fam === 'oracle') {
      let curName = orig.name;
      if (renamed) {
        statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${q(orig.name)} TO ${q(cleanName)};`);
        curName = cleanName;
      }
      if (typeChanged || nullChanged || defChanged) {
        const defPart = col.defaultValue.trim()
          ? ` DEFAULT ${formatDefaultExpr(col.defaultValue)}`
          : '';
        statements.push(
          `ALTER TABLE ${qualTbl} MODIFY (${q(curName)} ${fullType}${defPart} ${col.nullable ? 'NULL' : 'NOT NULL'});`,
        );
      }
      if (commentChanged) {
        statements.push(
          `COMMENT ON COLUMN ${qualTbl}.${q(curName)} IS ${quoteStringLiteral(col.comment.trim())};`,
        );
      }
    } else {
      if (renamed && !typeChanged && !nullChanged && !defChanged) {
        statements.push(`ALTER TABLE ${qualTbl} RENAME COLUMN ${q(orig.name)} TO ${q(cleanName)};`);
      } else {
        warnings.push(`当前方言 (${engineKey}) 对修改列 ${orig.name} 存在限制，建议确认语法兼容性。`);
        statements.push(
          `ALTER TABLE ${qualTbl} ALTER COLUMN ${q(cleanName || orig.name)} TYPE ${fullType};`,
        );
      }
    }
  }

  // 2. Indexes (NORMAL / UNIQUE / FULLTEXT + prefix lengths)
  for (const idx of spec.draftIndexes) {
    const cleanName = idx.name.trim();
    const colsFormatted = formatIndexColumnList(idx.columns, engineKey);
    if (idx.isNew) {
      if (idx.deleted || !cleanName || !colsFormatted) continue;
      const methodPart = idx.method ? ` USING ${idx.method}` : '';
      if (fam === 'mysql') {
        const kw =
          idx.indexKind === 'UNIQUE'
            ? 'ADD UNIQUE INDEX'
            : idx.indexKind === 'FULLTEXT'
              ? 'ADD FULLTEXT INDEX'
              : 'ADD INDEX';
        const cmtPart = idx.comment?.trim() ? ` COMMENT ${quoteStringLiteral(idx.comment.trim())}` : '';
        statements.push(`ALTER TABLE ${qualTbl} ${kw} ${q(cleanName)} (${colsFormatted})${methodPart}${cmtPart};`);
      } else {
        const kw = idx.indexKind === 'UNIQUE' ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
        const pgUsing = fam === 'postgres' && idx.method ? ` USING ${idx.method}` : '';
        statements.push(`${kw} ${q(cleanName)} ON ${qualTbl}${pgUsing} (${colsFormatted});`);
      }
    } else if (idx.deleted && (idx.originalName || cleanName)) {
      const dropName = idx.originalName ?? cleanName;
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl} DROP INDEX ${q(dropName)};`);
      } else if (fam === 'mssql') {
        statements.push(`DROP INDEX ${q(dropName)} ON ${qualTbl};`);
      } else {
        statements.push(`DROP INDEX ${qualifyTableName(spec.dbName, dropName, engineKey)};`);
      }
    }
  }

  // 3. Foreign Keys
  for (const fk of spec.draftForeignKeys) {
    const fkName = fk.name.trim();
    if (fk.isNew) {
      if (fk.deleted || !fk.columns.trim() || !fk.refTable.trim() || !fk.refColumns.trim()) continue;
      const cname = fkName || `fk_${spec.tableName}_${fk.columns.split(',')[0].trim()}`;
      const localCols = fk.columns.split(',').map((s) => s.trim()).filter(Boolean).map(q).join(', ');
      const refCols = fk.refColumns.split(',').map((s) => s.trim()).filter(Boolean).map(q).join(', ');
      const refQual = qualifyTableName(spec.dbName, fk.refTable.trim(), engineKey);
      const onDel = fk.onDelete && fk.onDelete !== 'NO ACTION' ? ` ON DELETE ${fk.onDelete}` : '';
      const onUpd =
        fam !== 'oracle' && fk.onUpdate && fk.onUpdate !== 'NO ACTION'
          ? ` ON UPDATE ${fk.onUpdate}`
          : '';
      statements.push(
        `ALTER TABLE ${qualTbl} ADD CONSTRAINT ${q(cname)} FOREIGN KEY (${localCols}) REFERENCES ${refQual} (${refCols})${onDel}${onUpd};`,
      );
    } else if (fk.deleted && (fk.originalName || fkName)) {
      const dropFk = fk.originalName ?? fkName;
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl} DROP FOREIGN KEY ${q(dropFk)};`);
      } else {
        statements.push(`ALTER TABLE ${qualTbl} DROP CONSTRAINT ${q(dropFk)};`);
      }
    }
  }

  // 4. CHECK Constraints
  for (const chk of spec.draftChecks) {
    const cname = chk.name.trim();
    if (chk.isNew) {
      if (chk.deleted || !chk.expression.trim()) continue;
      const enforced = fam === 'mysql' && chk.enforced === false ? ' NOT ENFORCED' : '';
      if (cname) {
        statements.push(
          `ALTER TABLE ${qualTbl} ADD CONSTRAINT ${q(cname)} CHECK (${chk.expression.trim()})${enforced};`,
        );
      } else {
        statements.push(`ALTER TABLE ${qualTbl} ADD CHECK (${chk.expression.trim()})${enforced};`);
      }
    } else if (chk.deleted && (chk.originalName || cname)) {
      const dropChk = chk.originalName ?? cname;
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl} DROP CHECK ${q(dropChk)};`);
      } else {
        statements.push(`ALTER TABLE ${qualTbl} DROP CONSTRAINT ${q(dropChk)};`);
      }
    }
  }

  // 5. Triggers
  for (const trig of spec.draftTriggers) {
    const tname = trig.name.trim();
    if (trig.isNew) {
      if (trig.deleted || !tname) continue;
      statements.push(buildTriggerDdlStatement(trig, spec.dbName, spec.tableName, engineKey));
    } else if (trig.deleted && (trig.originalName || tname)) {
      const dropTrig = trig.originalName ?? tname;
      if (fam === 'postgres') {
        statements.push(`DROP TRIGGER IF EXISTS ${q(dropTrig)} ON ${qualTbl};`);
      } else {
        statements.push(`DROP TRIGGER IF EXISTS ${qualifyTableName(spec.dbName, dropTrig, engineKey)};`);
      }
    }
  }

  // 6. Partition rebuild / setup
  if (spec.partition?.enabled && spec.partition.expression.trim()) {
    const partClause = buildPartitionClause(spec.partition, engineKey);
    if (partClause) {
      if (fam === 'mysql') {
        statements.push(`ALTER TABLE ${qualTbl}${partClause};`);
      } else {
        warnings.push(`当前引擎 (${engineKey}) 对已存在表变更分区通常需要重建或挂载子分区，已生成参考语句。`);
        statements.push(`-- 分区变更参考 (${spec.partition.method} BY ${spec.partition.expression.trim()})`);
      }
    }
  }

  // 7. Table Options diff
  const origOpt = spec.originalOptions ?? {};
  const draftOpt = spec.draftOptions ?? {};
  if (fam === 'mysql') {
    const optChanges: string[] = [];
    if (draftOpt.engine?.trim() && draftOpt.engine.trim() !== (origOpt.engine ?? '').trim()) {
      optChanges.push(`ENGINE=${draftOpt.engine.trim()}`);
    }
    if (draftOpt.charset?.trim() && draftOpt.charset.trim() !== (origOpt.charset ?? '').trim()) {
      const colPart = draftOpt.collation?.trim() ? ` COLLATE ${draftOpt.collation.trim()}` : '';
      optChanges.push(`CONVERT TO CHARACTER SET ${draftOpt.charset.trim()}${colPart}`);
    } else if (draftOpt.collation?.trim() && draftOpt.collation.trim() !== (origOpt.collation ?? '').trim()) {
      optChanges.push(`COLLATE=${draftOpt.collation.trim()}`);
    }
    if (
      draftOpt.autoIncrementStart?.trim() &&
      /^\d+$/.test(draftOpt.autoIncrementStart.trim()) &&
      draftOpt.autoIncrementStart.trim() !== (origOpt.autoIncrementStart ?? '').trim()
    ) {
      optChanges.push(`AUTO_INCREMENT=${draftOpt.autoIncrementStart.trim()}`);
    }
    if (
      draftOpt.comment !== undefined &&
      draftOpt.comment.trim() !== (origOpt.comment ?? '').trim()
    ) {
      optChanges.push(`COMMENT=${quoteStringLiteral(draftOpt.comment.trim())}`);
    }
    if (optChanges.length > 0) {
      statements.push(`ALTER TABLE ${qualTbl} ${optChanges.join(', ')};`);
    }
  } else if (
    (fam === 'postgres' || fam === 'oracle') &&
    draftOpt.comment !== undefined &&
    draftOpt.comment.trim() !== (origOpt.comment ?? '').trim()
  ) {
    statements.push(`COMMENT ON TABLE ${qualTbl} IS ${quoteStringLiteral(draftOpt.comment.trim())};`);
  }

  return { statements, warnings };
}

// ==================== 3. Cross-Dialect User & Privilege SQL Generator ====================

export type DbPrivilegeKey =
  | 'SELECT'
  | 'INSERT'
  | 'UPDATE'
  | 'DELETE'
  | 'CREATE'
  | 'ALTER'
  | 'DROP'
  | 'INDEX'
  | 'EXECUTE';

export const ALL_DB_PRIVILEGES: DbPrivilegeKey[] = [
  'SELECT',
  'INSERT',
  'UPDATE',
  'DELETE',
  'CREATE',
  'ALTER',
  'DROP',
  'INDEX',
  'EXECUTE',
];

export interface UserPrivilegeSqlRequest {
  engineKey: string;
  mode: 'create_user' | 'change_password' | 'toggle_lock' | 'grant' | 'revoke';
  username: string;
  host?: string;
  password?: string;
  locked?: boolean;
  database?: string;
  table?: string;
  privileges?: DbPrivilegeKey[];
  withGrantOption?: boolean;
  roles?: string[];
}

export function generateUserPrivilegeSql(
  req: UserPrivilegeSqlRequest,
): { statements: string[]; warnings: string[] } {
  const fam = detectDialectFamily(req.engineKey);
  const user = req.username.trim();
  const host = (req.host ?? '%').trim() || '%';
  const db = (req.database ?? '*').trim() || '*';
  const tbl = (req.table ?? '*').trim() || '*';
  const privs = (req.privileges ?? []).filter(Boolean);
  const statements: string[] = [];
  const warnings: string[] = [];

  if (!user) {
    warnings.push('请填写数据库用户名。');
    return { statements, warnings };
  }

  if (fam === 'sqlite' || fam === 'clickhouse') {
    warnings.push(`当前数据库引擎 (${req.engineKey}) 权限语法与传统 RDBMS 不同，请核对生成 SQL。`);
  }

  const mysqlAccount = `${quoteStringLiteral(user)}@${quoteStringLiteral(host)}`;
  const qUser = quoteIdent(user, req.engineKey);

  if (req.mode === 'create_user') {
    const pwd = req.password ?? '';
    if (!pwd) {
      warnings.push('新建账号建议设置强密码。');
    }
    if (fam === 'mysql') {
      const lockClause = req.locked ? ' ACCOUNT LOCK' : '';
      statements.push(
        `CREATE USER IF NOT EXISTS ${mysqlAccount} IDENTIFIED BY ${quoteStringLiteral(pwd)}${lockClause};`,
      );
      if (req.roles && req.roles.length > 0) {
        const roleList = req.roles.map((r) => quoteStringLiteral(r.trim())).join(', ');
        statements.push(`GRANT ${roleList} TO ${mysqlAccount};`);
      }
      statements.push('FLUSH PRIVILEGES;');
    } else if (fam === 'postgres') {
      const loginFlag = req.locked ? 'NOLOGIN' : 'LOGIN';
      statements.push(
        `CREATE ROLE ${qUser} WITH ${loginFlag} PASSWORD ${quoteStringLiteral(pwd)};`,
      );
      if (req.roles && req.roles.length > 0) {
        const roleList = req.roles.map((r) => quoteIdent(r, req.engineKey)).join(', ');
        statements.push(`GRANT ${roleList} TO ${qUser};`);
      }
    } else if (fam === 'mssql') {
      statements.push(
        `CREATE LOGIN ${qUser} WITH PASSWORD = N${quoteStringLiteral(pwd)};`,
      );
      if (db !== '*') {
        statements.push(`USE ${quoteIdent(db, req.engineKey)};`);
      }
      statements.push(`CREATE USER ${qUser} FOR LOGIN ${qUser};`);
      if (req.locked) {
        statements.push(`ALTER LOGIN ${qUser} DISABLE;`);
      }
    } else if (fam === 'oracle') {
      const lockClause = req.locked ? ' ACCOUNT LOCK' : ' ACCOUNT UNLOCK';
      statements.push(
        `CREATE USER ${qUser} IDENTIFIED BY "${pwd.replace(/"/g, '""')}"${lockClause};`,
      );
      statements.push(`GRANT CREATE SESSION TO ${qUser};`);
      if (req.roles && req.roles.length > 0) {
        statements.push(`GRANT ${req.roles.map((r) => quoteIdent(r, req.engineKey)).join(', ')} TO ${qUser};`);
      }
    } else {
      statements.push(`CREATE USER ${qUser} IDENTIFIED BY ${quoteStringLiteral(pwd)};`);
    }
    return { statements, warnings };
  }

  if (req.mode === 'change_password') {
    const pwd = req.password ?? '';
    if (!pwd) {
      warnings.push('请输入新密码。');
      return { statements, warnings };
    }
    if (fam === 'mysql') {
      statements.push(`ALTER USER ${mysqlAccount} IDENTIFIED BY ${quoteStringLiteral(pwd)};`);
      statements.push('FLUSH PRIVILEGES;');
    } else if (fam === 'postgres') {
      statements.push(`ALTER ROLE ${qUser} WITH PASSWORD ${quoteStringLiteral(pwd)};`);
    } else if (fam === 'mssql') {
      statements.push(`ALTER LOGIN ${qUser} WITH PASSWORD = N${quoteStringLiteral(pwd)};`);
    } else if (fam === 'oracle') {
      statements.push(`ALTER USER ${qUser} IDENTIFIED BY "${pwd.replace(/"/g, '""')}";`);
    } else {
      statements.push(`ALTER USER ${qUser} IDENTIFIED BY ${quoteStringLiteral(pwd)};`);
    }
    return { statements, warnings };
  }

  if (req.mode === 'toggle_lock') {
    const lock = Boolean(req.locked);
    if (fam === 'mysql') {
      statements.push(`ALTER USER ${mysqlAccount} ACCOUNT ${lock ? 'LOCK' : 'UNLOCK'};`);
      statements.push('FLUSH PRIVILEGES;');
    } else if (fam === 'postgres') {
      statements.push(`ALTER ROLE ${qUser} WITH ${lock ? 'NOLOGIN' : 'LOGIN'};`);
    } else if (fam === 'mssql') {
      statements.push(`ALTER LOGIN ${qUser} ${lock ? 'DISABLE' : 'ENABLE'};`);
    } else if (fam === 'oracle') {
      statements.push(`ALTER USER ${qUser} ACCOUNT ${lock ? 'LOCK' : 'UNLOCK'};`);
    }
    return { statements, warnings };
  }

  // GRANT / REVOKE matrix
  if (privs.length === 0) {
    warnings.push('请至少勾选一项权限后再生成授权/回收语句。');
    return { statements, warnings };
  }

  const verb = req.mode === 'revoke' ? 'REVOKE' : 'GRANT';
  const prep = req.mode === 'revoke' ? 'FROM' : 'TO';
  const grantOpt = req.mode === 'grant' && req.withGrantOption ? ' WITH GRANT OPTION' : '';

  if (fam === 'mysql') {
    const targetDb = db === '*' ? '*' : quoteIdent(db, req.engineKey);
    const targetTbl = tbl === '*' ? '*' : quoteIdent(tbl, req.engineKey);
    statements.push(
      `${verb} ${privs.join(', ')} ON ${targetDb}.${targetTbl} ${prep} ${mysqlAccount}${grantOpt};`,
    );
    statements.push('FLUSH PRIVILEGES;');
  } else if (fam === 'postgres') {
    const schemaName = db === '*' ? 'public' : db;
    const qSchema = quoteIdent(schemaName, req.engineKey);
    const tablePrivs = privs.filter((p) => ['SELECT', 'INSERT', 'UPDATE', 'DELETE'].includes(p));
    const schemaPrivs = privs.filter((p) => ['CREATE'].includes(p));
    const execPrivs = privs.filter((p) => p === 'EXECUTE');
    const unsupportedOnPg = privs.filter((p) => ['ALTER', 'DROP', 'INDEX'].includes(p));

    if (req.mode === 'grant') {
      statements.push(`GRANT USAGE ON SCHEMA ${qSchema} TO ${qUser};`);
    }
    if (tablePrivs.length > 0) {
      const target =
        tbl === '*'
          ? `ALL TABLES IN SCHEMA ${qSchema}`
          : `TABLE ${qSchema}.${quoteIdent(tbl, req.engineKey)}`;
      statements.push(`${verb} ${tablePrivs.join(', ')} ON ${target} ${prep} ${qUser}${grantOpt};`);
    }
    if (schemaPrivs.length > 0) {
      statements.push(`${verb} CREATE ON SCHEMA ${qSchema} ${prep} ${qUser}${grantOpt};`);
    }
    if (execPrivs.length > 0) {
      statements.push(
        `${verb} EXECUTE ON ALL FUNCTIONS IN SCHEMA ${qSchema} ${prep} ${qUser}${grantOpt};`,
      );
    }
    if (unsupportedOnPg.length > 0) {
      warnings.push(
        `PostgreSQL / openGauss 中 ${unsupportedOnPg.join('/')} 属于对象所有者 (OWNER) 权限，已省略对象级 GRANT。`,
      );
    }
  } else if (fam === 'mssql') {
    if (db !== '*') {
      statements.push(`USE ${quoteIdent(db, req.engineKey)};`);
    }
    const mssqlPrivs = privs.filter((p) => p !== 'INDEX' && p !== 'CREATE' && p !== 'DROP');
    const dbPrivs = privs.filter((p) => p === 'CREATE' || p === 'ALTER' || p === 'EXECUTE');
    if (tbl !== '*' && mssqlPrivs.length > 0) {
      statements.push(
        `${verb} ${mssqlPrivs.join(', ')} ON OBJECT::${quoteIdent(tbl, req.engineKey)} ${prep} ${qUser}${grantOpt};`,
      );
    } else if (mssqlPrivs.length > 0 || dbPrivs.length > 0) {
      const combined = Array.from(new Set([...mssqlPrivs, ...dbPrivs]));
      statements.push(`${verb} ${combined.join(', ')} ${prep} ${qUser}${grantOpt};`);
    }
    if (privs.includes('DROP') || privs.includes('INDEX')) {
      warnings.push('SQL Server 中 DROP / INDEX 权限由对象 ALTER 权限或 db_ddladmin 角色控制。');
    }
  } else if (fam === 'oracle') {
    const objPrivs = privs.filter((p) => ['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'ALTER', 'INDEX'].includes(p));
    const sysPrivs: string[] = [];
    if (privs.includes('CREATE')) sysPrivs.push('CREATE TABLE');
    if (privs.includes('DROP')) sysPrivs.push('DROP ANY TABLE');
    if (privs.includes('EXECUTE')) sysPrivs.push('EXECUTE ANY PROCEDURE');

    if (tbl !== '*' && objPrivs.length > 0) {
      const target = db !== '*'
        ? `${quoteIdent(db, req.engineKey)}.${quoteIdent(tbl, req.engineKey)}`
        : quoteIdent(tbl, req.engineKey);
      statements.push(`${verb} ${objPrivs.join(', ')} ON ${target} ${prep} ${qUser}${grantOpt};`);
    } else if (objPrivs.length > 0) {
      const anyPrivs = objPrivs.map((p) => `${p} ANY TABLE`);
      statements.push(`${verb} ${anyPrivs.join(', ')} ${prep} ${qUser}${grantOpt};`);
    }
    if (sysPrivs.length > 0) {
      statements.push(`${verb} ${sysPrivs.join(', ')} ${prep} ${qUser}${grantOpt};`);
    }
  } else {
    statements.push(`${verb} ${privs.join(', ')} ON ${db}.${tbl} ${prep} ${qUser};`);
  }

  return { statements, warnings };
}

// ==================== 4. Whole-DB Schema Diff Client Fallback & Helpers ====================

export interface LocalDiffTableInput {
  name: string;
  comment?: string | null;
  columns: Array<{
    name: string;
    dataType: string;
    nullable: boolean;
    isPrimaryKey: boolean;
    defaultValue?: string | null;
    comment?: string | null;
  }>;
  indexes?: Array<{ name: string; unique: boolean; columns: string[]; indexType?: string | null }>;
  foreignKeys?: Array<{
    name: string;
    columnName: string;
    referencedTable: string;
    referencedColumn: string;
    onDelete?: string | null;
    onUpdate?: string | null;
  }>;
}

export interface LocalTableSchemaDiffSummary {
  tableName: string;
  status: 'only_source' | 'only_target' | 'different' | 'identical';
  addedColumns: string[];
  removedColumns: string[];
  modifiedColumns: string[];
  indexChanges: string[];
  fkChanges: string[];
  syncStatements: string[];
}

export interface LocalWholeDbDiffResult {
  sourceDb: string;
  targetDb: string;
  totalTables: number;
  onlySourceCount: number;
  onlyTargetCount: number;
  differentCount: number;
  identicalCount: number;
  tables: LocalTableSchemaDiffSummary[];
  orderedSyncStatements: string[];
  warnings: string[];
}

export function buildLocalWholeDbDiffPreview(opts: {
  sourceDb: string;
  targetDb: string;
  sourceTables: LocalDiffTableInput[];
  targetTables: LocalDiffTableInput[];
  targetEngineKey: string;
  includeIndexes?: boolean;
  includeForeignKeys?: boolean;
}): LocalWholeDbDiffResult {
  const engineKey = opts.targetEngineKey || 'mysql';
  const fam = detectDialectFamily(engineKey);
  const q = (id: string) => quoteIdent(id, engineKey);
  const includeIndexes = opts.includeIndexes !== false;
  const includeForeignKeys = opts.includeForeignKeys !== false;

  const srcMap = new Map(opts.sourceTables.map((t) => [t.name.toLowerCase(), t]));
  const tgtMap = new Map(opts.targetTables.map((t) => [t.name.toLowerCase(), t]));
  const allNames = Array.from(
    new Set([
      ...opts.sourceTables.map((t) => t.name),
      ...opts.targetTables.map((t) => t.name),
    ]),
  );

  // Topological order based on source FKs
  const allSrcFks: Array<{ fromTable: string; toTable: string }> = [];
  for (const st of opts.sourceTables) {
    for (const fk of st.foreignKeys ?? []) {
      allSrcFks.push({ fromTable: st.name, toTable: fk.referencedTable });
    }
  }
  const topo = topologicalSortTables(allNames, includeForeignKeys ? allSrcFks : []);

  const summaries: LocalTableSchemaDiffSummary[] = [];
  const orderedSyncStatements: string[] = [];
  const warnings: string[] = [];
  let onlySourceCount = 0;
  let onlyTargetCount = 0;
  let differentCount = 0;
  let identicalCount = 0;

  for (const tblName of topo.ordered) {
    const src = srcMap.get(tblName.toLowerCase());
    const tgt = tgtMap.get(tblName.toLowerCase());
    const qualTarget = qualifyTableName(opts.targetDb, tblName, engineKey);

    if (src && !tgt) {
      onlySourceCount += 1;
      const createSql = buildFullCreateTableDdl(
        {
          dbName: opts.targetDb,
          tableName: src.name,
          columns: src.columns.map((c) => ({
            name: c.name,
            dataType: c.dataType,
            nullable: c.nullable,
            primaryKey: c.isPrimaryKey,
            defaultValue: c.defaultValue ?? '',
            comment: c.comment ?? '',
          })),
          indexes: includeIndexes
            ? (src.indexes ?? [])
                .filter((i) => i.name.toUpperCase() !== 'PRIMARY' && i.indexType?.toUpperCase() !== 'PRIMARY')
                .map((i) => ({
                  name: i.name,
                  indexKind: i.unique ? 'UNIQUE' : 'NORMAL',
                  columns: i.columns.join(', '),
                }))
            : [],
          foreignKeys: includeForeignKeys
            ? (src.foreignKeys ?? []).map((fk) => ({
                name: fk.name,
                columns: fk.columnName,
                refTable: fk.referencedTable,
                refColumns: fk.referencedColumn,
                onDelete: (fk.onDelete as FkCascadeAction) || 'RESTRICT',
                onUpdate: (fk.onUpdate as FkCascadeAction) || 'RESTRICT',
              }))
            : [],
          checks: [],
          triggers: [],
          options: { comment: src.comment ?? '' },
        },
        engineKey,
      );
      const stmts = splitDdlStatements(createSql).map((s) => `${s};`);
      summaries.push({
        tableName: src.name,
        status: 'only_source',
        addedColumns: src.columns.map((c) => c.name),
        removedColumns: [],
        modifiedColumns: [],
        indexChanges: includeIndexes ? (src.indexes ?? []).map((i) => `+ 索引 ${i.name}`) : [],
        fkChanges: includeForeignKeys ? (src.foreignKeys ?? []).map((f) => `+ 外键 ${f.name}`) : [],
        syncStatements: stmts,
      });
      orderedSyncStatements.push(...stmts);
      continue;
    }

    if (!src && tgt) {
      onlyTargetCount += 1;
      const dropStmt = `DROP TABLE IF EXISTS ${qualTarget};`;
      summaries.push({
        tableName: tgt.name,
        status: 'only_target',
        addedColumns: [],
        removedColumns: tgt.columns.map((c) => c.name),
        modifiedColumns: [],
        indexChanges: [],
        fkChanges: [],
        syncStatements: [dropStmt],
      });
      warnings.push(`目标库多出数据表 ${tgt.name}，同步脚本包含 DROP TABLE（默认建议谨慎核对）。`);
      orderedSyncStatements.push(dropStmt);
      continue;
    }

    if (!src || !tgt) continue;

    // Both exist -> compare columns, indexes, FKs
    const addedColumns: string[] = [];
    const removedColumns: string[] = [];
    const modifiedColumns: string[] = [];
    const indexChanges: string[] = [];
    const fkChanges: string[] = [];
    const tableStmts: string[] = [];

    const tgtCols = new Map(tgt.columns.map((c) => [c.name.toLowerCase(), c]));
    const seenTgt = new Set<string>();

    for (const sc of src.columns) {
      const tc = tgtCols.get(sc.name.toLowerCase());
      if (!tc) {
        addedColumns.push(`${sc.name} (${sc.dataType})`);
        tableStmts.push(
          `ALTER TABLE ${qualTarget} ADD COLUMN ${buildAlterColumnFragment(
            {
              name: sc.name,
              dataType: sc.dataType,
              nullable: sc.nullable,
              defaultValue: sc.defaultValue ?? '',
              comment: sc.comment ?? '',
            },
            engineKey,
          )};`,
        );
        continue;
      }
      seenTgt.add(sc.name.toLowerCase());
      const diffs: string[] = [];
      if (sc.dataType.trim().toLowerCase() !== tc.dataType.trim().toLowerCase()) {
        diffs.push(`${tc.dataType} -> ${sc.dataType}`);
      }
      if (sc.nullable !== tc.nullable) {
        diffs.push(`${tc.nullable ? 'NULL' : 'NOT NULL'} -> ${sc.nullable ? 'NULL' : 'NOT NULL'}`);
      }
      if (normDefault(sc.defaultValue) !== normDefault(tc.defaultValue)) {
        diffs.push(`DEFAULT ${tc.defaultValue ?? '无'} -> ${sc.defaultValue ?? '无'}`);
      }
      if (diffs.length > 0) {
        modifiedColumns.push(`${sc.name}: ${diffs.join(', ')}`);
        if (fam === 'mysql') {
          tableStmts.push(
            `ALTER TABLE ${qualTarget} MODIFY COLUMN ${buildAlterColumnFragment(
              {
                name: sc.name,
                dataType: sc.dataType,
                nullable: sc.nullable,
                defaultValue: sc.defaultValue ?? '',
                comment: sc.comment ?? '',
              },
              engineKey,
            )};`,
          );
        } else if (fam === 'postgres') {
          tableStmts.push(`ALTER TABLE ${qualTarget} ALTER COLUMN ${q(sc.name)} TYPE ${sc.dataType};`);
          tableStmts.push(
            `ALTER TABLE ${qualTarget} ALTER COLUMN ${q(sc.name)} ${sc.nullable ? 'DROP NOT NULL' : 'SET NOT NULL'};`,
          );
        } else {
          tableStmts.push(`ALTER TABLE ${qualTarget} ALTER COLUMN ${q(sc.name)} TYPE ${sc.dataType};`);
        }
      }
    }

    for (const tc of tgt.columns) {
      if (!seenTgt.has(tc.name.toLowerCase())) {
        removedColumns.push(tc.name);
        tableStmts.push(`ALTER TABLE ${qualTarget} DROP COLUMN ${q(tc.name)};`);
      }
    }

    if (includeIndexes) {
      const isPk = (i: { name: string; indexType?: string | null }) =>
        i.name.toUpperCase() === 'PRIMARY' || i.indexType?.toUpperCase() === 'PRIMARY';
      const srcIdx = (src.indexes ?? []).filter((i) => !isPk(i));
      const tgtIdx = (tgt.indexes ?? []).filter((i) => !isPk(i));
      const tgtIdxMap = new Map(tgtIdx.map((i) => [i.name.toLowerCase(), i]));
      const seenIdx = new Set<string>();
      for (const si of srcIdx) {
        const ti = tgtIdxMap.get(si.name.toLowerCase());
        if (!ti) {
          indexChanges.push(`+ ${si.unique ? 'UNIQUE ' : ''}INDEX ${si.name} (${si.columns.join(', ')})`);
          const kw = si.unique ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
          tableStmts.push(`${kw} ${q(si.name)} ON ${qualTarget} (${si.columns.map(q).join(', ')});`);
        } else {
          seenIdx.add(si.name.toLowerCase());
          if (si.unique !== ti.unique || si.columns.join(',').toLowerCase() !== ti.columns.join(',').toLowerCase()) {
            indexChanges.push(`~ INDEX ${si.name} (${ti.columns.join(',')} -> ${si.columns.join(',')})`);
            tableStmts.push(
              fam === 'mysql'
                ? `ALTER TABLE ${qualTarget} DROP INDEX ${q(si.name)};`
                : `DROP INDEX ${q(si.name)};`,
            );
            const kw = si.unique ? 'CREATE UNIQUE INDEX' : 'CREATE INDEX';
            tableStmts.push(`${kw} ${q(si.name)} ON ${qualTarget} (${si.columns.map(q).join(', ')});`);
          }
        }
      }
      for (const ti of tgtIdx) {
        if (!seenIdx.has(ti.name.toLowerCase())) {
          indexChanges.push(`- INDEX ${ti.name}`);
          tableStmts.push(
            fam === 'mysql'
              ? `ALTER TABLE ${qualTarget} DROP INDEX ${q(ti.name)};`
              : `DROP INDEX ${q(ti.name)};`,
          );
        }
      }
    }

    if (includeForeignKeys) {
      const srcFks = src.foreignKeys ?? [];
      const tgtFks = tgt.foreignKeys ?? [];
      const tgtFkMap = new Map(tgtFks.map((f) => [f.name.toLowerCase(), f]));
      const seenFk = new Set<string>();
      for (const sf of srcFks) {
        const tf = tgtFkMap.get(sf.name.toLowerCase());
        if (!tf) {
          fkChanges.push(`+ FK ${sf.name} (${sf.columnName} -> ${sf.referencedTable}.${sf.referencedColumn})`);
          const refQual = qualifyTableName(opts.targetDb, sf.referencedTable, engineKey);
          tableStmts.push(
            `ALTER TABLE ${qualTarget} ADD CONSTRAINT ${q(sf.name)} FOREIGN KEY (${q(sf.columnName)}) REFERENCES ${refQual} (${q(sf.referencedColumn)});`,
          );
        } else {
          seenFk.add(sf.name.toLowerCase());
        }
      }
      for (const tf of tgtFks) {
        if (!seenFk.has(tf.name.toLowerCase())) {
          fkChanges.push(`- FK ${tf.name}`);
          tableStmts.push(
            fam === 'mysql'
              ? `ALTER TABLE ${qualTarget} DROP FOREIGN KEY ${q(tf.name)};`
              : `ALTER TABLE ${qualTarget} DROP CONSTRAINT ${q(tf.name)};`,
          );
        }
      }
    }

    const isDiff =
      addedColumns.length > 0 ||
      removedColumns.length > 0 ||
      modifiedColumns.length > 0 ||
      indexChanges.length > 0 ||
      fkChanges.length > 0;

    if (isDiff) {
      differentCount += 1;
      summaries.push({
        tableName: src.name,
        status: 'different',
        addedColumns,
        removedColumns,
        modifiedColumns,
        indexChanges,
        fkChanges,
        syncStatements: tableStmts,
      });
      orderedSyncStatements.push(...tableStmts);
    } else {
      identicalCount += 1;
      summaries.push({
        tableName: src.name,
        status: 'identical',
        addedColumns: [],
        removedColumns: [],
        modifiedColumns: [],
        indexChanges: [],
        fkChanges: [],
        syncStatements: [],
      });
    }
  }

  return {
    sourceDb: opts.sourceDb,
    targetDb: opts.targetDb,
    totalTables: summaries.length,
    onlySourceCount,
    onlyTargetCount,
    differentCount,
    identicalCount,
    tables: summaries,
    orderedSyncStatements,
    warnings,
  };
}

// ==================== 5. Find In Database Locate SQL & Tree Drag / Routine Helpers ====================

export function buildFindInDatabaseLocateSql(opts: {
  dbName?: string;
  tableName: string;
  columnName: string;
  matchedValue: string;
  primaryKeyWhere?: string | null;
  engineKey: string;
}): { sql: string; whereClause: string } {
  const qualTbl = qualifyTableName(opts.dbName, opts.tableName, opts.engineKey);
  const q = (id: string) => quoteIdent(id, opts.engineKey);
  const pkWhere = (opts.primaryKeyWhere ?? '').trim().replace(/^WHERE\s+/i, '');
  const whereExpr =
    pkWhere || `${q(opts.columnName)} = ${quoteStringLiteral(opts.matchedValue)}`;
  const whereClause = `WHERE ${whereExpr}`;
  const fam = detectDialectFamily(opts.engineKey);
  let sql: string;
  if (fam === 'mssql') {
    sql = `SELECT TOP 100 * FROM ${qualTbl} ${whereClause};`;
  } else if (fam === 'oracle') {
    sql = `SELECT * FROM ${qualTbl} ${whereClause} FETCH FIRST 100 ROWS ONLY;`;
  } else {
    sql = `SELECT * FROM ${qualTbl} ${whereClause} LIMIT 100;`;
  }
  return { sql, whereClause };
}

export interface DbObjectDragPayload {
  kind: 'table' | 'column';
  table: string;
  column?: string;
  dbName: string;
  engineKey: string;
}

export const PACER_DB_OBJECT_MIME = 'application/x-pacer-db-object';

export function buildDbObjectDragPayload(opts: DbObjectDragPayload): {
  mime: string;
  json: string;
  plainText: string;
} {
  const payload: DbObjectDragPayload = {
    kind: opts.kind,
    table: opts.table,
    ...(opts.kind === 'column' && opts.column ? { column: opts.column } : {}),
    dbName: opts.dbName,
    engineKey: opts.engineKey,
  };
  return {
    mime: PACER_DB_OBJECT_MIME,
    json: JSON.stringify(payload),
    plainText: opts.kind === 'column' && opts.column ? opts.column : opts.table,
  };
}

export function parseDbObjectDragPayload(raw: string): DbObjectDragPayload | null {
  try {
    const parsed = JSON.parse(raw) as Partial<DbObjectDragPayload>;
    if ((parsed.kind !== 'table' && parsed.kind !== 'column') || !parsed.table) {
      return null;
    }
    return {
      kind: parsed.kind,
      table: String(parsed.table),
      column: parsed.column ? String(parsed.column) : undefined,
      dbName: String(parsed.dbName ?? ''),
      engineKey: String(parsed.engineKey ?? 'mysql'),
    };
  } catch {
    return null;
  }
}

export function buildRoutineCallTemplate(opts: {
  name: string;
  kind: string;
  dbName?: string;
  engineKey: string;
  definition?: string | null;
}): string {
  const fam = detectDialectFamily(opts.engineKey);
  const qual = qualifyTableName(opts.dbName, opts.name, opts.engineKey);
  const isFunc = opts.kind.toUpperCase().includes('FUNC');

  // Best-effort parameter hint extraction from routine definition signature
  let paramPlaceholder = '';
  if (opts.definition) {
    const m = opts.definition.match(/\(([^)]{1,240})\)/);
    if (m && m[1].trim()) {
      const params = m[1]
        .split(',')
        .map((p) => p.trim())
        .filter(Boolean)
        .slice(0, 8)
        .map((p, idx) => {
          const tokens = p.replace(/^(?:IN|OUT|INOUT)\s+/i, '').split(/\s+/);
          const pName = tokens[0]?.replace(/^[`@":]+/, '') || `arg${idx + 1}`;
          return `:${pName}`;
        });
      paramPlaceholder = params.join(', ');
    }
  }

  if (isFunc) {
    if (fam === 'oracle') {
      return `SELECT ${qual}(${paramPlaceholder}) FROM DUAL;`;
    }
    return `SELECT ${qual}(${paramPlaceholder});`;
  }

  if (fam === 'mssql') {
    return `EXEC ${qual}${paramPlaceholder ? ` ${paramPlaceholder}` : ''};`;
  }
  if (fam === 'oracle') {
    return `BEGIN\n  ${qual}(${paramPlaceholder});\nEND;`;
  }
  return `CALL ${qual}(${paramPlaceholder});`;
}

export function resolveProfileColorTag(profile: {
  color?: string | null;
  colorTag?: string | null;
  tags?: string[];
  mode?: { config?: Record<string, unknown> | unknown };
}): string | null {
  const directTag = profile.colorTag?.trim();
  if (directTag) return directTag;
  const directColor = profile.color?.trim();
  if (directColor) return directColor;
  const cfg = profile.mode?.config as Record<string, unknown> | undefined;
  if (cfg && typeof cfg.colorTag === 'string' && cfg.colorTag.trim()) {
    return cfg.colorTag.trim();
  }
  const nestedDirect = cfg?.direct as Record<string, unknown> | undefined;
  if (nestedDirect && typeof nestedDirect.colorTag === 'string' && nestedDirect.colorTag.trim()) {
    return nestedDirect.colorTag.trim();
  }
  const tagColor = profile.tags?.find((t) => /^color:/i.test(t));
  if (tagColor) {
    const val = tagColor.slice(6).trim();
    if (val) return val;
  }
  return null;
}

export function formatApproxRowCount(rows?: number | null): string {
  if (rows === null || rows === undefined || !Number.isFinite(rows)) return '';
  if (rows >= 100_000_000) return `${(rows / 100_000_000).toFixed(1)}亿`;
  if (rows >= 10_000) return `${(rows / 10_000).toFixed(1)}万`;
  return rows.toLocaleString('en-US');
}
