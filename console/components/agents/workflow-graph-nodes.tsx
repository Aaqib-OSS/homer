'use client';

import { memo, type ReactNode, type RefObject, type SetStateAction } from 'react';
import type { LaidOutNode } from '@/lib/langgraph/layout';
import { BOTTOM_INSET, DOT_RADIUS, commandDotColor, dotRow } from '@/components/processes/workflow-dots';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { cn } from '@/lib/utils/cn';

/** The popover open-state shared with the graph's node triggers. */
export interface OpenNodeState {
  openNode: string | null;
  setOpenNode: (value: SetStateAction<string | null>) => void;
  openNodeRef: RefObject<string | null>;
}

function nodeRectClass(
  node: LaidOutNode,
  nodeClassName?: (id: string) => string | undefined,
): string {
  if (node.terminal) return 'fill-transparent stroke-muted-foreground [stroke-dasharray:3_3]';
  return cn('fill-card stroke-border', nodeClassName?.(node.id));
}

function nodeDotStates(
  node: LaidOutNode,
  dotsByNode?: Record<string, string[]>,
): string[] {
  // Own-property check: node.id is agent-authored, so an inherited member
  // like "constructor" must not count as dots (ADR-0047 rule 2).
  return dotsByNode && Object.hasOwn(dotsByNode, node.id) ? dotsByNode[node.id] : [];
}

// Sub-command dots along the node box's bottom edge; a running one pulses.
function NodeDots({ states, node }: { states: string[]; node: LaidOutNode }) {
  return dotRow(states, node.width).map((dot, i) => (
    <circle
      key={i}
      data-lg-dot=""
      cx={dot.cx}
      cy={node.height - BOTTOM_INSET}
      r={DOT_RADIUS}
      style={{ fill: commandDotColor(dot.state) }}
    >
      {dot.state === 'running' && (
        <animate attributeName="opacity" values="1;0.3;1" dur="1.5s" repeatCount="indefinite" />
      )}
    </circle>
  ));
}

// Memoized: the graph passes primitives and stable callbacks, so a hover or
// wheel tick re-renders only the nodes whose props changed.
export const GraphNode = memo(function GraphNode({
  node,
  active,
  nodeClassName,
  dotsByNode,
  onActivate,
  onDeactivate,
}: {
  node: LaidOutNode;
  active: boolean;
  nodeClassName?: (id: string) => string | undefined;
  dotsByNode?: Record<string, string[]>;
  onActivate: (id: string) => void;
  onDeactivate: () => void;
}) {
  const activeId = node.ghostOf ?? node.id;
  return (
    <g
      data-node-id={node.id}
      data-ghost={node.ghost ? 'true' : undefined}
      data-ghost-of={node.ghostOf}
      data-highlighted={active ? 'true' : undefined}
      transform={`translate(${node.x},${node.y})`}
      tabIndex={0}
      className="focus:outline-none"
      onMouseEnter={() => onActivate(activeId)}
      onMouseLeave={onDeactivate}
      onFocus={() => onActivate(activeId)}
      onBlur={onDeactivate}
    >
      <title>{node.title}</title>
      <rect
        width={node.width}
        height={node.height}
        rx={node.terminal ? node.height / 2 : 8}
        strokeWidth={active ? 2.5 : 1.5}
        className={nodeRectClass(node, nodeClassName)}
      />
      <text
        x={node.width / 2}
        y={node.height / 2}
        textAnchor="middle"
        dominantBaseline="central"
        className={node.terminal ? 'fill-muted-foreground' : 'fill-foreground'}
      >
        {node.label}
      </text>
      <NodeDots states={nodeDotStates(node, dotsByNode)} node={node} />
    </g>
  );
});

// A transparent trigger over a node's box that opens the popover of its dispatched runs.
function NodeRunsPopover({
  node,
  details,
  openNode,
  scale,
}: {
  node: LaidOutNode;
  details: ReactNode;
  openNode: OpenNodeState;
  scale: number;
}) {
  return (
    <Popover
      open={openNode.openNode === node.id}
      onOpenChange={(open) =>
        // A deferred dismiss of the prior popover lands after this open: clear
        // only if this node is still the open one.
        openNode.setOpenNode((prev) => (open ? node.id : prev === node.id ? null : prev))
      }
    >
      <PopoverTrigger
        type="button"
        aria-label={`Show runs for ${node.id}`}
        aria-haspopup="dialog"
        className="absolute cursor-pointer rounded-lg bg-transparent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        style={{
          left: node.x * scale,
          top: node.y * scale,
          width: node.width * scale,
          height: node.height * scale,
        }}
      />
      <PopoverContent
        aria-label={`Runs for ${node.id}`}
        onCloseAutoFocus={(e) => {
          // Restore focus only on a solo close; another node's open owns focus now.
          const current = openNode.openNodeRef.current;
          if (current !== null && current !== node.id) e.preventDefault();
        }}
      >
        {details}
      </PopoverContent>
    </Popover>
  );
}

// One runs popover per non-terminal node that has details. Memoized: the whole
// list only re-renders when a prop changes, not on every hover or wheel tick.
export const NodeRunsPopovers = memo(function NodeRunsPopovers({
  nodes,
  nodeDetails,
  openNode,
  scale,
}: {
  nodes: LaidOutNode[];
  nodeDetails: (id: string) => ReactNode | null;
  openNode: OpenNodeState;
  scale: number;
}) {
  return nodes
    .filter((node) => !node.terminal)
    .map((node) => {
      const details = nodeDetails(node.id);
      if (details == null) return null;
      return <NodeRunsPopover key={node.id} node={node} details={details} openNode={openNode} scale={scale} />;
    });
});