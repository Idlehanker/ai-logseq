# db-sync backend operations guide and playbook

Single source of truth for operating the self-hosted Logseq db-sync server on
this machine. Everything here uses the `docker` CLI directly; no orchestration
stack is involved.

> **Do not look for `~/logseq-selfhost`.** That directory was removed on
> 2026-12-01 because it misled operators into believing it held the service
> code. It never did. Its only unique files are archived in
> [`selfhost-local/`](selfhost-local/README.md). The section
> [Where the code lives](#where-the-code-lives) explains the real layout.

## Table of contents

1. [Where the code lives](#where-the-code-lives)
2. [What runs where](#what-runs-where)
3. [Daily checks](#daily-checks)
4. [Restart, recreate, and stop](#restart-recreate-and-stop)
5. [Rebuilding the image](#rebuilding-the-image)
6. [Where the volume data physically lives](#where-the-volume-data-physically-lives)
7. [Inspecting data](#inspecting-data)
8. [Backup and restore](#backup-and-restore)
9. [Playbook: sync is stuck or another device shows an empty graph](#playbook-sync-is-stuck-or-another-device-shows-an-empty-graph)
10. [Playbook: full graph re-upload](#playbook-full-graph-re-upload)
11. [Playbook: remove a graph from the server](#playbook-remove-a-graph-from-the-server)
12. [Playbook: volume permission denied](#playbook-volume-permission-denied)
13. [Failure signatures](#failure-signatures)
14. [Quick reference](#quick-reference)

## Where the code lives

The service code lives in a **Logseq git worktree**, not in any directory named
`logseq-selfhost`.

```
/home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda   <- service code
  deps/db-sync/worker/dist/node-adapter.js                      <- what the image runs
```

`Dockerfile.local` (archived in [`selfhost-local/`](selfhost-local/README.md))
begins with `COPY . /src`, which copies the **build context root**. The image
then takes `/src/deps/db-sync/{package.json,pnpm-lock.yaml,node_modules,worker}`
from that context. Whatever directory you pass as the build context is the
source of the served code.

Confirm which build is deployed by comparing the adapter checksum, never by
trusting timestamps or directory names:

```bash
# inside the running image
docker run --rm --entrypoint sh logseq-selfhost-sync:local \
  -c "sha256sum /app/worker/dist/node-adapter.js"

# the build-context copy
sha256sum /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync/worker/dist/node-adapter.js
```

Equal output means the image carries that worktree's code. Differing output
means the image is stale and must be rebuilt.

At the time of writing both were
`8068398c2128194575733849ece037690c1f55aef2a020006b5defdcd8049176`, which is how
the deployment was traced back to the worktree rather than to any
`logseq-selfhost` clone.

There is no `docker-compose.yml` in play. An earlier clone carried one that
pulled the GHCR image with `read_only: true`, `cap_drop: [ALL]` and
`no-new-privileges`; the actual container matches none of that and has no
`com.docker.compose.*` labels. Do not assume `docker compose up` reproduces this
deployment.

## What runs where

| Piece | Value |
| --- | --- |
| Container name | `logseq-selfhost-sync` |
| Image | `logseq-selfhost-sync:local` |
| Dockerfile | archived at [`selfhost-local/Dockerfile.local`](selfhost-local/Dockerfile.local) |
| Build context | the Logseq worktree (see above) |
| Data volume | `sync_sync_data` → `/app/data` |
| Container created | `2026-11-29T13:22:45Z` |
| Restart policy | `unless-stopped` |
| Port bindings | `127.0.0.1:8787`, `100.102.229.82:8787` |
| Log rotation | `max-size=20m`, `max-file=2` |
| Volume size | ~220 MB |

The container serves loopback and the Tailscale address
`100.102.229.82`. The client reaches it as
`DB_SYNC_BASE_URL=http://100.102.229.82:8787`, which is also what
`Settings → Advanced → Sync Server URL` shows.

### Container environment

Reproduce the complete set when recreating the container. A missing Cognito
variable prevents sync authentication.

```
DB_SYNC_BASE_URL=http://100.102.229.82:8787
DB_SYNC_PORT=8787
DB_SYNC_DATA_DIR=/app/data
DB_SYNC_STORAGE_DRIVER=sqlite
DB_SYNC_ASSETS_DRIVER=filesystem
DB_SYNC_LOG_LEVEL=info
COGNITO_CLIENT_ID=69cs1lgme7p8kbgld8n5kseii6
COGNITO_ISSUER=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8
COGNITO_JWKS_URL=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8/.well-known/jwks.json
GHCR_OWNER=yshalsager
```

## Daily checks

```bash
docker ps --filter name=logseq-selfhost-sync                    # status
docker logs --tail 50 logseq-selfhost-sync                      # recent log
curl -sS http://127.0.0.1:8787/health                           # {"ok":true}
docker logs --since 1h logseq-selfhost-sync 2>&1 \
  | grep -E "transact-failed|sanitize-tx-failed"                # only failures
```

A healthy start logs `Logseq sync listening on port 8787`.

## Restart, recreate, and stop

```bash
docker restart logseq-selfhost-sync     # reload binary, keep env and volume
docker stop logseq-selfhost-sync
```

Restart never touches `/app/data`. Changing any `-e` value or port requires
recreating the container, because those live only in the `docker run` flags:

```bash
docker stop logseq-selfhost-sync
docker rm logseq-selfhost-sync

docker run -d --name logseq-selfhost-sync --restart unless-stopped \
  --log-opt max-size=20m --log-opt max-file=2 \
  -v sync_sync_data:/app/data \
  -p 100.102.229.82:8787:8787 -p 127.0.0.1:8787:8787 \
  -e DB_SYNC_PORT=8787 \
  -e DB_SYNC_DATA_DIR=/app/data \
  -e DB_SYNC_STORAGE_DRIVER=sqlite \
  -e DB_SYNC_ASSETS_DRIVER=filesystem \
  -e DB_SYNC_LOG_LEVEL=info \
  -e DB_SYNC_BASE_URL=http://100.102.229.82:8787 \
  -e COGNITO_CLIENT_ID=69cs1lgme7p8kbgld8n5kseii6 \
  -e COGNITO_ISSUER=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8 \
  -e COGNITO_JWKS_URL=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8/.well-known/jwks.json \
  -e GHCR_OWNER=yshalsager \
  logseq-selfhost-sync:local
```

## Rebuilding the image

The adapter is compiled **outside** the image. In-container `git` fetches of the
Clojure dependencies fail on this network with `GnuTLS recv error (-110)` from
`github.com/logseq/cljs-time`, so `worker/dist` is shipped via the build
context.

```bash
# 1. Compile the adapter from the Logseq worktree
cd /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync
rm -rf .shadow-cljs/builds/db-sync-node
npx shadow-cljs release db-sync-node

# 2. Build. -f may point anywhere; the last argument is the build context and
#    it must be the worktree, because `COPY . /src` copies that context.
docker build --pull=false \
  -f /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/docs/agent-guide/implemented/ops/selfhost-local/Dockerfile.local \
  -t logseq-selfhost-sync:local \
  /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda
```

The Dockerfile location does not affect what gets copied: `COPY . /src` is
relative to the build context, not to the Dockerfile. Keeping the Dockerfile in
this docs tree is therefore safe. Verify the result before deploying:

```bash
docker run --rm --entrypoint sh logseq-selfhost-sync:local \
  -c "sha256sum /app/worker/dist/node-adapter.js"
sha256sum /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync/worker/dist/node-adapter.js
```

Then recreate the container from the new image.

### Why each step is mandatory

| Step | Reason |
| --- | --- |
| Compile outside the image | in-container Clojure dep fetches fail on this network |
| `rm -rf .shadow-cljs/builds/db-sync-node` | the incremental compiler otherwise reports `0 compiled` and ships stale code |
| `--pull=false` | Docker Hub metadata requests time out on this network |
| Clean stale context files | the context is the whole checkout, so leftover probe files under `deps/db-sync/worker/dist` end up in the image; keep them in `.dockerignore` |
| Verify checksum after building | proves the deployed image actually carries the intended code |

## Where the volume data physically lives

The volume argument names a Docker volume, not a host directory, and the name in
a compose file is not necessarily the volume's real name. Know the whole chain
before moving, copying, or deleting anything.

### The chain

```
compose.yaml      - sync_data:/app/data
                        |
compose resolves  key sync_data  ->  volume sync_sync_data
                        |
Docker volume     Driver=local, Mountpoint=/var/lib/docker/volumes/sync_sync_data/_data
                        |
host disk         /dev/sda2  (same partition as /)
```

**Real host path:**

```
/var/lib/docker/volumes/sync_sync_data/_data
```

`sync_data` in the compose file is only a **key**. Compose names volumes
`<project>_<key>`, so project `sync` plus key `sync_data` produces
`sync_sync_data`. That is why the argument and the on-disk directory differ.

### Prove it rather than assume it

Read the mountpoint from Docker:

```bash
docker volume inspect sync_sync_data --format '{{.Mountpoint}}'
docker info --format 'DockerRootDir={{.DockerRootDir}} Driver={{.Driver}}'
```

Confirm the named volume and the host path are the *same* file. Equal inodes
mean one physical file; a copy would differ:

```bash
docker run --rm \
  -v sync_sync_data:/volA:ro \
  -v /var/lib/docker/volumes/sync_sync_data/_data:/volB:ro \
  --entrypoint sh logseq-selfhost-sync:local -c '
    stat -c "volA inode=%i dev=%d" /volA/index.sqlite
    stat -c "volB inode=%i dev=%d" /volB/index.sqlite'
```

Recorded when this was verified:

```
volA inode=5277885 dev=2050
volB inode=5277885 dev=2050
```

Content hashes matched on both sides as well:

```
6732c0f56f90455dcc064256b9a14c83  graphs/c378b2c5-.../db.sqlite
2bd34e40172db7c5cb9c931e99537218  graphs/1971e3ef-.../db.sqlite
efed2666c14e9ff84174ae0c14da2301  index.sqlite
```

### Why `ls` on that path fails

`/var/lib/docker` is `root:root` mode `700`, so an ordinary user gets
`Permission denied`. That is expected, not evidence of a missing volume.

```bash
# Reads fine, but never write here: new files become root-owned and the service
# (UID 999) then fails with EACCES
sudo ls -la /var/lib/docker/volumes/sync_sync_data/_data

# Preferred: inspect through a container, no sudo and no ownership risk
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c "ls -la /data"

# Or through the running service
docker exec logseq-selfhost-sync ls /app/data
```

### Consequences worth remembering

- The data sits on the **host** side of `overlayfs`, not in the container layer,
  so removing and recreating the container never touches it.
- `docker compose down` keeps the volume. `docker compose down -v` and
  `docker volume rm sync_sync_data` **destroy every graph**; neither appears in
  any procedure in this guide.
- `docker cp logseq-selfhost-sync:/app/data/.` in the backup procedure reads this
  same host directory, so the backup is byte-equivalent to the path above.
- Anything that copies the host path directly must preserve ownership `999:999`,
  or the service will refuse to write.

## Inspecting data

`/app/data` holds `index.sqlite`, `graphs/<graph-id>/db.sqlite`, and `assets/`.
Mount the volume into a throwaway container; no need to stop the service.

```bash
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c "ls -la /data; ls /data/graphs"
```

For SQLite, copy the data out first so the service keeps writing without lock
contention:

```bash
mkdir -p /tmp/sync-inspect
docker cp logseq-selfhost-sync:/app/data/. /tmp/sync-inspect/
python3 - <<'PY'
import sqlite3, glob
for g in glob.glob('/tmp/sync-inspect/graphs/*'):
    db = sqlite3.connect(g + '/db.sqlite')
    print(g, 'kvs rows:', db.execute('select count(*) from kvs').fetchone()[0])
    print('  sync_meta:', list(db.execute('select key,value from sync_meta')))
PY
```

Interpretation:

- `sync_meta` holds `t` (server transaction counter) and `checksum`. A `t` that
  stops rising while the client reports pending changes means batches are being
  **rejected**, not merely queued.
- `kvs` row count is the real measure of whether a graph transferred. An
  almost-empty graph means the initial upload never completed, no matter what
  `t` says.

## Backup and restore

```bash
BK=~/logseq/safe-backups/sync-$(date +%Y%m%d-%H%M%S)
mkdir -p "$BK"
docker cp logseq-selfhost-sync:/app/data/. "$BK/"
du -sh "$BK"
```

Restore into a stopped service:

```bash
docker stop logseq-selfhost-sync
docker run --rm --user 0:0 -v sync_sync_data:/data \
  -v "$BK":/backup --entrypoint sh logseq-selfhost-sync:local \
  -c "rm -rf /data/* && cp -a /backup/. /data/"
docker start logseq-selfhost-sync
```

## Playbook: sync is stuck or another device shows an empty graph

**Tell the signature apart first.** These are different faults:

| Observation | Meaning |
| --- | --- |
| `t` rising, health ok, client pending stable | normal operation |
| `t` frozen, client pending flat, `transact-failed` repeating | batches rejected; find the reason in the log |
| `t` frozen, client pending **growing** | each retry queues another row; the loop is self-feeding |
| other device syncs but shows an empty graph | server `kvs` count is near zero; the initial upload never landed |

Diagnose:

```bash
# 1. Is the server actually receiving anything?
docker logs --since 30m logseq-selfhost-sync 2>&1 \
  | grep -E "apply-large-tx-entry-start|apply-large-tx-entry-done|apply-large-tx-entry-failed" \
  | tail -20

# 2. How much data does the server hold?
mkdir -p /tmp/sync-inspect
docker cp logseq-selfhost-sync:/app/data/. /tmp/sync-inspect/
python3 - <<'PY'
import sqlite3, glob
for g in glob.glob('/tmp/sync-inspect/graphs/*'):
    db = sqlite3.connect(g + '/db.sqlite')
    print(g, 'kvs:', db.execute('select count(*) from kvs').fetchone()[0],
          't:', db.execute("select value from sync_meta where key='t'").fetchone())
PY
```

Decide:

- **`kvs` rows plausible (tens of thousands) and `t` advancing** — the server is
  fine; the problem is client-side or a single bad batch. Read
  `transact-failed` details and fix the transaction, not the server.
- **`kvs` rows in the hundreds and the client graph is large** — the initial
  upload never completed. Go to [full graph re-upload](#playbook-full-graph-re-upload).

Never delete the server graph just because sync is slow. Deleting is only
correct when the server copy is worthless relative to the local graph.

## Playbook: full graph re-upload

Use when the server holds a shell of the graph (a few hundred `kvs` rows for a
graph with tens of thousands locally) and incremental sync keeps failing.

**Preconditions — do not skip any:**

1. The local graph is complete and opens normally.
2. You accept that server-side state is discarded.
3. A backup exists (both local graph and server volume).

```bash
# Back up first
BK=~/logseq/safe-backups/pre-upload-$(date +%Y%m%d-%H%M%S)
mkdir -p "$BK"
docker cp logseq-selfhost-sync:/app/data/. "$BK/server-data/"
# also back up the local graph dir, e.g. ~/logseq/graphs/<Graph>/

# 1. Stop the service so nothing writes during the edit
docker stop logseq-selfhost-sync

# 2. Delete the graph directory and its assets
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c \
  "rm -rf /data/graphs/<graph-id> /data/assets/<graph-id>"

# 3. Drop the registry rows, otherwise the client still sees the graph
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint node logseq-selfhost-sync:local -e "
const D=require('/app/node_modules/better-sqlite3');
const db=new D('/data/index.sqlite');
db.prepare('delete from graph_members where graph_id=?').run('<graph-id>');
db.prepare('delete from graphs where graph_id=?').run('<graph-id>');
console.log('graphs now:', db.prepare('select count(*) c from graphs').get());
"

docker start logseq-selfhost-sync
```

Then trigger the upload from the client. The desktop UI may not expose the
button for a graph already marked remote, so call the worker API directly:

```bash
# find the worker port from the graph-local log
P=$(grep -a "db-worker-node-ready" ~/logseq/graphs/<Graph>/db-worker-node-*.log \
    | tail -1 | grep -oE "port [0-9]+" | awk '{print $2}')

curl -sS -X POST "http://127.0.0.1:$P/v1/invoke" \
  -H 'content-type: application/json' \
  -d '{"method":"thread-api/db-sync-upload-graph","args":["logseq_db_<Graph>"]}'
```

The upload sends kvs rows in batches of 500, so it takes minutes and the HTTP
call blocks until done. Expect a timeout on the client side while the transfer
continues; watch progress in the graph-local `db-worker-node-*.log`:

```bash
grep -a "upload-kvs-batch" ~/logseq/graphs/<Graph>/db-worker-node-*.log | tail -3
```

Verify completion by `kvs` row count and matching checksum, not by the absence
of errors.

## Playbook: remove a graph from the server

Destructive, and only correct when the local graph is intact and you intend to
re-upload. Same commands as steps 1–3 of the re-upload playbook.

## Playbook: volume permission denied

The image runs as UID/GID `999`. Writing into the volume as root, or moving data
between images on different bases, produces `EACCES /app/data/...`. Fix
ownership without changing the service user:

```bash
docker run --rm --entrypoint sh logseq-selfhost-sync:local -c "id"   # confirm UID
docker stop logseq-selfhost-sync
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c "chown -R 999:999 /data"
docker start logseq-selfhost-sync
```

## Failure signatures

| Log line | Meaning |
| --- | --- |
| `Logseq sync listening on port 8787` | normal start |
| `apply-large-tx-entry-start` with no matching done/failed | batch in flight; large batches take minutes |
| `apply-large-tx-entry-failed` | Datascript rejected the batch; see the paired `transact-failed` |
| `sanitize-tx-failed` | invalid before reaching Datascript |
| `transact-failed` with `:error-count` | validation errors; the count is the number of rejected entities |
| `Nothing found for entity id [...]` | the batch references an entity the server never received |
| `Tempids used only as value in transaction` | a value was sent as a bare string where a lookup ref or tempid was required |
| `EACCES /app/data/...` | volume ownership mismatch |

## Quick reference

```bash
docker ps --filter name=logseq-selfhost-sync          # status
docker logs --tail 50 logseq-selfhost-sync            # recent log
docker restart logseq-selfhost-sync                   # restart
docker stop logseq-selfhost-sync                      # stop
docker volume inspect sync_sync_data                  # volume location
curl -sS http://127.0.0.1:8787/health                 # {"ok":true}
```

## Related documents

- [`selfhost-local/README.md`](selfhost-local/README.md) — archived build files
  and the restore procedure
- [`../bugfix/2026-11-29-sync-stall-retracted-ident-reference.md`](../bugfix/2026-11-29-sync-stall-retracted-ident-reference.md)
  — the sync stall root cause and the fixes
- [`../bugfix/2026-11-30-desktop-code-block-blank.md`](../bugfix/2026-11-30-desktop-code-block-blank.md)
  — desktop code-block rendering
