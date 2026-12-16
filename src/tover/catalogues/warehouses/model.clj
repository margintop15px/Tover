(ns tover.catalogues.warehouses.model
  "Board chapter 09 · Manage warehouses. The warehouse id is the stable inventory location key; the legacy
  stock page still resolves legacy warehouses until inventory runs on these records."
  (:require
    [bel.core :refer [defcommand defevent defmodel defreadmodel]]
    [bel.runtime :as runtime]
    [tover.catalogues.records :as records :refer [Id Status Text]]
    [tover.inventory.valuation :as valuation]))


(def Purpose
  [:enum "storage" "sales" "production"])


(def Warehouse
  [:map
   [:warehouse-id Id] [:name :string] [:description {:optional true} :string] [:purpose {:optional true} Purpose]
   ;; Board 09 · Mark the default warehouse: at most one active warehouse per workspace; absent is false.
   [:default {:optional true} :boolean]
   [:status Status] [:revision [:int {:min 1}]]])


(def ^:private fields
  [:name :description :purpose :status :revision])


(def Transition
  [:map [:warehouse-id Id] [:status Status] [:revision [:int {:min 1}]] [:default {:optional true} :boolean]])


(def DefaultMark
  [:map [:warehouse-id Id] [:default :boolean] [:revision [:int {:min 1}]]])


(defevent warehouse-registered {:schema Warehouse})
(defevent warehouse-updated {:schema Warehouse})
(defevent warehouse-archived {:schema Transition})
(defevent warehouse-restored {:schema Transition})
(defevent default-warehouse-marked {:schema DefaultMark})


(defmodel warehouses
  {:id     :warehouse-id
   :store  :catalogue
   :schema Warehouse
   :policy ::records/workspace-member
   :events {::warehouse-registered     {:create fields}
            ::warehouse-updated        {:set fields}
            ::warehouse-archived       {:set [:status :revision :default]}
            ::default-warehouse-marked {:set [:default :revision]}
            ::warehouse-restored       {:set [:status :revision]}}})


(def spec
  {:id-key   :warehouse-id
   :fields   [:description :purpose]
   :events   {:registered ::warehouse-registered :updated  ::warehouse-updated
              :archived   ::warehouse-archived   :restored ::warehouse-restored}
   :messages {:invalid-name     "Enter a warehouse name of 1 to 500 characters."
              :name-taken       "Another warehouse already uses this name."
              :not-found        "Choose an existing warehouse in this workspace."
              :stale            "This warehouse changed. Review it again."
              :already-archived "This warehouse is already archived."
              :not-archived     "This warehouse is not archived."}})


(defmethod runtime/coeffect ::all
  [_ context _]
  (records/all-records context ::warehouses :warehouse-id))


(defmethod runtime/coeffect ::usage
  [_ context {:keys [warehouse-id]}]
  ;; `{:stock? bool :pending-entry id}`: any non-zero accepted balance here, and a shared pending entry naming it.
  (let [{:keys [records lines]} (runtime/coeffect :tover.inventory.acceptance.model/history context {})
        balances                (:balances (valuation/replay records lines))
        pending                 (runtime/coeffect :tover.inventory.entries.model/pending context {})]
    {:stock?        (boolean (some (fn [[[_ w] b]] (and (= w warehouse-id) (not (zero? (:quantity b))))) balances))
     ;; A transfer names its warehouses on the entry, every other kind on its lines.
     :pending-entry (some (fn [{:keys [entry-id from-warehouse-id to-warehouse-id lines]}]
                            (when (some #{warehouse-id} (into [from-warehouse-id to-warehouse-id] (map :warehouse-id) lines)) entry-id))
                          pending)}))


(def ^:private all
  [:records ::all (constantly {})])


(defn- by-id
  {:malli/schema [:=> [:cat :map :map] :map]}
  [_ input]
  (select-keys input [:warehouse-id]))


(def RegisterWarehouse
  [:map [:warehouse-id Id] [:name [:string {:max 1000}]] [:description {:optional true} Text] [:purpose {:optional true} [:maybe Purpose]]])


(defcommand register-warehouse
  {:input RegisterWarehouse :policy ::records/workspace-member :cofx [all] :emits #{::warehouse-registered}}
  [facts input]
  (records/register spec facts input))


(def UpdateWarehouse
  "An absent key keeps the field; a present nil clears it."
  [:map [:warehouse-id Id] [:revision [:int {:min 1}]] [:name {:optional true} [:string {:max 1000}]]
   [:description {:optional true} Text] [:purpose {:optional true} [:maybe Purpose]]])


(defcommand update-warehouse
  {:input UpdateWarehouse :policy ::records/workspace-member :cofx [[:record ::warehouses by-id] all] :emits #{::warehouse-updated}}
  [facts input]
  (records/update-record spec facts input))


(def Reviewed
  [:map [:warehouse-id Id] [:revision [:int {:min 1}]]])


(defcommand archive-warehouse
  {:input Reviewed :policy ::records/workspace-member
   :cofx  [[:record ::warehouses by-id] [:usage ::usage by-id]]
   :emits #{::warehouse-archived}}
  [{:keys [usage] :as facts} input]
  (when (:stock? usage)
    (records/fail! :warehouse-has-stock "Move or write off this warehouse's stock first." {}))
  (when-let [entry (:pending-entry usage)]
    (records/fail! :pending-reference "A shared pending inventory entry names this warehouse." {:entry entry}))
  ;; Archiving the default clears the mark; restoring does not bring it back.
  (update-in (records/archive spec facts input) [:events 0 :data] assoc :default false))


(defcommand restore-warehouse
  {:input Reviewed :policy ::records/workspace-member :cofx [[:record ::warehouses by-id]] :emits #{::warehouse-restored}}
  [facts input]
  (records/restore spec facts input))


(defn default-warehouse-id
  "The active warehouse marked default among `warehouses`, else nil."
  {:malli/schema [:=> [:cat [:sequential :map]] [:maybe :string]]}
  [warehouses]
  (some #(when (and (:default %) (= "active" (:status %))) (:warehouse-id %)) warehouses))


(def MarkDefaultWarehouse
  "`default` false clears the mark of the reviewed warehouse."
  [:map [:warehouse-id Id] [:revision [:int {:min 1}]] [:default :boolean]])


(defcommand mark-default-warehouse
  {:input MarkDefaultWarehouse          :policy ::records/workspace-member :cofx [[:record ::warehouses by-id] all]
   :emits #{::default-warehouse-marked}}
  [{:keys [record records scope]} {:keys [warehouse-id revision default]}]
  (let [record (records/current! spec record revision)]
    (when (and default (not= "active" (:status record)))
      (records/fail! :warehouse-unavailable "Choose an active warehouse." {}))
    (let [mark     (fn [w flag] {:type ::default-warehouse-marked :data {:warehouse-id (:warehouse-id w) :default flag :revision (inc (:revision w))}})
          previous (when default (filter #(and (:default %) (not= warehouse-id (:warehouse-id %))) records))]
      (if (= (boolean default) (boolean (:default record)))
        {}
        {:events (conj (mapv #(mark % false) previous) (mark record default)) :fx (records/publish scope)}))))


(defreadmodel warehouse-catalogue
  {:input  [:map [:archived? {:optional true} :boolean] [:id {:optional true} :string]]
   :output [:map [:records [:vector :map]] [:choices [:vector :map]]]
   :policy ::records/workspace-member
   :cofx   [all]}
  [{rows :records} input]
  {:records (records/catalogue spec rows {} input)
   :choices (records/choices rows :warehouse-id)})
