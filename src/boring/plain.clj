(ns boring.plain
  "Portable reader and writer for definite-length CBOR and Boring's keyword
  and millisecond timestamp tags. Supports optional text references and container indexes."
  (:require [boring.data :as data]
            [boring.index-packing :as packing]
            [boring.frame :as frame])
  (:import [java.io ByteArrayOutputStream]
           [java.math BigDecimal]
           [java.nio ByteBuffer ByteOrder]
           [java.time Instant]
           [java.util Date UUID]))

(defn- head! [out major n]
  (let [width (cond (< n 24) 0 (<= n 255) 1 (<= n 65535) 2
                    (<= n 4294967295) 4 :else 8)]
    (.write ^ByteArrayOutputStream out
            (+ (* 32 major) (case width 0 n 1 24 2 25 4 26 8 27)))
    (loop [shift (* 8 (dec width))]
      (when (>= shift 0)
        (.write ^ByteArrayOutputStream out (bit-and 255 (unsigned-bit-shift-right n shift)))
        (recur (- shift 8))))))

(def ^:dynamic ^:private *symbols* nil)
(def ^:dynamic ^:private *nodes* nil)
(def ^:dynamic ^:private *items* nil)

(defn- text! [out v]
  (let [bs (.getBytes ^String v "UTF-8")
        size (alength bs)
        off (.size ^ByteArrayOutputStream out)]
    (if-let [[index _] (when *symbols* (get (:table @*symbols*) v))]
      (do (vswap! *symbols* update :used conj index)
          (head! out 6 25)
          (when *items* (vswap! *items* inc))
          (head! out 0 index))
      (do (when (and *symbols* (>= size (packing/min-len-for-index (:next-index @*symbols*))))
            (vswap! *symbols* (fn [{:keys [next-index] :as state}]
                                (-> state (assoc-in [:table v] [next-index off]) (update :next-index inc)))))
          (head! out 3 size)
          (.write ^ByteArrayOutputStream out ^bytes bs)))))

(def ^:dynamic *registry* nil)
(def ^:dynamic *seqs* true)
(def ^:dynamic *incl-metadata?* true)
;; `:archival`: map keys and set elements in the byte order of their encodings.
(def ^:dynamic *sorted?* false)
(def ^:dynamic ^:private *tag-depth* 0)

(defn- invoke-handler [kind id f arg]
  (try (f arg)
       (catch Exception e
         (throw (ex-info (str "Boring " kind " failed")
                         {:type :boring/handler-failed :handler kind :id id} e)))))

;; ## Numbers beyond the long range, and floating point
;;
;; The JVM's wire forms, byte for byte: RFC 8949 bignums (tags 2/3), decimal
;; fractions (tag 4, `[exponent mantissa]`), rationals (tag 30), floats at the
;; width the value has (`fa`/`fb`), and RFC 8746 little-endian typed arrays
;; (int, long, float and double: tags 78, 79, 85 and 86).
;;
;; Jolt keeps a bigint in the long range as a Long, so a `5N` written by Jolt
;; is the integer 5, not tag 2. Reading tag 2 gives the same Long back.

(defn- magnitude-bytes
  "Minimal big-endian bytes of the non-negative integer `n`, at least one."
  ^bytes [n]
  (loop [n n acc ()]
    (let [acc (conj acc (unchecked-byte (rem n 256)))
          n (quot n 256)]
      (if (zero? n) (byte-array acc) (recur n acc)))))

(defn- bytes->magnitude [^bytes bs]
  (reduce (fn [acc b] (+' (*' acc 256) (bit-and 255 b))) 0 bs))

(defn- write-bits! [^ByteArrayOutputStream out bits width]
  (loop [shift (* 8 (dec width))]
    (when (>= shift 0)
      (.write out (int (bit-and 255 (unsigned-bit-shift-right bits shift))))
      (recur (- shift 8)))))

(defn- half->float
  "An IEEE half as the Float of the same value, as the JVM decodes it. Widening
  is exact: normals, infinities and NaNs move their bits, subnormals are small
  multiples of 2^-24."
  [bits]
  (let [sign (bit-shift-left (bit-and bits 0x8000) 16)
        e (bit-and (bit-shift-right bits 10) 0x1f)
        m (bit-and bits 0x3ff)]
    (cond
      (and (zero? e) (zero? m)) (Float/intBitsToFloat (unchecked-int sign))
      (zero? e) (unchecked-float (* (if (zero? sign) 1.0 -1.0) m (Math/pow 2 -24)))
      ;; Every half NaN reads as the standard NaN with its sign, as on the JVM.
      (and (= e 31) (pos? m)) (Float/intBitsToFloat (unchecked-int (bit-or sign 0x7fc00000)))
      :else (Float/intBitsToFloat
             (unchecked-int (bit-or sign
                                    (bit-shift-left (if (= e 31) 255 (+ e 112)) 23)
                                    (bit-shift-left m 13)))))))

(def ^:private int-array-class (Class/forName "[I"))
(def ^:private long-array-class (Class/forName "[J"))
(def ^:private float-array-class (Class/forName "[F"))
(def ^:private double-array-class (Class/forName "[D"))

(defn- typed-array-bytes ^bytes [a width put!]
  (let [n (alength a)
        bb (.order (ByteBuffer/allocate (* width n)) ByteOrder/LITTLE_ENDIAN)]
    (dotimes [i n] (put! bb (aget a i)))
    (.array bb)))

(defn- typed-array [tag v width make read-element]
  (when-not (and (bytes? v) (zero? (rem (alength v) width)))
    (throw (ex-info "Typed array content must be a byte string of whole elements"
                    {:type :boring/bad-tag-content :tag tag})))
  (let [n (quot (alength v) width)
        bb (.order (ByteBuffer/wrap v) ByteOrder/LITTLE_ENDIAN)
        a (make n)]
    (dotimes [i n] (aset a i (read-element bb)))
    a))

(defn- bigdec-of [v]
  (when-not (and (vector? v) (= 2 (count v)) (every? integer? v))
    (throw (ex-info "Tag 4 content must be [exponent mantissa] integers"
                    {:type :boring/bad-tag-content :tag 4})))
  (let [[e m] v]
    (when-not (<= Integer/MIN_VALUE (- e) Integer/MAX_VALUE)
      (throw (ex-info "Tag 4 exponent outside the BigDecimal scale range"
                      {:type :boring/bad-tag-content :tag 4})))
    ;; The string constructor: Jolt's (BigInteger, int) constructor drops the scale.
    (BigDecimal. (str m "E" e))))

(declare emit!)

(defn- bytes! [out bs]
  (let [n (alength bs)]
    (when (and *symbols* (>= n (packing/min-len-for-index (:next-index @*symbols*))))
      (vswap! *symbols* update :next-index inc))
    (head! out 2 n)
    (.write ^ByteArrayOutputStream out ^bytes bs)))

(defn- check-byte-keys! [xs]
  ;; Host arrays compare by identity. CBOR map keys and set elements compare by content.
  (reduce (fn [seen x]
            (if (bytes? x)
              (let [k (vec x)]
                (when (contains? seen k)
                  (throw (ex-info "Duplicate byte string key or set element" {})))
                (conj seen k))
              seen))
          #{} xs))

(declare compare-wire unsorted-container!)

(defn- encoded ^bytes [v]
  (let [o (ByteArrayOutputStream.)] (emit! o v) (.toByteArray o)))

(defn- sorted-container!
  "A map or set with its keys or elements in the byte order of their encodings,
  as `:archival` writes them on the JVM. Two that encode alike are duplicates."
  [out v]
  (let [m? (map? v)
        entries (sort-by first compare-wire
                         (if m? (map (fn [[k x]] [(encoded k) x]) v) (map (fn [x] [(encoded x)]) v)))]
    (head! out (if m? 5 4) (count v))
    (reduce (fn [prev [k x]]
              (when (and prev (zero? (compare-wire prev k)))
                (throw (ex-info "Duplicate map key or set element after encoding"
                                {:type :boring/canonical-duplicate})))
              (.write ^ByteArrayOutputStream out ^bytes k)
              (when m? (emit! out x))
              k)
            nil entries)))

(defn- container! [out v]
  (if (and *sorted?* (or (map? v) (set? v)))
    (sorted-container! out v)
    (unsorted-container! out v)))

(defn- unsorted-container! [out v]
  (let [m? (map? v) n (count v)
        collect? (and *nodes* (>= n (:min @*nodes*)) (or m? (> n (:stride @*nodes*))))
        start (when collect? (.size ^ByteArrayOutputStream out))
        start-items (when collect? @*items*)]
    (when m? (check-byte-keys! (keys v)))
    (head! out (if m? 5 4) n)
    (loop [xs (seq v) slots [] walk 0]
      (if xs
        (let [at (when collect? (.size ^ByteArrayOutputStream out))
              walk (if collect? (+ walk (- @*items* start-items)) walk)]
          (if m?
            (let [[k x] (first xs)]
              (binding [*nodes* nil] (emit! out k))
              (let [key-end (when collect? (.size ^ByteArrayOutputStream out))]
                (emit! out x)
                (recur (next xs) (if collect? (conj slots [at key-end]) slots) walk)))
            (do (emit! out (first xs))
                (recur (next xs) (if collect? (conj slots [at at]) slots) walk))))
        (when (and collect? (pos? n))
          (vswap! *nodes* update :candidates conj [start m? slots (quot walk n)]))))))

(defn- bignum!
  "An integer as RFC 8949 tag 2 or 3 over its minimal magnitude bytes."
  [out v]
  (head! out 6 (if (neg? v) 3 2))
  (when *items* (vswap! *items* inc))
  (bytes! out (magnitude-bytes (if (neg? v) (-' -1 v) v))))

(defn- emit-int! [out v]
  (let [v (long v)] (head! out (if (neg? v) 1 0) (if (neg? v) (bit-not v) v))))

(defn- bit-length
  "As BigInteger.bitLength: bits in the minimal two's-complement form, sign excluded."
  [v]
  (loop [m (if (neg? v) (-' -1 v) v) n 0]
    (if (zero? m) n (recur (quot m 2) (inc n)))))

(defn- compact-integer!
  "A ratio part as the JVM writes it: an integer below 63 bits, an 8-byte
  unsigned or negative integer while its magnitude fits 64 bits, else a bignum."
  [out v]
  (cond
    (< (bit-length v) 63) (emit-int! out v)
    (< (if (neg? v) (-' -1 v) v) 18446744073709551616N)
    (let [m (if (neg? v) (-' -1 v) v)]
      (.write ^ByteArrayOutputStream out (int (if (neg? v) 0x3b 0x1b)))
      (write-bits! out (unchecked-long m) 8))
    :else (bignum! out v)))

(defn- emit-body! [out v]
  (when *items* (vswap! *items* inc))
  (if-let [{:keys [tag writer]} (when (and *registry* (some? v)
                                           (not (or (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE))
                                                    (string? v) (keyword? v) (boolean? v))))
                                  (get-in *registry* [:writers (type v)]))]
    (do (when (>= *tag-depth* 128) (throw (ex-info "Recursive tag writer" {:tag tag})))
        (head! out 6 tag)
        (binding [*tag-depth* (inc *tag-depth*)]
          (emit! out (invoke-handler "tag writer" tag writer v))))
    (cond
      (data/tagged-value? v) (do (head! out 6 (:tag v)) (emit! out (:value v)))
      ;; A frame decoded with a non-map payload, written back as it came.
      (tagged-literal? v) (do (head! out 6 27)
                              (head! out 4 2)
                              (when *items* (vswap! *items* inc))
                              (emit! out (str (:tag v)))
                              (emit! out (:form v)))
      (or (data/unknown-record? v) (record? v))
      (let [name (if (data/unknown-record? v) (data/record-type v) (data/record-type-name v))
            fields (if (data/unknown-record? v) (data/record-fields v) v)]
        (head! out 6 27)
        (head! out 4 2)
        (when *items* (vswap! *items* inc))
        (emit! out name)
        (when *items* (vswap! *items* inc))
        (container! out fields))
      (nil? v) (.write ^ByteArrayOutputStream out 246)
      (boolean? v) (.write ^ByteArrayOutputStream out (if v 245 244))
      (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE))
      ;; `long`: a decimal's mantissa is a BigInteger on the JVM, whatever its size.
      (let [v (long v)] (head! out (if (neg? v) 1 0) (if (neg? v) (bit-not v) v)))
      ;; Raw bits, as the JVM writes them: a NaN keeps its sign and payload.
      (instance? Double v) (do (.write ^ByteArrayOutputStream out 0xfb)
                               (write-bits! out (Double/doubleToRawLongBits v) 8))
      (instance? Float v) (do (.write ^ByteArrayOutputStream out 0xfa)
                              (write-bits! out (Float/floatToRawIntBits v) 4))
      (integer? v) (bignum! out v)
      ;; The JVM's own rules for the parts, which are not the top-level rule:
      ;; a decimal's mantissa is an integer only below 63 bits, a ratio's parts
      ;; also take the 8-byte unsigned forms.
      (decimal? v) (let [m (.unscaledValue ^BigDecimal v)]
                     (head! out 6 4)
                     (head! out 4 2)
                     (when *items* (vswap! *items* + 2))
                     (emit-int! out (- (.scale ^BigDecimal v)))
                     (if (< (bit-length m) 63) (emit-int! out m) (bignum! out m)))
      (ratio? v) (do (head! out 6 30)
                     (head! out 4 2)
                     (when *items* (vswap! *items* + 2))
                     (compact-integer! out (numerator v))
                     (compact-integer! out (denominator v)))
      (instance? int-array-class v)
      (do (head! out 6 78)
          (when *items* (vswap! *items* inc))
          (bytes! out (typed-array-bytes v 4 #(.putInt ^ByteBuffer %1 (int %2)))))
      (instance? long-array-class v)
      (do (head! out 6 79)
          (when *items* (vswap! *items* inc))
          (bytes! out (typed-array-bytes v 8 #(.putLong ^ByteBuffer %1 (long %2)))))
      (instance? float-array-class v)
      (do (head! out 6 85)
          (when *items* (vswap! *items* inc))
          (bytes! out (typed-array-bytes v 4 #(.putFloat ^ByteBuffer %1 (float %2)))))
      (instance? double-array-class v)
      (do (head! out 6 86)
          (when *items* (vswap! *items* inc))
          (bytes! out (typed-array-bytes v 8 #(.putDouble ^ByteBuffer %1 (double %2)))))
      (string? v) (text! out v)
      (or (keyword? v) (symbol? v)) (do (head! out 6 39) (emit! out (str v)))
      (bytes? v) (bytes! out v)
      (uuid? v) (let [buf (ByteBuffer/allocate 16)]
                  (.putLong buf (.getMostSignificantBits ^UUID v))
                  (.putLong buf (.getLeastSignificantBits ^UUID v))
                  (head! out 6 37)
                  (when *items* (vswap! *items* inc))
                  (bytes! out (.array buf)))
      (and (set? v) (not (sorted? v)))
      (do (check-byte-keys! v)
          (head! out 6 258)
          (when *items* (vswap! *items* inc))
          (binding [*nodes* nil] (container! out v)))
      (instance? Date v) (do (head! out 6 0)
                             (emit! out (str (Instant/ofEpochMilli (.getTime ^Date v)))))
      (seq? v) (do (when *seqs*
                     (head! out 6 27)
                     (head! out 4 2)
                     (when *items* (vswap! *items* inc))
                     (emit! out "clojure/seq")
                     (when *items* (vswap! *items* inc)))
                   (container! out v))
      (or (vector? v) (and (map? v) (not (record? v)) (not (sorted? v)))) (container! out v)
      :else (throw (ex-info "Unsupported plain CBOR value" {:type (type v)})))))

(defn- emit! [out v]
  (if-let [m (when *incl-metadata?* (not-empty (meta v)))]
    (do
      (when (>= *tag-depth* 128) (throw (ex-info "Recursive metadata" {:tag 27})))
      (when *items* (vswap! *items* + 3))
      (head! out 6 27)
      (head! out 4 2)
      (emit! out "clojure/with-meta")
      (head! out 4 2)
      (binding [*tag-depth* (inc *tag-depth*)]
        (emit! out m)
        ;; The registered writer sees the original value, including its metadata.
        (emit-body! out v)))
    (emit-body! out v)))

(defn encode [v]
  (let [out (ByteArrayOutputStream.)]
    (emit! out v)
    (.toByteArray out)))

(defn- check-depth [limit]
  (when-not (and (integer? limit) (<= 1 limit 128))
    (throw (ex-info "Expected a Jolt nesting limit from 1 to 128" {:max-depth limit})))
  limit)

(defn- compare-wire [a b]
  (let [an (alength a) bn (alength b) end (min an bn)]
    (loop [i 0]
      (if (= i end)
        (compare an bn)
        (let [x (bit-and 255 (aget a i)) y (bit-and 255 (aget b i))]
          (if (= x y) (recur (inc i)) (compare x y)))))))

(defn- canonical! [out v depth limit]
  ;; The Jolt canonical writer supports the untagged data model. Reject any
  ;; extension that would otherwise silently acquire a different wire identity.
  (when (and *incl-metadata?* (seq (meta v)))
    (throw (ex-info "Canonical metadata is unsupported on Jolt" {})))
  (cond
    (or (vector? v) (seq? v) (and (map? v) (not (record? v)) (not (sorted? v))))
    (do
      (when (>= depth limit) (throw (ex-info "CBOR nesting limit" {:max-depth limit})))
      (if (map? v)
        (let [entries (mapv (fn [[k value]]
                              (let [key-out (ByteArrayOutputStream.)]
                                (canonical! key-out k (inc depth) limit)
                                [(.toByteArray key-out) value])) v)
              entries (sort-by first compare-wire entries)]
          (head! out 5 (count v))
          (loop [xs (seq entries) prev nil]
            (when xs
              (let [[k value] (first xs)]
                (when (and prev (zero? (compare-wire prev k)))
                  (throw (ex-info "Duplicate canonical map key" {})))
                (.write ^ByteArrayOutputStream out ^bytes k)
                (canonical! out value (inc depth) limit)
                (recur (next xs) k)))))
        (do (head! out 4 (count v))
            (doseq [value v] (canonical! out value (inc depth) limit)))))
    (or (nil? v) (boolean? v) (string? v) (bytes? v)
        (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE)))
    (emit-body! out v)
    :else (throw (ex-info "Unsupported canonical CBOR value on Jolt" {:type (type v)}))))

(defn encode-value [v opts]
  (if (= :canonical (:profile opts))
    (let [out (ByteArrayOutputStream.)
          limit (check-depth (get opts :max-depth 128))]
      (when-not (and (every? #{:profile :stringref :max-depth} (keys opts))
                     (false? (get opts :stringref false)) (nil? *registry*))
        (throw (ex-info "Unsupported canonical encoding options" {:options opts})))
      (canonical! out v 0 limit)
      (.toByteArray out))
    (do
      (when-not (and (every? #{:stringref} (keys opts)) (boolean? (get opts :stringref true)))
        (throw (ex-info "Unsupported encoding options" {:options opts})))
      (if (get opts :stringref true)
        (let [out (ByteArrayOutputStream.)]
          (head! out 6 256)
          (binding [*symbols* (volatile! {:table {} :used #{} :next-index 0})] (emit! out v))
          (.toByteArray out))
        (encode v)))))

(defn decode-item
  "Decode the single CBOR item that starts at `start` in `bs`, reading no
  further than `size`. Returns `[value end]`, where `end` is the offset just
  past the item. Bytes after `end` are left for the caller: this is the step
  `decode-seq` repeats, and `decode-with-options` takes it once and requires
  `end` to be `size`.

  Each call opens a fresh text-reference namespace and item budget, as each
  top-level item of a sequence does on the JVM."
  [bs start size opts]
  (let [limit (check-depth (get opts :max-depth 128))
        max-items (get opts :max-items 0)
        budget (when (and (integer? max-items) (pos? max-items)) (volatile! max-items))
        pos (volatile! start)
        refs (volatile! nil)]
    (when-not (and (every? #{:stringref :max-depth :max-items :tolerate-unknown-tags :on-unknown-record} (keys opts))
                   (boolean? (get opts :stringref true))
                   (boolean? (get opts :tolerate-unknown-tags true))
                   (#{:fallback :error} (get opts :on-unknown-record :fallback))
                   (integer? max-items) (<= 0 max-items Long/MAX_VALUE))
      (throw (ex-info "Unsupported decoding options" {:options opts})))
    (letfn [(octet []
              (when (>= @pos size) (throw (ex-info "Truncated CBOR" {:type :boring/truncated-input :offset @pos})))
              (let [v (bit-and 255 (aget bs @pos))] (vswap! pos inc) v))
            (raw [width]
              (loop [left width, bits 0]
                (if (zero? left) bits
                    (recur (dec left) (bit-or (bit-shift-left bits 8) (octet))))))
            (arg [n]
              (if (< n 24) n
                  (let [width (case n 24 1 25 2 26 4 27 8
                                    (throw (ex-info "Unsupported CBOR head" {:n n})))]
                    ;; Up to 7 bytes stays a long; the eighth may pass 2^63, and
                    ;; then the value is a bigint, as the JVM reads it.
                    (loop [left width, value 0]
                      (if (zero? left) value
                          (let [b (octet)]
                            (recur (dec left) (if (= width 8) (+' (*' value 256) b) (+ (* value 256) b)))))))))
            (item [depth]
              (when (and budget (neg? (vswap! budget dec)))
                (throw (ex-info "CBOR item limit" {:type :boring/max-items-exceeded :max-items max-items})))
              (when (> depth limit) (throw (ex-info "CBOR nesting limit" {:type :boring/max-depth-exceeded :max-depth limit :offset @pos})))
              (let [h (octet) major (quot h 32)
                    n (if (= major 7) (mod h 32) (arg (mod h 32)))
                    child #(item (inc depth))]
                (case major
                  0 n
                  1 (-' -1 n)
                  2 (do (when (> n (- size @pos)) (throw (ex-info "Truncated byte string" {:type :boring/truncated-input :offset @pos})))
                        (let [raw (java.util.Arrays/copyOfRange bs @pos (+ @pos n))]
                          (vswap! pos + n)
                          (when (and @refs (>= n (packing/min-len-for-index (count @refs))))
                            (vswap! refs conj raw))
                          raw))
                  3 (do (when (> n (- size @pos)) (throw (ex-info "Truncated text" {:type :boring/truncated-input :offset @pos})))
                        (let [raw (byte-array (repeatedly n #(unchecked-byte (octet))))
                              text (String. ^bytes raw "UTF-8")]
                          (when-not (= (seq raw) (seq (.getBytes ^String text "UTF-8")))
                            (throw (ex-info "Invalid UTF-8" {:offset @pos})))
                          (when (and @refs (>= n (packing/min-len-for-index (count @refs))))
                            (vswap! refs conj text))
                          text))
                  4 (vec (repeatedly n child))
                  5 (loop [left n, m (array-map)]
                      (if (zero? left) (do (check-byte-keys! (keys m)) m)
                          (let [k (child) v (child)]
                            (when (contains? m k) (throw (ex-info "Duplicate CBOR key" {:key k})))
                            (recur (dec left) (assoc m k v)))))
                  6 (if (= n 256)
                      (let [parent @refs]
                        (vreset! refs [])
                        (try (child) (finally (vreset! refs parent))))
                      (let [v (child)]
                        (if-let [reader (get-in *registry* [:readers n])]
                          (invoke-handler "tag reader" n reader v)
                          (case n
                            27 (let [[name fields] v]
                                 (when-not (and (vector? v) (= 2 (count v)) (string? name))
                                   (throw (ex-info "Malformed record frame" {:type :boring/bad-frame})))
                                 (case name
                                   "clojure/with-meta"
                                   (do
                                     (when-not (and (vector? fields) (= 2 (count fields)) (map? (first fields)))
                                       (throw (ex-info "Malformed metadata frame" {:type :boring/bad-frame})))
                                     (with-meta (second fields) (first fields)))
                                   "clojure/seq"
                                   (if (vector? fields)
                                     (or (seq fields) ())
                                     (throw (ex-info "Expected array for clojure/seq" {:type :boring/bad-frame})))
                                   (if-let [ctor (get-in *registry* [:records name])]
                                     (invoke-handler "record constructor" name ctor fields)
                                     (if (= :error (:on-unknown-record opts))
                                       (throw (ex-info "Unknown record" {:name name}))
                                       (data/frame-for name fields)))))
                            0 (Date. (.toEpochMilli (Instant/parse v)))
                            (2 3) (do (when-not (bytes? v)
                                        (throw (ex-info "Bignum content must be a byte string"
                                                        {:type :boring/bad-tag-content :tag n})))
                                      (let [m (bytes->magnitude v)]
                                        (if (= n 2) m (-' -1 m))))
                            4 (bigdec-of v)
                            30 (do (when-not (and (vector? v) (= 2 (count v)) (every? integer? v)
                                                  (not (zero? (second v))))
                                     (throw (ex-info "Tag 30 content must be [numerator nonzero-denominator]"
                                                     {:type :boring/bad-tag-content :tag 30})))
                                   (/ (first v) (second v)))
                            78 (typed-array 78 v 4 int-array #(.getInt ^ByteBuffer %))
                            79 (typed-array 79 v 8 long-array #(.getLong ^ByteBuffer %))
                            85 (typed-array 85 v 4 float-array #(.getFloat ^ByteBuffer %))
                            86 (typed-array 86 v 8 double-array #(.getDouble ^ByteBuffer %))
                            25 (if (and @refs (integer? v) (<= 0 v) (< v (count @refs)))
                                 (nth @refs v) (throw (ex-info "Invalid string reference" {:index v})))
                            37 (do (when-not (and (bytes? v) (= 16 (alength v)))
                                     (throw (ex-info "Invalid UUID byte string" {:tag 37})))
                                   (let [buf (ByteBuffer/wrap v)
                                         high (.getLong buf)
                                         low (.getLong buf)]
                                     (UUID. high low)))
                            258 (do (when-not (vector? v)
                                      (throw (ex-info "Expected array for set" {:tag 258})))
                                    (check-byte-keys! v)
                                    (let [s (set v)]
                                      (when-not (= (count s) (count v))
                                        (throw (ex-info "Duplicate set element" {:tag 258})))
                                      s))
                            39 (if (string? v)
                                 (if (.startsWith ^String v ":") (keyword (subs v 1)) (symbol v))
                                 (throw (ex-info "Unsupported identifier" {:value v})))
                            (if (get opts :tolerate-unknown-tags true)
                              (data/tagged-value n v)
                              (throw (ex-info "Unknown CBOR tag" {:tag n})))))))
                  7 (case n
                      20 false 21 true 22 nil
                      25 (half->float (raw 2))
                      26 (Float/intBitsToFloat (unchecked-int (raw 4)))
                      27 (Double/longBitsToDouble (raw 8))
                      (throw (ex-info "Unsupported simple value" {:head h})))
                  (throw (ex-info "Unsupported CBOR type" {:head h})))))]
      (let [v (item 0)]
        [v @pos]))))

(defn decode-with-options [bs opts]
  ;; The footer ends the data only where an item would begin, as on the JVM: an
  ;; item that runs across a position the footer gate names is read whole.
  (let [[v end] (decode-item bs 0 (alength bs) opts)]
    (when-not (or (= end (alength bs)) (= end (frame/footer-start bs)))
      (throw (ex-info "Trailing CBOR data" {:offset end})))
    v))

(defn decode [bs] (decode-with-options bs {}))

(defn- int-table! [out values]
  (let [buffer (ByteArrayOutputStream.)]
    (doseq [x values i (range 4)]
      (.write buffer (bit-and 255 (unsigned-bit-shift-right x (* i 8)))))
    (head! out 6 78)
    (bytes! out (.toByteArray buffer))))

(defn- ordered-keys? [body slots]
  (every? (fn [[[a ae] [b be]]]
            (loop [i a j b]
              (cond (= i ae) (< j be)
                    (= j be) false
                    :else (let [x (bit-and 255 (aget body i)) y (bit-and 255 (aget body j))]
                            (if (= x y) (recur (inc i) (inc j)) (< x y))))))
          (partition 2 1 slots)))

(defn- indexed-bytes [v stride minimum refs?]
  (let [out (ByteArrayOutputStream.)
        nodes (volatile! {:min minimum :stride stride :candidates []})
        symbols (when refs? (volatile! {:table {} :used #{} :next-index 0}))]
    (when refs? (head! out 6 256))
    (binding [*nodes* nodes *items* (volatile! 0) *symbols* symbols] (emit! out v))
    (let [body (.toByteArray out)
          end (alength body)
          kept (for [[start m? slots walk] (sort-by first (:candidates @nodes))
                     :let [n (count slots)
                           sorted (and m? (ordered-keys? body slots))
                           step (if (and m? (not sorted)) 1 stride)]
                     :when (and (> n step) (>= walk (if (and m? (not sorted)) (* 4 n) 64)))]
                 [start n (long-array (map first (take-nth step slots))) sorted])
          refs (when symbols @symbols)
          pairs (when refs
                  (long-array (mapcat identity (sort-by first (filter #(contains? (:used refs) (first %))
                                                                      (vals (:table refs)))))))]
      (if (and (empty? kept) (or (nil? refs) (and (empty? (:used refs)) (<= end 4096))))
        ;; With no reference or index frame, removing the namespace already
        ;; gives the exact unreferenced encoding.
        (if refs (java.util.Arrays/copyOfRange body 3 end) body)
        (let [containers (long-array (map first kept))
              counts (int-array (map second kept))]
          (head! out 6 27)
          (head! out 4 2)
          (emit! out "boring/index")
          (head! out 4 (if refs 7 6))
          (emit! out stride)
          (int-table! out containers)
          (int-table! out counts)
          (bytes! out (packing/pack-slots (mapv #(nth % 2) kept) containers counts stride))
          (bytes! out (packing/pack-sorted (map #(nth % 3) kept)))
          (when refs (bytes! out (packing/pack-stringrefs pairs)))
          (bytes! out (byte-array (map #(unchecked-byte (unsigned-bit-shift-right end %))
                                       [56 48 40 32 24 16 8 0])))
          (let [bs (.toByteArray out)]
            (if (and refs? (< (alength bs) 4096))
              (let [alt (indexed-bytes v stride minimum false)]
                (if (< (alength alt) (alength bs)) alt bs))
              bs)))))))

(defn encode-indexed
  "Encode the supported plain values with Boring container indexes and text references."
  ([v] (encode-indexed v {}))
  ([v opts]
   (let [{:keys [index index-min stringref] :or {index 16 index-min 4 stringref true}} opts]
     (when-not (and (every? #{:index :index-min :stringref} (keys opts))
                    (integer? index) (pos? index) (integer? index-min) (<= 0 index-min)
                    (boolean? stringref))
       (throw (ex-info "Unsupported index options" {:options opts})))
     (indexed-bytes v index index-min stringref))))

(defn read-item-bytes
  "Copy exactly one CBOR item from `in`, whose first byte `head` the caller has
  already read, and return the item's bytes. Nesting is capped at 128 levels.

  This walks the item's structure without building any value, so a stream can
  be decoded one item at a time: memory is bounded by the largest item rather
  than by the stream. Lengths are trusted only as far as the stream backs them;
  a byte or text string is copied in pieces, so a forged length fails as a
  truncation instead of allocating what it claims. Indefinite lengths are
  refused, as `decode` refuses them."
  [^java.io.InputStream in head]
  ;; Only the recursion cap: the caller's `:max-depth` and `:max-items` are the
  ;; decoder's to apply, after the item is known not to be the footer.
  (let [limit 128
        out (ByteArrayOutputStream.)
        buf (byte-array 8192)
        truncated #(ex-info "Truncated CBOR" {:type :boring/truncated-input})]
    (letfn [(u8 []
              (let [b (.read in)]
                (when (neg? b) (throw (truncated)))
                (.write out b)
                b))
            (arg [ai]
              (if (< ai 24) ai
                  (let [width (case ai 24 1 25 2 26 4 27 8
                                    (throw (ex-info "Unsupported CBOR head" {:n ai})))]
                    (loop [left width, value 0]
                      (if (zero? left) value
                          (recur (dec left) (+' (*' value 256) (u8))))))))
            (copy! [n]
              (loop [left n]
                (when (pos? left)
                  (let [k (.read in buf 0 (int (min left (alength buf))))]
                    (when-not (pos? k) (throw (truncated)))
                    (.write out buf 0 k)
                    (recur (- left k))))))
            (children! [n depth]
              (loop [left n]
                (when (pos? left)
                  (item (u8) depth)
                  (recur (dec left)))))
            (item [h depth]
              (when (> depth limit) (throw (ex-info "CBOR nesting limit" {:type :boring/max-depth-exceeded :max-depth limit})))
              (let [major (quot h 32) ai (mod h 32)]
                (case major
                  (0 1) (arg ai)
                  (2 3) (copy! (arg ai))
                  4 (children! (arg ai) (inc depth))
                  5 (children! (*' 2 (arg ai)) (inc depth))
                  6 (do (arg ai) (item (u8) (inc depth)))
                  ;; Float bits are a payload, not a length: copied, never read
                  ;; as a count, so a negative double is not an overflow.
                  7 (case ai
                      24 (copy! 1) 25 (copy! 2) 26 (copy! 4) 27 (copy! 8)
                      (when (> ai 24) (throw (ex-info "Unsupported CBOR head" {:n ai})))))))]
      (.write out (int head))
      (item head 0)
      (.toByteArray out))))
