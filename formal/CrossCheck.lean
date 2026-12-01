import RecBooth
import Lean.Data.Json
/-!
`lake exe crosscheck [file]`: reads the cases that `DelayMapFormalTest.exportCrossCheckCases` wrote from Kotlin
(default `../app/build/formal/crosscheck.json`) and recomputes every answer with the Lean definitions:
`wellFormed`, `normalise`, `place` on the raw input, `place` on the normalised input, `lagAt` and `timelineOf` at
sampled frames. Exit code 1 on any difference.
-/
open Lean RecBooth DelayMap

def arr (j : Json) : Except String (Array Json) := j.getArr?

def intAt (a : Array Json) (i : Nat) : Except String Int :=
  match a[i]? with
  | some j => j.getInt?
  | none => throw s!"index {i} missing"

def segsOf (j : Json) : Except String (List Segment) := do
  let a ← arr j
  let xs ← a.toList.mapM fun e => do
    let p ← arr e
    pure (⟨← intAt p 0, ← intAt p 1⟩ : Segment)
  pure xs

def placementsOf (j : Json) : Except String (List Placement) := do
  let a ← arr j
  a.toList.mapM fun e => do
    let p ← arr e
    pure (⟨← intAt p 0, ← intAt p 1, ← intAt p 2⟩ : Placement)

structure Tally where
  cases : Nat := 0
  checks : Nat := 0
  bad : Array String := #[]

def checkCase (t : Tally) (idx : Nat) (c : Json) : Except String Tally := do
  let segs ← segsOf (← c.getObjVal? "segs")
  let n0 ← (← c.getObjVal? "n0").getInt?
  let F ← (← c.getObjVal? "F").getInt?
  let wfK ← (← c.getObjVal? "wf").getBool?
  let normK ← segsOf (← c.getObjVal? "norm")
  let placeRawK ← placementsOf (← c.getObjVal? "placeRaw")
  let placeK ← placementsOf (← c.getObjVal? "place")
  let lagK ← arr (← c.getObjVal? "lagAt")
  let tlK ← arr (← c.getObjVal? "timelineOf")
  let mut t := t
  let note (t : Tally) (ok : Bool) (what : String) : Tally :=
    let t := { t with checks := t.checks + 1 }
    if ok then t else { t with bad := t.bad.push s!"case {idx}: {what}" }
  let norm := normalise segs F
  t := note t (wellFormed segs F == wfK) "wellFormed"
  t := note t (norm == normK) s!"normalise: lean {repr norm}"
  t := note t (place segs n0 F == placeRawK) s!"place (raw input): lean {repr (place segs n0 F)}"
  let ps := place norm n0 F
  t := note t (ps == placeK) s!"place (normalised): lean {repr ps}"
  for e in lagK do
    let p ← arr e
    let f ← intAt p 0
    t := note t (lagAt segs f == (← intAt p 1)) s!"lagAt {f}"
  for e in tlK do
    let p ← arr e
    let f ← intAt p 0
    let k : Option Int ← match p[1]? with
      | some Json.null => pure none
      | some j => some <$> j.getInt?
      | none => throw "timelineOf entry"
    t := note t (timelineOf ps f == k) s!"timelineOf {f}: lean {repr (timelineOf ps f)}, kotlin {repr k}"
  return { t with cases := t.cases + 1 }

def main (args : List String) : IO UInt32 := do
  let path := args.headD "../app/build/formal/crosscheck.json"
  let text ← IO.FS.readFile path
  let j ← IO.ofExcept (Json.parse text)
  let cases ← IO.ofExcept (arr (← IO.ofExcept (j.getObjVal? "cases")))
  let mut t : Tally := {}
  let mut i := 0
  for c in cases do
    t ← IO.ofExcept (checkCase t i c)
    i := i + 1
  IO.println s!"{t.cases} cases, {t.checks} comparisons, {t.bad.size} differences between Kotlin and the Lean model"
  for b in t.bad.toList.take 10 do IO.println s!"  {b}"
  return (if t.bad.isEmpty && t.cases > 0 then 0 else 1)
