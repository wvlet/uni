# Give generic Scala 3 enums an EnumSurface

## Goals

- `Surface.of[Maybe[Int]]` for `enum Maybe[+A]` describes the cases of the enum, as it does for a non-generic enum. Weavers built from a surface, RPC arguments, and JSON schemas can then handle it.

## Background

- An applied type took a path that knows only the class and its type arguments, so `Weaver.fromSurface` had no cases to encode.
- The type of each case needs the type arguments of the enum: `Just[Int]` for `Maybe[Int]`.

## Design

- Lane: Standard, pre-approved.
- The macro finds the arguments of each case from how the case extends the enum. This also covers cases with their own type parameters, such as `case Pair[X](a: X, b: X) extends Term[X]`.
- `EnumSurface` has the type arguments, so `Maybe[Int]` and `Maybe[String]` have different names.
- An enum keeps the plain surface it has today when its cases can't be described: a wildcard or type-constructor argument, a case whose parameters the enum's arguments don't determine, an enum that needs an instance of an enclosing class, or a recursion that needs ever larger types.
- `Weaver.fromSurface` resolves a recursive reference first, so nested values of `Tree[List[Int]]`, and recursive RPC arguments, are encoded in full.
- Parquet columns of generic enums stay strings.

## Alternatives and Why Not?

- Describe undetermined parameters as `Any`: the fields would silently lose their types.
