<template>
  <div class="create-ticket-header-shell">
    <!-- 顶部导航与全局操作 -->
    <div class="workbench-header">
      <div class="header-left">
        <el-button class="back-btn" :icon="ArrowLeft" circle title="返回工单中心" @click="emit('back')" />
        <div class="header-titles">
          <div class="crumb-line">
            <span class="crumb-link" @click="emit('back')">SQL 工单中心</span>
            <span class="crumb-sep">/</span>
            <span>新建工单</span>
          </div>
          <h2 class="main-title">新建 SQL 变更工单</h2>
          <span class="sub-title">多库变更审批 · DML 影响行数事务级预检 · 回滚方案安全审计</span>
        </div>
      </div>
      <div class="header-right">
        <span class="hdr-pill" :class="enforceDryRun ? 'hdr-pill-danger' : 'hdr-pill-muted'">
          {{ enforceDryRun ? '强制预执行校验' : '推荐预执行校验' }}
        </span>
        <span class="hdr-pill hdr-pill-success">
          <span class="hdr-dot"></span>当前环境：{{ currentEnvTag }}
        </span>
        <el-button :icon="CopyDocument" @click="emit('open-new-window')">新窗口打开</el-button>
      </div>
    </div>

    <!-- 吸顶步骤导航：显示各环节完成度，点击快速定位 -->
    <div class="create-step-nav">
      <template v-for="(s, sIdx) in creationSteps" :key="s.key">
        <div
          class="step-nav-item"
          :class="{ 'is-done': s.done, 'is-required-pending': !s.done && s.required }"
          @click="emit('scroll-section', s.anchor)"
        >
          <span class="step-nav-circle">
            <el-icon v-if="s.done"><Check /></el-icon>
            <template v-else>{{ sIdx + 1 }}</template>
          </span>
          <span class="step-nav-text">
            <span class="step-nav-title">{{ s.title }}</span>
            <span class="step-nav-desc">{{ s.done ? '已完成' : (s.required ? '待完成' : '可选') }}</span>
          </span>
        </div>
        <div v-if="sIdx < creationSteps.length - 1" class="step-nav-line" :class="{ 'is-done': s.done }"></div>
      </template>
      <div class="step-nav-progress">
        <span class="progress-num">{{ creationProgress }}%</span>
        <span class="progress-label">就绪度</span>
      </div>
    </div>

    <!-- 自动保存草稿恢复提示条 -->
    <el-alert
      v-if="showDraftRecoveryBanner"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 14px;"
    >
      <template #title>
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; width: 100%;">
          <span>
            <b>检测到上次未提交的工单草稿</b>（保存于 {{ pendingDraftSavedAtLabel }}），可一键恢复已编写的 SQL 与变更配置。
          </span>
          <div style="display: flex; align-items: center; gap: 8px;">
            <el-button size="small" type="primary" @click="emit('apply-draft')">恢复上次草稿</el-button>
            <el-button size="small" link @click="emit('dismiss-draft')">丢弃草稿</el-button>
          </div>
        </div>
      </template>
    </el-alert>

    <!-- 重新发起 / 复制工单提示条 -->
    <el-alert
      v-if="cloneSourceTicket"
      type="success"
      show-icon
      :closable="false"
      style="margin-bottom: 16px; border: 1px solid var(--c-success);"
    >
      <template #title>
        <div style="display: flex; align-items: center; justify-content: space-between; width: 100%;">
          <span>
            <b>【重新发起 / 复制申请模式】</b> 已为您自动加载历史工单 <b>#{{ cloneSourceTicket.id }}</b> (状态: {{ cloneStatusText }}) 的全部配置、待执行 SQL 与回滚方案！
          </span>
          <el-button size="small" type="primary" link @click="emit('clear-clone')">清除提示</el-button>
        </div>
      </template>
    </el-alert>
  </div>
</template>

<script setup lang="ts">
import { ArrowLeft, Check, CopyDocument } from '@element-plus/icons-vue'

defineProps<{
  enforceDryRun: boolean
  currentEnvTag: string
  creationSteps: Array<{ key: string; title: string; anchor: string; done: boolean; required: boolean }>
  creationProgress: number
  showDraftRecoveryBanner: boolean
  pendingDraftSavedAtLabel: string
  cloneSourceTicket: any
  cloneStatusText: string
}>()

const emit = defineEmits<{
  (e: 'back'): void
  (e: 'open-new-window'): void
  (e: 'scroll-section', anchor: string): void
  (e: 'apply-draft'): void
  (e: 'dismiss-draft'): void
  (e: 'clear-clone'): void
}>()
</script>

<style scoped>
.workbench-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 14px;
  flex-wrap: wrap;
  gap: 12px;
  padding: 16px 20px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 12px;
  box-shadow: var(--shadow-sm);
}
.header-left { display: flex; align-items: center; gap: 14px; }
.back-btn { flex-shrink: 0; }
.crumb-line { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--c-text-4); margin-bottom: 2px; }
.crumb-link { cursor: pointer; color: var(--c-text-3); transition: color 0.15s; }
.crumb-link:hover { color: var(--c-accent); }
.crumb-sep { color: var(--c-text-4); }
.header-titles .main-title { font-size: 20px; font-weight: 800; color: var(--c-text); margin: 0; letter-spacing: 0.2px; }
.header-titles .sub-title { font-size: 12.5px; color: var(--c-text-3); margin-top: 4px; display: block; }
.header-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.hdr-pill { display: inline-flex; align-items: center; gap: 6px; height: 30px; padding: 0 12px; border-radius: 999px; font-size: 12.5px; font-weight: 600; border: 1px solid transparent; }
.hdr-pill-danger { background: var(--c-danger-soft); border-color: var(--c-danger-border); color: var(--c-danger-strong); }
.hdr-pill-muted { background: var(--c-subtle); border-color: var(--c-border); color: var(--c-text-2); }
.hdr-pill-success { background: var(--c-success-soft); border-color: var(--c-success-border); color: var(--c-success); }
.hdr-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--c-success); box-shadow: var(--shadow-sm); }
.create-step-nav {
  position: sticky;
  top: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  flex-shrink: 0;
  min-height: 54px;
  gap: 4px;
  padding: 10px 16px;
  margin-bottom: 4px;
  background: color-mix(in srgb, var(--c-surface) 94%, transparent);
  backdrop-filter: blur(8px);
  border: 1px solid var(--c-border);
  border-radius: 12px;
  box-shadow: var(--shadow-sm);
  overflow-x: auto;
  overflow-y: hidden;
}
.step-nav-item { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border-radius: 8px; cursor: pointer; flex-shrink: 0; transition: background 0.15s ease; }
.step-nav-item:hover { background: var(--c-subtle); }
.step-nav-circle { width: 26px; height: 26px; border-radius: 50%; display: flex; align-items: center; justify-content: center; font-size: 12px; font-weight: 800; background: var(--c-border); color: var(--c-text-2); transition: all 0.2s ease; }
.step-nav-item.is-required-pending .step-nav-circle { background: var(--c-accent-soft); color: var(--c-accent); box-shadow: inset 0 0 0 2px #93c5fd; }
.step-nav-item.is-done .step-nav-circle { background: var(--c-success); color: #ffffff; }
.step-nav-text { display: flex; flex-direction: column; line-height: 1.25; }
.step-nav-title { font-size: 13px; font-weight: 700; color: var(--c-text); }
.step-nav-desc { font-size: 11px; color: var(--c-text-4); }
.step-nav-item.is-done .step-nav-desc { color: var(--c-success); }
.step-nav-item.is-required-pending .step-nav-desc { color: var(--c-accent); }
.step-nav-line { flex: 1; min-width: 24px; height: 2px; border-radius: 2px; background: var(--c-border); }
.step-nav-line.is-done { background: var(--c-success); }
.step-nav-progress { margin-left: 12px; padding-left: 14px; border-left: 1px solid var(--c-border); display: flex; flex-direction: column; align-items: center; flex-shrink: 0; }
.progress-num { font-size: 17px; font-weight: 800; color: var(--c-accent); font-family: 'JetBrains Mono', Consolas, monospace; line-height: 1.1; }
.progress-label { font-size: 10.5px; color: var(--c-text-4); }
</style>
