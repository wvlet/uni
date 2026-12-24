# Read MessagePack maps in linear time

## Goals

- `Unpacker.unpackValue` reads a map of n keys in about linear time on every platform, and keeps the entry order.
- Maps of 1 to 10 keys don't get slower.

## Background

`ListMap`'s builder compares each new key with all earlier ones, so 32,768 keys took 6 seconds. A MessagePack request to a REST endpoint reaches this code.

## Design

- Lane: pre-approved by the user on 2026-12-23, so work proceeds.
- `ValueMap.newBuilder` keeps `ListMap` up to 40 entries, where it is the faster one or close to it. Above that, it collects the entries and calls `CollisionSafeMap.ordered`.
- `CollisionSafeMap` also sees the hash codes of `StringValue` keys. When more than 32 keys share one, the map is a `TreeMap`, as for VARIANT fields.
- `MPC1File.readRows` and `HttpRequestMapper` use the same maps.

## Alternatives and Why Not?

- `VectorMap` for every size: 3 to 9 times slower than `ListMap` for 1 to 10 keys.
