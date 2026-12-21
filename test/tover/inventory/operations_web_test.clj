(ns tover.inventory.operations-web-test
  "Board chapters 18 and 19 on the operations page: the grid of operations, one saved field per edit, the warehouse
  prefill and command descriptors."
  (:require
    [bel.core :as bel]
    [bel.runtime :as runtime]
    [charred.api :as charred]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [dev.onionpancakes.chassis.core :as chassis]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.operations.web :as operations]
    [tover.inventory.web :as web]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.provenance :as provenance]
    [tover.shared.i18n :as i18n])
  (:import
    [java.time Instant]))


(def workspace #uuid "00000000-0000-0000-0000-000000000001")
(def at (Instant/parse "2026-11-19T10:00:00Z"))


(def catalogue
  {:products    [{:product-id "tee" :name "T-shirt" :status "active" :default-warehouse-id "back"}]
   :stock-items [{:stock-item-id "tee-m" :product-id "tee" :variant-label "M" :article "T-100" :unit "pcs" :status "active"}]
   :barcodes    []
   :warehouses  [{:warehouse-id "main" :name "Main" :status "active"} {:warehouse-id "back" :name "Back" :status "active"}
                 {:warehouse-id "old" :name "Old" :status "archived"}]
   :suppliers   [{:supplier-id "tex" :name "Textiles LLC" :status "active"}]
   :stores      [{:store-id "web" :name "Web shop" :status "active" :default-warehouse-id "main"}]})


(def purchase
  {:entry-id "p" :revision 2 :kind "purchase" :occurred-at at :supplier-id "tex" :status "pending"
   :lines    [{:line-id "p-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 5 :unit-cost "200.00"}
              {:line-id "p-1" :stock-item-id "tee-m" :warehouse-id "back" :quantity 2}]})


(def accepted
  [{:record-id "s" :record-revision-id "s#1" :kind "sale" :occurred-at at :store-id "web" :total 450M :partial? false
    :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -3 :unit-price "150.00"}]}])


(defn- grid
  {:malli/schema [:=> [:cat :boolean] :map]}
  [preview?]
  (operations/operations-grid {:catalogue catalogue :pending [purchase] :findings [] :accepted accepted :currency "RUB" :preview? preview?}))


(defn- cell-at
  {:malli/schema [:=> [:cat :map :string :string] :any]}
  [model row key]
  (get-in (some #(when (= row (:id %)) %) (:rows model)) [:cells (.indexOf ^java.util.List (mapv :key (:columns model)) key)]))


(defn- column
  {:malli/schema [:=> [:cat :map :string :string] :any]}
  [model row key]
  (let [x (.indexOf ^java.util.List (mapv :key (:columns model)) key)
        c (get (:cells (some #(when (= row (:id %)) %) (:rows model))) x)]
    (or (:display c) (:value c))))


(defn- shown
  {:malli/schema [:=> [:cat :map] :map]}
  [view]
  (operations/operations-grid (merge {:catalogue catalogue :pending [purchase] :findings [] :accepted accepted :currency "RUB" :preview? false} view)))


(defn- ids
  "Row ids of `model` without Preview's blank add-line rows."
  {:malli/schema [:=> [:cat :map] [:sequential :string]]}
  [model]
  (remove #(re-find #"-r\d+$" %) (map :id (:rows model))))


(deftest operations-are-groups-of-lines
  (is (= ["s|0"] (map :id (:rows (grid false)))) "normal mode lists accepted operations only")
  (let [model (shown {:preview? true :editing ["s"]})]
    (is (= ["p|p-0" "p|p-1" "s|s#1-0"] (ids model)))
    (is (= [["T-shirt" "M" "Main" "5" "200.00"] ["T-shirt" "M" "Back" "2" ""]]
           (for [row ["p|p-0" "p|p-1"]] (map #(column model row %) ["product" "item" "warehouse" "quantity" "price"]))))
    (is (= ["Textiles LLC" ""] (map #(column model "p|p-0" %) ["supplier" "store"])))
    (is (= #{0} (set (map :row (:merges model)))) "the purchase's shared cells span its lines")
    (testing "normal mode is read-only; an accepted operation offers Edit, Copy, Cancel and its revisions"
      (let [model (grid false)]
        (is (not-any? #(or (:editor %) (:target %)) (mapcat :cells (:rows model))))
        (is (= [["stock-edit" "operation-copy" "operation-cancel"]] (map #(some->> % :actions seq (map :type)) (map (comp last :cells) (:rows model)))))
        (is (= [["item-history"]] (map #(some->> % :actions seq (map :type)) (map (comp first :cells) (:rows model))))
            "revisions open from the first column, as on the stock table")
        (is (= ["Sale" "Web shop" "3"] (map #(column model "s|0" %) ["kind" "store" "quantity"])))))))


(deftest lines-show-their-stock-item-barcodes-read-only
  (let [coded   (assoc catalogue :barcodes [{:stock-item-id "tee-m" :barcode "4600000000024"}
                                            {:stock-item-id "tee-m" :barcode "4600000000017"}])
        preview (shown {:preview? true :editing ["s"] :catalogue coded})
        read    (shown {:catalogue coded})]
    (is (= ["4600000000017, 4600000000024" "4600000000017, 4600000000024"] (map #(column preview % "barcodes") ["p|p-0" "s|s#1-0"])))
    (is (not-any? :editor (keep #(cell-at preview % "barcodes") ["p|p-0" "s|s#1-0"])))
    (is (= "4600000000017, 4600000000024" (column read "s|0" "barcodes")))))


(deftest money-mode-shows-amounts-in-place-of-quantities
  (let [model (shown {:mode "money"})]
    (is (= ["450.00"] (map #(column model % "quantity") ["s|0"])))
    (is (some #(= ["quantity" "Amount"] ((juxt :key :label) %)) (:columns model)))
    (is (= "5" (column (shown {:mode "money" :preview? true}) "p|p-0" "quantity")) "Preview is in units")))


(deftest sort-and-filter-keep-operations-whole
  (let [shown #(shown (merge {:preview? true :editing ["s"]} %))]
    (is (= ["s|s#1-0" "p|p-0" "p|p-1"] (ids (shown {:sort "quantity" :direction "asc"}))))
    (is (= ["s|s#1-0" "p|p-0" "p|p-1"] (ids (shown {:sort "kind" :direction "desc"}))))
    (is (= ["p|p-0" "p|p-1"] (ids (shown {:filters {:warehouse [{:type "eq" :value "back"}]}}))) "one matching line keeps its operation")
    (is (= ["s|s#1-0"] (ids (shown {:filters {"store" [{:type "begins" :value "web"}]}}))))))


(def stocked {"tee-m" ["main"]})


(defn- input
  {:malli/schema [:=> [:cat :map [:maybe :map]] :map]}
  [values saved]
  (operations/operation-input catalogue stocked workspace (:entry-id saved "n") (:revision saved 0) values saved))


(deftest plus-adds-a-line-in-preview
  (let [model (shown {:preview? true})
        adds  #(filter (comp #{"add-line"} :field) (:actions (cell-at model % "actions")))]
    (is (= ["p|p-0" "p|p-1"] (ids model)) "no blank add-line row")
    (is (empty? (adds "p|p-0")))
    (is (= [{:type "operation-cell" :entry "p" :group "p" :field "add-line" :value "" :label "Add line" :icon "+"}]
           (map #(select-keys % [:type :entry :group :field :value :label :icon]) (adds "p|p-1")))
        "+ on the last line's actions cell")
    (is (empty? (adds "s|0")) "only in Preview")
    (is (= 3 (count (:lines (input {"field" "add-line" "value" ""} purchase)))))
    (is (= "output" (:side (last (:lines (input {"field" "item" "line-id" "m-r1-output" "side" "output" "value" "tee-m"}
                                                {:entry-id "m" :revision 1 :kind "production" :lines []}))))))))


(deftest smart-addition-builds-the-operation
  (is (= {:kind  "production" :occurred-at "2026-11-20T10:00:00Z"
          :lines [{:line-id "n-0" :side "input" :stock-item-id "tee-m" :warehouse-id "main" :quantity "12"}
                  {:line-id "n-1" :side "output" :product-name "Pack" :unit "pcs" :quantity "1"}]}
         (select-keys (operations/addition-input catalogue stocked workspace "n" {"kind" "production" "occurred-at" "2026-11-20T10:00:00Z"}
                                                 [{"side" "input" "item" "tee-m" "quantity" "12"} {"side" "input" "item" ""} {"side" "output" "item" "Pack" "quantity" "1"}])
                      [:kind :occurred-at :lines])))
  (is (= "tex" (:supplier-id (operations/addition-input catalogue stocked workspace "n" {"kind" "purchase" "supplier" "textiles llc"} [])))))


(deftest preview-shows-pending-only-with-include
  (let [model (grid true)]
    (is (= ["p|p-0" "p|p-1"] (map :id (:rows model))))
    (is (= {:id "p" :label "Include in submit"} (:selection (first (:cells (first (:rows model)))))))
    (is (= [{:entry-id "p" :revision 2 :rowId "p"}] (:pending model)))))


(deftest partial-total-is-marked
  (let [model (shown {:pending  [] :mode "money"
                      :accepted [(assoc (first accepted) :total 300M :partial? true
                                        :lines [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -2 :unit-price "150.00"}
                                                {:position 1 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -1}])]})]
    (is (some #(= "Total: 300.00. Some lines have no price." (:title %)) (:cells (first (:rows model)))))))


(deftest findings-and-blockers-mark-cells
  (let []
    ;; Round 2: a new pending entry is listed only in Preview, where the selection check marks problems instead; an
    ;; amended accepted operation keeps its marks outside Preview (`a-pending-revision-shows-what-changes`).
    (testing "Marketplace 7 · in Preview the selection check marks problems, so an unchecked row shows no blocker or error"
      (let [model (operations/operations-grid {:catalogue catalogue :currency "RUB" :preview? true :accepted []
                                               :pending   [(assoc purchase :supplier-id nil :blockers [{:line-id nil :field :supplier-id :code :supplier-missing}])]
                                               :findings  [{:entry-id "p" :line-id "p-1" :field :quantity :code :insufficient-stock :level :error}]})]
        (is (not-any? #(re-find #"stock-finding" (or (:className %) "")) (mapcat :cells (:rows model))))))
    (testing "advisory draft findings still mark the row in Preview"
      (let [model (operations/operations-grid {:catalogue catalogue :currency "RUB" :preview? true :accepted [] :pending [purchase]
                                               :findings  [{:entry-id "p" :line-id "p-1" :field :quantity :code :insufficient-stock :level :error}
                                                           {:entry-id "p" :line-id "p-0" :field :variant-label :code :field-conflict :level :warning}
                                                           {:entry-id "p" :line-id "p-1" :field :warehouse-id :code :new-reference :level :info}
                                                           {:entry-id "p" :line-id "p-1" :field :product-name :code :similar-reference :level :warning}]})
            cell  (fn [row key] (get (:cells (some #(when (= row (:id %)) %) (:rows model))) (.indexOf ^java.util.List (mapv :key (:columns model)) key)))]
        (is (re-find #"stock-finding-warning" (:className (cell "p|p-0" "item"))))
        (is (not (re-find #"stock-finding" (or (:className (cell "p|p-1" "quantity")) ""))) "stock is the selection check's")
        (is (not (re-find #"stock-finding" (or (:className (cell "p|p-1" "warehouse")) ""))) "info notes do not mark")
        (is (not (re-find #"stock-finding" (or (:className (cell "p|p-1" "item")) ""))) "a shared or existing name is one record, not marked")))))


(deftest one-edit-saves-one-field
  (is (= {:workspace-id workspace :entry-id "n" :kind "sale" :occurred-at "2026-11-20T10:00:00Z" :lines [{:line-id "n-0"}]}
         (input {"kind" "sale" "field" "create" "value" "2026-11-20T10:00:00Z"} nil)))
  (let [saved (input {"field" "quantity" "line-id" "p-1" "value" "4"} purchase)]
    (is (= ["5" "4"] (map :quantity (:lines saved))))
    (is (= [2 "2026-11-19T10:00:00Z" "tex"] ((juxt :expected-revision :occurred-at :supplier-id) saved))))
  (is (= ["200.00" "90"] (map :unit-cost (:lines (input {"field" "price" "line-id" "p-1" "value" "90"} purchase)))))
  (is (= "150" (:unit-price (first (:lines (input {"field" "price" "line-id" "p-0" "value" "150"} (assoc purchase :kind "sale"))))))
      "a sale's price is a sale price")
  (is (= ["p-0"] (map :line-id (:lines (input {"field" "remove" "line-id" "p-1"} purchase)))))
  (is (= 3 (count (:lines (input {"field" "add-line"} purchase))))))


(deftest supplier-by-choice-or-by-name
  (is (= ["tex" nil] ((juxt :supplier-id :supplier-name) (input {"field" "supplier" "value" "tex"} (dissoc purchase :supplier-id)))))
  (is (= [nil "Cotton Co"] ((juxt :supplier-id :supplier-name) (input {"field" "supplier" "referenceName" "Cotton Co"} purchase))))
  (is (= ["tex" nil] ((juxt :supplier-id :supplier-name) (input {"field" "supplier" "referenceName" "textiles llc"} purchase)))
      "a typed name of an active supplier is that supplier")
  (is (= [nil nil] ((juxt :supplier-id :supplier-name) (input {"field" "supplier" "value" ""} purchase)))))


(deftest warehouse-prefill-order
  (let [sale   {:entry-id "s" :revision 1 :kind "sale" :store-id "web" :lines [{:line-id "s-0"}]}
        chosen (fn [entry stocked] (:warehouse-id (first (:lines (operations/operation-input catalogue stocked workspace "s" 1 {"field" "item" "line-id" "s-0" "value" "tee-m"} entry)))))]
    (is (= "main" (chosen sale {"tee-m" ["main"]})) "the only warehouse with stock")
    (is (= "main" (chosen sale {"tee-m" ["main" "back"]})) "then the store's default")
    (is (= "back" (chosen (assoc sale :kind "purchase" :store-id nil) {})) "then the product's default")
    (is (nil? (operations/warehouse-prefill (assoc-in catalogue [:warehouses 1 :status] "archived") {} "purchase" nil "tee-m"))
        "an archived default is left blank")
    (is (= "old" (chosen (assoc-in sale [:lines 0 :warehouse-id] "old") {"tee-m" ["main"]})) "a chosen warehouse stays")))


(deftest a-typed-item-resolves-or-proposes
  (is (= "tee-m" (:stock-item-id (first (:lines (input {"field" "item" "line-id" "p-0" "value" "T-shirt"} purchase))))))
  (is (= "Cup" (:product-name (first (:lines (input {"field" "item" "line-id" "p-0" "value" "Cup"} purchase)))))))


(deftest save-operation-returns-a-descriptor
  (with-redefs [runtime/execute!   (fn [& _] (throw (Exception. "Action must be pure")))
                runtime/read-model (fn [_ id _] (if (= id ::entries/pending-entries) {:entries [purchase]} catalogue))]
    (is (= {:type  :command :id ::entries/save-shared-inventory-entry :command-id "c1"
            :input (input {"field" "reason" "value" "Restock"} purchase)
            :then  {:type :view :id ::web/saved :input {:commandId "c1"}}
            :catch {:type :view :id ::web/failed :input {:commandId "c1"}}}
           (operations/save-operation {} {:workspaceId workspace :entryId "p" :revision 2 :values {"field" "reason" "value" "Restock"} :commandId "c1"})))))


(deftest describe-keeps-supplier-and-store
  (with-redefs [runtime/read-model (fn [& _] {:entries [purchase]})]
    (is (= "tex" (:supplier-id (:input (web/describe-entry {} {:workspaceId workspace :entryId "p" :revision 2 :occurredAt "" :reason "x" :commandId "c"})))))))


(deftest archived-choices-are-not-offered
  (let [archived (-> catalogue
                     (update :suppliers conj {:supplier-id "old" :name "Old Textiles" :status "archived"})
                     (update :stores conj {:store-id "gone" :name "Old Shop" :status "archived"}))
        model    (operations/operations-grid {:catalogue archived :pending [] :findings [] :accepted [] :currency "RUB" :preview? false})]
    (is (= ["Textiles LLC"] (map :name (get-in model [:choices :suppliers]))))
    (is (= ["Web shop"] (map :name (get-in model [:choices :stores]))))
    (with-redefs [runtime/read-model (fn [& _] archived)]
      (is (= [] (get-in (charred/read-json (get-in (operations/supplier-choices {:context {} :input {:requestId "r" :text "Old"}})
                                                   [:data :_operationsSuppliersJson]))
                        ["options"]))))))


(deftest operations-mark-archived-records
  (testing "Boards 08-10, 12 · an operation keeps its archived supplier, store, product and warehouse, marked"
    (let [gone   (-> catalogue
                     (assoc-in [:suppliers 0 :status] "archived")
                     (assoc-in [:stores 0 :status] "archived")
                     (assoc-in [:products 0 :status] "archived")
                     (assoc-in [:warehouses 0 :status] "archived"))
          bought {:record-id "b" :record-revision-id "b#1" :kind "purchase" :occurred-at at :supplier-id "tex"
                  :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change 5 :unit-cost "200.00"}]}
          marked (operations/operations-grid {:catalogue gone :pending [] :findings [] :accepted (conj accepted bought) :currency "RUB" :preview? false})
          draft  (operations/operations-grid {:catalogue gone :pending [purchase] :findings [] :accepted [] :currency "RUB" :preview? true})]
      (is (= ["Textiles LLC (archived)" "T-shirt (archived)" "Main (archived)"] (map #(column marked "b|0" %) ["supplier" "product" "warehouse"])))
      (is (= "Web shop (archived)" (column marked "s|0" "store")))
      (is (= ["Textiles LLC (archived)" "Main (archived)"] (map #(column draft "p|p-0" %) ["supplier" "warehouse"]))))))


(deftest barcode-picks-the-item-and-no-default-stays-blank
  (let [with-code (assoc catalogue :barcodes [{:stock-item-id "tee-m" :barcode "4600000000017"}])]
    (is (= "tee-m" (:stock-item-id (first (:lines (operations/operation-input with-code stocked workspace "p" 2 {"field" "item" "line-id" "p-0" "value" "4600000000017"} purchase)))))))
  (is (nil? (operations/warehouse-prefill (assoc-in catalogue [:products 0 :default-warehouse-id] nil) {"tee-m" ["main" "back"]} "sale" nil "tee-m"))
      "stock in two warehouses, no store, no product default"))


;; 20–25 · Other operation kinds on the page


(defn- pending-grid
  {:malli/schema [:=> [:cat :map] :map]}
  [entry]
  (operations/operations-grid {:catalogue catalogue :pending [entry] :findings [] :accepted [] :currency "RUB" :preview? true}))


(deftest transfer-and-defect-are-one-row-per-line
  (let [model (pending-grid {:entry-id "t" :revision 1 :kind "transfer" :occurred-at at :from-warehouse-id "main" :to-warehouse-id "back"
                             :lines    [{:line-id "t-0" :stock-item-id "tee-m" :quantity 4} {:line-id "t-1" :stock-item-id "tee-m" :quantity 1}]})
        route (cell-at model "t|t-0" "warehouse")
        x     (.indexOf ^java.util.List (mapv :key (:columns model)) "warehouse")]
    (is (= [["t|t-0" "operations-pending" "Main → Back" "4"] ["t|t-1" "operations-pending" "Main → Back" "1"]]
           (map (juxt :id :className #(column model (:id %) "warehouse") #(column model (:id %) "quantity")) (:rows model)))
        "no entering row and no −/+")
    (is (nil? (some :prefix (mapcat :cells (:rows model)))))
    (is (= ["main|back" "route" "route" ["From warehouse" "To warehouse"]]
           [(:value route) (get-in route [:editor :type]) (get-in route [:target :field]) (get-in route [:editor :sides])])
        "one cell edits both sides")
    (is (some #(= {:row 0 :col x :rowspan 2} %) (:merges model)) "the route spans the transfer's lines"))
  (let [model (pending-grid {:entry-id "t" :revision 1 :kind "transfer" :occurred-at at :to-warehouse-id "back" :lines [{:line-id "t-0" :stock-item-id "tee-m" :quantity 4}]})]
    (is (= ["— → Back" true] ((juxt :display :missing) (cell-at model "t|t-0" "warehouse"))) "a missing side shows —"))
  (let [model (pending-grid {:entry-id "d" :revision 1 :kind "defect" :occurred-at at :reason "torn" :lines [{:line-id "d-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 1}]})]
    (is (= ["d|d-0"] (map :id (:rows model))))
    (is (= ["T-shirt" "M → defect" "Main" "1"] (map #(column model "d|d-0" %) ["product" "item" "warehouse" "quantity"])))
    (is (re-find #"operations-will-create" (:className (cell-at model "d|d-0" "item"))) "the defect stock item will be created")))


(deftest route-saves-both-sides
  (let [saved {:entry-id "t" :revision 1 :kind "transfer" :from-warehouse-name "Хоругвино" :to-warehouse-id "main" :lines []}
        route #(select-keys (input {"field" "route" "value" %} saved) [:from-warehouse-id :from-warehouse-name :to-warehouse-id :to-warehouse-name])]
    (is (= {:from-warehouse-name "Хоругвино" :to-warehouse-id "back"} (route "|back")) "an unchanged side keeps its Ozon name")
    (is (= {:from-warehouse-id "main" :to-warehouse-id "back"} (route "main|back")))
    (is (= {:from-warehouse-name "Хоругвино"} (route "|")) "a cleared side is cleared")))


(deftest accepted-transfer-is-one-row-per-line
  (let [op    {:record-id "tr" :record-revision-id "tr#1" :kind "transfer" :occurred-at at
               :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -2}
                           {:position 1 :stock-item-id "tee-m" :warehouse-id "back" :quantity-change 2 :carry-from 0}]}
        model (operations/operations-grid {:catalogue catalogue :pending [] :findings [] :accepted [op] :currency "RUB" :preview? false})]
    (is (= [["tr|0" "Main → Back" "2"]] (map (juxt :id #(column model (:id %) "warehouse") #(column model (:id %) "quantity")) (:rows model))))))


(deftest production-inputs-red-outputs-green
  (let [model (pending-grid {:entry-id "m" :revision 1 :kind "production" :occurred-at at
                             :lines    [{:line-id "m-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 2 :side "input"}
                                        {:line-id "m-1" :product-name "Pack" :warehouse-id "main" :quantity 1 :side "output"}]})]
    (is (= [["m|m-0" "−"] ["m|m-1" "+"]]
           (map (juxt :id #(some :prefix (:cells %))) (:rows model))))
    (is (= [["Add input"] ["Add output"]]
           (for [row ["m|m-0" "m|m-1"]] (keep #(when (= "add-line" (:field %)) (:label %)) (:actions (cell-at model row "actions")))))
        "each side's last line adds to that side"))
  (is (= ["n-0" "input"] ((juxt :line-id :side) (first (:lines (input {"kind" "production" "field" "create" "value" "2026-11-20T10:00:00Z"} nil))))))
  (is (= "output" (:side (last (:lines (input {"field" "add-line" "value" "output"} {:entry-id "m" :revision 1 :kind "production" :lines []})))))))


(deftest payment-is-one-row-with-amount
  (let [model (pending-grid {:entry-id "pay" :revision 1 :kind "payment" :occurred-at at :direction "in" :store-id "web" :amount "500" :lines []})]
    (is (= [["Payment received" "Web shop" "500.00 RUB"]] (map (fn [r] (map #(column model (:id r) %) ["kind" "store" "quantity"])) (:rows model)))))
  (is (= ["store-id" "web"] (let [saved (input {"field" "counterparty" "value" "store:web"} {:entry-id "pay" :revision 1 :kind "payment" :supplier-id "tex" :lines []})]
                              [(some #(when (% saved) (name %)) [:supplier-id :store-id]) (:store-id saved)])))
  (is (= [] (:lines (input {"kind" "payment" "field" "create" "value" "2026-11-20T10:00:00Z"} nil)))))


(deftest return-and-output-prefill
  (is (= "main" (:warehouse-id (first (:lines (operations/operation-input catalogue {"tee-m" ["main" "back"]} workspace "r" 1 {"field" "item" "line-id" "r-0" "value" "tee-m"}
                                                                          {:entry-id "r" :revision 1 :kind "customer-return" :store-id "web" :lines [{:line-id "r-0"}]})))))
      "a customer return takes the store's default like a sale")
  (is (= "back" (:warehouse-id (second (:lines (operations/operation-input catalogue {} workspace "m" 1 {"field" "item" "line-id" "m-1" "value" "tee-m"}
                                                                           {:entry-id "m" :revision 1 :kind "production"
                                                                            :lines    [{:line-id "m-0" :side "input" :warehouse-id "back"} {:line-id "m-1" :side "output"}]})))))
      "an output takes the first input's warehouse")
  (is (= "150" (:unit-price (first (:lines (input {"field" "price" "line-id" "p-0" "value" "150"} (assoc purchase :kind "supplier-return"))))))))


(deftest accepted-payment-has-a-row
  (let [model (operations/operations-grid {:catalogue catalogue :pending [] :findings [] :currency "RUB" :preview? false
                                           :accepted  [{:record-id "pay" :kind "payment" :direction "out" :occurred-at at :supplier-id "tex" :total 1000M :partial? false :lines []}]})]
    (is (= ["Payment made" "Textiles LLC" "1000.00 RUB"] (map #(column model "pay|" %) ["kind" "supplier" "quantity"])))))


;; 26–28 · Accepted operations change through pending revisions, cancellations and copies


(defn- amended
  {:malli/schema [:=> [:cat [:maybe :map] :map [:* :any]] :map]}
  [entry op & {:as more}]
  (shown (merge {:pending (if entry [entry] []) :accepted [op]} more)))


(defn- cell
  {:malli/schema [:=> [:cat :map :string :string] :map]}
  [model row key]
  (get (:cells (some #(when (= row (:id %)) %) (:rows model))) (.indexOf ^java.util.List (mapv :key (:columns model)) key)))


(defn- labels
  {:malli/schema [:=> [:cat :map] [:sequential :any]]}
  [model]
  (let [cells (:cells (first (:rows model)))]
    (map :label (mapcat :actions (cons (some #(when (= "item-history" (:type (first (:actions %)))) %) (butlast cells)) [(last cells)])))))


(def sale (first accepted))


(def edited
  {:entry-id "e" :revision 1 :kind "sale" :amends "s#1" :occurred-at at :store-id "web" :status "pending"
   :lines    [{:line-id "s#1-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 2 :unit-price "150"}
              {:line-id "e-1" :stock-item-id "tee-m" :warehouse-id "back" :quantity 1 :unit-price "150.00"}]})


(deftest accepted-cells-save-a-revision-of-it
  (is (= ["Revisions" "Edit" "Copy" "Cancel operation"] (labels (amended nil sale))))
  (let [model (amended nil sale :preview? true :editing ["s"])]
    (is (= {:entry nil :revision 0 :amends "s#1" :line "s#1-0" :field "quantity" :kind "sale"}
           (select-keys (:target (cell model "s|s#1-0" "quantity")) [:entry :revision :amends :line :field :kind])))
    (is (= ["s|s#1-0"] (map :id (:rows model))) "no blank row: + adds another line")
    (is (= [{:type "operation-cell" :field "add-line" :amends "s#1" :value ""}]
           (map #(select-keys % [:type :field :amends :value]) (filter #(= "add-line" (:field %)) (:actions (cell model "s|s#1-0" "actions"))))))
    (is (= ["Revisions" "Add line"] (labels model)))
    (is (nil? (:selection (cell model "s|s#1-0" "select"))) "nothing to submit yet")))


(deftest a-pending-revision-shows-what-changes
  (let [model (amended edited sale :preview? true
                       :findings [{:entry-id "e" :line-id "s#1-0" :field :quantity :code :insufficient-stock :level :warning}])]
    (is (= [["s|s#1-0" "e"] ["s|e-1" "e"]] (map (juxt :id :entry) (:rows model))))
    (is (= ["3" "2"] ((juxt :before :value) (cell model "s|s#1-0" "quantity"))))
    (is (nil? (:before (cell model "s|s#1-0" "price"))) "150 is 150.00")
    (is (re-find #"stock-cell-pending" (:className (cell model "s|e-1" "item"))) "an added line")
    (is (= ["Revisions" "Remove line" "Discard pending changes"] (labels model)))
    (is (= "e" (get-in model [:rows 0 :cells 0 :selection :id]))))
  (testing "outside Preview it is in the operation's place, read-only"
    (let [model (amended edited sale :findings [{:entry-id "e" :line-id "s#1-0" :field :quantity :code :insufficient-stock :level :warning}])]
      (is (= ["3" "2"] ((juxt :before :value) (cell model "s|s#1-0" "quantity"))))
      (is (re-find #"stock-finding" (:className (cell model "s|s#1-0" "quantity"))))
      (is (not-any? #(or (:editor %) (:target %)) (mapcat :cells (:rows model))))
      (is (= ["Revisions" "Edit" "Copy" "Cancel operation"] (labels model)))
      (is (= ["450.00" "300.00"] ((juxt :before :value) (cell (amended edited sale :mode "money") "s|s#1-0" "quantity"))))))
  (testing "a changed transfer shows the change in its one row"
    (let [op    {:record-id "t" :record-revision-id "t#1" :kind "transfer" :occurred-at at
                 :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -3}
                             {:position 1 :stock-item-id "tee-m" :warehouse-id "back" :quantity-change 3 :carry-from 0}]}
          model (amended {:entry-id "e" :revision 1 :kind "transfer" :amends "t#1" :occurred-at at :from-warehouse-id "main" :to-warehouse-id "back"
                          :lines    [{:line-id "t#1-0" :stock-item-id "tee-m" :quantity 2}]} op)]
      (is (= [["t|t#1-0"] ["3" nil "2"] [nil "Main → Back"]]
             [(map :id (:rows model)) ((juxt :before :prefix :value) (cell model "t|t#1-0" "quantity")) ((juxt :before :display) (cell model "t|t#1-0" "warehouse"))]))))
  (testing "a removed line stays struck through"
    (let [model (amended (update edited :lines subvec 1) sale :preview? true)]
      (is (= [["s|e-1" "operations-pending"] ["s|s#1-0|removed" "operations-pending operations-cancelled"]]
             (map (juxt :id :className) (:rows model))))
      (is (nil? (:editor (cell model "s|s#1-0|removed" "quantity"))))))
  (testing "Preview shows only pending ones"
    (is (= [] (:rows (amended nil sale :preview? true))))))


(deftest a-stale-revision-is-marked-in-place
  (let [op    (assoc sale :record-revision-id "s#2" :revisions [sale (assoc sale :record-revision-id "s#2")])
        model (amended (assoc edited :blockers [{:line-id nil :field :amends :code :target-not-current}]) op)]
    (is (= "This operation changed since it was loaded. Review the latest values." (:title (cell model "s|s#1-0" "kind"))))))


(def cancelling {:entry-id "e" :revision 1 :kind "sale" :amends "s#1" :cancel true :reason "entered twice" :status "pending" :lines []})


(deftest a-pending-cancellation-is-struck-through
  (let [model (amended cancelling sale :preview? true)]
    (is (= [["s|s#1-0" "operations-pending operations-cancelled"]] (map (juxt :id :className) (:rows model))))
    (is (= ["Sale (will be cancelled)" "3" "entered twice"] (map #(column model "s|s#1-0" %) ["kind" "quantity" "reason"])))
    (is (= [["reason" "e"]] (keep #(when-let [t (:target %)] [(:field t) (:entry t)]) (:cells (first (:rows model))))) "only the reason is editable")
    (is (= "e" (get-in model [:rows 0 :cells 0 :selection :id])))
    (is (= ["Revisions" "Discard pending changes"] (labels model))))
  (let [model (amended cancelling sale)]
    (is (= ["Revisions" "Edit" "Copy"] (labels model)))
    (is (not-any? :target (mapcat :cells (:rows model))))
    (is (= "s#1" (:source (last (:actions (last (:cells (first (:rows model)))))))) "Copy takes the accepted facts")))


(deftest a-cancelled-operation-is-read-only
  (let [op    (assoc sale :cancelled true :record-revision-id "s#2")
        model (amended nil op)]
    (is (not-any? :target (mapcat :cells (:rows model))))
    (is (= ["Sale (cancelled)" "3"] (map #(column model "s|0" %) ["kind" "quantity"])))
    (is (= ["Revisions" "Copy"] (labels model)))
    (is (= [] (:rows (amended nil op :preview? true :editing ["s"]))))))


(deftest revisions-tell-who-and-why
  (let [revision {:revision 1 :record-revision-id "s#1" :recorded-at at :occurred-at at :actor workspace :store-id "web" :cancelled false :lines (:lines sale)}
        model    (amended nil (assoc sale :revisions [revision (assoc revision :revision 2 :record-revision-id "s#2" :reason "miscounted")]) :actors {(str workspace) "Ann"})]
    (is (= [[1 "Ann" "" []] [2 "Ann" "miscounted" []]]
           (map (juxt :revision :actor :reason :facts) (get-in model [:revisions "s"])))
        "facts the rows already show are not repeated")
    (is (= ["" ""] (map :occurredAt (get-in model [:revisions "s"]))) "nor is an unchanged date")))


(deftest revisions-show-what-changed
  (let [later    (Instant/parse "2026-11-20T10:00:00Z")
        revision {:revision 1 :record-revision-id "s#1" :recorded-at at :occurred-at at :actor workspace :store-id "web" :cancelled false :lines (:lines sale)}
        changed  (assoc revision :revision 2 :record-revision-id "s#2" :occurred-at later
                        :lines [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -2 :unit-price "150.00"}])
        model    (amended nil (assoc sale :revisions [revision changed]) :actors {(str workspace) "Ann"})]
    (is (= [[1 (str at) ["Web shop" "T-shirt / M · Main · -3 × 150.00"]]
            [2 (str later) ["T-shirt / M · Main · -2 × 150.00" "Removed: T-shirt / M · Main · -3 × 150.00"]]]
           (map (juxt :revision :occurredAt :facts) (get-in model [:revisions "s"]))))))


(deftest a-copy-is-below-its-source
  (let [copy {:entry-id "c" :revision 1 :kind "sale" :occurred-at at :lines [{:line-id "c-0"}]}]
    (is (= ["c|c-0" "s|s#1-0"] (ids (amended copy sale :preview? true :editing ["s"]))))
    (is (= ["s|s#1-0" "c|c-0"] (ids (amended copy sale :preview? true :editing ["s"] :below [{:entry "c" :group "s"}]))))
    (is (= ["c|c-0" "s|s#1-0"] (ids (amended copy sale :preview? true :editing ["s"] :below [{:entry "c" :group "s"}] :sort "quantity" :direction "asc"))) "a chosen order wins")
    (is (= ["c" "p"] (distinct (map :groupId (:rows (shown {:pending [(assoc purchase :occurred-at (.minusSeconds at 60)) copy] :preview? true :below [{:entry "c" :group "s"}]})))))
        "first in Preview, where its source is not shown")))


(defn- saved-input
  {:malli/schema [:=> [:cat [:vector :map] [:vector :map] :int :map] :map]}
  [pending accepted revision values]
  (with-redefs [runtime/execute!   (fn [& _] (throw (Exception. "Action must be pure")))
                runtime/read-model (fn [_ id _] (case (name id) "pending-entries" {:entries pending} "accepted-operations" accepted catalogue))]
    (:input (operations/save-operation {} {:workspaceId workspace :entryId "e" :revision revision :values values :commandId "c1"}))))


(deftest first-edit-starts-from-the-accepted-operation
  (is (= {:workspace-id workspace :entry-id "e" :kind "sale" :amends "s#1" :occurred-at "2026-11-19T10:00:00Z" :store-id "web"
          :lines        [{:line-id "s#1-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity "2" :unit-price "150.00"}]}
         (saved-input [] accepted 0 {"kind" "sale" "field" "quantity" "line-id" "s#1-0" "value" "2" "amends" "s#1"})))
  (is (= ["s#1" 1] ((juxt :amends :expected-revision) (saved-input [edited] accepted 1 {"field" "reason" "value" "x" "amends" "s#1"}))) "later edits keep it"))


(deftest cancel-carries-only-its-target
  (is (= {:workspace-id workspace :entry-id "e" :kind "sale" :amends "s#1" :cancel true}
         (saved-input [] accepted 0 {"kind" "sale" "field" "cancel" "value" "true" "amends" "s#1"})))
  (is (= {:workspace-id workspace :entry-id "e" :kind "sale" :amends "s#1" :cancel true :expected-revision 1}
         (saved-input [edited] accepted 1 {"kind" "sale" "field" "cancel" "value" "true" "amends" "s#1"}))
      "pending edits become the cancellation")
  (is (= ["s#1" true "twice" []] ((juxt :amends :cancel :reason :lines) (saved-input [cancelling] accepted 1 {"field" "reason" "value" "twice" "amends" "s#1"})))))


(deftest copy-is-a-new-operation-with-the-sources-values
  (let [values {"kind" "sale" "field" "copy" "value" "2026-11-24T10:00:00Z"}]
    (is (= {:workspace-id workspace :entry-id "e" :kind "sale" :occurred-at "2026-11-24T10:00:00Z" :store-id "web" :copies "s#1"
            :lines        [{:line-id "e-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity "3" :unit-price "150.00"}]}
           (saved-input [] accepted 0 (assoc values "copies" "s#1"))))
    (let [copy (saved-input [(assoc edited :entry-id "x")] accepted 0 (assoc values "copies" "x"))]
      (is (= [["e-0" "2"] ["e-1" "1"]] (map (juxt :line-id :quantity) (:lines copy))) "a pending revision is copied as edited")
      (is (nil? (:amends copy))))))


;; 14 · Opening stock as an operation


(def ^:private opening
  {:entry-id "o" :revision 1 :kind "opening" :occurred-at at :default-date true :status "pending"
   :lines    [{:line-id "o-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 10 :unit-cost "350.00"}]})


(def ^:private opened
  {:record-id "w" :record-revision-id "w#1" :kind "opening" :occurred-at at :partial? true
   :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change 15}]})


(deftest an-opening-is-an-operation-kind
  (is (= "opening" (first operations/operation-kinds)))
  (is (= [{:kind "opening" :price true :newItems "all"}]
         (map #(select-keys % [:kind :price :newItems]) (filter #(= "opening" (:kind %)) (get-in (grid true) [:choices :kinds])))))
  (is (seq (:hint (first (get-in (grid true) [:choices :kinds]))))))


(deftest tover-dates-an-opening-until-the-member-does
  (let [created (input {"kind" "opening" "field" "create" "value" "2026-11-20T10:00:00Z"} nil)]
    (is (= [true nil] ((juxt :default-date :occurred-at) created)) "the save command finds the date"))
  (is (true? (:default-date (input {"field" "item" "line-id" "o-0" "value" "tee-m"} opening))))
  (let [dated (input {"field" "occurred-at" "value" "2026-11-01T00:00:00Z"} opening)]
    (is (= ["2026-11-01T00:00:00Z" nil] ((juxt :occurred-at :default-date) dated)))
    (is (nil? (:default-date (input {"field" "quantity" "line-id" "o-0" "value" "3"} (dissoc opening :default-date)))) "later edits keep the member's date"))
  (let [add (fn [values] (operations/addition-input catalogue stocked workspace "n" (assoc values "kind" "opening") [{"item" "tee-m" "quantity" "3"}]))]
    (is (true? (:default-date (add {}))))
    (is (= ["2026-11-01T00:00:00Z" nil] ((juxt :occurred-at :default-date) (add {"occurred-at" "2026-11-01T00:00:00Z"}))))))


(deftest an-opening-is-not-sent-where-stock-already-is
  (let [pick (fn [line] (first (:lines (input {"field" "item" "line-id" "o-0" "value" "tee-m"} (assoc opening :lines [line])))))]
    (is (= "back" (:warehouse-id (pick {:line-id "o-0"}))) "the product's default, not the warehouse that has stock")
    (is (= "5" (:unit-cost (pick {:line-id "o-0" :unit-cost "5"}))) "a cost typed before the item stays")
    (is (nil? (:unit-cost (pick {:line-id "o-0" :stock-item-id "other" :unit-cost "5"}))) "another item's cost does not")))


(deftest an-opening-cost-names-its-source
  (let [price (fn [costs] (:display (cell-at (shown {:preview? true :pending [opening] :costs costs}) "o|o-0" "price")))]
    (is (= "350 ₽ · from Ozon" (price {"tee-m" {:cost "350" :source "ozon"}})))
    (is (nil? (price {"tee-m" {:cost "350" :source "tover"}})))
    (is (nil? (price {"tee-m" {:cost "340" :source "ozon"}})) "the member's own cost")))


(deftest an-accepted-opening-is-edited-never-cancelled
  (is (= ["Revisions" "Edit"] (labels (amended nil opened))))
  (is (= "not specified" (column (amended nil opened) "w|0" "price")))
  (let [model (amended nil opened :preview? true :editing ["w"])]
    (is (= ["w#1" "quantity"] ((juxt :amends :field) (:target (cell model "w|w#1-0" "quantity")))))
    (is (nil? (:target (cell model "w|w#1-0" "product"))) "it keeps its stock item")
    (is (= ["Revisions"] (labels model)) "and its lines")))


(deftest a-second-opening-links-to-the-existing-one
  (let [product   (fn [existing]
                    (cell (shown {:preview? true :pending [(assoc opening :blockers [{:line-id "o-0" :field :stock-item-id :code :second-opening :existing existing}])]})
                          "o|o-0" "product"))
        to-record (product {:record-revision-id "w#1" :record-id "w"})]
    (is (re-find #"stock-finding-error" (:className to-record)))
    (is (= "This stock item already has an opening in this warehouse." (:title to-record)))
    (is (= [["opening-existing" "Correct the existing one" nil "w"]] (map (juxt :type :label :entry :record) (:actions to-record))))
    (is (= [["x" nil]] (map (juxt :entry :record) (:actions (product {:entry-id "x"})))))))


;; 45 · Imported operations on the Operations page


(def import-sale
  {:entry-id "import:c:fbs-posting:P9" :revision 1 :kind "sale" :occurred-at (.plusSeconds at 60) :status "pending"
   :lines    [{:line-id "c:fbs-posting:P9/1" :stock-item-id "tee-m" :warehouse-id "main" :quantity 1}]})


(def ^:private sources
  [{:connection-id "c" :account-label "Shop"}])


(defn- connected
  {:malli/schema [:=> [:cat :map] :map]}
  [view]
  (shown (merge {:pending [purchase import-sale] :sources sources} view)))


(deftest no-next-step-column
  (testing "Marketplace 7 · an imported operation is an ordinary row: its connection badge, no next step and no decision groups"
    (is (= ["expand" "kind" "source" "occurred-at" "supplier" "store" "reason" "thumb" "product"] (take 9 (map :key (:columns (connected {}))))))
    (is (= ["select" "kind" "source" "occurred-at"] (take 4 (map :key (:columns (connected {:preview? true}))))))
    (is (not-any? #{"next-step"} (map :key (:columns (connected {:source "imported"})))))
    (is (not-any? :header (:rows (connected {:source "imported"}))))
    (is (= "warehouse" (get-in (connected {}) [:findingColumns :warehouse-name])) "the page marks a checked problem on its cell")))


(deftest imported-entries-carry-their-connection
  (is (= ["s"] (distinct (map :groupId (:rows (connected {}))))) "outside Preview only accepted operations")
  (let [connected #(connected (merge {:preview? true :editing ["s"]} %))
        model     (connected {})]
    (is (= ["p" (:entry-id import-sale) "s"] (distinct (map :groupId (:rows model)))))
    (is (= "Ozon · Shop" (column model (str (:entry-id import-sale) "|c:fbs-posting:P9/1") "source")))
    (is (= "" (column model "p|p-0" "source")))
    (is (nil? (:imported model)))
    (testing "the source filter keeps the operations of that source"
      (is (= [(:entry-id import-sale)] (distinct (map :groupId (:rows (connected {:source "imported"}))))))
      (is (= [(:entry-id import-sale)] (distinct (map :groupId (:rows (connected {:source "c"}))))))
      (is (= [(:entry-id import-sale)] (map :entry-id (:pending (connected {:source "c" :preview? true}))))))))


(def ^:private move-transfer
  {:entry-id          "move:c|tee-m|D1|main|back" :revision 1      :kind "transfer" :occurred-at (.plusSeconds at 120) :status "pending"
   :from-warehouse-id "main" :to-warehouse-id               "back"
   :lines             [{:line-id "1" :stock-item-id "tee-m" :quantity 5}]})


(deftest a-detected-move-carries-its-connection-and-evidence
  (let [connected #(connected (assoc % :preview? true))
        model     (connected {:pending [purchase move-transfer]
                              :moves   [{:entry-id         (:entry-id move-transfer) :connection-id "c"                    :last-agreeing-run "D1" :current-run "D2"
                                         :last-agreeing-at "2026-11-21T06:00:00Z"    :current-at    "2026-11-22T06:00:00Z"}]})
        row       (str (:entry-id move-transfer) "|1")]
    (is (= "Ozon · Shop" (column model row "source")) "a Transfer the connector proposed shows its connection")
    (is (= "Last agreeing snapshot 2026-11-21T06:00:00Z · current snapshot 2026-11-22T06:00:00Z" (:title (cell-at model row "source"))))
    (is (= "Ozon · Shop" (column (connected {:pending [move-transfer]}) row "source")) "without its evidence it still shows its connection")
    (is (= "Tover found this move by comparing stock; Ozon did not report it. Ozon has held more than Tover since 2026-11-22T06:00:00Z"
           (:title (cell-at (connected {:pending [move-transfer]
                                        :moves   [{:entry-id (:entry-id move-transfer) :connection-id "c" :current-run "D3" :surplus-at "2026-11-22T06:00:00Z"}]})
                            row "source")))
        "units that came back")))


(deftest a-covering-move-says-why-it-is-proposed
  (let [cover (assoc move-transfer :entry-id "returned:c|tee-m|:return:R1|:ozon-cluster:7")
        cell  (cell-at (connected {:preview? true :pending [cover]}) (str (:entry-id cover) "|1") "source")]
    (is (= "Ozon · Shop" (:value cell)))
    (is (= "Ozon did not say where it keeps this return. The cluster held more than the operations explain, so the return is taken to be there." (:title cell)))))


(deftest no-view-tabs
  (testing "Marketplace 7 · one Operations page: connections add no marketplace views"
    (let [html (chassis/html (:html (operations/page {:model nil :connections sources})))]
      (is (not (str/includes? html "/operations/marketplace")))
      (is (not (str/includes? html "operations-views"))))))


(deftest the-table-is-unchanged-without-connections
  (is (= ["expand" "kind" "occurred-at" "supplier" "store" "reason" "thumb" "product" "item" "article" "barcodes" "unit" "warehouse" "quantity" "price" "actions"]
         (map :key (:columns (grid false)))))
  (is (= "select" (:key (first (:columns (shown {:preview? true}))))) "Preview has the selection column first, as on the stock table")
  (is (nil? (:imported (grid false)))))


(def ^:private import-unknown
  {:entry-id "import:c:fbo-posting:P7" :revision 1 :kind "sale" :occurred-at (.plusSeconds at 90) :status "pending"
   :lines    [{:line-id        "c:fbo-posting:P7/1" :product-name "Футболка M" :article "F-1" :barcodes ["4600000000099"] :unit "pcs"
               :warehouse-name "Хоругвино"          :quantity     2}]})


(def ^:private import-supply
  {:entry-id            "import:c:supply:S1" :revision 1       :kind "transfer" :occurred-at (.plusSeconds at 100) :status "pending"
   :from-warehouse-name "Хоругвино" :to-warehouse-name "Тверь"
   :lines               [{:line-id "c:supply:S1/1" :stock-item-id "tee-m" :quantity 3}]})


(deftest import-row-shows-will-be-created
  (doseq [preview? [true]]
    (testing (str "a product and a warehouse Submit will create are labelled, preview " preview?)
      (let [model (connected {:pending [import-unknown import-supply] :preview? preview?})
            row   (str (:entry-id import-unknown) "|c:fbo-posting:P7/1")
            leg   (str (:entry-id import-supply) "|c:supply:S1/1")]
        (is (= ["Футболка M" "Хоругвино"] (map #(column model row %) ["product" "warehouse"])))
        (is (every? #(and (re-find #"operations-will-create" (:className %)) (= "Will be created on submit" (:title %)))
                    [(cell-at model row "product") (cell-at model row "warehouse") (cell-at model leg "warehouse")]))
        (is (= "Хоругвино → Тверь" (column model leg "warehouse")) "both named warehouses in the one route cell")
        (is (= ["Хоругвино" ["Хоругвино" "Тверь"]] (map #(get-in (cell-at model % "warehouse") [:editor :blank]) [row leg])) "the editor says the names while nothing is chosen")
        (is (= ["T-shirt" "M"] [(column model leg "product") (column model leg "item")]) "a resolved line has no marker")
        (is (not (re-find #"operations-will-create" (or (:className (cell-at model leg "product")) ""))))
        (is (not (str/includes? (pr-str (:rows model)) "will be created)")) "no text suffix"))))
  (let [model (connected {:pending [import-unknown] :preview? true})
        row   (str (:entry-id import-unknown) "|c:fbo-posting:P7/1")]
    (is (= ["Футболка M" ""] [(:value (cell-at model row "product")) (:value (cell-at model row "warehouse"))]) "editors start from the name and no choice")
    (is (= "goods" (get-in (cell-at model row "product") [:editor :type])) "the product cell picks the stock item")
    (is (:readOnly (cell-at model row "item")))))


(deftest imported-rows-show-ozon-columns
  (let [row      (str (:entry-id import-unknown) "|c:fbo-posting:P7/1")
        listings {"c:fbo-posting:P7/1" {:number "P7" :sku "123" :barcode "460000" :article "beret-ol" :name "Берет оливковый"}}
        model    (connected {:pending [purchase import-unknown] :listings listings :preview? true})
        keys     ["ozon-number" "ozon-sku" "ozon-barcode" "ozon-article" "ozon-name"]]
    (is (= ["P7" "123" "460000" "beret-ol" "Берет оливковый"] (map #(column model row %) keys)))
    (is (every? :readOnly (map #(cell-at model row %) keys)))
    (is (= ["" "" "" "" ""] (map #(column model "p|p-0" %) keys)) "a member's row has none")
    (is (= ["ozon-number" "ozon-sku" "ozon-barcode" "ozon-article" "ozon-name" "actions"] (take-last 6 (map :key (:columns model)))))
    (is (= ["Ozon number" "Ozon SKU" "Ozon barcode" "Ozon article" "Ozon name"] (map #(some (fn [c] (when (= % (:key c)) (:label c))) (:columns model)) keys)))
    (is (= [{:text "Ozon: ПВЗ_1"}] (:notes (cell-at (connected {:pending [import-unknown] :listings (assoc-in listings ["c:fbo-posting:P7/1" :place] "ПВЗ_1") :preview? true}) row "warehouse")))
        "goods in the returns warehouse say where they lie")
    (is (= "F-1" (column model row "article")) "an unresolved line shows the Ozon article")
    (is (not-any? #{"ozon-sku"} (map :key (:columns (grid false)))) "no connection, no Ozon columns")))


(deftest a-name-tover-knows-shows-the-existing-record
  (testing "Marketplace 7 · a name acceptance resolves to an existing record shows that record, not (will be created)"
    (let [named (fn [product warehouse]
                  (let [entry (assoc-in import-unknown [:lines 0] (merge (first (:lines import-unknown)) {:product-name product :warehouse-name warehouse}))
                        model (connected {:pending [entry] :preview? true})
                        row   (str (:entry-id entry) "|c:fbo-posting:P7/1")]
                    (map #(let [c (cell-at model row %)] (str (or (:display c) (:value c)) (when (re-find #"operations-will-create" (or (:className c) "")) " +")))
                         ["product" "warehouse"])))]
      (is (= ["T-shirt" "Хоругвино +"] (named "  t-shirt " "Хоругвино")) "the product matches by name, case and spacing aside")
      (is (= ["Футболка M +" "Main"] (named "Футболка M" "MAIN")) "the warehouse matches by name")
      (is (= ["Футболка M +" "Хоругвино +"] (named "Футболка M" "Хоругвино")) "neither matches")
      (is (= "Old (archived)" (second (named "Футболка M" "old"))) "an archived match is the archived record, which blocks"))))


(deftest a-new-item-of-a-known-product-is-marked
  (testing "Board 32a · an Ozon line whose name is a product Tover has creates only the stock item, so «Позиция» is marked"
    (let [created (fn [line]
                    (let [entry (update-in import-unknown [:lines 0] merge line)
                          model (connected {:pending [entry] :preview? true})
                          row   (str (:entry-id entry) "|c:fbo-posting:P7/1")]
                      (map #(boolean (re-find #"operations-will-create" (str (:className (cell-at model row %))))) ["product" "item"])))]
      (is (= [false true] (created {:product-name "  t-shirt "})))
      (is (= [false false] (created {:product-name "T-shirt" :variant-label "m"})) "a variant the product has is that stock item")
      (is (= [true false] (created {:product-name "Футболка M"})) "a new product carries the marker itself"))))


(deftest an-imported-row-notes-its-proposal
  (let [entry    (:entry-id import-unknown)
        row      (str entry "|c:fbo-posting:P7/1")
        model    (fn [pending imports] (connected {:pending [pending] :imports imports :preview? true}))
        found    {:source-operation-id "c:fbo-posting:P7" :entry-id entry
                  :missing             "[\"receiving warehouse\",\"actual time\",\"line quantity\"]"
                  :findings            "[\"Ozon listing changed: item-archived active → archived\",\"Compensated by Ozon\"]"}
        missing? #(boolean (re-find #"stock-finding-missing" (or (:className %) "")))]
    (testing "Marketplace 7 · the proposal's findings are on the source cell"
      (let [cell (cell-at (model import-unknown [found]) row "source")]
        (is (= "Ozon listing changed: item-archived active → archived\nCompensated by Ozon" (:title cell)))
        (is (re-find #"stock-finding-warning" (:className cell)))))
    (testing "a missing fact marks its empty cell, with no Missing text"
      (let [m     (model (-> import-unknown (dissoc :occurred-at) (update-in [:lines 0] dissoc :warehouse-name :quantity)) [found])
            cells (map #(cell-at m row %) ["occurred-at" "warehouse" "quantity"])]
        (is (every? missing? cells))
        (is (every? #(re-find #"stock-finding " (:className %)) cells))
        (is (not-any? #(re-find #"Missing" (str (:title %))) (cons (cell-at m row "source") cells)))))
    (testing "a fact the member filled is not marked"
      (is (not-any? missing? (map #(cell-at (model import-unknown [found]) row %) ["occurred-at" "warehouse" "quantity"]))))
    (testing "nothing to note: the plain badge"
      (let [cell (cell-at (model import-unknown [(assoc found :missing "[]" :findings "[]")]) row "source")]
        (is (nil? (:title cell)))
        (is (= "operations-source" (:className cell)))))))


(deftest a-transfer-marks-the-missing-side
  (let [entry (dissoc import-supply :from-warehouse-name)
        found {:source-operation-id "c:supply:S1" :entry-id (:entry-id entry) :missing "[\"warehouse\"]" :findings "[]"}
        m     (connected {:pending [entry] :imports [found] :preview? true})
        row   (str (:entry-id entry) "|c:supply:S1/1")
        class #(str (:className (cell-at m % "warehouse")))]
    (is (re-find #"stock-finding-missing" (class row)) "the route with an empty from warehouse")
    (is (= "— → Тверь" (column m row "warehouse")))
    (is (= 1 (count (filter #(re-find #"stock-finding-missing" (str (:className %))) (mapcat :cells (:rows m))))))
    (is (not (re-find #"stock-finding-missing" (str (:className (cell-at (connected {:pending [import-supply] :imports [found] :preview? true}) row "warehouse")))))
        "both sides named: not marked")))


(deftest a-prefilled-warehouse-is-marked-with-its-origin
  (let [entry   (-> import-supply (dissoc :from-warehouse-name) (assoc :from-warehouse-id "main"))
        found   {:source-operation-id "c:supply:S1" :entry-id (:entry-id entry) :missing "[]" :findings "[]"}
        row     (str (:entry-id entry) "|c:supply:S1/1")
        cell    (fn [entry prefilled at]
                  (cell-at (connected {:pending [entry] :imports [(assoc found :prefilled prefilled)] :preview? true}) at "warehouse"))
        marked? #(boolean (re-find #"operations-prefilled" (str (:className %))))]
    (testing "a default warehouse"
      (let [c (cell entry "{\"from-warehouse\":{\"origin\":\"default\",\"warehouse-id\":\"main\"}}" row)]
        (is (marked? c))
        (is (= "From warehouse: Prefilled from the default warehouse" (:title c)) "the tooltip names the side")))
    (testing "the last accepted supply's source"
      (is (= "From warehouse: Prefilled from the last accepted supply"
             (:title (cell entry "{\"from-warehouse\":{\"origin\":\"last-supply\",\"warehouse-id\":\"main\"}}" row)))))
    (testing "a changed value is not marked"
      (is (not (marked? (cell (assoc entry :to-warehouse-id "main" :from-warehouse-id "back") "{\"from-warehouse\":{\"origin\":\"default\",\"warehouse-id\":\"main\"}}" row)))
          "the same warehouse on the other side is not the prefilled one")
      (is (not (marked? (cell (assoc entry :from-warehouse-id "back") "{\"from-warehouse\":{\"origin\":\"default\",\"warehouse-id\":\"main\"}}" row)))
          "a member who picked another warehouse removed the mark"))
    (testing "rows without a prefill are plain"
      (is (not (marked? (cell entry nil row)))))))


(deftest picking-clears-the-ozon-name
  (let [line-id (:line-id (first (:lines import-unknown)))
        line    #(first (:lines (input % import-unknown)))]
    (is (= {:line-id line-id :stock-item-id "tee-m" :warehouse-name "Хоругвино" :quantity "2"}
           (line {"field" "item" "line-id" line-id "value" "tee-m"}))
        "an item replaces the listing; the Ozon warehouse is kept, never prefilled over")
    (is (= {:line-id line-id :product-name "Футболка M" :article "F-1" :barcodes ["4600000000099"] :unit "pcs" :warehouse-id "back" :quantity "2"}
           (line {"field" "warehouse" "line-id" line-id "value" "back"}))))
  (let [entry #(input % import-supply)]
    (is (= ["main" nil "Тверь"] ((juxt :from-warehouse-id :from-warehouse-name :to-warehouse-name) (entry {"field" "from-warehouse" "value" "main"}))))
    (is (= [nil "Хоругвино" "back" nil] ((juxt :from-warehouse-id :from-warehouse-name :to-warehouse-id :to-warehouse-name) (entry {"field" "to-warehouse" "value" "back"}))))
    (is (= ["Хоругвино" "Тверь"] ((juxt :from-warehouse-name :to-warehouse-name) (entry {"field" "quantity" "line-id" "c:supply:S1/1" "value" "4"})))
        "another edit keeps the Ozon warehouses")))


(deftest a-defect-is-never-offered-defective-items
  (testing "Board 23 · a defect starts from a Regular item; every other kind may take a Defective one"
    (let [defective (for [n (range 25)]
                      {:stock-item-id (str "tee-" n "~defect") :product-id "tee" :variant-label (str n " · defect") :unit "pcs" :status "active" :condition "defective"})
          facts     (update catalogue :stock-items #(concat defective %))
          values    (fn [kind] (set (map :value (:options (operations/item-options facts "T-s" kind)))))]
      (is (= #{"tee-m" "product:tee"} (values "defect")) "they do not use up the list's limit either")
      (is (contains? (values "sale") "tee-0~defect"))
      (is (contains? (values nil) "tee-0~defect")))))


(deftest the-unfinished-addition-belongs-to-a-member
  (testing "Board 18 · the browser keeps it by member, so another account in the same browser does not see it"
    (let [member #uuid "00000000-0000-0000-0000-000000000011"]
      (is (= (str member) (get-in (operations/workbench {:workspace-id workspace :user-id member :model {} :connections []}) [1 :data-user-id]))))))


(deftest a-product-pick-prefills-the-variant
  (testing "Round 2 · the goods picker offers the product as a new variant besides its stock items"
    (is (= [{:value "tee-m" :label "T-shirt / M · T-100"} {:value "product:tee" :label "T-shirt — new variant" :newItem true}]
           (:options (operations/item-options catalogue "T-s" nil)))))
  (let [line-id (:line-id (first (:lines import-unknown)))
        pick    (fn [saved value & [listing]] (first (:lines (input (merge {"field" "item" "line-id" line-id "value" value} listing) saved))))
        ozon    {"listing-article" "beret-ol" "listing-barcodes" "460000"}
        product (pick import-unknown "product:tee" ozon)]
    (is (= {:line-id        line-id     :product-id "tee" :variant-label "beret-ol" :article "beret-ol" :barcodes ["460000"] :unit "pcs"
            :warehouse-name "Хоругвино" :quantity   "2"}
           product)
        "the Ozon article becomes the new variant; the Ozon name is gone")
    (is (= {:line-id        line-id     :product-id "tee" :variant-label "F-1" :article "F-1" :barcodes ["4600000000099"] :unit "pcs"
            :warehouse-name "Хоругвино" :quantity   "2"}
           (pick import-unknown "product:tee"))
        "without listing facts the line's own article and barcodes stay")
    (let [item  (pick (assoc import-unknown :lines [product]) "tee-m" ozon)
          again (pick (assoc import-unknown :lines [item]) "product:tee" ozon)]
      (is (= {:line-id line-id :stock-item-id "tee-m" :warehouse-name "Хоругвино" :quantity "2"} item) "a stock item clears the variant fields")
      (is (= product again) "picking the product again refills them from the listing"))
    (is (= "Berets" (:variant-label (first (:lines (input {"field" "variant-label" "line-id" line-id "value" "Berets"}
                                                          (assoc import-unknown :lines [product]))))))
        "the member may rename the variant")
    (let [model (connected {:pending [purchase (assoc import-unknown :lines [product])] :preview? true})
          row   (str (:entry-id import-unknown) "|" line-id)
          cell  (cell-at model row "item")]
      (is (= ["T-shirt" "beret-ol"] [(column model row "product") (:value cell)]))
      (is (= ["text" "variant-label"] [(get-in cell [:editor :type]) (get-in cell [:target :field])]) "«Позиция» is editable")
      (is (re-find #"operations-will-create" (:className cell)) "the variant will be created")
      (is (:readOnly (cell-at model "p|p-0" "item")) "a picked stock item's variant stays read-only"))
    (testing "a new stock item takes its unit in the table; an existing item keeps its own"
      (let [unit  #(:unit (first (:lines (input {"field" "unit" "line-id" line-id "value" %2} (assoc import-unknown :lines [%1])))))
            model (connected {:pending [purchase (assoc import-unknown :lines [product])] :preview? true})
            cell  (cell-at model (str (:entry-id import-unknown) "|" line-id) "unit")]
        (is (= "kg" (unit product "kg")))
        (is (nil? (unit (assoc (dissoc product :product-id :unit) :stock-item-id "tee-m") "kg")))
        (is (= ["select" "unit" "pcs"] [(get-in cell [:editor :type]) (get-in cell [:target :field]) (:value cell)]))
        (is (:readOnly (cell-at model "p|p-0" "unit")) "a picked stock item's unit stays read-only")))))


(deftest an-existing-variant-shows-in-the-item-cell
  (let [line-id (:line-id (first (:lines import-unknown)))
        row     (str (:entry-id import-unknown) "|" line-id)
        cell    (fn [label article]
                  (let [line (cond-> (-> (first (:lines import-unknown)) (dissoc :product-name :article) (assoc :product-id "tee" :variant-label label))
                               article (assoc :article article))]
                    (cell-at (connected {:pending [(assoc import-unknown :lines [line])] :preview? true}) row "item")))
        created #(boolean (re-find #"operations-will-create" (str (:className %))))]
    (testing "Board 17, 2026-12-02 · label and article match: the existing variant, nothing created"
      (let [c (cell " m " "T-100")]
        (is (not (created c)))
        (is (not (re-find #"stock-finding" (str (:className c)))))
        (is (= "text" (get-in c [:editor :type])) "still renamable")))
    (testing "label matches, article differs: marked, naming the existing variant's article"
      (let [c (cell "M" "F-1")]
        (is (not (created c)))
        (is (re-find #"stock-finding" (str (:className c))))
        (is (= "T-shirt / M already has article T-100. Pick that stock item, or rename the variant." (:title c)))))
    (is (created (cell "L" "F-1")) "no match: will be created")))


(deftest the-listing-facts-come-from-the-server-only
  (testing "Review fix · values a client sent are dropped; the listing's barcodes stay separate, zeros left out"
    (is (= {"field" "item" "listing-article" "beret-ol" "listing-barcodes" "4600000000011,4600000000028"}
           (@#'operations/listing-values {"field" "item" "listing-article" "forged" "listing-barcodes" "1"}
                                         {:article "beret-ol" :barcodes ["4600000000011" "4600000000028"]})))
    (is (= {"field" "item"} (@#'operations/listing-values {"field" "item" "listing-barcodes" "1"} nil))))
  (let [line-id (:line-id (first (:lines import-unknown)))]
    (is (= ["4600000000011" "4600000000028"]
           (:barcodes (first (:lines (input {"field"            "item" "line-id" line-id "value" "product:tee" "listing-article" "beret-ol"
                                             "listing-barcodes" "4600000000011,4600000000028"}
                                            import-unknown))))))))


(deftest the-source-select-is-one-node
  (let [options #(map (fn [[_ {:keys [value selected]} label]] [value selected label]) (drop 2 %))
        one     (operations/source-select {:connections [{:connection-id "c-1" :account-label "Shop"}] :source "imported"})
        two     (operations/source-select {:connections [{:connection-id "c-1" :account-label "Shop"} {:connection-id "c-2" :account-label "Other"}]
                                           :source      "c-2"})]
    (is (= :select.operations-source (first one)))
    (is (= [["" false "All operations"] ["member" false "User-made"] ["imported" true "From Ozon"]] (options one))
        "one connection: no option of its own")
    (is (= [["" false] ["member" false] ["imported" false] ["c-1" false] ["c-2" true]] (map (partial take 2) (options two))))
    (is (= "Ozon · Other" (last (last two))) "the connection reads as its rows do")
    (is (= "member" (operations/source-of "member" [])))
    (is (nil? (operations/source-select {:connections []})))))


(deftest member-filter-and-type-title
  (is (= ["p" "s"] (distinct (map :groupId (:rows (connected {:source "member" :preview? true :editing ["s"]}))))))
  (is (= "Type" (some #(when (= "kind" (:key %)) (:label %)) (:columns (connected {}))))))


(deftest calculated-openings-carry-their-connection
  (testing "pending, its amendment and the accepted record"
    (let [id    (provenance/opening-entry-id "c" "tee-m")
          entry {:entry-id id :revision 1 :kind "opening" :occurred-at at :status "pending" :lines [{:line-id (str id "|:ozon-cluster:7") :stock-item-id "tee-m" :warehouse-id "main" :quantity 15}]}
          label #(column %1 %2 "source")]
      (is (= "Ozon · Shop" (label (connected {:pending [entry] :preview? true}) (str id "|" id "|:ozon-cluster:7"))))
      (is (= [id] (distinct (map :groupId (:rows (connected {:pending [purchase entry] :preview? true :source "c"}))))))
      (is (= {:connection-id "c" :connection-label "Ozon · Shop"} (#'operations/connector-source {:sources sources} {:entry-id (provenance/opening-correction-id id 1)}))))))


(deftest a-calculated-opening-shows-its-calculation
  (let [id      (provenance/opening-entry-id "c" "tee-m")
        line-id (str id "|:ozon-cluster:7")
        row     (str id "|" line-id)
        terms   {:current 10 :sold 7 :removed 0 :returned 2 :supplied 0}
        shown   (fn [quantity calculation & [line]]
                  (connected {:pending      (into [{:entry-id id :revision 1 :kind "opening" :occurred-at at :status "pending"
                                                    :lines    [(merge {:line-id line-id :stock-item-id "tee-m" :warehouse-id "main" :quantity quantity} line)]}]
                                                  (map #(assoc import-sale :entry-id %)) ["import:c:supply:2000074525709" "import:c:fbo-posting:77-1"])
                              :preview?     true
                              :calculations {:lines {line-id (merge {:terms terms :opening 15 :reasons []} calculation)} :counted []}}))
        notes   #(mapv :text (:notes (cell-at % row "product")))]
    (is (= ["now 10 + sold 7 − returned 2 = 15" "after all operations: 10"] (notes (shown 15 {}))))
    (is (= ["now 10 + sold 7 − returned 2 = 15" "calculated: 15"] (notes (shown 12 {}))) "a member's own quantity")
    (is (= ["now 10 + taken out 3 − supplied 4 = 9" "after all operations: 10"]
           (notes (shown 9 {:terms {:current 10 :sold 0 :removed 3 :returned 0 :supplied 4} :opening 9}))))
    (is (= [] (notes (shown 10 {:terms {:current 10 :sold 0 :removed 0 :returned 0 :supplied 0} :opening 10}))) "nothing to explain")
    (testing "a check names its reasons, a link to the operation while there is one"
      (let [model (shown 15 {:reasons [{:reason "missing quantity" :source "c:supply:2000074525709"} {:reason "missing time" :source "c:fbo-posting:77-1"}
                                       {:reason "return without warehouse" :source "c:return:5"}]})
            cell  (cell-at model row "product")]
        (is (= ["now 10 + sold 7 − returned 2 = 15" "check: supply 2000074525709 has no accepted quantity" "check: operation 77-1 has no time"
                "check: goods sold more than 30 days ago were returned"]
               (notes model))
            "no promise of the final stock")
        (is (= [nil "import:c:supply:2000074525709" "import:c:fbo-posting:77-1" nil] (map (comp :entry :action) (:notes cell))))
        (is (str/includes? (:className (cell-at model row "quantity")) "stock-finding-warning"))))
    (testing "a warehouse in no cluster shows its Ozon name until the member picks one"
      (is (= "Ozon: NEW_RFC" (:placeholder (cell-at (shown 3 {:place-name "NEW_RFC"} {:warehouse-id nil}) row "warehouse")))))))


(deftest discarding-a-counted-operation-asks-first
  (let [discard (fn [counted]
                  (some #(when (= "operation-discard" (:type %)) %)
                        (mapcat :actions (mapcat :cells (filter #(= (:entry-id import-sale) (:groupId %))
                                                                (:rows (connected {:preview? true :calculations {:lines {} :counted counted}})))))))]
    (is (= (reduce + (map :quantity (:lines import-sale))) (:counted (discard [(:entry-id import-sale)]))))
    (is (nil? (:counted (discard []))))))


(deftest a-cost-fills-every-cluster-of-a-calculated-opening
  (let [entry (fn [id] {:entry-id id :kind "opening" :lines [{:line-id "a" :stock-item-id "tee-m" :warehouse-id "main"} {:line-id "b" :stock-item-id "tee-m" :unit-cost "1"}
                                                             {:line-id "x" :stock-item-id "other"}]})
        typed (fn [id] (map :unit-cost (:lines (operations/operation-input catalogue {} (random-uuid) id 1 {"field" "price" "value" "350" "line-id" "a"} (entry id)))))]
    (is (= ["350" "350" nil] (typed (provenance/opening-entry-id "c" "tee-m"))))
    (is (= ["350" "1" nil] (typed "own")))))


(deftest normal-mode-lists-accepted-only
  (testing "a new pending operation shows only in Preview; an accepted one with a pending revision keeps accepted → pending"
    (let [edit  {:entry-id "e" :revision 1 :kind "sale" :occurred-at at :store-id "web" :status "pending" :amends "s#1"
                 :lines    [{:line-id "s#1-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 2 :unit-price "150.00"}]}
          model (shown {:pending [purchase edit]})]
      (is (= ["s|s#1-0"] (map :id (:rows model))))
      (is (= ["3" "2"] ((juxt :before :value) (cell-at model "s|s#1-0" "quantity"))))
      (is (= #{"p" "e"} (set (map :entry-id (:pending model)))) "the eye button still counts every pending entry"))
    (is (some #(= "p|p-0" (:id %)) (:rows (shown {:preview? true}))))))


(deftest ozon-columns-only-in-preview
  (let [listings {"c:fbo-posting:P7/1" {:sku "123" :barcode "460000" :article "beret-ol" :name "Берет оливковый"}}]
    (is (not-any? #(str/starts-with? % "ozon-") (map :key (:columns (connected {:listings listings})))))
    (is (some #{"ozon-sku"} (map :key (:columns (connected {:listings listings :preview? true})))))))


(deftest the-expanded-row-shows-the-ozon-listing
  (let [details (#'operations/provenance-details
                  {:label {:item {"tee-m" "T-shirt M"}} :actors {}}
                  {:source-operation-id "c:fbs-posting:P1" :connection-id "c"   :connection-label "Ozon · Shop" :revision    1
                   :accepted-by         "m" :automatic                    false :edited           false         :accepted-at "2026-11-20T10:00:00Z" :later-revisions []
                   :mappings            [{:external-product-id "c:100" :listing "Берет" :mapping-revision 1 :stock-item-id "tee-m"
                                          :ozon                {:sku "123" :barcode "460000" :article "beret-ol" :name "Берет оливковый" :image ""}}]})]
    (is (= ["Берет → T-shirt M · mapping revision 1 · SKU 123 · Barcode 460000 · Article beret-ol"] (:lines details)))))


(deftest the-thumbnail-has-its-own-column
  (is (= "https://cdn1.ozone.ru/tee.jpg" (:image (cell-at (shown {:images {"tee-m" "https://cdn1.ozone.ru/tee.jpg"}}) "s|0" "thumb"))))
  (is (nil? (:image (cell-at (shown {:images {"tee-m" "https://cdn1.ozone.ru/tee.jpg"}}) "s|0" "product"))) "not inside the product cell")
  (is (nil? (:image (cell-at (shown {}) "s|0" "thumb"))))
  (is (= {:key "thumb" :label "" :width 36} (some #(when (= "thumb" (:key %)) %) (:columns (shown {}))))
      "no title, sorting or filter")
  (let [row      (str (:entry-id import-unknown) "|c:fbo-posting:P7/1")
        listings {"c:fbo-posting:P7/1" {:sku "1" :barcode "" :article "F-1" :name "Футболка M" :image "https://cdn1.ozone.ru/f.jpg"}}]
    (is (= "https://cdn1.ozone.ru/f.jpg" (:image (cell-at (connected {:pending [import-unknown] :listings listings :preview? true}) row "thumb")))
        "an unresolved Ozon line takes its listing's picture")))


;; Server pages: the whole table stays on the server; the browser gets windows of it.


(defn- view
  "Renders the operations view `id` for `input` as member `user`, returning its signal parsed."
  {:malli/schema [:=> [:cat :qualified-keyword :map :uuid :keyword] :map]}
  [id input user signal]
  (let [{:bel/keys [query] render :bel/fn} (bel/get-view id)]
    (charred/read-json (get-in (render (query {:user-id user :request {:tover/identity {:workspace-id workspace}}} input)) [:data signal])
                       :key-fn keyword)))


(def ^:private owner #uuid "00000000-0000-0000-0000-000000000011")


(defn- many
  "A pending purchase per n, each with two lines, for a table longer than one window."
  {:malli/schema [:=> [:cat :int] [:vector :map]]}
  [n]
  (vec (for [i (range n)]
         (assoc purchase :entry-id (format "p%03d" i) :occurred-at (.plusSeconds at i)
                :lines [{:line-id (str "a" i) :stock-item-id "tee-m" :warehouse-id "main" :quantity 1}
                        {:line-id (str "b" i) :stock-item-id "tee-m" :warehouse-id "back" :quantity 1}]))))


(deftest windows-never-split-an-operation
  (let [model (shown {:pending (many 150) :preview? true})
        first (operations/page-window model 0 nil)
        next  (operations/page-window model 199 nil)]
    (is (= 300 (count (:rows model))))
    (is (= {:start 0 :end 200 :totalRows 300 :windowSize 200} (:viewport first)))
    (is (= {:start 198 :end 300 :totalRows 300 :windowSize 200} (:viewport next)) "row 199 is the second line of an operation")
    (is (= (subvec (vec (:rows model)) 198 300) (:rows next)))
    (is (every? #(< -1 (:row %) 102) (:merges next)) "merges count from the window's first row")
    (is (= 134 (get-in (operations/page-window model 0 "p100|a100") [:viewport :start])) "a window around a row")))


(deftest refreshes-keep-shown-operations-in-place
  (let [order #(distinct (map :groupId (:rows %)))
        a     (assoc purchase :entry-id "a" :occurred-at (.plusSeconds at 1))
        b     (assoc purchase :entry-id "b" :occurred-at (.plusSeconds at 2))
        c     (assoc purchase :entry-id "c" :occurred-at (.plusSeconds at 3))
        moved (assoc b :occurred-at at)]
    (is (= ["b" "a" "c"] (order (shown {:pending [a moved c] :preview? true}))) "the server's order")
    (is (= ["a" "b" "c"] (order (shown {:pending [a moved c] :preview? true :shown {"a" 0 "b" 1 "c" 2}}))) "an edited date keeps its place")
    (is (= ["a" "n" "b" "c"] (order (shown {:pending [a (assoc b :entry-id "n" :occurred-at (.plusSeconds at 1)) b c] :preview? true
                                            :shown   {"a" 0 "b" 1 "c" 2}})))
        "a new one follows its server neighbour")))


(deftest the-browser-gets-one-window-and-only-its-member-reads-the-rest
  (with-redefs [operations/table-model (fn [_ view] (shown (assoc view :pending (many 150)
                                                                  :accepted [(assoc (first accepted) :revisions [(assoc (first accepted) :revision 1)])])))]
    (let [input  {:requestId "t" :preview true}
          table  (:model (view ::operations/table input owner :_operationsTableJson))
          id     (:snapshot table)
          window (view ::operations/table-window {:requestId "w" :snapshot id :start 200} owner :_operationsWindowJson)]
      (is (= 200 (count (:rows table))) "the first window only")
      (is (nil? (:revisions table)))
      (is (= 150 (count (:selectable table))) "Select all ticks every pending operation")
      (is (every? :shown (:pending table)))
      (is (= {:start 200 :end 300 :totalRows 300 :windowSize 200} (get-in window [:window :viewport])))
      (is (= ["Main" "Back"] (:values (view ::operations/filter-values {:requestId "v" :snapshot id :key "warehouse"} owner :_operationsValuesJson))))
      (testing "another member reads nothing of it"
        (is (nil? (:window (view ::operations/table-window {:requestId "w" :snapshot id :start 0} #uuid "00000000-0000-0000-0000-000000000099" :_operationsWindowJson))))
        (is (= [] (:values (view ::operations/filter-values {:requestId "v" :snapshot id :key "warehouse"} #uuid "00000000-0000-0000-0000-000000000099" :_operationsValuesJson)))))
      (testing "a refresh opens where the grid shows rows"
        (is (= {:start 150 :end 300 :totalRows 300 :windowSize 200}
               (:viewport (:model (view ::operations/table (assoc input :start 150 :previous id) owner :_operationsTableJson))))))
      (testing "the operation to show opens the first window"
        (let [focused (:model (view ::operations/table (assoc input :anchor "p120") owner :_operationsTableJson))]
          (is (= "p120|a120" (:focusRowId focused)))
          (is (some #(= "p120|a120" (:id %)) (:rows focused)))))
      (testing "the revisions of an accepted operation are read when opened"
        (let [normal (:model (view ::operations/table {:requestId "n" :preview false} owner :_operationsTableJson))
              row    (some #(when (= "item-history" (:type %)) (:row %)) (mapcat :actions (mapcat :cells (:rows normal))))]
          (is (= [1] (map :revision (:revisions (view ::operations/history {:requestId "h" :snapshot (:snapshot normal) :id "s" :row row} owner :_operationsHistoryJson)))))
          (is (nil? (:revisions (view ::operations/history {:requestId "h" :snapshot (:snapshot normal) :id "s" :row "gone"} owner :_operationsHistoryJson)))
              "a row no longer shown closes the panel"))))))


(deftest preview-says-what-to-accept-first
  (let [status   {"c" {:opening-stock "proposed" :openings-pending 2} "d" {:opening-stock "loading"} "e" {}}
        messages (fn [& ids]
                   (with-redefs [runtime/read-model (fn [_ _ {:keys [connection-id]}] (or (status connection-id) (throw (ex-info "Unreadable" {}))))]
                     (operations/opening-messages {} (mapv #(hash-map :connection-id % :account-label (str "Shop " %)) ids))))]
    (is (= [{:connection-id "c" :text "Accept the opening stock first: 2 items" :show true :source "imported" :kind "Opening"}] (messages "c")))
    (is (= [{:connection-id "c" :text "Ozon · Shop c: Accept the opening stock first: 2 items" :show true :source "c" :kind "Opening"}
            {:connection-id "d" :text "Ozon · Shop d: Loading data from Ozon. Opening stock appears once the load is finished." :source "d" :kind "Opening"}]
           (messages "c" "d" "e" "gone")) "one per store, none for a store with nothing to say")))


(deftest select-cells-name-the-tables-shared-lists
  (let [model (shown {:preview? true})]
    (is (= {:type "select" :allowEmpty true :choices "warehouses"} (:editor (cell-at model "p|p-0" "warehouse"))))
    (is (= ["" "back" "main"] (map :value (get-in model [:selectOptions "warehouses"]))) "active ones, by name")
    (testing "an archived value keeps its own options, so it still shows"
      (let [model (shown {:preview? true :pending [(assoc-in purchase [:lines 0 :warehouse-id] "old")]})]
        (is (= ["" "back" "main" "old"] (map :value (:options (:editor (cell-at model "p|p-0" "warehouse"))))))
        (is (nil? (:choices (:editor (cell-at model "p|p-0" "warehouse")))))))))


(deftest ozon-write-off-reasons-read-in-the-members-language
  (binding [i18n/*locale* "ru"]
    (let [entry    (fn [reason] {:entry-id "w" :revision 1 :kind "write-off" :occurred-at at :reason reason
                                 :lines    [{:line-id "w-0" :stock-item-id "tee-m" :warehouse-id "main" :quantity 1}]})
          accepted {:record-id "a" :record-revision-id "a#1" :kind "write-off" :occurred-at at :reason proposals/disposed-reason
                    :lines     [{:position 0 :stock-item-id "tee-m" :warehouse-id "main" :quantity-change -1}]}]
      (is (= "недостача при приёмке Ozon" (:value (cell-at (pending-grid (entry proposals/shortage-reason)) "w|w-0" "reason"))))
      (is (= "утилизировано Ozon" (:value (cell-at (shown {:pending [] :accepted [accepted]}) "a|0" "reason"))))
      (is (= "Disposed by Ozon, box 4" (:value (cell-at (pending-grid (entry "Disposed by Ozon, box 4")) "w|w-0" "reason")))
          "a member's own text stays as typed"))))


(deftest columns-that-cannot-be-hidden
  (doseq [preview? [true false]]
    (is (= ["kind" "occurred-at" "product" "item"] (map :key (filter :required (:columns (shown {:preview? preview?}))))))))
