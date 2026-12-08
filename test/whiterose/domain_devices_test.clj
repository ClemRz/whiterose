(ns whiterose.domain-devices-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.domain-devices :as dd]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* rc with-db]]
            [whiterose.view-range :as vr])
  (:import (java.time LocalDate ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def phone "86:91:de:5a:d0:f5")
(def tv "aa:bb:cc:00:11:22")
(def h 3600)

(defn- day [s] (.toEpochSecond (.atStartOfDay (LocalDate/parse s) zone)))

(def nov20 (day "2026-11-20"))
(def dec1 (day "2026-12-01"))
(def dec2 (day "2026-12-02"))
(def now (+ dec2 (* 12 h)))

(def ^:private ids (atom 0))

(defn- look! [device at domain verdict]
  (lookups/insert! *ds* zone [{:id (swap! ids inc) :at (double at) :client-ip "192.168.68.10" :device device
                               :domain domain :qtype "A" :status "FORWARDED" :verdict verdict}]))

(def trackers
  {"categories"    {"social" {"name" "Social"}}
   "organizations" {"meta" {"name" "Meta"} "google" {"name" "Google"}}
   "patterns"      {"facebook"    {"name" "Facebook" "category" "social" "organization" "meta"}
                    "doubleclick" {"name" "DoubleClick" "category" "social" "organization" "google"}}
   "domains"       {"facebook.net" "facebook" "doubleclick.net" "doubleclick"}})

(defn- seed!
  "The phone looks up graph.facebook.net on Nov 20 (pruned since) and twice on
  Dec 1; the TV reaches facebook.net once on Dec 1; the phone doubleclick.net."
  []
  (with-redefs [trackerdb/min-domains 1] (trackerdb/import! *ds* trackers "file:test" 1000))
  (look! phone (+ nov20 (* 9 h)) "graph.facebook.net" :allowed)
  (look! phone (+ dec1 (* 10 h) 5) "graph.facebook.net" :allowed)
  (look! phone (+ dec1 (* 12 h) 30) "graph.facebook.net" :blocked)
  (look! tv (+ dec1 (* 11 h)) "facebook.net" :allowed)
  (look! phone (+ dec1 (* 11 h)) "doubleclick.net" :blocked)
  (domain-companies/refresh! *ds*)
  (lookups/prune! *ds* dec1))

(def records {:lookups-from (- nov20 (* 30 86400))})

(defn- view [params] (vr/view params zone now))

(deftest pruned-days-are-whole-days-of-the-window-before-the-raw-log
  (is (= ["2026-11-20"] (dd/pruned-days zone nov20 (+ nov20 86400) dec1)))
  (is (= [] (dd/pruned-days zone nov20 (+ nov20 86400) nov20)) "the raw log starts with the day")
  (is (= ["2026-11-20"] (dd/pruned-days zone nov20 (+ nov20 86400) (+ nov20 60))) "a day partly pruned")
  (is (= [] (dd/pruned-days zone (+ nov20 h) (+ nov20 h 86400) dec1)) "no whole day in a dragged window")
  (is (= ["2026-11-20"] (dd/pruned-days zone nov20 (+ nov20 86400) nil)) "an empty raw log"))

(deftest a-sighting-is-to-the-minute-while-the-raw-log-has-it
  (is (= {:at (double (+ dec1 100)) :exact? true} (dd/sighting zone "2026-12-01" (+ dec1 100))))
  (is (= {:at (double dec1) :exact? false} (dd/sighting zone "2026-12-01" nil)) "else the start of its day"))

(deftest reach-says-since-records-began-in-their-first-day
  (let [spans {phone {:first-day "2026-11-20" :last-day "2026-12-01"}}
        r     (dd/reach zone spans {} {phone (+ dec1 5.0)} nov20)]
    (is (= {:first {:at (double nov20) :exact? false} :last {:at (+ dec1 5.0) :exact? true} :since-records? true}
           (get r phone))))
  (is (false? (:since-records? (get (dd/reach zone {phone {:first-day "2026-12-01" :last-day "2026-12-01"}} {} {} nov20)
                                    phone))))
  (is (false? (:since-records? (get (dd/reach zone {phone {:first-day "2026-12-01" :last-day "2026-12-01"}} {} {} nil)
                                    phone)))
      "no records: nothing to begin"))

(deftest no-pivot-no-work
  (seed!)
  (is (nil? (dd/for-view (rc :zone zone :records records) (view {"day" "2026-12-01"})))))

(deftest a-domain-lists-the-devices-that-looked-it-up-and-since-when
  (seed!)
  (let [p (dd/for-view (rc :zone zone :records records) (view {"day" "2026-12-01" "domain" "graph.facebook.net"}))]
    (is (= {:domain "graph.facebook.net"} (:target p)))
    (is (= ["graph.facebook.net" true] [(:name p) (:known? p)]))
    (is (= {phone 2} (get-in p [:counts :base-totals])) "the TV never looked it up")
    (is (= #{[phone 600 1 0 0] [phone 720 0 1 0]}
           (set (map (juxt :device :bar :allowed :blocked :other) (get-in p [:counts :rows]))))
        "its own lookups only, by one-minute bar (10:00 and 12:00) and verdict")
    (is (= #{{:device phone :n 1 :minutes 2 :first_minute (quot (+ dec1 (* 10 h)) 60)}}
           (set (get-in p [:counts :histogram])))
        "two minutes of one lookup each, the first at 10:00")
    (is (= {:first {:at (double nov20) :exact? false} :last {:at (+ dec1 (* 12 h) 30.0) :exact? true}
            :since-records? false}
           (get-in p [:reach phone]))
        "first on Nov 20 (pruned: the day), last to the second")
    (is (= {} (:daily p)))
    (is (= (+ dec1 (* 10 h) 5.0) (:log-from p)))))

(deftest a-week-counts-the-target-by-hour
  (seed!)
  (let [p (dd/for-view (rc :zone zone :records records) (view {"range" "week" "day" "2026-12-01" "domain" "graph.facebook.net"}))]
    (is (= #{[phone 34 1 0 0] [phone 36 0 1 0]}
           (set (map (juxt :device :bar :allowed :blocked :other) (get-in p [:counts :rows]))))
        "Tuesday 10:00 and 12:00 of the week from Monday Nov 30")
    (is (= {phone 2} (get-in p [:counts :base-totals]))))
  (testing "a month lists the pruned day's device from the daily counts"
    (let [p (dd/for-view (rc :zone zone :records records) (view {"range" "month" "day" "2026-11-05" "domain" "graph.facebook.net"}))]
      (is (= {phone 1} (:daily p)))
      (is (= [] (get-in p [:counts :rows])) "its minutes are gone"))))

(deftest a-company-spans-its-domains
  (seed!)
  (let [p (dd/for-view (rc :zone zone :records records) (view {"day" "2026-12-01" "company" "meta"}))]
    (is (= ["Meta" true] [(:name p) (:known? p)]))
    (is (= {phone 2 tv 1} (get-in p [:counts :base-totals])) "graph.facebook.net and facebook.net, not doubleclick")
    (is (= (+ dec1 (* 11 h) 0.0) (get-in p [:reach tv :first :at])))
    (is (get-in p [:reach tv :first :exact?])))
  (testing "a company TrackerDB does not list"
    (let [p (dd/for-view (rc :zone zone :records records) (view {"day" "2026-12-01" "company" "nobody"}))]
      (is (= ["nobody" false] [(:name p) (:known? p)]))
      (is (= {} (get-in p [:counts :base-totals]))))))

(deftest a-pruned-day-lists-its-devices-from-the-daily-counts
  (seed!)
  (let [p (dd/for-view (rc :zone zone :records records) (view {"day" "2026-11-20" "domain" "graph.facebook.net"}))]
    (is (= {phone 1} (:daily p)))
    (is (= {phone 1} (get-in p [:counts :base-totals])) "listed")
    (is (= [] (get-in p [:counts :rows])) "no minute left to draw")
    (is (some? (get-in p [:reach phone])))))

(deftest a-domain-never-seen-lists-no-device
  (seed!)
  (let [p (dd/for-view (rc :zone zone :records records) (view {"day" "2026-12-01" "domain" "never.example"}))]
    (is (= {} (get-in p [:counts :base-totals]) (:reach p)))))
