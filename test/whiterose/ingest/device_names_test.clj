(ns whiterose.ingest.device-names-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.ingest.device-names :as device-names])
  (:import (java.io File)))

(deftest parses-one-device-per-line
  (is (= {:names    {"c0:06:c3:51:a8:54" "Main Deco" "60:ab:14:a1:8c:01" "Kids' printer"}
          :problems []}
         (device-names/parse (str "# Deco units\n"
                                  "  C0-06-C3-51-A8-54   Main Deco  \n"
                                  "\n"
                                  "60:ab:14:a1:8c:01\tKids' printer\n")))))

(deftest names-keep-their-inner-spaces-and-hashes
  (is (= {"60:ab:14:a1:8c:01" "Office  printer #2"}
         (:names (device-names/parse "60:ab:14:a1:8c:01 Office  printer #2")))))

(deftest blank-text-has-no-names
  (is (= {:names {} :problems []} (device-names/parse "")))
  (is (= {:names {} :problems []} (device-names/parse nil)))
  (is (= {:names {} :problems []} (device-names/parse "# only a comment\n\n"))))

(deftest problems-name-the-line-not-its-content
  (is (= ["line 1: not a MAC address"
          "line 2: a MAC without a name"
          "line 4: MAC already named above"]
         (:problems (device-names/parse (str "Main Deco c0:06:c3:51:a8:54\n"
                                             "c0:06:c3:51:a8:54\n"
                                             "c0:06:c3:51:a8:54 Main Deco\n"
                                             "C0-06-C3-51-A8-54 Other\n"))))))

(deftest reads-a-file
  (testing "no path is no names"
    (is (= {:names {} :problems []} (device-names/read-file nil))))
  (testing "a missing file is a problem"
    (is (= ["cannot read the file"] (:problems (device-names/read-file "/nonexistent/device-names.txt")))))
  (testing "a file is parsed"
    (let [f (doto (File/createTempFile "device-names" ".txt") (.deleteOnExit))]
      (spit f "c0:06:c3:51:a8:54 Main Deco\n")
      (is (= {"c0:06:c3:51:a8:54" "Main Deco"} (:names (device-names/read-file (.getPath f))))))))
