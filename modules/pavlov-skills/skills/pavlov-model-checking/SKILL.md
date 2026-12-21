---
name: pavlov-model-checking
description: Model checking for Pavlov behavioral programs. Use when testing Pavlov features, working with existing model-checking tests, or driving development by defining the model and properties first.
---

# Pavlov model checking

Pavlov model checking explores all reachable event traces for a set of bthreads, reporting deadlocks, livelocks, safety violations, hot-state liveness violations, and impossible events. It is designed for model-first development: specify the behavior and properties, run the checker, then iterate on implementation.

## Terminology

### Safety properties

Safety properties say "something bad never happens." In Pavlov, safety checks are defined as *safety bthreads* and passed under `:safety-bthreads`. They monitor the trace and emit an event with `:invariant-violated true` when the rule is broken.

`check/check` wraps `:safety-bthreads` with `(b/with-priority ##Inf bt)` so higher-priority domain bids cannot starve an `:invariant-violated true` event (wait/block-only safety bids have no priority effect). Bthread names must be disjoint across `:bthreads`, `:environment-bthreads`, and `:safety-bthreads`.

### Hot-state liveness

Hot-state liveness says that once the model enters certain states, progress is required. In Pavlov, liveness is expressed directly on bids with `:hot true`.

- A hot-state violation happens when execution terminates while hot, deadlocks while hot, or can remain hot forever.
- `check/check` reports at most one hot-state witness under `:liveness-violation`.

### Possibility checks

Use `:possible` (set of event types) to prove an event type is reachable on at least one path, and `:possible-where` (vector, sequence, or set of `[event-type matcher]` clauses) to prove payload-specific events are reachable (unmatched clauses are reported under `:impossible-where` when the graph is not truncated).

### Deadlocks

A deadlock means no events are possible and no terminal event occurred. Deadlocks matter when you expect the model to make progress or terminate. If you are modeling an open system, you can add environment bthreads or disable `:check-deadlock?` while refining the model.

### Livelocks

A livelock means the model cycles forever without reaching a terminal event. Livelocks matter when progress should eventually happen; if cycles are intentional, consider `:check-livelock? false` or add a terminal event to represent completion.

## Choose your path

- Building or updating a model? See ./references/designing-models.md
- Need API details or config options? Use docstrings.
- Need concrete model-checking examples? Start with the `tech.thomascothran.pavlov.model.check/check` docstring, then use the tests for edge cases.
- Need help designing models and properties? Use the modeling reference.
- Need to understand results? Use the interpretation reference.

## Model-first workflow

See ./references/workflow.md

## Event matchers in model checking

Bids using `:wait-where` and `:block-where` (via `bid.proto/ConditionalBid`) carry pure-EDN matchers (`tech.thomascothran.pavlov.event.match`), exposed in `graph/->lts` nodes under `:bthread->bid` so `graph/->lts` deduplicates convergent states automatically with no anonymous-closure explosion. Malformed matchers or unregistered operators emit `:pavlov/invalid-bid-matcher` events (`:bthread`, `:invariant-violated true`, `##Inf` priority, non-terminal), which `check/check` reports automatically as safety violations. Pass `:event-matcher` (implementing `tech.thomascothran.pavlov.event.match.proto/EventMatcher`) to `check/check` or `graph/->lts` when using custom non-global matchers, and use `[event-type matcher]` clauses in `:possible-where`, or `(match/where event-type matcher)` predicates in `nav/to`, `nav/follow`, and `pavlov.test/scenario`.

## Default scenario branching

- Use a single `check/check` call per bthread group to cover all scenarios.
- Create one initiating bthread whose first bid requests a *set* of starting events to form the top-level branch.
- Model each positive scenario as its own bthread and assert its completion event with `:possible`.

## Environment bthreads and priority

Match each environment stub's priority to how those events enter at runtime:

- **Default priority `0`** (no wrapper): Keep `:environment-bthreads` at `0` for in-bthread synchronous IO adapters and sibling domain modules, which compete in tier `0` in production. Leaving `0` as the default explores a superset of schedules so missing `:block` rules fail loudly instead of hiding races.
- **`bp/external-priority` (`-1000000`)**: When modeling queued external inputs (`bp/submit-event!`, UI clicks, WebSockets, `pavlov.io`), wrap those stubs with `(update-vals external-stubs #(b/with-priority bp/external-priority %))`—or `#(b/shift-priority bp/external-priority %)` if a stub or composed subsystem already declares multiple internal priority tiers whose relative ordering must be preserved—so internal domain cascades (including negative domain fallbacks) complete their super-step before external events interleave.

For the detailed workflow, read the Best practices section in the `tech.thomascothran.pavlov.model.check` docstring.

## Where to look

- Docstrings: `clojure.repl/doc` on `tech.thomascothran.pavlov.model.check/check`.
- Tests (edge cases and regression coverage): resource `tech/thomascothran/pavlov/model/check_test.clj`.
- Repo path: `modules/pavlov-devtools/test/tech/thomascothran/pavlov/model/check_test.clj`.
- Direct hot-state liveness coverage: resource `tech/thomascothran/pavlov/model/check/liveness_test.clj`.
- Modeling guidance: resource `skills/pavlov-model-checking/references/designing-models.md`.
- Result interpretation: resource `skills/pavlov-model-checking/references/interpret-results.md`.
- REPL setup: resource `skills/pavlov-model-checking/references/model-checker-repl.md`.
