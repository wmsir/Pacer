<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import IdeIcon, { type IdeIconName } from './IdeIcon.vue';
import { clampPopupPosition } from '../utils/projectScripts';

export type ActionMenuEntry =
  | { kind: 'separator' }
  | { kind: 'header'; label: string }
  | {
      kind?: 'item';
      id: string;
      label: string;
      icon?: IdeIconName;
      shortcut?: string;
      badge?: string;
      checked?: boolean;
      danger?: boolean;
      disabled?: boolean;
      run: () => void;
    };

const props = withDefaults(
  defineProps<{
    open: boolean;
    anchorEl?: HTMLElement | null;
    x?: number | null;
    y?: number | null;
    align?: 'start' | 'end';
    title?: string;
    items: ActionMenuEntry[];
    minWidth?: number;
  }>(),
  {
    anchorEl: null,
    x: null,
    y: null,
    align: 'end',
    title: '',
    minWidth: 210,
  },
);

const emit = defineEmits<{
  (e: 'close'): void;
}>();

const menuRef = ref<HTMLDivElement | null>(null);
const pos = ref<{ x: number; y: number }>({ x: 8, y: 8 });
const activeIndex = ref<number>(-1);

const actionableIndices = computed<number[]>(() => {
  const out: number[] = [];
  props.items.forEach((entry, idx) => {
    if (entry.kind !== 'separator' && entry.kind !== 'header' && !entry.disabled) {
      out.push(idx);
    }
  });
  return out;
});

async function recomputePosition() {
  if (!props.open) return;
  await nextTick();
  const el = menuRef.value;
  const menuWidth = el?.offsetWidth || props.minWidth;
  const menuHeight = el?.offsetHeight || Math.min(380, props.items.length * 28 + 20);
  let rawX = props.x ?? 8;
  let rawY = props.y ?? 8;

  if (props.anchorEl) {
    const rect = props.anchorEl.getBoundingClientRect();
    rawX = props.align === 'end' ? rect.right - menuWidth : rect.left;
    rawY = rect.bottom + 4;
    if (rawY + menuHeight > window.innerHeight - 8 && rect.top - menuHeight - 4 >= 8) {
      rawY = rect.top - menuHeight - 4;
    }
  }
  pos.value = clampPopupPosition(
    rawX,
    rawY,
    menuWidth,
    menuHeight,
    window.innerWidth,
    window.innerHeight,
    8,
  );
}

watch(
  () => [props.open, props.anchorEl, props.x, props.y, props.items.length],
  () => {
    if (props.open) {
      activeIndex.value = -1;
      void recomputePosition();
    }
  },
  { immediate: true },
);

function handleSelect(entry: ActionMenuEntry) {
  if (entry.kind === 'separator' || entry.kind === 'header' || entry.disabled) return;
  emit('close');
  entry.run();
}

function onGlobalPointerDown(ev: MouseEvent) {
  if (!props.open) return;
  const target = ev.target as Node | null;
  if (target && menuRef.value?.contains(target)) return;
  if (target && props.anchorEl?.contains(target)) return;
  emit('close');
}

function onGlobalKeydown(ev: KeyboardEvent) {
  if (!props.open) return;
  if (ev.key === 'Escape') {
    ev.preventDefault();
    ev.stopPropagation();
    emit('close');
    return;
  }
  const indices = actionableIndices.value;
  if (indices.length === 0) return;
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    const curPos = indices.indexOf(activeIndex.value);
    activeIndex.value = indices[(curPos + 1) % indices.length];
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    const curPos = indices.indexOf(activeIndex.value);
    activeIndex.value = indices[curPos <= 0 ? indices.length - 1 : curPos - 1];
  } else if (ev.key === 'Enter' && activeIndex.value >= 0) {
    ev.preventDefault();
    handleSelect(props.items[activeIndex.value]);
  }
}

onMounted(() => {
  window.addEventListener('mousedown', onGlobalPointerDown, true);
  window.addEventListener('keydown', onGlobalKeydown, true);
  window.addEventListener('resize', recomputePosition);
});

onBeforeUnmount(() => {
  window.removeEventListener('mousedown', onGlobalPointerDown, true);
  window.removeEventListener('keydown', onGlobalKeydown, true);
  window.removeEventListener('resize', recomputePosition);
});
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      ref="menuRef"
      class="oi-menu-popup"
      role="menu"
      :aria-label="title || '更多选项'"
      :style="{
        left: `${pos.x}px`,
        top: `${pos.y}px`,
        minWidth: `${minWidth}px`,
      }"
      @click.stop
    >
      <div v-if="title" class="oi-menu-heading">{{ title }}</div>
      <div class="oi-menu-list">
        <template v-for="(entry, idx) in items" :key="entry.kind === 'separator' ? `sep-${idx}` : entry.kind === 'header' ? `hdr-${idx}` : entry.id">
          <div v-if="entry.kind === 'separator'" class="oi-menu-sep" role="separator" />
          <div v-else-if="entry.kind === 'header'" class="oi-menu-section">{{ entry.label }}</div>
          <button
            v-else
            type="button"
            class="oi-menu-item"
            :class="{
              active: activeIndex === idx,
              danger: entry.danger,
              disabled: entry.disabled,
            }"
            role="menuitem"
            :disabled="entry.disabled"
            @mouseenter="activeIndex = idx"
            @mouseleave="activeIndex = -1"
            @click="handleSelect(entry)"
          >
            <span class="oi-menu-icon">
              <IdeIcon v-if="entry.checked" name="check" :size="14" />
              <IdeIcon v-else-if="entry.icon" :name="entry.icon" :size="14" />
            </span>
            <span class="oi-menu-label">{{ entry.label }}</span>
            <span v-if="entry.badge" class="oi-menu-badge">{{ entry.badge }}</span>
            <span v-if="entry.shortcut" class="oi-menu-shortcut">{{ entry.shortcut }}</span>
          </button>
        </template>
      </div>
    </div>
  </Teleport>
</template>
