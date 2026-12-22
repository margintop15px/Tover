(ns tover.marketplace.openings.model
  "Board chapter 45 · Propose Ozon opening stock. When a connection's first load completed, Ozon's stock at its start
  (`openings.calculation`) becomes ordinary pending openings, one per item with a line per Ozon cluster, saved by the
  connector; a member accepts them. It happens once per connection: later loads change nothing, and what a member
  deleted stays deleted. A calculation made under earlier rules (`rules`) is made again once, from its own start and
  snapshot; that changes only pending openings no member touched, and waits until the returns name their places.

  A cluster's surplus that returns without a stated place explain (`calculation/covers`) is no opening stock: beside
  the opening, the connector saves a pending Transfer of each such return from the returns warehouse.

  Stores of one workspace share a cluster's warehouse, where an item has one opening: a later store adds its part to
  the opening an earlier one proposed, as an amendment once that is accepted. Every store's calculation is kept
  apart (`::opening-items`), with the line its part is in."
  (:require
    [bel.core :as bel :refer [defcommand defevent defmodel defprocessor defreadmodel]]
    [bel.runtime :as runtime]
    [clojure.string :as str]
    [tover.catalogues.records :as records :refer [Id]]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.movements :as movements]
    [tover.inventory.openings :as openings]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.openings.calculation :as calculation]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.products.model :as products]
    [tover.marketplace.provenance :as provenance :refer [At Ref]]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations])
  (:import
    [java.time Instant]))


(def messages
  {:not-permitted     "Not permitted"
   :connection-paused "Connection paused"
   :not-ready         "The first load is not completed."
   :nothing-to-add    "The operation completes no calculated opening."
   :already-proposed  "Opening stock is already proposed."})


(defn- fail!
  {:malli/schema [:=> [:cat :keyword] :nil]}
  [code]
  (records/fail! code (messages code) {}))


;; Events and models


(def rules
  "The version of the calculation's rules. 2 (board, 2026-12-17): Ozon's returns place, disputed supplies, no zero lines.
  3 (board, 2026-12-17): returns count where they arrived, an undated cancelled order that came back is a move, and
  returns without a place cover surpluses."
  3)


(def OpeningStock
  "Board `Ozon Opening Stock Proposed`: the connection's one calculation. `missing-access` (data the key cannot read)
  and `counted` (the source operations it counted) are JSON lists; `rules` what it was calculated by, 1 when absent."
  [:map [:connection-id Ref] [:start At] [:snapshot-run Ref] [:snapshot-at {:optional true} At]
   [:state [:enum "proposed" "nothing to propose" "access missing"]] [:missing-access :string] [:counted :string] [:proposed-at At]
   [:rules {:optional true} [:int {:min 1}]]])


(def OpeningItem
  "One item's calculation, `<connection>|<item>`, as JSON: `calculation/Calculated`, each line with the `:line-id` its
  part is proposed in (none when it was not proposed). A recalculation is the next revision."
  [:map [:opening-item-id Id] [:opening-item-revision-id Id] [:connection-id Ref] [:revision [:int {:min 1}]] [:calculation :string] [:calculated-at At]])


(defevent ozon-opening-stock-proposed {:schema OpeningStock})
(defevent ozon-opening-item-calculated {:schema OpeningItem})
(defevent ozon-opening-stock-recalculated
  ;; Because of the operation it names, else by newer `rules`. `counted` are the operations it counts now.
  {:schema [:map [:connection-id Ref] [:source-operation-id {:optional true} provenance/SourceOperationId] [:revision {:optional true} [:int {:min 1}]]
            [:recalculated-at At] [:counted :string] [:state {:optional true} (into [:enum] ["proposed" "nothing to propose" "access missing"])]
            [:rules {:optional true} [:int {:min 1}]]]})


(defmodel opening-stocks
  {:id     :connection-id :store :catalogue :schema OpeningStock :policy ::records/workspace-member
   :events {::ozon-opening-stock-proposed     {:create [:start :snapshot-run :snapshot-at :state :missing-access :counted :proposed-at :rules]}
            ::ozon-opening-stock-recalculated {:set [:counted :state :rules]}}})


(defmodel opening-items
  {:id     :opening-item-id :store :catalogue :schema OpeningItem :policy ::records/workspace-member
   :events {::ozon-opening-item-calculated {:set [:opening-item-revision-id :connection-id :revision :calculation :calculated-at]}}})


(defmodel opening-item-revisions
  {:id     :opening-item-revision-id :store :catalogue :schema OpeningItem :policy ::records/workspace-member
   :events {::ozon-opening-item-calculated {:create [:opening-item-id :connection-id :revision :calculation :calculated-at]}}})


(defn- item-id
  {:malli/schema [:=> [:cat :string :string] :string]}
  [connection-id item]
  (provenance/opening-item (provenance/opening-entry-id connection-id item)))


(defn- item-event
  {:malli/schema [:=> [:cat :string :map :int inst?] :map]}
  [connection-id item revision now]
  (let [id (item-id connection-id (:item item))]
    {:type ::ozon-opening-item-calculated
     :data {:opening-item-id id :opening-item-revision-id (str id "#" revision) :connection-id connection-id :revision revision
            :calculation     (observations/write-json (dissoc item :connection-id :revision)) :calculated-at (str now)}}))


(defn- read-item
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [calculation connection-id revision]}]
  (assoc (observations/read-json calculation) :connection-id connection-id :revision revision))


(defn all-items
  "Every store's calculated items by `opening-item-id`."
  {:malli/schema [:=> [:cat :map] [:map-of :string :map]]}
  [context]
  (into {} (map (juxt :opening-item-id read-item)) (records/all-records context ::opening-items :opening-item-id)))


(defn shares
  "The calculated quantity of an opening line: the parts every store has in it."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]] :string] [:int {:min 0}]]}
  [items line-id]
  (reduce + 0 (for [item items line (:lines item) :when (= line-id (:line-id line))] (calculation/opening line))))


;; Facts


(def ^:private needed-domains
  "Without one of these kinds of data nothing is calculated (board `Ozon Opening Stock Calculation`)."
  ["stock-by-warehouse" "fbo-postings" "returns" "supplies" "removals"])


(defn- completed-run
  "The connection's newest completed run, with the time its stock was read."
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [context connection-id]
  (when-let [{:keys [run-id] :as run} (last (sort-by :completed-at (sync/rows-where context ::sync/sync-runs :run-id {:connection-id connection-id :run-state "completed"})))]
    (assoc run :snapshot-at (some #(when (= run-id (:run-id %)) (:observed-at %)) (sync/finished-passes context connection-id "stock-by-warehouse")))))


(defmethod runtime/coeffect ::facts
  ;; What the proposal decides from: the connection's facts as intake reads them, its completed run with the stock
  ;; figures, and every store's openings.
  [_ context {:keys [connection-id]}]
  (let [facts (operations/load-facts context connection-id)
        run   (completed-run context connection-id)]
    (assoc facts
           :run run
           :figures (if run (sync/stock-figures context connection-id (:run-id run)) [])
           :stocks (into {} (map (juxt :connection-id identity)) (records/all-records context ::opening-stocks :connection-id))
           :items (all-items context)
           ;; Emptied openings may get lines again: their next revision follows the discard's.
           :closed (into {} (comp (filter #(and (provenance/opening-entry-id? (:entry-id %)) (not= "pending" (:status %)))) (map (juxt :entry-id :revision)))
                         (records/all-records context ::entries/entries :entry-id))
           :connectors (into #{} (map (comp str sync/connector-actor :connection-id)) (records/all-records context ::connections/connections :connection-id))
           :all-warehouse-mappings (vec (vals (runtime/coeffect :tover.marketplace.warehouses.model/mappings context {})))
           :seller-costs (runtime/coeffect ::products/seller-costs context
                                           {:stock-item-ids (mapv :stock-item-id (:stock-items (:guard-facts facts))) :listing-ids (mapv :external-product-id (:products facts))}))))


;; Decision: where a calculated line goes


(defn- pair
  "What an opening is one of: the item and warehouse, by id or by the name (and article) acceptance registers; nil
  without a warehouse."
  {:malli/schema [:=> [:cat :map] [:maybe [:tuple :any :any]]]}
  [{:keys [stock-item-id product-name article warehouse-id warehouse-name]}]
  (when-let [warehouse (or warehouse-id (acceptance/text-key warehouse-name))]
    [(or stock-item-id [(acceptance/text-key product-name) (acceptance/text-key article)]) warehouse]))


(defn- standing
  "The latest revision of every accepted record still in effect, with its lines."
  {:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  [{:keys [records lines]}]
  (let [by-revision (group-by :record-revision-id lines)]
    (into [] (comp (map #(apply max-key :revision (val %))) (remove :cancelled) (map #(assoc % :lines (get by-revision (:record-revision-id %) []))))
          (group-by :record-id records))))


(defn- edited?
  "Whether someone other than a connector last saved the entry. Stores share an opening, so any connector counts."
  {:malli/schema [:=> [:cat :map :map] :boolean]}
  [{:keys [connectors]} entry]
  (not (contains? connectors (str (:saved-by entry)))))


(defn- original-line-id
  "The line id of a proposed opening record's line on `warehouse-id`: the one its part was proposed under."
  {:malli/schema [:=> [:cat :map :string :string] :string]}
  [{:keys [items all-warehouse-mappings]} record-id warehouse-id]
  (let [at (into {} (comp (filter #(= "confirmed" (:state %))) (map (juxt :external-warehouse-id :warehouse-id))) all-warehouse-mappings)]
    (or (some #(when (= warehouse-id (at (:place %))) (:line-id %)) (:lines (get items (provenance/opening-item record-id))))
        (str record-id "|" warehouse-id))))


(defn- index
  "What already stands on each pair: the `:accepted` opening, the `:pending` one with its line, `:counted?` a
  correction, and `:other?` history that no store's calculation covers."
  {:malli/schema [:=> [:cat :map :string] :map]}
  [{:keys [history entries stocks]} connection-id]
  (let [covered? (fn [record-id] (or (provenance/return-cover-id? record-id)
                                     (and (provenance/import-entry-id? record-id)
                                          (some #(.startsWith ^String (provenance/import-source record-id) (str % ":")) (conj (keys stocks) connection-id)))))
        found    (reduce (fn [found [{:keys [kind record-id] :as record} line]]
                           (update found (pair line) merge
                                   (cond (= "opening" kind) {:accepted record}
                                         (= "correction" kind) {:counted? true}
                                         (covered? record-id) {}
                                         :else {:other? true})))
                         {} (for [record (standing history) line (:lines record)] [record line]))]
    (reduce (fn [found [entry line]] (cond-> found (pair line) (update (pair line) assoc :pending {:entry entry :line line})))
            found
            (for [entry entries :when (and (= "opening" (:kind entry)) (not (:cancel entry)) (not (:amends entry))) line (:lines entry)] [entry line]))))


(defn- target
  "Where a line of `quantity` goes (board `Propose Ozon Opening Stock` § Rules and § Another store in the same
  cluster): `{:to :own}`, `{:to :pending}` or `{:to :accepted}` the opening another store proposed, or nil."
  {:malli/schema [:=> [:cat :map :map :map] [:maybe :map]]}
  [facts standing line]
  (let [{:keys [accepted counted? other?] {:keys [entry] :as pending} :pending} (get standing (pair line))]
    (cond
      counted? nil
      accepted (when (provenance/opening-entry-id? (:record-id accepted))
                 {:to :accepted :record accepted :line-id (original-line-id facts (:record-id accepted) (:warehouse-id line))})
      pending (when (provenance/opening-entry-id? (:entry-id entry))
                {:to :pending :entry entry :line-id (:line-id (:line pending))})
      other? nil
      :else {:to :own})))


(defn- entry-events
  "The connector saving `entry`, an opening unless it says otherwise, with `lines`; `stored` is the pending entry it replaces."
  {:malli/schema [:=> [:cat :string [:maybe :map] :map [:sequential :map]] [:vector :map]]}
  [connection-id stored {:keys [entry-id] :as entry} lines]
  (into [{:type ::entries/shared-inventory-entry-saved
          :data (merge {:kind "opening"} (into {} (remove (comp nil? val)) entry)
                       {:status "pending" :revision (inc (:revision stored 0)) :saved-by (sync/connector-actor connection-id)})}]
        (entries/line-events entry-id (vec (:lines stored)) (vec lines))))


(defn- revision-events
  "The calculated opening `opening-id` with its lines as `change` makes them: a pending one, or the pending amendment
  of an accepted one, is saved again; an accepted one gets an amendment, unless `:pending-only`. A pending opening
  keeps no line of 0 and goes without lines. Nothing for one a member edited or deleted, and nothing when the lines
  stay equal."
  {:malli/schema [:=> [:cat :map :string :string fn?] [:vector :map]]}
  [{:keys [history entries pending-only] :as facts} connection-id opening-id change]
  (let [{:keys [record-revision-id revision occurred-at]} (some #(when (= opening-id (:record-id %)) %) (standing history))
        {:keys [lines] :as pending} (some #(when (or (= opening-id (:entry-id %)) (and record-revision-id (= record-revision-id (:amends %)))) %) entries)
        save (fn [stored entry lines]
               (let [changed (cond->> (change lines) (not (:amends entry)) (filterv (comp not #{0} :quantity)))]
                 (cond (= lines changed) []
                       (empty? changed) (into [{:type ::entries/inventory-draft-discarded
                                                :data {:entry-id (:entry-id stored) :status "discarded" :revision (inc (:revision stored))}}]
                                              (entries/line-events (:entry-id stored) lines []))
                       :else (entry-events connection-id stored entry changed))))]
    (cond
      pending (if (edited? facts pending) [] (save pending (dissoc pending :lines :revision :saved-by :blockers) (vec lines)))
      (and record-revision-id (not pending-only)) (save nil {:entry-id (provenance/opening-correction-id opening-id revision) :occurred-at occurred-at :amends record-revision-id}
                                                        (mapv #(assoc % :line-id (original-line-id facts opening-id (:warehouse-id %)))
                                                              (:lines (:facts (entries/latest-revision history record-revision-id)))))
      :else [])))


(defn- raised
  "`lines` with `added` units per line id."
  {:malli/schema [:=> [:cat [:sequential :map] [:map-of :string :int]] [:vector :map]]}
  [lines added]
  (mapv #(cond-> % (added (:line-id %)) (update :quantity (fnil + 0) (added (:line-id %)))) lines))


(defn- opening-of
  "The opening another store proposed that a part goes to."
  {:malli/schema [:=> [:cat :map] :string]}
  [{:keys [entry record]}]
  (or (:entry-id entry) (:record-id record)))


(defn- added-units
  "Units per line id of the parts."
  {:malli/schema [:=> [:cat [:sequential :map]] [:map-of :string :int]]}
  [parts]
  (reduce #(update %1 (:line-id %2) (fnil + 0) (:quantity %2)) {} parts))


(defn- addition-events
  "Another store's openings with this store's parts."
  {:malli/schema [:=> [:cat :map :string [:sequential :map]] [:vector :map]]}
  [facts connection-id parts]
  (into [] (mapcat (fn [[opening-id parts]] (revision-events facts connection-id opening-id #(raised % (added-units parts)))))
        (sort-by key (group-by opening-of parts))))


(defn- entry-line
  "The entry line of a calculated one: the item by its stock item or Ozon listing, the cluster by its Tover warehouse
  or name, nothing for a warehouse in no known cluster, and the known unit cost."
  {:malli/schema [:=> [:cat :map :map :map] :map]}
  [{:keys [costs] :as facts} {:keys [line stock-item-id external-product-id]} {:keys [place] :as calculated}]
  (let [cost (or (get-in costs [stock-item-id :cost]) (get-in costs [external-product-id :cost]))]
    (cond-> (merge line (proposals/warehouse facts place) {:quantity (calculation/opening calculated)})
      cost (assoc :unit-cost cost))))


(defn- placed
  "The item with each line above 0 given its `:line-id`, and those lines as `target` sends them."
  {:malli/schema [:=> [:cat :map :string :map :map] [:map [:item :map] [:parts [:vector :map]]]]}
  [facts connection-id standing item]
  (reduce (fn [found calculated]
            (let [line (entry-line facts item calculated)
                  part (when (pos? (:quantity line)) (target facts standing line))
                  id   (when part (or (:line-id part) (provenance/opening-line-id connection-id (:item item) (:place calculated))))]
              (cond-> (update-in found [:item :lines] conj (cond-> calculated id (assoc :line-id id)))
                part (update :parts conj (assoc part :line-id id :quantity (:quantity line) :line (assoc line :line-id id))))))
          {:item (assoc item :lines []) :parts []}
          (:lines item)))


(defn- cover-events
  "The pending Transfers of the returns that cover the items' surpluses, each a second after its receipt."
  {:malli/schema [:=> [:cat :map :string [:sequential :map]] [:vector :map]]}
  [facts connection-id items]
  (into [] cat
        (for [{:keys [item line covers]} items {:keys [source place quantity occurred-at]} covers
              :let [id (provenance/return-cover-id connection-id item source place)
                    from (proposals/warehouse facts (provenance/returns-place connection-id))
                    to (proposals/warehouse facts place)]]
          (entry-events connection-id nil {:entry-id          id :kind "transfer"
                                           :occurred-at       (.plusSeconds (Instant/parse occurred-at) 1)
                                           :from-warehouse-id (:warehouse-id from) :from-warehouse-name (:warehouse-name from)
                                           :to-warehouse-id   (:warehouse-id to) :to-warehouse-name     (:warehouse-name to)}
                        [(assoc line :line-id id :quantity quantity)]))))


(defn- known-costs
  "The cost of every item (`openings/costs`) and unmapped listing."
  {:malli/schema [:=> [:cat :map [:sequential :map]] :map]}
  [{:keys [history seller-costs]} items]
  (openings/costs history (mapcat (juxt :stock-item-id :external-product-id) items) seller-costs))


(defn- with-members-values
  "The operations as members completed or changed them (`calculation/stated`): an import entry no connector saved
  last, or the accepted record."
  {:malli/schema [:=> [:cat :map [:sequential :string]] [:map-of :string :map]]}
  [{:keys [history entries operations] :as facts} operation-ids]
  (let [pending (into {} (comp (filter #(edited? facts %)) (map (juxt :entry-id identity))) entries)
        records (into {} (map (juxt :record-id identity)) (standing history))]
    (into {} (for [id    operation-ids
                   :let  [operation (get operations id) entry-id (provenance/import-entry-id id)
                          {:keys [record-revision-id lines] :as record} (get records entry-id)]
                   :when operation]
               [id (calculation/stated facts operation (or (get pending entry-id)
                                                           (when record (assoc (movements/collapse record lines) :record-revision-id record-revision-id))))]))))


(defn proposal-events
  "The connection's one opening stock proposal from `::facts`, at `now`."
  {:malli/schema [:=> [:cat :map :string inst?] [:vector :map]]}
  [{:keys [connection run figures] :as facts} connection-id now]
  (let [start   (:opening-start connection)
        missing (filterv (complement (connections/decode-domains (:finished-domains run))) needed-domains)
        result  (fn [state more]
                  {:type ::ozon-opening-stock-proposed
                   :data (merge {:connection-id  connection-id :start start :snapshot-run (:run-id run)                 :state state
                                 :missing-access (observations/write-json missing) :counted "[]" :proposed-at (str now) :rules rules}
                                (when (:snapshot-at run) {:snapshot-at (:snapshot-at run)}) more)})]
    (if (seq missing)
      [(result "access missing" {})]
      (let [standing                (index facts connection-id)
            {:keys [items counted]} (calculation/calculate (assoc facts :operations (with-members-values facts (vec (keys (:operations facts)))))
                                                           {:start  start :snapshot-run (:run-id run) :snapshot-at (:snapshot-at run) :figures figures
                                                            ;; Where an opening may not be proposed, its stock is not Tover's to explain.
                                                            :cover? (fn [{:keys [line]} place] (some? (target facts standing (merge line (proposals/warehouse facts place)))))})
            facts                   (assoc facts :costs (known-costs facts items))
            placed                  (mapv #(placed facts connection-id standing %) items)
            own (for [{:keys [item parts]} placed :let [lines (filter (comp #{:own} :to) parts)] :when (seq lines)]
                  (entry-events connection-id nil {:entry-id    (provenance/opening-entry-id connection-id (:item item))
                                                   :occurred-at (Instant/parse start)}
                                (map :line lines)))]
        (-> [(result (if (or (some (comp seq :parts) placed) (some (comp seq :covers) items)) "proposed" "nothing to propose") {:counted (observations/write-json counted)})]
            (into (map #(item-event connection-id (:item %) 1 now)) placed)
            (into cat own)
            (into (cover-events facts connection-id items))
            (into (addition-events facts connection-id (remove (comp #{:own} :to) (mapcat :parts placed)))))))))


(defn completed-items
  "Board `Recalculate Ozon Opening Stock`: the connection's calculated items that named the operation as a reason and
  no longer lack anything of it, each as before and as recalculated. The operation's listings count under the items
  they were calculated as, also when an item was registered for one since."
  {:malli/schema [:=> [:cat :map :string :string] [:vector [:tuple :map :map]]]}
  [{:keys [stocks items] :as facts} connection-id source-operation-id]
  (let [named? #(some (comp #{source-operation-id} :source) (:reasons %))
        own    (filterv #(= connection-id (:connection-id %)) (vals items))]
    (if-let [operation (when (some named? own) (get (with-members-values facts [source-operation-id]) source-operation-id))]
      (let [found (if (calculation/concerns? (get stocks connection-id) operation)
                    (calculation/effects (assoc facts :own-items (into #{} (map :item) own)) operation)
                    {:effects [] :reasons []})]
        (into [] (comp (filter named?) (map (juxt identity #(calculation/recalculate % source-operation-id (select-keys found [:effects :reasons])))) (remove (comp named? second)))
              (sort-by :item own)))
      [])))


(defn- proposed-in
  "The opening a proposed line is part of."
  {:malli/schema [:=> [:cat :string] :string]}
  [line-id]
  (subs line-id 0 (str/last-index-of line-id "|")))


(defn- recalculated-item
  "The entry events of one recalculated item, and the item with the lines of its new places placed. Its proposed lines
  take the calculated quantity of every store (`shares`), and go at 0. A place without a line gets one above 0, unless
  the opening was deleted."
  {:malli/schema [:=> [:cat :map :string [:tuple :map :map]] [:map [:item :map] [:events [:vector :map]]]]}
  [{:keys [items history entries closed] :as facts} connection-id [before after]]
  (let [opening-id (provenance/opening-entry-id connection-id (:item after))
        known      (into #{} (comp (filter :line-id) (map :place)) (:lines before))
        fresh      (placed facts connection-id (index facts connection-id) (update after :lines (partial filterv (comp not known :place))))
        after      (update after :lines #(vec (sort-by :place (into (filterv (comp known :place) %) (:lines (:item fresh))))))
        items      (vals (assoc items (item-id connection-id (:item after)) after))
        sets       (into {} (comp (keep :line-id) (map (juxt identity #(shares items %)))) (filter (comp known :place) (:lines after)))
        own        (mapv :line (filter (comp #{:own} :to) (:parts fresh)))
        others     (remove (comp #{:own} :to) (:parts fresh))
        added      (added-units others)
        change     (fn [id] (fn [lines]
                              (cond-> (raised (mapv #(cond-> % (sets (:line-id %)) (assoc :quantity (sets (:line-id %)))) lines) added)
                                (= opening-id id) (into own))))
        proposed   (into (into #{} (map proposed-in) (keys sets)) (map opening-of) others)
        exists?    (or (some #(= opening-id (:entry-id %)) entries) (some #(= opening-id (:record-id %)) (:records history)))
        emptied?   (fn [line-id] (and (= 0 (get sets line-id))
                                      (some #(and (= (proposed-in line-id) (:entry-id %)) (not (:amends %)) (not (edited? facts %))) entries)))]
    {:item   (update after :lines (partial mapv #(cond-> % (some-> (:line-id %) emptied?) (dissoc :line-id))))
     :events (into (into [] (mapcat #(revision-events facts connection-id % (change %))) (sort (cond-> proposed exists? (conj opening-id))))
                   ;; The item had no line of its own so far: its opening starts now.
                   (when (and (seq own) (not exists?) (not (contains? proposed opening-id)))
                     (entry-events connection-id (when-let [revision (get closed opening-id)] {:revision revision}) {:entry-id opening-id :occurred-at (Instant/parse (get-in facts [:stocks connection-id :start]))} own)))}))


(defn recalculation-events
  "What completing operation `source-operation-id` changes, from `::facts`, at `now`; nil when it completes nothing."
  {:malli/schema [:=> [:cat :map :string :string inst?] [:maybe [:vector :map]]]}
  [facts connection-id source-operation-id now]
  (when-let [completed (seq (completed-items facts connection-id source-operation-id))]
    (let [facts   (assoc facts :costs (known-costs facts (map second completed)))
          counted (observations/read-json (get-in facts [:stocks connection-id :counted]))
          units   (fn [item] (reduce + (for [line (:lines item) term [:sold :removed :returned :supplied]] (term line))))
          moved?  (some (fn [[before after]] (not= (units before) (units after))) completed)]
      (into [{:type ::ozon-opening-stock-recalculated
              :data (merge {:connection-id   connection-id :source-operation-id source-operation-id :revision (get-in facts [:operations source-operation-id :revision])
                            :recalculated-at (str now)     :counted             (observations/write-json (cond-> counted moved? (-> (conj source-operation-id) distinct vec)))}
                           ;; What the calculation was made by stays.
                           (select-keys (get-in facts [:stocks connection-id]) [:state :rules]))}]
            (mapcat (fn [[before _ :as pair]]
                      (let [{:keys [item events]} (recalculated-item facts connection-id pair)]
                        (into [(item-event connection-id item (inc (:revision before)) now)] events))))
            completed))))


(defn- outdated?
  "Whether a connection's stored calculation was made under earlier rules."
  {:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  [{:keys [state] :as stock}]
  (boolean (and stock (not= "access missing" state) (< (:rules stock 1) rules))))


(defn renewal-events
  "Board `Propose Ozon Opening Stock` § one-time recalculation: the stored calculation made again by the current rules,
  from its own start, snapshot and stated stock, at `now`. Accepted, edited and deleted openings stay, and returns
  cover nothing of their items."
  {:malli/schema [:=> [:cat :map :string inst?] [:vector :map]]}
  [{:keys [stocks items operations entries] :as facts} connection-id now]
  (let [{:keys [start snapshot-run snapshot-at]} (get stocks connection-id)
        own (into {} (comp (filter #(= connection-id (:connection-id %))) (map (juxt :item identity))) (vals items))
        standing (index facts connection-id)
        untouched (into #{} (comp (filter #(and (not (:amends %)) (not (edited? facts %)))) (map :entry-id)) entries)
        cover? (fn [{:keys [item line]} place]
                 (and (every? (comp untouched proposed-in) (keep :line-id (:lines (get own item))))
                      (some? (target facts standing (merge line (proposals/warehouse facts place))))))
        facts (assoc facts :own-items (set (keys own)) :pending-only true
                     :operations (with-members-values facts (vec (keys operations))))
        calculated (calculation/calculate facts {:start start :snapshot-run snapshot-run :snapshot-at snapshot-at :stored (sort-by :item (vals own)) :cover? cover?})
        facts (assoc facts :costs (known-costs facts (:items calculated)))
        plain #(observations/write-json (dissoc % :connection-id :revision))
        renewed (for [{:keys [item] :as after} (:items calculated)
                      :let [before (get own item {:item item :lines []})
                            proposed (into {} (comp (filter :line-id) (map (juxt :place :line-id))) (:lines before))
                            places (set (map :place (:lines after)))
                            ;; A place the rules know no more, such as a warehouse in no cluster, has a line of 0 left to take back.
                            lines (into (mapv #(cond-> % (proposed (:place %)) (assoc :line-id (proposed (:place %)))) (:lines after))
                                        (for [[place id] proposed :when (not (places place))] (assoc (calculation/line place {}) :line-id id)))]]
                  [before (recalculated-item facts connection-id [before (assoc after :lines lines)])])]
    (into (into [{:type ::ozon-opening-stock-recalculated
                  :data {:connection-id connection-id :recalculated-at (str now) :counted (observations/write-json (:counted calculated)) :rules rules
                         :state         (if (or (some :line-id (mapcat (comp :lines :item second) renewed)) (some (comp seq :covers) (:items calculated))) "proposed" "nothing to propose")}}]
                (cover-events facts connection-id (:items calculated)))
          (mapcat (fn [[before {:keys [item events]}]]
                    (cond->> events (not= (plain before) (plain item)) (into [(item-event connection-id item (inc (:revision before 0)) now)]))))
          renewed)))


(defcommand propose-ozon-opening-stock
  ;; Board `Propose Ozon Opening Stock`: once per connection, by its connector, from the facts of this commit; and once
  ;; more when its calculation was made under earlier rules. `rules` tells that command from the first one.
  {:input  [:map [:connection-id Ref] [:rules {:optional true} [:int {:min 1}]]]
   :policy ::sync/connector-principal
   :cofx   [[:facts ::facts (fn [_ input] input)]]
   :emits  #{::ozon-opening-stock-proposed ::ozon-opening-stock-recalculated ::ozon-opening-item-calculated ::entries/inventory-draft-discarded ::entries/shared-inventory-entry-saved ::entries/inventory-entry-line-saved
             ::entries/inventory-entry-line-removed ::entries/inventory-entry-line-barcode-removed ::entries/inventory-entry-line-barcode-added}}
  [{:keys [scope actor now facts]} {:keys [connection-id]}]
  (let [{:keys [connection stocks run]} facts
        stock (get stocks connection-id)]
    (when (not= actor (sync/connector-actor connection-id)) (fail! :not-permitted))
    (when (and stock (not (outdated? stock))) (fail! :already-proposed))
    (when (not= "active" (:sync-state connection)) (fail! :connection-paused))
    (when-not (or stock (and run (:opening-start connection))) (fail! :not-ready))
    {:events ((if stock renewal-events proposal-events) facts connection-id now)
     :fx     (into (records/publish scope) (provenance/dirty-fx [connection-id]))}))


(defcommand recalculate-ozon-opening-stock
  ;; Board `Recalculate Ozon Opening Stock`: the facts an operation lacked appeared. `items` are the ones it completes;
  ;; they tell a later completion of the same revision from a repeat.
  {:input  [:map [:connection-id Ref] [:source-operation-id provenance/SourceOperationId] [:revision [:int {:min 1}]] [:items [:vector :string]]]
   :policy ::sync/connector-principal
   :cofx   [[:facts ::facts (fn [_ input] (select-keys input [:connection-id]))]]
   :emits  #{::ozon-opening-stock-recalculated ::ozon-opening-item-calculated ::entries/inventory-draft-discarded ::entries/shared-inventory-entry-saved ::entries/inventory-entry-line-saved
             ::entries/inventory-entry-line-removed ::entries/inventory-entry-line-barcode-removed ::entries/inventory-entry-line-barcode-added}}
  [{:keys [scope actor now facts]} {:keys [connection-id source-operation-id]}]
  (when (not= actor (sync/connector-actor connection-id)) (fail! :not-permitted))
  (when (not= "active" (:sync-state (:connection facts))) (fail! :connection-paused))
  (let [events (recalculation-events facts connection-id source-operation-id now)]
    (when-not events (fail! :nothing-to-add))
    {:events events
     :fx     (into (records/publish scope) (provenance/dirty-fx [connection-id]))}))


;; Read


(def ^:private terms [:current :sold :removed :returned :supplied])


(defn- calculation-of
  "How the calculated quantity of a line came about, over the stores that have a part in it: their summed `:terms`,
  what makes it uncertain, and the name of an Ozon warehouse in no known cluster."
  {:malli/schema [:=> [:cat [:sequential [:tuple :map :map]] [:map-of :string :map]] :map]}
  [parts warehouses]
  (let [lines (map second parts)
        place (some #(when-not (:clustered? %) (:place %)) lines)]
    (cond-> {:terms   (into {} (map (fn [term] [term (reduce + (map term lines))])) terms)
             :opening (reduce + (map calculation/opening lines))
             :reasons (into [] (comp (mapcat (comp :reasons first)) (map #(select-keys % [:reason :source])) (distinct)) parts)}
      place (assoc :place-name (get-in warehouses [place :name] place)))))


(defmethod runtime/coeffect ::opening-calculations
  [_ context {:keys [entry-ids]}]
  (let [openings (filterv #(or (provenance/opening-entry-id? %) (provenance/opening-correction-id? %)) entry-ids)
        imports  (filterv provenance/import-entry-id? entry-ids)
        ;; An amendment's lines keep the line ids of the opening it amends.
        opened   (into #{} (map #(str "opening:" (provenance/opening-item %))) openings)
        parts    (when (seq opened)
                   (group-by (comp :line-id second)
                             (for [item  (sort-by (juxt :connection-id :item) (vals (all-items context))) line (:lines item)
                                   :when (some-> (:line-id line) proposed-in opened)]
                               [item line])))
        places   (into [] (comp (mapcat val) (map second) (remove :clustered?) (map :place) (distinct)) parts)
        counted  (when (seq imports)
                   (into #{} (comp (mapcat #(observations/read-json (:counted %))) (map provenance/import-entry-id))
                         (records/all-records context ::opening-stocks :connection-id)))]
    {:lines   (update-vals (or parts {}) #(calculation-of % (sync/load-rows context ::sync/external-warehouses places)))
     :counted (filterv (or counted #{}) imports)}))


(defn- shortfalls
  "Board 45, 2026-12-22: the lines whose formula fell below 0. No opening is proposed for them; Ozon holds `units`
  fewer than the loaded operations give, usually for operations Tover does not read."
  {:malli/schema [:=> [:cat :map :string] [:vector [:map [:name :string] [:place :string] [:units pos-int?]]]]}
  [context connection-id]
  (let [items  (map read-item (sync/rows-where context ::opening-items :opening-item-id {:connection-id connection-id}))
        short  (for [item items line (:lines item) :when (calculation/negative? line)] [item line])
        places (sync/load-rows context ::sync/external-warehouses (into [] (comp (map (comp :place second)) (distinct)) short))]
    (vec (sort-by (juxt :name :place)
                  (for [[{:keys [line]} {:keys [place] :as calculated}] short]
                    {:name  (str/join " · " (remove str/blank? [(:product-name line) (:article line)]))
                     :place (get-in places [place :name] place)
                     :units (- (calculation/total calculated))})))))


(defmethod runtime/coeffect ::readiness
  ;; Board chapter 41 · Read opening-stock readiness, for Sync Status and Coverage. Only ids are read: the page asks
  ;; every few seconds and a store may have thousands of pending entries.
  [_ context {:keys [connection-id opening-start]}]
  (when opening-start
    (if-let [{:keys [state missing-access]} (get (sync/load-rows context ::opening-stocks [connection-id]) connection-id)]
      (let [missing (observations/read-json missing-access)
            mine    (provenance/opening-entry-id connection-id "")
            short   (shortfalls context connection-id)]
        (cond-> {:opening-stock    state
                 :openings-pending (count (filter #(str/starts-with? % mine) (sync/values-where context ::entries/entries :entry-id {:status "pending"})))}
          (seq missing) (assoc :missing-access missing)
          (seq short) (assoc :shortfalls short)))
      {:opening-stock "loading"})))


(defreadmodel pending-opening-calculations
  ;; Board `Read how an Ozon opening was calculated`: for the calculated openings among the pending `entry-ids` each
  ;; line's calculation, and which imported operations among them a calculation counted.
  {:input  [:map [:entry-ids [:vector [:string {:max 1000}]]]]
   :output [:map [:lines [:map-of :string :map]] [:counted [:vector :string]]]
   :policy ::records/workspace-member
   :cofx   [[:found ::opening-calculations (fn [_ input] input)]]}
  [{:keys [found]} _]
  found)


;; Intake


(def IntakeItem
  [:map [:workspace-id :string] [:connection-id :string] [:command :qualified-keyword] [:input :map]])


(defn- recalculations
  "The operations named in the connection's check reasons that now complete an item. The facts are loaded only when
  there is a reason."
  {:malli/schema [:=> [:cat :map :string] [:vector :map]]}
  [context connection-id]
  (let [sources (into (sorted-set) (mapcat #(map :source (:reasons (read-item %)))) (sync/rows-where context ::opening-items :opening-item-id {:connection-id connection-id}))]
    (if (empty? sources)
      []
      (let [facts (runtime/coeffect ::facts context {:connection-id connection-id})]
        (into [] (for [source sources
                       :let   [completed (completed-items facts connection-id source)]
                       :when  (seq completed)]
                   {:source-operation-id source :revision (get-in facts [:operations source :revision]) :items (mapv (comp :item first) completed)}))))))


(defn- connection-requests
  {:malli/schema [:=> [:cat :map :uuid :map] [:vector IntakeItem]]}
  [system workspace-id {:keys [connection-id sync-state opening-start last-completed-sync-at]}]
  (let [context {:bel/system system :scope {:workspace-id workspace-id}}
        item    (fn [command input] {:workspace-id (str workspace-id) :connection-id connection-id :command command :input (assoc input :connection-id connection-id)})]
    (if-not (and (= "active" sync-state) opening-start last-completed-sync-at)
      []
      (let [stock (get (sync/load-rows context ::opening-stocks [connection-id]) connection-id)]
        (cond
          (nil? stock) [(item ::propose-ozon-opening-stock {})]
          ;; Under the newer rules a return counts where it arrived: wait until the stored ones say where.
          (outdated? stock) (if (sync/places-read? context connection-id) [(item ::propose-ozon-opening-stock {:rules rules})] [])
          :else (mapv #(item ::recalculate-ozon-opening-stock %) (recalculations context connection-id)))))))


(defmethod runtime/coeffect ::openings-to-propose
  [_ {:keys [bel/system]} _]
  (sync/found-by system :opening-stock-intake (fn [workspace-id connection _] (connection-requests system workspace-id connection))))


(defprocessor ^{:malli/schema [:=> [:cat IntakeItem] bel/ProcessorRequest]} opening-stock-intake
  ;; Beside `Marketplace Operation Intake`: wakes on the connection's marks and those of its workspace.
  {:todo ::openings-to-propose}
  [{:keys [workspace-id connection-id command input]}]
  {:type :command :id command :scope {:workspace-id (parse-uuid workspace-id)} :actor (sync/connector-actor connection-id) :input input})
