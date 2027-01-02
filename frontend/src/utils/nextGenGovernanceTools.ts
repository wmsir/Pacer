/**
 * P8 企业级数据治理、数据服务与协作 SQL 纯工具库
 * 涵盖：
 * 1. Ctrl+I 内联 AI SQL 改写行级 Diff 与响应抽取
 * 2. 字段级数据血缘 SVG 泳道拓扑布局与本地 SQL/ALTER 影响预解析
 * 3. 低代码 Data API OpenAPI 3.0 规范摘要与 cURL 调用示例生成
 * 4. 数据库内核参数分类与 CIS / 高并发调优基线归类统计
 * 5. 分屏 SQL 编辑器布局计算与 V__/R__/U__ 迁移脚本元数据解析
 */

// ==================== 1. 内联 AI SQL 改写行级 Diff ====================

export type InlineDiffKind = 'SAME' | 'REMOVED' | 'ADDED'

export interface InlineDiffLine {
  kind: InlineDiffKind
  oldLineNo: number | null
  newLineNo: number | null
  text: string
}

export interface InlineSqlDiffResult {
  lines: InlineDiffLine[]
  addedCount: number
  removedCount: number
  unchangedCount: number
  hasChanges: boolean
}

export function extractSqlFromAiResponse(raw: unknown): string {
  if (!raw) return ''
  if (typeof raw === 'object' && raw !== null) {
    const rec = raw as Record<string, unknown>
    const candidate =
      rec.rewrittenSql ??
      rec.optimizedSql ??
      rec.sql ??
      rec.result ??
      rec.suggestion ??
      ''
    if (typeof candidate === 'string' && candidate.trim()) {
      return extractSqlFromAiResponse(candidate)
    }
    return ''
  }
  const text = String(raw).trim()
  if (!text) return ''

  // 优先提取 ```sql ... ``` 或 ``` ... ``` 代码块
  const fencedSql = /```(?:sql|mysql|postgresql|pgsql|oracle|tsql)?\s*\r?\n([\s\S]*?)```/i.exec(text)
  if (fencedSql?.[1]?.trim()) {
    return fencedSql[1].trim()
  }

  // 若包含「改写后 SQL:」或「优化后 SQL:」引导，提取后续内容
  const labeled = /(?:改写后\s*SQL|优化后\s*SQL|推荐\s*SQL|Rewritten\s*SQL)\s*[:：]\s*\r?\n?([\s\S]+)/i.exec(text)
  if (labeled?.[1]?.trim()) {
    return labeled[1].trim()
  }

  return text
}

export function computeInlineSqlDiff(originalSql: string, rewrittenSql: string): InlineSqlDiffResult {
  const leftLines = (originalSql || '').replace(/\r\n/g, '\n').split('\n')
  const rightLines = (rewrittenSql || '').replace(/\r\n/g, '\n').split('\n')

  if ((originalSql || '').trim() === '' && (rewrittenSql || '').trim() === '') {
    return { lines: [], addedCount: 0, removedCount: 0, unchangedCount: 0, hasChanges: false }
  }

  const m = leftLines.length
  const n = rightLines.length

  // 大文件回退为逐行对齐避免 O(m*n) 矩阵过大
  if (m * n > 90000) {
    const lines: InlineDiffLine[] = []
    let added = 0
    let removed = 0
    let unchanged = 0
    const maxLen = Math.max(m, n)
    for (let i = 0; i < maxLen; i += 1) {
      const l = i < m ? leftLines[i] : undefined
      const r = i < n ? rightLines[i] : undefined
      if (l === r && l !== undefined) {
        unchanged += 1
        lines.push({ kind: 'SAME', oldLineNo: i + 1, newLineNo: i + 1, text: l })
      } else {
        if (l !== undefined) {
          removed += 1
          lines.push({ kind: 'REMOVED', oldLineNo: i + 1, newLineNo: null, text: l })
        }
        if (r !== undefined) {
          added += 1
          lines.push({ kind: 'ADDED', oldLineNo: null, newLineNo: i + 1, text: r })
        }
      }
    }
    return {
      lines,
      addedCount: added,
      removedCount: removed,
      unchangedCount: unchanged,
      hasChanges: added > 0 || removed > 0
    }
  }

  // 标准动态规划 LCS
  const dp: number[][] = Array.from({ length: m + 1 }, () => new Array<number>(n + 1).fill(0))
  for (let i = m - 1; i >= 0; i -= 1) {
    for (let j = n - 1; j >= 0; j -= 1) {
      if (leftLines[i] === rightLines[j]) {
        dp[i][j] = dp[i + 1][j + 1] + 1
      } else {
        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1])
      }
    }
  }

  const lines: InlineDiffLine[] = []
  let i = 0
  let j = 0
  let added = 0
  let removed = 0
  let unchanged = 0

  while (i < m && j < n) {
    if (leftLines[i] === rightLines[j]) {
      unchanged += 1
      lines.push({ kind: 'SAME', oldLineNo: i + 1, newLineNo: j + 1, text: leftLines[i] })
      i += 1
      j += 1
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      removed += 1
      lines.push({ kind: 'REMOVED', oldLineNo: i + 1, newLineNo: null, text: leftLines[i] })
      i += 1
    } else {
      added += 1
      lines.push({ kind: 'ADDED', oldLineNo: null, newLineNo: j + 1, text: rightLines[j] })
      j += 1
    }
  }
  while (i < m) {
    removed += 1
    lines.push({ kind: 'REMOVED', oldLineNo: i + 1, newLineNo: null, text: leftLines[i] })
    i += 1
  }
  while (j < n) {
    added += 1
    lines.push({ kind: 'ADDED', oldLineNo: null, newLineNo: j + 1, text: rightLines[j] })
    j += 1
  }

  return {
    lines,
    addedCount: added,
    removedCount: removed,
    unchangedCount: unchanged,
    hasChanges: added > 0 || removed > 0
  }
}

// ==================== 2. 字段级数据血缘 SVG 布局与 ALTER 影响解析 ====================

export interface ColumnLineageEdgeItem {
  id?: number | string
  sourceDb?: string
  sourceTable: string
  sourceColumn: string
  targetType?: string
  targetName: string
  targetColumn: string
  transformExpr?: string
  inheritedMaskLevel?: string
}

export interface LineageMaskMeta {
  level: string
  label: string
  fill: string
  stroke: string
  textColor: string
}

export function resolveMaskLevelMeta(rawLevel?: string): LineageMaskMeta {
  const norm = String(rawLevel || '').trim().toUpperCase()
  if (norm === 'L4' || norm.includes('L4')) {
    return { level: 'L4', label: 'L4 极敏感', fill: '#fee2e2', stroke: '#dc2626', textColor: '#991b1b' }
  }
  if (norm === 'L3' || norm.includes('L3')) {
    return { level: 'L3', label: 'L3 高敏感', fill: '#ffedd5', stroke: '#ea580c', textColor: '#9a3412' }
  }
  if (norm === 'L2' || norm.includes('L2')) {
    return { level: 'L2', label: 'L2 较敏感', fill: '#fef3c7', stroke: '#d97706', textColor: '#92400e' }
  }
  if (norm === 'L1' || norm.includes('L1')) {
    return { level: 'L1', label: 'L1 内部级', fill: '#dbeafe', stroke: '#2563eb', textColor: '#1e40af' }
  }
  return { level: 'NONE', label: '公开/未标级', fill: '#f1f5f9', stroke: '#94a3b8', textColor: '#475569' }
}

export interface LineageSvgNode {
  id: string
  side: 'SOURCE' | 'TARGET'
  tableOrObject: string
  columnName: string
  targetType?: string
  maskMeta: LineageMaskMeta
  x: number
  y: number
  width: number
  height: number
}

export interface LineageSvgEdge {
  id: string
  sourceNodeId: string
  targetNodeId: string
  pathD: string
  labelX: number
  labelY: number
  transformExpr: string
  maskMeta: LineageMaskMeta
  raw: ColumnLineageEdgeItem
}

export interface ColumnLineageSvgLayout {
  width: number
  height: number
  sourceNodes: LineageSvgNode[]
  targetNodes: LineageSvgNode[]
  edges: LineageSvgEdge[]
}

const MASK_RANK: Record<string, number> = { L4: 4, L3: 3, L2: 2, L1: 1, NONE: 0 }

export function buildColumnLineageSvgLayout(
  rawEdges: ColumnLineageEdgeItem[],
  options?: { width?: number; nodeWidth?: number; nodeHeight?: number; rowGap?: number }
): ColumnLineageSvgLayout {
  const width = Math.max(640, options?.width ?? 880)
  const nodeWidth = options?.nodeWidth ?? 250
  const nodeHeight = options?.nodeHeight ?? 52
  const rowGap = options?.rowGap ?? 18
  const padX = 28
  const padY = 44

  const cleaned = rawEdges.filter((e) => e && e.sourceTable && e.sourceColumn && e.targetName && e.targetColumn)
  if (cleaned.length === 0) {
    return { width, height: 180, sourceNodes: [], targetNodes: [], edges: [] }
  }

  const srcMap = new Map<string, { table: string; col: string; maskLevel: string }>()
  const tgtMap = new Map<string, { name: string; col: string; targetType: string; maskLevel: string }>()

  for (const e of cleaned) {
    const srcKey = `${e.sourceTable}.${e.sourceColumn}`
    const tgtKey = `${e.targetType || 'VIEW'}:${e.targetName}.${e.targetColumn}`
    const lvl = resolveMaskLevelMeta(e.inheritedMaskLevel).level

    const prevSrc = srcMap.get(srcKey)
    if (!prevSrc || (MASK_RANK[lvl] ?? 0) > (MASK_RANK[prevSrc.maskLevel] ?? 0)) {
      srcMap.set(srcKey, { table: e.sourceTable, col: e.sourceColumn, maskLevel: lvl })
    }
    const prevTgt = tgtMap.get(tgtKey)
    if (!prevTgt || (MASK_RANK[lvl] ?? 0) > (MASK_RANK[prevTgt.maskLevel] ?? 0)) {
      tgtMap.set(tgtKey, {
        name: e.targetName,
        col: e.targetColumn,
        targetType: e.targetType || 'VIEW',
        maskLevel: lvl
      })
    }
  }

  const rightX = width - padX - nodeWidth
  const sourceNodes: LineageSvgNode[] = []
  let idx = 0
  for (const [key, v] of srcMap.entries()) {
    sourceNodes.push({
      id: `src:${key}`,
      side: 'SOURCE',
      tableOrObject: v.table,
      columnName: v.col,
      maskMeta: resolveMaskLevelMeta(v.maskLevel),
      x: padX,
      y: padY + idx * (nodeHeight + rowGap),
      width: nodeWidth,
      height: nodeHeight
    })
    idx += 1
  }

  const targetNodes: LineageSvgNode[] = []
  idx = 0
  for (const [key, v] of tgtMap.entries()) {
    targetNodes.push({
      id: `tgt:${key}`,
      side: 'TARGET',
      tableOrObject: v.name,
      columnName: v.col,
      targetType: v.targetType,
      maskMeta: resolveMaskLevelMeta(v.maskLevel),
      x: rightX,
      y: padY + idx * (nodeHeight + rowGap),
      width: nodeWidth,
      height: nodeHeight
    })
    idx += 1
  }

  const srcLookup = new Map(sourceNodes.map((n) => [n.id, n]))
  const tgtLookup = new Map(targetNodes.map((n) => [n.id, n]))

  const edges: LineageSvgEdge[] = cleaned.map((e, eIdx) => {
    const sId = `src:${e.sourceTable}.${e.sourceColumn}`
    const tId = `tgt:${e.targetType || 'VIEW'}:${e.targetName}.${e.targetColumn}`
    const sNode = srcLookup.get(sId)!
    const tNode = tgtLookup.get(tId)!
    const x1 = sNode.x + sNode.width
    const y1 = sNode.y + sNode.height / 2
    const x2 = tNode.x
    const y2 = tNode.y + tNode.height / 2
    const bend = Math.max(60, (x2 - x1) * 0.45)
    const pathD = `M ${x1} ${y1} C ${x1 + bend} ${y1}, ${x2 - bend} ${y2}, ${x2} ${y2}`
    return {
      id: `edge_${eIdx}_${sId}_${tId}`,
      sourceNodeId: sId,
      targetNodeId: tId,
      pathD,
      labelX: Math.round((x1 + x2) / 2),
      labelY: Math.round((y1 + y2) / 2) - 6,
      transformExpr: e.transformExpr || `${e.sourceTable}.${e.sourceColumn}`,
      maskMeta: resolveMaskLevelMeta(e.inheritedMaskLevel),
      raw: e
    }
  })

  const maxRows = Math.max(sourceNodes.length, targetNodes.length)
  const height = Math.max(190, padY + maxRows * (nodeHeight + rowGap) + 24)
  return { width, height, sourceNodes, targetNodes, edges }
}

/**
 * 轻量级本地 SQL 字段投影解析器：用于在实时编写查询或服务端离线时即时预览字段级血缘
 */
export function extractLocalColumnLineageFromSql(sql: string, fallbackTarget = 'query_result'): ColumnLineageEdgeItem[] {
  if (!sql || !sql.trim()) return []
  const cleaned = sql
    .replace(/--[^\n]*/g, ' ')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/\s+/g, ' ')
    .trim()

  let targetName = fallbackTarget
  let targetType = 'QUERY'
  const viewMatch = /^CREATE\s+(?:OR\s+REPLACE\s+)?VIEW\s+[`"]?([\w.]+)[`"]?\s+AS\s+/i.exec(cleaned)
  if (viewMatch) {
    targetName = viewMatch[1].split('.').pop() || viewMatch[1]
    targetType = 'VIEW'
  }
  const insertMatch = /^INSERT\s+INTO\s+[`"]?([\w.]+)[`"]?(?:\s*\(([^)]+)\))?\s+SELECT\b/i.exec(cleaned)
  const insertTargetCols: string[] = []
  if (insertMatch) {
    targetName = insertMatch[1].split('.').pop() || insertMatch[1]
    targetType = 'TABLE'
    if (insertMatch[2]) {
      insertMatch[2].split(',').forEach((c) => {
        const cleanCol = c.replace(/[`"\s]/g, '')
        if (cleanCol) insertTargetCols.push(cleanCol)
      })
    }
  }

  const selectMatch = /\bSELECT\s+(?:DISTINCT\s+)?([\s\S]+?)\s+\bFROM\s+([\s\S]+?)(?:\bWHERE\b|\bGROUP\b|\bORDER\b|\bLIMIT\b|;|$)/i.exec(cleaned)
  if (!selectMatch) return []

  const selectClause = selectMatch[1]
  const fromClause = selectMatch[2]

  // 提取 FROM / JOIN 表及别名
  const aliasToTable = new Map<string, string>()
  let primaryTable = ''
  const tableRefRe = /(?:^|\bJOIN\s+|,\s*)[`"]?([\w.]+)[`"]?(?:\s+(?:AS\s+)?[`"]?([A-Za-z_]\w*)[`"]?)?/gi
  let tm: RegExpExecArray | null
  const reserved = new Set(['ON', 'WHERE', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'CROSS', 'JOIN', 'GROUP', 'ORDER', 'LIMIT', 'HAVING', 'UNION', 'SET'])
  while ((tm = tableRefRe.exec(fromClause)) !== null) {
    const rawTbl = tm[1].split('.').pop() || tm[1]
    if (!rawTbl || reserved.has(rawTbl.toUpperCase())) continue
    if (!primaryTable) primaryTable = rawTbl
    aliasToTable.set(rawTbl.toLowerCase(), rawTbl)
    const alias = tm[2]
    if (alias && !reserved.has(alias.toUpperCase())) {
      aliasToTable.set(alias.toLowerCase(), rawTbl)
    }
  }
  if (!primaryTable) return []

  // 按顶层逗号拆分投影列
  const items: string[] = []
  let depth = 0
  let cur = ''
  for (let i = 0; i < selectClause.length; i += 1) {
    const ch = selectClause[i]
    if (ch === '(') depth += 1
    else if (ch === ')') depth = Math.max(0, depth - 1)
    if (ch === ',' && depth === 0) {
      if (cur.trim()) items.push(cur.trim())
      cur = ''
    } else {
      cur += ch
    }
  }
  if (cur.trim()) items.push(cur.trim())

  const guessMaskLevel = (col: string): string => {
    const l = col.toLowerCase()
    if (l.includes('id_card') || l.includes('password') || l.includes('secret') || l.includes('bank_card')) return 'L4'
    if (l.includes('phone') || l.includes('mobile') || l.includes('email')) return 'L3'
    if (l.includes('address') || l.includes('name')) return 'L2'
    return 'NONE'
  }

  const edges: ColumnLineageEdgeItem[] = []
  items.forEach((rawExpr, idx) => {
    const asMatch = /^([\s\S]+?)\s+AS\s+[`"]?([A-Za-z_]\w*)[`"]?$/i.exec(rawExpr)
    let expr = asMatch ? asMatch[1].trim() : rawExpr.trim()
    let targetCol = insertTargetCols[idx] || (asMatch ? asMatch[2] : '')

    if (!asMatch) {
      const bareAlias = /^([`"\w.]+)\s+([A-Za-z_]\w*)$/.exec(expr)
      if (bareAlias) {
        expr = bareAlias[1]
        if (!targetCol) targetCol = bareAlias[2]
      }
    }

    // 查找表达式中所有 table.col 或独立标识符
    const qualifiedRe = /[`"]?([A-Za-z_]\w*)[`"]?\.[`"]?([A-Za-z_]\w*|\*)[`"]?/g
    let qm: RegExpExecArray | null
    let foundQualified = false
    while ((qm = qualifiedRe.exec(expr)) !== null) {
      foundQualified = true
      const tbl = aliasToTable.get(qm[1].toLowerCase()) || qm[1]
      const col = qm[2]
      const outCol = targetCol || (col === '*' ? '*' : col)
      edges.push({
        sourceTable: tbl,
        sourceColumn: col,
        targetType,
        targetName,
        targetColumn: outCol,
        transformExpr: expr,
        inheritedMaskLevel: guessMaskLevel(col)
      })
    }

    if (!foundQualified) {
      const cleanId = expr.replace(/[`"]/g, '').trim()
      if (cleanId === '*') {
        edges.push({
          sourceTable: primaryTable,
          sourceColumn: '*',
          targetType,
          targetName,
          targetColumn: targetCol || '*',
          transformExpr: '*',
          inheritedMaskLevel: 'NONE'
        })
      } else {
        const colMatch = /([A-Za-z_]\w*)\s*$/.exec(cleanId.replace(/\([^)]*\)/g, (m) => m))
        const innerIdent = /\(\s*(?:DISTINCT\s+)?[`"]?([A-Za-z_]\w*)[`"]?\s*\)/i.exec(cleanId)
        const srcCol = innerIdent?.[1] || colMatch?.[1] || ''
        if (srcCol && !/^(COUNT|SUM|AVG|MIN|MAX|NULL|TRUE|FALSE)$/i.test(srcCol)) {
          edges.push({
            sourceTable: primaryTable,
            sourceColumn: srcCol,
            targetType,
            targetName,
            targetColumn: targetCol || srcCol,
            transformExpr: expr,
            inheritedMaskLevel: guessMaskLevel(srcCol)
          })
        }
      }
    }
  })

  return edges
}

export interface AlterColumnImpactClause {
  tableName: string
  action: 'DROP_COLUMN' | 'MODIFY_COLUMN' | 'CHANGE_COLUMN' | 'RENAME_COLUMN'
  columnName: string
  newColumnName?: string
}

export function parseAlterColumnImpactLocal(ddlSql: string): AlterColumnImpactClause[] {
  if (!ddlSql || !ddlSql.trim()) return []
  const results: AlterColumnImpactClause[] = []
  const stmts = ddlSql.split(';').map((s) => s.trim()).filter(Boolean)
  for (const stmt of stmts) {
    const tblMatch = /\bALTER\s+TABLE\s+[`"]?(?:[\w]+\.)?([\w]+)[`"]?\s+([\s\S]+)/i.exec(stmt)
    if (!tblMatch) continue
    const tableName = tblMatch[1]
    const body = tblMatch[2]

    const dropRe = /\bDROP\s+(?:COLUMN\s+)?(?:IF\s+EXISTS\s+)?[`"]?([A-Za-z_]\w*)[`"]?/gi
    let m: RegExpExecArray | null
    while ((m = dropRe.exec(body)) !== null) {
      if (!/^(INDEX|KEY|FOREIGN|PRIMARY|CONSTRAINT|PARTITION)$/i.test(m[1])) {
        results.push({ tableName, action: 'DROP_COLUMN', columnName: m[1] })
      }
    }

    const modRe = /\bMODIFY\s+(?:COLUMN\s+)?[`"]?([A-Za-z_]\w*)[`"]?/gi
    while ((m = modRe.exec(body)) !== null) {
      results.push({ tableName, action: 'MODIFY_COLUMN', columnName: m[1] })
    }

    const chgRe = /\bCHANGE\s+(?:COLUMN\s+)?[`"]?([A-Za-z_]\w*)[`"]?\s+[`"]?([A-Za-z_]\w*)[`"]?/gi
    while ((m = chgRe.exec(body)) !== null) {
      results.push({ tableName, action: 'CHANGE_COLUMN', columnName: m[1], newColumnName: m[2] })
    }

    const renRe = /\bRENAME\s+COLUMN\s+[`"]?([A-Za-z_]\w*)[`"]?\s+TO\s+[`"]?([A-Za-z_]\w*)[`"]?/gi
    while ((m = renRe.exec(body)) !== null) {
      results.push({ tableName, action: 'RENAME_COLUMN', columnName: m[1], newColumnName: m[2] })
    }
  }
  return results
}

// ==================== 3. 低代码 Data API OpenAPI 3.0 摘要格式化 ====================

export interface OpenApiSpecSummary {
  valid: boolean
  openapiVersion: string
  title: string
  version: string
  endpointPath: string
  methods: string[]
  parameters: Array<{ name: string; location: string; required: boolean; schemaType: string }>
  securitySchemes: string[]
  prettyJson: string
}

export function formatOpenApiSpecSummary(specInput: unknown): OpenApiSpecSummary {
  let obj: Record<string, any> | null = null
  if (typeof specInput === 'string') {
    try {
      obj = JSON.parse(specInput)
    } catch {
      obj = null
    }
  } else if (specInput && typeof specInput === 'object') {
    obj = specInput as Record<string, any>
  }

  if (!obj || typeof obj !== 'object') {
    return {
      valid: false,
      openapiVersion: '3.0.3',
      title: '无效规范',
      version: '-',
      endpointPath: '',
      methods: [],
      parameters: [],
      securitySchemes: [],
      prettyJson: typeof specInput === 'string' ? specInput : ''
    }
  }

  const paths = obj.paths && typeof obj.paths === 'object' ? obj.paths : {}
  const pathKeys = Object.keys(paths)
  const endpointPath = pathKeys[0] || ''
  const pathItem = endpointPath ? paths[endpointPath] || {} : {}
  const methods = Object.keys(pathItem)
    .filter((k) => ['get', 'post', 'put', 'delete', 'patch'].includes(k.toLowerCase()))
    .map((m) => m.toUpperCase())

  const parameters: OpenApiSpecSummary['parameters'] = []
  const seenParams = new Set<string>()
  for (const mKey of Object.keys(pathItem)) {
    const op = pathItem[mKey]
    if (Array.isArray(op?.parameters)) {
      for (const p of op.parameters) {
        if (!p?.name || seenParams.has(p.name)) continue
        seenParams.add(p.name)
        parameters.push({
          name: String(p.name),
          location: String(p.in || 'query'),
          required: Boolean(p.required),
          schemaType: String(p.schema?.type || 'string')
        })
      }
    }
    const reqProps = op?.requestBody?.content?.['application/json']?.schema?.properties
    const reqList: string[] = Array.isArray(op?.requestBody?.content?.['application/json']?.schema?.required)
      ? op.requestBody.content['application/json'].schema.required
      : []
    if (reqProps && typeof reqProps === 'object') {
      for (const [k, v] of Object.entries<any>(reqProps)) {
        if (seenParams.has(k)) continue
        seenParams.add(k)
        parameters.push({
          name: k,
          location: 'body',
          required: reqList.includes(k),
          schemaType: String(v?.type || 'string')
        })
      }
    }
  }

  const secSchemes = obj.components?.securitySchemes
    ? Object.keys(obj.components.securitySchemes)
    : []

  return {
    valid: Boolean(obj.openapi && endpointPath),
    openapiVersion: String(obj.openapi || '3.0.3'),
    title: String(obj.info?.title || 'Published Data API'),
    version: String(obj.info?.version || '1.0.0'),
    endpointPath,
    methods,
    parameters,
    securitySchemes: secSchemes,
    prettyJson: JSON.stringify(obj, null, 2)
  }
}

export function buildCurlInvokeSnippet(
  pathSlug: string,
  params: Record<string, unknown> = {},
  tokenPlaceholder = '<YOUR_API_SCOPE_TOKEN>',
  origin = 'https://your-pacer-host'
): string {
  const cleanSlug = String(pathSlug || '').replace(/^\/+/, '')
  const cleanOrigin = origin.replace(/\/+$/, '')
  const bodyJson = JSON.stringify({ params }, null, 0)
  return [
    `curl -X POST "${cleanOrigin}/pacer/api/v1/nextgen-gov/data-apis/invoke/${cleanSlug}" \\`,
    `  -H "Content-Type: application/json" \\`,
    `  -H "X-Pacer-Api-Token: ${tokenPlaceholder}" \\`,
    `  -d '${bodyJson}'`
  ].join('\n')
}

// ==================== 4. 数据库内核参数分类与 CIS 调优体检 ====================

export type DbParamCategory =
  | 'SECURITY'
  | 'DURABILITY_LOG'
  | 'CONCURRENCY_LOCK'
  | 'MEMORY_BUFFER'
  | 'CHARSET_SQL_MODE'
  | 'OTHER'

export interface DbParamDiffEntry {
  name: string
  sourceValue: string
  targetValue: string
  changed: boolean
  category: DbParamCategory
  categoryLabel: string
  severity: 'CRITICAL' | 'HIGH' | 'WARN' | 'OK'
  baselineRule?: string
  recommendation?: string
}

const CATEGORY_LABELS: Record<DbParamCategory, string> = {
  SECURITY: '安全与认证',
  DURABILITY_LOG: '持久化与日志',
  CONCURRENCY_LOCK: '高并发与锁',
  MEMORY_BUFFER: '内存与缓冲池',
  CHARSET_SQL_MODE: '字符集与语义',
  OTHER: '其他内核参数'
}

export function categorizeDbParam(paramName: string): { category: DbParamCategory; label: string } {
  const p = String(paramName || '').trim().toLowerCase()
  if (
    /local_infile|ssl|tls|secure|password|auth|audit|symlink|grant|validate_password|require_secure|row_security/.test(p)
  ) {
    return { category: 'SECURITY', label: CATEGORY_LABELS.SECURITY }
  }
  if (/binlog|wal|fsync|flush_log|doublewrite|sync_|checkpoint|archive|log_file|redo|undo/.test(p)) {
    return { category: 'DURABILITY_LOG', label: CATEGORY_LABELS.DURABILITY_LOG }
  }
  if (/max_connections|thread|lock|deadlock|wait_timeout|isolation|concurrency|worker|pool_instances|parallel/.test(p)) {
    return { category: 'CONCURRENCY_LOCK', label: CATEGORY_LABELS.CONCURRENCY_LOCK }
  }
  if (/buffer|cache|memory|mem|sort_buffer|join_buffer|work_mem|shared_buffers|tmp_table|heap_table|sga|pga/.test(p)) {
    return { category: 'MEMORY_BUFFER', label: CATEGORY_LABELS.MEMORY_BUFFER }
  }
  if (/char|collation|sql_mode|timezone|time_zone|lower_case|encoding/.test(p)) {
    return { category: 'CHARSET_SQL_MODE', label: CATEGORY_LABELS.CHARSET_SQL_MODE }
  }
  return { category: 'OTHER', label: CATEGORY_LABELS.OTHER }
}

export function evaluateParamBaselineRule(
  name: string,
  value: string
): { severity: 'CRITICAL' | 'HIGH' | 'WARN' | 'OK'; rule?: string; recommendation?: string } {
  const p = String(name || '').toLowerCase()
  const v = String(value ?? '').trim().toLowerCase()
  if (p === 'local_infile' && (v === 'on' || v === '1' || v === 'true')) {
    return {
      severity: 'CRITICAL',
      rule: 'CIS-4.4 禁止客户端任意文件读取',
      recommendation: '生产实例应设置 local_infile = OFF 以防止 LOAD DATA LOCAL 泄密风险'
    }
  }
  if (p === 'fsync' && (v === 'off' || v === '0' || v === 'false')) {
    return {
      severity: 'CRITICAL',
      rule: 'CIS-PG 崩溃持久化保护',
      recommendation: '必须保持 fsync = on，避免主机掉电导致数据目录损坏'
    }
  }
  if (p === 'sync_binlog' && v !== '1' && v !== '') {
    return {
      severity: 'HIGH',
      rule: '双一高可靠持久化基线',
      recommendation: '建议生产核心库设置 sync_binlog = 1 确保主从崩溃零丢事务'
    }
  }
  if (p === 'innodb_flush_log_at_trx_commit' && v !== '1' && v !== '') {
    return {
      severity: 'HIGH',
      rule: 'InnoDB 双一事务持久性基线',
      recommendation: '金融及交易核心库建议设置为 1，避免主机异常重启丢失最近 1 秒已提交事务'
    }
  }
  if (p === 'character_set_server' && v && !v.includes('utf8mb4') && !v.includes('utf8')) {
    return {
      severity: 'WARN',
      rule: '统一字符集规范',
      recommendation: '建议统一使用 utf8mb4 以完整支持多语言与 Emoji 并避免隐式字符集转换索引失效'
    }
  }
  if (p === 'max_connections') {
    const num = Number(v)
    if (Number.isFinite(num) && num > 0 && num < 200) {
      return {
        severity: 'WARN',
        rule: '高并发连接池水位基线',
        recommendation: '生产实例 max_connections 偏低（<200），高并发突发易触发 Too many connections'
      }
    }
  }
  return { severity: 'OK' }
}

export function classifyParamDiffEntries(rawItems: Array<Record<string, any>>): {
  entries: DbParamDiffEntry[]
  stats: {
    total: number
    changedCount: number
    alertCount: number
    criticalCount: number
    byCategory: Record<DbParamCategory, number>
  }
} {
  const byCategory: Record<DbParamCategory, number> = {
    SECURITY: 0,
    DURABILITY_LOG: 0,
    CONCURRENCY_LOCK: 0,
    MEMORY_BUFFER: 0,
    CHARSET_SQL_MODE: 0,
    OTHER: 0
  }

  let changedCount = 0
  let alertCount = 0
  let criticalCount = 0

  const entries: DbParamDiffEntry[] = rawItems.map((it) => {
    const name = String(it.name || it.paramName || it.variableName || '')
    const sourceValue = String(it.sourceValue ?? it.leftValue ?? it.baselineValue ?? '')
    const targetValue = String(it.targetValue ?? it.rightValue ?? it.currentValue ?? it.value ?? '')
    const changed = typeof it.changed === 'boolean' ? it.changed : sourceValue !== targetValue
    const cat = categorizeDbParam(name)
    byCategory[cat.category] += 1

    const localEval = evaluateParamBaselineRule(name, targetValue || sourceValue)
    const serverSev = String(it.severity || '').toUpperCase()
    const severity: DbParamDiffEntry['severity'] =
      serverSev === 'CRITICAL' || serverSev === 'HIGH' || serverSev === 'WARN'
        ? (serverSev as DbParamDiffEntry['severity'])
        : localEval.severity

    if (changed) changedCount += 1
    if (severity !== 'OK') alertCount += 1
    if (severity === 'CRITICAL') criticalCount += 1

    return {
      name,
      sourceValue,
      targetValue,
      changed,
      category: cat.category,
      categoryLabel: cat.label,
      severity,
      baselineRule: it.baselineRule || it.rule || localEval.rule,
      recommendation: it.recommendation || it.advice || localEval.recommendation
    }
  })

  return {
    entries,
    stats: {
      total: entries.length,
      changedCount,
      alertCount,
      criticalCount,
      byCategory
    }
  }
}

// ==================== 5. 分屏 SQL 编辑器与迁移脚本元数据 ====================

export type SplitEditorMode = 'none' | 'horizontal' | 'vertical'

export function normalizeSplitMode(raw: unknown): SplitEditorMode {
  if (raw === 'horizontal' || raw === 'vertical') return raw
  return 'none'
}

export function computeSplitPaneSizes(
  mode: SplitEditorMode,
  primaryRatioPct = 52
): {
  isSplit: boolean
  primaryPct: number
  secondaryPct: number
  gridTemplateColumns: string
  gridTemplateRows: string
} {
  if (mode === 'none') {
    return {
      isSplit: false,
      primaryPct: 100,
      secondaryPct: 0,
      gridTemplateColumns: '1fr',
      gridTemplateRows: '1fr'
    }
  }
  const clamped = Math.min(75, Math.max(25, Math.round(primaryRatioPct)))
  const secondary = 100 - clamped
  if (mode === 'horizontal') {
    return {
      isSplit: true,
      primaryPct: clamped,
      secondaryPct: secondary,
      gridTemplateColumns: `${clamped}fr ${secondary}fr`,
      gridTemplateRows: '1fr'
    }
  }
  return {
    isSplit: true,
    primaryPct: clamped,
    secondaryPct: secondary,
    gridTemplateColumns: '1fr',
    gridTemplateRows: `${clamped}fr ${secondary}fr`
  }
}

export interface ParsedMigrationScriptMeta {
  scriptKind: 'VERSIONED' | 'REPEATABLE' | 'UNDO' | 'UNKNOWN'
  versionTag: string
  description: string
  label: string
}

export function parseMigrationScriptMeta(scriptName: string): ParsedMigrationScriptMeta | null {
  const clean = String(scriptName || '').trim()
  if (!clean) return null
  const vMatch = /^V(\d+(?:\.\d+){0,3})__([A-Za-z0-9_\-\u4e00-\u9fa5]+)\.sql$/i.exec(clean)
  if (vMatch) {
    return {
      scriptKind: 'VERSIONED',
      versionTag: `V${vMatch[1]}`,
      description: vMatch[2].replace(/_/g, ' '),
      label: '版本迁移 (V__)'
    }
  }
  const rMatch = /^R__([A-Za-z0-9_\-\u4e00-\u9fa5]+)\.sql$/i.exec(clean)
  if (rMatch) {
    return {
      scriptKind: 'REPEATABLE',
      versionTag: `R__${rMatch[1]}`,
      description: rMatch[1].replace(/_/g, ' '),
      label: '可重复脚本 (R__)'
    }
  }
  const uMatch = /^U(\d+(?:\.\d+){0,3})__([A-Za-z0-9_\-\u4e00-\u9fa5]+)\.sql$/i.exec(clean)
  if (uMatch) {
    return {
      scriptKind: 'UNDO',
      versionTag: `U${uMatch[1]}`,
      description: uMatch[2].replace(/_/g, ' '),
      label: '撤回回滚脚本 (U__)'
    }
  }
  return null
}
