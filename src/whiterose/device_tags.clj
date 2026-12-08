(ns whiterose.device-tags
  "The pills on a device card, and filtering devices by them.

  A tag is {:id \"kind:value\" :kind :label}: the id goes in the URL
  (`tag=deco:Office`), the label on the pill. Kinds, in display order:
  - network:  the Wi-Fi network (its SSID; wired devices are on the main one)
  - group:    the Deco parental-control group, named by `WHITEROSE_DECO_GROUPS`
  - deco:     the Deco unit the device is (or was last) connected to
  - isolated: the Deco's Device Isolation, from `WHITEROSE_ISOLATED_DEVICES`
  - flag:     what the device did in the time window, from its lookups
              (`flag:looked-up`: it looked up other home devices;
              `flag:unusual-hours`: it was busy at hours it is usually
              quiet, `whiterose.unusual-hours`; `flag:no-answer`: it kept
              asking again, `whiterose.retry-bursts`)

  Deco tags are the current (or last known) values, whatever the time
  window; flags are for the window.
  A tag with `:from-settings? true` was not observed: the Deco's local API
  does not report group names or isolation, so they come from whiterose's
  settings."
  (:require [clojure.spec.alpha :as s]))

(def kinds [:network :group :deco :isolated :flag])

(def kind-label
  {:network "Wi-Fi" :group "Group" :deco "Deco" :isolated nil :flag nil})

(def looked-up-flag
  {:id "flag:looked-up" :kind :flag :label "local"
   :meaning "that looked up home devices"})

(def unusual-hours-flag
  {:id "flag:unusual-hours" :kind :flag :label "Unusual hours"})

(def no-answer-flag
  {:id "flag:no-answer" :kind :flag :label "retries"
   :meaning "that kept asking again (answers probably not reaching them)"})

(def ^:private known-flags
  (into {} (map (juxt :id identity)) [looked-up-flag unusual-hours-flag no-answer-flag]))

(defn flags
  "The flag tags of `device` for its window: `looked-up-flag` when it looked
  up other home devices (`:looked-up` edges), `unusual-hours-flag` when it
  was busy at hours it is usually quiet (`:unusual` spans), `no-answer-flag`
  when it kept asking again (`:retries` bursts). Pure."
  [{:keys [looked-up unusual retries]}]
  (cond-> []
    (seq looked-up) (conj looked-up-flag)
    (seq unusual)   (conj unusual-hours-flag)
    (seq retries)   (conj no-answer-flag)))

(defn tags
  "The tags of device `mac` from its current `attrs` ({attr {:value
  :last-seen}}), with `group-names` ({id name}) and the `isolated` MACs. Pure."
  [mac attrs {:keys [group-names isolated]}]
  (let [{:keys [network group deco]} attrs]
    (cond-> []
      network (conj {:id (str "network:" (:value network)) :kind :network :label (:value network)})
      group   (conj (let [named (get group-names (:value group))]
                      (cond-> {:id    (str "group:" (:value group)) :kind :group
                               :label (or named (str "#" (:value group)))}
                        named (assoc :from-settings? true))))
      deco    (conj {:id (str "deco:" (:value deco)) :kind :deco :label (:value deco)
                     :last-seen (:last-seen deco)})
      (contains? isolated mac) (conj {:id "isolated:yes" :kind :isolated :label "Isolated" :from-settings? true}))))

(defn- kind-of [id] (keyword (subs id 0 (.indexOf ^String id ":"))))

(defn matches?
  "Whether a device with `device-tags` passes the filter `selected` (tag ids):
  for each kind selected, the device has one of that kind's selected tags
  (OR within a kind, AND across kinds). Pure."
  [selected device-tags]
  (let [ids (into #{} (map :id) device-tags)]
    (every? (fn [[_ wanted]] (some ids wanted))
            (group-by kind-of selected))))

(defn facets
  "Every tag of `devices` once, with how many devices have it, plus each tag
  of `selected` (ids) no device has (count 0, so it can still be removed),
  the window's flags first (the facet that matters most, and the first seen
  on a narrow screen), then in kind order, then by label: [{:id :kind :label
  :count :from-settings?}]. Pure."
  [devices selected]
  (let [order   (zipmap (cons :flag (remove #{:flag} kinds)) (range))
        present (->> devices
                     (mapcat :tags)
                     (group-by :id)
                     (map (fn [[_ ts]] (-> (first ts) (dissoc :last-seen) (assoc :count (count ts))))))
        known   (into #{} (map :id) present)
        absent  (for [id selected :when (not (known id))]
                  (if-let [flag (known-flags id)]
                    (assoc flag :count 0)
                    {:id id :kind (kind-of id) :label (subs id (inc (.indexOf ^String id ":"))) :count 0}))]
    (->> (concat present absent)
         (sort-by (juxt (comp order :kind) :label))
         vec)))

(s/def ::id string?)
(s/def ::label string?)
(s/def ::kind (set kinds))
(s/def ::count nat-int?)
(s/def ::tag (s/keys :req-un [::id ::kind ::label]))

(s/fdef tags
  :args (s/cat :mac string? :attrs (s/nilable map?) :opts map?)
  :ret  (s/coll-of ::tag :kind vector?))

(s/fdef flags
  :args (s/cat :device map?)
  :ret  (s/coll-of ::tag :kind vector?))

(s/fdef matches?
  :args (s/cat :selected (s/coll-of string?) :device-tags (s/coll-of ::tag))
  :ret  boolean?)

(s/fdef facets
  :args (s/cat :devices (s/coll-of (s/keys :opt-un [::tags])) :selected (s/coll-of string?))
  :ret  (s/coll-of (s/keys :req-un [::id ::kind ::label ::count]) :kind vector?))
(s/def ::tags (s/coll-of ::tag))
