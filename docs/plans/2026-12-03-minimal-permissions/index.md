# Optional permissions for voice input

A Mac user who wants to transcribe with a downloaded local model should be able to press a conventional shortcut, speak and paste the result themselves with only Microphone granted. Full setup should explain each cross-app feature when the user enables it. This proposal describes a future UI change.

Status: draft — 2026-12-03

## Goals and non-goals

Make Basic usable from first launch through the tutorial and everyday dictation. Show the destination of speech and text separately from OS grants. Preserve existing users’ choices. Windows and Android should explain their own controls in the same terms. Changing recognition engines, shipping Android inference and changing the Relay transport are outside this proposal.

## Key decisions and recommended order

| Order | Decision and reason | Estimated engineering effort | Main risk |
|---|---|---|---|
| 1 | Establish a Basic runtime path first. The existing conventional shortcut and copy-only output are reusable, but startup still installs a listener and polls app context | 3–5 days | An early background call can show a prompt before the first screen |
| 2 | Gate each Full feature on user intent and its actual dependencies. Denial must return to a working Basic path | 2–4 days | Partial grants, cancellation and late results can leave a feature half-enabled |
| 3 | Build the mode picker, tutorial, settings and bilingual permission explanations on those gates | 2–3 days | A tutorial that expects automatic insertion can strand a Basic user |
| 4 | Migrate old settings and validate clean profiles, updates and revocation before rollout | 2–3 days | Re-registering shortcuts or overwriting an existing binding on upgrade |
| 5 | Adapt the Windows and Android screens independently after the Mac flow is verified | 1–2 days per platform | Windows switches affect other apps. Android keyboard enablement is separate from microphone consent |

Estimates are engineering days for one contributor, subject to signed-build and device testing.

## Parts

| File | What it covers |
|---|---|
| [Audit](audit.md) | Source revisions, prompt triggers, denied paths and internal capability scopes |
| [Runtime](runtime.md) | Shortcut routing, output, context isolation, migration and acceptance tests |
| [Screens and copy](screens.md) | Onboarding, permissions, recording, settings and platform-specific explanations |

## Open questions

Which default conventional shortcut has the fewest conflicts on supported Mac keyboard layouts? Test the candidate on a clean profile and offer another choice on registration failure. Should Basic offer automatic copying after each take, or keep Copy explicit? The proposed first version uses explicit Copy so it preserves the previous clipboard until requested.
