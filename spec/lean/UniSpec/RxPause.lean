/-!
# Pausing the sources of `flatMap`

`RxValve` holds a run's sources back while the sink is full. On the JVM and Native a blocked thread
does this, and its call stack also keeps the outer source of a `flatMap` below the nested one. A
paused source has returned instead, so `flatMap` holds its input: the outer source goes on only once
the nested one is finished. Otherwise its next value would replace the nested stream and lose its
rest. The model is single-threaded.

The model is a machine over the paused work of one run:

- `Work.nested g vs` is a nested source with the values `vs` left. `g` is its generation: `flatMap`
  drops the values of any but the latest;
- `Work.outer xs` is the outer source with the values `xs` left.

A sink that accepts `n` values runs the front of the list for as long as it has room. Work that
pauses again goes back to the front, and a nested stream that an outer value starts goes before the
rest of the outer source.

`pausing_keeps_the_output` states the contract: however the sink splits its capacity, it receives
the values of the unpaused stream, in order. `back_of_the_queue_loses_values` shows that the order
is needed: with work that pauses again at the back, values are lost.
-/

namespace UniSpec.RxPause

inductive Work where
  | nested (generation : Nat) (values : List Int)
  | outer (values : List Int)
  deriving Repr, DecidableEq

/-- The paused work, front first, and the generation of the latest nested stream -/
structure State where
  waiting : List Work
  latest : Nat
  deriving Repr, DecidableEq

/-- Where work that pauses again goes -/
abbrev Requeue := Work → List Work → List Work

def front : Requeue := fun w ws => w :: ws
def back : Requeue := fun w ws => ws ++ [w]

/-- Run the front work by one step: the value it delivers, if any, and the new state -/
def step (f : Int → List Int) (s : State) : Option Int × State :=
  match s.waiting with
  | [] => (none, s)
  | .nested _ [] :: ws => (none, { s with waiting := ws })
  | .nested g (v :: vs) :: ws =>
    if g = s.latest then (some v, { s with waiting := .nested g vs :: ws })
    else (none, { s with waiting := ws })
  | .outer [] :: ws => (none, { s with waiting := ws })
  | .outer (x :: xs) :: ws =>
    (none, { waiting := .nested (s.latest + 1) (f x) :: .outer xs :: ws, latest := s.latest + 1 })

/-- What an unpaused run still delivers from the paused work -/
def remaining (f : Int → List Int) (latest : Nat) : List Work → List Int
  | [] => []
  | .nested g vs :: ws => (if g = latest then vs else []) ++ remaining f latest ws
  | .outer xs :: ws => xs.flatMap f ++ remaining f latest ws

/-- The outer source is the last work, and at most the latest nested stream is before it -/
def Ordered (s : State) : Prop :=
  s.waiting = [] ∨ (∃ xs, s.waiting = [.outer xs]) ∨
    ∃ vs xs, s.waiting = [.nested s.latest vs, .outer xs]

theorem step_ordered (f : Int → List Int) (s : State) (h : Ordered s) : Ordered (step f s).2 := by
  obtain ⟨waiting, latest⟩ := s
  rcases h with h | ⟨xs, h⟩ | ⟨vs, xs, h⟩ <;> simp only at h <;> subst h
  · exact Or.inl rfl
  · cases xs with
    | nil => exact Or.inl rfl
    | cons x xs => exact Or.inr (Or.inr ⟨f x, xs, rfl⟩)
  · cases vs with
    | nil => exact Or.inr (Or.inl ⟨xs, rfl⟩)
    | cons v vs =>
      refine Or.inr (Or.inr ⟨vs, xs, ?_⟩)
      simp [step]

/-- A step delivers the next value of the unpaused run, or none, and loses nothing -/
theorem step_remaining (f : Int → List Int) (s : State) (h : Ordered s) :
    remaining f s.latest s.waiting =
      (step f s).1.toList ++ remaining f (step f s).2.latest (step f s).2.waiting := by
  obtain ⟨waiting, latest⟩ := s
  rcases h with h | ⟨xs, h⟩ | ⟨vs, xs, h⟩ <;> simp only at h <;> subst h
  · rfl
  · cases xs <;> simp [step, remaining]
  · cases vs <;> simp [step, remaining]

/-- Run until the sink has received `room` values, or nothing is left. When the sink is full, the
work in progress pauses again and goes where `requeue` puts it. -/
def drain (requeue : Requeue) (f : Int → List Int) :
    (fuel room : Nat) → State → List Int × State
  | 0, _, s => ([], s)
  | _, 0, s =>
    match s.waiting with
    | [] => ([], s)
    | w :: ws => ([], { s with waiting := requeue w ws })
  | fuel + 1, room + 1, s =>
    match step f s with
    | (some v, s') =>
      let (vs, s'') := drain requeue f fuel room s'
      (v :: vs, s'')
    | (none, s') => if s.waiting = [] then ([], s) else drain requeue f fuel (room + 1) s'

/-- The values received at each opening of the valve, and what is still paused -/
def drains (requeue : Requeue) (f : Int → List Int) (fuel : Nat) :
    List Nat → State → List (List Int) × State
  | [], s => ([], s)
  | room :: rooms, s =>
    let (vs, s') := drain requeue f fuel room s
    let (rest, s'') := drains requeue f fuel rooms s'
    (vs :: rest, s'')

def start (xs : List Int) : State := { waiting := [.outer xs], latest := 0 }

theorem drain_keeps (f : Int → List Int) (fuel : Nat) : ∀ (room : Nat) (s : State), Ordered s →
    Ordered (drain front f fuel room s).2 ∧
      remaining f s.latest s.waiting =
        (drain front f fuel room s).1 ++
          remaining f (drain front f fuel room s).2.latest (drain front f fuel room s).2.waiting := by
  induction fuel with
  | zero => intro room s h; simp [drain, h]
  | succ fuel ih =>
    intro room s h
    cases room with
    | zero =>
      obtain ⟨waiting, latest⟩ := s
      cases waiting <;> simpa [drain, front] using h
    | succ room =>
      have ho := step_ordered f s h
      have hr := step_remaining f s h
      unfold drain
      rcases hs : step f s with ⟨_ | v, s'⟩
      · rw [hs] at ho hr
        by_cases he : s.waiting = []
        · simp [he, h]
        · simp only [he, ite_false]
          have := ih (room + 1) s' ho
          exact ⟨this.1, by rw [hr]; simpa using this.2⟩
      · rw [hs] at ho hr
        have := ih room s' ho
        exact ⟨this.1, by rw [hr]; simpa using this.2⟩

theorem drains_keep (f : Int → List Int) (fuel : Nat) : ∀ (rooms : List Nat) (s : State),
    Ordered s →
    remaining f s.latest s.waiting =
      (drains front f fuel rooms s).1.flatten ++
        remaining f (drains front f fuel rooms s).2.latest (drains front f fuel rooms s).2.waiting := by
  intro rooms
  induction rooms with
  | nil => intro s _; simp [drains]
  | cons room rooms ih =>
    intro s h
    have hd := drain_keeps f fuel room s h
    have := ih _ hd.1
    simp only [drains, List.flatten_cons, List.append_assoc]
    rw [hd.2, this]

/-- However the sink splits its capacity, what it has received and what is still paused make up the
output of the unpaused `flatMap`, in order: nothing is lost, repeated, or reordered. -/
theorem pausing_keeps_the_output (f : Int → List Int) (fuel : Nat) (rooms : List Nat)
    (xs : List Int) :
    (drains front f fuel rooms (start xs)).1.flatten ++
        remaining f (drains front f fuel rooms (start xs)).2.latest
          (drains front f fuel rooms (start xs)).2.waiting =
      xs.flatMap f := by
  have := drains_keep f fuel rooms (start xs) (Or.inr (Or.inl ⟨xs, rfl⟩))
  simpa [start, remaining] using this.symm

/-- Once nothing is paused, the sink has received exactly the unpaused output. -/
theorem finished_output (f : Int → List Int) (fuel : Nat) (rooms : List Nat) (xs : List Int)
    (h : (drains front f fuel rooms (start xs)).2.waiting = []) :
    (drains front f fuel rooms (start xs)).1.flatten = xs.flatMap f := by
  have := pausing_keeps_the_output f fuel rooms xs
  simpa [h, remaining] using this

/-- The nested stream of the cases: `x` values, `10 * x + 1` and up -/
def upTo (x : Int) : List Int :=
  (List.range x.toNat).map fun i => 10 * x + Int.ofNat i + 1

/-- If work that pauses again went to the back, the outer source would run first, and its next value
would replace the paused nested stream. -/
theorem back_of_the_queue_loses_values :
    (drains back upTo 20 [1, 1, 1, 1, 1, 1] (start [2, 2])).2.waiting = [] ∧
      (drains back upTo 20 [1, 1, 1, 1, 1, 1] (start [2, 2])).1.flatten ≠ [2, 2].flatMap upTo := by
  decide

end UniSpec.RxPause
