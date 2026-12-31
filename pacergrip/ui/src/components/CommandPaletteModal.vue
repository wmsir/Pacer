<script lang="ts">
export interface CommandPaletteAction {
  id: string;
  label: string;
  group: string;
  description?: string;
  shortcut?: string;
  keywords?: string[];
  disabled?: boolean;
  badge?: string;
}

const PINYIN_BOUNDARY_CHARS = '阿芭擦搭蛾发噶哈击喀垃妈拿哦啪期然撒塌挖昔压匝';
const PINYIN_BOUNDARY_LETTERS = 'abcdefghjklmnopqrstwxyz';

const POLYPHONIC_INITIALS: Record<string, string> = {
  查: 'c',
  重: 'c',
  长: 'c',
  行: 'x',
  数: 's',
  据: 'j',
  库: 'k',
  表: 'b',
  视: 's',
  图: 't',
  索: 's',
  引: 'y',
  备: 'b',
  份: 'f',
  还: 'h',
  原: 'y',
  导: 'd',
  出: 'c',
  入: 'r',
  仿: 'f',
  真: 'z',
  造: 'z',
  监: 'j',
  控: 'k',
  锁: 's',
  自: 'z',
  动: 'd',
  化: 'h',
  任: 'r',
  务: 'w',
  字: 'z',
  典: 'd',
  对: 'd',
  比: 'b',
  迁: 'q',
  移: 'y',
  调: 't',
  优: 'y',
  诊: 'z',
  断: 'd',
  执: 'z',
  格: 'g',
  式: 's',
  连: 'l',
  接: 'j',
  权: 'q',
  限: 'x',
  用: 'y',
  户: 'h',
  审: 's',
  计: 'j',
  工: 'g',
  单: 'd',
  设: 's',
  置: 'z',
  主: 'z',
  题: 't',
  切: 'q',
  换: 'h',
  暗: 'a',
  亮: 'l',
  护: 'h',
  眼: 'y',
  脚: 'j',
  本: 'b',
  终: 'z',
  端: 'd',
  搜: 's',
  全: 'q',
  结: 'j',
  构: 'g',
  文: 'w',
  档: 'd',
  聚: 'j',
  合: 'h',
  管: 'g',
  道: 'd',
  分: 'f',
  析: 'x',
  清: 'q',
  空: 'k',
  刷: 's',
  新: 'x',
  删: 's',
  除: 'c',
  增: 'z',
  改: 'g',
  快: 'k',
  捷: 'j',
  键: 'j',
  面: 'm',
  板: 'b',
  命: 'm',
  令: 'l',
};

function charToPinyinInitial(ch: string): string {
  if (/[A-Za-z0-9]/.test(ch)) return ch.toLowerCase();
  if (POLYPHONIC_INITIALS[ch]) return POLYPHONIC_INITIALS[ch];
  if (!/[\u4e00-\u9fa5]/.test(ch)) return '';
  for (let i = PINYIN_BOUNDARY_CHARS.length - 1; i >= 0; i -= 1) {
    if (ch.localeCompare(PINYIN_BOUNDARY_CHARS[i], 'zh-CN-u-co-pinyin') >= 0) {
      return PINYIN_BOUNDARY_LETTERS[i];
    }
  }
  return '';
}

function extractPinyinInitials(text: string): string {
  let out = '';
  for (const ch of text) {
    out += charToPinyinInitial(ch);
  }
  return out;
}

function subsequenceScore(query: string, target: string): number {
  if (!query || !target) return 0;
  let qi = 0;
  let consecutive = 0;
  let bonus = 0;
  for (let ti = 0; ti < target.length && qi < query.length; ti += 1) {
    if (target[ti] === query[qi]) {
      qi += 1;
      consecutive += 1;
      bonus += consecutive * 3;
      if (ti === 0) bonus += 8;
    } else {
      consecutive = 0;
    }
  }
  if (qi < query.length) return 0;
  return 20 + bonus - Math.min(18, target.length - query.length);
}

export function scoreCommandPaletteAction(action: CommandPaletteAction, rawQuery: string): number {
  const q = rawQuery.trim().toLowerCase();
  if (!q) return 1;

  const tokens = q.split(/\s+/).filter(Boolean);
  const labelLow = action.label.toLowerCase();
  const groupLow = action.group.toLowerCase();
  const descLow = (action.description ?? '').toLowerCase();
  const kwLow = (action.keywords ?? []).join(' ').toLowerCase();
  const shortcutLow = (action.shortcut ?? '').toLowerCase();
  const pinyinLabel = extractPinyinInitials(action.label);
  const pinyinGroup = extractPinyinInitials(action.group);
  const pinyinAll = `${pinyinLabel} ${pinyinGroup} ${extractPinyinInitials(action.description ?? '')}`;

  let totalScore = 0;
  for (const tok of tokens) {
    let tokScore = 0;
    if (labelLow === tok || action.id.toLowerCase() === tok) {
      tokScore = 200;
    } else if (labelLow.startsWith(tok)) {
      tokScore = 150;
    } else if (labelLow.includes(tok)) {
      tokScore = 120;
    } else if (pinyinLabel.startsWith(tok)) {
      tokScore = 115;
    } else if (pinyinLabel.includes(tok)) {
      tokScore = 95;
    } else if (kwLow.includes(tok) || groupLow.includes(tok)) {
      tokScore = 85;
    } else if (descLow.includes(tok) || shortcutLow.includes(tok)) {
      tokScore = 70;
    } else {
      const subLabel = subsequenceScore(tok, labelLow.replace(/\s+/g, ''));
      const subPin = subsequenceScore(tok, pinyinAll.replace(/\s+/g, ''));
      const subKw = subsequenceScore(tok, `${action.id.toLowerCase()}${kwLow.replace(/\s+/g, '')}`);
      tokScore = Math.max(subLabel, subPin, subKw);
    }

    if (tokScore <= 0) return 0;
    totalScore += tokScore;
  }

  return totalScore;
}
</script>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';

const RECENT_STORAGE_KEY = 'pacer_command_palette_recent_v1';
const MAX_RECENT = 8;

const props = defineProps<{
  visible: boolean;
  actions: CommandPaletteAction[];
  placeholder?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'execute', actionId: string): void;
}>();

const query = ref('');
const activeIndex = ref(0);
const inputRef = ref<HTMLInputElement | null>(null);
const listRef = ref<HTMLElement | null>(null);
const recentIds = ref<string[]>(loadRecentIds());

function loadRecentIds(): string[] {
  if (typeof localStorage === 'undefined') return [];
  try {
    const raw = localStorage.getItem(RECENT_STORAGE_KEY);
    if (!raw) return [];
    const arr = JSON.parse(raw);
    return Array.isArray(arr) ? arr.filter((x): x is string => typeof x === 'string').slice(0, MAX_RECENT) : [];
  } catch {
    return [];
  }
}

function recordRecentId(actionId: string) {
  const next = [actionId, ...recentIds.value.filter((id) => id !== actionId)].slice(0, MAX_RECENT);
  recentIds.value = next;
  if (typeof localStorage !== 'undefined') {
    try {
      localStorage.setItem(RECENT_STORAGE_KEY, JSON.stringify(next));
    } catch {
      // Ignore storage quota error
    }
  }
}

interface PaletteRowItem {
  action: CommandPaletteAction;
  section: string;
  isRecent: boolean;
}

const displayItems = computed<PaletteRowItem[]>(() => {
  const q = query.value.trim();
  const actionMap = new Map(props.actions.map((a) => [a.id, a]));

  if (!q) {
    const out: PaletteRowItem[] = [];
    const addedRecent = new Set<string>();
    for (const rid of recentIds.value) {
      const found = actionMap.get(rid);
      if (found) {
        out.push({ action: found, section: '最近使用', isRecent: true });
        addedRecent.add(found.id);
      }
    }
    for (const act of props.actions) {
      if (!addedRecent.has(act.id)) {
        out.push({ action: act, section: act.group || '通用', isRecent: false });
      }
    }
    return out;
  }

  const scored = props.actions
    .map((action) => {
      const base = scoreCommandPaletteAction(action, q);
      const recentBoost = recentIds.value.includes(action.id) ? 12 : 0;
      return { action, score: base > 0 ? base + recentBoost : 0 };
    })
    .filter((item) => item.score > 0)
    .sort((a, b) => {
      if (a.action.disabled !== b.action.disabled) return a.action.disabled ? 1 : -1;
      if (b.score !== a.score) return b.score - a.score;
      return a.action.label.localeCompare(b.action.label);
    });

  return scored.map((item) => ({
    action: item.action,
    section: item.action.group || '通用',
    isRecent: recentIds.value.includes(item.action.id),
  }));
});

function splitShortcutKeys(shortcut?: string): string[] {
  if (!shortcut) return [];
  return shortcut
    .split(/\s*\+\s*/)
    .map((s) => s.trim())
    .filter(Boolean);
}

function scrollActiveIntoView() {
  void nextTick(() => {
    const container = listRef.value;
    if (!container) return;
    const el = container.querySelector<HTMLElement>(`[data-cmd-idx="${activeIndex.value}"]`);
    el?.scrollIntoView({ block: 'nearest' });
  });
}

function moveSelection(delta: number) {
  const len = displayItems.value.length;
  if (len === 0) return;
  let next = activeIndex.value;
  for (let step = 0; step < len; step += 1) {
    next = (next + delta + len) % len;
    if (!displayItems.value[next].action.disabled) break;
  }
  activeIndex.value = next;
  scrollActiveIntoView();
}

function runAction(action: CommandPaletteAction) {
  if (action.disabled) return;
  recordRecentId(action.id);
  emit('execute', action.id);
  emit('close');
}

function onInputKeydown(ev: KeyboardEvent) {
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    moveSelection(1);
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    moveSelection(-1);
  } else if (ev.key === 'Home') {
    ev.preventDefault();
    activeIndex.value = 0;
    scrollActiveIntoView();
  } else if (ev.key === 'End') {
    ev.preventDefault();
    activeIndex.value = Math.max(0, displayItems.value.length - 1);
    scrollActiveIntoView();
  } else if (ev.key === 'Enter') {
    ev.preventDefault();
    const current = displayItems.value[activeIndex.value];
    if (current) runAction(current.action);
  } else if (ev.key === 'Escape') {
    ev.preventDefault();
    emit('close');
  }
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    query.value = '';
    activeIndex.value = 0;
    recentIds.value = loadRecentIds();
    void nextTick(() => {
      inputRef.value?.focus();
    });
  },
);

watch(displayItems, (items) => {
  if (items.length === 0) {
    activeIndex.value = 0;
  } else if (activeIndex.value >= items.length) {
    activeIndex.value = 0;
  }
});
</script>

<template>
  <div v-if="visible" class="modal-backdrop cp-backdrop" @click.self="emit('close')">
    <div class="search-modal cp-modal" role="dialog" aria-modal="true" aria-label="全局动作命令面板">
      <div class="search-input-bar cp-input-bar">
        <span class="cp-search-glyph" aria-hidden="true">⌘</span>
        <input
          ref="inputRef"
          v-model="query"
          type="text"
          :placeholder="placeholder || '输入动作名称、英文关键词或拼音首字母（如 bfhy、sjzd、fzss）...'"
          @keydown="onInputKeydown"
        />
        <span class="cp-kbd">Esc</span>
      </div>

      <div ref="listRef" class="search-results cp-results">
        <template v-for="(item, idx) in displayItems" :key="`${item.section}-${item.action.id}`">
          <div
            v-if="idx === 0 || displayItems[idx - 1].section !== item.section"
            class="cp-section-header"
          >
            {{ item.section }}
          </div>
          <div
            :data-cmd-idx="idx"
            class="search-row cp-row"
            :class="{ active: idx === activeIndex, disabled: item.action.disabled }"
            @mouseenter="activeIndex = idx"
            @click="runAction(item.action)"
          >
            <div class="cp-row-left">
              <div class="cp-row-title-line">
                <span class="cp-row-label">{{ item.action.label }}</span>
                <span class="cp-group-pill">{{ item.action.group }}</span>
                <span v-if="item.action.badge" class="cp-badge-pill">{{ item.action.badge }}</span>
                <span v-if="item.isRecent && query.trim()" class="cp-recent-tag">最近</span>
              </div>
              <div v-if="item.action.description" class="cp-row-desc">
                {{ item.action.description }}
              </div>
            </div>

            <div v-if="item.action.shortcut" class="cp-shortcut-keys">
              <kbd v-for="(k, ki) in splitShortcutKeys(item.action.shortcut)" :key="ki" class="cp-kbd">
                {{ k }}
              </kbd>
            </div>
          </div>
        </template>

        <div v-if="displayItems.length === 0" class="cp-empty">
          未找到与「{{ query }}」匹配的动作，可尝试英文关键词或拼音首字母检索
        </div>
      </div>

      <div class="cp-footer">
        <span>↑ ↓ 选择</span>
        <span>Enter 直达执行</span>
        <span>Esc 关闭</span>
        <span style="margin-left: auto">共 {{ displayItems.length }} 项动作</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.cp-backdrop {
  align-items: flex-start;
  padding-top: 11vh;
}

.cp-modal {
  width: min(680px, 94vw);
  display: flex;
  flex-direction: column;
}

.cp-input-bar {
  padding: 12px 15px;
}

.cp-search-glyph {
  font-size: 16px;
  color: var(--accent);
  font-weight: 700;
}

.cp-results {
  max-height: min(430px, 58dvh);
}

.cp-section-header {
  padding: 6px 12px 3px;
  font-size: 11px;
  font-weight: 700;
  color: var(--text-muted);
  letter-spacing: 0.02em;
}

.cp-row {
  align-items: center;
  gap: 12px;
  padding: 7px 12px;
}

.cp-row.disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.cp-row-left {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}

.cp-row-title-line {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.cp-row-label {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cp-group-pill {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
  flex-shrink: 0;
}

.cp-badge-pill {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
  flex-shrink: 0;
}

.cp-recent-tag {
  font-size: 10px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--dev-bg);
  color: var(--dev);
  flex-shrink: 0;
}

.cp-row-desc {
  font-size: 11.5px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cp-row.active .cp-row-desc {
  color: var(--text-on-selection);
  opacity: 0.8;
}

.cp-shortcut-keys {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
}

.cp-kbd {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  height: 20px;
  padding: 0 5px;
  border-radius: 4px;
  border: 1px solid var(--border-control);
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-family: var(--font-keys);
  font-size: 11px;
  font-weight: 600;
}

.cp-empty {
  padding: 28px 16px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-muted);
}

.cp-footer {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 7px 14px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  font-size: 11px;
  color: var(--text-muted);
}
</style>
