(ns tover.marketplace.marks
  "Which connections the marketplace's background readers look at next. A command that changes what a reader's decision
  reads marks the connection, or every connection of its workspace, after its commit. Nothing else is read: an idle
  round touches no store, and each unmarked connection is looked at once an hour, a few at a time.

  In memory, right for the single application instance the board decided: marks lost with the process do not matter,
  because after a start every connection is looked at once. `marketplace` is the `:marketplace` resource with its
  `:dirty` (each consumer's marks: connection ids and workspace uuids) and `:swept` (each consumer's memory) atoms."
  (:import
    [java.time Duration Instant]))


(def consumers
  "Who re-evaluates marked connections; each drains its own marks, so none takes another's."
  [:marketplace-operation-intake :source-correction-intake :move-detection :opening-stock-intake])


(def ^:private soon
  "How long a connection waits after its last look when its workspace changed or its last look found work. A
  command's success marks the connection itself, so only failures and a busy workspace wait."
  (Duration/ofMinutes 1))


(def ^:private rarely (Duration/ofHours 1))


(def ^:private at-once
  "The most connections one round looks at only because their hour is over or the process started."
  10)


(defn mark!
  "Marks a connection id, or a workspace uuid for all of its connections, for every consumer."
  {:malli/schema [:=> [:cat [:maybe :map] [:or :string :uuid]] :any]}
  [marketplace id]
  (some-> marketplace :dirty
          (swap! (fn [marks] (reduce #(update %1 %2 (fnil conj #{}) id) (or marks {}) consumers)))))


(defn- waited?
  {:malli/schema [:=> [:cat [:maybe inst?] :any inst?] :boolean]}
  [looked ^Duration wait ^Instant now]
  (or (nil? looked) (not (.isBefore now (.plus ^Instant looked wait)))))


(defn- choose
  "The connections to look at now and the consumer's new memory. `:again` holds those that wait for `soon`."
  {:malli/schema [:=> [:cat :map [:set :any] [:sequential [:tuple :uuid :map]] inst?] [:map [:chosen [:set :string]] [:memory :map]]]}
  [{:keys [looked again]} marked rows now]
  (let [ids     (map (comp :connection-id second) rows)
        owned?  (set ids)
        again   (into (into #{} (filter owned?) again)
                      (keep (fn [[workspace-id {:keys [connection-id]}]] (when (marked workspace-id) connection-id))) rows)
        looked  (select-keys looked ids)
        due     (into #{} (filter #(or (marked %) (and (again %) (waited? (looked %) soon now)))) ids)
        overdue (sort-by (juxt #(or (looked %) Instant/EPOCH) identity)
                         (filter #(and (not (due %)) (waited? (looked %) rarely now)) ids))
        chosen  (into due (take at-once) overdue)]
    {:chosen chosen
     :memory {:looked   (into looked (map #(vector % now)) chosen)
              :again    (reduce disj again chosen)
              :backlog? (< at-once (count overdue))
              :counted  now}}))


(defn take!
  "The rows of `(rows)`, `[workspace-id connection]` pairs of every connection, that `consumer` looks at now: marked
  ones, those whose wait is over, and at most ten more. `(rows)` is called only when there may be one."
  {:malli/schema [:=> [:cat [:maybe :map] (into [:enum] consumers) [:fn fn?] inst?] [:vector [:tuple :uuid :map]]]}
  [{:keys [dirty swept]} consumer rows now]
  (let [marked (get (first (swap-vals! dirty #(assoc (or % {}) consumer #{}))) consumer #{})
        {:keys [looked again backlog? counted] :as memory} (get @swept consumer)]
    (if (or (seq marked) backlog? (waited? counted soon now) (some #(waited? (get looked %) soon now) again))
      (let [rows                    (try (rows)
                                         (catch Throwable error
                                           ;; Nothing was looked at: the marks stay.
                                           (swap! dirty update consumer (fnil into #{}) marked)
                                           (throw error)))
            {:keys [chosen memory]} (choose (or memory {}) (or marked #{}) rows now)]
        (swap! swept assoc consumer memory)
        (filterv (comp chosen :connection-id second) rows))
      [])))


(defn again!
  "Has `consumer` look at the connection again a minute after this look, whatever happens to what it found."
  {:malli/schema [:=> [:cat [:maybe :map] (into [:enum] consumers) :string] :any]}
  [{:keys [swept]} consumer connection-id]
  (swap! swept update-in [consumer :again] (fnil conj #{}) connection-id))
