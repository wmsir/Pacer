<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import {
  computeTxGuardCountdown,
  evaluateProdSafeModeCommit,
  loadTxAutoRollbackSeconds,
  saveTxAutoRollbackSeconds,
} from '../../utils/zenithStudioTools';

const props = defineProps<{
  inTransaction: boolean;
  profileName?: string;
  profileEnv?: string | null;
  database?: string | null;
  startedAtMs?: number | null;
  lastActivityMs?: number | null;
  busy?: boolean;
}>();

const emit = defineEmits<{
  (e: 'commit'): void;
  (e: 'rollback', reason?: 'manual' | 'idle_auto'): void;
  (e: 'notify', message: string, level?: 'info' | 'warn' | 'error'): void;
}>();

const nowMs = ref(Date.now());
const autoRollbackIdleSec = ref<number>(loadTxAutoRollbackSeconds());
const autoRollbackTriggeredForStart = ref<number | null>(null);

// PROD Safe-Mode Commit confirmation dialog
const prodDialogOpen = ref(false);
const prodConfirmInput = ref('');

let tickTimer: number | null = null;

onMounted(() => {
  tickTimer = window.setInterval(() => {
    if (props.inTransaction) {
      nowMs.value = Date.now();
    }
  }, 1000);
});

onBeforeUnmount(() => {
  if (tickTimer !== null) {
    window.clearInterval(tickTimer);
    tickTimer = null;
  }
});

watch(
  () => props.inTransaction,
  (active) => {
    nowMs.value = Date.now();
    if (!active) {
      prodDialogOpen.value = false;
      prodConfirmInput.value = '';
      autoRollbackTriggeredForStart.value = null;
    }
  },
);

const countdown = computed(() =>
  computeTxGuardCountdown({
    inTransaction: props.inTransaction,
    startedAtMs: props.startedAtMs ?? nowMs.value,
    lastActivityMs: props.lastActivityMs ?? props.startedAtMs ?? nowMs.value,
    nowMs: nowMs.value,
    autoRollbackIdleSec: autoRollbackIdleSec.value,
  }),
);

watch(
  () => countdown.value.shouldAutoRollback,
  (should) => {
    const startKey = props.startedAtMs ?? 1;
    if (should && props.inTransaction && autoRollbackTriggeredForStart.value !== startKey) {
      autoRollbackTriggeredForStart.value = startKey;
      emit('notify', '未提交事务空闲超时，已触发安全自动回滚 (ROLLBACK)', 'warn');
      emit('rollback', 'idle_auto');
    }
  },
);

const prodCheck = computed(() =>
  evaluateProdSafeModeCommit({
    env: props.profileEnv,
    database: props.database,
    typedConfirmation: prodConfirmInput.value,
  }),
);

function onChangeIdleSec() {
  autoRollbackIdleSec.value = saveTxAutoRollbackSeconds(autoRollbackIdleSec.value);
  emit(
    'notify',
    autoRollbackIdleSec.value > 0
      ? `已设置未提交事务空闲 ${autoRollbackIdleSec.value} 秒自动回滚保护`
      : '已关闭未提交事务自动回滚倒计时',
  );
}

function handleClickCommit() {
  if (prodCheck.value.required) {
    prodConfirmInput.value = '';
    prodDialogOpen.value = true;
    return;
  }
  emit('commit');
}

function confirmProdCommit() {
  if (!prodCheck.value.matched) {
    emit('notify', prodCheck.value.reason, 'warn');
    return;
  }
  prodDialogOpen.value = false;
  prodConfirmInput.value = '';
  emit('commit');
}
</script>

<template>
  <div
    v-if="inTransaction"
    class="utgb-banner"
    :class="`sev-${countdown.severity}`"
    role="status"
    aria-live="polite"
  >
    <div class="utgb-left">
      <span class="utgb-dot" />
      <strong class="utgb-title">未提交手动事务进行中</strong>
      <span v-if="profileEnv === 'PROD'" class="pill pill-prod">PROD Safe-Mode</span>
      <span class="utgb-meta">
        {{ profileName || '当前连接' }}{{ database ? ` / ${database}` : '' }}
      </span>
      <span class="utgb-timer" title="事务持续持锁时长">
        已持续 {{ countdown.formattedActive }}
      </span>
      <span
        v-if="countdown.formattedRemaining !== null"
        class="utgb-countdown"
        title="无操作空闲倒计时归零后自动执行 ROLLBACK 释放行锁"
      >
        空闲自动回滚倒计时 {{ countdown.formattedRemaining }}
      </span>
    </div>

    <div class="utgb-right">
      <label class="utgb-idle-label">
        <span>空闲保护</span>
        <select
          v-model.number="autoRollbackIdleSec"
          class="field utgb-select"
          :disabled="busy"
          @change="onChangeIdleSec"
        >
          <option :value="60">60 秒</option>
          <option :value="180">3 分钟</option>
          <option :value="300">5 分钟</option>
          <option :value="600">10 分钟</option>
          <option :value="0">关闭</option>
        </select>
      </label>

      <button
        type="button"
        class="btn btn-sm utgb-commit-btn"
        :disabled="busy"
        @click="handleClickCommit"
      >
        {{ prodCheck.required ? '安全校验并 COMMIT' : '一键 COMMIT' }}
      </button>
      <button
        type="button"
        class="btn btn-sm utgb-rollback-btn"
        :disabled="busy"
        @click="emit('rollback', 'manual')"
      >
        立即 ROLLBACK
      </button>
    </div>

    <!-- PROD Safe-Mode Commit Confirmation Dialog -->
    <div
      v-if="prodDialogOpen"
      class="modal-backdrop"
      @click.self="prodDialogOpen = false"
    >
      <div class="modal-card utgb-prod-modal" role="dialog" aria-modal="true" aria-label="PROD Safe-Mode 事务提交确认">
        <div class="modal-header">
          <span>PROD Safe-Mode 生产事务提交二次确认</span>
          <button type="button" class="icon-btn compact" @click="prodDialogOpen = false">×</button>
        </div>
        <div class="utgb-prod-body">
          <div class="utgb-prod-alert">
            您正在向 <strong>PROD 生产数据源（{{ profileName }} / {{ database || 'default' }}）</strong> 提交未提交事务（已持锁 {{ countdown.formattedActive }}）。
          </div>
          <p class="utgb-prod-tip">{{ prodCheck.reason }}</p>
          <input
            v-model="prodConfirmInput"
            class="field mono"
            :placeholder="`请输入确认口令：${prodCheck.expectedToken}`"
            @keydown.enter.prevent="confirmProdCommit"
          />
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-sm" @click="prodDialogOpen = false">取消</button>
          <button
            type="button"
            class="btn btn-sm utgb-rollback-btn"
            @click="
              prodDialogOpen = false;
              emit('rollback', 'manual');
            "
          >
            改为 ROLLBACK
          </button>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="!prodCheck.matched || busy"
            @click="confirmProdCommit"
          >
            确认提交 PROD 事务
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.utgb-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 5px 12px;
  border-bottom: 1px solid rgba(224, 168, 46, 0.55);
  background: var(--test-bg);
  color: var(--text-primary);
  font-size: 12px;
}

.utgb-banner.sev-warn {
  border-bottom-color: rgba(217, 119, 6, 0.7);
}

.utgb-banner.sev-critical {
  background: var(--prod-bg);
  border-bottom-color: rgba(229, 72, 77, 0.75);
}

.utgb-left,
.utgb-right {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.utgb-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: var(--test);
}

.sev-critical .utgb-dot {
  background: var(--prod);
}

.utgb-title {
  font-weight: 700;
}

.utgb-meta {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.utgb-timer,
.utgb-countdown {
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-elevated);
  border: 1px solid var(--border);
}

.utgb-idle-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--text-secondary);
}

.utgb-select {
  width: auto;
  padding: 1px 6px;
  font-size: 11px;
}

.utgb-commit-btn {
  background: #2ea043;
  border-color: #2ea043;
  color: #ffffff;
  font-weight: 600;
}

.utgb-rollback-btn {
  background: var(--prod);
  border-color: var(--prod);
  color: #ffffff;
  font-weight: 600;
}

.utgb-prod-modal {
  width: min(470px, 92vw);
}

.utgb-prod-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 4px 0 12px;
}

.utgb-prod-alert {
  padding: 9px 11px;
  border-radius: 6px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
  line-height: 1.5;
}

.utgb-prod-tip {
  margin: 0;
  font-size: 12px;
  color: var(--text-secondary);
}

.mono {
  font-family: var(--font-mono);
}
</style>
