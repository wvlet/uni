# Surface.of for types nested in an instance

## Goals

- `Surface.of[outer.Inner[Int]]` compiles and works like the surface of any other class. It stopped the compiler with "missing outer accessor".

## Background

- For a nested class, the macro emitted `this` of the outer class. That exists only when the call is inside the outer class.
- Default values, enum cases, and `unapply` had the same problem, since they reached the companion object through that `this`.

## Design

- Lane: Express, approved by the uni-quality run of 2026-12-24.
- The macro takes the path to the instance from the type itself, so object factories, default values, and enums belong to `outer`.
- `Outer#Inner` names no instance. A class gets a surface without an object factory or default values, and an enum is a clear compile error.

## Alternatives and Why Not?

- Only dropping the unused `this`: default values and enums would still crash the compiler.
