(ns tover.marketplace.openings.calculation
  "Board chapter 45 · Calculate Ozon opening stock. Pure.

  Ozon states only its stock now. What it held when the connection's records begin follows from the operations since:
  opening = current + sold + removed - returned - supplied, per stock item (an unmapped listing is its own item) and
  Ozon cluster, over Ozon's own (FBO) stock; what Ozon took back or holds outside every cluster is one more place, the
  returns place. Each operation is read as its proposal reads it, so that accepting the
  opening and every proposal ends at Ozon's stock. What lacks a fact is not counted and is named as a reason to check."
  (:require
    [clojure.string :as str]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.sync.observations :as observations])
  (:import
    [java.time Instant]))


(def Term [:enum :sold :removed :returned :supplied])


(def Reason
  [:map [:item :string] [:reason [:enum "missing time" "missing quantity" "missing warehouse" "return without warehouse"]]
   [:source :string]])


(def Effect
  "`place` is the Ozon cluster or the returns place; an Ozon warehouse itself while no cluster places it."
  [:map [:item :string] [:place :string] [:term Term] [:quantity [:int {:min 1}]]])


(def Item
  "What an entry line says of the item: its stock item, or the listing to register."
  [:map [:item :string] [:stock-item-id {:optional true} :string] [:external-product-id {:optional true} :string] [:line :map]])


(def Line
  [:map [:place :string] [:clustered? :boolean] [:current :int] [:sold :int] [:removed :int] [:returned :int] [:supplied :int]])


(def Calculated
  (into Item [[:lines [:vector Line]] [:reasons [:vector Reason]]]))


(def Calculation
  [:map [:start :string] [:snapshot-run :string] [:snapshot-at :string] [:counted [:vector :string]] [:items [:vector Calculated]]])


(defn total
  "The formula, below 0 when Ozon moved stock between its places, which it does not report."
  {:malli/schema [:=> [:cat :map] :int]}
  [{:keys [current sold removed returned supplied]}]
  (- (+ current sold removed) returned supplied))


(defn opening
  {:malli/schema [:=> [:cat :map] [:int {:min 0}]]}
  [line]
  (max 0 (total line)))


(defn negative?
  {:malli/schema [:=> [:cat :map] :boolean]}
  [line]
  (neg? (total line)))


(defn- item-of
  "The item a resolved line is counted under: its stock item, else its listing, else the SKU Ozon named."
  {:malli/schema [:=> [:cat :map [:maybe [:sequential :map]]] Item]}
  [{:keys [stock-item-id external-product-id] :as resolved} identifiers]
  (let [sku (some #(when (= "sku" (:type %)) (:value %)) identifiers)]
    (cond-> {:item (or stock-item-id external-product-id (str "sku:" (or sku (:value (first identifiers)))))
             :line (select-keys resolved [:stock-item-id :product-name :article :barcodes :unit])}
      stock-item-id (assoc :stock-item-id stock-item-id)
      (and external-product-id (not stock-item-id)) (assoc :external-product-id external-product-id))))


(defn- place-of
  {:malli/schema [:=> [:cat :map :keyword :string] :string]}
  [facts term warehouse]
  (or ((if (= :supplied term) proposals/supply-place proposals/cluster-of) facts warehouse) warehouse))


(defn- ozon?
  "Whether the external warehouse holds Ozon's own stock."
  {:malli/schema [:=> [:cat :string] :boolean]}
  [warehouse]
  (boolean (re-find #":(fbo|ozon-cluster|ozon-returns):" warehouse)))


(defn- movement
  "How the operation moves Ozon stock, `{:term :warehouse-of}`, or nil when it cannot: a seller warehouse's sale or
  return, a return the seller received, a shortage (it never reached Ozon)."
  {:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  [facts {:keys [kind return-schema from-warehouse to-warehouse] :as operation}]
  (when (proposals/entry-kind operation)
    (case kind
      "fbo-posting" {:term :sold :warehouse-of #(proposals/stated-warehouse facts operation %)}
      "return" (when-not (or (= "fbs" return-schema) (proposals/received-by-seller? operation))
                 {:term :returned :warehouse-of #(proposals/stated-warehouse facts operation %)})
      "supply" {:term :supplied :warehouse-of (constantly to-warehouse)}
      "removal" {:term :removed :warehouse-of (constantly from-warehouse)}
      nil)))


(defn- held-in
  "The external warehouse the Tover warehouse `id` of an entry stands for, when it is not the one Ozon stated: its
  confirmed Ozon cluster or returns place, else `\"tover\"`, which holds no Ozon stock."
  {:malli/schema [:=> [:cat :map [:maybe :string] [:maybe :string]] [:maybe :string]]}
  [facts stated id]
  (when (and id (not= id (:warehouse-id (proposals/warehouse facts stated))))
    (or (first (sort (for [[external {:keys [state warehouse-id]}] (:warehouse-mappings facts)
                           :when (and (= "confirmed" state) (= id warehouse-id) (ozon? external))]
                       external)))
        "tover")))


(defn stated
  "The operation with the time, quantities and warehouses a member gave it in `stored`: its pending import entry, or
  the accepted facts with their `:record-revision-id`. Blank values keep Ozon's, and a line the member removed is
  gone. An accepted record no longer names source lines, so its lines are found by item, in order."
  {:malli/schema [:=> [:cat :map :map [:maybe :map]] :map]}
  [facts {:keys [source-operation-id kind lines] :as operation} {:keys [record-revision-id occurred-at from-warehouse-id to-warehouse-id] :as stored}]
  (if-let [{:keys [warehouse-of]} (when stored (movement facts operation))]
    (let [same?   (fn [{:keys [line-key]} {:keys [stock-item-id]} entered]
                    (if record-revision-id
                      (and stock-item-id (= stock-item-id (:stock-item-id entered)))
                      (= (str source-operation-id "/" line-key) (:line-id entered))))
          held    (fn [line {:keys [quantity warehouse-id]}]
                    (let [place (held-in facts (warehouse-of line) (case kind "supply" to-warehouse-id "removal" (or from-warehouse-id warehouse-id) warehouse-id))]
                      (cond-> line quantity (assoc :quantity (str quantity)) place (assoc :held-in place))))
          [lines] (reduce (fn [[found left] [line resolved]]
                            (if-let [entered (first (filter #(same? line resolved %) left))]
                              [(conj found (held line entered)) (remove #{entered} left)]
                              [found left]))
                          [[] (:lines stored)]
                          (map vector (proposals/json lines) (proposals/resolve-lines facts operation)))]
      (cond-> (assoc operation :lines (observations/write-json lines))
        occurred-at (assoc :occurred-at (str occurred-at))))
    operation))


(defn effects
  "What the operation did to Ozon's stock and what it lacks, each by item, with the items it names. An item that lacks
  a fact on one line has no effects: completing the operation adds all of them. Its date is the caller's to check
  (`concerns?`)."
  {:malli/schema [:=> [:cat :map :map] [:map [:effects [:vector Effect]] [:reasons [:vector Reason]] [:items [:map-of :string Item]]]]}
  [facts {:keys [source-operation-id occurred-at kind lines] :as operation}]
  (as-> (reduce
          (fn [found [{:keys [identifiers quantity] :as line} {:keys [warehouse-of term]} resolved]]
            (let [{:keys [item] :as described} (item-of resolved identifiers)
                  units (proposals/whole-quantity quantity)
                  warehouse                    (or (:held-in line) (warehouse-of line))
                  reasons (cond-> []
                            (nil? occurred-at) (conj "missing time")
                            (nil? units) (conj "missing quantity")
                            (nil? warehouse) (conj (if (= "return" kind) "return without warehouse" "missing warehouse")))]
              (cond
          ;; Ozon accepting none of a supplied line is a fact, and only Ozon's own warehouses count.
                (or (and (= "supply" kind) (= "0" (some-> quantity str str/trim))) (and warehouse (not (ozon? warehouse)))) found
                (seq reasons) (-> found
                                  (assoc-in [:items item] described)
                                  (update :reasons into (map #(hash-map :item item :reason % :source source-operation-id)) reasons))
                :else (-> found
                          (assoc-in [:items item] described)
                          (update :effects conj {:item item :place (place-of facts term warehouse) :term term :quantity units})))))
          {:effects [] :reasons [] :items {}}
          (when-let [moved (movement facts operation)]
            (map vector (proposals/json lines) (repeat moved) (proposals/resolve-lines facts operation)))) found
    (update found :effects (partial filterv (comp not (set (map :item (:reasons found))) :item)))))


(defn concerns?
  "Whether the operation is dated inside the calculation, or not dated at all."
  {:malli/schema [:=> [:cat [:map [:start :string] [:snapshot-at :string]] :map] :boolean]}
  [{:keys [start snapshot-at]} {:keys [occurred-at]}]
  (or (nil? occurred-at)
      (let [at (Instant/parse occurred-at)]
        (not (or (.isBefore at (Instant/parse start)) (.isAfter at (Instant/parse snapshot-at)))))))


(defn add
  "`items` by key with the operation's effects and reasons added."
  {:malli/schema [:=> [:cat [:map-of :string :map] :map] [:map-of :string :map]]}
  [items {:keys [effects reasons] described :items}]
  (let [items (reduce-kv (fn [items key item] (update items key #(merge item %))) items described)
        items (reduce (fn [items {:keys [item place term quantity]}] (update-in items [item :places place term] (fnil + 0) quantity)) items effects)]
    (reduce (fn [items {:keys [item] :as reason}] (update-in items [item :reasons] (fnil conj []) reason)) items reasons)))


(defn line
  "The calculated line of a place from its stated terms."
  {:malli/schema [:=> [:cat :string :map] Line]}
  [place terms]
  (merge {:place place :clustered? (boolean (re-find #":ozon-(cluster|returns):" place)) :current 0 :sold 0 :removed 0 :returned 0 :supplied 0} terms))


(defn- finished
  {:malli/schema [:=> [:cat :map] Calculated]}
  [{:keys [places reasons] :as item}]
  (-> (dissoc item :places)
      (assoc :lines (into [] (comp (remove (fn [[_ terms]] (every? zero? (vals terms)))) (map (fn [[place terms]] (line place terms)))) (sort-by key places))
             :reasons (vec (distinct reasons)))))


(defn calculate
  "Ozon's stock at `start`, from the warehouse stock `figures` read at `snapshot-at` and the operations in `facts`
  between the two. `stored`, items calculated before, state that stock instead: figures are kept for a while only."
  {:malli/schema [:=> [:cat :map [:map [:start :string] [:snapshot-run :string] [:snapshot-at :string] [:figures {:optional true} [:sequential :map]]
                                  [:stored {:optional true} [:sequential Calculated]]]] Calculation]}
  [facts {:keys [start snapshot-run snapshot-at figures stored] :as window}]
  (let [facts   (proposals/with-indexes facts)
        item    (memoize #(item-of (proposals/resolve-item facts % {:line-key %}) nil))
        held    (reduce (fn [found {:keys [item lines] :as calculated}]
                          (add found {:items   {item (select-keys calculated [:item :stock-item-id :external-product-id :line])}       :reasons []
                                      :effects (for [{:keys [place current]} lines :when (pos? current)]
                                                 {:item item :place (place-of facts :current place) :term :current :quantity current})}))
                        {} stored)
        stocked (reduce (fn [found {:keys [external-product-id external-warehouse-id present]}]
                          (let [{:keys [item] :as described} (item external-product-id)]
                            (add found {:items   {item described} :reasons []
                                        :effects [{:item item :place (place-of facts :current external-warehouse-id) :term :current :quantity present}]})))
                        held (filter #(and (= "fbo" (:fulfilment-type %)) (pos? (:present %)) (:external-warehouse-id %)) figures))
        read    (into [] (comp (filter #(concerns? window %)) (map (juxt :source-operation-id #(effects facts %))))
                      (sort-by :source-operation-id (vals (:operations facts))))]
    {:start   start :snapshot-run snapshot-run :snapshot-at snapshot-at
     :counted (into [] (keep (fn [[id {:keys [effects]}]] (when (seq effects) id))) read)
     :items   (mapv (comp finished val) (sort-by key (reduce add stocked (map second read))))}))


(defn recalculate
  "The stored `item` with what operation `operation-id` turned out to have done: its terms added, its reasons
  replaced. Ozon's stock, the start and the snapshot stay those of the first calculation."
  {:malli/schema [:=> [:cat Calculated :string [:map [:effects [:vector Effect]] [:reasons [:vector Reason]]]] Calculated]}
  [{:keys [item] :as calculated} operation-id {:keys [effects reasons]}]
  (let [own #(= item (:item %))]
    (assoc calculated
           :lines (mapv val (sort-by key (reduce (fn [lines {:keys [place term quantity]}] (update lines place #(update (or % (line place {})) term + quantity)))
                                                 (into {} (map (juxt :place identity)) (:lines calculated))
                                                 (filter own effects))))
           :reasons (into (filterv #(not= operation-id (:source %)) (:reasons calculated)) (filter own) reasons))))
