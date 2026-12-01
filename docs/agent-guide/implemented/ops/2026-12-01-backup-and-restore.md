# Backup and restore

Production data for the knowledge memo lives in two places, and both must be
backed up. Losing either one alone is recoverable; losing both is not.

| Location | What it holds | Size (2026-12-01) |
| --- | --- | --- |
| `~/logseq/graphs/<Graph>/db.sqlite` | the graph itself: blocks, pages, properties | 81 MB |
| `~/logseq/graphs/<Graph>/client-ops-/db.sqlite` | sync state: pending ops, local tx counter | 162 MB |
| `~/logseq/graphs/<Graph>/search/db.sqlite` | derived search index (rebuildable) |
| Docker volume `sync_sync_data` | the server copy used by other devices | 221 MB |

## Why a plain `cp` is wrong

Both SQLite databases run in **WAL mode**. Recent writes live in a separate
`-wal` file until SQLite checkpoints them into the main file. Copying only
`db.sqlite` while the app runs therefore produces a snapshot that silently omits
recent commits, and the restored graph appears to be missing recent work.

Verify the mode yourself — byte 18 of the header is `2` for WAL:

```bash
python3 -c "
with open('/home/ficus/logseq/graphs/LogseqMemo/db.sqlite','rb') as f: h=f.read(100)
print('WAL' if h[18]==2 else 'rollback journal')"
```

The two supported methods are:

1. **SQLite online backup API** (`sqlite3 .backup` or Python's
   `Connection.backup`), which reads WAL correctly and emits one consistent file.
2. **Stop Logseq first**, let it checkpoint, then copy — including the `-wal` and
   `-shm` files if any remain.

The scripts here use method 1 and additionally require Logseq to be closed, so a
backup is never taken while a long-lived write transaction is open.

## Automated weekly backup

A systemd user timer runs every Sunday at 03:00 with a random delay of up to ten
minutes.

```bash
systemctl --user status logseq-backup.timer       # when it next runs
systemctl --user list-timers logseq-backup.timer  # countdown
journalctl --user -u logseq-backup.service -n 50  # last run output
```

The service refuses to run while Logseq is open. That is reported as
`Result: exec-condition`, not as a failure, because a backup taken mid-session is
worse than a skipped one:

```bash
systemctl --user start logseq-backup.service      # manual trigger
```

### Manual run

```bash
# Close Logseq first
/home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/scripts/dev/backup-logseq-graph.sh
```

Output layout under `~/logseq/backups/<timestamp>/`:

```
local/db.sqlite                graph
local/client-ops-/db.sqlite    sync state
local/search/db.sqlite         search index
server/                        db-sync volume contents
METADATA.txt                   graph name, path, host, timestamp
SHA256SUMS                     manifest for every file
```

Each database is integrity-checked during the backup; a failing check aborts the
run rather than producing a snapshot you cannot trust. Retention keeps the newest
8 backups (override with `KEEP=12`), and pruning happens only after a new backup
is complete, so a failed run never reduces retained history.

Environment overrides: `GRAPH`, `LOGBASE`, `BACKUP_ROOT`, `CONTAINER`, `KEEP`.

## Restore

```bash
# List what is available
./scripts/dev/restore-logseq-graph.sh --list

# Full restore (local graph + server volume). Close Logseq first.
./scripts/dev/restore-logseq-graph.sh ~/logseq/backups/20261201-100038

# Local only, leaving the server untouched
./scripts/dev/restore-logseq-graph.sh ~/logseq/backups/20261201-100038 --local-only

# Server only
./scripts/dev/restore-logseq-graph.sh ~/logseq/backups/20261201-100038 --server-only
```

The restore is defensive by design:

1. Verifies `SHA256SUMS` and runs `pragma integrity_check` on every database
   **before** touching anything. A bad backup cannot damage live data.
2. Takes a safety copy of the current graph and server volume under
   `~/logseq/safe-backups/pre-restore-<timestamp>/`, so a mistaken restore is
   itself reversible.
3. Deletes the stale `-wal`/`-shm` companions before replacing a database. A
   leftover `-wal` next to a replaced main file is a common cause of
   `database disk image is malformed` after restoring.
4. For the server, stops the container, replaces `/app/data`, restores ownership
   to UID 999, and starts the container again.

After a restore, open Logseq and confirm the graph loads with its recent content
before relying on it. The scripts verify file integrity, not application-level
correctness.

### Restoring only the server

Useful when the local graph is healthy but other devices show an outdated or
empty graph. Restoring the server volume alone does not touch local data.

### Restoring only the local graph

Useful when the graph is damaged but the server copy is current. After restoring
local data, let sync reconcile: open Logseq and confirm pending changes settle.
If the restored local graph is older than the server, sync will pull the newer
server state; if it is newer, it will push.

## Verification drill

Run this quarterly. A backup that has never been restored is not a backup.

The procedure used to validate these scripts end-to-end on 2026-12-01:

```bash
# 1. Backup with the app closed
pkill -TERM -f "^/home/ficus/.local/share/logseq/logseq"; sleep 6
./scripts/dev/backup-logseq-graph.sh

# 2. Confirm manifest and per-database integrity
B=$(ls -1dt ~/logseq/backups/*/ | head -1)
( cd "$B" && sha256sum -c SHA256SUMS --quiet ) && echo "manifest OK"

# 3. Restore it back over the live data
./scripts/dev/restore-logseq-graph.sh "$B" --local-only

# 4. Confirm the application opens the restored graph
/home/ficus/.local/share/logseq/logseq --no-sandbox &
sleep 75 && pgrep -cf "logseq/logseq --"
```

Observed result: all three databases reported `integrity=ok`, the manifest
verified, the safety copy was created, and Logseq started with 11 processes
against the restored data.

## Retention and disk budget

Each backup is ~517 MB (graph 81 MB + client-ops 162 MB + search 65 MB + server
221 MB, before compression). Keeping 8 costs roughly 4 GB.

Disk was at 343 GB free when this was written, so 8 copies is comfortable. If
space becomes tight, reduce `KEEP` rather than dropping the server copy — the
server volume is the only recovery path when the local graph is corrupted.

Prune stale one-off safety copies periodically; `~/logseq/safe-backups` had
grown to 8.9 GB from ad-hoc debugging snapshots:

```bash
du -sh ~/logseq/safe-backups/*/ | sort -rh | head -10
```

## Off-machine copies

A backup on the same disk does not survive disk failure. Copy the newest backup
to another machine or the Tailscale peer weekly:

```bash
NEWEST=$(ls -1dt ~/logseq/backups/*/ | head -1)
rsync -a --info=progress2 "$NEWEST" <remote>:~/logseq-offsite/
```

Verify the off-machine copy by checking `SHA256SUMS` there, not by trusting
rsync's exit status.

## Files

| Path | Purpose |
| --- | --- |
| `scripts/dev/backup-logseq-graph.sh` | creates a verified backup |
| `scripts/dev/restore-logseq-graph.sh` | verifies and restores a backup |
| `~/.config/systemd/user/logseq-backup.service` | one-shot backup unit |
| `~/.config/systemd/user/logseq-backup.timer` | weekly schedule |
