# Releasing

This page owns where releases go and how publishing workflows are scoped. The release steps themselves are in the headers of `.github/workflows/release.yml` and `release-npm.yml`.

- Every `v*` tag publishes to the wvlet Maven repository (`https://repo.wvlet.org/maven2`). Maven Central gets hand-picked versions, copied with the Release workflow's `central_version` input, because Central limits how much an organization publishes each month. Don't move releases back to Central only.
- Libraries that depend on Uni use Central versions. The docs show the newest Central version with `__UNI_CENTRAL_VERSION__` and the newest wvlet-repository version with `__UNI_VERSION__`.
- A published version is never overwritten, and the number of a removed one is never reused: the cleanup leaves a marker under `maven2/.removed/` that the release check reads. Tags older than that check don't have it, so never re-run the Release workflow on the tag of a removed version.
- `maven-repo-cleanup.yml` runs weekly and removes these versions from repo.wvlet.org. It only reports until the repository variable `MAVEN_CLEANUP_DELETE` is `true`.
  - Uni and Wvlet versions that are complete on Maven Central, except the newest one.
  - Uni versions older than 60 days, except the last one of each milestone, the ones that a published Wvlet or a kept Uni version depends on, and the ones listed in `.github/scripts/maven-cleanup-keep.txt`. Copy a version to Central before it is removed.
- The bucket stays under 10 GB, R2's free tier. The cleanup aims for 9 GB, which leaves room for a week of releases: above that it shortens the 60 days as far as 30, and fails if that isn't enough. Wvlet versions that are not on Central are never removed, so they and the Uni versions they use fill the limit over time.
- A new registry gets its own workflow file, with job-level `id-token: write`, its own environment, a `workflow_dispatch` input to retry a tag, and no secrets of other registries: a trusted publisher trusts a whole workflow file.
- repo.wvlet.org sends no CORS headers, so a browser app shows the current release by generating it at build time (sbt-dynver's `previousStableVersion`). CI test jobs check out without tags, so tests never assert that a generated version is a release.
- A CI step that installs a tool verifies the tool itself: Chocolatey has reported a successful upgrade while leaving the old version in place.
