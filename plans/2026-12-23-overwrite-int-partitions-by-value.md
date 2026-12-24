# Compare integer partition folders by value in OverwritePartitions

## Goals

- `OverwritePartitions` replaces every file of the partitions it writes, however another tool spelled the folder.

## Background

- The writer compares folder names as text. A write of hour 1 keeps the files under `hour=01`, and a read then returns the rows of both.
- TIME partitions are already compared by value (PR 1464).

## Design

- Lane: pre-approved by the user on 2026-12-23, so work proceeds.
- INT32 and INT64 folders are parsed as the dataset reader parses them, then compared by value.
- **The write deletes files that it keeps today**, but only those whose folder has a value that is being written.
- A folder that doesn't parse, such as `hour=1x`, is never deleted.

## Alternatives and Why Not?

- Compare DATE folders by value too: a DATE has one usual spelling, and the item leaves it out.
