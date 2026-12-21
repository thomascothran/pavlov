(ns tech.thomascothran.pavlov.bprogram
  "Create, execute, and interact with Pavlov behavioral programs (bprograms).

  This namespace is the primary lifecycle entrypoint for running bprograms:

  - `execute!` - Run a bprogram to completion and return a promise of the
    terminal event. Use this when treating a bprogram like a function call.
  - `make-program!` - Create a long-running bprogram you interact with via
    `submit-event!`, `subscribe!`, `unsubscribe!`, `stop!`, `kill!`,
    `stopped`, and `bthread->bids`.

  ## Map-Only Bthreads & Bid Priorities

  Bthreads are supplied as a map of `{bthread-name bthread}`. Ordering between
  competing bids is expressed via numeric `:priority` on bids (higher number =
  higher priority, default `0`) or by wrapping a bthread with
  `tech.thomascothran.pavlov.bthread/with-priority`.

  ## System Priority Tiers

  - User bthreads default to `:priority 0`.
  - External events (via `submit-event!` or subscriber `{:event ...}` replies)
    are requested at `external-priority` (`-1000000`, configurable via
    `:external-event-priority`), so internal domain cascades—including negative
    domain fallbacks—complete their super-step before queued external events.
  - `execute!` attaches a deadlock detector at `##-Inf` that emits
    `{:type :pavlov/deadlock, :terminal true}` when no other unblocked request
    remains (disable with `:terminate-on-deadlock false`).

  ## Protocol Defaults

  Requiring this namespace also loads `tech.thomascothran.pavlov.defaults`, so
  plain map bthreads, bids, and events work out of the box."
  (:require [tech.thomascothran.pavlov.bprogram.proto :as bp-proto]
            [tech.thomascothran.pavlov.bprogram.runtime :as runtime]
            [tech.thomascothran.pavlov.defaults]))

(def external-priority
  "Default numeric priority for the internal external-events bthread.

  Placed well below normal domain priorities (including negative fallbacks like
  `-10` or `-100`) so internal super-steps run to quiescence before queued
  external events enter, while staying strictly above `execute!`'s `##-Inf`
  deadlock detector."
  runtime/external-priority)

(def external-events-submitted
  "Type of the internal event carrying externally submitted events, in order
  under `:events`, to the external-events bthread."
  runtime/external-events-submitted)

(defn stop!
  "Gracefully stop the bprogram after enqueued events finish processing.

  Returns a promise (CLJ) or `js/Promise` (CLJS/Squint) resolving to the
  terminal event that ended the program (typically
  `{:type :pavlov/terminate, :terminal true}`)."
  [bprogram]
  (bp-proto/stop! bprogram))

(defn stopped
  "Return a promise (CLJ) or `js/Promise` (CLJS/Squint) that resolves to the
  terminal event when the bprogram ends."
  [bprogram]
  (bp-proto/stopped bprogram))

(defn kill!
  "Force-terminate the bprogram immediately, ignoring enqueued events.

  Returns the termination promise resolving to the terminal event that ended
  the program (typically `{:type :pavlov/kill, :terminal true}`, or the earlier
  terminal event if the program had already stopped)."
  [bprogram]
  (bp-proto/kill! bprogram))

(defn submit-event!
  "Submit an external event to the bprogram.

  External events are requested by an internal bthread at `external-priority`
  (or `:external-event-priority`), preserving submission order and respecting
  active blocks."
  [bprogram event]
  (bp-proto/submit-event! bprogram event))

(defn subscribe!
  "Dynamically register a subscriber named `k` on the bprogram.

  `f` is invoked as `(f event bprogram)` after each selected event. A
  subscriber may return `{:event some-event}` to submit a reply event. Use
  `(bthread->bids bprogram)` to inspect active bids."
  [bprogram k f]
  (bp-proto/subscribe! bprogram k f))

(defn unsubscribe!
  "Remove the subscriber named `k` from the bprogram."
  [bprogram k]
  (bp-proto/unsubscribe! bprogram k))

(defn bthread->bids
  "Return a map of active bthread names to their current bids."
  [bprogram]
  (bp-proto/bthread->bids bprogram))

(defn make-program!
  "Create a long-running behavioral program from a map of `{bthread-name bthread}`.

  Use this when you need to interact with the program over time via
  `submit-event!`, `subscribe!`, `unsubscribe!`, `stop!`, `kill!`, and
  `stopped`. For fire-and-forget execution, see `execute!`.

  Parameters
  ----------
  - `named-bthreads` - map of `{bthread-name bthread}`
  - `opts` - optional map:
    + `:subscribers` - map of subscriber key to `(fn [event bprogram] ...)`.
      Subscribers may return `{:event some-event}` to inject a reply event.
    + `:on-error` - optional `(fn [error {:keys [subscriber event bprogram]}])`
      invoked when a subscriber throws.
    + `:external-event-priority` - numeric priority for external events
      (defaults to `external-priority`, i.e. `-1000000`).
    + `:publisher` - custom `Publisher` implementation (advanced).
    + `:event-selector` - custom `EventSelector` implementation or
      `(fn [state] event-or-nil)` controlling single-event selection (advanced).
    + `:event-matcher` - custom `EventMatcher` implementation controlling
      validation and evaluation of `:wait-where` / `:block-where` matchers
      (advanced).
    + `:in-queue` - custom `NonBlockingQueue` (cross-platform) or
      `BProgramQueue` (CLJ) implementation (advanced).

  Returns a `BProgram` instance."
  ([named-bthreads]
   (make-program! named-bthreads nil))
  ([named-bthreads opts]
   (runtime/make-program! named-bthreads opts)))

(defn execute!
  "Run a behavioral program from a map of `{bthread-name bthread}` to completion
  and return a promise resolving to the terminal event.

  Parameters
  ----------
  - `named-bthreads` - map of `{bthread-name bthread}`
  - `opts` - optional map:
    + `:kill-after` - timeout in milliseconds after which the program is killed
      with `{:type :pavlov/kill, :terminal true}`.
    + `:terminate-on-deadlock` - boolean (default `true`). When true, attaches
      a deadlock detector at `##-Inf` that emits
      `{:type :pavlov/deadlock, :terminal true}` when no other unblocked
      request remains.
    + `:request-event` - an event to request at startup (at default priority `0`).
    + `:external-event-priority` - numeric priority for subscriber reply /
      external events (defaults to `external-priority`, i.e. `-1000000`).
    + `:subscribers` - map of subscriber key to `(fn [event bprogram] ...)`.
    + `:on-error` - optional `(fn [error {:keys [subscriber event bprogram]}])`.
    + `:publisher` - custom `Publisher` implementation (advanced).
    + `:event-selector` - custom `EventSelector` implementation or
      `(fn [state] event-or-nil)` controlling single-event selection (advanced).
    + `:event-matcher` - custom `EventMatcher` implementation controlling
      validation and evaluation of `:wait-where` / `:block-where` matchers
      (advanced).
    + `:in-queue` - custom `NonBlockingQueue` (cross-platform) or
      `BProgramQueue` (CLJ) implementation (advanced).

  Drives the initial super-step synchronously on the caller thread, so pure
  programs (and synchronous subscribers) terminate before `execute!` returns
  with no background thread or timer delay. Programs awaiting asynchronous
  external input resume asynchronously once events are submitted.

  Returns a promise (CLJ) or `js/Promise` (CLJS/Squint) resolving to the
  terminal event."
  ([named-bthreads]
   (execute! named-bthreads nil))
  ([named-bthreads opts]
   (runtime/execute! named-bthreads opts)))
