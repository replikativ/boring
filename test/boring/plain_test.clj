(ns boring.plain-test
  (:require [boring.core :as boring]
            [boring.plain :as plain]
            [clojure.test :refer [deftest is]]))

(deftest plain-writer-agrees-with-boring
  (doseq [v [nil true false -1 0 23 24 255 256 65535 65536 4294967296
             Long/MIN_VALUE Long/MAX_VALUE :a/b "€" "" "café" (apply str (repeat 256 "a"))
             [] {} (java.util.Date. 1577934245006)
             (array-map :k [nil true -42 256] :s "abc")]]
    (let [reference (boring/encode v {:stringref false})
          actual (plain/encode v)]
      (is (= (seq reference) (seq actual)) (pr-str v))
      (is (= v (plain/decode reference))))))

(deftest numbers-and-typed-arrays-agree-with-boring
  ;; No bigint in the long range: Jolt holds those as Longs, so `plain` writes them as integers.
  (doseq [v [1.5 -0.0 ##NaN ##-Inf (float 2.5) (float -0.0) 123456789012345678901234567890N
             (- (bigint Long/MIN_VALUE) 1) 1.50M -12345.678901234567890M 1E+400M 1/3
             {:z 1.5 :a [2.5M (float 1.0)]}]
          opts [{:stringref false} {:profile :archival}]]
    (let [reference (boring/encode v opts)
          actual (binding [plain/*sorted?* (= :archival (:profile opts))] (plain/encode v))]
      (is (= (seq reference) (seq actual)) (pr-str v opts))
      (is (= (seq reference) (seq (boring/encode (plain/decode reference) opts))) (pr-str v opts))))
  (doseq [[a tag] [[(int-array [1 -1]) 78] [(long-array [Long/MIN_VALUE]) 79]
                   [(float-array [1.5]) 85] [(double-array [-2.5]) 86]]]
    (let [reference (boring/encode a {:stringref false})]
      (is (= (seq reference) (seq (plain/encode a))) (str "tag " tag))
      (is (= (seq a) (seq (plain/decode reference))) (str "tag " tag))))
  (doseq [octets [[27 128 0 0 0 0 0 0 0] [59 255 255 255 255 255 255 255 255]]]
    (let [bs (byte-array (map unchecked-byte octets))]
      (is (= (boring/decode bs) (plain/decode bs)) (pr-str octets))))
  (doseq [half [[249 0 20] [249 62 0] [249 124 0] [249 128 0] [249 254 1]]]
    (let [bs (byte-array (map unchecked-byte half))]
      (is (= (Float/floatToRawIntBits (boring/decode bs)) (Float/floatToRawIntBits (plain/decode bs)))
          (pr-str half)))))

(deftest malformed-and-unsupported
  (doseq [octets [[97] [97 255] [1 2] [159 1 255] [216 25 1]
                  [162 1 2 1 3]]]
    (is (thrown? Exception (plain/decode (byte-array (map unchecked-byte octets)))))))

(deftest indexed-unreferenced-value-is-written-once
  (let [v (Object.)
        calls (atom 0)
        writer (fn [_] (swap! calls inc) "payload")]
    (binding [plain/*registry* {:writers {Object {:tag 42 :writer writer}}}]
      (let [expected (plain/encode-indexed v {:stringref false})]
        (reset! calls 0)
        (is (java.util.Arrays/equals ^bytes expected ^bytes (plain/encode-indexed v)))
        (is (= 1 @calls))))))
