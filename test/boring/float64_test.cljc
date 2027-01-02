(ns boring.float64-test
  "`boring.data/float64` gives the same bytes on both platforms."
  (:require #?(:clj  [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer-macros [deftest is testing]])
            [boring.core :as boring]
            [boring.data :as data]
            [boring.verify :as verify]))

(defn- hex [bs]
  (apply str (map #(let [b (bit-and % 0xff)]
                     (str (nth "0123456789abcdef" (quot b 16)) (nth "0123456789abcdef" (rem b 16))))
                  (vec bs))))

(deftest an-integral-number-can-be-written-as-a-float
  (doseq [[x shortest] [[0 "f90000"] [1 "f93c00"] [-2 "f9c000"] [100000 "fa47c35000"]
                        [16777217 "fb4170000010000000"] [1.5 "f93e00"] [0.1 "fb3fb999999999999a"]]]
    (testing (str x)
      (is (= shortest (hex (boring/encode (data/float64 x) {:stringref false :float-policy :shortest}))))
      (is (== x (boring/decode (boring/encode (data/float64 x)))))))
  (is (= "fb3ff0000000000000" (hex (boring/encode (data/float64 1) {:stringref false :float-policy :preserve-width}))))
  (testing "inside other values, and equal to one of the same number"
    (is (= "82f93c0001" (hex (boring/encode [(data/float64 1) 1] {:stringref false :float-policy :shortest}))))
    (is (= (data/float64 1) (data/float64 1))))
  (testing "and verified"
    (let [bs (boring/encode [(data/float64 1)])
          refused? #(= :boring/verification-failed
                       (try (verify/verify! bs %) nil (catch #?(:clj Exception :cljs :default) e (:type (ex-data e)))))]
      (is (not (refused? [(data/float64 1)])))
      (is (refused? [(data/float64 2)]))))
  #?(:cljs (is (= :boring/unsupported-type
                  (try (data/float64 "1") nil (catch :default e (:type (ex-data e))))))))
