# Changelog

Versions are `MAJOR.MINOR.COMMITS`, where `COMMITS` is the repository's
commit count at release time. All modules share the same version.

## 5.3 (unreleased)

### Experimental: check safety bthreads after building the LTS

`check/check` accepts `:safety-mode :monitored`. It builds the LTS without
`:safety-bthreads`, then runs each of them over it separately, so their states
no longer multiply the program's. The default, `:composed`, is unchanged. See
[monitored-safety-bthreads.md](doc/state-space/monitored-safety-bthreads.md).

### clj-kondo: scenario steps that close over a local

The clj-kondo config that ships with Pavlov has two new linters, both off by
default.

`:pavlov/scenario-closes-over-local` reports a `b/scenario` step that uses
a local from outside the step, instead of reading it from `:state` or `:event`.
The model checker cannot see a closed-over value, so it can merge two bthreads
that differ only in that value and miss a violation.

`:pavlov/scenario-steps-not-literal` reports a call such as `(b/scenario steps)`,
whose steps are not a vector written in the call, since the first linter cannot
check them.

Enable them with
`{:linters {:pavlov/scenario-closes-over-local {:level :warning}
            :pavlov/scenario-steps-not-literal {:level :warning}}}`.

### `pavlov-web` has moved

`tech.thomascothran/pavlov-web` and its examples now live in
[pavlov-web](https://github.com/thomascothran/pavlov-web), which releases from
`5.4` onward. The artifact name and namespaces are unchanged.

### Breaking change: runtime error events are no longer terminal

Previously, Pavlov's runtime error events — `:pavlov/unhandled-step-fn-error`,
`:pavlov/invalid-bid-priority`, and `:pavlov/invalid-bid-matcher` — carried
`:terminal true`, which forced the entire bprogram to shut down immediately.

Now these events are **non-terminal** (they still run at `##Inf` priority
with `:invariant-violated true`). When one is selected, Pavlov retires only
the offending bthread and lets the rest of the bprogram continue, leaving the
decision of whether to terminate up to the consumer.

#### What can break

1. **Programs expecting `execute!` to stop on a bthread error.** If other
   bthreads remain active after the offending bthread is retired, execution now
   continues instead of returning the error event as the terminal result.
2. **To restore terminate-on-error behavior**, add a bthread that waits on the
   error event(s) and requests a `:terminal true` event:

   ```clojure
   (b/bids [{:wait-on #{:pavlov/unhandled-step-fn-error
                        :pavlov/invalid-bid-priority
                        :pavlov/invalid-bid-matcher}}
            {:request #{{:type :app/fatal-error :terminal true}}
             :priority ##Inf}])
   ```

3. **Model checking.** `check/check` still reports all three events as safety
   violations via `:invariant-violated true`. Because they no longer end the
   trace, the checker also explores how the remaining bthreads behave after the
   offending bthread retires.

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

### Model checker: reused bthread instances are safety violations

A bthread given in `:bthreads` must be a new instance each time it is
spawned. Spawning does not reset a bthread, so a reused instance carries on
from where it was: it can run a later step with a `nil` event (for example
`{:type :child-woke :by nil}`). This typically comes from spawning in a
literal step, `{:bthreads {:child (make-child)}}`, which evaluates
`(make-child)` once, when the parent is built.

The model checker was especially affected. It restores bthreads by name, but
cannot rewind a child that was not registered yet, so a second path to a
literal spawn handed over an instance that had already run, and the checker
reported false violations that looked like logic bugs.

Now the explorers (`check/check`, `graph/->lts`, and `search/make-navigator`)
track every bthread instance they spawn, on any path. A spawn of an instance
seen before, or of one instance under two names at once, leads to a terminal
`:tech.thomascothran.pavlov.bthread/reused-bthread-instance` event, with
`:bthread-name`, `:parent` (when known), a `:message` and
`:invariant-violated true`. `check/check` reports it as a safety violation,
with the path to the spawn. Plain map bthreads keep no state and may be
spawned any number of times.

Running a program is unchanged: `execute!` and `make-program!` do not check
spawns. A model check that passed before can now report this violation.

To fix a reported reuse, spawn from a function step:
`(fn [_] {:bid {:bthreads {:child (make-child)}}})`. Docs and examples that
spawned from literal steps now do so.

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
