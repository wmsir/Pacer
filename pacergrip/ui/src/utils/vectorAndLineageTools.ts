// Pure TypeScript algorithms for vector semantics (PCA 2D projection, vector metrics,
// vector index DDL builder), Fruchterman-Reingold force-directed graph layout,
// and SQL column-level lineage & blast-radius 3-tier SVG DAG analysis.
// Zero external or DOM runtime dependencies so Node native test runner imports directly.

export interface VectorMetricsResult {
  cosineSimilarity: number;
  cosineDistance: number;
  l2Distance: number;
  innerProduct: number;
}

export interface VectorPcaInputPoint {
  id: string;
  label?: string;
  values: number[];
  distance?: number | null;
}

export interface VectorPcaProjectedPoint {
  id: string;
  label: string;
  x: number;
  y: number;
  norm: number;
  dimension: number;
  distance: number | null;
}

export type VectorVendorKind = 'pgvector' | 'oceanbase' | 'tidb' | 'milvus' | 'qdrant';
export type VectorIndexType = 'hnsw' | 'ivfflat';
export type VectorDistanceMetric = 'cosine' | 'l2' | 'ip';

export interface VectorIndexDdlOptions {
  vendor: VectorVendorKind;
  tableName: string;
  vectorColumn: string;
  indexType: VectorIndexType;
  metric: VectorDistanceMetric;
  hnswM?: number;
  hnswEfConstruction?: number;
  ivfLists?: number;
  dimension?: number;
  indexName?: string;
}

export interface ForceGraphInputNode {
  id: string;
  labels?: string[];
  displayLabel?: string;
}

export interface ForceGraphInputEdge {
  id: string;
  source: string;
  target: string;
  relationType?: string;
}

export interface ForceGraphPositionedNode {
  id: string;
  displayLabel: string;
  primaryLabel: string;
  x: number;
  y: number;
  degree: number;
  color: string;
}

export interface ForceGraphPositionedEdge {
  id: string;
  source: string;
  target: string;
  relationType: string;
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  mx: number;
  my: number;
}

export interface ForceGraphLayoutResult {
  width: number;
  height: number;
  nodes: ForceGraphPositionedNode[];
  edges: ForceGraphPositionedEdge[];
}

export type LineageRelationKind = 'direct' | 'expression' | 'aggregate' | 'cte';

export interface ClientColumnLineageEdge {
  sourceTable: string;
  sourceColumn: string;
  targetName: string;
  targetColumn: string;
  transformExpr: string;
  relationKind: LineageRelationKind;
}

export interface LineageDagNode {
  id: string;
  column: string;
  table: string;
  tier: 0 | 1 | 2;
  impacted: boolean;
  x: number;
  y: number;
}

export interface LineageDagEdge {
  id: string;
  fromId: string;
  toId: string;
  label: string;
  kind: string;
  impacted: boolean;
}

export type LineageImpactSeverity = 'none' | 'low' | 'medium' | 'high';

export interface ClientColumnLineageResult {
  edges: ClientColumnLineageEdge[];
  impactedOutputs: string[];
  referencedTables: string[];
  warnings: string[];
  impactSeverity: LineageImpactSeverity;
  dagNodes: LineageDagNode[];
  dagEdges: LineageDagEdge[];
}

// ============================================================================
// 1. Vector Literal Parser & Distance Metrics
// ============================================================================

/**
 * Parses a vector literal string such as `[0.1, -0.2, 0.3]`, `(0.1 0.2 0.3)`,
 * or comma/whitespace-separated floating-point numbers into `number[]`.
 */
export function parseVectorLiteral(input: string): number[] {
  const raw = String(input ?? '').trim();
  if (!raw) return [];

  // Strip optional SQL type cast / prefix like `vector'[...]'` or `'...'::vector`
  let cleaned = raw
    .replace(/^vector\s*/i, '')
    .replace(/::\s*(?:halfvec|sparsevec|vector)(?:\(\d+\))?$/i, '')
    .trim();

  if (
    (cleaned.startsWith("'") && cleaned.endsWith("'")) ||
    (cleaned.startsWith('"') && cleaned.endsWith('"'))
  ) {
    cleaned = cleaned.slice(1, -1).trim();
  }

  cleaned = cleaned.replace(/^[\[\(\{]+/, '').replace(/[\]\)\}]+$/, '').trim();
  if (!cleaned) return [];

  const tokens = cleaned.split(/[\s,;]+/).filter((t) => t.length > 0);
  const out: number[] = [];
  for (const tok of tokens) {
    const val = Number(tok);
    if (Number.isFinite(val)) {
      out.push(val);
    }
  }
  return out;
}

/**
 * Computes cosine similarity, cosine distance, Euclidean L2 distance, and inner product
 * between two numeric vectors. Shorter vectors are zero-padded to match dimension.
 */
export function computeVectorMetrics(a: number[], b: number[]): VectorMetricsResult {
  const len = Math.max(a.length, b.length);
  if (len === 0) {
    return {
      cosineSimilarity: 0,
      cosineDistance: 1,
      l2Distance: 0,
      innerProduct: 0,
    };
  }

  let dot = 0;
  let normSqA = 0;
  let normSqB = 0;
  let diffSq = 0;

  for (let i = 0; i < len; i += 1) {
    const va = Number.isFinite(a[i]) ? a[i] : 0;
    const vb = Number.isFinite(b[i]) ? b[i] : 0;
    dot += va * vb;
    normSqA += va * va;
    normSqB += vb * vb;
    const d = va - vb;
    diffSq += d * d;
  }

  const normA = Math.sqrt(normSqA);
  const normB = Math.sqrt(normSqB);
  let cosineSimilarity = 0;
  if (normA > 0 && normB > 0) {
    cosineSimilarity = Math.max(-1, Math.min(1, dot / (normA * normB)));
  }
  const cosineDistance = 1 - cosineSimilarity;
  const l2Distance = Math.sqrt(diffSq);

  return {
    cosineSimilarity,
    cosineDistance,
    l2Distance,
    innerProduct: dot,
  };
}

// ============================================================================
// 2. Deterministic 2D PCA Embedding Projection
// ============================================================================

function vectorNorm(v: number[]): number {
  let sumSq = 0;
  for (let i = 0; i < v.length; i += 1) {
    const x = Number.isFinite(v[i]) ? v[i] : 0;
    sumSq += x * x;
  }
  return Math.sqrt(sumSq);
}

function dotProduct(a: number[], b: number[]): number {
  let s = 0;
  for (let i = 0; i < a.length; i += 1) {
    s += a[i] * b[i];
  }
  return s;
}

function normalizeUnit(v: number[]): number[] {
  const n = vectorNorm(v);
  if (n <= 1e-12) return v.map(() => 0);
  return v.map((x) => x / n);
}

function canonicalizeSign(v: number[]): number[] {
  let maxIdx = 0;
  let maxAbs = 0;
  for (let i = 0; i < v.length; i += 1) {
    const a = Math.abs(v[i]);
    if (a > maxAbs) {
      maxAbs = a;
      maxIdx = i;
    }
  }
  if (maxAbs > 1e-12 && v[maxIdx] < 0) {
    return v.map((x) => -x);
  }
  return v;
}

/**
 * Extracts top principal eigenvector of X^T X via matrix-free power iteration O(n * d),
 * avoiding O(d^2) memory for high-dimensional embeddings (e.g. 1536-dim).
 */
function extractPrincipalComponent(
  matrix: number[][],
  dim: number,
  orthogonalTo: number[] | null,
  iterations = 64,
): number[] {
  const n = matrix.length;
  if (n === 0 || dim === 0) return new Array<number>(dim).fill(0);

  // Pick deterministic initial direction from the row with largest squared norm
  let bestRowIdx = -1;
  let bestNormSq = 0;
  for (let i = 0; i < n; i += 1) {
    const row = matrix[i];
    let nSq = 0;
    for (let j = 0; j < dim; j += 1) {
      nSq += row[j] * row[j];
    }
    if (nSq > bestNormSq + 1e-15) {
      bestNormSq = nSq;
      bestRowIdx = i;
    }
  }

  if (bestRowIdx < 0 || bestNormSq <= 1e-15) {
    return new Array<number>(dim).fill(0);
  }

  let v = matrix[bestRowIdx].slice();
  // Mix tiny deterministic symmetry breaker so tied axes converge reliably
  for (let j = 0; j < dim; j += 1) {
    v[j] += 1e-6 * Math.cos((j + 1) * 1.6180339887);
  }
  if (orthogonalTo) {
    const proj = dotProduct(v, orthogonalTo);
    for (let j = 0; j < dim; j += 1) {
      v[j] -= proj * orthogonalTo[j];
    }
  }
  v = normalizeUnit(v);
  if (vectorNorm(v) <= 1e-12) {
    return new Array<number>(dim).fill(0);
  }

  const xv = new Array<number>(n).fill(0);
  const next = new Array<number>(dim).fill(0);

  for (let iter = 0; iter < iterations; iter += 1) {
    // xv = X * v
    for (let i = 0; i < n; i += 1) {
      const row = matrix[i];
      let s = 0;
      for (let j = 0; j < dim; j += 1) {
        s += row[j] * v[j];
      }
      xv[i] = s;
    }
    // next = X^T * xv
    next.fill(0);
    for (let i = 0; i < n; i += 1) {
      const scale = xv[i];
      if (scale === 0) continue;
      const row = matrix[i];
      for (let j = 0; j < dim; j += 1) {
        next[j] += row[j] * scale;
      }
    }
    if (orthogonalTo) {
      const proj = dotProduct(next, orthogonalTo);
      for (let j = 0; j < dim; j += 1) {
        next[j] -= proj * orthogonalTo[j];
      }
    }
    const normNext = vectorNorm(next);
    if (normNext <= 1e-12) {
      break;
    }
    let delta = 0;
    for (let j = 0; j < dim; j += 1) {
      const nv = next[j] / normNext;
      delta += Math.abs(nv - v[j]);
      v[j] = nv;
    }
    if (delta < 1e-9) {
      break;
    }
  }

  return canonicalizeSign(normalizeUnit(v));
}

/**
 * Pure deterministic 2D PCA projection normalized to `[-1, 1]` on both axes.
 * Safely handles 0, 1, 2 points, arbitrary dimensions, and identical vectors without NaN.
 */
export function computePca2DProjection(
  points: VectorPcaInputPoint[],
): VectorPcaProjectedPoint[] {
  if (!points || points.length === 0) return [];

  const n = points.length;
  let maxDim = 0;
  const norms: number[] = new Array(n);
  const dims: number[] = new Array(n);

  for (let i = 0; i < n; i += 1) {
    const vals = Array.isArray(points[i].values) ? points[i].values : [];
    dims[i] = vals.length;
    if (vals.length > maxDim) maxDim = vals.length;
    norms[i] = vectorNorm(vals);
  }

  if (n === 1 || maxDim === 0) {
    return points.map((p, i) => ({
      id: p.id,
      label: p.label ?? p.id,
      x: 0,
      y: 0,
      norm: norms[i],
      dimension: dims[i],
      distance: p.distance ?? null,
    }));
  }

  // Mean-center padded matrix
  const mean = new Array<number>(maxDim).fill(0);
  const padded: number[][] = new Array(n);
  for (let i = 0; i < n; i += 1) {
    const src = Array.isArray(points[i].values) ? points[i].values : [];
    const row = new Array<number>(maxDim).fill(0);
    for (let j = 0; j < src.length; j += 1) {
      const val = Number.isFinite(src[j]) ? src[j] : 0;
      row[j] = val;
      mean[j] += val;
    }
    padded[i] = row;
  }
  for (let j = 0; j < maxDim; j += 1) {
    mean[j] /= n;
  }

  const centered: number[][] = padded.map((row) =>
    row.map((val, j) => val - mean[j]),
  );

  // Extract PC1
  const pc1 = extractPrincipalComponent(centered, maxDim, null, 64);
  const rawX = centered.map((row) => dotProduct(row, pc1));

  // Deflate matrix along PC1 for PC2
  const deflated: number[][] = centered.map((row, i) => {
    const s1 = rawX[i];
    return row.map((val, j) => val - s1 * pc1[j]);
  });

  const pc2 =
    maxDim >= 2 && n >= 3
      ? extractPrincipalComponent(deflated, maxDim, pc1, 64)
      : new Array<number>(maxDim).fill(0);
  const rawY = deflated.map((row) => dotProduct(row, pc2));

  let maxAbsX = 0;
  let maxAbsY = 0;
  for (let i = 0; i < n; i += 1) {
    const ax = Math.abs(rawX[i]);
    const ay = Math.abs(rawY[i]);
    if (ax > maxAbsX) maxAbsX = ax;
    if (ay > maxAbsY) maxAbsY = ay;
  }

  const clampUnit = (v: number): number => {
    if (!Number.isFinite(v)) return 0;
    return Math.max(-1, Math.min(1, v));
  };

  return points.map((p, i) => ({
    id: p.id,
    label: p.label ?? p.id,
    x: maxAbsX > 1e-12 ? clampUnit(rawX[i] / maxAbsX) : 0,
    y: maxAbsY > 1e-12 ? clampUnit(rawY[i] / maxAbsY) : 0,
    norm: norms[i],
    dimension: dims[i],
    distance: p.distance ?? null,
  }));
}

// ============================================================================
// 3. Multi-Vendor Vector Index DDL / Config Builder
// ============================================================================

function sanitizeIndexPart(raw: string, fallback: string): string {
  const s = raw
    .trim()
    .replace(/[`"'\[\]]/g, '')
    .replace(/[^a-zA-Z0-9_]+/g, '_')
    .replace(/^_+|_+$/g, '');
  return s || fallback;
}

/**
 * Generates vendor-accurate vector index DDL or JSON configuration for
 * pgvector, OceanBase, TiDB, Milvus, and Qdrant.
 */
export function buildVectorIndexDdl(opts: VectorIndexDdlOptions): string {
  const tableName = (opts.tableName || 'documents').trim();
  const vectorColumn = (opts.vectorColumn || 'embedding').trim();
  const indexType: VectorIndexType = opts.indexType === 'ivfflat' ? 'ivfflat' : 'hnsw';
  const metric: VectorDistanceMetric =
    opts.metric === 'l2' || opts.metric === 'ip' ? opts.metric : 'cosine';
  const hnswM = Math.max(4, Math.min(128, Math.floor(opts.hnswM ?? 16)));
  const hnswEf = Math.max(16, Math.min(2048, Math.floor(opts.hnswEfConstruction ?? 64)));
  const ivfLists = Math.max(1, Math.min(65536, Math.floor(opts.ivfLists ?? 100)));
  const dimension = Math.max(1, Math.floor(opts.dimension ?? 1536));

  const safeTablePart = sanitizeIndexPart(tableName, 'documents');
  const safeColPart = sanitizeIndexPart(vectorColumn, 'embedding');
  const indexName =
    opts.indexName?.trim() || `idx_${safeTablePart}_${safeColPart}_${indexType}`;

  if (opts.vendor === 'pgvector') {
    const opClass =
      metric === 'l2'
        ? 'vector_l2_ops'
        : metric === 'ip'
          ? 'vector_ip_ops'
          : 'vector_cosine_ops';
    if (indexType === 'hnsw') {
      return [
        `CREATE INDEX CONCURRENTLY IF NOT EXISTS ${indexName}`,
        `ON ${tableName}`,
        `USING hnsw (${vectorColumn} ${opClass})`,
        `WITH (m = ${hnswM}, ef_construction = ${hnswEf});`,
      ].join('\n');
    }
    return [
      `CREATE INDEX CONCURRENTLY IF NOT EXISTS ${indexName}`,
      `ON ${tableName}`,
      `USING ivfflat (${vectorColumn} ${opClass})`,
      `WITH (lists = ${ivfLists});`,
    ].join('\n');
  }

  if (opts.vendor === 'oceanbase') {
    const obDist =
      metric === 'l2' ? 'l2' : metric === 'ip' ? 'inner_product' : 'cosine';
    if (indexType === 'hnsw') {
      return [
        `CREATE VECTOR INDEX ${indexName}`,
        `ON ${tableName} (${vectorColumn})`,
        `WITH (distance=${obDist}, type=hnsw, lib=vsag, m=${hnswM}, ef_construction=${hnswEf});`,
      ].join('\n');
    }
    return [
      `CREATE VECTOR INDEX ${indexName}`,
      `ON ${tableName} (${vectorColumn})`,
      `WITH (distance=${obDist}, type=ivf_flat, nlist=${ivfLists});`,
    ].join('\n');
  }

  if (opts.vendor === 'tidb') {
    const distFn =
      metric === 'l2'
        ? 'VEC_L2_DISTANCE'
        : metric === 'ip'
          ? 'VEC_NEGATIVE_INNER_PRODUCT'
          : 'VEC_COSINE_DISTANCE';
    const methodComment =
      indexType === 'ivfflat'
        ? `-- TiDB Vector Index 当前推荐 HNSW（参考估算分组数 lists=${ivfLists}）\n`
        : '';
    return [
      `${methodComment}ALTER TABLE ${tableName} SET TIFLASH REPLICA 1;`,
      `CREATE VECTOR INDEX ${indexName}`,
      `ON ${tableName} ((${distFn}(${vectorColumn})))`,
      `USING HNSW;`,
    ].join('\n');
  }

  if (opts.vendor === 'milvus') {
    const metricType =
      metric === 'l2' ? 'L2' : metric === 'ip' ? 'IP' : 'COSINE';
    const payload = {
      collection_name: tableName,
      field_name: vectorColumn,
      index_name: indexName,
      dimension,
      index_type: indexType === 'hnsw' ? 'HNSW' : 'IVF_FLAT',
      metric_type: metricType,
      params:
        indexType === 'hnsw'
          ? { M: hnswM, efConstruction: hnswEf }
          : { nlist: ivfLists },
    };
    return JSON.stringify(payload, null, 2);
  }

  // Qdrant JSON index & collection configuration
  const qdrantDistance =
    metric === 'l2' ? 'Euclid' : metric === 'ip' ? 'Dot' : 'Cosine';
  const qdrantPayload = {
    collection_name: tableName,
    vectors: {
      [vectorColumn]: {
        size: dimension,
        distance: qdrantDistance,
      },
    },
    hnsw_config: {
      m: indexType === 'hnsw' ? hnswM : 0,
      ef_construct: hnswEf,
      full_scan_threshold: indexType === 'ivfflat' ? ivfLists * 100 : 10000,
    },
    optimizers_config: {
      indexing_threshold: 20000,
    },
  };
  return JSON.stringify(qdrantPayload, null, 2);
}

// ============================================================================
// 4. Deterministic Seeded Fruchterman-Reingold Force-Directed Graph Layout
// ============================================================================

const GRAPH_LABEL_PALETTE = [
  '#3871e1',
  '#10b981',
  '#f59e0b',
  '#8b5cf6',
  '#ec4899',
  '#06b6d4',
  '#ef4444',
  '#14b8a6',
];

function fnv1aHash(str: string): number {
  let h = 2166136261;
  for (let i = 0; i < str.length; i += 1) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}

function createMulberry32(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/**
 * Computes a deterministic seeded Fruchterman-Reingold force-directed layout
 * keeping all node centers inside `[padding, width - padding] x [padding, height - padding]`.
 */
export function computeForceGraphLayout(
  nodes: ForceGraphInputNode[],
  edges: ForceGraphInputEdge[],
  width = 760,
  height = 460,
  iterations = 90,
): ForceGraphLayoutResult {
  const safeW = Math.max(160, Math.floor(width));
  const safeH = Math.max(160, Math.floor(height));
  const padding = Math.min(48, Math.max(16, Math.floor(Math.min(safeW, safeH) * 0.1)));
  const minX = padding;
  const maxX = safeW - padding;
  const minY = padding;
  const maxY = safeH - padding;
  const innerW = Math.max(1, maxX - minX);
  const innerH = Math.max(1, maxY - minY);

  // Deduplicate nodes preserving input order
  const uniqueNodes: ForceGraphInputNode[] = [];
  const indexById = new Map<string, number>();
  for (const n of nodes ?? []) {
    if (!n || !n.id || indexById.has(n.id)) continue;
    indexById.set(n.id, uniqueNodes.length);
    uniqueNodes.push(n);
  }

  const count = uniqueNodes.length;
  if (count === 0) {
    return { width: safeW, height: safeH, nodes: [], edges: [] };
  }

  // Filter valid edges whose endpoints exist
  const validEdges: Array<{
    id: string;
    source: string;
    target: string;
    srcIdx: number;
    tgtIdx: number;
    relationType: string;
  }> = [];
  const degree = new Array<number>(count).fill(0);

  for (const e of edges ?? []) {
    if (!e) continue;
    const srcIdx = indexById.get(e.source);
    const tgtIdx = indexById.get(e.target);
    if (srcIdx === undefined || tgtIdx === undefined) continue;
    degree[srcIdx] += 1;
    if (tgtIdx !== srcIdx) degree[tgtIdx] += 1;
    validEdges.push({
      id: e.id || `${e.source}->${e.target}:${validEdges.length}`,
      source: e.source,
      target: e.target,
      srcIdx,
      tgtIdx,
      relationType: e.relationType || 'REL',
    });
  }

  // Deterministic seed derived from node IDs
  const seedStr = uniqueNodes.map((n) => n.id).join('|');
  const rng = createMulberry32(fnv1aHash(seedStr) ^ 0x9e3779b9);

  const posX = new Array<number>(count);
  const posY = new Array<number>(count);
  const dispX = new Array<number>(count);
  const dispY = new Array<number>(count);

  const cx = safeW / 2;
  const cy = safeH / 2;

  if (count === 1) {
    posX[0] = cx;
    posY[0] = cy;
  } else {
    const initRadius = Math.min(innerW, innerH) * 0.36;
    for (let i = 0; i < count; i += 1) {
      const angle = (2 * Math.PI * i) / count;
      const jitterR = 0.82 + rng() * 0.32;
      posX[i] = Math.max(minX, Math.min(maxX, cx + Math.cos(angle) * initRadius * jitterR));
      posY[i] = Math.max(minY, Math.min(maxY, cy + Math.sin(angle) * initRadius * jitterR));
    }

    const area = innerW * innerH;
    const k = Math.sqrt(area / count);
    const safeIter = Math.max(1, Math.min(400, Math.floor(iterations)));
    const initialTemp = Math.min(innerW, innerH) * 0.24;

    for (let step = 0; step < safeIter; step += 1) {
      dispX.fill(0);
      dispY.fill(0);

      // Pairwise repulsive forces
      for (let i = 0; i < count; i += 1) {
        for (let j = i + 1; j < count; j += 1) {
          let dx = posX[i] - posX[j];
          let dy = posY[i] - posY[j];
          let dist = Math.hypot(dx, dy);
          if (dist < 0.01) {
            dx = (rng() - 0.5) * 0.5 || 0.25;
            dy = (rng() - 0.5) * 0.5 || -0.25;
            dist = Math.hypot(dx, dy);
          }
          const force = (k * k) / dist;
          const fx = (dx / dist) * force;
          const fy = (dy / dist) * force;
          dispX[i] += fx;
          dispY[i] += fy;
          dispX[j] -= fx;
          dispY[j] -= fy;
        }
      }

      // Edge attractive forces
      for (const e of validEdges) {
        if (e.srcIdx === e.tgtIdx) continue;
        const dx = posX[e.srcIdx] - posX[e.tgtIdx];
        const dy = posY[e.srcIdx] - posY[e.tgtIdx];
        const dist = Math.hypot(dx, dy);
        if (dist < 0.01) continue;
        const force = (dist * dist) / k;
        const fx = (dx / dist) * force;
        const fy = (dy / dist) * force;
        dispX[e.srcIdx] -= fx;
        dispY[e.srcIdx] -= fy;
        dispX[e.tgtIdx] += fx;
        dispY[e.tgtIdx] += fy;
      }

      // Gentle gravity toward center to keep disconnected components balanced
      for (let i = 0; i < count; i += 1) {
        dispX[i] += (cx - posX[i]) * 0.06;
        dispY[i] += (cy - posY[i]) * 0.06;
      }

      const temp = initialTemp * (1 - step / safeIter) + 1.2;
      for (let i = 0; i < count; i += 1) {
        const dLen = Math.hypot(dispX[i], dispY[i]);
        if (dLen > 0) {
          const limited = Math.min(dLen, temp);
          posX[i] += (dispX[i] / dLen) * limited;
          posY[i] += (dispY[i] / dLen) * limited;
        }
        posX[i] = Math.max(minX, Math.min(maxX, posX[i]));
        posY[i] = Math.max(minY, Math.min(maxY, posY[i]));
      }
    }
  }

  // Label -> deterministic palette color
  const labelColorMap = new Map<string, string>();
  const positionedNodes: ForceGraphPositionedNode[] = uniqueNodes.map((n, i) => {
    const primaryLabel =
      Array.isArray(n.labels) && n.labels.length > 0 && n.labels[0]
        ? n.labels[0]
        : 'Node';
    let color = labelColorMap.get(primaryLabel);
    if (!color) {
      color = GRAPH_LABEL_PALETTE[labelColorMap.size % GRAPH_LABEL_PALETTE.length];
      labelColorMap.set(primaryLabel, color);
    }
    return {
      id: n.id,
      displayLabel: n.displayLabel?.trim() || n.id,
      primaryLabel,
      x: Math.round(posX[i] * 100) / 100,
      y: Math.round(posY[i] * 100) / 100,
      degree: degree[i],
      color,
    };
  });

  // Track parallel edge counts for slight midpoint offset
  const pairCounts = new Map<string, number>();
  const positionedEdges: ForceGraphPositionedEdge[] = validEdges.map((e) => {
    const u = positionedNodes[e.srcIdx];
    const v = positionedNodes[e.tgtIdx];
    const pairKey = e.srcIdx <= e.tgtIdx ? `${e.srcIdx}:${e.tgtIdx}` : `${e.tgtIdx}:${e.srcIdx}`;
    const seen = pairCounts.get(pairKey) ?? 0;
    pairCounts.set(pairKey, seen + 1);

    let mx = (u.x + v.x) / 2;
    let my = (u.y + v.y) / 2;
    if (e.srcIdx === e.tgtIdx) {
      mx = u.x + 28;
      my = u.y - 28;
    } else if (seen > 0) {
      const dx = v.x - u.x;
      const dy = v.y - u.y;
      const len = Math.hypot(dx, dy) || 1;
      const offset = (seen % 2 === 1 ? 1 : -1) * Math.ceil(seen / 2) * 18;
      mx += (-dy / len) * offset;
      my += (dx / len) * offset;
    }

    return {
      id: e.id,
      source: e.source,
      target: e.target,
      relationType: e.relationType,
      x1: u.x,
      y1: u.y,
      x2: v.x,
      y2: v.y,
      mx: Math.round(mx * 100) / 100,
      my: Math.round(my * 100) / 100,
    };
  });

  return {
    width: safeW,
    height: safeH,
    nodes: positionedNodes,
    edges: positionedEdges,
  };
}

// ============================================================================
// 5. SQL Column-Level Lineage Parser, Blast Radius & 3-Tier SVG DAG Layout
// ============================================================================

const SQL_KEYWORDS = new Set([
  'SELECT', 'DISTINCT', 'ALL', 'FROM', 'WHERE', 'JOIN', 'INNER', 'LEFT', 'RIGHT',
  'FULL', 'OUTER', 'CROSS', 'NATURAL', 'LATERAL', 'ON', 'USING', 'AS', 'AND', 'OR',
  'NOT', 'IN', 'IS', 'NULL', 'TRUE', 'FALSE', 'CASE', 'WHEN', 'THEN', 'ELSE', 'END',
  'GROUP', 'BY', 'HAVING', 'ORDER', 'ASC', 'DESC', 'LIMIT', 'OFFSET', 'FETCH',
  'UNION', 'INTERSECT', 'EXCEPT', 'WITH', 'RECURSIVE', 'INTO', 'INSERT', 'VALUES',
  'CREATE', 'REPLACE', 'TEMP', 'TEMPORARY', 'MATERIALIZED', 'VIEW', 'TABLE',
  'OVER', 'PARTITION', 'ROWS', 'RANGE', 'BETWEEN', 'PRECEDING', 'FOLLOWING',
  'CURRENT', 'ROW', 'UNBOUNDED', 'CAST', 'CONVERT', 'EXTRACT', 'INTERVAL',
  'LIKE', 'ILIKE', 'REGEXP', 'SIMILAR', 'TO', 'ESCAPE', 'EXISTS', 'ANY', 'SOME',
  'FILTER', 'WITHIN', 'DATE', 'TIME', 'TIMESTAMP', 'YEAR', 'MONTH', 'DAY', 'HOUR',
  'MINUTE', 'SECOND', 'INT', 'INTEGER', 'BIGINT', 'SMALLINT', 'DECIMAL', 'NUMERIC',
  'FLOAT', 'DOUBLE', 'VARCHAR', 'CHAR', 'TEXT', 'BOOLEAN', 'BOOL', 'JSON', 'JSONB',
  'COALESCE', 'NULLIF', 'IF', 'IFNULL', 'NVL', 'ROUND', 'FLOOR', 'CEIL', 'ABS',
  'UPPER', 'LOWER', 'TRIM', 'SUBSTR', 'SUBSTRING', 'CONCAT', 'CONCAT_WS', 'LENGTH',
  'NOW', 'CURRENT_DATE', 'CURRENT_TIMESTAMP', 'DATE_TRUNC', 'TO_CHAR', 'TO_DATE',
]);

const AGGREGATE_FN_RE =
  /\b(?:SUM|COUNT|AVG|MIN|MAX|GROUP_CONCAT|STRING_AGG|ARRAY_AGG|JSON_AGG|JSONB_AGG|STDDEV|STDDEV_POP|STDDEV_SAMP|VARIANCE|VAR_POP|VAR_SAMP|PERCENTILE_CONT|PERCENTILE_DISC|MEDIAN|ANY_VALUE|ARG_MAX|ARG_MIN|UNIQ|UNIQEXACT|QUANTILE)\s*\(/i;

function stripSqlComments(sql: string): string {
  let out = '';
  let i = 0;
  const n = sql.length;
  let inSingle = false;
  let inDouble = false;

  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';

    if (inSingle) {
      out += ch;
      if (ch === "'" && next === "'") {
        out += next;
        i += 2;
        continue;
      }
      if (ch === "'") inSingle = false;
      i += 1;
      continue;
    }

    if (inDouble) {
      out += ch;
      if (ch === '"' && next === '"') {
        out += next;
        i += 2;
        continue;
      }
      if (ch === '"') inDouble = false;
      i += 1;
      continue;
    }

    if (ch === "'") {
      inSingle = true;
      out += ch;
      i += 1;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      out += ch;
      i += 1;
      continue;
    }
    if (ch === '-' && next === '-') {
      while (i < n && sql[i] !== '\n') i += 1;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i + 1 < n && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i += 2;
      out += ' ';
      continue;
    }
    out += ch;
    i += 1;
  }
  return out;
}

function unquoteIdent(ident: string): string {
  return ident
    .trim()
    .replace(/^[`"'\[]+/, '')
    .replace(/[`"'\]]+$/, '')
    .trim();
}

function splitTopLevelCommas(segment: string): string[] {
  const items: string[] = [];
  let depth = 0;
  let inSingle = false;
  let inDouble = false;
  let inBacktick = false;
  let start = 0;

  for (let i = 0; i < segment.length; i += 1) {
    const ch = segment[i];
    if (inSingle) {
      if (ch === "'" && segment[i + 1] === "'") {
        i += 1;
      } else if (ch === "'") {
        inSingle = false;
      }
      continue;
    }
    if (inDouble) {
      if (ch === '"') inDouble = false;
      continue;
    }
    if (inBacktick) {
      if (ch === '`') inBacktick = false;
      continue;
    }
    if (ch === "'") {
      inSingle = true;
    } else if (ch === '"') {
      inDouble = true;
    } else if (ch === '`') {
      inBacktick = true;
    } else if (ch === '(') {
      depth += 1;
    } else if (ch === ')') {
      depth = Math.max(0, depth - 1);
    } else if (ch === ',' && depth === 0) {
      const part = segment.slice(start, i).trim();
      if (part) items.push(part);
      start = i + 1;
    }
  }
  const tail = segment.slice(start).trim();
  if (tail) items.push(tail);
  return items;
}

function findMatchingParen(text: string, openIdx: number): number {
  let depth = 0;
  let inSingle = false;
  let inDouble = false;
  for (let i = openIdx; i < text.length; i += 1) {
    const ch = text[i];
    if (inSingle) {
      if (ch === "'" && text[i + 1] === "'") i += 1;
      else if (ch === "'") inSingle = false;
      continue;
    }
    if (inDouble) {
      if (ch === '"') inDouble = false;
      continue;
    }
    if (ch === "'") inSingle = true;
    else if (ch === '"') inDouble = true;
    else if (ch === '(') depth += 1;
    else if (ch === ')') {
      depth -= 1;
      if (depth === 0) return i;
    }
  }
  return -1;
}

function findTopLevelKeyword(text: string, keyword: string, startFrom = 0): number {
  const upperKw = keyword.toUpperCase();
  const kwLen = upperKw.length;
  let depth = 0;
  let inSingle = false;
  let inDouble = false;
  let inBacktick = false;

  for (let i = startFrom; i < text.length; i += 1) {
    const ch = text[i];
    if (inSingle) {
      if (ch === "'" && text[i + 1] === "'") i += 1;
      else if (ch === "'") inSingle = false;
      continue;
    }
    if (inDouble) {
      if (ch === '"') inDouble = false;
      continue;
    }
    if (inBacktick) {
      if (ch === '`') inBacktick = false;
      continue;
    }
    if (ch === "'") inSingle = true;
    else if (ch === '"') inDouble = true;
    else if (ch === '`') inBacktick = true;
    else if (ch === '(') depth += 1;
    else if (ch === ')') depth = Math.max(0, depth - 1);
    else if (depth === 0) {
      const prev = i > 0 ? text[i - 1] : ' ';
      const after = i + kwLen < text.length ? text[i + kwLen] : ' ';
      if (
        !/[A-Za-z0-9_$]/.test(prev) &&
        !/[A-Za-z0-9_$]/.test(after) &&
        text.slice(i, i + kwLen).toUpperCase() === upperKw
      ) {
        return i;
      }
    }
  }
  return -1;
}

interface ParsedCteBlock {
  name: string;
  explicitColumns: string[];
  bodySql: string;
}

function extractLeadingCtes(sql: string): { ctes: ParsedCteBlock[]; remainderSql: string } {
  const trimmed = sql.trim();
  const withMatch = trimmed.match(/^WITH\s+(?:RECURSIVE\s+)?/i);
  if (!withMatch) return { ctes: [], remainderSql: trimmed };

  const ctes: ParsedCteBlock[] = [];
  let pos = withMatch[0].length;
  const len = trimmed.length;

  while (pos < len) {
    while (pos < len && /[\s,]/.test(trimmed[pos])) pos += 1;

    const headerMatch = trimmed
      .slice(pos)
      .match(/^([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)\s*(?:\(([^)]*)\))?\s+AS\s*\(/i);
    if (!headerMatch) break;

    const cteName = unquoteIdent(headerMatch[1]);
    const explicitColumns = headerMatch[2]
      ? splitTopLevelCommas(headerMatch[2]).map(unquoteIdent).filter(Boolean)
      : [];
    const openParenIdx = pos + headerMatch[0].length - 1;
    const closeParenIdx = findMatchingParen(trimmed, openParenIdx);
    if (closeParenIdx < 0) break;

    const bodySql = trimmed.slice(openParenIdx + 1, closeParenIdx).trim();
    ctes.push({ name: cteName, explicitColumns, bodySql });

    pos = closeParenIdx + 1;
    while (pos < len && /\s/.test(trimmed[pos])) pos += 1;
    if (trimmed[pos] === ',') {
      pos += 1;
      continue;
    }
    break;
  }

  return {
    ctes,
    remainderSql: trimmed.slice(pos).trim(),
  };
}

interface SelectAnalysisContext {
  cteNames: Set<string>;
  referencedTables: Set<string>;
  warnings: string[];
}

function parseFromAndJoinAliases(fromSegment: string): {
  aliasMap: Map<string, string>;
  orderedTables: string[];
} {
  const aliasMap = new Map<string, string>();
  const orderedTables: string[] = [];

  // Replace top-level parenthesized subqueries with placeholders so regex stays accurate
  let masked = '';
  let depth = 0;
  let inSingle = false;
  for (let i = 0; i < fromSegment.length; i += 1) {
    const ch = fromSegment[i];
    if (inSingle) {
      if (ch === "'") inSingle = false;
      masked += ' ';
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      masked += ' ';
      continue;
    }
    if (ch === '(') {
      depth += 1;
      masked += depth === 1 ? '(__SUBQ__)' : '';
      continue;
    }
    if (ch === ')') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth === 0) masked += ch;
  }

  const registerTable = (rawTable: string, rawAlias?: string) => {
    const cleanTable = rawTable
      .split('.')
      .map(unquoteIdent)
      .filter(Boolean)
      .join('.');
    if (!cleanTable || cleanTable === '__SUBQ__') return;
    if (!orderedTables.includes(cleanTable)) orderedTables.push(cleanTable);
    const shortName = cleanTable.includes('.') ? cleanTable.split('.').pop()! : cleanTable;
    aliasMap.set(cleanTable.toLowerCase(), cleanTable);
    aliasMap.set(shortName.toLowerCase(), cleanTable);
    if (rawAlias) {
      const cleanAlias = unquoteIdent(rawAlias);
      if (cleanAlias && !SQL_KEYWORDS.has(cleanAlias.toUpperCase())) {
        aliasMap.set(cleanAlias.toLowerCase(), cleanTable);
      }
    }
  };

  // Match FROM / JOIN table [AS] alias
  const clauseRe =
    /\b(?:FROM|JOIN)\s+([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*(?:[`"'\]]?\.[`"'\[]?[A-Za-z_][A-Za-z0-9_$]*)*[`"'\]]?)(?:\s+(?:AS\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?))?/gi;
  let m: RegExpExecArray | null;
  while ((m = clauseRe.exec(masked)) !== null) {
    const tbl = m[1];
    if (SQL_KEYWORDS.has(unquoteIdent(tbl).toUpperCase())) continue;
    const aliasCand = m[2];
    const validAlias =
      aliasCand && !SQL_KEYWORDS.has(unquoteIdent(aliasCand).toUpperCase())
        ? aliasCand
        : undefined;
    registerTable(tbl, validAlias);
  }

  // Also handle comma-separated tables inside initial FROM clause before first JOIN/WHERE
  const joinPos = findTopLevelKeyword(masked, 'JOIN');
  const headFrom = (joinPos >= 0 ? masked.slice(0, joinPos) : masked).replace(/^\s*FROM\s+/i, '');
  if (headFrom.includes(',')) {
    for (const part of splitTopLevelCommas(headFrom)) {
      const pm = part
        .trim()
        .match(
          /^([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*(?:[`"'\]]?\.[`"'\[]?[A-Za-z_][A-Za-z0-9_$]*)*[`"'\]]?)(?:\s+(?:AS\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?))?$/i,
        );
      if (pm && !SQL_KEYWORDS.has(unquoteIdent(pm[1]).toUpperCase())) {
        registerTable(pm[1], pm[2]);
      }
    }
  }

  return { aliasMap, orderedTables };
}

function splitProjectionAndAlias(item: string): { expr: string; alias: string | null } {
  const trimmed = item.trim();
  // Explicit `... AS alias` at top level
  let depth = 0;
  let inSingle = false;
  let inDouble = false;
  let lastAsIdx = -1;

  for (let i = 0; i < trimmed.length; i += 1) {
    const ch = trimmed[i];
    if (inSingle) {
      if (ch === "'" && trimmed[i + 1] === "'") i += 1;
      else if (ch === "'") inSingle = false;
      continue;
    }
    if (inDouble) {
      if (ch === '"') inDouble = false;
      continue;
    }
    if (ch === "'") inSingle = true;
    else if (ch === '"') inDouble = true;
    else if (ch === '(') depth += 1;
    else if (ch === ')') depth = Math.max(0, depth - 1);
    else if (depth === 0) {
      const prev = i > 0 ? trimmed[i - 1] : ' ';
      const next = i + 2 < trimmed.length ? trimmed[i + 2] : ' ';
      if (
        /\s/.test(prev) &&
        /\s/.test(next) &&
        trimmed.slice(i, i + 2).toUpperCase() === 'AS'
      ) {
        lastAsIdx = i;
      }
    }
  }

  if (lastAsIdx > 0) {
    const expr = trimmed.slice(0, lastAsIdx).trim();
    const aliasRaw = trimmed.slice(lastAsIdx + 2).trim();
    const alias = unquoteIdent(aliasRaw);
    if (alias && /^[A-Za-z_][A-Za-z0-9_$]*$/.test(alias)) {
      return { expr, alias };
    }
  }

  // Implicit trailing alias: `<expr> <alias>` where trailing token is a valid non-keyword identifier
  const implicitMatch = trimmed.match(
    /^([\s\S]+?)\s+([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)$/,
  );
  if (implicitMatch) {
    const left = implicitMatch[1].trim();
    const cand = unquoteIdent(implicitMatch[2]);
    // Ensure left has balanced parens and doesn't end with an operator
    let d = 0;
    for (const c of left) {
      if (c === '(') d += 1;
      else if (c === ')') d -= 1;
    }
    if (
      d === 0 &&
      !/[+\-*/=<>|&,.]$/.test(left) &&
      !SQL_KEYWORDS.has(cand.toUpperCase()) &&
      !/\b(?:AND|OR|WHEN|THEN|ELSE|CASE|FROM|AS)$/i.test(left)
    ) {
      return { expr: left, alias: cand };
    }
  }

  return { expr: trimmed, alias: null };
}

function stripStringLiterals(expr: string): string {
  return expr.replace(/'(?:''|[^'])*'/g, "''");
}

function parseSelectStatementLineage(
  selectSql: string,
  targetName: string,
  explicitTargetCols: string[],
  ctx: SelectAnalysisContext,
): ClientColumnLineageEdge[] {
  const edges: ClientColumnLineageEdge[] = [];
  const trimmed = selectSql.trim().replace(/;+\s*$/, '');
  const selectIdx = findTopLevelKeyword(trimmed, 'SELECT');
  if (selectIdx < 0) return edges;

  const afterSelect = selectIdx + 6;
  const fromIdx = findTopLevelKeyword(trimmed, 'FROM', afterSelect);
  const selectBody = (
    fromIdx >= 0 ? trimmed.slice(afterSelect, fromIdx) : trimmed.slice(afterSelect)
  )
    .replace(/^\s*(?:DISTINCT|ALL)\s+/i, '')
    .trim();

  let fromSegment = '';
  if (fromIdx >= 0) {
    let endFrom = trimmed.length;
    for (const stopper of ['WHERE', 'GROUP', 'HAVING', 'ORDER', 'LIMIT', 'UNION', 'INTERSECT', 'EXCEPT']) {
      const kIdx = findTopLevelKeyword(trimmed, stopper, fromIdx + 4);
      if (kIdx >= 0 && kIdx < endFrom) endFrom = kIdx;
    }
    fromSegment = trimmed.slice(fromIdx, endFrom).trim();
  }

  const { aliasMap, orderedTables } = parseFromAndJoinAliases(fromSegment);
  for (const tbl of orderedTables) {
    if (!ctx.cteNames.has(tbl.toLowerCase())) {
      ctx.referencedTables.add(tbl);
    }
  }

  const defaultTable = orderedTables[0] ?? 'unknown_source';
  const projections = splitTopLevelCommas(selectBody);

  projections.forEach((rawItem, idx) => {
    const item = rawItem.trim();
    if (!item) return;

    // Wildcard projection: `*` or `alias.*`
    const starMatch = item.match(/^(?:([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)\.)?\*$/);
    if (starMatch) {
      const prefix = starMatch[1] ? unquoteIdent(starMatch[1]) : null;
      const srcTbl = prefix
        ? (aliasMap.get(prefix.toLowerCase()) ?? prefix)
        : defaultTable;
      const isCte = ctx.cteNames.has(srcTbl.toLowerCase());
      edges.push({
        sourceTable: srcTbl,
        sourceColumn: '*',
        targetName,
        targetColumn: explicitTargetCols[idx] || '*',
        transformExpr: item,
        relationKind: isCte ? 'cte' : 'direct',
      });
      ctx.warnings.push(
        `检测到通配符投影 "${item}"（目标 ${targetName}），建议显式声明列名以提升结构变更血缘精度。`,
      );
      return;
    }

    const { expr, alias } = splitProjectionAndAlias(item);
    const sanitizedExpr = stripStringLiterals(expr);
    const isAgg = AGGREGATE_FN_RE.test(sanitizedExpr);

    // Check if expression is a pure direct column ref: `a.col` or `col`
    const directQualified = expr.match(
      /^([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)\.([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)$/,
    );
    const directPlain = expr.match(/^([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)$/);

    const inferredTargetCol =
      explicitTargetCols[idx] ||
      alias ||
      (directQualified
        ? unquoteIdent(directQualified[2])
        : directPlain
          ? unquoteIdent(directPlain[1])
          : `col_${idx + 1}`);

    const refs: Array<{ table: string; column: string }> = [];
    const seenRef = new Set<string>();

    const addRef = (table: string, column: string) => {
      const key = `${table.toLowerCase()}.${column.toLowerCase()}`;
      if (seenRef.has(key)) return;
      seenRef.add(key);
      refs.push({ table, column });
    };

    // 1. Qualified column references `alias.column`
    const qualifiedSpans: Array<[number, number]> = [];
    const qualRe =
      /([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)\.([`"'\[]?[A-Za-z_][A-Za-z0-9_$]*[`"'\]]?)/g;
    let qm: RegExpExecArray | null;
    while ((qm = qualRe.exec(sanitizedExpr)) !== null) {
      const rawPrefix = unquoteIdent(qm[1]);
      const rawCol = unquoteIdent(qm[2]);
      if (SQL_KEYWORDS.has(rawCol.toUpperCase())) continue;
      const resolvedTable = aliasMap.get(rawPrefix.toLowerCase()) ?? rawPrefix;
      addRef(resolvedTable, rawCol);
      qualifiedSpans.push([qm.index, qm.index + qm[0].length]);
    }

    // 2. Unqualified column identifiers (ignoring function names followed by `(`, SQL keywords, and qualified spans)
    const idRe = /\b([A-Za-z_][A-Za-z0-9_$]*)\b/g;
    let im: RegExpExecArray | null;
    while ((im = idRe.exec(sanitizedExpr)) !== null) {
      const start = im.index;
      const end = start + im[0].length;
      if (qualifiedSpans.some(([s, e]) => start >= s && end <= e)) continue;
      const token = im[1];
      if (SQL_KEYWORDS.has(token.toUpperCase())) continue;
      // Skip function calls like `SUM(` or `COALESCE(`
      const afterSlice = sanitizedExpr.slice(end);
      if (/^\s*\(/.test(afterSlice)) continue;
      // Skip if token is itself a table alias already bound
      if (aliasMap.has(token.toLowerCase()) && sanitizedExpr[end] === '.') continue;
      addRef(defaultTable, token);
    }

    if (refs.length === 0) return;

    const isSimpleDirect = Boolean(directQualified || directPlain);
    for (const r of refs) {
      const fromCte = ctx.cteNames.has(r.table.toLowerCase());
      let kind: LineageRelationKind;
      if (isAgg) {
        kind = 'aggregate';
      } else if (fromCte) {
        kind = 'cte';
      } else if (isSimpleDirect) {
        kind = 'direct';
      } else {
        kind = 'expression';
      }

      edges.push({
        sourceTable: r.table,
        sourceColumn: r.column,
        targetName,
        targetColumn: inferredTargetCol,
        transformExpr: expr.trim(),
        relationKind: kind,
      });
    }
  });

  return edges;
}

function normalizeColumnTargetMatch(
  sourceTable: string,
  sourceColumn: string,
  targetSpec: string,
): boolean {
  const cleanSpec = targetSpec
    .trim()
    .replace(/[`"'\[\]]/g, '')
    .toLowerCase();
  if (!cleanSpec) return false;
  const srcColLow = sourceColumn.toLowerCase();
  const srcTblLow = sourceTable.toLowerCase();
  const srcTblShort = srcTblLow.includes('.') ? srcTblLow.split('.').pop()! : srcTblLow;

  if (cleanSpec.includes('.')) {
    const parts = cleanSpec.split('.');
    const wantCol = parts.pop()!;
    const wantTbl = parts.join('.');
    const wantTblShort = wantTbl.includes('.') ? wantTbl.split('.').pop()! : wantTbl;
    const colMatch = srcColLow === wantCol || srcColLow === '*';
    const tblMatch =
      srcTblLow === wantTbl ||
      srcTblShort === wantTbl ||
      srcTblShort === wantTblShort;
    return colMatch && tblMatch;
  }

  return srcColLow === cleanSpec || srcColLow === '*';
}

/**
 * Builds a deterministic 3-tier SVG DAG (`source -> cte/transform -> target output`)
 * and blast-radius highlights from a list of column lineage edges.
 */
export function buildLineageDagFromEdges(
  edges: ClientColumnLineageEdge[],
  droppedOrAlteredColumn?: string | null,
  externalImpactedOutputs?: string[],
): {
  impactedOutputs: string[];
  impactSeverity: LineageImpactSeverity;
  dagNodes: LineageDagNode[];
  dagEdges: LineageDagEdge[];
} {
  // Determine which tables are intermediate CTEs (appear as BOTH targetName and sourceTable)
  const targetNames = new Set(edges.map((e) => e.targetName.toLowerCase()));
  const sourceNames = new Set(edges.map((e) => e.sourceTable.toLowerCase()));
  const intermediateTables = new Set<string>();
  for (const t of targetNames) {
    if (sourceNames.has(t)) intermediateTables.add(t);
  }

  // Transitive blast-radius propagation
  const impactedNodeKeys = new Set<string>();
  const impactedEdgeIdx = new Set<number>();
  const impactedOutputsSet = new Set<string>(externalImpactedOutputs ?? []);

  const spec = (droppedOrAlteredColumn ?? '').trim();
  if (spec) {
    edges.forEach((e, idx) => {
      if (normalizeColumnTargetMatch(e.sourceTable, e.sourceColumn, spec)) {
        impactedEdgeIdx.add(idx);
        impactedNodeKeys.add(`${e.sourceTable.toLowerCase()}.${e.sourceColumn.toLowerCase()}`);
        impactedNodeKeys.add(`${e.targetName.toLowerCase()}.${e.targetColumn.toLowerCase()}`);
      }
    });

    // Transitive BFS expansion across CTE chains
    let changed = true;
    while (changed) {
      changed = false;
      edges.forEach((e, idx) => {
        if (impactedEdgeIdx.has(idx)) return;
        const srcKey = `${e.sourceTable.toLowerCase()}.${e.sourceColumn.toLowerCase()}`;
        const srcWild = `${e.sourceTable.toLowerCase()}.*`;
        if (impactedNodeKeys.has(srcKey) || (e.sourceColumn === '*' && impactedNodeKeys.has(srcWild))) {
          impactedEdgeIdx.add(idx);
          impactedNodeKeys.add(`${e.targetName.toLowerCase()}.${e.targetColumn.toLowerCase()}`);
          changed = true;
        }
      });
    }

    edges.forEach((e, idx) => {
      if (impactedEdgeIdx.has(idx)) {
        impactedOutputsSet.add(`${e.targetName}.${e.targetColumn}`);
      }
    });
  } else if (externalImpactedOutputs && externalImpactedOutputs.length > 0) {
    for (const out of externalImpactedOutputs) {
      impactedNodeKeys.add(out.toLowerCase());
    }
    edges.forEach((e, idx) => {
      const tgtKey = `${e.targetName.toLowerCase()}.${e.targetColumn.toLowerCase()}`;
      if (impactedNodeKeys.has(tgtKey)) {
        impactedEdgeIdx.add(idx);
        impactedNodeKeys.add(`${e.sourceTable.toLowerCase()}.${e.sourceColumn.toLowerCase()}`);
      }
    });
  }

  const impactedOutputs = Array.from(impactedOutputsSet);

  // Determine impact severity
  let impactSeverity: LineageImpactSeverity = 'none';
  if (impactedOutputs.length > 0) {
    let hasAggOrTransitive = false;
    edges.forEach((e, idx) => {
      if (
        impactedEdgeIdx.has(idx) &&
        (e.relationKind === 'aggregate' || e.relationKind === 'cte')
      ) {
        hasAggOrTransitive = true;
      }
    });
    if (impactedOutputs.length >= 4 || (hasAggOrTransitive && impactedOutputs.length >= 2)) {
      impactSeverity = 'high';
    } else if (impactedOutputs.length >= 2 || hasAggOrTransitive) {
      impactSeverity = 'medium';
    } else {
      impactSeverity = 'low';
    }
  }

  // Construct 3-tier DAG nodes & edges
  const nodeMap = new Map<string, LineageDagNode>();
  const dagEdges: LineageDagEdge[] = [];
  const edgeSeen = new Set<string>();

  const upsertNode = (
    id: string,
    table: string,
    column: string,
    tier: 0 | 1 | 2,
    impacted: boolean,
  ): LineageDagNode => {
    const existing = nodeMap.get(id);
    if (existing) {
      if (impacted) existing.impacted = true;
      return existing;
    }
    const created: LineageDagNode = {
      id,
      table,
      column,
      tier,
      impacted,
      x: 0,
      y: 0,
    };
    nodeMap.set(id, created);
    return created;
  };

  const pushDagEdge = (
    fromId: string,
    toId: string,
    label: string,
    kind: string,
    impacted: boolean,
  ) => {
    const key = `${fromId}->${toId}:${kind}`;
    if (edgeSeen.has(key)) return;
    edgeSeen.add(key);
    dagEdges.push({
      id: `de-${dagEdges.length + 1}`,
      fromId,
      toId,
      label,
      kind,
      impacted,
    });
  };

  edges.forEach((e, idx) => {
    const isImp = impactedEdgeIdx.has(idx);
    const srcIsInterm = intermediateTables.has(e.sourceTable.toLowerCase());
    const tgtIsInterm = intermediateTables.has(e.targetName.toLowerCase());

    const srcTier: 0 | 1 = srcIsInterm ? 1 : 0;
    const tgtTier: 1 | 2 = tgtIsInterm ? 1 : 2;

    const srcId = `${srcTier}:${e.sourceTable}.${e.sourceColumn}`;
    const tgtId = `${tgtTier}:${e.targetName}.${e.targetColumn}`;

    upsertNode(srcId, e.sourceTable, e.sourceColumn, srcTier, isImp);
    upsertNode(tgtId, e.targetName, e.targetColumn, tgtTier, isImp);

    // If going directly from tier 0 source to tier 2 target via expression/aggregate,
    // insert a dedicated tier-1 transform/aggregate node to preserve 3-tier clarity.
    if (srcTier === 0 && tgtTier === 2 && (e.relationKind === 'aggregate' || e.relationKind === 'expression')) {
      const shortExpr =
        e.transformExpr.length > 26
          ? `${e.transformExpr.slice(0, 23)}...`
          : e.transformExpr;
      const midId = `1:tx:${e.targetName}.${e.targetColumn}`;
      const midTable = e.relationKind === 'aggregate' ? 'AGGREGATE' : 'TRANSFORM';
      upsertNode(midId, midTable, shortExpr, 1, isImp);
      pushDagEdge(srcId, midId, e.relationKind, e.relationKind, isImp);
      pushDagEdge(midId, tgtId, e.targetColumn, e.relationKind, isImp);
    } else {
      pushDagEdge(srcId, tgtId, e.relationKind, e.relationKind, isImp);
    }
  });

  // Assign deterministic 3-tier coordinates
  const tiers: [LineageDagNode[], LineageDagNode[], LineageDagNode[]] = [[], [], []];
  for (const node of nodeMap.values()) {
    tiers[node.tier].push(node);
  }

  const maxRows = Math.max(1, tiers[0].length, tiers[1].length, tiers[2].length);
  const rowPitch = 62;
  const topPad = 48;
  const totalSpan = (maxRows - 1) * rowPitch;
  const tierX: [number, number, number] = [110, 400, 690];

  ([0, 1, 2] as const).forEach((t) => {
    const list = tiers[t];
    const colSpan = Math.max(0, (list.length - 1) * rowPitch);
    const startY = topPad + (totalSpan - colSpan) / 2;
    list.forEach((node, idx) => {
      node.x = tierX[t];
      node.y = Math.round(startY + idx * rowPitch);
    });
  });

  return {
    impactedOutputs,
    impactSeverity,
    dagNodes: Array.from(nodeMap.values()),
    dagEdges,
  };
}

/**
 * Parses `WITH cte AS (...)`, `CREATE VIEW ... AS SELECT ...`,
 * `INSERT INTO target(...) SELECT ...`, and `SELECT ... FROM ... JOIN ...`
 * to extract column-level lineage, blast radius for a dropped/altered column,
 * and a positioned 3-tier SVG DAG.
 */
export function parseSqlColumnLineageClient(
  sql: string,
  targetObjectName?: string | null,
  droppedOrAlteredColumn?: string | null,
): ClientColumnLineageResult {
  const cleaned = stripSqlComments(String(sql ?? '')).trim();
  if (!cleaned) {
    return {
      edges: [],
      impactedOutputs: [],
      referencedTables: [],
      warnings: ['SQL 内容为空，请输入包含 SELECT / VIEW / INSERT / WITH CTE 的查询语句。'],
      impactSeverity: 'none',
      dagNodes: [],
      dagEdges: [],
    };
  }

  let workingSql = cleaned;
  let inferredTarget = (targetObjectName ?? '').trim();
  let explicitTargetCols: string[] = [];

  // 1. Detect `CREATE [OR REPLACE] [MATERIALIZED] VIEW <name> [(cols)] AS ...`
  const createViewMatch = workingSql.match(
    /^CREATE\s+(?:OR\s+REPLACE\s+)?(?:TEMP(?:ORARY)?\s+)?(?:MATERIALIZED\s+)?VIEW\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$.]*[`"'\]]?)\s*(?:\(([^)]*)\))?\s+AS\s+([\s\S]+)$/i,
  );
  if (createViewMatch) {
    if (!inferredTarget) {
      inferredTarget = createViewMatch[1].split('.').map(unquoteIdent).join('.');
    }
    if (createViewMatch[2]) {
      explicitTargetCols = splitTopLevelCommas(createViewMatch[2]).map(unquoteIdent).filter(Boolean);
    }
    workingSql = createViewMatch[3].trim();
  }

  // 2. Detect `CREATE TABLE <name> AS ...`
  const createTableAsMatch = !createViewMatch
    ? workingSql.match(
        /^CREATE\s+(?:OR\s+REPLACE\s+)?(?:TEMP(?:ORARY)?\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$.]*[`"'\]]?)\s+AS\s+([\s\S]+)$/i,
      )
    : null;
  if (createTableAsMatch) {
    if (!inferredTarget) {
      inferredTarget = createTableAsMatch[1].split('.').map(unquoteIdent).join('.');
    }
    workingSql = createTableAsMatch[2].trim();
  }

  // 3. Detect `INSERT [OVERWRITE] INTO <target> [(cols)] ...`
  const insertMatch =
    !createViewMatch && !createTableAsMatch
      ? workingSql.match(
          /^INSERT\s+(?:IGNORE\s+|OVERWRITE\s+)?(?:INTO\s+)?(?:TABLE\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$.]*[`"'\]]?)\s*(?:\(([^)]*)\))?\s+([\s\S]+)$/i,
        )
      : null;
  if (insertMatch) {
    if (!inferredTarget) {
      inferredTarget = insertMatch[1].split('.').map(unquoteIdent).join('.');
    }
    if (insertMatch[2]) {
      explicitTargetCols = splitTopLevelCommas(insertMatch[2]).map(unquoteIdent).filter(Boolean);
    }
    workingSql = insertMatch[3].trim();
  }

  const finalTargetName = inferredTarget || 'query_output';

  // 4. Extract WITH CTEs
  const { ctes, remainderSql } = extractLeadingCtes(workingSql);

  // Also check if `INSERT INTO ...` appeared AFTER a leading `WITH ...` block
  let finalQuerySql = remainderSql;
  let postWithTarget = finalTargetName;
  let postWithCols = explicitTargetCols;
  const postInsertMatch = remainderSql.match(
    /^INSERT\s+(?:IGNORE\s+|OVERWRITE\s+)?(?:INTO\s+)?(?:TABLE\s+)?([`"'\[]?[A-Za-z_][A-Za-z0-9_$.]*[`"'\]]?)\s*(?:\(([^)]*)\))?\s+([\s\S]+)$/i,
  );
  if (postInsertMatch) {
    if (!inferredTarget) {
      postWithTarget = postInsertMatch[1].split('.').map(unquoteIdent).join('.');
    }
    if (postInsertMatch[2] && postWithCols.length === 0) {
      postWithCols = splitTopLevelCommas(postInsertMatch[2]).map(unquoteIdent).filter(Boolean);
    }
    finalQuerySql = postInsertMatch[3].trim();
  }

  const ctx: SelectAnalysisContext = {
    cteNames: new Set<string>(),
    referencedTables: new Set<string>(),
    warnings: [],
  };

  const allEdges: ClientColumnLineageEdge[] = [];

  for (const cte of ctes) {
    const cteEdges = parseSelectStatementLineage(
      cte.bodySql,
      cte.name,
      cte.explicitColumns,
      ctx,
    );
    allEdges.push(...cteEdges);
    ctx.cteNames.add(cte.name.toLowerCase());
  }

  // Parse final query (also split top-level UNION / UNION ALL branches)
  const unionParts: string[] = [];
  let cursor = 0;
  while (cursor < finalQuerySql.length) {
    const uIdx = findTopLevelKeyword(finalQuerySql, 'UNION', cursor);
    if (uIdx < 0) {
      unionParts.push(finalQuerySql.slice(cursor).trim());
      break;
    }
    unionParts.push(finalQuerySql.slice(cursor, uIdx).trim());
    const afterUnion = finalQuerySql.slice(uIdx + 5).replace(/^\s*(?:ALL|DISTINCT)\b/i, '');
    cursor = finalQuerySql.length - afterUnion.length;
  }

  for (const branch of unionParts) {
    if (!branch) continue;
    const branchEdges = parseSelectStatementLineage(branch, postWithTarget, postWithCols, ctx);
    allEdges.push(...branchEdges);
  }

  const dagSummary = buildLineageDagFromEdges(allEdges, droppedOrAlteredColumn);

  const warnings = [...ctx.warnings];
  const alterTarget = (droppedOrAlteredColumn ?? '').trim();
  if (alterTarget && dagSummary.impactedOutputs.length > 0) {
    warnings.push(
      `变更列 "${alterTarget}" 存在 ${dagSummary.impactSeverity.toUpperCase()} 级影响半径，将波及 ${dagSummary.impactedOutputs.length} 个下游字段：${dagSummary.impactedOutputs.join('、')}`,
    );
  } else if (allEdges.length === 0) {
    warnings.push('未能解析出明确的字段级映射，请确认 SQL 包含标准 SELECT 投影列表。');
  }

  return {
    edges: allEdges,
    impactedOutputs: dagSummary.impactedOutputs,
    referencedTables: Array.from(ctx.referencedTables),
    warnings,
    impactSeverity: dagSummary.impactSeverity,
    dagNodes: dagSummary.dagNodes,
    dagEdges: dagSummary.dagEdges,
  };
}
