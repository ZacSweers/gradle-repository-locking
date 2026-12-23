Releasing
=========

1. Add release notes under `Unreleased` in `CHANGELOG.md` and commit them.
2. Start from a clean, up-to-date `main`. Sign in with `gh auth login` and configure your Maven Central credentials and signing key.
3. Run `./release.sh 0.1.0` for the first release. Once the changelog has a stable release, `./release.sh` defaults to a patch bump. You can also pass `--patch`, `--minor`, `--major`, or an explicit version.

The script dates the changelog entry, updates the examples, tags the release, and publishes the plugin and its marker to Maven Central. It sets the next minor snapshot in `gradle.properties`, pushes both commits and the tag together, then creates a GitHub release with the changelog entry and GitHub’s generated notes.

The script credits contributors since the previous stable release. It preserves existing credits and skips the repository owner and bots.

To test a local build, run `./publish.sh --local`.
