;; One-off operator script: empties one workspace's inventory and catalogue in the RDF store so that Ozon is loaded
;; again from the start. PostgreSQL is not touched. Run by clojure.main inside the stopped app's image (the store
;; admits one process), after a backup:
;;
;;   clojure.main -i reset_workspace.clj -m reset-workspace plan|reset WORKSPACE-ID [OPENING-START]
;;
;; Kept: the Ozon connections with their settings and sealed keys, the workspace currency, the stores, and the
;; acceptance marks of the delivery graph. Everything else of the workspace goes: products, stock items, warehouses,
;; suppliers, categories, entries, accepted records, loaded Ozon data, mappings and openings.
;;
;; Every kept connection gets a new id. Processor command ids derive from it, and both the delivery graph and the
;; journal in PostgreSQL remember the old ones: under the old id a repeated proposal counts as already made, and
;; the operations would be loaded but never proposed.
(ns reset-workspace
  (:require
    [bel-rdf.adapter :as adapter]
    [bel-rdf.core :as rdf]
    [bel.core :as bel]
    [bel.store :as store]
    [clojure.pprint :as pprint]
    [tover.catalogues.persistence :as catalogues]
    [tover.catalogues.stores.model :as stores]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.connector :as connector]
    [tover.marketplace.sync.model]
    [tover.shared.rdf :as tover-rdf]
    [tover.workspaces.currency.model :as currency])
  (:import
    [java.time Instant]
    [org.eclipse.rdf4j.model Resource Statement]
    [org.eclipse.rdf4j.model.vocabulary RDF]
    [org.eclipse.rdf4j.repository RepositoryConnection]))


(def ^:private connection-settings
  [:workspace-id :provider :provider-account-id :account-label :account-currency :key-expires-at :secret-ref
   :readable-domains :sync-state :credentials-state :connected-by :connected-at :reason :paused-by :paused-at
   :resumed-by :resumed-at :rejected-at :replaced-by :replaced-at])


(defn- contexts [& graphs]
  (into-array Resource graphs))


(defn- count-types
  "{type count} of the entities in `graph`."
  [^RepositoryConnection tx graph]
  (with-open [rows (.getStatements tx nil RDF/TYPE nil false (contexts graph))]
    (into (sorted-map) (frequencies (map #(java.net.URLDecoder/decode (str (.getObject ^Statement %)) "UTF-8") (iterator-seq rows))))))


(defn- fresh
  "The connection under a new id, as if its first run were still to come. The start of its records is honoured only
  beside a closed run (`start-marketplace-sync`), so it names one that recorded nothing."
  [connection opening-start]
  (assoc (select-keys connection connection-settings)
         :connection-id (str (random-uuid))
         :run-id (str "reset-" (random-uuid))
         :run-state "completed"
         :opening-start opening-start))


(defn- fail! [message data]
  (throw (ex-info message (assoc data :type :reset-refused))))


(defn run
  "`plan` counts what the workspace holds and changes nothing; `reset` empties it in one transaction and returns the
  same counts before and after. `opening-start` defaults to each connection's own."
  [repo action workspace-id opening-start]
  (let [repo   (:repo (adapter/store {:repo repo :graphs catalogues/graphs :validate? false}))
        scope  (store/store-scope {:workspace-id workspace-id})
        domain (:domain (catalogues/graphs scope))
        legacy (rdf/iri (str "urn:tover:workspace:" workspace-id ":catalogue-v1"))
        ours   (str (:delivery (catalogues/graphs scope)) ":")]
    ;; The app delivers these to the journal once it runs again; their connection would be gone by then.
    (when-let [waiting (seq (filter #(.startsWith ^String (:source %) ours) (adapter/pending repo catalogues/graphs)))]
      (fail! "Accepted commands still wait for the journal: start the app, let it deliver them, and try again."
             {:pending (count waiting)}))
    (adapter/transact
      repo :serializable
      (fn [^RepositoryConnection tx]
        (let [context     {:tx tx :graphs catalogues/graphs :scope scope}
              rows        #(adapter/load-all context (bel/get-model %))
              before      (count-types tx domain)
              connections (rows ::connections/connections)
              kept        (mapv #(fresh % (or opening-start (:opening-start %))) connections)
              shops       (mapv #(dissoc % :default-warehouse-id) (rows ::stores/stores))
              currencies  (rows ::currency/workspace-currencies)]
          (when (empty? connections) (fail! "The workspace has no Ozon connection." {}))
          (doseq [{:keys [secret-ref opening-start]} kept]
            (when-not (connector/sealed? tx workspace-id secret-ref) (fail! "A connection has no sealed key." {}))
            (when-not opening-start (fail! "Name the start of the records: a connection has none." {})))
          (when (some #(= "open" (:run-state %)) connections)
            (println "Note: a sync run is open; it ends with the data it was loading."))
          (cond-> {:action      action
                   :connections (mapv #(array-map :old-id (:connection-id %1) :new-id (when (= "reset" action) (:connection-id %2))
                                                  :sync-state (:sync-state %1) :credentials-state (:credentials-state %1)
                                                  :old-start (:opening-start %1) :new-start (:opening-start %2))
                                      connections kept)
                   :currency    (mapv :currency currencies)
                   :stores      (count shops)
                   :before      before}
            (= "reset" action)
            (assoc :after
                   (do (.clear tx (contexts domain legacy))
                       (doseq [[model rows] {::connections/connections kept ::stores/stores shops ::currency/workspace-currencies currencies}
                               row          rows]
                         (adapter/create-model! context (bel/get-model model) row))
                       (count-types tx domain)))))))))


(defn parse-args [[action workspace start :as args]]
  (let [workspace-id (some-> workspace parse-uuid)
        start        (when start (try (str (Instant/parse start)) (catch Exception _ ::invalid)))]
    (when (and (<= 2 (count args) 3) (#{"plan" "reset"} action) workspace-id (not= ::invalid start))
      [action workspace-id start])))


(defn -main [& args]
  (if-let [arguments (parse-args args)]
    (let [path (or (System/getenv "TOVER_INVENTORY_PATH") (throw (ex-info "TOVER_INVENTORY_PATH is not set" {})))]
      (when-not (.isDirectory (java.io.File. ^String path)) (throw (ex-info "No inventory store there" {:path path})))
      (bel/init! {:scan-ns ['tover] :scan-exclude-ns ['tover.catalogues.rename]})
      (let [repo (tover-rdf/native-store path)]
        (try (pprint/pprint (apply run repo arguments))
             (finally (tover-rdf/close! repo))))
      (System/exit 0))
    (do (println "Usage: plan|reset WORKSPACE-ID [OPENING-START, e.g. 2026-11-17T00:00:00Z]")
        (System/exit 2))))
