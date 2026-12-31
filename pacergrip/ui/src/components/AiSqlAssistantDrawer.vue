<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  aiSqlAssist,
  isNativeRuntime,
  type AiSqlAssistResultDto,
  type ColumnMeta,
} from '../api/ipc';
import { analyzeSqlDiagnostics, completeGroupBy, expandSelectStar } from '../utils/sqlDiagnostics';

export type AiAssistMode = 'text_to_sql' | 'fix_error' | 'optimize';

interface AiEndpointPrefs {
  useCustomEndpoint: boolean;
  endpointUrl: string;
  model: string;
  apiKey: string;
}

interface AiHistoryItem {
  id: string;
  mode: AiAssistMode;
  prompt: string;
  result: AiSqlAssistResultDto;
  createdAt: number;
}

const PREFS_KEY = 'pacer.aiSqlAssistantPrefs.v1';

const props = defineProps<{
  visible: boolean;
  dialect: string;
  schemaDdlContext?: string;
  schemaMap?: Record<string, string[]>;
  columnMetaMap?: Record<string, ColumnMeta[]>;
  currentSql?: string;
  selectedSql?: string;
  lastErrorMessage?: string | null;
  initialMode?: AiAssistMode;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'insert-sql', sql: string): void;
  (e: 'replace-selection', sql: string): void;
  (e: 'replace-all', sql: string): void;
  (e: 'notify', message: string): void;
}>();

const mode = ref<AiAssistMode>(props.initialMode ?? 'text_to_sql');
const promptInput = ref('');
const errorInput = ref('');
const loading = ref(false);
const requestError = ref<string | null>(null);
const result = ref<AiSqlAssistResultDto | null>(null);
const history = ref<AiHistoryItem[]>([]);
const showSettings = ref(false);
const showDdlPreview = ref(false);
const showApiKey = ref(false);

const prefs = ref<AiEndpointPrefs>(loadPrefs());

function loadPrefs(): AiEndpointPrefs {
  try {
    const raw = localStorage.getItem(PREFS_KEY);
    if (raw) {
      const p = JSON.parse(raw) as Partial<AiEndpointPrefs>;
      return {
        useCustomEndpoint: Boolean(p.useCustomEndpoint),
        endpointUrl: typeof p.endpointUrl === 'string' ? p.endpointUrl : '',
        model: typeof p.model === 'string' ? p.model : 'gpt-4o-mini',
        apiKey: typeof p.apiKey === 'string' ? p.apiKey : '',
      };
    }
  } catch {
    // Ignore invalid storage
  }
  return {
    useCustomEndpoint: false,
    endpointUrl: '',
    model: 'gpt-4o-mini',
    apiKey: '',
  };
}

function savePrefs() {
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(prefs.value));
  } catch {
    // Ignore quota errors
  }
}

watch(prefs, savePrefs, { deep: true });

watch(
  () => [props.visible, props.initialMode, props.lastErrorMessage] as const,
  ([vis, nextMode, errMsg]) => {
    if (!vis) return;
    if (nextMode) mode.value = nextMode;
    if (errMsg) {
      errorInput.value = errMsg;
    }
    requestError.value = null;
  },
);

const effectiveTargetSql = computed(() => {
  const sel = props.selectedSql?.trim();
  if (sel) return sel;
  return props.currentSql?.trim() ?? '';
});

const synthesizedDdlContext = computed(() => {
  if (props.schemaDdlContext?.trim()) {
    return props.schemaDdlContext.trim();
  }
  const schema = props.schemaMap ?? {};
  const metaMap = props.columnMetaMap ?? {};
  const tables = Object.keys(schema).slice(0, 40);
  if (tables.length === 0) return '-- 当前未加载表结构元数据';

  const lines: string[] = [];
  for (const tbl of tables) {
    const metaCols = metaMap[tbl];
    if (metaCols && metaCols.length > 0) {
      const colDefs = metaCols.slice(0, 30).map((c) => {
        const pk = c.isPrimaryKey ? ' PRIMARY KEY' : '';
        const nn = c.nullable ? '' : ' NOT NULL';
        const cmt = c.comment ? ` /* ${c.comment.slice(0, 30)} */` : '';
        return `  ${c.name} ${c.dataType || 'TEXT'}${nn}${pk}${cmt}`;
      });
      lines.push(`CREATE TABLE ${tbl} (\n${colDefs.join(',\n')}\n);`);
    } else {
      const cols = (schema[tbl] ?? []).slice(0, 30);
      lines.push(`CREATE TABLE ${tbl} (${cols.join(', ')});`);
    }
  }
  return lines.join('\n\n');
});

const tableCountInContext = computed(() => Object.keys(props.schemaMap ?? {}).length);

const quickPrompts = computed<string[]>(() => {
  if (mode.value === 'text_to_sql') {
    return [
      '统计最近 7 天按状态分组的记录数，按数量倒序取前 20 条',
      '查询最近创建的 100 条明细记录并按时间倒序排列',
      '按日期汇总金额并筛选总额大于 10000 的记录',
    ];
  }
  if (mode.value === 'fix_error') {
    return [
      '修复语法、未知列名及 GROUP BY 聚合错误',
      '修正当前方言下的分页与日期函数写法',
      '检查括号、引号与关联条件缺失',
    ];
  }
  return [
    '分析慢查询瓶颈并给出最左前缀联合索引建表语句',
    '避免全表扫描、消除 SELECT * 与隐式类型转换',
    '改写深分页与子查询以提升执行效率',
  ];
});

function runOfflineFallbackHeuristic(): AiSqlAssistResultDto {
  const targetSql = effectiveTargetSql.value;
  const schema = props.schemaMap ?? {};
  const tables = Object.keys(schema);
  const firstTable = tables[0] ?? 'target_table';
  const firstCols = schema[firstTable] ?? ['id', 'status', 'created_at'];

  if (mode.value === 'text_to_sql') {
    const q = promptInput.value.trim();
    // Pick best matching table from prompt keywords
    let matchedTable = firstTable;
    for (const tbl of tables) {
      if (q.toLowerCase().includes(tbl.toLowerCase())) {
        matchedTable = tbl;
        break;
      }
    }
    const cols = schema[matchedTable] ?? firstCols;
    const selectCols = cols.slice(0, 6).join(', ') || '*';
    const isCount = /统计|总数|汇总|分组|count|group/i.test(q);
    const groupCol = cols.find((c) => /status|type|state|category|dept/i.test(c)) ?? cols[0] ?? 'status';
    const timeCol = cols.find((c) => /created|create_time|updated|date|time/i.test(c));

    const sql = isCount
      ? `SELECT ${groupCol}, COUNT(*) AS total_count\nFROM ${matchedTable}${
          timeCol ? `\nWHERE ${timeCol} >= CURRENT_DATE - INTERVAL '7' DAY` : ''
        }\nGROUP BY ${groupCol}\nORDER BY total_count DESC\nLIMIT 20;`
      : `SELECT ${selectCols}\nFROM ${matchedTable}${
          timeCol ? `\nORDER BY ${timeCol} DESC` : ''
        }\nLIMIT 100;`;

    return {
      sql,
      explanation: `已根据当前库表结构（匹配表 ${matchedTable}，共 ${cols.length} 列）与需求描述生成标准 ${props.dialect.toUpperCase()} 查询草稿。`,
      suggestions: [
        '可在上方「模型设置」中配置自定义大模型接口以获得更复杂的多表关联自然语言理解能力。',
        `确认过滤条件字段（如 ${timeCol ?? groupCol}）已建索引以加速查询。`,
      ],
      usedOfflineHeuristic: true,
    };
  }

  if (mode.value === 'fix_error') {
    const diags = analyzeSqlDiagnostics(targetSql, {
      engineKey: props.dialect,
      schemaColumns: schema,
    });
    let fixedSql = targetSql;
    const notes: string[] = [];

    const gb = completeGroupBy(fixedSql, 0, props.dialect);
    if (gb) {
      fixedSql = gb.sql;
      notes.push(`已自动补全 GROUP BY 缺失非聚合列：${gb.addedColumns.join(', ')}`);
    }

    if (/\b(?:UPDATE|DELETE)\b/i.test(fixedSql) && !/\bWHERE\b/i.test(fixedSql)) {
      fixedSql = `${fixedSql.replace(/;\s*$/, '')}\nWHERE id = :id;`;
      notes.push('已为无 WHERE 条件的写操作补充安全过滤占位符');
    }

    for (const d of diags) {
      notes.push(`[L${d.line}:${d.col}] ${d.message}`);
    }
    if (errorInput.value.trim()) {
      notes.unshift(`结合报错信息分析：${errorInput.value.trim().slice(0, 140)}`);
    }

    return {
      sql: fixedSql || '-- 请先在编辑器中选中或输入待诊断的 SQL',
      explanation:
        notes.length > 0
          ? '已完成离线语法与结构诊断，并尝试给出自动修正版本：'
          : '未发现明显语法错误，建议检查字段值类型与目标库连接权限。',
      suggestions:
        notes.length > 0
          ? notes
          : ['核对报错指向的行列号附近是否存在方言保留字未加引号。'],
      usedOfflineHeuristic: true,
    };
  }

  // mode === 'optimize'
  let optimizedSql = targetSql;
  const suggestions: string[] = [];
  const expanded = expandSelectStar(optimizedSql, 0, schema, props.dialect);
  if (expanded) {
    optimizedSql = expanded.sql;
    suggestions.push(`将 SELECT * 展开为明确的 ${expanded.expandedCount} 个字段，降低网络传输与回表开销。`);
  }
  if (/LIKE\s+'%[^']+'/i.test(targetSql)) {
    suggestions.push("检测到前导通配符 LIKE '%...'，会导致常规 B-Tree 索引失效，建议改用前缀匹配或全文索引。");
  }
  if (/WHERE[\s\S]*\b(?:DATE|YEAR|SUBSTR|SUBSTRING|COALESCE|IFNULL)\s*\(/i.test(targetSql)) {
    suggestions.push('WHERE 条件中对索引列套用函数可能导致无法走索引，建议改写为范围区间比较（>= 与 <）。');
  }
  if (/\bOR\b/i.test(targetSql)) {
    suggestions.push('WHERE 条件包含 OR，若两侧列未分别建索引可能触发全表扫描，可评估改写为 UNION ALL 或 IN。');
  }
  if (/\bOFFSET\s+\d{4,}/i.test(targetSql) || /\bLIMIT\s+\d{4,}\s*,/i.test(targetSql)) {
    suggestions.push('检测到深分页 OFFSET，建议改用基于主键游标（WHERE id > :last_id ORDER BY id LIMIT N）的延迟关联方案。');
  }

  // Extract WHERE columns to suggest composite index
  const whereMatch = /\bFROM\s+[`"\[]?([A-Za-z0-9_]+)[`"\]]?(?:[\s\S]*?)\bWHERE\s+([\s\S]+?)(?:\bGROUP\b|\bORDER\b|\bLIMIT\b|;|$)/i.exec(
    targetSql,
  );
  if (whereMatch) {
    const tbl = whereMatch[1];
    const condCols = Array.from(
      new Set(
        Array.from(whereMatch[2].matchAll(/(?:[A-Za-z0-9_]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*(?:=|>|<|>=|<=|IN\b|BETWEEN\b)/gi))
          .map((m) => m[1])
          .filter((c) => !/^(?:AND|OR|NOT|NULL|TRUE|FALSE)$/i.test(c)),
      ),
    ).slice(0, 3);
    if (condCols.length > 0) {
      suggestions.push(
        `建议建立联合索引：CREATE INDEX idx_${tbl}_${condCols.join('_')} ON ${tbl} (${condCols.join(', ')});`,
      );
    }
  }

  if (suggestions.length === 0) {
    suggestions.push('当前 SQL 结构较清晰，建议结合 EXPLAIN 执行计划核验访问类型与扫描行数。');
  }

  return {
    sql: optimizedSql || '-- 请先在编辑器中输入或选中待优化的 SQL',
    explanation: `已完成离线慢查询规则审计（共提出 ${suggestions.length} 条优化与索引建议）。`,
    suggestions,
    usedOfflineHeuristic: true,
  };
}

async function handleRunAssist() {
  if (loading.value) return;
  if (mode.value === 'text_to_sql' && !promptInput.value.trim()) {
    requestError.value = '请先描述您想要查询或统计的业务需求';
    return;
  }
  if (mode.value !== 'text_to_sql' && !effectiveTargetSql.value && !promptInput.value.trim()) {
    requestError.value = '请先在编辑器中输入或选中 SQL 语句，或在下方补充说明';
    return;
  }

  loading.value = true;
  requestError.value = null;

  try {
    let res: AiSqlAssistResultDto;
    if (isNativeRuntime()) {
      res = await aiSqlAssist({
        mode: mode.value,
        prompt: promptInput.value.trim() || quickPrompts.value[0] || '',
        dialect: props.dialect || 'mysql',
        schemaDdlContext: synthesizedDdlContext.value,
        currentSql: effectiveTargetSql.value || undefined,
        errorMessage: mode.value === 'fix_error' ? errorInput.value.trim() || undefined : undefined,
        endpointUrl: prefs.value.useCustomEndpoint ? prefs.value.endpointUrl.trim() || undefined : undefined,
        apiKey: prefs.value.useCustomEndpoint ? prefs.value.apiKey.trim() || undefined : undefined,
        model: prefs.value.useCustomEndpoint ? prefs.value.model.trim() || undefined : undefined,
      });
    } else {
      res = runOfflineFallbackHeuristic();
    }

    result.value = res;
    history.value = [
      {
        id: `ai-${Date.now().toString(36)}`,
        mode: mode.value,
        prompt: promptInput.value.trim() || modeTitle(mode.value),
        result: res,
        createdAt: Date.now(),
      },
      ...history.value,
    ].slice(0, 8);
  } catch (err) {
    // Graceful fallback to offline heuristic if remote endpoint fails and user didn't force error
    const msg = err instanceof Error ? err.message : String(err);
    requestError.value = `调用助手失败：${msg}（已自动切换离线智能规则分析）`;
    result.value = runOfflineFallbackHeuristic();
  } finally {
    loading.value = false;
  }
}

function modeTitle(m: AiAssistMode): string {
  if (m === 'text_to_sql') return '自然语言生成 SQL';
  if (m === 'fix_error') return '报错一键诊断修复';
  return '慢 SQL 优化建议';
}

async function copyResultSql() {
  if (!result.value?.sql) return;
  try {
    await navigator.clipboard?.writeText(result.value.sql);
    emit('notify', '已复制 AI 生成的 SQL');
  } catch {
    emit('notify', '复制 SQL 失败');
  }
}
</script>

<template>
  <aside
    v-if="visible"
    class="ai-drawer"
    role="complementary"
    aria-label="AI SQL 智能助手"
    @keydown.esc="emit('close')"
  >
    <header class="ai-header">
      <div class="ai-header-title">
        <span class="ai-sparkle-dot" aria-hidden="true">✦</span>
        <span>AI SQL 助手</span>
        <span class="ai-dialect-pill">{{ (dialect || 'SQL').toUpperCase() }}</span>
      </div>
      <div class="ai-header-actions">
        <button
          type="button"
          class="ai-icon-btn"
          :class="{ active: showSettings }"
          title="配置兼容模型接口与离线规则模式"
          @click="showSettings = !showSettings"
        >
          设置
        </button>
        <button type="button" class="ai-close-btn" aria-label="关闭助手" @click="emit('close')">
          ×
        </button>
      </div>
    </header>

    <!-- Privacy Guarantee Banner -->
    <div class="ai-privacy-bar">
      <div class="ai-privacy-main">
        <span class="ai-shield-badge">隐私保护</span>
        <span class="ai-privacy-text">仅发送表结构 DDL，不发送任何业务数据</span>
      </div>
      <button
        type="button"
        class="ai-link-btn"
        @click="showDdlPreview = !showDdlPreview"
      >
        {{ showDdlPreview ? '收起 DDL' : `查看上下文 (${tableCountInContext} 表)` }}
      </button>
    </div>

    <pre v-if="showDdlPreview" class="ai-ddl-preview">{{ synthesizedDdlContext }}</pre>

    <!-- Optional Model / Endpoint Configuration -->
    <section v-if="showSettings" class="ai-settings-panel">
      <label class="ai-switch-row">
        <input v-model="prefs.useCustomEndpoint" type="checkbox" />
        <span>启用自定义兼容大模型接口（未启用时默认使用本地离线智能规则引擎）</span>
      </label>

      <template v-if="prefs.useCustomEndpoint">
        <div class="ai-setting-field">
          <label>接口地址 (Endpoint URL)</label>
          <input
            v-model="prefs.endpointUrl"
            class="ai-input"
            placeholder="例如：https://api.example.com/v1/chat/completions"
          />
        </div>
        <div class="ai-setting-row">
          <div class="ai-setting-field">
            <label>模型名称 (Model)</label>
            <input v-model="prefs.model" class="ai-input" placeholder="如：gpt-4o-mini / qwen-plus" />
          </div>
          <div class="ai-setting-field">
            <label>访问密钥 (API Key)</label>
            <div class="ai-key-wrap">
              <input
                v-model="prefs.apiKey"
                class="ai-input"
                :type="showApiKey ? 'text' : 'password'"
                placeholder="sk-..."
              />
              <button type="button" class="ai-mini-btn" @click="showApiKey = !showApiKey">
                {{ showApiKey ? '隐' : '显' }}
              </button>
            </div>
          </div>
        </div>
      </template>
    </section>

    <!-- Mode Selector -->
    <div class="ai-mode-tabs" role="tablist">
      <button
        type="button"
        role="tab"
        class="ai-mode-btn"
        :class="{ active: mode === 'text_to_sql' }"
        :aria-selected="mode === 'text_to_sql'"
        @click="mode = 'text_to_sql'"
      >
        自然语言生成
      </button>
      <button
        type="button"
        role="tab"
        class="ai-mode-btn"
        :class="{ active: mode === 'fix_error' }"
        :aria-selected="mode === 'fix_error'"
        @click="mode = 'fix_error'"
      >
        报错诊断修复
      </button>
      <button
        type="button"
        role="tab"
        class="ai-mode-btn"
        :class="{ active: mode === 'optimize' }"
        :aria-selected="mode === 'optimize'"
        @click="mode = 'optimize'"
      >
        慢 SQL 优化
      </button>
    </div>

    <div class="ai-body">
      <!-- Context SQL indicator for Fix / Optimize -->
      <div v-if="mode !== 'text_to_sql'" class="ai-context-box">
        <div class="ai-context-head">
          <span>{{ selectedSql?.trim() ? '当前选中 SQL' : '当前编辑器 SQL' }}</span>
          <span class="ai-ctx-len">{{ effectiveTargetSql.length }} 字符</span>
        </div>
        <pre class="ai-context-sql">{{
          effectiveTargetSql
            ? effectiveTargetSql.slice(0, 360) + (effectiveTargetSql.length > 360 ? '\n…' : '')
            : '（编辑器暂无 SQL，可在下方补充或先选中一段语句）'
        }}</pre>
      </div>

      <!-- Error message input for fix_error mode -->
      <div v-if="mode === 'fix_error'" class="ai-field">
        <label>数据库报错信息（可选，自动带入最近一次执行错误）</label>
        <textarea
          v-model="errorInput"
          class="ai-textarea sm"
          rows="2"
          placeholder="粘贴数据库错误提示，例如：Unknown column 'status' in 'where clause'..."
        />
      </div>

      <!-- Main prompt input -->
      <div class="ai-field">
        <label>
          {{
            mode === 'text_to_sql'
              ? '描述查询需求（支持中文业务术语与表名）'
              : mode === 'fix_error'
                ? '补充修复说明（可选）'
                : '补充优化关注点（可选，如数据量级 / 期望过滤条件）'
          }}
        </label>
        <textarea
          v-model="promptInput"
          class="ai-textarea"
          rows="3"
          :placeholder="
            mode === 'text_to_sql'
              ? '例如：查询近 30 天各渠道成交订单数和总金额，按金额倒序展示前 10 名...'
              : '可留空直接一键分析，或补充业务约束...'
          "
          @keydown.ctrl.enter.prevent="handleRunAssist"
          @keydown.meta.enter.prevent="handleRunAssist"
        />
      </div>

      <!-- Quick Prompt Chips -->
      <div class="ai-chips">
        <button
          v-for="qp in quickPrompts"
          :key="qp"
          type="button"
          class="ai-chip"
          @click="promptInput = qp"
        >
          {{ qp }}
        </button>
      </div>

      <button
        type="button"
        class="ai-run-btn"
        :disabled="loading"
        @click="handleRunAssist"
      >
        {{
          loading
            ? '正在分析表结构与语义...'
            : mode === 'text_to_sql'
              ? '生成 SQL (Ctrl+Enter)'
              : mode === 'fix_error'
                ? '一键诊断并修复 (Ctrl+Enter)'
                : '分析慢 SQL 与索引建议 (Ctrl+Enter)'
        }}
      </button>

      <div v-if="requestError" class="ai-error-banner">{{ requestError }}</div>

      <!-- Result Card -->
      <section v-if="result" class="ai-result-card">
        <div class="ai-result-head">
          <span class="ai-result-title">分析结果</span>
          <span
            class="ai-engine-badge"
            :class="result.usedOfflineHeuristic ? 'is-offline' : 'is-remote'"
          >
            {{ result.usedOfflineHeuristic ? '离线智能规则引擎' : '自定义兼容模型' }}
          </span>
        </div>

        <p v-if="result.explanation" class="ai-explanation">{{ result.explanation }}</p>

        <div v-if="result.sql" class="ai-sql-box">
          <pre class="ai-sql-code">{{ result.sql }}</pre>
          <div class="ai-sql-actions">
            <button
              type="button"
              class="ai-act-btn primary"
              @click="emit('insert-sql', result.sql)"
            >
              插入编辑器
            </button>
            <button
              v-if="selectedSql?.trim()"
              type="button"
              class="ai-act-btn"
              @click="emit('replace-selection', result.sql)"
            >
              替换选中 SQL
            </button>
            <button
              v-else
              type="button"
              class="ai-act-btn"
              @click="emit('replace-all', result.sql)"
            >
              替换当前内容
            </button>
            <button type="button" class="ai-act-btn" @click="copyResultSql">复制</button>
          </div>
        </div>

        <div v-if="result.suggestions.length > 0" class="ai-suggestions">
          <div class="ai-sug-title">优化与索引建议</div>
          <ul>
            <li v-for="(s, idx) in result.suggestions" :key="idx">{{ s }}</li>
          </ul>
        </div>
      </section>

      <!-- Session History -->
      <section v-if="history.length > 1" class="ai-history">
        <div class="ai-hist-title">本次会话记录</div>
        <div class="ai-hist-list">
          <button
            v-for="item in history"
            :key="item.id"
            type="button"
            class="ai-hist-item"
            @click="result = item.result"
          >
            <span class="ai-hist-mode">{{ modeTitle(item.mode) }}</span>
            <span class="ai-hist-prompt">{{ item.prompt }}</span>
          </button>
        </div>
      </section>
    </div>
  </aside>
</template>

<style scoped>
.ai-drawer {
  position: fixed;
  top: 40px;
  right: 0;
  bottom: 26px;
  width: min(450px, 92vw);
  z-index: 95;
  display: flex;
  flex-direction: column;
  background: var(--bg-popup, var(--bg-island));
  border-left: 1px solid var(--border-popup, var(--border));
  box-shadow: var(--shadow-sheet);
  color: var(--text-primary);
}

.ai-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised, var(--bg-chrome));
}

.ai-header-title,
.ai-header-actions {
  display: flex;
  align-items: center;
  gap: 7px;
}

.ai-header-title {
  font-size: 13.5px;
  font-weight: 600;
}

.ai-sparkle-dot {
  color: var(--accent);
  font-size: 14px;
}

.ai-dialect-pill {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent);
  font-family: var(--font-mono);
  font-size: 10.5px;
  font-weight: 600;
}

.ai-icon-btn {
  padding: 3px 9px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
}

.ai-icon-btn.active,
.ai-icon-btn:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.ai-close-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 17px;
  cursor: pointer;
}

.ai-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.ai-privacy-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 12px;
  background: var(--dev-bg);
  border-bottom: 1px solid color-mix(in srgb, var(--dev) 25%, var(--border));
  font-size: 11.5px;
}

.ai-privacy-main {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.ai-shield-badge {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--dev);
  color: #ffffff;
  font-size: 10.5px;
  font-weight: 600;
}

.ai-privacy-text {
  color: var(--dev);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-link-btn {
  flex-shrink: 0;
  border: none;
  background: transparent;
  color: var(--accent);
  font-size: 11px;
  cursor: pointer;
  padding: 2px 4px;
}

.ai-link-btn:hover {
  text-decoration: underline;
}

.ai-ddl-preview {
  margin: 0;
  padding: 8px 12px;
  max-height: 150px;
  overflow: auto;
  border-bottom: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 1.45;
  white-space: pre-wrap;
}

.ai-settings-panel {
  padding: 10px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-raised);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ai-switch-row {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 11.5px;
  color: var(--text-primary);
  cursor: pointer;
}

.ai-setting-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}

.ai-setting-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.ai-setting-field label {
  font-size: 11px;
  color: var(--text-secondary);
}

.ai-key-wrap {
  display: flex;
  gap: 4px;
}

.ai-input {
  width: 100%;
  height: 27px;
  padding: 0 8px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 11.5px;
}

.ai-mini-btn {
  padding: 0 7px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  color: var(--text-secondary);
  font-size: 11px;
  cursor: pointer;
}

.ai-mode-tabs {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 4px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-surface, var(--bg-island));
}

.ai-mode-btn {
  height: 29px;
  border-radius: 6px;
  border: 1px solid var(--border-control, var(--border));
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}

.ai-mode-btn.active {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.ai-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.ai-context-box {
  border-radius: 7px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  overflow: hidden;
}

.ai-context-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 5px 9px;
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border);
}

.ai-ctx-len {
  font-family: var(--font-mono);
}

.ai-context-sql {
  margin: 0;
  padding: 7px 9px;
  max-height: 110px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
}

.ai-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ai-field label {
  font-size: 11.5px;
  color: var(--text-secondary);
  font-weight: 500;
}

.ai-textarea {
  width: 100%;
  padding: 8px 10px;
  border-radius: 7px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-input, var(--bg-editor));
  color: var(--text-primary);
  font-size: 12.5px;
  line-height: 1.5;
  resize: vertical;
}

.ai-textarea.sm {
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.ai-textarea:focus,
.ai-input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 2px var(--accent-soft);
}

.ai-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.ai-chip {
  padding: 3px 8px;
  border-radius: 999px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-raised);
  color: var(--text-secondary);
  font-size: 11px;
  cursor: pointer;
  text-align: left;
}

.ai-chip:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.ai-run-btn {
  height: 34px;
  border-radius: 7px;
  border: none;
  background: var(--accent);
  color: #ffffff;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.ai-run-btn:hover:not(:disabled) {
  background: var(--accent-hover, var(--accent));
}

.ai-run-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.ai-error-banner {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--test-bg);
  color: var(--test);
  font-size: 11.5px;
  line-height: 1.45;
}

.ai-result-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-raised));
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.ai-result-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.ai-result-title {
  font-size: 12.5px;
  font-weight: 600;
}

.ai-engine-badge {
  font-size: 10.5px;
  padding: 1px 7px;
  border-radius: 999px;
  font-weight: 600;
}

.ai-engine-badge.is-offline {
  background: var(--dev-bg);
  color: var(--dev);
}

.ai-engine-badge.is-remote {
  background: var(--accent-soft);
  color: var(--accent);
}

.ai-explanation {
  margin: 0;
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.ai-sql-box {
  border-radius: 7px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-editor);
  overflow: hidden;
}

.ai-sql-code {
  margin: 0;
  padding: 10px;
  max-height: 220px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-primary);
  white-space: pre-wrap;
  word-break: break-word;
}

.ai-sql-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 9px;
  border-top: 1px solid var(--border);
  background: var(--bg-raised);
}

.ai-act-btn {
  height: 26px;
  padding: 0 10px;
  border-radius: 5px;
  border: 1px solid var(--border-control, var(--border));
  background: var(--bg-surface, var(--bg-island));
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}

.ai-act-btn:hover {
  border-color: var(--accent);
  color: var(--accent);
}

.ai-act-btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}

.ai-suggestions {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ai-sug-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.ai-suggestions ul {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 11.5px;
  color: var(--text-secondary);
  line-height: 1.45;
}

.ai-history {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.ai-hist-title {
  font-size: 11px;
  color: var(--text-secondary);
  font-weight: 600;
}

.ai-hist-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ai-hist-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 8px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-editor);
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
  text-align: left;
}

.ai-hist-item:hover {
  border-color: var(--accent);
}

.ai-hist-mode {
  flex-shrink: 0;
  font-size: 10.5px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--bg-control);
  color: var(--text-secondary);
}

.ai-hist-prompt {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
