# Build and platforms

This page owns how Uni's modules are laid out across the JVM, Scala.js, and Scala Native, and the settings a new module needs. Which dependencies a module may take is recorded in [the minimal-dependencies ADR](../adr/2026-12-01-minimal-dependencies.md).

- Platform `<Area>Compat` objects only provide values (`val` or `def`) that shared code reads. Never have a Compat object's class initialization write into a shared object: the Scala.js linker may drop the code that triggers it, or reorder the init cycle.
- A new cross-built module with a published JVM artifact adds `minimizeJavadoc` to its `.jsSettings` and `.nativeSettings`, to stay within Maven Central's size limit per organization. A JS-only or Native-only module keeps its full Scaladoc.
- Code in `wvlet.uni.ui` adds no `@JSExportTopLevel`, so applications that don't use the components link none of them.
