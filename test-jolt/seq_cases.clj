(ns seq-cases
  "CBOR sequences across runtimes. The JVM writes plain, sealed and
  concatenated sequences and records how many items its own `decode-seq`
  sees; Jolt must read the same items from bytes and from a stream, and its
  `write-to!` must reproduce the JVM's bytes."
  (:require [boring.core :as b]
            [boring.data :as data]
            [boring.frame :as frame]
            [clojure.edn :as edn])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream FileInputStream FileOutputStream]
           [java.nio.file Files Paths]))

(def values
  (into [0 -1 23 24 Long/MAX_VALUE Long/MIN_VALUE "repeated text" "repeated text"
         :kw/name 'sym/name nil true false [] {} #{} '() '(1 "repeated text")
         #uuid "12345678-1234-1234-9234-123456789012" #inst "2026-11-30T12:00:00.000-00:00"
         {:k "repeated text" :nested [{:k "repeated text"} #{:a :b}]}
         (vec (range 300))
         (vec (repeat 40 {:attr "repeated text" :v 1}))]
        (map #(hash-map :i % :s (str "item-" %)) (range 50))))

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

(defn- from-stream [bs opts]
  (vec (b/decode-seq-from (ByteArrayInputStream. bs) opts)))

(defn- check-read [dir counts name]
  (let [bs (read-file dir name)
        expected (get counts name)
        in-memory (vec (b/decode-seq bs))]
    (assert (= expected (count in-memory)) (str name ": decode-seq count"))
    (doseq [opts [nil {:chunk-size 1} {:chunk-size 7}]]
      (let [streamed (from-stream bs opts)]
        (assert (= expected (count streamed)) (str name ": decode-seq-from count " opts))
        (assert (same-items? (remove index-frame? in-memory) (remove index-frame? streamed))
                (str name ": decode-seq-from items " opts))))
    ;; A frame's payload holds byte arrays, which compare by identity: frames
    ;; are counted, everything else is compared by value.
    (with-open [in (FileInputStream. (str dir "/" name))]
      (let [streamed (vec (b/decode-seq-from in))]
        (assert (= (count (filter index-frame? in-memory)) (count (filter index-frame? streamed)))
                (str name ": file stream frames"))
        (assert (same-items? (remove index-frame? in-memory) (remove index-frame? streamed))
                (str name ": file stream"))))
    in-memory))

(defn -main [mode dir]
  (case mode
    ;; JVM: write the fixtures and record what the JVM's own reader sees.
    "write"
    (let [;; JVM-only, and Jolt analyses the whole file: resolved, not named.
          write-seq! (resolve 'boring.core/write-seq!)
          plain (plain-bytes)
          sealed (let [out (ByteArrayOutputStream.)]
                   (write-seq! (b/writer 4096 {:stringref false}) values out)
                   (.toByteArray out))
          empty-sealed (let [out (ByteArrayOutputStream.)]
                         (write-seq! (b/writer 4096 {:stringref false}) [] out)
                         (.toByteArray out))
          ;; A sealed batch followed by more data: its frame is no longer last,
          ;; so it is an item on both runtimes.
          sealed-then-plain (byte-array (concat sealed plain))
          files {"plain.cbor" plain "sealed.cbor" sealed "empty-sealed.cbor" empty-sealed
                 "sealed-then-plain.cbor" sealed-then-plain}]
      (assert (not (neg? (frame/footer-start sealed))) "sealed fixture carries a footer")
      (doseq [[name bs] files] (write-file! dir name bs))
      (spit (str dir "/seq-counts.edn")
            (pr-str (into {} (for [[name bs] files] [name (count (b/decode-seq bs))])))))

    ;; Jolt: read every fixture, then write the plain sequence for the JVM.
    "read"
    (let [counts (edn/read-string (slurp (str dir "/seq-counts.edn")))
          plain (check-read dir counts "plain.cbor")
          sealed (check-read dir counts "sealed.cbor")
          both (check-read dir counts "sealed-then-plain.cbor")]
      (check-read dir counts "empty-sealed.cbor")
      (assert (same-items? values plain) "plain items")
      (assert (same-items? values sealed) "sealed items")
      (assert (= 1 (count (filter index-frame? both))) "a frame that is not last stays an item")
      (assert (same-items? (concat values values) (remove index-frame? both)) "concatenated items")
      (let [ours (plain-bytes)]
        (assert (= (vec (read-file dir "plain.cbor")) (vec ours)) "write-to! bytes match the JVM")
        (write-file! dir "jolt-plain.cbor" ours))
      (println "Matched" (count counts) "CBOR sequences and the JVM's write-to! bytes."))

    ;; JVM: read what Jolt wrote.
    "verify"
    (let [bs (read-file dir "jolt-plain.cbor")]
      (with-open [in (FileInputStream. (str dir "/jolt-plain.cbor"))]
        (assert (same-items? values (vec (b/decode-seq-from in))) "JVM reads Jolt's sequence"))
      (assert (same-items? values (b/decode-seq bs))))))
