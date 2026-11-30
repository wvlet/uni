# Run CI on main once a day

A full CI run takes about 50 job-minutes, and main gets about 60 commits a week, most of them
tested by their pull request already. Per-commit runs had stayed red for hours unnoticed.

- `test.yml` runs daily on main instead of on every push, with every job (Windows, releaseFull
  Native, Lean). It skips the jobs when the last passing daily run tested the same commit, and
  tries again when that run failed.
- A dispatched run also runs every job. Dispatch one before a release.
- A push to a pull request cancels the pull request's running jobs.
- `doc.yml` still runs on every push to main, since it publishes the site.

Trade-offs: a break that only main's jobs can see is found up to a day later, with several commits
to look through. Pull requests restore caches saved by the daily run, so those can be a day old.
