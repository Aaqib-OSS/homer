import { describe, expect, it } from 'vitest';
import fc from 'fast-check';
import { MAX_RENDER_NODES, layoutTopology, smoothPath, truncateLabel } from './layout';
import type { LangGraphTopology } from '@/types/homer';
import largeTopology from './__fixtures__/large-topology.json';

const chain: LangGraphTopology = {
  nodes: [{ id: '__start__' }, { id: 'plan' }, { id: 'write' }, { id: '__end__' }],
  edges: [
    { source: '__start__', target: 'plan', label: null, conditional: false },
    { source: 'plan', target: 'write', label: null, conditional: false },
    { source: 'write', target: '__end__', label: 'done', conditional: true },
  ],
};

const fixture = largeTopology as LangGraphTopology;

/** Every number in an SVG path, in order. */
function pathNumbers(path: string): number[] {
  return (path.match(/-?[\d.]+/g) ?? []).map(Number);
}

/** The bounds all drawn geometry of `layout` must fit inside. */
function expectInsideViewBox(layout: NonNullable<ReturnType<typeof layoutTopology>>) {
  const inside = (x: number, y: number) => {
    expect(Number.isFinite(x)).toBe(true);
    expect(Number.isFinite(y)).toBe(true);
    expect(x).toBeGreaterThanOrEqual(-0.01);
    expect(y).toBeGreaterThanOrEqual(-0.01);
    expect(x).toBeLessThanOrEqual(layout.width + 0.01);
    expect(y).toBeLessThanOrEqual(layout.height + 0.01);
  };
  for (const node of layout.nodes) {
    inside(node.x, node.y);
    inside(node.x + node.width, node.y + node.height);
  }
  for (const edge of layout.edges) {
    const nums = pathNumbers(edge.path);
    for (let i = 0; i + 1 < nums.length; i += 2) inside(nums[i], nums[i + 1]);
    if (edge.label) {
      inside(edge.labelX - edge.labelWidth / 2, edge.labelY - 8);
      inside(edge.labelX + edge.labelWidth / 2, edge.labelY + 8);
    }
  }
}

// Segment intersections between the drawn paths, sampled from their points.
function crossings(layout: NonNullable<ReturnType<typeof layoutTopology>>): number {
  const segments = layout.edges.map((e) => {
    const nums = pathNumbers(e.path);
    const points: Array<[number, number]> = [];
    for (let i = 0; i + 1 < nums.length; i += 2) points.push([nums[i], nums[i + 1]]);
    return points;
  });
  const side = (a: number[], b: number[], c: number[]) =>
    Math.sign((b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]));
  let count = 0;
  for (let i = 0; i < segments.length; i++) {
    for (let j = i + 1; j < segments.length; j++) {
      const a = segments[i];
      const b = segments[j];
      for (let p = 0; p + 1 < a.length; p++) {
        for (let q = 0; q + 1 < b.length; q++) {
          if (side(a[p], a[p + 1], b[q]) * side(a[p], a[p + 1], b[q + 1]) < 0 &&
              side(b[q], b[q + 1], a[p]) * side(b[q], b[q + 1], a[p + 1]) < 0) {
            count++;
          }
        }
      }
    }
  }
  return count;
}

/** Rank index per real node, by its centre y; ghost nodes share their source's rank. */
function rankIndex(layout: NonNullable<ReturnType<typeof layoutTopology>>): Map<number, number> {
  const ys = [...new Set(layout.nodes.filter((n) => !n.ghost).map((n) => n.y + n.height / 2))].sort(
    (a, b) => a - b,
  );
  return new Map(ys.map((y, i) => [y, i]));
}

/** How many drawn edges span more than two ranks between their endpoints. */
function drawnLongEdges(layout: NonNullable<ReturnType<typeof layoutTopology>>): number {
  const ranks = rankIndex(layout);
  const rankOf = (y: number) => {
    let best = 0;
    for (const [rankY, rank] of ranks) if (Math.abs(rankY - y) < Math.abs([...ranks][best][0] - y)) best = rank;
    return best;
  };
  let count = 0;
  for (const edge of layout.edges) {
    const nums = pathNumbers(edge.path);
    if (nums.length < 4) continue;
    if (Math.abs(rankOf(nums[1]) - rankOf(nums[nums.length - 1])) > 2) count++;
  }
  return count;
}

describe('layoutTopology', () => {
  it('lays a chain out top to bottom', () => {
    const layout = layoutTopology(chain)!;
    const y = Object.fromEntries(layout.nodes.map((n) => [n.id, n.y]));
    expect(y.plan).toBeGreaterThan(y.__start__);
    expect(y.write).toBeGreaterThan(y.plan);
    expect(y.__end__).toBeGreaterThan(y.write);
    expect(layout.width).toBeGreaterThan(0);
    expect(layout.height).toBeGreaterThan(0);
  });

  it('renames start/end and marks them terminal', () => {
    const nodes = Object.fromEntries(layoutTopology(chain)!.nodes.map((n) => [n.id, n]));
    expect(nodes.__start__).toMatchObject({ label: 'start', terminal: true });
    expect(nodes.__end__).toMatchObject({ label: 'end', terminal: true });
    expect(nodes.plan).toMatchObject({ label: 'plan', terminal: false });
  });

  it('keeps conditional flags and labels on edges', () => {
    const edge = layoutTopology(chain)!.edges.find((e) => e.label === 'done')!;
    expect(edge.conditional).toBe(true);
    expect(edge.path.startsWith('M')).toBe(true);
  });

  it('keeps both of two edges between the same pair, and a self-loop', () => {
    const layout = layoutTopology({
      nodes: [{ id: 'a' }, { id: 'b' }],
      edges: [
        { source: 'a', target: 'b', label: 'x', conditional: true },
        { source: 'a', target: 'b', label: 'y', conditional: true },
        { source: 'b', target: 'b', label: 'again', conditional: true },
      ],
    })!;
    expect(layout.edges.map((e) => e.label).sort()).toEqual(['again', 'x', 'y']);
  });

  it('draws a self-loop attached to the right side of its own node', () => {
    // dagre's own self-edge points land away from the node (a dangling zig-zag).
    const layout = layoutTopology({
      nodes: [{ id: 'a' }, { id: 'b' }],
      edges: [
        { source: 'a', target: 'b', label: null, conditional: false },
        { source: 'b', target: 'b', label: 'again', conditional: true },
      ],
    })!;
    const b = layout.nodes.find((n) => n.id === 'b')!;
    const loop = layout.edges.find((e) => e.label === 'again')!;
    const nums = pathNumbers(loop.path);
    const [startX, startY] = nums.slice(0, 2);
    const [endX, endY] = nums.slice(-2);
    const right = b.x + b.width;
    for (const [x, y] of [
      [startX, startY],
      [endX, endY],
    ]) {
      expect(x).toBeCloseTo(right);
      expect(y).toBeGreaterThan(b.y);
      expect(y).toBeLessThan(b.y + b.height);
    }
    expect(loop.labelX - loop.labelWidth / 2).toBeGreaterThan(right);
    expect(loop.labelY).toBeCloseTo(b.y + b.height / 2);
    expect(layout.width).toBeGreaterThanOrEqual(loop.labelX + loop.labelWidth / 2);
  });

  it('keeps a labeled self-loop clear of its same-rank neighbour', () => {
    // Loops are drawn after dagre, so dagre must reserve the room they take.
    const layout = layoutTopology({
      nodes: [{ id: 'root' }, { id: 'busy' }, { id: 'idle' }],
      edges: [
        { source: 'root', target: 'idle', label: null, conditional: false },
        { source: 'root', target: 'busy', label: null, conditional: false },
        { source: 'busy', target: 'busy', label: 'retry', conditional: true },
      ],
    })!;
    const busy = layout.nodes.find((n) => n.id === 'busy')!;
    const idle = layout.nodes.find((n) => n.id === 'idle')!;
    const loop = layout.edges.find((e) => e.label === 'retry')!;
    expect(idle.y).toBe(busy.y);
    expect(idle.x).toBeGreaterThan(busy.x);
    expect(loop.labelX + loop.labelWidth / 2).toBeLessThan(idle.x);
    // Tight: the reservation buys the label its clearance, not extra spacing.
    expect(idle.x - (loop.labelX + loop.labelWidth / 2)).toBeLessThanOrEqual(8 + 0.5);
    expect(layout.width).toBeGreaterThanOrEqual(idle.x + idle.width);
  });

  it('nests two self-loops on one node and stacks their labels', () => {
    const layout = layoutTopology({
      nodes: [{ id: 'a' }],
      edges: [
        { source: 'a', target: 'a', label: 'retry', conditional: true },
        { source: 'a', target: 'a', label: 'again', conditional: true },
      ],
    })!;
    const a = layout.nodes[0];
    const [first, second] = layout.edges;
    expect(first.path).not.toBe(second.path);
    const top = (e: typeof first) => e.labelY - 8;
    const bottom = (e: typeof first) => e.labelY + 8;
    const disjoint = bottom(first) <= top(second) || bottom(second) <= top(first);
    expect(disjoint).toBe(true);
    expect((first.labelY + second.labelY) / 2).toBeCloseTo(a.y + a.height / 2);
    const loopRight = (e: typeof first) => Math.max(...pathNumbers(e.path).filter((_, i) => i % 2 === 0));
    const outer = Math.max(loopRight(first), loopRight(second));
    for (const e of [first, second]) expect(e.labelX - e.labelWidth / 2).toBeGreaterThan(outer);
  });

  it('ends edges on the real rect of a node that reserves room for a self-loop label', () => {
    // The long label makes the reserved box much wider than the node itself.
    const layout = layoutTopology({
      nodes: [{ id: 'a' }, { id: 'b' }, { id: 'c' }],
      edges: [
        { source: 'a', target: 'b', label: null, conditional: false },
        { source: 'b', target: 'c', label: null, conditional: false },
        { source: 'b', target: 'b', label: 'again and again and again', conditional: true },
      ],
    })!;
    const b = layout.nodes.find((n) => n.id === 'b')!;
    const onRect = ([x, y]: number[]) => {
      const eps = 0.01;
      const inX = x >= b.x - eps && x <= b.x + b.width + eps;
      const inY = y >= b.y - eps && y <= b.y + b.height + eps;
      const onTopOrBottom = Math.abs(y - b.y) < eps || Math.abs(y - (b.y + b.height)) < eps;
      const onSide = Math.abs(x - b.x) < eps || Math.abs(x - (b.x + b.width)) < eps;
      return (inX && onTopOrBottom) || (inY && onSide);
    };
    const nums = (e: { path: string }) => pathNumbers(e.path);
    const into = layout.edges.find((e) => e.source === 'a')!;
    const outOf = layout.edges.find((e) => e.source === 'b' && e.target === 'c')!;
    expect(onRect(nums(into).slice(-2))).toBe(true);
    expect(onRect(nums(outOf).slice(0, 2))).toBe(true);
  });

  it('carries the real source/target ids on an edge and on a self-loop', () => {
    const layout = layoutTopology({
      nodes: [{ id: 'a' }, { id: 'b' }],
      edges: [
        { source: 'a', target: 'b', label: null, conditional: false },
        { source: 'b', target: 'b', label: 'again', conditional: true },
      ],
    })!;
    const edge = layout.edges.find((e) => e.label === null)!;
    expect(edge.source).toBe('a');
    expect(edge.target).toBe('b');
    const loop = layout.edges.find((e) => e.label === 'again')!;
    expect(loop.source).toBe('b');
    expect(loop.target).toBe('b');
  });

  it('carries the real source/target for a node named constructor', () => {
    // Object.prototype's own "constructor" must not leak through as a
    // dagre-facing key; the real id still has to come back out on the edge.
    const layout = layoutTopology({
      nodes: [{ id: 'constructor' }, { id: 'b' }],
      edges: [{ source: 'constructor', target: 'b', label: null, conditional: false }],
    })!;
    expect(layout.edges[0].source).toBe('constructor');
    expect(layout.edges[0].target).toBe('b');
  });

  it('drops edges to unknown nodes and duplicate node ids', () => {
    const layout = layoutTopology({
      nodes: [{ id: 'a' }, { id: 'a' }],
      edges: [{ source: 'a', target: 'ghost', label: null, conditional: false }],
    })!;
    expect(layout.nodes).toHaveLength(1);
    expect(layout.edges).toHaveLength(0);
  });

  it('returns null above the render cap', () => {
    const nodes = Array.from({ length: MAX_RENDER_NODES + 1 }, (_, i) => ({ id: `n${i}` }));
    expect(layoutTopology({ nodes, edges: [] })).toBeNull();
  });

  it('caps edges at 300: null at 301, laid out at exactly 300', () => {
    // Dagre's cost grows steeply with edges; the cap keeps the main thread responsive.
    const nodes = Array.from({ length: 103 }, (_, i) => ({ id: `n${i}` }));
    const edgesOf = (count: number) =>
      Array.from({ length: count }, (_, j) => ({
        source: `n${j % 100}`,
        target: `n${(j % 100) + 1 + Math.floor(j / 100)}`,
        label: null,
        conditional: false,
      }));
    expect(layoutTopology({ nodes, edges: edgesOf(301) })).toBeNull();
    expect(layoutTopology({ nodes, edges: edgesOf(300) })).not.toBeNull();
  });

  it('lays out nodes named after Object.prototype members without crashing', () => {
    // Agent-authored ids must never become dagre keys (ADR-0047 rule 2, ADR-0073).
    const ids = ['constructor', 'toString', '__proto__', 'hasOwnProperty'];
    const layout = layoutTopology({
      nodes: ids.map((id) => ({ id })),
      edges: [
        { source: 'constructor', target: 'toString', label: null, conditional: false },
        { source: 'toString', target: '__proto__', label: null, conditional: false },
        { source: '__proto__', target: 'hasOwnProperty', label: null, conditional: false },
      ],
    });
    expect(layout).not.toBeNull();
    expect(layout!.nodes.map((n) => n.id).sort()).toEqual([...ids].sort());
    expect(layout!.edges).toHaveLength(3);
  });

  it('truncates long labels but keeps the full name as title', () => {
    const id = 'x'.repeat(80);
    const node = layoutTopology({ nodes: [{ id }], edges: [] })!.nodes[0];
    expect(node.label.length).toBeLessThanOrEqual(40);
    expect(node.label.endsWith('…')).toBe(true);
    expect(node.title).toBe(id);
  });

  it('fits every node, edge point, label and loop inside the viewBox', () => {
    for (const topology of [chain, fixture]) {
      const layout = layoutTopology(topology)!;
      expect(layout).not.toBeNull();
      expectInsideViewBox(layout);
    }
  });

  it('draws exit nodes with fan-in >= 4 as ghosts next to each source', () => {
    const layout = layoutTopology(fixture)!;
    const ghosts = layout.nodes.filter((n) => n.ghost);
    expect(ghosts.length).toBe(30);
    for (const ghost of ghosts) {
      const source = layout.nodes.find((n) => !n.ghost && n.id === layout.edges.find((e) => e.key === ghost.id.slice(6))?.source);
      expect(ghost.ghostOf).toBeTruthy();
      expect(ghost.title).toBe(ghost.ghostOf);
      expect(ghost.label).toBe(
        ghost.ghostOf === '__end__' ? 'end' : truncateLabel(ghost.ghostOf!),
      );
      const edge = layout.edges.find((e) => e.key === ghost.id.slice(6))!;
      expect(edge.target).toBe(ghost.ghostOf);
      expect(ghost.x).toBeGreaterThan(source!.x);
      // Beside its source: centered on the source's row.
      expect(ghost.y + ghost.height / 2).toBeCloseTo(source!.y + source!.height / 2, 6);
    }
  });

  it('places no ghost over a node or a drawn label, and no stub through a node or ghost', () => {
    const layout = layoutTopology(fixture)!;
    const real = layout.nodes.filter((n) => !n.ghost);
    const collide = (a: { x: number; y: number; width: number; height: number }, b: typeof a) =>
      a.x < b.x + b.width && a.x + a.width > b.x && a.y < b.y + b.height && a.y + a.height > b.y;
    const labelBoxes = layout.edges
      .filter((e) => e.label)
      .map((e) => ({ x: e.labelX - e.labelWidth / 2, y: e.labelY - 8, width: e.labelWidth, height: 16 }));
    for (const ghost of layout.nodes.filter((n) => n.ghost)) {
      for (const node of real) expect(collide(ghost, node)).toBe(false);
      for (const label of labelBoxes) expect(collide(ghost, label)).toBe(false);
      // The stub (bridging over the row when its straight run would cross a
      // box) must stay clear of every other node's and ghost's box.
      const stub = layout.edges.find((e) => e.key === ghost.id.slice(6))!;
      const pts = pathNumbers(stub.path);
      for (const box of layout.nodes) {
        if (box.id === stub.source || box.id === ghost.id) continue;
        for (let p = 0; p + 3 < pts.length; p += 2) {
          for (let t = 0; t <= 1; t += 0.05) {
            const x = pts[p] + (pts[p + 2] - pts[p]) * t;
            const y = pts[p + 1] + (pts[p + 3] - pts[p + 1]) * t;
            expect(x > box.x && x < box.x + box.width && y > box.y && y < box.y + box.height).toBe(false);
          }
        }
      }
    }
  });

  it('draws an exit node below the fan-in threshold once', () => {
    const t: LangGraphTopology = {
      nodes: [{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'park' }, { id: '__end__' }],
      edges: [
        { source: 'a', target: 'park', label: null, conditional: true },
        { source: 'b', target: 'park', label: null, conditional: true },
        { source: 'c', target: 'park', label: null, conditional: true },
        { source: 'park', target: '__end__', label: null, conditional: false },
      ],
    };
    const layout = layoutTopology(t)!;
    expect(layout.nodes.filter((n) => n.id === 'park')).toHaveLength(1);
    expect(layout.nodes.filter((n) => n.ghost)).toHaveLength(0);
    expect(layout.edges).toHaveLength(4);
  });

  it('never draws __start__ as a ghost', () => {
    const t: LangGraphTopology = {
      nodes: [{ id: '__start__' }, { id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'd' }],
      edges: ['a', 'b', 'c', 'd'].map((source) => ({
        source,
        target: '__start__',
        label: null,
        conditional: true,
      })),
    };
    const layout = layoutTopology(t)!;
    expect(layout.nodes.filter((n) => n.ghost)).toHaveLength(0);
    expect(layout.nodes.filter((n) => n.id === '__start__')).toHaveLength(1);
  });

  it('gives a ghost the real target id so traversed matching still works', () => {
    const layout = layoutTopology(fixture)!;
    const ghost = layout.nodes.find((n) => n.ghost)!;
    const edge = layout.edges.find((e) => e.key === ghost.id.slice(6))!;
    expect(edge.target).toBe(ghost.ghostOf);
    expect(edge.source).not.toBe(ghost.ghostOf);
  });

  it('drops the fixture edges spanning more than two ranks by at least 26', () => {
    // The pre-ghost fixture lays out 40 such edges; ghosts must leave no more
    // than 14 of them.
    const layout = layoutTopology(fixture)!;
    expect(drawnLongEdges(layout)).toBeLessThanOrEqual(14);
  });

  it('records edge crossings for the acyclicer decision', () => {
    // 109 is the fixture's count with dagre's default acyclicer, as recorded in
    // the ADR-0073 amendment; a regression in the layout shows up against it.
    expect(crossings(layoutTopology(fixture)!)).toBe(109);
  });

  it('never throws and keeps geometry finite inside the viewBox for arbitrary topologies', () => {
    const id = fc.string({ minLength: 1, maxLength: 12 });
    const edgeArb = fc.record({
      source: id,
      target: id,
      label: fc.option(fc.string({ maxLength: 20 }), { nil: null }),
      conditional: fc.boolean(),
    });
    const topologyArb = fc
      .record({
        nodes: fc.array(fc.record({ id }), { maxLength: 30 }),
        edges: fc.array(edgeArb, { maxLength: 60 }),
      })
      .map((t) => ({
        nodes: [{ id: '__start__' }, ...t.nodes, { id: '__end__' }],
        edges: t.edges,
      }));

    fc.assert(
      fc.property(topologyArb, (topology) => {
        const layout = layoutTopology(topology);
        expect(layout).not.toBeNull();
        expectInsideViewBox(layout!);
      }),
      { numRuns: 200 },
    );
  });
});

describe('smoothPath / truncateLabel', () => {
  it('draws a straight segment for two points and curves through the middle ones', () => {
    expect(smoothPath([{ x: 0, y: 0 }, { x: 0, y: 10 }])).toBe('M0,0 L0,10');
    expect(smoothPath([{ x: 0, y: 0 }, { x: 10, y: 10 }, { x: 20, y: 0 }])).toBe('M0,0 Q10,10 15,5 L20,0');
  });
  it('leaves short labels alone', () => {
    expect(truncateLabel('plan')).toBe('plan');
  });
});