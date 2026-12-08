(ns whiterose.signal.retry-bursts-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.signal.retry-bursts :as rb]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def utc (ZoneId/of "UTC"))
(def merida (ZoneId/of "America/Merida"))   ; UTC-6

(deftest a-retry-minute-has-enough-retries-and-enough-of-its-lookups
  (is (rb/retry-minute? 5 20) "5 of 20: the least that counts")
  (is (not (rb/retry-minute? 4 4)) "too few, however large a share")
  (is (not (rb/retry-minute? 10 41)) "under a quarter of a busy minute")
  (is (rb/retry-minute? 115 193)))

(deftest bursts-merge-retry-minutes-close-together
  (testing "the minutes of the iPhone left without answers (08:20-08:25, Dec 8 2026 UTC-6)"
    (let [m0 (quot 1796739600 60)]                 ; 14:20 UTC
      (is (= [{:from 1796739600 :to 1796739960 :retried 227 :n 451}]
             (rb/bursts [[m0 115 193] [(+ m0 1) 33 70] [(+ m0 2) 30 67] [(+ m0 3) 19 45]
                         [(+ m0 4) 14 40] [(+ m0 5) 16 36] [(+ m0 6) 2 19]])))))
  (testing "up to two quiet minutes between retry minutes are one burst; three are two"
    (is (= [{:from 600 :to 840 :retried 12 :n 20}]
           (rb/bursts [[10 6 10] [11 1 30] [13 6 10]])))
    (is (= [{:from 600 :to 660 :retried 6 :n 10} {:from 840 :to 900 :retried 6 :n 10}]
           (rb/bursts [[10 6 10] [14 6 10]]))))
  (is (= [] (rb/bursts [[10 3 4] [11 9 100]])) "no retry minute, no burst")
  (is (= [] (rb/bursts []))))

(deftest a-burst-says-when-and-how-many-retries
  (let [b {:from 1796739600 :to 1796739960 :retried 227 :n 451}]
    (is (= "no answer? 08:20–08:26 · 227 retried lookups" (rb/label merida b false)))
    (is (= "no answer? Dec 8 08:20–08:26 · 227 retried lookups" (rb/label merida b true)) "dated over a week")
    (is (= "no answer? 14:20–14:26 · 1 retried lookup" (rb/label utc (assoc b :retried 1) false)))
    (is (= "1796739600|1796739960|no answer? 08:20–08:26 · 227 retried lookups;1796740200|1796740260|no answer? 08:30–08:31 · 5 retried lookups"
           (rb/encode merida [b {:from 1796740200 :to 1796740260 :retried 5 :n 5}] false)))))

(defn- asks [id0 device ats]
  (map-indexed (fn [i at] {:id (+ id0 i) :at (double at) :client-ip "192.168.68.125" :device device
                           :domain (str "n" i ".example") :qtype "A" :status "FORWARDED" :verdict :allowed})
               ats))

(defn- backoff
  "Lookups of `names` names, each asked at t, t+1, t+3 and t+7 (two
  retries each), from `t`."
  [id0 device t names]
  (for [k (range names) [j w] (map-indexed vector [0 1 3 7])]
    {:id (+ id0 (* 4 k) j) :at (double (+ t w)) :client-ip "192.168.68.125" :device device
     :domain (str "name" k ".example") :qtype "A" :status "FORWARDED" :verdict :allowed}))

(deftest for-view-reads-the-bursts-of-the-window-s-devices
  (lookups/insert! *ds* utc (concat (backoff 1 "phone" 600 4)        ; minute 10: 8 retries of 16 lookups
                                    (backoff 100 "tv" 600 4)
                                    (asks 200 "tv" (range 600 660 1))))  ; 60 more: 8 of 76
  (is (= {"phone" [{:from 600 :to 660 :retried 8 :n 16}]}
         (rb/for-view (rc) {:from 0 :to 3600} ["phone" "tv"]))
      "the TV's retries are too small a share of its minute")
  (is (= {} (rb/for-view (rc) {:from 0 :to 3600} ["tv"])) "only the cards asked for")
  (is (= {} (rb/for-view (rc) {:from 660 :to 3600} ["phone"])) "only the window's minutes"))
