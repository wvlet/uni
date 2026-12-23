# Object storage: a local cache for immutable objects

Lane: Standard, direction pre-approved under the goal's auto-goal run. This note is an FYI.

## Why

- Data systems on object storage keep their data in objects that never change after they are written: data files, index segments, snapshots. Reading one again costs a request and its latency for bytes the process has already seen.
- Wvlet's engine has caches of parsed Parquet footers and pins each file to a version, but nothing in it or in Uni keeps the bytes of objects.

## Design

- `ObjectStore.cached(store, config)` wraps any store and is itself an `ObjectStore`, so the Parquet, Iceberg, and Delta readers use it without changes.
- It keeps what was read: whole objects, byte ranges, and object info. A range is also answered from a cached whole object. Info is kept because opening a Parquet file asks for its size first.
- The caller promises that cached objects don't change. `withFilter` leaves out keys that do, such as a pointer to the current snapshot. Which keys those are is the application's policy, so Uni has no built-in rule.
- A write through the cached store drops that object, including a read still in flight. Writes by other processes are not seen.
- One byte limit for everything, and the least recently used entries go first. An optional limit per entry keeps one large file from emptying the cache.
- `stats` reports hits, misses, evictions, and size, so an application can tune the limit.

## Order

- First PR: the cache in memory, on every platform.
- Second PR: an optional directory, so that large data files stay on a local disk and survive a restart.

## Out of scope

- Sharing one request between readers that miss at the same time.
- Splitting ranges into blocks. Column readers ask for the same ranges again, and blocks would read bytes nobody asked for.

## The directory

- The same index and limit cover both places; with a directory, the bytes are in files. Two levels are a cache in memory wrapped around a cache in a directory.
- A file is flushed before it gets its name, so a crash can't leave a damaged object, and a later cache on the directory starts with the files that are there.
- File names are hashes of the URI. The cache never touches a file with any other name.
- A failing disk makes the cache miss, never a read fail.
- One cache per directory. Sharing one between processes would need locks, and Node.js has none.
