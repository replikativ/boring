(ns boring.colon-symbol-test
  "A symbol whose printed text starts with ':' is refused at write time.

  Tag 39 carries keywords and symbols as one text string and tells them apart
  by a leading ':'. So `(symbol \":score\")` was written as tag 39 \":score\",
  the same bytes as the keyword `:score`, and read back AS the keyword: a
  different value, with nothing raised. A namespace starting with ':' has the
  same problem -- `(symbol \":a\" \"b\")` prints \":a/b\". Neither is valid EDN or
  Clojure syntax (`(read-string (pr-str (symbol \":score\")))` is `:score` too),
  so there is no faithful encoding, and boring refuses it the way it refuses
  any value it cannot represent: `:boring/unsupported-type`.

  The other half is that NOTHING ELSE MOVED. Keywords whose names contain ':'
  still round-trip, and ordinary symbols keep their exact bytes, pinned below
  against literal byte strings rather than against another encoder run."
  (:require [clojure.test :refer [deftest is testing]]
            [boring.core :as boring]
            [boring.conformance :as c]))

(defn- refusal [f]
  (try (do (f) nil)
       (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
         (ex-data e))))

(def ^:private colon-symbols
  [(symbol ":score")          ; no namespace, name starts with ':'
   (symbol ":a" "b")          ; namespace starts with ':' -- prints ":a/b"
   (symbol ":")])

(def ^:private profiles
  [{} {:stringref false} {:profile :interop} {:profile :canonical}
   {:profile :archival} {:shapes true}])

(defn- placements
  "The places a symbol can sit, so a writer path that bypasses the scalar
  branch -- a canonical map key, staged through a scratch writer -- is covered."
  [s]
  {:top-level s
   :map-key {s 1}
   :map-value {:k s}
   :set-element #{s}
   :vector-element [1 s]
   :seq-element (list 1 s)
   :canonical-sorted-keys {s 1 :a 2 "b" 3}})

(deftest a-symbol-printing-with-a-leading-colon-is-refused
  (doseq [s colon-symbols
          opts profiles
          [where v] (placements s)]
    (let [d (refusal #(boring/encode v opts))]
      (is (= :boring/unsupported-type (:type d))
          (str (pr-str s) " " where " " (pr-str opts)))))
  (testing "and by the indexing encoder, which walks its own writer"
    (doseq [s colon-symbols]
      (is (= :boring/unsupported-type
             (:type (refusal #(boring/encode-indexed {:k [s 1 2 3 4]} {}))))
          (pr-str s))))
  (testing "the message says why"
    (let [msg (try (boring/encode (symbol ":score")) nil
                   (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
                     (ex-message e)))]
      (is (re-find #"keyword" (str msg)) msg)
      (is (re-find #":score" (str msg)) msg))))

(defrecord Probe [v])

(deftest no-fallback-is-consulted
  ;; The refusal is DIRECT, like a sorted map with a custom comparator, not the
  ;; unknown-type path: a fallback that would rescue the value must never see
  ;; it. A regression routing the symbol through that path would otherwise
  ;; still raise :boring/unsupported-type whenever no fallback is installed.
  (let [s (symbol ":score")]
    (doseq [[where v] (assoc (placements s) :metadata (with-meta [1] {:m s}))]
      (let [calls (atom [])
            d (refusal #(boring/encode v {:encode-fallback (fn [x] (swap! calls conj x) "rescued")}))]
        (is (= :boring/unsupported-type (:type d)) (str where))
        (is (= [] @calls) (str where))))
    (testing "a fallback whose RESULT is the symbol: called once, for the
              unknown value, and its result refused rather than rescued"
      (let [calls (atom [])
            d (refusal #(boring/encode [(fn [] 1)]
                                       {:encode-fallback (fn [x] (swap! calls conj x) s)}))]
        (is (= :boring/unsupported-type (:type d)))
        (is (= 1 (count @calls)))))
    (testing "a registered tag writer whose result is the symbol"
      (let [calls (atom [])
            reg (boring/register-tag (boring/tag-registry) 40000 Probe (fn [_] s) nil)
            d (refusal #(boring/encode (->Probe 1)
                                       {:registry reg
                                        :encode-fallback (fn [x] (swap! calls conj x) "rescued")}))]
        (is (= :boring/unsupported-type (:type d)))
        (is (= [] @calls))))))

#?(:clj
   (deftest the-sequence-writers-refuse-it-too
     (doseq [s colon-symbols]
       (is (= :boring/unsupported-type
              (:type (refusal #(boring/write-seq! (boring/writer 256) [{:ok 1} {:bad s}]
                                                  (java.io.ByteArrayOutputStream.)))))
           (pr-str s))
       (is (= :boring/unsupported-type
              (:type (refusal #(boring/write-to! (boring/writer 256) [s]
                                                 (java.io.ByteArrayOutputStream.)))))
           (pr-str s)))))

(deftest only-a-leading-colon-is-refused
  (testing "a ':' anywhere else in a symbol is still a symbol, and round-trips"
    (doseq [s [(symbol "a:b") (symbol "a" ":b") (symbol "x/y:")]]
      (is (= s (boring/decode (boring/encode s))) (pr-str s))
      (is (symbol? (boring/decode (boring/encode s))) (pr-str s)))))

(deftest a-tagged-literal-tag-is-not-a-tag-39-value
  ;; Its tag is written as a tag-27 TYPE NAME, which is text: nothing reads it
  ;; back as a keyword, so it is not refused.
  (let [tl (tagged-literal (symbol ":x") 1)
        back (boring/decode (boring/encode tl))]
    (is (= (symbol ":x") (:tag back)))
    (is (= 1 (:form back)))))

(deftest keywords-with-colons-still-round-trip
  (doseq [k [(keyword ":x") (keyword "a 1 :b") (keyword ":a" "b") :score :user/name]
          opts profiles]
    (let [back (boring/decode (boring/encode k opts))]
      (is (= k back) (str (pr-str k) " " (pr-str opts)))
      (is (keyword? back) (pr-str k))))
  (testing "byte for byte: tag 39 over the keyword's printed text"
    ;; (keyword ":x") prints "::x"
    (is (= "d827633a3a78" (c/bytes->hex (boring/encode (keyword ":x") {:stringref false}))))
    ;; (keyword "a 1 :b") prints ":a 1 :b"
    (is (= "d827673a612031203a62"
           (c/bytes->hex (boring/encode (keyword "a 1 :b") {:stringref false}))))))

(deftest ordinary-symbols-keep-their-bytes
  ;; Literal bytes, so an accidental change to the symbol branch -- not just a
  ;; disagreement between platforms -- fails here.
  (is (= "d82763666f6f" (c/bytes->hex (boring/encode 'foo {:stringref false}))))
  (is (= "d827696d792e6e732f73796d"
         (c/bytes->hex (boring/encode 'my.ns/sym {:stringref false}))))
  (testing "and with stringref on, the default: the second occurrence is a reference"
    (is (= "d9010082d827696d792e6e732f73796dd827d81900"
           (c/bytes->hex (boring/encode '[my.ns/sym my.ns/sym])))))
  (testing "and they still decode to the same symbol"
    (doseq [s ['foo 'my.ns/sym '+ '/ 'a.b/c-d?]
            opts profiles]
      (is (= s (boring/decode (boring/encode s opts))) (str (pr-str s) " " (pr-str opts))))))
