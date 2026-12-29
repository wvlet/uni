# Read a local Iceberg table while another writer commits to it

## Goals

- A reader of an Iceberg table in a local folder never fails because another writer commits at the same moment.
- A table that is really broken still fails with the message that names the missing version.

## Background

- Reproduced with a loop of 60 commits and 3 readers: 11 to 31 of 62 to 170 reads failed. There are three causes:
  - The hint is written in place, so a reader can see it empty.
  - A reader lists the folder first and reads the hint after, so the hint can name a version that the listing doesn't have. This was unconfirmed in the work item, and it is the most frequent one. It can happen in an object store too.
  - The listing asks for the size of each file after it has the names, and fails when a temporary file is gone by then.
- The metadata files decide which version is the newest. The hint only saves a listing for other readers.

## Design

Lane: Express — a bug fix with a clear diagnosis and no change to the stored format.

- Write the hint to a temporary file and rename it. On Windows, where a rename onto an open file can fail, fall back to writing in place as before.
- When the hint names a version that isn't listed, list `metadata/` once more. If the version still isn't there, fail as today.
- When the hint is empty or gone, read the newest listed version, as iceberg-java does.
- Leave files out of a local listing that were deleted while it ran.
- Tests cover each cause on its own, and a loop that reads while another thread commits.

## Alternatives and Why Not?

- **Only write the hint atomically.** The most frequent failure stays.
- **Fall back to the newest listed version when the hinted one is missing.** Hides a table that lost its newest metadata file, and returns old rows without a word.
