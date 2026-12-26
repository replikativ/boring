(ns boring.plain
  "Portable CBOR reader and writer: the JVM codec's wire format and data model
  in plain Clojure, for Jolt. Byte for byte what `org.replikativ.boring.Writer`
  writes and value for value what its `Reader` reads, for every profile and
  option, including text references and container indexes.

  Loads on the JVM as well, where `boring.plain-test` compares it with the
  Java codec."
  (:require [boring.data :as data]
            [boring.index-packing :as packing])
  (:import [java.io ByteArrayOutputStream]
           [java.math BigDecimal]
           [java.nio ByteBuffer ByteOrder]
           [java.time Duration Instant LocalDate Period]
           [java.util Date UUID]))

;; ## Errors
;;
;; The JVM's `Err.of`: `{:type :boring/<type>}` and its keys, and the same
;; message, so a caller's handling and log lines work on either platform.

(defn- err
  ([type msg] (ex-info msg {:type (keyword "boring" type)}))
  ([type msg k v] (ex-info msg {:type (keyword "boring" type) k v}))
  ([type msg k1 v1 k2 v2] (ex-info msg {:type (keyword "boring" type) k1 v1 k2 v2})))

(defn- simple-name [x] (if (nil? x) "null" (.getSimpleName ^Class (class x))))
(defn- class-name [x] (if (nil? x) "null" (.getName ^Class (class x))))

(defn- handler-failed
  "`Err.fromHandler`: a typed error passes through, anything else is wrapped."
  [kind id ^Throwable e]
  (if (some? (:type (ex-data e)))
    e
    (ex-info (str "boring: the " kind " registered for " id " threw "
                  (simple-name e) (when-let [m (ex-message e)] (str ": " m)))
             {:type :boring/handler-failed :handler kind :id id}
             e)))

(defn- invoke-handler [kind id f & args]
  (try (apply f args)
       (catch Exception e (throw (handler-failed kind id e)))))

;; ## Classes

(def ^:private byte-array-class (Class/forName "[B"))
(def ^:private short-array-class (Class/forName "[S"))
(def ^:private int-array-class (Class/forName "[I"))
(def ^:private long-array-class (Class/forName "[J"))
(def ^:private float-array-class (Class/forName "[F"))
(def ^:private double-array-class (Class/forName "[D"))
(def ^:private boolean-array-class (Class/forName "[Z"))
(def ^:private char-array-class (Class/forName "[C"))
(def ^:private object-array-class (Class/forName "[Ljava.lang.Object;"))
(def ^:private string-array-class (Class/forName "[Ljava.lang.String;"))
(def ^:private matrix-classes
  {(Class/forName "[[D") :double (Class/forName "[[J") :long (Class/forName "[[I") :int
   (Class/forName "[[F") :float (Class/forName "[[S") :short})

(def ^:private default-comparator (.comparator ^clojure.lang.Sorted (sorted-map)))

;; ## Writer state
;;
;; Bound per encode. The public ones are the options `boring.core` sets; the
;; defaults are the JVM's `{:stringref false}`.

(def ^:dynamic *registry* nil)
(def ^:dynamic *seqs* true)
(def ^:dynamic *instants* true)
(def ^:dynamic *incl-metadata?* true)
;; Canonical: map keys and set elements in the order of their encodings.
(def ^:dynamic *sorted?* false)
;; `:canonical-order :rfc7049`: shorter encodings first.
(def ^:dynamic *length-first?* false)
;; `:float-policy :shortest`, which also reduces integers past the long range.
(def ^:dynamic *shortest?* false)
(def ^:dynamic *shapes?* false)
(def ^:dynamic *permit-reserved?* false)
(def ^:dynamic *max-depth* 1024)
;; `:encode-fallback`, a function or nil.
(def ^:dynamic *fallback* nil)

(def ^:dynamic ^:private *depth* nil)
(def ^:dynamic ^:private *in-fallback* nil)
;; Text-reference table, when the value is written inside tag 256.
(def ^:dynamic ^:private *symbols* nil)
;; Index capture: container candidates and the head count the JVM calls items.
(def ^:dynamic ^:private *nodes* nil)
(def ^:dynamic ^:private *items* nil)

;; ## Heads

(defn- write-bits! [^ByteArrayOutputStream out bits width]
  (loop [shift (* 8 (dec width))]
    (when (>= shift 0)
      (.write out (int (bit-and 255 (unsigned-bit-shift-right bits shift))))
      (recur (- shift 8)))))

(defn- magnitude-bytes
  "Minimal big-endian bytes of the non-negative integer `n`, at least one."
  ^bytes [n]
  (loop [n n acc ()]
    (let [acc (conj acc (unchecked-byte (rem n 256)))
          n (quot n 256)]
      (if (zero? n) (byte-array acc) (recur n acc)))))

(defn- write-u64!
  "The eight argument bytes of a head, for any value below 2^64."
  [^ByteArrayOutputStream out n]
  (if (<= n Long/MAX_VALUE)
    (write-bits! out (long n) 8)
    (let [bs (magnitude-bytes n)]
      (.write out bs 0 (alength bs)))))

(defn- count-item! [] (when *items* (vswap! *items* inc)))

(defn- consume-index!
  "A byte string takes a text-reference index on the JVM, though nothing can
  refer to it, so the numbers of the texts after it agree."
  [n]
  (when (>= n (packing/min-len-for-index (:next-index @*symbols*)))
    (vswap! *symbols* update :next-index inc)))

(defn- head! [^ByteArrayOutputStream out major n]
  (count-item!)
  (when (and *symbols* (== major 2)) (consume-index! n))
  (let [ib (* 32 major)]
    (cond
      (< n 24) (.write out (int (+ ib n)))
      (< n 256) (do (.write out (int (+ ib 24))) (.write out (int n)))
      (< n 65536) (do (.write out (int (+ ib 25))) (write-bits! out (long n) 2))
      (< n 4294967296) (do (.write out (int (+ ib 26))) (write-bits! out (long n) 4))
      :else (do (.write out (int (+ ib 27))) (write-u64! out n)))))

(defn- u8! [^ByteArrayOutputStream out b]
  (count-item!)
  (.write out (int b)))

(defn- int! [out v]
  (if (neg? v) (head! out 1 (-' -1 v)) (head! out 0 v)))

(defn- utf8
  "`s` as UTF-8, refusing a lone surrogate as the JVM's writer does: it has no
  UTF-8 encoding, and `getBytes` would write a replacement character, a
  different string."
  ^bytes [^String s]
  ;; By char, pairing surrogates: UTF-16 units on the JVM; on Jolt, whose
  ;; strings are code points, a char is never a surrogate.
  (let [n (.length s)]
    (loop [i 0]
      (when (< i n)
        (let [c (int (.charAt s i))]
          (cond
            (< c 0xD800) (recur (inc i))
            (> c 0xDFFF) (recur (inc i))
            (and (<= c 0xDBFF) (< (inc i) n)
                 (<= 0xDC00 (int (.charAt s (inc i))) 0xDFFF)) (recur (+ i 2))
            :else (throw (err "invalid-utf16"
                              (str "boring: string contains an unpaired UTF-16 surrogate (0x"
                                   (Integer/toHexString c) ") at index " i
                                   " and has no UTF-8 encoding")
                              :index i)))))))
  (.getBytes s "UTF-8"))

(defn- text! [^ByteArrayOutputStream out ^String v]
  (if-let [[index] (when *symbols* (get (:table @*symbols*) v))]
    (do (vswap! *symbols* update :used conj index)
        (head! out 6 25)
        (head! out 0 index))
    (let [bs (utf8 v)
          size (alength bs)
          off (.size out)]
      (when (and *symbols* (>= size (packing/min-len-for-index (:next-index @*symbols*))))
        (vswap! *symbols* (fn [{:keys [next-index] :as state}]
                            (-> state (assoc-in [:table v] [next-index off]) (update :next-index inc)))))
      (head! out 3 size)
      (.write out bs 0 size))))

(defn- bytes! [^ByteArrayOutputStream out ^bytes bs]
  (head! out 2 (alength bs))
  (.write out bs 0 (alength bs)))

(defn- nest!
  "`Writer.nest`: count `n` levels of nesting for the value being written.
  `emit!` counts one per value and restores the count after it; a value
  written as more than one tag or container adds the others."
  [n]
  (when (> (vswap! *depth* + n) *max-depth*)
    (throw (ex-info (str "boring: value nested deeper than maxDepth (" *max-depth* ")")
                    {:type :boring/max-depth-exceeded :max-depth *max-depth*}))))

(defn- tagged-text!
  "A tag on a string, which can be a reference, a tag of its own."
  [out tag s]
  (nest! 1)
  (head! out 6 tag)
  (text! out s))

(defn- frame-head!
  "Tag 27 `[name <argument>]`, and the `levels` it adds with what the caller
  writes in place as the argument."
  [out name levels]
  (nest! 2)                    ; the pair, and the name, which can be a reference
  (head! out 6 27)
  (head! out 4 2)
  (text! out name)
  (nest! (- levels 2)))

;; ## Floats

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

(defn- float->half
  "The JVM's `toHalf`: the half with the float's value, or nil when it has none."
  [f]
  (let [bits (bit-and (Float/floatToRawIntBits f) 0xffffffff)
        sign (bit-and (unsigned-bit-shift-right bits 16) 0x8000)
        e (bit-and (unsigned-bit-shift-right bits 23) 0xff)
        mant (bit-and bits 0x7fffff)]
    (cond
      (= e 0xff) (if (zero? mant) (bit-or sign 0x7c00)
                     (bit-or sign 0x7c00 (unsigned-bit-shift-right mant 13) 0x200))
      (zero? e) sign
      :else
      (let [ne (+ (- e 127) 15)]
        (cond
          (>= ne 0x1f) nil
          (<= ne 0) (when (>= ne -10)
                      (let [m (bit-or mant 0x800000)
                            shift (- 14 ne)]
                        (when (and (<= shift 31) (zero? (bit-and m (dec (bit-shift-left 1 shift)))))
                          (bit-or sign (unsigned-bit-shift-right m shift)))))
          (not (zero? (bit-and mant 0x1fff))) nil
          :else (bit-or sign (bit-shift-left ne 10) (unsigned-bit-shift-right mant 13)))))))

(defn- f16! [^ByteArrayOutputStream out h] (u8! out 0xf9) (write-bits! out h 2))
(defn- f32! [^ByteArrayOutputStream out f]
  (u8! out 0xfa) (write-bits! out (bit-and (Float/floatToRawIntBits f) 0xffffffff) 4))
(defn- f64! [^ByteArrayOutputStream out d]
  (u8! out 0xfb) (write-bits! out (Double/doubleToRawLongBits d) 8))

(defn- shortest-float!
  "RFC 8949 preferred serialisation: the narrowest width that holds the value
  exactly, NaN as `f97e00`."
  [out d]
  (let [d (double d)]
    (if (Double/isNaN d)
      (f16! out 0x7e00)
      (let [f (unchecked-float d)]
        (if (not= (Double/doubleToRawLongBits (double f)) (Double/doubleToRawLongBits d))
          (f64! out d)
          (let [h (float->half f)]
            (if (and h (= (Float/floatToRawIntBits (half->float h)) (Float/floatToRawIntBits f)))
              (f16! out h)
              (f32! out f))))))))

(defn- double! [out d] (if *shortest?* (shortest-float! out d) (f64! out d)))
(defn- float! [out f] (if *shortest?* (shortest-float! out (double f)) (f32! out f)))

;; ## Integers past the long range

(defn- long-sized? [v]
  (or (instance? Long v) (instance? Integer v) (instance? Short v) (instance? Byte v)))

(def ^:private max-u64 18446744073709551615N)

(defn- bit-length
  "As BigInteger.bitLength: bits in the minimal two's-complement form, sign excluded."
  [v]
  (loop [m (if (neg? v) (-' -1 v) v) n 0]
    (if (zero? m) n (recur (quot m 2) (inc n)))))

(defn- bignum-tagged!
  "Tag 2 or 3 over the minimal magnitude bytes."
  [out tag m]
  (head! out 6 tag)
  (bytes! out (magnitude-bytes m)))

(defn- big-integer!
  "`writeBigInteger`. With the shortest policy a value whose magnitude fits 64
  bits is an ordinary integer; otherwise a bignum."
  [out v]
  (if (neg? v)
    (let [m (-' -1 v)]
      (if (and *shortest?* (<= m max-u64)) (head! out 1 m) (bignum-tagged! out 3 m)))
    (if (and *shortest?* (<= v max-u64)) (head! out 0 v) (bignum-tagged! out 2 v))))

(defn- compact-integer!
  "A ratio part as the JVM writes it: an integer below 63 bits, an 8-byte
  unsigned or negative integer while its magnitude fits 64 bits, else a bignum."
  [^ByteArrayOutputStream out v]
  (cond
    (< (bit-length v) 63) (int! out v)
    :else (let [neg (neg? v) m (if neg (-' -1 v) v)]
            (if (<= m max-u64)
              (do (u8! out (if neg 0x3b 0x1b)) (write-u64! out m))
              (bignum-tagged! out (if neg 3 2) m)))))

;; ## Containers and the index
;;
;; A container worth an index node is recorded as `[start map? slots walk]`:
;; where its head begins, the start (and for a map the key end) of each entry,
;; and the mean number of heads written before each entry -- the JVM's walk.

(declare emit! emit-checked!)

(defn- container!
  "Write a `major` 4 or 5 head of `n` entries and each of `xs` with
  `entry!`, which answers the key's end offset for a map entry."
  [^ByteArrayOutputStream out major n xs entry!]
  (let [m? (== major 5)
        collect? (and *nodes* (>= n (:min @*nodes*)) (or m? (> n (:stride @*nodes*))))
        start (.size out)]
    (head! out major n)
    (let [start-items (when collect? @*items*)]
      (loop [xs (seq xs) slots [] walk 0]
        (if xs
          (let [at (.size out)
                walk (if collect? (+ walk (- @*items* start-items)) walk)
                key-end (entry! out (first xs))]
            (recur (next xs) (if collect? (conj slots [at (or key-end at)]) slots) walk))
          (when (and collect? (pos? n))
            (vswap! *nodes* update :candidates conj [start m? slots (quot walk n)])))))))

(defn- array-entry! [out x] (emit! out x) nil)

(defn- map-entry! [^ByteArrayOutputStream out e]
  (binding [*nodes* nil] (emit! out (key e)))
  (let [end (.size out)]
    (emit! out (val e))
    end))

(defn- array! [out n xs] (container! out 4 n xs array-entry!))

(defn- compare-wire [^bytes a ^bytes b]
  (let [an (alength a) bn (alength b) end (min an bn)]
    (loop [i 0]
      (if (= i end)
        (compare an bn)
        (let [x (bit-and 255 (aget a i)) y (bit-and 255 (aget b i))]
          (if (= x y) (recur (inc i)) (compare x y)))))))

(defn- compare-length-first [^bytes a ^bytes b]
  (let [c (compare (alength a) (alength b))]
    (if (zero? c) (compare-wire a b) c)))

(defn- scratch
  "`v` written alone, as the JVM's canonical sub-writer writes a key: bytes
  and head count."
  [v]
  (let [o (ByteArrayOutputStream.)
        items (volatile! 0)]
    (binding [*items* items *nodes* nil *symbols* nil] (emit! o v))
    [(.toByteArray o) @items]))

(defn- sorted-encodings
  "`[bytes items x]` for each of `xs` encoded by `f`, in canonical order;
  two that encode alike are refused."
  [xs f what]
  (let [entries (sort-by first (if *length-first?* compare-length-first compare-wire)
                         (map (fn [x] (let [[b i] (scratch (f x))] [b i x])) xs))]
    (reduce (fn [prev [b _ x :as e]]
              (when (and prev (zero? (compare-wire (first prev) b)))
                (throw (err "canonical-duplicate"
                            (str "boring: two " what " encode identically under :canonical ("
                                 (pr-str (f (nth prev 2))) " and " (pr-str (f x)) ")"))))
              e)
            nil entries)
    entries))

(defn- map-canonical! [out m]
  (let [entries (sorted-encodings (seq m) key "map keys")]
    (container! out 5 (count entries) entries
                (fn [^ByteArrayOutputStream out [^bytes b items e]]
                  (when *items* (vswap! *items* + items))
                  (.write out b 0 (alength b))
                  (let [end (.size out)] (emit! out (val e)) end)))))

(defn- same-on-the-wire?
  "Whether Clojure tells `x` from another value that decodes the same."
  [x]
  (and (some? x)
       (or (.isArray (class x))
           (and (instance? java.util.Collection x) (not (coll? x))))))

(declare duplicate)

(defn- check-distinct!
  "`Writer.checkMapKeys`, for sets as well: refuse two of `xs` that are one
  on the wire, which the reader refuses."
  [xs type message]
  (when (and (some same-on-the-wire? xs)
             (duplicate (map #(cond (not (same-on-the-wire? %)) %
                                    (instance? java.util.Set %) (set %)
                                    (instance? java.util.Collection %) (vec %)
                                    :else %)
                             xs)))
    (throw (err type message))))

(defn- map-value!
  "`writeMapValue`: a map, sorted when canonical."
  [out m]
  (if *sorted?*
    (map-canonical! out m)
    (do (check-distinct! (keys m) "duplicate-map-key"
                         (str "boring: two keys of this map have the same content, which is ONE key in"
                              " CBOR (RFC 8949 5.6). This map cannot be encoded without producing a"
                              " duplicate key."))
        (container! out 5 (count m) (seq m) map-entry!))))

(defn- record-fields!
  "`writeRecordFields`: a record's or frame's field map."
  [out m]
  (if *sorted?*
    (map-canonical! out m)
    (container! out 5 (count m) (seq m) map-entry!)))

(defn- set-value! [out s]
  (binding [*nodes* nil]
    (if *sorted?*
      (let [entries (sorted-encodings (seq s) identity "set elements")]
        (head! out 6 258)
        (head! out 4 (count entries))
        (doseq [[^bytes b items] entries]
          (when *items* (vswap! *items* + items))
          (.write ^ByteArrayOutputStream out b 0 (alength b))))
      (do (check-distinct! s "duplicate-set-element"
                           (str "boring: two elements of this set are ONE element in CBOR, so it cannot"
                                " be encoded without producing a duplicate."))
          (head! out 6 258)
          (array! out (count s) s)))))

(defn- record-frame!
  "Tag 27 `[name fields]`; a field map is written without its metadata."
  [out name fields]
  (let [in-place? (or (map? fields) (instance? java.util.Map fields))]
    (frame-head! out name (if in-place? 2 1))
    (if in-place?
      (record-fields! out fields)
      (emit! out fields))))

;; ## Shapes (tag 39649)

(defn- plain-map? [x]
  (and (or (map? x) (instance? java.util.Map x))
       (not (record? x))
       (not (sorted? x))
       (nil? (meta x))))

(defn- undefined? [v]
  (and (data/simple-value? v) (= 23 (:n v))))

(defn- estimated-key-bytes [k]
  (cond
    (keyword? k) (+ 4 (count (name k)) (if-let [ns (namespace k)] (inc (count ns)) 0))
    (string? k) (inc (.length ^String k))
    (symbol? k) (+ 3 (count (name k)) (if-let [ns (namespace k)] (inc (count ns)) 0))
    :else 8))

(defn- union-shape
  "The union of the rows' keys in first-seen order, when every row is a plain
  map and sharing the keys saves more than the padding costs; else nil."
  [rows]
  (when (>= (count rows) 2)
    (loop [rows (seq rows) order [] seen {} entries 0 padding 0]
      (if-not rows
        (when (seq order)
          (let [key-bytes (reduce + (map estimated-key-bytes order))
                avg (max 1 (quot key-bytes (count order)))]
            (when (< padding (* (- entries (count order)) avg)) order)))
        (let [m (first rows)]
          (when (plain-map? m)
            (let [r (reduce (fn [[order seen mx size] [k v]]
                              (if (undefined? v)
                                (reduced nil)
                                (let [at (get seen k)
                                      [order seen at] (if at [order seen at]
                                                          [(conj order k) (assoc seen k (count order)) (count order)])]
                                  [order seen (max mx at) (inc size)])))
                            [order seen -1 0] m)]
              (when r
                (let [[order seen mx size] r]
                  (recur (next rows) order seen (+ entries size) (+ padding (- (inc mx) size))))))))))))

(defn- shaped-row! [out m ks nk]
  (let [nv (loop [nv nk] (if (and (pos? nv) (not (contains? m (nth ks (dec nv))))) (recur (dec nv)) nv))]
    (container! out 4 nv (subvec ks 0 nv)
                (fn [out k]
                  (if (contains? m k) (emit! out (get m k)) (u8! out 0xf7))
                  nil))))

(defn- shaped-array! [out rows ks]
  (let [ks (vec ks) nk (count ks)]
    (nest! 3)
    (head! out 6 39649)
    (container! out 4 2 [:keys :rows]
                (fn [out part]
                  (if (= part :keys)
                    (array! out nk ks)
                    (container! out 4 (count rows) rows
                                (fn [out m] (shaped-row! out m ks nk) nil)))
                  nil))))

;; ## Dates and times

(defn- rfc3339 [^String s tag]
  (when (#{\+ \-} (first s))
    (throw (ex-info (str "boring: " s " has a year outside 0000-9999, which RFC 3339 cannot "
                         "express, so there is no valid tag " tag " text for it; encode the "
                         "epoch value yourself if you need this range")
                    {:type :boring/unrepresentable-date :value s :tag tag})))
  s)

(defn- instant! [out ^Instant t]
  (let [s (rfc3339 (str t) 0)]
    (tagged-text! out 0 s)))

;; ## Typed arrays

(defn- le-bytes ^bytes [a width put!]
  (let [n (alength a)
        bb (.order (ByteBuffer/allocate (* width n)) ByteOrder/LITTLE_ENDIAN)]
    (dotimes [i n] (put! bb (aget a i)))
    (.array bb)))

(defn- typed! [out tag ^bytes bs]
  (head! out 6 tag)
  (bytes! out bs))

(def ^:private element-writers
  {:short [77 2 #(.putShort ^ByteBuffer %1 (short %2))]
   :int [78 4 #(.putInt ^ByteBuffer %1 (int %2))]
   :long [79 8 #(.putLong ^ByteBuffer %1 (long %2))]
   :float [85 4 #(.putFloat ^ByteBuffer %1 (float %2))]
   :double [86 8 #(.putDouble ^ByteBuffer %1 (double %2))]})

(defn- matrix!
  "A rectangular 2-D primitive array as RFC 8746 tag 40 over one typed array;
  anything else as an array of its rows."
  [out rows kind]
  (let [n (alength ^objects rows)
        cols (when (and (pos? n) (some? (aget ^objects rows 0))) (alength (aget ^objects rows 0)))
        rectangular (and cols (pos? cols)
                         (every? #(and (some? %) (= cols (alength %))) rows))]
    (if-not rectangular
      (do (head! out 4 n)
          (doseq [r rows] (emit! out r)))
      (let [[tag width put!] (element-writers kind)
            bb (.order (ByteBuffer/allocate (* width n cols)) ByteOrder/LITTLE_ENDIAN)]
        (doseq [r rows i (range cols)] (put! bb (aget r i)))
        (nest! 2)
        (head! out 6 40)
        (head! out 4 2)
        (head! out 4 2)
        (int! out n)
        (int! out cols)
        (typed! out tag (.array bb))))))

;; ## Values

(defn- tag-number!
  "`writeTagNumber`: a TaggedValue's tag, checked."
  [out tag]
  (cond
    (and (integer? tag) (not (long-sized? tag)))
    (do (when (or (neg? tag) (> (bit-length tag) 64))
          (throw (ex-info (str "boring: tag must be an unsigned 64-bit integer, got " tag)
                          {:type :boring/bad-tag-number})))
        (head! out 6 tag))
    (not (number? tag))
    (throw (ex-info (str "boring: tag must be an integer, got "
                         (if (nil? tag) "nil" (simple-name tag)))
                    {:type :boring/bad-tag-number}))
    (not (integer? tag))
    (throw (ex-info (str "boring: tag must be an integer, got " tag) {:type :boring/bad-tag-number}))
    (neg? tag)
    (throw (ex-info (str "boring: tag must be non-negative, got " tag)
                    {:type :boring/bad-tag-number :tag tag}))
    (#{25 256} tag)
    (throw (ex-info (str "boring: tag " tag " belongs to the stringref namespace, "
                         "which the encoder manages itself -- a caller-supplied "
                         (if (= 25 tag)
                           "reference cannot be numbered against a table it did not build"
                           "namespace would collide with the one being written")
                         ". Encode the value it stands for instead.")
                    {:type :boring/reserved-tag :tag tag}))
    :else (head! out 6 tag)))

(defn- simple! [out n]
  (cond
    (or (neg? n) (> n 255))
    (throw (ex-info (str "boring: simple value must be 0-255, got " n)
                    {:type :boring/bad-simple-value :value n}))
    (< n 24) (u8! out (+ 0xe0 n))
    (and (< n 32) (not *permit-reserved?*))
    (throw (ex-info (str "boring: RFC 8949 3.3 forbids encoding simple value " n
                         " (0xf8 followed by a byte < 0x20), and makes such sequences not "
                         "well-formed, so boring will not read the result back; set "
                         ":permit-reserved-simple-values to emit it anyway")
                    {:type :boring/reserved-simple-value :value n}))
    :else (do (u8! out 0xf8) (.write ^ByteArrayOutputStream out (int n)))))

(defn- require-default-comparator! [^clojure.lang.Sorted x what]
  (let [c (.comparator x)]
    (when (and (some? c) (not (identical? c default-comparator)))
      (throw (ex-info (str "boring: cannot encode a " what " with a custom comparator -- the"
                           " comparator is code, and rebuilding with `compare` would sort"
                           " differently. Convert to a plain map/set, or register a handler.")
                      {:type :boring/unsupported-type})))))

(defn- record-name [x]
  (or (get-in *registry* [:record-names (class x)])
      (data/record-type-name x)))

(defn- throwable! [out ^Throwable t]
  (let [ex-info? (instance? clojure.lang.ExceptionInfo t)]
    (frame-head! out (if ex-info? "clojure/ex-info" "java/throwable") 3)
    (head! out 4 3)
    (if ex-info?
      (do (text! out (or (.getMessage t) ""))
          (emit! out (ex-data t)))
      (do (text! out (.getName (class t)))
          (if-let [m (.getMessage t)] (text! out m) (u8! out 0xf6))))
    (let [cause (.getCause t)]
      (if (or (nil? cause) (identical? cause t)) (u8! out 0xf6) (emit! out cause)))))

(defn- list! [out v]
  (when (and *seqs* (seq? v))
    (frame-head! out "clojure/seq" 2))
  (if-let [ks (when (and *shapes?* (not *sorted?*)) (union-shape v))]
    (shaped-array! out (vec v) ks)
    (array! out (count v) v)))

(defn- fallback! [out v]
  (if (and *fallback* (not @*in-fallback*))
    (do (vreset! *in-fallback* true)
        (try (emit! out (invoke-handler ":encode-fallback" (class-name v) *fallback* v))
             (finally (vreset! *in-fallback* false))))
    (throw (ex-info (str "boring: no encoding for " (class-name v))
                    {:type :boring/unsupported-type :class (class-name v)}))))

(defn- colon-symbol
  "`Writer.colonSymbol`: a symbol whose text starts with ':' would read back as
  the keyword with the same spelling, so it is refused."
  [s]
  (err "unsupported-type"
       (str "boring: cannot encode the symbol " s " -- its text starts with"
            " ':', which tag 39 reserves for keywords, so it would decode as the"
            " keyword " s ". Such a symbol is not readable as a symbol in"
            " Clojure or EDN either; use a keyword or a string.")
       :class "clojure.lang.Symbol"))

(defn- reads-back?
  "`Writer.readsBack`: whether the printed text of a keyword or symbol reads
  back as it, split at the first slash."
  [x]
  (let [ns (namespace x) nm (name x)]
    (if ns
      (and (neg? (.indexOf ^String ns "/")) (not (and (= "" ns) (= "" nm))))
      (or (neg? (.indexOf ^String nm "/")) (= "/" nm)))))

(defn- ident-frame! [out marker x]
  (frame-head! out marker 3)
  (head! out 4 2)
  (if-let [ns (namespace x)] (text! out ns) (u8! out 0xf6))
  (text! out (name x)))

(defn- require-flags-from-source!
  "`Writer.requireFlagsFromSource`: tag 35 carries a pattern's source alone."
  [^java.util.regex.Pattern p]
  (when-not (or (zero? (.flags p))
                (= (.flags p) (try (.flags (re-pattern (.pattern p))) (catch Exception _ -1))))
    (throw (err "unsupported-type"
                (str "boring: cannot encode a pattern compiled with flags -- tag 35 carries"
                     " the source alone. Write them into the source, as in (?i)abc.")
                :class "java.util.regex.Pattern"))))

(defn- emit-body!
  "`writeValueInner`: one value, in the JVM's dispatch order."
  [^ByteArrayOutputStream out v]
  (let [c (class v)]
    (cond
      (nil? v) (u8! out 0xf6)
      (long-sized? v) (int! out v)
      (string? v) (text! out v)
      (keyword? v) (if (reads-back? v)
                     (do (head! out 6 39) (text! out (str v)))
                     (ident-frame! out "clojure/keyword" v))
      (instance? Double v) (double! out v)
      (boolean? v) (u8! out (if v 0xf5 0xf4))
      (instance? Float v) (float! out v)
      (symbol? v) (let [s (str v)]
                    (when (and (pos? (count s)) (= \: (.charAt s 0)))
                      (throw (colon-symbol s)))
                    (if (reads-back? v)
                      (do (head! out 6 39) (text! out s))
                      (ident-frame! out "clojure/symbol" v)))
      (= c byte-array-class) (bytes! out v)
      :else
      (if-let [{:keys [tag writer]} (get-in *registry* [:writers c])]
        (do (head! out 6 tag)
            (emit! out (invoke-handler "tag writer" tag writer v)))
        (cond
          (integer? v) (big-integer! out v)
          (decimal? v) (let [m (.unscaledValue ^BigDecimal v)]
                         (nest! 2)
                         (head! out 6 4)
                         (head! out 4 2)
                         (int! out (- (long (.scale ^BigDecimal v))))
                         (cond (< (bit-length m) 63) (int! out m)
                               (neg? m) (bignum-tagged! out 3 (-' -1 m))
                               :else (bignum-tagged! out 2 m)))
          (ratio? v) (do (nest! 2)
                         (head! out 6 30)
                         (head! out 4 2)
                         (compact-integer! out (numerator v))
                         (compact-integer! out (denominator v)))
          (= c long-array-class) (typed! out 79 (le-bytes v 8 #(.putLong ^ByteBuffer %1 (long %2))))
          (= c double-array-class) (typed! out 86 (le-bytes v 8 #(.putDouble ^ByteBuffer %1 (double %2))))
          (contains? matrix-classes c) (matrix! out v (matrix-classes c))
          (= c int-array-class) (typed! out 78 (le-bytes v 4 #(.putInt ^ByteBuffer %1 (int %2))))
          (= c float-array-class) (typed! out 85 (le-bytes v 4 #(.putFloat ^ByteBuffer %1 (float %2))))
          (= c short-array-class) (typed! out 77 (le-bytes v 2 #(.putShort ^ByteBuffer %1 (short %2))))
          (uuid? v) (let [buf (ByteBuffer/allocate 16)]
                      (.putLong buf (.getMostSignificantBits ^UUID v))
                      (.putLong buf (.getLeastSignificantBits ^UUID v))
                      (typed! out 37 (.array buf)))
          (instance? Instant v) (if *instants*
                                  (do (frame-head! out "java/instant" 3)
                                      (head! out 4 2)
                                      (int! out (.getEpochSecond ^Instant v))
                                      (int! out (.getNano ^Instant v)))
                                  (instant! out v))
          (instance? java.sql.Date v)
          (let [s (rfc3339 (str (.toLocalDate ^java.sql.Date v)) 1004)]
            (tagged-text! out 1004 s))
          (instance? Date v) (instant! out (Instant/ofEpochMilli (.getTime ^Date v)))
          (instance? Duration v) (let [nanos (.getNano ^Duration v)]
                                   (nest! 1)
                                   (head! out 6 1002)
                                   (head! out 5 (if (zero? nanos) 1 2))
                                   (int! out 1)
                                   (int! out (.getSeconds ^Duration v))
                                   (when-not (zero? nanos)
                                     (int! out -9)
                                     (int! out nanos)))
          (instance? LocalDate v) (let [s (rfc3339 (str v) 1004)]
                                    (tagged-text! out 1004 s))
          (instance? java.net.URI v) (tagged-text! out 32 (str v))
          (instance? java.util.regex.Pattern v) (do (require-flags-from-source! v) (tagged-text! out 35 (str v)))
          (char? v) (do (frame-head! out "clojure/char" 2) (text! out (str v)))
          (instance? Throwable v) (throwable! out v)
          (= c boolean-array-class) (do (frame-head! out "java/boolean-array" 2)
                                        (head! out 4 (alength ^booleans v))
                                        (doseq [b v] (u8! out (if b 0xf5 0xf4))))
          (= c char-array-class) (do (frame-head! out "java/char-array" 2)
                                     (text! out (String. ^chars v)))
          (= c string-array-class) (do (frame-head! out "java/string-array" 3)
                                       (head! out 4 (alength ^objects v))
                                       (doseq [s v] (if (nil? s) (u8! out 0xf6) (text! out s))))
          (= c object-array-class) (do (frame-head! out "java/object-array" 2)
                                       (head! out 4 (alength ^objects v))
                                       (doseq [x v] (emit! out x)))
          (instance? Period v) (do (frame-head! out "java/period" 2) (text! out (str v)))
          (instance? clojure.lang.PersistentTreeMap v)
          (do (require-default-comparator! v "sorted-map")
              (frame-head! out "clojure/sorted-map" 2)
              (map-value! out v))
          (instance? clojure.lang.PersistentTreeSet v)
          (do (require-default-comparator! v "sorted-set")
              (frame-head! out "clojure/sorted-set" 2)
              (array! out (count v) v))
          (instance? clojure.lang.PersistentQueue v)
          (do (frame-head! out "clojure/queue" 2)
              (array! out (count v) v))
          (data/simple-value? v) (simple! out (long (:n v)))
          (data/tagged-value? v) (do (tag-number! out (:tag v)) (emit! out (:value v)))
          (tagged-literal? v) (record-frame! out (str (:tag v)) (:form v))
          (data/unknown-record? v) (record-frame! out (data/record-type v) (data/record-fields v))
          (record? v) (record-frame! out (record-name v) v)
          (sorted? v) (do (require-default-comparator! v "sorted collection")
                          (if (map? v) (map-value! out v) (set-value! out v)))
          (or (map? v) (instance? java.util.Map v)) (map-value! out v)
          (or (set? v) (instance? java.util.Set v)) (set-value! out v)
          (or (sequential? v) (instance? java.util.List v)) (list! out v)
          (instance? java.util.Collection v) (array! out (count v) v)
          :else (fallback! out v))))))

(defn- emit-checked! [out v]
  (let [outer @*depth*]
    (nest! 1)
    (emit-body! out v)
    (vreset! *depth* outer)))

(defn- emit!
  "`writeValue`: metadata wraps the value it belongs to without nesting it."
  [out v]
  (if-let [m (when *incl-metadata?* (not-empty (meta v)))]
    (let [outer @*depth*]
      (frame-head! out "clojure/with-meta" 3)
      (head! out 4 2)
      (emit! out m)
      (emit-checked! out v)
      (vreset! *depth* outer))
    (emit-checked! out v)))

(defn- write-root
  "Bytes of `v`, inside a text-reference namespace when `refs?`."
  ^bytes [v refs?]
  (let [out (ByteArrayOutputStream.)]
    (binding [*depth* (volatile! 0) *in-fallback* (volatile! false)]
      (if refs?
        (do (head! out 6 256)
            (nest! 1)
            (binding [*symbols* (volatile! {:table {} :used #{} :next-index 0})] (emit! out v)))
        (emit! out v)))
    (.toByteArray out)))

(defn encode
  "Bytes of `v` under the bound writer options, without text references."
  ^bytes [v]
  (write-root v false))

(defn- with-options*
  "Call `f` with the writer options of the resolved `opts` bound."
  [opts f]
  (binding [*registry* (:registry opts)
            *seqs* (boolean (:seqs opts))
            *instants* (boolean (:instants opts))
            *incl-metadata?* (boolean (get opts :incl-metadata? true))
            *sorted?* (boolean (:canonical opts))
            *length-first?* (= :rfc7049 (:canonical-order opts))
            *shortest?* (= :shortest (:float-policy opts))
            *shapes?* (boolean (:shapes opts))
            *permit-reserved?* (boolean (:permit-reserved-simple-values opts))
            *max-depth* (get opts :max-depth 1024)
            *fallback* (:encode-fallback opts)]
    (f)))

(defn encode-value
  "Bytes of `v` under `opts`, options already resolved against their profile;
  `:encode-fallback` is a function or nil."
  ^bytes [v opts]
  (with-options* opts #(write-root v (boolean (:stringref opts)))))

;; ## Reader

(defn- min-len-for-index [idx]
  (cond (< idx 24) 3 (< idx 256) 4 (< idx 65536) 5 :else 7))

(def ^:private rfc3339-instant
  #"\d{4}-\d{2}-\d{2}[Tt](?:[01]\d|2[0-3]):[0-5]\d:(?:[0-5]\d|60)(?:\.\d{1,9})?(?:[Zz]|[+-](?:(?:0\d|1[0-7]):[0-5]\d|18:00))")

(def ^:private rfc3339-date #"\d{4}-\d{2}-\d{2}")

(defn- parse-instant
  "Instant/parse of an RFC 3339 date-time, which may carry an offset and a
  lower-case `t` or `z`."
  ^Instant [^String s]
  (Instant/parse (.toUpperCase s)))

(defn- seconds-colon
  "The index of the second colon when `:60` follows it -- a leap second."
  [^String v]
  (let [i (.indexOf v ":")]
    (when (>= i 0)
      (let [j (.indexOf v ":" (int (inc i)))]
        (when (and (>= j 0) (< (+ j 2) (count v))
                   (= \6 (.charAt v (inc j))) (= \0 (.charAt v (+ j 2))))
          j)))))

(defn- parses-as-instant? [v]
  (try (parse-instant v) true (catch Exception _ false)))

(def ^:private min-epoch-second -31557014167219200)
(def ^:private max-epoch-second 31556889864403199)

(defn- content-error [tag msg] (err "bad-tag-content" msg :tag tag))

(defn- string-content ^String [o tag]
  (when-not (string? o)
    (throw (content-error tag (str "boring: tag " tag " content must be a text string, got "
                                   (class-name o)))))
  o)

(defn- list-content [o tag size]
  (when-not (and (or (vector? o) (instance? java.util.List o)) (= size (count o)))
    (throw (content-error tag (str "boring: tag " tag " content must be a " size "-element array"))))
  (vec o))

(defn- integer-content [o tag]
  (when-not (integer? o)
    (throw (content-error tag (str "boring: tag " tag " content must be an integer, got "
                                   (class-name o)))))
  o)

(defn- seqable-content [argument name]
  (when-not (or (nil? argument) (vector? argument) (set? argument)
                (instance? java.util.List argument) (instance? java.util.Set argument))
    (throw (content-error 27 (str "boring: " name " must wrap an array, got " (simple-name argument)))))
  argument)

(defn- list-marker-content [argument name]
  (let [c (seqable-content argument name)]
    (when-not (or (vector? c) (instance? java.util.List c))
      (throw (content-error 27 (str "boring: " name " must wrap a list, got "
                                    (if (nil? c) "nil" (simple-name c))))))
    c))

(defn- probe-key
  "A key as the JVM's duplicate check compares it: arrays by content."
  [k]
  (if (and (some? k) (.isArray (class k)))
    [::array (class k) (vec (map probe-key k))]
    k))

(defn- duplicate
  "`[x]` for the first of `xs` equal to an earlier one, else nil."
  [xs]
  (let [r (reduce (fn [seen x]
                    (let [p (probe-key x)]
                      (if (contains? seen p) (reduced [x]) (conj seen p))))
                  #{} xs)]
    (when (vector? r) r)))

(defn- all-kept
  "`kept`, refused when `check?` and it holds fewer entries than `from`."
  [kept from check? type message]
  (when (and check? (not= (count kept) (count from)))
    (throw (err type message)))
  kept)

(defn- build-map [kvs check?]
  (let [ks (take-nth 2 kvs)]
    (when check?
      (when-let [[dup] (duplicate ks)]
        (throw (err "duplicate-map-key" (str "boring: duplicate map key: " (pr-str dup)) :key dup))))
    ;; The JVM's shapes: up to eight pairs an array map in wire order, more a
    ;; hash map. Built explicitly, because Jolt's `assoc` keeps an array map
    ;; past eight entries, and then the map would iterate -- and re-encode --
    ;; in wire order where the JVM's iterates in hash order.
    (if (<= (count ks) 8)
      (loop [kvs (seq kvs) m {}]
        (if kvs
          (recur (nnext kvs) (assoc m (first kvs) (second kvs)))
          m))
      (apply hash-map kvs))))

(defn- typed-array
  "RFC 8746 tag `tag` over the byte string `b`, as the JVM's Reader builds it."
  [tag ^bytes b width]
  (let [n (quot (alength b) width)
        le (.order (ByteBuffer/wrap b) ByteOrder/LITTLE_ENDIAN)
        be (.order (ByteBuffer/wrap b) ByteOrder/BIG_ENDIAN)
        fill (fn [a get] (dotimes [i n] (aset a i (get i))) a)]
    (case (long tag)
      77 (fill (short-array n) #(.getShort le (int (* 2 %))))
      78 (fill (int-array n) #(.getInt le (int (* 4 %))))
      79 (fill (long-array n) #(.getLong le (int (* 8 %))))
      85 (fill (float-array n) #(.getFloat le (int (* 4 %))))
      86 (fill (double-array n) #(.getDouble le (int (* 8 %))))
      (64 68) (fill (short-array n) #(short (bit-and 255 (aget b %))))
      72 (fill (short-array n) #(short (aget b %)))
      65 (fill (int-array n) #(bit-and 0xffff (.getShort be (int (* 2 %)))))
      69 (fill (int-array n) #(bit-and 0xffff (.getShort le (int (* 2 %)))))
      73 (fill (short-array n) #(.getShort be (int (* 2 %))))
      66 (fill (long-array n) #(bit-and 0xffffffff (.getInt be (int (* 4 %)))))
      70 (fill (long-array n) #(bit-and 0xffffffff (.getInt le (int (* 4 %)))))
      74 (fill (int-array n) #(.getInt be (int (* 4 %))))
      (67 71) (let [bb (if (= tag 67) be le)
                    us (mapv #(.getLong ^ByteBuffer bb (int (* 8 %))) (range n))]
                (if (every? #(not (neg? %)) us)
                  (long-array us)
                  (mapv #(if (neg? %) (+' 18446744073709551616N %) %) us)))
      75 (fill (long-array n) #(.getLong be (int (* 8 %))))
      80 (fill (float-array n) #(half->float (bit-and 0xffff (.getShort be (int (* 2 %))))))
      84 (fill (float-array n) #(half->float (bit-and 0xffff (.getShort le (int (* 2 %))))))
      81 (fill (float-array n) #(.getFloat be (int (* 4 %))))
      82 (fill (double-array n) #(.getDouble be (int (* 8 %)))))))

(def ^:private element-types
  "The primitive arrays a typed-array tag decodes to, by their element type."
  {short-array-class Short/TYPE int-array-class Integer/TYPE long-array-class Long/TYPE
   float-array-class Float/TYPE double-array-class Double/TYPE})

(def ^:private typed-widths
  {64 1 68 1 72 1 65 2 69 2 73 2 66 4 70 4 74 4 67 8 71 8 75 8
   80 2 84 2 81 4 82 8 77 2 78 4 79 8 85 4 86 8})

(def ^:private reserved-record-names
  #{"clojure/sorted-map" "clojure/sorted-set" "clojure/with-meta" "clojure/char"
    "clojure/ex-info" "clojure/queue" "clojure/seq" "java/throwable"
    "java/boolean-array" "java/char-array" "java/string-array"
    "java/object-array" "java/period" "java/instant" "clojure/keyword" "clojure/symbol"})

(defn- record-constructor
  "`map->Name` for a wire name `ns/Name` whose namespace is loaded, as the
  JVM's `:auto-construct-records?` finds a loaded record class."
  [^String name]
  (let [i (.lastIndexOf name "/")]
    (when (pos? i)
      (when-let [the-ns (find-ns (symbol (subs name 0 i)))]
        (when-let [v (ns-resolve the-ns (symbol (str "map->" (subs name (inc i)))))]
          @v)))))

(defn- validate-utf8! [^bytes bs start n]
  (let [end (+ start n)
        b #(bit-and 255 (aget bs %))]
    (loop [i start]
      (when (< i end)
        (let [c (b i)]
          (if (< c 0x80)
            (recur (inc i))
            (let [[len cp min] (cond (= (bit-and c 0xe0) 0xc0) [2 (bit-and c 0x1f) 0x80]
                                     (= (bit-and c 0xf0) 0xe0) [3 (bit-and c 0x0f) 0x800]
                                     (= (bit-and c 0xf8) 0xf0) [4 (bit-and c 0x07) 0x10000]
                                     :else (throw (err "invalid-utf8"
                                                       (str "boring: invalid UTF-8 lead byte 0x"
                                                            (Integer/toHexString c) " at offset " (- i start))
                                                       :offset (- i start))))]
              (when (> (+ i len) end)
                (throw (err "invalid-utf8" (str "boring: truncated UTF-8 sequence at offset " (- i start))
                            :offset (- i start))))
              (let [cp (reduce (fn [cp j]
                                 (let [d (b (+ i j))]
                                   (when-not (= 0x80 (bit-and d 0xc0))
                                     (throw (err "invalid-utf8"
                                                 (str "boring: invalid UTF-8 continuation byte at offset "
                                                      (+ i j (- start)))
                                                 :offset (+ i j (- start)))))
                                   (bit-or (bit-shift-left cp 6) (bit-and d 0x3f))))
                               cp (range 1 len))]
                (cond
                  (< cp min) (throw (err "invalid-utf8" (str "boring: overlong UTF-8 encoding of U+"
                                                             (Integer/toHexString cp))
                                         :offset (- i start)))
                  (<= 0xd800 cp 0xdfff) (throw (err "invalid-utf8" (str "boring: UTF-8 encodes a surrogate U+"
                                                                        (Integer/toHexString cp))
                                                    :offset (- i start)))
                  (> cp 0x10ffff) (throw (err "invalid-utf8" (str "boring: UTF-8 codepoint out of range U+"
                                                                  (Integer/toHexString cp))
                                              :offset (- i start))))
                (recur (+ i len))))))))))

(defn- reader-options
  "The decode options, resolved once, with the JVM's defaults."
  [opts]
  {:tolerate (boolean (get opts :tolerate-unknown-tags true))
   :on-unknown (get opts :on-unknown-record :fallback)
   :instant-type (get opts :instant-type :date)
   :sql-date? (= :sql-date (get opts :date-type :local-date))
   :max-depth (get opts :max-depth 1024)
   :max-items (get opts :max-items 0)
   :validate? (boolean (get opts :validate-utf8 true))
   :check-dups? (boolean (get opts :check-duplicate-keys true))
   :auto-records? (boolean (get opts :auto-construct-records? false))
   :registry (or (:registry opts) *registry*)})

(def ^:private break (Object.))

(defn decode-item
  "Decode the single CBOR item that starts at `start` in `bs`, reading no
  further than `size`. Returns `[value end]`, where `end` is the offset just
  past the item. Bytes after `end` are left for the caller: this is the step
  `decode-seq` repeats.

  Each call opens a fresh text-reference namespace and item budget, as each
  top-level item of a sequence does on the JVM."
  [^bytes bs start size opts]
  (let [{:keys [tolerate on-unknown instant-type sql-date? max-depth max-items
                validate? check-dups? auto-records? registry]} (reader-options opts)
        readers (:readers registry)
        records (:records registry)
        pos (volatile! start)
        depth (volatile! 0)
        items (volatile! 0)
        ;; nil outside tag 256; inside, the strings and byte strings seen.
        refs (volatile! nil)
        idents (volatile! {})
        truncated #(err "truncated-input" "boring: input ended mid-value (truncated or malformed)")]
    (letfn [(remaining [] (- size @pos))
            (u8 []
              (when (>= @pos size) (throw (truncated)))
              (let [v (bit-and 255 (aget bs @pos))] (vswap! pos inc) v))
            (peek-byte [] (when (>= @pos size) (throw (truncated))) (bit-and 255 (aget bs @pos)))
            (raw [width]
              (loop [left width, bits 0]
                (if (zero? left) bits (recur (dec left) (+' (*' bits 256) (u8))))))
            (raw-bits [width]
              (loop [left width, bits 0]
                (if (zero? left) bits (recur (dec left) (bit-or (bit-shift-left bits 8) (u8))))))
            (arg [info]
              (cond (< info 24) info
                    (= info 24) (raw 1) (= info 25) (raw 2) (= info 26) (raw 4) (= info 27) (raw 8)
                    :else (throw (err "reserved-info" (str "boring: reserved additional-info " info)
                                      :info info))))
            (check-count [n min-each]
              (when (or (neg? n) (> n Integer/MAX_VALUE))
                (throw (err "bad-count" (str "boring: count out of range: " n) :count n)))
              (when (> (* n min-each) (remaining))
                (throw (err "bad-count" (str "boring: declared count " n " needs at least " (* n min-each)
                                             " bytes but only " (remaining) " remain")
                            :count n :remaining (remaining))))
              n)
            (count-items! [n]
              (when (and (pos? max-items) (> (vswap! items + n) max-items))
                (throw (err "max-items-exceeded" (str "boring: decoded more than " max-items " items")
                            :max-items max-items))))
            (enter! []
              (when (> (inc @depth) max-depth)
                (throw (err "max-depth-exceeded" (str "boring: nesting deeper than maxDepth (" max-depth ")")
                            :max-depth max-depth)))
              (vswap! depth inc))
            (exit! [] (vswap! depth dec))
            (sr-put! [x n]
              (when (and @refs (>= n (min-len-for-index (count @refs))))
                (vswap! refs conj x)))
            (sr-index [idx]
              (when-not @refs
                (throw (err "bad-stringref" "boring: stringref outside any tag-256 namespace" :index idx)))
              (when (or (neg? idx) (>= idx (count @refs)))
                (throw (err "bad-stringref" (str "boring: stringref " idx " but only " (count @refs)
                                                 " strings have been seen")
                            :index idx :count (count @refs))))
              idx)
            (sr-arg []
              (let [h (u8)]
                (when-not (zero? (bit-shift-right h 5))
                  (throw (content-error 25 (str "boring: tag 25 content must be an unsigned integer, got major "
                                                (bit-shift-right h 5)))))
                (arg (bit-and h 31))))
            (intern-ident [^String s]
              (let [kw? (and (pos? (count s)) (= \: (.charAt s 0)))
                    start (if kw? 1 0)
                    ;; Split at the first slash: Jolt's one-argument `symbol`
                    ;; does not take an empty namespace.
                    i (.indexOf s "/")
                    [ns nm] (if (or (neg? i) (= (count s) (inc start)))
                              [nil (subs s start)]
                              [(subs s start i) (subs s (inc i))])]
                ((if kw? keyword symbol) ns nm)))
            (ident-at [idx]
              (let [s (nth @refs idx)]
                (when-not (string? s)
                  (throw (content-error 39 (str "boring: tag 39 references stringref " idx
                                                ", which holds a byte string, not text"))))
                (or (get @idents idx)
                    (let [made (intern-ident s)] (vswap! idents assoc idx made) made))))
            (text-at [n]
              (let [p @pos
                    _ (when validate? (validate-utf8! bs p n))
                    s (String. ^bytes (java.util.Arrays/copyOfRange bs (int p) (int (+ p n))) "UTF-8")]
                (vswap! pos + n)
                s))
            (read []
              (count-items! 1)
              (if (and (< (+ @pos 4) size)
                       (= 0xd8 (bit-and 255 (aget bs @pos)))
                       (= 0x27 (bit-and 255 (aget bs (+ @pos 1))))
                       (= 0xd8 (bit-and 255 (aget bs (+ @pos 2))))
                       (= 0x19 (bit-and 255 (aget bs (+ @pos 3))))
                       (< (bit-and 255 (aget bs (+ @pos 4))) 24)
                       (nil? (get readers 39)))
                ;; The JVM's identifier fast path: a keyword or symbol by
                ;; reference, which takes no nesting level.
                (let [idx (bit-and 255 (aget bs (+ @pos 4)))]
                  (vswap! pos + 5)
                  (ident-at (sr-index idx)))
                (read-general)))
            (read-or-break []
              (if (and (< @pos size) (= 0xff (bit-and 255 (aget bs @pos))))
                (do (vswap! pos inc) break)
                (read)))
            (read-chunk [major]
              (let [h (peek-byte)]
                (cond
                  (= h 0xff) (do (vswap! pos inc) break)
                  (not= major (bit-shift-right h 5))
                  (throw (err "bad-indefinite-chunk"
                              (str "boring: indefinite-length item of major " major
                                   " contains a chunk of major " (bit-shift-right h 5))))
                  (= 31 (bit-and h 31))
                  (throw (err "bad-indefinite-chunk" "boring: indefinite-length chunks must have a definite length"))
                  :else (read))))
            (read-general []
              (let [h (u8) major (bit-shift-right h 5) info (bit-and h 31)]
                (case (long major)
                  0 (arg info)
                  1 (-' -1 (arg info))
                  2 (if (= info 31)
                      (let [o (ByteArrayOutputStream.)]
                        (loop [] (let [c (read-chunk 2)]
                                   (when-not (identical? c break)
                                     (.write o ^bytes c 0 (alength ^bytes c))
                                     (recur))))
                        (.toByteArray o))
                      (let [n (check-count (arg info) 1)
                            b (java.util.Arrays/copyOfRange bs (int @pos) (int (+ @pos n)))]
                        (vswap! pos + n)
                        (sr-put! b n)
                        b))
                  3 (if (= info 31)
                      (let [sb (StringBuilder.)]
                        (loop [] (let [c (read-chunk 3)]
                                   (when-not (identical? c break)
                                     (.append sb ^String c)
                                     (recur))))
                        (str sb))
                      (let [n (check-count (arg info) 1)
                            s (text-at n)]
                        (sr-put! s n)
                        s))
                  4 (if (= info 31)
                      (do (enter!)
                          (let [v (loop [acc (transient [])]
                                    (let [x (read-or-break)]
                                      (if (identical? x break) (persistent! acc) (recur (conj! acc x)))))]
                            (exit!) v))
                      (let [n (check-count (arg info) 1)]
                        (if (zero? n)
                          []
                          (do (enter!)
                              (let [v (loop [i 0 acc (transient [])]
                                        (if (< i n) (recur (inc i) (conj! acc (read))) (persistent! acc)))]
                                (exit!) v)))))
                  5 (if (= info 31)
                      (do (enter!)
                          (let [kvs (loop [acc []]
                                      (let [k (read-or-break)]
                                        (if (identical? k break) acc (recur (conj acc k (read))))))]
                            (exit!)
                            (build-map kvs check-dups?)))
                      (let [n (check-count (arg info) 2)]
                        (enter!)
                        (let [kvs (loop [i 0 acc []]
                                    (if (< i n) (recur (inc i) (conj acc (read) (read))) acc))]
                          (exit!)
                          (build-map kvs check-dups?))))
                  6 (let [t (arg info)]
                      (enter!)
                      (let [v (read-tagged t)] (exit!) v))
                  7 (case (long info)
                      20 false 21 true 22 nil 23 data/undefined
                      24 (let [sv (u8)]
                           (when (< sv 32)
                             (throw (err "malformed-simple-value"
                                         (str "boring: two-byte simple value 0x" (Integer/toHexString sv)
                                              " is not well-formed (RFC 8949 3.3 reserves f8 00..f8 1f)")
                                         :value sv)))
                           (data/simple-value sv))
                      25 (half->float (raw-bits 2))
                      26 (Float/intBitsToFloat (unchecked-int (raw-bits 4)))
                      27 (Double/longBitsToDouble (raw-bits 8))
                      31 (throw (err "unexpected-break" "boring: break code outside an indefinite-length item"))
                      (if (< info 20)
                        (data/simple-value info)
                        (throw (err "reserved-simple-value" (str "boring: reserved simple value " info)
                                    :value info)))))))
            (instant-of [^Instant t tag]
              (try
                (case instant-type
                  :instant t
                  :date (Date. (.toEpochMilli t))
                  (instant-type (.toEpochMilli t)))
                (catch ArithmeticException _
                  (throw (content-error tag (str "boring: tag " tag " instant does not fit a java.util.Date: " t))))))
            (epoch-millis-fit? [^Instant t]
              (let [s (.getEpochSecond t)]
                (<= -9223372036854775 s 9223372036854775)))
            (as-instant [^Instant t tag]
              (if (or (= :instant instant-type) (epoch-millis-fit? t))
                (instant-of t tag)
                (throw (content-error tag (str "boring: tag " tag " instant does not fit a java.util.Date: " t)))))
            (unknown-tag [tag]
              (if-let [h (get readers tag)]
                (invoke-handler "tag reader" tag h (read))
                (if tolerate
                  (data/tagged-value tag (read))
                  (throw (err "unregistered-tag" (str "boring: unregistered tag " tag) :tag tag)))))
            (read-typed-array [tag width]
              (let [h (u8)]
                (when-not (= 2 (bit-shift-right h 5))
                  (throw (err "bad-tag-content" (str "boring: typed-array tag " tag " must wrap a byte string"))))
                (when (= 31 (bit-and h 31))
                  (throw (err "bad-tag-content" (str "boring: typed-array tag " tag
                                                     " must wrap a definite-length byte string"))))
                (let [n (check-count (arg (bit-and h 31)) 1)]
                  (when-not (zero? (rem n width))
                    (throw (err "bad-tag-content" (str "boring: typed-array tag " tag
                                                       " payload is not a multiple of " width))))
                  (let [b (java.util.Arrays/copyOfRange bs (int @pos) (int (+ @pos n)))]
                    (vswap! pos + n)
                    (sr-put! b n)
                    (let [a (typed-array tag b width)]
                      (when (vector? a) (count-items! (count a)))
                      a)))))
            (array-head [what tag]
              (let [h (u8)]
                (when-not (= 4 (bit-shift-right h 5))
                  (throw (content-error tag what)))
                (check-count (arg (bit-and h 31)) 1)))
            (read-shaped []
              (let [outer (u8)]
                (when-not (and (= 4 (bit-shift-right outer 5)) (= 2 (check-count (arg (bit-and outer 31)) 1)))
                  (throw (content-error 39649 "boring: shaped array must wrap [keys rows]"))))
              (let [n (array-head "boring: shaped array keys must be an array" 39649)]
                (when (zero? n)
                  (throw (content-error 39649 "boring: shaped array needs at least one key")))
                (let [ks (vec (repeatedly n read))]
                  (when-let [[dup] (duplicate ks)]
                    (throw (err "bad-tag-content" (str "boring: shaped array has a duplicate key: " (pr-str dup))
                                :tag 39649 :key dup)))
                  (let [rows (array-head "boring: shaped array rows must be an array" 39649)]
                    (loop [r 0 acc (transient [])]
                      (if (= r rows)
                        (persistent! acc)
                        (let [vn (array-head "boring: shaped array row must be an array" 39649)]
                          (when (> vn n)
                            (throw (content-error 39649 (str "boring: shaped array row has " vn
                                                             " values but the shape has " n " keys"))))
                          (let [kvs (loop [i 0 kvs []]
                                      (if (= i vn)
                                        kvs
                                        (let [v (read)]
                                          (recur (inc i) (if (identical? v data/undefined) kvs (conj kvs (nth ks i) v))))))]
                            (recur (inc r) (conj! acc (build-map kvs check-dups?)))))))))))
            (read-set []
              (let [save @pos h (u8)]
                (when-not (= 4 (bit-shift-right h 5))
                  (throw (content-error 258 (str "boring: tag 258 must wrap an array, got major "
                                                 (bit-shift-right h 5)))))
                (let [xs (if (= 31 (bit-and h 31))
                           (do (vreset! pos save)
                               (let [c (read)]
                                 (when-not (vector? c)
                                   (throw (content-error 258 "boring: tag 258 must wrap an array")))
                                 c))
                           (let [n (check-count (arg (bit-and h 31)) 1)]
                             (vec (repeatedly n read))))
                      n (count xs)]
                  (when (and check-dups? (> n 1))
                    (when-let [[dup] (duplicate xs)]
                      (throw (err "duplicate-set-element" (str "boring: duplicate tag 258 element: " (pr-str dup))
                                  :key dup))))
                  (let [s (set xs)]
                    (when (and check-dups? (not= (count s) n))
                      (throw (err "duplicate-set-element"
                                  (str "boring: tag 258 declared " n " elements but " (count s) " are distinct")
                                  :declared n)))
                    s))))
            (read-ident []
              (let [save @pos h (u8)]
                (if (and (= 6 (bit-shift-right h 5)) (= 25 (arg (bit-and h 31))))
                  (ident-at (sr-index (sr-arg)))
                  (do (vreset! pos save)
                      (let [th (u8)]
                        (if (or (not= 3 (bit-shift-right th 5)) (= 31 (bit-and th 31)))
                          (do (vreset! pos save)
                              (let [v (read)]
                                (if (string? v) (intern-ident v) (data/tagged-value 39 v))))
                          (let [n (check-count (arg (bit-and th 31)) 1)
                                s (text-at n)
                                ident (intern-ident s)]
                            (when (and @refs (>= n (min-len-for-index (count @refs))))
                              (vswap! idents assoc (count @refs) ident)
                              (vswap! refs conj s))
                            ident)))))))
            (read-duration []
              (let [m (read)]
                (when-not (map? m)
                  (throw (content-error 1002 "boring: tag 1002 must wrap a map")))
                (let [sec (get m 1)
                      [frac-scale nano]
                      (reduce (fn [[scale :as acc] k]
                                (let [kb (when (integer? k) k)]
                                  (cond
                                    (not (number? k)) acc
                                    (and kb (> (bit-length kb) 63) (neg? kb)) acc
                                    (or (nil? kb) (> (bit-length kb) 63))
                                    (throw (content-error 1002 (str "boring: tag 1002 has unknown critical key " k)))
                                    (#{4 5} kb)
                                    (throw (content-error 1002 (str "boring: tag 1002 base key " kb
                                                                    " (decimal fraction / bigfloat) is not a form boring represents")))
                                    (and (>= kb 0) (not= kb 1))
                                    (throw (content-error 1002 (str "boring: tag 1002 has unknown critical key " kb)))
                                    (#{-3 -6 -9 -12 -15 -18} kb)
                                    (do (when scale
                                          (throw (content-error 1002 "boring: tag 1002 has more than one decimally scaled fraction key")))
                                        [(- kb) (get m k)])
                                    :else acc)))
                              [nil nil] (keys m))]
                  (when (nil? sec)
                    (throw (content-error 1002 "boring: tag 1002 has no base value (key 1)")))
                  (when-not (number? sec)
                    (throw (content-error 1002 "boring: tag 1002 base value must be a number")))
                  (let [frac-base? (or (instance? Double sec) (instance? Float sec))
                        sec (if (or frac-base? (long-sized? sec))
                              sec
                              (do (when-not (integer? sec)
                                    (throw (content-error 1002 "boring: tag 1002 base value is not an integer")))
                                  (when (>= (bit-length sec) 64)
                                    (throw (content-error 1002 (str "boring: tag 1002 base value " sec
                                                                    " does not fit a java.time.Duration"))))
                                  (long sec)))]
                    (cond
                      (and (nil? frac-scale) (not frac-base?)) (Duration/ofSeconds (long sec))
                      (nil? frac-scale)
                      (let [d (double sec)]
                        (when (or (Double/isNaN d) (Double/isInfinite d))
                          (throw (content-error 1002 "boring: tag 1002 base value is not finite")))
                        (let [nanos (.movePointRight (BigDecimal/valueOf d) 9)
                              total (try (.toBigIntegerExact nanos)
                                         (catch ArithmeticException _
                                           (throw (content-error 1002 (str "boring: tag 1002 base value " d
                                                                           " is not representable to nanosecond precision")))))
                              total (bigint total)
                              q (quot total 1000000000) r (rem total 1000000000)]
                          (when (> (bit-length q) 63)
                            (throw (content-error 1002 (str "boring: tag 1002 base value " d
                                                            " does not fit a java.time.Duration"))))
                          (Duration/ofSeconds (long q) (long r))))
                      frac-base?
                      (throw (content-error 1002 "boring: tag 1002 base value must be an integer when a scaled fraction is present"))
                      :else
                      (do
                        (when-not (and (number? nano) (integer? nano))
                          (throw (content-error 1002 "boring: tag 1002 fraction must be an integer")))
                        (when (> (bit-length nano) 63)
                          (throw (content-error 1002 (str "boring: tag 1002 fraction " nano
                                                          " does not fit a java.time.Duration"))))
                        (when (neg? nano)
                          (throw (content-error 1002 (str "boring: tag 1002 fraction " nano " must be unsigned"))))
                        (let [nn (if (<= frac-scale 9)
                                   (let [mul (long (Math/pow 10 (- 9 frac-scale)))]
                                     (when (> nano (quot 999999999 mul))
                                       (throw (content-error 1002 (str "boring: tag 1002 fraction " nano "e-" frac-scale
                                                                       " is a second or more"))))
                                     (* nano mul))
                                   (let [div (long (Math/pow 10 (- frac-scale 9)))]
                                     (when-not (zero? (rem nano div))
                                       (throw (content-error 1002 (str "boring: tag 1002 fraction " nano "e-" frac-scale
                                                                       " is finer than the nanosecond a java.time.Duration holds"))))
                                     (let [nn (quot nano div)]
                                       (when (> nn 999999999)
                                         (throw (content-error 1002 (str "boring: tag 1002 fraction " nano "e-" frac-scale
                                                                         " is a second or more"))))
                                       nn)))]
                          (Duration/ofSeconds (long sec) (long nn)))))))))
            (read-multi-dim []
              (let [[dims flat] (list-content (read) 40 2)]
                (when-not (or (vector? dims) (instance? java.util.List dims))
                  (throw (content-error 40 "boring: tag 40 first element must be a dimensions array")))
                (when (empty? dims)
                  (throw (content-error 40 "boring: tag 40 dimensions array must not be empty")))
                (let [nd (count dims)]
                  (when (> (+ @depth nd) max-depth)
                    (throw (err "max-depth-exceeded" (str "boring: tag 40 with " nd " dimensions nests deeper than "
                                                          max-depth)
                                :tag 40 :depth nd)))
                  (let [shape (mapv (fn [d]
                                      (when-not (and (integer? d) (< (bit-length d) 32))
                                        (throw (content-error 40 "boring: tag 40 dimensions must be integers")))
                                      (when-not (pos? d)
                                        (throw (content-error 40 (str "boring: tag 40 dimension " d
                                                                      " is not an unsigned integer distinct from zero"))))
                                      d)
                                    dims)
                        total (reduce (fn [t d]
                                        (let [t (* t d)]
                                          (when (> t Integer/MAX_VALUE)
                                            (throw (content-error 40 (str "boring: tag 40 dimensions " dims
                                                                          " exceed the largest array this platform can build"))))
                                          t))
                                      1 shape)
                        flat (if (and (data/tagged-value? flat) (= 41 (:tag flat))) (:value flat) flat)
                        typed? (contains? element-types (class flat))
                        declared (cond typed? (alength flat)
                                       (or (vector? flat) (instance? java.util.List flat)) (count flat)
                                       :else (throw (content-error 40 (str "boring: tag 40 payload must be a CBOR array, a typed array or a "
                                                                           "homogeneous array, got "
                                                                           (if (nil? flat) "nil" (class-name flat))))))]
                    (when-not (= total declared)
                      (throw (content-error 40 (str "boring: tag 40 dimensions " dims
                                                    " do not match the " declared "-element payload"))))
                    (count-items! total)
                    (if (and (= nd 2) typed?)
                      (let [[rows cols] shape
                            out (make-array (element-types (class flat)) rows cols)]
                        (dotimes [r rows]
                          (let [row (aget ^objects out r)]
                            (dotimes [i cols] (aset row i (aget flat (+ (* r cols) i))))))
                        out)
                      (let [elems (vec flat)]
                        (first (reduce (fn [level len] (mapv vec (partition len level)))
                                       (mapv vec (partition (peek shape) elems))
                                       (reverse (pop shape))))))))))
            (read-frame []
              (let [arr (read)]
                (when-not (and (or (vector? arr) (instance? java.util.List arr)) (= 2 (count arr)))
                  (throw (err "bad-tag-content" "boring: tag 27 must wrap [type-name argument]")))
                (let [name (string-content (nth arr 0) 27)
                      argument (nth arr 1)
                      ctor (get records name)]
                  (cond
                    ctor (invoke-handler "record constructor" name ctor argument)
                    (contains? reserved-record-names name) (reserved-frame name argument)
                    :else
                    (or (when (and auto-records? (map? argument))
                          (when-let [mk (record-constructor name)]
                            (try (mk argument) (catch Exception _ nil))))
                        (cond
                          (= :error on-unknown)
                          (throw (err "unregistered-record" (str "boring: no record constructor registered for \""
                                                                 name "\" and :on-unknown-record is :error")
                                      :tag 27))
                          (and (some? on-unknown) (not= :fallback on-unknown)) (on-unknown name argument)
                          :else (data/frame-for name argument)))))))
            (reserved-frame [name argument]
              (case name
                "clojure/sorted-map"
                (do (when-not (map? argument)
                      (throw (err "bad-tag-content" "boring: clojure/sorted-map must wrap a map")))
                    (try (all-kept (reduce-kv assoc (sorted-map) argument) argument check-dups?
                                   "duplicate-map-key" "boring: clojure/sorted-map has a duplicate key")
                         (catch clojure.lang.ExceptionInfo e (throw e))
                         (catch Exception e
                           (throw (err "bad-tag-content" (str "boring: clojure/sorted-map keys are not mutually"
                                                              " comparable (" (ex-message e) ")"))))))
                "clojure/sorted-set"
                (let [c (seqable-content argument "clojure/sorted-set")]
                  (try (all-kept (apply sorted-set c) c check-dups?
                                 "duplicate-set-element" "boring: clojure/sorted-set has a duplicate element")
                       (catch clojure.lang.ExceptionInfo e (throw e))
                       (catch Exception e
                         (throw (err "bad-tag-content" (str "boring: clojure/sorted-set elements are not mutually"
                                                            " comparable (" (ex-message e) ")"))))))
                "clojure/with-meta"
                (let [[m v] (list-content argument 27 2)]
                  (when-not (map? m)
                    (throw (err "bad-tag-content" "boring: clojure/with-meta first element must be a map")))
                  (when-not (instance? clojure.lang.IObj v)
                    (throw (err "bad-tag-content" "boring: clojure/with-meta value cannot carry metadata")))
                  (with-meta v m))
                ("clojure/keyword" "clojure/symbol")
                (let [[ns nm] (list-content argument 27 2)]
                  ((if (= name "clojure/keyword") keyword symbol)
                   (when (some? ns) (string-content ns 27)) (string-content nm 27)))
                "clojure/char"
                (let [^String s (string-content argument 27)]
                  (when-not (= 1 (.codePointCount s 0 (.length s)))
                    (throw (err "bad-tag-content" "boring: clojure/char must wrap exactly one character")))
                  (let [cp (.codePointAt s 0)]
                    (when (> cp 0xffff)
                      (throw (err "bad-tag-content" "boring: clojure/char cannot hold a non-BMP codepoint")))
                    (char cp)))
                "clojure/ex-info"
                (let [[msg data cause] (list-content argument 27 3)]
                  (when-not (map? data)
                    (throw (content-error 27 "boring: clojure/ex-info data must be a map")))
                  (ex-info (if (nil? msg) "" (string-content msg 27)) data
                           (when (instance? Throwable cause) cause)))
                "java/throwable"
                (let [[cls msg cause] (list-content argument 27 3)]
                  (ex-info (if (nil? msg) "" (string-content msg 27))
                           {:boring/throwable-class (string-content cls 27)}
                           (when (instance? Throwable cause) cause)))
                "java/boolean-array"
                (let [l (list-marker-content argument "java/boolean-array")
                      a (boolean-array (count l))]
                  (dotimes [i (count l)]
                    (let [b (nth l i)]
                      (when-not (boolean? b)
                        (throw (content-error 27 "boring: java/boolean-array element is not a boolean")))
                      (aset a i (boolean b))))
                  a)
                "java/char-array" (.toCharArray (string-content argument 27))
                "java/string-array"
                (let [l (list-marker-content argument "java/string-array")]
                  (doseq [s l]
                    (when-not (or (nil? s) (string? s))
                      (throw (content-error 27 "boring: java/string-array element is not a string"))))
                  (into-array String l))
                "java/object-array" (object-array (list-marker-content argument "java/object-array"))
                "java/instant"
                (let [[s n :as l] (list-marker-content argument "java/instant")]
                  (when-not (and (= 2 (count l)) (int? s) (int? n) (<= 0 n 999999999)
                                 (<= -31557014167219200 s 31556889864403199))
                    (throw (content-error 27 "boring: java/instant must wrap [epoch-seconds nanos]")))
                  (if (fn? instant-type)
                    (instant-type (+ (* 1000 s) (quot n 1000000)))
                    (Instant/ofEpochSecond (long s) (long n))))
                "java/period"
                (let [s (string-content argument 27)
                      ;; java.time refuses a component past an int; Jolt's
                      ;; parser does not, so the bound is checked here.
                      _ (when-not (every? #(when-let [n (parse-long %)]
                                             (<= Integer/MIN_VALUE n Integer/MAX_VALUE))
                                          (re-seq #"[-+]?\d+" s))
                          (throw (content-error 27 (str "boring: java/period is not an ISO-8601 period: " s))))
                      p (try (Period/parse s)
                             (catch Exception _
                               (throw (content-error 27 (str "boring: java/period is not an ISO-8601 period: " s)))))]
                  (when-not (= s (str p))
                    (throw (content-error 27 (str "boring: java/period is not a canonical ISO-8601"
                                                  " period: " s " (canonically " p ")"))))
                  p)
                "clojure/seq" (or (seq (list-marker-content argument "clojure/seq")) ())
                "clojure/queue" (into clojure.lang.PersistentQueue/EMPTY
                                      (seqable-content argument "clojure/queue"))))
            (read-tagged [tag]
              (if-let [h (get readers tag)]
                (invoke-handler "tag reader" tag h (read))
                (if-not (<= 0 tag Integer/MAX_VALUE)
                  (unknown-tag tag)
                  (case (long tag)
                    256 (let [saved-refs @refs saved-idents @idents]
                          (vreset! refs []) (vreset! idents {})
                          (try (read)
                               (finally (vreset! refs saved-refs) (vreset! idents saved-idents))))
                    25 (nth @refs (sr-index (sr-arg)))
                    39 (read-ident)
                    258 (read-set)
                    (2 3) (let [b (read)]
                            (when-not (bytes? b)
                              (throw (err "bad-tag-content" (str "boring: bignum tag " tag " must wrap a byte string"))))
                            (let [m (reduce (fn [acc x] (+' (*' acc 256) (bit-and 255 x))) 0 b)]
                              (if (= tag 2) m (-' -1 m))))
                    0 (let [v (string-content (read) 0)]
                        (when-not (re-matches rfc3339-instant v)
                          (throw (err "bad-tag-content" (str "boring: tag 0 content is not a valid RFC 3339 instant: " v)
                                      :tag 0 :value v)))
                        (let [ls (seconds-colon v)]
                          (if (and ls (parses-as-instant? (str (subs v 0 (inc ls)) "59" (subs v (+ ls 3)))))
                            (data/tagged-value 0 v)
                            (let [t (try (parse-instant v)
                                         (catch Exception _
                                           (throw (err "bad-tag-content"
                                                       (str "boring: tag 0 content is not a valid RFC 3339 instant: " v)
                                                       :tag 0 :value v))))]
                              (as-instant t 0)))))
                    1 (let [v (read)]
                        (when-not (number? v)
                          (throw (content-error 1 (str "boring: tag 1 content must be a number, got " (class-name v)))))
                        (let [t (if (or (instance? Double v) (instance? Float v))
                                  (let [d (double v)]
                                    (when (or (Double/isNaN d) (Double/isInfinite d))
                                      (throw (content-error 1 (str "boring: tag 1 epoch is not finite: " d))))
                                    (let [total (bigint (.toBigIntegerExact
                                                         (.setScale (.movePointRight (BigDecimal/valueOf d) 9)
                                                                    0 java.math.RoundingMode/HALF_EVEN)))
                                          q (quot total 1000000000) r (rem total 1000000000)]
                                      (when-not (<= min-epoch-second q max-epoch-second)
                                        (throw (err "bad-tag-content" (str "boring: tag 1 epoch out of range: " v)
                                                    :tag 1 :value v)))
                                      (Instant/ofEpochSecond (long q) (long r))))
                                  (let [s (integer-content v 1)]
                                    (when (or (> (bit-length s) 63) (not (<= min-epoch-second s max-epoch-second)))
                                      (throw (err "bad-tag-content" (str "boring: tag 1 epoch out of range: " v)
                                                  :tag 1 :value v)))
                                    (Instant/ofEpochSecond (long s))))]
                          (as-instant t 1)))
                    30 (let [[n d] (list-content (read) 30 2)
                             n (integer-content n 30)
                             d (integer-content d 30)]
                         (when (zero? d)
                           (throw (content-error 30 "boring: tag 30 denominator is zero")))
                         (/ n d))
                    39649 (read-shaped)
                    27 (read-frame)
                    1002 (read-duration)
                    1004 (let [v (read)]
                           (when-not (string? v)
                             (throw (content-error 1004 "boring: tag 1004 must wrap an RFC 3339 full-date string")))
                           (when-not (re-matches rfc3339-date v)
                             (throw (content-error 1004 (str "boring: tag 1004 content is not a full-date: " v))))
                           (let [d (try (LocalDate/parse v)
                                        (catch Exception _
                                          (throw (content-error 1004 (str "boring: tag 1004 content is not a full-date: " v)))))]
                             (if sql-date? (java.sql.Date/valueOf ^LocalDate d) d)))
                    32 (let [v (read)]
                         (when-not (string? v)
                           (throw (content-error 32 "boring: tag 32 must wrap a text string")))
                         (try (java.net.URI/create v)
                              (catch Exception e
                                (throw (content-error 32 (str "boring: tag 32 content is not a valid URI: "
                                                              (ex-message e)))))))
                    35 (let [v (read)]
                         (when-not (string? v)
                           (throw (content-error 35 "boring: tag 35 must wrap a text string")))
                         (try (java.util.regex.Pattern/compile v)
                              (catch Exception e
                                (throw (content-error 35 (str "boring: tag 35 content is not a valid java.util.regex pattern: "
                                                              (try (.getDescription ^java.util.regex.PatternSyntaxException e)
                                                                   (catch Exception _ (ex-message e)))))))))
                    40 (read-multi-dim)
                    37 (let [v (read)]
                         (when-not (and (bytes? v) (= 16 (alength ^bytes v)))
                           (throw (err "bad-tag-content" "boring: tag 37 must wrap a 16-byte byte string")))
                         ;; Bound first: Jolt evaluates constructor arguments
                         ;; right to left.
                         (let [buf (ByteBuffer/wrap v)
                               high (.getLong buf)
                               low (.getLong buf)]
                           (UUID. high low)))
                    (64 65 66 67 68 69 70 71 72 73 74 75 77 78 79 80 81 82 84 85 86)
                    (read-typed-array tag (typed-widths tag))
                    4 (let [[e m] (list-content (read) 4 2)
                            e (integer-content e 4)
                            m (integer-content m 4)]
                        (when (> (bit-length (-' e)) 31)   ; the scale, an int
                          (throw (content-error 4 (str "boring: tag 4 exponent out of range: " e))))
                        ;; The string constructor: Jolt's (BigInteger, int)
                        ;; constructor drops the scale.
                        (BigDecimal. (str m "E" e)))
                    (unknown-tag tag)))))]
      (let [v (read)]
        [v @pos]))))

(defn decode-with-options
  "The first CBOR item in `bs`, as the JVM's `decode` reads it: bytes after it
  are not read."
  [bs opts]
  (first (decode-item bs 0 (alength ^bytes bs) opts)))

(defn decode [bs] (decode-with-options bs {}))

;; ## Indexed encoding

(defn- int-table! [out values]
  (let [buffer (ByteArrayOutputStream.)]
    (doseq [x values i (range 4)]
      (.write buffer (int (bit-and 255 (unsigned-bit-shift-right x (* i 8))))))
    (head! out 6 78)
    (bytes! out (.toByteArray buffer))))

(defn- ordered-keys? [^bytes body slots]
  (every? (fn [[[a ae] [b be]]]
            (loop [i a j b]
              (cond (= i ae) (< j be)
                    (= j be) false
                    :else (let [x (bit-and 255 (aget body i)) y (bit-and 255 (aget body j))]
                            (if (= x y) (recur (inc i) (inc j)) (< x y))))))
          (partition 2 1 slots)))

(defn- indexed-bytes [v stride minimum refs? alt?]
  (let [out (ByteArrayOutputStream.)
        nodes (volatile! {:min minimum :stride stride :candidates []})
        symbols (when refs? (volatile! {:table {} :used #{} :next-index 0}))]
    (binding [*depth* (volatile! 0) *in-fallback* (volatile! false)]
      (when refs? (head! out 6 256) (nest! 1))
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
            (text! out "boring/index")
            (head! out 4 (if refs 7 6))
            (int! out stride)
            (int-table! out containers)
            (int-table! out counts)
            (bytes! out (packing/pack-slots (mapv #(nth % 2) kept) containers counts stride))
            (bytes! out (packing/pack-sorted (map #(nth % 3) kept)))
            (when refs (bytes! out (packing/pack-stringrefs pairs)))
            (bytes! out (byte-array (map #(unchecked-byte (unsigned-bit-shift-right end %))
                                         [56 48 40 32 24 16 8 0])))
            (let [bs (.toByteArray out)]
              (if (and alt? refs? (< (alength bs) 4096))
                (let [alt (indexed-bytes v stride minimum false false)]
                  (if (< (alength alt) (alength ^bytes bs)) alt bs))
                bs))))))))

(defn encode-indexed
  "`v` with Boring container indexes, under the bound writer options; `opts`
  holds `:index`, `:index-min` and `:stringref`."
  ([v] (encode-indexed v {}))
  ([v opts]
   (let [{:keys [index index-min stringref] :or {index 16 index-min 4 stringref true}} opts]
     (indexed-bytes v index index-min stringref true))))

(defn encode-indexed-value
  "`encode-indexed` under resolved `opts`. With `alt?`, a small document that
  references text is also encoded without references, and the shorter kept --
  `encode-indexed`, not the streaming `write-indexed!`."
  [v opts alt?]
  (with-options* opts
    #(indexed-bytes v (get opts :index 16) (get opts :index-min 4) (boolean (:stringref opts)) alt?)))

;; ## Indexing encoded bytes
;;
;; `build-index`: the nodes the writer would have captured, found by walking
;; finished bytes, as the ClojureScript and JVM builders do.

(defn- b-at [^bytes bs p]
  (when (>= p (alength bs))
    (throw (err "truncated-input" "boring: input ended mid-value (truncated or malformed)")))
  (bit-and 255 (aget bs p)))

(defn- arg-at
  "`[value end]` of the argument whose head byte is at `p`."
  [^bytes bs p info]
  (let [width (cond (< info 24) 0 (= info 24) 1 (= info 25) 2 (= info 26) 4 (= info 27) 8
                    :else (throw (err "reserved-info" (str "boring: reserved additional-info " info)
                                      :info info)))]
    (if (zero? width)
      [info (inc p)]
      (loop [i 0 v 0]
        (if (= i width)
          [v (+ p 1 width)]
          (recur (inc i) (+' (*' v 256) (b-at bs (+ p 1 i)))))))))

(defn ^:no-doc major-at [bs p] (bit-shift-right (b-at bs p) 5))
(defn ^:no-doc head-end-at [bs p]
  (let [info (bit-and (b-at bs p) 31)]
    (if (< info 24) (inc p) (second (arg-at bs p (if (= info 31) 0 info))))))
(defn ^:no-doc head-arg-at [bs p]
  (let [info (bit-and (b-at bs p) 31)]
    (if (= info 31) -1 (first (arg-at bs p info)))))

(defn- skip-count [^bytes bs pos n min-each]
  (when (or (neg? n) (> (* n min-each) (- (alength bs) pos)))
    (throw (err "bad-count" (str "boring: declared count " n " needs at least " (* n min-each)
                                 " bytes but only " (- (alength bs) pos) " remain")
                :count n :remaining (- (alength bs) pos))))
  n)

(defn- skip-from
  "The end of the item at `p`, adding its heads to `items` when given."
  [^bytes bs p items limit]
  (let [pos (volatile! p)
        stack (java.util.ArrayList.)
        push! (fn [v]
                (.add stack v)
                (when (> (dec (.size stack)) limit)
                  (throw (err "max-depth-exceeded" (str "boring: nesting deeper than the skip bound (" limit ")")
                              :max-depth limit))))
        arg! (fn [info]
               (let [[v end] (arg-at bs (dec @pos) info)] (vreset! pos end) v))]
    (.add stack 1)
    (while (pos? (.size stack))
      (let [d (dec (.size stack))
            top (.get stack d)]
        (cond
          (zero? top) (.remove stack (int d))
          (and (or (== top -1) (== top -2)) (== 0xff (b-at bs @pos)))
          (do (vswap! pos inc) (.remove stack (int d)))
          :else
          (let [h (b-at bs @pos) mj (bit-shift-right h 5) info (bit-and h 31)]
            (when items (vswap! items inc))
            (vswap! pos inc)
            (when (not= mj 6)
              (.set stack d (cond (== top -1) -1 (== top -2) -3 (== top -3) -2 :else (dec top))))
            (case (long mj)
              (0 1) (arg! info)
              (2 3) (if (= info 31)
                      (loop []
                        (let [c (b-at bs @pos)]
                          (vswap! pos inc)
                          (when (not= c 0xff)
                            (when (not= mj (bit-shift-right c 5))
                              (throw (err "bad-indefinite-chunk"
                                          (str "boring: indefinite-length item contains a chunk of major "
                                               (bit-shift-right c 5))
                                          :major (bit-shift-right c 5))))
                            (let [n (skip-count bs @pos (arg! (bit-and c 31)) 1)]
                              (vswap! pos + n))
                            (recur))))
                      (let [n (skip-count bs @pos (arg! info) 1)] (vswap! pos + n)))
              4 (if (= info 31) (push! -1)
                    (let [n (skip-count bs @pos (arg! info) 1)] (when-not (zero? n) (push! n))))
              5 (if (= info 31) (push! -2) (push! (* 2 (skip-count bs @pos (arg! info) 2))))
              6 (do (arg! info)
                    (loop [chain 1]
                      (let [h2 (b-at bs @pos)]
                        (when (= 6 (bit-shift-right h2 5))
                          (when (> (inc chain) limit)
                            (throw (err "max-depth-exceeded" (str "boring: tag chain longer than the skip bound ("
                                                                  limit ")")
                                        :max-depth limit)))
                          (when items (vswap! items inc))
                          (vswap! pos inc)
                          (arg! (bit-and h2 31))
                          (recur (inc chain))))))
              (if (= info 31)
                (throw (err "unexpected-break" "boring: break code outside an indefinite-length item"))
                (arg! info)))))))
    @pos))

(defn ^:no-doc skip-at
  "Where the item at `p` ends, by the index walk's skipper: the JVM's
  `Reader.skipFrom`, bounded at 1024 levels."
  [^bytes bs p]
  (skip-from bs p nil 1024))

(defn ^:no-doc skip-end
  "Where the item at the start of `bs` ends."
  [^bytes bs]
  (skip-at bs 0))

(defn- compare-items-at [^bytes bs a b limit]
  (let [an (- (skip-from bs a nil limit) a)
        bn (- (skip-from bs b nil limit) b)
        n (min an bn)]
    (loop [i 0]
      (if (= i n)
        (compare an bn)
        (let [x (bit-and 255 (aget bs (+ a i))) y (bit-and 255 (aget bs (+ b i)))]
          (if (= x y) (recur (inc i)) (compare x y)))))))

(defn- keep-node? [map? sorted walk stride n]
  (and (>= (let [ns (if (and map? (not sorted)) 1 stride)]
             (if (<= n 0) 0 (if (== ns 1) n (inc (quot (dec n) ns))))) 2)
       (if (or (not map?) sorted) (>= walk 64) (>= walk (* 4 n)))))

(defn- frame-payload-array? [bs q0 p mj n]
  (and (== mj 4) (== 2 n) (not= p q0)
       (== 27 (loop [q q0 t -1]
                (if (== 6 (major-at bs q)) (recur (head-end-at bs q) (head-arg-at bs q)) t)))))

(def ^:private index-walk-max-depth 200)

(defn- index-walk
  "Walk the value at `p`, returning where it ends and adding nodes to `acc`."
  [^bytes bs p stride min-entries base acc depth items suppress? limit]
  (when (> depth index-walk-max-depth)
    (throw (err "max-depth-exceeded" (str "boring: nesting deeper than the index walk's bound ("
                                          index-walk-max-depth "). This document can be decoded "
                                          "but not indexed.")
                :max-depth index-walk-max-depth)))
  (let [q0 p
        ntags (loop [q p t 0] (if (== 6 (major-at bs q)) (recur (head-end-at bs q) (inc t)) t))
        set? (loop [q p]
               (if (== 6 (major-at bs q))
                 (if (== 258 (head-arg-at bs q)) true (recur (head-end-at bs q)))
                 false))
        suppress? (boolean (or suppress? set?))
        p (loop [q p] (if (== 6 (major-at bs q)) (recur (head-end-at bs q)) q))
        mj (major-at bs p)
        skip (fn []
               (let [before @items
                     e (skip-from bs p items limit)]
                 (vreset! items (+ before ntags (- @items before)))
                 e))]
    (if-not (or (== mj 4) (== mj 5))
      (skip)
      (let [n (head-arg-at bs p)
            map? (== mj 5)]
        (if (neg? n)
          (skip)
          (let [keep? (and (not suppress?) (>= n min-entries)
                           (not (frame-payload-array? bs q0 p mj n)))
                avail (- (alength bs) (head-end-at bs p))
                _ (when (> n (if map? (quot avail 2) avail))
                    (throw (err "bad-count" (str "boring: container at " p " declares " n
                                                 (if map? " pairs" " elements")
                                                 " but only " avail " bytes remain")
                                :count n :offset p)))
                cap-stride (if (and map? (<= (* 10 n) avail)) 1 stride)
                kept (transient [])
                srt (volatile! (and keep? map?))
                _ (vswap! items + ntags 1)
                at-start @items
                walk-acc (volatile! 0)
                [end kept] (loop [i 0 q (head-end-at bs p) prev -1 kept kept]
                             (if (== i n)
                               [q (persistent! kept)]
                               (let [kept (if (and keep? (zero? (rem i cap-stride))) (conj! kept (+ q base)) kept)]
                                 (when (and @srt (>= prev 0) (>= (compare-items-at bs prev q limit) 0))
                                   (vreset! srt false))
                                 (when keep? (vswap! walk-acc + (- @items at-start)))
                                 (recur (inc i)
                                        (if map?
                                          (index-walk bs (index-walk bs q stride min-entries base acc (inc depth) items true limit)
                                                      stride min-entries base acc (inc depth) items suppress? limit)
                                          (index-walk bs q stride min-entries base acc (inc depth) items suppress? limit))
                                        q kept))))]
            (when keep?
              (let [sorted (boolean @srt)
                    walk (if (pos? n) (quot @walk-acc n) 0)
                    kept (if (and map? sorted (pos? n) (== cap-stride 1) (> stride 1))
                           (vec (take-nth stride kept))
                           kept)]
                (when (keep-node? map? sorted walk stride n)
                  (vswap! acc conj [(+ p base) n kept sorted walk]))))
            end))))))

(defn- stringref-root? [^bytes bs]
  (and (>= (alength bs) 3)
       (== 0xd9 (b-at bs 0)) (== 0x01 (b-at bs 1)) (== 0x00 (b-at bs 2))))

(defn- derive-stringref-pointers
  "The pointer table of an encoded document as interleaved index and offset,
  or nil when one index space cannot describe it."
  [^bytes bs end]
  (let [offs (java.util.ArrayList.)
        refs (volatile! (sorted-set))
        ok (loop [p (head-end-at bs 0)]
             (if (>= p end)
               true
               (let [n (head-arg-at bs p)]
                 (if (== n -1)
                   false
                   (let [major (major-at bs p)
                         after (head-end-at bs p)]
                     (case (long major)
                       (2 3) (do (when (>= n (min-len-for-index (.size offs))) (.add offs p))
                                 (recur (+ after n)))
                       6 (cond
                           (== 256 n) false
                           (== 25 n) (if (zero? (major-at bs after))
                                       (do (vswap! refs conj (head-arg-at bs after)) (recur after))
                                       false)
                           :else (recur after))
                       (recur after)))))))]
    (when ok
      (into [] (mapcat (fn [k] [k (.get offs (int k))]))
            (filter #(< % (.size offs)) @refs)))))

(defn build-index
  "Index nodes for the containers inside encoded `bs`, or nil: `:containers`,
  `:counts`, `:slots`, `:sorted`, `:walk` and `:stride`, and `:stringrefs` for
  a document inside a text-reference namespace."
  [^bytes bs stride min-entries base max-depth]
  (let [acc (volatile! [])
        items (volatile! 0)
        end (alength bs)
        limit (max max-depth 1024)]
    (loop [p 0]
      (when (< p end)
        (recur (index-walk bs p stride min-entries base acc 0 items false limit))))
    (let [srp (when (stringref-root? bs) (derive-stringref-pointers bs end))]
      (when (or (seq @acc) (some? srp))
        (let [idx (vec (sort-by first @acc))]
          (cond-> {:stride stride
                   :containers (long-array (map #(nth % 0) idx))
                   :counts (int-array (map #(nth % 1) idx))
                   :slots (mapv #(long-array (nth % 2)) idx)
                   :sorted (mapv #(nth % 3) idx)
                   :walk (mapv #(nth % 4) idx)}
            (some? srp) (assoc :stringrefs (long-array srp))))))))

(defn index-frame
  "The bytes of the tag-27 `boring/index` frame for `index` over `data-len`
  bytes, as `seal-index!` writes it."
  ^bytes [index data-len]
  (let [{:keys [stride containers counts slots sorted stringrefs]} index
        containers (long-array containers)
        counts (int-array counts)
        out (ByteArrayOutputStream.)]
    (binding [*depth* (volatile! 0) *in-fallback* (volatile! false) *symbols* nil]
      (head! out 6 27)
      (head! out 4 2)
      (text! out "boring/index")
      (head! out 4 (if stringrefs 7 6))
      (int! out stride)
      (if (every? #(<= Integer/MIN_VALUE % Integer/MAX_VALUE) containers)
        (int-table! out containers)
        (let [bb (.order (ByteBuffer/allocate (* 8 (alength containers))) ByteOrder/LITTLE_ENDIAN)]
          (doseq [c containers] (.putLong bb (long c)))
          (typed! out 79 (.array bb))))
      (int-table! out counts)
      (bytes! out (packing/pack-slots (mapv long-array slots) containers counts stride))
      (bytes! out (packing/pack-sorted sorted))
      (when stringrefs (bytes! out (packing/pack-stringrefs (long-array stringrefs))))
      (bytes! out (byte-array (map #(unchecked-byte (unsigned-bit-shift-right (long data-len) %))
                                   [56 48 40 32 24 16 8 0]))))
    (.toByteArray out)))

(defn sequence-bytes
  "`values` as consecutive top-level items under resolved `opts`, without text
  references, and the index the JVM's `write-seq!` seals over them: nil when
  `stride` is 0 or nothing earns one. `[bytes index]`."
  [values opts stride min-entries]
  (with-options* opts
    (fn []
      (let [out (ByteArrayOutputStream.)
            nodes (when (pos? stride) (volatile! {:min min-entries :stride stride :candidates []}))
            offsets (volatile! [])]
        (binding [*nodes* nodes *items* (when nodes (volatile! 0))]
          (doseq [v values]
            (vswap! offsets conj (.size out))
            (binding [*depth* (volatile! 0) *in-fallback* (volatile! false)]
              (emit! out v))))
        (let [body (.toByteArray out)
              n-items (count @offsets)
              kept (when nodes
                     (for [[start m? slots walk] (sort-by first (:candidates @nodes))
                           :let [n (count slots)
                                 sorted (and m? (ordered-keys? body slots))
                                 step (if (and m? (not sorted)) 1 stride)]
                           :when (and (> n step) (>= walk (if (and m? (not sorted)) (* 4 n) 64)))]
                       [start n (vec (map first (take-nth step slots))) sorted]))]
          [body
           (when (and nodes (or (>= n-items min-entries) (seq kept)))
             {:stride stride
              :containers (into [-1] (map first kept))
              :counts (into [n-items] (map second kept))
              :slots (into [(vec (take-nth stride @offsets))] (map #(nth % 2) kept))
              :sorted (into [false] (map #(nth % 3) kept))})])))))

(defn- copy-available!
  "Copy up to `limit` more bytes of `in` to `out`, stopping at the end."
  [^java.io.InputStream in ^ByteArrayOutputStream out limit]
  (let [buf (byte-array 8192)]
    (loop [left limit]
      (when (pos? left)
        (let [k (.read in buf 0 (int (min left (alength buf))))]
          (when (pos? k)
            (.write out buf 0 k)
            (recur (- left k))))))))

(defn read-item-bytes
  "Copy exactly one CBOR item from `in`, whose first byte `head` the caller has
  already read, and return the item's bytes. Nesting is capped at 2048 levels,
  the most `:max-depth` allows.

  This walks the item's structure without building any value, so a stream can
  be decoded one item at a time: memory is bounded by the largest item rather
  than by the stream. Lengths are trusted only as far as the stream backs them;
  a byte or text string is copied in pieces, so a forged length fails as a
  truncation instead of allocating what it claims."
  ([in head] (read-item-bytes in head {}))
  ([^java.io.InputStream in head opts]
   ;; Only the recursion cap: the caller's `:max-depth` and `:max-items` are
   ;; the decoder's to apply, after the item is known not to be the footer.
   (let [limit 2048
         out (ByteArrayOutputStream.)
         buf (byte-array 8192)
         truncated #(ex-info "boring: input ended mid-value (truncated or malformed)"
                             {:type :boring/truncated-input})]
     (letfn [(u8 []
               (let [b (.read in)]
                 (when (neg? b) (throw (truncated)))
                 (.write out (int b))
                 b))
             (arg [ai]
               (if (< ai 24) ai
                   (let [width (case (long ai) 24 1 25 2 26 4 27 8
                                     (throw (ex-info (str "boring: reserved additional-info " ai)
                                                     {:type :boring/reserved-info :info ai})))]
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
             (until-break! [depth f]
               (loop []
                 (let [h (u8)]
                   (when-not (= h 0xff)
                     (f h depth)
                     (recur)))))
             (children! [n depth]
               (loop [left n]
                 (when (pos? left)
                   (item (u8) depth)
                   (recur (dec left)))))
             (item [h depth]
               (when (> depth limit)
                 (throw (ex-info (str "boring: nesting deeper than maxDepth (" limit ")")
                                 {:type :boring/max-depth-exceeded :max-depth limit})))
               (let [major (quot h 32) ai (mod h 32)]
                 (case (long major)
                   (0 1) (arg ai)
                   (2 3) (if (= ai 31)
                           (until-break! depth (fn [h _] (copy! (arg (mod h 32)))))
                           (copy! (arg ai)))
                   4 (if (= ai 31)
                       (until-break! (inc depth) item)
                       (children! (arg ai) (inc depth)))
                   5 (if (= ai 31)
                       (until-break! (inc depth) (fn [h d] (item h d) (item (u8) d)))
                       (children! (*' 2 (arg ai)) (inc depth)))
                   6 (do (arg ai) (item (u8) (inc depth)))
                  ;; Float bits are a payload, not a length: copied, never read
                  ;; as a count, so a negative double is not an overflow.
                   7 (case (long ai)
                       24 (copy! 1) 25 (copy! 2) 26 (copy! 4) 27 (copy! 8)
                       nil))))]
       (.write out (int head))
       (try
         (item head 0)
         (catch clojure.lang.ExceptionInfo e
          ;; This walk only finds THAT the item is bad. Which error it is
          ;; is the decoder's verdict, over the bytes the JVM's buffered
          ;; reader would hold: these, and a chunk of what follows. So a count
          ;; the input cannot back is a bad count rather than a short read,
          ;; and a break where a value belongs is an unexpected break rather
          ;; than a reserved additional-info.
           (when (:type (ex-data e))
             (let [_ (copy-available! in out 65536)
                   part (.toByteArray out)]
               (decode-item part 0 (alength part) opts)))
           (throw e)))
       (.toByteArray out)))))
