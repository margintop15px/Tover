(ns tover.help.content-test
  "The shipped help articles: each has a header, names real routes and links only to what exists."
  (:require
    [bel.core :as bel]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [tover.help.articles :as articles]))


(def ^:private shipped
  (delay (articles/all @articles/root)))


(defn- route-templates
  {:malli/schema [:=> [:cat] [:set :string]]}
  []
  ;; The same scan as tover.app/create-handler.
  (bel/init! {:scan-ns ['tover] :scan-exclude-ns ['tover.catalogues.rename]})
  (into #{} (keep (comp :bel/route meta val)) (:pages @bel/registry)))


(defn- link-targets
  {:malli/schema [:=> [:cat :string] [:sequential :string]]}
  [body]
  (map second (re-seq #"\]\(([^)\s]+)\)" body)))


(deftest articles-ship
  (is (seq @shipped))
  (is (some #(= ["ru" "index"] ((juxt :locale :slug) %)) @shipped)))


(deftest every-article-has-a-header
  (doseq [{:keys [locale slug title routes slices]} @shipped]
    (is (not (str/blank? title)) [locale slug])
    (is (vector? routes) [locale slug])
    (is (vector? slices) [locale slug])))


(deftest article-routes-exist
  (let [templates (route-templates)]
    (doseq [{:keys [locale slug routes]} @shipped
            route routes]
      (is (contains? templates route) [locale slug route]))))


(deftest translations-share-routes-and-slices
  (let [russian (into {} (for [{:keys [locale slug] :as a} @shipped :when (= "ru" locale)] [slug a]))]
    (doseq [{:keys [locale slug routes slices]} @shipped
            :when (not= "ru" locale)]
      (is (contains? russian slug) [locale slug "has no Russian source"])
      (is (= [routes slices] ((juxt :routes :slices) (get russian slug))) [locale slug]))))


(deftest links-resolve
  (let [slugs (into #{} (map :slug) @shipped)]
    (doseq [{:keys [locale slug body]} @shipped
            target (link-targets body)]
      (cond
        (str/starts-with? target "/help/img/")
        (is (io/resource (str "public" target)) [locale slug target])

        (str/starts-with? target "/help/")
        (is (contains? slugs (subs target 6)) [locale slug target])

        :else
        (is (str/starts-with? target "https://") [locale slug target "unexpected link"])))))
