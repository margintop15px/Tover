# Ozon returns warehouse, openings without zeros, accepted-only stock

**Goal:** implement the eight board slices set to `planned` on 2026-12-17 (chapter 45 and 13 · Inspect accepted stock).

**Spec:** the board. The sections dated 2026-12-17 in `Propose Imported Operation`, `Ozon Opening Stock Calculation`,
`Propose Ozon Opening Stock`, `Stock Differences`, `Propose Detected Move` and `Stock Workbench`.

**Execution:** inline, test first, one commit per task; full suite, fmt, kondo and browser suites at the end.

**Central decision:** the returns warehouse is an external place `<connection>:ozon-returns:returns` that Tover derives
and never stores as observed. It resolves, links and is shared between stores exactly like an Ozon cluster, so a renamed
Tover warehouse stays linked.

## Tasks

- [ ] **1 · Place and links.** `observations/WarehouseType` gains `ozon-returns`. `provenance/cluster-key`, `sharing?`,
  `exclusive?` and `opening-links` treat it like a cluster. A line whose member chose another linked warehouse does not
  relink the returns place. Tests: `provenance_test`, `accepted_imports_test`.
- [ ] **2 · Proposals.** FBO return received by Ozon goes to the returns place; a sale or removal from an unclustered Ozon
  warehouse leaves it, once the store's clusters are known. A supply to an unclustered warehouse still lacks one.
  `REPORTS_CONFIRMATION_AWAITING` and `REPORT_REJECTED` are proposed like `COMPLETED`, shortage included. The sync
  states their time; a stated supply time never changes. The row names the unclustered Ozon warehouse.
  Tests: `proposals_test`, `sync_ozon_test`, `sync_test`, `operations_test`.
- [ ] **3 · Calculation.** Places as in task 2; stock in unclustered warehouses belongs to the returns place; only lines
  above 0 are proposed; "moved between clusters" goes away. Tests: `calculation_test`, `model_test`, `web_test`.
- [ ] **4 · One-time recalculation.** A stored calculation without `:rules 2` is calculated again from its own start,
  snapshot and stated stock (the figures of that snapshot may have expired). Only untouched pending entries change: new
  quantities, no zero lines, no empty entries. Tests: `openings/model_test`.
- [ ] **5 · Moves from returns.** When an item's differences sum above 0 and the returns warehouse holds it, the surplus
  moves from there, dated at the first snapshot that showed it. Tests: `moves_test`.
- [ ] **6 · Stock page.** Reading shows accepted stock only; pending work shows in Preview. Different Ozon listings or
  articles are separate new rows. Empty state with a link to the pending operations. Tests: `inventory` web tests,
  `stock.spec.mjs`.
- [ ] **7 · Docs, full checks, merge, board statuses.**

## Review focus

- A store whose clusters were never read must not send every sale to the returns warehouse.
- Accepted records get no correction because of the new rules.
- A member's chosen warehouse on one return must not relink the returns place.
- An opening a member edited, accepted or deleted stays as it is.
