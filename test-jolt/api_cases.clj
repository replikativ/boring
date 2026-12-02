(ns api-cases
  "The API's argument handling: the same calls on both runtimes, and the same
  result or error `:type` on Jolt as on the JVM. Where the JVM lets a raw host
  exception escape, which doc/SECURITY.md says must not happen, Jolt must
  raise a typed error instead."
  (:require [boring.core :as b]
            [clojure.edn :as edn])
  (:import [java.io ByteArrayOutputStream]))

(defn- outcome [f]
  (try (let [v (f)]
         [:ok (cond (bytes? v) (vec v)
                    (instance? Number v) v
                    :else (some? v))])
       (catch clojure.lang.ExceptionInfo e [:error (:type (ex-data e))])
       (catch Throwable e [:untyped (.getName (class e))])))

(def ^:private one (b/encode [1 2]))

(defn- cases []
  [["decode nil" #(b/decode nil)]
   ["decode a string" #(b/decode "abc")]
   ["decode a vector" #(b/decode [1 2])]
   ["decode-at nil" #(b/decode-at nil 0)]
   ["decode-at a string" #(b/decode-at "abc" 0)]
   ["decode-at -1" #(b/decode-at one -1)]
   ["decode-at the end" #(b/decode-at one (alength ^bytes one))]
   ["decode-at past the end" #(b/decode-at one 99)]
   ["decode-at 1" #(b/decode-at one 1)]
   ["reader nil" #(b/reader nil)]
   ["reader a string" #(b/reader "abc")]
   ["decode-with a string" #(b/decode-with (b/reader one) "abc")]
   ["decode-with" #(b/decode-with (b/reader one) one)]
   ["decode-seq a string" #(b/decode-seq "abc")]
   ["build-index a string" #(b/build-index "abc")]
   ["seal-index! nil index, bad options" #(b/seal-index! (b/writer) (ByteArrayOutputStream.) nil 10 {:index "x"})]
   ["seal-index! nil index" #(b/seal-index! (b/writer) (ByteArrayOutputStream.) nil 10)]
   ["trim! after encode-buffered!" #(let [w (b/writer)] (b/encode-buffered! w [1]) (b/trim! w))]
   ["trim! after encode-into!" #(let [w (b/writer)] (b/encode-buffered! w [1]) (b/encode-into! w [1]) (b/trim! w))]
   ["register-tag 25 without functions" #(b/register-tag (b/tag-registry) 25 nil nil nil)]
   ["register-tag -1 without functions" #(b/register-tag (b/tag-registry) -1 nil nil nil)]
   ["register-tag 25 with a reader" #(b/register-tag (b/tag-registry) 25 nil nil identity)]
   ["register-tag -1 with a reader" #(b/register-tag (b/tag-registry) -1 nil nil identity)]
   ["register-tag 1.5" #(b/register-tag (b/tag-registry) 1.5 nil nil identity)]
   ["register-tag String writer" #(b/register-tag (b/tag-registry) 4000 String str nil)]
   ["writer with options as the size" #(b/writer {:stringref false})]
   ["encode-buffered! count" #(b/encode-buffered! (b/writer) [1 2 3])]
   ["write-indexed! index 0" #(let [o (ByteArrayOutputStream.)]
                                (b/write-indexed! (b/writer) [1 2] o {:index 0})
                                (.toByteArray o))]
   ["write-seq! stringref true" #(b/write-seq! (b/writer) [1] (ByteArrayOutputStream.) {:stringref true})]
   ["encode-indexed index 0" #(b/encode-indexed [1] {:index 0})]
   ["build-index index 0" #(b/build-index one {:index 0})]
   ["encode an atom" #(b/encode (atom 1))]
   ["encode a misspelt option" #(b/encode 1 {:stringrefs false})]
   ["decode a misspelt option" #(b/decode one {:max-dept 3})]
   ["decode an unknown profile" #(b/encode 1 {:profile :nope})]])

(defn -main [mode path]
  (let [results (vec (for [[label f] (cases)] [label (outcome f)]))]
    (case mode
      "write" (spit path (pr-str results))
      "read" (let [bad (remove (fn [[[_ a] [_ b]]]
                                 (or (= a b)
                                     (and (= :untyped (first a)) (= :error (first b)) (keyword? (second b)))))
                               (map vector (edn/read-string (slurp path)) results))]
               (doseq [[[l a] [_ b]] bad] (println l "JVM" (pr-str a) "Jolt" (pr-str b)))
               (when (seq bad)
                 (throw (ex-info (str (count bad) " API calls differ from the JVM") {})))
               (println "Matched the JVM on" (count results) "API argument cases.")))))
