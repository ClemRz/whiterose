(ns whiterose.device.tags-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.device.tags :as tags]))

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
                      []
                      [])))
  (is (= [{:id "deco:Den" :kind :deco :label "Den" :count 0}]
         (tags/facets [] ["deco:Den"] []))
      "a selected tag no device has stays visible"))
