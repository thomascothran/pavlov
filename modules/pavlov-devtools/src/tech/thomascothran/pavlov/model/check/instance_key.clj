(ns tech.thomascothran.pavlov.model.check.instance-key
  "Tell bthread instances apart by what they closed over.

  `b/state` is only the mutable part of a bthread. The rest of what decides
  its behavior is captured when it is built:

  ```clojure
  (fn [{order :event}]
    {:bid {:bthreads {:shipping (make-shipping order)}}})
  ```

  Two `:shipping` bthreads spawned for different orders can have the same
  `b/state` (the same step of the same scenario) and the same bid, and still
  go on to do different things. A state key without the captured order merges
  them, and only one of the two futures is explored.

  `instance-key` describes a bthread by the classes of the functions it is
  made of and the values they captured, recursively. Instances with equal keys
  and equal `b/state` behave the same. Instances with different keys may
  behave the same too, for example when they captured a function that was
  created twice in different places; they are then explored separately."
  (:require [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread.proto])
  (:import [java.lang.reflect Field Modifier]
           [java.util HashMap IdentityHashMap]
           [java.util.concurrent ConcurrentHashMap]))

(set! *warn-on-reflection* true)

(def ^:private max-seq-length
  "Longer (perhaps infinite) uncounted sequences are compared by identity."
  1000)

(def ^:private ^ConcurrentHashMap class->fields (ConcurrentHashMap.))

(defn- instance-fields
  [^Class c]
  (or (.get class->fields c)
      (let [fields (into []
                         (comp (take-while some?)
                               (mapcat (fn [^Class c] (.getDeclaredFields c)))
                               (remove (fn [^Field f]
                                         (Modifier/isStatic (.getModifiers f))))
                               ;; Caches in clojure.lang.AFunction and RestFn
                               (remove (fn [^Field f]
                                         (contains? #{"__methodImplCache" "__meta"}
                                                    (.getName f))))
                               (map (fn [^Field f] (doto f (.setAccessible true)))))
                         (iterate (fn [^Class c] (some-> c .getSuperclass)) c))]
        (.put class->fields c fields)
        fields)))

(defn- code?
  [x]
  (or (fn? x)
      (instance? tech.thomascothran.pavlov.bthread.proto.BThread x)))

(defn- mutable-ref?
  "Mutable references hold a bthread's state, which `b/state` reports."
  [x]
  (or (instance? clojure.lang.Volatile x)
      (instance? clojure.lang.ARef x)))

(defn- describe
  [x ^IdentityHashMap path]
  (cond
    (or (nil? x) (keyword? x) (string? x) (number? x) (symbol? x) (var? x))
    x

    (mutable-ref? x)
    ::ref

    (or (code? x) (coll? x))
    (if (.containsKey path x)
      ::cycle
      (do
        (.put path x x)
        (let [described
              (cond
                (record? x)
                [::record (class x)
                 (into {} (map (fn [[k v]] [k (describe v path)])) x)]

                (map? x)
                (into {} (map (fn [[k v]] [(describe k path) (describe v path)])) x)

                (set? x)
                (into #{} (map #(describe % path)) x)

                (and (sequential? x)
                     (or (counted? x)
                         (<= (bounded-count (inc max-seq-length) x) max-seq-length)))
                (mapv #(describe % path) x)

                (code? x)
                (into [::code (class x)]
                      (map (fn [^Field f] (describe (.get f x) path)))
                      (instance-fields (class x)))

                :else x)]
          (.remove path x)
          described)))

    :else x))

(defn instance-key
  "A value that is equal for two bthread instances only if they are made of
  the same code and captured equal values. Nil for a bthread that is its own
  state, such as a plain map."
  [bthread]
  (when-not (identical? bthread (b/state bthread))
    (describe bthread (IdentityHashMap.))))

(defn interning-instance-key
  "A version of `instance-key` that returns a small id for each distinct key,
  which is cheap to hash and compare in a state key. The ids mean nothing
  outside the function that gave them."
  []
  (let [ids (HashMap.)]
    (fn [bthread]
      (when-some [k (instance-key bthread)]
        (or (.get ids k)
            (let [id (long (.size ids))]
              (.put ids k id)
              id))))))
