---
name: prepare-release
description: Prepare a Munia desktop release PR with a version bump, localized What's New, release notes and offline checks.
---

# Prepare a desktop release

Read [Cut a release](../../../docs/releasing.md#cut-a-release). Use the requested release base. For a new line start from main. For a patch on a maintained line, use its release branch (`release/desktop/X.Y`, or `release/X.Y` up to 1.3) unless the maintainer requests main. For Android, use the `prepare-android-build` skill.

1. Create `release/prepare-X.Y.Z` at the intended release base. Review changes since the previous tag.
2. From `apps/desktop/`, bump `package.json` and its lockfile, then set the same package version in `src-tauri/Cargo.toml` and update the app entry in `src-tauri/Cargo.lock`. Tauri reads the version from `../package.json`.
3. Add the newest entry first in `src/lib/whatsNew.ts`. Provide the change strings in `src/i18n/locales/en.json` and `zh.json`, keeping locale coverage consistent. Update any test that pins the latest release. Run `node scripts/release-notes.mjs X.Y.Z` and check the generated notes against the changes included.
4. Build the frontend and run the [offline gate](../../../CONTRIBUTING.md#the-offline-gate). Open a PR against the intended base titled **Release X.Y.Z: version bump and What's New**. Include the verified changes and test results.

## Maintainer handoff

Follow [the release gates](../../../docs/releasing.md#from-staging-to-a-public-release). For a release with Koel Cloud, the team checks Munia Staging from the release branch commit before the tag. The draft release is the internal test. Testers get the same build, and the draft is published only after they have checked it.

After approval and merge, ensure `release/desktop/X.Y` contains the reviewed changes. For a new line create it at the approved main commit. For a patch bring the fixes, version bump and What's New onto the existing line as described in the release guide. Run CI and check the release dry run on the release branch. When ready to release, the maintainer creates the annotated tag `vX.Y.Z` on that commit and pushes it, then reviews the assets, checksums and notes before publishing the draft.
