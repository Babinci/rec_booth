import RecBooth.DelayMap
namespace RecBooth.DelayMap

def reachOf : Option Int → Int
  | none => 0
  | some e => max e 0

theorem go_eq_spec (n0 F : Int) :
    ∀ (segs : List Segment) (prev : Option Int),
      place.go n0 F prev segs = placeSpec n0 F (reachOf prev) segs := by
  intro segs
  induction segs with
  | nil => intro prev; simp [place.go, placeSpec]
  | cons s rest ih =>
    intro prev
    have key : ∀ r : Int, place.go n0 F (some r) rest = placeSpec n0 F (max r 0) rest := fun r => ih (some r)
    have key0 : place.go n0 F none rest = placeSpec n0 F 0 rest := ih none
    cases prev with
    | none =>
      show place.go n0 F none (s :: rest) = placeSpec n0 F 0 (s :: rest)
      simp only [place.go, placeSpec, Placement.endT, Placement.length, key, key0, Int.max_def]
      repeat' split
      all_goals first
        | omega
        | rfl
        | (refine congr (congrArg List.cons ?_) (congrArg (fun r => placeSpec n0 F r rest) ?_)
           · simp only [Placement.mk.injEq, and_true]; omega
           · omega)
    | some e =>
      show place.go n0 F (some e) (s :: rest) = placeSpec n0 F (max e 0) (s :: rest)
      simp only [place.go, placeSpec, Placement.endT, Placement.length, key, Int.max_def]
      repeat' split
      all_goals first
        | omega
        | rfl
        | (refine congr (congrArg List.cons ?_) (congrArg (fun r => placeSpec n0 F r rest) ?_)
           · simp only [Placement.mk.injEq, and_true]; omega
           · omega)

/-- `place` is the closed form of the doc, started with reach 0 (for every input). -/
theorem place_eq_spec (segs : List Segment) (n0 F : Int) : place segs n0 F = placeSpec n0 F 0 segs := by
  simpa [place, reachOf] using go_eq_spec n0 F segs none

theorem placeSpec_cons {n0 F r : Int} {s : Segment} {rest : List Segment} :
    placeSpec n0 F r (s :: rest) =
      if max s.fromF (r - (n0 - s.lag)) < untilOf F rest then
        ⟨max s.fromF (r - (n0 - s.lag)) + (n0 - s.lag), max s.fromF (r - (n0 - s.lag)), untilOf F rest⟩ ::
          placeSpec n0 F (untilOf F rest + (n0 - s.lag)) rest
      else placeSpec n0 F r rest := rfl

theorem untilOf_nil {F : Int} : untilOf F ([] : List Segment) = F := rfl
theorem untilOf_cons {F : Int} {t : Segment} {rest : List Segment} : untilOf F (t :: rest) = t.fromF := rfl

/-! ## Lists of segments in order -/

theorem chainOK_cons {F : Int} {p t : Segment} {rest : List Segment} :
    chainOK F p (t :: rest) = true ↔ p.fromF < t.fromF ∧ t.fromF < F ∧ p.lag ≠ t.lag ∧ chainOK F t rest = true := by
  simp [chainOK, and_assoc]

theorem wellFormed_cons {F : Int} {s : Segment} {rest : List Segment} :
    wellFormed (s :: rest) F = true ↔ s.fromF = 0 ∧ chainOK F s rest = true := by
  simp [wellFormed]

theorem chain_lt {F : Int} : ∀ (rest : List Segment) (p : Segment), chainOK F p rest = true →
    ∀ x ∈ rest, p.fromF < x.fromF ∧ x.fromF < F := by
  intro rest
  induction rest with
  | nil => intro p _ x hx; simp at hx
  | cons t rest ih =>
    intro p h x hx
    rw [chainOK_cons] at h
    rcases List.mem_cons.1 hx with rfl | hx
    · exact ⟨h.1, h.2.1⟩
    · have := ih t h.2.2.2 x hx; omega

theorem untilOf_le {F : Int} {s : Segment} {rest : List Segment} (h : chainOK F s rest = true) :
    untilOf F rest ≤ F := by
  cases rest with
  | nil => simp [untilOf]
  | cons t rest => rw [chainOK_cons] at h; simp [untilOf]; omega

/-- Head-first well-ordered list (the tail of a well-formed map is one, without `from = 0`). -/
def OkList (F : Int) : List Segment → Prop
  | [] => True
  | x :: xs => chainOK F x xs = true

/-! ## Facts about every piece of the closed form -/

theorem spec_mem (n0 F : Int) : ∀ (rest : List Segment) (s : Segment) (r : Int) (p : Placement),
    chainOK F s rest = true → p ∈ placeSpec n0 F r (s :: rest) →
    s.fromF ≤ p.fromF ∧ r ≤ p.start ∧ p.fromF < p.untilF ∧ p.untilF ≤ F := by
  intro rest
  induction rest with
  | nil =>
    intro s r p _ hp
    rw [placeSpec_cons] at hp
    have hu : untilOf F ([] : List Segment) = F := rfl
    split at hp
    · simp [placeSpec] at hp; subst hp; simp only [Int.max_def]; split <;> omega
    · simp [placeSpec] at hp
  | cons t rest ih =>
    intro s r p h hp
    have h' := (chainOK_cons.1 h)
    rw [placeSpec_cons] at hp
    have hu : untilOf F (t :: rest) = t.fromF := rfl
    split at hp
    · rcases List.mem_cons.1 hp with rfl | hp
      · simp only [Int.max_def]; split <;> omega
      · have := ih t _ p h'.2.2.2 hp; simp only [Int.max_def] at *; split at * <;> omega
    · have := ih t r p h'.2.2.2 hp; omega

/-! ## `lagAt` on an ordered list -/

theorem lagAt_single (s : Segment) (f : Int) : lagAt [s] f = s.lag := by
  unfold lagAt; by_cases h : s.fromF ≤ f <;> simp [h]

theorem lagAt_cons_cons {s t : Segment} {rest : List Segment} {f : Int}
    (h : ∀ x ∈ t :: rest, t.fromF ≤ x.fromF) :
    lagAt (s :: t :: rest) f = if f < t.fromF then s.lag else lagAt (t :: rest) f := by
  by_cases hf : f < t.fromF
  · simp only [hf, ↓reduceIte]
    have hnil : (t :: rest).filter (fun x => decide (x.fromF ≤ f)) = [] := by
      rw [List.filter_eq_nil_iff]; intro x hx; have := h x hx; simp; omega
    unfold lagAt
    rw [List.filter_cons, hnil]
    by_cases hs : s.fromF ≤ f <;> simp [hs]
  · simp only [hf, ↓reduceIte]
    have ht : t.fromF ≤ f := by omega
    unfold lagAt
    rw [List.filter_cons, List.filter_cons]
    by_cases hs : s.fromF ≤ f <;> simp [hs, ht, List.getLast?_cons_cons] <;>
      (cases hx : (t :: List.filter (fun s => decide (s.fromF ≤ f)) rest).getLast? <;> simp_all)

theorem chain_head_le {F : Int} {t : Segment} {rest : List Segment} (h : chainOK F t rest = true) :
    ∀ x ∈ t :: rest, t.fromF ≤ x.fromF := by
  intro x hx
  rcases List.mem_cons.1 hx with rfl | hx
  · exact Int.le_refl _
  · have := chain_lt rest t h x hx; omega

/-- In segment `s`'s own stretch the lag in force is `s.lag`. -/
theorem lagAt_head {F : Int} {s : Segment} {rest : List Segment} {f : Int}
    (h : chainOK F s rest = true) (hf : f < untilOf F rest) : lagAt (s :: rest) f = s.lag := by
  cases rest with
  | nil => exact lagAt_single s f
  | cons t rest =>
    have h' := chainOK_cons.1 h
    rw [lagAt_cons_cons (chain_head_le h'.2.2.2)]
    simp only [untilOf] at hf; simp [hf]

theorem lagAt_tail {F : Int} {s t : Segment} {rest : List Segment} {f : Int}
    (h : chainOK F s (t :: rest) = true) (hf : t.fromF ≤ f) : lagAt (s :: t :: rest) f = lagAt (t :: rest) f := by
  have h' := chainOK_cons.1 h
  rw [lagAt_cons_cons (chain_head_le h'.2.2.2)]
  have : ¬ f < t.fromF := by omega
  simp [this]

/-- The lag in force anywhere in segment `s`'s stretch `[s.from, until)` is `s.lag`. -/
theorem lagAt_decomp {F : Int} (s : Segment) (post : List Segment) (f : Int)
    (hf : s.fromF ≤ f) (hf' : f < untilOf F post) :
    ∀ (pre L : List Segment), L = pre ++ s :: post → OkList F L → lagAt L f = s.lag := by
  intro pre
  induction pre with
  | nil => intro L hL hok; subst hL; exact lagAt_head hok hf'
  | cons q pre ih =>
    intro L hL hok
    subst hL
    cases hX : pre ++ s :: post with
    | nil => simp at hX
    | cons t X =>
      simp only [List.cons_append, hX, OkList] at hok ⊢
      have hst : t.fromF ≤ s.fromF := by
        have hs : s ∈ t :: X := by rw [← hX]; simp
        exact chain_head_le (chainOK_cons.1 hok).2.2.2 s hs
      rw [lagAt_tail hok (by omega)]
      exact ih (t :: X) hX.symm (chainOK_cons.1 hok).2.2.2

/-! ## I2 on the closed form -/

theorem spec_exact (n0 F : Int) : ∀ (rest : List Segment) (s : Segment) (r : Int) (p : Placement),
    chainOK F s rest = true → p ∈ placeSpec n0 F r (s :: rest) →
    p.start = n0 + p.fromF - lagAt (s :: rest) p.fromF ∧
    ∀ f, p.fromF ≤ f → f < p.untilF → lagAt (s :: rest) f = lagAt (s :: rest) p.fromF := by
  intro rest
  induction rest with
  | nil =>
    intro s r p _ hp
    have hu : untilOf F ([] : List Segment) = F := rfl
    rw [placeSpec_cons] at hp
    split at hp
    · simp [placeSpec] at hp; subst hp; simp only [lagAt_single]; constructor
      · omega
      · intros; trivial
    · simp [placeSpec] at hp
  | cons t rest ih =>
    intro s r p h hp
    have h' := chainOK_cons.1 h
    have hT := chain_head_le h'.2.2.2
    rw [placeSpec_cons] at hp
    have hu : untilOf F (t :: rest) = t.fromF := rfl
    split at hp
    · rcases List.mem_cons.1 hp with rfl | hp
      · simp only
        have hl : ∀ f, f < t.fromF → lagAt (s :: t :: rest) f = s.lag := by
          intro f hf; rw [lagAt_cons_cons hT]; simp [hf]
        refine ⟨?_, ?_⟩
        · rw [hl _ (by omega)]; omega
        · intro f _ hf; rw [hl _ hf, hl _ (by omega)]
      · have hm := spec_mem n0 F rest t _ p h'.2.2.2 hp
        have ⟨e1, e2⟩ := ih t _ p h'.2.2.2 hp
        refine ⟨?_, ?_⟩
        · rw [lagAt_tail h (by omega)]; exact e1
        · intro f h1 h2; rw [lagAt_tail h (by omega), lagAt_tail h (by omega)]; exact e2 f h1 h2
    · have hm := spec_mem n0 F rest t _ p h'.2.2.2 hp
      have ⟨e1, e2⟩ := ih t _ p h'.2.2.2 hp
      refine ⟨?_, ?_⟩
      · rw [lagAt_tail h (by omega)]; exact e1
      · intro f h1 h2; rw [lagAt_tail h (by omega), lagAt_tail h (by omega)]; exact e2 f h1 h2

/-! ## I3, I4 on the closed form: pieces in file order and in timeline order, pairwise -/

/-- Piece `p` comes before piece `q` in the file and on the timeline. -/
def Before (p q : Placement) : Prop := p.untilF ≤ q.fromF ∧ p.endT ≤ q.start

theorem spec_pairwise (n0 F : Int) : ∀ (rest : List Segment) (s : Segment) (r : Int),
    chainOK F s rest = true → (placeSpec n0 F r (s :: rest)).Pairwise Before := by
  intro rest
  induction rest with
  | nil =>
    have hu : untilOf F ([] : List Segment) = F := rfl
    intro s r _
    rw [placeSpec_cons]
    split <;> simp [placeSpec]
  | cons t rest ih =>
    intro s r h
    have h' := chainOK_cons.1 h
    rw [placeSpec_cons]
    have hu : untilOf F (t :: rest) = t.fromF := rfl
    split
    · refine List.pairwise_cons.2 ⟨?_, ih t _ h'.2.2.2⟩
      intro q hq
      have := spec_mem n0 F rest t _ q h'.2.2.2 hq
      simp only [Before, Placement.endT, Placement.length]; omega
    · exact ih t r h'.2.2.2

/-! ## The invariants for `place` on a well-formed map -/

section Main
variable {segs : List Segment} {n0 F : Int}

/-- **I1** every piece is a non-empty range of the file, at a timeline position ≥ 0. -/
theorem I1_inBounds (hwf : wellFormed segs F = true) :
    ∀ p ∈ place segs n0 F, 0 ≤ p.fromF ∧ p.fromF < p.untilF ∧ p.untilF ≤ F ∧ 0 ≤ p.start := by
  intro p hp
  rw [place_eq_spec] at hp
  cases segs with
  | nil => simp [placeSpec] at hp
  | cons s rest =>
    have ⟨h0, hc⟩ := wellFormed_cons.1 hwf
    have := spec_mem n0 F rest s 0 p hc hp; omega

/-- **I2** every piece starts exactly where its first frame's lag puts it, and one lag is in force over it. -/
theorem I2_exact (hwf : wellFormed segs F = true) :
    ∀ p ∈ place segs n0 F, p.start = n0 + p.fromF - lagAt segs p.fromF ∧
      ∀ f, p.fromF ≤ f → f < p.untilF → lagAt segs f = lagAt segs p.fromF := by
  intro p hp
  rw [place_eq_spec] at hp
  cases segs with
  | nil => simp [placeSpec] at hp
  | cons s rest => exact spec_exact n0 F rest s 0 p (wellFormed_cons.1 hwf).2 hp

/-- **I3 + I4** (pairwise form) for any two pieces in list order, the first ends in the file no later than the
second starts (`until ≤ from`), and ends on the timeline no later than the second starts (`end ≤ start`). -/
theorem I34_pairwise (hwf : wellFormed segs F = true) : (place segs n0 F).Pairwise Before := by
  rw [place_eq_spec]
  cases segs with
  | nil => simp [placeSpec]
  | cons s rest => exact spec_pairwise n0 F rest s 0 (wellFormed_cons.1 hwf).2

/-- **I3** in the indexed form of the brief: `until_i ≤ from_{i+1}`. -/
theorem I3_sorted (hwf : wellFormed segs F = true) (i : Nat) (h : i + 1 < (place segs n0 F).length) :
    ((place segs n0 F)[i]).untilF ≤ ((place segs n0 F)[i + 1]).fromF :=
  (List.pairwise_iff_getElem.1 (I34_pairwise hwf) i (i + 1) (by omega) h (by omega)).1

/-- **I4** in the indexed form of the brief: `start_i + (until_i − from_i) ≤ start_{i+1}`. -/
theorem I4_noOverlap (hwf : wellFormed segs F = true) (i : Nat) (h : i + 1 < (place segs n0 F).length) :
    ((place segs n0 F)[i]).start + (((place segs n0 F)[i]).untilF - ((place segs n0 F)[i]).fromF)
      ≤ ((place segs n0 F)[i + 1]).start :=
  (List.pairwise_iff_getElem.1 (I34_pairwise hwf) i (i + 1) (by omega) h (by omega)).2

end Main

/-! ## `timelineOf` -/

theorem kept_cons {p : Placement} {ps : List Placement} {f : Int} :
    Kept (p :: ps) f ↔ (p.fromF ≤ f ∧ f < p.untilF) ∨ Kept ps f := by
  simp [Kept]

theorem timelineOf_eq_none_iff (ps : List Placement) (f : Int) : timelineOf ps f = none ↔ ¬ Kept ps f := by
  simp [timelineOf, Kept, List.find?_eq_none]

theorem timelineOf_of_mem : ∀ (ps : List Placement), ps.Pairwise (fun p q => p.untilF ≤ q.fromF) →
    ∀ p ∈ ps, ∀ f, p.fromF ≤ f → f < p.untilF → timelineOf ps f = some (p.start + (f - p.fromF)) := by
  intro ps
  induction ps with
  | nil => intro _ p hp; simp at hp
  | cons q qs ih =>
    intro hpw p hp f h1 h2
    have ⟨hq, hqs⟩ := List.pairwise_cons.1 hpw
    rcases List.mem_cons.1 hp with rfl | hp
    · simp [timelineOf, h1, h2]
    · have hqp := hq p hp
      have := ih hqs p hp f h1 h2
      simp only [timelineOf] at this ⊢
      rw [List.find?_cons]
      have : ¬ (f ≥ q.fromF ∧ f < q.untilF) := by omega
      simp only [this, decide_false]
      assumption

theorem pairwise_trichotomy {R : Placement → Placement → Prop} : ∀ (ps : List Placement), ps.Pairwise R →
    ∀ p ∈ ps, ∀ q ∈ ps, p = q ∨ R p q ∨ R q p := by
  intro ps
  induction ps with
  | nil => intro _ p hp; simp at hp
  | cons x xs ih =>
    intro h p hp q hq
    have ⟨hx, hxs⟩ := List.pairwise_cons.1 h
    rcases List.mem_cons.1 hp with rfl | hp' <;> rcases List.mem_cons.1 hq with rfl | hq'
    · exact Or.inl rfl
    · exact Or.inr (Or.inl (hx q hq'))
    · exact Or.inr (Or.inr (hx p hp'))
    · exact ih hxs p hp' q hq'

section Main2
variable {segs : List Segment} {n0 F : Int}

/-- **I2 for frames**: every kept frame `f` is placed at exactly `n₀ + f − lagAt f`. -/
theorem I2_timelineOf (hwf : wellFormed segs F = true) {f : Int} (hk : Kept (place segs n0 F) f) :
    timelineOf (place segs n0 F) f = some (n0 + f - lagAt segs f) := by
  obtain ⟨p, hp, h1, h2⟩ := hk
  have hpw := (I34_pairwise (n0 := n0) hwf).imp (fun h => h.1)
  rw [timelineOf_of_mem _ hpw p hp f h1 h2]
  have ⟨e1, e2⟩ := I2_exact hwf p hp
  rw [e2 f h1 h2]; congr 1; omega

/-- **I4** `timelineOf` is strictly increasing on kept frames. -/
theorem I4_strictMono (hwf : wellFormed segs F = true) {f g : Int} (hf : Kept (place segs n0 F) f)
    (hg : Kept (place segs n0 F) g) (hfg : f < g) :
    ∃ a b, timelineOf (place segs n0 F) f = some a ∧ timelineOf (place segs n0 F) g = some b ∧ a < b := by
  obtain ⟨p, hp, hp1, hp2⟩ := hf
  obtain ⟨q, hq, hq1, hq2⟩ := hg
  have hpw := I34_pairwise (n0 := n0) hwf
  have hpw' := hpw.imp (fun h => h.1)
  refine ⟨_, _, timelineOf_of_mem _ hpw' p hp f hp1 hp2, timelineOf_of_mem _ hpw' q hq g hq1 hq2, ?_⟩
  rcases pairwise_trichotomy _ hpw p hp q hq with rfl | h | h
  · omega
  · simp only [Before, Placement.endT, Placement.length] at h; omega
  · simp only [Before] at h; omega

/-- **I6** inside a piece, the next frame is the next timeline frame. -/
theorem I6_continuity (hwf : wellFormed segs F = true) {p : Placement} (hp : p ∈ place segs n0 F) {f : Int}
    (h1 : p.fromF ≤ f) (h2 : f + 1 < p.untilF) :
    timelineOf (place segs n0 F) (f + 1) = (timelineOf (place segs n0 F) f).map (· + 1) := by
  have hpw' := (I34_pairwise (n0 := n0) hwf).imp (fun h => h.1)
  rw [timelineOf_of_mem _ hpw' p hp f h1 (by omega), timelineOf_of_mem _ hpw' p hp (f + 1) (by omega) h2]
  simp; omega

/-- **C1** (from I2) if the estimated lag is within ε of the true delay `d f` at a kept frame, the frame is within ε
of where it was performed, `T*(f) = n₀ + f − d f`. Written without `|·|`: two inequalities each way. -/
theorem C1_errorBound (hwf : wellFormed segs F = true) (d : Int → Int) (ε : Int) {f : Int}
    (hk : Kept (place segs n0 F) f) (hε : lagAt segs f - d f ≤ ε ∧ d f - lagAt segs f ≤ ε) :
    ∃ t, timelineOf (place segs n0 F) f = some t ∧ t - (n0 + f - d f) ≤ ε ∧ (n0 + f - d f) - t ≤ ε :=
  ⟨_, I2_timelineOf hwf hk, by omega, by omega⟩

/-- The output stays as large as its inputs: every piece lies in `[0, n₀ + F − minLag]`; with `|n₀|, F, |lag| < B`
every value is below `3B` (see README, "Overflow"). -/
theorem place_bounds (hwf : wellFormed segs F = true) (B : Int) (hn : n0 < B) (hF : F < B)
    (hl : ∀ s ∈ segs, -B < s.lag) :
    ∀ p ∈ place segs n0 F, 0 ≤ p.start ∧ p.start < p.endT ∧ p.endT < 3 * B ∧ 0 ≤ p.fromF ∧ p.untilF ≤ F := by
  intro p hp
  have h1 := I1_inBounds hwf p hp
  have ⟨e1, _⟩ := I2_exact hwf p hp
  -- the lag at p.from is the lag of some segment
  have hlag : -B < lagAt segs p.fromF := by
    unfold lagAt
    split
    · rename_i s hs; exact hl s (List.mem_filter.1 (List.mem_of_getLast? hs)).1
    · split
      · rename_i s hs; exact hl s (List.mem_of_mem_head? hs)
      · omega
  simp only [Placement.endT, Placement.length]; omega

end Main2

/-! ## I5 minimal loss -/

theorem spec_I5 (n0 F : Int) (s : Segment) (post : List Segment) (f : Int)
    (hf : s.fromF ≤ f) (hf' : f < untilOf F post) :
    ∀ (pre L : List Segment) (r : Int), L = pre ++ s :: post → OkList F L →
      (¬ Kept (placeSpec n0 F r L) f ↔
        (n0 + f - s.lag < r ∨ ∃ p ∈ placeSpec n0 F r L, p.fromF < s.fromF ∧ n0 + f - s.lag < p.endT)) := by
  intro pre
  induction pre with
  | nil =>
    intro L r hL hok
    subst hL
    simp only [List.nil_append, OkList] at hok ⊢
    -- no piece of the later segments reaches back to `f` or before `s.from`
    have later : ∀ r', ∀ q ∈ placeSpec n0 F r' post, untilOf F post ≤ q.fromF ∧ s.fromF < q.fromF := by
      intro r' q hq
      cases post with
      | nil => simp [placeSpec] at hq
      | cons t post =>
        have h' := chainOK_cons.1 hok
        have := spec_mem n0 F post t r' q h'.2.2.2 hq
        simp only [untilOf]; omega
    rw [placeSpec_cons]
    split
    · rename_i hkeep
      rw [kept_cons]
      constructor
      · intro hn
        refine Or.inl ?_
        simp only [Int.max_def] at hn hkeep ⊢
        split at hn <;> split at hkeep <;> (try omega)
        all_goals (rcases Int.lt_or_le (n0 + f - s.lag) r with h | h; exact h; exfalso; apply hn; left; omega)
      · intro h hk
        rcases h with h | ⟨q, hq, hq1, _⟩
        · rcases hk with ⟨hk1, _⟩ | ⟨q, hq, hq1, hq2⟩
          · simp only [Int.max_def] at hk1; split at hk1 <;> omega
          · have := later _ q hq; omega
        · rcases List.mem_cons.1 hq with rfl | hq
          · simp only [Int.max_def] at hq1; split at hq1 <;> omega
          · have := later _ q hq; omega
    · rename_i hdrop
      constructor
      · intro _; left; simp only [Int.max_def] at hdrop; split at hdrop <;> omega
      · intro _ ⟨q, hq, hq1, hq2⟩; have := later _ q hq; omega
  | cons q pre ih =>
    intro L r hL hok
    subst hL
    cases hX : pre ++ s :: post with
    | nil => simp at hX
    | cons t X =>
      simp only [List.cons_append, hX, OkList] at hok ⊢
      have h' := chainOK_cons.1 hok
      have hst : t.fromF ≤ s.fromF := by
        have hs : s ∈ t :: X := by rw [← hX]; simp
        exact chain_head_le h'.2.2.2 s hs
      have ih' := fun r => ih (t :: X) r hX.symm h'.2.2.2
      rw [placeSpec_cons]
      have hu : untilOf F (t :: X) = t.fromF := rfl
      split
      · rename_i hkeep
        have e := ih' (untilOf F (t :: X) + (n0 - q.lag))
        rw [kept_cons]
        simp only [Placement.endT, Placement.length, hu] at e hkeep ⊢
        constructor
        · intro h
          rcases e.1 (fun hk => h (Or.inr hk)) with h1 | ⟨p, hp, h2, h3⟩
          · rcases Int.lt_or_le (n0 + f - s.lag) r with h2 | h2
            · exact Or.inl h2
            · exact Or.inr ⟨_, List.mem_cons_self .., by simp only; omega, by simp only; omega⟩
          · exact Or.inr ⟨p, List.mem_cons_of_mem _ hp, h2, h3⟩
        · intro h hk
          rcases hk with hk | hk
          · omega
          · apply e.2 _ hk
            rcases h with h | ⟨p, hp, h2, h3⟩
            · left; omega
            · rcases List.mem_cons.1 hp with rfl | hp
              · left; simp only at h3; omega
              · right; exact ⟨p, hp, h2, h3⟩
      · exact ih' r

/-- **I5** for a frame `f` in segment `s`'s stretch (`segs = pre ++ s :: post`, `s.from ≤ f < until`): it is left out
exactly when it would land before timeline 0, or before the end of a piece kept from an earlier segment. -/
theorem I5_minimalLoss {segs : List Segment} {n0 F : Int} (hwf : wellFormed segs F = true)
    {pre post : List Segment} {s : Segment} (hsegs : segs = pre ++ s :: post) {f : Int}
    (hf : s.fromF ≤ f) (hf' : f < untilOf F post) :
    ¬ Kept (place segs n0 F) f ↔
      (n0 + f - lagAt segs f < 0 ∨
        ∃ p ∈ place segs n0 F, p.fromF < s.fromF ∧ n0 + f - lagAt segs f < p.endT) := by
  have hok : OkList F segs := by
    cases segs with
    | nil => simp at hsegs
    | cons x xs => exact (wellFormed_cons.1 hwf).2
  rw [lagAt_decomp s post f hf hf' pre segs hsegs hok, place_eq_spec]
  exact spec_I5 n0 F s post f hf hf' pre segs 0 hsegs hok

/-- Every frame of the take lies in exactly one segment's stretch, so `I5_minimalLoss` covers every frame. -/
theorem segment_of_frame {F : Int} : ∀ (segs : List Segment), OkList F segs → ∀ f,
    (∀ s ∈ segs.head?, s.fromF ≤ f) → segs ≠ [] → f < F →
    ∃ pre s post, segs = pre ++ s :: post ∧ s.fromF ≤ f ∧ f < untilOf F post := by
  intro segs
  induction segs with
  | nil => intro _ _ _ h; exact absurd rfl h
  | cons x xs ih =>
    intro hok f hx _ hF
    have hxf : x.fromF ≤ f := hx x rfl
    cases xs with
    | nil => exact ⟨[], x, [], rfl, hxf, by simp [untilOf]; omega⟩
    | cons t xs =>
      by_cases ht : f < t.fromF
      · exact ⟨[], x, t :: xs, rfl, hxf, by simp [untilOf]; omega⟩
      · have h' := chainOK_cons.1 hok
        obtain ⟨pre, s, post, e, h1, h2⟩ := ih h'.2.2.2 f (by intro s hs; simp at hs; subst hs; omega) (by simp) hF
        exact ⟨x :: pre, s, post, by rw [e]; rfl, h1, h2⟩

/-- **I5 as written in the brief is false for the empty map**: nothing is kept, yet frame 0 lands at 0 (not < 0) and
there are no earlier pieces. The corrected statement (`I5_minimalLoss`) needs a segment containing `f`, which a
non-empty well-formed map always has (`segment_of_frame`); `BleedAlign` returns ≥ 1 segment whenever `heard`. -/
theorem I5_false_for_empty_map :
    ¬ (¬ Kept (place [] 0 1) 0 ↔
        (0 + 0 - lagAt [] 0 < 0 ∨ ∃ p ∈ place [] 0 1, p.endT > 0 + 0 - lagAt [] 0)) := by
  simp [Kept, place, place.go, lagAt]

end RecBooth.DelayMap
