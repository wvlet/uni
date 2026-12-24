# Recursive types and generic enums nested in an instance

## Problem

- A recursive type nested in an instance (`outer.Node`) finds itself by its full name in `Surface.surfaceCache`. Two instances share that name, so the surface of the second one creates objects of the first one.
- `Surface.methodsOf` caches by name too, with the same result.
- A generic enum nested in an instance has a plain surface without its cases.

## Design

- The macro gives each type that depends on an instance an id. One `InstanceSurfaces` per expansion holds the recursive surfaces, and `InstanceLazySurface` finds its target there.
- `methodsOf` skips its cache when such a type is involved.
- An enum nested in an instance lists its cases when the generated code has a path to the instance and nothing on the way is private or protected.
- Field types are rebound to the instance along the whole path, so a field of an enum case that refers to the enum itself works.
- The code generated for all other types stays the same. Checked by comparing bytecode with main.
