(ns tover.marketplace.operations.model
  "Board chapter 45 slices 1 and 2 · Notice a new source operation and Propose the imported operation.

  `Marketplace Operation Intake` evaluates every source operation of a marked connection (sync batches,
  mappings, resumes and its own saves mark it, and any change of its workspace's records, see
  `tover.marketplace.marks`) and acts as the connector. Every operation with an inventory effect that is not accepted or set aside becomes a pending shared
  entry `import:<source-operation-id>`, saved by the connector; lines and warehouses Tover cannot resolve keep the
  Ozon names. An unedited entry follows its operation: a newer revision or a changed mapping replaces it, and an
  operation that no longer has an effect withdraws it. A member's edit is never overwritten: a newer revision then records a source conflict and the entry
  is kept. Edited means the stored entry's `:saved-by` is not the connector.

  The command decides from its own facts at commit; its input names only what intake read, so a change since then
  is refused as stale and evaluated again in the next round. Nothing is accepted automatically: a member accepts
  every proposal."
  (:require
    [bel.core :as bel :refer [defcommand defprocessor defreadmodel]]
    [bel.runtime :as runtime]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mu]
    [tover.catalogues.records :as records]
    [tover.catalogues.warehouses.model :as catalogue-warehouses]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.operations.steps :as steps]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.products.model :as products]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.marketplace.warehouses.model :as warehouses]
    [tover.workspaces.currency.model :as currency])
  (:import
    [java.time Instant]))


(def messages
  {:not-found         "Unknown source operation."
   :not-permitted     "Not permitted"
   :connection-paused "Connection paused"
   :stale             "The operation, a mapping or its entry changed since it was read."
   :already-accepted  "This operation is already accepted."
   :set-aside         "This operation is set aside."
   :not-resolvable    "This operation has no inventory effect."
   :still-resolvable  "This operation is still resolvable."})


(defn- fail!
  {:malli/schema [:=> [:cat :keyword] :nil]}
  [code]
  (records/fail! code (messages code) {}))


;; Facts


(defn- by-source
  {:malli/schema [:=> [:cat [:sequential :map]] [:map-of :string :map]]}
  [rows]
  (into {} (map (juxt :source-operation-id identity)) rows))


(defn- external-warehouses
  "The connection's observed warehouses and its returns place, by id."
  {:malli/schema [:=> [:cat :map :map] [:map-of :string :map]]}
  [context {:keys [connection-id] :as input}]
  (into {(provenance/returns-place connection-id) (provenance/returns-warehouse connection-id)} (map (juxt :external-warehouse-id identity)) (runtime/coeffect ::warehouses/external-warehouses context input)))


(defn- warehouse-links
  "The connection's warehouse mappings, and the Tover warehouse of each Ozon cluster over every connection's."
  {:malli/schema [:=> [:cat :map :string] [:map [:warehouse-mappings [:map-of :string :map]] [:cluster-warehouses [:map-of :string :string]]]]}
  [context connection-id]
  (let [mappings (runtime/coeffect ::warehouses/mappings context {})]
    {:warehouse-mappings (into {} (filter #(= connection-id (:connection-id (val %)))) mappings)
     :cluster-warehouses (proposals/cluster-warehouses (vals mappings))}))


(defn- load-operations
  "Source operations by id, loaded by id; a supply's shortage id (`proposals/shortage-suffix`) is derived from its
  supply."
  {:malli/schema [:=> [:cat :map [:sequential :string]] [:map-of :string :map]]}
  [context ids]
  (let [suffix proposals/shortage-suffix
        base   #(cond-> % (str/ends-with? % suffix) (subs 0 (- (count %) (count suffix))))
        rows   (sync/load-rows context ::sync/source-operations (vec (distinct (map base ids))))]
    (into {} (keep (fn [id]
                     (when-let [row (get rows (base id))]
                       (if (= id (base id)) [id row] (some->> (proposals/shortage-operation row) (vector id))))))
          ids)))


(defn- origin
  "The connection's latest accepted supply source (`proposals/supply-origin`), from every source acceptance."
  {:malli/schema [:=> [:cat :map :map :string] [:maybe :string]]}
  [context history connection-id]
  (proposals/supply-origin (by-source (records/all-records context ::provenance/source-acceptances :source-operation-id))
                           (:records history) connection-id))


(defn- default-warehouse
  "Board 09 · the workspace default warehouse, the last prefill of an empty imported warehouse."
  {:malli/schema [:=> [:cat :map] [:maybe :string]]}
  [context]
  (catalogue-warehouses/default-warehouse-id (runtime/coeffect ::catalogue-warehouses/all context {})))


(defn load-facts
  "Everything intake, moves and transit read for one connection, with the guard catalogue indexed once for the round."
  {:malli/schema [:=> [:cat :map :string] steps/Facts]}
  [context connection-id]
  (let [input {:connection-id connection-id}
        facts (proposals/with-indexes
                {:connection          (runtime/coeffect ::sync/connection context input)
                 :products            (runtime/coeffect ::products/listings context input)
                 :mappings            (runtime/coeffect ::products/mappings context input)
                 :guard-facts         (runtime/coeffect ::products/catalogue context input)
                 :external-warehouses (external-warehouses context input)
                 :imports             (by-source (records/all-records context ::provenance/imports :source-operation-id))
                 :acceptances         (by-source (records/all-records context ::provenance/source-acceptances :source-operation-id))
                 :aside               (by-source (records/all-records context ::provenance/asides :source-operation-id))
       ;; ponytail: scans the workspace's operations; a per-connection query when several large connections exist.
                 :operations          (by-source (filter #(= connection-id (:connection-id %))
                                                         (records/all-records context ::sync/source-operations :source-operation-id)))
                 :catalogue           (runtime/coeffect ::entries/catalogue context {})
                 :history             (runtime/coeffect ::acceptance/history context {})
                 :entries             (runtime/coeffect ::entries/pending context {})
                 :currency            (currency/current (first (records/all-records context ::currency/workspace-currencies :currency-key)))})]
    (assoc (merge facts (warehouse-links context connection-id))
           :supply-origin (proposals/supply-origin (:acceptances facts) (:records (:history facts)) connection-id)
           :default-warehouse-id (default-warehouse context))))


(defmethod runtime/coeffect ::operation
  [_ context {:keys [source-operation-id]}]
  (when source-operation-id
    (get (load-operations context [source-operation-id]) source-operation-id)))


(defmethod runtime/coeffect ::facts
  [_ context {:keys [connection-id]}]
  (when connection-id (load-facts context connection-id)))


(defn command-facts
  "`load-facts` for one operation's command: the same connection-wide facts (listings, mappings, guard catalogue,
  warehouse mappings, catalogue, history, currency), but only the operation and its related one, their import,
  acceptance and aside rows and its own pending entry, each loaded by id. What
  `assess` and acceptance of this operation read is the same; the cost no longer grows with the
  connection's other operations and entries, except for a supply's shortage, which counts the units returned and
  disposed of out of supplies."
  {:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe steps/Facts]]}
  [context {:keys [source-operation-id connection-id related-operation kind]}]
  (when connection-id
    (let [input    {:connection-id connection-id}
          ids      (vec (distinct (remove nil? [source-operation-id related-operation])))
          entry-id (provenance/import-entry-id source-operation-id)
          stored   (get (sync/load-rows context ::entries/entries [entry-id]) entry-id)
          changes  (when (= "pending" (:status stored)) (runtime/coeffect ::entries/changes context {:entry-id entry-id}))
          own      (fn [rows] (into {} (filter #(= connection-id (:connection-id (val %)))) rows))
          history  (runtime/coeffect ::acceptance/history context {})]
      (merge
        (warehouse-links context connection-id)
        {:connection           (runtime/coeffect ::sync/connection context input)
         :products             (runtime/coeffect ::products/listings context input)
         :mappings             (runtime/coeffect ::products/mappings context input)
         :guard-facts          (runtime/coeffect ::products/catalogue context input)
         :external-warehouses  (external-warehouses context input)
         :imports              (sync/load-rows context ::provenance/imports ids)
         :acceptances          (sync/load-rows context ::provenance/source-acceptances ids)
         :aside                (sync/load-rows context ::provenance/asides ids)
         :operations           (cond-> (own (sync/load-rows context ::sync/source-operations ids))
                                 (= "supply-shortage" kind)
                                 (into (own (by-source (filter proposals/supply-removal?
                                                               (records/all-records context ::sync/source-operations :source-operation-id))))))
         :catalogue            (runtime/coeffect ::entries/catalogue context {})
         :history              history
         :supply-origin        (origin context history connection-id)
         :default-warehouse-id (default-warehouse context)
         :entries              (if (= "pending" (:status stored))
                                 [(cond-> (assoc stored :lines (runtime/coeffect ::entries/lines context {:entry-id entry-id}))
                                    (seq changes) (assoc :changes changes))]
                                 [])
         :currency             (currency/current (first (records/all-records context ::currency/workspace-currencies :currency-key)))}))))


(defn- calculated?
  "Whether the entry was proposed with the opening stock: an opening or a covering move."
  {:malli/schema [:=> [:cat :string] :boolean]}
  [entry-id]
  (or (provenance/opening-entry-id? entry-id) (provenance/return-cover-id? entry-id)))


(defn- opening-line-ids
  "The stored line ids of the calculated openings `entry-ids`, by entry id."
  {:malli/schema [:=> [:cat :map [:sequential :string]] [:map-of :string [:vector :string]]]}
  [context entry-ids]
  (if (empty? entry-ids)
    {}
    (update-vals (group-by :entry-id (filter (comp (set entry-ids) :entry-id) (records/all-records context ::entries/entry-lines :entry-line-id)))
                 #(mapv :line-id %))))


(defn- opening-listings
  "The listing of each calculated opening's or covering move's lines by line id: its own, or the first one linked to its stock item."
  {:malli/schema [:=> [:cat :map [:sequential :string] [:map-of :string :map]] [:map-of :string :map]]}
  [context entry-ids listings]
  (let [linked (when (seq entry-ids)
                 (into {} (comp (filter #(= "confirmed" (:state %))) (map (juxt (juxt :connection-id :stock-item-id) :external-product-id)))
                       (sort-by :external-product-id #(compare %2 %1) (vals (runtime/coeffect ::products/mappings context {})))))]
    (into {} (for [[entry-id line-ids] (opening-line-ids context entry-ids)
                   :let                [connection-id (provenance/connection-of nil entry-id)
                                        {:keys [item listing]} (if (provenance/return-cover-id? entry-id)
                                                                 (provenance/return-cover entry-id)
                                                                 {:item    (subs (provenance/opening-item entry-id) (inc (count connection-id)))
                                                                  :listing (provenance/opening-listing entry-id)})
                                        listing (get listings (or listing (get linked [connection-id item])))]
                   :when               listing
                   line-id             line-ids]
               [line-id (proposals/listing-fields listing)]))))


(defn ozon-number
  "Board 45 slice 5 · the number the seller finds an operation by at Ozon: a return's posting, else the operation's own
  source id (a posting's number, a supply's id) without its connection and kind, and a shortage under its supply's."
  {:malli/schema [:=> [:cat :map] :string]}
  [{:keys [source-operation-id related-operation]}]
  (let [id (or related-operation source-operation-id)]
    (str/replace (subs id (inc (or (str/last-index-of id ":") -1))) (re-pattern (str proposals/shortage-suffix "$")) "")))


(defn import-listings
  "Marketplace 7 · the Ozon listing each line of the import entries and calculated openings `entry-ids` names, as
  `proposals/listing-fields`, by line id; lines naming no single listing are left out. `:place` names the Ozon warehouse
  an operation took the goods from when it lies in no cluster, as the row itself says only the returns warehouse, and
  the place Ozon stated of a return. `:number` is the operation's `ozon-number`; openings have none."
  {:malli/schema [:=> [:cat :map [:sequential :string]] [:map-of :string :map]]}
  [context entry-ids]
  (let [openings   (filterv calculated? entry-ids)
        operations (vec (vals (load-operations context (mapv provenance/import-source (filter provenance/import-entry-id? entry-ids)))))
        listings   (into [] (mapcat #(runtime/coeffect ::products/listings context {:connection-id %}))
                         (sort (into (set (map :connection-id operations)) (map #(provenance/connection-of nil %)) openings)))
        by-id      (into {} (map (juxt :external-product-id identity)) listings)
        facts      {:products            listings :operations (by-source operations)
                    :external-warehouses (into {} (mapcat #(external-warehouses context {:connection-id %})) (distinct (map :connection-id operations)))}
        place      (fn [{:keys [from-warehouse return-place]}]
                     (or return-place
                         (when (proposals/unclustered? facts from-warehouse) (get-in facts [:external-warehouses from-warehouse :name]))))]
    (into (opening-listings context openings by-id)
          (for [{:keys [source-operation-id] :as operation} operations
                [line-key {:keys [external-product-id]}]    (proposals/line-links facts operation)
                :let [listing (get by-id external-product-id)]
                :when listing]
            [(str source-operation-id "/" line-key)
             (cond-> (assoc (proposals/listing-fields listing) :number (ozon-number operation))
               (place operation) (assoc :place (place operation)))]))))


(defmethod runtime/coeffect ::import-listings
  [_ context {:keys [entry-ids]}]
  (if (seq entry-ids) (import-listings context entry-ids) {}))


(defreadmodel pending-import-listings
  ;; Marketplace 7 · the Ozon listing of each line of the given pending import entries: the Operations page's Ozon columns.
  {:input  [:map [:entry-ids [:vector [:string {:max 800}]]]]
   :output [:map [:lines [:map-of :string :map]]]
   :policy ::records/workspace-member
   :cofx   [[:lines ::import-listings (fn [_ input] input)]]}
  [{:keys [lines]} _]
  {:lines lines})


(defmethod provenance/link-facts :imported-operations
  ;; Marketplace 7: what acceptance needs to save the links of the selected import entries' lines, each row loaded by
  ;; id except the connections' listings, definitions and every connection's warehouse mappings (the FBO rule).
  [context entry-ids]
  (let [openings   (filterv provenance/opening-entry-id? entry-ids)
        covers     (filterv provenance/return-cover-id? entry-ids)
        operations (vec (vals (load-operations context (mapv provenance/import-source (filter provenance/import-entry-id? entry-ids)))))]
    (if (and (empty? operations) (empty? openings) (empty? covers))
      {}
      (let [related     (sync/load-rows context ::sync/source-operations (vec (keep :related-operation operations)))
            connection? (into (set (map :connection-id operations)) (map #(provenance/connection-of nil %)) (concat openings covers))
            listings    (into [] (mapcat #(runtime/coeffect ::products/listings context {:connection-id %})) (sort connection?))
            externals   (into {} (mapcat #(external-warehouses context {:connection-id %})) (sort connection?))
            mappings    (runtime/coeffect ::warehouses/mappings context {})
            facts       {:products listings :operations (merge related (by-source operations)) :external-warehouses externals}
            lines       (into {} (for [{:keys [source-operation-id] :as operation} operations
                                       [line-key link] (proposals/line-links facts operation)]
                                   [(str source-operation-id "/" line-key) link]))
            lines       (into lines (mapcat (fn [[entry-id line-ids]] (provenance/opening-links entry-id line-ids))) (opening-line-ids context openings))
            lines       (into lines (for [id covers :let [{:keys [listing]} (provenance/return-cover id)] :when listing] [id {:external-product-id listing}]))
            moves       (into {} (for [{:keys [source-operation-id kind from-warehouse to-warehouse]} (map #(proposals/effective facts %) operations)]
                                   [(provenance/import-entry-id source-operation-id)
                                    (into {} (remove (comp nil? val)) {:from (proposals/cluster-of facts from-warehouse)
                                                                       :to   ((if (= "return-move" kind) proposals/cluster-of proposals/supply-place) facts to-warehouse)})]))
            moves       (into moves (for [id covers :let [{:keys [connection-id place]} (provenance/return-cover id)]]
                                      [id {:from (provenance/returns-place connection-id) :to place}]))
            used        (set (keep :external-product-id (vals lines)))
            definitions (filterv (comp connection? :connection-id)
                                 (records/all-records context ::sync/field-definitions :field-definition-id))]
        {:lines               lines
         :entries             moves
         :listings            (into {} (for [{:keys [external-product-id connection-id revision] :as listing} listings
                                             :when (used external-product-id)]
                                         [external-product-id
                                          {:connection-id connection-id :revision revision
                                           :basis         (candidates/identity-basis
                                                            listing (filterv #(= connection-id (:connection-id %)) definitions) nil)}]))
         :product-mappings    (sync/load-rows context ::products/product-mappings (vec used))
         :external-warehouses (merge (warehouses/linked-externals context mappings) externals)
         :warehouse-mappings  mappings}))))


(defmethod runtime/coeffect ::command-facts
  [_ context {:keys [operation]}]
  (command-facts context operation))


(defmethod runtime/coeffect ::stored
  ;; The operation's shared entry in any status, with its lines.
  [_ context {:keys [source-operation-id]}]
  (let [entry-id (provenance/import-entry-id source-operation-id)]
    {:entry (get (sync/load-rows context ::entries/entries [entry-id]) entry-id)
     :lines (runtime/coeffect ::entries/lines context {:entry-id entry-id})}))


;; Decision


(defn- warehouse-revisions
  "The revision of each of the connection's warehouse mappings."
  {:malli/schema [:=> [:cat :map] [:map-of :string :int]]}
  [facts]
  (into {} (keep (fn [[id m]] (when (:mapping-revision m) [id (:mapping-revision m)]))) (:warehouse-mappings facts)))


(defn mapping-revisions
  "The mapping revisions the operation's proposal reads: its lines' product mappings and the connection's
  warehouse mappings (a return's warehouse is prefilled from them)."
  {:malli/schema [:=> [:cat :map :map] [:map [:products [:map-of :string :int]] [:warehouses [:map-of :string :int]]]]}
  [facts operation]
  {:products   (into {} (keep #(when-let [id (:external-product-id %)]
                                 (when-let [n (get-in facts [:mappings id :mapping-revision])] [id n])))
                     (proposals/resolve-lines facts operation))
   :warehouses (warehouse-revisions facts)})


(defn mappings-used
  "Board `Source Operation Accepted` § mappings used: each line's key with the mapping revision that resolved it,
  as JSON text."
  {:malli/schema [:=> [:cat :map :map] :string]}
  [facts operation]
  (observations/write-json
    (vec (for [{:keys [line-key external-product-id mapping]} (proposals/resolve-lines facts operation)
               :when (:mapping-revision mapping)]
           {:line-key line-key :external-product-id external-product-id :mapping-revision (:mapping-revision mapping)}))))


(defn- aside?
  {:malli/schema [:=> [:cat :map :string] :boolean]}
  [facts id]
  (let [row (get-in facts [:aside id])]
    (boolean (and row (not (false? (:aside row)))))))


(defn- present
  {:malli/schema [:=> [:cat [:maybe :map]] :map]}
  [m]
  (into {} (remove (comp nil? val)) m))


(defn- comparable
  "What an unedited entry says, to tell a repeat from a change."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :any]}
  [entry lines]
  [(present (select-keys entry [:kind :occurred-at :from-warehouse-id :to-warehouse-id :from-warehouse-name :to-warehouse-name
                                :reason]))
   ;; Names too: a listing or warehouse observed (or renamed) after the operation replaces a fallback name.
   (mapv #(-> (select-keys % [:line-id :stock-item-id :product-name :article :unit :quantity :warehouse-id :warehouse-name
                              :unit-price])
              (assoc :barcodes (some-> (seq (:barcodes %)) sort vec))
              present)
         lines)])


(defn- entry-data
  {:malli/schema [:=> [:cat :string :map [:maybe :map] :uuid] :map]}
  [entry-id {:keys [kind occurred-at from-warehouse-id to-warehouse-id from-warehouse-name to-warehouse-name reason]} stored actor]
  (cond-> {:entry-id entry-id :kind kind :status "pending" :revision (inc (or (:revision stored) 0)) :saved-by actor}
    occurred-at (assoc :occurred-at (Instant/parse occurred-at))
    from-warehouse-id (assoc :from-warehouse-id from-warehouse-id)
    from-warehouse-name (assoc :from-warehouse-name from-warehouse-name)
    to-warehouse-id (assoc :to-warehouse-id to-warehouse-id)
    to-warehouse-name (assoc :to-warehouse-name to-warehouse-name)
    reason (assoc :reason reason)))


(defn- proposal-events
  "Saving or replacing an unedited entry, a source conflict over an edited one, or nothing for a repeat."
  {:malli/schema [:=> [:cat :map :map :map :map :any] [:vector :map]]}
  [facts {:keys [source-operation-id connection-id revision] :as operation} {:keys [entry missing findings prefilled]} {stored :entry lines :lines} now]
  (let [actor    (sync/connector-actor connection-id)
        entry-id (provenance/import-entry-id source-operation-id)
        row      (get-in facts [:imports source-operation-id])
        pending? (= "pending" (:status stored))
        edited?  (and pending? (not= (str (:saved-by stored)) (str actor)))
        missing  (observations/write-json missing)
        findings (observations/write-json (or findings []))
        prefill  (observations/write-json (or prefilled {}))
        used     (mappings-used facts operation)
        ;; A conflict keeps what the connector's entry was saved from: the revision and mappings it reflects.
        import   (fn [entry-revision conflict?]
                   {:type ::provenance/imported-operation-proposed
                    :data {:source-operation-id source-operation-id :connection-id connection-id :revision revision
                           :reflected-revision  (if (and conflict? row) (provenance/reflected-revision row) revision)
                           :entry-id            entry-id :entry-revision entry-revision :missing           missing  :findings findings :source-conflict conflict?
                           :prefilled           prefill
                           :mappings-used       (or (when conflict? (:mappings-used row)) used) :proposed-at (str now)}})]
    (if edited?
      (if (= revision (:revision row))
        []
        [(import (or (:entry-revision row) (:revision stored)) true)])
      (let [saved     (entry-data entry-id entry stored actor)
            new-lines (:lines entry)]
        (if (and pending? row (= revision (:revision row)) (not (:source-conflict row)) (= missing (:missing row))
                 ;; A row written before findings were kept had none to show.
                 (= findings (or (:findings row) (observations/write-json [])))
                 (= prefill (or (:prefilled row) (observations/write-json {})))
                 (= used (:mappings-used row)) (= (comparable stored lines) (comparable saved new-lines)))
          []
          (-> [{:type ::entries/shared-inventory-entry-saved :data saved}]
              (into (entries/line-events entry-id (if pending? lines []) new-lines))
              (conj (import (:revision saved) false))))))))


(defn- withdrawal-events
  {:malli/schema [:=> [:cat :string :map] [:vector :map]]}
  [source-operation-id {stored :entry lines :lines changes :changes}]
  (let [entry-id (provenance/import-entry-id source-operation-id)]
    (-> [{:type ::entries/inventory-draft-discarded :data {:entry-id entry-id :status "discarded" :revision (inc (:revision stored))}}]
        (into (entries/line-events entry-id lines []))
        ;; A member may have made the entry a correction with stock item changes; they go with it.
        (into (entries/change-events entry-id (or changes []) []))
        (conj {:type ::provenance/imported-operation-withdrawn :data {:source-operation-id source-operation-id :entry-id entry-id}}))))


(defn assess
  "What intake does with one operation now: `{:propose events}` (empty for a repeat), `{:withdraw events}` for
  an unedited entry whose operation has no inventory effect any more, or `{:refusal code}`."
  {:malli/schema [:=> [:cat steps/Facts :map [:map [:entry [:maybe :map]] [:lines [:sequential :map]]] :any]
                  [:map [:propose {:optional true} [:vector :map]] [:withdraw {:optional true} [:vector :map]]
                   [:refusal {:optional true} :keyword]]]}
  [facts {:keys [source-operation-id connection-id] :as operation} {stored :entry :as entry} now]
  (let [accepted? (or (contains? (:acceptances facts) source-operation-id) (= "accepted" (:status stored)))
        proposal  (when-not accepted? (proposals/proposal facts operation))
        unedited? (and (= "pending" (:status stored)) (= (str (:saved-by stored)) (str (sync/connector-actor connection-id))))]
    (cond
      accepted? {:refusal :already-accepted}
      (aside? facts source-operation-id) {:refusal :set-aside}
      ;; No inventory effect (any more): an unedited entry is withdrawn; a member's edit is kept, with a source conflict.
      (nil? proposal) (cond unedited? {:withdraw (withdrawal-events source-operation-id entry)}
                            (= "pending" (:status stored)) {:propose (proposal-events facts operation {:missing [] :findings []} entry now)}
                            :else {:refusal :not-resolvable})
      :else {:propose (proposal-events facts operation proposal entry now)})))


;; Commands


(def ProposeImportedOperation
  "What intake read: the operation's revision and, optionally, the mapping revisions its proposal used and its
  entry's revision (0 without one). Anything changed since is stale."
  [:map
   [:source-operation-id provenance/SourceOperationId]
   [:revision [:int {:min 1}]]
   [:product-mapping-revisions {:optional true} [:map-of :string :int]]
   [:warehouse-mapping-revisions {:optional true} [:map-of :string :int]]
   [:entry-revision {:optional true} [:int {:min 0}]]])


(defn- check-connection!
  "The connector acts only for its own connection, and only while it is active."
  {:malli/schema [:=> [:cat :any [:maybe :map] :string] :nil]}
  [actor facts connection-id]
  (when (not= actor (sync/connector-actor connection-id)) (fail! :not-permitted))
  (when (not= "active" (get-in facts [:connection :sync-state])) (fail! :connection-paused)))


(defn- stale?
  "Whether the operation, a mapping or its stored entry changed since intake read it."
  {:malli/schema [:=> [:cat :map :map [:maybe :map] :map] :boolean]}
  [facts operation stored {:keys [revision product-mapping-revisions warehouse-mapping-revisions entry-revision]}]
  (boolean
    (or (not= revision (:revision operation))
        (and product-mapping-revisions (not= product-mapping-revisions (:products (mapping-revisions facts operation))))
        (and warehouse-mapping-revisions (not= warehouse-mapping-revisions (warehouse-revisions facts)))
        (and entry-revision (not= entry-revision (or (get-in stored [:entry :revision]) 0))))))


(defn- checked!
  "The operation, unless unknown, not the actor's connection, paused or changed since intake read it."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [actor operation facts stored]} input]
  (when-not operation (fail! :not-found))
  (check-connection! actor facts (:connection-id operation))
  (when (stale? facts operation stored input) (fail! :stale))
  operation)


(def ^:private command-cofx
  [[:operation ::operation (fn [_ input] (select-keys input [:source-operation-id]))]
   [:facts ::command-facts (fn [{:keys [operation]} _] {:operation operation})]
   [:stored ::stored (fn [_ input] (select-keys input [:source-operation-id]))]])


(defn- instant
  {:malli/schema [:=> [:cat :any] [:maybe inst?]]}
  [value]
  (cond (instance? Instant value) value
        (inst? value) (.toInstant ^java.util.Date value)
        (string? value) (Instant/parse value)))


(def ^:private proposal-event-types
  #{::provenance/imported-operation-proposed ::entries/shared-inventory-entry-saved
    ::entries/inventory-entry-line-saved ::entries/inventory-entry-line-removed
    ::entries/inventory-entry-line-barcode-removed ::entries/inventory-entry-line-barcode-added})


(defcommand propose-imported-operation
  ;; Board `Propose Imported Operation`; the connector acts only for its own connection.
  {:input  ProposeImportedOperation
   :policy ::sync/connector-principal
   :cofx   command-cofx
   :emits  proposal-event-types}
  [{:keys [scope now facts stored] :as context} input]
  (let [operation                 (checked! context input)
        {:keys [propose refusal]} (assess (assoc facts :now (instant now)) operation stored now)]
    (cond
      refusal (fail! refusal)
      (empty? propose) {}
      :else {:events propose
             :fx     (into (records/publish scope) (provenance/dirty-fx [(:connection-id operation)]))})))


;; ponytail: one batch holds the store's only writer for its facts and 100 operations (about 0.3 s); lower it if members
;; notice saves waiting.
(def batch-size
  "How many operations `propose-imported-operations` saves in one commit."
  100)


(defn- pending-entries
  "The import entries of `ids` in any status, pending ones with their lines, by source operation id."
  {:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :string]] [:map-of :string :map]]}
  [context pending ids]
  (let [lines  (into {} (map (juxt :entry-id :lines)) pending)
        stored (sync/load-rows context ::entries/entries (mapv provenance/import-entry-id ids))]
    (into {} (map (fn [[entry-id entry]] [(provenance/import-source entry-id) {:entry entry :lines (get lines entry-id [])}])) stored)))


(defmethod runtime/coeffect ::stored-batch
  [_ context {:keys [pending ids]}]
  (pending-entries context pending ids))


(defcommand propose-imported-operations
  ;; `Propose Imported Operation` for many operations of one connection: the facts are read once and everything
  ;; commits together. An operation that changed since intake read it, or that `assess` refuses, is left out; intake
  ;; reads it again. When the commit itself fails, the processor tries each operation alone.
  {:input  [:map
            [:connection-id :string]
            [:warehouse-mapping-revisions {:optional true} [:map-of :string :int]]
            [:operations [:vector {:min 1 :max batch-size} ProposeImportedOperation]]]
   :policy ::sync/connector-principal
   :cofx   [[:facts ::facts (fn [_ input] (select-keys input [:connection-id]))]
            [:stored ::stored-batch (fn [{:keys [facts]} input]
                                      {:pending (:entries facts) :ids (mapv :source-operation-id (:operations input))})]]
   :emits  proposal-event-types}
  [{:keys [scope now actor facts stored]} {:keys [connection-id operations warehouse-mapping-revisions]}]
  (check-connection! actor facts connection-id)
  (let [known  (proposals/with-shortages (:operations facts))
        facts  (assoc facts :now (instant now))
        _      (when (and warehouse-mapping-revisions (not= warehouse-mapping-revisions (warehouse-revisions facts)))
                 (fail! :stale))
        events (into []
                     (mapcat (fn [{:keys [source-operation-id] :as read}]
                               (let [operation (get known source-operation-id)
                                     entry     (get stored source-operation-id {:entry nil :lines []})]
                                 (when (and operation (not (stale? facts operation entry read)))
                                   (:propose (assess facts operation entry now))))))
                     operations)]
    (if (empty? events)
      {}
      {:events events :fx (into (records/publish scope) (provenance/dirty-fx [connection-id]))})))


(defcommand withdraw-imported-operation
  ;; Intake's withdrawal of an unedited entry whose operation has no inventory effect any more (controller ruling).
  {:input  [:map [:source-operation-id provenance/SourceOperationId] [:revision [:int {:min 1}]] [:entry-revision [:int {:min 1}]]]
   :policy ::sync/connector-principal
   :cofx   command-cofx
   :emits  #{::provenance/imported-operation-withdrawn ::entries/inventory-draft-discarded
             ::entries/inventory-entry-line-removed ::entries/inventory-entry-line-barcode-removed}}
  [{:keys [scope now facts stored] :as context} input]
  (let [operation                  (checked! context input)
        {:keys [withdraw refusal]} (assess (assoc facts :now (instant now)) operation stored now)]
    (cond
      withdraw {:events withdraw
                :fx     (into (records/publish scope) (provenance/dirty-fx [(:connection-id operation)]))}
      (= :not-resolvable refusal) {}
      refusal (fail! refusal)
      :else (fail! :still-resolvable))))


;; Slice 1 · Notice a new source operation


(def IntakeItem
  [:map [:workspace-id :string] [:connection-id :string] [:command :qualified-keyword] [:input :map]])


(defn requests
  "What intake does over one connection's facts: one command per withdrawn operation, then the operations that change
  something in batches, in source operation order. A paused connection proposes and withdraws nothing."
  {:malli/schema [:=> [:cat steps/Facts [:map-of :string :map] :string :string inst?] [:vector IntakeItem]]}
  [facts stored workspace-id connection-id now]
  (if (not= "active" (get-in facts [:connection :sync-state]))
    []
    (let [facts    (assoc facts :now now)
          item     (fn [command input] {:workspace-id workspace-id :connection-id connection-id :command command :input input})
          found    (for [[id operation] (sort-by key (proposals/with-shortages (:operations facts)))
                         :let           [entry (get stored id {:entry nil :lines []})
                                         {:keys [propose withdraw]} (try (assess facts operation entry now)
                                                                         (catch InterruptedException error (throw error))
                                                                         (catch Exception error
                                                                           ;; One operation that cannot be evaluated never stops the others.
                                                                           (mu/log ::operation-skipped :connection-id connection-id :source-operation-id id :error-type (.getName (class error)))
                                                                           {}))]
                         :when          (or (seq propose) withdraw)]
                     [(boolean withdraw) operation {:source-operation-id id :revision (:revision operation)
                                                    :entry-revision      (or (get-in entry [:entry :revision]) 0)}])
          proposed (for [[withdraw? operation read] found :when (not withdraw?)]
                     (assoc read :product-mapping-revisions (:products (mapping-revisions facts operation))))]
      (into (vec (for [[withdraw? _ read] found :when withdraw?] (item ::withdraw-imported-operation read)))
            (map #(item ::propose-imported-operations
                        {:connection-id connection-id :warehouse-mapping-revisions (warehouse-revisions facts) :operations (vec %)}))
            (partition-all batch-size proposed)))))


(defn- stored-entries
  "Every operation's import entry with its lines (pending ones only need them), by source operation id."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:map-of :string :map]]}
  [context pending]
  (let [lines (into {} (map (juxt :entry-id :lines)) pending)]
    (into {} (keep (fn [{:keys [entry-id] :as entry}]
                     (when (provenance/import-entry-id? entry-id)
                       [(provenance/import-source entry-id) {:entry entry :lines (get lines entry-id [])}])))
          (records/all-records context ::entries/entries :entry-id))))


(defn- connection-requests
  {:malli/schema [:=> [:cat :map :uuid :string inst?] [:vector IntakeItem]]}
  [system workspace-id connection-id now]
  (let [context {:bel/system system :scope {:workspace-id workspace-id}}
        facts   (load-facts context connection-id)]
    (requests facts (stored-entries context (:entries facts)) (str workspace-id) connection-id now)))


(defmethod runtime/coeffect ::operations-to-propose
  [_ {:keys [bel/system]} _]
  (sync/found-by system :marketplace-operation-intake (fn [workspace-id {:keys [connection-id]} now] (connection-requests system workspace-id connection-id now))))


(defn- one-by-one
  "The requests that try a failed batch's operations alone, or nil when they would fail the same way or the next round
  reads them again."
  {:malli/schema [:=> [:cat :map :any] [:maybe [:vector :map]]]}
  [{:keys [input] :as request} error]
  (let [{:keys [type retryable?]} (ex-data error)]
    (when (and (:operations input) (not retryable?) (not (#{:stale :not-permitted :connection-paused :forbidden} type)))
      (mapv #(assoc request :id ::propose-imported-operation :input (merge (select-keys input [:warehouse-mapping-revisions]) %))
            (:operations input)))))


(defprocessor ^{:malli/schema [:=> [:cat IntakeItem] bel/ProcessorRequest]} marketplace-operation-intake
  {:todo ::operations-to-propose}
  [{:keys [workspace-id connection-id command input]}]
  (let [request {:type  :command :id command :scope {:workspace-id (parse-uuid workspace-id)}
                 :actor (sync/connector-actor connection-id)
                 :input input}]
    (assoc request :catch #(one-by-one request %))))


;; Slice 9 · Read accepted imported operations and provenance


(def ProvenanceRow
  "Board `Accepted Imported Operations and Provenance`: an accepted record that came from a connection. `revision` is
  the source revision the record reflects (the accepted one, or the last accepted correction's); `automatic` when
  the connector accepted it; `mappings` the product mapping revision each line used; `later-revisions` the source
  revisions observed since, and `pending-proposal` the correction waiting for a member. Never buyer data: a later
  revision says only its number, when it was observed and its status."
  [:map
   [:record-id :string] [:source-operation-id :string] [:connection-id :string] [:connection-label :string]
   [:revision :int] [:accepted-by :string] [:automatic :boolean] [:edited :boolean] [:accepted-at :string]
   [:mappings [:vector [:map [:line-key {:optional true} :string] [:external-product-id :string] [:listing {:optional true} :string]
                        [:mapping-revision :int] [:stock-item-id {:optional true} :string] [:ozon {:optional true} :map]]]]
   [:later-revisions [:vector [:map [:revision :int] [:observed-at {:optional true} :string] [:status {:optional true} :string]]]]
   [:pending-proposal {:optional true}
    [:map [:entry-id :string] [:kind [:enum "amendment" "cancellation"]] [:revision :int] [:source-conflict :boolean]]]])


(defn- reflected
  "The source revision a record reflects: its acceptance's, or that of a correction accepted since."
  {:malli/schema [:=> [:cat :map [:maybe :map]] :int]}
  [acceptance correction]
  (max (provenance/reflected-revision acceptance) (or (:accepted-revision correction) 0)))


(defmethod runtime/coeffect ::provenance-facts
  ;; Every source acceptance once, then each related row by id: operations, corrections and their entries, the
  ;; mapping revisions used, the listings they name and the later source revisions. Never a load per record.
  [_ context {:keys [connection-id]}]
  (let [all         (records/all-records context ::provenance/source-acceptances :source-operation-id)
        operations  (sync/load-rows context ::sync/source-operations (mapv :source-operation-id all))
        connection  #(or (:connection-id %) (get-in operations [(:source-operation-id %) :connection-id]))
        acceptances (filterv #(and (connection %) (or (nil? connection-id) (= connection-id (connection %)))) all)
        corrections (sync/load-rows context ::provenance/source-corrections (mapv :record-id acceptances))
        used        (into {} (map (juxt :source-operation-id (comp vec observations/read-json :mappings-used))) acceptances)
        mapping-ids (vec (for [rows  (vals used) {:keys [external-product-id mapping-revision]} rows
                               :when (and external-product-id mapping-revision)]
                           (products/revision-id external-product-id mapping-revision)))
        later-ids   (vec (for [{:keys [source-operation-id record-id] :as a} acceptances
                               r (range (inc (reflected a (get corrections record-id)))
                                        (inc (get-in operations [source-operation-id :revision] 0)))]
                           (str source-operation-id "#" r)))]
    {:acceptances acceptances
     :connection  (into {} (map (juxt :source-operation-id connection)) acceptances)
     :connections (into {} (for [id (distinct (map connection acceptances))]
                             [id (or (runtime/coeffect ::sync/connection context {:connection-id id}) {:account-label id})]))
     :operations  operations
     :corrections corrections
     :entries     (sync/load-rows context ::entries/entries (vec (keep :entry-id (vals corrections))))
     :used        used
     :mappings    (sync/load-rows context ::products/product-mapping-revisions mapping-ids)
     :listings    (runtime/coeffect ::products/listings-by-id context {:ids (distinct (keep :external-product-id (mapcat val used)))})
     :revisions   (sync/load-rows context ::sync/source-revisions later-ids)}))


(defn provenance-rows
  "The rows of `Accepted Imported Operations and Provenance` from `::provenance-facts`, newest acceptance first."
  {:malli/schema [:=> [:cat :map] [:vector ProvenanceRow]]}
  [{:keys [acceptances connection connections operations corrections entries used mappings listings revisions]}]
  (->> acceptances
       (map (fn [{:keys [source-operation-id record-id accepted-by edited accepted-at] :as acceptance}]
              (let [connection-id (connection source-operation-id)
                    correction    (get corrections record-id)
                    revision      (reflected acceptance correction)
                    pending?      (and (:kind correction) (= "pending" (get-in entries [(:entry-id correction) :status])))]
                (cond-> {:record-id        record-id :source-operation-id source-operation-id :connection-id connection-id
                         :connection-label (sync/connector-label (get connections connection-id))
                         :revision         revision :accepted-by          (str accepted-by)
                         :automatic        (= (str (sync/connector-actor connection-id)) (str accepted-by))
                         :edited           (boolean edited) :accepted-at  (str accepted-at)
                         :mappings         (vec (for [{:keys [line-key external-product-id mapping-revision]} (get used source-operation-id)
                                                      :when (and external-product-id mapping-revision)
                                                      :let [m (get mappings (products/revision-id external-product-id mapping-revision))
                                                            l (get listings external-product-id)
                                                            n (some-> (:name l) str/trim not-empty)]]
                                                  (cond-> {:external-product-id external-product-id :mapping-revision mapping-revision}
                                                    line-key (assoc :line-key (str line-key))
                                                    n (assoc :listing n)
                                                    (:stock-item-id m) (assoc :stock-item-id (:stock-item-id m))
                                                    l (assoc :ozon (proposals/listing-fields (update l :identifiers #(cond-> % (string? %) observations/read-json)))))))
                         :later-revisions  (vec (for [r    (range (inc revision) (inc (get-in operations [source-operation-id :revision] 0)))
                                                      :let [row (get revisions (str source-operation-id "#" r))
                                                            status (some-> row :facts observations/read-json :status)]]
                                                  (cond-> {:revision r}
                                                    (:observed-at row) (assoc :observed-at (str (:observed-at row)))
                                                    (string? status) (assoc :status status))))}
                  pending? (assoc :pending-proposal {:entry-id        (:entry-id correction)                  :kind (:kind correction) :revision (:revision correction)
                                                     :source-conflict (boolean (:source-conflict correction))})))))
       (sort-by (juxt :accepted-at :record-id) #(compare %2 %1))
       vec))


(defreadmodel accepted-imported-operations-and-provenance
  {:input  [:map [:connection-id {:optional true} :string]]
   :output [:map [:records [:vector ProvenanceRow]]]
   :policy ::records/workspace-member
   :cofx   [[:facts ::provenance-facts (fn [_ input] (select-keys input [:connection-id]))]]}
  [{:keys [facts]} _]
  {:records (provenance-rows facts)})
