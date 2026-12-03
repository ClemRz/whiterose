(ns whiterose.device-series-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.device-series :as ds]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :as test-db]
            [whiterose.view-range :as vr])
  (:import (java.time ZoneId)))

(deftest zooming-keeps-the-cards-and-their-order
  (let [db   (test-db/fresh-ds)
        zone (ZoneId/of "UTC")
        now  1796235000
        day  (vr/view {"day" "2026-12-01"} zone now)
        from (:from day)
        lk   (fn [id at device] {:id id :at (double at) :client-ip "10.0.0.1" :device device :domain "x.example"
                                 :qtype "A" :status "FORWARDED" :verdict :allowed})]
    ;; "busy": 3 lookups early in the day; "quiet": 1 lookup at noon.
    (lookups/insert! db zone [(lk 1 (+ from 60) "busy") (lk 2 (+ from 120) "busy") (lk 3 (+ from 180) "busy")
                              (lk 4 (+ from 43200) "quiet")])
    (let [noon (vr/view {"day" "2026-12-01" "from" (str (+ from 42000)) "to" (str (+ from 44400))} zone now)
          s    (ds/series db noon)]
      (is (:zoomed? noon))
      (is (= ["busy" "quiet"] (mapv :key s)) "the day's order, although only 'quiet' is active at noon")
      (is (= [0 1] (mapv :total s)) "totals are for the zoomed window")
      (is (= [0 1] (mapv :allowed s))))))

(deftest bucket-rows-sums-minutes-into-bars
  (let [rows [{:device "a" :minute 1 :allowed 2 :blocked 1 :other 0}
              {:device "a" :minute 2 :allowed 1 :blocked 0 :other 0}
              {:device "a" :minute 3 :allowed 5 :blocked 0 :other 1}
              {:device "b" :minute 9 :allowed 1 :blocked 0 :other 0}]]   ; outside the window
    (is (= {"a" {:blocked [1 0] :allowed [3 5] :other [0 1]}}
           (ds/bucket-rows rows {:from 60 :bucket 120 :bars 2})))))

(deftest totals-of-a-device
  (is (= {:counts [4 6] :peak 6 :total 10 :blocked 1 :allowed 8 :other 1}
         (ds/totals {:blocked [1 0] :allowed [3 5] :other [0 1]}))))

(deftest order-comes-from-the-base-window
  (is (= ["busy" "quiet" "a-new" "z-new"]
         (ds/device-order {"quiet" 5 "busy" 100} ["z-new" "quiet" "a-new"]))
      "base totals first, busiest first; devices only in the zoom after, sorted")
  (is (= ["a" "b"] (ds/device-order {"b" 7 "a" 7} [])) "ties by key"))

(deftest labels
  (is (= {:name "MacBookPro" :named? true} (ds/device-label "86:91:de:5a:d0:f5" {:name "MacBookPro"})))
  (is (= {:name "HP Inc. ·f5:19:d9" :named? false} (ds/device-label "24:6a:0e:f5:19:d9" {:vendor "HP Inc."})))
  (is (= {:name "Private MAC ·0b:bb:04" :named? false} (ds/device-label "06:f5:eb:0b:bb:04" {})))
  (is (= {:name "Unknown device (10.0.0.9)" :named? false} (ds/device-label "ip:10.0.0.9" nil)))
  (is (= "Pi-hole itself (localhost)" (:name (ds/device-label "00:00:00:00:00:00" nil)))))

(deftest shared-nicknames-end-with-their-short-mac
  (let [ls (ds/device-labels ["aa:bb:cc:11:22:33" "aa:bb:cc:44:55:66" "aa:bb:cc:77:88:99" "ip:10.0.0.9"
                              "24:6a:0e:f5:19:d9"]
                             {"aa:bb:cc:11:22:33" {:name "iPhone"}
                              "aa:bb:cc:44:55:66" {:name "iPhone"}
                              "aa:bb:cc:77:88:99" {:name "iPad"}
                              "24:6a:0e:f5:19:d9" {:vendor "HP Inc."}})]
    (is (= {:name "iPhone ·11:22:33" :named? true} (ls "aa:bb:cc:11:22:33")))
    (is (= {:name "iPhone ·44:55:66" :named? true} (ls "aa:bb:cc:44:55:66")))
    (is (= {:name "iPad" :named? true} (ls "aa:bb:cc:77:88:99")) "a unique nickname is left alone")
    (is (= "HP Inc. ·f5:19:d9" (:name (ls "24:6a:0e:f5:19:d9"))))
    (is (= "Unknown device (10.0.0.9)" (:name (ls "ip:10.0.0.9"))))))

(deftest the-text-filter-matches-name-mac-vendor-and-ip
  (let [d {:name "Kid's iPhone" :mac "aa:bb:cc:11:22:33" :vendor "Apple, Inc." :ips ["192.168.68.102"]}]
    (is (= "kid's iphone aa:bb:cc:11:22:33 apple, inc. 192.168.68.102" (ds/search-text d)))
    (is (ds/matches-query? nil d))
    (is (ds/matches-query? "IPHONE" d) "ignores case")
    (is (ds/matches-query? "11:22" d))
    (is (ds/matches-query? "68.102" d))
    (is (ds/matches-query? "apple" d))
    (is (not (ds/matches-query? "android" d)))))

(deftest minute-stats-find-the-busiest-and-the-usual-minute
  (is (= {"a" {:peak 9 :peak-at 120 :busy 4 :p90 9}
          "b" {:peak 0 :peak-at 300 :busy 0 :p90 0}}
         (ds/minute-stats [{:device "a" :minute 1 :allowed 2 :blocked 1 :other 0}
                           {:device "a" :minute 2 :allowed 8 :blocked 1 :other 0}
                           {:device "a" :minute 3 :allowed 1 :blocked 0 :other 0}
                           {:device "a" :minute 4 :allowed 9 :blocked 0 :other 0}
                           {:device "b" :minute 5 :allowed 0 :blocked 0 :other 0}])))
  (is (= 9 (:p90 (get (ds/minute-stats (for [m (range 10)] {:device "a" :minute m :allowed (inc m)})) "a")))
      "nearest rank: the 9th of 10"))
