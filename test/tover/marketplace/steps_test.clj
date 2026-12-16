(ns tover.marketplace.steps-test
  "Board chapter 45 · What the moves and transit views read of a downloaded operation that is not accepted: whether
  it is finished (`no effect`, `set aside`), and the facts it still lacks."
  (:require
    [clojure.test :refer [deftest is testing]]
    [tover.marketplace.operations.steps :as steps]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations])
  (:import
    [java.time Instant]))


(def connection "c1")
(def member #uuid "00000000-0000-0000-0000-000000000011")


(defn- lines
  {:malli/schema [:=> [:cat [:* :any]] :string]}
  [& sku-quantities]
  (observations/write-json (vec (map-indexed (fn [i [sku quantity]] {:line-key (str (inc i)) :identifiers [{:type "sku" :value sku}] :quantity quantity})
                                             (partition 2 sku-quantities)))))


(def posting
  {:source-operation-id "c1:fbs-posting:P1" :connection-id connection             :kind           "fbs-posting" :status "delivered"
   :terminal            true                :occurred-at   "2026-11-10T09:00:00Z" :from-warehouse "c1:fbs:3"    :lines  (lines "100" "3")})


(def no-time-terminal
  (-> posting (assoc :source-operation-id "c1:fbs-posting:T2" :missing (observations/write-json ["actual time"])) (dissoc :occurred-at)))


(def cancelled-before-handover
  (-> posting (assoc :source-operation-id "c1:fbs-posting:C1" :status "cancelled" :terminal true) (dissoc :occurred-at)))


(def facts
  {:connection {:connection-id connection :sync-state "active" :credentials-state "valid"}
   :imports    {}
   :aside      {}
   :entries    []})


(deftest finished
  (testing "an operation with an effect waits for a member"
    (is (nil? (steps/finished facts posting))))
  (testing "set aside"
    (is (= "set aside" (steps/finished (assoc facts :aside {(:source-operation-id posting) {}}) posting)))
    (is (nil? (steps/finished (assoc facts :aside {(:source-operation-id posting) {:aside false}}) posting)) "brought back"))
  (testing "no effect, over set aside"
    (is (= "no effect" (steps/finished facts cancelled-before-handover)))
    (is (= "no effect" (steps/finished (assoc facts :aside {(:source-operation-id cancelled-before-handover) {}}) cancelled-before-handover)))))


(deftest an-operation-before-the-start-is-finished
  (let [facts (assoc-in facts [:connection :opening-start] "2026-11-16T00:00:00Z")]
    (is (= "no effect" (steps/finished facts posting)))
    (is (nil? (steps/finished facts (assoc posting :occurred-at "2026-11-17T09:00:00Z"))))
    (is (nil? (steps/finished facts no-time-terminal)))))


(deftest member-fills-the-gap
  (testing "the proposal names the missing time"
    (is (= ["actual time"] (steps/missing facts no-time-terminal))))
  (testing "a member entered it on the pending entry"
    (let [entry {:entry-id (str "import:" (:source-operation-id no-time-terminal))                :kind "sale" :status "pending" :revision 2
                 :saved-by member :occurred-at (Instant/parse "2026-11-10T09:00:00Z")
                 :lines    [{:line-id "1" :stock-item-id "red" :warehouse-id "home" :quantity 3}]}]
      (is (= [] (steps/missing (assoc facts :entries [entry]) no-time-terminal))))))


(deftest connector-entry-without-the-fact-still-misses-it
  (let [entry {:entry-id (str "import:" (:source-operation-id no-time-terminal)) :kind "sale"  :status "pending" :revision 1
               :saved-by (sync/connector-actor connection) :lines [{:line-id "1" :quantity 3}]}]
    (is (= ["actual time"] (steps/missing (assoc facts :entries [entry]) no-time-terminal)))))


(deftest a-warehouse-name-places-the-line
  (testing "Marketplace 7 · an Ozon warehouse name acceptance registers or resolves counts as the warehouse"
    (let [named ["warehouse" "receiving warehouse"]]
      (is (= [] (steps/unheld {:kind "sale" :lines [{:line-id "1" :warehouse-name "Хоругвино" :quantity 1}]} named)))
      (is (= named (steps/unheld {:kind "sale" :lines [{:line-id "1" :quantity 1}]} named)))
      (is (= [] (steps/unheld {:kind "transfer" :from-warehouse-name "Хоругвино" :to-warehouse-id "home" :lines []} named)))
      (is (= named (steps/unheld {:kind "transfer" :from-warehouse-name "Хоругвино" :lines []} named)) "both ends are needed"))))
