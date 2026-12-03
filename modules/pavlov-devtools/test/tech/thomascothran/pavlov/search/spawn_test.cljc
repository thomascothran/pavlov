(ns tech.thomascothran.pavlov.search.spawn-test
  "Both explorers, `graph/->lts` and `search/make-navigator`, report a
  reused bthread instance."
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.graph :as graph]
            [tech.thomascothran.pavlov.search :as search]))

(def ^:private reused-bthread-instance
  :tech.thomascothran.pavlov.bthread/reused-bthread-instance)

(defn- lts-errors
  [bthreads]
  (into []
        (comp (map :event)
              (filter #(= reused-bthread-instance (event/type %))))
        (:edges (graph/->lts bthreads))))

(defn- navigator-errors
  [bthreads]
  (into []
        (comp (map #(get-in % [:bprogram/state :last-event]))
              (filter #(= reused-bthread-instance (event/type %))))
        (search/bfs-seq (search/make-navigator bthreads))))

(defn- errors
  "Reused-instance errors from each explorer, given a function that builds
  the program, so each explorer gets new instances."
  [make-bthreads]
  {:lts (lts-errors (make-bthreads))
   :navigator (navigator-errors (make-bthreads))})

(defn- error-keys
  [errors]
  (update-vals errors
               (fn [es]
                 (into #{}
                       (map #(select-keys % [:bthread-name :parent
                                             :invariant-violated :terminal]))
                       es))))

(defn- make-waiting-child
  []
  (b/scenario [{:wait-on #{:go}}
               {:request #{:child-woke}}]))

(defn- make-respawner
  [make-child]
  (b/scenario [{:wait-on #{:start}}
               (fn [_]
                 {:bid {:wait-on #{:start}
                        :bthreads {:child (make-child)}}
                  :next-step :current})]))

(defn- make-starter
  []
  (b/bids [{:request #{:start}}
           {:request #{:start}}
           {:request #{{:type :done :terminal true}}}]))

(deftest respawning-one-instance-is-reported
  (let [expected #{{:bthread-name :child :parent :parent
                    :invariant-violated true :terminal true}}]
    (is (= {:lts expected :navigator expected}
           (error-keys
            (errors #(let [shared (make-waiting-child)]
                       [[:starter (make-starter)]
                        [:parent (make-respawner (constantly shared))]])))))))

(deftest respawning-new-instances-passes
  (is (= {:lts [] :navigator []}
         (errors #(vector [:starter (make-starter)]
                          [:parent (make-respawner make-waiting-child)])))))

(deftest literal-spawn-reached-by-two-paths-is-reported
  (testing "A spawn-only parent leaves no bid, so the parent is not named"
    (let [make-bthreads
          (fn [spawn-step]
            ;; The env remembers the branch, so the paths stay apart
            {:env (b/scenario [{:request #{:a :b}}
                               (fn [{:keys [event]}]
                                 {:bid {:request #{:start}}
                                  :state (event/type event)})])
             :parent (b/bids [{:wait-on #{:start}}
                              spawn-step])})
          expected #{{:bthread-name :child :parent nil
                      :invariant-violated true :terminal true}}]
      (is (= {:lts expected :navigator expected}
             (error-keys
              (errors #(make-bthreads {:bthreads {:child (make-waiting-child)}})))))
      (is (= {:lts [] :navigator []}
             (errors #(make-bthreads
                       (fn [_] {:bthreads {:child (make-waiting-child)}}))))))))

(deftest spawning-a-running-bthread-under-a-new-name-is-reported
  (is (= #{:copy}
         (into #{} (map :bthread-name)
               (lts-errors
                (let [worker (make-waiting-child)]
                  [[:worker worker]
                   [:parent (b/scenario [{:request #{:start}}
                                         (fn [_]
                                           {:bid {:bthreads {:copy worker}}})])]]))))))

(deftest spawning-one-instance-under-two-names-is-reported
  (let [{:keys [lts navigator]}
        (errors #(let [shared (make-waiting-child)]
                   [[:parent (b/scenario
                              [(fn [_] {:bid {:bthreads {:a shared :b shared}}})])]]))]
    (is (= 1 (count lts) (count navigator)))
    (is (contains? #{:a :b} (:bthread-name (first lts))))))

(deftest one-top-level-instance-under-two-names-is-reported
  (is (= 1 (count (lts-errors (let [shared (make-waiting-child)]
                                {:a shared :b shared}))))))

(deftest plain-map-bthreads-can-be-spawned-repeatedly
  (let [child {:wait-on #{:go}}]
    (is (= {:lts [] :navigator []}
           (errors #(vector [:starter (make-starter)]
                            [:parent (b/scenario
                                      [{:wait-on #{:start}}
                                       (fn [_]
                                         {:bid {:wait-on #{:start}
                                                :bthreads {:child child
                                                           :twin child}}
                                          :next-step :current})])]
                            [:top child]))))))

(deftest every-constructor-can-be-spawned-new
  (doseq [[constructor make-child]
          {:step #(b/step (fn [_ _] [1 {:wait-on #{:go}}]))
           :bids #(b/bids [{:wait-on #{:go}}])
           :scenario #(b/scenario [{:wait-on #{:go}}])
           :repeat #(b/repeat {:wait-on #{:go}})
           :after-all #(b/after-all #{:go} (constantly nil))
           :request-each #(b/request-each #{:go})
           :map (constantly {:wait-on #{:go}})}]
    (is (= {:lts [] :navigator []}
           (errors #(vector [:starter (make-starter)]
                            [:parent (make-respawner make-child)])))
        (str constructor " is a new instance when spawned"))))
