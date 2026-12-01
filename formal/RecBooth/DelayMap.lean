/-!
# `DelayMap.kt`, transcribed

A line-by-line model of `app/src/main/java/app/booth/audio/DelayMap.kt` over the mathematical integers `Int`.
Kotlin uses `Long` for frames and `Int` for lags; see `README.md` ("Overflow") for why that is the same here.

Names follow the Kotlin, with these renamings (`from`, `end` are Lean keywords):
`fromFrame → fromF`, `lagFrames → lag`, `Placement.from → fromF`, `Placement.until → untilF`,
`Placement.end → endT`.
-/

namespace RecBooth

structure Segment where
  fromF : Int
  lag : Int
  deriving Repr, DecidableEq, Inhabited

structure Placement where
  start : Int
  fromF : Int
  untilF : Int
  deriving Repr, DecidableEq, Inhabited

/-- `Placement.length` -/
def Placement.length (p : Placement) : Int := p.untilF - p.fromF
/-- `Placement.end`: the timeline frame just after the piece. -/
def Placement.endT (p : Placement) : Int := p.start + p.length

namespace DelayMap

/-! ## `normalise`

Kotlin:
```
val out = ArrayList<Segment>()
for (s in segments) {
    if (out.isEmpty()) { out.add(Segment(0, s.lagFrames)); continue }
    val last = out[out.size - 1]
    if (s.fromFrame <= last.fromFrame || s.fromFrame >= frames) continue
    if (s.lagFrames == last.lagFrames) continue
    out.add(s)
}
```
One loop iteration is `normStep`; the loop is a left fold. -/
def normStep (frames : Int) (out : List Segment) (s : Segment) : List Segment :=
  match out.getLast? with
  | none => [⟨0, s.lag⟩]
  | some last =>
    if s.fromF ≤ last.fromF ∨ s.fromF ≥ frames then out
    else if s.lag = last.lag then out
    else out ++ [s]

def normalise (segments : List Segment) (frames : Int) : List Segment :=
  segments.foldl (normStep frames) []

/-! ## `wellFormed`

Kotlin checks `segments[0].fromFrame == 0` and, for every `i ≥ 1`, the pair `(segments[i-1], segments[i])`.
`chainOK frames prev rest` is that check over the pairs starting at `prev`. Note: like the Kotlin, the first
segment is not compared with `frames`. -/
def chainOK (frames : Int) : Segment → List Segment → Bool
  | _, [] => true
  | prev, t :: rest =>
    decide (prev.fromF < t.fromF) && decide (t.fromF < frames) && decide (prev.lag ≠ t.lag) && chainOK frames t rest

def wellFormed (segments : List Segment) (frames : Int) : Bool :=
  match segments with
  | [] => true
  | s :: rest => decide (s.fromF = 0) && chainOK frames s rest

/-! ## `lagAt`

Kotlin: `segments.lastOrNull { it.fromFrame <= frame }?.lagFrames ?: segments.firstOrNull()?.lagFrames ?: 0` -/
def lagAt (segments : List Segment) (frame : Int) : Int :=
  match (segments.filter (fun s => decide (s.fromF ≤ frame))).getLast? with
  | some s => s.lag
  | none =>
    match segments.head? with
    | some s => s.lag
    | none => 0

/-- `if (i + 1 < segments.size) segments[i + 1].fromFrame else frames`, given the segments after `i`. -/
def untilOf (frames : Int) : List Segment → Int
  | [] => frames
  | t :: _ => t.fromF

/-! ## `place`

Kotlin:
```
for ((i, s) in segments.withIndex()) {
    var from = s.fromFrame
    val until = if (i + 1 < segments.size) segments[i + 1].fromFrame else frames
    var start = nominalStart + from - s.lagFrames
    if (out.isNotEmpty()) {
        val prevEnd = out[out.size - 1].end
        if (start < prevEnd) { from += prevEnd - start; start = prevEnd }
    }
    if (start < 0) { from -= start; start = 0 }
    if (until - from > 0) out.add(Placement(start, from, until))
}
```
The loop is a fold whose state is the end of the last piece kept (`none` while `out` is empty); `go` is that fold,
written as structural recursion so that the remaining list gives `until`. -/
def place (segments : List Segment) (nominalStart frames : Int) : List Placement :=
  go none segments
where
  go : Option Int → List Segment → List Placement
  | _, [] => []
  | prevEnd, s :: rest =>
    let untl := untilOf frames rest
    let start0 := nominalStart + s.fromF - s.lag
    -- `if (out.isNotEmpty()) { ... if (start < prevEnd) { from += prevEnd - start; start = prevEnd } }`
    let from1 := match prevEnd with
      | some e => if start0 < e then s.fromF + (e - start0) else s.fromF
      | none => s.fromF
    let start1 := match prevEnd with
      | some e => if start0 < e then e else start0
      | none => start0
    -- `if (start < 0) { from -= start; start = 0 }`
    let from2 := if start1 < 0 then from1 - start1 else from1
    let start2 := if start1 < 0 then 0 else start1
    if untl - from2 > 0 then
      let p : Placement := ⟨start2, from2, untl⟩
      p :: go (some p.endT) rest
    else go prevEnd rest

/-- `timelineOf`: `placements.firstOrNull { frame >= it.from && frame < it.until }?.let { it.start + (frame - it.from) }` -/
def timelineOf (placements : List Placement) (frame : Int) : Option Int :=
  (placements.find? (fun p => decide (frame ≥ p.fromF ∧ frame < p.untilF))).map (fun p => p.start + (frame - p.fromF))

/-! ## Derived notions used in the statements (not in the Kotlin) -/

/-- Take frame `f` is kept: some piece contains it. -/
def Kept (ps : List Placement) (f : Int) : Prop := ∃ p ∈ ps, p.fromF ≤ f ∧ f < p.untilF

/-- The closed form of the time map: with `r` the timeline end of the last piece
kept so far (0 before the first) and σ = n₀ − λ, segment i keeps `[max(fᵢ, r − σ), fᵢ₊₁)` at `T(f) = f + σ`.
(Also written `max(fᵢ, E − σ, −σ)`; with `r = max E 0` these agree.) -/
def placeSpec (n0 frames : Int) : Int → List Segment → List Placement
  | _, [] => []
  | r, s :: rest =>
    let sh := n0 - s.lag
    let first := max s.fromF (r - sh)
    if first < untilOf frames rest then
      ⟨first + sh, first, untilOf frames rest⟩ :: placeSpec n0 frames (untilOf frames rest + sh) rest
    else placeSpec n0 frames r rest

/-- `normalise` written recursively (proved equal to the fold in `normalise_eq`). -/
def normGo (frames : Int) : Segment → List Segment → List Segment
  | _, [] => []
  | last, s :: rest =>
    if s.fromF ≤ last.fromF ∨ s.fromF ≥ frames ∨ s.lag = last.lag then normGo frames last rest
    else s :: normGo frames s rest

def normRec (frames : Int) : List Segment → List Segment
  | [] => []
  | s :: rest => ⟨0, s.lag⟩ :: normGo frames ⟨0, s.lag⟩ rest

end DelayMap
end RecBooth
