(ns tech.thomascothran.pavlov.bprogram.ephemeral-test
  (:require [clojure.test :refer [deftest testing is]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.defaults]
            [tech.thomascothran.pavlov.bprogram.ephemeral-test.bthreads :as tb]
            [tech.thomascothran.pavlov.bprogram.proto :as bp]
            [tech.thomascothran.pavlov.bprogram :as bprogram]
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bpe]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.event.publisher.defaults :as publisher])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(deftest subscriber-should-receive-event-after-bthread-executes
  (let [!stack (atom [])
        bthread (b/step
                 (fn [_ event]
                   (swap! !stack conj [:bthread event])
                   [nil {:wait-on #{:test-event}}]))
        subscriber (fn [x _] (swap! !stack conj [:subscriber x]))
        program (bpe/make-program! {:test-bthread bthread}
                                   {:subscribers {:test subscriber}})
        _ (bp/submit-event! program :test-event)
        _ @(bp/stop! program)]
    (is (= [[:bthread nil]
            [:bthread :test-event]
            [:subscriber :test-event]]
           (butlast @!stack)))))

(deftest good-morning-and-evening
  (let [bthreads
        {:good-morning
         (b/repeat 4
                   {:request #{:good-morning}})

         :good-evening
         (b/repeat 4 {:request #{:good-evening}})

         :interlace
         (b/round-robin
          [{:wait-on #{:good-morning}
            :block #{:good-evening}}
           {:wait-on #{:good-evening}
            :block #{:good-morning}}])}

        !a (atom [])
        subscriber (fn [x _] (swap! !a conj x))
        program
        (bpe/make-program! bthreads
                           {:subscribers {:test subscriber}})
        return @(bp/stop! program)]

    (is (= (interleave (repeat 4 :good-morning)
                       (repeat 4 :good-evening))
           (butlast @!a)))
    (is (= {:type :pavlov/terminate
            :terminal true}
           return))))

(deftest add-subscriber
  (let [bthreads {:wait-on-go
                  (b/bids [{:wait-on #{:go}}
                           {:request #{:some-event}}])}

        !a (atom [])
        subscriber (fn [x _] (swap! !a conj x))
        program (bpe/make-program! bthreads)
        _ (bp/subscribe! program :test subscriber)
        _ (bp/submit-event! program :go)
        _ @(bp/stop! program)]
    (is (= [:go :some-event]
           (butlast @!a)))))

;; Note that we test our behavioral threads in isolation
;; from the bprogram.
(deftest test-winning-bthreads
  (testing "Given a bthread that watches a crossing win pattern for player x
    When that crossing pattern is filled in by player x
    Then the bthread requests a win event"
    (let [bthread (tb/make-winning-bthreads
                   #{[0 0 :x] [2 2 :x] [1 1 :x]})
          bid1 (b/notify! bthread nil) ;; initialization
          bid2 (b/notify! bthread {:type [1 1 :x]})
          bid3 (b/notify! bthread {:type [2 2 :x]})
          bid4 (b/notify! bthread {:type [0 0 :x]})]

      (is (= #{:wait-on}
             (set (keys bid1))
             (set (keys bid2))
             (set (keys bid3)))
          "The first three bids should just wait")
      (is (= #{{:type [:x :wins] :terminal true}}
             (:request bid4))
          "The last bid should request a win, because all the winning moves have been made"))))

;; Let's see if it can detect a win!
;; We'll ignore player moves for now.
(deftest tic-tac-toe-simple-win
  (let [bthreads (into []
                       (map
                        (fn [events]
                          [[:winning-bthreads events]
                           (tb/make-winning-bthreads events)]))
                       tb/winning-event-set)
        events [{:type [0 0 :o]}
                {:type [1 1 :o]}
                {:type [2 2 :o]}]
        !a (atom [])
        subscriber (fn [x _] (swap! !a conj x))
        program
        (bpe/make-program! bthreads
                           {:subscribers {:test subscriber}})

        _ (doseq [event events]
            (bp/submit-event! program event))
        _ @(bp/stopped program)

        expected (conj events {:terminal true, :type [:o :wins]})
        actual (take 5 @!a)]
    (is (= expected actual))))

(deftest test-simple-computer-picks
  ;; This needs names
  (let [winning-bthreads (for [event-set tb/winning-event-set]
                           [[:winning-bthreads event-set]
                            (tb/make-winning-bthreads event-set)])

        no-double-placement (tb/make-no-double-placement-bthreads)

        other-bthreads
        [[:computer-o-picks (tb/make-computer-picks-bthreads :o)]
         [:o-top-left-corner
          (b/bids [{:request #{{:type [0 0 :o]}}}])]]

        bthreads (reduce into []
                         [winning-bthreads
                          no-double-placement
                          other-bthreads])

        !a (atom [])
        subscriber (fn [x _] (swap! !a conj x))
        program
        (bpe/make-program! bthreads
                           {:subscribers {:test subscriber}})

        _ @(bp/stop! program)
        out-events @!a]
    (is (= 4 (count out-events)))
    (is (= #{:o} (->> out-events
                      (take 3)
                      (mapv (comp last event/type))
                      set))
        "The first three events should be o moves")
    (is (= [:o :wins]
           (event/type (last out-events))))))

(deftest test-taking-turns
  (let [winning-bthreads (for [event-set tb/winning-event-set]
                           [[:winning-bthreads event-set]
                            (tb/make-winning-bthreads event-set)])

        no-double-placement (tb/make-no-double-placement-bthreads)

        other-bthreads [[:computer-o-picks (tb/make-computer-picks-bthreads :o)]
                        [:enforce-turns (tb/make-enforce-turn-bthreads)]]

        bthreads (reduce into []
                         [winning-bthreads
                          no-double-placement
                          other-bthreads])

        !a (atom [])
        subscriber (fn [x _] (swap! !a conj x))
        program (bpe/make-program! bthreads
                                   {:subscribers {:test subscriber}})
        _ (bp/submit-event! program {:type [1 1 :x]})
        _ @(bp/stop! program)]

    (is (= [{:type [1 1 :x]} {:type [0 0 :o]}]
           (butlast @!a)))))

(deftest execute-exits-after-internally-selected-terminal-event
  (let [popped (promise)
        queue (reify bp/BProgramQueue
                (conj [_ _event])
                (pop [_]
                  (deliver popped true)
                  {:type :unexpected-pop
                   :terminal true}))
        terminal-event {:type :done
                        :terminal true}
        result @(bpe/execute!
                 [[:driver (b/bids [{:request [:start]}
                                    {:request [terminal-event]}])]]
                 {:in-queue queue})]
    (is (= terminal-event result))
    (is (= ::not-called
           (deref popped 100 ::not-called)))))

(deftest test-sync-call
  (let [bthreads
        {:request-a
         (b/bids [{:request #{:a}}])

         :request-b
         (b/bids [{:wait-on #{:a}}
                  {:request #{:b}}])
         :request-c
         (b/bids [{:wait-on #{:b}}
                  {:request #{{:type :c
                               :terminal true}}}])}

        return-value @(bpe/execute! bthreads)]
    (is (= {:type :c
            :terminal true}
           return-value))))

;; Test that a subscriber can return an `:event` which will be handled by the program
(deftest test-subscriber-returning-event
  (let [bthreads
        {:request-a
         (b/bids [{:request #{:a}}])

         :request-b
         (b/bids [{:wait-on #{:a}}
                  {:request #{:b}}])}

        !a (atom [])

        log-subscriber
        (fn [event _]
          (swap! !a conj event))

        event-subscriber
        (fn [_event _]
          {:event {:type :c
                   :terminal true}})

        opts {:subscribers {:a event-subscriber
                            :log-subscriber
                            log-subscriber}}

        return-value @(bpe/execute! bthreads opts)]
    (is (= {:type :c
            :terminal true}
           return-value))))

(deftest check-terminate-on-deadlock-works
  (is (:terminal
       @(bpe/execute! {:wait-forever (b/bids [{:wait-on #{:godot}}])}
                      {:terminate-on-deadlock true}))))

(deftest check-kill-after-works
  (is true
      @(bpe/execute! {:wait-forever (b/bids [{:wait-on #{:godot}}])}
                     {:kill-after 50})))

(deftest test-wait-and-request-same-event
  (let [bthread
        (b/bids [{:request #{:a}
                  :wait-on #{:a}}
                 {:request #{{:type :b
                              :terminal true}}}])
        result @(bpe/execute! {:test-bthread bthread})]
    (is (= {:type :b, :terminal true}
           result))))

(deftest test-adding-bthreads
  (testing "Given that a one bthread returns a request for *more* bthreads
    When the bprogram runs
    Then the new bthreads are created"
    (let [new-bthread-request {:type :new-bthread-request
                               :terminal true}
          original-bthreads {:original-bthread
                             (b/bids [{:request #{:a}}
                                      (fn [_]
                                        {:request #{:b}
                                         :bthreads {:new-bthread
                                                    (b/bids [{:request #{new-bthread-request}}])}})])}
          result @(bpe/execute! original-bthreads)]
      (is (= new-bthread-request
             result)))))

(deftest test-spawn-only-on-initial-bid
  (testing "Given a bthread that spawns children on init with no request, wait, or block
    When the first event occurs
    Then spawned children should be notified of it"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [(fn [_]
                            {:bthreads {:spawned (b/bids [{:wait-on #{:start}}
                                                          {:request #{spawned-event}}])}})])
          starter (b/bids [{:request #{:start}}])
          !events (atom [])
          !bthread-sets (atom [])
          subscriber (fn [event program]
                       (swap! !events conj event)
                       (when (= :start (event/type event))
                         (swap! !bthread-sets conj
                                (set (keys (bprogram/bthread->bids program))))))
          result @(bpe/execute! [[:spawner parent]
                                 [:starter starter]]
                                {:subscribers {:log subscriber}})
          first-bthreads (first @!bthread-sets)]
      (is (= spawned-event
             result))
      (is (= [:start :spawned]
             (map event/type @!events)))
      (is (not (contains? first-bthreads :spawner)))
      (is (contains? first-bthreads :spawned)))))

(deftest test-spawn-only-on-final-bid
  (testing "Given a bthread that spawns children as its last bid
    Then the spawned child should preempt lower-priority requests"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [{:request #{:start}}
                          (fn [_]
                            {:bthreads {:spawned (b/bids [{:request #{spawned-event}}])}})])
          other-terminal {:type :other :terminal true}
          other (b/bids [{:wait-on #{:start}}
                         {:request #{other-terminal}}])
          !events (atom [])
          result @(bpe/execute! [[:parent parent]
                                 [:other other]]
                                {:subscribers {:log (fn [event _]
                                                      (swap! !events conj event))}})]
      (is (= spawned-event
             result))
      (is (= [:start :spawned]
             (map event/type @!events))))))

(deftest test-spawned-bthreads-priority-splicing
  (testing "Given a parent that spawns multiple children
    Then children should run before lower-priority bthreads"
    (let [parent (b/bids [{:request #{:start}}
                          (fn [_]
                            {:bthreads {:child-a (b/bids [{:request #{:child-a}}])
                                        :child-b (b/bids [{:request #{:child-b}}])}})])
          after (b/bids [{:wait-on #{:start}}
                         {:request #{{:type :after
                                      :terminal true}}}])
          !events (atom [])
          result @(bpe/execute! [[:parent parent]
                                 [:after after]]
                                {:subscribers {:log (fn [event _]
                                                      (when event
                                                        (swap! !events conj
                                                               (event/type event))))}})
          events @!events]
      (is (= {:type :after
              :terminal true}
             result))
      (is (= 4 (count events)))
      (is (= :start (first events)))
      (is (= #{:child-a :child-b}
             (set (take 2 (rest events)))))
      (is (= :after (last events))))))

(deftest test-spawned-bthread-waits-for-event
  (testing "Given a spawned bthread created during init
    Then it should run on the first matching event"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [(fn [_]
                            {:bthreads {:spawned (b/bids [{:wait-on #{:go}}
                                                          {:request #{spawned-event}}])}})])
          trigger (b/bids [{:request #{:go}}
                           {:request #{:go}}])
          !events (atom [])
          result @(bpe/execute! [[:spawner parent]
                                 [:trigger trigger]]
                                {:subscribers {:log (fn [event _]
                                                      (swap! !events conj event))}})]
      (is (= spawned-event
             result))
      (is (= [:go :spawned]
             (map event/type @!events))))))

(deftest test-nested-spawned-bthreads-on-init
  (testing "Given nested spawn-only bthreads created during init
    Then the deepest child should receive the first event"
    (let [grandchild-event {:type :grandchild :terminal true}
          make-child (fn []
                       (b/bids [(fn [_]
                                  {:bthreads {:grandchild (b/bids [{:wait-on #{:start}}
                                                                   {:request #{grandchild-event}}])}})]))
          parent (b/bids [(fn [_] {:bthreads {:child (make-child)}})])
          starter (b/bids [{:request #{:start}}])
          !events (atom [])
          result @(bpe/execute! [[:parent parent]
                                 [:starter starter]]
                                {:subscribers {:log (fn [event _]
                                                      (swap! !events conj event))}})]
      (is (= grandchild-event
             result))
      (is (= [:start :grandchild]
             (map event/type @!events))))))

(deftest test-spawned-bthread-notified-when-parent-requests-event
  (testing "Given a parent that requests an event while spawning a child
    Then the child should be notified of that event"
    (let [child-event {:type :child :terminal true}
          parent (b/bids [(fn [_]
                            {:request #{:start}
                             :bthreads {:child (b/bids [{:wait-on #{:start}}
                                                        {:request #{child-event}}])}})])
          !events (atom [])
          result @(bpe/execute! [[:parent parent]]
                                {:subscribers {:log (fn [event _]
                                                      (swap! !events conj event))}})]
      (is (= child-event
             result))
      (is (= [:start :child]
             (map event/type @!events))))))

(deftest test-spawned-bthread-does-not-see-triggering-event
  (testing "Given a bthread that spawns a child after receiving an event
    Then the child should wait for the next occurrence"
    (let [child-event {:type :child :terminal true}
          parent (b/bids [{:wait-on #{:start}}
                          (fn [_]
                            {:bthreads {:child (b/bids [{:wait-on #{:start}}
                                                        {:request #{child-event}}])}})])
          trigger (b/bids [{:request #{:start}}
                           {:request #{:start}}])
          !events (atom [])
          result @(bpe/execute! [[:parent parent]
                                 [:trigger trigger]]
                                {:subscribers {:log (fn [event _]
                                                      (swap! !events conj event))}})]
      (is (= child-event
             result))
      (is (= [:start :start :child]
             (map event/type @!events))))))

(deftest initialization-errors-are-terminal
  (let [result (deref (bpe/execute!
                       [[:broken (b/step (fn [_ _] (throw (ex-info "init failed" {:stage :init}))))]
                        [:done (b/bids [{:request #{{:type :done :terminal true}}}])]])
                      1000 :timeout)]
    (is (= ::b/unhandled-step-fn-error (:type result)))
    (is (true? (:terminal result)))
    (is (true? (:invariant-violated result)))
    (is (= {:stage :init} (get-in result [:error :data])))))

(deftest kill-stops-the-current-internal-event-chain
  ;; Run the real event loop synchronously so assertions happen after it exits,
  ;; with no timing-based assertion or runaway background thread. Ten requests
  ;; bound the broken implementation; kill should stop it after just one.
  (let [seen (atom [])
        opts {:!state (atom (state/init {:loop (b/repeat 10 {:request #{:tick}})}))
              :in-queue (LinkedBlockingQueue.)
              :stopped (promise) :killed (promise)}
        opts (assoc opts :publisher
                    (publisher/make-publisher!
                      {:subscribers {:kill (fn [e _]
                                             (swap! seen conj e)
                                             (when (= 1 (count @seen))
                                               (bpe/kill! opts)))}}))]
    (#'bpe/run-event-loop! nil opts)
    (is (= {:type :pavlov/kill :terminal true} @(:stopped opts)))
    (is (= [:tick] @seen))
    (is (= 3 (b/state (get-in @(:!state opts) [:name->bthread :loop])))
        "No further bthread steps should run after kill")))

(deftest subscriber-replies-survive-quiescence-and-preserve-order
  (doseq [requests [[:start] [:start :middle :last]]]
    (let [seen (atom [])
          reply-types (mapv #(keyword (str (name %) "-reply")) requests)
          completed (promise)
          program (bpe/make-program!
                    {:producer (b/bids (mapv #(hash-map :request #{%}) requests))}
                    {:subscribers
                     {:reply (fn [e _]
                               (if (some #{e} requests)
                                 {:event (keyword (str (name e) "-reply"))}
                                 (when (some #{e} reply-types)
                                   (when (= (count requests) (count (swap! seen conj e)))
                                     (deliver completed true)))))}})]
      (try
        (is (= true (deref completed 1000 :timeout)) (str "Replies to " requests))
        (is (= reply-types @seen))
        (finally (bp/kill! program))))))

;; External events (issue #24): an event submitted from outside the program is
;; requested by a low-priority bthread, so it is selected like any other
;; request. A blocked external event waits until it is unblocked.

(defn- run-external-events!
  "Submit `events` to a program made of `bthreads`, wait until `last-event` is
  selected, stop the program, and return the events seen by a subscriber."
  [bthreads events last-event]
  (let [!seen (atom [])
        done (promise)
        program (bpe/make-program!
                 bthreads
                 {:subscribers {:log (fn [e _]
                                       (swap! !seen conj e)
                                       (when (= last-event e)
                                         (deliver done true))
                                       nil)}})]
    (try
      (doseq [e events]
        (bp/submit-event! program e))
      (deref done 1000 :timeout)
      @(bp/stop! program)
      (vec (butlast @!seen))
      (finally (bp/kill! program)))))

(deftest blocked-external-event-waits-until-unblocked
  (is (= [:unblock :x :after-x]
         (run-external-events!
          [[:block-x-until-unblock (b/bids [{:wait-on #{:unblock}
                                             :block #{:x}}])]
           [:waiter (b/bids [{:wait-on #{:x}}
                             {:request #{:after-x}}])]]
          [:x :unblock]
          :after-x))))

(deftest pending-external-events-keep-submission-order-and-duplicates
  (is (= [:unblock :b :a :b]
         (run-external-events!
          [[:block-until-unblock (b/bids [{:wait-on #{:unblock}
                                           :block #{:a :b}}])]]
          [:b :a :b :unblock]
          :b))
      "Wait for the second :b, which proves the duplicate was not lost"))

(deftest external-events-have-lower-priority-than-internal-requests
  (is (= [:unblock :x1 :internal :x2]
         (run-external-events!
          [[:block-until-unblock (b/bids [{:wait-on #{:unblock}
                                           :block #{:x1 :x2}}])]
           [:after-x1 (b/bids [{:wait-on #{:x1}}
                               {:request #{:internal}}])]]
          [:x1 :x2 :unblock]
          :x2))))

(deftest blocked-subscriber-event-waits-until-unblocked
  (let [!seen (atom [])
        done (promise)
        program (bpe/make-program!
                 [[:block-reply-until-unblock
                   (b/bids [{:wait-on #{:unblock} :block #{:reply}}])]
                  [:start (b/bids [{:request #{:start}}])]]
                 {:subscribers {:reply (fn [e _]
                                         (when (= :start e) {:event :reply}))
                                :log (fn [e _]
                                       (swap! !seen conj e)
                                       (when (= :reply e) (deliver done true))
                                       nil)}})]
    (try
      (Thread/sleep 50)
      (is (= [:start] @!seen) ":reply is blocked, so it must not be selected")
      (bp/submit-event! program :unblock)
      (is (= true (deref done 1000 :timeout)))
      (is (= [:start :unblock :reply] @!seen))
      (finally (bp/kill! program)))))

(deftest stop-cannot-be-blocked
  (let [program (bpe/make-program!
                 {:block-terminate {:block #{:pavlov/terminate}}})]
    (is (= {:type :pavlov/terminate :terminal true}
           (deref (bp/stop! program) 1000 :timeout)))))

;; ---------------------------------------------------------------------------
;; Spawned bthreads must be new instances

(defn- make-woken-child
  []
  (b/scenario [{:wait-on #{:go}}
               (fn [{:keys [event]}]
                 {:bid {:request #{{:type :child-woke
                                    :by (event/type event)}}}})]))

(defn- make-respawner
  "Spawns `::child` each time `:start` happens, from `make-child`."
  [make-child]
  (b/scenario [{:wait-on #{:start}}
               (fn [_]
                 {:bid {:wait-on #{:start}
                        :bthreads {::child (make-child)}}
                  :next-step :current})]))

(defn- run-respawner
  [make-child]
  (let [!events (atom [])
        result @(bpe/execute!
                 [[:env (b/scenario [{:request #{:start}}
                                     {:request #{:start}}
                                     {:request #{:go}}
                                     {:wait-on #{:child-woke}}
                                     {:request #{{:type :done :terminal true}}}])]
                  [:parent (make-respawner make-child)]]
                 {:subscribers {:log (fn [e _] (swap! !events conj e))}
                  :kill-after 2000})]
    {:result result
     :events (mapv #(if (map? %) (select-keys % [:type :by]) %) @!events)}))

(deftest execute-stops-when-a-spawned-instance-is-reused
  (let [shared (make-woken-child)
        {:keys [result events]} (run-respawner (constantly shared))]
    (is (= :tech.thomascothran.pavlov.bthread/reused-bthread-instance
           (event/type result)))
    (is (= {:bthread-name ::child :parent :parent
            :invariant-violated true :terminal true}
           (select-keys result [:bthread-name :parent
                                :invariant-violated :terminal])))
    (is (not-any? #(= :child-woke (event/type %)) events)
        "The reused child never runs its next step with a nil event")))

(deftest execute-spawns-new-instances-from-a-function-step
  (let [{:keys [result events]} (run-respawner make-woken-child)]
    (is (= :done (event/type result)))
    (is (= [:start :start :go {:type :child-woke :by :go}]
           (pop events)))))
