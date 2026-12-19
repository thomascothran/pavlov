(ns tech.thomascothran.pavlov.explorer.whatif
  "Compare a What-If muted program variant against its baseline program.

  Distinguishes baseline findings that genuinely stopped occurring (while their
  reporting bthreads remained active) from findings that are simply unchecked
  because one or more of their reporting bthreads were muted."
  (:require [tech.thomascothran.pavlov.explorer.position :as position]
            [tech.thomascothran.pavlov.explorer.wayfinding :as wayfinding]))

(defn- finding-key
  [{:keys [kind label bthreads]}]
  [kind label (set bthreads)])

(defn- reporter-muted?
  [muted {:keys [bthreads]}]
  (boolean (some muted bthreads)))

(defn compare-to-baseline
  "Summarize how `variant` (with `:muted` bthreads) differs from `baseline`.

  `variant-dests` is the output of `(wayfinding/destinations variant position)`
  so newly introduced findings, gained endings, and gained events carry live
  jump traces from the user's current position.

  Returns nil when `variant` has no muted bthreads, otherwise:
    :muted              - sorted vector of muted bthread names
    :new-findings       - findings present in variant but not baseline
    :resolved-findings  - baseline findings absent in variant with reporters still active
    :unchecked-findings - baseline findings absent in variant because a reporter is muted
    :gained-endings     - clean endings present in variant but not baseline
    :lost-endings       - clean ending labels present in baseline but not variant
    :gained-events      - event destinations present in variant but not baseline
    :lost-events        - event labels present in baseline but not variant"
  [baseline variant variant-dests]
  (let [muted (:muted variant)]
    (when (seq muted)
      (let [base-dests (wayfinding/destinations baseline (position/locate baseline []))
            base-finding-keys (into #{} (map finding-key) (:findings base-dests))
            var-finding-keys (into #{} (map finding-key) (:findings variant-dests))
            absent-base-findings (remove #(contains? var-finding-keys (finding-key %))
                                         (:findings base-dests))
            base-ending-labels (into #{} (map :label) (:endings base-dests))
            var-ending-labels (into #{} (map :label) (:endings variant-dests))
            base-event-labels (into #{} (map :label) (:events base-dests))
            var-event-labels (into #{} (map :label) (:events variant-dests))]
        {:muted (vec (sort-by pr-str muted))
         :new-findings (vec (remove #(contains? base-finding-keys (finding-key %))
                                    (:findings variant-dests)))
         :resolved-findings (vec (remove #(reporter-muted? muted %)
                                         absent-base-findings))
         :unchecked-findings (vec (filter #(reporter-muted? muted %)
                                          absent-base-findings))
         :gained-endings (vec (remove #(contains? base-ending-labels (:label %))
                                      (:endings variant-dests)))
         :lost-endings (vec (sort (remove var-ending-labels base-ending-labels)))
         :gained-events (vec (remove #(contains? base-event-labels (:label %))
                                     (:events variant-dests)))
         :lost-events (vec (sort (remove var-event-labels base-event-labels)))}))))
