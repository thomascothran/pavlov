(ns tech.thomascothran.pavlov.event.match.proto
  "Protocol for pluggable event matcher evaluators and validators.")

(defprotocol EventMatcher
  (matches? [this matcher event])
  (matcher-problem [this matcher]))
