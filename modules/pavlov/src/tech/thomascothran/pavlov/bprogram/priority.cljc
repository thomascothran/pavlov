(ns tech.thomascothran.pavlov.bprogram.priority
  "Bid-level numeric priority validation and priority-tier indexing.

  Priorities belong to individual bids, not bthreads: higher numbers have
  higher priority, an omitted (`nil`) `:priority` defaults to `0`, and any
  non-NaN real number (including `##Inf` and `##-Inf`) is valid.

  A priority tier is the group of active bids currently sharing the same
  numeric priority. To let event selection check highest-priority bids first
  without rescanning or re-sorting all active bids on every step, program
  state maintains a descending index of `{priority #{bthread-names}}`.

  Like `:requests`, `:waits`, and `:blocks`, this index stores bthread names
  rather than bid values so `:bthread->bid` remains the single source of truth
  and equal bids emitted by distinct bthreads stay distinguishable. A bthread's
  tier reflects only its current bid and updates immediately when a new bid
  changes priority."
  (:require [tech.thomascothran.pavlov.bid.proto :as bid]))

(def default-priority
  "Default numeric priority when a bid omits `:priority`."
  0)

(defn- nan?
  [x]
  #?(:clj (and (float? x) (Double/isNaN (double x)))
     :cljs (js/Number.isNaN x)))

(defn valid-priority?
  "Return true when `x` is a valid non-NaN numeric priority."
  [x]
  (and (number? x)
       (not (nan? x))))

(defn validate-priority!
  "Validate that `priority` is a non-NaN number and return it, or throw
  `ex-info`.

  Intended for synchronous construction-time validation (such as
  `b/with-priority` or `tiers`). Invalid priorities emitted by running
  bthreads are caught during notification and converted into terminal error
  events rather than throwing inside the scheduler."
  ([priority]
   (validate-priority! priority nil))
  ([priority context]
   (if (valid-priority? priority)
     priority
     (throw (ex-info "Bid :priority must be a non-NaN number"
                     (merge {:priority priority} context))))))

(defn valid-priority-delta?
  "Return true when `x` is a finite, non-NaN numeric priority delta."
  [x]
  #?(:clj (and (number? x)
               (or (not (float? x))
                   (Double/isFinite (double x))))
     :cljs (and (number? x)
                (js/Number.isFinite x))))

(defn validate-priority-delta!
  "Validate that `delta` is a finite, non-NaN number and return it, or throw
  `ex-info`.

  Intended for synchronous construction-time validation (such as
  `b/shift-priority`). Non-finite deltas (`##Inf`, `##-Inf`) are rejected
  because shifting an infinite bid priority by the opposite infinity would
  produce `##NaN`."
  ([delta]
   (validate-priority-delta! delta nil))
  ([delta context]
   (if (valid-priority-delta? delta)
     delta
     (throw (ex-info "Priority delta must be a finite, non-NaN number"
                     (merge {:delta delta} context))))))

(defn bid-priority
  "Return the validated numeric priority for `b`, defaulting `nil` to `0`."
  ([b]
   (bid-priority b nil))
  ([b bthread-name]
   (let [p (bid/priority b)]
     (if (nil? p)
       default-priority
       (validate-priority! p (cond-> {:bid b}
                               (some? bthread-name)
                               (assoc :bthread bthread-name)))))))

(defn empty-tiers
  "Return an empty priority-tier index ordered from highest to lowest priority."
  []
  #?(:squint (sorted-map-by >)
     :default (with-meta (sorted-map-by >) {::descending true})))

(defn descending-tiers?
  "Return true when `m` is a descending priority-tier index created by this
  namespace."
  [m]
  #?(:squint false
     :default (boolean (and (sorted? m)
                            (::descending (meta m))))))

(defn ->tiers
  "Normalize a map or sequence of `[priority bthread-names]` pairs into a
  validated, descending priority-tier index without empty tiers.

  Used so callers (including tests) can pass plain maps without worrying about
  sort order or empty buckets."
  [priority->names]
  (reduce (fn [tiers [p names]]
            (validate-priority! p)
            (let [name-set (if (set? names) names (set names))]
              (if (seq name-set)
                (update tiers p (fnil into #{}) name-set)
                tiers)))
          (empty-tiers)
          priority->names))

(defn tiers
  "Construct a descending priority-tier index from alternating `priority` and
  `bthread-names` arguments.

  Provided as a cross-platform constructor because JS/Squint map literals
  coerce numeric keys to strings."
  [& kvs]
  (when (odd? (count kvs))
    (throw (ex-info "priority/tiers requires an even number of arguments"
                    {:args kvs})))
  (->tiers (partition 2 kvs)))

(defn- add-to-tier
  [tiers priority bthread-name]
  (update tiers priority (fnil conj #{}) bthread-name))

(defn- remove-from-tier
  [tiers priority bthread-name]
  (if-let [names (get tiers priority)]
    (let [remaining (disj names bthread-name)]
      (if (seq remaining)
        (assoc tiers priority remaining)
        (dissoc tiers priority)))
    tiers))

(defn add-priorities
  "Index newly active bids from `bthread->bid` under their bid priorities."
  [tiers bthread->bid]
  (reduce (fn [acc [bthread-name b]]
            (if (some? b)
              (add-to-tier acc (bid-priority b bthread-name) bthread-name)
              acc))
          tiers
          bthread->bid))

(defn init-priorities
  "Build the initial priority-tier index from startup bids in `bthread->bid`."
  [bthread->bid]
  (add-priorities (empty-tiers) bthread->bid))

(defn remove-priorities
  "Remove retired bthreads from the tiers of their previous bids.

  Empty tiers are dropped so selection never walks vacant priority levels."
  [tiers bthread->bid retired-bthread-names]
  (if (seq retired-bthread-names)
    (reduce (fn [acc bthread-name]
              (if-let [old-bid (get bthread->bid bthread-name)]
                (remove-from-tier acc (bid-priority old-bid bthread-name) bthread-name)
                acc))
            tiers
            retired-bthread-names)
    tiers))

(defn- update-bthread-tier
  [tiers old-bid new-bid bthread-name]
  (let [old-p (when (some? old-bid) (bid-priority old-bid bthread-name))
        new-p (when (some? new-bid) (bid-priority new-bid bthread-name))]
    (if (and (some? old-p) (some? new-p) (== old-p new-p))
      tiers
      (cond-> tiers
        (some? old-p) (remove-from-tier old-p bthread-name)
        (some? new-p) (add-to-tier new-p bthread-name)))))

(defn step-priorities
  "Incrementally update the priority-tier index for `changed-bthreads` after a
  step.

  Most steps leave unaffected bthreads (and bthreads whose new bid has the same
  numeric priority) in place; updating only actual priority changes avoids
  rebuilding the sorted index and preserves structural sharing across steps.
  Bthreads absent from `notification-bids` terminated and are removed from
  their previous tier."
  [tiers old-bthread->bid notification-bids changed-bthreads]
  (reduce (fn [acc bthread-name]
            (update-bthread-tier acc
                                 (get old-bthread->bid bthread-name)
                                 (get notification-bids bthread-name)
                                 bthread-name))
          tiers
          changed-bthreads))

(defn- has-request?
  [b]
  (boolean (and (some? b)
                (seq (bid/request b)))))

(defn add-request-priorities
  "Index newly active requesting bids from `bthread->bid` under their bid
  priorities.

  Wait-only and block-only bids are omitted so event selection never scans
  higher priority tiers that cannot produce an event."
  [tiers bthread->bid]
  (reduce (fn [acc [bthread-name b]]
            (if (has-request? b)
              (add-to-tier acc (bid-priority b bthread-name) bthread-name)
              acc))
          (or tiers (empty-tiers))
          bthread->bid))

(defn init-request-priorities
  "Build the initial requesting-only priority-tier index from startup bids in
  `bthread->bid`."
  [bthread->bid]
  (add-request-priorities (empty-tiers) bthread->bid))

(defn remove-request-priorities
  "Remove retired or replaced bthreads from the requesting-only tiers of their
  previous bids.

  Empty tiers are dropped so selection never walks vacant priority levels."
  [tiers bthread->bid retired-bthread-names]
  (if (and tiers (seq retired-bthread-names))
    (reduce (fn [acc bthread-name]
              (let [old-bid (get bthread->bid bthread-name)]
                (if (has-request? old-bid)
                  (remove-from-tier acc (bid-priority old-bid bthread-name) bthread-name)
                  acc)))
            tiers
            retired-bthread-names)
    tiers))

(defn- update-bthread-request-tier
  [tiers old-bid new-bid bthread-name]
  (let [old-has-req? (has-request? old-bid)
        new-has-req? (has-request? new-bid)]
    (cond
      (and (not old-has-req?) (not new-has-req?))
      tiers

      (and old-has-req? new-has-req?)
      (let [old-p (bid-priority old-bid bthread-name)
            new-p (bid-priority new-bid bthread-name)]
        (if (== old-p new-p)
          tiers
          (-> tiers
              (remove-from-tier old-p bthread-name)
              (add-to-tier new-p bthread-name))))

      old-has-req?
      (remove-from-tier tiers (bid-priority old-bid bthread-name) bthread-name)

      :else
      (add-to-tier tiers (bid-priority new-bid bthread-name) bthread-name))))

(defn step-request-priorities
  "Incrementally update the requesting-only priority-tier index for
  `changed-bthreads` after a step.

  Bthreads transitioning from wait/block-only to wait/block-only incur zero map
  operations. Bthreads absent from `notification-bids` terminated and are
  removed if their previous bid had a request."
  [tiers old-bthread->bid notification-bids changed-bthreads]
  (reduce (fn [acc bthread-name]
            (update-bthread-request-tier acc
                                         (get old-bthread->bid bthread-name)
                                         (get notification-bids bthread-name)
                                         bthread-name))
          tiers
          changed-bthreads))
