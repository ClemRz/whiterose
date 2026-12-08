(ns whiterose.web.auth
  "Optional password sign-in for the whole UI.

  The UI shows every device's DNS history, so on a shared network set
  WHITEROSE_UI_PASSWORD. Without it the UI is open to whoever can reach the
  port. With it, `/login` asks for the password alone and sets a session
  cookie; the footer's Sign out clears it.

  The cookie is `<expiry>.<nonce>.<signature>`, signed with HMAC-SHA256 keyed
  by the password: it survives restarts, and changing the password signs
  every browser out. `/healthz`, the sign-in page and what it loads stay open."
  (:require [clojure.string :as str]
            [starfederation.datastar.clojure.api :as d*]
            [whiterose.secret :as secret]
            [whiterose.web.handlers :as handlers]
            [whiterose.web.pages :as pages])
  (:import (java.net URLDecoder URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest SecureRandom)
           (java.util Base64)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def cookie-name "whiterose_session")

(def session-seconds
  "How long a sign-in lasts."
  (* 30 24 3600))

(defn- now-seconds [] (quot (System/currentTimeMillis) 1000))

(def ^:private ^SecureRandom rng (SecureRandom.))

(defn- b64url [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- signature
  "The signature of `payload` under `password` (a Secret)."
  [password payload]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. (utf8 (str "whiterose-session\u0000" (secret/reveal password))) "HmacSHA256"))
    (b64url (.doFinal mac (utf8 payload)))))

(defn token
  "A session token valid until `now` + `session-seconds`."
  [password now]
  (let [nonce   (let [bs (byte-array 16)] (.nextBytes rng bs) (b64url bs))
        payload (str (+ now session-seconds) "." nonce)]
    (str payload "." (signature password payload))))

(defn valid-token?
  "True when `token` was signed with `password` and has not expired at `now`.
  Constant-time signature compare."
  [password token now]
  (boolean
   (when-let [[_ payload expiry sig] (some->> token (re-matches #"((\d{1,12})\.[A-Za-z0-9_-]{1,64})\.([A-Za-z0-9_-]{1,64})"))]
     (and (< now (parse-long expiry))
          (MessageDigest/isEqual (utf8 sig) (utf8 (signature password payload)))))))

(defn- cookie-value
  "The session cookie's value in a `Cookie` request header, or nil."
  [header]
  (some (fn [part]
          (let [[k v] (str/split (str/trim part) #"=" 2)]
            (when (= k cookie-name) v)))
        (some-> header (str/split #";"))))

(defn signed-in?
  "True when `request` carries a valid session cookie for `password`."
  [password request]
  (valid-token? password (cookie-value (get-in request [:headers "cookie"])) (now-seconds)))

(defn- set-cookie
  [request value max-age]
  (str cookie-name "=" value "; Path=/; Max-Age=" max-age "; HttpOnly; SameSite=Lax"
       (when (= :https (:scheme request)) "; Secure")))

(defn safe-next
  "`next` when it is a path on this site, else \"/\". Keeps the sign-in from
  redirecting anywhere else (`//host`, `/\\host`, `https://...`)."
  [next]
  (if (and (string? next)
           (str/starts-with? next "/")
           (not (re-find #"^/[/\\]" next))
           (not (re-find #"[\r\n]" next)))
    next
    "/"))

(defn- form-params
  "The fields of an `application/x-www-form-urlencoded` body (at most 4 KiB)."
  [request]
  (let [body (some-> ^java.io.InputStream (:body request)
                     (.readNBytes 4096)
                     (String. StandardCharsets/UTF_8))]
    (into {}
          (keep (fn [pair]
                  (let [[k v] (str/split pair #"=" 2)]
                    (try
                      [(URLDecoder/decode ^String k StandardCharsets/UTF_8)
                       (URLDecoder/decode ^String (or v "") StandardCharsets/UTF_8)]
                      (catch IllegalArgumentException _ nil)))))
          (some-> body (str/split #"&")))))

(defn- html [status body & [headers]]
  {:status  status
   :headers (merge {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"} headers)
   :body    body})

(defn- redirect [location & [headers]]
  {:status 303 :headers (merge {"Location" location "Cache-Control" "no-store"} headers) :body ""})

(defn login-page
  "GET /login : the password form (straight to `next` when already signed in)."
  [password]
  (fn [request]
    (let [next (safe-next (get-in request [:query-params :next]))]
      (if (signed-in? password request)
        (redirect next)
        (html 200 (pages/login-page {:nonce (:csp-nonce request) :next next}))))))

(defn login
  "POST /login : sign in with the password field, then go to `next`."
  [password]
  (fn [request]
    (let [{given "password" next "next"} (form-params request)
          next (safe-next next)]
      (if (and given (MessageDigest/isEqual (utf8 given) (utf8 (secret/reveal password))))
        (redirect next {"Set-Cookie" (set-cookie request (token password (now-seconds)) session-seconds)})
        (html 401 (pages/login-page {:nonce (:csp-nonce request) :next next :error? true}))))))

(defn logout
  "POST /logout : clear the session cookie and show the sign-in page."
  [request]
  (redirect "/login" {"Set-Cookie" (set-cookie request "" 0)}))

(defn- open-path?
  "Paths served without a session: health, the sign-in page and its assets."
  [uri]
  (or (contains? #{"/healthz" "/login" "/logout" "/app.css" "/favicon.svg" "/js/theme.js"} uri)
      (str/starts-with? uri "/fonts/")))

(defn- signed-out-response
  "What a request without a session gets: the page redirects to the sign-in,
  a Datastar fetch (the live view's refresh) swaps `#view` for a link to it,
  anything else is a 401."
  [{:keys [uri query-string request-method headers]}]
  (let [here (str uri (when query-string (str "?" query-string)))]
    (cond
      (contains? headers "datastar-request")
      ;; `/view` takes the page's own query string, so the page is `/?` + it.
      (let [page (str "/" (when query-string (str "?" query-string)))
            back (str "/login?next=" (URLEncoder/encode ^String page StandardCharsets/UTF_8))]
        (handlers/sse-response
         #(d*/patch-elements! % (pages/fragment (pages/signed-out-view back)))))

      (and (= :get request-method) (= "/" uri))
      (redirect (str "/login?next=" (URLEncoder/encode ^String here StandardCharsets/UTF_8)))

      :else
      {:status  401
       :headers {"Content-Type" "application/json" "Cache-Control" "no-store"}
       :body    "{\"error\":\"Sign in at /login.\"}"})))

(defn interceptor
  "Requires a session on every path but the open ones; nil when no password
  is configured."
  [password]
  (when password
    {:name  ::auth
     :enter (fn [{:keys [request] :as ctx}]
              (if (or (open-path? (:uri request)) (signed-in? password request))
                ctx
                (assoc ctx :response (signed-out-response request))))}))
