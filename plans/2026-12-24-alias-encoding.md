# Encode aliases that rearrange type parameters, and arrays of a Byte alias, like their targets

## Problem

- `type Grid[A] = List[List[A]]` and `type ByName[V] = Map[String, V]` lose their type arguments in a surface. Case classes inside `Grid` are written as their `toString`, and `ByName` is written as `{}`.
- `Array[B]`, where `B` is an alias of `Byte`, never uses the binary form under `packBytesAsBinary`.

## Design

- The macro applies the type arguments to the target of the alias: `Grid[Int]` stands for `List[List[Int]]`. Wildcard arguments, unapplied aliases, and opaque types keep their surfaces.
- The weaver of an array follows an alias of its element type before it checks for `Byte`.
- The user approved both encoding changes on 2026-12-24.
