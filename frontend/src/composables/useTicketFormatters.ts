export type ElementTagType = 'primary' | 'success' | 'warning' | 'danger' | 'info'

const TICKET_TYPE_LABELS: Record<string, string> = {
  SQL_AUDIT: 'SQL 变更审核',
  DML_CHANGE: 'DML 数据变更',
  DDL_CHANGE: 'DDL 结构变更',
  DATA_EXPORT: '敏感数据导出',
  PERMISSION: '权限申请',
  ACCOUNT: '账号申请',
  DB_TABLE: '库表申请',
  DATA_RECOVERY: '应急数据恢复'
}

const TICKET_STATUS_LABELS: Record<string, string> = {
  SUBMITTED: '已提交',
  AUDITING: '审批中',
  PENDING_APPROVAL: '待审批',
  APPROVED: '已审批待执行',
  EXECUTING: '执行中',
  WAITING_EXECUTION: '定时计划执行中',
  MANUAL_PROCESSING: '转DBA工具执行中',
  EXECUTED: '已执行归档',
  REJECTED: '已驳回',
  FAILED: '执行失败',
  CANCELLED: '已取消',
  TERMINATED: '已终止'
}

const OPERATION_TYPE_LABELS: Record<string, string> = {
  SUBMIT: '提交工单',
  APPROVE: '审批通过',
  REJECT: '审批驳回',
  SCHEDULED: '定时排期',
  RESCHEDULE: '定时任务调整',
  CANARY_BATCH: '灰度分批',
  MANUAL_DBA: '转DBA线下',
  EXECUTE: '立即触发',
  ENGINE_EXECUTE: '流式引擎执行',
  EXECUTE_SUCCESS: '执行成功',
  EXECUTE_FAIL: '执行失败',
  DBA_FEEDBACK: 'DBA反馈结果',
  ARCHIVE: '合规归档',
  REVOKE: '工单撤回',
  WITHDRAW: '工单撤回',
  TERMINATE: '主动终止',
  URGE: '加急催办'
}

export function getTicketTypeLabel(type?: string | null): string {
  if (!type) return 'SQL 变更审核'
  const key = String(type).trim().toUpperCase()
  return TICKET_TYPE_LABELS[key] || String(type)
}

export function getStatusType(status?: string | null): ElementTagType {
  switch (String(status || '').trim().toUpperCase()) {
    case 'APPROVED':
    case 'EXECUTING':
      return 'primary'
    case 'EXECUTED':
      return 'success'
    case 'WAITING_EXECUTION':
    case 'MANUAL_PROCESSING':
    case 'CANCELLED':
      return 'warning'
    case 'REJECTED':
    case 'FAILED':
      return 'danger'
    case 'TERMINATED':
    default:
      return 'info'
  }
}

export function getStatusLabel(status?: string | null): string {
  if (!status) return '-'
  const key = String(status).trim().toUpperCase()
  return TICKET_STATUS_LABELS[key] || String(status)
}

export function getOperationTypeLabel(type?: string | null): string {
  if (!type) return '-'
  const key = String(type).trim().toUpperCase()
  return OPERATION_TYPE_LABELS[key] || String(type)
}

export function getLogItemType(type?: string | null): ElementTagType {
  const key = String(type || '').trim().toUpperCase()
  if (key === 'SUBMIT' || key === 'ENGINE_EXECUTE') return 'primary'
  if (key === 'APPROVE' || key === 'EXECUTE_SUCCESS' || key === 'DBA_FEEDBACK' || key === 'ARCHIVE') {
    return 'success'
  }
  if (key === 'REJECT' || key === 'EXECUTE_FAIL' || key === 'TERMINATE') return 'danger'
  if (key === 'SCHEDULED' || key === 'CANARY_BATCH' || key === 'RESCHEDULE' || key === 'URGE') {
    return 'warning'
  }
  return 'info'
}

export function formatTimeShort(timeStr?: string | null): string {
  if (!timeStr) return ''
  const trimmed = String(timeStr).trim()
  if (!trimmed) return ''
  if (trimmed.includes(' ')) {
    const parts = trimmed.split(/\s+/)
    return parts.length > 1 ? parts[1] : trimmed
  }
  const tIdx = trimmed.indexOf('T')
  if (tIdx >= 0) {
    return trimmed.slice(tIdx + 1).replace(/Z$/i, '').split('.')[0]
  }
  return trimmed
}

export function cleanApplicantName(name?: string | null): string {
  if (!name) return '系统'
  const cleaned = String(name).replace(/[\(（].*?[\)）]/g, '').trim()
  return cleaned || String(name).trim() || '系统'
}

export function getAvatarInitial(name?: string | null): string {
  const clean = cleanApplicantName(name)
  return clean ? clean.charAt(0) : '用'
}

export function useTicketFormatters() {
  return {
    getTicketTypeLabel,
    getStatusType,
    getStatusLabel,
    getOperationTypeLabel,
    getLogItemType,
    formatTimeShort,
    cleanApplicantName,
    getAvatarInitial
  }
}
