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
                                             :from          (- now 3600) :to now
                                             :looked-up     [] :looked-up-by []}
                                            v zone)))))

(deftest the-control-says-which-lists-it-cannot-reach-whole
  (let [listed {:domains [{:domain "a.example" :count 3}] :count 1 :requests 3}]
    (testing "a list cut to its busiest rows"
      (let [p (panel {:blocked (assoc listed :count 342 :requests 900) :allowed listed})]
        (is (str/includes? p "Only the rows listed are ordered and filtered:"))
        (is (str/includes? p "<li>Blocked: the busiest 1 of 342</li>"))
        (is (not (str/includes? p "Allowed:")) "the whole Allowed list is listed")))
    (testing "no list cut, no note"
      (is (not (str/includes? (panel {:blocked listed :allowed listed}) "Only the rows listed"))))
    (testing "every order, As listed first and checked"
      (is (re-find #"<input checked=\"checked\" name=\"list-order\" type=\"radio\" value=\"listed\" />As listed</label>.*value=\"busiest\".*value=\"az\".*value=\"site\".*value=\"company\""
                   (panel {:blocked listed :allowed listed}))))))
