{:title "Connecting Ozon" :routes ["/settings" "/settings/marketplace/:connection-id"] :slices ["511ce002-0000-4000-8000-000000000001" "511ce002-0000-4000-8000-000000000002" "511ce002-0000-4000-8000-000000000003" "511ce002-0000-4000-8000-000000000004" "511ce002-0000-4000-8000-000000000006" "511ce002-0000-4000-8000-000000000008" "511ce003-0000-4000-8000-000000000007" "10f67541-6fbb-4ff2-8ca3-affbbe894c31" "511ce007-0000-4000-8000-000000000002" "192ac1c0-c77a-4496-bbc2-4c7de55224a0" "511ce007-0000-4000-8000-00000000000a" "511ce007-0000-4000-8000-000000000006" "511ce005-0000-4000-8000-000000000002" "0109470c-62a6-4127-a0fa-f206dd5f88b8"]}

# Connecting Ozon

A connection links your workspace to an Ozon seller account. Tover only reads data and never changes anything in the seller account. An owner or admin can connect one.

## Connecting and getting started

![Marketplace connections in Settings](/help/img/en/marketplace.png)

1. Open "Settings", go to "Marketplace connections" and press "Connect a seller account". Enter the "Client ID" and "API key" from your Ozon seller account and press "Connect". Tover checks the key right away: it must be able to read at least products.
2. On the connection page, watch the "Sync" panel. Sync runs on a schedule, and "Sync now" starts one by hand. The collapsed "Covered until" table shows what is loaded and what this key cannot read.
3. The first load covers the last 30 days. When it finishes, Tover proposes opening stock at the start of those 30 days, once per store. You will see "Accept the opening stock first"; "Show" opens those rows on [Operations](/help/operations).
4. Every Ozon operation lands on the Operations page as an unticked pending row. The "From Ozon" filter finds them. Check the rows, tick the ones you want and press "Submit pending changes".
5. On submit, Tover creates missing products and warehouses from Ozon's listings and warehouses and remembers the link. If you already have the product, pick it in the row before submitting. Later syncs follow the saved links.

## Good to know

- Nothing is accepted automatically: stock changes only when you submit.
- Sync never overwrites your edits to a pending row.
- Each Ozon listing becomes a product of its own. When several listings of the store share a name, the product is named after its Ozon article.
- A removal from Ozon stock appears at once, even while it is on its way. You can submit it once Ozon states the date it arrived, or after you enter the date. When Ozon removes defective goods, the row's note says so.
- A supply Ozon accepted none of is not written off: the goods came back to you.
- When Ozon does not state where a supply came from, Tover fills in your only seller warehouse, else the last accepted supply's, else the default warehouse. The filled-in warehouse is marked in its cell.
- When Ozon holds fewer units of an item in a cluster than the loaded operations give, no opening stock is proposed. The connection page lists these lines under "Ozon holds fewer units than the loaded operations give".
- Mark seller warehouses that hold no goods (for example, ones for self-buyouts) on the connection page: in "Seller warehouses in Ozon" press "Mark as virtual". Tover then no longer proposes their sales or the returns of those sales.
- If you discard a pending Ozon operation, Tover won't propose it again, and your final stock will differ from Ozon.
- If the seller account's currency differs from the workspace currency, prices and costs from Ozon are left blank.
- If the key cannot read stock or operations, enter the opening stock by hand.
- After five failed syncs in a row, scheduling stops. Press "Sync now".
- When the key is about to expire or Ozon rejects it, use "Replace credentials". "Pause" and "Resume" stop and restart the sync.
