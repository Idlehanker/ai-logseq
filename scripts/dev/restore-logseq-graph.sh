#!/usr/bin/env bash
# Restore the Logseq db-graph production data from a backup produced by
# backup-logseq-graph.sh.
#
# Usage:
#   ./restore-logseq-graph.sh <backup-dir> [--server-only] [--local-only]
#   ./restore-logseq-graph.sh --list
#
# The restore refuses to run with Logseq open, verifies the manifest first, and
# takes a safety copy of the current state so a mistaken restore is reversible.
set -euo pipefail

GRAPH="${GRAPH:-LogseqMemo}"
GRAPH_DIR="${LOGBASE:-$HOME/logseq}/graphs/$GRAPH"
BACKUP_ROOT="${BACKUP_ROOT:-$HOME/logseq/backups}"
CONTAINER="${CONTAINER:-logseq-selfhost-sync}"
SAFETY_ROOT="${SAFETY_ROOT:-$HOME/logseq/safe-backups}"

say() { printf '%s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

if [ "${1:-}" = "--list" ]; then
  say "Available backups under $BACKUP_ROOT:"
  ls -1dt "$BACKUP_ROOT"/*/ 2>/dev/null | while read -r d; do
    printf '  %-52s %s\n' "$d" "$(du -sh "$d" 2>/dev/null | cut -f1)"
  done
  exit 0
fi

SRC="${1:-}"
[ -n "$SRC" ] || die "usage: $0 <backup-dir> [--server-only] [--local-only]   (or --list)"
[ -d "$SRC" ] || die "backup directory not found: $SRC"

DO_LOCAL=true
DO_SERVER=true
for arg in "${@:2}"; do
  case "$arg" in
    --local-only) DO_SERVER=false ;;
    --server-only) DO_LOCAL=false ;;
    *) die "unknown flag: $arg" ;;
  esac
done

pgrep -f "logseq/logseq --" >/dev/null 2>&1 && \
  die "Logseq is running. Close it before restoring."

# --- Verify the backup before touching anything -------------------------------

if [ -f "$SRC/SHA256SUMS" ]; then
  say "==> verifying backup manifest"
  ( cd "$SRC" && sha256sum -c SHA256SUMS --quiet ) || die "manifest verification failed; refusing to restore"
  say "    manifest OK"
else
  say "WARNING: no SHA256SUMS in backup; skipping manifest verification" >&2
fi

for db in "$SRC"/local/db.sqlite "$SRC"/local/client-ops-/db.sqlite; do
  [ -f "$db" ] || continue
  python3 - "$db" <<'PY'
import sqlite3, sys, os
p = sys.argv[1]
c = sqlite3.connect(f"file:{p}?mode=ro", uri=True, timeout=20)
r = c.execute("pragma integrity_check").fetchone()[0]
c.close()
if r != "ok":
    raise SystemExit(f"integrity check failed for {p}: {r}")
print(f"    {os.path.basename(os.path.dirname(p)) or '.'}/{os.path.basename(p)} integrity=ok")
PY
done

# --- Safety copy of current state --------------------------------------------

STAMP="$(date +%Y%m%d-%H%M%S)"
SAFETY="$SAFETY_ROOT/pre-restore-$STAMP"
mkdir -p "$SAFETY"

say "==> safety copy of current state: $SAFETY"
if [ -d "$GRAPH_DIR" ]; then
  mkdir -p "$SAFETY/local"
  for db in db.sqlite client-ops-/db.sqlite; do
    [ -f "$GRAPH_DIR/$db" ] || continue
    mkdir -p "$SAFETY/local/$(dirname "$db")"
    python3 - "$GRAPH_DIR/$db" "$SAFETY/local/$db" <<'PY'
import sqlite3, sys, os
src, dst = sys.argv[1], sys.argv[2]
if os.path.exists(dst):
    os.remove(dst)
s = sqlite3.connect(f"file:{src}?mode=ro", uri=True, timeout=30)
d = sqlite3.connect(dst)
s.backup(d); d.close(); s.close()
PY
  done
fi
if [ "$DO_SERVER" = true ] && docker inspect "$CONTAINER" >/dev/null 2>&1; then
  mkdir -p "$SAFETY/server"
  docker cp "$CONTAINER:/app/data/." "$SAFETY/server/" || true
fi

# --- Restore -----------------------------------------------------------------

if [ "$DO_LOCAL" = true ]; then
  say "==> restoring local graph databases"
  for db in db.sqlite client-ops-/db.sqlite search/db.sqlite; do
    src="$SRC/local/$db"
    [ -f "$src" ] || { say "    skip $db (not in backup)"; continue; }
    dst="$GRAPH_DIR/$db"
    mkdir -p "$(dirname "$dst")"
    # Remove WAL companions: a stale -wal next to a replaced main file is what
    # produces "database disk image is malformed" after a restore.
    rm -f "$dst-wal" "$dst-shm"
    cp "$src" "$dst"
    say "    restored $db ($(stat -c%s "$dst" | numfmt --to=iec))"
  done
fi

if [ "$DO_SERVER" = true ]; then
  if [ -d "$SRC/server" ] && docker inspect "$CONTAINER" >/dev/null 2>&1; then
    say "==> restoring db-sync server volume"
    docker stop "$CONTAINER" >/dev/null
    docker run --rm --user 0:0 -v sync_sync_data:/data \
      -v "$SRC/server":/backup --entrypoint sh logseq-selfhost-sync:local \
      -c "rm -rf /data/* && cp -a /backup/. /data/ && chown -R 999:999 /data"
    docker start "$CONTAINER" >/dev/null
    say "    server restored and restarted"
  else
    say "WARNING: server payload missing or container absent; skipped" >&2
  fi
fi

say ""
say "Restore complete from $SRC"
say "Safety copy of the pre-restore state: $SAFETY"
say "Start Logseq and confirm the graph opens before relying on it."
