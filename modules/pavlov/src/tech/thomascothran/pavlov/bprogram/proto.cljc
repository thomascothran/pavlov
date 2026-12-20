(ns tech.thomascothran.pavlov.bprogram.proto
  (:refer-clojure :exclude [pop conj]))

(defprotocol BProgram
  (stop! [this])
  (stopped [this])
  (kill! [this])
  (submit-event! [this event])
  (subscribe! [this k f])
  (unsubscribe! [this k]))

(defprotocol BProgramQueue
  (conj [this event])
  (pop [this]))

(defprotocol NonBlockingQueue
  (enqueue! [this event]
    "Enqueue `event` without blocking.")
  (drain! [this]
    "Remove and return all currently queued items in FIFO order as a vector without blocking."))

(defprotocol BProgramIntrospectable
  (bthread->bids [this]))
