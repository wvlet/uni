# Architecture Decision Records

Source code and tests are authoritative for what Uni does. An ADR records why, for the few decisions whose reason has no better home. It is a dated record, not documentation of the current code.

## Where a reason goes

Most PRs need no ADR and no new comment. Keep each reason in one place:

| Reason | Home |
| --- | --- |
| A constraint that a name, type, or test can carry | That name, type, or test |
| A trap they can't carry, where an editor would make a specific mistake | A one- or two-line comment at that code |
| A behavior that users rely on | The reference page under [`docs/`](../docs/) |
| Other reasons, alternatives, measurements, and rollout | The PR description, which the squash commit keeps |
| A decision that passes the test below | An ADR |

Write an ADR only when all three hold:

1. A real alternative was rejected.
2. Someone could plausibly undo the choice by mistake.
3. No single code location can hold the reason.

## Writing an ADR

- File name: `adr/YYYY-MM-DD-(topic).md`. There is no index: the names sort by date, and `git grep <term> adr/` finds a topic.
- Start with `# ADR: <title>`, then `Date: YYYY-MM-DD · PR #<number>`. Sections: **Context**, **Decision**, **Consequences**. Aim for at most 300 words, and leave out how the code implements it.
- Link it from the code where someone would break the decision: `// See adr/YYYY-MM-DD-(topic).md`.
- Don't edit a merged ADR to follow the code. When a decision changes, write a new ADR if it passes the test, and add only a `Superseded by` line to the old one.

## Older records

Records written before this test stay until a PR makes one obsolete. That PR moves any reason that still holds to its home above, and deletes the file along with links to it. Git history keeps it: find a deleted record with `git log --diff-filter=D --name-only -- adr/`.
