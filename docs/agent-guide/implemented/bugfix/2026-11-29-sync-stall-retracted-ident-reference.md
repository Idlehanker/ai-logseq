# Sync Stall: Retracted `:db/ident` Referenced Later In The Same Transaction

## Problem

A db-sync client stalls permanently while uploading one large local transaction. The worker log repeats the same chunk forever:

```
large-upload-request-chunk {tx-id "f36e30b0-…", :start 11, :end 356703, :total 356882, :final? false}  × 77
```

and the server rejects every attempt with:

```
{:db-sync/transact-failed #error {:message "Nothing found for entity id :logseq.kv/recycle-last-gc-at"
                                  :data {:error :entity-id/missing
                                         :entity-id :logseq.kv/recycle-last-gc-at}}}
```

`local-tx` never catches `remote-tx`, so both upload and pull are blocked and the UI spinner never resolves.

## Decision

Fix the *transaction payload*, not the chunking.

The failing datoms are individually invalid. Inside one transaction the client retracts an entity's `:db/ident` and then addresses that same entity **by the ident it just retracted**:

```
idx 3277   [:db/retract :logseq.kv/recycle-last-gc-at :db/ident :logseq.kv/recycle-last-gc-at 536870922]
idx 32692  [:db/add     :logseq.kv/recycle-last-gc-at :block/updated-at 1795835745423 536870922]
idx 39561  [:db/add     :logseq.kv/recycle-last-gc-at :block/title "Recycle" 536870922]
…          (10 more datoms addressing the same entity by ident)
```

Datascript resolves a lookup ref against the db state as the transaction is applied. Once `:db/ident` is retracted, every later reference fails with `:entity-id/missing`. This reproduces in isolation with datascript alone — no server, no sqlite, no chunking.

`normalize/sort-datoms` makes it deterministic by hoisting property datoms (`:db/ident` → sort key `0`) to the front, so the retract always lands ahead of every reference.

The same defect also splits the entity in two: the datoms addressed by ident and the datoms addressed by numeric eid become separate entities on the receiving side.

## Alternatives considered

### Raise or remove the chunk size limit / upload the transaction whole

Rejected. The payload is 36 MB / 356,882 datoms. Parsing and applying it as one request exhausts the worker heap (observed `heap-used ≈ 950 MB` with a 4 GB limit) and the server's own transit parsing. Chunking must stay.

### Make chunking entity-closure aware

Rejected as the fix for *this* bug: it does not help. Grouping by entity (`e`) already tries to keep an entity in one chunk, but on the real payload `merge-ranges` coalesces 40,244 per-entity ranges into a **single** range spanning 355,015 datoms — the whole transaction. Entity datoms are interleaved throughout, so closure-aware grouping would produce exactly one chunk again.

### Drop the transaction / mark it failed

Rejected. It discards 314 pending local operations the user has not synced.

## Acceptance criteria

- A transaction that retracts `:db/ident` and later addresses the entity by that ident is repaired before normalization, so it commits on a peer.
- Repair must not change the entity's identity: it remains the same entity, same uuid, same attributes.
- Re-running the real 356,882-datom payload applies cleanly on a peer whose db contains that entity.
- Existing `:db-sync` and `tx-sanitize` suites stay green.

## Consequences

Repairing at `tx-sanitize`/`normalize` fixes the producing client *and* every already-persisted stuck queue, since pending rows are re-normalized on replay. No protocol change, no migration, no server change.

The producing path in `worker/pipeline.cljs` (`revert-disallowed-changes`) should also stop emitting the retract, otherwise the repair is a safety net rather than the primary fix.

## Questions

None outstanding. The user authorised the toolchain work and asked for the verification gaps to be closed first.

## Investigation and reproduction

### Toolchain

The worktree had no `bb`, `java`, or `node_modules`. Built a user-local toolchain (no sudo): Temurin JDK 21, babashka 1.12.210, Clojure CLI 1.12.3.1577, Node 22 LTS. Reproduce with `scripts/dev/agent-toolchain-setup.sh`.

`better-sqlite3` 12.9.0 has no prebuilt binary for Node 26 and this machine has no C compiler, so Node 22 LTS is required for the sqlite-backed suites.

Baseline on unmodified `master`: `node static/tests.js --namespace frontend.worker.db-sync-test` → **242 tests, 2255 assertions, 8 failures, 11 errors**, all in property/ident rebase paths, pre-existing and unrelated. `logseq.db-sync.tx-sanitize-test` → 9 tests, 31 assertions, 0 failures.

### Reading the real payload

`client_ops` id 6 (`f36e30b0-…`) holds 36,668,591 bytes of transit. Decoded: 356,882 datoms (356,701 five-tuples, 181 retract-entity tuples).

`sort-datoms` puts `:db/ident` first, so the retract is at position 0 of the 12 datoms touching the entity — ahead of all 11 later references.

### Minimal reproduction (datascript only)

```clojure
(def conn (d/create-conn {:db/ident {:db/unique :db.unique/identity}}))
(d/transact! conn [{:db/ident :logseq.kv/recycle-last-gc-at :kv/value 111}])
(d/transact! conn [[:db/retract :logseq.kv/recycle-last-gc-at :db/ident :logseq.kv/recycle-last-gc-at]
                   [:db/add :logseq.kv/recycle-last-gc-at :block/title "Recycle"]])
;; => ex-info "Nothing found for entity id :logseq.kv/recycle-last-gc-at"
;;    {:error :entity-id/missing, :entity-id :logseq.kv/recycle-last-gc-at}
```

Same ops addressed by numeric eid commit fine; the retract alone commits fine; only *retract-then-reference-by-ident* fails.

### Confirmation on the real datoms

Applying the 12 real datoms in stored order fails with the exact server error. Replaying the same datoms with the ident retract moved last commits. Dropping the retract commits.

### Chunking hypothesis: disproved

The 500-item server chunk limit is **not** involved. `reduce-ordered-tx-chunks` leaves that client chunk as a single 356,692-item sub-chunk because grouping already merged everything. Closure violations across sub-chunk boundaries: 0.

### Origin

`worker/pipeline.cljs` `revert-disallowed-changes` emits `[[:db/retract v :db/ident] …]` when a built-in page is used as a tag (`:block/tags`). `v` is the Recycle page, which also carries the `:logseq.kv/recycle-last-gc-at` kv datoms, so the retract and the subsequent attribute writes target one entity addressed two different ways.

## Diagnostics added

The stall could not be diagnosed from either log, which is why it took this long
to identify:

- **Server** logged `(log/error :db-sync/transact-failed e)` with the raw error object, which glogi renders as `transact-failed [object Object]`. It now logs `:error (error-log-facts e)` — a vector of `{:message … :data …}` for *each* cause in the chain — plus the batch envelope (`:t-before`, `:t-after`, `:tx-count`, `:successful-tx-ids`, `:failed-tx-id`) and, per entry, `:tx-id`, `:outliner-op`, `:tx-count`.
- **Client** had zero `tx-rejected` log lines despite rejecting every upload: `handle-tx-reject!` only called `rtc-log`, which is UI state, then `fail-fast`. It now logs `:db-sync/tx-rejected` with the reason, `success-tx-ids`, `failed-tx-id`, `:error-detail`, `:inflight` and `:retryable` before failing fast.

A rejected upload now names the failing entity (e.g. `:entity-id :logseq.kv/recycle-last-gc-at`) and the offending `:tx-id` in both logs.

`error-log-facts` follows both `ex-cause` (`ex-info` chains) and native `js/Error.cause`, bounded to 8 levels so a cyclic cause graph terminates. Without the native `.cause` branch the chain stopped at the wrapper: for `outer.cause = inner`, `ex-cause` returns nil and only `[{:message "tx entry apply failed"}]` was recorded.

Verified against the compiled server module: `error_log_facts` and `tx_entry_log_facts` are exported, and emitting through glogi produced the flattened facts rather than an opaque object.

## Recovery applied to the stalled graph

Two payloads in `client_ops` row 6 (`f36e30b0-…`) carried the defect:

- `normalized_tx_data` (356,882 datoms): 4 ident-retracts, of which `:logseq.kv/graph-rtc-e2ee?` and `:logseq.kv/recycle-last-gc-at` were followed by later references. Moving the 4 retracts to the end made the whole payload apply.
- `reversed_tx_data` (401,789 datoms): 5 kv-style ident-retracts with later references (11 for `:logseq.kv/recycle-last-gc-at`). Untouched, the rollback path would have kept failing. Only those 5 datoms were moved; all 4,255 other `:db/ident` retracts keyed by `[:block/uuid …]` were left in place.

Both payloads were patched in place (multiset preserved, verified by decoding and comparing frequencies), with backups at `~/logseq/safe-backups/recover-20261129-111926/`.

## Regression coverage

- `logseq.db-sync.transact-log-facts-test`: `error-log-facts` records every level of the cause chain including the failing `:entity-id`, and `tx-entry-log-facts` identifies the batch entry.
- `logseq.db-sync.normalize-test`: a tx that retracts `:db/ident` and later references the entity by ident keeps the retract last and applies, preserving title, created-at and kv value while still clearing the ident.
- `frontend.worker.db-sync-test`: full suite unchanged vs baseline (242 tests / 2255 assertions; the same 19 pre-existing property/ident rebase failures before and after).
