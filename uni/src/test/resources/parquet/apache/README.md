# Files from apache/parquet-testing

These files come from https://github.com/apache/parquet-testing (`data/`, commit
0e00127a431f83388d38eebb22cf644d06e86a15), licensed under the Apache License 2.0 (`LICENSE.txt`).
They were written by many writers (parquet-java, Impala, Spark, pyarrow, parquet-rs) and cover
encodings, codecs, and legacy schema layouts that DuckDB does not produce.

Files the reader rejects on purpose:

- `nation.dict-malformed.parquet`: a dictionary page whose value count is larger than its data
- `datapage_v1-corrupt-checksum.parquet`, `rle-dict-uncompressed-corrupt-checksum.parquet`: pages
  whose CRC doesn't match their bytes, rejected with `withVerifyChecksums(true)` only. The other
  `*-checksum.parquet` files carry CRCs that match.
- `encrypt_columns_and_footer.parquet.encrypted`, `encrypt_columns_plaintext_footer.parquet.encrypted`:
  modular encryption is not supported

`large_string_map.brotli.parquet` holds two rows of one 1 GiB string each, so its column chunk has
more than 2 GiB of values. Tests only read its footer by default; set `UNI_PARQUET_LARGE_TESTS=1`
to read its rows (JVM, with a heap of about 5 GiB).

`bad_variants/` holds the files of `bad_data/variants/`, and `shredded_variant/` the files of
`shredded_variant/` that are invalid or that some readers reject, all from the same commit.
`VariantTest` reads them:

- Every value in `bad_variants/` is rejected. Their columns have no VARIANT annotation, so the test
  passes the bytes to the decoder.
- `case-040` and `case-042` (a value and a typed_value that isn't an object) and `case-087` and
  `case-128` (a value that isn't an object with shredded fields) are rejected.
- The `-INVALID` files are read, as the corpus allows. `case-127` and `case-137` have unsupported
  shredded types, but hold only nulls, so they read as null.
