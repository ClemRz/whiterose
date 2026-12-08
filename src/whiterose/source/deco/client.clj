(ns whiterose.source.deco.client
  "Read-only client for the TP-Link Deco local web API (the one behind its
  `/webpages/index.html` console), used to read device nicknames.

  The Deco allows one admin session at a time: logging in here can sign the
  Deco app or web console out, and they can sign us out. So the client logs
  in, reads, and logs out on every `snapshot` call, and holds no session
  between calls."
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [jsonista.core :as json]
            [whiterose.config.secret :as secret]
            [whiterose.device.mac :as mac]
            [whiterose.source.deco.crypto :as crypto])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.util Base64)))

(def ^:private mapper (json/object-mapper {:decode-key-fn true}))

(def ^:private username
  "The Deco local admin user is always `admin`; the password is the owner's."
  "admin")

(defn- luci-url [base-url stok path]
  (str (str/replace base-url #"/+$" "") "/cgi-bin/luci/;stok=" stok "/" path))

(defn- url-encode [s]
  (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(defn- form-body
  "`form` as `k=v&...`, url-encoded."
  [form]
  (str/join "&" (map (fn [[k v]] (str (url-encode (name k)) "=" (url-encode v))) form)))

(defn- post-form
  "POST url-encoded `form` (or nothing) and return {:status :body :set-cookie}.
  The Deco expects `Content-Type: application/json` even on form bodies, as
  its own console sends them."
  [url {:keys [form query-params cookie timeout-ms]}]
  (let [resp (http/post url (cond-> {:headers {"Content-Type" "application/json"}
                                     :timeout timeout-ms
                                     :throw   false}
                              form         (assoc :body (form-body form))
                              query-params (assoc :query-params query-params)
                              cookie       (update :headers assoc "Cookie" (str "sysauth=" cookie))))]
    {:status     (:status resp)
     :body       (:body resp)
     :set-cookie (let [h (get-in resp [:headers "set-cookie"])] (if (sequential? h) (str/join ";" h) h))}))

(defn- fail [msg data]
  (throw (ex-info msg (merge {:type :deco/error} data))))

(defn- parse-json [body what]
  (try (json/read-value body mapper)
       (catch Exception _ (fail (str "The Deco sent no JSON for " what) {:step what}))))

(defn- read-key
  "The public key [n e] at `form` (keys -> :password, auth -> :key) and the auth seq."
  [base-url form timeout-ms]
  (let [{:keys [status body]} (post-form (luci-url base-url "" (str "login?form=" form))
                                         {:query-params {"operation" "read"} :timeout-ms timeout-ms})
        result (:result (parse-json body form))]
    (when-not (= 200 status) (fail (str "The Deco answered " status " for " form) {:step form :status status}))
    result))

(defn- decrypt-envelope
  "The decrypted JSON map of an encrypted answer `body`, or a failure."
  [session body what]
  (let [{:keys [data]} (parse-json body what)]
    (when (str/blank? data) (fail (str "The Deco sent no data for " what) {:step what}))
    (json/read-value (crypto/aes-decrypt session data) mapper)))

(defn login
  "Log in to the Deco at `base-url` with Secret `password`. Returns the session
  {:base-url :stok :sysauth :crypto ...} used by `request`. Throws
  `:deco/error` (never with the password in it)."
  [{:keys [base-url password timeout-ms] :or {timeout-ms 60000}}]
  (let [pwd-key  (:password (read-key base-url "keys" timeout-ms))
        auth     (read-key base-url "auth" timeout-ms)
        session  (crypto/new-aes-session)
        crypto   {:session   session
                  :sign-key  (:key auth)
                  :auth-hash (crypto/md5-hex (str username (secret/reveal password)))
                  :seq       (long (:seq auth))}
        body     (json/write-value-as-string
                  {:params    {:password (crypto/rsa-encrypt (secret/reveal password) pwd-key)}
                   :operation "login"})
        resp     (post-form (luci-url base-url "" "login?form=login")
                            {:form (crypto/encrypt-request (assoc crypto :login? true) body)
                             :timeout-ms timeout-ms})
        answer   (decrypt-envelope session (:body resp) "login")
        stok     (get-in answer [:result :stok])
        sysauth  (some->> (:set-cookie resp) (re-find #"sysauth=([^;]+)") second)]
    (when-not (and (zero? (:error_code answer -1)) stok sysauth)
      (fail "The Deco refused the login" {:step "login" :error-code (:error_code answer)}))
    {:base-url base-url :stok stok :sysauth sysauth :crypto crypto :timeout-ms timeout-ms}))

(defn request
  "POST the JSON-able `payload` to `path` (e.g. \"admin/client?form=client_list\")
  in the logged-in `session`; the decrypted `result`."
  [{:keys [base-url stok sysauth crypto timeout-ms]} path payload]
  (let [resp   (post-form (luci-url base-url stok path)
                          {:form       (crypto/encrypt-request crypto (json/write-value-as-string payload))
                           :cookie     sysauth
                           :timeout-ms timeout-ms})
        answer (decrypt-envelope (:session crypto) (:body resp) path)]
    (when-not (zero? (:error_code answer -1))
      (fail (str "The Deco answered an error for " path) {:step path :error-code (:error_code answer)}))
    (:result answer)))

(defn logout!
  "End `session`. Never throws."
  [session]
  (try (request session "admin/system?form=logout" {:operation "logout"})
       (catch Exception _ nil)))

(defn decode-name
  "Deco nicknames are base64 on most firmware and plain on some."
  [s]
  (if (and (string? s) (re-matches #"[A-Za-z0-9+/]+={0,2}" s) (zero? (mod (count s) 4)))
    (try (let [decoded (String. (.decode (Base64/getDecoder) ^String s) "UTF-8")]
           (if (re-find #"[\x00-\x08\x0E-\x1F�]" decoded) s decoded))
         (catch IllegalArgumentException _ s))
    s))

(defn ->client
  "A Deco client-list entry as {:mac :ip :name :online? :connection :network
  :group}, or nil when its MAC is not valid. `:network` is the interface
  (main, guest or iot); `:group` the parental-control profile id, if any."
  [{:keys [mac ip name online connection_type wire_type interface owner_id]}]
  (when-let [m (mac/normalize mac)]
    {:mac        m
     :ip         (when-not (str/blank? ip) ip)
     :name       (some-> name decode-name str/trim not-empty)
     :online?    (true? online)
     :connection (or wire_type connection_type)
     :network    (not-empty interface)
     :group      (some-> owner_id str str/trim not-empty)}))

(defn ->node
  "A Deco unit from the device list as {:mac :name}: its custom nickname, else
  its location nickname (e.g. \"Office\")."
  [{:keys [mac custom_nickname nickname]}]
  {:mac  mac
   :name (or (some-> custom_nickname decode-name str/trim not-empty)
             (some-> nickname decode-name str/trim not-empty)
             mac)})

(defn ssids
  "{interface ssid} (\"main\", \"guest\", \"iot\") from the wireless settings
  `wlan`, the first band that names each. Only SSIDs are kept: the same
  answer carries the Wi-Fi passwords."
  [wlan]
  (let [bands (keep #(get wlan %) [:band2_4 :band5_1 :band5_2 :band6])
        pick  (fn [ks] (some #(some-> (get-in % ks) decode-name str/trim not-empty) bands))]
    (into {}
          (remove (comp nil? val))
          {"main"  (pick [:host :ssid])
           "guest" (pick [:guest :ssid])
           "iot"   (or (some-> (get-in wlan [:iot :host :ssid]) decode-name str/trim not-empty)
                       (pick [:iot :ssid]))})))

(defn- read-clients [session device-mac]
  (:client_list (request session "admin/client?form=client_list"
                         {:operation "read" :params {:device_mac device-mac}})))

(defn snapshot
  "What the Deco knows now, in one session: its online clients (the local API
  lists no offline ones), each with `:deco` (the unit it is connected to, when
  the Deco says) and `:ssid` (the name of its network, when readable)."
  [config]
  (let [session (login config)]
    (try
      (let [nodes   (mapv ->node (:device_list (request session "admin/device?form=device_list" {:operation "read"})))
            names   (try (ssids (request session "admin/wireless?form=wlan" {:operation "read"}))
                         (catch Exception _ {}))
            unit-of (into {}
                          (for [{:keys [mac name]} nodes
                                c (keep ->client (try (read-clients session mac)
                                                       (catch Exception _ [])))]
                            [(:mac c) name]))]
        (->> (read-clients session "default")
             (keep ->client)
             (filter :online?)
             (mapv (fn [{:keys [mac network] :as c}]
                     (assoc c :deco (unit-of mac) :ssid (get names network))))))
      (finally (logout! session)))))
