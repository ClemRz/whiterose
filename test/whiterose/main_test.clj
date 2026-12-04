(ns whiterose.main-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.main :as main]))

(deftest parse-time-reads-epoch-seconds-or-iso-8601
  (is (= 1795947328.177 (main/parse-time "1795947328.177")))
  (is (= 1795947328.0 (main/parse-time "2026-11-29T04:15:28-06:00")))
  (is (= 1795947328.0 (main/parse-time "2026-11-29T10:15:28Z")))
  (is (nil? (main/parse-time "2026-11-29 04:15")) "an offset is required"))
