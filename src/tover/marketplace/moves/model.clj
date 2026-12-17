(ns tover.marketplace.moves.model
  "Board chapter 45 slices b and c · Stock differences and the detected moves they propose. Ozon reports no moves
  between its own warehouses, so they are found by comparing a finished `stock-by-warehouse` snapshot with Tover: plain arithmetic, no inference.

  Per stock item with a confirmed product mapping and Ozon cluster with a confirmed warehouse mapping (board 45 ·
  Compare stock per Ozon cluster), difference = Ozon's `present` summed over the cluster's warehouses − Tover's
  balance at the snapshot's observation time. Seller warehouses and single Ozon warehouses are not compared. An
  item is compared only when every Ozon warehouse holding it lies in a linked cluster. When stores of several
  connections share a cluster's Tover warehouse (board 45 · Share a cluster warehouse between stores), their Ozon
  quantities are summed: each other store's newest snapshot by then plus its own operations accepted since. The item
  waits for the operations of them all, and one store proposes its moves. An item
  with an undecided operation of the connection is `waiting for operations`; `set aside` and `no effect` count as
  decided. So does an accepted operation whose source changed
  until its correction is decided: pending or still to be proposed, it waits; one that can never be proposed does
  not. The last agreeing snapshot is the latest earlier finished one without any difference for the item. A move
  needs one, and differences summing to exactly 0. When Ozon holds more than Tover in all, units that came back to
  Ozon are on sale again: they move from the returns warehouse, as many as it holds, dated at the first snapshot that
  showed the surplus; no agreeing snapshot is needed. Anything else proposes nothing. There is no differences view: a
  detected move is an ordinary pending `move:` Transfer on the Operations page.

  Accepted history is replayed once per read, over the records of the connection's mapped items only, and gives
  the balances at every retained snapshot (`balances-at`)."
  (:require
    [bel.core :as bel :refer [defcommand defevent defmodel defprocessor defreadmodel]]
    [bel.runtime :as runtime]
    [clojure.string :as str]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.valuation :as valuation]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.moves.cluster-stock :as cluster-stock]
    [tover.marketplace.operations.corrections :as corrections]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.operations.steps :as steps]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.marketplace.warehouses.model :as warehouses])
  (:import
    [java.time Instant OffsetDateTime]
    [java.time.temporal ChronoUnit]))


(def Ref connections/Ref)
(def At connections/At)


(def State
  [:enum "equal" "moved" "unexplained" "waiting for operations"])


(def Difference
  [:map [:stock-item-id Ref] [:warehouse-id Ref] [:ozon :int] [:tover :int] [:difference :int]])


(def Move
  [:map [:from Ref] [:to Ref] [:quantity [:int {:min 1}]]])


(def Snapshot
  [:map [:run-id Ref] [:observed-at At]])


(def Step
  "One quantity change of a store's accepted operation."
  [:map [:stock-item-id Ref] [:warehouse-id Ref] [:quantity-change :int] [:occurred-at inst?]])


(def Store
  "What the comparison reads of another store: as in `Facts`, `active` whether its connection is, and `steps` the
  changes its own accepted operations made."
  [:map
   [:connection-id Ref]
   [:active :boolean]
   [:passes [:sequential :map]]
   [:cluster-index :map]
   [:mappings [:map-of :string :map]]
   [:warehouse-mappings [:map-of :string :map]]
   [:undecided [:set :string]]
   [:steps [:sequential Step]]])


(def Facts
  "What the comparison reads of one connection. `passes` are the finished stock-by-warehouse passes, newest first
  (`sync/finished-passes`); `cluster-figures` the rule's sums of their FBO figures per cluster warehouse
  (`cluster-stock/rows`); `mappings` and `warehouse-mappings`
  the connection's product and warehouse mappings; `history` the accepted records and lines; `undecided` the stock
  items with an undecided operation; `balances`, optional, Tover's
  balances by run id ({run-id {[item warehouse] quantity}}), else read from `history` at each snapshot;
  `cluster-index`, optional, the cluster figures by [run-id listing] (`indexed`). `others` are the stores that share
  a cluster's Tover warehouse with this one (`Store`), in any state: a paused store's stock is still there."
  [:map
   [:connection-id Ref]
   [:passes [:sequential :map]]
   [:cluster-figures [:sequential cluster-stock/Row]]
   [:mappings [:map-of :string :map]]
   [:warehouse-mappings [:map-of :string :map]]
   [:history {:optional true} [:maybe [:map [:records [:sequential :map]] [:lines [:sequential :map]]]]]
   [:undecided {:optional true} [:set :string]]
   [:balances {:optional true} [:map-of :string :map]]
   [:cluster-index {:optional true} :map]
   [:others {:optional true} [:sequential Store]]])


;; Instants


(defn- instant
  "Instant or ISO text as a whole-second instant; nil when blank or unreadable."
  {:malli/schema [:=> [:cat :any] [:maybe inst?]]}
  [value]
  (cond (inst? value) (.truncatedTo ^Instant value ChronoUnit/SECONDS)
        (and (string? value) (not (str/blank? value)))
        (try (.truncatedTo (.toInstant (OffsetDateTime/parse (str/trim value))) ChronoUnit/SECONDS)
             (catch Exception _ nil))))


;; Tover's balance at an instant


(defn balances-at
  "Tover's balances {[item warehouse] quantity} at each of `instants` (records at the instant count): one replay of
  the effective accepted history in business order, read at each instant. Keys are whole-second instants."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :any]] [:map-of inst? [:map-of [:tuple :string :string] :int]]]}
  [{:keys [records lines] :or {records [] lines []}} instants]
  (let [occurred (into {} (map (juxt :record-revision-id (comp instant :occurred-at))) records)
        steps    (:steps (valuation/replay records lines))]
    (loop [wanted (sort (distinct (keep instant instants))) steps steps balances {} found {}]
      (cond
        (empty? wanted) found
        (and (seq steps) (not (.isAfter ^Instant (occurred (:record-revision-id (first steps))) ^Instant (first wanted))))
        (let [{:keys [stock-item-id warehouse-id balance-after]} (first steps)]
          (recur wanted (rest steps) (assoc balances [stock-item-id warehouse-id] balance-after) found))
        :else (recur (rest wanted) steps balances (assoc found (first wanted) balances))))))


(defn balance-at
  "Tover's balances {[item warehouse] quantity} at `at`, replaying the accepted history up to it."
  {:malli/schema [:=> [:cat [:maybe :map] :any] [:map-of [:tuple :string :string] :int]]}
  [history at]
  (get (balances-at history [at]) (instant at) {}))


(defn narrowed
  "The accepted history of `items` only: every revision of each record with a line on one of them, and the lines of
  those revisions. Their balances replay exactly as in the whole history."
  {:malli/schema [:=> [:cat [:maybe :map] [:set :string]] :map]}
  [{:keys [records lines] :or {records [] lines []}} items]
  (let [record-of (into {} (map (juxt :record-revision-id :record-id)) records)
        touched   (into #{} (keep #(when (items (:stock-item-id %)) (record-of (:record-revision-id %)))) lines)
        kept      (filterv (comp touched :record-id) records)
        revisions (set (map :record-revision-id kept))]
    {:records kept :lines (filterv (comp revisions :record-revision-id) lines)}))


;; Comparison


(defn- confirmed
  {:malli/schema [:=> [:cat [:maybe :map] :string] :map]}
  [mappings connection-id]
  (into {} (filter (fn [[_ m]] (and (= "confirmed" (:state m)) (= connection-id (:connection-id m))))) mappings))


(defn- items
  "The stock items the connection's confirmed product mappings reach, sorted."
  {:malli/schema [:=> [:cat :map] [:vector :string]]}
  [{:keys [mappings connection-id]}]
  (vec (sort (distinct (keep :stock-item-id (vals (confirmed mappings connection-id)))))))


(defn- pass-of
  {:malli/schema [:=> [:cat :map :any] [:maybe :map]]}
  [{:keys [passes]} run]
  (let [run-id (if (map? run) (:run-id run) run)]
    (some #(when (= run-id (:run-id %)) %) passes)))


(defn- tover-at
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [balances history]} {:keys [run-id observed-at]}]
  (or (get balances run-id) (balance-at history observed-at)))


(declare indexed read-list)


(defn- homes
  "The Tover warehouses the store's linked clusters are."
  {:malli/schema [:=> [:cat :map] [:set :string]]}
  [{:keys [connection-id warehouse-mappings]}]
  (into #{} (keep (fn [[_ m]] (when (= "ozon-cluster" (:warehouse-type m)) (:warehouse-id m)))) (confirmed warehouse-mappings connection-id)))


(defn- stated
  "Ozon's quantities of the item in one pass of a store, {warehouse quantity}, stock in no linked cluster under nil;
  nil when the pass does not speak for the item."
  {:malli/schema [:=> [:cat :map :map :string] [:maybe [:map-of [:maybe :string] :int]]]}
  [{:keys [connection-id mappings cluster-index]} {:keys [run-id asked]} item]
  (when-let [listings (seq (filter asked (keep (fn [[id m]] (when (= item (:stock-item-id m)) id)) (confirmed mappings connection-id))))]
    (reduce (fn [sums {:keys [warehouse-id present]}] (update sums warehouse-id (fnil + 0) present))
            {}
            (mapcat #(get cluster-index [run-id %]) listings))))


(defn store-stock-at
  "Another store's Ozon stock of `item` at the instant `at`, {warehouse quantity}: its newest snapshot by then, and its
  own operations accepted since that snapshot. Nil when it has no snapshot that old or that one does not speak for
  the item."
  {:malli/schema [:=> [:cat Store :string :any] [:maybe [:map-of [:maybe :string] :int]]]}
  [{:keys [passes steps] :as store} item at]
  (let [at     ^Instant (instant at)
        pass   (some #(when-not (.isAfter ^Instant (instant (:observed-at %)) at) %) passes)
        since  (some-> pass :observed-at instant)
        places (homes store)]
    (when-let [quantities (when pass (stated store pass item))]
      (reduce (fn [sums {:keys [warehouse-id quantity-change]}] (update sums warehouse-id (fnil + 0) quantity-change))
              quantities
              (filter (fn [{:keys [stock-item-id warehouse-id occurred-at]}]
                        (and (= item stock-item-id) (places warehouse-id)
                             (.isAfter ^Instant occurred-at since) (not (.isAfter ^Instant occurred-at at))))
                      steps)))))


(defn- sellers
  "The other stores that sell the item."
  {:malli/schema [:=> [:cat Facts :string] [:sequential Store]]}
  [{:keys [others]} item]
  (filter (fn [{:keys [mappings connection-id]}] (some #(= item (:stock-item-id %)) (vals (confirmed mappings connection-id)))) others))


(defn- item-rows
  "The item's differences in one finished pass, by cluster warehouse; nil when the item is not compared there. Ozon's
  quantity is the rule's sum over the cluster's warehouses (`cluster-stock`) and over the stores that sell the item;
  stock of any of them in an Ozon warehouse no linked cluster holds, or a store whose stock then is not known, keeps
  the item from being compared."
  {:malli/schema [:=> [:cat :map :map :string] [:maybe [:vector Difference]]]}
  [facts pass item]
  (let [facts  (cond-> facts (not (:cluster-index facts)) indexed)
        others (sellers facts item)
        stocks (into [(stated facts pass item)] (map #(store-stock-at % item (:observed-at pass))) others)]
    (when (and (every? some? stocks) (not-any? #(pos? (get % nil 0)) stocks))
      (let [ozon     (apply merge-with + stocks)
            tover    (tover-at facts pass)
            compared (filterv #(or (not (zero? (get tover [item %] 0))) (pos? (get ozon % 0)))
                              (sort (into (homes facts) (mapcat homes) others)))]
        (when (seq compared)
          (mapv (fn [warehouse]
                  (let [balance (get tover [item warehouse] 0)]
                    {:stock-item-id item :warehouse-id warehouse :ozon (get ozon warehouse 0) :tover balance
                     :difference    (- (get ozon warehouse 0) balance)}))
                compared))))))


(defn differences
  "Board `Stock Differences`, the rows of one finished pass (`run`, its id or the pass): per compared item and FBO
  warehouse, Ozon's quantity, Tover's balance at the observation time and their difference."
  {:malli/schema [:=> [:cat Facts :any] [:vector Difference]]}
  [facts run]
  (if-let [pass (pass-of facts run)]
    (into [] (mapcat #(item-rows facts pass %)) (items facts))
    []))


(defn- agrees?
  {:malli/schema [:=> [:cat [:maybe [:sequential Difference]]] :boolean]}
  [rows]
  (boolean (and (seq rows) (every? (comp zero? :difference) rows))))


(defn last-agreeing
  "The latest finished snapshot before the newest one in which the item is compared without any difference; nil
  when none agreed yet."
  {:malli/schema [:=> [:cat Facts :string] [:maybe Snapshot]]}
  [{:keys [passes] :as facts} item]
  (some #(when (agrees? (item-rows facts % item)) (select-keys % [:run-id :observed-at])) (rest passes)))


(defn pairs
  "Moves pairing the largest shortage with the largest surplus until none is left. `differences` are rows or
  {warehouse difference}; a shortage (Ozon below Tover) is where stock moved from."
  {:malli/schema [:=> [:cat [:or [:map-of :string :int] [:sequential :map]]] [:vector Move]]}
  [differences]
  (let [by-place (if (map? differences) differences (into {} (map (juxt :warehouse-id :difference)) differences))
        ordered  (fn [pred] (vec (sort-by (juxt (comp - abs val) key) (filter (comp pred val) by-place))))]
    (loop [from (ordered neg?) to (ordered pos?) moves []]
      (if (or (empty? from) (empty? to))
        moves
        (let [[f short] (first from)            [t surplus] (first to)
              n         (min (- short) surplus)
              left-from (+ short n)             left-to     (- surplus n)]
          (recur (if (zero? left-from) (subvec from 1) (assoc from 0 [f left-from]))
                 (if (zero? left-to) (subvec to 1) (assoc to 0 [t left-to]))
                 (conj moves {:from f :to t :quantity n})))))))


(defn- returned-moves
  "Moves from the returns warehouse that cover a surplus of `rows`, the item's differences in `pass`: at most the units
  that warehouse held then, and at the snapshot `since` the moves are dated at (more could not be accepted); the
  largest surplus first."
  {:malli/schema [:function [:=> [:cat Facts :map :string [:maybe [:sequential Difference]]] [:vector Move]]
                  [:=> [:cat Facts :map :string [:maybe [:sequential Difference]] Snapshot] [:vector Move]]]}
  ([facts pass item rows] (returned-moves facts pass item rows pass))
  ([facts pass item rows since]
   (let [surplus (reduce + 0 (map :difference rows))
         returns (when (pos? surplus)
                   (some (fn [{:keys [connection-id warehouse-mappings]}]
                           (some (fn [[_ m]] (when (= "ozon-returns" (:warehouse-type m)) (:warehouse-id m))) (confirmed warehouse-mappings connection-id)))
                         (cons facts (sellers facts item))))
         held    (if returns (apply min (map #(get (tover-at facts %) [item returns] 0) [pass since])) 0)]
     (if (pos? held)
       (pairs (into {returns (- (min surplus held))} (comp (filter (comp pos? :difference)) (map (juxt :warehouse-id :difference))) rows))
       []))))


(defn- first-surplus
  "The snapshot that first showed the surplus, given the item's `::detected-moves` `rows` by id and the `shown` passes,
  newest first, that show it without a break. A pending Transfer keeps its own; so does a decided one when the surplus
  is as old as the retained passes."
  {:malli/schema [:=> [:cat :map [:map-of :string :map] [:sequential :map]] Snapshot]}
  [{:keys [passes pending]} rows shown]
  (let [open     (into #{} (map :entry-id) pending)
        recorded (->> (vals rows)
                      (filter #(and (:surplus-run %) (seq (read-list (:entries %)))))
                      (sort-by (comp str :surplus-at))
                      reverse)
        row      (or (some #(when (some open (read-list (:entries %))) %) recorded)
                     (when (= (count shown) (count passes)) (first recorded)))]
    (if row
      {:run-id (:surplus-run row) :observed-at (:surplus-at row)}
      (select-keys (last shown) [:run-id :observed-at]))))


(defn- undecided?
  "Whether an operation of any store that sells the item is undecided, or a move of its returns to a cluster, proposed
  with the opening stock, is pending: that one may explain the difference."
  {:malli/schema [:=> [:cat Facts :string] :boolean]}
  [facts item]
  (boolean (or (some #(contains? (:undecided %) item) (cons facts (sellers facts item)))
               (some (fn [{:keys [entry-id lines]}] (and (provenance/return-cover-id? entry-id) (some #(= item (:stock-item-id %)) lines))) (:pending facts)))))


(defn- state
  {:malli/schema [:=> [:cat Facts :string [:sequential Difference] [:maybe Snapshot]] State]}
  [facts item rows agreeing]
  (cond
    (undecided? facts item) "waiting for operations"
    (agrees? rows) "equal"
    (and agreeing (zero? (reduce + 0 (map :difference rows)))) "moved"
    (seq (returned-moves facts (first (:passes facts)) item rows)) "moved"
    :else "unexplained"))


(defn item-state
  "The item's state in the newest pass: nil when it is not compared there."
  {:malli/schema [:=> [:cat Facts :string] [:maybe State]]}
  [{:keys [passes] :as facts} item]
  (when-let [rows (some-> (first passes) (#(item-rows facts % item)))]
    (state facts item rows (last-agreeing facts item))))


(defn indexed
  "The facts with the rule's rows indexed by run and listing, so each comparison reads only its own."
  {:malli/schema [:=> [:cat Facts] Facts]}
  [facts]
  (assoc facts :cluster-index (group-by (juxt :run-id :external-product-id) (:cluster-figures facts))))


;; Facts


(defn undecided
  "Stock items with an operation of the connection that is not accepted and not decided (`set aside`, `no effect`)
  and has a line on the item."
  {:malli/schema [:=> [:cat steps/Facts] [:set :string]]}
  [facts]
  (set (for [[id operation] (:operations facts)
             :when          (and (not (contains? (:acceptances facts) id)) (nil? (steps/finished facts operation)))
             item           (distinct (keep :stock-item-id (proposals/resolve-lines facts operation)))]
         item)))


(defn- correcting?
  "Whether an accepted operation's source change is still undecided (plan 5 task 1): its correction is pending, or
  intake would propose or withdraw one now. A refusal (such as a record already cancelled) or a change that cannot
  be proposed (a changed kind, a missing accepted revision) never makes the item wait: nothing would decide it."
  {:malli/schema [:=> [:cat :map inst?] :boolean]}
  [facts now]
  (let [{:keys [refusal events]} (corrections/assess facts now)]
    (boolean (and (nil? refusal) (or (corrections/target facts) (seq events))))))


(defn changed
  "Stock items on the lines of the connection's accepted operations whose source changed since and whose correction
  is not decided: the source states a revision other than the one the record reflects, or a correction is
  proposed. Only those operations are evaluated, each by id."
  {:malli/schema [:=> [:cat :map steps/Facts :string] [:set :string]]}
  [context {:keys [acceptances operations]} connection-id]
  (let [rows       (into {} (map (juxt :record-id identity)) (records/all-records context ::provenance/source-corrections :record-id))
        candidates (for [[id acceptance] (sort-by key acceptances)
                         :let            [operation (get operations id)
                                          row (get rows (:record-id acceptance))
                                          reflected (max (provenance/reflected-revision acceptance) (or (:accepted-revision row) 0))]
                         :when           (and operation (or (:kind row) (not= (:revision operation) reflected)))]
                     operation)]
    (if (empty? candidates)
      #{}
      (let [shared (corrections/connection-facts context connection-id)
            now    (runtime/coeffect ::acceptance/now context {})]
        (set (for [operation candidates
                   :let      [facts (corrections/operation-facts context shared operation)]
                   :when     (correcting? facts now)
                   line      (concat (get-in facts [:new-proposal :entry :lines]) (get-in facts [:accepted-proposal :entry :lines])
                                     (get-in facts [:latest :lines]))
                   :let      [item (:stock-item-id line)]
                   :when     item]
               item))))))


(defn- store-facts
  "`Facts` of one connection without balances, others and steps, and `acceptances`, its accepted operations."
  {:malli/schema [:=> [:cat :map :string] :map]}
  [context connection-id]
  (let [operation-facts (operations/load-facts context connection-id)
        passes          (vec (take sync/retained-passes (sync/finished-passes context connection-id "stock-by-warehouse")))]
    (indexed {:connection-id      connection-id
              :connection         (:connection operation-facts)
              :pending            (:entries operation-facts)
              :history            (:history operation-facts)
              :acceptances        (:acceptances operation-facts)
              :passes             passes
              :cluster-figures    (cluster-stock/rows context connection-id (mapv :run-id passes))
              :mappings           (:mappings operation-facts)
              :warehouse-mappings (:warehouse-mappings operation-facts)
              :undecided          (into (undecided operation-facts)
                                        (changed context operation-facts connection-id))})))


(defn sharing-stores
  "The other connections whose linked clusters share a Tover warehouse with `connection-id`'s, directly or through
  another store, sorted; `mappings` are every connection's warehouse mappings."
  {:malli/schema [:=> [:cat [:sequential :map] :string] [:vector :string]]}
  [mappings connection-id]
  (let [places (update-vals (group-by :connection-id mappings)
                            (fn [rows] (homes {:connection-id      (:connection-id (first rows))
                                               :warehouse-mappings (into {} (map (juxt :external-warehouse-id identity)) rows)})))]
    (loop [found #{connection-id}]
      (let [held (into #{} (mapcat places) found)
            more (into found (keep (fn [[id own]] (when (some held own) id))) places)]
        (if (= more found) (vec (sort (disj found connection-id))) (recur more))))))


(defn load-facts
  "`Facts` of one connection: plan 4's operation facts once (mappings, operations and history), the
  retained passes and figures, and Tover's balances at every pass from one replay of the mapped items' history; and
  the stores that share a cluster's warehouse with it."
  {:malli/schema [:=> [:cat :map :string] Facts]}
  [context connection-id]
  (let [{:keys [passes] :as facts} (store-facts context connection-id)
        history                    (narrowed (:history facts) (set (items facts)))
        at (balances-at history (map :observed-at passes))
        ;; ponytail: every sharing store's facts are read again for each of them; share them per round if workspaces
        ;; with many stores in one cluster appear.
        others (mapv #(store-facts context %)
                     (sharing-stores (vec (vals (runtime/coeffect ::warehouses/mappings context {}))) connection-id))
        occurred                   (into {} (map (juxt :record-revision-id (juxt :record-id (comp instant :occurred-at)))) (:records history))
        changes                    (when (seq others)
                                     (group-by :record-id (for [{:keys [record-revision-id] :as step} (:steps (valuation/replay (:records history) (:lines history)))
                                                                :when (:quantity-change step)
                                                                :let [[record-id at] (occurred record-revision-id)]]
                                                            (assoc (select-keys step [:stock-item-id :warehouse-id :quantity-change]) :record-id record-id :occurred-at at))))]
    (assoc (dissoc facts :acceptances)
           :history history
           :balances (into {} (map (fn [{:keys [run-id observed-at]}] [run-id (get at (instant observed-at) {})])) passes)
           :others (mapv (fn [{:keys [connection acceptances] :as store}]
                           (assoc (select-keys store [:connection-id :passes :cluster-index :mappings :warehouse-mappings :undecided])
                                  :active (= "active" (:sync-state connection))
                                  :steps (into [] (mapcat #(get changes %))
                                               (distinct (for [acceptance (vals acceptances)
                                                               :when      (= (:connection-id store) (:connection-id acceptance))]
                                                           (:record-id acceptance))))))
                         others))))


(defmethod runtime/coeffect ::facts
  [_ context {:keys [connection-id]}]
  (load-facts context connection-id))


;; Board 45 slice c · Propose the detected move
;;
;; `Move Detection` evaluates each compared item of a marked, active connection and acts as the connector. A move
;; becomes one pending Transfer per from-to pair, dated one second after the last agreeing snapshot, keyed by the
;; connection, the item and that snapshot (`::detected-moves`). A move from the returns warehouse is dated at the
;; snapshot that first showed the surplus, which is its key too. The same moves emit nothing; different moves replace
;; the unedited Transfers and withdraw the pairs no longer moved; a Transfer a member edited is kept, an accepted one
;; is history. A discard is remembered by the row: its moves are unchanged, so nothing is proposed again until they
;; change. While the item waits for operations (an undecided import or source correction may explain the same
;; difference), its unedited pending Transfers are withdrawn under every key, so the two can never both be accepted;
;; once it settles, the move is proposed again. Nothing here is ever accepted automatically.


(def DetectedMove
  "Board `Detected Move Proposed`, one row per key `<connection>|<item>|<last agreeing run>`, or `<surplus run>` for moves
  from the returns warehouse (`surplus-at` is when that snapshot was observed): the snapshot it was
  last evaluated against, the moves (JSON list of {from to quantity}) and the pending Transfers' entry ids (JSON
  list, empty when withdrawn). `discarded` (JSON list of moves) is every move a member discarded under this key: none
  of them is proposed again for it."
  [:map
   [:detected-move-id records/Id]
   [:connection-id Ref]
   [:stock-item-id records/Id]
   [:last-agreeing-run {:optional true} Ref]
   [:surplus-run {:optional true} Ref]
   [:surplus-at {:optional true} At]
   [:current-run Ref]
   [:moves :string]
   [:entries :string]
   [:discarded {:optional true} :string]
   [:proposed-at At]])


(defevent detected-move-proposed {:schema DetectedMove})


(defmodel detected-moves
  {:id     :detected-move-id :store :catalogue :schema DetectedMove :policy ::records/workspace-member
   :events {::detected-move-proposed {:set [:connection-id :stock-item-id :last-agreeing-run :surplus-run :surplus-at :current-run :moves :entries :discarded
                                            :proposed-at]}}})


(defn move-key
  {:malli/schema [:=> [:cat :string :string :string] :string]}
  [connection-id stock-item-id last-agreeing-run]
  (str connection-id "|" stock-item-id "|" last-agreeing-run))


(defn move-entry-id
  "The pending Transfer of one pair: `move:<key>|<from>|<to>`."
  {:malli/schema [:=> [:cat :string :string :string] :string]}
  [key from to]
  (str "move:" key "|" from "|" to))


(def Evaluation
  "`waiting` when the item waits for operations: no moves, its unedited pending Transfers withdrawn, and
  `last-agreeing` absent when none agreed. `surplus` instead, when the moves come from the returns warehouse."
  [:map [:stock-item-id :string] [:current-run :string] [:last-agreeing {:optional true} Snapshot] [:surplus {:optional true} Snapshot] [:moves [:vector Move]]
   [:waiting {:optional true} :boolean]])


(defn- proposed-elsewhere?
  "Whether another store proposes the item's moves: the least active connection id among the stores that sell it does,
  and while a Transfer another store proposed is still pending, nobody else."
  {:malli/schema [:=> [:cat :map :string] :boolean]}
  [{:keys [connection-id pending] :as facts} item]
  (let [others (sellers facts item)
        ids    (into #{} (map :connection-id) others)]
    (boolean (or (some #(and (:active %) (neg? (compare (:connection-id %) connection-id))) others)
                 (some (fn [{:keys [entry-id lines]}]
                         (and (provenance/move-entry-id? entry-id) (ids (provenance/move-connection entry-id))
                              (some #(= item (:stock-item-id %)) lines)))
                       pending)))))


(defn evaluate
  "What the newest snapshot says of `item`: the moves from its last agreeing snapshot (empty unless `moved`); while
  it waits for operations or another store proposes them, no moves and `waiting`; `{:refusal :stale}` when it is not
  compared, or has neither an agreeing snapshot nor a Transfer from the returns warehouse to look after. `stored-rows`
  are the item's `::detected-moves` rows by id."
  {:malli/schema [:=> [:cat Facts :string [:map-of :string :map]] [:or Evaluation [:map [:refusal :keyword]]]]}
  [{:keys [passes] :as facts} item stored-rows]
  (let [pass     (first passes)
        rows     (when pass (item-rows facts pass item))
        agreeing (when rows (last-agreeing facts item))
        surplus  (when (seq (returned-moves facts pass item rows))
                   (first-surplus facts stored-rows (into [] (take-while #(seq (returned-moves facts % item (item-rows facts % item)))) passes)))]
    (cond
      (and pass (or (undecided? facts item) (proposed-elsewhere? facts item)))
      (cond-> {:stock-item-id item :current-run (:run-id pass) :moves [] :waiting true} agreeing (assoc :last-agreeing agreeing))
      surplus {:stock-item-id item :current-run (:run-id pass) :surplus surplus :moves (returned-moves facts pass item rows surplus)}
      agreeing {:stock-item-id item :current-run (:run-id pass) :last-agreeing agreeing
                :moves         (if (= "moved" (state facts item rows agreeing)) (pairs rows) [])}
      (and rows (some :surplus-run (vals stored-rows))) {:stock-item-id item :current-run (:run-id pass) :moves []}
      :else {:refusal :stale})))


(defn- read-list
  {:malli/schema [:=> [:cat [:maybe :string]] [:vector :any]]}
  [text]
  (vec (or (observations/read-json text) [])))


(defn- connector?
  {:malli/schema [:=> [:cat [:maybe :map] :uuid] :boolean]}
  [stored actor]
  (= (str (get-in stored [:entry :saved-by])) (str actor)))


(defn- pending?
  {:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  [stored]
  (= "pending" (get-in stored [:entry :status])))


(defn- comparable
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :map]] :any]}
  [entry lines]
  [(:kind entry) (instant (:occurred-at entry)) (:from-warehouse-id entry) (:to-warehouse-id entry) (boolean (:amends entry))
   (boolean (:cancel entry)) (mapv (juxt :line-id :stock-item-id :quantity :warehouse-id) lines)])


(defn- withdrawal
  "Discarding an unedited pending Transfer, with its lines and any stock item changes."
  {:malli/schema [:=> [:cat :map] [:vector :map]]}
  [{:keys [entry lines changes]}]
  (let [entry-id (:entry-id entry)]
    (-> [{:type ::entries/inventory-draft-discarded :data {:entry-id entry-id :status "discarded" :revision (inc (:revision entry))}}]
        (into (entries/line-events entry-id (or lines []) []))
        (into (entries/change-events entry-id (or changes []) [])))))


(defn- transfer
  "The pending Transfer of one move, at `occurred-at`: one line."
  {:malli/schema [:=> [:cat :string :string inst? Move [:maybe :map] :uuid] [:tuple :map [:vector :map]]]}
  [entry-id item occurred-at {:keys [from to quantity]} stored actor]
  [{:entry-id          entry-id    :kind            "transfer" :status "pending" :revision (inc (or (get-in stored [:entry :revision]) 0)) :saved-by actor
    :occurred-at       occurred-at
    :from-warehouse-id from        :to-warehouse-id to}
   [{:line-id "1" :stock-item-id item :quantity quantity}]])


(defn- remembered
  "The moves a member discarded under a row's key: those it recorded, and its listed Transfers now discarded (the
  connector's own withdrawals unlist theirs)."
  {:malli/schema [:=> [:cat [:maybe :map] [:map-of :string :map]] [:set Move]]}
  [row stored]
  (let [key (:detected-move-id row)]
    (into (set (read-list (:discarded row)))
          (filter #(= "discarded" (get-in stored [(move-entry-id key (:from %) (:to %)) :entry :status]))
                  (let [listed (set (read-list (:entries row)))]
                    (filter #(listed (move-entry-id key (:from %) (:to %))) (read-list (:moves row))))))))


(defn proposal-events
  "Board `Propose Detected Move`: what one item's `evaluation` changes, given the item's `::detected-moves` rows by
  id and the `stored` entries ({entry-id {:entry :lines :changes}}) they and the moves name. Rows of the item under
  another key are superseded: their unedited pending Transfers are withdrawn. A move a member discarded under the
  key is never proposed again for it. While the item is `waiting`, every row's unedited pending Transfers are
  withdrawn and the row keeps no moves, so the move is proposed again once the item settles. Empty when nothing
  changes."
  {:malli/schema [:=> [:cat :string Evaluation [:map-of :string :map] [:map-of :string :map] :any] [:vector :map]]}
  [connection-id {:keys [stock-item-id current-run last-agreeing surplus moves waiting]} rows stored now]
  (let [actor      (sync/connector-actor connection-id)
        id-now     (move-key connection-id stock-item-id (or (:run-id (or surplus last-agreeing)) ""))
        found-by   (if surplus
                     {:surplus-run (:run-id surplus) :surplus-at (str (:observed-at surplus))}
                     {:last-agreeing-run (:run-id last-agreeing)})
        occurred   (when-let [at (instant (:observed-at (or surplus last-agreeing)))]
                     (cond-> ^Instant at (not surplus) (.plusSeconds 1)))
        withdrawn? #(and (pending? %) (connector? % actor))
        proposed   (fn [row-key found-by moves ids discarded]
                     {:type ::detected-move-proposed
                      :data (merge {:detected-move-id row-key :connection-id connection-id                   :stock-item-id stock-item-id
                                    :current-run      current-run :moves     (observations/write-json moves)
                                    :entries          (observations/write-json ids)
                                    :discarded        (observations/write-json (vec (sort-by (juxt :from :to :quantity) discarded)))
                                    :proposed-at      (str now)}
                                   found-by)})
        superseded (vec (for [[row-key row] (sort-by first rows)
                              :when         (or waiting (not= id-now row-key))
                              :let          [gone (filter withdrawn? (keep stored (read-list (:entries row))))]
                              :when         (seq gone)
                              event         (conj (into [] (mapcat withdrawal) gone) (proposed row-key (into {} (filter val) (select-keys row [:last-agreeing-run :surplus-run :surplus-at])) [] [] (remembered row stored)))]
                          event))
        row        (get rows id-now)
        discarded  (remembered row stored)
        current    (if (or waiting (and row (= moves (read-list (:moves row)))))
                     []
                     (let [desired (for [{:keys [from to] :as move} moves
                                         :let [id (move-entry-id id-now from to) s (get stored id)]
                                         :when (and (not= "accepted" (get-in s [:entry :status])) (not (discarded move)))]
                                     [id move s])
                           ids     (mapv first desired)
                           saves   (into [] (mapcat (fn [[id move s]]
                                                      (when-not (and (pending? s) (not (connector? s actor)))
                                                        (let [[entry lines] (transfer id stock-item-id occurred move s actor)]
                                                          (when-not (and (pending? s) (= (comparable (:entry s) (:lines s)) (comparable entry lines)))
                                                            (into [{:type ::entries/shared-inventory-entry-saved :data entry}]
                                                                  (entries/line-events id (if (pending? s) (:lines s) []) lines)))))))
                                         desired)
                           removed (into [] (mapcat withdrawal)
                                         (filter withdrawn? (keep stored (remove (set ids) (read-list (:entries row))))))
                           changed (into saves removed)]
                       (if (empty? changed) [] (conj changed (proposed id-now found-by moves ids discarded)))))]
    (into superseded current)))


(defn entry-ids
  "The entries one item's proposal reads: those its rows list and those its moves would be."
  {:malli/schema [:=> [:cat :string Evaluation [:maybe [:sequential :map]]] [:set :string]]}
  [connection-id {:keys [stock-item-id last-agreeing surplus moves]} rows]
  (let [id-now (move-key connection-id stock-item-id (or (:run-id (or surplus last-agreeing)) ""))]
    (into (set (mapcat #(read-list (:entries %)) rows)) (map #(move-entry-id id-now (:from %) (:to %))) moves)))


(defn stored-entries
  "The shared entries of `ids` in any status, loaded by id, each with its lines and changes while pending (from
  `pending`, the pending entries already read)."
  {:malli/schema [:=> [:cat :map [:sequential :map] [:set :string]] [:map-of :string :map]]}
  [context pending ids]
  (let [open (into {} (map (juxt :entry-id identity)) pending)]
    (into {} (map (fn [[id entry]]
                    (let [p (get open id)]
                      [id {:entry entry :lines (or (:lines p) []) :changes (or (:changes p) [])}])))
          (when (seq ids) (sync/load-rows context ::entries/entries (vec (sort ids)))))))


(defn- rows-by-item
  "The connection's `::detected-moves` rows by stock item, each by id."
  {:malli/schema [:=> [:cat :map :string] [:map-of :string [:map-of :string :map]]]}
  [context connection-id]
  (->> (records/all-records context ::detected-moves :detected-move-id)
       (filter #(= connection-id (:connection-id %)))
       (group-by :stock-item-id)
       (into {} (map (fn [[item rows]] [item (into {} (map (juxt :detected-move-id identity)) rows)])))))


(def ProposeDetectedMove
  "Board `Propose Detected Move`: the item, the evidence and the moves intake read (part of the processor's command
  id, so a second change within one snapshot is a new command). The moves are computed again on the facts the
  command commits on; a newer snapshot, an undecided operation, a changed balance or other moves make it stale.
  `last-agreeing-run` is absent when none agreed, or when the moves explain a surplus (`surplus-run`). `last-proposed-at`, when the
  item has rows, is when they last changed as read: the same moves proposed again after a withdrawal are a new
  command, and a row changed since is stale."
  [:map [:connection-id Ref] [:stock-item-id records/Id] [:last-agreeing-run {:optional true} Ref] [:surplus-run {:optional true} Ref] [:current-run Ref]
   [:moves [:vector Move]] [:last-proposed-at {:optional true} :string]])


(defn- last-proposed
  "When the item's `::detected-moves` rows last changed; nil without rows."
  {:malli/schema [:=> [:cat [:maybe [:map-of :string :map]]] [:maybe :string]]}
  [rows]
  (some->> (vals rows) (keep :proposed-at) (map str) seq sort last))


(def ^:private messages
  {:not-permitted     "Not permitted"
   :connection-paused "Connection paused"
   :stale             "A newer snapshot, an undecided operation or a changed balance exists."})


(defn- fail!
  {:malli/schema [:=> [:cat :keyword] :nil]}
  [code]
  (records/fail! code (messages code) {}))


(defmethod runtime/coeffect ::item-rows
  [_ context {:keys [connection-id stock-item-id]}]
  (get (rows-by-item context connection-id) stock-item-id {}))


(defmethod runtime/coeffect ::stored
  [_ context {:keys [pending ids]}]
  (stored-entries context pending ids))


(defn- stored-input
  "The entries the command reads: those the item's rows list and, when it evaluates, those its moves would be."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [facts rows]} {:keys [connection-id stock-item-id]}]
  (let [evaluation (evaluate facts stock-item-id rows)]
    {:pending (:pending facts)
     :ids     (if (:refusal evaluation) #{} (entry-ids connection-id evaluation (vals rows)))}))


(defcommand propose-detected-move
  ;; The connector acts only for its own active connection, and never accepts: the Transfers wait for a member.
  {:input  ProposeDetectedMove
   :policy ::sync/connector-principal
   :cofx   [[:facts ::facts (fn [_ input] (select-keys input [:connection-id]))]
            [:rows ::item-rows (fn [_ input] (select-keys input [:connection-id :stock-item-id]))]
            [:stored ::stored stored-input]]
   :emits  #{::detected-move-proposed ::entries/shared-inventory-entry-saved ::entries/inventory-draft-discarded
             ::entries/inventory-entry-line-saved ::entries/inventory-entry-line-removed
             ::entries/inventory-entry-line-barcode-added ::entries/inventory-entry-line-barcode-removed
             ::entries/inventory-entry-change-removed ::entries/inventory-entry-change-barcode-removed}}
  [{:keys [scope actor now facts rows stored]} {:keys [connection-id stock-item-id last-agreeing-run current-run moves] :as input}]
  (when (not= actor (sync/connector-actor connection-id)) (fail! :not-permitted))
  (when (not= "active" (get-in facts [:connection :sync-state])) (fail! :connection-paused))
  (let [evaluation (evaluate facts stock-item-id rows)]
    (when (or (:refusal evaluation)
              (not= current-run (:current-run evaluation))
              (not= last-agreeing-run (get-in evaluation [:last-agreeing :run-id]))
              (not= (:surplus-run input) (get-in evaluation [:surplus :run-id]))
              (not= moves (:moves evaluation))
              (not= (:last-proposed-at input) (last-proposed rows)))
      (fail! :stale))
    (let [events (proposal-events connection-id evaluation rows stored now)]
      (if (empty? events)
        {}
        {:events events :fx (records/publish scope)}))))


;; Move Detection


(def DetectionItem
  [:map [:workspace-id :string] [:connection-id :string] [:input ProposeDetectedMove]])


(defn- connection-requests
  "One request per item whose proposal changes something; the facts, rows and entries are read once."
  {:malli/schema [:=> [:cat :map :uuid :string inst?] [:vector DetectionItem]]}
  [system workspace-id connection-id now]
  (let [context {:bel/system system :scope {:workspace-id workspace-id}}
        facts   (load-facts context connection-id)]
    (if (not= "active" (get-in facts [:connection :sync-state]))
      []
      (let [by-item     (rows-by-item context connection-id)
            evaluations (vec (remove :refusal (map #(evaluate facts % (get by-item % {})) (items facts))))
            stored      (stored-entries context (:pending facts)
                                        (into #{} (mapcat #(entry-ids connection-id % (vals (get by-item (:stock-item-id %) {})))) evaluations))]
        (vec (for [{:keys [stock-item-id current-run last-agreeing surplus moves] :as evaluation} evaluations
                   :when (seq (proposal-events connection-id evaluation (get by-item stock-item-id {}) stored now))]
               {:workspace-id (str workspace-id) :connection-id connection-id
                :input        (let [proposed (last-proposed (get by-item stock-item-id))]
                                (cond-> {:connection-id connection-id :stock-item-id stock-item-id :current-run current-run :moves moves}
                                  last-agreeing (assoc :last-agreeing-run (:run-id last-agreeing))
                                  surplus (assoc :surplus-run (:run-id surplus))
                                  proposed (assoc :last-proposed-at proposed)))}))))))


(defmethod runtime/coeffect ::moves-to-propose
  [_ {:keys [bel/system]} _]
  (sync/found-by system :move-detection (fn [workspace-id {:keys [connection-id]} now] (connection-requests system workspace-id connection-id now))))


(defprocessor ^{:malli/schema [:=> [:cat DetectionItem] bel/ProcessorRequest]} move-detection
  ;; Board `Move Detection`: wakes on the connection's marks (finished passes, acceptances, saves) and those of its workspace.
  {:todo ::moves-to-propose}
  [{:keys [workspace-id connection-id input]}]
  {:type  :command :id ::propose-detected-move :scope {:workspace-id (parse-uuid workspace-id)}
   :actor (sync/connector-actor connection-id)
   :input input})


;; What the Operations table shows beside each pending detected Transfer (board `Detected Move Proposed`: the
;; snapshot runs are evidence, shown with the entry)


(def MoveEvidence
  [:map [:entry-id :string] [:connection-id Ref] [:last-agreeing-run {:optional true} Ref] [:current-run Ref]
   [:surplus-at {:optional true} :string] [:last-agreeing-at {:optional true} :string] [:current-at {:optional true} :string]])


(defn evidence
  "Each pending Transfer a detected move lists, with the runs it was found between, or when a snapshot first showed the
  surplus it explains, and, while their passes are
  retained, when they were observed (`observed` {connection-id {run-id observed-at}})."
  {:malli/schema [:=> [:cat [:sequential :map] [:map-of :string :map] [:map-of :string :map]] [:vector MoveEvidence]]}
  [rows stored observed]
  (vec (for [{:keys [connection-id last-agreeing-run surplus-at current-run entries]} (sort-by :detected-move-id rows)
             entry-id (read-list entries)
             :when (pending? (get stored entry-id))
             :let [at (get observed connection-id {})]]
         (cond-> {:entry-id entry-id :connection-id connection-id :current-run current-run}
           last-agreeing-run (assoc :last-agreeing-run last-agreeing-run)
           surplus-at (assoc :surplus-at (str surplus-at))
           (get at last-agreeing-run) (assoc :last-agreeing-at (str (get at last-agreeing-run)))
           (get at current-run) (assoc :current-at (str (get at current-run)))))))


(defmethod runtime/coeffect ::pending-move-facts
  ;; Every row once, its listed entries by id, and the finished passes of the connections that still have one pending.
  [_ context _]
  (let [rows     (records/all-records context ::detected-moves :detected-move-id)
        stored   (stored-entries context [] (set (mapcat #(read-list (:entries %)) rows)))
        pending  (set (for [row rows id (read-list (:entries row)) :when (pending? (get stored id))] (:connection-id row)))
        observed (into {} (for [connection-id pending]
                            [connection-id (into {} (map (juxt :run-id :observed-at))
                                                 (sync/finished-passes context connection-id "stock-by-warehouse"))]))]
    {:rows rows :stored stored :observed observed}))


(defreadmodel pending-move-evidence
  {:input  [:map]
   :output [:map [:moves [:vector MoveEvidence]]]
   :policy ::records/workspace-member
   :cofx   [[:facts ::pending-move-facts (constantly {})]]}
  [{{:keys [rows stored observed]} :facts} _]
  {:moves (evidence rows stored observed)})
