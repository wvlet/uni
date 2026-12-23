# CSV: copy runs of plain characters in bulk

Lane: Express (internal change, no public API or behavior change).

## Why

- Wvlet's engine reads CSV through `CSVParser`, which pulls one character at a time and counts lines and columns for each.
- A 213 MB, 5M-row, 5-column file takes over 1 s on the JVM and over 3 s on Scala Native. The target is under 0.7 s on the JVM.

## Design

- Scan the current chunk to the next stop character and copy the run at once. Only fields that span chunks, or hold escapes, go through a string builder.
- Runs never hold a line break, so the column and offset advance once per run and error positions stay the same.
- Hand each record its field array instead of copying from a buffer, and allocate the null flags only when a field is null.
- Scan each chunk as a char array and copy every field out of it. On Scala Native, `substring` shares its parent's buffer, so one kept field would keep a whole chunk in memory.

## Verification

- Compare the old and new parsers on random inputs, formats, and chunk splits, including error messages.
- Tests cover each kind of run at every chunk boundary, and the existing fuzz tests stay as they are.

## Out of scope

- The Wvlet version bump, which waits for a Uni release.
