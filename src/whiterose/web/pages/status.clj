(ns whiterose.web.pages.status
  "The header's freshness line: whether the last run reached Pi-hole and
  the Deco, how far the fetch goes, and whether runs have stopped."
  (:require [whiterose.source.status :as source-status]
            [whiterose.time :as time]
            [whiterose.web.ui :as ui :refer [hint]]))

(def ^:private source-names {:pihole "Pi-hole" :deco "Deco"})

(def ^:private source-icons
  "A source's mark in the freshness line: a shield for Pi-hole, the filter;
  a squat cylinder for the Deco, the shape of its units."
  {:pihole "M8 1.75 13.25 3.5v4c0 3.4-2.3 5.6-5.25 6.75C5.05 13.1 2.75 10.9 2.75 7.5v-4Z"
   :deco   "M2.75 5.5a5.25 2 0 0 1 10.5 0a5.25 2 0 0 1-10.5 0ZM2.75 5.5v5a5.25 2 0 0 0 10.5 0v-5"})

(defn- source-text
  "What one source's light says, in words: its hint."
  [zone src {:keys [state at since error]}]
  (case state
    :ok             (str src ": reached in the last run, " (time/fmt-time zone at))
    :failing        (str src ": unreachable "
                         (if since (str "since " (time/fmt-time zone since)) "so far")
                         " (" (source-status/error-label error) "), last tried " (time/fmt-time zone at))
    :not-configured (str src ": not configured, devices are named from Pi-hole only")))

(def ^:private source-states
  "A light's class and the state in its accessible name."
  {:ok             ["ok" "reached"]
   :failing        ["failing" "unreachable"]
   :not-configured ["off" "not configured"]})

(defn- source-light
  "One source's status light (`whiterose.source.status/light`): its icon and
  a dot (filled when reached, a ring when not, dashed when off), named by
  the source and its state, the words in its hint. Nil before the first run
  tried it."
  [zone source {:keys [state] :as light}]
  (when-let [[cls word] (source-states state)]
    (let [src (source-names source)]
      (hint (ui/hint-id "source" source)
            [:span {:class (str "source " cls) :role "img" :aria-label (str src " " word)}
             (ui/icon (source-icons source))
             [:i.light]]
            (source-text zone src light)))))

(defn status-line
  "The header's freshness line (`#status`), patched with every view: whether
  the last run reached Pi-hole and the Deco, how far the fetch goes, and
  whether runs have stopped."
  [{:keys [coverage ingest sources]} zone]
  (let [{:keys [fetched-from fetched-until]} coverage
        {:keys [running? last-error]} ingest
        {:keys [lights stale-since]} sources]
    [:p#status.status {:role "status"}
     (interpose " · "
                (cond-> (if-let [ls (seq (keep (fn [[src light]] (source-light zone src light)) lights))]
                          [(into [:span.sources] ls)]
                          [])
                  stale-since   (conj [:span.stale (str "no ingest since " (ui/nbsp (time/fmt-time zone stale-since)))])
                  fetched-until (conj (list [:span.wide "fetched "] "up to " (ui/nbsp (time/fmt-time zone fetched-until))))
                  fetched-from  (conj (list [:span.wide "history "] "since " (ui/nbsp (time/fmt-time zone fetched-from))))
                  (nil? fetched-until) (conj "nothing fetched yet")
                  running?      (conj "fetching…")
                  last-error    (conj (str "last fetch failed: " last-error))))]))
