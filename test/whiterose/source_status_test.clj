(ns whiterose.source-status-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.source-status :as ss])
  (:import (java.net ConnectException UnknownHostException)
           (java.net.http HttpTimeoutException)))

(deftest error-kind-names-the-cause-without-its-message
  (is (= "timeout" (ss/error-kind (HttpTimeoutException. "request timed out"))))
  (is (= "connection-refused" (ss/error-kind (ConnectException. "Connection refused"))))
  (is (= "unknown-host" (ss/error-kind (UnknownHostException. "deco.lan"))))
  (is (= "login-rejected" (ss/error-kind (ex-info "Pi-hole refused the password" {:type :pihole/auth-failed :status 401}))))
  (is (= "login-rejected" (ss/error-kind (ex-info "The Deco refused the login" {:type :deco/error :step "login" :error-code -5002}))))
  (is (= "http-503" (ss/error-kind (ex-info "Pi-hole answered 503" {:type :pihole/http-error :status 503 :path "/queries"}))))
  (is (= "bad-answer" (ss/error-kind (ex-info "The Deco sent no JSON" {:type :deco/error :step "keys"}))))
  (testing "a wrapped cause is found"
    (is (= "timeout" (ss/error-kind (RuntimeException. "wrapped" (HttpTimeoutException. "x"))))))
  (testing "anything else is a plain error"
    (is (= "error" (ss/error-kind (IllegalStateException. "http://admin:hunter2@pi.hole"))))))

(deftest error-label-reads-each-kind
  (is (= "timed out" (ss/error-label "timeout")))
  (is (= "login rejected" (ss/error-label "login-rejected")))
  (is (= "answered HTTP 503" (ss/error-label "http-503")))
  (is (= "error" (ss/error-label "error")))
  (is (= "error" (ss/error-label nil))))

(deftest light-follows-the-last-outcome
  (is (= {:state :ok :at 200 :since 200 :error nil}
         (ss/light {:outcome "ok" :attempt-at 200 :ok-at 200})))
  (is (= {:state :failing :at 300 :since 200 :error "timeout"}
         (ss/light {:outcome "failed" :attempt-at 300 :ok-at 200 :error "timeout"})))
  (is (= :not-configured (:state (ss/light {:outcome "not-configured" :attempt-at 300}))))
  (is (= :unknown (:state (ss/light nil))) "before the first run"))

(deftest stale-since-flags-runs-that-stopped
  (let [records {:pihole {:outcome "ok" :attempt-at 1000} :deco {:outcome "failed" :attempt-at 900}}]
    (is (nil? (ss/stale-since records 1900 300)) "three intervals is not yet stale")
    (is (= 1000 (ss/stale-since records 1901 300)))
    (is (nil? (ss/stale-since records 99999 nil)) "no schedule: never stale")
    (is (nil? (ss/stale-since {} 99999 300)) "before the first run")))
