(ns whiterose.store.retries-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.retries :as retries]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def dev "86:91:de:5a:d0:f5")

(defn- lookup [id at domain verdict]
  {:id id :at at :client-ip "192.168.68.102" :device dev :domain domain :qtype "A"
   :status (case verdict :blocked "GRAVITY" :allowed "FORWARDED" "UNKNOWN") :verdict verdict})

(defn- q [sql] (jdbc/execute! *ds* [sql] {:builder-fn rs/as-unqualified-lower-maps}))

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
  (is (= {dev [[1 2 5] [2 1 3]] "b2:00:00:00:00:01" [[3 1 3]]} (retries/retry-minutes (rc) 0 10)))
  (is (= {dev [[2 1 3]]} (retries/retry-minutes (rc) 2 3)) "[from, to)")
  (is (= {dev [[1 2 5]] "b2:00:00:00:00:01" [[3 1 3]]}
         (retries/retry-minutes (rc :qt {:kind :names}) 0 10))
      "names only: PTR lookups and their retries taken away, a minute left with none left out")
  (is (= {dev [[1 2 5] [2 1 3] [3 1 3]]}
         (retries/retry-minutes (rc :intervals [{:mac "b2:00:00:00:00:01" :device dev :from 0 :to nil}]) 0 10))
      "a merged MAC's minutes are its device's"))

(deftest a-long-recount-reads-the-log-a-day-at-a-time
  (lookups/insert! *ds* zone (concat (asks 1 "a.example" [86397 86398 86402])      ; waits 1, 4 s, across a chunk's end
                                     (asks 10 "b.example" [400000 400001 400003])))
  (jdbc/execute! *ds* ["DELETE FROM minute_retry_count"])
  (is (= 5 (retries/recount-retries! *ds* 0 400003)) "five days, in five chunks")
  (is (= [{:device dev :minute 1440 :retried 1 :retried_ptr 0}
          {:device dev :minute 6666 :retried 1 :retried_ptr 0}]
         (retry-rows))
      "the same counts as one pass, a chunk seeing the asks before it"))
