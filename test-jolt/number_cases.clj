(ns number-cases
  "Floats, bignums, decimals, ratios, typed arrays and the `:archival` profile
  across runtimes. The JVM writes each value under `:archival` and under the
  default profile; Jolt must produce the same bytes and decode the JVM's bytes
  to values of the same class and bits. Values Jolt cannot hold as the JVM
  does (a bigint in the long range is a Long there) are checked on decode only."
  (:require [boring.core :as b])
  (:import [java.io FileOutputStream]
           [java.nio.file Files Paths]))

(defrecord Datom [e a v])
(def registry (b/register-records (b/tag-registry) {'number-cases/Datom map->Datom}))

(def two-63 (inc (bigint Long/MAX_VALUE)))
(def repeated "a long repeated string")

(def values
  [;; doubles, at full width under every profile here
   1.5 -0.0 0.0 Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY 1e300 Double/MIN_VALUE -2.5e-10
   ;; NaNs keep their sign and payload: one from arithmetic, one with a payload
   (/ 0.0 0.0) (Double/longBitsToDouble 0x7ff8000000000001) (Float/intBitsToFloat 0x7fc00001)
   ;; floats keep their width
   (float 1.5) (float -0.0) Float/NaN Float/POSITIVE_INFINITY Float/MAX_VALUE Float/MIN_VALUE
   ;; integers beyond the long range
   two-63 (- -1 two-63) 123456789012345678901234567890N -123456789012345678901234567890N
   (*' two-63 two-63 two-63)
   ;; decimals: scale is part of the value
   1.50M -12345.678901234567890M 10M 1E+400M 0.000M 0M -1E-400M 123456789012345678901234567890.123M
   ;; a mantissa is an integer only below 63 bits
   4611686018427387903M 4611686018427387904M 46116860184.27387904M 9223372036854775807M
   -4611686018427387904M -4611686018427387905M -9223372036854775808M
   ;; ratios
   (/ 1 3) (/ -7 2) (/ (*' two-63 4) 3)
   ;; ratio parts take the 8-byte forms while they fit 64 bits
   (/ two-63 3) (/ 1 two-63) (/ (- two-63) 3) (/ -1 (*' two-63 2)) (/ (dec (*' two-63 2)) 7)
   ;; RFC 8746 typed arrays
   (float-array [1.5 -0.0 Float/NaN]) (double-array []) (double-array [1e300 -2.5])
   (int-array [1 -1 Integer/MAX_VALUE Integer/MIN_VALUE]) (long-array [Long/MIN_VALUE 0 Long/MAX_VALUE])
   (int-array []) (long-array []) (float-array [])
   ;; sorting: more than eight keys, so hash-map order differs between runtimes
   {:b 1 :a 2 "z" 3 10 4 -1 5 1.5 6 nil 7 true 8 [1] 9 #{1} 10 "aa" 11}
   #{:b :a "c" 1 -1 1.25 "aa" [2] nil}
   (with-meta {:k [1.5M #{:x :y}] :j (list 2.5 (float 2.5))} {:z 1 :a 2 :m "x"})
   ;; what a Datahike dump holds
   [10000 :row/value 3.25 536870913 true]
   (->Datom 1 :item/price 19.99M)
   (->Datom 2 :item/weight (float 0.25))
   {:db/ident :item/price :db/valueType :db.type/bigdec :db/cardinality :db.cardinality/one}
   [repeated repeated 123456789012345678901234567890N (double-array [1 2 3 4]) repeated]
   #inst "2026-11-30T12:00:00.000-00:00"
   #uuid "12345678-1234-1234-9234-123456789012"])

(def ^:private jvm-only-count 15)

(defn- jvm-only-bytes
  "Bytes only the JVM writes: bigints in the long range, and :canonical's
  shortest floats. Jolt must read them as the JVM does. Called on the JVM only."
  []
  (let [canonical #(b/encode % {:profile :canonical})]
    [(b/encode 5N) (b/encode 0N) (b/encode -1N) (b/encode (biginteger 7)) (b/encode (bigint Long/MIN_VALUE))
     (canonical 1.5) (canonical 0.1) (canonical 65504.0) (canonical 5.960464477539063E-8)
     (canonical Double/NaN) (canonical Double/NEGATIVE_INFINITY) (canonical 100000.0)
     ;; 64-bit unsigned and negative integers beyond the long range
     (byte-array (map unchecked-byte [0x1b 0x80 0 0 0 0 0 0 0]))
     (byte-array (map unchecked-byte [0x3b 0xff 0xff 0xff 0xff 0xff 0xff 0xff 0xff]))
     (byte-array (map unchecked-byte [0xf9 0xfe 0x01]))]))

(defn- same? [a b]
  (cond
    (instance? Float a) (and (instance? Float b) (= (Float/floatToRawIntBits a) (Float/floatToRawIntBits b)))
    (instance? Double a) (and (instance? Double b) (= (Double/doubleToRawLongBits a) (Double/doubleToRawLongBits b)))
    (decimal? a) (and (decimal? b) (= (.scale ^BigDecimal a) (.scale ^BigDecimal b)) (= a b))
    (and (some? a) (.isArray (class a))) (and (some? b) (= (class a) (class b)) (= (alength a) (alength b))
                                              (every? true? (map same? a b)))
    (record? a) (and (= (class a) (class b)) (same? (into {} a) (into {} b)))
    (map? a) (and (map? b) (not (record? b)) (= (count a) (count b)) (= (meta a) (meta b))
                  (every? (fn [[k v]] (and (contains? b k) (same? v (get b k)))) a))
    (sequential? a) (and (sequential? b) (= (seq? a) (seq? b)) (= (count a) (count b)) (= (meta a) (meta b))
                         (every? true? (map same? a b)))
    :else (and (= a b) (= (class a) (class b)))))

(defn- file ^String [dir label i] (str dir "/number-" label "-" i))

(defn- read-bytes ^bytes [path] (Files/readAllBytes (Paths/get path (make-array String 0))))

(defn- hex [bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))

(def profiles [["archival" {:profile :archival :registry registry}] ["clojure" {:registry registry}]])

(defn -main [mode dir]
  (case mode
    "write"
    (do (assert (= jvm-only-count (count (jvm-only-bytes))))
        (doseq [[label opts] profiles
                [i v] (map-indexed vector values)]
          (let [bs (b/encode v opts)]
            (assert (same? v (b/decode bs opts)) (str "JVM round trip " label "/" i))
            (with-open [out (FileOutputStream. (file dir label i))] (.write out bs))))
        (doseq [[i bs] (map-indexed vector (jvm-only-bytes))]
          (with-open [out (FileOutputStream. (file dir "jvm-only" i))] (.write out ^bytes bs))
          (spit (str (file dir "jvm-only" i) ".edn")
                (let [v (b/decode bs)]
                  ;; Floats by class and bits; integers by value, since Jolt
                  ;; holds a bigint in the long range as a Long.
                  (pr-str (if (float? v)
                            {:class (.getName (class v))
                             :bits (if (instance? Float v) (Float/floatToRawIntBits v) (Double/doubleToRawLongBits v))}
                            {:value (str v)}))))))

    "read"
    (do (doseq [[label opts] profiles
                [i v] (map-indexed vector values)]
          (let [jvm (read-bytes (file dir label i))
                ours (b/encode v opts)]
            (assert (= (vec jvm) (vec ours))
                    (str label "/" i " bytes differ: jvm " (hex jvm) " jolt " (hex ours)))
            (assert (same? v (b/decode jvm opts)) (str label "/" i " decodes differently"))))
        (doseq [i (range jvm-only-count)]
          (let [{:keys [class bits value]} (read-string (slurp (str (file dir "jvm-only" i) ".edn")))
                v (b/decode (read-bytes (file dir "jvm-only" i)))]
            (if class
              (do (assert (= class (.getName (clojure.core/class v))) (str "jvm-only/" i " class " (clojure.core/class v)))
                  (assert (= bits (if (instance? Float v) (Float/floatToRawIntBits v) (Double/doubleToRawLongBits v)))
                          (str "jvm-only/" i " bits")))
              (assert (and (integer? v) (= value (str v))) (str "jvm-only/" i " value " v)))))
        ;; Datahike's dump path: an :archival writer with a registry, read back
        ;; as a stream with the same options.
        (let [opts {:profile :archival :registry registry}
              out (java.io.ByteArrayOutputStream.)
              w (b/writer 8192 opts)]
          (doseq [v values] (b/write-to! w v out))
          (let [bs (.toByteArray out)]
            (assert (= (vec bs) (vec (mapcat #(read-bytes (file dir "archival" %)) (range (count values)))))
                    "an :archival write-to! sequence is the JVM's encodings back to back")
            (doseq [chunk [nil 3]]
              (let [back (vec (b/decode-seq-from (java.io.ByteArrayInputStream. bs)
                                                 (cond-> opts chunk (assoc :chunk-size chunk))))]
                (assert (= (count values) (count back)))
                (assert (every? true? (map same? values back)) "decode-seq-from under :archival")))))
        (assert (= [1] (b/decode (b/encode (with-meta [1] {:m 1}) {:profile :archival :incl-metadata? false})))
                ":archival accepts :incl-metadata? false")
        (assert (= (vec (b/encode {:b 1.5 :a 2} {:profile :archival}))
                   (vec (b/encode {:b 1.5 :a 2} {:profile :archival :float-policy :preserve-width
                                                 :canonical true :shapes false :canonical-order :rfc8949})))
                ":archival accepts its own values restated")
        (doseq [conflict [{:float-policy :shortest} {:canonical false} {:shapes true}]]
          (assert (= :boring/incompatible-options
                     (try (b/encode 1 (merge {:profile :archival} conflict)) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                  (str ":archival refuses " conflict)))
        (let [error-type (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
          (assert (= :boring/unregisterable-class
                     (error-type #(b/register-tag (b/tag-registry) 999 Double str nil)))
                  "a writer for a class written before the registry is refused, as on the JVM")
          (assert (= :boring/unknown-profile (error-type #(b/encode 1 {:profile nil}))))
          (assert (= :boring/unknown-profile (error-type #(b/decode (b/encode 1) {:profile :nope})))))
        (let [locked (try (b/encode 1 {:profile :archival :stringref true}) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
          (assert (= :boring/incompatible-options locked) "archival refuses :stringref true"))
        (println "Matched" (* (count profiles) (count values)) "number and profile encodings and"
                 jvm-only-count "JVM-only encodings."))))
