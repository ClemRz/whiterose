(ns whiterose.web.pages.breakdown-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [whiterose.view.range :as vr]
            [whiterose.web.pages.breakdown :as breakdown])
  (:import (java.time ZoneId)))

(def ^:private zone (ZoneId/of "UTC"))

(deftest a-row-carries-what-the-page-orders-and-filters-it-by
  (is (= {:data-i 2 :data-name "fcm.googleapis.com" :data-n 9 :data-site "googleapis.com" :data-company "Google"}
         (breakdown/list-row 2 {:name "fcm.googleapis.com" :n 9 :domain "fcm.googleapis.com" :company "Google"}))
      "a domain: its site and company's name")
  (is (= {:data-i 0 :data-name "bbc.co.uk" :data-n 1 :data-site "bbc.co.uk"}
         (breakdown/list-row 0 {:name "bbc.co.uk" :n 1 :domain "bbc.co.uk"}))
      "a registrable domain is its own site; no company, no data-company")
  (is (= {:data-i 0 :data-name "printer" :data-n 1 :data-site "printer"}
         (breakdown/list-row 0 {:name "printer" :n 1 :domain "printer"}))
      "a single-label name is its own site")
  (is (= {:data-i 1 :data-name "Google" :data-n 4 :data-company "Google" :data-via "doubleclick.net"}
         (breakdown/list-row 1 {:name "Google" :n 4 :company "Google" :via "doubleclick.net"}))
      "a company: the domain it was reached via"))

(defn- panel [domains]
  (let [now 1765400000
        v   (vr/view {"open" "86:91:de:5a:d0:f5"} zone now)]
    (str (h/html (breakdown/breakdown-panel {:domains       domains
                                             :firsts        {:domains [] :companies []}
                                             :company-names {}
                                             :lists-key     "k1"
                                             :from          (- now 3600) :to now
                                             :looked-up     [] :looked-up-by []}
                                            v zone)))))

(deftest a-cut-list-has-the-control-fetch-every-row
  (let [listed {:domains [{:domain "a.example" :count 3}] :count 1 :requests 3}]
    (testing "a list cut to its busiest rows"
      (let [p (panel {:blocked (assoc listed :count 342 :requests 900) :allowed listed})]
        (is (str/includes? p "<div class=\"list-tools needs-js\" data-cut=\"true\" data-lists-key=\"k1\">"))
        (is (str/includes? p "<p class=\"cut\" hidden=\"hidden\" role=\"status\"></p>") "its status line, empty")
        (is (str/includes? p "and 341 more domains") "the panel still says what it leaves out")))
    (testing "no list cut, nothing to fetch"
      (is (str/includes? (panel {:blocked listed :allowed listed}) "<div class=\"list-tools needs-js\">")))
    (testing "every order, As listed first and checked"
      (is (re-find #"<input checked=\"checked\" name=\"list-order\" type=\"radio\" value=\"listed\" />As listed</label>.*value=\"busiest\".*value=\"az\".*value=\"site\".*value=\"company\""
                   (panel {:blocked listed :allowed listed}))))))

(deftest the-whole-lists-hold-every-row
  (let [v      (vr/view {"open" "86:91:de:5a:d0:f5"} zone 1765400000)
        firsts (mapv (fn [i] {:domain (str "d" i ".example") :verdict :allowed :at 1765390000 :exact? true :count 1})
                     (range 150))
        html   (str (h/html (breakdown/domain-lists
                             {:domains       {:blocked {:domains (mapv (fn [i] {:domain (str "b" i ".example") :count 1}) (range 250))
                                                        :count 250 :requests 250}
                                              :allowed {:domains [] :count 0 :requests 0}}
                              :firsts        {:domains firsts :companies []}
                              :company-names {}}
                             v zone)))]
    (is (= 250 (count (re-seq #"href=\"/\?domain=b\d+\.example\"" html))) "every blocked domain")
    (is (= 150 (count (re-seq #"href=\"/\?domain=d\d+\.example\"" html))) "every first sighting")
    (is (str/includes? html "data-heading=\"Blocked\"") "each list named by its heading")
    (is (str/includes? html "data-heading=\"First looked up\""))
    (is (not (str/includes? html "class=\"more\"")) "nothing left out")
    (is (not (str/includes? html "list-tools")) "the lists only")))
