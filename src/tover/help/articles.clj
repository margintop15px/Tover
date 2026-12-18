(ns tover.help.articles
  "User help articles: `<root>/<locale>/<slug>.md`, an EDN header map then a Markdown body.
  Russian is the source; a missing translation falls back to it."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str])
  (:import
    [java.io PushbackReader]
    [org.commonmark.parser Parser]
    [org.commonmark.renderer.html HtmlRenderer]))


(def root
  "The production help root. Resources ship as a directory (deployment/production/build-classpath.sh)."
  (delay (some-> (io/resource "help") io/file)))


(def ^:private source-locale
  "ru")


(def ^:private parser
  (.build (Parser/builder)))


;; Articles come from the repository; inline HTML is still shown as text.
(def ^:private renderer
  (.build (.escapeHtml (HtmlRenderer/builder) true)))


(defn- read-file
  {:malli/schema [:=> [:cat :any :string :string] :map]}
  [file locale slug]
  (with-open [reader (PushbackReader. (io/reader file :encoding "UTF-8"))]
    (let [header (edn/read reader)]
      (merge (select-keys header [:title :routes :slices])
             {:slug slug :locale locale :body (slurp reader)}))))


(defn- file-for
  {:malli/schema [:=> [:cat :any :string :string] :any]}
  [root locale slug]
  (let [file (io/file root locale (str slug ".md"))]
    (when (.isFile file) file)))


(defn article
  "The rendered article `slug` in `locale`, else in Russian; nil for an unknown or malformed slug."
  {:malli/schema [:=> [:cat :any :string :string] [:maybe :map]]}
  [root locale slug]
  (when (and root (re-matches #"[a-z0-9-]+" slug))
    (when-let [[locale file] (some (fn [locale] (some->> (file-for root locale slug) (vector locale)))
                                   (distinct [locale source-locale]))]
      (let [{:keys [body] :as found} (read-file file locale slug)]
        (-> found
            (dissoc :body)
            (assoc :html (.render renderer (.parse parser body))))))))


(defn all
  "Every article file of every locale, unrendered, sorted by locale then slug."
  {:malli/schema [:=> [:cat :any] [:sequential :map]]}
  [root]
  ;; ponytail: directory listing; switch to an index file if help ever ships inside a jar.
  (sort-by (juxt :locale :slug)
           (for [locale-dir (some-> root .listFiles)
                 :when      (.isDirectory locale-dir)
                 file       (.listFiles locale-dir)
                 :let       [name (.getName file)]
                 :when      (str/ends-with? name ".md")]
             (read-file file (.getName locale-dir) (subs name 0 (- (count name) 3))))))


(defn slug-for-route
  "The Russian article whose `:routes` holds `route-template`, or nil."
  {:malli/schema [:=> [:cat :any [:maybe :string]] [:maybe :string]]}
  [root route-template]
  (when route-template
    (some (fn [{:keys [locale slug routes]}]
            (when (and (= source-locale locale) (some #{route-template} routes)) slug))
          (all root))))
