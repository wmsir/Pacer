// Pure TypeScript Git Commit DAG SVG layout builder and Side-by-Side Unified Diff parser.
// Zero relative runtime imports so Node native test runner imports directly.

export interface GitDagCommitInput {
  hash: string;
  shortHash: string;
  parents: string[];
  author: string;
  date: string;
  subject: string;
  refs: string[];
}

export interface GitDagPositionedNode {
  commit: GitDagCommitInput;
  row: number;
  lane: number;
  x: number;
  y: number;
  color: string;
}

export interface GitDagEdge {
  fromHash: string;
  toHash: string;
  pathD: string;
  color: string;
  isMergeEdge: boolean;
}

export interface GitDagLayout {
  nodes: GitDagPositionedNode[];
  edges: GitDagEdge[];
  laneCount: number;
  width: number;
  height: number;
  rowHeight: number;
}

export interface SideBySideDiffRow {
  kind: 'hunk' | 'ctx' | 'add' | 'del' | 'mod';
  leftLineNo: number | null;
  leftText: string;
  rightLineNo: number | null;
  rightText: string;
}

const LANE_COLORS = [
  '#3574f0',
  '#10b981',
  '#f59e0b',
  '#8b5cf6',
  '#ec4899',
  '#06b6d4',
  '#ef4444',
  '#84cc16',
];

/**
 * Assigns topological lanes and SVG coordinates/curves for a Git commit log DAG.
 */
export function buildGitCommitDagLayout(
  commits: GitDagCommitInput[],
  rowHeight = 32,
  laneSpacing = 18,
  padX = 14,
): GitDagLayout {
  const activeLanes: Array<string | null> = [];
  const laneByHash = new Map<string, number>();
  const rowByHash = new Map<string, number>();
  const nodes: GitDagPositionedNode[] = [];
  let maxLane = 0;

  commits.forEach((commit, row) => {
    rowByHash.set(commit.hash, row);
    let lane = activeLanes.findIndex((h) => h === commit.hash);
    if (lane === -1) {
      lane = activeLanes.findIndex((h) => h === null);
      if (lane === -1) {
        lane = activeLanes.length;
        activeLanes.push(commit.hash);
      } else {
        activeLanes[lane] = commit.hash;
      }
    }
    laneByHash.set(commit.hash, lane);
    if (lane > maxLane) maxLane = lane;

    // Clear duplicate expectations of this commit on other lanes
    for (let i = 0; i < activeLanes.length; i += 1) {
      if (i !== lane && activeLanes[i] === commit.hash) {
        activeLanes[i] = null;
      }
    }

    // Reserve lanes for parents
    const parents = commit.parents ?? [];
    if (parents.length === 0) {
      activeLanes[lane] = null;
    } else {
      activeLanes[lane] = parents[0];
      for (let pIdx = 1; pIdx < parents.length; pIdx += 1) {
        const pHash = parents[pIdx];
        if (!activeLanes.includes(pHash)) {
          const emptySlot = activeLanes.findIndex((h) => h === null);
          if (emptySlot !== -1) {
            activeLanes[emptySlot] = pHash;
            if (emptySlot > maxLane) maxLane = emptySlot;
          } else {
            activeLanes.push(pHash);
            if (activeLanes.length - 1 > maxLane) maxLane = activeLanes.length - 1;
          }
        }
      }
    }

    nodes.push({
      commit,
      row,
      lane,
      x: padX + lane * laneSpacing,
      y: Math.round(rowHeight / 2) + row * rowHeight,
      color: LANE_COLORS[lane % LANE_COLORS.length],
    });
  });

  const nodeByHash = new Map(nodes.map((n) => [n.commit.hash, n]));
  const edges: GitDagEdge[] = [];

  for (const node of nodes) {
    const parents = node.commit.parents ?? [];
    parents.forEach((pHash, idx) => {
      const target = nodeByHash.get(pHash);
      if (!target) return;
      const isMergeEdge = idx > 0;
      const color = isMergeEdge ? target.color : node.color;
      let pathD: string;
      if (node.x === target.x) {
        pathD = `M ${node.x} ${node.y} L ${target.x} ${target.y}`;
      } else {
        const midY = (node.y + target.y) / 2;
        pathD = `M ${node.x} ${node.y} C ${node.x} ${midY.toFixed(1)}, ${target.x} ${midY.toFixed(1)}, ${target.x} ${target.y}`;
      }
      edges.push({
        fromHash: node.commit.hash,
        toHash: target.commit.hash,
        pathD,
        color,
        isMergeEdge,
      });
    });
  }

  const laneCount = Math.max(1, maxLane + 1);
  return {
    nodes,
    edges,
    laneCount,
    width: padX * 2 + Math.max(0, laneCount - 1) * laneSpacing + 8,
    height: Math.max(rowHeight, commits.length * rowHeight),
    rowHeight,
  };
}

/**
 * Parses a standard Git unified diff into aligned side-by-side rows.
 */
export function parseUnifiedDiffSideBySide(diffText: string): SideBySideDiffRow[] {
  const lines = String(diffText ?? '').replace(/\r\n/g, '\n').split('\n');
  const rows: SideBySideDiffRow[] = [];
  let leftLine = 0;
  let rightLine = 0;
  let pendingDels: Array<{ no: number; text: string }> = [];
  let pendingAdds: Array<{ no: number; text: string }> = [];

  const flushChanges = () => {
    const count = Math.max(pendingDels.length, pendingAdds.length);
    for (let i = 0; i < count; i += 1) {
      const d = pendingDels[i];
      const a = pendingAdds[i];
      if (d && a) {
        rows.push({
          kind: 'mod',
          leftLineNo: d.no,
          leftText: d.text,
          rightLineNo: a.no,
          rightText: a.text,
        });
      } else if (d) {
        rows.push({
          kind: 'del',
          leftLineNo: d.no,
          leftText: d.text,
          rightLineNo: null,
          rightText: '',
        });
      } else if (a) {
        rows.push({
          kind: 'add',
          leftLineNo: null,
          leftText: '',
          rightLineNo: a.no,
          rightText: a.text,
        });
      }
    }
    pendingDels = [];
    pendingAdds = [];
  };

  for (const line of lines) {
    if (
      line.startsWith('diff --git ') ||
      line.startsWith('index ') ||
      line.startsWith('--- ') ||
      line.startsWith('+++ ')
    ) {
      flushChanges();
      rows.push({
        kind: 'hunk',
        leftLineNo: null,
        leftText: line,
        rightLineNo: null,
        rightText: line,
      });
      continue;
    }

    const hunk = line.match(/^@@\s+-(\d+)(?:,\d+)?\s+\+(\d+)(?:,\d+)?\s+@@(.*)$/);
    if (hunk) {
      flushChanges();
      leftLine = Number(hunk[1]);
      rightLine = Number(hunk[2]);
      rows.push({
        kind: 'hunk',
        leftLineNo: null,
        leftText: line,
        rightLineNo: null,
        rightText: line,
      });
      continue;
    }

    if (line.startsWith('-')) {
      pendingDels.push({ no: leftLine++, text: line.slice(1) });
      continue;
    }
    if (line.startsWith('+')) {
      pendingAdds.push({ no: rightLine++, text: line.slice(1) });
      continue;
    }
    if (line.startsWith(' ')) {
      flushChanges();
      const content = line.slice(1);
      rows.push({
        kind: 'ctx',
        leftLineNo: leftLine++,
        leftText: content,
        rightLineNo: rightLine++,
        rightText: content,
      });
    }
  }
  flushChanges();
  return rows;
}
