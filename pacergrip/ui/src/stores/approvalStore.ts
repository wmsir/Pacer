import { computed, reactive } from 'vue';
import {
  permissionRespondApproval,
  subscribeHostEvent,
  type ApprovalRequestPayload,
} from '../api/ipc';

interface PendingApprovalItem extends ApprovalRequestPayload {
  receivedAtMs: number;
  remainingSec: number;
}

const state = reactive<{
  queue: PendingApprovalItem[];
  submitting: boolean;
  errorMsg: string;
  listening: boolean;
}>({
  queue: [],
  submitting: false,
  errorMsg: '',
  listening: false,
});

let unlistenFn: (() => void) | null = null;
let countdownTimer: number | null = null;

function ensureCountdownRunning() {
  if (countdownTimer !== null || typeof window === 'undefined') return;
  countdownTimer = window.setInterval(() => {
    const now = Date.now();
    for (let i = state.queue.length - 1; i >= 0; i -= 1) {
      const item = state.queue[i];
      const elapsed = Math.floor((now - item.receivedAtMs) / 1000);
      item.remainingSec = Math.max(0, (item.timeoutSec || 120) - elapsed);
      if (item.remainingSec <= 0) {
        state.queue.splice(i, 1);
      }
    }
    if (state.queue.length === 0 && countdownTimer !== null) {
      window.clearInterval(countdownTimer);
      countdownTimer = null;
    }
  }, 1000);
}

export function useApprovalStore() {
  const activeRequest = computed<PendingApprovalItem | null>(() => state.queue[0] ?? null);
  const pendingCount = computed(() => state.queue.length);

  function enqueueRequest(payload: ApprovalRequestPayload) {
    if (state.queue.some((q) => q.approvalId === payload.approvalId)) return;
    state.queue.push({
      ...payload,
      receivedAtMs: Date.now(),
      remainingSec: payload.timeoutSec || 120,
    });
    ensureCountdownRunning();
  }

  async function initApprovalListener() {
    if (state.listening) return;
    state.listening = true;
    try {
      unlistenFn = await subscribeHostEvent<ApprovalRequestPayload>('permission:ask', (payload) => {
        enqueueRequest(payload);
      });
    } catch {
      state.listening = false;
    }
  }

  function disposeApprovalListener() {
    if (unlistenFn) {
      unlistenFn();
      unlistenFn = null;
    }
    state.listening = false;
    if (countdownTimer !== null && typeof window !== 'undefined') {
      window.clearInterval(countdownTimer);
      countdownTimer = null;
    }
  }

  async function decideActive(approved: boolean) {
    const current = activeRequest.value;
    if (!current || state.submitting) return;
    state.submitting = true;
    state.errorMsg = '';
    try {
      await permissionRespondApproval(current.approvalId, approved);
      state.queue.shift();
    } catch (err) {
      state.errorMsg = String(err);
      // Drop expired/missing item so the user is never stuck on a stale modal.
      state.queue.shift();
    } finally {
      state.submitting = false;
    }
  }

  return {
    state,
    activeRequest,
    pendingCount,
    enqueueRequest,
    initApprovalListener,
    disposeApprovalListener,
    decideActive,
  };
}
