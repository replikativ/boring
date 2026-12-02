(ns profile-cases
  "Every value type the JVM writes, under every profile and the options that
  change the bytes. The JVM records, per profile and value:

  - the bytes `encode` and `encode-indexed` produce, or the error `:type`;
  - its decoded value written again, under the same options and under the
    default ones -- the second catches a map that iterates in wire order where
    the JVM's iterates in hash order;
  - the index frame `build-index` and `seal-index!` give for the bytes at a
    non-zero base offset.

  Jolt must produce the same bytes or refuse with the same type."
  (:require [boring.core :as b]
            [boring.data :as data]
            [clojure.edn :as edn]))

(defrecord Point [x y])

(def registry (b/register-records (b/tag-registry) {'profile-cases/Point map->Point}))

(def profiles
  [["clojure" {}]
   ["clojure-no-stringref" {:stringref false}]
   ["archival" {:profile :archival}]
   ["interop" {:profile :interop}]
   ["canonical" {:profile :canonical}]
   ["canonical-rfc7049" {:profile :canonical-rfc7049}]
   ["shapes" {:shapes true}]
   ["shortest" {:float-policy :shortest}]
   ["no-metadata" {:incl-metadata? false}]
   ["seqs-off" {:seqs false}]])

(def repeated "a string long enough to be referenced")

(defn values []
  [nil true false 0 23 24 255 256 65536 -1 -24 -25 Long/MAX_VALUE Long/MIN_VALUE
   "" "a" "héllo wörld 💩" (apply str (repeat 300 "x"))
   :k :ns/k 'sym 'ns/sym
   1.5 -0.0 0.1 65504.0 1e300 ##NaN ##Inf ##-Inf 5.960464477539063E-8 100000.0
   (float 1.5) (float 0.1) (float 65504.0)
   (byte-array [1 2 3]) (byte-array 0)
   [] [1 [2 [3]]] '() '(1 2) (list [1] {:a 1}) (range 5)
   {} {:a 1 :b "x"} {1 2 "1" 3 :1 4} {[1 2] :vector-key #{1} :set-key}
   (zipmap (map #(keyword (str "k" %)) (range 20)) (range 20))
   #{} #{1 2 3} #{:a "a" 'a}
   (sorted-map 3 :c 1 :a 2 :b) (sorted-set "b" "a")
   (into clojure.lang.PersistentQueue/EMPTY [1 2 3])
   1/3 -7/2 12345678901234567890123N -12345678901234567890123N
   1.50M 0.000M -1234.56M 1E+400M
   (java.util.UUID/fromString "12345678-1234-1234-9234-123456789012")
   (java.util.Date. 1764504000123) (java.util.Date. -1)
   (java.time.Instant/ofEpochSecond 1764504000 123456789) (java.time.Instant/ofEpochSecond 0)
   (java.time.Duration/ofSeconds 5 7) (java.time.Duration/ofSeconds -5)
   (java.time.LocalDate/of 2020 1 2) (java.time.Period/of 1 2 3)
   (java.net.URI. "https://example.com/a?b=c") #"a+b" \a \é
   (boolean-array [true false]) (char-array "ab") (into-array String ["a" nil "b"])
   (object-array [1 :a "b"]) (short-array [1 -2]) (int-array [1 -1]) (long-array [2 -2])
   (float-array [1.5 -0.0]) (double-array [2.5 1e300])
   (let [m (make-array Double/TYPE 2 3)] (aset ^doubles (aget ^objects m 1) 2 1.5) m)
   data/undefined (data/simple-value 40) (data/tagged-value 1000 "x") (data/tagged-value 5000 [1 {:a 2}])
   (tagged-literal 'foo/bar [1 2])
   (->Point 1 2) (data/unknown-record "other.app/Thing" {:a 1})
   (with-meta [1 2] {:tag :meta}) (with-meta {:a 1} {:m [1 2]})
   (vec (repeat 6 repeated))
   [{:a 1 :b 2} {:a 3 :b 4} {:a 5} {:b 6 :c 7} {:a 8 :b 9 :c 10}]
   (vec (for [i (range 40)] {:id i :name (str "n" i) :tags [:x :y]}))
   (vec (range 100))
   {:nested {:deeper {:deepest (vec (range 20))}} :list (map inc (range 10))}])

(defn- hex [^bytes bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))

(defn- unhex ^bytes [s]
  (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 s))))

(defn- outcome
  "Hex of the bytes `f` returns, or `[:error type]`."
  [f]
  (try (hex (f))
       (catch clojure.lang.ExceptionInfo e [:error (:type (ex-data e))])))

(defn- based-frame
  "The sealed frame of `bs`'s index, built as if `bs` began at byte 1000."
  ^bytes [^bytes bs]
  (let [idx (b/build-index bs {:index 4 :index-min 1} 1000)
        out (java.io.ByteArrayOutputStream.)]
    (b/seal-index! (b/writer) out idx (+ 1000 (alength bs)))
    (.toByteArray out)))

(defn- from-bytes
  "What reading and indexing the hex encoding `enc` gives, or nil without one."
  [enc opts]
  (when (string? enc)
    {:again (outcome #(b/encode (b/decode (unhex enc) opts) opts))
     :again-default (outcome #(b/encode (b/decode (unhex enc) opts) {:registry registry}))
     :based-index (outcome #(based-frame (unhex enc)))}))

(defn- writes [v opts]
  {:encode (outcome #(b/encode v opts))
   :indexed (outcome #(b/encode-indexed v opts))})

(defn- cases []
  (for [[pname popts] profiles
        [i v] (map-indexed vector (values))]
    [[pname i] (assoc popts :registry registry) v]))

(defn -main [mode path]
  (case mode
    ;; JVM: what encode, encode-indexed and a decode/re-encode produce.
    "write"
    (spit path
          (pr-str
           (into (sorted-map)
                 (for [[k opts v] (cases)
                       :let [w (writes v opts)]]
                   [k (merge w (from-bytes (:encode w) opts))]))))

    ;; Jolt: the same bytes and verdicts.
    "read"
    (let [gold (edn/read-string (slurp path))
          failures (for [[k opts v] (cases)
                         :let [want (get gold k)
                               ;; Re-reading the JVM's bytes, so both sides
                               ;; start from the same encoding.
                               mine (merge (writes v opts) (from-bytes (:encode want) opts))]
                         what [:encode :indexed :again :again-default :based-index]
                         :when (not= (get want what) (get mine what))]
                     [k what (pr-str v) (get want what) (get mine what)])]
      (doseq [f (take 40 failures)] (prn f))
      (when (seq failures)
        (throw (ex-info (str (count failures) " profile cases differ from the JVM") {})))
      (println "Matched" (count gold) "values across" (count profiles)
               "profiles: encode, encode-indexed, re-encoding the JVM's bytes and indexing them at an offset."))))
