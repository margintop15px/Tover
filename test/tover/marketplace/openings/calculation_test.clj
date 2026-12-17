(ns tover.marketplace.openings.calculation-test
  "Board chapter 45 · Calculate Ozon opening stock: what Ozon held when the connection's records begin, from its stock
  now and the operations since."
  (:require
    [clojure.test :refer [deftest is testing]]
    [tover.marketplace.openings.calculation :as calculation]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.sync.observations :as observations])
  (:import
    [java.util Random]))


(def c "c1")
(def start "2026-11-16T10:00:00Z")
(def snapshot "2026-12-16T10:20:00Z")


(defn- listing
  {:malli/schema [:=> [:cat :string :string] :map]}
  [id sku]
  {:external-product-id (str "c1:" id) :connection-id c :source-id id :name (str "Ozon " id)
   :identifiers         [{:type "product-id" :value id} {:type "sku" :value sku}]})


(defn- mapping
  {:malli/schema [:=> [:cat :string :string] [:tuple :string :map]]}
  [id item]
  [(str "c1:" id) {:external-product-id (str "c1:" id) :connection-id c :stock-item-id item :state "confirmed" :mapping-revision 1}])


(defn- fbo
  {:malli/schema [:=> [:cat :string [:maybe :string]] [:tuple :string :map]]}
  [id cluster]
  [(str "c1:fbo:" id) (cond-> {:external-warehouse-id (str "c1:fbo:" id) :connection-id c :source-id id :warehouse-type "fbo" :name (str "РФЦ " id)}
                        cluster (assoc :cluster-id (str "c1:ozon-cluster:" cluster)))])


(defn- linked
  {:malli/schema [:=> [:cat :string :string :string] [:tuple :string :map]]}
  [id type warehouse]
  [id {:external-warehouse-id id :connection-id c :warehouse-type type :warehouse-id warehouse :state "confirmed"}])


(def facts
  "Warehouses 1 and 2 lie in cluster 4002, 3 in 4007, 9 in none."
  {:connection          {:connection-id c :opening-start start}
   :products            [(listing "red" "100") (listing "red-old" "101") (listing "blue" "200") (listing "new" "300")]
   :mappings            (into {} [(mapping "red" "red") (mapping "red-old" "red") (mapping "blue" "blue")])
   :external-warehouses (into {} [(fbo "1" "4002") (fbo "2" "4002") (fbo "3" "4007") (fbo "9" nil)])
   :warehouse-mappings  (into {} [(linked "c1:ozon-cluster:4002" "ozon-cluster" "moscow") (linked "c1:ozon-cluster:4007" "ozon-cluster" "spb")
                                  (linked "c1:ozon-returns:returns" "ozon-returns" "returned") (linked "c1:fbs:5" "fbs" "home") (linked "c1:supply-origin:8" "supply-origin" "home")])
   :currency            "RUB"})


(defn- operation
  "A finished operation of 1 unit of SKU 100 in warehouse 1 inside the window, changed by `m`."
  {:malli/schema [:=> [:cat :string :string :map] :map]}
  [kind id {:keys [sku quantity] :or {sku "100" quantity 1} :as m}]
  (merge {:source-operation-id (str "c1:" kind ":" id) :connection-id c :kind kind :terminal true :complete true :occurred-at "2026-12-01T09:00:00Z"
          :lines               (observations/write-json [(cond-> {:line-key "1" :identifiers [{:type "sku" :value sku}]}
                                                           quantity (assoc :quantity (str quantity)))])}
         (dissoc m :sku :quantity)))


(defn- sale
  {:malli/schema [:=> [:cat :string :map] :map]}
  [id m]
  (operation "fbo-posting" id (merge {:status "delivered" :from-warehouse "c1:fbo:1"} m)))


(defn- returned
  {:malli/schema [:=> [:cat :string :string :map] :map]}
  [id posting m]
  (operation "return" id (merge {:status "ReturnedToOzon" :return-schema "fbo" :related-operation (str "c1:fbo-posting:" posting)} m)))


(defn- supply
  {:malli/schema [:=> [:cat :string :map] :map]}
  [id m]
  (operation "supply" id (merge {:status "COMPLETED" :from-warehouse "c1:supply-origin:8" :to-warehouse "c1:fbo:1"} m)))


(defn- removal
  {:malli/schema [:=> [:cat :string :map] :map]}
  [id m]
  (operation "removal" (str "from-stock/" id) (merge {:status "completed" :from-warehouse "c1:fbo:1" :disposed false} m)))


(defn- figure
  {:malli/schema [:=> [:cat :string :string :int] :map]}
  [listing warehouse present]
  {:external-product-id (str "c1:" listing) :external-warehouse-id (str "c1:fbo:" warehouse) :fulfilment-type "fbo" :present present :reserved 1})


(defn- calculate
  {:malli/schema [:function [:=> [:cat [:sequential :map] [:sequential :map]] :map] [:=> [:cat :map [:sequential :map] [:sequential :map]] :map]]}
  ([figures operations] (calculate facts figures operations))
  ([facts figures operations]
   (calculation/calculate (assoc facts :operations (into {} (map (juxt :source-operation-id identity)) operations))
                          {:start start :snapshot-run "R1" :snapshot-at snapshot :figures figures})))


(defn- openings
  "{[item place] opening} of a calculation."
  {:malli/schema [:=> [:cat :map] :map]}
  [calculated]
  (into {} (for [{:keys [item lines]} (:items calculated) line lines] [[item (:place line)] (calculation/opening line)])))


(def moscow "c1:ozon-cluster:4002")
(def spb "c1:ozon-cluster:4007")
(def returns "c1:ozon-returns:returns")


(deftest the-formula
  (doseq [[expected current operations]
          [[17 10 [(sale "F1" {:quantity 7})]]
           [7 10 [(sale "F1" {:quantity 5}) (supply "S1" {:quantity 8})]]
           [8 4 [(removal "1" {:quantity 3}) (removal "2" {:quantity 1 :disposed true})]]
           [6 6 []]
           [0 8 [(supply "S1" {:quantity 8})]]
           [0 24 [(supply "S1" {:quantity 24})
                  (operation "removal" "from-supply/1" {:status "completed" :from-warehouse "c1:fbo:1" :disposed true})]]]]
    (testing [expected current]
      (is (= {["red" moscow] expected} (openings (calculate [(figure "red" "1" current)] operations))))
      (is (not-any? calculation/negative? (mapcat :lines (:items (calculate [(figure "red" "1" current)] operations))))))))


(deftest returned-units-belong-to-the-returns-place
  (testing "a return in a pickup point does not come back to the cluster it was sold from"
    (is (= {["red" moscow] 12 ["red" returns] 0}
           (openings (calculate [(figure "red" "1" 10)] [(sale "F1" {:quantity 2}) (returned "R1" "F1" {:quantity 2 :return-place "Пункт выдачи Ozon"})])))))
  (testing "stock in pickup points, sales from them and returns follow the same formula"
    (is (= {["red" returns] 1}
           (openings (calculate [(figure "red" "9" 2)] [(sale "F1" {:from-warehouse "c1:fbo:9"}) (returned "R1" "F1" {:quantity 2})])))))
  (testing "a return of a sale older than the window is no reason to check"
    (let [[item] (:items (calculate [(figure "red" "9" 1)] [(returned "R1" "GONE" {})]))]
      (is (= [] (:reasons item)))
      (is (= [[returns 1 1]] (map (juxt :place :current :returned) (:lines item)))))))


(defn- covers
  "Each covering move of a calculation as [item place quantity day]."
  {:malli/schema [:=> [:cat :map] [:vector :any]]}
  [calculated]
  (vec (for [{:keys [item covers]} (:items calculated) {:keys [place quantity occurred-at]} covers] [item place quantity (subs occurred-at 0 10)])))


(deftest a-return-counts-where-it-arrived
  (let [came-back (returned "R1" "F1" {:quantity 2 :return-place "РФЦ 3" :occurred-at "2026-12-05T09:00:00Z"})]
    (is (= {["red" moscow] 2 ["red" spb] 0} (openings (calculate [(figure "red" "3" 2)] [(sale "F1" {:quantity 2}) came-back]))))
    (testing "an order cancelled before its handover moved between the clusters, and was not sold"
      (let [cancelled  (sale "F1" {:quantity 2 :status "cancelled" :occurred-at nil})
            calculated (calculate [(figure "red" "3" 2)] [cancelled came-back])]
        (is (= {["red" moscow] 2 ["red" spb] 0} (openings calculated)))
        (is (= [[] ["c1:return:R1"]] [(:reasons (first (:items calculated))) (:counted calculated)]))
        (testing "within one cluster nothing moved"
          (is (= {["red" moscow] 5} (openings (calculate [(figure "red" "1" 5)] [cancelled (assoc came-back :return-place "РФЦ 2")])))))))))


(deftest an-unplaced-return-covers-a-surplus
  (let [late       {:occurred-at "2026-12-10T09:00:00Z"}
        back       (fn [id m] (returned id "GONE" (merge late m)))
        calculated (calculate [(figure "red" "1" 3)] [(back "R1" {})])]
    (testing "it is moved from the returns to the cluster, and only the rest is opening stock"
      (is (= {["red" moscow] 2 ["red" returns] 0} (openings calculated)))
      (is (= [["red" moscow 1 "2026-12-10"]] (covers calculated)))
      (is (= "c1:return:R1" (:source (first (:covers (first (:items calculated))))))))
    (testing "an unknown name covers, a pickup point and a named warehouse do not"
      (is (= 1 (count (covers (calculate [(figure "red" "1" 3)] [(back "R1" {:return-place "НЕИЗВЕСТНЫЙ_РФЦ"})])))))
      (is (= [] (covers (calculate [(figure "red" "1" 3)] [(back "R1" {:return-place "Пункт выдачи Ozon"})]))))
      (is (= [] (covers (calculate [(figure "red" "1" 3)] [(back "R1" {:return-place "РФЦ 3"})])))))
    (testing "units the cluster already lacked before the first such return are opening stock"
      (let [sold (sale "F1" {:quantity 3})]
        (is (= [] (covers (calculate [] [sold (back "R1" {})]))))
        (is (= [["red" moscow 1 "2026-12-10"]] (covers (calculate [(figure "red" "1" 1)] [sold (back "R1" {})]))))))
    (testing "the earliest return first, to the cluster with the largest surplus"
      (let [calculated (calculate [(figure "red" "1" 2) (figure "red" "3" 3)] [(back "R1" {:quantity 2 :occurred-at "2026-12-12T09:00:00Z"}) (back "R2" {:quantity 2})])]
        (is (= [["red" spb 2 "2026-12-10"] ["red" moscow 2 "2026-12-12"]] (covers calculated)))
        (is (= {["red" moscow] 0 ["red" spb] 1 ["red" returns] 0} (openings calculated)))))
    (testing "a return Ozon still holds outside the clusters went nowhere"
      (is (= [] (covers (calculate [(figure "red" "1" 3) (figure "red" "9" 1)] [(back "R1" {})])))))
    (testing "where the caller allows no move, none is made"
      (let [calculated (calculation/calculate (assoc facts :operations {"c1:return:R1" (back "R1" {})})
                                              {:start start :snapshot-run "R1" :snapshot-at snapshot :figures [(figure "red" "1" 3)] :cover? (constantly false)})]
        (is (= [[] 3] [(covers calculated) (get (openings calculated) ["red" moscow])]))))))


(deftest a-supply-with-a-disputed-report-counts
  (doseq [status ["REPORTS_CONFIRMATION_AWAITING" "REPORT_REJECTED"]]
    (is (= {["red" moscow] 0} (openings (calculate [(figure "red" "1" 91)] [(supply "S1" {:quantity 92 :status status}) (sale "F1" {})]))))))


(deftest less-than-nothing-is-zero-and-needs-a-check
  (let [[item] (:items (calculate [] [(supply "S1" {:quantity 5})]))
        [line] (:lines item)]
    (is (= {:place moscow :clustered? true :current 0 :sold 0 :removed 0 :returned 0 :supplied 5} line))
    (is (= 0 (calculation/opening line)))
    (is (true? (calculation/negative? line)))
    (is (= [] (:reasons item)) "derived, not stored")))


(deftest only-what-moved-ozon-stock-in-the-window-counts
  (let [calculated (calculate [(figure "red" "1" 10)]
                              [(sale "IN" {:quantity 2})
                               (sale "LATE" {:occurred-at "2026-12-16T10:20:01Z"}) (sale "EARLY" {:occurred-at "2026-11-16T09:59:59Z" :quantity nil})
                               (sale "WAITING" {:status "awaiting_deliver" :terminal false :occurred-at nil})
                               (operation "fbs-posting" "FBS" {:status "delivered" :from-warehouse "c1:fbs:5"})
                               (operation "fbs-posting" "FBS2" {:status "delivered" :from-warehouse "c1:fbs:5" :occurred-at nil})
                               (returned "SELLER" "IN" {:status "ReceivedBySeller"})
                               (returned "FBS" "X" {:return-schema "fbs" :related-operation "c1:fbs-posting:FBS"})
                               (operation "rfbs-return" "RFBS" {:status "ReceivedBySeller" :occurred-at nil})
                               (returned "GOING" "IN" {:status "MovingToOzon" :terminal false :occurred-at nil})])]
    (is (= {["red" moscow] 12} (openings calculated)))
    (is (= ["c1:fbo-posting:IN"] (:counted calculated)))
    (is (= [] (:reasons (first (:items calculated)))))
    (is (= [start "R1" snapshot] ((juxt :start :snapshot-run :snapshot-at) calculated))))
  (is (= {["red" moscow] 11} (openings (calculate [(figure "red" "1" 10)] [(sale "EDGE" {:occurred-at snapshot})]))) "the snapshot itself is inside"))


(deftest what-ozon-did-not-state-is-named
  (let [reasons (fn [& operations] (map (juxt :reason :source) (:reasons (first (:items (calculate [(figure "red" "1" 10)] operations))))))]
    (is (= [["missing quantity" "c1:supply:S1"]] (reasons (supply "S1" {:quantity nil}))))
    (is (= [["missing time" "c1:fbo-posting:F1"]] (reasons (sale "F1" {:occurred-at nil}))))
    (is (= [["missing warehouse" "c1:removal:from-stock/1"]] (reasons (removal "1" {:from-warehouse nil}))))
    (is (= [["missing warehouse" "c1:fbo-posting:F1"]] (reasons (sale "F1" {:from-warehouse nil}))))
    (is (= [["missing warehouse" "c1:supply:S1"]] (reasons (supply "S1" {:to-warehouse nil}))))
    (is (= [["missing time" "c1:supply:S1"] ["missing quantity" "c1:supply:S1"]] (reasons (supply "S1" {:quantity nil :occurred-at nil}))))
    (is (= [] (reasons (supply "S1" {:quantity 0}))) "Ozon accepting none of it is a fact")
    (is (= [] (reasons (returned "R1" "GONE" {:return-schema "fbs"}))) "not Ozon's stock"))
  (let [calculated (calculate [(figure "red" "1" 10)] [(supply "S1" {:quantity nil})])]
    (is (= {["red" moscow] 10} (openings calculated)) "not counted")
    (is (= [] (:counted calculated)))))


(deftest listings-and-warehouses-are-summed
  (let [calculated (calculate [(figure "red" "1" 4) (figure "red" "2" 3) (figure "red-old" "1" 2) (figure "red" "3" 6)
                               (figure "red" "9" 3) (figure "blue" "1" 0) (figure "new" "1" 5)
                               (assoc (figure "red" "1" 50) :fulfilment-type "fbs" :external-warehouse-id "c1:fbs:5")]
                              [(sale "F1" {:from-warehouse "c1:fbo:2"}) (sale "F9" {:from-warehouse "c1:fbo:9"})])]
    (is (= {["red" moscow] 10 ["red" spb] 6 ["red" returns] 4 ["c1:new" moscow] 5} (openings calculated)))
    (is (= {"red" {moscow true spb true returns true} "c1:new" {moscow true}}
           (into {} (map (juxt :item #(into {} (map (juxt :place :clustered?)) (:lines %)))) (:items calculated))))
    (is (= {:item "c1:new" :external-product-id "c1:new" :line {:product-name "Ozon new" :unit "pcs"}}
           (select-keys (first (filter #(= "c1:new" (:item %)) (:items calculated))) [:item :stock-item-id :external-product-id :line])))
    (is (= {:stock-item-id "red" :line {:stock-item-id "red"}}
           (select-keys (first (filter #(= "red" (:item %)) (:items calculated))) [:stock-item-id :external-product-id :line]))))
  (is (= ["sku:999"] (map :item (:items (calculate [] [(sale "F1" {:sku "999"})])))) "a SKU of no listing"))


(defn- signed
  "What accepting a real proposal adds to each [item warehouse]."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [kind lines from-warehouse-id to-warehouse-id]}]
  (reduce (fn [acc {:keys [stock-item-id warehouse-id quantity]}]
            (case kind
              "sale" (update acc [stock-item-id warehouse-id] (fnil - 0) quantity)
              "write-off" (update acc [stock-item-id warehouse-id] (fnil - 0) quantity)
              "customer-return" (update acc [stock-item-id warehouse-id] (fnil + 0) quantity)
              "transfer" (-> acc (update [stock-item-id from-warehouse-id] (fnil - 0) quantity)
                             (update [stock-item-id to-warehouse-id] (fnil + 0) quantity))))
          {} lines))


(defn- random-operations
  "Operations Ozon stated in full, some before the window or with no effect."
  {:malli/schema [:=> [:cat [:fn #(instance? Random %)]] [:vector :map]]}
  [^Random random]
  (let [pick (fn [& xs] (nth xs (.nextInt random (count xs))))]
    (vec (for [i    (range (+ 1 (.nextInt random 12)))
               :let [m {:sku (pick "100" "101" "200") :quantity (inc (.nextInt random 4)) :occurred-at (pick "2026-11-10T00:00:00Z" "2026-11-20T00:00:00Z" "2026-12-10T00:00:00Z")}
                     from {:from-warehouse (pick "c1:fbo:1" "c1:fbo:2" "c1:fbo:3" "c1:fbo:9")}
                     to (pick "c1:fbo:1" "c1:fbo:2" "c1:fbo:3")
                     id (str "X" i)]
               op   (case (int (.nextInt random 6))
                      0 [(sale id (merge m from))]
                      1 [(sale id (merge m from)) (returned id id (assoc m :occurred-at "2026-12-12T00:00:00Z"))]
                      2 [(supply id (assoc m :to-warehouse to))]
                      3 [(removal id (merge m from {:disposed (pick true false) :to-warehouse "c1:fbs:5"}))]
                      4 [(operation "fbs-posting" id (assoc m :status "delivered" :from-warehouse "c1:fbs:5"))]
                      5 [(sale id (merge m from)) (returned id id (assoc m :status "ReceivedBySeller"))])]
           op))))


(deftest accepting-everything-ends-at-ozon
  ;; The feature's promise, against the real proposals. Enough stock that nothing starts below zero.
  (let [random (Random. 45)]
    (dotimes [round 100]
      (let [operations (random-operations random)
            figures    (for [listing ["red" "red-old" "blue"] warehouse ["1" "2" "3" "9"]] (figure listing warehouse (+ 60 (.nextInt random 9))))
            calculated (calculate figures operations)
            facts      (assoc facts :operations (into {} (map (juxt :source-operation-id identity)) operations))
            place      {moscow "moscow" spb "spb" returns "returned"}
            opened     (into {} (map (fn [[[item at] n]] [[item (place at)] n])) (openings calculated))
            covered    (for [[item at quantity] (covers calculated)] {[item (place at)] quantity [item "returned"] (- quantity)})
            accepted   (apply merge-with + opened (concat covered (keep #(some-> (proposals/proposal facts %) :entry signed) operations)))
            current    (reduce (fn [acc {:keys [external-product-id external-warehouse-id present]}]
                                 (update acc [(if (= "c1:blue" external-product-id) "blue" "red") (case external-warehouse-id "c1:fbo:3" "spb" "c1:fbo:9" "returned" "moscow")]
                                         (fnil + 0) present))
                               {} figures)]
        (is (not-any? #(or (seq (:reasons %)) (some calculation/negative? (:lines %))) (:items calculated)))
        (is (= current (select-keys accepted (keys current))) (str "round " round))))))


(defn- entry-of
  "The operation's pending import entry: line quantity and warehouse, by default those of Tover's `moscow`."
  {:malli/schema [:=> [:cat :map :map [:sequential :map]] :map]}
  [{:keys [source-operation-id]} entry lines]
  (merge {:occurred-at (java.time.Instant/parse "2026-12-01T09:00:00Z") :lines (vec (map-indexed #(merge {:line-id (str source-operation-id "/" (inc %1))} %2) lines))} entry))


(deftest the-members-values-come-first
  (let [effects #(:effects (calculation/effects facts (calculation/stated facts %1 %2)))
        sold    (sale "F1" {:quantity 5})]
    (is (= sold (calculation/stated facts sold nil)) "Ozon's values without an entry")
    (is (= [{:item "red" :place spb :term :sold :quantity 3}] (effects sold (entry-of sold {} [{:stock-item-id "red" :warehouse-id "spb" :quantity 3}]))))
    (is (= [{:item "red" :place moscow :term :sold :quantity 5}] (effects sold (entry-of sold {} [{:stock-item-id "red"}]))) "blank cells keep Ozon's")
    (is (= [] (effects sold (entry-of sold {} [{:stock-item-id "red" :warehouse-id "home" :quantity 5}]))) "a warehouse of no Ozon cluster")
    (is (= [] (effects sold (entry-of sold {} []))) "a line the member removed")
    (testing "a supply's receiving warehouse and quantity"
      (let [sent (supply "S1" {:quantity nil})]
        (is (= [{:item "red" :place moscow :term :supplied :quantity 8}]
               (effects sent (entry-of sent {:kind "transfer" :from-warehouse-id "home" :to-warehouse-id "moscow"} [{:stock-item-id "red" :quantity 8}]))))))
    (testing "an entered time"
      (is (= "2026-11-01T00:00:00Z" (:occurred-at (calculation/stated facts (sale "F2" {:occurred-at nil}) (entry-of (sale "F2" {}) {:occurred-at (java.time.Instant/parse "2026-11-01T00:00:00Z")} [{}])))))
      (is (nil? (:occurred-at (calculation/stated facts (sale "F2" {:occurred-at nil}) (entry-of (sale "F2" {}) {:occurred-at nil} [{}]))))))
    (testing "an accepted record names its lines by item"
      (is (= [{:item "red" :place moscow :term :sold :quantity 4}]
             (effects sold {:record-revision-id "r#1" :occurred-at (java.time.Instant/parse "2026-12-01T09:00:00Z") :lines [{:line-id "r#1-0" :stock-item-id "red" :warehouse-id "moscow" :quantity 4}]}))))))


(deftest an-item-missing-one-fact-of-an-operation-counts-none-of-it
  (let [two (assoc (sale "F1" {}) :lines (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "2"}
                                                                   {:line-key "2" :identifiers [{:type "sku" :value "101"}]}
                                                                   {:line-key "3" :identifiers [{:type "sku" :value "200"}] :quantity "1"}]))
        {:keys [effects reasons]} (calculation/effects facts two)]
    (is (= [{:item "blue" :place moscow :term :sold :quantity 1}] effects) "else completing it would count the known line twice")
    (is (= [{:item "red" :reason "missing quantity" :source "c1:fbo-posting:F1"}] reasons))))


(deftest a-completed-operation-is-added-to-the-stored-calculation
  (let [sent         (supply "S1" {:quantity nil})
        late         (sale "F9" {:occurred-at nil})
        [item]       (:items (calculate [(figure "red" "1" 10)] [(sale "F1" {:quantity 5}) sent late]))
        source       (:source-operation-id sent)
        recalculated (calculation/recalculate (assoc-in item [:lines 0 :line-id] "L") source {:effects [{:item "red" :place moscow :term :supplied :quantity 8}
                                                                                                        {:item "red" :place spb :term :supplied :quantity 1}
                                                                                                        {:item "blue" :place moscow :term :supplied :quantity 2}] :reasons []})]
    (is (= [15 2] [(calculation/opening (first (:lines item))) (count (:reasons item))]))
    (is (= [[moscow 10 5 8 "L"] [spb 0 0 1 nil]] (map (juxt :place :current :sold :supplied :line-id) (:lines recalculated))))
    (is (= [(:source-operation-id late)] (map :source (:reasons recalculated))) "the other reason stays")
    (is (= item (calculation/recalculate item source {:effects [] :reasons [{:item "red" :reason "missing quantity" :source source}]})) "still missing")))
