# Ignore the case of drives and UNC shares when comparing paths

## Goals

- `C:\data\x.csv` starts with `c:\data`, and `\\Server\Share\x` is relative to `\\server\share`.

## Background

- Windows doesn't distinguish the case of drive letters, server names, or share names.
- `relativeTo` already ignored the case of a drive. `startsWith` and `endsWith` didn't, and no method did for UNC shares.

## Design

- Lane: Express, a small fix with a clear diagnosis.
- `startsWith`, `endsWith`, and `relativeTo` share one comparison of the root, which ignores case.
- `relativeTo` returns the path itself when the base is on another share, as it does for another drive. It used to answer `..` steps that lead out of the share.
- Folder names keep their case: some Windows folders are case-sensitive.

## Alternatives and Why Not?

- Ignore case in `==`: an `IOPath` is a case class used as a map key, and its hash would have to change too.
- Convert drives to upper case in `parse`: paths would no longer print as the user wrote them.
