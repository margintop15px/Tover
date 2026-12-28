(ns tover.inventory.acceptance.model
  "Board chapters 17, 14 and 32a · Accepted inventory history: one acceptance, its record revisions and their lines."
  (:require
    [bel.core :refer [defcommand defevent defmodel defreadmodel]]
    [bel.runtime :as runtime]
    [bel.validation :as validation]
    [clojure.string :as str]
    [clojure.walk :as walk]
    [tover.catalogues.records :as records :refer [Id]]
    [tover.inventory.changes :as changes]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.movements :as movements]
    [tover.inventory.openings :as openings]
    [tover.inventory.stock-items.model :as stock-items]
    [tover.inventory.valuation :as valuation]
    [tover.marketplace.provenance :as provenance]
    [tover.workspaces.currency.model :as currency])
  (:import
    [java.security MessageDigest]))


(def Acceptance
  [:map [:acceptance-id Id] [:actor :uuid] [:recorded-at validation/Instant] [:record-count [:int {:min 0}]]])


(def Record
  "Id is `record-id#revision`; a later revision of the same record supersedes the earlier one."
  [:map
   [:record-revision-id Id]
   [:record-id Id]
   [:revision [:int {:min 1}]]
   [:acceptance-id {:bel/ref ::acceptances} Id]
   [:kind entries/kinds]
   [:occurred-at validation/Instant]
   [:sequence [:int {:min 0}]]
   [:amends {:optional true} Id]
   [:cancelled :boolean]
   [:reason {:optional true} :string]
   [:supplier-id {:optional true :bel/ref :tover.catalogues.suppliers.model/suppliers} Id]
   [:store-id {:optional true :bel/ref :tover.catalogues.stores.model/stores} Id]
   ;; Payment only.
   [:direction {:optional true} [:enum "in" "out"]]
   [:amount {:optional true} :string]])


(def RecordLine
  "Id is `record-revision-id/position`. Money is an exact decimal string in the workspace currency. A Correction line
  carries the counted balance instead of a change; replay derives its change."
  [:map
   [:record-line-id Id]
   [:record-revision-id {:bel/ref ::records} Id]
   [:position [:int {:min 0}]]
   [:stock-item-id {:bel/ref :tover.inventory.stock-items.model/stock-items} Id]
   [:warehouse-id {:bel/ref :tover.catalogues.warehouses.model/warehouses} Id]
   [:quantity-change {:optional true} :int]
   [:counted-quantity {:optional true} [:int {:min 0}]]
   [:unit-cost {:optional true} :string]
   [:unit-price {:optional true} :string]
   ;; The entering half of a transfer or defect: the position of the leaving half whose average cost it takes.
   [:carry-from {:optional true} [:int {:min 0}]]])


(defevent inventory-changes-accepted {:schema Acceptance})
(defevent inventory-record-accepted {:schema Record})
(defevent operation-amended {:schema Record})
(defevent operation-cancelled {:schema Record})
(defevent inventory-record-line-accepted {:schema RecordLine})


(defmodel acceptances
  {:id     :acceptance-id
   :store  :catalogue
   :schema Acceptance
   :policy ::records/workspace-member
   :events {::inventory-changes-accepted {:create [:actor :recorded-at :record-count]}}})


(def ^:private record-fields
  [:record-id :revision :acceptance-id :kind :occurred-at :sequence :amends :cancelled :reason :supplier-id :store-id :direction
   :amount])


(defmodel records
  {:id     :record-revision-id
   :store  :catalogue
   :schema Record
   :policy ::records/workspace-member
   :events {::inventory-record-accepted {:create record-fields}
            ::operation-amended         {:create record-fields}
            ::operation-cancelled       {:create record-fields}}})


(defmodel record-lines
  {:id     :record-line-id
   :store  :catalogue
   :schema RecordLine
   :policy ::records/workspace-member
   :events {::inventory-record-line-accepted {:create [:record-revision-id :position :stock-item-id :warehouse-id
                                                       :quantity-change :counted-quantity :unit-cost :unit-price :carry-from]}}})


(defn record-revision-id
  {:malli/schema [:=> [:cat :string [:int {:min 1}]] :string]}
  [record-id revision]
  (str record-id "#" revision))


(defn record-line-id
  {:malli/schema [:=> [:cat :string [:int {:min 0}]] :string]}
  [record-revision-id position]
  (str record-revision-id "/" position))


(defmethod runtime/coeffect ::history
  [_ context _]
  ;; Every accepted record revision with its acceptance time and actor, and every accepted line, for `valuation/replay`.
  ;; ponytail: full scan per read; add a per-pair index when history grows large.
  (let [accepted (into {} (map (juxt :acceptance-id #(select-keys % [:recorded-at :actor])))
                       (records/all-records context ::acceptances :acceptance-id))]
    {:records (mapv #(merge % (get accepted (:acceptance-id %))) (records/all-records context ::records :record-revision-id))
     :lines   (records/all-records context ::record-lines :record-line-id)}))


;; Review


(def Selection
  "`ordered?`: the member confirmed `order` for entries that share a stock item, warehouse and second."
  [:map [:selection [:vector [:map [:entry-id Id] [:revision [:int {:min 1}]]]]] [:order [:vector Id]]
   [:ordered? {:optional true} :boolean]])


(def Problem changes/Problem)


(defn text-key
  "The key a name resolves by: trimmed, inner whitespace collapsed, case-insensitive."
  {:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  [text]
  (when-not (str/blank? text) (records/name-key (str/replace (str/trim text) #"\s+" " "))))


(defn name-index
  "Existing products or warehouses (`rows`) by the key of their name, to `id-key`: what a new name on a line resolves
  to at acceptance. Every status counts; an archived match blocks at review instead of creating a duplicate."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]] :keyword] [:map-of :string :string]]}
  [rows id-key]
  (into {} (keep (fn [row] (when-let [k (text-key (:name row))] [k (get row id-key)]))) rows))


(defn- by
  {:malli/schema [:=> [:cat :keyword [:sequential :map]] :map]}
  [k rows]
  (into {} (map (juxt k identity)) rows))


(defn- resolve-lines
  "Every selected line with resolved ids: existing records by id or exact name (an item by product and variant),
  otherwise deterministic new ids shared by the batch: `product:`/`warehouse:`/`item:` + the first line id proposing it."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:vector :map]]}
  [{:keys [products warehouses stock-items]} entries]
  (let [all       (for [{:keys [entry-id] :as entry} entries line (:lines entry)] (assoc line :entry-id entry-id :entry entry))
        products  (name-index products :product-id)
        stores    (name-index warehouses :warehouse-id)
        variant   (fn [line] [(:product-id line) (text-key (:variant-label line))])
        items     (into {} (for [i stock-items :when (= "active" (:status i))] [(variant i) (:stock-item-id i)]))
        first-id  (fn [key-fn lines] (reduce (fn [m {:keys [line-id] :as line}]
                                               (let [k (key-fn line)]
                                                 (if (and k (not (contains? m k))) (assoc m k line-id) m)))
                                             {} (sort-by :line-id lines)))
        new-prods (first-id (comp text-key :product-name) all)
        new-whs   (first-id (comp text-key :warehouse-name) all)
        resolved  (mapv (fn [{:keys [stock-item-id product-id product-name warehouse-id warehouse-name] :as line}]
                          (let [pk (text-key product-name) wk (text-key warehouse-name)]
                            (cond-> line
                              (and (not warehouse-id) wk) (assoc :warehouse-id (or (stores wk) (str "warehouse:" (new-whs wk)))
                                                                 :new-warehouse? (not (stores wk)))
                              (and (not stock-item-id) (not product-id) pk) (assoc :product-id (or (products pk) (str "product:" (new-prods pk)))
                                                                                   :new-product? (not (products pk))))))
                        all)
        new-items (first-id #(when-not (:stock-item-id %) (variant %)) resolved)]
    (mapv (fn [{:keys [stock-item-id] :as line}]
            (cond
              stock-item-id line
              ;; Board 17, 2026-12-02: a picked product's existing label; the review checks its article.
              (items (variant line)) (assoc line :stock-item-id (items (variant line)) :matched-variant? true)
              :else (assoc line :stock-item-id (str "item:" (new-items (variant line))) :new-item? true)))
          resolved)))


(defn- with-suppliers
  "A purchase naming a new supplier gets `supplier:` + the first entry id proposing that name, shared by the batch."
  {:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  [entries]
  (let [new-key  #(when-not (:supplier-id %) (text-key (:supplier-name %)))
        first-id (reduce (fn [m e] (let [k (new-key e)] (if (and k (not (contains? m k))) (assoc m k (:entry-id e)) m)))
                         {} (sort-by :entry-id entries))]
    (mapv #(if-let [k (new-key %)] (assoc % :supplier-id (str "supplier:" (first-id k)) :new-supplier? true) %) entries)))


(defn- new-suppliers
  "One proposing entry per new supplier id, the first by entry id."
  {:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  [lines]
  (->> (keep #(when (:new-supplier? (:entry %)) (:entry %)) lines)
       (sort-by :entry-id)
       (reduce (fn [m e] (if (contains? m (:supplier-id e)) m (assoc m (:supplier-id e) e))) (sorted-map))
       vals
       vec))


(defn- registrations
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:vector :map]]}
  [{:keys [products]} lines]
  (let [names (merge (into {} (map (juxt :product-id :name)) products)
                     (reduce #(if (and (:new-product? %2) (not (contains? %1 (:product-id %2))))
                                (assoc %1 (:product-id %2) (str/trim (:product-name %2)))
                                %1)
                             {} lines))]
    (->> (concat
           (for [e (new-suppliers lines)] {:type :supplier :id (:supplier-id e) :label (str/trim (:supplier-name e))})
           (for [l lines :when (:new-warehouse? l)] {:type :warehouse :id (:warehouse-id l) :label (str/trim (:warehouse-name l))})
           (for [l lines :when (:new-product? l)] {:type :product :id (:product-id l) :label (names (:product-id l))})
           (for [l lines :when (:new-item? l)]
             {:type  :stock-item :id (:stock-item-id l)
              :label (str (names (:product-id l)) (when-let [v (some-> (:variant-label l) str/trim not-empty)] (str " / " v)))})
           (for [l lines :when (:new-item? l) code (:barcodes l)]
             {:type :barcode :id (str (:stock-item-id l) "|" code) :label code}))
         (reduce (fn [[seen out] r] (if (seen [(:type r) (:id r)]) [seen out] [(conj seen [(:type r) (:id r)]) (conj out r)]))
                 [#{} []])
         second)))


(defn- problem
  {:malli/schema [:=> [:cat :map :keyword [:? :map]] Problem]}
  ([line code] (problem line code {}))
  ([line code data] (merge {:entry-id (:entry-id line) :line-id (:line-id line) :code code} data)))


(defn- present
  {:malli/schema [:=> [:cat :map] :map]}
  [m]
  (into {} (remove (comp nil? val)) m))


(defn- unknown-units
  "New items whose unit is not in the list; a draft saved before the list may hold one."
  {:malli/schema [:=> [:cat [:sequential :map]] [:sequential Problem]]}
  [lines]
  (for [{:keys [new-item? unit] :as line} lines
        :let [unit (some-> unit str/trim not-empty)]
        :when (and new-item? unit (not (:new-counterpart? line)) (not (stock-items/unit? unit)))]
    (problem line :unknown-unit)))


(defn- tentative
  "Selected entries as record revisions, and their signed lines (`movements/expand`) as record lines, in reviewed
  order, recorded `now`. A payment is a record without lines; an amending entry is the next revision of its `:target`;
  a cancellation has no facts but its target's kind and instant."
  {:malli/schema [:=> [:cat [:sequential :map] [:sequential :map] [:sequential :string] :any] :map]}
  [entries lines order now]
  (let [position (zipmap order (range))
        grouped  (group-by :entry-id lines)
        identity (fn [{:keys [entry-id target]}]
                   (let [record-id (:record-id target entry-id)
                         revision  (inc (:revision target 0))]
                     {:record-revision-id (record-revision-id record-id revision) :record-id record-id :revision revision}))
        revision (into {} (map (juxt :entry-id (comp :record-revision-id identity))) entries)]
    {:records (vec (for [{:keys [entry-id kind occurred-at reason supplier-id store-id direction amount amends cancel target] :as entry} entries
                         :when (or cancel (= "payment" kind) (grouped entry-id))]
                     (merge (identity entry)
                            (present {:kind        kind                  :occurred-at (if cancel (:occurred-at target) occurred-at)
                                      :sequence    (position entry-id 0) :cancelled   (boolean cancel) :recorded-at now
                                      :amends      amends                :reason      reason
                                      :supplier-id supplier-id           :store-id    store-id :direction           direction :amount amount}))))
     :lines   (vec (for [[entry-id ls] grouped
                         [index line]  (map vector (range) ls)]
                     (present {:record-line-id     (record-line-id (revision entry-id) index)
                               :record-revision-id (revision entry-id) :position       index
                               :stock-item-id      (:stock-item-id line) :warehouse-id (:warehouse-id line)
                               (if (= "correction" (:kind (:entry line))) :counted-quantity :quantity-change)
                               (if (= "correction" (:kind (:entry line))) (:quantity line) (:change line))
                               :unit-cost          (:unit-cost line) :unit-price       (:unit-price line)   :carry-from (:carry-from line)})))}))


(defn- opening-problems
  "At most one effective opening per pair, first in its timeline (`openings/problems`), over the resolved `lines`."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:sequential Problem]]}
  [history lines]
  (openings/problems history (for [ls (vals (group-by :entry-id lines))] (assoc (:entry (first ls)) :lines ls))))


(defn- counts-without-history
  "A count needs accepted history for its pair, or an opening in the same selection; the first count is an opening."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:sequential Problem]]}
  [history lines]
  (let [known (into (set (map (juxt :stock-item-id :warehouse-id) (:lines history)))
                    (comp (filter #(= "opening" (:kind (:entry %)))) (map (juxt :stock-item-id :warehouse-id)))
                    lines)]
    (for [line  lines
          :when (and (= "correction" (:kind (:entry line))) (not (known [(:stock-item-id line) (:warehouse-id line)])))]
      (problem line :count-without-history))))


(defn- units-required
  "Board `Stock Item Updated`: a quantity-bearing line needs its item's unit, set before or in the same selection."
  {:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :map]] [:sequential Problem]]}
  [facts lines changes]
  (let [{:keys [items]} (changes/produce facts lines changes)]
    (for [line lines :when (str/blank? (:unit (items (:stock-item-id line))))]
      (problem line :unit-required))))


(defn- order-free?
  "A line whose place among others of its second changes neither the resulting quantity nor the value: it leaves at
  the average or enters without a cost of its own. A count, a costed line, an entering half and a production output
  do depend on what came before them."
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [change unit-cost carry-from entry]}]
  (boolean (and change
                (or (neg? change)
                    (not (or unit-cost carry-from (= "production" (:kind entry))))))))


(defn- ties
  "Board chapter 17: entries other than openings on one stock item and warehouse at the same second need the member's
  explicit order when the result depends on it; when every line is `order-free?` they keep the submitted order. An
  opening always comes first in its timeline, so it ties with nothing; a revision at an unchanged instant keeps its
  accepted place."
  {:malli/schema [:=> [:cat [:sequential :map]] [:sequential Problem]]}
  [lines]
  (for [[[item warehouse at] ls] (group-by (juxt :stock-item-id :warehouse-id (comp :occurred-at :entry))
                                           (remove (fn [{{:keys [kind occurred-at target]} :entry}]
                                                     (or (= "opening" kind) (and target (= occurred-at (:occurred-at target)))))
                                                   lines))
        :let [tied (vec (distinct (map :entry-id ls)))]
        :when                    (and at (< 1 (count tied)) (not-every? order-free? ls))
        entry-id                 tied]
    {:entry-id entry-id :line-id nil :code :order-required :stock-item-id item :warehouse-id warehouse :tied tied}))


(defn- picked-changes
  {:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  [picked]
  (vec (for [{:keys [entry-id changes]} picked change changes] (assoc change :entry-id entry-id))))


(defn- item-events
  "Catalogue facts turning the current stock items into the produced ones; each fact takes the next revision."
  {:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :map]] [:vector :map]]}
  [{:keys [stock-items barcodes] :as facts} lines changes]
  (let [{:keys [items codes]} (changes/produce facts lines changes)
        current               (by :stock-item-id stock-items)
        before                (set (map (juxt :stock-item-id :barcode) barcodes))
        value                 #(some-> % str/trim not-empty)]
    (vec (mapcat
           (fn [item]
             (let [was    (current item)
                   now    (items item)
                   fields (present {:variant-label (value (:variant-label now)) :article (value (:article now)) :unit (value (:unit now))
                                    :store-id      (value (:store-id now))})
                   facts  (concat
                            (when (not= fields (present (select-keys was [:variant-label :article :unit :store-id])))
                              [[::stock-items/stock-item-updated (assoc fields :stock-item-id item)]])
                            (when (not= (:product-id now) (:product-id was))
                              [[::stock-items/stock-item-moved (present {:stock-item-id item              :previous-product-id (:product-id was)
                                                                         :product-id    (:product-id now) :variant-label       (:variant-label fields)})]])
                            (when (not= (:status now) (:status was))
                              [[(if (= "archived" (:status now)) ::stock-items/stock-item-archived ::stock-items/stock-item-restored)
                                {:stock-item-id item :status (:status now)}]]))
                   pairs  (fn [s] (sort (filter #(= item (first %)) s)))]
               (concat
                 (map-indexed (fn [i [type data]] {:type type :data (assoc data :revision (+ (:revision was) 1 i))}) facts)
                 (for [[_ code] (pairs (remove codes before))]
                   {:type ::stock-items/stock-item-barcode-removed :data {:barcode-id (stock-items/barcode-id item code)}})
                 (for [[_ code] (pairs (remove before codes))]
                   {:type ::stock-items/stock-item-barcode-assigned
                    :data {:barcode-id (stock-items/barcode-id item code) :stock-item-id item :barcode code}}))))
           (distinct (map :stock-item-id changes))))))


(defn- sha256
  {:malli/schema [:=> [:cat :string] :string]}
  [text]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes text "UTF-8")))))


(defn fingerprint
  "What the review saw: the selection and order, the selected entries, referenced and same-named catalogue records
  (suppliers and stores included), owners of the barcodes and articles used, accepted lines on the affected pairs with
  every revision of their records, the revisions of the amended records, the currency, and the import rows and source
  acceptances of the selection. `replaced` are the accepted lines of the amended records."
  {:malli/schema [:=> [:cat :map Selection [:sequential :map] [:sequential :map] [:sequential :map]] :string]}
  [{:keys [products warehouses stock-items barcodes history currency entries suppliers] :as facts} selection lines changes replaced]
  (let [ids      (fn [k] (set (concat (keep k lines) (keep k changes))))
        names    (set (keep (comp text-key :product-name) lines))
        stores   (set (keep (comp text-key :warehouse-name) lines))
        codes    (set (concat (mapcat :barcodes lines) (mapcat :barcodes-added changes)))
        articles (set (keep (comp text-key :article) lines))
        pairs    (set (map (juxt :stock-item-id :warehouse-id) (concat lines replaced)))
        picked   (set (map :entry-id (:selection selection)))
        chosen   (filter (comp picked :entry-id) entries)
        touching (filter #(pairs [(:stock-item-id %) (:warehouse-id %)]) (:lines history))
        seen     (into (set (map :record-revision-id touching)) (keep :amends) chosen)
        owners   (set (keep #(when (seen (:record-revision-id %)) (:record-id %)) (:records history)))
        sellers  (set (keep :supplier-id chosen))
        named    (set (keep (comp text-key :supplier-name) chosen))
        shops    (set (keep :store-id chosen))]
    ;; Canonical text: `pr-str` of equal maps differs with key order, and of an Instant with its identity hash.
    (sha256 (pr-str (walk/postwalk #(cond (map? %) (into (sorted-map) %) (inst? %) (str %) :else %)
                                   [(:selection selection) (:order selection) (boolean (:ordered? selection))
                                    (sort-by :entry-id (filter (comp picked :entry-id) entries))
                                    (sort-by :product-id (filter #(or ((ids :product-id) (:product-id %)) (names (text-key (:name %)))) products))
                                    (sort-by :warehouse-id (filter #(or ((ids :warehouse-id) (:warehouse-id %)) (stores (text-key (:name %)))) warehouses))
                                    (sort-by :stock-item-id (filter #(or ((ids :stock-item-id) (:stock-item-id %)) (articles (text-key (:article %)))) stock-items))
                                    (sort-by :barcode-id (filter #(or (codes (:barcode %)) ((ids :stock-item-id) (:stock-item-id %))) barcodes))
                                    (sort (map :record-line-id touching))
                                    ;; A cancellation has no lines, so the revisions of those records count too.
                                    (sort (keep #(when (owners (:record-id %)) (:record-revision-id %)) (:records history)))
                                    currency
                                    (sort-by :supplier-id (filter #(or (sellers (:supplier-id %)) (named (text-key (:name %)))) suppliers))
                                    (sort-by :store-id (filter (comp shops :store-id) (:stores facts)))
                                    (provenance/review-facts (:provenance facts) lines chosen)])))))


(defn- pair
  {:malli/schema [:=> [:cat :map] [:tuple :any :any]]}
  [{:keys [stock-item-id warehouse-id]}]
  [stock-item-id warehouse-id])


(defn- pending-openings
  "Board 17 § Select the opening a sale needs · the id of the opening among the `unselected` entries, by pair of the
  selection's resolved `lines`. Everything is resolved together, so new names meet new names; ids proposed for new
  records depend on the batch, hence each line's pair here is matched with its pair there."
  {:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :map]] [:map-of :any :string]]}
  [facts lines unselected]
  (let [openings (filter #(and (= "opening" (:kind %)) (not (:cancel %))) unselected)]
    (if (empty? openings)
      {}
      (let [source        (group-by :entry-id lines)
            unresolved    (fn [line] (cond-> (dissoc line :entry :entry-id)
                                       (:new-item? line) (dissoc :stock-item-id)
                                       (:new-product? line) (dissoc :product-id)
                                       (:new-warehouse? line) (dissoc :warehouse-id)))
            picked        (for [id (distinct (map :entry-id lines))] (assoc (:entry (first (source id))) :lines (mapv unresolved (source id))))
            together      (resolve-lines facts (concat picked openings))
            [ours theirs] (split-at (count lines) together)
            offered       (into {} (map (juxt pair :entry-id)) theirs)]
        (into {} (keep (fn [[mine joint]] (when-let [id (offered (pair joint))] [(pair mine) id])))
              (map vector (mapcat source (distinct (map :entry-id lines))) ours))))))


(defn review
  "The exact effects of accepting `selection` in `order` now: before/after per affected pair, required registrations,
  blocking problems, non-blocking warnings and the fingerprint acceptance must match (nil when `facts` say `:fingerprint? false`, for a caller
  that never compares it). Nothing here is stored."
  {:malli/schema [:=> [:cat :map Selection] :map]}
  [{:keys [entries history now] :as facts} {:keys [selection order ordered?] :as input}]
  (let [compact  (fn [m] (into {} (remove (comp nil? val)) m))
        pending  (by :entry-id (map #(update (compact %) :lines (partial mapv compact)) entries))
        changed  (for [{:keys [entry-id revision]} selection
                       :when (not= revision (:revision (pending entry-id)))]
                   {:entry-id entry-id :line-id nil :code :entry-changed})
        picked   (for [{:keys [entry-id revision]} selection
                       :let [{:keys [amends] :as entry} (pending entry-id)]
                       :when (and entry (= revision (:revision entry)))]
                   (cond-> entry amends (assoc :target (entries/latest-revision history amends))))
        amended  (concat (for [entry picked :let [code (entries/target-problem history entry)] :when code]
                           {:entry-id (:entry-id entry) :line-id nil :code code})
                         (for [[target es] (group-by (comp :record-id :target) picked) :when (and target (< 1 (count es))) entry es]
                           {:entry-id (:entry-id entry) :line-id nil :code :target-not-current}))
        replaced (mapcat (comp :lines :target) picked)
        status   (entries/status-index (assoc facts :costs (entries/opening-costs history picked (:seller-costs facts))))
        blocked  (for [entry picked {:keys [code line-id field]} (entries/blockers entry (:lines entry) status)]
                   (let [incomplete? (#{:quantity-missing :warehouse-missing :item-missing :unit-cost-missing :occurred-at-missing} code)]
                     (cond-> {:entry-id (:entry-id entry) :line-id line-id :field field :code (if incomplete? :entry-incomplete code)}
                       ;; The missing fact, so the member is told what to fill in.
                       incomplete? (assoc :cause code))))
        future   (for [{:keys [entry-id occurred-at]} picked :when (and occurred-at (pos? (compare occurred-at now)))]
                   {:entry-id entry-id :line-id nil :code :future-occurrence})
        sellers  (with-suppliers picked)
        standing (update history :records entries/without-records (into #{} (keep :amends) picked))
        lines    (resolve-lines facts (map #(assoc % :lines (movements/expand % (partial movements/counterpart (:stock-items facts)))) sellers))
        ;; A name that resolves to an archived product or warehouse blocks like a reference to it: no duplicate is made.
        ;; A deleted one cannot be restored, so it does not block here.
        named    (for [line lines
                       [new? id-key index field] [[:new-product? :product-id :products :product-name]
                                                  [:new-warehouse? :warehouse-id :warehouses :warehouse-name]]
                       :let [status-of (get-in status [index (get line id-key)])]
                       :when (and (false? (get line new?)) (= "archived" status-of))]
                   {:entry-id (:entry-id line) :line-id (:line-id line) :field field :code :archived-reference})
        ;; Board 17, 2026-12-02: on an imported line, a picked product's existing variant is that item only when the
        ;; articles match too (trimmed; both blank match); otherwise the member picks the item or renames the variant.
        article  #(or (some-> % str/trim) "")
        variants (for [line  lines
                       :when (and (:matched-variant? line) (re-find #"^(import|opening):" (str (:entry-id line))))
                       :let  [have (article (:article (some #(when (= (:stock-item-id line) (:stock-item-id %)) %) (:stock-items facts))))]
                       :when (not= have (article (:article line)))]
                   {:entry-id      (:entry-id line)      :line-id (:line-id line) :field :variant-label :code :variant-article-differs
                    :stock-item-id (:stock-item-id line) :article have})
        blocked  (distinct (concat amended blocked named variants))
        usable   (if (seq blocked) [] lines)
        changes  (if (seq blocked) [] (picked-changes picked))
        proposed (tentative (if (seq blocked) [] sellers) usable order now)
        before   (valuation/replay (:records history) (:lines history))
        after    (valuation/replay (into (:records history) (:records proposed)) (into (:lines history) (:lines proposed)))
        pairs    (distinct (map pair (concat usable (when (empty? blocked) replaced))))
        problems (vec (distinct (concat changed blocked future
                                        (opening-problems standing usable)
                                        (provenance/acceptance-problems (:provenance facts) usable picked)
                                        (changes/uniqueness facts usable)
                                        (unknown-units usable)
                                        (counts-without-history history usable)
                                        (units-required facts usable changes)
                                        (when-not ordered? (ties usable))
                                        (changes/problems facts usable changes after))))
        ;; A balance below zero never blocks acceptance; the member is told about each, on the selected line that
        ;; takes it there (else one on that stock, else the first entry), with the pending opening left unselected. Only stock the selection touches counts:
        ;; accepted history already below zero elsewhere is not this submit's warning.
        touched  (set pairs)
        below    (vals (reduce (fn [found {:keys [balance-after] :as step}]
                                 (let [p (pair step)]
                                   (cond-> found (and (neg? (or balance-after 0)) (touched p) (not (contains? found p))) (assoc p step))))
                               (array-map) (:steps after)))
        opening  (if (seq below) (pending-openings facts usable (remove (comp (set (map :entry-id selection)) :entry-id) (vals pending))) {})
        warnings (vec (for [{:keys [record-revision-id position] :as step} below]
                        (let [of-step? (comp #{record-revision-id} :record-revision-id)
                              record   (some #(when (of-step? %) %) (:records proposed))
                              entry-id (some #(when (= (:record-id record) (get-in % [:target :record-id] (:entry-id %))) (:entry-id %)) picked)
                              pair?    #(= (pair step) (pair %))
                              ;; `tentative` numbers a record's lines in the order of the entry's expanded lines; a
                              ;; line that does not hold the pair is not trusted, and the warning marks the entry.
                              line     (if entry-id
                                         (some-> (nth (filter #(= entry-id (:entry-id %)) usable) position nil) (#(when (pair? %) %)))
                                         (some #(when (pair? %) %) usable))
                              needed   (opening (pair step))]
                          (cond-> {:entry-id      (or entry-id (:entry-id line) (first order)) :line-id (:line-id line)      :code :negative-balance
                                   :stock-item-id (:stock-item-id step) :warehouse-id                   (:warehouse-id step)
                                   :occurred-at   (some #(when (of-step? %) (:occurred-at %)) (concat (:records proposed) (:records history)))}
                            needed (assoc :opening-entry-id needed)))))]
    {:valid?        (and (empty? problems) (seq selection) (= (set order) (set (map :entry-id selection))))
     :effects       (vec (for [[item warehouse :as pair] pairs
                               :let [b (get-in before [:balances pair]) a (get-in after [:balances pair])]]
                           {:stock-item-id   item :warehouse-id warehouse
                            :quantity-before (:quantity b 0)               :quantity-after (:quantity a 0)
                            :value-before    (if b (valuation/value b) 0M) :value-after    (if a (valuation/value a) 0M)}))
     :registrations (registrations facts usable)
     :problems      problems
     :warnings      warnings
     :lines         usable
     :records       proposed
     :item-events   (item-events facts usable changes)
     :fingerprint   (when-not (false? (:fingerprint? facts)) (fingerprint facts input lines (picked-changes picked) replaced))}))


(defmethod runtime/coeffect ::now
  [_ _ _]
  (java.time.Instant/now))


(def review-facts
  [[:entries :tover.inventory.entries.model/pending (constantly {})]
   [:catalogue :tover.inventory.entries.model/catalogue (constantly {})]
   [:history ::history (constantly {})]
   [:provenance ::provenance/facts (constantly {})]
   ;; Marketplace 7: the Ozon listings and warehouses the selected import entries name, whose links acceptance saves.
   [:links ::provenance/links (fn [_ {:keys [selection]}] {:entry-ids (mapv :entry-id selection)})]
   [:seller-costs :tover.marketplace.products.model/seller-costs
    (fn [{:keys [entries]} {:keys [selection]}]
      (let [picked? (set (map :entry-id selection))
            picked  (filterv (comp picked? :entry-id) entries)]
        (entries/seller-costs-input (entries/opening-items picked) (entries/opening-listings picked))))]
   ;; Board 46: units travelling or returning block archiving their stock item.
   [:in-transit :tover.marketplace.transit.model/blocking (fn [{:keys [entries]} _] (entries/in-transit-input entries))]
   currency/row-fact])


(defn review-input
  "Facts as `review` takes them, from the coeffects in `review-facts`."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [entries catalogue history currency-row provenance links in-transit seller-costs]}]
  (merge catalogue {:seller-costs (or seller-costs {})
                    :entries      entries :history history :currency (currency/current currency-row)
                    :provenance   (cond-> provenance (seq links) (assoc :links links))
                    :in-transit   (or in-transit {})}))


(defreadmodel inventory-review
  {:input  Selection
   :output :map
   :policy ::records/workspace-member
   :cofx   (conj review-facts [:clock ::now (constantly {})])}
  [{:keys [clock] :as facts} input]
  (dissoc (review (assoc (review-input facts) :now clock) input) :lines :records :item-events))


;; Accept


(def Accept
  [:map [:workspace-id :uuid] [:acceptance-id Id] [:fingerprint [:string {:min 1}]]
   [:selection [:vector [:map [:entry-id Id] [:revision [:int {:min 1}]]]]] [:order [:vector Id]] [:ordered? {:optional true} :boolean]])


(def rejection
  "Review problem code to the `Accept Reviewed Inventory Changes` rejection it raises."
  {:entry-changed           [:review-outdated "The selection changed since the review. Review it again."]
   :entry-incomplete        [:review-outdated "A selected entry is incomplete. Review it again."]
   :future-occurrence       [:future-occurrence "An occurrence time is later than now."]
   :second-opening          [:second-opening "This stock item already has an opening in this warehouse."]
   :opening-not-first       [:second-opening "An opening must come first in its stock timeline."]
   :uniqueness-conflict     [:uniqueness-conflict "A barcode or article belongs to another product."]
   :duplicate-variant       [:uniqueness-conflict "This product already has a stock item with this variant."]
   :unknown-unit            [:validation "Choose a unit from the list."]
   :supplier-missing        [:validation "Choose a supplier."]
   :lines-missing           [:validation "Add at least one line."]
   :reason-missing          [:validation "Enter a reason."]
   :inputs-missing          [:validation "Add at least one input."]
   :outputs-missing         [:validation "Add at least one output."]
   :side-missing            [:validation "Choose input or output."]
   :direction-missing       [:validation "Choose received or paid."]
   :counterparty-missing    [:validation "Choose a supplier or store."]
   :amount-missing          [:validation "Enter an amount above 0."]
   :supplier-name-taken     [:supplier-name-taken "A supplier with this name already exists."]
   :archived-reference      [:archived-reference "Restore the archived record first."]
   :target-not-current      [:target-not-current "This operation changed since it was loaded. Review the latest values."]
   :already-cancelled       [:already-cancelled "This operation is already cancelled."]
   :count-without-history   [:validation "This stock has no history here. Declare opening stock first."]
   :unit-required           [:validation "Set the stock item's unit first."]
   :order-required          [:order-required "Entries for the same stock at the same second need an order."]
   :unit-locked             [:unit-locked "The unit is fixed once the item has stock history."]
   :field-conflict          [:field-conflict "Two selected entries change the same stock item field."]
   :move-conflict           [:move-conflict "The move would make a value belong to two products."]
   :restore-needs-product   [:restore-needs-product "Restore the product first."]
   :archive-blocked         [:archive-blocked "The item has stock or other pending work."]
   :fbo-warehouse-taken     [:validation "Already used for another Ozon warehouse."]
   :variant-article-differs [:validation "This variant exists with another article. Pick that stock item, or rename the variant."]
   :already-accepted        [:already-accepted "This operation is already accepted."]})


(defn- registration-events
  {:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  [lines]
  (let [trim  #(some-> % str/trim not-empty)
        first (fn [k pred] (vals (reduce #(if (and (pred %2) (not (contains? %1 (k %2)))) (assoc %1 (k %2) %2) %1) {} lines)))]
    (vec (concat
           (for [e (new-suppliers lines)]
             {:type :tover.catalogues.suppliers.model/supplier-registered
              :data {:supplier-id (:supplier-id e) :name (trim (:supplier-name e)) :status "active" :revision 1}})
           (for [l (sort-by :line-id (first :warehouse-id :new-warehouse?))]
             {:type :tover.catalogues.warehouses.model/warehouse-registered
              :data {:warehouse-id (:warehouse-id l) :name (trim (:warehouse-name l)) :status "active" :revision 1}})
           (for [l (sort-by :line-id (first :product-id :new-product?))]
             {:type :tover.catalogues.products.model/product-registered
              :data (present {:product-id  (:product-id l)  :name (trim (:product-name l)) :status "active" :revision 1
                              :category-id (:category-id l)})})
           ;; Lines naming one new product and variant share one item: register it, and each of its barcodes, once.
           (for [l (sort-by :line-id (first :stock-item-id :new-item?))]
             {:type ::stock-items/stock-item-registered
              :data (present {:stock-item-id   (:stock-item-id l)   :product-id (:product-id l)  :variant-label (trim (:variant-label l))
                              :article         (trim (:article l))  :unit       (trim (:unit l)) :store-id      (:store-id l)             :condition (:condition l "regular") :status "active"
                              :regular-item-id (:regular-item-id l) :revision   1})})
           (for [[item code] (distinct (for [l lines :when (:new-item? l) code (:barcodes l)] [(:stock-item-id l) code]))]
             {:type ::stock-items/stock-item-barcode-assigned
              :data {:barcode-id (stock-items/barcode-id item code) :stock-item-id item :barcode code}})))))


(defn plan
  "The events and effects of accepting `input` (`Accept`) reviewed on `facts` (`review-facts` with `:scope` and
  `:now`), recorded as `actor`; rejected like `Accept Reviewed Inventory Changes`. The workspace is checked by the
  caller. `fingerprint?` false skips the review fingerprint, for a caller that decides on the facts of its own
  commit; since Marketplace 7 accepts nothing automatically, every caller passes a member's fingerprint."
  {:malli/schema [:=> [:cat :map :map [:map [:actor :any] [:fingerprint? {:optional true} :boolean]]]
                  [:map [:events [:vector :map]] [:fx [:vector :any]]]]}
  [{:keys [scope now entries] :as facts} {:keys [acceptance-id fingerprint selection order] :as input}
   {:keys [actor fingerprint?] :or {fingerprint? true}}]
  (let [{:keys [problems lines records item-events] :as result} (review (assoc (review-input facts) :now now :fingerprint? fingerprint?)
                                                                        (select-keys input [:selection :order :ordered?]))]
    (when (and fingerprint? (not= fingerprint (:fingerprint result)))
      (records/fail! :review-outdated "Something the review saw changed. Review it again." {}))
    (when-let [{:keys [code] :as problem} (first problems)]
      (let [[type message] (rejection code [:review-outdated "Review it again."])]
        (records/fail! type message {:problem problem :problems problems})))
    (when-not (:valid? result)
      (records/fail! :review-outdated "The selection and order must match. Review it again." {}))
    (let [by-id             (by :entry-id entries)
          picked            (keep (comp by-id :entry-id) selection)
          ;; The catalogue after this acceptance, for the identity basis of the links it saves.
          items             (reduce (fn [m {{:keys [stock-item-id revision] :as data} :data}]
                                      (cond-> m (and stock-item-id revision)
                                              (update stock-item-id merge (select-keys data [:unit :variant-label :revision]))))
                                    (by :stock-item-id (:stock-items (:catalogue facts)))
                                    item-events)
          ;; Each accepted source operation and the links its lines resolve are recorded in the same commit.
          provenance-events (provenance/acceptance-events (assoc (:provenance (review-input facts)) :items items)
                                                          picked lines (:records records) actor now)]
      {:events (vec (concat
                      [{:type ::inventory-changes-accepted
                        :data {:acceptance-id acceptance-id :actor actor :recorded-at now :record-count (count (:records records))}}]
                      (registration-events lines)
                      item-events
                      (for [r (sort-by :sequence (:records records))]
                        {:type (cond (:cancelled r) ::operation-cancelled (:amends r) ::operation-amended :else ::inventory-record-accepted)
                         :data (-> r (dissoc :recorded-at) (assoc :acceptance-id acceptance-id))})
                      (for [l (:lines records)] {:type ::inventory-record-line-accepted :data l})
                      (for [entry-id order
                            :let     [revision (some #(when (= entry-id (:entry-id %)) (:revision %)) selection)]]
                        {:type :tover.inventory.entries.model/shared-inventory-entry-accepted
                         :data {:entry-id entry-id :status "accepted" :revision (inc revision)}})
                      provenance-events))
       :fx     (into (records/publish scope) (provenance/dirty-fx (map (comp :connection-id :data) provenance-events)))})))


(defcommand accept-reviewed-inventory-changes
  {:input  Accept
   :policy ::records/workspace-member
   :cofx   review-facts
   :emits  #{::inventory-changes-accepted ::inventory-record-accepted ::operation-amended ::operation-cancelled
             ::inventory-record-line-accepted
             ::stock-items/stock-item-registered ::stock-items/stock-item-barcode-assigned ::stock-items/stock-item-updated
             ::stock-items/stock-item-moved ::stock-items/stock-item-archived ::stock-items/stock-item-restored
             ::stock-items/stock-item-barcode-removed
             :tover.catalogues.products.model/product-registered :tover.catalogues.warehouses.model/warehouse-registered
             :tover.catalogues.suppliers.model/supplier-registered
             :tover.inventory.entries.model/shared-inventory-entry-accepted
             ::provenance/source-operation-accepted ::provenance/source-correction-accepted
             :tover.marketplace.products.model/external-product-mapped :tover.marketplace.products.model/product-mapping-changed
             :tover.marketplace.warehouses.model/external-warehouse-mapped
             :tover.marketplace.warehouses.model/warehouse-mapping-changed}}
  [{:keys [scope actor] :as facts} input]
  (entries/check-workspace! scope input)
  (plan facts input {:actor actor}))


(defreadmodel acceptance-result
  {:input  [:map [:acceptance-id Id]]
   :output :map
   :policy ::records/workspace-member
   :cofx   [[:history ::history (constantly {})] [:pending :tover.inventory.entries.model/pending (constantly {})]]}
  [{:keys [history pending]} {:keys [acceptance-id]}]
  (let [records (sort-by :sequence (filter #(= acceptance-id (:acceptance-id %)) (:records history)))
        mine    (set (map :record-revision-id records))
        pairs   (distinct (keep #(when (mine (:record-revision-id %)) [(:stock-item-id %) (:warehouse-id %)]) (:lines history)))
        after   (:balances (valuation/replay (:records history) (:lines history)))]
    {:records       (vec records)
     :balances      (vec (for [[item warehouse :as pair] pairs :let [b (after pair)]]
                           {:stock-item-id item :warehouse-id warehouse :quantity (:quantity b 0) :value (if b (valuation/value b) 0M)}))
     :pending-count (count pending)}))


(defn operations
  "Operation records (every kind but correction), newest first, each with its lines and derived total: a
  payment's amount, else the sum of priced line amounts (quantity × the kind's price field), `partial?` when some line
  of a priced kind has no price. Kinds without a price have no total. A cancelled operation shows its last facts;
  `:revisions` are all its revisions with their lines, first to last."
  {:malli/schema [:=> [:cat :map] [:vector :map]]}
  [{:keys [records lines]}]
  (let [by-record (update-vals (group-by :record-revision-id lines) #(vec (sort-by :position %)))]
    (->> (vals (group-by :record-id (remove (comp #{"correction"} :kind) records)))
         (map #(mapv (fn [r] (assoc r :lines (by-record (:record-revision-id r) []))) (sort-by :revision %)))
         (map (fn [revisions]
                (let [{:keys [cancelled record-revision-id]} (peek revisions)]
                  (assoc (last (remove :cancelled revisions)) :record-revision-id record-revision-id :cancelled cancelled
                         :revisions revisions))))
         (sort-by (juxt :occurred-at :recorded-at :sequence) #(compare %2 %1))
         (mapv (fn [{:keys [kind amount] ls :lines :as r}]
                 (let [price  (get-in entries/operation-rules [kind :price])
                       priced (when price (filter price ls))]
                   (assoc r
                          :total (cond amount (bigdec amount)
                                       (seq priced) (reduce + 0M (map #(* (abs (:quantity-change %)) (bigdec (price %))) priced)))
                          :partial? (boolean (and price (< (count priced) (count ls)))))))))))


;; The entry facts of the latest revision of the record that `record-revision-id` is a revision of, which an amendment
;; starts from, with that revision's id; nil when the record is missing or is not an opening or operation.
(defreadmodel accepted-facts
  {:input  [:map [:record-revision-id Id]]
   :output [:maybe :map]
   :policy ::records/workspace-member
   :cofx   [[:history ::history (constantly {})]]}
  [{:keys [history]} {:keys [record-revision-id]}]
  (when-let [{:keys [facts] :as latest} (entries/latest-revision history record-revision-id)]
    (when facts (assoc facts :record-revision-id (:record-revision-id latest)))))


(defreadmodel accepted-operations
  {:input [:map] :output [:vector :map] :policy ::records/workspace-member :cofx [[:history ::history (constantly {})]]}
  [{:keys [history]} _]
  (operations history))
