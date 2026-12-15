(ns tover.marketplace.warehouses.clusters-migration-test
  "Board 45 · Move accepted Ozon stock into clusters, Link a warehouse to its cluster and Accept the cluster
  migration: the plan of the one-off migration, then the migration against a store."
  (:require
    [bel.runtime :as runtime]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.moves-test :as moves-test]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.warehouses.clusters-migration :as migration]
    [tover.marketplace.warehouses.model :as warehouses]
    [tover.support :as support]))


(use-fixtures :each (clojure.test/join-fixtures (:clojure.test/each-fixtures (meta (find-ns 'tover.marketplace.moves-test)))))


(def c "c1")
(def msk (str c ":ozon-cluster:4039"))
(def spb (str c ":ozon-cluster:4007"))


(defn- fbo
  {:malli/schema [:=> [:cat :string [:maybe :string]] :map]}
  [n cluster]
  (cond-> {:external-warehouse-id (str c ":fbo:" n) :connection-id c :warehouse-type "fbo" :name n}
    cluster (assoc :cluster-id cluster)))


(defn- mapped
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [external type warehouse]
  {:external-warehouse-id external :connection-id c :warehouse-type type :warehouse-id warehouse :state "confirmed"})


(def facts
  "Хоругвино (7 red, 2 blue) and Десеновское (3 red) both lie in the Moscow cluster, unlinked."
  {:connection-id       c
   :external-warehouses (into {} (map (juxt :external-warehouse-id identity))
                              [{:external-warehouse-id msk :connection-id c :warehouse-type "ozon-cluster" :name "Москва, МО и Дальние регионы"}
                               {:external-warehouse-id spb :connection-id c :warehouse-type "ozon-cluster" :name "Санкт-Петербург и СЗО"}
                               (fbo "1" msk) (fbo "2" msk) (fbo "3" spb) (fbo "9" nil)])
   :warehouse-mappings  {(str c ":fbo:1") (mapped (str c ":fbo:1") "fbo" "w-khorugvino")
                         (str c ":fbo:2") (mapped (str c ":fbo:2") "fbo" "w-desenovskoe")}
   :warehouses          {"w-khorugvino"  {:warehouse-id "w-khorugvino" :name "ХОРУГВИНО_РФЦ" :revision 1}
                         "w-desenovskoe" {:warehouse-id "w-desenovskoe" :name "ДЕСЕНОВСКОЕ" :revision 1}
                         "w-msk"         {:warehouse-id "w-msk" :name "Москва" :revision 1}
                         "w-shushary"    {:warehouse-id "w-shushary" :name "ШУШАРЫ" :revision 1}
                         "w-stray"       {:warehouse-id "w-stray" :name "Нигде" :revision 1}}
   :balances            {["red" "w-khorugvino"] 7 ["blue" "w-khorugvino"] 2 ["red" "w-desenovskoe"] 3}})


(deftest a-single-warehouse-is-renamed-and-linked
  (let [facts (-> facts (update :warehouse-mappings dissoc (str c ":fbo:2")) (update :balances dissoc ["red" "w-desenovskoe"]))]
    (is (= {:keep      [{:cluster msk :warehouse "w-khorugvino" :name "Ozon · Москва, МО и Дальние регионы" :link true}]
            :transfers []
            :skipped   []}
           (migration/migration-plan facts)))))


(deftest the-largest-warehouse-is-kept-the-rest-transfer
  (is (= {:keep      [{:cluster msk :warehouse "w-khorugvino" :name "Ozon · Москва, МО и Дальние регионы" :link true}]
          :transfers [{:from "w-desenovskoe" :to "w-khorugvino" :lines [{:stock-item-id "red" :quantity 3}]}]
          :skipped   []}
         (migration/migration-plan facts))))


(deftest an-already-linked-cluster-keeps-its-warehouse
  (is (= {:keep      [{:cluster msk :warehouse "w-msk"}]
          :transfers [{:from "w-desenovskoe" :to "w-msk" :lines [{:stock-item-id "red" :quantity 3}]}
                      {:from "w-khorugvino" :to "w-msk" :lines [{:stock-item-id "blue" :quantity 2} {:stock-item-id "red" :quantity 7}]}]
          :skipped   []}
         (migration/migration-plan (assoc-in facts [:warehouse-mappings msk] (mapped msk "ozon-cluster" "w-msk"))))))


(deftest a-warehouse-in-no-cluster-is-skipped
  (is (= [{:warehouse "w-stray" :reason :no-cluster}]
         (:skipped (migration/migration-plan (assoc-in facts [:warehouse-mappings (str c ":fbo:9")] (mapped (str c ":fbo:9") "fbo" "w-stray")))))))


(deftest a-negative-balance-is-skipped
  (let [plan (migration/migration-plan (assoc-in facts [:balances ["blue" "w-desenovskoe"]] -1))]
    (is (= [{:from "w-desenovskoe" :to "w-khorugvino" :lines [{:stock-item-id "red" :quantity 3}]}] (:transfers plan)))
    (is (= [{:warehouse "w-desenovskoe" :stock-item-id "blue" :reason :negative}] (:skipped plan)))))


(deftest a-warehouse-of-two-clusters-is-skipped
  (let [plan (migration/migration-plan (assoc-in facts [:warehouse-mappings (str c ":fbo:3")] (mapped (str c ":fbo:3") "fbo" "w-desenovskoe")))]
    (is (= [{:warehouse "w-desenovskoe" :reason :two-clusters}] (:skipped plan)))
    (is (empty? (:transfers plan)))))


(deftest the-second-run-plans-nothing
  (let [after (-> facts
                  (assoc-in [:warehouse-mappings msk] (mapped msk "ozon-cluster" "w-khorugvino"))
                  (assoc-in [:warehouses "w-khorugvino" :name] "Ozon · Москва, МО и Дальние регионы")
                  (assoc :balances {["red" "w-khorugvino"] 10 ["blue" "w-khorugvino"] 2 ["red" "w-desenovskoe"] 0}))]
    (is (= {:keep [{:cluster msk :warehouse "w-khorugvino"}] :transfers [] :skipped []} (migration/migration-plan after)))))


;; Against a store: hubs 20 (Хоругвино, 7 red) and 21 (Десеновское, 3 red) of the Moscow cluster 4039, unlinked


(def khor "0b6f6a4e-3c39-4f43-9a37-6d3f2a6b0a01")
(def desen "0b6f6a4e-3c39-4f43-9a37-6d3f2a6b0a02")


(defn- legacy!
  "The two Moscow hubs as earlier sync and acceptance left them; the setup's hubs 7–9 are already in linked clusters."
  {:malli/schema [:=> [:cat :map] :nil]}
  [ctx]
  (let [cluster (str ot/c ":ozon-cluster:4039")
        hub     #(str ot/c ":fbo:" %)
        opening (fn [w q] (@#'moves-test/accepted (str "opening-" w) "opening" "2026-11-01T00:00:00Z" [["red" w q]]))]
    (@#'ot/seed-all! ctx
                     (concat [[:tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id khor :name "ХОРУГВИНО_РФЦ" :status "active" :revision 1}]
                              [:tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id desen :name "ДЕСЕНОВСКОЕ" :status "active" :revision 1}]
                              [::sync/external-warehouse-observed (@#'ot/external-warehouse cluster "ozon-cluster" "Москва, МО и Дальние регионы")]]
                             (for [[n w] [["20" khor] ["21" desen]]
                                   event [[::sync/external-warehouse-observed (@#'ot/external-warehouse (hub n) "fbo" w)]
                                          [::sync/external-warehouse-clustered {:external-warehouse-id (hub n) :cluster-id cluster}]
                                          [::warehouses/external-warehouse-mapped (@#'ot/warehouse-mapped (hub n) "fbo" w)]]]
                               event)
                             (opening khor 7) (opening desen 3)))
    nil))


(deftest the-migration-moves-accepted-stock-into-the-cluster-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx pass! differences observe! intake! accept-imports! balance]} (@#'moves-test/setup! repo)
            cluster (str ot/c ":ozon-cluster:4039")]
        (legacy! ctx)
        (testing "the dry run names what will happen"
          (is (= {:keep      [{:cluster cluster :warehouse khor :name "Ozon · Москва, МО и Дальние регионы" :link true}]
                  :transfers [{:from desen :to khor :lines [{:stock-item-id "red" :quantity 3}]}]
                  :skipped   []}
                 (update (migration/migration-plan (migration/load-facts ctx ot/c)) :keep #(filterv (comp #{cluster} :cluster) %)))))
        (testing "a run that fails before accepting leaves drafts the next run takes over"
          (with-redefs [acceptance/plan (fn [& _] (throw (ex-info "boom" {})))]
            (is (thrown? Exception (migration/migrate! ctx ot/c {:at "2026-11-20T11:00:00Z"})))))
        (testing "the rerun finds Хоругвино renamed and linked and moves Десеновское's 3 red into it"
          (is (= {:renamed 0 :linked 0 :transfers 1} (select-keys (migration/migrate! ctx ot/c {:at "2026-11-20T12:00:00Z"}) [:renamed :linked :transfers])))
          (is (= "Ozon · Москва, МО и Дальние регионы"
                 (:name (some #(when (= khor (:warehouse-id %)) %) (records/all-records ctx :tover.catalogues.warehouses.model/warehouses :warehouse-id)))))
          (is (= [khor "confirmed"] ((juxt :warehouse-id :state) (get (runtime/coeffect ::warehouses/mappings ctx {}) cluster))))
          (is (= [10 0] [(balance "red" khor) (balance "red" desen)]))
          (is (= ["Перенос в кластер"]
                 (keep #(when (= "transfer" (:kind %)) (:reason %)) (:records (runtime/coeffect ::acceptance/history ctx {}))))))
        (testing "and no migration draft is left behind"
          (is (empty? (filter #(str/starts-with? (:entry-id %) "cluster-migration:") (runtime/coeffect ::entries/pending ctx {})))))
        (testing "a second run writes nothing"
          (is (= {:renamed 0 :linked 0 :transfers 0} (select-keys (migration/migrate! ctx ot/c {:at "2026-11-21T12:00:00Z"}) [:renamed :linked :transfers]))))
        (testing "a sale from Десеновское's Ozon warehouse is accepted into the cluster warehouse beside the old FBO links"
          (observe! (@#'ot/operation "P1" 1 :kind "fbo-posting" :source-operation-id (str ot/c ":fbo-posting:P1")
                                     :entity-id (str ot/c ":fbo-posting:P1") :source-revision-id (str ot/c ":fbo-posting:P1#1")
                                     :from-warehouse (str ot/c ":fbo:21")))
          (intake!)
          (is (= 1 (accept-imports!)))
          (is (= 7 (balance "red" khor))))
        (testing "move detection finds the cluster equal"
          (pass! "D1" "2026-11-25T06:00:00Z" {["100" ot/hub]               10 ["100" (str ot/c ":fbo:8")]  10
                                              ["100" (str ot/c ":fbo:20")] 4  ["100" (str ot/c ":fbo:21")] 3})
          (let [red (some #(when (= "red" (:stock-item-id %)) %) (:items (differences)))]
            (is (= [khor 7 7 0] (some #(when (= khor (first %)) %) (map (juxt :warehouse-id :ozon :tover :difference) (:rows red)))))))))))
