# Limit the digits of decoded big numbers

## Goals

- One decoded number with very many digits can no longer hold a thread for seconds, on the JVM, Node.js, and Scala Native.

## Background

- `BigDecimal` and `BigInt` parse text in quadratic time: about 12 s for 1,000,000 digits on the JVM, 20 s on Node.js.
- On Node.js, leading zeros and malformed text are as slow as valid digits.
- Untrusted text becomes a big number in: the weavers and map keys, JSON integers beyond Long (only for the error), octal and hex numbers in YAML, strings written to DECIMAL columns, decimal strings in Parquet filters, and decimal defaults of Iceberg columns. Query and path parameters never do.

## Design

Lane: Express. The user approved the limit for `BigDecimal`, `BigInteger`, and `BigInt` text on 2026-12-24.

- More than 10,000 digits are refused before parsing, in one shared place with one constant.
- A digit is any character before the exponent except one sign and one decimal point. Leading and trailing zeros count.
- The error is a `NumberFormatException`, which decoders already report as a decode error. JSON integers fail with a new `JSONParseException`.
- YAML octal and hex numbers become doubles, so very long ones give infinity as before, without parsing.
- A case class key with a long number among many short keys is refused, as such keys in tuples and options already are.
- Exponents stay unlimited. A string for a DECIMAL column whose value can't fit fails with the same error, without writing out its zeros.

## Alternatives and Why Not?

- **A limit on the length of the text.** Simpler, but a sign or an exponent would change what is accepted.
- **Faster parsing.** Still leaves the text's size as the only limit, and needs code for each platform.
