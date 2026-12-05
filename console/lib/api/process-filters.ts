import type { ProcessFilters } from '@/types/homer';

// Strict, not truthy: NaN or 0 must not silently widen a children or flow
// query into the unfiltered list.
function isPositiveId(id: number | undefined): boolean {
  return id !== undefined && Number.isFinite(id) && id > 0;
}

/** The filter part of a process-list query; paging is appended after it. */
export function processFilterParams(filters: ProcessFilters | undefined): URLSearchParams {
  const params = new URLSearchParams();

  if (filters?.types && filters.types.length > 0) {
    params.append('types', filters.types.join(','));
  }

  if (filters?.agentName) {
    params.set('agentName', filters.agentName);
  }

  if (isPositiveId(filters?.parentProcessId)) {
    params.set('parentProcessId', String(filters?.parentProcessId));
  }

  if (isPositiveId(filters?.rootProcessId)) {
    params.set('rootProcessId', String(filters?.rootProcessId));
  }

  // Only the literal 'true' is sent — the backend rejects any other value, so
  // an accidental `roots=false` would be a 400 rather than an unfiltered list.
  if (filters?.roots === true) {
    params.set('roots', 'true');
  }

  appendTags(params, filters?.tags);

  return params;
}

// Repeatable: each tag is a separate `tag` param, ANDed by the backend.
function appendTags(params: URLSearchParams, tags: string[] | undefined): void {
  if (tags && tags.length > 0) {
    for (const tag of tags) {
      params.append('tag', tag);
    }
  }
}
