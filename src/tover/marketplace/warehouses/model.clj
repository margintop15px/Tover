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
    [bel.core :refer [defevent defmodel]]
    [bel.runtime :as runtime]
    [tover.catalogues.records :as records]
    [tover.marketplace.connections.model :as connections]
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
  [:enum "confirmed" "removed"])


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
                               [:state [:enum "confirmed" "removed"]]])))


(defevent external-warehouse-mapped {:schema ExternalWarehouseMapped})
(defevent warehouse-mapping-changed {:schema WarehouseMappingChanged})


(def ^:private mapping-fields
  [:connection-id :warehouse-type :warehouse-id :mapping-revision :state :changed-by :changed-at])


(defmodel warehouse-mappings
  {:id     :external-warehouse-id :store :catalogue :schema WarehouseMapping :policy ::records/workspace-member
   :events {::external-warehouse-mapped {:set mapping-fields}
            ::warehouse-mapping-changed {:set [:warehouse-id :mapping-revision :state :changed-by :changed-at]}}})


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


(defn fbo?
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [warehouse-type]
  (= "fbo" warehouse-type))
