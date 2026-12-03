(ns tech.thomascothran.pavlov.bthread.proto)

(defprotocol BThread
  (notify! [this last-event])
  (state [this]
    "The bthread's internal state. Must be nil until the bthread is first
    notified: a spawned bthread with non-nil state is treated as a reused
    instance.")
  (label [this])
  (set-state [this serialized]))
