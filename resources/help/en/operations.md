{:title "Operations" :routes ["/operations"] :slices ["06989df2-8ff0-4967-92b1-ea15fe2c1415" "180d97f7-7f7a-4a61-974c-4f6b6c7fd41e" "fb3e7b70-de1f-4947-828a-c79abba519cf" "f5eafad8-19ab-4f80-b086-ea048aecc95e" "c959320d-3330-4524-99cc-dd8a4cf8fe97"]}

# Operations

This page holds every stock movement in one table: purchases, sales, returns, transfers, production, defects, write-offs and payments. Each operation is a group of rows. A transfer shows as two rows: a red one leaving a warehouse and a green one arriving at the other.

## Recording an operation

1. Pick a kind from the "Add operation" menu, or start typing in the search line (⌘/Ctrl+K). The table switches to "Preview pending changes".
2. Fill in the cells: date, supplier or store, stock item, warehouse, quantity and price. Each cell is saved at once and the operation becomes pending: your colleagues see it, but stock does not change yet.
3. Tick the rows with "Include in submit". Tover checks the selection and marks cells with errors and warnings. Stock going below zero is a warning, not a block.
4. Press "Submit pending changes". An operation is accepted whole, with all its rows. New products, warehouses and suppliers (hovering such a cell shows "Will be created on submit") are added to the catalogues at the same moment.
5. If two operations on the same item fall on the same second and their order changes the result (a sale and a stock count, for example), Tover asks you to set their order and press "Accept in this order".

## Edit, cancel, copy

An accepted operation has "Edit", "Cancel operation" and "Copy". Each one creates a pending change that takes effect only once submitted. Until then a cancelled operation is marked "(will be cancelled)". An opening can be edited but not cancelled.

"Discard pending changes" deletes a pending operation for good. If it was an edit of an accepted operation, the operation itself stays as it was.

## Common pitfalls

- Outside Preview the table is read-only.
- Stock that was already in the warehouse before you started tracking is an "Opening". A new arrival is a "Purchase", and every purchase line needs a price.
- Preview opens with nothing ticked: choose the rows yourself. If a filter hides ticked rows, Tover asks whether to submit them too.

Operations from Ozon appear here too; see [Connecting Ozon](/help/marketplace). Resulting stock is on [Stock](/help/stock).
