# Drop the pinned uni dependency from sbt-uni

## Goals

- `sbt-uni` no longer brings an old uni release into the metabuild of its users.

## Background

- The plugin once called uni inside sbt. Its code generators now run in a forked JVM with the app's own uni, so nothing in the plugin uses the dependency.
- The version was pinned to 2026.1.21, because newer releases are built with a Scala that sbt's metabuild can't read.

## Design

- Lane: Express, a dependency removal with no change in behaviour.
- Remove the dependency and its pinned version. The scripted tests cover code generation, OpenAPI, restart, and the stylesheet.
- A build that used uni in its own `build.sbt` through this plugin has to add the dependency itself.
