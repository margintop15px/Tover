# Ozon Stock by Cluster Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An Ozon FBO stock place in Tover is an Ozon cluster, not a single Ozon warehouse. Every supply becomes one transfer “seller warehouse → cluster”, FBO sales leave from the cluster of their warehouse, and moves between clusters are detected from stock snapshots.

**Architecture:** Clusters are recorded as external warehouses of the new type `ozon-cluster`, read from `/v1/cluster/list` in a new sync domain `clusters`, and every member Ozon warehouse is recorded as an `fbo` external warehouse carrying `:cluster-id` (one RDF triple per member, so queries can join on it). The adapter keeps stating the FBO warehouse Ozon names. Proposals resolve every FBO warehouse to its cluster through `:cluster-id`, so postings need no re-read. Supplies state the cluster themselves (`macrolocal_cluster_id`) under adapter `ozon-4`. Move detection is hybrid: a SPARQL rule (flint query run through the existing `:rdf/query` coeffect) sums Ozon's stock per cluster's Tover warehouse; balances (`valuation/replay`), comparison and pairing stay Clojure.

**Tech Stack:** Clojure, Bel models/commands, Malli, Kaocha (`clojure -M:dev:test`), nREPL (`user/start!`).

**Spec:** Claude Doc “Склад назначения поставок Ozon через кросс-докинг” (https://claude.ai/artifact/FhtMARVou4tngFkC4uTGNn) and the board slices listed under “Board changes” below. Only slices a person has set `planned` are implemented.

## Global Constraints

- Board first: implement only `planned` slices; agents set `in-progress`/`ready`, never `planned`/`reviewed`/`deployed`.
- Accepted operations keep their warehouse (`Warehouse Mapping Changed`). Nothing is accepted automatically.
- A Tover warehouse mapped from an `ozon-cluster` is mapped from no other external warehouse of any connection (the FBO exclusivity rule, carried to clusters), except the cluster's own member FBO warehouses (their old mappings, kept by the Task 5 migration).
- New Tover warehouse suggested for a cluster is named `Ozon · <cluster name>` (Ozon's name verbatim, e.g. `Ozon · Санкт-Петербург и СЗО`).
- Malli open maps; command descriptors from `defaction`; no `:reload-all`; REPL-first (`clj-nrepl-eval -p <port> "(user/start!)"`).
- Existing keys keep every domain they read today: `/v1/cluster/list` is its own domain `clusters`, never added to `warehouses`.

## Review Focus

1. **FBO warehouse in no known cluster** (cluster list not read yet, key lacks `clusters`, or a warehouse new to Ozon): the row is incomplete with `warehouse` missing, never mapped to an individual Ozon warehouse. Test in Task 3.
2. **Supply with both `storage_warehouse` and `macrolocal_cluster_id`** (direct supply): destination is the cluster; the two must agree, the cluster wins if they don't. Test in Task 2.
3. **Pending rows already showing an individual Ozon warehouse** (proposed under the old rule): re-proposed with the cluster on the next sync; an edited row becomes a conflict, as today. Test in Task 3.
4. **Accepted stock in individual-warehouse Tover warehouses** (e.g. `ХОРУГВИНО_РФЦ`): the deploy migration (Task 5) renames one per cluster into the cluster warehouse and transfers the others into it; history is not rewritten. Stock that can't be moved (warehouse in no cluster, negative balance) stays and is reported. Tests in Task 5.
5. **Two clusters mapped to one Tover warehouse** by a member's pick: rejected like the FBO rule. Test in Task 3.

---

### Task 1: Sync domain `clusters` and `ozon-cluster` observations

**Files:**
- Modify: `src/tover/marketplace/connector.clj` (`domain-calls`, `domains`)
- Modify: `src/tover/marketplace/sync/observations.clj` (`WarehouseType`, `Observation` `:cluster-id`)
- Modify: `src/tover/marketplace/sync/ozon.clj` (`step "clusters"`, `cluster-observation`)
- Modify: `src/tover/marketplace/sync/model.clj` (`ExternalWarehouse` `:cluster-id` ref to `external-warehouses`; new event `::external-warehouse-clustered {:set [:cluster-id]}` so posting observations never clear it)
- Test: `test/tover/marketplace/sync_ozon_test.clj`, `test/tover/marketplace/sync_test.clj`, `test/tover/marketplace/connector_test.clj`

**Interfaces:**
- Produces: `observations/WarehouseType` = `[:enum "fbo" "fbs" "rfbs" "supply-origin" "ozon-cluster"]`.
- Produces: `(ozon/cluster-observations row) -> [cluster-obs member-obs …]` for one `/v1/cluster/list` cluster: `{:kind "warehouse" :warehouse-type "ozon-cluster" :source-id <macrolocal_cluster_id text> :name <name>}`, then per member `{:kind "warehouse" :warehouse-type "fbo" :source-id <warehouse_id text> :name <warehouse name> :cluster-source-id <macrolocal text>}`; `[]` without `macrolocal_cluster_id`.
- Produces: `fbo` external warehouse rows carry `:cluster-id` = the cluster's external-warehouse-id (`<connection>:ozon-cluster:<macrolocal>`). A warehouse that leaves every cluster has `:cluster-id` removed on the next clusters run.

- [ ] **Step 1: Failing tests**
  - `sync_ozon_test/a-cluster-lists-the-warehouses-of-its-logistic-clusters`: row `{"id" 2 "name" "Санкт-Петербург и СЗО" "macrolocal_cluster_id" 4007 "logistic_clusters" [{"warehouses" [{"warehouse_id" 1020001 "type" "FULL_FILLMENT"} {"warehouse_id" 1020002 "type" "CROSS_DOCK"}]}]}` → cluster observation `{:warehouse-type "ozon-cluster" :source-id "4007" :name "Санкт-Петербург и СЗО"}` plus two `fbo` observations `1020001`, `1020002` with `:cluster-source-id "4007"`.
  - `sync_ozon_test/a-cluster-without-macrolocal-id-is-skipped` → `[]`.
  - `sync_ozon_test/clusters-step-reads-ozon-and-finishes` with a stubbed `request!` for `/v1/cluster/list` `{"cluster_type" "CLUSTER_TYPE_OZON"}` → one page, domain finished.
  - `connector_test/clusters-is-its-own-domain`: `(connector/domain-calls "clusters")` = `#{"/v1/cluster/list"}`; `"warehouses"` unchanged.
  - `sync_test/a-cluster-is-recorded-with-its-members`: run a clusters batch, `::sync/external-warehouses` has `<connection>:ozon-cluster:4007`, and `<connection>:fbo:1020001` has `:cluster-id` `<connection>:ozon-cluster:4007`.
  - `sync_test/a-posting-observation-keeps-the-cluster`: observe `fbo:1020001` from a posting after the clusters run → `:cluster-id` unchanged.
  - `sync_test/a-warehouse-that-left-its-cluster-loses-it`: next clusters run without `1020001` → `:cluster-id` absent.
  - `sync_test/an-existing-connection-reads-clusters`: a connection whose stored `readable-domains` predates `clusters` still runs the domain; a 403 marks it unavailable like any domain (no re-verification needed). Before implementing, read how `readable-domains` gates a run in `sync/model.clj` and pick the smallest change that passes; ledger it as a ruling.
- [ ] **Step 2: Run, expect FAIL** — `clojure -M:dev:test --focus tover.marketplace.sync-ozon-test --focus tover.marketplace.connector-test --focus tover.marketplace.sync-test`
- [ ] **Step 3: Implement.** Members = every `warehouse_id` of every `logistic_clusters[].warehouses[]`, distinct, as text. One request per run (Ozon lists ~22 clusters). Add `"clusters"` before `"supplies"` in `connector/domains` so a run reads clusters first.
- [ ] **Step 4: Run, expect PASS**; `clj-kondo --lint src dev`.
- [ ] **Step 5: Commit** `feat(marketplace): read Ozon clusters with their warehouses`

### Task 2: Supplies state their cluster (adapter `ozon-4`)

**Files:**
- Modify: `src/tover/marketplace/sync/ozon.clj` (`adapter-version` → `"ozon-4"`, `supply`)
- Test: `test/tover/marketplace/sync_ozon_test.clj`, `test/tover/marketplace/sync_test.clj`

**Interfaces:**
- Consumes: `WarehouseType` `"ozon-cluster"` (Task 1).
- Produces: a supply's `:to-warehouse` = `{:type "ozon-cluster" :id <macrolocal_cluster_id>}` when stated; else, the existing `{:type "fbo" …}` from `storage_warehouse`; completeness no longer lists `warehouse` when the cluster is stated.

- [ ] **Step 1: Failing tests**
  - `a-crossdock-supply-goes-to-its-cluster`: supply `{"storage_warehouse" nil "macrolocal_cluster_id" "4007" "is_crossdock" true}` → `:to-warehouse {:type "ozon-cluster" :id "4007"}`, `missing` has no `"warehouse"`.
  - `a-direct-supply-goes-to-its-cluster-too`: `storage_warehouse {"warehouse_id" 1020001}` and cluster `4007` → to `ozon-cluster 4007`.
  - `a-supply-without-cluster-keeps-its-storage-warehouse`: no `macrolocal_cluster_id`, storage `1020001` → to `{:type "fbo" :id "1020001"}` (resolved to a cluster in Task 3).
  - `sync_test/supplies-recorded-by-an-older-adapter-are-read-again-once` still passes with `ozon-3` as the older version.
- [ ] **Step 2: Run, expect FAIL** (focus `sync-ozon-test`, `sync-test`).
- [ ] **Step 3: Implement** in `supply`: read `macrolocal_cluster_id` from the supply, then from the order. Bump `adapter-version`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `feat(marketplace): a supply goes to its Ozon cluster`

### Task 3: Proposals resolve FBO warehouses to their cluster

**Files:**
- Modify: `src/tover/marketplace/operations/proposals.clj` (`warehouse`, `warehouse-name`, new `cluster-of`)
- Modify: `src/tover/marketplace/operations/model.clj` (facts carry external warehouses' `:cluster-id`)
- Modify: `src/tover/marketplace/provenance.clj` (exclusivity check covers `ozon-cluster`; new-warehouse name)
- Modify: `src/tover/marketplace/warehouses/model.clj` (`exclusive?` = `#{"fbo" "ozon-cluster"}`)
- Test: `test/tover/marketplace/proposals_test.clj`, `test/tover/marketplace/operations_test.clj`, `test/tover/marketplace/accepted_imports_test.clj`

**Interfaces:**
- Consumes: `fbo` external warehouses with `:cluster-id` (Task 1); supply `:to-warehouse` of type `ozon-cluster` (Task 2).
- Produces: `(proposals/cluster-of facts external-warehouse-id) -> cluster external-warehouse-id | nil` — for an `fbo` id, its `:cluster-id`; any other type is returned unchanged.
- Produces: `warehouse` resolves through `cluster-of` before the mapping lookup; an `fbo` warehouse with no cluster resolves to nil (row incomplete, `warehouse` missing).
- Produces: suggested new warehouse name `Ozon · <cluster name>`.

- [ ] **Step 1: Failing tests**
  - `proposals_test/an-fbo-sale-leaves-from-its-cluster`: sale from FBO `1020001`, cluster `4007` lists it, cluster mapped to Tover `w-spb` → line warehouse `w-spb`.
  - `proposals_test/an-fbo-warehouse-in-no-cluster-is-missing`: no cluster lists `1020001` → no warehouse, row incomplete.
  - `proposals_test/an-unmapped-cluster-suggests-a-new-ozon-warehouse`: → `:to-warehouse-name "Ozon · Санкт-Петербург и СЗО"`.
  - `operations_test/a-pending-sale-is-re-proposed-with-its-cluster`: pending row proposed with `ХОРУГВИНО_РФЦ` before clusters were read → after a clusters run it names the cluster; an edited one records a conflict.
  - `accepted_imports_test/two-clusters-cannot-share-a-tover-warehouse`: accepting a second cluster onto `w-spb` → `:already-used-for-another-ozon-warehouse`.
  - `accepted_imports_test/accepting-a-supply-creates-the-cluster-warehouse`: accepting supply → `Warehouse Registered` `Ozon · Санкт-Петербург и СЗО` + `External Warehouse Mapped` for `…:ozon-cluster:4007`; no mapping for any `fbo` warehouse.
- [ ] **Step 2: Run, expect FAIL** (focus the three namespaces).
- [ ] **Step 3: Implement.** Read `:cluster-id` from the external warehouses already in the facts. Returns (`return-warehouse` via the posting's `:from-warehouse`) go through the same `warehouse` and need no change.
- [ ] **Step 4: Run, expect PASS**; then full suite `clojure -M:dev:test > /tmp/suite.txt; tail -5 /tmp/suite.txt` → 0 failures.
- [ ] **Step 5: Commit** `feat(marketplace): Ozon FBO operations use the warehouse's cluster`

### Task 4: Move detection compares clusters (SPARQL rule + Clojure)

The rule is the join-and-sum part: Ozon's stock per listing and cluster warehouse. Balances at the snapshot (`valuation/replay`), the comparison, `last-agreeing`, pairing and the `propose-detected-move` command stay Clojure. The rule writes nothing; its rows feed the existing comparison.

**Files:**
- Create: `src/tover/marketplace/moves/cluster_stock.clj` (the rule as a flint query and its runner)
- Modify: `src/tover/marketplace/moves/model.clj` (`load-facts` reads the rule's rows; `item-rows` uses them instead of `places`/`stated`)
- Test: `test/tover/marketplace/moves/cluster_stock_test.clj`, `test/tover/marketplace/moves_test.clj`

**Interfaces:**
- Consumes: `fbo` external warehouses with `:cluster-id` (Task 1); confirmed cluster warehouse mappings; `::sync/source-stock` figures of retained passes; `bel-rdf.adapter/vocabulary` for predicate IRIs; the `:rdf/query` coeffect (`bel-rdf.adapter`, workspace graph, 15 s limit, `:select`/`:where`/`:group-by` only).
- Produces: `(cluster-stock/query connection-id) -> flint form` and `(cluster-stock/rows context connection-id run-ids) -> [{:run-id :external-product-id :warehouse-id <tover id or nil> :present int}]`, one row per run, listing and cluster Tover warehouse; `:warehouse-id` nil groups Ozon stock in an FBO warehouse with no cluster or an unmapped cluster.
- Produces: `Facts` key `:cluster-figures` (those rows) replacing `:figures`/`:figure-index` in move detection; `places` is gone.

Rule, in words (the flint form follows it): for each `source-stock` S of the connection with `fulfilment-type "fbo"` and run in `run-ids`; S's external warehouse W; OPTIONAL { W `cluster-id` C . mapping M of C, `state "confirmed"`, `warehouse-id` T }; GROUP BY run, listing, T; SUM(present). Predicates come from `adapter/vocabulary` of each model and are passed as IRIs in the form, never written by hand, so a field rename breaks at compile time of the form rather than silently. `present` of 0 rows are summed like any other (they make a warehouse "held" only when > 0, decided in Clojure).

- [ ] **Step 1: Failing rule tests** (`cluster_stock_test`, in-memory RDF store from `tover.fixtures`, records written through the models' events)
  - `members-of-one-cluster-are-summed`: present 6 at `1020001`, 4 at `1020002`, both in 4007 mapped to `w-spb` → one row `{:warehouse-id "w-spb" :present 10}`.
  - `an-fbo-warehouse-in-no-cluster-groups-as-nil`: present 3 at `1020009` without `:cluster-id` → row with `:warehouse-id nil`, 3.
  - `an-unmapped-cluster-groups-as-nil`: cluster 4039 not mapped → `nil`.
  - `seller-stock-is-not-counted`: `fulfilment-type "fbs"` → no row.
  - `another-connection-is-not-counted`.
  - `only-the-asked-runs-are-read`.
- [ ] **Step 2: Run, expect FAIL** (`--focus tover.marketplace.moves.cluster-stock-test`).
- [ ] **Step 3: Implement** `query` and `rows` (via `runtime/coeffect :rdf/query`).
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Failing comparison tests** (`moves_test`, pure `Facts` with `:cluster-figures`)
  - `a-move-between-clusters-is-proposed`: Ozon 10 at `w-spb`, 0 at `w-msk`; Tover 10 at `w-msk` → pending `move:` transfer `w-msk → w-spb`, 10.
  - `a-move-inside-a-cluster-proposes-nothing`: rule rows unchanged between passes while members shift → no difference.
  - `stock-in-no-cluster-blocks-the-item`: a row with `:warehouse-id nil` and present > 0 → item not compared (today's "every held warehouse matched" rule).
  - `an-individual-ozon-warehouse-is-not-compared`: Tover balance at a warehouse mapped only from an `fbo` id → not in differences.
  - Existing `moves_test` cases pass after their figures are restated as rule rows.
- [ ] **Step 6: Run, expect FAIL**, then implement `item-rows` over `:cluster-figures` (asked listings still filter in Clojure via `pass :asked`), `load-facts` calls `rows` once for all retained runs.
- [ ] **Step 7: Run, expect PASS**; full suite; `clojure -M:fmt check`; `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj`.
- [ ] **Step 8: Speed check** at the REPL on a copy of production-sized data (or the dev store after a real sync): time `load-facts` before and after; ledger the numbers. More than 2× slower than today, or a query near the 15 s limit, is a finding to fix before merge (first suspect: the OPTIONAL join; split it into two queries).
- [ ] **Step 9: Commit** `feat(marketplace): detect Ozon moves between clusters with a SPARQL rule`

### Task 5: Deploy migration puts accepted stock in cluster warehouses

Runs once per Ozon connection at deploy, after the first sync that read `clusters`. Accepted records are never rewritten. Decided 2026-12-15: per cluster, one existing Tover warehouse is renamed and linked to the cluster (its history and stock stay as they are); any other Tover warehouse of the same cluster is emptied into it by Transfers.

**Files:**
- Create: `src/tover/marketplace/warehouses/clusters_migration.clj`
- Modify: `src/tover/marketplace/warehouses/model.clj` (exclusivity: a cluster's Tover warehouse may also be the target of its own members' FBO mappings)
- Modify: `dev/user.clj` (REPL entry point), `deployment/README.md` (run step)
- Test: `test/tover/marketplace/warehouses/clusters_migration_test.clj`

**Interfaces:**
- Consumes: `fbo` external warehouses with `:cluster-id` (Task 1); FBO and cluster mappings; Tover balances by warehouse; `catalogues.warehouses/update-warehouse`; `acceptance/accept-reviewed-inventory-changes`.
- Produces: `(migration-plan facts) -> {:keep [{:cluster c :warehouse w :name "Ozon · <cluster>"}] :transfers [{:from w :to w :lines [{:item-id :quantity}]}] :skipped [{:warehouse w :reason kw}]}` (pure) and `(migrate! context connection-id) -> {:renamed n :transfers n :skipped [...]}`.

Rules, per cluster C (Tover warehouses mapped from `fbo` warehouses whose `:cluster-id` is C):
- C already mapped to a Tover warehouse: that one is kept; every other one is emptied into it.
- Otherwise the kept warehouse is the one holding the largest total positive quantity (fewest transfer lines), ties by name. It is renamed `Ozon · <cluster name>` (`Warehouse Updated`) and linked to C (`External Warehouse Mapped`). Its old FBO mappings stay; they resolve to the same warehouse.
- No Tover warehouse in C: nothing to do; the cluster's warehouse is created by the first accepted operation as in Task 3.
- Every other warehouse W of C: one accepted Transfer W → kept, lines = every item with balance > 0, full balance. Actor `connector:<connection id>`, date = run time, note `Перенос в кластер`. W keeps its mappings, is not archived; a person archives it when empty.
- Skipped, reported, nothing written: an FBO warehouse with no `:cluster-id` (`:no-cluster`); an item with balance < 0 (`:negative`, its other items still move); a Tover warehouse mapped from Ozon warehouses of two clusters (`:two-clusters`, nothing renamed or moved for it).
- Idempotent: a second run finds the cluster mapped, kept warehouse named, other balances zero, and writes nothing.
- Rename runs as a command (`update-warehouse`), transfers as one acceptance; the migration never edits records.

- [ ] **Step 1: Failing tests** (pure `migration-plan`, then `migrate!` against the in-memory fixture store)
  - `a-single-warehouse-is-renamed-and-linked`: `w-khorugvino` holds 7, its FBO warehouse is in 4039, 4039 unmapped → `w-khorugvino` renamed `Ozon · Москва, МО и Дальние регионы`, mapped from 4039; no transfer; its accepted records unchanged.
  - `the-largest-warehouse-is-kept-the-rest-transfer`: `w-khorugvino` 7, `w-desenovskoe` 3, both in 4039 → `w-khorugvino` kept and renamed; transfer `w-desenovskoe → w-khorugvino`, 3.
  - `an-already-mapped-cluster-keeps-its-warehouse`: 4039 mapped to `w-msk` → `w-khorugvino` and `w-desenovskoe` both transfer into `w-msk`; nothing renamed.
  - `a-warehouse-in-no-cluster-is-skipped` → `:no-cluster`.
  - `a-negative-balance-is-skipped` → line absent, `:negative`.
  - `a-warehouse-of-two-clusters-is-skipped` → `:two-clusters`.
  - `old-fbo-mappings-still-resolve-to-the-kept-warehouse`: after migration, mapping exclusivity accepts 4039 and its members' FBO mappings on `w-khorugvino`.
  - `the-second-run-writes-nothing`.
  - `move-detection-is-quiet-after-migration`: Task 4 comparison yields no differences for moved items.
- [ ] **Step 2: Run, expect FAIL** (`--focus tover.marketplace.warehouses.clusters-migration-test`).
- [ ] **Step 3: Implement** `migration-plan` and `migrate!` (operator entry point; docstring says why it calls `runtime/execute!` itself).
- [ ] **Step 4: Run, expect PASS**; full suite, fmt, kondo.
- [ ] **Step 5: Document** in `deployment/README.md`: deploy, run a sync, check `cluster-id` is set, print `(migration-plan …)` and review it with the user, then `(migrate! …)` per connection.
- [ ] **Step 6: Commit** `feat(marketplace): put accepted Ozon stock in cluster warehouses once`

---

## Test plan

**Automated** (each task's tests, then `clojure -M:dev:test`, `clojure -M:fmt check`, `clj-kondo`): the cases above, mapped to board examples one-to-one.

**Manual, local** (`clojure -M:dev`, fixture Ozon responses):
1. Run a sync with a fixture cluster list and the two real supply payloads (orders 141175370, 140279980). Operations page: supply 2000074525709 shows `основной → Ozon · Санкт-Петербург и СЗО`, 20; the cancelled one shows nothing.
2. Accept the supply. Справочники → Склады lists `Ozon · Санкт-Петербург и СЗО`; Остатки shows 20 there.
3. An FBO sale from `СПБ_ШУШАРЫ_РФЦ` shows `Ozon · Санкт-Петербург и СЗО → покупатель`.

**Production check** after deploy (read-only queries, СнегТай):
1. After one sync: `ozon-cluster` external warehouses exist (about 22), and `fbo` external warehouses carry `cluster-id`.
2. After supplies are re-read (several runs, one act call per step): supply observations are `ozon-4`, and no completed supply lacks `warehouse` in `missing`.
3. Pending FBO sales name cluster warehouses; count of rows missing a warehouse drops to the sales from warehouses in no cluster (expected 0).
4. Migration dry-run output reviewed with the user before `migrate!`; after it, every cluster that had stock has one warehouse `Ozon · <cluster>` holding the sum; the other old warehouses show 0 except reported skips.

## Board changes (draft; a person sets `planned`)

- **41 · Synchronize marketplace data**
  - `External Warehouse Observed` details: type adds `ozon-cluster`; field `cluster-id` on `fbo` warehouses (the cluster listing it; set and cleared only by the clusters domain); rule: clusters come from Ozon's cluster list, the only Ozon-wide list read, because it is what places the seller's stock.
  - Domains table: new domain `clusters` = `/v1/cluster/list`.
  - New slice `Observe Ozon clusters` with examples from Task 1.
  - `Source Operation Observed` (supply): destination is the cluster (`macrolocal_cluster_id`); example from Task 2.
- **43 · Match marketplace warehouses**: `Confirm Warehouse Mapping` rule — a Tover warehouse mapped from an Ozon cluster or FBO warehouse is mapped from no other; `Unmatched External Warehouses` rule — a cluster suggests a new warehouse `Ozon · <name>`.
- **45 · Accept marketplace operations**: new slice `Place Ozon operations in clusters` (Task 3 examples); `Move Detection` details: compare per cluster; Ozon's quantity per cluster warehouse comes from a SPARQL rule, balances from the ledger replay (Task 4 examples).
- **Decided** (user, 2026-12-14): stock already accepted into individual Ozon warehouses goes to cluster warehouses by a one-off migration at deploy (Task 5): one warehouse per cluster renamed and linked (decided 2026-12-15), the others emptied into it by accepted transfers by the connector.
