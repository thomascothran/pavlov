(ns pavlov-squint-runner
  (:require [cljs.test :as test]
            [tech.thomascothran.pavlov.bid-test]
            [tech.thomascothran.pavlov.bprogram-test]
            [tech.thomascothran.pavlov.bprogram.deprecated.priority-test]
            [tech.thomascothran.pavlov.bprogram.ephemeral-test]
            [tech.thomascothran.pavlov.bprogram.execute-test]
            [tech.thomascothran.pavlov.bprogram.notification-test]
            [tech.thomascothran.pavlov.bprogram.priority-test]
            [tech.thomascothran.pavlov.bprogram.state-test]
            [tech.thomascothran.pavlov.bprogram.where-index-test]
            [tech.thomascothran.pavlov.bprogram.where-test]
            [tech.thomascothran.pavlov.bthread-test]
            [tech.thomascothran.pavlov.event.match-test]
            [tech.thomascothran.pavlov.event.selection.prioritized-bids-test]
            [tech.thomascothran.pavlov.event.selection.prioritized-events-test]
            [tech.thomascothran.pavlov.io-test]))

(defn main
  []
  (-> (test/run-tests
       'tech.thomascothran.pavlov.bid-test
       'tech.thomascothran.pavlov.bprogram-test
       'tech.thomascothran.pavlov.bprogram.deprecated.priority-test
       'tech.thomascothran.pavlov.bprogram.ephemeral-test
       'tech.thomascothran.pavlov.bprogram.execute-test
       'tech.thomascothran.pavlov.bprogram.notification-test
       'tech.thomascothran.pavlov.bprogram.priority-test
       'tech.thomascothran.pavlov.bprogram.state-test
       'tech.thomascothran.pavlov.bprogram.where-index-test
       'tech.thomascothran.pavlov.bprogram.where-test
       'tech.thomascothran.pavlov.bthread-test
       'tech.thomascothran.pavlov.event.match-test
       'tech.thomascothran.pavlov.event.selection.prioritized-bids-test
       'tech.thomascothran.pavlov.event.selection.prioritized-events-test
       'tech.thomascothran.pavlov.io-test)
      js/Promise.resolve
      (.then
       (fn [summary]
         (when-not (test/successful? summary)
           (set! (.-exitCode js/process) 1))))))

(-> (main)
    (.catch
     (fn [error]
       (js/console.error error)
       (set! (.-exitCode js/process) 1))))
