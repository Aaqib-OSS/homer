'use client';

import { type RefObject, useCallback, useEffect, useRef, useState } from 'react';

export const MIN_SCALE = 0.25;
export const MAX_SCALE = 4;
const ZOOM_STEP = 0.25;

/** The subset of a wheel event the zoom handler reads, so tests need no DOM event. */
export interface ZoomWheelEvent {
  ctrlKey: boolean;
  metaKey: boolean;
  deltaY: number;
  preventDefault: () => void;
}

export function clampScale(scale: number): number {
  if (!Number.isFinite(scale)) return 1;
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, scale));
}

/** Fit `graphWidth` into `cardWidth`, never magnifying; unusable widths fall back to 1. */
export function fitScale(graphWidth: number, cardWidth: number): number {
  if (!Number.isFinite(graphWidth) || !Number.isFinite(cardWidth) || graphWidth <= 0 || cardWidth <= 0) {
    return 1;
  }
  return clampScale(Math.min(1, cardWidth / graphWidth));
}

/**
 * Zoom state for a graph: fit-to-width on reset, clamped steps, and
 * Ctrl/⌘-wheel only (plain wheel stays the scroll box's pan).
 */
export function useGraphZoom(
  graphWidth: number,
  cardWidth: number,
  wheelTarget: RefObject<Element | null>,
): {
  scale: number;
  zoomIn: () => void;
  zoomOut: () => void;
  reset: () => void;
  onWheel: (event: ZoomWheelEvent) => void;
} {
  const fit = fitScale(graphWidth, cardWidth);
  const [state, setState] = useState({ fit, scale: fit });
  // A new graph or card width re-fits; a user's zoom is kept while both hold.
  if (state.fit !== fit) setState({ fit, scale: fit });

  const zoomIn = useCallback(() => setState((s) => ({ ...s, scale: clampScale(s.scale + ZOOM_STEP) })), []);
  const zoomOut = useCallback(() => setState((s) => ({ ...s, scale: clampScale(s.scale - ZOOM_STEP) })), []);
  const reset = useCallback(() => setState({ fit, scale: fit }), [fit]);
  const onWheel = useCallback((event: ZoomWheelEvent) => {
    if (!event.ctrlKey && !event.metaKey) return;
    event.preventDefault();
    setState((s) => ({ ...s, scale: clampScale(s.scale + (event.deltaY < 0 ? ZOOM_STEP : -ZOOM_STEP)) }));
  }, []);

  // React registers wheel listeners as passive, so preventDefault() would be
  // ignored there; bind the same handler natively as non-passive.
  const onWheelRef = useRef(onWheel);
  useEffect(() => {
    onWheelRef.current = onWheel;
  }, [onWheel]);
  useEffect(() => {
    const element = wheelTarget.current;
    if (!element) return;
    const handler = (event: Event) => {
      if (event instanceof WheelEvent) onWheelRef.current(event);
    };
    element.addEventListener('wheel', handler, { passive: false });
    return () => element.removeEventListener('wheel', handler);
  }, [wheelTarget]);

  return { scale: state.scale, zoomIn, zoomOut, reset, onWheel };
}