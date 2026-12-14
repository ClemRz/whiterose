(ns whiterose.domain.summary-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.domain.summary :as domain-summary]))

(deftest a-domain-summary-merges-and-ranks
  (is (= {:allowed {:domains [{:domain "b" :count 5}] :count 2 :requests 8}
          :blocked {:domains [] :count 0 :requests 0}}
         (domain-summary/summarize [{:domain "a" :verdict "allowed" :n 1}
                                    {:domain "b" :verdict "allowed" :n 5}
                                    {:domain "a" :verdict "allowed" :n 2}
                                    {:domain "a" :verdict "blocked" :n 0}
                                    {:domain "x" :verdict "other" :n 9}]
                                   1))
      "a domain's rows add up; zero counts and other verdicts are left out; ties by name"))

(deftest no-limit-lists-every-domain
  (is (= {:allowed {:domains [{:domain "b" :count 5} {:domain "a" :count 3}] :count 2 :requests 8}
          :blocked {:domains [{:domain "c" :count 1}] :count 1 :requests 1}}
         (domain-summary/summarize [{:domain "a" :verdict "allowed" :n 3}
                                    {:domain "b" :verdict "allowed" :n 5}
                                    {:domain "c" :verdict "blocked" :n 1}]
                                   nil))))

(deftest a-listed-domain-keeps-its-company
  (is (= {:allowed {:domains [{:domain "g.doubleclick.net" :count 3 :company "google"} {:domain "a.example" :count 1}]
                    :count 2 :requests 4}
          :blocked {:domains [] :count 0 :requests 0}}
         (domain-summary/summarize [{:domain "g.doubleclick.net" :verdict "allowed" :n 2 :company "google"}
                                    {:domain "g.doubleclick.net" :verdict "allowed" :n 1 :company "google"}
                                    {:domain "a.example" :verdict "allowed" :n 1 :company nil}]
                                   10))
      "a domain TrackerDB lists under no company has no :company"))

(deftest totals-count-each-domain-and-company-across-verdicts
  (is (= {:domains   {"g.doubleclick.net" 5 "ads.google.com" 2 "a.example" 1}
          :companies {"google" 7}}
         (domain-summary/totals [{:domain "g.doubleclick.net" :verdict "allowed" :n 2 :company "google"}
                                 {:domain "g.doubleclick.net" :verdict "blocked" :n 3 :company "google"}
                                 {:domain "ads.google.com" :verdict "blocked" :n 2 :company "google"}
                                 {:domain "a.example" :verdict "allowed" :n 1 :company nil}
                                 {:domain "a.example" :verdict "blocked" :n 0 :company nil}
                                 {:domain "x.example" :verdict "other" :n 9 :company nil}]))
      "allowed and blocked add up; zero counts and other verdicts are left out")
  (is (= {:domains {} :companies {}} (domain-summary/totals []))))

(deftest first-sightings-get-their-counts
  (is (= {:domains   [{:domain "a.example" :count 4} {:domain "gone.example" :count 0}]
          :companies [{:company "google" :name "Google" :count 7}]
          :device    nil}
         (domain-summary/count-firsts {:domains   [{:domain "a.example"} {:domain "gone.example"}]
                                       :companies [{:company "google" :name "Google"}]
                                       :device    nil}
                                      {:domains {"a.example" 4} :companies {"google" 7}}))
      "a domain or company the window does not count gets 0"))
