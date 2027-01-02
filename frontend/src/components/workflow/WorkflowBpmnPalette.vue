<template>
  <div class="bpmn-palette-panel">
    <div class="palette-panel-header">
      <div class="p-title-row">
        <el-icon><UserFilled /></el-icon>
        <span class="p-title">审批角色与引擎资产库</span>
      </div>
      <div class="p-sub-tip">拖拽插入 BPMN 流程节点</div>
    </div>

    <div class="palette-search-box">
      <el-input
        :model-value="searchKeyword"
        size="small"
        placeholder="搜索审批角色/人员/网关/节点..."
        clearable
        :prefix-icon="Search"
        @update:model-value="emit('update:searchKeyword', $event)"
      />
    </div>

    <div class="palette-scroll-content">
      <div class="palette-group">
        <div class="group-header">
          <el-icon><User /></el-icon>
          <span>系统审批角色权限组</span>
          <el-tag size="small" type="primary" effect="plain" class="count-tag">{{ roles.length }}</el-tag>
        </div>
        <div class="group-items-list">
          <div
            v-for="r in roles"
            :key="r.key"
            class="palette-card"
            :class="`palette-card-${r.key.toLowerCase()}`"
            draggable="true"
            @dragstart="emit('drag-start', $event, { type: 'ROLE', name: r.label, role: r.key })"
          >
            <div class="card-info">
              <div class="card-title-row">
                <span class="card-name">{{ r.label }}</span>
              </div>
              <div class="card-members-summary">
                <el-tag size="small" type="info" effect="plain" style="font-size: 10px; height: 18px; padding: 0 4px;">
                  {{ getRoleMembers(r.key).length }} 人
                </el-tag>
                <span class="member-names-preview" :title="getRoleMemberNames(r.key)">
                  {{ getRoleMemberNames(r.key) || '暂无成员' }}
                </span>
              </div>
            </div>
            <div class="card-actions-row">
              <el-button
                size="small"
                type="success"
                link
                title="编辑该角色组成员"
                @click.stop="emit('edit-role-members', r)"
              >
                <el-icon><Edit /></el-icon>
              </el-button>
              <el-button
                size="small"
                type="primary"
                link
                :icon="Plus"
                title="添加到画布流程"
                @click="emit('add-node', { type: 'ROLE', name: r.label, role: r.key })"
              />
            </div>
          </div>
        </div>
      </div>

      <div class="palette-group">
        <div class="group-header">
          <el-icon><Operation /></el-icon>
          <span>条件网关与服务引擎</span>
        </div>
        <div class="group-items-list">
          <div
            class="palette-card palette-card-gateway"
            draggable="true"
            @dragstart="emit('drag-start', $event, { type: 'GATEWAY', name: 'SpEL 排他智能网关', role: 'GATEWAY' })"
          >
            <div class="card-info">
              <span class="card-name">◇ SpEL 排他智能网关</span>
              <span class="card-sub">影响行数 / DDL 条件分流</span>
            </div>
            <el-button
              size="small"
              type="primary"
              link
              :icon="Plus"
              title="添加到画布流程"
              @click="emit('add-node', { type: 'GATEWAY', name: 'SpEL 排他智能网关', role: 'GATEWAY' })"
            />
          </div>

          <div
            class="palette-card palette-card-service"
            draggable="true"
            @dragstart="emit('drag-start', $event, { type: 'SERVICE', name: 'JDBC 安全流式执行', role: 'SERVICE' })"
          >
            <div class="card-info">
              <span class="card-name">JDBC 安全流式执行</span>
              <span class="card-sub">自动化流式引擎事务执行</span>
            </div>
            <el-button
              size="small"
              type="primary"
              link
              :icon="Plus"
              title="添加到画布流程"
              @click="emit('add-node', { type: 'SERVICE', name: 'JDBC 安全流式执行', role: 'SERVICE' })"
            />
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { Edit, Operation, Plus, Search, User, UserFilled } from '@element-plus/icons-vue'

defineProps<{
  searchKeyword: string
  roles: Array<{ key: string; label: string; roleName: string; color: string; description?: string }>
  getRoleMembers: (roleKey: string) => any[]
  getRoleMemberNames: (roleKey: string) => string
}>()

const emit = defineEmits<{
  (e: 'update:searchKeyword', val: string): void
  (e: 'drag-start', event: DragEvent, item: { type: string; name: string; role: string }): void
  (e: 'edit-role-members', role: any): void
  (e: 'add-node', item: { type: string; name: string; role: string }): void
}>()
</script>

<style scoped>
.bpmn-palette-panel { width: 280px; flex-shrink: 0; background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 8px; display: flex; flex-direction: column; box-shadow: var(--shadow-sm); }
.palette-panel-header { padding: 12px 14px; background: var(--c-surface); border-bottom: 1px solid var(--c-border); border-top-left-radius: 8px; border-top-right-radius: 8px; }
.p-title-row { display: flex; align-items: center; gap: 6px; }
.p-title { font-size: 14px; font-weight: 700; color: var(--c-text); }
.p-sub-tip { font-size: 11px; color: var(--c-text-3); margin-top: 2px; }
.palette-search-box { padding: 8px 12px; background: var(--c-surface); border-bottom: 1px solid var(--c-border); }
.palette-scroll-content { flex: 1; overflow-y: auto; padding: 10px; display: flex; flex-direction: column; gap: 12px; }
.palette-group { background: var(--c-surface); border: 1px solid var(--c-border); border-radius: 6px; padding: 8px; }
.group-header { display: flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 700; color: var(--c-text-2); margin-bottom: 8px; }
.count-tag { margin-left: auto; font-size: 11px; }
.group-items-list { display: flex; flex-direction: column; gap: 6px; }
.palette-card { display: flex; align-items: center; justify-content: space-between; padding: 6px 10px; background: var(--c-muted-bg); border: 1px solid var(--c-border-strong); border-radius: 6px; cursor: grab; transition: all 0.2s ease; user-select: none; }
.palette-card:hover { border-color: var(--c-accent); background: var(--c-accent-soft); transform: translateY(-1px); box-shadow: var(--shadow-sm); }
.palette-card:active { cursor: grabbing; }
.palette-card-dev_lead { border-left: 3px solid var(--c-accent); }
.palette-card-dba { border-left: 3px solid var(--c-danger); }
.palette-card-auditor { border-left: 3px solid var(--c-accent); }
.palette-card-admin { border-left: 3px solid var(--c-warning); }
.palette-card-ops { border-left: 3px solid var(--c-success); }
.palette-card-gateway { border-left: 3px solid var(--c-warning); background: var(--c-warning-soft); }
.palette-card-service { border-left: 3px solid var(--c-success); background: var(--c-success-soft); }
.card-info { display: flex; flex-direction: column; overflow: hidden; margin-right: 6px; }
.card-title-row { display: flex; align-items: center; justify-content: space-between; }
.card-members-summary { display: flex; align-items: center; gap: 6px; margin-top: 2px; }
.member-names-preview { font-size: 11px; color: var(--c-text-3); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 130px; }
.card-actions-row { display: flex; gap: 2px; align-items: center; }
.card-name { font-size: 12px; font-weight: 600; color: var(--c-text); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.card-sub { font-size: 10px; color: var(--c-text-3); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
</style>
