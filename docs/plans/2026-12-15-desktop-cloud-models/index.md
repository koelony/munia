# Desktop Koel Cloud models

A signed-in user can explicitly choose Koel Cloud for Speech, Polish and Translate in a Cloud-enabled desktop build.

Status: building 2026-12-15

## Goals and non-goals

Explain what leaves the computer before selection. Keep the current local, own-key and paired choices and their defaults. Ask and web search are outside this service.

## Decisions

- Use the existing account session so a second credential is unnecessary.
- Let the service decide availability and usage so the app can handle changes without a release.
- Cancel on account changes to prevent a recording crossing sessions.
- Never replay an upload automatically because it may already have counted.

## Parts

| File | Scope |
| --- | --- |
| [Requests](requests.md) | Consent, data and failure handling |

## Open questions

None for the desktop client.
