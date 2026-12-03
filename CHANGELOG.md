# Changelog

Versions are `MAJOR.MINOR.COMMITS`, where `COMMITS` is the repository's
commit count at release time. All modules share the same version.

## 5.1 (unreleased)

### Breaking change: external events can be blocked (#24)

Previously, an event given to `submit-event!`, or returned by a subscriber as
`{:event ...}` (including IO results), was processed immediately, even if a
bthread blocked it.

Now `make-program!` and `execute!` add a bthread at the lowest priority (just
above `execute!`'s deadlock detector) that requests each submitted event until
it is selected. External events therefore go through normal event selection:

- A blocked external event waits, and is selected once it is unblocked.
- Internal requests that can be selected go before external events.
- Pending external events are requested in submission order. A blocked event
  does not hold back the ones behind it, and a duplicate submission is
  selected once per submission.
- `stop!` still cannot be blocked.

#### What can break

1. **Timing.** An external event no longer happens as soon as it is
   submitted if an internal request can be selected first.
2. **Map bthreads in `make-program!`** now run in the map's order, as they
   already did in `execute!`, because the external events bthread needs a
   fixed position.
3. **`bthread->bids`** (and `subscribers/tap`) include the
   `:tech.thomascothran.pavlov.bprogram.ephemeral/external-events` bthread.

Subscribers do not see the `:pavlov/external-events-submitted` event that
records a submission, only each submitted event once it is selected.

### Fix: `execute!` no longer drops subscriber replies at deadlock

Previously, an event a subscriber returned as `{:event ...}` was held until no
event could be selected. In `execute!` the deadlock detector can always be
selected, so the program ended with `::deadlock` and the reply was dropped.

Now the replies to an event are handed to the external events bthread, in one
`:pavlov/external-events-submitted` event, before the next event is selected. It is requested from then on, so it goes after
selectable internal requests but before the deadlock detector. A blocked reply
still waits, and `execute!` deadlocks if nothing unblocks it.

Because a reply is now handed over at once, it goes before events submitted
with `submit-event!` that are still waiting in the input queue. Asynchronous
replies, such as IO results sent through `on-complete!`, still arrive through
`submit-event!`. Use `:terminate-on-deadlock false` to wait for them.

### Change: spawning a reused bthread instance is an error

A bthread given in `:bthreads` must be a new instance each time it is
spawned. Spawning does not reset a bthread, so a reused instance carried on
from where it was: it could run a later step with a `nil` event (for example
`{:type :child-woke :by nil}`), and the model checker could report false
violations on a second path to the spawn. This typically came from spawning in
a literal step, `{:bthreads {:child (make-child)}}`, which evaluates
`(make-child)` once, when the parent is built.

Now, when a spawned bthread's state is not nil (it has already been used), or
the same instance is spawned under two names at once, Pavlov does not notify
it. In its place, the program requests a terminal
`:tech.thomascothran.pavlov.bthread/reused-bthread-instance` event, with
`:bthread-name`, `:parent`, a `:message` and `:invariant-violated true`.
`execute!` ends with that event, and `check/check` reports it as a safety
violation, with the path to the spawn. Plain map bthreads keep no state and may
still be spawned any number of times.

To fix, spawn from a function step:
`(fn [_] {:bid {:bthreads {:child (make-child)}}})`. Docs and examples that
spawned from literal steps now do so.

#### What can break

1. **Programs that spawn one instance more than once** now end with
   `::reused-bthread-instance` instead of running on.
2. **Custom `BThread` implementations** whose `state` is not nil before the
   first notification are treated as reused when spawned. `state` must be nil
   until the bthread is first notified.
3. **Children whose state was set with `set-state` before spawning** are
   treated as reused.

## 5.0

### Breaking change: a request is satisfied only by an equal event

Previously, selecting an event notified every bthread that had requested *any
event of the same type*. If Alice requested
`{:type :order-food :entree :steak}` and Bob requested
`{:type :order-food :entree :vegan-salad}`, selecting the steak advanced both
of them, and Bob's salad was never ordered.

Now a bthread is notified for a request only when the selected event is `=` to
the event it requested. Waits and blocks are unchanged: they still match every
event of the type.

| Bid entry  | Matches the selected event when...               |
|------------|--------------------------------------------------|
| `:request` | the selected event is `=` to the requested event |
| `:wait-on` | the selected event has the same `event/type`     |
| `:block`   | the selected event has the same `event/type`     |

#### What can break

1. **`:x` and `{:type :x}` are now different events.** A bthread that requests
   `:x` is not advanced by `{:type :x}`, and vice versa. Use one form
   consistently, both in requests and in `submit-event!`/subscriber events.

2. **Relying on "any event of my type" through a request.** Code that requested
   one event but expected to be advanced by a *different* event of the same
   type will now stay parked. If that is the intent, add the type to
   `:wait-on`:

   ```clojure
   ;; before: advanced by any :order/placed event
   {:request #{{:type :order/placed :order-id 42}}}

   ;; after: same behavior, stated explicitly
   {:request #{{:type :order/placed :order-id 42}}
    :wait-on #{:order/placed}}
   ```

3. **Model-checking results can change.** Models in which several bthreads
   request same-type events with different data now explore every
   interleaving. Before, selecting one of those requests also satisfied the
   others, which hid states. Expect more states, and possibly new deadlocks
   or violations that were previously masked.

4. **Event implementations need consistent `=` and `hash`.** Custom `Event`
   types (records, deftypes, reified objects) are matched with `=` (and
   `hash` once the request index grows). Requested events must be hashable.
   On Squint, `=` is structural, so two deftype/reify instances without their
   own equality are equal if their fields are.

5. **Inspection data changed shape.** The `:requests` index in program state,
   which appears in model-checker node payloads and witness states and in
   `subscribers/tap` output, is now keyed by the requested event instead of
   by its type (still by type on Squint). Waits and blocks are still keyed by
   type.

#### Not affected

- Event selection, priorities and blocking.
- Programs where every requested event of a given type is the same value
  (e.g. all keyword events): they behave as before.
- Performance: scheduler and model-checker benchmarks are within noise of the
  previous release.
