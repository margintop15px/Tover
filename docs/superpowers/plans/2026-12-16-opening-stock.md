# Opening Stock Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Accepting everything a newly connected Ozon store proposes ends at Ozon's current stock instead of below zero, and a member can enter opening stock as an operation.

**Architecture:** The first sync fixes one start instant per connection. After the first completed run a pure calculation turns Ozon's current FBO stock and the loaded operations into an opening per item and cluster, and the connector saves them once as ordinary pending `opening` entries. The breakdown is stored per item, so later data, a second store and the UI read stored terms instead of recomputing history. Openings stay inventory entries: review, acceptance, amendment and valuation are the existing ones.

**Tech Stack:** Clojure, Bel (`defcommand`, `defevent`, `defmodel`, `defprocessor`), Malli, RDF4J/SPARQL (flint), Datastar and plain JS grid, Kaocha, Playwright.

**Spec:** prooph board, workspace `ec484260-1c12-45d7-a8a7-f0af8e2fc520`. Read a slice with `get_chapter` + `slice_ids` before starting its task; the board wins over this plan.

| Chapter | Slice | Tasks |
| --- | --- | --- |
| 45 `c0de0000-0000-4000-8000-000000000007` | Propose the imported operation `511ce007-0000-4000-8000-000000000002` | 1, 6 |
| 45 | Place Ozon operations in clusters `72110c6d-3cf4-4846-99f2-931cfa8bc769`; Share a cluster warehouse between stores `d128512d-e8f2-4a6f-953f-4d809e59f41b` | 2, 3, 8 |
| 45 | Compare stock per Ozon cluster `65f5fb8a-253d-401a-8bc4-37a54e661cd1` | 3 |
| 43 `c0de0000-0000-4000-8000-000000000005` | Confirm the warehouse mapping `511ce005-0000-4000-8000-000000000002` (its own command is not in force; the rule lives in acceptance) | 2 |
| 14 `43e0f1cc-26b2-48e5-8977-9c5dbe351850` | Propose opening stock `d140a5bb-a610-4169-a2b4-53245e1325b6`; Enter opening stock as an operation `be49c800-50d2-4fca-bafc-df1ab5c5414a`; Accept reviewed opening stock `b68d7c84-742f-422a-a971-91153d03fdbb` | 4 |
| 17 `ceb8f7bf-8e6a-42e6-b74e-4f39138530b5` | Select pending changes for review `fb3e7b70-de1f-4947-828a-c79abba519cf`; Select the opening a sale needs `700fa801-92a0-4659-9df4-bc5fe84858a3` | 4, 5 |
| 45 | Calculate Ozon opening stock `6100a5df-0b1f-445f-8a6c-5c1c5319f58c` | 6, 7 |
| 45 | Propose Ozon opening stock `192ac1c0-c77a-4496-bbc2-4c7de55224a0` | 8 |
| 45 | Complete an opening when missing data appears `47e95c06-909e-4c2a-bab0-cd866c6d2ffd` | 9 |
| 45 | Read how an Ozon opening was calculated `0109470c-62a6-4127-a0fa-f206dd5f88b8` | 10 |
| 41 `c0de0000-0000-4000-8000-000000000003` | Read opening-stock readiness `10f67541-6fbb-4ff2-8ca3-affbbe894c31` | 11 |

**Stages.** Each stage is useful alone and may be merged on its own: A = Tasks 1–3 (corrections to what Tover does today), B = Tasks 4–5 (manual openings), C = Tasks 6–11 (Ozon openings). Do not deploy part of stage C: Task 6 marks stores connected after it, and they need Tasks 7–11.

## Global Constraints

- Implement only `planned` slices. Set a slice `in-progress` at its first task and `ready` after its last; never `planned`, `reviewed` or `deployed`. A board question goes as a comment on an element and stops that task.
- Nothing is accepted automatically. Accepted history is never rewritten; a change to an accepted opening is a pending amendment.
- No destructive database operation. No change to ontology, shapes or queries in `resources/inventory`. New model fields are optional, so existing stores read as before.
- `opening = current + sold + removed − returned − supplied`, FBO only, per item and cluster, dated at the connection's start.
- Stores connected before this feature keep today's behavior: no calculation, no cutoff of old operations.
- Inventory model namespaces never require marketplace namespaces other than `tover.marketplace.provenance`; name a coeffect by keyword instead (as `:tover.marketplace.transit.model/blocking` does).
- Malli maps stay open. `defaction`s return command descriptors. UI copy goes through `i18n/t` with English keys and Russian text in `resources/i18n/messages.json`; Russian copy below is verbatim from the board.
- REPL-first: `clj-nrepl-eval --discover-ports`, then `clj-nrepl-eval -p <port> "(user/start!)"`. Never `:reload-all`. Unbalanced delimiters: `clj-paren-repair <file>`.
- Before each commit: the focused tests, `clojure -M:fmt check`, `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj`. Before the end of a stage: the whole `clojure -M:dev:test`.
- Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Decisions this plan makes

The board does not settle these. Each is the smallest choice that keeps its rules.

1. **Start survives a failed first run.** Today each domain's window starts 30 days before the run that first reads it, so after a failed first run domains would start on different days. The start is fixed by the first run and every domain not covered yet uses it.
2. **The first run reads up to the stock snapshot.** Dated domains are now read up to the run's start, but stock is read later in the run; a sale in between would be in Ozon's stock and not in the calculation. Their window ends at the later of the run's start and its finished stock pass.
3. **One snapshot instant.** `snapshot at` is when the stock pass finished. A sale during the minutes the pass itself takes can be off by one unit.
4. **Two pending openings of one pair are both marked.** Nothing stores which came first. Each links to the other, and removing either clears both.
5. **An unlisted product still gets an opening.** A line whose Ozon listing is unknown is keyed by its SKU, as its imported sale is.
6. **Only one store proposes a shared move.** Otherwise two stores sharing a warehouse would each propose the same Transfer.

## Review Focus

1. **First run fails halfway and a later run completes:** one start for all domains, one calculation, from the completed run's stock pass. Tests in Tasks 6 and 8.
2. **Nothing is mapped yet (every new store):** sale and opening carry names instead of ids, and the below-zero hint, linking and “second opening” must still match them. Tests in Tasks 5 and 8.
3. **A member accepts a sale while the first load still runs:** the opening is still proposed and counts that sale. Test in Task 8.
4. **Two stores in one cluster, one with undecided operations, paused, or without a snapshot that old:** the item waits or is not compared; no false move, no duplicate Transfer. Tests in Task 3.
5. **Thousands of items in one first proposal:** it commits, and a retry after a crash adds nothing. Test in Task 8.

---

## Stage A

### Task 1: Disposals from a supply are not proposed

**Files:**
- Modify: `src/tover/marketplace/operations/proposals.clj` (`supply-return?` ~149, `entry-kind`, `supply-returns` ~482, findings in `proposal`)
- Modify: `src/tover/marketplace/operations/model.clj:164` (`command-facts`)
- Modify: `src/tover/inventory/operations/web.clj` (`finding-label`), `resources/i18n/messages.json`
- Test: `test/tover/marketplace/proposals_test.clj`, `operations_test.clj`, `corrections_test.clj`

**Interfaces:**
- Produces: `(proposals/supply-removal? operation) -> boolean`: a removal whose id contains `:removal:from-supply/`, disposed or not. It replaces `supply-return?` at every caller.
- Produces: `proposals/supply-disposals-finding` = `"Ozon disposed of units from supplies"`.

- [ ] **Step 1: Failing tests.** In `a-return-from-a-supply-moves-nothing` replace the “stays a write-off” assertion, and extend the shortage test:

```clojure
(is (nil? (proposal (assoc (supply-return "a" "100" "1" "2026-11-24") :disposed true)))
    "the supply's shortage already writes the unit off")
(is (= "write-off" (get-in (proposal (assoc removal-given-out :disposed true)) [:entry :kind])) "a disposal from Ozon stock stays")

(is (= ["Ozon returned units from supplies: 2" "Ozon disposed of units from supplies: 1"]
       (findings (supply-return "a" "100" "2" "2026-11-20")
                 (assoc (supply-return "b" "100" "1" "2026-11-24") :disposed true))))
```

  In the “not counted” cases the disposed row now expects the disposal finding. Add:
  - `operations_test/an-unedited-supply-disposal-is-withdrawn`: a pending connector-saved write-off of a from-supply disposal → `assess` returns `:withdraw`; the same entry saved by a member → a source conflict, quantity kept.
  - `corrections_test/an-accepted-supply-disposal-is-left-alone`: accepted before this change, source revision unchanged → no correction is proposed.
- [ ] **Step 2: Run, expect FAIL:** `clojure -M:dev:test --focus tover.marketplace.proposals-test --focus tover.marketplace.operations-test --focus tover.marketplace.corrections-test`
- [ ] **Step 3: Implement.** `entry-kind` gives nil for every `supply-removal?`. Count returned and disposed units apart with the one existing loop. Russian finding: «Ozon утилизировал с поставок».
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `fix(marketplace): a disposal from a supply is not written off twice`

### Task 2: One Tover warehouse per Ozon cluster across stores

**Files:**
- Modify: `src/tover/marketplace/provenance.clj` (`sharing?` ~372, `fbo-taken`)
- Modify: `src/tover/marketplace/warehouses/model.clj` (`link-warehouse-to-cluster`)
- Modify: `src/tover/marketplace/operations/model.clj` (`load-facts`, `command-facts`, `link-facts`)
- Modify: `src/tover/marketplace/operations/proposals.clj` (`confirmed-warehouse`)
- Test: `test/tover/marketplace/provenance_test.clj`, `proposals_test.clj`, `accepted_imports_test.clj`

**Interfaces:**
- Produces: `(provenance/cluster-key row) -> string or nil`: the `macrolocal_cluster_id` of an external warehouse or mapping row: the text after `:ozon-cluster:` in its own id, or in the `:cluster-id` of an `fbo` row.
- Produces: `provenance/sharing?` true when both rows have the same `cluster-key` and at least one is an `ozon-cluster`.
- Produces: fact `:cluster-warehouses` `{cluster-key warehouse-id}` in `steps/Facts` and `proposals/Facts`, from every connection's confirmed cluster mappings; on several, the least warehouse id.

- [ ] **Step 1: Failing tests**

```clojure
(deftest a-cluster-is-one-place-for-every-store
  (let [cluster (fn [connection id] {:external-warehouse-id (str connection ":ozon-cluster:" id) :warehouse-type "ozon-cluster"})
        member  {:external-warehouse-id "a:fbo:1" :warehouse-type "fbo" :cluster-id "a:ozon-cluster:4007"}]
    (is (provenance/sharing? (cluster "a" "4007") (cluster "b" "4007")))
    (is (provenance/sharing? member (cluster "b" "4007")) "a member warehouse linked before clusters existed")
    (is (not (provenance/sharing? (cluster "a" "4007") (cluster "b" "4039"))))
    (is (not (provenance/sharing? member (assoc member :external-warehouse-id "b:fbo:2"))) "two single warehouses")))
```

  - `proposals_test/an-unlinked-cluster-takes-the-warehouse-of-another-store`: B's cluster unmapped, `:cluster-warehouses {"4007" "w-msk"}` → the sale line has `:warehouse-id "w-msk"` and no name. B's own confirmed mapping still wins.
  - `accepted_imports_test/a-second-store-lands-in-the-same-warehouse`: A linked; accept B's sale → no new warehouse, B's cluster mapped to the same one, also after a member renamed it.
  - `accepted_imports_test/another-cluster-is-still-refused`: B's `4039` onto A's `4007` warehouse → `:fbo-warehouse-taken`.
- [ ] **Step 2: Run, expect FAIL:** focus the three namespaces.
- [ ] **Step 3: Implement.** `fbo-taken` and `link-warehouse-to-cluster` compare against other connections' rows, which are not loaded today: in both, load by id the external warehouse rows of every confirmed mapping. `confirmed-warehouse` falls back to `:cluster-warehouses` for a cluster id only.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `feat(marketplace): stores share the warehouse of one Ozon cluster`

### Task 3: Compare a shared warehouse with the sum of its stores

**Files:**
- Modify: `src/tover/marketplace/moves/model.clj` (`Facts`, `load-facts`, `item-rows`, `evaluate`)
- Test: `test/tover/marketplace/moves_test.clj`

**Interfaces:**
- Consumes: shared mappings (Task 2).
- Produces: `Facts` gains `:others`, one map per other active connection that has a confirmed cluster mapping to a Tover warehouse this connection also links: `{:connection-id :passes :cluster-index :mappings :warehouse-mappings :undecided :steps}`. `:steps` are the accepted steps of that connection's source acceptances, with `:occurred-at`.
- Produces: `(store-stock-at other item at) -> {warehouse-id quantity}` or nil when that store cannot be read at `at`: its newest pass at or before `at`, plus its own accepted quantity changes after that pass up to `at`.

- [ ] **Step 1: Failing tests** (existing fixtures, second connection `c2`)
  - `stores-of-one-cluster-are-summed`: Tover 16, A 10, B 6 → `equal`.
  - `a-sale-between-two-snapshots-is-no-difference`: B's snapshot 12:00 says 6, its accepted sale of 2 at 13:00, A's at 14:00 says 10, Tover 14 → `equal`.
  - `the-item-waits-for-every-store`: B has an undecided operation on the item → `waiting for operations` from A.
  - `no-snapshot-of-the-other-store-yet`: B's first pass is later than A's → A's pass has no row for the item.
  - `stock-of-the-other-store-in-no-cluster-blocks-the-item`.
  - `an-item-only-one-store-sells-is-compared-alone`, even if B has undecided operations elsewhere.
  - `one-store-proposes-a-shared-move`: evaluated from both → Transfers only under the least connection id; with that one paused, under the other.
- [ ] **Step 2: Run, expect FAIL:** `clojure -M:dev:test --focus tover.marketplace.moves-test`
- [ ] **Step 3: Implement.** Compared warehouses are the union over the stores that sell the item. For a store that is not the least active connection id among them, `evaluate` behaves as while waiting: no moves, unedited Transfers withdrawn.
- [ ] **Step 4: Run, expect PASS**, existing tests unchanged.
- [ ] **Step 5: Commit** `feat(marketplace): compare a shared cluster with all of its stores`; run the whole suite; set slice `65f5fb8a…` `ready`.

---

## Stage B

### Task 4: «Начальный остаток» as an operation

**Files:**
- Modify: `src/tover/inventory/entries/model.clj` (`Entry`, `SaveEntry`, `save-shared-inventory-entry`, `blockers`, `status-index`, `pending-entries`)
- Create: `src/tover/inventory/openings.clj`: the pure opening rules both pages and acceptance use
- Modify: `src/tover/inventory/acceptance/model.clj` (`openings` moves out; `review` passes costs to `blockers`)
- Modify: `src/tover/inventory/operations/web.clj` (`operation-kinds`, `operation-input`, `group-rows`, `addition-input`), `src/tover/inventory/web.clj` (opening cells, value text)
- Modify: `src/tover/marketplace/products/model.clj` (coeffect `::seller-costs`)
- Modify: `resources/public/operations.js`, `smart-entry.js`, `resources/i18n/messages.json`
- Test: create `test/tover/inventory/openings_test.clj`; `entries_test.clj`, `acceptance_test.clj`, `operations_web_test.clj`, `web_test.clj`, `test/browser/operations.spec.mjs`

**Interfaces:**
- Produces: `(openings/costs history catalogue seller-costs) -> {stock-item-id {:cost string :source "tover"|"ozon"}}`. Tover is the rule of `inventory.web/average-cost`, which moves here.
- Produces: `(openings/default-date history lines) -> Instant or nil`: one second before the earliest accepted operation of the lines' item and warehouse pairs.
- Produces: `(openings/problems history entries) -> [{:entry-id :line-id :field :code :existing}]`, codes `:second-opening` (`:field :stock-item-id`) and `:opening-not-first` (`:field :occurred-at`); `:existing` is `{:entry-id …}` or `{:record-revision-id …}`. An amending entry ignores its own target.
- Produces: coeffect `:tover.marketplace.products.model/seller-costs -> {stock-item-id cost}`: confirmed mappings, cost above 0, currency equal to the Workspace Currency. Several listings: the least external product id.
- Produces: `blockers` reads `(:costs status)` = `{:items {stock-item-id cost} :lines {line-id cost}}`; Task 8 fills `:lines`.
- Produces: `Entry` field `:default-date {:optional true} :boolean`: Tover chose the date.

- [ ] **Step 1: Failing tests**
  - `openings_test`: default date is 1 s before a sale of `2026-12-10T10:00:00Z`; nil without history; another warehouse's sale is ignored. Tover's average wins over Ozon's 350; Ozon's is used without one; none → no key. `problems`: accepted + pending marks the pending one with its record; two pending mark both, each naming the other; another warehouse none; date `2026-12-12` after the sale → `:opening-not-first`.
  - `entries_test/an-opening-needs-a-cost-only-when-one-is-known`:

```clojure
(is (= [] (codes (entries/blockers opening [line-without-cost] (assoc status :costs {})))))
(is (= [:unit-cost-missing] (codes (entries/blockers opening [line-without-cost] (assoc status :costs {:items {"i1" "350"}})))))
(is (= [:unit-cost-missing] (codes (entries/blockers purchase [line-without-cost] (assoc status :costs {})))) "a purchase always needs one")
```

  - `acceptance_test`: opening 10 after an accepted sale of 4 → 6; an opening without any cost → accepted, balance not valued; amended with 100.00 on quantity 5 → 500.00; a count of 9 today followed by accepting a week-old sale of 2 → still 9, opening still 15.
  - `operations_web_test`: `"opening"` is in `operation-kinds`; picking an item fills a blank cost and the default date; a date the member set survives later picks; the cost cell of an Ozon cost shows `350 ₽ · из Ozon`; an accepted opening row offers edit and no cancel; a second opening's cell carries the error and `:existing`.
  - `web_test`: one pending opening → the cell edits that entry; two → read-only; after acceptance → a correction; an unvalued balance shows «не указана».
- [ ] **Step 2: Run, expect FAIL:** focus the five namespaces.
- [ ] **Step 3: Implement.** A `create` or smart-input addition of an opening saves `:default-date true`; an `occurred-at` edit drops it; while true, each saved edit recomputes the date (now when there is no history). `smart-entry.js` sends the date of an opening only if the member changed it. Copy: menu hint «Что уже было на складе до начала учёта. Новое поступление вводите как закупку»; error link «Исправить существующий» opens the pending entry, or starts the amendment of the accepted one. The selling price is never a source.
- [ ] **Step 4: Run, expect PASS.** Browser: `operations.spec.mjs` adds an opening, sees the filled date and cost, follows «Исправить существующий».
- [ ] **Step 5: Commit** `feat(inventory): opening stock is an operation`

### Task 5: The opening a sale needs

**Files:**
- Modify: `src/tover/inventory/acceptance/model.clj` (`review` warnings ~496–520)
- Modify: `src/tover/inventory/web.clj` (`problem-message`), `resources/public/operations.js`, `resources/public/inventory-submit.js`, `resources/i18n/messages.json`
- Test: `test/tover/inventory/review_test.clj`, `test/browser/operations.spec.mjs`

**Interfaces:**
- Produces: `:warnings` holds one `:negative-balance` per item and warehouse the selection takes below zero, each with optional `:opening-entry-id`, an unselected pending opening of that pair.

- [ ] **Step 1: Failing tests** in `review_test`
  - `a-sale-names-the-opening-it-needs`: pending opening 15 and sale 7, only the sale selected → one warning with the opening's id; both selected → no warning; no opening → the warning without the key.
  - `an-unmapped-opening-is-found-too`: both lines carry only product name, article, barcode and warehouse name → same result.
  - `every-pair-below-zero-warns`: two items → two warnings.
  - `the-warning-never-blocks`: `:valid?` stays true.
- [ ] **Step 2: Run, expect FAIL:** `clojure -M:dev:test --focus tover.inventory.review-test`
- [ ] **Step 3: Implement.** Only when something goes below zero, resolve the picked entries together with the unselected openings (`resolve-lines`) and match pairs in that result, so names meet names. Copy: «Есть непринятый начальный остаток», button «Выбрать и его»; it ticks the whole entry and repeats the check. The toast shows the first warning and the count of the rest.
- [ ] **Step 4: Run, expect PASS**, browser included.
- [ ] **Step 5: Commit** `feat(inventory): a sale below zero offers the pending opening`; whole suite; set the ch 14 and ch 17 slices `ready`.

---

## Stage C

### Task 6: One start per connection

**Files:**
- Modify: `src/tover/marketplace/connections/model.clj` (connection schema, started event ~188)
- Modify: `src/tover/marketplace/sync/model.clj` (`starting-positions`, `start-marketplace-sync`, `context-for`, `fetch-item`, `fetch-request`)
- Modify: `src/tover/marketplace/operations/proposals.clj` (`proposal`), `operations/steps.clj` (`finished`)
- Test: `sync_test.clj`, `proposals_test.clj`, `steps_test.clj`, `operations_test.clj`

**Interfaces:**
- Produces: connection field `:opening-start {:optional true} At`, set by `::marketplace-sync-started` only when the connection has no `:run-id` yet.
- Produces: `(sync/starting-positions domains positions now opening-start)`: a domain never covered starts at `opening-start`, else as today.
- Produces: `(proposals/before-start? facts operation) -> boolean`: has `:occurred-at` earlier than the connection's `:opening-start`; false without a start or a time.

- [ ] **Step 1: Failing tests**
  - `sync_test/the-first-run-fixes-the-start`: first run at `2026-12-16T10:00:00Z` → `2026-11-16T10:00:00Z`; a second run never changes it; a connection that already has a run gets none.
  - `sync_test/a-domain-unread-by-a-failed-first-run-starts-there-too`.
  - `sync_test/dated-domains-are-read-up-to-the-stock-snapshot`: run started 10:00, stock pass finished 10:20 → window `:to` 10:20 on every page; covered-until stays 10:00.
  - `proposals_test/an-operation-before-the-start-is-not-proposed`: supply of 1 October, start 16 November → nil, also its shortage; without a start → proposed; without a time → proposed with `actual time` missing.
  - `steps_test/an-operation-before-the-start-is-finished`: `"no effect"`, so the item never waits for it.
  - `operations_test`: an unedited pending row that falls before the start is withdrawn.
- [ ] **Step 2: Run, expect FAIL:** focus the four namespaces.
- [ ] **Step 3: Implement.** Read the run's finished stock pass from `::stock-passes` in `fetch-item`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `feat(marketplace): a new connection starts its records 30 days back`

### Task 7: The calculation

**Files:**
- Create: `src/tover/marketplace/openings/calculation.clj` (pure)
- Test: create `test/tover/marketplace/openings/calculation_test.clj`

**Interfaces:**
- Consumes: `steps/Facts`, `proposals/entry-kind`, `resolve-lines`, `cluster-of`, `before-start?`, `provenance/cluster-key`.
- Produces: `(effects facts operation) -> {:effects [Effect] :reasons [Reason]}`, `Effect` = `{:item key :place external-warehouse-id :term :sold|:removed|:returned|:supplied :quantity int}`, `Reason` = `{:item key :reason string :source id}`.
- Produces: `(calculate facts {:keys [start snapshot-run snapshot-at figures]}) -> Calculation`:
  `{:start :snapshot-run :snapshot-at :counted [operation-id] :items [{:item key :stock-item-id? :external-product-id? :line line-fields :lines [{:place :clustered? :current :sold :removed :returned :supplied}] :reasons [Reason]}]}`.
- Produces: `(opening line) -> int`, never below 0, and `(negative? line) -> boolean`.
- `key` is the stock item id, else the external product id, else `sku:<value>`. Reasons are `"missing time"`, `"missing quantity"`, `"missing warehouse"`, `"return without warehouse"`. `"moved between clusters"` is derived from `negative?`, never stored.

- [ ] **Step 1: Failing tests.** The board's examples as a table, current first: `[10 sold 7 returned 2] 15`, `[10 sold 5 supplied 8] 7`, `[4 removed 3 disposed 1] 8`, `[6] 6`, `[8 supplied 8] 0`, `[0 supplied 5] 0 + negative`, `[24 supplied 24, disposal from supply 1] 0`. Then:
  - a sale after `snapshot-at` or before `start` is not counted; FBS sales and an FBO return received by the seller are not counted; a posting not handed over is neither counted nor a reason.
  - a completed supply without quantity → not counted, reason with its id; a return whose sale is unknown → `"return without warehouse"`.
  - two listings of one stock item are summed; reserve is included; two warehouses of a cluster are summed.
  - stock in a warehouse of no cluster → its own line, `:clustered? false`.
  - `accepting-everything-ends-at-ozon`: for 100 generated sets of operations without reasons or negatives, opening plus the signed lines of every entry `proposals/proposal` gives equals `current`. This is the feature's promise; it compares with the real proposals, not with `effects`.
- [ ] **Step 2: Run, expect FAIL:** `clojure -M:dev:test --focus tover.marketplace.openings.calculation-test`
- [ ] **Step 3: Implement** with one pass over the operations.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `feat(marketplace): calculate stock at the start of the first window`

### Task 8: Propose Ozon openings

**Files:**
- Create: `src/tover/marketplace/openings/model.clj` (Bel discovers it; nothing to register)
- Modify: `src/tover/marketplace/operations/model.clj` (`connection-requests`; `link-facts` for opening entries)
- Modify: `src/tover/marketplace/provenance.clj` (`opening-entry-id`, `opening-entry-id?`, `::links`, `warehouse-links`, `acceptance-events`, `connection-of`)
- Modify: `src/tover/inventory/entries/model.clj`, `acceptance/model.clj` (line costs), `src/tover/inventory/operations/web.clj` (`connector-source`, Ozon columns)
- Test: create `test/tover/marketplace/openings/model_test.clj`; `accepted_imports_test.clj`

**Interfaces:**
- Consumes: `calculate` (Task 7), `:cluster-warehouses` (Task 2), `openings/costs` (Task 4).
- Produces: entry id `opening:<connection-id>|<item key>`, line id `<entry-id>|<place>`; amendment entry id `opening-correction:<record-id>@<record revision>`.
- Produces: model `::opening-stocks` by connection id `{:start :snapshot-run :snapshot-at :state "proposed"|"nothing to propose"|"access missing" :missing-access :counted :proposed-at}` (lists as JSON text), and model `::opening-items` by `<connection-id>|<item key>` with the calculated item as JSON, the entry and line holding each share, and `:revision`. Earlier versions stay in `::opening-item-revisions` (`<id>#<revision>`), as mapping revisions do.
- Produces: command `::propose-ozon-opening-stock {:connection-id}`, event `::ozon-opening-stock-proposed`; `(shares items entry-id line-id) -> int`, the sum of every store's opening on that line.

- [ ] **Step 1: Failing tests**
  - Two clusters 15 and 6 → one unselected pending opening, two lines, dated at the start, saved by the connector; 0 without a check → no line; negative → a line of 0; nothing left → no entry and `"nothing to propose"`.
  - Not proposed: while the first run is open or failed; for a connection without `:opening-start`; when paused. After a failed run and a completed one → once, from the completed run's pass, even if a newer run is open.
  - `stock-by-warehouse`, `fbo-postings`, `returns`, `supplies` or `removals` unavailable → no entries, `"access missing"` with those domains; access added later changes nothing.
  - A member's accepted correction on the pair → no line. An accepted sale of 7 of this connection, current 10 → 17, and 10 after accepting it. A pending opening on the pair → no line.
  - Deleted entry or line, or a repeated command → nothing new. A new sync → still 15.
  - Second store: accepted 15 and calculated 6 → an amendment to 21 at the same date; pending unedited 15 → 21; edited to 12 → stays 12 with shares 21; an accepted correction → nothing. Both shares stay stored apart. An item or cluster the first store does not have gets the second store's own entry.
  - Accepting an unmapped opening registers the product and the warehouse `Ozon · <name>` and saves both links; its sale accepted next uses them. A line of a warehouse in no cluster has no warehouse, needs one, and links nothing.
  - The line cost is Tover's average, else the listing's Ozon cost in the Workspace Currency, also for an unmapped listing.
  - `a-large-store-is-proposed-at-once`: 3000 items, 3 clusters each → one commit; record the time in the task report. Over 60 s: stop and report before splitting it.
- [ ] **Step 2: Run, expect FAIL:** focus the two namespaces.
- [ ] **Step 3: Implement.** Intake emits the command beside its other requests. “Edited” for an opening means not last saved by any connector of the workspace, since two stores may save one entry.
- [ ] **Step 4: Run, expect PASS**, plus `tover.marketplace.operations-test` and `tover.inventory.acceptance-test`.
- [ ] **Step 5: Commit** `feat(marketplace): propose calculated openings once per store`

### Task 9: Recalculate when missing data appears

**Files:**
- Modify: `src/tover/marketplace/openings/calculation.clj`, `openings/model.clj`, `operations/model.clj` (`connection-requests`)
- Test: `openings/calculation_test.clj`, `openings/model_test.clj`

**Interfaces:**
- Consumes: `effects`, `::opening-items`, `shares`.
- Produces: `(stated facts operation stored) -> operation`: the source operation with the time, quantities and warehouse of its import entry (pending or accepted), and Ozon's where the member changed nothing. A Tover warehouse becomes its cluster through the confirmed mappings; one linked to no cluster has no effect on Ozon.
- Produces: `(recalculate item operation-id {:keys [effects reasons]}) -> item`: adds the operation's terms to the stored ones and replaces its reasons; current, start and snapshot are untouched.
- Produces: command `::recalculate-ozon-opening-stock {:connection-id :source-operation-id :revision}`, event `::ozon-opening-stock-recalculated`.

- [ ] **Step 1: Failing tests**
  - Current 10, sold 5, proposed 15, supply without quantity; the member enters 8 → 7, no reason. The same when Ozon sends the 8.
  - A posting without a time gets one before the start, or after the snapshot → quantity unchanged, reason cleared.
  - Accepted 15 → pending amendment to 7; history unchanged until accepted. A pending amendment nobody edited is updated, not doubled.
  - Edited to 12 → stays 12, `shares` gives 7. Deleted → nothing. No line because of 0 and now above 0 → the line is proposed.
  - Two reasons, one resolved → the other stays. Time entered but quantity still missing → nothing recorded.
  - Repeated intake → nothing new. An operation that is in no reason → nothing. A shared line keeps the other store's share.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** Intake looks only at operations named in stored reasons.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit** `feat(marketplace): complete an opening when missing data arrives`

### Task 10: Show how an opening was calculated

**Files:**
- Modify: `src/tover/marketplace/openings/model.clj` (read model), `src/tover/inventory/operations/web.clj` (`connector-source`, `operation-input` price, row actions), `resources/public/operations.js`, `resources/i18n/messages.json`
- Test: `openings/model_test.clj`, `operations_web_test.clj`, `test/browser/marketplace.spec.mjs`

**Interfaces:**
- Produces: read model `::pending-opening-calculations {:entry-ids} -> {:lines {line-id {:terms :opening :after :edited? :reasons :place-name}} :counted {import-entry-id units}}`. On a shared line the terms are summed over the stores.

- [ ] **Step 1: Failing tests**
  - 10, sold 7, returned 2 → «сейчас 10 + продано 7 − вернулось 2 = 15» and «после всех операций будет 10»; zero terms are absent; removals read «вывезено».
  - Edited → «по расчёту 7» beside the member's 12.
  - Check → «проверьте» with each reason: «у поставки 2000074525709 нет принятого количества» links to that operation; «Ozon перевозил товар между кластерами»; «вернулся товар, продажа которого старше 30 дней». A warehouse in no cluster shows its Ozon name.
  - 350 typed in one line fills every line of that item in an `opening:` entry; a member's own opening changes one line only.
  - Deleting a counted sale of 2 asks first: «Итоговый остаток разойдётся с Ozon на 2»; confirming deletes it; an uncounted operation does not ask.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement** in the existing note and cell-finding mechanisms; no new panel.
- [ ] **Step 4: Run, expect PASS**, browser included.
- [ ] **Step 5: Commit** `feat(marketplace): an opening shows how it was calculated`

### Task 11: Readiness messages

**Files:**
- Modify: `src/tover/marketplace/sync/model.clj` (`SyncStatusAndCoverage`, `sync-status`), `src/tover/marketplace/openings/model.clj` (coeffect `::readiness`)
- Modify: `src/tover/marketplace/connections/web.clj`, `src/tover/inventory/operations/web.clj` (`workbench`), `resources/public/operations.js`, `resources/i18n/messages.json`
- Test: `sync_test.clj`, `connections_web_test.clj`, `operations_web_test.clj`, `test/browser/marketplace.spec.mjs`

**Interfaces:**
- Consumes: `::opening-stocks`, named by keyword from sync.
- Produces: `sync-status` keys `:opening-stock` (`"loading" | "proposed" | "nothing to propose" | "access missing"`, absent without `:opening-start`), `:openings-pending` (pending `opening:` entries of the connection), `:missing-access`.

- [ ] **Step 1: Failing tests**
  - The four states and the absent one. A failed first run still reads `loading`, beside the existing failure message.
  - Copy on both pages: «Загружаем данные Ozon. Начальные остатки появятся, когда загрузка закончится»; «Сначала примите начальные остатки: 312 товаров» with «Показать»; missing access names the data (остатки, продажи, возвраты, поставки, вывозы) and says to enter openings by hand.
  - The `proposed` message disappears when none is pending. Two stores: one message each, with the store's name.
  - Browser: «Показать» leaves only the pending Ozon openings in the table.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement**; «Показать» sets the existing kind and source filters.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Finish the stage.** Whole suite, fmt, lint, browser suites. Update the Structure paragraph of `AGENTS.md` and the status in `README.md`. Set the remaining slices `ready`. Commit `feat(marketplace): say when openings are ready`.

---

## Before release

- Connect a real store to a local instance and read its first sync: how many lines carry a check, for which reasons, and whether accepting everything gives Ozon's stock. How often Ozon omits a time, quantity or cluster is unknown until then.
- Check that Ozon accepts posting and return windows slightly longer than 30 days (Decisions 1 and 2).
- Deployment is a separate step, on the user's word.
