import { describe, expect, it } from 'vitest';
import { boundsOf, EXIT_FANIN_MIN, findExitNodes } from './exit-nodes';
import type { LangGraphTopology } from '@/types/homer';

const edge = (source: string, target: string) => ({ source, target, label: null, conditional: false });

const topology = (ids: string[], edges: Array<[string, string]>): LangGraphTopology => ({
  nodes: ids.map((id) => ({ id })),
  edges: edges.map(([source, target]) => edge(source, target)),
});

describe('findExitNodes', () => {
  const exit = 'park';
  const sources = ['a', 'b', 'c', 'd'];
  const fanIn = (extra: Array<[string, string]>, ids = [...sources, exit, '__end__']) =>
    topology(ids, [...sources.map((s) => [s, exit] as [string, string]), ...extra]);

  it('treats a node with fan-in >= EXIT_FANIN_MIN and no non-__end__ out-edge as an exit', () => {
    expect(findExitNodes(fanIn([[exit, '__end__']]))).toEqual(new Set([exit]));
  });

  it('accepts an exit with no outgoing edges at all', () => {
    expect(findExitNodes(fanIn([]))).toEqual(new Set([exit]));
  });

  it('rejects an exit below the fan-in threshold', () => {
    const few = sources.slice(0, EXIT_FANIN_MIN - 1);
    const t = topology(
      [...few, exit, '__end__'],
      [...few.map((s) => [s, exit] as [string, string]), [exit, '__end__']],
    );
    expect(findExitNodes(t).size).toBe(0);
  });

  it('rejects a node that routes anywhere but __end__', () => {
    expect(findExitNodes(fanIn([[exit, 'somewhere']]))).toEqual(new Set());
  });

  it('never treats __start__ as an exit, however high its fan-in', () => {
    const t = fanIn([['__start__', '__end__']], [...sources, '__start__', '__end__']);
    expect(findExitNodes(t).has('__start__')).toBe(false);
  });

  it('tolerates unknown endpoints and duplicate edges', () => {
    const t = topology(
      ['a', exit],
      [
        ['a', exit],
        ['a', exit],
        ['a', exit],
        ['a', exit],
        ['a', 'nowhere'],
        ['nowhere', exit],
      ],
    );
    expect(findExitNodes(t)).toEqual(new Set([exit]));
  });

  it('treats __end__ like any other exit when it has the fan-in', () => {
    const t = topology(
      [...sources, '__end__'],
      sources.map((s) => [s, '__end__']),
    );
    expect(findExitNodes(t)).toEqual(new Set(['__end__']));
  });
});

describe('boundsOf', () => {
  it('returns null for no boxes', () => {
    expect(boundsOf([])).toBeNull();
  });

  it('covers negative coordinates', () => {
    expect(boundsOf([{ x: -10, y: -20, width: 5, height: 5 }, { x: 0, y: 0, width: 10, height: 10 }])).toEqual({
      x: -10,
      y: -20,
      width: 20,
      height: 30,
    });
  });

  it('keeps zero-size boxes as points', () => {
    expect(boundsOf([{ x: 3, y: 4, width: 0, height: 0 }])).toEqual({ x: 3, y: 4, width: 0, height: 0 });
  });
});