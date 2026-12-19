<template>
  <div class="login-wrapper">
    <!-- 顶栏微导航 -->
    <header class="top-nav-bar">
      <div class="nav-brand">
        <div class="nav-brand-logo" aria-hidden="true">骥</div>
        <span class="brand-title">{{ brandingState.productName }}</span>
        <el-tag v-if="inHarmony" size="small" effect="plain" type="primary" style="margin-left: 6px;">
          鸿蒙 PC 版
        </el-tag>
      </div>
      <div class="nav-right-actions" style="display: flex; align-items: center; gap: 10px;">
        <el-button size="small" plain type="primary" @click="router.push('/local-workbench')">
          本地 SQL 工作台（免登录）
        </el-button>
        <el-button v-if="inHarmony" size="small" plain @click="openServerDialog">
          节点：{{ currentServerHost }}
        </el-button>
        <el-button size="small" link @click="openComplianceDialog('privacy')">
          隐私政策与关于
        </el-button>
        <a v-if="!isHarmonyMode && brandingState.website" :href="brandingState.website" target="_blank" rel="noopener noreferrer" class="portal-link">官网</a>
      </div>
    </header>

    <!-- 主展示与登录双栏区域 -->
    <main class="login-main-stage">
      <!-- 左栏：产品定位与核心能力展台 -->
      <section class="hero-showcase-panel">
        <div class="hero-header">
          <h1 class="hero-headline">
            让每一次数据库变更<br />都可审、可控、可回溯
          </h1>
          <p class="hero-description">
            SQL 工单、AI 预检、分级审批与分批执行，在一个平台里完成。
          </p>
        </div>

        <!-- 4 大技术特性矩阵 -->
        <div class="feature-matrix-grid">
          <div class="feature-card">
            <div class="feature-info">
              <div class="feature-title">SQL 智能预检与安全网关</div>
              <div class="feature-desc">Dry-Run 影响行数深度推导比对，高危 DDL/DML 自动阻断与偏差告警</div>
            </div>
          </div>

          <div class="feature-card">
            <div class="feature-info">
              <div class="feature-title">动态多级排他审批流水线</div>
              <div class="feature-desc">业务初审、DBA 复核、安全终审，按规则自动分流</div>
            </div>
          </div>

          <div class="feature-card">
            <div class="feature-info">
              <div class="feature-title">灰度分批与定时窗口调度</div>
              <div class="feature-desc">低峰期自动流式下发，大批量 DML 平滑提交，杜绝长事务锁表与从库延迟</div>
            </div>
          </div>

          <div class="feature-card">
            <div class="feature-info">
              <div class="feature-title">全渠道消息与加急催办总线</div>
              <div class="feature-desc">企业微信工作消息、飞书富文本互动卡片、钉钉加急群通知多端即刻触达</div>
            </div>
          </div>
        </div>

        <!-- 多数据库支持生态徽章 -->
        <div class="db-ecosystem-footer">
          <span class="db-eco-label">支持引擎生态：</span>
          <div class="db-badges-wrap">
            <span class="db-badge">MySQL 8.0</span>
            <span class="db-badge">TiDB</span>
            <span class="db-badge">OceanBase</span>
            <span class="db-badge">达梦 DM8</span>
            <span class="db-badge">人大金仓 Kingbase</span>
            <span class="db-badge">openGauss</span>
            <span class="db-badge">Oracle</span>
          </div>
        </div>
      </section>

      <!-- 右栏：轻奢毛玻璃科技登录卡片 -->
      <section class="login-card-panel">
        <div class="login-card-glass">
          <div class="card-header">
            <div class="card-title-row">
              <h2 class="card-title">登录</h2>
            </div>
            <el-alert
              v-if="setupRequired"
              type="warning"
              :closable="false"
              show-icon
              title="首次使用：请先创建管理员账号"
              style="margin-top: 10px; cursor: pointer;"
              @click="setupDialogVisible = true"
            >
              <el-button link type="primary" @click.stop="setupDialogVisible = true">初始化管理员</el-button>
            </el-alert>
          </div>

          <!-- 定制胶囊式选项卡 (Segmented Pills) -->
          <div class="segmented-tabs-bar">
            <button
              class="tab-pill-btn"
              :class="{ active: activeTab === 'account' }"
              @click="handleTabChange('account')"
            >
              <el-icon><User /></el-icon>
              <span>账号密码</span>
            </button>
            <button
              v-if="brandingState.smsEnabled || isDev"
              class="tab-pill-btn"
              :class="{ active: activeTab === 'phone' }"
              @click="handleTabChange('phone')"
            >
              <el-icon><Iphone /></el-icon>
              <span>手机验证码</span>
            </button>
            <button
              v-if="!isHarmonyMode"
              class="tab-pill-btn"
              :class="{ active: activeTab === 'qrcode' }"
              @click="handleTabChange('qrcode')"
            >
              <el-icon><Cellphone /></el-icon>
              <span>APP 扫码</span>
            </button>
          </div>

          <!-- Tab 1: 账号密码登录 -->
          <div v-show="activeTab === 'account'" class="tab-content-fade">
            <el-form
              ref="accountFormRef"
              :model="accountForm"
              :rules="accountRules"
              label-position="top"
              class="custom-login-form"
            >
              <el-form-item label="登录凭证账号" prop="account">
                <el-input
                  v-model="accountForm.account"
                  :placeholder="isHarmonyMode ? '用户名 / 手机号 / 企业邮箱' : '用户名 / 手机号 / 企业邮箱 / 身份证号'"
                  clearable
                  size="large"
                  :prefix-icon="User"
                  class="tech-input"
                />
              </el-form-item>
              <el-form-item label="安全访问密码" prop="password">
                <el-input
                  v-model="accountForm.password"
                  type="password"
                  :placeholder="isDev ? '请输入密码（预置演练账号密码：123456）' : '请输入安全访问密码'"
                  show-password
                  size="large"
                  :prefix-icon="Lock"
                  class="tech-input"
                  @keyup.enter="handleAccountLogin"
                />
              </el-form-item>
              <el-form-item style="margin-top: 24px;">
                <el-button
                  type="primary"
                  class="tech-submit-btn"
                  size="large"
                  @click="handleAccountLogin"
                  :loading="loading"
                >
                  <span v-if="!loading">登录</span>
                  <span v-else>正在验证安全凭据...</span>
                </el-button>
              </el-form-item>

              <!-- F4: 企业单点登录 (LDAP/AD & OIDC 钉钉/企业微信/飞书) -->
              <div v-if="enterpriseProviders.ldapEnabled || enterpriseProviders.oidcEnabled" style="margin-top: 10px; display: flex; gap: 8px; flex-wrap: wrap;">
                <el-button v-if="enterpriseProviders.ldapEnabled" size="default" plain style="flex: 1;" @click="ldapDialogVisible = true">
                  LDAP / AD 域账号登录
                </el-button>
                <el-button v-if="enterpriseProviders.oidcEnabled" size="default" type="success" plain style="flex: 1;" @click="handleStartOidcLogin">
                  {{ enterpriseProviders.oidcDisplayName || '企业 OIDC 单点登录' }}
                </el-button>
              </div>
            </el-form>
          </div>

          <!-- F4: 2FA 双因素动态码校验弹窗 -->
          <el-dialog v-model="totpChallengeVisible" title="双因素身份验证 (2FA)" width="420px" append-to-body destroy-on-close>
            <p style="margin: 0 0 12px; font-size: 13px; color: var(--c-text-2);">
              您的账号已开启双因素认证，请输入身份验证器（Google / Microsoft Authenticator）上的 6 位动态验证码或一次性恢复码：
            </p>
            <el-input
              v-model="totpInputCode"
              placeholder="6 位动态码或 XXXXX-XXXXX 恢复码"
              size="large"
              @keyup.enter="handleSubmitTotpChallenge"
            />
            <template #footer>
              <el-button @click="totpChallengeVisible = false">取消</el-button>
              <el-button type="primary" :loading="loading" @click="handleSubmitTotpChallenge">验证并登录</el-button>
            </template>
          </el-dialog>

          <!-- F4: LDAP/AD 域账号登录弹窗 -->
          <el-dialog v-model="ldapDialogVisible" title="企业 LDAP / Active Directory 登录" width="420px" append-to-body destroy-on-close>
            <el-form label-position="top">
              <el-form-item label="域账号 / 邮箱" required>
                <el-input v-model="ldapForm.username" placeholder="例如 zhangsan" />
              </el-form-item>
              <el-form-item label="域密码" required>
                <el-input v-model="ldapForm.password" type="password" show-password @keyup.enter="handleLdapLogin" />
              </el-form-item>
            </el-form>
            <template #footer>
              <el-button @click="ldapDialogVisible = false">取消</el-button>
              <el-button type="primary" :loading="ldapLoading" @click="handleLdapLogin">认证并登录</el-button>
            </template>
          </el-dialog>

          <!-- Tab 2: 手机/邮箱验证码登录（仅在短信通道已配置或本地开发模式显示） -->
          <div v-if="brandingState.smsEnabled || isDev" v-show="activeTab === 'phone'" class="tab-content-fade">
            <el-form
              ref="phoneFormRef"
              :model="phoneForm"
              :rules="phoneRules"
              label-position="top"
              class="custom-login-form"
            >
              <el-form-item label="手机号码或企业邮箱" prop="phone">
                <el-input
                  v-model="phoneForm.phone"
                  placeholder="请输入 11 位手机号或企业邮箱"
                  clearable
                  size="large"
                  :prefix-icon="Iphone"
                  class="tech-input"
                />
              </el-form-item>
              <el-form-item label="动态短信验证码" prop="code">
                <div class="code-input-row">
                  <el-input
                    v-model="phoneForm.code"
                    placeholder="请输入 6 位验证码"
                    clearable
                    size="large"
                    :prefix-icon="Key"
                    maxlength="6"
                    class="tech-input code-flex-input"
                    @keyup.enter="handlePhoneLogin"
                  />
                  <el-button
                    type="primary"
                    plain
                    size="large"
                    class="send-code-btn"
                    :disabled="countdown > 0 || sendLoading"
                    :loading="sendLoading"
                    @click="handleSendCode"
                  >
                    {{ countdown > 0 ? `${countdown}s 重发` : '获取验证码' }}
                  </el-button>
                </div>
              </el-form-item>
              <el-form-item style="margin-top: 24px;">
                <el-button
                  type="primary"
                  class="tech-submit-btn"
                  size="large"
                  @click="handlePhoneLogin"
                  :loading="loading"
                >
                  <span v-if="!loading">快速验证并登入</span>
                  <span v-else>正在核实验证码...</span>
                </el-button>
              </el-form-item>
            </el-form>
          </div>

          <!-- Tab 3: APP 扫码登录 (企微/钉钉/飞书/统一SSO，鸿蒙 PC 版隐藏未启用的静态占位入口) -->
          <div v-if="!isHarmonyMode" v-show="activeTab === 'qrcode'" class="tab-content-fade">
            <div class="qr-login-container">
              <!-- 渠道选择器 -->
              <div class="qr-channel-selector">
                <div
                  v-for="ch in channels"
                  :key="ch.key"
                  class="channel-tab"
                  :class="{ active: currentChannel === ch.key }"
                  @click="switchChannel(ch.key)"
                >
                  <span class="ch-icon">{{ ch.icon }}</span>
                  <span class="ch-label">{{ ch.name }}</span>
                </div>
              </div>

              <!-- 二维码展示核心区 -->
              <div class="qr-card-wrapper">
                <div
                  class="qr-box"
                  :class="{ 'is-expired': qrInfo?.status === 'EXPIRED' }"
                  @click="qrInfo?.status === 'EXPIRED' && refreshQr()"
                >
                  <div class="qr-code-graphic" v-if="qrInfo">
                    <svg viewBox="0 0 100 100" class="qr-svg">
                      <rect x="0" y="0" width="100" height="100" fill="#ffffff" />
                      <!-- 定位角标 1 (左上) -->
                      <rect x="8" y="8" width="26" height="26" fill="#1e293b" rx="4" />
                      <rect x="13" y="13" width="16" height="16" fill="#ffffff" rx="2" />
                      <rect x="17" y="17" width="8" height="8" fill="#1e293b" rx="1" />

                      <!-- 定位角标 2 (右上) -->
                      <rect x="66" y="8" width="26" height="26" fill="#1e293b" rx="4" />
                      <rect x="71" y="13" width="16" height="16" fill="#ffffff" rx="2" />
                      <rect x="75" y="17" width="8" height="8" fill="#1e293b" rx="1" />

                      <!-- 定位角标 3 (左下) -->
                      <rect x="8" y="66" width="26" height="26" fill="#1e293b" rx="4" />
                      <rect x="13" y="71" width="16" height="16" fill="#ffffff" rx="2" />
                      <rect x="17" y="75" width="8" height="8" fill="#1e293b" rx="1" />

                      <!-- 数据矩阵点阵 -->
                      <circle cx="42" cy="12" r="3" fill="#3b82f6" />
                      <circle cx="50" cy="18" r="3" fill="#1e293b" />
                      <circle cx="40" cy="28" r="3" fill="#1e293b" />
                      <circle cx="55" cy="30" r="3" fill="#3b82f6" />
                      <circle cx="15" cy="45" r="3" fill="#1e293b" />
                      <circle cx="26" cy="48" r="3" fill="#3b82f6" />
                      <circle cx="38" cy="42" r="3" fill="#1e293b" />
                      <circle cx="50" cy="50" r="4" fill="#2563eb" />
                      <circle cx="62" cy="42" r="3" fill="#1e293b" />
                      <circle cx="75" cy="48" r="3" fill="#3b82f6" />
                      <circle cx="85" cy="45" r="3" fill="#1e293b" />
                      <circle cx="42" cy="62" r="3" fill="#1e293b" />
                      <circle cx="55" cy="70" r="3" fill="#3b82f6" />
                      <circle cx="68" cy="72" r="3" fill="#1e293b" />
                      <circle cx="82" cy="65" r="3" fill="#1e293b" />
                      <circle cx="72" cy="85" r="3" fill="#3b82f6" />
                      <circle cx="85" cy="82" r="3" fill="#1e293b" />
                      <circle cx="45" cy="85" r="3" fill="#1e293b" />
                    </svg>
                    <div class="qr-center-logo">
                      <span>{{ getChannelIcon(currentChannel) }}</span>
                    </div>
                  </div>

                  <!-- 过期遮罩 -->
                  <div class="qr-mask expired-mask" v-if="qrInfo?.status === 'EXPIRED'">
                    <el-icon :size="28"><Refresh /></el-icon>
                    <span class="mask-text">二维码已失效</span>
                    <span class="mask-sub">点击即刻刷新</span>
                  </div>

                  <!-- 扫码成功待确认遮罩 -->
                  <div class="qr-mask scanned-mask" v-else-if="qrInfo?.status === 'SCANNED'">
                    <el-icon :size="32"><Check /></el-icon>
                    <span class="mask-text">手机端已识别</span>
                    <span class="mask-sub">请在移动终端点击确认授权</span>
                  </div>
                </div>

                <!-- 状态提示与有效倒计时 -->
                <div class="qr-status-info">
                  <div class="qr-tip-text">
                    请打开 <b>{{ getChannelName(currentChannel) }}</b> 扫一扫
                  </div>
                  <div class="qr-expire-tag" v-if="qrInfo && qrInfo.status === 'WAITING'">
                    有效时间剩余：<b>{{ qrRemainSeconds }}s</b>
                  </div>
                </div>

                <!-- 会话授权码可直接在移动端录入 -->
                <div v-if="qrInfo && qrInfo.qrKey" style="margin-top: 10px; display: flex; align-items: center; justify-content: center; gap: 8px; font-size: 11.5px; background: rgba(30,41,59,0.06); padding: 5px 12px; border-radius: 6px;">
                  <span style="color: var(--c-text-3);">授权密钥:</span>
                  <code style="font-weight: bold; color: var(--c-accent); font-family: monospace; font-size: 12px;">{{ qrInfo.qrKey }}</code>
                  <el-button link type="primary" size="small" @click="copyQrKey(qrInfo.qrKey)" style="font-size: 11px; padding: 0 4px;">复制</el-button>
                </div>

                <!-- 测试模拟扫码授权按钮（仅开发环境可见） -->
                <div v-if="isDev" class="mock-scan-area">
                  <el-button
                    type="success"
                    size="small"
                    plain
                    :icon="Cellphone"
                    :loading="mockScanLoading"
                    @click="handleMockScanConfirm"
                    class="mock-btn"
                  >
                    一键模拟手机扫码确认
                  </el-button>
                </div>
              </div>
            </div>
          </div>

          <!-- 精致快速演练账号选择栏 (Horizontal Role Pills，仅开发环境可见) -->
          <div v-if="isDev" class="fast-account-strip">
            <div class="strip-header">
              <span class="strip-title">演示账号</span>
              <span class="strip-hint">点击填入</span>
            </div>
            <div class="role-chips-grid">
              <button
                type="button"
                class="role-chip"
                :class="{ active: selectedRoleKey === 'admin' }"
                @click="fillTestRole('admin', 'testadmin1', '123456')"
              >
                <span class="role-label">超级管理员</span>
              </button>
              <button
                type="button"
                class="role-chip"
                :class="{ active: selectedRoleKey === 'lead' }"
                @click="fillTestRole('lead', 'testadmin2', '123456')"
              >
                <span class="role-label">开发组长</span>
              </button>
              <button
                type="button"
                class="role-chip"
                :class="{ active: selectedRoleKey === 'dba' }"
                @click="fillTestRole('dba', 'testadmin3', '123456')"
              >
                <span class="role-label">核心 DBA</span>
              </button>
              <button
                type="button"
                class="role-chip"
                :class="{ active: selectedRoleKey === 'audit' }"
                @click="fillTestRole('audit', 'test_auditor', '123456')"
              >
                <span class="role-label">安全合规官</span>
              </button>
              <button
                type="button"
                class="role-chip"
                :class="{ active: selectedRoleKey === 'dev' }"
                @click="fillTestRole('dev', 'test_dev', '123456')"
              >
                <span class="role-label">开发工程师</span>
              </button>
            </div>
          </div>

          <!-- 底部辅助功能：注册新账号（仅管理员开启自助注册时显示，B15） -->
          <div v-if="brandingState.allowSelfRegister" class="card-footer-actions">
            <span class="footer-hint">还没有账号？</span>
            <el-button link type="primary" class="register-link" @click="registerDialogVisible = true">
              申请注册
            </el-button>
          </div>

        </div>
      </section>
    </main>

    <!-- 页脚版权信息 -->
    <footer class="bottom-copyright-bar">
      <span>© {{ new Date().getFullYear() }} {{ brandingState.productName }}</span>
      <span v-if="brandingState.companyName && brandingState.companyName !== brandingState.productName"> · {{ brandingState.companyName }}</span>
    </footer>

    <!-- 用户多渠道注册弹窗 -->
    <el-dialog
      title="申请注册新账号 (User Registration)"
      v-model="registerDialogVisible"
      width="540px"
      destroy-on-close
      class="custom-register-dialog"
    >
      <el-alert
        :title="
          isHarmonyMode
            ? '说明：请填写您的真实姓名、登录账号/邮箱/手机号与归属业务组，我们遵循最小必要原则收集信息'
            : '重要说明：姓名必填，系统支持同名同姓智能消歧（将自动匹配显示身份证后6位/手机尾号）'
        "
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 18px;"
      />

      <el-form
        ref="registerFormRef"
        :model="registerForm"
        :rules="registerRules"
        label-width="110px"
      >
        <el-form-item label="真实姓名" prop="realName">
          <el-input v-model="registerForm.realName" placeholder="必填，如：张伟、李明" />
        </el-form-item>

        <el-form-item label="注册认证方式" prop="registerType">
          <el-radio-group v-model="registerForm.registerType">
            <el-radio value="ACCOUNT">自定义账号</el-radio>
            <el-radio v-if="brandingState.smsEnabled || isDev" value="PHONE">手机号注册</el-radio>
            <el-radio value="EMAIL">企业邮箱注册</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-form-item label="登录用户名" prop="username" v-if="registerForm.registerType === 'ACCOUNT'">
          <el-input v-model="registerForm.username" placeholder="请输入账号名（字母数字下划线组合）" />
        </el-form-item>

        <el-form-item label="手机号码" prop="phone" :required="registerForm.registerType === 'PHONE'">
          <el-input v-model="registerForm.phone" placeholder="请输入 11 位有效手机号" maxlength="11" />
        </el-form-item>

        <el-form-item label="企业工作邮箱" prop="email" :required="registerForm.registerType === 'EMAIL'">
          <el-input v-model="registerForm.email" placeholder="如：user@company.com" />
        </el-form-item>

        <el-form-item label="邮箱验证码" prop="code" v-if="registerForm.registerType === 'EMAIL'">
          <div style="display: flex; gap: 10px; width: 100%;">
            <el-input v-model="registerForm.code" placeholder="请输入 6 位邮箱验证码" maxlength="6" style="flex: 1;" />
            <el-button
              type="primary"
              plain
              :disabled="emailCountdown > 0 || sendEmailLoading"
              :loading="sendEmailLoading"
              @click="handleSendEmailCode"
            >
              {{ emailCountdown > 0 ? `${emailCountdown}s 重发` : '获取验证码' }}
            </el-button>
          </div>
        </el-form-item>

        <el-form-item v-if="!isHarmonyMode" label="身份证号" prop="idCard">
          <el-input v-model="registerForm.idCard" placeholder="选填，用于重名消歧识别（后6位展示）" maxlength="18" />
        </el-form-item>

        <el-form-item label="归属业务组" prop="resourceGroups">
          <el-select
            v-model="registerForm.resourceGroups"
            multiple
            collapse-tags
            collapse-tags-tooltip
            style="width: 100%;"
            placeholder="请选择归属业务资源组（支持多选）"
          >
            <el-option label="默认核心业务资源组" value="默认核心业务资源组" />
          </el-select>
        </el-form-item>

        <el-form-item label="申请初始角色" prop="role">
          <el-select v-model="registerForm.role" style="width: 100%;">
            <el-option label="DEV - 开发工程师 (工单申请与SQL查询)" value="DEV" />
            <el-option label="DEV_LEAD - 开发组长 (初审审批人)" value="DEV_LEAD" />
            <el-option label="DBA - 数据库管理员 (安全复审与执行调度)" value="DBA" />
            <el-option label="AUDITOR - 安全审计员 (全量合规审计)" value="AUDITOR" />
          </el-select>
        </el-form-item>

        <el-form-item label="设置密码" prop="password">
          <el-input v-model="registerForm.password" type="password" placeholder="请输入不少于 6 位安全密码" show-password />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="registerDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="registerLoading" @click="handleRegisterSubmit">
          立即提交并登入系统
        </el-button>
      </template>
    </el-dialog>

    <!-- 鸿蒙 PC 服务端节点配置弹窗 -->
    <el-dialog
      v-model="serverDialogVisible"
      :title="`配置 ${brandingState.productName} 服务端地址`"
      width="500px"
      destroy-on-close
    >
      <el-form label-position="top">
        <el-form-item label="服务端地址（企业私有部署节点或云端节点）">
          <el-input
            v-model="serverOriginInput"
            placeholder="https://pacer.company.com"
            clearable
          />
          <div style="font-size: 12px; color: #64748b; margin-top: 6px; line-height: 1.5;">
            公网节点强制要求 HTTPS 加密通信，企业内网私有部署支持填写内网地址。
          </div>
          <div v-if="serverTestStatus" style="margin-top: 10px;">
            <el-alert
              :title="serverTestStatus.message"
              :type="serverTestStatus.ok ? 'success' : 'error'"
              :closable="false"
              show-icon
            />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :loading="serverTesting" @click="testServerOrigin">测试连通性</el-button>
        <el-button @click="resetDefaultServer">恢复默认节点</el-button>
        <el-button @click="serverDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="saveServerOrigin">保存并应用</el-button>
      </template>
    </el-dialog>

    <!-- 首次安装：初始化第一个管理员 -->
    <el-dialog
      v-model="setupDialogVisible"
      title="初始化管理员"
      width="480px"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="系统还没有管理员账号"
        description="安装口令打印在后端启动日志里，也保存在数据目录的 setup-token 文件中。创建成功后口令立即失效。"
        style="margin-bottom: 16px;"
      />
      <el-form ref="setupFormRef" :model="setupForm" :rules="setupRules" label-position="top">
        <el-form-item label="安装口令" prop="setupToken">
          <el-input v-model="setupForm.setupToken" placeholder="XXXX-XXXX-XXXX-XXXX" clearable />
        </el-form-item>
        <el-form-item label="管理员用户名" prop="username">
          <el-input v-model="setupForm.username" placeholder="字母开头，3~32 位" clearable />
        </el-form-item>
        <el-form-item label="姓名" prop="realName">
          <el-input v-model="setupForm.realName" placeholder="可选" clearable />
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="setupForm.email" placeholder="可选，用于找回密码与通知" clearable />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input v-model="setupForm.password" type="password" show-password placeholder="至少 10 位，含大小写字母、数字、符号中的三类" />
        </el-form-item>
        <el-form-item label="确认密码" prop="confirmPassword">
          <el-input v-model="setupForm.confirmPassword" type="password" show-password />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="setupDialogVisible = false">稍后</el-button>
        <el-button type="primary" :loading="setupLoading" @click="handleSetupSubmit">创建管理员</el-button>
      </template>
    </el-dialog>

    <HarmonyComplianceDialog v-model="complianceVisible" :initial-tab="complianceTab" />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import { User, Lock, Iphone, Key, Refresh, Check, Cellphone } from '@element-plus/icons-vue'
import request from '../utils/request'
import { brandingState, loadPublicConfig } from '../utils/branding'
import {
  encryptPasswordForSubmit,
  fetchAuthCryptoConfig,
  resetAuthCryptoConfigCache
} from '../utils/authCrypto'
import HarmonyComplianceDialog from '../components/HarmonyComplianceDialog.vue'
import {
  DEFAULT_HARMONY_SERVER_ORIGIN,
  consumePendingOpenFileViaHarmony,
  getHarmonyServerOrigin,
  isHarmonyBuildMode,
  isHarmonyRuntime,
  normalizeServerOrigin,
  probeServerHealthViaHarmony,
  setHarmonyServerOrigin
} from '../utils/harmony'
import {
  EXPLICIT_LOGOUT_KEY,
  consumeSsoTokenFromUrl,
  isJwtTokenNotExpired,
  useUserStore,
} from '../store/user'

const isDev = import.meta.env.DEV
const inHarmony = computed(() => isHarmonyRuntime())
const isHarmonyMode = computed(() => isHarmonyBuildMode())
const serverDialogVisible = ref(false)
const serverOriginInput = ref(getHarmonyServerOrigin())
const currentServerOrigin = ref(getHarmonyServerOrigin())
const serverTesting = ref(false)
const serverTestStatus = ref<{ ok: boolean; message: string } | null>(null)
const currentServerHost = computed(() => {
  try {
    return new URL(currentServerOrigin.value).host
  } catch {
    return 'fwpt.cn'
  }
})
const complianceVisible = ref(false)
const complianceTab = ref<'privacy' | 'terms' | 'about'>('privacy')

const openComplianceDialog = (tab: 'privacy' | 'terms' | 'about') => {
  complianceTab.value = tab
  complianceVisible.value = true
}

const openServerDialog = () => {
  serverOriginInput.value = currentServerOrigin.value
  serverTestStatus.value = null
  serverDialogVisible.value = true
}

const resetDefaultServer = () => {
  serverOriginInput.value = DEFAULT_HARMONY_SERVER_ORIGIN
  serverTestStatus.value = null
}

const testServerOrigin = async () => {
  const checked = normalizeServerOrigin(serverOriginInput.value)
  if (!checked.ok) {
    serverTestStatus.value = { ok: false, message: checked.message }
    return
  }
  serverTesting.value = true
  serverTestStatus.value = null
  const startMs = Date.now()
  try {
    const probeUrl = `${checked.origin}/pacer/api/v1/auth/health`
    if (isHarmonyRuntime()) {
      const res = await probeServerHealthViaHarmony(checked.origin)
      const costMs = Date.now() - startMs
      let body: any = null
      try {
        body = res.body ? JSON.parse(res.body) : null
      } catch {
        body = null
      }
      const isHealthy =
        res.status === 200 &&
        body?.data?.status === 'UP' &&
        body?.data?.service === 'wmdb-backend'
      if (isHealthy) {
        serverTestStatus.value = {
          ok: true,
          message: `连接成功（HTTP 200 · wmdb-backend，耗时 ${costMs} ms）：${checked.origin}`
        }
      } else {
        serverTestStatus.value = {
          ok: false,
          message:
            res.error ||
            `目标地址不是有效的稳骥 PacerSQL 服务端（HTTP ${res.status || 0}）`
        }
      }
    } else {
      const controller = new AbortController()
      const timeoutId = window.setTimeout(() => controller.abort(), 8000)
      try {
        const resp = await fetch(probeUrl, {
          method: 'GET',
          headers: { Accept: 'application/json' },
          signal: controller.signal
        })
        const costMs = Date.now() - startMs
        let body: any = null
        try {
          body = await resp.json()
        } catch {
          body = null
        }
        const isHealthy =
          resp.status === 200 &&
          body?.data?.status === 'UP' &&
          body?.data?.service === 'wmdb-backend'
        serverTestStatus.value = isHealthy
          ? {
              ok: true,
              message: `连接成功（HTTP 200 · wmdb-backend，耗时 ${costMs} ms）：${checked.origin}`
            }
          : {
              ok: false,
              message: `目标地址不是有效的稳骥 PacerSQL 服务端（HTTP ${resp.status}）`
            }
      } finally {
        clearTimeout(timeoutId)
      }
    }
  } catch (err: any) {
    const isAbort = err?.name === 'AbortError'
    serverTestStatus.value = {
      ok: false,
      message: isAbort
        ? '连接超时（>8s），请检查服务端地址与网络连通性'
        : err?.message || '无法连接到目标服务端，请检查网络或证书配置'
    }
  } finally {
    serverTesting.value = false
  }
}

const saveServerOrigin = () => {
  const res = setHarmonyServerOrigin(serverOriginInput.value)
  if (!res.ok) {
    ElMessage.error(res.message)
    return
  }
  currentServerOrigin.value = res.origin
  resetAuthCryptoConfigCache()
  void fetchAuthCryptoConfig(true)
  serverDialogVisible.value = false
  ElMessage.success(`服务端节点已切换为 ${res.origin}`)
}

const router = useRouter()
const userStore = useUserStore()

const activeTab = ref<'account' | 'phone' | 'qrcode'>('account')
const loading = ref(false)
const sendLoading = ref(false)
const countdown = ref(0)
let timer: number | null = null
let ssoRedirectTimer: number | null = null

// 快速角色体验选中的 key
const selectedRoleKey = ref('admin')

// 账号密码表单（仅开发环境预填演练账号）
const accountFormRef = ref<FormInstance>()
const accountForm = reactive({
  account: isDev ? 'testadmin1' : '',
  password: isDev ? '123456' : ''
})

const accountRules = reactive<FormRules>({
  account: [
    { required: true, message: '请输入用户名、手机号、邮箱或身份证号', trigger: 'blur' }
  ],
  password: [
    { required: true, message: '请输入登录密码', trigger: 'blur' },
    { min: 6, message: '密码长度不能小于6位', trigger: 'blur' }
  ]
})

// 验证码登录表单
const phoneFormRef = ref<FormInstance>()
const phoneForm = reactive({
  phone: '',
  code: ''
})

const phoneRules = reactive<FormRules>({
  phone: [
    { required: true, message: '请输入手机号或邮箱', trigger: 'blur' }
  ],
  code: [
    { required: true, message: '请输入6位验证码', trigger: 'blur' },
    { len: 6, message: '验证码为6位', trigger: 'blur' }
  ]
})

// 扫码登录相关
const channels = [
  { key: 'PACER_APP', name: '稳骥移动端', icon: '📱' },
  { key: 'WECOM', name: '企业微信', icon: '💼' },
  { key: 'DINGTALK', name: '阿里钉钉', icon: '📌' },
  { key: 'FEISHU', name: '字节飞书', icon: '🕊️' },
  { key: 'SSO', name: '统一 SSO', icon: '🌐' }
]
const currentChannel = ref('PACER_APP')
const qrInfo = ref<any>(null)
const qrRemainSeconds = ref(180)
const mockScanLoading = ref(false)
let qrPollTimer: number | null = null
let qrCountdownTimer: number | null = null

const getChannelName = (key: string) => {
  const c = channels.find(item => item.key === key)
  return c ? c.name : '移动端 APP'
}

const getChannelIcon = (key: string) => {
  const c = channels.find(item => item.key === key)
  return c ? c.icon : '📱'
}

const copyQrKey = async (key: string) => {
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      await navigator.clipboard.writeText(key)
      ElMessage.success('授权码已复制，可在移动审批端粘贴快速授权')
      return
    }
  } catch {
    // fall through to execCommand fallback
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = key
    ta.setAttribute('readonly', 'readonly')
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const copied = document.execCommand('copy')
    document.body.removeChild(ta)
    if (copied) {
      ElMessage.success('授权码已复制，可在移动审批端粘贴快速授权')
      return
    }
  } catch {
    // fall through
  }
  ElMessage.warning('当前环境不支持自动复制，请手动选择上方授权密钥复制')
}

// 统一登录成功后角色路由分发
const handleLoginSuccess = async (token: string, welcomeMsg?: string) => {
  try { sessionStorage.removeItem(EXPLICIT_LOGOUT_KEY) } catch {}
  if (welcomeMsg) {
    ElMessage.success(welcomeMsg)
  } else {
    ElMessage.success('凭据校验通过，欢迎进入系统！')
  }
  userStore.token = token
  userStore.userInfoAttempted = false
  localStorage.setItem('wmdb_token', token)
  await userStore.fetchUserInfo()

  // 只有超级管理员才跳转平台总览 (/dashboard)，其他角色默认跳转新建工单 (/ticket-create)
  if (userStore.isAdmin || userStore.userRole?.toUpperCase() === 'ADMIN' || userStore.userRole?.toUpperCase() === 'ROLE_ADMIN') {
    router.push('/dashboard')
  } else {
    router.push('/ticket-create')
  }
}

const handleTabChange = (tabName: 'account' | 'phone' | 'qrcode') => {
  if (isHarmonyMode.value && tabName === 'qrcode') return
  activeTab.value = tabName
  if (tabName === 'qrcode') {
    refreshQr()
  } else {
    stopQrPolling()
  }
}

const switchChannel = (key: string) => {
  currentChannel.value = key
  refreshQr()
}

const refreshQr = async () => {
  stopQrPolling()
  try {
    const res: any = await request.post(`/v1/auth/qr/generate?channel=${currentChannel.value}`)
    qrInfo.value = res.data
    qrRemainSeconds.value = res.data?.expireSeconds || 180

    // 启动状态轮询与倒计时
    startQrPolling(res.data.qrKey)
  } catch (e) {
    ElMessage.error('生成二维码失败')
  }
}

const startQrPolling = (qrKey: string) => {
  stopQrPolling()

  // 1s 倒计时
  qrCountdownTimer = window.setInterval(() => {
    if (qrRemainSeconds.value > 0) {
      qrRemainSeconds.value--
    } else {
      if (qrInfo.value) qrInfo.value.status = 'EXPIRED'
      stopQrPolling()
    }
  }, 1000)

  // 2s 轮询状态
  qrPollTimer = window.setInterval(async () => {
    try {
      const res: any = await request.get('/v1/auth/qr/status', { params: { qrKey } })
      const data = res.data
      if (data) {
        qrInfo.value.status = data.status
        qrInfo.value.statusMsg = data.statusMsg

        if (data.status === 'CONFIRMED' && data.token) {
          stopQrPolling()
          await handleLoginSuccess(data.token, `扫码授权成功，欢迎【${data.user?.displayName || '用户'}】`)
        } else if (data.status === 'EXPIRED') {
          stopQrPolling()
        }
      }
    } catch (err) {
      // ignore
    }
  }, 2000)
}

const stopQrPolling = () => {
  if (qrPollTimer) {
    clearInterval(qrPollTimer)
    qrPollTimer = null
  }
  if (qrCountdownTimer) {
    clearInterval(qrCountdownTimer)
    qrCountdownTimer = null
  }
}

// 模拟扫码授权（仅开发环境可用）
const handleMockScanConfirm = async () => {
  if (!isDev) return
  if (!qrInfo.value || !qrInfo.value.qrKey) return
  mockScanLoading.value = true
  try {
    const res: any = await request.post('/v1/auth/qr/mock-scan', {
      qrKey: qrInfo.value.qrKey,
      account: 'testadmin1'
    })
    const data = res.data
    if (data && data.token) {
      await handleLoginSuccess(data.token, `模拟扫码授权成功：${data.user?.displayName || '管理员'}`)
    }
  } catch (error: any) {
    ElMessage.error(error.message || '模拟扫码失败')
  } finally {
    mockScanLoading.value = false
  }
}

// F4: 企业单点登录 (LDAP/AD & OIDC) 与 2FA 状态
const totpChallengeVisible = ref(false)
const totpInputCode = ref('')
const ldapDialogVisible = ref(false)
const ldapLoading = ref(false)
const ldapForm = reactive({ username: '', password: '' })
const enterpriseProviders = reactive({
  ldapEnabled: false,
  oidcEnabled: false,
  oidcProvider: '',
  oidcDisplayName: ''
})

const loadEnterpriseProviders = async () => {
  try {
    const res: any = await request.get('/v1/auth/enterprise/providers', { silentError: true } as any)
    if (res.data) Object.assign(enterpriseProviders, res.data)
  } catch {}
}

const handleSubmitTotpChallenge = async () => {
  if (!totpInputCode.value.trim()) {
    ElMessage.warning('请输入 6 位动态码或应急恢复码')
    return
  }
  await handleAccountLogin()
}

const handleLdapLogin = async () => {
  if (!ldapForm.username.trim() || !ldapForm.password) {
    ElMessage.warning('请输入域账号和密码')
    return
  }
  ldapLoading.value = true
  try {
    const res: any = await request.post('/v1/auth/ldap/login', {
      username: ldapForm.username.trim(),
      password: ldapForm.password
    })
    if (res.data?.token) {
      ldapDialogVisible.value = false
      await handleLoginSuccess(res.data.token, 'LDAP/AD 企业目录认证成功')
    }
  } finally {
    ldapLoading.value = false
  }
}

const handleStartOidcLogin = async () => {
  try {
    const res: any = await request.get('/v1/auth/oidc/authorize')
    if (res.data?.authorizeUrl) {
      window.location.href = res.data.authorizeUrl
    }
  } catch (err: any) {
    if (!err?.__toastShown) ElMessage.error(err?.response?.data?.message || '发起 OIDC 登录失败')
  }
}

// 账号密码登录
const handleAccountLogin = async () => {
  if (!accountFormRef.value) return
  await accountFormRef.value.validate(async (valid) => {
    if (!valid) return
    loading.value = true
    try {
      let encryptedPassword: string
      try {
        encryptedPassword = await encryptPasswordForSubmit(accountForm.password)
      } catch (e: any) {
        console.error('SM2 encryption failed:', e)
        ElMessage.error(e?.message || '密码安全加密失败，已中止登录，请刷新页面重试')
        return
      }

      const payload: Record<string, any> = {
        loginType: 'ACCOUNT_PASSWORD',
        account: accountForm.account.trim(),
        password: encryptedPassword
      }
      if (totpInputCode.value.trim()) {
        payload.totpCode = totpInputCode.value.trim()
      }

      const response: any = await request.post('/v1/auth/login', payload)
      if (response.data?.requires2fa) {
        totpInputCode.value = ''
        totpChallengeVisible.value = true
        return
      }
      totpChallengeVisible.value = false
      totpInputCode.value = ''
      const token = response.data.token
      await handleLoginSuccess(token)
    } catch (error: any) {
      // handled
    } finally {
      loading.value = false
    }
  })
}

// 发送短信/邮箱验证码
const handleSendCode = async () => {
  if (!phoneForm.phone) {
    ElMessage.warning('请先输入手机号或企业邮箱')
    return
  }

  sendLoading.value = true
  try {
    const target = phoneForm.phone.trim()
    const isEmail = target.includes('@')
    const url = isEmail ? '/v1/auth/send-email-code' : '/v1/auth/send-code'
    const body = isEmail ? { email: target } : { phone: target }

    const res: any = await request.post(url, body)
    const code = res.data?.code
    ElMessage.success(code && isDev ? `安全验证码已发送（测试码：${code}）` : '安全验证码已发送，请查收')

    if (timer) {
      clearInterval(timer)
      timer = null
    }
    countdown.value = 60
    timer = window.setInterval(() => {
      countdown.value--
      if (countdown.value <= 0) {
        if (timer) clearInterval(timer)
        timer = null
      }
    }, 1000)
  } catch (error: any) {
    ElMessage.error(error.message || '发送验证码失败')
  } finally {
    sendLoading.value = false
  }
}

// 验证码快速登录 (手机/企业邮箱)
const handlePhoneLogin = async () => {
  if (!phoneFormRef.value) return
  await phoneFormRef.value.validate(async (valid) => {
    if (!valid) return
    loading.value = true
    try {
      const target = phoneForm.phone.trim()
      const payload: any = {
        loginType: 'PHONE_CODE',
        phone: target,
        code: phoneForm.code.trim()
      }
      if (target.includes('@')) {
        payload.email = target
        payload.account = target
      }

      const response: any = await request.post('/v1/auth/login', payload)
      const token = response.data.token
      await handleLoginSuccess(token)
    } catch (error: any) {
      // handled
    } finally {
      loading.value = false
    }
  })
}

// 多渠道自主注册
const registerDialogVisible = ref(false)
const registerLoading = ref(false)
const sendEmailLoading = ref(false)
const emailCountdown = ref(0)
let emailTimer: number | null = null

const registerFormRef = ref<FormInstance>()
const registerForm = reactive({
  registerType: 'ACCOUNT',
  username: '',
  realName: '',
  idCard: '',
  phone: '',
  email: '',
  code: '',
  resourceGroups: ['默认核心业务资源组'],
  role: 'DEV',
  password: ''
})

const registerRules = reactive<FormRules>({
  realName: [
    { required: true, message: '真实姓名必填（用于身份辨识与同名消歧）', trigger: 'blur' }
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, message: '密码不能少于6位', trigger: 'blur' }
  ]
})

const handleSendEmailCode = async () => {
  if (!registerForm.email || !/^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/.test(registerForm.email.trim())) {
    ElMessage.warning('请输入有效的企业电子邮箱')
    return
  }
  sendEmailLoading.value = true
  try {
    const res: any = await request.post('/v1/auth/send-email-code', { email: registerForm.email.trim() })
    const code = res.data?.code
    ElMessage.success(code && isDev ? `安全验证码已发送至邮箱（测试码：${code}）` : '安全验证码已发送至邮箱，请查收')
    if (emailTimer) {
      clearInterval(emailTimer)
      emailTimer = null
    }
    emailCountdown.value = 60
    emailTimer = window.setInterval(() => {
      emailCountdown.value--
      if (emailCountdown.value <= 0) {
        if (emailTimer) clearInterval(emailTimer)
        emailTimer = null
      }
    }, 1000)
  } catch (error: any) {
    ElMessage.error(error.message || '发送邮箱验证码失败')
  } finally {
    sendEmailLoading.value = false
  }
}

const handleRegisterSubmit = async () => {
  if (!registerFormRef.value) return
  await registerFormRef.value.validate(async (valid) => {
    if (!valid) return
    registerLoading.value = true
    try {
      const encryptedPassword = await encryptPasswordForSubmit(registerForm.password)
      const payload = {
        ...registerForm,
        idCard: isHarmonyMode.value ? '' : registerForm.idCard,
        password: encryptedPassword,
        resourceGroup: (registerForm.resourceGroups || []).join(', ')
      }
      const res: any = await request.post('/v1/auth/register', payload)
      const token = res.data?.token
      if (token) {
        registerDialogVisible.value = false
        await handleLoginSuccess(token, `账号注册成功！已为【${registerForm.realName}】自动登入系统`)
      }
    } catch (error: any) {
      if (!error?.__toastShown) {
        ElMessage.error(error.message || '注册失败')
      }
    } finally {
      registerLoading.value = false
    }
  })
}

// 快速填入演练角色账号（仅开发环境可用）
const fillTestRole = (key: string, account: string, pass: string) => {
  if (!isDev) return
  selectedRoleKey.value = key
  activeTab.value = 'account'
  accountForm.account = account
  accountForm.password = pass
  ElMessage.info({
    message: `已自动填入角色凭据，点击「登录控制台」即可登入`,
    duration: 2000
  })
}

// ===== 首次安装：初始化管理员 =====
const setupRequired = ref(false)
const setupDialogVisible = ref(false)
const setupLoading = ref(false)
const setupFormRef = ref<FormInstance>()
const setupForm = reactive({
  setupToken: '',
  username: 'admin',
  realName: '',
  email: '',
  password: '',
  confirmPassword: ''
})
const setupRules: FormRules = {
  setupToken: [{ required: true, message: '请输入安装口令', trigger: 'blur' }],
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
    { pattern: /^[a-zA-Z][a-zA-Z0-9_.-]{2,31}$/, message: '字母开头，仅含字母、数字、下划线、点或连字符，3~32 位', trigger: 'blur' }
  ],
  email: [{ type: 'email', message: '邮箱格式不正确', trigger: 'blur' }],
  password: [
    { required: true, message: '请设置密码', trigger: 'blur' },
    { min: 10, message: '至少 10 位', trigger: 'blur' }
  ],
  confirmPassword: [
    {
      validator: (_rule: any, value: string, callback: (e?: Error) => void) => {
        if (value !== setupForm.password) callback(new Error('两次输入的密码不一致'))
        else callback()
      },
      trigger: 'blur'
    }
  ]
}

const checkSetupStatus = async () => {
  try {
    const res: any = await request.get('/v1/setup/status', { silentError: true } as any)
    setupRequired.value = Boolean(res?.data?.setupRequired)
    if (setupRequired.value) setupDialogVisible.value = true
  } catch {
    setupRequired.value = false
  }
}

const handleSetupSubmit = async () => {
  if (!setupFormRef.value) return
  await setupFormRef.value.validate(async (valid) => {
    if (!valid) return
    setupLoading.value = true
    try {
      const encryptedPassword = await encryptPasswordForSubmit(setupForm.password)
      const res: any = await request.post('/v1/setup/init-admin', {
        setupToken: setupForm.setupToken.trim(),
        username: setupForm.username.trim(),
        realName: setupForm.realName.trim(),
        email: setupForm.email.trim(),
        password: encryptedPassword
      })
      ElMessage.success(res?.data?.message || '管理员已创建，请登录')
      setupDialogVisible.value = false
      setupRequired.value = false
      activeTab.value = 'account'
      accountForm.account = setupForm.username.trim()
      accountForm.password = ''
    } catch (error: any) {
      if (!error?.__toastShown) {
        ElMessage.error(error?.message || '初始化失败')
      }
    } finally {
      setupLoading.value = false
    }
  })
}

onMounted(async () => {
  // 0. 若通过鸿蒙 PC 文件关联直接打开了 .sql/.md 文件，自动进入本地 SQL 工作台打开该文件
  if (isHarmonyRuntime()) {
    const pendingFile = consumePendingOpenFileViaHarmony()
    if (pendingFile && (pendingFile.ok === false || pendingFile.error)) {
      ElMessage.error(pendingFile.error || '打开本地 SQL 文件失败')
    } else if (pendingFile && typeof pendingFile.content === 'string') {
      // 将待打开文件暂存到 sessionStorage 给 LocalSqlWorkbench 使用，避免重复消费丢失
      try {
        sessionStorage.setItem('pacer_pending_open_file', JSON.stringify(pendingFile))
      } catch {}
      router.replace('/local-workbench')
      return
    }
  }

  // 动态预取当前服务端节点的公开品牌/注册/短信/SM2 加密/企业 SSO 配置
  void loadPublicConfig(true)
  void fetchAuthCryptoConfig(true)
  void checkSetupStatus()
  void loadEnterpriseProviders()

  // F4: 处理 OIDC 单点登录回调 (?code=...&state=...)
  const urlParams = new URLSearchParams(window.location.search)
  const oidcCode = urlParams.get('code')
  const oidcState = urlParams.get('state')
  if (oidcCode && oidcState) {
    try {
      const cbRes: any = await request.post('/v1/auth/oidc/callback', { code: oidcCode, state: oidcState })
      if (cbRes.data?.token) {
        window.history.replaceState({}, document.title, window.location.pathname)
        await handleLoginSuccess(cbRes.data.token, 'OIDC 企业单点登录成功')
        return
      }
    } catch {}
  }

  // 1. 尝试从 URL 查询参数/Hash 消费并立即擦除 sso_token，或从本地恢复未过期的 FWPT 通行证
  try {
    const urlSsoToken = consumeSsoTokenFromUrl()
    let explicitLogout = false
    try {
      explicitLogout = Boolean(sessionStorage.getItem(EXPLICIT_LOGOUT_KEY))
    } catch {}

    let candidateToken: string | null = null
    if (urlSsoToken) {
      if (isJwtTokenNotExpired(urlSsoToken)) {
        try { sessionStorage.removeItem(EXPLICIT_LOGOUT_KEY) } catch {}
        candidateToken = urlSsoToken
      } else {
        ElMessage.warning('SSO 登录令牌已过期，请重新登录')
      }
    } else if (!explicitLogout) {
      const savedToken = localStorage.getItem('fwpt_token') || localStorage.getItem('pacer_token')
      if (savedToken) {
        if (isJwtTokenNotExpired(savedToken)) {
          candidateToken = savedToken
        } else {
          try {
            localStorage.removeItem('fwpt_token')
            localStorage.removeItem('pacer_token')
          } catch {}
        }
      }
    }

    if (candidateToken) {
      localStorage.setItem('wmdb_token', candidateToken)
      userStore.token = candidateToken
      userStore.userInfoAttempted = false
      const userRaw = localStorage.getItem('fwpt_user')
      if (userRaw) {
        try {
          const user = JSON.parse(userRaw)
          if (user && (user.username || user.realName)) {
            ElMessage.success(`🎉 检测到 FWPT 统一通行证【${user.realName || user.username}】，已为您无缝授权！`)
            if (ssoRedirectTimer) {
              clearTimeout(ssoRedirectTimer)
              ssoRedirectTimer = null
            }
            ssoRedirectTimer = window.setTimeout(() => {
              ssoRedirectTimer = null
              if (userStore.isAdmin || userStore.userRole?.toUpperCase() === 'ADMIN' || user.role === 'ADMIN') {
                router.push('/dashboard')
              } else {
                router.push('/ticket-create')
              }
            }, 600)
            return
          }
        } catch (e) {}
      } else if (urlSsoToken) {
        await handleLoginSuccess(candidateToken, '已通过统一 SSO 通行证授权登入')
        return
      }
    }
  } catch (err) {}

  if (!isHarmonyMode.value && activeTab.value === 'qrcode') {
    refreshQr()
  }
})

onBeforeUnmount(() => {
  stopQrPolling()
  if (timer) {
    clearInterval(timer)
    timer = null
  }
  if (emailTimer) {
    clearInterval(emailTimer)
    emailTimer = null
  }
  if (ssoRedirectTimer) {
    clearTimeout(ssoRedirectTimer)
    ssoRedirectTimer = null
  }
})
</script>

<style scoped>
/* 整个页面主容器：统一纯净白底美学（明亮白底 + 柔和光晕 + 细微点阵） */
.login-wrapper {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  background-color: #fbfcfe;
  background-image:
    radial-gradient(960px 540px at 8% -8%, rgba(79, 70, 229, 0.08), transparent 62%),
    radial-gradient(780px 480px at 94% 2%, rgba(14, 165, 233, 0.075), transparent 58%),
    radial-gradient(680px 460px at 50% 106%, rgba(37, 99, 235, 0.05), transparent 62%),
    radial-gradient(rgba(15, 23, 42, 0.042) 1px, transparent 1px);
  background-size: auto, auto, auto, 24px 24px;
  background-attachment: fixed;
  color: var(--c-text);
}
:global(html.dark) .login-wrapper {
  background-color: var(--c-bg);
  background-image: none;
}

/* 顶栏 */
.top-nav-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 20px 40px;
}
.nav-brand { display: flex; align-items: center; gap: 10px; }
.nav-brand-logo {
  width: 28px;
  height: 28px;
  border-radius: 7px;
  background: var(--c-text);
  color: var(--c-surface);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  font-weight: 700;
}
.brand-title { font-size: 15px; font-weight: 650; letter-spacing: -0.01em; }
.portal-link { font-size: 13px; color: var(--c-text-3); text-decoration: none; }
.portal-link:hover { color: var(--c-text); }

/* 主体：左侧介绍 + 右侧登录卡 */
.login-main-stage {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: clamp(40px, 8vw, 120px);
  padding: 32px 40px 56px;
  max-width: 1160px;
  width: 100%;
  margin: 0 auto;
  box-sizing: border-box;
}
.hero-showcase-panel { flex: 1; max-width: 520px; }
.hero-headline {
  margin: 0 0 14px;
  font-size: 34px;
  line-height: 1.25;
  font-weight: 650;
  letter-spacing: -0.03em;
  color: var(--c-text);
}
.hero-description {
  margin: 0 0 32px;
  font-size: 15px;
  line-height: 1.7;
  color: var(--c-text-3);
}
.feature-matrix-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 22px 28px;
  padding-top: 24px;
  border-top: 1px solid var(--c-border);
}
.feature-title { font-size: 14px; font-weight: 600; color: var(--c-text); margin-bottom: 4px; }
.feature-desc { font-size: 13px; line-height: 1.6; color: var(--c-text-3); }
.db-ecosystem-footer {
  margin-top: 28px;
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px;
  font-size: 12.5px;
  color: var(--c-text-4);
}
.db-badges-wrap { display: contents; }
.db-badge { color: var(--c-text-3); }
.db-badge:not(:last-child)::after { content: "、"; color: var(--c-text-4); }

.login-card-panel { width: 400px; flex-shrink: 0; }
.login-card-glass {
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-lg, 14px);
  padding: 32px 32px 24px;
  box-shadow: var(--shadow-md);
}
.card-header { margin-bottom: 18px; }
.card-title { margin: 0; font-size: 20px; font-weight: 650; letter-spacing: -0.02em; }

/* 登录方式：下划线选项卡 */
.segmented-tabs-bar {
  display: flex;
  gap: 20px;
  border-bottom: 1px solid var(--c-border);
  margin-bottom: 22px;
}
.tab-pill-btn {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 0 10px;
  margin-bottom: -1px;
  background: none;
  border: none;
  border-bottom: 2px solid transparent;
  color: var(--c-text-3);
  font: inherit;
  font-size: 13.5px;
  cursor: pointer;
}
.tab-pill-btn .el-icon { display: none; }
.tab-pill-btn:hover { color: var(--c-text); }
.tab-pill-btn.active { color: var(--c-text); font-weight: 600; border-bottom-color: var(--c-text); }
.tab-pill-btn:focus-visible { outline: 2px solid var(--c-accent); outline-offset: 2px; }

.tab-content-fade { animation: fadeIn 0.2s ease; }
@keyframes fadeIn { from { opacity: 0; } to { opacity: 1; } }

.custom-login-form :deep(.el-form-item) {
  margin-bottom: 18px;
}

.custom-login-form :deep(.el-form-item__label) {
  color: var(--c-text-2);
  font-size: 13px;
  font-weight: 600;
  padding-bottom: 6px;
}

.tech-input :deep(.el-input__wrapper) {
  border-radius: var(--radius-sm) !important;
  padding: 4px 12px;
}

.tech-input :deep(.el-input__inner) {
  color: var(--c-text) !important;
  font-size: 14px;
}

.tech-input :deep(.el-input__inner::placeholder) {
  color: var(--c-text-4) !important;
  font-size: 13px;
}

.tech-input :deep(.el-input__prefix-inner) { color: var(--c-text-4); }

.code-input-row {
  display: flex;
  gap: 10px;
  width: 100%;
}

.code-flex-input {
  flex: 1;
}

.send-code-btn {
  flex-shrink: 0;
  width: 112px;
  height: 40px;
}

.tech-submit-btn {
  width: 100%;
  height: 42px;
  font-size: 14.5px;
  font-weight: 600;
}

.qr-login-container {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 4px 0 10px;
}

.qr-channel-selector {
  display: flex;
  background: var(--c-subtle);
  padding: 4px;
  border-radius: 10px;
  border: 1px solid var(--c-border);
  margin-bottom: 16px;
  width: 100%;
}

.channel-tab {
  flex: 1;
  text-align: center;
  padding: 7px 4px;
  font-size: 12px;
  font-weight: 600;
  color: var(--c-text-3);
  cursor: pointer;
  border-radius: 7px;
  transition: all 0.2s;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
}

.channel-tab.active {
  background: var(--c-surface);
  color: var(--c-accent);
  box-shadow: var(--shadow-sm);
}

.qr-card-wrapper {
  display: flex;
  flex-direction: column;
  align-items: center;
  width: 100%;
}

.qr-box {
  width: 180px;
  height: 180px;
  padding: 10px;
  border: 1px solid var(--c-border);
  border-radius: 14px;
  background: var(--c-surface);
  box-shadow: var(--shadow-sm);
  position: relative;
  box-sizing: border-box;
}

.qr-box.is-expired {
  cursor: pointer;
}

.qr-code-graphic {
  width: 100%;
  height: 100%;
  position: relative;
}

.qr-svg {
  width: 100%;
  height: 100%;
}

.qr-center-logo {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 32px;
  height: 32px;
  background: var(--c-surface);
  border-radius: 7px;
  box-shadow: var(--shadow-sm);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 18px;
}

.qr-mask {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  border-radius: 14px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  backdrop-filter: blur(4px);
}

.expired-mask {
  background: rgba(15, 23, 42, 0.82);
  color: #ffffff;
}

.scanned-mask {
  background: color-mix(in srgb, var(--c-surface) 95%, transparent);
  color: var(--c-text);
}

.mask-text {
  font-size: 13.5px;
  font-weight: 700;
}

.mask-sub {
  font-size: 11px;
  opacity: 0.8;
}

.qr-status-info {
  margin-top: 12px;
  text-align: center;
}

.qr-tip-text {
  font-size: 13px;
  color: var(--c-text-2);
}

.qr-expire-tag {
  font-size: 12px;
  color: var(--c-text-4);
  margin-top: 4px;
}

.mock-scan-area {
  margin-top: 12px;
}

.mock-btn {
  border-radius: 8px;
}

/* 快捷演练账号选择栏：清爽卡片色 */
.fast-account-strip {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px dashed var(--c-border);
}
.strip-header { display: flex; justify-content: space-between; margin-bottom: 8px; }
.strip-title { font-size: 12.5px; color: var(--c-text-3); }
.strip-hint { font-size: 12px; color: var(--c-text-4); }
.role-chips-grid { display: flex; flex-wrap: wrap; gap: 6px; }
.role-chip {
  padding: 4px 10px;
  border-radius: 999px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  color: var(--c-text-2);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}
.role-chip:hover { border-color: var(--c-border-strong); color: var(--c-text); }
.role-chip.active { border-color: var(--c-text); color: var(--c-text); font-weight: 600; }

.card-footer-actions {
  display: flex;
  justify-content: center;
  align-items: center;
  gap: 4px;
  margin-top: 18px;
  font-size: 13px;
}
.footer-hint { color: var(--c-text-3); }
.register-link { font-size: 13px; font-weight: 600; }

.bottom-copyright-bar {
  padding: 18px 20px;
  text-align: center;
  font-size: 12px;
  color: var(--c-text-4);
}

@media (max-width: 960px) {
  .login-main-stage { flex-direction: column-reverse; align-items: stretch; padding: 16px 20px 40px; gap: 40px; }
  .login-card-panel { width: 100%; max-width: 420px; margin: 0 auto; }
  .hero-showcase-panel { max-width: 420px; margin: 0 auto; }
  .hero-headline { font-size: 26px; }
}
@media (max-width: 640px) {
  .top-nav-bar { padding: 16px 20px; }
  .feature-matrix-grid { grid-template-columns: 1fr; }
  .login-card-glass { padding: 24px 20px 20px; }
}
</style>
