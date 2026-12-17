# ADR 011: Graph Sandbox (State-Continuation Model Checking)

**Status:** Proposed  
**Related:** [002_model-checking.md](./002_model-checking.md), [004_graph-representation.md](./004_graph-representation.md), [009_pavlov-io.md](./009_pavlov-io.md), [010_pavlov-explorer.md](./010_pavlov-explorer.md)  
**Note:** Authored iteratively with Gemini Carbon and Neon.

---

## 1. Problem Statement

Today, Pavlov's LTS builder ([graph.cljc](../../modules/pavlov-devtools/src/tech/thomascothran/pavlov/graph.cljc)) and model checker ([check.clj](../../modules/pavlov-devtools/src/tech/thomascothran/pavlov/model/check.clj)) always start exploration from scratch by calling `(state/init bthreads)` at `event = nil`.

That works well for **offline verification of static programs** whose behavior is fixed before execution. It does **not** serve situations where a running behavioral program has *already* progressed to a mid-run state `S` and we want to evaluate a candidate next event (such as an LLM-proposed plan that spawns new bthreads) **from right here**, before letting it affect the real world:

1. **Online agentic / LLM planning ([009_pavlov-io.md](./009_pavlov-io.md)):** A decision model or LLM returns schema-validated plan data mid-workflow. Schema validation proves the data is well-formed, but cannot prove that feeding that event to the live coordinator won't deadlock, violate safety invariants, or fail `:hot` liveness obligations given the *exact* states and active blocks of the currently running bthreads.
2. **Interactive "what-if" checks ([010_pavlov-explorer.md](./010_pavlov-explorer.md) / REPL):** Pausing at a mid-run position `N` and testing the full downstream consequences of submitting a candidate command/event without re-exploring the past from `:root`.

Workarounds on top of today's API fall short:
- **Replaying from `:root` with a trace-watching trigger bthread** is brittle and wasteful: multiple traces converge on the same state, synthesizing trace-matching triggers is awkward, and re-exploring past branches wastes work on history that is already fixed.
- **Submitting the candidate event directly to the live bprogram** risks real-world side effects and unrecoverable states before catching a flawed plan.

---

## 2. Kind of Problem We Are Solving (and Not Solving)

### In scope
**Speculative, side-effect-free behavioral verification of a candidate event starting from an existing mid-run `bp-state`.**

Specifically:
- Start from a live `bp-state` (or a reconstructed state from an explorer position / durable event log) where past history is already fixed.
- Attach only test-harness bthreads that do not run in production (`:environment-bthreads` replacing real IO, plus any unattached `:safety-bthreads`).
- Step `bp-state` with `:trigger-event`, exercising the **exact same coordinator and dynamic-spawning path** that production executes.
- Explore **only the future LTS cone** reachable from that point and return Pavlov's standard check results (`:safety-violations`, `:deadlocks`, `:livelocks`, `:liveness-violation`, `:missing-possible`, `:truncated`) so a planner or human can revise the candidate before any real-world effect occurs.

### Explicitly out of scope for this ADR
- **Out-of-band splicing of domain rule bthreads.** New domain behavior enters only through `:trigger-event` and real bthread spawning, preventing drift between what the sandbox verifies and what production can actually execute.
- **Offline incremental LTS caching across code edits** (frontier re-exploration from `:root`). Full offline re-checks are already fast for module-sized models; revisit separately if offline check latency becomes a bottleneck.
- **Precompiled static runtime shields without `pavlov-devtools`** (exporting a minimized finite automaton over projected events). Separate problem with separate trade-offs.
- **Real IO inside the sandbox.** Sandbox runs always substitute modeled `:environment-bthreads` for live IO subscribers.

---

## 3. Behavioral Specification (LSCs)

### Chart 1: Sandbox gate before live spawning

```lsc
lsc-alpha universal
  title Graph sandbox gate before live spawning
  instance live as "Live BProgram", sub as "Agent Subscriber", planner as "Planner / LLM", sandbox as "Graph Sandbox"
  var sub.sandboxPassed: bool
  activation on live ->> sub: planRequested
  sub ->> planner: requestPlan
  planner ->> sub: candidatePlan
  sub ->> sandbox: checkFromState
  sandbox ->> sub: checkResult
  if sub: sandboxPassed
    sub ->> live: planApproved
  else
    sub ->> planner: counterexampleFeedback
  end
```

[Open in the playground](https://thomascothran.github.io/lsc-mermaid/#z=VZDBbsIwDIbvPIXFeWz3HpDYgV2YVNEncFJTIkIS7LTj8Re3AYSUQ-T_s_3_9mI36NMZYQxuIhb0K4Dssif4YUxnEAy9iXcYMBMYOkUm8AUFSfgXXBgK74JkDLYKKLA-6Oe75TgwXtcfIKOZ67uBQoZuNGLZGeIiJY8hEM9yW_9fcDj8altdrtpip1sq67J1Qta5nxVqUYT6BkyMmgFtdhNmFwOUNxvbbLfa0Mwrj3QbSTL1hVV3KlYrDfAiqp0iPxw--23Z6PpykAo8-quTApzJXvYcr10ulBI1yGuEEkeS0Wc94GmpvkUp9ddoDbAY36XEcZpl8kJv1DOAjWPIxHTHa_K0J-oN2ou2hH61-gc)

**Reading:** Whenever `Live BProgram` emits `planRequested` to `Agent Subscriber`, the subscriber must request a plan from `Planner / LLM`, receive `candidatePlan`, and run `checkFromState` on `Graph Sandbox` to obtain `checkResult`; if `sandboxPassed` is true, the subscriber must submit `planApproved` to `Live BProgram`, otherwise it must send `counterexampleFeedback` back to `Planner / LLM` (and must not submit `planApproved`).

### Chart 2: Live state isolation and zero side effects

```lsc
lsc-alpha universal
  title Sandbox isolation and state restoration
  instance sub as "Agent Subscriber", live as "Live BProgram", sandbox as "Graph Sandbox", io as "Real IO"
  visible sandbox ->> io: sideEffect
  activation on sub ->> sandbox: checkFromState
  sandbox ->> live: snapshotState
  live ->> sandbox: bpStateSnapshot
  sandbox ->> sandbox: exploreFutureCone
  sandbox ->> live: restoreState
  sandbox ->> sub: checkResult
```

[Open in the playground](https://thomascothran.github.io/lsc-mermaid/#z=bZBBagMxDEX3cwox6-YCWQTa0pRCoSVzAtlRMqaObSR5yPErT2ZKWwJeGP2n_78dxW8wlhGhpjARC8YOQINGggHT0eUrBMkRNeQENgBRVAIm0czz1PiQbJo8gVQHKNA_nikpDNWJ5-CI-weIZj9r7-3y9Mn5zHgxQZaYpr0ylnENNi3keXwgjPD20VvUFCQ4K7dubXY7o7Yg4UgvpxN5NQi9hulW2U4r1bBlZQt-JP-153wZ2luM_23WeppdwiJj1pWY2_8xcWXWhgX85_KD0bXEzLSvWpmec7ofd_tOutfH2i-NDyQ1atd9Aw)

**Reading:** Whenever `Agent Subscriber` invokes `checkFromState` on `Graph Sandbox`, the sandbox must snapshot `Live BProgram`'s state, explore the future cone, restore `Live BProgram`'s state before returning `checkResult`, and must never trigger `sideEffect` on `Real IO` while active.

---

## 4. Proposed Solution

### Core Insight: Markovian State Continuation

A Pavlov `bp-state` together with each active bthread's saved state (`(b/state bt)`) completely determines all future transitions. It does not matter which prior trace brought the program to state `S`—converging traces produce identical futures.

Most of the required machinery already exists:
- [state.cljc](../../modules/pavlov/src/tech/thomascothran/pavlov/bprogram/state.cljc) already splices newly initialized bthreads into an existing `bp-state` via `initialize-spawned-bthreads`.
- [graph.cljc](../../modules/pavlov-devtools/src/tech/thomascothran/pavlov/graph.cljc) already snapshots and restores bthread state (`b/state` / `b/set-state`) across explored branches.

### API

```clojure
(sandbox/check-from-state
 {:bp-state             current-bp-state
  :trigger-event        {:type :agent/plan-approved :plan candidate-plan}
  :history              realized-events      ;; optional: linear event log to catch up unattached safety monitors
  :environment-bthreads env-standins         ;; stand-ins for external ports/IO
  :safety-bthreads      safety-monitors      ;; optional invariants not already running live
  :possible             #{:goal-reached}
  :check-deadlock?      true
  :max-nodes            2000})
```

### Execution Steps & Module Seams

1. **Attach test-harness bthreads (`modules/pavlov` — `bprogram.state`):**
   - Expose a small helper `state/add-bthreads [bp-state bthreads]` (reusing `initialize-spawned-bthreads`) used internally by the sandbox to attach `:environment-bthreads` and `:safety-bthreads` to the sandbox copy of `bp-state`.
   - If `:safety-bthreads` were not already running passively during live execution and `:history` is provided, fast-forward those safety bthreads linearly over `:history` (the single realized trace of the live run—no branching) before attaching them so history-dependent invariants have the right state at `S`.

2. **Step with `:trigger-event`:**
   - Step the sandbox `bp-state` with `:trigger-event` (e.g. `{:type :agent/plan-approved :plan candidate-plan}`).
   - The existing coordinator bthread—already parked in `bp-state`—wakes up, compiles `:plan` into bthreads, and spawns them via normal Pavlov dynamic spawning.
   - Events stay pure data (matching [009_pavlov-io.md](./009_pavlov-io.md)), and the sandbox verifies the exact same code path production will run when `:trigger-event` is submitted.

3. **Explore only the future cone (`modules/pavlov-devtools` — `graph.cljc` & `model.check`):**
   - Generalize `graph/->lts` (or add `graph/->lts-from-state [bp-state opts]`) so BFS begins from the stepped `bp-state` instead of calling `(state/init bthreads)`.
   - Run the existing `check` analyses (safety, deadlock, livelock, hot-state liveness, `:possible`, truncation) on the resulting future-cone LTS.

4. **Isolating live `BThread` instances:**
   - User-authored bthreads supply pure step functions `(fn [state event] -> [next-state bid])` to `b/step` (and `b/scenario` / `b/bids`), whose internal `reify proto/BThread` carrier in [bthread.cljc](../../modules/pavlov/src/tech/thomascothran/pavlov/bthread.cljc) holds the current value in a `volatile!` updated by `notify!` and `set-state`.
   - Because `graph.cljc` mutates those `BThread` instances in place while exploring branches and backtracks with `b/set-state`, the live program must be isolated during sandboxing:
     - **Option A (Pause-Snapshot-Restore — zero protocol changes):** Snapshot `(b/state bt)` for every active bthread while the live program is paused at its decision point, run the bounded sandbox check, and restore every bthread via `b/set-state` in a `finally` block. Works immediately with all existing bthreads.
     - **Option B (Clone `BThread` instances — concurrent isolation):** Add a `clone` operation on `BThread` (trivial for `b/step` because `f` is already pure and `@state` is immutable: instantiate a new `step` over the same `f` hydrated with `@state`), allowing sandboxes to run concurrently without pausing the live bprogram.

### Integration with `009_pavlov-io.md`
An LLM / decision-model handler produces schema-validated plan data (no OpenAI tool-call envelope required). The agent subscriber passes that pure data inside `:trigger-event` to `sandbox/check-from-state`. If any violation (or `:truncated true`) is returned, the subscriber feeds the structured counterexample path back to the planner for bounded revision; only on a clean check does it submit `:trigger-event` to the live bprogram.

---

## 5. Consequences, Risks & Open Questions

### Trade-offs & Risks
- **Environment fidelity:** The sandbox can only verify against outcomes modeled in `:environment-bthreads`. Unmodeled real-world failures can still occur at runtime; this pairs naturally with deriving `:environment-bthreads` from declared IO response schemas ([009_pavlov-io.md](./009_pavlov-io.md)).
- **Concrete runtime payloads:** A live `bp-state` carries real IDs and values rather than abstract model placeholders. Sandbox `:environment-bthreads` must answer dynamically from incoming request fields (e.g., echoing `:success-event-type` and request IDs, as Lassie's `model-check.state` already does).
- **Truncation safety:** A complex or looping candidate plan can hit `:max-nodes`. For automated agent gates, `:truncated true` should **fail closed** (reject or escalate to human approval).
- **Classpath boundary:** Online sandboxing requires `pavlov-devtools` in the orchestrating/agent process; pure domain modules and non-agent production runtimes remain completely free of `pavlov-devtools`.

### Open Questions for Sign-Off
1. **Isolation strategy:** Start with **Pause-Snapshot-Restore** (Option A, zero protocol changes) or add `clone` to `BThread` (Option B) from day one?
2. **Truncation policy:** Should `check-from-state` fail closed on `:truncated true` by default, or return `:truncated true` and let the caller decide?
3. **Namespace & controllability follow-up:** Put `check-from-state` in `tech.thomascothran.pavlov.model.sandbox` (or `model.check`), and keep Phase 1 to existing `check` properties with optional controllability (`some` on system / `every` on environment) layered on in a follow-up ADR?
