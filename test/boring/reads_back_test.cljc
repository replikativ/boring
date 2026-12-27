(ns boring.reads-back-test
  "What `encode` accepts, `decode` with the same options returns as an equal
  value. What it cannot return, `encode` refuses."
  (:require [boring.core :as boring]
            [boring.data :as data]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defrecord Node [next])

(def ^:private registry (boring/register-record (boring/tag-registry) "boring.reads-back-test/Node" map->Node))

(def ^:private option-sets
  [{} {:stringref false} {:profile :archival} {:incl-metadata? false} {:shapes true}])

(defn- refusal [f]
  (try (f) nil
       (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e (:type (ex-data e)))))

;; ---------------------------------------------------------------- identifiers

(def ^:private identifiers
  "Of the first ones the printed text reads back as something else."
  (concat
   (for [make [keyword symbol]
         [ns name] [["http://schema.org" "name"] ["a/b" "c"] [nil "a/b"] [nil "/x"] ["" ""]
                    [nil "a"] ["a" "b/c"] ["a" "/"] [nil "/"] ["" "a"]]]
     (make ns name))
   [(keyword "a b" "c d") (keyword ":x") 'a:b]))

(deftest identifiers-keep-their-two-parts
  (doseq [k identifiers
          opts option-sets
          v [k [k k "a/b" k] {k 1} #{k}]]
    (is (= v (boring/decode (boring/encode v opts) opts)) (pr-str v opts)))
  (doseq [k identifiers
          :let [back (boring/decode (boring/encode k))]]
    (is (= [(namespace k) (name k)] [(namespace back) (name back)])))
  (testing "among more than the writer remembers, and strings that print the same"
    (let [ks (concat identifiers (for [i (range 1500)] (keyword (str "n" (mod i 7)) (str "k" i))))
          v (vec (concat ks (map str ks) ks (reverse ks)))]
      (dotimes [_ 2]
        (is (= (map (juxt type namespace name) (remove string? v))
               (map (juxt type namespace name) (remove string? (boring/decode (boring/encode v)))))))))
  ;; ClojureScript calls two that print the same equal.
  #?(:cljs nil
     :default (let [v {(keyword "a/b" "c") 1 (keyword "a" "b/c") 2}]
                (is (= v (boring/decode (boring/encode v))))))
  (testing "one that reads back from its text is still that text"
    (is (= (vec (boring/encode :a/b {:stringref false}))
           (vec (boring/encode (data/tagged-value 39 ":a/b") {:stringref false}))))))

;; ---------------------------------------------------------------------- depth

(def ^:private wrappers
  [vector list #(hash-map :a %) hash-set #(sorted-map :a %) #(array-map [%] 1) #(sorted-map 1 [%])
   #(conj #?(:clj clojure.lang.PersistentQueue/EMPTY :cljs cljs.core/PersistentQueue.EMPTY) %)
   #(with-meta [%] {:m 1}) #(with-meta [1] {:m %}) ->Node #(assoc (->Node nil) :more %)
   #(vector {:a %} {:a 1 :b %} {:a 2 :b 3}) #(data/tagged-value 60000 %) #(tagged-literal 'x/y %)
   #?@(:jolt [] :clj [#(object-array [%]) #(java.util.ArrayList. [%])])])

(def ^:private leaves
  [1 "abc" :a/b (keyword "a/b" "c") nil 1.5 #{} #{1} {} {:a 1} []
   #uuid "00000000-0000-0000-0000-000000000001" #inst "2020-01-01" #"abc" (ex-info "abc" {:a "abc"})
   #?@(:cljs [(data/decimal 1 2) (js/Int32Array. #js [1])]
       :default [1/3 1.5M 123456789012345678901234567890N \a (long-array [1])
                 (java.net.URI. "http://a.org") (java.time.Duration/ofSeconds 1 5)
                 (java.time.LocalDate/of 2020 1 1) (java.time.Period/ofDays 1) (java.time.Instant/ofEpochSecond 1 5)
                 (char-array "abc") (into-array String ["abc" "abc"]) (boolean-array [true])])
   #?@(:jolt [] :clj [(into-array [(double-array [1 2])]) (java.sql.Date. 0)])])

(defn- shallowest
  "The smallest `:max-depth` with which `f` succeeds."
  [f]
  (first (filter #(try (f %) true
                       (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
                         (when-not (= :boring/max-depth-exceeded (:type (ex-data e))) (throw e))))
                 (range 1 40))))

(deftest what-is-written-is-not-too-deep-to-read
  (doseq [opts option-sets, wrap wrappers, leaf leaves
          ;; twice, because a repeated string is written as a reference to it
          :let [v (wrap [(wrap leaf) leaf])
                opts (assoc opts :registry registry)
                bs (boring/encode v opts)]]
    (is (<= (shallowest #(boring/decode bs (assoc opts :max-depth %)))
            (shallowest #(boring/encode v (assoc opts :max-depth %))))
        (pr-str v opts))))

(deftest lists-nest-as-deep-as-they-read
  (let [nested (fn [n] (reduce (fn [v _] (list v)) 1 (range n)))]
    (is (= (nested 300) (boring/decode (boring/encode (nested 300)))))
    (is (= :boring/max-depth-exceeded (refusal #(boring/encode (nested 400)))))))

;; ----------------------------------------------------- one element on the wire

(deftest elements-that-would-become-one-are-refused
  (doseq [[v type]
          #?(:cljs [[(hash-set (js/Uint8Array. #js [1]) (js/Uint8Array. #js [1])) :boring/duplicate-set-element]]
             :default
             [[(hash-set (byte-array [1]) (byte-array [1])) :boring/duplicate-set-element]
              [(hash-set (long-array [1]) (long-array [1]) :a) :boring/duplicate-set-element]
              [(hash-map (byte-array [1]) 1 (byte-array [1]) 2) :boring/duplicate-map-key]
              [(hash-map (long-array [1]) 1 (long-array [1]) 2) :boring/duplicate-map-key]
              [(hash-set [1] (java.util.ArrayList. [1])) :boring/duplicate-set-element]
              #?@(:jolt []
                  :clj [[(doto (java.util.HashMap.) (.put 1 :a) (.put (int 1) :b)) :boring/duplicate-map-key]])])]
    (is (= type (refusal #(boring/encode v)))))
  (is (= 2 (count (boring/decode (boring/encode #?(:cljs (hash-set (js/Uint8Array. #js [1]) (js/Uint8Array. #js [2]))
                                                   :default (hash-set (byte-array [1]) (byte-array [2])))))))))

#?(:jolt nil
   :clj
   (deftest what-a-java-type-adds-is-refused-not-dropped
     (doseq [v [(java.util.regex.Pattern/compile "a" java.util.regex.Pattern/CASE_INSENSITIVE)
                (java.util.regex.Pattern/compile "a(b" java.util.regex.Pattern/LITERAL)
                (doto (java.util.TreeMap. String/CASE_INSENSITIVE_ORDER) (.put "a" 1))
                (doto (java.util.TreeSet. String/CASE_INSENSITIVE_ORDER) (.add "a"))]
             opts option-sets]
       (is (= :boring/unsupported-type (refusal #(boring/encode v opts)))))
     (is (= "(?i)a" (str (boring/decode (boring/encode #"(?i)a")))))
     (is (= {"a" 1} (boring/decode (boring/encode (java.util.TreeMap. {"a" 1})))))
     (testing "rows of a shaped array that spell one key in two ways"
       (let [v (conj (vec (repeat 20 {1 "a" 2 "b"})) {1N "c" 2 "d"})]
         (is (= v (boring/decode (boring/encode v {:shapes true}))))))
     (let [v (java.math.BigDecimal. (biginteger 5) Integer/MIN_VALUE)]
       (is (= v (boring/decode (boring/encode v)))))))

;; ----------------------------------------------------------------------- size

(deftest every-length-around-a-change-of-form
  ;; The head changes at 24, 256 and 65536; so does the length from which a
  ;; string takes a place in the reference table, by the number already in it.
  (doseq [n [0 1 22 23 24 25 254 255 256 257 65534 65535 65536 65537 70000]
          opts [{} {:stringref false}]]
    (let [words (mapv #(str "é" (str/join (repeat (mod % 6) "x")) %) (range n))
          v [(str/join (repeat n "a")) (str/join (repeat n "é")) (vec (range n)) (set (range n))
             (zipmap (range n) (range n)) words (vec (rseq words)) (keyword (str "k" (str/join (repeat n "a"))))]]
      (is (= v (boring/decode (boring/encode v opts) opts)) (str n opts)))))

;; -------------------------------------------------------------- a Node Buffer

#?(:cljs
   (deftest a-buffer-reads-like-the-bytes-it-holds
     (when (exists? js/Buffer)
       (let [arrays [(js/Float32Array. #js [1.0 -2.5]) (js/Float64Array. #js [1.0 0.1])
                     (js/Int16Array. #js [1 -2]) (js/Int32Array. #js [1 -2])
                     (js/BigInt64Array. #js [(js/BigInt 1) (js/BigInt -2)])
                     (js/Uint8Array. #js [1 254])]
             buffer #(js/Buffer.from %)
             items  #(mapv str (array-seq %))]
         (doseq [a arrays
                 [how decode] {"decode"      boring/decode
                               "a reader"    #(boring/decode-with (boring/reader (js/Uint8Array. 0)) %)
                               "decode-seq"  #(first (boring/decode-seq %))}]
           (let [[_ back] (decode (buffer (boring/encode ["before" a])))]
             (is (identical? (.-constructor a) (.-constructor back)) how)
             (is (= (items a) (items back)) how)))
         (testing "what was read does not change with the buffer"
           (let [b    (buffer (boring/encode (js/Uint8Array. #js [1 2 3])))
                 back (boring/decode b)]
             (.fill b 0)
             (is (= ["1" "2" "3"] (items back)))))))))
