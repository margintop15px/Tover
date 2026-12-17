(ns tover.marketplace.marks-test
  "When the marketplace's background readers look at a connection again."
  (:require
    [clojure.test :refer [deftest is testing]]
    [tover.marketplace.marks :as marks])
  (:import
    [java.time Instant]))


(def ^:private w1 #uuid "00000000-0000-0000-0000-000000000001")
(def ^:private w2 #uuid "00000000-0000-0000-0000-000000000002")
(def ^:private start (Instant/parse "2026-12-17T06:00:00Z"))


(defn- given
  "A consumer over `connections` (`{id workspace}`): `(take! seconds)` the ids looked at then, `(mark! id)`,
  `(again! id)`, and `:reads`, how often the connections were read."
  {:malli/schema [:=> [:cat :map] :map]}
  [connections]
  (let [marketplace {:dirty (atom {}) :swept (atom nil)}
        reads       (atom 0)
        rows        (fn [] (swap! reads inc) (vec (for [[id workspace] (sort connections)] [workspace {:connection-id id}])))
        taken       (fn [consumer seconds] (set (map (comp :connection-id second) (marks/take! marketplace consumer rows (.plusSeconds start seconds)))))]
    {:marketplace marketplace
     :reads       reads
     :taken       taken
     :take!       (partial taken :move-detection)
     :mark!       (partial marks/mark! marketplace)
     :again!      (partial marks/again! marketplace :move-detection)}))


(deftest a-marked-connection-is-taken-once
  (let [{:keys [take! mark!]} (given {"a" w1 "b" w1})]
    (is (= #{"a" "b"} (take! 0)) "at start")
    (mark! "a")
    (is (= #{"a"} (take! 1)))
    (is (= #{} (take! 2)))))


(deftest every-consumer-sees-every-mark
  (let [{:keys [taken mark!]} (given {"a" w1 "b" w1})]
    (doseq [consumer marks/consumers] (is (= #{"a" "b"} (taken consumer 0))))
    (mark! "a")
    (doseq [consumer marks/consumers]
      (is (= #{"a"} (taken consumer 1)))
      (is (= #{} (taken consumer 2))))))


(deftest a-changed-workspace-waits-a-minute-after-the-last-look
  (let [{:keys [take! mark!]} (given {"a" w1 "b" w1 "c" w2})]
    (take! 0)
    (testing "a member editing all the time costs one look a minute"
      (doseq [second (range 1 60)]
        (mark! w1)
        (is (= #{} (take! second))))
      (is (= #{"a" "b"} (take! 60)))
      (is (= #{} (take! 61))))
    (testing "a change after a quiet minute is seen in the next round"
      (mark! w1)
      (is (= #{"a" "b"} (take! 200))))))


(deftest found-work-is-looked-at-again-a-minute-later
  (let [{:keys [take! again! mark!]} (given {"a" w1})]
    (take! 0)
    (again! "a")
    (is (= #{} (take! 59)))
    (is (= #{"a"} (take! 60)))
    (is (= #{} (take! 130)) "once")
    (again! "a")
    (mark! "a")
    (is (= #{"a"} (take! 131)) "or at once when marked")))


(deftest an-idle-connection-is-read-once-an-hour
  (let [{:keys [take! reads]} (given {"a" w1})
        looks                 (for [second (range 0 7200)] (take! second))]
    (is (= 2 (count (filter seq looks))))
    (is (= 120 @reads) "the list of connections is read once a minute")))


(deftest after-a-restart-every-connection-is-looked-at
  (let [connections     (into {} (map #(vector (str "c" %) w1)) (range 25))
        {:keys [take!]} (given connections)
        rounds          (mapv take! (range 4))]
    (is (= [10 10 5 0] (mapv count rounds)))
    (is (= (set (keys connections)) (reduce into rounds)))))


(deftest connections-come-and-go
  (let [connections (atom {"a" w1})
        marketplace {:dirty (atom {}) :swept (atom nil)}
        take!       (fn [seconds] (mapv (comp :connection-id second)
                                        (marks/take! marketplace :move-detection #(vec (for [[id w] @connections] [w {:connection-id id}])) (.plusSeconds start seconds))))]
    (take! 0)
    (reset! connections {"b" w1})
    (is (= ["b"] (take! 60)))
    (marks/mark! marketplace "a")
    (is (= [] (take! 61)) "a mark of a connection that is gone")))


(deftest marks-survive-a-store-that-cannot-be-read
  (let [{:keys [marketplace take! mark!]} (given {"a" w1})]
    (take! 0)
    (mark! "a")
    (is (thrown? Exception (marks/take! marketplace :move-detection #(throw (Exception. "unreadable")) (.plusSeconds start 1))))
    (is (= #{"a"} (take! 2)))))


(deftest nothing-to-mark-without-a-marketplace
  (is (nil? (marks/mark! nil "a")))
  (is (nil? (marks/mark! {} w1))))
