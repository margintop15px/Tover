(ns tover.marketplace.warehouses.model
  "Board chapter 43 · Marketplace warehouse mappings. Acceptance on the Operations page saves them
  (`tover.marketplace.provenance`); there is no matching page.

  An external warehouse is an `External Warehouse Observed` row of one connection; its id carries its type, so
  the type never changes. A mapping links it to one Tover warehouse. States: `confirmed` and `removed` (changed
  to no warehouse). A Tover warehouse mapped from an FBO warehouse is mapped from no other external warehouse of
  any connection; seller warehouses (`fbs`, `rfbs`, `supply-origin`) may share one.

  Store: every model lives in `:catalogue`; instants are ISO text. The board's `confirmed by/at` are
  `changed-by`/`changed-at` in both events. `External Warehouse Mapped` writes with `:set`: a removed mapping is
  mapped again in place. Each event also creates a revision `<external-warehouse-id>#<mapping-revision>`."
  (:require
    [bel.core :refer [defcommand defevent defmodel defreadmodel]]
    [bel.runtime :as runtime]
    [tover.catalogues.records :as records]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]))


;; Data model (element details on the board)


(def Ref connections/Ref)
(def At connections/At)


(def ExternalWarehouseId
  [:string {:min 1 :max 600}])


(def WarehouseId
  records/Id)


(def Revision
  [:int {:min 1}])


(def MappingState
  "`virtual` (board 17, 2026-12-22): a seller warehouse Ozon lists where no unit is, such as one for self-buyouts."
  [:enum "confirmed" "removed" "virtual"])


(def WarehouseMapping
  [:map
   [:external-warehouse-id ExternalWarehouseId]
   [:connection-id Ref]
   [:warehouse-type observations/WarehouseType]
   [:warehouse-id {:optional true} WarehouseId]
   [:mapping-revision Revision]
   [:state MappingState]
   [:changed-by Ref]
   [:changed-at At]])


(def WarehouseMappingRevision
  "One mapping revision as its event left it; never updated."
  (into WarehouseMapping
        [[:mapping-revision-id [:string {:min 1 :max 700}]]
         [:change [:enum "mapped" "changed"]]
         [:previous-warehouse-id {:optional true} WarehouseId]]))


(defn revision-id
  {:malli/schema [:=> [:cat :string :int] :string]}
  [external-warehouse-id mapping-revision]
  (str external-warehouse-id "#" mapping-revision))


(def ^:private Common
  [[:external-warehouse-id ExternalWarehouseId] [:mapping-revision-id :string] [:connection-id Ref]
   [:warehouse-type observations/WarehouseType] [:mapping-revision Revision] [:changed-by Ref] [:changed-at At]
   [:previous-warehouse-id {:optional true} WarehouseId]])


(def ExternalWarehouseMapped
  (into [:map] (concat Common [[:change [:= "mapped"]] [:warehouse-id WarehouseId] [:state [:= "confirmed"]]])))


(def WarehouseMappingChanged
  "A blank new warehouse means unmatched: state `removed`."
  (into [:map] (concat Common [[:change [:= "changed"]] [:warehouse-id {:optional true} WarehouseId]
                               [:state MappingState]])))


(defevent external-warehouse-mapped {:schema ExternalWarehouseMapped})
(defevent warehouse-mapping-changed {:schema WarehouseMappingChanged})


(def ^:private mapping-fields
  [:connection-id :warehouse-type :warehouse-id :mapping-revision :state :changed-by :changed-at])


(defmodel warehouse-mappings
  {:id     :external-warehouse-id :store :catalogue :schema WarehouseMapping :policy ::records/workspace-member
   :events {::external-warehouse-mapped {:set mapping-fields}
            ::warehouse-mapping-changed {:set [:connection-id :warehouse-type :warehouse-id :mapping-revision :state :changed-by :changed-at]}}})


(defmodel warehouse-mapping-revisions
  {:id     :mapping-revision-id :store :catalogue :schema WarehouseMappingRevision :policy ::records/workspace-member
   :events (into {} (for [event [::external-warehouse-mapped ::warehouse-mapping-changed]]
                      [event {:create (into [:external-warehouse-id :change :previous-warehouse-id] mapping-fields)}]))})


;; Facts


(defn- by-id
  {:malli/schema [:=> [:cat [:sequential :map] :keyword] :map]}
  [rows k]
  (into {} (map (juxt k identity)) rows))


(defmethod runtime/coeffect ::mappings
  [_ context {:keys [connection-id]}]
  ;; Every connection's by default: an FBO warehouse's Tover warehouse is checked across connections.
  (by-id (cond->> (records/all-records context ::warehouse-mappings :external-warehouse-id)
           connection-id (filter #(= connection-id (:connection-id %))))
         :external-warehouse-id))


(defmethod runtime/coeffect ::external-warehouses
  [_ context {:keys [connection-id]}]
  ;; ponytail: scans the workspace's external warehouses; Ozon accounts have tens, not thousands.
  (if connection-id
    (filterv #(= connection-id (:connection-id %))
             (records/all-records context ::sync/external-warehouses :external-warehouse-id))
    []))


(defn linked-externals
  "The external warehouses of every connection that `mappings` links to a Tover warehouse, by external id: what tells
  whether a warehouse already in use is the same Ozon cluster (`provenance/sharing?`)."
  {:malli/schema [:=> [:cat :map [:map-of :string :map]] [:map-of :string :map]]}
  [context mappings]
  (records/rows-by-id context ::sync/external-warehouses (into [] (keep (fn [[id m]] (when (= "confirmed" (:state m)) id))) mappings)))


(defmethod runtime/coeffect ::linked-externals
  [_ context _]
  (linked-externals context (runtime/coeffect ::mappings context {})))



;; Board 45 · Link a warehouse to its cluster (the cluster migration)


(def LinkWarehouseToCluster
  [:map [:connection-id Ref] [:external-warehouse-id ExternalWarehouseId] [:warehouse-id WarehouseId]])


(defcommand link-warehouse-to-cluster
  ;; The cluster migration links the warehouse it keeps to the cluster; a member accepting an operation of the
  ;; cluster links a new one (`tover.marketplace.provenance`).
  {:input  LinkWarehouseToCluster
   :policy ::records/workspace-member
   :cofx   [[:mappings ::mappings (constantly {})]
            [:externals ::external-warehouses (fn [_ input] (select-keys input [:connection-id]))]
            [:linked ::linked-externals (constantly {})]]
   :emits  #{::external-warehouse-mapped}}
  [{:keys [actor now scope mappings externals linked]} {:keys [connection-id external-warehouse-id warehouse-id]}]
  (let [by-id   (into (or linked {}) (map (juxt :external-warehouse-id identity)) externals)
        cluster (get by-id external-warehouse-id)
        mapping (get mappings external-warehouse-id)]
    (when-not (= "ozon-cluster" (:warehouse-type cluster))
      (records/fail! :not-found "This Ozon cluster is not known." {:external-warehouse-id external-warehouse-id}))
    (when (= "confirmed" (:state mapping))
      (records/fail! :validation "The cluster is already linked." {:warehouse-id (:warehouse-id mapping)}))
    (when (some #(and (= "confirmed" (:state %)) (= warehouse-id (:warehouse-id %)) (provenance/exclusive? (:warehouse-type %))
                      (not (provenance/sharing? cluster (get by-id (:external-warehouse-id %) %))))
                (vals mappings))
      (records/fail! :validation "Already used for another Ozon warehouse." {:warehouse-id warehouse-id}))
    (let [revision (inc (:mapping-revision mapping 0))]
      {:events [{:type ::external-warehouse-mapped
                 :data {:external-warehouse-id external-warehouse-id :mapping-revision-id (revision-id external-warehouse-id revision)
                        :connection-id         connection-id         :warehouse-type      "ozon-cluster" :mapping-revision revision
                        :change                "mapped"              :warehouse-id        warehouse-id :state              "confirmed"
                        :changed-by            (str actor)           :changed-at          (str now)}}]
       :fx     [[::records/inventory-changed (select-keys scope [:workspace-id])]]})))



;; Board 17 · Accept reviewed imported changes § Virtual warehouses (2026-12-22)


(def MarkWarehouseVirtual
  [:map [:connection-id Ref] [:external-warehouse-id ExternalWarehouseId] [:virtual :boolean]])


(defcommand mark-warehouse-virtual
  ;; A member marks an Ozon seller warehouse as one where no unit is; unmarking leaves it unmatched.
  {:input  MarkWarehouseVirtual
   :policy ::records/workspace-member
   :cofx   [[:mappings ::mappings (fn [_ input] (select-keys input [:connection-id]))]
            [:externals ::external-warehouses (fn [_ input] (select-keys input [:connection-id]))]]
   :emits  #{::warehouse-mapping-changed}}
  [{:keys [actor now scope mappings externals]} {:keys [connection-id external-warehouse-id virtual]}]
  (let [external (some #(when (= external-warehouse-id (:external-warehouse-id %)) %) externals)
        mapping  (get mappings external-warehouse-id)
        state    (if virtual "virtual" "removed")]
    (when-not (#{"fbs" "rfbs"} (:warehouse-type external))
      (records/fail! :not-found "Only an Ozon seller warehouse can be virtual." {:external-warehouse-id external-warehouse-id}))
    (if (= state (:state mapping (when-not virtual "removed")))
      {}
      (let [revision (inc (:mapping-revision mapping 0))]
        {:events [{:type ::warehouse-mapping-changed
                   :data (cond-> {:external-warehouse-id external-warehouse-id :mapping-revision-id (revision-id external-warehouse-id revision)
                                  :connection-id         connection-id         :warehouse-type      (:warehouse-type external)
                                  :mapping-revision      revision              :change              "changed" :state state
                                  :changed-by            (str actor)           :changed-at          (str now)}
                           (:warehouse-id mapping) (assoc :previous-warehouse-id (:warehouse-id mapping)))}]
         :fx     [[::records/inventory-changed (select-keys scope [:workspace-id])]]}))))



(def SellerWarehouse
  [:map [:external-warehouse-id ExternalWarehouseId] [:warehouse-type [:enum "fbs" "rfbs"]] [:name :string] [:virtual :boolean]])


(defreadmodel seller-warehouses
  {:input  [:map [:connection-id Ref]]
   :output [:vector SellerWarehouse]
   :policy ::records/workspace-member
   :cofx   [[:mappings ::mappings (fn [_ input] (select-keys input [:connection-id]))]
            [:externals ::external-warehouses (fn [_ input] (select-keys input [:connection-id]))]]}
  [{:keys [mappings externals]} _]
  (->> externals
       (filter #(#{"fbs" "rfbs"} (:warehouse-type %)))
       (mapv (fn [{:keys [external-warehouse-id warehouse-type name source-id]}]
               {:external-warehouse-id external-warehouse-id :warehouse-type warehouse-type
                :name                  (or (some-> name str not-empty) (str source-id))
                :virtual               (= "virtual" (get-in mappings [external-warehouse-id :state]))}))
       (sort-by (juxt :name :external-warehouse-id))
       vec))
