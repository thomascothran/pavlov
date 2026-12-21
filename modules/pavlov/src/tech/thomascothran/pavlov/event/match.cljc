(ns tech.thomascothran.pavlov.event.match
  "Pure-EDN event matchers for `:wait-where`, `:block-where`, and `:until-where`.

  Matchers are plain data values evaluated by the open `matches?` multimethod so
  bids stay value-equal (`=`), serializable, and inspectable across JVM Clojure,
  ClojureScript, and Squint without anonymous-closure state explosion in
  `graph/->lts`.

  ## Core Structural Rule

  - **Plain maps** (`{:a {:b 1}}`) perform recursive submap matching: extra keys
    at any level are ignored, and vectors/sets/primitives inside plain maps are
    always literal data values (never operators).
  - **Leaf field & scalar operators** (`:=`, `:<`, `:<=`, `:>`, `:>=`,
    `:member?`) support both 2-arg field form `[op k arg]` (single key `k`,
    never a path vector) and 1-arg scalar/self form `[op arg]` testing the
    current target directly. `:contains?` takes a single key `k`.
  - **Collection quantifiers** (`:some`, `:every`) take a single key `k` and
    an element sub-matcher.
  - **`:at`** (`[:at [k1 k2 ...] sub-matcher]`) is the only operator that takes
    a `get-in` path vector.
  - **Boolean / conditional combinators** (`:and`, `:or`, `:not`, 3-branch
    `:if`) compose plain maps, built-in operators, and custom `defmethod`
    extensions freely.

  Applications can extend `matches?` with custom dispatch tokens or `defrecord`
  types, and optionally extend `matcher-problem` to validate custom operator
  arities, arguments, or nested sub-matchers:

  ```clojure
  (defmethod match/matches? :wire/outside-cutoff?
    [[_ cutoff-hour] event]
    (>= (:submitted-hour-utc event 0) cutoff-hour))

  (defmethod match/matcher-problem :wire/outside-cutoff?
    [matcher]
    (cond
      (not= (count matcher) 2)
      {:reason :invalid-arity :op :wire/outside-cutoff? :expected 1 :actual (dec (count matcher)) :matcher matcher}
      (not (number? (second matcher)))
      {:reason :invalid-cutoff-hour :matcher matcher}))
  ```"
  (:require [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.defaults]
            [tech.thomascothran.pavlov.event.match.internal :as internal
             :refer [not-found-sentinel nan? plain-map? lookupable? field-get]]
            [tech.thomascothran.pavlov.event.match.proto :as proto]))

(defn- valid-number?
  [x]
  (and (number? x)
       (not (nan? x))))

#?(:squint
   (def ^:private squint-ideref-sym (js/Symbol.for "squint.core/IDeref")))

#?(:squint
   (def ^:private squint-deref-sym (js/Symbol.for "squint.core/-deref")))

(defn- map-like-target?
  [target]
  (and (lookupable? target)
       (not (vector? target))
       (not (set? target))))

(defn- field-contains?
  [target k]
  #?(:squint
     (cond
       (internal/plain-js-object? target)
       (js/Object.hasOwn target k)

       (js/Array.isArray target)
       (and (int? k) (>= k 0) (< k (.-length target)))

       (instance? js/Map target)
       (.has target k)

       (or (set? target) (associative? target))
       (contains? target k)

       (lookupable? target)
       (not (identical? not-found-sentinel (get target k not-found-sentinel)))

       :else false)
     :default
     (cond
       (or (associative? target) (set? target))
       (contains? target k)

       (lookupable? target)
       (not (identical? not-found-sentinel (get target k not-found-sentinel)))

       :else false)))

(defn- safe-get-in
  [target path]
  (loop [curr target
         ks (seq path)]
    (if (nil? ks)
      curr
      (if (lookupable? curr)
        (recur (field-get curr (first ks)) (next ks))
        nil))))

(defn- submap-matches?
  [expected target]
  (and (map-like-target? target)
       #?(:squint
          (let [ks (js/Object.keys expected)
                len (.-length ks)]
            (loop [i 0]
              (if (< i len)
                (let [k (aget ks i)
                      v (aget expected k)
                      actual (field-get target k)
                      ok? (if (plain-map? v)
                            (submap-matches? v actual)
                            (= actual v))]
                  (if ok?
                    (recur (inc i))
                    false))
                true)))
          :default
          (reduce-kv (fn [_ k v]
                       (let [actual (field-get target k)
                             ok? (if (plain-map? v)
                                   (submap-matches? v actual)
                                   (= actual v))]
                         (if ok?
                           true
                           (reduced false))))
                     true
                     expected))))

(defn- numeric-matches?
  [cmp matcher target]
  (case (count matcher)
    2 (let [expected (nth matcher 1)]
        (and (valid-number? target)
             (valid-number? expected)
             (cmp target expected)))
    3 (and (lookupable? target)
           (let [actual (field-get target (nth matcher 1))
                 expected (nth matcher 2)]
             (and (valid-number? actual)
                  (valid-number? expected)
                  (cmp actual expected))))
    false))

(defn- coll-member?
  [actual coll]
  (cond
    (set? coll) (contains? coll actual)
    (sequential? coll) (boolean (some #(= actual %) coll))
    :else false))

(defmulti matches?
  "Return true when `target` satisfies event matcher `matcher`.

  Dispatches on:
  - `(first matcher)` when `matcher` is a non-empty vector tuple `[op & args]`
    (excluding reserved `:pavlov/submap` and `:default`, which dispatch to `:default`)
  - `:pavlov/submap` when `matcher` is a plain map (not a `defrecord`)
  - `(type matcher)` otherwise (falling back to `:default` -> `false`)"
  (fn [matcher _target]
    (cond
      (vector? matcher)
      (if (seq matcher)
        (let [op (first matcher)]
          (if (or (= op :pavlov/submap) (= op :default))
            :default
            op))
        :default)

      (plain-map? matcher) :pavlov/submap
      (nil? matcher) nil
      :else (type matcher))))

(defmethod matches? :default
  [_ _]
  false)

(defmethod matches? :pavlov/submap
  [expected target]
  (submap-matches? expected target))

(defmethod matches? :=
  [matcher target]
  (case (count matcher)
    2 (= target (nth matcher 1))
    3 (and (lookupable? target)
           (= (field-get target (nth matcher 1))
              (nth matcher 2)))
    false))

(defmethod matches? :contains?
  [matcher target]
  (if (= (count matcher) 2)
    (field-contains? target (nth matcher 1))
    false))

(defmethod matches? :<
  [matcher target]
  (numeric-matches? < matcher target))

(defmethod matches? :<=
  [matcher target]
  (numeric-matches? <= matcher target))

(defmethod matches? :>
  [matcher target]
  (numeric-matches? > matcher target))

(defmethod matches? :>=
  [matcher target]
  (numeric-matches? >= matcher target))

(defmethod matches? :member?
  [matcher target]
  (case (count matcher)
    2 (coll-member? target (nth matcher 1))
    3 (and (lookupable? target)
           (coll-member? (field-get target (nth matcher 1))
                         (nth matcher 2)))
    false))

(defmethod matches? :and
  [matcher target]
  (loop [ms (next matcher)]
    (if ms
      (if (matches? (first ms) target)
        (recur (next ms))
        false)
      true)))

(defmethod matches? :or
  [matcher target]
  (loop [ms (next matcher)]
    (if ms
      (if (matches? (first ms) target)
        true
        (recur (next ms)))
      false)))

(defmethod matches? :not
  [matcher target]
  (if (= (count matcher) 2)
    (not (matches? (nth matcher 1) target))
    false))

(defmethod matches? :if
  [matcher target]
  (if (= (count matcher) 4)
    (boolean
     (if (matches? (nth matcher 1) target)
       (matches? (nth matcher 2) target)
       (matches? (nth matcher 3) target)))
    false))

(defmethod matches? :at
  [matcher target]
  (if (= (count matcher) 3)
    (let [path (nth matcher 1)]
      (if (and (vector? path) (seq path))
        (boolean (matches? (nth matcher 2)
                           (safe-get-in target path)))
        false))
    false))

(defmethod matches? :some
  [matcher target]
  (if (= (count matcher) 3)
    (let [coll (field-get target (nth matcher 1))
          elem-matcher (nth matcher 2)]
      (boolean
       (and (or (sequential? coll) (set? coll))
            (reduce (fn [_ elem]
                      (if (matches? elem-matcher elem)
                        (reduced true)
                        false))
                    false
                    coll))))
    false))

(defmethod matches? :every
  [matcher target]
  (if (= (count matcher) 3)
    (let [coll (field-get target (nth matcher 1))
          elem-matcher (nth matcher 2)]
      (boolean
       (and (or (sequential? coll) (set? coll))
            (reduce (fn [_ elem]
                      (if (matches? elem-matcher elem)
                        true
                        (reduced false)))
                    true
                    coll))))
    false))

(defn- non-value-equal-value?
  [x]
  #?(:clj (or (instance? java.util.regex.Pattern x)
              (instance? clojure.lang.IDeref x))
     :squint (and (some? x)
                  (or (instance? js/RegExp x)
                      (some? (aget x squint-ideref-sym))
                      (some? (aget x squint-deref-sym))))
     :cljs (or (instance? js/RegExp x)
               (satisfies? IDeref x))))

(defn- impure-reason
  [x]
  (cond
    (fn? x) :fn-in-matcher
    (non-value-equal-value? x) :non-value-equal-in-matcher

    (or (plain-map? x) (record? x) (map? x))
    #?(:squint
       (if (internal/plain-js-object? x)
         (let [ks (js/Object.keys x)
               len (.-length ks)]
           (loop [i 0]
             (when (< i len)
               (let [k (aget ks i)]
                 (or (impure-reason k)
                     (impure-reason (aget x k))
                     (recur (inc i)))))))
         (reduce (fn [_ entry]
                   (when-some [reason (or (impure-reason (first entry))
                                          (impure-reason (second entry)))]
                     (reduced reason)))
                 nil
                 x))
       :default
       (reduce-kv (fn [_ k v]
                    (when-some [reason (or (impure-reason k)
                                           (impure-reason v))]
                      (reduced reason)))
                  nil
                  x))

    (or (sequential? x) (set? x))
    (reduce (fn [_ elem]
              (when-some [reason (impure-reason elem)]
                (reduced reason)))
            nil
            x)

    :else nil))

(defn- registered-matches-dispatch?
  [dispatch-val]
  (and (not= dispatch-val :default)
       (not= dispatch-val :pavlov/submap)
       (let [m (get-method matches? dispatch-val)]
         (and (some? m)
              (not= m (get-method matches? :default))))))

(defmulti matcher-problem
  "Validate `matcher` as a pure-EDN event matcher.

  Returns `nil` when `matcher` is valid, or a descriptive problem map when
  invalid (for example: raw `fn?`, non-value-equal `Pattern`/`IDeref`,
  non-map/non-vector type, unregistered operator, wrong operator arity,
  non-numeric comparison bound, or invalid nested sub-matcher).

  Extensible via `defmethod` using the same dispatch as `matches?`:
  - `(first matcher)` when `matcher` is a non-empty vector tuple `[op & args]`
    (excluding reserved `:default` and `:pavlov/submap`)
  - `:pavlov/submap` when `matcher` is a plain map (not a `defrecord`)
  - `(type matcher)` otherwise

  Custom operators registered on `matches?` work out of the box without
  implementing `matcher-problem` (falling back to `:default`, which verifies
  the operator is registered on `matches?` and rejects impure values).
  Implement a matching `matcher-problem` method to add custom arity checks,
  argument validation, or recursive sub-matcher validation."
  (fn [matcher]
    (cond
      (fn? matcher) ::invalid-matcher-type

      (vector? matcher)
      (if (seq matcher)
        (let [op (first matcher)]
          (if (or (= op :default) (= op :pavlov/submap))
            ::reserved-matcher-op
            op))
        ::empty-matcher-vector)

      (plain-map? matcher) :pavlov/submap
      (nil? matcher) nil
      :else (type matcher))))

(defn- check-sub-matchers
  [op sub-matchers]
  (loop [ms (seq sub-matchers)
         idx 0]
    (when ms
      (if-some [problem (matcher-problem (first ms))]
        {:reason :invalid-sub-matcher
         :op op
         :arg-index idx
         :cause problem}
        (recur (next ms) (inc idx))))))

(defn- numeric-comparator-problem
  [op matcher]
  (let [n (count matcher)]
    (case n
      2 (let [bound (nth matcher 1)]
          (if-some [reason (impure-reason bound)]
            {:reason reason :op op :matcher matcher}
            (when-not (valid-number? bound)
              {:reason :invalid-numeric-bound :op op :bound bound :matcher matcher})))
      3 (let [k (nth matcher 1)
              bound (nth matcher 2)]
          (if-some [reason (or (impure-reason k) (impure-reason bound))]
            {:reason reason :op op :matcher matcher}
            (when-not (valid-number? bound)
              {:reason :invalid-numeric-bound :op op :bound bound :matcher matcher})))
      {:reason :invalid-arity :op op :expected #{1 2} :actual (dec n) :matcher matcher})))

(defn- collection-quantifier-problem
  [op matcher]
  (let [n (count matcher)]
    (cond
      (not= n 3)
      {:reason :invalid-arity :op op :expected 2 :actual (dec n) :matcher matcher}
      :else
      (if-some [reason (impure-reason (nth matcher 1))]
        {:reason reason :op op :matcher matcher}
        (when-some [problem (matcher-problem (nth matcher 2))]
          {:reason :invalid-sub-matcher :op op :cause problem :matcher matcher})))))

(defmethod matcher-problem :default
  [matcher]
  (cond
    (fn? matcher)
    {:reason :invalid-matcher-type
     :matcher matcher}

    (vector? matcher)
    (if (zero? (count matcher))
      {:reason :empty-matcher-vector
       :matcher matcher}
      (let [op (first matcher)]
        (cond
          (or (nil? op)
              (= op :default)
              (= op :pavlov/submap))
          {:reason :unknown-matcher-op
           :op op
           :matcher matcher}

          :else
          (if-some [op-reason (impure-reason op)]
            {:reason op-reason
             :op op
             :matcher matcher}
            (if (registered-matches-dispatch? op)
              (when-some [arg-reason (reduce (fn [_ arg]
                                               (when-some [r (impure-reason arg)]
                                                 (reduced r)))
                                             nil
                                             (next matcher))]
                {:reason arg-reason
                 :op op
                 :matcher matcher})
              {:reason :unknown-matcher-op
               :op op
               :matcher matcher})))))

    (registered-matches-dispatch? (if (nil? matcher) nil (type matcher)))
    (when-some [reason (impure-reason matcher)]
      {:reason reason
       :matcher matcher})

    :else
    {:reason :invalid-matcher-type
     :matcher matcher}))

(defmethod matcher-problem :pavlov/submap
  [matcher]
  (when-some [reason (impure-reason matcher)]
    {:reason reason
     :matcher matcher}))

(defmethod matcher-problem :=
  [matcher]
  (let [n (count matcher)]
    (case n
      2 (when-some [reason (impure-reason (nth matcher 1))]
          {:reason reason :op := :matcher matcher})
      3 (when-some [reason (or (impure-reason (nth matcher 1))
                               (impure-reason (nth matcher 2)))]
          {:reason reason :op := :matcher matcher})
      {:reason :invalid-arity :op := :expected #{1 2} :actual (dec n) :matcher matcher})))

(defmethod matcher-problem :contains?
  [matcher]
  (let [n (count matcher)]
    (if (not= n 2)
      {:reason :invalid-arity :op :contains? :expected 1 :actual (dec n) :matcher matcher}
      (when-some [reason (impure-reason (nth matcher 1))]
        {:reason reason :op :contains? :matcher matcher}))))

(defmethod matcher-problem :<
  [matcher]
  (numeric-comparator-problem :< matcher))

(defmethod matcher-problem :<=
  [matcher]
  (numeric-comparator-problem :<= matcher))

(defmethod matcher-problem :>
  [matcher]
  (numeric-comparator-problem :> matcher))

(defmethod matcher-problem :>=
  [matcher]
  (numeric-comparator-problem :>= matcher))

(defmethod matcher-problem :member?
  [matcher]
  (let [n (count matcher)]
    (case n
      2 (let [coll (nth matcher 1)]
          (if-not (or (set? coll) (sequential? coll))
            {:reason :invalid-member-coll :op :member? :coll coll :matcher matcher}
            (when-some [reason (impure-reason coll)]
              {:reason reason :op :member? :matcher matcher})))
      3 (let [k (nth matcher 1)
              coll (nth matcher 2)]
          (if-some [k-reason (impure-reason k)]
            {:reason k-reason :op :member? :matcher matcher}
            (if-not (or (set? coll) (sequential? coll))
              {:reason :invalid-member-coll :op :member? :coll coll :matcher matcher}
              (when-some [coll-reason (impure-reason coll)]
                {:reason coll-reason :op :member? :matcher matcher}))))
      {:reason :invalid-arity :op :member? :expected #{1 2} :actual (dec n) :matcher matcher})))

(defmethod matcher-problem :and
  [matcher]
  (check-sub-matchers :and (next matcher)))

(defmethod matcher-problem :or
  [matcher]
  (check-sub-matchers :or (next matcher)))

(defmethod matcher-problem :not
  [matcher]
  (let [n (count matcher)]
    (if (not= n 2)
      {:reason :invalid-arity :op :not :expected 1 :actual (dec n) :matcher matcher}
      (when-some [problem (matcher-problem (nth matcher 1))]
        {:reason :invalid-sub-matcher :op :not :cause problem :matcher matcher}))))

(defmethod matcher-problem :if
  [matcher]
  (let [n (count matcher)]
    (if (not= n 4)
      {:reason :invalid-arity :op :if :expected 3 :actual (dec n) :matcher matcher}
      (check-sub-matchers :if (next matcher)))))

(defmethod matcher-problem :at
  [matcher]
  (let [n (count matcher)]
    (cond
      (not= n 3)
      {:reason :invalid-arity :op :at :expected 2 :actual (dec n) :matcher matcher}
      (not (and (vector? (nth matcher 1))
                (seq (nth matcher 1))))
      {:reason :invalid-at-path :op :at :path (nth matcher 1) :matcher matcher}
      :else
      (if-some [reason (impure-reason (nth matcher 1))]
        {:reason reason :op :at :matcher matcher}
        (when-some [problem (matcher-problem (nth matcher 2))]
          {:reason :invalid-sub-matcher :op :at :cause problem :matcher matcher})))))

(defmethod matcher-problem :some
  [matcher]
  (collection-quantifier-problem :some matcher))

(defmethod matcher-problem :every
  [matcher]
  (collection-quantifier-problem :every matcher))

(def default-matcher
  "Default `EventMatcher` delegating to the open `matches?` and
  `matcher-problem` multimethods."
  (reify proto/EventMatcher
    (matches? [_ matcher event]
      (matches? matcher event))
    (matcher-problem [_ matcher]
      (matcher-problem matcher))))

(defn valid-matcher?
  "Return true when `matcher` is a valid pure-EDN event matcher."
  ([matcher]
   (nil? (matcher-problem matcher)))
  ([matcher opts]
   (let [event-matcher (or (:event-matcher opts) default-matcher)]
     (nil? (proto/matcher-problem event-matcher matcher)))))

(defn- valid-where-map-container?
  [x]
  #?(:squint (or (internal/plain-js-object? x)
                 (instance? js/Map x))
     :default (plain-map? x)))

(defn- invalid-event-type-key?
  [k]
  (or (nil? k)
      (plain-map? k)
      (record? k)
      (map? k)
      (some? (impure-reason k))
      (not= k (event/type k))))

(defn where-map-problem
  "Validate an optional `{event-type matcher}` map.

  Returns `nil` when `where-map` is `nil` or valid, or a descriptive problem
  map when invalid.

  Optional `opts` supports:
  - `:event-matcher` - `EventMatcher` implementation (defaults to `default-matcher`)"
  ([where-map]
   (where-map-problem where-map nil))
  ([where-map opts]
   (when (some? where-map)
     (if-not (valid-where-map-container? where-map)
       {:reason :where-must-be-map
        :value where-map}
       (let [event-matcher (or (:event-matcher opts) default-matcher)
             check-entry (fn [event-type matcher]
                           (if (invalid-event-type-key? event-type)
                             {:reason :invalid-event-type-key
                              :event-type event-type}
                             (when-some [problem (proto/matcher-problem event-matcher matcher)]
                               (assoc problem :event-type event-type))))]
         #?(:squint
            (if (internal/plain-js-object? where-map)
              (let [ks (js/Object.keys where-map)
                    len (.-length ks)]
                (loop [i 0]
                  (when (< i len)
                    (let [k (aget ks i)]
                      (or (check-entry k (aget where-map k))
                          (recur (inc i)))))))
              (reduce (fn [_ entry]
                        (when-some [problem (check-entry (first entry) (second entry))]
                          (reduced problem)))
                      nil
                      where-map))
            :default
            (reduce-kv (fn [_ event-type matcher]
                         (when-some [problem (check-entry event-type matcher)]
                           (reduced problem)))
                       nil
                       where-map)))))))

(defn validate-where-map!
  "Validate an optional `{event-type matcher}` map, returning it or throwing
  `ex-info`.

  Intended for synchronous callers outside a bprogram (such as `match/where`).
  Invalid matchers emitted by running bthreads are caught during notification
  and converted into `:pavlov/invalid-bid-matcher` events."
  ([where-map]
   (validate-where-map! where-map nil nil))
  ([where-map context]
   (validate-where-map! where-map context nil))
  ([where-map context opts]
   (if-some [problem (where-map-problem where-map opts)]
     (throw (ex-info "Invalid event matcher map"
                     (merge {:problem problem
                             :where where-map}
                            context)))
     where-map)))

(defn- flatten-or-matchers
  [matchers]
  (let [step (fn step [acc ms]
               (reduce (fn [acc m]
                         (cond
                           (nil? m) acc
                           (and (vector? m) (= :or (first m)))
                           (step acc (next m))
                           :else
                           (conj acc m)))
                       acc
                       ms))]
    (step [] matchers)))

(defn any-of
  "Combine `matchers` with logical OR, flattening nested `[:or ...]` forms
  and deduplicating equal matchers while preserving first-seen order.

  Returns `nil` when empty, the single matcher when one remains, or
  `[:or m1 m2 ...]` when two or more distinct matchers remain."
  [matchers]
  (let [flat (flatten-or-matchers matchers)
        deduped #?(:squint
                   (reduce (fn [acc m]
                             (if (some #(= m %) acc)
                               acc
                               (conj acc m)))
                           []
                           flat)
                   :default
                   (loop [ms (seq flat)
                          seen #{}
                          acc []]
                     (if ms
                       (let [m (first ms)]
                         (if (contains? seen m)
                           (recur (next ms) seen acc)
                           (recur (next ms) (conj seen m) (conj acc m))))
                       acc)))]
    (case (count deduped)
      0 nil
      1 (first deduped)
      (into [:or] deduped))))

(defn combine-matchers
  "Combine two event matchers for the same event type using logical OR,
  flattening nested `[:or ...]` forms and avoiding duplication."
  [m1 m2]
  (any-of [m1 m2]))

(defn where
  "Return a predicate function matching events whose `event/type` equals
  `event-type` and whose value satisfies `matcher`.

  Eagerly validates `{event-type matcher}` via `validate-where-map!`,
  throwing `ex-info` immediately on invalid event types or matchers.

  Optional `opts` supports:
  - `:event-matcher` - `EventMatcher` implementation (defaults to
    `default-matcher`)

  Intended for APIs that accept event predicate functions alongside event
  types, such as `nav/to`, `nav/follow`, and `pavlov.test/scenario`."
  ([event-type matcher]
   (where event-type matcher nil))
  ([event-type matcher opts]
   (let [where-map #?(:squint (js/Map. [[event-type matcher]])
                      :default {event-type matcher})
         event-matcher (or (:event-matcher opts) default-matcher)]
     (validate-where-map! where-map {:source :event.match/where} opts)
     (fn [event]
       (and (= event-type (event/type event))
            (internal/safe-matches? event-matcher matcher event nil event-type))))))
