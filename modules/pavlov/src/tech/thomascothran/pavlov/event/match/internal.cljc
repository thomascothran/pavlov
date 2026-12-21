(ns ^:no-doc tech.thomascothran.pavlov.event.match.internal
  "Internal cross-platform lookup and safe evaluation helpers shared by
  `tech.thomascothran.pavlov.event.match`,
  `tech.thomascothran.pavlov.bprogram.where-index`,
  `tech.thomascothran.pavlov.bthread`, and `pavlov-devtools`."
  (:require [tech.thomascothran.pavlov.event.match.proto :as proto]))

(def not-found-sentinel
  #?(:clj (Object.)
     :cljs (js/Object.)))

(defn nan?
  [x]
  #?(:clj (and (float? x) (Double/isNaN (double x)))
     :cljs (js/Number.isNaN x)))

#?(:squint
   (def ^:private squint-ilookup-sym (js/Symbol.for "squint.core/ILookup")))

#?(:squint
   (def ^:private squint-lookup-sym (js/Symbol.for "squint.core/-lookup")))

#?(:squint
   (defn plain-js-object?
     [x]
     (and (some? x)
          (= (js/typeof x) "object")
          (not (js/Array.isArray x))
          (not (instance? js/Map x))
          (not (instance? js/Set x))
          (not (record? x))
          (let [proto (js/Object.getPrototypeOf x)]
            (or (nil? proto)
                (identical? proto js/Object.prototype)))
          (zero? (.-length (js/Object.getOwnPropertySymbols x))))))

(defn plain-map?
  [x]
  #?(:squint (plain-js-object? x)
     :default (and (map? x)
                   (not (record? x)))))

(defn lookupable?
  [x]
  #?(:clj (or (instance? clojure.lang.ILookup x)
              (instance? clojure.lang.Associative x))
     :squint (and (some? x)
                  (or (plain-js-object? x)
                      (record? x)
                      (js/Array.isArray x)
                      (instance? js/Map x)
                      (associative? x)
                      (some? (aget x squint-ilookup-sym))
                      (some? (aget x squint-lookup-sym))))
     :cljs (and (not (set? x))
                (or (associative? x)
                    (satisfies? ILookup x)))))

(defn field-get
  ([target k]
   (field-get target k nil))
  ([target k not-found]
   #?(:squint
      (cond
        (plain-js-object? target)
        (if (js/Object.hasOwn target k)
          (aget target k)
          not-found)

        (js/Array.isArray target)
        (if (and (int? k) (>= k 0) (< k (.-length target)))
          (aget target k)
          not-found)

        (lookupable? target)
        (get target k not-found)

        :else
        not-found)
      :default
      (if (lookupable? target)
        (get target k not-found)
        not-found))))

(defn safe-matches?
  "Evaluate `matcher` against `event` via `event-matcher`, coercing the
  result to boolean and wrapping any exception thrown by a custom matcher in
  `ex-info` carrying diagnostic context (allocated lazily on catch)."
  [event-matcher matcher event bthread-name event-type]
  (try
    (boolean (proto/matches? event-matcher matcher event))
    (catch #?(:clj Throwable :cljs :default) e
      (throw (ex-info "Event matcher threw an exception during evaluation"
                      (cond-> {:matcher matcher
                               :event event}
                        (some? bthread-name) (assoc :bthread bthread-name)
                        (some? event-type) (assoc :event-type event-type))
                      e)))))
