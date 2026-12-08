(ns whiterose.web.response-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [jsonista.core :as json]
            [starfederation.datastar.clojure.api :as d*]
            [whiterose.web.response :as response]))

(deftest html-is-never-cached
  (is (= {:status 200
          :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"}
          :body "<p>hi</p>"}
         (response/html 200 "<p>hi</p>")))
  (is (= "a=b" (get-in (response/html 401 "" {"Set-Cookie" "a=b"}) [:headers "Set-Cookie"]))))

(deftest json-writes-its-body
  (let [r (response/json 409 {:queued false})]
    (is (= 409 (:status r)))
    (is (= {"Content-Type" "application/json" "Cache-Control" "no-store"} (:headers r)))
    (is (= {"queued" false} (json/read-value (:body r))))))

(deftest redirects-are-see-other
  (is (= {:status 303 :headers {"Location" "/x" "Cache-Control" "no-store"} :body ""}
         (response/redirect "/x")))
  (is (= "s=1" (get-in (response/redirect "/" {"Set-Cookie" "s=1"}) [:headers "Set-Cookie"]))))

(deftest sse-holds-every-event-written
  (let [r (response/sse (fn [gen]
                          (d*/patch-elements! gen "<div id=\"a\"></div>")
                          (d*/patch-elements! gen "<p id=\"b\"></p>")))]
    (is (= 200 (:status r)))
    (is (= "text/event-stream" (get-in r [:headers "Content-Type"])))
    (is (= 2 (count (re-seq #"event: datastar-patch-elements" (:body r)))))
    (is (str/includes? (:body r) "data: elements <div id=\"a\"></div>"))
    (is (str/includes? (:body r) "data: elements <p id=\"b\"></p>"))))
