(ns tech.thomascothran.pavlov.model.check-test
  (:require [clojure.test :refer [deftest testing is]]
            [tech.thomascothran.pavlov.bprogram :as bp]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]
            [tech.thomascothran.pavlov.model.check :as check]))

(deftest good-morning-evening-model-check
  (testing "Model checker should verify good-morning/good-evening alternation"
    (let [result
          (check/check
           {:check-deadlock? false
            :bthreads
            {:good-morning
             (b/repeat 4 {:request #{:good-morning}})

             :good-evening
             (b/repeat 4 {:request #{:good-evening}})

             :interlace
             (b/round-robin
              [{:wait-on #{:good-morning}
                :block #{:good-evening}}
               {:wait-on #{:good-evening}
                :block #{:good-morning}}])}})]

      ;; Should find no violations - the bthreads correctly alternate
      (is (nil? result)
          "Should find no violations with proper alternation"))))

(deftest good-morning-evening-deadlock
  (testing "Model checker should detect deadlock when both are blocked"
    (let [result
          (check/check
           {:bthreads {:good-morning
                       (b/bids [{:request #{:good-morning}}])

                       :good-evening
                       (b/bids [{:request #{:good-evening}}])

                       :block-all
                       (b/bids [{:block #{:good-morning :good-evening}}])}
            :check-deadlock? true})]

      ;; Should find a deadlock
      (is (some? result)
          "Should detect deadlock")

      (when result
        ;; New format: check for :deadlocks vector
        (is (seq (:deadlocks result))
            "Should have deadlocks in new format")

        (when (seq (:deadlocks result))
          (is (map? (first (:deadlocks result)))
              "First deadlock should be a map"))))))

(deftest spawn-only-bthread-checked-by-model-checker
  (testing "Model checker should handle spawn-only bthreads"
    (let [spawned-event {:type :spawned :terminal true}
          parent (b/bids [(fn [_]
                            {:bthreads {:spawned (b/bids [{:wait-on #{:start}}
                                                          {:request #{spawned-event}}])}})])
          starter (b/bids [{:request #{:start}}])
          result (check/check {:bthreads {:parent parent
                                          :starter starter}
                               :check-deadlock? true})]
      (is (nil? result)
          "Should terminate without deadlock"))))

(deftest simple-deadlock
  (let [result (check/check
                {:bthreads
                 {:test (b/bids [{:request #{{:type :a}}}
                                 {:request #{{:type :b}}}])}
                 :check-deadlock? true})]
    ;; New format: check for :deadlocks vector
    (is (seq (:deadlocks result))
        "Should detect deadlock in new format")))

(deftest deadlock-after-first-event
  (testing "Model checker should detect deadlock after first event"
    (let [first-event {:type :first-event :payload 42}
          result
          (check/check
           {:bthreads {:requester
                       (b/bids [{:request #{first-event}}])

                       :blocker
                       (b/bids [{:wait-on #{:first-event}}
                                {:block #{:second-event}}])

                       :second-requester
                       (b/bids [{:wait-on #{:first-event}}
                                {:request #{:second-event}}])}
            :check-deadlock? true})]

      ;; Should find a deadlock after :first-event
      (is (some? result)
          "Should detect deadlock after first event")

      (when result
        ;; New format: check for :deadlocks vector
        (is (seq (:deadlocks result))
            "Should have deadlocks in new format")

        (when-let [deadlock (first (:deadlocks result))]
          (is (= [:first-event] (:path deadlock))
              "Path should show :first-event happened before deadlock"))))))

(deftest deadlock-not-triggered-on-terminal-event
  ;; Catches the case where the state of a bthread does not change
  ;; and the bids are the same. In order to identify a unique bprogram
  ;; you *also* need the event. Otherwise different bprograms in the
  ;; same state can be identified as dupes
  (let [bthreads {:request-a
                  (b/bids [{:request [{:type :a}]}])

                  :request-b
                  (b/on :a (constantly {:request #{{:type :b}
                                                   {:type :c}}}))

                  :request-c
                  (b/on :b (constantly {:request #{{:type :d
                                                    :terminal true}}}))}
        result (check/check {:bthreads bthreads
                             :check-deadlock? true})]
    ;; New format: check for :deadlocks vector
    (is (seq (:deadlocks result))
        "Should detect deadlock in new format")))

(deftest error-thrown-in-step-fn
  (let [bthreads {:throw
                  (b/step (fn [state event]
                            (throw (ex-info "boom" {:state state
                                                    :event event}))))
                  :throw-after-init
                  (b/step (fn [state event]
                            (if event
                              (throw (ex-info "boom" {:state state
                                                      :event event}))
                              {:request #{{:type :init-done}}})))}
        result (check/check {:bthreads bthreads
                             :check-deadlock? true})]
    ;; New format: check for violations (could be safety or deadlock)
    (is (or (seq (:safety-violations result))
            (seq (:deadlocks result)))
        "Should detect some violation in new format")))

(defn make-update-sync-bthreads
  []
  {:request-cms-sync-bthreads
   (b/bids
    [{:request #{{:type ::sync-thing-from-cms}}}])

   ::terminate-on-not-found
   (b/on ::thing-not-found-in-cms
         (constantly {:request #{{:type ::terminate-on-not-found
                                  :terminal true}}}))
   ::terminate-on-unknown-error
   (b/on ::unknown-error-fetching-thing-from-cms
         (constantly {:request #{{:type ::terminate-on-unknown-error
                                  :terminal true}}}))

   ::fetch-from-cms
   (b/on ::sync-thing-from-cms
         (fn [_]
           {:request #{{:type ::thing-fetched-from-cms
                        :a {:test :data}}
                       {:type ::thing-not-found-in-cms}
                       {:type ::unknown-error-fetching-thing-from-cms
                        :cms-response {:status 404}}}}))

   ::update-thing
   (b/on ::thing-fetched-from-cms
         (fn [_]
           {:request #{{:type ::update-thing}}}))})

(defn edge-types
  [edges]
  (mapv (comp e/type :event) edges))

(defn make-hot-terminal-bthreads
  []
  {:finisher (b/bids [{:request #{{:type :done
                                   :terminal true}}}])
   :watcher (b/bids [{:wait-on #{:done}}
                     {:hot true}])})

(defn make-hot-deadlock-bthreads
  []
  {:starter (b/bids [{:request #{:setup}}])
   :obligation (b/bids [{:wait-on #{:setup}}
                        {:hot true}])})

(defn make-hot-cycle-bthreads
  []
  (let [looper (b/step
                (fn [state event]
                  (case (or state :waiting)
                    :waiting (if (= :setup event)
                               [:ping {:request #{:ping}
                                       :hot true}]
                               [:waiting {:wait-on #{:setup}}])
                    :ping [:pong {:request #{:pong}
                                  :hot true}]
                    :pong [:ping {:request #{:ping}
                                  :hot true}])))]
    {:starter (b/bids [{:request #{:setup}}])
     :looper looper}))

(deftest test-complex-identifier-bug
  ;; Catches another case where the state of a bthread does not change
  ;; and the bids are the same. In order to identify a unique bprogram
  ;; you *also* need the event. Otherwise different bprograms in the
  ;; same state can be identified as dupes
  (let [violation (check/check {:bthreads (make-update-sync-bthreads)
                                :check-deadlock? true})]
    ;; New format: check for :deadlocks vector
    (is (seq (:deadlocks violation))
        "Should detect deadlock in new format")))

(deftest simple-invariant-violation
  (testing "Model checker should detect invariant violations"
    (let [result (check/check
                  {:bthreads
                   {:violator
                    (b/bids [{:request #{{:type :violation
                                          :invariant-violated true}}}])}})]

      ;; Should find the violation immediately
      (is (some? result)
          "Should detect violation")

      (when result
        ;; New format: check for :safety-violations vector
        (is (seq (:safety-violations result))
            "Should have safety violations in new format")

        (when-let [violation (first (:safety-violations result))]
          (is (= :violation (:type (:event violation)))
              "The violating event should have type :violation"))))))

(deftest branching-exploration-required-test
  (testing "Model checker should explore all branches when multiple events could be selected"
    (let [;; Create a scenario where different paths lead to different outcomes
          ;; If model checker explores all branches, it should find the violation
          event-a {:type :event-a :payload :a}
          event-b {:type :event-b :payload :b}
          result
          (check/check
           {:bthreads {:racer-a
                       (b/bids [{:request #{event-b event-a}}])

                       ;; This bthread creates different outcomes based on order
                       :conditional-violator
                       (b/bids [{:wait-on #{:event-a}}
                                ;; If event-a happens first, request a violation
                                {:request #{{:type :violation
                                             :invariant-violated true}}}])}
            :check-deadlock? false})]

      (is result
          "Should find a violation (but only because it takes the :event-a path)")

      (when result
        ;; New format: check for :safety-violations vector
        (is (seq (:safety-violations result))
            "Should have safety violations in new format")

        (when-let [violation (first (:safety-violations result))]
          (is (= [event-a] (:path violation))
              "Path should include the full :event-a event before the violation"))))))

(deftest directly-check-branching-on-top-level-bid
  (testing "Model checker should explore all branches when multiple events could be selected"
    (let [;; Create a scenario where different paths lead to different outcomes
          ;; If model checker explores all branches, it should find the violation
          !events (atom [])
          _result
          (check/check
           {:bthreads {:top-level-events
                       (b/bids [{:request #{:event-b :event-a}}])

                       :a-mid-level-events
                       (b/bids [{:wait-on #{:event-a}}
                                {:request #{:event-a1}}])

                       :b-mid-level-events
                       (b/bids [{:wait-on #{:event-b}}
                                {:request #{:event-b1}}])

                       :a-terminate
                       (b/bids [{:wait-on #{:event-a1}}
                                {:request #{{:type :a-is-done
                                             :terminal true}}}])

                       :b1-low-level-events
                       (b/bids [{:wait-on #{:event-b1}}
                                {:request #{:event-b1i :event-b1ii
                                            :event-b1iii}}])

                       :b1i-terminal-event
                       (b/bids [{:wait-on #{:event-b1i}}
                                {:request #{{:type :bi1-is-done
                                             :terminal true}}}])
                       :b1ii-low-level-events
                       (b/bids [{:wait-on #{:event-b1ii}}
                                {:request #{:event-b1iiA}}])

                       :b1iii-low-level-events
                       (b/bids [{:wait-on #{:event-b1iii}}
                                {:request #{:event-b1iiiA :event-b1iiiB}}])

                       :watcher-bthread
                       (b/step (fn [_prev-state event]
                                 (swap! !events conj event)
                                 [nil {:wait-on #{:event-a :event-a1
                                                  :event-b :event-b1 :event-b1i
                                                  :event-b1ii :event-b1iiA
                                                  :event-b1iii :event-b1iiiA :event-b1iiiB}}]))}

            :check-deadlock? false})]
      (is (= #{nil :event-a :event-b :event-a1 :event-b1 :event-b1i
               :event-b1ii :event-b1iiA
               :event-b1iii :event-b1iiiA :event-b1iiiB}
             (into #{} @!events))))))

(deftest directly-test-branching-on-equal-priority-branches
  (testing "Model checker should follow all branches when they branch on bthreads with equal priority"
    (let [bthreads {:request-a
                    (b/bids [{:request #{{:type :a}}}])

                    :request-b
                    (b/bids [{:request #{:b}}])

                    :wait-on-a
                    (b/bids [{:wait-on #{:a}}
                             {:request #{{:type :a-confirmed
                                          :terminal true}}}])
                    :wait-on-b
                    (b/bids [{:wait-on #{:b}}
                             {:request #{{:type :b-confirmed
                                          :terminal true}}}])}
          result (check/check {:bthreads bthreads
                               :possible #{:a-confirmed
                                           :b-confirmed}})]
      (is (nil? result)))))

(deftest bid-priority-controls-branching-vs-preemption
  (testing "Equal-priority map bthreads branch, while higher bid :priority preempts lower tiers"
    (letfn [(make-equal-bthreads []
              {:request-a
               (b/bids [{:request #{:a}}])

               :request-b
               (b/bids [{:request #{:b}}])

               :finish-a
               (b/bids [{:wait-on #{:a}}
                        {:request #{{:type :a-confirmed :terminal true}}
                         :block #{:b}}
                        {:block #{:b}}])

               :finish-b
               (b/bids [{:wait-on #{:b}}
                        {:request #{{:type :b-confirmed :terminal true}}
                         :block #{:a}}
                        {:block #{:a}}])})
            (make-prioritized-bthreads []
              {:request-a
               (b/bids [{:request #{:a} :priority 1}])

               :request-b
               (b/bids [{:request #{:b}}])

               :finish-a
               (b/bids [{:wait-on #{:a}}
                        {:request #{{:type :a-confirmed :terminal true}}
                         :block #{:b}}
                        {:block #{:b}}])

               :finish-b
               (b/bids [{:wait-on #{:b}}
                        {:request #{{:type :b-confirmed :terminal true}}
                         :block #{:a}}
                        {:block #{:a}}])})]
      (let [equal-result (check/check {:bthreads (make-equal-bthreads)
                                       :possible #{:a-confirmed
                                                   :b-confirmed}
                                       :check-deadlock? false})
            prioritized-result (check/check {:bthreads (make-prioritized-bthreads)
                                             :possible #{:a-confirmed
                                                         :b-confirmed}
                                             :check-deadlock? false})]
        (is (nil? equal-result)
            "Default priority 0 keeps :request-a and :request-b competing equally")
        (is prioritized-result)
        (is (= #{:b-confirmed}
               (get prioritized-result :impossible)))))))

(deftest no-livelock-when-program-terminates
  (testing "Program that terminates normally should not be flagged as livelock"
    (let [result (check/check
                  {:bthreads {:terminate
                              (b/bids [{:request #{{:type :done :terminal true}}}])}
                   :check-livelock? true})]
      (is (nil? result)
          "Should find no violations when program terminates normally"))))

(deftest simplest-livelock-detected
  (testing "Infinite loop with no escape should be detected as livelock"
    (let [result (check/check
                  {:bthreads {:ping-pong
                              (b/round-robin [{:request #{:ping}}
                                              {:request #{:pong}}])}
                   :check-livelock? true})]
      (is (some? result)
          "Should detect a livelock")
      (when result
        ;; New format: check for :livelocks vector
        (is (seq (:livelocks result))
            "Should have livelocks in new format")

        (when-let [livelock (first (:livelocks result))]
          (is (vector? (:cycle livelock))
              "Should include the cycle")
          (is (seq (:cycle livelock))
              "Cycle should not be empty"))))))

(deftest scenario-cycle-is-visible-to-model-checker
  (testing "the model checker discovers a scenario's behavioral cycle"
    (let [result
          (check/check
           {:bthreads
            {:scenario
             (b/scenario
              [{:request #{:ping}}
               (fn [context]
                 (let [state (get context :state)]
                   {:bid {:request #{:pong}}
                    :state state
                    :next-step :first}))]
              {:initial-state :stable})}
            :check-livelock? true})]
      (is (= #{:ping :pong}
             (-> result :livelocks first :cycle set))))))

(deftest livelock-after-events
  (testing "Livelock after executing some events should report both path and cycle"
    ;; Use b/step to create a proper state machine that:
    ;; 1. Waits for :setup
    ;; 2. Then loops forever with :ping/:pong
    (let [setup-event {:type :setup :payload 42}
          wait-then-loop
          (b/step
           (fn [state event]
             (case (or state :waiting)
               :waiting (if (= :setup (e/type event))
                          [:ping {:request #{:ping}}]
                          [:waiting {:wait-on #{:setup}}])
               :ping [:pong {:request #{:pong}}]
               :pong [:ping {:request #{:ping}}])))

          result (check/check
                  {:bthreads {:setup-once
                              ;; Requests setup, then terminates
                              (b/bids [{:request #{setup-event}}])
                              :wait-then-loop
                              wait-then-loop}
                   :check-livelock? true})]
      (is (some? result)
          "Should detect a livelock")
      (when result
        ;; New format: check for :livelocks vector
        (is (seq (:livelocks result))
            "Should have livelocks in new format")

        (when-let [livelock (first (:livelocks result))]
          (is (vector? (:path livelock))
              "Should include the path")
          (is (seq (:path livelock))
              "Path should not be empty - should contain :setup")
          (is (= [:setup] (:path livelock))
              "Path should contain the :setup event before the cycle")
          (is (vector? (:cycle livelock))
              "Should include the cycle")
          (is (seq (:cycle livelock))
              "Cycle should not be empty")
          (is (= #{:ping :pong} (set (:cycle livelock)))
              "Cycle should contain the ping-pong events"))))))

(deftest livelock-check-disabled
  (testing "When :check-livelock? is false, livelock should not be reported"
    (let [result (check/check
                  {:bthreads {:ping-pong
                              (b/round-robin [{:request #{:ping}}
                                              {:request #{:pong}}])}
                   :check-livelock? false})]
      (is (nil? result)
          "Should not detect livelock when :check-livelock? is false"))))

(deftest livelock-with-terminating-branch
  (testing "Livelock detected even when one branch terminates"
    ;; Create a scenario where:
    ;; - One branch takes a terminal :terminate event
    ;; - Another branch takes :loop-start, which leads to infinite ping-pong
    ;; At the first sync point, model checker explores both branches.
    ;; The :terminate branch leads to termination (OK).
    ;; The :loop-start branch leads to livelock (VIOLATION).
    (let [chooser
          (b/bids [{:request #{:loop-start
                               {:type :terminate :terminal true}}}])

          looping-branch
          (b/step
           (fn [state event]
             (case (or state :waiting)
               :waiting (if (= :loop-start event)
                          [:ping {:request #{:ping}}]
                          [:waiting {:wait-on #{:loop-start}}])
               :ping [:pong {:request #{:pong}}]
               :pong [:ping {:request #{:ping}}])))

          result (check/check
                  {:bthreads {:chooser chooser
                              :looping looping-branch}
                   :check-livelock? true})]
      (is (some? result)
          "Should detect a livelock even though one branch terminates")
      (when result
        ;; New format: check for :livelocks vector
        (is (seq (:livelocks result))
            "Should have livelocks in new format")

        (when-let [livelock (first (:livelocks result))]
          (is (vector? (:path livelock))
              "Should include the path")
          ;; The path shows the events to reach the cycle entry.
          ;; It includes :loop-start which enters the looping branch.
          (is (some #(= :loop-start %) (:path livelock))
              "Path should contain :loop-start event that enters the looping branch")
          (is (vector? (:cycle livelock))
              "Should include the cycle")
          (is (seq (:cycle livelock))
              "Cycle should not be empty")
          (is (= #{:ping :pong} (set (:cycle livelock)))
              "Cycle should contain the ping-pong events"))))))

(deftest truncation-warning-when-max-nodes-exceeded
  (testing "Should warn when state space exploration is truncated due to max-nodes limit"
    (let [;; Create a bthread that generates many unique states
          ;; Each state increments a counter and requests a unique event
          counter-bthread (b/step
                           (fn [state _event]
                             (let [n (or state 0)]
                               [(inc n) {:request #{(keyword (str "event-" n))}}])))

          result (check/check
                  {:bthreads {:counter counter-bthread}
                   :max-nodes 5})] ;; Very small limit to force truncation

      (is (some? result)
          "Should return a result when truncated")

      (when result
        ;; New format: :truncated is a boolean flag
        (is (true? (:truncated result))
            "Should have :truncated true when max-nodes exceeded")))))

(deftest truncation-suppresses-hot-liveness-violations
  (testing "Should not report hot-state liveness violations from a truncated graph"
    (let [result (check/check
                  {:bthreads
                   {:worker (b/bids [{:request #{:event-0}}
                                     {:request #{:event-1}}
                                     {:request #{:event-2}}
                                     {:request #{:event-3}}
                                     {:request #{:event-4}}
                                     {:hot true}])}
                   :max-nodes 2})]
      (is (some? result)
          "Should still return a truncation result")
      (when result
        (is (true? (:truncated result))
            "Should mark the result as truncated")
        (is (nil? (:liveness-violation result))
            "Should suppress liveness violations when exploration is truncated")
        (is (nil? (:deadlocks result))
            "Should suppress deadlocks when exploration is truncated")))))

(deftest truncation-suppresses-impossible-events
  (testing "Should not report impossible events from a truncated graph"
    (let [result (check/check
                  {:bthreads {:worker (b/bids [{:request #{:a}}
                                               {:request #{:b}}
                                               {:request #{:payment}}])}
                   :possible #{:payment}
                   :max-nodes 2})]
      (is (some? result)
          "Should still return a truncation result")
      (when result
        (is (true? (:truncated result))
            "Should mark the result as truncated")
        (is (nil? (:impossible result))
            "Should suppress impossible events when exploration is truncated")))))

(deftest hot-deadlock-reports-liveness-and-deadlock
  (testing "Hot deadlocks appear under :liveness-violation and :deadlocks"
    (let [result (check/check {:bthreads (make-hot-deadlock-bthreads)})]
      (is (some? result)
          "Should detect the hot deadlock")
      (when result
        (is (map? (:liveness-violation result))
            "Should report the hot deadlock as a liveness violation")
        (is (seq (:deadlocks result))
            "Should still report the structural deadlock")
        (when-let [violation (:liveness-violation result)]
          (is (some? (:node-id violation))
              "Should report the violating node")
          (is (= [:setup] (edge-types (:path-edges violation)))
              "Path witness should include the edge into the hot deadlock")
          (is (not (contains? violation :cycle-edges))
              "Deadlock witness should not include a cycle")
          (is (:hot (:state violation))
              "Violation should report the hot node state")
          (is (not (contains? violation :property)))
          (is (not (contains? violation :quantifier)))
          (is (not (contains? violation :trace))))))))

(deftest hot-cycle-liveness-violation-reported-without-livelock-check
  (testing "Hot cycles still report :liveness-violation when structural livelock checking is disabled"
    (let [result (check/check {:bthreads (make-hot-cycle-bthreads)
                               :check-livelock? false})]
      (is (some? result)
          "Should detect the hot cycle")
      (when result
        (is (map? (:liveness-violation result))
            "Should report the hot cycle as a liveness violation")
        (is (nil? (:livelocks result))
            "Should not report structural livelocks when disabled")
        (when-let [violation (:liveness-violation result)]
          (is (= [:setup] (edge-types (:path-edges violation)))
              "Path witness should stop at the hot cycle entry")
          (is (= [:ping :pong] (edge-types (:cycle-edges violation)))
              "Cycle witness should contain the hot cycle edges")
          (is (:hot (:state violation))
              "Violation should report the hot entry state"))))))

(deftest hot-cycle-still-reports-livelock
  (testing "Hot cycles overlap with structural :livelocks"
    (let [result (check/check {:bthreads (make-hot-cycle-bthreads)})]
      (is (some? result)
          "Should detect the hot cycle")
      (when result
        (is (map? (:liveness-violation result))
            "Should report the hot cycle as a liveness violation")
        (is (seq (:livelocks result))
            "Should still report the structural livelock")))))

(deftest possible-check-satisfied-one-path
  (testing "Possible check is satisfied when ANY path contains the event"
    ;; This is Cycle 2.6: possibility check with one satisfying path
    ;; Two branches:
    ;; - One branch requests :failure then terminates (no :payment)
    ;; - Other branch requests :payment then terminates
    ;; The liveness property requires :payment to occur on AT LEAST ONE path
    ;; Expected: nil (no violation) because the :payment path satisfies the property

    ;; Strategy: Two bthreads that both offer events at the first sync point
    ;; This creates branching that the model checker will explore
    (let [failure-path
          (b/bids [{:request #{:failure}}
                   {:request #{{:type :done-a :terminal true}}}])

          payment-path
          (b/bids [{:request #{:payment}}
                   {:request #{{:type :done-b :terminal true}}}])

          result (check/check
                  {:bthreads {:failure-branch failure-path
                              :payment-branch payment-path}
                   :possible #{:payment}})]

      ;; Should return nil - no violation because payment-branch satisfies the property
      (is (nil? result)
          "Should return nil when possible check is satisfied on at least one path"))))

(deftest possible-check-violation-no-path-satisfies
  (testing "Possible check violation violation when NO path satisfies the predicate"
    (let [failure-path-a
          (b/bids [{:request #{:failure-a}}
                   {:request #{{:type :done-a :terminal true}}}])

          failure-path-b
          (b/bids [{:request #{:failure-b}}
                   {:request #{{:type :done-b :terminal true}}}])

          result (check/check
                  {:bthreads {:failure-branch-a failure-path-a
                              :failure-branch-b failure-path-b}
                   :possible #{:payment}})]

      (is (= #{:payment} (:impossible result))
          "Should detect impossible event when no path contains the requested event"))))

(deftest possible-and-hot-liveness-report-separately
  (testing "Reachability checks via :possible stay separate from hot-state liveness"
    (let [result (check/check
                  {:bthreads {:order (b/bids [{:request #{:start-order}}])
                              :await-payment (b/bids [{:wait-on #{:start-order}}
                                                      {:wait-on #{:payment}
                                                       :hot true}])}
                   :possible #{:payment}})]
      (is (some? result)
          "Should report violations when payment is unreachable and the model stays hot")
      (is (= #{:payment} (:impossible result))
          "Should report the unreachable scenario via :impossible")
      (is (map? (:liveness-violation result))
          "Should report the hot-state witness separately under :liveness-violation")
      (is (seq (:deadlocks result))
          "Should still report the structural deadlock"))))

(deftest possible-check-satisfied-in-cycle
  (testing "Possible checks should still succeed when the event appears in a reachable cycle"
    (let [result (check/check
                  {:bthreads {:payment-loop
                              (b/round-robin [{:request #{:payment}}
                                              {:request #{:ack}}])}
                   :check-livelock? false ;; Disable structural livelock to isolate liveness
                   :possible #{:payment}})]

      (is (nil? result)
          "Should return nil when possible check is satisfied in cycle"))))

(deftest possible-satisfied-via-spawned-environment-bthread
  (testing "Possible event check should see terminal paths reached through spawned environment bthreads"
    ;; Regression: the state-space search currently misses the :c -> ::done path when
    ;; an environment bthread spawns the bthread that requests :c.
    (let [control-result
          (check/check
           {:bthreads {::scenario
                       (b/bids [{:wait-on #{:c}}
                                {:request #{{:type ::done
                                             :terminal true}}}])}
            :environment-bthreads {::init
                                   (b/bids [{:request #{:a}}
                                            {:request #{:b}}
                                            {:request #{:c}}])}
            :possible #{::done}
            :check-deadlock? false})

          bug-result
          (check/check
           {:bthreads {::scenario
                       (b/bids [{:wait-on #{:c}}
                                {:request #{{:type ::done
                                             :terminal true}}}])}
            :environment-bthreads {::init
                                   (b/bids [{:request #{:a}}
                                            {:request #{:b}}
                                            (fn [_]
                                              {:bthreads
                                               {::create
                                                (b/bids [{:request #{:c}}])}})])}
            :possible #{::done}
            :check-deadlock? false})]

      (is (nil? control-result)
          "Sanity check: direct environment path to ::done should satisfy the possibility check")
      (is (nil? bug-result)
          "Spawned environment path to ::done should also satisfy the possibility check"))))

(deftest possibility-check-preserves-satisfying-branch-after-convergence
  (testing "Possibility check should succeed when one branch satisfies the property before paths converge"
    (let [result
          (check/check
           {:bthreads {::brancher (b/bids [{:request #{:a :b}}])
                       ::finisher (b/bids [{:wait-on #{:a :b}}
                                           {:request #{{:type ::done
                                                        :terminal true}}}])}
            :possible #{:a}
            :check-deadlock? false
            :check-livelock? false})]

      (is (nil? result)
          "A trace :a -> ::done exists, so possibility check for :a should pass"))))

(deftest empty-bthreads-returns-nil
  (testing "Empty bthreads returns deadlock (empty program has no events and cannot terminate)"
    ;; What happens when we call check with no bthreads?
    ;; Actual behavior: Returns {:type :deadlock ...}
    ;; Rationale: An empty program has no events to execute and no way to reach
    ;; a terminal state, so it's technically deadlocked at the initial state.
    (let [result-map (check/check {:bthreads {}})]
      ;; New format: check for :deadlocks vector
      (is (seq (:deadlocks result-map))
          "Empty bthreads map should return deadlock in new format")

      (when-let [deadlock (first (:deadlocks result-map))]
        (is (= [] (:path deadlock))
            "Path should be empty (deadlocked at initial state)")
        (is (= {} (get-in deadlock [:state :bthread->bid]))
            "State should have no bthreads")))

    (let [result-vec (check/check {:bthreads []})]
      (is (seq (:deadlocks result-vec))
          "Empty bthreads vector coerces to empty map and returns deadlock")
      (when-let [deadlock (first (:deadlocks result-vec))]
        (is (= [] (:path deadlock))
            "Path should be empty (deadlocked at initial state)")))))

;; =============================================================================
;; Phase 4: New return format tests
;; =============================================================================

(deftest new-format-single-deadlock
  (testing "Single deadlock returns in new format {:deadlocks [...]}"
    (let [result (check/check
                  {:bthreads {:simple
                              (b/bids [{:request #{{:type :a}}}
                                       {:request #{{:type :b}}}])}
                   :check-deadlock? true})]

      (is (some? result)
          "Should detect deadlock")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; New format: :deadlocks is a vector
        (is (vector? (:deadlocks result))
            "Result should have :deadlocks as a vector")

        (is (= 1 (count (:deadlocks result)))
            "Should have exactly one deadlock")

        (let [deadlock (first (:deadlocks result))]
          ;; Individual violation does NOT have :type key
          (is (nil? (:type deadlock))
              "Individual deadlock should NOT have :type key")

          (is (vector? (:path deadlock))
              "Deadlock should have :path")

          (is (map? (:state deadlock))
              "Deadlock should have :state"))))))

(deftest new-format-single-livelock
  (testing "Single livelock returns in new format {:livelocks [...]}"
    (let [result (check/check
                  {:bthreads {:ping-pong
                              (b/round-robin [{:request #{:ping}}
                                              {:request #{:pong}}])}
                   :check-livelock? true})]

      (is (some? result)
          "Should detect livelock")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; New format: :livelocks is a vector
        (is (vector? (:livelocks result))
            "Result should have :livelocks as a vector")

        (is (= 1 (count (:livelocks result)))
            "Should have exactly one livelock")

        (let [livelock (first (:livelocks result))]
          ;; Individual violation does NOT have :type key
          (is (nil? (:type livelock))
              "Individual livelock should NOT have :type key")

          (is (vector? (:path livelock))
              "Livelock should have :path")

          (is (vector? (:cycle livelock))
              "Livelock should have :cycle")

          (is (= #{:ping :pong} (set (:cycle livelock)))
              "Cycle should contain ping-pong events"))))))

(deftest new-format-single-safety-violation
  (testing "Single safety violation returns in new format {:safety-violations [...]}"
    (let [result (check/check
                  {:bthreads {:violator
                              (b/bids [{:request #{{:type :violation
                                                    :invariant-violated true}}}])}})]

      (is (some? result)
          "Should detect safety violation")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; New format: :safety-violations is a vector
        (is (vector? (:safety-violations result))
            "Result should have :safety-violations as a vector")

        (is (= 1 (count (:safety-violations result)))
            "Should have exactly one safety violation")

        (let [violation (first (:safety-violations result))]
          ;; Individual violation does NOT have :type key
          (is (nil? (:type violation))
              "Individual safety violation should NOT have :type key")

          (is (map? (:event violation))
              "Safety violation should have :event")

          (is (= :violation (:type (:event violation)))
              "Event should have type :violation")

          (is (vector? (:path violation))
              "Safety violation should have :path")

          (is (map? (:state violation))
              "Safety violation should have :state"))))))

(deftest new-format-single-liveness-violation
  (testing "Single hot-state liveness violation returns the direct witness shape"
    (let [result (check/check {:bthreads (make-hot-terminal-bthreads)})]

      (is (some? result)
          "Should detect liveness violation")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; New format: :liveness-violation is a single map
        (is (map? (:liveness-violation result))
            "Result should have :liveness-violation as a map")

        (let [violation (:liveness-violation result)]
          ;; Individual violation does NOT have :type key
          (is (nil? (:type violation))
              "Individual liveness violation should NOT have :type key")

          (is (some? (:node-id violation))
              "Liveness violation should have :node-id")

          (is (= [:done] (edge-types (:path-edges violation)))
              "Path edges should witness the hot terminal event")

          (is (not (contains? violation :cycle-edges))
              "Hot terminal violation should not include a cycle witness")

          (is (map? (:state violation))
              "Liveness violation should have :state")

          (is (:hot (:state violation))
              "Violating state should be hot")

          (is (not (contains? violation :property)))
          (is (not (contains? violation :quantifier)))
          (is (not (contains? violation :trace))))))))

(deftest new-format-no-violations
  (testing "No violations returns nil"
    (let [result (check/check
                  {:bthreads {:terminate-successfully
                              (b/bids [{:request #{{:type :done :terminal true}}}])}})]

      (is (nil? result)
          "Should return nil when no violations exist"))))

(deftest new-format-truncated
  (testing "Truncation adds :truncated true to result map"
    (let [;; Create a bthread that generates many unique states
          counter-bthread (b/step
                           (fn [state _event]
                             (let [n (or state 0)]
                               [(inc n) {:request #{(keyword (str "event-" n))}}])))

          result (check/check
                  {:bthreads {:counter counter-bthread}
                   :max-nodes 5})] ;; Very small limit to force truncation

      (is (some? result)
          "Should return a result when truncated")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; New format: :truncated is a boolean flag
        (is (true? (:truncated result))
            "Result should have :truncated true when max-nodes exceeded")

        ;; Old format had :max-nodes and :message - new format just has :truncated flag
        (is (nil? (:max-nodes result))
            "New format should NOT have :max-nodes key")

        (is (nil? (:message result))
            "New format should NOT have :message key")))))

(deftest new-format-multiple-violation-types
  (testing "Multiple violation types (livelock AND safety) all returned in categorized map"
    ;; This test creates a scenario where both a livelock AND a safety violation exist
    ;; We do this by having a nondeterministic choice at the first sync point:
    ;; - If :start-loop is chosen, we enter an infinite ping-pong loop (livelock)
    ;; - If :start-violation is chosen, we trigger a safety violation
    ;; The model checker explores BOTH branches and should find BOTH violations
    (let [result (check/check
                  {:bthreads
                   {:choice
                    ;; At the first sync point, we can either start the loop OR trigger violation
                    (b/bids [{:request #{:start-loop :start-violation}}])

                    :looper
                    ;; If :start-loop is chosen, loop forever on ping-pong
                    (b/step
                     (fn [state event]
                       (case (or state :waiting)
                         :waiting (if (= :start-loop event)
                                    [:ping {:request #{:ping}}]
                                    [:waiting {:wait-on #{:start-loop}}])
                         :ping [:pong {:request #{:pong}}]
                         :pong [:ping {:request #{:ping}}])))

                    :violator
                    ;; If :start-violation is chosen, trigger a safety violation
                    (b/on :start-violation
                          (constantly {:request #{{:type :bad :invariant-violated true}}}))}})]

      (is (some? result)
          "Should detect violations")

      (when result
        ;; New format: no top-level :type key
        (is (nil? (:type result))
            "Result should NOT have top-level :type key in new format")

        ;; Should have BOTH categories
        (is (vector? (:livelocks result))
            "Result should have :livelocks vector")

        (is (vector? (:safety-violations result))
            "Result should have :safety-violations vector")

        (is (= 1 (count (:livelocks result)))
            "Should have one livelock")

        (is (= 1 (count (:safety-violations result)))
            "Should have one safety violation")

        ;; Verify livelock
        (let [livelock (first (:livelocks result))]
          (is (vector? (:cycle livelock))
              "Livelock should have :cycle")
          (is (= #{:ping :pong} (set (:cycle livelock)))
              "Cycle should contain ping-pong events"))

        ;; Verify safety violation
        (let [violation (first (:safety-violations result))]
          (is (= :bad (:type (:event violation)))
              "Safety violation event should have type :bad"))))))

(defn- cancellable-work-steps
  []
  [{:request #{:work}}
   {:request #{:more-work}}
   {:request #{{:type :work-done :terminal true}}}])

(defn- check-cancellable-work
  "Model check `worker-bthreads` racing a canceller.

  Work events after `:cancel` are safety violations, and both the completed
  and the cancelled outcomes must be reachable. `possible` adds events that
  must also be reachable."
  ([worker-bthreads]
   (check-cancellable-work worker-bthreads #{}))
  ([worker-bthreads possible]
   (check/check
    {:bthreads (assoc worker-bthreads
                      :canceller
                      (b/scenario [{:request #{:cancel}}
                                   {:request #{{:type :cancelled
                                                :terminal true}}}]))
     :safety-bthreads
     {:no-work-after-cancel
      (b/scenario [{:wait-on #{:cancel}}
                   {:wait-on #{:work :more-work}}
                   {:request #{{:type :worked-after-cancel
                                :invariant-violated true}}}])}
     :possible (into #{:work-done :cancelled} possible)})))

(deftest scenario-until-model-check
  (testing "Without :until, the checker finds work continuing after :cancel"
    (let [result (check-cancellable-work
                  {:worker (b/scenario (cancellable-work-steps))})]
      (is (= :worked-after-cancel
             (-> result :safety-violations first :event :type)))))

  (testing ":until shuts the scenario down on every path through :cancel"
    (is (nil? (check-cancellable-work
               {:worker (b/scenario (cancellable-work-steps)
                                    {:until #{:cancel}})})))))

;; Children are created inside function steps so each branch gets a fresh
;; instance. Child instances embedded in literal bids are shared across the
;; checker's branches, and their state is not restored between branches.
(deftest scenario-until-model-check-with-spawning
  (testing "A spawned child scenario with :until shuts down"
    (is (nil? (check-cancellable-work
               {:parent (b/scenario
                         [(fn [_]
                            {:bid {:bthreads
                                   {:worker (b/scenario
                                             (cancellable-work-steps)
                                             {:until #{:cancel}})}}})])}))))

  (testing "An :until scenario that spawns a child alongside its request"
    (is (nil? (check-cancellable-work
               {:worker (b/scenario
                         (assoc (cancellable-work-steps)
                                0
                                (fn [_]
                                  {:bid {:request #{:work}
                                         :bthreads
                                         {:audit (b/scenario
                                                  [{:wait-on #{:work}}
                                                   {:request #{:audited}}])}}}))
                         {:until #{:cancel}})}
               #{:audited}))
        "The parent shuts down on :cancel and its child still runs"))

  (testing "An :until scenario hands off to a child on a spawn-only step"
    (is (nil? (check-cancellable-work
               {:worker (b/scenario
                         [{:request #{:work}}
                          (fn [_]
                            {:bid {:bthreads
                                   {:finisher (b/scenario
                                               (rest (cancellable-work-steps))
                                               {:until #{:cancel}})}}})]
                         {:until #{:cancel}})})))))

;; ---------------------------------------------------------------------------
;; Spawned bthreads must be new instances
;;
;; A child bthread held in a parent's literal step is one instance. When the
;; checker explores a second path to that step, the parent hands over the
;; instance that already ran on the first path. The checker reports this as a
;; `:pavlov/reused-bthread-instance` safety violation.

(def ^:private reused-bthread-instance
  :pavlov/reused-bthread-instance)

(def ^:private child-wakes #{:go :other})

(defn- make-woken-child
  []
  (b/scenario
   [{:wait-on child-wakes}
    (fn [{:keys [event]}]
      {:bid {:request #{{:type :child-woke :by (e/type event)}}}})]))

(defn- make-woken-by-a-wake-event-safety
  []
  (b/scenario
   [{:wait-on #{:child-woke}}
    (fn [{:keys [event]}]
      {:bid (if (contains? child-wakes (:by event))
              {:wait-on #{:child-woke}}
              {:request #{{:type :bad-wake :by (:by event)
                           :invariant-violated true :terminal true}}})
       :next-step :current})]))

(defn- make-parent-with-literal-spawn
  []
  (b/scenario [{:wait-on #{:start}}
               {:bthreads {::child (make-woken-child)}}]))

(defn- make-parent-with-function-spawn
  []
  (b/scenario [{:wait-on #{:start}}
               (fn [_] {:bid {:bthreads {::child (make-woken-child)}}})]))

(defn- make-env-branching-before-spawn
  []
  (b/scenario
   [{:request #{:a :b}}
    (fn [{:keys [event]}] {:bid {:request #{:start}} :state (e/type event)})
    {:request #{:go :other}}
    {:wait-on #{:child-woke}}
    {:request #{{:type :done :terminal true}}}]))

(defn- make-respawner
  [make-child]
  (b/scenario
   [{:wait-on #{:start}}
    (fn [_]
      {:bid {:wait-on #{:start}
             :bthreads {::child (make-child)}}
       :next-step :current})]))

(defn- make-env-starting-twice
  []
  (b/scenario [{:request #{:start}}
               {:request #{:start}}
               {:request #{:go}}
               {:wait-on #{:child-woke}}
               {:request #{{:type :done :terminal true}}}]))

(defn- violation-types
  [result]
  (into #{} (map (comp e/type :event)) (:safety-violations result)))

(deftest literal-spawn-reached-by-two-paths-is-a-reused-instance
  (let [result (check/check
                {:bthreads {:env (make-env-branching-before-spawn)
                            :parent (make-parent-with-literal-spawn)}
                 :safety-bthreads {:safety (make-woken-by-a-wake-event-safety)}})
        violation (first (:safety-violations result))]
    (is (= #{reused-bthread-instance} (violation-types result))
        "The checker reports the reuse, not a child woken by a nil event")
    (is (= ::child (:bthread-name (:event violation))))
    (is (= :start (e/type (peek (:path violation))))
        "The path ends with the event that spawned the reused instance")))

(deftest function-spawn-reached-by-two-paths-passes
  (is (nil? (check/check
             {:bthreads {:env (make-env-branching-before-spawn)
                         :parent (make-parent-with-function-spawn)}
              :safety-bthreads {:safety (make-woken-by-a-wake-event-safety)}}))))

(deftest respawning-one-instance-is-a-reused-instance
  (let [shared (make-woken-child)
        result (check/check
                {:bthreads {:env (make-env-starting-twice)
                            :parent (make-respawner (constantly shared))}
                 :safety-bthreads {:safety (make-woken-by-a-wake-event-safety)}})]
    (is (= #{reused-bthread-instance} (violation-types result)))
    (is (= {:bthread-name ::child :parent :parent}
           (-> result :safety-violations first :event
               (select-keys [:bthread-name :parent])))
        "A parent that keeps a bid is named")))

(deftest respawning-new-instances-passes
  (is (nil? (check/check
             {:bthreads {:env (make-env-starting-twice)
                         :parent (make-respawner make-woken-child)}
              :safety-bthreads {:safety (make-woken-by-a-wake-event-safety)}}))))

;; Shape from an application: a job resumes, waits for an ending event, then
;; spawns a looping `requests` child that turns its waking event into a job.

(def ^:private job-ends #{:question :answered})

(defn- make-requests
  []
  (b/scenario
   [{:wait-on #{:msg :ready}}
    (fn [{:keys [event]}]
      {:bid {:request #{{:type :started
                         :job ({:msg :job/message :ready :job/ready}
                               (e/type event))}}}})
    (fn [_] {:bid {:wait-on job-ends} :next-step :first})]))

(defn- make-resume
  [spawn-step]
  (b/scenario [{:request #{{:type :started :job :continue}}}
               {:wait-on job-ends}
               spawn-step]))

(defn- make-job-env
  []
  (b/scenario
   [{:wait-on #{:started}}
    {:request job-ends}
    {:request #{:msg :ready}}
    {:wait-on #{:started}}
    {:request job-ends}
    {:request #{{:type :done :terminal true}}}]))

(defn- make-started-has-a-job-safety
  []
  (b/scenario
   [{:wait-on #{:started}}
    (fn [{:keys [event]}]
      {:bid (if (some? (:job event))
              {:wait-on #{:started}}
              {:request #{{:type :bad-started
                           :invariant-violated true :terminal true}}})
       :next-step :current})]))

(deftest literal-spawn-of-a-looping-child-is-a-reused-instance
  (let [result (check/check
                {:bthreads {:env (make-job-env)
                            :resume (make-resume
                                     {:bthreads {::requests (make-requests)}})}
                 :safety-bthreads {:safety (make-started-has-a-job-safety)}})]
    (is (= #{reused-bthread-instance} (violation-types result)))))

(deftest function-spawn-of-a-looping-child-passes
  (is (nil? (check/check
             {:bthreads {:env (make-job-env)
                         :resume (make-resume
                                  (fn [_]
                                    {:bid {:bthreads {::requests (make-requests)}}}))}
              :safety-bthreads {:safety (make-started-has-a-job-safety)}}))))

(deftest check-validates-map-categories-and-disjoint-bthread-names
  (testing "Coerces legacy [name bthread] vectors via into {} so existing callers keep working"
    (is (nil? (check/check
               {:bthreads [[:a (b/bids [{:request #{:tick}}])]
                           [:b (b/bids [{:wait-on #{:tick}}
                                        {:request #{{:type :done :terminal true}}}])]]
                :environment-bthreads [[:env {:wait-on #{:never}}]]
                :safety-bthreads [[:safe {:wait-on #{:never}}]]}))))

  (testing "Rejects malformed non-map/non-pair collections in any bthread category"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":bthreads must be a map"
         (check/check {:bthreads [:not-a-pair]})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":environment-bthreads must be a map"
         (check/check {:bthreads {:a (b/bids [{:request #{{:type :done :terminal true}}}])}
                       :environment-bthreads :not-a-map})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":safety-bthreads must be a map"
         (check/check {:bthreads {:a (b/bids [{:request #{{:type :done :terminal true}}}])}
                       :safety-bthreads [:not-a-pair]}))))

  (testing "Rejects duplicate bthread names across categories instead of silently overwriting"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Duplicate bthread names"
         (check/check {:bthreads {:shared (b/bids [{:request #{{:type :done :terminal true}}}])}
                       :environment-bthreads {:shared (b/bids [{:request #{:tick}}])}})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Duplicate bthread names"
         (check/check {:bthreads {:shared (b/bids [{:request #{{:type :done :terminal true}}}])}
                       :safety-bthreads {:shared {:wait-on #{:never}}}})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Duplicate bthread names"
         (check/check {:bthreads {:main (b/bids [{:request #{{:type :done :terminal true}}}])}
                       :environment-bthreads {:shared (b/bids [{:request #{:tick}}])}
                       :safety-bthreads {:shared {:wait-on #{:never}}}})))))

(deftest safety-bthreads-preempt-high-priority-domain-bthreads
  (testing "Safety bthreads default to ##Inf so urgent domain bids cannot starve violations"
    (let [result (check/check
                  {:bthreads
                   {:urgent-worker
                    (b/scenario [{:request #{:bad-step} :priority 100}
                                 {:request #{{:type :done :terminal true}}
                                  :priority 100}])}
                   :safety-bthreads
                   {:catch-bad-step
                    (b/scenario [{:wait-on #{:bad-step}}
                                 {:request #{{:type :bad-step-violated
                                              :invariant-violated true
                                              :terminal true}}}])}})]
      (is (= #{:bad-step-violated} (violation-types result)))
      (is (= [:bad-step] (mapv e/type (:path (first (:safety-violations result))))))))

  (testing "Wait-only and blocking plain-map safety bthreads do not interfere with domain tiers"
    (let [result (check/check
                  {:bthreads
                   {:domain (b/bids [{:request #{:work}}
                                     {:request #{{:type :done :terminal true}}}])}
                   :safety-bthreads
                   {:watcher (b/scenario [{:wait-on #{:never}}
                                          {:request #{{:type :unreachable-violation
                                                       :invariant-violated true}}}])
                    :blocker {:block #{:forbidden}}}})]
      (is (nil? result)))))

(deftest environment-bthreads-default-zero-vs-external-priority-super-step
  (let [make-domain
        (fn []
          {:acquire-lock (b/scenario [{:wait-on #{:ui/submit}}
                                      {:request #{:checkout/locked}}
                                      {:request #{{:type :checkout/done :terminal true}}}])
           :prevent-double-submit (b/scenario [{:wait-on #{:checkout/locked}}
                                               {:block #{:ui/submit}}])})
        make-safety
        (fn []
          {:no-double-submit
           (b/scenario [{:wait-on #{:ui/submit}}
                        {:wait-on #{:ui/submit}}
                        {:request #{{:type :double-submit
                                     :invariant-violated true
                                     :terminal true}}}])})
        make-env
        (fn []
          {:user-clicks (b/repeat 2 {:request #{:ui/submit}})})]
    (testing "Unwrapped :environment-bthreads default to 0 and interleave with domain bids"
      (let [result (check/check {:bthreads (make-domain)
                                 :environment-bthreads (make-env)
                                 :safety-bthreads (make-safety)})]
        (is (= #{:double-submit} (violation-types result)))))

    (testing "b/with-priority at bp/external-priority places queued external inputs below domain cascades"
      (let [result (check/check {:bthreads (make-domain)
                                 :environment-bthreads
                                 (update-vals (make-env)
                                              #(b/with-priority bp/external-priority %))
                                 :safety-bthreads (make-safety)})]
        (is (nil? result))))))

(deftest check-falls-through-blocked-higher-priority-tier
  (let [result (check/check
                {:bthreads
                 {:urgent (b/bids [{:request #{:blocked-urgent} :priority 10}])
                  :blocker {:block #{:blocked-urgent}}
                  :fallback (b/bids [{:request #{{:type :fallback-done
                                                  :terminal true}}
                                      :priority -10}])}
                 :possible #{:fallback-done}})]
    (is (nil? result))))

(deftest check-enforces-block-where-and-catches-invalid-matchers
  (testing "additive :block-where compliance rule prevents safety violations while allowing valid wires"
    (let [result
          (check/check
           {:bthreads
            {:compliance {:block-where
                          {:wire/send [:and
                                       [:> :amount 10000]
                                       [:not {:dual-approved? true}]]}}
             :finish (b/scenario [{:wait-on #{:wire/send}}
                                  {:request #{{:type :done :terminal true}}}])}
            :environment-bthreads
            {:transfers (b/bids [{:request #{{:type :wire/send :amount 25000 :dual-approved? false}
                                             {:type :wire/send :amount 500 :dual-approved? false}
                                             {:type :wire/send :amount 25000 :dual-approved? true}}}])}
            :safety-bthreads
            {:no-unapproved-large-wire
             (b/scenario [{:wait-where {:wire/send [:and
                                                    [:> :amount 10000]
                                                    [:not {:dual-approved? true}]]}}
                          {:request #{{:type :violation/unapproved-wire
                                       :invariant-violated true
                                       :terminal true}}}])}
            :possible #{:done}
            :max-nodes 50})]
      (is (nil? result))))

  (testing "invalid bid matcher is reported automatically as a safety violation"
    (let [result (check/check
                  {:bthreads {:broken (b/bids [{:wait-where {:a [:no/such-op 1]}}])}
                   :max-nodes 20})]
      (is (= #{:pavlov/invalid-bid-matcher} (violation-types result))))))

(deftest check-possible-where-and-event-matcher
  (testing ":possible-where passes when all payload-specific events are reachable"
    (let [result
          (check/check
           {:bthreads
            {:ledger (b/bids [{:request #{{:type :account/withdraw :account-id "acct-42" :amount 100}
                                          {:type :account/withdraw :account-id "acct-99" :amount 250}}}
                              {:request #{{:type :done :terminal true}}}])}
            :possible-where [[:account/withdraw {:account-id "acct-42"}]
                             [:account/withdraw [:and {:account-id "acct-99"} [:> :amount 200]]]]
            :max-nodes 500})]
      (is (nil? result))))

  (testing ":possible-where reports :impossible-where when :block-where blocks an expected payload"
    (let [result
          (check/check
           {:bthreads
            {:fraud-hold {:block-where {:account/withdraw {:account-id "acct-42"}}}
             :ledger (b/bids [{:request #{{:type :account/withdraw :account-id "acct-42"}
                                          {:type :account/withdraw :account-id "acct-99"}}}
                              {:request #{{:type :done :terminal true}}}])}
            :possible-where [[:account/withdraw {:account-id "acct-42"}]
                             [:account/withdraw {:account-id "acct-99"}]]
            :max-nodes 500})]
      (is (= {:impossible-where [[:account/withdraw {:account-id "acct-42"}]]}
             result))))

  (testing ":possible-where is suppressed when graph exploration is truncated"
    (let [result
          (check/check
           {:bthreads
            {:chain (b/bids [{:request #{:a}}
                             {:request #{:b}}
                             {:request #{:c}}
                             {:request #{{:type :done :terminal true}}}])}
            :possible-where [[:never/happens {:id 1}]]
            :max-nodes 2})]
      (is (true? (:truncated result)))
      (is (not (contains? result :impossible-where)))))

  (testing ":possible-where validates clauses eagerly"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":possible-where must be a vector, sequence, or set"
         (check/check
          {:bthreads {:ok (b/bids [{:request #{{:type :done :terminal true}}}])}
           :possible-where {:account/withdraw {:account-id "acct-42"}}
           :max-nodes 500})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Each :possible-where clause must be a \[event-type matcher\] 2-element vector"
         (check/check
          {:bthreads {:ok (b/bids [{:request #{{:type :done :terminal true}}}])}
           :possible-where [:account/withdraw]
           :max-nodes 500})))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid :possible-where clause"
         (check/check
          {:bthreads {:ok (b/bids [{:request #{{:type :done :terminal true}}}])}
           :possible-where [[:account/withdraw [:no/such-op 1]]]
           :max-nodes 500}))))

  (testing ":event-matcher option is threaded into graph/->lts and :possible-where"
    (let [custom-matcher
          (reify match-proto/EventMatcher
            (matches? [_ matcher event]
              (if (and (vector? matcher) (= :custom/vip? (first matcher)))
                (= (second matcher) (:tier event))
                (match-proto/matches? match/default-matcher matcher event)))
            (matcher-problem [_ matcher]
              (if (and (vector? matcher)
                       (= 2 (count matcher))
                       (= :custom/vip? (first matcher)))
                nil
                (match-proto/matcher-problem match/default-matcher matcher))))
          passing
          (check/check
           {:bthreads
            {:gate {:block-where {:order/submit [:custom/vip? :blocked]}}
             :orders (b/bids [{:request #{{:type :order/submit :tier :blocked}
                                          {:type :order/submit :tier :gold}}}
                              {:request #{{:type :done :terminal true}}}])}
            :event-matcher custom-matcher
            :possible-where [[:order/submit [:custom/vip? :gold]]]
            :max-nodes 500})
          failing
          (check/check
           {:bthreads
            {:gate {:block-where {:order/submit [:custom/vip? :blocked]}}
             :orders (b/bids [{:request #{{:type :order/submit :tier :blocked}
                                          {:type :order/submit :tier :gold}}}
                              {:request #{{:type :done :terminal true}}}])}
            :event-matcher custom-matcher
            :possible-where [[:order/submit [:custom/vip? :blocked]]]
            :max-nodes 500})]
      (is (nil? passing))
      (is (= {:impossible-where [[:order/submit [:custom/vip? :blocked]]]}
             failing)))))

(deftest a-step-is-run-once-per-local-state-and-event
  (testing "An unrelated bthread does not make the checker re-run a step"
    (let [calls (atom 0)
          counted (b/scenario [{:wait-on #{:tick}}
                               (fn [_]
                                 (swap! calls inc)
                                 {:bid {:wait-on #{:never}}})])]
      (check/check {:bthreads {:counted counted
                               :ticker (b/bids [{:request #{:tick}}])
                               :other (b/bids (repeat 20 {:request #{:noise}}))}
                    :check-deadlock? false})
      (is (= 1 @calls)))))
