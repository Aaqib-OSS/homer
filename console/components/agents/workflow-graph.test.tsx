import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import { WorkflowGraph } from './workflow-graph';
import type { LangGraphTopology } from '@/types/homer';
import largeTopology from '@/lib/langgraph/__fixtures__/large-topology.json';

const topology: LangGraphTopology = {
  nodes: [{ id: '__start__' }, { id: 'plan' }, { id: 'review' }, { id: '__end__' }],
  edges: [
    { source: '__start__', target: 'plan', label: null, conditional: false },
    { source: 'plan', target: 'review', label: null, conditional: false },
    { source: 'review', target: '__end__', label: 'ok', conditional: true },
  ],
};

// A node's <title> duplicates its <text> label, so find the group by iterating
// data-node-id rather than via CSS.escape, which jsdom may lack.
const nodeGroup = (container: HTMLElement, id: string): SVGGElement => {
  const groups = container.querySelectorAll('[data-node-id]');
  for (const g of Array.from(groups)) {
    if (g.getAttribute('data-node-id') === id) return g as SVGGElement;
  }
  throw new Error(`no node group for ${id}`);
};

describe('WorkflowGraph', () => {
  it('draws every node and edge label as text', () => {
    render(<WorkflowGraph topology={topology} />);
    for (const text of ['start', 'plan', 'review', 'end', 'ok']) {
      expect(screen.getAllByText(text).length).toBeGreaterThanOrEqual(1);
    }
  });

  it('renders hostile labels as text, never as markup', () => {
    const evil = '<img src=x onerror=alert(1)>';
    const { container } = render(
      <WorkflowGraph
        topology={{ nodes: [{ id: evil }, { id: '</svg><script>x</script>' }], edges: [{ source: evil, target: evil, label: '<b>x</b>', conditional: true }] }}
      />,
    );
    expect(container.querySelector('img, script, b')).toBeNull();
    expect(screen.getAllByText(evil).length).toBeGreaterThanOrEqual(1);
  });

  it('applies the caller’s node classes to plain nodes only', () => {
    const { container } = render(
      <WorkflowGraph topology={topology} nodeClassName={(id) => (id === 'plan' ? 'fill-green-500/15' : undefined)} />,
    );
    expect(nodeGroup(container, 'plan').querySelector('rect')!.getAttribute('class')).toContain('fill-green-500/15');
    expect(nodeGroup(container, 'review').querySelector('rect')!.getAttribute('class')).toContain('fill-card');
  });

  it('dashes conditional edges', () => {
    const { container } = render(<WorkflowGraph topology={topology} />);
    const dashed = container.querySelectorAll('path[data-conditional="true"]');
    expect(dashed).toHaveLength(1);
  });

  it('explains solid vs dashed edges in a legend', () => {
    render(<WorkflowGraph topology={topology} />);
    const legend = screen.getByLabelText('edge legend');
    expect(legend.textContent).toContain('fixed edge');
    expect(legend.textContent).toContain('conditional edge');
  });

  it('shows no edge legend when the graph cannot be drawn', () => {
    const nodes = Array.from({ length: 201 }, (_, i) => ({ id: `n${i}` }));
    render(<WorkflowGraph topology={{ nodes, edges: [] }} />);
    expect(screen.queryByLabelText('edge legend')).toBeNull();
  });

  it('marks a taken edge with data-traversed and leaves the rest untouched', () => {
    const { container } = render(
      <WorkflowGraph topology={topology} traversed={[{ source: 'plan', target: 'review' }]} />,
    );
    expect(container.querySelectorAll('path[data-traversed="true"]')).toHaveLength(1);
    expect(container.querySelectorAll('path:not([data-traversed])').length).toBeGreaterThan(0);
  });

  it('marks a taken self-loop', () => {
    const selfLoop: LangGraphTopology = {
      nodes: [{ id: 'a' }, { id: 'b' }],
      edges: [
        { source: 'a', target: 'b', label: null, conditional: false },
        { source: 'b', target: 'b', label: 'again', conditional: true },
      ],
    };
    const { container } = render(<WorkflowGraph topology={selfLoop} traversed={[{ source: 'b', target: 'b' }]} />);
    expect(container.querySelectorAll('path[data-traversed="true"]')).toHaveLength(1);
  });

  it('ignores a traversed pair that matches no drawn edge, without throwing', () => {
    const { container } = render(
      <WorkflowGraph topology={topology} traversed={[{ source: 'plan', target: '__end__' }]} />,
    );
    expect(container.querySelectorAll('path[data-traversed="true"]')).toHaveLength(0);
  });

  it('shows the taken-path legend entry only when traversed is a non-null array', () => {
    const { rerender } = render(<WorkflowGraph topology={topology} />);
    expect(screen.queryByText('taken path')).not.toBeInTheDocument();

    rerender(<WorkflowGraph topology={topology} traversed={null} />);
    expect(screen.queryByText('taken path')).not.toBeInTheDocument();

    rerender(<WorkflowGraph topology={topology} traversed={[]} />);
    expect(screen.getByText('taken path')).toBeInTheDocument();
  });

  it('pins one dot per sub-command inside its node', () => {
    const { container } = render(<WorkflowGraph topology={topology} dotsByNode={{ review: ['ok', 'failed', 'running'] }} />);
    expect(nodeGroup(container, 'review').querySelectorAll('circle[data-lg-dot]')).toHaveLength(3);
    expect(nodeGroup(container, 'review').querySelector('animate')).not.toBeNull();
  });

  it('survives nodes named after Object.prototype members with an empty dotsByNode', () => {
    // A plain-object lookup inherits Object.prototype members like constructor,
    // handing dotRow a non-array and throwing (ADR-0047 rule 2).
    const ids = ['constructor', 'toString', '__proto__', 'hasOwnProperty'];
    render(
      <WorkflowGraph
        topology={{
          nodes: ids.map((id) => ({ id })),
          edges: [{ source: 'constructor', target: 'toString', label: null, conditional: false }],
        }}
        dotsByNode={{}}
      />,
    );
    for (const id of ids) {
      expect(screen.getAllByText(id).length).toBeGreaterThanOrEqual(1);
    }
  });

  it('shows the fallback when the graph cannot be drawn', () => {
    const nodes = Array.from({ length: 201 }, (_, i) => ({ id: `n${i}` }));
    render(<WorkflowGraph topology={{ nodes, edges: [] }} fallback={<p>list instead</p>} />);
    expect(screen.getByText('list instead')).toBeInTheDocument();
  });

  it('says why when there is no fallback', () => {
    const nodes = Array.from({ length: 201 }, (_, i) => ({ id: `n${i}` }));
    render(<WorkflowGraph topology={{ nodes, edges: [] }} />);
    expect(screen.getByText('Graph could not be drawn (201 nodes, 0 edges).')).toBeInTheDocument();
  });
});

describe('WorkflowGraph nodeDetails popover', () => {
  const nodeDetails = (id: string) => (id === 'plan' ? <p>plan details</p> : null);

  it('renders no trigger buttons without nodeDetails', () => {
    render(<WorkflowGraph topology={topology} />);
    expect(screen.queryByRole('button', { name: /Show runs for/ })).not.toBeInTheDocument();
  });

  it('only adds a trigger button for nodes with non-null nodeDetails, never start/end', () => {
    render(<WorkflowGraph topology={topology} nodeDetails={nodeDetails} />);
    expect(screen.getByRole('button', { name: 'Show runs for plan' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Show runs for review/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Show runs for __start__/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Show runs for __end__/ })).not.toBeInTheDocument();
  });

  it('opens the popover on click and closes on Escape', async () => {
    const user = userEvent.setup();
    render(<WorkflowGraph topology={topology} nodeDetails={nodeDetails} />);
    expect(screen.queryByText('plan details')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Show runs for plan' }));
    expect(screen.getByText('plan details')).toBeInTheDocument();

    await user.keyboard('{Escape}');
    expect(screen.queryByText('plan details')).not.toBeInTheDocument();
  });

  it('opens on Enter when the trigger is focused', async () => {
    const user = userEvent.setup();
    render(<WorkflowGraph topology={topology} nodeDetails={nodeDetails} />);

    const trigger = screen.getByRole('button', { name: 'Show runs for plan' });
    for (let i = 0; i < 12 && document.activeElement !== trigger; i++) await user.tab();
    expect(trigger).toHaveFocus();

    await user.keyboard('{Enter}');
    expect(screen.getByText('plan details')).toBeInTheDocument();
  });

  it('closes the first popover when a second node opens', async () => {
    const user = userEvent.setup();
    const details = (id: string) => (id === 'plan' || id === 'review' ? <p>{id} details</p> : null);
    render(<WorkflowGraph topology={topology} nodeDetails={details} />);

    await user.click(screen.getByRole('button', { name: 'Show runs for plan' }));
    expect(screen.getByText('plan details')).toBeInTheDocument();

    // Real click sequence on both triggers: the first popover's deferred
    // outside-dismiss must not clobber the second one's just-opened state.
    await user.click(screen.getByRole('button', { name: 'Show runs for review' }));
    expect(screen.getByText('review details')).toBeInTheDocument();
    expect(screen.queryByText('plan details')).not.toBeInTheDocument();

    // Flush the first popover's setTimeout(0) onCloseAutoFocus so a late, unguarded
    // dismiss of the second popover shows up here, not in a later test.
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(screen.getByText('review details')).toBeInTheDocument();
    expect(screen.queryByText('plan details')).not.toBeInTheDocument();
  });

  it('returns focus to the trigger after Escape closes its (solo) popover', async () => {
    const user = userEvent.setup();
    render(<WorkflowGraph topology={topology} nodeDetails={nodeDetails} />);
    const trigger = screen.getByRole('button', { name: 'Show runs for plan' });

    await user.click(trigger);
    expect(screen.getByText('plan details')).toBeInTheDocument();

    await user.keyboard('{Escape}');
    expect(screen.queryByText('plan details')).not.toBeInTheDocument();
    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it('labels the open popover with the node it belongs to', async () => {
    const user = userEvent.setup();
    render(<WorkflowGraph topology={topology} nodeDetails={nodeDetails} />);

    await user.click(screen.getByRole('button', { name: 'Show runs for plan' }));
    expect(screen.getByRole('dialog', { name: 'Runs for plan' })).toBeInTheDocument();
  });
});


describe('WorkflowGraph focus mode', () => {
  const large = largeTopology as LangGraphTopology;
  const taken = [{ source: 'n2', target: 'park_a' }];

  // A linear graph with exactly `count` drawn edges: no exits, no self-loops.
  const chainOfEdges = (count: number): LangGraphTopology => {
    const seq = ['__start__', ...Array.from({ length: count - 1 }, (_, i) => `n${i}`), '__end__'];
    return {
      nodes: seq.map((id) => ({ id })),
      edges: seq.slice(0, -1).map((source, i) => ({
        source,
        target: seq[i + 1],
        label: null,
        conditional: false,
      })),
    };
  };

  it('does not dim a large graph before the run has taken a route', () => {
    const { container } = render(<WorkflowGraph topology={large} traversed={[]} />);
    expect(container.querySelectorAll('g[data-dimmed="true"]')).toHaveLength(0);
    expect(screen.queryByRole('button', { name: 'Show all routes' })).toBeNull();
  });

  it('engages focus mode exactly above the 40-edge threshold', () => {
    const oneRoute = [{ source: '__start__', target: 'n0' }];
    const below = render(<WorkflowGraph topology={chainOfEdges(40)} traversed={oneRoute} />);
    expect(below.container.querySelectorAll('g[data-dimmed="true"]')).toHaveLength(0);
    expect(screen.queryByRole('button', { name: 'Show all routes' })).toBeNull();
    below.unmount();

    const above = render(<WorkflowGraph topology={chainOfEdges(41)} traversed={oneRoute} />);
    expect(above.container.querySelectorAll('g[data-dimmed="true"]').length).toBeGreaterThan(0);
    expect(screen.getByRole('button', { name: 'Show all routes' })).toBeInTheDocument();
  });

  it('does not dim on first paint when the viewer already chose all routes', () => {
    localStorage.setItem('homer:show-all-routes', 'true');
    const { container } = render(<WorkflowGraph topology={large} traversed={taken} />);
    expect(container.querySelectorAll('g[data-dimmed="true"]')).toHaveLength(0);
  });

  it('dims untaken edges on a large run graph and the toggle shows all routes', async () => {
    const user = userEvent.setup();
    const { container } = render(<WorkflowGraph topology={large} traversed={taken} />);
    const dimmed = () => container.querySelectorAll('g[data-dimmed="true"]').length;
    expect(dimmed()).toBeGreaterThan(0);

    await user.click(screen.getByRole('button', { name: 'Show all routes' }));
    expect(dimmed()).toBe(0);
    expect(localStorage.getItem('homer:show-all-routes')).toBe('true');
  });

  it('raises the edges of a hovered or focused node', async () => {
    const user = userEvent.setup();
    const { container } = render(<WorkflowGraph topology={large} traversed={taken} />);
    const dimmed = () => container.querySelectorAll('g[data-dimmed="true"]').length;
    const before = dimmed();
    expect(before).toBeGreaterThan(0);

    await user.hover(nodeGroup(container, 'n2').querySelector('text')!);
    expect(dimmed()).toBeLessThan(before);
    await user.unhover(nodeGroup(container, 'n2').querySelector('text')!);

    act(() => {
      nodeGroup(container, 'n2').focus();
    });
    expect(dimmed()).toBeLessThan(before);
  });

  it('does not dim a small run graph', () => {
    const { container } = render(
      <WorkflowGraph topology={topology} traversed={[{ source: 'plan', target: 'review' }]} />,
    );
    expect(container.querySelectorAll('g[data-dimmed="true"]')).toHaveLength(0);
    expect(screen.queryByRole('button', { name: 'Show all routes' })).toBeNull();
  });

  it('does not dim an agent graph without a traversal', () => {
    const { container } = render(<WorkflowGraph topology={large} />);
    expect(container.querySelectorAll('g[data-dimmed="true"]')).toHaveLength(0);
    expect(screen.queryByRole('button', { name: 'Show all routes' })).toBeNull();
  });
});

describe('WorkflowGraph zoom', () => {
  it('zooms in and out from the controls', async () => {
    const user = userEvent.setup();
    const { container } = render(<WorkflowGraph topology={topology} />);
    const svg = container.querySelector('svg[role="img"]')!;
    const width = () => Number(svg.getAttribute('width'));

    const initial = width();
    await user.click(screen.getByRole('button', { name: 'Zoom in' }));
    expect(width()).toBeGreaterThan(initial);
    await user.click(screen.getByRole('button', { name: 'Zoom out' }));
    expect(width()).toBe(initial);
  });

  it('reset fits the graph to the measured card width', async () => {
    const user = userEvent.setup();
    // The hook keeps its measurement current through a ResizeObserver; capture
    // it so the test can fire the observer after mocking the measured width.
    class MockResizeObserver {
      static latest: MockResizeObserver | null = null;
      callback: ResizeObserverCallback;
      constructor(callback: ResizeObserverCallback) {
        this.callback = callback;
        MockResizeObserver.latest = this;
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    }
    vi.stubGlobal('ResizeObserver', MockResizeObserver);
    try {
      const { container } = render(<WorkflowGraph topology={topology} />);
      const svg = container.querySelector('svg[role="img"]')!;
      // The measured box is the controls row beside the scroll box, not the scroll box itself.
      const measureBox = svg.parentElement!.parentElement!.previousElementSibling as HTMLElement;
      const cardWidth = 40;
      Object.defineProperty(measureBox, 'clientWidth', { value: cardWidth, configurable: true });
      act(() =>
        MockResizeObserver.latest!.callback([], MockResizeObserver.latest as unknown as ResizeObserver),
      );
      expect(Number(svg.getAttribute('width'))).toBeCloseTo(cardWidth, 6);

      await user.click(screen.getByRole('button', { name: 'Zoom in' }));
      expect(Number(svg.getAttribute('width'))).toBeGreaterThan(cardWidth);
      await user.click(screen.getByRole('button', { name: 'Reset zoom' }));
      expect(Number(svg.getAttribute('width'))).toBeCloseTo(cardWidth, 6);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('zooms with Ctrl/⌘-wheel and prevents the browser default', () => {
    const { container } = render(<WorkflowGraph topology={topology} />);
    const svg = container.querySelector('svg[role="img"]')!;
    const initial = Number(svg.getAttribute('width'));
    const event = fireEvent.wheel(svg, { deltaY: -1, ctrlKey: true });
    expect(event).toBe(false);
    expect(Number(svg.getAttribute('width'))).toBeGreaterThan(initial);
  });

  it('moves a popover trigger with its node as the graph zooms', async () => {
    const user = userEvent.setup();
    const { container } = render(
      <WorkflowGraph topology={topology} nodeDetails={(id) => (id === 'plan' ? <p>plan details</p> : null)} />,
    );
    const trigger = screen.getByRole('button', { name: 'Show runs for plan' });
    const svg = container.querySelector('svg[role="img"]')!;
    const widthBefore = Number(svg.getAttribute('width'));
    const left = Number.parseFloat(trigger.style.left);
    const top = Number.parseFloat(trigger.style.top);

    await user.click(screen.getByRole('button', { name: 'Zoom in' }));
    const ratio = Number(svg.getAttribute('width')) / widthBefore;
    expect(ratio).toBeGreaterThan(1);
    expect(Number.parseFloat(trigger.style.left)).toBeCloseTo(left * ratio);
    expect(Number.parseFloat(trigger.style.top)).toBeCloseTo(top * ratio);
  });
});

describe('WorkflowGraph exit ghosts', () => {
  const large = largeTopology as LangGraphTopology;

  it('draws a ghost next to each source with the real target id', () => {
    const { container } = render(<WorkflowGraph topology={large} />);
    const ghosts = container.querySelectorAll('[data-ghost="true"]');
    expect(ghosts.length).toBe(30);
    const ghost = ghosts[0];
    expect(ghost.getAttribute('data-ghost-of')).toBeTruthy();
    expect(ghost.querySelector('rect')!.getAttribute('class')).toContain('stroke-dasharray');
  });

  it('highlights the real node when a ghost is hovered', async () => {
    const user = userEvent.setup();
    const { container } = render(<WorkflowGraph topology={large} traversed={[{ source: 'n2', target: 'park_a' }]} />);
    const ghost = container.querySelector('[data-ghost-of="park_a"]')!;
    await user.hover(ghost.querySelector('text')!);
    const real = nodeGroup(container, 'park_a');
    expect(real.getAttribute('data-highlighted')).toBe('true');
  });

  it('renders a hostile over-long label as truncated text on the ghost', () => {
    const evil = '<img src=x onerror=alert(1)>' + 'x'.repeat(80);
    const t: LangGraphTopology = {
      nodes: [{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'd' }, { id: evil }],
      edges: ['a', 'b', 'c', 'd'].map((source) => ({
        source,
        target: evil,
        label: null,
        conditional: true,
      })),
    };
    const { container } = render(<WorkflowGraph topology={t} />);
    const ghosts = container.querySelectorAll('[data-ghost="true"]');
    expect(ghosts.length).toBe(4);
    expect(container.querySelector('img, script')).toBeNull();
    const text = ghosts[0].querySelector('text')!.textContent!;
    expect(text.length).toBeLessThanOrEqual(40);
    expect(text.endsWith('…')).toBe(true);
  });
});
