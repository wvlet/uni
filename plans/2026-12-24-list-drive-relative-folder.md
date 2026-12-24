# List a drive-relative folder on Windows with Scala Native

## Goals

- `FileSystem.list("D:")` and `listInfo("D:")` on Scala Native returns paths that open, such as `D:x`, as on the JVM and Node.js.

## Background

- `D:` is the current folder of drive D, and `D:\` is its root.
- Scala Native joined the folder and the file name with a separator, so the current folder's files came back as files of the root.

## Design

- Lane: Express, approved with the goal run.
- Build each child path from the listed `IOPath` and the file name, in `list` and `listInfo`, and list subfolders through it.
- The Windows CI job lists a drive-relative folder on Scala Native and the JVM.
