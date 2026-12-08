# Ozon supply quantities, warehouses and default warehouse — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Imported Ozon supplies arrive with the quantity Ozon actually received, the Ozon storage warehouse as destination, a source warehouse prefilled (visibly) from the last accepted supply or the workspace default warehouse, and the shortage write-off proposed from the real difference.

**Architecture:** Fix the Ozon adapter (`sync/ozon.clj`) to read the received quantity from `fact_quantity` and the destination from wherever the live payload states it; bump the adapter version and re-read completed supplies once so stored observations get a new revision. Add a workspace default warehouse (one flagged warehouse in the Warehouses catalogue) and use it as the last prefill for empty warehouses of imported operations, marked as prefilled in the Operations grid.

**Tech Stack:** Clojure, Bel models, Malli, Kaocha, Jspreadsheet CE grid (`inventory/operations/web.clj`).

**Spec:** board chapter 45 slice `Propose the imported operation` (`511ce007-…-0002`), element `Imported Operation Proposed` (details § Ozon supplies, § Supply shortage), plus the board changes in Task 0. Findings: this plan's § Evidence.

## Evidence (prod, read-only, 2026-12-08)

Workspace а2уау, connection `7999bfaf-1902-4d9d-874b-8e30a744e78b` (Ozon · СнегТай), 98 supplies, 83 COMPLETED.

- Every act line satisfies `approved = |declared − fact|`: 20/20/0, 36/35/1, 20/16/4, 16/17/1, 120/0/120 (declared/fact/approved). `approved_quantity` is the discrepancy Ozon signed off, **not** the received quantity. Current code takes the quantity only when `fact == approved`, so 0 of 83 completed supplies have a quantity.
- 77 of 83 completed supplies have no `to-warehouse`: `storage_warehouse.warehouse_id` was absent in the `/v3/supply-order/get` response. The 6 that have it are 1-unit supplies to `1020005035296460` (ДЕСЕНОВСКОЕ_АППЗ_1). Raw payloads are not stored (hash only).
- No supply has `from-warehouse`: the seller has no Ozon seller warehouse (`/v1/warehouse/fbo/seller/list` returned none; only FBO warehouses and ПВЗ drop-off points are observed).
- Completed supplies are never re-read (`wanted` in `ozon.clj` details only unknown orders or ones with an open supply), so a parser fix alone does not reach stored supplies.

## Global Constraints

- Board first (docs/board-process.md): implement only after a person sets the changed slices `planned`. Agents never set `planned`, `reviewed`, `deployed`.
- Ozon calls stay on the read-only `allowlist` in `ozon.clj`.
- Malli maps stay open. Props-map components. Update callers and schemas together.
- No migration: catalogue data is RDF/Bel events; the default-warehouse flag is a new optional field, absent = false.
- Every new UI string has English and Russian entries in `resources/i18n/messages.json`.
- REPL-first: `clj-nrepl-eval -p <port> "(user/start!)"` after edits; tests `clojure -M:dev:test --focus <ns>`; lint `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj`; format `clojure -M:fmt check`.

## Review Focus

1. **Nothing arrived (fact 0, declared 120):** no zero-quantity transfer line; the whole 120 is the shortage write-off. Pinned in Task 2.
2. **Surplus (fact 17 > declared 16):** transfer moves 17, no shortage row, no negative write-off. Pinned in Task 2.
3. **Acts missing or not ACCEPTANCE yet for a COMPLETED supply:** quantity stays missing ("accepted quantity"), the row is still listed, no shortage is invented. Pinned in Task 1.
4. **A member already edited a pending supply entry** before the re-read: the new revision must not overwrite it (source conflict recorded instead). Pinned in Task 3.
5. **Default warehouse archived, or a second warehouse flagged default:** an archived default prefills nothing; flagging one warehouse unflags the previous one. Pinned in Task 4.

---

### Task 0: Board decisions (gate — no code)

- [x] **Step 1:** Post a task comment on element `Imported Operation Proposed` (chapter 45) with § Evidence and these proposed rule changes:
  - Supply line quantity = summed `fact_quantity` of its ACCEPTANCE act rows (Ozon's received count). `approved_quantity` is the signed-off discrepancy, kept as evidence only.
  - Shortage = declared − fact when positive. A line with fact 0 is not a transfer line; it appears only in the shortage write-off. A supply whose every line has fact 0 proposes only the write-off.
  - Surplus (fact > declared) moves fact; no extra row.
  - Destination = Ozon storage warehouse (field per Task 1 payload check).
  - Source warehouse order: Ozon seller warehouse → this connection's last accepted supply source (marked "prefilled") → workspace default warehouse (marked "prefilled") → empty, "warehouse" missing.
- [x] **Step 2:** Post a task comment on chapter 09 (posted on `Update Warehouse`) · Manage warehouses proposing slice "Mark the default warehouse": one active warehouse per workspace may be marked default; marking another unmarks the first; archiving it clears the mark. Used to prefill empty warehouses of imported operations, always shown as prefilled and editable.
- [ ] **Step 3:** Ask the user to fetch one live payload and paste it (no credentials shared with the agent):

```bash
curl -s https://api-seller.ozon.ru/v3/supply-order/get -H "Client-Id: $OZON_CLIENT_ID" -H "Api-Key: $OZON_API_KEY" -H 'Content-Type: application/json' -d '{"order_ids":[141175370]}'
```

  Save it, credentials-free, as `test/resources/ozon/supply-order-get-141175370.json` (the response contains no secrets).
- [ ] **Step 4:** Wait until a person sets the slices `planned`. Set them `in-progress` when starting.

### Task 1: Received quantity from `fact_quantity`

**Files:**
- Modify: `src/tover/marketplace/sync/ozon.clj:649-667` (`accepted`), `:30-33` (`adapter-version` → `"ozon-3"`)
- Test: `test/tover/marketplace/sync_ozon_test.clj` (replace `approved-quantity-summed-over-acceptance-acts` at :329)

**Interfaces:**
- Produces: supply lines with `:quantity` = text of summed fact (may be `"0"`), plus `:declared-quantity`, `:fact-quantity`, `:approved-quantity`, `:act-id` as today. Missing `"accepted quantity"` only when a line has no ACCEPTANCE act row stating `fact_quantity`.

- [ ] **Step 1: Write failing tests**

```clojure
(deftest received-quantity-is-the-fact-quantity
  (let [op (ozon/supply {"order_id" 5} {"supply_id" 51 "state" "COMPLETED" "storage_warehouse" {"warehouse_id" 2}}
                        [{"sku" 1 "quantity" 36}]
                        [{"type" "ACCEPTANCE" "act_id" 9
                          "items" [{"sku_info" {"sku" 1} "declared_quantity" 36 "fact_quantity" 35 "approved_quantity" 1}]}])
        [line] (:lines op)]
    (is (= "35" (:quantity line)))
    (is (= ["36" "35" "1"] ((juxt :declared-quantity :fact-quantity :approved-quantity) line)))
    (is (not (some #{"accepted quantity" "line quantity"} (:missing op))))))

(deftest fact-summed-over-acts)            ; two acts 10+5 fact → "15"
(deftest zero-fact-is-a-stated-quantity)   ; fact 0 → :quantity "0", nothing missing
(deftest completed-supply-without-acts-misses-accepted-quantity) ; acts [] → no :quantity, missing "accepted quantity"
(deftest act-without-fact-misses-accepted-quantity)              ; fact_quantity absent → same
```

- [ ] **Step 2:** `clojure -M:dev:test --focus tover.marketplace.sync-ozon-test` — new tests FAIL.
- [ ] **Step 3:** In `accepted`, set `:quantity` to `(:fact-quantity sums)` when every act row states `fact_quantity`; drop the `agree?` check. Bump `adapter-version` to `"ozon-3"` with a comment naming this change.
- [ ] **Step 4:** Run focus ns — PASS. Fix any other assertion that relied on `fact == approved`.
- [ ] **Step 5:** Commit `fix(marketplace): supply quantity is Ozon's fact quantity`.

### Task 2: Shortage, zero and surplus lines in the proposal

**Files:**
- Modify: `src/tover/marketplace/operations/proposals.clj` (`shortage-operation`, `proposal`, `missing-facts`)
- Test: `test/tover/marketplace/proposals_test.clj` (near `a-short-supply-proposes-a-write-off` :433)

**Interfaces:**
- Consumes: Task 1 line shape.
- Produces: `shortage-operation` unchanged signature; `proposal` for a supply omits lines whose quantity is `"0"`, returns nil when no line remains (only the shortage is proposed).

- [ ] **Step 1: Write failing tests** (`proposals_test.clj`)
  - `a-short-supply-transfers-the-fact`: declared 36, quantity "35" → transfer line quantity 35; `shortage-operation` line quantity "1".
  - `nothing-arrived-is-only-a-shortage`: one line declared 120, quantity "0" → `(proposal facts op)` is nil; shortage quantity "120".
  - `partly-arrived-supply-drops-zero-lines`: lines A (20/"20") and B (10/"0") → transfer has only A; shortage has only B with "10"; `"line quantity"` not missing.
  - `surplus-moves-the-fact`: declared 16, quantity "17" → transfer 17, `shortage-operation` nil.
  - `full-supply-has-no-shortage`: 20/"20" → nil shortage.
- [ ] **Step 2:** Run `--focus tover.marketplace.proposals-test` — FAIL.
- [ ] **Step 3:** In `proposal`, for `(:kind operation) = "supply"` filter lines with `(= "0" (str/trim quantity))` before `resolve-lines`; return nil when none remain. `whole-quantity` stays strict (0 is not a whole quantity elsewhere).
- [ ] **Step 4:** Run focus ns and `tover.marketplace.operations-test` (`a-supply-shortage-is-its-own-row`, `trashing-a-supply-keeps-its-shortage`) — PASS.
- [ ] **Step 5:** Commit `fix(marketplace): supply shortage from fact; empty lines leave the transfer`.

### Task 3: Destination warehouse and re-reading completed supplies

**Files:**
- Modify: `src/tover/marketplace/sync/ozon.clj:680-712` (`supply`), `:1163-1168` (`wanted`) and the context fn supplying `known-orders` / stored supplies (in `sync/model.clj` near :1227-1250)
- Test: `test/tover/marketplace/sync_ozon_test.clj` (`supply-names-its-warehouses` :876), `test/tover/marketplace/sync_test.clj` (near :1496)

**Interfaces:**
- Consumes: the payload saved in Task 0 Step 3.
- Produces: `supply` reads the storage warehouse from the path the live payload uses (keep `storage_warehouse.warehouse_id` as one accepted shape); `wanted` also returns true for an order that has a COMPLETED supply observed under an older `adapter-version`.

- [ ] **Step 1: Write failing tests**
  - `supply-names-its-warehouses-as-ozon-states-them`: load `test/resources/ozon/supply-order-get-141175370.json`, run `ozon/supply` on its order and first supply → `:to-warehouse` is `{:type "fbo" :id <id in payload> :name <name>}`.
  - Keep the existing `storage_warehouse` shape test passing.
  - `completed-supply-from-an-older-adapter-is-read-again` (sync_test): stored COMPLETED supply with `adapter-version "ozon-2"` → its order is detailed on the next pass; one with `"ozon-3"` is not.
  - `re-read-keeps-a-members-edit` (operations_test): pending supply entry edited by a member, then a new revision arrives → entry kept, source conflict recorded (existing rule in `Propose Imported Operation`).
- [ ] **Step 2:** Run focus nss — FAIL.
- [ ] **Step 3:** Implement the payload path in `supply`; extend `wanted` with the stale-adapter predicate (context gets a `stale-supplies` fn over stored source operations: kind "supply", status "COMPLETED", `adapter-version` ≠ current).
- [ ] **Step 4:** Run `--focus tover.marketplace.sync-ozon-test tover.marketplace.sync-test tover.marketplace.operations-test` — PASS.
- [ ] **Step 5:** Commit `fix(marketplace): supplies name Ozon's storage warehouse; re-read after adapter change`.

### Task 4: Workspace default warehouse

**Files:**
- Modify: `src/tover/catalogues/warehouses/model.clj` (field `:default` boolean, command rule), `src/tover/catalogues/grid.clj` (Warehouses column "Default"), `src/tover/catalogues/schema.clj`, `resources/i18n/messages.json`
- Test: `test/tover/catalogues/` warehouses test ns (find with `jbcontext search "warehouse model archive test"`)

**Interfaces:**
- Produces: `(tover.catalogues.warehouses.model/default-warehouse-id warehouses) -> (maybe string)` — the active warehouse marked default, else nil.

- [ ] **Step 1: Write failing tests**
  - `marking-a-default-unmarks-the-previous-one`: mark A, then B → only B `:default true`; `default-warehouse-id` = B.
  - `archived-default-prefills-nothing`: mark A, archive A → `default-warehouse-id` nil.
  - `no-default-by-default`: fresh warehouses → nil.
- [ ] **Step 2:** Run focus — FAIL.
- [ ] **Step 3:** Add optional `:default` to the warehouse schema and change event; marking one emits the unmark of the previous default in the same command; archive clears it. Grid column: checkbox, label "Default" / "По умолчанию".
- [ ] **Step 4:** Run focus — PASS; lint.
- [ ] **Step 5:** Commit `feat(catalogues): workspace default warehouse`.

### Task 5: Prefill empty imported warehouses from the last supply or the default, visibly

**Files:**
- Modify: `src/tover/marketplace/operations/proposals.clj` (`Facts` gets `:default-warehouse-id`; `proposal` sets entry `:prefilled`), caller that builds `Facts` (find with `grep -rn "with-indexes" src`), `src/tover/inventory/operations/web.clj:297-381` (warehouse cells), `resources/public` grid CSS, `resources/i18n/messages.json`
- Test: `test/tover/marketplace/proposals_test.clj`, `test/tover/inventory/operations_web_test.clj` (or the existing operations web test ns)

**Interfaces:**
- Consumes: `default-warehouse-id` (Task 4).
- Produces: entry key `:prefilled` — map from field name (`"from-warehouse" "to-warehouse" "warehouse"`) to origin `"last-supply"` or `"default"`. Cells for those fields carry class `operations-prefilled` and a title by origin: `"last-supply"` → "Prefilled from the last accepted supply" / "Подставлен склад из последней принятой поставки"; `"default"` → "Prefilled from the default warehouse" / "Подставлен склад по умолчанию". Editing the cell removes the field from `:prefilled`.

- [ ] **Step 1: Write failing tests**
  - `supply-source-falls-back-to-the-default-warehouse`: no seller warehouse, no last supply, default D → `:from-warehouse-id` D, `:prefilled {"from-warehouse" "default"}`, `"warehouse"` not missing.
  - `last-supply-source-beats-the-default`: last supply source S and default D → S, `:prefilled {"from-warehouse" "last-supply"}`.
  - `seller-warehouse-from-ozon-is-not-prefilled`: Ozon names seller warehouse W → W, no `:prefilled` entry.
  - `seller-return-without-one-seller-warehouse-takes-the-default`: FBO return received by seller, zero confirmed seller warehouses, default D → line warehouse D, `:prefilled {"warehouse" "default"}`.
  - `no-default-leaves-it-missing`: unchanged behaviour, `"warehouse"` missing.
  - Web: a row whose entry has `:prefilled {"from-warehouse" "last-supply"}` renders that cell with `operations-prefilled` and the last-supply title (and `"default"` the default title); after an edit to `from-warehouse` the class is gone.
- [ ] **Step 2:** Run focus — FAIL.
- [ ] **Step 3:** Implement in `proposal` (only where the warehouse would otherwise be nil) and in `web.clj` `wh` / edit handler at :144-145 (dissoc field from `:prefilled`). Add CSS: muted italic + dotted underline.
- [ ] **Step 4:** Run focus nss, full `clojure -M:dev:test`, lint, `clojure -M:fmt check` — all PASS.
- [ ] **Step 5:** Commit `feat(marketplace): prefill empty imported warehouses, marked`.

### Task 6: Verify on real data

- [ ] **Step 1:** Local: replay the saved payload through a sync step in the REPL; Operations page shows quantity, destination name, source prefilled and marked, shortage rows for 36/35 etc.
- [ ] **Step 2:** After deploy: re-run sync on а2уау; read-only query confirms COMPLETED supplies have revision 2 with `adapter-version "ozon-3"`, a `:quantity` on every line with acts, and `to-warehouse` set.
- [ ] **Step 3:** Set board slices `ready`; post a comment with the numbers.
