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
  片: 'p',
  沙: 's',
  盒: 'h',
  幂: 'm',
};

export const OMNI_V01028_COMMAND_IDS = [
  'competitor-migration',
  'visual-modify-table',
  'interactive-data-dict',
  'cross-db-data-sync',
  'logical-shard-query',
  'sql-unit-test-sarif',
] as const;

export const ZENITH_V01029_COMMAND_IDS = [
  'sql-structure-outline',
  'quick-object-doc',
  'plan-regression-hint',
  'policy-as-code-dsl',
  'pg-rls-simulator',
  'connection-folder-organizer',
  'export-redacted-diag',
] as const;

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
import {
  scoreCamelSnakeFuzzy,
  type SearchEverywhereFileItem,
  type SearchEverywhereScope,
  type SearchEverywhereSymbolItem,
} from '../utils/datagripWorkbenchTools';

const RECENT_STORAGE_KEY = 'pacer_command_palette_recent_v1';
const MAX_RECENT = 8;
const MAX_SYMBOL_ITEMS_PER_QUERY = 80;

const props = defineProps<{
  visible: boolean;
  actions: CommandPaletteAction[];
  symbols?: SearchEverywhereSymbolItem[];
  files?: SearchEverywhereFileItem[];
  initialScope?: SearchEverywhereScope;
  placeholder?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'execute', actionId: string): void;
  (
    e: 'select-symbol',
    payload: { item: SearchEverywhereSymbolItem; intent: 'open-data' | 'view-ddl' },
  ): void;
  (e: 'select-file', item: SearchEverywhereFileItem): void;
}>();

const SCOPE_TABS: Array<{ id: SearchEverywhereScope; label: string }> = [
  { id: 'all', label: '全部' },
  { id: 'tables', label: '表与视图' },
  { id: 'columns', label: '字段列' },
  { id: 'routines', label: '函数过程' },
  { id: 'files', label: '脚本文件' },
  { id: 'actions', label: '功能动作' },
];

const query = ref('');
const activeScope = ref<SearchEverywhereScope>('all');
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

type UnifiedRow =
  | {
      rowKind: 'action';
      key: string;
      section: string;
      score: number;
      disabled?: boolean;
      isRecent: boolean;
      action: CommandPaletteAction;
    }
  | {
      rowKind: 'symbol';
      key: string;
      section: string;
      score: number;
      disabled?: boolean;
      symbol: SearchEverywhereSymbolItem;
    }
  | {
      rowKind: 'file';
      key: string;
      section: string;
      score: number;
      disabled?: boolean;
      file: SearchEverywhereFileItem;
    };

function symbolKindBucket(kind: SearchEverywhereSymbolItem['kind']): 'tables' | 'columns' | 'routines' {
  if (kind === 'column') return 'columns';
  if (kind === 'routine' || kind === 'trigger' || kind === 'sequence') return 'routines';
  return 'tables';
}

function symbolKindLabel(kind: SearchEverywhereSymbolItem['kind']): string {
  if (kind === 'table') return '表';
  if (kind === 'view') return '视图';
  if (kind === 'materialized_view') return '物化视图';
  if (kind === 'column') return '字段';
  if (kind === 'routine') return '过程/函数';
  if (kind === 'trigger') return '触发器';
  if (kind === 'sequence') return '序列';
  return '同义词';
}

const allSymbols = computed(() => props.symbols ?? []);
const allFiles = computed(() => props.files ?? []);

const scopeCounts = computed<Record<SearchEverywhereScope, number>>(() => {
  const syms = allSymbols.value;
  let tables = 0;
  let columns = 0;
  let routines = 0;
  for (const s of syms) {
    const b = symbolKindBucket(s.kind);
    if (b === 'tables') tables += 1;
    else if (b === 'columns') columns += 1;
    else routines += 1;
  }
  const files = allFiles.value.length;
  const actions = props.actions.length;
  return {
    all: tables + columns + routines + files + actions,
    tables,
    columns,
    routines,
    files,
    actions,
  };
});

const displayItems = computed<UnifiedRow[]>(() => {
  const q = query.value.trim();
  const scope = activeScope.value;
  const actionMap = new Map(props.actions.map((a) => [a.id, a]));

  const collectActions = (): UnifiedRow[] => {
    if (!q) {
      const out: UnifiedRow[] = [];
      const addedRecent = new Set<string>();
      for (const rid of recentIds.value) {
        const found = actionMap.get(rid);
        if (found) {
          out.push({
            rowKind: 'action',
            key: `act-rec-${found.id}`,
            section: '最近使用',
            score: 500,
            disabled: found.disabled,
            isRecent: true,
            action: found,
          });
          addedRecent.add(found.id);
        }
      }
      const actionLimit = scope === 'all' && (allSymbols.value.length > 0 || allFiles.value.length > 0) ? 16 : props.actions.length;
      let added = 0;
      for (const act of props.actions) {
        if (addedRecent.has(act.id)) continue;
        if (added >= actionLimit) break;
        out.push({
          rowKind: 'action',
          key: `act-${act.id}`,
          section: act.group || '功能动作',
          score: 100,
          disabled: act.disabled,
          isRecent: false,
          action: act,
        });
        added += 1;
      }
      return out;
    }

    return props.actions
      .map((action) => {
        const base = scoreCommandPaletteAction(action, q);
        const camel = scoreCamelSnakeFuzzy(
          q,
          action.label,
          [action.id, action.group, ...(action.keywords ?? [])].join(' '),
        ).score;
        const rawScore = Math.max(base, Math.round(camel * 0.72));
        const recentBoost = recentIds.value.includes(action.id) ? 12 : 0;
        return {
          rowKind: 'action' as const,
          key: `act-${action.id}`,
          section: scope === 'all' ? '功能动作' : action.group || '功能动作',
          score: rawScore > 0 ? rawScore + recentBoost : 0,
          disabled: action.disabled,
          isRecent: recentIds.value.includes(action.id),
          action,
        };
      })
      .filter((item) => item.score > 0);
  };

  const collectSymbols = (allowedBucket: 'all' | 'tables' | 'columns' | 'routines'): UnifiedRow[] => {
    const src = allSymbols.value.filter(
      (s) => allowedBucket === 'all' || symbolKindBucket(s.kind) === allowedBucket,
    );
    if (src.length === 0) return [];
    if (!q) {
      const cap = scope === 'all' ? 12 : 60;
      return src.slice(0, cap).map((symbol) => {
        const b = symbolKindBucket(symbol.kind);
        const section = b === 'tables' ? '表与视图' : b === 'columns' ? '字段列' : '函数过程';
        return {
          rowKind: 'symbol',
          key: `sym-${symbol.id}`,
          section,
          score: 120,
          symbol,
        };
      });
    }

    const scored: UnifiedRow[] = [];
    for (const symbol of src) {
      const extra = [symbol.tableName, symbol.dbName, symbol.profileName, symbol.comment]
        .filter(Boolean)
        .join(' ');
      const res = scoreCamelSnakeFuzzy(q, symbol.name, extra);
      if (res.score <= 0) continue;
      const b = symbolKindBucket(symbol.kind);
      const section = b === 'tables' ? '表与视图' : b === 'columns' ? '字段列' : '函数过程';
      const kindBonus = b === 'tables' ? 18 : b === 'routines' ? 10 : 4;
      scored.push({
        rowKind: 'symbol',
        key: `sym-${symbol.id}`,
        section,
        score: res.score + kindBonus,
        symbol,
      });
    }
    scored.sort((a, b) => b.score - a.score);
    return scored.slice(0, MAX_SYMBOL_ITEMS_PER_QUERY);
  };

  const collectFiles = (): UnifiedRow[] => {
    if (allFiles.value.length === 0) return [];
    if (!q) {
      const cap = scope === 'all' ? 8 : 50;
      return allFiles.value.slice(0, cap).map((file) => ({
        rowKind: 'file',
        key: `file-${file.path}`,
        section: file.isScratch ? '临时草稿' : '脚本文件',
        score: 110,
        file,
      }));
    }
    const scored: UnifiedRow[] = [];
    for (const file of allFiles.value) {
      const res = scoreCamelSnakeFuzzy(q, file.name, `${file.dirLabel ?? ''} ${file.path}`);
      if (res.score <= 0) continue;
      scored.push({
        rowKind: 'file',
        key: `file-${file.path}`,
        section: file.isScratch ? '临时草稿' : '脚本文件',
        score: res.score + 8,
        file,
      });
    }
    scored.sort((a, b) => b.score - a.score);
    return scored.slice(0, 40);
  };

  if (scope === 'actions') {
    const list = collectActions();
    if (q) {
      list.sort((a, b) => {
        if (Boolean(a.disabled) !== Boolean(b.disabled)) return a.disabled ? 1 : -1;
        return b.score - a.score;
      });
    }
    return list;
  }
  if (scope === 'tables' || scope === 'columns' || scope === 'routines') {
    return collectSymbols(scope);
  }
  if (scope === 'files') {
    return collectFiles();
  }

  // Unified 'all' scope
  if (!q) {
    return [...collectActions(), ...collectSymbols('tables'), ...collectFiles()];
  }

  const combined = [...collectSymbols('all'), ...collectFiles(), ...collectActions()];
  combined.sort((a, b) => {
    if (Boolean(a.disabled) !== Boolean(b.disabled)) return a.disabled ? 1 : -1;
    return b.score - a.score;
  });
  return combined.slice(0, 120);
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
    if (!displayItems.value[next].disabled) break;
  }
  activeIndex.value = next;
  scrollActiveIntoView();
}

function cycleScope(delta: number) {
  const idx = SCOPE_TABS.findIndex((t) => t.id === activeScope.value);
  const nextIdx = (idx + delta + SCOPE_TABS.length) % SCOPE_TABS.length;
  activeScope.value = SCOPE_TABS[nextIdx].id;
  activeIndex.value = 0;
}

function setScope(scope: SearchEverywhereScope) {
  activeScope.value = scope;
  activeIndex.value = 0;
  inputRef.value?.focus();
}

function activateRow(row: UnifiedRow, intent: 'open-data' | 'view-ddl' = 'open-data') {
  if (row.disabled) return;
  if (row.rowKind === 'action') {
    recordRecentId(row.action.id);
    emit('execute', row.action.id);
    emit('close');
    return;
  }
  if (row.rowKind === 'symbol') {
    emit('select-symbol', { item: row.symbol, intent });
    emit('close');
    return;
  }
  emit('select-file', row.file);
  emit('close');
}

function onInputKeydown(ev: KeyboardEvent) {
  if (ev.key === 'Tab') {
    ev.preventDefault();
    cycleScope(ev.shiftKey ? -1 : 1);
  } else if (ev.key === 'ArrowDown') {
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
  } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === 'b') {
    const current = displayItems.value[activeIndex.value];
    if (current && current.rowKind === 'symbol') {
      ev.preventDefault();
      activateRow(current, 'view-ddl');
    }
  } else if (ev.key === 'Enter') {
    ev.preventDefault();
    const current = displayItems.value[activeIndex.value];
    if (current) activateRow(current, 'open-data');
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
    activeScope.value = props.initialScope ?? 'all';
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
    <div class="search-modal cp-modal" role="dialog" aria-modal="true" aria-label="Search Everywhere 全局搜索">
      <!-- Scope Classification Tabs -->
      <div class="cp-scope-bar" role="tablist" aria-label="搜索分类">
        <button
          v-for="tab in SCOPE_TABS"
          :key="tab.id"
          type="button"
          role="tab"
          class="cp-scope-tab"
          :class="{ active: activeScope === tab.id }"
          :aria-selected="activeScope === tab.id"
          @click="setScope(tab.id)"
        >
          <span>{{ tab.label }}</span>
          <span v-if="scopeCounts[tab.id] > 0" class="cp-scope-cnt">{{ scopeCounts[tab.id] }}</span>
        </button>
      </div>

      <div class="search-input-bar cp-input-bar">
        <span class="cp-search-glyph" aria-hidden="true">⌘</span>
        <input
          ref="inputRef"
          v-model="query"
          type="text"
          :placeholder="
            placeholder ||
            '全局搜索表、字段、过程、脚本或动作（支持驼峰/下划线首字母如 oi -> order_items, pno -> policy_no）...'
          "
          @keydown="onInputKeydown"
        />
        <span class="cp-kbd">Esc</span>
      </div>

      <div ref="listRef" class="search-results cp-results">
        <template v-for="(item, idx) in displayItems" :key="item.key">
          <div
            v-if="idx === 0 || displayItems[idx - 1].section !== item.section"
            class="cp-section-header"
          >
            {{ item.section }}
          </div>

          <!-- Action Row -->
          <div
            v-if="item.rowKind === 'action'"
            :data-cmd-idx="idx"
            class="search-row cp-row"
            :class="{ active: idx === activeIndex, disabled: item.action.disabled }"
            @mouseenter="activeIndex = idx"
            @click="activateRow(item)"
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

          <!-- Database Symbol Row -->
          <div
            v-else-if="item.rowKind === 'symbol'"
            :data-cmd-idx="idx"
            class="search-row cp-row"
            :class="{ active: idx === activeIndex }"
            @mouseenter="activeIndex = idx"
            @click="activateRow(item, 'open-data')"
          >
            <div class="cp-row-left">
              <div class="cp-row-title-line">
                <span class="cp-kind-pill" :class="`kind-${item.symbol.kind}`">
                  {{ symbolKindLabel(item.symbol.kind) }}
                </span>
                <span class="cp-row-label cp-mono">{{ item.symbol.name }}</span>
                <span v-if="item.symbol.dataType" class="cp-group-pill cp-mono">
                  {{ item.symbol.dataType }}
                </span>
                <span v-if="item.symbol.badge" class="cp-badge-pill">{{ item.symbol.badge }}</span>
              </div>
              <div class="cp-row-desc">
                {{
                  [
                    item.symbol.profileName,
                    item.symbol.dbName,
                    item.symbol.tableName,
                    item.symbol.comment,
                  ]
                    .filter(Boolean)
                    .join(' · ')
                }}
              </div>
            </div>

            <div class="cp-symbol-actions" @click.stop>
              <button
                type="button"
                class="cp-mini-btn"
                title="查看对象 DDL (Ctrl+B)"
                @click="activateRow(item, 'view-ddl')"
              >
                DDL
              </button>
              <kbd class="cp-kbd">Enter</kbd>
            </div>
          </div>

          <!-- Script / Scratch File Row -->
          <div
            v-else
            :data-cmd-idx="idx"
            class="search-row cp-row"
            :class="{ active: idx === activeIndex }"
            @mouseenter="activeIndex = idx"
            @click="activateRow(item)"
          >
            <div class="cp-row-left">
              <div class="cp-row-title-line">
                <span class="cp-kind-pill kind-file">
                  {{ item.file.isScratch ? '草稿' : '文件' }}
                </span>
                <span class="cp-row-label cp-mono">{{ item.file.name }}</span>
                <span v-if="item.file.dirLabel" class="cp-group-pill">{{ item.file.dirLabel }}</span>
              </div>
              <div class="cp-row-desc cp-mono">{{ item.file.path }}</div>
            </div>
            <kbd class="cp-kbd">Enter</kbd>
          </div>
        </template>

        <div v-if="displayItems.length === 0" class="cp-empty">
          未找到与「{{ query }}」匹配的结果，可按 Tab 切换作用域或尝试驼峰/下划线首字母（如 oi、pno）
        </div>
      </div>

      <div class="cp-footer">
        <span>↑ ↓ 选择</span>
        <span>Tab 切换分类</span>
        <span>Enter 打开 / 执行</span>
        <span>Ctrl+B 查看对象 DDL</span>
        <span>Esc 关闭</span>
        <span style="margin-left: auto">共 {{ displayItems.length }} 项</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.cp-backdrop {
  align-items: flex-start;
  padding-top: 9vh;
}

.cp-modal {
  width: min(760px, 95vw);
  display: flex;
  flex-direction: column;
}

.cp-scope-bar {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 7px 12px 0;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  overflow-x: auto;
}

.cp-scope-tab {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 10px;
  border: none;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
}

.cp-scope-tab:hover {
  color: var(--text-primary);
}

.cp-scope-tab.active {
  color: var(--accent);
  border-bottom-color: var(--accent);
  font-weight: 600;
}

.cp-scope-cnt {
  font-size: 10px;
  font-family: var(--font-mono);
  padding: 0 5px;
  border-radius: 999px;
  background: var(--bg-control);
  color: var(--text-muted);
}

.cp-scope-tab.active .cp-scope-cnt {
  background: var(--accent-soft);
  color: var(--accent);
}

.cp-input-bar {
  padding: 11px 15px;
}

.cp-search-glyph {
  font-size: 16px;
  color: var(--accent);
  font-weight: 700;
}

.cp-results {
  max-height: min(440px, 56dvh);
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

.cp-mono {
  font-family: var(--font-mono);
}

.cp-kind-pill {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 4px;
  flex-shrink: 0;
  background: var(--accent-soft);
  color: var(--accent);
}

.cp-kind-pill.kind-column {
  background: var(--dev-bg);
  color: var(--dev);
}

.cp-kind-pill.kind-routine,
.cp-kind-pill.kind-trigger,
.cp-kind-pill.kind-sequence {
  background: var(--test-bg);
  color: var(--test);
}

.cp-kind-pill.kind-file {
  background: var(--bg-control);
  color: var(--text-secondary);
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
  opacity: 0.85;
}

.cp-shortcut-keys,
.cp-symbol-actions {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}

.cp-mini-btn {
  height: 21px;
  padding: 0 7px;
  border-radius: 4px;
  border: 1px solid var(--border-control);
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-size: 10.5px;
  font-family: var(--font-mono);
  font-weight: 600;
  cursor: pointer;
}

.cp-mini-btn:hover {
  border-color: var(--accent);
  color: var(--accent);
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
  gap: 12px;
  flex-wrap: wrap;
  padding: 7px 14px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  font-size: 11px;
  color: var(--text-muted);
}
</style>
