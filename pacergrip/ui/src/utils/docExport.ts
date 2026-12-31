export interface DocColumnMeta {
  name: string;
  dataType: string;
  nullable: boolean;
  isPrimaryKey: boolean;
  defaultValue?: string | null;
  comment?: string | null;
}

export interface DocIndexMeta {
  name: string;
  unique: boolean;
  columns: string[];
  indexType?: string | null;
}

export interface DocForeignKeyMeta {
  name: string;
  columnName: string;
  referencedTable: string;
  referencedColumn: string;
  onDelete?: string | null;
  onUpdate?: string | null;
}

export interface DocTableMeta {
  name: string;
  tableType?: string | null;
  engine?: string | null;
  estimatedRows?: number | null;
  dataSizeKb?: number | null;
  comment?: string | null;
}

export interface DocRoutineMeta {
  name: string;
  kind: string;
  returnType?: string | null;
  definition?: string | null;
  comment?: string | null;
}

export interface DocDictionaryTableEntry {
  meta: DocTableMeta;
  columns: DocColumnMeta[];
  indexes: DocIndexMeta[];
  foreignKeys: DocForeignKeyMeta[];
}

export interface DocDictionaryInput {
  profileName: string;
  engineKey: string;
  engineDisplayName?: string;
  dbName: string;
  generatedAt: string;
  tables: DocDictionaryTableEntry[];
  routines?: DocRoutineMeta[];
}

export interface ZipArchiveEntry {
  name: string;
  data: Uint8Array | string;
}

// ==================== 1. Pure Zero-Dependency PKZIP Writer (STORE + CRC32) ====================

const CRC32_TABLE = (() => {
  const tbl = new Uint32Array(256);
  for (let i = 0; i < 256; i += 1) {
    let c = i;
    for (let k = 0; k < 8; k += 1) {
      c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    }
    tbl[i] = c >>> 0;
  }
  return tbl;
})();

export function computeCrc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i += 1) {
    crc = CRC32_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function writeU16LE(buf: Uint8Array, offset: number, value: number): void {
  buf[offset] = value & 0xff;
  buf[offset + 1] = (value >>> 8) & 0xff;
}

function writeU32LE(buf: Uint8Array, offset: number, value: number): void {
  buf[offset] = value & 0xff;
  buf[offset + 1] = (value >>> 8) & 0xff;
  buf[offset + 2] = (value >>> 16) & 0xff;
  buf[offset + 3] = (value >>> 24) & 0xff;
}

function toDosTimeDate(date: Date): { dosTime: number; dosDate: number } {
  const year = Math.max(1980, Math.min(2107, date.getFullYear()));
  const dosTime =
    ((date.getHours() & 0x1f) << 11) |
    ((date.getMinutes() & 0x3f) << 5) |
    ((Math.floor(date.getSeconds() / 2)) & 0x1f);
  const dosDate =
    (((year - 1980) & 0x7f) << 9) |
    (((date.getMonth() + 1) & 0x0f) << 5) |
    (date.getDate() & 0x1f);
  return { dosTime, dosDate };
}

/** Builds a spec-compliant PKZIP archive (STORE compression, UTF-8 names) for OOXML .docx/.xlsx. */
export function buildZipArchive(entries: ZipArchiveEntry[], now = new Date()): Uint8Array {
  const encoder = new TextEncoder();
  const { dosTime, dosDate } = toDosTimeDate(now);

  interface PreparedEntry {
    nameBytes: Uint8Array;
    dataBytes: Uint8Array;
    crc: number;
    localOffset: number;
  }

  const prepared: PreparedEntry[] = [];
  let offset = 0;

  for (const entry of entries) {
    const cleanName = entry.name.replace(/^\/+/, '').replace(/\\/g, '/');
    const nameBytes = encoder.encode(cleanName);
    const dataBytes =
      typeof entry.data === 'string' ? encoder.encode(entry.data) : entry.data;
    const crc = computeCrc32(dataBytes);
    prepared.push({ nameBytes, dataBytes, crc, localOffset: offset });
    offset += 30 + nameBytes.length + dataBytes.length;
  }

  const centralStart = offset;
  let centralSize = 0;
  for (const p of prepared) {
    centralSize += 46 + p.nameBytes.length;
  }

  const totalSize = centralStart + centralSize + 22;
  const out = new Uint8Array(totalSize);
  let pos = 0;

  // Local file headers + file data
  for (const p of prepared) {
    writeU32LE(out, pos, 0x04034b50); // Local file header signature
    writeU16LE(out, pos + 4, 20); // Version needed (2.0)
    writeU16LE(out, pos + 6, 0x0800); // UTF-8 filename flag
    writeU16LE(out, pos + 8, 0); // Method: STORE
    writeU16LE(out, pos + 10, dosTime);
    writeU16LE(out, pos + 12, dosDate);
    writeU32LE(out, pos + 14, p.crc);
    writeU32LE(out, pos + 18, p.dataBytes.length);
    writeU32LE(out, pos + 22, p.dataBytes.length);
    writeU16LE(out, pos + 26, p.nameBytes.length);
    writeU16LE(out, pos + 28, 0); // Extra length
    pos += 30;
    out.set(p.nameBytes, pos);
    pos += p.nameBytes.length;
    out.set(p.dataBytes, pos);
    pos += p.dataBytes.length;
  }

  // Central directory headers
  for (const p of prepared) {
    writeU32LE(out, pos, 0x02014b50); // Central directory signature
    writeU16LE(out, pos + 4, 20); // Version made by
    writeU16LE(out, pos + 6, 20); // Version needed
    writeU16LE(out, pos + 8, 0x0800); // UTF-8 flag
    writeU16LE(out, pos + 10, 0); // Method: STORE
    writeU16LE(out, pos + 12, dosTime);
    writeU16LE(out, pos + 14, dosDate);
    writeU32LE(out, pos + 16, p.crc);
    writeU32LE(out, pos + 20, p.dataBytes.length);
    writeU32LE(out, pos + 24, p.dataBytes.length);
    writeU16LE(out, pos + 28, p.nameBytes.length);
    writeU16LE(out, pos + 30, 0); // Extra length
    writeU16LE(out, pos + 32, 0); // Comment length
    writeU16LE(out, pos + 34, 0); // Disk number start
    writeU16LE(out, pos + 36, 0); // Internal attrs
    writeU32LE(out, pos + 38, 0); // External attrs
    writeU32LE(out, pos + 42, p.localOffset);
    pos += 46;
    out.set(p.nameBytes, pos);
    pos += p.nameBytes.length;
  }

  // End of Central Directory Record (EOCD)
  writeU32LE(out, pos, 0x06054b50);
  writeU16LE(out, pos + 4, 0); // Disk number
  writeU16LE(out, pos + 6, 0); // Start disk
  writeU16LE(out, pos + 8, prepared.length);
  writeU16LE(out, pos + 10, prepared.length);
  writeU32LE(out, pos + 12, centralSize);
  writeU32LE(out, pos + 16, centralStart);
  writeU16LE(out, pos + 20, 0); // ZIP comment length

  return out;
}

// ==================== 2. XML Escaping Helpers ====================

export function escapeXmlText(raw: unknown): string {
  const s = raw === null || raw === undefined ? '' : String(raw);
  // Strip XML 1.0 illegal control chars except tab/LF/CR
  const safe = s.replace(/[\x00-\x08\x0B\x0C\x0E-\x1F]/g, '');
  return safe
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

// ==================== 3. Word OOXML (.docx) Generator ====================

function wParagraph(
  text: string,
  opts?: { styleId?: string; bold?: boolean; colorHex?: string; fontSizeHalfPt?: number; spacingAfter?: number },
): string {
  const pStyle = opts?.styleId ? `<w:pStyle w:val="${opts.styleId}"/>` : '';
  const spacing =
    opts?.spacingAfter !== undefined ? `<w:spacing w:after="${opts.spacingAfter}"/>` : '';
  const pPr = pStyle || spacing ? `<w:pPr>${pStyle}${spacing}</w:pPr>` : '';

  const rProps: string[] = [];
  if (opts?.bold) rProps.push('<w:b/>');
  if (opts?.colorHex) rProps.push(`<w:color w:val="${opts.colorHex}"/>`);
  if (opts?.fontSizeHalfPt) {
    rProps.push(`<w:sz w:val="${opts.fontSizeHalfPt}"/><w:szCs w:val="${opts.fontSizeHalfPt}"/>`);
  }
  const rPr = rProps.length > 0 ? `<w:rPr>${rProps.join('')}</w:rPr>` : '';
  return `<w:p>${pPr}<w:r>${rPr}<w:t xml:space="preserve">${escapeXmlText(text)}</w:t></w:r></w:p>`;
}

function wTable(headers: string[], rows: string[][], colWidthsDxa: number[]): string {
  const gridCols = colWidthsDxa.map((w) => `<w:gridCol w:w="${w}"/>`).join('');
  const borders =
    '<w:tblBorders>' +
    '<w:top w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>' +
    '<w:left w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>' +
    '<w:bottom w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>' +
    '<w:right w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>' +
    '<w:insideH w:val="single" w:sz="4" w:space="0" w:color="E2E8F0"/>' +
    '<w:insideV w:val="single" w:sz="4" w:space="0" w:color="E2E8F0"/>' +
    '</w:tblBorders>';

  const makeRow = (cells: string[], isHeader: boolean) => {
    const trPr = isHeader ? '<w:trPr><w:tblHeader/></w:trPr>' : '';
    const tcs = cells
      .map((val, idx) => {
        const w = colWidthsDxa[idx] ?? 1600;
        const shd = isHeader ? '<w:shd w:val="clear" w:color="auto" w:fill="EEF4FF"/>' : '';
        const tcPr = `<w:tcPr><w:tcW w:w="${w}" w:type="dxa"/>${shd}</w:tcPr>`;
        return `<w:tc>${tcPr}${wParagraph(val, {
          bold: isHeader,
          colorHex: isHeader ? '1E3A8A' : '1E293B',
          fontSizeHalfPt: 18,
          spacingAfter: 40,
        })}</w:tc>`;
      })
      .join('');
    return `<w:tr>${trPr}${tcs}</w:tr>`;
  };

  const bodyRows = rows.map((r) => makeRow(r, false)).join('');
  return (
    `<w:tbl>` +
    `<w:tblPr><w:tblW w:w="9360" w:type="dxa"/>${borders}` +
    `<w:tblCellMar><w:top w:w="60" w:type="dxa"/><w:left w:w="90" w:type="dxa"/><w:bottom w:w="60" w:type="dxa"/><w:right w:w="90" w:type="dxa"/></w:tblCellMar>` +
    `</w:tblPr>` +
    `<w:tblGrid>${gridCols}</w:tblGrid>` +
    makeRow(headers, true) +
    bodyRows +
    `</w:tbl>`
  );
}

export function generateDataDictionaryDocxBytes(input: DocDictionaryInput): Uint8Array {
  const engineLabel = input.engineDisplayName || input.engineKey;
  const parts: string[] = [];

  parts.push(
    wParagraph(`数据库数据字典 — ${input.dbName}`, {
      styleId: 'Title',
      bold: true,
      colorHex: '0F172A',
      fontSizeHalfPt: 36,
      spacingAfter: 140,
    }),
  );
  parts.push(
    wParagraph(
      `数据源：${input.profileName} (${engineLabel})   |   数据库：${input.dbName}   |   表数量：${input.tables.length}   |   生成时间：${input.generatedAt}`,
      { colorHex: '475569', fontSizeHalfPt: 19, spacingAfter: 200 },
    ),
  );

  // Overview section
  parts.push(
    wParagraph('1. 对象目录总览', {
      styleId: 'Heading1',
      bold: true,
      colorHex: '1D4ED8',
      fontSizeHalfPt: 26,
      spacingAfter: 100,
    }),
  );
  const overviewRows = input.tables.map((t, idx) => [
    String(idx + 1),
    t.meta.name,
    t.meta.tableType || 'TABLE',
    String(t.columns.length),
    t.meta.estimatedRows != null ? String(t.meta.estimatedRows) : '-',
    t.meta.comment || '-',
  ]);
  parts.push(
    wTable(
      ['序号', '表名', '类型', '字段数', '预估行数', '说明'],
      overviewRows,
      [620, 2300, 1080, 860, 1100, 3400],
    ),
  );

  // Table details section
  parts.push(
    wParagraph('2. 表结构明细', {
      styleId: 'Heading1',
      bold: true,
      colorHex: '1D4ED8',
      fontSizeHalfPt: 26,
      spacingAfter: 100,
    }),
  );

  input.tables.forEach((tbl, idx) => {
    parts.push(
      wParagraph(`2.${idx + 1} ${tbl.meta.name}`, {
        styleId: 'Heading2',
        bold: true,
        colorHex: '0F172A',
        fontSizeHalfPt: 22,
        spacingAfter: 60,
      }),
    );
    if (tbl.meta.comment) {
      parts.push(
        wParagraph(`表备注：${tbl.meta.comment}`, {
          colorHex: '475569',
          fontSizeHalfPt: 18,
          spacingAfter: 80,
        }),
      );
    }
    const colRows = tbl.columns.map((c) => [
      c.name,
      c.dataType,
      c.isPrimaryKey ? 'PK' : '',
      c.nullable ? 'YES' : 'NO',
      c.defaultValue ?? '',
      c.comment ?? '',
    ]);
    parts.push(
      wTable(
        ['字段名', '数据类型', '主键', '可空', '默认值', '注释'],
        colRows,
        [1900, 1700, 620, 640, 1400, 3100],
      ),
    );

    if (tbl.indexes.length > 0) {
      parts.push(
        wParagraph('索引清单：', { bold: true, colorHex: '334155', fontSizeHalfPt: 18, spacingAfter: 40 }),
      );
      for (const ix of tbl.indexes) {
        parts.push(
          wParagraph(
            `• ${ix.name} (${ix.unique ? 'UNIQUE' : 'INDEX'}${ix.indexType ? ` / ${ix.indexType}` : ''})：${ix.columns.join(', ')}`,
            { colorHex: '334155', fontSizeHalfPt: 17, spacingAfter: 30 },
          ),
        );
      }
    }

    if (tbl.foreignKeys.length > 0) {
      parts.push(
        wParagraph('外键约束：', { bold: true, colorHex: '334155', fontSizeHalfPt: 18, spacingAfter: 40 }),
      );
      for (const fk of tbl.foreignKeys) {
        parts.push(
          wParagraph(
            `• ${fk.name}：${fk.columnName} → ${fk.referencedTable}.${fk.referencedColumn}${fk.onDelete ? ` [ON DELETE ${fk.onDelete}]` : ''}`,
            { colorHex: '334155', fontSizeHalfPt: 17, spacingAfter: 30 },
          ),
        );
      }
    }
    parts.push(wParagraph('', { spacingAfter: 80 }));
  });

  // Routines section
  if (input.routines && input.routines.length > 0) {
    parts.push(
      wParagraph('3. 函数 / 存储过程 / 触发器', {
        styleId: 'Heading1',
        bold: true,
        colorHex: '1D4ED8',
        fontSizeHalfPt: 26,
        spacingAfter: 100,
      }),
    );
    const routineRows = input.routines.map((r) => [
      r.name,
      r.kind,
      r.returnType ?? '-',
      r.comment ?? '-',
    ]);
    parts.push(
      wTable(['名称', '类型', '返回值', '说明'], routineRows, [2400, 1500, 1800, 3660]),
    );
  }

  const documentXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">` +
    `<w:body>${parts.join('')}` +
    `<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134"/></w:sectPr>` +
    `</w:body></w:document>`;

  const stylesXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">` +
    `<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="Microsoft YaHei"/><w:sz w:val="20"/></w:rPr></w:rPrDefault></w:docDefaults>` +
    `<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>` +
    `<w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/></w:style>` +
    `<w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/></w:style>` +
    `<w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/></w:style>` +
    `</w:styles>`;

  const contentTypesXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">` +
    `<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>` +
    `<Default Extension="xml" ContentType="application/xml"/>` +
    `<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>` +
    `<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>` +
    `</Types>`;

  const rootRelsXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">` +
    `<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>` +
    `</Relationships>`;

  const docRelsXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">` +
    `<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>` +
    `</Relationships>`;

  return buildZipArchive([
    { name: '[Content_Types].xml', data: contentTypesXml },
    { name: '_rels/.rels', data: rootRelsXml },
    { name: 'word/_rels/document.xml.rels', data: docRelsXml },
    { name: 'word/styles.xml', data: stylesXml },
    { name: 'word/document.xml', data: documentXml },
  ]);
}

// ==================== 4. Excel OOXML (.xlsx) & SpreadsheetML Generator ====================

function excelColLetters(colIndexZeroBased: number): string {
  let n = colIndexZeroBased + 1;
  let letters = '';
  while (n > 0) {
    const rem = (n - 1) % 26;
    letters = String.fromCharCode(65 + rem) + letters;
    n = Math.floor((n - 1) / 26);
  }
  return letters;
}

function buildWorksheetXml(
  headers: string[],
  rows: Array<Array<string | number | null | undefined>>,
  colWidths: number[],
): string {
  const colsXml = colWidths
    .map(
      (w, idx) =>
        `<col min="${idx + 1}" max="${idx + 1}" width="${w}" customWidth="1"/>`,
    )
    .join('');

  const allRows: Array<{ cells: Array<string | number | null | undefined>; isHeader: boolean }> = [
    { cells: headers, isHeader: true },
    ...rows.map((cells) => ({ cells, isHeader: false })),
  ];

  const rowsXml = allRows
    .map((r, rIdx) => {
      const rowNum = rIdx + 1;
      const cellsXml = r.cells
        .map((val, cIdx) => {
          const ref = `${excelColLetters(cIdx)}${rowNum}`;
          const styleIdx = r.isHeader ? 1 : 2;
          if (typeof val === 'number' && Number.isFinite(val)) {
            return `<c r="${ref}" s="${styleIdx}"><v>${val}</v></c>`;
          }
          const str = val === null || val === undefined ? '' : String(val);
          return `<c r="${ref}" t="inlineStr" s="${styleIdx}"><is><t xml:space="preserve">${escapeXmlText(str)}</t></is></c>`;
        })
        .join('');
      return `<row r="${rowNum}">${cellsXml}</row>`;
    })
    .join('');

  return (
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">` +
    `<cols>${colsXml}</cols>` +
    `<sheetData>${rowsXml}</sheetData>` +
    `</worksheet>`
  );
}

/** Builds a real multi-sheet OOXML .xlsx workbook ZIP archive (Overview + Columns + Indexes/FKs + Routines). */
export function generateDataDictionaryXlsxBytes(input: DocDictionaryInput): Uint8Array {
  const engineLabel = input.engineDisplayName || input.engineKey;

  const overviewRows = input.tables.map((t, idx) => [
    idx + 1,
    t.meta.name,
    t.meta.tableType || 'TABLE',
    t.columns.length,
    t.meta.estimatedRows ?? '-',
    t.meta.engine || engineLabel,
    t.meta.comment || '',
  ]);

  const columnRows: Array<Array<string | number>> = [];
  const constraintRows: Array<Array<string | number>> = [];

  for (const tbl of input.tables) {
    for (const c of tbl.columns) {
      columnRows.push([
        tbl.meta.name,
        tbl.meta.comment || '',
        c.name,
        c.dataType,
        c.isPrimaryKey ? 'PK' : '',
        c.nullable ? 'YES' : 'NO',
        c.defaultValue ?? '',
        c.comment ?? '',
      ]);
    }
    for (const ix of tbl.indexes) {
      constraintRows.push([
        tbl.meta.name,
        ix.unique ? 'UNIQUE INDEX' : 'INDEX',
        ix.name,
        ix.columns.join(', '),
        ix.indexType || '',
      ]);
    }
    for (const fk of tbl.foreignKeys) {
      constraintRows.push([
        tbl.meta.name,
        'FOREIGN KEY',
        fk.name,
        `${fk.columnName} -> ${fk.referencedTable}.${fk.referencedColumn}`,
        fk.onDelete ? `ON DELETE ${fk.onDelete}` : '',
      ]);
    }
  }

  const sheets: Array<{ name: string; xml: string }> = [
    {
      name: '目录总览',
      xml: buildWorksheetXml(
        ['序号', '表名', '类型', '字段数', '预估行数', '引擎', '表注释'],
        overviewRows,
        [8, 28, 14, 10, 14, 16, 40],
      ),
    },
    {
      name: '字段明细',
      xml: buildWorksheetXml(
        ['表名', '表注释', '字段名', '数据类型', '主键', '可空', '默认值', '字段注释'],
        columnRows,
        [24, 24, 24, 20, 8, 8, 18, 36],
      ),
    },
    {
      name: '索引与外键',
      xml: buildWorksheetXml(
        ['表名', '对象类型', '约束名称', '列 / 引用关系', '附加说明'],
        constraintRows.length > 0 ? constraintRows : [['(无)', '-', '-', '-', '-']],
        [24, 16, 26, 36, 24],
      ),
    },
  ];

  if (input.routines && input.routines.length > 0) {
    sheets.push({
      name: '函数与存储过程',
      xml: buildWorksheetXml(
        ['名称', '类型', '返回类型', '说明'],
        input.routines.map((r) => [r.name, r.kind, r.returnType ?? '-', r.comment ?? '']),
        [28, 16, 22, 42],
      ),
    });
  }

  const sheetDefs = sheets
    .map(
      (s, i) =>
        `<sheet name="${escapeXmlText(s.name)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>`,
    )
    .join('');

  const workbookXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" ` +
    `xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">` +
    `<sheets>${sheetDefs}</sheets></workbook>`;

  const wbRels =
    sheets
      .map(
        (_s, i) =>
          `<Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${i + 1}.xml"/>`,
      )
      .join('') +
    `<Relationship Id="rId${sheets.length + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>`;

  const workbookRelsXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${wbRels}</Relationships>`;

  const stylesXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">` +
    `<fonts count="2">` +
    `<font><sz val="10"/><name val="Calibri"/></font>` +
    `<font><b/><sz val="10"/><color rgb="FF1E3A8A"/><name val="Calibri"/></font>` +
    `</fonts>` +
    `<fills count="3">` +
    `<fill><patternFill patternType="none"/></fill>` +
    `<fill><patternFill patternType="gray125"/></fill>` +
    `<fill><patternFill patternType="solid"><fgColor rgb="FFEEF4FF"/><bgColor indexed="64"/></patternFill></fill>` +
    `</fills>` +
    `<borders count="2">` +
    `<border><left/><right/><top/><bottom/><diagonal/></border>` +
    `<border>` +
    `<left style="thin"><color rgb="FFCBD5E1"/></left>` +
    `<right style="thin"><color rgb="FFCBD5E1"/></right>` +
    `<top style="thin"><color rgb="FFCBD5E1"/></top>` +
    `<bottom style="thin"><color rgb="FFCBD5E1"/></bottom>` +
    `<diagonal/>` +
    `</border>` +
    `</borders>` +
    `<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>` +
    `<cellXfs count="3">` +
    `<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>` +
    `<xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1"/>` +
    `<xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1"/>` +
    `</cellXfs>` +
    `</styleSheet>`;

  const sheetOverrides = sheets
    .map(
      (_s, i) =>
        `<Override PartName="/xl/worksheets/sheet${i + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>`,
    )
    .join('');

  const contentTypesXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">` +
    `<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>` +
    `<Default Extension="xml" ContentType="application/xml"/>` +
    `<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>` +
    `<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>` +
    `${sheetOverrides}</Types>`;

  const rootRelsXml =
    `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>` +
    `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">` +
    `<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>` +
    `</Relationships>`;

  const zipEntries: ZipArchiveEntry[] = [
    { name: '[Content_Types].xml', data: contentTypesXml },
    { name: '_rels/.rels', data: rootRelsXml },
    { name: 'xl/workbook.xml', data: workbookXml },
    { name: 'xl/_rels/workbook.xml.rels', data: workbookRelsXml },
    { name: 'xl/styles.xml', data: stylesXml },
  ];

  sheets.forEach((s, i) => {
    zipEntries.push({ name: `xl/worksheets/sheet${i + 1}.xml`, data: s.xml });
  });

  return buildZipArchive(zipEntries);
}

/** Builds flat row records compatible with single-sheet tabular Excel export. */
export function buildDataDictionaryFlatRows(
  input: DocDictionaryInput,
): { columns: string[]; rows: Record<string, unknown>[] } {
  const columns = ['表名', '表注释', '字段名', '数据类型', '主键', '可空', '默认值', '字段注释'];
  const rows: Record<string, unknown>[] = [];
  for (const tbl of input.tables) {
    for (const c of tbl.columns) {
      rows.push({
        表名: tbl.meta.name,
        表注释: tbl.meta.comment ?? '',
        字段名: c.name,
        数据类型: c.dataType,
        主键: c.isPrimaryKey ? 'PK' : '',
        可空: c.nullable ? 'YES' : 'NO',
        默认值: c.defaultValue ?? '',
        字段注释: c.comment ?? '',
      });
    }
  }
  return { columns, rows };
}

// ==================== 5. Print-Grade PDF HTML Generator ====================

export function generateDataDictionaryPrintHtml(input: DocDictionaryInput): string {
  const engineLabel = input.engineDisplayName || input.engineKey;
  const totalCols = input.tables.reduce((acc, t) => acc + t.columns.length, 0);
  const totalIndexes = input.tables.reduce((acc, t) => acc + t.indexes.length, 0);

  const tocRows = input.tables
    .map(
      (t, idx) =>
        `<tr>
          <td class="tc">${idx + 1}</td>
          <td class="mono fw">${escapeXmlText(t.meta.name)}</td>
          <td>${escapeXmlText(t.meta.tableType || 'TABLE')}</td>
          <td class="tr">${t.columns.length}</td>
          <td class="tr">${t.meta.estimatedRows ?? '-'}</td>
          <td>${escapeXmlText(t.meta.comment || '-')}</td>
        </tr>`,
    )
    .join('');

  const tableBlocks = input.tables
    .map(
      (tbl, idx) => `
      <section class="tbl-block">
        <div class="tbl-head">
          <h2>2.${idx + 1} ${escapeXmlText(tbl.meta.name)}</h2>
          <span class="tbl-meta">${escapeXmlText(tbl.meta.tableType || 'TABLE')} · ${tbl.columns.length} 列${tbl.meta.estimatedRows != null ? ` · ~${tbl.meta.estimatedRows} 行` : ''}</span>
        </div>
        ${tbl.meta.comment ? `<p class="tbl-desc">${escapeXmlText(tbl.meta.comment)}</p>` : ''}
        <table>
          <thead>
            <tr>
              <th style="width:20%">字段名</th>
              <th style="width:18%">数据类型</th>
              <th style="width:7%" class="tc">主键</th>
              <th style="width:7%" class="tc">可空</th>
              <th style="width:16%">默认值</th>
              <th style="width:32%">字段说明</th>
            </tr>
          </thead>
          <tbody>
            ${tbl.columns
              .map(
                (c) => `<tr>
                  <td class="mono fw">${escapeXmlText(c.name)}</td>
                  <td class="mono type">${escapeXmlText(c.dataType)}</td>
                  <td class="tc">${c.isPrimaryKey ? '<span class="tag pk">PK</span>' : ''}</td>
                  <td class="tc">${c.nullable ? 'YES' : '<span class="tag nn">NO</span>'}</td>
                  <td class="mono">${escapeXmlText(c.defaultValue ?? '')}</td>
                  <td>${escapeXmlText(c.comment ?? '')}</td>
                </tr>`,
              )
              .join('')}
          </tbody>
        </table>
        ${
          tbl.indexes.length > 0
            ? `<div class="sub-meta"><strong>索引：</strong>${tbl.indexes
                .map(
                  (ix) =>
                    `<code>${escapeXmlText(ix.name)}</code>(${ix.unique ? 'UNIQUE' : 'IDX'}: ${escapeXmlText(ix.columns.join(', '))})`,
                )
                .join('；')}</div>`
            : ''
        }
        ${
          tbl.foreignKeys.length > 0
            ? `<div class="sub-meta"><strong>外键：</strong>${tbl.foreignKeys
                .map(
                  (fk) =>
                    `<code>${escapeXmlText(fk.columnName)}</code> → <code>${escapeXmlText(fk.referencedTable)}.${escapeXmlText(fk.referencedColumn)}</code>`,
                )
                .join('；')}</div>`
            : ''
        }
      </section>`,
    )
    .join('');

  const routineBlock =
    input.routines && input.routines.length > 0
      ? `<section class="tbl-block">
          <div class="tbl-head"><h2>3. 函数 / 存储过程 / 触发器</h2><span class="tbl-meta">${input.routines.length} 项</span></div>
          <table>
            <thead><tr><th>名称</th><th>类型</th><th>返回类型</th><th>备注</th></tr></thead>
            <tbody>
              ${input.routines
                .map(
                  (r) =>
                    `<tr><td class="mono fw">${escapeXmlText(r.name)}</td><td>${escapeXmlText(r.kind)}</td><td class="mono">${escapeXmlText(r.returnType ?? '-')}</td><td>${escapeXmlText(r.comment ?? '-')}</td></tr>`,
                )
                .join('')}
            </tbody>
          </table>
        </section>`
      : '';

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<title>数据库数据字典 - ${escapeXmlText(input.dbName)}</title>
<style>
  @page { size: A4 portrait; margin: 14mm 12mm; }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: "PingFang SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, sans-serif; color: #0f172a; font-size: 11.5px; line-height: 1.5; background: #ffffff; }
  .print-toolbar { display: flex; justify-content: flex-end; gap: 8px; padding: 10px 18px; background: #f8fafc; border-bottom: 1px solid #e2e8f0; }
  .print-toolbar button { padding: 6px 14px; border-radius: 6px; border: 1px solid #cbd5e1; background: #2563eb; color: #fff; font-size: 12px; cursor: pointer; }
  .sheet { max-width: 820px; margin: 0 auto; padding: 20px 24px 36px; }
  .cover { border-bottom: 2px solid #1d4ed8; padding-bottom: 12px; margin-bottom: 16px; }
  .cover h1 { margin: 0 0 6px; font-size: 21px; color: #0f172a; }
  .cover-meta { font-size: 11.5px; color: #475569; display: flex; flex-wrap: wrap; gap: 14px; }
  .kpi-strip { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin: 12px 0 18px; }
  .kpi-box { border: 1px solid #e2e8f0; border-radius: 6px; padding: 8px 10px; background: #f8fafc; }
  .kpi-label { font-size: 10.5px; color: #64748b; }
  .kpi-val { font-size: 16px; font-weight: 700; color: #0f172a; }
  h2 { font-size: 14px; margin: 0; color: #1e3a8a; }
  .section-title { font-size: 15px; color: #1d4ed8; margin: 18px 0 8px; padding-bottom: 4px; border-bottom: 1px solid #cbd5e1; }
  .tbl-block { margin-bottom: 18px; break-inside: avoid; page-break-inside: avoid; }
  .tbl-head { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 5px; }
  .tbl-meta { font-size: 10.5px; color: #64748b; }
  .tbl-desc { margin: 0 0 6px; padding: 4px 8px; background: #f8fafc; border-left: 3px solid #2563eb; color: #334155; }
  table { width: 100%; border-collapse: collapse; font-size: 11px; margin-bottom: 6px; }
  thead { display: table-header-group; }
  tr { break-inside: avoid; page-break-inside: avoid; }
  th, td { border: 1px solid #cbd5e1; padding: 4px 6px; text-align: left; vertical-align: top; word-break: break-word; }
  th { background: #eff6ff; color: #1e3a8a; font-weight: 600; }
  .mono { font-family: Consolas, Menlo, monospace; font-size: 10.5px; }
  .fw { font-weight: 600; }
  .type { color: #0369a1; }
  .tc { text-align: center; }
  .tr { text-align: right; }
  .tag { display: inline-block; padding: 0 4px; border-radius: 3px; font-size: 9.5px; font-weight: 700; }
  .tag.pk { background: #fef3c7; color: #b45309; }
  .tag.nn { background: #fee2e2; color: #b91c1c; }
  .sub-meta { font-size: 10.5px; color: #334155; margin-top: 3px; }
  .sub-meta code { font-family: Consolas, Menlo, monospace; background: #f1f5f9; padding: 0 3px; border-radius: 2px; }
  @media print {
    .print-toolbar { display: none !important; }
    .sheet { max-width: none; padding: 0; }
  }
</style>
</head>
<body>
  <div class="print-toolbar">
    <button onclick="window.print()">打印 / 另存为 PDF</button>
  </div>
  <div class="sheet">
    <header class="cover">
      <h1>数据库数据字典 — ${escapeXmlText(input.dbName)}</h1>
      <div class="cover-meta">
        <span>数据源：${escapeXmlText(input.profileName)}</span>
        <span>引擎：${escapeXmlText(engineLabel)}</span>
        <span>生成时间：${escapeXmlText(input.generatedAt)}</span>
      </div>
    </header>
    <div class="kpi-strip">
      <div class="kpi-box"><div class="kpi-label">数据表 / 视图</div><div class="kpi-val">${input.tables.length}</div></div>
      <div class="kpi-box"><div class="kpi-label">总字段数</div><div class="kpi-val">${totalCols}</div></div>
      <div class="kpi-box"><div class="kpi-label">索引总数</div><div class="kpi-val">${totalIndexes}</div></div>
      <div class="kpi-box"><div class="kpi-label">例程对象</div><div class="kpi-val">${input.routines?.length ?? 0}</div></div>
    </div>
    <h2 class="section-title">1. 对象目录总览</h2>
    <table>
      <thead>
        <tr>
          <th class="tc" style="width:7%">#</th>
          <th style="width:28%">表名</th>
          <th style="width:12%">类型</th>
          <th class="tr" style="width:9%">字段数</th>
          <th class="tr" style="width:12%">预估行数</th>
          <th style="width:32%">表说明</th>
        </tr>
      </thead>
      <tbody>${tocRows}</tbody>
    </table>
    <h2 class="section-title">2. 表结构详细说明</h2>
    ${tableBlocks}
    ${routineBlock}
  </div>
</body>
</html>`;
}

// ==================== 6. Browser Binary Download & Print Helpers ====================

export function downloadBinaryFile(filename: string, bytes: Uint8Array, mime: string): void {
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  const blob = new Blob([copy], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

/** Opens a print-ready hidden iframe (or popup fallback) to save/print the dictionary as PDF. */
export function triggerPrintPdfDocument(printHtml: string): boolean {
  if (typeof document === 'undefined' || typeof window === 'undefined') return false;
  try {
    const iframe = document.createElement('iframe');
    iframe.style.position = 'fixed';
    iframe.style.right = '0';
    iframe.style.bottom = '0';
    iframe.style.width = '0';
    iframe.style.height = '0';
    iframe.style.border = '0';
    document.body.appendChild(iframe);
    const doc = iframe.contentDocument || iframe.contentWindow?.document;
    if (!doc || !iframe.contentWindow) {
      iframe.remove();
      return false;
    }
    doc.open();
    doc.write(printHtml);
    doc.close();
    const win = iframe.contentWindow;
    setTimeout(() => {
      try {
        win.focus();
        win.print();
      } finally {
        setTimeout(() => iframe.remove(), 4000);
      }
    }, 150);
    return true;
  } catch {
    return false;
  }
}
