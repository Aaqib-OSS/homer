#!/bin/sh
# Tests cache-prune.sh against a stub gh: what it deletes, and that it never deletes a Gradle dependency entry or
# a family's newest entry. Usage: tools/ci/cache-prune-test.sh   (from anywhere; jq on the PATH)
set -eu

script=$(cd "$(dirname "$0")" && pwd)/cache-prune.sh
failures=0
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

fail() { echo "FAIL: $1"; failures=$((failures + 1)); }

# Each entry: id, key, ref, and how many hours ago it was last accessed.
jq -n '
  def entry(id; key; ref; hours): {id: id, key: key, ref: ref,
    lastAccessedAt: ((now - hours * 3600) | strftime("%Y-%m-%dT%H:%M:%S.123Z"))};
  [ entry(1; "gradle-transforms-v2-aaa"; "refs/heads/main"; 1),
    entry(2; "gradle-transforms-v2-bbb"; "refs/heads/main"; 72),
    entry(3; "gradle-transforms-v2-ccc"; "refs/heads/main"; 24),
    entry(4; "gradle-dependencies-v2-ddd"; "refs/heads/main"; 1),
    entry(14; "gradle-dependencies-v2-mmm"; "refs/heads/main"; 720),
    entry(5; "gradle-home-v2|Linux-X64|homer-app-tests[x]-eee"; "refs/heads/main"; 720),
    entry(6; "e2e-gradle-home-v1-fff"; "refs/heads/main"; 240),
    entry(7; "codeql-trap-1-2.27.6-javascript-ggg"; "refs/heads/main"; 2),
    entry(8; "codeql-trap-1-2.27.6-javascript-hhh"; "refs/heads/main"; 96),
    entry(9; "codeql-trap-1-2.27.6-java-iii"; "refs/heads/main"; 96),
    entry(10; "node-cache-Linux-x64-npm-jjj"; "refs/pull/7/merge"; 500),
    entry(11; "node-cache-Linux-x64-npm-kkk"; "refs/pull/3/merge"; 1),
    entry(12; "dependency-check-nvd-v2-100"; "refs/heads/feature"; 500),
    entry(13; "gradle-wrapper-zips-v2-lll"; "refs/heads/main"; 720) ]' >"$scratch/caches.json"

mkdir -p "$scratch/bin"
cat >"$scratch/bin/gh" <<'SH'
#!/bin/sh
case "$*" in
  "pr list --state open --limit 1000 --json number --jq [.[].number]") if [ -n "${STUB_OPEN:-}" ]; then cat "$STUB_OPEN"; else echo '[7]'; fi ;;
  "cache list --limit 1000 --json id,key,ref,lastAccessedAt") cat "$STUB_CACHES" ;;
  "cache delete "*) echo "$3" >>"$STUB_LOG"; [ "$3" != "${STUB_FAIL_ID:-none}" ] ;;
  *) echo "unexpected gh call: $*" >&2; exit 1 ;;
esac
SH
chmod +x "$scratch/bin/gh"
export PATH="$scratch/bin:$PATH" STUB_CACHES="$scratch/caches.json" STUB_LOG="$scratch/log"

: >"$STUB_LOG"
"$script" >"$scratch/out"
deleted=$(sort -n "$STUB_LOG" | tr '\n' ' ')
[ "$deleted" = "2 8 11 " ] || fail "deleted ids '$deleted', expected '2 8 11 ': an idle superseded entry of a family on main, and the caches of a closed pull request"
grep -q 'Deleted 3 cache entries' "$scratch/out" || fail "no count of the deleted entries"
grep -qF 'Deleting gradle-transforms-v2-bbb (refs/heads/main)' "$scratch/out" || fail "a deletion is not logged by key and ref"

: >"$STUB_LOG"
if STUB_FAIL_ID=2 "$script" >/dev/null 2>&1; then fail "a failed delete succeeds"; fi

# A listing at the limit may be truncated, so nothing is deleted: an open PR past it would look closed.
jq -n '[range(1000)]' >"$scratch/many.json"
: >"$STUB_LOG"
if STUB_OPEN="$scratch/many.json" "$script" >/dev/null 2>&1; then fail "a listing at the limit prunes"; fi
[ -s "$STUB_LOG" ] && fail "a listing at the limit still deletes"
: >"$STUB_LOG"
jq -n '[range(1000) | {id: ., key: "gradle-dependencies-v2-\(.)", ref: "refs/heads/main", lastAccessedAt: "2026-01-01T00:00:00Z"}]' >"$scratch/many-caches.json"
if STUB_CACHES="$scratch/many-caches.json" "$script" >/dev/null 2>&1; then fail "a cache listing at the limit prunes"; fi
[ -s "$STUB_LOG" ] && fail "a cache listing at the limit still deletes"

# One entry below the limit prunes as usual: PR 7 stays open among 998 others, PR 3 is still closed.
jq -n '[7] + [range(10000; 10998)]' >"$scratch/almost.json"
: >"$STUB_LOG"
STUB_OPEN="$scratch/almost.json" "$script" >/dev/null 2>&1 || fail "a listing below the limit refuses to prune"
[ "$(sort -n "$STUB_LOG" | tr '\n' ' ')" = "2 8 11 " ] || fail "a listing below the limit prunes a different set"

[ "$failures" -eq 0 ] || exit 1
echo "cache-prune.sh: all checks passed"
