export type MockDataGeneratorKind =
  | 'auto'
  | 'chinese_name'
  | 'phone_cn'
  | 'email'
  | 'id_card_cn'
  | 'uuid'
  | 'int_range'
  | 'decimal_range'
  | 'date_range'
  | 'datetime_range'
  | 'enum_list'
  | 'fixed'
  | 'null'
  | 'sequence'
  | 'regex_simple'
  | 'fk_sample';

export interface MockDataColumnRule {
  columnName: string;
  generator: MockDataGeneratorKind;
  min?: number | null;
  max?: number | null;
  options?: string[];
  pattern?: string | null;
  nullRate?: number;
  fkTable?: string | null;
  fkColumn?: string | null;
}

export interface MockColumnSchemaHint {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  defaultValue?: string | null;
  comment?: string | null;
}

export interface MockForeignKeyHint {
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
}

export interface MockGeneratorOptionMeta {
  value: MockDataGeneratorKind;
  label: string;
  hint: string;
}

export const MOCK_GENERATOR_OPTIONS: MockGeneratorOptionMeta[] = [
  { value: 'auto', label: '智能文本 (Auto)', hint: '按列名自动生成仿真文本' },
  { value: 'sequence', label: '自增序列', hint: '从最小值起逐行递增' },
  { value: 'chinese_name', label: '中文姓名', hint: '生成逼真中文姓氏与名字' },
  { value: 'phone_cn', label: '中国手机号', hint: '11 位合法号段手机号' },
  { value: 'email', label: '电子邮箱', hint: '常见格式电子邮箱地址' },
  { value: 'id_card_cn', label: '18位身份证号', hint: '含有效行政区划、出生日与校验码' },
  { value: 'uuid', label: 'UUID v4', hint: '标准 36 位全局唯一标识' },
  { value: 'int_range', label: '整数区间', hint: '在 [最小, 最大] 内随机整数' },
  { value: 'decimal_range', label: '金额 / 小数区间', hint: '保留两位小数的数值或金额' },
  { value: 'date_range', label: '日期区间', hint: 'YYYY-MM-DD 日期范围' },
  { value: 'datetime_range', label: '日期时间区间', hint: 'YYYY-MM-DD HH:mm:ss 时间戳' },
  { value: 'enum_list', label: '枚举列表', hint: '从候选列表中随机抽取' },
  { value: 'regex_simple', label: '简单正则模板', hint: '如 ORD-[0-9]{6} 或 [A-Z]{2}\\d{4}' },
  { value: 'fk_sample', label: '外键父表采样', hint: '关联父表真实主键或采样池' },
  { value: 'fixed', label: '固定常量值', hint: '所有行填充同一指定值' },
  { value: 'null', label: '恒为 NULL', hint: '始终写入空值' },
];

export type SeededRng = () => number;

/** Deterministic Mulberry32 PRNG for reproducible local previews and tests. */
export function createSeededRng(seed = 20260401): SeededRng {
  let state = (seed >>> 0) || 1;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const CN_SURNAMES = [
  '王', '李', '张', '刘', '陈', '杨', '黄', '赵', '吴', '周',
  '徐', '孙', '马', '朱', '胡', '郭', '何', '林', '高', '罗',
  '郑', '梁', '谢', '宋', '唐', '许', '韩', '冯', '邓', '曹',
  '彭', '曾', '肖', '田', '董', '袁', '潘', '于', '蒋', '蔡',
  '余', '杜', '叶', '程', '苏', '魏', '吕', '丁', '任', '沈',
  '姚', '卢', '姜', '崔', '钟', '谭', '陆', '汪', '范', '金',
];

const CN_GIVEN_CHARS = [
  '伟', '芳', '娜', '敏', '静', '丽', '强', '磊', '洋', '艳',
  '勇', '军', '杰', '娟', '涛', '明', '超', '秀', '霞', '平',
  '刚', '桂', '英', '华', '慧', '巧', '美', '玲', '飞', '浩',
  '宇', '轩', '涵', '梓', '晨', '悦', '欣', '然', '博', '文',
  '思', '远', '嘉', '瑞', '泽', '安', '宁', '乐', '彤', '琪',
  '昕', '怡', '航', '林', '川', '峰', '雪', '洁', '琳', '凯',
];

const CN_PHONE_PREFIXES = [
  '130', '131', '132', '133', '134', '135', '136', '137', '138', '139',
  '150', '151', '152', '153', '155', '156', '157', '158', '159',
  '176', '177', '178', '180', '181', '182', '183', '185', '186', '187', '188', '189',
  '198', '199',
];

const EMAIL_WORDS = [
  'chen', 'wang', 'li', 'zhang', 'liu', 'yang', 'zhao', 'zhou', 'lin', 'sun',
  'alpha', 'nova', 'studio', 'cloud', 'ops', 'dev', 'data', 'fin', 'core', 'service',
];

const EMAIL_DOMAINS = [
  'example.com', 'demo.cn', 'mail.example.org', 'corp.test', 'work.example.net',
];

const CN_AREA_CODES = [
  '110101', '110105', '110108', '120101', '310101', '310104', '310115',
  '320102', '320505', '330106', '330203', '350102', '370102', '410105',
  '420106', '430104', '440106', '440305', '500103', '510107', '610113',
];

const ID_CARD_WEIGHTS = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
const ID_CARD_CHECKSUM = ['1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'];

function pick<T>(arr: readonly T[], rng: SeededRng): T {
  const idx = Math.floor(rng() * arr.length);
  return arr[Math.min(arr.length - 1, Math.max(0, idx))];
}

function randInt(min: number, max: number, rng: SeededRng): number {
  const lo = Math.ceil(Math.min(min, max));
  const hi = Math.floor(Math.max(min, max));
  return lo + Math.floor(rng() * (hi - lo + 1));
}

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

export function generateChineseName(rng: SeededRng): string {
  const surname = pick(CN_SURNAMES, rng);
  const len = rng() < 0.72 ? 2 : 1;
  let given = pick(CN_GIVEN_CHARS, rng);
  if (len === 2) {
    given += pick(CN_GIVEN_CHARS, rng);
  }
  return surname + given;
}

export function generateCnPhone(rng: SeededRng): string {
  const prefix = pick(CN_PHONE_PREFIXES, rng);
  let tail = '';
  for (let i = 0; i < 8; i += 1) {
    tail += String(Math.floor(rng() * 10));
  }
  return prefix + tail;
}

export function generateEmail(rng: SeededRng, rowIndex: number): string {
  const w1 = pick(EMAIL_WORDS, rng);
  const w2 = pick(EMAIL_WORDS, rng);
  const num = randInt(10, 9999, rng) + (rowIndex % 97);
  const domain = pick(EMAIL_DOMAINS, rng);
  return `${w1}.${w2}${num}@${domain}`;
}

export function computeCnIdCardChecksum(body17: string): string {
  let sum = 0;
  for (let i = 0; i < 17; i += 1) {
    sum += Number(body17[i]) * ID_CARD_WEIGHTS[i];
  }
  return ID_CARD_CHECKSUM[sum % 11];
}

export function validateCnIdCard(idCard: string): boolean {
  const s = (idCard ?? '').trim().toUpperCase();
  if (!/^\d{17}[\dX]$/.test(s)) return false;
  const year = Number(s.slice(6, 10));
  const month = Number(s.slice(10, 12));
  const day = Number(s.slice(12, 14));
  if (year < 1900 || year > 2100 || month < 1 || month > 12 || day < 1 || day > 31) {
    return false;
  }
  const dt = new Date(Date.UTC(year, month - 1, day));
  if (
    dt.getUTCFullYear() !== year ||
    dt.getUTCMonth() + 1 !== month ||
    dt.getUTCDate() !== day
  ) {
    return false;
  }
  return computeCnIdCardChecksum(s.slice(0, 17)) === s[17];
}

export function generateCnIdCard(rng: SeededRng): string {
  const area = pick(CN_AREA_CODES, rng);
  const year = randInt(1968, 2004, rng);
  const month = randInt(1, 12, rng);
  const maxDay = new Date(Date.UTC(year, month, 0)).getUTCDate();
  const day = randInt(1, maxDay, rng);
  const seq = String(randInt(1, 999, rng)).padStart(3, '0');
  const body17 = `${area}${year}${pad2(month)}${pad2(day)}${seq}`;
  return body17 + computeCnIdCardChecksum(body17);
}

export function generateUuidV4(rng: SeededRng): string {
  const hex = '0123456789abcdef';
  const parts = [8, 4, 4, 4, 12];
  return parts
    .map((len, partIdx) => {
      let seg = '';
      for (let i = 0; i < len; i += 1) {
        if (partIdx === 2 && i === 0) {
          seg += '4';
        } else if (partIdx === 3 && i === 0) {
          seg += hex[8 + Math.floor(rng() * 4)];
        } else {
          seg += hex[Math.floor(rng() * 16)];
        }
      }
      return seg;
    })
    .join('-');
}

function expandCharClass(spec: string): string {
  let chars = '';
  for (let i = 0; i < spec.length; i += 1) {
    if (i + 2 < spec.length && spec[i + 1] === '-') {
      const start = spec.charCodeAt(i);
      const end = spec.charCodeAt(i + 2);
      const lo = Math.min(start, end);
      const hi = Math.max(start, end);
      for (let c = lo; c <= hi; c += 1) {
        chars += String.fromCharCode(c);
      }
      i += 2;
    } else if (spec[i] === '\\' && i + 1 < spec.length) {
      const next = spec[i + 1];
      if (next === 'd') chars += '0123456789';
      else if (next === 'w') chars += 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_';
      else chars += next;
      i += 1;
    } else {
      chars += spec[i];
    }
  }
  return chars || 'X';
}

function readQuantifier(
  pattern: string,
  index: number,
  rng: SeededRng,
): { count: number; nextIndex: number } {
  const ch = pattern[index];
  if (ch === '?') return { count: rng() < 0.5 ? 0 : 1, nextIndex: index + 1 };
  if (ch === '+') return { count: randInt(1, 4, rng), nextIndex: index + 1 };
  if (ch === '*') return { count: randInt(0, 4, rng), nextIndex: index + 1 };
  if (ch === '{') {
    const close = pattern.indexOf('}', index + 1);
    if (close > index) {
      const body = pattern.slice(index + 1, close).trim();
      const parts = body.split(',').map((s) => s.trim());
      const lo = Math.max(0, Number(parts[0]) || 0);
      const hi =
        parts.length === 1
          ? lo
          : parts[1] === ''
            ? lo + 4
            : Math.max(lo, Number(parts[1]) || lo);
      const clampedHi = Math.min(hi, lo + 32);
      return { count: randInt(lo, clampedHi, rng), nextIndex: close + 1 };
    }
  }
  return { count: 1, nextIndex: index };
}

/** Lightweight generator for simple regular-expression templates (classes, groups, quantifiers). */
export function generateSimpleRegexValue(pattern: string, rng: SeededRng): string {
  const raw = (pattern ?? '').trim().replace(/^\^/, '').replace(/\$$/, '');
  if (!raw) return `CODE-${randInt(100000, 999999, rng)}`;

  let out = '';
  let i = 0;
  while (i < raw.length && out.length < 128) {
    const ch = raw[i];
    let producer: () => string;
    let nextIdx = i + 1;

    if (ch === '[') {
      const close = raw.indexOf(']', i + 1);
      if (close > i) {
        const pool = expandCharClass(raw.slice(i + 1, close));
        producer = () => pool[Math.floor(rng() * pool.length)];
        nextIdx = close + 1;
      } else {
        producer = () => ch;
      }
    } else if (ch === '(') {
      const close = raw.indexOf(')', i + 1);
      if (close > i) {
        const choices = raw.slice(i + 1, close).split('|').filter(Boolean);
        producer = () =>
          choices.length > 0 ? generateSimpleRegexValue(pick(choices, rng), rng) : '';
        nextIdx = close + 1;
      } else {
        producer = () => ch;
      }
    } else if (ch === '\\' && i + 1 < raw.length) {
      const esc = raw[i + 1];
      nextIdx = i + 2;
      if (esc === 'd') {
        producer = () => String(Math.floor(rng() * 10));
      } else if (esc === 'w') {
        const pool = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_';
        producer = () => pool[Math.floor(rng() * pool.length)];
      } else if (esc === 's') {
        producer = () => ' ';
      } else {
        producer = () => esc;
      }
    } else if (ch === '.') {
      const pool = 'abcdefghijklmnopqrstuvwxyz0123456789';
      producer = () => pool[Math.floor(rng() * pool.length)];
    } else {
      producer = () => ch;
    }

    const q = readQuantifier(raw, nextIdx, rng);
    for (let k = 0; k < q.count; k += 1) {
      out += producer();
    }
    i = q.nextIndex;
  }

  return out;
}

function parseDateBounds(
  rule: MockDataColumnRule,
): { startMs: number; endMs: number } {
  const defaultEnd = Date.UTC(2026, 11, 31, 23, 59, 59);
  const defaultStart = Date.UTC(2023, 0, 1, 0, 0, 0);

  if (rule.pattern && rule.pattern.includes('..')) {
    const [a, b] = rule.pattern.split('..').map((s) => s.trim());
    const t1 = Date.parse(a);
    const t2 = Date.parse(b);
    if (Number.isFinite(t1) && Number.isFinite(t2)) {
      return { startMs: Math.min(t1, t2), endMs: Math.max(t1, t2) };
    }
  }

  if (
    typeof rule.min === 'number' &&
    typeof rule.max === 'number' &&
    Number.isFinite(rule.min) &&
    Number.isFinite(rule.max)
  ) {
    // Support both epoch-ms and year numbers (e.g., 2022..2026)
    if (rule.min >= 1970 && rule.min <= 2100 && rule.max >= 1970 && rule.max <= 2100) {
      const lo = Math.min(rule.min, rule.max);
      const hi = Math.max(rule.min, rule.max);
      return {
        startMs: Date.UTC(lo, 0, 1, 0, 0, 0),
        endMs: Date.UTC(hi, 11, 31, 23, 59, 59),
      };
    }
    if (rule.min > 1_000_000_000 && rule.max > 1_000_000_000) {
      const mult = rule.max < 10_000_000_000 ? 1000 : 1;
      return {
        startMs: Math.min(rule.min, rule.max) * mult,
        endMs: Math.max(rule.min, rule.max) * mult,
      };
    }
  }

  return { startMs: defaultStart, endMs: defaultEnd };
}

function formatDateUtc(ms: number, includeTime: boolean): string {
  const d = new Date(ms);
  const datePart = `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`;
  if (!includeTime) return datePart;
  return `${datePart} ${pad2(d.getUTCHours())}:${pad2(d.getUTCMinutes())}:${pad2(d.getUTCSeconds())}`;
}

function parseSqlEnumOptions(dataType: string): string[] {
  const match = /\benum\s*\(([^)]+)\)/i.exec(dataType);
  if (!match) return [];
  const items: string[] = [];
  const re = /'((?:[^'\\]|\\.|'')*)'/g;
  let m: RegExpExecArray | null;
  while ((m = re.exec(match[1])) !== null) {
    items.push(m[1].replace(/''/g, "'").replace(/\\'/g, "'"));
  }
  return items;
}

/** Infers the best default mock-data rule from column name, data type, and foreign keys. */
export function inferMockRuleForColumn(
  col: MockColumnSchemaHint,
  foreignKeys: MockForeignKeyHint[] = [],
): MockDataColumnRule {
  const name = col.name;
  const nameLow = name.toLowerCase();
  const typeLow = (col.dataType || '').toLowerCase();
  const baseNullRate = col.nullable && !col.isPrimaryKey ? 0.05 : 0;

  // 1. Foreign key sampling
  const matchedFk = foreignKeys.find(
    (fk) => fk.columnName.toLowerCase() === nameLow,
  );
  if (matchedFk) {
    return {
      columnName: name,
      generator: 'fk_sample',
      fkTable: matchedFk.referencedTable,
      fkColumn: matchedFk.referencedColumn,
      nullRate: baseNullRate,
    };
  }

  // 2. Primary key conventions
  if (col.isPrimaryKey) {
    if (typeLow.includes('uuid') || typeLow.includes('char(36)') || nameLow.includes('uuid')) {
      return { columnName: name, generator: 'uuid', nullRate: 0 };
    }
    if (typeLow.includes('int') || typeLow.includes('serial') || typeLow.includes('number')) {
      return { columnName: name, generator: 'sequence', min: 1, max: 1_000_000, nullRate: 0 };
    }
    if (nameLow.endsWith('_code') || nameLow.endsWith('_no')) {
      return { columnName: name, generator: 'regex_simple', pattern: 'PK-[A-Z]{2}-[0-9]{6}', nullRate: 0 };
    }
    return { columnName: name, generator: 'uuid', nullRate: 0 };
  }

  // 3. Explicit SQL ENUM(...)
  const sqlEnums = parseSqlEnumOptions(col.dataType || '');
  if (sqlEnums.length > 0) {
    return {
      columnName: name,
      generator: 'enum_list',
      options: sqlEnums,
      nullRate: baseNullRate,
    };
  }

  // 4. Semantic column name inference
  if (/(uuid|guid|trace_id|request_id|correlation_id)/.test(nameLow) || typeLow.includes('uuid')) {
    return { columnName: name, generator: 'uuid', nullRate: baseNullRate };
  }
  if (/(phone|mobile|tel|cellphone|shouji|手机|电话)/.test(nameLow)) {
    return { columnName: name, generator: 'phone_cn', nullRate: baseNullRate };
  }
  if (/(email|e_mail|mail_addr|邮箱)/.test(nameLow)) {
    return { columnName: name, generator: 'email', nullRate: baseNullRate };
  }
  if (/(id_card|idcard|identity_no|cert_no|citizen_id|身份证)/.test(nameLow)) {
    return { columnName: name, generator: 'id_card_cn', nullRate: baseNullRate };
  }
  if (
    /(real_name|full_name|user_name|username|nick_name|nickname|customer_name|contact_name|author|creator|owner_name|姓名|联系人)/.test(
      nameLow,
    ) ||
    nameLow === 'name'
  ) {
    return { columnName: name, generator: 'chinese_name', nullRate: baseNullRate };
  }
  if (/(gender|sex|性别)/.test(nameLow)) {
    const isInt = typeLow.includes('int') || typeLow.includes('bit');
    return {
      columnName: name,
      generator: 'enum_list',
      options: isInt ? ['1', '2'] : ['男', '女'],
      nullRate: baseNullRate,
    };
  }
  if (/(^status$|_status$|^state$|_state$|状态)/.test(nameLow)) {
    const isInt = typeLow.includes('int');
    return {
      columnName: name,
      generator: 'enum_list',
      options: isInt ? ['0', '1', '2'] : ['ACTIVE', 'PENDING', 'DISABLED'],
      nullRate: baseNullRate,
    };
  }
  if (/(^env$|environment|环境)/.test(nameLow)) {
    return {
      columnName: name,
      generator: 'enum_list',
      options: ['DEV', 'TEST', 'UAT', 'PROD'],
      nullRate: baseNullRate,
    };
  }
  if (/(^role$|_role$|^level$|grade|tier|channel|source|type|category)/.test(nameLow) && !typeLow.includes('int')) {
    return {
      columnName: name,
      generator: 'enum_list',
      options: ['STANDARD', 'PREMIUM', 'ENTERPRISE'],
      nullRate: baseNullRate,
    };
  }
  if (/(amount|price|fee|cost|balance|salary|money|total_pay|discount|rate|金额|价格|费用)/.test(nameLow)) {
    return {
      columnName: name,
      generator: 'decimal_range',
      min: 1,
      max: 9999,
      nullRate: baseNullRate,
    };
  }
  if (/(^age$|_age$|年龄)/.test(nameLow)) {
    return { columnName: name, generator: 'int_range', min: 18, max: 65, nullRate: baseNullRate };
  }
  if (/(order_no|bill_no|serial_no|biz_no|ticket_no|code$|_sn$)/.test(nameLow) && !typeLow.includes('int')) {
    return {
      columnName: name,
      generator: 'regex_simple',
      pattern: 'NO-[0-9]{8}',
      nullRate: baseNullRate,
    };
  }

  // 5. Data type inference
  if (typeLow.includes('bool') || typeLow === 'bit' || typeLow === 'tinyint(1)') {
    return {
      columnName: name,
      generator: 'enum_list',
      options: typeLow.includes('bool') ? ['true', 'false'] : ['0', '1'],
      nullRate: baseNullRate,
    };
  }
  if (typeLow.includes('datetime') || typeLow.includes('timestamp')) {
    return {
      columnName: name,
      generator: 'datetime_range',
      pattern: '2024-01-01..2026-12-31',
      nullRate: baseNullRate,
    };
  }
  if (typeLow === 'date' || (typeLow.includes('date') && !typeLow.includes('update'))) {
    return {
      columnName: name,
      generator: 'date_range',
      pattern: '2024-01-01..2026-12-31',
      nullRate: baseNullRate,
    };
  }
  if (/(decimal|numeric|float|double|real|money)/.test(typeLow)) {
    return {
      columnName: name,
      generator: 'decimal_range',
      min: 0,
      max: 1000,
      nullRate: baseNullRate,
    };
  }
  if (/(int|serial|number|short|long|byte)/.test(typeLow)) {
    if (nameLow.endsWith('_id')) {
      return { columnName: name, generator: 'int_range', min: 1, max: 500, nullRate: baseNullRate };
    }
    return { columnName: name, generator: 'int_range', min: 0, max: 10000, nullRate: baseNullRate };
  }

  return {
    columnName: name,
    generator: 'auto',
    nullRate: baseNullRate,
  };
}

export function inferMockRulesForTable(
  columns: MockColumnSchemaHint[],
  foreignKeys: MockForeignKeyHint[] = [],
): MockDataColumnRule[] {
  return columns.map((col) => inferMockRuleForColumn(col, foreignKeys));
}

export function generateMockCellValue(
  rule: MockDataColumnRule,
  rowIndex: number,
  rng: SeededRng,
  fkSamples?: Record<string, unknown[]>,
): unknown {
  if (rule.generator === 'null') return null;

  const nullRate = Math.max(0, Math.min(1, Number(rule.nullRate ?? 0)));
  if (nullRate > 0 && rng() < nullRate) {
    return null;
  }

  switch (rule.generator) {
    case 'sequence': {
      const start = Number.isFinite(Number(rule.min)) ? Math.floor(Number(rule.min)) : 1;
      return start + rowIndex;
    }
    case 'chinese_name':
      return generateChineseName(rng);
    case 'phone_cn':
      return generateCnPhone(rng);
    case 'email':
      return generateEmail(rng, rowIndex);
    case 'id_card_cn':
      return generateCnIdCard(rng);
    case 'uuid':
      return generateUuidV4(rng);
    case 'int_range': {
      const min = Number.isFinite(Number(rule.min)) ? Number(rule.min) : 0;
      const max = Number.isFinite(Number(rule.max)) ? Number(rule.max) : 1000;
      return randInt(min, max, rng);
    }
    case 'decimal_range': {
      const min = Number.isFinite(Number(rule.min)) ? Number(rule.min) : 0;
      const max = Number.isFinite(Number(rule.max)) ? Number(rule.max) : 1000;
      const lo = Math.min(min, max);
      const hi = Math.max(min, max);
      const val = lo + rng() * (hi - lo);
      return Number(val.toFixed(2));
    }
    case 'date_range': {
      const { startMs, endMs } = parseDateBounds(rule);
      const ts = startMs + Math.floor(rng() * Math.max(1, endMs - startMs));
      return formatDateUtc(ts, false);
    }
    case 'datetime_range': {
      const { startMs, endMs } = parseDateBounds(rule);
      const ts = startMs + Math.floor(rng() * Math.max(1, endMs - startMs));
      return formatDateUtc(ts, true);
    }
    case 'enum_list': {
      const opts = (rule.options ?? []).map((s) => s.trim()).filter((s) => s.length > 0);
      if (opts.length === 0) return 'DEFAULT';
      return pick(opts, rng);
    }
    case 'fixed':
      return rule.pattern ?? '';
    case 'regex_simple':
      return generateSimpleRegexValue(rule.pattern || '[A-Z]{3}-[0-9]{5}', rng);
    case 'fk_sample': {
      const pool = fkSamples?.[rule.columnName];
      if (pool && pool.length > 0) {
        return pick(pool, rng);
      }
      const min = Number.isFinite(Number(rule.min)) ? Number(rule.min) : 1;
      const max = Number.isFinite(Number(rule.max)) ? Number(rule.max) : 100;
      return randInt(min, max, rng);
    }
    case 'auto':
    default: {
      const prefix = rule.columnName.replace(/[^A-Za-z0-9_\u4e00-\u9fa5]/g, '').slice(0, 14) || 'val';
      return `${prefix}_${String(rowIndex + 1).padStart(3, '0')}_${randInt(100, 999, rng)}`;
    }
  }
}

export function generateMockPreviewRows(
  rules: MockDataColumnRule[],
  count = 20,
  opts?: { seed?: number; fkSamples?: Record<string, unknown[]> },
): Record<string, unknown>[] {
  const safeCount = Math.max(0, Math.min(200, Math.floor(count)));
  const rng = createSeededRng(opts?.seed ?? 20260401);
  const rows: Record<string, unknown>[] = [];
  for (let i = 0; i < safeCount; i += 1) {
    const row: Record<string, unknown> = {};
    for (const rule of rules) {
      row[rule.columnName] = generateMockCellValue(rule, i, rng, opts?.fkSamples);
    }
    rows.push(row);
  }
  return rows;
}
