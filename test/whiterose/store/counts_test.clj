(ns whiterose.store.counts-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.store.counts :as counts]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def dev "86:91:de:5a:d0:f5")

(defn- lookup [id at domain verdict]
  {:id id :at at :client-ip "192.168.68.102" :device dev :domain domain :qtype "A"
   :status (case verdict :blocked "GRAVITY" :allowed "FORWARDED" "UNKNOWN") :verdict verdict})

(deftest domains-of-a-device-in-a-window
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 110.0 "b.example" :allowed)
                              (lookup 3 120.0 "b.example" :allowed)
                              (lookup 4 130.0 "ads.example" :blocked)
                              (lookup 5 140.0 "c.example" :allowed)
                              (lookup 6 150.0 "x.example" :other)
                              (lookup 7 900.0 "late.example" :allowed)])   ; outside the window
  (is (= {:allowed {:domains [{:domain "b.example" :count 2} {:domain "a.example" :count 1}]
                    :count 3 :requests 4}
          :blocked {:domains [{:domain "ads.example" :count 1}] :count 1 :requests 1}}
         (counts/domain-counts (rc) dev {:spans [[0 500]] :days []} 2))
      "busiest first, ties by name, cut to the limit; totals cover every domain")
  (is (= {:allowed {:domains [] :count 0 :requests 0} :blocked {:domains [] :count 0 :requests 0}}
         (counts/domain-counts (rc) "ip:10.0.0.9" {:spans [[0 500]] :days []} 2)))
  (is (= 100.0 (lookups/oldest-at *ds*))))

(deftest domain-rows-carry-each-domain-s-trackerdb-company
  (with-redefs [trackerdb/min-domains 1]
    (trackerdb/import! *ds* {"organizations" {"google" {"name" "Google"}}
                             "patterns"      {"ads" {"name" "Google Ads" "organization" "google"}}
                             "domains"       {"doubleclick.net" "ads"}}
                       "file:test" 1000))
  (lookups/insert! *ds* zone [(lookup 1 100.0 "g.doubleclick.net" :blocked)
                              (lookup 2 110.0 "a.example" :allowed)
                              (lookup 3 86500.0 "g.doubleclick.net" :allowed)])
  (domain-companies/refresh! *ds*)
  (lookups/prune! *ds* 86400)
  (is (= #{{:domain "g.doubleclick.net" :verdict "blocked" :n 1 :company "google"}
           {:domain "g.doubleclick.net" :verdict "allowed" :n 0 :company "google"}
           {:domain "a.example" :verdict "allowed" :n 1 :company nil}
           {:domain "a.example" :verdict "blocked" :n 0 :company nil}
           {:domain "g.doubleclick.net" :verdict "allowed" :n 1 :company "google"}}
         (set (counts/domain-rows (rc) dev {:days ["1970-01-01"] :spans [[86400 180000]]})))
      "from the daily counts and the raw log alike, nil when TrackerDB lists none"))

(deftest last-lookup-at-reads-the-latest-minute-of-each-device
  (lookups/insert! *ds* zone [(lookup 1 61.0 "a.example" :allowed)
                              (lookup 2 7230.5 "b.example" :blocked)])
  (is (= {dev 7200} (counts/last-lookup-at (rc) [dev "aa:bb:cc:dd:ee:ff"]))
      "the start of its last minute; a device with none is left out")
  (is (= {} (counts/last-lookup-at (rc) []))))

(defn- spread!
  "Lookups of `dev` over two days: one a minute for the first three minutes
  of each hour (two at minute 2), blocked at minute 1."
  []
  (lookups/insert! *ds* zone
                   (for [h (range 48) m (range 3) k (range (if (= 2 m) 2 1))
                         :let [at (+ (* h 3600) (* m 60) k)]]
                     (lookup (+ (* 1000 h) (* 10 m) k) (double at) "a.example" (if (= 1 m) :blocked :allowed)))))

(deftest bars-are-summed-in-sql-from-hours-or-minutes
  (spread!)
  (testing "hourly bars come from the rollup"
    (let [rows (counts/bar-counts (rc) :tables {:from 0 :to 86400 :bucket 3600})]
      (is (= 24 (count rows)))
      (is (= {:device dev :bar 5 :allowed 3 :blocked 1 :other 0} (first (filter #(= 5 (:bar %)) rows))))))
  (testing "daily bars between edges"
    (is (= #{{:device dev :bar 0 :allowed 72 :blocked 24 :other 0}
             {:device dev :bar 1 :allowed 72 :blocked 24 :other 0}}
           (set (counts/bar-counts (rc) :tables {:from 0 :to 172800 :bucket 86400 :edges [0 86400 172800]}))))
    (is (= #{{:device dev :bar 0 :allowed 3 :blocked 1 :other 0}
             {:device dev :bar 1 :allowed 141 :blocked 47 :other 0}}
           (set (counts/bar-counts (rc) :tables {:from 0 :to 172800 :bucket 86400 :edges [0 3600 172800]})))
        "edges need not be evenly spaced"))
  (testing "bars that are not whole hours come from the minutes"
    (is (= #{{:device dev :bar 0 :allowed 1 :blocked 1 :other 0}
             {:device dev :bar 1 :allowed 2 :blocked 0 :other 0}}
           (set (counts/bar-counts (rc) :tables {:from 0 :to 240 :bucket 120}))))
    (is (= (counts/bar-counts (rc) :tables {:from 0 :to 7200 :bucket 3600})
           (map #(update % :bar long) (counts/bar-counts (rc) :tables {:from 0 :to 7140 :bucket 3600})))
        "the same sums either way"))
  (testing "totals"
    (is (= {dev 96} (counts/device-totals (rc) :tables 0 86400)) "from hours")
    (is (= {dev 4} (counts/device-totals (rc) :tables 0 180)) "from minutes")
    (is (= {} (counts/device-totals (rc) :tables 200000 300000)))))

(deftest the-minute-histogram-counts-minutes-by-lookups
  (spread!)
  (is (= #{{:device dev :n 1 :minutes 4 :first_minute 0}
           {:device dev :n 2 :minutes 2 :first_minute 2}}
         (set (counts/minute-histogram (rc) :tables 0 7200)))
      "two hours: four minutes of one lookup, two of two")
  (is (= [] (counts/minute-histogram (rc) :tables 200000 300000))))

(deftest domain-lists-read-whole-days-from-the-daily-counts
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 200.0 "ads.example" :blocked)
                              (lookup 3 86500.0 "a.example" :allowed)
                              (lookup 4 172900.0 "b.example" :allowed)])
  (lookups/prune! *ds* 86400)
  (is (= {:allowed {:domains [{:domain "a.example" :count 2} {:domain "b.example" :count 1}] :count 2 :requests 3}
          :blocked {:domains [{:domain "ads.example" :count 1}] :count 1 :requests 1}}
         (counts/domain-counts (rc) dev {:days ["1970-01-01"] :spans [[86400 180000]]} 10))
      "a pruned day from its daily counts, the rest from the raw log")
  (is (= {:allowed {:domains [{:domain "a.example" :count 1}] :count 1 :requests 1}
          :blocked {:domains [] :count 0 :requests 0}}
         (counts/domain-counts (rc) dev {:spans [[0 100000]] :days []} 10))
      "the raw log alone has lost the first day"))

(deftest hour-totals-read-each-device-s-hours-from-the-rollup
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 200.0 "b.example" :blocked)
                              (lookup 3 3700.0 "a.example" :other)
                              (lookup 4 7300.0 "a.example" :allowed)
                              (assoc (lookup 5 3800.0 "a.example" :allowed) :device "ip:192.168.68.9")])
  (is (= {dev [[0 2] [1 1] [2 1]] "ip:192.168.68.9" [[1 1]]}
         (counts/hour-totals (rc) [dev "ip:192.168.68.9" dev] 0 10 1))
      "every verdict, oldest first, a device asked twice read once")
  (is (= {dev [[0 2]]} (counts/hour-totals (rc) [dev] 0 10 2)) "hours under the minimum are left out")
  (is (= {dev [[1 1]]} (counts/hour-totals (rc) [dev] 1 2 1)) "[from, to)")
  (is (= {} (counts/hour-totals (rc) ["aa:bb:cc:dd:ee:ff"] 0 10 1)) "a device without lookups is left out")
  (is (= {} (counts/hour-totals (rc) [] 0 10 1))))

(deftest first-hours-are-each-device-s-first-hour-ever
  (lookups/insert! *ds* zone [(lookup 1 7300.0 "a.example" :allowed)
                              (lookup 2 3700.0 "a.example" :allowed)
                              (assoc (lookup 3 90000.0 "a.example" :allowed) :device "ip:192.168.68.9")])
  (lookups/prune! *ds* 100000)
  (is (= {dev 1 "ip:192.168.68.9" 25} (counts/first-hours (rc) [dev "ip:192.168.68.9" "aa:bb:cc:dd:ee:ff"]))
      "from the rollup, kept after the raw log is pruned; devices without lookups left out")
  (is (= {} (counts/first-hours (rc) []))))
