(ns tech.thomascothran.pavlov.explorer.wayfinding
  "Goal-directed wayfinding (\"Jump to\") and opt-in Outcome Radar over an
  explored program's LTS.

  Implementation is split across:
  - `tech.thomascothran.pavlov.explorer.wayfinding.index`
  - `tech.thomascothran.pavlov.explorer.wayfinding.destinations`"
  (:require [tech.thomascothran.pavlov.explorer.wayfinding.destinations :as destinations]
            [tech.thomascothran.pavlov.explorer.wayfinding.index :as index]))

(defn build-index
  "Precompute reachability sets, outcome classifications, and the root
  shortest-path tree for an explored program."
  [program]
  (index/build program))

(defn radar-badges
  "Outcome badges describing what remains reachable if `edge` is chosen."
  [program edge]
  (index/radar-badges program edge))

(defn destinations
  "Compute \"Jump to\" destinations for `program` at `position`.

  Returns {:findings [...] :endings [...] :events [...]}; each destination has
  :kind, :label, :trace, :steps, :scope (:here or :start), :here?, and optional
  :detail and :bthreads."
  [program position]
  (destinations/destinations program position))
