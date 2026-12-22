(ns tover.marketplace.operations.proposals
  "Board chapter 45 slice 2 · Propose the imported operation: from one synced source operation and the facts at
  hand, the pending inventory entry it becomes, or nil when it has no inventory effect.

  Pure. `operation` is a `::sync/source-operations` row (lines and missing facts as JSON text). Every operation whose
  evidence names an inventory effect (the board's kind table) is proposed. A line takes the stock item of its
  confirmed product mapping, else of its one preselected candidate, else names the Ozon listing as a new item; a
  warehouse is the confirmed one, else the Ozon warehouse's name. Missing facts (time, quantity, warehouse) are
  listed; they never block the proposal, and a line is never dropped, split or merged."
  (:require
    [clojure.string :as str]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.products.guard :as guard]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.observations :as observations]
    [tover.marketplace.sync.ozon :as ozon])
  (:import
    [java.time Instant]))


(def Facts
  "`connection` the connection row, `products` the connection's listings (identifiers parsed or JSON text), `mappings` product mappings and
  `warehouse-mappings` warehouse mappings by external id, `external-warehouses` the observed Ozon warehouses by
  external id, `guard-facts` the catalogue (products, stock items, barcodes, definitions) candidates and the Mapping
  Guard read, `operations` source operations by id (a return's original posting), `currency` the Workspace
  Currency. `candidate-index` and `guard-index` are `guard-facts` indexed once for many operations (`with-indexes`);
  without them each line indexes `guard-facts` itself."
  [:map
   [:candidate-index {:optional true} [:maybe :map]]
   [:guard-index {:optional true} [:maybe :map]]
   ;; `products` by id, and by identifier per connection (`with-indexes`).
   [:listing-rows {:optional true} [:map-of :string :map]]
   [:listing-indexes {:optional true} [:map-of :string :map]]
   ;; `external-warehouses` in one cluster by name per connection (`with-indexes`).
   [:place-index {:optional true} :map]
   [:connection {:optional true} [:maybe :map]]
   [:products {:optional true} [:sequential :map]]
   [:mappings {:optional true} [:map-of :string :map]]
   [:warehouse-mappings {:optional true} [:map-of :string :map]]
   ;; By Ozon cluster id, over every connection's links (`cluster-warehouses`).
   [:cluster-warehouses {:optional true} [:map-of :string :string]]
   [:external-warehouses {:optional true} [:map-of :string :map]]
   [:guard-facts {:optional true} [:maybe :map]]
   [:operations {:optional true} [:map-of :string :map]]
   [:currency {:optional true} [:maybe :string]]
   ;; The source of the connection's latest accepted supply, and the workspace default warehouse (board 09).
   [:supply-origin {:optional true} [:maybe :string]]
   [:default-warehouse-id {:optional true} [:maybe :string]]])


(def Operation
  [:map [:source-operation-id :string] [:connection-id :string] [:kind :string] [:status {:optional true} [:maybe :string]]])


(def ResolvedLine
  "A line Tover cannot resolve to a stock item carries the listing as a new item (`product-name`, `article`,
  `barcodes`, `unit`); `findings` are what the Mapping Guard finds for its confirmed mapping."
  [:map
   [:line-key :string]
   [:external-product-id {:optional true} :string]
   [:mapping {:optional true} :map]
   [:stock-item-id {:optional true} :string]
   [:product-name {:optional true} :string]
   [:variant-label {:optional true} :string]
   [:article {:optional true} :string]
   [:barcodes {:optional true} [:vector :string]]
   [:unit {:optional true} :string]
   [:quantity {:optional true} :int]
   [:warehouse-id {:optional true} :string]
   [:warehouse-name {:optional true} :string]
   [:unit-price {:optional true} :string]
   [:findings {:optional true} [:vector :string]]])


(def EntryLine
  [:map [:line-id :string] [:stock-item-id {:optional true} :string] [:product-name {:optional true} :string]
   [:variant-label {:optional true} :string] [:article {:optional true} :string] [:barcodes {:optional true} [:vector :string]] [:unit {:optional true} :string]
   [:quantity {:optional true} :int] [:warehouse-id {:optional true} :string] [:warehouse-name {:optional true} :string]
   [:unit-price {:optional true} :string]])


(def Proposal
  [:map
   [:entry [:map [:kind [:enum "sale" "customer-return" "transfer" "write-off"]] [:occurred-at {:optional true} :string]
            [:from-warehouse-id {:optional true} :string] [:from-warehouse-name {:optional true} :string]
            [:to-warehouse-id {:optional true} :string] [:to-warehouse-name {:optional true} :string]
            [:reason {:optional true} :string] [:lines [:vector EntryLine]]]]
   [:missing [:vector :string]]
   [:findings [:vector :string]]
   ;; A warehouse Ozon did not state, filled in: by field ("from-warehouse", "to-warehouse", or "warehouse" for every line), where
   ;; it came from ("seller", "last-supply" or "default") and the warehouse. Shown marked while the entry still holds it.
   [:prefilled {:optional true} [:map-of :string [:map [:origin [:enum "seller" "last-supply" "default"]] [:warehouse-id :string]]]]])


(def disposed-reason "Disposed by Ozon")


(def shortage-reason
  "The write-off reason of a supply's shortage (board, 2026-12-02)."
  "shortage at Ozon acceptance")


(def shortage-suffix
  "A supply's shortage is proposed as its own source operation `<supply>/shortage`, so it is trashed, accepted and
  withdrawn apart from the supply's transfer: the documented exception to one entry per source operation."
  "/shortage")


(def compensated-finding "Compensated by Ozon")


(def listing-changed-finding "Ozon listing changed")


(def supply-returns-finding
  "On a supply's shortage, followed by `: <units>`: units of its products Ozon gave back out of supplies since."
  "Ozon returned units from supplies")


(def stock-type-finding
  "On a removal, followed by `: <what Ozon says it takes away>`, such as «Брак»."
  "Ozon stock type")


(def supply-disposals-finding
  "On a supply's shortage, followed by `: <units>`: units of its products Ozon disposed of out of supplies since."
  "Ozon disposed of units from supplies")


(defn json
  "Stored JSON text, or the value itself when already read."
  {:malli/schema [:=> [:cat :any] :any]}
  [value]
  (if (string? value) (observations/read-json value) value))


(defn- status
  {:malli/schema [:=> [:cat :map] :string]}
  [operation]
  (str/lower-case (or (:status operation) "")))


(def ^:private received-statuses
  "Return statuses stating a receipt, by Ozon or by the seller."
  #{"returned" "returnedtoozon" "receivedbyseller"})


(defn received-by-seller?
  {:malli/schema [:=> [:cat :map] :boolean]}
  [operation]
  (= "receivedbyseller" (status operation)))


(def ^:private no-effect-statuses
  "Return statuses that never put stock back; every cancelled status is one too."
  #{"rejected" "utilized"})


(defn- return-counts?
  "Not cancelled, rejected or utilized, and received by its status, compensated (proposed with that finding) or
  finished otherwise, its missing facts then entered by a member. Initiation adds no stock."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [terminal compensated] :as operation}]
  (let [s (status operation)]
    (boolean
      (and (not (contains? no-effect-statuses s))
           (not (str/includes? s "cancel"))
           (or (contains? received-statuses s) compensated terminal)))))


(defn supply-removal?
  "Whether a removal is of units Ozon gave back or disposed of out of a supply instead of accepting them. They never
  entered Ozon stock: the supply's transfer never moved them, and its shortage already writes them off."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [kind source-operation-id]}]
  (and (= "removal" kind) (str/includes? source-operation-id ":removal:from-supply/")))


(defn entry-kind
  "Board 45 slice 2 · the kind table: what the operation's evidence becomes, or nil for none. A return may become
  something else by its posting: read it through `effective` first."
  {:malli/schema [:=> [:cat Operation] [:maybe :string]]}
  [{:keys [kind occurred-at handed-over-at disposed from-warehouse to-warehouse] :as operation}]
  (case kind
    ("fbs-posting" "fbo-posting") (when (or occurred-at handed-over-at (contains? ozon/after-handover (status operation))) "sale")
    ("return" "rfbs-return") (when (return-counts? operation) "customer-return")
    "supply" (when (ozon/counted-supply (status operation)) "transfer")
    "return-move" (when (not= from-warehouse to-warehouse) "transfer")
    "supply-shortage" (when (ozon/counted-supply (status operation)) "write-off")
    ;; Board 45, 2026-12-22: a removal from Ozon stock is proposed at once, its missing facts noted.
    "removal" (when-not (or (supply-removal? operation) (some #(str/includes? (status operation) %) ["отмен" "cancel"]))
                (if disposed "write-off" "transfer"))
    nil))


(defn virtual?
  "Board 17, 2026-12-22: whether the operation is a sale from an Ozon seller warehouse a member marked virtual (no unit
  is there, as for self-buyouts) or a return of one. Nothing moves, so nothing is proposed."
  {:malli/schema [:=> [:cat :map :map] :boolean]}
  [facts {:keys [kind from-warehouse related-operation]}]
  (let [virtual #(= "virtual" (get-in facts [:warehouse-mappings % :state]))]
    (boolean (case kind
               ("fbs-posting" "fbo-posting") (virtual from-warehouse)
               ("return" "rfbs-return") (some-> (get-in facts [:operations related-operation :from-warehouse]) virtual)
               false))))


(defn before-start?
  "Board 45 · Calculate Ozon opening stock: whether the operation happened before the connection's records begin. Its
  effect is in the opening stock."
  {:malli/schema [:=> [:cat :map :map] :boolean]}
  [facts {:keys [occurred-at]}]
  (let [start (get-in facts [:connection :opening-start])]
    (boolean (and start occurred-at (.isBefore (Instant/parse occurred-at) (Instant/parse start))))))


(defn- confirmed-warehouse
  "The Tover warehouse an external warehouse is confirmed as, or nil."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :string]]}
  [facts external-id]
  (let [mapping (get-in facts [:warehouse-mappings external-id])]
    (when (= "confirmed" (:state mapping)) (:warehouse-id mapping))))


(defn cluster-warehouses
  "The Tover warehouse each Ozon cluster, and the returns place, is linked to in any store, by `provenance/cluster-key`, from `mappings` (rows
  of every connection); of several, the least id. One Ozon cluster is one warehouse of the workspace."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]]] [:map-of :string :string]]}
  [mappings]
  (reduce (fn [found {:keys [warehouse-id] :as mapping}]
            (update found (provenance/cluster-key mapping) #(if (and % (neg? (compare % warehouse-id))) % warehouse-id)))
          {}
          (filter #(and (= "confirmed" (:state %)) (#{"ozon-cluster" "ozon-returns"} (:warehouse-type %))) mappings)))


(defn- seller-warehouse
  "The connection's only confirmed seller warehouse (FBS or rFBS), else nil."
  {:malli/schema [:=> [:cat :map :string] [:maybe :string]]}
  [facts connection-id]
  (let [ids (distinct (keep #(when (and (= connection-id (:connection-id %)) (= "confirmed" (:state %))
                                        (#{"fbs" "rfbs"} (:warehouse-type %)))
                               (:warehouse-id %))
                            (vals (:warehouse-mappings facts))))]
    (when (= 1 (count ids)) (first ids))))


(defn- warehouse-name
  "The Ozon warehouse's name, else its source id; a cluster's is `Ozon · <name>`, and so is the returns place's."
  {:malli/schema [:=> [:cat :map :string] :string]}
  [facts external-id]
  (let [returns? (str/includes? external-id ":ozon-returns:")
        observed (if returns? (provenance/returns-warehouse "") (get-in facts [:external-warehouses external-id]))
        name     (or (some-> (:name observed) str/trim not-empty)
                     (some-> (:source-id observed) str not-empty)
                     (some-> (get-in facts [:warehouse-mappings external-id :name]) str/trim not-empty)
                     (last (str/split external-id #":")))]
    (if (or returns? (str/includes? external-id ":ozon-cluster:")) (str "Ozon · " name) name)))


(defn- listed-cluster
  "An `fbo` warehouse's cluster (nil when no cluster lists it); any other external warehouse is itself."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :string]]}
  [facts external-id]
  (if (and external-id (str/includes? external-id ":fbo:"))
    (let [cluster (get-in facts [:external-warehouses external-id :cluster-id])]
      ;; Linked directly before clusters existed and its cluster not linked yet (or not at the time corrections read
      ;; back): the old link still places it. The cluster migration links the cluster.
      (if (and (not (confirmed-warehouse facts cluster)) (confirmed-warehouse facts external-id))
        external-id
        cluster))
    external-id))


(defn unclustered?
  "Whether the Ozon warehouse lies in no cluster, usually a pickup point. Unknown, so false, until the store's clusters
  were read."
  {:malli/schema [:=> [:cat :map [:maybe :string]] :boolean]}
  [facts external-id]
  (boolean (and external-id (str/includes? external-id ":fbo:") (nil? (listed-cluster facts external-id))
                (some :cluster-id (vals (:external-warehouses facts))))))


(defn cluster-of
  "Board 45 · Place Ozon operations in clusters: Ozon FBO stock lives in its cluster, and what lies in no cluster is
  returned goods in a pickup point: the returns place. Nil for an FBO warehouse while no cluster is known; any other
  external warehouse is itself."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :string]]}
  [facts external-id]
  (if (unclustered? facts external-id)
    (provenance/returns-place (first (str/split external-id #":fbo:")))
    (listed-cluster facts external-id)))


(defn supply-place
  "Where a supply arrives: its cluster. Nil for an Ozon warehouse in no cluster: a supply never goes to the returns place."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :string]]}
  [facts external-id]
  (when-not (unclustered? facts external-id) (listed-cluster facts external-id)))


(defn warehouse
  "`{:warehouse-id}` for a confirmed external warehouse, else `{:warehouse-name}`; nil without one. An FBO warehouse
  is its cluster, and a cluster this store has not linked takes the warehouse another store linked it to."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :map]]}
  [facts external-id]
  (when-let [external-id (cluster-of facts external-id)]
    (if-let [id (or (confirmed-warehouse facts external-id)
                    (get (:cluster-warehouses facts) (provenance/cluster-key {:external-warehouse-id external-id})))]
      {:warehouse-id id}
      {:warehouse-name (warehouse-name facts external-id)})))


(defn- fbo-return?
  "By the scheme Ozon states, else by the kind of posting it returns."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [kind return-schema related-operation]}]
  (and (= "return" kind)
       (if return-schema (= "fbo" return-schema) (boolean (some-> related-operation (str/includes? ":fbo-posting:"))))))


(defn- place-key
  "What names of one place share: Ozon adds «ВОЗВРАТЫ» to the name of its warehouse, and spaces or underscores vary."
  {:malli/schema [:=> [:cat [:maybe :string]] :string]}
  [name]
  (-> (or name "") str/upper-case (str/replace "ВОЗВРАТЫ" "") (str/replace #"[\s_]+" "")))


(defn- place-index
  "{[connection-id place-key] fbo warehouse id} of the Ozon warehouses in a cluster; a name that lies in several
  clusters places nothing."
  {:malli/schema [:=> [:cat :map] :map]}
  [facts]
  (into {} (for [[k rows] (group-by (juxt :connection-id (comp place-key :name))
                                    (filter #(and (= "fbo" (:warehouse-type %)) (not= "" (place-key (:name %)))) (vals (:external-warehouses facts))))
                 :when    (and (= 1 (count (distinct (map :cluster-id rows)))) (:cluster-id (first rows)))]
             [k (first (sort (map :external-warehouse-id rows)))])))


(defn return-warehouse-id
  "Board 41 § Return place: the Ozon warehouse in a cluster whose name is the place of a return, or nil for a pickup
  point, no name or an unknown one. Ozon numbers return places apart from warehouses, so only the name tells."
  {:malli/schema [:=> [:cat :map :map] [:maybe :string]]}
  [facts {:keys [connection-id return-place]}]
  (when return-place
    (get (or (:place-index facts) (place-index facts)) [connection-id (place-key return-place)])))


(defn removal-place
  "Board 45, 2026-12-22: the Ozon warehouse a removal leaves. Ozon names it only by name, as the place."
  {:malli/schema [:=> [:cat :map :map] [:maybe :string]]}
  [facts {:keys [from-warehouse] :as operation}]
  (or from-warehouse (return-warehouse-id facts operation)))


(defn unplaced-return?
  "Whether Ozon received the return in a place it did not name, or named none of its warehouses. A pickup point is
  named: the unit is there."
  {:malli/schema [:=> [:cat :map :map] :boolean]}
  [facts {:keys [return-place] :as operation}]
  (and (fbo-return? operation) (= "returnedtoozon" (status operation)) (nil? (return-warehouse-id facts operation))
       (not (str/starts-with? (str/lower-case (or return-place "")) "пункт выдачи"))))


(defn- arrival
  "Where an FBO return Ozon received is: the named Ozon warehouse, else the returns place."
  {:malli/schema [:=> [:cat :map :map] :string]}
  [facts {:keys [connection-id] :as operation}]
  (or (return-warehouse-id facts operation) (provenance/returns-place connection-id)))


(defn effective
  "Board 45 § Returns by the place Ozon states: the operation as its effect reads it. A return Ozon received of an FBO
  posting cancelled without a handover time is no customer return, as nothing was sold: it is a `return-move` from the
  posting's cluster to where the return arrived, with no effect within one place. Any other operation is itself, and
  so is a return marked `:customer-return`, which a member or an accepted record keeps as one."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [facts {:keys [related-operation customer-return] :as operation}]
  (let [posting (get-in facts [:operations related-operation])]
    (if-not (and (not customer-return) (fbo-return? operation) (= "returnedtoozon" (status operation))
                 (= "fbo-posting" (:kind posting)) (observations/cancelled? (:status posting)) (not (:occurred-at posting)) (not (:handed-over-at posting)))
      operation
      (let [from (cluster-of facts (:from-warehouse posting))]
        (cond-> (assoc operation :kind "return-move" :to-warehouse (cluster-of facts (arrival facts operation))
                       :missing (observations/write-json (cond-> (vec (remove #{"receiving warehouse"} (json (:missing operation)))) (nil? from) (conj "warehouse"))))
          from (assoc :from-warehouse from))))))


(declare stated-warehouse)


(defn- return-warehouse
  "Board kind table: an FBO return received by the seller takes the connection's only seller warehouse, else the
  workspace default (prefilled); one received by Ozon goes where it arrived (`arrival`); an FBS return the original posting's
  warehouse. An rFBS return is not prefilled."
  {:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  [facts {:keys [kind connection-id] :as operation}]
  (when (= "return" kind)
    (if (and (fbo-return? operation) (received-by-seller? operation))
      (if-let [id (seller-warehouse facts connection-id)]
        {:warehouse-id id}
        (some->> (:default-warehouse-id facts) (hash-map :prefilled "default" :warehouse-id)))
      (warehouse facts (stated-warehouse facts operation {})))))


(defn- line-warehouse
  "The warehouse a line of a sale, return or write-off affects; a transfer's lines take the entry's."
  {:malli/schema [:=> [:cat :map :map :map] [:maybe :map]]}
  [facts operation line]
  (case (:kind operation)
    ("return" "rfbs-return") (return-warehouse facts operation)
    ("supply" "supply-shortage" "return-move") nil
    ;; A disposal is a write-off at the removal's warehouse; a removal given out is a transfer (the entry's).
    "removal" (when (:disposed operation) (warehouse facts (stated-warehouse facts operation line)))
    (warehouse facts (or (:warehouse line) (:from-warehouse operation)))))


(defn- listing-index
  "Active identifiers of the connection's listings: {[type value] #{external-product-id}}."
  {:malli/schema [:=> [:cat :map :string] :map]}
  [facts connection-id]
  (reduce (fn [index {:keys [external-product-id identifiers]}]
            (reduce (fn [index {:keys [type value active]}]
                      (cond-> index (not (false? active)) (update [type value] (fnil conj #{}) external-product-id)))
                    index (json identifiers)))
          {} (filter #(= connection-id (:connection-id %)) (:products facts))))


(defn- connection-index
  {:malli/schema [:=> [:cat :map :string] :map]}
  [facts connection-id]
  (or (get-in facts [:listing-indexes connection-id]) (listing-index facts connection-id)))


(defn- listing
  "By SKU, then product id, then article; an identifier two listings hold resolves to none."
  {:malli/schema [:=> [:cat :map [:maybe [:sequential :map]]] [:maybe :string]]}
  [index identifiers]
  (reduce (fn [_ type]
            (let [ids (into #{} (comp (filter #(= type (:type %))) (mapcat #(get index [type (:value %)]))) identifiers)]
              (case (count ids)
                0 nil
                1 (reduced (first ids))
                (reduced nil))))
          nil ["sku" "product-id" "article"]))


(defn whole-quantity
  "A line quantity as stated text: plain digits, at most nine as entries take them, above 0; else nil. Never
  truncated: a sign, a decimal point or an exponent is no whole quantity."
  {:malli/schema [:=> [:cat :any] [:maybe :int]]}
  [text]
  (when-let [digits (some->> text str str/trim (re-matches #"\d{1,9}"))]
    (let [n (parse-long digits)] (when (pos? n) n))))


(defn- unit-price
  "The stated price, only in the Workspace Currency."
  {:malli/schema [:=> [:cat :map :map] [:maybe :string]]}
  [facts {:keys [price price-currency]}]
  (when (and price (some? (:currency facts)) (= (:currency facts) price-currency))
    (try (.toPlainString (bigdec price)) (catch NumberFormatException _ nil))))


(defn- listing-row
  "The connection's listing with its identifiers and attributes read."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :map]]}
  [facts external-product-id]
  (when external-product-id
    (some-> (if-let [rows (:listing-rows facts)]
              (get rows external-product-id)
              (some #(when (= external-product-id (:external-product-id %)) %) (:products facts)))
            (update :identifiers #(vec (json %)))
            (update :attributes #(vec (json %))))))


(defn- identifier-values
  {:malli/schema [:=> [:cat [:maybe :map] :string] [:vector :string]]}
  [listing type]
  (into [] (comp (filter #(and (= type (:type %)) (not (false? (:active %))))) (keep #(some-> (:value %) str str/trim not-empty))
                 (distinct))
        (:identifiers listing)))


(defn listing-fields
  "What the Operations page shows of an Ozon listing: its SKUs, barcodes, article, name (identifiers joined by
  \", \") and main image URL; `:barcodes`, each usable barcode on its own, for a stock item registered from it."
  {:malli/schema [:=> [:cat [:maybe :map]] [:map [:sku :string] [:barcode :string] [:article :string] [:name :string] [:image :string]
                                            [:barcodes [:vector :string]]]]}
  [listing]
  (let [joined #(str/join ", " (identifier-values listing %))]
    {:sku      (joined "sku") :barcode (joined "barcode") :article (joined "article") :name (or (some-> (:name listing) str/trim) "")
     :image    (or (some-> (:image listing) str/trim) "")
     :barcodes (into [] (keep candidates/usable-barcode) (identifier-values listing "barcode"))}))


(defn- shared-names
  "Listing names more than one listing of a store bears (board 17, 2026-12-22)."
  {:malli/schema [:=> [:cat :map] [:set :string]]}
  [{:keys [products shared-names]}]
  (or shared-names
      (into #{} (comp (filter (fn [[_ n]] (< 1 n))) (map (comp second key)))
            (frequencies (keep #(when-let [n (some-> (:name %) str/trim not-empty)] [(:connection-id %) n]) products)))))


(defn with-indexes
  "`facts` with the listings, and `guard-facts` for candidates and the Mapping Guard, indexed once for every line of an
  intake round."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [guard-facts products] :as facts}]
  (cond-> (assoc facts
                 :listing-rows (into {} (map (juxt :external-product-id identity)) products)
                 :listing-indexes (into {} (map (juxt identity #(listing-index facts %))) (distinct (keep :connection-id products)))
                 :place-index (place-index facts)
                 :shared-names (shared-names facts))
    guard-facts (assoc :candidate-index (candidates/catalogue-index guard-facts) :guard-index (guard/catalogue-index guard-facts))))


(defn- candidate
  "The one preselected candidate stock item of a listing, else nil."
  {:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe :string]]}
  [facts listing]
  (when (and listing (:guard-facts facts))
    (let [index (or (:candidate-index facts) (candidates/catalogue-index (:guard-facts facts)))
          found (filter :preselected? (:candidates (candidates/indexed-candidates index listing)))]
      (when (= 1 (count found)) (:stock-item-id (first found))))))


(defn- new-item
  "Board kind table § unresolved line: the Ozon listing as a new item to register, named after the listing, else its
  article, else its source id. Round 2: with no listing, the line's own Ozon article comes before its SKU. Board 17,
  2026-12-22 (the seller's choice): each listing is a product of its own. When other listings of the store share its
  name, the product is named after its article, as the seller names them in the catalogue, so they stay apart."
  {:malli/schema [:=> [:cat [:maybe :map] :map [:maybe [:set :string]]] :map]}
  [listing line shared]
  (let [stated   (json (:identifiers line))
        value    #(some-> (:value %) str str/trim not-empty)
        article  (or (first (identifier-values listing "article")) (some #(when (= "article" (:type %)) (value %)) stated))
        barcodes (into [] (keep candidates/usable-barcode) (identifier-values listing "barcode"))
        fallback (some value stated)
        named    (some-> (:name listing) str/trim not-empty)]
    (cond-> {:product-name (or (when (contains? shared named) article) named article (:source-id listing) fallback (:line-key line))
             :unit         candidates/default-unit}
      article (assoc :article article)
      (seq barcodes) (assoc :barcodes barcodes))))


(defn- guard-findings
  "`Ozon listing changed` per reason the Mapping Guard finds for a used confirmed mapping."
  {:malli/schema [:=> [:cat :map [:maybe :map] [:maybe :map]] [:vector :string]]}
  [facts listing mapping]
  (if (and listing (:guard-facts facts) (= "confirmed" (:state mapping)))
    (mapv (fn [{:keys [rule before after]}] (str listing-changed-finding ": " rule " " before " → " after))
          (guard/reasons (cond-> {:listing listing :catalogue (:guard-facts facts)}
                           (:guard-index facts) (assoc ::guard/index (:guard-index facts)))
                         mapping))
    []))


(defn resolve-item
  "The stock item the listing's confirmed mapping, else its one preselected candidate, names; otherwise the listing,
  or a `line` of none, as a new item. With the `:mapping` and its findings. A listing in `:own-items` is its own item
  whatever it was mapped to since: a stored opening calculation counts it so."
  {:malli/schema [:=> [:cat :map [:maybe :string] :map] :map]}
  [facts listing-id line]
  (let [listing  (listing-row facts listing-id)
        mapping  (get-in facts [:mappings listing-id])
        mapped   (when (= "confirmed" (:state mapping)) (:stock-item-id mapping))
        item     (when-not (contains? (:own-items facts) listing-id) (or mapped (candidate facts listing)))
        findings (when mapped (guard-findings facts listing mapping))]
    (cond-> {}
      listing-id (assoc :external-product-id listing-id)
      mapping (assoc :mapping mapping)
      item (assoc :stock-item-id item)
      (not item) (merge (new-item listing line (shared-names facts)))
      (seq findings) (assoc :findings findings))))


(defn resolve-lines
  "Every line of the operation, in order: the stock item its confirmed mapping, else its one preselected candidate,
  names; otherwise the listing as a new item. Its warehouse is the confirmed one, else the Ozon warehouse's name."
  {:malli/schema [:=> [:cat Facts Operation] [:vector ResolvedLine]]}
  [facts stated]
  (let [{:keys [connection-id] :as operation} (effective facts stated)
        index (connection-index facts connection-id)
        kind (entry-kind operation)]
    (mapv (fn [{:keys [line-key identifiers quantity] :as line}]
            (let [warehouse (line-warehouse facts operation line)
                  price     (when (#{"sale" "customer-return"} kind) (unit-price facts line))
                  stated    (or (:warehouse line) (:from-warehouse operation))]
              (cond-> (merge {:line-key line-key} warehouse (resolve-item facts (listing index identifiers) line))
                (and (nil? warehouse) stated (str/includes? stated ":fbo:")
                     (not (#{"return" "rfbs-return" "return-move" "supply" "supply-shortage" "removal"} (:kind operation))))
                (assoc :unclustered true)
                (whole-quantity quantity) (assoc :quantity (whole-quantity quantity))
                price (assoc :unit-price price))))
          (json (:lines operation)))))


(defn stated-warehouse
  "The Ozon warehouse a line's warehouse is taken from, as `line-warehouse` takes it: none for a transfer's lines (the
  entry's), an rFBS return, or an FBO return received by the seller; where it arrived for one Ozon received; a
  disposal's is the removal's warehouse."
  {:malli/schema [:=> [:cat :map :map :map] [:maybe :string]]}
  [facts {:keys [kind related-operation from-warehouse] :as operation} line]
  (case kind
    "return" (cond (not (fbo-return? operation)) (get-in facts [:operations related-operation :from-warehouse])
                   (not (received-by-seller? operation)) (arrival facts operation))
    ("rfbs-return" "supply" "return-move") nil
    "removal" (when (:disposed operation) (removal-place facts operation))
    (or (:warehouse line) from-warehouse)))


(defn line-links
  "Marketplace 7 · which Ozon listing (`:external-product-id`, when one listing holds the line's identifiers) and
  Ozon warehouse (`:external-warehouse-id`) each line of the operation names, by line key. Acceptance saves the
  links its reviewed lines resolve."
  {:malli/schema [:=> [:cat Facts Operation] [:map-of :string [:map [:external-product-id {:optional true} :string]
                                                               [:external-warehouse-id {:optional true} :string]]]]}
  [facts stated]
  (let [{:keys [connection-id] :as operation} (effective facts stated)
        index (connection-index facts connection-id)]
    (into {} (map (fn [{:keys [line-key identifiers] :as line}]
                    [line-key (into {} (remove (comp nil? val))
                                    {:external-product-id   (listing index identifiers)
                                     :external-warehouse-id (cluster-of facts (stated-warehouse facts operation line))})]))
          (json (:lines operation)))))


(defn- missing-facts
  "The observation's missing facts, with a quantity that is not whole and a receiving warehouse the prefill gave."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:vector :string]]}
  [operation lines]
  (let [stated   (vec (json (:missing operation)))
        returned (#{"return" "rfbs-return"} (:kind operation))
        placed?  #(some % [:warehouse-id :warehouse-name])]
    (vec (distinct (cond->> (concat stated (when (some (comp nil? :quantity) lines) ["line quantity"]))
                     (and returned (every? placed? lines)) (remove #{"receiving warehouse"})
                     (and returned (not-every? placed? lines) (not (some #{"receiving warehouse"} stated)))
                     (#(concat % ["receiving warehouse"]))
                     ;; Board 45: an FBO warehouse places nothing while no cluster is known.
                     (and (not returned) (some :unclustered lines)) (#(concat % ["warehouse"])))))))


(def ^:private line-keys
  [:stock-item-id :product-name :variant-label :article :barcodes :unit :quantity :warehouse-id :warehouse-name :unit-price])


(defn- counted
  "A stated count, 0 included: Ozon counting none of a line is a fact."
  {:malli/schema [:=> [:cat :any] [:maybe :int]]}
  [value]
  (some->> value str str/trim (re-matches #"\d{1,9}") parse-long))


(defn- uncounted?
  "A supply line Ozon counted none of: not moved, only written off as shortage."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [line]
  (= 0 (counted (:quantity line))))


(defn shortage-operation
  "Of a counted supply, the source operation of its shortage: each line Ozon counted fewer of than declared, with
  the difference as its quantity; nil when no line is short. A surplus moves what was counted and adds nothing.
  Board 45, 2026-12-22: nil when Ozon counted none of the whole supply. It did not take the supply, and the units
  went back to the seller (a removal from the supply), so nothing left the seller's warehouse."
  {:malli/schema [:=> [:cat :map] [:maybe :map]]}
  [{:keys [kind source-operation-id] :as operation}]
  (when (and (= "supply" kind) (ozon/counted-supply (status operation))
             (not (every? uncounted? (json (:lines operation)))))
    (let [short (vec (keep (fn [{:keys [declared-quantity quantity] :as line}]
                             (let [declared (counted declared-quantity) received (counted quantity)]
                               (when (and declared received (> declared received))
                                 (-> line (assoc :quantity (str (- declared received))) (dissoc :warehouse)))))
                           (json (:lines operation))))]
      (when (seq short)
        (assoc operation :source-operation-id (str source-operation-id shortage-suffix) :kind "supply-shortage"
               :lines (observations/write-json short) :missing (observations/write-json []))))))


(defn with-shortages
  "Source operations by id, with each completed supply's shortage operation beside it."
  {:malli/schema [:=> [:cat [:maybe [:map-of :string :map]]] [:map-of :string :map]]}
  [operations]
  (into (or operations {}) (keep #(some-> (shortage-operation %) ((juxt :source-operation-id identity)))) (vals operations)))


(defn- supply-removals
  "Board 45: units of the shortage's SKUs Ozon gave back (`disposed` false) or disposed of (true) out of supplies
  since its supply's day, 0 for any other operation. Ozon does not say which supply a unit came from, so the member
  decides what to write off."
  {:malli/schema [:=> [:cat Facts Operation :boolean] :int]}
  [facts {:keys [connection-id kind occurred-at lines]} disposed]
  (if-not (and (= "supply-shortage" kind) occurred-at)
    0
    (let [day  #(subs % 0 10)
          skus (fn [line] (into #{} (keep #(when (= "sku" (:type %)) (:value %))) (:identifiers line)))
          own  (into #{} (mapcat skus) (json lines))]
      (reduce + 0 (for [op    (vals (:operations facts))
                        :when (and (supply-removal? op) (= disposed (boolean (:disposed op))) (= connection-id (:connection-id op)) (= "completed" (status op))
                                   (:occurred-at op) (not (neg? (compare (day (:occurred-at op)) (day occurred-at)))))
                        line  (json (:lines op))
                        :when (some own (skus line))]
                    (or (whole-quantity (:quantity line)) 0))))))


(defn supply-origin
  "The source warehouse of the connection's latest accepted supply transfer (`acceptances` source acceptance rows by
  source operation id, `records` accepted record revisions), or nil."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe [:sequential :map]] :string] [:maybe :string]]}
  [acceptances records connection-id]
  (let [ids (into #{} (keep (fn [[id row]] (when (and (str/starts-with? id (str connection-id ":supply:")) (not (str/ends-with? id shortage-suffix)))
                                             (:record-id row))))
                  acceptances)]
    (:from-warehouse-id (last (sort-by (comp str :occurred-at) (filter #(and (ids (:record-id %)) (:from-warehouse-id %)) records))))))


(defn proposal
  "Board `Propose Imported Operation` § entry: the pending entry the operation becomes with the facts still
  missing and its findings, or nil when it has no inventory effect or happened before the connection's records
  begin. A line Tover cannot resolve keeps the Ozon
  listing as a new item, and a warehouse it cannot resolve keeps the Ozon warehouse's name."
  {:malli/schema [:=> [:cat Facts Operation] [:maybe Proposal]]}
  [facts stated]
  (when-let [[kind {:keys [source-operation-id connection-id occurred-at from-warehouse to-warehouse] :as operation}]
             (when-not (or (before-start? facts stated) (virtual? facts stated))
               (let [operation (effective facts stated)] (some-> (entry-kind operation) (vector operation))))]
    (when-let [operation (if (= "supply" (:kind operation))
                           (let [moved (remove uncounted? (json (:lines operation)))]
                             (when (seq moved) (assoc operation :lines (observations/write-json (vec moved)))))
                           operation)]
      (let [lines            (resolve-lines facts operation)
            transfer?        (= "transfer" kind)
            supplied?        (#{"supply" "supply-shortage"} (:kind operation))
            stated           (warehouse facts from-warehouse)
            [source prefill] (when (and supplied? (nil? stated))
                               ;; Board 45, 2026-12-22: the seller's only warehouse comes first. Ozon's drop-off point
                               ;; is its own hub, not where the goods were.
                               (cond (seller-warehouse facts connection-id) ["seller" (seller-warehouse facts connection-id)]
                                     (:supply-origin facts) ["last-supply" (:supply-origin facts)]
                                     (:default-warehouse-id facts) ["default" (:default-warehouse-id facts)]))
            origin           (or stated (when prefill {:warehouse-id prefill}))
            shortage?        (= "supply-shortage" (:kind operation))
            defaulted        (some #(when (:prefilled %) (:warehouse-id %)) lines)
            prefilled        (cond (and prefill transfer?) {"from-warehouse" {:origin source :warehouse-id prefill}}
                                   (and prefill shortage?) {"warehouse" {:origin source :warehouse-id prefill}}
                                   defaulted {"warehouse" {:origin "default" :warehouse-id defaulted}})
            lines            (cond->> lines shortage? (map #(merge % origin)))
            returned         (supply-removals facts operation false)
            disposed         (supply-removals facts operation true)
            ;; Board 45, 2026-12-22: a removal goes from its Ozon warehouse to the seller's, prefilled as for returns.
            removed?         (and transfer? (= "removal" (:kind operation)))
            seller           (when removed? (seller-warehouse facts connection-id))
            receiver         (when removed? (or seller (:default-warehouse-id facts)))
            prefilled        (cond-> prefilled (and removed? receiver (not seller))
                                     (assoc "to-warehouse" {:origin "default" :warehouse-id receiver}))
            from             (when transfer? (if removed? (warehouse facts (removal-place facts operation)) origin))
            to               (when transfer? (cond removed? (when receiver {:warehouse-id receiver})
                                                   :else (warehouse facts (if supplied? (supply-place facts to-warehouse) to-warehouse))))]
        (cond-> {:entry    (cond-> {:kind  kind
                                    :lines (mapv #(-> (select-keys % line-keys)
                                                      (assoc :line-id (str source-operation-id "/" (:line-key %))))
                                                 lines)}
                             occurred-at (assoc :occurred-at occurred-at)
                             (:warehouse-id from) (assoc :from-warehouse-id (:warehouse-id from))
                             (:warehouse-name from) (assoc :from-warehouse-name (:warehouse-name from))
                             (:warehouse-id to) (assoc :to-warehouse-id (:warehouse-id to))
                             (:warehouse-name to) (assoc :to-warehouse-name (:warehouse-name to))
                             (= "write-off" kind) (assoc :reason (if shortage? shortage-reason disposed-reason)))
                 :missing  (cond-> (missing-facts operation lines)
                             removed? (-> (->> (remove #{"warehouse"})) vec)
                             (or (and supplied? (nil? origin)) (and transfer? to-warehouse (nil? to))
                                 (and removed? (not (and from to))))
                             (-> (concat ["warehouse"]) distinct vec))
                 :findings (vec (distinct (concat (when (and (= "customer-return" kind) (:compensated operation)) [compensated-finding])
                                                  (when (pos? returned) [(str supply-returns-finding ": " returned)])
                                                  (when (pos? disposed) [(str supply-disposals-finding ": " disposed)])
                                                  (when (and (= "removal" (:kind operation)) (:stock-type operation))
                                                    [(str stock-type-finding ": " (:stock-type operation))])
                                                  (mapcat :findings lines))))}
          prefilled (assoc :prefilled prefilled))))))
