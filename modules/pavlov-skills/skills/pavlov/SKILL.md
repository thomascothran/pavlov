---
name: pavlov
description: Discover and learn the Pavlov behavioral programming library for Clojure/CLJS. Use when you need Pavlov concepts, bthreads/bprograms, or to locate docs, tests, and docstrings on the classpath.
---

# Pavlov discovery

Pavlov is a Clojure and ClojureScript behavioral programming library inspired by David Harel et al.’s paper ["Behavioral Programming"](https://www.wisdom.weizmann.ac.il/~harel/papers/Behavioral_Programming.pdf). It adapts the original behavioral programming model by running bprograms with a step function. It encourages scenario-based programming. You should be familiar and apply the ideas in *Come, Let's Play: Scenario-Based Programming Using LSCs and the Play-Engine,* Springer-Verlag, 2003, by David Harel and R. Marelly.

## Pavlov Idioms and Best Practices
The following are important pavlov idioms.

1. Do not default to building state machines. Prefer linear scenarios that express the story of what is happening. Compose those stories as needed. Remember you can wait and block from another bthread. Try to program in domain scenarios as much as possible. Scenarios should be expressive stories that are combined by the behavioral programming algorithm.
2. Pavlov scenarios should be written in a way that is so expressive that a human can read it and understand the story of what the program does. This applies to sizing scenarios, naming scenarios, and naming events.
3. Avoid abstractions on top of pavlov. Use data literals for bids unless there is a good reason not to. A human reading through a b/scenario and then coming across a function call is a cognitive cost. Consider whether it is worth it.
4. Group bthreads into domains, and domains in modules. Model check the modules primarily and the domains where it makes sense. Be careful about model checking huge applications unless there is a reason to to so.
5. All the bthreads in an application don't need to be created when the bprogram starts. A bthread can listen for the triggering event and then its bid can create the bthreads for that workflow. This also allows those bthread constructors to be passed arguments on init from the triggering event, which can be useful
6. A bthread given in `:bthreads` must be a new instance each time it is spawned. Spawn from a function step, e.g. `(fn [{:keys [event]}] {:bid {:bthreads {:child (make-child event)}}})`, never from a literal step or a `def`: a literal step hands over the same instance every time it runs (in a loop, on a second spawn, or on a second model-checker path), and a reused instance carries on from where it was. The model checker reports a reused instance as a `:pavlov/reused-bthread-instance` safety violation. Plain map bthreads are stateless and may be spawned repeatedly.
7. Pass bthreads as a map `{bthread-name bthread}` to `tech.thomascothran.pavlov.bprogram` (`execute!`, `make-program!`). Every bid defaults to numeric `:priority 0` (higher numbers win; blocked or wait-only higher tiers fall through to lower tiers). Use explicit `:block` / `:wait-on` for behavioral ordering; use numeric bid `:priority`—`(b/with-priority n bthread)` for a non-zero default on bids that omit `:priority`, or `(b/shift-priority delta bthread)` to shift every bid in a multi-tier subsystem by a finite offset while preserving its internal ordering—for urgent preemption or negative fallback tiers. Queued external events (`bp/submit-event!`, `pavlov.io`) run at `bp/external-priority` (`-1000000`), and `execute!` deadlocks emit `:pavlov/deadlock` at `##-Inf`.
8. When waiting on or blocking a payload-filtered subset of an event type (per-entity holds, thresholds, correlation IDs), use pure-EDN event matchers under `:wait-where` and `:block-where` (`{event-type matcher}`, exposed via the non-breaking `bid.proto/ConditionalBid` protocol), `b/scenario`'s `:until-where`, and `b/after-all-where` (taking a vector, list, or set of `[event-type matcher]` clauses with single-slot consumption and positional results for sequential inputs; `b/after-all` remains set-only `#{...}`) rather than splitting event types per entity. Matchers are evaluated via `tech.thomascothran.pavlov.event.match.proto/EventMatcher` (defaulting to `tech.thomascothran.pavlov.event.match/matches?`, or a custom `:event-matcher` passed to `state/init`, `bprogram`, `graph/->lts`, `model.check/check`, or `pavlov.test/scenario`): plain-map recursive submaps, leaf ops `:=`, `:<`, `:<=`, `:>`, `:>=`, `:member?` (2-arg field form and 1-arg scalar form; 2-arg `[:= k nil]` requires a lookupable target) plus `[:contains? k]`, combinators `:and`, `:or`, `:not`, 3-branch `:if`, path/collection ops `:at` (only operator taking a path vector), `:some`, `:every`, and custom `defmethod` / `EventMatcher` extensions. Devtools use `[event-type matcher]` clauses in `model.check/check` (`:possible-where`), and `(match/where event-type matcher)` predicates in `nav/to`, `nav/follow`, and `pavlov.test/scenario`.

## Choose your path

- Bare-bones API details or quick usage cues: start with docstrings.
- Principles and conceptual background: read the documentation resources. What is behavioral programming? Why is it used?
- Concrete examples: browse tests (see `references/access-test-examples.md`).

## Docstrings (fastest)

- Use `clojure.repl/doc` in the Clojure REPL on the core namespaces and functions first.

```clojure
(require '[clojure.repl :refer [doc source find-doc apropos]])

(doc 'tech.thomascothran.pavlov.bthread)
(doc 'tech.thomascothran.pavlov.bprogram)
(doc 'tech.thomascothran.pavlov.event.match)
(doc 'tech.thomascothran.pavlov.bthread/scenario)
(doc 'tech.thomascothran.pavlov.bthread/with-priority)
(doc 'tech.thomascothran.pavlov.bthread/shift-priority)
(doc 'tech.thomascothran.pavlov.bprogram/execute!)
(doc 'tech.thomascothran.pavlov.bprogram/make-program!)
```

## Documentation resources (background)

- Use `clojure.java.io` and `slurp` with `io/resource`.
- All docs live under `tech/thomascothran/pavlov-skills/doc/`.

```clojure
(require '[clojure.java.io :as io])

(slurp (io/resource "tech/thomascothran/pavlov-skills/doc/README.md"))
(slurp (io/resource "tech/thomascothran/pavlov-skills/doc/what-is-a-bthread.md"))
```

## Test examples (concrete)

- Once you have a path, read tests with `io/resource` + `slurp`.

```clojure
(require '[clojure.java.io :as io])

(slurp (io/resource "tech/thomascothran/pavlov/bthread_test.cljc"))
(slurp (io/resource "tech/thomascothran/pavlov/bprogram_test.cljc"))
(slurp (io/resource "tech/thomascothran/pavlov/bprogram/execute_test.cljc"))
(slurp (io/resource "tech/thomascothran/pavlov/bprogram/priority_test.cljc"))
(slurp (io/resource "tech/thomascothran/pavlov/event/match_test.cljc"))
(slurp (io/resource "tech/thomascothran/pavlov/bprogram/where_test.cljc"))
```

These files can be large, so search the strings for the functions you're looking for.

For more examples, use `references/access-test-examples.md` (resource path `./references/access-test-examples.md`) to list test sources on the classpath.
