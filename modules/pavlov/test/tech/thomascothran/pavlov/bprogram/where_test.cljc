(ns tech.thomascothran.pavlov.bprogram.where-test
  (:require #?(:clj [clojure.test :refer [deftest is testing]]
               :cljs [cljs.test :refer [deftest is testing async]])
            [tech.thomascothran.pavlov.bprogram :as bp]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bprogram.priority :as priority]
            [tech.thomascothran.pavlov.bprogram.state :as state]
            [tech.thomascothran.pavlov.bprogram.notification :as notification]
            [tech.thomascothran.pavlov.bprogram.where-index :as where-index]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.event.match :as match]
            [tech.thomascothran.pavlov.event.match.proto :as match-proto]
            [tech.thomascothran.pavlov.event.selection :as selection]))

(defn- await-check
  [p check]
  #?(:clj (check (deref p 2000 ::timeout))
     :cljs (async done
             (.then p
                    (fn [result]
                      (check result)
                      (done))))))

(defmethod match/matches? ::boom-matcher
  [[_ tag] _event]
  (throw (ex-info (str "boom:" tag) {:tag tag})))

(defn- run-all-events
  [bthreads]
  (loop [st (state/init bthreads)
         events []]
    (if-some [e (:next-event st)]
      (recur (state/step st e) (conj events e))
      {:events events :state st})))

(deftest per-entity-block-where-and-wait-where
  (testing "fraud hold blocks only matching account and clears on matching wait-where"
    (let [fraud-hold (b/scenario
                      [{:wait-where {:fraud/hold-placed {:account-id "acct-42"}}}
                       {:block-where {:account/withdraw {:account-id "acct-42"}}
                        :wait-where {:fraud/hold-cleared {:account-id "acct-42"}}}
                       {:request #{{:type :fraud/hold-lifted :account-id "acct-42"}}
                        :priority 5}])
          script (b/bids [{:request #{{:type :fraud/hold-placed :account-id "acct-99"}}}
                          {:request #{{:type :fraud/hold-placed :account-id "acct-42"}}}
                          {:request #{{:type :account/withdraw :account-id "acct-99" :amount 200}}}
                          {:request #{{:type :fraud/hold-cleared :account-id "acct-99"}}}
                          {:request #{{:type :fraud/hold-cleared :account-id "acct-42"}}}])
          acct-42-withdraw (b/bids [{:wait-where {:fraud/hold-placed {:account-id "acct-42"}}}
                                    {:request #{{:type :account/withdraw
                                                 :account-id "acct-42"
                                                 :amount 500}}}])
          {:keys [events state]} (run-all-events {:fraud fraud-hold
                                                  :script script
                                                  :acct-42 acct-42-withdraw})]
      (is (= [{:type :fraud/hold-placed :account-id "acct-99"}
              {:type :fraud/hold-placed :account-id "acct-42"}
              {:type :account/withdraw :account-id "acct-99" :amount 200}
              {:type :fraud/hold-cleared :account-id "acct-99"}
              {:type :fraud/hold-cleared :account-id "acct-42"}
              {:type :fraud/hold-lifted :account-id "acct-42"}
              {:type :account/withdraw :account-id "acct-42" :amount 500}]
             events))
      (is (not (contains? state :wait-where)))
      (is (not (contains? state :block-where)))
      (is (= (where-index/empty-index) (:wait-where-index state)))
      (is (= (where-index/empty-index) (:block-where-index state))))))

(deftest additive-compliance-block-where
  (testing "wire compliance blocks only unapproved transfers over 10,000"
    (let [compliance {:block-where
                      {:wire/send [:and
                                   [:> :amount 10000]
                                   [:not {:dual-approved? true}]]}}
          sender (b/bids [{:request [{:type :wire/send :id 1 :amount 25000 :dual-approved? false}
                                     {:type :wire/send :id 2 :amount 500 :dual-approved? false}]}
                          {:request #{{:type :wire/send :id 3 :amount 25000 :dual-approved? true}}}])
          {:keys [events]} (run-all-events {:compliance compliance
                                            :sender sender})]
      (is (= [{:type :wire/send :id 2 :amount 500 :dual-approved? false}
              {:type :wire/send :id 3 :amount 25000 :dual-approved? true}]
             events)))))

(deftest wait-where-avoids-spurious-wakeups
  (testing "only the worker whose :wait-where matches is notified"
    (let [w1-calls (atom 0)
          w2-calls (atom 0)
          make-worker (fn [req-id calls-atom]
                        (b/step
                         (fn [st event]
                           (swap! calls-atom inc)
                           (cond
                             (nil? st)
                             [:waiting {:wait-where {:http/response {:request-id req-id}}}]
                             (= :waiting st)
                             [:done {:request #{{:type :worker/done
                                                 :request-id req-id
                                                 :body (:body event)}}}]
                             :else [:done nil]))))
          driver (b/bids [{:request #{{:type :http/response :request-id "req-1" :body :ok}}}
                          {:wait-on #{:worker/done}}])
          {:keys [events state]}
          (run-all-events {:w1 (make-worker "req-1" w1-calls)
                           :w2 (make-worker "req-2" w2-calls)
                           :driver driver})]
      (is (= [{:type :http/response :request-id "req-1" :body :ok}
              {:type :worker/done :request-id "req-1" :body :ok}]
             events))
      ;; w1: init (1) + matching http/response (2) + worker/done (3)
      (is (= 3 @w1-calls))
      ;; w2: init (1) ONLY — never woken for req-1!
      (is (= 1 @w2-calls))
      ;; w2 remains parked in :wait-where-index after w1 retired
      (is (= #{:w2}
             (notification/bthreads-to-notify
              state
              {:type :http/response :request-id "req-2"})))
      (is (= #{}
             (notification/bthreads-to-notify
              state
              {:type :http/response :request-id "req-1"}))))))

(deftest spawn-only-bid-respects-where-clauses
  (testing "a bid with :bthreads and :wait-where or :block-where stays alive"
    (let [parent (b/bids [{:wait-where {:child/done {:id 1}}
                           :bthreads {:child (b/bids [{:request #{{:type :child/done :id 1}}}])}}
                          {:request #{:parent/after-child}}])
          {:keys [events]} (run-all-events {:parent parent})]
      (is (= [{:type :child/done :id 1}
              :parent/after-child]
             events)))))

(deftest dynamic-spawn-replacement-cleans-where-indexes
  (testing "replacing an active bthread by name purges its old :wait-where and :block-where"
    (let [s0 (state/init
              {:guard (b/repeat {:block-where {:a {:x 1}}
                                 :wait-where {:b {:y 1}}})
               :spawner (b/bids [{:request #{:trigger}}
                                 {:bthreads {:guard (b/repeat {:block-where {:a {:x 2}}})}}])
               :requester (b/bids [{:wait-on #{:trigger}}
                                   {:request #{{:type :a :x 1}}}])})
          s1 (state/step s0 :trigger)
          s2 (state/step s1 {:type :a :x 1})]
      (is (true? (where-index/any-match? (:block-where-index s1) :a {:type :a :x 2} nil)))
      (is (false? (where-index/any-match? (:block-where-index s1) :a {:type :a :x 1} nil)))
      (is (= (where-index/empty-index) (:wait-where-index s1)))
      (is (= {:type :a :x 1} (:next-event s1)))
      (is (= {:type :a :x 1} (:last-event s2))))))

(deftest selection-fallthrough-and-unconditional-short-circuit
  (testing "higher-tier :block-where falls through to lower priority tier"
    (let [bthread->bid {:high {:request #{{:type :a :x 1}} :priority 10}
                        :low {:request #{{:type :a :x 2}} :priority 0}
                        :blocker {:block-where {:a {:x 1}}}}
          tiers (priority/tiers 10 #{:high} 0 #{:low :blocker})]
      (is (= {:type :a :x 2}
             (selection/prioritized-event tiers bthread->bid)))
      (is (= [{:type :a :x 2}]
             (selection/prioritized-events tiers bthread->bid)))
      (is (= [{:request #{{:type :a :x 2}} :priority 0}]
             (selection/prioritized-bids tiers bthread->bid)))))

  (testing "unconditional :block short-circuits before evaluating :block-where"
    (let [bthread->bid {:req {:request #{{:type :a :x 1}}}
                        :uncond {:block #{:a}}
                        :where-boom {:block-where {:a [::boom-matcher :never-called]}}}
          tiers (priority/tiers 0 #{:req :uncond :where-boom})]
      ;; If :block did not short-circuit, ::boom-matcher would throw.
      (is (nil? (selection/prioritized-event tiers bthread->bid)))
      (is (= [] (selection/prioritized-events tiers bthread->bid))))))

(deftest invalid-bid-matcher-emits-non-terminal-error-event
  (testing "invalid :wait-where on init discards bid and emits :pavlov/invalid-bid-matcher at ##Inf"
    (let [s0 (state/init
              {:bad (b/bids [{:request #{:should-not-happen}
                              :wait-where {:a (fn [_] true)}
                              :bthreads {:never-spawned {:request #{:ghost}}}}])
               :peer (b/bids [{:request #{:peer-ev} :priority 1000}])})
          err (:next-event s0)]
      (is (= :pavlov/invalid-bid-matcher (event/type err)))
      (is (= :bad (:bthread err)))
      (is (true? (:invariant-violated err)))
      (is (not (event/terminal? err)))
      (is (= :wait-where (get-in err [:problem :where-key])))
      (is (= :invalid-matcher-type (get-in err [:problem :reason])))
      (is (not (contains? (:name->bthread s0) :never-spawned)))
      (let [s1 (state/step s0 err)]
        (is (not (contains? (:name->bthread s1) :bad)))
        (is (= :peer-ev (:next-event s1))))))

  (testing "invalid :block-where on step discards bid and retires bthread"
    (let [bad-on-step (b/bids [{:request #{:go}}
                               {:block-where {:a [:unknown/op 1]}}])
          s0 (state/init {:bad bad-on-step})
          s1 (state/step s0 :go)
          err (:next-event s1)]
      (is (= :pavlov/invalid-bid-matcher (event/type err)))
      (is (= :bad (:bthread err)))
      (is (= :block-where (get-in err [:problem :where-key])))
      (is (= :unknown-matcher-op (get-in err [:problem :reason])))
      (let [s2 (state/step s1 err)]
        (is (not (contains? (:name->bthread s2) :bad)))
        (is (nil? (:next-event s2))))))

  (testing "consumer bthread observing :pavlov/invalid-bid-matcher can continue or choose to terminate"
    (let [s0 (state/init
              {:bad {:wait-where {:a [:unknown/op 1]}}
               :observer (b/bids [{:wait-on #{:pavlov/invalid-bid-matcher}}
                                  {:request #{:handled-invalid-matcher}}])
               :peer (b/bids [{:request #{:peer-work}}])})
          err (:next-event s0)
          s1 (state/step s0 err)]
      (is (= :pavlov/invalid-bid-matcher (event/type err)))
      (is (not (event/terminal? err)))
      (is (not (contains? (:name->bthread s1) :bad)))
      (is (= #{:handled-invalid-matcher :peer-work}
             (set (keys (:requests s1))))))))

(deftest throwing-custom-defmethod-propagates-wrapped-ex-info
  (testing "exception in :block-where wraps diagnostic context"
    (let [ex (try
               (state/init {:req {:request #{{:type :a :x 1}}}
                            :boom {:block-where {:a [::boom-matcher :block]}}})
               nil
               (catch #?(:clj Throwable :cljs :default) e e))]
      (is (some? ex))
      (is (= :boom (:bthread (ex-data ex))))
      (is (= :a (:event-type (ex-data ex))))
      (is (= [::boom-matcher :block] (:matcher (ex-data ex))))))

  (testing "exception in :wait-where wraps diagnostic context"
    (let [s0 (state/init {:req (b/bids [{:request #{{:type :a :x 1}}}])
                          :boom {:wait-where {:a [::boom-matcher :wait]}}})
          ex (try
               (notification/bthreads-to-notify s0 {:type :a :x 1})
               nil
               (catch #?(:clj Throwable :cljs :default) e e))]
      (is (some? ex))
      (is (= :boom (:bthread (ex-data ex))))
      (is (= :a (:event-type (ex-data ex))))
      (is (= [::boom-matcher :wait] (:matcher (ex-data ex)))))))

(deftest three-arity-selection-enforces-block-where
  (testing "3-arity prioritized-event, prioritized-events, and prioritized-bids enforce :block-where"
    (let [bthread->bid {:high {:request #{{:type :a :x 1}} :priority 10}
                        :low {:request #{{:type :a :x 2}} :priority 0}
                        :blocker {:block-where {:a {:x 1}}}}
          tiers (priority/tiers 10 #{:high} 0 #{:low :blocker})]
      (is (= {:type :a :x 2}
             (selection/prioritized-event tiers bthread->bid #{})))
      (is (= [{:type :a :x 2}]
             (selection/prioritized-events tiers bthread->bid #{})))
      (is (= [{:request #{{:type :a :x 2}} :priority 0}]
             (selection/prioritized-bids tiers bthread->bid #{}))))))

(deftest identical-unchanged-bid-skips-revalidation
  (testing "bthread returning identical? bid skips matcher-problem re-validation on step"
    (let [problem-calls (atom 0)
          counting-matcher
          (reify match-proto/EventMatcher
            (matches? [_ matcher event]
              (match-proto/matches? match/default-matcher matcher event))
            (matcher-problem [_ matcher]
              (swap! problem-calls inc)
              (match-proto/matcher-problem match/default-matcher matcher)))
          steady-bid {:wait-on #{:tick}
                      :block-where {:a {:x 1}}}
          steady (b/step (fn [_ _] [:steady steady-bid]))
          driver (b/bids [{:request #{:tick}}
                          {:request #{:tick}}
                          {:request #{:tick}}])
          s0 (state/init {:steady steady :driver driver}
                         {:event-matcher counting-matcher})]
      (is (= 1 @problem-calls) "validated once at init")
      (let [s1 (state/step s0 :tick)
            s2 (state/step s1 :tick)
            _s3 (state/step s2 :tick)]
        (is (= 1 @problem-calls) "identical? unchanged bid is never re-validated across steps")))))

(deftest custom-event-matcher-works-in-state-init-and-bprogram
  (let [custom-matcher
        (reify match-proto/EventMatcher
          (matches? [_ matcher event]
            (if (and (vector? matcher) (= :custom/divisible-by (first matcher)))
              (let [k (second matcher)
                    d (nth matcher 2)
                    v (get event k)]
                (and (number? v) (zero? (mod v d))))
              (match-proto/matches? match/default-matcher matcher event)))
          (matcher-problem [_ matcher]
            (if (and (vector? matcher) (= :custom/divisible-by (first matcher)))
              (when-not (and (= 3 (count matcher))
                             (keyword? (second matcher))
                             (pos? (nth matcher 2)))
                {:reason :invalid-custom-op :matcher matcher})
              (match-proto/matcher-problem match/default-matcher matcher))))]
    (testing "state/init and state/step validate and evaluate custom :event-matcher without defmethod"
      (let [s0 (state/init
                {:guard {:block-where {:num [:custom/divisible-by :n 2]}}
                 :watcher (b/bids [{:wait-where {:num [:custom/divisible-by :n 3]}}
                                   {:request #{:matched-three}}])
                 :driver (b/bids [{:request [{:type :num :n 2}
                                             {:type :num :n 3}]}])}
                {:event-matcher custom-matcher})
            events (loop [st s0
                          evs []]
                     (if-some [e (:next-event st)]
                       (recur (state/step st e) (conj evs e))
                       evs))]
        (is (= [{:type :num :n 3} :matched-three] events))))

    (testing "invalid custom op in spawned bthread is caught by configured :event-matcher"
      (let [s0 (state/init
                {:spawner (b/bids [{:request #{:go}}
                                   {:bthreads {:bad-child (b/bids [{:wait-where {:num [:custom/divisible-by :n 0]}}])}}])}
                {:event-matcher custom-matcher})
            s1 (state/step s0 :go)
            err (:next-event s1)]
        (is (= :pavlov/invalid-bid-matcher (event/type err)))
        (is (= :bad-child (:bthread err)))
        (is (= :invalid-custom-op (get-in err [:problem :reason])))))

    (testing "bp/execute! threads :event-matcher end-to-end"
      (let [done-event {:type :done :terminal true}
            !seen (atom [])]
        (await-check
         (bp/execute!
          {:guard {:block-where {:num [:custom/divisible-by :n 2]}}
           :watcher (b/bids [{:wait-where {:num [:custom/divisible-by :n 3]}}
                             {:request #{done-event}}])
           :driver (b/bids [{:request [{:type :num :n 2}
                                       {:type :num :n 3}]}])}
          {:event-matcher custom-matcher
           :subscribers {:log (fn [e _] (swap! !seen conj e))}})
         (fn [result]
           (is (= done-event result))
           (is (= [{:type :num :n 3} done-event] @!seen))))))))

(deftest custom-event-matcher-works-in-make-program
  (let [custom-matcher
        (reify match-proto/EventMatcher
          (matches? [_ matcher event]
            (if (and (vector? matcher) (= :custom/even? (first matcher)))
              (let [v (get event (second matcher))]
                (and (number? v) (even? v)))
              (match-proto/matches? match/default-matcher matcher event)))
          (matcher-problem [_ matcher]
            (if (and (vector? matcher) (= :custom/even? (first matcher)))
              nil
              (match-proto/matcher-problem match/default-matcher matcher))))
        done-event {:type :done :terminal true}
        prog (bp/make-program!
              {:guard {:block-where {:num [:custom/even? :n]}}
               :watcher (b/bids [{:wait-on #{:num}}
                                 {:request #{done-event}}])}
              {:event-matcher custom-matcher})]
    (bp/submit-event! prog {:type :num :n 2})
    (bp/submit-event! prog {:type :num :n 3})
    (await-check
     (bp/stopped prog)
     (fn [result]
       (is (= done-event result))))))

(deftest duplicate-blocked-requests-evaluate-block-where-once
  (testing "5 bthreads requesting the same blocked event evaluate :block-where only once"
    (let [eval-calls (atom 0)
          counting-matcher
          (reify match-proto/EventMatcher
            (matches? [_ matcher event]
              (swap! eval-calls inc)
              (match-proto/matches? match/default-matcher matcher event))
            (matcher-problem [_ matcher]
              (match-proto/matcher-problem match/default-matcher matcher)))
          blocked-ev {:type :wire/send :amount 25000}
          allowed-ev {:type :wire/send :amount 100}
          set-state (state/init
                     {:r1 {:request #{blocked-ev}}
                      :r2 {:request #{blocked-ev}}
                      :r3 {:request #{blocked-ev}}
                      :r4 {:request #{blocked-ev}}
                      :r5 {:request #{blocked-ev}}
                      :blocker {:block-where {:wire/send [:> :amount 10000]}}}
                     {:event-matcher counting-matcher})]
      (reset! eval-calls 0)
      (is (= [] (selection/selectable-events set-state)))
      (is (= 1 @eval-calls) "selectable-events caches blocked set request in seen")
      (reset! eval-calls 0)
      (is (nil? (selection/select-event set-state)))
      (is (= 1 @eval-calls) "select-event caches blocked request across bthreads")

      (let [ordered-state (state/init
                           {:r1 {:request [blocked-ev allowed-ev]}
                            :r2 {:request [blocked-ev allowed-ev]}
                            :r3 {:request [blocked-ev allowed-ev]}
                            :r4 {:request [blocked-ev]}
                            :r5 {:request [blocked-ev]}
                            :blocker {:block-where {:wire/send [:> :amount 10000]}}}
                           {:event-matcher counting-matcher})]
        (reset! eval-calls 0)
        (is (= [allowed-ev] (selection/selectable-events ordered-state)))
        ;; 1 call for blocked-ev (cached across r1..r5) + 1 call for allowed-ev (cached in accepted)
        (is (= 2 @eval-calls) "ordered requests also reuse rejected and accepted caches")))))

#?(:squint nil
   :default
   (deftest vector-event-types-work-in-wait-where-and-block-where
     (testing "vector event types such as [:x :wins] work end-to-end"
       (let [ev-blocked {:type [:move :x] :cell [0 0] :valid? false}
             ev-allowed {:type [:move :x] :cell [1 1] :valid? true}
             {:keys [events state]}
             (run-all-events
              {:guard {:block-where {[:move :x] {:valid? false}}}
               :watcher (b/bids [{:wait-where {[:move :x] {:valid? true}}}
                                 {:request #{{:type [:x :wins] :cell [1 1]}}}])
               :player (b/bids [{:request #{ev-blocked ev-allowed}}])})]
         (is (= [ev-allowed {:type [:x :wins] :cell [1 1]}] events))
         (is (= (where-index/empty-index) (:wait-where-index state)))
         (is (= (where-index/index-from-bids
                 {:guard {:block-where {[:move :x] {:valid? false}}}}
                 :block-where)
                (:block-where-index state)))))))

(deftest scenario-and-after-all-where-runtime-validation-and-custom-matcher
  (testing "invalid :until-where in b/scenario emits :pavlov/invalid-bid-matcher at ##Inf on init"
    (doseq [[label until-where expected-reason]
            [[:unregistered-op {:cancel [:unregistered/op 1]} :unknown-matcher-op]
             [:fn-matcher {:cancel (fn [_] true)} :invalid-matcher-type]
             [:bad-bound {:cancel [:> :amount "not-a-number"]} :invalid-numeric-bound]
             [:non-map #{:cancel} :where-must-be-map]]]
      (let [s0 (state/init
                {:scen (b/scenario [{:request #{:a}}]
                                   {:until-where until-where})
                 :other {:request #{:normal}}})
            err (:next-event s0)]
        (is (= :pavlov/invalid-bid-matcher (event/type err)) (str label))
        (is (= :scen (:bthread err)) (str label))
        (is (= expected-reason (get-in err [:problem :reason])) (str label))
        (is (true? (:invariant-violated err)) (str label))
        (is (not (event/terminal? err)) (str label)))))

  (testing "invalid matchers or event types in b/after-all-where emit :pavlov/invalid-bid-matcher on init"
    (doseq [[label clauses expected-reason]
            [[:unregistered-op [[:ev [:unregistered/op 1]]] :unknown-matcher-op]
             [:fn-matcher [[:ev (fn [_] true)]] :invalid-matcher-type]
             [:malformed-merged [[:ev {:a 1}] [:ev [:not]]] :invalid-sub-matcher]
             [:nil-event-type [[nil {:a 1}]] :invalid-event-type-key]
             [:map-event-type [[{:type :ev} {:a 1}]] :invalid-event-type-key]]]
      (let [s0 (state/init
                {:join (b/after-all-where clauses identity)
                 :other {:request #{:normal}}})
            err (:next-event s0)]
        (is (= :pavlov/invalid-bid-matcher (event/type err)) (str label))
        (is (= :join (:bthread err)) (str label))
        (is (= expected-reason (get-in err [:problem :reason])) (str label)))))

  (testing "isolated :event-matcher works end-to-end with b/after-all-where and b/scenario :until-where"
    (let [status-matcher
          (reify match-proto/EventMatcher
            (matches? [_ m event]
              (if (string? m)
                (= m (:status event))
                (match-proto/matches? match/default-matcher m event)))
            (matcher-problem [_ m]
              (when-not (string? m)
                (match-proto/matcher-problem match/default-matcher m))))
          s0 (state/init
              {:join (b/after-all-where
                      [[:loan/reviewed "approved"]]
                      (fn [_] {:request #{:loan/fund}})
                      {:event-matcher status-matcher})
               :scen (b/scenario
                      [{:wait-on #{:loan/reviewed}}
                       {:wait-on #{:loan/reviewed}}
                       {:request #{:should-be-cancelled}}]
                      {:until-where {:loan/reviewed "approved"}
                       :event-matcher status-matcher})
               :driver (b/bids [{:request #{{:type :loan/reviewed :status "pending"}}}
                                {:request #{{:type :loan/reviewed :status "approved"}}}])}
              {:event-matcher status-matcher})
          events (loop [st s0
                        evs []]
                   (if-some [e (:next-event st)]
                     (recur (state/step st e) (conj evs e))
                     evs))]
      (is (= [{:type :loan/reviewed :status "pending"}
              {:type :loan/reviewed :status "approved"}
              :loan/fund]
             events)))))
