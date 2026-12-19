<template>
  <el-dialog
    :model-value="modelValue"
    @update:model-value="emit('update:modelValue', $event)"
    title="隐私政策、用户协议与合规说明"
    width="760px"
    top="6vh"
    class="harmony-compliance-dialog"
    destroy-on-close
  >
    <el-tabs v-if="modelValue" v-model="activeTab" class="compliance-tabs">
      <!-- 隐私政策 -->
      <el-tab-pane label="隐私政策" name="privacy">
        <div v-if="legalLang === 'zh-CN'" class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} 隐私政策</h3>
          <p class="doc-meta">更新日期：2026 年 12 月 1 日 ｜ 生效日期：2026 年 12 月 1 日</p>
          <p>
            欢迎使用 <strong>{{ brandName }}</strong>（以下简称“本应用”）。本应用由
            <strong>{{ companyLabel }}</strong><template v-if="brandingState.icpRecord">（备案号：<code>{{ brandingState.icpRecord }}</code>）</template>提供服务，
            是一款面向研发与 DBA 团队的企业级数据库协同治理、SQL 审核与数据安全工作台。
          </p>

          <h4>一、信息收集与使用说明（最小必要原则）</h4>
          <ul>
            <li>
              <strong>本地离线 SQL 工作台（零个人信息收集）</strong>：使用本地 SQL 工作台进行 SQL 编辑、INSERT 字段内联提示、SQL 规范化与风险预检时，全部解析与计算均在您的本机完成，不向任何服务器上传 SQL 文本或个人数据。
            </li>
            <li>
              <strong>企业联机治理模式（您主动登录后触发）</strong>：当您主动配置您所在企业私有部署或云端的 {{ brandName }} 服务端地址并登录账号时，为完成身份认证、角色权限分发、工单审批流转与安全审计，服务端仅收集您主动提交的账号资料（<strong>用户名、真实姓名、电子邮箱、选填手机号、业务资源组</strong>）及必要的<strong>工单审批日志</strong>（操作时间、请求 IP、审批记录）；个人中心可选维护的企业协同账号信息亦由您自愿填写。
            </li>
            <li>
              <strong>本地文件打开与导出</strong>：当您主动打开本地 <code>.sql</code> 脚本或导出查询结果（CSV / JSON / SQL）时，本应用调用系统文件选择器，仅读写您单次明确授权的单个文件，绝不扫描或访问您设备中的其他文件。
            </li>
          </ul>

          <h4>二、系统权限调用清单</h4>
          <el-table :data="permissionRows" size="small" border style="margin: 8px 0 12px">
            <el-table-column prop="name" label="系统权限" width="210" />
            <el-table-column prop="purpose" label="使用目的与触发场景" />
            <el-table-column prop="required" label="是否必需" width="95" />
          </el-table>
          <p>
            本应用<strong>不申请</strong>通讯录、短信、通话记录、精确地理位置、麦克风、摄像头、剪贴板后台监听或设备广告标识符（OAID）等敏感权限。
          </p>

          <h4>三、第三方 SDK 声明</h4>
          <p>
            本应用<strong>未集成任何第三方商业广告 SDK、大数据统计追踪 SDK 或社会化分享 SDK</strong>，无任何开屏广告、弹窗广告或个性化推送。
          </p>

          <h4>四、数据存储、安全保护与您的权利</h4>
          <ul>
            <li>本地配置与临时草稿存储于系统分配的应用专属沙盒目录中，退出登录时自动清除敏感会话与 SQL 缓存，卸载应用时系统自动彻底删除沙盒数据。</li>
            <li>联机通信采用 HTTPS / TLS 加密通道与国密 SM2/SM3/SM4 安全规范，数据库受管凭证采用 AES-256-GCM 加密存储且永不向客户端明文回传。</li>
            <li><strong>查阅、更正、撤回同意与账号注销</strong>：您可随时在应用内查阅本政策、撤回隐私同意（撤回后将清除本地会话并停止一切联网功能），或前往「个人中心」自助处理<template v-if="supportEmailLabel">，亦可联系支持邮箱 <a :href="`mailto:${supportEmailLabel}`" @click.prevent="openExternal(`mailto:${supportEmailLabel}`)">{{ supportEmailLabel }}</a></template>。</li>
          </ul>

          <h4>五、运营主体与联系方式</h4>
          <ul>
            <li>运营主体：{{ companyLabel }}</li>
            <li v-if="brandingState.icpRecord">主体备案号：{{ brandingState.icpRecord }}</li>
            <li v-if="brandingState.website">官方网站：<a :href="brandingState.website" @click.prevent="openExternal(brandingState.website)">{{ brandingState.website }}</a></li>
            <li v-if="supportEmailLabel">客服与隐私保护邮箱：<code>{{ supportEmailLabel }}</code></li>
          </ul>
        </div>

        <div v-else-if="legalLang === 'zh-TW'" class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} 隱私權政策</h3>
          <p class="doc-meta">更新日期：2026 年 12 月 1 日 ｜ 生效日期：2026 年 12 月 1 日</p>
          <p>
            歡迎使用 <strong>{{ brandName }}</strong>（以下簡稱「本應用」）。本應用由
            <strong>{{ companyLabel }}</strong><template v-if="brandingState.icpRecord">（備案號：<code>{{ brandingState.icpRecord }}</code>）</template>提供服務，
            是一款面向研發與 DBA 團隊的企業級資料庫協同治理、SQL 審核與資料安全工作台。
          </p>

          <h4>一、資訊蒐集與使用說明（最小必要原則）</h4>
          <ul>
            <li>
              <strong>本機離線 SQL 工作台（零個人資訊蒐集）</strong>：使用本機 SQL 工作台進行 SQL 編輯、INSERT 欄位內嵌提示、SQL 規範化與風險預檢時，全部解析與運算均在您的本機完成，不向任何伺服器上傳 SQL 內容或個人資料。
            </li>
            <li>
              <strong>企業連線治理模式（您主動登入後觸發）</strong>：當您主動設定企業私有部署或雲端的 {{ brandName }} 伺服器位址並登入帳號時，為完成身分認證、角色權限分發、工單審批流轉與安全稽核，伺服器僅蒐集您主動提交的帳號資料（<strong>使用者名稱、真實姓名、電子郵件、選填手機號碼、業務資源群組</strong>）及必要的<strong>工單審批日誌</strong>（操作時間、請求 IP、審批紀錄）；個人中心可選填的企業協作帳號資訊亦由您自願維護。
            </li>
            <li>
              <strong>本機檔案開啟與匯出</strong>：當您主動開啟本機 <code>.sql</code> 指令碼或匯出查詢結果（CSV / JSON / SQL）時，本應用呼叫系統檔案選擇器，僅讀寫您單次明確授權的單一檔案，絕不掃描或存取您裝置中的其他檔案。
            </li>
          </ul>

          <h4>二、系統權限呼叫清單</h4>
          <el-table :data="permissionRows" size="small" border style="margin: 8px 0 12px">
            <el-table-column prop="name" label="系統權限" width="210" />
            <el-table-column prop="purpose" label="使用目的與觸發場景" />
            <el-table-column prop="required" label="是否必需" width="95" />
          </el-table>
          <p>
            本應用<strong>不申請</strong>通訊錄、簡訊、通話紀錄、精確地理位置、麥克風、相機、剪貼簿背景監聽或裝置廣告識別碼（OAID）等敏感權限。
          </p>

          <h4>三、第三方 SDK 聲明</h4>
          <p>
            本應用<strong>未整合任何第三方商業廣告 SDK、大數據統計追蹤 SDK 或社群分享 SDK</strong>，無任何開屏廣告、彈窗廣告或個人化推播。
          </p>

          <h4>四、資料儲存、安全保護與您的權利</h4>
          <ul>
            <li>本機設定與暫存草稿儲存於系統分配的應用專屬沙盒目錄中，登出時自動清除敏感工作階段與 SQL 快取，解除安裝時系統自動徹底刪除沙盒資料。</li>
            <li>連線通訊採用 HTTPS / TLS 加密通道與進階密碼安全規範，資料庫受管憑證採用 AES-256-GCM 加密儲存且永不向用戶端明文回傳。</li>
            <li><strong>查閱、更正、撤回同意與帳號註銷</strong>：您可隨時於應用內查閱本政策、撤回隱私同意（撤回後將清除本機工作階段並停止一切連網功能），或前往「個人中心」自助處理<template v-if="supportEmailLabel">，亦可聯繫支援信箱 <a :href="`mailto:${supportEmailLabel}`" @click.prevent="openExternal(`mailto:${supportEmailLabel}`)">{{ supportEmailLabel }}</a></template>。</li>
          </ul>

          <h4>五、營運主體與聯絡方式</h4>
          <ul>
            <li>營運主體：{{ companyLabel }}</li>
            <li v-if="brandingState.icpRecord">主體備案號：{{ brandingState.icpRecord }}</li>
            <li v-if="brandingState.website">官方網站：<a :href="brandingState.website" @click.prevent="openExternal(brandingState.website)">{{ brandingState.website }}</a></li>
            <li v-if="supportEmailLabel">客服與隱私保護信箱：<code>{{ supportEmailLabel }}</code></li>
          </ul>
        </div>

        <div v-else class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} Privacy Policy</h3>
          <p class="doc-meta">Last Updated: December 1, 2026 ｜ Effective Date: December 1, 2026</p>
          <p>
            Welcome to <strong>{{ brandName }}</strong> (the "Application"), operated by
            <strong>{{ companyLabel }}</strong><template v-if="brandingState.icpRecord"> (ICP Filing: <code>{{ brandingState.icpRecord }}</code>)</template>.
            It is an enterprise database governance, SQL review, and data security workbench designed for engineering and DBA teams.
          </p>

          <h4>1. Data Collection &amp; Use (Data Minimization)</h4>
          <ul>
            <li>
              <strong>Local Offline SQL Workbench (Zero Personal Data Collected)</strong>: When editing SQL, using inline INSERT column hints, formatting SQL, or running local risk pre-checks, all parsing and processing run strictly on your local device. No SQL text or personal data is uploaded to any server.
            </li>
            <li>
              <strong>Enterprise Connected Governance Mode (Only After You Sign In)</strong>: When you explicitly configure your organization's self-hosted or cloud {{ brandName }} server and sign in, the server collects only the account profile you submit (<strong>username, display name, email address, optional phone number, resource group</strong>) and required <strong>approval audit logs</strong> (timestamps, request IP, approval records) to support authentication, role-based access control, ticket workflows, and security auditing.
            </li>
            <li>
              <strong>Local File Open &amp; Export</strong>: When you open local <code>.sql</code> scripts or export query results (CSV / JSON / SQL), the Application invokes the OS system file picker and only reads or writes the specific file you explicitly authorize.
            </li>
          </ul>

          <h4>2. System Permissions</h4>
          <el-table :data="permissionRows" size="small" border style="margin: 8px 0 12px">
            <el-table-column prop="name" label="Permission" width="210" />
            <el-table-column prop="purpose" label="Purpose &amp; Trigger" />
            <el-table-column prop="required" label="Required" width="110" />
          </el-table>
          <p>
            This Application does <strong>not</strong> request contacts, SMS, call logs, precise location, microphone, camera, background clipboard monitoring, or advertising identifiers (OAID).
          </p>

          <h4>3. Third-Party SDK Disclosure</h4>
          <p>
            This Application integrates <strong>no third-party advertising SDKs, behavioral tracking SDKs, or social sharing SDKs</strong>, and displays zero splash ads, pop-up ads, or personalized ad pushes.
          </p>

          <h4>4. Data Storage, Security &amp; Your Rights</h4>
          <ul>
            <li>Local preferences and temporary drafts are stored inside the OS-assigned application sandbox. Signing out clears sensitive session data and SQL caches, and uninstalling removes all sandboxed data.</li>
            <li>Network traffic uses HTTPS / TLS encryption, and managed database credentials are encrypted at rest with AES-256-GCM and never returned in plaintext to clients.</li>
            <li><strong>Access, Correction, Consent Withdrawal &amp; Account Deletion</strong>: You may review this policy, withdraw privacy consent (clearing local sessions and stopping all network access), or manage your account in Profile Settings at any time<template v-if="supportEmailLabel">, or contact <a :href="`mailto:${supportEmailLabel}`" @click.prevent="openExternal(`mailto:${supportEmailLabel}`)">{{ supportEmailLabel }}</a></template>.</li>
          </ul>

          <h4>5. Operator &amp; Contact</h4>
          <ul>
            <li>Operator: {{ companyLabel }}</li>
            <li v-if="brandingState.icpRecord">ICP Filing: {{ brandingState.icpRecord }}</li>
            <li v-if="brandingState.website">Website: <a :href="brandingState.website" @click.prevent="openExternal(brandingState.website)">{{ brandingState.website }}</a></li>
            <li v-if="supportEmailLabel">Privacy &amp; Support Email: <code>{{ supportEmailLabel }}</code></li>
          </ul>
        </div>
      </el-tab-pane>

      <!-- 用户协议 -->
      <el-tab-pane label="用户协议" name="terms">
        <div v-if="legalLang === 'zh-CN'" class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} 用户服务协议</h3>
          <p class="doc-meta">更新日期：2026 年 12 月 1 日</p>
          <p>
            本协议由您与 {{ brandName }} 运营方（{{ companyLabel }}）共同缔结。
            使用本应用即表示您已充分阅读并同意本协议条款。
          </p>
          <h4>1. 服务内容</h4>
          <p>
            本应用为您提供本地离线 SQL 智能编辑、字段内联提示、SQL 静态风险预检，以及连接 {{ brandName }} 服务端后的企业级数据库变更工单、多级审批、只读数据查询与安全审计能力。
          </p>
          <h4>2. 账号与合规使用规范</h4>
          <ul>
            <li>您应妥善保管登录凭据与访问令牌，不得将具备数据库操作权限的账号出借或转让他人使用。</li>
            <li>严禁利用本应用对未获授权的数据库系统实施越权访问、恶意破坏、数据窃取或 SQL 注入攻击。</li>
            <li>在生产数据库执行变更前，您应结合本应用的语法风险预检与演练校验结果进行二次核对。</li>
          </ul>
          <h4>3. 知识产权与免责说明</h4>
          <p>
            本应用的软件代码、界面设计与相关文档知识产权归运营方所有。对于因用户自身配置错误、连接企业内网私有节点故障或不可抗力导致的中断，我们将提供合理技术支持但不承担间接商业损失责任。
          </p>
          <h4>4. 争议解决与联系方式</h4>
          <p>
            本协议适用中华人民共和国法律。<template v-if="supportEmailLabel">如有疑问请联系 <code>{{ supportEmailLabel }}</code>。</template><template v-else>如有疑问请联系所在企业系统管理员。</template>
          </p>
        </div>

        <div v-else-if="legalLang === 'zh-TW'" class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} 使用者服務條款</h3>
          <p class="doc-meta">更新日期：2026 年 12 月 1 日</p>
          <p>
            本條款由您與 {{ brandName }} 營運方（{{ companyLabel }}）共同締結。
            使用本應用即表示您已充分閱讀並同意本條款內容。
          </p>
          <h4>1. 服務內容</h4>
          <p>
            本應用為您提供本機離線 SQL 智慧編輯、欄位內嵌提示、SQL 靜態風險預檢，以及連線至 {{ brandName }} 伺服器後的企業級資料庫變更工單、多級審批、唯讀資料查詢與安全稽核能力。
          </p>
          <h4>2. 帳號與合規使用規範</h4>
          <ul>
            <li>您應妥善保管登入憑證與存取權杖，不得將具備資料庫操作權限的帳號出借或轉讓他人使用。</li>
            <li>嚴禁利用本應用對未獲授權的資料庫系統實施越權存取、惡意破壞、資料竊取或 SQL 注入攻擊。</li>
            <li>在正式環境資料庫執行變更前，您應結合本應用的語法風險預檢與預演校驗結果進行二次核對。</li>
          </ul>
          <h4>3. 智慧財產權與免責聲明</h4>
          <p>
            本應用的軟體程式碼、介面設計與相關文件智慧財產權歸營運方所有。對於因使用者自身設定錯誤、連線企業內網私有節點故障或不可抗力導致的中斷，我們將提供合理技術支援但不承擔間接商業損失責任。
          </p>
          <h4>4. 爭議解決與聯絡方式</h4>
          <p>
            本條款適用相關法律法規。<template v-if="supportEmailLabel">如有疑問請聯繫 <code>{{ supportEmailLabel }}</code>。</template><template v-else>如有疑問請聯繫所在企業系統管理員。</template>
          </p>
        </div>

        <div v-else class="doc-scroll" data-i18n-skip>
          <h3>{{ brandName }} Terms of Service</h3>
          <p class="doc-meta">Last Updated: December 1, 2026</p>
          <p>
            These Terms of Service constitute an agreement between you and the operator of {{ brandName }} ({{ companyLabel }}).
            By using the Application, you acknowledge that you have read and agree to these Terms.
          </p>
          <h4>1. Scope of Service</h4>
          <p>
            The Application provides offline local SQL editing, inline column hints, static SQL risk preflight checks, and — when connected to a {{ brandName }} server — enterprise database change tickets, multi-stage approvals, read-only data querying, and security auditing.
          </p>
          <h4>2. Account &amp; Acceptable Use</h4>
          <ul>
            <li>You are responsible for safeguarding your login credentials and access tokens and must not lend or transfer privileged database accounts to unauthorized users.</li>
            <li>You must not use the Application for unauthorized database access, malicious disruption, data exfiltration, or SQL injection attacks.</li>
            <li>Before executing changes on production databases, you must review all preflight risk warnings and dry-run verification results.</li>
          </ul>
          <h4>3. Intellectual Property &amp; Disclaimer</h4>
          <p>
            All software code, interface designs, and documentation belong to the operator. While reasonable technical support is provided, the operator is not liable for indirect commercial losses resulting from user misconfiguration, private network outages, or force majeure.
          </p>
          <h4>4. Governing Law &amp; Contact</h4>
          <p>
            These Terms are governed by the laws of the People's Republic of China.
            <template v-if="supportEmailLabel"> For inquiries, contact <code>{{ supportEmailLabel }}</code>.</template>
            <template v-else> For inquiries, please contact your organization's system administrator.</template>
          </p>
        </div>
      </el-tab-pane>

      <!-- 关于与账号注销 -->
      <el-tab-pane label="关于与账号注销" name="about">
        <div class="doc-scroll" data-i18n-skip>
          <div class="about-card">
            <div class="about-title">{{ brandName }}</div>
            <div class="about-kv"><span>{{ uiLabels.version }}</span><code>v{{ appVersion }}</code></div>
            <div class="about-kv"><span>{{ uiLabels.serverOrigin }}</span><code>{{ currentServerOrigin }}</code></div>
            <div class="about-kv"><span>{{ uiLabels.operator }}</span><span>{{ companyLabel }}</span></div>
            <div v-if="brandingState.icpRecord" class="about-kv"><span>{{ uiLabels.icp }}</span><span>{{ brandingState.icpRecord }}</span></div>
            <div v-if="supportEmailLabel" class="about-kv"><span>{{ uiLabels.support }}</span><span>{{ supportEmailLabel }}</span></div>
          </div>

          <h4>{{ uiLabels.deletionTitle }}</h4>
          <p v-if="legalLang === 'zh-CN'">
            您可随时在登录后前往<strong>「个人中心 → 账号安全与注销」</strong>通过密码验证自助永久注销账号（立即停用并匿名化个人资料，吊销全部登录令牌与会话），或在企业私有部署场景下联系所在企业系统管理员处理。
          </p>
          <p v-else-if="legalLang === 'zh-TW'">
            您可隨時在登入後前往<strong>「個人中心 → 帳號安全與註銷」</strong>透過密碼驗證自助永久註銷帳號（立即停用並匿名化個人資料，撤銷全部登入權杖與工作階段），或在企業私有部署場景下聯繫所在企業系統管理員處理。
          </p>
          <p v-else>
            After signing in, you may permanently delete your account at any time via <strong>Profile → Account Security &amp; Deletion</strong> with password confirmation (immediately deactivating and anonymizing your profile and revoking all active tokens and sessions), or contact your organization's system administrator for self-hosted deployments.
          </p>

          <div v-if="inHarmony" class="revoke-box">
            <div>
              <strong>{{ uiLabels.revokeTitle }}</strong>
              <p class="revoke-desc">
                {{ uiLabels.revokeDesc }}
              </p>
            </div>
            <el-button type="danger" plain size="small" @click="handleRevokeConsent">
              {{ uiLabels.revokeBtn }}
            </el-button>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>

    <template #footer>
      <div class="dialog-footer-bar">
        <span class="doc-meta" data-i18n-skip>{{ companyLabel }}<template v-if="brandingState.icpRecord"> · {{ brandingState.icpRecord }}</template> · {{ uiLabels.footerOffline }}</span>
        <el-button type="primary" @click="emit('update:modelValue', false)">我知道了</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '../store/user'
import { brandingState } from '../utils/branding'
import {
  getHarmonyAppVersion,
  getHarmonyServerOrigin,
  isHarmonyRuntime,
  openExternalViaHarmony,
  revokeHarmonyPrivacyConsent
} from '../utils/harmony'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    initialTab?: 'privacy' | 'terms' | 'about'
  }>(),
  {
    initialTab: 'privacy'
  }
)

const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
}>()

const { locale } = useI18n()
const legalLang = computed<'zh-CN' | 'zh-TW' | 'en'>(() => {
  if (locale.value === 'zh-CN') return 'zh-CN'
  if (locale.value === 'zh-TW') return 'zh-TW'
  return 'en'
})

const activeTab = ref<'privacy' | 'terms' | 'about'>(props.initialTab)
const currentServerOrigin = ref(getHarmonyServerOrigin())
watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      activeTab.value = props.initialTab || 'privacy'
      currentServerOrigin.value = getHarmonyServerOrigin()
    }
  }
)

const inHarmony = computed(() => isHarmonyRuntime())
const appVersion = computed(() => getHarmonyAppVersion())
const brandName = computed(() => brandingState.productName || (legalLang.value === 'en' ? 'Pacer' : '稳骥 Pacer'))
const companyLabel = computed(() => brandingState.companyName || brandingState.productName || (legalLang.value === 'en' ? 'Pacer' : '稳骥 Pacer'))
const supportEmailLabel = computed(() => brandingState.supportEmail || '')

const uiLabels = computed(() => {
  if (legalLang.value === 'zh-TW') {
    return {
      version: '版本號',
      serverOrigin: '目前伺服器節點',
      operator: '營運主體',
      icp: 'ICP 備案主體',
      support: '隱私與技術支援',
      deletionTitle: '帳號註銷指引',
      revokeTitle: '撤回隱私權政策同意',
      revokeDesc: '撤回後將立即清除本機登入狀態與快取，停止連網能力，並重新返回首次啟動隱私協議確認頁。',
      revokeBtn: '撤回同意',
      footerOffline: '內建離線完整條款',
      confirmMsg: '撤回隱私權政策同意後，將清除本機登入狀態與快取並返回首次啟動確認頁面，是否繼續？',
      confirmTitle: '撤回隱私同意確認',
      confirmBtn: '確認撤回',
      cancelBtn: '取消',
      visitPrefix: '請造訪：'
    }
  }
  if (legalLang.value === 'en') {
    return {
      version: 'Version',
      serverOrigin: 'Server Endpoint',
      operator: 'Operator',
      icp: 'ICP Filing',
      support: 'Privacy & Support',
      deletionTitle: 'Account Deletion Guide',
      revokeTitle: 'Withdraw Privacy Policy Consent',
      revokeDesc: 'Withdrawing consent immediately clears local session data and cache, disables network features, and returns to the first-launch consent prompt.',
      revokeBtn: 'Withdraw Consent',
      footerOffline: 'Built-in offline full text',
      confirmMsg: 'Withdrawing privacy consent will clear local sign-in state and cache and return to the first-launch prompt. Continue?',
      confirmTitle: 'Confirm Privacy Consent Withdrawal',
      confirmBtn: 'Confirm Withdraw',
      cancelBtn: 'Cancel',
      visitPrefix: 'Please visit: '
    }
  }
  return {
    version: '版本号',
    serverOrigin: '当前服务端节点',
    operator: '运营主体',
    icp: 'ICP 备案主体',
    support: '隐私与技术支持',
    deletionTitle: '账号注销指引',
    revokeTitle: '撤回隐私政策同意',
    revokeDesc: '撤回后将立即清除本地登录态与缓存，停止联网能力，并重新返回首次启动隐私协议确认页。',
    revokeBtn: '撤回同意',
    footerOffline: '内置离线完整条款',
    confirmMsg: '撤回隐私政策同意后，将清除本机登录态与本地缓存并回到首次启动确认页面，是否继续？',
    confirmTitle: '撤回隐私同意确认',
    confirmBtn: '确认撤回',
    cancelBtn: '取消',
    visitPrefix: '请访问：'
  }
})

const permissionRows = computed(() => {
  if (legalLang.value === 'zh-TW') {
    return [
      {
        name: 'ohos.permission.INTERNET（網路存取）',
        purpose: '僅在您同意本政策並主動登入官方或企業私有 Pacer 伺服器時，用於工單提交、審批流轉與受控資料庫唯讀查詢；本機離線 SQL 工作台無需連網。',
        required: '僅連線需要'
      }
    ]
  }
  if (legalLang.value === 'en') {
    return [
      {
        name: 'ohos.permission.INTERNET (Network Access)',
        purpose: 'Used only after you consent and sign in to an official or self-hosted Pacer server for ticket submission, approvals, and managed read-only queries. Local offline SQL workbench requires no network.',
        required: 'Online only'
      }
    ]
  }
  return [
    {
      name: 'ohos.permission.INTERNET（网络访问）',
      purpose: '仅在您同意本政策并主动登录官方或企业私有 Pacer 服务端时，用于工单提交、审批流转与受控数据库只读查询；本地离线 SQL 工作台无需联网。',
      required: '仅联机需要'
    }
  ]
})

const openExternal = async (url: string) => {
  if (isHarmonyRuntime()) {
    const ok = await openExternalViaHarmony(url)
    if (!ok) {
      ElMessage.info(`${uiLabels.value.visitPrefix}${url}`)
    }
    return
  }
  window.open(url, '_blank', 'noopener,noreferrer')
}

const handleRevokeConsent = async () => {
  try {
    await ElMessageBox.confirm(
      uiLabels.value.confirmMsg,
      uiLabels.value.confirmTitle,
      {
        type: 'warning',
        confirmButtonText: uiLabels.value.confirmBtn,
        cancelButtonText: uiLabels.value.cancelBtn
      }
    )
    const userStore = useUserStore()
    userStore.logout('explicit')
    try {
      localStorage.clear()
    } catch {
      // ignore storage clear error
    }
    try {
      sessionStorage.clear()
    } catch {
      // ignore storage clear error
    }
    revokeHarmonyPrivacyConsent()
    emit('update:modelValue', false)
  } catch {
    // cancelled
  }
}
</script>

<style scoped>
.doc-scroll {
  max-height: 54vh;
  overflow-y: auto;
  padding: 4px 10px 8px 2px;
  line-height: 1.75;
  color: var(--el-text-color-regular);
  font-size: 13.5px;
}

.doc-scroll h3 {
  margin: 0 0 6px;
  font-size: 17px;
  color: var(--el-text-color-primary);
}

.doc-scroll h4 {
  margin: 16px 0 6px;
  font-size: 14.5px;
  color: var(--el-text-color-primary);
}

.doc-scroll p {
  margin: 0 0 8px;
}

.doc-scroll ul {
  margin: 0 0 10px;
  padding-left: 20px;
}

.doc-scroll li {
  margin-bottom: 5px;
}

.doc-scroll code {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 12.5px;
}

.doc-meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.about-card {
  padding: 14px 16px;
  border-radius: 10px;
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
  margin-bottom: 14px;
}

.about-title {
  font-size: 15px;
  font-weight: 600;
  margin-bottom: 10px;
  color: var(--el-text-color-primary);
}

.about-kv {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 5px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter);
  font-size: 13px;
}

.about-kv:last-child {
  border-bottom: none;
}

.revoke-box {
  margin-top: 16px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--el-color-danger-light-7);
  background: var(--el-color-danger-light-9);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
}

.revoke-desc {
  margin: 4px 0 0 !important;
  font-size: 12.5px;
  color: var(--el-text-color-secondary);
}

.dialog-footer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
}
</style>
