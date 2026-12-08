(ns whiterose.domain.info-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.domain.info :as di]
            [whiterose.source.trackerdb :as trackerdb]
            [whiterose.store.trackerdb :as store]
            [whiterose.test-db :refer [*ds* with-db]]))

(use-fixtures :each with-db)

(def sample
  "A small TrackerDB in the release's shape."
  {"categories"    {"advertising" {"name" "Advertising" "description" "Ads that track."}
                    "hosting"     {"name" "Hosting"}}
   "organizations" {"google" {"name" "Google" "description" "A search company." "website_url" "https://google.com"
                              "country" "US"}}
   "patterns"      {"google_ads" {"name" "Google Ads" "category" "advertising" "organization" "google"}
                    "cdn"        {"name" "Some CDN" "category" "hosting" "organization" nil}
                    "broken"     {"category" "hosting"}}
   "domains"       {"doubleclick.net" "google_ads" "g.doubleclick.net" "google_ads" "cdnhost.example" "cdn"
                    "" "cdn"}})

(defn- load! [] (with-redefs [store/min-domains 1] (store/import! *ds* sample "file:test" 1000)))

(deftest which-names-are-public
  (is (di/domain? "dit.whatsapp.net"))
  (is (not (di/domain? "a b.com")))
  (is (not (di/domain? "<script>")))
  (is (some? (di/local-note "10.43.21.100.in-addr.arpa")))
  (is (some? (di/local-note "_dns.resolver.arpa")))
  (is (some? (di/local-note "printer.lan")))
  (is (some? (di/local-note "raspi4")))
  (is (nil? (di/local-note "dit.whatsapp.net"))))

(deftest parent-domains
  (is (= "whatsapp.net" (di/parent-domain "dit.whatsapp.net")))
  (is (= "bbc.co.uk" (di/parent-domain "news.bbc.co.uk")))
  (is (nil? (di/parent-domain "whatsapp.net"))))

(deftest a-domain-matches-its-closest-listed-parent
  (is (= 3 (load!)) "malformed entries are left out")
  (is (= {:matched "g.doubleclick.net" :service "Google Ads" :category "Advertising"
          :category-description "Ads that track." :company-id "google" :company "Google" :company-description "A search company."
          :company-url "https://google.com" :country "US"}
         (store/lookup *ds* "securepubads.G.doubleclick.net")))
  (is (= {:matched "cdnhost.example" :service "Some CDN" :category "Hosting"}
         (store/lookup *ds* "a.b.cdnhost.example")))
  (is (nil? (store/lookup *ds* "example.com")))
  (is (= ["a.b.example.com" "b.example.com" "example.com"] (store/suffixes "a.b.example.com"))))

(deftest info-for-the-tooltip
  (load!)
  (is (= {:domain "x.g.doubleclick.net" :parent "doubleclick.net" :source {:imported-at 1000.0}}
         (dissoc (di/info *ds* "X.g.doubleclick.net.") :tracker)))
  (is (= "Google Ads" (get-in (di/info *ds* "x.g.doubleclick.net") [:tracker :service])))
  (testing "local names are explained, not looked up"
    (let [i (di/info *ds* "100.21.43.10.in-addr.arpa")]
      (is (string? (:local i)))
      (is (not (contains? i :tracker))))))

(deftest imports-replace-and-refuse-tiny-data
  (load!)
  (is (thrown? clojure.lang.ExceptionInfo (store/import! *ds* {"domains" {"a.example" "cdn"}} "file:bad" 2000)))
  (is (some? (store/lookup *ds* "doubleclick.net")) "a refused import keeps the data"))

(deftest refreshes-monthly-and-survives-failures
  (is (trackerdb/due? nil nil 0))
  (is (not (trackerdb/due? 1000 nil (+ 1000 86400))) "imported a day ago")
  (is (trackerdb/due? 1000 nil (+ 1000 trackerdb/refresh-seconds)))
  (is (not (trackerdb/due? nil 5000 (+ 5000 60))) "a failed attempt waits a day")
  (let [calls (atom 0)]
    (with-redefs [trackerdb/download (fn [_] (swap! calls inc) sample)
                  store/min-domains  1]
      (is (= 3 (trackerdb/refresh-if-due! *ds* "https://example.test/t.json" 1000)))
      (is (nil? (trackerdb/refresh-if-due! *ds* "https://example.test/t.json" 2000)) "not due")
      (is (nil? (trackerdb/refresh-if-due! *ds* "off" 99999999)))
      (is (= 1 @calls))))
  (with-redefs [trackerdb/download (fn [_] (throw (ex-info "HTTP 503" {:type :trackerdb/error})))]
    (is (nil? (trackerdb/refresh-if-due! *ds* "https://example.test/t.json" 99999999)) "logged, not thrown")))
