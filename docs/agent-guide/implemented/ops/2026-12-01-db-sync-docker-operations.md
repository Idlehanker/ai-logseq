# Maintaining the db-sync backend with Docker CLI

Operational guide for the self-hosted Logseq db-sync server that runs as a
single Docker container on this machine. Every command here is a `docker` CLI
invocation; no orchestration stack is involved.

## What runs where

| Piece | Value |
| --- | --- |
| Container name | `logseq-selfhost-sync` |
| Image | `logseq-selfhost-sync:local` |
| Dockerfile | `~/logseq-selfhost/images/sync/Dockerfile.local` |
| **Build context** | **the Logseq git worktree, not `~/logseq-selfhost`** |
| Data volume | `sync_sync_data` → `/app/data` |
| Listen port | `8787` |
| Log rotation | `max-size=20m`, `max-file=2` |

### Where the served code actually lives

`~/logseq-selfhost` is **only** a container definition. It does not contain the
server code that the image runs. `Dockerfile.local` starts with `COPY . /src`,
which copies the *build context root*, and the image then takes
`/src/deps/db-sync/{package.json,pnpm-lock.yaml,node_modules,worker}` from it.

The running image was built with the Logseq worktree as that context:

```
docker build -f images/sync/Dockerfile.local \
  -t logseq-selfhost-sync:local \
  /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda
```

So every code change that reaches the service comes from the worktree, never
from `~/logseq-selfhost`. Confirm which build is deployed by comparing the
adapter checksum instead of trusting timestamps:

```bash
# checksum inside the image
docker run --rm --entrypoint sh logseq-selfhost-sync:local \
  -c "sha256sum /app/worker/dist/node-adapter.js"

# checksum of the build-context copy
sha256sum /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync/worker/dist/node-adapter.js
```

Equal checksums mean the running image carries that worktree's code. When they
differ, the image is stale and must be rebuilt with the commands below.

### The compose file is not what runs here

`~/logseq-selfhost/images/sync/docker-compose.yml` pulls
`ghcr.io/${GHCR_OWNER}/logseq-selfhost-sync:${IMAGE_TAG}`, applies
`read_only: true`, `cap_drop: [ALL]`, and `no-new-privileges`. The container on
this machine matches none of that: it uses the local `:local` image, carries no
`com.docker.compose.*` labels, and runs with `ReadonlyRootfs=false` and an empty
`CapDrop`. It was started with a direct `docker run`, so the compose file is
reference material only — do not assume `docker compose up` reproduces this
deployment.

The container serves both the loopback and the Tailscale address:

```
-p 100.102.229.82:8787:8787 -p 127.0.0.1:8787:8787
```

The client reaches it as `DB_SYNC_BASE_URL=http://100.102.229.82:8787`, which is
also what `Settings → Advanced → Sync Server URL` shows.

## Container environment

These are the values the running container was started with. Reproduce the full
set when recreating it; a missing Cognito variable stops sync from
authenticating.

```
DB_SYNC_BASE_URL=http://100.102.229.82:8787
DB_SYNC_PORT=8787
DB_SYNC_DATA_DIR=/app/data
DB_SYNC_STORAGE_DRIVER=sqlite
DB_SYNC_ASSETS_DRIVER=filesystem
DB_SYNC_LOG_LEVEL=info
COGNITO_CLIENT_ID=<client id>
COGNITO_ISSUER=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8
COGNITO_JWKS_URL=https://cognito-idp.us-east-1.amazonaws.com/us-east-1_dtagLnju8/.well-known/jwks.json
GHCR_OWNER=yshalsager
```

## Daily checks

```bash
# Is it up?
docker ps --filter name=logseq-selfhost-sync

# Recent log lines, tail only
docker logs --tail 50 logseq-selfhost-sync

# Only failures
docker logs --since 1h logseq-selfhost-sync 2>&1 | grep -E "transact-failed|sanitize-tx-failed"

# Health probe
curl -sS http://127.0.0.1:8787/health
```

A healthy server logs `Logseq sync listening on port 8787` on start and, during
client sync, `apply-large-tx-entry-start` followed by successful batches.

## Restarting

```bash
docker restart logseq-selfhost-sync
```

Restart does not touch `/app/data`. Use it after changing only environment-free
state; if you need new or changed `-e` values, recreate the container instead
(see below).

## Recreating the container

The container is defined only by its `docker run` flags, so changing any of them
requires removing and recreating it. The named volume preserves all data.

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

docker ps --filter name=logseq-selfhost-sync
```

## Rebuilding the image

The adapter is compiled **outside** the image, from the Logseq checkout, and
`worker/dist` is shipped through the build context. In-container `git` fetches
of the Clojure deps fail on this network, so do not try to build the adapter
inside Docker.

```bash
# 1. Compile the node adapter from the Logseq checkout
cd /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync
rm -rf .shadow-cljs/builds/db-sync-node
npx shadow-cljs release db-sync-node

# 2. Build the image, with the Logseq checkout as build context
cd ~/logseq-selfhost
docker build --pull=false \
  -f images/sync/Dockerfile.local \
  -t logseq-selfhost-sync:local \
  /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda
```

`--pull=false` avoids Docker Hub metadata timeouts that occur on this network.

Deleting `.shadow-cljs/builds/db-sync-node` first matters: the incremental
compiler silently reports `0 compiled` and skips edits otherwise.

Then recreate the container from the new image using the `docker run` above.

### Cleaning stale build leftovers first

The build context is the whole Logseq checkout, so any stale artifact under it
ends up in the image. If a previous probe or experiment produced files in
`deps/db-sync/worker/dist`, delete them and keep them in `.dockerignore` before
building; otherwise the image silently ships old code.

## Reading the data

`/app/data` holds the server state. Inspect it by mounting the volume into a
throwaway container rather than stopping the service.

```bash
# Layout: index.sqlite, graphs/<graph-id>/db.sqlite, assets/
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c "ls -la /data"

# Graph contents
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c \
  "ls /data/graphs"
```

For SQLite queries, copy the data out and query the copy, so the service keeps
writing without lock contention:

```bash
mkdir -p /tmp/sync-inspect
docker cp logseq-selfhost-sync:/app/data/. /tmp/sync-inspect/
python3 - <<'PY'
import sqlite3, glob
for g in glob.glob('/tmp/sync-inspect/graphs/*'):
    db = sqlite3.connect(g + '/db.sqlite')
    print(g, 'kvs rows:', db.execute('select count(*) from kvs').fetchone()[0])
PY
```

Interpretation notes:

- `sync_meta` holds `t` (server transaction counter) and `checksum`. A `t` that
  stops increasing while the client reports pending changes means batches are
  being rejected, not merely queued.
- `kvs` row count is the real measure of whether a graph actually transferred.
  An almost-empty graph means the initial upload never completed.

## Backups

Back up by copying the volume contents while the service is running; SQLite is
in WAL mode and `docker cp` produces a consistent-enough snapshot for recovery.

```bash
BK=~/logseq/safe-backups/sync-$(date +%Y%m%d-%H%M%S)
mkdir -p "$BK"
docker cp logseq-selfhost-sync:/app/data/. "$BK/"
du -sh "$BK"
```

Restore by copying back into a stopped service:

```bash
docker stop logseq-selfhost-sync
docker run --rm --user 0:0 -v sync_sync_data:/data \
  -v "$BK":/backup --entrypoint sh logseq-selfhost-sync:local \
  -c "rm -rf /data/* && cp -a /backup/. /data/"
docker start logseq-selfhost-sync
```

## Ownership caveat

The image runs as a non-root user. If you ever move data between images built on
different bases, or write into the volume as root, the service can fail with
`EACCES /app/data/...`. Fix ownership without changing the service user:

```bash
docker stop logseq-selfhost-sync
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c "chown -R 999:999 /data"
docker start logseq-selfhost-sync
```

The current `logseq-selfhost-sync:local` image runs as UID/GID `999`. Verify
before relying on the number, since a different base image changes it:

```bash
docker run --rm --entrypoint sh logseq-selfhost-sync:local -c "id"
```

## Logs

Log rotation is configured on the container, so the json log cannot grow without
bound. Read logs only through `docker logs`; the files under
`/var/lib/docker/containers/.../*-json.log` are root-owned and are not a
supported interface here.

```bash
docker logs --since 30m --timestamps logseq-selfhost-sync | tail -40
```

## Removing a graph from the server

Destructive. Only do this when the local graph is intact and you intend to
re-upload it.

```bash
# Stop the service so nothing writes during the edit
docker stop logseq-selfhost-sync

docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c \
  "rm -rf /data/graphs/<graph-id> /data/assets/<graph-id>"

# Drop the registry rows too, otherwise the client still sees the graph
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

After removing the server graph, the client re-uploads with a full snapshot
rather than incremental transactions. Trigger it with
`thread-api/db-sync-upload-graph` as described in
`docs/agent-guide/implemented/bugfix/2026-11-29-sync-stall-retracted-ident-reference.md`.

## Failure signatures

| Log line | Meaning |
| --- | --- |
| `apply-large-tx-entry-start` with no matching success line | batch is being retried and rejected |
| `sanitize-tx-failed` | the transaction is invalid before it reaches Datascript |
| `transact-failed` with `:error-count` | Datascript validation rejected the batch |
| `Nothing found for entity id [...]` | the batch references an entity the server never received |
| `EACCES /app/data/...` | volume ownership mismatch, see the ownership caveat |
| `Logseq sync listening on port 8787` | normal start line |

## Quick reference

```bash
docker ps --filter name=logseq-selfhost-sync     # status
docker logs --tail 50 logseq-selfhost-sync       # recent log
docker restart logseq-selfhost-sync              # restart
docker stop logseq-selfhost-sync                 # stop
docker volume inspect sync_sync_data             # volume location
curl -sS http://127.0.0.1:8787/health           # health
```
