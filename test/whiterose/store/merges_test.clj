(ns whiterose.store.merges-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.store.counts :as counts]
            [whiterose.store.devices :as devices]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.merges :as merges]
            [whiterose.store.target :as target]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def phone "56:6c:6d:07:fb:fa")       ; the phone's address until it rotated
(def rotated "b2:27:2e:8d:ce:7a")     ; its new private address
(def tv "aa:bb:cc:00:11:22")
(def h 3600)
(def day 86400)

(def ^:private ids (atom 0))

(defn- look!
  ([device at domain] (look! device at domain :allowed))
  ([device at domain verdict]
   (lookups/insert! *ds* zone [{:id (swap! ids inc) :at (double at) :client-ip "192.168.68.10" :device device
                                :domain domain :qtype "A" :status "FORWARDED" :verdict verdict}])))

(defn- seen! [& macs]
  (doseq [m macs] (devices/seen! *ds* {:mac m :vendor nil :at 10})))

(defn- merge! [mac into from]
  (merges/record! *ds* {:mac mac :into into :from from :now 1e9}))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- intervals [] (merges/intervals *ds* zone))

(deftest a-merge-is-recorded-and-undone-by-closing-it
  (seen! phone rotated tv)
  (merge! rotated phone (* 2 day))
  (is (= [{:mac rotated :device phone :from (* 2.0 day) :to nil :from-day "1970-01-03" :to-day nil}]
         (intervals)))
  (testing "undone from a time: the merge ends there"
    (is (= {:mac rotated :into phone :from (* 2.0 day) :to (* 3.0 day)}
           (select-keys (merges/close! *ds* rotated (* 3 day)) [:mac :into :from :to])))
    (is (= [{:mac rotated :device phone :from (* 2.0 day) :to (* 3.0 day) :from-day "1970-01-03" :to-day "1970-01-03"}]
           (intervals))
        "a merge ending at midnight touches the day before only"))
  (is (= :merge/none (error-type #(merges/close! *ds* rotated nil))) "nothing open to undo")
  (testing "merged again later, then undone whole: as if never merged"
    (merge! rotated phone (* 4 day))
    (is (= (* 4.0 day) (:to (merges/close! *ds* rotated nil))))
    (is (= 1 (count (intervals))) "only the first merge applies")
    (merge! rotated phone (* 5 day))
    (is (= (* 5.0 day) (:to (merges/close! *ds* rotated (* 1 day)))) "a time before its start undoes it whole"))
  (is (= 3 (count (merges/all *ds*))) "undone merges are kept: facts are closed, never deleted"))

(deftest a-bad-merge-is-refused
  (seen! phone rotated tv)
  (is (= :merge/same (error-type #(merge! phone phone 0))))
  (is (= :merge/unknown-device (error-type #(merge! "02:00:00:00:00:01" phone 0))))
  (is (= :merge/unknown-device (error-type #(merge! rotated "02:00:00:00:00:01" 0))))
  (merge! rotated phone 100)
  (is (= :merge/overlap (error-type #(merge! rotated tv 200))) "already merged then")
  (is (= :merge/overlap (error-type #(merge! rotated tv 50))) "an open merge from a later time overlaps too")
  (is (= :merge/cycle (error-type #(merge! phone rotated 0))) "the phone cannot be part of its own address")
  (merges/close! *ds* rotated 300)
  (is (= :merge/overlap (error-type #(merge! rotated tv 299))))
  (is (some? (merge! rotated tv 300)) "after its end, the MAC may be another device's")
  (is (= 2 (count (intervals)))))

(deftest the-device-of-a-row-is-plain-sql
  (is (= ["device" []] (merges/device-sql [] "device" {:t "at" :len 0})) "no merge: the column itself")
  (let [ivs [{:mac rotated :device phone :from 120 :to nil :from-day "1970-01-01" :to-day nil}]]
    (is (= ["CASE WHEN device = ? AND at >= ? THEN ? ELSE device END" [rotated 120 phone]]
           (merges/device-sql ivs "device" {:t "at" :len 0})))
    (is (= ["CASE WHEN device = ? AND minute * 60 > ? THEN ? ELSE device END" [rotated 60 phone]]
           (merges/device-sql ivs "device" {:t "minute * 60" :len 60}))
        "a minute is the merged device's when the merge covers part of it")
    (is (= ["CASE WHEN c.device = ? AND c.day >= ? THEN ? ELSE c.device END" [rotated "1970-01-01" phone]]
           (merges/device-sql ivs "c.device" {:day "c.day"})))
    (is (= ["device = ?" [tv]] (merges/match-sql ivs "device" {:t "at" :len 0} {:value tv}))
        "a device no merge involves reads its own rows only")
    (is (= ["l.device IN (?,?) AND CASE WHEN l.device = ? AND l.at >= ? THEN ? ELSE l.device END = ?"
            [phone rotated rotated 120 phone phone]]
           (merges/match-sql ivs "l.device" {:t "l.at" :len 0} {:value phone})))
    (is (= ["e.device IN (w.device,?) AND CASE WHEN e.device = ? AND e.day >= ? THEN ? ELSE e.device END = w.device"
            [rotated rotated "1970-01-01" phone]]
           (merges/match-sql ivs "e.device" {:day "e.day"} {:col "w.device"})))
    (is (= #{phone rotated tv} (merges/macs-of ivs [phone tv])))))

(defn- rotation!
  "The phone looks up a.example at 00:10 and 01:30 on day 0; it rotates to a
  private address that looks up b.example at 02:30 and 02:30:30 and a.example
  at 03:00, merged into the phone from 02:00; the TV looks up c.example at
  02:30."
  []
  (seen! phone rotated tv)
  (look! phone 600 "a.example")
  (look! phone 5400 "a.example" :blocked)
  (look! rotated 9000 "b.example")
  (look! rotated 9030 "b.example")
  (look! rotated 10800 "a.example")
  (look! tv 9000 "c.example")
  (merge! rotated phone (* 2 h)))

(deftest counts-combine-a-merged-device-s-macs
  (rotation!)
  (let [ivs (intervals)]
    (testing "without merges, two devices"
      (is (= {phone 2 rotated 3 tv 1} (counts/device-totals (rc) :tables 0 day))))
    (testing "totals, from hours or minutes"
      (is (= {phone 5 tv 1} (counts/device-totals (rc :intervals ivs) :tables 0 day)))
      (is (= {phone 5 tv 1} (counts/device-totals (rc :intervals ivs) :tables 0 (- day 60)))))
    (testing "bars"
      (is (= #{{:device phone :bar 0 :allowed 4 :blocked 1 :other 0}
               {:device tv :bar 0 :allowed 1 :blocked 0 :other 0}}
             (set (counts/bar-counts (rc :intervals ivs) :tables {:from 0 :to day :bucket day}))))
      (is (= #{{:device phone :bar 0 :allowed 1 :blocked 0 :other 0}
               {:device phone :bar 1 :allowed 0 :blocked 1 :other 0}
               {:device phone :bar 2 :allowed 2 :blocked 0 :other 0}
               {:device phone :bar 3 :allowed 1 :blocked 0 :other 0}
               {:device tv :bar 2 :allowed 1 :blocked 0 :other 0}}
             (set (counts/bar-counts (rc :intervals ivs) :tables {:from 0 :to (* 4 h) :bucket h})))))
    (testing "the minute histogram adds the MACs' minutes up"
      (is (= #{{:device phone :n 1 :minutes 3 :first_minute 10}
               {:device phone :n 2 :minutes 1 :first_minute 150}
               {:device tv :n 1 :minutes 1 :first_minute 150}}
             (set (counts/minute-histogram (rc :intervals ivs) :tables 0 day)))))
    (testing "hours, and the first of them"
      (is (= {phone [[0 1] [1 1] [2 2] [3 1]]} (counts/hour-totals (rc :intervals ivs) [phone] 0 24 1)))
      (is (= {phone [[2 2]]} (counts/hour-totals (rc :intervals ivs) [phone] 0 24 2)) "the minimum applies to the sum")
      (is (= {} (counts/hour-totals (rc :intervals ivs) [rotated] 0 24 1)) "the merged MAC is no device of its own")
      (is (= {phone 0 tv 2} (counts/first-hours (rc :intervals ivs) [phone rotated tv]))))
    (testing "addresses and the latest lookup"
      (is (= {phone #{"192.168.68.10"} tv #{"192.168.68.10"}} (lookups/devices-ips (rc :intervals ivs) 0 day)))
      (is (= {phone 10800} (counts/last-lookup-at (rc :intervals ivs) [phone]))))))

(deftest a-merge-applies-from-its-start-only
  (seen! phone rotated)
  (look! rotated 100 "early.example")           ; before the merge: still its own device
  (look! rotated (* 3 h) "late.example")
  (merge! rotated phone (* 2 h))
  (let [ivs (intervals)]
    (is (= {rotated 1 phone 1} (counts/device-totals (rc :intervals ivs) :tables 0 day)) "from hours")
    (is (= #{{:device rotated :bar 0 :allowed 1 :blocked 0 :other 0}
             {:device phone :bar 0 :allowed 1 :blocked 0 :other 0}}
           (set (counts/bar-counts (rc :intervals ivs) :tables {:from 0 :to day :bucket day}))))
    (is (= {:allowed {:domains [{:domain "late.example" :count 1}] :count 1 :requests 1}
            :blocked {:domains [] :count 0 :requests 0}}
           (counts/domain-counts (rc :intervals ivs) phone {:spans [[0 day]] :days []} 10)))
    (is (= {:allowed {:domains [{:domain "early.example" :count 1}] :count 1 :requests 1}
            :blocked {:domains [] :count 0 :requests 0}}
           (counts/domain-counts (rc :intervals ivs) rotated {:spans [[0 day]] :days []} 10)))
    (testing "the day the merge starts is the merged device's in the daily counts"
      (is (= {:allowed {:domains [{:domain "early.example" :count 1} {:domain "late.example" :count 1}]
                        :count 2 :requests 2}
              :blocked {:domains [] :count 0 :requests 0}}
             (counts/domain-counts (rc :intervals ivs) phone {:spans [] :days ["1970-01-01"]} 10))))
    (testing "undone, each MAC is its own device again"
      (merges/close! *ds* rotated nil)
      (is (= {rotated 2} (counts/device-totals (rc :intervals (intervals)) :tables 0 day))))))

(deftest a-domain-a-device-looked-up-under-its-old-address-is-not-new
  (seen! phone rotated)
  (look! phone 600 "a.example")
  (look! rotated (+ day 600) "a.example")
  (look! rotated (+ day 700) "b.example")
  (merge! rotated phone day)
  (let [ivs   (intervals)
        rows #(counts/first-domains (rc :intervals %2) {:day-from "1970-01-02" :day-to "1970-01-02" :since day :device %1})]
    (is (= #{[rotated "a.example"] [rotated "b.example"]} (set (map (juxt :device :domain) (rows nil []))))
        "unmerged, both are the new address's first")
    (is (= [[phone "b.example" (+ day 700.0) 1]]
           (map (juxt :device :domain :first_at :day_allowed) (rows nil ivs))))
    (is (= ["b.example"] (map :domain (rows phone ivs))) "one device's")
    (is (= [] (rows rotated ivs)))))

(deftest a-company-reached-under-the-old-address-was-reached-before
  (seen! phone rotated)
  (with-redefs [trackerdb/min-domains 1]
    (trackerdb/import! *ds* {"categories"    {"ads" {"name" "Ads"}}
                             "organizations" {"google" {"name" "Google"}}
                             "patterns"      {"dc" {"name" "DC" "category" "ads" "organization" "google"}}
                             "domains"       {"doubleclick.net" "dc"}}
                       "file:test" 1))
  (look! phone 600 "doubleclick.net")
  (domain-companies/refresh! *ds*)
  (merge! rotated phone day)
  (is (= #{} (domain-companies/reached-before (rc) [[phone "google"] [rotated "google"]] "1970-01-01")))
  (is (= #{[phone "google"]}
         (domain-companies/reached-before (rc :intervals (intervals)) [[phone "google"] [rotated "google"]] "1970-01-02"))))

(deftest a-pivot-counts-a-merged-device-once
  (rotation!)
  (let [ivs (intervals) t {:domain "a.example"}]
    (is (= {phone 3} (counts/device-totals (rc :intervals ivs) t 0 day)))
    (is (= {phone 3} (target/day-totals (rc :intervals ivs) t ["1970-01-01"])))
    (is (= #{{:device phone :bar 0 :allowed 2 :blocked 1 :other 0}}
           (set (counts/bar-counts (rc :intervals ivs) t {:from 0 :to day :bucket day}))))
    (is (= #{{:device phone :n 1 :minutes 3 :first_minute 10}}
           (set (counts/minute-histogram (rc :intervals ivs) t 0 day))))
    (is (= {phone {:first-day "1970-01-01" :last-day "1970-01-01"}} (target/day-span (rc :intervals ivs) t [phone])))
    (is (= {phone 10800.0} (target/seen-at (rc :intervals ivs) t :last [[phone 0 day]])) "the rotated address's lookup")
    (is (= {phone 600.0} (target/seen-at (rc :intervals ivs) t :first [[phone 0 day]])))))

(deftest reads-stay-on-the-indexes
  (rotation!)
  (let [ivs   (intervals)
        plan (fn [sql & ps] (->> (jdbc/execute! *ds* (into [(str "EXPLAIN QUERY PLAN " sql)] ps))
                                 (map :detail)
                                 (apply str)))
        [m mps] (merges/match-sql ivs "e.device" {:day "e.day"} {:col "w.device"})]
    (is (re-find #"daily_domain_count_device_domain \(device=\? AND domain_id=\? AND day<\?\)"
                 (apply plan (str "WITH w (device) AS (VALUES (?))
                                   SELECT 1 FROM w WHERE EXISTS (
                                     SELECT 1 FROM daily_domain_count e INDEXED BY daily_domain_count_device_domain
                                     WHERE " m " AND e.domain_id = ? AND e.day < ?)")
                        (concat [phone] mps [1 "1970-01-02"])))
        "a merged device's MACs are each read along the index")))
