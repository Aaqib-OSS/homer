import type { LangGraphTopology } from '@/types/homer';

/** Fan-in at which an exit node is drawn as a ghost beside each source (ADR-0073). */
export const EXIT_FANIN_MIN = 4;

export const START_ID = '__start__';
export const END_ID = '__end__';

/** A rectangle in layout space: top-left corner plus size. */
export interface Box {
  x: number;
  y: number;
  width: number;
  height: number;
}

/**
 * Ids of exit nodes: not `__start__`, every outgoing edge goes to `__end__` (or
 * there is none), and at least `EXIT_FANIN_MIN` edges come in. Unknown
 * endpoints count as ordinary edges, so a dangling edge never looks terminal.
 */
export function findExitNodes(topology: LangGraphTopology): Set<string> {
  const { inDegree, outTargets } = edgeIndex(topology.edges);
  const exits = new Set<string>();
  for (const { id } of topology.nodes) {
    if (isExit(id, inDegree, outTargets)) exits.add(id);
  }
  return exits;
}

/** Incoming counts and distinct outgoing targets per id. */
function edgeIndex(edges: LangGraphTopology['edges']) {
  const inDegree = new Map<string, number>();
  const outTargets = new Map<string, Set<string>>();
  for (const { source, target } of edges) {
    inDegree.set(target, (inDegree.get(target) ?? 0) + 1);
    const targets = outTargets.get(source) ?? new Set<string>();
    targets.add(target);
    outTargets.set(source, targets);
  }
  return { inDegree, outTargets };
}

function isExit(id: string, inDegree: Map<string, number>, outTargets: Map<string, Set<string>>): boolean {
  if (id === START_ID || (inDegree.get(id) ?? 0) < EXIT_FANIN_MIN) return false;
  const targets = outTargets.get(id);
  return !targets || (targets.size === 1 && targets.has(END_ID));
}

/** The box covering all `boxes`; null when there is nothing to bound. */
export function boundsOf(boxes: Box[]): Box | null {
  if (boxes.length === 0) return null;
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const b of boxes) {
    minX = Math.min(minX, b.x);
    minY = Math.min(minY, b.y);
    maxX = Math.max(maxX, b.x + b.width);
    maxY = Math.max(maxY, b.y + b.height);
  }
  return { x: minX, y: minY, width: maxX - minX, height: maxY - minY };
}