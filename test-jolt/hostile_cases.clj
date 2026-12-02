(ns hostile-cases
  "Short, mostly malformed inputs through every read path. The JVM records,
  for each input, what `decode`, `decode-seq` and `decode-seq-from` (at the
  default and a one-byte chunk size) return or the error `:type` they raise.
  Jolt must agree on every input. Values are compared by their re-encoding;
  where that differs only because Jolt holds a small bignum as a Long, the
  decoded values must be equal."
  (:require [boring.core :as b]
            [clojure.edn :as edn])
  (:import [java.io ByteArrayInputStream]))

(def ^:private interesting
  [0x00 0x01 0x17 0x18 0x19 0x1a 0x1b 0x1c 0x1f 0x20 0x38 0x3f 0x40 0x41 0x42 0x5f 0x60 0x61 0x62 0x7f
   0x80 0x81 0x82 0x9f 0xa0 0xa1 0xbf 0xc0 0xc1 0xc2 0xc6 0xd8 0xd9 0xdb 0xdf 0xe0 0xf4 0xf5 0xf6 0xf7
   0xf8 0xf9 0xfa 0xfb 0xfc 0xff 0x27 0x1e 0xd8 0x19 0x01 0x00 0xff 0xff])

(def ^:private fixed
  "Inputs a review found the streaming reader misdiagnosed."
  ["7f7f" "9500dedf1c26" "83ff3f01e04b" "7f61617fffff" "9a ffffffff" "5b0000001000000000 01"
   "8201" "9f01" "bf01" "7f6161" "d81b8263" "a2010101 02"])

(defn- next! [r n] (let [x (mod (* @r 48271) 2147483647)] (vreset! r x) (mod x n)))

(defn- gen-input [r]
  (let [n (inc (next! r 10))]
    (vec (for [_ (range n)]
           (if (< (next! r 10) 7) (nth interesting (next! r (count interesting))) (next! r 256))))))

(defn- hex [bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))

(defn- unhex ^bytes [s]
  (let [s (.replace ^String s " " "")]
    (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 s)))))

(defn- verdict [f]
  (try (hex (b/encode (f) {:stringref false}))
       (catch clojure.lang.ExceptionInfo e [:error (:type (ex-data e))])
       (catch Throwable e [:untyped (.getName (class e))])))

(defn- verdicts [^bytes bs]
  [(verdict #(b/decode bs))
   (verdict #(vec (b/decode-seq bs)))
   (verdict #(vec (b/decode-seq-from (ByteArrayInputStream. bs))))
   (verdict #(vec (b/decode-seq-from (ByteArrayInputStream. bs) {:chunk-size 1})))])

(defn- inputs []
  (let [r (volatile! 12345)]
    (concat (map #(.replace ^String % " " "") fixed)
            (for [_ (range 6000)] (hex (map unchecked-byte (gen-input r)))))))

(defn- agree? [want got]
  (or (= want got)
      ;; A bignum in the long range is a Long on Jolt and re-encodes as one.
      (and (string? want) (string? got)
           (= (b/decode (unhex want)) (b/decode (unhex got))))))

(defn -main [mode path]
  (case mode
    "write"
    (spit path (pr-str (vec (for [h (inputs)] [h (verdicts (unhex h))]))))

    "read"
    (let [gold (edn/read-string (slurp path))
          bad (for [[h want] gold
                    :let [got (verdicts (unhex h))]
                    :when (not (every? true? (map agree? want got)))]
                [h want got])]
      (doseq [x (take 20 bad)] (prn x))
      (when (seq bad)
        (throw (ex-info (str (count bad) " hostile inputs read differently from the JVM") {})))
      (println "Matched the JVM's verdicts on" (count gold)
               "hostile inputs through decode, decode-seq and decode-seq-from."))))
