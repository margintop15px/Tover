(ns tover.shared.web.core
  (:require
    [bel.core :refer [defpage]]
    [bel.expressions :refer [->expr]]
    [tover.help.articles :as help]
    [tover.shared.i18n :as i18n]
    [tover.shared.schema :as schema]
    [tover.shared.ui.core :as ui]))


(defn document
  "The document and its workspace connection live for a complete browser visit."
  {:malli/schema [:=> [:cat :map [:* :any]] schema/Hiccup]}
  [{:keys [request title]} & children]
  [:html {:lang i18n/*locale*}
   [:head
    [:meta {:charset "utf-8"}]
    (i18n/catalog-meta)
    [:script {:src "/language.js"}]
    [:script {:type "module" :src "/i18n.js"}]
    [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
    [:meta {:name "csrf-token" :content (force (:anti-forgery-token request))}]
    [:meta {:name "tover-context" :content (str (get-in request [:tover/identity :auth-version]))}]
    (ui/workspace-meta (:tover/identity request))
    [:title title]
    [:script {:src "/theme.js?v=2"}]
    [:script {:src "/identity.js?v=5" :defer true}]
    [:link {:rel "stylesheet" :href "/app.css"}]
    [:link {:rel "stylesheet" :href "/stock.css?v=operations-3"}]
    [:link {:rel "stylesheet" :href "/inventory.css?v=workflow-2"}]
    [:link {:rel "stylesheet" :href "/vendor/jspreadsheet-ce/jspreadsheet.css" :data-inventory-asset "jspreadsheet.css"}]
    [:link {:rel "stylesheet" :href "/vendor/jspreadsheet-ce/jsuites.css" :data-inventory-asset "jsuites.css"}]
    [:link {:rel "stylesheet" :href "/inventory-grid.css?v=ce-5"}]
    [:script {:type "module" :src "/realtime.js"}]
    [:script {:type "module" :src "/navigation.js"}]
    [:script {:type "module" :src "/dates.js"}]
    [:script {:type "module" :src "/inventory-grid.js"}]
    [:script {:type "module" :src "/catalogues.js"}]
    [:script {:type "module" :src "/stock.js"}]
    [:script {:type "module" :src "/operations.js"}]]
   (into [:body
          ;; Profile setup comes first: until then the workspace stream would only answer profile-required.
          (when (and (get-in request [:tover/identity :workspace-id]) (get-in request [:tover/identity :profile-complete?]))
            {:data-init (->expr (@realtime {:tabId  ~(str (random-uuid))
                                            :topics ["tover.inventory.web/changed"]}))})]
         children)])


(defn query-shell
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [request]} _input]
  {:request   request
   :identity  (:tover/identity request)
   :path      (:uri request)
   :help-href (if-let [slug (help/slug-for-route @help/root (get-in request [:reitit.core/match :template]))]
                (str "/help/" slug)
                "/help")
   :error     (:tover/error request)})


(defpage shell
  {:document document
   :query    query-shell}
  [props & children]
  {:type :elements
   :html (apply ui/app-shell props children)})


(defn query-request
  {:malli/schema [:=> [:cat :map :map] :map]}
  [{:keys [request]} _input]
  request)
