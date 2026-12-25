<template>
  <div class="section-card-wrapper">
    <el-card shadow="hover" class="operation-log-card">
      <template #header>
        <div class="table-actions-bar">
          <div class="section-title-wrap">
            <el-icon style="color: var(--c-accent);"><Tickets /></el-icon>
            <span>工单操作日志 (Operation Log)</span>
            <el-tag size="small" type="primary" effect="plain" style="margin-left: 8px;">
              全流程节点追踪 · 共 {{ logs.length }} 条记录
            </el-tag>
          </div>
          <div v-if="logs.length > 0" class="right-actions">
            <el-button
              size="small"
              type="primary"
              plain
              @click="isExpanded = !isExpanded"
            >
              {{ isExpanded ? '收起审计明细 ▲' : '展开完整操作审计明细 ▼' }}
            </el-button>
          </div>
        </div>
      </template>

      <!-- 默认横向简明流转流水线摘要 -->
      <div v-if="logs.length > 0" class="horizontal-log-summary-bar">
        <div
          v-for="(log, idx) in logs"
          :key="log.id || idx"
          class="summary-log-node"
        >
          <div class="node-icon-badge" :class="`badge-${getLogItemType(log.operationType)}`" />
          <div class="node-summary-text">
            <div class="node-action-title">{{ getOperationTypeLabel(log.operationType) }}</div>
            <div class="node-operator-sub">
              {{ log.operatorName || log.operatorIdCard }} · {{ formatTimeShort(log.createdTime) }}
            </div>
          </div>
          <div v-if="idx < logs.length - 1" class="node-connector-arrow">→</div>
        </div>
      </div>

      <!-- 展开后的纵向全量审计明细时间轴 -->
      <el-collapse-transition>
        <div v-if="isExpanded && logs.length > 0" class="full-log-timeline-wrapper">
          <el-divider content-position="left">
            <span class="timeline-divider-label">全流程防篡改审计明细时间轴</span>
          </el-divider>
          <el-timeline class="audit-timeline">
            <el-timeline-item
              v-for="(log, idx) in logs"
              :key="log.id || idx"
              :timestamp="log.createdTime"
              placement="top"
              :type="getLogItemType(log.operationType)"
            >
              <el-card shadow="never" class="timeline-item-card">
                <div class="timeline-item-head">
                  <el-tag
                    :type="getLogItemType(log.operationType)"
                    size="small"
                    effect="dark"
                    class="op-tag"
                  >
                    {{ getOperationTypeLabel(log.operationType) }}
                  </el-tag>
                  <span class="node-name-text">{{ log.nodeName || '操作节点' }}</span>
                  <el-divider direction="vertical" />
                  <span class="operator-text">
                    <el-icon style="vertical-align: middle;"><UserFilled /></el-icon>
                    {{ log.operatorName || log.operatorIdCard }}
                  </span>
                </div>
                <div v-if="log.comment" class="timeline-comment-box">
                  {{ log.comment }}
                </div>
              </el-card>
            </el-timeline-item>
          </el-timeline>
        </div>
      </el-collapse-transition>

      <div v-if="logs.length === 0" class="empty-logs-wrap">
        <el-empty description="暂无操作日志记录" :image-size="60" />
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { Tickets, UserFilled } from '@element-plus/icons-vue'
import {
  formatTimeShort,
  getLogItemType,
  getOperationTypeLabel
} from '../composables/useTicketFormatters'

withDefaults(
  defineProps<{
    logs?: any[]
  }>(),
  {
    logs: () => []
  }
)

const isExpanded = ref(false)
</script>

<style scoped>
.section-card-wrapper {
  width: 100%;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
}

.table-actions-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
  flex-wrap: wrap;
  gap: 8px;
}

.right-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.horizontal-log-summary-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 16px;
  background: var(--c-muted-bg);
  border-radius: 8px;
  border: 1px solid var(--c-border);
  overflow-x: auto;
  flex-wrap: nowrap;
}

.summary-log-node {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.node-icon-badge {
  width: 10px;
  height: 10px;
  margin: 11px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--c-text-4);
}

.node-icon-badge.badge-primary {
  background: var(--c-accent);
}

.node-icon-badge.badge-success {
  background: var(--c-success);
}

.node-icon-badge.badge-warning {
  background: var(--c-warning);
}

.node-icon-badge.badge-danger {
  background: var(--c-danger);
}

.node-summary-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.node-action-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--c-text);
}

.node-operator-sub {
  font-size: 11px;
  color: var(--c-text-3);
}

.node-connector-arrow {
  font-size: 14px;
  color: var(--c-text-4);
  margin: 0 6px;
}

.full-log-timeline-wrapper {
  margin-top: 14px;
}

.timeline-divider-label {
  font-size: 12px;
  color: var(--c-text-4);
}

.audit-timeline {
  padding: 12px 10px;
}

.timeline-item-card {
  border: 1px solid var(--c-border);
  border-radius: 6px;
}

.timeline-item-head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.op-tag {
  min-width: 80px;
  text-align: center;
}

.node-name-text {
  font-size: 13px;
  color: var(--c-text-2);
  font-weight: 600;
}

.operator-text {
  font-size: 13px;
  color: var(--c-text-3);
}

.timeline-comment-box {
  margin-top: 8px;
  font-size: 13px;
  color: var(--c-text-3);
  background: var(--c-muted-bg);
  padding: 6px 10px;
  border-radius: 4px;
  border-left: 3px solid var(--c-accent-border);
}

.empty-logs-wrap {
  padding: 16px;
  color: var(--c-text-3);
  text-align: center;
}
</style>
