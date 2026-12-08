(ns whiterose.signal.silent-devices-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.signal.silent-devices :as silent-devices]
            [whiterose.store.devices :as devices]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def echo "74:58:f3:a6:ef:59")
(def cam "7c:78:b2:9c:65:bc")
(def laptop "86:91:de:5a:d0:f5")
(def pi "e4:5f:01:ba:67:41")

(def online
  [{:mac echo :ips ["192.168.68.112"] :last-seen 900.0}
   {:mac cam :ips ["192.168.68.100"] :last-seen 950.0}
   {:mac laptop :ips ["192.168.68.102"] :last-seen 990.0}
   {:mac pi :ips ["192.168.68.129" "fe80::e65f:1ff:feba:6741"] :last-seen 999.0}
   {:mac "00:00:00:00:00:00" :ips ["127.0.0.1"] :last-seen 999.0}])

(def labels
  {echo {:name "Echo Dot" :vendor "Amazon Technologies Inc."}
   cam  {:name nil :vendor "Wyze Labs Inc"}
   pi   {:name "raspi4" :vendor "Raspberry Pi Trading Ltd"}})

(deftest silent-keeps-the-online-devices-without-lookups
  (let [found (silent-devices/silent online [laptop] #{"192.168.68.129"} labels {echo 600})]
    (testing "devices with lookups, the Pi-hole host and Pi-hole's loopback are left out"
      (is (= [echo cam] (map :key found))))
    (testing "named as cards are, sorted by name"
      (is (= ["Echo Dot" "Wyze Labs Inc ·9c:65:bc"] (map :name found)))
      (is (= [true false] (map :named? found))))
    (testing "what each row shows"
      (is (= {:key echo :mac echo :name "Echo Dot" :named? true :vendor "Amazon Technologies Inc."
              :ips ["192.168.68.112"] :last-seen 900.0 :last-lookup 600}
             (first found)))
      (is (nil? (:last-lookup (second found))) "never looked anything up"))))

(deftest silent-with-no-pihole-address-keeps-the-host
  (is (= [echo pi cam]
         (map :key (silent-devices/silent online [laptop] #{} labels {})))))

(deftest for-view-reads-the-whole-base-window
  (let [zone (ZoneId/of "UTC")]
    (devices/seen! *ds* {:mac echo :vendor "Amazon Technologies Inc." :at 5000})
    (devices/named! *ds* {:mac echo :name "Echo Dot" :source :deco :at 5000})
    (leases/observe! *ds* {:ip "192.168.68.112" :mac echo :source :deco :at 5000})
    (leases/observe! *ds* {:ip "192.168.68.102" :mac laptop :source :deco :at 5000})
    (lookups/insert! *ds* zone [{:id 1 :at 120.0 :client-ip "192.168.68.112" :device echo
                                 :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (let [found (silent-devices/for-view (rc) {:from 6000 :to 6060 :base [0 86400]} [laptop] #{})]
      (is (= [echo] (map :key found)) "online in the base window, though not in the zoomed one")
      (is (= {:name "Echo Dot" :last-seen 5000.0 :last-lookup 120}
             (select-keys (first found) [:name :last-seen :last-lookup]))))))

(deftest a-merged-device-s-addresses-online-are-one-entry
  (let [rotated "b2:27:2e:8d:ce:7a"
        ivs     [{:mac rotated :device laptop :from 500 :to nil}]
        on      [{:mac laptop :ips ["192.168.68.102"] :last-seen 400.0}
                 {:mac rotated :ips ["192.168.68.120"] :last-seen 990.0}
                 {:mac echo :ips ["192.168.68.112"] :last-seen 900.0}]]
    (is (= (vec on) (silent-devices/by-device [] on 1000)) "no merge: as they are")
    (is (= #{{:mac laptop :ips ["192.168.68.102" "192.168.68.120"] :last-seen 990.0}
             {:mac echo :ips ["192.168.68.112"] :last-seen 900.0}}
           (set (silent-devices/by-device ivs on 1000))))
    (is (= #{laptop rotated echo} (set (map :mac (silent-devices/by-device ivs on 450))))
        "seen before the merge, the address was its own device")
    (is (= [echo] (map :key (silent-devices/silent (silent-devices/by-device ivs on 1000) [laptop] #{} labels {})))
        "the merged device has lookups: neither of its addresses is silent")))
