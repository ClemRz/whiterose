(ns whiterose.device-tags-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.device-tags :as tags]))

(def ac "60:ab:14:a1:8c:01")
(def attrs {:network {:value "home_iot"} :group {:value "616891162"} :deco {:value "Library" :last-seen 100.0}})

(deftest tags-of-a-device
  (is (= [{:id "network:home_iot" :kind :network :label "home_iot"}
          {:id "group:616891162" :kind :group :label "IoT" :from-settings? true}
          {:id "deco:Library" :kind :deco :label "Library" :last-seen 100.0}
          {:id "isolated:yes" :kind :isolated :label "Isolated" :from-settings? true}]
         (tags/tags ac attrs {:group-names {"616891162" "IoT"} :isolated #{ac}})))
  (is (= {:id "group:616891162" :kind :group :label "#616891162"} (second (tags/tags ac attrs {})))
      "an unnamed group shows its id, which the Deco reported: not from settings")
  (is (= [] (tags/tags ac nil {}))))

(deftest filter-is-or-within-a-kind-and-across-kinds
  (let [ts (tags/tags ac attrs {})]
    (is (tags/matches? [] ts))
    (is (tags/matches? ["deco:Library" "deco:Office"] ts))
    (is (tags/matches? ["deco:Library" "network:home_iot"] ts))
    (is (not (tags/matches? ["deco:Library" "network:home"] ts)))
    (is (not (tags/matches? ["isolated:yes"] ts)))))

(deftest facets-count-devices
  (is (= [{:id "network:a" :kind :network :label "a" :count 2}
          {:id "deco:Office" :kind :deco :label "Office" :count 1}]
         (tags/facets [{:tags [{:id "deco:Office" :kind :deco :label "Office" :last-seen 1.0}
                               {:id "network:a" :kind :network :label "a"}]}
                       {:tags [{:id "network:a" :kind :network :label "a"}]}
                       {:tags []}]
                      [])))
  (is (= [{:id "deco:Den" :kind :deco :label "Den" :count 0}]
         (tags/facets [] ["deco:Den"]))
      "a selected tag no device has stays visible"))

(deftest the-looked-up-flag-is-a-tag-of-the-window
  (is (= [tags/looked-up-flag] (tags/flags {:looked-up [{:from "a" :ip "192.168.1.2"}]})))
  (is (= [] (tags/flags {:looked-up []})))
  (let [flagged [{:id "network:a" :kind :network :label "a"} tags/looked-up-flag]]
    (is (tags/matches? ["flag:looked-up"] flagged))
    (is (not (tags/matches? ["flag:looked-up"] [{:id "network:a" :kind :network :label "a"}])))
    (is (= [(assoc tags/looked-up-flag :count 1)
            {:id "network:a" :kind :network :label "a" :count 2}]
           (tags/facets [{:tags flagged} {:tags [{:id "network:a" :kind :network :label "a"}]}] []))
        "flags come first"))
  (is (= [(assoc tags/looked-up-flag :count 0)] (tags/facets [] ["flag:looked-up"]))
      "a selected flag no device has keeps its label"))

(deftest the-no-answer-flag-is-a-tag-of-the-window
  (is (= [tags/no-answer-flag] (tags/flags {:retries [{:from 0 :to 60 :retried 8 :n 16}]})))
  (is (= [tags/unusual-hours-flag tags/no-answer-flag]
         (tags/flags {:unusual [{:from 0 :to 3600 :n 50 :quiet [1 6]}] :retries [{:from 0 :to 60 :retried 8 :n 16}]})))
  (is (= [] (tags/flags {:retries []})))
  (is (= [(assoc tags/no-answer-flag :count 0)] (tags/facets [] ["flag:no-answer"]))
      "a selected flag stays listed with no device"))

(deftest the-unusual-hours-flag-is-a-tag-of-the-window
  (is (= [tags/unusual-hours-flag] (tags/flags {:unusual [{:from 0 :to 3600 :n 50 :quiet [1 6]}]})))
  (is (= [tags/looked-up-flag tags/unusual-hours-flag]
         (tags/flags {:looked-up [{:from "a" :ip "192.168.1.2"}] :unusual [{:from 0 :to 3600 :n 50 :quiet [1 6]}]})))
  (is (= [] (tags/flags {:unusual []})) "none, or still learning")
  (is (tags/matches? ["flag:unusual-hours"] [tags/unusual-hours-flag]))
  (is (= [(assoc tags/unusual-hours-flag :count 0)] (tags/facets [] ["flag:unusual-hours"]))
      "a selected flag no device has keeps its label"))
