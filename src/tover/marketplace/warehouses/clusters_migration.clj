(ns tover.marketplace.warehouses.clusters-migration
  "Board 45 · Move accepted Ozon stock into clusters: the one-off deploy migration of one connection. Ozon FBO stock
  lives in its cluster; stock accepted earlier sits in Tover warehouses mapped from single Ozon warehouses. Per
  cluster, one of them is kept: the one the cluster is already linked to, else the one holding the most, which is
  renamed `Ozon · <cluster>` and linked to the cluster (`Link a warehouse to its cluster`). Every other one of the
  cluster is emptied into it by Transfers a member accepts (`Accept the cluster migration`). Accepted records are
  never rewritten. `migration-plan` is the dry run the operator reviews with the workspace; `migrate!` carries it
  out as that member."
  (:require
    [bel.runtime :as runtime]
    [tover.catalogues.warehouses.model :as catalogue-warehouses]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.valuation :as valuation]
    [tover.marketplace.warehouses.model :as warehouses]))


(def Facts
  [:map
   [:connection-id :string]
   [:external-warehouses [:map-of :string :map]]
   [:warehouse-mappings [:map-of :string :map]]
   [:warehouses [:map-of :string :map]]
   [:balances [:map-of [:tuple :string :string] :int]]])


(def Plan
  [:map
   [:keep [:vector [:map [:cluster :string] [:warehouse :string] [:name {:optional true} :string] [:link {:optional true} :boolean]]]]
   [:transfers [:vector [:map [:from :string] [:to :string] [:lines [:vector [:map [:stock-item-id :string] [:quantity pos-int?]]]]]]]
   [:skipped [:vector :map]]])


(def note "Перенос в кластер")


(defn- confirmed
  {:malli/schema [:=> [:cat Facts :string] [:sequential :map]]}
  [{:keys [connection-id warehouse-mappings]} type]
  (filter #(and (= "confirmed" (:state %)) (= connection-id (:connection-id %)) (= type (:warehouse-type %)) (:warehouse-id %))
          (vals warehouse-mappings)))


(defn- stock
  "The warehouse's balances {item quantity}, zeros left out."
  {:malli/schema [:=> [:cat Facts :string] [:map-of :string :int]]}
  [{:keys [balances]} warehouse]
  (into (sorted-map) (keep (fn [[[item w] q]] (when (and (= w warehouse) (not (zero? q))) [item q]))) balances))


(defn migration-plan
  "What the migration of one connection does: per cluster the kept warehouse (`:name` when it is renamed, `:link`
  when it is linked to the cluster), the Transfers emptying the cluster's other warehouses into it, and what is
  skipped: a warehouse mapped from Ozon warehouses in no cluster (`:no-cluster`) or in two (`:two-clusters`), an
  item with a negative balance (`:negative`, its other items still move)."
  {:malli/schema [:=> [:cat Facts] Plan]}
  [{:keys [external-warehouses warehouses] :as facts}]
  (let [clusters-of (reduce (fn [m {:keys [external-warehouse-id warehouse-id]}]
                              (update m warehouse-id (fnil conj #{}) (get-in external-warehouses [external-warehouse-id :cluster-id])))
                            (sorted-map) (confirmed facts "fbo"))
        members     (reduce (fn [m [w clusters]]
                              (let [known (disj clusters nil)]
                                (if (= 1 (count known)) (update m (first known) (fnil conj []) w) m)))
                            (sorted-map) clusters-of)
        linked      (into {} (map (juxt :external-warehouse-id :warehouse-id)) (confirmed facts "ozon-cluster"))
        total       #(reduce + 0 (filter pos? (vals (stock facts %))))
        per-cluster (for [[cluster ws] members
                          :let         [target (or (linked cluster)
                                                   (first (sort-by (juxt (comp - total) #(get-in warehouses [% :name] %)) ws)))
                                        name (str "Ozon · " (get-in external-warehouses [cluster :name]))]]
                      {:keep  (cond-> {:cluster cluster :warehouse target}
                                (and (not (linked cluster)) (not= name (get-in warehouses [target :name]))) (assoc :name name)
                                (not (linked cluster)) (assoc :link true))
                       :moves (for [w    (sort (remove #{target} ws))
                                    :let [held (stock facts w)]]
                                {:transfer {:from  w :to target
                                            :lines (vec (for [[item q] held :when (pos? q)] {:stock-item-id item :quantity q}))}
                                 :skipped  (vec (for [[item q] held :when (neg? q)] {:warehouse w :stock-item-id item :reason :negative}))})})]
    {:keep      (mapv :keep per-cluster)
     :transfers (vec (for [{:keys [moves]} per-cluster {:keys [transfer]} moves :when (seq (:lines transfer))] transfer))
     :skipped   (vec (concat (for [[w clusters] clusters-of
                                   :let         [known (disj clusters nil)]
                                   :when        (not= 1 (count known))]
                               {:warehouse w :reason (if (empty? known) :no-cluster :two-clusters)})
                             (for [{:keys [moves]} per-cluster m moves s (:skipped m)] s)))}))


;; Against the store


(defn load-facts
  "`Facts` of one connection: its external warehouses, every warehouse mapping, the workspace's warehouses and Tover's
  balances now."
  {:malli/schema [:=> [:cat :map :string] Facts]}
  [context connection-id]
  (let [{:keys [records lines]} (runtime/coeffect ::acceptance/history context {})]
    {:connection-id       connection-id
     :external-warehouses (into {} (map (juxt :external-warehouse-id identity))
                                (runtime/coeffect ::warehouses/external-warehouses context {:connection-id connection-id}))
     :warehouse-mappings  (runtime/coeffect ::warehouses/mappings context {})
     :warehouses          (into {} (map (juxt :warehouse-id identity))
                                (runtime/coeffect ::catalogue-warehouses/all context {}))
     :balances            (update-vals (:balances (valuation/replay records lines)) #(long (:quantity % 0)))}))


(defn- id
  "A short deterministic id for a migration step (`cluster-migration:<uuid>`): command ids hold at most 100
  characters, and the same step names the same id, so a rerun takes over what a failed run left."
  {:malli/schema [:=> [:cat [:* :any]] :string]}
  [& parts]
  (str "cluster-migration:" (java.util.UUID/nameUUIDFromBytes (.getBytes (pr-str (vec parts)) "UTF-8"))))


(defn- execute!
  {:malli/schema [:=> [:cat :map :qualified-keyword :string :map] :any]}
  [context id command-id input]
  (runtime/execute! context id {:command-id command-id :input input}))


(defn migrate!
  "Carries out `migration-plan` for the connection as the member of `context` who reviewed it, dated `at` (default
  now): renames and links each kept warehouse (`Update Warehouse`, `Link Warehouse To Cluster`), then saves the
  Transfers and accepts them together (`Accept Reviewed Inventory Changes`). Run once at
  deploy by `tover.ops.cluster-migration`, so it executes the commands itself: no action or route starts it. A second run finds
  nothing to do."
  {:malli/schema [:function [:=> [:cat :map :string] :map] [:=> [:cat :map :string :map] :map]]}
  ([context connection-id] (migrate! context connection-id {}))
  ([context connection-id {:keys [at]}]
   (let [facts (load-facts context connection-id)
         {:keys [keep transfers skipped]} (migration-plan facts)
         at (str (or at (java.time.Instant/now)))
         workspace-id (:workspace-id context)
         stamp (str connection-id "@" at)]
     (doseq [{:keys [warehouse name]} keep :when name
             :let [{:keys [revision]} (get-in facts [:warehouses warehouse])]]
       (execute! context ::catalogue-warehouses/update-warehouse (id "rename" warehouse revision)
                 {:warehouse-id warehouse :revision revision :name name}))
     (doseq [{:keys [cluster warehouse link]} keep :when link]
       (execute! context ::warehouses/link-warehouse-to-cluster (id "link" cluster)
                 {:connection-id connection-id :external-warehouse-id cluster :warehouse-id warehouse}))
     (when (seq transfers)
       ;; Ids name the move, not the run: a rerun after a failed acceptance takes over the drafts it left.
       (let [pending (into {} (map (juxt :entry-id :revision)) (runtime/coeffect ::entries/pending context {}))
             ids     (vec (for [{:keys [from to lines]} transfers
                                :let                    [entry-id (id "transfer" connection-id from to)
                                                         revision (pending entry-id)]]
                            (do (execute! context ::entries/save-shared-inventory-entry (id "save" entry-id (or revision 0) at)
                                          (cond-> {:workspace-id workspace-id :entry-id  entry-id :kind            "transfer" :occurred-at at
                                                   :reason       note :from-warehouse-id from     :to-warehouse-id to
                                                   :lines        (vec (map-indexed (fn [i l] (assoc l :line-id (str entry-id "/" i))) lines))}
                                            revision (assoc :expected-revision revision)))
                                entry-id)))
             pending (into {} (map (juxt :entry-id :revision)) (runtime/coeffect ::entries/pending context {}))
             input   {:selection (mapv #(hash-map :entry-id % :revision (pending %)) ids) :order ids}
             review  (runtime/read-model context ::acceptance/inventory-review input)]
         (execute! context ::acceptance/accept-reviewed-inventory-changes (id "accept" stamp ids)
                   (merge input {:workspace-id workspace-id          :acceptance-id (id "acceptance" stamp ids)
                                 :fingerprint  (:fingerprint review)}))))
     {:renamed   (count (filter :name keep))
      :linked    (count (filter :link keep))
      :transfers (count transfers)
      :skipped   skipped})))
