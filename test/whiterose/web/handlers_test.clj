(ns whiterose.web.handlers-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.config.secret :as secret]
            [whiterose.ingest.schedule :as schedule]
            [whiterose.store.device-attrs :as attrs]
            [whiterose.store.devices :as devices]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.ingest-state :as state]
            [whiterose.store.leases :as leases]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.merges :as merges]
            [whiterose.store.trackerdb :as trackerdb]
            [whiterose.test-db :refer [*ds* with-db]]
            [whiterose.view.query-types :as query-types]
            [whiterose.web.auth :as auth]
            [whiterose.web.handlers :as handlers])
  (:import (java.io ByteArrayInputStream)
           (java.time ZoneId)))

(use-fixtures :each with-db)

(def zone (ZoneId/of "UTC"))
(def mac "86:91:de:5a:d0:f5")

(defn- deps []
  {:ds *ds* :zone zone :ingest {:status (atom {:running? false})}})

(defn- seed! []
  (let [now (quot (System/currentTimeMillis) 1000)]
    (devices/seen! *ds* {:mac mac :vendor "Apple, Inc." :at now})
    (devices/named! *ds* {:mac mac :name "MacBook <Pro>" :source :deco :at now})
    (lookups/insert! *ds* zone [{:id 1 :at (- now 120.0) :client-ip "192.168.68.102" :device mac
                                 :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (state/put! *ds* :fetched-from (- now 86400))
    (state/put! *ds* :fetched-until now)))

(defn- hints-resolve
  "Every hint in `body` is a tooltip named by exactly one `aria-describedby`
  and every `aria-describedby` names one, ids are unique, and `title` is
  left only on the device names (their whole text, when the ellipsis cuts it)."
  [body]
  (let [ids   (map second (re-seq #" id=\"([^\"]+)\"" body))
        tips  (map second (re-seq #"<(?:span|div) class=\"hint-tip\" id=\"([^\"]+)\" role=\"tooltip\">" body))
        refs  (map second (re-seq #"aria-describedby=\"([^\"]+)\"" body))
        dupes (fn [xs] (keep (fn [[x n]] (when (> n 1) x)) (frequencies xs)))]
    (is (seq tips) "the page has hints")
    (is (empty? (dupes ids)) "ids are unique on the page")
    (is (empty? (dupes refs)) "each hint describes one trigger")
    (is (= (set tips) (set refs)) "every hint is described, every description is a hint")
    (is (= (count tips) (count (re-seq #"class=\"hint-tip\"" body))) "every hint has an id")
    (is (every? #{"h2" "h3"} (map second (re-seq #"<(\w+) [^>]*\btitle=\"" body)))
        "no title attribute but the names'")))

(deftest page-renders-devices-escaped-with-the-csp-nonce
  (seed!)
  (let [{:keys [status body]} ((handlers/page (deps)) {:query-params {} :csp-nonce "n0nce"})]
    (is (= 200 status))
    (is (str/includes? body "MacBook &lt;Pro&gt;") "names are HTML-escaped")
    (is (str/includes? body "<wr-chart"))
    (is (str/includes? body "nonce=\"n0nce\""))
    (is (str/includes? body "data-on:wr-navigate"))
    (is (re-find #"<footer class=\"colophon\"><a class=\"repo\" href=\"https://github.com/ClemRz/whiterose\"[^>]*><svg [^>]*>.*?</svg><span>whiterose on GitHub</span></a><details class=\"limits\">.*?</details></footer>" body)
        "the footer links to the repository, with its name in plain sight, then the limits")
    (is (not (re-find #"(?s)<header class=\"top\">.*?class=\"repo\".*?</header>" body))
        "the header no longer carries the repository link")))

(deftest the-header-shows-whether-each-source-was-reached
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (state/record-source! *ds* :pihole {:at now :outcome "ok"})
    (state/record-source! *ds* :deco {:at (- now 86400) :outcome "ok"})
    (state/record-source! *ds* :deco {:at now :outcome "failed" :error "timeout"})
    (let [body (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))]
      (is (re-find #"<span aria-describedby=\"hint-source-pihole\" aria-label=\"Pi-hole reached\" class=\"source ok\" role=\"img\" tabindex=\"0\">" body)
          "Pi-hole was reached")
      (is (str/includes? body "<span class=\"hint-tip\" id=\"hint-source-pihole\" role=\"tooltip\">Pi-hole: reached in the last run"))
      (is (str/includes? body "aria-label=\"Deco unreachable\" class=\"source failing\""))
      (is (re-find #"id=\"hint-source-deco\" role=\"tooltip\">Deco: unreachable since \w{3} \d+ \d\d:\d\d \(timed out\)" body)
          "why, in its hint")
      (hints-resolve body)
      (is (not (str/includes? body "no ingest since")) "no schedule: never stale"))
    (testing "a schedule that stopped running is flagged"
      (state/record-source! *ds* :pihole {:at (- now 3600) :outcome "ok"})
      (state/record-source! *ds* :deco {:at (- now 3600) :outcome "not-configured"})
      (let [body (:body ((handlers/page (assoc-in (deps) [:ingest :interval-seconds] 300))
                         {:query-params {} :csp-nonce "n"}))]
        (is (str/includes? body "no ingest since"))
        (is (str/includes? body "aria-label=\"Deco not configured\" class=\"source off\""))
        (is (str/includes? body "role=\"tooltip\">Deco: not configured, devices are named from Pi-hole only"))))))

(deftest view-is-a-datastar-patch
  (seed!)
  (let [{:keys [status headers body]} ((handlers/view (deps)) {:query-params {}})]
    (is (= 200 status))
    (is (= "text/event-stream" (get headers "Content-Type")))
    (is (str/starts-with? body "event: datastar-patch-elements"))
    (is (str/includes? body "id=\"view\""))))

(deftest the-open-device-lists-its-domains
  (seed!)
  (let [closed (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))
        open   (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))]
    (is (str/includes? closed (str "href=\"/?open=" mac "\"")) "the toggle opens it")
    (is (not (str/includes? closed "a.example")))
    (is (str/includes? open "aria-expanded=\"true\""))
    (is (re-find #"<a aria-label=\"Close the domains of [^\"]+\" class=\"btn close\" data-nav=\"\" href=\"/\">" open)
        "the panel's close button goes back to the view without it")
    (is (not (str/includes? closed "btn close")))
    (is (str/includes? open "<a class=\"domain\" data-nav=\"\" href=\"/?domain=a.example\">a.example</a>")
        "a link to the devices that look it up, focusable for its card")
    (is (str/includes? open "Blocked"))
    (is (str/includes? open "None.") "no blocked domains")))

(deftest tags-show-as-pills-and-filter
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (attrs/observe! *ds* {:mac mac :attr :deco :value "Living Room" :at now})
    (attrs/observe! *ds* {:mac mac :attr :group :value "616891162" :at now}))
  (let [deps  (assoc (deps) :group-names {"616891162" "IoT"} :isolated #{mac})
        body  #(:body ((handlers/page deps) {:query-params % :csp-nonce "n"}))
        all   (body {})
        other (body {"tag" "deco:Office"})
        same  (body {"tag" ["deco:Living Room" "isolated:yes"]})]
    (is (str/includes? all "href=\"/?tag=deco%3ALiving+Room\""))
    (is (re-find #"<span class=\"kind\"><svg aria-hidden=\"true\"[^>]*>.*?</svg><span class=\"vh\">Group</span></span><span class=\"configured\">IoT</span>" all)
        "the kind is an icon, named for screen readers")
    (is (re-find #"<span class=\"kind\"><svg [^>]*>.*?</svg><span class=\"vh\">Deco</span></span>Living Room" all))
    (is (not (str/includes? all "<span class=\"kind\">Group</span>")) "no visible kind word")
    (is (str/includes? all ">Isolated<"))
    (is (not (str/includes? other "<wr-chart")) "filtered out")
    (is (str/includes? other "No device has these tags"))
    (is (str/includes? same "<wr-chart"))
    (is (str/includes? same "Clear tags"))))

(deftest the-text-filter-narrows-the-cards-on-the-server
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (attrs/observe! *ds* {:mac mac :attr :deco :value "Living Room" :at now}))
  (let [body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        hit  (body {"q" "macbook" "tag" "deco:Living Room" "day" (str (java.time.LocalDate/now zone))})
        miss (body {"q" "pixel"})]
    (is (str/includes? hit "<wr-chart") "nickname, any case")
    (is (str/includes? (body {"q" "D0:F5"}) "<wr-chart") "MAC")
    (is (str/includes? (body {"q" "68.102"}) "<wr-chart") "IP")
    (is (not (str/includes? miss "<wr-chart")))
    (is (str/includes? miss "No device matches \u201cpixel\u201d in this period."))
    (testing "the filter is a GET form that keeps the view; links keep the filter"
      (is (str/includes? hit "<input name=\"q\""))
      (is (re-find #"<form[^>]*class=\"filter\"[^>]*>.*?<input name=\"tag\" type=\"hidden\" value=\"deco:Living Room\" />" hit))
      (is (str/includes? hit "value=\"macbook\""))
      (is (str/includes? hit "Clear filter"))
      (is (str/includes? hit "&amp;q=macbook\"") "prev and next day")
      (is (str/includes? hit "href=\"/?tag=deco%3ALiving+Room&amp;q=macbook\"") "Last 24 h"))
    (testing "the day picker carries the tags and the text filter"
      (is (re-find #"<form[^>]*class=\"day\".*?<input name=\"tag\" type=\"hidden\" value=\"deco:Living Room\" /><input name=\"q\" type=\"hidden\" value=\"macbook\" />" hit)))))

(deftest shared-nicknames-are-told-apart
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        twin "aa:bb:cc:11:22:33"]
    (devices/seen! *ds* {:mac twin :vendor "Apple, Inc." :at now})
    (devices/named! *ds* {:mac twin :name "MacBook <Pro>" :source :deco :at now})
    (lookups/insert! *ds* zone [{:id 2 :at (- now 90.0) :client-ip "192.168.68.110" :device twin
                                 :domain "b.example" :qtype "A" :status "FORWARDED" :verdict :allowed}
                                {:id 3 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "110.68.168.192.in-addr.arpa" :qtype "PTR" :status "CACHE" :verdict :allowed}])
    (let [body (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))]
      (is (str/includes? body "MacBook &lt;Pro&gt; ·5a:d0:f5"))
      (is (str/includes? body "MacBook &lt;Pro&gt; ·11:22:33"))
      (is (str/includes? body "<span class=\"who\">MacBook &lt;Pro&gt; ·11:22:33")
          "the home-lookups list names it as its card does"))))

(deftest the-page-is-honest-about-its-limits
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (attrs/observe! *ds* {:mac mac :attr :group :value "616891162" :at now}))
  (let [body (:body ((handlers/page (assoc (deps) :group-names {"616891162" "IoT"} :isolated #{mac}))
                     {:query-params {} :csp-nonce "n"}))]
    (is (re-find #"<summary><svg [^>]*class=\"icon caret\"[^>]*><path d=\"m4 10 4-4 4 4\"></path></svg>What whiterose can&apos;t see</summary>" body)
        "the authored caret, not the browser's marker, pointing up as the list opens upward")
    (is (re-find #"(?s)<footer class=\"colophon\">.*?What whiterose can&apos;t see.*?</footer>" body)
        "the limits live in the footer")
    (is (not (str/includes? (subs body 0 (str/index-of body "<footer")) "What whiterose can&apos;t see"))
        "not in the view, so not in the filter row")
    (is (not (str/includes? body "bar-note")) "no page totals line")
    (is (re-find #"since Dec&nbsp;|since [A-Z][a-z]{2}\u00a0\d" body) "a date never breaks")
    (is (str/includes? body "hard-coded DNS"))
    (is (str/includes? body "Private address: may reappear as a new device") "86:… is locally administered")
    (is (re-find #"<span class=\"sep\"> · </span><span class=\"hint\"><span aria-describedby=\"(hint-device-[^\"]+-private)\" class=\"private\" tabindex=\"0\">private</span><span class=\"hint-tip\" id=\"\1\" role=\"tooltip\">Private address: may reappear" body)
        "a short marker, explained in its hint")
    (is (re-find #"<span class=\"hint\"><span aria-describedby=\"hint-key-nodata\" class=\"key\" tabindex=\"0\"><i class=\"swatch nodata\"></i>not fetched</span><span class=\"hint-tip\" id=\"hint-key-nodata\" role=\"tooltip\">Not fetched from Pi-hole yet" body)
        "a legend key says what it means")
    (is (re-find #"<span class=\"hint\"><a aria-describedby=\"(hint-tag-\d+)\" class=\"pill group\" data-nav=\"\" href=\"[^\"]+\">.*?</a><span class=\"hint-tip\" id=\"\1\" role=\"tooltip\">Show only devices with Group IoT. The group name comes from whiterose&apos;s settings" body)
        "a configured tag says where its name comes from")
    (hints-resolve body)
    (is (str/includes? body "<span class=\"configured\">IoT</span>") "a configured name is set in italics")
    (is (str/includes? body "<span class=\"configured\">Isolated</span>"))
    (is (not (str/includes? body "<span class=\"kind\">settings</span>")) "no settings suffix")
    (is (str/includes? body "not fetched"))
    (is (not (str/includes? body "tagline")) "no tagline under the wordmark")
    (is (not (str/includes? body "class=\"stats\"")) "no per-row stats line")
    (is (str/includes? body "1 lookup, peak 1/min") "the chart's label keeps the figures")
    (is (not (re-find #"(?i)\brequests?\b" body)) "the product's word is lookup")))

(deftest the-chart-label-reads-well
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (lookups/insert! *ds* zone (for [i (range 1234)]
                                 {:id (+ 100 i) :at (- now 300.0) :client-ip "192.168.68.102" :device mac
                                  :domain "c.example" :qtype "A" :status "FORWARDED" :verdict :allowed})))
  (let [body (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))]
    (is (str/includes? body "aria-label=\"MacBook &lt;Pro&gt;: 1,235 lookups, peak 1,234/min\""))))

(deftest domain-info-validates-and-answers-json
  (let [h (handlers/domain-info (deps))]
    (is (= 400 (:status (h {:query-params {:d "not a domain"}}))))
    (let [{:keys [status body]} (h {:query-params {:d "example.com"}})]
      (is (= 200 status))
      (is (str/includes? body "\"domain\":\"example.com\"")))))

(deftest a-device-looking-up-home-addresses-is-flagged
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        _    (lookups/insert! *ds* zone [{:id 9 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                          :domain "123.68.168.192.in-addr.arpa" :qtype "PTR" :status "CACHE"
                                          :verdict :allowed}])
        body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))]
    (let [m (quot (- now 60) 60)]
      (is (re-find (re-pattern (str "class=\"pill lan\" data-nav=\"\" href=\"/\\?[^\"]*open=" mac "&amp;sel=" (* 60 m) "-" (* 60 (inc m))
                                    "\"><span class=\"kind\"><svg[^>]*>.*?</svg><span class=\"vh\">Looked up</span></span>1 local</a>"))
                   (body {}))
          "the pill zooms to the minute of the lookup, its domains open"))
    (is (str/includes? (body {"tag" "flag:looked-up"}) "class=\"pill lan\"")
        "filtering on the flag does not change the card's pill")
    (is (re-find #"data-picks=\"\d+\|probe\|looked up 1 home device · \d\d:\d\d\"" (body {})))
    (testing "the facet filters on the window's flag"
      (is (str/includes? (body {}) "href=\"/?tag=flag%3Alooked-up\""))
      (is (str/includes? (body {"tag" "flag:looked-up"}) "<wr-chart"))
      (is (re-find #"class=\"pill flag on\"[^>]*><span class=\"kind\"><svg[^>]*>.*?</svg></span>local<span class=\"n\">1</span></a><span class=\"hint-tip\"[^>]*>Stop filtering on devices that looked up home devices in this window</span>"
                   (body {"tag" "flag:looked-up"}))
          "the facet carries the magnifier and says what local means"))
    (let [open (body {"open" mac})]
      (is (str/includes? open "Home devices it looked up"))
      (is (str/includes? open "Unknown device<span class=\"ip\" data-copy=\"192.168.68.123\"> 192.168.68.123</span>"))
      (hints-resolve open))
    (is (re-find #"<a aria-describedby=\"hint-device-86-91-de-5a-d0-f5-lan\" class=\"pill lan\"[^>]*>.*?1 local</a><span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-lan\" role=\"tooltip\">Looked up the names of 1 home device in this window. Zoom to \d\d:\d\d–\d\d:\d\d and open its domains" (body {}))
        "the flag says what it means")))

(deftest the-toolbar-and-the-header-hint-what-their-labels-do-not-say
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        all  (body {})
        zoom (body {"from" (str (- now 7200)) "to" (str (- now 3600))})]
    (testing "the shortcuts and Fetch now"
      (is (str/includes? all "<div class=\"hint\"><span aria-describedby=\"hint-shortcuts\" aria-label=\"Shortcuts\" class=\"shortcuts\" role=\"img\" tabindex=\"0\">"))
      (is (str/includes? all "<div class=\"hint-tip\" id=\"hint-shortcuts\" role=\"tooltip\"><div class=\"keys\"><dl><dt>Drag a trace</dt>"))
      (is (str/includes? all "<button aria-describedby=\"hint-fetch-now\" class=\"btn\" id=\"fetch-now\" type=\"button\">Fetch now</button><span class=\"hint-tip\" id=\"hint-fetch-now\" role=\"tooltip\">Fetch new lookups from Pi-hole now"))
      (is (not (str/includes? all "shortcuts-tip")) "one pattern")
      (is (not (str/includes? all "source-tip")))
      (is (str/includes? all "aria-describedby=\"hint-device-86-91-de-5a-d0-f5-domains\" aria-expanded=\"false\"") "the Domains toggle says what it lists")
      (hints-resolve all))
    (testing "the theme toggle: Auto until JavaScript reads the stored choice"
      (is (str/includes? all "<script nonce=\"n\" src=\"/js/theme.js\"></script><link href=\"/app.css\" rel=\"stylesheet\" />")
          "the stored choice is applied before the stylesheet paints")
      (is (str/includes? all "<div aria-label=\"Theme\" class=\"seg theme\" role=\"group\">"))
      (is (re-find #"<button aria-describedby=\"hint-theme-auto\" aria-label=\"Auto\" aria-pressed=\"true\" class=\"btn\" data-theme-choice=\"auto\" type=\"button\"><svg[^>]*>.*?</svg></button><span class=\"hint-tip\" id=\"hint-theme-auto\" role=\"tooltip\">Follow this computer&apos;s light or dark setting</span>" all))
      (is (re-find #"aria-label=\"Light\" aria-pressed=\"false\"[^>]*data-theme-choice=\"light\"" all))
      (is (re-find #"aria-label=\"Dark\" aria-pressed=\"false\"[^>]*data-theme-choice=\"dark\"" all)))
    (testing "zoomed: zoom out names its key, reset says where it goes"
      (is (re-find #"<a aria-describedby=\"hint-zoom-out\" class=\"btn\" data-key=\"-\" data-nav=\"\" href=\"/\?[^\"]+\">Zoom out</a><span class=\"hint-tip\" id=\"hint-zoom-out\" role=\"tooltip\">Twice the time span, or press <kbd>-</kbd></span>" zoom))
      (is (re-find #"id=\"hint-reset-zoom\" role=\"tooltip\">Back to the whole (day|last 24 h)</span>" zoom))
      (hints-resolve zoom))))

(deftest a-picked-bar-lists-only-its-domains
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        m    (* 60 (quot (- now 600) 60))]
    (lookups/insert! *ds* zone [{:id 7 :at (+ m 5.0) :client-ip "192.168.68.102" :device mac
                                 :domain "picked.example" :qtype "A" :status "GRAVITY" :verdict :blocked}])
    (let [body (:body ((handlers/page (deps)) {:query-params {"open" mac "sel" (str m "-" (+ m 60))}
                                               :csp-nonce "n"}))]
      (is (str/includes? body "picked.example"))
      (is (not (str/includes? body ">a.example<")) "the lookup two minutes ago is outside the bar")
      (is (str/includes? body "Whole window"))
      (is (str/includes? body (str "data-sel-from=\"" m "\""))))
    (let [body (:body ((handlers/page (deps)) {:query-params {"open" mac "sel" (str m "-" (+ m 120))}
                                               :csp-nonce "n"}))
          hm   #(.format (java.time.format.DateTimeFormatter/ofPattern "HH:mm")
                         (java.time.ZonedDateTime/ofInstant (java.time.Instant/ofEpochSecond %) zone))]
      (is (str/includes? body (str (hm m) "–" (hm (+ m 120)) " (2 min) only"))
          "a column of bars reads from its start to its end, as the trace's tooltip does"))))

(deftest empty-history-says-so
  (let [{:keys [body]} ((handlers/page (deps)) {:query-params {} :csp-nonce "n"})]
    (is (str/includes? body "No history fetched for this period"))
    (is (str/includes? body "<span aria-disabled=\"true\" aria-label=\"Previous day\" class=\"btn disabled\">")
        "nothing before the history: no way back")
    (is (not (str/includes? body "class=\"legend\"")) "no legend without traces")))

(deftest a-day-before-the-history-says-when-it-starts
  (seed!)
  (let [body (:body ((handlers/page (deps)) {:query-params {"day" "2020-01-01"} :csp-nonce "n"}))]
    (is (str/includes? body "whiterose&apos;s history starts on"))
    (is (re-find #"data-nav=\"\" href=\"/\?day=\d{4}-\d\d-\d\d\">Go to " body))
    (is (str/includes? body "<span aria-disabled=\"true\" aria-label=\"Previous day\" class=\"btn disabled\">"))
    (is (not (str/includes? body "href=\"/?day=2019-12-31\"")) "no link further back")))

(deftest the-page-has-one-axis-and-a-row-per-device
  (seed!)
  (let [body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        live (body {})]
    (is (= 1 (count (re-seq #"<wr-axis " live))))
    (is (str/includes? live "<h1>whiterose</h1>"))
    (is (re-find #"<h2 class=\"name\"[^>]*><a class=\"name-link\" href=\"http://192.168.68.102/\" rel=\"noopener noreferrer\" target=\"_blank\">MacBook &lt;Pro&gt;</a></h2>" live)
        "the name opens the device's address in a new tab")
    (is (str/includes? live "class=\"btn on\"") "Last 24 h pressed")
    (let [now  (quot (System/currentTimeMillis) 1000)
          zoom (body {"from" (str (- now 3600)) "to" (str now)})]
      (is (str/includes? zoom "class=\"btn within\"") "zoomed inside the last 24 h: outlined, not pressed")
      (is (not (re-find #"<a [^>]*aria-current=\"true\"[^>]*>Last 24 h<" zoom))))))

(deftest the-view-carries-the-latest-end-a-drag-may-reach
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        body (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))
        [_ latest] (re-find #"data-latest=\"(\d+)\"" body)]
    (is (some? latest))
    (is (zero? (mod (parse-long latest) 60)))
    (is (< now (parse-long latest) (+ now 61)) "the end of the current minute")))

(deftest the-status-line-is-patched-with-the-view
  (seed!)
  (let [{:keys [body]} ((handlers/view (deps)) {:query-params {}})]
    (is (str/includes? body "id=\"status\""))))

(deftest reverse-lookups-fold-into-one-line
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (lookups/insert! *ds* zone [{:id 31 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "1.0.0.10.in-addr.arpa" :qtype "PTR" :status "FORWARDED" :verdict :allowed}]))
  (let [body (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))]
    (is (str/includes? body "Reverse lookups (address → name) · 1"))
    (is (str/includes? body "<li class=\"reverse\"><details>"))))

(deftest healthz
  (let [{:keys [status body]} ((handlers/healthz (deps)) {})]
    (is (= 200 status))
    (is (str/includes? body "\"db\":\"ok\""))))

(deftest ingest-now-refuses-while-running
  (let [component {:status (atom {:running? true})}]
    (is (false? (schedule/request-run! component)))
    (is (= 409 (:status ((handlers/ingest-now {:ingest component}) {}))))))

(def ^:private pw (secret/secret "s3cret"))

(defn- form-body [s] (ByteArrayInputStream. (.getBytes ^String s "UTF-8")))

(defn- session-cookie
  "The `name=value` of the response's Set-Cookie."
  [response]
  (first (str/split (get-in response [:headers "Set-Cookie"]) #";")))

(deftest session-tokens
  (let [now 1000000
        t   (auth/token pw now)]
    (is (auth/valid-token? pw t now))
    (is (auth/valid-token? pw t (+ now auth/session-seconds -1)))
    (is (not (auth/valid-token? pw t (+ now auth/session-seconds))) "expired")
    (is (not (auth/valid-token? (secret/secret "other") t now)) "another password")
    (is (not (auth/valid-token? pw nil now)))
    (is (not (auth/valid-token? pw "garbage" now)))
    (testing "a token whose expiry was pushed back no longer verifies"
      (let [[_ nonce sig] (str/split t #"\.")]
        (is (not (auth/valid-token? pw (str (+ now auth/session-seconds 999) "." nonce "." sig) now)))))))

(deftest safe-next
  (is (= "/?range=day" (auth/safe-next "/?range=day")))
  (doseq [bad [nil "" "https://evil.example" "//evil.example" "/\\evil.example" "evil" "/x\r\nSet-Cookie: a=b"]]
    (is (= "/" (auth/safe-next bad)) (pr-str bad))))

(deftest sign-in
  (testing "the right password sets a session cookie and goes back to next"
    (let [r ((auth/login pw) {:body (form-body "username=whiterose&password=s3cret&next=%2F%3Frange%3Dday")})]
      (is (= 303 (:status r)))
      (is (= "/?range=day" (get-in r [:headers "Location"])))
      (is (re-find #"HttpOnly; SameSite=Lax" (get-in r [:headers "Set-Cookie"])))
      (is (not (re-find #"Secure" (get-in r [:headers "Set-Cookie"]))) "plain http on the LAN")
      (is (auth/signed-in? pw {:headers {"cookie" (str "theme=dark; " (session-cookie r))}}))))
  (testing "a wrong or missing password shows the form again, without a cookie"
    (doseq [body ["password=nope&next=%2F" "next=%2F" ""]]
      (let [r ((auth/login pw) {:body (form-body body)})]
        (is (= 401 (:status r)))
        (is (nil? (get-in r [:headers "Set-Cookie"])))
        (is (str/includes? (:body r) "Wrong password")))))
  (testing "next cannot leave the site"
    (let [r ((auth/login pw) {:body (form-body "password=s3cret&next=%2F%2Fevil.example")})]
      (is (= "/" (get-in r [:headers "Location"])))))
  (testing "the form asks for the password alone"
    (let [body (:body ((auth/login-page pw) {:query-params {:next "/?range=week"}}))]
      (is (str/includes? body "type=\"password\""))
      (is (str/includes? body "value=\"/?range=week\""))
      (is (not (str/includes? body "Wrong password")))))
  (testing "signed in already: straight to next"
    (let [cookie (str auth/cookie-name "=" (auth/token pw (quot (System/currentTimeMillis) 1000)))
          r ((auth/login-page pw) {:headers {"cookie" cookie} :query-params {:next "/?range=week"}})]
      (is (= 303 (:status r)))
      (is (= "/?range=week" (get-in r [:headers "Location"]))))))

(deftest sign-out
  (let [r (auth/logout {})]
    (is (= 303 (:status r)))
    (is (= "/login" (get-in r [:headers "Location"])))
    (is (re-find #"^whiterose_session=; Path=/; Max-Age=0" (get-in r [:headers "Set-Cookie"])))))

(deftest auth-interceptor
  (let [enter   (:enter (auth/interceptor pw))
        respond #(:response (enter {:request %}))
        cookie  (str auth/cookie-name "=" (auth/token pw (quot (System/currentTimeMillis) 1000)))]
    (testing "open without a session: health, the sign-in page and its assets"
      (doseq [uri ["/healthz" "/login" "/logout" "/app.css" "/js/theme.js" "/fonts/archivo-latin.woff2"]]
        (is (nil? (respond {:uri uri :headers {}})) uri)))
    (testing "the page redirects to the sign-in, keeping its query"
      (let [r (respond {:uri "/" :query-string "range=day" :request-method :get :headers {}})]
        (is (= 303 (:status r)))
        (is (= "/login?next=%2F%3Frange%3Dday" (get-in r [:headers "Location"])))))
    (testing "the live view's refresh swaps #view for a sign-in link"
      (let [r (respond {:uri "/view" :query-string "range=day" :request-method :get
                        :headers {"datastar-request" "true"}})]
        (is (= 200 (:status r)))
        (is (= "text/event-stream" (get-in r [:headers "Content-Type"])))
        (is (str/includes? (:body r) "id=\"view\""))
        (is (str/includes? (:body r) "/login?next=%2F%3Frange%3Dday"))))
    (testing "anything else is a 401, without a Basic challenge"
      (doseq [[method uri] [[:post "/ingest"] [:get "/ingest"] [:get "/domain-info"] [:get "/js/main.js"]]]
        (let [r (respond {:uri uri :request-method method :headers {}})]
          (is (= 401 (:status r)) uri)
          (is (nil? (get-in r [:headers "WWW-Authenticate"]))))))
    (testing "a session opens every path"
      (doseq [uri ["/" "/view" "/ingest" "/domain-info"]]
        (is (nil? (respond {:uri uri :request-method :get :headers {"cookie" cookie}})) uri)))
    (testing "a Basic header alone no longer signs in"
      (is (= 303 (:status (respond {:uri "/" :request-method :get
                                    :headers {"authorization" "Basic YTpzM2NyZXQ="}}))))))
  (is (nil? (auth/interceptor nil)) "no password: no interceptor"))

(deftest page-sign-out-link
  (with-redefs [handlers/render-view (constantly {:view [:div#view] :status [:p#status]})]
    (is (str/includes? (:body ((handlers/page {:ui-password pw}) {})) "action=\"/logout\""))
    (is (not (str/includes? (:body ((handlers/page {}) {})) "action=\"/logout\"")))))

(def echo "74:58:f3:a6:ef:59")

(defn- seed-silent!
  "An Echo seen online by the Deco a minute ago, that sent no lookup; the
  Pi-hole host, online too."
  []
  (let [now (quot (System/currentTimeMillis) 1000)]
    (devices/seen! *ds* {:mac echo :vendor "Amazon Technologies Inc." :at (- now 60)})
    (devices/named! *ds* {:mac echo :name "Echo Dot" :source :deco :at (- now 60)})
    (leases/observe! *ds* {:ip "192.168.68.112" :mac echo :source :deco :at (- now 60)})
    (attrs/observe! *ds* {:mac echo :attr :deco :value "Office" :at (- now 60)})
    (devices/named! *ds* {:mac "e4:5f:01:ba:67:41" :name "raspi4" :source :deco :at (- now 60)})
    (leases/observe! *ds* {:ip "192.168.68.129" :mac "e4:5f:01:ba:67:41" :source :deco :at (- now 60)})))

(deftest online-devices-without-lookups-are-listed-as-silent
  (seed!)
  (seed-silent!)
  (let [deps (assoc (deps) :pihole-ips #{"192.168.68.129"})
        body #(:body ((handlers/page deps) {:query-params % :csp-nonce "n"}))
        all  (body {})]
    (is (str/includes? all "<h2 id=\"silent-title\">Silent devices<span class=\"count\"> · 1</span></h2>"))
    (is (str/includes? all "may use\n               hard-coded DNS servers") "the likely cause, not as fact")
    (is (re-find #"<h3 class=\"name\" title=\"Echo Dot\"><a class=\"name-link\" href=\"http://192.168.68.112/\" [^>]*>Echo Dot</a></h3>" all))
    (is (str/includes? all "192.168.68.112") "its address, from the lease")
    (is (str/includes? all "<span class=\"mac\" data-copy=\"74:58:f3:a6:ef:59\">74:58:f3:a6:ef:59</span>")
        "a click copies its MAC")
    (is (str/includes? all "<span class=\"ips\"><span data-copy=\"192.168.68.112\">192.168.68.112</span></span>")
        "a click copies each of its IPs")
    (is (re-find #"Last seen online <span class=\"when\">[A-Z][a-z]{2} \d" all))
    (is (str/includes? all (str "Last lookup <span class=\"hint\"><span aria-describedby=\"hint-silent-74-58-f3-a6-ef-59-never\" class=\"when\" tabindex=\"0\">never</span>"
                                "<span class=\"hint-tip\" id=\"hint-silent-74-58-f3-a6-ef-59-never\" role=\"tooltip\">No lookup from it in whiterose&apos;s history</span></span>")))
    (hints-resolve all)
    (is (not (str/includes? all "raspi4")) "the Pi-hole host's lookups are the Pi-hole card's")
    (is (re-find #"<li data-filter=\"echo dot 74:58:f3:a6:ef:59 amazon technologies inc. 192.168.68.112\" id=\"silent-74-58-f3-a6-ef-59\">" all)
        "the client-side filter can hide it")
    (testing "the text filter"
      (is (str/includes? (body {"q" "echo"}) "id=\"silent\""))
      (is (str/includes? (body {"q" "68.112"}) "id=\"silent\""))
      (is (not (str/includes? (body {"q" "macbook"}) "id=\"silent\""))))
    (testing "the tag filter, whose facets count it"
      (is (str/includes? all "href=\"/?tag=deco%3AOffice\""))
      (let [office (body {"tag" "deco:Office"})]
        (is (str/includes? office "id=\"silent\""))
        (is (not (str/includes? office "<wr-chart")))
        (is (str/includes? office "No device with lookups has these tags in this period."))))
    (testing "a device with lookups in the window is not silent"
      (lookups/insert! *ds* zone [{:id 50 :at (- (quot (System/currentTimeMillis) 1000) 30.0)
                                   :client-ip "192.168.68.112" :device echo :domain "alexa.example"
                                   :qtype "A" :status "FORWARDED" :verdict :allowed}])
      (is (not (str/includes? (body {}) "id=\"silent\""))))))

(deftest first-sightings-are-marked-on-the-card-and-in-the-domains
  (let [now   (quot (System/currentTimeMillis) 1000)
        tv    "aa:bb:cc:00:11:22"
        look  (fn [id device at domain]
                {:id id :at (double at) :client-ip "192.168.68.102" :device device :domain domain
                 :qtype "A" :status "FORWARDED" :verdict :allowed})
        body  #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))]
    (devices/seen! *ds* {:mac mac :vendor "Apple, Inc." :at (- now (* 3 86400))})
    (devices/named! *ds* {:mac mac :name "MacBook" :source :deco :at (- now (* 3 86400))})
    (devices/seen! *ds* {:mac tv :vendor nil :at (- now 3600)})
    (devices/named! *ds* {:mac tv :name "Living room TV" :source :deco :at (- now 3600)})
    (lookups/insert! *ds* zone [(look 1 mac (- now (* 2 86400)) "old.example")
                                (look 2 mac (- now 120) "old.example")
                                (look 3 mac (- now 60) "fresh.example")
                                (look 4 tv (- now 30) "tv.example")])
    (state/put! *ds* :fetched-from (- now (* 3 86400)))
    (state/put! *ds* :fetched-until now)
    (let [all (body {})]
      (is (str/includes? all "Domains<span class=\"toggle-new\">NEW</span><svg")
          "the Domains button of the MacBook marks its new domain")
      (is (str/includes? all "<span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-domains\" role=\"tooltip\">Blocked and allowed domains in this time window. New to this device: 1 domain looked up</span>"))
      (is (not (str/includes? all ">New: ")) "no separate pill for new domains")
      (is (re-find #"<span class=\"hint new-device-hint\"><span aria-describedby=\"hint-device-aa-bb-cc-00-11-22-new-device\" class=\"new\" tabindex=\"0\">NEW</span><span class=\"hint-tip\" id=\"hint-device-aa-bb-cc-00-11-22-new-device\" role=\"tooltip\">First seen on the network [A-Z][a-z]{2} \d+ \d\d:\d\d</span></span><span class=\"hint\"><a [^>]*class=\"btn toggle\"" all)
          "the new device's NEW sits between its name and its Domains button")
      (hints-resolve all)
      (is (= 1 (count (re-seq #"new-device-hint" all))) "the MacBook was seen before"))
    (let [open (body {"open" mac})]
      (is (re-find #"<a class=\"domain\" data-nav=\"\" href=\"/\?domain=fresh.example\">fresh.example</a><span class=\"hint new-hint\"><span aria-describedby=\"hint-new-allowed-\d+\" class=\"new\" tabindex=\"0\">NEW</span><span class=\"hint-tip\" id=\"hint-new-allowed-\d+\" role=\"tooltip\">First looked up by this device [A-Z][a-z]{2} \d+ \d\d:\d\d</span></span>" open))
      (is (not (re-find #"old.example</a><span class=\"hint new-hint\"" open)) "looked up two days ago")
      (is (str/includes? open "First looked up<span class=\"count\"> · 1</span>"))
      (is (str/includes? open (str "<span class=\"first\"><span class=\"hint\"><i aria-describedby=\"hint-first-domain-0\" aria-label=\"allowed\" class=\"swatch allowed\" role=\"img\" tabindex=\"0\"></i>"
                                   "<span class=\"hint-tip\" id=\"hint-first-domain-0\" role=\"tooltip\">First lookup allowed</span></span>"
                                   "<a class=\"domain\" data-nav=\"\" href=\"/?domain=fresh.example\">fresh.example</a>"))
          "the first lookup's verdict, named for screen readers, its hint saying which")
      (hints-resolve open)
      (is (not (str/includes? open "records begin"))))
    (testing "the records' first day marks nothing"
      (state/put! *ds* :fetched-from (- now 3600))
      (let [open (body {"open" mac})]
        (is (not (str/includes? open "toggle-new")))
        (is (not (str/includes? open "new-hint")) "no domain marked new")
        (is (str/includes? open "whiterose&apos;s records begin in this window"))))))

(deftest each-device-shows-whether-it-is-online-now
  (seed!)
  (seed-silent!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        body #(:body ((handlers/page (assoc (deps) :pihole-ips #{"192.168.68.129"}))
                      {:query-params {} :csp-nonce "n"}))
        run! (fn [deco]
               (state/record-source! *ds* :pihole {:at now :outcome "ok"})
               (state/record-source! *ds* :deco {:at now :outcome deco})
               (state/put! *ds* :snapshot-at now))]
    (testing "before the first run: no dot"
      (is (not (str/includes? (body) "class=\"presence"))))
    (leases/observe! *ds* {:ip "192.168.68.102" :mac mac :source :deco :at now})
    (run! "ok")
    (let [b (body)]
      (is (re-find #"<span aria-describedby=\"hint-device-86-91-de-5a-d0-f5-presence\" aria-label=\"Online\" class=\"presence online\" role=\"img\" tabindex=\"0\"></span><span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-presence\" role=\"tooltip\">Online: seen in the last run, \w{3} \d+ \d\d:\d\d</span>" b)
          "the MacBook, seen in this run")
      (is (re-find #"aria-label=\"Offline\" class=\"presence offline\" role=\"img\" tabindex=\"0\"></span><span class=\"hint-tip\" id=\"hint-silent-[^\"]+\" role=\"tooltip\">Offline: not seen by the Deco in the last run, last seen online \w{3} \d+ \d\d:\d\d</span>" b)
          "the silent Echo, last seen a minute before")
      (is (re-find #"</h2><span class=\"hint presence-hint\"><span aria-describedby=\"[^\"]+\" aria-label=\"Online\" class=\"presence online\"" b)
          "after the name, for screen readers")
      (hints-resolve b))
    (testing "missed while the Deco failed: unknown, a dashed ring"
      (run! "failed")
      (is (re-find #"aria-label=\"Online status unknown\" class=\"presence unknown\" role=\"img\" tabindex=\"0\"></span><span class=\"hint-tip\" id=\"[^\"]+\" role=\"tooltip\">Online status unknown: the Deco was not reached in the last run, last seen online " (body))))
    (testing "without the Deco"
      (run! "not-configured")
      (is (str/includes? (body) "Online status unknown: Pi-hole did not see it in the last run and the Deco is not configured")))))

(deftest the-device-viewing-the-page-is-marked-you
  (seed!)
  (seed-silent!)
  (let [now     (quot (System/currentTimeMillis) 1000)
        rotated "aa:bb:cc:00:11:99"
        body    #(:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n" :remote-addr %}))
        yous    #(count (re-seq #"class=\"you\"" %))]
    (leases/observe! *ds* {:ip "192.168.68.102" :mac mac :source :deco :at now})
    (testing "the card of the device holding the request's address"
      (let [b (body "192.168.68.102")]
        (is (re-find #"<span class=\"hint you-hint\"><span aria-describedby=\"hint-device-86-91-de-5a-d0-f5-you\" class=\"you\" tabindex=\"0\">YOU</span><span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-you\" role=\"tooltip\">The device viewing this page: it holds 192.168.68.102, the address this page was requested from</span></span>" b))
        (is (= 1 (yous b)) "on that card only")
        (hints-resolve b)))
    (testing "a silent device's row"
      (let [b (body "192.168.68.112")]
        (is (re-find #"aria-describedby=\"hint-silent-[^\"]+-you\" class=\"you\"" b))
        (is (= 1 (yous b)))))
    (testing "the patch stream marks it too"
      (is (str/includes? (:body ((handlers/view (deps)) {:query-params {} :remote-addr "192.168.68.102"}))
                         "hint-device-86-91-de-5a-d0-f5-you")))
    (testing "no open lease, no mark"
      (is (zero? (yous (body "127.0.0.1"))))
      (is (zero? (yous (body nil))))
      (is (zero? (yous (body "192.168.68.250"))) "an address no run saw"))
    (testing "a MAC merged into a device marks that device's card"
      (devices/seen! *ds* {:mac rotated :at now})
      (merges/record! *ds* {:mac rotated :into mac :from (- now 3600.0) :now now})
      (leases/observe! *ds* {:ip "192.168.68.140" :mac rotated :source :deco :at now})
      (let [b (body "192.168.68.140")]
        (is (str/includes? b "hint-device-86-91-de-5a-d0-f5-you"))
        (is (= 1 (yous b)))))))

(deftest the-cards-sort-busiest-first-by-name-or-by-address
  (let [now   (quot (System/currentTimeMillis) 1000)
        macs  {"Zebra TV" "aa:00:00:00:00:01" "apple tv" "aa:00:00:00:00:02" "Mantel clock" "aa:00:00:00:00:03"}
        ;; name, address, lookups
        devs  [["Zebra TV" "192.168.68.20" 3] ["apple tv" "192.168.68.100" 1] ["Mantel clock" "192.168.68.9" 2]]
        id    (atom 0)]
    (doseq [[nm ip n] devs
            :let [m (macs nm)]]
      (devices/seen! *ds* {:mac m :at now})
      (devices/named! *ds* {:mac m :name nm :source :deco :at now})
      (lookups/insert! *ds* zone (vec (for [i (range n)]
                                        {:id (swap! id inc) :at (- now 120.0 i) :client-ip ip :device m
                                         :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}))))
    (state/put! *ds* :fetched-from (- now 86400))
    (state/put! *ds* :fetched-until now)
    (let [body  #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
          order (fn [b] (->> (re-seq #"<section class=\"row\"[^>]*>.*?<h2 class=\"name\" title=\"([^\"]+)\"" b)
                             (mapv second)))]
      (is (= ["Zebra TV" "Mantel clock" "apple tv"] (order (body {}))) "busiest first")
      (is (= ["apple tv" "Mantel clock" "Zebra TV"] (order (body {"sort" "name"}))) "A to Z, case ignored")
      (is (= ["Mantel clock" "Zebra TV" "apple tv"] (order (body {"sort" "address"}))) ".9, .20, .100")
      (testing "the switch: links that keep the view, the current one pressed"
        (let [b (body {"sort" "name" "q" "t"})]
          (is (re-find #"<div class=\"sorts\"><span class=\"label\">Sort</span><div aria-label=\"Sort devices\" class=\"seg\" role=\"group\">" b))
          (is (re-find #"<a aria-current=\"true\" [^>]*href=\"/\?q=t&amp;sort=name\">Name</a>" b))
          (is (str/includes? b "href=\"/?q=t\"") "Busiest")
          (is (str/includes? b "href=\"/?q=t&amp;sort=address\""))
          (is (re-find #"</nav><div class=\"sorts\">" b) "right of the tags")
          (hints-resolve b))))))

(deftest the-cards-group-by-vendor-sorted-inside-each-group
  (let [now  (quot (System/currentTimeMillis) 1000)
        ;; name, MAC, vendor, address, lookups
        devs [["Zebra TV" "aa:00:00:00:00:01" "Samsung" "192.168.68.20" 3]
              ["apple tv" "aa:00:00:00:00:02" "Apple, Inc." "192.168.68.100" 1]
              ["Mantel clock" "aa:00:00:00:00:03" nil "192.168.68.9" 2]
              ["iPad" "aa:00:00:00:00:04" "Apple, Inc." "192.168.68.30" 4]]
        id   (atom 0)]
    (doseq [[nm m vendor ip n] devs]
      (devices/seen! *ds* {:mac m :vendor vendor :at now})
      (devices/named! *ds* {:mac m :name nm :source :deco :at now})
      (lookups/insert! *ds* zone (vec (for [i (range n)]
                                        {:id (swap! id inc) :at (- now 120.0 i) :client-ip ip :device m
                                         :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}))))
    (state/put! *ds* :fetched-from (- now 86400))
    (state/put! *ds* :fetched-until now)
    (let [body   #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
          ;; Each group up to the next: its data-group, name, count and cards' names.
          groups (fn [b] (->> (rest (str/split b #"<details class=\"group\" "))
                              (mapv (fn [g]
                                      (let [[_ dg label n] (re-find #"^data-group=\"([^\"]+)\" open=\"open\"><summary>.*?<span class=\"label\">([^<]+)</span><span class=\"count\">([^<]+)</span></summary>" g)]
                                        [dg label n (mapv second (re-seq #"<h2 class=\"name\" title=\"([^\"]+)\"" g))])))))]
      (is (= [["vendor/vendor:apple, inc." "Apple, Inc." " · 2 devices" ["apple tv" "iPad"]]
              ["vendor/vendor:samsung" "Samsung" " · 1 device" ["Zebra TV"]]
              ["vendor/other" "Other" " · 1 device" ["Mantel clock"]]]
             (groups (body {"group" "vendor" "sort" "name"})))
          "A to Z, Other last; each group's cards by name")
      (is (= ["iPad" "apple tv"] (last (first (groups (body {"group" "vendor"}))))) "busiest first inside")
      (is (empty? (groups (body {}))) "no groups by default")
      (testing "the switch: links that keep the view, the current one pressed, after the order"
        (let [b (body {"group" "vendor" "sort" "name"})]
          (is (re-find #"</div></div><div class=\"sorts groupings\"><span class=\"label\">Group</span><div aria-label=\"Group devices\" class=\"seg\" role=\"group\">" b))
          (is (re-find #"<a aria-current=\"true\" [^>]*href=\"/\?sort=name&amp;group=vendor\">Vendor</a>" b))
          (is (str/includes? b "href=\"/?sort=name\"") "None")
          (is (str/includes? b "href=\"/?sort=name&amp;group=presence\""))
          (hints-resolve b))))))

(deftest a-domain-pivots-to-the-devices-that-look-it-up
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        tv   "aa:bb:cc:00:11:22"
        body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))]
    (state/put! *ds* :fetched-from (- now (* 3 86400)))
    (devices/seen! *ds* {:mac tv :vendor nil :at now})
    (devices/named! *ds* {:mac tv :name "Living room TV" :source :deco :at now})
    (lookups/insert! *ds* zone [{:id 60 :at (- now 60.0) :client-ip "192.168.68.110" :device tv
                                 :domain "b.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (let [all   (body {})
          pivot (body {"domain" "a.example"})]
      (is (str/includes? all "Living room TV"))
      (is (not (str/includes? all "class=\"pivot\"")) "no pivot without one")
      (is (str/includes? pivot "<h2 class=\"pivot-what\">Devices that looked up <span class=\"target\">a.example</span><span class=\"count\"> · 1 device</span></h2>"))
      (is (str/includes? pivot "MacBook &lt;Pro&gt;"))
      (is (not (str/includes? pivot "Living room TV")) "the TV never looked it up")
      (is (str/includes? pivot "<a class=\"btn clear\" data-nav=\"\" href=\"/\">All devices</a>"))
      (is (re-find #"<p class=\"reach\"><span>First <span class=\"when\">[A-Z][a-z]{2}\u00a0\d+\u00a0\d\d:\d\d</span></span><span>Last <span class=\"when\">" pivot)
          "first and last seen, to the minute")
      (is (str/includes? pivot "data-pivot-base=\"?\""))
      (is (str/includes? pivot "href=\"/?day=") "day links keep it…")
      (is (str/includes? pivot "&amp;domain=a.example\"") "…with the pivot")
      (is (str/includes? pivot "<input name=\"domain\" type=\"hidden\" value=\"a.example\" />") "the forms carry it"))
    (testing "the TV's domain: its trace counts that domain only"
      (lookups/insert! *ds* zone [{:id 61 :at (- now 30.0) :client-ip "192.168.68.110" :device tv
                                   :domain "c.example" :qtype "A" :status "GRAVITY" :verdict :blocked}])
      (let [b (body {"domain" "c.example"})]
        (is (str/includes? b "aria-label=\"Living room TV: 1 lookup, 1 blocked (100.0%), peak 1/min\""))))
    (testing "a domain nobody looked up"
      (is (str/includes? (body {"domain" "nowhere.example"}) "No device looked up nowhere.example in this period.")))
    (testing "a first sighting in the records' first day is not a first"
      (state/put! *ds* :fetched-from (- now 3600))
      (let [b (body {"domain" "a.example"})]
        (is (re-find #"First <span class=\"hint\"><span aria-describedby=\"(hint-device-[^\"]+-first)\" class=\"when\" tabindex=\"0\">since records began</span><span class=\"hint-tip\" id=\"\1\" role=\"tooltip\">First looked up [A-Z][a-z]{2} \d+ \d\d:\d\d, in whiterose&apos;s first 24 hours: most likely before</span></span>"
                     b))
        (hints-resolve b)))
    (testing "the patch stream pivots too"
      (is (str/includes? (:body ((handlers/view (deps)) {:query-params {"domain" "b.example"}})) "Living room TV")))))

(deftest a-pivot-leaves-out-what-is-about-all-lookups
  (seed!)
  (seed-silent!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        body #(:body ((handlers/page (assoc (deps) :pihole-ips #{"192.168.68.129"})) {:query-params % :csp-nonce "n"}))]
    (lookups/insert! *ds* zone [{:id 70 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "123.68.168.192.in-addr.arpa" :qtype "PTR" :status "CACHE" :verdict :allowed}])
    (is (str/includes? (body {}) "id=\"silent\""))
    (is (str/includes? (body {}) ">1 local</a>"))
    (let [b (body {"domain" "a.example"})]
      (is (not (str/includes? b "id=\"silent\"")) "no silent devices")
      (is (not (str/includes? b "pill lan")) "no home-network lookups"))))

(deftest a-company-pivots-across-its-domains
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))]
    (with-redefs [trackerdb/min-domains 1]
      (trackerdb/import! *ds* {"organizations" {"google" {"name" "Google"}}
                               "patterns"      {"ads" {"name" "Google Ads" "organization" "google"}}
                               "domains"       {"doubleclick.net" "ads"}}
                         "file:test" 1000))
    (lookups/insert! *ds* zone [{:id 80 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "g.doubleclick.net" :qtype "A" :status "GRAVITY" :verdict :blocked}])
    (domain-companies/refresh! *ds*)
    (let [b (body {"company" "google"})]
      (is (str/includes? b "Devices that reached Google<span class=\"count\"> · 1 device</span>"))
      (is (str/includes? b "the domains TrackerDB lists for Google"))
      (is (str/includes? b "MacBook &lt;Pro&gt;: 1 lookup, 1 blocked") "only the company's lookups"))
    (testing "an id TrackerDB does not list says so"
      (let [b (body {"company" "nobody"})]
        (is (str/includes? b "“nobody” is not a company in the loaded TrackerDB."))
        (is (str/includes? b "No device reached nobody in this period."))))
    (testing "the domain card knows the company's id"
      (is (str/includes? (:body ((handlers/domain-info (deps)) {:query-params {:d "g.doubleclick.net"}}))
                         "\"company-id\":\"google\"")))))

(deftest companies-first-reached-link-to-their-pivot
  (let [now  (quot (System/currentTimeMillis) 1000)]
    (devices/named! *ds* {:mac mac :name "MacBook" :source :deco :at (- now (* 3 86400))})
    (with-redefs [trackerdb/min-domains 1]
      (trackerdb/import! *ds* {"organizations" {"google" {"name" "Google"}}
                               "patterns"      {"ads" {"name" "Google Ads" "organization" "google"}}
                               "domains"       {"doubleclick.net" "ads"}}
                         "file:test" 1000))
    (lookups/insert! *ds* zone [{:id 90 :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                 :domain "doubleclick.net" :qtype "A" :status "GRAVITY" :verdict :blocked}])
    (domain-companies/refresh! *ds*)
    (state/put! *ds* :fetched-from (- now (* 3 86400)))
    (state/put! *ds* :fetched-until now)
    (let [b (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))]
      (is (str/includes? b (str "<span class=\"who\"><span class=\"hint\"><a aria-describedby=\"hint-company-google\" data-nav=\"\" href=\"/?company=google\">Google</a>"
                                "<span class=\"hint-tip\" id=\"hint-company-google\" role=\"tooltip\">Devices that reached Google</span></span>"
                                "<span class=\"ip\"> via doubleclick.net</span></span>")))
      (hints-resolve b)
      (testing "the rows carry what the page orders and filters them by"
        (is (str/includes? b "<div class=\"list-tools needs-js\">") "the control, hidden without JavaScript")
        (is (str/includes? b (str "<li data-company=\"Google\" data-i=\"0\" data-n=\"1\" data-name=\"doubleclick.net\" data-site=\"doubleclick.net\">"
                                  "<a class=\"domain\" data-nav=\"\" href=\"/?domain=doubleclick.net\">doubleclick.net</a>"))
            "a blocked domain: its place, lookups, site and company's name")
        (is (str/includes? b "<li data-company=\"Google\" data-i=\"0\" data-n=\"1\" data-name=\"Google\" data-via=\"doubleclick.net\">")
            "a company first reached: its lookups in the window, and the domain it was reached via")
        (is (re-find #"<span class=\"n\">[A-Z][a-z]{2} \d+ \d\d:\d\d · 1×<span class=\"vh\"> lookup</span></span>" b)
            "a first sighting shows its lookups in the window")
        (is (not (str/includes? b "data-cut")) "no list is cut")))))

(deftest a-cut-list-has-its-every-row-a-fetch-away
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)]
    (lookups/insert! *ds* zone (mapv (fn [i] {:id (+ 100 i) :at (- now 60.0) :client-ip "192.168.68.102" :device mac
                                              :domain (format "d%03d.example" i) :qtype "A" :status "GRAVITY" :verdict :blocked})
                                     (range 105)))
    (let [page (:body ((handlers/page (deps)) {:query-params {"open" mac} :csp-nonce "n"}))
          res  ((handlers/domain-lists-rows (deps)) {:query-params {"open" mac}})
          rows (:body res)]
      (is (re-find #"<div class=\"list-tools needs-js\" data-cut=\"true\" data-lists-key=\"\d+-\d+-\d+\">" page)
          "the control knows a list is cut, and for which window and data")
      (is (= 100 (count (re-seq #"href=\"/\?domain=d\d{3}\.example\"" page))) "the page lists the busiest 100")
      (is (str/includes? page "and 5 more domains"))
      (testing "GET /domain-lists: every row of the open device's lists"
        (is (= 200 (:status res)))
        (is (= "text/html; charset=utf-8" (get-in res [:headers "Content-Type"])))
        (is (= 105 (count (re-seq #"href=\"/\?domain=d\d{3}\.example\"" rows))))
        (is (str/includes? rows "<a class=\"domain\" data-nav=\"\" href=\"/?domain=a.example\">a.example</a>") "the allowed list too")
        (is (not (str/includes? rows "more domain")) "nothing left out"))
      (is (= 404 (:status ((handlers/domain-lists-rows (deps)) {:query-params {}}))) "no device open"))))

(deftest a-pivot-before-the-raw-log-hatches-its-minutes
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)
        old (- now (* 3 86400))
        day (str (java.time.LocalDate/ofInstant (java.time.Instant/ofEpochSecond old) zone))]
    (state/put! *ds* :fetched-from (- now (* 5 86400)))
    (lookups/insert! *ds* zone [{:id 95 :at (double old) :client-ip "192.168.68.102" :device mac
                                 :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (lookups/prune! *ds* (- now 86400))
    (let [b (:body ((handlers/page (deps)) {:query-params {"day" day "domain" "a.example"} :csp-nonce "n"}))]
      (is (str/includes? b "MacBook &lt;Pro&gt;") "listed from the daily counts")
      (is (str/includes? b "1 more lookup on days kept as daily counts only"))
      (is (re-find #"Lookups before [A-Z][a-z]{2} \d+ \d\d:\d\d are kept as daily counts only" b))
      (is (re-find #"data-covered-from=\"(\d+)\"" b))
      (is (< (- now 86400) (parse-long (second (re-find #"data-covered-from=\"(\d+)\"" b))))
          "the hatch reaches the raw log's start"))))

(deftest a-week-and-a-month-are-ranges-of-the-toolbar
  (seed!)
  (let [body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        day  (body {})
        week (body {"range" "week"})
        month (body {"range" "month"})]
    (is (re-find (re-pattern (str "<div aria-label=\"Range\" class=\"seg ranges\" role=\"group\">"
                                  "<span class=\"hint\"><a aria-current=\"true\" aria-describedby=\"hint-range-day\" class=\"btn\" data-nav=\"\" href=\"/\">Day</a>"
                                  "<span class=\"hint-tip\" id=\"hint-range-day\" role=\"tooltip\">A day, minute by minute</span></span>"
                                  "<span class=\"hint\"><a aria-describedby=\"hint-range-week\" class=\"btn\" data-nav=\"\" href=\"/\\?range=week\">Week</a>"
                                  "<span class=\"hint-tip\" id=\"hint-range-week\" role=\"tooltip\">[^<]+</span></span>"
                                  "<span class=\"hint\"><a aria-describedby=\"hint-range-month\" class=\"btn\" data-nav=\"\" href=\"/\\?range=month\">Month</a>"
                                  "<span class=\"hint-tip\" id=\"hint-range-month\" role=\"tooltip\">[^<]+</span></span></div>"))
                 day)
        "links, the current range pressed, each with what it shows")
    (is (not (re-find #"aria-label=\"(Previous|Next) day\"[^>]* title=" day)) "an icon button's name is enough")
    (hints-resolve day)
    (is (str/includes? day "data-pan-step=\"60\""))
    (is (re-find #"<a aria-current=\"true\" aria-describedby=\"hint-range-week\" class=\"btn\" data-nav=\"\" href=\"/\?range=week\">Week</a>" week))
    (is (str/includes? week "aria-label=\"Previous week\""))
    (is (str/includes? week "<span aria-disabled=\"true\" aria-label=\"Next week\" class=\"btn disabled\">") "no week after this one")
    (is (str/includes? week "data-bucket=\"3600\""))
    (is (str/includes? week "data-pan-step=\"3600\""))
    (is (not (str/includes? week "data-edges")))
    (is (str/includes? week "<input name=\"range\" type=\"hidden\" value=\"week\" />") "the day picker keeps the range")
    (is (not (re-find #"class=\"btn on\"[^>]*>Last 24 h<" week)) "not the last 24 h")
    (is (str/includes? week "<wr-chart"))
    (is (str/includes? month "aria-label=\"Previous month\""))
    (is (re-find #"data-edges=\"\d+(,\d+){27,31}\"" month) "a month's days")
    (is (re-find #"<span class=\"range\">[A-Z][a-z]+ \d{4}</span>" month) "named as a month")))

(deftest a-month-lists-old-days-from-the-daily-counts
  (seed!)
  (let [now  (quot (System/currentTimeMillis) 1000)
        old  (- now (* 3 86400))
        ld   (java.time.LocalDate/ofInstant (java.time.Instant/ofEpochSecond old) zone)
        [d0 d1] [(.toEpochSecond (.atStartOfDay ld zone)) (.toEpochSecond (.atStartOfDay (.plusDays ld 1) zone))]
        body #(:body ((handlers/page (deps)) {:query-params (merge {"range" "month" "day" (str ld) "open" mac} %)
                                              :csp-nonce "n"}))]
    (state/put! *ds* :fetched-from (- now (* 5 86400)))
    (lookups/insert! *ds* zone [{:id 96 :at (double old) :client-ip "192.168.68.102" :device mac
                                 :domain "old.example" :qtype "A" :status "FORWARDED" :verdict :allowed}])
    (lookups/prune! *ds* (- now 86400))
    (let [b (body {})]
      (is (re-find #">old.example</a>(<span class=\"hint new-hint\">.*?</span></span>)?<span class=\"n\">1</span>" b)
          "the whole month: pruned days from their daily counts")
      (is (not (str/includes? b "no longer listed"))))
    (let [b (body {"sel" (str d0 "-" d1)})]
      (is (re-find #">old.example</a>(<span class=\"hint new-hint\">.*?</span></span>)?<span class=\"n\">1</span>" b) "its day's bar")
      (is (str/includes? b (str "Bar " (.format (java.time.format.DateTimeFormatter/ofPattern "MMM d") ld) " only"))
          "a whole-day bar is named by its day"))
    (let [h (* 3600 (quot old 3600))
          b (body {"sel" (str h "-" (+ h 3600))})]
      (when (<= d0 h (- d1 3600))
        (is (not (re-find #">old.example</a>(<span class=\"hint new-hint\">.*?</span></span>)?<span class=\"n\">" b))
            "an hour of it: the raw log no longer has it")
        (is (re-find #"lookups before [A-Z][a-z]{2} \d+ \d\d:\d\d are no longer listed" b))
        (is (str/includes? b " (1 h) only"))))))

(deftest a-pivot-over-a-week
  (seed!)
  (let [b (:body ((handlers/page (deps)) {:query-params {"range" "week" "domain" "a.example"} :csp-nonce "n"}))]
    (is (str/includes? b "Devices that looked up <span class=\"target\">a.example</span>"))
    (is (str/includes? b "MacBook &lt;Pro&gt;: 1 lookup"))
    (is (str/includes? b "href=\"/?range=month&amp;domain=a.example\"") "switching range keeps the pivot")))

(defn- seed-unusual!
  "A TV busy every evening (18:00-24:00) for the 40 days before yesterday,
  then busy at 03:00 yesterday: [tv yesterday]."
  []
  (let [now   (quot (System/currentTimeMillis) 1000)
        tv    "aa:bb:cc:00:11:22"
        ld    (.minusDays (java.time.LocalDate/now zone) 1)
        start (.toEpochSecond (.atStartOfDay ld zone))]
    (devices/seen! *ds* {:mac tv :vendor nil :at now})
    (devices/named! *ds* {:mac tv :name "Living room TV" :source :deco :at now})
    (doseq [d (range 1 41) h (range 18 24)]
      (jdbc/execute! *ds* ["INSERT INTO hour_count (device, hour, allowed) VALUES (?, ?, ?)"
                           tv (+ (quot start 3600) (* -24 d) h) 300]))
    (lookups/insert! *ds* zone (for [i (range 150)]
                                 {:id (+ 1000 i) :at (+ start (* 3 3600) 600.0 i) :client-ip "192.168.68.110"
                                  :device tv :domain "late.example" :qtype "A" :status "FORWARDED" :verdict :allowed}))
    (state/put! *ds* :fetched-from (- now (* 60 86400)))
    (state/put! *ds* :fetched-until now)
    [tv ld start]))

(deftest busy-hours-a-device-is-usually-quiet-in-are-marked
  (let [[tv ld start] (seed-unusual!)
        body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        span (str (+ start (* 3 3600)) "|" (+ start (* 4 3600)) "|")]
    (testing "a day: the hour on the trace, its reason, the card's mark and the facet"
      (let [b (body {"day" (str ld)})]
        (is (str/includes? b (str "data-unusual=\"" span "unusual 03:00–04:00 · 150 lookups · usually quiet 00:00–18:00\"")))
        (is (str/includes? b "Living room TV: 150 lookups, peak 60/min; usually quiet 00:00–18:00; unusual 03:00–04:00 · 150 lookups · usually quiet 00:00–18:00\"")
            "in the trace's figures")
        (is (str/includes? b (str "data-quiet=\"" start "|" (+ start (* 18 3600)) "|usually quiet 00:00–18:00\""))
            "its usually quiet hours shaded")
        (is (re-find (re-pattern (str "<a aria-describedby=\"(hint-device-[^\"]+-unusual)\" class=\"pill unusual\" data-nav=\"\" href=\"/\\?day=" ld "&amp;open=" tv
                                      "&amp;sel=" (+ start (* 3 3600)) "-" (+ start (* 4 3600)) "\">Unusual hours</a>"
                                      "<span class=\"hint-tip\" id=\"\\1\" role=\"tooltip\">Busy at hours it is usually quiet, in this window \\(03:00–04:00\\)"))
                     b)
            "a link to its domains in that hour")
        (hints-resolve b)
        (is (str/includes? b "tag=flag%3Aunusual-hours\""))
        (is (str/includes? (body {"day" (str ld) "tag" "flag:unusual-hours"}) "Living room TV"))
        (is (not (str/includes? b ">Learning</span>")))))
    (testing "a week and a month date their spans"
      (doseq [r ["week" "month"]]
        (is (re-find (re-pattern (str "data-unusual=\"" span "unusual [A-Z][a-z]{2} \\d+ 03:00–04:00 · 150 lookups"))
                     (body {"range" r "day" (str ld)}))
            r)))
    (testing "a week shades its quiet hours; a month's day bars do not"
      (is (str/includes? (body {"range" "week" "day" (str ld)}) "data-quiet=\""))
      (is (not (str/includes? (body {"range" "month" "day" (str ld)}) "data-quiet="))))
    (testing "zoomed to the evening: nothing unusual in it"
      (let [b (body {"day" (str ld) "from" (str (+ start (* 18 3600))) "to" (str (+ start (* 22 3600)))})]
        (is (not (str/includes? b "data-unusual")))
        (is (not (str/includes? b "data-quiet")) "nor usually quiet")
        (is (not (str/includes? b "pill unusual")))))
    (testing "a pivot counts one target's lookups: no unusual hours, no learning"
      (let [b (body {"day" (str ld) "domain" "late.example"})]
        (is (str/includes? b "Living room TV"))
        (is (not (str/includes? b "data-unusual")))
        (is (not (str/includes? b "data-quiet")))
        (is (not (str/includes? b "Unusual hours")))
        (is (not (str/includes? b ">Learning</span>")))))))

(deftest a-device-without-enough-history-is-learning
  (seed!)
  (let [b (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))]
    (is (str/includes? b (str "<span aria-describedby=\"hint-device-86-91-de-5a-d0-f5-learning\" class=\"learning\" tabindex=\"0\">Learning</span>"
                              "<span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-learning\" role=\"tooltip\">Not enough history yet to know when this device is usually quiet (0 of 7 days). Unusual hours will be marked after that.</span>")))
    (is (not (str/includes? b "data-unusual")))
    (is (not (str/includes? b "data-quiet")) "no quiet hours to shade")
    (is (not (str/includes? b "flag%3Aunusual-hours")) "no facet")))

(deftest merged-addresses-read-as-one-device
  (seed!)
  (let [now     (quot (System/currentTimeMillis) 1000)
        rotated "b2:27:2e:8d:ce:7a"
        body    #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        cards   #(count (re-seq #"<wr-chart" %))]
    (devices/seen! *ds* {:mac rotated :vendor nil :at (- now 600)})
    (devices/named! *ds* {:mac rotated :name "iPhone" :source :deco :at (- now 600)})
    (attrs/observe! *ds* {:mac mac :attr :deco :value "Office" :at (- now 3600)})
    (attrs/observe! *ds* {:mac rotated :attr :deco :value "Kitchen" :at (- now 600)})
    (lookups/insert! *ds* zone [{:id 70 :at (- now 300.0) :client-ip "192.168.68.120" :device rotated
                                 :domain "rotated.example" :qtype "A" :status "FORWARDED" :verdict :allowed}
                                {:id 71 :at (- now 290.0) :client-ip "192.168.68.120" :device rotated
                                 :domain "a.example" :qtype "A" :status "FORWARDED" :verdict :blocked}])
    (let [before (body {})]
      (is (= 2 (cards before)))
      (is (str/includes? before (str "<code class=\"command\" data-copy=\"whiterose merge " rotated " &lt;its MAC&gt; [FROM]\">"
                                     "whiterose merge " rotated " &lt;its MAC&gt; [FROM]</code>"))
          "a private address hints at a merge, the command a click copies"))
    (merges/record! *ds* {:mac rotated :into mac :from (- now 3600.0) :now now})
    (let [all (body {})]
      (is (= 1 (cards all)) "one card")
      (is (str/includes? all "aria-label=\"MacBook &lt;Pro&gt;: 3 lookups") "its lookups add up")
      (is (re-find (re-pattern (str "<p class=\"merged\"><span class=\"hint\"><span aria-describedby=\"hint-device-86-91-de-5a-d0-f5-merged\" class=\"also\" tabindex=\"0\">Also</span>"
                                    "<span class=\"hint-tip\" id=\"hint-device-86-91-de-5a-d0-f5-merged\" role=\"tooltip\">Merged into this device by hand \\(whiterose merge\\)[^<]*</span></span> <span><span class=\"mac\" data-copy=\"" rotated "\">" rotated
                                    "</span> <span class=\"when\">since [A-Z][a-z]{2}.\\d+.\\d\\d:\\d\\d</span></span></p>"))
                   all)
          "the card lists the merged address and since when")
      (hints-resolve all)
      (is (str/includes? all "href=\"/?tag=deco%3AKitchen\"") "the newest of its addresses' tags")
      (is (not (str/includes? all "deco%3AOffice")))
      (is (str/includes? (body {"q" "ce:7a"}) "<wr-chart") "found by its merged address"))
    (let [open (body {"open" mac})]
      (is (str/includes? open ">rotated.example</a>") "its domains include the merged address's")
      (is (re-find #"(?s)Blocked.*>a\.example</a>" open)))
    (testing "undone, the addresses are two devices again"
      (merges/close! *ds* rotated nil)
      (let [all (body {})]
        (is (= 2 (cards all)))
        (is (not (str/includes? all "class=\"merged\"")))))))

(def ptr-name "lb._dns-sd._udp.0.68.168.192.in-addr.arpa")

(defn- seed-ptr!
  "Beside `seed!`'s lookup of a.example: three PTR lookups by the same
  device, and an Echo online that made PTR lookups only."
  []
  (seed!)
  (let [now (quot (System/currentTimeMillis) 1000)
        ptr (fn [id at device]
              {:id id :at at :client-ip "192.168.68.102" :device device
               :domain ptr-name :qtype "PTR" :status "FORWARDED" :verdict :allowed})]
    (devices/seen! *ds* {:mac echo :vendor "Amazon Technologies Inc." :at (- now 60)})
    (leases/observe! *ds* {:ip "192.168.68.112" :mac echo :source :deco :at (- now 60)})
    (lookups/insert! *ds* zone [(ptr 2 (- now 110.0) mac) (ptr 3 (- now 100.0) mac) (ptr 4 (- now 90.0) mac)
                                (ptr 5 (- now 80.0) echo)])))

(deftest names-only-hides-ptr-lookups-and-says-how-many
  (seed-ptr!)
  (let [body #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        all  (body {})
        only (body {"qtype" "-PTR"})]
    (testing "every lookup by default, with a way to names only"
      (is (str/includes? all "<a aria-current=\"true\" aria-describedby=\"hint-qtype-all\" class=\"btn\" data-nav=\"\" href=\"/\">All lookups</a>"))
      (is (str/includes? all "href=\"/?qtype=-PTR\""))
      (is (str/includes? all "id=\"device-74-58-f3-a6-ef-59\"") "the PTR-only device has a card")
      (is (not (str/includes? all "PTR lookups hidden"))))
    (testing "names only"
      (is (str/includes? only (str "<a aria-current=\"true\" aria-describedby=\"hint-qtype-names\" class=\"btn\" data-nav=\"\" href=\"/?qtype=-PTR\">Names only</a>"
                                   "<span class=\"hint-tip\" id=\"hint-qtype-names\" role=\"tooltip\">Hide PTR lookups")))
      (hints-resolve only)
      (is (not (str/includes? only "<span class=\"hidden\">")) "no summary beside the switch")
      (is (str/includes? only "MacBook &lt;Pro&gt;: 1 lookup") "the trace counts the name only")
      (is (str/includes? only "; 3 PTR lookups hidden") "and says what it hides")
      (is (not (str/includes? only "id=\"device-74-58-f3-a6-ef-59\"")) "no card for PTR lookups only")
      (is (not (str/includes? only "id=\"silent\"")) "nor is it silent: its lookups reached Pi-hole")
      (is (str/includes? only (str "href=\"/?open=" mac "&amp;qtype=-PTR\"")) "links keep the filter"))
    (testing "the open device's domains"
      (is (str/includes? (body {"open" mac}) ptr-name))
      (let [open (body {"open" mac "qtype" "-PTR"})]
        (is (str/includes? open "a.example"))
        (is (not (str/includes? open (str ">" ptr-name "<"))) "the PTR name is not listed")))))

(deftest names-only-with-nothing-but-ptr-lookups
  (seed-ptr!)
  (jdbc/execute! *ds* ["DELETE FROM minute_count WHERE device = ? AND minute * 60 < ?" mac
                       (- (quot (System/currentTimeMillis) 1000) 115)])
  (jdbc/execute! *ds* ["DELETE FROM hour_count"])
  (jdbc/execute! *ds* ["DELETE FROM lookup WHERE domain_id = (SELECT id FROM domain WHERE name = 'a.example')"])
  (let [body (:body ((handlers/page (deps)) {:query-params {"qtype" "-PTR" "domain" ptr-name} :csp-nonce "n"}))]
    (is (str/includes? body "Only PTR lookups in this period, hidden by Names only.")
        "a pivot to a reverse name under names only")
    (is (str/includes? body "<a data-nav=\"\" href=\"/?domain=") "a way back to every lookup")))

(deftest names-only-before-ptr-lookups-were-told-apart
  (seed-ptr!)
  (let [now   (quot (System/currentTimeMillis) 1000)
        since (query-types/counted-from zone (- now 3600))]
    (state/put! *ds* :ptr-counted-from (- now 3600))
    (let [body (:body ((handlers/page (deps)) {:query-params {"qtype" "-PTR"} :csp-nonce "n"}))]
      (is (str/includes? body (str "data-covered-from=\"" since "\"")) "earlier minutes are hatched")
      (is (str/includes? body "told apart from ") "and the filter says so"))
    (let [body (:body ((handlers/page (deps)) {:query-params {} :csp-nonce "n"}))]
      (is (not (str/includes? body (str "data-covered-from=\"" since "\""))) "every lookup: nothing to hatch"))))

(defn- seed-retries!
  "A phone that asked four names again and again, waiting longer each time,
  at 03:00 yesterday: [phone yesterday start-of-yesterday]."
  []
  (let [now   (quot (System/currentTimeMillis) 1000)
        phone "aa:bb:cc:00:11:33"
        ld    (.minusDays (java.time.LocalDate/now zone) 1)
        start (.toEpochSecond (.atStartOfDay ld zone))
        t     (+ start (* 3 3600))]
    (devices/seen! *ds* {:mac phone :vendor nil :at now})
    (devices/named! *ds* {:mac phone :name "Guest phone" :source :deco :at now})
    (lookups/insert! *ds* zone (for [k (range 4) [j w] (map-indexed vector [0 1 3 7])]
                                 {:id (+ 2000 (* 4 k) j) :at (double (+ t w)) :client-ip "192.168.68.125"
                                  :device phone :domain (str "name" k ".example") :qtype "A"
                                  :status "FORWARDED" :verdict :allowed}))
    (state/put! *ds* :fetched-from (- now (* 3 86400)))
    (state/put! *ds* :fetched-until now)
    [phone ld t]))

(deftest minutes-a-device-kept-asking-again-are-marked
  (let [[phone ld t] (seed-retries!)
        body  #(:body ((handlers/page (deps)) {:query-params % :csp-nonce "n"}))
        label "no answer? 03:00–03:01 · 8 retried lookups"]
    (testing "a day: the burst on the trace, in its figures, the card's mark and the facet"
      (let [b (body {"day" (str ld)})]
        (is (str/includes? b (str "data-retries=\"" t "|" (+ t 60) "|" label "\"")))
        (is (str/includes? b (str "Guest phone: 16 lookups, peak 16/min; " label "\"")) "in the trace's figures")
        (is (re-find (re-pattern (str "<a aria-describedby=\"(hint-device-[^\"]+-retries)\" class=\"pill retries\" data-nav=\"\" href=\"/\\?day=" ld
                                      "&amp;from=" (- t 900) "&amp;to=" (+ t 960) "&amp;open=" phone "&amp;sel=" t "-" (+ t 60) "\"><span class=\"kind\"><svg[^>]*>.*?</svg></span>8 retries</a>"
                                      "<span class=\"hint-tip\" id=\"\\1\" role=\"tooltip\">No answer\\? Asked for the same names again and again, waiting longer each time, in this window \\(03:00–03:01\\)"))
                     b)
            "a link zooming to that minute in context, its domains open")
        (is (str/includes? b "Zoom to 03:00–03:01 and open its domains"))
        (hints-resolve b)
        (is (re-find #"href=\"/\?day=[^\"]*tag=flag%3Ano-answer\"><span class=\"kind\"><svg[^>]*>.*?</svg></span>retries<span class=\"n\">1</span></a><span class=\"hint-tip\"[^>]*>Show only devices that kept asking again \(answers probably not reaching them\) in this window</span>" b)
            "the facet carries the circling arrow and says what retries means")
        (is (str/includes? (body {"day" (str ld) "tag" "flag:no-answer"}) "Guest phone"))))
    (testing "a week dates it"
      (is (re-find #"data-retries=\"\d+\|\d+\|no answer\? [A-Z][a-z]{2} \d+ 03:00–03:01 · 8 retried lookups\""
                   (body {"range" "week" "day" (str ld)}))))
    (testing "a pivot counts one target's lookups: no bursts"
      (let [b (body {"day" (str ld) "domain" "name0.example"})]
        (is (str/includes? b "Guest phone"))
        (is (not (str/includes? b "data-retries")))
        (is (not (str/includes? b "pill retries")))))))

(deftest no-answer-zooms-from-the-earliest-burst-to-the-latest
  (let [[phone ld t] (seed-retries!)
        t2 (+ t 1800)]                                       ; a second burst at 03:30
    (lookups/insert! *ds* zone (for [k (range 4) [j w] (map-indexed vector [0 1 3 7])]
                                 {:id (+ 3000 (* 4 k) j) :at (double (+ t2 w)) :client-ip "192.168.68.125"
                                  :device phone :domain (str "later" k ".example") :qtype "A"
                                  :status "FORWARDED" :verdict :allowed}))
    (let [b (:body ((handlers/page (deps)) {:query-params {"day" (str ld)} :csp-nonce "n"}))]
      (is (str/includes? b (str "href=\"/?day=" ld "&amp;from=" (- t 1860) "&amp;to=" (+ t2 1860 60)
                                "&amp;open=" phone "&amp;sel=" t "-" (+ t2 60) "\"><span class=\"kind\">"))
          "the gap between them included, with their own length again on each side")
      (is (str/includes? b "(03:00–03:01, 03:30–03:31): Pi-hole&apos;s answers probably did not reach it. Zoom to 03:00–03:31 and open its domains")))))
