(ns ^:alpha tech.thomascothran.pavlov.nav
  "Tools to navigate bthread programs.

  Convert a group of bthreads to a navigable program with `root`.
  Then use `to` and `follow` to navigate around the branching
  execution paths."
  (:refer-clojure :exclude [ancestors])
  (:require [clojure.core.protocols :as p]
            [clojure.datafy :refer [nav]]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.search :as search]))

(defn- node->data
  [nav wrapped chosen ancestors tf]
  (let [succs    (search/succ nav wrapped)
        make-child (fn [state event]
                     {:nav nav :wrapped state :chosen event
                      :ancestors (conj ancestors {:nav nav :wrapped wrapped
                                                  :chosen chosen :ancestors ancestors})})
        branches (-> (mapv (fn [{:keys [state event]}]
                             {:pavlov/event  event
                              :pavlov/path   (:path state)
                              ::child        (make-child state event)})
                           succs)
                     (with-meta
                       {`p/nav
                        (fn [_coll _k v]
                          (if-let [{:keys [nav wrapped chosen ancestors]} (::child v)]
                            (node->data nav wrapped chosen ancestors tf)
                            v))}))
        crumbs  (-> (mapv (fn [{:keys [wrapped chosen] :as n}]
                            {:pavlov/event chosen
                             :pavlov/path  (:path wrapped)
                             ::child       n})
                          ancestors)
                    (vec)
                    (with-meta
                      {`p/nav
                       (fn [_coll _k v]
                         (let [{:keys [nav wrapped chosen ancestors]} (::child v)]
                           (node->data nav wrapped chosen ancestors tf)))}))]
    (tf
     {:pavlov/event    chosen
      :pavlov/path     (:path wrapped)
      :pavlov/branches branches
      :pavlov/crumbs   crumbs
      :pavlov/bthreads
      {:pavlov/bthread-states (:saved-bthread-states wrapped)
       :pavlov/bthread->bid (get-in wrapped [:bprogram/state
                                             :bthread->bid])
       :pavlov/bthreads-by-priority
       (get-in wrapped [:bprogram/state
                        :bthreads-by-priority])}})))

(defn root
  "Given a navigator from `search` return a navigable data structure."
  ([bthreads] (root bthreads identity))
  ([bthreads tf]
   (let [nav (search/make-navigator bthreads)]
     (node->data nav (search/root nav) nil [] tf))))

(defn- selector-matches?
  [event-selector event]
  (if (fn? event-selector)
    (boolean (event-selector event))
    (= event-selector (e/type event))))

(defn to
  "Given a navigable, navigate to the path that matches the given
  `event-selector`.

  `event-selector` may be:
  - a predicate function taking an event (use
    `(tech.thomascothran.pavlov.event.match/where event-type matcher)` to
    build a validated predicate from a data matcher)
  - an event type matched by `(= event-selector (e/type event))`

  When multiple branches match, the first matching branch is returned."
  [navigable event-selector]
  (let [branches (:pavlov/branches navigable)
        branch (first (filter #(selector-matches? event-selector (:pavlov/event %))
                              branches))]
    (when branch
      (nav branches nil branch))))

(defn follow
  "Given a navigable, follow the path of event selectors.

  Event selectors only need to be specified where there are branches.

  If there is only one branch to follow, it is followed automatically,
  even if it is not in the selectors list; if that single branch also
  matches the current selector, that selector is consumed.

  If there are multiple options at a branch point, and none of them
  match the current selector, then nil is returned.

  Params
  ------
  `navigable`: the product of calling `root` on a group of bthreads
  `event-selectors`: a sequence of either:
    - event types, or
    - predicate functions that return a truthy value given an event if that
      branch ought to be followed (use
      `(tech.thomascothran.pavlov.event.match/where event-type matcher)` to
      build a validated predicate from a data matcher)"
  [navigable event-selectors]
  (loop [nav-position navigable
         remaining-selectors event-selectors]
    (if (and nav-position (seq remaining-selectors))
      (let [current-selector (first remaining-selectors)
            branches (:pavlov/branches nav-position)]
        (if (= 1 (count branches))
          (let [single-branch (first branches)
                single-event (:pavlov/event single-branch)
                next-position (nav branches nil single-branch)]
            (recur next-position
                   (if (selector-matches? current-selector single-event)
                     (rest remaining-selectors)
                     remaining-selectors)))
          (let [next-position (to nav-position current-selector)]
            (recur next-position
                   (rest remaining-selectors)))))
      nav-position)))
