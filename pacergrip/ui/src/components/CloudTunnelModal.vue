<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  cloudTunnelManage,
  isNativeRuntime,
  type ActiveCloudTunnelDto,
  type CloudTunnelResultDto,
  type KubeContextInfoDto,
  type SshJumpHopSpecDto,
} from '../api/ipc';

const props = defineProps<{
  visible: boolean;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (
    e: 'apply-tunnel-to-connection',
    payload: {
      host: string;
      port: number;
      label: string;
      tunnelId: string;
      kind: 'k8s_port_forward' | 'ssh_proxy_jump';
    },
  ): void;
}>();

type CloudTunnelTab = 'k8s' | 'ssh_jump';

interface EditableSshHop extends SshJumpHopSpecDto {
  uid: string;
}

const activeTab = ref<CloudTunnelTab>('k8s');
const busy = ref(false);
const errorMsg = ref('');
const statusBanner = ref('');

// ==================== Tab 1: Kubernetes port-forward ====================
const kubeconfigPath = ref('~/.kube/config');
const kubeContexts = ref<KubeContextInfoDto[]>([]);
const selectedContextName = ref('');
const k8sNamespace = ref('default');
const k8sResourceTarget = ref('svc/postgres');
const k8sRemotePort = ref<number>(5432);
const k8sLocalPort = ref<string>('');

const K8S_RESOURCE_PRESETS: Array<{ label: string; resource: string; port: number }> = [
  { label: 'PostgreSQL', resource: 'svc/postgres', port: 5432 },
  { label: 'MySQL', resource: 'svc/mysql', port: 3306 },
  { label: 'Redis', resource: 'svc/redis', port: 6379 },
  { label: 'ClickHouse', resource: 'svc/clickhouse', port: 8123 },
];

// ==================== Tab 2: Multi-Hop SSH ProxyJump ====================
let hopUidSeq = 1;

function createDefaultHop(idx: number): EditableSshHop {
  hopUidSeq += 1;
  return {
    uid: `hop-${hopUidSeq}`,
    host: idx === 1 ? 'bastion-edge.internal' : `bastion-hop-${idx}.internal`,
    port: 22,
    username: 'ops',
    authKind: 'private_key',
    secret: '',
    privateKeyPath: '~/.ssh/id_ed25519',
    passphrase: '',
  };
}

const sshHops = ref<EditableSshHop[]>([createDefaultHop(1)]);
const sshTargetHost = ref('10.20.8.15');
const sshTargetPort = ref<number>(3306);
const sshLocalPort = ref<string>('');

// ==================== Persistent Active Tunnels ====================
const activeTunnels = ref<ActiveCloudTunnelDto[]>([]);
const stoppingTunnelId = ref<string | null>(null);

const runningTunnelCount = computed(
  () => activeTunnels.value.filter((t) => t.status === 'running').length,
);

function selectTab(tab: CloudTunnelTab) {
  activeTab.value = tab;
  errorMsg.value = '';
}

function closeModal() {
  emit('close');
}

function parseOptionalLocalPort(raw: string): number | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const parsed = Number(trimmed);
  if (!Number.isInteger(parsed) || parsed < 1024 || parsed > 65535) {
    return null;
  }
  return parsed;
}

function applyK8sPreset(resource: string, port: number) {
  k8sResourceTarget.value = resource;
  k8sRemotePort.value = port;
}

function selectKubeContextRow(ctx: KubeContextInfoDto) {
  selectedContextName.value = ctx.name;
  k8sNamespace.value = ctx.namespace || 'default';
}

function addSshHop() {
  sshHops.value.push(createDefaultHop(sshHops.value.length + 1));
}

function removeSshHop(index: number) {
  if (sshHops.value.length <= 1) return;
  sshHops.value.splice(index, 1);
}

function moveSshHopUp(index: number) {
  if (index <= 0) return;
  const list = [...sshHops.value];
  const cur = list[index];
  list[index] = list[index - 1];
  list[index - 1] = cur;
  sshHops.value = list;
}

function moveSshHopDown(index: number) {
  if (index >= sshHops.value.length - 1) return;
  const list = [...sshHops.value];
  const cur = list[index];
  list[index] = list[index + 1];
  list[index + 1] = cur;
  sshHops.value = list;
}

function setHopAuthKind(hop: EditableSshHop, kind: 'password' | 'private_key') {
  hop.authKind = kind;
}

function applyTunnelResult(res: CloudTunnelResultDto) {
  if (Array.isArray(res.activeTunnels)) {
    activeTunnels.value = res.activeTunnels;
  }
  if (res.summary) {
    statusBanner.value = res.summary;
  }
}

async function refreshActiveTunnels() {
  if (!isNativeRuntime()) return;
  try {
    const res = await cloudTunnelManage({ action: 'list_active_tunnels' });
    applyTunnelResult(res);
  } catch (err) {
    errorMsg.value = `刷新活跃私网隧道列表失败：${String(err)}`;
  }
}

async function refreshKubeContexts() {
  errorMsg.value = '';
  busy.value = true;
  try {
    const res = await cloudTunnelManage({
      action: 'list_kube_contexts',
      kubeconfigPath: kubeconfigPath.value.trim() || null,
    });
    kubeContexts.value = res.kubeContexts ?? [];
    applyTunnelResult(res);
    const current = kubeContexts.value.find((c) => c.isCurrent) ?? kubeContexts.value[0];
    if (current && !selectedContextName.value) {
      selectKubeContextRow(current);
    }
    if (kubeContexts.value.length > 0) {
      emit('notify', `已加载 ${kubeContexts.value.length} 个 Kubernetes 集群 Context`);
    }
  } catch (err) {
    errorMsg.value = `读取 kubeconfig 上下文失败：${String(err)}`;
  } finally {
    busy.value = false;
  }
}

async function startK8sForward() {
  errorMsg.value = '';
  const resource = k8sResourceTarget.value.trim();
  const rPort = Number(k8sRemotePort.value);
  if (!resource) {
    errorMsg.value = '请填写目标 Service 或 Pod 名称（例如 svc/postgres 或 pod/mysql-0）';
    return;
  }
  if (!Number.isInteger(rPort) || rPort < 1 || rPort > 65535) {
    errorMsg.value = '远端服务端口必须是 1 ~ 65535 之间的整数';
    return;
  }
  const localPortVal = k8sLocalPort.value.trim()
    ? parseOptionalLocalPort(k8sLocalPort.value)
    : null;
  if (k8sLocalPort.value.trim() && localPortVal === null) {
    errorMsg.value = '自定义本地端口需为 1024 ~ 65535 之间的整数（留空则自动分配）';
    return;
  }

  busy.value = true;
  try {
    const res = await cloudTunnelManage({
      action: 'start_k8s_forward',
      kubeconfigPath: kubeconfigPath.value.trim() || null,
      kubeContext: selectedContextName.value.trim() || null,
      namespace: k8sNamespace.value.trim() || 'default',
      resourceTarget: resource,
      remotePort: rPort,
      localPort: localPortVal,
    });
    applyTunnelResult(res);
    const created = res.tunnel;
    if (created) {
      emit(
        'notify',
        `K8s 端口转发已就绪：${created.localHost || '127.0.0.1'}:${created.localPort} -> ${created.remoteTarget}`,
      );
    } else {
      emit('notify', res.summary || 'K8s 端口转发请求已提交');
    }
  } catch (err) {
    errorMsg.value = `启动 Kubernetes port-forward 失败：${String(err)}`;
  } finally {
    busy.value = false;
  }
}

async function startSshJumpChain() {
  errorMsg.value = '';
  const cleanedHops: SshJumpHopSpecDto[] = [];
  for (let i = 0; i < sshHops.value.length; i += 1) {
    const h = sshHops.value[i];
    if (!h.host.trim() || !h.username.trim()) {
      errorMsg.value = `第 ${i + 1} 跳堡垒机缺少主机地址或用户名`;
      return;
    }
    const port = Number(h.port);
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      errorMsg.value = `第 ${i + 1} 跳堡垒机 SSH 端口无效`;
      return;
    }
    cleanedHops.push({
      host: h.host.trim(),
      port,
      username: h.username.trim(),
      authKind: h.authKind,
      secret: h.authKind === 'password' ? (h.secret ?? '') : null,
      privateKeyPath:
        h.authKind === 'private_key' ? (h.privateKeyPath?.trim() || null) : null,
      passphrase:
        h.authKind === 'private_key' && h.passphrase ? h.passphrase : null,
    });
  }

  const tgtHost = sshTargetHost.value.trim();
  const tgtPort = Number(sshTargetPort.value);
  if (!tgtHost) {
    errorMsg.value = '请填写最终目标私网数据库主机地址';
    return;
  }
  if (!Number.isInteger(tgtPort) || tgtPort < 1 || tgtPort > 65535) {
    errorMsg.value = '目标数据库端口必须是 1 ~ 65535 之间的整数';
    return;
  }
  const localPortVal = sshLocalPort.value.trim()
    ? parseOptionalLocalPort(sshLocalPort.value)
    : null;
  if (sshLocalPort.value.trim() && localPortVal === null) {
    errorMsg.value = '自定义本地端口需为 1024 ~ 65535 之间的整数（留空则自动分配）';
    return;
  }

  busy.value = true;
  try {
    const res = await cloudTunnelManage({
      action: 'start_ssh_jump_chain',
      hops: cleanedHops,
      targetHost: tgtHost,
      targetPort: tgtPort,
      localPort: localPortVal,
    });
    applyTunnelResult(res);
    const created = res.tunnel;
    if (created) {
      emit(
        'notify',
        `多跳 SSH 隧道已建立：${created.localHost || '127.0.0.1'}:${created.localPort} (${created.hopCount} 跳)`,
      );
    } else {
      emit('notify', res.summary || '多跳 SSH 隧道链路请求已提交');
    }
  } catch (err) {
    errorMsg.value = `建立多跳 SSH ProxyJump 链路失败：${String(err)}`;
  } finally {
    busy.value = false;
  }
}

async function stopActiveTunnel(tunnelId: string) {
  errorMsg.value = '';
  stoppingTunnelId.value = tunnelId;
  try {
    const res = await cloudTunnelManage({
      action: 'stop_tunnel',
      tunnelId,
    });
    applyTunnelResult(res);
    emit('notify', `已停止隧道 ${tunnelId}`);
  } catch (err) {
    errorMsg.value = `停止隧道失败：${String(err)}`;
  } finally {
    stoppingTunnelId.value = null;
  }
}

async function copyTunnelEndpoint(tunnel: ActiveCloudTunnelDto) {
  const addr = `${tunnel.localHost || '127.0.0.1'}:${tunnel.localPort}`;
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(addr);
      emit('notify', `已复制本地隧道地址 ${addr}`);
      return;
    }
  } catch {
    // Fallback below
  }
  emit('notify', `本地隧道地址：${addr}`);
}

function applyTunnelToNewConnection(tunnel: ActiveCloudTunnelDto) {
  emit('apply-tunnel-to-connection', {
    host: tunnel.localHost || '127.0.0.1',
    port: tunnel.localPort,
    label: tunnel.label,
    tunnelId: tunnel.tunnelId,
    kind: tunnel.kind,
  });
  emit(
    'notify',
    `已将私网隧道 ${tunnel.localHost || '127.0.0.1'}:${tunnel.localPort} 填入新建连接配置`,
  );
}

function formatCreatedAt(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '';
  try {
    return new Date(ms).toLocaleTimeString('zh-CN', { hour12: false });
  } catch {
    return '';
  }
}

function tunnelKindText(kind: 'k8s_port_forward' | 'ssh_proxy_jump'): string {
  return kind === 'k8s_port_forward' ? 'K8s 转发' : 'SSH 多跳';
}

function tunnelStatusText(status: 'running' | 'stopped' | 'error'): string {
  if (status === 'running') return '运行中';
  if (status === 'error') return '异常';
  return '已停止';
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    errorMsg.value = '';
    void refreshActiveTunnels();
    if (kubeContexts.value.length === 0 && isNativeRuntime()) {
      void refreshKubeContexts();
    }
  },
  { immediate: true },
);
</script>

<template>
  <div v-if="visible" class="modal-backdrop ct-backdrop" @click.self="closeModal">
    <div
      class="modal-card ct-modal"
      role="dialog"
      aria-modal="true"
      aria-label="云原生 Kubernetes 与多跳 SSH 私网隧道管理"
    >
      <!-- Header -->
      <div class="modal-header ct-header">
        <div class="ct-head-left">
          <span class="pill ct-badge-accent">私网隧道中心</span>
          <div class="ct-seg-group" role="tablist">
            <button
              type="button"
              role="tab"
              class="ct-seg-btn"
              :class="{ active: activeTab === 'k8s' }"
              @click="selectTab('k8s')"
            >
              Kubernetes port-forward
            </button>
            <button
              type="button"
              role="tab"
              class="ct-seg-btn"
              :class="{ active: activeTab === 'ssh_jump' }"
              @click="selectTab('ssh_jump')"
            >
              多跳 SSH ProxyJump 链路
            </button>
          </div>
          <span v-if="runningTunnelCount > 0" class="pill pill-dev mono">
            ● {{ runningTunnelCount }} 条运行中
          </span>
        </div>
        <button type="button" class="ct-close-btn" aria-label="关闭" @click="closeModal">
          ×
        </button>
      </div>

      <div v-if="errorMsg" class="status-banner-error ct-banner-pad">
        {{ errorMsg }}
      </div>
      <div v-else-if="statusBanner" class="ct-status-bar ct-banner-pad">
        {{ statusBanner }}
      </div>

      <!-- Main Split: Left Configurator + Right Persistent Active Tunnels -->
      <div class="ct-split">
        <!-- Left Configurator -->
        <div class="ct-left-pane">
          <!-- ==================== TAB 1: KUBERNETES PORT-FORWARD ==================== -->
          <div v-if="activeTab === 'k8s'" class="ct-stack">
            <div class="ct-card">
              <div class="ct-row ct-between" style="margin-bottom: 8px">
                <span class="ct-section-title">1. 加载 Kubeconfig 集群上下文</span>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="busy"
                  @click="refreshKubeContexts"
                >
                  {{ busy ? '读取中...' : '刷新集群 Context' }}
                </button>
              </div>
              <div class="ct-row">
                <input
                  v-model="kubeconfigPath"
                  class="field ct-sm mono"
                  style="flex: 1"
                  placeholder="~/.kube/config"
                />
              </div>

              <div class="ct-table-scroll" style="margin-top: 8px">
                <table v-if="kubeContexts.length > 0" class="designer-table">
                  <thead>
                    <tr>
                      <th>Context 名称</th>
                      <th>集群 (Cluster)</th>
                      <th>默认 Namespace</th>
                      <th>API Server</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr
                      v-for="ctx in kubeContexts"
                      :key="ctx.name"
                      class="ct-ctx-row"
                      :class="{ selected: selectedContextName === ctx.name }"
                      @click="selectKubeContextRow(ctx)"
                    >
                      <td class="mono">
                        <span>{{ ctx.name }}</span>
                        <span v-if="ctx.isCurrent" class="pill pill-dev" style="margin-left: 6px">
                          当前
                        </span>
                      </td>
                      <td class="mono">{{ ctx.cluster }}</td>
                      <td class="mono">{{ ctx.namespace || 'default' }}</td>
                      <td class="mono ct-server-cell" :title="ctx.server">{{ ctx.server }}</td>
                    </tr>
                  </tbody>
                </table>
                <div v-else class="ct-empty-inline">
                  尚未加载到集群 Context，请确认 kubeconfig 路径后点击「刷新集群 Context」（或直接手工填写下方目标资源）。
                </div>
              </div>
            </div>

            <div class="ct-card">
              <div class="ct-row ct-between" style="margin-bottom: 8px">
                <span class="ct-section-title">2. 配置 Kubernetes 端口转发目标</span>
                <div class="ct-row">
                  <button
                    v-for="p in K8S_RESOURCE_PRESETS"
                    :key="p.label"
                    type="button"
                    class="commercial-chip"
                    @click="applyK8sPreset(p.resource, p.port)"
                  >
                    {{ p.label }} :{{ p.port }}
                  </button>
                </div>
              </div>

              <div class="ct-grid-2">
                <div class="form-field">
                  <label>已选 Context（留空使用当前默认）</label>
                  <input
                    v-model="selectedContextName"
                    class="field ct-sm mono"
                    placeholder="prod-k8s-context"
                  />
                </div>
                <div class="form-field">
                  <label>命名空间 (Namespace)</label>
                  <input
                    v-model="k8sNamespace"
                    class="field ct-sm mono"
                    placeholder="default"
                  />
                </div>
                <div class="form-field">
                  <label>目标资源 (svc/名称 或 pod/名称)</label>
                  <input
                    v-model="k8sResourceTarget"
                    class="field ct-sm mono"
                    placeholder="svc/postgres 或 pod/mysql-0"
                  />
                </div>
                <div class="form-field">
                  <label>远端端口 / 本地监听端口（可选）</label>
                  <div class="ct-row" style="flex-wrap: nowrap">
                    <input
                      v-model.number="k8sRemotePort"
                      type="number"
                      min="1"
                      max="65535"
                      class="field ct-sm mono"
                      style="width: 48%"
                      placeholder="远端端口 5432"
                    />
                    <input
                      v-model="k8sLocalPort"
                      class="field ct-sm mono"
                      style="width: 52%"
                      placeholder="本地端口（留空自动）"
                    />
                  </div>
                </div>
              </div>

              <div class="ct-row ct-between" style="margin-top: 12px">
                <span class="ct-muted mono">
                  本地映射预览：127.0.0.1:{{ k8sLocalPort.trim() || '<自动端口>' }} ➔
                  {{ k8sNamespace || 'default' }}/{{ k8sResourceTarget }}:{{ k8sRemotePort }}
                </span>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="busy"
                  @click="startK8sForward"
                >
                  {{ busy ? '建立转发中...' : '启动 K8s 端口转发' }}
                </button>
              </div>
            </div>
          </div>

          <!-- ==================== TAB 2: MULTI-HOP SSH PROXYJUMP ==================== -->
          <div v-else class="ct-stack">
            <!-- Visual Hop Chain Diagram -->
            <div class="ct-card ct-chain-bar">
              <span class="ct-chain-node local mono">
                本机 127.0.0.1:{{ sshLocalPort.trim() || '自动' }}
              </span>
              <template v-for="(hop, idx) in sshHops" :key="`vis-${hop.uid}`">
                <span class="ct-chain-arrow">──▶</span>
                <span class="ct-chain-node hop mono">
                  Hop {{ idx + 1 }} · {{ hop.host || '未填主机' }}:{{ hop.port }}
                </span>
              </template>
              <span class="ct-chain-arrow">──▶</span>
              <span class="ct-chain-node target mono">
                目标 {{ sshTargetHost || '未填目标' }}:{{ sshTargetPort }}
              </span>
            </div>

            <!-- Hop List Builder -->
            <div class="ct-card">
              <div class="ct-row ct-between" style="margin-bottom: 8px">
                <span class="ct-section-title">1. 配置多跳堡垒机链路 ({{ sshHops.length }} 跳)</span>
                <button type="button" class="btn btn-sm" @click="addSshHop">
                  + 添加下一跳堡垒机
                </button>
              </div>

              <div class="ct-hops-list">
                <div
                  v-for="(hop, idx) in sshHops"
                  :key="hop.uid"
                  class="ct-hop-item"
                >
                  <div class="ct-row ct-between" style="margin-bottom: 6px">
                    <div class="ct-row">
                      <span class="pill ct-badge-accent mono">Hop {{ idx + 1 }}</span>
                      <button
                        type="button"
                        class="commercial-chip"
                        :class="{ active: hop.authKind === 'private_key' }"
                        @click="setHopAuthKind(hop, 'private_key')"
                      >
                        私钥认证
                      </button>
                      <button
                        type="button"
                        class="commercial-chip"
                        :class="{ active: hop.authKind === 'password' }"
                        @click="setHopAuthKind(hop, 'password')"
                      >
                        密码认证
                      </button>
                    </div>
                    <div class="ct-row">
                      <button
                        type="button"
                        class="btn btn-sm"
                        :disabled="idx === 0"
                        title="上移跳板顺序"
                        @click="moveSshHopUp(idx)"
                      >
                        ↑
                      </button>
                      <button
                        type="button"
                        class="btn btn-sm"
                        :disabled="idx === sshHops.length - 1"
                        title="下移跳板顺序"
                        @click="moveSshHopDown(idx)"
                      >
                        ↓
                      </button>
                      <button
                        type="button"
                        class="btn btn-sm btn-danger"
                        :disabled="sshHops.length <= 1"
                        @click="removeSshHop(idx)"
                      >
                        移除
                      </button>
                    </div>
                  </div>

                  <div class="ct-grid-3">
                    <div class="form-field">
                      <label>跳板主机 Host</label>
                      <input
                        v-model="hop.host"
                        class="field ct-sm mono"
                        placeholder="bastion.example.com"
                      />
                    </div>
                    <div class="form-field">
                      <label>SSH 端口</label>
                      <input
                        v-model.number="hop.port"
                        type="number"
                        min="1"
                        max="65535"
                        class="field ct-sm mono"
                      />
                    </div>
                    <div class="form-field">
                      <label>登录用户名</label>
                      <input
                        v-model="hop.username"
                        class="field ct-sm mono"
                        placeholder="root / ops"
                      />
                    </div>
                  </div>

                  <div v-if="hop.authKind === 'password'" class="form-field" style="margin-top: 6px">
                    <label>SSH 密码</label>
                    <input
                      v-model="hop.secret"
                      type="password"
                      class="field ct-sm mono"
                      placeholder="输入该跳堡垒机密码"
                    />
                  </div>
                  <div v-else class="ct-grid-2" style="margin-top: 6px">
                    <div class="form-field">
                      <label>私钥文件路径</label>
                      <input
                        v-model="hop.privateKeyPath"
                        class="field ct-sm mono"
                        placeholder="~/.ssh/id_ed25519"
                      />
                    </div>
                    <div class="form-field">
                      <label>私钥口令 Passphrase（可选）</label>
                      <input
                        v-model="hop.passphrase"
                        type="password"
                        class="field ct-sm mono"
                        placeholder="无口令请留空"
                      />
                    </div>
                  </div>
                </div>
              </div>
            </div>

            <!-- Final Target Endpoint -->
            <div class="ct-card">
              <div class="ct-section-title" style="margin-bottom: 8px">
                2. 最终目标内网数据库与本地监听端口
              </div>
              <div class="ct-grid-3">
                <div class="form-field">
                  <label>目标数据库主机</label>
                  <input
                    v-model="sshTargetHost"
                    class="field ct-sm mono"
                    placeholder="10.20.8.15"
                  />
                </div>
                <div class="form-field">
                  <label>目标数据库端口</label>
                  <input
                    v-model.number="sshTargetPort"
                    type="number"
                    min="1"
                    max="65535"
                    class="field ct-sm mono"
                  />
                </div>
                <div class="form-field">
                  <label>本地监听端口（可选）</label>
                  <input
                    v-model="sshLocalPort"
                    class="field ct-sm mono"
                    placeholder="留空自动分配可用端口"
                  />
                </div>
              </div>

              <div class="ct-row ct-between" style="margin-top: 12px">
                <span class="ct-muted">
                  链路建立后可直接一键填入数据库新建连接向导。
                </span>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="busy"
                  @click="startSshJumpChain"
                >
                  {{ busy ? '建立链路中...' : '启动多跳 SSH 隧道链路' }}
                </button>
              </div>
            </div>
          </div>
        </div>

        <!-- Right Persistent Active Private Tunnels Panel -->
        <aside class="ct-right-pane">
          <div class="ct-row ct-between ct-right-head">
            <div class="ct-row">
              <span class="ct-section-title">活跃私网隧道</span>
              <span class="pill pill-neutral mono">{{ activeTunnels.length }}</span>
            </div>
            <button type="button" class="btn btn-sm" @click="refreshActiveTunnels">
              刷新列表
            </button>
          </div>

          <div class="ct-tunnels-scroll">
            <div v-if="activeTunnels.length === 0" class="ct-empty-tunnels">
              当前暂无活跃私网隧道。在左侧启动 Kubernetes port-forward 或多跳 SSH ProxyJump 后将在此持久管理。
            </div>

            <div
              v-for="t in activeTunnels"
              :key="t.tunnelId"
              class="ct-tunnel-card"
              :class="`st-${t.status}`"
            >
              <div class="ct-row ct-between" style="margin-bottom: 5px">
                <div class="ct-row" style="gap: 5px">
                  <span
                    class="pill"
                    :class="
                      t.status === 'running'
                        ? 'pill-dev'
                        : t.status === 'error'
                          ? 'pill-prod'
                          : 'pill-neutral'
                    "
                  >
                    {{ tunnelStatusText(t.status) }}
                  </span>
                  <span class="pill pill-neutral">{{ tunnelKindText(t.kind) }}</span>
                  <span class="ct-muted mono">{{ t.hopCount }} 跳</span>
                </div>
                <span class="ct-muted mono">{{ formatCreatedAt(t.createdAtMs) }}</span>
              </div>

              <div class="ct-tunnel-label" :title="t.label">{{ t.label }}</div>

              <div class="ct-tunnel-route mono">
                <span class="ct-local-ep">{{ t.localHost || '127.0.0.1' }}:{{ t.localPort }}</span>
                <span class="ct-route-arrow">➔</span>
                <span class="ct-remote-ep" :title="t.remoteTarget">{{ t.remoteTarget }}</span>
              </div>

              <div class="ct-row ct-tunnel-actions">
                <button
                  type="button"
                  class="btn btn-sm"
                  @click="copyTunnelEndpoint(t)"
                >
                  复制 {{ t.localHost || '127.0.0.1' }}:{{ t.localPort }}
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary"
                  :disabled="t.status !== 'running'"
                  @click="applyTunnelToNewConnection(t)"
                >
                  填入新建连接
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-danger"
                  :disabled="stoppingTunnelId === t.tunnelId"
                  @click="stopActiveTunnel(t.tunnelId)"
                >
                  {{ stoppingTunnelId === t.tunnelId ? '停止中...' : '停止隧道' }}
                </button>
              </div>
            </div>
          </div>
        </aside>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ct-backdrop {
  z-index: 115;
}

.ct-modal {
  width: min(1180px, 95vw);
  height: min(820px, 91dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.ct-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-island);
  flex-wrap: wrap;
}

.ct-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.ct-badge-accent {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.ct-seg-group {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px;
  border-radius: 7px;
  background: var(--bg-control);
  border: 1px solid var(--border-subtle);
}

.ct-seg-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  border-radius: 5px;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}

.ct-seg-btn:hover {
  color: var(--text-primary);
  background: var(--bg-hover);
}

.ct-seg-btn.active {
  background: var(--bg-island);
  color: var(--accent);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.ct-close-btn {
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  width: 26px;
  height: 26px;
  border-radius: 6px;
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.ct-close-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.ct-banner-pad {
  margin: 8px 14px 0;
}

.ct-status-bar {
  padding: 6px 10px;
  border-radius: 7px;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
}

.ct-split {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 360px;
  background: var(--bg-editor);
}

.ct-left-pane {
  min-height: 0;
  overflow-y: auto;
  padding: 12px 14px;
  border-right: 1px solid var(--border);
}

.ct-right-pane {
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--bg-raised);
}

.ct-right-head {
  padding: 10px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-island);
}

.ct-tunnels-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.ct-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.ct-card {
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--bg-island);
  padding: 10px 12px;
}

.ct-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ct-between {
  justify-content: space-between;
}

.ct-section-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.ct-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.ct-sm {
  height: 28px;
  padding: 2px 8px;
  font-size: 12px;
}

.ct-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.ct-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.ct-table-scroll {
  max-height: 210px;
  overflow: auto;
  border: 1px solid var(--border-subtle);
  border-radius: 7px;
}

.ct-ctx-row {
  cursor: pointer;
}

.ct-ctx-row:hover td {
  background: var(--bg-hover);
}

.ct-ctx-row.selected td {
  background: var(--accent-soft);
}

.ct-server-cell {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ct-empty-inline {
  padding: 16px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12px;
}

/* Visual SSH Hop Chain */
.ct-chain-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  background: var(--bg-raised);
}

.ct-chain-node {
  padding: 4px 9px;
  border-radius: 6px;
  font-size: 11.5px;
  font-weight: 600;
  border: 1px solid var(--border-control);
  background: var(--bg-island);
}

.ct-chain-node.local {
  border-color: var(--dev);
  color: var(--dev);
  background: var(--dev-bg);
}

.ct-chain-node.hop {
  border-color: var(--accent);
  color: var(--accent);
  background: var(--accent-soft);
}

.ct-chain-node.target {
  border-color: var(--test);
  color: var(--test);
  background: var(--test-bg);
}

.ct-chain-arrow {
  color: var(--text-muted);
  font-size: 11px;
}

.ct-hops-list {
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.ct-hop-item {
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-raised);
  padding: 9px 10px;
}

/* Active Tunnels List */
.ct-empty-tunnels {
  padding: 28px 14px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12px;
  line-height: 1.6;
}

.ct-tunnel-card {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg-island);
  padding: 9px 10px;
  border-left: 3px solid var(--border-strong);
}

.ct-tunnel-card.st-running {
  border-left-color: var(--dev);
}

.ct-tunnel-card.st-error {
  border-left-color: var(--prod);
}

.ct-tunnel-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ct-tunnel-route {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 7px;
  border-radius: 6px;
  background: var(--bg-raised);
  font-size: 11.5px;
  margin-bottom: 8px;
  overflow: hidden;
}

.ct-local-ep {
  color: var(--accent);
  font-weight: 600;
  flex-shrink: 0;
}

.ct-route-arrow {
  color: var(--text-muted);
  flex-shrink: 0;
}

.ct-remote-ep {
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ct-tunnel-actions {
  gap: 6px;
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 960px) {
  .ct-split {
    grid-template-columns: 1fr;
    grid-template-rows: minmax(0, 1fr) 260px;
  }
  .ct-left-pane {
    border-right: none;
    border-bottom: 1px solid var(--border);
  }
  .ct-grid-2,
  .ct-grid-3 {
    grid-template-columns: 1fr;
  }
}
</style>
