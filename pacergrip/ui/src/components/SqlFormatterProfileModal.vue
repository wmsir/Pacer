<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  BUILTIN_SQL_FORMATTER_PRESETS,
  DEFAULT_SQL_FORMATTER_PROFILE,
  formatSqlWithProfile,
  loadSqlFormatterProfile,
  normalizeSqlFormatterProfile,
  saveSqlFormatterProfile,
  type SqlFormatterProfile,
} from '../utils/smartJoinAndFormatter';

const props = defineProps<{
  visible: boolean;
  sampleSql?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'saved', profile: SqlFormatterProfile): void;
  (e: 'apply-to-editor', profile: SqlFormatterProfile): void;
  (e: 'notify', message: string): void;
}>();

const FALLBACK_SAMPLE_SQL = `-- 订单消费聚合查询示例（字符串与参数占位符保持原样）
with paid_orders as (select o.id, o.user_id, o.total_amount, o.created_at from orders o where o.status = 'PAID' and o.created_at between :startDate and :endDate)
select u.id, u.username, count(po.id) as order_cnt, sum(po.total_amount) as total_spend, coalesce(u.level_tag, 'standard') as tier
from users u inner join paid_orders po on po.user_id = u.id left join user_profiles up on up.user_id = u.id
where u.tenant_id = #{tenantId} and po.total_amount >= 100 and u.note != 'select from where'
group by u.id, u.username, u.level_tag
having count(po.id) >= 1
order by total_spend desc, u.id asc
limit 50;`;

const draft = ref<SqlFormatterProfile>({ ...DEFAULT_SQL_FORMATTER_PROFILE });
const showRawComparison = ref(true);
const showJsonPanel = ref(false);
const jsonBuffer = ref('');
const jsonError = ref('');
const fileInputRef = ref<HTMLInputElement | null>(null);

const effectiveSampleSql = computed(() => {
  const incoming = props.sampleSql?.trim();
  return incoming && incoming.length > 0 ? incoming : FALLBACK_SAMPLE_SQL;
});

const formattedPreview = computed(() =>
  formatSqlWithProfile(effectiveSampleSql.value, draft.value),
);

const activePresetMatch = computed(() => {
  const d = draft.value;
  return (
    BUILTIN_SQL_FORMATTER_PRESETS.find(
      (p) =>
        p.keywordCase === d.keywordCase &&
        p.commaStyle === d.commaStyle &&
        p.indentSize === d.indentSize &&
        p.alignClauses === d.alignClauses &&
        p.spaceAroundOperators === d.spaceAroundOperators &&
        p.newlineBeforeAndOr === d.newlineBeforeAndOr,
    )?.presetName ?? null
  );
});

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    draft.value = loadSqlFormatterProfile();
    showJsonPanel.value = false;
    jsonError.value = '';
    jsonBuffer.value = JSON.stringify(draft.value, null, 2);
  },
  { immediate: true },
);

function selectPreset(preset: SqlFormatterProfile) {
  draft.value = { ...preset };
  if (showJsonPanel.value) {
    jsonBuffer.value = JSON.stringify(draft.value, null, 2);
    jsonError.value = '';
  }
}

function updateField<K extends keyof SqlFormatterProfile>(key: K, value: SqlFormatterProfile[K]) {
  const next: SqlFormatterProfile = {
    ...draft.value,
    [key]: value,
  };
  const matched = BUILTIN_SQL_FORMATTER_PRESETS.find(
    (p) =>
      p.keywordCase === next.keywordCase &&
      p.commaStyle === next.commaStyle &&
      p.indentSize === next.indentSize &&
      p.alignClauses === next.alignClauses &&
      p.spaceAroundOperators === next.spaceAroundOperators &&
      p.newlineBeforeAndOr === next.newlineBeforeAndOr,
  );
  if (key !== 'presetName') {
    next.presetName = matched ? matched.presetName : '自定义团队规范';
  }
  draft.value = next;
  if (showJsonPanel.value) {
    jsonBuffer.value = JSON.stringify(next, null, 2);
    jsonError.value = '';
  }
}

function openJsonPanel() {
  showJsonPanel.value = !showJsonPanel.value;
  if (showJsonPanel.value) {
    jsonBuffer.value = JSON.stringify(draft.value, null, 2);
    jsonError.value = '';
  }
}

async function copyProfileJson() {
  const payload = JSON.stringify(draft.value, null, 2);
  jsonBuffer.value = payload;
  try {
    await navigator.clipboard?.writeText(payload);
    emit('notify', '已复制 SQL 格式化规范 JSON，可直接分享给团队成员导入');
  } catch {
    showJsonPanel.value = true;
    emit('notify', '已生成规范配置 JSON，请在下方文本框中复制分享');
  }
}

function downloadProfileJson() {
  const payload = JSON.stringify(draft.value, null, 2);
  const blob = new Blob([payload], { type: 'application/json;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = 'pacer-sql-formatter-profile.json';
  a.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 500);
  emit('notify', '已导出 SQL 格式化规范配置文件 (.json)');
}

function applyImportedJsonText() {
  jsonError.value = '';
  const text = jsonBuffer.value.trim();
  if (!text) {
    jsonError.value = '请粘贴有效的 JSON 配置内容';
    return;
  }
  try {
    const parsed = JSON.parse(text) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      jsonError.value = '配置格式应为 JSON 对象';
      return;
    }
    draft.value = normalizeSqlFormatterProfile(parsed);
    jsonBuffer.value = JSON.stringify(draft.value, null, 2);
    emit('notify', `已导入 SQL 格式化规范：${draft.value.presetName}`);
  } catch {
    jsonError.value = 'JSON 解析失败，请检查括号与引号格式';
  }
}

function triggerFileImport() {
  fileInputRef.value?.click();
}

function handleFileImported(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  const reader = new FileReader();
  reader.onload = () => {
    jsonBuffer.value = String(reader.result ?? '');
    showJsonPanel.value = true;
    applyImportedJsonText();
  };
  reader.readAsText(file, 'utf-8');
}

function handleSaveOnly() {
  const saved = saveSqlFormatterProfile(draft.value);
  emit('saved', saved);
  emit('notify', `已保存 SQL 格式化规范：${saved.presetName}`);
  emit('close');
}

function handleSaveAndFormat() {
  const saved = saveSqlFormatterProfile(draft.value);
  emit('saved', saved);
  emit('apply-to-editor', saved);
  emit('notify', `已应用格式化规范「${saved.presetName}」并格式化当前 SQL`);
  emit('close');
}

function handleKeydown(ev: KeyboardEvent) {
  if (ev.key === 'Escape') {
    ev.preventDefault();
    emit('close');
  }
}
</script>

<template>
  <div
    v-if="visible"
    class="sfp-backdrop"
    role="dialog"
    aria-modal="true"
    aria-label="SQL 格式化风格规范配置"
    @keydown="handleKeydown"
    @mousedown.self="emit('close')"
  >
    <div class="sfp-modal">
      <header class="sfp-header">
        <div class="sfp-header-left">
          <span class="sfp-title">SQL 格式化风格规范</span>
          <span class="sfp-badge">{{ activePresetMatch || draft.presetName }}</span>
        </div>
        <div class="sfp-header-right">
          <button
            type="button"
            class="sfp-ghost-btn"
            title="展开或收起团队配置 JSON 导入/导出面板"
            @click="openJsonPanel"
          >
            {{ showJsonPanel ? '收起 JSON 分享' : '导入 / 导出 JSON' }}
          </button>
          <button type="button" class="sfp-close-btn" aria-label="关闭" @click="emit('close')">
            ×
          </button>
        </div>
      </header>

      <div class="sfp-body">
        <!-- Preset Cards -->
        <section class="sfp-section">
          <div class="sfp-section-label">内置团队风格预设</div>
          <div class="sfp-preset-grid">
            <button
              v-for="preset in BUILTIN_SQL_FORMATTER_PRESETS"
              :key="preset.presetName"
              type="button"
              class="sfp-preset-card"
              :class="{ active: activePresetMatch === preset.presetName }"
              @click="selectPreset(preset)"
            >
              <div class="sfp-preset-title">{{ preset.presetName }}</div>
              <div class="sfp-preset-meta">
                {{
                  preset.keywordCase === 'upper'
                    ? '关键字大写'
                    : preset.keywordCase === 'lower'
                      ? '关键字小写'
                      : '保持原大小写'
                }}
                ·
                {{ preset.commaStyle === 'leading' ? '前导逗号' : '后置逗号' }}
                ·
                {{ preset.indentSize }} 空格缩进
              </div>
            </button>
          </div>
        </section>

        <!-- Main Split: Controls Left, Live Preview Right -->
        <div class="sfp-split">
          <section class="sfp-controls">
            <div class="sfp-field">
              <label class="sfp-label" for="sfp-profile-name">规范名称</label>
              <input
                id="sfp-profile-name"
                type="text"
                class="sfp-input"
                :value="draft.presetName"
                placeholder="例如：数仓规范 / 业务研发统一规范"
                @input="updateField('presetName', ($event.target as HTMLInputElement).value)"
              />
            </div>

            <div class="sfp-field">
              <span class="sfp-label">关键字大小写</span>
              <div class="sfp-segmented">
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.keywordCase === 'upper' }"
                  @click="updateField('keywordCase', 'upper')"
                >
                  大写 (SELECT)
                </button>
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.keywordCase === 'lower' }"
                  @click="updateField('keywordCase', 'lower')"
                >
                  小写 (select)
                </button>
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.keywordCase === 'preserve' }"
                  @click="updateField('keywordCase', 'preserve')"
                >
                  保持原样
                </button>
              </div>
            </div>

            <div class="sfp-field">
              <span class="sfp-label">多字段逗号风格</span>
              <div class="sfp-segmented">
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.commaStyle === 'trailing' }"
                  @click="updateField('commaStyle', 'trailing')"
                >
                  后置逗号 (col,)
                </button>
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.commaStyle === 'leading' }"
                  @click="updateField('commaStyle', 'leading')"
                >
                  前导逗号 (, col)
                </button>
              </div>
            </div>

            <div class="sfp-field">
              <span class="sfp-label">缩进宽度</span>
              <div class="sfp-segmented">
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.indentSize === 2 }"
                  @click="updateField('indentSize', 2)"
                >
                  2 空格
                </button>
                <button
                  type="button"
                  class="sfp-seg-btn"
                  :class="{ active: draft.indentSize === 4 }"
                  @click="updateField('indentSize', 4)"
                >
                  4 空格
                </button>
              </div>
            </div>

            <div class="sfp-toggles">
              <label class="sfp-check-row">
                <input
                  type="checkbox"
                  :checked="draft.alignClauses"
                  @change="updateField('alignClauses', ($event.target as HTMLInputElement).checked)"
                />
                <span>子句多行对齐（SELECT / GROUP BY / ORDER BY / ON 独立缩进）</span>
              </label>

              <label class="sfp-check-row">
                <input
                  type="checkbox"
                  :checked="draft.spaceAroundOperators"
                  @change="
                    updateField('spaceAroundOperators', ($event.target as HTMLInputElement).checked)
                  "
                />
                <span>比较与算术运算符两侧自动留空格（<code>a = 1</code> vs <code>a=1</code>）</span>
              </label>

              <label class="sfp-check-row">
                <input
                  type="checkbox"
                  :checked="draft.newlineBeforeAndOr"
                  @change="
                    updateField('newlineBeforeAndOr', ($event.target as HTMLInputElement).checked)
                  "
                />
                <span>WHERE / HAVING / ON 中的 <code>AND / OR</code> 独立换行</span>
              </label>
            </div>
          </section>

          <section class="sfp-preview-wrap">
            <div class="sfp-preview-bar">
              <span class="sfp-section-label">实时格式化效果预览</span>
              <label class="sfp-compare-toggle">
                <input v-model="showRawComparison" type="checkbox" />
                <span>并排对比原 SQL</span>
              </label>
            </div>

            <div class="sfp-preview-panes" :class="{ 'is-split': showRawComparison }">
              <div v-if="showRawComparison" class="sfp-code-pane">
                <div class="sfp-pane-head">原始 SQL</div>
                <pre class="sfp-code">{{ effectiveSampleSql }}</pre>
              </div>
              <div class="sfp-code-pane is-result">
                <div class="sfp-pane-head">格式化结果（保留字符串、注释与参数占位符）</div>
                <pre class="sfp-code">{{ formattedPreview }}</pre>
              </div>
            </div>
          </section>
        </div>

        <!-- Team JSON Import / Export Panel -->
        <section v-if="showJsonPanel" class="sfp-json-panel">
          <div class="sfp-json-head">
            <span class="sfp-section-label">团队规范 JSON 分享与导入</span>
            <div class="sfp-json-actions">
              <button type="button" class="sfp-mini-btn" @click="copyProfileJson">复制 JSON</button>
              <button type="button" class="sfp-mini-btn" @click="downloadProfileJson">
                导出文件
              </button>
              <button type="button" class="sfp-mini-btn" @click="triggerFileImport">
                从文件导入
              </button>
              <button type="button" class="sfp-mini-btn primary" @click="applyImportedJsonText">
                应用下方 JSON
              </button>
              <input
                ref="fileInputRef"
                type="file"
                accept=".json,application/json"
                class="sfp-hidden-input"
                @change="handleFileImported"
              />
            </div>
          </div>
          <textarea
            v-model="jsonBuffer"
            class="sfp-json-textarea"
            rows="5"
            spellcheck="false"
            placeholder="粘贴团队共享的 SQL 格式化规范 JSON..."
          />
          <div v-if="jsonError" class="sfp-json-err">{{ jsonError }}</div>
        </section>
      </div>

      <footer class="sfp-footer">
        <span class="sfp-hint">配置自动保存在本地工作区，对所有 SQL 控制台生效 · Esc 关闭</span>
        <div class="sfp-footer-actions">
          <button type="button" class="sfp-btn" @click="emit('close')">取消</button>
          <button type="button" class="sfp-btn" @click="handleSaveOnly">仅保存规范</button>
          <button type="button" class="sfp-btn sfp-btn-primary" @click="handleSaveAndFormat">
            保存并格式化当前 SQL
          </button>
        </div>
      </footer>
    </div>
  </div>
</template>

<style scoped>
.sfp-backdrop {
  position: fixed;
  inset: 0;
  z-index: 125;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(10, 14, 22, 0.52);
  padding: 18px;
}

.sfp-modal {
  width: min(980px, 95vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
  border-radius: 10px;
  background: var(--bg-popup, var(--bg-island));
  border: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-sheet);
  color: var(--text-primary);
  overflow: hidden;
}

.sfp-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.sfp-header-left,
.sfp-header-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sfp-title {
  font-size: 14px;
  font-weight: 600;
}

.sfp-badge {
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  background: var(--accent-soft);
  color: var(--accent);
}

.sfp-close-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 17px;
  line-height: 1;
  cursor: pointer;
}

.sfp-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.sfp-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.sfp-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sfp-section-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.sfp-preset-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.sfp-preset-card {
  padding: 9px 11px;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-editor));
  color: var(--text-primary);
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.sfp-preset-card:hover {
  border-color: var(--accent);
}

.sfp-preset-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
}

.sfp-preset-title {
  font-size: 12.5px;
  font-weight: 600;
}

.sfp-preset-meta {
  font-size: 11px;
  color: var(--text-secondary);
}

.sfp-split {
  display: grid;
  grid-template-columns: 340px minmax(0, 1fr);
  gap: 14px;
  align-items: start;
}

.sfp-controls {
  display: flex;
  flex-direction: column;
  gap: 11px;
  padding: 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-editor));
}

.sfp-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.sfp-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.sfp-input {
  height: 30px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12.5px;
}

.sfp-input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.sfp-segmented {
  display: flex;
  gap: 4px;
}

.sfp-seg-btn {
  flex: 1;
  height: 28px;
  padding: 0 6px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
  white-space: nowrap;
}

.sfp-seg-btn.active {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 600;
}

.sfp-toggles {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 4px;
  border-top: 1px solid var(--border-subtle, var(--border));
}

.sfp-check-row {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 12px;
  line-height: 1.45;
  color: var(--text-primary);
  cursor: pointer;
}

.sfp-check-row input[type='checkbox'] {
  margin-top: 2px;
}

.sfp-check-row code {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--bg-control);
}

.sfp-preview-wrap {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.sfp-preview-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.sfp-compare-toggle {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--text-secondary);
  cursor: pointer;
}

.sfp-preview-panes {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
}

.sfp-preview-panes.is-split {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.sfp-code-pane {
  display: flex;
  flex-direction: column;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  overflow: hidden;
  min-width: 0;
}

.sfp-code-pane.is-result {
  border-color: color-mix(in srgb, var(--accent) 55%, var(--border-control, var(--border)));
}

.sfp-pane-head {
  padding: 5px 10px;
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  background: var(--bg-raised, var(--bg-chrome));
  border-bottom: 1px solid var(--border);
}

.sfp-code {
  margin: 0;
  padding: 10px 11px;
  height: 290px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--text-primary);
  white-space: pre;
}

.sfp-json-panel {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-editor));
}

.sfp-json-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.sfp-json-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.sfp-hidden-input {
  display: none;
}

.sfp-json-textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  resize: vertical;
}

.sfp-json-err {
  font-size: 11.5px;
  color: var(--prod);
}

.sfp-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 16px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.sfp-hint {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.sfp-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.sfp-ghost-btn {
  padding: 3px 9px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
}

.sfp-ghost-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.sfp-mini-btn {
  height: 25px;
  padding: 0 9px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}

.sfp-mini-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.sfp-btn {
  height: 30px;
  padding: 0 12px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 12.5px;
  cursor: pointer;
}

.sfp-btn:hover {
  background: var(--bg-hover);
}

.sfp-btn-primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
  font-weight: 500;
}

.sfp-btn-primary:hover {
  background: var(--accent-hover, var(--accent));
}

@media (max-width: 820px) {
  .sfp-preset-grid,
  .sfp-split,
  .sfp-preview-panes.is-split {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
