<template>
  <el-dialog
    :model-value="visible"
    title="常用 DDL 变更向导（自动生成符合 SQL 审核规范的变更脚本）"
    width="780px"
    destroy-on-close
    append-to-body
    @update:model-value="emit('update:visible', $event)"
  >
    <div style="margin-bottom: 12px; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px;">
      <el-radio-group v-model="wizardMode" size="small">
        <el-radio-button value="ADD_COLUMN">新增字段</el-radio-button>
        <el-radio-button value="MODIFY_COLUMN">修改字段</el-radio-button>
        <el-radio-button value="ADD_INDEX">新增索引</el-radio-button>
        <el-radio-button value="CREATE_TABLE">新建标准表</el-radio-button>
        <el-radio-button value="TABLE_COMMENT">修改表注释</el-radio-button>
      </el-radio-group>
      <el-tag size="small" type="info" effect="plain">目标方言：{{ dialectLabel }}</el-tag>
    </div>

    <!-- 1. 新增 / 修改字段 -->
    <el-form v-if="wizardMode === 'ADD_COLUMN' || wizardMode === 'MODIFY_COLUMN'" label-position="top" size="default">
      <el-row :gutter="14">
        <el-col :span="12">
          <el-form-item label="目标表名（小写蛇形）" required>
            <el-input v-model="colForm.tableName" placeholder="例如 order_record" />
          </el-form-item>
        </el-col>
        <el-col :span="12">
          <el-form-item label="字段名（小写蛇形）" required>
            <el-input v-model="colForm.columnName" placeholder="例如 pay_channel" />
          </el-form-item>
        </el-col>
      </el-row>
      <el-row :gutter="14">
        <el-col :span="8">
          <el-form-item label="字段类型" required>
            <el-select v-model="colForm.dataType" filterable allow-create style="width: 100%;">
              <el-option label="VARCHAR(64)" value="VARCHAR(64)" />
              <el-option label="VARCHAR(255)" value="VARCHAR(255)" />
              <el-option label="BIGINT" value="BIGINT" />
              <el-option label="INT" value="INT" />
              <el-option label="TINYINT" value="TINYINT" />
              <el-option label="DECIMAL(18, 2)" value="DECIMAL(18, 2)" />
              <el-option label="DATETIME" value="DATETIME" />
              <el-option label="TEXT" value="TEXT" />
            </el-select>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="是否允许 NULL">
            <el-switch v-model="colForm.notNull" active-text="NOT NULL（推荐）" inactive-text="允许 NULL" />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="默认值（留空则不写 DEFAULT）">
            <el-input v-model="colForm.defaultValue" placeholder="例如 '' 或 0" :disabled="isTextOrBlob(colForm.dataType)" />
          </el-form-item>
        </el-col>
      </el-row>
      <el-row :gutter="14">
        <el-col :span="16">
          <el-form-item label="字段业务注释 (COMMENT)" required>
            <el-input v-model="colForm.comment" placeholder="例如 支付渠道：1-微信 2-支付宝" />
          </el-form-item>
        </el-col>
        <el-col :span="8" v-if="wizardMode === 'ADD_COLUMN' && dialect === 'mysql'">
          <el-form-item label="放置位置（AFTER 某列，可选）">
            <el-input v-model="colForm.afterColumn" placeholder="留空放表末尾" />
          </el-form-item>
        </el-col>
      </el-row>
    </el-form>

    <!-- 2. 新增索引 -->
    <el-form v-else-if="wizardMode === 'ADD_INDEX'" label-position="top">
      <el-row :gutter="14">
        <el-col :span="8">
          <el-form-item label="目标表名" required>
            <el-input v-model="idxForm.tableName" placeholder="例如 order_record" />
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="索引类型">
            <el-radio-group v-model="idxForm.unique">
              <el-radio :value="false">普通索引 (idx_)</el-radio>
              <el-radio :value="true">唯一索引 (uk_)</el-radio>
            </el-radio-group>
          </el-form-item>
        </el-col>
        <el-col :span="8">
          <el-form-item label="索引名（自动补规范前缀）" required>
            <el-input v-model="idxForm.indexName" :placeholder="idxForm.unique ? 'uk_order_no' : 'idx_user_created'" />
          </el-form-item>
        </el-col>
      </el-row>
      <el-row :gutter="14">
        <el-col :span="16">
          <el-form-item label="索引字段（多列用逗号分隔）" required>
            <el-input v-model="idxForm.columns" placeholder="例如 user_id, created_at" />
          </el-form-item>
        </el-col>
        <el-col :span="8" v-if="dialect === 'mysql'">
          <el-form-item label="在线 DDL 选项">
            <el-checkbox v-model="idxForm.inplace">附加 ALGORITHM=INPLACE, LOCK=NONE</el-checkbox>
          </el-form-item>
        </el-col>
      </el-row>
    </el-form>

    <!-- 3. 新建标准业务表 -->
    <div v-else-if="wizardMode === 'CREATE_TABLE'">
      <el-form label-position="top">
        <el-row :gutter="14">
          <el-col :span="10">
            <el-form-item label="新表名（小写蛇形）" required>
              <el-input v-model="tableForm.tableName" placeholder="例如 biz_payment_log" />
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="表业务注释 (COMMENT)" required>
              <el-input v-model="tableForm.tableComment" placeholder="例如 业务支付流水表" />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
        <span style="font-size: 13px; font-weight: 600; color: var(--c-text-2);">
          业务字段列表（已自动内置主键 `id` 及 `created_at` / `updated_at` 审计时间戳）
        </span>
        <el-button size="small" type="primary" plain @click="addTableColumn">+ 添加字段</el-button>
      </div>
      <el-table :data="tableForm.columns" size="small" border style="width: 100%; margin-bottom: 10px;">
        <el-table-column label="字段名" min-width="130">
          <template #default="{ row }">
            <el-input v-model="row.name" size="small" placeholder="col_name" />
          </template>
        </el-table-column>
        <el-table-column label="数据类型" width="145">
          <template #default="{ row }">
            <el-select v-model="row.type" size="small" filterable allow-create style="width: 100%;">
              <el-option label="VARCHAR(64)" value="VARCHAR(64)" />
              <el-option label="VARCHAR(255)" value="VARCHAR(255)" />
              <el-option label="BIGINT" value="BIGINT" />
              <el-option label="INT" value="INT" />
              <el-option label="TINYINT" value="TINYINT" />
              <el-option label="DECIMAL(18, 2)" value="DECIMAL(18, 2)" />
              <el-option label="DATETIME" value="DATETIME" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="默认值" width="105">
          <template #default="{ row }">
            <el-input v-model="row.defaultVal" size="small" placeholder="'' / 0" />
          </template>
        </el-table-column>
        <el-table-column label="字段注释" min-width="150">
          <template #default="{ row }">
            <el-input v-model="row.comment" size="small" placeholder="中文业务注释" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="66" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" size="small" @click="tableForm.columns.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 4. 修改表注释 -->
    <el-form v-else-if="wizardMode === 'TABLE_COMMENT'" label-position="top">
      <el-row :gutter="14">
        <el-col :span="10">
          <el-form-item label="目标表名" required>
            <el-input v-model="commentForm.tableName" placeholder="例如 order_record" />
          </el-form-item>
        </el-col>
        <el-col :span="14">
          <el-form-item label="新表注释" required>
            <el-input v-model="commentForm.comment" placeholder="例如 核心交易订单主表" />
          </el-form-item>
        </el-col>
      </el-row>
    </el-form>

    <!-- 实时预览生成的规范 SQL -->
    <div class="sql-preview-box">
      <div class="preview-title">实时生成的规范 SQL 预览</div>
      <pre class="preview-code">{{ generatedSql }}</pre>
    </div>

    <template #footer>
      <el-button @click="emit('update:visible', false)">取消</el-button>
      <el-button type="primary" plain @click="applySql('append')">追加到编辑器末尾</el-button>
      <el-button type="primary" @click="applySql('replace')">替换编辑器内容</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'

const props = defineProps<{
  visible: boolean
  dbType?: string
}>()

const emit = defineEmits<{
  (e: 'update:visible', v: boolean): void
  (e: 'apply', payload: { sql: string; mode: 'append' | 'replace' }): void
}>()

const wizardMode = ref<'ADD_COLUMN' | 'MODIFY_COLUMN' | 'ADD_INDEX' | 'CREATE_TABLE' | 'TABLE_COMMENT'>('ADD_COLUMN')

const dialect = computed<'mysql' | 'postgres' | 'oracle'>(() => {
  const t = String(props.dbType || 'mysql').toLowerCase()
  if (t.includes('postgres') || t.includes('gauss') || t.includes('kingbase')) return 'postgres'
  if (t.includes('oracle') || t.includes('dameng') || t === 'dm') return 'oracle'
  return 'mysql'
})

const dialectLabel = computed(() => {
  if (dialect.value === 'postgres') return 'PostgreSQL / openGauss / 金仓'
  if (dialect.value === 'oracle') return 'Oracle / 达梦 DM8'
  return 'MySQL / TiDB / OceanBase'
})

const colForm = reactive({
  tableName: 'order_record',
  columnName: 'pay_channel',
  dataType: 'VARCHAR(32)',
  notNull: true,
  defaultValue: "''",
  comment: '支付渠道标识',
  afterColumn: ''
})

const idxForm = reactive({
  tableName: 'order_record',
  unique: false,
  indexName: 'idx_user_created',
  columns: 'user_id, created_at',
  inplace: true
})

const tableForm = reactive({
  tableName: 'biz_demo_record',
  tableComment: '业务记录表',
  columns: [
    { name: 'biz_no', type: 'VARCHAR(64)', defaultVal: "''", comment: '业务单号' },
    { name: 'amount', type: 'DECIMAL(18, 2)', defaultVal: '0.00', comment: '交易金额（元）' },
    { name: 'status', type: 'TINYINT', defaultVal: '0', comment: '状态：0-待处理 1-已完成' }
  ]
})

const commentForm = reactive({
  tableName: 'order_record',
  comment: '核心订单记录表'
})

const addTableColumn = () => {
  tableForm.columns.push({ name: `ext_field_${tableForm.columns.length + 1}`, type: 'VARCHAR(64)', defaultVal: "''", comment: '扩展字段' })
}

const isTextOrBlob = (dt: string) => /TEXT|BLOB|JSON/i.test(dt || '')
const escSqlStr = (s: string) => String(s || '').replace(/'/g, "''")
const quoteIdent = (name: string) => {
  const clean = String(name || '').trim().replace(/[`"]/g, '')
  if (!clean) return 'table_name'
  return dialect.value === 'mysql' ? `\`${clean}\`` : `"${clean}"`
}

const generatedSql = computed(() => {
  if (wizardMode.value === 'ADD_COLUMN' || wizardMode.value === 'MODIFY_COLUMN') {
    const tbl = quoteIdent(colForm.tableName)
    const col = quoteIdent(colForm.columnName)
    const nullClause = colForm.notNull ? ' NOT NULL' : ''
    const defClause = !isTextOrBlob(colForm.dataType) && colForm.defaultValue.trim()
      ? ` DEFAULT ${colForm.defaultValue.trim()}` : ''
    const commentStr = escSqlStr(colForm.comment || '业务字段')

    if (dialect.value === 'mysql') {
      const action = wizardMode.value === 'ADD_COLUMN' ? 'ADD COLUMN' : 'MODIFY COLUMN'
      const afterClause = wizardMode.value === 'ADD_COLUMN' && colForm.afterColumn.trim()
        ? ` AFTER ${quoteIdent(colForm.afterColumn)}` : ''
      return `ALTER TABLE ${tbl}\n  ${action} ${col} ${colForm.dataType}${nullClause}${defClause} COMMENT '${commentStr}'${afterClause};`
    }
    if (dialect.value === 'postgres') {
      if (wizardMode.value === 'ADD_COLUMN') {
        return `ALTER TABLE ${tbl} ADD COLUMN ${col} ${colForm.dataType}${nullClause}${defClause};\nCOMMENT ON COLUMN ${tbl}.${col} IS '${commentStr}';`
      }
      return `ALTER TABLE ${tbl} ALTER COLUMN ${col} TYPE ${colForm.dataType};\nCOMMENT ON COLUMN ${tbl}.${col} IS '${commentStr}';`
    }
    const action = wizardMode.value === 'ADD_COLUMN' ? 'ADD' : 'MODIFY'
    return `ALTER TABLE ${tbl} ${action} (${col} ${colForm.dataType}${defClause}${nullClause});\nCOMMENT ON COLUMN ${tbl}.${col} IS '${commentStr}';`
  }

  if (wizardMode.value === 'ADD_INDEX') {
    const tbl = quoteIdent(idxForm.tableName)
    const prefix = idxForm.unique ? 'uk_' : 'idx_'
    let rawIdx = (idxForm.indexName || 'col').trim().replace(/[`"]/g, '')
    if (!rawIdx.toLowerCase().startsWith(prefix)) {
      rawIdx = prefix + rawIdx.replace(/^(idx_|uk_)/i, '')
    }
    const cols = idxForm.columns
      .split(',')
      .map(c => c.trim())
      .filter(Boolean)
      .map(c => quoteIdent(c))
      .join(', ') || quoteIdent('id')
    if (dialect.value === 'mysql') {
      const kind = idxForm.unique ? 'ADD UNIQUE INDEX' : 'ADD INDEX'
      const algo = idxForm.inplace ? ', ALGORITHM=INPLACE, LOCK=NONE' : ''
      return `ALTER TABLE ${tbl}\n  ${kind} ${quoteIdent(rawIdx)} (${cols})${algo};`
    }
    const uniq = idxForm.unique ? 'UNIQUE ' : ''
    return `CREATE ${uniq}INDEX ${quoteIdent(rawIdx)} ON ${tbl} (${cols});`
  }

  if (wizardMode.value === 'CREATE_TABLE') {
    const tbl = quoteIdent(tableForm.tableName)
    const tblComment = escSqlStr(tableForm.tableComment || '业务表')
    if (dialect.value === 'mysql') {
      const colLines = [
        `  \`id\` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键ID'`
      ]
      for (const c of tableForm.columns) {
        if (!c.name.trim()) continue
        const def = !isTextOrBlob(c.type) && c.defaultVal.trim() ? ` DEFAULT ${c.defaultVal.trim()}` : ''
        colLines.push(`  ${quoteIdent(c.name)} ${c.type} NOT NULL${def} COMMENT '${escSqlStr(c.comment || c.name)}'`)
      }
      colLines.push(`  \`created_at\` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间'`)
      colLines.push(`  \`updated_at\` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间'`)
      colLines.push(`  PRIMARY KEY (\`id\`)`)
      return `CREATE TABLE ${tbl} (\n${colLines.join(',\n')}\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='${tblComment}';`
    }
    const colLines = [`  "id" BIGSERIAL PRIMARY KEY`]
    for (const c of tableForm.columns) {
      if (!c.name.trim()) continue
      const def = c.defaultVal.trim() ? ` DEFAULT ${c.defaultVal.trim()}` : ''
      colLines.push(`  ${quoteIdent(c.name)} ${c.type} NOT NULL${def}`)
    }
    colLines.push(`  "created_at" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP`)
    colLines.push(`  "updated_at" TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP`)
    return `CREATE TABLE ${tbl} (\n${colLines.join(',\n')}\n);\nCOMMENT ON TABLE ${tbl} IS '${tblComment}';`
  }

  const tbl = quoteIdent(commentForm.tableName)
  const cmt = escSqlStr(commentForm.comment || '业务表')
  if (dialect.value === 'mysql') {
    return `ALTER TABLE ${tbl} COMMENT = '${cmt}';`
  }
  return `COMMENT ON TABLE ${tbl} IS '${cmt}';`
})

const applySql = (mode: 'append' | 'replace') => {
  const sql = generatedSql.value.trim()
  if (!sql) {
    ElMessage.warning('请完善表单参数')
    return
  }
  emit('apply', { sql, mode })
  emit('update:visible', false)
}
</script>

<style scoped>
.sql-preview-box {
  margin-top: 12px;
  border: 1px solid var(--c-border);
  border-radius: 6px;
  background: var(--c-muted-bg);
  overflow: hidden;
}
.preview-title {
  padding: 6px 12px;
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
  border-bottom: 1px solid var(--c-border);
}
.preview-code {
  margin: 0;
  padding: 12px;
  font-family: 'JetBrains Mono', ui-monospace, SFMono-Regular, monospace;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--c-text);
  overflow-x: auto;
  white-space: pre-wrap;
}
</style>
