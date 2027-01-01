<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  decodeBinaryPayload,
  executeSql,
  getDirectConfig,
  redisInspectClusterAndMemory,
  type BinaryPayloadDecodeResultDto,
  type ConnectionProfile,
  type DatabaseMeta,
  type QueryChunk,
  type QuerySummary,
  type RedisClusterAndMemoryDto,
  type TableMeta,
} from '../api/ipc';
import {
  inspectEncodedPayloadInstant,
  parseProtoFieldMap,
} from '../utils/binaryPayloadTools';
import {
  computeRedisHashSlot,
  parseSlotRangeString,
} from '../utils/competitorStudioTools';
import { buildRedisNamespaceTree, type RedisNamespaceNode } from '../utils/commercialTools';
import {
  buildRedisCreateKeyCommands,
  buildRedisDeleteCommand,
  buildRedisHashDeleteCommand,
  buildRedisHashUpsertCommands,
  buildRedisListEditCommand,
  buildRedisListPushCommand,
  buildRedisListRemoveCommand,
  buildRedisRenameCommand,
  buildRedisScanCommand,
  buildRedisSetAddCommand,
  buildRedisSetRemoveCommand,
  buildRedisSetReplaceCommands,
  buildRedisStreamAddCommand,
  buildRedisStreamDeleteCommand,
  buildRedisStringSaveCommand,
  buildRedisTtlCommand,
  buildRedisZsetDeleteCommand,
  buildRedisZsetUpsertCommands,
  flattenJsonTree,
  formatRedisBytes,
  formatRedisHexDump,
  formatRedisTtl,
  normalizeRedisKeyType,
  parseRedisInfoRows,
  parseRedisStreamEntryTime,
  quoteRedisToken,
  redisTypeBadgeLabel,
  tryParseRedisJson,
  type RedisKeyItem,
  type RedisKeyType,
  type RedisServerOverview,
} from '../utils/redisVisual';

const props = defineProps<{
  profile: ConnectionProfile;
  dbName: string;
  databases: DatabaseMeta[];
  externalSelectedKey?: string | null;
  externalKeyTrigger?: number;
  openNewKeyTrigger?: number;
}>();

const emit = defineEmits<{
  (e: 'update:dbName', db: string): void;
  (e: 'switch-to-console'): void;
  (e: 'notify', message: string, isError?: boolean): void;
  (e: 'keys-changed', profileId: string, dbName: string): void;
  (e: 'copy-text', text: string): void;
}>();

type WorkspaceSubTab = 'keys' | 'overview' | 'pubsub' | 'cluster' | 'memory' | 'cli';
type StringViewMode = 'text' | 'json' | 'tree' | 'hex' | 'payload';

const activeSubTab = ref<WorkspaceSubTab>('keys');
const currentDb = ref<string>(props.dbName || 'db0');

// ==================== Key Browser State ====================
const keySearchPattern = ref('*');
const keyTypeFilter = ref<RedisKeyType | 'all'>('all');
const keyViewMode = ref<'tree' | 'list'>('tree');
const keyDelimiter = ref(':');
const keysLoading = ref(false);
const scanCursor = ref('0');
const dbTotalKeyCount = ref<number | null>(null);
const scannedKeys = ref<RedisKeyItem[]>([]);
const expandedFolders = ref<Record<string, boolean>>({});
const keyPaneWidth = ref(316);
const draggingSplit = ref(false);
let splitStartX = 0;
let splitStartWidth = 316;

// ==================== Selected Key Inspector State ====================
const selectedKey = ref<string | null>(null);
const detailLoading = ref(false);
const detailSaving = ref(false);
const detailError = ref('');
const detailType = ref<RedisKeyType>('string');
const detailTtl = ref<number>(-1);
const detailLength = ref<number | null>(null);
const detailMemoryBytes = ref<number | null>(null);
const detailEncoding = ref<string>('-');
const lastCommandLog = ref<{ command: string; durationMs: number; ok: boolean } | null>(null);
let keyLoadSeq = 0;

// Rename / TTL / Delete inline controls
const renamingKey = ref(false);
const renameDraft = ref('');
const editingTtl = ref(false);
const ttlDraftSec = ref('-1');
const confirmDeleteOpen = ref(false);

// String state
const stringOriginal = ref('');
const stringDraft = ref('');
const stringViewMode = ref<StringViewMode>('text');
const jsonTreeExpanded = ref<Set<string>>(new Set(['$']));
const jsonTreeSearch = ref('');
const payloadProtoMapText = ref('');
const payloadDeepLoading = ref(false);
const payloadDeepError = ref('');
const payloadDeepResult = ref<BinaryPayloadDecodeResultDto | null>(null);

// Hash state
const hashRows = ref<Array<{ field: string; value: string }>>([]);
const hashCursor = ref('0');
const hashFilter = ref('');
const hashEditingField = ref<string | null>(null);
const hashEditDraft = reactive({ field: '', value: '' });
const hashAddOpen = ref(false);
const hashAddDraft = reactive({ field: '', value: '' });

// List state
const listRows = ref<Array<{ index: number; value: string }>>([]);
const listOffset = ref(0);
const listHasMore = ref(false);
const listFilter = ref('');
const listEditingIndex = ref<number | null>(null);
const listEditValue = ref('');
const listAddOpen = ref(false);
const listAddValue = ref('');
const listAddDirection = ref<'head' | 'tail'>('tail');

// Set state
const setMembers = ref<string[]>([]);
const setCursor = ref('0');
const setFilter = ref('');
const setEditingMember = ref<string | null>(null);
const setEditValue = ref('');
const setAddOpen = ref(false);
const setAddValue = ref('');

// ZSet state
const zsetRows = ref<Array<{ rank: number; member: string; score: string }>>([]);
const zsetOffset = ref(0);
const zsetHasMore = ref(false);
const zsetDesc = ref(false);
const zsetFilter = ref('');
const zsetEditingMember = ref<string | null>(null);
const zsetEditDraft = reactive({ member: '', score: '0' });
const zsetAddOpen = ref(false);
const zsetAddDraft = reactive({ member: '', score: '0' });

// Stream state
const streamRows = ref<Array<{ id: string; timeLabel: string; rawFields: string; pairs: Array<[string, string]> }>>([]);
const streamReverse = ref(true);
const streamLimit = ref(100);
const streamAddOpen = ref(false);
const streamAddId = ref('*');
const streamAddPairs = ref<Array<{ field: string; value: string }>>([{ field: '', value: '' }]);

// Value Detail Drawer (for inspecting/formatting long Hash/List/Stream values)
const valueDrawer = reactive<{ open: boolean; title: string; content: string; jsonPretty: string | null }>({
  open: false,
  title: '',
  content: '',
  jsonPretty: null,
});

// ==================== Server Overview Dashboard State ====================
const overviewLoading = ref(false);
const overviewError = ref('');
const serverOverview = ref<RedisServerOverview | null>(null);
const slowlogRows = ref<Array<Record<string, unknown>>>([]);
const activeInfoSection = ref('Server');
const infoSearch = ref('');

// ==================== Polish #7: Pub/Sub, Cluster Slots & Memory/BigKeys ====================
const pubsubChannel = ref('app:events');
const pubsubMessage = ref('{"event":"ping","ts":' + Date.now() + '}');
const pubsubPublishing = ref(false);
const pubsubPatternFilter = ref('*');
const pubsubActiveChannels = ref<Array<{ channel: string; subscribers: number }>>([]);
const pubsubNumPat = ref(0);
const pubsubPolling = ref(false);
const pubsubListenLog = ref<
  Array<{ id: number; time: string; kind: 'publish' | 'snapshot'; channel: string; payload: string; receivers: number }>
>([]);
let pubsubPollTimer: number | null = null;
let pubsubLogSeq = 1;

const inspectLoading = ref(false);
const inspectError = ref('');
const clusterMemoryReport = ref<RedisClusterAndMemoryDto | null>(null);
const memorySampleSize = ref(300);
const slotCalcKeyInput = ref('user:{1001}:profile');

const calculatedHashSlot = computed(() => computeRedisHashSlot(slotCalcKeyInput.value.trim() || 'sample'));

const SLOT_NODE_COLORS = ['#3574f0', '#10b981', '#f59e0b', '#8b5cf6', '#ec4899', '#06b6d4', '#ef4444', '#84cc16'];

const clusterSlotSegments = computed(() => {
  const report = clusterMemoryReport.value;
  if (!report || report.clusterNodes.length === 0) return [];
  const masters = report.clusterNodes.filter((n) => n.role.toLowerCase().includes('master') || n.slotCount > 0);
  const segs: Array<{
    nodeId: string;
    address: string;
    start: number;
    end: number;
    leftPct: number;
    widthPct: number;
    color: string;
  }> = [];
  masters.forEach((node, idx) => {
    const color = SLOT_NODE_COLORS[idx % SLOT_NODE_COLORS.length];
    for (const r of parseSlotRangeString(node.slots)) {
      const span = r.end - r.start + 1;
      segs.push({
        nodeId: node.nodeId,
        address: node.address,
        start: r.start,
        end: r.end,
        leftPct: Number(((r.start / 16384) * 100).toFixed(3)),
        widthPct: Number(Math.max(0.35, (span / 16384) * 100).toFixed(3)),
        color,
      });
    }
  });
  return segs;
});

const slotOwnerNode = computed(() => {
  const slot = calculatedHashSlot.value;
  const hit = clusterSlotSegments.value.find((s) => slot >= s.start && slot <= s.end);
  return hit ? `${hit.address} (${hit.start}-${hit.end})` : null;
});

function currentDbIndexNum(): number {
  const m = currentDb.value.match(/(\d+)/);
  return m ? Number(m[1]) : 0;
}

function stopPubsubPolling() {
  if (pubsubPollTimer !== null) {
    window.clearInterval(pubsubPollTimer);
    pubsubPollTimer = null;
  }
}

async function refreshPubsubChannels(recordSnapshot = false) {
  try {
    const pat = pubsubPatternFilter.value.trim() || '*';
    const chRes = await runRedisCmd(`PUBSUB CHANNELS ${quoteRedisToken(pat)}`, { limit: 200 });
    const channels: string[] = [];
    for (const row of chRes.rows) {
      const val = row.value ?? row.channel ?? row.result ?? Object.values(row)[0];
      if (val !== null && val !== undefined && String(val).trim()) {
        channels.push(String(val).trim());
      }
    }
    const items: Array<{ channel: string; subscribers: number }> = [];
    if (channels.length > 0) {
      try {
        const subCmd = `PUBSUB NUMSUB ${channels.slice(0, 40).map(quoteRedisToken).join(' ')}`;
        const subRes = await runRedisCmd(subCmd, { limit: 200 });
        for (let i = 0; i < channels.length; i += 1) {
          const chName = channels[i];
          const matchRow = subRes.rows.find(
            (r) => String(r.channel ?? r.field ?? r.key ?? '') === chName,
          );
          const countVal = matchRow
            ? Number(matchRow.count ?? matchRow.value ?? matchRow.subscribers ?? 0)
            : Number(subRes.rows[i * 2 + 1]?.value ?? 0);
          items.push({
            channel: chName,
            subscribers: Number.isFinite(countVal) ? countVal : 0,
          });
        }
      } catch {
        for (const chName of channels) items.push({ channel: chName, subscribers: 0 });
      }
    }
    pubsubActiveChannels.value = items;

    try {
      const patRes = await runRedisCmd('PUBSUB NUMPAT', { limit: 1 });
      const n = Number(patRes.rows[0]?.result ?? 0);
      pubsubNumPat.value = Number.isFinite(n) ? n : 0;
    } catch {
      pubsubNumPat.value = 0;
    }

    if (recordSnapshot) {
      pubsubListenLog.value.unshift({
        id: pubsubLogSeq++,
        time: new Date().toLocaleTimeString(),
        kind: 'snapshot',
        channel: pat,
        payload: `活跃频道 ${items.length} 个 · 模式订阅 ${pubsubNumPat.value} 个`,
        receivers: items.reduce((a, b) => a + b.subscribers, 0),
      });
      if (pubsubListenLog.value.length > 100) pubsubListenLog.value.length = 100;
    }
  } catch (err) {
    emit('notify', `刷新 Pub/Sub 活跃频道失败：${String(err)}`, true);
  }
}

function togglePubsubPolling(enabled: boolean) {
  pubsubPolling.value = enabled;
  stopPubsubPolling();
  if (enabled) {
    void refreshPubsubChannels(true);
    pubsubPollTimer = window.setInterval(() => {
      if (activeSubTab.value === 'pubsub') {
        void refreshPubsubChannels(false);
      }
    }, 3000);
  }
}

function formatPubsubJson() {
  try {
    pubsubMessage.value = JSON.stringify(JSON.parse(pubsubMessage.value), null, 2);
  } catch {
    emit('notify', '消息负载不是合法 JSON，保持原文本发布');
  }
}

async function publishToRedisChannel() {
  const ch = pubsubChannel.value.trim();
  if (!ch) {
    emit('notify', '请填写目标 Pub/Sub 频道名', true);
    return;
  }
  pubsubPublishing.value = true;
  try {
    const res = await redisInspectClusterAndMemory(
      props.profile.id,
      currentDbIndexNum(),
      0,
      ch,
      pubsubMessage.value,
    );
    const receivers = res.publishedReceivers ?? 0;
    pubsubListenLog.value.unshift({
      id: pubsubLogSeq++,
      time: new Date().toLocaleTimeString(),
      kind: 'publish',
      channel: ch,
      payload: pubsubMessage.value,
      receivers,
    });
    if (pubsubListenLog.value.length > 100) pubsubListenLog.value.length = 100;
    emit('notify', `已向频道 ${ch} 发布消息（送达 ${receivers} 个订阅者）`);
    void refreshPubsubChannels(false);
  } catch (err) {
    emit('notify', `发布 Pub/Sub 消息失败：${String(err)}`, true);
  } finally {
    pubsubPublishing.value = false;
  }
}

async function inspectClusterAndMemory(sampleKeys = memorySampleSize.value) {
  inspectLoading.value = true;
  inspectError.value = '';
  try {
    clusterMemoryReport.value = await redisInspectClusterAndMemory(
      props.profile.id,
      currentDbIndexNum(),
      sampleKeys,
      null,
      null,
    );
  } catch (err) {
    inspectError.value = `分析集群拓扑与内存占用失败：${String(err)}`;
  } finally {
    inspectLoading.value = false;
  }
}

function jumpToBigKey(keyName: string) {
  activeSubTab.value = 'keys';
  void selectAndLoadKey(keyName);
}

// ==================== Built-in Interactive CLI ====================
const cliInput = ref('');
const cliBusy = ref(false);
const cliPendingDangerCmd = ref<string | null>(null);
const cliHistory = ref<string[]>([]);
const cliHistoryIdx = ref(-1);
const cliEntries = ref<
  Array<{
    id: number;
    db: string;
    command: string;
    durationMs: number;
    ok: boolean;
    error?: string;
    columns: string[];
    rows: Record<string, unknown>[];
  }>
>([]);
let cliSeq = 1;
const cliOutputRef = ref<HTMLElement | null>(null);
const cliQuickChips = [
  'PING',
  'DBSIZE',
  'INFO memory',
  'INFO keyspace',
  'SCAN 0 COUNT 50',
  'CLIENT LIST',
  'SLOWLOG GET 10',
];

// ==================== New Key Sheet State ====================
const newKeyOpen = ref(false);
const newKeyDraft = reactive<{
  key: string;
  keyType: Exclude<RedisKeyType, 'other'>;
  ttlStr: string;
  stringValue: string;
  hashEntries: Array<{ field: string; value: string }>;
  listItems: string[];
  setMembers: string[];
  zsetMembers: Array<{ member: string; score: string }>;
  streamId: string;
  streamFields: Array<{ field: string; value: string }>;
}>({
  key: '',
  keyType: 'string',
  ttlStr: '-1',
  stringValue: '',
  hashEntries: [{ field: '', value: '' }],
  listItems: [''],
  setMembers: [''],
  zsetMembers: [{ member: '', score: '0' }],
  streamId: '*',
  streamFields: [{ field: '', value: '' }],
});

// ==================== Live TTL Countdown Timer ====================
let ttlTimer: number | null = null;
onMounted(() => {
  ttlTimer = window.setInterval(() => {
    if (selectedKey.value && detailTtl.value > 0) {
      detailTtl.value = Math.max(0, detailTtl.value - 1);
    }
  }, 1000);
});

onBeforeUnmount(() => {
  if (ttlTimer !== null) {
    window.clearInterval(ttlTimer);
    ttlTimer = null;
  }
  stopPubsubPolling();
  stopSplitDrag();
});

// ==================== Core Low-Level Redis Runner ====================
async function runRedisCmd(
  command: string,
  opts?: { db?: string; limit?: number; trackLog?: boolean; recordHistory?: boolean },
): Promise<{ columns: string[]; rows: Record<string, unknown>[]; summary: QuerySummary }> {
  const targetDb = opts?.db || currentDb.value || 'db0';
  const rows: Record<string, unknown>[] = [];
  let columns: string[] = [];
  const summary = await executeSql(
    props.profile.id,
    targetDb,
    command,
    opts?.limit ?? 1000,
    (chunk: QueryChunk) => {
      if (chunk.columns.length > 0 && columns.length === 0) {
        columns = chunk.columns;
      }
      if (chunk.rows.length > 0) {
        rows.push(...chunk.rows);
      }
    },
    undefined,
    30,
    !(opts?.recordHistory ?? false),
  );
  if (opts?.trackLog) {
    lastCommandLog.value = {
      command,
      durationMs: summary.durationMs,
      ok: summary.success,
    };
  }
  if (!summary.success) {
    throw new Error(summary.errorMessage || `Redis 命令执行失败: ${command}`);
  }
  return { columns, rows, summary };
}

async function runRedisSequence(commands: string[]): Promise<void> {
  for (const cmd of commands) {
    if (!cmd.trim()) continue;
    await runRedisCmd(cmd, { trackLog: true, recordHistory: true });
  }
}

// ==================== Computed Helpers ====================
const isReadOnly = computed(() => {
  const cfg = getDirectConfig(props.profile);
  return Boolean(cfg.readOnly);
});

const profileHostLabel = computed(() => {
  const cfg = getDirectConfig(props.profile);
  const h = cfg.host || props.profile.fingerprint?.host || '127.0.0.1';
  const p = cfg.port || props.profile.fingerprint?.port || 6379;
  return `${h}:${p}`;
});

const dbOptions = computed<Array<{ name: string; count: number | null }>>(() => {
  if (props.databases && props.databases.length > 0) {
    return props.databases.map((d) => ({
      name: d.name,
      count: typeof d.tableCount === 'number' ? d.tableCount : null,
    }));
  }
  const map = new Map<string, number>();
  for (const ks of serverOverview.value?.keyspaceDbs ?? []) {
    map.set(ks.db, ks.keys);
  }
  return Array.from({ length: 16 }, (_, i) => {
    const name = `db${i}`;
    return { name, count: map.has(name) ? (map.get(name) ?? 0) : null };
  });
});

const filteredScannedKeys = computed(() => {
  if (keyTypeFilter.value === 'all') return scannedKeys.value;
  return scannedKeys.value.filter(
    (k) => k.keyType === keyTypeFilter.value || k.keyType === 'other',
  );
});

const keyTableMetas = computed<TableMeta[]>(() =>
  filteredScannedKeys.value.map((k) => ({
    name: k.key,
    tableType: k.keyType,
    comment: k.ttl !== null && k.ttl >= 0 ? `TTL ${formatRedisTtl(k.ttl)}` : undefined,
  })),
);

interface FlatKeyTreeRow {
  node: RedisNamespaceNode;
  depth: number;
}

const flatKeyTreeRows = computed<FlatKeyTreeRow[]>(() => {
  const tree = buildRedisNamespaceTree(keyTableMetas.value, keyDelimiter.value || ':');
  const out: FlatKeyTreeRow[] = [];
  const walk = (nodes: RedisNamespaceNode[], depth: number) => {
    for (const n of nodes) {
      out.push({ node: n, depth });
      if (n.isFolder && expandedFolders.value[n.id]) {
        walk(n.children, depth + 1);
      }
    }
  };
  walk(tree, 0);
  return out;
});

const keyMetaByName = computed(() => {
  const map = new Map<string, RedisKeyItem>();
  for (const item of scannedKeys.value) {
    map.set(item.key, item);
  }
  return map;
});

const stringJsonResult = computed(() => tryParseRedisJson(stringDraft.value));
const stringDirty = computed(() => stringDraft.value !== stringOriginal.value);
const stringByteLen = computed(() => new TextEncoder().encode(stringDraft.value).length);

const jsonTreeRows = computed(() => {
  if (!stringJsonResult.value.ok || !stringJsonResult.value.isStructured) return [];
  return flattenJsonTree(
    stringJsonResult.value.value,
    jsonTreeExpanded.value,
    jsonTreeSearch.value,
  );
});

const stringHexDump = computed(() => {
  if (stringViewMode.value !== 'hex') return '';
  return formatRedisHexDump(stringDraft.value);
});

const parsedRedisProtoMap = computed(() => parseProtoFieldMap(payloadProtoMapText.value));

const stringInstantPayload = computed(() =>
  inspectEncodedPayloadInstant(stringDraft.value, parsedRedisProtoMap.value),
);

const drawerInstantPayload = computed(() =>
  valueDrawer.open
    ? inspectEncodedPayloadInstant(valueDrawer.content, parsedRedisProtoMap.value)
    : null,
);

async function runRedisDeepPayloadDecode(rawVal?: string) {
  const target = rawVal ?? stringDraft.value;
  if (!target.trim()) return;
  payloadDeepLoading.value = true;
  payloadDeepError.value = '';
  try {
    const map = parsedRedisProtoMap.value;
    payloadDeepResult.value = await decodeBinaryPayload({
      rawValue: target,
      encodingHint: 'auto',
      protoFieldMap: Object.keys(map).length > 0 ? map : undefined,
    });
  } catch (err) {
    payloadDeepError.value = err instanceof Error ? err.message : String(err);
  } finally {
    payloadDeepLoading.value = false;
  }
}

function copyRedisDecodedPayloadJson() {
  const target =
    payloadDeepResult.value?.finalPreview ||
    stringInstantPayload.value.copyableJson ||
    stringInstantPayload.value.finalPreview;
  if (!target) return;
  emit('copy-text', target);
}

const filteredHashRows = computed(() => {
  const q = hashFilter.value.trim().toLowerCase();
  if (!q) return hashRows.value;
  return hashRows.value.filter(
    (r) => r.field.toLowerCase().includes(q) || r.value.toLowerCase().includes(q),
  );
});

const filteredListRows = computed(() => {
  const q = listFilter.value.trim().toLowerCase();
  if (!q) return listRows.value;
  return listRows.value.filter(
    (r) => String(r.index).includes(q) || r.value.toLowerCase().includes(q),
  );
});

const filteredSetMembers = computed(() => {
  const q = setFilter.value.trim().toLowerCase();
  if (!q) return setMembers.value;
  return setMembers.value.filter((m) => m.toLowerCase().includes(q));
});

const filteredZsetRows = computed(() => {
  const q = zsetFilter.value.trim().toLowerCase();
  if (!q) return zsetRows.value;
  return zsetRows.value.filter(
    (r) => r.member.toLowerCase().includes(q) || r.score.toLowerCase().includes(q),
  );
});

const newKeyPreviewCommands = computed(() => {
  const ttlRaw = newKeyDraft.ttlStr.trim();
  const ttlNum = ttlRaw === '' ? -1 : Number(ttlRaw);
  return buildRedisCreateKeyCommands({
    key: newKeyDraft.key,
    keyType: newKeyDraft.keyType,
    ttlSeconds: Number.isFinite(ttlNum) ? ttlNum : -1,
    stringValue: newKeyDraft.stringValue,
    hashEntries: newKeyDraft.hashEntries,
    listItems: newKeyDraft.listItems,
    setMembers: newKeyDraft.setMembers,
    zsetMembers: newKeyDraft.zsetMembers,
    streamId: newKeyDraft.streamId,
    streamFields: newKeyDraft.streamFields,
  });
});

const infoSectionNames = computed(() => Object.keys(serverOverview.value?.sections ?? {}));

const activeInfoRows = computed(() => {
  const all = serverOverview.value?.sections?.[activeInfoSection.value] ?? [];
  const q = infoSearch.value.trim().toLowerCase();
  if (!q) return all;
  return all.filter(
    (r) => r.property.toLowerCase().includes(q) || r.value.toLowerCase().includes(q),
  );
});

// ==================== Key Scanning & Metadata Enrichment ====================
async function scanKeys(append = false) {
  if (keysLoading.value) return;
  keysLoading.value = true;
  try {
    const startCursor = append ? scanCursor.value : '0';
    if (!append) {
      dbTotalKeyCount.value = null;
      runRedisCmd('DBSIZE')
        .then((res) => {
          const n = Number(res.rows[0]?.result);
          if (Number.isFinite(n)) dbTotalKeyCount.value = n;
        })
        .catch(() => {
          // non-fatal
        });
    }

    const pattern = keySearchPattern.value.trim() || '*';
    const typeArg = keyTypeFilter.value === 'all' ? undefined : keyTypeFilter.value;
    let res;
    try {
      res = await runRedisCmd(buildRedisScanCommand(startCursor, pattern, 200, typeArg), {
        limit: 500,
      });
    } catch (err) {
      // Fallback for Redis < 6.0 where SCAN TYPE is unsupported
      if (typeArg && String(err).toLowerCase().includes('syntax')) {
        res = await runRedisCmd(buildRedisScanCommand(startCursor, pattern, 200), {
          limit: 500,
        });
      } else {
        throw err;
      }
    }

    let nextCursor = '0';
    const foundNames: string[] = [];
    for (const r of res.rows) {
      if (r.cursor !== undefined && r.cursor !== null) {
        nextCursor = String(r.cursor);
      }
      if (r.key !== undefined && r.key !== null && String(r.key) !== '') {
        foundNames.push(String(r.key));
      }
    }
    scanCursor.value = nextCursor;

    const existingMap = new Map<string, RedisKeyItem>();
    if (append) {
      for (const item of scannedKeys.value) {
        existingMap.set(item.key, item);
      }
    }

    const newlyAdded: string[] = [];
    for (const name of foundNames) {
      if (!existingMap.has(name)) {
        existingMap.set(name, {
          key: name,
          keyType: typeArg ?? 'other',
          ttl: null,
        });
        newlyAdded.push(name);
      }
    }

    scannedKeys.value = Array.from(existingMap.values()).sort((a, b) =>
      a.key.localeCompare(b.key),
    );

    // Enrich key types in a small bounded batch for crisp visual badges when TYPE wasn't filtered
    if (!typeArg && newlyAdded.length > 0) {
      void enrichKeyTypes(newlyAdded.slice(0, 60));
    }

    // Auto-expand top-level folders when count is modest
    if (!append && scannedKeys.value.length <= 120) {
      const tree = buildRedisNamespaceTree(keyTableMetas.value, keyDelimiter.value || ':');
      const nextExpanded: Record<string, boolean> = {};
      for (const root of tree) {
        if (root.isFolder && tree.length <= 8) {
          nextExpanded[root.id] = true;
        }
      }
      expandedFolders.value = nextExpanded;
    }
  } catch (err) {
    emit('notify', `扫描 Redis Key 失败: ${String(err)}`, true);
  } finally {
    keysLoading.value = false;
  }
}

async function enrichKeyTypes(names: string[]) {
  const dbSnapshot = currentDb.value;
  const profileSnapshot = props.profile.id;
  // Run sequential tiny chunks so we don't flood the single pooled Redis connection
  const updates = new Map<string, RedisKeyType>();
  for (const name of names) {
    if (currentDb.value !== dbSnapshot || props.profile.id !== profileSnapshot) return;
    try {
      const r = await runRedisCmd(`TYPE ${quoteRedisToken(name)}`, { db: dbSnapshot, limit: 1 });
      const t = normalizeRedisKeyType(String(r.rows[0]?.result ?? 'other'));
      updates.set(name, t);
    } catch {
      break;
    }
  }
  if (updates.size === 0 || currentDb.value !== dbSnapshot || props.profile.id !== profileSnapshot) {
    return;
  }
  scannedKeys.value = scannedKeys.value.map((item) => {
    const t = updates.get(item.key);
    return t ? { ...item, keyType: t } : item;
  });
}

function toggleFolder(folderId: string) {
  expandedFolders.value = {
    ...expandedFolders.value,
    [folderId]: !expandedFolders.value[folderId],
  };
}

// ==================== Key Detail Loader ====================
async function selectAndLoadKey(keyName: string) {
  selectedKey.value = keyName;
  detailError.value = '';
  renamingKey.value = false;
  editingTtl.value = false;
  confirmDeleteOpen.value = false;
  hashEditingField.value = null;
  hashAddOpen.value = false;
  listEditingIndex.value = null;
  listAddOpen.value = false;
  setEditingMember.value = null;
  setAddOpen.value = false;
  zsetEditingMember.value = null;
  zsetAddOpen.value = false;
  streamAddOpen.value = false;
  await reloadSelectedKey();
}

async function reloadSelectedKey() {
  const key = selectedKey.value;
  if (!key) return;
  const seq = ++keyLoadSeq;
  detailLoading.value = true;
  detailError.value = '';
  const qk = quoteRedisToken(key);
  try {
    const typeRes = await runRedisCmd(`TYPE ${qk}`, { limit: 1 });
    if (seq !== keyLoadSeq) return;
    const rawType = String(typeRes.rows[0]?.result ?? 'none').toLowerCase();
    if (rawType === 'none') {
      detailError.value = `Key "${key}" 已不存在或已过期`;
      detailType.value = 'other';
      detailTtl.value = -2;
      detailLoading.value = false;
      return;
    }
    const resolvedType = normalizeRedisKeyType(rawType);
    detailType.value = resolvedType;

    // Update badge in left list immediately
    scannedKeys.value = scannedKeys.value.map((item) =>
      item.key === key ? { ...item, keyType: resolvedType } : item,
    );

    const ttlRes = await runRedisCmd(`TTL ${qk}`, { limit: 1 });
    if (seq !== keyLoadSeq) return;
    const ttlNum = Number(ttlRes.rows[0]?.result ?? -1);
    detailTtl.value = Number.isFinite(ttlNum) ? ttlNum : -1;

    scannedKeys.value = scannedKeys.value.map((item) =>
      item.key === key ? { ...item, ttl: detailTtl.value } : item,
    );

    // Non-critical diagnostic metadata
    detailMemoryBytes.value = null;
    detailEncoding.value = '-';
    detailLength.value = null;
    runRedisCmd(`MEMORY USAGE ${qk}`, { limit: 1 })
      .then((mRes) => {
        if (seq !== keyLoadSeq) return;
        const b = Number(mRes.rows[0]?.result);
        if (Number.isFinite(b) && b >= 0) detailMemoryBytes.value = b;
      })
      .catch(() => {});
    runRedisCmd(`OBJECT ENCODING ${qk}`, { limit: 1 })
      .then((eRes) => {
        if (seq !== keyLoadSeq) return;
        const enc = eRes.rows[0]?.result;
        if (enc !== null && enc !== undefined) detailEncoding.value = String(enc);
      })
      .catch(() => {});

    if (resolvedType === 'string') {
      const valRes = await runRedisCmd(`GET ${qk}`, { limit: 1, trackLog: true });
      const rawVal = valRes.rows[0]?.result;
      const strVal = rawVal === null || rawVal === undefined ? '' : String(rawVal);
      stringOriginal.value = strVal;
      stringDraft.value = strVal;
      detailLength.value = new TextEncoder().encode(strVal).length;
      const jsonCheck = tryParseRedisJson(strVal);
      if (jsonCheck.ok && jsonCheck.isStructured) {
        stringViewMode.value = 'json';
        jsonTreeExpanded.value = new Set(['$']);
      } else {
        stringViewMode.value = 'text';
      }
    } else if (resolvedType === 'hash') {
      const lenRes = await runRedisCmd(`HLEN ${qk}`, { limit: 1 });
      const hlen = Number(lenRes.rows[0]?.result);
      detailLength.value = Number.isFinite(hlen) ? hlen : null;
      await loadHashEntries(false);
    } else if (resolvedType === 'list') {
      const lenRes = await runRedisCmd(`LLEN ${qk}`, { limit: 1 });
      const llen = Number(lenRes.rows[0]?.result);
      detailLength.value = Number.isFinite(llen) ? llen : null;
      await loadListEntries(false);
    } else if (resolvedType === 'set') {
      const lenRes = await runRedisCmd(`SCARD ${qk}`, { limit: 1 });
      const scard = Number(lenRes.rows[0]?.result);
      detailLength.value = Number.isFinite(scard) ? scard : null;
      await loadSetEntries(false);
    } else if (resolvedType === 'zset') {
      const lenRes = await runRedisCmd(`ZCARD ${qk}`, { limit: 1 });
      const zcard = Number(lenRes.rows[0]?.result);
      detailLength.value = Number.isFinite(zcard) ? zcard : null;
      await loadZsetEntries(false);
    } else if (resolvedType === 'stream') {
      const lenRes = await runRedisCmd(`XLEN ${qk}`, { limit: 1 });
      const xlen = Number(lenRes.rows[0]?.result);
      detailLength.value = Number.isFinite(xlen) ? xlen : null;
      await loadStreamEntries();
    }
  } catch (err) {
    if (seq === keyLoadSeq) {
      detailError.value = String(err);
    }
  } finally {
    if (seq === keyLoadSeq) {
      detailLoading.value = false;
    }
  }
}

async function loadHashEntries(append = false) {
  const key = selectedKey.value;
  if (!key) return;
  const qk = quoteRedisToken(key);
  const cursor = append ? hashCursor.value : '0';
  const res = await runRedisCmd(`HSCAN ${qk} ${cursor} COUNT 200`, {
    limit: 500,
    trackLog: true,
  });
  let nextCursor = '0';
  const batch: Array<{ field: string; value: string }> = [];
  for (const r of res.rows) {
    if (r.cursor !== undefined && r.cursor !== null) {
      nextCursor = String(r.cursor);
    }
    if (r.field !== undefined && r.field !== null) {
      batch.push({
        field: String(r.field),
        value: r.value === null || r.value === undefined ? '' : String(r.value),
      });
    }
  }
  hashCursor.value = nextCursor;
  if (append) {
    const seen = new Set(hashRows.value.map((x) => x.field));
    hashRows.value = [...hashRows.value, ...batch.filter((x) => !seen.has(x.field))];
  } else {
    hashRows.value = batch;
  }
}

async function loadListEntries(append = false) {
  const key = selectedKey.value;
  if (!key) return;
  const qk = quoteRedisToken(key);
  const pageSize = 200;
  const start = append ? listOffset.value : 0;
  const stop = start + pageSize - 1;
  const res = await runRedisCmd(`LRANGE ${qk} ${start} ${stop}`, {
    limit: pageSize + 10,
    trackLog: true,
  });
  const batch = res.rows.map((r, i) => ({
    index: start + i,
    value: r.value === null || r.value === undefined ? '' : String(r.value),
  }));
  listRows.value = append ? [...listRows.value, ...batch] : batch;
  listOffset.value = start + batch.length;
  listHasMore.value =
    detailLength.value !== null ? listOffset.value < detailLength.value : batch.length >= pageSize;
}

async function loadSetEntries(append = false) {
  const key = selectedKey.value;
  if (!key) return;
  const qk = quoteRedisToken(key);
  const cursor = append ? setCursor.value : '0';
  const res = await runRedisCmd(`SSCAN ${qk} ${cursor} COUNT 200`, {
    limit: 500,
    trackLog: true,
  });
  let nextCursor = '0';
  const batch: string[] = [];
  for (const r of res.rows) {
    if (r.cursor !== undefined && r.cursor !== null) {
      nextCursor = String(r.cursor);
    }
    if (r.member !== undefined && r.member !== null) {
      batch.push(String(r.member));
    }
  }
  setCursor.value = nextCursor;
  if (append) {
    const seen = new Set(setMembers.value);
    setMembers.value = [...setMembers.value, ...batch.filter((m) => !seen.has(m))];
  } else {
    setMembers.value = batch;
  }
}

async function loadZsetEntries(append = false) {
  const key = selectedKey.value;
  if (!key) return;
  const qk = quoteRedisToken(key);
  const pageSize = 200;
  const start = append ? zsetOffset.value : 0;
  const stop = start + pageSize - 1;
  const verb = zsetDesc.value ? 'ZREVRANGE' : 'ZRANGE';
  const res = await runRedisCmd(`${verb} ${qk} ${start} ${stop} WITHSCORES`, {
    limit: pageSize + 10,
    trackLog: true,
  });
  const batch = res.rows.map((r, i) => ({
    rank: start + i + 1,
    member: r.member === null || r.member === undefined ? '' : String(r.member),
    score: r.score === null || r.score === undefined ? '0' : String(r.score),
  }));
  zsetRows.value = append ? [...zsetRows.value, ...batch] : batch;
  zsetOffset.value = start + batch.length;
  zsetHasMore.value =
    detailLength.value !== null ? zsetOffset.value < detailLength.value : batch.length >= pageSize;
}

async function loadStreamEntries() {
  const key = selectedKey.value;
  if (!key) return;
  const qk = quoteRedisToken(key);
  const cmd = streamReverse.value
    ? `XREVRANGE ${qk} + - COUNT ${streamLimit.value}`
    : `XRANGE ${qk} - + COUNT ${streamLimit.value}`;
  const res = await runRedisCmd(cmd, { limit: streamLimit.value + 10, trackLog: true });
  streamRows.value = res.rows.map((r) => {
    const id = String(r.id ?? '');
    const rawFields = r.fields === null || r.fields === undefined ? '{}' : String(r.fields);
    let pairs: Array<[string, string]> = [];
    try {
      const obj = JSON.parse(rawFields);
      if (obj && typeof obj === 'object' && !Array.isArray(obj)) {
        pairs = Object.entries(obj).map(([k, v]) => [k, v === null ? 'null' : String(v)]);
      }
    } catch {
      pairs = [['fields', rawFields]];
    }
    return {
      id,
      timeLabel: parseRedisStreamEntryTime(id),
      rawFields,
      pairs,
    };
  });
}

// ==================== Key Header Mutations ====================
function openRenameInline() {
  if (!selectedKey.value || isReadOnly.value) return;
  renameDraft.value = selectedKey.value;
  renamingKey.value = true;
}

async function confirmRenameKey() {
  const oldKey = selectedKey.value;
  const nextKey = renameDraft.value.trim();
  if (!oldKey || !nextKey || oldKey === nextKey) {
    renamingKey.value = false;
    return;
  }
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisRenameCommand(oldKey, nextKey)]);
    renamingKey.value = false;
    scannedKeys.value = scannedKeys.value.map((item) =>
      item.key === oldKey ? { ...item, key: nextKey } : item,
    );
    selectedKey.value = nextKey;
    emit('notify', `已将 Key 重命名为 "${nextKey}"`);
    emit('keys-changed', props.profile.id, currentDb.value);
  } catch (err) {
    emit('notify', `重命名失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

function openTtlInline() {
  if (!selectedKey.value || isReadOnly.value) return;
  ttlDraftSec.value = String(detailTtl.value);
  editingTtl.value = true;
}

async function applyTtlChange(overrideSec?: number) {
  const key = selectedKey.value;
  if (!key) return;
  const val = overrideSec !== undefined ? overrideSec : Number(ttlDraftSec.value.trim());
  if (!Number.isFinite(val)) {
    emit('notify', '请输入有效的 TTL 秒数（-1 表示永久）', true);
    return;
  }
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisTtlCommand(key, val)]);
    detailTtl.value = val < 0 ? -1 : Math.max(1, Math.floor(val));
    editingTtl.value = false;
    scannedKeys.value = scannedKeys.value.map((item) =>
      item.key === key ? { ...item, ttl: detailTtl.value } : item,
    );
    emit('notify', detailTtl.value < 0 ? '已移除过期时间（设为永久）' : `已设置 TTL 为 ${detailTtl.value} 秒`);
  } catch (err) {
    emit('notify', `更新 TTL 失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function confirmDeleteKey() {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisDeleteCommand(key, true)]);
    confirmDeleteOpen.value = false;
    scannedKeys.value = scannedKeys.value.filter((item) => item.key !== key);
    if (dbTotalKeyCount.value !== null && dbTotalKeyCount.value > 0) {
      dbTotalKeyCount.value -= 1;
    }
    selectedKey.value = null;
    emit('notify', `已删除 Redis Key "${key}"`);
    emit('keys-changed', props.profile.id, currentDb.value);
  } catch (err) {
    emit('notify', `删除失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== String Actions ====================
function formatStringJson(pretty: boolean) {
  const parsed = tryParseRedisJson(stringDraft.value);
  if (!parsed.ok) {
    emit('notify', `不是合法的 JSON：${parsed.error}`, true);
    return;
  }
  stringDraft.value = pretty ? (parsed.pretty ?? stringDraft.value) : (parsed.compact ?? stringDraft.value);
  if (pretty) stringViewMode.value = 'json';
}

function toggleJsonNode(path: string) {
  const next = new Set(jsonTreeExpanded.value);
  if (next.has(path)) next.delete(path);
  else next.add(path);
  jsonTreeExpanded.value = next;
}

function expandAllJsonNodes() {
  const parsed = stringJsonResult.value;
  if (!parsed.ok || !parsed.isStructured) return;
  const all = new Set<string>(['$']);
  const walk = (v: unknown, path: string, limit: { n: number }) => {
    if (limit.n > 600 || !v || typeof v !== 'object') return;
    all.add(path);
    limit.n += 1;
    if (Array.isArray(v)) {
      v.forEach((item, idx) => walk(item, `${path}.[${idx}]`, limit));
    } else {
      Object.entries(v as Record<string, unknown>).forEach(([k, val]) =>
        walk(val, `${path}.${k}`, limit),
      );
    }
  };
  walk(parsed.value, '$', { n: 0 });
  jsonTreeExpanded.value = all;
}

function collapseAllJsonNodes() {
  jsonTreeExpanded.value = new Set(['$']);
}

async function saveStringValue() {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    const cmd = buildRedisStringSaveCommand(key, stringDraft.value, detailTtl.value > 0 ? detailTtl.value : null);
    await runRedisSequence([cmd]);
    stringOriginal.value = stringDraft.value;
    detailLength.value = stringByteLen.value;
    emit('notify', `已保存 String "${key}"`);
  } catch (err) {
    emit('notify', `保存 String 失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== Hash Incremental Mutations ====================
function startEditHashRow(row: { field: string; value: string }) {
  hashEditingField.value = row.field;
  hashEditDraft.field = row.field;
  hashEditDraft.value = row.value;
}

async function saveHashRowEdit() {
  const key = selectedKey.value;
  const orig = hashEditingField.value;
  if (!key || orig === null || !hashEditDraft.field.trim()) return;
  detailSaving.value = true;
  try {
    const cmds = buildRedisHashUpsertCommands(key, hashEditDraft.field.trim(), hashEditDraft.value, orig);
    await runRedisSequence(cmds);
    hashRows.value = hashRows.value.map((r) =>
      r.field === orig ? { field: hashEditDraft.field.trim(), value: hashEditDraft.value } : r,
    );
    hashEditingField.value = null;
    emit('notify', `已更新 Hash 字段 "${hashEditDraft.field.trim()}"`);
  } catch (err) {
    emit('notify', `更新 Hash 字段失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function addHashRow() {
  const key = selectedKey.value;
  const field = hashAddDraft.field.trim();
  if (!key || !field) return;
  detailSaving.value = true;
  try {
    await runRedisSequence(buildRedisHashUpsertCommands(key, field, hashAddDraft.value));
    const idx = hashRows.value.findIndex((r) => r.field === field);
    if (idx >= 0) {
      hashRows.value[idx] = { field, value: hashAddDraft.value };
    } else {
      hashRows.value = [{ field, value: hashAddDraft.value }, ...hashRows.value];
      if (detailLength.value !== null) detailLength.value += 1;
    }
    hashAddDraft.field = '';
    hashAddDraft.value = '';
    hashAddOpen.value = false;
    emit('notify', `已添加 Hash 字段 "${field}"`);
  } catch (err) {
    emit('notify', `添加 Hash 字段失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function deleteHashRow(field: string) {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisHashDeleteCommand(key, field)]);
    hashRows.value = hashRows.value.filter((r) => r.field !== field);
    if (detailLength.value !== null && detailLength.value > 0) detailLength.value -= 1;
    emit('notify', `已删除字段 "${field}"`);
  } catch (err) {
    emit('notify', `删除字段失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== List Incremental Mutations ====================
function startEditListRow(row: { index: number; value: string }) {
  listEditingIndex.value = row.index;
  listEditValue.value = row.value;
}

async function saveListRowEdit() {
  const key = selectedKey.value;
  const idx = listEditingIndex.value;
  if (!key || idx === null) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisListEditCommand(key, idx, listEditValue.value)]);
    listRows.value = listRows.value.map((r) =>
      r.index === idx ? { ...r, value: listEditValue.value } : r,
    );
    listEditingIndex.value = null;
    emit('notify', `已更新 List[${idx}]`);
  } catch (err) {
    emit('notify', `更新 List 元素失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function pushListItem() {
  const key = selectedKey.value;
  if (!key || !listAddValue.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisListPushCommand(key, listAddValue.value, listAddDirection.value)]);
    listAddValue.value = '';
    listAddOpen.value = false;
    await reloadSelectedKey();
    emit('notify', listAddDirection.value === 'head' ? '已从头部插入 List 元素 (LPUSH)' : '已从尾部追加 List 元素 (RPUSH)');
  } catch (err) {
    emit('notify', `插入 List 元素失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function deleteListItem(value: string) {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisListRemoveCommand(key, value, 1)]);
    await reloadSelectedKey();
    emit('notify', '已移除匹配的首条 List 元素 (LREM)');
  } catch (err) {
    emit('notify', `移除 List 元素失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== Set Incremental Mutations ====================
function startEditSetMember(member: string) {
  setEditingMember.value = member;
  setEditValue.value = member;
}

async function saveSetMemberEdit() {
  const key = selectedKey.value;
  const orig = setEditingMember.value;
  if (!key || orig === null) return;
  const cmds = buildRedisSetReplaceCommands(key, orig, setEditValue.value);
  if (cmds.length === 0) {
    setEditingMember.value = null;
    return;
  }
  detailSaving.value = true;
  try {
    await runRedisSequence(cmds);
    setMembers.value = setMembers.value.map((m) => (m === orig ? setEditValue.value : m));
    setEditingMember.value = null;
    emit('notify', '已更新 Set 成员');
  } catch (err) {
    emit('notify', `更新 Set 成员失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function addSetMember() {
  const key = selectedKey.value;
  if (!key || !setAddValue.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisSetAddCommand(key, setAddValue.value)]);
    if (!setMembers.value.includes(setAddValue.value)) {
      setMembers.value = [setAddValue.value, ...setMembers.value];
      if (detailLength.value !== null) detailLength.value += 1;
    }
    setAddValue.value = '';
    setAddOpen.value = false;
    emit('notify', '已添加 Set 成员 (SADD)');
  } catch (err) {
    emit('notify', `添加 Set 成员失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function deleteSetMember(member: string) {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisSetRemoveCommand(key, member)]);
    setMembers.value = setMembers.value.filter((m) => m !== member);
    if (detailLength.value !== null && detailLength.value > 0) detailLength.value -= 1;
    emit('notify', '已移除 Set 成员 (SREM)');
  } catch (err) {
    emit('notify', `移除 Set 成员失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== ZSet Incremental Mutations ====================
function startEditZsetRow(row: { member: string; score: string }) {
  zsetEditingMember.value = row.member;
  zsetEditDraft.member = row.member;
  zsetEditDraft.score = row.score;
}

async function saveZsetRowEdit() {
  const key = selectedKey.value;
  const orig = zsetEditingMember.value;
  if (!key || orig === null || !zsetEditDraft.member.trim()) return;
  detailSaving.value = true;
  try {
    const cmds = buildRedisZsetUpsertCommands(key, zsetEditDraft.member, zsetEditDraft.score, orig);
    await runRedisSequence(cmds);
    zsetEditingMember.value = null;
    await loadZsetEntries(false);
    emit('notify', '已更新 ZSet 成员与分值 (ZADD)');
  } catch (err) {
    emit('notify', `更新 ZSet 失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function addZsetMember() {
  const key = selectedKey.value;
  if (!key || !zsetAddDraft.member.trim()) return;
  detailSaving.value = true;
  try {
    await runRedisSequence(buildRedisZsetUpsertCommands(key, zsetAddDraft.member, zsetAddDraft.score));
    zsetAddDraft.member = '';
    zsetAddDraft.score = '0';
    zsetAddOpen.value = false;
    await reloadSelectedKey();
    emit('notify', '已添加 ZSet 成员 (ZADD)');
  } catch (err) {
    emit('notify', `添加 ZSet 成员失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function deleteZsetMember(member: string) {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisZsetDeleteCommand(key, member)]);
    zsetRows.value = zsetRows.value.filter((r) => r.member !== member);
    if (detailLength.value !== null && detailLength.value > 0) detailLength.value -= 1;
    emit('notify', '已移除 ZSet 成员 (ZREM)');
  } catch (err) {
    emit('notify', `移除 ZSet 成员失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== Stream Mutations ====================
async function addStreamEntry() {
  const key = selectedKey.value;
  if (!key) return;
  const cmd = buildRedisStreamAddCommand(key, streamAddPairs.value, streamAddId.value || '*');
  if (!cmd) {
    emit('notify', '请至少填写一组 Stream Field / Value', true);
    return;
  }
  detailSaving.value = true;
  try {
    await runRedisSequence([cmd]);
    streamAddId.value = '*';
    streamAddPairs.value = [{ field: '', value: '' }];
    streamAddOpen.value = false;
    await reloadSelectedKey();
    emit('notify', '已追加 Stream 消息 (XADD)');
  } catch (err) {
    emit('notify', `追加 Stream 失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

async function deleteStreamEntry(entryId: string) {
  const key = selectedKey.value;
  if (!key || isReadOnly.value) return;
  detailSaving.value = true;
  try {
    await runRedisSequence([buildRedisStreamDeleteCommand(key, entryId)]);
    streamRows.value = streamRows.value.filter((r) => r.id !== entryId);
    if (detailLength.value !== null && detailLength.value > 0) detailLength.value -= 1;
    emit('notify', `已删除 Stream 消息 ${entryId}`);
  } catch (err) {
    emit('notify', `删除 Stream 消息失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== Value Detail Drawer ====================
function openValueDrawer(title: string, content: string) {
  const jsonCheck = tryParseRedisJson(content);
  valueDrawer.title = title;
  valueDrawer.content = content;
  valueDrawer.jsonPretty = jsonCheck.ok && jsonCheck.isStructured ? (jsonCheck.pretty ?? null) : null;
  valueDrawer.open = true;
}

// ==================== New Key Sheet ====================
function openNewKeyModal() {
  if (isReadOnly.value) {
    emit('notify', '当前 Redis 连接为只读模式，禁止新建 Key', true);
    return;
  }
  newKeyDraft.key = '';
  newKeyDraft.keyType = 'string';
  newKeyDraft.ttlStr = '-1';
  newKeyDraft.stringValue = '';
  newKeyDraft.hashEntries = [{ field: '', value: '' }];
  newKeyDraft.listItems = [''];
  newKeyDraft.setMembers = [''];
  newKeyDraft.zsetMembers = [{ member: '', score: '0' }];
  newKeyDraft.streamId = '*';
  newKeyDraft.streamFields = [{ field: '', value: '' }];
  newKeyOpen.value = true;
}

async function submitNewKey() {
  const cmds = newKeyPreviewCommands.value;
  if (cmds.length === 0) {
    emit('notify', '请填写 Key 名称与至少一项有效初始内容', true);
    return;
  }
  detailSaving.value = true;
  try {
    await runRedisSequence(cmds);
    const createdKey = newKeyDraft.key.trim();
    newKeyOpen.value = false;
    activeSubTab.value = 'keys';
    emit('notify', `已创建 Redis Key "${createdKey}"`);
    emit('keys-changed', props.profile.id, currentDb.value);
    await scanKeys(false);
    await selectAndLoadKey(createdKey);
  } catch (err) {
    emit('notify', `新建 Key 失败: ${String(err)}`, true);
  } finally {
    detailSaving.value = false;
  }
}

// ==================== Server Overview Dashboard ====================
async function loadServerOverview() {
  if (overviewLoading.value) return;
  overviewLoading.value = true;
  overviewError.value = '';
  try {
    const infoRes = await runRedisCmd('INFO', { limit: 1000 });
    const parsed = parseRedisInfoRows(infoRes.rows);
    serverOverview.value = parsed;
    const secs = Object.keys(parsed.sections);
    if (secs.length > 0 && !parsed.sections[activeInfoSection.value]) {
      activeInfoSection.value = secs[0];
    }
    try {
      const slowRes = await runRedisCmd('SLOWLOG GET 20', { limit: 50 });
      slowlogRows.value = slowRes.rows;
    } catch {
      slowlogRows.value = [];
    }
  } catch (err) {
    overviewError.value = String(err);
  } finally {
    overviewLoading.value = false;
  }
}

function jumpToDbFromOverview(db: string) {
  handleDbSwitch(db);
  activeSubTab.value = 'keys';
}

// ==================== Built-in Interactive CLI ====================
async function runCliCommand(overrideCmd?: string, confirmedDanger = false) {
  const raw = (overrideCmd ?? cliInput.value).trim();
  if (!raw || cliBusy.value) return;
  if (!confirmedDanger && /^\s*(FLUSHDB|FLUSHALL|SWAPDB)\b/i.test(raw)) {
    cliPendingDangerCmd.value = raw;
    return;
  }
  cliPendingDangerCmd.value = null;
  if (overrideCmd === undefined) {
    cliInput.value = '';
  }
  if (cliHistory.value[0] !== raw) {
    cliHistory.value = [raw, ...cliHistory.value.slice(0, 99)];
  }
  cliHistoryIdx.value = -1;

  cliBusy.value = true;
  const started = performance.now();
  try {
    const res = await runRedisCmd(raw, { limit: 500, trackLog: true, recordHistory: true });
    cliEntries.value = [
      ...cliEntries.value.slice(-49),
      {
        id: cliSeq++,
        db: res.summary.database || currentDb.value,
        command: raw,
        durationMs: res.summary.durationMs,
        ok: true,
        columns: res.columns,
        rows: res.rows,
      },
    ];
    // Sync DB if user ran SELECT N
    if (/^SELECT\s+\d+/i.test(raw) && res.summary.database) {
      currentDb.value = res.summary.database;
      emit('update:dbName', res.summary.database);
    }
  } catch (err) {
    cliEntries.value = [
      ...cliEntries.value.slice(-49),
      {
        id: cliSeq++,
        db: currentDb.value,
        command: raw,
        durationMs: Math.round(performance.now() - started),
        ok: false,
        error: String(err),
        columns: [],
        rows: [],
      },
    ];
  } finally {
    cliBusy.value = false;
    window.setTimeout(() => {
      if (cliOutputRef.value) {
        cliOutputRef.value.scrollTop = cliOutputRef.value.scrollHeight;
      }
    }, 20);
  }
}

function handleCliKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter') {
    e.preventDefault();
    void runCliCommand();
  } else if (e.key === 'ArrowUp') {
    if (cliHistory.value.length === 0) return;
    e.preventDefault();
    cliHistoryIdx.value = Math.min(cliHistory.value.length - 1, cliHistoryIdx.value + 1);
    cliInput.value = cliHistory.value[cliHistoryIdx.value] ?? '';
  } else if (e.key === 'ArrowDown') {
    if (cliHistoryIdx.value <= 0) {
      cliHistoryIdx.value = -1;
      cliInput.value = '';
      return;
    }
    e.preventDefault();
    cliHistoryIdx.value -= 1;
    cliInput.value = cliHistory.value[cliHistoryIdx.value] ?? '';
  }
}

// ==================== DB Switch & Split Resizer ====================
function handleDbSwitch(nextDb: string) {
  if (!nextDb || nextDb === currentDb.value) return;
  currentDb.value = nextDb;
  emit('update:dbName', nextDb);
  selectedKey.value = null;
  scanCursor.value = '0';
  void scanKeys(false);
}

function startSplitDrag(e: MouseEvent) {
  draggingSplit.value = true;
  splitStartX = e.clientX;
  splitStartWidth = keyPaneWidth.value;
  window.addEventListener('mousemove', onSplitDragMove);
  window.addEventListener('mouseup', stopSplitDrag);
}

function onSplitDragMove(e: MouseEvent) {
  if (!draggingSplit.value) return;
  const delta = e.clientX - splitStartX;
  keyPaneWidth.value = Math.max(230, Math.min(520, splitStartWidth + delta));
}

function stopSplitDrag() {
  if (!draggingSplit.value) return;
  draggingSplit.value = false;
  window.removeEventListener('mousemove', onSplitDragMove);
  window.removeEventListener('mouseup', stopSplitDrag);
}

function handleRefreshActiveTab() {
  if (activeSubTab.value === 'overview') {
    void loadServerOverview();
  } else if (activeSubTab.value === 'pubsub') {
    void refreshPubsubChannels(true);
  } else if (activeSubTab.value === 'cluster' || activeSubTab.value === 'memory') {
    void inspectClusterAndMemory(memorySampleSize.value);
  } else if (activeSubTab.value === 'keys') {
    void scanKeys(false);
    if (selectedKey.value) {
      void reloadSelectedKey();
    }
  }
}

// ==================== Watchers ====================
watch(
  () => props.profile.id,
  () => {
    currentDb.value = props.dbName || 'db0';
    selectedKey.value = null;
    scannedKeys.value = [];
    scanCursor.value = '0';
    serverOverview.value = null;
    void scanKeys(false);
    if (activeSubTab.value === 'overview') {
      void loadServerOverview();
    }
  },
  { immediate: true },
);

watch(
  () => props.dbName,
  (nextDb) => {
    if (nextDb && nextDb !== currentDb.value) {
      currentDb.value = nextDb;
      selectedKey.value = null;
      scanCursor.value = '0';
      void scanKeys(false);
    }
  },
);

watch(
  () => [props.externalSelectedKey, props.externalKeyTrigger] as const,
  ([extKey]) => {
    if (extKey && extKey.trim()) {
      activeSubTab.value = 'keys';
      void selectAndLoadKey(extKey.trim());
    }
  },
  { immediate: true },
);

watch(
  () => props.openNewKeyTrigger,
  (n) => {
    if (n && n > 0) {
      activeSubTab.value = 'keys';
      openNewKeyModal();
    }
  },
);

watch(activeSubTab, (tab) => {
  if (tab !== 'pubsub' && pubsubPolling.value) {
    togglePubsubPolling(false);
  }
  if (tab === 'overview' && !serverOverview.value) {
    void loadServerOverview();
  } else if (tab === 'pubsub') {
    void refreshPubsubChannels(false);
  } else if ((tab === 'cluster' || tab === 'memory') && !clusterMemoryReport.value) {
    void inspectClusterAndMemory(memorySampleSize.value);
  }
});
</script>

<template>
  <div class="redis-ws">
    <!-- ==================== Top Apple Workspace Strip ==================== -->
    <header class="redis-ws-header">
      <div class="redis-ws-identity">
        <span class="redis-ws-name" :title="`${profile.name} (${profileHostLabel})`">
          {{ profile.name }}
        </span>
        <span class="redis-ws-host">{{ profileHostLabel }}</span>
        <span
          v-if="profile.env && profile.env !== 'UNKNOWN'"
          class="pill"
          :class="
            profile.env === 'PROD'
              ? 'pill-prod'
              : profile.env === 'DEV'
                ? 'pill-dev'
                : 'pill-test'
          "
        >
          {{ profile.env }}
        </span>
        <span v-if="isReadOnly" class="pill pill-neutral">只读</span>

        <select
          class="redis-ws-db-select"
          :value="currentDb"
          title="切换 Redis 逻辑数据库 (db0–db15)"
          @change="handleDbSwitch(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="db in dbOptions" :key="db.name" :value="db.name">
            {{ db.name }}{{ db.count !== null ? ` (${db.count})` : '' }}
          </option>
        </select>
      </div>

      <div class="apple-segmented redis-ws-seg">
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'keys' }"
          @click="activeSubTab = 'keys'"
        >
          键值管理
        </button>
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'overview' }"
          @click="activeSubTab = 'overview'"
        >
          实例概览
        </button>
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'pubsub' }"
          @click="activeSubTab = 'pubsub'"
        >
          Pub/Sub
        </button>
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'cluster' }"
          @click="activeSubTab = 'cluster'"
        >
          集群 Slots
        </button>
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'memory' }"
          @click="activeSubTab = 'memory'"
        >
          内存与大 Key
        </button>
        <button
          class="apple-seg-btn"
          :class="{ active: activeSubTab === 'cli' }"
          @click="activeSubTab = 'cli'"
        >
          命令终端
        </button>
      </div>

      <div class="redis-ws-actions">
        <button
          v-if="!isReadOnly"
          class="btn btn-sm btn-primary"
          @click="openNewKeyModal"
        >
          + 新建 Key
        </button>
        <button
          class="btn btn-sm"
          :disabled="keysLoading || overviewLoading || detailLoading"
          @click="handleRefreshActiveTab"
        >
          刷新
        </button>
        <button
          class="btn btn-sm"
          title="切换到多标签脚本编辑器模式（可编写保存批量 Redis 命令脚本）"
          @click="emit('switch-to-console')"
        >
          脚本控制台
        </button>
      </div>
    </header>

    <!-- PROD Guard Banner -->
    <div v-if="profile.env === 'PROD'" class="prod-env-ribbon">
      <span>当前 Redis 属于 <strong>PROD 生产环境</strong>（{{ profile.name }}），所有扫描均采用非阻塞 SCAN，修改操作增量生效</span>
      <span>目标库: {{ currentDb }}</span>
    </div>

    <!-- ==================== Tab 1: Visual Key Explorer & Editor ==================== -->
    <div v-if="activeSubTab === 'keys'" class="redis-keys-body">
      <!-- Left Key Browser -->
      <aside class="redis-key-pane" :style="{ width: `${keyPaneWidth}px` }">
        <div class="redis-key-search-box">
          <input
            v-model="keySearchPattern"
            class="field redis-key-search-input"
            placeholder="通配符扫描，如 user:* 或 *"
            @keydown.enter="scanKeys(false)"
          />
          <button
            class="btn btn-sm"
            :disabled="keysLoading"
            @click="scanKeys(false)"
          >
            {{ keysLoading ? '扫描中' : '扫描' }}
          </button>
        </div>

        <div class="redis-type-chips">
          <button
            v-for="opt in [
              { id: 'all', label: '全部' },
              { id: 'string', label: 'STR' },
              { id: 'hash', label: 'HASH' },
              { id: 'list', label: 'LIST' },
              { id: 'set', label: 'SET' },
              { id: 'zset', label: 'ZSET' },
              { id: 'stream', label: 'STREAM' },
            ]"
            :key="opt.id"
            class="redis-filter-chip"
            :class="{ active: keyTypeFilter === opt.id }"
            @click="
              keyTypeFilter = opt.id as RedisKeyType | 'all';
              scanKeys(false);
            "
          >
            {{ opt.label }}
          </button>
        </div>

        <div class="redis-key-viewbar">
          <div class="apple-segmented redis-mini-seg">
            <button
              class="apple-seg-btn"
              :class="{ active: keyViewMode === 'tree' }"
              @click="keyViewMode = 'tree'"
            >
              树形
            </button>
            <button
              class="apple-seg-btn"
              :class="{ active: keyViewMode === 'list' }"
              @click="keyViewMode = 'list'"
            >
              列表
            </button>
          </div>
          <select
            v-if="keyViewMode === 'tree'"
            v-model="keyDelimiter"
            class="redis-delim-select"
            title="命名空间分隔符"
          >
            <option value=":">按 :</option>
            <option value="/">按 /</option>
            <option value=".">按 .</option>
          </select>
          <span class="redis-key-count">
            {{ filteredScannedKeys.length
            }}<template v-if="dbTotalKeyCount !== null"> / {{ dbTotalKeyCount }}</template>
          </span>
        </div>

        <!-- Scrollable Tree or Flat List -->
        <div class="redis-key-list">
          <div v-if="keysLoading && scannedKeys.length === 0" class="redis-pane-empty">
            正在非阻塞扫描 {{ currentDb }}...
          </div>
          <div v-else-if="filteredScannedKeys.length === 0" class="redis-pane-empty">
            <div>当前条件未匹配到 Key</div>
            <button
              v-if="keySearchPattern !== '*' || keyTypeFilter !== 'all'"
              class="btn btn-sm"
              style="margin-top: 8px"
              @click="
                keySearchPattern = '*';
                keyTypeFilter = 'all';
                scanKeys(false);
              "
            >
              重置筛选
            </button>
          </div>

          <!-- Namespace Tree Mode -->
          <template v-else-if="keyViewMode === 'tree'">
            <div
              v-for="row in flatKeyTreeRows"
              :key="row.node.id"
              class="redis-key-row"
              :class="{
                'is-folder': row.node.isFolder,
                selected: !row.node.isFolder && selectedKey === row.node.fullKey,
              }"
              :style="{ paddingLeft: `${10 + row.depth * 14}px` }"
              :title="row.node.fullKey || row.node.prefix"
              @click="
                row.node.isFolder
                  ? toggleFolder(row.node.id)
                  : row.node.fullKey && selectAndLoadKey(row.node.fullKey)
              "
            >
              <template v-if="row.node.isFolder">
                <span class="redis-chevron">{{ expandedFolders[row.node.id] ? '▾' : '›' }}</span>
                <span class="redis-folder-label">{{ row.node.label }}</span>
                <span class="redis-folder-count">{{ row.node.keyCount }}</span>
              </template>
              <template v-else>
                <span
                  class="redis-type-tag"
                  :class="`type-${normalizeRedisKeyType(row.node.meta?.tableType)}`"
                >
                  {{ redisTypeBadgeLabel(normalizeRedisKeyType(row.node.meta?.tableType)) }}
                </span>
                <span class="redis-key-label">{{ row.node.label }}</span>
                <span
                  v-if="
                    row.node.fullKey &&
                    (keyMetaByName.get(row.node.fullKey)?.ttl ?? -1) >= 0
                  "
                  class="redis-ttl-hint"
                >
                  {{ formatRedisTtl(keyMetaByName.get(row.node.fullKey)?.ttl) }}
                </span>
              </template>
            </div>
          </template>

          <!-- Flat List Mode -->
          <template v-else>
            <div
              v-for="item in filteredScannedKeys"
              :key="item.key"
              class="redis-key-row"
              :class="{ selected: selectedKey === item.key }"
              :title="item.key"
              @click="selectAndLoadKey(item.key)"
            >
              <span class="redis-type-tag" :class="`type-${item.keyType}`">
                {{ redisTypeBadgeLabel(item.keyType) }}
              </span>
              <span class="redis-key-label">{{ item.key }}</span>
              <span v-if="item.ttl !== null && item.ttl >= 0" class="redis-ttl-hint">
                {{ formatRedisTtl(item.ttl) }}
              </span>
            </div>
          </template>
        </div>

        <!-- Cursor Load More Footer -->
        <div class="redis-key-footer">
          <button
            v-if="scanCursor !== '0'"
            class="btn btn-sm"
            style="width: 100%"
            :disabled="keysLoading"
            @click="scanKeys(true)"
          >
            {{ keysLoading ? '正在继续扫描...' : `加载更多 Key（游标 ${scanCursor}）` }}
          </button>
          <span v-else class="redis-key-footer-hint">
            已扫描完当前匹配范围（非阻塞 SCAN）
          </span>
        </div>
      </aside>

      <!-- Drag Split Resizer -->
      <div
        class="resizer-v"
        :class="{ dragging: draggingSplit }"
        @mousedown="startSplitDrag"
      />

      <!-- Right Visual Value Inspector & Incremental Editor -->
      <section class="redis-detail-pane">
        <!-- Empty State -->
        <div v-if="!selectedKey" class="redis-detail-empty">
          <div class="redis-detail-empty-title">{{ profile.name }} · {{ currentDb }}</div>
          <div class="redis-detail-empty-sub">
            在左侧选择任意 Key 可视化查看和增量编辑内容；支持 String JSON 树、Hash、List、Set、ZSet 与 Stream。
          </div>
          <div class="redis-detail-empty-stats">
            <div class="redis-stat-pill">
              <span class="redis-stat-k">当前库</span>
              <span class="redis-stat-v">{{ currentDb }}</span>
            </div>
            <div class="redis-stat-pill">
              <span class="redis-stat-k">库总键数</span>
              <span class="redis-stat-v">{{ dbTotalKeyCount ?? scannedKeys.length }}</span>
            </div>
            <div class="redis-stat-pill">
              <span class="redis-stat-k">已扫描</span>
              <span class="redis-stat-v">{{ scannedKeys.length }}</span>
            </div>
          </div>
          <div class="redis-detail-empty-actions">
            <button v-if="!isReadOnly" class="btn btn-sm btn-primary" @click="openNewKeyModal">
              + 新建 Key
            </button>
            <button class="btn btn-sm" @click="activeSubTab = 'overview'">查看实例概览</button>
            <button class="btn btn-sm" @click="activeSubTab = 'cli'">打开命令终端</button>
          </div>
        </div>

        <!-- Active Key Visual Editor -->
        <template v-else>
          <!-- Key Header -->
          <div class="redis-detail-head">
            <div class="redis-detail-title-row">
              <span class="redis-type-pill" :class="`type-${detailType}`">
                {{ detailType.toUpperCase() }}
              </span>

              <template v-if="renamingKey">
                <input
                  v-model="renameDraft"
                  class="field redis-rename-input"
                  @keydown.enter="confirmRenameKey"
                  @keydown.esc="renamingKey = false"
                />
                <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="confirmRenameKey">
                  确定
                </button>
                <button class="btn btn-sm" @click="renamingKey = false">取消</button>
              </template>
              <template v-else>
                <span class="redis-detail-key-name" :title="selectedKey">{{ selectedKey }}</span>
              </template>

              <div class="redis-detail-head-actions">
                <button
                  class="btn btn-sm"
                  :class="{ active: editingTtl }"
                  :title="isReadOnly ? '剩余过期时间' : '点击修改 TTL 过期时间'"
                  @click="editingTtl ? (editingTtl = false) : openTtlInline()"
                >
                  TTL: {{ formatRedisTtl(detailTtl) }}
                </button>
                <button class="btn btn-sm" @click="emit('copy-text', selectedKey)">复制 Key</button>
                <button v-if="!isReadOnly && !renamingKey" class="btn btn-sm" @click="openRenameInline">
                  重命名
                </button>
                <button class="btn btn-sm" :disabled="detailLoading" @click="reloadSelectedKey">
                  刷新
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm redis-danger-btn"
                  @click="confirmDeleteOpen = !confirmDeleteOpen"
                >
                  删除
                </button>
              </div>
            </div>

            <!-- Metadata Strip -->
            <div class="redis-detail-meta-row">
              <span>
                {{
                  detailType === 'string'
                    ? `大小: ${formatRedisBytes(detailLength)}`
                    : `元素数: ${detailLength ?? '-'}`
                }}
              </span>
              <span class="redis-meta-dot" />
              <span>内存占用: {{ formatRedisBytes(detailMemoryBytes) }}</span>
              <span class="redis-meta-dot" />
              <span>内部编码: {{ detailEncoding }}</span>
              <span v-if="detailTtl > 0" class="redis-meta-dot" />
              <span v-if="detailTtl > 0">剩余秒数: {{ detailTtl }}s</span>
            </div>

            <!-- Inline TTL Popover Bar -->
            <div v-if="editingTtl" class="redis-inline-bar">
              <span class="redis-inline-label">设置 TTL（秒，-1 为永久）</span>
              <input
                v-model="ttlDraftSec"
                class="field"
                style="width: 110px"
                type="number"
                @keydown.enter="applyTtlChange()"
              />
              <button class="btn btn-sm" @click="applyTtlChange(-1)">永久</button>
              <button class="btn btn-sm" @click="applyTtlChange(60)">60s</button>
              <button class="btn btn-sm" @click="applyTtlChange(300)">5m</button>
              <button class="btn btn-sm" @click="applyTtlChange(3600)">1h</button>
              <button class="btn btn-sm" @click="applyTtlChange(86400)">1d</button>
              <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="applyTtlChange()">
                应用
              </button>
              <button class="btn btn-sm" @click="editingTtl = false">取消</button>
            </div>

            <!-- Inline Delete Confirmation Bar -->
            <div v-if="confirmDeleteOpen" class="redis-inline-bar redis-inline-danger">
              <span>确认通过非阻塞 UNLINK 永久删除 Key "{{ selectedKey }}"？</span>
              <button class="btn btn-sm redis-danger-solid" :disabled="detailSaving" @click="confirmDeleteKey">
                确认删除
              </button>
              <button class="btn btn-sm" @click="confirmDeleteOpen = false">取消</button>
            </div>
          </div>

          <!-- Error / Loading Body -->
          <div v-if="detailLoading" class="redis-pane-empty">正在读取 Key 内容...</div>
          <div v-else-if="detailError" class="redis-pane-empty redis-error-text">{{ detailError }}</div>

          <!-- ==================== 1. STRING Visual Editor ==================== -->
          <div v-else-if="detailType === 'string'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <div class="apple-segmented redis-mini-seg">
                <button
                  class="apple-seg-btn"
                  :class="{ active: stringViewMode === 'text' }"
                  @click="stringViewMode = 'text'"
                >
                  文本
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: stringViewMode === 'json' }"
                  @click="stringViewMode = 'json'"
                >
                  JSON
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: stringViewMode === 'tree' }"
                  :disabled="!stringJsonResult.isStructured"
                  title="仅当内容为 JSON 对象或数组时可用"
                  @click="stringViewMode = 'tree'"
                >
                  JSON 树
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: stringViewMode === 'hex' }"
                  @click="stringViewMode = 'hex'"
                >
                  Hex
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: stringViewMode === 'payload' }"
                  title="自动识别 Base64 / JWT / Gzip / Zlib / Zstd / Snappy / MessagePack / Protobuf"
                  @click="stringViewMode = 'payload'"
                >
                  载荷解码{{
                    stringInstantPayload.jwt ||
                    stringInstantPayload.compression ||
                    stringInstantPayload.finalFormat === 'msgpack' ||
                    stringInstantPayload.finalFormat === 'protobuf'
                      ? ' ●'
                      : ''
                  }}
                </button>
              </div>

              <div class="redis-subtoolbar-right">
                <span v-if="stringJsonResult.ok && stringJsonResult.isStructured" class="pill pill-dev">
                  JSON 有效
                </span>
                <span class="redis-muted-meta">{{ formatRedisBytes(stringByteLen) }}</span>
                <button
                  v-if="stringViewMode !== 'hex' && stringViewMode !== 'tree'"
                  class="btn btn-sm"
                  @click="formatStringJson(true)"
                >
                  格式化 JSON
                </button>
                <button
                  v-if="stringViewMode !== 'hex' && stringViewMode !== 'tree'"
                  class="btn btn-sm"
                  @click="formatStringJson(false)"
                >
                  压缩
                </button>
                <button class="btn btn-sm" @click="emit('copy-text', stringDraft)">复制值</button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  :disabled="!stringDirty || detailSaving"
                  title="保存修改（存在 TTL 时自动保留剩余过期时间）"
                  @click="saveStringValue"
                >
                  {{ detailSaving ? '保存中...' : '保存 (SET)' }}
                </button>
              </div>
            </div>

            <!-- JSON Tree Mode -->
            <div v-if="stringViewMode === 'tree'" class="redis-json-tree-wrap">
              <div class="redis-json-tree-bar">
                <input
                  v-model="jsonTreeSearch"
                  class="field"
                  style="max-width: 280px"
                  placeholder="筛选 JSON 字段名或值..."
                />
                <button class="btn btn-sm" @click="expandAllJsonNodes">全部展开</button>
                <button class="btn btn-sm" @click="collapseAllJsonNodes">全部折叠</button>
              </div>
              <div class="redis-json-tree-list">
                <div
                  v-for="node in jsonTreeRows"
                  :key="node.path"
                  class="redis-json-row"
                  :style="{ paddingLeft: `${12 + node.depth * 18}px` }"
                  @click="node.isExpandable ? toggleJsonNode(node.path) : emit('copy-text', node.valueText)"
                >
                  <span class="redis-chevron">{{ node.isExpandable ? (node.isExpanded ? '▾' : '›') : '' }}</span>
                  <span class="redis-json-key">{{ node.keyLabel }}</span>
                  <span class="redis-json-colon">:</span>
                  <span class="redis-json-val" :class="`jkind-${node.kind}`">{{ node.valueText }}</span>
                </div>
              </div>
            </div>

            <!-- Hex Dump Mode -->
            <pre v-else-if="stringViewMode === 'hex'" class="redis-hex-view">{{ stringHexDump }}</pre>

            <!-- Encoded / Compressed / Serialized Payload Inspector -->
            <div v-else-if="stringViewMode === 'payload'" class="redis-payload-panel">
              <div class="redis-payload-head">
                <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                  <span
                    v-for="step in (payloadDeepResult?.detectedChain ?? stringInstantPayload.detectedChain)"
                    :key="`rp-${step}`"
                    class="pill pill-accent"
                  >
                    {{ step.toUpperCase() }}
                  </span>
                  <span
                    v-if="stringInstantPayload.jwt"
                    class="pill"
                    :class="stringInstantPayload.jwt.expired ? 'pill-prod' : 'pill-dev'"
                  >
                    JWT {{ stringInstantPayload.jwt.algorithm }} · {{ stringInstantPayload.jwt.expirySummary }}
                  </span>
                  <span v-if="stringInstantPayload.compression" class="pill pill-test">
                    {{ stringInstantPayload.compression.label }}
                  </span>
                </div>
                <div style="display: flex; gap: 6px">
                  <button
                    type="button"
                    class="btn btn-sm"
                    :disabled="payloadDeepLoading"
                    @click="runRedisDeepPayloadDecode()"
                  >
                    {{ payloadDeepLoading ? '解码中...' : '原生深度解码' }}
                  </button>
                  <button type="button" class="btn btn-sm btn-primary" @click="copyRedisDecodedPayloadJson">
                    一键复制 JSON
                  </button>
                </div>
              </div>
              <div v-if="payloadDeepError" class="redis-error-text" style="font-size: 12px">{{ payloadDeepError }}</div>
              <div class="redis-proto-map-row">
                <label class="redis-muted-meta">自定义 .proto 字段映射（1=user_id 或 JSON）：</label>
                <input
                  v-model="payloadProtoMapText"
                  class="field"
                  style="flex: 1"
                  placeholder="例如：1=user_id, 或留空按 wire tag 显示"
                />
              </div>
              <pre class="redis-drawer-pre">{{
                payloadDeepResult?.finalPreview || stringInstantPayload.finalPreview || '(空内容)'
              }}</pre>
            </div>

            <!-- Text / JSON Editor Mode -->
            <textarea
              v-else
              v-model="stringDraft"
              class="redis-string-textarea"
              :readonly="isReadOnly"
              spellcheck="false"
              placeholder="(空字符串)"
            />
          </div>

          <!-- ==================== 2. HASH Visual Editor ==================== -->
          <div v-else-if="detailType === 'hash'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <input
                v-model="hashFilter"
                class="field"
                style="max-width: 260px"
                placeholder="筛选已加载字段或值..."
              />
              <div class="redis-subtoolbar-right">
                <span class="redis-muted-meta">已加载 {{ hashRows.length }} 项</span>
                <button
                  v-if="hashCursor !== '0'"
                  class="btn btn-sm"
                  :disabled="detailLoading"
                  @click="loadHashEntries(true)"
                >
                  加载更多 (HSCAN)
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  @click="hashAddOpen = !hashAddOpen"
                >
                  + 新增字段
                </button>
              </div>
            </div>

            <div v-if="hashAddOpen" class="redis-inline-bar">
              <input v-model="hashAddDraft.field" class="field" style="width: 180px" placeholder="Field 名称" />
              <input v-model="hashAddDraft.value" class="field" style="flex: 1" placeholder="Value 内容" />
              <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="addHashRow">
                添加 (HSET)
              </button>
              <button class="btn btn-sm" @click="hashAddOpen = false">取消</button>
            </div>

            <div class="redis-table-wrap">
              <table class="redis-table">
                <thead>
                  <tr>
                    <th style="width: 28%">Field</th>
                    <th>Value</th>
                    <th style="width: 170px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in filteredHashRows" :key="row.field">
                    <template v-if="hashEditingField === row.field">
                      <td><input v-model="hashEditDraft.field" class="field" /></td>
                      <td><input v-model="hashEditDraft.value" class="field" /></td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="saveHashRowEdit">
                          保存
                        </button>
                        <button class="btn btn-sm" @click="hashEditingField = null">取消</button>
                      </td>
                    </template>
                    <template v-else>
                      <td class="redis-mono-cell">{{ row.field }}</td>
                      <td
                        class="redis-mono-cell redis-value-cell"
                        title="点击展开检视完整内容"
                        @click="openValueDrawer(`Hash · ${row.field}`, row.value)"
                      >
                        {{ row.value }}
                      </td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm" @click="emit('copy-text', row.value)">复制</button>
                        <button v-if="!isReadOnly" class="btn btn-sm" @click="startEditHashRow(row)">编辑</button>
                        <button
                          v-if="!isReadOnly"
                          class="btn btn-sm redis-danger-btn"
                          :disabled="detailSaving"
                          @click="deleteHashRow(row.field)"
                        >
                          删除
                        </button>
                      </td>
                    </template>
                  </tr>
                  <tr v-if="filteredHashRows.length === 0">
                    <td colspan="3" class="redis-table-empty">暂无匹配的 Hash 字段</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- ==================== 3. LIST Visual Editor ==================== -->
          <div v-else-if="detailType === 'list'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <input
                v-model="listFilter"
                class="field"
                style="max-width: 260px"
                placeholder="筛选索引或值..."
              />
              <div class="redis-subtoolbar-right">
                <span class="redis-muted-meta">已加载 {{ listRows.length }} 项</span>
                <button v-if="listHasMore" class="btn btn-sm" @click="loadListEntries(true)">
                  加载更多
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  @click="listAddOpen = !listAddOpen"
                >
                  + 插入元素
                </button>
              </div>
            </div>

            <div v-if="listAddOpen" class="redis-inline-bar">
              <select v-model="listAddDirection" class="field" style="width: 130px">
                <option value="tail">尾部追加 (RPUSH)</option>
                <option value="head">头部插入 (LPUSH)</option>
              </select>
              <input
                v-model="listAddValue"
                class="field"
                style="flex: 1"
                placeholder="输入元素内容"
                @keydown.enter="pushListItem"
              />
              <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="pushListItem">
                执行
              </button>
              <button class="btn btn-sm" @click="listAddOpen = false">取消</button>
            </div>

            <div class="redis-table-wrap">
              <table class="redis-table">
                <thead>
                  <tr>
                    <th style="width: 80px">Index</th>
                    <th>Value</th>
                    <th style="width: 170px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in filteredListRows" :key="row.index">
                    <td class="redis-mono-cell redis-num-cell">{{ row.index }}</td>
                    <template v-if="listEditingIndex === row.index">
                      <td><input v-model="listEditValue" class="field" /></td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="saveListRowEdit">
                          保存
                        </button>
                        <button class="btn btn-sm" @click="listEditingIndex = null">取消</button>
                      </td>
                    </template>
                    <template v-else>
                      <td
                        class="redis-mono-cell redis-value-cell"
                        @click="openValueDrawer(`List[${row.index}]`, row.value)"
                      >
                        {{ row.value }}
                      </td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm" @click="emit('copy-text', row.value)">复制</button>
                        <button v-if="!isReadOnly" class="btn btn-sm" @click="startEditListRow(row)">编辑</button>
                        <button
                          v-if="!isReadOnly"
                          class="btn btn-sm redis-danger-btn"
                          :disabled="detailSaving"
                          @click="deleteListItem(row.value)"
                        >
                          移除
                        </button>
                      </td>
                    </template>
                  </tr>
                  <tr v-if="filteredListRows.length === 0">
                    <td colspan="3" class="redis-table-empty">暂无匹配的 List 元素</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- ==================== 4. SET Visual Editor ==================== -->
          <div v-else-if="detailType === 'set'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <input
                v-model="setFilter"
                class="field"
                style="max-width: 260px"
                placeholder="筛选 Set 成员..."
              />
              <div class="redis-subtoolbar-right">
                <span class="redis-muted-meta">已加载 {{ setMembers.length }} 项</span>
                <button v-if="setCursor !== '0'" class="btn btn-sm" @click="loadSetEntries(true)">
                  加载更多 (SSCAN)
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  @click="setAddOpen = !setAddOpen"
                >
                  + 添加成员
                </button>
              </div>
            </div>

            <div v-if="setAddOpen" class="redis-inline-bar">
              <input
                v-model="setAddValue"
                class="field"
                style="flex: 1"
                placeholder="输入新成员值"
                @keydown.enter="addSetMember"
              />
              <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="addSetMember">
                添加 (SADD)
              </button>
              <button class="btn btn-sm" @click="setAddOpen = false">取消</button>
            </div>

            <div class="redis-table-wrap">
              <table class="redis-table">
                <thead>
                  <tr>
                    <th style="width: 70px">#</th>
                    <th>Member</th>
                    <th style="width: 170px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(member, idx) in filteredSetMembers" :key="member">
                    <td class="redis-mono-cell redis-num-cell">{{ idx + 1 }}</td>
                    <template v-if="setEditingMember === member">
                      <td><input v-model="setEditValue" class="field" /></td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="saveSetMemberEdit">
                          保存
                        </button>
                        <button class="btn btn-sm" @click="setEditingMember = null">取消</button>
                      </td>
                    </template>
                    <template v-else>
                      <td
                        class="redis-mono-cell redis-value-cell"
                        @click="openValueDrawer('Set 成员', member)"
                      >
                        {{ member }}
                      </td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm" @click="emit('copy-text', member)">复制</button>
                        <button v-if="!isReadOnly" class="btn btn-sm" @click="startEditSetMember(member)">
                          编辑
                        </button>
                        <button
                          v-if="!isReadOnly"
                          class="btn btn-sm redis-danger-btn"
                          :disabled="detailSaving"
                          @click="deleteSetMember(member)"
                        >
                          删除
                        </button>
                      </td>
                    </template>
                  </tr>
                  <tr v-if="filteredSetMembers.length === 0">
                    <td colspan="3" class="redis-table-empty">暂无匹配的 Set 成员</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- ==================== 5. ZSET Visual Editor ==================== -->
          <div v-else-if="detailType === 'zset'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <input
                v-model="zsetFilter"
                class="field"
                style="max-width: 240px"
                placeholder="筛选 Member 或 Score..."
              />
              <div class="apple-segmented redis-mini-seg">
                <button
                  class="apple-seg-btn"
                  :class="{ active: !zsetDesc }"
                  @click="
                    zsetDesc = false;
                    loadZsetEntries(false);
                  "
                >
                  分数升序
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: zsetDesc }"
                  @click="
                    zsetDesc = true;
                    loadZsetEntries(false);
                  "
                >
                  分数降序
                </button>
              </div>
              <div class="redis-subtoolbar-right">
                <span class="redis-muted-meta">已加载 {{ zsetRows.length }} 项</span>
                <button v-if="zsetHasMore" class="btn btn-sm" @click="loadZsetEntries(true)">
                  加载更多
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  @click="zsetAddOpen = !zsetAddOpen"
                >
                  + 添加成员
                </button>
              </div>
            </div>

            <div v-if="zsetAddOpen" class="redis-inline-bar">
              <input v-model="zsetAddDraft.member" class="field" style="flex: 1" placeholder="Member 名称" />
              <input v-model="zsetAddDraft.score" class="field" style="width: 120px" placeholder="Score 分值" />
              <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="addZsetMember">
                添加 (ZADD)
              </button>
              <button class="btn btn-sm" @click="zsetAddOpen = false">取消</button>
            </div>

            <div class="redis-table-wrap">
              <table class="redis-table">
                <thead>
                  <tr>
                    <th style="width: 70px">Rank</th>
                    <th>Member</th>
                    <th style="width: 140px">Score</th>
                    <th style="width: 170px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in filteredZsetRows" :key="row.member">
                    <td class="redis-mono-cell redis-num-cell">{{ row.rank }}</td>
                    <template v-if="zsetEditingMember === row.member">
                      <td><input v-model="zsetEditDraft.member" class="field" /></td>
                      <td><input v-model="zsetEditDraft.score" class="field" /></td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="saveZsetRowEdit">
                          保存
                        </button>
                        <button class="btn btn-sm" @click="zsetEditingMember = null">取消</button>
                      </td>
                    </template>
                    <template v-else>
                      <td
                        class="redis-mono-cell redis-value-cell"
                        @click="openValueDrawer(`ZSet · Score ${row.score}`, row.member)"
                      >
                        {{ row.member }}
                      </td>
                      <td class="redis-mono-cell redis-num-cell">{{ row.score }}</td>
                      <td class="redis-cell-actions">
                        <button class="btn btn-sm" @click="emit('copy-text', row.member)">复制</button>
                        <button v-if="!isReadOnly" class="btn btn-sm" @click="startEditZsetRow(row)">编辑</button>
                        <button
                          v-if="!isReadOnly"
                          class="btn btn-sm redis-danger-btn"
                          :disabled="detailSaving"
                          @click="deleteZsetMember(row.member)"
                        >
                          删除
                        </button>
                      </td>
                    </template>
                  </tr>
                  <tr v-if="filteredZsetRows.length === 0">
                    <td colspan="4" class="redis-table-empty">暂无匹配的 ZSet 成员</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- ==================== 6. STREAM Visual Viewer & Producer ==================== -->
          <div v-else-if="detailType === 'stream'" class="redis-editor-body">
            <div class="redis-subtoolbar">
              <div class="apple-segmented redis-mini-seg">
                <button
                  class="apple-seg-btn"
                  :class="{ active: streamReverse }"
                  @click="
                    streamReverse = true;
                    loadStreamEntries();
                  "
                >
                  最新优先 (XREVRANGE)
                </button>
                <button
                  class="apple-seg-btn"
                  :class="{ active: !streamReverse }"
                  @click="
                    streamReverse = false;
                    loadStreamEntries();
                  "
                >
                  最早优先 (XRANGE)
                </button>
              </div>
              <div class="redis-subtoolbar-right">
                <span class="redis-muted-meta">显示最近 {{ streamRows.length }} 条</span>
                <button
                  v-if="streamRows.length >= streamLimit"
                  class="btn btn-sm"
                  @click="
                    streamLimit += 100;
                    loadStreamEntries();
                  "
                >
                  多加载 100 条
                </button>
                <button
                  v-if="!isReadOnly"
                  class="btn btn-sm btn-primary"
                  @click="streamAddOpen = !streamAddOpen"
                >
                  + 追加消息 (XADD)
                </button>
              </div>
            </div>

            <div v-if="streamAddOpen" class="redis-stream-composer">
              <div class="redis-inline-bar" style="border-bottom: none; padding: 0">
                <span class="redis-inline-label">Entry ID</span>
                <input v-model="streamAddId" class="field" style="width: 140px" placeholder="* 自动生成" />
                <button
                  class="btn btn-sm"
                  @click="streamAddPairs.push({ field: '', value: '' })"
                >
                  + 字段
                </button>
                <button class="btn btn-sm btn-primary" :disabled="detailSaving" @click="addStreamEntry">
                  发送 (XADD)
                </button>
                <button class="btn btn-sm" @click="streamAddOpen = false">取消</button>
              </div>
              <div
                v-for="(pair, pIdx) in streamAddPairs"
                :key="pIdx"
                style="display: flex; gap: 6px; margin-top: 6px"
              >
                <input v-model="pair.field" class="field" style="width: 180px" placeholder="Field" />
                <input v-model="pair.value" class="field" style="flex: 1" placeholder="Value" />
                <button
                  v-if="streamAddPairs.length > 1"
                  class="btn btn-sm"
                  @click="streamAddPairs.splice(pIdx, 1)"
                >
                  ×
                </button>
              </div>
            </div>

            <div class="redis-table-wrap">
              <table class="redis-table">
                <thead>
                  <tr>
                    <th style="width: 165px">Entry ID</th>
                    <th style="width: 175px">消息时间</th>
                    <th>Fields</th>
                    <th style="width: 120px">操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in streamRows" :key="row.id">
                    <td class="redis-mono-cell">{{ row.id }}</td>
                    <td class="redis-mono-cell redis-num-cell">{{ row.timeLabel }}</td>
                    <td
                      class="redis-value-cell"
                      @click="openValueDrawer(`Stream · ${row.id}`, row.rawFields)"
                    >
                      <div class="redis-kv-pills">
                        <span v-for="([fk, fv], idx) in row.pairs" :key="idx" class="redis-kv-pill">
                          <strong>{{ fk }}</strong>: {{ fv }}
                        </span>
                      </div>
                    </td>
                    <td class="redis-cell-actions">
                      <button class="btn btn-sm" @click="emit('copy-text', row.rawFields)">复制</button>
                      <button
                        v-if="!isReadOnly"
                        class="btn btn-sm redis-danger-btn"
                        :disabled="detailSaving"
                        @click="deleteStreamEntry(row.id)"
                      >
                        删除
                      </button>
                    </td>
                  </tr>
                  <tr v-if="streamRows.length === 0">
                    <td colspan="4" class="redis-table-empty">Stream 暂无消息条目</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div v-else class="redis-pane-empty">
            该 Key 类型 ({{ detailType }}) 暂不支持图形化编辑，可切换至「命令终端」直接操作。
          </div>

          <!-- Command Audit Footer -->
          <div v-if="lastCommandLog" class="redis-cmd-footer">
            <span class="redis-cmd-badge">{{ lastCommandLog.durationMs }} ms</span>
            <code class="redis-cmd-text" :title="lastCommandLog.command">
              {{ lastCommandLog.command }}
            </code>
            <button class="btn btn-sm" @click="emit('copy-text', lastCommandLog.command)">
              复制命令
            </button>
          </div>
        </template>
      </section>
    </div>

    <!-- ==================== Tab 2: Server Overview Visual Dashboard ==================== -->
    <div v-else-if="activeSubTab === 'overview'" class="redis-overview-body">
      <div v-if="overviewLoading && !serverOverview" class="redis-pane-empty">
        正在采集 Redis 实例运行指标...
      </div>
      <div v-else-if="overviewError" class="redis-pane-empty redis-error-text">
        {{ overviewError }}
      </div>
      <template v-else-if="serverOverview">
        <!-- KPI Grid -->
        <div class="redis-kpi-grid">
          <div class="redis-kpi-card">
            <div class="redis-kpi-label">版本与运行模式</div>
            <div class="redis-kpi-value">Redis {{ serverOverview.version }}</div>
            <div class="redis-kpi-sub">
              {{ serverOverview.mode }} · {{ serverOverview.role }} · 已运行 {{ serverOverview.uptimeLabel }}
            </div>
          </div>

          <div class="redis-kpi-card">
            <div class="redis-kpi-label">内存使用</div>
            <div class="redis-kpi-value">{{ serverOverview.usedMemoryHuman }}</div>
            <div class="redis-kpi-sub">
              峰值 {{ serverOverview.usedMemoryPeakHuman }} · 上限 {{ serverOverview.maxMemoryHuman }} · 碎片率
              {{ serverOverview.memFragmentationRatio }}
            </div>
          </div>

          <div class="redis-kpi-card">
            <div class="redis-kpi-label">实时吞吐 (OPS/s)</div>
            <div class="redis-kpi-value">{{ serverOverview.opsPerSec.toLocaleString() }}</div>
            <div class="redis-kpi-sub">
              累计处理 {{ serverOverview.totalCommandsProcessed.toLocaleString() }} 次命令
            </div>
          </div>

          <div class="redis-kpi-card">
            <div class="redis-kpi-label">缓存命中率</div>
            <div class="redis-kpi-value">
              {{ serverOverview.hitRatePct !== null ? `${serverOverview.hitRatePct}%` : '-' }}
            </div>
            <div v-if="serverOverview.hitRatePct !== null" class="redis-progress-track">
              <div
                class="redis-progress-fill"
                :style="{ width: `${Math.min(100, Math.max(0, serverOverview.hitRatePct))}%` }"
              />
            </div>
            <div class="redis-kpi-sub">
              命中 {{ serverOverview.keyspaceHits.toLocaleString() }} · 未命中
              {{ serverOverview.keyspaceMisses.toLocaleString() }}
            </div>
          </div>

          <div class="redis-kpi-card">
            <div class="redis-kpi-label">活跃客户端连接</div>
            <div class="redis-kpi-value">{{ serverOverview.connectedClients }}</div>
            <div class="redis-kpi-sub">
              上限 {{ serverOverview.maxClients || '-' }} · 阻塞客户端 {{ serverOverview.blockedClients }}
            </div>
          </div>

          <div class="redis-kpi-card">
            <div class="redis-kpi-label">键空间与持久化</div>
            <div class="redis-kpi-value">{{ serverOverview.totalKeys.toLocaleString() }} Keys</div>
            <div class="redis-kpi-sub">
              AOF: {{ serverOverview.aofEnabled ? '已开启' : '未开启' }} · RDB:
              {{ serverOverview.rdbLastSaveStatus }}
            </div>
          </div>
        </div>

        <!-- Keyspace Distribution -->
        <div class="redis-section-card">
          <div class="redis-section-head">
            <span class="redis-section-title">逻辑库 Keyspace 分布（点击任意库切换浏览）</span>
            <span class="redis-muted-meta">{{ serverOverview.keyspaceDbs.length }} 个非空库</span>
          </div>
          <div v-if="serverOverview.keyspaceDbs.length === 0" class="redis-table-empty">
            当前实例所有逻辑库均为空
          </div>
          <table v-else class="redis-table">
            <thead>
              <tr>
                <th style="width: 110px">数据库</th>
                <th style="width: 130px">Key 总数</th>
                <th style="width: 130px">带 TTL Key</th>
                <th style="width: 160px">平均 TTL</th>
                <th>占比</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="ks in serverOverview.keyspaceDbs"
                :key="ks.db"
                class="redis-clickable-row"
                @click="jumpToDbFromOverview(ks.db)"
              >
                <td class="redis-mono-cell">
                  <strong>{{ ks.db }}</strong>
                </td>
                <td class="redis-mono-cell redis-num-cell">{{ ks.keys.toLocaleString() }}</td>
                <td class="redis-mono-cell redis-num-cell">{{ ks.expires.toLocaleString() }}</td>
                <td class="redis-mono-cell">
                  {{ ks.avgTtlMs > 0 ? formatRedisTtl(Math.round(ks.avgTtlMs / 1000)) : '-' }}
                </td>
                <td>
                  <div class="redis-progress-track">
                    <div
                      class="redis-progress-fill"
                      :style="{
                        width: `${serverOverview.totalKeys > 0 ? Math.max(2, (ks.keys / serverOverview.totalKeys) * 100) : 0}%`,
                      }"
                    />
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- Slowlog -->
        <div v-if="slowlogRows.length > 0" class="redis-section-card">
          <div class="redis-section-head">
            <span class="redis-section-title">最近慢查询日志 (SLOWLOG GET 20)</span>
            <span class="redis-muted-meta">{{ slowlogRows.length }} 条</span>
          </div>
          <table class="redis-table">
            <thead>
              <tr>
                <th style="width: 70px">#</th>
                <th>记录详情</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(sr, sIdx) in slowlogRows" :key="sIdx">
                <td class="redis-mono-cell redis-num-cell">{{ sIdx + 1 }}</td>
                <td class="redis-mono-cell">{{ sr.value ?? JSON.stringify(sr) }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- Detailed INFO Sections -->
        <div class="redis-section-card">
          <div class="redis-section-head">
            <div class="redis-type-chips" style="padding: 0; border: none">
              <button
                v-for="sec in infoSectionNames"
                :key="sec"
                class="redis-filter-chip"
                :class="{ active: activeInfoSection === sec }"
                @click="activeInfoSection = sec"
              >
                {{ sec }}
              </button>
            </div>
            <input
              v-model="infoSearch"
              class="field"
              style="width: 210px"
              placeholder="筛选参数名或值..."
            />
          </div>
          <table class="redis-table">
            <thead>
              <tr>
                <th style="width: 36%">Property</th>
                <th>Value</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in activeInfoRows" :key="item.property">
                <td class="redis-mono-cell">{{ item.property }}</td>
                <td class="redis-mono-cell">{{ item.value }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </div>

    <!-- ==================== Tab 2.1: Pub/Sub Publish & Channel Listener ==================== -->
    <div v-else-if="activeSubTab === 'pubsub'" class="redis-overview-body">
      <div class="redis-section-card">
        <div class="redis-section-head">
          <span class="redis-section-title">Pub/Sub 消息发布调试台</span>
          <div style="display: flex; gap: 6px; align-items: center">
            <button class="btn btn-sm" @click="formatPubsubJson">格式化 JSON</button>
            <button
              class="btn btn-sm btn-primary"
              :disabled="pubsubPublishing || isReadOnly"
              @click="publishToRedisChannel"
            >
              {{ pubsubPublishing ? '发布中...' : '发送 PUBLISH' }}
            </button>
          </div>
        </div>
        <div style="padding: 12px 14px; display: flex; flex-direction: column; gap: 8px">
          <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
            <span class="redis-muted-meta">频道名</span>
            <input
              v-model="pubsubChannel"
              class="field redis-mono-cell"
              style="flex: 1; min-width: 220px"
              placeholder="例如 orders:created 或 cache:invalidate"
            />
          </div>
          <textarea
            v-model="pubsubMessage"
            class="field redis-mono-cell"
            rows="4"
            placeholder="输入要发布到该频道的消息负载（支持 JSON 或纯文本）..."
          />
        </div>
      </div>

      <div class="redis-section-card">
        <div class="redis-section-head">
          <span class="redis-section-title">
            活跃频道与订阅监听监控 ({{ pubsubActiveChannels.length }} 频道 · 模式订阅 {{ pubsubNumPat }})
          </span>
          <div style="display: flex; gap: 6px; align-items: center; flex-wrap: wrap">
            <input
              v-model="pubsubPatternFilter"
              class="field redis-mono-cell"
              style="width: 140px"
              placeholder="通配符 *"
              @keydown.enter="refreshPubsubChannels(true)"
            />
            <label style="display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; cursor: pointer">
              <input
                type="checkbox"
                :checked="pubsubPolling"
                @change="togglePubsubPolling(($event.target as HTMLInputElement).checked)"
              />
              <span>每 3 秒监听刷新</span>
            </label>
            <button class="btn btn-sm" @click="refreshPubsubChannels(true)">立即探测频道</button>
          </div>
        </div>
        <table class="redis-table">
          <thead>
            <tr>
              <th>活跃频道名称</th>
              <th style="width: 120px">订阅者数</th>
              <th style="width: 140px">快捷操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="ch in pubsubActiveChannels" :key="ch.channel">
              <td class="redis-mono-cell">{{ ch.channel }}</td>
              <td class="redis-mono-cell redis-num-cell">{{ ch.subscribers }}</td>
              <td>
                <button class="btn btn-sm" @click="pubsubChannel = ch.channel">选为发布频道</button>
              </td>
            </tr>
            <tr v-if="pubsubActiveChannels.length === 0">
              <td colspan="3" class="redis-table-empty">当前未探测到活跃订阅频道</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="redis-section-card">
        <div class="redis-section-head">
          <span class="redis-section-title">发布与监听事件流 ({{ pubsubListenLog.length }})</span>
          <button v-if="pubsubListenLog.length > 0" class="btn btn-sm" @click="pubsubListenLog = []">清空日志</button>
        </div>
        <table class="redis-table">
          <thead>
            <tr>
              <th style="width: 90px">时间</th>
              <th style="width: 76px">类型</th>
              <th style="width: 180px">频道</th>
              <th>消息负载 / 快照摘要</th>
              <th style="width: 82px">送达数</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in pubsubListenLog" :key="item.id">
              <td class="redis-mono-cell redis-num-cell">{{ item.time }}</td>
              <td>
                <span class="pill" :class="item.kind === 'publish' ? 'pill-dev' : 'pill-neutral'">
                  {{ item.kind === 'publish' ? 'PUBLISH' : 'LISTEN' }}
                </span>
              </td>
              <td class="redis-mono-cell">{{ item.channel }}</td>
              <td class="redis-mono-cell redis-value-cell" :title="item.payload">{{ item.payload }}</td>
              <td class="redis-mono-cell redis-num-cell">{{ item.receivers }}</td>
            </tr>
            <tr v-if="pubsubListenLog.length === 0">
              <td colspan="5" class="redis-table-empty">发送消息或开启监听刷新后将在此记录事件流</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- ==================== Tab 2.2: Cluster 0~16383 Hash Slots Topology ==================== -->
    <div v-else-if="activeSubTab === 'cluster'" class="redis-overview-body">
      <div v-if="inspectError" class="redis-pane-empty redis-error-text">{{ inspectError }}</div>
      <div class="redis-section-card">
        <div class="redis-section-head">
          <span class="redis-section-title">Redis Cluster 0~16383 Hash Slots 分片健康拓扑</span>
          <div style="display: flex; gap: 6px; align-items: center; flex-wrap: wrap">
            <span v-if="clusterMemoryReport" class="pill" :class="clusterMemoryReport.isCluster ? 'pill-dev' : 'pill-neutral'">
              {{ clusterMemoryReport.isCluster ? 'Cluster 集群模式' : '单机 / 主从模式' }}
            </span>
            <span v-if="clusterMemoryReport" class="pill pill-neutral">
              槽位覆盖：{{ clusterMemoryReport.totalSlotsCovered }} / 16384
            </span>
            <button
              class="btn btn-sm btn-primary"
              :disabled="inspectLoading"
              @click="inspectClusterAndMemory(memorySampleSize)"
            >
              {{ inspectLoading ? '探测中...' : '刷新集群拓扑' }}
            </button>
          </div>
        </div>

        <div style="padding: 12px 14px; display: flex; flex-direction: column; gap: 10px">
          <!-- Visual 0..16383 Slot Strip -->
          <div class="redis-slot-bar-wrap">
            <div class="redis-slot-bar-track">
              <div
                v-for="(seg, idx) in clusterSlotSegments"
                :key="`${seg.nodeId}-${idx}`"
                class="redis-slot-seg"
                :style="{ left: `${seg.leftPct}%`, width: `${seg.widthPct}%`, background: seg.color }"
                :title="`${seg.address} · Slots ${seg.start}–${seg.end}`"
              />
            </div>
            <div class="redis-slot-axis">
              <span>0</span>
              <span>4096</span>
              <span>8192</span>
              <span>12288</span>
              <span>16383</span>
            </div>
          </div>

          <!-- CRC16 Key Slot Calculator -->
          <div class="redis-inline-bar">
            <span class="redis-inline-label">Key 槽位路由测算 (CRC16 % 16384)：</span>
            <input
              v-model="slotCalcKeyInput"
              class="field redis-mono-cell"
              style="width: 240px"
              placeholder="支持 {hash_tag}，如 order:{88}:items"
            />
            <span class="pill pill-dev redis-mono-cell">Slot #{{ calculatedHashSlot }}</span>
            <span v-if="slotOwnerNode" class="redis-muted-meta">命中分片：{{ slotOwnerNode }}</span>
          </div>

          <div v-if="clusterMemoryReport?.summary" class="redis-muted-meta">
            {{ clusterMemoryReport.summary }}
          </div>
        </div>

        <table class="redis-table">
          <thead>
            <tr>
              <th>节点地址</th>
              <th style="width: 110px">角色</th>
              <th style="width: 110px">健康状态</th>
              <th>负责槽位区间 (Slots)</th>
              <th style="width: 96px">槽位数</th>
              <th style="width: 160px">Node ID / Master</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="node in clusterMemoryReport?.clusterNodes ?? []" :key="node.nodeId">
              <td class="redis-mono-cell"><strong>{{ node.address }}</strong></td>
              <td>
                <span class="pill" :class="node.role.toLowerCase().includes('master') ? 'pill-dev' : 'pill-neutral'">
                  {{ node.role }}
                </span>
              </td>
              <td>
                <span class="pill" :class="node.status.toLowerCase().includes('fail') ? 'pill-prod' : 'pill-dev'">
                  {{ node.status }}
                </span>
              </td>
              <td class="redis-mono-cell">{{ node.slots || '-' }}</td>
              <td class="redis-mono-cell redis-num-cell">{{ node.slotCount.toLocaleString() }}</td>
              <td class="redis-mono-cell" :title="node.masterId ? `Master: ${node.masterId}` : node.nodeId">
                {{ node.nodeId.slice(0, 12) }}<template v-if="node.masterId"> → {{ node.masterId.slice(0, 8) }}</template>
              </td>
            </tr>
            <tr v-if="!clusterMemoryReport || clusterMemoryReport.clusterNodes.length === 0">
              <td colspan="6" class="redis-table-empty">
                {{ inspectLoading ? '正在获取集群分片拓扑...' : '当前实例非集群模式或尚未执行探测' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- ==================== Tab 2.3: Non-Blocking SCAN Prefix Memory & Top Big Keys ==================== -->
    <div v-else-if="activeSubTab === 'memory'" class="redis-overview-body">
      <div class="redis-section-card">
        <div class="redis-section-head">
          <span class="redis-section-title">非阻塞 SCAN 前缀内存占比与 Top 大 Key 诊断报告 ({{ currentDb }})</span>
          <div style="display: flex; gap: 6px; align-items: center">
            <span class="redis-muted-meta">采样规模</span>
            <select v-model.number="memorySampleSize" class="field" style="width: 118px">
              <option :value="100">100 Keys</option>
              <option :value="300">300 Keys</option>
              <option :value="500">500 Keys</option>
              <option :value="1000">1,000 Keys</option>
              <option :value="2000">2,000 Keys</option>
            </select>
            <button
              class="btn btn-sm btn-primary"
              :disabled="inspectLoading"
              @click="inspectClusterAndMemory(memorySampleSize)"
            >
              {{ inspectLoading ? 'SCAN 分析中...' : '开始内存与大 Key 采样' }}
            </button>
          </div>
        </div>
      </div>

      <div v-if="inspectError" class="redis-pane-empty redis-error-text">{{ inspectError }}</div>

      <template v-if="clusterMemoryReport">
        <div class="redis-kpi-grid">
          <div class="redis-kpi-card">
            <div class="redis-kpi-label">非阻塞 SCAN 采样键数</div>
            <div class="redis-kpi-value">{{ clusterMemoryReport.sampledKeyCount.toLocaleString() }}</div>
            <div class="redis-kpi-sub">目标库 {{ currentDb }} · 零阻塞线上业务</div>
          </div>
          <div class="redis-kpi-card">
            <div class="redis-kpi-label">采样总估算内存</div>
            <div class="redis-kpi-value">{{ formatRedisBytes(clusterMemoryReport.totalEstimatedBytes) }}</div>
            <div class="redis-kpi-sub">{{ clusterMemoryReport.summary }}</div>
          </div>
          <div class="redis-kpi-card">
            <div class="redis-kpi-label">命名空间前缀分类</div>
            <div class="redis-kpi-value">{{ clusterMemoryReport.prefixStats.length }} 类</div>
            <div class="redis-kpi-sub">按冒号命名空间自动聚合占比</div>
          </div>
          <div class="redis-kpi-card">
            <div class="redis-kpi-label">检出 Top 大 Key</div>
            <div class="redis-kpi-value">{{ clusterMemoryReport.bigKeys.length }} 个</div>
            <div class="redis-kpi-sub">按估算字节占用从高到低排序</div>
          </div>
        </div>

        <div class="redis-section-card">
          <div class="redis-section-head">
            <span class="redis-section-title">命名空间前缀内存占比排行</span>
          </div>
          <table class="redis-table">
            <thead>
              <tr>
                <th>Key 前缀</th>
                <th style="width: 110px">Key 数量</th>
                <th style="width: 130px">估算内存</th>
                <th style="width: 240px">占比分布</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="pf in clusterMemoryReport.prefixStats" :key="pf.prefix">
                <td class="redis-mono-cell"><strong>{{ pf.prefix }}</strong></td>
                <td class="redis-mono-cell redis-num-cell">{{ pf.keyCount.toLocaleString() }}</td>
                <td class="redis-mono-cell">{{ formatRedisBytes(pf.estimatedBytes) }}</td>
                <td>
                  <div style="display: flex; align-items: center; gap: 8px">
                    <div class="redis-progress-track" style="flex: 1">
                      <div class="redis-progress-fill" :style="{ width: `${Math.max(2, Math.min(100, pf.pct))}%` }" />
                    </div>
                    <span class="redis-mono-cell" style="width: 48px; text-align: right">{{ pf.pct.toFixed(1) }}%</span>
                  </div>
                </td>
              </tr>
              <tr v-if="clusterMemoryReport.prefixStats.length === 0">
                <td colspan="4" class="redis-table-empty">暂无前缀统计数据</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="redis-section-card">
          <div class="redis-section-head">
            <span class="redis-section-title">Top 大 Key 诊断列表（点击可直达键值编辑器检视）</span>
          </div>
          <table class="redis-table">
            <thead>
              <tr>
                <th>Key 名称</th>
                <th style="width: 90px">类型</th>
                <th style="width: 120px">估算大小</th>
                <th style="width: 120px">TTL</th>
                <th style="width: 110px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="bk in clusterMemoryReport.bigKeys" :key="bk.key">
                <td class="redis-mono-cell redis-value-cell" :title="bk.key">{{ bk.key }}</td>
                <td>
                  <span class="redis-type-tag" :class="`type-${normalizeRedisKeyType(bk.keyType)}`">
                    {{ redisTypeBadgeLabel(normalizeRedisKeyType(bk.keyType)) }}
                  </span>
                </td>
                <td class="redis-mono-cell"><strong>{{ formatRedisBytes(bk.estimatedBytes) }}</strong></td>
                <td class="redis-mono-cell">{{ formatRedisTtl(bk.ttlSeconds) }}</td>
                <td>
                  <button class="btn btn-sm" @click="jumpToBigKey(bk.key)">定位查看</button>
                </td>
              </tr>
              <tr v-if="clusterMemoryReport.bigKeys.length === 0">
                <td colspan="5" class="redis-table-empty">未检出明显大 Key</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </div>

    <!-- ==================== Tab 3: Built-in Interactive Redis CLI ==================== -->
    <div v-else class="redis-cli-body">
      <div class="redis-cli-chips">
        <span class="redis-muted-meta">快捷命令:</span>
        <button
          v-for="chip in cliQuickChips"
          :key="chip"
          class="redis-filter-chip"
          @click="runCliCommand(chip)"
        >
          {{ chip }}
        </button>
        <button
          v-if="cliEntries.length > 0"
          class="btn btn-sm"
          style="margin-left: auto"
          @click="cliEntries = []"
        >
          清空输出
        </button>
      </div>

      <div ref="cliOutputRef" class="redis-cli-output">
        <div v-if="cliEntries.length === 0" class="redis-pane-empty">
          在下方输入任意 Redis 命令按 Enter 执行（支持 ↑ / ↓ 翻阅历史命令），例如 <code>GET user:1001</code>、<code>HGETALL session:1</code>、<code>INFO stats</code>。
        </div>
        <div v-for="entry in cliEntries" :key="entry.id" class="redis-cli-entry">
          <div class="redis-cli-entry-head">
            <span class="redis-cli-prompt">{{ entry.db }}&gt;</span>
            <code class="redis-cli-cmd">{{ entry.command }}</code>
            <span class="redis-muted-meta" style="margin-left: auto">{{ entry.durationMs }} ms</span>
          </div>
          <div v-if="!entry.ok" class="redis-cli-error">{{ entry.error }}</div>
          <div
            v-else-if="entry.rows.length === 1 && entry.columns.length === 2 && entry.columns[1] === 'result'"
            class="redis-cli-scalar"
          >
            {{ entry.rows[0].result === null ? '(nil)' : String(entry.rows[0].result) }}
          </div>
          <div v-else-if="entry.rows.length > 0" class="redis-cli-table-wrap">
            <table class="redis-table">
              <thead>
                <tr>
                  <th v-for="col in entry.columns" :key="col">{{ col }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, rIdx) in entry.rows.slice(0, 100)" :key="rIdx">
                  <td v-for="col in entry.columns" :key="col" class="redis-mono-cell">
                    {{ r[col] === null || r[col] === undefined ? '(nil)' : String(r[col]) }}
                  </td>
                </tr>
              </tbody>
            </table>
            <div v-if="entry.rows.length > 100" class="redis-muted-meta" style="padding: 4px 8px">
              仅展示前 100 行，共返回 {{ entry.rows.length }} 行
            </div>
          </div>
          <div v-else class="redis-cli-scalar">(empty array)</div>
        </div>
      </div>

      <div v-if="cliPendingDangerCmd" class="redis-inline-bar redis-inline-danger" style="margin: 0 14px 8px">
        <span>高危清空命令确认：即将执行 <code>{{ cliPendingDangerCmd }}</code>（目标库 {{ currentDb }}），数据不可恢复！</span>
        <div style="display: flex; gap: 6px">
          <button
            class="btn btn-sm redis-danger-solid"
            :disabled="cliBusy"
            @click="runCliCommand(cliPendingDangerCmd, true)"
          >
            确认执行
          </button>
          <button class="btn btn-sm" @click="cliPendingDangerCmd = null">取消</button>
        </div>
      </div>

      <div class="redis-cli-input-bar">
        <span class="redis-cli-prompt">{{ profile.name }}:{{ currentDb }}&gt;</span>
        <input
          v-model="cliInput"
          class="redis-cli-input"
          :disabled="cliBusy"
          placeholder="输入 Redis 命令后按 Enter 执行..."
          @keydown="handleCliKeydown"
        />
        <button class="btn btn-sm btn-primary" :disabled="cliBusy || !cliInput.trim()" @click="runCliCommand()">
          {{ cliBusy ? '执行中...' : '执行' }}
        </button>
      </div>
    </div>

    <!-- ==================== Value Detail Drawer Modal ==================== -->
    <div v-if="valueDrawer.open" class="modal-backdrop" @click.self="valueDrawer.open = false">
      <div class="modal-dialog" style="width: min(680px, 92vw)">
        <div class="modal-header">
          <span>{{ valueDrawer.title }}</span>
          <button class="icon-btn compact" @click="valueDrawer.open = false">×</button>
        </div>
        <div class="modal-body">
          <div
            v-if="drawerInstantPayload && (drawerInstantPayload.jwt || drawerInstantPayload.compression || drawerInstantPayload.finalFormat === 'msgpack' || drawerInstantPayload.finalFormat === 'protobuf')"
            style="display: flex; align-items: center; gap: 6px; margin-bottom: 8px; flex-wrap: wrap"
          >
            <span
              v-for="s in drawerInstantPayload.detectedChain"
              :key="`dr-${s}`"
              class="pill pill-accent"
            >
              {{ s.toUpperCase() }}
            </span>
            <span
              v-if="drawerInstantPayload.jwt"
              class="pill"
              :class="drawerInstantPayload.jwt.expired ? 'pill-prod' : 'pill-dev'"
            >
              {{ drawerInstantPayload.jwt.expirySummary }}
            </span>
            <button
              v-if="drawerInstantPayload.copyableJson"
              type="button"
              class="btn btn-sm"
              style="margin-left: auto"
              @click="emit('copy-text', drawerInstantPayload.copyableJson)"
            >
              一键复制解码 JSON
            </button>
          </div>
          <pre class="redis-drawer-pre">{{
            drawerInstantPayload?.copyableJson ?? valueDrawer.jsonPretty ?? valueDrawer.content
          }}</pre>
        </div>
        <div class="modal-footer">
          <button
            class="btn btn-sm"
            @click="emit('copy-text', valueDrawer.jsonPretty ?? valueDrawer.content)"
          >
            复制内容
          </button>
          <button class="btn btn-sm btn-primary" @click="valueDrawer.open = false">关闭</button>
        </div>
      </div>
    </div>

    <!-- ==================== New Redis Key Sheet Modal ==================== -->
    <div v-if="newKeyOpen" class="modal-backdrop" @click.self="newKeyOpen = false">
      <div class="modal-dialog" style="width: min(640px, 92vw)">
        <div class="modal-header">
          <span>新建 Redis Key · {{ currentDb }}</span>
          <button class="icon-btn compact" @click="newKeyOpen = false">×</button>
        </div>
        <div class="modal-body" style="display: flex; flex-direction: column; gap: 12px">
          <div style="display: grid; grid-template-columns: 1fr 140px 130px; gap: 8px">
            <div>
              <label class="form-label">Key 名称</label>
              <input v-model="newKeyDraft.key" class="field" placeholder="如 app:user:1001" />
            </div>
            <div>
              <label class="form-label">数据类型</label>
              <select v-model="newKeyDraft.keyType" class="field">
                <option value="string">String</option>
                <option value="hash">Hash</option>
                <option value="list">List</option>
                <option value="set">Set</option>
                <option value="zset">ZSet</option>
                <option value="stream">Stream</option>
              </select>
            </div>
            <div>
              <label class="form-label">TTL (秒, -1永久)</label>
              <input v-model="newKeyDraft.ttlStr" class="field" type="number" />
            </div>
          </div>

          <div v-if="newKeyDraft.keyType === 'string'">
            <label class="form-label">String 内容（支持纯文本或 JSON）</label>
            <textarea
              v-model="newKeyDraft.stringValue"
              class="field"
              rows="6"
              style="font-family: var(--font-mono)"
              placeholder='{"hello":"pacer"}'
            />
          </div>

          <div v-else-if="newKeyDraft.keyType === 'hash'" style="display: flex; flex-direction: column; gap: 6px">
            <div style="display: flex; justify-content: space-between; align-items: center">
              <label class="form-label" style="margin: 0">Hash 字段</label>
              <button class="btn btn-sm" @click="newKeyDraft.hashEntries.push({ field: '', value: '' })">
                + 添加行
              </button>
            </div>
            <div v-for="(entry, idx) in newKeyDraft.hashEntries" :key="idx" style="display: flex; gap: 6px">
              <input v-model="entry.field" class="field" style="width: 180px" placeholder="Field" />
              <input v-model="entry.value" class="field" style="flex: 1" placeholder="Value" />
              <button
                v-if="newKeyDraft.hashEntries.length > 1"
                class="btn btn-sm"
                @click="newKeyDraft.hashEntries.splice(idx, 1)"
              >
                ×
              </button>
            </div>
          </div>

          <div v-else-if="newKeyDraft.keyType === 'list'" style="display: flex; flex-direction: column; gap: 6px">
            <div style="display: flex; justify-content: space-between; align-items: center">
              <label class="form-label" style="margin: 0">List 初始元素</label>
              <button class="btn btn-sm" @click="newKeyDraft.listItems.push('')">+ 添加项</button>
            </div>
            <div v-for="(_, idx) in newKeyDraft.listItems" :key="idx" style="display: flex; gap: 6px">
              <input v-model="newKeyDraft.listItems[idx]" class="field" style="flex: 1" placeholder="元素值" />
              <button
                v-if="newKeyDraft.listItems.length > 1"
                class="btn btn-sm"
                @click="newKeyDraft.listItems.splice(idx, 1)"
              >
                ×
              </button>
            </div>
          </div>

          <div v-else-if="newKeyDraft.keyType === 'set'" style="display: flex; flex-direction: column; gap: 6px">
            <div style="display: flex; justify-content: space-between; align-items: center">
              <label class="form-label" style="margin: 0">Set 初始成员</label>
              <button class="btn btn-sm" @click="newKeyDraft.setMembers.push('')">+ 添加成员</button>
            </div>
            <div v-for="(_, idx) in newKeyDraft.setMembers" :key="idx" style="display: flex; gap: 6px">
              <input v-model="newKeyDraft.setMembers[idx]" class="field" style="flex: 1" placeholder="成员值" />
              <button
                v-if="newKeyDraft.setMembers.length > 1"
                class="btn btn-sm"
                @click="newKeyDraft.setMembers.splice(idx, 1)"
              >
                ×
              </button>
            </div>
          </div>

          <div v-else-if="newKeyDraft.keyType === 'zset'" style="display: flex; flex-direction: column; gap: 6px">
            <div style="display: flex; justify-content: space-between; align-items: center">
              <label class="form-label" style="margin: 0">ZSet 成员与分值</label>
              <button class="btn btn-sm" @click="newKeyDraft.zsetMembers.push({ member: '', score: '0' })">
                + 添加成员
              </button>
            </div>
            <div v-for="(entry, idx) in newKeyDraft.zsetMembers" :key="idx" style="display: flex; gap: 6px">
              <input v-model="entry.member" class="field" style="flex: 1" placeholder="Member" />
              <input v-model="entry.score" class="field" style="width: 120px" placeholder="Score" />
              <button
                v-if="newKeyDraft.zsetMembers.length > 1"
                class="btn btn-sm"
                @click="newKeyDraft.zsetMembers.splice(idx, 1)"
              >
                ×
              </button>
            </div>
          </div>

          <div v-else-if="newKeyDraft.keyType === 'stream'" style="display: flex; flex-direction: column; gap: 6px">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
              <label class="form-label" style="margin: 0">Stream 首条消息字段</label>
              <div style="display: flex; gap: 6px; align-items: center">
                <input v-model="newKeyDraft.streamId" class="field" style="width: 110px" placeholder="* 自动ID" />
                <button class="btn btn-sm" @click="newKeyDraft.streamFields.push({ field: '', value: '' })">
                  + 字段
                </button>
              </div>
            </div>
            <div v-for="(entry, idx) in newKeyDraft.streamFields" :key="idx" style="display: flex; gap: 6px">
              <input v-model="entry.field" class="field" style="width: 180px" placeholder="Field" />
              <input v-model="entry.value" class="field" style="flex: 1" placeholder="Value" />
              <button
                v-if="newKeyDraft.streamFields.length > 1"
                class="btn btn-sm"
                @click="newKeyDraft.streamFields.splice(idx, 1)"
              >
                ×
              </button>
            </div>
          </div>

          <div v-if="newKeyPreviewCommands.length > 0" class="redis-preview-box">
            <div class="redis-muted-meta" style="margin-bottom: 4px">将执行的 Redis 命令预览</div>
            <pre>{{ newKeyPreviewCommands.join('\n') }}</pre>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn btn-sm" @click="newKeyOpen = false">取消</button>
          <button
            class="btn btn-sm btn-primary"
            :disabled="detailSaving || newKeyPreviewCommands.length === 0"
            @click="submitNewKey"
          >
            {{ detailSaving ? '创建中...' : '创建 Key' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.redis-ws {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  min-width: 0;
  background: var(--bg-editor);
  color: var(--text-primary);
}

.redis-ws-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 44px;
  padding: 6px 14px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border);
  flex-shrink: 0;
}

.redis-ws-identity {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}

.redis-ws-name {
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 200px;
}

.redis-ws-host {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-secondary);
  white-space: nowrap;
}

.redis-ws-db-select {
  height: 26px;
  padding: 0 8px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--bg-input);
  color: var(--text-primary);
  font-size: 12px;
  font-family: var(--font-mono);
}

.redis-ws-seg {
  flex: 0 0 auto;
  width: auto;
}

.redis-ws-seg .apple-seg-btn {
  flex: 0 0 auto;
  padding: 0 12px;
  height: 24px;
  font-size: 12px;
}

.redis-ws-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

/* Key Explorer Split */
.redis-keys-body {
  display: flex;
  flex: 1;
  min-height: 0;
  min-width: 0;
}

.redis-key-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  flex-shrink: 0;
  background: var(--bg-tool);
  border-right: 1px solid var(--border);
}

.redis-key-search-box {
  display: flex;
  gap: 6px;
  padding: 10px 10px 6px;
}

.redis-key-search-input {
  flex: 1;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: 12px;
}

.redis-type-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  padding: 4px 10px 8px;
  border-bottom: 1px solid var(--border-subtle);
}

.redis-filter-chip {
  height: 22px;
  padding: 0 8px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: var(--bg-control);
  color: var(--text-secondary);
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s ease, color 0.12s ease;
}

.redis-filter-chip:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.redis-filter-chip.active {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: rgba(0, 122, 255, 0.25);
  font-weight: 600;
}

.redis-key-viewbar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border-subtle);
}

.redis-mini-seg {
  flex: 0 0 auto;
  width: auto;
}

.redis-mini-seg .apple-seg-btn {
  flex: 0 0 auto;
  padding: 0 9px;
  height: 22px;
  font-size: 11.5px;
}

.redis-delim-select {
  height: 22px;
  padding: 0 6px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--bg-input);
  color: var(--text-secondary);
  font-size: 11px;
}

.redis-key-count {
  margin-left: auto;
  font-size: 11px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}

.redis-key-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 6px 6px;
}

.redis-key-row {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px;
  border-radius: 7px;
  cursor: pointer;
  font-size: 12px;
  user-select: none;
}

.redis-key-row:hover {
  background: var(--bg-hover);
}

.redis-key-row.selected {
  background: var(--bg-selection);
  color: var(--text-on-selection);
}

.redis-chevron {
  width: 12px;
  text-align: center;
  color: var(--text-muted);
  font-size: 11px;
  flex-shrink: 0;
}

.redis-folder-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.redis-folder-count {
  font-size: 10.5px;
  color: var(--text-muted);
  padding: 0 5px;
  border-radius: 99px;
  background: var(--bg-control);
  font-variant-numeric: tabular-nums;
}

.redis-key-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.redis-ttl-hint {
  font-size: 10.5px;
  color: var(--test);
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}

.redis-type-tag,
.redis-type-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 5px;
  font-family: var(--font-mono);
  font-weight: 600;
  flex-shrink: 0;
}

.redis-type-tag {
  font-size: 9.5px;
  min-width: 34px;
  height: 17px;
  padding: 0 4px;
}

.redis-type-pill {
  font-size: 10.5px;
  height: 22px;
  padding: 0 8px;
}

.type-string {
  background: rgba(0, 122, 255, 0.12);
  color: var(--accent);
}

.type-hash {
  background: rgba(175, 82, 222, 0.13);
  color: #9b4dca;
}

.type-list {
  background: rgba(52, 199, 89, 0.13);
  color: var(--dev);
}

.type-set {
  background: rgba(255, 159, 10, 0.14);
  color: var(--test);
}

.type-zset {
  background: rgba(255, 59, 48, 0.12);
  color: var(--prod);
}

.type-stream {
  background: rgba(48, 176, 199, 0.14);
  color: #0e8aa3;
}

.type-other {
  background: var(--bg-control);
  color: var(--text-secondary);
}

.redis-key-footer {
  padding: 8px 10px;
  border-top: 1px solid var(--border-subtle);
  text-align: center;
}

.redis-key-footer-hint {
  font-size: 11px;
  color: var(--text-muted);
}

/* Right Detail Pane */
.redis-detail-pane {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  background: var(--bg-editor);
}

.redis-detail-empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 32px;
  text-align: center;
}

.redis-detail-empty-title {
  font-size: 16px;
  font-weight: 600;
}

.redis-detail-empty-sub {
  max-width: 440px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-secondary);
}

.redis-detail-empty-stats {
  display: flex;
  gap: 10px;
  margin-top: 4px;
}

.redis-stat-pill {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 100px;
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
}

.redis-stat-k {
  font-size: 11px;
  color: var(--text-muted);
}

.redis-stat-v {
  font-size: 14px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.redis-detail-empty-actions {
  display: flex;
  gap: 8px;
  margin-top: 4px;
}

.redis-detail-head {
  padding: 12px 16px 10px;
  border-bottom: 1px solid var(--border);
  background: var(--bg-chrome);
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex-shrink: 0;
}

.redis-detail-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.redis-detail-key-name {
  flex: 1;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: 13.5px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  user-select: text;
}

.redis-rename-input {
  flex: 1;
  min-width: 140px;
  font-family: var(--font-mono);
}

.redis-detail-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.redis-detail-meta-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 11.5px;
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
}

.redis-meta-dot {
  width: 3px;
  height: 3px;
  border-radius: 50%;
  background: var(--text-muted);
}

.redis-inline-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--bg-editor);
  border: 1px solid var(--border);
  font-size: 12px;
}

.redis-inline-danger {
  background: var(--prod-bg);
  border-color: rgba(255, 59, 48, 0.28);
  color: var(--prod);
  justify-content: space-between;
}

.redis-inline-label {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.redis-danger-btn {
  color: var(--prod);
}

.redis-danger-solid {
  background: var(--prod);
  border-color: var(--prod);
  color: #ffffff;
}

/* Type Editors */
.redis-editor-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  min-width: 0;
}

.redis-subtoolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 14px;
  border-bottom: 1px solid var(--border-subtle);
  flex-shrink: 0;
  flex-wrap: wrap;
}

.redis-subtoolbar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
}

.redis-muted-meta {
  font-size: 11.5px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}

.redis-string-textarea {
  flex: 1;
  min-height: 0;
  width: 100%;
  border: none;
  outline: none;
  resize: none;
  padding: 14px 16px;
  background: var(--bg-editor);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12.5px;
  line-height: 1.6;
}

.redis-hex-view {
  flex: 1;
  min-height: 0;
  margin: 0;
  padding: 14px 16px;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-primary);
}

.redis-json-tree-wrap {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}

.redis-json-tree-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 14px;
  border-bottom: 1px solid var(--border-subtle);
}

.redis-json-tree-list {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 8px 6px;
  font-family: var(--font-mono);
  font-size: 12px;
}

.redis-json-row {
  display: flex;
  align-items: baseline;
  gap: 5px;
  padding: 3px 8px;
  border-radius: 6px;
  cursor: pointer;
  line-height: 1.5;
}

.redis-json-row:hover {
  background: var(--bg-hover);
}

.redis-json-key {
  color: var(--accent);
  font-weight: 500;
}

.redis-json-colon {
  color: var(--text-muted);
}

.redis-json-val {
  word-break: break-all;
}

.jkind-string {
  color: var(--dev);
}

.jkind-number {
  color: var(--test);
}

.jkind-boolean {
  color: #9b4dca;
}

.jkind-null {
  color: var(--text-muted);
  font-style: italic;
}

.jkind-object,
.jkind-array {
  color: var(--text-secondary);
}

/* Tables */
.redis-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.redis-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}

.redis-table th {
  position: sticky;
  top: 0;
  z-index: 1;
  text-align: left;
  padding: 7px 12px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border);
  font-weight: 600;
  color: var(--text-secondary);
  font-size: 11.5px;
}

.redis-table td {
  padding: 7px 12px;
  border-bottom: 1px solid var(--border-subtle);
  vertical-align: middle;
}

.redis-table tbody tr:hover {
  background: var(--bg-row-alt);
}

.redis-clickable-row {
  cursor: pointer;
}

.redis-clickable-row:hover {
  background: var(--bg-hover) !important;
}

.redis-mono-cell {
  font-family: var(--font-mono);
  font-size: 11.5px;
}

.redis-num-cell {
  font-variant-numeric: tabular-nums;
  color: var(--text-secondary);
}

.redis-value-cell {
  max-width: 440px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: pointer;
}

.redis-cell-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.redis-table-empty {
  text-align: center;
  padding: 28px 12px;
  color: var(--text-muted);
  font-size: 12px;
}

.redis-stream-composer {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.redis-kv-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.redis-kv-pill {
  display: inline-block;
  padding: 2px 7px;
  border-radius: 5px;
  background: var(--bg-control);
  font-family: var(--font-mono);
  font-size: 11px;
}

.redis-cmd-footer {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
  flex-shrink: 0;
}

.redis-cmd-badge {
  font-size: 11px;
  color: var(--dev);
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}

.redis-cmd-text {
  flex: 1;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* Overview Dashboard */
.redis-overview-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.redis-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 10px;
}

.redis-kpi-card {
  padding: 14px 16px;
  border-radius: 12px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.redis-kpi-label {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.redis-kpi-value {
  font-size: 20px;
  font-weight: 600;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}

.redis-kpi-sub {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.45;
}

.redis-progress-track {
  height: 5px;
  border-radius: 99px;
  background: var(--bg-control);
  overflow: hidden;
  margin: 2px 0;
}

.redis-progress-fill {
  height: 100%;
  border-radius: 99px;
  background: var(--accent);
}

.redis-section-card {
  border-radius: 12px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-editor);
  overflow: hidden;
}

.redis-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  background: var(--bg-chrome);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.redis-section-title {
  font-size: 12.5px;
  font-weight: 600;
}

/* Interactive CLI */
.redis-cli-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}

.redis-cli-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 8px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-chrome);
}

.redis-cli-output {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.redis-cli-entry {
  border: 1px solid var(--border-subtle);
  border-radius: 10px;
  overflow: hidden;
  background: var(--bg-chrome);
}

.redis-cli-entry-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border-bottom: 1px solid var(--border-subtle);
  font-family: var(--font-mono);
  font-size: 12px;
}

.redis-cli-prompt {
  color: var(--accent);
  font-weight: 600;
  font-family: var(--font-mono);
  font-size: 12px;
  flex-shrink: 0;
}

.redis-cli-cmd {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--text-primary);
}

.redis-cli-scalar {
  padding: 10px 12px;
  font-family: var(--font-mono);
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  background: var(--bg-editor);
}

.redis-cli-error {
  padding: 10px 12px;
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--prod);
  background: var(--prod-bg);
}

.redis-cli-table-wrap {
  max-height: 280px;
  overflow: auto;
  background: var(--bg-editor);
}

.redis-cli-input-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  border-top: 1px solid var(--border);
  background: var(--bg-chrome);
}

.redis-cli-input {
  flex: 1;
  height: 30px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--bg-input);
  color: var(--text-primary);
  font-family: var(--font-mono);
  font-size: 12.5px;
  outline: none;
}

.redis-cli-input:focus {
  border-color: var(--accent);
}

.redis-pane-empty {
  padding: 36px 20px;
  text-align: center;
  color: var(--text-muted);
  font-size: 12.5px;
}

.redis-error-text {
  color: var(--prod);
}

.redis-drawer-pre {
  margin: 0;
  padding: 12px;
  max-height: 60vh;
  overflow: auto;
  border-radius: 8px;
  background: var(--bg-chrome);
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
}

.redis-preview-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-chrome);
  border: 1px solid var(--border-subtle);
}

.redis-preview-box pre {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 110px;
  overflow: auto;
}

.redis-slot-bar-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.redis-slot-bar-track {
  position: relative;
  height: 18px;
  border-radius: 6px;
  background: var(--bg-control);
  overflow: hidden;
  border: 1px solid var(--border-subtle);
}

.redis-slot-seg {
  position: absolute;
  top: 0;
  bottom: 0;
  opacity: 0.88;
}

.redis-slot-axis {
  display: flex;
  justify-content: space-between;
  font-size: 10px;
  font-family: var(--font-mono);
  color: var(--text-muted);
}

.redis-payload-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px;
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.redis-payload-head,
.redis-proto-map-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
