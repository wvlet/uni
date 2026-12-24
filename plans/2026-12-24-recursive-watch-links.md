# Give recursive watches the same rule for links as recursive listings

## Goals

- A recursive `IOWatch` reports the links and Windows junctions it finds, but doesn't enter them, on every platform.
- A watched path that is itself a link is watched.

## Background

- Recursive listings follow this rule on every platform since PR 1512.
- Scala Native entered links, and scanned a link to a parent folder again and again on every poll.
- On the JVM, a recursive watch of a path that is a link reported nothing.

## Design

- Lane: Express, approved with the goal run. No new option.
- Scala Native and the JVM check the type of the folder entry itself before entering a subfolder, also for folders created during the watch.
- Node.js keeps its own recursive watch, which doesn't enter links.
- Behavior change: watches on Scala Native, and on the JVM behind junctions, no longer report changes behind a link. An application that needs them watches the linked folder too.

## Alternatives and Why Not?

- Follow links with a check for cycles: it would differ from listings, and Node.js can't do it.
