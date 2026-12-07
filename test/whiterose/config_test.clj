(ns whiterose.config-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [whiterose.config :as config]
            [whiterose.secret :as secret])
  (:import (java.io File)))

(defn- with-env [env f]
  (binding [config/*getenv* #(get env %)]
    (f)))

(deftest secrets-never-print
  (let [s (secret/secret "hunter2")]
    (is (= "hunter2" (secret/reveal s)))
    (is (not (str/includes? (pr-str {:password s}) "hunter2")))
    (is (not (str/includes? (str s) "hunter2")))
    (is (not (str/includes? (str {:password s}) "hunter2")))
    (is (nil? (secret/secret "  ")))))

(deftest read-secret-from-env-or-file
  (testing "the variable wins"
    (with-env {"PW" "from-env" "PW_FILE" "/nonexistent"}
      #(is (= "from-env" (secret/reveal (config/read-secret "PW"))))))
  (testing "else the file named by _FILE, trimmed"
    (let [f (doto (File/createTempFile "secret" ".txt") (.deleteOnExit))]
      (spit f "from-file\n")
      (with-env {"PW_FILE" (.getPath f)}
        #(is (= "from-file" (secret/reveal (config/read-secret "PW")))))))
  (testing "an unreadable file is an error naming the variable, not the value"
    (with-env {"PW_FILE" "/nonexistent/pw"}
      #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"PW_FILE" (config/read-secret "PW")))))
  (testing "unset is nil"
    (with-env {} #(is (nil? (config/read-secret "PW"))))))

(deftest dev-config-reads-and-checks
  (with-env {"WHITEROSE_PIHOLE_URL" "http://pi.hole" "WHITEROSE_TIMEZONE" "Europe/Paris"
             "WHITEROSE_HTTP_PORT" "9000"}
    #(let [cfg (config/check-config (config/read-config :dev))]
       (is (= 9000 (get-in cfg [:whiterose/http :port])))
       (is (= "127.0.0.1" (get-in cfg [:whiterose/http :host])))
       (is (= "Europe/Paris" (get-in cfg [:whiterose/clock :zone])))
       (is (nil? (get-in cfg [:whiterose/deco :base-url]))))))

(deftest invalid-config-names-variables-not-values
  (with-env {"WHITEROSE_HTTP_PORT" "99999" "WHITEROSE_TIMEZONE" "Mars/Base"
             "WHITEROSE_DECO_URL" "http://192.0.2.1"}
    #(let [e (try (config/check-config (config/read-config :dev)) nil
                  (catch clojure.lang.ExceptionInfo e e))]
       (is (some? e))
       (is (= ["WHITEROSE_DECO_PASSWORD" "WHITEROSE_HTTP_PORT" "WHITEROSE_TIMEZONE"]
              (:problems (ex-data e))))
       (is (not (str/includes? (ex-message e) "99999"))))))

(deftest group-names
  (is (= {"616891162" "IoT" "42" "Kids room"} (config/parse-group-names " 616891162=IoT, 42 = Kids room ")))
  (is (= {} (config/parse-group-names "")))
  (is (nil? (config/parse-group-names "616891162")) "an id without a name is malformed"))

(deftest device-names
  (is (= {"c0:06:c3:51:a8:54" "Main Deco" "60:ab:14:a1:8c:01" "Kids' printer"}
         (config/parse-device-names " C0-06-C3-51-A8-54 = Main Deco, 60:ab:14:a1:8c:01=Kids' printer ")))
  (is (= {} (config/parse-device-names "")))
  (is (nil? (config/parse-device-names "c0:06:c3:51:a8:54")) "a MAC without a name is malformed")
  (is (nil? (config/parse-device-names "not-a-mac=Main Deco"))))

(deftest isolated-macs
  (is (= #{"60:ab:14:a1:8c:01"} (config/parse-macs " 60-AB-14-A1-8C-01 ")))
  (is (= #{} (config/parse-macs "")))
  (is (nil? (config/parse-macs "60:ab, not-a-mac"))))
