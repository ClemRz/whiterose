(ns whiterose.signal.first-seen-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.signal.first-seen :as fs]
            [whiterose.store.devices :as devices]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time LocalDate ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def phone "86:91:de:5a:d0:f5")
(def tv "aa:bb:cc:00:11:22")

(defn- day [s] (.toEpochSecond (.atStartOfDay (LocalDate/parse s) zone)))

(def dec1 (day "2026-12-01"))
(def dec2 (day "2026-12-02"))
(def dec3 (day "2026-12-03"))
(def h 3600)

(def records
  "Records begin on Dec 1: what is first seen that day is not new."
  {:lookups-from dec1 :devices-from dec1})

(def ^:private ids (atom 0))

(defn- look!
  ([device at domain] (look! device at domain :allowed))
  ([device at domain verdict]
   (lookups/insert! *ds* zone [{:id (swap! ids inc) :at (double at) :client-ip "192.168.68.10" :device device
                                :domain domain :qtype "A" :status (if (= :blocked verdict) "GRAVITY" "FORWARDED")
                                :verdict verdict}])))

(def trackers
  {"categories"    {"advertising" {"name" "Advertising"}}
   "organizations" {"google" {"name" "Google"} "meta" {"name" "Meta"}}
   "patterns"      {"doubleclick" {"name" "DoubleClick" "category" "advertising" "organization" "google"}
                    "analytics"   {"name" "Google Analytics" "category" "advertising" "organization" "google"}
                    "facebook"    {"name" "Facebook" "category" "advertising" "organization" "meta"}
                    "cdn"         {"name" "Some CDN" "category" "advertising"}}
   "domains"       {"doubleclick.net" "doubleclick" "google-analytics.com" "analytics"
                    "facebook.net" "facebook" "cdnhost.example" "cdn"}})

(defn- load-trackers! [imported-at]
  (with-redefs [trackerdb/min-domains 1] (trackerdb/import! *ds* trackers "file:test" imported-at))
  (domain-companies/refresh! *ds*))

(deftest a-sighting-is-new-inside-the-window-after-the-first-records
  (is (fs/new? (+ dec2 10) dec2 dec3 dec1))
  (is (not (fs/new? (- dec2 10) dec2 dec3 dec1)) "before the window")
  (is (not (fs/new? dec3 dec2 dec3 dec1)) "the window's end is outside it")
  (is (not (fs/new? (+ dec1 (* 23 h)) dec1 dec3 dec1)) "in the first 24 hours of records")
  (is (fs/new? (+ dec1 fs/grace-seconds) dec1 dec3 dec1))
  (is (not (fs/new? (+ dec2 10) dec2 dec3 nil)) "no records, nothing new")
  (is (not (fs/new? nil dec2 dec3 dec1)))
  (is (fs/records-began-in? dec1 dec2 dec1))
  (is (fs/records-began-in? (- dec1 h) (+ dec1 h) dec1))
  (is (not (fs/records-began-in? dec2 dec3 dec1)))
  (is (not (fs/records-began-in? (- dec1 h) dec1 dec1)) "before the records")
  (is (not (fs/records-began-in? dec2 dec3 nil))))

(deftest a-sighting-falls-back-to-its-day-once-pruned
  (is (= {:first_at nil :first_day "2026-12-02" :day_allowed 0 :day_blocked 3
          :at (double dec2) :exact? false :verdict :blocked}
         (fs/sighting zone {:first_at nil :first_day "2026-12-02" :day_allowed 0 :day_blocked 3})))
  (is (= {:first_at 5.0 :first_day "1970-01-01" :first_verdict "allowed" :at 5.0 :exact? true :verdict :allowed}
         (fs/sighting zone {:first_at 5.0 :first_day "1970-01-01" :first_verdict "allowed"}))))

(deftest a-first-verdict-is-the-first-lookups-else-the-first-days
  (is (= :blocked (fs/first-verdict {:first_verdict "blocked" :day_allowed 4 :day_blocked 1})))
  (is (= :blocked (fs/first-verdict {:day_allowed 0 :day_blocked 2})))
  (is (= :allowed (fs/first-verdict {:day_allowed 2 :day_blocked 0})))
  (is (= :partly-blocked (fs/first-verdict {:day_allowed 2 :day_blocked 1})))
  (is (= :other (fs/first-verdict {:day_allowed 0 :day_blocked 0}))))

(deftest a-company-is-new-only-when-none-of-its-domains-was-reached-before
  (let [row (fn [domain company at] {:device phone :domain domain :company company :at at :exact? true :verdict :allowed})
        rows [(row "b.doubleclick.net" "google" (+ dec2 300))
              (row "a.doubleclick.net" "google" (+ dec2 200))
              (row "facebook.net" "meta" (+ dec2 100))
              (row "plain.example" nil (+ dec2 50))]]
    (is (= [{:device phone :company "meta" :domain "facebook.net" :at (+ dec2 100) :exact? true :verdict :allowed}
            {:device phone :company "google" :domain "a.doubleclick.net" :at (+ dec2 200) :exact? true
             :verdict :allowed}]
           (fs/new-companies rows #{} dec2 dec3 dec1))
        "each company once, by its first domain, oldest first")
    (is (= ["meta"] (map :company (fs/new-companies rows #{[phone "google"]} dec2 dec3 dec1)))
        "reached on an earlier day")
    (is (= ["google"] (map :company (fs/new-companies rows #{} (+ dec2 150) dec3 dec1)))
        "Meta's first domain is before the window, so Meta is not new in it")))

(deftest domains-first-looked-up-in-the-window
  (look! phone (+ dec1 h) "old.example")                ; records' first day
  (look! phone (+ dec2 h) "old.example")
  (look! phone (+ dec2 (* 2 h)) "morning.example" :blocked)
  (look! phone (+ dec2 (* 3 h)) "morning.example")
  (look! phone (+ dec2 (* 10 h)) "fresh.example")
  (look! phone (+ dec2 (* 11 h)) "fresh.example")
  (look! tv (+ dec2 (* 3 h)) "old.example")             ; new for the TV, not the phone
  (testing "the day"
    (let [d (fs/for-device (rc :zone zone :records records) phone dec2 dec3)]
      (is (= [{:domain "morning.example" :company nil :at (double (+ dec2 (* 2 h))) :exact? true :verdict :blocked}
              {:domain "fresh.example" :company nil :at (double (+ dec2 (* 10 h))) :exact? true :verdict :allowed}]
             (:domains d)))
      (is (not (:records-began? d))))
    (is (= {phone {:domains 2} tv {:domains 1}} (:counts (fs/for-view (rc :zone zone :records records) {:from dec2 :to dec3})))))
  (testing "a window starting inside the day leaves out what was first seen before it"
    (is (= ["fresh.example"]
           (map :domain (:domains (fs/for-device (rc :zone zone :records records) phone (+ dec2 (* 5 h)) (+ dec2 (* 30 h))))))))
  (testing "a window ending before the first lookup"
    (is (= ["morning.example"]
           (map :domain (:domains (fs/for-device (rc :zone zone :records records) phone dec2 (+ dec2 (* 5 h))))))))
  (testing "the records' first day marks nothing, and says why"
    (let [d (fs/for-device (rc :zone zone :records records) phone dec1 dec2)]
      (is (= [] (:domains d)))
      (is (:records-began? d))))
  (testing "once the raw log is pruned, the first day still counts"
    (lookups/prune! *ds* dec3)
    (is (= [{:domain "morning.example" :company nil :at (double dec2) :exact? false :verdict :partly-blocked}
            {:domain "fresh.example" :company nil :at (double dec2) :exact? false :verdict :allowed}]
           (->> (:domains (fs/for-device (rc :zone zone :records records) phone dec2 dec3)) (sort-by :domain) reverse vec)))))

(deftest a-backfill-moves-the-first-sighting-earlier
  (look! phone (+ dec2 (* 2 h)) "late.example")
  (is (= ["late.example"] (map :domain (:domains (fs/for-device (rc :zone zone :records records) phone dec2 dec3)))))
  (look! phone (+ dec1 (* 2 h)) "late.example")
  (is (= [] (:domains (fs/for-device (rc :zone zone :records records) phone dec2 dec3)))))

(deftest companies-first-reached-in-the-window
  (look! phone (+ dec1 h) "stats.google-analytics.com")
  (load-trackers! 1000.0)
  (look! phone (+ dec2 h) "ad.doubleclick.net")         ; Google, reached on Dec 1
  (look! phone (+ dec2 (* 2 h)) "connect.facebook.net" :blocked) ; Meta, first
  (look! phone (+ dec2 (* 3 h)) "facebook.net")
  (look! phone (+ dec2 (* 4 h)) "cdnhost.example")      ; listed, no company
  (domain-companies/refresh! *ds*)
  (let [d (fs/for-device (rc :zone zone :records records) phone dec2 dec3)]
    (is (= [{:company "meta" :name "Meta" :domain "connect.facebook.net" :at (double (+ dec2 (* 2 h))) :exact? true
             :verdict :blocked}]
           (:companies d)))
    (is (= {"ad.doubleclick.net" "google" "connect.facebook.net" "meta" "facebook.net" "meta" "cdnhost.example" nil}
           (into {} (map (juxt :domain :company)) (:domains d)))))
  (is (= {phone {:domains 4 :companies 1}} (:counts (fs/for-view (rc :zone zone :records records) {:from dec2 :to dec3})))))

(deftest devices-first-seen-in-the-window
  (devices/seen! *ds* {:mac phone :vendor nil :at (+ dec1 60)})
  (devices/seen! *ds* {:mac tv :vendor nil :at (+ dec2 (* 5 h))})
  (let [records {:lookups-from dec1 :devices-from (devices/records-from *ds*)}]
    (is (= (+ dec1 60.0) (:devices-from records)))
    (is (= {tv (+ dec2 (* 5.0 h))} (:devices (fs/for-view (rc :zone zone :records records) {:from dec2 :to dec3}))))
    (is (= {} (:devices (fs/for-view (rc :zone zone :records records) {:from dec1 :to dec2})))
        "the devices seen first are there since records began")
    (is (= (+ dec2 (* 5.0 h)) (:device (fs/for-device (rc :zone zone :records records) tv dec2 dec3))))
    (is (nil? (:device (fs/for-device (rc :zone zone :records records) phone dec2 dec3))))))
