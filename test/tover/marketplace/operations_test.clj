(ns tover.marketplace.operations-test
  "Board chapter 45 slices 1, 2, a and 6 · Notice a new source operation, Propose the imported operation, Set an
  operation aside and Accept reviewed imported changes: intake through a store, from a downloaded operation to a
  pending shared entry the connector saved, its replacement, conflict and withdrawal, the refusals of `Propose
  Imported Operation`, trash (set aside for good), and a member's acceptance."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [bel.store :as store]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.catalogues.categories.model]
    [tover.catalogues.products.model]
    [tover.catalogues.records :as records]
    [tover.catalogues.stores.model]
    [tover.catalogues.suppliers.model]
    [tover.catalogues.warehouses.model]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.actors :as actors]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.stock-items.model]
    [tover.inventory.valuation :as valuation]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.operations.steps :as steps]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.products.model :as products]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.marketplace.warehouses.model :as warehouses]
    [tover.support :as support]
    [tover.workspaces.currency.model]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model
                          'tover.inventory.stock-items.model 'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.marketplace.connections.model 'tover.marketplace.sync.model 'tover.marketplace.products.model
                          'tover.marketplace.products.guard 'tover.marketplace.warehouses.model 'tover.marketplace.provenance
                          'tover.marketplace.operations.model 'tover.workspaces.currency.model])
    (f))
  guard-test/unit-authority)


(def workspace (:workspace-id support/scope))
(def member #uuid "00000000-0000-0000-0000-0000000000b1")
(def c "00000000-0000-0000-0000-00000000c045")
(def connector (sync/connector-actor c))
(def at "2026-11-20T10:00:00Z")
(def seller (str c ":fbs:3"))
(def hub (str c ":fbo:7"))
(def hub-cluster (str c ":ozon-cluster:7"))


(defn- seed-all!
  "Applies the events in one transaction."
  {:malli/schema [:=> [:cat :map [:sequential [:tuple :qualified-keyword :map]]] :nil]}
  [ctx events]
  (store/with-store (assoc ctx :bel/definitions (bel/operations)) :catalogue :serializable
    (fn [tx] (doseq [[type data] events] (runtime/apply-event! tx {:type type :data data}))))
  nil)


(defn- seed!
  {:malli/schema [:=> [:cat :map :qualified-keyword :map] :nil]}
  [ctx type data]
  (seed-all! ctx [[type data]]))


(defn- listing-of
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [conn sku name]
  (let [id (str conn ":" sku)]
    {:external-product-id id :entity-id id :connection-id conn :source-id sku :revision 1
     :payload-hash        (apply str (repeat 64 "a")) :adapter-version "test" :observed-at at :last-observed-at at
     :source-revision-id  (str id "#1") :name name :archived false
     :identifiers         (observations/write-json [{:type "sku" :value sku :active true}])
     :facts               (observations/write-json {:base {:name name}})}))


(defn- listing
  {:malli/schema [:=> [:cat :string :string] :map]}
  [sku name]
  (listing-of c sku name))


(defn- lines
  {:malli/schema [:=> [:cat [:* :any]] :string]}
  [& sku-quantities]
  (observations/write-json (vec (map-indexed (fn [i [sku quantity]] {:line-key (str (inc i)) :identifiers [{:type "sku" :value sku}] :quantity quantity})
                                             (partition 2 sku-quantities)))))


(defn- operation-of
  "A delivered FBS posting of connection `conn`: 3 red mugs from its seller warehouse on the 10th, at `revision`."
  {:malli/schema [:=> [:cat :string :string :int [:* :any]] :map]}
  [conn source-id revision & {:as fields}]
  (let [id (str conn ":fbs-posting:" source-id)]
    (into {} (remove (comp nil? val))
          (merge {:source-operation-id id :entity-id id :connection-id conn :source-id source-id :revision revision
                  :payload-hash        (apply str (repeat 64 (str revision))) :adapter-version "test" :observed-at                    at   :last-observed-at at
                  :source-revision-id  (str id "#" revision)                  :facts           (observations/write-json {})
                  :kind                "fbs-posting" :status "delivered" :terminal true :occurred-at "2026-11-10T09:00:00Z"
                  :from-warehouse      (str conn ":fbs:3")                    :lines           (lines "100" "3")            :complete true}
                 fields))))


(defn- operation
  "A delivered FBS posting of 3 red mugs from the seller warehouse on the 10th, at `revision`."
  {:malli/schema [:=> [:cat :string :int [:* :any]] :map]}
  [source-id revision & {:as fields}]
  (apply operation-of c source-id revision (mapcat identity fields)))


(defn- warehouse-mapped
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [external type warehouse]
  {:external-warehouse-id external :mapping-revision-id (warehouses/revision-id external 1) :connection-id c :warehouse-type type
   :mapping-revision      1        :changed-by          (str member) :changed-at at :change "mapped" :warehouse-id warehouse :state "confirmed"})


(defn- external-warehouse
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [id type name]
  {:external-warehouse-id id :entity-id id :connection-id c :source-id (last (str/split id #":")) :revision 1
   :payload-hash          (apply str (repeat 64 "e")) :adapter-version "test" :observed-at    at   :last-observed-at at
   :source-revision-id    (str id "#1")               :name            name   :warehouse-type type :active           true :facts (observations/write-json {})})


(defn- opening
  "Accepted opening of 10 `item` in `warehouse` on the 1st."
  {:malli/schema [:=> [:cat :string :string] [:vector [:tuple :qualified-keyword :map]]]}
  [item warehouse]
  (let [record (str "opening-" item "-" warehouse)
        rid    (acceptance/record-revision-id record 1)
        day    (java.time.Instant/parse "2026-11-01T00:00:00Z")]
    [[::acceptance/inventory-changes-accepted {:acceptance-id (str "a-" rid) :actor member :recorded-at day :record-count 1}]
     [::acceptance/inventory-record-accepted {:record-revision-id rid       :record-id   record :revision 1 :acceptance-id (str "a-" rid)
                                              :kind               "opening" :occurred-at day    :sequence 0 :cancelled     false}]
     [::acceptance/inventory-record-line-accepted {:record-line-id (acceptance/record-line-id rid 0) :record-revision-id rid :position 0
                                                   :stock-item-id  item :warehouse-id warehouse :quantity-change 10 :unit-cost "350.00"}]]))


(defn map-listing!
  "Links listing `external-product-id` to `stock-item-id` as an acceptance saves it (`provenance/link-events`):
  `External Product Mapped`, or `Product Mapping Changed` when it has a mapping. There is no matching command."
  {:malli/schema [:=> [:cat :map :string :string] :nil]}
  [ctx external-product-id stock-item-id]
  (let [mapping  (get (runtime/coeffect ::products/mappings ctx {}) external-product-id)
        listing  (get (runtime/coeffect ::products/listings-by-id ctx {:ids [external-product-id]}) external-product-id)
        item     (some #(when (= stock-item-id (:stock-item-id %)) %)
                       (records/all-records ctx :tover.inventory.stock-items.model/stock-items :stock-item-id))
        defs     (filterv #(= (:connection-id listing) (:connection-id %))
                          (records/all-records ctx ::sync/field-definitions :field-definition-id))
        revision (inc (:mapping-revision mapping 0))
        mapped   (when (#{"confirmed" "suspended"} (:state mapping)) (:stock-item-id mapping))]
    (seed! ctx (if mapping ::products/product-mapping-changed ::products/external-product-mapped)
           (cond-> {:external-product-id external-product-id :mapping-revision-id (products/revision-id external-product-id revision)
                    :connection-id       (:connection-id listing) :change         (if mapping "changed" "mapped") :mapping-revision revision
                    :changed-by          (str member) :changed-at                 at :state "confirmed" :stock-item-id stock-item-id
                    :listing-revision    (:revision listing) :item-revision       (:revision item)
                    :identity-basis      (observations/write-json (candidates/identity-basis listing defs item))}
             mapped (assoc :previous-stock-item-id mapped)))))


(defn- map-warehouse!
  "Changes Ozon warehouse `external`'s link to `warehouse-id`, or removes it when nil (`Warehouse Mapping Changed`)."
  {:malli/schema [:=> [:cat :map :string [:maybe :string]] :nil]}
  [ctx external warehouse-id]
  (let [mapping  (get (runtime/coeffect ::warehouses/mappings ctx {}) external)
        revision (inc (:mapping-revision mapping))]
    (seed! ctx ::warehouses/warehouse-mapping-changed
           (cond-> {:external-warehouse-id external :mapping-revision-id (warehouses/revision-id external revision)
                    :connection-id         (:connection-id mapping)                :warehouse-type (:warehouse-type mapping) :change "changed"
                    :mapping-revision      revision :changed-by (str member) :changed-at at
                    :state                 (if warehouse-id "confirmed" "removed")}
             (= "confirmed" (:state mapping)) (assoc :previous-warehouse-id (:warehouse-id mapping))
             warehouse-id (assoc :warehouse-id warehouse-id)))))


(defn- execute!
  {:malli/schema [:=> [:cat :map :qualified-keyword :string :map] :any]}
  [ctx id command-id input]
  (runtime/execute! ctx id {:command-id command-id :input input}))


(defn- failure
  {:malli/schema [:=> [:cat fn?] [:maybe :keyword]]}
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))


(defn- records-of
  {:malli/schema [:=> [:cat :map :qualified-keyword :keyword] [:vector :map]]}
  [ctx model id-key]
  (records/all-records ctx model id-key))


(defn setup!
  "A connected workspace: listings 100 (red) and 200 (blue) confirmed, the seller warehouse confirmed as Home and
  the FBO hub as Ozon 7, each item with 10 in each warehouse from the 1st."
  {:malli/schema [:=> [:cat :any] :map]}
  [repo]
  (let [marketplace  {:dirty (atom {}) :swept (atom nil)}
        system       (support/bel-system {:repo repo :marketplace marketplace})
        ctx          (runtime/prepare-context {:bel/system  system :repo repo :workspace-id workspace :user-id member
                                               :memberships [{:workspace-id workspace :role :member}]})
        as-connector {:workspace-id workspace :bel/system system :bel/service ::operations/marketplace-operation-intake :user-id connector}
        source-id    #(str c ":fbs-posting:" %)
        entry-of     #(provenance/import-entry-id (source-id %))]
    (seed-all! ctx (concat
                     [[::connections/marketplace-account-connected
                       {:connection-id     c        :workspace-id     (str workspace) :provider         "ozon"     :provider-account-id "123"    :account-label "Shop"
                        :secret-ref        "secret" :account-currency "RUB"           :readable-domains "products" :sync-state          "active"
                        :credentials-state "valid"  :connected-by     (str member)    :connected-at     at}]
                      [:tover.catalogues.products.model/product-registered {:product-id "mug" :name "Mug" :status "active" :revision 1}]
                      [:tover.inventory.stock-items.model/stock-item-registered
                       {:stock-item-id "red" :product-id "mug" :variant-label "red" :unit "pcs" :condition "regular" :status "active" :revision 1}]
                      [:tover.inventory.stock-items.model/stock-item-registered
                       {:stock-item-id "blue" :product-id "mug" :variant-label "blue" :unit "pcs" :condition "regular" :status "active" :revision 1}]
                      [:tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id "home" :name "Home" :status "active" :revision 1}]
                      [:tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id "ozon-7" :name "Ozon 7" :status "active" :revision 1}]
                      [::sync/external-product-observed (listing "100" "Mug red")]
                      [::sync/external-product-observed (listing "200" "Mug blue")]
                      [::sync/external-warehouse-observed
                       {:external-warehouse-id seller :entity-id seller :connection-id c :source-id "3" :revision 1
                        :payload-hash          (apply str (repeat 64 "b"))  :adapter-version "test"     :observed-at    at    :last-observed-at at
                        :source-revision-id    (str seller "#1")            :name            "Seller 3" :warehouse-type "fbs" :active           true
                        :facts                 (observations/write-json {})}]
                      [::warehouses/external-warehouse-mapped (warehouse-mapped seller "fbs" "home")]
                      ;; Board 45: FBO stock lives in its cluster; the hub lies in cluster 7, which is Ozon 7.
                      [::sync/external-warehouse-observed (external-warehouse hub "fbo" "Hub 7")]
                      [::sync/external-warehouse-observed (external-warehouse hub-cluster "ozon-cluster" "Cluster 7")]
                      [::sync/external-warehouse-clustered {:external-warehouse-id hub :cluster-id hub-cluster}]
                      [::warehouses/external-warehouse-mapped (warehouse-mapped hub-cluster "ozon-cluster" "ozon-7")]]
                     (opening "red" "home") (opening "blue" "home") (opening "red" "ozon-7")))
    (map-listing! ctx (str c ":100") "red")
    (map-listing! ctx (str c ":200") "blue")
    {:ctx             ctx
     :system          system
     :marketplace     marketplace
     :as-connector    as-connector
     :source-id       source-id
     :entry-of        entry-of
     :observe!        (fn [op] (seed! ctx ::sync/source-operation-observed op))
     :intake!         (fn []
                     ;; As `runtime/run-processors!` runs this processor, with a full sweep each time.
                        (reset! (:swept marketplace) nil)
                        (let [found (runtime/coeffect ::operations/operations-to-propose {:bel/system system} {})]
                          (doseq [request (map operations/marketplace-operation-intake found)]
                            (runtime/execute! (merge (:scope request) {:bel/system system           :bel/service ::operations/marketplace-operation-intake
                                                                       :user-id    (:actor request)})
                                              (:id request)
                                              {:command-id (runtime/processor-command-id ::operations/marketplace-operation-intake request)
                                               :input      (:input request)}))
                          ;; How many operations changed something: a batch holds up to 100.
                          (reduce + (map #(count (get-in % [:input :operations] [%])) found))))
     :propose-batch!  (fn [command-id input]
                        (execute! as-connector ::operations/propose-imported-operations command-id (assoc input :connection-id c)))
     :accept-imports! (fn []
                        ;; A member checks every pending import entry and submits them together. The number accepted.
                        (let [found (sort-by :entry-id (filter (comp provenance/import-entry-id? :entry-id) (runtime/coeffect ::entries/pending ctx {})))
                              input {:selection (mapv #(select-keys % [:entry-id :revision]) found) :order (mapv :entry-id found)}]
                          (when (seq found)
                            (let [review (runtime/read-model ctx ::acceptance/inventory-review input)]
                              (execute! ctx ::acceptance/accept-reviewed-inventory-changes (str "accept-" (random-uuid))
                                        (merge input {:workspace-id workspace :acceptance-id (str "acc-" (random-uuid)) :fingerprint (:fingerprint review)}))))
                          (count found)))
     :propose!        (fn [command-id input]
                        (execute! as-connector ::operations/propose-imported-operation command-id input))
     :entry           (fn [id] (some #(when (= id (:entry-id %)) %) (records-of ctx ::entries/entries :entry-id)))
     :pending         (fn [id] (some #(when (= id (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {})))
     :import          (fn [id] (some #(when (= id (:source-operation-id %)) %) (records-of ctx ::provenance/imports :source-operation-id)))
     :balance         (fn [item warehouse]
                        (let [{:keys [records lines]} (runtime/coeffect ::acceptance/history ctx {})]
                          (get-in (valuation/replay records lines) [:balances [item warehouse] :quantity] 0)))
     :finished        (fn [& ids] (let [facts (operations/load-facts ctx c)
                                        found (mapv #(steps/finished facts (get-in facts [:operations %])) ids)]
                                    (if (next ids) found (first found))))}))


(defn connect-store!
  "Connects a second Ozon account `conn` to the workspace of `setup!`: its listing 100 is also red, and its Ozon
  warehouse 7 lies in cluster 7, observed and linked to nothing."
  {:malli/schema [:=> [:cat :map :string] :nil]}
  [ctx conn]
  (let [external (fn [id type name] (assoc (external-warehouse (str conn ":" id) type name) :connection-id conn))]
    (seed-all! ctx [[::connections/marketplace-account-connected
                     {:connection-id     conn       :workspace-id     (str workspace) :provider         "ozon"     :provider-account-id "456"    :account-label "Shop 2"
                      :secret-ref        "secret-2" :account-currency "RUB"           :readable-domains "products" :sync-state          "active"
                      :credentials-state "valid"    :connected-by     (str member)    :connected-at     at}]
                    [::sync/external-product-observed (listing-of conn "100" "Mug red")]
                    [::sync/external-warehouse-observed (external "fbo:7" "fbo" "Hub 7")]
                    [::sync/external-warehouse-observed (external "ozon-cluster:7" "ozon-cluster" "Cluster 7")]
                    [::sync/external-warehouse-clustered {:external-warehouse-id (str conn ":fbo:7") :cluster-id (str conn ":ozon-cluster:7")}]])
    (map-listing! ctx (str conn ":100") "red")))


(defn- save!
  "A member's save of the import entry."
  {:malli/schema [:=> [:cat :map :string :int :map] :any]}
  [ctx entry-id revision fields]
  (execute! ctx ::entries/save-shared-inventory-entry (str "save-" entry-id "-" revision)
            (merge {:workspace-id workspace :entry-id entry-id :expected-revision revision :kind "sale"} fields)))


(defn- accept!
  {:malli/schema [:=> [:cat :map :string :int] :any]}
  [ctx entry-id revision]
  (let [selection {:selection [{:entry-id entry-id :revision revision}] :order [entry-id]}
        review    (runtime/read-model ctx ::acceptance/inventory-review selection)]
    (is (:valid? review) (pr-str (:problems review)))
    (execute! ctx ::acceptance/accept-reviewed-inventory-changes "accept"
              (merge selection {:workspace-id workspace :acceptance-id "acc-1" :fingerprint (:fingerprint review)}))))


;; Board 45 slice 2 · examples


(deftest posting-without-handover-time
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! pending import balance source-id entry-of]} (setup! repo)]
        (testing "Given a delivered posting without a handover date, mapped"
          (observe! (operation "P1" 1 :occurred-at nil :complete false :missing (observations/write-json ["actual time"])))
          (is (= 1 (intake!)))
          (testing "then a pending Sale missing \"actual time\" is listed"
            (let [entry (pending (entry-of "P1"))]
              (is (= ["sale" "pending" 1 connector nil] ((juxt :kind :status :revision :saved-by :occurred-at) entry)))
              (is (= [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :quantity 3 :warehouse-id "home"}] (:lines entry))))
            (is (= [1 (entry-of "P1") 1 false ["actual time"]]
                   ((juxt :revision :entry-id :entry-revision :source-conflict (comp observations/read-json :missing)) (import (source-id "P1"))))))
          (testing "and stock is unchanged"
            (is (= 10 (balance "red" "home")))))))))


(deftest member-fills-the-gap
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending balance source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1 :occurred-at nil :complete false :missing (observations/write-json ["actual time"])))
        (intake!)
        (testing "When a member enters the time and accepts"
          (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                           :lines       [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 3}]})
          (is (= 0 (intake!)) "intake keeps the member's entry")
          (is (= member (:saved-by (pending id))))
          (accept! ctx id 2)
          (testing "then the Sale is accepted and stock drops"
            (is (nil? (pending id)))
            (is (= 7 (balance "red" "home")))
            (is (= 0 (intake!)) "an accepted entry is never proposed again")))))))


(deftest old-operation
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! pending entry-of]} (setup! repo)]
        (testing "Given a posting dated long before the first sync, then it is proposed"
          (observe! (operation "P0" 1 :occurred-at "2026-10-20T09:00:00Z"))
          (is (= 1 (intake!)))
          (is (= "sale" (:kind (pending (entry-of "P0"))))))))))


(deftest nothing-matched-yet
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            skus                  (map #(str (+ 900 %)) (range 12))]
        (testing "Given 340 postings naming 12 unmatched listings"
          (seed-all! ctx (concat (for [sku skus] [::sync/external-product-observed (listing sku (str "Listing " sku))])
                                 (for [n (range 340)]
                                   [::sync/source-operation-observed (operation (str "U" n) 1 :lines (lines (nth skus (mod n 12)) "1"))])))
          (is (= 340 (intake!)))
          (testing "then all 340 are pending entries, each line named after its listing"
            (let [imported (filter (comp provenance/import-entry-id? :entry-id) (runtime/coeffect ::entries/pending ctx {}))]
              (is (= 340 (count imported)))
              (is (= (set (map #(str "Listing " %) skus)) (set (map (comp :product-name first :lines) imported))))
              (is (every? #(nil? (:stock-item-id (first (:lines %)))) imported)))))))))


(deftest fbo-return-received-by-ozon
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending]} (setup! repo)
            sale (str c ":fbo-posting:F0")
            return (str c ":return:R1")]
        (testing "Given an FBO return received by Ozon whose sale left warehouse W"
          (observe! (operation "F0" 1 :source-operation-id sale :entity-id sale :source-revision-id (str sale "#1") :kind "fbo-posting"
                               :occurred-at "2026-11-05T09:00:00Z" :from-warehouse hub :lines (lines "100" "1")))
          (seed! ctx ::provenance/source-operation-accepted
                 {:source-operation-id sale  :connection-id c    :revision    1  :record-id "sale-f0" :accepted-by (str connector)
                  :edited              false :mappings-used "{}" :accepted-at at})
          (observe! (operation "R1" 1 :source-operation-id return :entity-id return :source-revision-id (str return "#1") :kind "return"
                               :return-schema "fbo" :status "ReturnedToOzon" :occurred-at "2026-11-12T09:00:00Z" :from-warehouse nil
                               :related-operation sale :lines (lines "100" "1")))
          (is (= 1 (intake!)) "the accepted sale is not proposed again")
          (testing "then a pending Customer return to the returns warehouse waits for a member"
            (let [entry (pending (provenance/import-entry-id return))]
              (is (= "customer-return" (:kind entry)))
              (is (= ["Ozon · Возвраты"] (map :warehouse-name (:lines entry)))))))))))


;; Propose Imported Operation · rules and rejections


(deftest repeat-emits-nothing
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! propose! entry import source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (is (= 1 (intake!)))
        (let [before [(entry (entry-of "P1")) (import (source-id "P1"))]]
          (is (= 0 (intake!)) "the next round finds nothing to do")
          (is (= [] (:event-ids (propose! "again" {:source-operation-id (source-id "P1") :revision 1})))
              "a repeat for the same revision emits nothing")
          (is (= before [(entry (entry-of "P1")) (import (source-id "P1"))])))))))


(deftest proposal-findings-are-kept-on-the-import-row
  (testing "Marketplace 7 · a listing change under a confirmed mapping is noted on the import row, and a repeat does not churn"
    (support/with-store
      (fn [repo _]
        (let [{:keys [ctx observe! intake! import source-id entry-of]} (setup! repo)]
          (seed! ctx :tover.inventory.stock-items.model/stock-item-archived {:stock-item-id "red" :status "archived" :revision 2})
          (observe! (operation "P1" 1))
          (is (= 1 (intake!)))
          (let [row (import (source-id "P1"))]
            (is (= ["Ozon listing changed: item-archived active → archived"] (observations/read-json (:findings row))))
            (is (= [row] (:imports (runtime/read-model ctx ::provenance/pending-imports {:entry-ids [(entry-of "P1") "p"]})))
                "the Operations page reads the import rows of its pending entries")
            (is (= 0 (intake!)) "the same findings again: nothing to do")
            (is (= row (import (source-id "P1"))))))))))


(deftest newer-revision-replaces-unedited
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! pending import source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (observe! (operation "P1" 2 :lines (lines "100" "2")))
        (is (= 1 (intake!)))
        (let [entry (pending (entry-of "P1"))]
          (is (= [2 connector [2]] [(:revision entry) (:saved-by entry) (mapv :quantity (:lines entry))])))
        (is (= [2 2 false] ((juxt :revision :entry-revision :source-conflict) (import (source-id "P1")))))))))


(deftest newer-revision-over-an-edit-is-a-conflict
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! propose! pending import source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                         :lines       [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (observe! (operation "P1" 2 :lines (lines "100" "2")))
        (is (= :stale (failure #(propose! "raced" {:source-operation-id (source-id "P1") :revision 2 :entry-revision 1})))
            "a member's save after intake read the entry is stale")
        (is (= 1 (intake!)))
        (testing "the member's entry is kept"
          (let [entry (pending id)]
            (is (= [2 member [1]] [(:revision entry) (:saved-by entry) (mapv :quantity (:lines entry))]))))
        (testing "and a source conflict is recorded"
          (is (= [2 1 true] ((juxt :revision :entry-revision :source-conflict) (import (source-id "P1"))))))
        (is (= 0 (intake!)) "recorded once")))))


(deftest set-aside-is-refused
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! propose! entry source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (seed! ctx ::provenance/source-operation-set-aside
               {:source-operation-id (source-id "P1") :connection-id c :revision 1 :aside true :set-by (str member) :set-at at})
        (is (= :set-aside (failure #(propose! "p" {:source-operation-id (source-id "P1") :revision 1}))))
        (is (= 0 (intake!)))
        (is (nil? (entry (entry-of "P1"))))))))


(deftest already-accepted-is-refused
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! propose! entry source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (seed! ctx ::provenance/source-operation-accepted
               {:source-operation-id (source-id "P1") :connection-id c    :revision    1  :record-id "sale-1" :accepted-by (str member)
                :edited              false            :mappings-used "{}" :accepted-at at})
        (is (= :already-accepted (failure #(propose! "p" {:source-operation-id (source-id "P1") :revision 1}))))
        (is (= 0 (intake!)))
        (is (nil? (entry (entry-of "P1"))))))))


(deftest mapping-changed-since-read-is-stale
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! propose! entry source-id entry-of]} (setup! repo)
            input {:source-operation-id (source-id "P1") :revision 1 :product-mapping-revisions {(str c ":100") 1}}]
        (observe! (operation "P1" 1))
        (map-listing! ctx (str c ":100") "blue")
        (is (= :stale (failure #(propose! "p" input))) "the mapping intake read is no longer current")
        (is (= :stale (failure #(propose! "p2" {:source-operation-id (source-id "P1") :revision 2}))) "nor is the revision")
        (is (nil? (entry (entry-of "P1"))))))))


(defn- supply-of
  "A completed supply of 25 red (24 approved) and 10 blue (10) from the seller warehouse to the FBO hub, at `revision`."
  {:malli/schema [:=> [:cat :int] :map]}
  [revision]
  (let [id (str c ":supply:M1")]
    (merge (operation "M1" revision)
           {:source-operation-id id :entity-id        id  :source-revision-id (str id "#" revision)  :kind "supply" :status "completed"
            :from-warehouse      seller :to-warehouse hub :occurred-at        "2026-11-20T08:00:00Z"
            :lines               (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "24" :declared-quantity "25" :warehouse hub}
                                                           {:line-key "2" :identifiers [{:type "sku" :value "200"}] :quantity "10" :declared-quantity "10" :warehouse hub}])})))


;; Many operations in one commit


(defn- events-of
  "The accepted events of the workspace's undelivered commands, without what differs between any two runs."
  {:malli/schema [:=> [:cat :map] [:vector :any]]}
  [system]
  (->> (store/-pending (get-in system [:stores :catalogue]))
       (mapcat (comp :events :delivery))
       (mapv (fn [{:keys [type data]}] [type (dissoc data :proposed-at)]))))


(defn- mixed-operations
  "A sale, a sale nothing is dated, a sale of an unknown listing, and a supply with its shortage."
  {:malli/schema [:=> [:cat] [:vector :map]]}
  []
  [(operation "P1" 1) (operation "P2" 1 :occurred-at nil) (operation "P3" 1 :lines (lines "999" "2")) (supply-of 1)])


(deftest a-batch-saves-what-single-commands-save
  (let [run    (fn [save!]
                 (support/with-store
                   (fn [repo _]
                     (let [{:keys [ctx system observe!] :as given} (setup! repo)]
                       (run! observe! (mixed-operations))
                       (save! given (sort (keys (proposals/with-shortages (:operations (operations/load-facts ctx c))))))
                       (sort-by pr-str (events-of system))))))
        single (run (fn [{:keys [propose!]} ids]
                      (doseq [id ids] (propose! id {:source-operation-id id :revision 1}))))
        batch  (run (fn [{:keys [propose-batch!]} ids]
                      (propose-batch! "b" {:operations (mapv #(hash-map :source-operation-id % :revision 1) ids)})))]
    (is (= 5 (count (filter (comp #{::provenance/imported-operation-proposed} first) batch))))
    (is (= single batch))))


(deftest an-operation-changed-since-intake-is-left-out
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! propose-batch! pending import source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                         :lines       [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (doseq [source ["P1" "P2" "P3"]] (observe! (operation source 2)))
        (propose-batch! "b" {:operations [{:source-operation-id (source-id "P1") :revision 2 :entry-revision 1}
                                          {:source-operation-id (source-id "P2") :revision 1 :entry-revision 0}
                                          {:source-operation-id (source-id "P3") :revision 2 :entry-revision 0}
                                          {:source-operation-id (source-id "none") :revision 1}]})
        (is (= [2 member [1]] ((juxt :revision :saved-by #(mapv :quantity (:lines %))) (pending id))) "the member's save stays")
        (is (= 1 (:revision (import (source-id "P1")))))
        (is (nil? (pending (entry-of "P2"))) "an operation observed again since is read again first")
        (is (some? (pending (entry-of "P3"))))))))


(deftest a-batch-is-refused-as-a-whole
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx system observe! propose-batch! pending source-id entry-of]} (setup! repo)
            input {:operations [{:source-operation-id (source-id "P1") :revision 1}]}]
        (observe! (operation "P1" 1))
        (is (= :not-permitted
               (failure #(execute! {:workspace-id workspace :bel/system system :bel/service ::operations/marketplace-operation-intake :user-id member}
                                   ::operations/propose-imported-operations "other" (assoc input :connection-id c)))))
        (is (= :stale (failure #(propose-batch! "mapped" (assoc input :warehouse-mapping-revisions {seller 7}))))
            "a warehouse mapping changed since intake read them")
        (seed! ctx ::connections/marketplace-connection-paused
               {:connection-id c :sync-state "paused" :reason "manager" :paused-by (str member) :paused-at at})
        (is (= :connection-paused (failure #(propose-batch! "paused" input))))
        (is (nil? (pending (entry-of "P1"))))))))


(defn- entry-of-supply
  "The entry of `supply-of`'s transfer."
  {:malli/schema [:=> [:cat] :string]}
  []
  (provenance/import-entry-id (str c ":supply:M1")))


(defn- run-intake!
  "One round of the processor as the worker runs it."
  {:malli/schema [:=> [:cat :map] :map]}
  [system]
  (let [id ::operations/marketplace-operation-intake]
    (#'runtime/run-processor! system id (get-in (bel/operations) [:processors id]))))


(deftest one-broken-operation-does-not-stop-its-batch
  (testing "unreadable to intake"
    (support/with-store
      (fn [repo _]
        (let [{:keys [system observe! pending entry-of]} (setup! repo)]
          (observe! (operation "P1" 1))
          (observe! (operation "P2" 1 :lines "not json"))
          (observe! (operation "P3" 1))
          (is (= {:executed 1 :failed 0} (run-intake! system)))
          (is (= [true false true] (mapv (comp some? pending entry-of) ["P1" "P2" "P3"])))))))
  (testing "refused at commit: each operation is tried alone"
    (support/with-store
      (fn [repo _]
        (let [{:keys [system observe! pending source-id entry-of]} (setup! repo)
              assess operations/assess]
          (run! #(observe! (operation % 1)) ["P1" "P2" "P3"])
          (with-redefs [operations/assess (fn [facts operation entry now]
                                            (cond-> (assess facts operation entry now)
                                              (= (source-id "P2") (:source-operation-id operation))
                                              (assoc-in [:propose 0 :data :kind] "nonsense")))]
            (is (= {:executed 2 :failed 2} (run-intake! system)) "the batch and P2 fail"))
          (is (= [true false true] (mapv (comp some? pending entry-of) ["P1" "P2" "P3"]))))))))


;; Looking again only when something changed


(deftest a-catalogue-change-reaches-pending-rows
  (let [times   (atom (java.time.Instant/parse "2026-11-21T10:00:00Z"))
        later   (fn [seconds] (swap! times #(.plusSeconds ^java.time.Instant % seconds)))
        given   (fn [f]
                  (support/with-store
                    (fn [repo _]
                      (let [marketplace             {:dirty (atom {}) :swept (atom nil) :clock #(.toEpochMilli ^java.time.Instant @times)}
                            {:keys [ctx] :as setup} (setup! repo)
                          ;; The same system with a clock; its commands run their effects at once.
                            system                  (assoc-in (:system setup) [:resources :marketplace] marketplace)
                            ctx (runtime/prepare-context (assoc ctx :bel/system system))]
                        (f (assoc setup :ctx ctx :system system :marketplace marketplace))))))
        settle! (fn [system] (run-intake! system) (later 60) (run-intake! system) (later 60))
        act!    (fn [marketplace ctx id input]
                  (execute! ctx id (str "act-" (name id)) input)
                  (loop [tries 100]
                    (when-not (or (contains? (get @(:dirty marketplace) :marketplace-operation-intake) workspace) (zero? tries))
                      (Thread/sleep 10)
                      (recur (dec tries)))))]
    (testing "a change no command announced is seen within the hour"
      (given
        (fn [{:keys [ctx system observe! pending entry-of]}]
          (observe! (operation "P1" 1))
          (settle! system)
          (is (= "home" (:warehouse-id (first (:lines (pending (entry-of "P1")))))))
          (is (= {:executed 0 :failed 0} (run-intake! system)))
          (seed! ctx :tover.catalogues.warehouses.model/default-warehouse-marked {:warehouse-id "home" :default true :revision 2})
          (is (= {:executed 0 :failed 0} (run-intake! system)) "an unannounced change waits for the hourly look")
          (observe! (dissoc (supply-of 1) :from-warehouse))
          (later 3600)
          (run-intake! system)
          (is (= "home" (:from-warehouse-id (pending (entry-of-supply))))))))
    (testing "a new default warehouse fills the rows without one in the next round"
      (given
        (fn [{:keys [ctx system marketplace observe! pending]}]
          (map-warehouse! ctx seller nil)
          (observe! (dissoc (supply-of 1) :from-warehouse))
          (settle! system)
          (is (nil? (:from-warehouse-id (pending (entry-of-supply)))))
          (act! marketplace ctx :tover.catalogues.warehouses.model/mark-default-warehouse {:warehouse-id "home" :revision 1 :default true})
          (is (= {:executed 1 :failed 0} (run-intake! system)))
          (is (= "home" (:from-warehouse-id (pending (entry-of-supply))))))))))


(deftest intake-asks-in-batches-of-100
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx system intake!]} (setup! repo)]
        (seed-all! ctx (for [i (range 250)] [::sync/source-operation-observed (operation (format "S%03d" i) 1)]))
        (let [found (mapv :input (runtime/coeffect ::operations/operations-to-propose {:bel/system system} {}))
              ids   (mapcat (comp (partial map :source-operation-id) :operations) found)]
          (is (= [100 100 50] (mapv (comp count :operations) found)))
          (is (= ids (sort ids)) "in source operation order"))
        (is (= 250 (intake!)))
        (is (= 0 (intake!)))))))


(deftest a-repeated-batch-changes-nothing
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! propose-batch! entry import source-id entry-of]} (setup! repo)
            input {:operations [{:source-operation-id (source-id "P1") :revision 1}]}]
        (observe! (operation "P1" 1))
        (is (seq (:event-ids (propose-batch! "b" input))))
        (let [before [(entry (entry-of "P1")) (import (source-id "P1"))]]
          (is (= [] (:event-ids (propose-batch! "b2" input))))
          (is (= before [(entry (entry-of "P1")) (import (source-id "P1"))])))))))


(deftest paused-connection
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! propose! entry source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (seed! ctx ::connections/marketplace-connection-paused
               {:connection-id c :sync-state "paused" :reason "manager" :paused-by (str member) :paused-at at})
        (is (= 0 (intake!)) "a paused connection proposes nothing")
        (is (= :connection-paused (failure #(propose! "p" {:source-operation-id (source-id "P1") :revision 1}))))
        (is (nil? (entry (entry-of "P1"))))))))


(deftest remapped-unedited-entry-follows-the-mapping
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending import source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (map-listing! ctx (str c ":100") "blue")
        (is (= 1 (intake!)))
        (let [entry (pending (entry-of "P1"))]
          (is (= [2 connector ["blue"]] [(:revision entry) (:saved-by entry) (mapv :stock-item-id (:lines entry))])))
        (is (= [1 2] ((juxt :revision :entry-revision) (import (source-id "P1")))) "the same source revision")))))


(deftest unmapped-warehouse-unedited-entry-names-it
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (observe! (operation "P2" 1 :lines (lines "200" "1")))
        (intake!)
        (save! ctx (entry-of "P2") 1 {:occurred-at "2026-11-10T09:00:00Z"
                                      :lines       [{:line-id (str (source-id "P2") "/1") :stock-item-id "blue" :warehouse-id "home" :quantity 2}]})
        (map-warehouse! ctx seller nil)
        (is (= 1 (intake!)) "only the unedited entry follows")
        (testing "the unedited entry names the Ozon warehouse"
          (is (= [["pending" connector 2]] [((juxt :status :saved-by :revision) (pending (entry-of "P1")))]))
          (is (= [{:warehouse-name "Seller 3"}] (map #(select-keys % [:warehouse-id :warehouse-name]) (:lines (pending (entry-of "P1")))))))
        (testing "a member's edit is kept"
          (is (= member (:saved-by (pending (entry-of "P2"))))))
        (testing "matched again, it takes the warehouse again"
          (map-warehouse! ctx seller "home")
          (is (= 1 (intake!)))
          (is (= ["pending" connector 3 ["home"]]
                 ((juxt :status :saved-by :revision (comp (partial mapv :warehouse-id) :lines)) (pending (entry-of "P1"))))))))))


(deftest no-effect-unedited-entry-is-withdrawn
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! entry pending import source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (observe! (operation "P1" 2 :status "cancelled" :occurred-at nil :handed-over-at nil))
        (is (= 1 (intake!)))
        (is (= "discarded" (:status (entry (entry-of "P1")))))
        (is (nil? (pending (entry-of "P1"))))
        (is (nil? (import (source-id "P1"))))))))


(deftest an-unedited-entry-that-falls-before-the-start-is-withdrawn
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry pending entry-of]} (setup! repo)]
        (seed! ctx ::sync/marketplace-sync-started
               {:run-id             "r1" :connection-id c  :trigger       "schedule"             :triggered-by "x" :domains "products" :run-state "open"
                :starting-positions "{}" :started-at    at :opening-start "2026-11-05T00:00:00Z"})
        (observe! (operation "P1" 1 :occurred-at nil :complete false :missing (observations/write-json ["actual time"])))
        (intake!)
        (is (= "pending" (:status (pending (entry-of "P1")))))
        (observe! (operation "P1" 2 :occurred-at "2026-11-04T10:00:00Z"))
        (is (= 1 (intake!)))
        (is (= "discarded" (:status (entry (entry-of "P1")))))))))


;; Marketplace 7 · Review Focus 4 and 5


(deftest dismissed-not-reproposed-after-new-revision
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry pending entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (is (= 1 (intake!)))
        (execute! ctx ::entries/discard-inventory-draft "discard" {:workspace-id workspace :entry-id id :revision 1})
        (is (= 0 (intake!)) "an overlapping re-sync creates no entry")
        (observe! (operation "P1" 2 :lines (lines "100" "2")))
        (is (= 0 (intake!)) "a new Ozon revision stays dismissed")
        (is (nil? (pending id)))
        (is (= ["discarded" 2] ((juxt :status :revision) (entry id))))))))


(deftest accepted-not-reproposed
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry pending entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (is (= 1 (intake!)))
        (accept! ctx id 1)
        (is (= 0 (intake!)) "an overlapping re-sync creates no entry")
        (observe! (operation "P1" 2 :lines (lines "100" "2")))
        (is (= 0 (intake!)) "nor does a new Ozon revision of an accepted operation")
        (is (nil? (pending id)))
        (is (= "accepted" (:status (entry id))))))))


(deftest listing-observed-later-renames-the-unedited-entry
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending import source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1 :lines (lines "999" "1")))
        (is (= 1 (intake!)))
        (is (= ["999" nil nil] ((juxt :product-name :article :barcodes) (first (:lines (pending id))))) "a fallback name first")
        (testing "When the listing is observed, the same source revision"
          (seed! ctx ::sync/external-product-observed
                 (assoc (listing "999" "Футболка M")
                        :identifiers (observations/write-json [{:type "sku" :value "999" :active true} {:type "article" :value "T-100" :active true}
                                                               {:type "barcode" :value "4600000000017" :active true}])))
          (is (= 1 (intake!)))
          (testing "then the unedited entry takes the listing's name, article and barcodes"
            (let [entry (pending id)]
              (is (= [2 connector] ((juxt :revision :saved-by) entry)))
              (is (= ["Футболка M" "T-100" ["4600000000017"] "pcs"] ((juxt :product-name :article :barcodes :unit) (first (:lines entry))))))
            (is (= [1 2] ((juxt :revision :entry-revision) (import (source-id "P1"))))))
          (testing "and a sweep with no change emits nothing"
            (is (= 0 (intake!)))
            (is (= 2 (:revision (pending id))))))))))


(deftest a-return-row-says-the-place-ozon-stated
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake!]} (setup! repo)
            id (str c ":return:R1")]
        (observe! (assoc (operation "R1" 1 :kind "return" :status "ReturnedToOzon" :return-schema "fbo" :return-place "Пункт выдачи Ozon")
                         :source-operation-id id :entity-id id :source-revision-id (str id "#1")))
        (is (= 1 (intake!)))
        (is (= ["Пункт выдачи Ozon"] (map :place (vals (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [(provenance/import-entry-id id)]}))))))))))


(deftest a-row-shows-the-number-ozon-knows-it-by
  (testing "Board 45 slice 5 · a posting shows its own number, a return the posting it came back from"
    (support/with-store
      (fn [repo _]
        (let [{:keys [ctx observe! intake!]} (setup! repo)
              posting (str c ":fbs-posting:12345-0001-1")
              return (str c ":return:R1")
              number #(map :number (vals (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [(provenance/import-entry-id %)]}))))]
          (observe! (operation "12345-0001-1" 1))
          (observe! (assoc (operation "R1" 1 :kind "return" :status "ReturnedToOzon" :return-schema "fbs" :related-operation posting)
                           :source-operation-id return :entity-id return :source-revision-id (str return "#1")))
          (intake!)
          (is (= ["12345-0001-1"] (number posting)))
          (is (= ["12345-0001-1"] (number return))))))))


(deftest a-move-becomes-a-sale-and-a-return-once-the-handover-is-known
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending]} (setup! repo)
            posting (str c ":fbo-posting:F1")
            return (str c ":return:R1")
            kinds #(mapv (comp :kind pending provenance/import-entry-id) [posting return])
            fbo (fn [revision & {:as fields}]
                  (merge (dissoc (operation "F1" revision :kind "fbo-posting" :status "cancelled" :terminal true :from-warehouse (str c ":fbo:7")) :occurred-at)
                         {:source-operation-id posting :entity-id posting :source-revision-id (str posting "#" revision)} fields))]
        (observe! (fbo 1))
        (observe! (merge (dissoc (operation "R1" 1 :kind "return" :status "ReturnedToOzon" :return-schema "fbo" :related-operation posting) :from-warehouse)
                         {:source-operation-id return :entity-id return :source-revision-id (str return "#1")}))
        (intake!)
        (is (= [nil "transfer"] (kinds)))
        (is (= 0 (intake!)))
        (observe! (fbo 2 :occurred-at "2026-11-08T09:00:00Z" :handed-over-at "2026-11-08T09:00:00Z"))
        (intake!)
        (is (= ["sale" "customer-return"] (kinds)))
        (is (= [nil nil] ((juxt :from-warehouse-id :to-warehouse-name) (pending (provenance/import-entry-id return)))))))))


(deftest a-pending-sale-is-re-proposed-with-its-cluster
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending entry-of]} (setup! repo)
            id (entry-of "P1")
            store (str c ":fbo:9")
            cluster (str c ":ozon-cluster:4007")]
        (seed! ctx ::sync/external-warehouse-observed (external-warehouse store "fbo" "ХОРУГВИНО_РФЦ"))
        (observe! (operation "P1" 1 :from-warehouse store))
        (is (= 1 (intake!)))
        (is (= ["Ozon · Возвраты"] (map :warehouse-name (:lines (pending id)))) "no cluster lists it yet")
        (is (= ["ХОРУГВИНО_РФЦ"] (map :place (vals (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [id]})))))
            "the row still says where Ozon sold it from")
        (seed-all! ctx [[::sync/external-warehouse-observed (external-warehouse cluster "ozon-cluster" "Москва, МО и Дальние регионы")]
                        [::sync/external-warehouse-clustered {:external-warehouse-id store :cluster-id cluster}]])
        (is (= 1 (intake!)))
        (is (= ["Ozon · Москва, МО и Дальние регионы"] (map :warehouse-name (:lines (pending id)))))
        (is (= [nil] (map :place (vals (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [id]}))))))))))


(deftest warehouse-observed-later-renames-the-unedited-entry
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending entry-of]} (setup! repo)
            id (entry-of "P1")
            store (str c ":fbs:9")]
        (observe! (operation "P1" 1 :from-warehouse store))
        (is (= 1 (intake!)))
        (is (= ["9"] (map :warehouse-name (:lines (pending id)))) "the source id first")
        (seed! ctx ::sync/external-warehouse-observed
               {:external-warehouse-id store :entity-id store :connection-id c :source-id "9" :revision 1
                :payload-hash          (apply str (repeat 64 "c"))  :adapter-version "test"      :observed-at    at    :last-observed-at at
                :source-revision-id    (str store "#1")             :name            "Хоругвино" :warehouse-type "fbs" :active           true
                :facts                 (observations/write-json {})})
        (is (= 1 (intake!)))
        (is (= ["Хоругвино"] (map :warehouse-name (:lines (pending id)))))
        (is (= 0 (intake!)) "a sweep with no change emits nothing")))))


(deftest member-edit-kept-on-new-revision
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry import source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1 :lines (lines "999" "1")))
        (is (= 1 (intake!)) "an unknown listing is proposed as a new item")
        (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                         :lines       [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (let [edited (entry id)]
          (observe! (operation "P1" 2 :lines (lines "999" "4")))
          (is (= 1 (intake!)))
          (is (= [2 member] ((juxt :revision :saved-by) (entry id))) "the entry revision is unchanged")
          (is (= edited (entry id)))
          (is (true? (:source-conflict (import (source-id "P1"))))))))))


(deftest history-shows-ozon-account
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (testing "the connector's actor id, a bare UUID, is labelled with its Ozon account"
          (is (= "Ozon · Shop" (:actor-label (first (actors/enrich ctx [{:actor (str (:saved-by (pending (entry-of "P1"))))}])))))
          (is (= "Ozon · Shop" (:actor-label (first (actors/enrich ctx [{:actor (str connector)}]))))))))))


;; Board 45 slice a · Set an operation aside


(defn- aside-row
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx id]
  (some #(when (= id (:source-operation-id %)) %) (records-of ctx ::provenance/asides :source-operation-id)))


(defn- acceptance-row
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx id]
  (some #(when (= id (:source-operation-id %)) %) (records-of ctx ::provenance/source-acceptances :source-operation-id)))


(defn- marked?
  "Whether intake's dirty set comes to hold the connection: effects run on a thread of their own after commit."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [marketplace]
  (loop [tries 200]
    (cond (contains? (get @(:dirty marketplace) :marketplace-operation-intake #{}) c) true
          (zero? tries) false
          :else (do (Thread/sleep 10) (recur (dec tries))))))


(deftest new-revision-stays-aside
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending source-id entry-of finished]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (execute! ctx ::entries/discard-inventory-draft "discard" {:workspace-id workspace :entry-id (entry-of "P1") :revision 1})
        (observe! (operation "P1" 2 :lines (lines "100" "2")))
        (is (= 0 (intake!)) "a new source revision keeps the trashed operation aside")
        (is (nil? (pending (entry-of "P1"))))
        (is (= "set aside" (finished (source-id "P1"))))))))


(deftest discarding-sets-aside
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx marketplace observe! intake! pending import source-id entry-of finished]} (setup! repo)
            id (entry-of "P1")]
        (testing "Given a pending imported entry"
          (observe! (operation "P1" 1))
          (intake!)
          (testing "When a member discards it"
            (reset! (:dirty marketplace) {})
            (execute! ctx ::entries/discard-inventory-draft "discard" {:workspace-id workspace :entry-id id :revision 1})
            (is (marked? marketplace))
            (testing "then its operation is set aside in the same commit"
              (is (= [true (str member) id] ((juxt :aside :set-by :removed-entry-id) (aside-row ctx (source-id "P1")))))
              (is (nil? (import (source-id "P1"))))
              (is (= "set aside" (finished (source-id "P1")))))
            (testing "and is never proposed again: there is no bring-back"
              (is (= 0 (intake!)))
              (is (nil? (pending id))))))))))


;; Board 45 slice 6 · Accept reviewed imported changes


(defn- accept-all!
  "Reviews and accepts `selection` in its order."
  {:malli/schema [:=> [:cat :map :string [:sequential [:tuple :string :int]]] :any]}
  [ctx acceptance-id selection]
  (let [input  {:selection (mapv (fn [[id revision]] {:entry-id id :revision revision}) selection) :order (mapv first selection)}
        review (runtime/read-model ctx ::acceptance/inventory-review input)]
    (is (:valid? review) (pr-str (:problems review)))
    (execute! ctx ::acceptance/accept-reviewed-inventory-changes acceptance-id
              (merge input {:workspace-id workspace :acceptance-id acceptance-id :fingerprint (:fingerprint review)}))))


(defn- rejection
  "The rejection's type, message and the problem it names."
  {:malli/schema [:=> [:cat fn?] [:maybe :any]]}
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error [(:type (ex-data error)) (ex-message error) (:problem (ex-data error))])))


(deftest return-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending balance]} (setup! repo)
            sale (str c ":fbs-posting:P1")
            return (str c ":return:R2")
            id (provenance/import-entry-id return)]
        (seed! ctx :tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id "v" :name "V" :status "active" :revision 1})
        (observe! (operation "P1" 1))
        (seed! ctx ::provenance/source-operation-accepted
               {:source-operation-id sale  :connection-id c    :revision    1  :record-id "sale-p1" :accepted-by (str member)
                :edited              false :mappings-used "[]" :accepted-at at})
        (testing "Given an FBS return prefilled with warehouse W from its posting"
          (observe! (operation "R2" 1 :source-operation-id return :entity-id return :source-revision-id (str return "#1") :kind "return"
                               :return-schema "fbs" :status "ReturnedToOzon" :occurred-at "2026-11-12T09:00:00Z" :from-warehouse nil
                               :related-operation sale :lines (lines "100" "1")))
          (is (= 1 (intake!)))
          (is (= ["customer-return" ["home"]] ((juxt :kind #(mapv :warehouse-id (:lines %))) (pending id))))
          (testing "When the member changes it to V and accepts"
            (save! ctx id 1 {:kind  "customer-return" :occurred-at "2026-11-12T09:00:00Z"
                             :lines [{:line-id (str return "/1") :stock-item-id "red" :warehouse-id "v" :quantity 1}]})
            (accept-all! ctx "acc-r" [[id 2]])
            (testing "then the Customer return enters V"
              (is (= 1 (balance "red" "v")))
              (is (= 10 (balance "red" "home")))
              (is (= [1 id true] ((juxt :revision :record-id :edited) (acceptance-row ctx return))))
              (is (= 0 (intake!))))))))))


(deftest edited
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx marketplace observe! intake! balance source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (testing "Given a member changed the quantity"
          (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                           :lines       [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 2}]})
          (testing "When they accept"
            (reset! (:dirty marketplace) {})
            (accept-all! ctx "acc-e" [[id 2]])
            (is (marked? marketplace))
            (testing "then Source Operation Accepted says edited"
              (let [row (acceptance-row ctx (source-id "P1"))]
                (is (= [c 1 id (str member) true] ((juxt :connection-id :revision :record-id :accepted-by :edited) row)))
                (is (= [{:line-key "1" :external-product-id (str c ":100") :mapping-revision 1}]
                       (observations/read-json (:mappings-used row))))))
            (is (= 8 (balance "red" "home")))))))))


(deftest with-manual-entries
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending balance source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (execute! ctx ::entries/save-shared-inventory-entry "manual"
                  {:workspace-id workspace :entry-id "m1" :kind "sale" :occurred-at "2026-11-11T09:00:00Z"
                   :lines        [{:line-id "m1/1" :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (accept-all! ctx "acc-m" [[id 1] ["m1" 1]])
        (is (= 6 (balance "red" "home")))
        (is (nil? (pending id)))
        (is (nil? (pending "m1")))
        (is (= [(str member) false] ((juxt :accepted-by :edited) (acceptance-row ctx (source-id "P1")))) "accepted unedited")
        (is (= 1 (count (records-of ctx ::provenance/source-acceptances :source-operation-id))) "the manual entry has no source")))))


(deftest correction-in-the-same-selection-covers-the-shortage
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! balance entry-of]} (setup! repo)
            id (entry-of "P1")]
        (testing "Given a Sale of 12 red from Home, which holds 10"
          (observe! (operation "P1" 1 :lines (lines "100" "12")))
          (is (= 1 (intake!)))
          (let [selection {:selection [{:entry-id id :revision 1}] :order [id]}
                review    (runtime/read-model ctx ::acceptance/inventory-review selection)]
            (is (= [:negative-balance] (map :code (:warnings review))) "alone, the shortage is only a warning")
            (is (= [] (:problems review))))
          (testing "a count before it in the same selection covers it"
            (execute! ctx ::entries/save-shared-inventory-entry "count"
                      {:workspace-id workspace :entry-id "count" :kind "correction" :occurred-at "2026-11-09T09:00:00Z"
                       :lines        [{:line-id "count/1" :stock-item-id "red" :warehouse-id "home" :quantity 15}]})
            (accept-all! ctx "acc-c" [["count" 1] [id 1]])
            (is (= 3 (balance "red" "home")))))))))


(deftest manual-acceptance-while-paused
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! balance source-id entry-of]} (setup! repo)]
        (observe! (operation "P1" 1))
        (intake!)
        (seed! ctx ::connections/marketplace-connection-paused
               {:connection-id c :sync-state "paused" :reason "manager" :paused-by (str member) :paused-at at})
        (accept-all! ctx "acc-p" [[(entry-of "P1") 1]])
        (is (= 7 (balance "red" "home")))
        (is (= [(str member) false] ((juxt :accepted-by :edited) (acceptance-row ctx (source-id "P1")))))))))


(deftest accepted-at-most-once
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (seed! ctx ::provenance/source-operation-accepted
               {:source-operation-id (source-id "P1") :connection-id c    :revision    1  :record-id "elsewhere" :accepted-by (str connector)
                :edited              false            :mappings-used "[]" :accepted-at at})
        (let [selection {:selection [{:entry-id id :revision 1}] :order [id]}
              review    (runtime/read-model ctx ::acceptance/inventory-review selection)]
          (is (= [:already-accepted "This operation is already accepted." {:entry-id id :line-id nil :code :already-accepted}]
                 (rejection #(execute! ctx ::acceptance/accept-reviewed-inventory-changes "acc-twice"
                                       (merge selection {:workspace-id workspace :acceptance-id "acc-twice" :fingerprint (:fingerprint review)})))))
          (is (some? (pending id))))))))


;; Task 4 review fixes


(deftest trashing-clears-stock-item-changes
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending source-id entry-of]} (setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (intake!)
        (testing "Given a member turned the import entry into a count with a stock item change"
          (save! ctx id 1 {:kind    "correction" :occurred-at "2026-11-10T09:00:00Z"
                           :lines   [{:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 10}]
                           :changes [{:stock-item-id "red" :article "R-1"}]})
          (is (= ["red"] (mapv :stock-item-id (:changes (pending id)))))
          (testing "when it is trashed"
            (execute! ctx ::entries/discard-inventory-draft "discard" {:workspace-id workspace :entry-id id :revision 2})
            (is (empty? (records-of ctx ::entries/entry-changes :entry-change-id)) "its changes are removed with it")
            (is (nil? (pending id)))))))))


(deftest import-entries-cannot-amend-or-cancel
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending source-id entry-of]} (setup! repo)
            id (entry-of "P1")
            line {:line-id (str (source-id "P1") "/1") :stock-item-id "red" :warehouse-id "home" :quantity 3}
            message "An imported operation cannot amend or cancel an accepted record."]
        (observe! (operation "P1" 1))
        (intake!)
        (execute! ctx ::entries/save-shared-inventory-entry "manual"
                  {:workspace-id workspace :entry-id "m1" :kind "sale" :occurred-at "2026-11-11T09:00:00Z"
                   :lines        [{:line-id "m1/1" :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (accept-all! ctx "acc-m" [["m1" 1]])
        (is (= [:validation message]
               (take 2 (rejection #(save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z" :lines [line] :amends "m1#1"})))))
        (is (= [:validation message]
               (take 2 (rejection #(save! ctx id 1 {:amends "m1#1" :cancel true :reason "wrong"})))))
        (is (= [1 connector] ((juxt :revision :saved-by) (pending id))) "the entry is unchanged")))))


;; Marketplace 7 · the selection check's cost


(defn- timed
  "Milliseconds `f` takes, best of `n` runs after one warm-up, with its last result."
  {:malli/schema [:=> [:cat :int fn?] [:tuple :double :any]]}
  [n f]
  (f)
  (reduce (fn [[best _] _]
            (let [start  (System/nanoTime)
                  result (f)]
              [(min best (/ (- (System/nanoTime) start) 1e6)) result]))
          [Double/MAX_VALUE nil] (range n)))


(deftest ^:perf selection-check-of-1000-pending-imports
  ;; Marketplace 7 Task 7's timing run; skipped by the default suite (`tests.edn`), run with
  ;; `clojure -M:dev:test --profile :perf --focus-meta :perf`. No target: it prints both timings.
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            n 1000]
        (seed-all! ctx (for [i (range n)]
                         [::sync/source-operation-observed
                          (operation (format "S%04d" i) 1 :lines (lines (if (even? i) "100" "200") "1")
                                     :occurred-at (str (.plusSeconds (java.time.Instant/parse "2026-11-10T00:00:00Z") (* 60 i))))]))
        (intake!)
        (let [pending (sort-by :entry-id (filter (comp provenance/import-entry-id? :entry-id) (runtime/coeffect ::entries/pending ctx {})))
              check   (fn [entries]
                        (let [input {:selection (mapv #(select-keys % [:entry-id :revision]) entries) :order (mapv :entry-id entries)}]
                          (runtime/read-model ctx ::acceptance/inventory-review input)))]
          (is (= n (count pending)) "every operation waits as a pending import entry")
          (let [[ms-50 review-50]     (timed 3 #(check (take 50 pending)))
                [ms-1000 review-1000] (timed 3 #(check pending))]
            (println (format "selection check of 50 of %d pending imports: %.1f ms" n ms-50))
            (println (format "selection check of all %d pending imports: %.1f ms" n ms-1000))
            (is (some? (:fingerprint review-50)))
            (is (some? (:fingerprint review-1000)))))))))


;; Board 2026-12-02 · a supply's shortage


(deftest a-supply-shortage-is-its-own-row
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending]} (setup! repo)
            transfer (provenance/import-entry-id (str c ":supply:M1"))
            shortage (str transfer "/shortage")]
        (observe! (supply-of 1))
        (intake!)
        (is (= "transfer" (:kind (pending transfer))))
        (is (= ["write-off" "shortage at Ozon acceptance" [["red" 1 "home"]]]
               ((juxt :kind :reason #(mapv (juxt :stock-item-id :quantity :warehouse-id) (:lines %))) (pending shortage))))
        (testing "trashing the shortage keeps it away after a re-sync and leaves the transfer"
          (execute! ctx ::entries/discard-inventory-draft "discard-shortage" {:workspace-id workspace :entry-id shortage :revision 1})
          (observe! (supply-of 2))
          (intake!)
          (is (nil? (pending shortage)))
          (is (= 2 (:revision (pending transfer)))))))))


(deftest a-sourceless-supply-is-prefilled-from-the-default-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending import]} (setup! repo)
            id (str c ":supply:M1")
            transfer (provenance/import-entry-id id)]
        (map-warehouse! ctx seller nil)
        (seed! ctx :tover.catalogues.warehouses.model/default-warehouse-marked {:warehouse-id "home" :default true :revision 2})
        (observe! (dissoc (supply-of 1) :from-warehouse))
        (intake!)
        (is (= "home" (:from-warehouse-id (pending transfer))))
        (is (= {:from-warehouse {:origin "default" :warehouse-id "home"}} (observations/read-json (:prefilled (import id)))))
        (is (= {:warehouse {:origin "default" :warehouse-id "home"}}
               (observations/read-json (:prefilled (import (str id "/shortage")))))
            "its shortage is written off at the prefilled source")
        (is (= 0 (intake!)) "the same prefill again: nothing to do")))))


(deftest an-edited-supply-that-comes-back-empty-is-a-conflict
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending import]} (setup! repo)
            id (str c ":supply:M1")
            transfer (provenance/import-entry-id id)
            empty (fn [revision]
                    (assoc (supply-of revision) :lines
                           (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "0" :declared-quantity "25" :warehouse hub}])))]
        (observe! (supply-of 1))
        (intake!)
        (save! ctx transfer 1 {:kind  "transfer" :occurred-at "2026-11-20T08:00:00Z" :from-warehouse-id "home" :to-warehouse-id "ozon-7"
                               :lines [{:line-id (str id "/1") :stock-item-id "red" :quantity 20}]})
        (observe! (empty 2))
        (intake!)
        (testing "the member's transfer is kept and a source conflict is recorded"
          (is (= [2 member] ((juxt :revision :saved-by) (pending transfer))))
          (is (= [2 true] ((juxt :revision :source-conflict) (import id)))))
        (is (= 0 (intake!)) "recorded once")))))


(deftest trashing-a-supply-keeps-its-shortage
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! pending accept-imports! balance]} (setup! repo)
            transfer (provenance/import-entry-id (str c ":supply:M1"))
            shortage (str transfer "/shortage")]
        (observe! (supply-of 1))
        (intake!)
        (execute! ctx ::entries/discard-inventory-draft "discard-transfer" {:workspace-id workspace :entry-id transfer :revision 1})
        (observe! (supply-of 2))
        (intake!)
        (is (nil? (pending transfer)))
        (is (some? (pending shortage)))
        (testing "the shortage is accepted as a write-off"
          (is (= 1 (accept-imports!)))
          (is (= 9 (balance "red" "home")))
          (is (= 0 (intake!)) "an accepted shortage is not proposed again"))))))


(defn- supply-return-of
  "One red Ozon gave back out of a supply, at `revision`."
  {:malli/schema [:=> [:cat :string :int] :map]}
  [source-id revision]
  (let [id (str c ":removal:from-supply/7/" source-id "/100")]
    (merge (dissoc (operation source-id revision) :from-warehouse)
           {:source-operation-id id :entity-id            id :source-revision-id        (str id "#" revision) :kind     "removal"
            :status              "completed" :occurred-at "2026-11-24T00:00:00Z" :lines (lines "100" "1")     :disposed false
            :missing             (observations/write-json ["warehouse"])})))


(deftest a-return-from-a-supply-is-noted-on-the-shortage
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! pending import]} (setup! repo)
            shortage (str c ":supply:M1/shortage")
            returned (supply-return-of "B1" 1)]
        (observe! (supply-of 1))
        (intake!)
        (is (= [] (observations/read-json (:findings (import shortage)))))
        (observe! returned)
        (is (= 1 (intake!)) "only the shortage changes")
        (is (= ["Ozon returned units from supplies: 1"] (observations/read-json (:findings (import shortage)))))
        (is (nil? (pending (provenance/import-entry-id (:source-operation-id returned)))) "the return itself proposes nothing")
        (is (= 0 (intake!)) "the same note again: nothing to do")))))


(deftest a-return-from-a-supply-proposed-earlier-is-withdrawn
  (support/with-store
    (fn [repo _]
      (let [{:keys [observe! intake! pending import]} (setup! repo)
            {id :source-operation-id :as returned}    (supply-return-of "B1" 1)
            entry (provenance/import-entry-id id)
            kind proposals/entry-kind]
        (observe! returned)
        ;; As the release before this rule proposed it.
        (with-redefs [proposals/entry-kind (fn [op] (if (= id (:source-operation-id op)) "transfer" (kind op)))]
          (intake!))
        (is (= "transfer" (:kind (pending entry))))
        (intake!)
        (is (= [nil nil] [(pending entry) (import id)]))
        (is (= 0 (intake!)))))))


(deftest a-disposal-from-a-supply-proposed-earlier
  ;; As the release before this rule proposed it: a write-off beside the supply's shortage.
  (doseq [edited? [false true]]
    (support/with-store
      (fn [repo _]
        (let [{:keys [ctx observe! intake! pending import]} (setup! repo)
              {id :source-operation-id :as disposed}        (assoc (supply-return-of "B1" 1) :disposed true)
              entry (provenance/import-entry-id id)
              kind proposals/entry-kind]
          (observe! disposed)
          (with-redefs [proposals/entry-kind (fn [op] (if (= id (:source-operation-id op)) "write-off" (kind op)))]
            (intake!))
          (is (= "write-off" (:kind (pending entry))))
          (when edited?
            (execute! ctx ::entries/save-shared-inventory-entry "edit"
                      (-> (select-keys (pending entry) [:kind :reason])
                          (assoc :workspace-id workspace :entry-id entry :expected-revision 1 :occurred-at "2026-11-24T00:00:00Z"
                                 :lines (mapv #(assoc % :quantity "2") (:lines (pending entry))))))
            (observe! (assoc (supply-return-of "B1" 2) :disposed true)))
          (intake!)
          (if edited?
            (is (= [[2] true] [(mapv :quantity (:lines (pending entry))) (:source-conflict (import id))]) "a member's edit is kept, as a conflict")
            (is (= [nil nil] [(pending entry) (import id)]) "an unedited one is withdrawn"))
          (is (= 0 (intake!))))))))
