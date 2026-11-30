(ns tover.marketplace.guard-test
  "Board chapter 42 · the Mapping Guard's rules over given facts."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [clojure.test :refer [deftest is use-fixtures]]
    [tover.catalogues.products.model]
    [tover.catalogues.stores.model]
    [tover.catalogues.warehouses.model]
    [tover.inventory.stock-items.model]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.products.guard :as guard]
    [tover.marketplace.sync.observations :as observations]
    [tover.support :as support]
    [tover.workspaces.currency.model]))


(defn register
  {:malli/schema [:=> [:cat [:fn fn?]] :any]}
  [f]
  (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                        'tover.inventory.stock-items.model 'tover.marketplace.connections.model
                        'tover.marketplace.sync.model 'tover.marketplace.products.model 'tover.marketplace.products.guard
                        'tover.workspaces.currency.model])
  (f))


(defn unit-authority
  {:malli/schema [:=> [:cat [:fn fn?]] :any]}
  [f]
  (with-redefs [runtime/with-authority (fn [context _touched _isolation read]
                                         (read (assoc context :principal (if-let [service (:bel/service context)]
                                                                           {:service service}
                                                                           {:user-id     (:user-id context)
                                                                            :memberships (:memberships context)}))))]
    (f)))


(use-fixtures :each bel-test/isolated-registry register unit-authority)


(def workspace (:workspace-id support/scope))
(def member #uuid "00000000-0000-0000-0000-0000000000b1")
(def c "00000000-0000-0000-0000-00000000c001")
(def at "2026-11-20T10:00:00Z")
(def id (str c ":1"))


;; Given facts


(def definitions
  [{:connection-id c :attribute-id "10096" :name "Цвет товара" :separates-variants false}
   {:connection-id c :attribute-id "4191" :name "Аннотация" :separates-variants false}])


(def listing
  {:external-product-id id :connection-id c     :source-id "1" :revision 1 :name "Mug" :archived false
   :identifiers         [{:type "barcode" :value "4600000000017" :active true} {:type "article" :value "MUG-1" :active true}]
   :attributes          [{:attribute-id "10096" :values [{:value "Red"}]} {:attribute-id "4191" :values [{:value "A mug"}]}]
   :unit-and-pack       "1" :cost         "100"})


(def mug-1
  {:stock-item-id "mug-1" :product-id "mug" :variant-label "Red" :unit "pcs" :condition "regular" :status "active" :revision 1})


(def catalogue
  {:products    [{:product-id "mug" :name "Mug" :status "active" :revision 1}
                 {:product-id "plate" :name "Plate" :status "active" :revision 1}]
   :stock-items [mug-1
                 {:stock-item-id "mug-2" :product-id "mug" :variant-label "Blue" :unit "pcs" :condition "regular" :status "active" :revision 1}
                 {:stock-item-id "plate-1" :product-id "plate" :unit "pcs" :condition "regular" :status "active" :revision 1}]
   :barcodes    [{:stock-item-id "mug-1" :barcode "4600000000017"} {:stock-item-id "plate-1" :barcode "plate-code"}]
   :definitions definitions})


(def mapping
  "Confirmed at revision 1 against `listing` and `mug-1`."
  {:external-product-id id :connection-id c           :stock-item-id "mug-1"      :listing-revision 1  :item-revision 1
   :identity-basis      (observations/write-json (candidates/identity-basis listing definitions mug-1))
   :mapping-revision    1 :state          "confirmed" :changed-by    (str member) :changed-at       at})


(defn reasons
  "What the guard finds once `f` changed the listing and `g` the catalogue."
  {:malli/schema [:=> [:cat [:fn fn?] [:fn fn?]] [:vector :map]]}
  [f g]
  (guard/reasons {:listing (f listing) :catalogue (g catalogue)} mapping))


(defn items
  "The catalogue with `f` applied to the stock item `item-id`."
  {:malli/schema [:=> [:cat :map :string [:fn fn?]] :map]}
  [catalogue item-id f]
  (update catalogue :stock-items (partial mapv #(cond-> % (= item-id (:stock-item-id %)) f))))


;; Slice 9 · Notice an identity-relevant change


(deftest renamed
  (is (= [] (reasons #(assoc % :name "Big mug" :revision 2) identity))))


(deftest pack-changed
  (is (= [{:rule "listing-identity-changed" :before "1" :after "2"}]
         (reasons #(assoc % :unit-and-pack "2" :revision 2) identity))))


(deftest article-price-cost-change-pass
  (is (= [] (reasons #(-> %
                          (assoc :cost "250" :revision 2)
                          (assoc-in [:identifiers 1 :value] "MUG-NEW")
                          (assoc-in [:attributes 1 :values] [{:value "A bigger mug"}]))
                     identity))
      "article, cost and a descriptive attribute"))


(deftest variant-attribute-changed
  (is (= [{:rule "listing-identity-changed" :before "Цвет товара: Red" :after "Цвет товара: Blue"}]
         (reasons #(assoc-in % [:attributes 0 :values] [{:value "Blue"}]) identity))))


(deftest attribute-without-definition-separates
  (is (= [{:rule "listing-identity-changed" :before nil :after "777: XL"}]
         (reasons #(update % :attributes conj {:attribute-id "777" :values [{:value "XL"}]}) identity))
      "an unknown definition never lets a change pass"))


(deftest barcode-moved-to-another-product
  (is (= [{:rule "barcode-moved" :before "4600000000017 · Mug" :after "4600000000017 · Plate"}]
         (reasons identity #(assoc % :barcodes [{:stock-item-id "plate-1" :barcode "4600000000017"}
                                                {:stock-item-id "plate-1" :barcode "plate-code"}])))))


(deftest item-moved-with-its-barcodes-passes
  (is (= [] (reasons identity #(items % "mug-1" (fn [i] (assoc i :product-id "plate" :revision 2)))))))


(deftest unit-or-label-changed
  (is (= [{:rule "item-identity-changed" :before "pcs" :after "kg"}
          {:rule "item-identity-changed" :before "Red" :after "Crimson"}]
         (reasons identity #(items % "mug-1" (fn [i] (assoc i :unit "kg" :variant-label "Crimson" :revision 2)))))))


(deftest archived
  (is (= [{:rule "item-archived" :before "active" :after "archived"}]
         (reasons identity #(items % "mug-1" (fn [i] (assoc i :status "archived" :revision 2))))))
  (is (= [{:rule "item-archived" :before "active" :after "missing"}]
         (reasons identity #(assoc % :stock-items []))))
  (is (= [{:rule "item-archived" :before "active" :after "archived"}]
         (reasons identity #(update % :products (partial mapv (fn [p] (cond-> p (= "mug" (:product-id p)) (assoc :status "archived")))))))
      "an archived product archives its items"))


;; Fails closed on long values and unreadable bases


(deftest long-values-and-many-attributes-are-fitted
  (let [long-value (apply str (repeat 2500 "x"))
        attributes (into [{:attribute-id "10096" :values [{:value long-value}]}]
                         (for [n (range 250)] {:attribute-id (str "9" n) :values [{:value "v"}]}))
        found      (guard/fit (reasons #(assoc % :attributes attributes :revision 2) identity))]
    (is (= guard/max-reasons (count found)))
    (is (= "+152 more" (:after (peek found))) "251 attribute changes: 99 kept, the rest merged")
    (is (every? #(<= (count (or (:after %) "")) guard/max-text) found))
    (is (= \… (last (:after (first found)))) "a long value is cut and marked")))


(deftest unreadable-basis-differs-from-the-listing
  (is (some #{{:rule "listing-identity-changed" :before nil :after "1"}}
            (guard/reasons {:listing listing :catalogue catalogue} (assoc mapping :identity-basis "{not json")))
      "an unreadable basis is empty, so the listing differs from it"))
