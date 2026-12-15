import { boundsOf, type Box } from './exit-nodes';

const MAX_CANVAS = 100_000;
const EDGE_LABEL_HEIGHT = 16;

export interface Point {
  x: number;
  y: number;
}

/** The geometry an edge needs for the fit, before it becomes an SVG path. */
export interface FitEdge {
  key: string;
  points: Point[];
  /** Points are M + two control points + end of a cubic, not a smooth polyline. */
  cubic?: boolean;
  label: string | null;
  labelX: number;
  labelY: number;
  labelWidth: number;
}

export interface FitNode {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface FitResult<N, E> {
  width: number;
  height: number;
  nodes: N[];
  edges: Array<E & { path: string }>;
}

function safeCoord(n: number): number {
  return Number.isFinite(n) ? Math.max(-MAX_CANVAS, Math.min(MAX_CANVAS, n)) : 0;
}

/** Polyline through points, rounded at each interior bend. */
export function smoothPath(points: Point[]): string {
  if (points.length === 0) return '';
  let d = `M${points[0].x},${points[0].y}`;
  for (let i = 1; i < points.length - 1; i++) {
    const p = points[i];
    const next = points[i + 1];
    d += ` Q${p.x},${p.y} ${(p.x + next.x) / 2},${(p.y + next.y) / 2}`;
  }
  if (points.length > 1) {
    const last = points[points.length - 1];
    d += ` L${last.x},${last.y}`;
  }
  return d;
}

function pathOf(edge: FitEdge, dx: number, dy: number): string {
  const points = edge.points.map((p) => ({ x: safeCoord(p.x) + dx, y: safeCoord(p.y) + dy }));
  if (!edge.cubic || points.length < 4) return smoothPath(points);
  return (
    `M${points[0].x},${points[0].y} C${points[1].x},${points[1].y} ` +
    `${points[2].x},${points[2].y} ${points[3].x},${points[3].y}`
  );
}

function edgeBoxes(edges: FitEdge[]): Box[] {
  const boxes: Box[] = [];
  for (const edge of edges) {
    const points = edge.points.map((p) => ({
      x: safeCoord(p.x),
      y: safeCoord(p.y),
      width: 0,
      height: 0,
    }));
    const bounds = boundsOf(points);
    if (bounds) boxes.push(bounds);
    if (edge.label && edge.labelWidth > 0) {
      boxes.push({
        x: safeCoord(edge.labelX - edge.labelWidth / 2),
        y: safeCoord(edge.labelY - EDGE_LABEL_HEIGHT / 2),
        width: edge.labelWidth,
        height: EDGE_LABEL_HEIGHT,
      });
    }
  }
  return boxes;
}

/**
 * Translates nodes and edges by `-min` so every drawn piece lies inside a
 * canvas sized to the union of node boxes, edge points and labels. Empty
 * input yields an empty canvas.
 */
export function fitView<N extends FitNode, E extends FitEdge>(nodes: N[], edges: E[]): FitResult<N, E> {
  const bounds = boundsOf([
    ...nodes.map((n) => ({ x: safeCoord(n.x), y: safeCoord(n.y), width: n.width, height: n.height })),
    ...edgeBoxes(edges),
  ]);
  if (!bounds) return { width: 0, height: 0, nodes: [], edges: [] };
  const dx = -bounds.x;
  const dy = -bounds.y;
  return {
    width: Math.min(MAX_CANVAS, bounds.width),
    height: Math.min(MAX_CANVAS, bounds.height),
    nodes: nodes.map((n) => ({ ...n, x: safeCoord(n.x) + dx, y: safeCoord(n.y) + dy })),
    edges: edges.map((edge) => ({
      ...edge,
      path: pathOf(edge, dx, dy),
      labelX: safeCoord(edge.labelX) + dx,
      labelY: safeCoord(edge.labelY) + dy,
    })),
  };
}