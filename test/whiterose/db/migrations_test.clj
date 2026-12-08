(ns whiterose.db.migrations-test
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.db.connection :as connection]
            [whiterose.db.migrations :as migrations])
  (:import (java.io File)
           (java.time ZoneId)))

(def utc (ZoneId/of "UTC"))

(defn- blank-ds []
  (let [f (File/createTempFile "whiterose-migrations" ".db")]
    (.deleteOnExit f)
    (connection/datasource (.getPath f))))

(deftest the-hourly-rollup-is-backfilled-from-the-minutes
  (let [ds (blank-ds)]
    (with-redefs [migrations/migrations (vec (take 5 migrations/migrations))]
      (is (= [1 2 3 4 5] (migrations/migrate! ds utc))))
    (jdbc/execute! ds ["INSERT INTO minute_count (device, minute, allowed, blocked, other)
                        VALUES ('a', 0, 1, 2, 0), ('a', 59, 3, 0, 1), ('a', 60, 1, 0, 0), ('b', 61, 0, 0, 4)"])
    (is (= [6 7 8 9] (migrations/migrate! ds utc)))
    (is (= [{:device "a" :hour 0 :allowed 4 :blocked 2 :other 1}
            {:device "a" :hour 1 :allowed 1 :blocked 0 :other 0}
            {:device "b" :hour 1 :allowed 0 :blocked 0 :other 4}]
           (jdbc/execute! ds ["SELECT device, hour, allowed, blocked, other FROM hour_count ORDER BY device, hour"]
                          {:builder-fn rs/as-unqualified-lower-maps})))
    (is (= [] (migrations/migrate! ds utc)) "applied once")))

(defn- rows [ds sql] (jdbc/execute! ds [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(defn- lookup-row! [ds id at device domain-id qtype verdict]
  (jdbc/execute! ds ["INSERT INTO lookup (id, at, client_ip, device, domain_id, qtype, status, verdict)
                      VALUES (?, ?, '10.0.0.2', ?, ?, ?, 'FORWARDED', ?)" id at device domain-id qtype verdict]))

(deftest ptr-counts-are-backfilled-from-the-raw-log-by-local-day
  (let [ds     (blank-ds)
        merida (ZoneId/of "America/Merida")]       ; UTC-6
    (with-redefs [migrations/migrations (vec (take 7 migrations/migrations))]
      (migrations/migrate! ds merida))
    (jdbc/execute! ds ["INSERT INTO domain (id, name) VALUES (1, '1.0.0.10.in-addr.arpa'), (2, 'a.example')"])
    ;; 1796200000 = Dec 2 08:26:40 UTC (02:26 in Merida); 1796185000 = Dec 2 04:16 UTC (Dec 1 22:16 in Merida)
    (lookup-row! ds 1 1796200000.5 "a" 1 "PTR" "allowed")
    (lookup-row! ds 2 1796200010.0 "a" 1 "PTR" "blocked")
    (lookup-row! ds 3 1796185000.0 "a" 1 "PTR" "allowed")
    (lookup-row! ds 4 1796200020.0 "a" 2 "A" "allowed")
    (lookup-row! ds 5 1796200030.0 "b" 2 nil "other")
    (jdbc/execute! ds ["INSERT INTO minute_count (device, minute, allowed, blocked, other)
                        VALUES ('a', 29936666, 3, 1, 0), ('a', 29936416, 1, 0, 0), ('b', 29936667, 0, 0, 1)"])
    (is (= [8 9] (migrations/migrate! ds merida)))
    (is (= [{:device "a" :minute 29936416 :allowed 1 :blocked 0 :other 0}
            {:device "a" :minute 29936666 :allowed 1 :blocked 1 :other 0}]
           (rows ds "SELECT device, minute, allowed, blocked, other FROM minute_ptr_count ORDER BY minute")))
    (is (= [{:device "a" :hour 498940 :allowed 1 :blocked 0 :other 0}
            {:device "a" :hour 498944 :allowed 1 :blocked 1 :other 0}]
           (rows ds "SELECT device, hour, allowed, blocked, other FROM hour_ptr_count ORDER BY hour")))
    (is (= [{:day "2026-12-01" :device "a" :domain_id 1 :allowed 1 :blocked 0 :other 0}
            {:day "2026-12-02" :device "a" :domain_id 1 :allowed 1 :blocked 1 :other 0}]
           (rows ds "SELECT day, device, domain_id, allowed, blocked, other FROM daily_domain_ptr_count ORDER BY day"))
        "days are local: the same UTC day splits in Merida")
    (is (= [{:value "0"}] (rows ds "SELECT value FROM ingest_state WHERE key = 'ptr-counted-from'"))
        "the raw log reaches back to the first count: every lookup is told apart")))

(deftest ptr-counts-begin-where-the-raw-log-does
  (testing "lookups pruned before the upgrade cannot be told apart"
    (let [ds (blank-ds)]
      (with-redefs [migrations/migrations (vec (take 7 migrations/migrations))]
        (migrations/migrate! ds utc))
      (jdbc/execute! ds ["INSERT INTO domain (id, name) VALUES (1, 'a.example')"])
      (jdbc/execute! ds ["INSERT INTO minute_count (device, minute, allowed, blocked, other) VALUES ('a', 10, 1, 0, 0)"])
      (lookup-row! ds 1 6000.5 "a" 1 "A" "allowed")
      (migrations/migrate! ds utc)
      (is (= [{:value "6000.5"}] (rows ds "SELECT value FROM ingest_state WHERE key = 'ptr-counted-from'")))))
  (testing "nothing left in the raw log: from after the last count"
    (let [ds (blank-ds)]
      (with-redefs [migrations/migrations (vec (take 7 migrations/migrations))]
        (migrations/migrate! ds utc))
      (jdbc/execute! ds ["INSERT INTO minute_count (device, minute, allowed, blocked, other) VALUES ('a', 10, 1, 0, 0)"])
      (migrations/migrate! ds utc)
      (is (= [{:value "660"}] (rows ds "SELECT value FROM ingest_state WHERE key = 'ptr-counted-from'")))
      (is (= [] (rows ds "SELECT * FROM daily_domain_ptr_count")))))
  (testing "a new database counts from the start"
    (let [ds (blank-ds)]
      (migrations/migrate! ds utc)
      (is (= [{:value "0"}] (rows ds "SELECT value FROM ingest_state WHERE key = 'ptr-counted-from'"))))))

(deftest retries-are-backfilled-from-the-raw-log
  (let [ds (blank-ds)]
    (with-redefs [migrations/migrations (vec (take 8 migrations/migrations))]
      (migrations/migrate! ds utc))
    (jdbc/execute! ds ["INSERT INTO domain (id, name) VALUES (1, 'a.example')"])
    ;; Asked after waits of 1, 2 and 4 s, across midnight UTC (86400), so two days are read.
    (doseq [[id at] [[1 86397.0] [2 86398.0] [3 86400.0] [4 86404.0]]]
      (lookup-row! ds id at "a" 1 "A" "allowed"))
    (is (= [9] (migrations/migrate! ds utc)))
    (is (= [{:device "a" :minute 1440 :retried 2 :retried_ptr 0}]
           (rows ds "SELECT device, minute, retried, retried_ptr FROM minute_retry_count"))
        "a day's retries see the asks of the day before")))
