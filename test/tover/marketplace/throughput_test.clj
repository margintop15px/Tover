(ns tover.marketplace.throughput-test
  "How much background work Tover does per second: marketplace operation intake alone, next to other clients and side
  by side, and what an idle round costs. Timing runs, skipped by the default suite:
  `clojure -M:dev:test --profile :perf --focus tover.marketplace.throughput-test`. They print their figures and check
  only that the work was done. The suite is instrumented, so compare runs with each other only."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [bel.store :as store]
    [clojure.test :refer [deftest is use-fixtures]]
    [tover.catalogues.records :as records]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.operations-test :as operations-test]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.support :as support]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model 'tover.inventory.stock-items.model
                          'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.marketplace.connections.model 'tover.marketplace.sync.model 'tover.marketplace.products.model
                          'tover.marketplace.products.guard 'tover.marketplace.warehouses.model 'tover.marketplace.provenance
                          'tover.marketplace.operations.model 'tover.workspaces.currency.model])
    (f))
  guard-test/unit-authority)


(defn seed-client!
  "Client number `n` of `system`: its own workspace with one connected Ozon account, two linked listings, `warehouses`
  Ozon warehouses and `operations` delivered postings waiting for intake."
  {:malli/schema [:=> [:cat :map :int [:map [:operations :int] [:warehouses :int]]] [:map [:ctx :map] [:connection-id :string]]]}
  [system n {:keys [operations warehouses]}]
  (let [workspace (java.util.UUID. 0 (+ 4096 n))
        conn      (str (java.util.UUID. 1 (+ 4096 n)))
        member    operations-test/member
        at        operations-test/at
        ctx       (runtime/prepare-context {:bel/system  system :workspace-id workspace :user-id member
                                            :memberships [{:workspace-id workspace :role :member}]})
        hash      (apply str (repeat 64 "a"))
        observed  (fn [id source-id]
                    {:entity-id   id :connection-id    conn :source-id          source-id     :revision 1 :payload-hash hash :adapter-version "test"
                     :observed-at at :last-observed-at at   :source-revision-id (str id "#1")})
        external  (fn [source-id]
                    (let [id (str conn ":fbs:" source-id)]
                      [::sync/external-warehouse-observed
                       (assoc (observed id source-id) :external-warehouse-id id :name (str "Warehouse " source-id) :warehouse-type "fbs"
                              :active true :facts (observations/write-json {}))]))
        listing   (fn [sku]
                    (let [id (str conn ":" sku)]
                      [::sync/external-product-observed
                       (assoc (observed id sku) :external-product-id id :name (str "Mug " sku) :archived false
                              :identifiers (observations/write-json [{:type "sku" :value sku :active true}])
                              :facts (observations/write-json {:base {:name (str "Mug " sku)}}))]))
        posting   (fn [i]
                    (let [source-id (format "S%05d" i)
                          id        (str conn ":fbs-posting:" source-id)]
                      [::sync/source-operation-observed
                       (assoc (observed id source-id) :source-operation-id id :kind "fbs-posting" :status "delivered" :terminal true
                              :occurred-at "2026-11-10T09:00:00Z" :from-warehouse (str conn ":fbs:0") :complete true
                              :facts (observations/write-json {})
                              :lines (observations/write-json [{:line-key    "1" :quantity "1"
                                                                :identifiers [{:type "sku" :value (if (even? i) "100" "200")}]}]))]))
        events    (concat
                    [[::connections/marketplace-account-connected
                      {:connection-id     conn     :workspace-id     (str workspace) :provider         "ozon"     :provider-account-id (str n)  :account-label "Shop"
                       :secret-ref        "secret" :account-currency "RUB"           :readable-domains "products" :sync-state          "active"
                       :credentials-state "valid"  :connected-by     (str member)    :connected-at     at}]
                     [:tover.catalogues.products.model/product-registered {:product-id "mug" :name "Mug" :status "active" :revision 1}]
                     [:tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id "home" :name "Home" :status "active" :revision 1}]]
                    (for [item ["red" "blue"]]
                      [:tover.inventory.stock-items.model/stock-item-registered
                       {:stock-item-id item :product-id "mug" :variant-label item :unit "pcs" :condition "regular" :status "active" :revision 1}])
                    (map listing ["100" "200"])
                    (map (comp external str) (range warehouses))
                    (map posting (range operations)))]
    (store/with-store (assoc ctx :bel/definitions (bel/operations)) :catalogue :serializable
      (fn [tx] (doseq [[type data] events] (runtime/apply-event! tx {:type type :data data}))))
    (operations-test/map-listing! ctx (str conn ":100") "red")
    (operations-test/map-listing! ctx (str conn ":200") "blue")
    {:ctx ctx :connection-id conn}))


(defn- new-system
  {:malli/schema [:=> [:cat :any] :map]}
  [repo]
  (support/bel-system {:repo repo :marketplace {:dirty (atom {}) :swept (atom nil)}}))


(defn- mark!
  {:malli/schema [:=> [:cat :map :string] :any]}
  [system connection-id]
  (runtime/effect! ::sync/mark-dirty {:resources (:resources system)} {:connection-id connection-id}))


(defn- intake-requests
  "What one intake round asks for, for the marked connections only."
  {:malli/schema [:=> [:cat :map] [:vector :map]]}
  [system]
  (mapv operations/marketplace-operation-intake (runtime/coeffect ::operations/operations-to-propose {:bel/system system} {})))


(defn- run!*
  "Runs one request as `runtime/run-processors!` does."
  {:malli/schema [:=> [:cat :map :map] :any]}
  [system request]
  (runtime/retrying 3 #(runtime/execute! (merge (:scope request) {:bel/system system           :bel/service ::operations/marketplace-operation-intake
                                                                  :user-id    (:actor request)})
                                         (:id request)
                                         {:command-id (runtime/processor-command-id ::operations/marketplace-operation-intake request)
                                          :input      (:input request)})))


(defn- timed
  "[milliseconds result] of `(f)`."
  {:malli/schema [:=> [:cat [:fn fn?]] [:tuple :double :any]]}
  [f]
  (let [start (System/nanoTime) result (f)] [(/ (- (System/nanoTime) start) 1e6) result]))


(defn- proposed
  {:malli/schema [:=> [:cat :map] :int]}
  [ctx]
  (count (filter (comp provenance/import-entry-id? :entry-id) (records/all-records ctx ::entries/entries :entry-id))))


(defn- swept!
  "The first round after a start looks at every connection; run it early, so later ones read only what is marked."
  {:malli/schema [:=> [:cat :map] :any]}
  [system]
  (intake-requests system))


(deftest ^:perf one-client-alone-and-next-to-nine
  (support/with-store
    (fn [repo _]
      (let [system (new-system repo)
            size   {:operations 100 :warehouses 1350}
            import (fn [n]
                     (let [{:keys [ctx connection-id]} (seed-client! system n size)
                           _ (mark! system connection-id)
                           [find-ms found]             (timed #(intake-requests system))
                           ;; A round may also look at a few other clients.
                           requests                    (filter #(= connection-id (get-in % [:input :connection-id])) found)
                           [ms _] (timed #(run! (partial run!* system) requests))]
                       (is (= 100 (proposed ctx)))
                       [find-ms (/ ms 100)]))]
        (swept! system)
        (import 0)
        (let [[find-ms ms] (import 1)]
          (println (format "intake, 1 other client: %.1f ms per operation, %.0f ms to find the work" ms find-ms)))
        (doseq [n (range 2 10)] (seed-client! system n (assoc size :operations 600)))
        (swept! system)
        (let [[find-ms ms] (import 10)]
          (println (format "intake, 10 other clients: %.1f ms per operation, %.0f ms to find the work" ms find-ms)))))))


(deftest ^:perf clients-side-by-side
  (doseq [clients [1 2 4]]
    (support/with-store
      (fn [repo _]
        (let [system   (new-system repo)
              _        (swept! system)
              seeded   (mapv #(seed-client! system % {:operations 200 :warehouses 1350}) (range clients))
              requests (mapv (fn [{:keys [connection-id]}] (mark! system connection-id)
                               (filterv #(= connection-id (get-in % [:input :connection-id])) (intake-requests system))) seeded)
              failures (atom [])
              [ms _]   (timed #(run! deref (mapv (fn [requests]
                                                   (future (doseq [request requests]
                                                             (try (run!* system request)
                                                                  (catch Exception error (swap! failures conj (or (ex-data error) error)))))))
                                                 requests)))]
          (is (= [] @failures))
          (println (format "%d clients at once: %.1f operations/s" clients (/ (reduce + (map (comp proposed :ctx) seeded)) (/ ms 1000)))))))))


(deftest ^:perf idle-round-of-100-connections
  (support/with-store
    (fn [repo _]
      (let [system (new-system repo)]
        (doseq [n (range 100)] (seed-client! system n {:operations 0 :warehouses 100}))
        (let [[first-ms _]    (timed #(intake-requests system))
              [idle-ms found] (timed #(intake-requests system))
              [rows-ms rows]  (timed #(sync/connection-rows system))]
          (is (= [] found))
          (is (= 100 (count rows)))
          (println (format "intake over 100 connections: %.0f ms for a round of 10, %.0f ms with a backlog of 80; %.0f ms to read the connections"
                           first-ms idle-ms rows-ms)))))))
