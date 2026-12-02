(ns whiterose.web.csp
  "Content Security Policy: scripts run only with the per-request nonce
  (plus `'strict-dynamic'` for the modules they import), everything else is
  same-origin. `'unsafe-eval'` is the one concession: the Datastar runtime
  evaluates its `data-*` expressions with the `Function` constructor."
  (:import (java.security SecureRandom)
           (java.util Base64)))

(def ^:private ^SecureRandom rng (SecureRandom.))

(defn nonce
  "A fresh base64 nonce of 16 random bytes."
  []
  (let [bs (byte-array 16)]
    (.nextBytes rng bs)
    (.encodeToString (Base64/getEncoder) bs)))

(defn header
  [nonce]
  (str "default-src 'self'; "
       "script-src 'nonce-" nonce "' 'strict-dynamic' 'unsafe-eval'; "
       "style-src 'self'; img-src 'self' data:; connect-src 'self'; "
       "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"))

(def interceptor
  "Adds a nonce to the request (`:csp-nonce`) and the policy to the response."
  {:name  ::csp
   :enter (fn [ctx] (assoc-in ctx [:request :csp-nonce] (nonce)))
   :leave (fn [ctx]
            (let [n (get-in ctx [:request :csp-nonce])]
              (update-in ctx [:response :headers] merge
                         {"Content-Security-Policy" (header n)
                          "X-Content-Type-Options"  "nosniff"
                          "Referrer-Policy"         "no-referrer"})))})
