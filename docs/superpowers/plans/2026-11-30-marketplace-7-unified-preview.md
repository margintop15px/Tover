# Marketplace 7 — Unified Operations Preview Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every synced Ozon operation is an ordinary, unchecked row of the existing Operations preview. Selecting rows checks them, and Submit creates the missing warehouses, products and links. No matching, cutover, differences or transit pages; no automatic acceptance; negative balances warn instead of block.

**Architecture:**
- Intake turns every unfinished source operation into a pending `import:` entry. Lines Tover cannot resolve keep the Ozon name: `:product-name`, `:article` and barcodes for a product, `:warehouse-name` for a warehouse.
- Acceptance already registers named products and warehouses (32a). It now also emits the product and warehouse mapping facts, derived from the source operation through the line id.
- The preview gets default-unchecked connector rows and a selection check that reuses `::acceptance/inventory-review`.
- Removed code goes in its own tasks.

**Tech Stack:** Clojure/Bel (defcommand, defevent, defmodel, defreadmodel, coeffects), RDF4J catalogue store, Malli open maps, Datastar, Jspreadsheet CE grid adapters, Kaocha, Playwright (`test/browser`).

**Spec:** prooph board (source of truth), decisions dated 2026-11-30 "unified preview":
- 17 · `Accept Reviewed Inventory Changes` § "Unified preview", `Pending Inventory Selection`, `Changes to Submit`;
- 42, 43, 44, 45, 46, 41 element notes.

Session plan: `~/.claude/plans/dapper-zooming-matsumoto-of-45dd314f-8151-474c-9722-907e5466049d.md`.

## Global Constraints

- Negative balance is a warning, never a rejection, for every kind, manual or imported. The same holds for a Transfer source or Production input the balance does not cover. Inputs are still taken before outputs within one production.
- Connector entries (`import:`, `correction:`, `move:` ids) start **unselected** in the preview; member entries start selected.
- Trash on an imported row sets its operation aside for good. A later sync, including later revisions, never proposes it again. There is no bring-back.
- Imported line resolution at acceptance:
  - **Product:** use the confirmed mapping; else the item the member picked on the row; else register a new product and stock item named after the Ozon listing, with unit `pcs` and the listing's article and barcodes.
  - **Warehouse:** use the mapping; else the warehouse the member picked; else register a new warehouse named after the Ozon warehouse.
- Link facts commit in the same acceptance:
  - `External Product Mapped`, or `Product Mapping Changed` when the member picked another item;
  - `External Warehouse Mapped`, or `Warehouse Mapping Changed`.
- An FBO Ozon warehouse maps to a Tover warehouse that no other Ozon warehouse maps to. Rejection text: "Already used for another Ozon warehouse", naming it.
- Nothing is accepted automatically. There is no cutover or baseline gate, and the "Before cutover" rejection is removed.
- The UI has no sub-navigation tabs, no next-step column and no separate tables.
- Copy (en/ru through `i18n/t`): "will be created" (exists: `(will be created)` pattern at `operations/web.clj:301`), "Stock would go below zero." as a warning, "Ozon listing changed".
- Keep Malli maps open. Actions return command descriptors. Components take `[props]`. No `:reload-all`. Delimiter repair only with `clj-paren-repair`.
- Never run destructive DB operations. Never use the real Ozon account; tests use fixtures and fakes only.
- Data stored for cutover, baselines, eligibility, deferrals and suspensions stays in the store and is no longer read. Ontology, shapes and `resources/inventory/queries/*.rq` are unchanged (`timeline.rq` is installed, never executed).

## Review Focus

1. **Same unknown listing in two selected rows.** One product and one stock item are registered, both lines point at it, and one `External Product Mapped` is emitted. Test in Task 3.
2. **Same unknown Ozon warehouse in two selected rows**, including a transfer's from or to. One warehouse is registered and one `External Warehouse Mapped` is emitted. Test in Task 3.
3. **Listing name equals an existing product name.** The line resolves to that product's item, which is the "recognised by name" case. If that product is archived, the selection shows the archived-reference blocker; no duplicate is created. Test in Task 3.
4. **Overlapping re-sync after a dismiss, and after an accept.** No new entry is created in either case. A new Ozon revision of a dismissed operation stays dismissed. Test in Task 2.
5. **A member edits an imported row, then a new Ozon revision arrives.** The edit is kept and the source conflict is recorded, not overwritten. Test in Task 2.

---

## File Structure

| File | Responsibility after this plan |
|---|---|
| `src/tover/inventory/acceptance/model.clj` | `review` returns `:warnings`; negative balance moves there. Calls `provenance/acceptance-events` with the resolved lines. |
| `src/tover/inventory/entries/model.clj` | Imported kinds may carry new-item and new-warehouse names. Entry gains `:from-warehouse-name` and `:to-warehouse-name`. |
| `src/tover/inventory/movements.clj` | `expand` carries the entry-level warehouse names onto transfer halves. |
| `src/tover/marketplace/operations/proposals.clj` | Resolution without baselines; unresolved lines keep the Ozon names. |
| `src/tover/marketplace/operations/model.clj` | Intake proposes every unfinished operation. Eligibility and automatic acceptance are deleted. |
| `src/tover/marketplace/provenance.clj` | Mapping facts at acceptance and the FBO-exclusive problem. Cutover and baseline code is deleted. |
| `src/tover/inventory/operations/web.clj`, `resources/public/operations.js`, `resources/public/inventory-submit.js` | Default selection, selection check, badges. No view tabs. |
| `src/tover/marketplace/{products,warehouses,moves,transit}/web.clj`, `src/tover/marketplace/cutover/` | Deleted (pages); models keep what intake, moves and transit read. |

---

### Task 1: Negative balance becomes a warning

**Files:**
- Modify: `src/tover/inventory/acceptance/model.clj:426-505` (`review`), `:533-560` (`rejection`)
- Modify: `src/tover/inventory/web.clj:670-680` (problem text → warning text)
- Modify: `resources/public/inventory-submit.js` (review result shows `warnings` as non-blocking text)
- Test: `test/tover/inventory/acceptance_test.clj` (find with `jbcontext search "acceptance review negative balance test"`), `test/tover/inventory/valuation_test.clj`

**Interfaces:**
- Produces: `review` output gains `:warnings [:vector [:map [:entry-id Id] [:line-id [:maybe Id]] [:code :keyword] ...]]`. `:negative-balance` appears there with `:stock-item-id :warehouse-id :occurred-at`, never in `:problems`. `:valid?` ignores warnings.

- [ ] **Step 1: Write failing tests**
  - `sale-without-stock-is-valid-with-warning`: a review of one Sale of 3 for an item with no history gives `(:valid? r) => true`, `(:problems r) => []`, `(map :code (:warnings r)) => [:negative-balance]`, and the effect `:quantity-after -3`.
  - `transfer-uncovered-source-warns`: a Transfer of 2 from an empty warehouse is valid, with one `:negative-balance` warning.
  - `accept-sale-without-stock`: the accept command commits and the stock read gives −3.
  - `valuation-negative-then-purchase`: replay of Sale 3, then Purchase 5 at 10.00, gives balance 2 with average 10.0000.
- [ ] **Step 2: Run** `clojure -M:dev:test --focus tover.inventory.acceptance-test --focus tover.inventory.valuation-test`. Expected: the first three fail on the `:negative-balance` problem. The valuation test may already pass, because `apply-line` divides only when the quantity before is positive; keep it as a pin.
- [ ] **Step 3: Implement.**
  - In `review`, move the `(:error after)` clause into `:warnings`.
  - Drop `:negative-balance` from `rejection`.
  - Render warnings in the submit status text as "Stock would go below zero." plus item, warehouse and time; Submit stays enabled.
  - Remove the shortage-step logic only where it reads `:negative-balance` as blocking. Marketplace code that uses it is deleted in Task 5; until then keep it compiling.
- [ ] **Step 4: Run** the focused tests (PASS), then the full suite `clojure -M:dev:test`. Fix tests that asserted the old rejection by asserting the warning instead.
- [ ] **Step 5: Commit** `feat(inventory): negative balance is a warning`.

### Task 2: Intake proposes every unfinished operation with unresolved lines

**Files:**
- Modify: `src/tover/marketplace/operations/proposals.clj:220-340` (`line-baseline`, `after?` deleted; `resolve-lines`, `proposal`)
- Modify: `src/tover/marketplace/operations/model.clj:200-300` (`assess`: drop the "unresolvable" refusal and the withdrawal on unresolvable)
- Modify: `src/tover/inventory/entries/model.clj:49-70, 446-470` (`Entry` + `:from-warehouse-name :to-warehouse-name`; `check-operation-line!` allows new-item fields and `:warehouse-name` for kinds `sale customer-return transfer write-off`)
- Modify: `src/tover/inventory/movements.clj:33` (`expand`: transfer halves get `:warehouse-name` from the entry-level names when the id is absent)
- Test: `test/tover/marketplace/proposals_test.clj`, `test/tover/marketplace/operations_test.clj`, `test/tover/inventory/entries_test.clj` (search for the existing new-item purchase test and copy its setup)

**Interfaces:**
- Consumes: `candidates/candidates` (`products/candidates.clj:261`) for one unambiguous preselected candidate; `listing-index`/`listing` in `proposals.clj`.
- Produces: `(proposal facts operation) -> Proposal | nil`. It returns nil only when `entry-kind` is nil (no stock effect).
  - Line keys are `:line-id "<source-operation-id>/<line-key>"`, plus either `:stock-item-id`, or `:product-name` (listing name, else article, else source id), `:article`, `:barcodes`, `:unit "pcs"`.
  - Each line also carries `:warehouse-id` or `:warehouse-name`. The warehouse name is the Ozon warehouse name, else its source id.
  - A transfer entry carries `:from-warehouse-id`/`:from-warehouse-name` and `:to-warehouse-id`/`:to-warehouse-name`.
  - `:findings` additionally holds `"Ozon listing changed: <rule> <before> → <after>"` per `guard/reasons` of a used confirmed mapping.

- [ ] **Step 1: Write failing tests** (proposals_test):
  - `unmapped-listing-proposes-named-line`: a posting whose listing has no mapping and no candidate gives a line with `:product-name "Футболка M"`, `:article "T-100"`, `:barcodes ["4600000000017"]`, `:unit "pcs"`, and no `:stock-item-id`.
  - `unique-candidate-fills-item`: a listing whose barcode belongs to exactly one product with one item gives `:stock-item-id` of that item.
  - `unmapped-warehouse-proposes-name`: an FBO posting at an unmapped warehouse "Хоругвино" gives a line with `:warehouse-name "Хоругвино"`.
  - `no-baseline-still-proposed`: an operation older than any baseline is proposed.
  - `changed-listing-finding`: a confirmed mapping whose listing unit changed yields a finding that starts with "Ozon listing changed".

  operations_test:
  - Review Focus 4: `dismissed-not-reproposed-after-new-revision` and `accepted-not-reproposed`.
  - Review Focus 5: `member-edit-kept-on-new-revision` asserts the entry revision is unchanged and the import row has `:source-conflict true`.

  entries_test:
  - `sale-line-may-name-new-product` saves a pending Sale with `:product-name` and `:warehouse-name` without rejection.
- [ ] **Step 2: Run** `clojure -M:dev:test --focus tover.marketplace.proposals-test --focus tover.marketplace.operations-test --focus tover.inventory.entries-test`. Expected: FAIL (nil proposal; "Choose an existing stock item.").
- [ ] **Step 3: Implement** the Produces contract. Delete the baseline helpers. Keep the dedupe (`comparable`), the member-edit conflict and the `aside?` refusal exactly as they are.
- [ ] **Step 4: Run** the focused tests (PASS), then the full suite. Steps, transit and moves tests may fail where they relied on baselines. Fix only by deleting assertions about baseline gating, never by restoring it.
- [ ] **Step 5: Commit** `feat(marketplace): every synced operation is a preview row`.

### Task 3: Acceptance records the links it resolves

**Files:**
- Modify: `src/tover/marketplace/provenance.clj:428-512` (`import-problems`: drop `:before-cutover`; add `:fbo-warehouse-taken`; `acceptance-events` gains `lines`)
- Modify: `src/tover/inventory/acceptance/model.clj:466, 616` (pass resolved `usable` lines to `acceptance-events`; add `:fbo-warehouse-taken` to `rejection`)
- Test: `test/tover/marketplace/accepted_imports_test.clj`

**Interfaces:**
- Consumes: Task 2 entries. Line ids `"<source-operation-id>/<line-key>"` lead back to the source operation (via `import-row`/`::provenance/facts`). That gives the listing id and the external warehouse id per line, and from and to for supply and removal. External ids are never stored on draft lines.
- Produces: `(acceptance-events facts picked lines records actor now) -> [:vector :map]`, where `lines` are review's resolved lines with final `:stock-item-id`/`:warehouse-id`. It emits:
  - `:tover.marketplace.products.model/external-product-mapped` when the listing has no mapping;
  - `:tover.marketplace.products.model/product-mapping-changed` when the mapping names another item;
  - `:tover.marketplace.warehouses.model/external-warehouse-mapped` / `warehouse-mapping-changed` likewise, using the existing event schemas (`products/model.clj:127-129`, `warehouses/model.clj:106-107`), confirmed by `actor` at `now`, with `identity-basis` from `candidates/identity-basis`;
  - at most one event per listing and per external warehouse per acceptance.
- Problem `:fbo-warehouse-taken` maps to `[:validation "Already used for another Ozon warehouse."]` with `:warehouse-id`.

- [ ] **Step 1: Write failing tests:**
  - `accepting-unknown-listing-registers-and-maps`: accept a Sale row with `:product-name` and `:warehouse-name`. The events contain one `product-registered`, `stock-item-registered`, `warehouse-registered`, `external-product-mapped` (with the `item:` id) and `external-warehouse-mapped`. A second sync of the same listing then proposes a line with that `:stock-item-id`.
  - `picked-item-changes-mapping`: a mapped listing whose row the member set to another item emits `product-mapping-changed` with previous and new item.
  - Review Focus 1, `two-rows-one-listing-one-product`.
  - Review Focus 2, `two-rows-one-warehouse-one-warehouse`, including a supply Transfer whose `:to-warehouse-name` equals a sale's `:warehouse-name`.
  - Review Focus 3, `listing-name-equals-archived-product`: the review problems contain `:archived-reference` and the registrations are empty.
  - `fbo-warehouse-taken`: an FBO external warehouse resolved to a Tover warehouse already mapped from another FBO warehouse gives problem `:fbo-warehouse-taken`.
- [ ] **Step 2: Run** `clojure -M:dev:test --focus tover.marketplace.accepted-imports-test`. Expected: FAIL (no mapping events).
- [ ] **Step 3: Implement** the Produces contract. Delete the `:before-cutover` branch.
- [ ] **Step 4: Run** the focused tests, then the full suite (PASS).
- [ ] **Step 5: Commit** `feat(marketplace): acceptance saves product and warehouse links`.

### Task 4: Preview default selection, selection check, badges

**Files:**
- Modify: `resources/public/operations.js:51-69, 196` (`showModel`: exclude connector entry ids by default; `review-selection` triggers a debounced check)
- Modify: `resources/public/inventory-submit.js:219` (extract the review call into `check(selection)` used by both Submit and the selection check; the result maps problems and warnings to entry ids)
- Modify: `src/tover/inventory/operations/web.clj:251-330` (`group-rows`: product cell shows `<name> (will be created)` when a line has `:product-name` without `:stock-item-id`; warehouse cell shows `<name> (will be created)` for `:warehouse-name`; picking an item or warehouse clears the name), `:595-640, 720-795, 855` (remove next-step and group columns and the `review/imported-operations-needing-review` feed; keep the provenance badge; row marks also accept review problems and warnings)
- Test: `test/tover/inventory/operations_web_test.clj` (search for an existing preview test), `test/browser/operations.spec.mjs`

**Interfaces:**
- Consumes: `::acceptance/inventory-review` (`acceptance/model.clj:513`) via the existing `stock-review` path (`inventory/web.clj:886`), and Task 1 `:warnings`.
- Produces: the client function `checkSelection()`. Row marks use level `error` for problems and `warning` for warnings, through the existing classes `stock-finding stock-finding-<level>`.

Decision: "will be created" labels are intrinsic line data and show whether or not the row is selected. Conflicts, blockers and the negative warning show only for selected rows, after the check returns. An empty selection clears them.

- [ ] **Step 1: Write failing tests:**
  - web: `import-row-shows-will-be-created`: the grid model for an import entry with `:product-name "Футболка M"` and `:warehouse-name "Хоругвино"` has cell values containing `"(will be created)"`.
  - web: `no-next-step-column`: the column headers contain no next-step column.
  - browser: `connector rows start unchecked` (seed one import entry and one member entry; only the member checkbox is checked) and `ticking a row shows its problems` (an import row whose sale exceeds stock shows a warning mark and Submit stays enabled).
- [ ] **Step 2: Run** `clojure -M:dev:test --focus tover.inventory.operations-web-test` and `cd test/browser && npx playwright test operations.spec.mjs`. Expected: FAIL.
- [ ] **Step 3: Implement.** Debounce the check by 300 ms and send one request per selection change; an older response never overwrites a newer one (compare a request counter).
- [ ] **Step 4: Run** the focused tests and the browser stock and operations suites (PASS).
- [ ] **Step 5: Commit** `feat(operations): imported rows unchecked, selection check`.

### Task 5: Remove automatic acceptance, cutover and guard suspension

**Files:**
- Delete:
  - from `src/tover/marketplace/operations/model.clj:546-686`: eligibility read model, `automatic-acceptance-plan`, `accept-imported-operation-automatically`, `::operations-to-accept`, processor `automatic-acceptance`;
  - `src/tover/marketplace/cutover/` (model and web);
  - cutover and baseline parts of `provenance.clj` (`cutover-entries`, `baselines`, `baseline*`, `cutover-entry?`, `save-problem` cutover branches, `acceptance-problems` cutover branches, `review-rows`, `cutover-review`, `observation`);
  - baseline readers in `moves/model.clj:162-171, 260-280`;
  - `steps.clj` parts other than what `transit/model.clj` and `moves/model.clj` call (`finished` and its helpers). If fewer than about 40 lines remain, inline them into `transit/model.clj` and delete `steps.clj` and `operations/review.clj`.
- Modify: `src/tover/marketplace/sync/model.clj:1006` (`consumers`: remove `:automatic-acceptance` and `:mapping-guard`); `src/tover/marketplace/products/guard.clj` (keep the pure `reasons` and `catalogue-index` used by Task 2; delete processor `mapping-guard`, command `suspend-product-mapping` and read model `suspended-mappings-awaiting-review`); `src/tover/app.clj` and other registrations of removed processors and routes.
- Test: delete `test/tover/marketplace/cutover_test.clj`, `cutover_propose_test.clj` and `cutover_web_test.clj`; trim `steps_test.clj`, `operations_test.clj`, `guard_test.clj`, `moves_test.clj` and `provenance_test.clj` to what remains.

**Interfaces:**
- Consumes: Tasks 2 and 3 (nothing reads baselines any more).
- Produces: moves compare pairs that have a confirmed product mapping and a confirmed warehouse mapping, with no baseline condition.

- [ ] **Step 1: Write a failing test:** `moves_test/move-detected-without-baseline`. Two snapshots that agree and then show 5 units moving FBO A to FBO B, for a mapped item with no baseline, give one pending `move:` Transfer of 5.
- [ ] **Step 2: Run** `clojure -M:dev:test --focus tover.marketplace.moves-test`. Expected: FAIL (no transfer).
- [ ] **Step 3: Delete** the code listed. Use `clojure -M:xref` (who-calls) before each deletion, and `clj-kondo` for leftovers.
- [ ] **Step 4: Run** the full suite, `clojure -M:fmt check` and `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj` (all clean).
- [ ] **Step 5: Commit** `refactor(marketplace): remove automatic acceptance and cutover`.

### Task 6: Remove the marketplace pages and tabs

**Files:**
- Modify: `src/tover/inventory/operations/web.clj:997-1040` (`operations-views` renders no tabs; delete `marketplace-path` if unused).
- Delete these pages and their routes: `src/tover/marketplace/products/web.clj`, `warehouses/web.clj`, `moves/web.clj`, `transit/web.clj`.
- Delete the commands and read models used only by them: `confirm-product-mapping`, `defer-product-match`, `change-product-mapping`, `reconfirm-product-mapping`, `register-product-for-external-listing`, `confirm-warehouse-mapping`, `change-warehouse-mapping`, and the matching and differences read models. Keep the mapping models, events and the `::mappings` coeffects.
- Modify: `src/tover/marketplace/connections/web.clj:240-340` (status: remove baseline and cutover rows and the "no baseline" state; one link "Operations" to the Operations page).
- Test: delete `products_web_test.clj`, `warehouses_web_test.clj`, `differences_web_test.clj` and `transit_web_test.clj`; update `connections_web_test.clj`.

**Interfaces:**
- Consumes: Task 5.
- Produces: the routes `/operations/marketplace/**` answer 404.

- [ ] **Step 1: Write failing tests:** `connections_web_test/status-links-to-operations` (the page has an `a[href="/operations"]` and no `/cutover` link) and `operations_web_test/no-view-tabs` (the Operations page HTML has no marketplace view links).
- [ ] **Step 2: Run** these focused tests. Expected: FAIL.
- [ ] **Step 3: Delete and modify** as listed; xref before each deletion.
- [ ] **Step 4: Run** the full suite, fmt and kondo (clean).
- [ ] **Step 5: Commit** `refactor(marketplace): one Operations page, no marketplace views`.

### Task 7: Browser journey

**Files:**
- Rewrite: `test/browser/marketplace.spec.mjs`
- Modify: `test/browser/start-server.mjs:100-117` (the seeded `browser-ozon` connection gets fixture source operations: one FBO posting of a known listing, one of an unknown listing at an unknown warehouse, one supply moving between two FBO warehouses, and one detected move).

- [ ] **Step 1: Write the specs**, one test each:
  - `ozon rows are unchecked in preview`;
  - `ticking an unknown row shows will-be-created badges`;
  - `pick an existing product for an unrecognised row`;
  - `submit creates warehouse and product and links them` (after submit, a re-sync fixture of the same listing proposes a row with the picked product);
  - `trash, then re-sync, never brings the row back`;
  - `negative balance warns but submits`;
  - `detected move is a transfer row`.
- [ ] **Step 2: Run** `cd test/browser && npx playwright test -c marketplace.config.mjs`. Expected: failures only where the seed is missing.
- [ ] **Step 3: Complete** the seed and fix selectors. No product code changes unless a spec exposes a real bug; report any such bug in the task report.
- [ ] **Step 4: Run** the marketplace, stock and operations browser suites and the full Clojure gate (all PASS).
- [ ] **Step 5: Commit** `test(browser): unified preview journey`.

## Verification (after Task 7, before merge)

- `clojure -M:dev:test` (0 failures), `clojure -M:fmt check`, `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj`.
- Browser suites: marketplace, stock, operations.
- Performance: a fixture with 1,000 pending import entries. Time one selection check of 50 rows and of all 1,000, and report both. No target is set.
- Manual check in the browser pane on fixture data only. The user starts Docker. Never use the real Ozon account.
- Merge to main and push. No deploy.
