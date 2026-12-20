(ns tech.thomascothran.pavlov.bprogram.tic-tac-toe-test
  (:require #?(:clj [clojure.test :refer [deftest testing is]]
               :cljs [cljs.test :refer [deftest testing is async]])
            [tech.thomascothran.pavlov.bprogram :as bp]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]))

(defn- await-check
  [p check]
  #?(:clj (check (deref p 2000 ::timeout))
     :cljs (async done
             (.then p
                    (fn [result]
                      (check result)
                      (done))))))

(def ^:private straight-wins-paths
  (let [product (for [x (range 3)
                      y (range 3)]
                  [x y])
        vertical (partition 3 product)
        horizontal (->> (sort-by second product)
                        (partition 3))]
    (reduce into [] [vertical horizontal])))

(def ^:private crossing-win-paths
  [(map vector [0 1 2] [0 1 2])
   (map vector [2 1 0] [0 1 2])])

(def ^:private winning-paths
  (into crossing-win-paths straight-wins-paths))

(def ^:private winning-event-set
  (for [paths winning-paths
        player [:x :o]]
    (into #{} (map #(conj % player)) paths)))

(defn- make-winning-bthread
  "For a winning path (three squares in a line selected by the same player),
  request a terminal win event at elevated priority so win detection preempts
  any further moves."
  [path-events]
  (b/with-priority
   1
   (b/step
    (fn [{:keys [remaining-events] :as acc} e]
      (let [event-type (event/type e)
            remaining-events' (disj remaining-events event-type)
            events-to-watch (into #{} (map (fn [ev] {:type ev}) path-events))
            default-bid {:wait-on events-to-watch}]
        (cond (nil? e)
              [{:remaining-events (set path-events)} default-bid]

              (= remaining-events #{event-type})
              [{:remaining-events remaining-events'}
               {:request #{{:type [(last event-type) :wins]
                            :terminal true}}}]

              :else
              [(update acc :remaining-events disj event-type) default-bid]))))))

(defn- make-winning-bthreads-map
  []
  (into {}
        (map (fn [events]
               [[:winning-bthread events] (make-winning-bthread events)]))
        winning-event-set))

(defn- make-no-double-placement-bthreads-map
  []
  (into {}
        (for [x-coordinate [0 1 2]
              y-coordinate [0 1 2]]
          [[::no-double-placement x-coordinate y-coordinate]
           (b/bids
            [{:wait-on #{[x-coordinate y-coordinate :x]
                         [x-coordinate y-coordinate :o]}}
             {:block #{[x-coordinate y-coordinate :x]
                       [x-coordinate y-coordinate :o]}}])])))

(defn- make-computer-picks-bthread
  [player]
  (b/bids (for [x-coordinate [0 1 2]
                y-coordinate [0 1 2]]
            {:request #{{:type [x-coordinate y-coordinate player]}}})))

(defn- make-enforce-turn-bthread
  []
  (let [moves (for [x-coord [0 1 2]
                    y-coord [0 1 2]
                    player [:x :o]]
                [x-coord y-coord player])
        x-moves (into #{} (filter #(= :x (last %))) moves)
        o-moves (into #{} (filter #(= :o (last %))) moves)]
    (b/round-robin [{:wait-on x-moves
                     :block o-moves}
                    {:wait-on o-moves
                     :block x-moves}])))

(deftest test-winning-bthread-in-isolation
  (testing "Given a bthread that watches a crossing win pattern for player x
    When that crossing pattern is filled in by player x
    Then the bthread requests a win event"
    (let [bthread (make-winning-bthread #{[0 0 :x] [2 2 :x] [1 1 :x]})
          bid1 (b/notify! bthread nil)
          bid2 (b/notify! bthread {:type [1 1 :x]})
          bid3 (b/notify! bthread {:type [2 2 :x]})
          bid4 (b/notify! bthread {:type [0 0 :x]})]
      (is (= #{:wait-on :priority}
             (set (keys bid1))
             (set (keys bid2))
             (set (keys bid3)))
          "The first three bids should wait without requesting")
      (is (= #{{:type [:x :wins] :terminal true}}
             (:request bid4))
          "The last bid should request a win"))))

(deftest tic-tac-toe-simple-win
  (let [events [{:type [0 0 :o]}
                {:type [1 1 :o]}
                {:type [2 2 :o]}]
        !a (atom [])
        program (bp/make-program! (make-winning-bthreads-map)
                                  {:subscribers {:test (fn [x _] (swap! !a conj x) nil)}})]
    (doseq [e events]
      (bp/submit-event! program e))
    (await-check
     (bp/stopped program)
     (fn [result]
       (is (= {:terminal true :type [:o :wins]} result))
       (is (= (conj events {:terminal true :type [:o :wins]})
              @!a))))))

(deftest test-simple-computer-picks
  (let [bthreads (merge (make-winning-bthreads-map)
                        (make-no-double-placement-bthreads-map)
                        {:computer-o-picks (make-computer-picks-bthread :o)
                         :o-top-left-corner (b/bids [{:request #{{:type [0 0 :o]}}}])})
        !a (atom [])
        program (bp/make-program! bthreads
                                  {:subscribers {:test (fn [x _] (swap! !a conj x) nil)}})]
    (await-check
     (bp/stop! program)
     (fn [result]
       (let [out-events @!a]
         (is (= [:o :wins] (event/type result)))
         (is (= 4 (count out-events)))
         (is (= #{:o}
                (->> out-events
                     (take 3)
                     (mapv (comp last event/type))
                     set))
             "The first three events should be o moves")
         (is (= [:o :wins]
                (event/type (last out-events)))))))))

(deftest test-taking-turns
  (let [bthreads (merge (make-winning-bthreads-map)
                        (make-no-double-placement-bthreads-map)
                        {:computer-o-picks (make-computer-picks-bthread :o)
                         :enforce-turns (make-enforce-turn-bthread)})
        !a (atom [])
        program (bp/make-program! bthreads
                                  {:subscribers {:test (fn [x _] (swap! !a conj x) nil)}})]
    (bp/submit-event! program {:type [1 1 :x]})
    (await-check
     (bp/stop! program)
     (fn [_]
       (is (= [{:type [1 1 :x]} {:type [0 0 :o]}]
              (butlast @!a)))))))
