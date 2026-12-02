# Preview Feedback Round 2 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Preview opens unticked with select-all; normal mode shows accepted operations only; Ozon columns live in Preview and the expanded row; Ozon thumbnails on Operations and Stock; picking a product on an Ozon row prefills «Позиция» with the Ozon article; unknown-listing lines stop showing a raw SKU.

**Architecture:** Each change extends the piece it touches: grid selection (`inventory-grid.js`, `operations.js`), `groups`/`with-listing`/`provenance-details` in `inventory/operations/web.clj`, the Ozon product observation (`sync/ozon.clj`, `sync/observations.clj`, `sync/model.clj`), the goods picker (`item-options`, `edit` item fn) and the 32a new-item intent at acceptance.

**Tech Stack:** Clojure/Bel, Malli, Datastar, Jspreadsheet grid, Kaocha, Playwright.

**Spec:** `docs/superpowers/specs/2026-12-02-preview-feedback-round-2-design.md`; board elements `Inventory Preview`, `Pending Inventory Selection`, `Accept Reviewed Inventory Changes` (17), `Operations Workbench` (18/19), `Stock Workbench` (13), `External Product Observed` (41), `Imported Operation Details` (45).

## Global Constraints
- Gate: `clojure -M:dev:test && clojure -M:fmt check && clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj`; browser suites `marketplace`, `stock`, `operations`, `i18n` in `test/browser`.
- Every new Russian UI string has Cyrillic (i18n test).
- No new Ozon request; image URL comes from `/v3/product/info/list` `primary_image` (string or array: take the first non-blank string).
- An image change is not identity-relevant: it never bumps the listing revision or payload hash on its own (same treatment as cost).
- No guessing of variants: «Позиция» is prefilled only after the member picks a product.
- Work in the main checkout (user's standing preference), never touch `dev/user.clj`, merge/push main, no PR.

## Review Focus
1. Select-all with a filter: hidden rows keep their tick state.
2. Normal mode with an accepted operation that has a pending revision still shows accepted → pending.
3. A listing without `primary_image`: no broken `<img>`, cell renders as before.
4. Picking a product, then a stock item, then a product again on one Ozon line: fields do not leak (variant label, article, barcodes stay consistent with the last pick).
5. Picked-product variant label equal to an existing variant of that product: rejected at Submit naming the product, not a crash.

---

### Task 1: Preview starts unticked, select-all checkbox
**Files:** `resources/public/operations.js:146` (`chosen`), `resources/public/inventory-grid.js` (select column header near `:1002`), `resources/public/stock.js` if it pre-selects; `test/browser/marketplace.spec.mjs`, `test/browser/operations.spec.mjs`.
- [ ] Browser test "preview opens with nothing ticked": enter Preview, every `input[data-review-entry]` unchecked, Submit disabled/“nothing selected”.
- [ ] Browser test "select all ticks the filtered rows": header checkbox ticks all visible; with filter «Из Ozon» only Ozon rows change; indeterminate when partly ticked; clearing unticks.
- [ ] Run, watch fail.
- [ ] `chosen(model)` returns only ids in `this.choices` set true. Grid renders a header checkbox in the `select` column (`aria-label` "Select all"/«Выбрать все»), state derived from rows present in the model, toggling emits `review-selection` with the union/difference.
- [ ] Update existing browser tests that relied on pre-ticked member rows (tick them explicitly).
- [ ] Run suites; commit `feat(operations): preview starts unticked, with select all`.

### Task 2: Normal mode lists accepted operations only, pending count on the eye button
**Files:** `src/tover/inventory/operations/web.clj` `groups` (`:486`), `resources/public/operations.js:237`; `test/tover/inventory/operations_web_test.clj`.
- [ ] Unit test `normal-mode-lists-accepted-only`: `operations-grid` with one new pending entry, one accepted op, one accepted op with an amending entry, `:preview? false` → rows of the 2 accepted gids only, the amended one still marked `stock-cell-pending`.
- [ ] Fail, then: in `groups`, the pending-only groups are included only when `preview?`.
- [ ] Eye button shows `model.pending.length` as a badge (`data-count`, CSS `::after`), hidden at 0 and in Preview. Browser assertion in `operations.spec.mjs`.
- [ ] Commit `feat(operations): normal mode shows accepted operations only`.

### Task 3: Ozon columns only in Preview; expanded row shows them
**Files:** `web.clj` `operations-grid` keys (`:707-718`), `with-listing`, `provenance-details` (`:549`); `src/tover/marketplace/operations/model.clj` accepted-imported provenance read model (mappings rows); `operations.js` `provenanceNodes`; tests in `operations_web_test.clj`, `accepted_imports_test.clj`.
- [ ] Unit test: `:preview? false` with sources → no `ozon-*` column keys; `:preview? true` → present.
- [ ] Unit test: `provenance-details` line text includes SKU, barcode, article and name of the mapped listing (`proposals/listing-fields`).
- [ ] Fail; implement: `ozon-columns` and `with-listing` only when `(and sources? preview?)`; provenance read model adds `:listing-fields` per mapping (load listings by id with `::products/listings-by-id`); `provenance-details` renders `{listing} → {item}` followed by `SKU …, barcode …, article …, name …` (new i18n key with ru Cyrillic).
- [ ] Commit `feat(operations): Ozon columns in Preview, listing facts in the expanded row`.

### Task 4: Store the listing image
**Files:** `src/tover/marketplace/sync/ozon.clj` `product` (`:276`), `sync/observations.clj` Observation + product write (`:83`, `:449`), `sync/model.clj` `ExternalProduct` schema + `external-products` set list (`:293`); `proposals/listing-fields`; tests `sync_ozon_test.clj`, `sync_test.clj`.
- [ ] Test `product-keeps-the-primary-image`: `(ozon/product {"id" 1 "primary_image" ["https://cdn1.ozone.ru/a.jpg"]})` → `:image "https://cdn1.ozone.ru/a.jpg"`; string form same; blank/missing → no key.
- [ ] Test: observing the same product twice with only the image changed records the new image and does not bump `:revision` (mirror the cost test).
- [ ] Fail; implement; `listing-fields` gains `:image` (blank string when absent; schema updated).
- [ ] Commit `feat(marketplace): keep the Ozon product image`.

### Task 5: Thumbnails on Operations and Stock
**Files:** new coeffect/read model `item-images` in `src/tover/marketplace/products/model.clj` (stock-item-id → image via `::mappings` + listings); `web.clj` `group-rows` product cell (`:325`), pending import lines via `listings`; stock table product cell (`src/tover/inventory/web.clj`); `inventory-grid.js` cell renderer (`cell.image` → `<img class="inventory-thumb" loading="lazy" alt="" referrerpolicy="no-referrer">` before text); `resources/public/stock.css`; tests in `operations_web_test.clj`, `web_test.clj`, browser `marketplace.spec.mjs`.
- [ ] Unit tests: a product cell of a line whose item maps to a listing with an image carries `:image`; an unresolved import line takes its listing's image; no listing → no `:image`.
- [ ] Same for a stock row.
- [ ] Browser: seeded listing with image (fixture URL served locally, e.g. `/assets/test-thumb.png`) shows `img.inventory-thumb` in «Товар».
- [ ] Fail; implement; commit `feat: Ozon thumbnails on operations and stock`.

### Task 6: Product pick prefills «Позиция»
**Files:** `web.clj` `item-options` (`:845`) and the `item` fn of the cell edit (`:102`); `group-rows` «Позиция» cell editable when the line has `:product-id` and no `:stock-item-id`; acceptance resolution of imported lines (`src/tover/inventory/acceptance/model.clj` `resolve-lines`, link facts in `marketplace/operations/model.clj`); tests `operations_web_test.clj`, `acceptance_test.clj` or `accepted_imports_test.clj`.
- [ ] Unit test: `item-options` with text "Бер" returns the product «Берет» (value `product:<id>`, label «Берет — новая позиция» / "Берет — new variant") besides its stock items.
- [ ] Unit test: editing an import line's item to a product keeps `:article`/`:barcodes`/`:unit` from the listing and sets `:product-id`, `:variant-label` = the Ozon article; picking a stock item afterwards clears them (Review Focus 4).
- [ ] Unit test: the «Позиция» cell of such a line shows the label and is editable (`variant-label` target).
- [ ] Acceptance test: submitting it registers a stock item under the product with that label, article and barcodes, and saves `External Product Mapped` to it; a taken label rejects naming the product (Review Focus 5).
- [ ] Fail; implement; commit `feat(operations): picking a product prefills the variant from Ozon`.

### Task 7: Unknown-listing lines show a name, not a raw SKU
**Files:** `src/tover/marketplace/operations/proposals.clj` (`:308` product-name fallback), shortage lines (`shortage-operation`); test `proposals_test.clj`.
- [ ] Reproduce with the dev data: why SKU `643080513` has no listing (look up the operation line and listings via REPL, read-only). Record finding in the ledger.
- [ ] Test the fix the finding calls for (e.g. resolve the listing through SKU aliases / the supply line's `offer_id` and name), RED→GREEN.
- [ ] Commit `fix(marketplace): …` per finding.

### Task 8: Verify and close
- [ ] Full gate and browser suites (marketplace, stock, operations, i18n).
- [ ] Self-review of the whole round; merge/push main.
- [ ] Board: the planned slices → `ready`, one dated comment on `Inventory Preview` listing commits; update `docs/board-sync.edn`, commit, push.
