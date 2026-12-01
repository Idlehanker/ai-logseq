# Archived local db-sync build files

These three files were the only unique assets inside `~/logseq-selfhost`, an
upstream clone (`git@github.com:yshalsager/logseq-selfhost.git`) that defined the
container for the self-hosted db-sync server on this machine. They were untracked
or uncommitted there, so deleting that directory would have lost them
permanently. They are archived here for version control.

| File | Purpose |
| --- | --- |
| `Dockerfile.local` | builds the db-sync server image from a Logseq checkout |
| `README.local-build.md` | original build/run/rollback notes |
| `mise.toml` | tool versions used by the build |

## What was never in that directory

`~/logseq-selfhost` held no server code. `Dockerfile.local` starts with
`COPY . /src`, which copies the build context root, and the image takes
`/src/deps/db-sync/{package.json,pnpm-lock.yaml,node_modules,worker}` from that
context. The deployed image was built with the Logseq worktree as its context.

Proof recorded when this was archived: `sha256sum` of
`/app/worker/dist/node-adapter.js` inside the running image matched the worktree
copy exactly, both `8068398c2128194575733849ece037690c1f55aef2a020006b5defdcd8049176`.
See `../2026-12-01-db-sync-docker-operations.md` for the verification commands.

## Restoring the ability to build

Recreate a working directory from these files plus a Logseq checkout:

```bash
mkdir -p ~/logseq-selfhost-local/images/sync
cp Dockerfile.local README.local-build.md ~/logseq-selfhost-local/images/sync/
```

The build context must still be the Logseq worktree, not the directory holding
the Dockerfile:

```bash
# 1. Compile the node adapter outside the image
cd /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda/deps/db-sync
rm -rf .shadow-cljs/builds/db-sync-node
npx shadow-cljs release db-sync-node

# 2. Build, with the checkout as context
docker build --pull=false \
  -f ~/logseq-selfhost-local/images/sync/Dockerfile.local \
  -t logseq-selfhost-sync:local \
  /home/ficus/repo/db-logseq/.agents/worktrees/dsh-3e1aae2c-beda
```

## Reasons each step is mandatory

These were learned by hitting them, not assumed.

- **Compile the adapter outside the image.** In-container `git` fetches of the
  Clojure dependencies fail on this network with
  `GnuTLS recv error (-110)` from `github.com/logseq/cljs-time`. `worker/dist`
  is therefore supplied through the build context.
- **Delete `.shadow-cljs/builds/db-sync-node` first.** The incremental compiler
  otherwise reports `0 compiled` and silently ships old code.
- **`--pull=false`.** Docker Hub metadata requests time out on this network.
- **Clean stale artifacts from the context.** The context is the whole Logseq
  checkout, so leftover probe files under `deps/db-sync/worker/dist` end up in
  the image. Keep them in `.dockerignore` and delete them before building.
- **Volume ownership.** The image runs as UID/GID `999`. Writing into the volume
  as root causes `EACCES /app/data/...`; fix with
  `docker run --rm --user 0:0 -v sync_sync_data:/data --entrypoint sh <image> -c "chown -R 999:999 /data"`.

## `compose.yaml` — reconstructed, not recovered

[`compose.yaml`](compose.yaml) is a **new** file, rebuilt from the live
container's inspected state so that a Compose workflow exists at all. It is not
the deleted clone's compose file, which described a different deployment (GHCR
image, `read_only: true`, `cap_drop: [ALL]`, `no-new-privileges`) and would have
replaced the working service with a read-only upstream container.

Two names in it are load-bearing and must not be "tidied":

| Setting | Why |
| --- | --- |
| `name: sync` | Compose names a volume `<project>_<key>`, so project `sync` plus key `sync_data` yields the existing volume `sync_sync_data`. Any other project name creates an empty volume and the service starts with no graphs. |
| `container_name: logseq-selfhost-sync` | Without it Compose names the container `sync-sync-1`, which no runbook, backup script or command in this repo refers to. |

Verified against the live container: image, restart policy, both port bindings,
log rotation, `read_only` off, and the volume resolving to `sync_sync_data`
rather than a new one.

```bash
docker compose -f compose.yaml config   # inspect the resolved configuration
docker compose -f compose.yaml up -d    # recreate from this file
```

### One-time migration: `up -d` fails against the existing container

The running container was created by `docker run`, so it carries no
`com.docker.compose.*` labels. Compose therefore does not recognise it as part
of the project and tries to create a container with the same
`container_name`, which fails:

```
Error when allocating new name: Conflict. The container name
"/logseq-selfhost-sync" is already in use
```

`docker compose ps` shows nothing, confirming Compose sees an empty project.
Migrate once, accepting a short service interruption:

```bash
docker rm -f logseq-selfhost-sync      # volume is untouched
docker compose -f compose.yaml up -d
```

After that the container carries project labels and later `up -d` calls roll it
normally. Reverting to flags means removing the container again and using the
`docker run` command from
[`../2026-12-01-db-sync-docker-operations.md`](../2026-12-01-db-sync-docker-operations.md).

### How this file was verified

Applying it to the live container was not safe to test directly, so the
configuration was validated against an isolated copy: same body with project
`synctest`, container `logseq-sync-verify`, ports `18787`, and the volume mounted
read-only so production data could not be written.

That instance returned `{"ok":true}`, listed both production graphs
(`1971e3ef…`, `c378b2c5…`) from the existing volume, and matched the production
container on all of: image, restart policy, log rotation, `read_only`, the full
13-key environment set including values, volume name and mount target.

The production container and volume hashes were unchanged afterwards.

To go back to the flag-based form, use the `docker run` command in
[`../2026-12-01-db-sync-docker-operations.md`](../2026-12-01-db-sync-docker-operations.md).

## Not archived: compose port bindings

`~/logseq-selfhost/images/sync/docker-compose.yml` carried an uncommitted
two-line change binding port 8787 on the Tailscale address
(`100.102.229.82`) in addition to loopback. It is not archived because that file
does not describe the running deployment: the container was started with a
direct `docker run`, uses the `:local` image, has no `com.docker.compose.*`
labels, and runs with `ReadonlyRootfs=false` and an empty `CapDrop`, whereas the
compose file sets `read_only`, `cap_drop: [ALL]`, and `no-new-privileges`. The
effective `docker run` flags are recorded in
`../2026-12-01-db-sync-docker-operations.md`.
