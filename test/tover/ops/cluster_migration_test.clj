(ns tover.ops.cluster-migration-test
  (:require
    [bel.runtime :as runtime]
    [clojure.test :refer [deftest is use-fixtures]]
    [tover.marketplace.moves-test :as moves-test]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.warehouses.clusters-migration-test :as migration-test]
    [tover.ops.cluster-migration :as ops]
    [tover.support :as support]))


(use-fixtures :each (clojure.test/join-fixtures (:clojure.test/each-fixtures (meta (find-ns 'tover.marketplace.moves-test)))))


(def w "00000000-0000-0000-0000-000000000001")
(def m "00000000-0000-0000-0000-0000000000b1")


(deftest arguments-name-the-action-workspace-member-and-connection
  (is (= {:action "plan" :workspace-id (parse-uuid w) :member-id (parse-uuid m) :connection-id "c1"}
         (ops/parse-args ["plan" w m "c1"])))
  (is (nil? (ops/parse-args [])))
  (is (nil? (ops/parse-args ["drop" w m "c1"])))
  (is (nil? (ops/parse-args ["migrate" "not-a-uuid" m "c1"])))
  (is (nil? (ops/parse-args ["migrate" w m]))))


;; The fixtures stub authority; the command must work through the real one.
(def ^{:malli/schema [:=> [:cat :map [:set :keyword] :keyword [:fn fn?]] :any]}
  with-authority
  runtime/with-authority)


(deftest the-command-plans-and-migrates-as-the-verified-member
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx balance]} (@#'moves-test/setup! repo)
            system                (assoc-in (:bel/system ctx) [:authority :store] :catalogue)
            run                   (fn [arguments] (with-redefs [runtime/with-authority with-authority] (ops/run system arguments)))
            arguments             {:workspace-id (:workspace-id ctx) :member-id (:user-id ctx) :connection-id ot/c}]
        (@#'migration-test/legacy! ctx)
        (is (= [{:from migration-test/desen :to migration-test/khor :lines [{:stock-item-id "red" :quantity 3}]}]
               (:transfers (run (assoc arguments :action "plan")))))
        (is (= [7 3] [(balance "red" migration-test/khor) (balance "red" migration-test/desen)])
            "the plan writes nothing")
        (is (= 1 (:transfers (run (assoc arguments :action "migrate")))))
        (is (= [10 0] [(balance "red" migration-test/khor) (balance "red" migration-test/desen)]))))))
