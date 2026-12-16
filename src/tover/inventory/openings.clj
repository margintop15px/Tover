(ns tover.inventory.openings
  "Board chapter 14 § Kind Opening · The pure rules of opening stock that both pages, saving and acceptance share: the
  date and unit cost Tover fills in, and what keeps an opening from being accepted."
  (:require
    [tover.inventory.valuation :as valuation])
  (:import
    [java.math RoundingMode]))


(defn- pair
  {:malli/schema [:=> [:cat :map] [:tuple :any :any]]}
  [{:keys [stock-item-id warehouse-id]}]
  [stock-item-id warehouse-id])


(defn average-cost
  "Board 13 · the unit cost of an item over its valued warehouses (`cells` with `:quantity` and `:average`): the average
  of the units in stock; with none, of the negative balances; sold out everywhere, of the last averages. nil when no
  warehouse is valued."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]]] [:maybe decimal?]]}
  [cells]
  (let [valued  (filter :average cells)
        counted (or (seq (filter (comp pos? :quantity) valued)) (seq (filter (comp neg? :quantity) valued)))
        mean    (fn [weight cells]
                  (with-precision 20 (/ (reduce + 0M (map #(* (weight %) (:average %)) cells)) (bigdec (reduce + (map weight cells))))))]
    (cond counted (mean (comp abs :quantity) counted)
          (seq valued) (mean (constantly 1) valued))))


(defn- amount-text
  "A decimal as a draft line holds it: at most 4 fraction digits, without trailing zeros."
  {:malli/schema [:=> [:cat decimal?] :string]}
  [value]
  (.toPlainString (.stripTrailingZeros (.setScale ^BigDecimal value 4 RoundingMode/HALF_EVEN))))


(defn costs
  "The known unit cost of each of `item-ids`: Tover's average, else the cost the seller entered at Ozon
  (`seller-costs`). An item without either has no key. A selling price is never a cost."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe [:sequential [:maybe :string]]] [:maybe [:map-of :string :string]]]
                  [:map-of :string [:map [:cost :string] [:source [:enum "tover" "ozon"]]]]]}
  [{:keys [records lines]} item-ids seller-costs]
  (let [ids (distinct (remove nil? item-ids))]
    (if (empty? ids)
      {}
      (let [cells (update-vals (group-by ffirst (:balances (valuation/replay (or records []) (or lines []))))
                               (partial map (fn [[_ {:keys [quantity average valued?]}]] {:quantity quantity :average (when valued? average)})))]
        (into {} (for [id    ids
                       :let  [own (average-cost (cells id)) seller (get seller-costs id)]
                       :when (or own seller)]
                   [id (if own {:cost (amount-text own) :source "tover"} {:cost seller :source "ozon"})]))))))


(defn- occurrences
  "Item and warehouse pair of each line of the effective `records` that `pred` keeps, with its record."
  {:malli/schema [:=> [:cat [:maybe :map] [:=> [:cat :map] :any]] [:sequential [:tuple :any :map]]]}
  [{:keys [records lines]} pred]
  (let [kept (into {} (comp (filter pred) (map (juxt :record-revision-id identity))) (valuation/business-order (or records [])))]
    (for [line lines :let [record (kept (:record-revision-id line))] :when record] [(pair line) record])))


(defn- opening?
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [kind]}]
  (= "opening" kind))


(defn- earliest
  "The first instant of each pair's accepted operations, openings aside."
  {:malli/schema [:=> [:cat [:maybe :map]] :map]}
  [history]
  (reduce (fn [m [p {at :occurred-at}]] (update m p #(if (and % (neg? (compare % at))) % at))) {} (occurrences history (complement opening?))))


(defn default-date
  "One second before the earliest accepted operation of the lines' item and warehouse pairs; nil without one."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] [:maybe inst?]]}
  [history lines]
  (when-let [at (first (sort (keep (earliest history) (map pair lines))))]
    (.minusSeconds ^java.time.Instant at 1)))


(defn problems
  "What keeps openings among `entries` from being accepted, per line: the pair already has an opening, accepted or on
  another of these lines (`:second-opening`, with the `:existing` one), or an operation before it
  (`:opening-not-first`). Any other entry dated before its pair's accepted opening is `:opening-not-first` too. An
  entry that amends an opening ignores the one it amends."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] [:vector :map]]}
  [history entries]
  (let [opened   (update-vals (group-by first (occurrences history opening?)) (partial mapv second))
        first-at (earliest history)
        rows     (for [entry entries line (:lines entry) :when (and (:stock-item-id line) (:warehouse-id line))] [entry line])
        mine     (group-by (comp pair second) (filter (comp opening? first) rows))
        found    (fn [entry line field code & [existing]]
                   (cond-> {:entry-id (:entry-id entry) :line-id (:line-id line) :field field :code code} existing (assoc :existing existing)))]
    (vec (mapcat (fn [[{:keys [amends occurred-at] :as entry} line]]
                   (let [accepted (some #(when (not= amends (:record-revision-id %)) %) (opened (pair line)))
                         before?  (fn [a b] (and a b (neg? (compare a b))))]
                     (if (opening? entry)
                       (let [other (some (fn [[e l]] (when-not (and (= (:entry-id e) (:entry-id entry)) (= (:line-id l) (:line-id line))) e)) (mine (pair line)))]
                         (cond-> []
                           (or accepted other)
                           (conj (found entry line :stock-item-id :second-opening
                                        (if accepted (select-keys accepted [:record-revision-id :record-id]) (select-keys other [:entry-id]))))
                           (before? (first-at (pair line)) occurred-at)
                           (conj (found entry line :occurred-at :opening-not-first))))
                       (when (before? occurred-at (:occurred-at accepted))
                         [(found entry line :occurred-at :opening-not-first)]))))
                 rows))))
