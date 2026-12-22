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
2. **Set the version.** Keep `MUNIA_ANDROID_VERSION_NAME` at the candidate's `X.Y.Z`.
   Reserve `MUNIA_ANDROID_VERSION_CODE` one above the highest code uploaded or reserved for
   that package across all tracks and branches. Start at 2. Pass both as Gradle properties or
   environment variables. The manual release workflow for Munia uses the source version and
   the `version_code` input. An empty input is for dry runs only.
3. **Choose the app.**
   - Munia Staging (`dev.munia.android.staging`): Koel Cloud on, `koelEnvironment=staging`, full
     diagnostics. Build the AAB with `:app:bundleRelease`. Use its own Play Console app on
     the internal testing track only, never closed, open or production. Put the team and invited
     internal testers on both the Play list and the staging sign-in allowlist. Desktop testers
     download Munia Staging directly.
   - Munia (`dev.munia.android`): Koel Cloud on, `koelEnvironment=production`, diagnostics off.
     The one binary for every Play track. Promote it between tracks rather than rebuilding.

   Follow `apps/android/README.md` for the Gradle properties. A release build must name its
   environment. It never falls back to dev origins. Leave `KOEL_APP_URL` out of every Play bundle.
   Only a directly downloaded APK takes it, to link to the plan page.
4. **Check before uploading.** Run the Android release check and the unit suites with Cloud on and
   off. Confirm that the signing certificate is the registered upload certificate. Confirm that
   the target environment's Google OAuth Android client lists the Play app signing and upload
   SHA-1, and that its `/healthz` answers.
5. **Hand over.** Give the maintainer the signed AAB, SHA-256, commit, package and version.
   Record the upload to that app's internal track. For Munia Staging, confirm the existing
   staging key is the Play app signing key and stop after internal testing.
6. **Munia only.** After the production app passes internal testing, promote that build to
   closed testing and, with approval, production. Set the `release` environment variable
   `MUNIA_ANDROID_VERSION_CODE` to that build's code before tagging `android-vX.Y.Z`.
   Publish its GitHub release as a prerelease with **Set as the latest release** off.
