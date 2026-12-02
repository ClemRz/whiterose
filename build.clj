(ns build
  "`clojure -T:build uber` builds target/whiterose.jar.

  The jar is platform-independent: the SQLite driver inside it carries native
  libraries for linux-aarch64 and linux-armv7 (Raspberry Pi OS 64- and 32-bit),
  so the same file built on a laptop runs on the Pi."
  (:require [clojure.tools.build.api :as b]))

(def class-dir "target/classes")
(def jar-file "target/whiterose.jar")

(defn clean [_]
  (b/delete {:path "target"}))

(defn uber [_]
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
    ;; Only the launcher is compiled ahead of time (see whiterose.launcher):
    ;; the jar then runs on any JVM 17+, whatever JDK built it.
    (b/compile-clj {:basis basis :ns-compile '[whiterose.launcher] :class-dir class-dir})
    (b/uber {:class-dir class-dir :uber-file jar-file :basis basis :main 'whiterose.launcher})
    (println "Built" jar-file)))
