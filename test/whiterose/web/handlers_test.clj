(ns whiterose.web.handlers-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [whiterose.ingest-schedule :as schedule]
            [whiterose.secret :as secret]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.store.devices :as devices]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.lookups :as lookups]
            [whiterose.test-db :refer [*ds* with-db]]
            [whiterose.web.basic-auth :as basic-auth]
            [whiterose.web.handlers :as handlers])
  (:import (java.time ZoneId)
           (java.util Base64)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def mac "86:91:de:5a:d0:f5")

(defn- deps []
  {:ds *ds* :zone zone :ingest {:status (atom {:running? false})}})

(defn- seed! []
  (let [now (quot (System/currentTimeMillis) 1000)]
    (devices/seen! *ds* {:mac mac :vendor "Apple, Inc." :at now})
    (devices/named! *ds* {:mac mac :name "MacBook <Pro>" :source :deco :at now})
    (lookups/insert! *ds* zone [{:id 1 :at (- now 120.0) :client-ip "192.168.68.102" :device mac
                                 :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (state/put! *ds* :fetched-from (- now 86400))
    (state/put! *ds* :fetched-until now)))

(deftest page-renders-devices-escaped-with-the-csp-nonce
  (seed!)
  (let [{:keys [status body]} ((handlers/page (deps)) {:query-params {} :csp-nonce "n0nce"})]
    (is (= 200 status))
    (is (str/includes? body "MacBook &lt;Pro&gt;") "names are HTML-escaped")
    (is (str/includes? body "<wr-chart"))
    (is (str/includes? body "nonce=\"n0nce\""))
    (is (str/includes? body "data-on:wr-navigate"))))

(deftest view-is-a-datastar-patch
  (seed!)
  (let [{:keys [status headers body]} ((handlers/view (deps)) {:query-params {}})]
    (is (= 200 status))
    (is (= "text/event-stream" (get headers "Content-Type")))
    (is (str/starts-with? body "event: datastar-patch-elements"))
    (is (str/includes? body "id=\"view\""))))

(deftest the-open-device-lists-its-domains
  (seed!)
  (let [closed (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))
        open   (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))]
    (is (str/includes? closed (str "href=\"/?open=" mac "\"")) "the toggle opens it")
    (is (not (str/includes? closed "a.example")))
    (is (str/includes? open "aria-expanded=\"true\""))
    (is (str/includes? open "<span class=\"domain\" tabindex=\"0\">a.example</span>") "focusable, for its tooltip")
    (is (str/includes? open "Blocked"))
    (is (str/includes? open "None.") "no blocked domains")))

(deftest tags-show-as-pills-and-filter
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (attrs/observe! *ds* {:mac mac :attr :deco :value "Living Room" :at now})
    (attrs/observe! *ds* {:mac mac :attr :group :value "616891162" :at now}))
  (let [deps  (assoc (deps) :group-names {"616891162" "IoT"} :isolated #{mac})
        body  #(:body ((handlers/page deps) {:query-params % :csp-nonce "n"}))
        all   (body {})
        other (body {"tag" "deco:Office"})
        same  (body {"tag" ["deco:Living Room" "isolated:yes"]})]
    (is (str/includes? all "href=\"/?tag=deco%3ALiving+Room\""))
    (is (str/includes? all "<span class=\"kind\">Group</span>IoT"))
    (is (str/includes? all ">Isolated<"))
    (is (not (str/includes? other "<wr-chart")) "filtered out")
    (is (str/includes? other "No device has these tags"))
    (is (str/includes? same "<wr-chart"))
    (is (str/includes? same "Clear tags"))))

(deftest domain-info-validates-and-answers-json
  (let [h (handlers/domain-info (deps))]
    (is (= 400 (:status (h {:query-params {:d "not a domain"}}))))
    (let [{:keys [status body]} (h {:query-params {:d "example.com"}})]
      (is (= 200 status))
      (is (str/includes? body "\"domain\":\"example.com\"")))))

(deftest a-device-looking-up-home-addresses-is-flagged
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (lookups/insert! *ds* zone [{:id 9 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "123.68.168.192.in-addr.arpa" :qtype "PTR" :status "CACHE"
                                 :verdict :allowed}]))
  (let [body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))]
    (is (str/includes? (body {}) "<span class=\"kind\">Looked up</span>1 home device"))
    (let [open (body {"open" mac})]
      (is (str/includes? open "Home devices it looked up"))
      (is (str/includes? open "Unknown device<span class=\"ip\"> 192.168.68.123</span>")))))

(deftest a-picked-bar-lists-only-its-domains
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        m    (* 60 (quot (- now 600) 60))]
    (lookups/insert! *ds* zone [{:id 7 :at (+ m 5.0) :client-ip "192.168.68.102" :device mac
                                 :domain "picked.example" :qtype "A" :status "GRAVITY" :verdict :blocked}])
    (let [body (:body ((handlers/page (deps)) {:query-params {"open" mac "sel" (str m "-" (+ m 60))}
                                               :csp-nonce "n"}))]
      (is (str/includes? body "picked.example"))
      (is (not (str/includes? body ">a.example<")) "the lookup two minutes ago is outside the bar")
      (is (str/includes? body "Whole window"))
      (is (str/includes? body (str "data-sel-from=\"" m "\""))))))

(deftest empty-history-says-so
  (let [{:keys [body]} ((handlers/page (deps)) {:query-params {} :csp-nonce "n"})]
    (is (str/includes? body "No history fetched for this period."))))

(deftest healthz
  (let [{:keys [status body]} ((handlers/healthz (deps)) {})]
    (is (= 200 status))
    (is (str/includes? body "\"db\":\"ok\""))))

(deftest ingest-now-refuses-while-running
  (let [component {:status (atom {:running? true})}]
    (is (false? (schedule/request-run! component)))
    (is (= 409 (:status ((handlers/ingest-now {:ingest component}) {}))))))

(defn- basic [user pw]
  (str "Basic " (.encodeToString (Base64/getEncoder) (.getBytes (str user ":" pw) "UTF-8"))))

(deftest basic-auth
  (let [pw (secret/secret "s3cret")]
    (is (basic-auth/authorized? pw (basic "anyone" "s3cret")))
    (is (not (basic-auth/authorized? pw (basic "anyone" "wrong"))))
    (is (not (basic-auth/authorized? pw nil)))
    (is (not (basic-auth/authorized? pw "Basic !!!")))
    (testing "the interceptor answers 401 except on /healthz"
      (let [enter (:enter (basic-auth/interceptor pw))]
        (is (= 401 (get-in (enter {:request {:uri "/" :headers {}}}) [:response :status])))
        (is (nil? (:response (enter {:request {:uri "/healthz" :headers {}}}))))
        (is (nil? (:response (enter {:request {:uri "/" :headers {"authorization" (basic "x" "s3cret")}}}))))))
    (is (nil? (basic-auth/interceptor nil)) "no password: no interceptor")))
