<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import {
  pickDirectoryToMount,
  workspaceGitExec,
  type GitBlameLineDto,
  type GitCommitNodeDto,
  type GitFileStatusDto,
  type WorkspaceGitResultDto,
} from '../api/ipc';
import {
  buildGitCommitDagLayout,
  parseUnifiedDiffSideBySide,
} from '../utils/gitDagTools';

const props = defineProps<{
  visible: boolean;
  docked?: boolean;
  workspacePath: string;
  activeFilePath?: string | null;
}>();

const emit = defineEmits<{
  (e: 'close'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'open-file', filePath: string): void;
}>();

type GitPanelTab = 'changes' | 'graph' | 'blame' | 'console';

const activeTab = ref<GitPanelTab>('changes');
const repoPath = ref('');
const loading = ref(false);
const actionBusy = ref(false);
const errorMsg = ref('');

const isGitRepo = ref(false);
const currentBranch = ref('');
const ahead = ref(0);
const behind = ref(0);
const branches = ref<string[]>([]);
const selectedBranch = ref('');
const files = ref<GitFileStatusDto[]>([]);
const commits = ref<GitCommitNodeDto[]>([]);
const blameLines = ref<GitBlameLineDto[]>([]);
const diffText = ref('');
const consoleLog = ref('');
const summaryText = ref('');

const selectedFilePath = ref('');
const commitMessage = ref('');
const fileFilter = ref('');
const blameTargetPath = ref('');

const stagedFiles = computed(() =>
  files.value.filter((f) => f.staged && matchesFileFilter(f.path)),
);
const unstagedFiles = computed(() =>
  files.value.filter((f) => !f.staged && matchesFileFilter(f.path)),
);

const sideBySideRows = computed(() => parseUnifiedDiffSideBySide(diffText.value));

const dagLayout = computed(() => buildGitCommitDagLayout(commits.value, 34, 18, 14));

function matchesFileFilter(pathStr: string): boolean {
  const q = fileFilter.value.trim().toLowerCase();
  if (!q) return true;
  return pathStr.toLowerCase().includes(q);
}

function statusBadgeLabel(f: GitFileStatusDto): string {
  if (f.conflicted) return '冲突';
  const code = (f.staged ? f.indexStatus : f.workTreeStatus).trim() || '?';
  if (code === 'M') return '修改';
  if (code === 'A') return '新增';
  if (code === 'D') return '删除';
  if (code === 'R') return '重命名';
  if (code === '?') return '未跟踪';
  return code;
}

function applyGitMeta(res: WorkspaceGitResultDto) {
  isGitRepo.value = res.isGitRepo;
  if (res.currentBranch) {
    currentBranch.value = res.currentBranch;
    selectedBranch.value = res.currentBranch;
  }
  ahead.value = res.ahead ?? 0;
  behind.value = res.behind ?? 0;
  if (res.summary) summaryText.value = res.summary;
  if (res.stdout) consoleLog.value = res.stdout;
}

async function refreshAll() {
  const wp = repoPath.value.trim();
  if (!wp) {
    errorMsg.value = '请先选择或填写工作区 Git 目录路径';
    return;
  }
  loading.value = true;
  errorMsg.value = '';
  try {
    const statusRes = await workspaceGitExec({ workspacePath: wp, action: 'status' });
    applyGitMeta(statusRes);
    files.value = statusRes.files ?? [];

    if (statusRes.isGitRepo) {
      const [brRes, logRes] = await Promise.all([
        workspaceGitExec({ workspacePath: wp, action: 'branches' }).catch(() => null),
        workspaceGitExec({ workspacePath: wp, action: 'log_graph', limit: 60 }).catch(() => null),
      ]);
      if (brRes) {
        branches.value = brRes.branches ?? [];
        if (brRes.currentBranch) {
          currentBranch.value = brRes.currentBranch;
          selectedBranch.value = brRes.currentBranch;
        }
      }
      if (logRes) {
        commits.value = logRes.commits ?? [];
      }
      if (!selectedFilePath.value && files.value.length > 0) {
        await selectChangedFile(files.value[0].path);
      }
    } else {
      branches.value = [];
      commits.value = [];
      diffText.value = '';
      blameLines.value = [];
    }
  } catch (err) {
    errorMsg.value = `读取工作区 Git 状态失败：${String(err)}`;
  } finally {
    loading.value = false;
  }
}

async function selectChangedFile(filePath: string) {
  selectedFilePath.value = filePath;
  blameTargetPath.value = filePath;
  const wp = repoPath.value.trim();
  if (!wp || !filePath) return;
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: 'diff',
      targetPath: filePath,
    });
    diffText.value = res.diffText || res.stdout || '';
    if (activeTab.value === 'blame') {
      await loadBlameForFile(filePath);
    }
  } catch (err) {
    errorMsg.value = `获取文件差异失败：${String(err)}`;
  }
}

async function loadBlameForFile(target?: string) {
  const wp = repoPath.value.trim();
  const rel = (target ?? blameTargetPath.value).trim();
  if (!wp || !rel) {
    errorMsg.value = '请先选择要查看 Git Blame 的 SQL 文件路径';
    return;
  }
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: 'blame',
      targetPath: rel,
    });
    applyGitMeta(res);
    blameLines.value = res.blameLines ?? [];
    activeTab.value = 'blame';
  } catch (err) {
    errorMsg.value = `加载 Git Blame 失败：${String(err)}`;
  } finally {
    actionBusy.value = false;
  }
}

async function stageOrUnstageFile(filePath: string, stage: boolean) {
  const wp = repoPath.value.trim();
  if (!wp) return;
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: stage ? 'stage' : 'unstage',
      targetPath: filePath,
    });
    applyGitMeta(res);
    emit('notify', `${stage ? '已暂存' : '已取消暂存'} ${filePath}`);
    await refreshAll();
  } catch (err) {
    errorMsg.value = `${stage ? '暂存' : '取消暂存'}失败：${String(err)}`;
  } finally {
    actionBusy.value = false;
  }
}

async function stageAllModified() {
  const wp = repoPath.value.trim();
  if (!wp) return;
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: 'stage',
      targetPath: '.',
    });
    applyGitMeta(res);
    emit('notify', '已将全部修改文件加入暂存区');
    await refreshAll();
  } catch (err) {
    errorMsg.value = `全部暂存失败：${String(err)}`;
  } finally {
    actionBusy.value = false;
  }
}

async function handleCommit() {
  const wp = repoPath.value.trim();
  const msg = commitMessage.value.trim();
  if (!wp || !msg) {
    errorMsg.value = '请输入提交说明 (Commit Message)';
    return;
  }
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: 'commit',
      commitMessage: msg,
    });
    applyGitMeta(res);
    commitMessage.value = '';
    emit('notify', `Git 提交成功：${res.summary || msg}`);
    await refreshAll();
  } catch (err) {
    errorMsg.value = `Git 提交失败：${String(err)}`;
  } finally {
    actionBusy.value = false;
  }
}

async function handleCheckoutBranch() {
  const wp = repoPath.value.trim();
  const br = selectedBranch.value.trim();
  if (!wp || !br || br === currentBranch.value) return;
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({
      workspacePath: wp,
      action: 'checkout',
      branchName: br,
    });
    applyGitMeta(res);
    emit('notify', `已切换分支至 ${br}`);
    await refreshAll();
  } catch (err) {
    errorMsg.value = `切换分支失败：${String(err)}`;
    selectedBranch.value = currentBranch.value;
  } finally {
    actionBusy.value = false;
  }
}

async function handleRemoteSync(action: 'pull' | 'push') {
  const wp = repoPath.value.trim();
  if (!wp) return;
  actionBusy.value = true;
  errorMsg.value = '';
  try {
    const res = await workspaceGitExec({ workspacePath: wp, action });
    applyGitMeta(res);
    emit('notify', action === 'pull' ? `拉取完成：${res.summary}` : `推送完成：${res.summary}`);
    await refreshAll();
  } catch (err) {
    errorMsg.value = `${action === 'pull' ? '拉取 (Pull)' : '推送 (Push)'} 失败：${String(err)}`;
  } finally {
    actionBusy.value = false;
  }
}

async function pickWorkspaceFolder() {
  try {
    const picked = await pickDirectoryToMount(repoPath.value || undefined);
    if (picked) {
      repoPath.value = picked;
      selectedFilePath.value = '';
      await refreshAll();
    }
  } catch (err) {
    errorMsg.value = String(err);
  }
}

function openSelectedInEditor() {
  if (!selectedFilePath.value) return;
  const base = repoPath.value.replace(/[\\/]+$/, '');
  const full = /^[A-Za-z]:[\\/]|^\//.test(selectedFilePath.value)
    ? selectedFilePath.value
    : `${base}/${selectedFilePath.value}`;
  emit('open-file', full);
  emit('close');
}

function setGitTab(tab: GitPanelTab) {
  activeTab.value = tab;
  if (tab === 'blame' && blameTargetPath.value && blameLines.value.length === 0) {
    void loadBlameForFile(blameTargetPath.value);
  }
}

watch(
  () => props.visible,
  (vis) => {
    if (!vis) return;
    if (!repoPath.value && props.workspacePath) {
      repoPath.value = props.workspacePath;
    }
    if (props.activeFilePath && repoPath.value) {
      const normRoot = repoPath.value.replace(/\\/g, '/').replace(/\/+$/, '');
      const normFile = props.activeFilePath.replace(/\\/g, '/');
      if (normFile.toLowerCase().startsWith(`${normRoot.toLowerCase()}/`)) {
        blameTargetPath.value = normFile.slice(normRoot.length + 1);
      }
    }
    if (repoPath.value) void refreshAll();
  },
  { immediate: true },
);
</script>

<template>
  <div
    v-if="visible"
    :class="docked ? 'studio-docked-shell' : 'modal-backdrop git-backdrop'"
    @click.self="!docked && emit('close')"
  >
    <div
      :class="docked ? 'studio-docked-card git-modal' : 'modal-card git-modal'"
      :role="docked ? 'region' : 'dialog'"
      :aria-modal="docked ? undefined : 'true'"
      aria-label="工作区 Git 版本控制工具窗"
    >
      <!-- Top OpenIDEA-Styled Git Toolbar -->
      <div class="modal-header git-header">
        <div class="git-head-left">
          <span class="pill pill-accent">Git 工具窗</span>
          <span v-if="isGitRepo" class="git-branch-pill mono">
            ⎇ {{ currentBranch || 'HEAD' }}
          </span>
          <span v-if="isGitRepo && (ahead > 0 || behind > 0)" class="pill pill-neutral mono">
            ↑{{ ahead }} ↓{{ behind }}
          </span>
          <select
            v-if="branches.length > 0"
            v-model="selectedBranch"
            class="field git-sm"
            style="max-width: 175px"
            :disabled="actionBusy"
            @change="handleCheckoutBranch"
          >
            <option v-for="b in branches" :key="b" :value="b">{{ b }}</option>
          </select>
        </div>

        <div class="git-head-right">
          <input
            v-model="repoPath"
            class="field git-sm mono"
            style="width: 240px"
            placeholder="工作区 Git 仓库路径..."
          />
          <button type="button" class="btn btn-sm" @click="pickWorkspaceFolder">目录...</button>
          <button type="button" class="btn btn-sm" :disabled="loading || actionBusy" @click="refreshAll">
            {{ loading ? '扫描中...' : '刷新' }}
          </button>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="!isGitRepo || actionBusy"
            @click="handleRemoteSync('pull')"
          >
            ↓ Pull
          </button>
          <button
            type="button"
            class="btn btn-sm btn-primary"
            :disabled="!isGitRepo || actionBusy"
            @click="handleRemoteSync('push')"
          >
            ↑ Push
          </button>
          <button type="button" class="icon-btn compact" aria-label="关闭" @click="emit('close')">×</button>
        </div>
      </div>

      <div v-if="errorMsg" class="status-banner-error" style="margin: 8px 14px 0">
        {{ errorMsg }}
      </div>

      <!-- Main Split Workspace -->
      <div class="git-split">
        <!-- Left File Tree & Commit Panel -->
        <aside class="git-left-pane">
          <div class="git-pane-bar">
            <input
              v-model="fileFilter"
              class="field git-sm"
              style="flex: 1"
              placeholder="过滤 SQL / 脚本文件..."
            />
            <button
              type="button"
              class="btn btn-sm"
              :disabled="!isGitRepo || unstagedFiles.length === 0 || actionBusy"
              @click="stageAllModified"
            >
              全部暂存
            </button>
          </div>

          <div class="git-tree-scroll">
            <div v-if="!isGitRepo" class="git-empty">
              当前目录尚未初始化为 Git 仓库，请选择包含 `.git` 的工作区目录。
            </div>
            <template v-else>
              <!-- Staged Group -->
              <div class="git-group-head">
                <span>已暂存变更 (Staged · {{ stagedFiles.length }})</span>
              </div>
              <div
                v-for="f in stagedFiles"
                :key="`st-${f.path}`"
                class="git-file-row"
                :class="{ active: selectedFilePath === f.path }"
                @click="selectChangedFile(f.path)"
              >
                <span class="git-st-pill staged">{{ statusBadgeLabel(f) }}</span>
                <span class="git-file-path mono" :title="f.path">{{ f.path }}</span>
                <button
                  type="button"
                  class="git-mini-btn"
                  title="取消暂存"
                  @click.stop="stageOrUnstageFile(f.path, false)"
                >
                  −
                </button>
              </div>
              <div v-if="stagedFiles.length === 0" class="git-group-empty">暂无已暂存文件</div>

              <!-- Unstaged / Modified Group -->
              <div class="git-group-head" style="margin-top: 8px">
                <span>已修改 / 未暂存 (Changes · {{ unstagedFiles.length }})</span>
              </div>
              <div
                v-for="f in unstagedFiles"
                :key="`us-${f.path}`"
                class="git-file-row"
                :class="{ active: selectedFilePath === f.path }"
                @click="selectChangedFile(f.path)"
              >
                <span class="git-st-pill" :class="{ conflict: f.conflicted }">{{ statusBadgeLabel(f) }}</span>
                <span class="git-file-path mono" :title="f.path">{{ f.path }}</span>
                <button
                  type="button"
                  class="git-mini-btn"
                  title="加入暂存区"
                  @click.stop="stageOrUnstageFile(f.path, true)"
                >
                  +
                </button>
              </div>
              <div v-if="unstagedFiles.length === 0" class="git-group-empty">工作区干净，无未暂存修改</div>
            </template>
          </div>

          <!-- Commit Composer -->
          <div class="git-commit-box">
            <textarea
              v-model="commitMessage"
              class="field git-commit-input"
              rows="3"
              placeholder="输入提交说明（例如：feat(sql): 新增订单按月汇总脚本）..."
            />
            <div class="git-commit-foot">
              <span class="git-muted">已暂存 {{ stagedFiles.length }} 个文件</span>
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="!isGitRepo || actionBusy || !commitMessage.trim()"
                @click="handleCommit"
              >
                {{ actionBusy ? '提交中...' : '提交 (Commit)' }}
              </button>
            </div>
          </div>
        </aside>

        <!-- Right Viewer: Side-by-Side Diff | SVG Commit DAG | Git Blame | Console -->
        <section class="git-right-pane">
          <div class="git-tabs-bar">
            <div class="seg-group">
              <button
                type="button"
                class="seg-btn"
                :class="{ active: activeTab === 'changes' }"
                @click="setGitTab('changes')"
              >
                并排差异 (Diff)
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: activeTab === 'graph' }"
                @click="setGitTab('graph')"
              >
                提交历史图 DAG ({{ commits.length }})
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: activeTab === 'blame' }"
                @click="setGitTab('blame')"
              >
                行级追溯 (Git Blame)
              </button>
              <button
                type="button"
                class="seg-btn"
                :class="{ active: activeTab === 'console' }"
                @click="setGitTab('console')"
              >
                命令日志
              </button>
            </div>

            <div class="git-right-actions">
              <button
                v-if="selectedFilePath"
                type="button"
                class="btn btn-sm"
                @click="loadBlameForFile(selectedFilePath)"
              >
                追溯此文件 Blame
              </button>
              <button
                v-if="selectedFilePath"
                type="button"
                class="btn btn-sm"
                @click="openSelectedInEditor"
              >
                在编辑器打开
              </button>
            </div>
          </div>

          <!-- TAB 1: Side-by-Side Diff -->
          <div v-if="activeTab === 'changes'" class="git-viewer-scroll">
            <div v-if="!selectedFilePath" class="git-empty">
              在左侧选择任意修改的 SQL 脚本以查看并排 Diff
            </div>
            <div v-else-if="sideBySideRows.length === 0" class="git-empty">
              {{ selectedFilePath }} 暂无文本差异（可能是新增未跟踪文件或二进制文件）
            </div>
            <table v-else class="git-diff-table mono">
              <thead>
                <tr>
                  <th class="ln-col">旧行</th>
                  <th>修改前 (HEAD)</th>
                  <th class="ln-col">新行</th>
                  <th>修改后 (工作区)</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, idx) in sideBySideRows" :key="idx" :class="`diff-${r.kind}`">
                  <template v-if="r.kind === 'hunk'">
                    <td colspan="4" class="diff-hunk-cell">{{ r.leftText }}</td>
                  </template>
                  <template v-else>
                    <td class="ln-col">{{ r.leftLineNo ?? '' }}</td>
                    <td class="diff-left-cell">{{ r.leftText }}</td>
                    <td class="ln-col">{{ r.rightLineNo ?? '' }}</td>
                    <td class="diff-right-cell">{{ r.rightText }}</td>
                  </template>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- TAB 2: SVG Commit DAG History Graph -->
          <div v-else-if="activeTab === 'graph'" class="git-viewer-scroll">
            <div v-if="commits.length === 0" class="git-empty">暂无提交历史记录</div>
            <div v-else class="git-dag-container">
              <svg
                class="git-dag-svg"
                :width="dagLayout.width"
                :height="dagLayout.height"
                :viewBox="`0 0 ${dagLayout.width} ${dagLayout.height}`"
                aria-label="Git 提交历史分支拓扑图"
              >
                <path
                  v-for="(edge, eIdx) in dagLayout.edges"
                  :key="`e-${eIdx}`"
                  :d="edge.pathD"
                  :stroke="edge.color"
                  stroke-width="2"
                  fill="none"
                  :stroke-dasharray="edge.isMergeEdge ? '4,2' : undefined"
                />
                <circle
                  v-for="node in dagLayout.nodes"
                  :key="`n-${node.commit.hash}`"
                  :cx="node.x"
                  :cy="node.y"
                  r="4.6"
                  :fill="node.color"
                  stroke="var(--bg-island)"
                  stroke-width="1.6"
                />
              </svg>

              <div class="git-dag-rows">
                <div
                  v-for="node in dagLayout.nodes"
                  :key="`row-${node.commit.hash}`"
                  class="git-dag-row"
                  :style="{ height: `${dagLayout.rowHeight}px` }"
                >
                  <span class="git-hash mono">{{ node.commit.shortHash }}</span>
                  <span v-for="rf in node.commit.refs" :key="rf" class="git-ref-pill">{{ rf }}</span>
                  <span class="git-subject">{{ node.commit.subject }}</span>
                  <span class="git-author">{{ node.commit.author }}</span>
                  <span class="git-date mono">{{ node.commit.date }}</span>
                </div>
              </div>
            </div>
          </div>

          <!-- TAB 3: SQL Line-Level Git Blame -->
          <div v-else-if="activeTab === 'blame'" class="git-viewer-scroll">
            <div class="git-blame-bar">
              <input
                v-model="blameTargetPath"
                class="field git-sm mono"
                style="flex: 1"
                placeholder="输入仓库内相对 SQL 路径（例如 scripts/orders.sql）..."
              />
              <button
                type="button"
                class="btn btn-sm btn-primary"
                :disabled="actionBusy || !blameTargetPath.trim()"
                @click="loadBlameForFile()"
              >
                查询 Git Blame
              </button>
            </div>
            <div v-if="blameLines.length === 0" class="git-empty">
              暂无行级追溯信息，请在上方输入或选择已提交的 SQL 文件路径后点击「查询 Git Blame」
            </div>
            <table v-else class="git-blame-table mono">
              <thead>
                <tr>
                  <th style="width: 46px">行</th>
                  <th style="width: 82px">提交</th>
                  <th style="width: 110px">作者</th>
                  <th style="width: 105px">日期</th>
                  <th>SQL 源码</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="bl in blameLines" :key="bl.lineNumber">
                  <td class="ln-col">{{ bl.lineNumber }}</td>
                  <td class="git-blame-hash">{{ bl.commitHash.slice(0, 7) }}</td>
                  <td class="git-blame-author">{{ bl.author }}</td>
                  <td class="git-blame-date">{{ bl.date }}</td>
                  <td class="git-blame-code">{{ bl.content }}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- TAB 4: Command Console Output -->
          <div v-else class="git-viewer-scroll" style="padding: 12px">
            <div v-if="summaryText" class="git-muted" style="margin-bottom: 8px">{{ summaryText }}</div>
            <pre class="git-console-pre mono">{{ consoleLog || '(暂无命令输出)' }}</pre>
          </div>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.git-backdrop {
  z-index: 112;
}

.git-modal {
  width: min(1240px, 96vw);
  height: min(840px, 92dvh);
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.git-header {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  gap: 8px;
  flex-wrap: wrap;
}

.git-head-left,
.git-head-right {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.git-branch-pill {
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--dev-bg);
  color: var(--dev);
  font-size: 12px;
  font-weight: 600;
}

.git-sm {
  height: 27px;
  padding: 2px 8px;
  font-size: 12px;
}

.git-split {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  background: var(--bg-editor);
}

.git-left-pane {
  border-right: 1px solid var(--border);
  background: var(--bg-island);
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 10px;
  gap: 8px;
}

.git-pane-bar {
  display: flex;
  gap: 6px;
}

.git-tree-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.git-group-head {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-secondary);
  padding: 4px 2px;
}

.git-group-empty {
  font-size: 11px;
  color: var(--text-muted);
  padding: 4px 6px;
}

.git-file-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 7px;
  border-radius: 6px;
  cursor: pointer;
  border: 1px solid transparent;
  font-size: 12px;
}

.git-file-row:hover {
  background: var(--bg-control);
}

.git-file-row.active {
  background: var(--accent-soft);
  border-color: var(--accent);
}

.git-st-pill {
  padding: 1px 5px;
  border-radius: 4px;
  font-size: 10px;
  font-weight: 600;
  background: var(--bg-control);
  color: var(--text-secondary);
  flex-shrink: 0;
}

.git-st-pill.staged {
  background: var(--dev-bg);
  color: var(--dev);
}

.git-st-pill.conflict {
  background: var(--prod-bg);
  color: var(--prod);
}

.git-file-path {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11.5px;
}

.git-mini-btn {
  border: 1px solid var(--border-control);
  background: var(--bg-editor);
  color: var(--text-primary);
  border-radius: 4px;
  width: 20px;
  height: 20px;
  cursor: pointer;
  line-height: 1;
  flex-shrink: 0;
}

.git-commit-box {
  border-top: 1px solid var(--border-subtle);
  padding-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.git-commit-input {
  width: 100%;
  resize: none;
  font-size: 12px;
}

.git-commit-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.git-right-pane {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

.git-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-raised);
  flex-wrap: wrap;
}

.git-right-actions {
  display: flex;
  gap: 6px;
}

.git-viewer-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.git-diff-table,
.git-blame-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
}

.git-diff-table th,
.git-blame-table th {
  position: sticky;
  top: 0;
  background: var(--bg-raised);
  border-bottom: 1px solid var(--border);
  padding: 5px 8px;
  text-align: left;
  font-size: 11px;
  color: var(--text-secondary);
}

.git-diff-table td,
.git-blame-table td {
  padding: 2px 8px;
  border-bottom: 1px solid var(--border-subtle);
  white-space: pre-wrap;
  word-break: break-all;
  vertical-align: top;
}

.ln-col {
  width: 44px;
  text-align: right;
  color: var(--text-muted);
  user-select: none;
  background: var(--bg-raised);
}

.diff-hunk-cell {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.diff-del .diff-left-cell,
.diff-mod .diff-left-cell {
  background: rgba(239, 68, 68, 0.12);
}

.diff-add .diff-right-cell,
.diff-mod .diff-right-cell {
  background: rgba(16, 185, 129, 0.14);
}

.git-dag-container {
  display: flex;
  align-items: flex-start;
  padding: 8px 12px;
}

.git-dag-svg {
  flex-shrink: 0;
}

.git-dag-rows {
  flex: 1;
  min-width: 0;
}

.git-dag-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  border-bottom: 1px solid var(--border-subtle);
  padding: 0 6px;
}

.git-hash {
  color: var(--accent);
  font-size: 11.5px;
  flex-shrink: 0;
}

.git-ref-pill {
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10.5px;
  background: var(--dev-bg);
  color: var(--dev);
  font-weight: 600;
  flex-shrink: 0;
}

.git-subject {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.git-author {
  font-size: 11px;
  color: var(--text-secondary);
  flex-shrink: 0;
}

.git-date {
  font-size: 11px;
  color: var(--text-muted);
  flex-shrink: 0;
}

.git-blame-bar {
  display: flex;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-island);
}

.git-blame-hash {
  color: var(--accent);
}

.git-blame-author {
  color: var(--text-secondary);
}

.git-blame-date {
  color: var(--text-muted);
}

.git-blame-code {
  white-space: pre;
}

.git-console-pre {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-island);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  white-space: pre-wrap;
}

.git-empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12.5px;
}

.git-muted {
  font-size: 11.5px;
  color: var(--text-muted);
}

.mono {
  font-family: var(--font-mono);
}

@media (max-width: 860px) {
  .git-split {
    grid-template-columns: 1fr;
  }
  .git-left-pane {
    border-right: none;
    border-bottom: 1px solid var(--border);
    max-height: 280px;
  }
}
</style>
