(ns tover.marketplace.proposals-test
  "Board chapter 45 slice 2 · Propose the imported operation: which source evidence becomes which pending entry,
  resolved through confirmed mappings and candidates, else named after the Ozon listing and warehouse, with the facts
  still missing."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [are deftest is testing]]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.products.candidates :as candidates]
    [tover.marketplace.sync.observations :as observations]))


(def connection "c1")


(def listings
  [{:external-product-id "c1:mug-red" :connection-id connection
    :identifiers         [{:type "product-id" :value "mug-red" :active true} {:type "article" :value "MUG-R" :active true}
                          {:type "sku" :value "100" :role "primary" :active true}]}
   {:external-product-id "c1:mug-blue" :connection-id connection
    :identifiers         (observations/write-json [{:type "product-id" :value "mug-blue" :active true}
                                                   {:type "article" :value "MUG-B" :active true}
                                                   {:type "sku" :value "200" :role "primary" :active true}])}
   {:external-product-id "c1:unmatched" :connection-id connection
    :identifiers         [{:type "sku" :value "300" :active true}]}
   ;; Another account's listing with the same SKU never resolves this connection's lines.
   {:external-product-id "c2:mug-red" :connection-id "c2" :identifiers [{:type "sku" :value "100" :active true}]}])


(def mappings
  {"c1:mug-red"  {:external-product-id "c1:mug-red" :connection-id connection :stock-item-id "red" :state "confirmed" :mapping-revision 1}
   "c1:mug-blue" {:external-product-id "c1:mug-blue" :connection-id connection :stock-item-id "blue" :state "confirmed" :mapping-revision 1}})


(def warehouse-mappings
  {"c1:fbs:3"           {:external-warehouse-id "c1:fbs:3" :connection-id connection :warehouse-type "fbs" :warehouse-id "home" :state "confirmed"}
   "c1:ozon-cluster:7"  {:external-warehouse-id "c1:ozon-cluster:7" :connection-id connection :warehouse-type "ozon-cluster" :warehouse-id "ozon-7" :state "confirmed"}
   "c1:supply-origin:9" {:external-warehouse-id "c1:supply-origin:9" :connection-id connection :warehouse-type "supply-origin" :warehouse-id "home" :state "confirmed"}})


(def handed-over-posting
  {:source-operation-id "c1:fbs-posting:P1" :connection-id connection             :kind           "fbs-posting"          :status         "delivered" :terminal true
   :complete            true :occurred-at                  "2026-11-10T09:00:00Z" :handed-over-at "2026-11-10T09:00:00Z" :from-warehouse "c1:fbs:3"
   :lines               (observations/write-json [{:line-key "1"     :identifiers    [{:type "sku" :value "100"}] :quantity "2"
                                                   :price    "99.90" :price-currency "RUB"}])})


(def fbo-posting
  {:source-operation-id "c1:fbo-posting:F1" :connection-id connection             :kind           "fbo-posting" :status "delivered" :terminal true
   :complete            true :occurred-at                  "2026-11-05T09:00:00Z" :from-warehouse "c1:fbo:7"
   :lines               (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "1"}])})


(def operations
  (into {} (map (juxt :source-operation-id identity)) [handed-over-posting fbo-posting]))


(def facts
  {:connection          {:connection-id connection}
   :products            listings
   :mappings            mappings
   :warehouse-mappings  warehouse-mappings
   ;; Ozon FBO warehouse 7 lies in cluster 7, which Tover holds as ozon-7.
   :external-warehouses {"c1:fbo:7" {:external-warehouse-id "c1:fbo:7"          :connection-id connection :source-id "7" :warehouse-type "fbo"
                                     :cluster-id            "c1:ozon-cluster:7"}}
   :operations          operations
   :currency            "RUB"})


(defn- proposal
  {:malli/schema [:function [:=> [:cat :map] :any] [:=> [:cat :map :map] :any]]}
  ([op] (proposal facts op))
  ([facts op] (proposals/proposal facts op)))


(defn- one-line
  {:malli/schema [:=> [:cat :map] :string]}
  [line]
  (observations/write-json [(merge {:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "1"} line)]))


(defn- return
  {:malli/schema [:=> [:cat :map] :map]}
  [m]
  (merge {:source-operation-id "c1:return:R1"         :connection-id connection :kind "return" :terminal true :complete false
          :occurred-at         "2026-11-12T10:00:00Z" :missing       (observations/write-json ["receiving warehouse"])
          :lines               (one-line {})}
         m))


(def fbo-return
  (return {:status "ReturnedToOzon" :return-schema "fbo" :related-operation "c1:fbo-posting:F1"}))


(def fbs-return
  (return {:source-operation-id "c1:return:R2" :status "ReturnedToOzon" :return-schema "fbs" :related-operation "c1:fbs-posting:P1"}))


(def rfbs-return
  (return {:source-operation-id "c1:rfbs-return:R3" :kind "rfbs-return" :status "ReceivedBySeller" :related-operation "c1:fbs-posting:P1"
           :occurred-at         nil :missing              (observations/write-json ["actual time" "line quantity" "receiving warehouse"])
           :lines               (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}]}])}))


(def supply
  {:source-operation-id "c1:supply:S1" :connection-id connection :kind "supply" :status "COMPLETED" :terminal true :complete false
   :missing             (observations/write-json ["actual time"]) :from-warehouse "c1:supply-origin:9" :to-warehouse "c1:fbo:7"
   :lines               (observations/write-json [{:line-key  "1"        :identifiers [{:type "sku" :value "100"}] :quantity "5"
                                                   :warehouse "c1:fbo:7"}])})


(defn- removal
  {:malli/schema [:=> [:cat :boolean] :map]}
  [disposed]
  {:source-operation-id (str "c1:removal:from-stock/7/" (if disposed "disposed" "given")) :connection-id connection :kind "removal"
   :status              "completed" :terminal true :complete false :disposed disposed :occurred-at "2026-11-15T00:00:00Z"
   :missing             (observations/write-json ["warehouse"]) :lines (one-line {:quantity "4"})})


(def removal-given-out (removal false))
(def removal-disposed (removal true))


(def cancelled-before-handover
  (merge handed-over-posting {:source-operation-id "c1:fbs-posting:P9" :status "cancelled" :occurred-at nil :handed-over-at nil}))


(deftest a-virtual-warehouse-moves-nothing
  ;; Board 17, 2026-12-22: rFBS warehouses for self-buyouts; no unit moves.
  (let [virtual (assoc-in facts [:warehouse-mappings "c1:fbs:3"] {:external-warehouse-id "c1:fbs:3" :connection-id connection
                                                                  :warehouse-type        "fbs"      :state         "virtual"})]
    (is (nil? (proposal virtual handed-over-posting)) "a sale from it")
    (is (nil? (proposal virtual fbs-return)) "a return of such a sale")
    (is (nil? (proposal virtual rfbs-return)))
    (is (= "customer-return" (get-in (proposal virtual fbo-return) [:entry :kind])) "an FBO return is real")
    (testing "the received FBO return no longer goes to the virtual warehouse"
      (is (nil? (get-in (proposal virtual (assoc fbo-return :status "ReceivedBySeller")) [:entry :lines 0 :warehouse-id]))))))


(deftest removals-from-ozon-stock
  ;; Board 45, 2026-12-22: proposed at once; from the Ozon warehouse Ozon names, to the seller's warehouse.
  (let [placed (assoc-in facts [:external-warehouses "c1:fbo:7" :name] "СОФЬИНО_РФЦ")
        moving (assoc removal-given-out :status "В пути" :terminal false :occurred-at nil :return-place "СОФЬИНО_РФЦ"
                      :stock-type "Брак, доступный к вывозу со стока"
                      :missing (observations/write-json ["actual time" "warehouse"]))
        p      (proposal placed moving)]
    (is (= ["transfer" "ozon-7" "home" ["actual time"]]
           [(get-in p [:entry :kind]) (get-in p [:entry :from-warehouse-id]) (get-in p [:entry :to-warehouse-id]) (:missing p)])
        "on its way: proposed, the time missing")
    (is (= ["Ozon stock type: Брак, доступный к вывозу со стока"] (:findings p)))
    (testing "no seller warehouse: the default one, prefilled"
      (let [p (proposal (-> placed (update :warehouse-mappings dissoc "c1:fbs:3") (assoc :default-warehouse-id "main")) moving)]
        (is (= ["main" {"to-warehouse" {:origin "default" :warehouse-id "main"}}] [(get-in p [:entry :to-warehouse-id]) (:prefilled p)]))))
    (testing "an unknown place: the warehouse is missing"
      (is (= ["actual time" "warehouse"] (:missing (proposal facts moving)))))))


(deftest kind-by-evidence
  (are [op kind] (= kind (get-in (proposal op) [:entry :kind]))
    handed-over-posting "sale" fbo-return "customer-return"
    fbs-return "customer-return" rfbs-return "customer-return"
    supply "transfer" removal-given-out "transfer"
    removal-disposed "write-off" cancelled-before-handover nil)
  (testing "nothing for a return only initiated or a status update"
    (is (nil? (proposal (return {:status "OnSellerApproval" :terminal false :return-schema "fbs"}))))
    (is (nil? (proposal (assoc handed-over-posting :status "awaiting_packaging" :terminal false :occurred-at nil :handed-over-at nil))))
    (is (nil? (proposal (assoc supply :status "IN_TRANSIT" :terminal false))))
    (is (nil? (proposal (assoc removal-given-out :status "Отменено" :occurred-at nil))) "a cancelled removal"))
  (testing "a cancelled posting that was handed over stays a Sale: only a receipt puts stock back"
    (is (= "sale" (get-in (proposal (assoc handed-over-posting :status "cancelled")) [:entry :kind])))))


(deftest sale-from-the-mapped-warehouse-at-the-handover-time
  (is (= {:entry    {:kind  "sale" :occurred-at "2026-11-10T09:00:00Z"
                     :lines [{:line-id "c1:fbs-posting:P1/1" :stock-item-id "red" :quantity 2 :warehouse-id "home" :unit-price "99.90"}]}
          :missing  []
          :findings []}
         (proposal handed-over-posting))))


(deftest fbs-return-prefills-the-postings-warehouse
  (let [{:keys [entry missing]} (proposal fbs-return)]
    (is (= ["home"] (map :warehouse-id (:lines entry))))
    (is (= [] missing) "still missing nothing else")))


(deftest fbo-return-received-by-ozon
  (let [places #(map (juxt :warehouse-id :warehouse-name) (get-in % [:entry :lines]))]
    (testing "an FBO return received by Ozon goes to the returns warehouse, not to the cluster it was sold from"
      (let [{:keys [entry missing] :as proposed} (proposal fbo-return)]
        (is (= "customer-return" (:kind entry)))
        (is (= [[nil "Ozon · Возвраты"]] (places proposed)))
        (is (= [] missing))
        (is (= "c1:ozon-returns:returns" (get-in (proposals/line-links facts fbo-return) ["1" :external-warehouse-id])))))
    (is (= [[nil "Ozon · Возвраты"]] (places (proposal (dissoc fbo-return :return-schema)))) "its posting tells the scheme when Ozon does not")
    (is (= [[nil "Ozon · Возвраты"]] (places (proposal (assoc fbo-return :related-operation "c1:fbo-posting:old")))) "its sale is older than the first window")
    (let [linked {:external-warehouse-id "c1:ozon-returns:returns" :connection-id connection :warehouse-type "ozon-returns" :warehouse-id "returned" :state "confirmed"}]
      (is (= [["returned" nil]] (places (proposal (assoc-in facts [:warehouse-mappings "c1:ozon-returns:returns"] linked) fbo-return))))
      (is (= [["returned" nil]] (places (proposal (assoc facts :cluster-warehouses (proposals/cluster-warehouses [(assoc linked :external-warehouse-id "c2:ozon-returns:returns")]))
                                                  fbo-return)))
          "another store's returns warehouse is the workspace's"))))


(deftest fbo-return-received-by-the-seller
  (let [received (assoc fbo-return :status "ReceivedBySeller")]
    (testing "the connection's only mapped seller warehouse"
      (is (= ["home"] (map :warehouse-id (get-in (proposal received) [:entry :lines])))))
    (testing "two mapped seller warehouses: blank, the receiving warehouse still missing"
      (let [facts                   (assoc-in facts [:warehouse-mappings "c1:fbs:4"]
                                              {:external-warehouse-id "c1:fbs:4" :connection-id connection :warehouse-type "rfbs" :warehouse-id "shop" :state "confirmed"})
            {:keys [entry missing]} (proposal facts received)]
        (is (= [nil] (map :warehouse-id (:lines entry))))
        (is (= ["receiving warehouse"] missing))))))


(deftest return-of-an-unknown-posting-is-blank
  (let [{:keys [entry missing]} (proposal (assoc fbs-return :related-operation "c1:fbs-posting:unknown"))]
    (is (= [nil] (map :warehouse-id (:lines entry))))
    (is (= ["receiving warehouse"] missing))))


(deftest rfbs-return-lists-its-missing-facts
  (let [{:keys [entry missing]} (proposal rfbs-return)]
    (is (= [{:line-id "c1:rfbs-return:R3/1" :stock-item-id "red"}] (:lines entry)))
    (is (= ["actual time" "line quantity" "receiving warehouse"] missing))))


(deftest supply-is-a-transfer-between-the-mapped-warehouses
  (is (= {:entry    {:kind  "transfer" :from-warehouse-id "home" :to-warehouse-id "ozon-7"
                     :lines [{:line-id "c1:supply:S1/1" :stock-item-id "red" :quantity 5}]}
          :missing  ["actual time"]
          :findings []}
         (proposal supply))))


(deftest disposed-reason
  (is (= "Disposed by Ozon" (get-in (proposal removal-disposed) [:entry :reason])))
  (is (nil? (get-in (proposal removal-given-out) [:entry :reason]))))


(deftest price-only-in-the-workspace-currency
  (is (= ["99.90"] (map :unit-price (get-in (proposal handed-over-posting) [:entry :lines]))))
  (is (= [nil] (map :unit-price (get-in (proposal (assoc facts :currency "EUR") handed-over-posting) [:entry :lines]))))
  (is (= [nil] (map :unit-price (get-in (proposal (assoc handed-over-posting :lines (one-line {:price "99.90"}))) [:entry :lines])))
      "a price without its currency")
  (is (= [nil] (map :unit-price (get-in (proposal (assoc supply :lines (one-line {:price "99.90" :price-currency "RUB" :quantity "5"})))
                                        [:entry :lines])))
      "only a Sale and a Customer return carry a price"))


(defn- lines
  {:malli/schema [:=> [:cat :string] :any]}
  [text]
  (proposals/resolve-lines facts (assoc handed-over-posting :lines (one-line {:quantity text}))))


(deftest quantities-stay-whole
  (are [text quantity] (= quantity (:quantity (first (lines text))))
    "3" 3 "1.5" nil "0" nil "10000000000" nil "-1" nil "abc" nil "4.0" nil "+5" nil "1e3" nil " 7 " 7)
  (testing "a quantity that is not whole is a missing fact, never truncated"
    (is (= ["line quantity"] (:missing (proposal (assoc handed-over-posting :lines (one-line {:quantity "1.5"}))))))))


(deftest one-item-on-two-lines
  (let [op    (assoc handed-over-posting
                     :lines (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value "100"}] :quantity "2"}
                                                      {:line-key  "2"  :identifiers [{:type "article" :value "MUG-R"}] :quantity "3"
                                                       :duplicate true}]))
        lines (get-in (proposal op) [:entry :lines])]
    (is (= ["c1:fbs-posting:P1/1" "c1:fbs-posting:P1/2"] (map :line-id lines)))
    (is (= ["red" "red"] (map :stock-item-id lines)))
    (is (= 5 (reduce + (map :quantity lines))) "the balance falls by their sum")))


(deftest an-unknown-listing-is-named-by-its-article
  (letfn [(line [identifiers]
            (select-keys (first (proposals/resolve-lines facts (assoc handed-over-posting :lines (one-line {:identifiers identifiers}))))
                         [:product-name :article]))]
    (testing "Round 2 · a line Tover has no listing for shows the Ozon article, not the SKU"
      (is (= {:product-name "Берет_черный_57" :article "Берет_черный_57"}
             (line [{:type "sku" :value "643080513"} {:type "article" :value "Берет_черный_57"} {:type "product-id" :value "777"}]))))
    (is (= {:product-name "643080513"} (line [{:type "sku" :value "643080513"}])) "only a SKU: the SKU")))


(deftest listing-fields-keep-usable-barcodes
  (is (= ["4600000000011" "4600000000028"]
         (:barcodes (proposals/listing-fields {:identifiers [{:type "barcode" :value "4600000000011"} {:type "barcode" :value "0000"}
                                                             {:type "barcode" :value "4600000000028"}]})))
      "Review fix · each usable barcode on its own, an all-zero one left out"))


(deftest listing-resolution
  (letfn [(resolved [identifiers]
            (:external-product-id (first (proposals/resolve-lines facts (assoc handed-over-posting :lines (one-line {:identifiers identifiers}))))))]
    (is (= "c1:mug-red" (resolved [{:type "sku" :value "100"}])) "within the connection")
    (is (= "c1:mug-blue" (resolved [{:type "sku" :value "200"} {:type "article" :value "MUG-R"}])) "SKU first")
    (is (= "c1:mug-blue" (resolved [{:type "sku" :value "999"} {:type "product-id" :value "mug-blue"} {:type "article" :value "MUG-R"}]))
        "then product id")
    (is (= "c1:mug-red" (resolved [{:type "article" :value "MUG-R"}])) "then article")
    (is (nil? (resolved [{:type "sku" :value "999"}])))
    (testing "two listings for one identifier resolve to none"
      (let [facts (update facts :products conj {:external-product-id "c1:mug-red-2" :connection-id connection
                                                :identifiers         [{:type "sku" :value "100" :active true}]})]
        (is (nil? (:external-product-id (first (proposals/resolve-lines facts handed-over-posting)))))))
    (testing "an inactive binding resolves nothing"
      (let [facts (assoc facts :products [{:external-product-id "c1:mug-red" :connection-id connection
                                           :identifiers         [{:type "sku" :value "100" :active false}]}])]
        (is (nil? (:external-product-id (first (proposals/resolve-lines facts handed-over-posting)))))))))


(deftest not-resolvable-lines-are-named
  (testing "a line without a confirmed match names its listing"
    (is (= [{:line-id "c1:fbs-posting:P1/1" :product-name "300" :unit "pcs" :quantity 1 :warehouse-id "home"}]
           (get-in (proposal (assoc handed-over-posting :lines (one-line {:identifiers [{:type "sku" :value "300"}]}))) [:entry :lines]))
        "a listing without a name or article is named by its source id, else the line's identifier")
    (is (nil? (get-in (proposal (assoc-in facts [:mappings "c1:mug-red" :state] "suspended") handed-over-posting) [:entry :lines 0 :stock-item-id])))
    (is (= "c1:mug-red" (:external-product-id (first (proposals/resolve-lines (assoc-in facts [:mappings "c1:mug-red" :state] "suspended")
                                                                              handed-over-posting))))
        "the listing still resolves; its item does not"))
  (testing "a stated warehouse without a confirmed match is named"
    (is (= [{:warehouse-name "5"}] (map #(select-keys % [:warehouse-id :warehouse-name])
                                        (get-in (proposal (assoc handed-over-posting :from-warehouse "c1:fbs:5")) [:entry :lines]))))
    (is (= "3" (get-in (proposal (assoc-in facts [:warehouse-mappings "c1:fbs:3" :state] "removed") handed-over-posting)
                       [:entry :lines 0 :warehouse-name])))))


(deftest supply-to-an-unmatched-drop-off
  (let [{:keys [entry]} (proposal (update facts :warehouse-mappings dissoc "c1:supply-origin:9") supply)]
    (is (= ["9" nil "ozon-7"] ((juxt :from-warehouse-name :from-warehouse-id :to-warehouse-id) entry)))))


(deftest compensated-return-is-proposed-with-the-finding
  (let [compensated              (return {:status            "OnSellerApproval"  :terminal false :return-schema "fbs" :compensated true
                                          :related-operation "c1:fbs-posting:P1"})
        {:keys [entry findings]} (proposal compensated)]
    (is (= "customer-return" (:kind entry)))
    (is (= ["Compensated by Ozon"] findings) "a member accepts it or sets it aside"))
  (is (= [] (:findings (proposal fbs-return)))))


(deftest returns-without-effect
  (testing "rejected, utilized and every cancelled status: no effect, compensated or not"
    (are [status] (nil? (proposal (return {:status status :return-schema "fbs" :related-operation "c1:fbs-posting:P1"})))
      "Rejected" "Utilized" "CancelledByBuyer" "cancelled_by_seller")
    (is (nil? (proposal (return {:status "Utilized" :compensated true :return-schema "fbs"})))))
  (testing "another finished status without a receipt: a pending Customer return, its missing fact listed"
    (let [{:keys [entry missing]} (proposal (return {:status "MoneyReturned" :return-schema "fbs"}))]
      (is (= "customer-return" (:kind entry)))
      (is (= ["receiving warehouse"] missing)))))


(deftest posting-without-handover-time
  (testing "a delivered posting without a handover date, mapped: a Sale missing the actual time"
    (let [{:keys [entry missing]} (proposal (assoc handed-over-posting :occurred-at nil :handed-over-at nil :complete false
                                                   :missing (observations/write-json ["actual time"])))]
      (is (= "sale" (:kind entry)))
      (is (nil? (:occurred-at entry)))
      (is (= ["actual time"] missing)))))


(deftest no-baseline-still-proposed
  (testing "an operation older than any baseline, or without one, is proposed"
    (is (= "sale" (get-in (proposal (assoc handed-over-posting :occurred-at "2026-10-30T09:00:00Z")) [:entry :kind])))
    (is (= "transfer" (get-in (proposal facts supply) [:entry :kind])))))


(deftest nothing-matched-yet
  (testing "340 postings naming 12 unmatched listings: 340 entries, each line named after its listing"
    (let [listings (for [n (range 12)] {:external-product-id (str "c1:l" n) :connection-id connection :source-id (str "9" n)
                                        :name                (str "Listing " n)
                                        :identifiers         [{:type "sku" :value (str "9" n) :active true}]})
          postings (for [n (range 340)]
                     (assoc handed-over-posting :source-operation-id (str "c1:fbs-posting:N" n)
                            :lines (one-line {:identifiers [{:type "sku" :value (str "9" (mod n 12))}]})))
          found    (map (partial proposal (update facts :products into listings)) postings)]
      (is (= 340 (count (filter some? found))))
      (is (= 12 (count (distinct (map (comp :product-name first :lines :entry) found))))))))


;; Marketplace 7 · every unfinished operation is a preview row


(def tee
  {:external-product-id "c1:tee" :connection-id connection :source-id "tee-src" :name "Футболка M"
   :identifiers         [{:type "sku" :value "400" :active true} {:type "article" :value "T-100" :active true}
                         {:type "barcode" :value "4600000000017" :active true}]})


(def tee-sale
  (assoc handed-over-posting :source-operation-id "c1:fbs-posting:T1" :lines (one-line {:identifiers [{:type "sku" :value "400"}]})))


(def catalogue
  {:products [{:product-id "mug" :name "Mug" :status "active"}] :stock-items [] :barcodes [] :definitions []})


(deftest unmapped-listing-proposes-named-line
  (let [facts (-> facts (update :products conj tee) (assoc :guard-facts catalogue))
        line  (first (get-in (proposal facts tee-sale) [:entry :lines]))]
    (is (= {:line-id  "c1:fbs-posting:T1/1" :product-name "Футболка M" :article  "T-100"
            :barcodes ["4600000000017"]     :unit         "pcs"        :quantity 1       :warehouse-id "home"}
           line))
    (is (not (contains? line :stock-item-id)))))


(deftest listings-of-one-name-are-products-of-their-own
  ;; Board 17, 2026-12-22, the seller's choice: four Ozon listings named alike were accepted as one item; each is a
  ;; product named after its article, as in the seller's catalogue.
  (let [listing (fn [id article] {:external-product-id (str "c1:" id) :connection-id connection :name "Снегоуборщик LOBOTi"
                                  :identifiers         [{:type "article" :value article :active true} {:type "sku" :value id :active true}]})
        sale    (fn [sku] (assoc handed-over-posting :source-operation-id (str "c1:fbs-posting:" sku)
                                 :lines (one-line {:identifiers [{:type "sku" :value sku}]})))
        facts   (update facts :products into [(listing "501" "MN+93 желтый") (listing "502" "MN+94 синий")])]
    (is (= [["MN+93 желтый" "MN+93 желтый" nil] ["MN+94 синий" "MN+94 синий" nil]]
           (for [sku ["501" "502"]] ((juxt :product-name :article :variant-label) (first (get-in (proposal facts (sale sku)) [:entry :lines]))))))))


(deftest unique-candidate-fills-item
  (let [catalogue (-> catalogue
                      (update :products conj {:product-id "tee" :name "T-shirt" :status "active"})
                      (assoc :stock-items [{:stock-item-id "tee-m" :product-id "tee" :unit "pcs" :condition "regular" :status "active"}]
                             :barcodes [{:stock-item-id "tee-m" :barcode "4600000000017"}]))
        facts     (-> facts (update :products conj tee) (assoc :guard-facts catalogue))]
    (is (= [{:line-id "c1:fbs-posting:T1/1" :stock-item-id "tee-m" :quantity 1 :warehouse-id "home"}]
           (get-in (proposal facts tee-sale) [:entry :lines])))))


(deftest unmapped-warehouse-proposes-name
  (let [facts (assoc facts :external-warehouses {"c1:fbs:9" {:external-warehouse-id "c1:fbs:9"  :connection-id  connection :source-id "9"
                                                             :name                  "Хоругвино" :warehouse-type "fbs"}})
        op    (assoc fbo-posting :from-warehouse "c1:fbs:9")]
    (is (= [{:line-id "c1:fbo-posting:F1/1" :stock-item-id "red" :quantity 1 :warehouse-name "Хоругвино"}]
           (get-in (proposal facts op) [:entry :lines])))))


(deftest changed-listing-finding
  (let [item      {:stock-item-id "red" :product-id "mug" :variant-label "red" :unit "pcs" :condition "regular" :status "active"}
        listing   (assoc (first listings) :unit-and-pack "1")
        basis     (candidates/identity-basis listing [] item)
        catalogue (assoc catalogue :stock-items [item])
        facts     (-> facts
                      (assoc :guard-facts catalogue)
                      (assoc-in [:mappings "c1:mug-red" :identity-basis] (observations/write-json basis))
                      (assoc :products (assoc listings 0 (assoc listing :unit-and-pack "2"))))]
    (is (= [] (:findings (proposal (assoc-in facts [:products 0 :unit-and-pack] "1") handed-over-posting))) "unchanged: no finding")
    (let [{:keys [entry findings]} (proposal facts handed-over-posting)]
      (is (= ["red"] (map :stock-item-id (:lines entry))) "the confirmed mapping is still used")
      (is (= ["Ozon listing changed: listing-identity-changed 1 → 2"] findings))
      (is (every? #(str/starts-with? % "Ozon listing changed") findings)))))


(deftest supplies-are-proposed-only-when-completed
  (doseq [status ["DATA_FILLING" "READY_TO_SUPPLY" "IN_TRANSIT" "ACCEPTANCE_AT_STORAGE_WAREHOUSE" "CANCELLED" "REJECTED_AT_SUPPLY_WAREHOUSE"]]
    (is (nil? (proposal (assoc supply :status status))) status))
  (doseq [status ["COMPLETED" "REPORTS_CONFIRMATION_AWAITING" "REPORT_REJECTED"]]
    (is (= "transfer" (get-in (proposal (assoc supply :status status)) [:entry :kind])) status)))


(declare supply-lines)


(deftest a-supply-with-a-rejected-report-counts-what-ozon-accepted
  (let [disputed (assoc supply :status "REPORT_REJECTED" :terminal false :occurred-at "2026-12-02T08:00:00Z" :missing nil :lines (supply-lines [["100" 96 92]]))]
    (is (= ["2026-12-02T08:00:00Z" [92]] ((juxt :occurred-at #(map :quantity (:lines %))) (:entry (proposal disputed)))))
    (is (= [4] (map :quantity (get-in (proposal (proposals/shortage-operation disputed)) [:entry :lines]))) "like a completed one")))


(defn- supply-lines
  {:malli/schema [:=> [:cat [:sequential :any]] :string]}
  [pairs]
  (observations/write-json (vec (map-indexed (fn [i [sku declared approved]]
                                               {:line-key          (str (inc i))  :identifiers       [{:type "sku" :value sku}] :quantity  (str approved)
                                                :declared-quantity (str declared) :approved-quantity (str approved)             :warehouse "c1:fbo:7"})
                                             pairs))))


(deftest a-supply-without-its-source-takes-the-last-one
  (let [sourceless (dissoc supply :from-warehouse)
        facts      (update facts :warehouse-mappings dissoc "c1:fbs:3")]
    (is (= "home" (get-in (proposal supply) [:entry :from-warehouse-id])) "Ozon's seller warehouse when stated")
    (is (= "back" (get-in (proposal (assoc facts :supply-origin "back") sourceless) [:entry :from-warehouse-id]))
        "else the latest accepted supply's source")
    (let [p (proposal facts sourceless)]
      (is (nil? (get-in p [:entry :from-warehouse-id])))
      (is (some #{"warehouse"} (:missing p)) "else empty and missing"))
    (testing "the latest accepted supply of the connection"
      (let [acceptances {"c1:supply:S1" {:record-id "r1"} "c1:supply:S2"      {:record-id "r2"} "c1:supply:S2/shortage" {:record-id "r3"}
                         "c2:supply:S9" {:record-id "r9"} "c1:fbo-posting:F1" {:record-id "r4"}}
            records     [{:record-id "r1" :occurred-at "2026-11-01T00:00:00Z" :from-warehouse-id "old"}
                         {:record-id "r2" :occurred-at "2026-11-02T00:00:00Z" :from-warehouse-id "new"}
                         {:record-id "r9" :occurred-at "2026-11-09T00:00:00Z" :from-warehouse-id "other"}
                         {:record-id "r4" :occurred-at "2026-11-09T00:00:00Z"}]]
        (is (= "new" (proposals/supply-origin acceptances records connection)))
        (is (nil? (proposals/supply-origin {} records connection)))))))


(deftest a-supply-ozon-took-none-of-moves-nothing
  ;; Board 45, 2026-12-22: two supplies of 120 Ozon counted none of came back to the seller as removals from supplies.
  (let [empty-supply (assoc supply :lines (supply-lines [["100" 120 0] ["200" 10 0]]))]
    (is (nil? (proposal empty-supply)) "no transfer of nothing")
    (is (nil? (proposals/shortage-operation empty-supply)) "and no write-off: the units never left the seller")))


(deftest partly-arrived-supply-drops-zero-lines
  (let [partial-supply (assoc supply :lines (supply-lines [["100" 20 20] ["200" 10 0]]))
        p              (proposal partial-supply)]
    (is (= [["c1:supply:S1/1" 20]] (map (juxt :line-id :quantity) (get-in p [:entry :lines]))))
    (is (not (some #{"line quantity"} (:missing p))) "a line Ozon counted none of is no missing quantity")
    (is (= ["200"] (map #(-> % :identifiers first :value)
                        (observations/read-json (:lines (proposals/shortage-operation partial-supply))))))))


(deftest surplus-moves-the-counted-quantity
  (let [over (assoc supply :lines (supply-lines [["100" 16 17]]))]
    (is (= [17] (map :quantity (get-in (proposal over) [:entry :lines]))))
    (is (nil? (proposals/shortage-operation over)))))


(deftest prefilled-warehouses-are-marked-with-their-origin
  (let [sourceless (dissoc supply :from-warehouse)
        seller     facts
        facts      (update facts :warehouse-mappings dissoc "c1:fbs:3")]
    (testing "the seller's only warehouse comes first"
      (let [p (proposal (assoc seller :supply-origin "back" :default-warehouse-id "main") sourceless)]
        (is (= "home" (get-in p [:entry :from-warehouse-id])))
        (is (= {"from-warehouse" {:origin "seller" :warehouse-id "home"}} (:prefilled p)))))
    (testing "a warehouse Ozon states is not prefilled"
      (is (nil? (:prefilled (proposal (assoc facts :default-warehouse-id "main") supply)))))
    (testing "the latest accepted supply's source beats the default"
      (let [p (proposal (assoc facts :supply-origin "back" :default-warehouse-id "main") sourceless)]
        (is (= "back" (get-in p [:entry :from-warehouse-id])))
        (is (= {"from-warehouse" {:origin "last-supply" :warehouse-id "back"}} (:prefilled p)))))
    (testing "else the workspace default warehouse"
      (let [p (proposal (assoc facts :default-warehouse-id "main") sourceless)]
        (is (= "main" (get-in p [:entry :from-warehouse-id])))
        (is (= {"from-warehouse" {:origin "default" :warehouse-id "main"}} (:prefilled p)))
        (is (not (some #{"warehouse"} (:missing p))))))
    (testing "a shortage writes off at the prefilled source, marked"
      (let [shortage (proposals/shortage-operation (assoc sourceless :lines (supply-lines [["100" 5 4]])))
            p        (proposal (assoc facts :default-warehouse-id "main") shortage)]
        (is (= ["main"] (map :warehouse-id (get-in p [:entry :lines]))))
        (is (= {"warehouse" {:origin "default" :warehouse-id "main"}} (:prefilled p)))))
    (testing "no default leaves it missing"
      (let [p (proposal facts sourceless)]
        (is (nil? (:prefilled p)))
        (is (some #{"warehouse"} (:missing p)))))))


(deftest seller-received-return-without-one-seller-warehouse-takes-the-default
  (let [received (assoc fbo-return :status "ReceivedBySeller")
        facts (-> facts
                  (assoc :default-warehouse-id "main")
                  (assoc-in [:warehouse-mappings "c1:fbs:4"]
                            {:external-warehouse-id "c1:fbs:4" :connection-id connection :warehouse-type "rfbs" :warehouse-id "shop" :state "confirmed"}))
        {:keys [entry missing prefilled]} (proposal facts received)]
    (is (= ["main"] (map :warehouse-id (:lines entry))))
    (is (= {"warehouse" {:origin "default" :warehouse-id "main"}} prefilled))
    (is (not (some #{"receiving warehouse"} missing))))
  (is (nil? (:prefilled (proposal (assoc facts :default-warehouse-id "main") (assoc fbo-return :status "ReceivedBySeller"))))
      "the connection's only seller warehouse is no prefill"))


(deftest a-short-supply-proposes-a-write-off
  (let [short-supply (assoc supply :occurred-at "2026-11-20T08:00:00Z" :lines (supply-lines [["100" 25 24] ["200" 10 10]]))
        shortage     (proposals/shortage-operation short-supply)
        p            (proposal shortage)]
    (is (= [24 10] (map :quantity (get-in (proposal short-supply) [:entry :lines]))) "the transfer moves what Ozon counted")
    (is (= "c1:supply:S1/shortage" (:source-operation-id shortage)))
    (is (= "write-off" (get-in p [:entry :kind])))
    (is (= "shortage at Ozon acceptance" (get-in p [:entry :reason])))
    (is (= "2026-11-20T08:00:00Z" (get-in p [:entry :occurred-at])))
    (is (= [{:line-id "c1:supply:S1/shortage/1" :stock-item-id "red" :quantity 1 :warehouse-id "home"}]
           (map #(select-keys % [:line-id :stock-item-id :quantity :warehouse-id]) (get-in p [:entry :lines]))))
    (is (empty? (:missing p)))
    (is (nil? (proposals/shortage-operation (assoc supply :lines (supply-lines [["100" 25 25] ["200" 10 10]])))) "all matched: none")
    (is (nil? (proposals/shortage-operation (assoc supply :lines (supply-lines [["100" 25 26]])))) "a surplus: none")
    (is (nil? (proposals/shortage-operation (assoc short-supply :status "IN_TRANSIT"))) "not completed: none")
    (is (= ["c1:supply:S1" "c1:supply:S1/shortage"] (sort (keys (proposals/with-shortages {"c1:supply:S1" short-supply})))))))


;; Board 45 · Place Ozon operations in clusters


(def spb-externals
  {"c1:ozon-cluster:4007" {:external-warehouse-id "c1:ozon-cluster:4007"  :connection-id  connection     :source-id "4007"
                           :name                  "Санкт-Петербург и СЗО" :warehouse-type "ozon-cluster"}
   "c1:fbo:1020001"       {:external-warehouse-id "c1:fbo:1020001" :connection-id  connection :source-id  "1020001"
                           :name                  "СПБ_ШУШАРЫ_РФЦ" :warehouse-type "fbo"      :cluster-id "c1:ozon-cluster:4007"}})


(def spb-sale (assoc fbo-posting :from-warehouse "c1:fbo:1020001"))


(deftest an-fbo-sale-leaves-from-its-cluster
  (let [facts (-> facts
                  (update :external-warehouses merge spb-externals)
                  (assoc-in [:warehouse-mappings "c1:ozon-cluster:4007"]
                            {:external-warehouse-id "c1:ozon-cluster:4007" :connection-id connection  :warehouse-type "ozon-cluster"
                             :warehouse-id          "w-spb"                :state         "confirmed"}))]
    (is (= "c1:ozon-cluster:4007" (proposals/cluster-of facts "c1:fbo:1020001")))
    (is (= [{:line-id "c1:fbo-posting:F1/1" :stock-item-id "red" :quantity 1 :warehouse-id "w-spb"}]
           (get-in (proposal facts spb-sale) [:entry :lines])))
    (is (= {"1" {:external-product-id "c1:mug-red" :external-warehouse-id "c1:ozon-cluster:4007"}}
           (proposals/line-links facts spb-sale))
        "acceptance links the cluster, never the warehouse")))


(def returns-facts
  "Clusters 7 (ПУШКИНО_1_РФЦ, linked to ozon-7) and 4007 (two warehouses), and a warehouse in no cluster."
  (update facts :external-warehouses merge spb-externals
          (into {} (for [[id name cluster] [["7" "ПУШКИНО_1_РФЦ" "7"] ["31" "РОСТОВ-НА-ДОНУ_РФЦ" "4007"] ["32" "КАЗАНЬ_РФЦ_НОВЫЙ" "4007"]
                                            ["33" "ДВОЙНОЙ_РФЦ" "7"] ["34" "ДВОЙНОЙ РФЦ" "4007"] ["35" "ПВЗ_РФЦ" nil]]]
                     [(str "c1:fbo:" id) (cond-> {:external-warehouse-id (str "c1:fbo:" id) :connection-id connection :source-id id :warehouse-type "fbo" :name name}
                                           cluster (assoc :cluster-id (str "c1:ozon-cluster:" cluster)))]))))


(deftest a-return-arrives-where-ozon-put-it
  (let [placed #(-> (proposal returns-facts (cond-> fbo-return % (assoc :return-place %))) (get-in [:entry :lines]) first ((juxt :warehouse-id :warehouse-name)))
        spb    [nil "Ozon · Санкт-Петербург и СЗО"]
        kept   [nil "Ozon · Возвраты"]]
    (are [place expected] (= expected (placed place))
      "ПУШКИНО_1_РФЦ" ["ozon-7" nil]
      "РОСТОВ-НА-ДОНУ_ВОЗВРАТЫ_РФЦ" spb
      "КАЗАНЬ_РФЦ_НОВЫЙ_ВОЗВРАТЫ" spb
      "КАЗАНЬ_РФЦ _ВОЗВРАТЫ" kept
      "ДВОЙНОЙ_РФЦ" kept
      "ПВЗ_РФЦ" kept
      "Пункт выдачи Ozon" kept
      nil kept)
    (is (= "c1:ozon-cluster:4007" (get-in (proposals/line-links returns-facts (assoc fbo-return :return-place "КАЗАНЬ_РФЦ_НОВЫЙ_ВОЗВРАТЫ")) ["1" :external-warehouse-id])))
    (is (= ["home"] (map :warehouse-id (get-in (proposal returns-facts (assoc fbo-return :status "ReceivedBySeller" :return-place "ПУШКИНО_1_РФЦ")) [:entry :lines])))
        "received by the seller")))


(deftest an-undated-cancelled-order-that-came-back-is-a-move
  (let [cancelled (assoc fbo-posting :status "cancelled" :occurred-at nil)
        facts     (assoc-in returns-facts [:operations "c1:fbo-posting:F1"] cancelled)
        came-back #(proposal facts (cond-> fbo-return % (assoc :return-place %)))]
    (is (nil? (proposal facts cancelled)) "nothing says the order left")
    (testing "to another cluster, at the receipt"
      (is (= {:entry    {:kind  "transfer" :occurred-at "2026-11-12T10:00:00Z" :from-warehouse-id "ozon-7" :to-warehouse-name "Ozon · Санкт-Петербург и СЗО"
                         :lines [{:line-id "c1:return:R1/1" :stock-item-id "red" :quantity 1}]}
              :missing  []
              :findings []}
             (came-back "КАЗАНЬ_РФЦ_НОВЫЙ_ВОЗВРАТЫ"))))
    (testing "to an unnamed place"
      (is (= "Ozon · Возвраты" (get-in (came-back nil) [:entry :to-warehouse-name]))))
    (testing "to the cluster it was sent from: nothing"
      (is (nil? (came-back "ПУШКИНО_1_РФЦ"))))
    (testing "an order whose warehouse Ozon did not name lacks it"
      (is (= ["warehouse"] (:missing (proposal (update-in facts [:operations "c1:fbo-posting:F1"] dissoc :from-warehouse) fbo-return)))))
    (testing "still a return when the order was handed over, came back to the seller or is unknown"
      (doseq [[facts op] [[(assoc-in facts [:operations "c1:fbo-posting:F1" :handed-over-at] "2026-11-05T09:00:00Z") fbo-return]
                          [facts (assoc fbo-return :status "ReceivedBySeller")]
                          [(update facts :operations dissoc "c1:fbo-posting:F1") fbo-return]]]
        (is (= "customer-return" (get-in (proposal facts op) [:entry :kind])))))))


(deftest an-unlinked-cluster-takes-the-warehouse-of-another-store
  (let [facts (-> facts (update :external-warehouses merge spb-externals) (assoc :cluster-warehouses {"4007" "w-msk"}))
        lines #(map (juxt :warehouse-id :warehouse-name) (get-in (proposal % spb-sale) [:entry :lines]))
        link  (fn [id type warehouse]
                {:external-warehouse-id id :connection-id connection :warehouse-type type :warehouse-id warehouse :state "confirmed"})]
    (is (= [["w-msk" nil]] (lines facts)))
    (is (= [["w-own" nil]] (lines (assoc-in facts [:warehouse-mappings "c1:ozon-cluster:4007"] (link "c1:ozon-cluster:4007" "ozon-cluster" "w-own"))))
        "the store's own link wins")
    (is (= [["w-old" nil]] (lines (assoc-in facts [:warehouse-mappings "c1:fbo:1020001"] (link "c1:fbo:1020001" "fbo" "w-old"))))
        "so does its own link from before clusters existed")
    (is (= {"4007" "w-a" "7" "w-c"}
           (proposals/cluster-warehouses [(link "c2:ozon-cluster:4007" "ozon-cluster" "w-b") (link "c3:ozon-cluster:4007" "ozon-cluster" "w-a")
                                          (assoc (link "c4:ozon-cluster:4007" "ozon-cluster" "w-0") :state "removed")
                                          (link "c2:ozon-cluster:7" "ozon-cluster" "w-c") (link "c2:fbo:8" "fbo" "w-d")]))
        "confirmed cluster links only, the least warehouse of several")))


(deftest a-sale-from-an-fbo-warehouse-in-no-cluster-leaves-the-returns-warehouse
  (let [unclustered             (update facts :external-warehouses merge (update spb-externals "c1:fbo:1020001" dissoc :cluster-id))
        {:keys [entry missing]} (proposal unclustered spb-sale)]
    (is (= [{:line-id "c1:fbo-posting:F1/1" :stock-item-id "red" :quantity 1 :warehouse-name "Ozon · Возвраты"}] (:lines entry)))
    (is (= [] missing))
    (testing "a removal from it too"
      (is (= "Ozon · Возвраты" (get-in (proposal unclustered (assoc removal-given-out :from-warehouse "c1:fbo:1020001")) [:entry :from-warehouse-name])))))
  (testing "no cluster of the store is known yet: nothing says the warehouse is a pickup point"
    (let [{:keys [entry missing]} (proposal (update facts :external-warehouses update-vals #(dissoc % :cluster-id)) fbo-posting)]
      (is (= [{:line-id "c1:fbo-posting:F1/1" :stock-item-id "red" :quantity 1}] (:lines entry)))
      (is (some #{"warehouse"} missing)))))


(deftest an-unmapped-cluster-suggests-a-new-ozon-warehouse
  (let [facts (update facts :external-warehouses merge spb-externals)]
    (is (= "Ozon · Санкт-Петербург и СЗО"
           (:to-warehouse-name (:entry (proposal facts (assoc supply :to-warehouse "c1:ozon-cluster:4007"))))))
    (is (= [{:line-id "c1:fbo-posting:F1/1" :stock-item-id "red" :quantity 1 :warehouse-name "Ozon · Санкт-Петербург и СЗО"}]
           (get-in (proposal facts spb-sale) [:entry :lines])))))


(deftest a-supply-to-an-fbo-warehouse-in-no-cluster-misses-its-warehouse
  (let [facts                   (update facts :external-warehouses merge (update spb-externals "c1:fbo:1020001" dissoc :cluster-id))
        {:keys [entry missing]} (proposal facts (assoc supply :to-warehouse "c1:fbo:1020001"))]
    (is (nil? (:to-warehouse-id entry)))
    (is (some #{"warehouse"} missing))))


(deftest a-legacy-linked-fbo-warehouse-resolves-until-its-cluster-is-linked
  ;; How sales accepted before clusters existed are read back (corrections resolve with the links of that time).
  (let [facts (-> facts
                  (update :external-warehouses merge spb-externals)
                  (assoc-in [:warehouse-mappings "c1:fbo:1020001"]
                            {:external-warehouse-id "c1:fbo:1020001" :connection-id connection  :warehouse-type "fbo"
                             :warehouse-id          "w-shushary"     :state         "confirmed"}))]
    (is (= ["w-shushary"] (map :warehouse-id (get-in (proposal facts spb-sale) [:entry :lines]))))
    (is (= ["w-spb"]
           (map :warehouse-id
                (get-in (proposal (assoc-in facts [:warehouse-mappings "c1:ozon-cluster:4007"]
                                            {:external-warehouse-id "c1:ozon-cluster:4007" :connection-id connection
                                             :warehouse-type        "ozon-cluster"         :warehouse-id  "w-spb"    :state "confirmed"})
                                  spb-sale)
                        [:entry :lines])))
        "once the cluster is linked, the cluster")))


(defn- supply-return
  "A unit count of SKU `sku` Ozon gave back out of a supply on `day`; Ozon names no supply and no warehouse."
  {:malli/schema [:=> [:cat :string :string :string :string] :map]}
  [id sku quantity day]
  (assoc removal-given-out :source-operation-id (str "c1:removal:from-supply/7/" id "/" sku) :occurred-at (str day "T00:00:00Z")
         :lines (observations/write-json [{:line-key "1" :identifiers [{:type "sku" :value sku}] :quantity quantity}])))


(deftest a-return-from-a-supply-moves-nothing
  (is (nil? (proposal (supply-return "a" "100" "1" "2026-11-24")))
      "Ozon never accepted the units, so they never left the seller's warehouse")
  (is (= "transfer" (get-in (proposal removal-given-out) [:entry :kind])) "a return from Ozon stock still moves")
  (is (nil? (proposal (assoc (supply-return "a" "100" "1" "2026-11-24") :disposed true)))
      "the supply's shortage already writes the unit off")
  (is (= "write-off" (get-in (proposal (assoc removal-given-out :disposed true)) [:entry :kind])) "a disposal from Ozon stock stays"))


(deftest a-shortage-notes-units-returned-from-supplies
  (let [short-supply (assoc supply :occurred-at "2026-11-20T08:00:00Z" :lines (supply-lines [["100" 25 22] ["200" 10 10]]))
        shortage     (proposals/shortage-operation short-supply)
        findings     (fn [& returns]
                       (:findings (proposal (update facts :operations into (map (juxt :source-operation-id identity)) returns) shortage)))]
    (is (= [] (findings)))
    (is (= ["Ozon returned units from supplies: 3"]
           (findings (supply-return "a" "100" "1" "2026-11-20") (supply-return "b" "100" "2" "2026-11-24")))
        "every unit returned since the supply's day")
    (is (= ["Ozon returned units from supplies: 2" "Ozon disposed of units from supplies: 1"]
           (findings (supply-return "a" "100" "2" "2026-11-20")
                     (assoc (supply-return "b" "100" "1" "2026-11-24") :disposed true)))
        "returned and disposed units are two notes")
    (testing "not counted"
      (are [op] (= [] (findings op))
        (supply-return "a" "100" "1" "2026-11-19")
        (supply-return "a" "200" "1" "2026-11-24")
        (assoc removal-given-out :disposed true)
        (assoc (supply-return "a" "100" "1" "2026-11-24") :status "requested" :occurred-at nil)
        (assoc (supply-return "a" "100" "1" "2026-11-24") :connection-id "c2")
        removal-given-out))
    (is (= 3 (get-in (proposal shortage) [:entry :lines 0 :quantity])) "the write-off itself is unchanged")))


;; Board 45 · Calculate Ozon opening stock: what happened before the first window is in the opening


(deftest an-operation-before-the-start-is-not-proposed
  (let [started  (assoc facts :connection {:connection-id connection :opening-start "2026-11-16T00:00:00Z"})
        old      (assoc supply :occurred-at "2026-10-01T08:00:00Z" :lines (supply-lines [["100" 25 24]]))
        shortage (proposals/shortage-operation old)]
    (is (nil? (proposals/proposal started old)))
    (is (nil? (proposals/proposal started shortage)))
    (is (some? (proposals/proposal started (assoc old :occurred-at "2026-11-16T00:00:00Z"))) "the start itself is inside")
    (is (some? (proposals/proposal facts old)) "a store without a start")
    (is (= ["actual time"] (filter #{"actual time"} (:missing (proposals/proposal started (assoc supply :occurred-at nil))))) "no time stated")))
