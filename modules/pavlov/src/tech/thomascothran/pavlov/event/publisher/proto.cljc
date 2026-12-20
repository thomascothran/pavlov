(ns tech.thomascothran.pavlov.event.publisher.proto)

(defprotocol Publisher
  (start! [this])
  (stop! [this])
  (notify! [this event bprogram])
  (subscribe! [this key f])
  (unsubscribe! [this key])
  (listeners [this]))
