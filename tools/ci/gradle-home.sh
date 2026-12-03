#!/bin/sh
# A Gradle user home for an image build's `gradle-home` context (ADR-0084): release.yml's gradle-deps, ci.yml's E2E seed.
# Usage (from the repository root): gradle-home.sh export DEST [SEED] | copy CONTAINER DEST
set -eu

# Gradle's cache-copy rules exclude its lock files and gc.properties from a copied cache.
strip() {
  find "$1" \( -name '*.lock' -o -name '*.lck' -o -name gc.properties \) -delete
}

case "${1:-}" in
  export)
    # app/Dockerfile stage gradle-home-export, built from SEED when given, else from an empty Gradle home.
    dest=$2
    seed=${3:-}
    set -- docker buildx build --target gradle-home-export -f app/Dockerfile --output "type=local,dest=$dest"
    if [ -n "$seed" ]; then set -- "$@" --build-context "gradle-home=$seed"; fi
    "$@" .
    strip "$dest"
    ;;
  copy)
    # A container's Gradle user home, laid out as stage gradle-home-export lays out the builder's.
    mkdir -p "$3/caches" "$3/wrapper"
    docker cp "$2:/root/.gradle/caches/modules-2" "$3/caches/"
    docker cp "$2:/root/.gradle/wrapper/dists" "$3/wrapper/"
    strip "$3"
    ;;
  *)
    echo "Usage: gradle-home.sh export DEST [SEED] | copy CONTAINER DEST" >&2
    exit 2
    ;;
esac
