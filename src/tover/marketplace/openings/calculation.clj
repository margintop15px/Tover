(ns tover.marketplace.openings.calculation
  "Board chapter 45 · Calculate Ozon opening stock. Pure.

  Ozon states only its stock now. What it held when the connection's records begin follows from the operations since:
  opening = current + sold + removed - returned - supplied, per stock item (an unmapped listing is its own item) and
  Ozon cluster, over Ozon's own (FBO) stock; what Ozon took back or holds outside every cluster is one more place, the
  returns place. Each operation is read as its proposal reads it, so that accepting the
  opening and every proposal ends at Ozon's stock. What lacks a fact is not counted and is named as a reason to check.

  A return whose place Ozon did not name may lie in any cluster: units a cluster has too many are taken to be such
  returns before they are opening stock, each a move from the returns place (`covers`) proposed beside the opening."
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


(def Cover
  "`quantity` units of return `source`, whose place Ozon did not name, taken to lie in cluster `place`."
  [:map [:source :string] [:place :string] [:quantity [:int {:min 1}]] [:occurred-at :string]])


(def Calculated
  (into Item [[:lines [:vector Line]] [:reasons [:vector Reason]] [:covers {:optional true} [:vector Cover]]]))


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


(defn- movements
  "How the operation (`proposals/effective`) moves Ozon stock, each `{:term :warehouse-of :side}`; `side` is the entry's
  end that names its warehouse, nil for its lines. None when it cannot: a seller warehouse's sale or return, a return the
  seller received, a shortage (it never reached Ozon)."
  {:malli/schema [:=> [:cat :map :map] [:vector :map]]}
  [facts {:keys [kind return-schema from-warehouse to-warehouse] :as operation}]
  (if-not (proposals/entry-kind operation)
    []
    (case kind
      "fbo-posting" [{:term :sold :warehouse-of #(proposals/stated-warehouse facts operation %)}]
      "return" (if (or (= "fbs" return-schema) (proposals/received-by-seller? operation))
                 []
                 [{:term :returned :warehouse-of #(proposals/stated-warehouse facts operation %)}])
      "return-move" [{:term :removed :warehouse-of (constantly from-warehouse) :side :from} {:term :returned :warehouse-of (constantly to-warehouse) :side :to}]
      "supply" [{:term :supplied :warehouse-of (constantly to-warehouse) :side :to}]
      "removal" [{:term :removed :warehouse-of (constantly from-warehouse) :side :from}]
      [])))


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
  gone. An accepted record no longer names source lines, so its lines are found by item, in order. A return a member
  keeps as a customer return is read as one."
  {:malli/schema [:=> [:cat :map :map [:maybe :map]] :map]}
  [facts {:keys [source-operation-id lines] :as operation} {:keys [record-revision-id occurred-at from-warehouse-id to-warehouse-id] :as stored}]
  (if-let [moved (when stored (seq (movements facts (proposals/effective facts (cond-> operation (= "customer-return" (:kind stored)) (assoc :customer-return true))))))]
    (let [operation (cond-> operation (= "customer-return" (:kind stored)) (assoc :customer-return true))
          same?     (fn [{:keys [line-key]} {:keys [stock-item-id]} entered]
                      (if record-revision-id
                        (and stock-item-id (= stock-item-id (:stock-item-id entered)))
                        (= (str source-operation-id "/" line-key) (:line-id entered))))
          held      (fn [line {:keys [quantity warehouse-id]}]
                      (reduce (fn [line {:keys [term warehouse-of side]}]
                                (let [place (held-in facts (warehouse-of line) (or (case side :from from-warehouse-id :to to-warehouse-id nil) warehouse-id))]
                                  (cond-> line place (assoc-in [:held-in term] place))))
                              (cond-> line quantity (assoc :quantity (str quantity)))
                              moved))
          [lines]   (reduce (fn [[found left] [line resolved]]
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
                  warehouse                    (or (get-in line [:held-in term]) (warehouse-of line))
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
          (when-let [moved (seq (movements facts (proposals/effective facts operation)))]
            (for [[line resolved] (map vector (proposals/json lines) (proposals/resolve-lines facts operation)) movement moved] [line movement resolved]))) found
    (update found :reasons (comp vec distinct))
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


(defn- lacked
  "Units a place was short of before `at`, when it starts empty: they were there at the start."
  {:malli/schema [:=> [:cat [:sequential :map] inst?] :int]}
  [effects at]
  (- (reduce min 0 (reductions + 0 (for [{:keys [term quantity]} (sort-by (juxt :at #(if (#{:returned :supplied} (:term %)) 0 1)) (filter #(.isBefore ^Instant (:at %) at) effects))]
                                     (if (#{:returned :supplied} term) quantity (- quantity)))))))


(defn- covers
  "The moves that explain an item's surplus, from the totals of its `places` and its dated `effects`. Returns go from
  earliest to latest, each to the cluster with the largest surplus left. Not more than the returns place lacks: what
  Ozon still holds outside the clusters, or sold from there, went to none."
  {:malli/schema [:=> [:cat :map [:sequential :map] fn?] [:vector Cover]]}
  [{:keys [places]} effects allowed?]
  (let [unplaced  (sort-by (juxt :at :source) (filter :unplaced effects))
        over      (fn [place] (total (line place (places place))))
        surpluses (when (seq unplaced)
                    (into {} (for [place (keys places)
                                   :when (re-find #":ozon-cluster:" place)
                                   :let  [left (- (over place) (lacked (filter #(= place (:place %)) effects) (:at (first unplaced))))]
                                   :when (and (pos? left) (allowed? place))]
                               [place left])))
        missing   (if (seq unplaced) (max 0 (- (over (:place (first unplaced))))) 0)]
    (loop [found [] [{:keys [source at quantity] :as effect} & more :as queue] unplaced surpluses surpluses missing missing]
      (let [[place left] (first (sort-by (juxt (comp - val) key) surpluses))]
        (if (or (empty? queue) (nil? place) (zero? missing))
          found
          (let [units (min quantity left missing)]
            (recur (conj found {:source source :place place :quantity units :occurred-at (str at)})
                   (if (= units quantity) more (cons (update effect :quantity - units) more))
                   (if (= units left) (dissoc surpluses place) (update surpluses place - units))
                   (- missing units))))))))


(defn- covered
  "The item with its covering moves, if any, counted in both places."
  {:malli/schema [:=> [:cat :map [:sequential :map] fn?] :map]}
  [item effects allowed?]
  (let [moves  (covers item effects (partial allowed? item))
        origin (:place (first (filter :unplaced effects)))]
    (cond-> (reduce (fn [item {:keys [place quantity]}]
                      (-> item (update-in [:places place :returned] (fnil + 0) quantity) (update-in [:places origin :removed] (fnil + 0) quantity)))
                    item moves)
      (seq moves) (assoc :covers moves))))


(defn- dated
  "The operation's effects with its time and id; `unplaced` those of a return Ozon put in a place it did not name."
  {:malli/schema [:=> [:cat :map :map [:map [:effects [:vector Effect]]]] [:vector :map]]}
  [facts {:keys [source-operation-id occurred-at] :as operation} {:keys [effects]}]
  (let [unplaced? (delay (proposals/unplaced-return? facts operation))]
    (mapv #(assoc % :source source-operation-id :at (Instant/parse occurred-at)
                  :unplaced (boolean (and (= :returned (:term %)) (str/includes? (:place %) ":ozon-returns:") @unplaced?)))
          effects)))


(defn calculate
  "Ozon's stock at `start`, from the warehouse stock `figures` read at `snapshot-at` and the operations in `facts`
  between the two. `stored`, items calculated before, state that stock instead: figures are kept for a while only.
  `cover?`, of an item and a cluster, says whether returns may cover a surplus there (default everywhere)."
  {:malli/schema [:=> [:cat :map [:map [:start :string] [:snapshot-run :string] [:snapshot-at :string] [:figures {:optional true} [:sequential :map]]
                                  [:stored {:optional true} [:sequential Calculated]] [:cover? {:optional true} fn?]]] Calculation]}
  [facts {:keys [start snapshot-run snapshot-at figures stored cover?] :or {cover? (constantly true)} :as window}]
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
                      (sort-by :source-operation-id (vals (:operations facts))))
        moved   (group-by :item (mapcat (fn [[id found]] (when (seq (:effects found)) (dated facts (get-in facts [:operations id]) found))) read))]
    {:start   start :snapshot-run snapshot-run :snapshot-at snapshot-at
     :counted (into [] (keep (fn [[id {:keys [effects]}]] (when (seq effects) id))) read)
     :items   (mapv (fn [[id item]] (finished (covered item (get moved id []) cover?))) (sort-by key (reduce add stocked (map second read))))}))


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
