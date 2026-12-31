<template>
  <div class="wf-legend-wrapper">
    <!-- 顶部 3 步编排引导向导条 -->
    <div class="wf-wizard-steps-bar">
      <div class="wf-wizard-step" :class="{ 'is-active': currentStepIndex === 1, 'is-finish': currentStepIndex > 1 }">
        <span class="wf-step-badge">1</span>
        <div class="wf-step-texts">
          <span class="wf-step-main">① 选定生效目标</span>
          <span class="wf-step-sub">选择业务资源组与目标数据库</span>
        </div>
      </div>
      <div class="wf-wizard-arrow">→</div>
      <div class="wf-wizard-step" :class="{ 'is-active': currentStepIndex === 2, 'is-finish': currentStepIndex > 2 }">
        <span class="wf-step-badge">2</span>
        <div class="wf-step-texts">
          <span class="wf-step-main">② 编排审批链路</span>
          <span class="wf-step-sub">拖拽或添加审批角色组与智能排他网关</span>
        </div>
      </div>
      <div class="wf-wizard-arrow">→</div>
      <div class="wf-wizard-step" :class="{ 'is-active': currentStepIndex === 3, 'is-finish': isDeployed }">
        <span class="wf-step-badge">3</span>
        <div class="wf-step-texts">
          <span class="wf-step-main">③ 部署生效上线</span>
          <span class="wf-step-sub">一键下发至流程调度引擎</span>
        </div>
      </div>

      <el-button
        size="small"
        text
        type="primary"
        class="wf-legend-toggle"
        @click="legendExpanded = !legendExpanded"
      >
        {{ legendExpanded ? '收起图例说明' : '节点图例与编排提示' }}
      </el-button>
    </div>

    <!-- 可展开的 BPMN 节点图例与编排速查条 -->
    <div v-if="legendExpanded" class="wf-legend-strip">
      <div class="wf-legend-item">
        <span class="wf-symbol wf-sym-start" />
        <div>
          <div class="wf-item-title">开始 / 结束事件</div>
          <div class="wf-item-desc">工单发起与最终归档闭环</div>
        </div>
      </div>
      <div class="wf-legend-item">
        <span class="wf-symbol wf-sym-task">审</span>
        <div>
          <div class="wf-item-title">审批角色节点</div>
          <div class="wf-item-desc">支持按角色组、指定人员、会签/或签与 SLA 升级</div>
        </div>
      </div>
      <div class="wf-legend-item">
        <span class="wf-symbol wf-sym-gw">✕</span>
        <div>
          <div class="wf-item-title">智能排他网关</div>
          <div class="wf-item-desc">按影响行数或 DDL 条件自动路由高危/常规分支</div>
        </div>
      </div>
      <div class="wf-legend-item">
        <span class="wf-symbol wf-sym-svc">执</span>
        <div>
          <div class="wf-item-title">流式执行节点</div>
          <div class="wf-item-desc">事务级自动执行、自动留存回滚快照与存证</div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'

const props = withDefaults(
  defineProps<{
    currentStepIndex?: number
    isDeployed?: boolean
    defaultExpanded?: boolean
  }>(),
  {
    currentStepIndex: 1,
    isDeployed: false,
    defaultExpanded: false
  }
)

const legendExpanded = ref(props.defaultExpanded)
</script>

<style scoped>
.wf-legend-wrapper {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wf-wizard-steps-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  background: var(--c-surface);
  padding: 10px 18px;
  border-radius: 8px;
  border: 1px solid var(--c-border);
  box-shadow: var(--shadow-sm);
}

.wf-wizard-step {
  display: flex;
  align-items: center;
  gap: 10px;
  opacity: 0.65;
  transition: opacity 0.25s ease;
}

.wf-wizard-step.is-active {
  opacity: 1;
}

.wf-wizard-step.is-finish {
  opacity: 0.92;
}

.wf-step-badge {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--c-border);
  color: var(--c-text-2);
  font-weight: 700;
  font-size: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.wf-wizard-step.is-active .wf-step-badge {
  background: var(--c-accent);
  color: #ffffff;
}

.wf-wizard-step.is-finish .wf-step-badge {
  background: var(--c-success);
  color: #ffffff;
}

.wf-step-texts {
  display: flex;
  flex-direction: column;
}

.wf-step-main {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.wf-step-sub {
  font-size: 11px;
  color: var(--c-text-3);
}

.wf-wizard-arrow {
  color: var(--c-text-4);
  font-weight: 700;
  font-size: 14px;
}

.wf-legend-toggle {
  margin-left: auto;
  font-weight: 600;
}

.wf-legend-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 10px;
  padding: 10px 14px;
  border-radius: 8px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
}

.wf-legend-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--c-surface);
  border: 1px solid var(--c-subtle);
}

.wf-symbol {
  width: 26px;
  height: 26px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
}

.wf-sym-start {
  border-radius: 50%;
  border: 2.5px solid var(--c-success);
  background: var(--c-success-soft);
}

.wf-sym-task {
  border-radius: 5px;
  border: 1.5px solid var(--c-accent);
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.wf-sym-gw {
  transform: rotate(45deg) scale(0.82);
  border-radius: 3px;
  border: 1.5px solid var(--c-warning);
  background: var(--c-warning-soft);
  color: var(--c-warning);
}

.wf-sym-svc {
  border-radius: 5px;
  border: 1.5px solid var(--c-success);
  background: var(--c-success-soft);
  color: var(--c-success);
}

.wf-item-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text);
}

.wf-item-desc {
  font-size: 11px;
  color: var(--c-text-3);
}
</style>
