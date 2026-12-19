---
name: prepare-android-build
description: Prepare a Munia Android build for Google Play internal or closed testing, or the production release, from its release branch. Covers the release line, version code, environment origins, diagnostics, signing checks and the release record.
---

# Prepare an Android build

Read [Branches and tags](../../../docs/releasing.md#branches-and-tags),
[the release gates](../../../docs/releasing.md#from-staging-to-a-public-release),
[Android APK and Play bundle releases](../../../docs/releasing.md#android-apk-and-play-bundle-releases)
and [Android testing on Google Play](../../../docs/releasing.md#android-testing-on-google-play).

1. **Pick the line.** Use `release/android/X.Y`. If it doesn't exist yet, the maintainer creates it
   from the approved `main` commit. Fixes reach it by `git cherry-pick -x` from `main`, or by a
   hotfix pull request against it that is then brought to `main`. Never merge `main` into it.
2. **Set the version.** Keep `versionName` at the line's version during testing. Set `versionCode`
   to one more than the highest code Play has seen on any track. Change it through a pull request
   against the release branch.
3. **Choose the app.**
   - Munia Staging (`dev.munia.android.staging`): Koel Cloud on, `koelEnvironment=staging`, full
     diagnostics. For the team, to check a candidate against staging first. Install it directly
     on team devices. Never upload it to Play or give it to a tester.
   - Munia (`dev.munia.android`): Koel Cloud on, `koelEnvironment=production`, diagnostics off.
     The one binary for every Play track. Promote it between tracks rather than rebuilding.

   Follow `apps/android/README.md` for the Gradle properties. A release build must name its
   environment. It never falls back to dev origins.
4. **Check before uploading.** Run the Android release check and the unit suites with Cloud on and
   off. Confirm that the signing certificate is the registered upload certificate. Confirm that
   the target environment's Google OAuth Android client lists the Play app signing and upload
   SHA-1, and that its `/healthz` answers.
5. **Hand over.** Give the maintainer the AAB, its SHA-256, the commit and the version code. The
   maintainer uploads it to the internal track and records it with the release. After the
   team's internal test, the same build is promoted to the closed track, and to production with
   the maintainer's go-ahead. Tag `android-vX.Y.Z` only for the build that reaches production,
   and publish its GitHub release as a prerelease that is not the latest.
