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
        <div class="doc-scroll">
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
              <strong>本地离线 SQL 工作台（零个人信息收集）</strong>：使用本地 SQL 工作台进行 SQL 编辑、DataGrip 风格 INSERT 字段内联提示、SQL 规范化与风险预检时，全部解析与计算均在您的鸿蒙电脑本机完成，不向任何服务器上传 SQL 文本或个人数据。
            </li>
            <li>
              <strong>企业联机治理模式（您主动登录后触发）</strong>：当您主动配置您所在企业私有部署或云端的 {{ brandName }} 服务端地址并登录账号时，为完成身份认证、角色权限分发、工单审批流转与安全审计，服务端仅收集您主动提交的账号资料（<strong>用户名、真实姓名、电子邮箱、选填手机号、业务资源组</strong>）及必要的<strong>工单审批日志</strong>（操作时间、请求 IP、审批记录）；个人中心可选维护的企业协同账号信息亦由您自愿填写。
            </li>
            <li>
              <strong>本地文件打开与导出</strong>：当您主动打开本地 <code>.sql</code> 脚本或导出查询结果（CSV / JSON / SQL）时，本应用调用鸿蒙系统 <code>DocumentViewPicker</code> 文件选择器，仅读写您单次明确授权的单个文件，绝不扫描或访问您设备中的其他文件。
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
            <li>本地配置与临时草稿存储于鸿蒙系统分配的应用专属沙盒目录中，退出登录时自动清除敏感会话与 SQL 缓存，卸载应用时系统自动彻底删除沙盒数据。</li>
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
      </el-tab-pane>

      <!-- 用户协议 -->
      <el-tab-pane label="用户协议" name="terms">
        <div class="doc-scroll">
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
            <li>在生产数据库执行变更前，您应结合本应用的 AST 风险预检与 Dry-Run 校验结果进行二次核对。</li>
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
      </el-tab-pane>

      <!-- 关于与账号注销 -->
      <el-tab-pane label="关于与账号注销" name="about">
        <div class="doc-scroll">
          <div class="about-card">
            <div class="about-title">{{ brandName }}</div>
            <div class="about-kv"><span>版本号</span><code>v{{ appVersion }}</code></div>
            <div class="about-kv"><span>当前服务端节点</span><code>{{ currentServerOrigin }}</code></div>
            <div class="about-kv"><span>运营主体</span><span>{{ companyLabel }}</span></div>
            <div v-if="brandingState.icpRecord" class="about-kv"><span>ICP 备案主体</span><span>{{ brandingState.icpRecord }}</span></div>
            <div v-if="supportEmailLabel" class="about-kv"><span>隐私与技术支持</span><span>{{ supportEmailLabel }}</span></div>
          </div>

          <h4>账号注销指引</h4>
          <p>
            您可随时在登录后前往<strong>「个人中心 → 账号安全与注销」</strong>通过密码验证自助永久注销账号（立即停用并匿名化个人资料，吊销全部登录令牌与会话），或在企业私有部署场景下联系所在企业系统管理员处理。
          </p>

          <div v-if="inHarmony" class="revoke-box">
            <div>
              <strong>撤回隐私政策同意</strong>
              <p class="revoke-desc">
                撤回后将立即清除本地登录态与缓存，停止联网能力，并重新返回首次启动隐私协议确认页。
              </p>
            </div>
            <el-button type="danger" plain size="small" @click="handleRevokeConsent">
              撤回同意
            </el-button>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>

    <template #footer>
      <div class="dialog-footer-bar">
        <span class="doc-meta">{{ companyLabel }}<template v-if="brandingState.icpRecord"> · {{ brandingState.icpRecord }}</template> · 内置离线完整条款</span>
        <el-button type="primary" @click="emit('update:modelValue', false)">我知道了</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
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
const brandName = computed(() => brandingState.productName || '稳骥 Pacer')
const companyLabel = computed(() => brandingState.companyName || brandingState.productName || '稳骥 Pacer')
const supportEmailLabel = computed(() => brandingState.supportEmail || '')

const permissionRows = [
  {
    name: 'ohos.permission.INTERNET（网络访问）',
    purpose: '仅在您同意本政策并主动登录官方或企业私有 Pacer 服务端时，用于工单提交、审批流转与受控数据库只读查询；本地离线 SQL 工作台无需联网。',
    required: '仅联机需要'
  }
]

const openExternal = async (url: string) => {
  if (isHarmonyRuntime()) {
    const ok = await openExternalViaHarmony(url)
    if (!ok) {
      ElMessage.info(`请访问：${url}`)
    }
    return
  }
  window.open(url, '_blank', 'noopener,noreferrer')
}

const handleRevokeConsent = async () => {
  try {
    await ElMessageBox.confirm(
      '撤回隐私政策同意后，将清除本机登录态与本地缓存并回到首次启动确认页面，是否继续？',
      '撤回隐私同意确认',
      {
        type: 'warning',
        confirmButtonText: '确认撤回',
        cancelButtonText: '取消'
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
