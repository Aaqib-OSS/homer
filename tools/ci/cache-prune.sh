#!/bin/sh
# Deletes the Actions cache entries that only take space: closed pull requests' and superseded ones (ADR-0084).
# Usage: cache-prune.sh   (GH_TOKEN and GH_REPO in the environment; gh and jq on the PATH)
set -eu

# A family is a key minus its trailing `-<hash or run id>`. The Gradle dependency, wrapper and user-home
# entries are no family here: losing one makes the next jobs download the whole graph.
FAMILIES='^(gradle-transforms-v2|gradle-build-cache-v2|codeql-trap-.+|console-mutation-incremental-v1|dependency-check-nvd-v2|e2e-gradle-home-v1)$'
MAX_IDLE_DAYS=2
LIMIT=1000

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
gh pr list --state open --limit "$LIMIT" --json number --jq '[.[].number]' >"$work/open.json"
gh cache list --limit "$LIMIT" --json id,key,ref,lastAccessedAt >"$work/caches.json"
# gh truncates a listing at the limit without saying so: a truncated open-PR list would delete an open PR's caches.
for list in open caches; do
  [ "$(jq length "$work/$list.json")" -lt "$LIMIT" ] || { echo "The $list listing reached $LIMIT entries; refusing to prune." >&2; exit 1; }
done

jq -r --slurpfile open "$work/open.json" --arg families "$FAMILIES" --argjson days "$MAX_IDLE_DAYS" '
  def accessed: .lastAccessedAt | sub("\\.[0-9]+Z$"; "Z") | fromdateiso8601;
  def family: .key | sub("-[^-]+$"; "");
  def closed_pull: (.ref | capture("^refs/pull/(?<n>[0-9]+)/merge$").n | tonumber) as $n | $open[0] | index($n) | not;
  ( map(select(.ref | test("^refs/pull/[0-9]+/merge$")) | select(closed_pull))
  + ( map(select(.ref == "refs/heads/main" and (family | test($families))))
      | group_by(family)
      | map(sort_by(accessed) | reverse | .[1:] | map(select(accessed < now - $days * 86400)))
      | add // [] ) )
  | .[] | "\(.id)\t\(.key)\t\(.ref)"' "$work/caches.json" >"$work/delete.tsv"

while IFS="$(printf '\t')" read -r id key ref; do
  echo "Deleting $key ($ref)"
  gh cache delete "$id"
done <"$work/delete.tsv"
echo "Deleted $(wc -l <"$work/delete.tsv" | tr -d ' ') cache entries."
