(ns tover.marketplace.provenance
  "Board chapter 45 · What inventory must know of the marketplace: the pending entry a source operation became
  (`::imports`), its acceptance (`::source-acceptances`), operations set aside (`::asides`), each keyed by source
  operation id, and source corrections, with the pure rules saving and accepting inventory apply to them.

  Depends on no other marketplace namespace, so inventory may require it. Store: the models live in `:catalogue`;
  ids and instants are text. Cutover entries and baselines written before Marketplace 7 stay in the store, unread."
  (:require
    [bel.core :as bel :refer [defevent defmodel defreadmodel]]
    [bel.runtime :as runtime]
    [charred.api :as charred]
    [clojure.string :as str]
    [tover.catalogues.records :as records :refer [Id]]
    [tover.shared.i18n :as i18n]))


(def At
  "An instant as ISO-8601 text."
  [:string {:min 20 :max 40}])


(def Ref
  "A connection or account id as text."
  [:string {:min 1 :max 100}])


;; Board chapter 45 · Imported operations: which pending entry a source operation became, which accepted record it
;; became, and which operations a member set aside. Each row's id is the source operation's.


(def SourceOperationId
  [:string {:min 1 :max 700}])


(def Import
  "Board `Imported Operation Proposed`: the source operation's revision and the shared entry it became; `entry-revision`
  the entry revision the connector last saved, `missing` the missing facts and `findings` the proposal's findings
  (\"Ozon listing changed: …\", \"Compensated by Ozon\"; absent on rows written before) as JSON text, `source-conflict` a newer
  revision that differs from a member's edit, `mappings-used` the line keys and mapping revisions of the proposal
  (JSON text), which its acceptance records. `reflected-revision` is the source revision the connector's entry was
  saved from: `revision` itself, except after a source conflict (absent on rows written before plan 5)."
  [:map
   [:source-operation-id SourceOperationId]
   [:connection-id Ref]
   [:revision [:int {:min 1}]]
   [:reflected-revision {:optional true} [:int {:min 1}]]
   [:entry-id Id]
   [:entry-revision [:int {:min 1}]]
   [:missing :string]
   [:findings {:optional true} :string]
   ;; `proposals/Proposal` `:prefilled` as JSON text: warehouses Ozon did not state, filled in and marked.
   [:prefilled {:optional true} :string]
   [:source-conflict :boolean]
   [:mappings-used {:optional true} :string]
   [:proposed-at At]])


(def SourceAcceptance
  "A source operation is accepted at most once: the revision accepted, its record, who accepted it, whether a member
  edited the entry, and the mappings its lines used (JSON text). `revision` is the import row's latest revision;
  `reflected-revision` the source revision the accepted entry reflects (see `reflected-revision`)."
  [:map
   [:source-operation-id SourceOperationId]
   [:connection-id {:optional true} Ref]
   [:revision [:int {:min 1}]]
   [:reflected-revision {:optional true} [:int {:min 1}]]
   [:record-id Id]
   [:accepted-by Ref]
   [:edited :boolean]
   [:mappings-used :string]
   [:accepted-at At]])


(def Aside
  "Board 45 slice a `Source Operation Set Aside`: an operation a member set aside (`aside` false once brought back),
  with the pending entry setting aside removed."
  [:map
   [:source-operation-id SourceOperationId]
   [:connection-id {:optional true} Ref]
   [:revision {:optional true} [:int {:min 1}]]
   [:aside {:optional true} :boolean]
   [:reason {:optional true} :string]
   [:removed-entry-id {:optional true} Id]
   [:set-by {:optional true} Ref]
   [:set-at {:optional true} At]])


(def SourceCorrection
  "Board 45 slice 8 `Source Correction Proposed`, one row per accepted record (`record-id`): the source revision last
  evaluated, the pending proposal `entry-id` of kind `amendment` or `cancellation`, the connector's last saved entry
  revision, `source-conflict` when that revision differs from a member's edit, and `reflected-revision`, the source
  revision the connector's entry was saved from. `accepted-revision` is the source revision of the last correction a
  member accepted: what the record reflects from then on."
  [:map
   [:record-id Id]
   [:source-operation-id SourceOperationId]
   [:connection-id Ref]
   [:revision [:int {:min 1}]]
   [:reflected-revision {:optional true} [:int {:min 1}]]
   [:entry-id Id]
   [:entry-revision {:optional true} [:int {:min 1}]]
   [:kind {:optional true} [:enum "amendment" "cancellation"]]
   [:source-conflict {:optional true} :boolean]
   [:proposed-at {:optional true} At]
   [:accepted-revision {:optional true} [:int {:min 1}]]])


(defevent imported-operation-proposed {:schema Import})
;; Intake withdraws an unedited entry whose operation has no inventory effect any more: the entry is discarded beside it.
(defevent imported-operation-withdrawn {:schema [:map [:source-operation-id SourceOperationId] [:entry-id Id]]})
(defevent source-operation-accepted {:schema SourceAcceptance})
(defevent source-operation-set-aside {:schema Aside})
(defevent source-correction-proposed {:schema SourceCorrection})
;; The source states again what was accepted: an unedited proposal is withdrawn at that revision, its entry
;; discarded beside it.
(defevent source-correction-withdrawn {:schema [:map [:record-id Id] [:entry-id Id] [:revision [:int {:min 1}]]
                                                [:kind {:optional true} :string] [:source-conflict {:optional true} :boolean]]})
;; A member accepted the proposal: the record reflects its source revision from then on.
(defevent source-correction-accepted {:schema [:map [:record-id Id] [:connection-id Ref] [:accepted-revision [:int {:min 1}]]]})


(defmodel imports
  {:id     :source-operation-id :store :catalogue :schema Import :policy ::records/workspace-member
   :events {::imported-operation-proposed  {:set [:connection-id :revision :reflected-revision :entry-id :entry-revision :missing
                                                  :findings :prefilled :source-conflict :mappings-used :proposed-at]}
            ::imported-operation-withdrawn {:delete true}}})


(defmodel source-acceptances
  {:id     :source-operation-id :store :catalogue :schema SourceAcceptance :policy ::records/workspace-member
   :events {::source-operation-accepted {:create [:connection-id :revision :reflected-revision :record-id :accepted-by :edited
                                                  :mappings-used :accepted-at]}}})


(defmodel asides
  {:id     :source-operation-id :store :catalogue :schema Aside :policy ::records/workspace-member
   :events {::source-operation-set-aside {:set [:connection-id :revision :aside :reason :removed-entry-id :set-by :set-at]}}})


(defmodel source-corrections
  {:id     :record-id :store :catalogue :schema SourceCorrection :policy ::records/workspace-member
   :events {::source-correction-proposed  {:set [:source-operation-id :connection-id :revision :reflected-revision :entry-id
                                                 :entry-revision :kind :source-conflict :proposed-at]}
            ;; Kept, with no kind: a discarded proposal is not proposed again for the same revision.
            ::source-correction-withdrawn {:set [:revision :kind :source-conflict]}
            ::source-correction-accepted  {:set [:connection-id :accepted-revision]}}})


(defn reflected-revision
  "The source revision an import row or a source acceptance reflects; a row written before plan 5 has no
  `reflected-revision`, and then its `revision` is it."
  {:malli/schema [:=> [:cat :map] [:int {:min 1}]]}
  [row]
  (or (:reflected-revision row) (:revision row)))


(defn import-entry-id
  "The shared entry a source operation becomes: `import:<source-operation-id>`."
  {:malli/schema [:=> [:cat :string] :string]}
  [source-operation-id]
  (str "import:" source-operation-id))


(defn shipment-label
  "Board 46 · \"Posting P1\" or \"Return R2\": a posting or return by its number at the marketplace, read from its
  source operation id (`<connection>:<kind>:<number>`); never its buyer. Any other id is shown as it is."
  {:malli/schema [:=> [:cat :string] :string]}
  [source-operation-id]
  (or (some (fn [[kind label]]
              (let [marker (str ":" kind ":")]
                (when-let [at (str/index-of source-operation-id marker)]
                  (str (i18n/t label) " " (subs source-operation-id (+ at (count marker)))))))
            [["fbs-posting" "Posting"] ["fbo-posting" "Posting"] ["return" "Return"] ["rfbs-return" "Return"]])
      source-operation-id))


(defn import-entry-id?
  "Whether a shared entry id is an imported operation's."
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "import:"))))


(defn import-source
  "The source operation an import entry id names."
  {:malli/schema [:=> [:cat :string] :string]}
  [entry-id]
  (subs entry-id (count "import:")))


(defn correction-entry-id
  "Board 45 slice 8 · the pending proposal against an accepted record: `correction:<source-operation-id>@<record
  revision>`, never `import:`, so it may amend and cancel."
  {:malli/schema [:=> [:cat :string [:int {:min 1}]] :string]}
  [source-operation-id record-revision]
  (str "correction:" source-operation-id "@" record-revision))


(defn correction-entry-id?
  "Whether a shared entry id is a source correction's."
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "correction:"))))


(defn correction-source
  "The source operation a correction entry id names."
  {:malli/schema [:=> [:cat :string] :string]}
  [entry-id]
  (subs entry-id (count "correction:") (or (str/last-index-of entry-id "@") (count entry-id))))


(defn move-entry-id?
  "Board 45 slice c · whether a shared entry id is a detected move's pending Transfer, `move:<connection>|<item>|<last
  agreeing run>|<from>|<to>`: an ordinary transfer, never `import:` or `correction:`."
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "move:"))))


(defn move-connection
  "The connection a detected move's entry id names."
  {:malli/schema [:=> [:cat :string] :string]}
  [entry-id]
  (let [key (subs entry-id (count "move:"))]
    (subs key 0 (or (str/index-of key "|") (count key)))))


(defn- within
  "An id of the connection without the connection, `:…`; any other id as it is."
  {:malli/schema [:=> [:cat :string :string] :string]}
  [connection-id id]
  (if (str/starts-with? id (str connection-id ":")) (subs id (count connection-id)) id))


(defn opening-entry-id
  "Board 45 · Propose Ozon opening stock · the pending opening of one item of a connection:
  `opening:<connection>|<item>`, the item a stock item, an unmapped listing or `sku:<value>`. Ids of the connection are
  written without it (`:<source id>`): ids of registered records grow from this one."
  {:malli/schema [:=> [:cat :string :string] :string]}
  [connection-id item]
  (str "opening:" connection-id "|" (within connection-id item)))


(defn opening-line-id
  "The line of a calculated opening for an Ozon cluster or warehouse: `<entry id>|:<kind>:<source id>`."
  {:malli/schema [:=> [:cat :string :string :string] :string]}
  [connection-id item place]
  (str (opening-entry-id connection-id item) "|" (within connection-id place)))


(defn opening-entry-id?
  "Whether a shared entry, or the record it became, is an opening Tover calculated."
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "opening:"))))


(defn opening-correction-id
  "The pending amendment of an accepted calculated opening: `opening-correction:<record id>@<record revision>`."
  {:malli/schema [:=> [:cat :string [:int {:min 1}]] :string]}
  [record-id record-revision]
  (str "opening-correction:" record-id "@" record-revision))


(defn opening-correction-id?
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "opening-correction:"))))


(defn opening-item
  "`<connection>|<item>` of a calculated opening, its amendment or either's line."
  {:malli/schema [:=> [:cat :string] :string]}
  [entry-id]
  (let [id (if (opening-correction-id? entry-id) (subs entry-id (count "opening-correction:") (str/last-index-of entry-id "@")) entry-id)]
    (subs id (count "opening:"))))


(defn opening-connection
  "The connection a calculated opening, or its amendment, was first proposed for."
  {:malli/schema [:=> [:cat :string] :string]}
  [entry-id]
  (first (str/split (opening-item entry-id) #"\|")))


(defn opening-listing
  "The Ozon listing a calculated opening of an unmapped listing is for, else nil."
  {:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  [entry-id]
  (when (opening-entry-id? entry-id)
    (let [[connection-id item] (str/split (opening-item entry-id) #"\|" 2)]
      (when (str/starts-with? (or item "") ":") (str connection-id item)))))


(defn returns-place
  "Board 45 · Returns warehouse: the external warehouse id of the store's returned units Ozon holds outside every cluster.
  Tover derives it; Ozon names no such warehouse."
  {:malli/schema [:=> [:cat :string] :string]}
  [connection-id]
  (str connection-id ":ozon-returns:returns"))


(defn returns-warehouse
  "The returns place as an external warehouse row, as acceptance links it."
  {:malli/schema [:=> [:cat :string] :map]}
  [connection-id]
  {:external-warehouse-id (returns-place connection-id) :connection-id connection-id :source-id "returns" :warehouse-type "ozon-returns"
   :name                  "Возвраты"})


(defn return-cover-id
  "Board 45 · Propose Ozon opening stock · the pending Transfer of a return, whose place Ozon did not name, to the
  cluster whose surplus it explains: `returned:<connection>|<item>|<return>|<cluster>`, ids of the connection without
  it. Its only line has the same id."
  {:malli/schema [:=> [:cat :string :string :string :string] :string]}
  [connection-id item source-operation-id place]
  (str "returned:" connection-id "|" (str/join "|" (map #(within connection-id %) [item source-operation-id place]))))


(defn return-cover-id?
  {:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  [entry-id]
  (boolean (some-> entry-id (str/starts-with? "returned:"))))


(defn return-cover
  "What a covering Transfer's id names: its `:connection-id`, `:item`, the item's `:listing` when it is an unmapped
  one, and the cluster, `:place`."
  {:malli/schema [:=> [:cat :string] :map]}
  [entry-id]
  (let [[connection-id item _ place] (str/split (subs entry-id (count "returned:")) #"\|")]
    (cond-> {:connection-id connection-id :item item :place (str connection-id place)}
      (str/starts-with? item ":") (assoc :listing (str connection-id item)))))


(defn opening-links
  "What acceptance links for each of a calculated opening's `line-ids`: its unmapped listing, and its Ozon cluster or
  returns place (an Ozon warehouse in no cluster links nothing)."
  {:malli/schema [:=> [:cat :string [:sequential :string]] [:map-of :string :map]]}
  [entry-id line-ids]
  (into {} (for [line-id line-ids
                 :let    [place (when (str/starts-with? line-id (str entry-id "|")) (str (opening-connection entry-id) (subs line-id (inc (count entry-id)))))]]
             [line-id (cond-> {}
                        (opening-listing entry-id) (assoc :external-product-id (opening-listing entry-id))
                        (some->> place (re-find #":ozon-(cluster|returns):")) (assoc :external-warehouse-id place))])))


(def Facts
  "`imports` and `source-acceptances` (by source operation id) are those of pending import entries; `corrections`
  (by record id) those of pending correction entries."
  [:map
   [:imports {:optional true} [:map-of :string Import]] [:source-acceptances {:optional true} [:map-of :string SourceAcceptance]]
   [:corrections {:optional true} [:map-of :string SourceCorrection]]])


(defn- rows-by-id
  "Rows of `model-id` by id in the scope's workspace; missing ids are left out."
  {:malli/schema [:=> [:cat :map :qualified-keyword [:sequential :string]] [:map-of :string :map]]}
  [context model-id ids]
  (records/rows-by-id context model-id ids))


(defmethod runtime/coeffect ::facts
  ;; With `entry-ids`, only those entries are considered, each row loaded by id: what a review of exactly that
  ;; selection reads.
  [_ context {:keys [entry-ids]}]
  (let [entries (if entry-ids
                  (vals (rows-by-id context :tover.inventory.entries.model/entries entry-ids))
                  (records/all-records context :tover.inventory.entries.model/entries :entry-id))
        pending (into #{} (keep #(when (= "pending" (:status %)) (:entry-id %))) entries)
        sources (into #{} (comp (filter import-entry-id?) (map import-source)) pending)
        fixed   (into #{} (comp (filter correction-entry-id?) (map (comp import-entry-id correction-source))) pending)
        of      (fn [model id-key ids]
                  (if entry-ids
                    (rows-by-id context model (vec ids))
                    (into {} (comp (filter (comp ids id-key)) (map (juxt id-key identity))) (records/all-records context model id-key))))]
    (cond-> {}
      ;; Only while import entries are pending.
      (seq sources) (assoc :imports (of ::imports :source-operation-id sources)
                           :source-acceptances (of ::source-acceptances :source-operation-id sources))
      ;; Only while correction entries are pending.
      (seq fixed) (assoc :corrections (of ::source-corrections :record-id fixed)))))


(defreadmodel pending-imports
  ;; Marketplace 7 · the import rows of the given pending entries (non-import ids are ignored), each loaded by id: what
  ;; the Operations page notes on an imported row.
  {:input  [:map [:entry-ids [:vector [:string {:max 800}]]]]
   :output [:map [:imports [:vector Import]]]
   :policy ::records/workspace-member
   :cofx   [[:facts ::facts (fn [_ {:keys [entry-ids]}] {:entry-ids (filterv import-entry-id? entry-ids)})]]}
  [{:keys [facts]} _]
  {:imports (vec (vals (:imports facts)))})


(defn import-row
  "The import row of a pending import entry, or nil."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :string]] [:maybe Import]]}
  [facts entry-id]
  (when (import-entry-id? entry-id)
    (let [row (get-in facts [:imports (import-source entry-id)])]
      (when (= entry-id (:entry-id row)) row))))


(defn correction-row
  "The source correction row of a pending correction entry, or nil."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :string]] [:maybe SourceCorrection]]}
  [facts entry-id]
  (when (correction-entry-id? entry-id)
    (let [row (get-in facts [:corrections (import-entry-id (correction-source entry-id))])]
      (when (= entry-id (:entry-id row)) row))))


(defn dirty-fx
  "Effects marking each connection's operations for evaluation again; the effect is named, not required.
  Acceptance fails at planning (\"Undeclared effect\") unless `tover.marketplace.sync.model` is loaded."
  {:malli/schema [:=> [:cat [:sequential [:maybe :string]]] [:vector [:tuple :qualified-keyword :map]]]}
  [connection-ids]
  (mapv #(vector :tover.marketplace.sync.model/mark-dirty {:connection-id %}) (sort (set (remove nil? connection-ids)))))


(defn record-id
  "The record a revision id `record-id#revision` belongs to; a record id may hold `#` itself."
  {:malli/schema [:=> [:cat :string] :string]}
  [revision-id]
  (subs revision-id 0 (or (str/last-index-of revision-id "#") (count revision-id))))


(defn save-problem
  "Board `Save Shared Inventory Entry`: an import entry never amends or cancels: its acceptance must record the
  source operation."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :map] :map] [:maybe [:map [:field :keyword] [:message :string]]]]}
  [_facts _entry-before {:keys [entry-id amends cancel]}]
  (when (and (import-entry-id? entry-id) (or amends cancel))
    {:field (if cancel :cancel :amends) :message "An imported operation cannot amend or cancel an accepted record."}))


;; Marketplace 7 · Acceptance records the links it resolves. `link-facts` is what acceptance needs to know of the
;; selected import entries' source operations; the operations namespace adds the method.


(defmulti link-facts
  "For the import entries, calculated openings and covering moves `entry-ids`: `:lines` {line-id {:external-product-id :external-warehouse-id}} (the Ozon
  listing and warehouse each line of its source operation names), `:entries` {entry-id {:from :to}} (a transfer's
  Ozon warehouses), `:listings` {id {:connection-id :revision :basis}} (`:basis` the listing's part of the identity
  basis), `:product-mappings`, `:external-warehouses` and `:warehouse-mappings` (every connection's) by external id.
  Without the operations namespace nothing is linked."
  (fn [_context _entry-ids] :imported-operations))


(defmethod link-facts :default [_ _] {})


(defmethod runtime/coeffect ::links
  [_ context {:keys [entry-ids]}]
  (if (seq entry-ids) (link-facts context (vec (filter (some-fn import-entry-id? opening-entry-id? return-cover-id?) entry-ids))) {}))


(defn- warehouse-link
  "The Ozon warehouse a reviewed line's warehouse comes from: a transfer half's is its entry's from or to (the
  entering half has `:carry-from`), any other line's its own."
  {:malli/schema [:=> [:cat [:maybe :map] :map] [:maybe :string]]}
  [links {:keys [entry-id line-id entry] :as line}]
  (if (= "transfer" (:kind entry))
    (get-in links [:entries entry-id (if (contains? line :carry-from) :to :from)])
    (get-in links [:lines line-id :external-warehouse-id])))


(defn- confirmed?
  {:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  [mapping]
  (= "confirmed" (:state mapping)))


(defn- linking?
  "Whether acceptance saves the links of the entry's lines: an imported operation, a calculated opening, or a
  covering move."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :string]] :boolean]}
  [facts entry-id]
  (boolean (or (opening-entry-id? entry-id) (return-cover-id? entry-id) (import-row facts entry-id))))


(defn- warehouse-links
  "Each reviewed line of a pending import entry or calculated opening whose Ozon warehouse is known and resolved, with `:external` (the
  Ozon warehouse) and `:target` (the Tover warehouse). A line to the returns place whose warehouse a member chose
  for it alone links nothing: the workspace has another returns warehouse, or the chosen one is linked to something else."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] [:vector :map]]}
  [{:keys [links] :as facts} lines]
  (let [returns? (comp #{"ozon-returns"} :warehouse-type)
        {returning true others false} (group-by (comp boolean returns?) (filter confirmed? (vals (:warehouse-mappings links))))
        linked (for [{:keys [entry-id warehouse-id] :as line} lines
                     :let [external (get-in links [:external-warehouses (warehouse-link links line)])]
                     :when (and warehouse-id external (linking? facts entry-id))]
                 (assoc line :external external :target warehouse-id))
        taken (into (set (map :warehouse-id others)) (comp (remove (comp returns? :external)) (map :target)) linked)
        returned (set (map :warehouse-id returning))]
    (filterv (fn [{:keys [external target]}]
               (or (not (returns? external)) (and (not (taken target)) (or (empty? returned) (contains? returned target)))))
             linked)))


(def exclusive?
  "Board 43/45: a Tover warehouse an Ozon warehouse, cluster or returns place is linked to is linked to no other."
  #{"fbo" "ozon-cluster" "ozon-returns"})


(defn cluster-key
  "The Ozon id of the cluster an external warehouse or its mapping is (`macrolocal_cluster_id`), or the one an `fbo`
  warehouse lies in; `returns` for the returns place; nil otherwise. Ozon numbers clusters the same for every seller
  account."
  {:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  [{:keys [external-warehouse-id cluster-id]}]
  (some #(second (re-find #":ozon-(?:cluster|returns):(.+)$" (or % ""))) [external-warehouse-id cluster-id]))


(defn sharing?
  "Whether `a` and `b` (external warehouse rows) may share a Tover warehouse despite the exclusive rule: they are the
  same Ozon cluster (or the returns place), in one store or in two, or the cluster and one of its Ozon warehouses, whose old link the cluster
  migration keeps."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :boolean]}
  [a b]
  (boolean (and (some (comp #{"ozon-cluster" "ozon-returns"} :warehouse-type) [a b])
                (some? (cluster-key a))
                (= (cluster-key a) (cluster-key b)))))


(defn- fbo-taken
  "Chapter 43's rule: a Tover warehouse mapped from an FBO warehouse is mapped from no other external warehouse.
  Each line whose new link would break it, over the confirmed mappings of every connection and the selection."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] [:sequential :map]]}
  [facts lines]
  (let [mappings (get-in facts [:links :warehouse-mappings])
        linked   (warehouse-links facts lines)
        fresh    (remove (fn [{:keys [external target]}]
                           (let [m (get mappings (:external-warehouse-id external))] (and (confirmed? m) (= target (:warehouse-id m)))))
                         linked)
        users    (merge-with into
                             (update-vals (group-by :warehouse-id (filter confirmed? (vals mappings))) vec)
                             (update-vals (group-by :target (map #(assoc (:external %) :target (:target %)) fresh)) vec))]
    (for [{:keys [entry-id line-id external target]} fresh
          :let [id (:external-warehouse-id external)
                rows (get-in facts [:links :external-warehouses])
                others (remove #(or (= id (:external-warehouse-id %)) (sharing? external (get rows (:external-warehouse-id %) %)))
                               (get users target))]
          :when (and (seq others) (or (exclusive? (:warehouse-type external)) (some (comp exclusive? :warehouse-type) others)))]
      {:entry-id entry-id :line-id line-id :code :fbo-warehouse-taken :warehouse-id target})))


(defn- import-problems
  "Board `Accept Reviewed Inventory Changes` § Imported entries: a source operation is accepted at most once, and
  the warehouse links its acceptance saves keep chapter 43's FBO rule."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map] [:sequential :map]] [:sequential :map]]}
  [facts lines picked]
  (concat
    (for [{:keys [entry-id]} picked
          :let               [row (import-row facts entry-id)]
          :when              (and row (contains? (:source-acceptances facts) (import-source entry-id)))]
      {:entry-id entry-id :line-id nil :code :already-accepted})
    (fbo-taken facts lines)))


(defn acceptance-problems
  "Board `Accept Reviewed Inventory Changes`: reviewed `lines` (each with its `:entry`) and `picked` entries of
  imported operations (see `import-problems`)."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map] [:sequential :map]] [:vector :map]]}
  [facts lines picked]
  (vec (distinct (import-problems facts lines picked))))


(defn- first-per
  "The first of `xs` per `(k x)`, in order; nil keys are left out."
  {:malli/schema [:=> [:cat ifn? [:sequential :map]] [:vector :map]]}
  [k xs]
  (second (reduce (fn [[seen out] x] (let [id (k x)] (if (or (nil? id) (seen id)) [seen out] [(conj seen id) (conj out x)])))
                  [#{} []] xs)))


(defn- item-of
  "The item a line's mapping confirms: a new item at revision 1, else `items` (the catalogue after this acceptance)."
  {:malli/schema [:=> [:cat [:maybe :map] :map] [:maybe :map]]}
  [items {:keys [stock-item-id new-item? unit variant-label]}]
  (let [trim #(some-> % str/trim not-empty)]
    (if new-item?
      {:stock-item-id stock-item-id :revision 1 :unit (trim unit) :variant-label (trim variant-label)}
      (get items stock-item-id))))


(defn- link-events
  "Marketplace 7 · the links an acceptance saves, confirmed by `actor` at `now`: per Ozon listing of an accepted import
  line, `External Product Mapped` when it has no mapping and `Product Mapping Changed` when its mapping names another
  item; per Ozon warehouse, `External Warehouse Mapped` or `Warehouse Mapping Changed` likewise. At most one per
  listing and per warehouse: the first line, in `lines` order, decides."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map] :any inst?] [:vector :map]]}
  [{:keys [links items] :as facts} lines actor now]
  (let [decided (fn [id-key id connection-id change revision]
                  {id-key      id          :mapping-revision-id (str id "#" revision) :connection-id connection-id
                   :change     change      :mapping-revision    revision
                   :changed-by (str actor) :changed-at          (str now)             :state         "confirmed"})]
    (vec (concat
           (for [{:keys [external-product-id stock-item-id] :as line}
                 (first-per :external-product-id (for [line lines] (assoc line :external-product-id (get-in links [:lines (:line-id line) :external-product-id]))))
                 :let  [listing (get-in links [:listings external-product-id])
                        item (item-of items line)
                        mapping (get-in links [:product-mappings external-product-id])
                        mapped (when (#{"confirmed" "suspended"} (:state mapping)) (:stock-item-id mapping))]
                 :when (and listing item stock-item-id (not= stock-item-id mapped))]
             {:type (if mapped :tover.marketplace.products.model/product-mapping-changed :tover.marketplace.products.model/external-product-mapped)
              :data (cond-> (assoc (decided :external-product-id external-product-id (:connection-id listing) (if mapped "changed" "mapped")
                                            (inc (:mapping-revision mapping 0)))
                                   :stock-item-id stock-item-id :listing-revision (:revision listing) :item-revision (:revision item)
                                   :identity-basis (charred/write-json-str (assoc (:basis listing) :unit (:unit item) :variant-label (:variant-label item))))
                      mapped (assoc :previous-stock-item-id mapped))})
           (for [{:keys [external target]} (first-per (comp :external-warehouse-id :external) (warehouse-links facts lines))
                 :let [id (:external-warehouse-id external)
                       mapping (get-in links [:warehouse-mappings id])
                       mapped (when (confirmed? mapping) (:warehouse-id mapping))]
                 :when (not= target mapped)]
             {:type (if mapped :tover.marketplace.warehouses.model/warehouse-mapping-changed :tover.marketplace.warehouses.model/external-warehouse-mapped)
              :data (cond-> (assoc (decided :external-warehouse-id id (:connection-id external) (if mapped "changed" "mapped")
                                            (inc (:mapping-revision mapping 0)))
                                   :warehouse-type (:warehouse-type external) :warehouse-id target)
                      mapped (assoc :previous-warehouse-id mapped))})))))


(defn acceptance-events
  "One `Source Operation Accepted` per accepted import entry of `picked` (its record among `records`), by `actor`,
  edited when the entry's revision is not the one the connector last saved, reflecting the source revision its entry
  was saved from; one `Source Correction Accepted` per accepted correction entry. `lines` are the review's resolved
  lines, in selection order: the product and warehouse links of the accepted import entries' lines (`link-events`;
  `facts` then hold `:links` and `:items`, the stock items by id after this acceptance)."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map] [:sequential :map] [:sequential :map] :any inst?] [:vector :map]]}
  [facts picked lines records actor now]
  (let [record-of (fn [entry-id] (some #(when (and (= entry-id (:record-id %)) (not (:cancelled %))) %) records))]
    (vec (concat
           (for [{:keys [entry-id revision]} (sort-by :entry-id picked)
                 :let [row (import-row facts entry-id) record (record-of entry-id)]
                 :when (and row record)]
             {:type ::source-operation-accepted
              :data {:source-operation-id (:source-operation-id row)            :connection-id (:connection-id row) :revision (:revision row)
                     :reflected-revision  (reflected-revision row)
                     :record-id           (:record-id record)                   :accepted-by   (str actor)
                     :edited              (not= revision (:entry-revision row))
                     :mappings-used       (or (:mappings-used row) "[]")        :accepted-at   (str now)}})
           (for [{:keys [entry-id amends]} (sort-by :entry-id picked)
                 :let [row (correction-row facts entry-id)]
                 :when (and row amends (some #(= amends (:amends %)) records))]
             {:type ::source-correction-accepted
              :data {:record-id (:record-id row) :connection-id (:connection-id row) :accepted-revision (reflected-revision row)}})
           (link-events facts (filter #(and (linking? facts (:entry-id %)) (record-of (:entry-id %))) lines) actor now)))))


(defn discard-events
  "Board 45 slice a, Discarded imported entry (roadmap decision 2): a member's discard of a pending import entry sets
  its operation aside in the same commit and drops its import row; nothing for any other entry."
  {:malli/schema [:=> [:cat [:maybe :map] :string :any :any] [:vector :map]]}
  [facts entry-id actor now]
  (if-let [{:keys [source-operation-id connection-id revision]} (import-row facts entry-id)]
    [{:type ::source-operation-set-aside
      :data {:source-operation-id source-operation-id :connection-id connection-id :revision revision  :aside true
             :removed-entry-id    entry-id            :set-by        (str actor)   :set-at   (str now)}}
     {:type ::imported-operation-withdrawn :data {:source-operation-id source-operation-id :entry-id entry-id}}]
    []))


(defn connection-of
  "The connection a pending import, correction, detected move, calculated opening or covering move came from, or nil."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :string]] [:maybe :string]]}
  [facts entry-id]
  (cond (move-entry-id? entry-id) (move-connection entry-id)
        (or (opening-entry-id? entry-id) (opening-correction-id? entry-id)) (opening-connection entry-id)
        (return-cover-id? entry-id) (:connection-id (return-cover entry-id))
        :else (:connection-id (or (import-row facts entry-id) (correction-row facts entry-id)))))


(defn review-facts
  "What a review of `picked` with reviewed `lines` saw of imports: the selected entries' import rows and source
  acceptances, and the revisions of the listings and mappings their links read."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map] [:sequential :map]] :any]}
  [{:keys [links] :as facts} _lines picked]
  (let [sources   (keep #(some-> (import-row facts (:entry-id %)) :source-operation-id) picked)
        revisions (fn [k field] (into (sorted-map) (update-vals (get links k) field)))]
    [(sort-by :source-operation-id (keep #(get-in facts [:imports %]) sources))
     (sort-by :source-operation-id (keep #(get-in facts [:source-acceptances %]) sources))
     (revisions :listings :revision) (revisions :product-mappings :mapping-revision) (revisions :warehouse-mappings :mapping-revision)]))
