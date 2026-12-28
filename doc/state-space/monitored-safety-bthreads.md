# Monitored Safety Bthreads

Created: December 28, 2026

## Question

Is `check` faster if the LTS is built without the safety bthreads, and they
are checked afterwards?

Yes. `{:safety-mode :monitored}` does this. It is opt-in, and
`:safety-bthreads` must be passive (no blocking, and no requests other than
`:invariant-violated` events). `check` throws if one is not.

## How it works

1. Build the LTS from `:bthreads` and `:environment-bthreads`.
2. For each safety bthread, together with any children it spawns, search the
   pairs of `[LTS node, monitor state]` breadth-first.

Monitors are searched one at a time, so their states add instead of
multiplying. A monitor's step depends only on its state and the event, so it
is memoized: a bthread runs once per distinct pair of those, not once per edge.

Violations, their shortest paths, and hot states come from the pairs.

## Results

Times are medians of three runs of `check` after warmup, OpenJDK 21, 4 cores.

**Synthetic**: 5 workers of 4 steps. Each monitor remembers which of two
workers moved last.

| Monitors | Composed nodes | Composed | Monitored nodes | Monitored | Speedup |
|---|---|---|---|---|---|
| 1 | 5,127 | 175 ms | 3,126 | 99 ms | 1.8x |
| 3 | 14,893 | 810 ms | 3,126 | 116 ms | 7.0x |
| 5 | 43,171 | 2,774 ms | 3,126 | 108 ms | 26x |

**Lassie**, all 42 checks: 5.7 s to 3.0 s (1.9x). The largest:

| Model | Composed nodes | Monitored nodes | Composed | Monitored | Speedup |
|---|---|---|---|---|---|
| jdbc query, member directory | 13,871 | 6,860 | 1,637 ms | 444 ms | 3.7x |
| earning, membership bridge | 6,667 | 4,465 | 890 ms | 355 ms | 2.5x |
| activity, membership bridge | 2,938 | 2,470 | 364 ms | 174 ms | 2.1x |
| activity | 7,686 | 7,639 | 852 ms | 616 ms | 1.4x |

Lassie's safety bthreads add few states. Most of its gain comes from not
stepping them on every edge. Checks that take under about 5 ms can get slower,
by less than 1 ms.

## Do the modes agree?

- Lassie's 42 checks: same verdicts.
- 202 mutants of Lassie's smaller models, each missing one bthread: same
  verdicts and same violation types. 28 had safety violations.
- 3,000 random programs (400 in the test suite): same verdicts, violation
  types, and shortest witness lengths.

Known differences are listed in the `model.check` namespace docs.

## Merged states in the default mode

Taking the safety bthreads out exposed a bug that the default mode has too.
The state key holds `b/state` and the bid of each bthread, but not what it
closed over. Here both `:child` bthreads are at the same step with the same
bid, so their states are merged, and only one `:x` is explored:

```clojure
(fn [{{:keys [x]} :event}]
  {:bid {:bthreads {:child (b/scenario [{:wait-on #{:go}}
                                        (fn [_] {:bid {:request #{{:type :out :x x}}}})])}}})
```

`check` then reports a reachable `:out` as impossible, and can miss a
violation. Lassie's adapters have this pattern. Their safety bthreads
happened to keep the merged states apart.

`:monitored` adds an instance key to the state key: the classes of the
bthread's functions and the values they captured (`model.check.instance-key`,
JVM only). `graph/->lts` takes it as `:instance-key`. The default mode, the
search navigator, and the explorer do not use it yet. With it, the default
mode still passes all of Lassie's checks.

## Next: scenario bthreads

Bthreads that wait for a positive scenario and then request a `:possible`
event only observe too, and in Lassie they add far more states than the safety
bthreads. LTS nodes, safety bthreads already removed:

| Model | With scenarios | Without |
|---|---|---|
| earning, membership bridge | 4,465 | 225 (20x fewer) |
| activity, membership bridge | 2,470 | 135 (18x fewer) |
| activity | 7,639 | 4,118 (1.9x fewer) |
| membership (four configurations) | 480-526 | 231-273 (2x fewer) |

They could run as monitors in the same way.
