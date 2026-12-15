(ns tover.marketplace.moves.cluster-stock
  "Board 45 · Compare stock per Ozon cluster. The rule: Ozon's FBO stock of a connection, summed per run, listing and
  the Tover warehouse its cluster is linked to. An Ozon warehouse no cluster lists, or one whose cluster is not
  linked, sums under no warehouse (nil). The rule only reads; its rows feed the comparison in
  `tover.marketplace.moves.model`."
  (:require
    [bel-rdf.adapter :as rdf-adapter]
    [bel.core :as bel]
    [bel.runtime :as runtime]
    [tover.marketplace.sync.model :as sync]
    [tover.marketplace.warehouses.model :as warehouses]))


(def Row
  [:map [:run-id :string] [:external-product-id :string] [:warehouse-id [:maybe :string]] [:present :int]])


(defn- predicates
  "Field IRIs of the models the rule joins, by SPARQL variable: generated from the models, so a renamed field fails
  here rather than matching nothing."
  {:malli/schema [:=> [:cat] :map]}
  []
  (let [stock    (:fields (rdf-adapter/vocabulary (bel/get-model ::sync/source-stock)))
        external (:fields (rdf-adapter/vocabulary (bel/get-model ::sync/external-warehouses)))
        mapping  (:fields (rdf-adapter/vocabulary (bel/get-model ::warehouses/warehouse-mappings)))]
    {:pConnection (stock :connection-id)            :pSource  (stock :source)              :pType   (stock :fulfilment-type)
     :pRun        (stock :run-id)                   :pListing (stock :external-product-id)
     :pPlace      (stock :external-warehouse-id)    :pPresent (stock :present)
     :pExternal   (external :external-warehouse-id) :pCluster (external :cluster-id)
     :pMapped     (mapping :external-warehouse-id)  :pState   (mapping :state)             :pTarget (mapping :warehouse-id)}))


(defn query
  "The rule as a flint form over `run-ids`; the connection and predicates are bindings."
  {:malli/schema [:=> [:cat [:sequential :string]] :map]}
  [run-ids]
  {:select   '[?run ?listing ?warehouse [(sum ?present) ?total]]
   :where    [[:values {'?run (vec run-ids)}]
              '[?stock ?pRun ?run]
              '[?stock ?pConnection ?connection]
              '[?stock ?pSource "warehouse-stock"]
              '[?stock ?pType "fbo"]
              '[?stock ?pListing ?listing]
              '[?stock ?pPlace ?place]
              '[?stock ?pPresent ?present]
              '[:optional [[?ozon ?pExternal ?place]
                           [?ozon ?pCluster ?cluster]
                           [?mapping ?pMapped ?cluster]
                           [?mapping ?pState "confirmed"]
                           [?mapping ?pTarget ?warehouse]]]]
   :group-by '[?run ?listing ?warehouse]})


(defn rows
  "The rule's rows for the connection's runs `run-ids`: one per run, listing and cluster Tover warehouse."
  {:malli/schema [:=> [:cat :map :string [:sequential :string]] [:vector Row]]}
  [context connection-id run-ids]
  (if (empty? run-ids)
    []
    (mapv (fn [{:keys [run listing warehouse total]}]
            {:run-id run :external-product-id listing :warehouse-id warehouse :present (long total)})
          (runtime/coeffect :rdf/query context {:query    (query run-ids)
                                                :bindings (assoc (predicates) :connection connection-id)}))))
