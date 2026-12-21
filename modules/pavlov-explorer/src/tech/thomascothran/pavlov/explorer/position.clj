(ns tech.thomascothran.pavlov.explorer.position
  "Where a user is in a program, worked out from the trace in a page address."
  (:require [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.internal :as match-internal]))

(defn- bthread-wait-entry
  [bthread-name {:keys [wait-on wait-where request]}]
  (cond-> {:bthread bthread-name
           :wait-on (vec (sort-by pr-str wait-on))
           :request (vec (sort-by pr-str request))}
    (seq wait-where) (assoc :wait-where wait-where)))

(defn- held-back-requests
  "Partition active requests at `now` that did not appear in `choices` into
  `:blocked` and `:deferred`.

  This derives priority deferral purely from what Pavlov's event selection
  already chose (`choices`), without inspecting how priority is represented:
  at any non-terminal state where normal selection chose at least one active
  request, an active request that is neither chosen nor blocked was deferred
  by selection priority.

  Returns {:blocked [...] :deferred [...]}.

  Each `:blocked` entry:
    :event        - the requested event
    :type         - its event type
    :requested-by - sorted vector of bthread names requesting this event
    :blocked-by   - sorted vector of {:bthread :wait-on :request} (plus
                    optional :wait-where when non-empty) for each bthread
                    currently blocking `:event` via `:block` or
                    `:block-where`

  Each `:deferred` entry:
    :event        - the requested event
    :type         - its event type
    :requested-by - sorted vector of bthread names requesting this event
    :deferred-by  - {:bthreads [...] :same-bthread-events [...]} naming the
                    higher-priority bthreads and/or same-bthread requests
                    currently ahead of it in `choices`"
  [now choices event-matcher]
  (let [matcher-impl (or event-matcher match/default-matcher)
        {:keys [type->blockers type->where-blockers]}
        (reduce-kv
         (fn [acc bthread-name {:keys [block block-where] :as bt}]
           (let [blocker (bthread-wait-entry bthread-name bt)
                 acc (reduce (fn [m blocked-entry]
                               (assoc-in m [:type->blockers (e/type blocked-entry) bthread-name] blocker))
                             acc
                             block)]
             (reduce-kv (fn [m event-type where-matcher]
                          (update-in m [:type->where-blockers event-type]
                                     (fnil conj [])
                                     [bthread-name where-matcher blocker]))
                        acc
                        block-where)))
         {:type->blockers {} :type->where-blockers {}}
         now)
        blockers-for
        (fn [event t]
          (let [by-name (reduce (fn [acc [bthread-name where-matcher blocker]]
                                  (if (match-internal/safe-matches? matcher-impl where-matcher event bthread-name t)
                                    (assoc acc bthread-name blocker)
                                    acc))
                                (get type->blockers t {})
                                (get type->where-blockers t))]
            (when (seq by-name)
              (vec (sort-by (comp pr-str :bthread) (vals by-name))))))
        event->requesters
        (reduce-kv
         (fn [acc bthread-name {:keys [request]}]
           (reduce (fn [m event]
                     (update m event (fnil conj #{}) bthread-name))
                   acc
                   request))
         {}
         now)
        chosen-events (into #{} (map :event) choices)
        normal-selection? (boolean (some #(contains? event->requesters %) chosen-events))
        winning-bthreads (into #{} (mapcat :requested-by) choices)
        sort-key (juxt (comp pr-str :type) (comp pr-str :event))
        {:keys [blocked deferred]}
        (reduce-kv
         (fn [acc event requesters]
           (if (contains? chosen-events event)
             acc
             (let [t (e/type event)
                   blockers (blockers-for event t)]
               (cond
                 (seq blockers)
                 (update acc :blocked conj
                         {:event event
                          :type t
                          :requested-by (vec (sort-by pr-str requesters))
                          :blocked-by blockers})

                 normal-selection?
                 (let [prio-of (fn [bt] (or (get-in now [bt :priority]) 0))
                       max-req-prio (apply max (map prio-of requesters))
                       other-winners (remove requesters winning-bthreads)
                       higher-bthreads (vec (sort-by pr-str
                                                     (filter #(> (prio-of %) max-req-prio)
                                                             other-winners)))
                       same-bt-events (vec (sort-by pr-str
                                                    (keep (fn [c]
                                                            (when (some requesters (:requested-by c))
                                                              (:event c)))
                                                          choices)))
                       ahead-bthreads (if (and (empty? higher-bthreads)
                                               (empty? same-bt-events))
                                        (vec (sort-by pr-str other-winners))
                                        higher-bthreads)]
                   (update acc :deferred conj
                           {:event event
                            :type t
                            :requested-by (vec (sort-by pr-str requesters))
                            :deferred-by {:bthreads ahead-bthreads
                                          :same-bthread-events same-bt-events}}))

                 :else acc))))
         {:blocked [] :deferred []}
         event->requesters)]
    {:blocked (vec (sort-by sort-key blocked))
     :deferred (vec (sort-by sort-key deferred))}))

(defn- open-promises
  "Active bthreads at `now` whose current bid is hot (`:hot true`).

  Returns a vector sorted by printed bthread name, each:
    :bthread    - bthread name
    :wait-on    - sorted vector of event types it is waiting for
    :wait-where - optional map of {event-type matcher}, when non-empty
    :request    - sorted vector of events it is requesting"
  [now]
  (->> now
       (keep (fn [[bthread-name {:keys [hot?] :as bt}]]
               (when hot?
                 (bthread-wait-entry bthread-name bt))))
       (sort-by (comp pr-str :bthread))
       vec))

(defn- hot-node?
  [nodes node-id]
  (boolean (some :hot? (vals (get nodes node-id)))))

(defn- banners
  [{:keys [check-deadlock? truncated? nodes]} {:keys [stale? steps node choices visited promises]}]
  (let [last-edge (:edge (peek steps))
        seen-at (.indexOf ^java.util.List visited node)
        revisit? (< seen-at (count steps))
        last-seen-at (when revisit?
                       (.lastIndexOf ^java.util.List (pop visited) node))
        hot? (boolean (seq promises))
        promise-bthreads (mapv :bthread promises)
        hot-cycle? (and revisit?
                        hot?
                        (every? #(hot-node? nodes %) (subvec visited last-seen-at)))]
    (cond-> []
      stale?
      (conj {:kind :notice
             :title "This link no longer matches the program"
             :text "You have been placed at the last step of the link that is still possible."})

      (:violation? last-edge)
      (conj {:kind :violation
             :title "A rule has been violated"
             :reported-by (:requested-by last-edge)})

      (:terminal? last-edge)
      (cond->
        hot? (conj {:kind :unfulfilled
                    :reason :finished
                    :title "The program finished with an unfulfilled promise"
                    :bthreads promise-bthreads})
        (and (not hot?) (not (:violation? last-edge)))
        (conj {:kind :finished
               :title "The program has finished"
               :text (str (pr-str (:type last-edge))
                          " ended the program. There are no further choices.")}))

      (and (not (:terminal? last-edge)) (empty? choices))
      (conj (cond
              truncated? {:kind :edge
                          :title "The program was only explored this far"
                          :text "Nothing is known beyond this point."}
              hot? {:kind :unfulfilled
                    :reason :stopped
                    :title (if check-deadlock?
                             "The program is stuck with an unfulfilled promise"
                             "The program stopped with an unfulfilled promise")
                    :bthreads promise-bthreads}
              check-deadlock? {:kind :stuck
                               :title "The program is stuck here"
                               :text "Nothing can happen next, and the program has not finished."}
              :else {:kind :nothing
                     :title "Nothing more can happen here"
                     :text "There are no further choices."}))

      revisit?
      (conj (if hot-cycle?
              {:kind :unfulfilled
               :reason :cycle
               :title "Looping with an unfulfilled promise"
               :seen-at last-seen-at
               :bthreads promise-bthreads}
              {:kind :revisit
               :title "You have been here before"
               :seen-at seen-at})))))

(defn locate
  "Follow `fingerprints` from the start of `program`.

  Stops at the first fingerprint that is not among the choices; `:stale?` is
  then true and the position is the last one that could be reached.

  Returns:
    :steps    - vector of {:edge :options}; `:options` are all the choices
                that were available where `:edge` was chosen
    :trace    - fingerprints of the steps actually taken
    :node     - id of the current node
    :choices  - edges that can be chosen next
    :blocked  - requested events currently blocked, each
                {:event :type :requested-by :blocked-by}
    :deferred - unblocked requested events deferred by selection priority, each
                {:event :type :requested-by :deferred-by}
    :promises - active bthreads holding a hot bid (`:hot true`), each
                {:bthread :wait-on :request} (plus optional :wait-where)
    :stale?   - true when the address named a step the program cannot take
    :bthreads - bthread name -> what it is doing at the current node
    :changed  - names of bthreads the last event changed
    :banners  - what kind of position this is"
  [program fingerprints]
  (let [{:keys [root out nodes]} program
        [steps node stale?]
        (loop [node root, fps (seq fingerprints), steps []]
          (if-let [fp (first fps)]
            (let [options (get out node [])]
              (if-let [edge (first (filter #(= fp (:fingerprint %)) options))]
                (recur (:to edge) (next fps) (conj steps {:edge edge :options options}))
                [steps node true]))
            [steps node false]))
        now (get nodes node)
        choices (get out node [])
        last-edge (:edge (peek steps))
        before (some->> last-edge :from (get nodes))
        {:keys [blocked deferred]} (if (:terminal? last-edge)
                                     {:blocked [] :deferred []}
                                     (held-back-requests now choices (:event-matcher program)))
        position {:steps steps
                  :trace (mapv (comp :fingerprint :edge) steps)
                  :node node
                  :choices choices
                  :blocked blocked
                  :deferred deferred
                  :promises (open-promises now)
                  :stale? stale?
                  :visited (into [root] (map (comp :to :edge)) steps)
                  :bthreads now
                  ;; a bthread that finishes is no longer among the node's
                  ;; bthreads, so compare over the names on either side
                  :changed (if before
                             (into #{}
                                   (filter #(not= (get now %) (get before %)))
                                   (concat (keys now) (keys before)))
                             #{})}]
    (assoc position :banners (banners program position))))
