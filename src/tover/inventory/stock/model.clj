(ns tover.inventory.stock.model
  "Board chapters 13 and 15 · The stock table, an item's accepted history and its production lineage, derived from accepted
  records only. Valuation rules are in `tover.inventory.valuation`."
  (:require
    [bel.core :refer [defreadmodel]]
    [bel.validation :as validation]
    [clojure.string :as str]
    [tover.catalogues.records :as records :refer [Id]]
    [tover.inventory.valuation :as valuation]
    [tover.workspaces.currency.model :as currency]))


(defn- cell
  {:malli/schema [:=> [:cat [:maybe valuation/Balance] :boolean :boolean] :map]}
  [balance pending? history?]
  {:quantity (:quantity balance 0) :value (if balance (valuation/value balance) 0M) :valued? (:valued? balance true) :pending? pending?
   :average  (when (:valued? balance) (:average balance)) :history? history?})


(defn- total
  "Sum of cells or totals; `:valued` is full, partial or none by how many parts carry a value."
  {:malli/schema [:=> [:cat [:sequential :map]] :map]}
  [parts]
  (let [flags (map #(or (:valued %) (if (:valued? %) "full" "none")) parts)]
    {:quantity (reduce + 0 (map :quantity parts))
     :value    (reduce + 0M (keep :value parts))
     :valued   (cond (every? #{"full"} flags) "full" (every? #{"none"} flags) "none" :else "partial")}))


(defn table
  "Products with their stock items, one cell per warehouse. `hide-empty?` drops products without stock items; archived
  items show only with `:show-archived?` or a pending change, so a proposed Restore stays visible. Fields stay
  accepted; pending changes are read from the entries."
  {:malli/schema [:=> [:cat :map :boolean] :map]}
  [{{:keys [products stock-items barcodes warehouses]} :catalogue :keys [history pending currency show-archived?]} hide-empty?]
  (let [balances (:balances (valuation/replay (:records history) (:lines history)))
        locked   (set (map :stock-item-id (:lines history)))
        ;; A pair with any accepted record takes a count (chapter 15); without one, an opening (chapter 14).
        recorded (set (map (juxt :stock-item-id :warehouse-id) (:lines history)))
        changed  (set (for [e pending c (:changes e)] (:stock-item-id c)))
        touched  (set (for [entry pending line (:lines entry)] [(:stock-item-id line) (:warehouse-id line)]))
        codes    (group-by :stock-item-id barcodes)
        columns  (->> warehouses
                      (filter #(or (= "active" (:status %)) (some (fn [[[_ w] b]] (and (= w (:warehouse-id %)) (pos? (:quantity b)))) balances)))
                      (sort-by (comp records/name-key :name)))
        by-prod  (group-by :product-id (if show-archived? stock-items
                                           (remove #(and (= "archived" (:status %)) (not (changed (:stock-item-id %)))) stock-items)))
        row      (fn [{:keys [stock-item-id] :as i}]
                   (let [cells (into {} (for [{w :warehouse-id} columns]
                                          [w (cell (balances [stock-item-id w]) (contains? touched [stock-item-id w]) (contains? recorded [stock-item-id w]))]))]
                     (merge (select-keys i [:stock-item-id :variant-label :article :unit :store-id])
                            {:barcodes  (mapv :barcode (codes stock-item-id)) :unit-locked? (boolean (and (contains? locked stock-item-id) (not (str/blank? (:unit i)))))
                             :archived? (= "archived" (:status i))            :cells        cells :total (total (vals cells))})))]
    {:currency   currency
     :warehouses (mapv #(hash-map :id (:warehouse-id %) :name (:name %) :archived? (= "archived" (:status %))) columns)
     :products   (vec (for [p     (sort-by (comp records/name-key :name) (remove #(= "deleted" (:status %)) products))
                            :let  [items (mapv row (sort-by (comp str :variant-label) (by-prod (:product-id p))))]
                            :when (or (seq items) (not hide-empty?))]
                        {:product-id  (:product-id p) :name (:name p) :archived? (= "archived" (:status p)) :items items
                         :category-id (:category-id p)
                         :total       (if (seq items) (total (map :total items)) {:quantity 0 :value 0M :valued "full"})}))}))


(defn- within?
  {:malli/schema [:=> [:cat :any [:maybe :any] [:maybe :any]] :boolean]}
  [at from to]
  (boolean (and (or (nil? from) (not (neg? (compare at from)))) (or (nil? to) (neg? (compare at to))))))


(defn history-rows
  "Rows of one stock item in `[from, to)`: effective lines in business order with the true running balance, then
  superseded opening and correction revisions. An operation shows once, with its latest revision; a cancelled one keeps
  its last rows at their place, marked `:cancelled?`. Neither superseded nor cancelled rows count for anything."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [history]} {:keys [stock-item-id from to]}]
  (let [record     (into {} (map (juxt :record-revision-id identity)) (:records history))
        effective  (set (map :record-revision-id (valuation/business-order (:records history))))
        ;; The last facts of every cancelled record.
        cancelled  (into #{} (comp (filter #(:cancelled (peek %))) (keep #(:record-revision-id (last (remove :cancelled %)))))
                         (map #(vec (sort-by :revision %)) (vals (group-by :record-id (:records history)))))
        operation? #(not (#{"opening" "correction"} (:kind (record (:record-revision-id %)))))
        row        (fn [line superseded?]
                     (let [r (record (:record-revision-id line))]
                       (merge (select-keys r [:record-revision-id :record-id :revision :kind :occurred-at :sequence :actor :recorded-at :reason])
                              (select-keys line [:warehouse-id :quantity-change :counted-quantity :unit-cost :balance-after])
                              {:superseded? superseded?})))
        mine?      #(and (= stock-item-id (:stock-item-id %)) (within? (:occurred-at (record (:record-revision-id %))) from to))]
    {:rows (vec (concat (sort-by :occurred-at
                                 (concat (for [step (:steps (valuation/replay (:records history) (:lines history))) :when (mine? step)] (row step false))
                                         (for [line (:lines history) :when (and (mine? line) (cancelled (:record-revision-id line)))]
                                           (assoc (row line false) :cancelled? true))))
                        (for [line (:lines history) :when (and (mine? line) (not (effective (:record-revision-id line))) (not (operation? line)))]
                          (row line true))))}))


(defn lineage
  "Production relationships of one stock item; none until chapter 22 accepts Production."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [_ _]
  ;; ponytail: no production exists yet; derive dated input/output relationships when chapter 22 lands.
  {:status "none"})


(def ^:private facts
  [[:catalogue :tover.inventory.entries.model/catalogue (constantly {})]
   [:history :tover.inventory.acceptance.model/history (constantly {})]
   [:pending :tover.inventory.entries.model/pending (constantly {})]
   currency/row-fact])


(defreadmodel stock-table
  {:input  [:map [:hide-empty? {:optional true} :boolean] [:show-archived? {:optional true} :boolean]]
   :output :map
   :policy ::records/workspace-member
   :cofx   facts}
  [{:keys [currency-row] :as facts} {:keys [hide-empty? show-archived?] :or {hide-empty? true}}]
  (table (assoc facts :currency (currency/current currency-row) :show-archived? (boolean show-archived?)) hide-empty?))


(def Period
  [:map [:stock-item-id Id] [:from {:optional true} validation/Instant] [:to {:optional true} validation/Instant]])


(defreadmodel item-history
  {:input  Period
   :output :map
   :policy ::records/workspace-member
   :cofx   [[:history :tover.inventory.acceptance.model/history (constantly {})]]}
  [facts input]
  (history-rows facts input))


(defreadmodel item-lineage
  {:input Period :output :map :policy ::records/workspace-member :cofx []}
  [facts input]
  (lineage facts input))
