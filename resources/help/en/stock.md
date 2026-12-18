{:title "Stock" :routes ["/"] :slices ["837ad357-e16c-4157-b3d0-dfa0c8df594d" "f86d083e-97e4-419e-9985-677751cf61c0"]}

# Stock

The stock table shows how many units of each stock item are in each warehouse. One row is one stock item; rows of the same product are grouped together. Warehouses are columns, and "Total" sums them.

## Read mode

The table is read-only and shows accepted stock only. The "Quantity" / "Money" switch shows value instead of units. Stock without a unit cost shows a dash, and totals that include such cells carry a corner mark.

In the "Actions" column:

- "History" opens every accepted operation of the item for the chosen period under the row;
- "Edit" moves the row into the preview, where you can change it.

## Changing stock

1. Press "Edit" on a row, or "Preview pending changes" in the toolbar.
2. In a warehouse cell with nothing accepted yet, enter the opening stock. If the warehouse already has history, enter what you counted: Tover records a correction for the difference.
3. Fill in "Occurred at" and "Reason".
4. Check the rows: a changed cell shows the accepted value, an arrow and the new one, such as 5 → 7. Then press "Submit pending changes".

Until you submit, changes are pending: everyone in the workspace sees them in the preview, but they do not change stock.

## A new stock item

The "+" button ("Add stock item") on the product's first row adds a draft line to the preview. Fill in the variant, article, barcodes and unit, then the stock per warehouse. The unit cannot change after the first accepted record.

## If something looks wrong

- The table did not load: press "Retry". An empty table does not mean there is no stock.
- A product is missing: check the "Hide products without stock items" filter.
- Purchases, sales and other movements are entered on [Operations](/help/operations), not here.
