(ns tover.inventory.openings-test
  "Board chapter 14 § Kind Opening: the date and cost Tover fills in, and what keeps an opening from being accepted."
  (:require
    [clojure.test :refer [deftest is testing]]
    [tover.inventory.openings :as openings])
  (:import
    [java.time Instant]))


(defn- record
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [id kind at]
  {:record-revision-id (str id "#1")      :record-id id :revision 1 :kind kind :occurred-at (Instant/parse at) :sequence 0 :cancelled false
   :recorded-at        (Instant/parse at)})


(defn- line
  {:malli/schema [:=> [:cat :string :string :string :int [:? [:maybe :string]]] :map]}
  [id item warehouse change & [cost]]
  (cond-> {:record-line-id  (str id "#1/0") :record-revision-id (str id "#1") :position 0 :stock-item-id item :warehouse-id warehouse
           :quantity-change change}
    cost (assoc :unit-cost cost)))


(def ^:private sold
  {:records [(record "s" "sale" "2026-12-10T10:00:00Z")] :lines [(line "s" "mug" "main" -4)]})


(defn- opening
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [id warehouse at]
  {:entry-id id :kind "opening" :occurred-at (Instant/parse at) :lines [{:line-id (str id "-0") :stock-item-id "mug" :warehouse-id warehouse :quantity 10}]})


(deftest the-default-date-comes-before-the-first-operation
  (let [date #(openings/default-date sold [{:stock-item-id "mug" :warehouse-id %}])]
    (is (= (Instant/parse "2026-12-10T09:59:59Z") (date "main")))
    (is (nil? (date "back")) "another warehouse's sale does not matter")
    (is (nil? (openings/default-date {:records [] :lines []} [{:stock-item-id "mug" :warehouse-id "main"}])))
    (is (nil? (openings/default-date sold [{}])) "nothing picked yet")))


(deftest the-cost-comes-from-tover-then-from-ozon
  (let [bought {:records [(record "p" "purchase" "2026-12-01T10:00:00Z")] :lines [(line "p" "mug" "back" 2 "300.00")]}]
    (is (= {"mug" {:cost "300" :source "tover"}} (openings/costs bought ["mug"] {"mug" "350"})))
    (is (= {"mug" {:cost "350" :source "ozon"}} (openings/costs sold ["mug"] {"mug" "350"})))
    (is (= {} (openings/costs sold ["mug"] {})))
    (is (= {} (openings/costs bought ["tee"] {})) "another item's cost is not used")
    (testing "an average keeps at most 4 decimals"
      (is (= "0.3333" (get-in (openings/costs {:records [(record "p" "purchase" "2026-12-01T10:00:00Z") (record "q" "purchase" "2026-12-02T10:00:00Z")]
                                               :lines   [(line "p" "mug" "main" 1 "1") (line "q" "mug" "back" 2 "0")]}
                                              ["mug"] {})
                              ["mug" :cost]))))))


(deftest a-stock-item-has-one-opening-per-warehouse
  (let [opened {:records [(record "o" "opening" "2026-12-01T00:00:00Z")] :lines [(line "o" "mug" "main" 15)]}
        found  (fn [history & entries] (map (juxt :entry-id :line-id :field :code :existing) (openings/problems history entries)))]
    (is (= [["e" "e-0" :stock-item-id :second-opening {:record-revision-id "o#1" :record-id "o"}]] (found opened (opening "e" "main" "2026-11-01T00:00:00Z"))))
    (is (= [["a" "a-0" :stock-item-id :second-opening {:entry-id "b"}] ["b" "b-0" :stock-item-id :second-opening {:entry-id "a"}]]
           (found {:records [] :lines []} (opening "a" "main" "2026-12-01T00:00:00Z") (opening "b" "main" "2026-12-01T00:00:00Z"))))
    (is (= [] (found opened (opening "e" "back" "2026-12-01T00:00:00Z"))) "another warehouse")
    (is (= [] (found opened (assoc (opening "e" "main" "2026-12-01T00:00:00Z") :amends "o#1"))) "an amendment replaces its own opening")))


(deftest an-opening-comes-first
  (is (= [["e" :occurred-at :opening-not-first]]
         (map (juxt :entry-id :field :code) (openings/problems sold [(opening "e" "main" "2026-12-12T00:00:00Z")]))))
  (is (= [] (openings/problems sold [(opening "e" "main" "2026-12-10T09:59:59Z")]))))
