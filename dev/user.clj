(ns user
  "REPL helpers: (go) starts the system with the dev profile, (reset)
  reloads changed code and restarts, (halt) stops it. `make repl` loads .env."
  (:require [integrant.repl :as ir]
            [integrant.repl.state :as state]
            [whiterose.config :as config]
            [whiterose.system]))

(ir/set-prep! #(config/check-config (config/read-config :dev)))

(def go ir/go)
(def halt ir/halt)
(def reset ir/reset)

(defn ds
  "The running system's datasource."
  []
  (:whiterose/db state/system))
