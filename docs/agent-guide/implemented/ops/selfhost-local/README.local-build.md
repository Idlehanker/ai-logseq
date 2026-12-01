# Local-Build Sync Image (with uncommitted Logseq changes)

The published `images/sync/Dockerfile` clones a pinned upstream ref from
`github.com/logseq/logseq`. That cannot include local, uncommitted fixes, so this
variant builds the db-sync node adapter from an **external checkout** supplied as
the build context.

Use it only for testing local changes; the published image remains authoritative.

## Prerequisites

A Logseq checkout containing the changes, with the adapter already compiled:

```bash
cd /path/to/logseq/deps/db-sync
pnpm install --frozen-lockfile --ignore-workspace
npx shadow-cljs release db-sync-node      # produces worker/dist/node-adapter.js
```

Compiling outside the image is deliberate: fetching the Clojure git dependencies
inside the container fails on restricted networks (GnuTLS errors from
`github.com/logseq/*`).

## Build

`LOGSEQ_CHECKOUT` must point at the repository root of that checkout.

```bash
cd /path/to/logseq-selfhost
LOGSEQ_CHECKOUT=/path/to/logseq/deps/../ \
  docker build \
    -f images/sync/Dockerfile.local \
    -t logseq-selfhost-sync:local \
    "$LOGSEQ_CHECKOUT"
```

Note `--pull=false` may be needed on slow networks; the base images are public.

## Run

The local image uses `node:24-bookworm-slim` with a `nonroot` user at **UID 999**,
whereas the published distroless image uses UID 65532. Reusing an existing
`sync_data` volume therefore needs a one-time ownership fix, otherwise asset
writes fail with `EACCES`:

```bash
docker run --rm --user 0:0 -v sync_sync_data:/data \
  --entrypoint sh logseq-selfhost-sync:local -c 'chown -R 999:999 /data'
```

Then start it the same way as the published image, keeping the existing volume
and environment:

```bash
docker compose -f images/sync/docker-compose.yml up -d
```

or manually:

```bash
docker run -d --name logseq-selfhost-sync --restart unless-stopped \
  -v sync_sync_data:/app/data \
  -p 127.0.0.1:8787:8787 \
  -e DB_SYNC_PORT=8787 -e DB_SYNC_DATA_DIR=/app/data \
  -e DB_SYNC_STORAGE_DRIVER=sqlite -e DB_SYNC_ASSETS_DRIVER=filesystem \
  -e DB_SYNC_LOG_LEVEL=info \
  logseq-selfhost-sync:local
```

## Rollback

The published container should be kept while testing:

```bash
docker stop logseq-selfhost-sync
docker rename logseq-selfhost-sync logseq-selfhost-sync-local
docker start logseq-selfhost-sync-published   # the preserved container
```

## Caveats

- The image ships `worker/dist/node-adapter.js` from the checkout instead of
  recompiling, so **rebuild the adapter after every source change**. A stale
  `worker/dist` silently ships old code.
- `.dockerignore` at the checkout root must not exclude `deps/db-sync/src`,
  `deps/*`, `resources`, or `worker/dist`.
- No `LOGSEQ_REF` arg is honoured here; the checkout's working tree is the source
  of truth, including uncommitted edits.
