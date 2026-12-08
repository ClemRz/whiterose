(ns whiterose.view.card-groups
  "The device cards in groups (`?group=`): by Wi-Fi network, Deco group,
  Deco unit, presence or vendor; absent = one list, no groups.

  A device is in one group: its network, group or Deco tag
  (`whiterose.device.tags`), its presence state
  (`whiterose.device.presence`), or its vendor. A device without one is in
  Other, always last. Presence groups come online, offline, unknown; the
  others A to Z ignoring case and accents (`whiterose.view.card-order/name-key`).
  The cards keep their order (`?sort=`) inside each group. Pure."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.view.card-order :as card-order]))

(def presets
  "The groupings, in the order of their controls: `:id` is the view's `:group`."
  [{:id nil :label "None" :title "One list, no groups"}
   {:id :wifi :label "Wi-Fi" :title "By Wi-Fi network (wired devices are on the main one)"}
   {:id :group :label "Group" :title "By Deco parental-control group"}
   {:id :deco :label "Deco" :title "By the Deco unit a device is (or was last) connected to"}
   {:id :presence :label "Presence" :title "Online now, offline, unknown"}
   {:id :vendor :label "Vendor" :title "By the vendor of the device's MAC address"}])

(def ^:private by-param {"wifi" :wifi "group" :group "deco" :deco "presence" :presence "vendor" :vendor})

(defn parse
  "The `:group` of a `group` parameter: :wifi, :group, :deco, :presence or
  :vendor (any case), else nil (no groups)."
  [s]
  (when (string? s) (by-param (str/lower-case (str/trim s)))))

(defn param
  "The `group` parameter of `:group` `group`, nil for no groups."
  [group]
  (some-> group name))

(def ^:private tag-kind {:wifi :network :group :group :deco :deco})

(def ^:private presence-groups
  {:online  {:id "online" :label "Online" :rank 0}
   :offline {:id "offline" :label "Offline" :rank 1}
   :unknown {:id "unknown" :label "Unknown" :rank 2}})

(def other
  "The group of the devices without what they are grouped by."
  {:id "other" :label "Other"})

(defn group-of
  "The group {:id :label} of `device` ({:tags :presence :vendor}) under
  grouping `group`; nil when it has none (Other)."
  [group {:keys [tags presence vendor]}]
  (case group
    (:wifi :group :deco) (some (fn [{:keys [id kind label]}]
                                 (when (= kind (tag-kind group)) {:id id :label label}))
                               tags)
    :presence (presence-groups (:state presence))
    :vendor   (when-not (str/blank? vendor)
                {:id (str "vendor:" (card-order/name-key vendor)) :label (str/trim vendor)})
    nil))

(defn- group-key [{:keys [id rank label]}]
  [(or rank 0) (card-order/name-key label) id])

(defn arrange
  "Device cards `devices` (in their order) in groups under grouping `group`
  (`presets`): [{:id :label :devices}], Other last when any device has no
  group; nil when `group` is nil (no groups)."
  [group devices]
  (when group
    (let [of     (mapv #(group-of group %) devices)
          ;; A group is its id: the first device in it gives its label.
          groups (reduce (fn [m g] (if (or (nil? g) (contains? m (:id g))) m (assoc m (:id g) g))) {} of)
          found  (group-by first (map vector (map :id of) devices))
          in     #(mapv second (get found %))]
      (cond-> (mapv (fn [g] {:id (:id g) :label (:label g) :devices (in (:id g))})
                    (sort-by group-key (vals groups)))
        (contains? found nil) (conj (assoc other :devices (in nil)))))))

(s/def ::group (s/nilable #{:wifi :group :deco :presence :vendor}))
(s/def ::id string?)
(s/def ::label string?)
(s/def ::devices (s/coll-of map? :kind vector?))

(s/fdef parse
  :args (s/cat :s any?)
  :ret  ::group)
(s/fdef param
  :args (s/cat :group ::group)
  :ret  (s/nilable string?))
(s/fdef group-of
  :args (s/cat :group (s/nilable #{:wifi :group :deco :presence :vendor}) :device map?)
  :ret  (s/nilable (s/keys :req-un [::id ::label])))
(s/fdef arrange
  :args (s/cat :group ::group :devices (s/coll-of map?))
  :ret  (s/nilable (s/coll-of (s/keys :req-un [::id ::label ::devices]) :kind vector?)))
