# Background Work Throughput Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Importing a store takes minutes instead of an hour, one client's import does not delay another's, and idle clients cost almost nothing.

**Architecture:** First remove work: no SHACL validation of Bel records it does not describe, one read of the facts and one commit per 100 operations, no full re-evaluation of unchanged stores every minute. Then split the single background thread: journal delivery, invitations and marketplace work run apart, and marketplace work runs per connection, concurrently and in turns. The RDF store itself stays one file store with one writer.

**Tech Stack:** Clojure, Bel, RDF4J NativeStore/ShaclSail, Malli, Kaocha, JDK virtual threads.

**Spec:** This document; the measurements below replace a separate design. No board slice changes: the same events are recorded for the same operations, so no new product behavior.

## Measurements (2026-12-17)

Production, v0.5.18, first load of one store: about 20–25 operations a minute, one of four cores busy, 1,349 Ozon warehouses.

Local benchmark, native store on disk with force-sync, 1,350 warehouses, 16 listings:

| What | Result |
| --- | --- |
| One operation, one client in the store | 142–185 ms: 34–39 % SHACL, 30–36 % reading warehouses, 22–25 % rest of the commit |
| One operation, 9 other clients in the store | 644 ms, 82 % SHACL |
| The same without SHACL validation | 95 ms alone, 101 ms with 9 other clients |
| 100 operations: facts once, one commit, no SHACL | 182 + 5 + 148 ms |
| Two clients in parallel, with SHACL | 99 of 100 commands fail with `:conflict` |
| 1, 2, 4 clients in parallel, without SHACL | no conflicts, the same 10.6 commands/s in total |
| Reading one connection's facts to find work | 225–316 ms, for every connection every minute |
| Extra index `cpos` | no effect; not part of this plan |

Consequences:

1. Parallel writing gains nothing while there is one RDF store. Throughput comes from larger commits; parallelism is for waiting on Ozon and for fairness.
2. SHACL must go first: with it, parallel work fails, and every client slows every other.
3. The minute sweep is the nearest limit. Four processors at about 0.25 s per connection fill one thread at roughly 60 connections locally, and sooner on the production server. Only operation intake was measured; the other three are assumed similar.

## Global Constraints

- The installed semantic package (`resources/inventory`) and its checksum check do not change. No data migration; the previous release must be able to open the store.
- Events, their order within one operation, and entry ids stay as they are. Nothing is accepted automatically.
- One operation that cannot be evaluated never stops the others.
- A member's edited entry is never overwritten (source conflict, as today).
- No HTTP call inside a store transaction. Pacing stays per Ozon Client-Id.
- Never `:reload-all`; REPL-first. Malli maps stay open.
- Deploy only on the user's word.

## Decision: Bel records skip SHACL

Approved by the product owner on 2026-12-17.

Skipping SHACL for Bel transactions narrows "validate candidate graphs before acceptance" (`docs/architecture.md`). Today the shapes describe only `urn:tover:inventory-v1:` resources, and no code in `src` writes any. The one shape that touches Bel records, `t:DisjointTypes`, can never fail for them: no Bel type is declared disjoint. Recommended: skip it per transaction, keep the package installed. Business rules stay where they run today, in command decisions and Malli schemas.

## Review Focus

1. **A member edits an entry while its batch is being proposed:** the edit wins, the rest of the batch is saved. Test in Task 3.
2. **One broken operation in a batch of 100:** 99 are saved, the broken one is logged once by id. Test in Task 3.
3. **A change that marks no connection** (a renamed warehouse, a new default warehouse, a restart): pending rows still follow it. Tests in Task 4.
4. **Ozon hangs for one client:** other clients, journal delivery and invitations continue. Test in Tasks 5 and 6.
5. **Shutdown during a batch:** the process stops within 30 seconds, and the work resumes after a restart without duplicates. Test in Task 5.

---

## Stage A: remove work

### Task 1: Repeatable benchmark

**Files:**
- Create: `test/tover/marketplace/throughput_test.clj`

**Interfaces:**
- Produces: `(seed-client! repo n {:keys [operations warehouses]})`, a connected workspace number `n`, and `^:perf` tests printing ms per operation alone and with 9 other clients, operations/s for 1, 2 and 4 clients, and ms of one idle scan of 100 connections. Later tasks add their number here.

- [ ] **Step 1:** Write the `^:perf` tests on top of `operations-test/setup!`, on a native store with force-sync.
- [ ] **Step 2:** Run `clojure -M:dev:test --profile :perf --focus tover.marketplace.throughput-test`. Expected: PASS, figures close to the table above. Note that the suite is instrumented; compare runs with each other only.
- [ ] **Step 3:** Commit `test(marketplace): measure background throughput`.

### Task 2: Bel transactions skip SHACL validation

**Files:**
- Modify: `src/bel_rdf/core.clj` (`TransactionOptions`, `with-transaction`)
- Modify: `src/bel_rdf/adapter.clj` (`transact`, `RdfStore`, `store`)
- Modify: `src/tover/app.clj` (both systems), `test/tover/support.clj`
- Modify: `docs/architecture.md`
- Test: `test/tover/shared/rdf_test.clj`

**Interfaces:**
- Produces: `with-transaction` accepts `:validate? boolean`, default `true`. `(adapter/store {:repo … :graphs … :guard … :validate? false})`. False begins the transaction with `ShaclSail$TransactionSettings$ValidationApproach/Disabled`.

- [ ] **Step 1: Failing tests**
  - `a-bel-commit-is-not-validated`: with `:validate? false`, a transaction adding an `t:InventoryEntry` without `t:kind` commits; with the default it fails as today.
  - `no-bel-model-is-described-by-the-shapes`: for every model in `bel/operations`, its type and field IRIs are no target class, target predicate or path of `shapes.ttl`. This test fails on the day someone writes a shape for a Bel model, and tells them to turn validation back on.
- [ ] **Step 2:** Run the file. Expected: FAIL, unknown option `:validate?`.
- [ ] **Step 3:** Implement; pass `:validate? false` from `tover.app` and `support/bel-system`.
- [ ] **Step 4:** Run the full suite, then the benchmark. Expected: PASS; with 9 other clients one operation costs at most 1.2 times as much as alone.
- [ ] **Step 5:** Commit `perf(bel): records the shapes do not describe skip validation`.

### Task 3: Propose operations in batches

**Files:**
- Modify: `src/tover/marketplace/operations/model.clj`
- Test: `test/tover/marketplace/operations_test.clj`

**Interfaces:**
- Produces: command `::propose-imported-operations`, input `[:map [:connection-id :string] [:operations [:vector {:min 1 :max 100} ProposeImportedOperation]]]`. Facts are `load-facts` for the connection, read once inside the transaction.
- The processor handler keeps one request per item; an item now holds up to 100 operations of one connection. Withdrawals stay single commands. `propose-imported-operation` stays.
- Each operation keeps the revisions intake read, so the derived command id changes when anything does.

- [ ] **Step 1: Failing tests**
  - `a-batch-saves-what-single-commands-save`: 5 operations (sale, return, supply, one without a date, one with an unknown listing) give the same events through the batch as through five single commands, ignoring time and event ids.
  - `an-operation-changed-since-intake-is-left-out`: a member saves one entry after intake read it; the batch saves the others and leaves that entry as the member saved it.
  - `one-broken-operation-does-not-stop-its-batch`: unreadable `:lines` on one of three; two entries are saved, one `::operation-skipped` is logged.
  - `intake-asks-in-batches-of-100`: 250 operations give requests of 100, 100 and 50, in source operation order.
  - `a-repeated-batch-changes-nothing`.
- [ ] **Step 2:** Run `--focus tover.marketplace.operations-test`. Expected: FAIL, unknown command.
- [ ] **Step 3:** Implement. Stale, refused and unreadable operations are left out; each operation's events are checked against their schemas before they join the batch. `:not-permitted` and `:connection-paused` refuse the whole batch.
- [ ] **Step 4:** Run the suite and the benchmark. Expected: PASS; at least 20 times more operations per second than in Task 1.
- [ ] **Step 5:** Commit `perf(marketplace): propose imported operations in batches`.

### Task 4: Unchanged stores are not re-read every minute

**Files:**
- Modify: `src/tover/marketplace/sync/model.clj` (`take-dirty!`, `::mark-dirty`, `workspace-ids`, `workspace-connections`, `::runs-to-fetch`, `::due-connections`)
- Modify: the four `*-to-propose` coeffects (`operations/model.clj`, `operations/corrections.clj`, `moves/model.clj`, `openings/model.clj`)
- Modify: commands whose changes the facts read and that mark nothing today, listed by Step 1
- Test: `test/tover/marketplace/sync_test.clj` and each consumer's test

**Interfaces:**
- Produces: `(sync/connection-rows system) -> [[workspace-id connection] …]`, every connection of every workspace read in one transaction, replacing the per-workspace loops.
- Produces: effect `::mark-workspace-dirty {:workspace-id …}`, marking all connections of a workspace.
- `take-dirty!` returns marked connections, plus at most 10 not looked at for the longest time per call, each at least an hour after its last look; all connections after a restart, spread the same way.

- [ ] **Step 1:** For every model the four fact loaders read, list the commands that write it and whether they mark the connection. Put the list in the commit message. Known gap: catalogue, warehouse and currency commands mark nothing and rely on the minute sweep.
- [ ] **Step 2: Failing tests**
  - `a-renamed-warehouse-reaches-pending-rows`, `a-new-default-warehouse-fills-pending-rows`: one worker round after the change, without a sweep.
  - `an-idle-connection-is-read-once-an-hour`: 60 rounds a minute apart load the facts of an unchanged connection once.
  - `after-a-restart-every-connection-is-looked-at`: 25 connections, all evaluated after 3 rounds.
- [ ] **Step 3:** Run the files. Expected: FAIL.
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** Run the suite and the benchmark. Expected: PASS; one idle scan of 100 connections under 100 ms.
- [ ] **Step 6:** Commit `perf(marketplace): evaluate a store when something changed`.

**Stage A as built (2026-12-17)**, where it differs from the tasks above:

- Task 2: `:validate? false` opens the store's transactions on NativeStore below the SHACL layer, not with a setting per transaction. The layer reads "is the store empty" as each transaction begins, so any two serializable commits at the same time conflicted, whatever they wrote.
- Task 3: the connection's warehouse mapping revisions sit once on the batch. A processor's `:catch` may return several requests; a batch whose commit fails is tried operation by operation.
- Task 4: `tover.marketplace.marks`. `records/publish` marks the workspace, so every catalogue and inventory command does. A busy workspace, found work and a failed look wait a minute after the last look. Between changes the four readers load no facts and read the list of connections once a minute. The fetcher still reads that list every second, now in one transaction (56 ms for 100 connections); Stage B has to remove that before there are thousands.

| Instrumented benchmark, 1,350 warehouses | Result |
| --- | --- |
| One operation, 1 other client / 10 other clients | 2.7 ms / 2.8 ms |
| 1 / 2 / 4 clients at once | 300 / 403 / 341 operations/s, no conflicts |
| Reading the list of 100 connections | 56 ms |

**Stage A can be deployed on its own.** Compare a real first load with today's 20–25 operations a minute before starting Stage B.

---

## Stage B: clients side by side

### Task 5: Processors run in lanes

**Files:**
- Modify: `src/bel/core.clj` (`defprocessor` options), `src/bel/runtime.clj` (`run-processor!`), `src/bel/delivery.clj` (`start!`)
- Modify: `docs/bel-dsl-proposal.md` (§ Goods journal delivery)
- Test: `test/bel/processor_test.clj`; create `test/bel/delivery_test.clj`

**Interfaces:**
- `defprocessor` options gain `:lane keyword` (default: the processor's id), `:key (fn [item] any)` and `:parallel int` (default 1).
- `start!` runs journal delivery on its own scheduler and each lane on another. Within a lane, items with the same key run one at a time in order; different keys run on virtual threads, at most `:parallel` at once.
- `run-processors!` stays the synchronous single pass that tests use.

- [ ] **Step 1: Failing tests**
  - `a-slow-lane-does-not-hold-the-others`: one handler waits on a latch; another lane's item and a pending journal record are still handled.
  - `one-key-runs-in-order`, `keys-run-side-by-side`, `no-more-than-parallel-at-once`.
  - `keys-take-turns`: key A with 5 items and key B with 1 at `:parallel 1`; B's item runs second.
  - `close-stops-within-its-limit`: closing during a handler interrupts it and returns; nothing starts afterwards.
- [ ] **Step 2:** Run both files. Expected: FAIL, unknown options.
- [ ] **Step 3:** Implement with `java.util.concurrent` only.
- [ ] **Step 4:** Run the suite. Expected: PASS.
- [ ] **Step 5:** Commit `feat(bel): processors run in lanes`.

### Task 6: Marketplace work per connection

**Files:**
- Modify: the fetcher, scheduler and four intake processors; `src/tover/marketplace/sync/model.clj` (shared marks in `:dirty`, `:swept`, `:attempts`)
- Modify: `src/tover/invitations/delivery/model.clj` (own lane)
- Test: `test/tover/marketplace/sync_test.clj`, `test/tover/app_test.clj`

**Interfaces:**
- Fetching: lane `:marketplace-fetch`, key connection, `:parallel 8`. It waits on Ozon, so it gains most.
- The four intakes: one lane `:marketplace-intake`, key connection, `:parallel 2`. They write to one store, so more threads only queue.
- Invitations keep their own lane.

- [ ] **Step 1: Failing tests**
  - `a-client-waiting-for-ozon-does-not-hold-another`: client A's `:post` blocks; client B's run completes and its operations are proposed.
  - `an-invitation-is-sent-during-an-import`.
  - `two-clients-importing-do-not-conflict`: two workspaces, 200 operations each, at once; no `:conflict` reaches the log and every entry exists once.
  - `one-connection-is-never-fetched-twice-at-once`.
- [ ] **Step 2:** Run the files. Expected: FAIL.
- [ ] **Step 3:** Implement. A connection takes one batch and goes to the back of the queue.
- [ ] **Step 4:** Run the suite, the benchmark and the browser suites. Expected: PASS.
- [ ] **Step 5:** Commit `perf(marketplace): stores sync side by side`.

### Task 7: See the queue

**Files:**
- Modify: `src/bel/delivery.clj`
- Test: `test/bel/delivery_test.clj`

- [ ] **Step 1: Failing test** `a-round-is-logged`: a lane that executed anything logs `::lane-round` with `:lane`, `:executed`, `:failed`, `:waiting` and the duration; an idle round logs nothing.
- [ ] **Step 2:** Implement, run the suite. Expected: PASS.
- [ ] **Step 3:** Commit `feat(bel): log what background lanes do`.

---

## Stage C: decide by measurement, not now

Extend the benchmark to 100 and 1,000 clients with 1,000 operations each and measure import speed, page reads, memory, store size, startup and backup time. Then decide whether one store is enough or clients must be spread over several.

Batches make the daily load plausible in one store: 10,000 stores with 20 operations a day are 200,000 operations, about 2.5 a second. That is arithmetic, not a measurement, and it says nothing about 10,000 first loads, memory or page reads.

Not in this plan: several application instances, a queue service, another database.
