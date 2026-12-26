(ns boring.verify-test
  (:require [boring.core :as boring]
            [boring.verify :refer [verify!]]
            [clojure.test :refer [deftest is testing]]))

(deftype Point [x y])
(defrecord Row [a])

(defn- octets [xs]
  #?(:cljs (js/Uint8Array. (into-array xs)) :default (byte-array xs)))

(defn- failure [f]
  (try (f) nil (catch #?(:cljs :default :default Exception) e (:type (ex-data e)))))

(defn- point-registry [write read]
  (boring/register-tag (boring/tag-registry) 60001 Point write read))

(def ^:private values
  [nil true 0 -1 300 1.5 ##NaN "" "abc" :a :a/b (keyword "a/b" "c") 'x/y
   [] [1 2 3] '(1 2) (map inc (range 3)) {} {:a 1} (zipmap (range 40) (range 40)) (into (array-map) (map #(vector % %)) (range 40 0 -1))
   #{} #{1 2} (set (range 40)) (sorted-map 2 1 1 2) (sorted-set 3 1) {[1 2] {:a ##NaN}} #{[1] {:a 1}} {nil nil}
   #uuid "00000000-0000-0000-0000-000000000001" #inst "2020-01-01T00:00:00.123" (tagged-literal 'a/b [1]) (->Row [1 2])
   (with-meta [1] {:m 1}) (vec (repeat 30 {:a 1 :b "x"})) (ex-info "a" {:b 1}) (octets [1 2])
   #?@(:cljs []
       :default [1/3 1.50M 123456789012345678901234567890N \a (int 1) (float 1.5) (long-array [1 2]) (double-array [1 ##NaN]) (object-array [1 [2]])
                 (into-array String ["a" nil]) {(byte-array [1]) 1} (java.time.LocalDate/of 2020 1 1) (java.time.Duration/ofSeconds 1 5)
                 (java.time.Instant/ofEpochSecond 1 5) (java.util.Date. -1)])
   #?@(:cljs [] :jolt [] :default [(java.util.ArrayList. [1 2]) (java.util.HashMap. {1 2}) (java.util.HashSet. [1 2]) (java.sql.Date. 0)
                                   (into-array [(double-array [1 2]) (double-array [3 4])]) (java.math.BigInteger/valueOf 5) #"a" (Exception. "x")])])

(def ^:private option-sets
  [nil {:stringref false} {:shapes true} {:profile :archival} {:profile :canonical} {:profile :interop}
   {:incl-metadata? false} {:float-policy :shortest} {:seqs false :instants false}])

(deftest every-value-passes
  (doseq [opts option-sets v (conj values (vec values))]
    (is (some? (verify! (boring/encode v opts) v opts)) (pr-str opts v))))

(deftest another-value-is-noticed
  (doseq [[v other] [[1 2] ["a" "b"] [:a "a"] [nil false] [[1 2] [1 3]] [[1 2] [1]] [{:a 1} {:a 2}] [{:a 1} {:b 1}] [#{1 2} #{1 3}]
                     [{:a {:b [1 #{:c}]}} {:a {:b [1 #{:d}]}}] [(->Row 1) (->Row 2)] [(tagged-literal 'a/b 1) (tagged-literal 'a/c 1)]
                     [#inst "2020" #inst "2021"] [(octets [1]) (octets [2])] [(with-meta [1] {:m 1}) [2]] [[1] nil] [{:a 1} [:a 1]]
                     #?@(:cljs [] :default [[(long-array [1]) (long-array [2])] [(java.time.Instant/ofEpochSecond 1 5) (java.time.Instant/ofEpochSecond 1 6)]])]
          opts option-sets]
    (is (= :boring/verification-failed (failure #(verify! (boring/encode other opts) v opts))) (pr-str opts v other)))
  (let [bs (boring/encode ["abc" 1])]
    (is (= :boring/verification-failed (failure #(verify! #?(:cljs (.slice bs 0 3) :default (java.util.Arrays/copyOf ^bytes bs 3)) ["abc" 1]))))))

(deftest custom-types-are-compared-as-written
  (let [reads (atom 0)
        opts {:registry (point-registry (fn [^Point p] [(.-x p) (.-y p)]) (fn [[x y]] (swap! reads inc) (->Point x y)))}
        bs (boring/encode {:p [(->Point 1 2)]} opts)]
    (is (some? (verify! bs {:p [(->Point 1 2)]} opts)))
    (is (= :boring/verification-failed (failure #(verify! bs {:p [(->Point 1 3)]} opts))))
    (is (zero? @reads) "no read handler runs"))
  (testing "a content of its own for a tag of boring"
    (let [write (fn [^Point p] (.-x p))
          with-reader (boring/register-tag (boring/tag-registry) 4 Point write #(->Point % 0))
          without (boring/register-tag (boring/tag-registry) 4 Point write nil)
          p (->Point "x" 0)]
      (is (some? (verify! (boring/encode p {:registry with-reader}) p {:registry with-reader})))
      (is (= :boring/verification-failed
             (failure #(verify! (boring/encode p {:registry without}) p {:registry without})))))))
