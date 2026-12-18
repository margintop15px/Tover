(ns tover.help.articles
  "User help articles: `<root>/<locale>/<slug>.md`, an EDN header map then a Markdown body.
  Russian is the source; a missing translation falls back to it."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mu])
  (:import
    [java.io File]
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
  (-> (HtmlRenderer/builder) (.escapeHtml true) (.sanitizeUrls true) .build))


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


(defn- files
  "`[locale slug file]` for every Markdown file under `root`, or under `root/<only-locale>`."
  {:malli/schema [:=> [:cat :any [:maybe :string]] [:sequential :any]]}
  [^File root only-locale]
  ;; ponytail: directory listing; switch to an index file if help ever ships inside a jar.
  (for [^File locale-dir (some-> root .listFiles)
        :when            (and (.isDirectory locale-dir) (or (nil? only-locale) (= only-locale (.getName locale-dir))))
        ^File file       (.listFiles locale-dir)
        :let             [name (.getName file)]
        :when            (str/ends-with? name ".md")]
    [(.getName locale-dir) (subs name 0 (- (count name) 3)) file]))


(defn all
  "Every article file of every locale, unrendered, sorted by locale then slug. A malformed file throws."
  {:malli/schema [:=> [:cat :any] [:sequential :map]]}
  [root]
  (sort-by (juxt :locale :slug)
           (for [[locale slug file] (files root nil)]
             (read-file file locale slug))))


(defn slug-for-route
  "The Russian article whose `:routes` holds `route-template`, or nil. Runs on every shell page, so a
  malformed article is logged and skipped here instead of failing the page; tover.help.content-test rejects it."
  {:malli/schema [:=> [:cat :any [:maybe :string]] [:maybe :string]]}
  [root route-template]
  ;; ponytail: reads the Russian headers on every page; cache them if the help grows past a few dozen articles.
  (when route-template
    (some (fn [[locale slug file]]
            (let [{:keys [routes]} (try (read-file file locale slug)
                                        (catch Exception exception
                                          (mu/log ::unreadable-article :slug slug :exception exception)
                                          nil))]
              (when (some #{route-template} routes) slug)))
          (sort-by second (files root source-locale)))))


(defn contents
  "The table of contents in `locale`: the articles the index links to, in its order."
  {:malli/schema [:=> [:cat :any :string] [:sequential [:map [:slug :string] [:title :string]]]]}
  [root locale]
  (when-let [file (or (file-for root locale "index") (file-for root source-locale "index"))]
    (->> (:body (read-file file locale "index"))
         (re-seq #"\]\(/help/([a-z0-9-]+)\)")
         (map second)
         distinct
         (keep (fn [slug] (when-let [found (or (file-for root locale slug) (file-for root source-locale slug))]
                            {:slug slug :title (:title (read-file found locale slug))}))))))
