(ns whiterose.view.trace-marks-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.view.trace-marks :as marks]))

(deftest entries-join-fields-then-entries
  (is (= "1|peak|a label;2|probe|another" (marks/encode [[1 :peak "a label"] [2 :probe "another"]])))
  (is (= "" (marks/encode []))))

(deftest separators-never-leak-from-a-field
  (is (= "1|2|a b c" (marks/encode [[1 2 "a;b|c"]])))
  (is (= "1|odd kind|x" (marks/encode [[1 "odd|kind" "x"]]))))

(deftest spans-are-from-to-and-their-label
  (is (= "10|20|ten to 20;30|40|thirty to 40"
         (marks/encode-spans #(str (if (= 10 (:from %)) "ten" "thirty") " to " (:to %))
                             [{:from 10 :to 20} {:from 30 :to 40}])))
  (testing "a label with a separator stays one entry"
    (is (= "10|20|a b" (marks/encode-spans (constantly "a;b") [{:from 10 :to 20}])))))
