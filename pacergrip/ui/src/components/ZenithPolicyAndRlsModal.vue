<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import {
  detectPlanRegressionStudio,
  evaluateCustomPolicyDslStudio,
  simulatePgRlsPolicy,
  type ConnectionProfile,
  type DatabaseMeta,
  type PgRlsPersonaSpecDto,
  type PgRlsPolicySimResultDto,
  type StudioPlanRegressionResultDto,
  type StudioPolicyDslEvalResultDto,
  type StudioPolicyDslRuleSpecDto,
} from '../api/ipc';
import { downloadTextFile } from '../utils/sqlTools';

export type ZenithPolicyRlsTab = 'plan-regression' | 'policy-dsl' | 'pg-rls';

const props = defineProps<{
  visible: boolean;
  initialTab?: ZenithPolicyRlsTab;
  connections: ConnectionProfile[];
  databasesByProfile: Record<string, DatabaseMeta[]>;
  initialProfileId?: string;
  initialDbName?: string;
  initialSql?: string;
  initialTableName?: string;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'send-sql-to-editor', payload: { sql: string; profileId?: string; dbName?: string }): void;
  (e: 'notify', message: string, isError?: boolean): void;
}>();

const activeTab = ref<ZenithPolicyRlsTab>('plan-regression');
const selectedProfileId = ref('');
const selectedDbName = ref('');

// ---- Tab A: Query Plan Regression & Hint Pinning ----
const planSql = ref('SELECT * FROM orders WHERE tenant_id = 1001 AND status = \'PAID\' ORDER BY created_at DESC LIMIT 50;');
const preferredIndex = ref('idx_orders_tenant_status');
const planBusy = ref(false);
const planError = ref('');
const planResult = ref<StudioPlanRegressionResultDto | null>(null);

// ---- Tab B: Policy-as-Code Custom SQL Audit DSL Builder & Test Matrix ----
const DSL_KIND_OPTIONS: Array<{ value: StudioPolicyDslRuleSpecDto['dslKind']; label: string; sampleConfig: string }> = [
  { value: 'TABLE_REQUIRED_COLUMNS', label: '建表必含审计字段', sampleConfig: '{"columns":["id","created_at","updated_at"]}' },
  { value: 'MAX_INDEX_COUNT', label: '单表最大索引数限制', sampleConfig: '{"max":5}' },
  { value: 'MAX_VARCHAR_LEN', label: 'VARCHAR 最大长度阈值', sampleConfig: '{"max":512}' },
  { value: 'MAX_IN_ITEMS', label: 'IN 列表最大元素个数', sampleConfig: '{"max":200}' },
  { value: 'NAMING_REGEX', label: '对象命名正则约束', sampleConfig: '{"pattern":"^[a-z][a-z0-9_]*$"}' },
  { value: 'FORBIDDEN_AST_CLAUSE', label: '禁止高危子句/语法', sampleConfig: '{"clauses":["SELECT *","TRUNCATE","DROP DATABASE"]}' },
  { value: 'REQUIRE_COMMENT', label: '表与列必须含注释', sampleConfig: '{"requireTableComment":true,"requireColumnComment":true}' },
];

const dslDialect = ref('mysql');
const dslSql = ref('CREATE TABLE bad_orders (id BIGINT PRIMARY KEY, memo VARCHAR(2048));');
const dslRules = ref<StudioPolicyDslRuleSpecDto[]>([
  {
    ruleCode: 'ZEN-001',
    title: '建表必须包含创建时间与更新时间',
    severity: 'BLOCK',
    dslKind: 'TABLE_REQUIRED_COLUMNS',
    configJson: '{"columns":["id","created_at","updated_at"]}',
  },
  {
    ruleCode: 'ZEN-002',
    title: 'VARCHAR 长度不得超过 512',
    severity: 'WARN',
    dslKind: 'MAX_VARCHAR_LEN',
    configJson: '{"max":512}',
  },
]);
const positiveSamplesText = ref(
  'CREATE TABLE good_orders (id BIGINT PRIMARY KEY, created_at DATETIME, updated_at DATETIME, note VARCHAR(128)) COMMENT=\'订单表\';',
);
const negativeSamplesText = ref(
  'CREATE TABLE bad_orders (id BIGINT PRIMARY KEY, note VARCHAR(2048));',
);
const dslIncludeSarif = ref(true);
const dslBusy = ref(false);
const dslError = ref('');
const dslResult = ref<StudioPolicyDslEvalResultDto | null>(null);

// ---- Tab C: PostgreSQL Row-Level Security Designer & Simulator ----
const rlsForm = reactive({
  schemaName: 'public',
  tableName: 'orders',
  policyName: 'orders_tenant_isolation_policy',
  commandScope: 'ALL' as 'ALL' | 'SELECT' | 'INSERT' | 'UPDATE' | 'DELETE',
  targetRolesText: 'app_reader, app_writer',
  usingExpr: "tenant_id = current_setting('app.tenant_id', true)::bigint",
  withCheckExpr: "tenant_id = current_setting('app.tenant_id', true)::bigint",
  forceRls: true,
});
const rlsPersonas = ref<PgRlsPersonaSpecDto[]>([
  { label: '租户 A 业务员', roleName: 'app_reader', tenantId: '1001', userId: 'u_alice', extraClaimsJson: '{}' },
  { label: '租户 B 审计员', roleName: 'app_reader', tenantId: '2002', userId: 'u_bob', extraClaimsJson: '{}' },
  { label: '无租户上下文访客', roleName: 'app_reader', tenantId: '', userId: 'u_anon', extraClaimsJson: '{}' },
]);
const rlsBusy = ref(false);
const rlsError = ref('');
const rlsResult = ref<PgRlsPolicySimResultDto | null>(null);

const availableDbs = computed(() =>
  selectedProfileId.value ? (props.databasesByProfile[selectedProfileId.value] ?? []) : [],
);

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (props.initialTab) activeTab.value = props.initialTab;
    selectedProfileId.value = props.initialProfileId || props.connections[0]?.id || '';
    selectedDbName.value =
      props.initialDbName ||
      (selectedProfileId.value ? props.databasesByProfile[selectedProfileId.value]?.[0]?.name ?? '' : '');
    if (props.initialSql && props.initialSql.trim()) {
      planSql.value = props.initialSql;
      dslSql.value = props.initialSql;
    }
    if (props.initialTableName) {
      rlsForm.tableName = props.initialTableName;
    }
  },
  { immediate: true },
);

async function runPlanRegression(action: 'check' | 'save_baseline' | 'list' | 'pin_hint') {
  planBusy.value = true;
  planError.value = '';
  try {
    const res = await detectPlanRegressionStudio({
      profileId: selectedProfileId.value,
      database: selectedDbName.value,
      sql: planSql.value,
      action,
      preferredIndex: preferredIndex.value.trim() || null,
    });
    planResult.value = res;
    emit('notify', res.summary || `执行计划操作完成 (${action})`);
  } catch (err) {
    planError.value = String(err);
  } finally {
    planBusy.value = false;
  }
}

function addDslRule() {
  const nextNum = dslRules.value.length + 1;
  dslRules.value.push({
    ruleCode: `ZEN-${String(nextNum).padStart(3, '0')}`,
    title: '自定义审计规则',
    severity: 'WARN',
    dslKind: 'FORBIDDEN_AST_CLAUSE',
    configJson: '{"clauses":["SELECT *"]}',
  });
}

function removeDslRule(idx: number) {
  dslRules.value.splice(idx, 1);
}

function applyDslSampleConfig(rule: StudioPolicyDslRuleSpecDto) {
  const opt = DSL_KIND_OPTIONS.find((o) => o.value === rule.dslKind);
  if (opt) rule.configJson = opt.sampleConfig;
}

async function runPolicyDslEval() {
  dslBusy.value = true;
  dslError.value = '';
  try {
    const pos = positiveSamplesText.value
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter(Boolean);
    const neg = negativeSamplesText.value
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter(Boolean);
    const res = await evaluateCustomPolicyDslStudio({
      sql: dslSql.value,
      dialect: dslDialect.value,
      rules: dslRules.value,
      positiveSamples: pos,
      negativeSamples: neg,
      includeSarif: dslIncludeSarif.value,
    });
    dslResult.value = res;
    emit('notify', res.summary || `策略校验完成（违规 ${res.violations.length} 项）`);
  } catch (err) {
    dslError.value = String(err);
  } finally {
    dslBusy.value = false;
  }
}

function exportPolicySarif() {
  if (!dslResult.value?.sarifJson) return;
  downloadTextFile('pacer-policy-audit.sarif.json', dslResult.value.sarifJson, 'application/json;charset=utf-8');
  emit('notify', '已导出 SARIF 审计报告');
}

function addRlsPersona() {
  rlsPersonas.value.push({
    label: `测试角色 #${rlsPersonas.value.length + 1}`,
    roleName: 'app_reader',
    tenantId: String(1000 + rlsPersonas.value.length + 1),
    userId: '',
    extraClaimsJson: '{}',
  });
}

function removeRlsPersona(idx: number) {
  rlsPersonas.value.splice(idx, 1);
}

async function runPgRlsSimulation() {
  rlsBusy.value = true;
  rlsError.value = '';
  try {
    const roles = rlsForm.targetRolesText
      .split(/[,，\s]+/)
      .map((r) => r.trim())
      .filter(Boolean);
    const res = await simulatePgRlsPolicy({
      profileId: selectedProfileId.value || null,
      database: selectedDbName.value || null,
      schemaName: rlsForm.schemaName.trim() || 'public',
      tableName: rlsForm.tableName.trim() || 'orders',
      policyName: rlsForm.policyName.trim() || 'rls_policy',
      commandScope: rlsForm.commandScope,
      targetRoles: roles.length > 0 ? roles : ['PUBLIC'],
      usingExpr: rlsForm.usingExpr,
      withCheckExpr: rlsForm.withCheckExpr.trim() || null,
      forceRls: rlsForm.forceRls,
      personas: rlsPersonas.value,
    });
    rlsResult.value = res;
    emit('notify', res.summary || '行级安全策略沙盒模拟完成');
  } catch (err) {
    rlsError.value = String(err);
  } finally {
    rlsBusy.value = false;
  }
}

function sendSql(sql: string) {
  if (!sql.trim()) return;
  emit('send-sql-to-editor', {
    sql,
    profileId: selectedProfileId.value,
    dbName: selectedDbName.value,
  });
  emit('close');
}
</script>

<template>
  <div v-if="visible" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card zpr-card" role="dialog" aria-modal="true" aria-label="计划退化、策略 DSL 与 PG 行级安全工作台">
      <div class="modal-header">
        <div class="zpr-head-left">
          <strong>执行计划护航 · 自定义审计策略 · 行级安全 (RLS)</strong>
          <div class="zpr-tabs">
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': activeTab === 'plan-regression' }"
              @click="activeTab = 'plan-regression'"
            >
              计划退化与 Hint 固化
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': activeTab === 'policy-dsl' }"
              @click="activeTab = 'policy-dsl'"
            >
              策略即代码 (Policy DSL)
            </button>
            <button
              type="button"
              class="btn btn-sm"
              :class="{ 'btn-primary': activeTab === 'pg-rls' }"
              @click="activeTab = 'pg-rls'"
            >
              PG 行级安全 (RLS) 沙盒
            </button>
          </div>
        </div>
        <button type="button" class="icon-btn compact" aria-label="关闭弹窗" @click="emit('close')">
          ×
        </button>
      </div>

      <!-- Shared Connection Scope Bar -->
      <div class="zpr-scope-bar">
        <label class="zpr-inline-field">
          <span>数据源</span>
          <select v-model="selectedProfileId" class="field">
            <option v-for="c in connections" :key="c.id" :value="c.id">
              {{ c.name }} ({{ c.env }})
            </option>
          </select>
        </label>
        <label class="zpr-inline-field">
          <span>目标库</span>
          <select v-if="availableDbs.length > 0" v-model="selectedDbName" class="field">
            <option v-for="d in availableDbs" :key="d.name" :value="d.name">{{ d.name }}</option>
          </select>
          <input v-else v-model="selectedDbName" class="field" placeholder="database" />
        </label>
      </div>

      <div class="zpr-body">
        <!-- Tab 1: Plan Regression & Hint Pinning -->
        <template v-if="activeTab === 'plan-regression'">
          <label class="zpr-label">待评估 SQL 语句</label>
          <textarea v-model="planSql" class="field mono" rows="4" />

          <div class="zpr-row">
            <label class="zpr-inline-field" style="flex: 1">
              <span>固化索引 Hint 名称</span>
              <input v-model="preferredIndex" class="field mono" placeholder="如 idx_orders_tenant_status" />
            </label>
            <button type="button" class="btn btn-sm" :disabled="planBusy" @click="runPlanRegression('save_baseline')">
              保存当前基线
            </button>
            <button type="button" class="btn btn-sm btn-primary" :disabled="planBusy" @click="runPlanRegression('check')">
              检测执行计划退化
            </button>
            <button type="button" class="btn btn-sm" :disabled="planBusy" @click="runPlanRegression('pin_hint')">
              生成固化 Hint SQL
            </button>
            <button type="button" class="btn btn-sm" :disabled="planBusy" @click="runPlanRegression('list')">
              刷新基线库
            </button>
          </div>

          <div v-if="planError" class="zpr-err">{{ planError }}</div>

          <div v-if="planResult" class="zpr-result-box">
            <div class="zpr-metrics">
              <span>退化结论: <strong :class="planResult.regressionType === 'NONE' ? 'ok' : 'bad'">{{ planResult.regressionType }}</strong></span>
              <span>基线代价: <strong class="mono">{{ planResult.baselineCost }}</strong></span>
              <span>最新代价: <strong class="mono">{{ planResult.latestCost }}</strong></span>
              <span>指纹: <code class="mono">{{ planResult.currentFingerprint || '-' }}</code></span>
            </div>
            <div class="zpr-summary">{{ planResult.summary }}</div>

            <div v-if="planResult.pinnedHintSql" class="zpr-code-block">
              <div class="zpr-code-head">
                <span>固化索引 Hint SQL</span>
                <button type="button" class="btn btn-sm btn-primary" @click="sendSql(planResult.pinnedHintSql)">
                  发送到编辑器
                </button>
              </div>
              <pre class="mono">{{ planResult.pinnedHintSql }}</pre>
            </div>

            <table v-if="planResult.baselines.length > 0" class="dg-grid">
              <thead>
                <tr>
                  <th>指纹</th>
                  <th>基线访问</th>
                  <th>最新访问</th>
                  <th>代价变化</th>
                  <th>状态</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="b in planResult.baselines" :key="b.fingerprint">
                  <td class="mono">{{ b.fingerprint.slice(0, 12) }}</td>
                  <td>{{ b.baselineAccessType }}</td>
                  <td>{{ b.latestAccessType }}</td>
                  <td class="mono">{{ b.baselineCost }} → {{ b.latestCost }}</td>
                  <td>
                    <span class="pill" :class="b.regressionType === 'NONE' ? 'pill-dev' : 'pill-prod'">
                      {{ b.regressionType }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- Tab 2: Policy-as-Code Custom SQL Audit DSL -->
        <template v-else-if="activeTab === 'policy-dsl'">
          <div class="zpr-sec-head">
            <span>自定义审计规则集 ({{ dslRules.length }})</span>
            <div class="zpr-row">
              <select v-model="dslDialect" class="field" style="width: auto">
                <option value="mysql">MySQL / TiDB</option>
                <option value="postgres">PostgreSQL</option>
                <option value="oracle">Oracle</option>
                <option value="mssql">SQL Server</option>
              </select>
              <button type="button" class="btn btn-sm" @click="addDslRule">+ 新增规则</button>
            </div>
          </div>

          <div class="zpr-rules-list">
            <div v-for="(r, idx) in dslRules" :key="idx" class="zpr-rule-row">
              <input v-model="r.ruleCode" class="field mono" style="width: 92px" placeholder="编码" />
              <select v-model="r.severity" class="field" style="width: 82px">
                <option value="BLOCK">BLOCK</option>
                <option value="WARN">WARN</option>
                <option value="INFO">INFO</option>
              </select>
              <select v-model="r.dslKind" class="field" style="width: 170px" @change="applyDslSampleConfig(r)">
                <option v-for="opt in DSL_KIND_OPTIONS" :key="opt.value" :value="opt.value">
                  {{ opt.label }}
                </option>
              </select>
              <input v-model="r.title" class="field" style="flex: 1" placeholder="规则说明" />
              <input v-model="r.configJson" class="field mono" style="flex: 1.2" placeholder="配置 JSON" />
              <button type="button" class="btn btn-sm" @click="removeDslRule(idx)">删除</button>
            </div>
          </div>

          <label class="zpr-label">待审计目标 SQL</label>
          <textarea v-model="dslSql" class="field mono" rows="3" />

          <div class="zpr-two-col">
            <div>
              <label class="zpr-label">正向通过样例 (每行 1 条，应通过)</label>
              <textarea v-model="positiveSamplesText" class="field mono" rows="3" />
            </div>
            <div>
              <label class="zpr-label">负向拦截样例 (每行 1 条，应违规)</label>
              <textarea v-model="negativeSamplesText" class="field mono" rows="3" />
            </div>
          </div>

          <div class="zpr-row">
            <label class="zpr-check">
              <input v-model="dslIncludeSarif" type="checkbox" />
              <span>生成 SARIF 2.1.0 报告</span>
            </label>
            <button type="button" class="btn btn-sm btn-primary" :disabled="dslBusy" @click="runPolicyDslEval">
              {{ dslBusy ? '评估中...' : '运行策略校验与测试矩阵' }}
            </button>
            <button
              v-if="dslResult?.sarifJson"
              type="button"
              class="btn btn-sm"
              @click="exportPolicySarif"
            >
              导出 SARIF
            </button>
          </div>

          <div v-if="dslError" class="zpr-err">{{ dslError }}</div>

          <div v-if="dslResult" class="zpr-result-box">
            <div class="zpr-summary">
              <span class="pill" :class="dslResult.passed ? 'pill-dev' : 'pill-prod'">
                {{ dslResult.passed ? '全部通过' : `拦截 / 告警 ${dslResult.violations.length} 项` }}
              </span>
              <span style="margin-left: 8px">{{ dslResult.summary }}</span>
            </div>

            <table v-if="dslResult.violations.length > 0" class="dg-grid">
              <thead>
                <tr>
                  <th>规则</th>
                  <th>级别</th>
                  <th>行号</th>
                  <th>违规说明</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(v, i) in dslResult.violations" :key="i">
                  <td class="mono">{{ v.ruleCode }}</td>
                  <td><span class="pill" :class="v.severity === 'BLOCK' ? 'pill-prod' : 'pill-test'">{{ v.severity }}</span></td>
                  <td class="mono">L{{ v.line }}</td>
                  <td>{{ v.message }}</td>
                </tr>
              </tbody>
            </table>

            <table v-if="dslResult.sandboxResults.length > 0" class="dg-grid">
              <thead>
                <tr>
                  <th>类型</th>
                  <th>断言匹配</th>
                  <th>样例 SQL</th>
                  <th>详情</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(sc, i) in dslResult.sandboxResults" :key="i">
                  <td>{{ sc.kind === 'positive' ? '正向样例' : '负向样例' }}</td>
                  <td>
                    <span class="pill" :class="sc.matched ? 'pill-dev' : 'pill-prod'">
                      {{ sc.matched ? 'PASS' : 'FAIL' }}
                    </span>
                  </td>
                  <td class="mono">{{ sc.sql }}</td>
                  <td>{{ sc.detail }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- Tab 3: PG Row-Level Security Designer & Simulator -->
        <template v-else>
          <div class="zpr-grid-3">
            <label class="zpr-field">
              <span>Schema</span>
              <input v-model="rlsForm.schemaName" class="field mono" />
            </label>
            <label class="zpr-field">
              <span>目标表名</span>
              <input v-model="rlsForm.tableName" class="field mono" />
            </label>
            <label class="zpr-field">
              <span>策略名称 (POLICY)</span>
              <input v-model="rlsForm.policyName" class="field mono" />
            </label>
            <label class="zpr-field">
              <span>命令范围</span>
              <select v-model="rlsForm.commandScope" class="field">
                <option value="ALL">ALL</option>
                <option value="SELECT">SELECT</option>
                <option value="INSERT">INSERT</option>
                <option value="UPDATE">UPDATE</option>
                <option value="DELETE">DELETE</option>
              </select>
            </label>
            <label class="zpr-field" style="grid-column: span 2">
              <span>目标角色 (逗号分隔)</span>
              <input v-model="rlsForm.targetRolesText" class="field mono" placeholder="app_reader, app_writer" />
            </label>
          </div>

          <div class="zpr-two-col">
            <label class="zpr-field">
              <span>USING 读过滤表达式</span>
              <textarea v-model="rlsForm.usingExpr" class="field mono" rows="2" />
            </label>
            <label class="zpr-field">
              <span>WITH CHECK 写校验表达式</span>
              <textarea v-model="rlsForm.withCheckExpr" class="field mono" rows="2" />
            </label>
          </div>

          <div class="zpr-sec-head">
            <label class="zpr-check">
              <input v-model="rlsForm.forceRls" type="checkbox" />
              <span>FORCE ROW LEVEL SECURITY（连表所有者也强制生效）</span>
            </label>
            <button type="button" class="btn btn-sm" @click="addRlsPersona">+ 添加模拟身份</button>
          </div>

          <div class="zpr-rules-list">
            <div v-for="(p, idx) in rlsPersonas" :key="idx" class="zpr-rule-row">
              <input v-model="p.label" class="field" style="flex: 1" placeholder="身份标签" />
              <input v-model="p.roleName" class="field mono" style="width: 120px" placeholder="PG Role" />
              <input v-model="p.tenantId" class="field mono" style="width: 110px" placeholder="tenant_id" />
              <input v-model="p.userId" class="field mono" style="width: 110px" placeholder="user_id" />
              <button type="button" class="btn btn-sm" @click="removeRlsPersona(idx)">移除</button>
            </div>
          </div>

          <div class="zpr-row">
            <button type="button" class="btn btn-sm btn-primary" :disabled="rlsBusy" @click="runPgRlsSimulation">
              {{ rlsBusy ? '沙盒模拟中...' : '在只读回滚事务中模拟 RLS 可见性' }}
            </button>
          </div>

          <div v-if="rlsError" class="zpr-err">{{ rlsError }}</div>

          <div v-if="rlsResult" class="zpr-result-box">
            <div class="zpr-summary">
              <span class="pill" :class="rlsResult.rolledBackCleanly ? 'pill-dev' : 'pill-test'">
                {{ rlsResult.rolledBackCleanly ? '沙盒已干净回滚' : '未回滚警告' }}
              </span>
              <span style="margin-left: 8px">{{ rlsResult.summary }}</span>
            </div>

            <div v-if="rlsResult.generatedDdl" class="zpr-code-block">
              <div class="zpr-code-head">
                <span>生成的 PostgreSQL RLS DDL</span>
                <button type="button" class="btn btn-sm btn-primary" @click="sendSql(rlsResult.generatedDdl)">
                  发送到编辑器
                </button>
              </div>
              <pre class="mono">{{ rlsResult.generatedDdl }}</pre>
            </div>

            <table v-if="rlsResult.outcomes.length > 0" class="dg-grid">
              <thead>
                <tr>
                  <th>身份场景</th>
                  <th>角色 / 租户</th>
                  <th>可见行数</th>
                  <th>说明</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(o, idx) in rlsResult.outcomes" :key="idx">
                  <td><strong>{{ o.label }}</strong></td>
                  <td class="mono">{{ o.roleName }} / {{ o.tenantId || '-' }}</td>
                  <td class="mono">{{ o.visibleRows }}</td>
                  <td>{{ o.note }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.zpr-card {
  width: min(980px, 95vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}

.zpr-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.zpr-tabs,
.zpr-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.zpr-scope-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 6px 0 10px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 10px;
}

.zpr-inline-field {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}

.zpr-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.zpr-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.zpr-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
}

.zpr-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.zpr-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.zpr-sec-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  font-weight: 600;
}

.zpr-rules-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.zpr-rule-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.zpr-check {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  cursor: pointer;
}

.zpr-err {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--prod-bg);
  color: var(--prod);
  font-size: 12px;
}

.zpr-result-box {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-chrome);
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.zpr-metrics {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 12px;
}

.zpr-metrics .ok {
  color: var(--dev);
}

.zpr-metrics .bad {
  color: var(--prod);
}

.zpr-summary {
  font-size: 12px;
  color: var(--text-secondary);
}

.zpr-code-block {
  border: 1px solid var(--border-subtle);
  border-radius: 6px;
  background: var(--bg-editor);
  padding: 8px;
}

.zpr-code-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
  font-size: 11.5px;
  font-weight: 600;
}

.zpr-code-block pre {
  margin: 0;
  font-size: 11.5px;
  white-space: pre-wrap;
  word-break: break-all;
}

.mono {
  font-family: var(--font-mono);
}
</style>
