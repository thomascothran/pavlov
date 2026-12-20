(ns tech.thomascothran.pavlov.bthread-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :squint [cljs.test :refer [deftest is testing]]
               :cljs [cljs.test :refer-macros [deftest is testing]])
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bthread.defaults]
            [tech.thomascothran.pavlov.event.proto :as event-proto]))

(deftest test-serde-on-maps
  (let [bthread {:name :test-bthread
                 :request #{:test-event}}]
    (is (= bthread
           (->> bthread
                b/state
                (b/set-state bthread))))))

(deftest test-serde-on-nil
  (is (= nil
         (->> nil
              b/state
              (b/set-state nil)))))

(deftest test-bid-sequence
  (let [abc [{:name `request-a
              :request #{:a}}
             {:name `request-b
              :request #{:b}}
             {:name `request-c
              :request #{:c}}]
        bthread (b/bids abc)]
    (is (= (first abc)
           (b/notify! bthread {:type :test})))
    (is (= (second abc)
           (b/notify! bthread {:type :test})))
    (b/notify! bthread {:type :test})
    (is (nil? (b/notify! bthread {:type :test})))))

(deftest test-bids-with-function
  (testing "bids accepts a function that receives event and returns bid"
    (let [bid-fn (constantly {:request #{:test-event1}})
          fn-bthread (b/bids [bid-fn])
          literal-bthread (b/bids [{:request #{:test-event1}}])]
      (is (= {:request #{:test-event1}}
             (b/notify! fn-bthread nil))
          "Function bid initialization")
      (is (= {:request #{:test-event1}}
             (b/notify! literal-bthread nil))
          "Literal bid initialization")
      (is (nil? (b/notify! fn-bthread {:type :test-event})))
      (is (nil? (b/notify! literal-bthread {:type :test-event}))))))

(deftest test-bids-with-mixed-sequence
  (testing "bids accepts a mix of functions and literal bids"
    (let [fn-bthread (b/bids [(constantly {:request #{:event-a}})
                              {:request #{:event-b}}
                              (constantly {:request #{:event-c}})])
          literal-bthread (b/bids [{:request #{:event-a}}
                                   {:request #{:event-b}}
                                   {:request #{:event-c}}])]
      (doseq [[expected message]
              [[{:request #{:event-a}} "First bid (from function)"]
               [{:request #{:event-b}} "Second bid (literal)"]
               [{:request #{:event-c}} "Third bid (from function)"]]]
        (is (= expected (b/notify! fn-bthread nil)) message)
        (is (= expected (b/notify! literal-bthread nil)) message))
      (is (nil? (b/notify! fn-bthread nil)) "Function sequence exhausted")
      (is (nil? (b/notify! literal-bthread nil)) "Literal sequence exhausted"))))

(deftest test-bids-function-returning-nil
  (testing "function returning nil behaves like nil item in sequence"
    (let [fn-bthread (b/bids [(fn [_event] nil)])
          literal-bthread (b/bids [nil])]
      (is (= nil
             (b/notify! fn-bthread nil)
             (b/notify! literal-bthread nil))
          "Both should return nil when first item is nil/returns nil"))))

(deftest test-bids-function-receives-event
  (testing "function in bids receives the event argument"
    (let [received-events (atom [])
          fn-bthread (b/bids [(fn [event]
                                (swap! received-events conj event)
                                {:request #{:got-event}})])]
      (b/notify! fn-bthread nil) ;; initialization
      (is (= [nil] @received-events)
          "Function should have received the nil initialization event")

      ;; Reset and test with a real event
      (reset! received-events [])
      (let [fn-bthread2 (b/bids [(fn [event]
                                   (swap! received-events conj event)
                                   {:request #{:got-event}})])]
        (b/notify! fn-bthread2 {:type :my-event :data 123})
        (is (= [{:type :my-event :data 123}] @received-events)
            "Function should have received the actual event")))))

(comment
  (test-bids-with-function))

(deftest test-scenario-state-passing
  (let [scenario
        (b/scenario
         [{:wait-on #{:order/placed}}
          (fn [context]
            (let [event (get context :event)
                  state (get context :state)]
              {:bid {:request #{{:type :payment/requested
                                 :order-id (:order-id event)}}}
               :state (assoc state :order-id (:order-id event))}))
          (fn [context]
            (let [state (get context :state)]
              {:bid {:request #{{:type :workflow/completed
                                 :order-id (:order-id state)
                                 :status (:status state)}}}}))]
         {:initial-state {:status :new}})]
    (is (= {:wait-on #{:order/placed}}
           (b/notify! scenario nil)))
    (is (= {:request #{{:type :payment/requested :order-id 42}}}
           (b/notify! scenario {:type :order/placed :order-id 42})))
    (is (= {:request #{{:type :workflow/completed
                        :order-id 42
                        :status :new}}}
           (b/notify! scenario {:type :payment/completed})))
    (is (nil? (b/notify! scenario {:type :workflow/completed})))))

(deftest test-scenario-state-preservation-and-clearing
  (let [scenario
        (b/scenario
         [(fn [_]
            {:bid {:request #{:a}}
             :state {:value 1}})
          (fn [_]
            {:bid {:request #{:b}}})
          (fn [context]
            (let [state (get context :state)]
              {:bid {:request #{{:type :observed :state state}}}
               :state nil}))
          (fn [context]
            (let [state (get context :state)]
              {:bid {:request #{{:type :observed-cleared-state
                                 :state state}}}}))])]
    (is (= {:request #{:a}}
           (b/notify! scenario nil)))
    (is (= {:request #{:b}}
           (b/notify! scenario :a)))
    (is (= {:request #{{:type :observed :state {:value 1}}}}
           (b/notify! scenario :b))
        "An absent :state preserves the scenario state")
    (is (= {:request #{{:type :observed-cleared-state :state nil}}}
           (b/notify! scenario :observed))
        "A present nil :state clears the scenario state")))

(deftest test-scenario-next-step-current
  (let [scenario
        (b/scenario
         [(fn [context]
            (let [state (get context :state)
                  invocation (inc (or state 0))]
              (cond-> {:bid {:request #{{:type :tick
                                         :invocation invocation}}}
                       :state invocation}
                (< invocation 2) (assoc :next-step :current))))
          {:request #{:done}}])]
    (is (= {:request #{{:type :tick :invocation 1}}}
           (b/notify! scenario nil)))
    (is (= {:request #{{:type :tick :invocation 2}}}
           (b/notify! scenario {:type :tick})))
    (is (= {:request #{:done}}
           (b/notify! scenario {:type :tick})))))

(deftest test-scenario-next-step-first
  (let [scenario
        (b/scenario
         [{:request #{:start}}
          (fn [context]
            (let [state (get context :state)]
              {:bid {:request #{{:type :restart :state state}}}
               :state :retained
               :next-step :first}))]
         {:initial-state :initial})]
    (is (= {:request #{:start}}
           (b/notify! scenario nil)))
    (is (= {:request #{{:type :restart :state :initial}}}
           (b/notify! scenario :start)))
    (is (= {:request #{:start}}
           (b/notify! scenario :restart)))
    (is (= {:request #{{:type :restart :state :retained}}}
           (b/notify! scenario :start)))))

(deftest test-scenario-termination
  (testing "a literal nil bid terminates"
    (let [scenario (b/scenario [nil {:request #{:unreachable}}])]
      (is (nil? (b/notify! scenario nil)))))
  (testing "a function may return a terminating bid"
    (let [scenario (b/scenario [(fn [_]
                                  {:bid nil
                                   :state :finished})])]
      (is (nil? (b/notify! scenario nil))))))

(defn- scenario-error-event
  [result]
  (let [scenario (b/scenario [{:wait-on #{:go}}
                              (constantly result)])]
    (b/notify! scenario nil)
    (-> (b/notify! scenario :go) :request first)))

(deftest test-scenario-next-step-validation
  (doseq [invalid-result [{:bid {:request #{:a}} :next-step :elsewhere}
                          {:bid nil :next-step :current}
                          {:bid nil :next-step :first}]]
    (let [error-event (scenario-error-event invalid-result)]
      (is (= :pavlov/unhandled-step-fn-error (:type error-event)))
      (is (:invariant-violated error-event))
      (is (:terminal error-event)))))

(deftest test-repeat
  (let [bthread (b/repeat {:request #{:test}})
        _ (doseq [_ (range 3)]
            (b/notify! bthread {:type :test}))]
    (is (= {:request #{:test}}
           (b/notify! bthread {:type :test}))))

  (let [bthread (b/repeat 3 {:request #{:test}})
        _ (doseq [_ (range 3)]
            (b/notify! bthread {:type :test}))]
    (is (= nil (b/notify! bthread {:type :test})))))

(deftest test-fuse
  (let [bid-a {:request #{:test-a
                          :wait-on #{:trigger}}}
        bid-b {:request #{:test-b
                          :wait-on #{:trigger}}}
        bthread (b/round-robin
                 [bid-a
                  (b/bids [bid-b bid-b])])
        bid1 (b/notify! bthread :trigger)
        bid2 (b/notify! bthread :trigger)
        bid3 (b/notify! bthread :trigger)
        bid4 (b/notify! bthread :trigger)
        bid5 (b/notify! bthread :trigger)
        bid6 (b/notify! bthread :trigger)]
    (is (= bid-a bid1 bid3 bid5))
    (is (= bid-b bid2 bid4))
    (is (nil? bid6))))

(defn count-down-step-fn
  [prev-state _event]
  (if prev-state
    [(dec prev-state) {:wait-on #{:test}}]
    [3 {:wait-on #{:test}}]))

(deftest test-step-function
  (testing "Should retain state"
    (let [bthread (b/step count-down-step-fn)]
      (is (= {:wait-on #{:test}}
             (b/notify! bthread nil))
          "Should return the correct bid")
      (is (= 3 (b/state bthread))
          "Should initialize state correctly")
      (is (= {:wait-on #{:test}}
             (b/notify! bthread {:type :test}))
          "Should return the correct bid after initialization")
      (is (= 2 (b/state bthread))
          "Should decrement state")))
  (testing "should handle round trip serialization"
    (let [bthread (b/step count-down-step-fn)
          _ (b/notify! bthread nil)
          _ (b/notify! bthread {:type :test})
          ser (b/state bthread)
          de (b/set-state bthread ser)]
      (is (= 2 ser de))))
  (testing "should work with anonymous functions"
    (let [bthread (b/step #(apply count-down-step-fn %&))]
      (is (= {:wait-on #{:test}}
             (b/notify! bthread nil))
          "Should return the correct bid")
      (is (= 3 (b/state bthread))
          "Should initialize state correctly")
      (is (= {:wait-on #{:test}}
             (b/notify! bthread {:type :test}))
          "Should return the correct bid after initialization")
      (is (= 2 (b/state bthread))
          "Should decrement state"))))

(deftest test-step-function-error
  (let [throw-instantly
        (b/step (fn [state event]
                  (throw (ex-info "boom" {:state state
                                          :event event}))))
        bid1 (b/notify! throw-instantly nil)
        bid2 (b/notify! throw-instantly (-> bid1
                                            (get :request)
                                            first))]
    (is (nil? bid2)))
  (let [throw-after-init
        (b/step (fn [state event]
                  (if event
                    (throw (ex-info "boom" {:state state
                                            :event event}))
                    {:request #{{:type :init-done}}})))
        bid1 (b/notify! throw-after-init nil)
        bid2 (b/notify! throw-after-init (-> bid1
                                             (get :request)
                                             first))
        bid3 (b/notify! throw-after-init (-> bid2
                                             (get :request)
                                             first))]
    (is (nil? bid3))))

(deftest test-step-function-error-output
  (testing "When a bthread step function throws an error
    Should emit a terminal event with an error
    And that event should be terminal"
    (let [divide-by-0-step-fn (fn [& _] (/ 1 0))

          event {:type :some-event}

          bid (b/notify! (b/step divide-by-0-step-fn)
                         event)

          requests (get bid :request)
          error-event (first requests)]
      (is (= 1 (count requests)))
      (is (get error-event :terminal))
      (is (get error-event :error)))))

(deftest test-on
  (let [!events (atom [])
        bthread
        (b/on :test-event
              (fn [event]
                (swap! !events conj event)
                {:request #{:test-event-received}}))
        init-bid (b/notify! bthread nil) ;; initialize
        bid (b/notify! bthread {:type :test-event})
        ;; because :test-event-received was requested, the
        ;; bthread will be notified. However, `f` should not
        ;; be invoked - unless you want an endless loop
        _ (b/notify! bthread {:type :test-event-received})]

    (is (= {:wait-on #{:test-event}} init-bid))
    (is (= [{:type :test-event}] @!events))

    (is (= {:wait-on #{:test-event}
            :request #{:test-event-received}
            :block #{}}
           bid))))

(deftest test-on-with-bthread-creation
  (let [!created (atom nil)
        bthread (b/on :a (fn [_]
                           (let [created-bthread (b/bids [{:request #{:c}}])]
                             (reset! !created created-bthread)
                             {:bthreads {:created created-bthread}})))
        _ (b/notify! bthread nil)
        bid-b (b/notify! bthread {:type :a})]
    (is (identical? @!created
                    (get-in bid-b [:bthreads :created]))
        "Should return bthreads")))

(deftest test-on-any
  (let [!events (atom [])
        bthread
        (b/on-any #{:a :b}
                  (fn [event]
                    (swap! !events conj event)
                    {:request #{:c}}))
        init-bid (b/notify! bthread nil) ;; initialize
        bid-a (b/notify! bthread {:type :a})
        _ (b/notify! bthread {:type :c})
        bid-c (b/notify! bthread {:type :b})]

    (is (= {:wait-on #{:a :b}} init-bid))
    (is (= [{:type :a} {:type :b}] @!events))

    (is (= {:wait-on #{:a :b}
            :request #{:c}
            :block #{}}
           bid-a))
    (is (= {:wait-on #{:a :b}
            :request #{:c}
            :block #{}}
           bid-c))))

(deftest test-on-any-with-bthread-creation
  (let [!created (atom nil)
        bthread (b/on-any #{:a}
                          (fn [_]
                            (let [created-bthread (b/bids [{:request #{:c}}])]
                              (reset! !created created-bthread)
                              {:bthreads {:created created-bthread}})))
        _ (b/notify! bthread nil)
        bid-b (b/notify! bthread {:type :a})]
    (is (identical? @!created
                    (get-in bid-b [:bthreads :created]))
        "Should return bthreads")))

(deftest test-after-all
  (let [event-set #{:a :b :c}

        bthread (b/after-all event-set identity)

        _initialize (b/notify! bthread nil)

        results (mapv #(b/notify! bthread {:type %}) event-set)
        last-bid (b/notify! bthread {:type :d})]
    (is (= (conj (vec (repeat (dec (count event-set))
                              {:wait-on event-set}))
                 (mapv (fn [event-type] {:type event-type}) event-set))
           results))
    (is (nil? last-bid))))

(deftest test-request-each
  (testing "requests the remaining events until each has been selected, then emits a final bid"
    (let [bthread (b/request-each #{:a :b :c}
                                  (fn [selected-events]
                                    {:request #{{:type :done
                                                 :selected-events selected-events}}}))]
      (is (= {:request #{:a :b :c}
              :wait-on #{:a :b :c}}
             (b/notify! bthread nil)))
      (is (= {:request #{:b :c}
              :wait-on #{:b :c}}
             (b/notify! bthread :a)))
      (is (= {:request #{:b}
              :wait-on #{:b}}
             (b/notify! bthread :c)))
      (is (= {:request #{{:type :done
                          :selected-events [:a :c :b]}}}
             (b/notify! bthread :b)))
      (is (nil? (b/notify! bthread {:type :done})))))

  (testing "the final bid function is optional"
    (let [bthread (b/request-each #{:a :b})]
      (is (= {:request #{:a :b}
              :wait-on #{:a :b}}
             (b/notify! bthread nil)))
      (is (= {:request #{:b}
              :wait-on #{:b}}
             (b/notify! bthread :a)))
      (is (nil? (b/notify! bthread :b))))))

#?(:squint
   ;; The b/thread macro is deliberately deferred from the initial Squint port.
   nil

   :default
   (deftest simple-thread-test
     (let [bthread
           (b/thread [prev-state _event]
             :pavlov/init
             [prev-state {:wait-on #{:event-a}}]

             :event-a
             [prev-state {:request #{{:type :event-b}}}])
           bid1 (b/notify! bthread nil)
           bid2 (b/notify! bthread {:type :event-a})]
       (is (= {:wait-on #{:event-a}} bid1))
       (is (= {:request #{{:type :event-b}}} bid2)))))

(deftest repeatable-bids-test
  (let [bthread (b/bids [{:request #{:a}}
                         (fn [_event]
                           {:request #{:b}})
                         {:request #{:c}}]
                        {:repeat true})
        r1 (b/notify! bthread nil)
        r2 (b/notify! bthread :a)
        r3 (b/notify! bthread :b)
        r4 (b/notify! bthread :c)
        r5 (b/notify! bthread :a)
        r6 (b/notify! bthread :b)
        r7 (b/notify! bthread :c)]
    (is (= {:request #{:a}} r1))
    (is (= {:request #{:b}} r2))
    (is (= {:request #{:c}} r3))
    (is (= {:request #{:a}} r4))
    (is (= {:request #{:b}} r5))
    (is (= {:request #{:c}} r6))
    (is (= {:request #{:a}} r7))))

#?(:squint nil
   :default
   (deftest thread-dispatches-through-the-event-protocol
     (doseq [event [:go {:type :go}
                    (reify event-proto/Event
                      (type [_] :go)
                      (terminal? [_] false))]]
       (let [bt (b/thread [s e] :pavlov/init [0 {:wait-on #{:go}}]
                  :go [(inc s) {:request #{:done}}])]
         (b/notify! bt nil)
         (is (= {:request #{:done}} (b/notify! bt event)))
         (is (= 1 (b/state bt)))))))

#?(:clj
   (deftest superseded-constructors-are-deprecated
     (doseq [constructor [#'b/on #'b/on-any #'b/round-robin]]
       (is (true? (:deprecated (meta constructor)))))))

(deftest deprecated-reactors-preserve-hot
  (doseq [make-thread [#(b/on :a %) #(b/on-any #{:a :b} %)]
          hot [true false nil]]
    (let [thread (make-thread (constantly {:hot hot :request #{:done}
                                           :wait-on #{:extra} :block #{:blocked}
                                           :priority 5
                                           :bthreads {:child {:request #{:child}}}}))]
      (b/notify! thread nil)
      (let [bid (b/notify! thread :a)]
        (is (= hot (:hot bid)))
        (is (= 5 (:priority bid)))
        (is (= #{:done} (:request bid)))
        (is (contains? (:wait-on bid) :a))
        (is (contains? (:wait-on bid) :extra))
        (is (= #{:blocked} (:block bid)))
        (is (= {:child {:request #{:child}}} (:bthreads bid)))))
    (let [nil-thread (make-thread (constantly nil))
          init-bid (b/notify! nil-thread nil)]
      (is (= init-bid (b/notify! nil-thread :a))))))

(deftest round-robin-restores-children
  (doseq [advance-before-save [0 1 2 3]]
    (let [children [(b/bids [{:request #{:a}} {:request #{:c}}])
                    (b/bids [{:request #{:b}} {:request #{:d}}])]
          thread (b/round-robin children)
          advance #(vector (b/notify! thread :tick) (b/state thread))]
      (dotimes [_ advance-before-save] (advance))
      (let [saved (b/state thread)
            child-states (mapv b/state children)
            expected (mapv (fn [_] (advance)) (range 6))]
        (is (= saved (b/set-state thread saved)))
        (is (= child-states (mapv b/state children))
            "Restoration immediately rewinds every child")
        (is (= expected (mapv (fn [_] (advance)) (range 6)))
            "Replay preserves bids, child snapshots, and termination")))))

(deftest until-shuts-down-bthread
  (testing "with keyword killing event"
    (let [bthread (b/scenario [{:request #{:a}}
                               (fn [_]
                                 {:bid {:request #{{:type :b}}}})
                               {:request #{:c}}
                               {:request #{:d}}]
                              {:until #{:x}})
          bid1 (b/notify! bthread nil)
          bid2 (b/notify! bthread :a)
          bid3 (b/notify! bthread :b)
          bid4 (b/notify! bthread :x)]
      (is (:request bid1))
      (is (= #{:x} (:wait-on bid1)))
      (is (:request bid2))
      (is (= #{:x} (:wait-on bid2)))
      (is (:request bid3))
      (is (= #{:x} (:wait-on bid3)))
      (is (nil? bid4))))

  (testing "with map killing event"
    (let [bthread (b/scenario [{:request #{:a}}
                               (fn [_]
                                 {:bid {:request #{{:type :b}}}})
                               {:request #{:c}}
                               {:request #{:d}}]
                              {:until #{:x}})
          bid1 (b/notify! bthread nil)
          bid2 (b/notify! bthread :a)
          bid3 (b/notify! bthread :b)
          bid4 (b/notify! bthread {:type :x})]
      (is (:request bid1))
      (is (= #{:x} (:wait-on bid1)))
      (is (:request bid2))
      (is (= #{:x} (:wait-on bid2)))
      (is (:request bid3))
      (is (= #{:x} (:wait-on bid3)))
      (is (nil? bid4)))))
