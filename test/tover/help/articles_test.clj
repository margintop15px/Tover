(ns tover.help.articles-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [tover.help.articles :as articles])
  (:import
    [java.nio.file Files]
    [java.nio.file.attribute FileAttribute]))


(defn- root-with
  "A temporary help root holding `files`, a map of relative path to content."
  {:malli/schema [:=> [:cat [:map-of :string :string]] :any]}
  [files]
  (let [root (.toFile (Files/createTempDirectory "help" (make-array FileAttribute 0)))]
    (doseq [[path content] files]
      (let [file (io/file root path)]
        (io/make-parents file)
        (spit file content)))
    root))


(def stock
  "{:title \"Остатки\" :routes [\"/\"] :slices [\"s1\"]}\n\n# Остатки\n\nТекст **жирный**.\n")


(deftest reads-header-and-renders-markdown
  (let [article (articles/article (root-with {"ru/stock.md" stock}) "ru" "stock")]
    (is (= "stock" (:slug article)))
    (is (= "Остатки" (:title article)))
    (is (= ["/"] (:routes article)))
    (is (= ["s1"] (:slices article)))
    (is (str/includes? (:html article) "<strong>жирный</strong>"))))


(deftest english-falls-back-to-russian
  (is (= "Остатки" (:title (articles/article (root-with {"ru/stock.md" stock}) "en" "stock")))))


(deftest english-is-used-when-present
  (let [root (root-with {"ru/stock.md" stock
                         "en/stock.md" "{:title \"Stock\" :routes [\"/\"] :slices []}\n\n# Stock\n"})]
    (is (= "Stock" (:title (articles/article root "en" "stock"))))))


(deftest unsafe-or-missing-slugs-are-nil
  (let [root (root-with {"ru/stock.md" stock})]
    (doseq [slug ["missing" "../ru/stock" "Stock" "" "stock.md"]]
      (is (nil? (articles/article root "ru" slug)) slug))))


(deftest inline-html-is-escaped
  (let [root (root-with {"ru/x.md" "{:title \"X\" :routes [] :slices []}\n\n<script>alert(1)</script>\n"})]
    (is (not (str/includes? (:html (articles/article root "ru" "x")) "<script>")))))


(deftest route-lookup-uses-templates
  (let [root (root-with {"ru/stock.md"       stock
                         "ru/marketplace.md" "{:title \"Ozon\" :routes [\"/settings/marketplace/:connection-id\"] :slices []}\n\nx\n"})]
    (is (= "marketplace" (articles/slug-for-route root "/settings/marketplace/:connection-id")))
    (is (= "stock" (articles/slug-for-route root "/")))
    (is (nil? (articles/slug-for-route root "/team")))
    (is (nil? (articles/slug-for-route root nil)))))


(deftest all-lists-every-locale
  (let [root (root-with {"ru/stock.md" stock
                         "en/stock.md" "{:title \"Stock\" :routes [\"/\"] :slices []}\n\n# Stock\n"})]
    (is (= [["en" "stock" "Stock"] ["ru" "stock" "Остатки"]]
           (map (juxt :locale :slug :title) (articles/all root))))
    (is (str/includes? (:body (first (articles/all root))) "# Stock"))))


(deftest a-broken-file-does-not-break-route-lookup
  (let [root (root-with {"ru/stock.md"  stock
                         "ru/broken.md" "{:title \"Сломано\" :routes [\"/\"]\n\n# нет закрывающей скобки\n"
                         "ru/notes.md"  "# без заголовка\n"})]
    (is (= "stock" (articles/slug-for-route root "/")))
    (is (nil? (articles/slug-for-route root "/team")))))


(deftest unsafe-link-targets-are-dropped
  (let [root (root-with {"ru/x.md" "{:title \"X\" :routes [] :slices []}\n\n[ссылка](javascript:alert(1))\n"})]
    (is (not (str/includes? (:html (articles/article root "ru" "x")) "javascript:")))))


(deftest contents-follow-the-index-in-the-reader-locale
  (let [root (root-with {"ru/index.md" "{:title \"Справка\" :routes [] :slices []}\n\n- [Б](/help/stock)\n- [А](/help/ops)\n- [нет](/help/missing)\n"
                         "ru/stock.md" stock
                         "ru/ops.md"   "{:title \"Операции\" :routes [] :slices []}\n\nx\n"
                         "en/ops.md"   "{:title \"Operations\" :routes [] :slices []}\n\nx\n"})]
    (is (= [{:slug "stock" :title "Остатки"} {:slug "ops" :title "Операции"}] (articles/contents root "ru")))
    (is (= [{:slug "stock" :title "Остатки"} {:slug "ops" :title "Operations"}] (articles/contents root "en")))))
