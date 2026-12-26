# Releasing

1. Merge `docs/releases/<version>.md`. GitHub limits a release's text to 125,000 characters, so a longer change
   list goes in a page of its own next to it.
2. Merge the version bump last, titled `chore: bump version to <version> (<versionCode>)`. That title keeps a
   later push from cancelling its build and tests.
3. Run **Release APKs** from `main` with the version, right away if you like. It waits until the commit is built
   and tested, signs and publishes it, updates the catalog, then rebuilds the open PRs on the new version code.
   If `main` has moved on, give it the bump's full SHA as `commit`.
4. Point the README's download button and install step to the new version. The Preview button follows the catalog.

If publishing stops at the tag because workflows changed on `main` since that commit, create the tag on the commit
by hand and re-run the failed job.

**PR Rebuild On Version Bump** can also be started by hand, for a version bump without a release.
