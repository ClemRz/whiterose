(ns whiterose.store.domain-companies-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [whiterose.store.domain-companies :as dc]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* rc with-db]])
  (:import (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))

(defn- db [orgs]
  {"organizations" {"google" {"name" "Google"} "meta" {"name" "Meta"}}
   "patterns"      {"ads" {"name" "Ads" "organization" (first orgs)}
                    "cdn" {"name" "CDN"}
                    "fb"  {"name" "Facebook" "organization" (second orgs)}}
   "domains"       {"doubleclick.net" "ads" "cdn.doubleclick.net" "cdn" "facebook.net" "fb"}})

(defn- import! [orgs at]
  (with-redefs [trackerdb/min-domains 1] (trackerdb/import! *ds* (db orgs) "file:test" at)))

(defn- store-domains! [& names]
  (jdbc/with-transaction [tx *ds*] (lookups/domain-ids! tx names)))

(defn- mapped []
  (->> (jdbc/execute! *ds* ["SELECT d.name, c.company FROM domain_company c JOIN domain d ON d.id = c.domain_id"]
                      {:builder-fn rs/as-unqualified-lower-maps})
       (into {} (map (juxt :name :company)))))

(deftest a-domain-takes-the-company-of-its-closest-listed-parent
  (let [companies {"doubleclick.net" "google" "cdn.doubleclick.net" nil}]
    (is (= "google" (dc/company-of companies "ad.doubleclick.net")))
    (is (= "google" (dc/company-of companies "DoubleClick.net")))
    (is (nil? (dc/company-of companies "x.cdn.doubleclick.net")) "the closest parent has no company")
    (is (nil? (dc/company-of companies "example.com")))
    (is (nil? (dc/company-of companies "raspi4")))))

(deftest refresh-maps-new-domains-and-rebuilds-on-a-new-import
  (is (nil? (dc/refresh! *ds*)) "no TrackerDB, nothing to map")
  (store-domains! "ad.doubleclick.net" "example.com")
  (import! ["google" "meta"] 1000)
  (is (= 2 (dc/refresh! *ds*)))
  (is (= {"ad.doubleclick.net" "google"} (mapped)))
  (testing "only the domains stored since are read"
    (is (= 0 (dc/refresh! *ds*)))
    (store-domains! "connect.facebook.net" "cdn.doubleclick.net")
    (is (= 2 (dc/refresh! *ds*)))
    (is (= {"ad.doubleclick.net" "google" "connect.facebook.net" "meta"} (mapped))))
  (testing "another release maps every domain again"
    (import! ["meta" "google"] 2000)
    (is (= 4 (dc/refresh! *ds*)))
    (is (= {"ad.doubleclick.net" "meta" "connect.facebook.net" "google"} (mapped))))
  (is (= {"google" "Google"} (dc/names *ds* ["google" "unknown"])))
  (is (= {} (dc/names *ds* []))))

(deftest reached-before-looks-at-earlier-days-only
  (import! ["google" "meta"] 1000)
  (lookups/insert! *ds* zone [{:id 1 :at 100.0 :client-ip "10.0.0.2" :device "phone" :domain "ad.doubleclick.net"
                               :qtype "A" :status "FORWARDED" :verdict :allowed}
                              {:id 2 :at 86500.0 :client-ip "10.0.0.2" :device "phone" :domain "facebook.net"
                               :qtype "A" :status "FORWARDED" :verdict :allowed}])
  (dc/refresh! *ds*)
  (is (= #{["phone" "google"]}
         (dc/reached-before (rc) [["phone" "google"] ["phone" "meta"] ["tv" "google"]] "1970-01-02")))
  (is (= #{} (dc/reached-before (rc) [["phone" "google"]] "1970-01-01")))
  (is (= #{} (dc/reached-before (rc) [] "1970-01-02"))))
