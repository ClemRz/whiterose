(ns whiterose.test-hooks
  (:require [clojure.spec.test.alpha :as stest]))

(defn instrument
  "Kaocha post-load hook: check the args of every spec'd function in tests."
  [config]
  (stest/instrument)
  config)
