(ns tover.invitations.team.web
  "The Team screen: members, the latest offer per recipient with separate offer and delivery states, Invite
  Teammate, and Resend/Cancel on eligible offers. Manager actions share `execute!` and answer with this page."
  (:require
    [bel.core :as bel :refer [defpage]]
    [bel.runtime :as runtime]
    [bel.validation :as validation]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mu]
    [tover.identity.access :as access]
    [tover.invitations.issue.model :as issue]
    [tover.invitations.status.model :as status]
    [tover.invitations.team.model :as model]
    [tover.shared.i18n :as i18n]
    [tover.shared.schema :as schema]
    [tover.shared.ui.forms :refer [form]])
  (:import
    [clojure.lang ExceptionInfo]
    [java.time Instant ZoneOffset]
    [java.time.format DateTimeFormatter]))


;; Shared presentation


(def ^:private time-format
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm 'UTC'") ZoneOffset/UTC))


(defn moment
  "An instant as a <time> element."
  {:malli/schema [:=> [:cat [:fn #(instance? Instant %)]] schema/Hiccup]}
  [instant]
  [:time {:datetime (str instant)} (.format ^DateTimeFormatter time-format instant)])


(def ^:private role-labels
  {"owner" "Owner" "admin" "Admin" "member" "Member"})


(defn role-label
  {:malli/schema [:=> [:cat [:maybe :string]] :string]}
  [role]
  (i18n/t (get role-labels role "Member")))


(def ^:private offer-labels
  {"pending"     "Pending"                "accepted" "Accepted" "revoked" "Cancelled" "expired" "Expired"
   "invalidated" "Invalidated by removal"})


(defn offer-label
  {:malli/schema [:=> [:cat :string] :string]}
  [state]
  (i18n/t (get offer-labels state state)))


(def ^:private delivery-labels
  {"queued"              "Queued"                "submitted" "Submitted" "failed" "Failed" "unconfirmed" "Unconfirmed"
   "stopped"             "Stopped"
   "stopped-unconfirmed" "Stopped — Unconfirmed"})


(defn delivery-details
  "Delivery state, kept apart from the offer: retries, reconciliation and, while the offer is pending, the
  shared resend time."
  {:malli/schema [:=> [:cat [:maybe status/Delivery] [:fn #(instance? Instant %)] :boolean] schema/Hiccup]}
  [delivery now pending?]
  (if-not delivery
    [:span.management-secondary (i18n/t "No delivery requested")]
    (let [{:keys [problem attempts-remaining next-attempt-at reconcile-by next-resend-at]} delivery]
      [:span.management-delivery
       (i18n/t "Delivery: {status}" {:status (i18n/t (get delivery-labels (:status delivery)))})
       (when (= "permanent" problem)
         [:span.management-secondary (i18n/t "The address was rejected. Check it, then cancel and invite again.")])
       (when (and (= "failed" (:status delivery)) (not= "permanent" problem))
         [:span.management-secondary (i18n/t "Attempts left: {count}" {:count attempts-remaining})])
       (when next-attempt-at
         [:span.management-secondary (i18n/t "Next attempt") " " (moment next-attempt-at)])
       (when reconcile-by
         [:span.management-secondary (i18n/t "Waiting for the email service until") " " (moment reconcile-by)])
       (when (= "stopped-unconfirmed" (:status delivery))
         [:span.management-secondary (i18n/t "An earlier copy may still arrive. Resending can deliver another copy of the same invitation.")])
       (when (and pending? (.isBefore ^Instant now next-resend-at))
         [:span.management-secondary (i18n/t "Resend available at") " " (moment next-resend-at)])])))


;; Commands from the Team screen


(def problems
  "Business rejections of the Team commands, shown on the Team page with these statuses (route `:tover/problems`)."
  (let [changed [409 "This invitation changed. Reload the page."]]
    {:already-member     409 :member-suspended       409     :invitation-exists      409     :removal-review-required 409
     :invitation-changed 409 :invitation-invalidated 409     :invitation-not-pending 409     :permanent-failure       409
     :resend-cooldown    429 :conflict               changed :identity-conflict      changed
     ;; Membership rows (board chapters 34–39).
     :not-permitted      403 :own-membership         409     :changed-since-review   409     :not-active              409
     :not-suspended      409 :already-removed        409     :last-owner             409     :already-owner           409
     :reason-too-long    422}))


(declare after)


(defn command
  "A manager command for the selected workspace as a descriptor; success returns to the Team screen focused on
  offer `invitation-id`. The form's workspace must still be the selected one. Rejections go to the route's
  error page through `problems`."
  {:malli/schema [:=> [:cat :map :qualified-keyword :map] :map]}
  [{:keys [request]} id {:keys [command-id workspace-id invitation-id] :as input}]
  (when-not (= workspace-id (get-in request [:tover/identity :workspace-id]))
    (access/failure 409 :workspace-changed "Workspace changed. Reload this page before continuing."))
  {:type  :command :id id :command-id command-id
   :input (dissoc input :command-id :workspace-id)
   :then  (after invitation-id)})


(def Command
  "Fields every manager form posts: a retry-stable command id and the workspace it was rendered for."
  [:map [:command-id [:string {:min 1 :max 100}]] [:workspace-id :uuid]])


(defn command-fields
  {:malli/schema [:=> [:cat :map] [:vector :any]]}
  [request]
  [[:input {:type "hidden" :name "command-id" :value (str (random-uuid))}]
   [:input {:type "hidden" :name "workspace-id" :value (str (get-in request [:tover/identity :workspace-id]))}]])


(defn invite-fields
  "Command fields plus the proposed offer id, stable across retries of this form."
  {:malli/schema [:=> [:cat :map] [:vector :any]]}
  [request]
  (conj (command-fields request) [:input {:type "hidden" :name "invitation-id" :value (str (random-uuid))}]))


(defn after
  "Back to the Team screen focused on the recipient of offer `invitation-id`. The URL carries only the offer id:
  a recipient's email never goes into URLs, logs or browser history."
  {:malli/schema [:=> [:cat [:maybe :uuid]] :map]}
  [invitation-id]
  (cond-> {:type :page :id ::team}
    invitation-id (assoc :input {:invitation (str invitation-id)})))


;; Page


(defn- role-select
  {:malli/schema [:=> [:cat [:maybe :string]] schema/Hiccup]}
  [selected]
  [:label (i18n/t "Role")
   [:select {:name "role"}
    [:option {:value "member" :selected (not= "admin" selected)} (i18n/t "Member")]
    [:option {:value "admin" :selected (= "admin" selected)} (i18n/t "Admin")]]])


(defn- offer-actions
  {:malli/schema [:=> [:cat :map model/Offer] schema/Hiccup]}
  [request {:keys [invitation-id can-resend? can-cancel?]}]
  [:td.management-actions
   (when can-resend?
     (apply form request :tover.invitations.resend.web/resend (i18n/t "Resend")
            [:input {:type "hidden" :name "invitation-id" :value (str invitation-id)}]
            (command-fields request)))
   (when can-cancel?
     [:div.management-action-danger
      (apply form request :tover.invitations.cancel.web/cancel (i18n/t "Cancel")
             [:input {:type "hidden" :name "invitation-id" :value (str invitation-id)}]
             (command-fields request))])])


(defn- row-fields
  "Command fields of one member row: the reviewed membership and its revision."
  {:malli/schema [:=> [:cat :map model/Member] [:vector :any]]}
  [request {:keys [membership-id revision]}]
  (into (command-fields request)
        [[:input {:type "hidden" :name "membership-id" :value (str membership-id)}]
         [:input {:type "hidden" :name "expected-revision" :value (str revision)}]]))


(defn- refused
  "What was entered in this row's `action` form when its command was just refused, else nil."
  {:malli/schema [:=> [:cat :map :qualified-keyword :string] [:maybe :map]]}
  [{:keys [params]} action membership-id]
  (when (and (= membership-id (:membership-id params)) (= (str (symbol action)) (:row-action params)))
    params))


(defn- reason-fields
  "The optional reason and the form's name, so a refusal can show the entered values in the same form."
  {:malli/schema [:=> [:cat :qualified-keyword [:maybe :map]] [:vector :any]]}
  [action entered]
  [[:input {:type "hidden" :name "row-action" :value (str (symbol action))}]
   [:label (i18n/t "Reason (optional)") [:input {:name "reason" :value (:reason entered)}]]])


(defn- confirm
  "A row action behind a disclosure: what happens, an optional reason and the confirming button."
  {:malli/schema [:=> [:cat :map model/Member :qualified-keyword :string :string [:* :any]] schema/Hiccup]}
  [request member action label explanation & fields]
  (let [entered (refused request action (str (:membership-id member)))]
    [:details.management-disclosure {:open (some? entered)}
     [:summary label]
     [:div.management-form
      [:p.management-secondary explanation]
      (apply form request action label (concat fields (reason-fields action entered)))]]))


(defn- member-actions
  "What the reader may do on this row (board chapters 34–36, 38, 39)."
  {:malli/schema [:=> [:cat :map model/Member :int] [:maybe schema/Hiccup]]}
  [request {:keys [actions own?] :as member} my-revision]
  (let [{:keys [roles suspend? reinstate? remove? grant? transfer?]} actions
        fields (row-fields request member)
        entered (refused request :tover.memberships.web/change-role (str (:membership-id member)))]
    (when (or (seq roles) suspend? reinstate? remove? grant? transfer?)
      [:div.management-member-actions
       (when (seq roles)
         (apply form request :tover.memberships.web/change-role (i18n/t "Save role")
                (concat fields
                        [[:label (i18n/t "Role")
                          [:select {:name "role"}
                           (for [role roles]
                             [:option {:value role :selected (= role (or (:role entered) (:role member)))} (role-label role)])]]
                         (when own?
                           [:input {:type "hidden" :name "own" :value "true"}])
                         (when own?
                           [:p.management-own-role (i18n/t "Changing your own role to Member removes your access to this page.")])]
                        (reason-fields :tover.memberships.web/change-role entered))))
       (when suspend?
         (apply confirm request member :tover.memberships.web/suspend (i18n/t "Suspend access")
                (i18n/t "They lose this workspace at once and keep their role. Their work stays.") fields))
       (when reinstate?
         (apply confirm request member :tover.memberships.web/reinstate (i18n/t "Reinstate")
                (i18n/t "Restores this membership with the same role.") fields))
       (when remove?
         [:div.management-action-danger
          (apply confirm request member :tover.memberships.web/remove-member (i18n/t "Remove from workspace")
                 (i18n/t "Returning needs a new invitation. Their accepted work stays.") fields)])
       (when grant?
         (apply confirm request member :tover.memberships.web/grant-ownership (i18n/t "Make owner")
                (i18n/t "They get full Owner authority. You stay an Owner.") fields))
       (when transfer?
         (apply confirm request member :tover.memberships.web/transfer-ownership (i18n/t "Transfer ownership")
                (i18n/t "They become Owner and you become Admin. To keep your role, use Make owner.")
                (conj fields [:input {:type "hidden" :name "my-expected-revision" :value (str my-revision)}])))])))


(def ^:private status-labels
  {"active" "Active" "suspended" "Suspended" "removed" "Removed"})


(defn- status-label
  {:malli/schema [:=> [:cat model/Member] :string]}
  [{:keys [status removal-kind]}]
  (i18n/t (if (and (= "removed" status) (= "left" removal-kind)) "Left" (status-labels status))))


(def ^:private outcomes
  {"role-changed"          "Role changed."
   "suspended"             "Access suspended."
   "reinstated"            "Access reinstated."
   "removed"               "Removed from the workspace."
   "ownership-granted"     "Ownership granted."
   "ownership-transferred" "Ownership transferred. You are now an Admin."})


(defn- members-section
  {:malli/schema [:=> [:cat :map [:vector model/Member] :int] schema/Hiccup]}
  [request members my-revision]
  [:section.management-section {:aria-labelledby "team-members-title"}
   [:div.management-section-heading
    [:h2#team-members-title (i18n/t "Members")]
    [:span.management-count (count members)]]
   (if (seq members)
     [:div.management-table-wrap
      [:table.management-table {:aria-labelledby "team-members-title"}
       [:thead [:tr
                [:th {:scope "col"} (i18n/t "Member")]
                [:th.management-role {:scope "col"} (i18n/t "Role")]
                [:th.management-status {:scope "col"} (i18n/t "Status")]
                [:th {:scope "col"} (i18n/t "Actions")]]]
       (into [:tbody]
             (for [member members
                   :let   [role (role-label (:role member))
                           state (status-label member)
                           named? (not (str/blank? (:name member)))]]
               [:tr {:data-membership-id (str (:membership-id member))}
                [:td.management-primary
                 [:span.management-name (if named? (:name member) (:email member))]
                 (when named? [:span.management-secondary (:email member)])
                 [:span.management-mobile-meta role " · " state]]
                [:td.management-role role]
                [:td.management-status state
                 (when (:suspended-at member)
                   [:span.management-secondary (i18n/t "Since") " " (moment (:suspended-at member))])
                 (when (:suspension-reason member)
                   [:span.management-secondary (:suspension-reason member)])]
                [:td.management-actions
                 (member-actions request member my-revision)
                 ;; A removed member rejoins only through a fresh offer reviewed after the latest removal.
                 (when (= "removed" (:status member))
                   [:details.management-disclosure
                    [:summary (i18n/t "Invite again")]
                    [:div.management-form
                     (apply form request :tover.invitations.issue.web/invite (i18n/t "Send invitation")
                            [:input {:type "hidden" :name "email" :value (:email member)}]
                            [:input {:type "hidden" :name "reviewed-removal" :value (str (:removed-at member))}]
                            [:p.management-secondary (i18n/t "Removed on") " " (moment (:removed-at member))]
                            (role-select nil)
                            (invite-fields request))]])]]))]]
     [:p.management-empty (i18n/t "No members yet.")])])


(defn- invitations-section
  {:malli/schema [:=> [:cat :map [:vector model/Offer] validation/Instant] schema/Hiccup]}
  [request invitations now]
  [:section.management-section {:aria-labelledby "team-invitations-title"}
   [:div.management-section-heading
    [:h2#team-invitations-title (i18n/t "Invitations")]
    [:span.management-count (count invitations)]]
   (if (seq invitations)
     [:div.management-table-wrap
      [:table.management-table {:aria-labelledby "team-invitations-title"}
       [:thead [:tr
                [:th {:scope "col"} (i18n/t "Email")]
                [:th.management-role {:scope "col"} (i18n/t "Role")]
                [:th.management-status {:scope "col"} (i18n/t "Status")]
                [:th {:scope "col"} (i18n/t "Delivery")]
                [:th {:scope "col"} (i18n/t "Actions")]]]
       (into [:tbody]
             (for [invitation invitations
                   :let       [role (role-label (:role invitation))
                               state (offer-label (:state invitation))]]
               [:tr {:data-invitation-id (str (:invitation-id invitation))}
                [:td.management-primary
                 [:span.management-name (:email invitation)]
                 [:span.management-secondary (i18n/t "Expires") " " (moment (:expires-at invitation))]
                 [:span.management-mobile-meta role " · " state]]
                [:td.management-role role]
                [:td.management-status state]
                [:td (delivery-details (:delivery invitation) now (= "pending" (:state invitation)))]
                (offer-actions request invitation)]))]]
     [:p.management-empty (i18n/t "No invitations yet.")])])


(defn- recipient-status
  "The known result for one recipient, shown even when the full team cannot load."
  {:malli/schema [:=> [:cat [:maybe :map] validation/Instant] [:maybe schema/Hiccup]]}
  [offer now]
  (when offer
    [:section.management-section {:role "status" :aria-live "polite"}
     [:p.management-name (:email offer) " · " (role-label (:role offer)) " · "
      (i18n/t "Invitation: {status}" {:status (offer-label (status/effective-status offer now))})]
     [:p.management-secondary (i18n/t "Expires") " " (moment (:expires-at offer))]
     (delivery-details (:delivery offer) now (= "pending" (status/effective-status offer now)))]))


(defn- attempt
  "Run a read; a failure becomes {:failed? true} so the page offers Retry instead of an empty team."
  {:malli/schema [:=> [:cat [:fn fn?]] :any]}
  [f]
  (try (f)
       (catch ExceptionInfo error
         (if (:status (ex-data error)) (throw error) (do (mu/log ::read-failed :error-type (:type (ex-data error))) {:failed? true})))
       (catch Exception error
         (mu/log ::read-failed :error-type (.getName (class error)))
         {:failed? true})))


(defn query-team
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [request] :as context} {:keys [invitation]}]
  (let [invitation-id (when (string? invitation) (parse-uuid invitation))]
    {:request   request
     :now       (Instant/now)
     :team      (attempt #(runtime/read-model context ::model/workspace-team {}))
     ;; The recipient's current offer; an unknown or foreign id shows nothing.
     :recipient (when invitation-id
                  (attempt #(when-let [email (:email (runtime/read-model context ::issue/invitations {:invitation-id invitation-id}))]
                              (runtime/read-model context ::status/invitation-status {:email (issue/normalize email)}))))}))


(defn- retry
  {:malli/schema [:=> [:cat :map] schema/Hiccup]}
  [request]
  [:p.management-empty {:role "alert"}
   (i18n/t "The team could not be loaded.") " "
   [:a {:href (str (:uri request) (when-let [query (:query-string request)] (str "?" query)))} (i18n/t "Retry")]])


(defpage team
  {:route      "/team"
   :title      "Team · Tover"
   :parent     :tover.shared.web.core/shell
   :route-data {:tover/access :manager}
   :query      query-team}
  [{:keys [request team recipient now]}]
  (let [params    (:params request)
        workspace (some #(when (= (:workspace-id %) (get-in request [:tover/identity :workspace-id])) %)
                        (get-in request [:tover/identity :memberships]))]
    {:type :elements
     :html [:section.management-page {:aria-labelledby "team-title"}
            [:header.management-header
             [:h1#team-title {:tabindex -1} (i18n/t "Team")]
             ;; The short id tells apart workspaces with the same name.
             [:p.management-subtitle (:name workspace) " · " (subs (str (:workspace-id workspace)) 0 8)]]
            [:div.management-content
             ;; A refused row action also keeps its role, but belongs to its own row.
             [:details.management-disclosure
              {:open (and (not (contains? params :membership-id)) (or (contains? params :email) (contains? params :role)))}
              [:summary (i18n/t "Invite member")]
              [:div.management-form
               (apply form request :tover.invitations.issue.web/invite (i18n/t "Send invitation")
                      [:label (i18n/t "Email")
                       [:input {:name "email" :type "email" :required true :value (get params :email "")}]]
                      (role-select (when-not (contains? params :membership-id) (get params :role)))
                      (invite-fields request))
               [:p.management-secondary (i18n/t "The invitation is valid for 7 days.")]]]
             (if (:failed? team)
               ;; The just-issued offer's known result, which the team list would otherwise show in its row.
               (list (when-not (:failed? recipient) (recipient-status recipient now))
                     (retry request))
               (list (when-let [done (get outcomes (:done params))]
                       [:p.management-status {:role "status" :aria-live "polite"} (i18n/t done)])
                     (members-section request (:members team) (:my-revision team 0))
                     ;; An accepted offer's person is listed under members.
                     (invitations-section request (filterv #(not= "accepted" (:state %)) (:invitations team)) now)))]]}))
