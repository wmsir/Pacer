<template>
  <div class="settings-container page-container">
    <div class="settings-header">
      <h2 class="page-title">系统设置与驱动热更新</h2>
      <div class="page-subtitle">定制控制台主题色、安全水印与企业配置，并在线热更新各数据库引擎驱动程序</div>
    </div>

    <el-tabs v-model="activeSettingsTab" class="settings-top-tabs" @tab-change="handleSettingsTabChange">
      <el-tab-pane v-if="canAccessGeneralSettings" label="外观与系统配置" name="general">
        <div class="settings-grid">
      <!-- 1. 基础主题与色彩配置 -->
      <el-card shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title">
            <el-icon><Brush /></el-icon>
            <span>基础外观与色彩 (Theme & Colors)</span>
          </div>
        </template>

        <el-form label-position="left" label-width="140px">
          <el-form-item label="主色调">
            <div class="color-picker-row">
              <el-color-picker v-model="primaryColor" @change="handleColorChange" />
              <div class="color-presets">
                <span
                  v-for="color in themePresets"
                  :key="color.value"
                  class="color-pill"
                  :style="{ backgroundColor: color.value }"
                  :title="color.label"
                  @click="selectPresetColor(color.value)"
                >
                  <span v-if="primaryColor.toLowerCase() === color.value.toLowerCase()" class="check-mark">✓</span>
                </span>
              </div>
            </div>
          </el-form-item>

          <el-form-item label="暗黑深色模式">
            <div class="switch-row">
              <el-switch v-model="isDark" @change="toggleDark" active-text="开启暗黑模式" inactive-text="标准明亮" />
            </div>
          </el-form-item>
        </el-form>
      </el-card>

      <!-- 2. 背景实名防泄密水印设置 (核心优化需求) -->
      <el-card shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title">
            <el-icon><Stamp /></el-icon>
            <span>背景安全水印配置 (Security Watermark Settings)</span>
            <el-tag size="small" type="success" effect="plain" style="margin-left: 8px;">即时全局生效</el-tag>
          </div>
        </template>

        <el-form label-position="left" label-width="140px">
          <el-form-item label="背景水印总开关">
            <el-switch
              v-model="watermarkEnabled"
              active-text="启用全站背景水印"
              inactive-text="关闭水印显示"
              @change="handleWatermarkChange"
            />
          </el-form-item>

          <el-form-item label="水印显隐程度 (透明度)" :disabled="!watermarkEnabled">
            <div class="slider-wrapper">
              <el-slider
                v-model="watermarkOpacityPercent"
                :min="0"
                :max="50"
                :step="1"
                :format-tooltip="(val: number) => `${val}% (${getOpacityLabel(val)})`"
                @input="handleOpacitySlider"
                @change="handleWatermarkChange"
              />
              <span class="opacity-value-tag">{{ watermarkOpacityPercent }}%</span>
            </div>

            <!-- 快捷档位预设 -->
            <div class="opacity-presets">
              <span class="preset-title">快捷档位：</span>
              <el-button
                v-for="p in opacityPresets"
                :key="p.value"
                size="small"
                plain
                :type="watermarkOpacityPercent === p.value ? 'primary' : 'info'"
                @click="setOpacityPreset(p.value)"
              >
                {{ p.label }} ({{ p.value }}%)
              </el-button>
            </div>
          </el-form-item>

          <el-form-item label="自定义水印后缀说明">
            <el-input
              v-model="watermarkCustomText"
              placeholder="可补充单位/部门/环境标记，如：内部机密 · 严禁外传"
              clearable
              style="max-width: 360px;"
              @change="handleWatermarkChange"
            />
          </el-form-item>

          <!-- 实时效果预览卡片 -->
          <el-form-item label="水印效果实时预览">
            <div class="preview-stage-box" :style="{ backgroundColor: isDark ? '#1e293b' : '#f8fafc' }">
              <div
                v-if="watermarkEnabled && watermarkOpacityPercent > 0"
                class="mock-watermark-overlay"
                :style="previewWatermarkStyle"
              ></div>
              <div class="stage-content">
                <div class="stage-card">
                  <div class="stage-title">{{ brandingState.productName }} 数据库智能治理平台</div>
                  <div class="stage-desc">
                    这是一张示例界面卡片。调节上方【水印显隐程度】滑块，可以实时观察文字清晰度与背景干扰程度，找到最适合您屏幕的平衡点！
                  </div>
                  <div class="stage-footer">
                    <el-tag size="small" type="primary">当前状态: {{ watermarkEnabled ? `显隐度 ${watermarkOpacityPercent}% (${getOpacityLabel(watermarkOpacityPercent)})` : '已隐藏' }}</el-tag>
                  </div>
                </div>
              </div>
            </div>
          </el-form-item>
        </el-form>
      </el-card>
      <!-- 3. 平台品牌白标与注册开关配置（仅管理员可见，B15 / U2 / U3） -->
      <el-card v-if="userStore.isAdmin" shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title">
            <el-icon><Setting /></el-icon>
            <span>企业品牌白标与注册策略配置</span>
            <el-tag size="small" type="primary" effect="plain" style="margin-left: 8px;">管理员专属</el-tag>
          </div>
        </template>
        <el-form :model="brandForm" label-position="left" label-width="150px">
          <el-form-item label="产品展示名称">
            <el-input v-model="brandForm.productName" placeholder="例如：稳骥 Pacer" style="max-width: 380px;" />
          </el-form-item>
          <el-form-item label="企业 / 组织名称">
            <el-input v-model="brandForm.companyName" placeholder="例如：XX 科技有限公司数据库团队" style="max-width: 380px;" />
          </el-form-item>
          <el-form-item label="产品官网 / 门户链接">
            <el-input v-model="brandForm.website" placeholder="选填，例如：https://db.company.com" style="max-width: 380px;" />
          </el-form-item>
          <el-form-item label="客服 / 运维支持邮箱">
            <el-input v-model="brandForm.supportEmail" placeholder="选填，例如：dba@company.com" style="max-width: 380px;" />
          </el-form-item>
          <el-form-item label="控制台访问基址">
            <el-input v-model="brandForm.frontendBaseUrl" placeholder="用于通知消息里的工单详情跳转链接，例如：https://pacer.company.com" style="max-width: 440px;" />
          </el-form-item>
          <el-form-item label="开放员工自助注册">
            <el-switch
              v-model="brandForm.allowSelfRegister"
              active-text="允许自助注册"
              inactive-text="仅管理员创建账号（推荐）"
            />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="savingBrand" @click="saveBrandConfig">保存品牌与注册配置</el-button>
          </el-form-item>
        </el-form>
      </el-card>

      <!-- 3.5 非生产环境（DEV / SIT / UAT / TEST）免审留痕与一键提单策略配置 -->
      <el-card v-if="canEditNonProdPolicy" shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title">
            <el-icon><Setting /></el-icon>
            <span>非生产环境（DEV / SIT / UAT / TEST）免审留痕策略</span>
            <el-tag size="small" type="success" effect="plain" style="margin-left: 8px;">管理员 / DBA</el-tag>
          </div>
        </template>

        <el-alert
          type="info"
          :closable="false"
          show-icon
          style="margin-bottom: 14px;"
          title="测试环境可配置默认审核通过并仅留存修改记录；生产（PROD）与预发（PRE/STAGE）环境由后端强制锁定，永不允许绕过人工审批。"
        />

        <el-form :model="nonProdPolicyForm" label-position="left" label-width="190px">
          <el-form-item label="允许免审留痕的非生产环境">
            <el-checkbox-group v-model="nonProdPolicyForm.autoApproveEnvs">
              <el-checkbox value="DEV">DEV 开发</el-checkbox>
              <el-checkbox value="SIT">SIT 集成测试</el-checkbox>
              <el-checkbox value="UAT">UAT 用户验收</el-checkbox>
              <el-checkbox value="TEST">TEST 测试</el-checkbox>
              <el-checkbox value="LOCAL">LOCAL 本机</el-checkbox>
            </el-checkbox-group>
          </el-form-item>

          <el-form-item label="全局非生产工单默认审核通过">
            <el-switch
              v-model="nonProdPolicyForm.autoApproveNonProdEnabled"
              active-text="开启（所选非生产环境提交即默认通过）"
              inactive-text="按各审批流模板独立配置"
            />
          </el-form-item>

          <el-form-item label="免审通过后仅留存修改记录">
            <el-switch
              v-model="nonProdPolicyForm.recordOnlyMode"
              active-text="仅留痕归档（不重复执行 SQL）"
              inactive-text="默认通过并由平台自动执行"
            />
          </el-form-item>

          <el-form-item label="客户端直连非生产库上报留痕">
            <el-switch
              v-model="nonProdPolicyForm.recordClientChangesEnabled"
              active-text="允许桌面端直连非生产库自动留痕"
              inactive-text="关闭客户端留痕通道"
            />
          </el-form-item>

          <el-form-item label="命中阻断级 SQL 规范仍拦截">
            <el-switch
              v-model="nonProdPolicyForm.blockOnAuditError"
              active-text="严格拦截（防止 DROP DATABASE / 无 WHERE 删表）"
              inactive-text="仅告警留痕"
            />
          </el-form-item>

          <el-form-item label="客户端默认变更说明模板">
            <el-input
              v-model="nonProdPolicyForm.defaultReasonTemplate"
              placeholder="[{env}][{op}] 变更 {tables}（{count} 条语句）"
              style="max-width: 440px;"
            />
          </el-form-item>

          <el-form-item>
            <el-button type="primary" :loading="savingNonProdPolicy" @click="saveNonProdPolicy">
              保存非生产免审留痕策略
            </el-button>
          </el-form-item>
        </el-form>
      </el-card>

      <!-- 4. OpenAPI 访问密钥生命周期管理（仅管理员可见，B17） -->
      <el-card v-if="userStore.isAdmin" shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title" style="justify-content: space-between;">
            <div style="display: flex; align-items: center; gap: 8px;">
              <el-icon><Key /></el-icon>
              <span>OpenAPI 访问密钥管理 (Access Keys)</span>
              <el-tag size="small" type="warning" effect="plain">企业版能力</el-tag>
            </div>
            <el-button type="primary" size="small" @click="openCreateApiKeyDialog">新建密钥</el-button>
          </div>
        </template>

        <el-table :data="apiKeys" v-loading="loadingApiKeys" border stripe size="small" style="width: 100%;">
          <el-table-column prop="name" label="密钥名称" min-width="130" />
          <el-table-column prop="accessKey" label="AccessKey" min-width="190">
            <template #default="{ row }">
              <code style="font-size: 12px;">{{ row.accessKey }}</code>
            </template>
          </el-table-column>
          <el-table-column prop="principal" label="绑定用户" width="110" />
          <el-table-column prop="scopes" label="权限范围" min-width="180" show-overflow-tooltip />
          <el-table-column prop="ipWhitelist" label="IP 白名单" min-width="140">
            <template #default="{ row }">{{ row.ipWhitelist || '不限' }}</template>
          </el-table-column>
          <el-table-column prop="status" label="状态" width="80" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="row.status === 1 ? 'success' : 'info'">
                {{ row.status === 1 ? '启用' : '已吊销' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="210" align="center">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="handleRotateApiKey(row)">轮换密钥</el-button>
              <el-button v-if="row.status === 1" link type="warning" size="small" @click="handleRevokeApiKey(row)">吊销</el-button>
              <el-button link type="danger" size="small" @click="handleDeleteApiKey(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <!-- F4: 企业单点登录 (LDAP/AD & OIDC 钉钉/企业微信/飞书) 配置 -->
      <el-card v-if="userStore.isAdmin" shadow="hover" class="settings-card">
        <template #header>
          <div class="card-header-title" style="justify-content: space-between; width: 100%;">
            <div style="display: flex; align-items: center; gap: 8px;">
              <el-icon><Key /></el-icon>
              <span>企业身份目录与单点登录 (LDAP / AD &amp; OIDC)</span>
            </div>
            <el-button type="primary" size="small" :loading="savingSso" @click="saveEnterpriseSsoConfig">
              保存 SSO 配置
            </el-button>
          </div>
        </template>
        <el-row :gutter="20">
          <el-col :xs="24" :md="12">
            <h4 style="margin: 0 0 10px;">LDAP / Active Directory 目录认证</h4>
            <el-form label-position="top" size="small">
              <el-form-item label="启用 LDAP/AD 登录">
                <el-switch v-model="ssoForm.ldap.enabled" />
              </el-form-item>
              <el-form-item label="LDAP 服务器地址">
                <el-input v-model="ssoForm.ldap.url" placeholder="ldap://ldap.company.com:389 或 ldaps://..." />
              </el-form-item>
              <el-form-item label="Base DN">
                <el-input v-model="ssoForm.ldap.baseDn" placeholder="dc=company,dc=com" />
              </el-form-item>
              <el-form-item label="查询绑定账号 Bind DN（可选）">
                <el-input v-model="ssoForm.ldap.bindDn" placeholder="cn=readonly,dc=company,dc=com" />
              </el-form-item>
              <el-form-item label="查询绑定密码">
                <el-input v-model="ssoForm.ldap.bindPassword" type="password" show-password />
              </el-form-item>
              <el-form-item label="用户搜索过滤器">
                <el-input v-model="ssoForm.ldap.userSearchFilter" placeholder="(|(uid={0})(sAMAccountName={0})(mail={0}))" />
              </el-form-item>
            </el-form>
          </el-col>
          <el-col :xs="24" :md="12">
            <h4 style="margin: 0 0 10px;">OIDC 单点登录 (钉钉 / 企微 / 飞书 / 通用 OIDC)</h4>
            <el-form label-position="top" size="small">
              <el-form-item label="启用 OIDC 单点登录">
                <el-switch v-model="ssoForm.oidc.enabled" />
              </el-form-item>
              <el-form-item label="身份提供商">
                <el-select v-model="ssoForm.oidc.provider" style="width: 100%;">
                  <el-option label="通用标准 OIDC (Keycloak / Okta / Authing)" value="GENERIC" />
                  <el-option label="钉钉 (DingTalk)" value="DINGTALK" />
                  <el-option label="企业微信 (WeCom)" value="WECOM" />
                  <el-option label="飞书 (Feishu / Lark)" value="FEISHU" />
                </el-select>
              </el-form-item>
              <el-form-item label="Client ID">
                <el-input v-model="ssoForm.oidc.clientId" />
              </el-form-item>
              <el-form-item label="Client Secret">
                <el-input v-model="ssoForm.oidc.clientSecret" type="password" show-password />
              </el-form-item>
              <el-form-item label="Authorize Endpoint">
                <el-input v-model="ssoForm.oidc.authorizeEndpoint" placeholder="https://idp.company.com/oauth2/authorize" />
              </el-form-item>
              <el-form-item label="Token Endpoint">
                <el-input v-model="ssoForm.oidc.tokenEndpoint" placeholder="https://idp.company.com/oauth2/token" />
              </el-form-item>
              <el-form-item label="UserInfo Endpoint">
                <el-input v-model="ssoForm.oidc.userinfoEndpoint" placeholder="https://idp.company.com/oauth2/userinfo" />
              </el-form-item>
              <el-form-item label="回调 Redirect URI">
                <el-input v-model="ssoForm.oidc.redirectUri" placeholder="https://pacer.company.com/login" />
              </el-form-item>
            </el-form>
          </el-col>
        </el-row>
      </el-card>
    </div>

        <!-- GitOps 仓库变更集成（F15，管理员可见） -->
        <GitOpsConfigPanel v-if="userStore.isAdmin" />
      </el-tab-pane>

      <el-tab-pane label="驱动热更新" name="drivers">
        <DriverManagerPanel v-if="activeSettingsTab === 'drivers'" :focus-db-type="focusDbType" />
      </el-tab-pane>
    </el-tabs>

    <!-- 创建 OpenAPI 密钥弹窗 -->
    <el-dialog v-model="createKeyDialogVisible" title="创建 OpenAPI 访问密钥" width="520px" destroy-on-close>
      <el-form :model="newKeyForm" label-width="110px">
        <el-form-item label="密钥名称" required>
          <el-input v-model="newKeyForm.name" placeholder="例如：GitLab CI 自动化发布" />
        </el-form-item>
        <el-form-item label="绑定平台用户" required>
          <el-input v-model="newKeyForm.principal" placeholder="请输入已存在的用户名（决定可见实例与工单权限）" />
        </el-form-item>
        <el-form-item label="权限范围">
          <el-checkbox-group v-model="newKeyForm.scopeList">
            <el-checkbox value="instances:read">读取实例 (instances:read)</el-checkbox>
            <el-checkbox value="tickets:read">查询工单 (tickets:read)</el-checkbox>
            <el-checkbox value="tickets:write">提交工单 (tickets:write)</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="IP / CIDR 白名单">
          <el-input v-model="newKeyForm.ipWhitelist" placeholder="留空不限，多个逗号分隔如 10.0.0.0/8,192.168.1.10" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createKeyDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="creatingApiKey" @click="handleCreateApiKey">创建并生成密钥</el-button>
      </template>
    </el-dialog>

    <!-- 一次性明文 Secret 展示弹窗 -->
    <el-dialog v-model="secretResultVisible" title="请立即妥善保存 SecretKey（仅展示一次）" width="520px" :close-on-click-modal="false">
      <el-alert type="warning" show-icon :closable="false" title="关闭窗口后将无法再次查看明文 SecretKey；如遗失请使用「轮换密钥」生成新密钥。" style="margin-bottom: 14px;" />
      <div style="font-size: 13px; line-height: 2;">
        <div><strong>AccessKey：</strong><code>{{ lastCreatedSecret.accessKey }}</code></div>
        <div><strong>SecretKey：</strong><code style="color: #dc2626; font-weight: 700;">{{ lastCreatedSecret.secretKey }}</code></div>
      </div>
      <template #footer>
        <el-button type="primary" @click="copyCreatedSecret">复制 AK / SK</el-button>
        <el-button @click="secretResultVisible = false">我已保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useDark, useToggle } from '@vueuse/core'
import { DEFAULT_PRIMARY, getSavedPrimaryColor, savePrimaryColor } from '../utils/theme'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Brush, Stamp, Setting, Key } from '@element-plus/icons-vue'
import request from '../utils/request'
import { useUserStore } from '../store/user'
import { brandingState, loadPublicConfig } from '../utils/branding'
import GitOpsConfigPanel from '../components/GitOpsConfigPanel.vue'
import DriverManagerPanel from '../components/DriverManagerPanel.vue'

const userStore = useUserStore()
const route = useRoute()
const router = useRouter()

const canAccessGeneralSettings = computed(() => userStore.hasPermission('/settings'))
const focusDbType = computed(() =>
  typeof route.query.dbType === 'string' ? route.query.dbType : ''
)
const activeSettingsTab = ref<'general' | 'drivers'>(
  route.query.tab === 'drivers' || !userStore.hasPermission('/settings') ? 'drivers' : 'general'
)

watch(
  () => route.query.tab,
  (tab) => {
    if (tab === 'drivers') {
      activeSettingsTab.value = 'drivers'
    } else if (canAccessGeneralSettings.value) {
      activeSettingsTab.value = 'general'
    } else {
      activeSettingsTab.value = 'drivers'
    }
  }
)

const handleSettingsTabChange = (tabName: string | number) => {
  const nextTab = String(tabName) === 'drivers' ? 'drivers' : 'general'
  if (nextTab === 'drivers') {
    if (route.query.tab !== 'drivers') {
      void router.replace({ path: route.path, query: { ...route.query, tab: 'drivers' } })
    }
  } else if (route.query.tab || route.query.dbType) {
    const nextQuery = { ...route.query }
    delete nextQuery.tab
    delete nextQuery.dbType
    void router.replace({ path: route.path, query: nextQuery })
  }
}

const isDark = useDark({ initialValue: 'light' })
const toggleDark = useToggle(isDark)

const primaryColor = ref(getSavedPrimaryColor())

const themePresets = [
  { label: '钴蓝（默认）', value: DEFAULT_PRIMARY },
  { label: '经典蓝 (Element)', value: '#409EFF' },
  { label: '极光绿 (Emerald)', value: '#10B981' },
  { label: '深邃紫 (Violet)', value: '#8B5CF6' },
  { label: '赤焰红 (Rose)', value: '#EF4444' },
  { label: '琥珀金 (Amber)', value: '#F59E0B' },
  { label: '商务藏青 (Navy)', value: '#1E40AF' },
  { label: '暗夜灰黑 (Slate)', value: '#475569' }
]

const handleColorChange = (color: string) => {
  if (color) {
    savePrimaryColor(color)
    ElMessage.success(`主题色已切换为 ${color}`)
  }
}

const selectPresetColor = (color: string) => {
  primaryColor.value = color
  handleColorChange(color)
}

// ==================== 水印配置管理 ====================
const watermarkEnabled = ref(true)
const watermarkOpacityPercent = ref(16) // 0 - 50 (%)
const watermarkCustomText = ref('')

const opacityPresets = [
  { label: '极浅微透', value: 6 },
  { label: '优雅低调', value: 12 },
  { label: '标准适中', value: 18 },
  { label: '清晰防摄', value: 28 },
  { label: '强力防泄', value: 42 }
]

const getOpacityLabel = (val: number) => {
  if (val === 0) return '完全隐藏'
  if (val <= 8) return '极浅'
  if (val <= 14) return '微弱'
  if (val <= 22) return '标准'
  if (val <= 32) return '清晰'
  return '高对比度'
}

const setOpacityPreset = (val: number) => {
  watermarkOpacityPercent.value = val
  handleWatermarkChange()
}

const handleOpacitySlider = () => {
  // 动态触发预览与变更
}

const handleWatermarkChange = () => {
  localStorage.setItem('wm_watermark_enabled', String(watermarkEnabled.value))
  const opacityDec = (watermarkOpacityPercent.value / 100).toFixed(2)
  localStorage.setItem('wm_watermark_opacity', opacityDec)
  localStorage.setItem('wm_watermark_custom_text', watermarkCustomText.value)

  // 派发全局事件通知全站水印图层实时更新
  window.dispatchEvent(new CustomEvent('wm-watermark-update'))
  ElMessage.success(`水印设置已保存：${watermarkEnabled.value ? `显隐度 ${watermarkOpacityPercent.value}%` : '已隐藏'}`)
}

// 预览图层样式计算
const previewWatermarkStyle = computed(() => {
  const op = watermarkOpacityPercent.value / 100
  const custom = watermarkCustomText.value ? ` · ${watermarkCustomText.value}` : ''
  const text = `张三 (管理员)_0001${custom}`

  const canvas = document.createElement('canvas')
  canvas.width = 240
  canvas.height = 130
  const ctx = canvas.getContext('2d')
  if (ctx) {
    ctx.rotate((-20 * Math.PI) / 180)
    ctx.font = '13px "PingFang SC", "Microsoft YaHei", sans-serif'
    ctx.fillStyle = `rgba(160, 160, 160, ${op})`
    ctx.textAlign = 'left'
    ctx.textBaseline = 'middle'
    ctx.fillText(text, 20, 65)
  }
  const url = canvas.toDataURL('image/png')
  return {
    backgroundImage: `url('${url}')`,
    backgroundRepeat: 'repeat'
  }
})

// ==================== 品牌白标与注册配置（管理员） ====================
const savingBrand = ref(false)
const brandForm = reactive({
  productName: '稳骥 Pacer',
  desktopAppName: 'Pacer Studio',
  companyName: '',
  website: '',
  supportEmail: '',
  frontendBaseUrl: '',
  icpRecord: '',
  allowSelfRegister: false
})

const fetchBrandConfig = async () => {
  try {
    const res: any = await request.get('/v1/config/branding', { silentError: true } as any)
    if (res?.data) {
      Object.assign(brandForm, res.data)
    }
  } catch {
    // ignore
  }
}

const saveBrandConfig = async () => {
  savingBrand.value = true
  try {
    await request.post('/v1/config/branding', { ...brandForm })
    await loadPublicConfig(true)
    ElMessage.success('品牌白标与注册策略已保存生效')
  } catch (err: any) {
    if (!err?.__toastShown) ElMessage.error(err?.message || '保存配置失败')
  } finally {
    savingBrand.value = false
  }
}

const canEditNonProdPolicy = computed(() =>
  userStore.isAdmin || String(userStore.userRole || '').toUpperCase().includes('DBA')
)

const savingNonProdPolicy = ref(false)
const nonProdPolicyForm = reactive({
  autoApproveNonProdEnabled: false,
  recordClientChangesEnabled: true,
  recordOnlyMode: false,
  blockOnAuditError: true,
  autoApproveEnvs: ['DEV', 'SIT', 'UAT', 'TEST', 'LOCAL'] as string[],
  defaultReasonTemplate: '[{env}][{op}] 变更 {tables}（{count} 条语句）',
})

const fetchNonProdPolicy = async () => {
  if (!canEditNonProdPolicy.value) return
  try {
    const res: any = await request.get('/v1/config/non-prod-policy', { silentError: true } as any)
    if (res?.data) {
      nonProdPolicyForm.autoApproveNonProdEnabled = Boolean(res.data.autoApproveNonProdEnabled)
      nonProdPolicyForm.recordClientChangesEnabled = res.data.recordClientChangesEnabled !== false
      nonProdPolicyForm.recordOnlyMode = Boolean(res.data.recordOnlyMode)
      nonProdPolicyForm.blockOnAuditError = res.data.blockOnAuditError !== false
      if (Array.isArray(res.data.autoApproveEnvs)) {
        nonProdPolicyForm.autoApproveEnvs = res.data.autoApproveEnvs
      }
      if (res.data.defaultReasonTemplate) {
        nonProdPolicyForm.defaultReasonTemplate = res.data.defaultReasonTemplate
      }
    }
  } catch {
    // ignore
  }
}

const saveNonProdPolicy = async () => {
  savingNonProdPolicy.value = true
  try {
    const res: any = await request.post('/v1/config/non-prod-policy', {
      autoApproveNonProdEnabled: nonProdPolicyForm.autoApproveNonProdEnabled,
      recordClientChangesEnabled: nonProdPolicyForm.recordClientChangesEnabled,
      recordOnlyMode: nonProdPolicyForm.recordOnlyMode,
      blockOnAuditError: nonProdPolicyForm.blockOnAuditError,
      autoApproveEnvs: nonProdPolicyForm.autoApproveEnvs,
      defaultReasonTemplate: nonProdPolicyForm.defaultReasonTemplate,
    })
    if (res?.data && Array.isArray(res.data.autoApproveEnvs)) {
      nonProdPolicyForm.autoApproveEnvs = res.data.autoApproveEnvs
    }
    ElMessage.success('非生产环境免审留痕策略已保存并即时生效')
  } catch (err: any) {
    if (!err?.__toastShown) ElMessage.error(err?.message || '保存策略失败')
  } finally {
    savingNonProdPolicy.value = false
  }
}

// ==================== OpenAPI 访问密钥管理（管理员） ====================
const apiKeys = ref<any[]>([])
const loadingApiKeys = ref(false)
const createKeyDialogVisible = ref(false)
const creatingApiKey = ref(false)
const secretResultVisible = ref(false)
const lastCreatedSecret = reactive({ accessKey: '', secretKey: '' })
const newKeyForm = reactive({
  name: '',
  principal: '',
  scopeList: ['instances:read', 'tickets:read', 'tickets:write'],
  ipWhitelist: ''
})

const fetchApiKeys = async () => {
  if (!userStore.isAdmin) return
  loadingApiKeys.value = true
  try {
    const res: any = await request.get('/v1/openapi-keys', { silentError: true } as any)
    apiKeys.value = Array.isArray(res?.data) ? res.data : []
  } catch {
    apiKeys.value = []
  } finally {
    loadingApiKeys.value = false
  }
}

const openCreateApiKeyDialog = () => {
  newKeyForm.name = ''
  newKeyForm.principal = userStore.userInfo?.username || ''
  newKeyForm.scopeList = ['instances:read', 'tickets:read', 'tickets:write']
  newKeyForm.ipWhitelist = ''
  createKeyDialogVisible.value = true
}

const handleCreateApiKey = async () => {
  if (!newKeyForm.name.trim() || !newKeyForm.principal.trim()) {
    ElMessage.warning('请填写密钥名称和绑定用户名')
    return
  }
  creatingApiKey.value = true
  try {
    const res: any = await request.post('/v1/openapi-keys', {
      name: newKeyForm.name.trim(),
      principal: newKeyForm.principal.trim(),
      scopes: newKeyForm.scopeList.join(','),
      ipWhitelist: newKeyForm.ipWhitelist.trim()
    })
    createKeyDialogVisible.value = false
    lastCreatedSecret.accessKey = res?.data?.key?.accessKey || ''
    lastCreatedSecret.secretKey = res?.data?.plainSecretKey || ''
    secretResultVisible.value = true
    await fetchApiKeys()
  } catch (err: any) {
    if (!err?.__toastShown) ElMessage.error(err?.message || '创建密钥失败')
  } finally {
    creatingApiKey.value = false
  }
}

const handleRotateApiKey = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认轮换密钥【${row.name}】？轮换后旧 SecretKey 将立即失效。`, '确认轮换', { type: 'warning' })
    const res: any = await request.post(`/v1/openapi-keys/${row.id}/rotate`)
    lastCreatedSecret.accessKey = res?.data?.key?.accessKey || row.accessKey
    lastCreatedSecret.secretKey = res?.data?.plainSecretKey || ''
    secretResultVisible.value = true
    ElMessage.success('密钥已轮换')
  } catch {
    // cancelled or error handled
  }
}

const handleRevokeApiKey = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认吊销密钥【${row.name}】？吊销后调用方将立即被拒绝。`, '确认吊销', { type: 'warning' })
    await request.post(`/v1/openapi-keys/${row.id}/revoke`)
    ElMessage.success('密钥已吊销')
    await fetchApiKeys()
  } catch {
    // cancelled
  }
}

const handleDeleteApiKey = async (row: any) => {
  try {
    await ElMessageBox.confirm(`确认永久删除密钥【${row.name}】？`, '确认删除', { type: 'warning' })
    await request.delete(`/v1/openapi-keys/${row.id}`)
    ElMessage.success('密钥已删除')
    await fetchApiKeys()
  } catch {
    // cancelled
  }
}

const copyCreatedSecret = async () => {
  const txt = `AccessKey: ${lastCreatedSecret.accessKey}\nSecretKey: ${lastCreatedSecret.secretKey}`
  try {
    await navigator.clipboard.writeText(txt)
    ElMessage.success('已复制到剪贴板')
  } catch {
    ElMessage.warning('请手动复制上方 AK / SK')
  }
}

onMounted(() => {
  primaryColor.value = getSavedPrimaryColor()
  if (userStore.isAdmin) {
    void fetchBrandConfig()
    void fetchApiKeys()
  }
  if (canEditNonProdPolicy.value) {
    void fetchNonProdPolicy()
  }

  const enabledStr = localStorage.getItem('wm_watermark_enabled')
  if (enabledStr !== null) {
    watermarkEnabled.value = enabledStr === 'true'
  }

  const opacityStr = localStorage.getItem('wm_watermark_opacity')
  if (opacityStr) {
    watermarkOpacityPercent.value = Math.round(parseFloat(opacityStr) * 100)
  }

  const customText = localStorage.getItem('wm_watermark_custom_text')
  if (customText) {
    watermarkCustomText.value = customText
  }

  if (userStore.isAdmin) {
    loadEnterpriseSsoConfig()
  }
})

// F4: LDAP / OIDC 企业单点登录配置
const savingSso = ref(false)
const ssoForm = reactive<any>({
  ldap: { enabled: false, url: '', baseDn: '', bindDn: '', bindPassword: '', userSearchFilter: '(|(uid={0})(sAMAccountName={0})(mail={0}))', defaultRole: 'DEV' },
  oidc: { enabled: false, provider: 'GENERIC', displayName: '', clientId: '', clientSecret: '', authorizeEndpoint: '', tokenEndpoint: '', userinfoEndpoint: '', redirectUri: '', scope: 'openid profile email', defaultRole: 'DEV' }
})

const loadEnterpriseSsoConfig = async () => {
  try {
    const res: any = await request.get('/v1/auth/enterprise/config', { silentError: true } as any)
    if (res.data?.ldap) Object.assign(ssoForm.ldap, res.data.ldap)
    if (res.data?.oidc) Object.assign(ssoForm.oidc, res.data.oidc)
  } catch {}
}

const saveEnterpriseSsoConfig = async () => {
  savingSso.value = true
  try {
    await request.post('/v1/auth/enterprise/config', ssoForm)
    ElMessage.success('企业 LDAP / OIDC 单点登录配置已保存')
  } finally {
    savingSso.value = false
  }
}
</script>

<style scoped>
.settings-container {
  width: 100%;
  max-width: 1200px;
  margin: 0 auto;
}

.settings-header {
  margin-bottom: 14px;
}

.settings-top-tabs :deep(.el-tabs__header) {
  margin-bottom: 20px;
}

.settings-top-tabs :deep(.el-tabs__item) {
  font-size: 14px;
  font-weight: 500;
}

.page-title {
  font-size: 20px;
  font-weight: 700;
  color: var(--c-text);
  margin: 0 0 6px 0;
}

.page-subtitle {
  font-size: 13px;
  color: var(--c-text-3);
}

.settings-grid {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.settings-card {
  border-radius: 8px;
  border: 1px solid var(--c-border);
}

.card-header-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 700;
  color: var(--c-text);
}

.color-picker-row {
  display: flex;
  align-items: center;
  gap: 20px;
  flex-wrap: wrap;
}

.color-presets {
  display: flex;
  align-items: center;
  gap: 10px;
}

.color-pill {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: transform 0.2s, box-shadow 0.2s;
  box-shadow: var(--shadow-sm);
}

.color-pill:hover {
  transform: scale(1.15);
}

.check-mark {
  color: #ffffff;
  font-size: 13px;
  font-weight: bold;
}

.slider-wrapper {
  display: flex;
  align-items: center;
  gap: 16px;
  max-width: 440px;
  width: 100%;
}

.slider-wrapper :deep(.el-slider) {
  flex: 1;
}

.opacity-value-tag {
  font-weight: 700;
  font-family: monospace;
  font-size: 14px;
  color: var(--c-accent);
  min-width: 40px;
}

.opacity-presets {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 10px;
}

.preset-title {
  font-size: 12px;
  color: var(--c-text-4);
}

.preview-stage-box {
  position: relative;
  width: 100%;
  max-width: 580px;
  min-height: 160px;
  border: 1px dashed var(--c-border-strong);
  border-radius: 8px;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.mock-watermark-overlay {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 100%;
  pointer-events: none;
  z-index: 1;
}

.stage-content {
  position: relative;
  z-index: 2;
  width: 100%;
}

.stage-card {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 6px;
  padding: 14px 18px;
  box-shadow: var(--shadow-sm);
}

.stage-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--c-text);
  margin-bottom: 6px;
}

.stage-desc {
  font-size: 12px;
  color: var(--c-text-2);
  line-height: 1.5;
  margin-bottom: 10px;
}

.stage-footer {
  display: flex;
  justify-content: flex-end;
}
</style>
