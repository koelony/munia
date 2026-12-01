# Local learning

Define the limited data used to reorder familiar Chinese candidates.

[Plan index](index.md)

Learning is opt-in and can be disabled or cleared in typing settings. Successful
explicit Chinese candidate selections in eligible fields increment a bounded
local frequency count. Store the dictionary candidate’s stable ID, scoped by
scheme and table version, with its count in app-private, backup-excluded
storage. Apply counts within the same base match tier. Rank unmatched and
literal text as before. An incompatible table identity starts with its own
counts.

Learn only after a successful commit to the editor session that produced the
candidate. Every learning read and update is gated by the setting and current
field policy. Passwords, numeric fields and fields carrying
`IME_FLAG_NO_PERSONALIZED_LEARNING` use no learned state and make no learning
writes. The storage never contains raw input, user-created words, surrounding
text, voice transcripts, app identifiers, or field history. A reset invalidates
pending updates so they cannot recreate cleared counts. Counts are local to
the installation.
