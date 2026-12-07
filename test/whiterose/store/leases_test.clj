(ns whiterose.store.leases-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.store.leases :as leases]
            [whiterose.test-db :refer [*ds* with-db]]))

(use-fixtures :each with-db)

(def ip "192.168.68.116")
(def elias "60:ab:14:a1:8c:01")
(def master "60:ab:14:a1:84:d9")

(defn- observe [mac source at]
  (leases/observe! *ds* {:ip ip :mac mac :source source :at at}))

(deftest an-ip-changing-hands-is-answered-for-any-moment
  (is (= :opened   (observe elias :deco 1000)))
  (is (= :extended (observe elias :deco 1300)))
  (is (= :replaced (observe master :deco 5000)))
  (testing "before any lease: unknown"
    (is (nil? (leases/owner-at *ds* ip 999))))
  (testing "while the first device held it: up to its last sighting"
    (is (= elias (leases/owner-at *ds* ip 1000)))
    (is (= elias (leases/owner-at *ds* ip 1300))))
  (testing "a gap longer than the backdate limit: nobody"
    (is (nil? (leases/owner-at *ds* ip 2000))))
  (testing "the new owner from the backdate limit on"
    (is (= master (leases/owner-at *ds* ip (- 5000 leases/backdate-limit-seconds))))
    (is (= master (leases/owner-at *ds* ip 5000)))
    (is (= master (leases/owner-at *ds* ip 9999999))))
  (is (= 1000.0 (leases/earliest-lease-start *ds* ip))))

(deftest pihole-cannot-override-a-recent-deco-lease
  (observe master :deco 5000)
  (testing "a stale Pi-hole neighbor entry is ignored within the Deco precedence window"
    (is (= :ignored (observe elias :pihole (+ 5000 60))))
    (is (= master (leases/owner-at *ds* ip 5100))))
  (testing "after the window, Pi-hole's view counts"
    (is (= :replaced (observe elias :pihole (+ 5000 leases/deco-precedence-seconds 1))))))

(deftest an-observation-older-than-the-open-lease-is-ignored
  (observe master :deco 5000)
  (is (= :ignored (observe elias :deco 4000)))
  (is (= master (leases/owner-at *ds* ip 5000))))

(deftest a-new-owner-starts-where-the-old-one-was-last-seen
  ;; The Deco renumbers the network between two snapshots 10 minutes apart:
  ;; the old owner was last seen at 1000, the new one first at 1600.
  (observe elias :deco 400)
  (observe elias :deco 1000)
  (is (= :replaced (observe master :deco 1600)))
  (is (= elias (leases/owner-at *ds* ip 1000)))
  (is (= master (leases/owner-at *ds* ip 1001)) "the lookups in between are the new owner's")
  (is (= master (leases/owner-at *ds* ip 1600))))

(deftest a-device-seen-on-another-ip-leaves-its-old-one
  (leases/observe! *ds* {:ip "192.168.68.102" :mac elias :source :deco :at 1000})
  (leases/observe! *ds* {:ip "192.168.68.107" :mac elias :source :deco :at 1600})
  (is (= [{:ip "192.168.68.102" :last_seen 1000.0}]
         (leases/close-other-ips! *ds* elias "192.168.68.107" 1600)))
  (is (= elias (leases/owner-at *ds* "192.168.68.102" 1000)))
  (is (nil? (leases/owner-at *ds* "192.168.68.102" 1100)) "not after its last sighting there")
  (testing "the next device on the old IP starts where it left"
    (is (= :opened (leases/observe! *ds* {:ip "192.168.68.102" :mac master :source :deco :at 1600})))
    (is (= master (leases/owner-at *ds* "192.168.68.102" 1100)))))

(deftest repair-history-applies-the-rule-to-old-leases
  ;; Leases written by the old rule: the change at the time it was seen.
  (jdbc/execute! *ds* ["INSERT INTO ip_lease (ip, mac, source, valid_from, last_seen, valid_to) VALUES
                        ('10.0.0.6', 'pool', 'deco', 0, 1000, 1600),
                        ('10.0.0.6', 'phone', 'deco', 1600, 2000, NULL),
                        ('10.0.0.2', 'mac', 'deco', 0, 1000, NULL),
                        ('10.0.0.7', 'mac', 'deco', 1600, 2000, NULL)"])
  (is (= #{{:ip "10.0.0.6" :from 1000.0 :to 1600.0} {:ip "10.0.0.2" :from 1000.0 :to nil}}
         (set (leases/repair-history! *ds*))))
  (is (= "pool" (leases/owner-at *ds* "10.0.0.6" 1000)))
  (is (= "phone" (leases/owner-at *ds* "10.0.0.6" 1001)))
  (is (nil? (leases/owner-at *ds* "10.0.0.2" 1500)) "the stale lease is closed")
  (is (empty? (leases/repair-history! *ds*)) "a second repair changes nothing"))

(deftest a-lease-recorded-by-hand-answers-for-its-span
  (observe elias :deco 5000)
  (leases/record! *ds* {:ip ip :mac master :from 1000 :to 2000})
  (is (= master (leases/owner-at *ds* ip 1000)))
  (is (= master (leases/owner-at *ds* ip 1999)))
  (is (nil? (leases/owner-at *ds* ip 2000)) "it ends before `to`")
  (is (= "user" (:ip_lease/source (jdbc/execute-one! *ds* ["SELECT source FROM ip_lease WHERE valid_from = 1000"]))))
  (testing "a span overlapping another lease of the IP is refused"
    (is (= :lease/overlap (:type (ex-data (try (leases/record! *ds* {:ip ip :mac master :from 1500 :to 2500}) nil
                                               (catch clojure.lang.ExceptionInfo e e))))))
    (is (= :lease/overlap (:type (ex-data (try (leases/record! *ds* {:ip ip :mac master :from 4000 :to 6000}) nil
                                               (catch clojure.lang.ExceptionInfo e e)))))
        "the open lease covers from its start onward"))
  (testing "an empty span is refused"
    (is (= :lease/empty (:type (ex-data (try (leases/record! *ds* {:ip ip :mac master :from 3000 :to 3000}) nil
                                             (catch clojure.lang.ExceptionInfo e e))))))))

(deftest the-next-lease-and-the-uncovered-stretches-before-leases
  (observe elias :deco 1000)
  (observe master :deco 5000)
  (is (= {:mac elias :valid_from 1000.0} (leases/next-lease *ds* ip 500)))
  (is (= master (:mac (leases/next-lease *ds* ip 1500))))
  (is (nil? (leases/next-lease *ds* ip 6000)))
  (is (nil? (leases/previous-lease *ds* ip 500)) "nothing ended before the first lease")
  (is (nil? (leases/previous-lease *ds* ip 1000.0005)) "the first lease has not ended yet")
  (is (= {:mac elias :valid_to 1000.001} (leases/previous-lease *ds* ip 2000)))
  (is (= elias (:mac (leases/previous-lease *ds* ip 6000))) "the open lease has not ended")
  (is (= [{:ip ip :from 0 :to 1000.0 :mac elias}
          {:ip ip :from 1000.001 :to (- 5000.0 leases/backdate-limit-seconds) :mac master}]
         (leases/uncovered-before-leases *ds*))))

(deftest last-seen-is-the-latest-sighting-of-each-device
  (leases/observe! *ds* {:ip ip :mac elias :source :deco :at 1000})
  (leases/observe! *ds* {:ip ip :mac elias :source :deco :at 1300})
  (leases/observe! *ds* {:ip "fe80::1" :mac elias :source :pihole :at 1200})
  (leases/observe! *ds* {:ip "192.168.68.121" :mac master :source :pihole :at 900})
  (leases/record! *ds* {:ip "192.168.68.130" :mac "aa:bb:cc:dd:ee:ff" :from 1000 :to 2000})
  (is (= {elias 1300.0 master 900.0}
         (leases/last-seen *ds* [elias master "aa:bb:cc:dd:ee:ff" "00:11:22:33:44:55"]))
      "across addresses and sources; a lease entered by hand, or no lease, is no sighting")
  (is (= {} (leases/last-seen *ds* []))))

(deftest online-lists-the-devices-sighted-in-a-window
  (leases/observe! *ds* {:ip ip :mac elias :source :deco :at 1000})
  (leases/observe! *ds* {:ip ip :mac elias :source :deco :at 1300})
  (leases/observe! *ds* {:ip "fe80::1" :mac elias :source :pihole :at 1200})
  (leases/observe! *ds* {:ip "192.168.68.121" :mac master :source :deco :at 9000})
  (leases/record! *ds* {:ip "192.168.68.130" :mac "aa:bb:cc:dd:ee:ff" :from 1000 :to 2000})
  (testing "a lease sighted in the window, with every address held, and the latest sighting ever"
    (is (= [{:mac elias :ips ["192.168.68.116" "fe80::1"] :last-seen 1300.0}]
           (leases/online *ds* 1200 2000))))
  (testing "a lease starting at the window's end, or last sighted before it, is not in it"
    (is (= [] (leases/online *ds* 1301 9000))))
  (testing "the last sighting counts even when it is later than the window"
    (is (= [{:mac master :ips ["192.168.68.121"] :last-seen 9000.0}]
           (leases/online *ds* 9000 9060))))
  (testing "a lease entered by hand is not a sighting"
    (is (not-any? #(= "aa:bb:cc:dd:ee:ff" (:mac %)) (leases/online *ds* 0 10000)))))
