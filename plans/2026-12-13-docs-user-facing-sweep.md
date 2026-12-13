# Docs sweep: usage and pointers only

## Goals

- Public reference pages under `docs/` tell a user how to use a module and where to look next.
- Pages drop history, internals, benchmark numbers, and design rationale that agents had written into them. `docs/cloud/parquet.md` (1063 lines) was the trigger.
- Prose follows the technical-writing and unslop standards.

## Background

- Agents updating a module often appended release history and implementation notes to its reference page, so pages grew past 1000 lines.
- The repo already has homes for that material: PR descriptions for rationale and measurements, `design/<area>.md` for contributor contracts, and blog posts for release news.

## Design

- Lane: Express. Docs only, no program logic, no always-gate area.
- Add "Rule #1: usage and pointers, nothing else" to `docs/AGENTS.md`, with a soft budget of about 300 lines per page.
- Trim every reference page in `docs/` except `blog/`, `book/`, `guide/for-ai-agents.md`, and the home page.
- Edits only delete, condense, or reword. No new API claims or code. Surviving snippets stay verbatim apart from removed lines.
- Contributor-only facts that a page loses move to `design/<area>.md` when that page lacks them.
- Move the cats-effect comparison note `docs/design/rx-concurrency.md` out of the site into `plans/`.
- Fix doc statements found wrong against the source while trimming (Iceberg bucket writes, `withResources` close order).
- Keep sidebar labels in `config.mts` in title case. They follow the site-wide nav style, which is a separate decision.

## Alternatives and why not

- Split the largest pages (`parquet.md`, `http/server.md`) into task pages: a structural change worth its own PR once the trimmed pages settle.
