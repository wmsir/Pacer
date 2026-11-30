/**
 * SQL 规范化工具（词法感知）：
 *  - 仅将字符串 / 引号标识符 / 注释之外的裸关键字转为大写；
 *  - 仅在顶层 `;` 处切分语句，每条非空语句以且仅以一个 `;` 结尾，
 *    `;` 紧跟在语句最后一个有效 token 之后（不会逐行追加分号）；
 *  - 保留原始换行与缩进。
 */

export const SQL_NORMALIZE_KEYWORDS: ReadonlySet<string> = new Set([
  'select', 'insert', 'update', 'delete', 'replace', 'merge', 'from', 'where', 'into', 'values',
  'set', 'and', 'or', 'not', 'null', 'is', 'in', 'like', 'between', 'exists', 'distinct', 'all',
  'join', 'left', 'right', 'inner', 'outer', 'full', 'cross', 'on', 'using', 'union',
  'group', 'by', 'order', 'asc', 'desc', 'limit', 'offset', 'having', 'as',
  'case', 'when', 'then', 'else', 'end',
  'create', 'table', 'alter', 'drop', 'truncate', 'add', 'modify', 'change', 'rename', 'column',
  'index', 'unique', 'primary', 'key', 'foreign', 'references', 'constraint', 'default',
  'if', 'view', 'comment', 'auto_increment'
])

const isWordStart = (c: string) => /[A-Za-z_]/.test(c)
const isWordChar = (c: string) => /[A-Za-z0-9_$]/.test(c)
const isDigit = (c: string) => c >= '0' && c <= '9'
const isSpace = (c: string) => c === ' ' || c === '\t' || c === '\n' || c === '\r' || c === '\f' || c === '\v'

export function normalizeSql(raw: string, keywords: ReadonlySet<string> = SQL_NORMALIZE_KEYWORDS): string {
  if (!raw || !raw.trim()) return ''
  const src = raw
  const n = src.length
  let out = ''
  // 当前语句内最后一个有效 token 结束后的输出位置（-1 表示当前语句尚无有效 token）
  let lastCodeEnd = -1
  // 最近一个非空白、非注释的字符（用于判断 `.` 之后的标识符，如 t.desc）
  let prevSignificant = ''
  let i = 0

  const markCode = () => { lastCodeEnd = out.length }

  while (i < n) {
    const c = src[i]
    const next = i + 1 < n ? src[i + 1] : ''

    // 行注释：-- 或 #
    if ((c === '-' && next === '-') || c === '#') {
      let j = i
      while (j < n && src[j] !== '\n') j++
      out += src.slice(i, j)
      i = j
      continue
    }

    // 块注释 /* ... */
    if (c === '/' && next === '*') {
      const endIdx = src.indexOf('*/', i + 2)
      const j = endIdx === -1 ? n : endIdx + 2
      out += src.slice(i, j)
      i = j
      continue
    }

    // 单引号字符串（支持 '' 与 \' 转义）
    if (c === '\'') {
      let j = i + 1
      while (j < n) {
        if (src[j] === '\\' && j + 1 < n) { j += 2; continue }
        if (src[j] === '\'') {
          if (src[j + 1] === '\'') { j += 2; continue }
          j++
          break
        }
        j++
      }
      out += src.slice(i, j)
      i = j
      markCode(); prevSignificant = '\''
      continue
    }

    // 双引号 / 反引号标识符（支持成对转义）
    if (c === '"' || c === '`') {
      let j = i + 1
      while (j < n) {
        if (src[j] === c) {
          if (src[j + 1] === c) { j += 2; continue }
          j++
          break
        }
        j++
      }
      out += src.slice(i, j)
      i = j
      markCode(); prevSignificant = c
      continue
    }

    // PostgreSQL 美元引号字符串 $tag$ ... $tag$
    if (c === '$') {
      const m = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(src.slice(i, i + 64))
      if (m) {
        const tag = m[0]
        const endIdx = src.indexOf(tag, i + tag.length)
        const j = endIdx === -1 ? n : endIdx + tag.length
        out += src.slice(i, j)
        i = j
        markCode(); prevSignificant = '$'
        continue
      }
    }

    // 顶层分号：语句结束
    if (c === ';') {
      if (lastCodeEnd >= 0) {
        out += ';'
      }
      // 空语句（连续分号或仅含注释）的多余分号直接丢弃
      lastCodeEnd = -1
      prevSignificant = ';'
      i++
      continue
    }

    // 数字（含 1e5 / 0x1F 之类），整体跳过，避免被识别为关键字
    if (isDigit(c)) {
      let j = i + 1
      while (j < n && (isWordChar(src[j]) || src[j] === '.')) j++
      out += src.slice(i, j)
      i = j
      markCode(); prevSignificant = '0'
      continue
    }

    // 标识符 / 关键字
    if (isWordStart(c)) {
      let j = i + 1
      while (j < n && isWordChar(src[j])) j++
      const word = src.slice(i, j)
      const isQualified = prevSignificant === '.'
      // 跟在 `.` 后或作为限定名前缀（word.xxx）时不视为关键字
      const followedByDot = src[j] === '.'
      if (!isQualified && !followedByDot && keywords.has(word.toLowerCase())) {
        out += word.toUpperCase()
      } else {
        out += word
      }
      i = j
      markCode(); prevSignificant = 'a'
      continue
    }

    if (isSpace(c)) {
      out += c
      i++
      continue
    }

    // 其它符号
    out += c
    i++
    markCode(); prevSignificant = c
  }

  // 末尾语句缺少分号时，在最后一个有效 token 后补齐
  if (lastCodeEnd >= 0) {
    out = out.slice(0, lastCodeEnd) + ';' + out.slice(lastCodeEnd)
  }
  return out
}

export default normalizeSql
