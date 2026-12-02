# Preview Feedback Round Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Apply the user's 2026-12-01/02 feedback on the Operations preview, the connection page and Ozon supplies.

**Architecture:** Server renders grid rows (`src/tover/inventory/operations/web.clj`), the browser adapter (`resources/public/operations.js`, `inventory-submit.js`, `inventory-grid.js`) paints them. Ozon supplies are translated in `src/tover/marketplace/sync/ozon.clj` and proposed in `src/tover/marketplace/operations/{model,proposals}.clj`.

**Tech Stack:** Clojure/Bel, Malli, Datastar, Jspreadsheet CE, Kaocha, Playwright.

**Spec:** the prooph board (workspace `ec484260-1c12-45d7-a8a7-f0af8e2fc520`), element details dated 2026-12-01/02 on:
- ch17 `Inventory Preview` (`872bd6b7-01a8-460a-ab34-c74697e7ce8b`, chapter `ceb8f7bf-8e6a-42e6-b74e-4f39138530b5`)
- ch45 `Inventory Review` (`dd70b3f0-bfbd-4570-8522-84c4b4fd1907`) and `Imported Operation Proposed` (`df0fec85-e294-4e39-8efc-015025805887`), chapter `c0de0000-0000-4000-8000-000000000007`
- ch40 `Connection Details` (`dd4a0549-b320-4477-8206-2eaaabbce825`), chapter `c0de0000-0000-4000-8000-000000000002`
Read only those elements (`get_element`), never the whole board. The board text wins over this plan where they differ.

## Global Constraints

- REPL-first per `AGENTS.md`: attach to the worktree nREPL (`clj-nrepl-eval --discover-ports`), apply with `(user/start!)`; never `:reload-all`. Never repair parens by hand (`clj-paren-repair`).
- Gate per task: `clojure -M:dev:test` 0 failures, `clojure -M:fmt check`, `clj-kondo --lint src dev .clj-kondo/hooks/datastar.clj` 0/0.
- Every new UI string has `en` and `ru` entries in `resources/i18n/messages.json`.
- Exact Russian copy: filter «Все операции» / «Пользовательские» / «Из Ozon»; column titles «Тип», «Товар», «Позиция»; marker tooltip «Будет создан при сохранении» for products, stock items and warehouses (EN "Will be created on submit"); shortage reason «недостача при приёмке Ozon» (EN "shortage at Ozon acceptance").
- «Позиция» stays the stock item; never rename stock item to product.
- No PRs; work in the worktree, merge to main at the end. No real Ozon calls; tests use fakes.
- Do not touch the user's uncommitted `dev/user.clj` in the main checkout.

## Review Focus

1. A transfer's two sub-rows (from/to) after the Товар/Позиция split: both rows keep aligned cells and the "to" row stays read-only except its warehouse.
2. A defect (брак) counterpart that will be created gets the marker too, not the old text.
3. Stable order: a new row added while editing appears without moving existing rows; Submit or reload re-sorts.
4. A supply whose lines all match declared quantities proposes no shortage row; one line short by 1 proposes exactly one write-off line of 1.
5. A trashed shortage row stays gone after a re-sync, while its supply transfer is unaffected (and the reverse).

---

### Task 1: Connection coverage table collapsed

**Files:** Modify `src/tover/marketplace/connections/web.clj` (the `management-table-wrap` coverage table, ~line 340); `resources/public/app.css` if a style is needed. Test `test/tover/marketplace/connections_web_test.clj`.

- [ ] Test `coverage-is-collapsed`: the connection page HTML wraps the coverage table in `<details` without the `open` attribute, and its `<summary>` text is "{n} of {m} unavailable" when n>0, else "Covered until {oldest covered-until}" (use `team/moment`), else "Not synced yet".
- [ ] Implement with native `<details>/<summary>`; ru: «{n} из {m} недоступны», «Загружено до {at}», «Ещё не синхронизировано».
- [ ] Gate, commit `feat(marketplace): coverage table collapsed by default`.

### Task 2: Grid labels, copy button, source filter

**Files:** `src/tover/inventory/operations/web.clj` (column titles ~520, actions ~452, `source-select` ~875, source filtering ~670 and ~748), `resources/i18n/messages.json`, `test/tover/inventory/operations_web_test.clj` (find with `grep -l source-select test`).

- [ ] Tests:
  - the operations "kind" column title is "Type" (ru «Тип»); use a new key "Type", leave the shared "Kind" key alone.
  - an unaccepted import row (`import:` entry with no accepted operation) has no `operation-copy` action; accepted ones and member drafts keep it.
  - `source-select` options are `["" "All operations"] ["member" "Members"] ["imported" "From Ozon"]` with one connection; with two connections each connection's option follows. ru «Все операции», «Пользовательские», «Из Ozon».
  - source `"member"` keeps only operations with no connection; `"imported"` only those with one.
- [ ] Implement; `"member"` must be accepted where the source parameter is validated (~748).
- [ ] Gate, commit `feat(operations): Type title, member/Ozon filter, no copy on unaccepted imports`.

### Task 3: Товар and Позиция columns; created marker

**Files:** `src/tover/inventory/operations/web.clj` (`names` ~176, `named` ~245, item cells in the line rows ~297-332, column list ~520), `resources/public/stock.css`, `resources/public/operations.js` if column keys are listed there, i18n, tests in the operations web test.

**Interfaces — Produces:** column keys `"product"` (title "Product"/«Товар») before `"item"` (title "Stock item"/«Позиция»); CSS class `operations-will-create` with `:title` "Will be created on submit".

- [ ] Tests:
  - a line of a stock item of product "Берет" with variant "оливковый" renders product cell "Берет" and Позиция cell "оливковый"; a stock item without a variant shows an empty Позиция cell.
  - the product cell carries the goods picker editor (picks a stock item, as the old item cell did); Позиция is read-only.
  - an unresolved Ozon line shows the Ozon product name in Товар with class `operations-will-create` and title "Will be created on submit", and no "(will be created)" text anywhere in the row; a new warehouse cell likewise; a defect counterpart likewise.
- [ ] Implement; remove the "(will be created)" / "(warehouse will be created)" keys if nothing else uses them. CSS: green corner triangle like `stock-finding-warning` (stock.css:169) using `var(--iw-green)`.
- [ ] Update browser specs that assert "(will be created)" (`test/browser/marketplace.spec.mjs`, `operations.spec.mjs`) to assert the class instead; run `npx playwright test -c marketplace.config.mjs` in `test/browser`.
- [ ] Gate, commit `feat(operations): product and stock item columns, created marker`.

### Task 4: Ozon columns and article on imported rows

**Files:** `src/tover/inventory/operations/web.clj`, data from the import proposal/provenance read already used by `import-note` (~595) and `connector-source` (~669); tests.

**Interfaces — Produces:** hideable column keys `"ozon-sku"`, `"ozon-barcode"`, `"ozon-article"`, `"ozon-name"` (titles "Ozon SKU", "Barcode", "Ozon article", "Ozon name"; ru «SKU Ozon», «Штрихкод», «Артикул Ozon», «Название в Ozon»), read-only, blank on member rows.

- [ ] Tests: an imported sale line of listing SKU 123, offer "beret-ol", barcode "460000", name "Берет оливковый" fills the four cells, for both an unresolved line and one resolved to an existing stock item; «Артикул» shows the stock item's article, or the Ozon offer id when the line has no stock item; member rows have the four cells blank.
- [ ] Implement; columns hide through the existing column chooser like the others.
- [ ] Gate, commit `feat(operations): Ozon columns on imported rows`.

### Task 5: Missing cells highlighted; marks on their own cell

**Files:** `import-note` (~595) and `source-cell` (~576) in `operations/web.clj`; `reviewMarks` in `resources/public/inventory-submit.js:12`; the mark painting in `operations.js` (~173); tests.

- [ ] Tests (Clojure): an import row missing "actual time" marks its date cell, "line quantity" marks each line's empty quantity cell, "warehouse"/"receiving warehouse" marks the empty warehouse cell, each with class `stock-finding stock-finding-missing` and no "Missing: …" text in any title; findings that are not missing facts keep the source-cell warning. A cell filled by the member loses the mark.
- [ ] Browser test (marketplace spec): a transfer whose from-warehouse is empty, ticked, shows the problem mark on the from row's warehouse cell, not on the operation's last row.
- [ ] Implement: a review problem with field `from-warehouse`/`to-warehouse`/`warehouse` and no line maps to that cell on the row that shows it.
- [ ] Gate, commit `fix(operations): mark missing and problem cells where they are`.

### Task 6: Stable row order while editing

**Files:** `resources/public/operations.js` (refresh/model apply), maybe `inventory-submit.js`; browser test in `test/browser/operations.spec.mjs`.

- [ ] Browser test `editing keeps row order`: in preview, edit the date of the second of three pending rows so it would sort first; the row stays second; after Submit or reload, server order applies.
- [ ] Implement: keep the group order of the current page in the element; on a refresh, groups already shown keep their position, new groups take their server position relative to their server neighbours; reset on Submit, mode change, filter change and reload.
- [ ] Run `npx playwright test -c stock.config.mjs` and the marketplace config; gate; commit `fix(operations): rows keep their place while editing`.

### Task 7: Ozon supplies — completed only, Ozon date, source prefill, shortage row

**Files:** `src/tover/marketplace/sync/ozon.clj` (`supply` ~677, `operation` ~521), `src/tover/marketplace/operations/{model,proposals}.clj` (`assess`, `entry-kind` ~130, proposal building), `src/tover/marketplace/provenance.clj` (aside markers), tests `test/tover/marketplace/{ozon,proposals,operations}_test.clj` (find exact names with grep).

**Interfaces — Produces:** shortage entry id `import:<source-operation-id>/shortage` (a sibling of the supply's import entry), kind Write-off, reason "shortage at Ozon acceptance"/«недостача при приёмке Ozon».

- [ ] Tests:
  - a supply with status other than `COMPLETED` proposes nothing (draft, ready, in transit, acceptance, reports awaiting, cancelled, rejected).
  - a `COMPLETED` supply's `occurred-at` is the order's `state_updated_date`; without one, the row is proposed with "actual time" missing.
  - from-warehouse: Ozon's seller warehouse when stated; else the from-warehouse of this connection's latest accepted supply transfer; else empty with "warehouse" missing.
  - lines declared 25/approved 24 and 10/10: the transfer moves 24 and 10; one shortage entry with one Write-off line of 1 from the same from-warehouse, same date, unticked like other import rows. Surplus (26 of 25) moves 26, no shortage entry.
  - trashing the shortage entry keeps it away after a re-sync and does not affect the transfer; trashing the transfer does not remove the shortage.
- [ ] Implement. Keep "one entry per source operation" for the transfer; the shortage is the documented exception (board, 2026-12-02).
- [ ] Gate, commit `feat(marketplace): supplies proposed when Ozon completes them, with shortage row`.

### Task 8: Browser suites and board

- [ ] In `test/browser`: `npx playwright test -c marketplace.config.mjs`, `-c stock.config.mjs` (stock and operations), `-c i18n.config.mjs`; all pass.
- [ ] Controller only (not an implementer): set the four slices to `ready`, add a dated comment on each element listing the commits, update `docs/board-sync.edn`.
