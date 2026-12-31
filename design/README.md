# Design references

Area contracts and the gates that guard them, for contributors. These pages are not published: user-facing behavior goes in the reference pages under [`docs/`](../docs/), and [ADRs](../adr/README.md) hold individual decisions. See [Writing design docs](AGENTS.md) when editing these pages.

Add a page when an area first needs one, and give it a row here.

| Reference | Owns |
| --- | --- |
| [Build and compiler](build.md) | Module settings, Compat objects, Scala 3 compiler traps |
| [Platforms](platforms.md) | Shared code that fails only on Scala.js or Scala Native, and the CI jobs that catch it |
| [Testing](testing.md) | What belongs in uni-test, object-store test servers, browser-test traps, flakes vs real failures |
| [Releasing](releasing.md) | Release channels and how publishing workflows are scoped |
| [Performance](performance.md) | How to measure a change, and costs that profiles hide |
| [Rx](rx.md) | Rx API shape, delivery model, and concurrency tests |
| [uni-ui](ui.md) | CSS classes, tokens, and attributes as public API; combining Rx inputs |
| [Data formats](data-formats.md) | Rules shared by readers and writers, and how fixtures are made |
| [Unity Catalog](unity-catalog.md) | The read client's contract: format routing, temporary credentials, auth, and errors |
| [Iceberg REST catalog](iceberg-rest.md) | The catalog client's contract: config precedence, auth, vended credentials, and keeping secrets out of output |
| [Authentication](auth.md) | Safe defaults of JWT verification, keeping secrets out of output, and `AuthFilter`'s answers and path rules |
| [Agent docs](agent-docs.md) | `for-ai-agents.md`, the `uni` skill, and their snippet checks |

test("probe") { ... }
