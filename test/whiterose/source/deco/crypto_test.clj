(ns whiterose.source.deco.crypto-test
  "The Deco encryption, checked against a locally generated RSA key standing
  in for the Deco's (we decrypt what the client encrypts)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [whiterose.source.deco.crypto :as crypto])
  (:import (java.security KeyPairGenerator)
           (java.security.interfaces RSAPublicKey)
           (java.util HexFormat)
           (javax.crypto Cipher)))

(defn- key-pair []
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 512))))

(defn- public-hex [kp]
  (let [^RSAPublicKey pub (.getPublic kp)]
    [(.toString (.getModulus pub) 16) (.toString (.getPublicExponent pub) 16)]))

(defn- rsa-decrypt [kp hex-block]
  (String. (.doFinal (doto (Cipher/getInstance "RSA/ECB/PKCS1Padding")
                       (.init Cipher/DECRYPT_MODE (.getPrivate kp)))
                     (.parseHex (HexFormat/of) hex-block))
           "UTF-8"))

(deftest aes-roundtrip
  (let [s (crypto/new-aes-session)]
    (is (re-matches #"[0-9a-f]{16}" (:key s)))
    (is (re-matches #"[0-9a-f]{16}" (:iv s)))
    (is (= "{\"operation\":\"read\"}"
           (crypto/aes-decrypt s (crypto/aes-encrypt s "{\"operation\":\"read\"}"))))))

(deftest aes-matches-the-deco-wire-format
  ;; Fixed key/iv, so the ciphertext is stable: AES-128-CBC, PKCS#7, base64.
  ;; Reference value computed independently with pycryptodome.
  (is (= "e+3OsGVfOJQQaXifNkYgkQ=="
         (crypto/aes-encrypt {:key "0123456789abcdef" :iv "fedcba9876543210"} "hello"))))

(deftest rsa-encrypts-for-the-given-public-key
  (let [kp (key-pair)]
    (is (= "s3cret" (rsa-decrypt kp (crypto/rsa-encrypt "s3cret" (public-hex kp)))))))

(deftest sign-string-includes-the-aes-key-only-at-login
  (let [opts {:session {:key "k1" :iv "i1"} :auth-hash "abc" :seq 100 :data-length 24}]
    (is (= "k=k1&i=i1&h=abc&s=124" (crypto/sign-string (assoc opts :login? true))))
    (is (= "h=abc&s=124" (crypto/sign-string (assoc opts :login? false))))))

(deftest sign-is-the-sign-string-in-53-character-rsa-blocks
  (let [kp     (key-pair)
        opts   {:session (crypto/new-aes-session) :login? true
                :auth-hash (crypto/md5-hex "adminpassword") :seq 42 :data-length 88}
        sig    (crypto/sign (public-hex kp) opts)
        block  128                                    ; 512-bit key = 64 bytes = 128 hex
        blocks (map #(apply str %) (partition-all block sig))]
    (testing "a string over 53 characters needs two blocks"
      (is (< 53 (count (crypto/sign-string opts))))
      (is (= 2 (count blocks))))
    (is (= (crypto/sign-string opts) (str/join (map #(rsa-decrypt kp %) blocks))))))

(deftest encrypt-request-signs-the-ciphertext-length
  (let [kp      (key-pair)
        session (crypto/new-aes-session)
        {:keys [sign data]} (crypto/encrypt-request {:session session :sign-key (public-hex kp)
                                                     :auth-hash "h" :seq 7 :login? false}
                                                    "{\"a\":1}")]
    (is (= "{\"a\":1}" (crypto/aes-decrypt session data)))
    (is (= (str "h=h&s=" (+ 7 (count data))) (rsa-decrypt kp sign)))))
