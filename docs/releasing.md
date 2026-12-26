# Releasing

1. Update Core with `scripts/update-core.sh vX.Y.Z` if required, review the source diff, and run `./gradlew clean build`.
2. Set the same release version in `gradle.properties`, `Agent.VERSION` through the pinned Core, and `CHANGELOG.md`.
3. Commit and push `main`; wait for the Build workflow to pass. It also runs the jar on real servers (`scripts/server-test.py`, versions in
   `.github/workflows/server-test.yml`).
4. Create and push the immutable tag `vX.Y.Z`.
5. The Release workflow rebuilds from the tag, repeats all tests, creates SHA-256, and publishes the jar and checksum to GitHub Releases.

Never move or reuse a released tag. If the workflow fails, fix the source and publish a new patch version.

## ANX Shield

Before publishing, the workflow describes the build (`scripts/release.py describe`, with `release.json` for the level, compatibility and changes)
and registers it on anx.run (`scripts/release.py register`). Without that anx.run neither offers nor activates the version. A version with a suffix such as `1.3.0-rc.1`
is published as a pre-release and is offered only to those who have asked for them.
