(ns whiterose.ingest-test
  "The ingest against stand-ins for Pi-hole and the Deco."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.ingest :as ingest]
            [whiterose.source.deco.client :as deco]
            [whiterose.source.pihole.client :as pihole]
            [whiterose.source.trackerdb :as trackerdb]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.store.devices :as devices]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.trackerdb :as trackerdb-store]
            [whiterose.test-db :refer [*ds* with-db]])
  (:import (java.io File)
           (java.time ZoneId)))

(use-fixtures :each with-db)

(def now 1796235000)
(def phone "56:6c:6d:07:fb:fa")
(def printer "24:6a:0e:f5:19:d9")

(defn- query [id at ip domain status]
  {:id id :time at :type "A" :status status :domain domain :client {:ip ip}})

(def queries
  [(query 1 (- now 600) "192.168.68.121" "apple.com" "FORWARDED")
   (query 2 (- now 590) "192.168.68.121" "ads.example" "GRAVITY")
   (query 3 (- now 300) "192.168.68.119" "hp.com" "CACHE")
   (query 4 (- now 200) "127.0.0.1" "pi.hole" "CACHE")
   (query 5 (- now 100) "192.168.68.200" "mystery.example" "FORWARDED")])

(defn- fake-pihole-queries
  "Answers pages of `queries` in [from, until), as Pi-hole does."
  [_ {:keys [from until]} f init]
  (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) queries)]
    (if (seq page) (f init page) init)))

(def pihole-devices
  [{:hwaddr printer :macVendor "HP Inc." :ips [{:ip "192.168.68.119" :lastSeen (- now 30)}]}
   {:hwaddr phone :macVendor "" :ips [{:ip "192.168.68.121" :lastSeen (- now 30)}]}])

(defn- ctx []
  {:ds *ds* :pihole ::pihole :deco {:base-url "http://deco.test"} :zone (ZoneId/of "UTC")
   :raw-retention-days 180 :first-run-backfill-days 0})

(defn- devices-by-lookup []
  (->> (jdbc/execute! *ds* ["SELECT id, device FROM lookup ORDER BY id"])
       (into {} (map (juxt :lookup/id :lookup/device)))))

(deftest attributes-each-lookup-to-a-device
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (constantly [{:mac phone :ip "192.168.68.121" :name "iPhone" :online? true
                                                     :network "main" :ssid "home" :group "42" :deco "Office"}])]
    (let [summary (ingest/ingest! (ctx) now)]
      (is (= 5 (:inserted summary)))
      (is (= {1 phone 2 phone 3 printer 4 "00:00:00:00:00:00" 5 "ip:192.168.68.200"}
             (devices-by-lookup)))
      (is (= now (long (state/get-number *ds* :fetched-until))))
      (testing "the Deco nickname is stored"
        (is (= "iPhone" (:device_name/name (jdbc/execute-one! *ds* ["SELECT name FROM device_name WHERE mac = ?" phone])))))
      (testing "the network, group and Deco unit are stored"
        (is (= {:network "home" :group "42" :deco "Office"}
               (update-vals (get (attrs/current *ds* [phone]) phone) :value))))
      (testing "a second run re-reads the overlap and inserts nothing new"
        (is (zero? (:inserted (ingest/ingest! (ctx) (+ now 60)))))))))

(deftest names-from-the-file-win-over-deco-nicknames
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (constantly [{:mac phone :ip "192.168.68.121" :name "iPhone" :online? true}])]
    (let [f       (doto (File/createTempFile "device-names" ".txt") (.deleteOnExit))
          ctx     (assoc (ctx) :device-names-file (.getPath f))
          current #(:name (devices/current-name *ds* %))]
      (spit f (str "# Phones\n" phone "   Elias' iPhone\n\n" printer "\tOffice printer\n"))
      (ingest/ingest! ctx now)
      (is (= "Elias' iPhone" (current phone)))
      (is (= "Office printer" (current printer)) "a device the Deco does not know is named too")
      (testing "a malformed file leaves the names as they are"
        (spit f (str printer "\n"))
        (ingest/ingest! ctx (+ now 60))
        (is (= "Elias' iPhone" (current phone)))
        (is (= "Office printer" (current printer))))
      (testing "an edit applies at the next run; a name removed gives way to the Deco nickname"
        (spit f (str printer " Office printer\n"))
        (ingest/ingest! ctx (+ now 120))
        (is (= "iPhone" (current phone)))
        (is (= "Office printer" (current printer)))))))

(deftest a-failing-deco-does-not-stop-the-ingest
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (fn [_] (throw (ex-info "Deco down" {:type :deco/error})))]
    (is (= 5 (:inserted (ingest/ingest! (ctx) now))))))

(deftest records-whether-each-source-was-reached
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (constantly [])]
    (ingest/ingest! (ctx) now)
    (is (= {:outcome "ok" :attempt-at (double now) :ok-at (double now) :error nil}
           (state/source-record *ds* :pihole)))
    (is (= {:outcome "ok" :attempt-at (double now) :ok-at (double now) :error nil}
           (state/source-record *ds* :deco)))
    (is (= (double now) (state/get-number *ds* :snapshot-at)) "the run's sightings were stored"))
  (testing "a failing Deco keeps its last success and says why"
    (with-redefs [pihole/network-devices (constantly pihole-devices)
                  pihole/reduce-queries  fake-pihole-queries
                  deco/snapshot          (fn [_] (throw (ex-info "The Deco refused the login"
                                                                 {:type :deco/error :step "login"})))]
      (ingest/ingest! (ctx) (+ now 300))
      (is (= {:outcome "failed" :attempt-at (double (+ now 300)) :ok-at (double now) :error "login-rejected"}
             (state/source-record *ds* :deco)))
      (is (= "ok" (:outcome (state/source-record *ds* :pihole))))))
  (testing "a failing Pi-hole is recorded before the run aborts"
    (with-redefs [pihole/network-devices (fn [_] (throw (java.net.ConnectException. "Connection refused")))
                  deco/snapshot          (constantly [])]
      (is (thrown? java.net.ConnectException (ingest/ingest! (ctx) (+ now 600))))
      (is (= {:outcome "failed" :attempt-at (double (+ now 600)) :ok-at (double (+ now 300)) :error "connection-refused"}
             (state/source-record *ds* :pihole)))
      (is (= (double (+ now 300)) (state/get-number *ds* :snapshot-at))
          "no snapshot was stored: the last stored one stands")))
  (testing "a Pi-hole failure while fetching is recorded too"
    (with-redefs [pihole/network-devices (constantly pihole-devices)
                  pihole/reduce-queries  (fn [& _] (throw (java.net.http.HttpTimeoutException. "timed out")))
                  deco/snapshot          (constantly [])]
      (is (thrown? Exception (ingest/ingest! (ctx) (+ now 900))))
      (is (= "timeout" (:error (state/source-record *ds* :pihole))))))
  (testing "failing to store what Pi-hole sent is not Pi-hole's failure"
    (with-redefs [pihole/network-devices (constantly pihole-devices)
                  pihole/reduce-queries  (fn [_ _ f init] (f init [(query 99 (+ now 1000) "192.168.68.121" "x.example" "FORWARDED")]))
                  lookups/insert!        (fn [& _] (throw (java.sql.SQLException. "disk full")))
                  deco/snapshot          (constantly [])]
      (is (thrown? Exception (ingest/ingest! (ctx) (+ now 1200))))
      (is (= (double (+ now 900)) (:attempt-at (state/source-record *ds* :pihole))))))
  (testing "an unconfigured Deco says so"
    (with-redefs [pihole/network-devices (constantly pihole-devices)
                  pihole/reduce-queries  fake-pihole-queries]
      (ingest/ingest! (assoc (ctx) :deco {}) (+ now 1500))
      (is (= "not-configured" (:outcome (state/source-record *ds* :deco)))))))

(deftest sighting-owner-picks-the-earliest-sighting-after-the-lookup
  (let [owners [[1000 "a"] [5000 "b"]]]
    (is (= "a" (ingest/sighting-owner owners 900)))
    (is (= "b" (ingest/sighting-owner owners 1500)))
    (is (= "b" (ingest/sighting-owner owners 9000)) "after every sighting: the latest")
    (is (nil? (ingest/sighting-owner [] 1)))))

(deftest lookups-after-a-renumbering-go-to-the-new-owner
  ;; The Pool LEDs hold .106; the network renumbers; the iPhone gets .106
  ;; and the LEDs .109. The run in between fails to read the Deco, so the
  ;; iPhone's first lookups are stored before anyone sees it on .106.
  (let [leds   "00:50:c2:46:32:aa"
        iphone "b2:27:2e:8d:ce:7a"
        t0     now
        qs     [(query 1 (+ t0 250) "192.168.68.106" "slack.com" "FORWARDED")
                (query 2 (+ t0 400) "192.168.68.106" "captive.apple.com" "FORWARDED")]
        run    (fn [at deco]
                 (with-redefs [pihole/network-devices (constantly [])
                               pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                        (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) qs)]
                                                          (if (seq page) (f init page) init)))
                               deco/snapshot          deco]
                   (ingest/ingest! (ctx) at)))]
    (run t0 (constantly [{:mac leds :ip "192.168.68.106" :name "Pool LEDs"}]))
    (run (+ t0 300) (fn [_] (throw (ex-info "Deco down" {:type :deco/error}))))
    (let [summary (run (+ t0 600) (constantly [{:mac iphone :ip "192.168.68.106" :name "iPhone"}
                                               {:mac leds :ip "192.168.68.109" :name "Pool LEDs"}]))]
      (is (= 1 (:reattributed summary)) "the lookup stored during the failed run moves")
      (is (= {1 iphone 2 iphone} (devices-by-lookup))))))

(deftest lookups-between-two-holders-of-an-ip-are-credited-to-neither
  ;; The iPhone holds .108. Whiterose stops for nine hours (the laptop
  ;; sleeps); the iPhone keeps using .108 for a while, then leaves. When
  ;; whiterose runs again, the solar hub holds .108. Pi-hole's log still has
  ;; the iPhone's lookups from the gap; nothing says which device sent them.
  (let [iphone "06:f5:eb:0b:bb:04"
        hub    "ac:48:2d:14:32:bc"
        ip     "192.168.68.108"
        t0     now
        t1     (+ t0 (* 9 3600))
        qs     [(query 1 (+ t0 100) ip "apple.com" "FORWARDED")
                (query 2 (+ t0 3600) ip "duolingo.com" "FORWARDED")
                (query 3 (+ t0 7200) ip "icloud.com" "FORWARDED")
                (query 4 (+ t1 60) ip "solar.example" "FORWARDED")]
        run    (fn [at holder]
                 (with-redefs [pihole/network-devices (constantly [])
                               pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                        (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) qs)]
                                                          (if (seq page) (f init page) init)))
                               deco/snapshot          (constantly [{:mac holder :ip ip}])]
                   (ingest/ingest! (ctx) at)))]
    (run t0 iphone)
    (run t1 hub)
    (run (+ t1 300) hub)
    (is (= {1 "ip:192.168.68.108" 2 "ip:192.168.68.108" 3 "ip:192.168.68.108" 4 hub}
           (devices-by-lookup))
        "not the hub: the iPhone held the IP before the gap")
    (testing "a lease entered by hand credits them"
      (ingest/record-lease! (ctx) {:ip ip :mac iphone :from (+ t0 0.001) :to (+ t0 7201)})
      (is (= {1 iphone 2 iphone 3 iphone 4 hub} (devices-by-lookup))))))

(deftest lookups-between-two-leases-of-one-device-stay-with-it
  (let [iphone "06:f5:eb:0b:bb:04"
        ip     "192.168.68.108"
        t0     now
        t1     (+ t0 (* 9 3600))
        qs     [(query 1 (+ t0 3600) ip "duolingo.com" "FORWARDED")]
        run    (fn [at on-ip]
                 (with-redefs [pihole/network-devices (constantly [])
                               pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                        (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) qs)]
                                                          (if (seq page) (f init page) init)))
                               deco/snapshot          (constantly [{:mac iphone :ip on-ip}])]
                   (ingest/ingest! (ctx) at)))]
    ;; On .108, briefly on .124 (its .108 lease ends), back on .108 hours later.
    (run t0 ip)
    (run (+ t0 300) "192.168.68.124")
    (run t1 ip)
    (is (= {1 iphone} (devices-by-lookup)))))

(deftest a-long-silence-cuts-past-lookups-off-from-the-next-lease
  ;; Read from the past on the first run: the MacBook used .112 until the
  ;; network renumbered five days ago, then .102. Today the Deco shows the
  ;; MacBook on .102 and an Echo, silent since, on .112.
  (let [macbook "86:91:de:5a:d0:f5"
        echo    "74:58:f3:a6:ef:59"
        day     86400
        qs      [(query 1 (- now (* 6 day)) "192.168.68.112" "slack.com" "FORWARDED")
                 (query 2 (- now (* 5 day)) "192.168.68.112" "kandji.io" "FORWARDED")
                 (query 3 (- now (* 5 day) -60) "192.168.68.102" "slack.com" "FORWARDED")
                 (query 4 (- now (* 3 day)) "192.168.68.102" "slack.com" "FORWARDED")
                 (query 5 (- now (* 2 day)) "192.168.68.102" "slack.com" "FORWARDED")
                 (query 6 (- now 100) "192.168.68.102" "kandji.io" "FORWARDED")]
        run     (fn [at]
                  (with-redefs [pihole/network-devices (constantly [])
                                pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                         (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) qs)]
                                                           (if (seq page) (f init page) init)))
                                deco/snapshot          (constantly [{:mac macbook :ip "192.168.68.102" :name "MacBookPro"}
                                                                    {:mac echo :ip "192.168.68.112" :name "Echo"}])]
                    (ingest/ingest! (assoc (ctx) :first-run-backfill-days 7) at)))]
    (run now)
    (is (= {1 "ip:192.168.68.112" 2 "ip:192.168.68.112" 3 macbook 4 macbook 5 macbook 6 macbook}
           (devices-by-lookup))
        "not the Echo: three silent days part its lease from those lookups")
    (testing "a lease entered by hand credits them"
      (is (= 2 (ingest/record-lease! (ctx) {:ip "192.168.68.112" :mac macbook
                                            :from (- now (* 7 day)) :to (- now (* 5 day) -1)})))
      (is (= macbook (get (devices-by-lookup) 1)))
      (is (= macbook (get (devices-by-lookup) 2))))
    (testing "later runs keep it"
      (run (+ now 300))
      (is (= macbook (get (devices-by-lookup) 2))))
    (testing "the minute counts follow"
      (is (empty? (jdbc/execute! *ds* ["SELECT * FROM minute_count WHERE device LIKE 'ip:%'"]))))))

(defn- lookup-row [id]
  (jdbc/execute-one! *ds* ["SELECT status, verdict FROM lookup WHERE id = ?" id]))

(defn- minute-counts-of [device at]
  (jdbc/execute-one! *ds* ["SELECT allowed, blocked, other FROM minute_count WHERE device = ? AND minute = ?"
                           device (quot (long at) 60)]))

(deftest an-unresolved-lookup-is-stored-with-its-final-status
  ;; Pi-hole answers 6 IN_PROGRESS at the first run, while it is resolving
  ;; it; by the next run gravity has blocked its CNAME.
  (let [qs  (atom [(query 1 (- now 300) "192.168.68.121" "apple.com" "FORWARDED")
                   (query 6 (- now 5) "192.168.68.121" "cdn.ads.example" "IN_PROGRESS")
                   (query 7 (- now 2) "192.168.68.121" "icloud.com" "CACHE")])
        run (fn [at]
              (with-redefs [pihole/network-devices (constantly pihole-devices)
                            pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                     (let [page (filterv #(and (<= from (:time %)) (< (:time %) until)) @qs)]
                                                       (if (seq page) (f init page) init)))
                            deco/snapshot          (constantly [])]
                (ingest/ingest! (ctx) at)))]
    (is (= 2 (:inserted (run now))) "the unresolved lookup waits")
    (is (nil? (lookup-row 6)))
    (is (= (- now 5) (long (state/get-number *ds* :fetched-until)))
        "the window stops at the unresolved lookup")
    (swap! qs assoc 1 (query 6 (- now 5) "192.168.68.121" "cdn.ads.example" "GRAVITY_CNAME"))
    (is (= 1 (:inserted (run (+ now 300)))) "the next run re-reads it, resolved")
    (is (= {:lookup/status "GRAVITY_CNAME" :lookup/verdict "blocked"} (lookup-row 6)))
    (is (= {:minute_count/allowed 1 :minute_count/blocked 1 :minute_count/other 0}
           (minute-counts-of phone (- now 5)))
        "counted once, as blocked")
    (is (= (+ now 300) (long (state/get-number *ds* :fetched-until))))))

(deftest a-lookup-left-unresolved-too-long-is-stored-as-other
  (let [stuck (query 6 (- now 5) "192.168.68.121" "slow.example" "IN_PROGRESS")
        run   (fn [at]
                (with-redefs [pihole/network-devices (constantly pihole-devices)
                              pihole/reduce-queries  (fn [_ {:keys [from until]} f init]
                                                       (if (and (<= from (:time stuck)) (< (:time stuck) until))
                                                         (f init [stuck])
                                                         init))
                              deco/snapshot          (constantly [])]
                  (ingest/ingest! (ctx) at)))]
    (run now)
    (run (+ now 300))
    (is (nil? (lookup-row 6)) "still waited for")
    (is (= (- now 5) (long (state/get-number *ds* :fetched-until))))
    (run (+ now ingest/pending-hold-seconds))
    (is (= {:lookup/status "IN_PROGRESS" :lookup/verdict "other"} (lookup-row 6))
        "no longer: kept as Pi-hole left it, neither allowed nor blocked")
    (is (= (+ now ingest/pending-hold-seconds) (long (state/get-number *ds* :fetched-until)))
        "the window moves on")))

;; ---------------------------------------------------------------------------
;; Steps on their own
;; ---------------------------------------------------------------------------

(defn- run-at
  "A run at `at` over the test context, as `ingest!` starts it."
  [at]
  (assoc (ctx) :now at :backfill-days nil))

(defn- lookup-count []
  (:n (jdbc/execute-one! *ds* ["SELECT count(*) AS n FROM lookup"])))

(deftest steps-run-in-order-each-seeing-what-earlier-ones-added
  (is (= {:now 1 :a 1 :b 2 :c 3}
         (ingest/run-steps {:now 1}
                           [[:a (fn [_] {:a 1})]
                            [:b (fn [{:keys [a]}] {:b (inc a)})]
                            [:c (fn [{:keys [b]}] {:c (inc b)})]])))
  (is (= [:repair-leases :snapshot :reattribute :fetch-recent :record-fetched :backfill
          :record-pihole-reached :cut-off-runs :prune :trackerdb :domain-companies]
         (map first ingest/steps))))

(deftest the-summary-has-the-same-keys-as-before
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (constantly [])]
    (is (= {:at now :inserted 5 :unresolved 0 :backfilled 0 :pruned 0 :reattributed 0}
           (ingest/ingest! (ctx) now)))
    (is (= {:at (+ now 60) :inserted 0 :unresolved 0 :backfilled 0 :pruned nil :reattributed 0}
           (ingest/ingest! (ctx) (+ now 60)))
        "not pruned again the same day; no TrackerDB configured")))

(deftest prunes-once-a-day
  (is (ingest/prune-due? nil now) "never pruned")
  (is (not (ingest/prune-due? now (+ now 3600))))
  (is (not (ingest/prune-due? now (+ now ingest/day-seconds))))
  (is (ingest/prune-due? now (+ now ingest/day-seconds 1)))
  (with-redefs [pihole/network-devices (constantly pihole-devices)
                pihole/reduce-queries  fake-pihole-queries
                deco/snapshot          (constantly [])]
    (ingest/ingest! (ctx) now))
  (is (= 5 (lookup-count)))
  (let [keep-none #(assoc (run-at %) :raw-retention-days 0)]
    (is (= {:pruned nil} (ingest/prune-step (keep-none (+ now 3600)))) "pruned at the run a moment ago")
    (is (= 5 (lookup-count)))
    (is (= (double now) (state/get-number *ds* :pruned-at)))
    (is (= {:pruned 5} (ingest/prune-step (keep-none (+ now ingest/day-seconds 1)))))
    (is (zero? (lookup-count)))
    (is (= (double (+ now ingest/day-seconds 1)) (state/get-number *ds* :pruned-at)))))

(deftest cuts-off-runs-after-reading-the-past-or-when-never-done
  (is (ingest/cut-off-due? true 0 now) "the first run")
  (is (ingest/cut-off-due? false 3 now) "a backfill")
  (is (ingest/cut-off-due? false 0 nil) "never done")
  (is (not (ingest/cut-off-due? false 0 now)))
  (let [run (assoc (run-at now) :sightings {} :first-run? false :backfilled 0 :reattributed 2)]
    (is (= {:reattributed 2} (ingest/cut-off-runs-step run)) "never done: done, nothing to move")
    (is (= (double now) (state/get-number *ds* :runs-cut-at)))
    (is (= {} (ingest/cut-off-runs-step (assoc run :now (+ now 300)))) "done already")
    (is (= (double now) (state/get-number *ds* :runs-cut-at)))
    (is (= {:reattributed 2} (ingest/cut-off-runs-step (assoc run :now (+ now 600) :backfilled 4))))
    (is (= (double (+ now 600)) (state/get-number *ds* :runs-cut-at)))))

(def tracker-sample
  {"categories"    {"advertising" {"name" "Advertising"}}
   "organizations" {"google" {"name" "Google"}}
   "patterns"      {"google_ads" {"name" "Google Ads" "category" "advertising" "organization" "google"}}
   "domains"       {"doubleclick.net" "google_ads"}})

(deftest refreshes-the-trackerdb-only-when-due
  (let [downloads (atom 0)
        run       #(assoc (run-at %) :trackerdb-url "https://trackerdb.test/trackerdb.json")]
    (with-redefs [trackerdb/download        (fn [_] (swap! downloads inc) tracker-sample)
                  trackerdb-store/min-domains 1]
      (is (= {} (ingest/trackerdb-step (assoc (run-at now) :trackerdb-url "off"))) "turned off")
      (is (zero? @downloads))
      (is (= {:trackerdb 1} (ingest/trackerdb-step (run now))) "never imported")
      (is (= {} (ingest/trackerdb-step (run (+ now ingest/day-seconds)))) "imported a day ago")
      (is (= 1 @downloads))
      (is (= {:trackerdb 1} (ingest/trackerdb-step (run (+ now trackerdb/refresh-seconds)))) "a month later")
      (is (= 2 @downloads)))))

(deftest records-how-far-the-lookups-are-complete
  (ingest/record-fetched-step (assoc (run-at now) :first-run? true :held-from nil))
  (is (= (double now) (state/get-number *ds* :fetched-until)))
  (is (= (double (- now ingest/day-seconds)) (state/get-number *ds* :fetched-from)))
  (ingest/record-fetched-step (assoc (run-at (+ now 300)) :first-run? false :held-from (+ now 100)))
  (is (= (double (+ now 100)) (state/get-number *ds* :fetched-until)) "up to the unresolved lookup")
  (is (= (double (- now ingest/day-seconds)) (state/get-number *ds* :fetched-from)) "kept after the first run"))
