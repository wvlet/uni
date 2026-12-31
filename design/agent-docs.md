# Agent docs

This page owns the pages and the plugin that AI agents read to use Uni, and the checks that keep their snippets compiling.

- [`docs/guide/for-ai-agents.md`](../docs/guide/for-ai-agents.md) lists canonical imports, entry points, and an Airframe→Uni table. When a change renames, moves, or removes a public API, package, or artifact, update it in the same PR. See [`docs/AGENTS.md`](../docs/AGENTS.md).
- The Claude Code plugin in [`plugins/uni/`](../plugins/uni/) (listed by [`.claude-plugin/marketplace.json`](../.claude-plugin/marketplace.json)) ships a `uni` skill that digests that page. When you change the page or an API it lists, update `plugins/uni/skills/uni/` in the same PR and bump `version` in `plugins/uni/.claude-plugin/plugin.json` so installed copies update. Check with `claude plugin validate .` and `claude plugin validate plugins/uni`.
- Two PRs with the same version bump rebase cleanly into no bump at all. After each rebase, run `git diff origin/main -- plugins/uni/.claude-plugin/plugin.json`; if it is empty, bump again.

## Snippet checks

The `docSnippets` project (`./sbt docSnippets/test`) compiles on the JVM, in place, every `scala` fence of the Markdown under the roots its `build.sbt` definition lists: the skill, `docs/index.md`, `docs/guide/index.md`, `docs/guide/principles.md`, `docs/guide/uni-vs-scala-toolkit.md`, `docs/unitest/`, `docs/core/`, `docs/text/`, `docs/control/`, `docs/cli/`, `docs/http/`, `docs/cloud/`, `docs/rx/`, `docs/mcp/`, `docs/ai/`, and `docs/blog/`, so mark a Scala.js- or Native-only fence on those pages `scala skip`. Only the skill's `references/ui.md`, `docs/dom/*.md`, and the Electron pages of `docs/http/` compile in `docSnippetsJS` instead. CI runs both projects in the required `Build docs` job of every pull request that changes `docs/` or the skill, and in `projectJVM/test` and `projectJS/test`; when you add a root outside those folders, add it to the `docs` filter in `.github/workflows/doc.yml` too. The fences of one file form a chain, so a fence sees what earlier fences defined. Mark a fence in its info string when it should not be compiled as-is:

- `` ```scala sbt `` — build definitions (`build.sbt`, `project/plugins.sbt`)
- `` ```scala skip `` — `...` placeholders, Scala.js- or Native-only code
- `` ```scala js `` — browser code in a slide deck; on other pages, use `skip`
- `` ```scala test `` — bare `test(...)` calls; the fence runs inside a generated `UniTest` class
- `` ```scala reset `` — start a new chain when names would clash with earlier fences

Names a snippet uses without defining (`token`, a generated client) go in stubs under `docs/snippets/src/test/scala/`, in the package of the Markdown file (`snippets.skill.references.http_client` for `references/http-client.md`). See [`docs/snippets/README.md`](../docs/snippets/README.md).

The decks in [`slides/`](../slides/README.md) compile in both projects: `docSnippetsJS` takes the fences marked `js`, and `docSnippets` the others. `Build docs` runs for changes to them too.
