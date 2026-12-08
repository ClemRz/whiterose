(ns whiterose.signal.lan-lookups-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [whiterose.signal.lan-lookups :as lan]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(deftest reverse-names-to-addresses
  (is (= "192.168.68.121" (lan/ptr->ip "121.68.168.192.in-addr.arpa")))
  (is (= "192.168.68.121" (lan/ptr->ip "121.68.168.192.IN-ADDR.ARPA")))
  (is (nil? (lan/ptr->ip "lb._dns-sd._udp.0.68.168.192.in-addr.arpa")) "service discovery, not an address")
  (is (nil? (lan/ptr->ip "999.68.168.192.in-addr.arpa")))
  (is (lan/private-ip? "192.168.68.1"))
  (is (lan/private-ip? "10.0.0.1"))
  (is (lan/private-ip? "172.20.1.1"))
  (is (not (lan/private-ip? "172.32.1.1")))
  (is (not (lan/private-ip? "8.8.8.8"))))

(deftest reverse-lookup-names
  (is (lan/reverse-lookup? "121.68.168.192.in-addr.arpa"))
  (is (lan/reverse-lookup? "b.a.9.8.ip6.arpa"))
  (is (lan/reverse-lookup? "_dns.resolver.arpa"))
  (is (lan/reverse-lookup? "1.0.0.10.IN-ADDR.ARPA."))
  (is (not (lan/reverse-lookup? "in-addr.arpa.example.com")))
  (is (not (lan/reverse-lookup? "example.com"))))

(def mac-book "86:91:de:5a:d0:f5")
(def iphone "b2:27:2e:8d:ce:7a")

(defn- ptr [id at device client-ip target]
  {:id id :at (double at) :client-ip client-ip :device device :domain (str target ".68.168.192.in-addr.arpa")
   :qtype "PTR" :status "CACHE" :verdict :allowed})

(deftest who-looked-up-whom
  (leases/observe! *ds* {:ip "192.168.68.123" :mac iphone :source :deco :at 0})
  (leases/observe! *ds* {:ip "192.168.68.102" :mac mac-book :source :deco :at 0})
  (lookups/insert! *ds* (ZoneId/of "UTC")
                   [(ptr 1 100 mac-book "192.168.68.102" 123)
                    (ptr 2 160 mac-book "192.168.68.102" 123)
                    (ptr 3 100 mac-book "192.168.68.102" 129)        ; no lease: unknown device
                    (ptr 4 100 mac-book "192.168.68.102" 102)        ; its own address
                    (ptr 5 100 iphone "192.168.68.124" 124)          ; its own address, no lease
                    (ptr 6 100 "00:00:00:00:00:00" "127.0.0.1" 123)  ; Pi-hole naming its clients
                    (assoc (ptr 7 100 iphone "192.168.68.123" 0) :domain "8.8.8.8.in-addr.arpa")
                    (ptr 8 900 iphone "192.168.68.123" 102)])         ; outside the window
  (is (= [{:from mac-book :ip "192.168.68.123" :to iphone :approximate? false :count 2 :first 100.0 :last 160.0}
          {:from mac-book :ip "192.168.68.129" :to nil :approximate? false :count 1 :first 100.0 :last 100.0}]
         (lan/edges (rc) 0 500))))

(deftest before-the-ip-history-the-nearest-own-lookup-names-the-target
  (let [raspi "e4:5f:01:ba:67:41"]
    (lookups/insert! *ds* (ZoneId/of "UTC")
                     [(ptr 1 1000 mac-book "192.168.68.102" 129)
                      (assoc (ptr 2 5000 raspi "192.168.68.129" 0) :domain "example.com")])
    (is (= {:to raspi :approximate? true} (select-keys (first (lan/edges (rc) 0 2000)) [:to :approximate?])))))

(deftest or-the-nearest-ip-history
  (leases/observe! *ds* {:ip "192.168.68.129" :mac "e4:5f:01:ba:67:41" :source :deco :at 5000})
  (lookups/insert! *ds* (ZoneId/of "UTC") [(ptr 1 1000 mac-book "192.168.68.102" 129)])
  (is (= {:to "e4:5f:01:ba:67:41" :approximate? true}
         (select-keys (first (lan/edges (rc) 0 2000)) [:to :approximate?]))))

(deftest merged-addresses-are-one-device-on-both-ends
  (let [old-iphone "56:6c:6d:07:fb:fa"
        ivs        [{:mac iphone :device old-iphone :from 0 :to nil}]]
    (leases/observe! *ds* {:ip "192.168.68.123" :mac iphone :source :deco :at 0})
    (leases/observe! *ds* {:ip "192.168.68.122" :mac old-iphone :source :deco :at 0})
    (leases/observe! *ds* {:ip "192.168.68.102" :mac mac-book :source :deco :at 0})
    (lookups/insert! *ds* (ZoneId/of "UTC")
                     [(ptr 1 100 mac-book "192.168.68.102" 123)
                      (ptr 2 100 iphone "192.168.68.123" 102)
                      (ptr 3 110 iphone "192.168.68.123" 122)])  ; the old address of the same phone
    (is (= #{{:from mac-book :to old-iphone} {:from old-iphone :to mac-book}}
           (set (map #(select-keys % [:from :to]) (lan/edges (rc :intervals ivs) 0 500))))
        "the asker and the device looked up are the merged device; its own other address is left out")))
