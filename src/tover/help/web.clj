(ns tover.help.web
  "User help: `/help` is the table of contents, `/help/:slug` one article, both inside the app shell."
  (:require
    [bel.core :refer [defpage]]
    [bel.nav :as nav]
    [dev.onionpancakes.chassis.core :as chassis]
    [tover.help.articles :as articles]
    [tover.shared.i18n :as i18n]))


(defn- query-article
  {:malli/schema [:=> [:cat :map :map] :map]}
  [_context {:keys [slug]}]
  (let [found (or (articles/article @articles/root i18n/*locale* (or slug "index"))
                  (throw (ex-info "Help article not found" {:status 404})))]
    (assoc found :contents (articles/contents @articles/root i18n/*locale*))))


(defn- contents-link
  {:malli/schema [:=> [:cat :string :string :string] :any]}
  [current slug title]
  [:a (nav/link (if (= "index" slug) "/help" (str "/help/" slug)) {:aria-current (when (= current slug) "page")}) title])


(defn- article-view
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [slug html contents]}]
  {:type :elements
   :html [:div.help-page
          [:nav.help-nav {:aria-label (i18n/t "Help")}
           (contents-link slug "index" (i18n/t "Help"))
           [:ul (for [{entry :slug :keys [title]} contents]
                  [:li (contents-link slug entry title)])]]
          ;; The HTML is rendered from repository Markdown with inline HTML escaped (tover.help.articles).
          [:article.help-article (chassis/raw html)]]})


(defpage index
  {:route      "/help"
   :title      "Help · Tover"
   :parent     :tover.shared.web.core/shell
   :route-data {:tover/access :authenticated}
   :query      query-article}
  [props]
  (article-view props))


(defpage article
  {:route      "/help/:slug"
   :title      "Help · Tover"
   :parent     :tover.shared.web.core/shell
   :route-data {:tover/access :authenticated}
   :query      query-article}
  [props]
  (article-view props))
