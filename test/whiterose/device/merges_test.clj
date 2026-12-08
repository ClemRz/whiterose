(ns whiterose.device.merges-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.device.merges :as dm]))

(def a "56:6c:6d:07:fb:fa")
(def b "b2:27:2e:8d:ce:7a")
(def c "06:f5:eb:0b:bb:04")

(defn- cycle-type [merges]
  (try (dm/resolve-chains merges) nil
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest a-merge-is-an-interval
  (let [ivs [{:mac b :device a :from 100 :to nil}]]
    (is (= ivs (dm/resolve-chains [{:mac b :into a :from 100 :to nil}])))
    (testing "from is inclusive, the device itself before"
      (is (= b (dm/device-at ivs b 99.999)))
      (is (= a (dm/device-at ivs b 100)))
      (is (= a (dm/device-at ivs b 1e12)) "open"))
    (is (= a (dm/device-at ivs a 50)) "the device it is merged into is itself")
    (is (= c (dm/device-at ivs c 150)) "an unrelated MAC is itself")))

(deftest a-closed-merge-ends-before-its-end
  (let [ivs (dm/resolve-chains [{:mac b :into a :from 100 :to 200}])]
    (is (= [{:mac b :device a :from 100 :to 200}] ivs))
    (is (= a (dm/device-at ivs b 199.9)))
    (is (= b (dm/device-at ivs b 200)) "to is exclusive: its own device again")))

(deftest an-undone-merge-never-applies
  (is (false? (dm/non-empty? {:from 100 :to 100})))
  (is (true? (dm/non-empty? {:from 100 :to nil})))
  (is (= [] (dm/resolve-chains [{:mac b :into a :from 100 :to 100}])))
  (testing "a merge undone and entered again"
    (is (= [{:mac b :device a :from 300 :to nil}]
           (dm/resolve-chains [{:mac b :into a :from 100 :to 100} {:mac b :into a :from 300 :to nil}])))))

(deftest chains-are-followed-over-time
  ;; C was B from 10 to 50; B is A from 30.
  (let [ivs (dm/resolve-chains [{:mac c :into b :from 10 :to 50} {:mac b :into a :from 30 :to nil}])]
    (is (= [{:mac c :device b :from 10 :to 30}
            {:mac c :device a :from 30 :to 50}
            {:mac b :device a :from 30 :to nil}]
           ivs)
        "by MAC, then time")
    (is (= b (dm/device-at ivs c 20)))
    (is (= a (dm/device-at ivs c 40)))
    (is (= c (dm/device-at ivs c 50)))
    (is (= #{b c} (dm/members ivs a)) "every MAC that is A at some time")
    (is (= #{c} (dm/members ivs b)))
    (is (= #{a b c} (dm/involved ivs))))
  (testing "pieces of the same device next to each other are one"
    (is (= [{:mac c :device a :from 0 :to nil}]
           (filter #(= c (:mac %))
                   (dm/resolve-chains [{:mac c :into b :from 0 :to nil}
                                       {:mac b :into a :from 0 :to 40}
                                       {:mac b :into a :from 40 :to nil}]))))))

(deftest a-device-cannot-become-part-of-itself
  (is (= :merge/cycle (cycle-type [{:mac a :into b :from 0 :to nil} {:mac b :into a :from 0 :to nil}])))
  (is (= :merge/cycle (cycle-type [{:mac a :into b :from 0 :to nil}
                                   {:mac b :into c :from 50 :to nil}
                                   {:mac c :into a :from 100 :to nil}]))
      "through a chain, once all three hold")
  (testing "the same MACs at times that do not meet are no cycle"
    (is (nil? (cycle-type [{:mac a :into b :from 0 :to 100} {:mac b :into a :from 100 :to nil}])))
    (let [ivs (dm/resolve-chains [{:mac a :into b :from 0 :to 100} {:mac b :into a :from 100 :to nil}])]
      (is (= b (dm/device-at ivs a 50)))
      (is (= a (dm/device-at ivs b 150))))))

(deftest a-card-lists-its-merged-addresses
  (let [ivs (dm/resolve-chains [{:mac b :into a :from 100 :to nil} {:mac c :into a :from 0 :to 80}])]
    (is (= [{:mac c :from 0 :to 80} {:mac b :from 100 :to nil}] (dm/periods ivs a)) "oldest first")
    (is (= [] (dm/periods ivs b)))
    (testing "what a device is now: itself and the MACs merged into it then"
      (is (= #{a b} (dm/current-macs ivs a 150)))
      (is (= #{a c} (dm/current-macs ivs a 50)))
      (is (= #{b} (dm/current-macs ivs b 150))))))

(deftest current-values-are-the-newest-of-a-device-s-macs
  (let [attrs {a {:deco {:value "Office" :last-seen 100} :network {:value "Home" :last-seen 100}}
               b {:deco {:value "Kitchen" :last-seen 200}}}]
    (is (= {:deco {:value "Kitchen" :last-seen 200} :network {:value "Home" :last-seen 100}}
           (dm/newest-attrs attrs [a b])))
    (is (= {} (dm/newest-attrs attrs [c])))))

(deftest a-merged-device-was-first-seen-with-its-first-mac
  (let [ivs (dm/resolve-chains [{:mac b :into a :from 0 :to nil} {:mac c :into a :from 500 :to nil}])]
    (is (= {a 10} (dm/first-seen ivs {a 50 b 10})) "the new address was seen first")
    (is (= {a 50 c 400} (dm/first-seen ivs {a 50 c 400}))
        "a MAC first seen before its merge is its own device then")))
