(ns whiterose.web.pages.layout
  "The documents around the view: the `<head>`, the page's header (logo,
  freshness line, scale, Fetch now, theme) and footer, and the sign-in
  page."
  (:require [hiccup2.core :as h]
            [whiterose.web.ui :as ui :refer [hint]]))

(def navigate-bridge
  "The `<body>` Datastar expression: fetch `/view` for the query string in the
  event detail and patch what it sends. The client modules dispatch
  `wr-navigate` after writing the address bar."
  "@get('/view'+evt.detail.q,{retryMaxCount:0})")

(def ^:private sign-out
  "A muted Sign out at the footer's far end, when the UI has a password: a
  POST form, so it works without JavaScript."
  [:form.sign-out {:method "post" :action "/logout"}
   [:button {:type "submit"} "Sign out"]])

(def ^:private github-mark
  "M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0 0 16 8c0-4.42-3.58-8-8-8Z")

(defn- limits
  "What whiterose cannot see, from PRODUCT.md's limits, behind a disclosure
  that opens upward from the footer."
  []
  [:details.limits
   [:summary (ui/caret true) "What whiterose can't see"]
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

(defn- colophon
  "The page's footer: the GitHub mark and a muted line linking to the
  project's repository, out of the way below the view, what whiterose
  can't see, and Sign out."
  [sign-out?]
  [:footer.colophon
   [:a.repo {:href "https://github.com/ClemRz/whiterose"}
    (ui/icon "mark" github-mark)
    [:span "whiterose on GitHub"]]
   (limits)
   (when sign-out? sign-out)])

(def ^:private logo
  "The hour rose before the wordmark: twelve two-hour petals sized like a
  day's lookups, midnight at the top, the same drawing as `favicon.svg`."
  [:svg.logo {:viewBox "0 0 32 32" :aria-hidden "true" :focusable "false"}
   [:path.allowed {:d "M16 16L16.24 9A7 7 0 0 1 19.29 9.82ZM16 16L18.91 11.34A5.5 5.5 0 0 1 20.66 13.09ZM16 16L20.41 13.65A5 5 0 0 1 21 15.83ZM16 16L22 16.21A6 6 0 0 1 21.3 18.82ZM16 16L23.63 20.77A9 9 0 0 1 20.77 23.63ZM16 16L15.55 28.99A13 13 0 0 1 9.9 27.48ZM16 16L10.17 25.33A11 11 0 0 1 6.67 21.83ZM16 16L4.96 21.87A12.5 12.5 0 0 1 3.51 16.44ZM16 16L4.98 9.11A13 13 0 0 1 9.11 4.98ZM16 16L12.01 8.49A8.5 8.5 0 0 1 15.7 7.51Z"}]
   [:path.blocked {:d "M16 16L21.63 26.6A12 12 0 0 1 16.42 27.99ZM16 16L6.01 15.65A10 10 0 0 1 7.17 11.31Z"}]
   [:circle {:cx "16" :cy "16" :r "1.6"}]
   [:rect.pen {:x "15.25" :y "0.5" :width "1.5" :height "4"}]])

(def ^:private theme-choices
  "The paper the page is drawn on: Auto follows the computer's light or dark
  setting (the default, and all the page does without JavaScript); Light and
  Dark hold one. `main.js` remembers the choice and `theme.js` applies it
  before the first paint. Each is an icon: a half-inked disc, a sun, a moon."
  [["auto"  "Auto"  "Follow this computer's light or dark setting"
    ["M8 14.5a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13Z"
     [:path.fill {:d "M8 1.5a6.5 6.5 0 0 1 0 13Z"}]]]
   ["light" "Light" "Light paper, whatever this computer's setting"
    "M8 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6ZM8 1v1.5M8 13.5V15M1 8h1.5M13.5 8H15M3.05 3.05l1.06 1.06M11.89 11.89l1.06 1.06M3.05 12.95l1.06-1.06M11.89 4.11l1.06-1.06"]
   ["dark"  "Dark"  "Dark paper, whatever this computer's setting"
    "M13.5 9.5A6 6 0 1 1 6.5 2.5a4.75 4.75 0 0 0 7 7Z"]])

(def ^:private theme-toggle
  [:div.seg.theme {:role "group" :aria-label "Theme"}
   (for [[id label tip paths] theme-choices]
     (hint (str "hint-theme-" id)
           [:button.btn {:type "button" :data-theme-choice id :aria-label label
                         :aria-pressed (str (= id "auto"))}
            (ui/icon paths)]
           tip))])

(defn- module [src nonce]
  [:script {:type "module" :src src :nonce nonce}])

(defn- head
  "The `<head>` both documents share; the page adds its modules."
  [nonce]
  [:head
   [:meta {:charset "utf-8"}]
   [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
   [:meta {:name "color-scheme" :content "light dark"}]
   [:title "whiterose · DNS by device"]
   [:link {:rel "icon" :href "/favicon.svg" :type "image/svg+xml"}]
   [:link {:rel "preload" :href "/fonts/archivo-latin.woff2" :as "font" :type "font/woff2" :crossorigin ""}]
   ;; A classic script, so it runs before the first paint (modules wait).
   [:script {:src "/js/theme.js" :nonce nonce}]
   [:link {:rel "stylesheet" :href "/app.css"}]])

(defn login-page
  "The sign-in document: the password alone (the hidden user name only helps
  password managers file it), then back to `next`. `error?` after a wrong
  password."
  [{:keys [nonce next error?]}]
  (str "<!DOCTYPE html>\n"
       (h/html
        [:html {:lang "en"}
         (head nonce)
         [:body
          [:main.login
           [:div.brand logo [:h1 "whiterose"]]
           [:form {:method "post" :action "/login"}
            [:input {:type "text" :name "username" :value "whiterose" :autocomplete "username" :hidden true}]
            [:input {:type "hidden" :name "next" :value next}]
            [:label {:for "password"} "Password"]
            [:input#password {:type "password" :name "password" :autocomplete "current-password"
                              :required true :autofocus true
                              :aria-describedby (when error? "login-error")
                              :aria-invalid (when error? "true")}]
            (when error?
              [:p#login-error.login-error {:role "alert"} "Wrong password. Try again."])
            [:button.btn {:type "submit"} "Sign in"]]]]])))

(defn signed-out-view
  "What replaces `#view` when the session ends while the page is open."
  [login-href]
  [:div#view
   [:p.signed-out "Signed out. " [:a {:href login-href} "Sign in again"] " to see the view."]])

(defn page
  "The full HTML document around the `#view` region, with the header's
  freshness line `status`."
  [view-hiccup {:keys [nonce status sign-out?]}]
  (str "<!DOCTYPE html>\n"
       (h/html
        [:html {:lang "en"}
         (into (head nonce)
               [(module "/datastar.js" nonce)
                (module "/js/main.js" nonce)])
         [:body {"data-on:wr-navigate" navigate-bridge}
          [:main
           [:header.top
            [:div.brand
             logo
             [:h1 "whiterose"]]
            status
            [:div.controls.needs-js
             [:div.seg {:role "group" :aria-label "Y scale"}
              [:button {:type "button" :data-scale "own" :aria-pressed "true"} [:span.wide "Scale per device"] [:span.narrow "Own scale"]]
              [:button {:type "button" :data-scale "shared" :aria-pressed "false"} "Shared scale"]]
             (hint "hint-fetch-now" [:button#fetch-now.btn {:type "button"} "Fetch now"]
                   "Fetch new lookups from Pi-hole now, without waiting for the next run")
             theme-toggle]
            ;; The live view's countdown to its next refresh (navigate.js shows it).
            [:div#refresh.refresh.needs-js {:aria-hidden "true" :hidden true}]]
           view-hiccup
           (colophon sign-out?)]
          [:div#tip {:role "tooltip"}]]])))
