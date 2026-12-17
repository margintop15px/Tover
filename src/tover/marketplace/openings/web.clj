(ns tover.marketplace.openings.web
  "Board chapter 41 · Read opening-stock readiness: what the connection page and Preview tell a member."
  (:require
    [clojure.string :as str]
    [tover.shared.i18n :as i18n]))


(def ^:private data-labels
  {"stock-by-warehouse" "stock" "fbo-postings" "sales" "returns" "returns" "supplies" "supplies" "removals" "removals"})


(defn readiness-message
  "The message for a connection's Sync Status and Coverage: wait, accept the openings first (`:show` while there are
  some to show), or enter them by hand. Nil when there is nothing left to say."
  {:malli/schema [:=> [:cat [:maybe :map]] [:maybe [:map [:text :string] [:show {:optional true} :boolean]]]]}
  [{:keys [opening-stock openings-pending missing-access]}]
  (case opening-stock
    "loading" {:text (i18n/t "Loading data from Ozon. Opening stock appears once the load is finished.")}
    "proposed" (when (pos? (or openings-pending 0))
                 {:text (i18n/t "Accept the opening stock first: {count} items" {:count openings-pending}) :show true})
    "access missing" {:text (i18n/t "The Ozon key cannot read: {data}. Enter the opening stock by hand."
                                    {:data (str/join ", " (map #(i18n/t (data-labels % %)) missing-access))})}
    nil))
