(ns whiterose.view.card-groups-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.view.card-groups :as card-groups]))

(deftest the-group-parameter
  (is (= :wifi (card-groups/parse "wifi")))
  (is (= :presence (card-groups/parse " Presence ")) "any case, trimmed")
  (doseq [[s g] [["group" :group] ["deco" :deco] ["vendor" :vendor]]]
    (is (= g (card-groups/parse s))))
  (testing "anything else is no groups"
    (doseq [s [nil "" "none" "network" "wifi,deco" 3]]
      (is (nil? (card-groups/parse s)) (pr-str s))))
  (is (= "vendor" (card-groups/param :vendor)))
  (is (nil? (card-groups/param nil))))

(def ^:private cards
  "In their order (`?sort=`)."
  [{:key "a" :vendor "Apple, Inc." :presence {:state :offline}
    :tags [{:id "network:Home" :kind :network :label "Home"}
           {:id "group:2" :kind :group :label "Kids" :from-settings? true}
           {:id "deco:Office" :kind :deco :label "Office"}]}
   {:key "b" :vendor "Éclair Corp" :presence {:state :online}
    :tags [{:id "network:Guests" :kind :network :label "Guests"}
           {:id "deco:Living room" :kind :deco :label "Living room"}]}
   {:key "c" :vendor nil :presence nil :tags []}
   {:key "d" :vendor "apple, inc." :presence {:state :unknown :why "x"}
    :tags [{:id "network:Home" :kind :network :label "Home"}
           {:id "deco:Office" :kind :deco :label "Office"}
           {:id "isolated:yes" :kind :isolated :label "Isolated"}]}
   {:key "e" :vendor " " :presence {:state :online}
    :tags [{:id "network:home" :kind :network :label "home"}]}])

(defn- grouped [group]
  (mapv (fn [{:keys [id label devices]}] [id label (mapv :key devices)])
        (card-groups/arrange group cards)))

(deftest no-grouping-is-one-list
  (is (nil? (card-groups/arrange nil cards))))

(deftest groups-by-tag-a-to-z-other-last
  (is (= [["network:Guests" "Guests" ["b"]]
          ["network:Home" "Home" ["a" "d"]]
          ["network:home" "home" ["e"]]
          ["other" "Other" ["c"]]]
         (grouped :wifi))
      "two networks whose names differ by case stay apart, ties by id")
  (is (= [["group:2" "Kids" ["a"]] ["other" "Other" ["b" "c" "d" "e"]]] (grouped :group)))
  (is (= [["deco:Living room" "Living room" ["b"]]
          ["deco:Office" "Office" ["a" "d"]]
          ["other" "Other" ["c" "e"]]]
         (grouped :deco))))

(deftest presence-groups-online-offline-unknown
  (is (= [["online" "Online" ["b" "e"]]
          ["offline" "Offline" ["a"]]
          ["unknown" "Unknown" ["d"]]
          ["other" "Other" ["c"]]]
         (grouped :presence))
      "a card that is not a device's MAC has no presence"))

(deftest vendors-fold-case-and-accents
  (is (= [["vendor:apple, inc." "Apple, Inc." ["a" "d"]]
          ["vendor:eclair corp" "Éclair Corp" ["b"]]
          ["other" "Other" ["c" "e"]]]
         (grouped :vendor))
      "one group per vendor whatever its case, named as its first card has it; a blank vendor is Other"))

(deftest no-other-group-when-every-card-has-one
  (is (= ["online" "offline"]
         (mapv :id (card-groups/arrange :presence [{:presence {:state :offline}} {:presence {:state :online}}])))))

(deftest the-cards-keep-their-order-in-a-group
  (is (= ["d" "a"] (->> (card-groups/arrange :deco [(cards 3) (cards 0)]) first :devices (mapv :key)))))
