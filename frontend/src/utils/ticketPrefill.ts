/**
 * 跨页面把一段 SQL 交给「新建工单」页预填（表结构对比、自动回滚脚本等）。
 * 只用 sessionStorage，关掉标签页即失效，不写进地址栏，避免长 SQL 撑爆 URL。
 */
const KEY = 'pacer.ticketPrefill'

export interface TicketPrefill {
  instanceId: number | string
  dbName: string
  sqlText: string
  rollbackSqlText?: string
  reason?: string
  /** DDL_CHANGE / DML_CHANGE：预选 SQL 子类型 */
  type?: 'DDL_CHANGE' | 'DML_CHANGE'
}

export function setTicketPrefill(p: TicketPrefill) {
  sessionStorage.setItem(KEY, JSON.stringify(p))
}

export function takeTicketPrefill(): TicketPrefill | null {
  const raw = sessionStorage.getItem(KEY)
  if (!raw) return null
  sessionStorage.removeItem(KEY)
  try {
    const p = JSON.parse(raw)
    if (p && p.instanceId && typeof p.sqlText === 'string') return p as TicketPrefill
  } catch (e) {
    // 忽略损坏的数据
  }
  return null
}
