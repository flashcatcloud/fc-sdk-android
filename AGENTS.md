# Agent guide

Notes for anyone (human or coding agent) changing or releasing this repository.

## Branches

`publish` is the release branch. Pull requests target `publish`, and releases are tagged on it.

## Release notes

Every release publishes this version's section of `CHANGELOG.md` as the GitHub Release body. The release workflow cuts that section out with `.github/scripts/extract-release-notes.sh` **before anything is published**, and the run fails when the section is missing, empty, or present more than once. There is no fallback text, so a release without notes does not go out.

- Write the section before you tag the release: rename the `# Unreleased` heading to the version.
- Write user-facing changes only: what someone using the SDK will notice (new features, fixes, behaviour changes, required migrations). Leave out CI, refactoring and test-only changes.
- Use exactly the heading format below. The version in the heading must equal the version being released.
- `.github/scripts/extract-release-notes.sh` is shared by all Flashcat SDK repositories. Keep it byte-identical to the other copies; change it everywhere or not at all.

Heading: `# X.Y.Z / YYYY-MM-DD` (a level-1 heading).

## Releasing

`.github/workflows/publish-maven.yml`:

- **Push a `vX.Y.Z` tag** → builds the signed Maven repository zip and attaches it to the GitHub Release. The Release body is the `CHANGELOG.md` section followed by the install guide from `.github/release-notes/maven-repo-zip.md`. Nothing is sent to Maven Central.
- **Run the workflow manually from that tag** (Actions → Publish SDK) → submits the release to Maven Central. The `CHANGELOG.md` section is checked here too, so this run also fails without notes.
- **Run it manually from a branch** → publishes a snapshot. No release notes are needed.
