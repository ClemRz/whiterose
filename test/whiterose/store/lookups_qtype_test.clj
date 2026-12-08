(ns whiterose.store.lookups-qtype-test
  "The PTR counts and the query-type filter (`whiterose.view.query-types`) in
  every read that takes it."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.counts :as counts]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.merges :as merges]
            [whiterose.store.target :as target]
            [whiterose.test-db :refer [*ds* rc with-db]]
            [whiterose.view.query-types :as query-types])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def dev "86:91:de:5a:d0:f5")
(def other-dev "56:6c:6d:07:fb:fa")
(def rev "lb._dns-sd._udp.0.68.168.192.in-addr.arpa")

(def names (query-types/lookup-filter zone :names nil))
(def ptr-only (query-types/hidden-filter names))

(defn- lookup
  ([id at domain verdict] (lookup id at domain verdict (if (re-find #"arpa$" domain) "PTR" "A")))
  ([id at domain verdict qtype]
   {:id id :at at :client-ip "192.168.68.102" :device dev :domain domain :qtype qtype
    :status (case verdict :blocked "GRAVITY" :allowed "FORWARDED" "UNKNOWN") :verdict verdict}))

(defn- q [sql] (jdbc/execute! *ds* [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(defn- seed!
  "Day 0: minute 1 has a name and two PTR lookups (one blocked), minute 2
  one PTR lookup; hour 1 a name; day 1 (86400 on) one PTR lookup. A second
  device makes PTR lookups only."
  []
  (lookups/insert! *ds* zone [(lookup 1 60.0 "a.example" :allowed)
                              (lookup 2 61.0 rev :allowed)
                              (lookup 3 62.0 rev :blocked)
                              (lookup 4 130.0 rev :allowed)
                              (lookup 5 3700.0 "a.example" :allowed)
                              (lookup 6 86500.0 rev :allowed)
                              (assoc (lookup 7 70.0 rev :allowed) :device other-dev)]))

(deftest ptr-lookups-are-counted-apart
  (seed!)
  (is (= [{:device other-dev :minute 1 :allowed 1 :blocked 0 :other 0}
          {:device dev :minute 1 :allowed 1 :blocked 1 :other 0}
          {:device dev :minute 2 :allowed 1 :blocked 0 :other 0}
          {:device dev :minute 1441 :allowed 1 :blocked 0 :other 0}]
         (q "SELECT device, minute, allowed, blocked, other FROM minute_ptr_count ORDER BY minute, device")))
  (is (= [{:device other-dev :hour 0 :n 1} {:device dev :hour 0 :n 3} {:device dev :hour 24 :n 1}]
         (q "SELECT device, hour, allowed + blocked + other AS n FROM hour_ptr_count ORDER BY hour, device")))
  (is (= [{:day "1970-01-01" :device other-dev :n 1} {:day "1970-01-01" :device dev :n 3}
          {:day "1970-01-02" :device dev :n 1}]
         (q "SELECT day, device, allowed + blocked + other AS n FROM daily_domain_ptr_count ORDER BY day, device")))
  (testing "a lookup without a query type is not PTR"
    (lookups/insert! *ds* zone [(lookup 8 200.0 "x.arpa" :allowed nil)])
    (is (= 0 (:n (first (q "SELECT COUNT(*) AS n FROM minute_ptr_count WHERE minute = 3"))))))
  (testing "re-reading counts nothing twice"
    (lookups/insert! *ds* zone [(lookup 2 61.0 rev :allowed)])
    (is (= 2 (:n (first (q (str "SELECT allowed + blocked AS n FROM minute_ptr_count WHERE device = '" dev "' AND minute = 1"))))))))

(deftest a-reattribution-moves-the-ptr-counts
  (seed!)
  (lookups/reattribute! *ds* zone "192.168.68.102" 100 200 (fn [_ _] "phone"))
  (is (= [{:device "phone" :minute 2 :allowed 1}]
         (q "SELECT device, minute, allowed FROM minute_ptr_count WHERE minute = 2"))
      "the emptied minute of the old device is gone")
  (is (= #{{:device dev :n 2} {:device other-dev :n 1} {:device "phone" :n 1}}
         (set (q "SELECT device, allowed + blocked + other AS n FROM hour_ptr_count WHERE hour = 0"))))
  (is (= #{{:device dev :n 2} {:device other-dev :n 1} {:device "phone" :n 1}}
         (set (q "SELECT device, allowed + blocked + other AS n FROM daily_domain_ptr_count WHERE day = '1970-01-01'")))))

(deftest backfilling-ptr-days-counts-the-raw-log
  (seed!)
  (jdbc/execute! *ds* ["DELETE FROM daily_domain_ptr_count"])
  (is (= 2 (lookups/backfill-ptr-days! *ds* zone)) "two days read")
  (is (= [{:day "1970-01-01" :device other-dev :n 1} {:day "1970-01-01" :device dev :n 3}
          {:day "1970-01-02" :device dev :n 1}]
         (q "SELECT day, device, allowed + blocked + other AS n FROM daily_domain_ptr_count ORDER BY day, device")))
  (jdbc/execute! *ds* ["DELETE FROM lookup"])
  (is (= 0 (lookups/backfill-ptr-days! *ds* zone)) "an empty raw log reads nothing"))

(deftest names-only-bars-and-totals-leave-ptr-lookups-out
  (seed!)
  (testing "minute bars"
    (is (= [{:device dev :bar 1 :allowed 1 :blocked 0 :other 0}]
           (counts/bar-counts (rc :qt names) :tables {:from 0 :to 600 :bucket 60}))
        "minute 2 and the PTR-only device are left out, not drawn as zero")
    (is (= #{{:device dev :bar 1 :allowed 2 :blocked 1 :other 0} {:device dev :bar 2 :allowed 1 :blocked 0 :other 0}
             {:device other-dev :bar 1 :allowed 1 :blocked 0 :other 0}}
           (set (counts/bar-counts (rc) :tables {:from 0 :to 600 :bucket 60})))
        "without a filter, as before"))
  (testing "hourly and daily bars"
    (is (= #{{:device dev :bar 0 :allowed 1 :blocked 0 :other 0} {:device dev :bar 1 :allowed 1 :blocked 0 :other 0}}
           (set (counts/bar-counts (rc :qt names) :tables {:from 0 :to 86400 :bucket 3600}))))
    (is (= [{:device dev :bar 0 :allowed 2 :blocked 0 :other 0}]
           (counts/bar-counts (rc :qt names) :tables {:from 0 :to 172800 :bucket 86400 :edges [0 86400 172800]}))))
  (testing "totals, and what the filter hides"
    (is (= {dev 2} (counts/device-totals (rc :qt names) :tables 0 172800)))
    (is (= {dev 1} (counts/device-totals (rc :qt names) :tables 0 600)) "from minutes")
    (is (= {dev 4 other-dev 1} (counts/device-totals (rc :qt ptr-only) :tables 0 172800)))
    (is (= {dev 6 other-dev 1} (counts/device-totals (rc) :tables 0 172800)))))

(deftest names-only-starts-when-ptr-lookups-are-told-apart
  (seed!)
  (let [late (query-types/lookup-filter zone :names 3600)]
    (is (= [{:device dev :bar 1 :allowed 1 :blocked 0 :other 0}]
           (counts/bar-counts (rc :qt late) :tables {:from 0 :to 7200 :bucket 3600}))
        "the hour before is not counted, rather than counted with its PTR lookups")
    (is (= {dev 1} (counts/device-totals (rc :qt late) :tables 0 7200)))
    (is (= {dev [[1 1]]} (counts/hour-totals (rc :qt late) [dev] 0 10 1)))
    (is (= [] (counts/minute-histogram (rc :qt late) :tables 0 600)))))

(deftest names-only-histograms-and-hours
  (seed!)
  (is (= #{{:device dev :n 1 :minutes 2 :first_minute 1}}
         (set (counts/minute-histogram (rc :qt names) :tables 0 7200)))
      "minute 1 has one name left, minute 2 none; hour 1 one")
  (is (= {dev [[0 1] [1 1]]} (counts/hour-totals (rc :qt names) [dev other-dev] 0 10 1))
      "the PTR-only device has no hour left")
  (is (= {dev [[0 4] [1 1]] other-dev [[0 1]]} (counts/hour-totals (rc) [dev other-dev] 0 10 1))))

(deftest names-only-applies-to-merged-devices
  (seed!)
  (jdbc/execute! *ds* ["INSERT INTO device (mac, first_seen, last_seen) VALUES (?, 0, 0), (?, 0, 0)" dev other-dev])
  (merges/record! *ds* {:mac other-dev :into dev :from 0.0 :now 1.0})
  (let [merged (merges/intervals *ds* zone)]
    (is (= {dev 2} (counts/device-totals (rc :intervals merged :qt names) :tables 0 172800)))
    (is (= {dev 5} (counts/device-totals (rc :intervals merged :qt ptr-only) :tables 0 172800)))
    (is (= #{{:device dev :n 1 :minutes 2 :first_minute 1}}
           (set (counts/minute-histogram (rc :intervals merged :qt names) :tables 0 7200))))
    (is (= {dev [[0 1] [1 1]]} (counts/hour-totals (rc :intervals merged :qt names) [dev] 0 10 1)))))

(deftest names-only-domain-lists
  (seed!)
  (let [split {:days ["1970-01-01"] :spans [[86400 90000]]}]
    (is (= {:allowed {:domains [{:domain "a.example" :count 2}] :count 1 :requests 2}
            :blocked {:domains [] :count 0 :requests 0}}
           (counts/domain-counts (rc :qt names) dev split 10))
        "from the daily counts and the raw log alike")
    (is (= 2 (get-in (counts/domain-counts (rc) dev split 10) [:allowed :count])) "without a filter, they are listed"))
  (testing "days before PTR lookups are told apart are left out"
    (is (= 0 (get-in (counts/domain-counts (rc :qt (query-types/lookup-filter zone :names 86400))
                                            dev {:days ["1970-01-01"] :spans []} 10)
                     [:allowed :count])))))

(deftest names-only-first-sightings
  (seed!)
  (let [opts {:day-from "1970-01-01" :day-to "1970-01-02" :since 0}]
    (is (= #{rev "a.example"} (set (map :domain (counts/first-domains (rc) opts)))))
    (is (= [{:device dev :domain "a.example" :first_at 60.0 :day_allowed 2 :day_blocked 0}]
           (map #(select-keys % [:device :domain :first_at :day_allowed :day_blocked])
                (counts/first-domains (rc :qt names) opts)))
        "a domain of PTR lookups only is no first sighting")
    (is (= [] (counts/first-domains (rc :qt (query-types/lookup-filter zone :names 172800)) opts))
        "no day of the window is told apart")))

(deftest names-only-pivots-read-the-query-type-of-each-lookup
  (seed!)
  (let [t {:domain rev}]
    (is (= {} (counts/device-totals (rc :qt names) t 0 172800)))
    (is (= {dev 4 other-dev 1} (counts/device-totals (rc :qt ptr-only) t 0 172800)))
    (is (= [] (counts/bar-counts (rc :qt names) t {:from 0 :to 600 :bucket 60})))
    (is (= [] (counts/minute-histogram (rc :qt names) t 0 600)))
    (is (= {} (target/day-totals (rc :qt names) t ["1970-01-01"])))
    (is (= {} (target/day-span (rc :qt names) t [dev])))
    (is (= {} (target/seen-at (rc :qt names) t :first [[dev 0 172800]]))))
  (let [t {:domain "a.example"}]
    (is (= {dev 2} (target/day-totals (rc :qt names) t ["1970-01-01"])))
    (is (= {dev {:first-day "1970-01-01" :last-day "1970-01-01"}} (target/day-span (rc :qt names) t [dev])))
    (is (= {dev 60.0} (target/seen-at (rc :qt names) t :first [[dev 0 172800]])))))
