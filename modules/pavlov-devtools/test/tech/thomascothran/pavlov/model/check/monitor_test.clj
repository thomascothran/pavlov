(ns tech.thomascothran.pavlov.model.check.monitor-test
  "`:safety-mode :monitored` against `:composed`."
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as e]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.model.check :as check]
            [tech.thomascothran.pavlov.model.check.instance-key :refer [instance-key]])
  (:import [java.util Random]))

(defn- violation-types
  [result]
  (set (map (comp e/type :event) (:safety-violations result))))

(defn- check-both
  "Results of both modes. `make-config` must build new bthreads each time."
  [make-config]
  {:composed (check/check (assoc (make-config) :safety-mode :composed))
   :monitored (check/check (assoc (make-config) :safety-mode :monitored))})

;; ---------------------------------------------------------------------------
;; Random programs

(def ^:private event-types [:a :b :c :d])

(defn- pick-events
  [^Random r]
  (set (repeatedly (inc (.nextInt r 2))
                   #(nth event-types (.nextInt r (count event-types))))))

(defn- random-program-bthread
  [^Random r]
  (let [steps (vec (repeatedly (inc (.nextInt r 4))
                               #(case (.nextInt r 5)
                                  (0 1 2) {:request (pick-events r)}
                                  3 {:wait-on (pick-events r)}
                                  4 {:wait-on (pick-events r)
                                     :block (pick-events r)})))
        repeat? (zero? (.nextInt r 4))]
    #(b/bids steps {:repeat repeat?})))

(defn- random-monitor
  "A monitor with three states, one of which may be a violation and one hot."
  [^Random r violation]
  (let [transitions (into {}
                          (for [s (range 3) event-type event-types]
                            [[s event-type] (.nextInt r 3)]))
        hot-state (.nextInt r 6)
        bad-state (inc (.nextInt r 4))]
    #(b/step
      (fn [s event]
        (let [s (get transitions [s (some-> event e/type)] 0)]
          [s (cond
               (= s bad-state)
               {:request #{{:type violation :invariant-violated true}}}
               (= s hot-state) {:wait-on (set event-types) :hot true}
               :else {:wait-on (set event-types)})])))))

(defn- make-random-config
  [seed]
  (let [r (Random. seed)
        named (fn [prefix makers]
                (into {}
                      (map-indexed (fn [i make] [(keyword (str prefix i)) (make)]))
                      makers))
        program (vec (repeatedly (inc (.nextInt r 3)) #(random-program-bthread r)))
        monitors (mapv #(random-monitor r (keyword (str "violation" %)))
                       (range (inc (.nextInt r 3))))]
    (fn []
      {:bthreads (named "program" program)
       :safety-bthreads (named "monitor" monitors)})))

(defn- shortest-witnesses
  "The length of the shortest path to each type of violation, not counting
  other violations on the way."
  [result]
  (-> (group-by (comp e/type :event) (:safety-violations result))
      (update-vals (fn [violations]
                     (transduce (map #(count (remove :invariant-violated (:path %))))
                                min Long/MAX_VALUE violations)))))

(deftest modes-agree-on-random-programs
  (doseq [seed (range 400)]
    (let [{:keys [composed monitored]} (check-both (make-random-config seed))]
      (testing (str "seed " seed)
        (is (= (nil? composed) (nil? monitored)))
        (is (= (shortest-witnesses composed) (shortest-witnesses monitored)))
        (is (= (boolean (:deadlocks composed)) (boolean (:deadlocks monitored))))
        (is (= (boolean (:livelocks composed)) (boolean (:livelocks monitored))))))))

;; ---------------------------------------------------------------------------
;; Reports

(deftest reports-the-violation-its-path-and-state
  (let [result (check/check
                {:bthreads {:worker (b/scenario [{:request #{:work}}
                                                 {:request #{:work}}
                                                 {:request #{{:type :done :terminal true}}}])}
                 :safety-bthreads
                 {:no-double-work
                  (b/scenario [{:wait-on #{:work}}
                               {:wait-on #{:work}}
                               {:request #{{:type :double-work
                                            :invariant-violated true}}}])}
                 :safety-mode :monitored})
        [violation & others] (:safety-violations result)]
    (is (= #{:safety-violations} (set (keys result))))
    (is (empty? others))
    (is (= {:type :double-work :invariant-violated true} (:event violation)))
    (is (= [:work :work] (:path violation)))
    (is (= #{:worker :no-double-work}
           (set (keys (get-in violation [:state :bthread->bid])))))))

(deftest the-lts-does-not-contain-the-monitors
  (let [make-config (fn []
                      {:bthreads {:a (b/bids [{:request #{:a}}])
                                  :b (b/bids [{:request #{:b}}])}
                       :safety-bthreads
                       {:order (b/step (fn [seen event]
                                         [(cond-> (or seen []) event (conj event))
                                          {:wait-on #{:a :b}}]))}})
        ;; Both modes report the deadlock, which carries the LTS.
        {:keys [composed monitored]} (check-both make-config)]
    (is (= 5 (count (:nodes (:lts (meta composed))))))
    (is (= 4 (count (:nodes (:lts (meta monitored))))))))

(deftest a-monitor-can-be-hot
  (let [make-config (fn [events]
                      #(hash-map
                        :bthreads {:program (b/bids (mapv (fn [event] {:request #{event}}) events))}
                        :safety-bthreads {:paid (b/scenario [{:wait-on #{:ordered}}
                                                             {:wait-on #{:paid} :hot true}])}
                        :check-deadlock? false))
        done {:type :done :terminal true}]
    (doseq [[events violates?] {[:ordered done] true
                                [:ordered] true
                                [:ordered :paid done] false}
            [mode result] (check-both (make-config events))]
      (testing [mode events]
        (is (= violates? (some? (:liveness-violation result))))
        (when violates?
          (is (= events (mapv :event (:path-edges (:liveness-violation result)))))))))
  (testing "in a cycle"
    (doseq [[mode result]
            (check-both #(hash-map
                          :bthreads {:program (b/bids [{:request #{:tick}}
                                                       {:request #{:tock}}]
                                                      {:repeat true})}
                          :safety-bthreads {:rings {:wait-on #{:ring} :hot true}}
                          :check-livelock? false))]
      (testing mode
        (is (= [:tick :tock]
               (mapv :event (:cycle-edges (:liveness-violation result)))))))))

(deftest a-monitor-can-spawn
  (let [make-config
        (fn []
          {:bthreads {:program (b/bids [{:request #{{:type :start :id 1}
                                                    {:type :start :id 2}}}
                                        {:request #{{:type :finish :id 1}}}
                                        {:request #{{:type :done :terminal true}}}])}
           :safety-bthreads
           {:each-start
            (b/scenario
             [{:wait-on #{:start}}
              (fn [{:keys [event]}]
                {:bid {:bthreads
                       {:finishes-the-same
                        (b/scenario
                         [{:wait-on #{:finish}}
                          (fn [{finish :event}]
                            {:bid (when (not= (:id event) (:id finish))
                                    {:request #{{:type :wrong-id
                                                 :invariant-violated true}}})})])}}})])}})]
    ;; Only `:monitored`. `:composed` merges the two children, which are at the
    ;; same step with the same bid, and explores only one of them.
    (is (= [[{:type :start :id 2} {:type :finish :id 1}]]
           (map :path (:safety-violations
                       (check/check (assoc (make-config) :safety-mode :monitored))))))))

(deftest reports-a-monitors-errors
  (is (= #{:pavlov/unhandled-step-fn-error}
         (violation-types
          (check/check {:bthreads {:program (b/bids [{:request #{{:type :done :terminal true}}}])}
                        :safety-bthreads
                        {:throws (b/scenario [{:wait-on #{:done}}
                                              (fn [_] (throw (ex-info "broken" {})))])}
                        :safety-mode :monitored})))))

(deftest limits-each-monitors-run
  (is (:truncated
       (check/check {:bthreads {:program (b/repeat {:request #{:tick}})}
                     :safety-bthreads {:counts (b/step (fn [n _] [(inc (or n 0)) {:wait-on #{:tick}}]))}
                     :max-nodes 20
                     :safety-mode :monitored}))))

(deftest rejects-monitors-that-are-not-passive
  (doseq [[description bthread]
          {"blocks" {:block #{:forbidden}}
           "blocks conditionally" {:block-where {:forbidden {:id 1}}}
           "requests an event" {:request #{:event}}
           "blocks later" (b/bids [{:wait-on #{:work}} {:block #{:forbidden}}])
           "has a child that blocks"
           (b/scenario [(fn [_] {:bid {:bthreads {:child {:block #{:forbidden}}}}})])}]
    (testing description
      (let [error (try (check/check {:bthreads {:program (b/bids [{:request #{:work}}])}
                                     :safety-bthreads {:monitor bthread}
                                     :safety-mode :monitored})
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= #{:monitor} (:interfering-bthreads (ex-data error))))))))

(deftest rejects-unknown-modes
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":safety-mode must be"
                        (check/check {:bthreads {} :safety-mode :other}))))

;; ---------------------------------------------------------------------------
;; Documented differences from `:composed`

(deftest a-violation-by-the-terminal-event-is-only-seen-when-monitored
  (let [{:keys [composed monitored]}
        (check-both
         #(hash-map
           :bthreads {:program (b/bids [{:request #{{:type :done :terminal true}}}])}
           :safety-bthreads {:never-done (b/scenario [{:wait-on #{:done}}
                                                      {:request #{{:type :was-done
                                                                   :invariant-violated true}}}])}))]
    (is (nil? composed))
    (is (= #{:was-done} (violation-types monitored)))))

(deftest a-spawned-monitor-cannot-be-starved-when-monitored
  (let [{:keys [composed monitored]}
        (check-both
         #(hash-map
           :bthreads {:program (b/bids [{:request #{:start}}
                                        {:request #{:bad} :priority 10}
                                        {:request #{{:type :done :terminal true}}
                                         :priority 10}])}
           :safety-bthreads
           {:parent (b/scenario
                     [{:wait-on #{:start}}
                      (fn [_]
                        {:bid {:bthreads
                               {:child (b/scenario [{:wait-on #{:bad}}
                                                    {:request #{{:type :was-bad
                                                                 :invariant-violated true}}}])}}})])}))]
    (is (nil? composed))
    (is (= #{:was-bad} (violation-types monitored)))))

;; ---------------------------------------------------------------------------
;; Instance keys

(defn- make-spawns-per-input
  "The child closes over the input's `:x`, but its state is only a cursor, so
  the children for the two inputs are at the same step with the same bid."
  []
  {:input (b/scenario [{:request #{{:type :in :x 1} {:type :in :x 2}}}
                       {:request #{:go}}])
   :parent (b/scenario
            [{:wait-on #{:in}}
             (fn [{{:keys [x]} :event}]
               {:bid {:bthreads
                      {:child (b/scenario
                               [{:wait-on #{:go}}
                                (fn [_] {:bid {:request #{{:type :out :x x}}}})
                                {:request #{{:type :done :terminal true}}}])}}})])})

(defn- outputs
  [lts]
  (into #{} (comp (map :event) (filter #(= :out (e/type %))) (map :x)) (:edges lts)))

(deftest instance-keys-keep-apart-children-that-captured-different-values
  (is (= #{1 2} (outputs (graph/->lts (make-spawns-per-input)
                                      {:instance-key instance-key}))))
  (testing "used when safety bthreads are monitored"
    (is (nil? (check/check {:bthreads (make-spawns-per-input)
                            :possible-where [[:out {:x 1}] [:out {:x 2}]]
                            :safety-mode :monitored})))))

(deftest instance-keys-are-equal-for-the-same-code-and-values
  (let [make (fn [x] (b/with-priority 5 (b/scenario [{:wait-on #{:a}}
                                                     (fn [_] {:bid {:request #{x}}})]
                                                    {:until #{:stop}})))]
    (is (= (instance-key (make {:type :b :n 1})) (instance-key (make {:type :b :n 1}))))
    (is (not= (instance-key (make {:type :b :n 1})) (instance-key (make {:type :b :n 2}))))
    (testing "whatever state they are in"
      (is (= (instance-key (make :b)) (instance-key (doto (make :b) (b/notify! nil))))))
    (testing "and nil for a plain map, which is its own state"
      (is (nil? (instance-key {:wait-on #{:a}}))))))

(deftest a-child-that-is-respawned-forever-converges
  (let [make (fn []
               {:program (b/repeat {:request #{:tick}})
                :spawner (b/scenario
                          [{:wait-on #{:tick}}
                           (fn [{:keys [event]}]
                             {:bid {:wait-on #{:tick}
                                    :bthreads {:child (b/scenario [{:wait-on #{event}}])}}
                              :next-step :current})])})
        lts (graph/->lts (make) {:max-nodes 50 :instance-key instance-key})]
    (is (false? (:truncated lts)))))
