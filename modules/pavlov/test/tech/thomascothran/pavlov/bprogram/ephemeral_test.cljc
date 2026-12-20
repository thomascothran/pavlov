(ns tech.thomascothran.pavlov.bprogram.ephemeral-test
  "Minimal smoke tests for the deprecated `bprogram.ephemeral` namespace to
  catch accidental regressions from shared dependencies."
  (:require #?(:clj [clojure.test :refer [deftest is]]
               :cljs [cljs.test :refer [deftest is async]])
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bpe]
            [tech.thomascothran.pavlov.bprogram.proto :as bp]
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

(deftest ephemeral-execute-vector-priority-smoke
  (let [!seen (atom [])
        deadlock {:type :tech.thomascothran.pavlov.bprogram.ephemeral/deadlock
                  :terminal true}
        bthreads [[:first (b/bids [{:request #{:first}}])]
                  [:second (b/bids [{:request #{:second}}])]]]
    (await-check
     (bpe/execute! bthreads
                   {:kill-after 1000
                    :subscribers {:log (fn [e _] (swap! !seen conj e) nil)}})
     (fn [result]
       (is (= deadlock result))
       (is (= [:first :second deadlock] @!seen))))))

(deftest ephemeral-make-program-subscribe-and-submit-smoke
  (let [!seen (atom [])
        program (bpe/make-program!
                 {:wait-on-go (b/bids [{:wait-on #{:go}}
                                       {:request #{:after-go}}])})]
    (bp/subscribe! program :log (fn [e _] (swap! !seen conj e) nil))
    (bp/submit-event! program :go)
    (await-check
     (bp/stop! program)
     (fn [result]
       (is (= {:type :pavlov/terminate :terminal true} result))
       (is (= [:go :after-go] (vec (butlast @!seen))))))))

(deftest ephemeral-vector-spawn-splicing-smoke
  (let [!seen (atom [])
        parent (b/bids [{:request #{:start}}
                        (fn [_]
                          {:bthreads {:child (b/bids [{:request #{:child}}])}})])
        after (b/bids [{:wait-on #{:start}}
                       {:request #{{:type :after :terminal true}}}])]
    (await-check
     (bpe/execute! [[:parent parent]
                    [:after after]]
                   {:kill-after 1000
                    :subscribers {:log (fn [e _]
                                         (swap! !seen conj (event/type e))
                                         nil)}})
     (fn [result]
       (is (= {:type :after :terminal true} result))
       (is (= [:start :child :after] @!seen))))))
