(ns whiterose.view-range-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [whiterose.view-range :as vr])
  (:import (java.time LocalDate ZoneId)))

(def zone (ZoneId/of "America/Merida"))           ; UTC-6, no DST
(def now 1796235024)                               ; Wed, Dec 2 2026 12:10:24 local
(def dec-1 (first (vr/day-bounds (LocalDate/parse "2026-12-01") zone)))

(deftest default-view-is-the-last-24-hours
  (let [v (vr/view {} zone now)]
    (is (= :last24 (:mode v)))
    (is (= 86400 (- (:to v) (:from v))))
    (is (zero? (mod (:to v) 60)))
    (is (> (:to v) now))
    (is (= [60 1440] [(:bucket v) (:bars v)]))))

(deftest day-view
  (let [v (vr/view {"day" "2026-12-01"} zone now)]
    (is (= :day (:mode v)))
    (is (= [dec-1 (+ dec-1 86400)] [(:from v) (:to v)]))
    (is (= "Tue, Dec 1 · 00:00–24:00" (vr/range-label zone (:from v) (:to v))))))

(deftest days-follow-daylight-saving
  (let [ny (ZoneId/of "America/New_York")
        [f t] (vr/day-bounds (LocalDate/parse "2026-03-08") ny)]
    (is (= (* 23 3600) (- t f)) "spring forward: a 23-hour day")
    (is (<= (:bars (vr/view {"day" "2026-03-08"} ny now)) 1440))))

(deftest bad-parameters-fall-back
  (testing "a future day shows the last 24 h"
    (is (= :last24 (:mode (vr/view {"day" "2027-01-01"} zone now)))))
  (testing "garbage is ignored"
    (is (= :last24 (:mode (vr/view {"day" "yesterday" "from" "x" "to" "y"} zone now))))
    (is (false? (:zoomed? (vr/view {"day" "2026-12-01" "from" "9" "to" "1"} zone now))))))

(deftest zoom-is-clamped-snapped-and-bounded
  (let [v (vr/view {"day" "2026-12-01" "from" (str (+ dec-1 3601)) "to" (str (+ dec-1 7199))} zone now)]
    (is (:zoomed? v))
    (is (= [(+ dec-1 3600) (+ dec-1 7200)] [(:from v) (:to v)]) "snapped outward to minutes"))
  (testing "a zoom under 5 minutes is refused"
    (is (false? (:zoomed? (vr/view {"day" "2026-12-01" "from" (str dec-1) "to" (str (+ dec-1 120))} zone now)))))
  (testing "a zoom past the day is clamped to it"
    (let [v (vr/view {"day" "2026-12-01" "from" (str (- dec-1 999)) "to" (str (+ dec-1 600))} zone now)]
      (is (= dec-1 (:from v))))))

(deftest a-dragged-day-is-a-moved-base
  (let [b0   (- dec-1 10800)
        b1   (+ dec-1 75600)
        base (str b0 "-" b1)]
    (testing "a whole day dragged 3 hours back is its own range, on the day of its middle"
      (let [v (vr/view {"base" base} zone now)
            l (vr/links v)]
        (is (:moved? v))
        (is (false? (:zoomed? v)) "still zoomed out")
        (is (= [b0 b1] [(:from v) (:to v)] (:base v)))
        (is (= :day (:mode v)))
        (is (= (LocalDate/parse "2026-12-01") (:day v)))
        (is (= "Mon, Nov 30 21:00 – Tue, Dec 1 21:00" (vr/range-label zone (:from v) (:to v))))
        (is (= (str "?base=" base) (:self l)))
        (is (nil? (:zoom-out l)) "nothing to zoom out of")
        (is (nil? (:reset l)) "nor to reset")
        (is (= "?day=2026-11-30" (:prev-day l)) "the day links go back to the calendar")
        (is (= "?" (vr/pan-prefix v)))))
    (testing "a zoom inside it keeps it, so Zoom out and Reset zoom keep the move"
      (let [v (vr/view {"base" base "from" (str (- dec-1 3600)) "to" (str dec-1)} zone now)
            l (vr/links v)]
        (is (:zoomed? v))
        (is (= [(- dec-1 3600) dec-1] [(:from v) (:to v)]) "across midnight")
        (is (= (str "?base=" base) (:reset l)))
        (is (= (str "?base=" base "&from=" (- dec-1 5400) "&to=" (+ dec-1 1800)) (:zoom-out l)))
        (is (= (str "?base=" base "&") (vr/zoom-prefix v)))))
    (testing "a zoom is clamped to it"
      (is (= b0 (:from (vr/view {"base" base "from" (str (- b0 999)) "to" (str (+ b0 3600))} zone now)))))
    (testing "it replaces the day"
      (is (= (LocalDate/parse "2026-12-01") (:day (vr/view {"day" "2026-11-01" "base" base} zone now))))))
  (testing "a base past now slides back to end with the current minute"
    (let [v (vr/view {"base" (str (- now 80000) "-" (+ now 4600))} zone now)]
      (is (:moved? v))
      (is (= [1796150460 1796235060] (:base v)) "the span is kept")))
  (testing "a base dragged up to now is the last 24 h"
    (let [v (vr/view {"base" (str (- now 80000) "-" (+ now 6400))} zone now)]
      (is (= :last24 (:mode v)))
      (is (false? (:moved? v)))
      (is (= "" (:self (vr/links v))))))
  (testing "a base on a calendar day is that day"
    (let [v (vr/view {"base" (str dec-1 "-" (+ dec-1 86400))} zone now)]
      (is (false? (:moved? v)))
      (is (= "?day=2026-12-01" (:self (vr/links v))))))
  (testing "a base shorter than 23 hours or longer than 25 is ignored"
    (is (false? (:moved? (vr/view {"base" (str dec-1 "-" (+ dec-1 3600))} zone now))))
    (is (false? (:moved? (vr/view {"base" (str dec-1 "-" (+ dec-1 90060))} zone now))))))

(deftest links
  (let [day (vr/view {"day" "2026-12-01"} zone now)
        l   (vr/links day)]
    (is (= "?day=2026-11-30" (:prev-day l)))
    (is (= "?day=2026-12-02" (:next-day l)))
    (is (nil? (:zoom-out l)))
    (is (nil? (:next-day (vr/links (vr/view {"day" "2026-12-02"} zone now)))) "no next day after today"))
  (testing "zoom out doubles the window around its middle, back to the base at the end"
    (let [z (vr/view {"day" "2026-12-01" "from" (str (+ dec-1 36000)) "to" (str (+ dec-1 39600))} zone now)]
      (is (= (str "?day=2026-12-01&from=" (+ dec-1 34200) "&to=" (+ dec-1 41400)) (:zoom-out (vr/links z))))
      (is (= "?day=2026-12-01" (:reset (vr/links z)))))
    (let [z (vr/view {"day" "2026-12-01" "from" (str dec-1) "to" (str (+ dec-1 50000))} zone now)]
      (is (= "?day=2026-12-01" (:zoom-out (vr/links z)))))))

(deftest the-open-device-follows-every-link
  (let [mac "86:91:de:5a:d0:f5"
        f   (+ dec-1 36000)
        t   (+ dec-1 39600)
        z   (vr/view {"day" "2026-12-01" "from" (str f) "to" (str t) "open" mac} zone now)
        l   (vr/links z)]
    (is (= mac (:open z)))
    (is (= (str "?day=2026-11-30&open=" mac) (:prev-day l)))
    (is (= (str "?open=" mac) (:last-24h l)))
    (is (= (str "?day=2026-12-01&open=" mac) (:reset l)))
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac) (:self l)))
    (is (= (str "?day=2026-12-01&from=" f "&to=" t) (:close l)) "closing keeps the window")
    (is (= (str "?day=2026-12-01&open=" mac "&") (vr/zoom-prefix z)) "drag-zoom keeps it open")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=ip:10.0.0.9") (vr/open-query z "ip:10.0.0.9"))))
  (testing "only device keys are accepted"
    (is (nil? (:open (vr/view {"open" "<script>"} zone now))))
    (is (nil? (:open (vr/view {"open" "86:91:DE:5A:D0:F5"} zone now))) "MACs are stored lower case")
    (is (= "ip:fe80::1" (:open (vr/view {"open" "ip:fe80::1"} zone now))))))

(deftest tags-filter-the-view-and-follow-the-links
  (let [v (vr/view {"day" "2026-12-01" "tag" ["deco:Living Room" "network:home" "bogus:x" "deco:"]} zone now)]
    (is (= #{"deco:Living Room" "network:home"} (:tags v)) "known kinds with a value only")
    (is (= "?day=2026-11-30&tag=deco%3ALiving+Room&tag=network%3Ahome" (:prev-day (vr/links v))))
    (is (= "?day=2026-12-01&tag=network%3Ahome" (vr/tag-query v "deco:Living Room")) "a selected tag toggles off")
    (is (= "?day=2026-12-01&tag=deco%3ALiving+Room&tag=group%3A1&tag=network%3Ahome" (vr/tag-query v "group:1")))
    (is (= "?day=2026-12-01" (vr/untagged-query v))))
  (is (= #{"deco:Office"} (:tags (vr/view {"tag" "deco:Office"} zone now))) "a single tag is a string"))

(deftest the-text-filter-is-in-the-url-and-follows-every-link
  (let [mac "86:91:de:5a:d0:f5"
        f   (+ dec-1 36000)
        t   (+ dec-1 39600)
        v   (vr/view {"day" "2026-12-01" "from" (str f) "to" (str t) "open" mac
                      "tag" "deco:Office" "q" "  Kid's iPhone "} zone now)
        l   (vr/links v)
        tail "&tag=deco%3AOffice&q=Kid%27s+iPhone"]
    (is (= "Kid's iPhone" (:q v)) "trimmed")
    (is (= (str "?day=2026-11-30&open=" mac tail) (:prev-day l)))
    (is (= (str "?day=2026-12-02&open=" mac tail) (:next-day l)))
    (is (= (str "?open=" mac tail) (:last-24h l)))
    (is (= (str "?day=2026-12-01&open=" mac tail) (:reset l)))
    (is (str/ends-with? (:zoom-out l) tail))
    (is (= (str "?day=2026-12-01&open=" mac tail "&") (vr/zoom-prefix v)) "drag-zoom keeps it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t tail "&") (vr/pick-prefix v)) "a bar click keeps it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac "&q=Kid%27s+iPhone") (vr/tag-query v "deco:Office"))
        "tag pills keep it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac "&q=Kid%27s+iPhone") (vr/untagged-query v)))
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac "&tag=deco%3AOffice") (vr/unfiltered-query v)))
    (testing "the forms carry the rest of the view"
      (is (= [["open" mac] ["tag" "deco:Office"] ["q" "Kid's iPhone"]]
             (vr/query-pairs (vr/day-form-params v)))
          "the day picker keeps the device, tags and text filter")
      (is (= [["day" "2026-12-01"] ["from" (str f)] ["to" (str t)] ["open" mac] ["tag" "deco:Office"]]
             (vr/query-pairs (vr/filter-form-params v)))
          "the text filter keeps the whole view but its own q")))
  (testing "a blank, too long or control-character q is no filter"
    (is (nil? (:q (vr/view {"q" "   "} zone now))))
    (is (nil? (:q (vr/view {"q" (apply str (repeat 101 "a"))} zone now))))
    (is (nil? (:q (vr/view {"q" "a\nb"} zone now))))
    (is (= "" (:last-24h (vr/links (vr/view {"q" ""} zone now)))))))

(deftest a-picked-bar-narrows-the-open-device
  (let [mac "86:91:de:5a:d0:f5"
        m   (+ dec-1 36000)
        sel (str m "-" (+ m 60))
        v   (vr/view {"day" "2026-12-01" "open" mac "sel" sel "tag" "deco:Office"} zone now)
        l   (vr/links v)]
    (is (= [m (+ m 60)] (:sel v)))
    (is (= (str "?day=2026-12-01&open=" mac "&sel=" sel "&tag=deco%3AOffice") (:self l)))
    (is (= (str "?day=2026-12-01&open=" mac "&tag=deco%3AOffice") (:unsel l)) "back to the whole window")
    (is (= "?day=2026-12-01&tag=deco%3AOffice" (:close l)) "closing drops the bar too")
    (is (= (str "?day=2026-12-01&open=" mac "&tag=deco%3AOffice") (:reset (vr/links (assoc v :zoomed? true))))
        "zoom links drop it")
    (is (= (str "?day=2026-12-02&open=" mac "&tag=deco%3AOffice") (:next-day l)) "day links drop it")
    (is (= "?day=2026-12-01&tag=deco%3AOffice&" (vr/pick-prefix v)))
    (is (= (str "?day=2026-12-01&open=ip:10.0.0.9&sel=" sel "&tag=deco%3AOffice") (vr/open-query v "ip:10.0.0.9"))
        "another device's domains, same bar"))
  (testing "a bar outside the window, too short, or without an open device is ignored"
    (is (nil? (:sel (vr/view {"day" "2026-12-01" "open" "86:91:de:5a:d0:f5" "sel" "1-61"} zone now))))
    (is (nil? (:sel (vr/view {"day" "2026-12-01" "open" "86:91:de:5a:d0:f5"
                              "sel" (str dec-1 "-" (+ dec-1 30))} zone now))))
    (is (nil? (:sel (vr/view {"day" "2026-12-01" "sel" (str dec-1 "-" (+ dec-1 60))} zone now))))))

(deftest ticks-align-to-the-local-clock
  (let [ts (vr/ticks zone dec-1 (+ dec-1 86400))]
    (is (= "Tue, Dec 1" (:label (first ts))))
    (is (= "02:00" (:label (second ts))))
    (is (<= (count ts) 12)))
  (let [ts (vr/ticks zone (+ dec-1 600) (+ dec-1 2400))]
    (is (= ["00:10" "00:15" "00:20" "00:25" "00:30" "00:35"] (mapv :label ts)))))

(deftest bucket-seconds
  (is (= 60 (vr/bucket-seconds 86400)))
  (is (= 120 (vr/bucket-seconds 86401)))
  (is (= 420 (vr/bucket-seconds (* 7 86400)))))

(deftest a-day-before-the-history
  (let [zone (java.time.ZoneId/of "UTC")
        day  (java.time.LocalDate/parse "2026-11-24")
        end  (second (vr/day-bounds day zone))]
    (is (vr/before-history? day zone end) "ends exactly when the history starts")
    (is (not (vr/before-history? day zone (dec end))))
    (is (vr/before-history? day zone nil) "nothing fetched")
    (is (= #{"flag:looked-up"} (vr/parse-tags "flag:looked-up")))))

(deftest a-pivot-is-in-the-url-and-follows-every-link
  (let [mac "86:91:de:5a:d0:f5"
        f   (+ dec-1 36000)
        t   (+ dec-1 39600)
        v   (vr/view {"day" "2026-12-01" "from" (str f) "to" (str t) "open" mac
                      "domain" "Graph.Facebook.com." "tag" "deco:Office"} zone now)
        l   (vr/links v)
        tail "&domain=graph.facebook.com&tag=deco%3AOffice"]
    (is (= "graph.facebook.com" (:domain v)) "lower case, no trailing dot")
    (is (nil? (:company v)))
    (is (= (str "?day=2026-11-30&open=" mac tail) (:prev-day l)) "day links keep it")
    (is (= (str "?open=" mac tail) (:last-24h l)))
    (is (= (str "?day=2026-12-01&open=" mac tail) (:reset l)) "zoom links keep it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t tail) (:close l)) "closing the device keeps it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t tail "&") (vr/pick-prefix v)) "a bar click keeps it")
    (is (= (str "?day=2026-12-01&open=" mac tail "&") (vr/zoom-prefix v)))
    (is (= (str "?open=" mac tail "&") (vr/pan-prefix v)) "a drag keeps it")
    (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac "&domain=graph.facebook.com") (vr/tag-query v "deco:Office")))
    (is (= [["open" mac] ["domain" "graph.facebook.com"] ["tag" "deco:Office"]]
           (vr/query-pairs (vr/day-form-params v)))
        "the day picker carries it")
    (is (some #{["domain" "graph.facebook.com"]} (vr/query-pairs (vr/filter-form-params v))) "the text filter too")
    (testing "pivoting keeps the window and filters, closes the device"
      (is (= (str "?day=2026-12-01&from=" f "&to=" t "&company=meta&tag=deco%3AOffice")
             (vr/pivot-query v {:company "meta"})))
      (is (= (str "?day=2026-12-01&from=" f "&to=" t "&tag=deco%3AOffice&") (vr/pivot-prefix v)))
      (is (= (str "?day=2026-12-01&from=" f "&to=" t "&open=" mac "&tag=deco%3AOffice") (vr/unpivot-query v))
          "back to every device"))
    (is (= "?" (vr/pivot-prefix (vr/view {} zone now))))))

(deftest a-company-pivot-and-bad-pivots
  (let [v (vr/view {"company" "the_trade-desk.1"} zone now)]
    (is (= "the_trade-desk.1" (:company v)))
    (is (= "?company=the_trade-desk.1" (:self (vr/links v)))))
  (testing "a domain wins over a company"
    (let [v (vr/view {"domain" "a.example" "company" "google"} zone now)]
      (is (= ["a.example" nil] [(:domain v) (:company v)]))))
  (testing "malformed values are no pivot"
    (is (nil? (:domain (vr/view {"domain" "<script>"} zone now))))
    (is (nil? (:domain (vr/view {"domain" "a b.example"} zone now))))
    (is (nil? (:domain (vr/view {"domain" ""} zone now))))
    (is (nil? (:domain (vr/view {"domain" ["a.example" "b.example"]} zone now))) "one domain only")
    (is (nil? (:company (vr/view {"company" "goo gle"} zone now))))
    (is (nil? (:company (vr/view {"company" "_google"} zone now))))
    (is (nil? (:company (vr/view {"company" (apply str (repeat 81 "a"))} zone now))))
    (is (= "" (:self (vr/links (vr/view {"domain" "<x>" "company" "&"} zone now))))))
  (testing "values are encoded in links"
    (is (= "?company=a.b%2Bc" (vr/query-string {:company "a.b+c"})))))
