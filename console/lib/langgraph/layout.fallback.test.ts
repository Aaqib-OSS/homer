import { describe, expect, it, vi } from 'vitest';
import { layoutTopology } from './layout';
import type { LangGraphTopology } from '@/types/homer';

// dagre itself throws: the layout falls back to null (the render-cap fallback) instead of crashing the page.
vi.mock('@dagrejs/dagre', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@dagrejs/dagre')>();
  return {
    ...actual,
    layout: () => {
      throw new Error('dagre failed');
    },
  };
});

describe('layoutTopology when dagre throws', () => {
  it('returns null', () => {
    expect(
      layoutTopology({
        nodes: [{ id: 'a' }, { id: 'b' }],
        edges: [{ source: 'a', target: 'b', label: null, conditional: false }],
      }),
    ).toBeNull();
  });
});

describe('layoutTopology over the render cap', () => {
  const manyExits = (): LangGraphTopology => {
    const sources = Array.from({ length: 40 }, (_, i) => `n${i}`);
    const nodes = [
      ...sources.map((id) => ({ id })),
      ...['park_a', 'park_b', '__end__'].map((id) => ({ id })),
    ];
    const edges = sources.map((source, i) => ({
      source,
      target: i % 2 === 0 ? 'park_a' : 'park_b',
      label: null,
      conditional: true,
    }));
    return { nodes, edges };
  };

  it('returns null and creates no ghosts at 201 nodes', () => {
    const topology = manyExits();
    const padded = {
      nodes: [...topology.nodes, ...Array.from({ length: 158 }, (_, i) => ({ id: `extra${i}` }))],
      edges: topology.edges,
    };
    expect(padded.nodes.length).toBe(201);
    expect(layoutTopology(padded)).toBeNull();
  });

  it('returns null at 301 edges with many exit fan-ins', () => {
    const topology = manyExits();
    const padded = {
      nodes: topology.nodes,
      edges: [
        ...topology.edges,
        ...Array.from({ length: 261 }, (_, i) => ({
          source: `n${i % 40}`,
          target: `n${(i + 1) % 40}`,
          label: null,
          conditional: false,
        })),
      ],
    };
    expect(padded.edges.length).toBe(301);
    expect(layoutTopology(padded)).toBeNull();
  });
});
