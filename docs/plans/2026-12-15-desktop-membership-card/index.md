# Desktop membership card

A signed-in user's Account page shows their membership and Cloud usage together.

Status: building 2026-12-15

## Goals and non-goals

Show one useful view of membership. Keep payment and plan changes outside the app.

## Decisions

- Use the session for renewal and end dates so the app never infers a billing schedule.
- Show the server's seven-day total when present. A missing value is different from zero.
- Reuse fresh usage for one minute to avoid unnecessary calls on navigation.
- Keep the printed artwork consistent across themes and respect reduced motion.

## Parts

| File | Scope |
| --- | --- |
| [Account](account.md) | Data and interaction |

## Open questions

None for the desktop card.
