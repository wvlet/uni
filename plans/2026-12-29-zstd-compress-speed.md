# Faster ZSTD compression at levels 3 to 9

## Goals

- Level 3, the default for Parquet and Arrow, reaches at least 70% of zstd-jni's speed. It ran at about half.
- Levels 6 and 9 get at least 1.3x faster.
- Files grow by at most 0.5% per table.

## Background

- Time split of level 3 on 1 MiB chunks of TPC-H tables: match finding 50-60%, sequence coding 30-40%, literals 3-10%.
- The match loop looks at only about 1.3 positions per sequence, so its cost is the work per match, not the search.
- The bit writer lost time to four byte stores and a branch per flush.
- libzstd's double-fast loop searches one position ahead and tries the last offset at the next position. Uni's loop did neither, and wrote files 1-4% larger.
- Levels 4-9 spend 85-98% of their time in the chain search. Chains of 4-byte hashes are full of candidates that match 4 or 5 bytes and lose to a longer match.

## Design

Lane: Express. An internal rewrite with no API change; the user approved the direction with the goal. The output at every level changes, and stays valid ZSTD.

- **Level 3 match finding:** libzstd's loop shape, which has the next position's loads under way before this one is decided. The hash tables are half as large, and are not filled before use: every candidate is compared with the input anyway, so an empty slot can mean position 0.
- **Chains (levels 4-9):** link positions by a 6-byte hash. A small table of 4-byte hashes finds the shorter matches. Levels 4-7 link every second or third position, except in inputs of up to 128 KiB: those got 1-2% larger, and link all of them at no cost in speed.
- **Lazy matching:** one position ahead instead of two. That search starts from the length a better match needs, so most candidates fail on one comparison.
- **Repeat offsets:** the older two cost more than the last one, and leaving the last offset has a price. Seven bytes at the last offset are taken without a search. Six are only when no older offset matches, because on sequential integers the older one saves a literal per value.
- **Sequences:** one pass packs each sequence's codes and extra bits. The writer then does one branch-free 8-byte store per sequence.
- **Literals:** encoded straight into the output, five per flush.
- **Shared helpers:** `Word8` gains an 8-byte store and `ByteBuf` a `truncate`. What Snappy, LZ4, and the decoder use does not change.
- Both parts ship together: with the new level 3 alone, noisy integers compress better at level 3 than at level 9, which a test rules out.
- Tests cover sequences with more extra bits than one flush holds, every small size, and matches beyond the window.

## Alternatives and Why Not?

Level 3:

- **Copy literals and resolve repeat offsets in a separate pass:** 5-10% slower.
- **A flat loop without the look-ahead:** 5-10% slower, and larger files.
- **5-byte short hashes, as libzstd uses on large inputs:** no faster, and larger on two of three tables.
- **An extra repeat-offset check after each match, as libzstd does:** no faster.

Levels 4-9:

- **Rows of tagged positions, as in libzstd's row match finder:** 1.3-1.6x at level 9, but slower than chains at level 6. Adding a position costs three memory updates, about 4 ns.
- **5-byte chain hashes:** as fast, with larger files.
- **Always taking six bytes at the last offset:** as fast, but sequential 8-byte integers got 16% larger.
- **Checking the older offsets for longer matches too:** a sequential key column took a full search per value, and lost the speedup.
- **Two lazy steps:** slower, and with the new repeat offset costs hardly smaller.
