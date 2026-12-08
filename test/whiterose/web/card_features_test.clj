(ns whiterose.web.card-features-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.device-tags :as tags]
            [whiterose.web.card-features :as cf]))

(defn- flag-of [id] (:flag (first (filter #(= id (:id %)) cf/features))))

(def looked-up-flag (flag-of :lan-lookups))
(def unusual-hours-flag (flag-of :unusual-hours))
(def no-answer-flag (flag-of :retry-bursts))
(def flags (cf/flag-tags cf/features))

(deftest the-flags-are-those-of-the-features-in-their-order
  (is (= ["flag:unusual-hours" "flag:no-answer" "flag:looked-up"] (map :id flags)))
  (is (every? #(= :flag (:kind %)) flags)))

(deftest the-looked-up-flag-is-a-tag-of-the-window
  (is (= [looked-up-flag] (cf/flags cf/features {:looked-up [{:from "a" :ip "192.168.1.2"}]})))
  (is (= [] (cf/flags cf/features {:looked-up []})))
  (let [flagged [{:id "network:a" :kind :network :label "a"} looked-up-flag]]
    (is (tags/matches? ["flag:looked-up"] flagged))
    (is (not (tags/matches? ["flag:looked-up"] [{:id "network:a" :kind :network :label "a"}])))
    (is (= [(assoc looked-up-flag :count 1)
            {:id "network:a" :kind :network :label "a" :count 2}]
           (tags/facets [{:tags flagged} {:tags [{:id "network:a" :kind :network :label "a"}]}] [] flags))
        "flags come first"))
  (is (= [(assoc looked-up-flag :count 0)] (tags/facets [] ["flag:looked-up"] flags))
      "a selected flag no device has keeps its label"))

(deftest the-no-answer-flag-is-a-tag-of-the-window
  (is (= [no-answer-flag] (cf/flags cf/features {:retries [{:from 0 :to 60 :retried 8 :n 16}]})))
  (is (= [unusual-hours-flag no-answer-flag]
         (cf/flags cf/features {:unusual [{:from 0 :to 3600 :n 50 :quiet [1 6]}]
                                :retries [{:from 0 :to 60 :retried 8 :n 16}]})))
  (is (= [] (cf/flags cf/features {:retries []})))
  (is (= [(assoc no-answer-flag :count 0)] (tags/facets [] ["flag:no-answer"] flags))
      "a selected flag stays listed with no device"))

(deftest the-unusual-hours-flag-is-a-tag-of-the-window
  (is (= [unusual-hours-flag] (cf/flags cf/features {:unusual [{:from 0 :to 3600 :n 50 :quiet [1 6]}]})))
  (is (= [unusual-hours-flag looked-up-flag]
         (cf/flags cf/features {:looked-up [{:from "a" :ip "192.168.1.2"}]
                                :unusual   [{:from 0 :to 3600 :n 50 :quiet [1 6]}]}))
      "in the order of the features")
  (is (= [] (cf/flags cf/features {:unusual []})) "none, or still learning")
  (is (tags/matches? ["flag:unusual-hours"] [unusual-hours-flag]))
  (is (= [(assoc unusual-hours-flag :count 0)] (tags/facets [] ["flag:unusual-hours"] flags))
      "a selected flag no device has keeps its label"))

(def ^:private busy-flag {:id "flag:busy" :kind :flag :label "busy"})

(defn- test-features
  "Two features: one on the cards only, reading once per request and
  flagging; one on every list."
  [reads]
  [{:id     :busy
    :lists  #{:cards}
    :read   (fn [_] (swap! reads inc) #{"a"})
    :enrich (fn [_ busy devices] (mapv #(assoc % :busy? (contains? busy (:key %))) devices))
    :flag   busy-flag
    :flag?  :busy?}
   {:id     :named
    :lists  #{:cards :pivot :silent}
    :enrich (fn [{:keys [suffix]} _ devices] (mapv #(assoc % :name (str (:key %) suffix)) devices))}])

(deftest run-applies-the-features-of-a-list-then-their-flags
  (let [reads (atom 0)
        fs    (test-features reads)
        req   (cf/request fs {:suffix "!"})
        devs  [{:key "a" :tags [{:id "deco:Den" :kind :deco :label "Den"}]} {:key "b" :tags []}]]
    (is (= 0 @reads) "nothing read before a list needs it")
    (is (= [{:key "a" :tags [{:id "deco:Den" :kind :deco :label "Den"} busy-flag] :busy? true :name "a!"}
            {:key "b" :tags [] :busy? false :name "b!"}]
           (cf/run fs :cards req devs)))
    (is (= [{:key "a" :tags [{:id "deco:Den" :kind :deco :label "Den"}] :name "a!"}]
           (cf/run fs :silent req [(first devs)]))
        "a list runs only its features, and gets only their flags")
    (cf/run fs :cards req devs)
    (is (= 1 @reads) "a feature reads once per request, whatever the lists")
    (is (= #{"a"} (cf/read-of req :busy)))
    (is (nil? (cf/read-of req :named)) "nil for a feature that reads nothing")))
