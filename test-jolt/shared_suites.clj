(ns shared-suites
  "The cljc suites the JVM and ClojureScript run, on Jolt: the same list as
  bench/cljs/cljsbench/runner.cljs, less its two ClojureScript-only suites."
  (:require [clojure.test :as t]))

(def suites
  '[boring.assigned-tag-test boring.canonical-parity-test boring.colon-symbol-test
    boring.conformance-test
    boring.float64-test boring.generative-test boring.golden-test boring.handler-failure-test
    boring.option-matrix-test boring.reads-back-test boring.verify-test boring.reserved-tag-test boring.skip-parity-test
    boring.streaming-test boring.union-shape-test])

(defn -main []
  (apply require suites)
  (let [{:keys [test pass fail error]} (apply t/run-tests suites)]
    (println "Ran" test "tests," pass "assertions passed," fail "failed," error "errors.")
    (when (pos? (+ fail error))
      (throw (ex-info "shared suites failed on Jolt" {:fail fail :error error})))))
