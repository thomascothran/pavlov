(ns tech.thomascothran.pavlov.bprogram.where-index
  "Internal O(1) acceleration index for conditional `:wait-where` and
  `:block-where` event matchers.

  Partitions matchers per event type into:
  - `:by-kv`   - `{field-key {bucket-val {bthread-name matcher}}}` for flat
                 scalar plain-map matchers and 2-arg `[:= k v]` matchers.
  - `:general` - `{bthread-name matcher}` for range/boolean/nested/custom
                 matchers that cannot be narrowed by a single scalar equality.

  Empty buckets and empty event-type entries are pruned upward on removal so
  an index with no active matchers is always equal to `(empty-index)` (`{}`).

  When a custom `EventMatcher` (neither `nil` nor `identical?` to
  `match/default-matcher`) is supplied at query time, the index evaluates all
  registered matchers for the event type rather than assuming default plain-map
  equality semantics."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.internal :as match-internal
             :refer [not-found-sentinel nan? plain-map? lookupable? field-get]]))

(defn- own-get
  [m k]
  #?(:squint (when (and (some? m) (js/Object.hasOwn m k))
               (aget m k))
     :default (get m k)))

(defn- map-empty?
  [m]
  (or (nil? m)
      #?(:squint (cond
                   (match-internal/plain-js-object? m)
                   (zero? (.-length (js/Object.keys m)))

                   (instance? js/Map m)
                   (zero? (.-size m))

                   :else
                   (empty? m))
         :default (zero? (count m)))))

(defn- assoc-or-dissoc
  [m k v]
  (if (map-empty? v)
    (dissoc m k)
    (assoc m k v)))

(defn- reduce-map
  [f init m]
  #?(:squint
     (if (match-internal/plain-js-object? m)
       (let [ks (js/Object.keys m)
             len (.-length ks)]
         (loop [i 0
                acc init]
           (if (< i len)
             (let [k (aget ks i)
                   res (f acc k (aget m k))]
               (if (reduced? res)
                 (unreduced res)
                 (recur (inc i) res)))
             acc)))
       (reduce (fn [acc entry]
                 (f acc (first entry) (second entry)))
               init
               m))
     :default
     (reduce-kv f init m)))

(defn- indexable-scalar?
  [v]
  #?(:squint
     (or (string? v)
         (and (number? v) (not (nan? v)))
         (boolean? v))
     :default
     (or (keyword? v)
         (string? v)
         (and (number? v) (not (nan? v)))
         (boolean? v)
         (symbol? v)
         (uuid? v))))

(defn- val->bucket-key
  [v]
  #?(:clj (if (instance? Float v) (double v) v)
     :squint
     (cond
       (string? v) (str "s:" v)
       (number? v) (str "n:" (+ 0 v))
       (boolean? v) (if v "b:t" "b:f")
       :else nil)
     :default v))

#?(:squint nil
   :default
   (defn- key-before?
     [k ks best-k best-ks]
     (let [c (compare ks best-ks)]
       (or (< c 0)
           (and (zero? c)
                (< (compare (pr-str k) (pr-str best-k)) 0))))))

(defn- pick-canonical-kv
  [m]
  #?(:squint
     (let [ks (js/Object.keys m)
           len (.-length ks)]
       (loop [i 0
              best-k nil
              best-v nil]
         (if (< i len)
           (let [k (aget ks i)
                 v (aget m k)]
             (if (and (string? k)
                      (not= k "__proto__")
                      (indexable-scalar? v)
                      (or (nil? best-k)
                          (< k best-k)))
               (recur (inc i) k v)
               (recur (inc i) best-k best-v)))
           (when (some? best-k)
             [best-k best-v]))))
     :default
     (let [best (reduce-kv
                 (fn [acc k v]
                   (cond
                     (not (indexable-scalar? v)) acc
                     (nil? acc) [k v (str k)]
                     :else (let [ks (str k)]
                             (if (key-before? k ks (nth acc 0) (nth acc 2))
                               [k v ks]
                               acc))))
                 nil
                 m)]
       (when best
         [(nth best 0) (nth best 1)]))))

(defn index-kv
  "Extract a canonical discriminating `[k v]` pair from `matcher` for O(1)
  `:by-kv` indexing, or `nil` when `matcher` must be stored in `:general`."
  [matcher]
  (cond
    (plain-map? matcher)
    (pick-canonical-kv matcher)

    (and (vector? matcher)
         (= 3 (count matcher))
         (= := (nth matcher 0)))
    (let [k (nth matcher 1)
          v (nth matcher 2)]
      (when (and #?(:squint (and (string? k) (not= k "__proto__"))
                    :default true)
                 (indexable-scalar? v))
        [k v]))

    :else nil))

(defn empty-index
  "Return an empty conditional matcher index."
  []
  {})

(defn- add-by-kv-entry
  [entry k vk bthread-name matcher]
  (let [by-kv (or (own-get entry :by-kv) {})
        val-map (or (own-get by-kv k) {})
        bucket (or (own-get val-map vk) {})]
    (assoc entry :by-kv
           (assoc by-kv k
                  (assoc val-map vk
                         (assoc bucket bthread-name matcher))))))

(defn- add-entry
  [index event-type bthread-name matcher]
  (let [entry (or (own-get index event-type) {})
        entry' (if-let [kv (index-kv matcher)]
                 (add-by-kv-entry entry (nth kv 0) (val->bucket-key (nth kv 1)) bthread-name matcher)
                 (assoc entry :general
                        (assoc (or (own-get entry :general) {}) bthread-name matcher)))]
    (assoc index event-type entry')))

(defn- remove-by-kv-entry
  [entry k vk bthread-name]
  (let [by-kv (own-get entry :by-kv)
        val-map (when by-kv (own-get by-kv k))
        bucket (when val-map (own-get val-map vk))]
    (if-not bucket
      entry
      (let [bucket' (dissoc bucket bthread-name)
            val-map' (assoc-or-dissoc val-map vk bucket')
            by-kv' (assoc-or-dissoc by-kv k val-map')]
        (assoc-or-dissoc entry :by-kv by-kv')))))

(defn- remove-general-entry
  [entry bthread-name]
  (if-let [general (own-get entry :general)]
    (assoc-or-dissoc entry :general (dissoc general bthread-name))
    entry))

(defn- remove-entry
  [index event-type bthread-name matcher]
  (if-let [entry (own-get index event-type)]
    (let [entry' (if-let [kv (index-kv matcher)]
                   (remove-by-kv-entry entry (nth kv 0) (val->bucket-key (nth kv 1)) bthread-name)
                   (remove-general-entry entry bthread-name))]
      (assoc-or-dissoc index event-type entry'))
    index))

(defn- bid-where-map
  [bid where-key]
  (when bid
    (case where-key
      :wait-where (bid/wait-where bid)
      :block-where (bid/block-where bid))))

(defn add-bid
  "Add all `[event-type matcher]` entries from `bid`'s `where-key`
  (`:wait-where` or `:block-where`) for `bthread-name` into `index`."
  [index bthread-name bid where-key]
  (let [index (or index {})
        where-map (bid-where-map bid where-key)]
    (if (map-empty? where-map)
      index
      (reduce-map (fn [acc event-type matcher]
                    (add-entry acc event-type bthread-name matcher))
                  index
                  where-map))))

(defn remove-bid
  "Remove all `[event-type matcher]` entries from `bid`'s `where-key`
  (`:wait-where` or `:block-where`) for `bthread-name` from `index`."
  [index bthread-name bid where-key]
  (let [index (or index {})
        where-map (when-not (map-empty? index)
                    (bid-where-map bid where-key))]
    (if (map-empty? where-map)
      index
      (reduce-map (fn [acc event-type matcher]
                    (remove-entry acc event-type bthread-name matcher))
                  index
                  where-map))))

(defn index-from-bids
  "Build a `where-index` for `where-key` (`:wait-where` or `:block-where`)
  from a `{bthread-name bid}` map. Returns `(empty-index)` when no bids carry
  `where-key`."
  [bthread->bid where-key]
  (if (map-empty? bthread->bid)
    {}
    (reduce-map (fn [idx bthread-name bid]
                  (add-bid idx bthread-name bid where-key))
                {}
                bthread->bid)))

(defn update-index
  "Incrementally update `prev-index` for `changed-bthreads`.

  Removes old entries from `old-bthread->bid` and adds new entries from
  `new-bthread->bid` for each bthread name in `changed-bthreads`. Unchanged
  bthreads remain untouched and structurally shared."
  [prev-index old-bthread->bid new-bthread->bid changed-bthreads where-key]
  (let [prev-index (or prev-index {})]
    (if (seq changed-bthreads)
      (reduce (fn [idx bthread-name]
                (-> idx
                    (remove-bid bthread-name (get old-bthread->bid bthread-name) where-key)
                    (add-bid bthread-name (get new-bthread->bid bthread-name) where-key)))
              prev-index
              changed-bthreads)
      prev-index)))

(defn- bucket-for-event
  [val-map k event]
  (let [actual (field-get event k not-found-sentinel)]
    (when (and (not (identical? actual not-found-sentinel))
               (indexable-scalar? actual))
      (own-get val-map (val->bucket-key actual)))))

(defn- collect-bucket-matches
  [acc bucket event-type event event-matcher skip-set]
  (reduce-map
   (fn [acc bthread-name matcher]
     (if (or (and skip-set (contains? skip-set bthread-name))
             (not (match-internal/safe-matches? event-matcher matcher event bthread-name event-type)))
       acc
       (conj acc bthread-name)))
   acc
   bucket))

(defn- collect-val-map-matches
  [acc val-map event-type event event-matcher skip-set]
  (reduce-map
   (fn [acc _vk bucket]
     (collect-bucket-matches acc bucket event-type event event-matcher skip-set))
   acc
   val-map))

(defn- collect-by-kv-matches
  [by-kv event-type event event-matcher use-default? skip-set]
  (cond
    (nil? by-kv) []

    use-default?
    (if-not (lookupable? event)
      []
      (reduce-map (fn [acc k val-map]
                    (if-let [bucket (bucket-for-event val-map k event)]
                      (collect-bucket-matches acc bucket event-type event event-matcher skip-set)
                      acc))
                  []
                  by-kv))

    :else
    (reduce-map (fn [acc _k val-map]
                  (collect-val-map-matches acc val-map event-type event event-matcher skip-set))
                []
                by-kv)))

(defn- any-bucket-match?
  [bucket event-type event event-matcher]
  (reduce-map
   (fn [_ bthread-name matcher]
     (if (match-internal/safe-matches? event-matcher matcher event bthread-name event-type)
       (reduced true)
       false))
   false
   bucket))

(defn- any-val-map-match?
  [val-map event-type event event-matcher]
  (reduce-map
   (fn [_ _vk bucket]
     (if (any-bucket-match? bucket event-type event event-matcher)
       (reduced true)
       false))
   false
   val-map))

(defn- any-by-kv-match?
  [by-kv event-type event event-matcher use-default?]
  (cond
    (nil? by-kv) false

    use-default?
    (boolean
     (and (lookupable? event)
          (reduce-map (fn [_ k val-map]
                        (let [bucket (bucket-for-event val-map k event)]
                          (if (and bucket
                                   (any-bucket-match? bucket event-type event event-matcher))
                            (reduced true)
                            false)))
                      false
                      by-kv)))

    :else
    (reduce-map (fn [_ _k val-map]
                  (if (any-val-map-match? val-map event-type event event-matcher)
                    (reduced true)
                    false))
                false
                by-kv)))

(defn matching-bthreads
  "Return a vector of bthread names whose indexed matcher for `event-type`
  matches `event`, or `nil` when none match.

  Optional `skip-set` skips evaluating matchers for bthreads already present
  in `skip-set`."
  ([index event-type event event-matcher]
   (matching-bthreads index event-type event event-matcher nil))
  ([index event-type event event-matcher skip-set]
   (when-let [entry (own-get index event-type)]
     (let [resolved-matcher (or event-matcher match/default-matcher)
           use-default? (identical? resolved-matcher match/default-matcher)
           general (own-get entry :general)
           acc (collect-by-kv-matches (own-get entry :by-kv)
                                      event-type event resolved-matcher use-default? skip-set)
           acc (if general
                 (collect-bucket-matches acc general event-type event resolved-matcher skip-set)
                 acc)]
       (when (seq acc)
         acc)))))

(defn any-match?
  "Return true when any indexed matcher for `event-type` matches `event`,
  short-circuiting on the first match."
  [index event-type event event-matcher]
  (if-let [entry (own-get index event-type)]
    (let [resolved-matcher (or event-matcher match/default-matcher)
          use-default? (identical? resolved-matcher match/default-matcher)
          general (own-get entry :general)]
      (boolean
       (or (any-by-kv-match? (own-get entry :by-kv) event-type event resolved-matcher use-default?)
           (and general
                (any-bucket-match? general event-type event resolved-matcher)))))
    false))
