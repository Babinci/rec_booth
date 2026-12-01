import RecBooth.TimeMap
/-! # N1: `normalise` makes any list well-formed, and is idempotent -/
namespace RecBooth.DelayMap

theorem foldl_normStep (F : Int) : ∀ (xs out : List Segment) (last : Segment),
    xs.foldl (normStep F) (out ++ [last]) = out ++ last :: normGo F last xs := by
  intro xs
  induction xs with
  | nil => intro out last; simp [normGo]
  | cons s rest ih =>
    intro out last
    have hg : normGo F last (s :: rest) = if (s.fromF ≤ last.fromF ∨ s.fromF ≥ F ∨ s.lag = last.lag) then
        normGo F last rest else s :: normGo F s rest := rfl
    rw [hg]
    simp only [List.foldl_cons, normStep, List.getLast?_concat]
    by_cases h1 : s.fromF ≤ last.fromF ∨ s.fromF ≥ F
    · rw [ite_eq_left h1, ite_eq_left (by omega)]; exact ih out last
    · rw [ite_eq_right h1]
      by_cases h2 : s.lag = last.lag
      · rw [ite_eq_left h2, ite_eq_left (Or.inr (Or.inr h2))]; exact ih out last
      · rw [ite_eq_right h2, ite_eq_right (by omega), ih (out ++ [last]) s]; simp

/-- The Kotlin loop (a fold) equals the recursive form. -/
theorem normalise_eq (xs : List Segment) (F : Int) : normalise xs F = normRec F xs := by
  cases xs with
  | nil => rfl
  | cons s rest =>
    simp only [normalise, List.foldl_cons, normRec]
    have : normStep F [] s = [] ++ [⟨0, s.lag⟩] := rfl
    rw [this, foldl_normStep]; rfl

theorem normGo_chain (F : Int) : ∀ (xs : List Segment) (last : Segment), chainOK F last (normGo F last xs) = true := by
  intro xs
  induction xs with
  | nil => intro last; rfl
  | cons s rest ih =>
    intro last
    simp only [normGo]
    split
    · exact ih last
    · rename_i h; rw [chainOK_cons]; exact ⟨by omega, by omega, by omega, ih s⟩

/-- **N1a** `normalise` always returns a well-formed map (for any `F`). -/
theorem N1_normalise_wellFormed (xs : List Segment) (F : Int) : wellFormed (normalise xs F) F = true := by
  rw [normalise_eq]
  cases xs with
  | nil => rfl
  | cons s rest => simp only [normRec]; rw [wellFormed_cons]; exact ⟨rfl, normGo_chain F rest _⟩

theorem normGo_id (F : Int) : ∀ (xs : List Segment) (last : Segment), chainOK F last xs = true → normGo F last xs = xs := by
  intro xs
  induction xs with
  | nil => intro _ _; rfl
  | cons s rest ih =>
    intro last h
    have h' := chainOK_cons.1 h
    have hc : ¬ (s.fromF ≤ last.fromF ∨ s.fromF ≥ F ∨ s.lag = last.lag) := by omega
    simp only [normGo, hc, ite_false, ih s h'.2.2.2]

/-- `normalise` leaves a well-formed map as it is. -/
theorem normalise_of_wellFormed {xs : List Segment} {F : Int} (h : wellFormed xs F = true) : normalise xs F = xs := by
  rw [normalise_eq]
  cases xs with
  | nil => rfl
  | cons s rest =>
    have ⟨h0, hc⟩ := wellFormed_cons.1 h
    have hs : (⟨0, s.lag⟩ : Segment) = s := by cases s; simp_all
    simp only [normRec, hs, normGo_id F rest s hc]

/-- **N1b** `normalise` is idempotent. -/
theorem N1_normalise_idempotent (xs : List Segment) (F : Int) : normalise (normalise xs F) F = normalise xs F :=
  normalise_of_wellFormed (N1_normalise_wellFormed xs F)

theorem chainOK_mono {F F' : Int} (hF : F' ≤ F) : ∀ (xs : List Segment) (last : Segment),
    chainOK F' last xs = true → chainOK F last xs = true := by
  intro xs
  induction xs with
  | nil => intro _ _; rfl
  | cons t rest ih =>
    intro last h
    have h' := chainOK_cons.1 h
    exact chainOK_cons.2 ⟨h'.1, by omega, h'.2.2.1, ih t h'.2.2.2⟩

/-- A map well-formed for `F'` frames is well-formed for any `F ≥ F'`. The app normalises against
`n · DECIM` frames (the decimated length, `n = ⌊frames / 6⌋` at most) and places against the take's `frames`, so this
is what makes `place`'s precondition hold there. -/
theorem wellFormed_mono {segs : List Segment} {F F' : Int} (h : wellFormed segs F' = true) (hF : F' ≤ F) :
    wellFormed segs F = true := by
  cases segs with
  | nil => rfl
  | cons s rest =>
    have ⟨h0, hc⟩ := wellFormed_cons.1 h
    exact wellFormed_cons.2 ⟨h0, chainOK_mono hF rest s hc⟩

end RecBooth.DelayMap
