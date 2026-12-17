(ns tover.inventory.web
  "Board chapters 13, 14, 15, 16, 17 and 32a · The stock page: the stock table with Units / Money, shared opening and
  correction drafts saved on each cell commit, review of the selected drafts and acceptance, and an item's history below its row.
  The browser side is `stock-workbench` in `stock.js`; every action answers with a command descriptor."
  (:require
    [bel.core :refer [defaction defpage defstream defview]]
    [bel.expressions :refer [->expr]]
    [bel.runtime :as runtime]
    [charred.api :as charred]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mu]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.movements :as movements]
    [tover.inventory.openings :as openings]
    [tover.inventory.references :as references]
    [tover.inventory.stock-items.model :as stock-items]
    [tover.inventory.stock.model :as stock]
    [tover.inventory.valuation :as valuation]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.provenance :as provenance]
    [tover.shared.i18n :as i18n]
    [tover.shared.schema :as schema]
    [tover.shared.ui.core :as ui]
    [tover.workspaces.currency.model :as currency])
  (:import
    [clojure.lang ExceptionInfo]
    [java.time Duration Instant]))


(def ^:private access
  {:tover/access :workspace})


;; Stock table


(defn- amount
  {:malli/schema [:=> [:cat [:maybe decimal?] :string] :string]}
  [value currency]
  (if value (valuation/display-amount value currency) (i18n/t "not specified")))


;; Pending opening lines are drawn into the stock table: a typed quantity
;; saves a one-line opening for that item and warehouse; the unit cost and a new item's details apply to all its lines.


(defn- pending-lines
  "Every pending opening line with its entry's id, revision, time and reason, the accepted opening it amends, and how
  many lines the entry has."
  {:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  [entries]
  (for [{:keys [entry-id revision occurred-at reason amends default-date lines]} entries
        line lines]
    (cond-> (assoc line :entry-id entry-id :revision revision :occurred-at (some-> occurred-at str) :reason reason
                   :line-count (count lines))
      amends (assoc :amends amends)
      default-date (assoc :default-date true))))


(defn- line-values
  {:malli/schema [:=> [:cat [:maybe :map]] :map]}
  [line]
  (into {} (remove (comp nil? val))
        {"line-id"      (:line-id line)
         "quantity"     (some-> (:quantity line) str)                  "unit-cost" (some-> (:unit-cost line) str)
         "occurred-at"  (:occurred-at line) "reason" (:reason line) "article"    (:article line)
         "barcodes"     (some->> (:barcodes line) seq (str/join ", ")) "unit"      (:unit line)
         "category-id"  (:category-id line) "store-id" (:store-id line) "amends" (:amends line)
         "default-date" (when (:default-date line) "true")}))


(defn- decimal
  {:malli/schema [:=> [:cat :any] [:maybe decimal?]]}
  [value]
  (try (some-> value str str/trim not-empty bigdec) (catch NumberFormatException _ nil)))


(def ^:private item-fields
  [["article" "Article" 120] ["barcodes" "Barcodes" 160] ["unit" "Unit" 70]])


(def ^:private no-warehouse
  "The column of pending lines whose warehouse is missing or not a column yet."
  "no-warehouse")


(defn- blocked?
  "A line without a warehouse cannot be submitted."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [line]
  (not (or (:warehouse-id line) (:warehouse-name line))))


(defn- item-row
  "One stock item row: product, category and store, item, its details and unit cost, a cell per warehouse and Total
  (units or amount), then in Preview the row's occurrence time and reason, and the row actions. Outside Preview the row
  is read-only: its actions are History and Edit, which opens it in Preview. Preview is always in units."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [mode currency warehouses preview? stores]}
   {:keys [id className product-cells label label-cell details details-editable? base locked? accepted lines item correction correction-id
           default-warehouse operations replaced]}]
  (let [money?      (and (= "money" mode) (not preview?))
        archived?   (:archived? item)
        ;; An existing row's counts and stock item changes go to its one Correction entry (chapter 15).
        counts      (into {} (map (juxt :warehouse-id identity)) (:lines correction))
        change      (first (:changes correction))
        ctarget     (fn [path field extra shared?]
                      {:type   "stock-cell" :id id :rowId id :path path :field field :entry correction-id :revision (:revision correction 0)
                       :shared (boolean shared?)
                       :values (merge {"kind" "correction" "stock-item-id" id "line-id" (str correction-id "/change")}
                                      (when-let [at (:occurred-at correction)] {"occurred-at" (str at)})
                                      extra)})
        count-q     (reduce + 0 (for [[w l] counts] (- (:quantity l) (get-in accepted [:cells w :quantity] 0))))
        money       #(amount % currency)
        column      (into {} (map (juxt :id :id)) warehouses)
        by-w        (group-by #(column (:warehouse-id %) no-warehouse) lines)
        entries     (vec (for [l lines] {:entry  (:entry-id l) :revision (:revision l)
                                         :values (merge base {"warehouse-id" (:warehouse-id l)} (line-values l))}))
        ;; A pending amendment of an accepted opening replaces its accepted lines (chapter 14 § Opening amendment).
        pend-q      (- (reduce + 0 (keep (comp decimal :quantity) lines)) (:quantity replaced 0))
        amending    (filter :amends lines)
        mover       (when (= 1 (count amending)) (first amending))
        costs       (distinct (keep (comp decimal :unit-cost) lines))
        pend-v      (- (reduce + 0M (for [l lines :let [q (decimal (:quantity l)) c (decimal (:unit-cost l))] :when (and q c)] (* q c)))
                       (:value replaced 0M))
        acc-q       (get-in accepted [:total :quantity] 0)
        acc-v       (get-in accepted [:total :value] 0M)
        average     (openings/average-cost (vals (:cells accepted)))
        ;; Board 13 · in Money, stock without a valuation says so, and a total holding some of it says so.
        in-stock    (remove (comp zero? :quantity) (vals (:cells accepted)))
        valued?     (boolean (some :value in-stock))
        unvalued?   (not-every? :value in-stock)
        store-name  (into {} (map (juxt :store-id :name)) stores)
        editor      (fn [path]
                      (case path
                        "unit" {:type "select" :allowEmpty true :options (into [{:value "" :label ""}] (map #(hash-map :value % :label (i18n/unit-label %))) stock-items/units)}
                        "store-id" {:type    "select" :allowEmpty true
                                    :options (into [{:value "" :label ""}]
                                                   (for [r (sort-by (comp records/name-key :name) stores) :when (= "active" (:status r))]
                                                     {:value (:store-id r) :label (:name r)}))}
                        {:type "text"}))
        shown       (fn [path value]
                      (case path "unit" (i18n/unit-label value) "store-id" (store-name value) value))
        pending     (fn [path]
                      (case path
                        "article" (:article change)
                        "unit" (:unit change)
                        "store-id" (:store-id change)
                        "barcodes" (when (some #(contains? change %) [:barcodes-added :barcodes-removed])
                                     (str/join ", " (concat (remove (set (:barcodes-removed change)) (:barcodes item)) (:barcodes-added change))))))
        field       (fn [path value]
                      (cond-> {:value (or value "")}
                        item (merge (let [now (pending path)]
                                      (cond-> {:value (or now value "")}
                                        now (assoc :prefix (str (if (seq value) (or (shown path value) value) "—") " → ") :className "stock-cell-pending")
                                        (and (#{"unit" "store-id"} path) now) (assoc :display (or (shown path now) now)))))
                        (and item (not archived?) (not (and (= "unit" path) (:unit-locked? item))))
                        (assoc :editor (editor path) :target (ctarget path path {} true))
                        (and item (= "unit" path) (:unit-locked? item))
                        (assoc :readOnly true :title (i18n/t "The unit is fixed once the item has stock history. Another unit needs another stock item and Production."))
                        (and (#{"unit" "store-id"} path) (not (pending path))) (assoc :display (or (shown path value) ""))
                        (= :blank details-editable?) (assoc :editor (editor path) :target {:type "stock-new-field" :id id :rowId id :path path})
                        (true? details-editable?) (assoc :editor (editor path)
                                                         :target {:type "stock-item-field" :id id :rowId id :path path :field path :entries entries})))
        cost        (cond-> {:value     (cond (= 1 (count costs)) (str (first costs))
                                              (and (empty? lines) average) (money average)
                                              :else "")
                             :className (str "inventory-cell-number" (when (seq costs) " stock-cell-pending"))
                             :editor    {:type "decimal"}
                             :title     (if (seq lines) (i18n/t "Unit cost of the pending openings") (i18n/t "Enter a quantity first"))
                             :target    {:type "stock-item-field" :id id :rowId id :path "unit-cost" :field "unit-cost" :entries entries}}
                  ;; A new row keeps its cost until the first quantity saves it with the opening.
                      (= :blank details-editable?) (assoc :value (get details "unit-cost" "") :title (i18n/t "Unit cost")
                                                          :target {:type "stock-new-field" :id id :rowId id :path "unit-cost"})
                      (and (empty? lines) (not= :blank details-editable?)) (assoc :readOnly true))
        row-change  (fn [label icon field value]
                      (assoc (ctarget "item" field {} true) :type "stock-row-change" :label label :icon icon :value value))
        row-actions (cond-> []
                      (and (not preview?) (not= "stock-new-row" className)) (conj {:type "stock-edit" :id id :label (i18n/t "Edit") :icon "✎"})
                      (and preview? item archived?) (conj (if (:restore change)
                                                            (row-change (i18n/t "Keep archived") "×" "restore" "")
                                                            (row-change (i18n/t "Restore") "↺" "restore" "true")))
                      (and preview? item (not archived?)) (conj (assoc (row-change (i18n/t "Move to another product") "⇄" "move-to" nil) :current (:product-id item))
                                                                (if (:archive change)
                                                                  (row-change (i18n/t "Keep") "×" "archive" "")
                                                                  (row-change (i18n/t "Archive") "−" "archive" "true")))
                      (and preview? (or (seq lines) correction))
                      (conj {:type    "stock-discard-row" :id id :label (i18n/t "Discard pending changes")
                             :icon    "🗑"
                             :entries (concat
                                        (for [[entry ls] (group-by :entry-id lines)
                                              l          (if (< (count ls) (:line-count (first ls))) ls (take 1 ls))]
                                          {:entry  entry :revision (:revision l) :line (:line-id l)
                                           :shared (< (count ls) (:line-count l)) :values (line-values l)})
                                        (when correction
                                          [{:entry (:entry-id correction) :revision (:revision correction) :shared false :values {}}]))}))
        ;; Each saved entry of the row (its openings, its correction) takes the row's occurrence time and reason.
        row-entries (vec (distinct (concat (for [l lines] {:entry (:entry-id l) :revision (:revision l)})
                                           (when (:revision correction) [{:entry (:entry-id correction) :revision (:revision correction)}]))))
        described   {"occurred-at" (or (:occurred-at (first lines)) (some-> (:occurred-at correction) str))
                     "reason"      (or (:reason (first lines)) (:reason correction))}
        describe    (fn [path editor]
                      (cond
                        (seq row-entries)
                        {:value  (or (described path) "") :editor editor
                         :target {:type "stock-describe-row" :id id :rowId id :path path :field path :entries row-entries}}
                        :else {:value (or (described path) "") :readOnly true :title (i18n/t "Enter a change first")}))
        w-cell      (fn [{w :id gone? :archived?}]
                      (let [ls    (by-w w)
                            line  (first ls)
                            cell  (get-in accepted [:cells w])
                            shown (cond money? (if (and cell (not (zero? (:quantity cell)))) (money (:value cell)) "")
                                        cell (str (:quantity cell)) :else "")
                            count (counts w)
                            moved (get operations w)]
                        (cond
                          ;; An amended opening moves to the warehouse whose cell takes its quantity.
                          ;; A pending count keeps its cell, and a locked row moves nothing.
                          (and mover item (not money?) (nil? line) (nil? count) (not locked?) (not gone?) (not archived?))
                          (cond-> {:value     (if moved (str (+ (:quantity cell 0) (reduce + (map :change moved)))) shown)
                                   :className "inventory-cell-number" :editor {:type "quantity"}
                                   :title     (i18n/t "Enter a quantity to move the opening to this warehouse.")
                                   :target    {:type     "stock-cell" :id id :rowId id :path w :field "quantity" :entry (:entry-id mover)
                                               :revision (:revision mover) :shared (< 1 (:line-count mover 1))
                                               :values   (merge base (line-values mover) {"warehouse-id" w}) :extra {"warehouse-id" w}}}
                            moved (assoc :prefix (str (if (seq shown) shown "0") " → ") :className "inventory-cell-number stock-cell-pending"))

                          (and item (not money?) (:history? cell) (nil? line) (not gone?) (not archived?))
                        ;; Accepted history here: the cell takes a counted balance.
                          ;; Clearing a count withdraws it, and the cell shows the accepted balance again.
                          (cond-> {:value  shown :cleared shown :className "inventory-cell-number" :editor {:type "quantity"}
                                   :title  (i18n/t "Counted balance. Accepted now: {p0}" {:p0 shown})
                                   :target (ctarget w "quantity" {"warehouse-id" w "line-id" (or (:line-id count) (str correction-id "/" w))}
                                                    (or change (seq (dissoc counts w))))}
                            count (assoc :value (str (:quantity count)) :prefix (str shown " → ") :className "inventory-cell-number stock-cell-pending"))

                          :else
                          (cond-> {:value shown :className (if (= w default-warehouse) "inventory-cell-number stock-default-warehouse" "inventory-cell-number")}
                            (and (not money?) (or (= no-warehouse w) (next ls))) (assoc :readOnly true)
                            (not (or money? (= no-warehouse w) (next ls)))
                            (assoc :editor {:type "quantity"}
                                   :target {:type   "stock-cell" :id           id :rowId id :path w :field "quantity"
                                            :entry  (:entry-id line) :revision (or (:revision line) 0) :shared (< 1 (:line-count line 1))
                                            :values (merge base {"warehouse-id" w} (line-values line))})
                            (and (not money?) (or locked? archived?)) (assoc :readOnly true)
                            (and (= w default-warehouse) (nil? line)) (assoc :title (i18n/t "This product's default warehouse"))
                            (and (not money?) (nil? line) gone?)
                            (assoc :readOnly true :title (i18n/t "This warehouse is archived. Restore it to add stock."))
                          ;; Pending purchases and sales are submitted from Operations; here they only show their effect.
                            (and (not money?) (get operations w) (nil? line) (nil? count))
                            (assoc :value (str (+ (:quantity cell 0) (reduce + (map :change (operations w)))))
                                   :prefix (str (if (seq shown) shown "0") " → ") :className "inventory-cell-number stock-cell-pending" :readOnly true
                                   :title (str/join "\n" (cons (i18n/t "Pending operations, submitted from Operations:")
                                                               (map :label (operations w)))))
                            line (assoc :value (if money?
                                                 (money (reduce + 0M (for [l ls] (* (or (decimal (:unit-cost l)) 0M) (or (decimal (:quantity l)) 0M)))))
                                                 (if (some :quantity ls) (str (reduce + 0 (keep (comp decimal :quantity) ls))) ""))
                                        :prefix "+" :className "inventory-cell-number stock-cell-pending"
                                        :title (cond (next ls) (i18n/t "Several pending openings. Only one can be accepted.")
                                                     (= no-warehouse w) (or (:warehouse-name line) (i18n/t "Warehouse is missing."))
                                                     :else (i18n/t "Pending opening. Accepted now: {p0}" {:p0 (if (seq shown) shown "0")})))
                            (and line (:amends line) (not (next ls)) (not money?))
                            (assoc :prefix (str (if (seq shown) shown "0") " → ")
                                   :title (i18n/t "Pending amendment of the opening. Accepted now: {p0}" {:p0 (if (seq shown) shown "0")}))))))]
    {:id    id :label label :className className
     :cells (-> (if preview?
                  ;; In preview each row with pending openings can be left for a later submit, or discarded.
                  [(if (or correction (some (complement blocked?) lines)) {:selection {:id id :label (i18n/t "Include in submit")}} {:value ""})]
                  ;; Read mode opens an item's history from the first column.
                  [(if item {:value "" :actions [{:type "item-history" :id (:stock-item-id item) :label (i18n/t "History")}]} {:value ""})])
                (into (or product-cells (repeat 3 {:value ""})))
                (conj (field "store-id" (get details "store-id")))
                (conj (or label-cell
                          (let [marks   (cond-> []
                                          (:archive change) (conj (i18n/t "archive pending"))
                                          (:restore change) (conj (i18n/t "restore pending"))
                                          (:product-id change) (conj (i18n/t "move pending"))
                                          archived? (conj (i18n/t "(archived)")))
                                variant (:variant-label item)]
                            (cond-> {:value label}
                              (and item (not archived?)) (assoc :value (or variant "") :display label :editor {:type "text"}
                                                                :target (ctarget "item" "variant" {} true))
                              (contains? change :variant-label) (assoc :value (:variant-label change) :display (:variant-label change)
                                                                       :prefix (str (if (seq variant) variant "—") " → ") :className "stock-cell-pending")
                              (seq marks) (update :display #(str (or % label) " · " (str/join ", " marks)))))))
                (into (map (fn [[path]] (field path (get details path)))) item-fields)
                (conj cost)
                (into (map w-cell) warehouses)
                (conj (cond-> {:value     (cond (not money?) (str (+ acc-q pend-q count-q))
                                                (and unvalued? (not valued?) (empty? lines)) (money nil)
                                                :else (money (+ acc-v pend-v)))
                               :className (str "inventory-cell-number stock-total" (when (or (seq lines) (seq counts)) " stock-cell-pending"))}
                        (seq lines) (assoc :title (i18n/t "Includes pending openings"))
                        (and (not money?) (seq counts)) (assoc :title (i18n/t "Includes pending changes"))
                        (and money? unvalued? (or valued? (seq lines)))
                        (-> (assoc :title (i18n/t "Includes unvalued stock")) (update :className str " stock-finding stock-finding-info"))))
                (into (when preview? [(describe "occurred-at" {:type "date"}) (describe "reason" {:type "text"})]))
                (conj {:value "" :className "stock-row-actions" :actions row-actions})
                (as-> cells (if preview? cells (mapv #(dissoc % :editor :target) cells))))}))


(defn reason-label
  "A reason as the member reads it: the ones an import writes are translated, any other text stays as typed."
  {:malli/schema [:=> [:cat [:maybe :string]] :string]}
  [reason]
  (if (#{proposals/disposed-reason proposals/shortage-reason} reason) (i18n/t reason) (or reason "")))


(defn kind-label
  "The member's name of an entry or record kind; a payment by its direction."
  {:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] :string]}
  [kind direction]
  (case kind
    "purchase" (i18n/t "Purchase")
    "sale" (i18n/t "Sale")
    "customer-return" (i18n/t "Customer return")
    "supplier-return" (i18n/t "Supplier return")
    "transfer" (i18n/t "Transfer")
    "production" (i18n/t "Production")
    "defect" (i18n/t "Defect")
    "write-off" (i18n/t "Write-off")
    "payment" (case direction "in" (i18n/t "Payment received") "out" (i18n/t "Payment made") (i18n/t "Payment"))
    "opening" (i18n/t "Opening")
    "correction" (i18n/t "Correction")
    (or kind "")))


(defn entry-names
  "A member-readable name per pending entry: kind, then the item, warehouse and quantity of its first line or change.
  The quantity tells apart tied entries on one item and warehouse. A line of an item still to be created names its
  product (by name, or by id through `item`) and variant."
  {:malli/schema [:=> [:cat [:sequential :map] :map :map] :map]}
  [entries item warehouse]
  (into {} (for [{:keys [entry-id kind lines changes]} entries
                 :let [{:keys [stock-item-id product-id product-name variant-label warehouse-id quantity]} (or (first lines) (first changes))
                       named (or (some-> stock-item-id item)
                                 (not-empty (str/join " / " (remove str/blank? [(or product-name (some-> product-id item)) variant-label]))))]]
             [entry-id (str/join " · " (remove str/blank? [(kind-label (or kind "opening") nil)
                                                           named (some-> warehouse-id warehouse) (some-> quantity str)]))])))


(def ^:private problem-text
  {:occurred-at-missing "Occurrence time is missing." :quantity-missing           "Quantity is missing."
   :warehouse-missing   "Warehouse is missing." :item-missing "Stock item is missing."
   :unit-cost-missing   "Unit cost is missing."
   :second-opening      "This stock item already has an opening in this warehouse."
   :opening-not-first   "An opening must come first in its stock timeline."
   :archived-reference  "Restore the archived record first." :new-reference       "Will be created on acceptance."
   :similar-reference   "A record with a similar name exists." :duplicate-variant "This product already has this variant."
   :insufficient-stock  "Not enough stock." :barcode-conflict "This barcode belongs to another product."
   :article-conflict    "This article belongs to another product."})


(defn finding-text
  "The member's message for one draft finding (chapter 16), naming related records where the rule gives them.
  `names` maps ids to names under `:warehouse`, `:product`, `:item` and `:entry`."
  {:malli/schema [:=> [:cat :map :map] :string]}
  [{:keys [code related]} {:keys [warehouse product item entry]}]
  (case code
    :new-reference (i18n/t "Will be created on acceptance.")
    :similar-reference (i18n/t "Did you mean {p0}?" {:p0 (or (:name related) (i18n/t "the record proposed in another pending entry"))})
    :duplicate-variant (i18n/t "This variant already exists.")
    :insufficient-stock (i18n/t "Exceeds available stock.")
    :barcode-conflict (i18n/t "This barcode belongs to {p0}." {:p0 (or (:name related) (:owner-product related) (i18n/t "another product"))})
    :article-conflict (i18n/t "This article belongs to {p0}." {:p0 (or (:name related) (:owner-product related) (i18n/t "another product"))})
    :unit-locked (i18n/t "The unit is locked by stock history.")
    :archive-blocked (cond
                       (:warehouse-id related)
                       (let [w (:warehouse-id related)] (i18n/t "Cannot archive: stock in {p0}. Count it to 0 there first." {:p0 (warehouse w w)}))
                       ;; Board 46: the shipment by its marketplace number (`Posting P1`).
                       (:source-operation-id related)
                       (i18n/t "Cannot archive: {p0} is in transit." {:p0 (provenance/shipment-label (:source-operation-id related))})
                       (get entry (:other-entry-id related)) (i18n/t "Cannot archive: pending {p0}." {:p0 (get entry (:other-entry-id related))})
                       :else (i18n/t "Cannot archive: another pending entry names this item."))
    :restore-needs-product (i18n/t "Restore the product first.")
    :move-conflict (let [what (or (:value related) (:variant-label related) (some-> (:product-id related) (#(product % %))) "")]
                     (if-let [other (:other-item related)]
                       (i18n/t "The move conflicts with {p0}, kept by {p1}." {:p0 what :p1 (get item other other)})
                       (i18n/t "The move conflicts with {p0}." {:p0 what})))
    :field-conflict (i18n/t "Another pending entry changes this field.")
    (i18n/t (problem-text code "Check this value."))))


(def ^:private change-codes
  #{:unit-locked :archive-blocked :restore-needs-product :move-conflict :field-conflict :duplicate-variant :uniqueness-conflict})


(def ^:private finding-column
  "The column a finding's field shows in; `:warehouse` is the line's warehouse column."
  {:quantity      :warehouse  :warehouse-id :warehouse :warehouse-name :warehouse :product-name "product"  :product-id "item"
   :variant-label "item"      :status       "item"     :article        "article"  :barcodes     "barcodes" :unit       "unit"
   :unit-cost     "unit-cost" :store-id     "store"})


(def ^:private levels
  {:info 0 :warning 1 :error 2})


(defn- mark-findings
  "Every finding as a marker and message on its cell; the row's item cell carries the row's highest level."
  {:malli/schema [:=> [:cat [:vector :map] [:sequential :string] [:sequential :map] :map :map] [:vector :map]]}
  [rows column-keys findings row-of names]
  (let [known (set column-keys)
        place (fn [{:keys [entry-id line-id stock-item-id field]}]
                (let [{:keys [row warehouse]} (if line-id (row-of [entry-id line-id]) {:row stock-item-id})
                      column                  (finding-column field "item")]
                  (when row [row (if (= :warehouse column) (if (known warehouse) warehouse no-warehouse) column)])))
        found (group-by place findings)
        mark  (fn [cell fs extra]
                (let [level (name (apply max-key levels (map :level fs)))]
                  (-> cell
                      (update :className #(str/join " " (remove str/blank? [% "stock-finding" (str "stock-finding-" level) extra])))
                      (assoc :title (str/join "\n" (remove str/blank? (cons (:title cell) (distinct (map #(finding-text % names) fs)))))))))]
    (mapv (fn [{:keys [id cells] :as row}]
            (let [all (mapcat #(get found [id %]) column-keys)]
              (if (empty? all)
                row
                (let [top (name (apply max-key levels (map :level all)))]
                  (assoc row :cells (mapv (fn [k cell]
                                            (let [fs (get found [id k])]
                                              (cond (seq fs) (mark cell fs (when (= "item" k) (str "stock-row-" top)))
                                                    (= "item" k) (update cell :className #(str/trim (str % " stock-row-" top)))
                                                    :else cell)))
                                          column-keys cells))))))
          rows)))


(defn cell-text
  {:malli/schema [:=> [:cat :map] :string]}
  [cell]
  (str (:prefix cell) (or (:display cell) (:value cell))))


(defn- condition?
  "One filter condition of the column filter popup, compared ignoring case."
  {:malli/schema [:=> [:cat :string :map] :boolean]}
  [text {:keys [type value]}]
  (let [text (records/name-key (str/trim text)) value (records/name-key (str/trim (str value)))]
    (case type
      "empty" (str/blank? text) "notEmpty" (not (str/blank? text))
      "eq" (= text value) "notEq" (not= text value)
      "begins" (str/starts-with? text value) "contains" (str/includes? text value) "notContains" (not (str/includes? text value))
      true)))


(defn matches?
  "Conditions joined left to right by each condition's `relation` (and / or) to the next."
  {:malli/schema [:=> [:cat :string [:sequential :map]] :boolean]}
  [text conditions]
  (if (empty? conditions)
    true
    (reduce (fn [result [previous condition]]
              (if (= "or" (:relation previous)) (or result (condition? text condition)) (and result (condition? text condition))))
            (condition? text (first conditions))
            (partition 2 1 conditions))))


(def ^:private product-keys
  "Columns that belong to the product: one value per product, spanning its stock items."
  ["product" "category"])


(defn- arrange
  "Groups `[rows]` sorted and filtered by column. Product columns compare per product; number columns sum the
  product's rows; other columns compare the product's first row and also order rows within the product. A filter keeps
  the rows that match; a product with no matching row is dropped. A new stock item row stays last in its product."
  {:malli/schema [:=> [:cat [:sequential [:sequential :map]] [:sequential :string] [:set :string] :map] [:sequential [:sequential :map]]]}
  [groups column-keys numbers {:keys [sort direction filters]}]
  (let [at      (into {} (map-indexed (fn [i k] [k i])) column-keys)
        text    (fn [row k] (some->> (at k) (nth (:cells row)) cell-text))
        number  (fn [row k] (or (some->> (at k) (nth (:cells row)) :value decimal) 0M))
        blank?  #(= "stock-new-row" (:className %))
        filters (for [[k conditions] filters :let [k (name k)] :when (and (at k) (seq conditions))] [k conditions])
        product (filter (comp (set product-keys) first) filters)
        own     (remove (comp (set product-keys) first) filters)
        keep?   (fn [row] (every? (fn [[k conditions]] (matches? (text row k) conditions)) own))
        rows-of (fn [rows] (if (seq own) (let [found (filter #(and (not (blank? %)) (keep? %)) rows)] (when (seq found) (concat found (filter blank? rows)))) rows))
        groups  (keep (fn [rows]
                        (when (every? (fn [[k conditions]] (matches? (text (first rows) k) conditions)) product)
                          (seq (rows-of rows))))
                      groups)
        k       (some-> sort name)
        order   (if (= "desc" direction) #(compare %2 %1) compare)]
    (cond
      (not (at k)) groups
      (numbers k) (sort-by (fn [rows] (reduce + 0M (map #(number % k) rows))) order groups)
      ((set product-keys) k) (sort-by #(records/name-key (text (first %) k)) order groups)
      :else (->> groups
                 (map (fn [rows] (let [{fresh true real false} (group-by blank? rows)]
                                   (concat (sort-by #(records/name-key (text % k)) order real) fresh))))
                 (sort-by #(records/name-key (or (text (first %) k) "")) order)))))


(defn- product-key
  "The product of a line of a new stock item: its id, or its typed name."
  {:malli/schema [:=> [:cat :map] :string]}
  [{:keys [product-id product-name]}]
  (or product-id (str "name:" (some-> product-name str/trim not-empty (str/replace #"\s+" " ") records/name-key))))


(defn- with-new-rows
  "Pending lines with `:new-row`, the row of a stock item still to be created: its product and variant. Lines of
  different Ozon cards or with different articles are different stock items; the first article keeps the plain id, so a
  typed one does not move its row."
  {:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  [lines]
  (let [plain         #(str "new:" (product-key %) ":" (some-> (:variant-label %) str/trim))
        card          (comp provenance/opening-listing :entry-id)
        article       #(some-> (:article %) str/trim not-empty)
        first-article (reduce (fn [found line] (cond-> found (and (article line) (not (card line)) (not (found (plain line)))) (assoc (plain line) (article line))))
                              {} (remove :stock-item-id lines))]
    (for [line lines]
      (cond-> line
        (not (:stock-item-id line))
        (assoc :new-row (str (plain line)
                             (cond (card line) (str ":" (card line))
                                   (and (article line) (not= (article line) (first-article (plain line)))) (str ":" (article line)))))))))


(defn- pending-rows
  "Every pending opening and correction with its row, shown or filtered out; `lines` are the openings' lines."
  {:malli/schema [:=> [:cat [:sequential :map] [:sequential :map]] [:vector :map]]}
  [lines corrections]
  (vec (concat
         (distinct (for [{:keys [entry-id revision stock-item-id new-row] :as line} lines]
                     (cond-> {:entry-id entry-id :revision revision :rowId (or stock-item-id new-row)}
                       (blocked? line) (assoc :blocked true))))
         (for [{:keys [entry-id revision lines changes]} corrections]
           {:entry-id entry-id :revision revision :rowId (or (:stock-item-id (first lines)) (:stock-item-id (first changes)))}))))


(defn- no-stock
  "What the table says instead of rows while nothing is accepted: with a link to the pending operations, if any."
  {:malli/schema [:=> [:cat [:sequential :map] :boolean] [:maybe :map]]}
  [products pending?]
  (when (every? (comp empty? :cells) (mapcat :items products))
    (cond-> {:text (i18n/t "No accepted stock yet")}
      pending? (assoc :link {:href "/operations" :text (i18n/t "Pending operations")}))))


(defn stock-grid
  "The stock table as one grid: a row per stock item under its product (merged with the product's category), its store,
  the item's details, a column per warehouse, Total and the row actions. Outside Preview it is read-only; Edit opens a
  row in Preview (`:editing` in the scope), where every cell is editable and each product offers a new stock item row.
  Pending work shows in Preview only; `:pending` lists it in both, and `:empty` says that nothing is accepted. Draft `findings` mark the cells they concern; `:sort`,
  `:direction` and `:filters` order and narrow the products."
  {:malli/schema [:=> [:cat :map [:map [:mode [:enum "units" "money"]]]] :map]}
  [{:keys [warehouses products currency]} {:keys [mode scope entries findings stock-items categories stores images] :as options}]
  (let [{:keys [productId itemId productName newRow pending addTo newRowId]} scope
        preview? (boolean pending)
        all-pending (pending-rows (with-new-rows (pending-lines (filter #(= "opening" (:kind % "opening")) entries))) (filter #(= "correction" (:kind %)) entries))
        nothing (when-not (or preview? productId itemId) (no-stock products (boolean (seq entries))))
        entries (if preview? entries [])
        findings (if preview? findings [])
        editing (set (:editing scope))
        lines (with-new-rows (pending-lines (filter #(= "opening" (:kind % "opening")) entries)))
        ;; ponytail: one Correction per row; a second member's correction of the same item only shows in Submit.
        corrections (filter #(= "correction" (:kind %)) entries)
        operations (group-by :stock-item-id
                             (for [{:keys [kind stock-item-id warehouse-id change] :as line}
                                   (concat (movements/lines-of (or stock-items []) (remove (comp #{"opening" "correction"} :kind) entries))
                                           ;; A pending revision or cancellation takes its accepted lines back.
                                           (for [{:keys [kind replaces]} entries line replaces]
                                             (-> line (dissoc :unit-cost) (assoc :kind kind :change (- (:quantity-change line 0))))))
                                   :when (and stock-item-id warehouse-id (int? change) (not (:new-item? line)))]
                               {:stock-item-id stock-item-id :warehouse-id warehouse-id :change change
                                :label         (str (kind-label kind nil) " " (if (neg? change) "−" "+") (abs change))}))
        replaced (update-vals (group-by :stock-item-id (for [{:keys [kind replaces]} entries :when (= "opening" kind) l replaces] l))
                              (fn [ls] {:quantity (reduce + 0 (keep :quantity-change ls))
                                        :value    (reduce + 0M (for [l ls :when (:unit-cost l)] (* (:quantity-change l 0) (bigdec (:unit-cost l)))))}))
        corrected (into {} (for [{:keys [lines changes] :as c} (reverse corrections)
                                 :let [item (or (:stock-item-id (first lines)) (:stock-item-id (first changes)))]
                                 :when item]
                             [item c]))
        known (set (map :id warehouses))
        warehouses (cond-> (vec warehouses)
                     (not-every? (comp known :warehouse-id) lines) (conj {:id no-warehouse :name (i18n/t "No warehouse")}))
        at-item (group-by :stock-item-id (filter :stock-item-id lines))
        key #(some-> % str/trim not-empty (str/replace #"\s+" " ") records/name-key)
        new-lines (group-by product-key (remove :stock-item-id lines))
        ctx {:mode mode :currency currency :warehouses warehouses :preview? preview? :stores stores}
        category-name (into {} (map (juxt :category-id :name)) categories)
        choices (fn [rows id-key] (into [{:value "" :label ""}]
                                        (for [r (sort-by (comp records/name-key :name) rows) :when (= "active" (:status r))]
                                          {:value (get r id-key) :label (:name r)})))
        ;; A new product's category goes on each of its pending lines, or waits in the scope for its first line.
        product-cells (fn [label {:keys [category-id]} target]
                        (let [pick (fn [field value names rows id-key]
                                     (cond-> {:value (or value "") :display (or (names value) "")}
                                       target (assoc :editor {:type "select" :allowEmpty true :options (choices rows id-key)}
                                                     :target (assoc target :path field :field field))))]
                          [{:value ""}
                           {:value label :className "stock-product-cell"}
                           (pick "category-id" category-id category-name categories :category-id)]))
        new-rows (fn [group base-of]
                   (for [ls   (vals (group-by :new-row (new-lines group)))
                         :let [variant (or (some-> (:variant-label (first ls)) str/trim) "")]]
                     {:id      (:new-row (first ls))    :label             (if (seq variant) variant (i18n/t "New stock item"))
                      :details (line-values (first ls)) :details-editable? true :base (base-of variant) :lines ls}))
        typed-keys ["article" "barcodes" "unit" "unit-cost" "category-id" "store-id"]
        blank-row (fn [group base taken]
                    (let [id    (str "new-row:" group)
                          own?  (= id newRowId)
                          typed (when (and own? (not (contains? taken (key (:variant scope))))) (not-empty (:variant scope)))
                          ready (or typed (contains? base "product"))
                          given (when own? (select-keys (update-keys scope name) typed-keys))]
                      {:id                id :className             "stock-new-row"                  :label (or typed "") :details given
                       :details-editable? :blank :default-warehouse (when own? (:warehouseId scope))
                       :base              (merge base given {"variant" (or typed "")})
                       :locked?           (not ready)
                       :label-cell        {:value   (or typed "") :editor {:type "text"} :className (if typed "stock-variant-cell" "stock-variant-cell stock-variant-empty")
                                           :display (or typed (i18n/t "+ New stock item: type its variant"))
                                           :target  {:type "stock-new-field" :id id :rowId id :path "item"}}}))
        ;; A product shows the new stock item row when picked from the search or after its +.
        blank? (fn [product-id] (boolean (and newRow (= (or productId addTo) product-id))))
        existing (for [{:keys [product-id name archived? items] :as p} products
                       :when (or (nil? productId) (= productId product-id))
                       :let [items (cond->> items itemId (filter #(= itemId (:stock-item-id %))))
                             taken (into (set (map (comp key :variant-label) items)) (map (comp key :variant-label)) (new-lines product-id))
                             rows (concat (for [{:keys [stock-item-id variant-label article barcodes unit store-id] :as item} items
                                                :let [correction (corrected stock-item-id)]]
                                            {:id            stock-item-id :label (or (not-empty variant-label) name)
                                             :details       {"article" article "barcodes" (str/join ", " barcodes) "unit" unit "store-id" store-id}
                                             :base          {"stock-item-id" stock-item-id} :accepted       {:cells (:cells item) :total (:total item)}
                                             :lines         (at-item stock-item-id)
                                             :operations    (group-by :warehouse-id (operations stock-item-id))
                                             :replaced      (replaced stock-item-id)
                                             :item          (assoc item :product-id product-id) :correction correction
                                             :correction-id (or (:entry-id correction) (str "correction-" (random-uuid)))})
                                          (when-not itemId (new-rows product-id #(hash-map "product-id" product-id "variant" %)))
                                          (when (and (blank? product-id) (not archived?)) [(blank-row product-id {"product-id" product-id} taken)]))]
                       :when (or (seq rows) (not itemId))]
                   {:id    product-id :add (when-not archived? product-id)
                    ;; Round 2: the picture of the Ozon listing linked to one of its stock items, in its own column.
                    :cells (cond-> (product-cells (if archived? (str name " " (i18n/t "(archived)")) name) p nil)
                             (some (or images {}) (map :stock-item-id items)) (assoc-in [0 :image] (some images (map :stock-item-id items))))
                    :rows  (if (seq rows) rows [{:id (str "product:" product-id) :label "" :base {} :locked? true}])})
        created (for [[group ls] new-lines
                      :when      (str/starts-with? group "name:")
                      :let       [label (:product-name (first ls))
                                  entries (vec (for [l ls] {:entry  (:entry-id l) :revision (:revision l)
                                                            :values (merge {"product" label "variant" (or (:variant-label l) "") "warehouse-id" (:warehouse-id l)}
                                                                           (line-values l))}))]
                      :when      (and (nil? productId) (nil? itemId))]
                  {:id    group :named label :add group
                   :cells (product-cells label (first ls) {:type "stock-item-field" :id (str "product-of:" group) :rowId (str "new-row:" group) :entries entries})
                   :rows  (concat (new-rows group #(hash-map "product" label "variant" %))
                                  (when (or (blank? group) (and productName (= (key productName) (key label)))) [(blank-row group {"product" label} #{})]))})
        fresh (when (and productName (not (some #(= (str "name:" (key productName)) %) (keys new-lines))))
                [{:id    "new" :named productName
                  :cells (product-cells productName (when (= "new-row:new" newRowId) {:category-id (:category-id scope)})
                                        {:type "stock-new-field" :id "new-row:new" :rowId "new-row:new"})
                  :rows  [(blank-row "new" {"product" productName} #{})]}])
        ;; The product being created comes first; it does not filter the table.
        named? (fn [{:keys [named]}] (and productName named (= (key productName) (key named))))
        real? (fn [row] (or (seq (:lines row)) (:correction row) (editing (:id row))))
        groups (cond->> (let [all (concat created fresh existing)] (concat (filter named? all) (remove named? all)))
                 preview? (keep (fn [{:keys [id rows named] :as group}]
                                  (when (or named (some real? rows) (editing (str "product:" id)) (some #(= newRowId (:id %)) rows))
                                    (assoc group :rows (filter #(or (real? %) (= "stock-new-row" (:className %))) rows))))))
        columns (-> (if preview? [{:key "select" :label "" :width 40}] [{:key "expand" :label "" :width 36}])
                    (conj {:key "thumb" :label "" :width 36}
                          {:key "product" :label (i18n/t "Product") :width 200 :fixed true :required true}
                          {:key "category" :label (i18n/t "Category") :width 140}
                          {:key "store" :label (i18n/t "Store") :width 140}
                          {:key "item" :label (i18n/t "Stock item") :width 160 :required true})
                    (into (map (fn [[k label width]] {:key k :label (i18n/t label) :width width})) item-fields)
                    (conj {:key "unit-cost" :label (i18n/t "Unit cost") :width 110})
                    (into (map #(hash-map :key (:id %) :label (:name %) :width 100 :fixed true)) warehouses)
                    (conj {:key "total" :label (i18n/t "Total") :width 110 :fixed true})
                    (into (when preview? [{:key "occurred-at" :label (i18n/t "Occurred at") :width 170 :fixed true}
                                          {:key "reason" :label (i18n/t "Reason") :width 180 :fixed true}]))
                    (conj {:key "actions" :label "" :width 110})
                    (->> (mapv #(cond-> % (not (#{"select" "expand" "actions" "thumb"} (:key %))) (assoc :sortKey (:key %) :filterKey (:key %))))))
        column-keys (mapv :key columns)
        numbers (into #{"unit-cost" "total"} (map :id) warehouses)
        offset 1
        built (arrange (for [{:keys [cells rows add]} groups]
                         (map #(assoc (item-row ctx (assoc % :product-cells cells)) :add add) rows))
                       column-keys numbers options)
        ;; Product cells show once per product, spanning its rows; its first row's + adds a stock item.
        built (for [rows built]
                (map-indexed (fn [i {:keys [add] :as row}]
                               (cond-> (dissoc row :add)
                                 (pos? i) (update :cells #(reduce (fn [cells x] (assoc cells x {:value ""})) % (range offset (+ offset 3))))
                                 (and (zero? i) add) (update :cells #(update-in % [(dec (count %)) :actions] (fnil conj [])
                                                                                {:type "stock-add-item" :id add :label (i18n/t "Add stock item") :icon "+"}))))
                             rows))
        new-row-of (into {} (map (juxt (juxt :entry-id :line-id) :new-row)) lines)
        row-of (into {} (for [{:keys [entry-id kind] :as entry} entries
                              {:keys [line-id stock-item-id variant-label warehouse-id] :as line} (:lines entry)]
                          [[entry-id line-id]
                           {:row       (if (or stock-item-id (= "correction" kind))
                                         stock-item-id
                                         (or (new-row-of [entry-id line-id]) (str "new:" (product-key line) ":" (or (some-> variant-label str/trim) ""))))
                            :warehouse warehouse-id}]))
        item-names (into {} (for [{:keys [name items]} products {:keys [stock-item-id variant-label]} items]
                              [stock-item-id (str name (when (not-empty variant-label) (str " / " variant-label)))]))
        warehouse-names (into {} (map (juxt :id :name)) warehouses)
        names {:warehouse warehouse-names :product (into {} (map (juxt :product-id :name)) products) :item item-names
               :entry     (entry-names entries (merge (into {} (map (juxt :product-id :name)) products) item-names) warehouse-names)}
        rows (mark-findings (vec (map-indexed #(assoc %2 :rowIndex %1 :groupIndex %1 :groupId (:id %2)) (apply concat built)))
                            column-keys
                            ;; What blocks review marks its cell too, so a refused Submit points at what to fill in.
                            (concat findings
                                    (for [{:keys [entry-id blockers]} entries b blockers :when (:line-id b)]
                                      (assoc b :entry-id entry-id :level :error)))
                            row-of names)
        merges (second (reduce (fn [[start acc] group]
                                 [(+ start (count group))
                                  (cond-> acc (< 1 (count group)) (into (for [x (range offset (+ offset 3))] {:row start :col x :rowspan (count group)})))])
                               [0 []] built))]
    (cond-> {:id          "stock"     :editable true :rowHeaders false :merges merges :editStates [] :showPrevious false
             :layoutScope "stock"
             :pending     all-pending
             :columns     columns
             :rows        rows}
      nothing (assoc :empty nothing))))


(defn problem-message
  "Submit's message for one review problem: change problems in the words of their findings, others from the rejection."
  {:malli/schema [:=> [:cat :map :map] :string]}
  [{:keys [code field line-id] :as p} names]
  (if (and (nil? line-id) (change-codes code))
    (finding-text {:code    (if (= :uniqueness-conflict code) (if (= :barcodes field) :barcode-conflict :article-conflict) code)
                   :related (dissoc p :entry-id :line-id :stock-item-id :field :code)}
                  names)
    (if-let [negative (and (= :negative-balance code) (:occurred-at p))]
      (str (i18n/t "Stock would go below zero.") " "
           (i18n/t "{p0} in {p1} would go below zero on {p2}."
                   {:p0 (get (:item names) (:stock-item-id p) (:stock-item-id p))     :p1 (get (:warehouse names) (:warehouse-id p) (:warehouse-id p))
                    :p2 (str (str/replace (subs (str negative) 0 16) "T" " ") " UTC")})
           (when (:opening-entry-id p) (str " " (i18n/t "There is an opening that is not accepted yet."))))
      (let [text (i18n/t (or (problem-text (:cause p)) (problem-text code) (second (acceptance/rejection code)) "Check this value."))]
        (cond
          ;; The rule names the Tover warehouse another Ozon warehouse already maps to.
          (= :fbo-warehouse-taken code) (i18n/t "Already used for another Ozon warehouse: {warehouse}."
                                                {:warehouse (get (:warehouse names) (:warehouse-id p) (:warehouse-id p))})
          ;; Board 17, 2026-12-02: names the existing variant and its article.
          (= :variant-article-differs code) (i18n/t "{item} already has article {article}. Pick that stock item, or rename the variant."
                                                    {:item (get (:item names) (:stock-item-id p) (:stock-item-id p)) :article (:article p "")})
          (get (:entry names) (:entry-id p)) (str (get (:entry names) (:entry-id p)) ": " text)
          :else text)))))


(defn- same-name?
  {:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] :boolean]}
  [a b]
  (let [k #(some-> % str/trim not-empty (str/replace #"\s+" " ") records/name-key)]
    (boolean (and (k a) (= (k a) (k b))))))


(defn entry-input
  "The `Save Shared Inventory Entry` input for one draft row. Typed names resolve to an active record of exactly that
  name; anything else is the intent to register it on acceptance. The entry's other `saved` lines are kept."
  {:malli/schema [:function [:=> [:cat :map :uuid :string :int :map] :map]
                  [:=> [:cat :map :uuid :string :int :map [:maybe [:sequential :map]]] :map]]}
  ([catalogue workspace-id entry-id revision values] (entry-input catalogue workspace-id entry-id revision values nil))
  ([{:keys [products stock-items warehouses]} workspace-id entry-id revision values saved]
   (let [v         #(some-> (get values %) str/trim not-empty)
         active    #(filter (comp #{"active"} :status) %)
         by-id     (fn [k rows] (some #(when (= (v k) (str (get % (keyword k)))) %) rows))
         product   (or (by-id "product-id" products) (some #(when (same-name? (v "product") (:name %)) %) (active products)))
         item      (or (by-id "stock-item-id" stock-items)
                       (when product
                         (some #(when (and (= (:product-id product) (:product-id %))
                                           (= (some-> (v "variant") records/name-key) (some-> (:variant-label %) str/trim not-empty records/name-key)))
                                  %)
                               (active stock-items))))
         warehouse (or (by-id "warehouse-id" warehouses) (some #(when (same-name? (v "warehouse") (:name %)) %) (active warehouses)))
         codes     (some->> (v "barcodes") (re-seq #"[^,\s]+") (remove #{"0"}) vec not-empty)
         line      (cond-> {:line-id (or (v "line-id") (str entry-id "-0"))}
                     item (assoc :stock-item-id (:stock-item-id item))
                     (and (not item) product) (assoc :product-id (:product-id product))
                     (and (not item) (not product) (v "product")) (assoc :product-name (v "product"))
                     (and (not item) (not product) (v "product") (v "category-id")) (assoc :category-id (v "category-id"))
                     (and (not item) (v "store-id")) (assoc :store-id (v "store-id"))
                     (and (not item) (v "variant")) (assoc :variant-label (v "variant"))
                     (and (not item) (v "article")) (assoc :article (v "article"))
                     (and (not item) codes) (assoc :barcodes codes)
                     (and (not item) (v "unit")) (assoc :unit (v "unit"))
                     warehouse (assoc :warehouse-id (:warehouse-id warehouse))
                     (and (not warehouse) (v "warehouse")) (assoc :warehouse-name (v "warehouse"))
                     (v "quantity") (assoc :quantity (v "quantity"))
                     (v "unit-cost") (assoc :unit-cost (v "unit-cost")))
         same?     (comp #{(:line-id line)} :line-id)
         lines     (cond (v "remove") (vec (remove same? saved))
                         (some same? saved) (mapv #(if (same? %) line %) saved)
                         :else (conj (vec saved) line))]
     (cond-> {:workspace-id workspace-id :entry-id entry-id :kind "opening" :lines lines}
       (pos? revision) (assoc :expected-revision revision)
       (v "occurred-at") (assoc :occurred-at (v "occurred-at"))
       (v "reason") (assoc :reason (v "reason"))
       (v "default-date") (assoc :default-date true)
       (v "amends") (assoc :amends (v "amends"))))))


;; One Correction entry per stock row: its counts and its stock item's changes (chapter 15).


(def ^:private change-keys
  [["variant" :variant-label] ["article" :article] ["unit" :unit] ["store-id" :store-id]])


(defn correction-input
  "The `Save Shared Inventory Entry` input of a row's Correction. `values` carry one edit over the `saved` entry: a
  count for a warehouse (blank removes it), or stock item fields, barcodes, `move-to` (a product id or name), `archive` or
  `restore`. A value equal to the accepted one drops that change; nil when nothing is left to save."
  {:malli/schema [:=> [:cat :map :uuid :string :int :map [:maybe :map]] [:maybe :map]]}
  [{:keys [products stock-items barcodes]} workspace-id entry-id revision values saved]
  (let [v        #(some-> (get values %) str/trim)
        item-id  (v "stock-item-id")
        item     (some #(when (= item-id (:stock-item-id %)) %) stock-items)
        lines    (vec (:lines saved))
        lines    (if-let [w (not-empty (v "warehouse-id"))]
                   (let [line-id (or (not-empty (v "line-id")) (str entry-id "/" w))
                         same?   (comp #{line-id} :line-id)
                         line    {:line-id line-id :stock-item-id item-id :warehouse-id w :quantity (v "quantity")}]
                     (cond (or (v "remove") (str/blank? (v "quantity"))) (vec (remove same? lines))
                           (some same? lines) (mapv #(if (same? %) line %) lines)
                           :else (conj lines line)))
                   lines)
        accepted (set (keep #(when (= item-id (:stock-item-id %)) (:barcode %)) barcodes))
        typed    (when (contains? values "barcodes") (set (some->> (v "barcodes") (re-seq #"[^,\s]+") (remove #{"0"}))))
        ;; Move names a product by id (the dialog) or by name.
        product  (when-let [target (not-empty (v "move-to"))]
                   (let [active (filter #(= "active" (:status %)) products)]
                     (or (some #(when (= target (:product-id %)) %) active) (some #(when (same-name? target (:name %)) %) active))))
        put      (fn [change k value unchanged?] (if unchanged? (dissoc change k) (assoc change k value)))
        change   (as-> (or (some #(when (= item-id (:stock-item-id %)) %) (:changes saved)) {:stock-item-id item-id}) change
                   (reduce (fn [change [key field]]
                             (cond-> change
                               (contains? values key) (put field (v key) (= (v key) (or (get item field) "")))))
                           change change-keys)
                   (cond-> change
                     typed (-> (put :barcodes-added (vec (sort (remove accepted typed))) (empty? (remove accepted typed)))
                               (put :barcodes-removed (vec (sort (remove typed accepted))) (empty? (remove typed accepted))))
                     (contains? values "move-to") (put :product-id (or (:product-id product) (v "move-to"))
                                                       (or (str/blank? (v "move-to")) (= (:product-id product) (:product-id item))))
                     (contains? values "archive") (put :archive true (str/blank? (v "archive")))
                     (contains? values "restore") (put :restore true (str/blank? (v "restore")))))
        changes  (into (vec (remove #(= item-id (:stock-item-id %)) (:changes saved))) (when (next change) [change]))]
    (when (or (seq lines) (seq changes))
      (cond-> {:workspace-id workspace-id :entry-id entry-id :kind "correction" :lines lines :changes changes}
        (pos? revision) (assoc :expected-revision revision)
        (not-empty (v "occurred-at")) (assoc :occurred-at (v "occurred-at"))
        (:reason saved) (assoc :reason (:reason saved))))))


;; Reads


(defn read-or-nil
  "A read model's answer, or nil when it cannot be read: unavailable stock is never shown as empty."
  {:malli/schema [:=> [:cat :map :qualified-keyword :map] :any]}
  [context id input]
  (try (runtime/read-model context id input)
       (catch ExceptionInfo error
         (if (or (:status (ex-data error)) (= :forbidden (:type (ex-data error))))
           (throw error)
           (do (mu/log ::read-failed :read-model id :error-type (:type (ex-data error))) nil)))))


(defn- json
  {:malli/schema [:=> [:cat :any] :string]}
  [value]
  (charred/write-json-str value))


(defn- table-model
  "The stock grid, or nil when stock or pending work cannot be read."
  {:malli/schema [:function [:=> [:cat :map :string :boolean [:maybe :map]] [:maybe :map]]
                  [:=> [:cat :map :string :boolean [:maybe :map] :boolean] [:maybe :map]]
                  [:=> [:cat :map :string :boolean [:maybe :map] :boolean :map] [:maybe :map]]]}
  ([context mode hide-empty? scope] (table-model context mode hide-empty? scope false {}))
  ([context mode hide-empty? scope show-archived?] (table-model context mode hide-empty? scope show-archived? {}))
  ([context mode hide-empty? scope show-archived? order]
   (let [table     (read-or-nil context ::stock/stock-table (cond-> {:hide-empty? hide-empty?} show-archived? (assoc :show-archived? true)))
         work      (read-or-nil context ::entries/pending-entries {})
         catalogue (read-or-nil context ::references/draft-catalogue {})
         entries   (:entries work)]
     (when (and table work catalogue)
       (assoc (stock-grid table (merge order {:mode        mode :scope scope :entries entries :findings (:findings work)
                                              :stock-items (:stock-items catalogue) :categories (:categories catalogue)
                                              :stores      (:stores catalogue)
                                              ;; Round 2: unreadable, products show no Ozon picture.
                                              :images      (:images (read-or-nil context :tover.marketplace.products.model/stock-item-images {}))}))
              ;; Move offers every active product, also those the table hides for having no stock items.
              :moveTargets (vec (for [{:keys [product-id name status]} (sort-by (comp records/name-key :name) (:products catalogue))
                                      :when (= "active" status)]
                                  {:id product-id :name name})))))))


(defview table
  {:route-data access
   :schema     [:map [:requestId :string] [:mode [:enum "units" "money"]] [:hideEmpty :boolean] [:showArchived {:optional true} :boolean]
                [:filter {:optional true} [:maybe :map]] [:sort {:optional true} [:maybe :string]]
                [:direction {:optional true} [:maybe [:enum "asc" "desc"]]] [:filters {:optional true} [:maybe :map]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {scope :filter :keys [requestId mode hideEmpty showArchived sort direction filters]} :input}]
  {:type :signals
   :data {:_stockTableJson (json {:requestId requestId
                                  :model     (table-model context mode (and hideEmpty (not (:pending scope)) (empty? (select-keys scope [:productId :itemId])))
                                                          scope (boolean showArchived) {:sort sort :direction direction :filters filters})})}})


(defn suggestions
  "The picker's answer: stock items and products from `references/suggest`, or `:failed` when the catalogue could not
  be read, so a lookup failure is never shown as no match."
  {:malli/schema [:=> [:cat [:maybe :map] :string] :map]}
  [catalogue text]
  (if-not catalogue
    {:text text :failed true :options []}
    {:text    text
     :exact   (boolean (some #(and (= "active" (:status %)) (same-name? text (:name %))) (:products catalogue)))
     :options (vec (for [{:keys [kind id label fill]} (take 12 (when-not (str/blank? text) (references/suggest text catalogue)))]
                     (if (= "product" kind)
                       (cond-> {:kind "product" :id id :label label}
                         (:warehouse-id fill) (assoc :warehouseId (:warehouse-id fill)))
                       ;; A barcode match is shown, so the member sees why the item was found.
                       (let [matched (filter #(str/includes? % (str/trim text)) (:barcodes fill))]
                         (cond-> {:kind "item" :id id :productId (:product-id fill) :label label}
                           (seq matched) (assoc :hint (str/join ", " matched)))))))}))


(defview suggest
  {:route-data access :schema [:map [:requestId :string] [:text [:string {:max 200}]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId text]} :input}]
  {:type :signals
   :data {:_stockSuggestJson (json (assoc (suggestions (read-or-nil context ::references/draft-catalogue {}) text) :requestId requestId))}})


(defn- labels
  "Display names for the ids a review mentions: catalogue records and the registrations it proposes."
  {:malli/schema [:=> [:cat :map [:sequential :map]] :map]}
  [{:keys [products stock-items warehouses]} registrations]
  (let [names (into {} (map (juxt :product-id :name)) products)]
    (merge names
           (into {} (map (juxt :warehouse-id :name)) warehouses)
           (into {} (map (fn [{:keys [stock-item-id product-id variant-label]}]
                           [stock-item-id (str (names product-id) (when (not-empty variant-label) (str " / " variant-label)))]))
                 stock-items)
           (into {} (map (juxt :id :label)) registrations))))


(defview review
  {:route-data access
   :schema     [:map [:requestId :string] [:selection [:vector [:map [:entry-id :string] [:revision :int]]]] [:order [:vector :string]]
                [:ordered {:optional true} :boolean] [:check {:optional true} :boolean]]
   :query      (fn [context input] {:context context :input input})}
  ;; Marketplace 7: a selection check answers on its own signal, so it never overwrites Submit's answer.
  [{:keys [context] {:keys [requestId selection order ordered check]} :input}]
  (let [result    (read-or-nil context ::acceptance/inventory-review {:selection selection :order order :ordered? (boolean ordered)})
        catalogue (read-or-nil context ::references/draft-catalogue {})
        work      (read-or-nil context ::entries/pending-entries {})
        label     (when (and result catalogue) (labels catalogue (:registrations result)))
        currency  (or (:currency (read-or-nil context ::currency/workspace-currency {})) "EUR")]
    {:type :signals
     :data {(if check :_stockCheckJson :_stockReviewJson)
            (json {:requestId  requestId :selection selection :order order :ordered (boolean ordered)
                   :entryNames (when (and label work) (entry-names (:entries work) label label))
                   :review     (when label
                                 (-> result
                                     (update :effects (partial mapv #(assoc % :item (label (:stock-item-id %)) :warehouse (label (:warehouse-id %))
                                                                            :valueBefore (some-> (:value-before %) (amount currency))
                                                                            :valueAfter (some-> (:value-after %) (amount currency)))))
                                     (update :registrations (partial mapv #(update % :type (fn [t] (i18n/t (str/capitalize (str/replace (name t) "-" " ")))))))
                                     (update :warnings (partial mapv #(assoc % :message (problem-message % {:warehouse label :item label}))))
                                     (update :problems (partial mapv #(assoc % :message
                                                                             (if (= :order-required (:code %))
                                                                               (i18n/t "{p0} in {p1}: changes at the same second need an order."
                                                                                       {:p0 (label (:stock-item-id %)) :p1 (label (:warehouse-id %))})
                                                                               (problem-message % {:warehouse label :product label :item label
                                                                                                   :entry     (entry-names (:entries work) label label)})))))))})}}))


(defview history
  {:route-data access :schema [:map [:requestId :string] [:stockItemId :string] [:days [:maybe :int]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId stockItemId days]} :input}]
  (let [period    (cond-> {:stock-item-id stockItemId} days (assoc :from (.minus (Instant/now) (Duration/ofDays days))))
        rows      (read-or-nil context ::stock/item-history period)
        lineage   (read-or-nil context ::stock/item-lineage period)
        catalogue (read-or-nil context ::references/draft-catalogue {})
        name      (into {} (map (juxt :warehouse-id :name)) (:warehouses catalogue))]
    {:type :signals
     :data {:_stockHistoryJson (json {:requestId requestId :stockItemId stockItemId
                                      :status    (if (and rows lineage) "ok" "failed")
                                      :rows      (mapv #(-> % (update :occurred-at str) (update :recorded-at str)
                                                            (assoc :warehouse (name (:warehouse-id %) (:warehouse-id %))
                                                                   :reason (reason-label (:reason %))
                                                                   :kind-label (kind-label (:kind %) (:direction %))))
                                                       (:rows rows))
                                      :lineage   (:status lineage)})}}))


(defview saved
  {:route-data access :schema [:map [:commandId [:string {:min 1 :max 100}]]] :signal :_stockSaveJson}
  [{:keys [commandId]}]
  {:commandId commandId :status "ok"})


(defview failed
  {:route-data access :schema [:map [:commandId :string] [:error :map]] :signal :_stockSaveJson}
  [{:keys [commandId error]}]
  {:commandId commandId :status "failed" :type (some-> (:type error) name) :message (i18n/error-message error)})


;; Actions


(defn descriptor
  {:malli/schema [:=> [:cat :qualified-keyword :string :map] :map]}
  [command command-id input]
  {:type  :command :id command :command-id command-id :input input
   :then  {:type :view :id ::saved :input {:commandId command-id}}
   :catch {:type :view :id ::failed :input {:commandId command-id}}})


(def ^:private CommandId
  [:string {:min 1 :max 100}])


(defaction save-entry
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]] [:revision [:int {:min 0}]]
                [:values [:map-of [:or :string :keyword] [:string {:max 1000}]]] [:commandId CommandId]]}
  [context {:keys [workspaceId entryId revision values commandId]}]
  ;; Reads the catalogue to resolve typed names and the saved entry to keep its other lines; the command rechecks everything.
  (let [values    (update-keys values name)
        catalogue (runtime/read-model context ::references/draft-catalogue {})
        saved     (when (pos? revision)
                    (some #(when (= entryId (:entry-id %)) %) (:entries (runtime/read-model context ::entries/pending-entries {}))))]
    (if (= "correction" (get values "kind"))
      (if-let [input (correction-input catalogue workspaceId entryId revision values saved)]
        (descriptor ::entries/save-shared-inventory-entry commandId input)
        ;; Nothing left: a saved correction is discarded; an unsaved one needs nothing.
        (if (pos? revision)
          (descriptor ::entries/discard-inventory-draft commandId {:workspace-id workspaceId :entry-id entryId :revision revision})
          {:type :view :id ::saved :input {:commandId commandId}}))
      (descriptor ::entries/save-shared-inventory-entry commandId
                  (entry-input catalogue workspaceId entryId revision values (:lines saved))))))


(defaction describe-entry
  "Set the occurrence time and/or reason of a saved entry. An absent or blank time keeps the entry's own; a given
  reason replaces it, and a blank one clears it."
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]] [:revision [:int {:min 1}]]
                [:occurredAt {:optional true} [:string {:max 100}]] [:reason {:optional true} [:string {:max 1000}]] [:commandId CommandId]]}
  [context {:keys [workspaceId entryId revision occurredAt reason commandId] :as input}]
  ;; Reads the entry to keep its lines; the command rejects it when the revision has moved on.
  (let [entry (some #(when (= entryId (:entry-id %)) %) (:entries (runtime/read-model context ::entries/pending-entries {})))
        at    (or (some-> occurredAt str/trim not-empty) (some-> (:occurred-at entry) str))
        why   (if (contains? input :reason) (some-> reason str/trim not-empty) (:reason entry))]
    (descriptor ::entries/save-shared-inventory-entry commandId
                (cond-> (merge (select-keys entry [:supplier-id :supplier-name :store-id :from-warehouse-id :to-warehouse-id :direction :amount
                                                   :amends :cancel])
                               {:workspace-id workspaceId :entry-id entryId :kind (:kind entry "opening") :expected-revision revision :lines (vec (:lines entry))})
                  (seq (:changes entry)) (assoc :changes (:changes entry))
                  ;; Tover keeps finding an opening's date until the member sets one.
                  (and (:default-date entry) (str/blank? occurredAt)) (assoc :default-date true)
                  at (assoc :occurred-at at)
                  why (assoc :reason why)))))


(defaction amend-opening
  "Edit on an accepted opening's history row: a pending revision of it, starting from its accepted facts, that the
  stock table then edits in Preview. When a pending entry already amends it, that entry is edited instead."
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]] [:amends [:string {:min 1 :max 500}]] [:commandId CommandId]]}
  [context {:keys [workspaceId entryId amends commandId]}]
  ;; Reads the accepted facts to start from; the command rechecks that the opening is still at this revision.
  (if (some #(= amends (:amends %)) (:entries (runtime/read-model context ::entries/pending-entries {})))
    {:type :view :id ::saved :input {:commandId commandId}}
    (let [facts (runtime/read-model context ::acceptance/accepted-facts {:record-revision-id amends})]
      (descriptor ::entries/save-shared-inventory-entry commandId
                  (cond-> {:workspace-id workspaceId :entry-id entryId :kind "opening" :amends amends
                           :lines        (mapv #(update % :quantity str) (:lines facts))}
                    (:occurred-at facts) (assoc :occurred-at (str (:occurred-at facts)))
                    (:reason facts) (assoc :reason (:reason facts)))))))


(defaction discard-entry
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]] [:revision [:int {:min 1}]] [:commandId CommandId]]}
  [_ {:keys [workspaceId entryId revision commandId]}]
  (descriptor ::entries/discard-inventory-draft commandId {:workspace-id workspaceId :entry-id entryId :revision revision}))


(defaction accept
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:selection [:vector [:map [:entry-id :string] [:revision :int]]]] [:order [:vector :string]]
                [:fingerprint :string] [:commandId CommandId] [:ordered {:optional true} :boolean]]}
  [_ {:keys [workspaceId selection order fingerprint commandId ordered]}]
  ;; The attempt id is the acceptance id, so a retried attempt recovers the same acceptance.
  (descriptor ::acceptance/accept-reviewed-inventory-changes commandId
              (cond-> {:workspace-id workspaceId :acceptance-id commandId :selection selection :order order :fingerprint fingerprint}
                ordered (assoc :ordered? true))))


(defstream changed
  {:resnapshot-on-open? true}
  [_context _event]
  {:type :signals :data {:inventoryChanged (records/change-version)}})


;; Page


(defn query-page
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [request] :as context} _]
  {:workspace-id (get-in request [:tover/identity :workspace-id])
   :model        (table-model context "units" true nil)})


(defn mode-switch
  "Units or money; the workbench element handles the presses."
  {:malli/schema [:=> [:cat :map] schema/Hiccup]}
  [_]
  [:span.stock-mode {:role "group" :aria-label (i18n/t "Show")}
   [:button.sheet-icon-button.stock-mode-units {:type "button" :data-mode "units" :aria-pressed "true" :title (i18n/t "Units") :aria-label (i18n/t "Units")} (ui/sheet-icon :units)]
   [:button.sheet-icon-button.stock-mode-money {:type "button" :data-mode "money" :aria-pressed "false" :title (i18n/t "Money") :aria-label (i18n/t "Money")} (ui/sheet-icon :money)]])


(defn column-picker
  "Checkboxes for the table's columns; the workbench element fills the list."
  {:malli/schema [:=> [:cat :map] schema/Hiccup]}
  [_]
  [:details.column-picker
   [:summary.sheet-icon-button {:title (i18n/t "Columns") :aria-label (i18n/t "Columns")} (ui/sheet-icon :columns)]
   [:div.column-picker-list {:role "group" :aria-label (i18n/t "Columns")}]])


(defn workbench
  {:malli/schema [:=> [:cat :map] schema/Hiccup]}
  [{:keys [workspace-id model]}]
  (let [options {:requestCancellation "cleanup" :retry "never" :retryMaxCount 0}]
    [:stock-workbench.stock-workbench.catalogue-workbench
     {:data-workspace-id       (str workspace-id)
      :data-model              (json model)
      :data-on:stock-query     (->expr (.catch (@view ::table evt.detail ~options) (fn [_] (.requestFailed el "table"))))
      :data-on:stock-suggest   (->expr (.catch (@view ::suggest evt.detail ~options) (fn [_] (.requestFailed el "suggest"))))
      :data-on:stock-review    (->expr (.catch (@view ::review evt.detail ~options) (fn [_] (.requestFailed el "review"))))
      :data-on:stock-history   (->expr (.catch (@view ::history evt.detail ~options) (fn [_] (.requestFailed el "history"))))
      :data-on:stock-save      (->expr (.catch (@action ::save-entry evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-describe  (->expr (.catch (@action ::describe-entry evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-amend     (->expr (.catch (@action ::amend-opening evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-discard   (->expr (.catch (@action ::discard-entry evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-accept    (->expr (.catch (@action ::accept evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-signals__ifmissing (json {:_stockTableJson   "null" :_stockSuggestJson "null" :_stockReviewJson "null"
                                      :_stockHistoryJson "null" :_stockSaveJson    "null" :inventoryChanged ""})
      :data-effect             "el.tableResponse=JSON.parse($_stockTableJson); el.suggestResponse=JSON.parse($_stockSuggestJson); el.reviewResponse=JSON.parse($_stockReviewJson); el.historyResponse=JSON.parse($_stockHistoryJson); el.saveResponse=JSON.parse($_stockSaveJson); el.changed=$inventoryChanged"}
     [:div.smart-entry.stock-search
      [:smart-entry#stock-smart {:data-ignore-morph "" :data-input-class "stock-search-input"}]
      [:button.stock-filter-chip {:type "button" :hidden true :aria-label (i18n/t "Clear filter")}]
      [:div.smart-filters {:hidden true}]]
     [:div.sheet-toolbar
      [:div.sheet-change-status [:span.stock-save-status.quiet {:role "status"}]]
      [:div.sheet-actions
       [:button.sheet-icon-button.stock-show-archived {:type "button" :aria-pressed "false" :title (i18n/t "Show archived items") :aria-label (i18n/t "Show archived items")} (ui/sheet-icon :archived)]
       [:button.sheet-icon-button.stock-hide-empty {:type "button" :aria-pressed "true" :title (i18n/t "Hide products without stock items") :aria-label (i18n/t "Hide products without stock items")} (ui/sheet-icon :hide-empty)]
       (mode-switch {})
       (column-picker {})
       [:button.sheet-icon-button.stock-pending-filter {:type "button" :aria-pressed "false" :title (i18n/t "Preview pending changes") :aria-label (i18n/t "Preview pending changes")} (ui/sheet-icon :preview)]
       [:button.sheet-icon-button.stock-submit {:type "button" :disabled true :title (i18n/t "Submit pending changes") :aria-label (i18n/t "Submit pending changes")} (ui/sheet-icon :submit)]]]
     [:div.catalogue-notice.stock-notice {:role "status"}]
     [:p.stock-empty {:role "status" :hidden true}]
     [:inventory-grid#stock-grid.stock-grid {:data-ignore-morph "" :aria-label (i18n/t "Stock")}]]))


(defpage page
  {:route  "/"    :title "Stock · Tover" :parent :tover.shared.web.core/shell :route-data access :query query-page
   :schema [:map]}
  [{:keys [model] :as props}]
  {:type :elements
   :html (if model
           (workbench props)
           [:p.management-empty {:role "alert"} (i18n/t "Stock could not be loaded.") " " [:a {:href "/"} (i18n/t "Retry")]])})
