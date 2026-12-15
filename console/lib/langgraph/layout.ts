import * as dagre from '@dagrejs/dagre';
import type { LangGraphTopology } from '@/types/homer';
import { END_ID, findExitNodes, START_ID, type Box } from './exit-nodes';
import { fitView, type FitEdge } from './layout-fit';

// The console's own render cap, independent of the backend's bound. See ADR-0073.
export const MAX_RENDER_NODES = 200;
const MAX_RENDER_EDGES = 300;
const MAX_LABEL_CHARS = 40;

// Label sizes are estimated (no DOM measurement) so layout stays a pure function.
const CHAR_WIDTH = 7.5;
const LABEL_CHAR_WIDTH = 6.5;
const NODE_PAD_X = 16;
const NODE_HEIGHT = 36;
const TERMINAL_HEIGHT = 28;
const EDGE_LABEL_HEIGHT = 16;
const NODESEP = 32;
// Self-loops are drawn here, not by dagre; each further loop on a node reaches
// LOOP_STEP px further, and dagre gets a box widened to fit them.
const LOOP_REACH = 18;
const LOOP_STEP = 8;
const LOOP_SPREAD = 7;
const LOOP_LABEL_PITCH = EDGE_LABEL_HEIGHT + 2;
const LOOP_CLEARANCE = 8;
// A ghost sits this far past its source's drawn box (ADR-0073).
const GHOST_GAP = 12;

export interface LaidOutNode {
  id: string;
  label: string;
  title: string;
  terminal: boolean;
  /** Top-left corner. */
  x: number;
  y: number;
  width: number;
  height: number;
  /** True for the small copy of an exit node drawn beside one source. */
  ghost?: boolean;
  /** The real node id a ghost stands for; absent on real nodes. */
  ghostOf?: string;
}

export interface LaidOutEdge {
  key: string;
  path: string;
  conditional: boolean;
  label: string | null;
  /** Real node ids (not dagre internal ids), for matching against `traversed`. */
  source: string;
  target: string;
  labelX: number;
  labelY: number;
  labelWidth: number;
}

export interface GraphLayout {
  width: number;
  height: number;
  nodes: LaidOutNode[];
  edges: LaidOutEdge[];
}

/** An edge's geometry before the final translation into the viewBox. */
type PendingEdge = FitEdge & EdgeMeta;

export function truncateLabel(text: string): string {
  return text.length > MAX_LABEL_CHARS ? `${text.slice(0, MAX_LABEL_CHARS - 1)}…` : text;
}

function edgeLabelWidth(label: string | null): number {
  return label ? label.length * LABEL_CHAR_WIDTH + 8 : 0;
}

/** Where the segment from `rect`'s center toward `point` leaves the rect (dagre's own intersectRect). */
function clipToRect(rect: Rect, point: { x: number; y: number }): { x: number; y: number } {
  const dx = point.x - rect.x;
  const dy = point.y - rect.y;
  if (dx === 0 && dy === 0) return { x: rect.x, y: rect.y };
  let w = rect.width / 2;
  let h = rect.height / 2;
  if (Math.abs(dy) * w > Math.abs(dx) * h) {
    if (dy < 0) h = -h;
    return { x: rect.x + (h * dx) / dy, y: rect.y + h };
  }
  if (dx < 0) w = -w;
  return { x: rect.x + w, y: rect.y + (w * dy) / dx };
}

function nodeLabel(id: string): { label: string; terminal: boolean } {
  if (id === START_ID) return { label: 'start', terminal: true };
  if (id === END_ID) return { label: 'end', terminal: true };
  return { label: truncateLabel(id), terminal: false };
}

function outerReach(loopCount: number): number {
  return LOOP_REACH + (loopCount - 1) * LOOP_STEP;
}

/**
 * Adds each distinct node to `g` under an index-based internal id, sized for its
 * label, and returns the id maps both ways plus each real id's label.
 */
function addNodes(g: dagre.graphlib.Graph, topologyNodes: LangGraphTopology['nodes']) {
  const internalId = new Map<string, string>(); // real id -> internal id
  const realId = new Map<string, string>(); // internal id -> real id
  const meta = new Map<string, { label: string; terminal: boolean }>(); // keyed by real id
  for (const { id } of topologyNodes) {
    if (meta.has(id)) continue;
    const info = nodeLabel(id);
    meta.set(id, info);
    const iid = `n${internalId.size}`;
    internalId.set(id, iid);
    realId.set(iid, id);
    g.setNode(iid, {
      width: Math.max(info.terminal ? 56 : 72, info.label.length * CHAR_WIDTH + 2 * NODE_PAD_X),
      height: info.terminal ? TERMINAL_HEIGHT : NODE_HEIGHT,
    });
  }
  return { internalId, realId, meta };
}

/**
 * Widens (and heightens) the dagre box of each node with self-loops by what its
 * loops and their labels need beyond NODESEP. Returns the original size of every
 * node it grew.
 */
function reserveLoopSpace(
  g: dagre.graphlib.Graph,
  loopsByNode: Map<string, Array<{ label: string | null }>>,
): Map<string, { width: number; height: number }> {
  const realSize = new Map<string, { width: number; height: number }>();
  for (const [iid, loops] of loopsByNode) {
    const n = g.node(iid);
    const labelWidths = loops.map((l) => edgeLabelWidth(l.label)).filter((w) => w > 0);
    const extent = outerReach(loops.length) + (labelWidths.length ? 2 + Math.max(...labelWidths) : 0);
    const reserve = Math.max(0, extent + LOOP_CLEARANCE - NODESEP);
    const stackHeight = labelWidths.length * LOOP_LABEL_PITCH;
    if (reserve > 0 || stackHeight > n.height) {
      realSize.set(iid, { width: n.width, height: n.height });
      n.width += reserve;
      n.height = Math.max(n.height, stackHeight);
    }
  }
  return realSize;
}

/** The self-loops grouped by the internal id of their node, each group in edge order. */
function groupByNode<T extends { iid: string }>(loops: T[]): Map<string, T[]> {
  const loopsByNode = new Map<string, T[]>();
  for (const loop of loops) {
    const list = loopsByNode.get(loop.iid) ?? [];
    list.push(loop);
    loopsByNode.set(loop.iid, list);
  }
  return loopsByNode;
}

interface EdgeMeta {
  label: string | null;
  conditional: boolean;
  source: string;
  target: string;
}

interface SelfLoop extends EdgeMeta {
  key: string;
  iid: string;
}

interface ExitStub extends EdgeMeta {
  key: string;
  /** Internal id of the source. */
  iid: string;
}

/** A node's drawn rect, as a center point plus size. */
type Rect = { x: number; y: number; width: number; height: number };

function newGraph(): dagre.graphlib.Graph {
  const g = new dagre.graphlib.Graph({ multigraph: true });
  g.setGraph({ rankdir: 'TB', nodesep: NODESEP, ranksep: 44, edgesep: 16, marginx: 8, marginy: 8 });
  g.setDefaultEdgeLabel(() => ({}));
  return g;
}

/**
 * Adds every edge between two known nodes to `g`, keyed by its index, sets the
 * self-loops aside, and returns the edges that become exit stubs. An edge into
 * an exit node is a stub unless it is the exit's own edge to `__end__`.
 */
function addEdges(
  g: dagre.graphlib.Graph,
  topologyEdges: LangGraphTopology['edges'],
  { internalId, exitIds }: { internalId: Map<string, string>; exitIds: Set<string> },
) {
  const edgeMeta = new Map<string, EdgeMeta>();
  const selfLoops: SelfLoop[] = [];
  const exitStubs: ExitStub[] = [];
  topologyEdges.forEach((edge, i) => {
    const sourceIid = internalId.get(edge.source);
    const targetIid = internalId.get(edge.target);
    if (!sourceIid || !targetIid) return;
    const info = edgeInfo(edge, i);
    if (sourceIid === targetIid) {
      selfLoops.push({ ...info, iid: sourceIid });
      return;
    }
    if (exitIds.has(edge.target) && !(exitIds.has(edge.source) && edge.target === END_ID)) {
      exitStubs.push({ ...info, iid: sourceIid });
      return;
    }
    edgeMeta.set(info.key, info);
    g.setEdge(sourceIid, targetIid, edgeLabelAttr(info.label), info.key);
  });
  return { edgeMeta, selfLoops, exitStubs };
}

/** The per-edge facts shared by drawn edges, loops and exit stubs. */
function edgeInfo(edge: LangGraphTopology['edges'][number], i: number) {
  return {
    key: String(i),
    label: edge.label ? truncateLabel(edge.label) : null,
    conditional: !!edge.conditional,
    source: edge.source,
    target: edge.target,
  };
}

function edgeLabelAttr(label: string | null) {
  return label
    ? { label, width: edgeLabelWidth(label), height: EDGE_LABEL_HEIGHT, labelpos: 'c' }
    : {};
}

/** The drawn rect of a laid-out node: its real size at the left of its (maybe widened) dagre box. */
function drawnRect(g: dagre.graphlib.Graph, realSize: Map<string, { width: number; height: number }>) {
  return (iid: string): Rect => {
    const n = g.node(iid);
    const size = realSize.get(iid) ?? { width: n.width, height: n.height };
    return { x: n.x - n.width / 2 + size.width / 2, y: n.y, ...size };
  };
}

function laidOutNodes({
  g,
  rectOf,
  realId,
  meta,
}: {
  g: dagre.graphlib.Graph;
  rectOf: (iid: string) => Rect;
  realId: Map<string, string>;
  meta: Map<string, { label: string; terminal: boolean }>;
}): LaidOutNode[] {
  return g.nodes().map((iid) => {
    const r = rectOf(iid);
    const id = realId.get(iid)!;
    const info = meta.get(id)!;
    return {
      id,
      label: info.label,
      title: id,
      terminal: info.terminal,
      x: r.x - r.width / 2,
      y: r.y - r.height / 2,
      width: r.width,
      height: r.height,
    };
  });
}

function laidOutEdges({
  g,
  rectOf,
  grown,
  edgeMeta,
}: {
  g: dagre.graphlib.Graph;
  rectOf: (iid: string) => Rect;
  grown: Map<string, unknown>;
  edgeMeta: Map<string, EdgeMeta>;
}): PendingEdge[] {
  return g.edges().map((e) => {
    const laid = g.edge(e);
    const info = edgeMeta.get(e.name!)!;
    // dagre clipped the endpoints to the widened box; move them onto the drawn rect.
    const points = [...(laid.points ?? [])];
    if (points.length > 1) {
      if (grown.has(e.v)) points[0] = clipToRect(rectOf(e.v), points[1]);
      if (grown.has(e.w)) points[points.length - 1] = clipToRect(rectOf(e.w), points[points.length - 2]);
    }
    return {
      key: e.name!,
      ...info,
      points,
      labelX: laid.x ?? 0,
      labelY: laid.y ?? 0,
      labelWidth: edgeLabelWidth(info.label),
    };
  });
}

/**
 * The self-loops of one node, nested on its right side with their labels
 * stacked beyond the outermost loop.
 */
function nodeLoopEdges(r: Rect, loops: SelfLoop[]): PendingEdge[] {
  const right = r.x + r.width / 2;
  const labelLeft = right + outerReach(loops.length) + 2;
  const labeledCount = loops.filter((l) => l.label).length;
  let row = 0;
  return loops.map((loop, i) => {
    const reach = LOOP_REACH + i * LOOP_STEP;
    const labelWidth = edgeLabelWidth(loop.label);
    const labelY = loop.label ? r.y + (row++ - (labeledCount - 1) / 2) * LOOP_LABEL_PITCH : r.y;
    return {
      key: loop.key,
      label: loop.label,
      conditional: loop.conditional,
      source: loop.source,
      target: loop.target,
      points: [
        { x: right, y: r.y - LOOP_SPREAD },
        { x: right + reach, y: r.y - 2 * LOOP_SPREAD },
        { x: right + reach, y: r.y + 2 * LOOP_SPREAD },
        { x: right, y: r.y + LOOP_SPREAD },
      ],
      cubic: true,
      labelX: labelLeft + labelWidth / 2,
      labelY,
      labelWidth,
    };
  });
}

function overlaps(a: Box, b: Box): boolean {
  return a.x < b.x + b.width && a.x + a.width > b.x && a.y < b.y + b.height && a.y + a.height > b.y;
}

/** Whether the straight segment from `a` to `b` crosses any of the boxes. */
function crossesBoxes(a: { x: number; y: number }, b: { x: number; y: number }, boxes: Box[]): boolean {
  for (const box of boxes) {
    for (let t = 0.05; t < 1; t += 0.05) {
      const x = a.x + (b.x - a.x) * t;
      const y = a.y + (b.y - a.y) * t;
      if (x > box.x && x < box.x + box.width && y > box.y && y < box.y + box.height) return true;
    }
  }
  return false;
}

/** The first x at the box's y past the box's starting x where it fits clear of `occupied`. */
function clearX(box: Box, occupied: Box[]): number {
  let x = box.x;
  for (let guard = 0; guard < 100 && occupied.some((b) => overlaps({ ...box, x }, b)); guard++) {
    x += box.width + GHOST_GAP;
  }
  return x;
}

/**
 * One ghost per edge into an exit node, placed just past its source, plus the
 * short stub edge: ghost boxes avoid every node and drawn label, and a stub
 * that would cross a box (or whose label does not fit) bridges over the row.
 */
function placeExitGhosts({
  stubs,
  rectOf,
  g,
  occupied,
  stubBlockers,
}: {
  stubs: ExitStub[];
  rectOf: (iid: string) => Rect;
  g: dagre.graphlib.Graph;
  occupied: Box[];
  stubBlockers: Box[];
}): { ghosts: LaidOutNode[]; edges: PendingEdge[] } {
  const ghosts: LaidOutNode[] = [];
  const edges: PendingEdge[] = [];
  for (const stub of stubs) {
    const source = rectOf(stub.iid);
    const info = nodeLabel(stub.target);
    const width = Math.max(info.terminal ? 56 : 72, info.label.length * CHAR_WIDTH + 2 * NODE_PAD_X);
    const height = TERMINAL_HEIGHT;
    const dagreBox = g.node(stub.iid);
    const right = Math.max(source.x + source.width / 2, dagreBox.x + dagreBox.width / 2);
    const y = source.y - height / 2;
    const x = clearX({ x: right + GHOST_GAP, y, width, height }, occupied);
    const box = { x, y, width, height };
    occupied.push(box);
    stubBlockers.push(box);
    ghosts.push({
      id: `ghost:${stub.key}`,
      label: info.label,
      title: stub.target,
      terminal: true,
      x,
      y,
      width,
      height,
      ghost: true,
      ghostOf: stub.target,
    });
    const start = { x: source.x + source.width / 2, y: source.y };
    const end = { x, y: source.y };
    const labelWidth = edgeLabelWidth(stub.label);
    // Bridge over the row unless the straight run is clear and the label fits
    // (unlabeled stubs always fit: their span is at least GHOST_GAP).
    const straight = !crossesBoxes(start, end, stubBlockers) && end.x - start.x >= labelWidth + 4;
    const bridgeY = source.y - (NODE_HEIGHT / 2 + GHOST_GAP);
    edges.push({
      key: stub.key,
      label: stub.label,
      conditional: stub.conditional,
      source: stub.source,
      target: stub.target,
      points: straight
        ? [start, end]
        : [start, { x: start.x + 6, y: bridgeY }, { x: end.x - 6, y: bridgeY }, end],
      labelX: (start.x + end.x) / 2,
      labelY: straight ? source.y : bridgeY,
      labelWidth,
    });
  }
  return { ghosts, edges };
}

/** Positions for every node and edge, or null when the graph is above the render cap. */
export function layoutTopology(topology: LangGraphTopology): GraphLayout | null {
  if (topology.nodes.length > MAX_RENDER_NODES || topology.edges.length > MAX_RENDER_EDGES) {
    return null;
  }
  const g = newGraph();
  // Agent-authored ids can collide with Object.prototype keys, so dagre only
  // ever sees index-based ids (ADR-0047 rule 2, ADR-0073).
  const { internalId, realId, meta } = addNodes(g, topology.nodes);
  const exitIds = findExitNodes(topology);
  const { edgeMeta, selfLoops, exitStubs } = addEdges(g, topology.edges, { internalId, exitIds });
  const loopsByNode = groupByNode(selfLoops);
  // Nodes whose dagre box was grown for loops; the drawn rect keeps the real size.
  const realSize = reserveLoopSpace(g, loopsByNode);

  // A dagre failure falls into the render-cap fallback instead of crashing the page.
  try {
    dagre.layout(g);
  } catch {
    return null;
  }

  const rectOf = drawnRect(g, realSize);
  const nodes = laidOutNodes({ g, rectOf, realId, meta });
  const edges: PendingEdge[] = [
    ...laidOutEdges({ g, rectOf, grown: realSize, edgeMeta }),
    ...[...loopsByNode].flatMap(([iid, loops]) => nodeLoopEdges(rectOf(iid), loops)),
  ];
  // Ghost boxes avoid every real node and drawn label; node and ghost boxes
  // also block a stub's straight run.
  const nodeBoxes: Box[] = nodes.map((n) => ({ x: n.x, y: n.y, width: n.width, height: n.height }));
  const occupied: Box[] = [
    ...nodeBoxes,
    ...edges
      .filter((e) => e.label && e.labelWidth > 0)
      .map((e) => ({
        x: e.labelX - e.labelWidth / 2,
        y: e.labelY - EDGE_LABEL_HEIGHT / 2,
        width: e.labelWidth,
        height: EDGE_LABEL_HEIGHT,
      })),
  ];
  const placed = placeExitGhosts({ stubs: exitStubs, rectOf, g, occupied, stubBlockers: nodeBoxes });
  const allNodes = [...nodes, ...placed.ghosts];
  edges.push(...placed.edges);

  return fitView(allNodes, edges);
}

export { smoothPath } from './layout-fit';
