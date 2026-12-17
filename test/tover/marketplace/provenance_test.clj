(ns tover.marketplace.provenance-test
  "Board chapters 45 and 14 · What inventory reads of the marketplace when saving and accepting: without cutover
  entries or baselines, an accepted opening is amended and cancelled like any other record."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.support :as support])
  (:import
    [java.time Instant]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.shared.web.core 'tover.catalogues.warehouses.model 'tover.catalogues.suppliers.model
                          'tover.catalogues.stores.model 'tover.catalogues.categories.model
                          'tover.catalogues.products.model 'tover.inventory.stock-items.model
                          'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.workspaces.currency.model 'tover.marketplace.provenance])
    (f)))


(def workspace (:workspace-id support/scope))
(def member #uuid "00000000-0000-0000-0000-000000000011")


(defn- day
  {:malli/schema [:=> [:cat :int] :any]}
  [n]
  (Instant/parse (format "2026-11-%02dT00:00:00Z" n)))


(def catalogue
  {:products    [{:product-id "mug" :name "Mug" :status "active" :revision 1}]
   :stock-items [{:stock-item-id "red" :product-id "mug" :variant-label "red" :unit "pcs" :condition "regular" :status "active" :revision 1}
                 {:stock-item-id "blue" :product-id "mug" :variant-label "blue" :unit "pcs" :condition "regular" :status "active" :revision 1}]
   :barcodes    []
   :warehouses  [{:warehouse-id "main" :name "Main" :status "active" :revision 1} {:warehouse-id "back" :name "Back" :status "active" :revision 1}]
   :suppliers   []
   :stores      [{:store-id "web" :name "Web" :status "active" :revision 1}]
   :categories  []})


(def references
  {:warehouses  [{:id "main" :status "active"} {:id "back" :status "active"}]
   :products    [{:id "mug" :status "active"}]
   :stock-items [{:id "red" :status "active" :condition "regular"} {:id "blue" :status "active" :condition "regular"}]
   :suppliers   []
   :stores      [{:id "web" :status "active"}]})


(defn- record
  "One accepted revision on day `d` with `[item warehouse change & {...}]` lines; a correction line counts."
  {:malli/schema [:=> [:cat :string :int :string :int [:* :any]] :map]}
  [id revision kind d & lines]
  (let [rid (acceptance/record-revision-id id revision)]
    {:record {:record-revision-id rid :record-id id    :revision    revision :acceptance-id (str "a-" rid) :kind kind :occurred-at (day d)
              :sequence           0   :cancelled false :recorded-at (day d)  :actor         member}
     :lines  (vec (map-indexed (fn [i [item warehouse n more]]
                                 (merge {:record-line-id (acceptance/record-line-id rid i) :record-revision-id rid :position i
                                         :stock-item-id  item :warehouse-id warehouse}
                                        (if (= "correction" kind) {:counted-quantity n} {:quantity-change n})
                                        more))
                               lines))}))


(defn- history
  {:malli/schema [:=> [:cat [:* :map]] :map]}
  [& records]
  {:records (mapv :record records) :lines (vec (mapcat :lines records))})


(def opening (record "o" 1 "opening" 1 ["red" "main" 120 {:unit-cost "350.00"}]))


(defn- facts
  {:malli/schema [:=> [:cat :map [:maybe :map] [:* :map]] :map]}
  [history provenance & entries]
  {:scope   {:workspace-id workspace} :actor        member :now        (day 20)   :command-id "c" :entries (vec entries) :catalogue catalogue
   :history history                   :currency-row nil    :provenance provenance})


(defn- selected
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [entries]}]
  {:selection (mapv #(select-keys % [:entry-id :revision]) entries) :order (mapv :entry-id entries)})


(defn- review
  {:malli/schema [:=> [:cat :map] :map]}
  [facts]
  (acceptance/review (assoc (acceptance/review-input facts) :now (:now facts)) (selected facts)))


(defn- accept
  {:malli/schema [:=> [:cat :map] :map]}
  [facts]
  (runtime/decide ::acceptance/accept-reviewed-inventory-changes facts
                  (merge (selected facts) {:workspace-id workspace :acceptance-id "acc" :fingerprint (:fingerprint (review facts))})))


(defn- of-type
  {:malli/schema [:=> [:cat :map :keyword] [:vector :map]]}
  [plan type]
  (into [] (comp (filter #(= type (:type %))) (map :data)) (:events plan)))


(defn- save
  "Save `input` with the facts in `more`: by default an amendment of the accepted opening `o`."
  {:malli/schema [:function [:=> [:cat :map] :map] [:=> [:cat :map :map] :map]]}
  ([input] (save {} input))
  ([more input]
   (runtime/decide ::entries/save-shared-inventory-entry
                   (merge {:scope   {:workspace-id workspace} :actor member :now        (day 20) :entry nil :lines [] :changes [] :references references
                           :pending [] :history (history opening)           :provenance {}}
                          more)
                   (merge {:workspace-id workspace :entry-id "x" :kind "opening" :amends "o#1" :occurred-at "2026-11-01T00:00:00Z"
                           :lines        [{:line-id "o#1-0" :stock-item-id "red" :warehouse-id "main" :quantity "120" :unit-cost "350.00"}]}
                          (cond-> input (contains? input :occurred-at) (update :occurred-at #(some-> % str)))))))


(deftest an-opening-is-amended-like-any-other
  (testing "its date, warehouse and stock item move"
    (is (some? (save {:amends "o#1" :occurred-at (day 2)})))
    (is (some? (save {:lines [{:line-id "o#1-0" :stock-item-id "red" :warehouse-id "back" :quantity "120" :unit-cost "350.00"}]}))))
  (testing "and it is accepted"
    (let [moved (merge (:facts (entries/latest-revision (history opening) "o#1"))
                       {:entry-id "x" :amends "o#1" :status "pending" :revision 1 :occurred-at (day 2)})
          f     (facts (history opening) {} moved)]
      (is (empty? (:problems (review f))))
      (is (seq (of-type (accept f) ::acceptance/operation-amended))))))


(deftest an-opening-is-cancelled-like-any-other
  (let [f (facts (history opening) {} {:entry-id "x" :kind "opening" :amends "o#1" :cancel true :status "pending" :revision 1 :lines []})]
    (is (empty? (:problems (review f))))
    (is (seq (of-type (accept f) ::acceptance/operation-cancelled)))))


(deftest acceptance-without-marketplace-facts-is-unchanged
  (let [entry {:entry-id "e" :kind "opening" :occurred-at (day 1) :status "pending" :revision 1
               :lines    [{:line-id "l" :stock-item-id "red" :warehouse-id "main" :quantity 5 :unit-cost "100.00"}]}
        plain (dissoc (facts {:records [] :lines []} nil entry) :provenance)
        none  (facts {:records [] :lines []} {} entry)]
    (is (= (map (juxt :type :data) (:events (accept plain))) (map (juxt :type :data) (:events (accept none)))))
    (is (= (records/publish {:workspace-id workspace}) (:fx (accept plain))))
    (is (= (map (juxt :type :data) (:events (accept plain)))
           (map (juxt :type :data) (:events (acceptance/plan plain (merge (selected plain) {:workspace-id workspace :acceptance-id "acc" :fingerprint (:fingerprint (review plain))})
                                                             {:actor member}))))
        "the command is its plan")))


(deftest pure-rules
  (is (= [[::sync/mark-dirty {:connection-id "a"}] [::sync/mark-dirty {:connection-id "b"}]] (provenance/dirty-fx ["b" "a" "b" nil]))))


(deftest a-covering-move-names-its-return-and-cluster
  (let [id (provenance/return-cover-id "c1" "c1:300" "c1:return:R1" "c1:ozon-cluster:7")]
    (is (= "returned:c1|:300|:return:R1|:ozon-cluster:7" id))
    (is (= [true false false] ((juxt provenance/return-cover-id? provenance/move-entry-id? provenance/import-entry-id?) id)))
    (is (= {:connection-id "c1" :item ":300" :listing "c1:300" :place "c1:ozon-cluster:7"} (provenance/return-cover id)))
    (is (nil? (:listing (provenance/return-cover (provenance/return-cover-id "c1" "red" "c1:return:R1" "c1:ozon-cluster:7")))))
    (is (= "c1" (provenance/connection-of nil id)))))


(deftest a-cluster-is-one-place-for-every-store
  (let [cluster (fn [connection id] {:external-warehouse-id (str connection ":ozon-cluster:" id) :warehouse-type "ozon-cluster"})
        member  {:external-warehouse-id "a:fbo:1" :warehouse-type "fbo" :cluster-id "a:ozon-cluster:4007"}]
    (is (provenance/sharing? (cluster "a" "4007") (cluster "b" "4007")))
    (is (provenance/sharing? member (cluster "b" "4007")) "a member warehouse linked before clusters existed")
    (is (not (provenance/sharing? (cluster "a" "4007") (cluster "b" "4039"))))
    (is (not (provenance/sharing? member (assoc member :external-warehouse-id "b:fbo:2"))) "two single warehouses")
    (is (not (provenance/sharing? {:external-warehouse-id "a:fbs:1" :warehouse-type "fbs"} (cluster "b" "4007"))))
    (is (not (provenance/sharing? nil nil))))
  (testing "the returns warehouse is one place too"
    (let [returns (fn [store] {:external-warehouse-id (provenance/returns-place store) :connection-id store :warehouse-type "ozon-returns"})]
      (is (provenance/sharing? (returns "a") (returns "b")))
      (is (not (provenance/sharing? (returns "a") {:external-warehouse-id "a:ozon-cluster:4007" :warehouse-type "ozon-cluster"}))))))
