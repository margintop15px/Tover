# Preview feedback round 2 — design

Approved by the user 2026-12-02; recorded on the board (chapters 13, 17, 18/19, 41, 45). The board is the authority; this note is the builder's summary.

## Why
A long Preview with pre-ticked rows hides what will be submitted. Normal mode repeats the whole Ozon diff and Ozon columns that only matter while reviewing. Members recognise goods by picture. Ozon names are specific listings; Tover products are generic («Берет»), and the variant is what tells listings apart.

## What
1. **Selection.** Preview opens with nothing ticked, member rows included. A tri-state select-all checkbox heads the tick column and acts on the rows the filter shows.
2. **Normal mode** lists accepted operations only. An accepted operation with a pending revision keeps accepted → pending. New pending operations appear only in Preview; the eye button shows their count.
3. **Ozon columns** (SKU, barcode, article, name) are Preview columns only. In normal mode the expanded row (Revisions and source) of an accepted imported operation shows them per line.
4. **Thumbnail.** Sync stores the listing's main image URL (Ozon `primary_image`, already in `/v3/product/info/list`). The «Товар» cell shows a small picture on Operations and Stock for any line or item linked to a listing. Loaded from Ozon's servers by the browser.
5. **«Позиция» prefill.** The «Товар» picker offers products as well as stock items. On an Ozon row, picking a product fills «Позиция» with the Ozon article as a new variant (editable); Submit registers that stock item under the product and links the listing to it. Picking a stock item behaves as today. Nothing picked: as today.
6. **Bug.** Lines whose listing Tover cannot find show the raw SKU as product (seen on supply/shortage rows); show the best name available.

## Approaches
One sensible way: each point extends the existing piece it touches (grid selection, `groups`, `with-listing`, the product observation, the goods picker and the 32a new-item intent). No new pages or models beyond an image lookup by stock item.

## Non-goals
Image upload or caching; images for hand-made products; guessing variants from attributes.
