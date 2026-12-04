(ns whiterose.store.lookups-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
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
         (lookups/domain-counts *ds* dev 0 500 2))
      "busiest first, ties by name, cut to the limit; totals cover every domain")
  (is (= {:allowed {:domains [] :count 0 :requests 0} :blocked {:domains [] :count 0 :requests 0}}
         (lookups/domain-counts *ds* "ip:10.0.0.9" 0 500 2)))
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
