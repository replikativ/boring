(ns boring.verify
  "Whether encoded bytes hold the value they were made of.

  For a writer that keeps the only copy: an error of the codec is found while
  the value still exists, not at the next read.

      (verify! (boring/encode v opts) v opts)"
  (:require [boring.core :as boring]
            [boring.data :as data])
  #?@(:jolt [] :clj [(:import (org.replikativ.boring TagRegistry TagRegistry$TagWriter))]))

(declare same?)

(defn- payload
  "`[tag payload]` as the write handler registered for `x` makes it, or nil."
  [registry x]
  (when registry
    #?(:jolt (when-let [{:keys [tag writer]} (get-in registry [:writers (class x)])] [tag (writer x)])
       :clj  (when-let [^TagRegistry$TagWriter w (.writerFor ^TagRegistry registry (class x))]
               [(.-tag w) ((.-fn w) x)])
       :cljs (when-let [h (get-in registry [:writers (type x)])] [(:tag h) ((:fn h) x)]))))

(defn- frame
  "`[name payload]` of a value that is still a tag 27 frame, or nil."
  [x]
  (cond (data/unknown-record? x) [(data/record-type x) (data/frame-payload x)]
        (tagged-literal? x) [(str (:tag x)) (:form x)]))

(defn- same-tagged? [ctx tag content b]
  (if (data/tagged-value? b)
    (and (= tag (:tag b)) (same? ctx content (:value b)))
    (let [[nm argument] (frame b)]
      (or (nil? nm) (not= 27 tag)
          (and (= (str (first content)) nm) (same? ctx (second content) argument))))))

(defn- same-items? [ctx a b]
  (and (= (count a) (count b))
       (let [b (if (vector? b) b (vec b))]
         (some? (reduce (fn [i x] (if (same? ctx x (nth b i)) (inc i) (reduced nil))) 0 a)))))

(defn- found-by-value?
  "Whether equal ones of these are equal as a key, before and after."
  [x]
  (or (nil? x) (string? x) (keyword? x) (symbol? x) (boolean? x) (int? x)))

(defn- same-map? [ctx a b]
  (and (= (count a) (count b))
       (every? (fn [e]
                 (let [k (key e) v (get b k ::none)]
                   (if (= ::none v) (not (found-by-value? k)) (same? ctx (val e) v))))
               a)))

(defn- same-number? [a b]
  (or (= a b)
      #?(:cljs (and (number? a) (number? b) (js/isNaN a) (js/isNaN b))
         :default (and (number? b) (or (== a b) (and (not (== a a)) (not (== b b))))))))

#?(:cljs nil
   :default
   (defn- same-array? [ctx a b]
     (cond (not= (class a) (class b)) true
           (bytes? a) (java.util.Arrays/equals ^bytes a ^bytes b)
           #?@(:jolt []
               :clj [(instance? (Class/forName "[J") a) (java.util.Arrays/equals ^longs a ^longs b)
                     (instance? (Class/forName "[D") a) (java.util.Arrays/equals ^doubles a ^doubles b)])
           :else (same-items? ctx (seq a) (vec b)))))

(defn- same?
  "False when `b`, read without handlers, is not what `a` is written as. True
  for what this cannot tell: it must not refuse a value that is all right."
  [{:keys [registry] :as ctx} a b]
  (cond
    (identical? a b) true
    (or (string? a) (keyword? a) (symbol? a) (boolean? a) (nil? a)) (= a b)
    (number? a) (same-number? a b)
    #?@(:cljs [(instance? data/Float64 a) (same-number? (.-x ^data/Float64 a) b)])
    :else
    (if-let [[tag content] (payload registry a)]
      (same-tagged? ctx tag content b)
      (cond
        (data/tagged-value? a) (same-tagged? ctx (:tag a) (:value a) b)
        (frame a) (same-tagged? ctx 27 (frame a) b)
        (record? a) (let [[_ fields] (frame b)] (or (nil? fields) (same-map? ctx a fields)))
        (or (map? a) #?(:cljs false :default (instance? java.util.Map a))) (and (map? b) (same-map? ctx a b))
        (or (set? a) #?(:cljs false :default (instance? java.util.Set a)))
        (and (set? b) (= (count a) (count b))
             (every? #(or (contains? b %) (not (found-by-value? %))) a))
        (or (sequential? a) #?(:cljs (array? a) :default (instance? java.util.List a)))
        (and (sequential? b) (same-items? ctx a b))
        (uuid? a) (= a b)
        #?@(:cljs [(inst? a) (or (not (inst? b)) (= a b))
                   (instance? js/Uint8Array a) (and (instance? js/Uint8Array b) (same-items? ctx (array-seq a) (array-seq b)))]
            :default [(.isArray (class a)) (same-array? ctx a b)
                      (or (instance? java.time.LocalDate a) (instance? java.time.Duration a)
                          (instance? java.time.Period a) (instance? java.net.URI a) (char? a)
                          (instance? java.time.Instant a)) (= a b)
                      (instance? java.time.Instant b) (or (not (instance? java.util.Date a))
                                                          (= (inst-ms a) (inst-ms b)))])
        :else true))))

(defn verify!
  "`bs`, if it is an encoding of `v` made with `opts`. Otherwise throws
  `:boring/verification-failed`.

  Finds bytes that cannot be read, and bytes that are read as something else.
  Custom types are compared by what their write handler makes of them, so it
  runs once more; no read handler runs. Not found is a part that a write handler
  leaves out, an error in a read handler, and a difference in metadata or in a
  type unknown here. Costs about as much as `encode`, twice for custom types."
  ([bs v] (verify! bs v nil))
  ([bs v {:keys [registry] :as opts}]
   (let [fail (fn [message cause]
                (throw (ex-info (str "boring: verification failed: " message)
                                {:type :boring/verification-failed} cause)))
         plain (-> opts
                   (dissoc :registry :on-unknown-record :tolerate-unknown-tags :date-type :auto-construct-records?)
                   (assoc :instant-type #?(:cljs :date :default :instant)))
         back (try (boring/decode bs plain)
                   (catch #?(:cljs :default :default Exception) e
                     ;; A write handler may give one of boring's own tags a
                     ;; content that only its read handler knows.
                     (when-not (and registry
                                    (try (boring/decode bs opts) true
                                         (catch #?(:cljs :default :default Exception) _ false)))
                       (fail (str "the bytes cannot be read: " (ex-message e)) e))
                     ::by-handler))]
     (when-not (or (= ::by-handler back) (same? {:registry registry} v back))
       (fail "the bytes are read as another value" nil))
     bs)))
