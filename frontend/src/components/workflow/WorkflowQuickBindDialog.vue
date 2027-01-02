<template>
  <el-dialog
    title="绑定当前 BPMN 审批流程生效范围"
    :model-value="visible"
    width="680px"
    destroy-on-close
    append-to-body
    @update:model-value="emit('update:visible', $event)"
  >
    <div style="margin-bottom: 12px; font-size: 13px; color: var(--c-text-2); background: var(--c-success-soft); border: 1px solid var(--c-success-border); border-radius: 6px; padding: 10px 14px;">
      <div style="font-weight: 600; color: var(--c-success-strong); margin-bottom: 4px;">
        当前流程：{{ presetTitle }}
      </div>
      <div style="font-size: 12px; color: var(--c-success); line-height: 1.5;">
        <b>生效范围说明</b>：系统将根据此流程绑定的【工单类型】、【业务资源组】与【目标数据库】进行精确匹配，在创建工单时将直接展示对应的审批链路！
      </div>
    </div>

    <el-form label-width="120px" size="default">
      <el-form-item label="生效工单类型">
        <div style="display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; width: 100%;">
          <el-button size="small" type="primary" plain :icon="Select" @click="emit('select-all-types')">
            一键全选所有类型 (全部通用)
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['SQL_AUDIT', 'DML_CHANGE', 'DDL_CHANGE'])">
            仅全量 SQL 变更
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['DML_CHANGE'])">
            细分：仅 DML 变更
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['DDL_CHANGE'])">
            细分：仅 DDL 变更
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['DATA_EXPORT'])">
            仅敏感数据导出
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['PERMISSION'])">
            仅权限申请
          </el-button>
          <el-button size="small" type="info" plain @click="setTypes(['DATA_RECOVERY'])">
            仅应急数据修复
          </el-button>
          <el-button size="small" type="danger" plain :icon="CloseBold" @click="setTypes([])">
            清空
          </el-button>
        </div>

        <div style="width: 100%; border: 1px solid var(--c-border); border-radius: 8px; padding: 12px; background: var(--c-muted-bg);">
          <div style="margin-bottom: 12px;">
            <div style="font-size: 12px; font-weight: 700; color: var(--c-text); margin-bottom: 6px;">
              1. SQL 变更审核 (支持全量通用与 DML/DDL 细化定制)：
            </div>
            <el-checkbox-group :model-value="ticketTypes" style="display: flex; flex-wrap: wrap; gap: 10px; margin-left: 8px;" @update:model-value="setTypes">
              <el-checkbox value="SQL_AUDIT">
                <el-tag size="small" type="primary" effect="dark">SQL_AUDIT：全量 SQL 变更通用 (DML与DDL均适用)</el-tag>
              </el-checkbox>
              <el-checkbox value="DML_CHANGE">
                <el-tag size="small" type="success" effect="dark">DML_CHANGE：细化纯数据变更 (INSERT/UPDATE/DELETE)</el-tag>
              </el-checkbox>
              <el-checkbox value="DDL_CHANGE">
                <el-tag size="small" type="danger" effect="dark">DDL_CHANGE：细化库表结构变更 (CREATE/ALTER/DROP)</el-tag>
              </el-checkbox>
            </el-checkbox-group>
          </div>

          <div style="margin-bottom: 12px; border-top: 1px dashed var(--c-border); padding-top: 8px;">
            <div style="font-size: 12px; font-weight: 700; color: var(--c-text); margin-bottom: 6px;">2. 敏感数据导出申请：</div>
            <el-checkbox-group :model-value="ticketTypes" style="display: flex; flex-wrap: wrap; gap: 10px; margin-left: 8px;" @update:model-value="setTypes">
              <el-checkbox value="DATA_EXPORT">
                <el-tag size="small" type="warning" effect="dark">DATA_EXPORT：敏感数据导出与脱敏申请</el-tag>
              </el-checkbox>
            </el-checkbox-group>
          </div>

          <div style="margin-bottom: 12px; border-top: 1px dashed var(--c-border); padding-top: 8px;">
            <div style="font-size: 12px; font-weight: 700; color: var(--c-text); margin-bottom: 6px;">3. 权限与账号申请：</div>
            <el-checkbox-group :model-value="ticketTypes" style="display: flex; flex-wrap: wrap; gap: 10px; margin-left: 8px;" @update:model-value="setTypes">
              <el-checkbox value="PERMISSION">
                <el-tag size="small" type="info" effect="dark">PERMISSION：数据库权限开通与临时查询提权</el-tag>
              </el-checkbox>
            </el-checkbox-group>
          </div>

          <div style="border-top: 1px dashed var(--c-border); padding-top: 8px;">
            <div style="font-size: 12px; font-weight: 700; color: var(--c-text); margin-bottom: 6px;">4. 应急数据修复与恢复：</div>
            <el-checkbox-group :model-value="ticketTypes" style="display: flex; flex-wrap: wrap; gap: 10px; margin-left: 8px;" @update:model-value="setTypes">
              <el-checkbox value="DATA_RECOVERY">
                <el-tag size="small" type="danger" effect="plain" style="color: var(--c-danger-strong); border-color: var(--c-danger); font-weight: 600;">DATA_RECOVERY：生产应急数据修复与故障恢复</el-tag>
              </el-checkbox>
            </el-checkbox-group>
          </div>
        </div>
      </el-form-item>

      <el-form-item label="生效业务资源组">
        <div style="display: flex; gap: 8px; margin-bottom: 8px; width: 100%;">
          <el-button size="small" type="primary" plain :icon="Select" @click="emit('select-all-rgs')">
            一键全选所有资源组 ({{ availableResourceGroups.length }})
          </el-button>
          <el-button size="small" type="danger" plain :icon="CloseBold" @click="emit('clear-rgs')">
            全部取消 / 清空
          </el-button>
        </div>
        <el-select
          :model-value="resourceGroups"
          multiple
          filterable
          clearable
          collapse-tags
          collapse-tags-tooltip
          placeholder="请选择需要应用此流程的业务资源组"
          style="width: 100%;"
          @update:model-value="emit('update:resourceGroups', $event)"
        >
          <el-option v-for="rg in availableResourceGroups" :key="rg" :label="rg" :value="rg" />
        </el-select>
      </el-form-item>

      <el-form-item label="生效数据库范围">
        <el-radio-group :model-value="dbScopeMode" @update:model-value="handleScopeChange">
          <el-radio value="ALL">整个资源组全部数据库通用 (默认)</el-radio>
          <el-radio value="CUSTOM">细化定制指定具体数据库 (个性化生效)</el-radio>
        </el-radio-group>

        <div
          v-if="dbScopeMode === 'ALL'"
          style="margin-top: 10px; width: 100%; padding: 10px 12px; background: var(--c-muted-bg); border: 1px solid var(--c-border); border-radius: 6px;"
        >
          <div style="font-size: 12px; font-weight: 600; color: var(--c-text-2); margin-bottom: 6px; display: flex; align-items: center; justify-content: space-between;">
            <span>所选资源组当前包含的全部数据库 (共 {{ currentGroupDatabases.length }} 个库)：</span>
            <el-tag size="small" type="success" effect="plain">全部通用生效</el-tag>
          </div>
          <div v-if="currentGroupDatabases.length > 0" style="display: flex; flex-wrap: wrap; gap: 6px; max-height: 120px; overflow-y: auto;">
            <el-tag v-for="db in currentGroupDatabases" :key="db" size="small" type="info" effect="light">{{ db }}</el-tag>
          </div>
          <div v-else style="font-size: 12px; color: var(--c-text-4);">暂未勾选任何业务资源组，请先在上方选择资源组</div>
        </div>
      </el-form-item>

      <el-form-item v-if="dbScopeMode === 'CUSTOM'" label="选择生效数据库">
        <div style="display: flex; gap: 8px; margin-bottom: 8px; width: 100%;">
          <el-button size="small" type="success" plain :icon="Select" @click="emit('select-all-dbs')">
            一键全选当前资源组全部数据库 ({{ currentGroupDatabases.length }})
          </el-button>
          <el-button size="small" type="danger" plain :icon="CloseBold" @click="emit('clear-dbs')">
            清空所选数据库
          </el-button>
        </div>
        <el-select
          :model-value="selectedDatabases"
          multiple
          filterable
          clearable
          collapse-tags
          collapse-tags-tooltip
          placeholder="搜索并勾选需要个性化定制此审批流的数据库 (实例/库名)"
          style="width: 100%;"
          @update:model-value="emit('update:selectedDatabases', $event)"
        >
          <el-option v-for="db in allDatabaseFlatOptions" :key="db.value" :label="db.label" :value="db.value">
            <div style="display: flex; justify-content: space-between; align-items: center;">
              <span style="font-weight: 500;">{{ db.label }}</span>
              <el-tag size="small" type="info" effect="plain">{{ db.type }}</el-tag>
            </div>
          </el-option>
        </el-select>
        <div style="font-size: 11px; color: var(--c-text-4); margin-top: 4px;">
          已提供全系统已接入的数据库实例与业务库供个性化绑定（共 {{ allDatabaseFlatOptions.length }} 个可用库）
        </div>
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="emit('update:visible', false)">取消</el-button>
      <el-button type="primary" :loading="loading" @click="emit('submit')">
        保存并立即生效绑定
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { CloseBold, Select } from '@element-plus/icons-vue'

defineProps<{
  visible: boolean
  loading: boolean
  presetTitle: string
  ticketTypes: string[]
  resourceGroups: string[]
  availableResourceGroups: string[]
  dbScopeMode: 'ALL' | 'CUSTOM'
  currentGroupDatabases: string[]
  selectedDatabases: string[]
  allDatabaseFlatOptions: Array<{ label: string; value: string; type: string }>
}>()

const emit = defineEmits<{
  (e: 'update:visible', val: boolean): void
  (e: 'update:ticketTypes', val: string[]): void
  (e: 'update:resourceGroups', val: string[]): void
  (e: 'update:dbScopeMode', val: 'ALL' | 'CUSTOM'): void
  (e: 'update:selectedDatabases', val: string[]): void
  (e: 'select-all-types'): void
  (e: 'select-all-rgs'): void
  (e: 'clear-rgs'): void
  (e: 'select-all-dbs'): void
  (e: 'clear-dbs'): void
  (e: 'scope-change', mode: string): void
  (e: 'submit'): void
}>()

const setTypes = (val: unknown) => {
  if (Array.isArray(val)) {
    emit('update:ticketTypes', val.map((v) => String(v)))
  }
}

const handleScopeChange = (val: string | number | boolean | undefined) => {
  const mode = val === 'CUSTOM' ? 'CUSTOM' : 'ALL'
  emit('update:dbScopeMode', mode)
  emit('scope-change', mode)
}
</script>
