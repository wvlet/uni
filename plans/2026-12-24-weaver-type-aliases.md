# Use the weaver of a type alias's target

## Problem

- `Weaver.fromSurface` misses the option, array, and enum weavers for a field typed with an alias, such as `type MaybeId = Option[Int]`. The value is written as `{}`, and reading it fails.
- `Surface.of` fails at run time when a recursive type refers to itself through an alias.

## Design

- `Weaver.fromSurface` follows an alias to its target before it looks up a weaver.
- Opaque types keep their weavers. The macro marks them, and aliases of them, as `OpaqueAlias`.
- `Alias` reads its target only when asked.

## Left out

- Aliases that rearrange type parameters, such as `type Grid[A] = List[List[A]]`, and `Array[B]` where `B` is an alias of `Byte`. Both can be read back today, and the fix would change how they are encoded.
