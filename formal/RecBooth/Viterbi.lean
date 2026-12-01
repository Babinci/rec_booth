/-!
# The path through the candidates: `BleedAlign.bestPath`

Kotlin (`BleedAlign.kt`, floating point):
```
var score = DoubleArray(wins[0].cands.size) { wins[0].cands[it].rel - 0.15 * abs(wins[0].cands[it].lag - prior) / RATE }
for (w in 1 until wins.size) {
    for (j in b.indices) {
        var best = Double.NEGATIVE_INFINITY; var arg = 0
        for (k in a.indices) {
            val s = score[k] - (if (abs(a[k].lag - b[j].lag) <= same) 0.0 else switch)
            if (s > best) { best = s; arg = k }
        }
        ns[j] = best + b[j].rel; nb[j] = arg
    }
    score = ns; back.add(nb)
}
var j = score.indices.maxByOrNull { score[it] } ?: 0
for (w in wins.size - 1 downTo 0) { out[w] = wins[w].cands[j].lag; if (w > 0) j = back[w - 1][j] }
```
Model: candidates of any type `α`; `init c` (= rel − 0.15·|lag − prior|/1 s), `rel c`, and a transition cost
`cost a b` (= 0.6 if |lag a − lag b| > 3 ms else 0) are arbitrary integer-valued functions: the theorem holds for
every choice, so in particular for the one in the doc. Windows and paths are written **last window first**, which is
the order in which the Kotlin backtracks. `argmax` keeps the first maximum, like `if (s > best)` and `maxByOrNull`.

Exact arithmetic: the proof uses only the ordered-group laws of `Int`. Kotlin's `Double` is not exactly that
(rounding), so for the app the statement is "a maximiser up to rounding"; `BestPathTest` checks the real
`bestPath` against brute force on small instances with a 1e-9 tolerance.
-/
namespace RecBooth.Viterbi

variable {α : Type} [Inhabited α]

/-- First element with the largest `f` (`if (s > best)` keeps the earlier one on ties). -/
def argmax (f : α → Int) : List α → α
  | [] => default
  | [a] => a
  | a :: b :: rest => let m := argmax f (b :: rest); if f m > f a then m else a

theorem argmax_mem (f : α → Int) : ∀ (l : List α), l ≠ [] → argmax f l ∈ l := by
  intro l
  induction l with
  | nil => intro h; exact absurd rfl h
  | cons a rest ih =>
    intro _
    cases rest with
    | nil => simp [argmax]
    | cons b rest =>
      simp only [argmax]
      split
      · exact List.mem_cons_of_mem _ (ih (by simp))
      · exact List.mem_cons_self ..

theorem le_argmax (f : α → Int) : ∀ (l : List α), ∀ x ∈ l, f x ≤ f (argmax f l) := by
  intro l
  induction l with
  | nil => intro x hx; simp at hx
  | cons a rest ih =>
    intro x hx
    cases rest with
    | nil => simp at hx; subst hx; simp [argmax]
    | cons b rest =>
      simp only [argmax]
      have hm := ih
      rcases List.mem_cons.1 hx with rfl | hx
      · split <;> omega
      · have := hm x hx; split <;> omega

variable (init rel : α → Int) (cost : α → α → Int)

/-- Score of a path given last candidate first: `init c₀ + Σ_{j≥1} (rel cⱼ − cost cⱼ₋₁ cⱼ)`. -/
def scoreR : List α → Int
  | [] => 0
  | [c] => init c
  | b :: a :: rest => scoreR (a :: rest) - cost a b + rel b

/-- `score[j]` after window `w`: the best score of a path through the windows so far that ends in `b`. -/
def V : List (List α) → α → Int
  | [], _ => 0
  | [_], b => init b
  | _ :: w' :: rest, b =>
    let a := argmax (fun a => V (w' :: rest) a - cost a b) w'
    V (w' :: rest) a - cost a b + rel b

/-- The path the backtracking reads off, ending in `b` (last window first): `back[w-1][j]` is the `argmax`. -/
def bestEnd : List (List α) → α → List α
  | [], _ => []
  | [_], b => [b]
  | _ :: w' :: rest, b =>
    let a := argmax (fun a => V init rel cost (w' :: rest) a - cost a b) w'
    b :: bestEnd (w' :: rest) a

/-- `bestPath`: start the backtracking from the best final score. -/
def bestPath : List (List α) → List α
  | [] => []
  | w :: rest => bestEnd init rel cost (w :: rest) (argmax (V init rel cost (w :: rest)) w)

/-- A path picks one candidate from each window (both lists last window first). -/
def Valid : List (List α) → List α → Prop
  | [], [] => True
  | w :: ws, c :: cs => c ∈ w ∧ Valid ws cs
  | _, _ => False

/-- Every window has at least one candidate (`used = wins.filter { it.cands.isNotEmpty() }`). -/
def AllNonempty (ws : List (List α)) : Prop := ∀ w ∈ ws, w ≠ []

theorem bestEnd_valid : ∀ (ws : List (List α)) (w : List α) (b : α), AllNonempty (w :: ws) → b ∈ w →
    Valid (w :: ws) (bestEnd init rel cost (w :: ws) b) := by
  intro ws
  induction ws with
  | nil => intro w b _ hb; simp [bestEnd, Valid, hb]
  | cons w' rest ih =>
    intro w b hne hb
    simp only [bestEnd, Valid]
    refine ⟨hb, ih w' _ (fun x hx => hne x (List.mem_cons_of_mem _ hx)) (argmax_mem _ _ (hne w' (by simp)))⟩

theorem bestEnd_score : ∀ (ws : List (List α)) (w : List α) (b : α),
    scoreR init rel cost (bestEnd init rel cost (w :: ws) b) = V init rel cost (w :: ws) b := by
  intro ws
  induction ws with
  | nil => intro w b; simp [bestEnd, scoreR, V]
  | cons w' rest ih =>
    intro w b
    cases rest with
    | nil => simp [bestEnd, V, scoreR]
    | cons w'' rest =>
      have := ih w' (argmax (fun a => V init rel cost (w' :: w'' :: rest) a - cost a b) w')
      simp only [bestEnd, V] at this ⊢
      -- the path below `b` is non-empty, so `scoreR (b :: a :: _)` unfolds
      generalize hA : argmax _ w' = a at this ⊢
      generalize hP : bestEnd init rel cost (w'' :: rest) _ = P at this ⊢
      simp only [scoreR] at this ⊢
      omega

/-- No path through the windows that ends in `b` scores more than `V ws b`. -/
theorem score_le_V : ∀ (ws : List (List α)) (w : List α) (b : α) (cs : List α),
    Valid (w :: ws) (b :: cs) → scoreR init rel cost (b :: cs) ≤ V init rel cost (w :: ws) b := by
  intro ws
  induction ws with
  | nil => intro w b cs h; cases cs <;> simp_all [Valid, scoreR, V]
  | cons w' rest ih =>
    intro w b cs h
    cases cs with
    | nil => simp [Valid] at h
    | cons a cs =>
      have ⟨_, ha, hrest⟩ : b ∈ w ∧ a ∈ w' ∧ Valid rest cs := by simpa [Valid] using h
      have h1 := ih w' a cs ⟨ha, hrest⟩
      have h2 := le_argmax (fun a => V init rel cost (w' :: rest) a - cost a b) w' a ha
      simp only [scoreR, V]
      omega

/-- **Viterbi** `bestPath` picks one candidate per window, and no such choice scores more. -/
theorem bestPath_optimal (ws : List (List α)) (hne : AllNonempty ws) :
    Valid ws (bestPath init rel cost ws) ∧
      ∀ p, Valid ws p → scoreR init rel cost p ≤ scoreR init rel cost (bestPath init rel cost ws) := by
  cases ws with
  | nil => exact ⟨by simp [bestPath, Valid], fun p hp => by cases p <;> simp_all [Valid, bestPath, scoreR]⟩
  | cons w rest =>
    have hw : w ≠ [] := hne w (by simp)
    have hb := argmax_mem (V init rel cost (w :: rest)) w hw
    refine ⟨bestEnd_valid init rel cost rest w _ hne hb, ?_⟩
    intro p hp
    cases p with
    | nil => simp [Valid] at hp
    | cons c cs =>
      have hc : c ∈ w := hp.1
      simp only [bestPath, bestEnd_score]
      exact Int.le_trans (score_le_V init rel cost rest w c cs hp) (le_argmax _ w c hc)

/-! ## The objective of the doc, in reading order

`objective [c₀, …, cₙ] = Σ rel cⱼ − Σ_{j≥1} cost cⱼ₋₁ cⱼ − pen c₀`, with `init = rel − pen`. `scoreR` reads the same
path backwards. -/
variable (pen : α → Int)

def switches : List α → Int
  | a :: b :: rest => cost a b + switches (b :: rest)
  | _ => 0

def objective : List α → Int
  | [] => 0
  | c :: cs => ((c :: cs).map rel).sum - switches cost (c :: cs) - pen c

omit [Inhabited α] in
theorem switches_append (a b : α) : ∀ (l : List α), l ≠ [] → (l.getLast? = some a) →
    switches cost (l ++ [b]) = switches cost l + cost a b := by
  intro l
  induction l with
  | nil => intro h; exact absurd rfl h
  | cons x xs ih =>
    intro _ hl
    cases xs with
    | nil => simp at hl; subst hl; simp [switches]
    | cons y ys =>
      have := ih (by simp) (by simpa [List.getLast?_cons_cons] using hl)
      simp only [List.cons_append, switches] at this ⊢
      omega

omit [Inhabited α] in
theorem scoreR_eq_objective : ∀ (p : List α), p ≠ [] →
    scoreR (fun c => rel c - pen c) rel cost p = objective rel cost pen p.reverse := by
  intro p
  induction p with
  | nil => intro h; exact absurd rfl h
  | cons b p ih =>
    intro _
    cases p with
    | nil => simp [scoreR, objective, switches] <;> omega
    | cons a rest =>
      have ih' := ih (by simp)
      simp only [scoreR]
      rw [ih']
      -- (a :: rest).reverse = x :: xs for some x; appending b adds rel b and one switch a → b
      cases hr : (a :: rest).reverse with
      | nil => simp at hr
      | cons x xs =>
        have hlast : (x :: xs).getLast? = some a := by
          rw [← hr]; simp
        have hrev : (b :: a :: rest).reverse = x :: (xs ++ [b]) := by
          rw [List.reverse_cons, hr]; rfl
        rw [hrev]
        simp only [objective]
        have hs := switches_append cost a b (x :: xs) (by simp) hlast
        simp only [List.cons_append] at hs
        rw [hs]
        simp [List.map_append, List.sum_append]
        omega

/-- **Viterbi, in the doc's words**: with `init = rel − pen`, the path `bestPath` returns (read first window first)
maximises `Σ rel − Σ switch costs − pen(first)` over all paths that take one candidate per window. -/
theorem bestPath_maximises_objective (ws : List (List α)) (hne : AllNonempty ws) :
    Valid ws (bestPath (fun c => rel c - pen c) rel cost ws) ∧
      ∀ p, Valid ws p → objective rel cost pen p.reverse ≤
        objective rel cost pen (bestPath (fun c => rel c - pen c) rel cost ws).reverse := by
  have ⟨hv, hopt⟩ := bestPath_optimal (fun c => rel c - pen c) rel cost ws hne
  refine ⟨hv, fun p hp => ?_⟩
  cases ws with
  | nil => cases p <;> simp_all [Valid, bestPath, objective]
  | cons w rest =>
    have hpne : p ≠ [] := by intro h; subst h; simp [Valid] at hp
    have hbne : bestPath (fun c => rel c - pen c) rel cost (w :: rest) ≠ [] := by
      intro h; rw [h] at hv; simp [Valid] at hv
    rw [← scoreR_eq_objective rel cost pen p hpne, ← scoreR_eq_objective rel cost pen _ hbne]
    exact hopt p hp

end RecBooth.Viterbi
