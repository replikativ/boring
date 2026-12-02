(ns seq-cases
  "CBOR sequences across runtimes. The JVM writes plain, sealed and
  concatenated sequences and records how many items each of its readers sees,
  under several option sets; Jolt must read the same items from bytes and from
  streams, and its `write-to!` must reproduce the JVM's bytes."
  (:require [boring.core :as b]
            [boring.data :as data]
            [boring.frame :as frame]
            [clojure.edn :as edn])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream FileInputStream FileOutputStream InputStream]
           [java.nio.file Files Paths]))

(def values
  (into [0 -1 23 24 Long/MAX_VALUE Long/MIN_VALUE "repeated text" "repeated text"
         :kw/name 'sym/name nil true false [] {} #{} (list) (list 1 "repeated text")
         #uuid "12345678-1234-1234-9234-123456789012" #inst "2026-11-30T12:00:00.000-00:00"
         {:k "repeated text" :nested [{:k "repeated text"} #{:a :b}]}
         (vec (range 300))
         (vec (repeat 40 {:attr "repeated text" :v 1}))]
        (map #(hash-map :i % :s (str "item-" %)) (range 50))))

;; Each option set is read by both runtimes' readers; the JVM's outcomes are the oracle.
(def option-sets
  [nil {:max-depth 1} {:max-depth 2} {:max-depth 3} {:max-items 1}
   {:tolerate-unknown-tags false} {:on-unknown-record :error}])

(defn- comparable [v] (if (bytes? v) (vec v) v))

(defn- same-items? [expected actual]
  (= (map comparable expected) (map comparable actual)))

(defn- read-file ^bytes [dir name]
  (Files/readAllBytes (Paths/get (str dir "/" name) (make-array String 0))))

(defn- write-file! [dir name ^bytes bs]
  (with-open [out (FileOutputStream. (str dir "/" name))] (.write out bs)))

(defn- plain-bytes []
  (let [out (ByteArrayOutputStream.) w (b/writer 64)]
    (doseq [v values] (b/write-to! w v out))
    (.toByteArray out)))

(defn- index-frame? [v]
  (and (data/tagged-frame? v) (= "boring/index" (data/frame-name v))))

(defn- outcome
  "How many items a reader yields, or :error."
  [f]
  (try (count (f)) (catch clojure.lang.ExceptionInfo _ :error)))

(defn- counts-for [^bytes bs]
  (into {}
        (for [opts option-sets]
          [opts {:seq (outcome #(vec (b/decode-seq bs opts)))
                 :stream (outcome #(vec (b/decode-seq-from (ByteArrayInputStream. bs) opts)))}])))

(defn- check-read [dir counts name]
  (let [bs (read-file dir name)
        expected (get counts name)
        in-memory (vec (b/decode-seq bs))]
    (doseq [opts option-sets]
      (let [want (get expected opts)
            ;; The JVM's stream reader decodes a sealed footer and so refuses it
            ;; under `{:on-unknown-record :error}`, where its `decode-seq` skips
            ;; it. Jolt's stream reader skips it by its bytes, as both `decode-seq`s do.
            want (if (and (= opts {:on-unknown-record :error}) (= :error (:stream want)) (number? (:seq want)))
                   (assoc want :stream (:seq want))
                   want)]
        (assert (= (:seq want) (outcome #(vec (b/decode-seq bs opts))))
                (str name ": decode-seq " opts " expected " (:seq want)))
        (doseq [chunk [nil 1 7]]
          (assert (= (:stream want)
                     (outcome #(vec (b/decode-seq-from (ByteArrayInputStream. bs)
                                                       (cond-> opts chunk (assoc :chunk-size chunk))))))
                  (str name ": decode-seq-from " opts " chunk " chunk " expected " (:stream want))))))
    ;; A frame's payload holds byte arrays, which compare by identity: frames
    ;; are counted, everything else is compared by value.
    (doseq [chunk [nil 1 7]]
      (with-open [in (FileInputStream. (str dir "/" name))]
        (let [streamed (vec (b/decode-seq-from in (when chunk {:chunk-size chunk})))]
          (assert (= (count (filter index-frame? in-memory)) (count (filter index-frame? streamed)))
                  (str name ": file stream frames"))
          (assert (same-items? (remove index-frame? in-memory) (remove index-frame? streamed))
                  (str name ": file stream")))))
    in-memory))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- throws? [f] (try (f) false (catch Exception _ true)))

(defn- one-item-then-fails
  "A stream that serves `bs` and then fails, as a socket would block: reading
  the first item must not touch what follows it."
  ^InputStream [^bytes bs]
  (let [pos (volatile! 0)]
    (proxy [InputStream] []
      (read
        ([] (if (< @pos (alength bs))
              (let [b (bit-and 255 (aget bs @pos))] (vswap! pos inc) b)
              (throw (java.io.IOException. "would block"))))
        ([buf off len]
         (if (< @pos (alength bs))
           (let [n (min len (- (alength bs) @pos))]
             (System/arraycopy bs @pos buf off n)
             (vswap! pos + n)
             n)
           (throw (java.io.IOException. "would block"))))))))

(defn- stream ^InputStream [xs] (ByteArrayInputStream. (byte-array (map unchecked-byte xs))))

(defn- jolt-only-checks []
  (let [from-stream #(vec (b/decode-seq-from (stream %)))]
    ;; The JVM's verdicts: a count the remaining bytes cannot back is a bad
    ;; count, and only an item cut short with no count to check is truncated.
    (assert (= :boring/bad-count
               (error-type #(from-stream [0x5b 0x00 0x00 0x00 0x10 0x00 0x00 0x00 0x00 0x01])))
            "a forged string length is a bad count")
    (assert (= :boring/bad-count (error-type #(from-stream [0x82 0x01])))
            "an array short of its count")
    (assert (= :boring/bad-count
               (error-type #(vec (b/decode-seq (byte-array [0x01 0x82 0x01])))))
            "an array short of its count, from bytes")
    (assert (= :boring/truncated-input (error-type #(from-stream [0x9f 0x01])))
            "an indefinite array with no break")
    (assert (= [[1]] (from-stream [0x9f 0x01 0xff])) "indefinite lengths are read"))
  (assert (= 1 (first (b/decode-seq-from (one-item-then-fails (byte-array [0x01])) {:chunk-size 1})))
          "the first item is returned without reading ahead")
  (let [out (ByteArrayOutputStream.)
        w (b/writer 16 {:stringref false})]
    (b/write-to! w ["abc" "abc"] out)
    (b/write-to! w ["abc" "abc"] out nil)
    (assert (= (vec (concat (b/encode ["abc" "abc"] {:stringref false}) (b/encode ["abc" "abc"])))
               (vec (.toByteArray out)))
            "the 4-arity's options replace the writer's"))
  (assert (throws? #(b/writer {:stringref false})) "options passed as the size")
  ;; As on the JVM: an unknown key passes, a near miss of a real one does not.
  (assert (some? (b/writer 16 {:no-such-option true})) "unknown options pass")
  (assert (throws? #(b/writer 16 {:stringrefs false})) "a misspelt option at writer creation"))

(defn- sealed-of
  "`values` through `write-seq!`, sealed with its offset index."
  ^bytes [vs]
  (let [out (ByteArrayOutputStream.)]
    (b/write-seq! (b/writer 4096 {:stringref false}) vs out)
    (.toByteArray out)))

(defn -main [mode dir]
  (case mode
    ;; JVM: write the fixtures and record what the JVM's readers see.
    "write"
    (let [plain (plain-bytes)
          sealed (sealed-of values)
          small-sealed (sealed-of (range 5))
          ;; A sealed batch followed by more data: its frame is no longer last,
          ;; so it is an item on both runtimes.
          sealed-then-plain (byte-array (concat sealed plain))
          files {"plain.cbor" plain "sealed.cbor" sealed "small-sealed.cbor" small-sealed
                 "sealed-then-plain.cbor" sealed-then-plain "empty.cbor" (byte-array 0)}]
      (assert (not (neg? (frame/footer-start sealed))) "sealed fixture carries a footer")
      (assert (not (neg? (frame/footer-start small-sealed))) "small fixture carries a footer")
      (doseq [[name bs] files] (write-file! dir name bs))
      (spit (str dir "/seq-counts.edn")
            (pr-str (into {} (for [[name bs] files] [name (counts-for bs)])))))

    ;; Jolt: read every fixture, then write the plain sequence for the JVM.
    "read"
    (let [counts (edn/read-string (slurp (str dir "/seq-counts.edn")))
          plain (check-read dir counts "plain.cbor")
          sealed (check-read dir counts "sealed.cbor")
          small (check-read dir counts "small-sealed.cbor")
          both (check-read dir counts "sealed-then-plain.cbor")]
      (assert (empty? (check-read dir counts "empty.cbor")))
      (assert (same-items? values plain) "plain items")
      (assert (same-items? values sealed) "sealed items")
      (assert (= (range 5) small) "small sealed items")
      (assert (= 1 (count (filter index-frame? both))) "a frame that is not last stays an item")
      (assert (same-items? (concat values values) (remove index-frame? both)) "concatenated items")
      (jolt-only-checks)
      (assert (= (vec (read-file dir "sealed.cbor")) (vec (sealed-of values)))
              "write-seq! seals the JVM's bytes")
      (assert (= (vec (read-file dir "small-sealed.cbor")) (vec (sealed-of (range 5))))
              "write-seq! seals the JVM's bytes for a short sequence")
      (let [ours (plain-bytes)]
        (assert (= (vec (read-file dir "plain.cbor")) (vec ours)) "write-to! bytes match the JVM")
        ;; Written through a file stream, not a ByteArrayOutputStream.
        (with-open [out (FileOutputStream. (str dir "/jolt-plain.cbor"))]
          (let [w (b/writer 64)] (doseq [v values] (b/write-to! w v out)))))
      (println "Matched" (count counts) "CBOR sequences under" (count option-sets)
               "option sets and the JVM's write-to! bytes."))

    ;; JVM: read what Jolt wrote.
    "verify"
    (let [bs (read-file dir "jolt-plain.cbor")]
      (with-open [in (FileInputStream. (str dir "/jolt-plain.cbor"))]
        (assert (same-items? values (vec (b/decode-seq-from in))) "JVM reads Jolt's sequence"))
      (assert (same-items? values (b/decode-seq bs))))))
