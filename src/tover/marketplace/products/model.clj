(ns tover.marketplace.products.model
  "Board chapter 42 · Marketplace product mappings and the listing facts the Operations preview reads.
  Acceptance on the Operations page saves the mappings (`tover.marketplace.provenance`); there is no matching
  page. Deferrals and the suspend and reconfirm events stay so recorded history still replays.

  A listing is an `External Product Observed` row of one connection. A mapping links it to one stock item;
  several listings may map to the same item. States: `confirmed`, `suspended` (recorded by the retired Mapping
  Guard), `removed` (changed to no item).

  Store: every model lives in `:catalogue`. The RDF adapter stores scalars only, so the identity basis and
  suspension reasons are JSON text and instants ISO text. Bel maps event fields by name, so the board's
  `confirmed by/at`, `changed by/at`, `reconfirmed by/at` and `suspended at` are `changed-by`/`changed-at` in
  every event. `External Product Mapped` writes with `:set`: a removed mapping is mapped again in place. Each
  of the four mapping events also creates a revision `<external-product-id>#<mapping-revision>`."
  (:require
    [bel.core :refer [defevent defmodel defreadmodel]]
    [bel.runtime :as runtime]
    [tover.catalogues.records :as records]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.workspaces.currency.model :as currency]))


;; Data model (element details on the board)


(def Ref connections/Ref)
(def At connections/At)


(def ListingId
  [:string {:min 1 :max 600}])


(def Json
  [:string {:max 200000}])


(def Revision
  [:int {:min 1}])


(def MappingState
  [:enum "confirmed" "suspended" "removed"])


(def ProductMapping
  [:map
   [:external-product-id ListingId]
   [:connection-id Ref]
   [:stock-item-id {:optional true} Ref]
   [:listing-revision Revision]
   [:item-revision {:optional true} Revision]
   [:identity-basis {:optional true} Json]
   [:mapping-revision Revision]
   [:state MappingState]
   [:reasons {:optional true} Json]
   [:changed-by Ref]
   [:changed-at At]])


(def Change
  [:enum "mapped" "changed" "suspended" "reconfirmed"])


(def ProductMappingRevision
  "One mapping revision as its event left it; never updated."
  (into ProductMapping
        [[:mapping-revision-id [:string {:min 1 :max 700}]]
         [:change Change]
         [:previous-stock-item-id {:optional true} Ref]]))


(def ProductDeferral
  [:map [:external-product-id ListingId] [:reason {:optional true} [:string {:max 1000}]] [:deferred-by Ref] [:deferred-at At]])


(defn revision-id
  {:malli/schema [:=> [:cat :string :int] :string]}
  [external-product-id mapping-revision]
  (str external-product-id "#" mapping-revision))


(def ^:private Common
  [[:external-product-id ListingId] [:mapping-revision-id :string] [:connection-id Ref]
   [:mapping-revision Revision] [:changed-by Ref] [:changed-at At]])


(def ^:private Unsuspended
  "Absent fields the mapping and revision models list: written as cleared."
  [[:previous-stock-item-id {:optional true} Ref] [:reasons {:optional true} Json]])


(def ExternalProductMapped
  (into [:map] (concat Common Unsuspended [[:change [:= "mapped"]] [:stock-item-id Ref] [:listing-revision Revision]
                                           [:item-revision Revision] [:identity-basis Json] [:state [:= "confirmed"]]])))


(def ProductMappingChanged
  "A blank new item means unmatched: state `removed`, no item, revision or basis."
  (into [:map] (concat Common Unsuspended [[:change [:= "changed"]]
                                           [:stock-item-id {:optional true} Ref] [:listing-revision Revision]
                                           [:item-revision {:optional true} Revision] [:identity-basis {:optional true} Json]
                                           [:state [:enum "confirmed" "removed"]]])))


(def ProductMappingSuspended
  (into [:map] (concat Common [[:previous-stock-item-id {:optional true} Ref] [:change [:= "suspended"]] [:stock-item-id Ref] [:listing-revision Revision]
                               [:item-revision Revision] [:identity-basis Json]
                               [:reasons Json] [:state [:= "suspended"]]])))


(def ProductMappingReconfirmed
  (into [:map] (concat Common Unsuspended [[:change [:= "reconfirmed"]] [:stock-item-id Ref] [:listing-revision Revision]
                                           [:item-revision Revision] [:identity-basis Json] [:state [:= "confirmed"]]])))


(def ProductMatchDeferred
  ProductDeferral)


(defevent external-product-mapped {:schema ExternalProductMapped})
(defevent product-match-deferred {:schema ProductMatchDeferred})
(defevent product-mapping-changed {:schema ProductMappingChanged})
(defevent product-mapping-suspended {:schema ProductMappingSuspended})
(defevent product-mapping-reconfirmed {:schema ProductMappingReconfirmed})


(def ^:private mapping-fields
  [:connection-id :stock-item-id :listing-revision :item-revision :identity-basis :mapping-revision :state :reasons
   :changed-by :changed-at])


(defmodel product-mappings
  {:id     :external-product-id :store :catalogue :schema ProductMapping :policy ::records/workspace-member
   ;; `:set` replaces every listed field: a change or reconfirmation clears the reasons.
   :events {::external-product-mapped     {:set mapping-fields}
            ::product-mapping-changed     {:set (vec (remove #{:connection-id} mapping-fields))}
            ::product-mapping-suspended   {:set [:mapping-revision :state :reasons :changed-by :changed-at]}
            ::product-mapping-reconfirmed {:set (vec (remove #{:connection-id} mapping-fields))}}})


(def ^:private revision-fields
  (into [:external-product-id :change :previous-stock-item-id] mapping-fields))


(defmodel product-mapping-revisions
  {:id     :mapping-revision-id :store :catalogue :schema ProductMappingRevision :policy ::records/workspace-member
   :events (into {} (for [event [::external-product-mapped ::product-mapping-changed ::product-mapping-suspended
                                 ::product-mapping-reconfirmed]]
                      [event {:create revision-fields}]))})


(defmodel product-deferrals
  {:id     :external-product-id :store :catalogue :schema ProductDeferral :policy ::records/workspace-member
   :events {::product-match-deferred  {:set [:reason :deferred-by :deferred-at]}
            ::external-product-mapped {:delete true}
            ::product-mapping-changed {:delete true}}})


;; Facts


(defn- listing-row
  "A listing with its identifiers and attributes parsed."
  {:malli/schema [:=> [:cat :map] :map]}
  [row]
  (assoc row
         :identifiers (vec (observations/read-json (:identifiers row)))
         :attributes (vec (observations/read-json (:attributes row)))))


(defn- by-id
  {:malli/schema [:=> [:cat [:sequential :map] :keyword] :map]}
  [rows k]
  (into {} (map (juxt k identity)) rows))


(defmethod runtime/coeffect ::mappings
  [_ context {:keys [connection-id]}]
  (by-id (cond->> (records/all-records context ::product-mappings :external-product-id)
           connection-id (filter #(= connection-id (:connection-id %))))
         :external-product-id))


(defmethod runtime/coeffect ::listings
  [_ context {:keys [connection-id]}]
  ;; ponytail: scans the workspace's listings; a per-connection query when several large connections exist.
  (if connection-id
    (into [] (comp (filter #(= connection-id (:connection-id %))) (map listing-row))
          (records/all-records context ::sync/external-products :external-product-id))
    []))


(defmethod runtime/coeffect ::catalogue
  [_ context {:keys [connection-id]}]
  {:products    (records/all-records context :tover.catalogues.products.model/products :product-id)
   :stock-items (records/all-records context :tover.inventory.stock-items.model/stock-items :stock-item-id)
   :barcodes    (records/all-records context :tover.inventory.stock-items.model/stock-item-barcodes :barcode-id)
   :definitions (cond->> (records/all-records context ::sync/field-definitions :field-definition-id)
                  connection-id (filterv #(= connection-id (:connection-id %))))})


(defmethod runtime/coeffect ::listings-by-id
  [_ context {:keys [ids]}]
  (sync/load-rows context ::sync/external-products (vec ids)))


;; Pictures (preview feedback round 2)


(defn item-images
  "The main image URL of the listing each stock item is linked to (`mappings` by listing id, `listings` by listing id);
  the first linked listing with a picture wins."
  {:malli/schema [:=> [:cat [:maybe [:map-of :string :map]] [:maybe [:map-of :string :map]]] [:map-of :string :string]]}
  [mappings listings]
  (reduce (fn [images {:keys [external-product-id stock-item-id]}]
            (let [url (some-> (get-in listings [external-product-id :image]) str not-empty)]
              (cond-> images (and stock-item-id url (not (contains? images stock-item-id))) (assoc stock-item-id url))))
          {}
          (sort-by :external-product-id (vals mappings))))


(defmethod runtime/coeffect ::item-images
  [_ context _]
  ;; Review fix: one scan of the mappings and, only when there are any, one of the listings (not a load per listing).
  ;; ponytail: still the whole workspace per table read; a picture column on the mapping if this grows large.
  (let [mappings (runtime/coeffect ::mappings context {})]
    (if (empty? mappings)
      {}
      (item-images mappings (by-id (records/all-records context ::sync/external-products :external-product-id) :external-product-id)))))


(defreadmodel stock-item-images
  ;; Round 2: the Ozon picture of each linked stock item, for the «Товар» cells of Stock and Operations.
  {:input  [:map]
   :output [:map [:images [:map-of :string :string]]]
   :policy ::records/workspace-member
   :cofx   [[:images ::item-images (fn [_ _] {})]]}
  [{:keys [images]} _]
  {:images images})


;; Costs (board chapter 14 § Kind Opening)


(defn item-costs
  "The cost the seller entered at Ozon for each of `item-ids`: above 0, in `currency`, on a listing with a confirmed
  mapping; of several such listings the one with the least id."
  {:malli/schema [:=> [:cat [:maybe [:map-of :string :map]] [:maybe [:map-of :string :map]] :string [:sequential :string]] [:map-of :string :string]]}
  [mappings listings currency item-ids]
  (let [wanted (set item-ids)]
    (reduce (fn [costs {:keys [external-product-id stock-item-id state]}]
              (let [{:keys [cost cost-currency]} (get listings external-product-id)]
                (cond-> costs
                  (and (= "confirmed" state) (wanted stock-item-id) (not (contains? costs stock-item-id))
                       (= currency cost-currency) (some-> cost parse-double pos?))
                  (assoc stock-item-id cost))))
            {}
            (sort-by :external-product-id (vals mappings)))))


(defmethod runtime/coeffect ::seller-costs
  ;; By stock item, and by listing for those of `listing-ids`: an opening may name a listing no item is linked to.
  [_ context {:keys [stock-item-ids listing-ids]}]
  (let [mappings (when (seq stock-item-ids) (runtime/coeffect ::mappings context {}))
        wanted   (into {} (filter (comp (set stock-item-ids) :stock-item-id val)) mappings)
        itself   (into {} (map (fn [id] [id {:external-product-id id :stock-item-id id :state "confirmed"}])) listing-ids)]
    (if (and (empty? wanted) (empty? itself))
      {}
      (let [listings (sync/load-rows context ::sync/external-products (vec (into (set (keys wanted)) listing-ids)))
            currency (currency/current (first (records/all-records context ::currency/workspace-currencies :currency-key)))]
        (merge (item-costs itself listings currency (vec listing-ids)) (item-costs wanted listings currency (vec stock-item-ids)))))))
