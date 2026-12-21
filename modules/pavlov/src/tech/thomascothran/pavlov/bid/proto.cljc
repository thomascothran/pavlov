(ns tech.thomascothran.pavlov.bid.proto
  "Protocols for Bid representations used in Pavlov.

  Maps are implemented by default in `tech.thomascothran.pavlov.bid.defaults`.

  Do not assume that the bid is a map.")

(defprotocol Bid
  (request [this])
  (wait-on [this])
  (block [this])
  (bthreads [this])
  (hot [this])
  (priority [this]))

(defprotocol ConditionalBid
  "Optional extension protocol for bids declaring data-driven event matchers."
  (wait-where [this])
  (block-where [this]))
