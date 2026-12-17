'use client';

import {
  memo,
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
  type ReactNode,
  type RefObject,
} from 'react';
import { Maximize, ZoomIn, ZoomOut } from 'lucide-react';
import type { LangGraphEdgeRef, LangGraphTopology } from '@/types/homer';
import { layoutTopology, type GraphLayout, type LaidOutEdge } from '@/lib/langgraph/layout';
import { useGraphZoom } from '@/lib/hooks/use-graph-zoom';
import { useShowAllRoutes } from '@/lib/hooks/use-show-all-routes';
import { GraphNode, NodeRunsPopovers } from './workflow-graph-nodes';
import { cn } from '@/lib/utils/cn';

interface WorkflowGraphProps {
  topology: LangGraphTopology;
  /** Extra classes for a node's box (e.g. its run status); start/end are never styled. */
  nodeClassName?: (id: string) => string | undefined;
  /** Sub-command states per node, drawn as dots along the box's bottom edge. */
  dotsByNode?: Record<string, string[]>;
  /** Shown instead of the graph when it cannot be drawn (above the render cap, or layout failed). */
  fallback?: ReactNode;
  /** Popover body for a node's dispatched sub-agent runs; null/undefined means no trigger. Start/end are never clickable. */
  nodeDetails?: (id: string) => ReactNode | null;
  /** Edges this run has taken, drawn green; a non-null array also shows the legend entry (ADR-0075). */
  traversed?: LangGraphEdgeRef[] | null;
}

// Above this many drawn edges a run graph dims the routes the run did not take.
const FOCUS_EDGES_MIN = 40;

// Solid = add_edge (always taken); dashed = a router's conditional edge.
const EDGE_LEGEND: Array<[string, boolean]> = [
  ['fixed edge', false],
  ['conditional edge', true],
];

/** Collision-free key for a (source, target) pair — never a plain-object lookup (ADR-0047 rule 2). */
function edgeKey(source: string, target: string): string {
  return JSON.stringify([source, target]);
}

/** The keys of the traversed (source, target) pairs; empty when there is no traversal. */
function useTraversedKeys(traversed: LangGraphEdgeRef[] | null | undefined): Set<string> {
  return useMemo(() => {
    const keys = new Set<string>();
    if (Array.isArray(traversed)) {
      for (const { source, target } of traversed) keys.add(edgeKey(source, target));
    }
    return keys;
  }, [traversed]);
}

/** The node whose runs popover is open, plus a ref mirroring the committed value. */
function useOpenNode() {
  const [openNode, setOpenNode] = useState<string | null>(null);
  // Mirrors the committed openNode: Radix calls onCloseAutoFocus after the close commits, so render state is stale there.
  const openNodeRef = useRef<string | null>(null);
  useEffect(() => {
    openNodeRef.current = openNode;
  }, [openNode]);
  // The holder's identity must change only with openNode, or the memoized
  // NodeRunsPopovers re-renders on every hover and wheel tick.
  return useMemo(() => ({ openNode, setOpenNode, openNodeRef }), [openNode]);
}

/** The content width of a scroll box, kept current as it resizes. */
function useContentWidth(): [RefObject<HTMLDivElement | null>, number] {
  const ref = useRef<HTMLDivElement | null>(null);
  const [width, setWidth] = useState(0);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const update = () => setWidth(el.clientWidth);
    update();
    const observer = new ResizeObserver(update);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  return [ref, width];
}

function ArrowMarkers({ markerId, takenMarkerId }: { markerId: string; takenMarkerId: string }) {
  return (
    <defs>
      <marker id={markerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" className="fill-muted-foreground" />
      </marker>
      <marker id={takenMarkerId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" className="fill-green-600" />
      </marker>
    </defs>
  );
}

function edgeStrokeClass(taken: boolean, conditional: boolean): string {
  if (taken) return 'stroke-green-600';
  return conditional ? 'stroke-muted-foreground [stroke-dasharray:4_3]' : 'stroke-muted-foreground';
}

// Memoized so a hover or zoom tick re-renders only the edges whose `taken` or
// `dimmed` changed; the graph passes the booleans, not the predicates.
const GraphEdge = memo(function GraphEdge({
  edge,
  taken,
  dimmed,
  markers,
}: {
  edge: LaidOutEdge;
  taken: boolean;
  dimmed: boolean;
  markers: { arrow: string; taken: string };
}) {
  return (
    <g data-dimmed={dimmed ? 'true' : undefined} className={cn(dimmed && 'opacity-25')}>
      <path
        d={edge.path}
        fill="none"
        strokeWidth={taken ? 2 : 1.25}
        data-conditional={edge.conditional ? 'true' : undefined}
        data-traversed={taken ? 'true' : undefined}
        className={edgeStrokeClass(taken, edge.conditional)}
        markerEnd={`url(#${taken ? markers.taken : markers.arrow})`}
      />
      <EdgeLabel edge={edge} />
    </g>
  );
});

// An edge's label on a card-colored backing, centred where layout placed it; nothing for an unlabelled edge.
function EdgeLabel({ edge }: { edge: LaidOutEdge }) {
  if (!edge.label) return null;
  return (
    <g transform={`translate(${edge.labelX},${edge.labelY})`}>
      <rect x={-edge.labelWidth / 2} y={-8} width={edge.labelWidth} height={16} rx={4} className="fill-card" />
      <text textAnchor="middle" dominantBaseline="central" className="fill-muted-foreground">
        {edge.label}
      </text>
    </g>
  );
}

function LegendLine({ dashed }: { dashed: boolean }) {
  return (
    <svg width="20" height="6" aria-hidden="true">
      <line
        x1="0"
        y1="3"
        x2="20"
        y2="3"
        strokeWidth={1.25}
        className={cn('stroke-muted-foreground', dashed && '[stroke-dasharray:4_3]')}
      />
    </svg>
  );
}

function ZoomButton({
  label,
  onClick,
  children,
}: {
  label: string;
  onClick: () => void;
  children: ReactNode;
}) {
  return (
    <button
      type="button"
      aria-label={label}
      title={label}
      onClick={onClick}
      className="rounded border bg-card p-1 text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
    >
      {children}
    </button>
  );
}

// The edge styles, plus the taken path once a traversal is known, plus the
// focus-mode toggle on large run graphs.
function EdgeLegend({
  showTaken,
  focusMode,
  showAllRoutes,
  onToggleRoutes,
}: {
  showTaken: boolean;
  focusMode: boolean;
  showAllRoutes: boolean;
  onToggleRoutes: () => void;
}) {
  return (
    <div className="mt-3 flex flex-wrap items-center justify-center gap-4 text-xs text-muted-foreground" aria-label="edge legend">
      {EDGE_LEGEND.map(([label, dashed]) => (
        <span key={label} className="flex items-center gap-1.5">
          <LegendLine dashed={dashed} />
          {label}
        </span>
      ))}
      {showTaken && (
        <span className="flex items-center gap-1.5">
          <svg width="20" height="6" aria-hidden="true">
            <line x1="0" y1="3" x2="20" y2="3" strokeWidth={2} className="stroke-green-600" />
          </svg>
          taken path
        </span>
      )}
      {focusMode && (
        <button
          type="button"
          aria-pressed={showAllRoutes}
          onClick={onToggleRoutes}
          className="rounded border bg-card px-2 py-0.5 text-xs text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          Show all routes
        </button>
      )}
    </div>
  );
}

/** A LangGraph workflow drawn from its topology, in the console's theme tokens. See ADR-0073. */
export function WorkflowGraph({
  topology,
  nodeClassName,
  dotsByNode,
  fallback,
  nodeDetails,
  traversed,
}: WorkflowGraphProps) {
  const layout = useMemo(() => layoutTopology(topology), [topology]);
  if (!layout) {
    return (
      fallback ?? (
        <p className="text-sm text-muted-foreground">
          Graph could not be drawn ({topology.nodes.length} nodes, {topology.edges.length} edges).
        </p>
      )
    );
  }
  return (
    <GraphView
      layout={layout}
      nodeClassName={nodeClassName}
      dotsByNode={dotsByNode}
      nodeDetails={nodeDetails}
      traversed={traversed}
    />
  );
}

/** The drawn graph plus its controls, once layout succeeded. */
function GraphView({
  layout,
  nodeClassName,
  dotsByNode,
  nodeDetails,
  traversed,
}: {
  layout: GraphLayout;
  nodeClassName?: (id: string) => string | undefined;
  dotsByNode?: Record<string, string[]>;
  nodeDetails?: (id: string) => ReactNode | null;
  traversed?: LangGraphEdgeRef[] | null;
}) {
  const uid = useId().replace(/[^a-zA-Z0-9]/g, '');
  const markers = useMemo(() => ({ arrow: `lg-arrow-${uid}`, taken: `lg-arrow-taken-${uid}` }), [uid]);
  const traversedKeys = useTraversedKeys(traversed);
  const openNode = useOpenNode();
  const showAll = useShowAllRoutes();
  const [measureRef, cardWidth] = useContentWidth();
  const wheelTarget = useRef<SVGSVGElement | null>(null);
  const zoom = useGraphZoom(layout.width, cardWidth, wheelTarget);
  const [activeNodeId, setActiveNodeId] = useState<string | null>(null);
  // Stable so the memoized nodes and popovers skip the re-renders that only
  // hover and zoom cause.
  const onDeactivate = useCallback(() => setActiveNodeId(null), []);
  const isTaken = (edge: LaidOutEdge) => traversedKeys.has(edgeKey(edge.source, edge.target));
  const focusMode = layout.edges.length > FOCUS_EDGES_MIN && (traversed?.length ?? 0) > 0;

  return (
    <div className="rounded-md border bg-card p-4">
      <ZoomControls measureRef={measureRef} zoom={zoom} />
      <GraphCanvas
        canvas={{ layout, markers, zoom, wheelTarget, dimUntaken: focusMode && !showAll.showAllRoutes }}
        edges={{ isTaken, isRaised: (edge) => touchesNode(edge, activeNodeId) }}
        nodes={{
          activeNodeId,
          onActivate: setActiveNodeId,
          onDeactivate,
          nodeClassName,
          dotsByNode,
          nodeDetails,
          openNode,
        }}
      />
      <EdgeLegend
        showTaken={Array.isArray(traversed)}
        focusMode={focusMode}
        showAllRoutes={showAll.showAllRoutes}
        onToggleRoutes={showAll.toggle}
      />
    </div>
  );
}

function touchesNode(edge: LaidOutEdge, nodeId: string | null): boolean {
  return nodeId !== null && (edge.source === nodeId || edge.target === nodeId);
}

function ZoomControls({
  measureRef,
  zoom,
}: {
  measureRef: RefObject<HTMLDivElement | null>;
  zoom: ReturnType<typeof useGraphZoom>;
}) {
  return (
    <div ref={measureRef} className="mb-2 flex justify-end gap-1">
      <ZoomButton label="Zoom out" onClick={zoom.zoomOut}>
        <ZoomOut className="h-4 w-4" aria-hidden="true" />
      </ZoomButton>
      <ZoomButton label="Zoom in" onClick={zoom.zoomIn}>
        <ZoomIn className="h-4 w-4" aria-hidden="true" />
      </ZoomButton>
      <ZoomButton label="Reset zoom" onClick={zoom.reset}>
        <Maximize className="h-4 w-4" aria-hidden="true" />
      </ZoomButton>
    </div>
  );
}

interface GraphCanvasProps {
  canvas: {
    layout: GraphLayout;
    markers: { arrow: string; taken: string };
    zoom: ReturnType<typeof useGraphZoom>;
    wheelTarget: RefObject<SVGSVGElement | null>;
    dimUntaken: boolean;
  };
  edges: { isTaken: (edge: LaidOutEdge) => boolean; isRaised: (edge: LaidOutEdge) => boolean };
  nodes: {
    activeNodeId: string | null;
    onActivate: (id: string) => void;
    onDeactivate: () => void;
    nodeClassName?: (id: string) => string | undefined;
    dotsByNode?: Record<string, string[]>;
    nodeDetails?: (id: string) => ReactNode | null;
    openNode: ReturnType<typeof useOpenNode>;
  };
}

/** The scroll box, its SVG and the popover triggers positioned over it. */
function GraphCanvas(props: GraphCanvasProps) {
  const { layout, zoom } = props.canvas;
  const { nodeDetails, openNode } = props.nodes;
  return (
    <div className="overflow-auto">
      <div
        className="relative mx-auto"
        style={{ width: layout.width * zoom.scale, height: layout.height * zoom.scale }}
      >
        <GraphSvg {...props} />
        {nodeDetails && (
          <NodeRunsPopovers nodes={layout.nodes} nodeDetails={nodeDetails} openNode={openNode} scale={zoom.scale} />
        )}
      </div>
    </div>
  );
}

function GraphSvg({ canvas, edges, nodes }: GraphCanvasProps) {
  const { layout, markers, zoom, wheelTarget, dimUntaken } = canvas;
  const { isTaken, isRaised } = edges;
  const { activeNodeId, onActivate, onDeactivate, nodeClassName, dotsByNode } = nodes;
  const scaledWidth = layout.width * zoom.scale;
  const scaledHeight = layout.height * zoom.scale;
  return (
    <svg
      role="img"
      aria-label="Workflow graph"
      width={scaledWidth}
      height={scaledHeight}
      viewBox={`0 0 ${scaledWidth} ${scaledHeight}`}
      className="block text-xs"
      ref={wheelTarget}
    >
      <ArrowMarkers markerId={markers.arrow} takenMarkerId={markers.taken} />
      <g transform={`scale(${zoom.scale})`}>
        {/* Taken edges render last (on top of the rest), per edge z-order. */}
        {[...layout.edges]
          .sort((a, b) => Number(isTaken(a)) - Number(isTaken(b)))
          .map((edge) => (
            <GraphEdge
              key={edge.key}
              edge={edge}
              taken={isTaken(edge)}
              dimmed={dimUntaken && !isTaken(edge) && !isRaised(edge)}
              markers={markers}
            />
          ))}
        {layout.nodes.map((node) => (
          <GraphNode
            key={`${node.ghost ? 'ghost' : 'node'}:${node.id}`}
            node={node}
            active={activeNodeId !== null && !node.ghost && node.id === activeNodeId}
            nodeClassName={nodeClassName}
            dotsByNode={dotsByNode}
            onActivate={onActivate}
            onDeactivate={onDeactivate}
          />
        ))}
      </g>
    </svg>
  );
}