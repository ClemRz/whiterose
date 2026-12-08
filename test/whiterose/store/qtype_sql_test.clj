(ns whiterose.store.qtype-sql-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.store.qtype-sql :as qtype-sql]))

(def names {:kind :names :since nil :since-day nil})

(deftest since-unit-starts-at-the-first-whole-unit-told-apart
  (is (= 5 (qtype-sql/since-unit 5 60 nil)) "no filter: from `lo`")
  (is (= 5 (qtype-sql/since-unit 5 60 names)) "no `:since`: from `lo`")
  (is (= 61 (qtype-sql/since-unit 5 60 (assoc names :since 3601))) "a unit begun before `:since` is left out")
  (is (= 60 (qtype-sql/since-unit 5 60 (assoc names :since 3600))))
  (is (= 100 (qtype-sql/since-unit 100 60 (assoc names :since 3600))) "never before `lo`"))

(deftest count-source-reads-the-ptr-twin-as-the-filter-says
  (is (= ["SELECT device, hour, allowed AS allowed, blocked AS blocked, other AS other FROM hour_count WHERE hour >= ? AND hour < ?"
          [0 24]]
         (qtype-sql/count-source "hour_count" "hour" 3600 0 24 nil)))
  (is (= ["SELECT device, minute, allowed AS allowed, blocked AS blocked, other AS other FROM minute_ptr_count WHERE minute >= ? AND minute < ?"
          [0 10]]
         (qtype-sql/count-source "minute_count" "minute" 60 0 10 (assoc names :kind :ptr))))
  (is (= [(str "SELECT device, minute, allowed AS allowed, blocked AS blocked, other AS other FROM minute_count WHERE minute >= ? AND minute < ?"
               " UNION ALL "
               "SELECT device, minute, -allowed AS allowed, -blocked AS blocked, -other AS other FROM minute_ptr_count WHERE minute >= ? AND minute < ?")
          [2 10 2 10]]
         (qtype-sql/count-source "minute_count" "minute" 60 0 10 (assoc names :since 120)))
      "names only: the PTR rows negated, both from `:since`"))

(deftest raw-cond-filters-the-query-type-column
  (is (= "" (qtype-sql/raw-cond nil "l.qtype")))
  (is (= " AND l.qtype IS NOT 'PTR'" (qtype-sql/raw-cond names "l.qtype")))
  (is (= " AND qtype = 'PTR'" (qtype-sql/raw-cond (assoc names :kind :ptr) "qtype"))))

(deftest the-daily-counts-join-their-ptr-twin-under-names-only
  (is (= ["" ""] (qtype-sql/daily-join nil "c" "p")))
  (is (= [" LEFT JOIN daily_domain_ptr_count p ON p.day = c.day AND p.device = c.device AND p.domain_id = c.domain_id"
          " AND c.allowed + c.blocked + c.other > coalesce(p.allowed + p.blocked + p.other, 0)"]
         (qtype-sql/daily-join names "c" "p")))
  (is (= "c.allowed" (qtype-sql/daily-col nil "c" "p" "allowed")))
  (is (= "(c.allowed - coalesce(p.allowed, 0))" (qtype-sql/daily-col names "c" "p" "allowed"))))

(deftest since-days-leaves-out-the-days-before-since-day
  (is (= ["1970-01-01" "1970-01-02"] (qtype-sql/since-days '("1970-01-01" "1970-01-02") nil)))
  (is (= ["1970-01-02"] (qtype-sql/since-days ["1970-01-01" "1970-01-02"] (assoc names :since-day "1970-01-02")))))
