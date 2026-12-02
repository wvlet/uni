# Lenient mode for the CSV parser

## Goals

- Let callers read malformed CSV and TSV instead of failing, so Wvlet's engine (which now reads CSV through `wvlet.uni.text.csv`, wvlet/wvlet#2773) can open the files DuckDB opens.
- Keep strict parsing the default; lenient is an opt-in `CSVFormat` option.

## Background

- The parser fails with `TextParseException` on four quoting errors:
  - a quote inside an unquoted field
  - an unclosed quote
  - text after a closing quote
  - (TSV) a backslash at the end of input
- DuckDB (duckdb_jdbc 2.0.1) never fails on these within its sniffer sample:
  - it keeps `1"2"3` as text
  - it reads an unclosed `"open,1` as text with the quote, and the next row still reads
  - it reads `"x"y` as `"x"y`
- Field-count errors already have an opt-out, `withRaggedRows()` (missing fields read as null, extra ones are dropped). Its error message names the option; the quote errors name none.
- A stray quote at the start of a field doesn't always look unclosed. A later quote in the file closes it, as in `"open,1` followed by `"b",2`: the quote before `b` closes the field, and `b` is then text after a closing quote. So the unclosed-quote case and the text-after-quote case need the same remedy.

## Design

Lane: Standard. It adds a public option on `CSVFormat` that changes parse results.

- User flow:
  - A caller's read fails with a quoting error. The message now says "Use withLenient to read it as text".
  - The caller switches to `CSV.withLenient()`, or to `CSV.withLenient().withRaggedRows()` to match DuckDB on row lengths too.
  - Every row then reads. Well-formed rows read exactly as in strict mode.
  - `noLenient()` goes back to strict mode.
- Lenient rules:
  - A quote inside an unquoted field is kept as text: `1"2"3` reads as `1"2"3`.
  - **A quoted field that doesn't end properly is read again as unquoted text, starting from its opening quote.** That happens when text follows the closing quote, or when no closing quote comes before the end of input.
    - `"x"y,1` reads as `"x"y` and `1`.
    - `"a""b"c` reads as `"a""b"c`: the text is kept as written, and the doubled quotes are not decoded.
    - `"open,1` followed by `"b",2` reads as the rows `"open`, `1` and `b`, `2`. This matches DuckDB.
    - The re-read field is an ordinary unquoted field. Since it starts with a quote, it doesn't match the default null string.
  - TSV: a backslash at the end of input is kept as a backslash.
- A case lenient mode can't tell apart: a stray quote whose closing quote happens to sit right before a delimiter or line break. That reads as a valid quoted field spanning lines, as it would in any CSV reader.
- Memory and positions:
  - In lenient mode, the parser keeps the raw text of each open quoted field so that it can read the field again. It also saves the line, column, and offset of the opening quote.
  - A stray quote that never closes can hold the rest of the file in memory. Strict mode holds the same text before it fails.
  - After a re-read, line numbers in later errors stay correct.
- API:
  - `withLenient(enabled: Boolean = true)` and `noLenient()`, as `withRaggedRows` is.
  - One option covers all four rules. Field counts stay under `withRaggedRows()`, so each option keeps one meaning.
  - No `CSV.lenient` preset; Wvlet can chain the two options.
- No skip-bad-rows mode (DuckDB's `ignore_errors`) in this PR:
  - With lenient quotes, the only parse error left is the field count, which `withRaggedRows()` already handles.
  - Converting values (the other `ignore_errors` case) happens in Wvlet's engine, so skipping rows that fail to convert belongs there.
  - It can come later, with a way to report the skipped lines, if a Weaver caller needs it.
- Tests:
  - Unit tests cover each rule, chunk boundaries inside text that is read again, and line numbers after a re-read.
  - New fuzz targets (#1202) for lenient CSV and TSV, with ragged rows on, check three things:
    - they never throw
    - they agree with strict mode whenever strict mode parses the input
    - written records read back the same
- Docs: `docs/text/csv.md` gets a table row and a paragraph under Errors. The reasons go in the PR description; the merged CSV ADR stays as it is.

## Alternatives and Why Not?

- **End an unclosed quoted field at the line break.** Cheaper, but it breaks quoted fields that span lines, and it doesn't match DuckDB.
- **Append the text after a closing quote to the value (`"x"y` → `xy`).** It drops the quotes. It also merges lines when the closing quote is really the next field's opening quote.
- **Make lenient also accept ragged rows.** It would match DuckDB in one call, but it mixes two settings, and callers can chain both options.
- **Add skip-bad-rows now.** No caller needs it yet; see above.
