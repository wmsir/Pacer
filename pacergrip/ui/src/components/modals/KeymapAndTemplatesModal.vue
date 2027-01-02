<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue';
import { useI18n } from '../../i18n';
import {
  IS_MAC,
  SHORTCUT_ACTIONS,
  SHORTCUT_CATEGORY_LABELS,
  eventToCombo,
  formatComboDisplay,
  useKeymap,
  type ShortcutActionDef,
  type ShortcutActionId,
  type ShortcutCategory,
} from '../../utils/keymap';
import {
  LIVE_TEMPLATE_CATEGORY_LABELS,
  formatTemplatePreview,
  useLiveTemplates,
  type LiveTemplateCategory,
  type SqlLiveTemplate,
} from '../../utils/liveTemplates';

const props = defineProps<{
  visible: boolean;
  initialTab?: 'keymap' | 'templates';
  maxRowsLimit?: number | null;
  engineKey?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string): void;
}>();

const { t, locale } = useI18n();

const userKeymap = useKeymap();
const keymapSearch = ref('');
const keymapCategory = ref<'ALL' | ShortcutCategory>('ALL');
const recordingActionId = ref<ShortcutActionId | null>(null);
const keymapConflict = ref<{
  targetId: ShortcutActionId;
  combo: string;
  conflictWith: ShortcutActionDef;
} | null>(null);

const filteredKeymapActions = computed(() => {
  const q = keymapSearch.value.trim().toLowerCase();
  return SHORTCUT_ACTIONS.filter((act) => {
    if (keymapCategory.value !== 'ALL' && act.category !== keymapCategory.value) return false;
    if (q) {
      const bound = userKeymap.getDisplay(act.id).toLowerCase();
      const hay = `${act.labelZh} ${act.labelEn} ${bound}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

function handleKeymapCaptureKeydown(e: KeyboardEvent) {
  if (!recordingActionId.value) return;
  e.preventDefault();
  e.stopPropagation();

  if (e.key === 'Escape') {
    cancelRecordingKey();
    return;
  }
  if (e.key === 'Backspace' || e.key === 'Delete') {
    const id = recordingActionId.value;
    userKeymap.clearBinding(id);
    cancelRecordingKey();
    emit('notify', '已清空该功能快捷键');
    return;
  }

  const combo = eventToCombo(e);
  if (!combo) return;

  const targetId = recordingActionId.value;
  const conflict = userKeymap.findConflict(combo, targetId);
  if (conflict) {
    keymapConflict.value = { targetId, combo, conflictWith: conflict };
    window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
    recordingActionId.value = null;
    return;
  }

  userKeymap.setBinding(targetId, combo);
  cancelRecordingKey();
  emit('notify', `已更新快捷键: ${formatComboDisplay(combo)}`);
}

function startRecordingKey(actionId: ShortcutActionId) {
  keymapConflict.value = null;
  recordingActionId.value = actionId;
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
  window.addEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
}

function cancelRecordingKey() {
  recordingActionId.value = null;
  keymapConflict.value = null;
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
}

function applyConflictOverwrite() {
  if (!keymapConflict.value) return;
  const { targetId, combo, conflictWith } = keymapConflict.value;
  userKeymap.clearBinding(conflictWith.id);
  userKeymap.setBinding(targetId, combo);
  keymapConflict.value = null;
  emit('notify', `已覆盖并绑定快捷键 ${formatComboDisplay(combo)}`);
}

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeymapCaptureKeydown, { capture: true });
});

const liveTemplates = useLiveTemplates();
const shortcutsSubTab = ref<'keymap' | 'templates'>('keymap');
const templateSearch = ref('');
const templateCategoryFilter = ref<'ALL' | LiveTemplateCategory>('ALL');
const templateFormVisible = ref(false);
const editingTemplateId = ref<string | null>(null);
const templateImportVisible = ref(false);
const templateImportText = ref('');
const templateTextareaRef = ref<HTMLTextAreaElement | null>(null);

const templateForm = reactive<{
  abbrev: string;
  description: string;
  category: LiveTemplateCategory;
  template: string;
  enabled: boolean;
}>({
  abbrev: '',
  description: '',
  category: 'custom',
  template: 'SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}',
  enabled: true,
});

const enabledLiveTemplateCount = computed(
  () => liveTemplates.templates.filter((item) => item.enabled).length,
);

const filteredLiveTemplates = computed(() => {
  const q = templateSearch.value.trim().toLowerCase();
  return liveTemplates.templates.filter((tpl) => {
    if (templateCategoryFilter.value !== 'ALL' && tpl.category !== templateCategoryFilter.value) {
      return false;
    }
    if (q) {
      const hay = `${tpl.abbrev} ${tpl.description} ${tpl.template}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

const templateAbbrevConflict = computed(() => {
  if (!templateFormVisible.value) return null;
  return liveTemplates.findConflict(templateForm.abbrev, editingTemplateId.value ?? undefined) ?? null;
});

watch(
  () => props.visible,
  (vis) => {
    if (!vis) {
      cancelRecordingKey();
      editingTemplateId.value = null;
      templateFormVisible.value = false;
      templateImportVisible.value = false;
    } else {
      keymapSearch.value = '';
      templateSearch.value = '';
      shortcutsSubTab.value = props.initialTab ?? 'keymap';
    }
  },
  { immediate: true },
);

function openCreateTemplateForm() {
  editingTemplateId.value = null;
  templateForm.abbrev = '';
  templateForm.description = '';
  templateForm.category = 'custom';
  templateForm.template = 'SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}';
  templateForm.enabled = true;
  templateImportVisible.value = false;
  templateFormVisible.value = true;
}

function openEditTemplateForm(tpl: SqlLiveTemplate) {
  editingTemplateId.value = tpl.id;
  templateForm.abbrev = tpl.abbrev;
  templateForm.description = tpl.description;
  templateForm.category = tpl.category;
  templateForm.template = tpl.template;
  templateForm.enabled = tpl.enabled;
  templateImportVisible.value = false;
  templateFormVisible.value = true;
}

function insertTemplateToken(token: string) {
  const el = templateTextareaRef.value;
  if (!el) {
    templateForm.template += token;
    return;
  }
  const start = el.selectionStart ?? templateForm.template.length;
  const end = el.selectionEnd ?? start;
  templateForm.template =
    templateForm.template.slice(0, start) + token + templateForm.template.slice(end);
  void nextTick(() => {
    el.focus();
    el.selectionStart = start + token.length;
    el.selectionEnd = start + token.length;
  });
}

function saveTemplateForm() {
  const abbr = templateForm.abbrev.trim();
  if (!abbr) {
    emit('notify', '请填写缩写触发词（如 sel / myq）');
    return;
  }
  if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(abbr)) {
    emit('notify', '缩写触发词需以字母或下划线开头，仅含字母/数字/下划线');
    return;
  }
  if (!templateForm.template.trim()) {
    emit('notify', '请填写 SQL 展开模板内容');
    return;
  }
  liveTemplates.upsertTemplate({
    id: editingTemplateId.value ?? undefined,
    abbrev: abbr,
    description: templateForm.description.trim() || abbr,
    category: templateForm.category,
    template: templateForm.template,
    enabled: templateForm.enabled,
  });
  templateFormVisible.value = false;
  editingTemplateId.value = null;
  emit('notify', `已保存 SQL 缩写模板: ${abbr} + Tab`);
}

async function copyLiveTemplatesJson() {
  try {
    await navigator.clipboard.writeText(liveTemplates.exportJson());
    emit('notify', `已复制 ${liveTemplates.templates.length} 条 SQL 缩写模板 JSON`);
  } catch {
    emit('notify', '复制 JSON 失败，请检查剪贴板权限');
  }
}

function runImportLiveTemplates() {
  const raw = templateImportText.value.trim();
  if (!raw) return;
  try {
    const res = liveTemplates.importJson(raw);
    templateImportVisible.value = false;
    templateImportText.value = '';
    emit('notify', `已导入 SQL 缩写模板：新增 ${res.added} 条，更新 ${res.updated} 条`);
  } catch (err) {
    emit('notify', `模板 JSON 解析失败: ${String(err)}`);
  }
}

function closeModal() {
  cancelRecordingKey();
  emit('close');
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="closeModal">
    <div class="modal-card" style="width: min(820px, 95vw)">
      <div class="modal-header">
        <div style="display: inline-flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <span style="display: inline-flex; align-items: center; gap: 7px">
            <span>{{ shortcutsSubTab === 'keymap' ? '快捷键配置 (Keymap)' : 'SQL 缩写模板 (Tab 展开)' }}</span>
          </span>
          <div style="display: inline-flex; gap: 4px">
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': shortcutsSubTab === 'keymap' }"
              @click="shortcutsSubTab = 'keymap'"
            >
              键盘快捷键 (Keymap)
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': shortcutsSubTab === 'templates' }"
              @click="shortcutsSubTab = 'templates'"
            >
              SQL 缩写模板 (sel + Tab) · {{ enabledLiveTemplateCount }}
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" @click="closeModal">×</button>
      </div>

      <template v-if="shortcutsSubTab === 'keymap'">
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 8px;
            flex-wrap: wrap;
            margin-bottom: 10px;
          "
        >
          <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
            <input
              v-model="keymapSearch"
              class="field"
              style="width: 210px; padding: 4px 8px"
              placeholder="搜索功能名称或快捷键..."
            />
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': userKeymap.activePreset.value === 'idea' }"
              @click="
                userKeymap.applyPreset('idea');
                emit('notify', '已切换为 JetBrains IDEA 默认快捷键方案');
              "
            >
              JetBrains IDEA 默认
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': userKeymap.activePreset.value === 'vscode' }"
              @click="
                userKeymap.applyPreset('vscode');
                emit('notify', '已切换为 VS Code / DBeaver 快捷方案');
              "
            >
              VS Code / DBeaver
            </button>
          </div>

          <div style="display: flex; align-items: center; gap: 10px">
            <label
              style="
                display: inline-flex;
                align-items: center;
                gap: 5px;
                font-size: 11.5px;
                color: var(--text-secondary);
                cursor: pointer;
              "
            >
              <input
                type="checkbox"
                :checked="userKeymap.doubleShiftSearch.value"
                @change="userKeymap.setDoubleShiftSearch(($event.target as HTMLInputElement).checked)"
              />
              <span>双击 Shift 随处搜索</span>
            </label>
            <button
              type="button"
              class="btn btn-sm"
              @click="
                userKeymap.resetAllBindings();
                emit('notify', '已恢复全部默认快捷键');
              "
            >
              恢复默认
            </button>
          </div>
        </div>

        <div style="display: flex; gap: 5px; flex-wrap: wrap; margin-bottom: 10px">
          <button
            type="button"
            class="icon-btn compact"
            :class="{ active: keymapCategory === 'ALL' }"
            @click="keymapCategory = 'ALL'"
          >
            全部 ({{ SHORTCUT_ACTIONS.length }})
          </button>
          <button
            v-for="(meta, catKey) in SHORTCUT_CATEGORY_LABELS"
            :key="catKey"
            type="button"
            class="icon-btn compact"
            :class="{ active: keymapCategory === catKey }"
            @click="keymapCategory = catKey"
          >
            {{ locale === 'zh-CN' ? meta.zh : meta.en }}
          </button>
        </div>

        <div
          v-if="keymapConflict"
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 8px;
            padding: 8px 10px;
            margin-bottom: 10px;
            border-radius: 6px;
            background: var(--test-bg);
            border: 1px solid rgba(224, 168, 46, 0.45);
            font-size: 12px;
          "
        >
          <span>
            快捷键 <strong style="font-family: var(--font-mono)">{{ formatComboDisplay(keymapConflict.combo) }}</strong>
            已被「<strong>{{ keymapConflict.conflictWith.labelZh }}</strong>」占用，是否覆盖？
          </span>
          <div style="display: flex; gap: 6px; flex-shrink: 0">
            <button type="button" class="btn btn-sm" @click="keymapConflict = null">取消</button>
            <button type="button" class="btn btn-sm btn-primary" @click="applyConflictOverwrite">
              覆盖并清空原绑定
            </button>
          </div>
        </div>

        <div style="max-height: 360px; overflow-y: auto; border: 1px solid var(--border); border-radius: 6px">
          <table class="dg-grid" style="border: none">
            <thead>
              <tr>
                <th>功能说明</th>
                <th style="width: 105px">分组</th>
                <th style="width: 205px">当前快捷键</th>
                <th style="width: 120px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="act in filteredKeymapActions" :key="act.id">
                <td style="white-space: normal; font-family: var(--font-ui)">
                  {{ locale === 'zh-CN' ? act.labelZh : act.labelEn }}
                </td>
                <td>
                  <span class="pill pill-neutral">
                    {{ locale === 'zh-CN' ? SHORTCUT_CATEGORY_LABELS[act.category].zh : SHORTCUT_CATEGORY_LABELS[act.category].en }}
                  </span>
                </td>
                <td>
                  <span v-if="recordingActionId === act.id" class="keymap-record-box">
                    请按下新组合键 (Esc 取消 / Backspace 清空)...
                  </span>
                  <button
                    v-else
                    type="button"
                    class="pill pill-neutral"
                    style="font-family: var(--font-mono); cursor: pointer; border: 1px solid var(--border)"
                    title="点击录制新快捷键"
                    @click="startRecordingKey(act.id)"
                  >
                    {{ userKeymap.getDisplay(act.id) }}
                  </button>
                </td>
                <td>
                  <div style="display: flex; align-items: center; gap: 4px">
                    <button
                      v-if="recordingActionId === act.id"
                      type="button"
                      class="btn btn-sm"
                      @click="cancelRecordingKey"
                    >
                      取消
                    </button>
                    <button v-else type="button" class="btn btn-sm" @click="startRecordingKey(act.id)">
                      修改
                    </button>
                    <button
                      v-if="userKeymap.getCombo(act.id) !== act.defaultCombo"
                      type="button"
                      class="btn btn-sm"
                      title="恢复此项默认快捷键"
                      @click="userKeymap.resetBinding(act.id)"
                    >
                      重置
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            margin-top: 12px;
            font-size: 11px;
            color: var(--text-secondary);
          "
        >
          <span>
            提示：点击任意快捷键徽章后直接按组合键即可生效（如
            {{ IS_MAC ? '⌘+Q、F5、⌥+L' : 'Ctrl+Q、F5、Alt+L' }}），修改立即自动保存。
          </span>
          <button type="button" class="btn btn-primary" @click="closeModal">
            {{ t('btnClose') }}
          </button>
        </div>
      </template>

      <template v-else>
        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            gap: 8px;
            flex-wrap: wrap;
            margin-bottom: 8px;
          "
        >
          <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
            <input
              v-model="templateSearch"
              class="field"
              style="width: 220px; padding: 4px 8px"
              placeholder="搜索缩写词、说明或 SQL..."
            />
            <button type="button" class="btn btn-sm btn-primary" @click="openCreateTemplateForm">
              + 新建缩写模板
            </button>
          </div>
          <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
            <button type="button" class="btn btn-sm" @click="copyLiveTemplatesJson">导出 JSON</button>
            <button
              type="button"
              class="btn btn-sm"
              @click="
                templateImportVisible = !templateImportVisible;
                templateFormVisible = false;
              "
            >
              导入 JSON
            </button>
            <button
              type="button"
              class="btn btn-sm"
              @click="
                liveTemplates.resetToDefaults();
                emit('notify', '已恢复全部内置 SQL 缩写模板');
              "
            >
              恢复默认
            </button>
          </div>
        </div>

        <div style="display: flex; gap: 5px; flex-wrap: wrap; margin-bottom: 10px">
          <button
            type="button"
            class="icon-btn compact"
            :class="{ active: templateCategoryFilter === 'ALL' }"
            @click="templateCategoryFilter = 'ALL'"
          >
            全部 ({{ liveTemplates.templates.length }})
          </button>
          <button
            v-for="(meta, catKey) in LIVE_TEMPLATE_CATEGORY_LABELS"
            :key="catKey"
            type="button"
            class="icon-btn compact"
            :class="{ active: templateCategoryFilter === catKey }"
            @click="templateCategoryFilter = catKey"
          >
            {{ meta.zh }}
          </button>
        </div>

        <div
          v-if="templateFormVisible"
          style="
            padding: 10px 12px;
            margin-bottom: 10px;
            border: 1px solid var(--accent);
            border-radius: 6px;
            background: var(--bg-chrome);
          "
        >
          <div style="display: grid; grid-template-columns: 150px 1fr 130px; gap: 8px; margin-bottom: 8px">
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">
                缩写词 (Tab 触发)
              </div>
              <input
                v-model="templateForm.abbrev"
                class="field"
                style="font-family: var(--font-mono)"
                placeholder="如: sel / myq"
              />
            </div>
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">模板说明</div>
              <input v-model="templateForm.description" class="field" placeholder="如: 按状态分组统计最近订单" />
            </div>
            <div>
              <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 3px">分类</div>
              <select v-model="templateForm.category" class="field">
                <option v-for="(meta, cKey) in LIVE_TEMPLATE_CATEGORY_LABELS" :key="cKey" :value="cKey">
                  {{ meta.zh }}
                </option>
              </select>
            </div>
          </div>

          <div
            v-if="templateAbbrevConflict"
            style="
              padding: 4px 8px;
              margin-bottom: 6px;
              border-radius: 4px;
              background: var(--test-bg);
              color: var(--test);
              font-size: 11px;
            "
          >
            注意：缩写 <code>{{ templateForm.abbrev }}</code> 已被另一条模板「{{ templateAbbrevConflict.description }}」使用，保存将优先命中列表靠前的模板。
          </div>

          <div
            style="
              display: flex;
              align-items: center;
              justify-content: space-between;
              gap: 6px;
              flex-wrap: wrap;
              margin-bottom: 5px;
            "
          >
            <span style="font-size: 11px; color: var(--text-secondary)">
              SQL 展开模板（支持 <code>${1:table}</code> / <code>${2:column}</code> / <code>${LIMIT_CLAUSE}</code> / <code>$END$</code>）：
            </span>
            <div style="display: flex; gap: 4px; flex-wrap: wrap">
              <button type="button" class="icon-btn compact" @click="insertTemplateToken('${1:table}')">+ 表占位</button>
              <button type="button" class="icon-btn compact" @click="insertTemplateToken('${2:column}')">+ 列占位</button>
              <button type="button" class="icon-btn compact" @click="insertTemplateToken('${3:value}')">+ 值占位</button>
              <button type="button" class="icon-btn compact" @click="insertTemplateToken('${LIMIT_CLAUSE}')">+ 行数限制</button>
              <button type="button" class="icon-btn compact" @click="insertTemplateToken('${0}')">+ 结束光标</button>
            </div>
          </div>

          <textarea
            ref="templateTextareaRef"
            v-model="templateForm.template"
            class="field"
            rows="4"
            style="font-family: var(--font-mono); font-size: 12px; margin-bottom: 6px"
            placeholder="SELECT * FROM ${1:table} WHERE ${2:column} = ${3:value}${LIMIT_CLAUSE};${0}"
          />

          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
            <span style="font-size: 11px; color: var(--text-secondary); font-family: var(--font-mono)">
              展开预览：{{ formatTemplatePreview(templateForm.template, props.engineKey || 'mysql', props.maxRowsLimit) }}
            </span>
            <div style="display: flex; gap: 6px">
              <button
                type="button"
                class="btn btn-sm"
                @click="
                  templateFormVisible = false;
                  editingTemplateId = null;
                "
              >
                {{ t('btnCancel') }}
              </button>
              <button type="button" class="btn btn-sm btn-primary" @click="saveTemplateForm">保存模板</button>
            </div>
          </div>
        </div>

        <div
          v-if="templateImportVisible"
          style="
            padding: 10px 12px;
            margin-bottom: 10px;
            border: 1px solid var(--border);
            border-radius: 6px;
            background: var(--bg-chrome);
          "
        >
          <div style="font-size: 11px; color: var(--text-secondary); margin-bottom: 5px">
            粘贴 Pacer SQL 缩写模板 JSON 数组（同缩写自动更新，新缩写自动新增）：
          </div>
          <textarea
            v-model="templateImportText"
            class="field"
            rows="4"
            style="font-family: var(--font-mono); font-size: 11.5px; margin-bottom: 6px"
          />
          <div style="display: flex; justify-content: flex-end; gap: 6px">
            <button type="button" class="btn btn-sm" @click="templateImportVisible = false">{{ t('btnCancel') }}</button>
            <button type="button" class="btn btn-sm btn-primary" @click="runImportLiveTemplates">确认导入</button>
          </div>
        </div>

        <div style="max-height: 360px; overflow-y: auto; border: 1px solid var(--border); border-radius: 6px">
          <table class="dg-grid" style="width: 100%">
            <thead>
              <tr>
                <th style="width: 44px">启用</th>
                <th style="width: 110px">缩写 + Tab</th>
                <th style="width: 190px">说明</th>
                <th>SQL 展开模板</th>
                <th style="width: 100px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="tpl in filteredLiveTemplates" :key="tpl.id">
                <td style="text-align: center">
                  <input type="checkbox" :checked="tpl.enabled" @change="liveTemplates.toggleTemplate(tpl.id)" />
                </td>
                <td>
                  <span class="pill pill-dev" style="font-family: var(--font-mono); font-weight: 700">
                    {{ tpl.abbrev }}
                  </span>
                  <span style="font-size: 10px; color: var(--text-muted); margin-left: 3px">Tab</span>
                </td>
                <td style="font-size: 12px">{{ tpl.description }}</td>
                <td
                  style="
                    font-family: var(--font-mono);
                    font-size: 11.5px;
                    color: var(--text-secondary);
                    max-width: 280px;
                    overflow: hidden;
                    text-overflow: ellipsis;
                    white-space: nowrap;
                  "
                  :title="tpl.template"
                >
                  {{ formatTemplatePreview(tpl.template, props.engineKey || 'mysql', props.maxRowsLimit) }}
                </td>
                <td>
                  <div style="display: flex; gap: 4px">
                    <button type="button" class="btn btn-sm" @click="openEditTemplateForm(tpl)">编辑</button>
                    <button
                      type="button"
                      class="btn btn-sm"
                      @click="
                        liveTemplates.deleteTemplate(tpl.id);
                        emit('notify', `已删除模板: ${tpl.abbrev}`);
                      "
                    >
                      删除
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div
          style="
            display: flex;
            align-items: center;
            justify-content: space-between;
            margin-top: 12px;
            font-size: 11px;
            color: var(--text-secondary);
          "
        >
          <span>
            用法：在 SQL 编辑器输入 <code>sel</code> 后按 <kbd>Tab</kbd>，立即展开并弹出当前数据库可选表。
          </span>
          <button type="button" class="btn btn-primary" @click="closeModal">{{ t('btnClose') }}</button>
        </div>
      </template>
    </div>
  </div>
</template>
