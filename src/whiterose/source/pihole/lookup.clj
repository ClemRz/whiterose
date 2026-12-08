(ns whiterose.source.pihole.lookup
  "Turns Pi-hole query records into whiterose lookups. Pure."
  (:require [clojure.spec.alpha :as s]))

(def blocked-statuses
  "Pi-hole v6 statuses that mean the lookup was blocked."
  #{"GRAVITY" "REGEX" "DENYLIST" "EXTERNAL_BLOCKED_IP" "EXTERNAL_BLOCKED_NULL"
    "EXTERNAL_BLOCKED_NXRA" "EXTERNAL_BLOCKED_EDE15" "GRAVITY_CNAME" "REGEX_CNAME"
    "DENYLIST_CNAME" "SPECIAL_DOMAIN"})

(def allowed-statuses
  "Statuses that mean the lookup was answered normally."
  #{"FORWARDED" "CACHE" "CACHE_STALE" "RETRIED" "RETRIED_DNSSEC"})

(def unresolved-statuses
  "Statuses of a query Pi-hole has not resolved yet: its final status, allowed
  or blocked, comes later. Its verdict is :other."
  #{"IN_PROGRESS"})

(s/def ::verdict #{:allowed :blocked :other})

(defn verdict
  "The verdict for Pi-hole status `status`: :allowed, :blocked or :other
  (unknown, unresolved, database busy, statuses added by later Pi-hole
  versions)."
  [status]
  (cond
    (blocked-statuses status) :blocked
    (allowed-statuses status) :allowed
    :else                     :other))

(s/def ::id pos-int?)
(s/def ::at number?)
(s/def ::client-ip string?)
(s/def ::domain string?)
(s/def ::qtype (s/nilable string?))
(s/def ::status string?)
(s/def ::lookup (s/keys :req-un [::id ::at ::client-ip ::domain ::qtype ::status ::verdict]))

(defn ->lookup
  "The lookup for Pi-hole query record `q`, or nil when it lacks an id, time,
  client or domain (malformed records are skipped, not fatal)."
  [q]
  (let [{:keys [id time domain type status client]} q
        ip (:ip client)]
    (when (and (pos-int? id) (number? time) (string? ip) (string? domain))
      {:id        id
       :at        (double time)
       :client-ip ip
       :domain    domain
       :qtype     type
       :status    (or status "UNKNOWN")
       :verdict   (verdict status)})))

(s/fdef verdict
  :args (s/cat :status (s/nilable string?))
  :ret  ::verdict)

(defn pending?
  "Whether lookup `l`, read at `now`, still waits for its final status: Pi-hole
  had not resolved it yet (`unresolved-statuses`) and it is younger than
  `hold-seconds`. Older, Pi-hole is taken to have given up on it."
  [l now hold-seconds]
  (boolean (and (unresolved-statuses (:status l))
                (< (- now (:at l)) hold-seconds))))

(s/fdef ->lookup
  :args (s/cat :q map?)
  :ret  (s/nilable ::lookup))

(s/fdef pending?
  :args (s/cat :l ::lookup :now number? :hold-seconds number?)
  :ret  boolean?)
