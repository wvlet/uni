# Faster MPC1 column decoding

## Goals

- A typed read of an MPC1 column spends less time per value and allocates little besides its result.
- The rules of the readers stay: a value of another type is null, corrupt bytes fail with `MPC1Exception`, and no declared count sizes a buffer.

## Background

- A profile of reading 16 `lineitem` columns (1,000,000 rows, no compression) puts about three quarters of the time in MessagePack decoding. Growing arrays, reading the file, and garbage collection share the rest.
- Growing and trimming the output arrays is over 75% of the allocated bytes. A block doesn't tell its number of rows, so arrays started at 1024 values and doubled.
- With gzip, most of the added time is inflating, and most of the added allocation is a growing output buffer. That is a separate change in `Gzip`.

## Design

- Lane: Express. The user approved the direction, and the behavior doesn't change.
- Each typed reader has an inner loop for the formats its columns usually hold (integers, 64-bit floats, short strings, nil), which reads the block directly. An integer takes one 8-byte load and a shift, so a mix of widths has no branch to mispredict.
- Every other value, and the last bytes of a block, still go through the cursor, which checks each range. Nulls, widenings, and errors therefore stay as they were.
- `MPC1File` remembers the number of rows it decoded last, and sizes the next column's arrays with it. The number comes from decoded values, never from the file's header, and a wrong one costs only memory.
- Without that number, arrays grow to what the rows so far predict, at most 8 times at once and never past one row per byte left.
- Tests compare the typed readers with decoded `Value`s on random mixed blocks, cut blocks at every byte of a value, and pass wrong row counts.

## Alternatives and Why Not?

- Count the rows in a first pass: it walks the block twice, and the walk is most of the decoding.
- Reuse output arrays: the caller keeps the vectors.
