(ns whiterose.device.presence-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.device.presence :as presence]))

(def run 1000)

(defn- ctx
  "The context after a run at 1000 that stored its snapshot, the Deco's
  outcome being `deco`."
  [deco]
  (presence/context {:pihole {:outcome "ok" :attempt-at run}
                     :deco   {:outcome deco :attempt-at run}}
                    run nil))

(deftest context-reads-the-last-run
  (is (= {:run-at 1000 :snapshot-at 1000 :deco "ok" :stale-since nil} (ctx "ok")))
  (testing "the Deco's outcome counts only for the stored snapshot"
    (is (nil? (:deco (presence/context {:pihole {:outcome "ok" :attempt-at 1300}
                                        :deco   {:outcome "ok" :attempt-at 1000}}
                                       1300 nil)))))
  (testing "before the first run"
    (is (= {:run-at nil :snapshot-at nil :deco nil :stale-since nil} (presence/context {} nil nil)))))

(deftest a-device-seen-in-the-last-run-is-online
  (is (= {:state :online :last-seen 1000} (presence/state 1000 (ctx "ok"))))
  (testing "whichever source saw it"
    (is (= :online (:state (presence/state 1000 (ctx "failed")))))
    (is (= :online (:state (presence/state 1000 (ctx "not-configured")))))))

(deftest a-device-the-deco-missed-is-offline
  (is (= {:state :offline :last-seen 700} (presence/state 700 (ctx "ok"))))
  (is (= {:state :offline :last-seen nil} (presence/state nil (ctx "ok"))) "never sighted"))

(deftest a-device-missed-without-the-deco-is-unknown
  (is (= {:state :unknown :last-seen 700 :why :deco-failing} (presence/state 700 (ctx "failed"))))
  (is (= {:state :unknown :last-seen 700 :why :deco-off} (presence/state 700 (ctx "not-configured")))))

(deftest nothing-is-known-without-a-recent-snapshot
  (testing "the last run stored no sightings (Pi-hole's network table failed)"
    (let [c (presence/context {:pihole {:outcome "failed" :attempt-at 1300}
                               :deco   {:outcome "ok" :attempt-at 1300}}
                              1000 nil)]
      (is (= {:state :unknown :last-seen 1000 :why :no-snapshot} (presence/state 1000 c)))))
  (testing "no snapshot ever"
    (is (= :no-snapshot (:why (presence/state nil (presence/context {:deco {:outcome "ok" :attempt-at 1000}} nil nil))))))
  (testing "runs stopped: even the last run's sightings are old"
    (let [c (presence/context {:pihole {:outcome "ok" :attempt-at run}} run run)]
      (is (= {:state :unknown :last-seen 1000 :why :stale} (presence/state 1000 c)))))
  (testing "before the first run: no presence at all"
    (is (nil? (presence/state 700 (presence/context {} nil nil))))))
