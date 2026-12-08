(ns whiterose.source.deco.crypto
  "The encryption of the TP-Link Deco local web API.

  The Deco web console (`/webpages/index.html`) talks to
  `/cgi-bin/luci/;stok=<token>/...` with every body encrypted:

  - The client picks an AES-128-CBC key and IV, each 16 hex characters used
    as ASCII bytes, and encrypts request bodies with PKCS#7 padding, base64.
  - The password is RSA (PKCS#1 v1.5) encrypted with the `password` key from
    `login?form=keys`, as hex.
  - Each request carries a `sign`: `[k=<key>&i=<iv>&]h=<md5(user+password)>&s=<seq+len(data)>`
    RSA encrypted with the `key` from `login?form=auth`, 53 characters at a
    time (512-bit keys), hex concatenated. `k` and `i` are sent only at login.

  Answers come back as `{\"data\": base64}` encrypted with the same AES key.
  Everything here is pure except `new-aes-session`, which draws random bytes."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str])
  (:import (java.math BigInteger)
           (java.nio.charset StandardCharsets)
           (java.security KeyFactory MessageDigest SecureRandom)
           (java.security.spec RSAPublicKeySpec)
           (java.util Base64 HexFormat)
           (javax.crypto Cipher)
           (javax.crypto.spec IvParameterSpec SecretKeySpec)))

(def ^:private hex (HexFormat/of))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn new-aes-session
  "A fresh {:key :iv}: 16 lower-case hex characters each (8 random bytes)."
  []
  (let [rng (SecureRandom.)
        draw #(let [bs (byte-array 8)] (.nextBytes rng bs) (.formatHex hex bs))]
    {:key (draw) :iv (draw)}))

(defn- aes-cipher ^Cipher [mode {:keys [key iv]}]
  (doto (Cipher/getInstance "AES/CBC/PKCS5Padding")
    (.init (int mode)
           (SecretKeySpec. (utf8 key) "AES")
           (IvParameterSpec. (utf8 iv)))))

(defn aes-encrypt
  "`plaintext` encrypted with AES `session`, as base64."
  [session ^String plaintext]
  (.encodeToString (Base64/getEncoder)
                   (.doFinal (aes-cipher Cipher/ENCRYPT_MODE session) (utf8 plaintext))))

(defn aes-decrypt
  "The plaintext of base64 `ciphertext` under AES `session`."
  [session ^String ciphertext]
  (String. (.doFinal (aes-cipher Cipher/DECRYPT_MODE session)
                     (.decode (Base64/getDecoder) ciphertext))
           StandardCharsets/UTF_8))

(defn rsa-encrypt
  "`plaintext` RSA/PKCS#1 v1.5 encrypted with the public key given as hex
  modulus `n` and hex exponent `e`, as lower-case hex."
  [^String plaintext [^String n ^String e]]
  (let [spec (RSAPublicKeySpec. (BigInteger. n 16) (BigInteger. e 16))
        key  (.generatePublic (KeyFactory/getInstance "RSA") spec)
        c    (doto (Cipher/getInstance "RSA/ECB/PKCS1Padding")
               (.init Cipher/ENCRYPT_MODE key))]
    (.formatHex hex (.doFinal c (utf8 plaintext)))))

(defn md5-hex
  [^String s]
  (.formatHex hex (.digest (MessageDigest/getInstance "MD5") (utf8 s))))

(def sign-chunk
  "Characters of the sign string per RSA block (a 512-bit key, PKCS#1 v1.5)."
  53)

(defn sign-string
  "The plain sign string. `session` is included only at login."
  [{:keys [session login? auth-hash seq data-length]}]
  (str (when login? (str "k=" (:key session) "&i=" (:iv session) "&"))
       "h=" auth-hash "&s=" (+ seq data-length)))

(defn sign
  "The `sign` field: the sign string RSA encrypted in `sign-chunk` pieces
  with `sign-key` ([n e] hex), concatenated."
  [sign-key opts]
  (->> (sign-string opts)
       (partition-all sign-chunk)
       (map #(rsa-encrypt (apply str %) sign-key))
       (str/join)))

(defn encrypt-request
  "The form fields {:sign :data} for the JSON body `plaintext`."
  [{:keys [session sign-key auth-hash seq login?]} ^String plaintext]
  (let [data (aes-encrypt session plaintext)]
    {:sign (sign sign-key {:session     session
                           :login?      login?
                           :auth-hash   auth-hash
                           :seq         seq
                           :data-length (count data)})
     :data data}))

(s/def ::hex-16 (s/and string? #(re-matches #"[0-9a-f]{16}" %)))
(s/def ::key ::hex-16)
(s/def ::iv ::hex-16)
(s/def ::session (s/keys :req-un [::key ::iv]))

(s/fdef new-aes-session
  :args (s/cat)
  :ret  ::session)

(s/fdef sign-string
  :args (s/cat :opts (s/keys :req-un [::auth-hash ::seq ::data-length]))
  :ret  string?)

(s/def ::auth-hash string?)
(s/def ::seq int?)
(s/def ::data-length nat-int?)
