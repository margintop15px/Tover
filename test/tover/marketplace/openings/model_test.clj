(ns tover.marketplace.openings.model-test
  "Board chapter 45 · Propose Ozon opening stock: through a store, from a connection's first completed load to one
  pending opening per item, once, beside other openings and other stores, and its acceptance."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.openings.model :as openings]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.marketplace.sync.ozon :as ozon]
    [tover.support :as support]
    [tover.workspaces.currency.model :as currency]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model
                          'tover.inventory.stock-items.model 'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.marketplace.connections.model 'tover.marketplace.sync.model 'tover.marketplace.products.model
                          'tover.marketplace.products.guard 'tover.marketplace.warehouses.model 'tover.marketplace.provenance
                          'tover.marketplace.operations.model 'tover.marketplace.openings.model 'tover.workspaces.currency.model])
    (f))
  guard-test/unit-authority)


(def c ot/c)
(def c2 "00000000-0000-0000-0000-00000000c046")
(def start "2026-10-21T10:00:00Z")
(def snapshot "2026-11-20T10:20:00Z")
(def ^{:malli/schema (:malli/schema (meta #'ot/seed!))} seed! @#'ot/seed!)
(def ^{:malli/schema (:malli/schema (meta #'ot/operation-of))} operation-of @#'ot/operation-of)
(def ^{:malli/schema (:malli/schema (meta #'ot/lines))} lines @#'ot/lines)


(defn- seed-all!
  "Applies the events in one transaction, a finished domain after the batch that finished it."
  {:malli/schema [:=> [:cat :map [:sequential :any]] :nil]}
  [ctx events]
  (@#'ot/seed-all! ctx (mapcat (fn [[type {:keys [position-id connection-id domain run-id traversed-at]} :as event]]
                                 (if (= ::sync/source-domain-traversed type)
                                   [[::sync/source-batch-recorded {:position-id position-id  :connection-id connection-id :domain         domain :run-id           run-id :cursor           "{}" :batch-key ""
                                                                   :refetch-ids "[]"         :finished      true          :found-listings 0      :found-warehouses 0      :found-operations 0
                                                                   :recorded-at traversed-at}]
                                    event]
                                   [event]))
                               events)))


(defn- place
  {:malli/schema [:=> [:cat :string :string] :string]}
  [conn id]
  (str conn ":" id))


(defn- opening-id
  {:malli/schema [:function [:=> [:cat :string] :string] [:=> [:cat :string :string] :string]]}
  ([item] (opening-id c item))
  ([conn item] (provenance/opening-entry-id conn item)))


(defn- sale
  "A delivered FBO posting of `quantity` of `sku` from Ozon warehouse `from` (by default 7) of the connection."
  {:malli/schema [:=> [:cat :string :string :string [:* :any]] [:tuple :qualified-keyword :map]]}
  [id sku quantity & {:keys [conn from] :or {conn c from "fbo:7"} :as fields}]
  (let [operation-id (str conn ":fbo-posting:" id)]
    [::sync/source-operation-observed
     (merge (cond-> (operation-of conn id 1) (:undated fields) (dissoc :occurred-at)) {:source-operation-id operation-id      :entity-id operation-id         :source-revision-id (str operation-id "#1") :kind "fbo-posting"
                                                                                       :from-warehouse      (place conn from) :lines     (lines sku quantity)}
            (dissoc fields :conn :from :undated))]))


(defn- warehouse
  {:malli/schema [:=> [:cat :string :string :string :string] [:tuple :qualified-keyword :map]]}
  [conn id type name]
  (let [external (place conn id)]
    [::sync/external-warehouse-observed
     {:external-warehouse-id external                    :entity-id       external :connection-id  conn  :source-id        (last (str/split id #":")) :revision 1
      :payload-hash          (apply str (repeat 64 "e")) :adapter-version "test"   :observed-at    ot/at :last-observed-at ot/at
      :source-revision-id    (str external "#1")         :name            name     :warehouse-type type  :active           true :facts "{}"}]))


(defn- geography
  "Cluster 4007 with Ozon warehouse 8, linked to nothing, and Ozon warehouse 9 in no cluster."
  {:malli/schema [:=> [:cat :string] [:vector :any]]}
  [conn]
  [(warehouse conn "ozon-cluster:4007" "ozon-cluster" "Санкт-Петербург и СЗО") (warehouse conn "fbo:8" "fbo" "СПБ_ШУШАРЫ_РФЦ")
   [::sync/external-warehouse-clustered {:external-warehouse-id (place conn "fbo:8") :cluster-id (place conn "ozon-cluster:4007")}]
   (warehouse conn "fbo:9" "fbo" "НОВЫЙ_РФЦ")])


(def readable ["stock-by-warehouse" "fbo-postings" "returns" "supplies" "removals"])


(defn- run-started
  {:malli/schema [:=> [:cat :string :string [:? [:maybe :string]]] [:tuple :qualified-keyword :map]]}
  ([conn run] (run-started conn run start))
  ([conn run opening-start]
   [::sync/marketplace-sync-started
    (cond-> {:run-id             run  :connection-id conn  :trigger   "schedule" :triggered-by (str "connector:" conn) :domains (connections/encode-domains readable)
             :starting-positions "{}" :started-at    ot/at :run-state "open"}
      opening-start (assoc :opening-start opening-start))]))


(defn- figures
  "The run's stock figures, {[sku place] present}."
  {:malli/schema [:=> [:cat :string :string :map] [:vector :any]]}
  [conn run stated]
  (vec (for [[[sku at] present] stated :let [product (place conn sku) external (place conn at)]]
         [::sync/source-stock-observed {:stock-id            (observations/stock-id product "warehouse-stock" external run) :connection-id conn :run-id run
                                        :external-product-id product :external-warehouse-id external :source "warehouse-stock" :fulfilment-type "fbo"
                                        :present             present :parts "[]" :observed-at snapshot}])))


(defn- traversed
  "The run's finished domains, the last one its stock pass."
  {:malli/schema [:=> [:cat :string :string [:sequential :string] :string] [:tuple :qualified-keyword :map]]}
  [conn run domains at]
  [::sync/source-domain-traversed {:run-id           run :connection-id conn :domain                    "stock-by-warehouse" :covered-until at :traversed-at at
                                   :position-id      (sync/position-id conn "stock-by-warehouse") :finished-domains (connections/encode-domains domains)
                                   :first-covered-at at :pass-id (str run "/stock-by-warehouse") :asked "[]"}])


(defn- completed
  {:malli/schema [:=> [:cat :string :string] [:tuple :qualified-keyword :map]]}
  [conn run]
  [::sync/marketplace-sync-completed {:run-id           run        :connection-id        conn     :unavailable-domains ""       :found-listings 0           :found-warehouses       0
                                      :found-operations 0          :completed-at         snapshot :next-sync-at        snapshot :run-state      "completed" :last-completed-sync-at snapshot
                                      :readable-domains "products" :consecutive-failures 0}])


(defn- load!
  "The connection's first load, completed: `stated` stock and `operations`."
  {:malli/schema [:=> [:cat :map :string :map [:sequential :any]] :nil]}
  [ctx conn stated operations]
  (let [run (str "R-" (subs conn 33))]
    (seed-all! ctx (concat [(run-started conn run)] operations (figures conn run stated) [(traversed conn run readable snapshot) (completed conn run)]))))


(defn- propose!
  "The opening stock processor once, with a full sweep; the number of commands."
  {:malli/schema [:=> [:cat :map] :int]}
  [{:keys [system marketplace]}]
  (reset! (:swept marketplace) nil)
  (let [found (runtime/coeffect ::openings/openings-to-propose {:bel/system system} {})]
    (doseq [request (map openings/opening-stock-intake found)]
      (runtime/execute! (merge (:scope request) {:bel/system system :bel/service ::openings/opening-stock-intake :user-id (:actor request)})
                        (:id request) {:command-id (runtime/processor-command-id ::openings/opening-stock-intake request) :input (:input request)}))
    (count found)))


(defn- openings-of
  "Pending openings that differ from nothing: [entry id lines], each line as its quantity and warehouse."
  {:malli/schema [:=> [:cat :map] :map]}
  [ctx]
  (into (sorted-map) (for [{:keys [entry-id kind lines]} (runtime/coeffect ::entries/pending ctx {}) :when (= "opening" kind)]
                       [entry-id (mapv (juxt :quantity #(or (:warehouse-id %) (:warehouse-name %))) lines)])))


(defn- save!
  "A member's save of the pending entry with `change` applied to it."
  {:malli/schema [:=> [:cat :map :string fn?] :any]}
  [ctx entry-id change]
  (let [{:keys [revision] :as entry} (some #(when (= entry-id (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))]
    (runtime/execute! ctx ::entries/save-shared-inventory-entry
                      {:command-id (str (random-uuid))
                       :input      (merge {:workspace-id ot/workspace :entry-id entry-id :expected-revision revision}
                                          (change (cond-> (select-keys entry [:kind :amends :lines]) (:occurred-at entry) (assoc :occurred-at (str (:occurred-at entry))))))})))


(defn- discard!
  {:malli/schema [:=> [:cat :map :string] :any]}
  [ctx entry-id]
  (let [revision (some #(when (= entry-id (:entry-id %)) (:revision %)) (runtime/coeffect ::entries/pending ctx {}))]
    (runtime/execute! ctx ::entries/discard-inventory-draft {:command-id (str (random-uuid)) :input {:workspace-id ot/workspace :entry-id entry-id :revision revision}})))


(defn- review
  {:malli/schema [:=> [:cat :map [:* :string]] :map]}
  [ctx & entry-ids]
  (let [pending (into {} (map (juxt :entry-id :revision)) (runtime/coeffect ::entries/pending ctx {}))]
    (runtime/read-model ctx ::acceptance/inventory-review {:selection (mapv #(hash-map :entry-id % :revision (pending %)) entry-ids) :order (vec entry-ids)})))


(defn- accept!
  {:malli/schema [:=> [:cat :map [:* :string]] :any]}
  [ctx & entry-ids]
  (let [pending (into {} (map (juxt :entry-id :revision)) (runtime/coeffect ::entries/pending ctx {}))
        found   (apply review ctx entry-ids)]
    (is (:valid? found) (pr-str (:problems found)))
    (runtime/execute! ctx ::acceptance/accept-reviewed-inventory-changes
                      {:command-id (str (random-uuid))
                       :input      {:selection     (mapv #(hash-map :entry-id % :revision (pending %)) entry-ids) :order (vec entry-ids) :workspace-id ot/workspace
                                    :acceptance-id (str "acc-" (random-uuid)) :fingerprint (:fingerprint found)}})))


(defn- stock-state
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx conn]
  (get (sync/load-rows ctx ::openings/opening-stocks [conn]) conn))


(defn- items
  {:malli/schema [:=> [:cat :map] [:map-of :string :map]]}
  [ctx]
  (openings/all-items ctx))


(defmacro ^:private with-setup
  "Runs `body` on a fresh connected workspace (`operations-test/setup!`), its map bound to `binding`."
  [binding & body]
  `(support/with-store (fn [repo# _#] (let [~binding (ot/setup! repo#)] ~@body))))


(deftest one-opening-per-item-one-line-per-cluster
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (geography c))
    (load! ctx c {["200" "fbo:7"] 10 ["200" "fbo:8"] 6} [(sale "F1" "200" "5")])
    (is (= 1 (propose! setup)))
    (let [entry (some #(when (= (opening-id "blue") (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))]
      (is (= {(opening-id "blue") [[6 "Ozon · Санкт-Петербург и СЗО"] [15 "ozon-7"]]} (openings-of ctx)))
      (is (= ["opening" "pending" 1 (sync/connector-actor c) start]
             [(:kind entry) (:status entry) (:revision entry) (:saved-by entry) (str (:occurred-at entry))]))
      (is (= ["blue" "blue"] (map :stock-item-id (:lines entry))))
      (is (= [(str (opening-id "blue") "|:ozon-cluster:4007") (str (opening-id "blue") "|:ozon-cluster:7")] (map :line-id (:lines entry)))))
    (is (= ["proposed" start "R-045" snapshot ["00000000-0000-0000-0000-00000000c045:fbo-posting:F1"]]
           ((juxt :state :start :snapshot-run :snapshot-at (comp observations/read-json :counted)) (stock-state ctx c))))
    (testing "once"
      (is (= 0 (propose! setup)))
      (seed-all! ctx (concat [(run-started c "R2") (sale "F2" "200" "3")] (figures c "R2" {["200" "fbo:7"] 7}) [(traversed c "R2" readable "2026-11-21T10:20:00Z") (completed c "R2")]))
      (is (= 0 (propose! setup)))
      (is (= [15 6] (sort > (map first (get (openings-of ctx) (opening-id "blue"))))) "a later sync changes nothing"))
    (testing "a deleted opening never returns"
      (discard! ctx (opening-id "blue"))
      (is (= 0 (propose! setup)))
      (is (= {} (openings-of ctx))))))


(declare supplied)


(deftest nothing-above-zero-needs-no-line
  (with-setup {:keys [ctx] :as setup}
    (let [supply (fn [id sku quantity] (-> (sale id sku quantity) (update 1 merge {:source-operation-id (str c ":supply:" id) :entity-id    (str c ":supply:" id) :kind "supply" :status "COMPLETED"
                                                                                   :from-warehouse      ot/seller             :to-warehouse ot/hub})))]
      (seed-all! ctx (geography c))
      (load! ctx c {["200" "fbo:7"] 8} [(supply "S1" "200" "8")])
      (is (= 1 (propose! setup)))
      (is (= {} (openings-of ctx)))
      (is (= "nothing to propose" (:state (stock-state ctx c)))))
    (with-setup {:keys [ctx] :as setup}
      (load! ctx c {} [(-> (sale "S1" "200" "5") (update 1 merge {:source-operation-id (str c ":supply:S1") :entity-id    (str c ":supply:S1") :kind "supply" :status "COMPLETED"
                                                                  :from-warehouse      ot/seller            :to-warehouse ot/hub}))])
      (propose! setup)
      (is (= {} (openings-of ctx)))
      (is (= "nothing to propose" (:state (stock-state ctx c))))
      (is (= [5] (map :units (:shortfalls (runtime/read-model ctx ::sync/sync-status-and-coverage {:connection-id c}))))
          "a line below 0 is shown, not proposed (board 45, 2026-12-22)"))
    (with-setup {:keys [ctx] :as setup}
      (testing "also when an operation makes the calculation uncertain"
        (load! ctx c {["200" "fbo:7"] 8} [(supplied "S1" "8") (sale "F1" "200" "1" :undated true)])
        (propose! setup)
        (is (= {} (openings-of ctx)))))))


(deftest only-after-a-completed-first-load
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (concat [(run-started c "R1")] (figures c "R1" {["200" "fbo:7"] 4}) [(traversed c "R1" readable snapshot)]))
    (is (= 0 (propose! setup)) "the run is open")
    (seed! ctx ::sync/marketplace-sync-failed {:run-id               "R1" :connection-id c        :failed-domain "returns" :reason           "incomplete page" :saved-positions "{}"
                                               :consecutive-failures 1    :failed-at     snapshot :run-state     "failed"  :readable-domains "products"})
    (is (= 0 (propose! setup)) "the run failed")
    (seed-all! ctx (concat [(run-started c "R2")] (figures c "R2" {["200" "fbo:7"] 5}) [(traversed c "R2" readable "2026-11-20T11:00:00Z") (completed c "R2")
                                                                                        (run-started c "R3")]
                           (figures c "R3" {["200" "fbo:7"] 1}) [(traversed c "R3" readable "2026-11-20T12:00:00Z")]))
    (is (= 1 (propose! setup)))
    (is (= {(opening-id "blue") [[5 "ozon-7"]]} (openings-of ctx)) "from the completed run, not the open one")
    (is (= "R2" (:snapshot-run (stock-state ctx c)))))
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (concat [(run-started c "R1" nil)] (figures c "R1" {["200" "fbo:7"] 4}) [(traversed c "R1" readable snapshot) (completed c "R1")]))
    (is (= 0 (propose! setup)) "a store connected before this")
    (is (nil? (stock-state ctx c)))))


(deftest a-paused-store-waits
  (with-setup {:keys [ctx] :as setup}
    (load! ctx c {["200" "fbo:7"] 4} [])
    (seed! ctx ::connections/marketplace-connection-paused {:connection-id c :reason "manager" :paused-by (str ot/member) :paused-at snapshot :sync-state "paused"})
    (is (= 0 (propose! setup)))
    (is (= {} (openings-of ctx)))))


(deftest without-access-nothing-is-calculated
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (concat [(run-started c "R1")] (figures c "R1" {["200" "fbo:7"] 4})
                           [(traversed c "R1" (remove #{"returns" "removals"} readable) snapshot) (completed c "R1")]))
    (is (= 1 (propose! setup)))
    (is (= {} (openings-of ctx)))
    (is (= ["access missing" ["returns" "removals"]] ((juxt :state (comp observations/read-json :missing-access)) (stock-state ctx c))))
    (seed-all! ctx (concat [(run-started c "R2")] (figures c "R2" {["200" "fbo:7"] 4}) [(traversed c "R2" readable "2026-11-21T10:20:00Z") (completed c "R2")]))
    (is (= 0 (propose! setup)) "access added later changes nothing")))


(defn- accepted
  "An accepted record of a member: [item warehouse quantity], of `kind`."
  {:malli/schema [:=> [:cat :string :string :string :string :int] [:vector :any]]}
  [record kind item warehouse quantity]
  (let [rid (acceptance/record-revision-id record 1) at (java.time.Instant/parse "2026-11-12T00:00:00Z")]
    [[::acceptance/inventory-changes-accepted {:acceptance-id (str "a-" rid) :actor ot/member :recorded-at at :record-count 1}]
     [::acceptance/inventory-record-accepted {:record-revision-id rid :record-id record :revision 1 :acceptance-id (str "a-" rid) :kind kind :occurred-at at
                                              :sequence           0   :cancelled false}]
     [::acceptance/inventory-record-line-accepted {:record-line-id (acceptance/record-line-id rid 0) :record-revision-id                   rid      :position 0 :stock-item-id item
                                                   :warehouse-id   warehouse (if (= "correction" kind) :counted-quantity :quantity-change) quantity}]]))


(deftest own-history-and-openings-come-first
  (testing "a member's correction on the pair, and the member's accepted opening of red on Ozon 7"
    (with-setup {:keys [ctx] :as setup}
      (seed-all! ctx (concat (geography c) (accepted "count" "correction" "blue" "ozon-7" 3)))
      (load! ctx c {["200" "fbo:7"] 10 ["200" "fbo:8"] 2 ["100" "fbo:7"] 9} [])
      (propose! setup)
      (is (= {(opening-id "blue") [[2 "Ozon · Санкт-Петербург и СЗО"]]} (openings-of ctx)))))
  (testing "a member's pending opening on the pair"
    (with-setup {:keys [ctx] :as setup}
      (runtime/execute! ctx ::entries/save-shared-inventory-entry
                        {:command-id "own" :input {:workspace-id ot/workspace :entry-id "own" :kind "opening" :occurred-at start
                                                   :lines        [{:line-id "l" :stock-item-id "blue" :warehouse-id "ozon-7" :quantity "1"}]}})
      (load! ctx c {["200" "fbo:7"] 10} [])
      (propose! setup)
      (is (= {"own" [[1 "ozon-7"]]} (openings-of ctx)))))
  (testing "a sale of this store accepted while it was loading"
    (with-setup {:keys [ctx intake! balance] :as setup}
      (seed-all! ctx [(sale "F1" "200" "7")])
      (intake!)
      (accept! ctx (provenance/import-entry-id (str c ":fbo-posting:F1")))
      (is (= -7 (balance "blue" "ozon-7")))
      (load! ctx c {["200" "fbo:7"] 10} [])
      (propose! setup)
      (is (= {(opening-id "blue") [[17 "ozon-7"]]} (openings-of ctx)))
      (accept! ctx (opening-id "blue"))
      (is (= 10 (balance "blue" "ozon-7"))))))


(defn- second-store!
  "Store 2 with blue as its listing 200."
  {:malli/schema [:=> [:cat :map] :nil]}
  [ctx]
  (ot/connect-store! ctx c2)
  (seed-all! ctx (into [[::sync/external-product-observed (@#'ot/listing-of c2 "200" "Mug blue")]] (geography c2)))
  (ot/map-listing! ctx (str c2 ":200") "blue"))


(defn- share
  {:malli/schema [:=> [:cat :map :string] :int]}
  [ctx line-id]
  (openings/shares (vals (items ctx)) line-id))


(deftest a-second-store-adds-to-the-first
  (let [first-line (str (opening-id "blue") "|:ozon-cluster:7")]
    (testing "an accepted opening is amended at its date"
      (with-setup {:keys [ctx balance] :as setup}
        (load! ctx c {["200" "fbo:7"] 15} [])
        (propose! setup)
        (accept! ctx (opening-id "blue"))
        (second-store! ctx)
        (load! ctx c2 {["200" "fbo:7"] 6 ["200" "fbo:8"] 2} [])
        (propose! setup)
        (let [amending (str "opening-correction:" (opening-id "blue") "@1")
              entry    (some #(when (= amending (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))]
          (is (= {amending [[21 "ozon-7"]] (opening-id c2 "blue") [[2 "Ozon · Санкт-Петербург и СЗО"]]} (openings-of ctx)))
          (is (= [(acceptance/record-revision-id (opening-id "blue") 1) start [first-line]] [(:amends entry) (str (:occurred-at entry)) (map :line-id (:lines entry))]))
          (is (= 21 (share ctx first-line)))
          (is (= [15 6] (map #(openings/shares [(get (items ctx) (str % "|blue"))] first-line) [c c2])) "kept apart")
          (accept! ctx amending)
          (is (= 21 (balance "blue" "ozon-7"))))))
    (testing "an unedited pending one is raised"
      (with-setup {:keys [ctx] :as setup}
        (load! ctx c {["200" "fbo:7"] 15} [])
        (propose! setup)
        (second-store! ctx)
        (load! ctx c2 {["200" "fbo:7"] 6} [])
        (propose! setup)
        (is (= {(opening-id "blue") [[21 "ozon-7"]]} (openings-of ctx)))
        (is (= 21 (share ctx first-line)))))
    (testing "an edited one stays, and a correction stops both"
      (with-setup {:keys [ctx] :as setup}
        (load! ctx c {["200" "fbo:7"] 15} [])
        (propose! setup)
        (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :quantity] "12"))
        (second-store! ctx)
        (load! ctx c2 {["200" "fbo:7"] 6} [])
        (propose! setup)
        (is (= {(opening-id "blue") [[12 "ozon-7"]]} (openings-of ctx)))
        (is (= 21 (share ctx first-line))))
      (with-setup {:keys [ctx] :as setup}
        (load! ctx c {["200" "fbo:7"] 15} [])
        (propose! setup)
        (accept! ctx (opening-id "blue"))
        (second-store! ctx)
        (seed-all! ctx (accepted "count" "correction" "blue" "ozon-7" 3))
        (load! ctx c2 {["200" "fbo:7"] 6} [])
        (propose! setup)
        (is (= {} (openings-of ctx)))))))


(deftest a-second-store-keeps-its-own-item
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (geography c))
    (load! ctx c {["100" "fbo:8"] 15} [])
    (propose! setup)
    (second-store! ctx)
    (load! ctx c2 {["200" "fbo:7"] 6} [])
    (propose! setup)
    (is (= {(opening-id "red") [[15 "Ozon · Санкт-Петербург и СЗО"]] (opening-id c2 "blue") [[6 "ozon-7"]]} (openings-of ctx)))))


(defn- teapot
  "Listing 300, unmatched, whose seller entered a cost of 350 RUB at Ozon."
  {:malli/schema [:=> [:cat] [:tuple :qualified-keyword :map]]}
  []
  [::sync/external-product-observed (assoc (@#'ot/listing "300" "Teapot") :cost "350" :cost-currency "RUB")])


(def ^:private roubles
  [::currency/workspace-currency-changed {:currency-key currency/currency-key :currency "RUB" :previous-currency "EUR" :changed-by #uuid "00000000-0000-4000-8000-000000000001"
                                          :changed-at   (java.time.Instant/parse "2026-11-01T00:00:00Z")}])


(deftest an-unmapped-opening-registers-and-links
  (with-setup {:keys [ctx intake! balance] :as setup}
    (seed-all! ctx (conj (geography c) (teapot) roubles))
    (load! ctx c {["300" "fbo:8"] 4 ["300" "fbo:9"] 3} [(sale "F1" "300" "2" :from "fbo:8")])
    (intake!)
    (propose! setup)
    (let [id       (opening-id (place c "300"))
          blockers #(:blockers (some (fn [e] (when (= id (:entry-id e)) e)) (:entries (runtime/read-model ctx ::entries/pending-entries {}))))]
      (is (= {id [[6 "Ozon · Санкт-Петербург и СЗО"] [3 "Ozon · Возвраты"]]} (openings-of ctx)))
      (is (= ["Teapot" "Teapot"] (map :product-name (:lines (some #(when (= id (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))))))
      (is (= ["350" "350"] (map :unit-cost (:lines (some #(when (= id (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))))) "the cost the seller entered at Ozon")
      (is (= [] (blockers)))
      (testing "a cleared known cost blocks it"
        (save! ctx id #(update % :lines (partial mapv (fn [l] (dissoc l :unit-cost)))))
        (is (= 2 (count (filter #(= :unit-cost-missing (:code %)) (blockers))))))
      (save! ctx id #(update % :lines (partial mapv (fn [l] (assoc l :unit-cost "350")))))
      (accept! ctx id)
      (let [mapping   (first (filter #(= (place c "300") (:external-product-id %)) (records/all-records ctx :tover.marketplace.products.model/product-mappings :external-product-id)))
            warehouse (first (filter #(= "Ozon · Санкт-Петербург и СЗО" (:name %)) (records/all-records ctx :tover.catalogues.warehouses.model/warehouses :warehouse-id)))
            linked    (into {} (map (juxt :external-warehouse-id :warehouse-id)) (records/all-records ctx :tover.marketplace.warehouses.model/warehouse-mappings :external-warehouse-id))]
        (is (= "confirmed" (:state mapping)))
        (is (= (:warehouse-id warehouse) (linked (place c "ozon-cluster:4007"))))
        (is (= "Ozon · Возвраты" (:name (some (fn [w] (when (= (linked (provenance/returns-place c)) (:warehouse-id w)) w))
                                              (records/all-records ctx :tover.catalogues.warehouses.model/warehouses :warehouse-id)))))
        (is (not (contains? linked (place c "fbo:9"))) "a warehouse of no cluster links nothing")
        (intake!)
        (accept! ctx (provenance/import-entry-id (str c ":fbo-posting:F1")))
        (is (= 4 (balance (:stock-item-id mapping) (:warehouse-id warehouse))) "its sale uses both links")))))


(deftest the-cost-is-tovers-average-first
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (conj (geography c) roubles [::sync/external-product-observed (assoc (@#'ot/listing "200" "Mug blue") :revision 2 :source-revision-id (str c ":200#2") :cost "999" :cost-currency "RUB")]))
    (load! ctx c {["200" "fbo:7"] 1} [])
    (propose! setup)
    (is (= ["350"] (map :unit-cost (:lines (some #(when (= (opening-id "blue") (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))))))))


(deftest its-lines-show-their-ozon-listing
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (conj (geography c) (teapot)))
    (load! ctx c {["200" "fbo:7"] 1 ["300" "fbo:8"] 4} [])
    (propose! setup)
    (let [listings (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [(opening-id "blue") (opening-id (place c "300"))]}))]
      (is (= {(str (opening-id "blue") "|:ozon-cluster:7") ["200" "Mug blue"] (str (opening-id (place c "300")) "|:ozon-cluster:4007") ["300" "Teapot"]}
             (update-vals listings (juxt :sku :name)))))))


(deftest a-taken-variant-with-another-article-blocks-it
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (conj (geography c) (teapot)))
    (load! ctx c {["300" "fbo:8"] 4} [])
    (propose! setup)
    (save! ctx (opening-id (place c "300")) #(update % :lines (partial mapv (fn [l] (-> (dissoc l :product-name) (assoc :product-id "mug" :variant-label "red" :article "OTHER" :unit-cost "1"))))))
    (is (some #{:variant-article-differs} (map :code (:problems (review ctx (opening-id (place c "300")))))))))


(defn- supplied
  "A completed supply of blue to Ozon 7's cluster, `quantity` nil when Ozon did not state it."
  {:malli/schema [:=> [:cat :string [:maybe :string] [:* :any]] [:tuple :qualified-keyword :map]]}
  [id quantity & {:as fields}]
  (let [source (str c ":supply:" id)]
    (update (sale id "200" (or quantity "1")) 1 merge
            {:source-operation-id source :entity-id source :source-revision-id (str source "#1") :kind "supply" :status "COMPLETED" :from-warehouse ot/seller :to-warehouse ot/hub}
            (when-not quantity
              {:lines   (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "200"}]}])
               :missing (observations/write-json ["line quantity"])})
            fields)))


(def supply-entry (provenance/import-entry-id (str c ":supply:S1")))


(defn- reasons
  {:malli/schema [:=> [:cat :map] [:sequential :string]]}
  [ctx]
  (map :reason (:reasons (get (items ctx) (str c "|blue")))))


(defn- enter!
  "The member enters `quantity` in the supply and the processor runs."
  {:malli/schema [:=> [:cat :map :string] :int]}
  [{:keys [ctx] :as setup} quantity]
  (save! ctx supply-entry #(assoc-in % [:lines 0 :quantity] quantity))
  (propose! setup))


(defn- unfinished!
  "Current 10, sold 5 and a supply without a quantity: 15 proposed, to check."
  {:malli/schema [:=> [:cat :map [:* :any]] :any]}
  [{:keys [ctx intake!] :as setup} & operations]
  (load! ctx c {["200" "fbo:7"] 10} (into [(sale "F1" "200" "5") (supplied "S1" nil)] operations))
  (intake!)
  (propose! setup)
  (is (= {(opening-id "blue") [[15 "ozon-7"]]} (openings-of ctx))))


(deftest an-entered-quantity-completes-the-opening
  (with-setup {:keys [ctx] :as setup}
    (unfinished! setup)
    (is (= ["missing quantity"] (reasons ctx)))
    (is (= 0 (propose! setup)) "nothing entered yet")
    (is (= 1 (enter! setup "8")))
    (is (= {(opening-id "blue") [[7 "ozon-7"]]} (openings-of ctx)))
    (is (= [] (reasons ctx)))
    (is (= [1 2] (sort (map :revision (filter #(= (str c "|blue") (:opening-item-id %)) (records/all-records ctx ::openings/opening-item-revisions :opening-item-revision-id)))))
        "the earlier calculation is kept")
    (is (= 0 (propose! setup)) "once"))
  (testing "Ozon states it later"
    (with-setup {:keys [ctx] :as setup}
      (unfinished! setup)
      (seed-all! ctx [(supplied "S1" "8" :revision 2 :source-revision-id (str c ":supply:S1#2"))])
      (is (= 1 (propose! setup)))
      (is (= {(opening-id "blue") [[7 "ozon-7"]]} (openings-of ctx))))))


(deftest a-time-outside-the-window-only-clears-the-reason
  (doseq [at ["2026-10-01T10:00:00Z" "2026-11-20T11:00:00Z"]]
    (with-setup {:keys [ctx intake!] :as setup}
      (load! ctx c {["200" "fbo:7"] 10} [(sale "F1" "200" "5" :undated true :missing (observations/write-json ["actual time"]))])
      (intake!)
      (propose! setup)
      (is (= ["missing time"] (reasons ctx)))
      (save! ctx (provenance/import-entry-id (str c ":fbo-posting:F1")) #(assoc % :occurred-at at))
      (is (= 1 (propose! setup)))
      (is (= {(opening-id "blue") [[10 "ozon-7"]]} (openings-of ctx)))
      (is (= [] (reasons ctx))))))


(deftest an-accepted-opening-gets-a-correction
  (with-setup {:keys [ctx balance] :as setup}
    (unfinished! setup (supplied "S2" nil))
    (accept! ctx (opening-id "blue"))
    (enter! setup "8")
    (let [amending (str "opening-correction:" (opening-id "blue") "@1")]
      (is (= {amending [[7 "ozon-7"]]} (openings-of ctx)))
      (is (= 15 (balance "blue" "ozon-7")) "history waits for a member")
      (is (= ["missing quantity"] (reasons ctx)) "the other supply's reason stays")
      (save! ctx (provenance/import-entry-id (str c ":supply:S2")) #(assoc-in % [:lines 0 :quantity] "3"))
      (propose! setup)
      (is (= {amending [[4 "ozon-7"]]} (openings-of ctx)) "the pending correction is updated")
      (accept! ctx amending)
      (is (= 4 (balance "blue" "ozon-7"))))))


(deftest the-members-opening-stays
  (testing "edited"
    (with-setup {:keys [ctx] :as setup}
      (unfinished! setup)
      (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :quantity] "12"))
      (enter! setup "8")
      (is (= {(opening-id "blue") [[12 "ozon-7"]]} (openings-of ctx)))
      (is (= 7 (share ctx (str (opening-id "blue") "|:ozon-cluster:7"))))))
  (testing "deleted"
    (with-setup {:keys [ctx] :as setup}
      (unfinished! setup)
      (discard! ctx (opening-id "blue"))
      (enter! setup "8")
      (is (= {} (openings-of ctx))))))


(deftest a-line-appears-once-there-is-stock-for-it
  (with-setup {:keys [ctx intake!] :as setup}
    (load! ctx c {} [(sale "F1" "200" "5" :undated true :missing (observations/write-json ["actual time"]))])
    (intake!)
    (propose! setup)
    (is (= {} (openings-of ctx)) "no known place holds it")
    (save! ctx (provenance/import-entry-id (str c ":fbo-posting:F1")) #(assoc % :occurred-at "2026-11-10T10:00:00Z"))
    (propose! setup)
    (is (= {(opening-id "blue") [[5 "ozon-7"]]} (openings-of ctx)))))


(deftest a-recalculation-keeps-the-other-stores-part
  (with-setup {:keys [ctx] :as setup}
    (unfinished! setup)
    (second-store! ctx)
    (load! ctx c2 {["200" "fbo:7"] 6} [])
    (propose! setup)
    (is (= {(opening-id "blue") [[21 "ozon-7"]]} (openings-of ctx)))
    (enter! setup "8")
    (is (= {(opening-id "blue") [[13 "ozon-7"]]} (openings-of ctx)))))


(deftest an-unmapped-item-is-completed-after-it-was-registered
  (with-setup {:keys [ctx intake! balance] :as setup}
    (seed-all! ctx [(teapot)])
    (load! ctx c {["300" "fbo:7"] 10} [(supplied "S1" nil :lines (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "300"}]}]))])
    (intake!)
    (propose! setup)
    (save! ctx (opening-id (place c "300")) #(assoc-in % [:lines 0 :unit-cost] "350"))
    (accept! ctx (opening-id (place c "300")))
    (enter! setup "8")
    (is (= [[[2 "ozon-7"]]] (vals (openings-of ctx))))))


(defn- calculations
  {:malli/schema [:=> [:cat :map [:* :string]] :map]}
  [ctx & entry-ids]
  (runtime/read-model ctx ::openings/pending-opening-calculations {:entry-ids (vec entry-ids)}))


(deftest a-line-says-how-it-was-calculated
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (geography c))
    (unfinished! setup)
    (let [line-id (str (opening-id "blue") "|:ozon-cluster:7")
          sold    (provenance/import-entry-id (str c ":fbo-posting:F1"))
          read    #(calculations ctx (opening-id "blue") sold supply-entry)]
      (is (= {:lines   {line-id {:terms   {:current 10 :sold 5 :removed 0 :returned 0 :supplied 0}    :opening 15
                                 :reasons [{:reason "missing quantity" :source (str c ":supply:S1")}]}}
              :counted [sold]}
             (read)))
      (enter! setup "8")
      (is (= {:terms {:current 10 :sold 5 :removed 0 :returned 0 :supplied 8} :opening 7 :reasons []} (get-in (read) [:lines line-id])))
      (is (= [sold supply-entry] (:counted (read))) "the completed supply counts now")
      (testing "two stores in one line"
        (second-store! ctx)
        (load! ctx c2 {["200" "fbo:7"] 6} [])
        (propose! setup)
        (is (= {:terms {:current 16 :sold 5 :removed 0 :returned 0 :supplied 8} :opening 13 :reasons []} (get-in (read) [:lines line-id]))))))
  (testing "units in a pickup point are one line of the returns warehouse"
    (with-setup {:keys [ctx] :as setup}
      (seed-all! ctx (geography c))
      (load! ctx c {["200" "fbo:9"] 3} [(supplied "S1" "5")])
      (propose! setup)
      (is (= {(opening-id "blue") [[3 "Ozon · Возвраты"]]} (openings-of ctx)))
      (is (= {(str (opening-id "blue") "|:ozon-returns:returns") {:opening 3 :reasons [] :terms {:current 3 :sold 0 :removed 0 :returned 0 :supplied 0}}}
             (:lines (calculations ctx (opening-id "blue"))))))))


;; One-time recalculation (board, 2026-12-17)


(defn- earlier!
  "What an earlier version proposed for `blue` and left behind: 92 in cluster 7, as it did not count the disputed supply,
  and, when `apart?`, 3 without a warehouse in pickup point 9. The snapshot's figures expired since."
  {:malli/schema [:=> [:cat :map :boolean [:* :any]] :any]}
  [{:keys [ctx]} apart? & operations]
  (let [line  (fn [at terms] (merge {:place   (place c at) :clustered? (str/includes? at "cluster") :current 0 :sold 0 :removed 0 :returned 0 :supplied 0
                                     :line-id (str (opening-id "blue") "|:" at)} terms))
        lines (cond-> [(line "ozon-cluster:7" {:current 91 :sold 1})] apart? (conj (line "fbo:9" {:current 3})))]
    (seed-all! ctx (geography c))
    (load! ctx c {} (into [(sale "F1" "200" "1") (supplied "S1" "92" :status "REPORT_REJECTED")] operations))
    (seed-all! ctx
               (concat [[::openings/ozon-opening-stock-proposed {:connection-id c :start start :snapshot-run "R-045" :snapshot-at snapshot :state "proposed" :missing-access "[]"
                                                                 :counted       (observations/write-json [(str c ":fbo-posting:F1")]) :proposed-at snapshot}]
                        [::openings/ozon-opening-item-calculated {:opening-item-id (str c "|blue") :opening-item-revision-id (str c "|blue#1") :connection-id c :revision 1 :calculated-at snapshot
                                                                  :calculation     (observations/write-json {:item "blue" :stock-item-id "blue" :line {:stock-item-id "blue"} :reasons [] :lines lines})}]
                        [::entries/shared-inventory-entry-saved {:entry-id    (opening-id "blue")             :kind "opening" :status "pending" :revision 1 :saved-by (sync/connector-actor c)
                                                                 :occurred-at (java.time.Instant/parse start)}]]
                       (map (juxt :type :data)
                            (entries/line-events (opening-id "blue") []
                                                 (cond-> [{:line-id (str (opening-id "blue") "|:ozon-cluster:7") :stock-item-id "blue" :quantity 92 :warehouse-id "ozon-7"}]
                                                   apart? (conj {:line-id (str (opening-id "blue") "|:fbo:9") :stock-item-id "blue" :quantity 3}))))))))


(deftest an-earlier-calculation-is-made-again-once
  (with-setup {:keys [ctx] :as setup}
    (earlier! setup true)
    (is (= 1 (propose! setup)))
    (is (= {(opening-id "blue") [[3 "Ozon · Возвраты"]]} (openings-of ctx)) "the false 92 is gone, the line without a warehouse has one")
    (is (= ["proposed" 3 start "R-045" #{(str c ":fbo-posting:F1") (str c ":supply:S1")}]
           ((juxt :state :rules :start :snapshot-run (comp set observations/read-json :counted)) (stock-state ctx c))))
    (is (= 0 (propose! setup)) "once"))
  (testing "an opening without lines goes, and returns when there is stock for it"
    (with-setup {:keys [ctx] :as setup}
      (earlier! setup false (sale "F2" "200" "4" :undated true :missing (observations/write-json ["actual time"])))
      (propose! setup)
      (is (= {} (openings-of ctx)))
      (is (= "nothing to propose" (:state (stock-state ctx c))))
      (seed-all! ctx [(sale "F2" "200" "4" :revision 2 :source-revision-id (str c ":fbo-posting:F2#2"))])
      (is (= 1 (propose! setup)))
      (is (= {(opening-id "blue") [[4 "ozon-7"]]} (openings-of ctx)))
      (is (= 3 (:revision (some #(when (= (opening-id "blue") (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))))))))


(defn- came-back
  "An FBO return of `quantity` of `sku` Ozon received on the 10th in a place it did not name."
  {:malli/schema [:=> [:cat :string :string :string [:* :any]] [:tuple :qualified-keyword :map]]}
  [id sku quantity & {:as fields}]
  (let [operation-id (place c (str "return:" id))]
    [::sync/source-operation-observed
     (merge (dissoc (operation-of c id 1) :from-warehouse)
            {:source-operation-id operation-id :entity-id operation-id         :source-revision-id (str operation-id "#1") :kind "return" :status "ReturnedToOzon" :return-schema "fbo"
             :refetch-key         id           :lines     (lines sku quantity)}
            fields)]))


(defn- covers-of
  "The pending covering moves: {entry id [time from to quantity]}."
  {:malli/schema [:=> [:cat :map] :map]}
  [ctx]
  (into {} (for [{:keys [entry-id kind occurred-at lines] :as entry} (runtime/coeffect ::entries/pending ctx {})
                 :when (and (= "transfer" kind) (provenance/return-cover-id? entry-id))]
             [entry-id [(str occurred-at) (or (:from-warehouse-id entry) (:from-warehouse-name entry)) (or (:to-warehouse-id entry) (:to-warehouse-name entry)) (mapv :quantity lines)]])))


(deftest an-unplaced-return-is-moved-to-the-cluster-with-a-surplus
  (let [cover  (provenance/return-cover-id c "blue" (place c "return:R1") (place c "ozon-cluster:7"))
        return (provenance/import-entry-id (place c "return:R1"))]
    (with-setup {:keys [ctx intake! balance] :as setup}
      (seed-all! ctx (geography c))
      (load! ctx c {["200" "fbo:7"] 3} [(came-back "R1" "200" "1")])
      (intake!)
      (propose! setup)
      (is (= {(opening-id "blue") [[2 "ozon-7"]]} (openings-of ctx)))
      (is (= {cover ["2026-11-10T09:00:01Z" "Ozon · Возвраты" "ozon-7" [1]]} (covers-of ctx)))
      (is (= ["200"] (map :sku (vals (:lines (runtime/read-model ctx ::operations/pending-import-listings {:entry-ids [cover]}))))))
      (testing "accepting all ends at Ozon's stock"
        (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :unit-cost] "1"))
        (accept! ctx (opening-id "blue") return cover)
        (is (= 3 (balance "blue" "ozon-7")))
        (let [returned (some #(when (= "Ozon · Возвраты" (:name %)) (:warehouse-id %)) (records/all-records ctx :tover.catalogues.warehouses.model/warehouses :warehouse-id))]
          (is (= 0 (balance "blue" returned)))))
      (is (= [0 {}] [(propose! setup) (covers-of ctx)]) "once"))
    (testing "a deleted one is not proposed again"
      (with-setup {:keys [ctx] :as setup}
        (seed-all! ctx (geography c))
        (load! ctx c {["200" "fbo:7"] 3} [(came-back "R1" "200" "1")])
        (propose! setup)
        (discard! ctx cover)
        (is (= [0 {}] [(propose! setup) (covers-of ctx)]))))
    (testing "an unlinked listing in an unlinked cluster is named, and linked when accepted"
      (with-setup {:keys [ctx intake!] :as setup}
        (seed-all! ctx (conj (geography c) (teapot) roubles))
        (load! ctx c {["300" "fbo:8"] 1} [(came-back "R1" "300" "1")])
        (intake!)
        (propose! setup)
        (let [id (provenance/return-cover-id c (place c "300") (place c "return:R1") (place c "ozon-cluster:4007"))]
          (is (= {} (openings-of ctx)))
          (is (= "proposed" (:state (stock-state ctx c))))
          (is (= {id ["2026-11-10T09:00:01Z" "Ozon · Возвраты" "Ozon · Санкт-Петербург и СЗО" [1]]} (covers-of ctx)))
          (accept! ctx return id)
          (is (= #{(place c "ozon-cluster:4007") (provenance/returns-place c)}
                 (into #{} (comp (filter #(= "confirmed" (:state %))) (map :external-warehouse-id) (filter #{(place c "ozon-cluster:4007") (provenance/returns-place c)}))
                       (records/all-records ctx :tover.marketplace.warehouses.model/warehouse-mappings :external-warehouse-id)))))))))


(deftest a-renewal-waits-for-the-places-of-returns
  (with-setup {:keys [ctx] :as setup}
    (earlier! setup false (came-back "R1" "200" "1"))
    (is (= 0 (propose! setup)) "the return was read by an earlier adapter")
    (is (= {(opening-id "blue") [[92 "ozon-7"]]} (openings-of ctx)))
    (seed-all! ctx [(came-back "R1" "200" "1" :revision 2 :source-revision-id (str (place c "return:R1") "#2") :adapter-version ozon/adapter-version :return-place "СПБ_ШУШАРЫ_РФЦ_ВОЗВРАТЫ")])
    (is (= 1 (propose! setup)))
    (is (= [{} {}] [(openings-of ctx) (covers-of ctx)]) "the return lies in its own cluster")))


(deftest a-renewal-covers-only-untouched-openings
  (let [back   (came-back "R1" "200" "1" :adapter-version ozon/adapter-version)
        ;; Ozon held 91 after a sale of 1: a supply of 90 leaves 2 unexplained.
        supply (supplied "S1" "90" :status "REPORT_REJECTED" :revision 2 :source-revision-id (str c ":supply:S1#2"))]
    (doseq [[decision change! opening covers] [["none" (fn [_]) {(opening-id "blue") [[1 "ozon-7"]]} 1]
                                               ["edited" (fn [ctx] (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :quantity] "50"))) {(opening-id "blue") [[50 "ozon-7"]]} 0]
                                               ["deleted" (fn [ctx] (discard! ctx (opening-id "blue"))) {} 0]]]
      (testing decision
        (with-setup {:keys [ctx] :as setup}
          (earlier! setup false back supply)
          (change! ctx)
          (is (= 1 (propose! setup)))
          (is (= [opening covers] [(openings-of ctx) (count (covers-of ctx))])))))))


(deftest a-renewed-calculation-leaves-members-decisions
  (testing "edited"
    (with-setup {:keys [ctx] :as setup}
      (earlier! setup false)
      (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :quantity] "50"))
      (propose! setup)
      (is (= {(opening-id "blue") [[50 "ozon-7"]]} (openings-of ctx)))))
  (testing "deleted"
    (with-setup {:keys [ctx] :as setup}
      (earlier! setup true)
      (discard! ctx (opening-id "blue"))
      (propose! setup)
      (is (= {} (openings-of ctx)))))
  (testing "accepted"
    (with-setup {:keys [ctx balance] :as setup}
      (earlier! setup false)
      (save! ctx (opening-id "blue") #(assoc-in % [:lines 0 :unit-cost] "1"))
      (accept! ctx (opening-id "blue"))
      (is (= 1 (propose! setup)))
      (is (= {} (openings-of ctx)))
      (is (= 92 (balance "blue" "ozon-7"))))))


(defn- readiness
  "What Sync Status and Coverage says about the opening stock of `conn`."
  {:malli/schema [:function [:=> [:cat :map] :map] [:=> [:cat :map :string] :map]]}
  ([ctx] (readiness ctx c))
  ([ctx conn] (select-keys (runtime/read-model ctx ::sync/sync-status-and-coverage {:connection-id conn}) [:opening-stock :openings-pending :missing-access])))


(deftest the-sync-status-says-when-openings-are-ready
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx [(run-started c "R1" nil)])
    (is (= {} (readiness ctx)) "a store connected before this"))
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx [(run-started c "R1")])
    (is (= {:opening-stock "loading"} (readiness ctx)))
    (seed! ctx ::sync/marketplace-sync-failed {:run-id               "R1" :connection-id c        :failed-domain "returns" :reason           "incomplete page" :saved-positions "{}"
                                               :consecutive-failures 1    :failed-at     snapshot :run-state     "failed"  :readable-domains "products"})
    (is (= {:opening-stock "loading"} (readiness ctx)) "a failed first run is tried again")
    (second-store! ctx)
    (load! ctx c {["200" "fbo:7"] 4 ["300" "fbo:7"] 2} [])
    (propose! setup)
    (is (= {:opening-stock "proposed" :openings-pending 2} (readiness ctx)))
    (is (= {} (readiness ctx c2)) "each store on its own")
    (accept! ctx (opening-id "blue"))
    (is (= {:opening-stock "proposed" :openings-pending 1} (readiness ctx)))
    (discard! ctx (opening-id (place c "300")))
    (is (= {:opening-stock "proposed" :openings-pending 0} (readiness ctx))))
  (with-setup {:keys [ctx] :as setup}
    (load! ctx c {["200" "fbo:7"] 0} [])
    (propose! setup)
    (is (= {:opening-stock "nothing to propose" :openings-pending 0} (readiness ctx))))
  (with-setup {:keys [ctx] :as setup}
    (seed-all! ctx (concat [(run-started c "R1")] (figures c "R1" {["200" "fbo:7"] 4})
                           [(traversed c "R1" (remove #{"returns" "removals"} readable) snapshot) (completed c "R1")]))
    (propose! setup)
    (is (= {:opening-stock "access missing" :openings-pending 0 :missing-access ["returns" "removals"]} (readiness ctx)))))


(deftest a-large-store-is-proposed-at-once
  (with-setup {:keys [ctx] :as setup}
    (let [skus (map str (range 10000 13000))]
      (seed-all! ctx (into (geography c) [(warehouse c "ozon-cluster:4008" "ozon-cluster" "Казань") (warehouse c "fbo:10" "fbo" "КАЗАНЬ_РФЦ")
                                          [::sync/external-warehouse-clustered {:external-warehouse-id (place c "fbo:10") :cluster-id (place c "ozon-cluster:4008")}]]))
      (seed-all! ctx (for [sku skus] [::sync/external-product-observed (@#'ot/listing sku (str "Listing " sku))]))
      (load! ctx c (into {} (for [sku skus at ["fbo:7" "fbo:8" "fbo:10"]] [[sku at] 3])) [])
      (let [from (System/nanoTime)]
        (is (= 1 (propose! setup)))
        (let [seconds (/ (- (System/nanoTime) from) 1e9)]
          (is (< seconds 60))))
      (is (= 3000 (count (openings-of ctx)))))))
