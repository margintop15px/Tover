(ns tover.marketplace.products.guard
  "Board chapter 42 · the Mapping Guard's rules: notice an identity-relevant change of a confirmed mapping.

  `reasons` compares a confirmed mapping's identity basis with the listing and stock item as they are now, by the
  board's named rules. Renames, articles, prices, cost and descriptive attributes match none. Intake shows each
  reason as a finding on the operation's row (`Ozon listing changed`); nothing suspends a mapping any more.

  Every before and after value is text (or nil), so reasons compare equal across reads."
  (:require
    [clojure.string :as str]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.sync.observations :as observations]))


(def rules
  "The board's rules, in the order reasons are listed."
  ["listing-identity-changed" "barcode-moved" "item-identity-changed" "item-archived"])


(def Rule
  (into [:enum] rules))


(def max-text
  "Longest before or after value; a longer one ends in `…`."
  500)


(def max-reasons
  "Most reasons a mapping names; the rest merge into a last `+N more` reason. Keeps the findings an import row
  stores (\"Ozon listing changed\") within their limits, so a large change is still noted."
  100)


(def Reason
  [:map [:rule Rule] [:before [:maybe [:string {:max max-text}]]] [:after [:maybe [:string {:max max-text}]]]])


(defn- text
  {:malli/schema [:=> [:cat :any] [:maybe :string]]}
  [value]
  (some-> value str str/trim not-empty))


(defn- capped
  {:malli/schema [:=> [:cat :any] [:maybe :string]]}
  [value]
  (when-let [t (text value)]
    (if (> (count t) max-text) (str (subs t 0 (dec max-text)) "…") t)))


(defn fit
  "At most `max-reasons` reasons: the first ones, then one `+N more` reason of the next one's rule."
  {:malli/schema [:=> [:cat [:sequential Reason]] [:vector Reason]]}
  [reasons]
  (let [reasons (vec reasons)]
    (if (<= (count reasons) max-reasons)
      reasons
      (let [kept (subvec reasons 0 (dec max-reasons))
            rest (subvec reasons (dec max-reasons))]
        (conj kept {:rule (:rule (first rest)) :before nil :after (str "+" (count rest) " more")})))))


(defn- read-or
  "The parsed JSON text, or `fallback` when it is blank, unreadable or not what `ok?` accepts."
  {:malli/schema [:=> [:cat [:maybe :string] [:fn fn?] :any] :any]}
  [text ok? fallback]
  (let [value (try (observations/read-json text) (catch Exception _ nil))]
    (if (ok? value) value fallback)))


(defn- basis-of
  "The mapping's identity basis; an unreadable one is empty, so every rule sees a change (fails closed)."
  {:malli/schema [:=> [:cat :map] :map]}
  [mapping]
  (let [basis (read-or (:identity-basis mapping) map? {})]
    (update basis :attributes #(if (map? %) (update-vals % (fn [v] (if (sequential? v) v [v]))) {}))))


(defn catalogue-index
  "The catalogue as the guard reads it, built once for many mappings."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [products stock-items barcodes definitions]}]
  {::items       (into {} (map (juxt :stock-item-id identity)) stock-items)
   ::products    (into {} (map (juxt :product-id identity)) products)
   ::owners      (candidates/barcode-products barcodes stock-items)
   ::definitions (vec definitions)})


(defn- attribute-names
  {:malli/schema [:=> [:cat [:sequential :map]] [:map-of :string :string]]}
  [definitions]
  (reduce (fn [names {:keys [attribute-id name]}]
            (let [id (str attribute-id)]
              (if (or (contains? names id) (str/blank? name)) names (assoc names id (str/trim name)))))
          {} definitions))


(defn- reason
  {:malli/schema [:=> [:cat :string :any :any] Reason]}
  [rule before after]
  {:rule rule :before (capped before) :after (capped after)})


(defn- values-text
  {:malli/schema [:=> [:cat [:maybe [:sequential :any]] [:maybe :string]] [:maybe :string]]}
  [values label]
  (when (seq values) (str label ": " (str/join ", " values))))


(defn- listing-reasons
  "Variant attributes (by id, as `candidates/separating-attributes` decides now) and the pack."
  {:malli/schema [:=> [:cat :map :map [:sequential :map]] [:vector Reason]]}
  [basis current definitions]
  (let [separating? (candidates/separating-attributes definitions)
        names       (attribute-names definitions)
        before      (update-keys (:attributes basis {}) name)
        after       (:attributes current)
        ids         (sort (filter separating? (into (set (keys before)) (keys after))))]
    (into (vec (for [id    ids
                     :let  [b (get before id) a (get after id) label (get names id id)]
                     :when (not= (sort (map str b)) (sort a))]
                 (reason "listing-identity-changed" (values-text b label) (values-text a label))))
          (when (not= (text (:pack basis)) (text (:pack current)))
            [(reason "listing-identity-changed" (:pack basis) (:pack current))]))))


(defn- archived?
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :boolean]}
  [item product]
  (boolean (or (nil? item) (= "archived" (:status item)) (contains? #{"archived" "deleted"} (:status product)))))


(defn- product-label
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :string]]}
  [products product-id]
  (or (text (:name (get products product-id))) product-id))


(defn reasons
  "The rules a mapping matches now: `[{:rule :before :after}]`, in rule order. `facts` holds the `:listing` (identifiers
  and attributes parsed) and the `:catalogue` (products, stock items, barcodes and the connection's attribute
  definitions), or its `catalogue-index` as `::index`. A missing item counts as archived."
  {:malli/schema [:=> [:cat :map :map] [:vector Reason]]}
  [{:keys [listing catalogue] ::keys [index]} mapping]
  (let [{::keys [items owners definitions] :as index} (or index (catalogue-index catalogue))
        products (::products index)
        item (get items (:stock-item-id mapping))
        product-id (:product-id item)
        definitions (filterv #(= (:connection-id listing) (:connection-id %)) definitions)
        basis (basis-of mapping)
        current (candidates/identity-basis listing definitions item)
        barcodes (sort (distinct (keep #(when (and (= "barcode" (:type %)) (not (false? (:active %))))
                                          (candidates/usable-barcode (:value %)))
                                       (:identifiers listing))))]
    (vec (concat
           (listing-reasons basis current definitions)
           (when item
             (for [barcode barcodes
                   owner   (sort (disj (get owners barcode #{}) product-id))]
               (reason "barcode-moved" (str barcode " · " (product-label products product-id))
                       (str barcode " · " (product-label products owner)))))
           (when item
             (for [k     [:unit :variant-label]
                   :when (not= (text (get basis k)) (text (get item k)))]
               (reason "item-identity-changed" (get basis k) (get item k))))
           (when (archived? item (get products product-id))
             [(reason "item-archived" "active" (if item "archived" "missing"))])))))
