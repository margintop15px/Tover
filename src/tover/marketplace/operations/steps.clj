(ns tover.marketplace.operations.steps
  "Board chapter 45 · What move detection and transit read of a downloaded operation that is not accepted. Pure.

  Every operation with an inventory effect is a pending entry a member checks and accepts; nothing is accepted
  automatically. `finished` says when it never will be: it has no effect, or a member set it aside. `missing` names
  the facts it still lacks."
  (:require
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.sync.observations :as observations]))


(def Facts
  "One connection's facts (`operations/load-facts`): `proposals/Facts`, and `connection` the connection row,
  `imports`, `acceptances` and `aside` by source operation id, `operations`, `catalogue`, `history` and `entries` the
  pending entries. Here `finished` reads `aside`, and `missing` the proposal's facts, `imports` and `entries`; intake,
  corrections, move detection and transit read the rest."
  [:map
   [:connection {:optional true} [:maybe :map]]
   [:products {:optional true} [:sequential :map]]
   [:mappings {:optional true} [:map-of :string :map]]
   [:guard-facts {:optional true} [:maybe :map]]
   [:warehouse-mappings {:optional true} [:map-of :string :map]]
   [:cluster-warehouses {:optional true} [:map-of :string :string]]
   [:imports {:optional true} [:map-of :string :map]]
   [:acceptances {:optional true} [:map-of :string :map]]
   [:aside {:optional true} [:map-of :string :map]]
   [:operations {:optional true} [:map-of :string :map]]
   [:catalogue {:optional true} [:maybe :map]]
   [:history {:optional true} [:maybe [:map [:records [:sequential :map]] [:lines [:sequential :map]]]]]
   [:entries {:optional true} [:sequential :map]]
   [:currency {:optional true} [:maybe :string]]
   [:now {:optional true} [:maybe inst?]]])


(defn- set-aside?
  {:malli/schema [:=> [:cat :map :string] :boolean]}
  [facts id]
  (let [row (get-in facts [:aside id])]
    (boolean (and row (not (false? (:aside row)))))))


(defn finished
  "`no effect` (also one from before the connection's records begin) or `set aside` (roadmap decision 5), else nil: an operation that is neither waits for a member."
  {:malli/schema [:=> [:cat :map :map] [:maybe [:enum "no effect" "set aside"]]]}
  [facts operation]
  (cond
    (or (proposals/before-start? facts operation) (and (nil? (proposals/entry-kind (proposals/effective facts operation))) (:terminal operation))) "no effect"
    (set-aside? facts (:source-operation-id operation)) "set aside"
    :else nil))


(defn- pending-entry
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [facts id]
  (let [eid (or (get-in facts [:imports id :entry-id]) (str "import:" id))]
    (some #(when (= eid (:entry-id %)) %) (:entries facts))))


(defn unheld
  "Of the `named` missing facts, those the pending `entry` does not hold yet, since a member may have entered them. A
  warehouse counts as held by its id or by the name of one acceptance registers or resolves."
  {:malli/schema [:=> [:cat [:maybe :map] [:sequential :string]] [:vector :string]]}
  [entry named]
  (if-not entry
    (vec named)
    (let [lines  (:lines entry)
          placed (if (= "transfer" (:kind entry))
                   (boolean (and (some entry [:from-warehouse-id :from-warehouse-name]) (some entry [:to-warehouse-id :to-warehouse-name])))
                   (boolean (and (seq lines) (every? #(some % [:warehouse-id :warehouse-name]) lines))))
          has    {"actual time"         (some? (:occurred-at entry))
                  "line quantity"       (boolean (and (seq lines) (every? :quantity lines)))
                  "warehouse"           placed
                  "receiving warehouse" placed}]
      (vec (remove #(get has % false) named)))))


(defn missing
  "The facts the operation still lacks: those its proposal (else the source) names that its pending entry does not
  hold yet."
  {:malli/schema [:=> [:cat Facts proposals/Operation] [:vector :string]]}
  [facts {:keys [source-operation-id] :as operation}]
  (let [proposal (proposals/proposal facts operation)
        named    (if proposal
                   (:missing proposal)
                   (let [m (:missing operation)] (if (string? m) (observations/read-json m) m)))]
    (unheld (pending-entry facts source-operation-id) named)))
