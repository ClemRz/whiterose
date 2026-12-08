(ns whiterose.store.lookups-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :refer [*ds* with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def dev "86:91:de:5a:d0:f5")

(defn- lookup [id at domain verdict]
  {:id id :at at :client-ip "192.168.68.102" :device dev :domain domain :qtype "A"
   :status (case verdict :blocked "GRAVITY" :allowed "FORWARDED" "UNKNOWN") :verdict verdict})

(defn- q [sql] (jdbc/execute! *ds* [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(deftest inserts-are-idempotent-and-counts-never-double
  (let [batch [(lookup 1 60.5 "a.example" :allowed)
               (lookup 2 61.0 "ads.example" :blocked)
               (lookup 3 125.0 "a.example" :allowed)
               (lookup 3 125.0 "a.example" :allowed)]]          ; duplicate within a page
    (is (= 3 (lookups/insert! *ds* zone batch)))
    (is (= 0 (lookups/insert! *ds* zone batch)) "re-reading an overlap inserts nothing")
    (is (= [{:device dev :minute 1 :allowed 1 :blocked 1 :other 0}
            {:device dev :minute 2 :allowed 1 :blocked 0 :other 0}]
           (lookups/minute-counts *ds* 0 10)))
    (is (= #{{:name "a.example" :allowed 2 :blocked 0} {:name "ads.example" :allowed 0 :blocked 1}}
           (set (q "SELECT d.name, c.allowed, c.blocked FROM daily_domain_count c
                    JOIN domain d ON d.id = c.domain_id WHERE c.day = '1970-01-01'"))))
    (is (= {dev #{"192.168.68.102"}} (lookups/devices-ips *ds* 0 1000)))))

(deftest prune-keeps-the-counts
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed) (lookup 2 90000.0 "b.example" :allowed)])
  (is (= 1 (lookups/prune! *ds* 86400)))
  (is (= [{:id 2}] (q "SELECT id FROM lookup")))
  (is (= 2 (count (lookups/minute-counts *ds* 0 2000)))))

(deftest day-buckets-use-the-zone
  ;; 1796180000 = Dec 2 02:53 UTC = Dec 1 20:53 in Merida (UTC-6)
  (is (= "2026-12-01" (lookups/local-day (ZoneId/of "America/Merida") 1796180000)))
  (is (= "2026-12-02" (lookups/local-day (ZoneId/of "UTC") 1796180000))))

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
         (lookups/domain-counts *ds* dev {:spans [[0 500]] :days []} 2))
      "busiest first, ties by name, cut to the limit; totals cover every domain")
  (is (= {:allowed {:domains [] :count 0 :requests 0} :blocked {:domains [] :count 0 :requests 0}}
         (lookups/domain-counts *ds* "ip:10.0.0.9" {:spans [[0 500]] :days []} 2)))
  (is (= 100.0 (lookups/oldest-at *ds*))))

(deftest reattribute-moves-lookups-and-their-counts
  (lookups/insert! *ds* zone [(lookup 1 60.0 "a.example" :allowed)
                              (lookup 2 70.0 "slack.com" :allowed)
                              (lookup 3 200.0 "ads.example" :blocked)])
  ;; Everything after t=65 was the phone's.
  (let [resolve (fn [_ip at] (if (> at 65) "phone" dev))]
    (is (= 2 (lookups/reattribute! *ds* zone "192.168.68.102" 0 1000 resolve)))
    (is (zero? (lookups/reattribute! *ds* zone "192.168.68.102" 0 1000 resolve)) "idempotent"))
  (is (= [{:id 1 :device dev} {:id 2 :device "phone"} {:id 3 :device "phone"}]
         (q "SELECT id, device FROM lookup ORDER BY id")))
  (is (= [{:device dev :minute 1 :allowed 1 :blocked 0 :other 0}
          {:device "phone" :minute 1 :allowed 1 :blocked 0 :other 0}
          {:device "phone" :minute 3 :allowed 0 :blocked 1 :other 0}]
         (sort-by (juxt :minute :device) (lookups/minute-counts *ds* 0 10)))
      "the emptied minute of the old device is gone")
  (is (= #{{:device dev :name "a.example"} {:device "phone" :name "slack.com"} {:device "phone" :name "ads.example"}}
         (set (q "SELECT c.device, d.name FROM daily_domain_count c JOIN domain d ON d.id = c.domain_id")))))

(deftest last-before-gap-finds-the-lookup-a-long-silence-follows
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 150.0 "a.example" :allowed)
                              (lookup 3 1000.0 "a.example" :allowed)
                              (lookup 4 1050.0 "a.example" :allowed)])
  (is (= 150.0 (lookups/last-before-gap *ds* "192.168.68.102" 0 1100 500)) "the silence from 150 to 1000")
  (is (= 1050.0 (lookups/last-before-gap *ds* "192.168.68.102" 0 2000 500)) "the silence up to the end counts")
  (is (nil? (lookups/last-before-gap *ds* "192.168.68.102" 0 1100 1000)) "no silence that long")
  (is (nil? (lookups/last-before-gap *ds* "192.168.68.102" 900 1100 500)) "only lookups in [from, to)")
  (is (nil? (lookups/last-before-gap *ds* "192.168.68.99" 0 2000 500)) "another IP"))

(deftest last-lookup-at-reads-the-latest-minute-of-each-device
  (lookups/insert! *ds* zone [(lookup 1 61.0 "a.example" :allowed)
                              (lookup 2 7230.5 "b.example" :blocked)])
  (is (= {dev 7200} (lookups/last-lookup-at *ds* [dev "aa:bb:cc:dd:ee:ff"]))
      "the start of its last minute; a device with none is left out")
  (is (= {} (lookups/last-lookup-at *ds* []))))

(defn- hours [] (q "SELECT device, hour, allowed, blocked, other FROM hour_count ORDER BY hour, device"))

(deftest the-hourly-rollup-follows-the-minutes
  (lookups/insert! *ds* zone [(lookup 1 60.0 "a.example" :allowed)
                              (lookup 2 3599.0 "ads.example" :blocked)
                              (lookup 3 3600.0 "a.example" :other)])
  (is (= [{:device dev :hour 0 :allowed 1 :blocked 1 :other 0}
          {:device dev :hour 1 :allowed 0 :blocked 0 :other 1}]
         (hours)))
  (lookups/insert! *ds* zone [(lookup 1 60.0 "a.example" :allowed)])
  (is (= 1 (:allowed (first (hours)))) "re-reading adds nothing")
  (testing "a re-attribution moves the hours too, and drops the emptied ones"
    (lookups/reattribute! *ds* zone "192.168.68.102" 3000 4000 (fn [_ _] "phone"))
    (is (= [{:device dev :hour 0 :allowed 1 :blocked 0 :other 0}
            {:device "phone" :hour 0 :allowed 0 :blocked 1 :other 0}
            {:device "phone" :hour 1 :allowed 0 :blocked 0 :other 1}]
           (hours)))))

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
    (let [rows (lookups/bar-counts *ds* {:from 0 :to 86400 :bucket 3600})]
      (is (= 24 (count rows)))
      (is (= {:device dev :bar 5 :allowed 3 :blocked 1 :other 0} (first (filter #(= 5 (:bar %)) rows))))))
  (testing "daily bars between edges"
    (is (= #{{:device dev :bar 0 :allowed 72 :blocked 24 :other 0}
             {:device dev :bar 1 :allowed 72 :blocked 24 :other 0}}
           (set (lookups/bar-counts *ds* {:from 0 :to 172800 :bucket 86400 :edges [0 86400 172800]}))))
    (is (= #{{:device dev :bar 0 :allowed 3 :blocked 1 :other 0}
             {:device dev :bar 1 :allowed 141 :blocked 47 :other 0}}
           (set (lookups/bar-counts *ds* {:from 0 :to 172800 :bucket 86400 :edges [0 3600 172800]})))
        "edges need not be evenly spaced"))
  (testing "bars that are not whole hours come from the minutes"
    (is (= #{{:device dev :bar 0 :allowed 1 :blocked 1 :other 0}
             {:device dev :bar 1 :allowed 2 :blocked 0 :other 0}}
           (set (lookups/bar-counts *ds* {:from 0 :to 240 :bucket 120}))))
    (is (= (lookups/bar-counts *ds* {:from 0 :to 7200 :bucket 3600})
           (map #(update % :bar long) (lookups/bar-counts *ds* {:from 0 :to 7140 :bucket 3600})))
        "the same sums either way"))
  (testing "totals"
    (is (= {dev 96} (lookups/device-totals *ds* 0 86400)) "from hours")
    (is (= {dev 4} (lookups/device-totals *ds* 0 180)) "from minutes")
    (is (= {} (lookups/device-totals *ds* 200000 300000)))))

(deftest the-minute-histogram-counts-minutes-by-lookups
  (spread!)
  (is (= #{{:device dev :n 1 :minutes 4 :first_minute 0}
           {:device dev :n 2 :minutes 2 :first_minute 2}}
         (set (lookups/minute-histogram *ds* 0 7200)))
      "two hours: four minutes of one lookup, two of two")
  (is (= [] (lookups/minute-histogram *ds* 200000 300000))))

(deftest domain-lists-read-whole-days-from-the-daily-counts
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 200.0 "ads.example" :blocked)
                              (lookup 3 86500.0 "a.example" :allowed)
                              (lookup 4 172900.0 "b.example" :allowed)])
  (lookups/prune! *ds* 86400)
  (is (= {:allowed {:domains [{:domain "a.example" :count 2} {:domain "b.example" :count 1}] :count 2 :requests 3}
          :blocked {:domains [{:domain "ads.example" :count 1}] :count 1 :requests 1}}
         (lookups/domain-counts *ds* dev {:days ["1970-01-01"] :spans [[86400 180000]]} 10))
      "a pruned day from its daily counts, the rest from the raw log")
  (is (= {:allowed {:domains [{:domain "a.example" :count 1}] :count 1 :requests 1}
          :blocked {:domains [] :count 0 :requests 0}}
         (lookups/domain-counts *ds* dev {:spans [[0 100000]] :days []} 10))
      "the raw log alone has lost the first day"))

(deftest a-domain-summary-merges-and-ranks
  (is (= {:allowed {:domains [{:domain "b" :count 5}] :count 2 :requests 8}
          :blocked {:domains [] :count 0 :requests 0}}
         (lookups/domain-summary [{:domain "a" :verdict "allowed" :n 1}
                                  {:domain "b" :verdict "allowed" :n 5}
                                  {:domain "a" :verdict "allowed" :n 2}
                                  {:domain "a" :verdict "blocked" :n 0}
                                  {:domain "x" :verdict "other" :n 9}]
                                 1))
      "a domain's rows add up; zero counts and other verdicts are left out; ties by name"))

(deftest hour-totals-read-each-device-s-hours-from-the-rollup
  (lookups/insert! *ds* zone [(lookup 1 100.0 "a.example" :allowed)
                              (lookup 2 200.0 "b.example" :blocked)
                              (lookup 3 3700.0 "a.example" :other)
                              (lookup 4 7300.0 "a.example" :allowed)
                              (assoc (lookup 5 3800.0 "a.example" :allowed) :device "ip:192.168.68.9")])
  (is (= {dev [[0 2] [1 1] [2 1]] "ip:192.168.68.9" [[1 1]]}
         (lookups/hour-totals *ds* [dev "ip:192.168.68.9" dev] 0 10 1))
      "every verdict, oldest first, a device asked twice read once")
  (is (= {dev [[0 2]]} (lookups/hour-totals *ds* [dev] 0 10 2)) "hours under the minimum are left out")
  (is (= {dev [[1 1]]} (lookups/hour-totals *ds* [dev] 1 2 1)) "[from, to)")
  (is (= {} (lookups/hour-totals *ds* ["aa:bb:cc:dd:ee:ff"] 0 10 1)) "a device without lookups is left out")
  (is (= {} (lookups/hour-totals *ds* [] 0 10 1))))

(deftest first-hours-are-each-device-s-first-hour-ever
  (lookups/insert! *ds* zone [(lookup 1 7300.0 "a.example" :allowed)
                              (lookup 2 3700.0 "a.example" :allowed)
                              (assoc (lookup 3 90000.0 "a.example" :allowed) :device "ip:192.168.68.9")])
  (lookups/prune! *ds* 100000)
  (is (= {dev 1 "ip:192.168.68.9" 25} (lookups/first-hours *ds* [dev "ip:192.168.68.9" "aa:bb:cc:dd:ee:ff"]))
      "from the rollup, kept after the raw log is pruned; devices without lookups left out")
  (is (= {} (lookups/first-hours *ds* []))))

(defn- asks
  "Lookups of `domain` (type A, allowed) at each of `ats`, ids from `id0`."
  [id0 domain ats]
  (map-indexed (fn [i at] (lookup (+ id0 i) (double at) domain :allowed)) ats))

(defn- retry-rows [] (q "SELECT device, minute, retried, retried_ptr FROM minute_retry_count ORDER BY device, minute"))

(deftest a-retry-is-a-third-ask-after-a-longer-wait
  (lookups/insert! *ds* zone (concat (asks 1 "backoff.example" [100 101 103 107 115])  ; waits 1, 2, 4, 8 s
                                     (asks 10 "poll.example" [100 106 112 118])         ; a steady 6 s
                                     (asks 20 "dup.example" [100 100.1 100.2 100.3])    ; one query seen four times
                                     (asks 30 "slow.example" [60 75 100])))              ; first wait 15 s: too long
  (is (= [{:device dev :minute 1 :retried 3 :retried_ptr 0}] (retry-rows))
      "the third, fourth and fifth asks of the backing-off name only")
  (testing "a name and type: the same name asked as A and AAAA is two names"
    (lookups/insert! *ds* zone (map #(assoc % :qtype "AAAA") (asks 40 "other.example" [200 201 204])))
    (is (= [[3 1]] (map (juxt :minute :retried) (rest (retry-rows)))))))

(deftest retries-come-out-the-same-whatever-order-the-lookups-arrive-in
  (let [all (vec (asks 1 "backoff.example" [100 101 103 107 115]))]
    (lookups/insert! *ds* zone (subvec all 3))            ; newest first, as Pi-hole pages them
    (is (= [] (retry-rows)) "two asks alone are no retry")
    (lookups/insert! *ds* zone (subvec all 0 3))
    (is (= [{:device dev :minute 1 :retried 3 :retried_ptr 0}] (retry-rows)))))

(deftest retries-of-ptr-lookups-are-counted-apart
  (lookups/insert! *ds* zone (map #(assoc % :qtype "PTR") (asks 1 "9.68.168.192.in-addr.arpa" [100 101 103])))
  (is (= [{:device dev :minute 1 :retried 1 :retried_ptr 1}] (retry-rows))))

(deftest reattribute-recounts-the-retries
  (lookups/insert! *ds* zone (asks 1 "backoff.example" [100 101 103 107]))
  (is (= [[dev 1 2]] (map (juxt :device :minute :retried) (retry-rows))))
  ;; The last two asks were the phone's: neither device asked three times.
  (lookups/reattribute! *ds* zone "192.168.68.102" 0 1000 (fn [_ at] (if (> at 102) "phone" dev)))
  (is (= [] (retry-rows))))

(deftest retry-minutes-read-the-retries-with-each-minute-s-lookups
  (lookups/insert! *ds* zone (concat (asks 1 "backoff.example" [100 101 103 107])
                                     (asks 10 "once.example" [110])
                                     (map #(assoc % :qtype "PTR") (asks 20 "9.68.168.192.in-addr.arpa" [130 131 133]))
                                     (map #(assoc % :device "b2:00:00:00:00:01") (asks 30 "backoff.example" [200 201 203]))))
  (is (= {dev [[1 2 5] [2 1 3]] "b2:00:00:00:00:01" [[3 1 3]]} (lookups/retry-minutes *ds* 0 10)))
  (is (= {dev [[2 1 3]]} (lookups/retry-minutes *ds* 2 3)) "[from, to)")
  (is (= {dev [[1 2 5]] "b2:00:00:00:00:01" [[3 1 3]]}
         (lookups/retry-minutes *ds* 0 10 [] {:kind :names}))
      "names only: PTR lookups and their retries taken away, a minute left with none left out")
  (is (= {dev [[1 2 5] [2 1 3] [3 1 3]]}
         (lookups/retry-minutes *ds* 0 10 [{:mac "b2:00:00:00:00:01" :device dev :from 0 :to nil}] nil))
      "a merged MAC's minutes are its device's"))

(deftest a-long-recount-reads-the-log-a-day-at-a-time
  (lookups/insert! *ds* zone (concat (asks 1 "a.example" [86397 86398 86402])      ; waits 1, 4 s, across a chunk's end
                                     (asks 10 "b.example" [400000 400001 400003])))
  (jdbc/execute! *ds* ["DELETE FROM minute_retry_count"])
  (is (= 5 (lookups/recount-retries! *ds* 0 400003)) "five days, in five chunks")
  (is (= [{:device dev :minute 1440 :retried 1 :retried_ptr 0}
          {:device dev :minute 6666 :retried 1 :retried_ptr 0}]
         (retry-rows))
      "the same counts as one pass, a chunk seeing the asks before it"))
