(ns whiterose.device.presence
  "Whether each device is online now, from the last ingest run (pure).

  A run records the leases it sees at its own time (`ip_lease.last_seen`)
  and then its snapshot time, so a device seen in the last run has a
  sighting at or after that snapshot. Not being seen means offline only
  when the Deco, which lists every online client, was read for that
  snapshot: Pi-hole alone sees only the devices that talk to the Pi.
  Without a snapshot in the last run, or without a recent run, nothing is
  known."
  (:require [clojure.spec.alpha :as s]))

(defn context
  "What `state` needs about the last run: {:run-at :snapshot-at :deco
  :stale-since}, from the sources' stored records ({source {:outcome
  :attempt-at}}), when the last snapshot was stored, and `stale-since`
  (`whiterose.source.status/stale-since`). `:deco` is the Deco's outcome
  for that snapshot (nil when it was not tried then)."
  [records snapshot-at stale-since]
  (let [deco (:deco records)]
    {:run-at      (some->> (keep :attempt-at (vals records)) seq (apply max))
     :snapshot-at snapshot-at
     :deco        (when (and snapshot-at (= snapshot-at (:attempt-at deco))) (:outcome deco))
     :stale-since stale-since}))

(defn state
  "Whether a device last sighted at `last-seen` (epoch seconds, nil when
  never) is online after the run of `ctx` (`context`): {:state (:online |
  :offline | :unknown) :last-seen :why}, `:why` saying why it is unknown:
  :stale (no recent run), :no-snapshot (the last run stored no sightings),
  :deco-failing or :deco-off. Nil before the first run."
  [last-seen {:keys [run-at snapshot-at deco stale-since]}]
  (when run-at
    (let [unknown (fn [why] {:state :unknown :last-seen last-seen :why why})]
      (cond
        stale-since                                (unknown :stale)
        (or (nil? snapshot-at) (< snapshot-at run-at)) (unknown :no-snapshot)
        (and last-seen (>= last-seen snapshot-at)) {:state :online :last-seen last-seen}
        (= "ok" deco)                              {:state :offline :last-seen last-seen}
        (= "not-configured" deco)                  (unknown :deco-off)
        :else                                      (unknown :deco-failing)))))

(s/def ::run-at (s/nilable number?))
(s/def ::snapshot-at (s/nilable number?))
(s/def ::deco (s/nilable string?))
(s/def ::stale-since (s/nilable number?))
(s/def ::context (s/keys :req-un [::run-at ::snapshot-at ::deco ::stale-since]))
(s/def ::state #{:online :offline :unknown})
(s/def ::last-seen (s/nilable number?))
(s/def ::why #{:stale :no-snapshot :deco-failing :deco-off})

(s/fdef context
  :args (s/cat :records (s/map-of keyword? map?)
               :snapshot-at (s/nilable number?)
               :stale-since (s/nilable number?))
  :ret  ::context)

(s/fdef state
  :args (s/cat :last-seen (s/nilable number?) :ctx ::context)
  :ret  (s/nilable (s/keys :req-un [::state ::last-seen] :opt-un [::why])))
