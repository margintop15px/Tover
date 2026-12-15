(ns tover.ops.cluster-migration
  "Production entry point of the Ozon cluster migration (`tover.marketplace.warehouses.clusters-migration`), run by
  `deployment/production/production.sh cluster-migration` while the app is stopped (the RDF store admits one
  process). It starts the stores without the web server or the delivery worker and acts as a workspace member:
  `plan` prints the dry run, `migrate` carries it out."
  (:require
    [bel.core :as bel]
    [bel.runtime :as runtime]
    [bel.system :as system]
    [clojure.pprint :as pprint]
    [integrant.core :as ig]
    [tover.app :as app]
    [tover.marketplace.warehouses.clusters-migration :as migration]))


;; Trusts its caller: production.sh has verified that the member is active. Postgres confirms a membership to the
;; app's own role only for a live web session, which an operator command does not have.
(defrecord VerifiedMember []
  runtime/Authority
  (-principal [_ _ {:keys [user-id scope]}]
    {:user-id user-id :memberships [{:workspace-id (:workspace-id scope) :role :member}]}))


(alter-meta! #'->VerifiedMember assoc :malli/schema [:=> [:cat] :map])
(alter-meta! #'map->VerifiedMember assoc :malli/schema [:=> [:cat :map] :map])


(defn parse-args
  "`action workspace-id member-id connection-id` as given on the command line; nil when they do not fit."
  {:malli/schema [:=> [:cat [:sequential :string]] [:maybe :map]]}
  [[action workspace member connection :as args]]
  (let [workspace-id (some-> workspace parse-uuid)
        member-id    (some-> member parse-uuid)]
    (when (and (= 4 (count args)) (#{"plan" "migrate"} action) workspace-id member-id (seq connection))
      {:action action :workspace-id workspace-id :member-id member-id :connection-id connection})))


(defn run
  "Carry out parsed arguments over `bel-system` as their member; return the plan or the migration's counts."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [bel-system {:keys [action workspace-id member-id connection-id]}]
  (let [context (runtime/prepare-context {:bel/system   (assoc-in bel-system [:authority :impl] (->VerifiedMember))
                                          :workspace-id workspace-id :user-id member-id})]
    (case action
      "plan" (migration/migration-plan (migration/load-facts context connection-id))
      "migrate" (migration/migrate! context connection-id))))


(defn -main
  {:malli/schema [:=> [:cat [:* :string]] :any]}
  [& args]
  (if-let [arguments (parse-args args)]
    (do
      (bel/init! {:scan-ns ['tover] :scan-exclude-ns ['tover.catalogues.rename]})
      (let [config  (app/config)
            _       (ig/load-namespaces config)
            started (ig/init config [:tover.app/bel-system])]
        (try
          (pprint/pprint (run (get started [:bel/system :tover.app/bel-system]) arguments))
          (finally (system/stop! started))))
      (System/exit 0))
    (do (println "Usage: plan|migrate WORKSPACE-ID MEMBER-ID CONNECTION-ID")
        (System/exit 2))))
