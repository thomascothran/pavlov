(ns tech.thomascothran.pavlov.event.selection.proto)

(defprotocol EventSelector
  (select-event [selector state]
    "Select the next unblocked event to execute for `state`, or nil when quiescent."))
