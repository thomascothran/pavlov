(ns tech.thomascothran.pavlov.event.selection.defaults
  (:require [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.event.selection.proto :as proto]))

(defn make-default-selector
  "Create the default `EventSelector` backed by `selection/select-event`."
  []
  (reify proto/EventSelector
    (select-event [_ state]
      (selection/select-event state))))

(def default-selector
  "Default `EventSelector` delegating to `selection/select-event`."
  (make-default-selector))

(defn select-event
  "Select the next unblocked event for `state` using `selector`.

  `selector` may be:
  - `nil` (uses `default-selector`)
  - a plain `(fn [state] event-or-nil)`
  - an implementation of `tech.thomascothran.pavlov.event.selection.proto/EventSelector`

  Dispatches functions via `fn?` instead of extending `EventSelector` onto JS
  `function`, keeping CLJ, CLJS, and Squint dispatch uniform without prototype
  pollution."
  [selector state]
  (let [selector (or selector default-selector)]
    (if (fn? selector)
      (selector state)
      (proto/select-event selector state))))
