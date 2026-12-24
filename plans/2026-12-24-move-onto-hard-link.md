# Keep files when a move meets a hard link, or a copy can't read its source

## Goals

- `FileSystem.move` loses no files on Scala Native when a file of the target folder is a hard link of another file of the source.
- A copy that can't read its source leaves the target file as it was, also on the JVM on Windows.

## Background

- A move onto a folder that isn't empty can't rename, so it copies the files and then deletes the source.
- Scala Native writes into an existing target file. Through a hard link, that also overwrites the source file which is copied next.
- The JVM's `Files.copy` replaces the target file. On Windows, it deletes the target before it opens the source.

## Design

- Lane: Express, approved with the goal run. No new public API.
- Scala Native: when a move copies onto a file with more than one name, it removes that name first and writes a new file.
- A plain `copy` onto a hard link still writes in place on Scala Native, so the file permissions stay.
- JVM: a copy that replaces a file opens the source first, as it already did for a link at the target.

## Alternatives and Why Not?

- Replace every target file on Scala Native: it would reset the permissions of files that aren't shared.
