(ns tover.marketplace.openings.model
  "Board chapter 45 · Propose Ozon opening stock. When a connection's first load completed, Ozon's stock at its start
  (`openings.calculation`) becomes ordinary pending openings, one per item with a line per Ozon cluster, saved by the
  connector; a member accepts them. It happens once per connection: later loads change nothing, and what a member
  deleted stays deleted.

  Stores of one workspace share a cluster's warehouse, where an item has one opening: a later store adds its part to
  the opening an earlier one proposed, as an amendment once that is accepted. Every store's calculation is kept
  apart (`::opening-items`), with the line its part is in."
  (:require
    [bel.core :as bel :refer [defcommand defevent defmodel defprocessor]]
    [bel.runtime :as runtime]
    [com.brunobonacci.mulog :as mu]
    [tover.catalogues.records :as records :refer [Id]]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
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
   :already-proposed  "Opening stock is already proposed."})


(defn- fail!
  {:malli/schema [:=> [:cat :keyword] :nil]}
  [code]
  (records/fail! code (messages code) {}))


;; Events and models


(def OpeningStock
  "Board `Ozon Opening Stock Proposed`: the connection's one calculation. `missing-access` (data the key cannot read)
  and `counted` (the source operations it counted) are JSON lists."
  [:map [:connection-id Ref] [:start At] [:snapshot-run Ref] [:snapshot-at {:optional true} At]
   [:state [:enum "proposed" "nothing to propose" "access missing"]] [:missing-access :string] [:counted :string] [:proposed-at At]])


(def OpeningItem
  "One item's calculation, `<connection>|<item>`, as JSON: `calculation/Calculated`, each line with the `:line-id` its
  part is proposed in (none when it was not proposed). A recalculation is the next revision."
  [:map [:opening-item-id Id] [:opening-item-revision-id Id] [:connection-id Ref] [:revision [:int {:min 1}]] [:calculation :string] [:calculated-at At]])


(defevent ozon-opening-stock-proposed {:schema OpeningStock})
(defevent ozon-opening-item-calculated {:schema OpeningItem})


(defmodel opening-stocks
  {:id     :connection-id :store :catalogue :schema OpeningStock :policy ::records/workspace-member
   :events {::ozon-opening-stock-proposed {:create [:start :snapshot-run :snapshot-at :state :missing-access :counted :proposed-at]}}})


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
     :data {:opening-item-id id :opening-item-revision-id                  (str id "#" revision) :connection-id connection-id :revision revision
            :calculation     (observations/write-json item) :calculated-at (str now)}}))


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
  (let [covered? (fn [record-id] (and (provenance/import-entry-id? record-id)
                                      (some #(.startsWith ^String (provenance/import-source record-id) (str % ":")) (conj (keys stocks) connection-id))))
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
  "The connector saving `entry` with `lines`; `stored` is the pending entry it replaces."
  {:malli/schema [:=> [:cat :string [:maybe :map] :map [:sequential :map]] [:vector :map]]}
  [connection-id stored {:keys [entry-id] :as entry} lines]
  (into [{:type ::entries/shared-inventory-entry-saved
          :data (merge (into {} (remove (comp nil? val)) entry)
                       {:kind "opening" :status "pending" :revision (inc (:revision stored 0)) :saved-by (sync/connector-actor connection-id)})}]
        (entries/line-events entry-id (vec (:lines stored)) (vec lines))))


(defn- raised
  "`lines` with `added` units per line id."
  {:malli/schema [:=> [:cat [:sequential :map] [:map-of :string :int]] [:vector :map]]}
  [lines added]
  (mapv #(update % :quantity (fnil + 0) (get added (:line-id %) 0)) lines))


(defn- addition-events
  "Another store's opening with this store's parts: an unedited pending one, or pending amendment, is raised; an
  accepted one gets an amendment; an edited one stays as the member left it."
  {:malli/schema [:=> [:cat :map :string [:sequential :map]] [:vector :map]]}
  [{:keys [history entries] :as facts} connection-id parts]
  (vec (mapcat
         (fn [[_ [{:keys [to entry record]} :as parts]]]
           (let [added   (reduce #(update %1 (:line-id %2) (fnil + 0) (:quantity %2)) {} parts)
                 amended (:record-revision-id record)
                 entry   (if (= :pending to) entry (some #(when (= amended (:amends %)) %) entries))
                 kept    (dissoc entry :lines :revision :saved-by :blockers)]
             (cond
               (and entry (edited? facts entry)) []
               entry (entry-events connection-id entry kept (raised (:lines entry) added))
               :else (let [{:keys [record-id revision occurred-at]} record
                           lines (for [line (:lines (:facts (entries/latest-revision history amended)))]
                                   (assoc line :line-id (original-line-id facts record-id (:warehouse-id line))))]
                       (entry-events connection-id nil {:entry-id (provenance/opening-correction-id record-id revision) :occurred-at occurred-at :amends amended}
                                     (raised lines added))))))
         (sort-by key (group-by #(or (:entry-id (:entry %)) (:record-id (:record %))) parts)))))


(defn- checked?
  {:malli/schema [:=> [:cat :map :map] :boolean]}
  [{:keys [reasons]} line]
  (boolean (or (seq reasons) (calculation/negative? line))))


(defn- entry-line
  "The entry line of a calculated one: the item by its stock item or Ozon listing, the cluster by its Tover warehouse
  or name, nothing for a warehouse in no cluster, and the known unit cost."
  {:malli/schema [:=> [:cat :map :map :map] :map]}
  [{:keys [costs] :as facts} {:keys [line stock-item-id external-product-id]} {:keys [place] :as calculated}]
  (let [cost (or (get-in costs [stock-item-id :cost]) (get-in costs [external-product-id :cost]))]
    (cond-> (merge line (proposals/warehouse facts place) {:quantity (calculation/opening calculated)})
      cost (assoc :unit-cost cost))))


(defn- placed
  "The item with each line worth proposing given its `:line-id`, and those lines as `target` sends them."
  {:malli/schema [:=> [:cat :map :string :map :map] [:map [:item :map] [:parts [:vector :map]]]]}
  [facts connection-id standing item]
  (reduce (fn [found calculated]
            (let [line (entry-line facts item calculated)
                  part (when (or (pos? (:quantity line)) (checked? item calculated)) (target facts standing line))
                  id   (when part (or (:line-id part) (provenance/opening-line-id connection-id (:item item) (:place calculated))))]
              (cond-> (update-in found [:item :lines] conj (cond-> calculated id (assoc :line-id id)))
                part (update :parts conj (assoc part :line-id id :quantity (:quantity line) :line (assoc line :line-id id))))))
          {:item (assoc item :lines []) :parts []}
          (:lines item)))


(defn- known-costs
  "The cost of every item (`openings/costs`) and unmapped listing."
  {:malli/schema [:=> [:cat :map [:sequential :map]] :map]}
  [{:keys [history seller-costs]} items]
  (openings/costs history (mapcat (juxt :stock-item-id :external-product-id) items) seller-costs))


(defn proposal-events
  "The connection's one opening stock proposal from `::facts`, at `now`."
  {:malli/schema [:=> [:cat :map :string inst?] [:vector :map]]}
  [{:keys [connection run figures] :as facts} connection-id now]
  (let [start   (:opening-start connection)
        missing (filterv (complement (connections/decode-domains (:finished-domains run))) needed-domains)
        result  (fn [state more]
                  {:type ::ozon-opening-stock-proposed
                   :data (merge {:connection-id  connection-id :start start :snapshot-run (:run-id run)                 :state state
                                 :missing-access (observations/write-json missing) :counted "[]" :proposed-at (str now)}
                                (when (:snapshot-at run) {:snapshot-at (:snapshot-at run)}) more)})]
    (if (seq missing)
      [(result "access missing" {})]
      (let [{:keys [items counted]} (calculation/calculate facts {:start start :snapshot-run (:run-id run) :snapshot-at (:snapshot-at run) :figures figures})
            facts                   (assoc facts :costs (known-costs facts items))
            standing                (index facts connection-id)
            placed                  (mapv #(placed facts connection-id standing %) items)
            own (for [{:keys [item parts]} placed :let [lines (filter (comp #{:own} :to) parts)] :when (seq lines)]
                  (entry-events connection-id nil {:entry-id    (provenance/opening-entry-id connection-id (:item item))
                                                   :occurred-at (Instant/parse start)}
                                (map :line lines)))]
        (-> [(result (if (some (comp seq :parts) placed) "proposed" "nothing to propose") {:counted (observations/write-json counted)})]
            (into (map #(item-event connection-id (:item %) 1 now)) placed)
            (into cat own)
            (into (addition-events facts connection-id (remove (comp #{:own} :to) (mapcat :parts placed)))))))))


(defcommand propose-ozon-opening-stock
  ;; Board `Propose Ozon Opening Stock`: once per connection, by its connector, from the facts of this commit.
  {:input  [:map [:connection-id Ref]]
   :policy ::sync/connector-principal
   :cofx   [[:facts ::facts (fn [_ input] input)]]
   :emits  #{::ozon-opening-stock-proposed ::ozon-opening-item-calculated ::entries/shared-inventory-entry-saved ::entries/inventory-entry-line-saved
             ::entries/inventory-entry-line-removed ::entries/inventory-entry-line-barcode-removed ::entries/inventory-entry-line-barcode-added}}
  [{:keys [scope actor now facts]} {:keys [connection-id]}]
  (let [{:keys [connection stocks run]} facts]
    (when (not= actor (sync/connector-actor connection-id)) (fail! :not-permitted))
    (when (contains? stocks connection-id) (fail! :already-proposed))
    (when (not= "active" (:sync-state connection)) (fail! :connection-paused))
    (when-not (and run (:opening-start connection)) (fail! :not-ready))
    {:events (proposal-events facts connection-id now)
     :fx     (into (records/publish scope) (provenance/dirty-fx [connection-id]))}))


;; Intake


(def IntakeItem
  [:map [:workspace-id :string] [:connection-id :string] [:command :qualified-keyword] [:input :map]])


(defn- connection-requests
  {:malli/schema [:=> [:cat :map :uuid :map] [:vector IntakeItem]]}
  [system workspace-id {:keys [connection-id sync-state opening-start last-completed-sync-at]}]
  (let [context {:bel/system system :scope {:workspace-id workspace-id}}
        item    (fn [command input] {:workspace-id (str workspace-id) :connection-id connection-id :command command :input (assoc input :connection-id connection-id)})]
    (cond
      (not (and (= "active" sync-state) opening-start last-completed-sync-at)) []
      (empty? (sync/load-rows context ::opening-stocks [connection-id])) [(item ::propose-ozon-opening-stock {})]
      :else [])))


(defmethod runtime/coeffect ::openings-to-propose
  [_ {:keys [bel/system]} _]
  (if-let [marketplace (get-in system [:resources :marketplace])]
    (let [owned (for [workspace-id (sync/workspace-ids system) connection (sync/workspace-connections system workspace-id)] [workspace-id connection])
          now   (if-let [clock (:clock marketplace)] (Instant/ofEpochMilli (clock)) (Instant/now))
          dirty (sync/take-dirty! marketplace :opening-stock-intake (into #{} (map (comp :connection-id second)) owned) now)]
      (vec (for [[workspace-id {:keys [connection-id] :as connection}] owned
                 :when (contains? dirty connection-id)
                 item (try (connection-requests system workspace-id connection)
                           (catch InterruptedException error (throw error))
                           (catch Exception error
                             ;; The minute sweep tries the connection again.
                             (mu/log ::intake-skipped :connection-id connection-id :error-type (or (:type (ex-data error)) (.getName (class error))))
                             []))]
             item)))
    []))


(defprocessor ^{:malli/schema [:=> [:cat IntakeItem] bel/ProcessorRequest]} opening-stock-intake
  ;; Beside `Marketplace Operation Intake`: wakes on the connection's marks and the minute sweep.
  {:todo ::openings-to-propose}
  [{:keys [workspace-id connection-id command input]}]
  {:type :command :id command :scope {:workspace-id (parse-uuid workspace-id)} :actor (sync/connector-actor connection-id) :input input})
