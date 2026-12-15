(ns tover.marketplace.moves.cluster-stock-test
  "Board 45 · Compare stock per Ozon cluster: the SPARQL rule summing Ozon's FBO stock per listing and the Tover
  warehouse of its cluster, against a store."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.marketplace.moves-test :as moves-test]
    [tover.marketplace.moves.cluster-stock :as cluster-stock]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.sync.model :as sync]
    [tover.support :as support]))


(use-fixtures :each (clojure.test/join-fixtures (:clojure.test/each-fixtures (meta (find-ns 'tover.marketplace.moves-test)))))


(def c ot/c)


(defn- fbo
  {:malli/schema [:=> [:cat :string] :string]}
  [n]
  (str c ":fbo:" n))


(deftest the-rule-sums-ozon-fbo-stock-per-cluster-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx pass!]} (@#'moves-test/setup! repo)
            seed-all!           @#'ot/seed-all!
            rows                #(set (cluster-stock/rows ctx c %))]
        (seed-all! ctx [[::sync/external-warehouse-observed (@#'ot/external-warehouse (fbo "10") "fbo" "Hub 10")]
                        [::sync/external-warehouse-clustered {:external-warehouse-id (fbo "10") :cluster-id ot/hub-cluster}]
                        [::sync/external-warehouse-observed (@#'ot/external-warehouse (fbo "12") "fbo" "Hub 12")]
                        [::sync/external-warehouse-clustered {:external-warehouse-id (fbo "12") :cluster-id (str c ":ozon-cluster:4039")}]])
        (pass! "D1" "2026-11-21T06:00:00Z" {["100" ot/hub]    6 ["100" (fbo "10")] 4 ["100" (fbo "11")] 3 ["200" (fbo "12")] 2
                                            ["200" ot/seller] 9})
        (pass! "D2" "2026-11-22T06:00:00Z" {["100" ot/hub] 1})
        ;; Another connection's figure in run D1.
        (seed-all! ctx (filter #(= ::sync/source-stock-observed (first %))
                               (@#'moves-test/pass-events "other" "D1" "2026-11-21T06:00:00Z" {["100" "other:fbo:7"] 5})))
        (testing "members of one cluster are summed; stock in no cluster or an unmapped one groups as nil; seller
                  stock and other connections are not counted"
          (is (= #{{:run-id "D1" :external-product-id (str c ":100") :warehouse-id "ozon-7" :present 10}
                   {:run-id "D1" :external-product-id (str c ":100") :warehouse-id nil :present 3}
                   {:run-id "D1" :external-product-id (str c ":200") :warehouse-id nil :present 2}}
                 (rows ["D1"]))))
        (testing "only the asked runs are read"
          (is (= #{{:run-id "D2" :external-product-id (str c ":100") :warehouse-id "ozon-7" :present 1}} (rows ["D2"])))
          (is (= #{} (rows []))))))))
