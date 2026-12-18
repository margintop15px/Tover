(ns tover.help.web
  "User help: `/help` is the table of contents, `/help/:slug` one article, both inside the app shell."
  (:require
    [bel.core :refer [defpage]]
    [dev.onionpancakes.chassis.core :as chassis]
    [tover.help.articles :as articles]
    [tover.shared.i18n :as i18n]))


(defn- query-article
  {:malli/schema [:=> [:cat :map :map] :map]}
  [_context {:keys [slug]}]
  (or (articles/article @articles/root i18n/*locale* (or slug "index"))
      (throw (ex-info "Help article not found" {:status 404}))))


(defn- article-view
  {:malli/schema [:=> [:cat :map] :map]}
  [{:keys [html]}]
  {:type :elements
   ;; The HTML is rendered from repository Markdown with inline HTML escaped (tover.help.articles).
   :html [:article.help-article (chassis/raw html)]})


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
