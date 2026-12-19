<template>
  <div class="driver-center" v-loading="loading">
    <!-- 顶部摘要与主操作区 -->
    <section class="driver-hero-card">
      <div class="hero-top">
        <div class="hero-copy">
          <div class="hero-title-row">
            <h3 class="hero-title">数据库驱动热更新中心</h3>
            <span v-if="!overview.canManage && loadedOnce" class="readonly-pill">只读视图</span>
          </div>
          <p class="hero-subtitle">
            在线上传或热替换服务端数据库驱动包，零重启隔离生效并平滑刷新连接池，控制台与桌面客户端均免重装即时受益。
          </p>
        </div>

        <div class="hero-actions">
          <el-button plain :loading="loading" @click="fetchOverview">刷新状态</el-button>
          <template v-if="overview.canManage">
            <el-button plain :loading="reloading" @click="handleReloadDir">
              扫描目录热重载
            </el-button>
            <el-button type="primary" @click="openUploadDialog()">
              上传新驱动 (.jar)
            </el-button>
          </template>
        </div>
      </div>

      <!-- 关键运行时摘要条 -->
      <div class="summary-strip">
        <div class="summary-cell summary-cell--path">
          <span class="summary-label">服务端驱动目录</span>
          <div class="summary-value-row">
            <code class="mono-text path-code" :title="overview.driversDir || ''">
              {{ overview.driversDir || '—' }}
            </code>
            <button
              v-if="overview.driversDir"
              type="button"
              class="copy-inline-btn"
              @click="copyText(overview.driversDir, '驱动目录路径')"
            >
              复制
            </button>
          </div>
        </div>

        <div class="summary-cell">
          <span class="summary-label">热更新引擎状态</span>
          <div class="summary-value-row">
            <span class="state-dot" :class="overview.hotSwapSupported ? 'is-ready' : 'is-off'"></span>
            <span class="summary-value">
              {{ overview.hotSwapSupported ? '热更新就绪' : '暂未启用' }}
            </span>
          </div>
        </div>

        <div class="summary-cell">
          <span class="summary-label">数据库驱动就绪率</span>
          <div class="summary-value-row">
            <span class="summary-value tabular-num">
              <strong>{{ readyEngineCount }}</strong> / {{ engines.length }}
            </span>
            <span v-if="hotLoadedCount > 0" class="mini-chip is-hot">
              外置 {{ hotLoadedCount }}
            </span>
            <span v-if="missingEngineCount > 0" class="mini-chip is-missing">
              待上传 {{ missingEngineCount }}
            </span>
          </div>
        </div>

        <div class="summary-cell">
          <span class="summary-label">上次重载时间</span>
          <div class="summary-value-row">
            <span class="summary-value tabular-num">
              {{ overview.lastReloadAt ? formatDriverTime(overview.lastReloadAt) : '启动时自动加载' }}
            </span>
          </div>
        </div>
      </div>

      <!-- 普通用户只读提示条 -->
      <div v-if="!overview.canManage && loadedOnce" class="readonly-banner">
        当前账号为只读权限，可查看平台已就绪的数据库引擎清单并通过服务端纳管连接直接使用；如需上传或切换驱动包，请联系管理员或 DBA。
      </div>
    </section>

    <!-- 全数据库驱动状态矩阵表 -->
    <section class="driver-section-card">
      <div class="section-header">
        <div class="section-title-group">
          <h4 class="section-title">数据库驱动状态矩阵</h4>
          <span class="section-count tabular-num">{{ filteredEngines.length }} / {{ engines.length }} 项引擎</span>
        </div>

        <div class="section-toolbar">
          <div class="segmented-filter" role="tablist" aria-label="按驱动状态筛选">
            <button
              v-for="tab in statusFilterTabs"
              :key="tab.value"
              type="button"
              class="seg-btn"
              :class="{ 'is-active': statusFilter === tab.value }"
              @click="statusFilter = tab.value"
            >
              <span>{{ tab.label }}</span>
              <span class="seg-count tabular-num">{{ tab.count }}</span>
            </button>
          </div>
          <el-input
            v-model="engineSearch"
            placeholder="搜索引擎、类名或文件名"
            clearable
            size="small"
            class="engine-search-input"
          />
        </div>
      </div>

      <el-table
        :data="filteredEngines"
        style="width: 100%;"
        :row-class-name="getEngineRowClass"
        empty-text="暂无匹配的数据库引擎记录"
      >
        <el-table-column label="数据库引擎" min-width="200">
          <template #default="{ row }">
            <div class="engine-cell">
              <div class="engine-name-row">
                <span class="engine-name">{{ row.displayName || formatDbEngineName(row.dbType) }}</span>
                <code class="engine-key-chip">{{ row.dbType }}</code>
                <span v-if="row.category" class="engine-cat">{{ row.category }}</span>
              </div>
              <div v-if="row.notes" class="engine-notes" :title="row.notes">
                {{ row.notes }}
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="驱动状态" width="136">
          <template #default="{ row }">
            <span class="status-pill" :class="`is-${getDriverStatusMeta(row).tone}`">
              <span class="status-dot"></span>
              <span>{{ getDriverStatusMeta(row).label }}</span>
            </span>
          </template>
        </el-table-column>

        <el-table-column label="当前版本 / 驱动类" min-width="230">
          <template #default="{ row }">
            <div class="version-cell">
              <div class="version-line">
                <span
                  class="version-text tabular-num"
                  :class="{ 'is-muted': !row.driverVersion }"
                >
                  {{ row.driverVersion ? `v${row.driverVersion}` : '未加载版本' }}
                </span>
              </div>
              <div class="driver-class-line" :title="row.driverClassName || ''">
                <code class="mono-muted">{{ row.driverClassName || '—' }}</code>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="驱动文件 / 加载时间" min-width="220">
          <template #default="{ row }">
            <div class="jar-cell">
              <div class="jar-name-line" :title="row.jarFileName || ''">
                <code v-if="row.jarFileName" class="mono-text">{{ row.jarFileName }}</code>
                <span v-else-if="row.status === 'ACTIVE'" class="muted-label">平台内置驱动</span>
                <span v-else class="warn-label">需上传外置 .jar</span>
                <span v-if="row.jarSizeBytes" class="size-hint tabular-num">
                  {{ formatFileSize(row.jarSizeBytes) }}
                </span>
              </div>
              <div class="loaded-at-line tabular-num">
                {{ row.loadedAt ? formatDriverTime(row.loadedAt) : '—' }}
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column
          v-if="overview.canManage"
          label="操作"
          width="245"
          fixed="right"
          align="right"
        >
          <template #default="{ row }">
            <div class="row-actions">
              <el-button
                v-if="row.hotSwappable !== false"
                link
                type="primary"
                size="small"
                @click="openUploadDialog(row.dbType)"
              >
                {{ row.status === 'MISSING' ? '上传驱动' : '热换驱动' }}
              </el-button>
              <span v-else class="non-hot-hint">内置协议</span>

              <el-dropdown
                v-if="row.hotSwappable !== false"
                trigger="click"
                @command="(cmd: string) => handleSwitchCommand(row, cmd)"
              >
                <el-button
                  link
                  size="small"
                  :loading="bindingDbType === row.dbType"
                  class="neutral-link-btn"
                >
                  切换 / 恢复
                </el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item
                      v-for="jar in externalJars"
                      :key="jar.fileName"
                      :command="`jar:${jar.fileName}`"
                      :disabled="row.source === 'EXTERNAL_HOT' && row.jarFileName === jar.fileName"
                    >
                      <div class="dropdown-jar-item">
                        <span class="dropdown-jar-name">{{ jar.fileName }}</span>
                        <span
                          v-if="row.source === 'EXTERNAL_HOT' && row.jarFileName === jar.fileName"
                          class="dropdown-jar-tag"
                        >
                          当前
                        </span>
                      </div>
                    </el-dropdown-item>
                    <el-dropdown-item v-if="externalJars.length === 0" disabled>
                      暂无已上传的外置驱动包
                    </el-dropdown-item>
                    <el-dropdown-item
                      divided
                      command="restore:builtin"
                      :disabled="row.source !== 'EXTERNAL_HOT'"
                    >
                      恢复内置驱动
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>

              <el-button
                link
                size="small"
                class="neutral-link-btn"
                @click="openTestDialog(row)"
              >
                探测驱动
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 已上传外置驱动包管理区 -->
    <section class="driver-section-card">
      <div class="section-header">
        <div class="section-title-group">
          <h4 class="section-title">已上传外置驱动包</h4>
          <span class="section-count tabular-num">{{ externalJars.length }} 个文件</span>
        </div>
        <span class="section-hint">持久化保存在驱动目录，服务重启后自动恢复热加载绑定</span>
      </div>

      <div v-if="externalJars.length === 0" class="jar-empty-state">
        <div class="empty-title">暂无外置驱动包</div>
        <div class="empty-desc">
          当数据库大版本升级或接入商业/国产数据库驱动时，上传对应 `.jar` 驱动包即可零重启热替换。
        </div>
        <el-button
          v-if="overview.canManage"
          plain
          size="small"
          style="margin-top: 12px;"
          @click="openUploadDialog()"
        >
          上传第一个驱动包
        </el-button>
      </div>

      <el-table v-else :data="externalJars" style="width: 100%;">
        <el-table-column label="文件名" min-width="210">
          <template #default="{ row }">
            <code class="mono-text">{{ row.fileName }}</code>
          </template>
        </el-table-column>

        <el-table-column label="大小" width="100">
          <template #default="{ row }">
            <span class="tabular-num muted-text">{{ formatFileSize(row.sizeBytes) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="SHA-256 摘要" width="175">
          <template #default="{ row }">
            <div class="hash-cell">
              <code class="mono-muted" :title="row.sha256 || ''">{{ formatSha256Short(row.sha256) }}</code>
              <button
                v-if="row.sha256"
                type="button"
                class="copy-inline-btn"
                @click="copyText(row.sha256, 'SHA-256 摘要')"
              >
                复制
              </button>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="自动识别驱动类与版本" min-width="250">
          <template #default="{ row }">
            <div v-if="row.detectedDrivers && row.detectedDrivers.length > 0" class="detected-list">
              <div
                v-for="(drv, idx) in row.detectedDrivers"
                :key="`${drv.className}-${idx}`"
                class="detected-item"
              >
                <code class="mono-muted" :title="drv.className">{{ drv.className }}</code>
                <span v-if="drv.version" class="detected-ver tabular-num">v{{ drv.version }}</span>
              </div>
            </div>
            <span v-else class="muted-text">未自动识别</span>
          </template>
        </el-table-column>

        <el-table-column label="绑定数据库类型" min-width="150">
          <template #default="{ row }">
            <div v-if="row.boundDbTypes && row.boundDbTypes.length > 0" class="bound-tags">
              <span v-for="bt in row.boundDbTypes" :key="bt" class="bound-chip">
                {{ formatDbEngineName(bt) }}
              </span>
            </div>
            <span v-else class="muted-text">未绑定</span>
          </template>
        </el-table-column>

        <el-table-column label="上传时间" width="170">
          <template #default="{ row }">
            <span class="tabular-num muted-text">{{ formatDriverTime(row.uploadedAt) }}</span>
          </template>
        </el-table-column>

        <el-table-column v-if="overview.canManage" label="操作" width="90" align="right" fixed="right">
          <template #default="{ row }">
            <el-button
              link
              type="danger"
              size="small"
              :loading="deletingFileName === row.fileName"
              @click="handleDeleteJar(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>

    <!-- 上传新驱动弹窗 -->
    <el-dialog
      v-model="uploadDialogVisible"
      title="上传并热加载数据库驱动"
      width="540px"
      :close-on-click-modal="!uploading"
      destroy-on-close
      @closed="resetUploadDialog"
    >
      <div class="dialog-lead">
        上传官方 `.jar` 驱动包后，服务端将校验完整性并以隔离方式立即生效，同时平滑刷新受影响的连接池，无需重启服务。
      </div>

      <el-form label-position="top" class="driver-dialog-form">
        <el-form-item label="选择驱动文件 (.jar)" required>
          <div
            class="jar-dropzone"
            :class="{ 'is-dragging': isDraggingFile, 'has-file': !!uploadForm.file }"
            @click="triggerFilePicker"
            @dragover.prevent="isDraggingFile = true"
            @dragleave.prevent="isDraggingFile = false"
            @drop.prevent="handleFileDrop"
          >
            <input
              ref="fileInputRef"
              type="file"
              accept=".jar"
              class="sr-file-input"
              @change="handleFileInputChange"
            />
            <template v-if="!uploadForm.file">
              <div class="dropzone-title">将 .jar 驱动包拖到此处，或点击选择文件</div>
              <div class="dropzone-sub">仅支持标准 JDBC 驱动包（.jar），单文件上限 64 MB</div>
            </template>
            <template v-else>
              <div class="selected-file-row">
                <div class="selected-file-meta">
                  <code class="mono-text selected-file-name">{{ uploadForm.file.name }}</code>
                  <span class="selected-file-size tabular-num">{{ formatFileSize(uploadForm.file.size) }}</span>
                </div>
                <button
                  type="button"
                  class="clear-file-btn"
                  @click.stop="clearSelectedFile"
                >
                  更换文件
                </button>
              </div>
            </template>
          </div>
          <div v-if="uploadFileError" class="inline-error-text">{{ uploadFileError }}</div>
        </el-form-item>

        <el-form-item label="目标数据库类型（可选）">
          <el-select
            v-model="uploadForm.dbType"
            clearable
            filterable
            placeholder="默认自动识别（根据驱动元数据）"
            style="width: 100%;"
          >
            <el-option
              v-for="opt in uploadEngineOptions"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="自定义驱动类名（可选）">
          <el-input
            v-model="uploadForm.driverClassName"
            clearable
            placeholder="留空自动扫描驱动包内的驱动实现类，如 com.kingbase8.Driver"
          />
        </el-form-item>

        <div v-if="uploading" class="upload-progress-wrap">
          <el-progress :percentage="uploadPercent" :stroke-width="6" />
          <div class="upload-progress-hint">正在上传并校验驱动包，请稍候…</div>
        </div>
      </el-form>

      <template #footer>
        <el-button :disabled="uploading" @click="uploadDialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="uploading"
          :disabled="!uploadForm.file || !!uploadFileError"
          @click="submitUploadDriver"
        >
          上传并立即热加载
        </el-button>
      </template>
    </el-dialog>

    <!-- 驱动探测与在线连通性测试弹窗 -->
    <el-dialog
      v-model="testDialogVisible"
      :title="`驱动探测与连通性测试 · ${testTargetDisplayName}`"
      width="560px"
      destroy-on-close
      @closed="resetTestDialog"
    >
      <div class="probe-result-card" :class="probeCardClass" v-loading="testingDriver">
        <div class="probe-card-top">
          <div class="probe-status-title">
            <span class="state-dot" :class="probeDotClass"></span>
            <span>{{ probeHeadline }}</span>
          </div>
          <span v-if="testResult" class="latency-pill tabular-num">
            {{ testResult.latencyMs }} ms
          </span>
        </div>

        <div v-if="testResult" class="probe-kv-grid">
          <div class="probe-kv">
            <span class="probe-k">驱动来源</span>
            <span class="probe-v">{{ formatDriverSourceLabel(testResult.source) }}</span>
          </div>
          <div class="probe-kv">
            <span class="probe-k">驱动版本</span>
            <span class="probe-v tabular-num">{{ testResult.driverVersion ? `v${testResult.driverVersion}` : '—' }}</span>
          </div>
          <div class="probe-kv probe-kv--full">
            <span class="probe-k">驱动类名</span>
            <code class="probe-v mono-text">{{ testResult.driverClassName || '—' }}</code>
          </div>
          <div v-if="testResult.databaseProductName" class="probe-kv probe-kv--full">
            <span class="probe-k">目标数据库</span>
            <span class="probe-v">
              {{ testResult.databaseProductName }}
              <template v-if="testResult.databaseProductVersion">
                ({{ testResult.databaseProductVersion }})
              </template>
            </span>
          </div>
          <div v-if="testResult.message" class="probe-kv probe-kv--full">
            <span class="probe-k">探测结果</span>
            <span class="probe-v" :class="{ 'is-error-text': !testResult.success }">
              {{ testResult.message }}
            </span>
          </div>
        </div>
      </div>

      <div class="live-test-box">
        <div class="live-test-header">
          <span class="live-test-title">在线实库连通性校验（可选）</span>
          <span class="live-test-sub">填入目标连接地址与账号，即时验证当前驱动的真实握手与协议兼容性</span>
        </div>

        <el-form label-position="top" size="small">
          <el-form-item label="目标连接地址 (JDBC URL)">
            <el-input
              v-model="testForm.jdbcUrl"
              clearable
              :placeholder="getSampleJdbcUrl(testForm.dbType)"
            />
          </el-form-item>
          <el-row :gutter="12">
            <el-col :span="12">
              <el-form-item label="用户名">
                <el-input v-model="testForm.username" clearable placeholder="数据库账号" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="密码">
                <el-input
                  v-model="testForm.password"
                  type="password"
                  show-password
                  autocomplete="new-password"
                  placeholder="数据库密码（仅本次测试使用，不落库）"
                />
              </el-form-item>
            </el-col>
          </el-row>
        </el-form>
      </div>

      <template #footer>
        <el-button @click="testDialogVisible = false">关闭</el-button>
        <el-button plain :loading="testingDriver" @click="runDriverProbe(false)">
          仅重新探测驱动
        </el-button>
        <el-button
          type="primary"
          :loading="testingDriver"
          :disabled="!testForm.jdbcUrl.trim()"
          @click="runDriverProbe(true)"
        >
          测试实库连通性
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  DB_ENGINE_OPTIONS,
  bindDriver,
  countReloadedJars,
  deleteDriverJar,
  formatDbEngineName,
  formatDriverSourceLabel,
  formatDriverTime,
  formatFileSize,
  formatSha256Short,
  getDriverStatusMeta,
  getDriversOverview,
  getSampleJdbcUrl,
  reloadDrivers,
  testDriver,
  uploadDriverJar,
  validateDriverJarFile
} from '../api/driver'
import type {
  DriverEngineItem,
  DriverOverviewDTO,
  DriverTestResultDTO,
  ExternalJarItem
} from '../api/driver'

const props = defineProps<{
  focusDbType?: string
}>()

const loading = ref(false)
const loadedOnce = ref(false)
const reloading = ref(false)
const bindingDbType = ref<string | null>(null)
const deletingFileName = ref<string | null>(null)

const overview = ref<DriverOverviewDTO>({
  driversDir: '',
  hotSwapSupported: true,
  canManage: false,
  lastReloadAt: null,
  engines: [],
  externalJars: []
})

const engines = computed(() => overview.value.engines || [])
const externalJars = computed(() => overview.value.externalJars || [])

const readyEngineCount = computed(
  () => engines.value.filter((item) => String(item.status || '').toUpperCase() === 'ACTIVE').length
)
const hotLoadedCount = computed(
  () =>
    engines.value.filter(
      (item) =>
        String(item.status || '').toUpperCase() === 'ACTIVE' &&
        String(item.source || '').toUpperCase() === 'EXTERNAL_HOT'
    ).length
)
const builtinReadyCount = computed(
  () =>
    engines.value.filter(
      (item) =>
        String(item.status || '').toUpperCase() === 'ACTIVE' &&
        String(item.source || '').toUpperCase() !== 'EXTERNAL_HOT'
    ).length
)
const missingEngineCount = computed(
  () => engines.value.filter((item) => String(item.status || '').toUpperCase() !== 'ACTIVE').length
)

type StatusFilterKey = 'ALL' | 'HOT' | 'BUILTIN' | 'MISSING'
const statusFilter = ref<StatusFilterKey>('ALL')
const engineSearch = ref('')

const statusFilterTabs = computed(() => [
  { value: 'ALL' as const, label: '全部', count: engines.value.length },
  { value: 'HOT' as const, label: '热加载外置', count: hotLoadedCount.value },
  { value: 'BUILTIN' as const, label: '内置就绪', count: builtinReadyCount.value },
  { value: 'MISSING' as const, label: '待上传', count: missingEngineCount.value }
])

const filteredEngines = computed(() => {
  const q = engineSearch.value.trim().toLowerCase()
  return engines.value.filter((item) => {
    const meta = getDriverStatusMeta(item)
    if (statusFilter.value === 'HOT' && meta.tone !== 'hot') return false
    if (statusFilter.value === 'BUILTIN' && meta.tone !== 'builtin') return false
    if (statusFilter.value === 'MISSING' && meta.tone !== 'missing') return false
    if (!q) return true
    return (
      (item.displayName || '').toLowerCase().includes(q) ||
      (item.dbType || '').toLowerCase().includes(q) ||
      (item.category || '').toLowerCase().includes(q) ||
      (item.driverClassName || '').toLowerCase().includes(q) ||
      (item.jarFileName || '').toLowerCase().includes(q)
    )
  })
})

const uploadEngineOptions = computed(() => {
  const hotEngines = engines.value.filter((item) => item.hotSwappable !== false)
  if (hotEngines.length > 0) {
    return hotEngines.map((item) => ({
      value: item.dbType,
      label: `${item.displayName || formatDbEngineName(item.dbType)} (${item.dbType})`
    }))
  }
  return DB_ENGINE_OPTIONS.filter((item) => item.hotSwappable).map((item) => ({
    value: item.value,
    label: item.label
  }))
})

const getEngineRowClass = ({ row }: { row: DriverEngineItem }) => {
  const focus = (props.focusDbType || '').trim().toLowerCase()
  if (focus && (row.dbType || '').toLowerCase() === focus) {
    return 'is-focused-engine-row'
  }
  return ''
}

const fetchOverview = async () => {
  loading.value = true
  try {
    const data = await getDriversOverview()
    if (data) {
      overview.value = {
        driversDir: data.driversDir || '',
        hotSwapSupported: data.hotSwapSupported !== false,
        canManage: Boolean(data.canManage),
        lastReloadAt: data.lastReloadAt || null,
        engines: Array.isArray(data.engines) ? data.engines : [],
        externalJars: Array.isArray(data.externalJars) ? data.externalJars : []
      }
    }
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '获取驱动状态失败')
    }
  } finally {
    loading.value = false
    loadedOnce.value = true
  }
}

const handleReloadDir = async () => {
  reloading.value = true
  try {
    const res = await reloadDrivers()
    if (res?.overview) {
      overview.value = res.overview
    } else {
      await fetchOverview()
    }
    const jarCount = countReloadedJars(res?.reloadedJars)
    const evicted = res?.evictedPools ?? 0
    ElMessage.success(
      `驱动目录热重载完成：已加载 ${jarCount} 个外置驱动包，已平滑刷新 ${evicted} 个连接池`
    )
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '热重载驱动目录失败')
    }
  } finally {
    reloading.value = false
  }
}

const handleSwitchCommand = async (row: DriverEngineItem, command: string) => {
  const targetName = row.displayName || formatDbEngineName(row.dbType)
  bindingDbType.value = row.dbType
  try {
    if (command === 'restore:builtin') {
      const next = await bindDriver({ dbType: row.dbType, jarFileName: '' })
      if (next) overview.value = next
      ElMessage.success(`已将 ${targetName} 恢复为内置驱动，相关连接池已平滑刷新`)
    } else if (command.startsWith('jar:')) {
      const jarFileName = command.slice(4)
      const next = await bindDriver({ dbType: row.dbType, jarFileName })
      if (next) overview.value = next
      ElMessage.success(`已将 ${targetName} 切换至外置驱动 ${jarFileName}，连接池已立即刷新生效`)
    }
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '切换驱动失败')
    }
  } finally {
    bindingDbType.value = null
  }
}

const handleDeleteJar = async (jar: ExternalJarItem) => {
  const boundText =
    jar.boundDbTypes && jar.boundDbTypes.length > 0
      ? `该驱动包当前正绑定至【${jar.boundDbTypes.map((bt) => formatDbEngineName(bt)).join('、')}】，删除后这些引擎将自动回退至内置驱动或待上传状态并刷新连接池。`
      : '删除后不可恢复，如需使用需重新上传。'

  try {
    await ElMessageBox.confirm(`确认删除外置驱动包「${jar.fileName}」吗？${boundText}`, '删除外置驱动包', {
      type: 'warning',
      confirmButtonText: '确认删除',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }

  deletingFileName.value = jar.fileName
  try {
    const next = await deleteDriverJar(jar.fileName)
    if (next) {
      overview.value = next
    } else {
      await fetchOverview()
    }
    ElMessage.success(`外置驱动包 ${jar.fileName} 已删除，相关连接池已刷新`)
  } catch (err: any) {
    if (!err?.__toastShown) {
      ElMessage.error(err?.message || '删除驱动包失败')
    }
  } finally {
    deletingFileName.value = null
  }
}

// ==================== 上传驱动弹窗 ====================
const uploadDialogVisible = ref(false)
const uploading = ref(false)
const uploadPercent = ref(0)
const isDraggingFile = ref(false)
const uploadFileError = ref('')
const fileInputRef = ref<HTMLInputElement | null>(null)

const uploadForm = reactive<{
  file: File | null
  dbType: string
  driverClassName: string
}>({
  file: null,
  dbType: '',
  driverClassName: ''
})

const openUploadDialog = (presetDbType?: string) => {
  uploadForm.file = null
  uploadForm.dbType = presetDbType || ''
  uploadForm.driverClassName = ''
  uploadFileError.value = ''
  uploadPercent.value = 0
  uploadDialogVisible.value = true
}

const resetUploadDialog = () => {
  uploadForm.file = null
  uploadForm.dbType = ''
  uploadForm.driverClassName = ''
  uploadFileError.value = ''
  uploadPercent.value = 0
  isDraggingFile.value = false
  if (fileInputRef.value) {
    fileInputRef.value.value = ''
  }
}

const triggerFilePicker = () => {
  if (uploading.value) return
  fileInputRef.value?.click()
}

const applySelectedFile = (file: File | null) => {
  if (!file) return
  const err = validateDriverJarFile(file)
  if (err) {
    uploadForm.file = null
    uploadFileError.value = err
    return
  }
  uploadForm.file = file
  uploadFileError.value = ''
}

const handleFileInputChange = (event: Event) => {
  const input = event.target as HTMLInputElement
  const picked = input.files && input.files[0] ? input.files[0] : null
  applySelectedFile(picked)
}

const handleFileDrop = (event: DragEvent) => {
  isDraggingFile.value = false
  if (uploading.value) return
  const picked = event.dataTransfer?.files?.[0] || null
  applySelectedFile(picked)
}

const clearSelectedFile = () => {
  uploadForm.file = null
  uploadFileError.value = ''
  if (fileInputRef.value) {
    fileInputRef.value.value = ''
  }
  fileInputRef.value?.click()
}

const submitUploadDriver = async () => {
  const err = validateDriverJarFile(uploadForm.file)
  if (err || !uploadForm.file) {
    uploadFileError.value = err || '请选择 .jar 文件'
    return
  }
  uploading.value = true
  uploadPercent.value = 0
  try {
    const res = await uploadDriverJar({
      file: uploadForm.file,
      dbType: uploadForm.dbType || undefined,
      driverClassName: uploadForm.driverClassName.trim() || undefined,
      onUploadProgress: (pct) => {
        uploadPercent.value = pct
      }
    })
    if (res?.overview) {
      overview.value = res.overview
    } else {
      await fetchOverview()
    }
    const evicted = res?.evictedPools ?? 0
    uploadDialogVisible.value = false
    ElMessage.success(
      `驱动已热加载生效，已平滑刷新 ${evicted} 个连接池，所有客户端免重装即时生效`
    )
  } catch (e: any) {
    if (!e?.__toastShown) {
      ElMessage.error(e?.message || '上传并热加载驱动失败')
    }
  } finally {
    uploading.value = false
  }
}

// ==================== 驱动探测与在线连通性测试 ====================
const testDialogVisible = ref(false)
const testingDriver = ref(false)
const testResult = ref<DriverTestResultDTO | null>(null)
const testTargetDisplayName = ref('')
const testForm = reactive({
  dbType: 'mysql',
  jdbcUrl: '',
  username: '',
  password: ''
})

const probeCardClass = computed(() => {
  if (!testResult.value) return 'is-idle'
  return testResult.value.success ? 'is-success' : 'is-error'
})

const probeDotClass = computed(() => {
  if (!testResult.value) return 'is-off'
  return testResult.value.success ? 'is-ready' : 'is-fail'
})

const probeHeadline = computed(() => {
  if (testingDriver.value && !testResult.value) return '正在探测驱动状态…'
  if (!testResult.value) return '等待探测'
  if (testResult.value.success) {
    return testResult.value.databaseProductName
      ? '驱动加载正常，目标数据库连通成功'
      : '驱动加载就绪，响应正常'
  }
  return '驱动探测或连接校验未通过'
})

const openTestDialog = (row: DriverEngineItem) => {
  testForm.dbType = row.dbType
  testForm.jdbcUrl = ''
  testForm.username = ''
  testForm.password = ''
  testTargetDisplayName.value = row.displayName || formatDbEngineName(row.dbType)
  testResult.value = null
  testDialogVisible.value = true
  void runDriverProbe(false)
}

const resetTestDialog = () => {
  testForm.jdbcUrl = ''
  testForm.username = ''
  testForm.password = ''
  testResult.value = null
  testingDriver.value = false
}

const runDriverProbe = async (withLiveUrl: boolean) => {
  if (withLiveUrl && !testForm.jdbcUrl.trim()) {
    ElMessage.warning('请先填写目标数据库连接地址')
    return
  }
  testingDriver.value = true
  try {
    const res = await testDriver(
      withLiveUrl
        ? {
            dbType: testForm.dbType,
            jdbcUrl: testForm.jdbcUrl.trim(),
            username: testForm.username.trim() || undefined,
            password: testForm.password || undefined
          }
        : {
            dbType: testForm.dbType
          }
    )
    testResult.value = res
    if (withLiveUrl) {
      if (res.success) {
        ElMessage.success(`连通性测试通过（${res.latencyMs} ms）`)
      } else {
        ElMessage.error(res.message || '实库连通性测试失败')
      }
    }
  } catch (err: any) {
    testResult.value = {
      success: false,
      dbType: testForm.dbType,
      driverClassName: null,
      driverVersion: null,
      source: null,
      databaseProductName: null,
      databaseProductVersion: null,
      latencyMs: 0,
      message: err?.message || '驱动探测请求失败'
    }
  } finally {
    testingDriver.value = false
  }
}

const copyText = async (text: string, label: string) => {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`已复制${label}`)
  } catch {
    ElMessage.warning('当前浏览器不支持自动复制，请手动选择复制')
  }
}

onMounted(() => {
  void fetchOverview()
})
</script>

<style scoped>
.driver-center {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.driver-hero-card,
.driver-section-card {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-lg);
  padding: 20px 24px;
}

.hero-top {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 20px;
  flex-wrap: wrap;
}

.hero-copy {
  flex: 1;
  min-width: 260px;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.hero-title {
  margin: 0;
  font-size: 16px;
  font-weight: 650;
  color: var(--c-text);
  letter-spacing: -0.015em;
}

.hero-subtitle {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--c-text-3);
  line-height: 1.55;
}

.readonly-pill {
  font-size: 11px;
  font-weight: 500;
  color: var(--c-text-3);
  background: var(--c-subtle);
  padding: 2px 8px;
  border-radius: 999px;
}

.hero-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.summary-strip {
  display: grid;
  grid-template-columns: minmax(220px, 1.45fr) repeat(3, minmax(150px, 1fr));
  gap: 16px;
  margin-top: 18px;
  padding: 14px 16px;
  background: var(--c-muted-bg);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
}

.summary-cell {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.summary-label {
  font-size: 12px;
  color: var(--c-text-3);
}

.summary-value-row {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex-wrap: wrap;
}

.summary-value {
  font-size: 13.5px;
  font-weight: 500;
  color: var(--c-text);
}

.path-code {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}

.state-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}

.state-dot.is-ready {
  background: var(--c-success);
}

.state-dot.is-off {
  background: var(--c-text-4);
}

.state-dot.is-fail {
  background: var(--c-danger);
}

.mini-chip {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 7px;
  border-radius: 999px;
}

.mini-chip.is-hot {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.mini-chip.is-missing {
  background: var(--c-warning-soft);
  color: var(--c-warning);
}

.readonly-banner {
  margin-top: 14px;
  padding: 10px 14px;
  font-size: 12.5px;
  color: var(--c-text-2);
  background: var(--c-subtle);
  border-radius: var(--radius-sm);
  line-height: 1.5;
}

/* ==================== 区块头与筛选器 ==================== */
.section-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}

.section-title-group {
  display: flex;
  align-items: baseline;
  gap: 10px;
}

.section-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: var(--c-text);
}

.section-count {
  font-size: 12px;
  color: var(--c-text-3);
}

.section-hint {
  font-size: 12px;
  color: var(--c-text-3);
}

.section-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.segmented-filter {
  display: inline-flex;
  align-items: center;
  padding: 2px;
  background: var(--c-subtle);
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-border);
}

.seg-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: none;
  background: transparent;
  color: var(--c-text-3);
  font-size: 12px;
  font-weight: 500;
  padding: 4px 10px;
  border-radius: 4px;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.seg-btn:hover {
  color: var(--c-text);
}

.seg-btn.is-active {
  background: var(--c-surface);
  color: var(--c-text);
  box-shadow: var(--shadow-sm);
}

.seg-count {
  font-size: 11px;
  color: var(--c-text-4);
}

.seg-btn.is-active .seg-count {
  color: var(--c-text-3);
}

.engine-search-input {
  width: 210px;
}

/* ==================== 表格单元格细节 ==================== */
.engine-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.engine-name-row {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.engine-name {
  font-weight: 600;
  color: var(--c-text);
  font-size: 13.5px;
}

.engine-key-chip {
  font-size: 11px;
  color: var(--c-text-3);
  background: var(--c-subtle);
  padding: 1px 6px;
  border-radius: 4px;
}

.engine-cat {
  font-size: 11.5px;
  color: var(--c-text-4);
}

.engine-notes {
  font-size: 11.5px;
  color: var(--c-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 320px;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.status-pill.is-hot {
  background: var(--c-accent-soft);
  color: var(--c-accent);
}

.status-pill.is-hot .status-dot {
  background: var(--c-accent);
}

.status-pill.is-builtin {
  background: var(--c-success-soft);
  color: var(--c-success-strong);
}

.status-pill.is-builtin .status-dot {
  background: var(--c-success);
}

.status-pill.is-missing {
  background: var(--c-warning-soft);
  color: var(--c-warning-strong);
}

.status-pill.is-missing .status-dot {
  background: var(--c-warning);
}

.version-cell,
.jar-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.version-text {
  font-size: 13px;
  font-weight: 600;
  color: var(--c-text);
}

.version-text.is-muted {
  font-weight: 400;
  color: var(--c-text-4);
}

.driver-class-line,
.jar-name-line {
  display: flex;
  align-items: center;
  gap: 6px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mono-text {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
  color: var(--c-text);
}

.mono-muted {
  font-family: var(--fwpt-font-mono);
  font-size: 11.5px;
  color: var(--c-text-3);
}

.muted-label,
.muted-text {
  font-size: 12.5px;
  color: var(--c-text-3);
}

.warn-label {
  font-size: 12.5px;
  color: var(--c-warning);
  font-weight: 500;
}

.size-hint {
  font-size: 11.5px;
  color: var(--c-text-4);
}

.loaded-at-line {
  font-size: 11.5px;
  color: var(--c-text-4);
}

.row-actions {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
}

.neutral-link-btn {
  color: var(--c-text-2);
}

.neutral-link-btn:hover {
  color: var(--c-accent);
}

.non-hot-hint {
  font-size: 12px;
  color: var(--c-text-4);
}

.dropdown-jar-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-width: 190px;
}

.dropdown-jar-name {
  font-family: var(--fwpt-font-mono);
  font-size: 12px;
}

.dropdown-jar-tag {
  font-size: 11px;
  color: var(--c-accent);
  background: var(--c-accent-soft);
  padding: 1px 6px;
  border-radius: 999px;
}

/* ==================== 外置驱动包区域 ==================== */
.jar-empty-state {
  padding: 28px 16px;
  text-align: center;
  background: var(--c-muted-bg);
  border: 1px dashed var(--c-border-strong);
  border-radius: var(--radius-md);
}

.empty-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--c-text-2);
}

.empty-desc {
  margin-top: 6px;
  font-size: 12.5px;
  color: var(--c-text-3);
}

.hash-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}

.copy-inline-btn {
  border: none;
  background: transparent;
  color: var(--c-accent);
  font-size: 11.5px;
  cursor: pointer;
  padding: 1px 4px;
  border-radius: 4px;
}

.copy-inline-btn:hover {
  background: var(--c-accent-soft);
}

.detected-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.detected-item {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.detected-ver {
  font-size: 11px;
  color: var(--c-text-2);
  background: var(--c-subtle);
  padding: 1px 6px;
  border-radius: 4px;
}

.bound-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.bound-chip {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--c-accent);
  background: var(--c-accent-soft);
  padding: 2px 8px;
  border-radius: 999px;
}

.tabular-num {
  font-variant-numeric: tabular-nums;
}

/* ==================== 上传弹窗 ==================== */
.dialog-lead {
  font-size: 13px;
  color: var(--c-text-3);
  line-height: 1.55;
  margin-bottom: 16px;
}

.jar-dropzone {
  width: 100%;
  padding: 24px 18px;
  border: 1.5px dashed var(--c-border-strong);
  border-radius: var(--radius-md);
  background: var(--c-muted-bg);
  text-align: center;
  cursor: pointer;
  transition: border-color 0.16s ease, background-color 0.16s ease;
}

.jar-dropzone:hover,
.jar-dropzone.is-dragging {
  border-color: var(--c-accent);
  background: var(--c-accent-soft);
}

.jar-dropzone.has-file {
  border-style: solid;
  border-color: var(--c-accent-border);
  background: var(--c-surface);
  padding: 14px 16px;
  text-align: left;
}

.sr-file-input {
  display: none;
}

.dropzone-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--c-text);
}

.dropzone-sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--c-text-3);
}

.selected-file-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.selected-file-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.selected-file-name {
  font-weight: 600;
  word-break: break-all;
}

.selected-file-size {
  font-size: 12px;
  color: var(--c-text-3);
}

.clear-file-btn {
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  color: var(--c-text-2);
  font-size: 12px;
  padding: 5px 10px;
  border-radius: var(--radius-sm);
  cursor: pointer;
  flex-shrink: 0;
}

.clear-file-btn:hover {
  border-color: var(--c-border-strong);
  color: var(--c-text);
}

.inline-error-text {
  margin-top: 6px;
  font-size: 12px;
  color: var(--c-danger);
}

.upload-progress-wrap {
  margin-top: 8px;
}

.upload-progress-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--c-text-3);
}

/* ==================== 探测与在线测试弹窗 ==================== */
.probe-result-card {
  padding: 14px 16px;
  border-radius: var(--radius-md);
  border: 1px solid var(--c-border);
  background: var(--c-muted-bg);
  margin-bottom: 16px;
}

.probe-result-card.is-success {
  background: var(--c-success-soft);
  border-color: var(--c-success-border);
}

.probe-result-card.is-error {
  background: var(--c-danger-soft);
  border-color: var(--c-danger-border);
}

.probe-card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.probe-status-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--c-text);
}

.latency-pill {
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-2);
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  padding: 2px 8px;
  border-radius: 999px;
}

.probe-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 14px;
}

.probe-kv {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.probe-kv--full {
  grid-column: 1 / -1;
}

.probe-k {
  font-size: 11.5px;
  color: var(--c-text-3);
}

.probe-v {
  font-size: 12.5px;
  color: var(--c-text);
  word-break: break-word;
}

.probe-v.is-error-text {
  color: var(--c-danger);
}

.live-test-box {
  padding: 14px 16px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-md);
  background: var(--c-surface);
}

.live-test-header {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-bottom: 12px;
}

.live-test-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--c-text);
}

.live-test-sub {
  font-size: 12px;
  color: var(--c-text-3);
}

:deep(.is-focused-engine-row td) {
  background: var(--c-accent-soft) !important;
}

@media (max-width: 900px) {
  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 600px) {
  .summary-strip {
    grid-template-columns: 1fr;
  }
  .driver-hero-card,
  .driver-section-card {
    padding: 16px;
  }
}
</style>
