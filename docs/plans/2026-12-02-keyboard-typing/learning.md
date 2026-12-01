# Local learning

Define the limited data used to reorder familiar Chinese candidates.

[Plan index](index.md)

Learning is off by default. The layout menu offers opt-in, reset and a
temporary Incognito typing toggle. Successful
explicit Chinese candidate selections in eligible fields increment a bounded
local frequency count. Store the dictionary candidate’s stable ID, scoped by
scheme and table fingerprint, as an opaque hash in app-private, backup-excluded
preferences. The store caps selection frequency at 32 and retains at most 256
identities. Counts halve for each full week since the last eligible selection. Apply counts within the same base match tier. Rank unmatched and
literal text as before. An incompatible table identity starts with its own
counts.

Learn only after the editor session that produced the candidate confirms
the full written text and expected cursor position. Every learning read and update is gated by the setting and current
field policy. Passwords, numeric fields and fields carrying
`IME_FLAG_NO_PERSONALIZED_LEARNING` use no learned state and make no learning
writes. The same gate applies when Incognito typing is on or the editor
provides the private option `dev.munia.android.incognito`. Implicit commits
and generated candidates leave counts alone. The storage never contains raw input, user-created words, surrounding
text, voice transcripts, app identifiers, or field history. A reset invalidates
pending updates so they cannot recreate cleared counts. Counts are local to
the installation.
