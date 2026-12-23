# Read Iceberg struct fields by field ID

## Goals

- A struct field that an Iceberg table dropped, renamed, added again, or widened reads as pyiceberg reads it, inside structs, lists, and maps.

## Background

- Uni matches top-level columns by field ID, but struct fields by name, and shows the union of the files' fields.
- So a dropped field still shows, a renamed one splits in two with nulls on either side, and one that was dropped and added again shows the old values. The last two are wrong data with no error.

## Design

- Express lane: a bug fix in the reader with a clear diagnosis. It changes no written format.
- Struct fields take their current names by ID in the file's footer schema, as top-level columns do. Dropped ones get a name no column can have.
- Each file's nested types follow the table schema before files are merged, so a read lists exactly the table's fields, in the table's order.
- Files without field IDs still match by name, and still fail when the table's names changed.
- Tests compare with rows pyiceberg read from the same table.

## Alternatives and Why Not?

- Project only the merged schema onto the table's: hides dropped fields, but keeps the wrong values of renamed and re-added ones.
