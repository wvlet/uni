# Read sets and all map keys that share a hash code in linear time

## Goals

- A small request can't cost seconds through a set, or through map keys that aren't strings.
- Small sets and maps cost what they did.

## Background

- `CollisionSafeMap` replaces a hash map with a tree when many keys share a hash code, but it counted only strings.
- 16,384 MessagePack integer keys with one hash code took 7 to 27 seconds, depending on the platform. Sets of strings had no protection.
- A tree merges keys that compare as 0, so its order must agree with equality for every key type it accepts.

## Design

- Lane: Express, approved by the uni-quality run of 2026-12-24.
- One order, `KeyOrdering`, compares the type first and then the content. Keys that it can't tell apart but that differ, such as two arrays, stay apart.
- A tree is used only when all keys have a type that the order knows. Case classes and other types keep the hash map.
- Scala and Java collections disagree about `1` and `1.0`, so each has its own variant of the order.
- Sets go through the new `CollisionSafeSet`.

## Alternatives and Why Not?

- A limit on the number of keys: it would refuse valid large inputs.
- Comparing keys by their text: an extension value and an array can have the same text.
