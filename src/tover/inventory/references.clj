(ns tover.inventory.references
  "Board chapter 32a · Draft line identities: suggestions while typing and resolution of an entered barcode or name.
  A typing aid only; nothing here persists. Active records only."
  (:refer-clojure :exclude [resolve])
  (:require
    [bel.core :refer [defreadmodel]]
    [clojure.string :as str]
    [tover.catalogues.records :as records]))


(def Facts
  [:map [:products [:sequential :map]] [:stock-items [:sequential :map]] [:barcodes [:sequential :map]]
   [:warehouses {:optional true} [:sequential :map]]])


(defn- active
  {:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  [rows]
  (filter #(= "active" (:status %)) rows))


(defn- key-of
  {:malli/schema [:=> [:cat [:maybe :string]] :string]}
  [text]
  (records/name-key (str/replace (str/trim (or text "")) #"\s+" " ")))


(defn- items-of
  {:malli/schema [:=> [:cat Facts :string] [:vector :string]]}
  [{:keys [stock-items]} product-id]
  (vec (sort (map :stock-item-id (filter #(= product-id (:product-id %)) (active stock-items))))))


(defn- one-or-choice
  {:malli/schema [:=> [:cat [:vector :string] :string] :map]}
  [items product-id]
  (if (= 1 (count items)) {:stock-item-id (first items)} {:choose items :product-id product-id}))


(defn resolve
  "An exact barcode resolves to its owner; an exact product name to its only item or a choice; other text is the
  intent to create a product of that name. Blank text resolves to nothing."
  {:malli/schema [:=> [:cat :string Facts] [:maybe :map]]}
  [text {:keys [products stock-items barcodes] :as facts}]
  (let [value   (str/trim text)
        item    (into {} (map (juxt :stock-item-id identity)) (active stock-items))
        owners  (keep (comp item :stock-item-id) (filter #(= value (:barcode %)) barcodes))
        product (first (filter #(= (key-of value) (key-of (:name %))) (active products)))]
    (cond
      (str/blank? value) nil
      (seq owners) (one-or-choice (vec (sort (map :stock-item-id owners))) (:product-id (first owners)))
      product (one-or-choice (items-of facts (:product-id product)) (:product-id product))
      :else {:new-product value})))


(defn- warehouse-prefill
  "The product's default warehouse when it is active."
  {:malli/schema [:=> [:cat Facts :map] [:maybe :string]]}
  [{:keys [warehouses]} product]
  (let [id (:default-warehouse-id product)]
    (when (some #(and (= id (:warehouse-id %)) (= "active" (:status %))) warehouses) id)))


(defn- edits
  "Levenshtein distance from `a` to `b`, or with `part?` to the closest part of `b` (Sellers)."
  {:malli/schema [:=> [:cat :string :string :boolean] :int]}
  [a b part?]
  (let [last-row (reduce (fn [prev [i x]]
                           (reduce (fn [row [j y]]
                                     (conj row (min (inc (peek row)) (inc (prev (inc j))) (+ (prev j) (if (= x y) 0 1)))))
                                   [(inc i)] (map-indexed vector b)))
                         (vec (if part? (repeat (inc (count b)) 0) (range (inc (count b)))))
                         (map-indexed vector a))]
    (if part? (apply min last-row) (peek last-row))))


(defn typo?
  "Board 16 · Whether `typed` is a likely misspelling of `known` (or with `part?`, of a part of it): case and spacing
  ignored, at most 1 edit up to 5 letters and 2 beyond, never under 3 letters. A whole name must keep its numbers:
  «товар4» and «товар5» are two products, not a typo."
  {:malli/schema [:=> [:cat [:maybe :string] [:maybe :string] :boolean] :boolean]}
  [typed known part?]
  (let [a (key-of typed) b (key-of known)]
    (and (>= (count a) 3) (not= a b)
         (or part? (= (re-seq #"\d+" a) (re-seq #"\d+" b)))
         (<= (edits a b part?) (if (<= (count a) 5) 1 2)))))


(defn suggest
  "Stock-item suggestions fill every known field of the item; product suggestions fill the name and the product's
  default warehouse. Matched on product name, variant, article or barcode, ignoring case and spacing; at most 20.
  When nothing matches, close misspellings of those texts are suggested instead, marked `:fuzzy`."
  {:malli/schema [:=> [:cat :string Facts] [:vector :map]]}
  [text {:keys [products stock-items barcodes] :as facts}]
  (let [query    (key-of text)
        products (filter #(= "active" (:status %)) products)
        by-id    (into {} (map (juxt :product-id identity)) products)
        codes    (group-by :stock-item-id barcodes)
        found    (fn [hit?]
                   (concat
                     (for [{:keys [stock-item-id product-id variant-label article unit]} (active stock-items)
                           :let [product (by-id product-id)
                                 own (vec (sort (map :barcode (codes stock-item-id))))]
                           :when (and product (some hit? (concat [(:name product) variant-label article] own)))]
                       {:kind  "stock-item" :id stock-item-id
                        :label (str (:name product) (when variant-label (str " / " variant-label)) (when article (str " · " article)))
                        :fill  (cond-> {:stock-item-id stock-item-id :product-id product-id :product-name (:name product)}
                                 variant-label (assoc :variant-label variant-label)
                                 article (assoc :article article)
                                 (seq own) (assoc :barcodes own)
                                 unit (assoc :unit unit))})
                     (for [product products :when (hit? (:name product))]
                       {:kind "product" :id (:product-id product) :label (:name product)
                        :fill (cond-> {:product-id (:product-id product) :product-name (:name product)}
                                (warehouse-prefill facts product) (assoc :warehouse-id (warehouse-prefill facts product)))})))
        exact    (found #(str/includes? (key-of %) query))]
    (vec (take 20 (if (seq exact) exact (map #(assoc % :fuzzy true) (found #(typo? text % true))))))))


;; Every product, stock item, barcode and warehouse of the workspace, archived included, for resolving typed names
;; and labelling ids on the stock page.
(defreadmodel draft-catalogue
  {:input [:map] :output :map :policy ::records/workspace-member
   :cofx  [[:catalogue :tover.inventory.entries.model/catalogue (constantly {})]]}
  [{:keys [catalogue]} _]
  catalogue)
