# formal/: the time map in Lean 4

A Lean 4 model of `app/src/main/java/app/booth/audio/DelayMap.kt`, with proofs of the time map's
invariants (the table under "Invariant → theorem"), and a proof that the Viterbi in `BleedAlign.bestPath` returns a
maximiser of its objective. There is no Mathlib or other dependency: plain Lean core, with `omega` for the arithmetic.
Everything here is symbolic or synthetic. No recording is read.

## Build

```sh
# once, if Lean is missing (user-local, no sudo): installs elan + the toolchain pinned in lean-toolchain
curl -sSfL https://raw.githubusercontent.com/leanprover/elan/master/elan-init.sh | sh -s -- -y --default-toolchain none --no-modify-path
export PATH="$HOME/.elan/bin:$PATH"

cd formal
lake build                      # checks every proof (toolchain leanprover/lean4:v4.36.0); about 5 s from clean
grep -rn "sorry\|admit\|axiom" RecBooth CrossCheck.lean   # prints nothing
```

Kotlin against Lean on the same inputs:

```sh
. tools/env.sh && ./gradlew testDebugUnitTest --tests 'app.booth.DelayMapFormalTest'   # writes app/build/formal/crosscheck.json
cd formal && lake exe crosscheck                       # recomputes every answer in Lean; exit 1 on any difference
```

`crosscheck.json` is generated, not committed: about 2.3 MB, seeded, the same every run.

## Files

| File | What |
|---|---|
| `RecBooth/DelayMap.lean` | The Kotlin transcribed line by line: `Segment`, `Placement`, `normalise` (a left fold of the loop body `normStep`), `wellFormed`, `lagAt`, `place` (a fold carrying the end of the last kept piece, `none` while nothing is kept), `timelineOf`. Also `placeSpec`, the doc's closed form, and `normRec`, a recursive form of `normalise`. |
| `RecBooth/TimeMap.lean` | The closed form, I1–I6, C1, the bounds. |
| `RecBooth/Normalise.lean` | N1, and `wellFormed_mono`. |
| `RecBooth/Viterbi.lean` | `bestPath` optimality. |
| `CrossCheck.lean` | `lake exe crosscheck`. |

Renamings (Lean keywords): `fromFrame → fromF`, `lagFrames → lag`, `Placement.from/until/end → fromF/untilF/endT`.

## Invariant → theorem

All of these are proved with no `sorry`. `#print axioms` shows only `propext`, `Classical.choice` and `Quot.sound`.
"wf" means `wellFormed segs F = true`. None of the theorems needs `F > 0`: they hold for every `F`.

| Invariant | Theorem | Statement (in short) | Kotlin mirror (`DelayMapFormalTest`) |
|---|---|---|---|
| closed form | `place_eq_spec` | `place segs n0 F = placeSpec n0 F 0 segs` for **every** input. Segment i keeps `[max(fᵢ, r − σᵢ), fᵢ₊₁)` at `f + σᵢ`, where σᵢ = n₀ − λᵢ and r is the end of the last kept piece (0 before the first). | `place_eq_spec` (30,000 raw inputs) |
| I1 | `I1_inBounds` | wf → every piece has `0 ≤ from < until ≤ F` and `0 ≤ start` | `I1_inBounds` |
| I2 | `I2_exact` | wf → `start = n0 + from − lagAt segs from`, and `lagAt` is constant on `[from, until)` | `I2_exact_and_I2_timelineOf` |
| I2 (frames) | `I2_timelineOf` | wf, f kept → `timelineOf ps f = some (n0 + f − lagAt segs f)` | same |
| I3 | `I3_sorted` (from `I34_pairwise`) | wf → `until_i ≤ from_{i+1}`; pairwise for all i < j | `I34_pairwise_I3_sorted_I4_noOverlap` |
| I4 | `I4_noOverlap` (from `I34_pairwise`) | wf → `start_i + (until_i − from_i) ≤ start_{i+1}`; pairwise for all i < j | same |
| I4 | `I4_strictMono` | wf, f < g both kept → `timelineOf f < timelineOf g` | `I4_strictMono` |
| I5 | `I5_minimalLoss` | wf, `segs = pre ++ s :: post`, `s.from ≤ f < until` → (f not kept ↔ `n0 + f − lagAt f < 0` ∨ ∃ piece p with `p.from < s.from` and `n0 + f − lagAt f < p.end`) | `I5_minimalLoss_and_segment_of_frame` |
| I5 (coverage) | `segment_of_frame` | a non-empty ordered map with first start ≤ f < F has a segment containing f | same |
| I5 as briefed | `I5_false_for_empty_map` | **false** for `segs = []` (see below) | `I5_false_for_empty_map` |
| I6 | `I6_continuity` | wf, f and f+1 in one piece → `timelineOf (f+1) = timelineOf f + 1` | `I6_continuity` |
| C1 | `C1_errorBound` | wf, f kept, `|lagAt f − d f| ≤ ε` → `|timelineOf f − (n0 + f − d f)| ≤ ε` | `C1_errorBound` |
| N1 | `N1_normalise_wellFormed` | `wellFormed (normalise xs F) F` for every list and every F | `N1_…` (30,000 raw lists; F ≤ 0 too) |
| N1 | `N1_normalise_idempotent` | `normalise (normalise xs F) F = normalise xs F` | same |
| N1 | `normalise_of_wellFormed` | wf → `normalise xs F = xs` | same |
| — | `normalise_eq` | the Kotlin fold equals the recursive form | (internal) |
| overflow | `place_bounds` | wf, `n0 < B`, `F < B`, every `lag > −B` → `0 ≤ start < end < 3B` | `place_bounds` |
| app precondition | `wellFormed_mono` | wf for F′ and F′ ≤ F → wf for F | — |
| Viterbi | `bestPath_optimal`, `bestPath_maximises_objective` | the path is one candidate per window, and no such path has a larger `Σ rel − Σ switch cost − pen(first)` | `BestPathTest` (brute force, real `bestPath`) |

The `|·|` statements are written in Lean as two inequalities, because core Lean has no `|·|` on `Int`.

## Overflow

Kotlin computes in `Long` (frames) and `Int` (lags). The model uses unbounded `Int`. The two agree whenever no
intermediate value leaves `Long`. With `|n0|, F < 2^40` (20 minutes at 48 kHz is 5.76e7 ≈ 2^26 frames) and
`|lag| < 2^31` (it is a Kotlin `Int`):

- `start0 = n0 + from − lag`: below 2^40 + 2^40 + 2^31 < 2^42.
- `prevEnd` is the end of a kept piece, `n0 + until − lag` (`I2_exact`). By `place_bounds` it lies in `[0, 3·2^40)`.
- `from + (prevEnd − start0)` and `from − start0`: below 2^40 + 2^42 + 2^42 < 2^44.

So every value stays below 2^44, far inside `Long`. This is argued here, not proved: the model does not represent
machine integers. The cross-check exercises lags at `Int.MIN_VALUE` and `Int.MAX_VALUE` with `|n0|`, F up to 2^40,
and finds no difference.

## Findings

1. **No divergence** between the Lean `place` / `normalise` / `wellFormed` / `lagAt` / `timelineOf` and the Kotlin:
   2,700 cases, 98,558 comparisons, 0 differences. This includes raw, non-well-formed inputs. To check that the
   cross-check can fail, `if (start < prevEnd)` in `DelayMap.kt` was temporarily changed to `if (start < prevEnd - 1)`.
   That gave 16 differences, and 5 of the property tests failed. The change was then reverted.
2. **I5, as written in the brief, is false for the empty map.** Counterexample: `segs = []`, `n0 = 0`, `F = 1`,
   `f = 0`. Nothing is kept, but `n0 + f − lagAt f = 0` is not `< 0`, and there are no earlier pieces. Corrected
   statement (`I5_minimalLoss`): f lies in some segment's stretch `[s.from, until)`. Every frame of a non-empty
   well-formed map does (`segment_of_frame`). The statement also needs `0 ≤ f < F`; for frames outside the take,
   "not kept" holds trivially. In the app this cannot bite: `BleedAlign` returns at least one segment whenever
   `heard`, and `Studio` calls `place` only then.
3. **`place` relies on its precondition.** On input that is not well-formed, the closed form still holds, but I1
   does not. For example, `place [(0,0),(5,0)] 0 3 = [(0,0,5)]` has `until > F`, and
   `place [(−5,0)] 100 10 = [(95,−5,10)]` has `from < 0`. The app normalises in `BleedAlign` against `n·6` frames,
   where n is the decimated length (at most ⌊frames/6⌋), then places against the take's frames. `wellFormed_mono`
   covers that, provided the aligner reads the same WAV whose `frames` Studio uses. That was checked by reading
   `TakeAligner`/`Studio`, not proved.
4. **The brief's `wellFormed` vs the Kotlin.** The brief says "all < F". The Kotlin does not compare the first segment
   (from = 0) with F, so `wellFormed [(0,7)] 0 = true`. The model follows the Kotlin. This only matters for F ≤ 0.
   All theorems hold for every F.

## What is not proved

- **The correlation estimator** (levelling, SCOT-weighted correlation, PNR, stretches, jump location, dropouts) is
  floating point. Its accuracy claim, |d̂ − d| ≤ 10 ms under A1–A7, is empirical. `BleedAlignTest` tests it against
  the `BtSim` simulator, and it stays that way. C1 says only that the placement adds no error to the estimate's.
- **The Viterbi** is proved for exact (integer) scores and any transition cost and prior penalty, so in particular
  for 0.6 / 3 ms / 0.15 per second. Kotlin uses `Double`. `BestPathTest` checks the real `bestPath`, through
  reflection with no change to the app, against brute force on 20,000 small instances, to 1e-9.
- **Machine integers**: argued above, not modelled.
