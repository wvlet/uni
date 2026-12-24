# Links in local Parquet datasets

## Goals

- A local dataset reads the files of linked folders on every platform.
- An overwrite never deletes files behind a link, and never leaves old rows next to new ones.

## Background

Node.js and Scala Native read datasets through symbolic links and Windows junctions; the JVM reads through junctions only. An overwrite deletes the files it finds, so it could delete files outside the dataset.

The user chose "Follow, safe writes" on 2026-12-23.

## Design

- **Reads:** follow links on every platform. A link to a folder that contains the link is skipped, as the dataset has those files already.
- **`Overwrite`:** fails when a data file is behind a link, before any change.
- **`OverwritePartitions`:** the partitions are known only as rows arrive. The write fails at the first row of a partition with a file behind a link, removes its new files, and puts `_SUCCESS` back.
- A link to a single file is replaced as before: only the link is deleted. The dataset path itself may be a link.

## Alternatives and Why Not?

- Leave the files behind links in place: reads would return old and new rows together.
- Fail on a link cycle: the JVM reads such datasets today.
