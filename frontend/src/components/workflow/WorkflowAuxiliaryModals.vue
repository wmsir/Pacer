<template>
  <div>
    <!-- SpEL 沙箱在线测试弹窗 -->
    <el-dialog
      title="SpEL 智能条件表达式沙箱测试"
      :model-value="sandboxVisible"
      width="580px"
      append-to-body
      @update:model-value="emit('update:sandboxVisible', $event)"
    >
      <el-form label-position="top" size="small">
        <el-form-item label="待测 SpEL 条件表达式：">
          <el-input v-model="sandboxForm.spelExpression" placeholder="#{affectRows > 2000 || hasDdl == true}" />
        </el-form-item>
        <div style="display: flex; gap: 16px; flex-wrap: wrap;">
          <el-form-item label="预估影响行数 (affectRows)">
            <el-input-number v-model="sandboxForm.affectRows" :min="0" :max="1000000" style="width: 160px;" />
          </el-form-item>
          <el-form-item label="包含 DDL 变更 (hasDdl)">
            <el-switch v-model="sandboxForm.hasDdl" active-text="包含 DDL" inactive-text="纯 DML" />
          </el-form-item>
          <el-form-item label="部署环境 (environment)">
            <el-select v-model="sandboxForm.environment" style="width: 140px;">
              <el-option label="PROD (生产)" value="PROD" />
              <el-option label="STAGE (预发)" value="STAGE" />
              <el-option label="TEST (测试)" value="TEST" />
            </el-select>
          </el-form-item>
        </div>

        <div v-if="sandboxResult" style="margin-top: 14px; padding: 12px; border-radius: 6px; background: var(--c-muted-bg); border: 1px solid var(--c-border);">
          <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 6px;">
            <span style="font-weight: 600;">求值结果：</span>
            <el-tag :type="sandboxResult.matched ? 'danger' : 'success'" effect="dark">
              {{ sandboxResult.matched ? '命中高危分支 (true)' : '命中常规低危分支 (false)' }}
            </el-tag>
            <el-tag v-if="sandboxResult.syntaxValid" type="success" size="small">语法合法</el-tag>
            <el-tag v-else type="danger" size="small">语法错误</el-tag>
          </div>
          <div style="font-size: 13px; color: var(--c-text-2);">{{ sandboxResult.explanation }}</div>
          <div v-if="sandboxResult.errorMessage" style="color: var(--c-danger); font-size: 12px; margin-top: 4px;">{{ sandboxResult.errorMessage }}</div>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="emit('update:sandboxVisible', false)">关闭</el-button>
        <el-button type="primary" :loading="sandboxLoading" @click="emit('execute-sandbox')">
          立即执行沙箱求值
        </el-button>
      </template>
    </el-dialog>

    <!-- 角色权限组成员维护与编辑弹窗 -->
    <el-dialog
      :title="`维护【${currentEditingRole?.label || ''}】角色权限组成员`"
      :model-value="roleMemberModalVisible"
      width="640px"
      destroy-on-close
      append-to-body
      @update:model-value="emit('update:roleMemberModalVisible', $event)"
    >
      <div style="margin-bottom: 12px; font-size: 13px; color: var(--c-text-3);">
        勾选系统人员将其分配至 <b>{{ currentEditingRole?.label }}</b> 角色组（支持按姓名/账号/部门实时搜索）：
      </div>
      <el-input
        :model-value="memberSearchKeyword"
        placeholder="搜索用户姓名 / 账号 / 部门..."
        size="small"
        clearable
        :prefix-icon="Search"
        style="margin-bottom: 10px;"
        @update:model-value="emit('update:memberSearchKeyword', $event)"
      />
      <div class="user-check-list-box" style="max-height: 340px; overflow-y: auto; border: 1px solid var(--c-border); border-radius: 6px; padding: 10px; background: var(--c-muted-bg);">
        <el-checkbox-group :model-value="selectedRoleUserIds" @update:model-value="handleRoleUserIdsChange">
          <div
            v-for="user in filteredAllUsers"
            :key="user.id"
            style="display: flex; align-items: center; justify-content: space-between; padding: 8px 10px; border-bottom: 1px dashed var(--c-border); background: var(--c-surface); margin-bottom: 4px; border-radius: 4px;"
          >
            <el-checkbox :value="user.id">
              <span style="font-weight: 600; color: var(--c-text);">{{ user.realName || user.username }}</span>
              <span style="color: var(--c-text-3); font-size: 12px; margin-left: 6px;">({{ user.department || '未分配部门' }})</span>
            </el-checkbox>
            <div style="display: flex; align-items: center; gap: 6px;">
              <span style="font-size: 11px; color: var(--c-text-4);">账号: {{ user.username }}</span>
              <el-tag size="small" :type="user.role === currentEditingRole?.key ? 'success' : 'info'" effect="light">
                {{ user.role === currentEditingRole?.key ? '本组成员' : `当前: ${user.role}` }}
              </el-tag>
            </div>
          </div>
        </el-checkbox-group>
      </div>
      <template #footer>
        <div style="display: flex; justify-content: space-between; align-items: center; width: 100%;">
          <el-button size="small" type="warning" plain @click="emit('go-roles')">
            前往「系统角色与权限管理」大盘
          </el-button>
          <div>
            <el-button @click="emit('update:roleMemberModalVisible', false)">取消</el-button>
            <el-button type="primary" :loading="saveRoleMembersLoading" @click="emit('save-role-members')">
              保存成员配置
            </el-button>
          </div>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { Search } from '@element-plus/icons-vue'

defineProps<{
  sandboxVisible: boolean
  sandboxLoading: boolean
  sandboxForm: {
    spelExpression: string
    affectRows: number
    hasDdl: boolean
    environment: string
  }
  sandboxResult: any
  roleMemberModalVisible: boolean
  currentEditingRole: any
  memberSearchKeyword: string
  selectedRoleUserIds: number[]
  filteredAllUsers: any[]
  saveRoleMembersLoading: boolean
}>()

const emit = defineEmits<{
  (e: 'update:sandboxVisible', val: boolean): void
  (e: 'execute-sandbox'): void
  (e: 'update:roleMemberModalVisible', val: boolean): void
  (e: 'update:memberSearchKeyword', val: string): void
  (e: 'update:selectedRoleUserIds', val: number[]): void
  (e: 'save-role-members'): void
  (e: 'go-roles'): void
}>()

const handleRoleUserIdsChange = (val: unknown) => {
  if (Array.isArray(val)) {
    emit('update:selectedRoleUserIds', val.map((v) => Number(v)))
  }
}
</script>
