# Building desktop artifacts with GitHub Actions instead of locally

When a desktop package cannot be reliably produced on the working machine, build
it in this repository's release workflow instead of assembling it by hand. This
document records why that is the default here, how the workflow is structured,
and the specific local blockers that made it necessary.

## The rule

**Do not hand-assemble a release artifact locally when the local toolchain is
incomplete.** Add or reuse a job in
`.github/workflows/build-windows-installer.yml` and let the runner produce the
package. Local builds are for iteration; releases come from CI.

The reason is not convenience. A package assembled locally from a partially
built tree can ship stale or mismatched bundles, and the failure mode is silent
(see "Version mismatch" below).

## Why local packaging is unreliable here

The deb and Windows payloads both derive from `static/`, which requires files
this machine cannot build:

| Required for | File | Local blocker |
| --- | --- | --- |
| desktop payload | `static/logseq-cli.js` | produced by `dune build @bundle` in `cli/`; **no OCaml/opam installed** |
| `cli/dist` rule | `vite` invoked via `sh -c` | the dune rule shells out through POSIX `sh`, absent on Windows runners |
| webpack bundles | `static/js/*-bundle.js` | buildable locally, but must match the same build as the rest |

`desktop:prepare-runtime-js` aborts with
`missing required source file: static/logseq-cli.js` when the CLI bundle is
absent, so the deb cannot be packaged from a local build at all.

## Workflow structure

Three jobs, sharing one payload so both installers come from identical inputs:

```
build-static      (ubuntu-22.04)
  ├─ gulp:build, cljs:release, opam exec -- cli:release, webpack-app-build
  ├─ verifies static/logseq-cli.js exists
  └─ uploads artifact "static"

build-linux-deb   (ubuntu-22.04)   needs: [build-static]
  ├─ downloads "static"
  ├─ electron-builder --linux deb
  └─ uploads Logseq-linux-amd64-<version>.deb to the release tag

build-windows     (windows-latest) needs: [build-static]
  ├─ downloads "static"
  ├─ electron-builder --win nsis --x64
  └─ uploads Logseq-win-x64-<version>-nsis.exe to the release tag
```

`build-static` is the single source of truth for the payload, so the two
installers cannot drift apart.

### Why `cli:release` runs on Linux, not Windows

`cli/dist/dune` contains:

```lisp
(run sh -c "out=\"$PWD/dist\"; cd ... && exec .../node_modules/.bin/vite build ...")
```

That `sh -c` fails on `windows-latest` with
`Rule failed to generate the following targets`. Building the static payload on
Ubuntu and shipping it as an artifact avoids the problem entirely, and is what
the signed `build-desktop-release.yml` does too.

### Why `opam exec` needs an explicit pnpm path

`opam exec` resets `PATH`, so `opam exec -- pnpm cli:release` fails with
`Command not found 'pnpm'`. Resolve the binary first:

```bash
$pnpm = (Get-Command pnpm).Source     # pwsh
opam exec -- $pnpm cli:release
```

### Why the packaging jobs need a checkout

`static/package.json` links a workspace package from a relative path:

```json
"@logseq/graph-lifecycle": "file:../deps/graph-lifecycle"
```

Downloading only the `static` artifact leaves `../deps` missing and
`pnpm install` fails with `ERR_PNPM_LINKED_PKG_DIR_NOT_FOUND`. Check out the
source tree **before** downloading the payload; the download then overwrites the
checked-out `static/`.

## Version mismatch: the failure this prevents

Desktop bundles embed a revision string from `goog-define REVISION`, injected at
compile time via `shadow.hooks/build-metadata-hook`. If the three runtime
artifacts are built at different times or working-tree states, the versions
disagree and the app refuses to load the graph:

```
db-worker-node revision still does not match after restart
:expected-revision "0e51bc5d1f"
:actual-revision   "0e51bc5d1f-dirty"
```

Symptoms seen when this happened: the graph list is empty, opening a graph fails
with `Couldn't download the graph`, and every sync attempt errors. Nothing about
the visible feature was wrong — the bundles simply disagreed.

Always build **all** targets together, and verify before deploying:

```bash
for f in static/js/main.js static/electron.js dist/db-worker-node.js; do
  printf '%-28s ' "$f"; grep -aoE '"[0-9a-f]{10}(-dirty)?"' "$f" | head -1
done
```

All three lines must be identical.

The same applies to `js/main.js` and `js/code-editor.js` inside `app.asar`: they
share module symbols and must come from one build, or the editor throws
`TypeError: $APP.Rc is not a function` at runtime.

## Deploying a CI artifact back to a local install

To run a CI-built package locally, replace the bundles together — never one at a
time. For a `.deb`:

```bash
sudo dpkg -i Logseq-linux-amd64-<version>.deb
```

For a hand deployment into an existing install, copy every runtime bundle from
the same build into `resources/app.asar`, then verify the revision strings match
as shown above before launching.

## Triggering

```bash
gh workflow run build-windows-installer.yml \
  --repo <owner>/<repo> --ref master \
  -f git-ref=master -f release-tag=v<version>-patch
```

The `release-tag` input creates the release as a prerelease when absent and
overwrites existing assets on re-run, so the workflow is safe to repeat.

Watch it:

```bash
gh run list --repo <owner>/<repo> --workflow build-windows-installer.yml --limit 1
gh run view <run-id> --repo <owner>/<repo> --json status,conclusion,jobs
```

## Verified on this machine

`v2.0.4-patch` was built entirely by this workflow after local packaging was
found impossible:

```
Logseq-linux-amd64-2.0.4.deb        154,949,684 bytes
Logseq-win-x64-2.0.4-nsis.exe       156,778,351 bytes
```

Both produced from one `build-static` payload in a single run
(`gh run 46596661858`, conclusion `success`).
