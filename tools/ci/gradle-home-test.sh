#!/bin/sh
# Tests gradle-home.sh against a stub docker: the seed reaches the build only when given, and no lock file survives.
# Usage: tools/ci/gradle-home-test.sh   (from anywhere)
set -eu

script=$(cd "$(dirname "$0")" && pwd)/gradle-home.sh
failures=0
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

fail() { echo "FAIL: $1"; failures=$((failures + 1)); }

# The stub logs its arguments, then lays out a Gradle home, locks included, wherever the call writes one.
mkdir -p "$scratch/bin"
cat >"$scratch/bin/docker" <<'SH'
#!/bin/sh
printf '%s\n' "$*" >>"$STUB_LOG"
for arg in "$@"; do
  case $arg in type=local,dest=*) home=${arg#type=local,dest=} ;; esac
done
if [ "$1" = cp ]; then home=$3/x; fi
mkdir -p "$home/modules-2"
touch "$home/modules-2/modules-2.lock" "$home/modules-2/entry.lck" "$home/gc.properties" "$home/modules-2/kept.bin"
SH
chmod +x "$scratch/bin/docker"
export PATH="$scratch/bin:$PATH" STUB_LOG="$scratch/log"

no_locks() {
  [ -z "$(find "$1" \( -name '*.lock' -o -name '*.lck' -o -name gc.properties \))" ] || fail "$2: lock files survive"
  [ -n "$(find "$1" -name kept.bin)" ] || fail "$2: strip removed more than the lock files"
}

: >"$STUB_LOG"
"$script" export "$scratch/plain"
grep -q -- '--build-context' "$STUB_LOG" && fail "export without SEED: passes a gradle-home context"
grep -qF -- '--target gradle-home-export -f app/Dockerfile' "$STUB_LOG" || fail "export: not app/Dockerfile stage gradle-home-export"
no_locks "$scratch/plain" "export without SEED"

: >"$STUB_LOG"
"$script" export "$scratch/seeded" "$scratch/seed dir"
grep -qF -- "--build-context gradle-home=$scratch/seed dir" "$STUB_LOG" || fail "export with SEED: the seed is not the gradle-home context"
no_locks "$scratch/seeded" "export with SEED"

: >"$STUB_LOG"
"$script" copy runner "$scratch/copied"
grep -qxF -- "cp runner:/root/.gradle/caches/modules-2 $scratch/copied/caches/" "$STUB_LOG" || fail "copy: not the container's dependency cache"
grep -qxF -- "cp runner:/root/.gradle/wrapper/dists $scratch/copied/wrapper/" "$STUB_LOG" || fail "copy: not the container's wrapper distribution"
no_locks "$scratch/copied" "copy"

if "$script" bogus 2>/dev/null; then fail "an unknown subcommand succeeds"; fi

[ "$failures" -eq 0 ] || exit 1
echo "gradle-home.sh: all checks passed"
