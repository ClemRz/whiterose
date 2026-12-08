(ns whiterose.view.query-types-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.view.query-types :as query-types])
  (:import (java.time ZoneId)))

(def merida (ZoneId/of "America/Merida"))  ; UTC-6

(deftest the-qtype-parameter
  (is (= :names (query-types/parse "-PTR")))
  (is (= :names (query-types/parse " -ptr ")) "any case, trimmed")
  (testing "anything else counts every lookup"
    (doseq [s [nil "" "PTR" "-A" "all" "-PTR,-A" 3]]
      (is (nil? (query-types/parse s)) (pr-str s))))
  (is (= "-PTR" (query-types/param :names)))
  (is (nil? (query-types/param nil))))

(deftest ptr-lookups-are-told-apart-from-a-local-midnight
  (is (nil? (query-types/counted-from merida nil)) "no record: from the start")
  (is (nil? (query-types/counted-from merida 0)) "from the start")
  ;; 1796200000 = Dec 2 02:26 in Merida: the next midnight is Dec 3 00:00 (06:00 UTC)
  (is (= 1796277600 (query-types/counted-from merida 1796200000.5)))
  (is (= 1796277600 (query-types/counted-from merida 1796277600)) "a midnight is its own day"))

(deftest a-filter-for-reads
  (is (nil? (query-types/lookup-filter merida nil 1796277600)) "every lookup: no filter")
  (is (= {:kind :names :since nil :since-day nil} (query-types/lookup-filter merida :names nil)))
  (is (= {:kind :names :since 1796277600 :since-day "2026-12-03"}
         (query-types/lookup-filter merida :names 1796277600)))
  (is (= :ptr (:kind (query-types/hidden-filter (query-types/lookup-filter merida :names nil))))))
