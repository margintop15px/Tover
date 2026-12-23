(ns tover.ops.reset-workspace-test
  "The operator script `deployment/production/reset_workspace.clj`: a synced workspace emptied and loaded again
  under a journal that refuses a second acceptance of a command, as PostgreSQL does."
  (:require
    [bel-rdf.adapter :as adapter]
    [bel-rdf.core :as rdf]
    [bel.core :as bel]
    [bel.core-test :as bel-test]
    [bel.runtime :as runtime]
    [charred.api :as json]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [tover.catalogues.persistence :as catalogues]
    [tover.catalogues.records :as records]
    [tover.catalogues.stores.model :as stores]
    [tover.catalogues.warehouses.model :as warehouses]
    [tover.inventory.entries.model :as entries]
    [tover.marketplace.connections.model :as connections]
    [tover.marketplace.connector :as connector]
    [tover.marketplace.guard-test :as guard-test]
    [tover.marketplace.sync-test :as sync-test]
    [tover.marketplace.sync.model :as sync]
    [tover.support :as support]
    [tover.workspaces.currency.model :as currency]))


(load-file "deployment/production/reset_workspace.clj")


(def ^{:malli/schema [:=> [:cat :any :string :uuid [:maybe :string]] :map]} reset-run
  @(requiring-resolve 'reset-workspace/run))


(use-fixtures :each bel-test/isolated-registry
  (fn [f]
    (bel/build-registry! ['tover.catalogues.products.model 'tover.catalogues.stores.model 'tover.catalogues.warehouses.model
                          'tover.catalogues.suppliers.model 'tover.catalogues.categories.model
                          'tover.inventory.stock-items.model 'tover.inventory.entries.model 'tover.inventory.acceptance.model
                          'tover.marketplace.connections.model 'tover.marketplace.sync.model 'tover.marketplace.products.model
                          'tover.marketplace.products.guard 'tover.marketplace.warehouses.model 'tover.marketplace.provenance
                          'tover.marketplace.operations.model 'tover.marketplace.operations.corrections
                          'tover.marketplace.openings.model 'tover.marketplace.moves.model 'tover.workspaces.currency.model])
    (f))
  guard-test/unit-authority)


(def workspace sync-test/workspace)
(def neighbour #uuid "00000000-0000-0000-0000-00000000beef")
(def c sync-test/c)
(def start "2026-11-17T00:00:00Z")


(defn- statements
  "Every statement of the workspace's graph `kind`, as text."
  {:malli/schema [:=> [:cat :any :uuid :keyword] [:set :string]]}
  [repo workspace-id kind]
  (rdf/with-transaction [tx {:repo repo :level :snapshot}]
    (with-open [rows (.getStatements ^org.eclipse.rdf4j.repository.RepositoryConnection tx nil nil nil false
                                     (into-array org.eclipse.rdf4j.model.Resource
                                                 [(rdf/iri (str "urn:tover:workspace:" workspace-id ":" (name kind)))]))]
      (into #{} (map str) (iterator-seq rows)))))


(defn- deliver!
  "What the delivery worker does, into `journal` {command-id delivery}: a command accepted before with other events
  conflicts (`bel-postgres.journal/write-batch!`). Returns the conflicting commands."
  {:malli/schema [:=> [:cat :any :any] [:vector :any]]}
  [repo journal]
  (into [] (keep (fn [{:keys [delivery]}]
                   (let [id (:command-id delivery)]
                     (if (and (contains? @journal id) (not= delivery (get @journal id)))
                       (get-in delivery [:request :command])
                       (do (swap! journal assoc id delivery)
                           (adapter/acknowledge! repo catalogues/graphs delivery)
                           nil)))))
        (adapter/pending repo catalogues/graphs)))


(deftest a-reset-workspace-loads-ozon-again-from-its-start
  (support/with-store
    (fn [repo _]
      (let [marketplace {:verify (constantly nil) :repo repo :key sync-test/key-bytes :pacer (atom {}) :attempts (atom {}) :dirty (atom {}) :swept (atom nil)
                         :post   (fn [path body _] (update (sync-test/account path body) :body json/write-json-str))}
            system      (support/bel-system {:repo repo :marketplace marketplace})
            ctx         (sync-test/context system)
            in-scope    (assoc ctx :scope sync-test/scope)
            journal     (atom {})
            conflicts   (atom [])
            secret      (connector/store-secret! marketplace workspace "api-key")
            rows        #(records/all-records in-scope %1 %2)
            connection  #(first (rows ::connections/connections :connection-id))
            sync!       (fn []
                          (loop [n 150]
                            (runtime/run-processors! system)
                            (swap! conflicts into (deliver! repo journal))
                            (when (and (pos? n) (not (:last-completed-sync-at (connection)))) (recur (dec n))))
                          ;; What the finished load proposes.
                          (dotimes [_ 5] (reset! (:swept marketplace) nil) (runtime/run-processors! system) (swap! conflicts into (deliver! repo journal))))
            loaded      #(set (map (juxt :kind :source-id) (rows ::sync/source-operations :source-operation-id)))
            proposed    #(set (map (juxt :kind :occurred-at) (rows ::entries/entries :entry-id)))]
        (runtime/execute! ctx ::warehouses/register-warehouse {:command-id "w1" :input {:warehouse-id "main" :name "Main"}})
        (runtime/execute! ctx ::stores/register-store {:command-id "st1" :input {:store-id "s" :name "Shop" :default-warehouse-id "main"}})
        (runtime/execute! ctx ::currency/change-workspace-currency {:command-id "cur1" :input {:workspace-id workspace :currency "RUB"}})
        (runtime/execute! ctx ::connections/connect-marketplace-account
                          {:command-id "connect-1"
                           :input      {:connection-id        c          :provider         "ozon" :client-id        "123"                 :secret-ref secret
                                        :verification-outcome "verified" :account-currency "RUB"  :readable-domains sync-test/all-domains}})
        (runtime/execute! (assoc ctx :workspace-id neighbour :memberships [{:workspace-id neighbour :role :owner}])
                          ::warehouses/register-warehouse {:command-id "w2" :input {:warehouse-id "theirs" :name "Theirs"}})

        (testing "nothing is reset while accepted commands wait for the journal"
          (is (= :reset-refused (:type (support/error-data #(reset-run repo "reset" workspace nil))))))
        (sync!)
        (is (= [] @conflicts))
        (let [before     (connection)
              operations (loaded)
              proposals  (proposed)
              others     (statements repo neighbour :bel-domain)
              domain     (statements repo workspace :bel-domain)
              secrets    (statements repo workspace :marketplace-secrets)]
          (is (seq operations))
          (is (seq proposals))
          (is (seq others))
          (testing "the plan changes nothing"
            (reset-run repo "plan" workspace start)
            (is (= domain (statements repo workspace :bel-domain))))

          (reset-run repo "reset" workspace start)
          (testing "the connection keeps its settings and key under a new id"
            (is (= (select-keys before [:provider-account-id :account-label :secret-ref :readable-domains :sync-state :connected-at])
                   (select-keys (connection) [:provider-account-id :account-label :secret-ref :readable-domains :sync-state :connected-at])))
            (is (not= c (:connection-id (connection))))
            (is (= "api-key" (connector/api-key marketplace workspace (:secret-ref (connection)))))
            (is (= secrets (statements repo workspace :marketplace-secrets))))
          (testing "currency and store stay; catalogue and loaded data go"
            (is (= ["RUB"] (map :currency (rows ::currency/workspace-currencies :currency-key))))
            (is (= [["s" nil]] (map (juxt :store-id :default-warehouse-id) (rows ::stores/stores :store-id))))
            (is (= [] (rows ::warehouses/warehouses :warehouse-id)))
            (is (= #{} (loaded)))
            (is (not-any? #(str/includes? % c) (statements repo workspace :bel-domain)) "nothing names the old connection"))
          (testing "another workspace is untouched"
            (is (= others (statements repo neighbour :bel-domain))))

          (testing "one scheduled run loads everything again from the start, and the journal takes it all"
            (sync!)
            (is (= operations (loaded)))
            (let [again    (proposed)
                  opening? (comp #{"opening"} first)]
              (is (= #{} (set/difference (set (remove opening? proposals)) again)) "what was proposed before is proposed again")
              (is (= [["opening" start]] (map (fn [[kind at]] [kind (str at)]) (filter opening? again))) "with the stock at the new start"))
            (is (= start (:opening-start (connection))))
            (is (every? #{start} (vals (json/read-json (:starting-positions (first (rows ::sync/sync-runs :run-id)))))))
            (is (= 1 (count (rows ::sync/sync-runs :run-id))))
            (is (= [] @conflicts))
            (is (= [] (adapter/pending repo catalogues/graphs)))))))))
