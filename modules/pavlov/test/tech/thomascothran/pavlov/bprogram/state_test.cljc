(ns tech.thomascothran.pavlov.bprogram.state-test
  (:require #?(:clj [clojure.test :refer [deftest is]]
               :cljs [cljs.test :refer [deftest is]])
            [tech.thomascothran.pavlov.event.defaults]
            [tech.thomascothran.pavlov.bid.defaults]
            [tech.thomascothran.pavlov.bthread.defaults]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bid.proto :as bid]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.selection :as selection]
            [tech.thomascothran.pavlov.event.selection.proto :as sel-proto]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.state :as s]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]))

(defn indexed-bthreads
  [event->bthreads]
  (into #{} (mapcat val) event->bthreads))

(defn scheduled-bthreads
  [state]
  (into #{} (mapcat val) (:bthreads-by-priority state)))

(defn tier-entries
  [state]
  (mapv (fn [[p names]] [p names]) (:bthreads-by-priority state)))

(defn request-tier-entries
  [state]
  (mapv (fn [[p names]] [p names]) (:requests-by-priority state)))

(defrecord CustomBid [requested waited blocked]
  bid/Bid
  (request [_] requested)
  (wait-on [_] waited)
  (block [_] blocked)
  (bthreads [_] nil)
  (hot [_] nil)
  (priority [_] nil))

(deftest test-init
  (let [bid-a {:request #{{:type :a}}}
        bid-b {:wait-on #{{:type :b}}}
        bid-c {:block #{{:type :c}}}

        expected-bids ;; Literals are both
        {:bid-a bid-a ;; bthread and bids
         :bid-b bid-b
         :bid-c bid-c}

        state (s/init {:bid-a bid-a
                       :bid-b bid-b
                       :bid-c bid-c})]

    (is (= #?(:squint {:a #{:bid-a}}
              :default {{:type :a} #{:bid-a}})
           (:requests state))
        "Requests are indexed by the requested event (by type on squint)")

    (is (= {:b #{:bid-b}}
           (:waits state)))

    (is (= {:c #{:bid-c}}
           (:blocks state)))

    (is (nil? (:last-event state)))

    (is (= 3 (count (:bthread->bid state))))

    (is (= expected-bids
           (into {} (:bthread->bid state)))
        "Should have the expected bids")
    (is (= [[0 #{:bid-a :bid-b :bid-c}]]
           (tier-entries state)))
    (is (= {:type :a}
           (:next-event state))
        "Should queue up the next event")))

(deftest init-rejects-non-map-bthreads
  (is (thrown? #?(:clj clojure.lang.ExceptionInfo
                  :cljs js/Error)
               (s/init [[:a {:request #{:a}}]]))))

(deftest test-winning-bid
  (let [bthread-a {:request #{{:type :a}}}
        state (s/init {:bthread-a bthread-a})]
    (is (= {:type :a}
           (s/next-event state))))

  (let [bthread-a {:request #{{:type :a}}}
        bthread-b {:request #{{:type :b}} :priority 2}
        bthread-c {:request #{{:type :c}} :priority 1}
        state (s/init {:bthread-a bthread-a
                       :bthread-b bthread-b
                       :bthread-c bthread-c})]

    (is (= {:type :b}
           (s/next-event state))))

  (let [bthread-a {:request #{{:type :a}}}
        bthread-b {:request #{{:type :b}} :priority 2}
        bthread-c {:request #{{:type :c}}
                   :block #{:b}
                   :priority 1}
        state (s/init {:bthread-a bthread-a
                       :bthread-b bthread-b
                       :bthread-c bthread-c})]
    (is (= {:type :c}
           (s/next-event state)))))

(deftest test-blocked-events-on-winning-bid
  (let [bthread-a {:request [:blocked :a]}
        bthread-b {:block #{:blocked}}
        state (s/init {:bthread-a bthread-a
                       :bthread-b bthread-b})]
    (is (= :a (s/next-event state)))))

(deftest test-notify-bthreads!
  (let [request-bthread-ab (b/bids [{:request #{:a}}
                                    {:request #{:b}}])
        request-bthread-c {:request #{:c}}
        wait-bthread-d (b/bids [{:wait-on #{:a}}
                                {:request #{:d}}])

        state (s/init {:request-bthread-ab request-bthread-ab
                       :request-bthread-c request-bthread-c
                       :wait-bthread-d wait-bthread-d})

        result
        (notification/notify-bthreads! state :a)]

    (is (= {:request-bthread-ab {:request #{:b}}
            :wait-bthread-d {:request #{:d}}}
           (:bthread->bid result)))

    (is (= {:d #{:wait-bthread-d}
            :b #{:request-bthread-ab}}
           (:requests result)))))

(deftest test-step-removes-requests
  (let [bthread-a (b/bids [{:request #{:a}}])
        state (s/init {:bthread-a bthread-a})
        next-state (s/step state :a)]
    (is (not (contains? (:requests next-state) :a))
        "Empty event memberships should be removed."))

  (let [bthread-a (b/bids [{:request #{:a}}])
        bthread-b (b/bids [{:wait-on #{:a}}
                           {:request #{:b}}])
        state (s/init {:bthread-a bthread-a
                       :bthread-b bthread-b})
        next-state (s/step state :a)]
    (is (not (identical? bthread-a bthread-b)))
    (is (not (contains? (:requests next-state) :a)))
    (is (= #{:bthread-b}
           (get-in next-state [:requests :b])))))

(deftest incremental-step-updates-only-old-bid-event-keys
  (let [worker (b/bids [{:request [:go :shared]
                         :wait-on #{:old-wait}
                         :block #{:old-block}}
                        {:request [:new-request]
                         :wait-on #{:new-wait}
                         :block #{:new-block}}])
        state (s/init {:worker worker
                       :shared-requester {:request [:shared]}})
        next-state (s/step state :go)]
    (is (= #{:shared-requester} (get-in next-state [:requests :shared])))
    (is (not (contains? (:waits next-state) :old-wait)))
    (is (not (contains? (:blocks next-state) :old-block)))
    (is (= #{:worker} (get-in next-state [:requests :new-request])))
    (is (= #{:worker} (get-in next-state [:waits :new-wait])))
    (is (= #{:worker} (get-in next-state [:blocks :new-block])))))

(deftest unaffected-event-indexes-remain-structurally-shared
  (let [state (s/init {:driver {:request [:tick]}
                       :parked {:wait-on #{:unrelated}}
                       :blocker {:block #{:blocked}}})
        next-state (s/step state :tick)]
    (is (identical? (:waits state) (:waits next-state)))
    (is (identical? (:blocks state) (:blocks next-state)))
    (is (identical? (:bthread->bid state) (:bthread->bid next-state)))
    (is (identical? (:bthreads-by-priority state)
                    (:bthreads-by-priority next-state)))
    (is (identical? (:requests-by-priority state)
                    (:requests-by-priority next-state)))))

(deftest unchanged-bids-keep-their-index-entries
  (let [observer (b/step (fn [_ _] [nil {:wait-on #{:a :b} :block #{:x}}]))
        ticker (b/step (fn [_ _] [nil {:request #{:a} :wait-on #{:b}}]))
        state (s/init {:observer observer
                       :ticker ticker})
        next-state (s/step state :a)]
    (is (= (select-keys state [:bthread->bid :waits :requests :blocks])
           (select-keys next-state [:bthread->bid :waits :requests :blocks]))
        "Equal bids leave every index unchanged")
    (is (= #{:observer} (get-in next-state [:waits :a]))
        "The triggered event type's key is rebuilt for unchanged bids")
    (is (= #{:ticker} (get-in next-state [:requests :a])))
    (is (identical? (:bthread->bid state) (:bthread->bid next-state))
        "Unchanged bids do not churn :bthread->bid")
    (is (identical? (get-in state [:waits :b]) (get-in next-state [:waits :b]))
        "Other memberships of unchanged bids are not rebuilt")
    (is (identical? (:blocks state) (:blocks next-state)))
    (is (identical? (:bthreads-by-priority state)
                    (:bthreads-by-priority next-state)))
    (is (identical? (:requests-by-priority state)
                    (:requests-by-priority next-state)))))

(deftest custom-bid-implementations-remain-indexable
  (let [custom-bid (->CustomBid [:go] [:watched] [:blocked])
        state (s/init {:custom (b/step (fn [_ _] [nil custom-bid]))})
        next-state (s/step state :go)]
    (is (= #{:custom} (get-in next-state [:requests :go])))
    (is (= #{:custom} (get-in next-state [:waits :watched])))
    (is (= #{:custom} (get-in next-state [:blocks :blocked])))))

(defn- order [entree]
  {:type :order-food :entree entree})

(defn- customer [entree]
  (b/bids [{:request #{(order entree)}}
           {:request #{{:type :served :entree entree}}}]))

(defn- recording-bthread
  "A bthread that keeps the same bid and records every event it is notified of."
  [!seen bid]
  (b/step (fn [_ event]
            (when event (swap! !seen conj event))
            [nil bid])))

(defn- run-events
  [state]
  (loop [state state
         events []]
    (if-some [event (:next-event state)]
      (recur (s/step state event) (conj events event))
      events)))

(deftest same-type-request-is-not-notified-by-a-different-event
  (let [init-state #(s/init {:alice (b/with-priority 1 (customer :steak))
                             :bob (customer :vegan-salad)})
        state (init-state)
        next-state (s/step state (order :steak))]
    (is (= (order :steak) (:next-event state)))
    (is (= {:request #{{:type :served :entree :steak}} :priority 1}
           (get-in next-state [:bthread->bid :alice]))
        "The bthread whose request was selected advances")
    (is (= {:request #{(order :vegan-salad)}}
           (get-in next-state [:bthread->bid :bob]))
        "A bthread requesting a different event of the same type is not notified")
    (is (= [(order :steak) {:type :served :entree :steak}
            (order :vegan-salad) {:type :served :entree :vegan-salad}]
           (run-events (init-state))))))

(deftest equal-map-requests-from-two-bthreads-both-advance
  (let [state (s/init {:alice (customer :steak)
                       :carol (customer :steak)})
        next-state (s/step state (order :steak))]
    (is (= {:request #{{:type :served :entree :steak}}}
           (get-in next-state [:bthread->bid :alice])))
    (is (= {:request #{{:type :served :entree :steak}}}
           (get-in next-state [:bthread->bid :carol])))))

(deftest bthread-requesting-multiple-same-type-events-advances-on-the-selected-one
  (let [!seen (atom [])
        indecisive (b/step (fn [_ event]
                             (when event (swap! !seen conj event))
                             [nil (if event
                                    {:request #{:done}}
                                    {:request #{(order :steak)
                                                (order :vegan-salad)}})]))
        state (s/init {:indecisive indecisive})
        next-state (s/step state (order :steak))]
    (is (= [(order :steak)] @!seen))
    (is (= {:done #{:indecisive}}
           (:requests next-state))
        "Every old request entry is removed from the index")))

(deftest bare-type-and-map-requests-are-different-events
  (let [bids-after (fn [event]
                     (-> (s/init {:keyword-requester (b/bids [{:request #{:x}}
                                                              {:request #{:after-keyword}}])
                                  :map-requester (b/bids [{:request #{{:type :x}}}
                                                          {:request #{:after-map}}])})
                         (s/step event)
                         :bthread->bid))]
    (is (= {:keyword-requester {:request #{:after-keyword}}
            :map-requester {:request #{{:type :x}}}}
           (bids-after :x))
        ":x does not satisfy a request for {:type :x}")
    (is (= {:keyword-requester {:request #{:x}}
            :map-requester {:request #{:after-map}}}
           (bids-after {:type :x}))
        "{:type :x} does not satisfy a request for :x")))

(deftest waits-match-every-event-of-the-type
  (let [!type-seen (atom [])
        !data-seen (atom [])
        state (s/init {:type-auditor (recording-bthread !type-seen {:wait-on #{:order-food}})
                       :data-auditor (recording-bthread !data-seen {:wait-on #{(order :steak)}})
                       :alice (b/with-priority 1 (customer :steak))
                       :bob (customer :vegan-salad)})]
    (run-events state)
    (is (= [(order :steak) (order :vegan-salad)] @!type-seen))
    (is (= [(order :steak) (order :vegan-salad)] @!data-seen)
        "A data-bearing wait entry stands for its whole event type")))

(deftest blocks-match-every-event-of-the-type
  (is (= [:done]
         (run-events (s/init {:no-orders {:block #{:order-food}}
                              :bob (customer :vegan-salad)
                              :fallback (b/bids [{:request #{:done}}])}))))
  (is (= [:done]
         (run-events (s/init {:no-steak {:block #{(order :steak)}}
                              :bob (customer :vegan-salad)
                              :fallback (b/bids [{:request #{:done}}])})))
      "A data-bearing block entry blocks its whole event type"))

(deftest unchanged-request-bid-keeps-its-index-entries
  (let [repeater (b/step (fn [_ _] [nil {:request #{(order :steak)}}]))
        state (s/init {:repeater repeater
                       :bob (customer :vegan-salad)})
        next-state (s/step state (order :steak))]
    (is (= (:requests state) (:requests next-state)))
    (is (= #{:repeater :bob} (indexed-bthreads (:requests next-state))))))

(defn- rebuilt-indexes
  "Build the event indexes from scratch for the bids currently in state."
  [state]
  (-> (s/init (:bthread->bid state))
      (select-keys [:requests :waits :blocks])))

(defn- indexes
  [state]
  (select-keys state [:requests :waits :blocks]))

(deftest unsatisfied-same-type-requesters-stay-indexed
  (let [state (s/init {:alice (customer :steak)
                       :bob (customer :vegan-salad)
                       :carol (customer :vegan-salad)})
        next-state (s/step state (order :steak))]
    (is (= #{:alice :bob :carol} (indexed-bthreads (:requests next-state))))
    (is (= (rebuilt-indexes next-state) (indexes next-state)))
    (is (= #{:bob :carol}
           (get-in next-state [:requests #?(:squint :order-food
                                            :default (order :vegan-salad))]))
        "Unsatisfied requesters stay indexed (under their type on squint)")))

(deftest same-type-wait-wakes-a-requester-for-a-different-event
  (let [bob (b/bids [{:request #{(order :vegan-salad)}
                      :wait-on #{:order-food}}
                     {:request #{:bob-gives-up}}])
        state (s/init {:alice (customer :steak)
                       :bob bob})
        next-state (s/step state (order :steak))]
    (is (= {:request #{:bob-gives-up}}
           (get-in next-state [:bthread->bid :bob]))
        "Bob's type-level wait is triggered by Alice's order")
    (is (= (rebuilt-indexes next-state) (indexes next-state))
        "Bob's old request entry is removed even though his request was not selected")))

(deftest spawned-children-are-notified-by-their-requested-event
  (let [parent (b/bids [(fn [_]
                          {:bthreads {:alice (customer :steak)
                                      :bob (customer :vegan-salad)}})])
        state (s/init {:parent parent})
        next-state (s/step state (order :vegan-salad))]
    (is (= {:request #{(order :steak)}}
           (get-in next-state [:bthread->bid :alice])))
    (is (= {:request #{{:type :served :entree :vegan-salad}}}
           (get-in next-state [:bthread->bid :bob])))
    (is (= (rebuilt-indexes next-state) (indexes next-state)))))

(deftest retired-requesters-leave-same-type-requesters-indexed
  (let [state (s/init {:alice (b/bids [{:request #{(order :steak)}}])
                       :bob (customer :vegan-salad)})
        next-state (s/step state (order :steak))]
    (is (not (contains? (:bthread->bid next-state) :alice)))
    (is (= {:request #{(order :vegan-salad)}}
           (get-in next-state [:bthread->bid :bob])))
    (is (= (rebuilt-indexes next-state) (indexes next-state)))))

(deftest replaced-requester-loses-its-data-bearing-request
  (let [!replacement (atom nil)
        make-replacement (fn []
                           (let [replacement (b/bids [{:request #{(order :vegan-salad)}}])]
                             (reset! !replacement replacement)
                             replacement))
        state (s/init {:manager (b/bids [{:request #{:change-order}}
                                         (fn [_]
                                           {:bthreads {:worker (make-replacement)}})])
                       :worker {:request #{(order :steak)}}})
        next-state (s/step state :change-order)]
    (is (identical? @!replacement (get-in next-state [:name->bthread :worker])))
    (is (= {:request #{(order :vegan-salad)}}
           (get-in next-state [:bthread->bid :worker])))
    (is (= (rebuilt-indexes next-state) (indexes next-state)))
    (is (= (order :vegan-salad) (:next-event next-state)))))

(deftest test-step-removes-terminated-bthreads
  (let [bthread-a (b/bids [{:request #{:a}}])
        state (s/init {:bthread-a bthread-a})
        next-state (s/step state :a)]
    (is (contains? (:bthread->bid state) :bthread-a))
    (is (not (contains? (:bthread->bid next-state) :bthread-a)))
    (is (not (contains? (:name->bthread next-state) :bthread-a)))
    (is (empty? (:requests next-state)))
    (is (empty? (:bthreads-by-priority next-state)))))

(deftest init-deregisters-bthread-that-returns-nil
  (let [state (s/init {:worker (b/bids [nil])})]
    (is (not (contains? (:name->bthread state) :worker)))
    (is (not (contains? (scheduled-bthreads state) :worker)))
    (is (not (contains? (:bthread->bid state) :worker)))
    (is (not (contains? (indexed-bthreads (:waits state)) :worker)))
    (is (not (contains? (indexed-bthreads (:requests state)) :worker)))
    (is (not (contains? (indexed-bthreads (:blocks state)) :worker)))
    (is (nil? (:next-event state)))))

(deftest step-deregisters-bthread-that-returns-nil-after-event
  (let [worker (b/bids [{:request #{:go}} nil])
        state (s/init {:worker worker})
        next-state (s/step state :go)]
    (is (not (contains? (:name->bthread next-state) :worker)))
    (is (not (contains? (scheduled-bthreads next-state) :worker)))
    (is (not (contains? (:bthread->bid next-state) :worker)))
    (is (not (contains? (indexed-bthreads (:waits next-state)) :worker)))
    (is (not (contains? (indexed-bthreads (:requests next-state)) :worker)))
    (is (not (contains? (indexed-bthreads (:blocks next-state)) :worker)))))

(deftest init-deregisters-spawn-only-parent
  (let [parent (b/bids [(fn [_]
                          {:bthreads {:child (b/bids [{:wait-on #{:go}}])}})])
        state (s/init {:parent parent})]
    (is (not (contains? (:name->bthread state) :parent)))
    (is (not (contains? (scheduled-bthreads state) :parent)))
    (is (not (contains? (:bthread->bid state) :parent)))
    (is (contains? (:name->bthread state) :child))
    (is (contains? (:bthread->bid state) :child))
    (is (contains? (indexed-bthreads (:waits state)) :child))))

(deftest step-deregisters-spawned-child-that-terminates
  (let [parent (b/bids [(fn [_]
                          {:bthreads {:child (b/bids [{:wait-on #{:go}}
                                                      nil])}})])
        state (s/init {:parent parent})
        next-state (s/step state {:type :go})]
    (is (not (contains? (:name->bthread next-state) :child)))
    (is (not (contains? (scheduled-bthreads next-state) :child)))
    (is (not (contains? (:bthread->bid next-state) :child)))
    (is (not (contains? (indexed-bthreads (:waits next-state)) :child)))
    (is (not (contains? (indexed-bthreads (:requests next-state)) :child)))
    (is (not (contains? (indexed-bthreads (:blocks next-state)) :child)))))

(deftest respawning-a-child-name-removes-the-old-childs-index-entries
  (let [old-child {:wait-on #{:old-event} :priority 7}
        new-child {:wait-on #{:new-event} :priority 2}
        parent {:request [:tick]
                :bthreads {:child new-child}}
        state (s/init {:parent parent
                       :child old-child})]
    (is (not (contains? (:waits state) :old-event)))
    (is (= #{:child} (get-in state [:waits :new-event])))
    (is (= [[2 #{:child}] [0 #{:parent}]]
           (tier-entries state))
        "Old child's priority tier is pruned when replaced")))

(deftest respawning-same-child-name-updates-priority-tier-without-duplicating
  (let [!children (atom [])
        make-child (fn [p]
                     (let [child (b/bids [{:wait-on #{:go} :priority p}])]
                       (swap! !children conj child)
                       child))
        parent (b/bids [(fn [_] {:request #{:tick} :bthreads {:child (make-child 5)}})
                        (fn [_] {:request #{:tick} :bthreads {:child (make-child 9)}})])
        state (s/init {:parent parent})
        next-state (s/step state :tick)
        [first-child second-child] @!children]
    (is (identical? first-child (get-in state [:name->bthread :child])))
    (is (identical? second-child (get-in next-state [:name->bthread :child]))
        "The parent advanced and respawned the child")
    (is (= [[5 #{:child}] [0 #{:parent}]]
           (tier-entries state)))
    (is (= [[9 #{:child}] [0 #{:parent}]]
           (tier-entries next-state)))))

(deftest spawned-child-enters-its-own-initial-bid-priority-tier
  (let [parent (b/bids [(fn [_]
                          {:bthreads {:child (b/bids [{:request #{:child}}])}})])
        sibling (b/bids [{:request #{:sibling}}])
        state (s/init {:parent parent
                       :sibling sibling})]
    (is (= [[0 #{:child :sibling}]]
           (tier-entries state)))
    (is (= #{:child :sibling}
           (into #{}
                 (map event/type)
                 (selection/prioritized-events (:bthreads-by-priority state)
                                               (:bthread->bid state))))
        "Spawned child and existing sibling share tier 0 when neither sets :priority")))

(deftest test-step
  (let [bid-a (b/bids [{:request #{:a} :priority 1}])
        bid-b (b/step (constantly [nil {:request #{:b}}]))
        state (s/init {:bid-a bid-a
                       :bid-b bid-b})
        next-state (s/step state :a)]
    (is (= :a (:next-event state)))
    (is (not (contains? (:bthread->bid next-state) :bid-a)))
    (is (= :b (:next-event next-state)))
    (is (= [[0 #{:bid-b}]] (tier-entries next-state)))))

(deftest retiring-a-name-does-not-retire-its-replacement
  (let [!replacement (atom nil)
        make-replacement (fn []
                           (let [replacement (b/bids [{:request #{:new-work} :priority 3}])]
                             (reset! !replacement replacement)
                             replacement))
        bthreads {:spawner (b/bids [{:wait-on #{:replace}}
                                    (fn [_]
                                      {:bthreads {:worker (make-replacement)}})])
                  :worker (b/bids [{:wait-on #{:replace} :block #{:new-work} :priority 10}])}
        next-state (s/step (s/init bthreads) :replace)]
    (is (= :new-work (:next-event next-state)))
    (is (identical? @!replacement (get-in next-state [:name->bthread :worker])))
    (is (= {:new-work #{:worker}} (:requests next-state)))
    (is (empty? (:blocks next-state)))
    (is (= [[3 #{:worker}]] (tier-entries next-state)))))

(deftest self-replacement-uses-replacements-bid-priority
  (doseq [startup? [true false]]
    (let [!replacement (atom nil)
          make-replacement (fn []
                             (let [replacement (b/bids [{:request #{:new-work} :priority 5}])]
                               (reset! !replacement replacement)
                               replacement))
          spawn (fn [_] {:bthreads {:worker (make-replacement)}})
          initial (s/init {:worker (b/bids (if startup?
                                             [spawn]
                                             [{:wait-on #{:replace} :priority 10} spawn]))
                           :other {:request #{:other}}})
          next-state (if startup? initial (s/step initial :replace))]
      (is (= :new-work (:next-event next-state)))
      (is (= [[5 #{:worker}] [0 #{:other}]]
             (tier-entries next-state)))
      (is (identical? @!replacement (get-in next-state [:name->bthread :worker]))))))

(deftest replacing-active-child-with-immediately-retiring-child-purges-old-state
  (let [parent (b/bids [{:request #{:tick}
                         :bthreads {:child {:wait-on #{:old} :priority 5}}}
                        {:bthreads {:child (b/bids [nil])}}])
        s0 (s/init {:parent parent})
        s1 (s/step s0 :tick)]
    (is (not (contains? (:name->bthread s1) :child)))
    (is (not (contains? (:bthread->bid s1) :child)))
    (is (not (contains? (scheduled-bthreads s1) :child)))
    (is (not (contains? (:waits s1) :old)))
    (is (not (contains? (:name->bthread s1) :parent)))))

(deftest multi-wave-spawn-only-chain-retires-intermediate-spawners
  (let [leaf {:request #{:done} :priority 4}
        mid (b/bids [(fn [_] {:bthreads {:leaf leaf}})])
        parent (b/bids [(fn [_] {:bthreads {:mid mid}})])
        s0 (s/init {:parent parent})]
    (is (= #{:leaf} (set (keys (:name->bthread s0)))))
    (is (= #{:leaf} (set (keys (:bthread->bid s0)))))
    (is (= [[4 #{:leaf}]] (tier-entries s0)))
    (is (= [[4 #{:leaf}]] (request-tier-entries s0)))
    (is (= :done (:next-event s0)))))

(deftest requests-by-priority-omits-wait-and-block-only-tiers-and-tracks-transitions
  (let [safety (b/bids [{:wait-on #{:bad} :priority ##Inf}
                        {:request #{:violation} :priority ##Inf}])
        blocker {:block #{:never} :priority 5}
        worker (b/bids [{:request #{:bad}}
                        {:wait-on #{:after}}])
        s0 (s/init {:safety safety
                    :blocker blocker
                    :worker worker})
        s1 (s/step s0 :bad)
        s2 (s/step s1 :violation)]
    (is (= [[##Inf #{:safety}] [5 #{:blocker}] [0 #{:worker}]]
           (tier-entries s0)))
    (is (= [[0 #{:worker}]]
           (request-tier-entries s0))
        "Wait-only ##Inf and block-only tiers are excluded from :requests-by-priority")
    (is (= :bad (:next-event s0)))

    (is (= [[##Inf #{:safety}]]
           (request-tier-entries s1))
        "Safety enters :requests-by-priority when it starts requesting; worker leaves when wait-only")
    (is (= :violation (:next-event s1)))

    (is (empty? (:requests-by-priority s2)))
    (is (= (priority/init-request-priorities (:bthread->bid s2))
           (:requests-by-priority s2)))
    (is (nil? (:next-event s2)))))

(deftest requests-by-priority-wait-only-to-wait-only-preserves-identity
  (let [monitor (b/bids [{:wait-on #{:tick} :priority ##Inf}
                         {:wait-on #{:tick :other} :priority ##Inf}])
        driver {:request #{:tick}}
        s0 (s/init {:monitor monitor
                    :driver driver})
        s1 (s/step s0 :tick)]
    (is (= [[0 #{:driver}]] (request-tier-entries s0)))
    (is (identical? (:requests-by-priority s0)
                    (:requests-by-priority s1))
        "A wait-only to wait-only transition performs no map updates on :requests-by-priority")))

(deftest requests-by-priority-tracks-spawn-retire-and-same-name-replacement
  (let [spawner (b/bids [(fn [_]
                           {:wait-on #{:replace-with-wait}
                            :bthreads {:child (b/bids [{:request #{:child-req} :priority 5}])}})
                         (fn [_]
                           {:wait-on #{:replace-with-req}
                            :bthreads {:child (b/bids [{:wait-on #{:idle} :priority 9}])}})
                         (fn [_]
                           {:wait-on #{:replace-with-nil}
                            :bthreads {:child (b/bids [{:request #{:child-req-2} :priority 3}])}})
                         (fn [_]
                           {:bthreads {:child (b/bids [nil])}})])
        s0 (s/init {:spawner spawner})
        s1 (s/step s0 :replace-with-wait)
        s2 (s/step s1 :replace-with-req)
        s3 (s/step s2 :replace-with-nil)]
    (is (= [[5 #{:child}]] (request-tier-entries s0)))
    (is (= (priority/init-request-priorities (:bthread->bid s0))
           (:requests-by-priority s0)))
    (is (= :child-req (:next-event s0)))

    (is (empty? (:requests-by-priority s1))
        "Replacing a requesting child with a wait-only child purges it from :requests-by-priority")
    (is (= [[9 #{:child}] [0 #{:spawner}]] (tier-entries s1)))
    (is (= (priority/init-request-priorities (:bthread->bid s1))
           (:requests-by-priority s1)))
    (is (nil? (:next-event s1)))

    (is (= [[3 #{:child}]] (request-tier-entries s2)))
    (is (= (priority/init-request-priorities (:bthread->bid s2))
           (:requests-by-priority s2)))
    (is (= :child-req-2 (:next-event s2)))

    (is (empty? (:requests-by-priority s3))
        "Replacing an active requesting child with an immediately retiring child purges it")
    (is (= (priority/init-request-priorities (:bthread->bid s3))
           (:requests-by-priority s3)))
    (is (nil? (:next-event s3)))))

(deftest step-three-arity-matches-two-arity-with-precomputed-triggered-bthreads
  (let [make-bthreads (fn []
                        {:worker (b/bids [{:request #{:go} :priority 2}
                                          {:request #{:done} :priority 1}])
                         :watcher (b/bids [{:wait-on #{:go} :priority ##Inf}
                                           {:wait-on #{:done} :priority ##Inf}])})
        s-two (s/init (make-bthreads))
        s-three-set (s/init (make-bthreads))
        s-three-vec (s/init (make-bthreads))
        woken (notification/bthreads-to-notify s-three-set :go)
        next-two (s/step s-two :go)
        next-three-set (s/step s-three-set :go woken)
        next-three-vec (s/step s-three-vec :go (vec woken))]
    (is (set? woken))
    (is (= (dissoc next-two :name->bthread)
           (dissoc next-three-set :name->bthread)))
    (is (= (dissoc next-two :name->bthread)
           (dissoc next-three-vec :name->bthread)))))

(deftest init-and-step-support-custom-event-selector
  (let [winning-events (fn [state]
                         (selection/prioritized-events
                          (get state :requests-by-priority (get state :bthreads-by-priority))
                          (get state :bthread->bid)
                          (get state :blocks {})))
        pick-last (fn [state]
                    (let [events (winning-events state)]
                      (when (seq events)
                        (last (sort-by #(name (event/type %)) events)))))
        pick-first (fn [state]
                     (let [events (winning-events state)]
                       (when (seq events)
                         (first (sort-by #(name (event/type %)) events)))))
        protocol-selector (reify sel-proto/EventSelector
                            (select-event [_ state]
                              (pick-last state)))
        make-bthreads (fn []
                        {:a (b/bids [{:request #{:alpha}} {:request #{:delta}}])
                         :b (b/bids [{:request #{:beta}} {:request #{:gamma}}])})
        run-all (fn [selector]
                  (loop [st (s/init (make-bthreads) {:event-selector selector})
                         events []]
                    (if-let [e (:next-event st)]
                      (recur (s/step st e) (conj events e))
                      events)))]
    (is (= [:beta :gamma :alpha :delta] (run-all protocol-selector))
        "reify EventSelector controls selection on init and every subsequent step")
    (is (= [:alpha :beta :delta :gamma] (run-all pick-first))
        "Plain function selector controls selection on init and every subsequent step")
    (is (= [:beta :gamma :alpha :delta] (run-all pick-last))
        "Plain function selector matches reify EventSelector behavior")))
