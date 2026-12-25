# Parquet: keep a dictionary that pays off over the row group

## Goals

- A column such as TPC-DS `ss_list_price` (about 20,000 distinct values) is written with a dictionary, so it is smaller and reads faster.
- No column gets larger than it is today.

## Background

- The writer checks the dictionary once, after 20,000 values, against the PLAIN size of those values. A column whose distinct values are all seen by then, but only just, fails the check and stays PLAIN.
- Checking later (100,000 values) was measured. It helped q28, but columns of nearly unique values grew: many row groups end before the check, and then the dictionary was kept unseen.
- Raw sizes can mislead: Snappy halves PLAIN 8-byte keys, but hardly shrinks dictionary indices.

## Design

- Lane: Express (pre-approved work item, writer internals, standard Parquet output).
- When the check fails, estimate how many distinct values a row group would have. If the dictionary could pay off by then, it goes on trial; otherwise the column turns PLAIN at once, as today.
- On trial, each page is encoded both ways when it closes. It uses the dictionary only if the page and the entries it adds are smaller than the PLAIN page, compressed. The first page that loses ends the dictionary, without the entries that only it would have used.
- A page on trial counts as PLAIN toward page and row group sizes, so their boundaries stay where they are today.
- Not on trial: INT96, and columns that already wrote a dictionary page before the check (small pages, or long strings). They behave as today.

## Alternatives and Why Not?

- Trust the estimate alone: it can't know how well a codec compresses either form.
- Hold several pages until the decision: more memory and code, and the first page already holds a whole row group of most columns.
