(ns tover.marketplace.review-test
  "Board chapter 45 · Imported operations on the Operations page, through a store: ordinary pending rows among the
  others, with their connection's badge and source filter, and no buyer data on the page."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [charred.api :as charred]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [dev.onionpancakes.chassis.core :as chassis]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.operations.web :as operations-web]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.sync.observations :as observations]
    [tover.shared.web.core]
    [tover.support :as support]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model
                          'tover.inventory.stock-items.model 'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.inventory.references 'tover.marketplace.connections.model 'tover.marketplace.sync.model
                          'tover.marketplace.products.model 'tover.marketplace.products.guard 'tover.marketplace.warehouses.model
                          'tover.marketplace.provenance 'tover.marketplace.operations.model
                          'tover.workspaces.currency.model 'tover.shared.web.core
                          'tover.inventory.operations.web])
    (f))
  guard-test/unit-authority)


(def c ot/c)
(def workspace ot/workspace)
(def ^{:malli/schema (:malli/schema (meta #'ot/operation))} operation @#'ot/operation)
(def ^{:malli/schema (:malli/schema (meta #'ot/lines))} lines @#'ot/lines)
(def ^{:malli/schema (:malli/schema (meta #'ot/listing))} listing @#'ot/listing)
(def ^{:malli/schema (:malli/schema (meta #'ot/opening))} opening @#'ot/opening)
(def ^{:malli/schema (:malli/schema (meta #'ot/seed!))} seed! @#'ot/seed!)
(def ^{:malli/schema (:malli/schema (meta #'ot/seed-all!))} seed-all! @#'ot/seed-all!)
(def ^{:malli/schema (:malli/schema (meta #'ot/execute!))} execute! @#'ot/execute!)
(def ^{:malli/schema (:malli/schema (meta #'ot/accept-all!))} accept-all! @#'ot/accept-all!)
(def ^{:malli/schema (:malli/schema (meta #'ot/failure))} failure @#'ot/failure)


(defn- page-model
  "The Operations page's table, as the page sends it, for `view` (normal mode)."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [ctx view]
  (charred/read-json (charred/write-json-str (:model (operations-web/query-page (assoc ctx :request {:tover/identity {:workspace-id workspace}}) view)))
                     :key-fn keyword))


(defn- model
  "The Operations table in Preview, as the page sends it, for `view`: round 2 lists pending entries only there."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [ctx view]
  (charred/read-json (charred/write-json-str (@#'operations-web/table-model (assoc ctx :request {:tover/identity {:workspace-id workspace}})
                                                                            (assoc view :preview? true)))
                     :key-fn keyword))


(deftest the-source-filter-shows-ordinary-rows
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry-of source-id]} (ot/setup! repo)
            id (entry-of "P1")]
        (observe! (operation "P1" 1))
        (observe! (operation "P2" 1 :lines (lines "999" "1")))
        (is (= 2 (intake!)) "an unmatched listing is proposed too")
        (let [shown (model ctx {:source c})]
          (testing "Marketplace 7 · the source filter shows the connection's entries as ordinary rows in Preview"
            (is (= #{id (str "import:" (source-id "P2"))} (set (keep :entry (:rows shown)))))
            (is (= #{id (str "import:" (source-id "P2"))} (set (keep #(some (comp :id :selection) (:cells %)) (:rows shown)))) "each is selectable")))
        (testing "Round 2 · normal mode lists none of them"
          (is (empty? (keep :entry (:rows (page-model ctx {:source c}))))))))))


(deftest imported-entries-among-the-other-pending-entries
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry-of]} (ot/setup! repo)]
        (execute! ctx ::entries/save-shared-inventory-entry "manual"
                  {:workspace-id workspace :entry-id "manual" :kind "sale" :occurred-at "2026-11-11T09:00:00Z"
                   :lines        [{:line-id "manual/1" :stock-item-id "blue" :warehouse-id "home" :quantity 1}]})
        (observe! (operation "P1" 1 :occurred-at nil :terminal false :missing (observations/write-json ["actual time"])))
        (observe! (operation "P2" 1 :lines (lines "999" "1")))
        (is (= 2 (intake!)))
        (let [shown (model ctx {})
              at    #(.indexOf ^java.util.List (mapv :key (:columns shown)) %)
              row   (fn [group] (some #(when (= group (:groupId %)) %) (:rows shown)))]
          (is (= #{"manual" (entry-of "P1") (entry-of "P2")} (set (keep :groupId (:rows shown)))) "an unmatched operation has an entry too")
          (is (neg? (at "next-step")) "Marketplace 7: no next-step column")
          (is (= "Ozon · Shop" (get-in (row (entry-of "P1")) [:cells (at "source") :value])))
          (is (= "" (get-in (row "manual") [:cells (at "source") :value]))))))))


(deftest no-buyer-data-on-the-page
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake!]} (ot/setup! repo)
            buyer (observations/write-json {:customer {:name "Ivan Petrov" :phone "+79990001122" :address "Lenina 1, Tver"}})]
        (observe! (operation "P1" 1 :facts buyer))
        (observe! (operation "P2" 1 :facts buyer :lines (lines "999" "1")))
        (intake!)
        (let [{:bel/keys [fn query]} (bel/get-page ::operations-web/page)
              html                   (chassis/html (:html (fn (query (assoc ctx :request {:tover/identity {:workspace-id workspace}}) {:source "imported"}))))
              shown                  (model ctx {:source "imported"})
              preview                (charred/write-json-str shown)]
          (is (some #(= "Ozon · Shop" (:value %)) (mapcat :cells (:rows shown))) "the imported rows are in Preview")
          (doseq [text ["Ivan" "Petrov" "79990001122" "Lenina"] page [html preview]]
            (is (not (str/includes? page text)) text)))))))


(deftest imported-lines-show-their-ozon-listing
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! source-id]} (ot/setup! repo)]
        (observe! (operation "P1" 1))
        (is (= 1 (intake!)))
        (let [shown (model ctx {})
              at    #(.indexOf ^java.util.List (mapv :key (:columns shown)) %)
              row   (some #(when (= (str (source-id "P1") "/1") (:line %)) %) (:rows shown))]
          (testing "a resolved line still shows the Ozon listing it came from"
            (is (= ["100" "Mug red"] (map #(get-in row [:cells (at %) :value]) ["ozon-sku" "ozon-name"])))))))))
