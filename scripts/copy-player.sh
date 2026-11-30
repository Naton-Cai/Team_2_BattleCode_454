#!/usr/bin/env bash
# Snapshot a player package under src/ and rewrite its Java package name.
# Does not implement strategy. After the copy, edit src/<dest> by hand.
# Usage: scripts/copy-player.sh [source] [dest] [git-ref]
# Example: scripts/copy-player.sh ratplayer ratplayer2
# Example: scripts/copy-player.sh ratplayer ratplayer2 origin/main
set -euo pipefail
cd "$(dirname "$0")/.."

SOURCE=${1:-ratplayer}
DEST=${2:-ratplayer2}
REF=${3:-}
SRC_DIR="src/${SOURCE}"
DEST_DIR="src/${DEST}"

if [[ ! "$SOURCE" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || [[ ! "$DEST" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
  echo "Source and dest must be Java identifiers (e.g. ratplayer2), got '$SOURCE' '$DEST'" >&2
  exit 1
fi
if [[ "$SOURCE" == "$DEST" ]]; then
  echo "Source and dest must be different, got '$SOURCE'" >&2
  exit 1
fi

if [[ -e "$DEST_DIR" ]]; then
  rm -rf "$DEST_DIR"
fi

if [[ -n "$REF" ]]; then
  if ! git rev-parse --verify "${REF}^{commit}" >/dev/null 2>&1; then
    echo "Missing git ref: $REF" >&2
    exit 1
  fi
  if [[ -z "$(git ls-tree -d --name-only "$REF" -- "$SRC_DIR" 2>/dev/null)" ]]; then
    echo "Missing source player at $REF: $SRC_DIR" >&2
    exit 1
  fi
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  git archive "$REF" "$SRC_DIR" | tar -x -C "$tmp"
  cp -R "$tmp/${SRC_DIR}" "$DEST_DIR"
  FROM="$REF $(git rev-parse --short "$REF")"
else
  if [[ ! -d "$SRC_DIR" ]]; then
    echo "Missing source player: $SRC_DIR" >&2
    exit 1
  fi
  cp -R "$SRC_DIR" "$DEST_DIR"
  FROM="working tree"
fi

find "$DEST_DIR" -name '*.java' -print0 | while IFS= read -r -d '' file; do
  perl -pi -e "s/\\b${SOURCE}\\b/${DEST}/g" "$file"
done

# JaCoCo only measures src/ratplayer. Generated snapshots do not need an exclude.
if [[ "${SKIP_GRADLE:-}" != "1" ]]; then
  ./gradlew classes
fi
echo "Copied $SRC_DIR -> $DEST_DIR from ${FROM}"
