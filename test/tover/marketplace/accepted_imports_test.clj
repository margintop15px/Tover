(ns tover.marketplace.accepted-imports-test
  "Board chapter 45 slice 9 · Read accepted imported operations and provenance: an accepted record that came from a
  connection names its source operation and revision, who accepted it and how, the mapping each line used, later
  source revisions and their pending proposal. On the Operations page the source badge marks the record and its
  Revisions panel opens the provenance; manual records are unchanged and no buyer data reaches the page."
  (:require
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [charred.api :as charred]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [dev.onionpancakes.chassis.core :as chassis]
    [tover.catalogues.records :as records]
    [tover.inventory.acceptance.model :as acceptance]
    [tover.inventory.entries.model :as entries]
    [tover.inventory.operations.web :as operations-web]
    [tover.marketplace.corrections-test :as ct]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.operations-test :as ot]
    [tover.marketplace.operations.model :as operations]
    [tover.marketplace.products.model :as products]
    [tover.marketplace.provenance :as provenance]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.sync.observations :as observations]
    [tover.shared.web.core]
    [tover.support :as support]
    [tover.workspaces.currency.model :as currency]))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model
                          'tover.inventory.stock-items.model 'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.inventory.references 'tover.marketplace.connections.model 'tover.marketplace.sync.model
                          'tover.marketplace.products.model 'tover.marketplace.products.guard 'tover.marketplace.warehouses.model
                          'tover.marketplace.provenance 'tover.marketplace.operations.model
                          'tover.marketplace.operations.corrections
                          'tover.workspaces.currency.model 'tover.shared.web.core 'tover.inventory.operations.web])
    (f))
  guard-test/unit-authority)


(def c ot/c)
(def workspace ot/workspace)
(def member ot/member)
(def connector (sync/connector-actor c))
(def sale (str c ":fbs-posting:P1"))
(def record (provenance/import-entry-id sale))
(def ^{:malli/schema (:malli/schema (meta #'ct/setup!))} setup! @#'ct/setup!)
(def ^{:malli/schema (:malli/schema (meta #'ct/posting))} posting @#'ct/posting)
(def ^{:malli/schema (:malli/schema (meta #'ct/save!))} save! @#'ct/save!)
(def ^{:malli/schema (:malli/schema (meta #'ct/accept-all!))} accept-all! @#'ct/accept-all!)
(def ^{:malli/schema (:malli/schema (meta #'ot/operation))} operation @#'ot/operation)
(def ^{:malli/schema (:malli/schema (meta #'ot/seed!))} seed! @#'ot/seed!)


(defn- execute!
  {:malli/schema [:=> [:cat :map :string :map] :any]}
  [ctx command-id input]
  (runtime/execute! ctx ::entries/save-shared-inventory-entry {:command-id command-id :input input}))


(defn- provenance-of
  {:malli/schema [:=> [:cat :map [:* :any]] [:vector :map]]}
  [ctx & {:as input}]
  (:records (runtime/read-model ctx ::operations/accepted-imported-operations-and-provenance (or input {}))))


(defn- record-of
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx record-id]
  (some #(when (= record-id (:record-id %)) %) (provenance-of ctx)))


(defn- table
  "The Operations page's table, as the page sends it."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [ctx view]
  (charred/read-json (charred/write-json-str (:model (operations-web/query-page (assoc ctx :request {:tover/identity {:workspace-id workspace}}) view)))
                     :key-fn keyword))


(defn- history
  "What the Revisions panel of operation `group` reads from the server for the table `model`."
  {:malli/schema [:=> [:cat :map :map :string] :map]}
  [ctx model group]
  (let [{:bel/keys [query] render :bel/fn} (bel/get-view ::operations-web/history)
        row (some #(when (= "item-history" (:type %)) (:row %)) (mapcat :actions (mapcat :cells (filter #(= group (:groupId %)) (:rows model)))))
        input {:requestId "h" :snapshot (:snapshot model) :id group :row (or row "")}]
    (charred/read-json (get-in (render (query (assoc ctx :request {:tover/identity {:workspace-id workspace}}) input)) [:data :_operationsHistoryJson])
                       :key-fn keyword)))


(defn- column
  {:malli/schema [:=> [:cat :map :string :string] :any]}
  [model group key]
  (let [x (.indexOf ^java.util.List (mapv :key (:columns model)) key)
        c (get (:cells (some #(when (= group (:groupId %)) %) (:rows model))) x)]
    (or (:display c) (:value c))))


;; Board 45 slice 9 · Read accepted imported operations and provenance


(deftest accepted-as-proposed
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! accept-imports!]} (setup! repo)]
        (testing "Given P1 accepted as proposed by a member"
          (observe! (posting))
          (intake!)
          (is (= 1 (accept-imports!))))
        (testing "then its record names the source operation, revision, member and the mapping per line"
          (let [row (record-of ctx record)]
            (is (= {:record-id       record :source-operation-id sale         :connection-id c     :connection-label "Ozon · Shop"
                    :revision        1      :accepted-by         (str member) :automatic     false :edited           false
                    :later-revisions []}
                   (select-keys row [:record-id :source-operation-id :connection-id :connection-label :revision :accepted-by
                                     :automatic :edited :later-revisions])))
            (is (= [{:line-key "1" :external-product-id (str c ":100") :listing "Mug red" :mapping-revision 1 :stock-item-id "red"}]
                   (map #(dissoc % :ozon) (:mappings row))))
            (is (= "Mug red" (get-in row [:mappings 0 :ozon :name])) "round 2: the listing's Ozon facts for the expanded row")
            (is (= #{:sku :barcode :article :name :image :barcodes} (set (keys (get-in row [:mappings 0 :ozon])))))
            (is (some? (:accepted-at row)))
            (is (nil? (:pending-proposal row)))))
        (testing "and another connection's filter shows none"
          (is (empty? (provenance-of ctx :connection-id "other")))
          (is (= [record] (map :record-id (provenance-of ctx :connection-id c)))))))))


(deftest edited-acceptance
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry-of]} (setup! repo)
            id (entry-of "P1")]
        (testing "Given a member edited P1 to 2 and accepted it"
          (observe! (posting))
          (intake!)
          (save! ctx id 1 {:occurred-at "2026-11-10T09:00:00Z"
                           :lines       [{:line-id (str sale "/1") :stock-item-id "red" :warehouse-id "home" :quantity 2}]})
          (accept-all! ctx "acc-edit" [[id 2]]))
        (testing "then the member accepted it, edited"
          (is (= [(str member) false true 1]
                 ((juxt :accepted-by :automatic :edited :revision) (record-of ctx record)))))))))


(deftest pending-amendment
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! accept-imports! corrections!]} (setup! repo)]
        (testing "Given P1 accepted at revision 1"
          (observe! (posting))
          (intake!)
          (accept-imports!))
        (testing "and a later revision stating 2"
          (observe! (posting :quantity "2"))
          (is (= 1 (corrections!))))
        (testing "then the record lists the later revision and its pending amendment"
          (let [row (record-of ctx record)]
            (is (= 1 (:revision row)) "the record still reflects revision 1")
            (is (= [[2 "delivered" true]] (map (juxt :revision :status (comp some? :observed-at)) (:later-revisions row)))
                "a later revision says its number, status and when it was observed")
            (is (= {:entry-id (provenance/correction-entry-id sale 1) :kind "amendment" :revision 2 :source-conflict false}
                   (:pending-proposal row)))))
        (testing "and once the amendment is accepted the record reflects revision 2, with nothing pending"
          (accept-all! ctx "acc-fix" [[(provenance/correction-entry-id sale 1) 1]])
          (let [row (record-of ctx record)]
            (is (= [2 [] nil] ((juxt :revision :later-revisions :pending-proposal) row)))))))))


;; The Operations page


(deftest the-source-badge-marks-accepted-imported-records
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! accept-imports! corrections!]} (setup! repo)]
        (execute! ctx "m1" {:workspace-id workspace :entry-id "m1" :kind "sale" :occurred-at "2026-11-05T09:00:00Z"
                            :lines        [{:line-id "m1/1" :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (accept-all! ctx "acc-m1" [["m1" 1]])
        (observe! (posting))
        (intake!)
        (accept-imports!)
        (observe! (posting :quantity "2"))
        (corrections!)
        (let [model (table ctx {})]
          (testing "the accepted imported record carries its connection; the manual one stays blank"
            (is (= "Ozon · Shop" (column model record "source")))
            (is (= "" (column model "m1" "source"))))
          (testing "its Revisions panel opens the provenance, read-only"
            (is (nil? (:provenance model)) "the table leaves it on the server")
            (let [details (:provenance (history ctx model record))]
              (is (nil? (:source details)) "the source column already names it")
              (is (= "fbs-posting:P1" (:operation details)))
              (is (= 1 (:revision details)))
              (is (= "Accepted as proposed" (:how details)))
              (is (= ["Mug red → Mug / red · mapping revision 1 · SKU 100"] (:lines details)))
              (is (= [2] (map :revision (:later details))))
              (is (= "Amendment pending" (:pending details)))
              (is (= "Revisions and source" (some #(when (= "item-history" (:type %)) (:label %))
                                                  (mapcat :actions (mapcat :cells (filter #(= record (:groupId %)) (:rows model))))))))
            (is (nil? (:provenance (history ctx model "m1"))))
            (is (= "Revisions" (some #(when (= "item-history" (:type %)) (:label %))
                                     (mapcat :actions (mapcat :cells (filter #(= "m1" (:groupId %)) (:rows model))))))
                "a manual record keeps its Revisions action"))
          (testing "the pending amendment stays in place on the record"
            (is (some #(= (provenance/correction-entry-id sale 1) (:entry %)) (:rows model)))))))))


(deftest no-buyer-data-in-the-provenance
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake! accept-imports!]} (setup! repo)
            buyer (observations/write-json {:customer {:name "Ivan Petrov" :phone "+79990001122" :address "Lenina 1, Tver"}})]
        (seed! ctx ::sync/source-operation-observed (operation "P1" 1 :facts buyer))
        (intake!)
        (is (= 1 (accept-imports!)))
        (seed! ctx ::sync/source-operation-observed (operation "P1" 2 :facts buyer :lines (@#'ot/lines "100" "2")))
        (let [{:bel/keys [fn query]} (bel/get-page ::operations-web/page)
              html                   (chassis/html (:html (fn (query (assoc ctx :request {:tover/identity {:workspace-id workspace}}) {}))))
              panel                  (charred/write-json-str (history ctx (table ctx {}) record))]
          (is (str/includes? panel "Accepted as proposed") "the Revisions panel reads the provenance")
          (doseq [text ["Ivan" "Petrov" "79990001122" "Lenina"]]
            (is (not (str/includes? html text)) text)
            (is (not (str/includes? panel text)) text)))))))


(deftest manual-records-read-no-provenance
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx]} (setup! repo)]
        (execute! ctx "m1" {:workspace-id workspace :entry-id "m1" :kind "sale" :occurred-at "2026-11-05T09:00:00Z"
                            :lines        [{:line-id "m1/1" :stock-item-id "red" :warehouse-id "home" :quantity 1}]})
        (accept-all! ctx "acc-m1" [["m1" 1]])
        (is (empty? (provenance-of ctx)))
        (is (= 1 (count (remove (comp #{"opening"} :kind) (runtime/read-model ctx ::acceptance/accepted-operations {})))))))))


;; Marketplace 7 · Acceptance records the links it resolves


(defn- rows-of
  {:malli/schema [:=> [:cat :map :qualified-keyword :keyword] [:map-of :string :map]]}
  [ctx model id-key]
  (into {} (map (juxt id-key identity)) (records/all-records ctx model id-key)))


(defn- external-warehouse
  "An observed Ozon warehouse of the connection, unmapped."
  {:malli/schema [:=> [:cat :string :string :string] :map]}
  [type source-id name]
  (let [id (str c ":" type ":" source-id)]
    {:external-warehouse-id id :entity-id id :connection-id c :source-id source-id :revision 1
     :payload-hash          (apply str (repeat 64 "c")) :adapter-version "test" :observed-at    ot/at :last-observed-at ot/at
     :source-revision-id    (str id "#1")               :name            name   :warehouse-type type  :active           true  :facts (observations/write-json {})}))


(defn- op
  "A source operation of `kind` with id `<c>:<kind>:<source-id>`; by default a delivered FBS posting of 3 red mugs."
  {:malli/schema [:=> [:cat :string :string [:* :any]] :map]}
  [kind source-id & {:as fields}]
  (let [id (str c ":" kind ":" source-id)]
    (merge (operation source-id 1) {:source-operation-id id :entity-id id :source-revision-id (str id "#1") :kind kind}
           fields)))


(defn- selection
  {:malli/schema [:=> [:cat :map [:sequential :string]] :map]}
  [ctx source-operation-ids]
  (let [pending (runtime/coeffect ::entries/pending ctx {})
        ids     (mapv provenance/import-entry-id source-operation-ids)]
    {:selection (mapv (fn [id] {:entry-id id :revision (some #(when (= id (:entry-id %)) (:revision %)) pending)}) ids)
     :order     ids}))


(defn- review-of
  {:malli/schema [:=> [:cat :map [:* :string]] :map]}
  [ctx & source-operation-ids]
  (runtime/read-model ctx ::acceptance/inventory-review (selection ctx source-operation-ids)))


(defn- accept!
  "Reviews and accepts the pending entries of `source-operation-ids`; the events the acceptance emitted."
  {:malli/schema [:=> [:cat :map :string [:* :string]] [:vector :map]]}
  [ctx acceptance-id & source-operation-ids]
  (let [{:keys [selection]} (selection ctx source-operation-ids)
        emitted             (atom nil)
        plan                acceptance/plan]
    (with-redefs [acceptance/plan (fn [& args] (let [result (apply plan args)] (reset! emitted (:events result)) result))]
      (accept-all! ctx acceptance-id (mapv (juxt :entry-id :revision) selection)))
    (vec @emitted)))


(defn- of-type
  {:malli/schema [:=> [:cat [:sequential :map] :qualified-keyword] [:vector :map]]}
  [events type]
  (filterv #(= type (:type %)) events))


(defn- pending-entry
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx source-operation-id]
  (let [id (provenance/import-entry-id source-operation-id)]
    (some #(when (= id (:entry-id %)) %) (runtime/coeffect ::entries/pending ctx {}))))


(defn- pending-line
  {:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  [ctx source-operation-id]
  (first (:lines (pending-entry ctx source-operation-id))))


(def ^:private teapot (str c ":fbs-posting:T1"))


(defn- unknown-teapot!
  "Listing 300 `Teapot`, unmatched, sold from the unmapped seller warehouse 9 `Seller 9` in posting T1 (and `more`)."
  {:malli/schema [:=> [:cat :map [:* :string]] :nil]}
  [{:keys [ctx intake!]} & more]
  (seed! ctx ::sync/external-product-observed (@#'ot/listing "300" "Teapot"))
  (seed! ctx ::sync/external-warehouse-observed (external-warehouse "fbs" "9" "Seller 9"))
  (doseq [[hour id] (map vector (range 9 24) (cons "T1" more))]
    (seed! ctx ::sync/source-operation-observed (op "fbs-posting" id :lines (@#'ot/lines "300" "1") :from-warehouse (str c ":fbs:9")
                                                    :occurred-at (format "2026-11-10T%02d:00:00Z" hour))))
  (intake!)
  nil)


(deftest accepting-unknown-listing-registers-and-maps
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!] :as setup} (setup! repo)
            item (str "item:" teapot "/1")
            store (str "warehouse:" teapot "/1")]
        (unknown-teapot! setup)
        (testing "Given a pending Sale naming the Ozon listing and warehouse"
          (is (= {:product-name "Teapot" :warehouse-name "Seller 9" :unit "pcs"}
                 (select-keys (pending-line ctx teapot) [:product-name :warehouse-name :unit :stock-item-id]))))
        (let [events (accept! ctx "acc-t1" teapot)]
          (testing "accepting it registers the product, item and warehouse and saves both links"
            (is (= 1 (count (of-type events :tover.catalogues.products.model/product-registered))))
            (is (= [item] (map (comp :stock-item-id :data) (of-type events :tover.inventory.stock-items.model/stock-item-registered))))
            (is (= [store] (map (comp :warehouse-id :data) (of-type events :tover.catalogues.warehouses.model/warehouse-registered))))
            (is (= [[(str c ":300") item "confirmed" 1 (str member)]]
                   (map (comp (juxt :external-product-id :stock-item-id :state :mapping-revision :changed-by) :data)
                        (of-type events :tover.marketplace.products.model/external-product-mapped))))
            (is (= [[(str c ":fbs:9") store "fbs" "confirmed"]]
                   (map (comp (juxt :external-warehouse-id :warehouse-id :warehouse-type :state) :data)
                        (of-type events :tover.marketplace.warehouses.model/external-warehouse-mapped))))))
        (testing "and a later operation of the listing resolves to the item and warehouse"
          (seed! ctx ::sync/source-operation-observed (op "fbs-posting" "T2" :lines (@#'ot/lines "300" "1") :from-warehouse (str c ":fbs:9")))
          (intake!)
          (is (= {:stock-item-id item :warehouse-id store}
                 (select-keys (pending-line ctx (str c ":fbs-posting:T2")) [:stock-item-id :warehouse-id :product-name :warehouse-name]))))))))


(deftest picked-product-registers-the-variant
  ;; Board 17, 2026-12-02: a label the product has is that item only when the articles match too.
  (doseq [[label article expected] [["pot" "TP-1" (str "item:" teapot "/1")] [" RED " nil "red"]]]
    (support/with-store
      (fn [repo _]
        (let [{:keys [ctx] :as setup} (setup! repo)
              entry                   (provenance/import-entry-id teapot)]
          (unknown-teapot! setup)
          (testing (str "Round 2 · Given the member picked product Mug for the Teapot listing, variant " label)
            (let [line (cond-> (-> (pending-line ctx teapot) (dissoc :product-name :article) (assoc :product-id "mug" :variant-label label))
                         article (assoc :article article))]
              (save! ctx entry 1 {:occurred-at "2026-11-10T09:00:00Z" :lines [line]})))
          (let [events (accept! ctx (str "acc-" (str/trim label)) teapot)]
            (testing "no product is registered; a new label registers the item under Mug, a taken one with the same article is that item"
              (is (empty? (of-type events :tover.catalogues.products.model/product-registered)))
              (is (= (if (= "red" expected) [] [[expected "mug" label]])
                     (map (comp (juxt :stock-item-id :product-id :variant-label) :data)
                          (of-type events :tover.inventory.stock-items.model/stock-item-registered)))))
            (testing "and the listing is mapped to it"
              (is (= [[(str c ":300") expected]]
                     (map (comp (juxt :external-product-id :stock-item-id) :data)
                          (of-type events :tover.marketplace.products.model/external-product-mapped)))))))))))


(deftest a-taken-variant-with-another-article-blocks
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx] :as setup} (setup! repo)
            entry                   (provenance/import-entry-id teapot)]
        (unknown-teapot! setup)
        (testing "Board 17, 2026-12-02 · Given Mug's variant red (no article) picked for a listing with article TP-1"
          (let [line (-> (pending-line ctx teapot) (dissoc :product-name) (assoc :product-id "mug" :variant-label "red" :article "TP-1"))]
            (save! ctx entry 1 {:occurred-at "2026-11-10T09:00:00Z" :lines [line]})))
        (let [{:keys [problems valid? registrations]} (review-of ctx teapot)]
          (testing "the review blocks the line on its variant, naming the existing item and its article"
            (is (not valid?))
            (is (= [{:entry-id entry :line-id (str teapot "/1") :field :variant-label :code :variant-article-differs :stock-item-id "red" :article ""}]
                   (filterv #(= :variant-article-differs (:code %)) problems)))
            (is (not-any? #(= :stock-item (:type %)) registrations) "no stock item is registered"))
          (is (= [:validation "This variant exists with another article. Pick that stock item, or rename the variant."]
                 (acceptance/rejection :variant-article-differs))))))))


(deftest picked-item-changes-mapping
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx observe! intake! entry-of]} (setup! repo)]
        (testing "Given P1 of listing 100 (mapped to red) set by a member to blue"
          (observe! (posting))
          (intake!)
          (save! ctx (entry-of "P1") 1 {:occurred-at "2026-11-10T09:00:00Z"
                                        :lines       [{:line-id (str sale "/1") :stock-item-id "blue" :warehouse-id "home" :quantity 3}]}))
        (let [events (accept! ctx "acc-blue" sale)]
          (testing "accepting it changes the listing's mapping from red to blue"
            (is (= [[(str c ":100") "red" "blue" "confirmed" 2]]
                   (map (comp (juxt :external-product-id :previous-stock-item-id :stock-item-id :state :mapping-revision) :data)
                        (of-type events :tover.marketplace.products.model/product-mapping-changed))))
            (is (empty? (of-type events :tover.marketplace.products.model/external-product-mapped)))
            (is (empty? (of-type events :tover.marketplace.warehouses.model/external-warehouse-mapped))
                "the seller warehouse was already mapped to Home")))))))


(deftest two-rows-one-listing-one-product
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx] :as setup} (setup! repo)
            t2 (str c ":fbs-posting:T2")
            item                    (str "item:" teapot "/1")]
        (unknown-teapot! setup "T2")
        (let [events (accept! ctx "acc-two" teapot t2)
              lines  (vals (rows-of ctx ::acceptance/record-lines :record-line-id))]
          (is (= 1 (count (of-type events :tover.catalogues.products.model/product-registered))))
          (is (= [item] (map (comp :stock-item-id :data) (of-type events :tover.inventory.stock-items.model/stock-item-registered))))
          (is (= [item] (map (comp :stock-item-id :data) (of-type events :tover.marketplace.products.model/external-product-mapped))))
          (is (= 1 (count (of-type events :tover.marketplace.warehouses.model/external-warehouse-mapped))))
          (is (= 2 (count (filter #(= item (:stock-item-id %)) lines))) "both lines name the one item"))))))


(defn- spb!
  "Cluster 4007 `name` and Ozon warehouse 8 in it, observed."
  {:malli/schema [:=> [:cat :map :string] :string]}
  [ctx name]
  (let [cluster (str c ":ozon-cluster:4007")]
    (seed! ctx ::sync/external-warehouse-observed (external-warehouse "ozon-cluster" "4007" name))
    (seed! ctx ::sync/external-warehouse-observed (external-warehouse "fbo" "8" "СПБ_ШУШАРЫ_РФЦ"))
    (seed! ctx ::sync/external-warehouse-clustered {:external-warehouse-id (str c ":fbo:8") :cluster-id cluster})
    cluster))


(deftest accepting-a-supply-creates-the-cluster-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            cluster               (spb! ctx "Санкт-Петербург и СЗО")
            sold                  (str c ":fbo-posting:F1")
            moved                 (str c ":supply:S1")]
        (testing "Given an FBO sale from Ozon 8 and a supply from the seller warehouse to its cluster, both unmapped"
          (seed! ctx ::sync/source-operation-observed (op "fbo-posting" "F1" :from-warehouse (str c ":fbo:8") :lines (@#'ot/lines "100" "1")))
          (seed! ctx ::sync/source-operation-observed (op "supply" "S1" :status "completed" :from-warehouse (str c ":fbs:3") :to-warehouse cluster
                                                          :occurred-at "2026-11-09T09:00:00Z" :lines (@#'ot/lines "100" "2")))
          (intake!)
          (is (= "Ozon · Санкт-Петербург и СЗО" (:warehouse-name (pending-line ctx sold))))
          (is (= "Ozon · Санкт-Петербург и СЗО" (:to-warehouse-name (pending-entry ctx moved)))))
        (let [events (accept! ctx "acc-spb" sold moved)
              store  (str "warehouse:" sold "/1")]
          (testing "accepting both registers one warehouse and maps the cluster once, no Ozon warehouse"
            (is (= [["Ozon · Санкт-Петербург и СЗО" store]]
                   (map (comp (juxt :name :warehouse-id) :data) (of-type events :tover.catalogues.warehouses.model/warehouse-registered))))
            (is (= [[cluster store "ozon-cluster"]]
                   (map (comp (juxt :external-warehouse-id :warehouse-id :warehouse-type) :data)
                        (of-type events :tover.marketplace.warehouses.model/external-warehouse-mapped))))))))))


(deftest returns-share-one-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            returned              (fn [store id]
                                    (assoc (dissoc (op "return" id :return-schema "fbo" :status "ReturnedToOzon" :lines (@#'ot/lines "100" "1")) :from-warehouse)
                                           :connection-id store :source-operation-id (str store ":return:" id) :entity-id (str store ":return:" id)
                                           :source-revision-id (str store ":return:" id "#1")))
            id                    (fn [store n] (str store ":return:" n))
            links                 #(map (juxt (comp :external-warehouse-id :data) (comp :warehouse-id :data))
                                        (concat (of-type % :tover.marketplace.warehouses.model/external-warehouse-mapped)
                                                (of-type % :tover.marketplace.warehouses.model/warehouse-mapping-changed)))
            choose!               (fn [source-id warehouse]
                                    (let [{:keys [entry-id revision lines] :as entry} (pending-entry ctx source-id)]
                                      (save! ctx entry-id revision (-> (select-keys entry [:kind])
                                                                       (assoc :occurred-at "2026-11-12T09:00:00Z"
                                                                              :lines (mapv #(-> % (dissoc :warehouse-name) (assoc :warehouse-id warehouse)) lines))))))]
        (ot/connect-store! ctx "c2")
        (doseq [n ["R1" "R2" "R3"]] (seed! ctx ::sync/source-operation-observed (returned c n)))
        (intake!)
        (testing "a return put in a cluster's warehouse by a member links nothing"
          (choose! (id c "R1") "ozon-7")
          (is (= [] (links (accept! ctx "acc-1" (id c "R1"))))))
        (testing "the first one accepted as proposed creates the warehouse"
          (let [events    (accept! ctx "acc-2" (id c "R2"))
                warehouse (:warehouse-id (:data (first (of-type events :tover.catalogues.warehouses.model/warehouse-registered))))]
            (is (= [[(provenance/returns-place c) warehouse]] (links events)))
            (testing "the next ones of every store go there"
              (seed! ctx ::sync/source-operation-observed (returned "c2" "R9"))
              (intake!)
              (is (= [warehouse warehouse] (map #(:warehouse-id (pending-line ctx %)) [(id c "R3") (id "c2" "R9")])))
              (is (= [[(provenance/returns-place "c2") warehouse]] (links (accept! ctx "acc-3" (id "c2" "R9"))))))
            (testing "another choice for one return keeps the link"
              (choose! (id c "R3") "home")
              (is (= [] (links (accept! ctx "acc-4" (id c "R3"))))))))))))


(deftest listing-name-equals-archived-product
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx] :as setup} (setup! repo)]
        (seed! ctx :tover.catalogues.products.model/product-registered {:product-id "teapot" :name "Teapot" :status "active" :revision 1})
        (seed! ctx :tover.catalogues.products.model/product-archived {:product-id "teapot" :status "archived" :revision 2})
        (unknown-teapot! setup)
        (let [{:keys [problems registrations valid?]} (review-of ctx teapot)]
          (is (not valid?))
          (is (some #(= :archived-reference (:code %)) problems) (pr-str problems))
          (is (empty? registrations) "no duplicate product or item"))))))


(deftest two-clusters-cannot-share-a-tover-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            sold                  (str c ":fbo-posting:F1")]
        (testing "Given cluster 4007 named like Ozon 7's cluster, whose Tover warehouse is `Ozon · 7`"
          (seed! ctx :tover.catalogues.warehouses.model/warehouse-updated {:warehouse-id "ozon-7" :name "Ozon · 7" :status "active" :revision 2})
          (spb! ctx "7")
          (seed! ctx ::sync/source-operation-observed (op "fbo-posting" "F1" :from-warehouse (str c ":fbo:8") :lines (@#'ot/lines "100" "1")))
          (intake!))
        (testing "the review refuses to map a second cluster to it"
          (is (= [{:entry-id (provenance/import-entry-id sold) :line-id (str sold "/1") :code :fbo-warehouse-taken :warehouse-id "ozon-7"}]
                 (filterv #(= :fbo-warehouse-taken (:code %)) (:problems (review-of ctx sold)))))
          (is (= [:validation "Already used for another Ozon warehouse."] (acceptance/rejection :fbo-warehouse-taken))))))))


(def ^:private c2 "00000000-0000-0000-0000-00000000c046")


(defn- op2
  "An FBO sale of 3 red mugs from Ozon warehouse `warehouse` of the second store."
  {:malli/schema [:=> [:cat :string :string] :map]}
  [source-id warehouse]
  (let [id (str c2 ":fbo-posting:" source-id)]
    (assoc (op "fbo-posting" source-id :from-warehouse (str c2 ":fbo:" warehouse))
           :source-operation-id id :entity-id id :source-revision-id (str id "#1") :connection-id c2 :occurred-at "2026-11-10T10:00:00Z")))


(deftest a-second-store-lands-in-the-same-warehouse
  (doseq [linked? [true false]]
    (support/with-store
      (fn [repo _]
        (let [{:keys [ctx intake!]} (setup! repo)
              cluster               (str c ":ozon-cluster:4007")
              own                   (str c ":fbo-posting:F1")
              sold                  (str c2 ":fbo-posting:F2")
              cluster2              (str c2 ":ozon-cluster:4007")
              mapped                #(map (comp (juxt :external-warehouse-id :warehouse-id) :data)
                                          (of-type % :tover.marketplace.warehouses.model/external-warehouse-mapped))]
          (ot/connect-store! ctx c2)
          (spb! ctx "Санкт-Петербург и СЗО")
          (doseq [[type id name] [["ozon-cluster" "4007" "Санкт-Петербург и СЗО"] ["fbo" "8" "СПБ_ШУШАРЫ_РФЦ"]]
                  :let           [row (external-warehouse type id name) id (str c2 ":" type ":" id)]]
            (seed! ctx ::sync/external-warehouse-observed (assoc row :external-warehouse-id id :entity-id id :connection-id c2 :source-revision-id (str id "#1"))))
          (seed! ctx ::sync/external-warehouse-clustered {:external-warehouse-id (str c2 ":fbo:8") :cluster-id cluster2})
          (seed! ctx ::sync/source-operation-observed (op "fbo-posting" "F1" :from-warehouse (str c ":fbo:8")))
          (if linked?
            (testing "the first store's cluster is linked and its warehouse renamed by a member"
              (intake!)
              (accept! ctx "acc-1" own)
              (seed! ctx :tover.catalogues.warehouses.model/warehouse-updated
                     {:warehouse-id (str "warehouse:" own "/1") :name "Питер" :status "active" :revision 2})
              (seed! ctx ::sync/source-operation-observed (op2 "F2" "8"))
              (intake!)
              (is (= (str "warehouse:" own "/1") (:warehouse-id (pending-line ctx sold))))
              (let [events (accept! ctx "acc-2" sold)]
                (is (empty? (of-type events :tover.catalogues.warehouses.model/warehouse-registered)))
                (is (= [[cluster2 (str "warehouse:" own "/1")]] (mapped events)))))
            (testing "both stores' first sales accepted together register one warehouse"
              (seed! ctx ::sync/source-operation-observed (op2 "F2" "8"))
              (intake!)
              (let [events (accept! ctx "acc-1" own sold)
                    ids    (map (comp :warehouse-id :data) (of-type events :tover.catalogues.warehouses.model/warehouse-registered))]
                (is (= 1 (count ids)))
                (is (= #{[cluster (first ids)] [cluster2 (first ids)]} (set (mapped events))))))))))))


(deftest the-migration-links-a-second-store-to-the-same-warehouse
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx]} (setup! repo)
            link!         (fn [cluster]
                            (runtime/execute! ctx :tover.marketplace.warehouses.model/link-warehouse-to-cluster
                                              {:command-id (str "link-" cluster)
                                               :input      {:connection-id c2 :external-warehouse-id (str c2 ":ozon-cluster:" cluster) :warehouse-id "ozon-7"}}))
            id            (str c2 ":ozon-cluster:4039")]
        (ot/connect-store! ctx c2)
        (seed! ctx ::sync/external-warehouse-observed
               (assoc (external-warehouse "ozon-cluster" "4039" "Москва") :external-warehouse-id id :entity-id id :connection-id c2))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Already used for another Ozon warehouse" (link! "4039")))
        (is (= [[:tover.catalogues.records/inventory-changed {:workspace-id (:workspace-id ctx)}]]
               (:fx (runtime/decide :tover.marketplace.warehouses.model/link-warehouse-to-cluster
                                    {:scope     {:workspace-id (:workspace-id ctx)} :actor (random-uuid) :now (java.time.Instant/now) :mappings {} :linked {}
                                     :externals [{:external-warehouse-id id :provider-warehouse-type "ozon-cluster" :warehouse-type "ozon-cluster"}]}
                                    {:connection-id c2 :external-warehouse-id id :warehouse-id "free"})))
            "what the store proposes is looked at again")
        (link! "7")
        (is (= "ozon-7" (get-in (runtime/coeffect :tover.marketplace.warehouses.model/mappings ctx {}) [(str c2 ":ozon-cluster:7") :warehouse-id])))))))


(deftest another-cluster-is-still-refused
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            sold                  (str c2 ":fbo-posting:F2")
            entry                 (provenance/import-entry-id sold)]
        (ot/connect-store! ctx c2)
        (seed! ctx ::sync/external-warehouse-observed
               (let [id (str c2 ":ozon-cluster:4039")]
                 (assoc (external-warehouse "ozon-cluster" "4039" "Москва") :external-warehouse-id id :entity-id id :connection-id c2)))
        (seed! ctx ::sync/external-warehouse-clustered {:external-warehouse-id (str c2 ":fbo:7") :cluster-id (str c2 ":ozon-cluster:4039")})
        (seed! ctx ::sync/source-operation-observed (op2 "F2" "7"))
        (intake!)
        (testing "a member picks the first store's warehouse of cluster 7 for the second store's cluster 4039"
          (save! ctx entry 1 (-> (select-keys (pending-entry ctx sold) [:kind])
                                 (assoc :occurred-at "2026-11-10T09:00:00Z"
                                        :lines (mapv #(-> % (dissoc :warehouse-name) (assoc :warehouse-id "ozon-7" :quantity "3"))
                                                     (:lines (pending-entry ctx sold))))))
          (is (= [:fbo-warehouse-taken] (filterv #{:fbo-warehouse-taken} (map :code (:problems (review-of ctx sold)))))))))))


(deftest disposal-from-a-mapped-warehouse-keeps-its-mapping
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx intake!]} (setup! repo)
            removed               (str c ":removal:R7")]
        (testing "Given a disposal of one red mug from FBO warehouse 7, confirmed as Ozon 7"
          (seed! ctx ::sync/source-operation-observed (op "removal" "R7" :status "completed" :disposed true :from-warehouse ot/hub
                                                          :lines (@#'ot/lines "100" "1")))
          (intake!))
        (testing "its write-off line is prefilled with the mapped warehouse"
          (is (= {:stock-item-id "red" :warehouse-id "ozon-7"}
                 (select-keys (pending-line ctx removed) [:stock-item-id :warehouse-id :warehouse-name]))))
        (testing "and accepting it changes no warehouse mapping"
          (let [events (accept! ctx "acc-r7" removed)]
            (is (empty? (of-type events :tover.marketplace.warehouses.model/external-warehouse-mapped)))
            (is (empty? (of-type events :tover.marketplace.warehouses.model/warehouse-mapping-changed)))))))))


(deftest listing-name-equals-deleted-product
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx] :as setup} (setup! repo)]
        (seed! ctx :tover.catalogues.products.model/product-registered {:product-id "teapot" :name "Teapot" :status "active" :revision 1})
        (seed! ctx :tover.catalogues.products.model/product-deleted {:product-id "teapot" :status "deleted" :revision 2})
        (unknown-teapot! setup)
        (is (not-any? #(= :archived-reference (:code %)) (:problems (review-of ctx teapot)))
            "a deleted product cannot be restored, so its name does not ask for it")))))


(deftest item-images-read-listings-in-one-scan
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx]} (setup! repo)]
        (seed! ctx ::sync/external-product-observed (assoc (@#'ot/listing "100" "Mug red") :revision 2 :source-revision-id (str c ":100#2")
                                                           :image "https://cdn1.ozone.ru/red.jpg"))
        (testing "Review fix · the pictures come from one scan of the listings, not one load per mapped listing"
          (with-redefs [sync/load-rows (fn [& _] (throw (ex-info "one load per listing" {})))]
            (is (= {"red" "https://cdn1.ozone.ru/red.jpg"} (runtime/coeffect ::products/item-images ctx {})))))))))


(deftest an-opening-takes-the-sellers-cost
  (let [mapping (fn [id item & [state]] [id {:external-product-id id :stock-item-id item :state (or state "confirmed")}])
        costs   #(products/item-costs (into {} %1) %2 "RUB" ["red" "blue"])]
    (is (= {"red" "350"} (costs [(mapping "c:2" "red") (mapping "c:1" "red")] {"c:1" {:cost "350" :cost-currency "RUB"} "c:2" {:cost "400" :cost-currency "RUB"}}))
        "the least listing id")
    (is (= {} (costs [(mapping "c:1" "red")] {"c:1" {:cost "5" :cost-currency "EUR"}})) "another currency")
    (is (= {} (costs [(mapping "c:1" "red")] {"c:1" {:cost "0" :cost-currency "RUB"}})))
    (is (= {} (costs [(mapping "c:1" "red" "suspended")] {"c:1" {:cost "5" :cost-currency "RUB"}})))
    (is (= {} (costs [(mapping "c:1" "other")] {"c:1" {:cost "5" :cost-currency "RUB"}})) "an item nobody asked for"))
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx]} (setup! repo)]
        (seed! ctx ::currency/workspace-currency-changed {:currency-key currency/currency-key :currency "RUB" :previous-currency "EUR"
                                                          :changed-by   #uuid "00000000-0000-4000-8000-000000000001"
                                                          :changed-at   (java.time.Instant/parse "2026-11-01T00:00:00Z")})
        (seed! ctx ::sync/external-product-observed (assoc (@#'ot/listing "100" "Mug red") :revision 2 :source-revision-id (str c ":100#2")
                                                           :cost "350" :cost-currency "RUB"))
        (is (= {"red" "350"} (runtime/coeffect ::products/seller-costs ctx {:stock-item-ids ["red"]})))
        (is (= {} (runtime/coeffect ::products/seller-costs ctx {:stock-item-ids []})))))))


(deftest a-linked-stock-item-takes-its-listing-picture
  (is (= {"red" "https://cdn1.ozone.ru/red.jpg"}
         (products/item-images {"c:1" {:external-product-id "c:1" :stock-item-id "red"}
                                "c:2" {:external-product-id "c:2" :stock-item-id "blue"}
                                "c:3" {:external-product-id "c:3"}}
                               {"c:1" {:image "https://cdn1.ozone.ru/red.jpg"} "c:2" {:image ""} "c:3" {:image "x"}}))))


(deftest a-member-marks-a-seller-warehouse-virtual
  ;; Board 17 § Virtual warehouses (2026-12-22): rFBS warehouses for self-buyouts hold no unit.
  (support/with-store
    (fn [repo _]
      (let [{:keys [ctx]} (setup! repo)
            id            (str c ":rfbs:1020005039517820")
            mark!         (fn [n virtual]
                            (runtime/execute! ctx :tover.marketplace.warehouses.model/mark-warehouse-virtual
                                              {:command-id (str "virtual-" n) :input {:connection-id c :external-warehouse-id id :virtual virtual}}))
            listed        #(filterv (comp #{id} :external-warehouse-id)
                                    (runtime/read-model ctx :tover.marketplace.warehouses.model/seller-warehouses {:connection-id c}))]
        (seed! ctx ::sync/external-warehouse-observed (external-warehouse "rfbs" "1020005039517820" "Склад Бодайбо стандарт"))
        (is (= [{:external-warehouse-id id :warehouse-type "rfbs" :name "Склад Бодайбо стандарт" :virtual false}] (listed)))
        (mark! 1 true)
        (is (= "virtual" (get-in (runtime/coeffect :tover.marketplace.warehouses.model/mappings ctx {}) [id :state])))
        (is (:virtual (first (listed))))
        (mark! 2 false)
        (is (= "removed" (get-in (runtime/coeffect :tover.marketplace.warehouses.model/mappings ctx {}) [id :state])))
        (testing "an Ozon FBO warehouse is never virtual"
          (seed! ctx ::sync/external-warehouse-observed (external-warehouse "fbo" "8" "СПБ_ШУШАРЫ_РФЦ"))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only an Ozon seller warehouse"
                                (runtime/execute! ctx :tover.marketplace.warehouses.model/mark-warehouse-virtual
                                                  {:command-id "virtual-fbo" :input {:connection-id c :external-warehouse-id (str c ":fbo:8") :virtual true}}))))))))
