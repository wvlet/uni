/-!
# Decoder range and size checks

Decoders of untrusted compressed data check, before touching memory, that an input range lies
inside its array (`DecodeBounds.checkRange` in Uni), and that a declared output size is one the
input can encode (`DecodeBounds.checkExpansion`). On Scala Native the decoders then read memory
without bounds checks, so these checks are the only guard.

Scala's `Int` and `Long` wrap around. This model computes as they do (`wrap32`, `wrap64`) and proves:

- `inRange_iff`: Uni's check `offset >= 0 && length >= 0 && length <= size - offset` holds exactly
  when the range lies inside the array, for every 32-bit `offset` and `length`.
- `naive_unsound`: the familiar `offset + length <= size` accepts a range far outside the array.
- `expansion_exact`: the declared-size bound, computed in `Long`, never wraps for the codecs' ratios.
- `initialCapacity_le`: a growable output starts no larger than the declared size, nor than
  `max(EagerAllocation, 4 * input)`.
-/

namespace UniSpec.DecodeBounds

/-- Two's-complement wraparound to 32 bits, as `Int` arithmetic does on the JVM, JS, and Native. -/
def wrap32 (x : Int) : Int := (x + 2147483648) % 4294967296 - 2147483648

/-- Two's-complement wraparound to 64 bits, as `Long` arithmetic does. -/
def wrap64 (x : Int) : Int :=
  (x + 9223372036854775808) % 18446744073709551616 - 9223372036854775808

def IsInt32 (x : Int) : Prop := -2147483648 ≤ x ∧ x < 2147483648

/-- What `DecodeBounds.inRange(size, offset, length)` computes. -/
def inRange (size offset length : Int) : Bool :=
  decide (0 ≤ offset) && decide (0 ≤ length) && decide (length ≤ wrap32 (size - offset))

/-- The naive check, `offset + length <= size`, in `Int` arithmetic. -/
def naive (size offset length : Int) : Bool := decide (wrap32 (offset + length) ≤ size)

/-- The range `[offset, offset + length)` lies inside an array of `size` bytes. -/
def Inside (size offset length : Int) : Prop := 0 ≤ offset ∧ 0 ≤ length ∧ offset + length ≤ size

instance (size offset length : Int) : Decidable (Inside size offset length) := by
  unfold Inside; infer_instance

theorem inRange_iff {size offset length : Int} (hs : 0 ≤ size ∧ size < 2147483648)
    (ho : IsInt32 offset) (hl : IsInt32 length) :
    inRange size offset length = true ↔ Inside size offset length := by
  unfold inRange Inside wrap32
  unfold IsInt32 at ho hl
  simp only [Bool.and_eq_true, decide_eq_true_eq]
  omega

theorem naive_unsound :
    naive 16 1 2147483647 = true ∧ ¬ Inside 16 1 2147483647 := by
  unfold naive Inside wrap32
  decide

/-- The ratios the decoders pass: Snappy, LZ4, DEFLATE, and zstd. -/
def ratios : List Int := [32, 256, 1032, 32768]

/-- `max(0, length).toLong * ratio + 64`, the largest output `checkExpansion` accepts. -/
def expansionBound (length ratio : Int) : Int := wrap64 (max 0 length * ratio + 64)

theorem expansion_exact {length ratio : Int} (hl : IsInt32 length) (hr : ratio ∈ ratios) :
    expansionBound length ratio = max 0 length * ratio + 64 := by
  unfold expansionBound wrap64
  unfold IsInt32 at hl
  simp only [ratios, List.mem_cons, List.mem_nil_iff, or_false] at hr
  rcases hr with h | h | h | h <;> subst h <;> omega

/-- `DecodeBounds.EagerAllocation` -/
def eager : Int := 1048576

/-- What `DecodeBounds.initialCapacity(size, inputLength)` computes, in `Long` before `toInt`. -/
def initialCapacity (size inputLength : Int) : Int :=
  if size ≤ eager then size else min size (max eager (wrap64 (inputLength * 4)))

theorem initialCapacity_le {size inputLength : Int} (hs : IsInt32 size)
    (hl : 0 ≤ inputLength ∧ inputLength < 2147483648) :
    initialCapacity size inputLength ≤ size ∧
      initialCapacity size inputLength ≤ max eager (4 * inputLength) := by
  unfold initialCapacity eager wrap64
  unfold IsInt32 at hs
  split <;> omega

end UniSpec.DecodeBounds
