(ns tover.help.web-test
  "Help pages and the header help link on live routes."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [tover.fixtures :as fixtures]
    [tover.marketplace.connections-routes-test :as connections]
    [tover.support :as support]))


(defn- help-href
  {:malli/schema [:=> [:cat :string] [:maybe :string]]}
  [body]
  (let [[_ a b] (re-find #"<a class=\"nav-icon help-link\"[^>]*href=\"([^\"]*)\"|<a[^>]*href=\"([^\"]*)\"[^>]*class=\"nav-icon help-link\"" body)]
    (or a b)))


(defn- signed-in
  {:malli/schema [:=> [:cat [:=> [:cat :map] :any]] :any]}
  [f]
  (support/with-application
    (fn [{:keys [browser] :as services}]
      (support/sign-in! services browser "owner@example.test" {:workspace-id fixtures/workspace-id})
      (f (:request! browser)))))


(deftest help-index-renders-in-the-shell
  (signed-in
    (fn [request!]
      (let [{:keys [status body]} (request! :get "/help")]
        (is (= 200 status))
        (is (str/includes? body "id=\"tover-app\""))
        (is (str/includes? body "<h1>Help</h1>") "the English article, as the test browser asks for English")
        (is (str/includes? body "href=\"/help/stock\""))))))


(deftest article-renders
  (signed-in
    (fn [request!]
      (let [{:keys [status body]} (request! :get "/help/stock")]
        (is (= 200 status))
        (is (str/includes? body "<h1>Stock</h1>"))
        (is (re-find #"<title>(Help|Справка) · Tover</title>" body))))))


(deftest unknown-article-is-404
  (signed-in
    (fn [request!]
      (doseq [path ["/help/nope" "/help/..%2Fru%2Fstock" "/help/Stock"]]
        (is (= 404 (:status (request! :get path))) path)))))


(deftest question-link-follows-the-route
  (signed-in
    (fn [request!]
      (is (= "/help/stock" (help-href (:body (request! :get "/")))))
      (is (= "/help" (help-href (:body (request! :get "/team"))))))))


(deftest parameter-routes-match-by-template
  (connections/with-connection
    (fn [{:keys [browser]} _ _]
      (is (= "/help/marketplace" (help-href (:body ((:request! browser) :get "/settings/marketplace/c-1"))))))))
