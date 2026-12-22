(ns tover.inventory.operations.web
  "Board chapters 18–25 · The operations page: every operation kind as one editable table, a group of rows per
  operation. A transfer or defect line shows as a red leaving row and a green entering row; production inputs are red
  and outputs green. Pending operations are shared drafts saved on each cell commit; Preview ticks the ones to submit, and
  Submit reviews and accepts them through the stock page's review and accept. Outside Preview the table is
  read-only. Chapters 26–28: an edit of an accepted operation saves a pending revision, Cancel a pending cancellation
  and Copy a new operation. The browser side is `operations-workbench` in `operations.js`."
  (:require
    [bel.core :refer [defaction defpage defview]]
    [bel.expressions :refer [->expr]]
    [bel.runtime :as runtime]
    [charred.api :as charred]
    [clojure.string :as str]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.actors :as actors]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.movements :as movements]
    [tover.inventory.references :as references]
    [tover.inventory.stock-items.model :as stock-items]
    [tover.inventory.stock.model :as stock]
    [tover.inventory.valuation :as valuation]
    [tover.inventory.web :as web]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.openings.web :as openings]
    [tover.marketplace.operations.proposals :as proposals]
    [tover.marketplace.operations.steps :as steps]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.shared.i18n :as i18n]
    [tover.shared.schema :as schema]
    [tover.shared.ui.core :as ui]
    [tover.workspaces.currency.model :as currency])
  (:import
    [java.util Currency Locale]))


(def ^:private access
  {:tover/access :workspace})


(defn- json
  {:malli/schema [:=> [:cat :any] :string]}
  [value]
  (charred/write-json-str value))


(defn- decimal
  {:malli/schema [:=> [:cat :any] [:maybe decimal?]]}
  [value]
  (try (some-> value str str/trim not-empty bigdec) (catch NumberFormatException _ nil)))


(defn- by
  {:malli/schema [:=> [:cat :keyword [:maybe [:sequential :map]]] :map]}
  [k rows]
  (into {} (map (juxt k identity)) rows))


(defn- active?
  {:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  [row]
  (= "active" (:status row)))


;; Saving one cell edit


(defn warehouse-prefill
  "The warehouse a chosen item fills in: its only warehouse with stock, then (sale, customer return) the store's
  default, then the product's default; each only when active."
  {:malli/schema [:=> [:cat :map :map :string [:maybe :string] :string] [:maybe :string]]}
  [{:keys [warehouses stock-items products stores]} stocked kind store-id item-id]
  (let [open?   (set (keep #(when (active? %) (:warehouse-id %)) warehouses))
        held    (filter open? (stocked item-id))
        store   (when (#{"sale" "customer-return"} kind) (:default-warehouse-id ((by :store-id stores) store-id)))
        product (:default-warehouse-id ((by :product-id products) (:product-id ((by :stock-item-id stock-items) item-id))))]
    (cond (= 1 (count held)) (first held)
          (open? store) store
          (open? product) product)))


(defn operation-input
  "The `Save Shared Inventory Entry` input after one edit of an operation: `values` name the `field`, its `value`,
  the `line-id` of a line field and, for a typed supplier, `referenceName`. The saved entry keeps the rest.
  Fields: create, occurred-at, reason, supplier, store, counterparty (`supplier:<id>` or `store:<id>`),
  from-warehouse, to-warehouse, route (`from|to`), direction, amount, add-line (`value` is a production side), remove, item, warehouse,
  quantity, price; cancel (of the accepted operation `saved` amends); copy (`value` is the time, `saved` the operation
  copied and `copies` its id). A `line-id` the entry does not have starts a line, on the given `side` of a production."
  {:malli/schema [:=> [:cat :map :map :uuid :string :int :map [:maybe :map]] :map]}
  [{:keys [stock-items suppliers] :as catalogue} stocked workspace-id entry-id revision values saved]
  (let [v       #(some-> (get values %) str/trim not-empty)
        kind    (or (:kind saved) (v "kind"))
        value   (v "value")
        line-id (v "line-id")
        put     (fn [m k x] (if x (assoc m k x) (dissoc m k)))
        mine?   #(= line-id (:line-id %))
        lines   (mapv #(cond-> % (:quantity %) (update :quantity str)) (:lines saved))
        line    (or (some #(when (mine? %) %) lines) (put {:line-id line-id} :side (v "side")))
        change  (fn [f] (let [l (f line)] (if (some mine? lines) (mapv #(if (mine? %) l %) lines) (conj lines l))))
        entry   (cond-> (merge {:workspace-id workspace-id :entry-id entry-id :kind kind}
                               (select-keys saved [:reason :supplier-id :supplier-name :store-id :from-warehouse-id :to-warehouse-id :from-warehouse-name
                                                   :to-warehouse-name :direction :amount :amends :cancel :default-date]))
                  (:occurred-at saved) (assoc :occurred-at (str (:occurred-at saved)))
                  (pos? revision) (assoc :expected-revision revision))
        item    (fn [l]
                  (let [;; An opening's cost is its item's: another item takes its own at save.
                        l      (cond-> l (and (= "opening" kind) (:stock-item-id l)) (dissoc :unit-cost))
                        picked (some->> value (re-find #"^product:(.+)$") second)
                        id     (or (:stock-item-id ((by :stock-item-id stock-items) value))
                                   (when (and value (not picked)) (let [r (references/resolve value catalogue)] (or (:stock-item-id r) r))))
                        was    l
                        l      (dissoc l :stock-item-id :product-id :product-name :variant-label :article :barcodes :unit)]
                    (cond picked
                          ;; Round 2: a picked product takes the Ozon article as its new variant, never a guess.
                          (let [article  (or (v "listing-article") (:article was))
                                barcodes (or (some->> (v "listing-barcodes") (#(str/split % #",")) (keep (comp not-empty str/trim)) seq) (seq (:barcodes was)))]
                            (cond-> (assoc l :product-id picked :unit (or (:unit was) "pcs"))
                              article (assoc :variant-label article :article article)
                              barcodes (assoc :barcodes (vec barcodes))))
                          (string? id) (cond-> (assoc l :stock-item-id id)
                                         ;; An Ozon warehouse name is the line's warehouse until the member picks one.
                                         (and (not (some l [:warehouse-id :warehouse-name])) (not= "transfer" kind))
                                         (put :warehouse-id (or (when (= "output" (:side l)) (some #(when (= "input" (:side %)) (:warehouse-id %)) lines))
                                                                (warehouse-prefill catalogue
                                                                                       ;; Where stock already is, an opening is rarely missing.
                                                                                   (if (= "opening" kind) {} stocked)
                                                                                   kind (:store-id saved) id))))
                          (:new-product id) (assoc l :product-name (:new-product id) :unit (or (:unit was) "pcs"))
                          (:product-id id) (assoc l :product-id (:product-id id))
                          :else l)))]
    (case (v "field")
      ;; Tover dates an opening at save, until the member sets its date.
      "create" (assoc entry (if (= "opening" kind) :default-date :occurred-at) (if (= "opening" kind) true value)
                      :lines (case kind
                               "payment" []
                               "production" [{:line-id (str entry-id "-0") :side "input"} {:line-id (str entry-id "-1") :side "output"}]
                               [{:line-id (str entry-id "-0")}]))
      "cancel" (assoc (select-keys entry [:workspace-id :entry-id :kind :amends :expected-revision]) :cancel true)
      "copy" (-> (dissoc entry :amends :cancel)
                 (assoc :occurred-at value :copies (v "copies") :lines (vec (map-indexed #(assoc %2 :line-id (str entry-id "-" %1)) lines))))
      "occurred-at" (put (dissoc (assoc entry :lines lines) :default-date) :occurred-at value)
      "variant-label" (assoc entry :lines (change #(put % :variant-label value)))
      ;; Only a line that will create its stock item carries a unit; an existing item keeps its own.
      "unit" (assoc entry :lines (change #(cond-> % (not (:stock-item-id %)) (put :unit value))))
      "reason" (put (assoc entry :lines lines) :reason value)
      "supplier" (let [typed (v "referenceName")
                       known (when typed (some #(when (and (active? %) (= (records/name-key typed) (records/name-key (:name %)))) (:supplier-id %)) suppliers))]
                   (-> (assoc entry :lines lines)
                       (put :supplier-id (or known (when-not typed value)))
                       (put :supplier-name (when-not known typed))))
      "store" (put (assoc entry :lines lines) :store-id value)
      "counterparty" (let [[k id] (some-> value (str/split #":" 2))]
                       (-> (assoc entry :lines lines) (dissoc :supplier-id :supplier-name :store-id)
                           (put (if (= "store" k) :store-id :supplier-id) (not-empty id))))
      "from-warehouse" (put (dissoc (assoc entry :lines lines) :from-warehouse-name) :from-warehouse-id value)
      "to-warehouse" (put (dissoc (assoc entry :lines lines) :to-warehouse-name) :to-warehouse-id value)
      ;; Both sides of a transfer as `from|to`; a side left as it was keeps its Ozon name.
      "route" (let [[from to] (map #(not-empty (str/trim %)) (str/split (or value "") #"\|" -1))
                    side      (fn [e id-key name-key id] (if (= id (get saved id-key)) e (put (dissoc e name-key) id-key id)))]
                (-> (assoc entry :lines lines)
                    (side :from-warehouse-id :from-warehouse-name from)
                    (side :to-warehouse-id :to-warehouse-name to)))
      "direction" (put (assoc entry :lines lines) :direction value)
      "amount" (put (assoc entry :lines lines) :amount value)
      "add-line" (assoc entry :lines (conj lines (put {:line-id (str entry-id "-" (random-uuid))} :side (when (= "production" kind) (or value "input")))))
      "remove" (assoc entry :lines (vec (remove mine? lines)))
      "item" (assoc entry :lines (change item))
      "warehouse" (assoc entry :lines (change #(put (dissoc % :warehouse-name) :warehouse-id value)))
      "quantity" (assoc entry :lines (change #(put % :quantity value)))
      ;; Board 45: a calculated opening holds one item per Ozon cluster; its cost is the item's, on every line.
      "price" (let [price     #(put % (or (get-in entries/operation-rules [kind :price]) :unit-cost) value)
                    same-item #(select-keys % [:stock-item-id :product-id :product-name])
                    changed   (change price)]
                (assoc entry :lines (if (provenance/opening-entry-id? entry-id)
                                      (mapv #(cond-> % (= (same-item line) (same-item %)) price) changed)
                                      changed)))
      (assoc entry :lines lines))))


;; Calculated Ozon openings (board chapter 45 · Read how an Ozon opening was calculated)


(defn- check-text
  "Why a calculated quantity needs a check, naming the source operation by its Ozon number."
  {:malli/schema [:=> [:cat :map] :string]}
  [{:keys [reason source]}]
  (let [[_ kind number] (some->> source (re-matches #".*?:(fbo-posting|return|supply|removal):(.+)"))]
    (i18n/t "check: {reason}"
            {:reason (case reason
                       "return without warehouse" (i18n/t "goods sold more than 30 days ago were returned")
                       "missing time" (i18n/t "operation {number} has no time" {:number (or number source)})
                       "missing quantity" (if (= "supply" kind)
                                            (i18n/t "supply {number} has no accepted quantity" {:number number})
                                            (i18n/t "operation {number} has no quantity" {:number (or number source)}))
                       (i18n/t "operation {number} has no warehouse" {:number (or number source)}))})))


(defn- calculation-notes
  "What a calculated opening's line says under its product: the formula without its zero terms, each reason to check
  (a link to its operation), and the stock all operations lead to, or the calculated quantity beside a member's own. `at` says where an operation is: its `:entry` while pending, its `:record` once accepted."
  {:malli/schema [:=> [:cat :map :any ifn?] [:vector :map]]}
  [{:keys [terms opening reasons]} quantity at]
  (let [parts (for [[term sign text] [[:sold "+" "sold {n}"] [:removed "+" "taken out {n}"] [:returned "−" "returned {n}"] [:supplied "−" "supplied {n}"]]
                    :let             [n (get terms term 0)] :when (pos? n)]
                (str " " sign " " (i18n/t text {:n (str n)})))]
    (cond-> []
      (seq parts) (conj {:text (str (i18n/t "now {n}" {:n (str (:current terms))}) (str/join parts) " = " opening)})
      true (into (map (fn [{:keys [source] :as reason}]
                        (let [found (when source (at (provenance/import-entry-id source)))]
                          (cond-> {:text (check-text reason)} found (assoc :action (assoc found :type "opening-existing"))))))
                 reasons)
      (not= (str opening) (str quantity)) (conj {:text (i18n/t "calculated: {n}" {:n (str opening)})})
      (and (seq parts) (empty? reasons) (= (str opening) (str quantity))) (conj {:text (i18n/t "after all operations: {n}" {:n (str (:current terms))})}))))


;; Operations table


(def ^:private group-columns
  ["select" "kind" "occurred-at" "supplier" "store" "reason"])


(def ^:private line-columns
  ["thumb" "product" "item" "article" "barcodes" "unit" "warehouse" "quantity" "price" "actions"])


(def ^:private finding-column
  {:supplier-id       "supplier"  :supplier-name   "supplier"  :store-id   "store"   :occurred-at   "occurred-at" :lines        "kind"
   :stock-item-id     "product"   :product-name    "product"   :product-id "product" :variant-label "item"        :warehouse-id "warehouse"
   :warehouse-name    "warehouse" :quantity        "quantity"  :unit-cost  "price"   :unit-price    "price"       :reason       "reason"
   :from-warehouse-id "warehouse" :to-warehouse-id "warehouse" :direction  "kind"    :side          "kind"        :amount       "quantity"  :amends "kind"})


(def operation-kinds
  "Kinds the Add menu and the smart input offer, in menu order."
  ["opening" "purchase" "sale" "customer-return" "supplier-return" "transfer" "production" "defect" "write-off" "payment"])


(defn- kind-hint
  "What the Add menu says of a kind that is easily mistaken for another."
  {:malli/schema [:=> [:cat :string] [:maybe :string]]}
  [kind]
  (when (= "opening" kind)
    (i18n/t "What was already in the warehouse before you started tracking. Enter new arrivals as a purchase")))


(defn- money
  {:malli/schema [:=> [:cat [:maybe decimal?] :string] :string]}
  [value currency]
  (if value (valuation/display-amount value currency) ""))


(defn- sourced-cost
  "Board 14 § Kind Opening · a filled-in unit cost that came from Ozon, named so while the line still holds it."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :string] :string] [:maybe :string]]}
  [{:keys [cost source]} value currency]
  (let [held (decimal value)]
    (when (and held (= "ozon" source) (zero? (compare held (decimal cost))))
      (str (.toPlainString (.stripTrailingZeros ^BigDecimal held)) " " (.getSymbol (Currency/getInstance ^String currency) (Locale/of "ru" "RU"))
           " · " (i18n/t "from Ozon")))))


(defn- marked-name
  {:malli/schema [:=> [:cat :map] :string]}
  [row]
  (cond-> (:name row) (not (active? row)) (str " " (i18n/t "(archived)"))))


(defn- names
  "Names by id, marked where the record is archived; `:item` joins the product name and the variant, unmarked."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [products stock-items warehouses suppliers stores]}]
  (let [product (into {} (map (juxt :product-id :name)) products)
        marked  (fn [k rows] (into {} (map (juxt k marked-name)) rows))]
    {:item      (into {} (map (fn [{:keys [stock-item-id product-id variant-label]}]
                                [stock-item-id (str (product product-id) (when (not-empty variant-label) (str " / " variant-label)))]))
                      stock-items)
     :product   (marked :product-id products)
     :warehouse (marked :warehouse-id warehouses)
     :supplier  (marked :supplier-id suppliers)
     :store     (marked :store-id stores)}))


(defn- options
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]] :keyword [:maybe :string]] [:vector :map]]}
  [rows k current]
  (into [{:value "" :label ""}]
        (for [r (sort-by (comp records/name-key :name) rows) :when (or (active? r) (= current (k r)))]
          {:value (k r) :label (marked-name r)})))


(defn- choice
  "The options of a select of `rows` (ids by `k`, values with `prefix`): the table's shared list `list`
  (`:selectOptions`), or, while `current` is archived and must still show, its own."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]] :keyword [:maybe :string] :string [:maybe :string]] :map]}
  [rows k current list prefix]
  (if (some #(and (= current (k %)) (not (active? %))) rows)
    {:options (cond->> (options rows k current) prefix (mapv #(cond-> % (seq (:value %)) (update :value (partial str prefix)))))}
    (cond-> {:choices list} prefix (assoc :prefix prefix))))


(defn- supplier-cell
  "A typed or chosen supplier (purchase), an active supplier (supplier return, payment); blank for the rest."
  {:malli/schema [:=> [:cat :map :map ifn?] :map]}
  [{:keys [catalogue label]} {:keys [kind supplier-id supplier-name]} target]
  (let [name (get-in label [:supplier supplier-id])]
    (case (get-in entries/operation-rules [kind :party])
      :supplier (if (= "purchase" kind)
                  {:value  (or supplier-id "") :display (or name supplier-name "")
                   :editor {:type "catalogue-reference" :valueType "id" :options (if supplier-id [{:value supplier-id :label (or name supplier-id)}] [])}
                   :target (target "supplier") :title   (i18n/t "Supplier")}
                  {:value  (or supplier-id "") :display (or name "")
                   :editor (merge {:type "select" :allowEmpty true} (choice (:suppliers catalogue) :supplier-id supplier-id "suppliers" nil)) :target (target "supplier")})
      ;; A payment has one counterparty: choosing a supplier clears the store.
      :either {:value  (if supplier-id (str "supplier:" supplier-id) "") :display (or name "")
               :editor (merge {:type "select" :allowEmpty true} (choice (:suppliers catalogue) :supplier-id supplier-id "suppliers" "supplier:"))
               :target (assoc (target "counterparty") :path "supplier")}
      {:value "" :readOnly true})))


(defn- store-cell
  "The store of a sale, customer return or payment; blank for the rest."
  {:malli/schema [:=> [:cat :map :map ifn?] :map]}
  [{:keys [catalogue label]} {:keys [kind store-id]} target]
  (let [party (get-in entries/operation-rules [kind :party])
        name  (get-in label [:store store-id] "")]
    (case party
      :store {:value  (or store-id "") :display name
              :editor (merge {:type "select" :allowEmpty true} (choice (:stores catalogue) :store-id store-id "stores" nil)) :target (target "store")}
      :either {:value  (if store-id (str "store:" store-id) "") :display name
               :editor (merge {:type "select" :allowEmpty true} (choice (:stores catalogue) :store-id store-id "stores" "store:"))
               :target (assoc (target "counterparty") :path "store")}
      {:value "" :readOnly true})))


(defn- payment-amount
  {:malli/schema [:=> [:cat [:maybe decimal?] :string] :string]}
  [amount currency]
  (if amount (str (money amount currency) " " currency) ""))


(defn- add-class
  {:malli/schema [:=> [:cat :map [:maybe :string]] :map]}
  [m class]
  (update m :className #(not-empty (str/join " " (remove str/blank? [% class])))))


(defn- named
  "Marketplace 7 · what a product or warehouse name on a line (an Ozon listing or warehouse without an id) becomes at
  Submit, by the lookup acceptance uses: the existing record of that name, labelled as it is (and as archived, which
  blocks), else the name, which Submit creates (`:create?`)."
  {:malli/schema [:=> [:cat :map [:enum :product :warehouse] [:maybe :string]] [:maybe [:map [:text :string] [:create? :boolean]]]]}
  [{:keys [catalogue label by-name]} kind name]
  (when-not (str/blank? name)
    (let [[rows id-key] (case kind :product [(:products catalogue) :product-id] :warehouse [(:warehouses catalogue) :warehouse-id])
          index         (or (get by-name kind) (acceptance/name-index rows id-key))
          id            (get index (acceptance/text-key name))]
      (if id
        {:text (get-in label [kind id] name) :create? false :id id}
        {:text name :create? true}))))


(defn- will-create
  "A cell naming a record Submit creates: a corner marker, said in the title."
  {:malli/schema [:=> [:cat :map [:maybe :boolean]] :map]}
  [cell create?]
  (cond-> cell create? (-> (add-class "operations-will-create") (assoc :title (i18n/t "Will be created on submit")))))


(defn- thumb
  "The picture cell of a line, left of «Товар»: the Ozon listing linked to its stock item, else the listing an
  unresolved imported line names; empty without one. A payment has no line."
  {:malli/schema [:=> [:cat :map [:maybe :map]] :map]}
  [{:keys [images listings]} {:keys [stock-item-id line-id]}]
  (if-let [url (or (get images stock-item-id) (not-empty (get-in listings [line-id :image])))]
    {:value "" :readOnly true :image url}
    {:value "" :readOnly true}))


(defn- group-rows
  "Rows of one operation's `facts`: shared cells on the first row, merged over its lines; every cell edits the draft in Preview.
  `source` says what an edit saves: the entry and its revision (0 before the first save), and the accepted revision it `:amends`.
  One row per line. A transfer's «Склад» is its route `from → to` (both sides edited in one cell, merged across the
  lines by `operations-grid`); a defect's «Позиция» says the item the units enter. In Preview the actions cell of the
  last line (of each production side) has + to add a line. Marketplace 7: a line naming a product
  or warehouse without its id shows the existing record of that name, else `<name> (will be created)`, selected or
  not; picking an item or a warehouse replaces the name."
  {:malli/schema [:=> [:cat :map :string :map :map :boolean :boolean] [:vector :map]]}
  [{:keys [catalogue currency label] :as ctx} gid {:keys [kind occurred-at reason direction amount from-warehouse-id to-warehouse-id
                                                          from-warehouse-name to-warehouse-name lines] :as facts}
   {:keys [entry] :as source} preview? money?]
  (let [item      (by :stock-item-id (:stock-items catalogue))
        target    (fn [field & [line]] (cond-> (merge source {:type "operation-cell" :id (str gid "|" (or (:line-id line) "")) :path field :kind kind :field field})
                                         line (assoc :line (:line-id line))
                                         (:side line) (assoc :side (:side line))))
        price     (get-in entries/operation-rules [kind :price])
        payment?  (= "payment" kind)
        transfer? (= "transfer" kind)
        ;; An accepted opening keeps its stock items.
        fixed?    (and (= "opening" kind) (:amends source))
        ;; The opening a second one of the same pair conflicts with.
        existing  (into {} (for [{:keys [line-id existing]} (:blockers facts) :when existing] [line-id existing]))
        ro        {:value "" :readOnly true}
        wh-named  (fn [id name] (when-not (or id (get-in label [:warehouse id])) (named ctx :warehouse name)))
        wh-name   (fn [id name] (or (get-in label [:warehouse id]) (:text (wh-named id name)) ""))
        ;; What an editor's empty choice stands for: the warehouse known by name only, kept while nothing else is chosen.
        blank     (fn [id name] (if id "" (wh-name id name)))
        wh-cell   (fn [cell id name] (will-create (assoc cell :value (if (contains? cell :editor) (or id "") (wh-name id name))) (:create? (wh-named id name))))
        wh        (fn [id name field t] (wh-cell {:display (wh-name id name)
                                                  :editor  (merge (cond-> {:type "select" :allowEmpty true} (seq (blank id name)) (assoc :blank (blank id name))) (choice (:warehouses catalogue) :warehouse-id id "warehouses" nil)) :target (t field)}
                                                 id name))
        ;; A transfer's route, one cell for the operation: `from|to` ids, a missing side shown as —.
        route     (fn [t]
                    (let [from (wh-name from-warehouse-id from-warehouse-name)
                          to   (wh-name to-warehouse-id to-warehouse-name)
                          side #(if (str/blank? %) "—" %)]
                      (will-create {:value   (str (or from-warehouse-id "") "|" (or to-warehouse-id ""))
                                    :display (str (side from) " → " (side to)) :sides [from to] :route true
                                    :missing (boolean (some str/blank? [from to]))
                                    :editor  (let [whs  (:warehouses catalogue)
                                                   from (choice whs :warehouse-id from-warehouse-id "warehouses" nil)
                                                   to   (choice whs :warehouse-id to-warehouse-id "warehouses" nil)]
                                               (merge {:type  "route" :sides [(i18n/t "From warehouse") (i18n/t "To warehouse")]
                                                       :blank [(blank from-warehouse-id from-warehouse-name) (blank to-warehouse-id to-warehouse-name)]}
                                                      (if (or (:options from) (:options to))
                                                        {:options (vec (distinct (concat (options whs :warehouse-id from-warehouse-id) (options whs :warehouse-id to-warehouse-id))))}
                                                        from)))
                                    :target  (t "route")}
                                   (some :create? [(wh-named from-warehouse-id from-warehouse-name) (wh-named to-warehouse-id to-warehouse-name)]))))
        shared    (into (if preview? [(if entry {:selection {:id entry :label (i18n/t "Include in submit")}} {:value ""})] [])
                        [(if payment?
                           {:value  (or direction "") :display (web/kind-label kind direction) :className "operations-kind"
                            :editor {:type "select" :allowEmpty true :options [{:value "" :label ""} {:value "in" :label (i18n/t "Payment received")}
                                                                               {:value "out" :label (i18n/t "Payment made")}]}
                            :target (target "direction")}
                           {:value (web/kind-label kind nil) :className "operations-kind"})
                         {:value (or (some-> occurred-at str) "") :editor {:type "date"} :target (target "occurred-at")}
                         (supplier-cell ctx facts target)
                         (store-cell ctx facts target)
                         {:value (web/reason-label reason) :editor {:type "text"} :target (target "reason")}])
        line-row  (fn [line class cells]
                    (-> {:id (str gid "|" line) :groupId gid :entry entry :line (not-empty line) :cells cells}
                        (add-class (when entry "operations-pending")) (add-class class)))
        item-row  (fn [line]
                    (let [i           (item (:stock-item-id line))
                          q           (decimal (:quantity line))
                          p           (when price (decimal (get line price)))
                          t           #(assoc (target % line) :id (str gid "|" (:line-id line)))
                          calculated  (get-in ctx [:calculations :lines (:line-id line)])
                          out?        (= "input" (:side line))
                          in?         (= "output" (:side line))
                          about       [{:value (or (:article i) (:article line) "") :readOnly true}
                                       {:value (or (get-in ctx [:codes (:stock-item-id line)]) (some->> (:barcodes line) seq (str/join ", ")) "") :readOnly true}
                                       (if (and preview? (not (:stock-item-id line)) (some line [:product-id :product-name]))
                                         ;; A new stock item takes its unit here; once accepted it is fixed.
                                         {:value  (or (:unit line) "") :display (or (i18n/unit-label (:unit line)) "") :target (t "unit")
                                          :editor {:type    "select" :allowEmpty true
                                                   :options (into [{:value "" :label ""}] (map #(hash-map :value % :label (i18n/unit-label %))) stock-items/units)}}
                                         {:value (or (i18n/unit-label (:unit i)) (:unit i) "") :readOnly true})]
                          units       (fn [cell sign] (if money?
                                                        {:value (money (when (and q p) (* q p)) currency) :readOnly true :className "inventory-cell-number"}
                                                        (cond-> (merge {:value (some-> (:quantity line) str) :className "inventory-cell-number"} cell)
                                                          (and sign q) (assoc :prefix sign))))
                          name        (or (get-in label [:item (:stock-item-id line)]) (:product-name line) "")
                          made        (when-not (:stock-item-id line) (named ctx :product (:product-name line)))
                          product     (or (get-in label [:product (or (:product-id i) (:product-id line))]) (:text made) (:product-name line) "")
                          variant     (if (and preview? (:product-id line) (not (:stock-item-id line)))
                                        ;; Round 2: a variant of a picked product; the member may rename it. Board 17, 2026-12-02: a
                                        ;; label the product has is that item, on an imported line only with the same article.
                                        (let [cell  {:value (or (:variant-label line) "") :editor {:type "text"} :target (t "variant-label")}
                                              same  (some #(when (and (= "active" (:status %)) (= (:product-id line) (:product-id %))
                                                                      (some-> (acceptance/text-key (:variant-label line)) (= (acceptance/text-key (:variant-label %)))))
                                                             %)
                                                          (:stock-items catalogue))
                                              have  (or (some-> (:article same) str/trim) "")
                                              other (and same (str/starts-with? (str entry) "import:") (not= have (or (some-> (:article line) str/trim) "")))]
                                          (cond (nil? same) (will-create cell true)
                                                other (assoc (add-class cell "stock-finding stock-finding-error")
                                                             :title (i18n/t "{item} already has article {article}. Pick that stock item, or rename the variant."
                                                                            {:item (get-in label [:item (:stock-item-id same)] (:variant-label same)) :article have}))
                                                :else cell))
                                        ;; Board 32a: a line naming a product Tover has creates its stock item, unless the product has that variant.
                                        (will-create {:value (or (:variant-label i) (:variant-label line) "") :readOnly true}
                                                     (and (:id made)
                                                          (not-any? #(and (= "active" (:status %)) (= (:id made) (:product-id %))
                                                                          (= (acceptance/text-key (:variant-label line)) (acceptance/text-key (:variant-label %))))
                                                                    (:stock-items catalogue)))))
                          counterpart (when (= "defect" kind) (movements/counterpart (:stock-items catalogue) (:stock-item-id line)))
                          ;; A defect moves the units to the item's defective twin, in the same warehouse.
                          variant     (cond-> variant
                                        counterpart (-> (assoc :display (str (web/cell-text variant) " → " (i18n/t "defect")))
                                                        (assoc :title (if (:new-item? counterpart)
                                                                        (i18n/t "The defective stock item will be created on submit")
                                                                        (get-in label [:item (:stock-item-id counterpart)] "")))
                                                        (will-create (:new-item? counterpart))))
                          cells       (into [(thumb ctx line)
                                             (if fixed?
                                               {:value product :readOnly true}
                                               (cond-> (will-create {:value       name :display product :editor {:type "goods"} :target (t "item") :itemTarget (t "item") :itemValue (or (:stock-item-id line) "")
                                                                     :placeholder (i18n/t (case (:side line) "input" "Choose an input" "output" "Choose an output" "Choose a stock item"))}
                                                                    (:create? made))
                                                 calculated (assoc :notes (calculation-notes calculated (:quantity line) (:at ctx)))
                                                 (existing (:line-id line))
                                                 (assoc :actions (let [{:keys [entry-id record-id]} (existing (:line-id line)) label (i18n/t "Correct the existing one")]
                                                                   [(cond-> {:type "opening-existing" :id gid :label label :icon label :className "operations-existing"}
                                                                      entry-id (assoc :entry entry-id) record-id (assoc :record record-id))]))))
                                             variant]
                                            (conj about
                                                  (if transfer?
                                                    (route t)
                                                    (cond-> (wh (:warehouse-id line) (:warehouse-name line) "warehouse" t)
                                                      (:place-name calculated) (assoc :placeholder (str "Ozon: " (:place-name calculated)))
                                                      (get-in ctx [:listings (:line-id line) :place])
                                                      (assoc :notes [{:text (str "Ozon: " (get-in ctx [:listings (:line-id line) :place]))}])))
                                                  (cond-> (units {:editor {:type "quantity"} :target (t "quantity")} (cond out? "−" in? "+"))
                                                    (seq (:reasons calculated)) (-> (add-class "stock-finding stock-finding-warning")
                                                                                    (assoc :title (str/join "\n" (map check-text (:reasons calculated))))))
                                                  (if price
                                                    (let [sourced (when (= "opening" kind) (sourced-cost (get-in ctx [:costs (:stock-item-id line)]) (get line price) currency))]
                                                      (cond-> {:value (or (get line price) "") :editor {:type "decimal"} :target (t "price") :className "inventory-cell-number"}
                                                        sourced (assoc :display sourced)))
                                                    ro)
                                                  {:value   ""
                                                   :actions (if (and (not fixed?) (< 1 (count lines))) [(assoc (t "remove") :type "operation-cell" :label (i18n/t "Remove line") :icon "×" :value "")] [])}))]
                      (line-row (:line-id line) (cond out? "operations-out" in? "operations-in") cells)))
        side-rows (fn [side] (mapv item-row (filter #(= side (:side %)) lines)))
        ;; + on a row's actions cell adds a blank line to the operation (to `side` of a production).
        add       (fn [rows at side]
                    (if (and preview? (not fixed?) (< -1 at (count rows)))
                      (update-in rows [at :cells (dec (count line-columns)) :actions]
                                 (fnil conj []) (assoc (target "add-line") :id (str gid "|") :group gid :value (or side "") :icon "+"
                                                       :label (i18n/t (case side "input" "Add input" "output" "Add output" "Add line"))))
                      rows))
        rows      (cond payment? [(line-row "" nil [ro ro ro ro ro ro ro
                                                    {:value  (or amount "")    :display (payment-amount (decimal amount) currency)
                                                     :editor {:type "decimal"} :target  (target "amount") :className "inventory-cell-number"}
                                                    ro ro])]
                        (= "production" kind) (let [in (side-rows "input") all (into in (side-rows "output"))]
                                                (-> all (add (dec (if (seq in) (count in) (count all))) "input") (add (dec (count all)) "output")))
                        :else (let [rows (side-rows nil)] (add rows (dec (count rows)) nil)))]
    (vec (map-indexed (fn [index row] (update row :cells #(into (if (and preview? (pos? index)) (assoc shared 0 {:value ""}) shared) %)))
                      (or (seq rows) [(line-row "" nil (repeat (count line-columns) ro))])))))


(defn- accepted-group
  {:malli/schema [:=> [:cat :map :map :boolean] [:vector :map]]}
  [{:keys [catalogue currency label] :as ctx} {:keys [record-id kind direction occurred-at reason supplier-id store-id lines total partial?]} money?]
  (let [item  (by :stock-item-id (:stock-items catalogue))
        price (get-in entries/operation-rules [kind :price])
        twin? (#{"transfer" "defect"} kind)
        ;; A transfer or defect line is one row: its leaving half, with the entering half that carries from it.
        lines (if twin?
                (let [entering (into {} (for [l lines :when (:carry-from l)] [(:carry-from l) l]))]
                  (map #(assoc % :entering (entering (:position %))) (remove :carry-from (sort-by :position lines))))
                lines)]
    (vec (for [[index line] (map-indexed vector (if (seq lines) lines [nil]))
               :let         [i (item (:stock-item-id line)) change (:quantity-change line) q (some-> change abs) p (when price (decimal (get line price)))
                             wh #(get-in label [:warehouse (:warehouse-id %)] "")
                             entering (:entering line)]]
           {:id        (str record-id "|" (:position line)) :groupId record-id
            :className (when (and (= "production" kind) line) (if (neg? change) "operations-out" "operations-in"))
            :cells     (mapv #(assoc % :readOnly true)
                             [{:value (web/kind-label kind direction) :className "operations-kind"}
                              {:value (str occurred-at) :date true}
                              {:value (get-in label [:supplier supplier-id] "")}
                              {:value (get-in label [:store store-id] "")}
                              {:value (web/reason-label reason)}
                              (thumb ctx line)
                              {:value (get-in label [:product (:product-id i)] "")}
                              (cond-> {:value (or (:variant-label i) "")}
                                (and (= "defect" kind) entering) (assoc :display (str (:variant-label i "") " → " (i18n/t "defect"))
                                                                        :title (get-in label [:item (:stock-item-id entering)] "")))
                              {:value (or (:article i) "")}
                              {:value (get-in ctx [:codes (:stock-item-id line)] "")}
                              {:value (or (i18n/unit-label (:unit i)) (:unit i) "")}
                              (if (and (= "transfer" kind) line)
                                {:value (str (wh line) " → " (if entering (wh entering) "—")) :route true}
                                {:value (wh line)})
                              (cond-> {:className "inventory-cell-number"
                                       :value     (cond (= "payment" kind) (payment-amount total currency)
                                                        money? (money (some-> p (* q)) currency)
                                                        :else (str q))}
                                (and (= "production" kind) q (not money?)) (assoc :prefix (if (neg? change) "−" "+"))
                                (and money? (zero? index) total (< 1 (count lines)))
                                (assoc :title (str (i18n/t "Total") ": " (money total currency) (when partial? (str ". " (i18n/t "Some lines have no price."))))))
                              {:value (if (and (= "opening" kind) line (nil? p)) (i18n/t "not specified") (money p currency)) :className "inventory-cell-number"}
                              {:value ""}])}))))


(defn- lock
  "A cell without its editor and actions."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [editor] :as cell}]
  (cond-> (assoc (dissoc cell :editor :target :itemTarget :itemValue :placeholder :actions) :readOnly true)
    (= "date" (:type editor)) (assoc :date true)))


(defn- compared
  "Rows of a pending revision against the accepted `base` rows: a changed cell keeps its accepted text as `:before`, a
  new line is marked whole and a removed one stays, struck through. `shared` cells are the operation's, of which the
  first `fixed` are not compared."
  {:malli/schema [:=> [:cat [:vector :map] [:vector :map] :int :int] [:vector :map]]}
  [rows base shared fixed]
  (let [was   (by :id base)
        last? #(= (dec (+ shared (count line-columns))) %)
        same? (fn [a b] (or (= a b) (let [x (decimal a) y (decimal b)] (boolean (and x y (zero? (compare x y)))))))
        gone  (remove (comp (set (map :id rows)) :id) base)]
    (-> (mapv (fn [{:keys [id] :as row}]
                (update row :cells
                        #(vec (map-indexed (fn [x cell]
                                             (let [old (some-> (get-in (if (< x shared) (first base) (was id)) [:cells x]) web/cell-text)]
                                               (cond (or (< x fixed) (last? x)) cell
                                                     (nil? old) (add-class cell "stock-cell-pending")
                                                     (same? old (web/cell-text cell)) cell
                                                     :else (add-class (assoc cell :before old) "stock-cell-pending"))))
                                           %))))
              rows)
        ;; ponytail: removed lines go to the end of the group.
        (into (map #(-> % (dissoc :entry :line) (update :id str "|removed") (add-class "operations-cancelled")
                        (update :cells (partial mapv (fn [cell] (dissoc (lock cell) :selection))))))
              gone))))


(defn- group
  "Rows of one operation, `{:gid :entry :op}`: a pending one, an accepted one, both (accepted → pending), a pending
  cancellation (struck through, only its reason editable) or a cancelled one. As on the stock table, cells edit in
  Preview only; outside it the first row offers Edit, Copy and Cancel."
  {:malli/schema [:=> [:cat :map :map :boolean :boolean] [:vector :map]]}
  [ctx {:keys [gid entry op]} preview? money?]
  (let [base       (when op (movements/collapse op (:lines op)))
        amends     (when op (or (:amends entry) (:record-revision-id op)))
        entry-id   (:entry-id entry)
        source     (cond-> {:entry entry-id :revision (:revision entry 0)} amends (assoc :amends amends))
        cancelled? (boolean (and (:cancelled op) (not entry)))
        struck?    (or cancelled? (boolean (:cancel entry)))
        kind       (:kind (or entry op))
        facts      (cond (:cancel entry) (assoc base :reason (:reason entry)) entry entry :else base)
        render     (fn [facts] (group-rows ctx gid facts source preview? money?))
        fixed      (if preview? 1 0)
        shared     (+ fixed (dec (count group-columns)))
        rows       (cond->> (if (or entry (and preview? (not struck?))) (render facts) (accepted-group ctx op money?))
                     (and entry op (not struck?)) (#(compared % (render base) shared (cond-> fixed (not= "payment" kind) inc))))
        do-action  (fn [type label icon & [more]] (merge source {:type type :kind kind :group gid :label label :icon icon} more))
        ;; Revisions open from the left, as the stock table opens an item's history: from the first column in read
        ;; mode, from the Type cell in Preview, whose first column holds the selection.
        history    (when op [{:type  "item-history" :id gid :row (:id (peek rows))
                              :label (i18n/t (if (contains? (:provenance ctx) gid) "Revisions and source" "Revisions"))}])
        expand     (if history {:value "" :actions history} {:value "" :readOnly true})
        actions    (cond-> []
                     (and preview? entry) (conj (do-action "operation-discard" (i18n/t "Discard pending changes") "🗑"
                                                                  ;; Units a calculated opening counted: without them stock ends apart from Ozon's.
                                                           (when (and (nil? op) (some #{entry-id} (get-in ctx [:calculations :counted])))
                                                             {:counted (reduce + (keep :quantity (:lines entry)))})))
                     (not (or preview? cancelled?)) (conj {:type "stock-edit" :id gid :label (i18n/t "Edit") :icon "✎"})
                     (not (or preview? (= "opening" kind) (and entry (nil? op) (re-find #"^(?:import|move):" (str entry-id))))) (conj (do-action "operation-copy" (i18n/t "Copy") "⧉" {:source (if (and entry (not struck?)) entry-id (:record-revision-id op))}))
                     ;; An opening is corrected, to 0 if need be, never cancelled or copied.
                     (and op (not (or preview? struck? (= "opening" kind)))) (conj (do-action "operation-cancel" (i18n/t "Cancel operation") "⊘")))
        suffix     (cond cancelled? (i18n/t "(cancelled)") struck? (i18n/t "(will be cancelled)"))
        open?      (fn [x] (and preview? (or (< x fixed) (not struck?) (= (dec shared) x))))]
    (vec (map-indexed
           (fn [index {:keys [cells] :as row}]
             (let [end (dec (count cells))]
               (cond-> (assoc row :cells (vec (map-indexed #(if (open? %1) %2 (lock %2)) cells)))
                 struck? (add-class "operations-cancelled")
                 (and entry op) (update-in [:cells fixed] add-class "stock-cell-pending")
                 suffix (update-in [:cells fixed] #(assoc % :display (str (web/cell-text %) " " suffix)))
                 (zero? index) (update-in [:cells end] #(-> % (assoc :actions (into (vec (:actions %)) actions)) (dissoc :readOnly)))
                 (and preview? history (zero? index)) (update-in [:cells fixed] #(-> % (assoc :actions history) (dissoc :readOnly)))
                 (not preview?) (update :cells #(into [(if (zero? index) expand {:value "" :readOnly true})] %)))))
           rows))))


(defn- groups
  "Operations in page order: new pending ones oldest first (Preview only), then accepted ones newest first, each with
  the pending entry that amends it; in preview only pending ones and the accepted ones in `editing`. A copy in `below` follows its
  source, or comes first when the source is not there."
  {:malli/schema [:=> [:cat [:sequential :map] [:sequential :map] [:maybe [:sequential :map]] [:maybe [:sequential :string]] :boolean] [:vector :map]]}
  [pending accepted below editing preview?]
  (let [op-of    (into {} (for [op accepted r (cons op (:revisions op))] [(:record-revision-id r) (:record-id op)]))
        amending (into {} (for [e pending :let [id (op-of (:amends e))] :when id] [id e]))
        ;; Round 2: outside Preview only accepted operations are listed; new pending ones wait in Preview.
        all      (into (if preview? (vec (for [e (sort-by (juxt (comp str :occurred-at) :entry-id) pending) :when (not (op-of (:amends e)))] {:gid (:entry-id e) :entry e})) [])
                       (for [op    accepted
                             :let  [gid (:record-id op) entry (amending gid)]
                             :when (or (not preview?) entry (and (some #{gid} editing) (not (:cancelled op))))]
                         {:gid gid :op op :entry entry}))]
    (reduce (fn [gs {:keys [entry group]}]
              (let [copy (some #(when (= entry (:gid %)) %) gs)]
                (cond (or (nil? copy) (= entry group)) gs
                      (some #(= group (:gid %)) gs) (vec (mapcat #(condp = (:gid %) entry nil group [% copy] [%]) gs))
                      :else (into [copy] (remove #(= entry (:gid %))) gs))))
            all below)))


(defn- revisions
  "What each revision of an operation changed, first to last. The rows show the latest revision, so the first one
  lists its facts and date only where they differ from it; each later one lists the facts it added and removed and
  its date when it moved."
  {:malli/schema [:=> [:cat :map :map] [:vector :map]]}
  [{:keys [label actors currency]} {:keys [kind revisions]}]
  (let [facts  (fn [{:keys [supplier-id store-id amount lines]}]
                 (into (vec (remove str/blank? [(or (get-in label [:supplier supplier-id]) (get-in label [:store store-id])) (money (decimal amount) currency)]))
                       (for [{:keys [stock-item-id warehouse-id quantity-change] :as line} lines
                             :let [price (get line (get-in entries/operation-rules [kind :price]))]]
                         (str (get-in label [:item stock-item-id] "") " · " (get-in label [:warehouse warehouse-id] "") " · "
                              (if (pos? quantity-change) (str "+" quantity-change) quantity-change)
                              (when price (str " × " (money (decimal price) currency)))))))
        latest (last revisions)]
    (vec (for [[before {:keys [revision recorded-at occurred-at actor reason cancelled] :as r}] (map vector (cons nil revisions) revisions)
               :let [now (facts r)
                     was (if before (facts before) (facts latest))
                     date (str (:occurred-at (or before latest)))]]
           {:revision   revision :recordedAt (str recorded-at) :reason (web/reason-label reason) :cancelled (boolean cancelled)
            :occurredAt (if (= date (str occurred-at)) "" (str occurred-at))
            :actor      (get actors (str actor) (i18n/t "Unavailable user"))
            :facts      (cond (nil? before) (if (= now was) [] now)
                              :else (into (vec (remove (set was) now))
                                          (for [f was :when (not (some #{f} now))] (i18n/t "Removed: {p0}" {:p0 f}))))}))))


(defn- arrange
  "Operations sorted and filtered by column. An operation stays whole: it is kept when one of its rows matches every
  condition. Quantity sums the operation's rows; other columns compare its first row."
  {:malli/schema [:=> [:cat [:sequential [:sequential :map]] [:sequential :string] :map] [:sequential [:sequential :map]]]}
  [groups column-keys {:keys [sort direction filters]}]
  (let [at     (into {} (map-indexed (fn [i k] [k i])) column-keys)
        text   (fn [row k] (web/cell-text (nth (:cells row) (at k))))
        ;; A route matches by either side as well as whole.
        texts  (fn [row k] (let [cell (nth (:cells row) (at k))] (cons (web/cell-text cell) (remove str/blank? (:sides cell)))))
        number (fn [row k] (or (decimal (:value (nth (:cells row) (at k)))) 0M))
        active (for [[k conditions] filters :let [k (name k)] :when (and (at k) (seq conditions))] [k conditions])
        keep?  (fn [row] (every? (fn [[k conditions]] (some #(web/matches? % conditions) (texts row k))) active))
        groups (cond->> groups (seq active) (filter (fn [rows] (some keep? rows))))
        k      (some-> sort name)
        order  (if (= "desc" direction) #(compare %2 %1) compare)]
    (cond (not (at k)) groups
          (#{"quantity" "price"} k) (sort-by (fn [rows] (reduce + 0M (map #(number % k) rows))) order groups)
          :else (sort-by #(records/name-key (text (first %) k)) order groups))))


(defn- steady
  "While the same view refreshes, operations already `shown` (operation id -> place) keep their place; a new one goes
  after its neighbour in `blocks`, or first. Without `shown`, `blocks` as they are."
  {:malli/schema [:=> [:cat [:sequential [:sequential :map]] [:maybe [:map-of :string :int]]] [:sequential [:sequential :map]]]}
  [blocks shown]
  (if (empty? shown)
    blocks
    (let [gid    (comp :groupId first)
          blocks (remove empty? blocks)]
      (reduce (fn [placed [before block]]
                (if (contains? shown (gid block))
                  placed
                  (let [at (if before (inc (.indexOf ^java.util.List (mapv gid placed) (gid before))) 0)]
                    (into (conj (subvec placed 0 at) block) (subvec placed at)))))
              (vec (sort-by (comp shown gid) (filter (comp shown gid) blocks)))
              (map vector (cons nil blocks) blocks)))))


(def ^:private column-labels
  {"select"   ""         "expand"       ""             "thumb"        ""             "barcodes"  "Barcodes"  "actions"     ""            "kind"   "Type"   "occurred-at" "Occurred at" "supplier" "Supplier" "store" "Store" "reason" "Reason" "product" "Product" "item" "Stock item"
   "article"  "Article"  "unit"         "Unit"         "warehouse"    "Warehouse"    "quantity"  "Quantity"  "price"       "Unit price"  "source" "Source"
   "ozon-sku" "Ozon SKU" "ozon-barcode" "Ozon barcode" "ozon-article" "Ozon article" "ozon-name" "Ozon name" "ozon-number" "Ozon number"})


(def ^:private column-widths
  {"select"   40  "expand" 36  "thumb"  36  "barcodes" 160 "actions"      130 "kind"         150 "occurred-at" 180 "supplier"    150 "store" 140 "reason" 150 "product" 220 "item" 140 "article" 110 "unit" 90 "warehouse" 200
   "quantity" 130 "price"  140 "source" 150 "ozon-sku" 120 "ozon-barcode" 140 "ozon-article" 140 "ozon-name"   220 "ozon-number" 170})


;; Imported operations (board chapter 45 slice 5)


(defn- provenance-details
  "Board 45 slice 9 `Imported Operation Details`: what the Revisions panel of an accepted imported record shows,
  read-only and translated: its source operation and revision, how and by whom it was accepted, the
  mapping each line used, later source revisions and the pending proposal."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [label actors]} {:keys [source-operation-id connection-id revision accepted-by automatic edited accepted-at
                                  mappings later-revisions pending-proposal]}]
  (let [prefix (str connection-id ":")]
    (cond-> {:operation  (if (str/starts-with? source-operation-id prefix) (subs source-operation-id (count prefix)) source-operation-id)
             :revision   revision
             :how        (i18n/t (cond automatic "Accepted automatically" edited "Edited, then accepted" :else "Accepted as proposed"))
             :acceptedBy (get actors accepted-by (i18n/t "Unavailable user"))
             :acceptedAt accepted-at
             :lines      (vec (for [{:keys [listing external-product-id stock-item-id mapping-revision ozon]} mappings]
                                ;; Round 2: the Ozon columns of Preview are read here outside it.
                                (str/join " · " (cons (i18n/t "{listing} → {item} · mapping revision {revision}"
                                                              {:listing  (or listing external-product-id) :item (get-in label [:item stock-item-id] (or stock-item-id ""))
                                                               :revision (str mapping-revision)})
                                                      (for [[k text] [[:sku "SKU {value}"] [:barcode "Barcode {value}"] [:article "Article {value}"]]
                                                            :let     [v (get ozon k)] :when (not (str/blank? v))]
                                                        (i18n/t text {:value v}))))))
             :later      (vec (for [{:keys [revision observed-at status]} later-revisions]
                                (cond-> {:revision revision :observedAt (or observed-at "")} status (assoc :status status))))}
      pending-proposal (assoc :pending (i18n/t (if (= "cancellation" (:kind pending-proposal)) "Cancellation pending" "Amendment pending"))))))


(def ^:private extra-columns
  "The connection badge of an imported operation, after its kind, while the workspace has connections."
  ["source"])


(defn- fix?
  {:malli/schema [:=> [:cat :map] :boolean]}
  [{:keys [entry-id kind]}]
  (boolean (and (= "correction" kind) (str/starts-with? entry-id "fix:"))))


(defn- ro
  {:malli/schema [:=> [:cat :any] :map]}
  [value]
  {:value (str (or value "")) :readOnly true})


(defn- source-cell
  "The connection badge of an imported operation or a detected move, with a move's evidence or an import's `note` as
  the title; a note also marks the cell as a warning. Blank for any other operation."
  {:malli/schema [:=> [:cat [:maybe :map]] :map]}
  [{:keys [connection-label evidence note]}]
  (if-not connection-label
    (ro "")
    (cond-> (assoc (ro connection-label) :className "operations-source")
      evidence (assoc :title evidence)
      note (-> (assoc :title note) (add-class "stock-finding stock-finding-warning")))))


(defn- finding-label
  "A proposal finding, translated: what follows the prefix of `Ozon listing changed` (the Mapping Guard's reason) or
  `Ozon returned units from supplies` and `Ozon disposed of units from supplies` (the count) is kept."
  {:malli/schema [:=> [:cat :string] :string]}
  [finding]
  (if-let [prefix (some #(when (str/starts-with? finding (str % ":")) %)
                        [proposals/listing-changed-finding proposals/supply-returns-finding proposals/supply-disposals-finding
                         proposals/stock-type-finding])]
    (str (i18n/t prefix) (subs finding (count prefix)))
    (i18n/t finding)))


(defn- import-note
  "Marketplace 7 · what an imported row notes from its proposal (`row`, the import row): its findings; nil when there
  are none. Missing facts mark their cells instead (`missing-columns`)."
  {:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  [row]
  (when-let [lines (some->> (:findings row) (#(when-not (str/blank? %) (charred/read-json %))) seq (map finding-label))]
    (str/join "\n" lines)))


(def ^:private fact-columns
  {"actual time" "occurred-at" "line quantity" "quantity" "warehouse" "warehouse" "receiving warehouse" "warehouse"})


(defn- missing-columns
  "The columns of the facts an import `row` named missing that the pending `entry` still lacks."
  {:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:set :string]]}
  [row entry]
  (let [named (if (str/blank? (:missing row)) [] (vec (charred/read-json (:missing row))))]
    (into #{} (keep fact-columns) (steps/unheld entry named))))


(defn- source-connection
  "The connection a source operation id (`<connection>:<kind>:<number>`) belongs to."
  {:malli/schema [:=> [:cat [:maybe [:sequential :map]] :string] :string]}
  [sources source-operation-id]
  (or (some #(when (str/starts-with? source-operation-id (str (:connection-id %) ":")) (:connection-id %)) sources)
      (first (str/split source-operation-id #":" 2))))


(defn- connector-source
  "Marketplace 7 · the connection a connector entry came from, read from its id: an `import:` or `correction:`
  entry's source operation, the connection of a `move:` entry, of a calculated opening and its amendment or of a
  covering move, which says why it is proposed. A detected move adds the snapshots it was found between
  (`moves` by entry id, from `Detected Move Proposed`); an import its `import-note` (`imports` by entry id)."
  {:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe :map]]}
  [{:keys [sources moves imports]} {:keys [entry-id]}]
  (when-let [connection-id (cond (provenance/move-entry-id? entry-id) (provenance/move-connection entry-id)
                                 (provenance/import-entry-id? entry-id) (source-connection sources (provenance/import-source entry-id))
                                 (or (provenance/opening-entry-id? entry-id) (provenance/opening-correction-id? entry-id)) (provenance/opening-connection entry-id)
                                 (provenance/return-cover-id? entry-id) (:connection-id (provenance/return-cover entry-id))
                                 (provenance/correction-entry-id? entry-id) (source-connection sources (provenance/correction-source entry-id)))]
    (let [connection (or (some #(when (= connection-id (:connection-id %)) %) sources) {:account-label connection-id})
          {:keys [last-agreeing-run current-run last-agreeing-at current-at surplus-at]} (get moves entry-id)]
      (cond-> {:connection-id connection-id :connection-label (sync/connector-label connection)}
        (provenance/import-entry-id? entry-id)
        (merge (some->> (import-note (get imports entry-id)) (hash-map :note)))
        (provenance/return-cover-id? entry-id)
        (assoc :evidence (i18n/t "Ozon did not say where it keeps this return. The cluster held more than the operations explain, so the return is taken to be there."))
        surplus-at
        (assoc :evidence (i18n/t "Tover found this move by comparing stock; Ozon did not report it. Ozon has held more than Tover since {at}" {:at surplus-at}))
        (and last-agreeing-run current-run)
        (assoc :evidence (i18n/t "Last agreeing snapshot {from} · current snapshot {to}"
                                 {:from (or last-agreeing-at last-agreeing-run) :to (or current-at current-run)}))))))


(defn- decorate
  "An operation's rows with the source cell after its kind."
  {:malli/schema [:=> [:cat [:sequential :map] [:maybe :map]] [:vector :map]]}
  [rows badge]
  (let [at 2]
    (mapv (fn [row] (update row :cells #(vec (concat (subvec (vec %) 0 at) [(source-cell badge)] (subvec (vec %) at))))) rows)))


(def ^:private ozon-columns
  ["ozon-number" "ozon-sku" "ozon-barcode" "ozon-article" "ozon-name"])


(defn- with-listing
  "An operation's rows with the Ozon number, the listing's SKU, barcode, article and name before the actions cell;
  blank on rows whose line names no listing (`listings`: line id -> fields)."
  {:malli/schema [:=> [:cat [:sequential :map] [:maybe :map]] [:vector :map]]}
  [rows listings]
  (mapv (fn [{:keys [line] :as row}]
          (let [l (get listings line)]
            (update row :cells #(let [cells (vec %)]
                                  (conj (into (pop cells) (for [k [:number :sku :barcode :article :name]] {:value (or (get l k) "") :readOnly true}))
                                        (peek cells))))))
        rows))


(defn operations-grid
  "New pending operations first (oldest first), then accepted ones newest first, with their pending revisions and
  cancellations in place; in preview only pending ones, each with \"Include in submit\", and the accepted ones in
  `:editing`. Quantities, or amounts in money mode (never in preview). Draft findings and blockers mark the
  cells they concern; `:sort`, `:direction` and `:filters` order and narrow the operations. `:findingColumns` names
  the column each field's problem marks, for the page's selection check.

  Marketplace 7: with `:sources` (the workspace's connections) rows have a source column: an imported, corrected or
  detected operation shows its connection, an accepted imported record the connection it came from. `:source`
  (\"imported\" or a connection id) keeps only the operations of that source. `:imports` (import rows of the pending
  entries) note an imported row's proposal findings and the facts it still lacks on its source cell."
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [catalogue pending findings accepted currency preview? mode below editing actors sources source provenance moves imports listings images costs calculations] :as view}]
  (let [origin    (by :record-id provenance)
        ctx       {:catalogue catalogue :currency currency             :label   (names catalogue)      :actors       actors       :provenance origin
                   :images    images :listings    listings             :costs   costs                  :calculations calculations
                   :at        (let [waiting (set (map :entry-id pending)) records (set (map :record-id accepted))]
                                #(cond (waiting %) {:entry %} (records %) {:record %}))
                   :codes     (update-vals (group-by :stock-item-id (:barcodes catalogue)) #(str/join ", " (sort (map :barcode %))))
                   :sources   sources :moves      (by :entry-id moves) :imports (by :entry-id imports)
                   :by-name   {:product   (acceptance/name-index (:products catalogue) :product-id)
                               :warehouse (acceptance/name-index (:warehouses catalogue) :warehouse-id)}}
        preview?  (boolean preview?)
        money?    (and (= "money" mode) (not preview?))
        sources?  (boolean (seq sources))
        source    (when sources? source)
        mine      (filter #(or (contains? (set operation-kinds) (:kind %)) (and sources? (fix? %))) pending)
        ozon?     (and sources? preview?)
        heads     (concat (if preview? (take 2 group-columns) ["expand" (second group-columns)]) (when sources? extra-columns) (drop 2 group-columns))
        keys      (vec (concat heads (if ozon? (concat (pop line-columns) ozon-columns [(peek line-columns)]) line-columns)))
        shared    (count heads)
        badge     (fn [{:keys [gid entry]}]
                    (or (connector-source ctx entry) (some-> (origin gid) (select-keys [:connection-id :connection-label]))
                        ;; An accepted calculated opening or covering move keeps its entry id as its record id.
                        (when (or (provenance/opening-entry-id? gid) (provenance/return-cover-id? gid)) (connector-source ctx {:entry-id gid}))))
        of-source (fn [b] (cond (nil? source) true
                                (= "member" source) (nil? b)
                                :else (boolean (and b (or (= "imported" source) (= source (:connection-id b)))))))
        blocks    (steady (arrange (for [g     (groups mine accepted below editing preview?)
                                         :let  [b (when sources? (badge g))]
                                         :when (of-source b)]
                                     (cond-> (group ctx g preview? money?) sources? (decorate b) ozon? (with-listing listings)))
                                   keys view)
                          (:shown view))
        ;; In Preview the page's selection check marks problems of the selected rows instead (Marketplace 7), stock
        ;; included. A field conflict across pending entries still marks every row; a name shared by several lines or
        ;; an existing record is one record at Submit, and the cell already says so, so it is not marked.
        marks     (group-by (fn [{:keys [entry-id line-id field]}] [entry-id line-id (finding-column field "item")])
                            (if preview?
                              (concat (filter (comp #{:field-conflict} :code) findings)
                                      ;; Board 14: a conflicting opening says so at once, selected or not.
                                      (for [{:keys [entry-id blockers]} mine b blockers :when (#{:second-opening :opening-not-first} (:code b))]
                                        (assoc b :entry-id entry-id :level :error :blocker? true)))
                              (concat findings
                                      (for [{:keys [entry-id blockers]} mine b blockers
                                            :when (or (nil? (:line-id b)) (= :archived-reference (:code b)))]
                                        (assoc b :entry-id entry-id :level :error :blocker? true)))))
        text      (fn [f] (if (:blocker? f) (web/problem-message f {}) (web/finding-text f {})))
        gaps      (into {} (for [e mine :let [row (get (:imports ctx) (:entry-id e))] :when row] [(:entry-id e) (missing-columns row e)]))
        ;; Board 45 · a warehouse Ozon did not state, filled in, is marked while its cell still holds it.
        prefills  (into {} (for [e mine :let [text (:prefilled (get (:imports ctx) (:entry-id e)))] :when (not (str/blank? text))]
                             [(:entry-id e) (charred/read-json text :key-fn keyword)]))
        ;; A route says which of its sides was filled in.
        prefilled (fn [entry cell]
                    (let [found (get prefills entry)
                          says  #(i18n/t (case (:origin %) "default" "Prefilled from the default warehouse" "seller" "Prefilled from the seller warehouse"
                                               "Prefilled from the last accepted supply"))
                          hits  (if (:route cell)
                                  (let [[from to] (str/split (str (:value cell)) #"\|" -1)]
                                    (for [[k id side] [[:from-warehouse from "From warehouse"] [:to-warehouse to "To warehouse"]]
                                          :let        [p (get found k)]
                                          :when       (and p (seq id) (= id (:warehouse-id p)))]
                                      (str (i18n/t side) ": " (says p))))
                                  (for [p (vals found) :when (= (:warehouse-id p) (:value cell))] (says p)))]
                      (if (seq hits) (-> (add-class cell "operations-prefilled") (assoc :title (str/join "\n" hits))) cell)))
        mark      (fn [{:keys [entry line] :as row}]
                    (cond-> row
                      entry (update :cells
                                    (fn [cells]
                                      (mapv (fn [k cell]
                                              (let [cell (cond-> cell
                                                           (and (contains? (get gaps entry) k)
                                                                (or (:missing cell) (and (str/blank? (str (:value cell))) (str/blank? (str (:display cell))))))
                                                           (add-class "stock-finding stock-finding-missing")
                                                           (= "warehouse" k) (->> (prefilled entry)))
                                                    fs   (concat (get marks [entry line k])
                                                                 (when (#{"kind" "occurred-at" "supplier" "store" "reason" "warehouse" "quantity"} k)
                                                                   (get marks [entry nil k])))]
                                                (if (seq fs)
                                                  (-> cell
                                                      (add-class (str "stock-finding stock-finding-" (name (or (some (comp #{:error} :level) fs) (:level (first fs)) :error))))
                                                      (assoc :title (str/join "\n" (distinct (map text fs)))))
                                                  cell)))
                                            keys cells)))))
        indexed   (map-indexed (fn [n block] (mapv #(assoc % :groupIndex n) block)) blocks)
        rows      (vec (map mark (apply concat indexed)))
        merges    (second (reduce (fn [[start acc] block]
                                    [(+ start (count block))
                                     ;; Shared cells, and a transfer's route, span the operation's lines.
                                     (into acc (when (< 1 (count block))
                                                 (for [[col cell] (map-indexed vector (:cells (first block)))
                                                       :when      (or (< col shared) (:route cell))]
                                                   {:row start :col col :rowspan (count block)})))])
                                  [0 []] indexed))
        revision  (into {} (map (juxt :entry-id :revision)) mine)
        listed    (if source (filter revision (distinct (keep :entry rows))) (map :entry-id mine))]
    {:id             "operations" :openingStock (:opening-messages view) :editable true :rowHeaders false :merges merges :editStates []
     :layoutScope    "operations"
     :pending        (vec (for [id listed] {:entry-id id :revision (revision id) :rowId id}))
     :revisions      (into {} (for [op accepted] [(:record-id op) (revisions ctx op)]))
     :provenance     (into {} (for [op accepted :let [row (origin (:record-id op))] :when row] [(:record-id op) (provenance-details ctx row)]))
     :findingColumns finding-column
     ;; The options select cells name (`:choices`), once per table.
     :selectOptions  {"warehouses" (options (:warehouses catalogue) :warehouse-id nil)
                      "suppliers"  (options (:suppliers catalogue) :supplier-id nil)
                      "stores"     (options (:stores catalogue) :store-id nil)}
     :columns        (mapv (fn [k] (cond-> {:key k :label (i18n/t (if (and money? (= "quantity" k)) "Amount" (column-labels k))) :width (column-widths k)}
                                     (not (#{"select" "expand" "actions" "thumb"} k)) (assoc :sortKey k :filterKey k)
                                     ;; The date and the product (with its picture) stay even where a saved layout hid them.
                                     (#{"kind" "occurred-at" "product" "item"} k) (assoc :required true)
                                     (= "kind" k) (assoc :fixed true)))
                           keys)
     :rows           rows
     ;; Choices for the smart input.
     :choices        {:suppliers  (vec (for [r (rest (options (:suppliers catalogue) :supplier-id nil))] {:id (:value r) :name (:label r)}))
                      :stores     (vec (for [r (rest (options (:stores catalogue) :store-id nil))] {:id (:value r) :name (:label r)}))
                      :warehouses (vec (for [r (rest (options (:warehouses catalogue) :warehouse-id nil))] {:id (:value r) :name (:label r)}))
                      :kinds      (vec (for [k operation-kinds :let [{:keys [party price reason? new-items]} (entries/operation-rules k)]]
                                         {:kind     k :label (web/kind-label k nil) :party (some-> party name) :price (boolean price) :reason (boolean reason?) :hint (kind-hint k)
                                          :newItems (case new-items true "all" :outputs "outputs" nil)}))}}))


;; Reads


(defn- stocked
  "Warehouses holding stock per item, from the stock table."
  {:malli/schema [:=> [:cat [:maybe :map]] :map]}
  [table]
  (into {} (for [p (:products table) i (:items p)]
             [(:stock-item-id i) (vec (keep (fn [[w c]] (when (pos? (:quantity c 0)) w)) (:cells i)))])))


(declare query-connections)


(defn source-of
  "The asked source when it is \"imported\", \"member\" or one of the workspace's connections, else none."
  {:malli/schema [:=> [:cat [:maybe :string] [:sequential :map]] [:maybe :string]]}
  [source connections]
  (when (or (#{"imported" "member"} source) (some #(= source (:connection-id %)) connections)) source))


(defn opening-messages
  "Board 41 · Read opening-stock readiness: what Preview says about each store's calculated openings, and the source
  and kind filters that leave only them. A store whose status cannot be read has no message."
  {:malli/schema [:=> [:cat :map [:sequential :map]] [:vector :map]]}
  [context sources]
  (let [several? (< 1 (count sources))]
    (vec (for [{:keys [connection-id] :as connection} sources
               :let [message (openings/readiness-message (web/read-or-nil context ::sync/sync-status-and-coverage {:connection-id connection-id}))]
               :when message]
           (cond-> (assoc message :connection-id connection-id :source (if several? connection-id "imported") :kind (web/kind-label "opening" nil))
             several? (update :text #(str (sync/connector-label connection) ": " %)))))))


(defn- table-model
  "The table of `view`. With connections, accepted imported records carry their provenance and detected moves their
  evidence; an imported entry's connection is read from its id."
  {:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  [context {:keys [source preview?] :as view}]
  (let [work         (web/read-or-nil context ::entries/pending-entries {})
        catalogue    (web/read-or-nil context ::references/draft-catalogue {})
        accepted     (web/read-or-nil context ::acceptance/accepted-operations {})
        currency     (or (:currency (web/read-or-nil context ::currency/workspace-currency {})) "EUR")
        sources      (query-connections context)
        source       (source-of source sources)
        ;; Read once per table; unreadable, accepted records show without their provenance.
        origin       (when (seq sources)
                       (:records (web/read-or-nil context :tover.marketplace.operations.model/accepted-imported-operations-and-provenance {})))
        ;; Unreadable, detected Transfers show their connection without their evidence.
        moves        (when (seq sources)
                       (:moves (web/read-or-nil context :tover.marketplace.moves.model/pending-move-evidence {})))
        ;; Unreadable, imported rows show their connection without their proposal's notes.
        imports      (when (seq sources)
                       (let [ids (filterv provenance/import-entry-id? (map :entry-id (:entries work)))]
                         (when (seq ids) (:imports (web/read-or-nil context ::provenance/pending-imports {:entry-ids ids})))))
        ;; Unreadable, imported rows show blank Ozon columns.
        listings     (when (seq sources)
                       (let [ids (filterv (some-fn provenance/import-entry-id? provenance/opening-entry-id? provenance/return-cover-id?) (map :entry-id (:entries work)))]
                         (when (seq ids) (:lines (web/read-or-nil context :tover.marketplace.operations.model/pending-import-listings {:entry-ids ids})))))
        ;; Unreadable, calculated openings show their quantity without its origin.
        calculations (when (seq sources)
                       (let [ids (filterv (some-fn provenance/import-entry-id? provenance/opening-entry-id? provenance/opening-correction-id?) (map :entry-id (:entries work)))]
                         (when (seq ids) (web/read-or-nil context :tover.marketplace.openings.model/pending-opening-calculations {:entry-ids ids}))))
        messages     (when (and preview? (seq sources)) (opening-messages context sources))
        ;; Unreadable, product cells show no picture.
        images       (when (seq sources)
                       (:images (web/read-or-nil context :tover.marketplace.products.model/stock-item-images {})))]
    (when (and work catalogue accepted)
      (operations-grid (assoc view :opening-messages messages :catalogue catalogue :pending (:entries work) :findings (:findings work) :costs (:costs work) :accepted accepted :currency currency
                              :sources sources :source source :provenance origin :moves moves :imports imports :listings listings :images images :calculations calculations
                              :actors (into {} (map (juxt (comp str :actor) :actor-label))
                                            (actors/enrich context (map #(hash-map :actor %)
                                                                        (distinct (concat (keep :actor (mapcat :revisions accepted)) (keep :accepted-by origin)))))))))))


;; Server pages: the whole table stays here; the browser gets the rows it shows.


(def ^:private window-size 200)


(defonce ^:private snapshots
  ;; ponytail: one process keeps the newest 32 tables (each a whole grid); a shared store if the app runs on several.
  (java.util.Collections/synchronizedMap
    (proxy [java.util.LinkedHashMap] [16 0.75 true]
      (removeEldestEntry [_] (> (.size ^java.util.Map this) 32)))))


(defn- owner
  "Whose tables a request may read: the member in the workspace."
  {:malli/schema [:=> [:cat :map] :any]}
  [context]
  [(get-in context [:request :tover/identity :workspace-id]) (:user-id context)])


(defn- snapshot
  "The kept table `id` when `context`'s member made it."
  {:malli/schema [:=> [:cat :map [:maybe :string]] [:maybe :map]]}
  [context id]
  (let [kept (when id (.get ^java.util.Map snapshots id))]
    (when (= (owner context) (:owner kept)) kept)))


(defn page-window
  "Rows [start, start + 200) of a whole table, widened so an operation's rows are never split, or the window around
  the row `anchor-id`; merges count from the window's first row."
  {:malli/schema [:=> [:cat :map :int [:maybe :string]] :map]}
  [{:keys [rows merges]} start anchor-id]
  (let [rows   (vec rows)
        total  (count rows)
        anchor (when anchor-id (first (keep-indexed #(when (= anchor-id (:id %2)) %1) rows)))
        spans  (into {} (for [{:keys [row rowspan]} merges y (range row (+ row (or rowspan 1)))] [y [row (+ row (or rowspan 1))]]))
        from   (max 0 (min (if anchor (- anchor 66) start) (dec total)))
        from   (or (first (spans from)) from)
        to     (min total (+ from window-size))
        to     (or (when (< to total) (second (spans (dec to)))) to)]
    {:rows     (subvec rows from to)
     :merges   (vec (for [m merges :when (and (<= from (:row m)) (< (:row m) to))] (update m :row - from)))
     :viewport {:start from :end to :totalRows total :windowSize window-size}}))


(defn- order-key
  "Refreshes with the same key keep the operations already shown in place."
  {:malli/schema [:=> [:cat :map] :any]}
  [{:keys [preview mode sort direction filters editing source]}]
  [(boolean preview) (if preview "units" mode) sort direction filters (vec editing) source])


(defn- paged
  "What the browser gets of the whole table `model`: its first window (around the operation `anchor` when it is
  there, whose first row is `focusRowId`, else from row `start`), the ids `Select all` ticks and the pending entries, each saying whether a row
  shows it. The rest is kept for windows, revisions and filter values."
  {:malli/schema [:=> [:cat :map [:maybe :map] :any [:maybe :string] [:maybe :int]] [:maybe :map]]}
  [context model key anchor start]
  (when model
    (let [id     (str (random-uuid))
          rows   (:rows model)
          focus  (when anchor (first (keep-indexed #(when (= anchor (:groupId %2)) %1) rows)))
          shown  (into #{} (keep :entry) rows)
          window (page-window model (if focus (max 0 (- focus 66)) (or start 0)) nil)]
      (.put ^java.util.Map snapshots id
            {:owner (owner context) :order-key key
             :order (into {} (map-indexed (fn [i g] [g i])) (distinct (keep :groupId rows)))
             :model (select-keys model [:rows :merges :columns :revisions :provenance])})
      (-> (apply dissoc model :revisions :provenance (keys window))
          (merge window)
          (assoc :snapshot id
                 :selectable (vec (distinct (keep #(get-in % [:selection :id]) (mapcat :cells rows))))
                 :focusRowId (some->> focus (nth rows) :id))
          (update :pending (partial mapv #(assoc % :shown (contains? shown (:entry-id %)))))))))


(def ^:private TableInput
  [:map [:requestId :string] [:preview :boolean] [:mode {:optional true} [:maybe [:enum "units" "money"]]]
   [:sort {:optional true} [:maybe :string]] [:direction {:optional true} [:maybe [:enum "asc" "desc"]]]
   [:filters {:optional true} [:maybe :map]] [:editing {:optional true} [:vector :string]]
   [:below {:optional true} [:vector [:map [:entry :string] [:group :string]]]]
   [:source {:optional true} [:maybe [:string {:max 200}]]]
   ;; The table this one refreshes, and the operation to open the first window at.
   [:previous {:optional true} [:maybe [:string {:max 100}]]] [:anchor {:optional true} [:maybe [:string {:max 500}]]]
   ;; Where the grid shows rows now: the first window opens there, so the grid needs no other.
   [:start {:optional true} [:maybe [:int {:min 0}]]]])


(defview table
  {:route-data access :schema TableInput
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId preview previous anchor start] :as input} :input}]
  (let [version  (records/change-version)
        key      (order-key input)
        previous (snapshot context previous)
        shown    (when (= key (:order-key previous)) (:order previous))]
    {:type :signals
     :data {:_operationsTableJson
            (json {:requestId requestId
                   :model     (some-> (paged context
                                             (table-model context (assoc (select-keys input [:mode :sort :direction :filters :editing :below :source])
                                                                         :preview? preview :shown shown))
                                             key anchor start)
                                      (assoc :version version))})}}))


(defview table-window
  {:route-data access
   :schema     [:map [:requestId :string] [:snapshot [:string {:max 100}]] [:start [:int {:min 0}]] [:anchorId {:optional true} [:maybe [:string {:max 500}]]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId start anchorId] id :snapshot} :input}]
  (let [kept (snapshot context id)]
    {:type :signals
     :data {:_operationsWindowJson
            (json (cond-> {:requestId requestId :snapshot id}
                    kept (assoc :window (page-window (:model kept) start anchorId))))}}))


(defview history
  {:route-data access
   :schema     [:map [:requestId :string] [:snapshot [:string {:max 100}]] [:id [:string {:max 500}]] [:row [:string {:max 500}]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId id row] kept :snapshot} :input}]
  (let [{:keys [rows revisions provenance]} (:model (snapshot context kept))]
    {:type :signals
     :data {:_operationsHistoryJson
            (json (cond-> {:requestId requestId :id id}
                    (and (get revisions id) (some #(= row (:id %)) rows))
                    (assoc :revisions (get revisions id) :provenance (get provenance id))))}}))


(defn column-values
  "The distinct texts of a table's filter column `key`, for the smart input."
  {:malli/schema [:=> [:cat [:maybe :map] :string] [:vector :string]]}
  [{:keys [rows columns]} key]
  (let [x (first (keep-indexed #(when (= key (:filterKey %2)) %1) columns))]
    (if-not x
      []
      (into [] (comp (map #(let [cell (get (:cells %) x)] (str (or (:display cell) (:value cell) ""))))
                     (remove str/blank?) (distinct))
            rows))))


(defview filter-values
  {:route-data access
   :schema     [:map [:requestId :string] [:snapshot [:string {:max 100}]] [:key [:string {:max 100}]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId key] id :snapshot} :input}]
  {:type :signals
   :data {:_operationsValuesJson
          (json {:requestId requestId :snapshot id :key key :values (column-values (:model (snapshot context id)) key)})}})


(defn item-options
  "Active stock items, then products as `product:<id>` new variants (`:newItem`), matching the typed text, for the goods
  editor; `:fuzzy` marks a guess at a misspelling.
  A defect starts from a Regular item (board 23), so it is not offered Defective ones."
  {:malli/schema [:=> [:cat [:maybe :map] :string [:maybe :string]] :map]}
  [catalogue text kind]
  (if-not catalogue
    {:status "failed" :options []}
    {:status  "ok"
     :options (vec (for [{:keys [kind id label fuzzy]} (references/suggest (if (str/blank? text) "" text)
                                                                           (cond-> catalogue
                                                                             (= "defect" kind) (update :stock-items (partial remove #(= "defective" (:condition %))))))]
                     (cond-> (if (= "product" kind)
                               {:value (str "product:" id) :label (i18n/t "{product} — new variant" {:product label}) :newItem true}
                               {:value id :label label})
                       fuzzy (assoc :fuzzy true))))}))


(defview item-choices
  {:route-data access :schema [:map [:requestId :string] [:text [:string {:max 200}]] [:kind {:optional true} [:maybe [:string {:max 100}]]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId text kind]} :input}]
  {:type :signals
   :data {:_operationsItemsJson (json (assoc (item-options (web/read-or-nil context ::references/draft-catalogue {}) text kind) :requestId requestId))}})


(defview supplier-choices
  {:route-data access :schema [:map [:requestId :string] [:text [:string {:max 200}]]]
   :query      (fn [context input] {:context context :input input})}
  [{:keys [context] {:keys [requestId text]} :input}]
  (let [catalogue (web/read-or-nil context ::references/draft-catalogue {})
        query     (records/name-key (str/trim text))]
    {:type :signals
     :data {:_operationsSuppliersJson
            (json {:requestId requestId :status (if catalogue "ok" "failed")
                   :options   (vec (for [s     (sort-by (comp records/name-key :name) (:suppliers catalogue))
                                         :when (and (active? s) (str/includes? (records/name-key (:name s)) query))]
                                     {:value (:supplier-id s) :label (:name s)}))})}}))


;; Actions


(defn- listing-values
  "Review fix: `values` with the Ozon `listing`'s first article and its usable barcodes (comma-separated) for a picked
  product; whatever a client sent under those names is dropped."
  {:malli/schema [:=> [:cat :map [:maybe :map]] :map]}
  [values listing]
  (let [article (first (keep #(not-empty (str/trim %)) (str/split (str (:article listing)) #",")))]
    (cond-> (dissoc values "listing-article" "listing-barcodes")
      article (assoc "listing-article" article)
      (seq (:barcodes listing)) (assoc "listing-barcodes" (str/join "," (:barcodes listing))))))


(defaction save-operation
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]] [:revision [:int {:min 0}]]
                [:values [:map-of [:or :string :keyword] [:string {:max 1000}]]] [:commandId [:string {:min 1 :max 100}]]]}
  [context {:keys [workspaceId entryId revision values commandId]}]
  ;; Reads the saved entry to keep the rest of it, the catalogue to resolve names and the stock table for the
  ;; warehouse prefill; the first edit of an accepted operation starts from it, and a copy from its source. The
  ;; command rechecks everything.
  (let [catalogue               (runtime/read-model context ::references/draft-catalogue {})
        table                   (runtime/read-model context ::stock/stock-table {:hide-empty? true})
        values                  (update-keys values name)
        {:strs [amends copies]} (update-vals values not-empty)
        ;; Round 2: a product picked on an imported line takes its Ozon listing's article and barcode.
        listing                 (when (and (= "item" (get values "field")) (str/starts-with? (str (get values "value")) "product:"))
                                  (get (:lines (web/read-or-nil context :tover.marketplace.operations.model/pending-import-listings {:entry-ids [entryId]}))
                                       (get values "line-id")))
        values                  (listing-values values listing)
        pending                 (fn [id] (some #(when (= id (:entry-id %)) %) (:entries (runtime/read-model context ::entries/pending-entries {}))))
        accepted                (fn [id] (some #(when (some (comp #{id} :record-revision-id) (cons % (:revisions %))) (movements/collapse % (:lines %)))
                                               (runtime/read-model context ::acceptance/accepted-operations {})))
        saved                   (cond copies (or (pending copies) (accepted copies))
                                      (pos? revision) (pending entryId)
                                      amends (some-> (accepted amends) (assoc :amends amends)))]
    (web/descriptor ::entries/save-shared-inventory-entry commandId
                    (operation-input catalogue (stocked table) workspaceId entryId revision values saved))))


;; Page


(defn query-connections
  "The workspace's connections for the source select and the source column. A failed read gives no connections:
  they are a convenience and must not take the page down."
  {:malli/schema [:=> [:cat :map] [:vector [:map [:connection-id :string] [:account-label :string]]]]}
  [context]
  (try (mapv #(select-keys % [:connection-id :account-label])
             (:connections (runtime/read-model context ::connections/marketplace-connections-and-requirements {})))
       (catch Exception _ [])))


(defn query-page
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [request] :as context} {:keys [source openings] :as view}]
  (let [version     (records/change-version)
        connections (query-connections context)
        source      (source-of source connections)]
    {:workspace-id (get-in request [:tover/identity :workspace-id])
     :user-id      (get-in request [:tover/identity :user-id])
     :connections  connections
     :source       source
     ;; The connection page's Show: Preview opens with that store's openings.
     :openings     openings
     :model        (some-> (paged context (table-model context (assoc (select-keys view [:filters]) :preview? false :source source)) nil nil nil)
                           (assoc :version version))}))


(defn source-select
  "Board 45 `Inventory Review` · the source filter: every operation, user-made ones, imported ones, or one connection's when there are several;
  nothing without connections."
  {:malli/schema [:=> [:cat [:map [:connections [:sequential :map]] [:source {:optional true} [:maybe :string]]]] [:maybe schema/Hiccup]]}
  [{:keys [connections source]}]
  (when (seq connections)
    (into [:select.operations-source {:aria-label (i18n/t "Operation source")}]
          (for [[value label] (into [["" (i18n/t "All operations")] ["member" (i18n/t "User-made")] ["imported" (i18n/t "From Ozon")]]
                                    ;; One connection is the same set as From Ozon: it gets no option of its own.
                                    (when (< 1 (count connections))
                                      (for [connection connections] [(:connection-id connection) (sync/connector-label connection)])))]
            [:option {:value value :selected (= value (or source ""))} label]))))


(defn workbench
  {:malli/schema [:=> [:cat :map] schema/Hiccup]}
  [{:keys [workspace-id user-id model source openings] :as props}]
  (let [options {:requestCancellation "cleanup" :retry "never" :retryMaxCount 0}
        ;; Submit's review and the selection check share the review URL: neither may cancel the other.
        review  (assoc options :requestCancellation "disabled")]
    [:operations-workbench.operations-workbench.catalogue-workbench
     {:data-workspace-id            (str workspace-id)
      :data-user-id                 (str user-id)
      :data-source                  (or source "")
      :data-openings                openings
      :data-model                   (json model)
      :data-on:operations-query     (->expr (.catch (@view ::table evt.detail ~options) (fn [_] (.requestFailed el "table"))))
      :data-on:operations-window    (->expr (.catch (@view ::table-window evt.detail ~options) (fn [_] (.requestFailed el "window"))))
      :data-on:operations-history   (->expr (.catch (@view ::history evt.detail ~options) (fn [_] (.requestFailed el "history"))))
      :data-on:operations-values    (->expr (.catch (@view ::filter-values evt.detail ~options) (fn [_] (.requestFailed el "values"))))
      :data-on:operations-items     (->expr (.catch (@view ::item-choices evt.detail ~options) (fn [_] (.requestFailed el "items"))))
      :data-on:operations-suppliers (->expr (.catch (@view ::supplier-choices evt.detail ~options) (fn [_] (.requestFailed el "suppliers"))))
      :data-on:operations-add       (->expr (.catch (@action ::add-operation evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:operations-save      (->expr (.catch (@action ::save-operation evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-review         (->expr (.catch (@view :tover.inventory.web/review evt.detail ~review) (fn [_] (.requestFailed el "review"))))
      :data-on:operations-check     (->expr (.catch (@view :tover.inventory.web/review evt.detail ~review) (fn [_] (.requestFailed el "check"))))
      :data-on:stock-describe       (->expr (.catch (@action :tover.inventory.web/describe-entry evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-discard        (->expr (.catch (@action :tover.inventory.web/discard-entry evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-on:stock-accept         (->expr (.catch (@action :tover.inventory.web/accept evt.detail ~options) (fn [_] (.requestFailed el "save"))))
      :data-signals__ifmissing      (json {:_operationsTableJson  "null" :_operationsItemsJson   "null" :_operationsSuppliersJson "null"
                                           :_operationsWindowJson "null" :_operationsHistoryJson "null" :_operationsValuesJson    "null"
                                           :_stockReviewJson      "null" :_stockCheckJson        "null" :_stockSaveJson           "null" :inventoryChanged ""})
      :data-effect                  "el.tableResponse=JSON.parse($_operationsTableJson); el.windowResponse=JSON.parse($_operationsWindowJson); el.historyResponse=JSON.parse($_operationsHistoryJson); el.valuesResponse=JSON.parse($_operationsValuesJson); el.itemsResponse=JSON.parse($_operationsItemsJson); el.suppliersResponse=JSON.parse($_operationsSuppliersJson); el.reviewResponse=JSON.parse($_stockReviewJson); el.checkResponse=JSON.parse($_stockCheckJson); el.saveResponse=JSON.parse($_stockSaveJson); el.changed=$inventoryChanged"}
     [:div.smart-entry
      [:smart-entry#operations-smart {:data-ignore-morph ""}]
      [:div.smart-filters {:hidden true}]]
     [:div.sheet-toolbar
      [:div.sheet-change-status [:span.stock-save-status.quiet {:role "status"}]]
      [:div.sheet-actions
       (source-select props)
       (into [:select.operations-add {:aria-label (i18n/t "Add operation")} [:option {:value ""} (i18n/t "Add operation")]]
             (for [k operation-kinds] [:option {:value k :title (kind-hint k)} (web/kind-label k nil)]))
       (web/mode-switch {})
       (web/column-picker {})
       [:button.sheet-icon-button.stock-pending-filter {:type "button" :aria-pressed "false" :title (i18n/t "Preview pending changes") :aria-label (i18n/t "Preview pending changes")} (ui/sheet-icon :preview)]
       [:button.sheet-icon-button.stock-submit {:type "button" :disabled true :title (i18n/t "Submit pending changes") :aria-label (i18n/t "Submit pending changes")} (ui/sheet-icon :submit)]]]
     [:div.catalogue-notice.stock-notice {:role "status"}]
     [:div.operations-openings {:role "status"}]
     [:inventory-grid#operations-grid.stock-grid {:data-ignore-morph "" :aria-label (i18n/t "Operations")}]]))


(defpage page
  {:route  "/operations" :title "Operations · Tover" :parent :tover.shared.web.core/shell :route-data access :query query-page
   :schema [:map [:source {:optional true} [:string {:max 200}]] [:openings {:optional true} [:string {:max 200}]]]}
  [{:keys [model] :as props}]
  {:type :elements
   :html [:section.operations-page
          (if model
            (workbench props)
            [:p.management-empty {:role "alert"} (i18n/t "Operations could not be loaded.") " " [:a {:href "/operations"} (i18n/t "Retry")]])]})


(defn addition-input
  "The `Save Shared Inventory Entry` input of a smart-input addition: its header fields, then its lines, built edit by
  edit as the table would save them. Lines without an item are left out."
  {:malli/schema [:=> [:cat :map :map :uuid :string :map [:sequential :map]] :map]}
  [catalogue held workspace-id entry-id v lines]
  (let [lines  (vec (map-indexed (fn [i line] (assoc line "line-id" (str entry-id "-" i))) (filter #(seq (get % "item")) lines)))
        step   (fn [saved values] (operation-input catalogue held workspace-id entry-id 0 values saved))
        ;; An opening's date is sent only when the member set it; else Tover finds it.
        dated  (when (and (= "opening" (v "kind")) (seq (v "occurred-at"))) [{"field" "occurred-at" "value" (v "occurred-at")}])
        header (for [field ["supplier" "store" "counterparty" "from-warehouse" "to-warehouse" "reason" "direction" "amount"] :when (seq (v field))]
                 (if (= ["purchase" "supplier"] [(v "kind") field])
                   {"field" field "referenceName" (v field)}
                   {"field" field "value" (v field)}))
        cells  (for [line lines field ["item" "warehouse" "quantity" "price"] :when (seq (get line field))]
                 {"field" field "line-id" (get line "line-id") "side" (get line "side" "") "value" (get line field)})]
    (reduce step
            (assoc (step nil {"field" "create" "kind" (v "kind") "value" (v "occurred-at")}) :lines [])
            (concat dated header cells))))


(defaction add-operation
  "Board chapters 18–25 · Smart input Done: one new operation with its header fields and lines."
  {:route-data access
   :schema     [:map [:workspaceId :uuid] [:entryId [:string {:min 1 :max 500}]]
                [:values [:map-of [:or :string :keyword] [:string {:max 1000}]]]
                [:lines [:vector {:max 200} [:map-of [:or :string :keyword] [:string {:max 1000}]]]] [:commandId [:string {:min 1 :max 100}]]]}
  [context {:keys [workspaceId entryId values lines commandId]}]
  (let [catalogue (runtime/read-model context ::references/draft-catalogue {})
        held      (stocked (runtime/read-model context ::stock/stock-table {:hide-empty? true}))]
    (web/descriptor ::entries/save-shared-inventory-entry commandId
                    (addition-input catalogue held workspaceId entryId (update-keys values name) (mapv #(update-keys % name) lines)))))
