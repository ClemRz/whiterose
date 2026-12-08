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
