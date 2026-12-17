(ns tover.marketplace.openings.web-test
  "Board chapter 41 · Read opening-stock readiness: what a member is told."
  (:require
    [clojure.test :refer [deftest is testing]]
    [tover.marketplace.openings.web :as web]
    [tover.shared.i18n :as i18n]))


(deftest what-a-member-is-told
  (binding [i18n/*locale* "ru"]
    (is (= {:text "Загружаем данные Ozon. Начальные остатки появятся, когда загрузка закончится."} (web/readiness-message {:opening-stock "loading"})))
    (is (= {:text "Сначала примите начальные остатки: 312 товаров" :show true}
           (web/readiness-message {:opening-stock "proposed" :openings-pending 312})))
    (is (= "Сначала примите начальные остатки: 1 товар" (:text (web/readiness-message {:opening-stock "proposed" :openings-pending 1}))))
    (is (= {:text "Ключ Ozon не даёт прочитать: остатки, вывозы. Начальные остатки введите вручную."}
           (web/readiness-message {:opening-stock "access missing" :openings-pending 0 :missing-access ["stock-by-warehouse" "removals"]}))))
  (testing "nothing left to say"
    (is (nil? (web/readiness-message {})))
    (is (nil? (web/readiness-message {:opening-stock "proposed" :openings-pending 0})))
    (is (nil? (web/readiness-message {:opening-stock "nothing to propose" :openings-pending 0})))))
