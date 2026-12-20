(ns tech.thomascothran.pavlov.bthread-map
  "Internal helper for validating and normalizing bthread collections across
  pavlov-devtools entrypoints.")

(defn- bthread-pair?
  [x]
  (and (sequential? x) (= 2 (count x))))

(defn coerce
  "Validate and normalize `bthreads` into a `{bthread-name bthread}` map.

  Accepts a map or, for backwards compatibility with existing callers, a
  sequential collection of `[bthread-name bthread]` pairs coerced with
  `(into {} ...)` (all entries share default priority `0` unless they specify
  bid `:priority` or `b/with-priority`). When `:allow-nil?` is true in
  `opts`, returns `nil` for `nil` input.

  Throws `ex-info` on malformed non-map/non-pair input. `label` identifies the
  config key or caller in the error message."
  ([label bthreads]
   (coerce label bthreads nil))
  ([label bthreads {:keys [allow-nil?]}]
   (cond
     (and allow-nil? (nil? bthreads)) nil
     (map? bthreads) bthreads
     (and (sequential? bthreads)
          (every? bthread-pair? bthreads))
     (into {} bthreads)
     :else
     (throw (ex-info
             (str label " must be a map of {bthread-name bthread}. "
                  "Use bid :priority or tech.thomascothran.pavlov.bthread/with-priority "
                  "for ordering.")
             (cond-> {:bthreads bthreads}
               (keyword? label) (assoc :key label)
               (not (keyword? label)) (assoc :caller label)))))))
