(ns whiterose.main-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.main :as main]))

(deftest parse-time-reads-epoch-seconds-or-iso-8601
  (is (= 1795947328.177 (main/parse-time "1795947328.177")))
  (is (= 1795947328.0 (main/parse-time "2026-11-29T04:15:28-06:00")))
  (is (= 1795947328.0 (main/parse-time "2026-11-29T10:15:28Z")))
  (is (nil? (main/parse-time "2026-11-29 04:15")) "an offset is required"))

(deftest a-merge-reads-in-words
  (let [utc (java.time.ZoneId/of "UTC")
        m   {:mac "b2:27:2e:8d:ce:7a" :into "56:6c:6d:07:fb:fa"}]
    (is (= "2026-11-29T10:15:28Z" (main/format-time utc 1795947328.6)) "to the second")
    (is (= 1795947328.0 (main/parse-time (main/format-time utc 1795947328.6))) "as parse-time reads it")
    (is (= "b2:27:2e:8d:ce:7a is 56:6c:6d:07:fb:fa always" (main/merge-text utc (assoc m :from 0.0))))
    (is (= "b2:27:2e:8d:ce:7a is 56:6c:6d:07:fb:fa from 2026-11-29T10:15:28Z"
           (main/merge-text utc (assoc m :from 1795947328.0))))
    (is (= "b2:27:2e:8d:ce:7a is 56:6c:6d:07:fb:fa from 2026-11-29T10:15:28Z until 2026-11-29T11:15:28Z"
           (main/merge-text utc (assoc m :from 1795947328.0 :to 1795950928.0))))
    (is (= "b2:27:2e:8d:ce:7a is 56:6c:6d:07:fb:fa until 2026-11-29T10:15:28Z"
           (main/merge-text utc (assoc m :from 0.0 :to 1795947328.0))))
    (is (= "b2:27:2e:8d:ce:7a is 56:6c:6d:07:fb:fa never (undone)"
           (main/merge-text utc (assoc m :from 1795947328.0 :to 1795947328.0))))))
