import { spawn } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const [mode, portText] = process.argv.slice(2);
const port = Number(portText);
if (!['production', 'development'].includes(mode) || !Number.isInteger(port) || port < 1 || port > 65535) {
  throw new Error('Usage: node start-server.mjs production|development PORT');
}

const root = fileURLToPath(new URL('../../', import.meta.url));
const project = mkdtempSync(join(tmpdir(), `tover-browser-${mode}-`));
copyFileSync(join(root, 'deps.edn'), join(project, 'deps.edn'));
for (const path of ['src', 'resources']) {
  symlinkSync(join(root, path), join(project, path), 'dir');
}
{
  // Exclude user.clj so the smoke server does not start the interactive dev lifecycle.
  mkdirSync(join(project, 'dev'));
  symlinkSync(join(root, 'dev', 'tover'), join(project, 'dev', 'tover'), 'dir');
  // Only the in-memory invitation coeffects come from the test tree.
  mkdirSync(join(project, 'test', 'tover'), { recursive: true });
  symlinkSync(join(root, 'test', 'tover', 'invitations'), join(project, 'test', 'tover', 'invitations'), 'dir');
}

// Test-only offline identity fixtures (tover.fixtures) run against a new durable inventory store per process.
const origin = `http://127.0.0.1:${port}`;
const program = `
  (require '[tover.app :as app] '[bel.system :as system] '[tover.fixtures :as fixtures])
  ;; Bel catalogue and inventory records live in their own RDF store, as tover.app composes it.
  (require '[bel-rdf.adapter :as bel-rdf] '[tover.catalogues.persistence :as catalogues])
  (def catalogue-repo (app/repo {:path ${JSON.stringify(join(project, 'catalogue'))}}))
  (def services (let [services (assoc (fixtures/system) :origin ${JSON.stringify(origin)})]
                  (assoc services :bel/system (assoc-in (fixtures/bel-system services) [:stores :catalogue]
                                                        (bel-rdf/store {:repo catalogue-repo :graphs catalogues/graphs
                                                                        :guard catalogues/legacy-guard :validate? false})))))
  ${process.env.TOVER_BROWSER_MANAGEMENT_FIXTURES === 'true' ? `
  (let [at (java.time.Instant/parse "2026-01-01T00:00:00Z")
        id #(java.util.UUID/fromString %)
        workspace-id (id "00000000-0000-4000-8000-000000000103")
        ;; Users who sign in have names, so profile setup does not stop them; the others show only their email.
        users [["00000000-0000-4000-8000-000000000011" "zero@example.test" "Zero"]
               ["00000000-0000-4000-8000-000000000012" "manager@example.test" "Alexandra Workspace Manager With A Long Name"]
               ["00000000-0000-4000-8000-000000000013" "admin@example.test" "Ada Admin"]
               ["00000000-0000-4000-8000-000000000014" "suspended-member-with-an-intentionally-long-email-address@example.test" nil]
               ["00000000-0000-4000-8000-000000000015" "invited@example.test" nil]
               ["00000000-0000-4000-8000-000000000016" "native-en@example.test" "Native EN"]
               ["00000000-0000-4000-8000-000000000017" "native-ru@example.test" "Native RU"]]
        ;; One workspace per locale for the member actions (board 34–39): owner, admin, member and heir.
        actors (for [[n locale] [[1 "en"] [2 "ru"]]
                     [m person] [[1 "owner"] [2 "admin"] [3 "member"] [4 "heir"]]]
                 {:workspace-id (id (format "00000000-0000-4000-8000-00000000030%d" n))
                  :workspace    (str "Actions " locale)
                  :user         (format "00000000-0000-4000-8000-0000000003%d%d" n m)
                  :email        (str "actions-" person "-" locale "@example.test")
                  :name         (str "Actions " person " " locale)
                  :role         (case person "owner" "owner" "admin" "admin" "member")})
        users (into users (map (juxt :user :email :name)) actors)
        memberships [["00000000-0000-4000-8000-000000000012" "owner" "active"]
                     ["00000000-0000-4000-8000-000000000013" "admin" "active"]
                     ["00000000-0000-4000-8000-000000000014" "member" "suspended"]
                     ["00000000-0000-4000-8000-000000000015" "member" "invited"]]
        invitation (fn [invite-id email role status expires-at]
                     [(id invite-id) {:invitation_id (id invite-id) :workspace_id workspace-id :email email :role role
                                      :status "pending" :created_at at :expires_at expires-at
                                      :invited_by (id "00000000-0000-4000-8000-000000000012")}])]
    (swap! (:state services) update :db
           (fn [db]
             (-> db
                 (update :auth.users into (for [[user email] users]
                                            [(id user) {:id (id user) :email email :email_confirmed_at at :password fixtures/password}]))
                 (update :profiles into (for [[user _ name] users]
                                                 [(id user) (cond-> {:user_id (id user) :name_revision (if name 1 0) :language_revision 0}
                                                              name (assoc :display_name name))]))
                 (assoc-in [:workspaces workspace-id]
                           {:workspace_id workspace-id :name "Management workspace" :created_by (id "00000000-0000-4000-8000-000000000012") :created_at at})
                 (update :memberships (fnil into {})
                         (for [[user role status] memberships
                               :let [membership (java.util.UUID/nameUUIDFromBytes (.getBytes (str workspace-id user)))]]
                           [membership {:membership_id membership :workspace_id workspace-id :user_id (id user) :role role
                                        :status status :created_at at}]))
                 (update :workspaces into (for [{:keys [workspace-id workspace]} actors]
                                            [workspace-id {:workspace_id workspace-id :name workspace :created_at at
                                                           :created_by (id (:user (first actors)))}]))
                 (update :memberships into (for [{:keys [workspace-id user role]} actors
                                                 :let [membership (java.util.UUID/nameUUIDFromBytes (.getBytes (str workspace-id user)))]]
                                             [membership {:membership_id membership :workspace_id workspace-id :user_id (id user)
                                                          :role role :status "active" :revision 1 :created_at at}]))
                 (update :invitations (fnil into {})
                         [(invitation "00000000-0000-4000-8000-000000000201" "pending@example.test" "member" "pending"
                                      (.plusSeconds (java.time.Instant/now) 604800))
                          (invitation "00000000-0000-4000-8000-000000000202" "expired@example.test" "admin" "pending"
                                      (java.time.Instant/parse "2026-01-08T00:00:00Z"))])))))
  ` : ''}
  (def system (system/start! (cond-> (app/system-config ${port} ${JSON.stringify(join(project, 'inventory'))}
                                                        (select-keys services [:provider :session-store :limits :bel/system :origin :development?]))
                               ;; Commands publish to open pages, as resources/tover/config.edn wires them.
                               ${process.env.TOVER_BROWSER_MANAGEMENT_FIXTURES === 'true'}
                               (assoc-in [:tover.app/handler :bel/system :resources :realtime] (integrant.core/ref :tover.app/realtime)))))
  ${process.env.TOVER_BROWSER_MARKETPLACE_FIXTURES === 'true' ? `
  ;; Marketplace 7 · Unified preview: an Ozon connection of the development workspace whose synced operations wait on
  ;; the Operations page. Fixture data only: nothing here calls a marketplace.
  (require '[bel.core :as bel] '[bel.runtime :as runtime] '[bel.store :as store]
           '[tover.marketplace.connections.model :as connections] '[tover.marketplace.connector :as connector]
           '[tover.marketplace.products.model :as products] '[tover.marketplace.provenance :as provenance]
           '[tover.marketplace.sync.model :as sync] '[tover.marketplace.sync.observations :as observations])
  (def at "2026-11-20T10:00:00Z")
  (def ctx (assoc (runtime/prepare-context {:bel/system   (:bel/system services) :repo catalogue-repo
                                            :workspace-id fixtures/workspace-id :user-id fixtures/owner-id
                                            :memberships  [{:workspace-id fixtures/workspace-id :role :owner}]})
                  :bel/definitions (bel/operations)))
  (defn put [type data] (store/with-store ctx :catalogue :serializable #(runtime/apply-event! % {:type type :data data})))
  (defn hash-of [c] (apply str (repeat 64 c)))
  (defn fbo [source-id] (observations/warehouse-id "browser-ozon" "fbo" source-id))
  (defn cluster [source-id] (observations/warehouse-id "browser-ozon" "ozon-cluster" source-id))
  (defn listing [sku name]
    (let [id (str "browser-ozon:" sku)]
      {:external-product-id id :entity-id id :connection-id "browser-ozon" :source-id sku :revision 1
       :payload-hash (hash-of "a") :adapter-version "test" :observed-at at :last-observed-at at
       :source-revision-id (str id "#1") :name name :archived false
       :identifiers (observations/write-json [{:type "sku" :value sku :active true}])
       :facts (observations/write-json {:base {:name name}})}))
  (defn operation
    "A delivered operation of the connection at revision n; lines are [sku quantity] pairs."
    [kind source-id n fields & lines]
    (let [id (str "browser-ozon:" kind ":" source-id)]
      (merge {:source-operation-id id :entity-id id :connection-id "browser-ozon" :source-id source-id :revision n
              :payload-hash (hash-of (str n)) :adapter-version "test" :observed-at at :last-observed-at at
              :source-revision-id (str id "#" n) :facts (observations/write-json {:revision n}) :kind kind :status "delivered"
              :terminal true :complete true
              :lines (observations/write-json (vec (map-indexed (fn [i [sku quantity]]
                                                                  {:line-key (str (inc i)) :identifiers [{:type "sku" :value sku}]
                                                                   :quantity (str quantity)})
                                                                lines)))}
             fields)))
  (defn opening [item warehouse quantity]
    (let [record (str "browser-opening-" item "-" warehouse) rid (str record "#1") acceptance (str "browser-acc-" record)]
      (put :tover.inventory.acceptance.model/inventory-changes-accepted
           {:acceptance-id acceptance :actor fixtures/owner-id :recorded-at (java.time.Instant/parse at) :record-count 1})
      (put :tover.inventory.acceptance.model/inventory-record-accepted
           {:record-revision-id rid :record-id record :revision 1 :acceptance-id acceptance :kind "opening"
            :occurred-at (java.time.Instant/parse "2026-11-01T00:00:00Z") :sequence 0 :cancelled false})
      (put :tover.inventory.acceptance.model/inventory-record-line-accepted
           {:record-line-id (str rid "/0") :record-revision-id rid :position 0 :stock-item-id item :warehouse-id warehouse
            :quantity-change quantity :unit-cost "40.00"})))
  (put ::connections/marketplace-account-connected
       {:connection-id "browser-ozon" :workspace-id (str fixtures/workspace-id) :provider "ozon" :provider-account-id "777"
        :account-label "Browser shop" :secret-ref "browser-secret" :account-currency "RUB"
        :readable-domains (connections/encode-domains connector/domains) :sync-state "active" :credentials-state "valid"
        :connected-by (str fixtures/owner-id) :connected-at at})
  ;; Tover's catalogue: Kettle, Teapot and Sieve.
  (doseq [[n name] [[1 "Kettle"] [2 "Teapot"] [7 "Sieve"]]]
    (put :tover.catalogues.products.model/product-registered {:product-id (str "browser-product-" n) :name name :status "active" :revision 1})
    (put :tover.inventory.stock-items.model/stock-item-registered
         {:stock-item-id (str "browser-item-" n) :product-id (str "browser-product-" n) :unit "pcs" :condition "regular" :status "active"
          :revision 1}))
  ;; Ozon's FBO warehouses, each in a cluster of its own: FBO stock lives in clusters, so those are linked. Four are
  ;; linked to Tover's warehouses, and Pushkino's is not known to Tover.
  (doseq [[source-id warehouse name] [["201" "browser-khorugvino" "Khorugvino"] ["202" "browser-tver" "Tver"]
                                      ["205" "browser-hub-a" "Hub A"] ["206" "browser-hub-b" "Hub B"] ["208" nil "Pushkino"]]]
    (doseq [[id type] [[(fbo source-id) "fbo"] [(cluster source-id) "ozon-cluster"]]]
      (put ::sync/external-warehouse-observed
           {:external-warehouse-id id :entity-id id :connection-id "browser-ozon" :source-id source-id :revision 1
            :payload-hash (hash-of "b") :adapter-version "test" :observed-at at :last-observed-at at
            :source-revision-id (str id "#1") :name name :warehouse-type type :active true
            :facts (observations/write-json {:name name})}))
    (put ::sync/external-warehouse-clustered {:external-warehouse-id (fbo source-id) :cluster-id (cluster source-id)})
    (when warehouse
      (put :tover.catalogues.warehouses.model/warehouse-registered {:warehouse-id warehouse :name name :status "active" :revision 1})
      (put :tover.marketplace.warehouses.model/external-warehouse-mapped
           {:external-warehouse-id (cluster source-id) :mapping-revision-id (str (cluster source-id) "#1")
            :connection-id "browser-ozon" :warehouse-type "ozon-cluster" :mapping-revision 1
            :changed-by (str fixtures/owner-id) :changed-at at :change "mapped" :warehouse-id warehouse :state "confirmed"})))
  ;; Ozon's listings: Kettle and Sieve linked to Tover's items; Grater and Peeler unknown.
  (doseq [[sku name item] [["101" "Kettle (Ozon)" "browser-item-1"] ["107" "Sieve (Ozon)" "browser-item-7"]
                           ["109" "Grater (Ozon)" nil] ["110" "Peeler (Ozon)" nil]]]
    ;; The Kettle listing has a picture (a 1×1 GIF, so no request leaves the test).
    (put ::sync/external-product-observed (cond-> (listing sku name)
                                            (= "101" sku) (assoc :image "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")))
    (when item
      (put ::products/external-product-mapped
           {:external-product-id (str "browser-ozon:" sku) :connection-id "browser-ozon" :stock-item-id item :listing-revision 1
            :item-revision 1 :identity-basis (observations/write-json {:attributes {} :pack nil :unit "pcs" :variant-label nil})
            :changed-by (str fixtures/owner-id) :changed-at at :mapping-revision-id (str "browser-ozon:" sku "#1")
            :mapping-revision 1 :change "mapped" :state "confirmed"})))
  ;; Stock from the 1st: 1 kettle in Khorugvino, 10 sieves in each hub.
  (opening "browser-item-1" "browser-khorugvino" 1)
  (opening "browser-item-7" "browser-hub-a" 10)
  (opening "browser-item-7" "browser-hub-b" 10)
  ;; The synced operations. S1: an FBO posting of 3 kettles from Khorugvino, a known listing with 1 in stock. U1: an
  ;; FBO posting of a grater and 2 peelers from Pushkino, unknown listings at an unknown warehouse. M1: a supply moving
  ;; a kettle from Khorugvino to Tver.
  (put ::sync/source-operation-observed
       (operation "fbo-posting" "S1" 1 {:occurred-at "2026-11-10T09:00:00Z" :from-warehouse (fbo "201")} ["101" 3]))
  (put ::sync/source-operation-observed
       (operation "fbo-posting" "U1" 1 {:occurred-at "2026-11-11T09:00:00Z" :from-warehouse (fbo "208")} ["109" 1] ["110" 2]))
  (put ::sync/source-operation-observed
       (operation "supply" "M1" 1 {:status "completed" :occurred-at "2026-11-12T09:00:00Z" :from-warehouse (fbo "201")
                                   :to-warehouse (fbo "202")}
                  ["101" 1]))
  ;; M2: a supply of a kettle to Tver whose source warehouse Ozon does not state.
  (put ::sync/source-operation-observed
       (operation "supply" "M2" 1 {:status "completed" :occurred-at "2026-11-12T10:00:00Z" :to-warehouse (fbo "202")
                                   :complete false :missing (observations/write-json ["warehouse"])}
                  ["101" 1]))
  ;; A calculated opening of the teapot in two clusters, as Opening Stock Intake leaves it: M2 makes it uncertain, and it
  ;; counted the later posting U2.
  (require '[tover.inventory.entries.model :as entries] '[tover.marketplace.openings.model :as openings])
  (let [entry-id (provenance/opening-entry-id "browser-ozon" "browser-item-2")
        lines    (for [[source-id warehouse current sold returned] [["201" "browser-khorugvino" 10 7 2] ["202" "browser-tver" 4 0 0]]]
                   {:place (cluster source-id) :clustered? true :current current :sold sold :removed 0 :returned returned :supplied 0
                    :line-id (provenance/opening-line-id "browser-ozon" "browser-item-2" (cluster source-id)) :warehouse warehouse})]
    (put ::openings/ozon-opening-stock-proposed
         {:connection-id "browser-ozon" :start "2026-10-21T10:00:00Z" :snapshot-run "browser-m1" :snapshot-at at :state "proposed"
          :missing-access "[]" :counted (observations/write-json ["browser-ozon:fbo-posting:U2"]) :proposed-at at})
    (put ::openings/ozon-opening-item-calculated
         {:opening-item-id "browser-ozon|browser-item-2" :opening-item-revision-id "browser-ozon|browser-item-2#1" :connection-id "browser-ozon"
          :revision 1 :calculated-at at
          :calculation (observations/write-json {:item "browser-item-2" :stock-item-id "browser-item-2" :line {:stock-item-id "browser-item-2"}
                                                 :lines (map #(dissoc % :warehouse) lines)
                                                 :reasons [{:item "browser-item-2" :reason "missing warehouse" :source "browser-ozon:supply:M2"}]})})
    (put ::entries/shared-inventory-entry-saved
         {:entry-id entry-id :kind "opening" :status "pending" :revision 1 :saved-by (sync/connector-actor "browser-ozon")
          :occurred-at (java.time.Instant/parse "2026-10-21T10:00:00Z")})
    (doseq [{:keys [type data]} (entries/line-events entry-id [] (vec (for [{:keys [line-id warehouse current sold returned]} lines]
                                                                         {:line-id line-id :stock-item-id "browser-item-2" :warehouse-id warehouse
                                                                          :quantity (- (+ current sold) returned)})))]
      (put type data)))
  ;; Two finished stock-by-warehouse snapshots of the sieve: 10 and 10 on the 19th, then 5 and 15 on the 20th. The
  ;; detected move: 5 from Hub A to Hub B, which Move Detection proposes as a pending Transfer.
  (doseq [[run-id observed hub-a hub-b] [["browser-m0" "2026-11-19T10:00:00Z" 10 10] ["browser-m1" at 5 15]]]
    (put ::sync/marketplace-sync-started
         {:run-id run-id :connection-id "browser-ozon" :trigger "member" :triggered-by (str fixtures/owner-id)
          :domains "stock-by-warehouse" :starting-positions "{}" :started-at observed :run-state "open" :opening-start "2026-10-21T10:00:00Z"})
    (put ::sync/source-batch-recorded
         {:position-id "browser-ozon/stock-by-warehouse" :connection-id "browser-ozon" :domain "stock-by-warehouse"
          :run-id run-id :cursor "" :batch-key "" :refetch-ids "[]" :finished true :found-listings 1
          :found-warehouses 0 :found-operations 0 :recorded-at observed})
    (put ::sync/source-domain-traversed
         {:run-id run-id :connection-id "browser-ozon" :domain "stock-by-warehouse" :covered-until observed :traversed-at observed
          :position-id "browser-ozon/stock-by-warehouse" :finished-domains "stock-by-warehouse" :first-covered-at observed
          :pass-id (str run-id "/stock-by-warehouse") :asked (observations/write-json ["107"])})
    (doseq [[source-id present] [["205" hub-a] ["206" hub-b]] :let [hub (fbo source-id)]]
      (put ::sync/source-stock-observed
           {:stock-id (str "browser-ozon:107|warehouse-stock|" hub "|" run-id) :connection-id "browser-ozon"
            :run-id run-id :external-product-id "browser-ozon:107" :external-warehouse-id hub :source "warehouse-stock"
            :fulfilment-type "fbo" :present present :parts "[]" :observed-at observed})))
  ;; A later sync, simulated from this store. Once a member has linked the Peeler listing (by accepting U1), Ozon
  ;; reports U2, another posting of a peeler from Pushkino. Once M1 is trashed, Ozon reports M1's revision 2 and a new
  ;; posting S2 of a kettle, so a test can see that the sync ran. Intake must never bring M1 back.
  (defn resync! []
    (let [known (fn [model id] (get (sync/load-rows ctx model [id]) id))]
      (when (and (= "confirmed" (:state (known ::products/product-mappings "browser-ozon:110")))
                 (nil? (known ::sync/source-operations "browser-ozon:fbo-posting:U2")))
        (put ::sync/source-operation-observed
             (operation "fbo-posting" "U2" 1 {:occurred-at "2026-11-13T09:00:00Z" :from-warehouse (fbo "208")} ["110" 1])))
      (when (and (known ::provenance/asides "browser-ozon:supply:M1")
                 (= 1 (:revision (known ::sync/source-operations "browser-ozon:supply:M1"))))
        (put ::sync/source-operation-observed
             (operation "supply" "M1" 2 {:status "completed" :occurred-at "2026-11-12T09:00:00Z" :from-warehouse (fbo "201")
                                         :to-warehouse (fbo "202")}
                        ["101" 1]))
        (put ::sync/source-operation-observed
             (operation "fbo-posting" "S2" 1 {:occurred-at "2026-11-14T09:00:00Z" :from-warehouse (fbo "201")} ["101" 1])))))
  ;; This server runs no processors (no journal worker); propose the connection's operations each second as
  ;; Marketplace Operation Intake would. Local only: it reads this store and calls no marketplace.
  (require '[tover.marketplace.operations.model :as imported] '[tover.marketplace.moves.model :as moves])
  (future
    (let [bel-system (:bel/system services) requests @#'imported/connection-requests detect @#'moves/connection-requests]
      (loop []
        (Thread/sleep 1000)
        (try (resync!) (catch Exception _ nil))
        ;; Move Detection likewise: a detected move becomes pending Transfers, never accepted here.
        (try
          (doseq [request (map moves/move-detection (detect bel-system fixtures/workspace-id "browser-ozon" (java.time.Instant/now)))]
            (try (runtime/execute! (merge (:scope request) {:bel/system bel-system :bel/service ::moves/move-detection :user-id (:actor request)})
                                   (:id request)
                                   {:command-id (runtime/processor-command-id ::moves/move-detection request) :input (:input request)})
                 (catch Exception _ nil)))
          (catch Exception _ nil))
        (try
          (doseq [request (map imported/marketplace-operation-intake
                               (requests bel-system fixtures/workspace-id "browser-ozon" (java.time.Instant/now)))]
            (try (runtime/execute! (merge (:scope request) {:bel/system bel-system :bel/service ::imported/marketplace-operation-intake
                                                            :user-id (:actor request)})
                                   (:id request)
                                   {:command-id (runtime/processor-command-id ::imported/marketplace-operation-intake request)
                                    :input (:input request)})
                 (catch Exception _ nil)))
          (catch Exception _ nil))
        (recur))))
  ` : ''}
  ;; The team and invitation reads are SQL coeffects; serve them from the same in-memory fixture state.
  (require '[bel.runtime :as runtime] '[tover.invitations.fixtures :as invitations])
  (doseq [[id coeffect] invitations/coeffects]
    (.addMethod ^clojure.lang.MultiFn runtime/coeffect id (fn [_ context input] (coeffect context input))))
  (alter-var-root #'tover.inventory.actors/labels (constantly (fixtures/actor-labels (:state services))))
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(system/stop! system)))
  @(promise)
`;
const args = ['-Sdeps', '{:paths ["src" "resources" "dev" "test"]}'];
const child = spawn('clojure', [...args, '-M', '-e', program], { cwd: project, stdio: 'inherit' });

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => child.kill(signal));
}
child.once('error', error => {
  console.error(error);
  rmSync(project, { recursive: true, force: true });
  process.exit(1);
});
child.once('exit', (code, signal) => {
  rmSync(project, { recursive: true, force: true });
  process.exit(code ?? (signal ? 1 : 0));
});
