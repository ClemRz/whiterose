(ns whiterose.web.pages.tag-bar
  "The bar above the cards: the text filter, the query types, the tags to
  filter on, the cards' order and grouping, and what whiterose can't see."
  (:require [whiterose.time :as time]
            [whiterose.view.card-groups :as card-groups]
            [whiterose.view.card-order :as card-order]
            [whiterose.view.query-types :as query-types]
            [whiterose.view.range :as vr]
            [whiterose.web.ui :as ui]))

(defn- limits
  "What whiterose cannot see, from PRODUCT.md's limits, behind a disclosure."
  []
  [:details.limits
   [:summary (ui/caret false) "What whiterose can't see"]
   [:ul
    [:li "Devices with hard-coded DNS servers bypass Pi-hole: their lookups never reach it, so they have no trace. Those seen online are listed under Silent devices."]
    [:li "Phones and computers that use a private, rotating MAC address reappear as a new device each time the address changes, until their addresses are merged into one device (whiterose merge)."]
    [:li "Deco group names and Device Isolation come from whiterose's settings, not from the Deco: its local API does not report them."]
    [:li "\"Looked up\" means a device asked for another home device's name: intent, not traffic."]
    [:li "When no IP history covers a moment, the device behind an address is a best guess, marked \"(probably)\"."]
    [:li "Periods not fetched from Pi-hole are hatched on the traces, never drawn as zero."]
    [:li "Red marks are picks, not verdicts: the first lookup of another home device, a minute far busier than the device's usual one, a short burst far above the page's usual peak, and hours a device was busy when it is usually quiet (learned from its previous four weeks; until it has a week of history, it is still learning). Its usually quiet hours are shaded behind its bars, except under a month's day bars."]
    [:li "A dashed red underline marks minutes a device kept asking for the same names, waiting longer each time: what a device does when Pi-hole's answers do not reach it. Pi-hole cannot tell whether they did, so it is a guess."]
    [:li "\"New\" means first seen since whiterose's records began: what appears in their first 24 hours is not marked, as it was most likely there before."]]])

(defn- text-filter
  "The text filter: a GET form for `q` that keeps the rest of the view. The
  input is left alone by navigation patches, so typing is never disturbed."
  [{:keys [q] :as v}]
  [:form.filter {:method "get" :action "/" :role "search" :data-nav ""}
   (ui/hidden-inputs (vr/filter-form-params v))
   [:input#filter {:type "search" :name "q" :value q :maxlength vr/max-query-length
                   :placeholder "Filter by name, MAC or IP" :aria-label "Filter devices by name, MAC or IP"
                   :autocomplete "off" :data-ignore-morph ""}]
   [:noscript [:button.btn {:type "submit"} "Filter"]]
   (when q
     (ui/nav-a :a.btn.clear (vr/query v dissoc :q) "Clear filter"))])

(defn- hidden-text
  "Since when the query-type filter tells PTR lookups apart, when the range
  starts before; nil otherwise."
  [v {:keys [since]} zone]
  (when (and since (< (first (:base v)) since))
    (str "PTR lookups told apart from " (time/fmt-time zone since) " on: earlier lookups are left out")))

(defn- qtype-switch
  "All lookups or Names only (PTR lookups hidden): links in a segmented
  group, the current one pressed; with the filter on, since when it can
  tell PTR lookups apart if the range starts before."
  [v hidden zone]
  [:div.qtypes
   (ui/seg-switch :div.seg "Lookups counted"
                  (for [{:keys [id label title]} query-types/presets]
                    {:hint-id  (ui/hint-id "qtype" (or id "all"))
                     :query    (vr/query v assoc :qtype id)
                     :label    label
                     :title    title
                     :current? (= id (:qtype v))}))
   (when-let [text (and hidden (hidden-text v hidden zone))]
     [:span.hidden text])])

(defn- sort-switch
  "The cards' order (`whiterose.view.card-order/presets`): links in a segmented
  group, the current one pressed."
  [v]
  [:div.sorts
   [:span.label "Sort"]
   (ui/seg-switch :div.seg "Sort devices"
                  (for [{:keys [id label title]} card-order/presets]
                    {:hint-id  (ui/hint-id "sort" (or (some-> id name) "busiest"))
                     :query    (vr/query v assoc :sort id)
                     :label    label
                     :title    title
                     :current? (= id (:sort v))}))])

(defn- group-switch
  "What the cards are grouped by (`whiterose.view.card-groups/presets`):
  links in a segmented group, the current one pressed."
  [v]
  [:div.sorts.groupings
   [:span.label "Group"]
   (ui/seg-switch :div.seg "Group devices"
                  (for [{:keys [id label title]} card-groups/presets]
                    {:hint-id  (ui/hint-id "group" (or (some-> id name) "none"))
                     :query    (vr/query v assoc :group id)
                     :label    label
                     :title    title
                     :current? (= id (:group v))}))])

(defn tag-bar
  "The text filter, the query types, then every tag of the view's devices
  to filter on (the window's flags first), a way to clear the tag filter,
  the cards' order and grouping, and the limits."
  [v {:keys [facets hidden zone]}]
  [:div.tagbar
   (text-filter v)
   (qtype-switch v hidden zone)
   [:nav.tags {:aria-label "Filter by tag"}
    (map-indexed (fn [i f] (ui/pill v f {:n (:count f) :hint-id (ui/hint-id "tag" i)})) facets)
    (when (seq (:tags v))
      (ui/nav-a :a.btn.clear (vr/query v dissoc :tags) "Clear tags"))]
   (sort-switch v)
   (group-switch v)
   (limits)])
