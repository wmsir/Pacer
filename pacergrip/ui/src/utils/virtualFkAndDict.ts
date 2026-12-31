// Pure ResultGrid Pro utilities: Virtual Foreign Keys, Comment Enum Dictionaries,
// Code/ORM Data Extractors, Conditional Formatting, Invisible Whitespace Inspector,
// Multi-Column Priority Sorting, Horizontal Column Windowing, and Auto-Fit Sizing.
// Dependency-free so both bundled UI builds and direct Node test execution work identically.

// ==================== 1. Virtual Foreign Key Store & Relation Resolver ====================

export const VIRTUAL_FK_STORAGE_KEY = 'pacer.virtualFks.v1';
export const COLUMN_ENUM_DICT_STORAGE_KEY = 'pacer.columnEnumDicts.v1';
export const VIRTUAL_FK_DICT_UPDATED_EVENT = 'pacer:virtual-fk-dict-updated';

export interface VirtualFkRule {
  id: string;
  /** Exact table name, '*' wildcard, or glob pattern like 'order_*'. */
  sourceTablePattern: string;
  sourceColumn: string;
  targetTable: string;
  targetColumn: string;
  enabled: boolean;
  note?: string;
}

export interface ForeignKeyLike {
  name?: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
  onDelete?: string | null;
  onUpdate?: string | null;
}

export type RelationOrigin = 'physical' | 'virtual' | 'convention';

export interface ChildTableRelation {
  childTable: string;
  childColumn: string;
  masterColumn: string;
  origin: RelationOrigin;
  ruleId?: string;
  note?: string;
}

export interface ResolvedParentFk {
  name: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
  origin: RelationOrigin;
  note?: string;
}

export interface StorageReadLike {
  getItem: (key: string) => string | null;
}

export interface StorageWriteLike {
  setItem: (key: string, value: string) => void;
}

function getDefaultStorage(): Storage | null {
  try {
    if (typeof localStorage !== 'undefined') return localStorage;
  } catch {
    // Ignore restricted storage environments
  }
  return null;
}

function emitVirtualFkDictUpdated(): void {
  try {
    if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
      window.dispatchEvent(new CustomEvent(VIRTUAL_FK_DICT_UPDATED_EVENT));
    }
  } catch {
    // Ignore non-DOM test environments
  }
}

export function stripTableQualifier(rawName: string | null | undefined): string {
  if (!rawName) return '';
  let s = rawName.trim();
  if (!s) return '';
  if (s.includes('::')) {
    s = s.split('::').pop() ?? s;
  }
  if (s.includes(':')) {
    s = s.split(':').pop() ?? s;
  }
  if (s.includes('.')) {
    s = s.split('.').pop() ?? s;
  }
  return s.replace(/^[`"\[]|[`"\]]$/g, '').trim();
}

export function matchesTablePattern(tableName: string, pattern: string): boolean {
  const cleanTable = stripTableQualifier(tableName).toLowerCase();
  const cleanPat = stripTableQualifier(pattern).toLowerCase();
  if (!cleanTable || !cleanPat) return false;
  if (cleanPat === '*') return true;
  if (!cleanPat.includes('*')) return cleanTable === cleanPat;
  const escaped = cleanPat.replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
  return new RegExp(`^${escaped}$`, 'i').test(cleanTable);
}

function sanitizeVirtualFkRule(raw: unknown): VirtualFkRule | null {
  if (!raw || typeof raw !== 'object') return null;
  const obj = raw as Record<string, unknown>;
  const sourceTablePattern = String(obj.sourceTablePattern ?? '').trim();
  const sourceColumn = String(obj.sourceColumn ?? '').trim();
  const targetTable = String(obj.targetTable ?? '').trim();
  const targetColumn = String(obj.targetColumn ?? '').trim();
  if (!sourceTablePattern || !sourceColumn || !targetTable || !targetColumn) return null;
  const id =
    typeof obj.id === 'string' && obj.id.trim()
      ? obj.id.trim()
      : `vfk-${sourceTablePattern}-${sourceColumn}-${targetTable}-${targetColumn}`;
  const note = typeof obj.note === 'string' && obj.note.trim() ? obj.note.trim() : undefined;
  return {
    id,
    sourceTablePattern,
    sourceColumn,
    targetTable,
    targetColumn,
    enabled: obj.enabled !== false,
    ...(note ? { note } : {}),
  };
}

export function loadVirtualFkRules(storage?: StorageReadLike | null): VirtualFkRule[] {
  const store = storage === undefined ? getDefaultStorage() : storage;
  if (!store) return [];
  try {
    const raw = store.getItem(VIRTUAL_FK_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    const out: VirtualFkRule[] = [];
    for (const item of parsed) {
      const clean = sanitizeVirtualFkRule(item);
      if (clean) out.push(clean);
    }
    return out;
  } catch {
    return [];
  }
}

export function saveVirtualFkRules(
  rules: VirtualFkRule[],
  storage?: StorageWriteLike | null,
): VirtualFkRule[] {
  const clean: VirtualFkRule[] = [];
  for (const item of rules) {
    const normalized = sanitizeVirtualFkRule(item);
    if (normalized) clean.push(normalized);
  }
  const store = storage === undefined ? getDefaultStorage() : storage;
  if (store) {
    try {
      store.setItem(VIRTUAL_FK_STORAGE_KEY, JSON.stringify(clean));
    } catch {
      // Ignore storage quota errors
    }
  }
  emitVirtualFkDictUpdated();
  return clean;
}

export function upsertVirtualFkRule(
  rule: Omit<VirtualFkRule, 'id'> & { id?: string },
  storage?: (StorageReadLike & StorageWriteLike) | null,
): VirtualFkRule[] {
  const current = loadVirtualFkRules(storage);
  const id =
    rule.id?.trim() || `vfk-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
  const nextItem = sanitizeVirtualFkRule({ ...rule, id });
  if (!nextItem) return current;
  const idx = current.findIndex((r) => r.id === id);
  const next = idx >= 0 ? current.map((r, i) => (i === idx ? nextItem : r)) : [nextItem, ...current];
  return saveVirtualFkRules(next, storage);
}

export function deleteVirtualFkRule(
  id: string,
  storage?: (StorageReadLike & StorageWriteLike) | null,
): VirtualFkRule[] {
  const current = loadVirtualFkRules(storage);
  return saveVirtualFkRules(
    current.filter((r) => r.id !== id),
    storage,
  );
}

export function deriveTableSingularStems(tableName: string): string[] {
  const bare = stripTableQualifier(tableName).toLowerCase();
  if (!bare) return [];
  const stems = new Set<string>();

  const addVariants = (name: string) => {
    if (!name) return;
    stems.add(name);
    if (name.endsWith('ies') && name.length > 4) {
      stems.add(`${name.slice(0, -3)}y`);
    } else if (/(?:ses|xes|zes|ches|shes)$/.test(name) && name.length > 4) {
      stems.add(name.slice(0, -2));
    } else if (name.endsWith('s') && !name.endsWith('ss') && name.length > 2) {
      stems.add(name.slice(0, -1));
    }
  };

  addVariants(bare);

  // Also strip common business prefixes like t_, tb_, tbl_, sys_, biz_, prp_
  const prefixMatch = bare.match(/^(?:t|tb|tbl|sys|biz|ods|dwd|dws|dim|prp)_(.+)$/);
  if (prefixMatch && prefixMatch[1].length >= 2) {
    addVariants(prefixMatch[1]);
  }

  return [...stems];
}

function normalizeTableColumnsLookup(
  columnsByTable?: Record<string, ReadonlyArray<string | { name: string }>>,
): Map<string, string[]> {
  const map = new Map<string, string[]>();
  if (!columnsByTable) return map;
  for (const [key, cols] of Object.entries(columnsByTable)) {
    const bare = stripTableQualifier(key).toLowerCase();
    if (!bare || !Array.isArray(cols)) continue;
    const names = cols
      .map((c) => (typeof c === 'string' ? c.trim() : String(c?.name ?? '').trim()))
      .filter(Boolean);
    if (names.length > 0) {
      map.set(bare, names);
    }
  }
  return map;
}

export function resolveChildRelationsForTable(
  masterTable: string,
  availableTables: string[],
  allForeignKeysByTable: Record<string, ForeignKeyLike[]> = {},
  virtualRules: VirtualFkRule[] = [],
  columnsByTable?: Record<string, ReadonlyArray<string | { name: string }>>,
): ChildTableRelation[] {
  const masterBare = stripTableQualifier(masterTable);
  const masterLower = masterBare.toLowerCase();
  if (!masterLower) return [];

  const availableByLower = new Map<string, string>();
  for (const t of availableTables) {
    const bare = stripTableQualifier(t);
    if (bare && !availableByLower.has(bare.toLowerCase())) {
      availableByLower.set(bare.toLowerCase(), bare);
    }
  }

  const colLookup = normalizeTableColumnsLookup(columnsByTable);
  const seen = new Set<string>();
  const out: ChildTableRelation[] = [];

  const pushUnique = (rel: ChildTableRelation) => {
    const childBare = stripTableQualifier(rel.childTable);
    if (!childBare || !rel.childColumn || !rel.masterColumn) return;
    const canonicalChild = availableByLower.get(childBare.toLowerCase()) ?? childBare;
    const dedupKey = `${canonicalChild.toLowerCase()}|${rel.childColumn.toLowerCase()}|${rel.masterColumn.toLowerCase()}`;
    if (seen.has(dedupKey)) return;
    seen.add(dedupKey);
    out.push({
      ...rel,
      childTable: canonicalChild,
    });
  };

  // 1. Physical Foreign Keys pointing TO masterTable
  for (const [tableKey, fkList] of Object.entries(allForeignKeysByTable || {})) {
    if (!Array.isArray(fkList)) continue;
    const childBare = stripTableQualifier(tableKey);
    if (!childBare) continue;
    for (const fk of fkList) {
      const refBare = stripTableQualifier(fk.referencedTable).toLowerCase();
      if (refBare === masterLower) {
        pushUnique({
          childTable: childBare,
          childColumn: fk.columnName,
          masterColumn: fk.referencedColumn || 'id',
          origin: 'physical',
        });
      }
    }
  }

  // 2. Virtual Foreign Key Rules targeting masterTable
  const WILDCARD_MAX_CANDIDATES = 25;
  for (const rule of virtualRules) {
    if (!rule.enabled) continue;
    const targetBare = stripTableQualifier(rule.targetTable).toLowerCase();
    if (targetBare !== masterLower) continue;

    const pattern = rule.sourceTablePattern.trim();
    if (!pattern.includes('*')) {
      pushUnique({
        childTable: stripTableQualifier(pattern),
        childColumn: rule.sourceColumn,
        masterColumn: rule.targetColumn,
        origin: 'virtual',
        ruleId: rule.id,
        note: rule.note,
      });
      continue;
    }

    let addedForRule = 0;
    const candidates = availableTables.length > 0 ? [...availableByLower.values()] : [];
    for (const cand of candidates) {
      const candLower = cand.toLowerCase();
      if (candLower === masterLower) continue;
      if (!matchesTablePattern(cand, pattern)) continue;
      const candCols = colLookup.get(candLower);
      if (candCols) {
        const matchedCol = candCols.find(
          (c) => c.toLowerCase() === rule.sourceColumn.toLowerCase(),
        );
        if (!matchedCol) continue;
        pushUnique({
          childTable: cand,
          childColumn: matchedCol,
          masterColumn: rule.targetColumn,
          origin: 'virtual',
          ruleId: rule.id,
          note: rule.note,
        });
      } else {
        if (pattern === '*' && addedForRule >= WILDCARD_MAX_CANDIDATES) continue;
        pushUnique({
          childTable: cand,
          childColumn: rule.sourceColumn,
          masterColumn: rule.targetColumn,
          origin: 'virtual',
          ruleId: rule.id,
          note: rule.note,
        });
        addedForRule += 1;
      }
    }
  }

  // 3. Naming Convention discovery (<singular>_id in columnsByTable or child prefix tables)
  const stems = deriveTableSingularStems(masterBare);
  const expectedFkCols = new Set<string>();
  for (const stem of stems) {
    expectedFkCols.add(`${stem}_id`);
  }
  const primaryStem = stems[1] ?? stems[0] ?? masterLower;

  for (const cand of availableByLower.values()) {
    const candLower = cand.toLowerCase();
    if (candLower === masterLower) continue;
    const candCols = colLookup.get(candLower);
    if (candCols && candCols.length > 0) {
      const matchedCol = candCols.find((c) => expectedFkCols.has(c.toLowerCase()));
      if (matchedCol) {
        pushUnique({
          childTable: cand,
          childColumn: matchedCol,
          masterColumn: 'id',
          origin: 'convention',
        });
      }
      continue;
    }

    // Without preloaded column metadata for cand, match clear child naming patterns like order_items / orders_log
    const isPrefixedChild = stems.some(
      (stem) =>
        stem.length >= 2 &&
        (candLower.startsWith(`${stem}_`) || candLower.startsWith(`${masterLower}_`)),
    );
    if (isPrefixedChild) {
      pushUnique({
        childTable: cand,
        childColumn: `${primaryStem}_id`,
        masterColumn: 'id',
        origin: 'convention',
      });
    }
  }

  return out;
}

export function resolveParentFkForColumn(
  sourceTable: string,
  columnName: string,
  physicalFks: ForeignKeyLike[] = [],
  virtualRules: VirtualFkRule[] = [],
  availableTables: string[] = [],
): ResolvedParentFk | null {
  const colLower = columnName.trim().toLowerCase();
  if (!colLower) return null;

  // 1. Physical FK
  const phys = physicalFks.find((fk) => fk.columnName.trim().toLowerCase() === colLower);
  if (phys) {
    return {
      name: phys.name || `fk_${columnName}`,
      columnName: phys.columnName,
      referencedTable: stripTableQualifier(phys.referencedTable),
      referencedColumn: phys.referencedColumn,
      origin: 'physical',
    };
  }

  // 2. Virtual FK (exact table pattern wins over wildcard '*')
  const matchingVirtual = virtualRules
    .filter(
      (r) =>
        r.enabled &&
        r.sourceColumn.trim().toLowerCase() === colLower &&
        matchesTablePattern(sourceTable || '*', r.sourceTablePattern),
    )
    .sort((a, b) => {
      const score = (p: string) => (p.trim() === '*' ? 2 : p.includes('*') ? 1 : 0);
      return score(a.sourceTablePattern) - score(b.sourceTablePattern);
    });

  if (matchingVirtual.length > 0) {
    const best = matchingVirtual[0];
    return {
      name: `vfk_${best.id}`,
      columnName,
      referencedTable: stripTableQualifier(best.targetTable),
      referencedColumn: best.targetColumn,
      origin: 'virtual',
      note: best.note,
    };
  }

  // 3. Naming Convention (<stem>_id -> <stem> / <stem>s / <stem>es / <stem>ies)
  if (colLower.endsWith('_id') && colLower.length > 3 && availableTables.length > 0) {
    const stem = colLower.slice(0, -3);
    const sourceLower = stripTableQualifier(sourceTable).toLowerCase();
    const candidates = new Set<string>([
      stem,
      `${stem}s`,
      `${stem}es`,
      stem.endsWith('y') ? `${stem.slice(0, -1)}ies` : `${stem}s`,
    ]);
    for (const t of availableTables) {
      const bare = stripTableQualifier(t);
      const bareLower = bare.toLowerCase();
      if (!bareLower || bareLower === sourceLower) continue;
      const tStems = deriveTableSingularStems(bare);
      if (candidates.has(bareLower) || tStems.includes(stem)) {
        return {
          name: `conv_${columnName}`,
          columnName,
          referencedTable: bare,
          referencedColumn: 'id',
          origin: 'convention',
        };
      }
    }
  }

  return null;
}

// ==================== 2. Column Comment Enum Dictionary Parser & Overrides ====================

export interface EnumDictEntry {
  code: string;
  label: string;
}

export interface ColumnEnumDictOverride {
  id: string;
  /** Exact table name or '*' wildcard. */
  tablePattern: string;
  columnName: string;
  entries: EnumDictEntry[];
  enabled: boolean;
  note?: string;
}

function sanitizeEnumEntries(entries: unknown): EnumDictEntry[] {
  if (!Array.isArray(entries)) return [];
  const seen = new Set<string>();
  const out: EnumDictEntry[] = [];
  for (const item of entries) {
    if (!item || typeof item !== 'object') continue;
    const obj = item as Record<string, unknown>;
    const code = String(obj.code ?? '').trim();
    const label = String(obj.label ?? '').trim();
    if (!code || !label || seen.has(code)) continue;
    seen.add(code);
    out.push({ code, label });
  }
  return out;
}

function sanitizeEnumDictOverride(raw: unknown): ColumnEnumDictOverride | null {
  if (!raw || typeof raw !== 'object') return null;
  const obj = raw as Record<string, unknown>;
  const tablePattern = String(obj.tablePattern ?? '*').trim() || '*';
  const columnName = String(obj.columnName ?? '').trim();
  const entries = sanitizeEnumEntries(obj.entries);
  if (!columnName || entries.length === 0) return null;
  const id =
    typeof obj.id === 'string' && obj.id.trim()
      ? obj.id.trim()
      : `dict-${tablePattern}-${columnName}`;
  const note = typeof obj.note === 'string' && obj.note.trim() ? obj.note.trim() : undefined;
  return {
    id,
    tablePattern,
    columnName,
    entries,
    enabled: obj.enabled !== false,
    ...(note ? { note } : {}),
  };
}

export function loadColumnEnumDictOverrides(
  storage?: StorageReadLike | null,
): ColumnEnumDictOverride[] {
  const store = storage === undefined ? getDefaultStorage() : storage;
  if (!store) return [];
  try {
    const raw = store.getItem(COLUMN_ENUM_DICT_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    const out: ColumnEnumDictOverride[] = [];
    for (const item of parsed) {
      const clean = sanitizeEnumDictOverride(item);
      if (clean) out.push(clean);
    }
    return out;
  } catch {
    return [];
  }
}

export function saveColumnEnumDictOverrides(
  overrides: ColumnEnumDictOverride[],
  storage?: StorageWriteLike | null,
): ColumnEnumDictOverride[] {
  const clean: ColumnEnumDictOverride[] = [];
  for (const item of overrides) {
    const normalized = sanitizeEnumDictOverride(item);
    if (normalized) clean.push(normalized);
  }
  const store = storage === undefined ? getDefaultStorage() : storage;
  if (store) {
    try {
      store.setItem(COLUMN_ENUM_DICT_STORAGE_KEY, JSON.stringify(clean));
    } catch {
      // Ignore storage quota errors
    }
  }
  emitVirtualFkDictUpdated();
  return clean;
}

const DATE_LIKE_RE = /^(?:19|20)\d{2}[-/]\d{1,2}(?:[-/]\d{1,2})?$/;

function isValidEnumPair(code: string, label: string): boolean {
  const c = code.trim();
  const l = label.trim();
  if (!c || !l || c.length > 24 || l.length > 48) return false;
  if (/^\d+$/.test(l)) return false;
  if (DATE_LIKE_RE.test(`${c}-${l}`)) return false;
  if (/^(?:http|https|ftp)$/i.test(c) && l.startsWith('//')) return false;
  return true;
}

function cleanEnumLabel(raw: string): string {
  return raw
    .trim()
    .replace(/^['"`]+|['"`]+$/g, '')
    .replace(/[)）\]】。.]+$/, '')
    .trim();
}

function parseDelimitedEnumSegment(seg: string): EnumDictEntry[] {
  const parts = seg
    .split(/[,，;；/|\r\n、]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (parts.length < 2) return [];

  const entries: EnumDictEntry[] = [];
  const seen = new Set<string>();
  const pairRe =
    /^[\[\(（【]?([A-Za-z0-9_+-]{1,24})[\]\)）】]?\s*(?:=>|->|[:：=\-—–])\s*(.+)$/;
  const bracketRe = /^[\[【]([A-Za-z0-9_+-]{1,24})[\]】]\s*(.+)$/;

  for (const part of parts) {
    const m = part.match(pairRe) ?? part.match(bracketRe);
    if (!m) continue;
    const code = m[1].trim();
    const label = cleanEnumLabel(m[2]);
    if (!isValidEnumPair(code, label) || seen.has(code)) continue;
    seen.add(code);
    entries.push({ code, label });
  }
  return entries.length >= 2 ? entries : [];
}

function parseSpacedEnumSegment(seg: string): EnumDictEntry[] {
  const entries: EnumDictEntry[] = [];
  const seen = new Set<string>();
  const re =
    /(?:^|[\s,，;；/|(（【])(?:[\[【]([A-Za-z0-9_+-]{1,20})[\]】]\s*|([A-Za-z0-9_]{1,20})\s*(?:=>|->|[:：=\-—–])\s*)([^\s,，;；/|()（）\[\]【】:：=]+)/g;
  let match: RegExpExecArray | null = re.exec(seg);
  while (match !== null) {
    const code = (match[1] ?? match[2] ?? '').trim();
    const label = cleanEnumLabel(match[3] ?? '');
    if (isValidEnumPair(code, label) && !seen.has(code)) {
      seen.add(code);
      entries.push({ code, label });
    }
    match = re.exec(seg);
  }
  return entries.length >= 2 ? entries : [];
}

/**
 * Automatically parses common enum dictionary definitions from DB column comments, e.g.:
 * - "状态: 02-待核保, 04-已生效, 10-已退保"
 * - "0:禁用 1:启用"
 * - "类型(1=个人, 2=企业)"
 * - "A-草稿/B-审核中"
 */
export function parseEnumDictFromComment(comment?: string | null): EnumDictEntry[] {
  if (!comment || typeof comment !== 'string') return [];
  const text = comment.trim();
  if (text.length < 4) return [];

  const candidates: string[] = [];

  // 1. Parenthesized blocks like "类型(1=个人, 2=企业)" or "状态（0:禁用 1:启用）"
  const parenRe = /[(（]([^()（）]{4,})[)）]/g;
  let pm: RegExpExecArray | null = parenRe.exec(text);
  while (pm !== null) {
    candidates.push(pm[1].trim());
    pm = parenRe.exec(text);
  }

  // 2. Body after a leading label prefix like "状态: 02-待核保, 04-已生效"
  const prefixMatch = text.match(/^([^:：\n]{1,24})[:：]\s*(.+)$/);
  if (prefixMatch) {
    const head = prefixMatch[1].trim();
    const rest = prefixMatch[2].trim();
    // Only strip prefix when head looks like a title (contains Chinese or spaces or >3 letters) and rest has another pair
    if (/[\u4e00-\u9fa5]/.test(head) || head.length >= 3 || /\s/.test(head)) {
      candidates.push(rest);
    }
  }

  // 3. Full raw comment string
  candidates.push(text);

  for (const seg of candidates) {
    const delimited = parseDelimitedEnumSegment(seg);
    if (delimited.length >= 2) return delimited;
  }

  for (const seg of candidates) {
    const spaced = parseSpacedEnumSegment(seg);
    if (spaced.length >= 2) return spaced;
  }

  return [];
}

/** Parses user-entered mapping text in the modal (allows even 1 entry like "04=已生效"). */
export function parseEnumDictInputText(input: string): EnumDictEntry[] {
  if (!input || typeof input !== 'string') return [];
  const auto = parseEnumDictFromComment(input);
  if (auto.length >= 2) return auto;

  const entries: EnumDictEntry[] = [];
  const seen = new Set<string>();
  const parts = input
    .split(/[,，;；/|\r\n]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  const pairRe = /^([A-Za-z0-9_+-]{1,24})\s*(?:=>|->|[:：=\-—–])\s*(.+)$/;
  for (const part of parts) {
    const m = part.match(pairRe);
    if (!m) continue;
    const code = m[1].trim();
    const label = cleanEnumLabel(m[2]);
    if (!code || !label || seen.has(code)) continue;
    seen.add(code);
    entries.push({ code, label });
  }
  return entries;
}

export function lookupEnumLabel(
  value: unknown,
  dict: ReadonlyArray<EnumDictEntry> | null | undefined,
): string | null {
  if (value === null || value === undefined || !dict || dict.length === 0) return null;
  if (typeof value === 'object') return null;
  const rawStr = String(value).trim();
  if (!rawStr) return null;

  for (const entry of dict) {
    if (entry.code === rawStr) return entry.label;
  }
  const lower = rawStr.toLowerCase();
  for (const entry of dict) {
    if (entry.code.toLowerCase() === lower) return entry.label;
  }
  return null;
}

export function resolveColumnEnumDict(
  tableName: string | null | undefined,
  columnName: string,
  comment?: string | null,
  overrides: ReadonlyArray<ColumnEnumDictOverride> = [],
): EnumDictEntry[] {
  const colLower = columnName.trim().toLowerCase();
  if (!colLower) return [];

  const matchedOverrides = overrides
    .filter(
      (o) =>
        o.enabled &&
        o.columnName.trim().toLowerCase() === colLower &&
        matchesTablePattern(tableName || '*', o.tablePattern),
    )
    .sort((a, b) => {
      const score = (p: string) => (p.trim() === '*' ? 2 : p.includes('*') ? 1 : 0);
      return score(a.tablePattern) - score(b.tablePattern);
    });

  const parsedFromComment = parseEnumDictFromComment(comment);
  if (matchedOverrides.length === 0) return parsedFromComment;

  // Custom override merges on top of comment-parsed entries (override wins on code collisions)
  const merged = new Map<string, EnumDictEntry>();
  for (const entry of parsedFromComment) {
    merged.set(entry.code, entry);
  }
  for (const entry of matchedOverrides[0].entries) {
    merged.set(entry.code, entry);
  }
  return [...merged.values()];
}

// ==================== 3. Code / ORM Data Extractors ====================

export type CodeExportKind =
  | 'typescript'
  | 'java'
  | 'go'
  | 'python_pandas'
  | 'pytest'
  | 'mybatis';

type InferredColType = 'boolean' | 'int' | 'long' | 'float' | 'string' | 'json';

function sanitizeIdentifierWords(raw: string, fallback: string): string[] {
  const bare = stripTableQualifier(raw) || fallback;
  const words = bare
    .replace(/([a-z0-9])([A-Z])/g, '$1_$2')
    .replace(/[^A-Za-z0-9]+/g, '_')
    .split('_')
    .filter(Boolean);
  return words.length > 0 ? words : [fallback];
}

function toPascalCase(raw: string, fallback = 'QueryResult'): string {
  const words = sanitizeIdentifierWords(raw, fallback);
  const joined = words.map((w) => w.charAt(0).toUpperCase() + w.slice(1).toLowerCase()).join('');
  return /^\d/.test(joined) ? `T${joined}` : joined;
}

function toCamelCase(raw: string, fallback = 'queryResult'): string {
  const pascal = toPascalCase(raw, fallback);
  return pascal.charAt(0).toLowerCase() + pascal.slice(1);
}

function toSnakeCase(raw: string, fallback = 'query_result'): string {
  const words = sanitizeIdentifierWords(raw, fallback);
  const joined = words.map((w) => w.toLowerCase()).join('_');
  return /^\d/.test(joined) ? `t_${joined}` : joined;
}

function inferColumnType(
  col: string,
  rows: ReadonlyArray<Record<string, unknown>>,
): { kind: InferredColType; nullable: boolean } {
  let hasNull = false;
  let nonNull = 0;
  let allBool = true;
  let allInt = true;
  let hasLargeInt = false;
  let allNum = true;
  let hasObj = false;

  const limit = Math.min(rows.length, 200);
  for (let i = 0; i < limit; i += 1) {
    const val = rows[i]?.[col];
    if (val === null || val === undefined) {
      hasNull = true;
      continue;
    }
    nonNull += 1;
    if (typeof val === 'boolean') {
      allInt = false;
      allNum = false;
    } else if (typeof val === 'number' && Number.isFinite(val)) {
      allBool = false;
      if (Number.isInteger(val)) {
        if (Math.abs(val) > 2147483647) hasLargeInt = true;
      } else {
        allInt = false;
      }
    } else if (typeof val === 'object') {
      allBool = false;
      allInt = false;
      allNum = false;
      hasObj = true;
    } else {
      allBool = false;
      allInt = false;
      allNum = false;
    }
  }

  if (nonNull === 0) return { kind: 'string', nullable: true };
  if (allBool) return { kind: 'boolean', nullable: hasNull };
  if (allInt) {
    const idHint = /(?:^id$|_id$)/i.test(col);
    return { kind: hasLargeInt || idHint ? 'long' : 'int', nullable: hasNull };
  }
  if (allNum) return { kind: 'float', nullable: hasNull };
  if (hasObj) return { kind: 'json', nullable: hasNull };
  return { kind: 'string', nullable: hasNull };
}

function escapeDoubleQuoted(str: string): string {
  return str
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\r/g, '\\r')
    .replace(/\n/g, '\\n')
    .replace(/\t/g, '\\t');
}

function escapeXmlAttr(str: string): string {
  return str
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function formatTsLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'null';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'null';
  if (typeof val === 'boolean') return val ? 'true' : 'false';
  if (typeof val === 'object') return JSON.stringify(val);
  return JSON.stringify(String(val));
}

function formatJavaLiteral(val: unknown, kind: InferredColType): string {
  if (val === null || val === undefined) return 'null';
  if (kind === 'boolean') return Boolean(val) ? 'true' : 'false';
  if (kind === 'long') return `${Math.trunc(Number(val))}L`;
  if (kind === 'int') return `${Math.trunc(Number(val))}`;
  if (kind === 'float') return `${Number(val)}d`;
  const str = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return `"${escapeDoubleQuoted(str)}"`;
}

function formatGoLiteral(val: unknown, kind: InferredColType): string {
  if (val === null || val === undefined) {
    if (kind === 'boolean') return 'false';
    if (kind === 'int' || kind === 'long' || kind === 'float') return '0';
    if (kind === 'json') return 'nil';
    return '""';
  }
  if (kind === 'boolean') return Boolean(val) ? 'true' : 'false';
  if (kind === 'int' || kind === 'long') return `${Math.trunc(Number(val))}`;
  if (kind === 'float') return `${Number(val)}`;
  const str = typeof val === 'object' ? JSON.stringify(val) : String(val);
  return `"${escapeDoubleQuoted(str)}"`;
}

function formatPythonLiteral(val: unknown): string {
  if (val === null || val === undefined) return 'None';
  if (typeof val === 'boolean') return val ? 'True' : 'False';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'None';
  if (Array.isArray(val)) {
    return `[${val.map((item) => formatPythonLiteral(item)).join(', ')}]`;
  }
  if (typeof val === 'object') {
    const entries = Object.entries(val as Record<string, unknown>)
      .map(([k, v]) => `"${escapeDoubleQuoted(k)}": ${formatPythonLiteral(v)}`)
      .join(', ');
    return `{${entries}}`;
  }
  return `"${escapeDoubleQuoted(String(val))}"`;
}

function safeTsPropKey(col: string): string {
  return /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(col) ? col : JSON.stringify(col);
}

export function exportRowsAsCode(
  kind: CodeExportKind,
  tableName: string,
  columns: string[],
  rows: ReadonlyArray<Record<string, unknown>>,
): string {
  const safeCols = columns.filter(Boolean);
  const pascalName = toPascalCase(tableName || 'QueryResult', 'QueryResult');
  const camelName = toCamelCase(tableName || 'queryResult', 'queryResult');
  const snakeName = toSnakeCase(tableName || 'query_result', 'query_result');
  const colInfos = safeCols.map((col) => ({
    col,
    camel: toCamelCase(col, 'field'),
    pascal: toPascalCase(col, 'Field'),
    ...inferColumnType(col, rows),
  }));

  if (kind === 'typescript') {
    const ifaceFields = colInfos
      .map((ci) => {
        const baseType =
          ci.kind === 'boolean'
            ? 'boolean'
            : ci.kind === 'int' || ci.kind === 'long' || ci.kind === 'float'
              ? 'number'
              : ci.kind === 'json'
                ? 'Record<string, unknown> | unknown[]'
                : 'string';
        const fullType = ci.nullable ? `${baseType} | null` : baseType;
        return `  ${safeTsPropKey(ci.col)}: ${fullType};`;
      })
      .join('\n');

    const rowLiterals = rows
      .map((row) => {
        const pairs = colInfos
          .map((ci) => `${safeTsPropKey(ci.col)}: ${formatTsLiteral(row[ci.col])}`)
          .join(', ');
        return `  { ${pairs} },`;
      })
      .join('\n');

    return `export interface ${pascalName}Row {\n${ifaceFields}\n}\n\nexport const ${camelName}Fixtures: ${pascalName}Row[] = [\n${rowLiterals}\n];`;
  }

  if (kind === 'java') {
    const javaType = (kindType: InferredColType): string => {
      if (kindType === 'boolean') return 'Boolean';
      if (kindType === 'long') return 'Long';
      if (kindType === 'int') return 'Integer';
      if (kindType === 'float') return 'Double';
      return 'String';
    };
    const recordParams = colInfos
      .map((ci) => `  ${javaType(ci.kind)} ${ci.camel}`)
      .join(',\n');
    const items = rows
      .map((row) => {
        const args = colInfos.map((ci) => formatJavaLiteral(row[ci.col], ci.kind)).join(', ');
        return `  new ${pascalName}Row(${args})`;
      })
      .join(',\n');
    return `public record ${pascalName}Row(\n${recordParams}\n) {}\n\nList<${pascalName}Row> ${camelName}Rows = List.of(\n${items}\n);`;
  }

  if (kind === 'go') {
    const goType = (kindType: InferredColType): string => {
      if (kindType === 'boolean') return 'bool';
      if (kindType === 'int' || kindType === 'long') return 'int64';
      if (kindType === 'float') return 'float64';
      if (kindType === 'json') return 'any';
      return 'string';
    };
    const structFields = colInfos
      .map((ci) => `\t${ci.pascal} ${goType(ci.kind)} \`json:"${escapeDoubleQuoted(ci.col)}"\``)
      .join('\n');
    const items = rows
      .map((row) => {
        const fields = colInfos
          .map((ci) => `${ci.pascal}: ${formatGoLiteral(row[ci.col], ci.kind)}`)
          .join(', ');
        return `\t{${fields}},`;
      })
      .join('\n');
    return `type ${pascalName}Row struct {\n${structFields}\n}\n\nvar ${camelName}Rows = []${pascalName}Row{\n${items}\n}`;
  }

  if (kind === 'python_pandas') {
    const dictRows = rows
      .map((row) => {
        const pairs = colInfos
          .map((ci) => `"${escapeDoubleQuoted(ci.col)}": ${formatPythonLiteral(row[ci.col])}`)
          .join(', ');
        return `    {${pairs}},`;
      })
      .join('\n');
    return `import pandas as pd\n\ndf = pd.DataFrame([\n${dictRows}\n])`;
  }

  if (kind === 'pytest') {
    const dictRows = rows
      .map((row) => {
        const pairs = colInfos
          .map((ci) => `"${escapeDoubleQuoted(ci.col)}": ${formatPythonLiteral(row[ci.col])}`)
          .join(', ');
        return `        {${pairs}},`;
      })
      .join('\n');
    return `import pytest\n\n@pytest.fixture\ndef ${snakeName}_rows():\n    return [\n${dictRows}\n    ]`;
  }

  // 'mybatis'
  const jdbcType = (kindType: InferredColType): string => {
    if (kindType === 'boolean') return 'BOOLEAN';
    if (kindType === 'long') return 'BIGINT';
    if (kindType === 'int') return 'INTEGER';
    if (kindType === 'float') return 'DOUBLE';
    return 'VARCHAR';
  };
  let idUsed = false;
  const mappings = colInfos
    .map((ci, idx) => {
      const isId = !idUsed && (ci.col.toLowerCase() === 'id' || (idx === 0 && /_id$/i.test(ci.col)));
      if (isId) idUsed = true;
      const tag = isId ? 'id' : 'result';
      return `  <${tag} column="${escapeXmlAttr(ci.col)}" property="${escapeXmlAttr(ci.camel)}" jdbcType="${jdbcType(ci.kind)}"/>`;
    })
    .join('\n');
  return `<resultMap id="${escapeXmlAttr(pascalName)}Map" type="${escapeXmlAttr(pascalName)}">\n${mappings}\n</resultMap>`;
}

// ==================== 4. Conditional Formatting Rule Engine ====================

export type ConditionalFormatOp =
  | '='
  | '!='
  | '>'
  | '<'
  | 'contains'
  | 'is_null'
  | 'not_null'
  | 'empty_str';

export type ConditionalFormatColor = 'red' | 'amber' | 'green' | 'blue' | 'purple';

export interface ConditionalFormatRule {
  id: string;
  column: string;
  op: ConditionalFormatOp;
  value: string;
  scope: 'cell' | 'row';
  color: ConditionalFormatColor;
  enabled: boolean;
}

export interface ConditionalFormatMatch {
  color: ConditionalFormatColor;
  scope: 'cell' | 'row';
  ruleId: string;
}

function parseComparableNumber(val: unknown): number | null {
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  if (typeof val === 'string') {
    const t = val.trim();
    if (!t || t.length > 20) return null;
    if (!/^-?\d+(?:\.\d+)?$/.test(t)) return null;
    const n = Number(t);
    return Number.isFinite(n) ? n : null;
  }
  return null;
}

function matchesConditionalOp(val: unknown, op: ConditionalFormatOp, target: string): boolean {
  if (op === 'is_null') return val === null || val === undefined;
  if (op === 'not_null') return val !== null && val !== undefined;
  if (op === 'empty_str') return typeof val === 'string' && val.length === 0;
  if (val === null || val === undefined) return false;

  const valStr = typeof val === 'object' ? JSON.stringify(val) : String(val);
  if (op === 'contains') {
    return valStr.toLowerCase().includes(target.toLowerCase());
  }

  const numA = parseComparableNumber(val);
  const numB = parseComparableNumber(target);
  if (op === '=') {
    if (valStr === target || valStr.toLowerCase() === target.toLowerCase()) return true;
    return numA !== null && numB !== null && numA === numB;
  }
  if (op === '!=') {
    if (numA !== null && numB !== null) return numA !== numB;
    return valStr.toLowerCase() !== target.toLowerCase();
  }
  if (op === '>') {
    if (numA !== null && numB !== null) return numA > numB;
    return valStr > target;
  }
  if (op === '<') {
    if (numA !== null && numB !== null) return numA < numB;
    return valStr < target;
  }
  return false;
}

/**
 * Evaluates conditional formatting rules for a cell.
 * Cell-scoped rules are checked first so cell-specific alerts take precedence over row highlights.
 */
export function evaluateConditionalFormats(
  rules: ReadonlyArray<ConditionalFormatRule>,
  row: Record<string, unknown>,
  colName: string,
  rawVal: unknown,
): ConditionalFormatMatch | null {
  if (!rules || rules.length === 0) return null;
  const colLower = colName.toLowerCase();

  for (const rule of rules) {
    if (!rule.enabled || rule.scope !== 'cell') continue;
    if (rule.column.toLowerCase() !== colLower) continue;
    if (matchesConditionalOp(rawVal, rule.op, rule.value)) {
      return { color: rule.color, scope: 'cell', ruleId: rule.id };
    }
  }

  for (const rule of rules) {
    if (!rule.enabled || rule.scope !== 'row') continue;
    const targetVal = row[rule.column];
    if (matchesConditionalOp(targetVal, rule.op, rule.value)) {
      return { color: rule.color, scope: 'row', ruleId: rule.id };
    }
  }

  return null;
}

// ==================== 5. Invisible Whitespace & Empty-String Inspector ====================

export interface CellWhitespaceInfo {
  isNull: boolean;
  isEmptyString: boolean;
  leadingSpaces: number;
  trailingSpaces: number;
  hasTab: boolean;
  hasNewline: boolean;
  crlfCount: number;
  lfCount: number;
  crCount: number;
  hasZeroWidth: boolean;
  zeroWidthCount: number;
  hasAnyAnomaly: boolean;
  visualPreview: string;
}

const ZERO_WIDTH_RE = /[\u200B-\u200D\uFEFF\u2060\u00AD]/g;

export function inspectCellWhitespace(rawVal: unknown): CellWhitespaceInfo {
  if (rawVal === null || rawVal === undefined) {
    return {
      isNull: true,
      isEmptyString: false,
      leadingSpaces: 0,
      trailingSpaces: 0,
      hasTab: false,
      hasNewline: false,
      crlfCount: 0,
      lfCount: 0,
      crCount: 0,
      hasZeroWidth: false,
      zeroWidthCount: 0,
      hasAnyAnomaly: false,
      visualPreview: '<NULL>',
    };
  }

  if (typeof rawVal !== 'string') {
    const str = typeof rawVal === 'object' ? JSON.stringify(rawVal) : String(rawVal);
    return {
      isNull: false,
      isEmptyString: false,
      leadingSpaces: 0,
      trailingSpaces: 0,
      hasTab: false,
      hasNewline: false,
      crlfCount: 0,
      lfCount: 0,
      crCount: 0,
      hasZeroWidth: false,
      zeroWidthCount: 0,
      hasAnyAnomaly: false,
      visualPreview: str,
    };
  }

  if (rawVal.length === 0) {
    return {
      isNull: false,
      isEmptyString: true,
      leadingSpaces: 0,
      trailingSpaces: 0,
      hasTab: false,
      hasNewline: false,
      crlfCount: 0,
      lfCount: 0,
      crCount: 0,
      hasZeroWidth: false,
      zeroWidthCount: 0,
      hasAnyAnomaly: true,
      visualPreview: '""',
    };
  }

  const leadingMatch = rawVal.match(/^[ \u00A0]+/);
  const trailingMatch = rawVal.match(/[ \u00A0]+$/);
  const leadingSpaces = leadingMatch ? leadingMatch[0].length : 0;
  const trailingSpaces = trailingMatch ? trailingMatch[0].length : 0;
  const hasTab = rawVal.includes('\t');

  let crlfCount = 0;
  let lfCount = 0;
  let crCount = 0;
  for (let i = 0; i < rawVal.length; i += 1) {
    const ch = rawVal[i];
    if (ch === '\r') {
      if (rawVal[i + 1] === '\n') {
        crlfCount += 1;
        i += 1;
      } else {
        crCount += 1;
      }
    } else if (ch === '\n') {
      lfCount += 1;
    }
  }
  const hasNewline = crlfCount + lfCount + crCount > 0;

  const zwMatches = rawVal.match(ZERO_WIDTH_RE);
  const zeroWidthCount = zwMatches ? zwMatches.length : 0;
  const hasZeroWidth = zeroWidthCount > 0;

  const hasAnyAnomaly =
    leadingSpaces > 0 || trailingSpaces > 0 || hasTab || hasNewline || hasZeroWidth;

  // Build readable visual preview: show · for leading/trailing spaces, ⇥ for tabs, ↵ for newlines, ◌ for zero-width
  let visualPreview = rawVal;
  if (hasAnyAnomaly) {
    const isAllSpaces = /^[ \u00A0]+$/.test(rawVal);
    if (isAllSpaces) {
      visualPreview = '·'.repeat(rawVal.length);
    } else {
      const leadPart = leadingSpaces > 0 ? '·'.repeat(leadingSpaces) : '';
      const trailPart = trailingSpaces > 0 ? '·'.repeat(trailingSpaces) : '';
      const middleEnd = trailingSpaces > 0 ? rawVal.length - trailingSpaces : rawVal.length;
      const middle = rawVal
        .slice(leadingSpaces, middleEnd)
        .replace(/\r\n/g, '↵')
        .replace(/[\r\n]/g, '↵')
        .replace(/\t/g, '⇥')
        .replace(ZERO_WIDTH_RE, '◌');
      visualPreview = `${leadPart}${middle}${trailPart}`;
    }
  }

  return {
    isNull: false,
    isEmptyString: false,
    leadingSpaces,
    trailingSpaces,
    hasTab,
    hasNewline,
    crlfCount,
    lfCount,
    crCount,
    hasZeroWidth,
    zeroWidthCount,
    hasAnyAnomaly,
    visualPreview,
  };
}

// ==================== 6. Multi-Column Priority Comparator & Horizontal Column Window ====================

export interface MultiSortSpec {
  col: string;
  dir: 'asc' | 'desc';
}

export function sortRowsMultiColumn<T>(
  rows: ReadonlyArray<T>,
  sortSpecs: ReadonlyArray<MultiSortSpec>,
  accessor?: (item: T, col: string) => unknown,
): T[] {
  const copy = [...rows];
  if (!sortSpecs || sortSpecs.length === 0 || copy.length <= 1) return copy;

  const getVal =
    accessor ??
    ((item: T, col: string) => (item as unknown as Record<string, unknown>)?.[col]);

  copy.sort((a, b) => {
    for (let i = 0; i < sortSpecs.length; i += 1) {
      const spec = sortSpecs[i];
      const dir = spec.dir === 'asc' ? 1 : -1;
      const av = getVal(a, spec.col);
      const bv = getVal(b, spec.col);
      if (av === bv) continue;
      if (av === null || av === undefined) return 1;
      if (bv === null || bv === undefined) return -1;
      if (typeof av === 'number' && typeof bv === 'number') {
        if (av !== bv) return (av - bv) * dir;
        continue;
      }
      const cmp = String(av).localeCompare(String(bv));
      if (cmp !== 0) return cmp * dir;
    }
    return 0;
  });

  return copy;
}

export interface HorizontalColumnWindow {
  start: number;
  end: number;
  leftSpacerPx: number;
  rightSpacerPx: number;
  totalWidthPx: number;
  visibleIndices: number[];
}

export function computeHorizontalColumnWindow(
  colWidths: ReadonlyArray<number>,
  scrollLeft: number,
  viewportWidth: number,
  overscanPx = 240,
): HorizontalColumnWindow {
  const n = colWidths.length;
  if (n === 0) {
    return {
      start: 0,
      end: 0,
      leftSpacerPx: 0,
      rightSpacerPx: 0,
      totalWidthPx: 0,
      visibleIndices: [],
    };
  }

  const offsets = new Array<number>(n + 1);
  offsets[0] = 0;
  for (let i = 0; i < n; i += 1) {
    const w = Number.isFinite(colWidths[i]) && colWidths[i] > 0 ? Math.round(colWidths[i]) : 120;
    offsets[i + 1] = offsets[i] + w;
  }
  const totalWidthPx = offsets[n];

  const safeScroll = Math.max(0, scrollLeft);
  const safeViewport = Math.max(1, viewportWidth);
  const safeOverscan = Math.max(0, overscanPx);
  const winStartPx = Math.max(0, safeScroll - safeOverscan);
  const winEndPx = safeScroll + safeViewport + safeOverscan;

  // Binary search for first column whose right edge > winStartPx
  let lo = 0;
  let hi = n - 1;
  let start = 0;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (offsets[mid + 1] > winStartPx) {
      start = mid;
      hi = mid - 1;
    } else {
      lo = mid + 1;
    }
  }

  // Binary search for exclusive end: first column whose left edge >= winEndPx
  lo = start;
  hi = n;
  let end = n;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (offsets[mid] >= winEndPx) {
      end = mid;
      hi = mid;
    } else {
      lo = mid + 1;
    }
  }

  if (end <= start) {
    end = Math.min(n, start + 1);
  }

  const visibleIndices: number[] = [];
  for (let i = start; i < end; i += 1) {
    visibleIndices.push(i);
  }

  return {
    start,
    end,
    leftSpacerPx: offsets[start],
    rightSpacerPx: Math.max(0, totalWidthPx - offsets[end]),
    totalWidthPx,
    visibleIndices,
  };
}

// ==================== 7. CJK-Aware Auto-Fit Column Width Estimator ====================

function estimateVisualTextPx(text: string): number {
  let px = 0;
  const maxChars = Math.min(text.length, 96);
  for (let i = 0; i < maxChars; i += 1) {
    const code = text.charCodeAt(i);
    // CJK / full-width characters take ~13px, ASCII monospace ~7.6px
    px += code > 0x2e7f ? 13.2 : 7.6;
  }
  return px;
}

export function estimateColumnAutoFitWidth(
  colName: string,
  sampleValues: ReadonlyArray<unknown>,
  opts?: {
    comment?: string | null;
    enumDict?: ReadonlyArray<EnumDictEntry>;
    minPx?: number;
    maxPx?: number;
    sampleLimit?: number;
  },
): number {
  const minPx = opts?.minPx ?? 72;
  const maxPx = opts?.maxPx ?? 520;
  const sampleLimit = opts?.sampleLimit ?? 100;

  // Header baseline: column name + drag handle + sort/pin controls + optional short comment
  let maxPxNeeded = estimateVisualTextPx(colName) + 64;
  if (opts?.comment) {
    maxPxNeeded = Math.max(maxPxNeeded, estimateVisualTextPx(opts.comment.slice(0, 18)) + 56);
  }

  const count = Math.min(sampleValues.length, sampleLimit);
  for (let i = 0; i < count; i += 1) {
    const val = sampleValues[i];
    if (val === null || val === undefined) {
      maxPxNeeded = Math.max(maxPxNeeded, 76);
      continue;
    }
    const str = typeof val === 'object' ? JSON.stringify(val) : String(val);
    let cellPx = estimateVisualTextPx(str) + 26;
    if (opts?.enumDict && opts.enumDict.length > 0) {
      const label = lookupEnumLabel(val, opts.enumDict);
      if (label) {
        cellPx += estimateVisualTextPx(label) + 20;
      }
    }
    if (cellPx > maxPxNeeded) maxPxNeeded = cellPx;
    if (maxPxNeeded >= maxPx) return maxPx;
  }

  return Math.max(minPx, Math.min(maxPx, Math.round(maxPxNeeded)));
}
