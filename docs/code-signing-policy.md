# Code signing policy

**Munia's Windows releases are not signed yet.** Munia is applying to SignPath Foundation, which signs
open-source projects for free. This page describes how releases will be signed once the project is
accepted. Until a release's notes say it is signed, treat every Windows download as unsigned and
[check its SHA-256](../README.md#download).

For signed releases:

> Free code signing provided by [SignPath.io](https://about.signpath.io), certificate by
> [SignPath Foundation](https://signpath.org)

Windows will show **SignPath Foundation** as the publisher.

## Team roles

| Role | Members | What they do |
|---|---|---|
| Authors (committers) | [sennett-lau](https://github.com/sennett-lau), [joe2643](https://github.com/joe2643) | May change the source code without another review |
| Reviewers | [sennett-lau](https://github.com/sennett-lau), [joe2643](https://github.com/joe2643) | Review every change proposed by anyone else before it is merged |
| Approvers | [sennett-lau](https://github.com/sennett-lau) | Approve each signing request by hand |

Every member must use multi-factor authentication for GitHub and SignPath.

## What is signed

Only files built from this repository by its
[Release workflow](../.github/workflows/release.yml) on GitHub-hosted runners: `munia.exe`, the
uninstaller and the installer. The downloads also contain unsigned files from other open-source
projects, such as llama.cpp's `llama-server`. They are listed in the
[third-party notices](../THIRD_PARTY_NOTICES.md).

## Privacy policy

This program will not transfer any information to other networked systems unless specifically
requested by the user or the person installing or operating it, with one exception: installed copies
look for a new version on GitHub Releases when Munia starts and every few hours, and download it. The
request contains nothing about you, though GitHub can see your IP address. Turn it off in
**Settings → System → Updates**.

Munia sends data in these cases, each of which you choose:

- **Built-in models** are downloaded from Hugging Face when you set them up. Speech and text then stay
  on your device.
- **Your own server or a cloud service** you enter receives the audio or text it has to process. Its
  operator's privacy policy applies.
- **Koelony Cloud**, if you sign in and select it, receives the audio or text it has to process. See the
  [Koelony privacy policy](https://koelony.com/privacy/).
- **A paired device** receives audio or text over an encrypted connection, directly or through
  Koelony's relay, which can't read it. See the same policy.
- **Web search for Ask**, if you set it up, sends your question to the search engines it uses.
- **Language presets** are looked up on GitHub when you browse them, and daily if you turn on automatic
  updates for one.

Munia has no analytics or telemetry. [Permissions](permissions.md) lists what Munia can access on your
device.

## Uninstall

- **Installed copy:** Windows **Settings → Apps → Installed apps → Munia → Uninstall**.
- **Portable copy:** quit Munia and delete its folder. If you turned on **Launch at login**, turn it off
  first.

## Report a problem

If a file signed for Munia looks wrong, email [koelony@gmail.com](mailto:koelony@gmail.com). You can
also report it to [SignPath Foundation](https://signpath.org/terms).
