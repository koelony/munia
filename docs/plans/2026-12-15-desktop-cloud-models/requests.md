# Requests

The [desktop-cloud-models](index.md) client shares the paired host's recording format and dictionary snapshot.

A capability check verifies the choice before the preset changes. Speech uses bounded WAV pieces.
For the same recording, pass the returned receipts with the exact transcript to Polish or Translate.
Selected text is a separate request. Send the bounded dictionary only if that session's capabilities
explicitly allow it. Keep the receipts in memory for the duration of one recording.

Cancellation drops the request. Signing out or losing the session clears the choice and restores
the previous configuration. A new session requires a new choice. Display only known errors and
server-provided retry and reset times. Diagnostic records contain status, outcome and timing.
