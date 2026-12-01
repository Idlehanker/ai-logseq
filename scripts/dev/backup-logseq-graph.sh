#!/usr/bin/env bash
# Weekly backup for the Logseq db-graph production data.
#
# Backs up three things:
#   1. the local graph databases (WAL-safe, via SQLite's online backup API)
#   2. the client-ops database (sync state; needed to resume sync after restore)
#   3. the self-hosted db-sync server volume
#
# Run with the Logseq desktop app CLOSED. The script refuses to run otherwise,
# because a running app holds long-lived write transactions and the SQLite
# backup API blocks behind them.
set -euo pipefail

GRAPH="${GRAPH:-LogseqMemo}"
GRAPH_DIR="${LOGBASE:-$HOME/logseq}/graphs/$GRAPH"
BACKUP_ROOT="${BACKUP_ROOT:-$HOME/logseq/backups}"
CONTAINER="${CONTAINER:-logseq-selfhost-sync}"
KEEP="${KEEP:-8}"
STAMP="$(date +%Y%m%d-%H%M%S)"
DEST="$BACKUP_ROOT/$STAMP"

say() { printf '%s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# --- Preconditions -----------------------------------------------------------

pgrep -f "logseq/logseq --" >/dev/null 2>&1 && \
  die "Logseq is running. Close it first: the SQLite backup API blocks on its write transactions."

[ -d "$GRAPH_DIR" ] || die "Graph directory not found: $GRAPH_DIR"

[ -f "$GRAPH_DIR/db.sqlite" ] || die "Missing graph database: $GRAPH_DIR/db.sqlite"

mkdir -p "$DEST"

# --- 1. Local graph databases -------------------------------------------------
# Copying db.sqlite with cp is wrong under WAL: uncommitted-to-main-file pages
# live in -wal and would be lost. Use the online backup API, which produces a
# consistent single-file snapshot and checkpoints WAL for us.

say "==> backing up local graph databases"
for db in db.sqlite client-ops-/db.sqlite search/db.sqlite; do
  src="$GRAPH_DIR/$db"
  [ -f "$src" ] || continue
  out="$DEST/local/$(dirname "$db")"
  mkdir -p "$out"
  python3 - "$src" "$out/$(basename "$db")" <<'PY'
import sqlite3, sys, os
src, dst = sys.argv[1], sys.argv[2]
if os.path.exists(dst):
    os.remove(dst)
s = sqlite3.connect(f"file:{src}?mode=ro", uri=True, timeout=30)
d = sqlite3.connect(dst)
s.backup(d)
d.close(); s.close()
# Verify rather than assume
c = sqlite3.connect(dst)
ok = c.execute("pragma integrity_check").fetchone()[0]
c.close()
if ok != "ok":
    raise SystemExit(f"integrity check failed for {dst}: {ok}")
print(f"    {os.path.basename(src):12s} -> {os.path.getsize(dst):>12,d} bytes  integrity=ok")
PY
done

# --- 2. Graph metadata --------------------------------------------------------
say "==> recording graph metadata"
{
  printf 'graph=%s\n' "$GRAPH"
  printf 'graph_dir=%s\n' "$GRAPH_DIR"
  printf 'backup_at=%s\n' "$STAMP"
  printf 'host=%s\n' "$(hostname)"
  printf 'logseq_version=%s\n' "$(grep -hoE '[0-9]+\.[0-9]+\.[0-9]+' \
      "$(dirname "$GRAPH_DIR")"/../version 2>/dev/null | head -1 || echo unknown)"
} > "$DEST/METADATA.txt"

# --- 3. Server volume ---------------------------------------------------------
# The server copy is the recovery path when the local graph is damaged, so it is
# backed up separately instead of being treated as derived data.

if docker inspect "$CONTAINER" >/dev/null 2>&1; then
  say "==> backing up db-sync server volume"
  mkdir -p "$DEST/server"
  docker cp "$CONTAINER:/app/data/." "$DEST/server/"
  say "    server payload: $(du -sh "$DEST/server" | cut -f1)"
else
  say "WARNING: container $CONTAINER not found; skipping server backup" >&2
fi

# --- 4. Manifest --------------------------------------------------------------

( cd "$DEST" && find . -type f ! -name SHA256SUMS -print0 \
    | sort -z | xargs -0 sha256sum > SHA256SUMS )

say "==> manifest written: $(wc -l < "$DEST/SHA256SUMS") files"

# --- 5. Retention -------------------------------------------------------------
# Keep the newest $KEEP backups; the copy is only rotated after a new one is
# complete and verified, so a failed run never reduces the retained history.

if [ "$(ls -1d "$BACKUP_ROOT"/*/ 2>/dev/null | wc -l)" -gt "$KEEP" ]; then
  say "==> pruning backups beyond the newest $KEEP"
  ls -1dt "$BACKUP_ROOT"/*/ | tail -n +$((KEEP + 1)) | while read -r old; do
    say "    removing $old"
    rm -rf "$old"
  done
fi

say ""
say "Backup complete: $DEST"
say "Total size: $(du -sh "$DEST" | cut -f1)"
