(ns whiterose.launcher
  "The jar's entry point. It is the only namespace compiled ahead of time and
  it requires nothing at compile time: everything else is compiled when it
  loads, by the JVM that runs it. Some libraries decide at compile time what
  the JVM supports (http-kit uses virtual threads when compiled on Java 21+),
  so classes compiled on a newer build machine could fail on the Pi's JVM."
  (:gen-class))

(defn -main [& args]
  (apply (requiring-resolve 'whiterose.main/-main) args))
